package scholarchain.storage.objects

import java.nio.charset.StandardCharsets

import scholarchain.core.{RunId, Sha256}
import scholarchain.storage.config.S3Buckets
import scholarchain.storage.ports.ObjectLocation

/** The ordinary S3 zones. Each zone is one top-level prefix under the configured root. */
sealed abstract class S3Zone(val segment: String)

object S3Zone {

  /** Acquired source datasets, as downloaded (raw bucket). */
  case object Raw extends S3Zone("raw")

  /** Normalized and resolved records (Hadoop and entity-resolution outputs). */
  case object Curated extends S3Zone("curated")

  /** Spark graph tables, metrics, and the Spark run descriptors. */
  case object Graph extends S3Zone("graph")

  /** Long text referenced from vector metadata (rendered profiles, summaries, abstracts). */
  case object SemanticContext extends S3Zone("semantic-context")

  /** Loader run manifests and other reports. */
  case object Reports extends S3Zone("reports")

  /** Loader and job logs. */
  case object Logs extends S3Zone("logs")

  val values: Vector[S3Zone] = Vector(Raw, Curated, Graph, SemanticContext, Reports, Logs)

  def bucketFor(zone: S3Zone, buckets: S3Buckets): String = zone match {
    case Raw => buckets.raw
    case _   => buckets.curated
  }
}

/**
 * The parts of a versioned object key. Every part is deterministic input (no wall-clock time):
 *
 *   - `product`: the data product or producing stage (for example `spark.collaboration-pipeline`,
 *     or a dataset name in the raw zone);
 *   - `snapshot`: the dataset snapshot label;
 *   - `schemaVersion`: the schema or policy version that describes the object;
 *   - `runId`: the `run:v1:` ID of the run that produced the object;
 *   - `name`: the object's path inside the run (relative, `/`-separated), for example a Spark file
 *     path, or a content-addressed name from [[ObjectLayout.contentAddressedName]].
 */
final case class VersionedKey(
    zone: S3Zone,
    product: String,
    snapshot: String,
    schemaVersion: String,
    runId: String,
    name: String
)

/**
 * Layout `s3-layout-v1` of ordinary S3 object keys:
 *
 * {{{
 * <root>/<zone>/<product>/snapshot=<snapshot>/schema=<schemaVersion>/run=v1-<runHex>/<name>
 * }}}
 *
 * `<root>` is the configured root prefix. The run segment is the run ID with `run:` removed and `:`
 * replaced by `-` (`run:v1:<hex>` becomes `v1-<hex>`), so keys need no percent-encoding. Segments
 * must match `[A-Za-z0-9._-]+`; name segments may also contain `=` (Hive-style partitions such as
 * `window=2001-2002`). Anything else is refused rather than rewritten, so one key never stands for
 * two inputs.
 */
object ObjectLayout {
  val LayoutVersion = "s3-layout-v1"

  private val SafeSegment = "[A-Za-z0-9._-]+".r
  private val SafeNameSegment = "[A-Za-z0-9._=-]+".r

  def zonePrefix(rootPrefix: String, zone: S3Zone): String =
    if (rootPrefix.isEmpty) s"${zone.segment}/" else s"$rootPrefix/${zone.segment}/"

  /** The run segment `run=v1-<hex>` of a well-formed run ID. */
  def runSegment(runId: String): Either[String, String] =
    if (!RunId.isWellFormed(runId)) Left(s"not a run ID: '$runId'")
    else Right("run=" + runId.stripPrefix("run:").replace(':', '-'))

  /** The prefix that holds every object of one run of one product (ends with `/`). */
  def runPrefix(
      rootPrefix: String,
      zone: S3Zone,
      product: String,
      snapshot: String,
      schemaVersion: String,
      runId: String
  ): Either[String, String] =
    for {
      p <- segment("product", product)
      s <- segment("snapshot", snapshot)
      v <- segment("schemaVersion", schemaVersion)
      r <- runSegment(runId)
    } yield s"${zonePrefix(rootPrefix, zone)}$p/snapshot=$s/schema=$v/$r/"

  /** The full key; refused when a part is unsafe or the key exceeds `maxKeyBytes` UTF-8 bytes. */
  def key(rootPrefix: String, k: VersionedKey, maxKeyBytes: Int): Either[String, String] =
    for {
      prefix <- runPrefix(rootPrefix, k.zone, k.product, k.snapshot, k.schemaVersion, k.runId)
      n <- name(k.name)
      full = prefix + n
      _ <-
        if (full.getBytes(StandardCharsets.UTF_8).length > maxKeyBytes)
          Left(s"key is longer than $maxKeyBytes bytes: '$full'")
        else Right(())
    } yield full

  def location(
      rootPrefix: String,
      buckets: S3Buckets,
      k: VersionedKey,
      maxKeyBytes: Int
  ): Either[String, ObjectLocation] =
    key(rootPrefix, k, maxKeyBytes).map(ObjectLocation(S3Zone.bucketFor(k.zone, buckets), _))

  /** A name derived from content only: `sha256-<hex>.<extension>`. */
  def contentAddressedName(sha256: String, extension: String): Either[String, String] =
    if (!Sha256.isContentHash(sha256)) Left(s"not a content hash: '$sha256'")
    else segment("extension", extension).map(e => s"sha256-${sha256.stripPrefix("sha256:")}.$e")

  private def segment(label: String, value: String): Either[String, String] =
    if (value != null && SafeSegment.matches(value) && value != "." && value != "..") Right(value)
    else Left(s"$label must match [A-Za-z0-9._-]+ and not be '.' or '..': '$value'")

  private def name(value: String): Either[String, String] =
    if (
      value != null && value.nonEmpty &&
      value.split("/", -1).forall(s => SafeNameSegment.matches(s) && s != "." && s != "..")
    ) Right(value)
    else Left(s"object name must be '/'-separated segments of [A-Za-z0-9._=-]: '$value'")
}
