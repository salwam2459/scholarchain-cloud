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
  val RunId = "scholarchain.run-id"
  val Snapshot = "scholarchain.snapshot"
  val OutputRoot = "scholarchain.hadoop.output-root"
  val DblpInput = "scholarchain.hadoop.dblp.input"
  val DblpDtd = "scholarchain.hadoop.dblp.dtd"
  val DblpEncoding = "scholarchain.hadoop.dblp.encoding"
  val DblpRecordTypes = "scholarchain.hadoop.dblp.record-types"
  val DblpKeyPrefixes = "scholarchain.hadoop.dblp.key-prefixes"
  val DblpMaxRecordBytes = "scholarchain.hadoop.dblp.max-record-bytes"
  val TeamOversizeThreshold = "scholarchain.hadoop.team.oversize-threshold"
  val RejectExcerptChars = "scholarchain.hadoop.reject.excerpt-chars"
  val J01Reducers = "scholarchain.hadoop.j01.reducers"
  val IntermediateCodec = "scholarchain.hadoop.intermediate-codec"
  val OutputCodec = "scholarchain.hadoop.output-codec"

  /** The value of [[DblpKeyPrefixes]] that selects every key. */
  val AllKeys = "*"

  /** The value of [[OutputCodec]] that writes uncompressed final outputs. */
  val NoCodec = "none"
}

/** Validated settings of J01 DblpExtractJob. */
final case class J01Settings(
    runId: String,
    snapshot: String,
    outputRoot: Path,
    inputs: Vector[Path],
    dtd: Path,
    encoding: String,
    recordTypes: Set[String],
    keyPrefixes: Vector[String],
    maxRecordBytes: Int,
    oversizeThreshold: Int,
    excerptChars: Int,
    reducers: Int,
    intermediateCodec: String,
    outputCodec: Option[String]
)

object JobSettings {

  private val SnapshotPattern = "[A-Za-z0-9][A-Za-z0-9._-]*".r.pattern

  final private class Reader(conf: Configuration) {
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

  def j01(conf: Configuration): Either[Vector[String], J01Settings] = {
    val r = new Reader(conf)
    val runIdValue = r.string(HadoopKeys.RunId)
    if (runIdValue.nonEmpty && !RunId.isWellFormed(runIdValue))
      r.errors += s"${HadoopKeys.RunId} must be a run:v1: ID, got '$runIdValue'"
    val snapshot = r.string(HadoopKeys.Snapshot)
    if (snapshot.nonEmpty && !SnapshotPattern.matcher(snapshot).matches())
      r.errors += s"${HadoopKeys.Snapshot} must match [A-Za-z0-9][A-Za-z0-9._-]*, got '$snapshot'"
    val outputRoot = r.string(HadoopKeys.OutputRoot)
    val inputs = r.list(HadoopKeys.DblpInput)
    if (inputs.isEmpty) r.errors += s"${HadoopKeys.DblpInput} needs at least one path"
    val dtd = r.string(HadoopKeys.DblpDtd)
    val encoding = r.string(HadoopKeys.DblpEncoding)
    if (encoding.nonEmpty && !Charset.isSupported(encoding))
      r.errors += s"${HadoopKeys.DblpEncoding}: unsupported charset '$encoding'"
    val types = r.list(HadoopKeys.DblpRecordTypes)
    if (types.isEmpty) r.errors += s"${HadoopKeys.DblpRecordTypes} needs at least one element"
    types.filterNot(DblpSchema.TopLevelElements.contains).foreach { t =>
      r.errors += s"${HadoopKeys.DblpRecordTypes}: '$t' is not a dblp record element"
    }
    val prefixList = r.list(HadoopKeys.DblpKeyPrefixes)
    val prefixes = if (prefixList == Vector(HadoopKeys.AllKeys)) Vector.empty else prefixList
    if (prefixList.isEmpty)
      r.errors += s"${HadoopKeys.DblpKeyPrefixes} needs prefixes or '${HadoopKeys.AllKeys}'"
    val maxBytes = r.positiveInt(HadoopKeys.DblpMaxRecordBytes)
    val oversize = r.positiveInt(HadoopKeys.TeamOversizeThreshold)
    val excerpt = r.positiveInt(HadoopKeys.RejectExcerptChars)
    val reducers = r.positiveInt(HadoopKeys.J01Reducers)
    val intermediate = r.codec(HadoopKeys.IntermediateCodec, allowNone = false)
    val output = r.codec(HadoopKeys.OutputCodec, allowNone = true)
    val errors = r.errors.result()
    if (errors.nonEmpty) Left(errors)
    else
      Right(
        J01Settings(
          runIdValue,
          snapshot,
          new Path(outputRoot),
          inputs.map(new Path(_)),
          new Path(dtd),
          encoding,
          types.toSet,
          prefixes,
          maxBytes,
          oversize,
          excerpt,
          reducers,
          intermediate,
          if (output == HadoopKeys.NoCodec) None else Some(output)
        )
      )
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
