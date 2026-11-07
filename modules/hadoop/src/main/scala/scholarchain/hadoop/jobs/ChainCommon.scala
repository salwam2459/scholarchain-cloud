package scholarchain.hadoop.jobs

import java.util.Locale

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper, Reducer, TaskInputOutputContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit, TextInputFormat}
import org.apache.hadoop.mapreduce.lib.output.MultipleOutputs
import scholarchain.core.SourceType
import scholarchain.hadoop.common.{InputRouting, JobDriver, SnapshotSet, StageSettings}

/** Counter helper for one group (per task; holds no state). */
final class Ctr(val group: String) {
  def register(ctx: TaskInputOutputContext[?, ?, ?, ?], names: Iterable[String]): Unit =
    names.foreach(n => ctx.getCounter(group, n).increment(0L))
  def inc(ctx: TaskInputOutputContext[?, ?, ?, ?], name: String, by: Long = 1L): Unit =
    ctx.getCounter(group, name).increment(by)
}

object Ctr {

  /** Upper case, `[A-Z0-9_]` only: a stable counter-name token for a free value. */
  def token(s: String): String =
    s.toUpperCase(Locale.ROOT).map(c => if (c.isLetterOrDigit && c < 128) c else '_')
}

/** Shared driver pieces of the multi-input jobs J02 to J06 and J09. */
object ChainJob {

  /** Adds every input path, sets TextInputFormat, mapper, and reducer. */
  def configure(
      job: Job,
      jar: Class[?],
      inputs: Vector[(String, Vector[Path])],
      mapper: Class[? <: Mapper[?, ?, ?, ?]],
      reducer: Class[? <: Reducer[?, ?, ?, ?]]
  ): Unit = {
    job.setJarByClass(jar)
    job.setInputFormatClass(classOf[TextInputFormat])
    inputs.flatMap(_._2).foreach(p => FileInputFormat.addInputPath(job, p))
    // Inputs may be job directories with `<column>=<value>` subdirectories (J02, J09).
    FileInputFormat.setInputDirRecursive(job, true)
    job.setMapperClass(mapper)
    job.setReducerClass(reducer)
  }

  def requireInputs(
      conf: Configuration,
      inputs: Vector[(String, Vector[Path])]
  ): Either[Vector[String], Unit] = {
    val missing = inputs.flatMap { case (k, ps) =>
      ps.filterNot(p => p.getFileSystem(conf).exists(p)).map(p => s"input '$k': not found: $p")
    }
    if (missing.isEmpty) Right(()) else Left(missing)
  }

  def inputsJson(conf: Configuration, inputs: Vector[(String, Vector[Path])]): ujson.Value =
    ujson.Obj.from(inputs.map { case (k, ps) =>
      k -> (ujson.Arr.from(ps.map(p => ujson.Str(DblpExtractJob.qualified(conf, p)))): ujson.Value)
    })

  def jobRoot(stage: StageSettings, name: String): Path = JobDriver.jobRoot(stage, name)
}

/**
 * Base mapper of the multi-input jobs: resolves the input kind of the split once, then hands each
 * line to `mapLine`. Lines longer than `maxLineBytes` (when > 0) are rejected as OVERSIZE_RECORD.
 */
abstract class RoutedLineMapper extends Mapper[LongWritable, Text, Text, Text] {
  type Ctx = Mapper[LongWritable, Text, Text, Text]#Context

  protected def jobName: String
  protected def producer: String
  protected def ctr: Ctr
  protected def mapSideCounters: Vector[String]

  /** Settings, snapshots, input kinds, and the line bound (0 = none). */
  protected def init(
      conf: Configuration
  ): (StageSettings, SnapshotSet, Vector[(String, Vector[Path])], Int)

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit

  protected var stage: StageSettings = null
  protected var snapshots: SnapshotSet = null
  protected var inputFile: String = ""
  private var kind: String = ""
  private var maxLineBytes: Int = 0
  private val outKey = new Text()
  private val outValue = new Text()

  override def setup(ctx: Ctx): Unit = {
    val (s, snaps, inputs, maxLine) = init(ctx.getConfiguration)
    stage = s
    snapshots = snaps
    maxLineBytes = maxLine
    inputFile = ctx.getInputSplit match {
      case f: FileSplit => f.getPath.toString
      case other        => other.toString
    }
    kind = new InputRouting(ctx.getConfiguration, inputs)
      .kindOf(inputFile)
      .getOrElse(throw new IllegalStateException(s"$inputFile matches no configured input kind"))
    ctr.register(
      ctx,
      Vector("INPUT_RECORDS", "MAP_REJECTED", s"INPUT_${Ctr.token(kind)}") ++ mapSideCounters
    )
  }

  protected def emit(ctx: Ctx, k: String, v: String): Unit = {
    outKey.set(k)
    outValue.set(v)
    ctx.write(outKey, outValue)
  }

  /** Emits a reject under `X|<partition>|<file>@<offset>`, written to rejects by the reducer. */
  protected def reject(
      ctx: Ctx,
      partition: String,
      code: String,
      reasons: Vector[String],
      source: Option[SourceType],
      sourceRecordId: Option[String],
      workId: Option[String],
      offset: Long,
      line: String
  ): Unit = {
    ctr.inc(ctx, "MAP_REJECTED")
    ctr.inc(ctx, s"REJECT_$code")
    val r = StageRejects.build(
      jobName,
      producer,
      stage,
      code,
      reasons,
      workId,
      source,
      sourceRecordId,
      inputFile,
      offset,
      line
    )
    emit(ctx, s"X|$partition|$inputFile@$offset", upickle.default.write(r))
  }

  override def map(offset: LongWritable, value: Text, ctx: Ctx): Unit = {
    ctr.inc(ctx, "INPUT_RECORDS")
    ctr.inc(ctx, s"INPUT_${Ctr.token(kind)}")
    val line = value.toString
    if (maxLineBytes > 0 && value.getLength > maxLineBytes)
      reject(
        ctx,
        kind,
        "OVERSIZE_RECORD",
        Vector(s"line has ${value.getLength} bytes; bound is $maxLineBytes"),
        None,
        None,
        None,
        offset.get,
        line
      )
    else if (line.trim.nonEmpty) mapLine(kind, offset.get, line, ctx)
    else ctr.inc(ctx, "BLANK_LINES")
  }
}

/**
 * Base reducer of the multi-input jobs: MultipleOutputs, counters, rejects (`X|<partition>|...`
 * keys, written sorted to `rejects/schema=hadoop-stage-reject-v1/<partitionColumn>=<partition>/`),
 * and per-reducer stats lines.
 */
abstract class ChainReducer extends Reducer[Text, Text, NullWritable, Text] {
  type Ctx = Reducer[Text, Text, NullWritable, Text]#Context

  protected def ctr: Ctr
  protected def reduceSideCounters: Vector[String]
  protected def init(conf: Configuration): StageSettings
  protected def rejectPartitionColumn: String = "input"

  /** Handles one non-reject key. */
  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit

  /** The stats line written at cleanup, if any. */
  protected def statsLine: Option[String] = None

  protected var stage: StageSettings = null
  private var mos: MultipleOutputs[NullWritable, Text] = null
  private val line = new Text()

  override def setup(ctx: Ctx): Unit = {
    stage = init(ctx.getConfiguration)
    mos = new MultipleOutputs(ctx)
    ctr.register(ctx, Vector("REJECTED_RECORDS") ++ reduceSideCounters)
  }

  protected def inc(ctx: Ctx, name: String, by: Long = 1L): Unit = ctr.inc(ctx, name, by)

  protected def write(dir: String, json: String): Unit = {
    line.set(json)
    mos.write(NullWritable.get, line, s"$dir/part")
  }

  protected def writeReject(ctx: Ctx, partition: String, r: StageReject): Unit = {
    inc(ctx, "REJECTED_RECORDS")
    write(
      s"${StageKeys.RejectsDir}/$rejectPartitionColumn=${Ctr.token(partition).toLowerCase(Locale.ROOT)}",
      upickle.default.write(r)
    )
  }

  /** Values are sorted before use, so output never depends on shuffle order. */
  override def reduce(key: Text, values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    val k = key.toString
    val vs = {
      val b = Vector.newBuilder[String]
      val it = values.iterator()
      while (it.hasNext) b += it.next().toString
      b.result().sorted
    }
    if (k.startsWith("X|")) {
      val partition = k.split('|')(1)
      vs.foreach(v => writeReject(ctx, partition, upickle.default.read[StageReject](v)))
    } else reduceKey(k, vs, ctx)
  }

  override def cleanup(ctx: Ctx): Unit =
    try statsLine.foreach(l => write(StageKeys.StatsDir, l))
    finally mos.close()
}
