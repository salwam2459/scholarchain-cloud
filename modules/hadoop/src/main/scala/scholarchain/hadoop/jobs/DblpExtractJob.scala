package scholarchain.hadoop.jobs

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, Charset, CodingErrorAction}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.{Provenance, SchemaVersions, SourceType, Venue, Wire, WorkRecord}
import scholarchain.hadoop.common.{HadoopKeys, J01Settings, JobDriver, JobResult, JobSettings}
import scholarchain.hadoop.dblp.*
import scholarchain.core.normalization.TextNormalization
import scholarchain.hadoop.teams.PairExpansion

/**
 * J01 DblpExtractJob: DBLP XML -> normalized WorkRecord, AuthorMention, and Venue records, the
 * hadoop-local DblpWorkLinks side record, and versioned rejects. Contract:
 * `modules/hadoop/docs/J01-dblp-extract.md`.
 */
object DblpExtractJob {
  val Name = "j01-dblp-extract"
  val Producer = "hadoop.j01-dblp-extract"

  /** Map-output key tags. Keys are `<tag><id>`; the tag is two ASCII characters. */
  val WorkTag = "W|"
  val VenueTag = "V|"
  val RejectTag = "R|"

  /** Output directories under the job root (MultipleOutputs base paths add `/part`). */
  val WorksDir = "works"
  val MentionsDir = "author-mentions"
  val VenuesDir = "venues"
  val LinksDir = "work-links"
  val RejectsDir = s"rejects/schema=${DblpReject.SchemaVersion}"
  val StatsDir = "stats"

  type Result = JobResult

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new DblpExtractJob, args))

  /** Runs J01 (idempotency rule: [[JobDriver]]). */
  def run(conf: Configuration): Either[Vector[String], JobResult] =
    JobSettings.j01(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () =>
          JobDriver
            .requireInputs(conf, HadoopKeys.DblpInput, s.inputs)
            .flatMap(_ => loadEntities(s, conf).map(_ => ())),
        job => {
          job.setJarByClass(classOf[DblpExtractJob])
          job.setInputFormatClass(classOf[DblpXmlInputFormat])
          s.inputs.foreach(p => FileInputFormat.addInputPath(job, p))
          job.setMapperClass(classOf[DblpExtractMapper])
          job.setCombinerClass(classOf[DblpExtractCombiner])
          job.setReducerClass(classOf[DblpExtractReducer])
        },
        (job, fs, root) => {
          val stats = TeamStatsLine.readAll(fs, new Path(root, StatsDir), conf)
          val inputGroup = job.getCounters.getGroup(J01Counters.InputGroup)
          val inputs = s.inputs.zipWithIndex.map { case (p, i) =>
            ujson.Obj(
              "index" -> i,
              "path" -> qualified(conf, p),
              "inputRecords" -> inputGroup
                .findCounter(J01Counters.inputRecords(i))
                .getValue
                .toDouble,
              "mapAccepted" -> inputGroup
                .findCounter(J01Counters.inputAccepted(i))
                .getValue
                .toDouble
            )
          }
          Vector(
            "inputs" -> ujson.Arr.from(inputs),
            "outputs" -> ujson.Obj(
              "works" -> WorksDir,
              "authorMentions" -> MentionsDir,
              "venues" -> VenuesDir,
              "workLinks" -> LinksDir,
              "rejects" -> RejectsDir,
              "stats" -> StatsDir
            ),
            "teamStats" -> TeamStatsLine.reportJson(
              stats,
              "oversizeThreshold" -> ujson.Num(s.oversizeThreshold)
            ),
            "notApplicable" -> ujson.Obj(
              "OVERSIZE_BLOCK" -> "blocking is J05, outside this job",
              "EMITTED_PAIR" -> "pair expansion is J08; J01 only reports PAIR_EXPANSION_POTENTIAL"
            )
          )
        }
      )
    }

  def qualified(conf: Configuration, p: Path): String =
    p.getFileSystem(conf).makeQualified(p).toString

  /** Index of the configured input that `file` came from (a file or a directory prefix). */
  def inputIndex(qualifiedInputs: Vector[String], file: String): Int =
    qualifiedInputs.indexWhere(i => file == i || file.startsWith(i.stripSuffix("/") + "/"))

  def loadEntities(s: J01Settings, conf: Configuration): Either[Vector[String], DblpEntities] = {
    val fs = s.dtd.getFileSystem(conf)
    if (!fs.exists(s.dtd)) Left(Vector(s"${HadoopKeys.DblpDtd}: not found: ${s.dtd}"))
    else {
      val in = fs.open(s.dtd)
      val text =
        try new String(in.readAllBytes(), Charset.forName(s.encoding))
        finally in.close()
      DblpEntities.fromDtd(text).left.map(e => Vector(s"${HadoopKeys.DblpDtd}: $e"))
    }
  }

  /** Builds the reject record for one input record. */
  def reject(
      code: String,
      reasons: Vector[String],
      key: Option[String],
      element: String,
      inputFile: String,
      offset: Long,
      recordBytes: Long,
      excerpt: String,
      runId: String,
      snapshot: String
  ): DblpReject =
    DblpReject(
      DblpReject.SchemaVersion,
      code,
      reasons,
      key,
      element,
      inputFile,
      offset,
      recordBytes,
      excerpt,
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.Dblp,
        key.getOrElse(s"$inputFile@$offset"),
        snapshot,
        runId,
        Producer,
        Some(TextNormalization.Version),
        Vector.empty
      )
    )

  def rejectKey(r: DblpReject): String =
    s"$RejectTag${r.dblpKey.getOrElse("")}|${r.inputFile}@${r.byteOffset}"
}

/** Tool entry point (`hadoop jar ... scholarchain.hadoop.jobs.DblpExtractJob -conf ... -D ...`). */
final class DblpExtractJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(DblpExtractJob.Name, DblpExtractJob.run(getConf))
}

/**
 * Mapper: (byte offset, raw record) -> (`W|key`, WorkCandidate JSON), (`V|venueId`, VenueTally
 * JSON), or (`R|key|file@offset`, DblpReject JSON). Per-task state only (settings, parser).
 */
final class DblpExtractMapper extends Mapper[LongWritable, RawRecordWritable, Text, Text] {
  type Ctx = Mapper[LongWritable, RawRecordWritable, Text, Text]#Context

  private var settings: J01Settings = null
  private var parser: DblpRecordParser = null
  private var context: DblpExtractContext = null
  private var charset: Charset = null
  private var inputFile: String = ""
  private var inputIndex: Int = -1
  private val outKey = new Text()
  private val outValue = new Text()

  override def setup(ctx: Ctx): Unit = {
    val conf = ctx.getConfiguration
    settings =
      JobSettings.j01(conf).fold(e => throw new IllegalStateException(e.mkString("; ")), identity)
    val entities = DblpExtractJob
      .loadEntities(settings, conf)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), identity)
    parser = new DblpRecordParser(entities)
    charset = Charset.forName(settings.encoding)
    context = DblpExtractContext(
      settings.runId,
      settings.snapshot,
      settings.recordTypes,
      settings.keyPrefixes,
      DblpExtractJob.Producer
    )
    inputFile = ctx.getInputSplit match {
      case f: FileSplit => f.getPath.toString
      case other        => other.toString
    }
    inputIndex = DblpExtractJob.inputIndex(
      settings.inputs.map(p => DblpExtractJob.qualified(conf, p)),
      inputFile
    )
    J01Counters.register(ctx, J01Counters.mapSide)
    if (inputIndex >= 0) {
      ctx.getCounter(J01Counters.InputGroup, J01Counters.inputRecords(inputIndex)).increment(0L)
      ctx.getCounter(J01Counters.InputGroup, J01Counters.inputAccepted(inputIndex)).increment(0L)
    }
  }

  private def incInput(ctx: Ctx, name: Int => String): Unit =
    if (inputIndex >= 0) ctx.getCounter(J01Counters.InputGroup, name(inputIndex)).increment(1L)

  private def decode(bytes: Array[Byte]): Either[String, String] =
    try
      Right(
        charset
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString
      )
    catch { case e: CharacterCodingException => Left(s"bytes are not valid ${charset.name}: $e") }

  private def excerpt(bytes: Array[Byte]): String = {
    val lenient = new String(bytes, charset)
    if (lenient.length <= settings.excerptChars) lenient
    else lenient.substring(0, settings.excerptChars)
  }

  private def emit(ctx: Ctx, key: String, value: String): Unit = {
    outKey.set(key)
    outValue.set(value)
    ctx.write(outKey, outValue)
  }

  private def emitReject(
      ctx: Ctx,
      code: String,
      reasons: Vector[String],
      dblpKey: Option[String],
      offset: Long,
      raw: RawRecordWritable
  ): Unit = {
    J01Counters.inc(ctx, J01Counters.MapRejected)
    J01Counters.inc(ctx, J01Counters.rejectCounter(code))
    val r = DblpExtractJob.reject(
      code,
      reasons,
      dblpKey,
      raw.element,
      inputFile,
      offset,
      raw.totalLength,
      excerpt(raw.bytes),
      settings.runId,
      settings.snapshot
    )
    emit(ctx, DblpExtractJob.rejectKey(r), upickle.default.write(r))
  }

  override def map(offset: LongWritable, raw: RawRecordWritable, ctx: Ctx): Unit = {
    J01Counters.inc(ctx, J01Counters.InputRecords)
    incInput(ctx, J01Counters.inputRecords)
    val at = offset.get
    if (!settings.recordTypes.contains(raw.element))
      J01Counters.inc(ctx, J01Counters.SkippedElement)
    else
      raw.status match {
        case RecordStatus.Oversize =>
          emitReject(
            ctx,
            RejectReason.OversizeRecord,
            Vector(s"record has ${raw.totalLength} bytes; bound is ${settings.maxRecordBytes}"),
            None,
            at,
            raw
          )
        case RecordStatus.Truncated =>
          emitReject(
            ctx,
            RejectReason.TruncatedRecord,
            Vector("input ended before the closing tag"),
            None,
            at,
            raw
          )
        case RecordStatus.Unclosed =>
          emitReject(
            ctx,
            RejectReason.UnclosedRecord,
            Vector(
              s"no closing tag: the next record starts at byte ${at + raw.totalLength}, " +
                "so this record ends there"
            ),
            None,
            at,
            raw
          )
        case RecordStatus.Complete =>
          decode(raw.bytes) match {
            case Left(reason) =>
              emitReject(ctx, RejectReason.MalformedXml, Vector(reason), None, at, raw)
            case Right(text) =>
              parser.parse(text) match {
                case Left(f) =>
                  emitReject(
                    ctx,
                    f.code,
                    Vector(Option(f.message).getOrElse(f.code)),
                    None,
                    at,
                    raw
                  )
                case Right(record) =>
                  DblpNormalizer.normalize(record, context) match {
                    case DblpOutcome.Skipped(code) => J01Counters.inc(ctx, code)
                    case DblpOutcome.Rejected(code, key, reasons) =>
                      emitReject(ctx, code, reasons, key, at, raw)
                    case DblpOutcome.Accepted(work, venue, links, issues) =>
                      J01Counters.inc(ctx, J01Counters.MapAccepted)
                      incInput(ctx, J01Counters.inputAccepted)
                      issues.foreach(i => J01Counters.inc(ctx, i))
                      val candidate =
                        WorkCandidate(work, links, raw.element, inputFile, at, raw.totalLength)
                      emit(
                        ctx,
                        DblpExtractJob.WorkTag + work.sourceRecordId,
                        upickle.default.write(candidate)
                      )
                      venue.foreach { v =>
                        emit(
                          ctx,
                          DblpExtractJob.VenueTag + v.venueId,
                          upickle.default.write(VenueTally(v, 1L))
                        )
                      }
                  }
              }
          }
      }
  }
}

/**
 * Combiner: sums venue tallies per distinct venue value (the only key kind that can repeat many
 * times); passes work and reject values through unchanged. Running it zero, one, or many times
 * gives the same reducer result.
 */
final class DblpExtractCombiner extends Reducer[Text, Text, Text, Text] {
  type Ctx = Reducer[Text, Text, Text, Text]#Context
  private val outValue = new Text()

  override def reduce(key: Text, values: java.lang.Iterable[Text], ctx: Ctx): Unit =
    if (key.toString.startsWith(DblpExtractJob.VenueTag)) {
      val tallies = mutable.TreeMap.empty[String, (Venue, Long)]
      values.asScala.foreach { v =>
        val t = upickle.default.read[VenueTally](v.toString)
        val id = upickle.default.write(t.venue)
        val prev = tallies.get(id).map(_._2).getOrElse(0L)
        tallies.put(id, (t.venue, prev + t.count))
      }
      tallies.valuesIterator.foreach { case (venue, n) =>
        outValue.set(upickle.default.write(VenueTally(venue, n)))
        ctx.write(key, outValue)
      }
    } else values.asScala.foreach(v => ctx.write(key, v))
}

/**
 * Reducer: deduplicates works by dblp key, chooses one name per venue, and writes works,
 * author-mentions, work-links, venues, rejects, and per-reducer team statistics through
 * MultipleOutputs. Values are sorted before use, so output never depends on shuffle order.
 */
final class DblpExtractReducer extends Reducer[Text, Text, NullWritable, Text] {
  type Ctx = Reducer[Text, Text, NullWritable, Text]#Context

  private var settings: J01Settings = null
  private var mos: MultipleOutputs[NullWritable, Text] = null
  private val line = new Text()
  private var worksAccepted = 0L
  private var maxTeam: Option[TeamStat] = None

  override def setup(ctx: Ctx): Unit = {
    settings = JobSettings
      .j01(ctx.getConfiguration)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), identity)
    mos = new MultipleOutputs(ctx)
    J01Counters.register(ctx, J01Counters.reduceSide)
  }

  private def write(dir: String, json: String): Unit = {
    line.set(json)
    mos.write(NullWritable.get, line, s"$dir/part")
  }

  private def writeReject(ctx: Ctx, r: DblpReject): Unit = {
    J01Counters.inc(ctx, J01Counters.RejectedRecords)
    write(DblpExtractJob.RejectsDir, upickle.default.write(r))
  }

  override def reduce(key: Text, values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    val k = key.toString
    if (k.startsWith(DblpExtractJob.WorkTag)) reduceWork(k, values, ctx)
    else if (k.startsWith(DblpExtractJob.VenueTag)) reduceVenue(values, ctx)
    else {
      // Rejects: each value is a distinct input record (its key includes file and offset).
      values.asScala.map(_.toString).toVector.sorted.foreach { v =>
        writeReject(ctx, upickle.default.read[DblpReject](v))
      }
    }
  }

  private def reduceWork(key: String, values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    // Distinct (work, links) payloads -> the candidates that carried them, sorted for determinism.
    val byPayload = mutable.TreeMap.empty[String, Vector[WorkCandidate]]
    values.asScala.foreach { v =>
      val c = upickle.default.read[WorkCandidate](v.toString)
      val p = Wire.encode(c.work) + "\n" + upickle.default.write(c.links)
      byPayload.put(p, byPayload.getOrElse(p, Vector.empty) :+ c)
    }
    val total = byPayload.valuesIterator.map(_.size.toLong).sum
    if (byPayload.size == 1) {
      if (total > 1) J01Counters.inc(ctx, J01Counters.DuplicateRecords, total - 1)
      val candidates = byPayload.head._2
      val files = candidates.map(_.inputFile).distinct.sorted
      acceptWork(candidates.head.work, candidates.head.links.copy(inputFiles = files), ctx)
    } else {
      J01Counters.inc(ctx, J01Counters.ConflictKeys)
      J01Counters.inc(
        ctx,
        J01Counters.rejectCounter(RejectReason.DuplicateKeyConflict),
        byPayload.valuesIterator.map(_.size.toLong).sum
      )
      byPayload.valuesIterator.flatten.toVector
        .sortBy(c => (c.inputFile, c.byteOffset))
        .foreach { c =>
          writeReject(
            ctx,
            DblpExtractJob.reject(
              RejectReason.DuplicateKeyConflict,
              Vector(s"${byPayload.size} different records share dblp key ${key.drop(2)}"),
              Some(c.work.sourceRecordId),
              c.element,
              c.inputFile,
              c.byteOffset,
              c.recordBytes,
              c.work.title.take(settings.excerptChars),
              settings.runId,
              settings.snapshot
            )
          )
        }
    }
  }

  private def acceptWork(work: WorkRecord, links: DblpWorkLinks, ctx: Ctx): Unit = {
    J01Counters.inc(ctx, J01Counters.AcceptedWorks)
    write(DblpExtractJob.WorksDir, Wire.encode(work))
    write(DblpExtractJob.LinksDir, upickle.default.write(links))
    J01Counters.inc(ctx, J01Counters.WorkLinksEmitted)
    work.authors.foreach(m => write(DblpExtractJob.MentionsDir, Wire.encode(m)))
    val n = work.authors.size
    J01Counters.inc(ctx, J01Counters.AuthorMentionsEmitted, n.toLong)
    J01Counters.inc(ctx, J01Counters.teamSizeBucket(n))
    if (n > settings.oversizeThreshold) J01Counters.inc(ctx, J01Counters.OversizeAuthorTeam)
    val pairs = PairExpansion.expectedPairCount(n)
    J01Counters.inc(ctx, J01Counters.PairExpansionPotential, pairs)
    worksAccepted += 1
    val stat = TeamStat(work.sourceRecordId, work.workId, n, pairs)
    maxTeam = Some(maxTeam.fold(stat)(TeamStat.max(_, stat)))
  }

  private def reduceVenue(values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    val byName = mutable.TreeMap.empty[String, (Venue, Long)]
    values.asScala.foreach { v =>
      val t = upickle.default.read[VenueTally](v.toString)
      val prev = byName.get(t.venue.name).map(_._2).getOrElse(0L)
      byName.put(t.venue.name, (t.venue, prev + t.count))
    }
    // Most frequent name wins; ties go to the smallest name (TreeMap order + strict comparison).
    val (venue, _) = byName.valuesIterator.reduce((a, b) => if (b._2 > a._2) b else a)
    if (byName.size > 1) J01Counters.inc(ctx, J01Counters.VenueNameVariants, byName.size - 1L)
    J01Counters.inc(ctx, J01Counters.VenuesEmitted)
    write(DblpExtractJob.VenuesDir, Wire.encode(venue))
  }

  override def cleanup(ctx: Ctx): Unit = {
    try {
      if (worksAccepted > 0)
        write(
          DblpExtractJob.StatsDir,
          upickle.default.write(
            TeamStatsLine(
              TeamStatsLine.SchemaVersion,
              DblpExtractJob.Name,
              settings.runId,
              settings.snapshot,
              worksAccepted,
              maxTeam
            )
          )
        )
    } finally mos.close()
  }
}

/** Shared Tool exit handling. */
object StageTool {
  def report(name: String, result: Either[Vector[String], JobResult]): Int =
    result match {
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"$name: $e"))
        2
      case Right(r) =>
        val verb = if (r.reused) "reused existing output" else "completed"
        System.out.println(s"$name $verb: ${r.jobRoot}")
        System.out.println(s"$name counters report: ${r.reportPath}")
        0
    }
}
