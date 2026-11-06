package scholarchain.hadoop.jobs

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, Charset, CodingErrorAction}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.io.compress.CompressionCodec
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import org.apache.hadoop.mapreduce.lib.output.{
  FileOutputFormat,
  LazyOutputFormat,
  MultipleOutputs,
  TextOutputFormat
}
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.{Provenance, SchemaVersions, SourceType, Venue, Wire, WorkRecord}
import scholarchain.hadoop.common.{
  CountersReport,
  HadoopKeys,
  J01Settings,
  JobSettings,
  OutputLayout,
  TaggedKeyPartitioner
}
import scholarchain.hadoop.dblp.*
import scholarchain.hadoop.normalize.TextNormalization
import scholarchain.hadoop.teams.PairExpansion

/**
 * J01 DblpExtractJob: DBLP XML -> normalized WorkRecord, AuthorMention, and Venue records, plus
 * versioned rejects. The full contract is in `modules/hadoop/docs/J01-dblp-extract.md`.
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
  val RejectsDir = s"rejects/schema=${DblpReject.SchemaVersion}"
  val StatsDir = "stats"

  /** The result of one driver invocation. */
  final case class Result(jobRoot: Path, reportPath: Path, report: ujson.Value, reused: Boolean)

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new DblpExtractJob, args))

  /**
   * Runs J01 with the given configuration.
   *
   * Idempotency rule: the output path is fixed by (output root, snapshot, run ID). If it already
   * holds `_SUCCESS` and a counters report, the run is not repeated and the existing report is
   * returned (`reused = true`). If it exists without `_SUCCESS` (a failed attempt), the driver
   * refuses: it never deletes data; a new attempt needs a new run ID.
   */
  def run(conf: Configuration): Either[Vector[String], Result] =
    JobSettings.j01(conf).flatMap { s =>
      val jobRoot = OutputLayout.jobRoot(s.outputRoot, Name, s.snapshot, s.runId)
      val fs = jobRoot.getFileSystem(conf)
      val reportPath = OutputLayout.countersReport(jobRoot)
      if (fs.exists(new Path(jobRoot, "_SUCCESS")))
        if (fs.exists(reportPath))
          Right(Result(jobRoot, reportPath, CountersReport.read(fs, reportPath), reused = true))
        else Left(Vector(s"$jobRoot has _SUCCESS but no counters report; inspect it by hand"))
      else if (fs.exists(jobRoot))
        Left(
          Vector(
            s"$jobRoot exists without _SUCCESS (a failed or running attempt). It is not deleted; " +
              "start a new attempt with a new run ID."
          )
        )
      else
        loadEntities(s, conf).flatMap(_ => submit(s, conf, jobRoot, fs, reportPath))
    }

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

  private def submit(
      s: J01Settings,
      baseConf: Configuration,
      jobRoot: Path,
      fs: FileSystem,
      reportPath: Path
  ): Either[Vector[String], Result] = {
    val conf = new Configuration(baseConf)
    conf.setBoolean("mapreduce.map.output.compress", true)
    conf.set("mapreduce.map.output.compress.codec", s.intermediateCodec)
    val job = Job.getInstance(conf, s"$Name ${OutputLayout.runToken(s.runId)}")
    job.setJarByClass(classOf[DblpExtractJob])
    job.setInputFormatClass(classOf[DblpXmlInputFormat])
    s.inputs.foreach(p => FileInputFormat.addInputPath(job, p))
    job.setMapperClass(classOf[DblpExtractMapper])
    job.setCombinerClass(classOf[DblpExtractCombiner])
    job.setPartitionerClass(classOf[TaggedKeyPartitioner])
    job.setReducerClass(classOf[DblpExtractReducer])
    job.setMapOutputKeyClass(classOf[Text])
    job.setMapOutputValueClass(classOf[Text])
    job.setOutputKeyClass(classOf[NullWritable])
    job.setOutputValueClass(classOf[Text])
    job.setNumReduceTasks(s.reducers)
    LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
    FileOutputFormat.setOutputPath(job, jobRoot)
    s.outputCodec.foreach { c =>
      FileOutputFormat.setCompressOutput(job, true)
      FileOutputFormat.setOutputCompressorClass(
        job,
        conf.getClassByName(c).asSubclass(classOf[CompressionCodec])
      )
    }
    if (!job.waitForCompletion(true)) Left(Vector(s"$Name failed: ${job.getStatus.getFailureInfo}"))
    else {
      val counters = CountersReport.toMap(job.getCounters)
      val stats = readStats(fs, new Path(jobRoot, StatsDir), conf)
      val maxTeam = stats.flatMap(_.maxTeam).reduceOption(TeamStat.max)
      val report = ujson.Obj(
        "schemaVersion" -> CountersReport.SchemaVersion,
        "job" -> Name,
        "runId" -> s.runId,
        "snapshot" -> s.snapshot,
        "hadoopJobId" -> job.getJobID.toString,
        "jobRoot" -> jobRoot.toString,
        "inputs" -> ujson.Arr.from(s.inputs.map(p => ujson.Str(p.toString))),
        "reducers" -> s.reducers,
        "partitioner" -> classOf[TaggedKeyPartitioner].getName,
        "intermediateCodec" -> s.intermediateCodec,
        "outputCodec" -> s.outputCodec.getOrElse(HadoopKeys.NoCodec),
        "outputs" -> ujson.Obj(
          "works" -> WorksDir,
          "authorMentions" -> MentionsDir,
          "venues" -> VenuesDir,
          "rejects" -> RejectsDir,
          "stats" -> StatsDir
        ),
        "teamStats" -> ujson.Obj(
          "oversizeThreshold" -> s.oversizeThreshold,
          "maxTeamSize" -> maxTeam.map(t => ujson.Num(t.authorCount)).getOrElse(ujson.Null),
          "maxTeamDblpKey" -> maxTeam.map(t => ujson.Str(t.dblpKey)).getOrElse(ujson.Null),
          "maxTeamWorkId" -> maxTeam.map(t => ujson.Str(t.workId)).getOrElse(ujson.Null),
          "largestPairExpansion" ->
            maxTeam.map(t => ujson.Num(t.pairExpansion.toDouble)).getOrElse(ujson.Null)
        ),
        "notApplicable" -> ujson.Obj(
          "OVERSIZE_BLOCK" -> "blocking is J05, outside this job",
          "EMITTED_PAIR" -> "pair expansion is J08; J01 only reports PAIR_EXPANSION_POTENTIAL"
        ),
        "counters" -> CountersReport.countersJson(counters)
      )
      val written = CountersReport.write(fs, reportPath, report)
      Right(Result(jobRoot, written, report, reused = false))
    }
  }

  /** Reads the per-reducer stats lines (one small file per reducer that saw a work). */
  def readStats(fs: FileSystem, dir: Path, conf: Configuration): Vector[J01ReducerStats] =
    OutputFiles.readDir(fs, dir, conf).map(l => upickle.default.read[J01ReducerStats](l))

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
    DblpExtractJob.run(getConf) match {
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"${DblpExtractJob.Name}: $e"))
        2
      case Right(r) =>
        val verb = if (r.reused) "reused existing output" else "completed"
        System.out.println(s"${DblpExtractJob.Name} $verb: ${r.jobRoot}")
        System.out.println(s"counters report: ${r.reportPath}")
        0
    }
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
    J01Counters.register(ctx, J01Counters.mapSide)
  }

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
                    case DblpOutcome.Accepted(work, venue, issues) =>
                      J01Counters.inc(ctx, J01Counters.MapAccepted)
                      issues.foreach(i => J01Counters.inc(ctx, i))
                      val candidate =
                        WorkCandidate(work, raw.element, inputFile, at, raw.totalLength)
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
 * author-mentions, venues, rejects, and per-reducer team statistics through MultipleOutputs. Values
 * are sorted before use, so output never depends on shuffle order.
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
    // Distinct works (by their JSON) -> the candidates that carried them, sorted for determinism.
    val byWork = mutable.TreeMap.empty[String, Vector[WorkCandidate]]
    values.asScala.foreach { v =>
      val c = upickle.default.read[WorkCandidate](v.toString)
      val w = Wire.encode(c.work)
      byWork.put(w, byWork.getOrElse(w, Vector.empty) :+ c)
    }
    val total = byWork.valuesIterator.map(_.size.toLong).sum
    if (byWork.size == 1) {
      if (total > 1) J01Counters.inc(ctx, J01Counters.DuplicateRecords, total - 1)
      val (json, candidates) = byWork.head
      acceptWork(json, candidates.head.work, ctx)
    } else {
      J01Counters.inc(ctx, J01Counters.ConflictKeys)
      byWork.valuesIterator.flatten.toVector
        .sortBy(c => (c.inputFile, c.byteOffset))
        .foreach { c =>
          writeReject(
            ctx,
            DblpExtractJob.reject(
              RejectReason.DuplicateKeyConflict,
              Vector(s"${byWork.size} different records share dblp key ${key.drop(2)}"),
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

  private def acceptWork(json: String, work: WorkRecord, ctx: Ctx): Unit = {
    J01Counters.inc(ctx, J01Counters.AcceptedWorks)
    write(DblpExtractJob.WorksDir, json)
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
            J01ReducerStats(
              J01ReducerStats.SchemaVersion,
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
