package scholarchain.hadoop.common

import java.nio.charset.Charset

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import scholarchain.core.RunId
import scholarchain.hadoop.dblp.DblpSchema

/**
 * Hadoop job configuration keys. Every value comes from the job configuration (`-D key=value` or
 * `-conf file.xml` through ToolRunner); none has a default in code, so a job fails closed with the
 * list of missing keys. Example values for the local bounded pipeline live in
 * `modules/hadoop/conf/local-bounded.xml`.
 */
object HadoopKeys {
  // Shared by every job
  val RunId = "scholarchain.run-id"
  val Snapshot = "scholarchain.snapshot"
  val OutputRoot = "scholarchain.hadoop.output-root"
  val RejectExcerptChars = "scholarchain.hadoop.reject.excerpt-chars"
  val IntermediateCodec = "scholarchain.hadoop.intermediate-codec"
  val OutputCodec = "scholarchain.hadoop.output-codec"
  val TeamOversizeThreshold = "scholarchain.hadoop.team.oversize-threshold"

  // J01
  val DblpInput = "scholarchain.hadoop.dblp.input"
  val DblpDtd = "scholarchain.hadoop.dblp.dtd"
  val DblpEncoding = "scholarchain.hadoop.dblp.encoding"
  val DblpRecordTypes = "scholarchain.hadoop.dblp.record-types"
  val DblpKeyPrefixes = "scholarchain.hadoop.dblp.key-prefixes"
  val DblpMaxRecordBytes = "scholarchain.hadoop.dblp.max-record-bytes"
  val J01Reducers = "scholarchain.hadoop.j01.reducers"

  // J07
  val J07Input = "scholarchain.hadoop.j07.input"
  val J07Reducers = "scholarchain.hadoop.j07.reducers"

  // J08
  val J08Input = "scholarchain.hadoop.j08.input"
  val J08Reducers = "scholarchain.hadoop.j08.reducers"
  val TeamMaxExpansionSize = "scholarchain.hadoop.team.max-expansion-size"

  /** The value of [[DblpKeyPrefixes]] that selects every key. */
  val AllKeys = "*"

  /** The value of [[OutputCodec]] that writes uncompressed final outputs. */
  val NoCodec = "none"

  /** Upper bound on J01 input paths: each gets two per-input counters (Hadoop's limit is 120). */
  val MaxDblpInputs = 16
}

/** Settings every job shares. */
final case class StageSettings(
    runId: String,
    snapshot: String,
    outputRoot: Path,
    reducers: Int,
    intermediateCodec: String,
    outputCodec: Option[String],
    excerptChars: Int,
    oversizeThreshold: Int
)

/** Validated settings of J01 DblpExtractJob. */
final case class J01Settings(
    stage: StageSettings,
    inputs: Vector[Path],
    dtd: Path,
    encoding: String,
    recordTypes: Set[String],
    keyPrefixes: Vector[String],
    maxRecordBytes: Int
) {
  def runId: String = stage.runId
  def snapshot: String = stage.snapshot
  def outputRoot: Path = stage.outputRoot
  def reducers: Int = stage.reducers
  def intermediateCodec: String = stage.intermediateCodec
  def outputCodec: Option[String] = stage.outputCodec
  def excerptChars: Int = stage.excerptChars
  def oversizeThreshold: Int = stage.oversizeThreshold
}

/** Validated settings of J07 PublicationTeamJob. */
final case class J07Settings(stage: StageSettings, inputs: Vector[Path])

/** Validated settings of J08 CoauthorPairExpansionJob. */
final case class J08Settings(stage: StageSettings, inputs: Vector[Path], maxExpansionTeamSize: Int)

object JobSettings {

  private val SnapshotPattern = "[A-Za-z0-9][A-Za-z0-9._-]*".r.pattern

  /** Collects every configuration problem; read values are used only when none occurred. */
  final class ConfReader(conf: Configuration) {
    val errors = Vector.newBuilder[String]
    def string(key: String): String = {
      val v = Option(conf.getTrimmed(key)).getOrElse("")
      if (v.isEmpty) errors += s"$key is required"
      v
    }
    def positiveInt(key: String): Int = {
      val v = string(key)
      if (v.isEmpty) 0
      else
        v.toIntOption.filter(_ >= 1).getOrElse {
          errors += s"$key must be an integer >= 1, got '$v'"
          0
        }
    }
    def list(key: String): Vector[String] =
      string(key).split(',').toVector.map(_.trim).filter(_.nonEmpty)
    def paths(key: String): Vector[Path] = {
      val l = list(key)
      if (l.isEmpty && Option(conf.getTrimmed(key)).exists(_.nonEmpty))
        errors += s"$key needs at least one path"
      if (l.distinct.size != l.size) errors += s"$key lists a path twice"
      l.map(new Path(_))
    }
    def codec(key: String, allowNone: Boolean): String = {
      val v = string(key)
      if (v.nonEmpty && !(allowNone && v == HadoopKeys.NoCodec)) {
        try {
          val c = conf.getClassByName(v)
          if (!classOf[org.apache.hadoop.io.compress.CompressionCodec].isAssignableFrom(c))
            errors += s"$key: $v is not a CompressionCodec"
        } catch { case _: ClassNotFoundException => errors += s"$key: class not found: $v" }
      }
      v
    }
  }

  def runId(conf: Configuration): Either[String, String] = {
    val v = Option(conf.getTrimmed(HadoopKeys.RunId)).getOrElse("")
    if (RunId.isWellFormed(v)) Right(v)
    else Left(s"${HadoopKeys.RunId} must be a run:v1: ID, got '$v'")
  }

  def stage(r: ConfReader, reducersKey: String): StageSettings = {
    val runIdValue = r.string(HadoopKeys.RunId)
    if (runIdValue.nonEmpty && !RunId.isWellFormed(runIdValue))
      r.errors += s"${HadoopKeys.RunId} must be a run:v1: ID, got '$runIdValue'"
    val snapshot = r.string(HadoopKeys.Snapshot)
    if (snapshot.nonEmpty && !SnapshotPattern.matcher(snapshot).matches())
      r.errors += s"${HadoopKeys.Snapshot} must match [A-Za-z0-9][A-Za-z0-9._-]*, got '$snapshot'"
    val outputRoot = r.string(HadoopKeys.OutputRoot)
    val excerpt = r.positiveInt(HadoopKeys.RejectExcerptChars)
    val oversize = r.positiveInt(HadoopKeys.TeamOversizeThreshold)
    val reducers = r.positiveInt(reducersKey)
    val intermediate = r.codec(HadoopKeys.IntermediateCodec, allowNone = false)
    val output = r.codec(HadoopKeys.OutputCodec, allowNone = true)
    StageSettings(
      runIdValue,
      snapshot,
      new Path(if (outputRoot.isEmpty) "." else outputRoot),
      reducers,
      intermediate,
      if (output == HadoopKeys.NoCodec) None else Some(output),
      excerpt,
      oversize
    )
  }

  def finish[A](r: ConfReader, value: => A): Either[Vector[String], A] = {
    val errors = r.errors.result()
    if (errors.nonEmpty) Left(errors) else Right(value)
  }

  def j01(conf: Configuration): Either[Vector[String], J01Settings] = {
    val r = new ConfReader(conf)
    val s = stage(r, HadoopKeys.J01Reducers)
    val inputs = r.paths(HadoopKeys.DblpInput)
    if (inputs.size > HadoopKeys.MaxDblpInputs)
      r.errors += s"${HadoopKeys.DblpInput} lists ${inputs.size} paths; at most ${HadoopKeys.MaxDblpInputs}"
    val dtd = r.string(HadoopKeys.DblpDtd)
    val encoding = r.string(HadoopKeys.DblpEncoding)
    if (encoding.nonEmpty && !Charset.isSupported(encoding))
      r.errors += s"${HadoopKeys.DblpEncoding}: unsupported charset '$encoding'"
    val types = r.list(HadoopKeys.DblpRecordTypes)
    if (types.isEmpty && Option(conf.getTrimmed(HadoopKeys.DblpRecordTypes)).exists(_.nonEmpty))
      r.errors += s"${HadoopKeys.DblpRecordTypes} needs at least one element"
    types.filterNot(DblpSchema.TopLevelElements.contains).foreach { t =>
      r.errors += s"${HadoopKeys.DblpRecordTypes}: '$t' is not a dblp record element"
    }
    val prefixList = r.list(HadoopKeys.DblpKeyPrefixes)
    val prefixes = if (prefixList == Vector(HadoopKeys.AllKeys)) Vector.empty else prefixList
    val maxBytes = r.positiveInt(HadoopKeys.DblpMaxRecordBytes)
    finish(
      r,
      J01Settings(
        s,
        inputs,
        new Path(if (dtd.isEmpty) "." else dtd),
        encoding,
        types.toSet,
        prefixes,
        maxBytes
      )
    )
  }

  def j07(conf: Configuration): Either[Vector[String], J07Settings] = {
    val r = new ConfReader(conf)
    val s = stage(r, HadoopKeys.J07Reducers)
    val inputs = r.paths(HadoopKeys.J07Input)
    finish(r, J07Settings(s, inputs))
  }

  def j08(conf: Configuration): Either[Vector[String], J08Settings] = {
    val r = new ConfReader(conf)
    val s = stage(r, HadoopKeys.J08Reducers)
    val inputs = r.paths(HadoopKeys.J08Input)
    val cap = r.positiveInt(HadoopKeys.TeamMaxExpansionSize)
    if (cap > 0 && s.oversizeThreshold > 0 && cap < s.oversizeThreshold)
      r.errors += s"${HadoopKeys.TeamMaxExpansionSize} ($cap) must be >= " +
        s"${HadoopKeys.TeamOversizeThreshold} (${s.oversizeThreshold})"
    if (s.oversizeThreshold == 1)
      r.errors += s"${HadoopKeys.TeamOversizeThreshold} must be >= 2 for pair expansion"
    finish(r, J08Settings(s, inputs, cap))
  }
}

/**
 * Output path layout. Every job writes to
 * `<output-root>/<job-name>/snapshot=<snapshot>/run_id=<run token>/`, where the run token is the
 * run ID with `:` replaced by `-` (`run:v1:<hex>` becomes `run-v1-<hex>`; Hadoop paths cannot hold
 * `:`). The mapping is one to one because run IDs contain no `-`.
 */
object OutputLayout {
  val ReportsDir = "_reports"
  val CountersReport = "counters.json"

  def runToken(runId: String): String = runId.replace(':', '-')

  def jobRoot(outputRoot: Path, jobName: String, snapshot: String, runId: String): Path =
    new Path(outputRoot, s"$jobName/snapshot=$snapshot/run_id=${runToken(runId)}")

  def countersReport(jobRoot: Path): Path = new Path(new Path(jobRoot, ReportsDir), CountersReport)
}
