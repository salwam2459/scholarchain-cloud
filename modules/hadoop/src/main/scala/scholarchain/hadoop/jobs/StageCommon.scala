package scholarchain.hadoop.jobs

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer, TaskInputOutputContext}
import org.apache.hadoop.mapreduce.lib.input.FileSplit
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs
import scholarchain.core.{Provenance, SchemaVersions, SourceType, ValidationCode, ValidationError}
import scholarchain.hadoop.common.StageSettings

/** Reject reason codes of J07 and J08. */
object StageRejectReason {
  val MissingKey = "MISSING_KEY"
  val SchemaFailure = "SCHEMA_FAILURE"
  val SnapshotMismatch = "SNAPSHOT_MISMATCH"
  val DuplicateKeyConflict = "DUPLICATE_KEY_CONFLICT"
  val MixedSourceTeam = "MIXED_SOURCE_TEAM"

  val all: Vector[String] =
    Vector(MissingKey, SchemaFailure, SnapshotMismatch, DuplicateKeyConflict, MixedSourceTeam)
}

/**
 * Counter names shared by J07 and J08 (each job uses its own group). Every name is registered at
 * task setup, so reports list zeros too.
 */
object StageCounters {
  val InputRecords = "INPUT_RECORDS"
  val MapAccepted = "MAP_ACCEPTED"
  val MapRejected = "MAP_REJECTED"
  val RejectedRecords = "REJECTED_RECORDS"
  val DuplicateRecords = "DUPLICATE_RECORDS"
  val ConflictKeys = "CONFLICT_KEYS"
  val OversizeAuthorTeam = "OVERSIZE_AUTHOR_TEAM"

  def reject(reason: String): String = s"REJECT_$reason"

  val mapSide: Vector[String] =
    Vector(InputRecords, MapAccepted, MapRejected) ++ StageRejectReason.all.map(reject)

  val reduceSideShared: Vector[String] =
    Vector(RejectedRecords, DuplicateRecords, ConflictKeys, OversizeAuthorTeam) ++
      J01Counters.TeamSizeBuckets.map(_._2)

  def register(
      group: String,
      ctx: TaskInputOutputContext[?, ?, ?, ?],
      names: Vector[String]
  ): Unit =
    names.foreach(n => ctx.getCounter(group, n).increment(0L))

  def inc(
      group: String,
      ctx: TaskInputOutputContext[?, ?, ?, ?],
      name: String,
      by: Long = 1L
  ): Unit =
    ctx.getCounter(group, name).increment(by)
}

/** Map-output key tags of J07 and J08. */
object StageKeys {
  val WorkTag = "W|"
  val RejectTag = "R|"
  val RejectsDir = s"rejects/schema=${StageReject.SchemaVersion}"
  val StatsDir = "stats"
}

object StageRejects {

  def build(
      job: String,
      producer: String,
      s: StageSettings,
      code: String,
      reasons: Vector[String],
      workId: Option[String],
      source: Option[SourceType],
      sourceRecordId: Option[String],
      inputFile: String,
      offset: Long,
      excerpt: String
  ): StageReject =
    StageReject(
      StageReject.SchemaVersion,
      job,
      code,
      reasons,
      workId,
      sourceRecordId,
      inputFile,
      offset,
      excerpt.take(s.excerptChars),
      Provenance(
        SchemaVersions.Provenance.current,
        source.getOrElse(SourceType.ScholarChain),
        sourceRecordId.getOrElse(s"$inputFile@$offset"),
        s.snapshot,
        s.runId,
        producer,
        None,
        workId.toVector
      )
    )

  def key(r: StageReject): String =
    s"${StageKeys.RejectTag}${r.workId.getOrElse("")}|${r.inputFile}@${r.byteOffset}"

  def describe(errors: Vector[ValidationError]): Vector[String] =
    errors.map(e => s"${e.path} ${e.code.wire}: ${e.message}")

  /** MISSING_KEY when the key field is absent or null, else SCHEMA_FAILURE. */
  def decodeReason(errors: Vector[ValidationError], keyPath: String): String =
    if (
      errors
        .exists(e => e.path == keyPath && e.code == ValidationCode.MissingField) || errors.exists(
        e => e.code == ValidationCode.DecodeFailure && e.message.contains(keyPath.stripPrefix("$."))
      )
    ) StageRejectReason.MissingKey
    else StageRejectReason.SchemaFailure
}

/** What the line mapper learned from one decoded upstream line. */
final case class DecodedLine(
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    snapshot: String
)

/**
 * Base mapper of J07 and J08: (byte offset, JSON line) -> (`W|<work ID>`, LineCandidate JSON) or
 * (`R|<work ID>|<file>@<offset>`, StageReject JSON). Subclasses decode one record type. Per-task
 * state only.
 */
abstract class LineStageMapper extends Mapper[LongWritable, Text, Text, Text] {
  type Ctx = Mapper[LongWritable, Text, Text, Text]#Context

  protected def jobName: String
  protected def producer: String
  protected def group: String
  protected def keyPath: String
  protected def settingsOf(ctx: Ctx): StageSettings
  protected def decode(line: String): Either[Vector[ValidationError], DecodedLine]

  private var settings: StageSettings = null
  private var inputFile: String = ""
  private val outKey = new Text()
  private val outValue = new Text()

  override def setup(ctx: Ctx): Unit = {
    settings = settingsOf(ctx)
    inputFile = ctx.getInputSplit match {
      case f: FileSplit => f.getPath.toString
      case other        => other.toString
    }
    StageCounters.register(group, ctx, StageCounters.mapSide)
  }

  private def emit(ctx: Ctx, k: String, v: String): Unit = {
    outKey.set(k)
    outValue.set(v)
    ctx.write(outKey, outValue)
  }

  private def reject(
      ctx: Ctx,
      code: String,
      reasons: Vector[String],
      d: Option[DecodedLine],
      offset: Long,
      line: String
  ): Unit = {
    StageCounters.inc(group, ctx, StageCounters.MapRejected)
    StageCounters.inc(group, ctx, StageCounters.reject(code))
    val r = StageRejects.build(
      jobName,
      producer,
      settings,
      code,
      reasons,
      d.map(_.workId),
      d.map(_.source),
      d.map(_.sourceRecordId),
      inputFile,
      offset,
      line
    )
    emit(ctx, StageRejects.key(r), upickle.default.write(r))
  }

  override def map(offset: LongWritable, value: Text, ctx: Ctx): Unit = {
    StageCounters.inc(group, ctx, StageCounters.InputRecords)
    val line = value.toString
    decode(line) match {
      case Left(errors) =>
        reject(
          ctx,
          StageRejects.decodeReason(errors, keyPath),
          StageRejects.describe(errors),
          None,
          offset.get,
          line
        )
      case Right(d) if d.snapshot != settings.snapshot =>
        reject(
          ctx,
          StageRejectReason.SnapshotMismatch,
          Vector(
            s"record snapshot '${d.snapshot}' differs from run snapshot '${settings.snapshot}'"
          ),
          Some(d),
          offset.get,
          line
        )
      case Right(d) =>
        StageCounters.inc(group, ctx, StageCounters.MapAccepted)
        emit(
          ctx,
          StageKeys.WorkTag + d.workId,
          upickle.default.write(LineCandidate(line, inputFile, offset.get))
        )
    }
  }
}

/**
 * Base reducer of J07 and J08. For `W|` keys it groups the candidate lines by payload: one distinct
 * payload is processed once (extra copies count as DUPLICATE_RECORDS); several distinct payloads
 * for one work ID count one CONFLICT_KEYS and every copy is rejected as DUPLICATE_KEY_CONFLICT.
 * `R|` values are sorted and written as rejects. Each reducer writes one `stats/` line at cleanup.
 */
abstract class LineStageReducer extends Reducer[Text, Text, NullWritable, Text] {
  type Ctx = Reducer[Text, Text, NullWritable, Text]#Context

  protected def jobName: String
  protected def producer: String
  protected def group: String
  protected def reduceSideCounters: Vector[String]
  protected def settingsOf(ctx: Ctx): StageSettings

  /** Handles one de-duplicated line; returns the team stat to fold into the reducer's maximum. */
  protected def process(ctx: Ctx, candidate: LineCandidate): Option[TeamStat]

  protected var settings: StageSettings = null
  private var mos: MultipleOutputs[NullWritable, Text] = null
  private val line = new Text()
  private var teams = 0L
  private var maxTeam: Option[TeamStat] = None

  override def setup(ctx: Ctx): Unit = {
    settings = settingsOf(ctx)
    mos = new MultipleOutputs(ctx)
    StageCounters.register(group, ctx, StageCounters.reduceSideShared ++ reduceSideCounters)
  }

  protected def inc(ctx: Ctx, name: String, by: Long = 1L): Unit =
    StageCounters.inc(group, ctx, name, by)

  protected def write(dir: String, json: String): Unit = {
    line.set(json)
    mos.write(NullWritable.get, line, s"$dir/part")
  }

  protected def writeReject(ctx: Ctx, r: StageReject): Unit = {
    inc(ctx, StageCounters.RejectedRecords)
    write(StageKeys.RejectsDir, upickle.default.write(r))
  }

  protected def rejectCandidate(
      ctx: Ctx,
      c: LineCandidate,
      code: String,
      reasons: Vector[String],
      workId: Option[String],
      source: Option[SourceType],
      sourceRecordId: Option[String]
  ): Unit = {
    inc(ctx, StageCounters.reject(code))
    writeReject(
      ctx,
      StageRejects.build(
        jobName,
        producer,
        settings,
        code,
        reasons,
        workId,
        source,
        sourceRecordId,
        c.inputFile,
        c.byteOffset,
        c.payload
      )
    )
  }

  override def reduce(key: Text, values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    val k = key.toString
    if (k.startsWith(StageKeys.WorkTag)) {
      val byPayload = mutable.TreeMap.empty[String, Vector[LineCandidate]]
      values.asScala.foreach { v =>
        val c = upickle.default.read[LineCandidate](v.toString)
        byPayload.put(c.payload, byPayload.getOrElse(c.payload, Vector.empty) :+ c)
      }
      val total = byPayload.valuesIterator.map(_.size.toLong).sum
      if (byPayload.size == 1) {
        if (total > 1) inc(ctx, StageCounters.DuplicateRecords, total - 1)
        val first = byPayload.head._2.minBy(c => (c.inputFile, c.byteOffset))
        process(ctx, first).foreach { stat =>
          teams += 1
          maxTeam = Some(maxTeam.fold(stat)(TeamStat.max(_, stat)))
        }
      } else {
        inc(ctx, StageCounters.ConflictKeys)
        val workId = k.drop(StageKeys.WorkTag.length)
        byPayload.valuesIterator.flatten.toVector.sortBy(c => (c.inputFile, c.byteOffset)).foreach {
          c =>
            rejectCandidate(
              ctx,
              c,
              StageRejectReason.DuplicateKeyConflict,
              Vector(s"${byPayload.size} different records share work ID $workId"),
              Some(workId),
              None,
              None
            )
        }
      }
    } else
      values.asScala.map(_.toString).toVector.sorted.foreach { v =>
        writeReject(ctx, upickle.default.read[StageReject](v))
      }
  }

  override def cleanup(ctx: Ctx): Unit =
    try {
      if (teams > 0)
        write(
          StageKeys.StatsDir,
          upickle.default.write(
            TeamStatsLine(
              TeamStatsLine.SchemaVersion,
              jobName,
              settings.runId,
              settings.snapshot,
              teams,
              maxTeam
            )
          )
        )
    } finally mos.close()
}
