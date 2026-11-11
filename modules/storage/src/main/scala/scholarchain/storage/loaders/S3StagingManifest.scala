package scholarchain.storage.loaders

import upickle.default.{macroRW, ReadWriter}

import scholarchain.core.Provenance

/**
 * One object staged by the S3 loader.
 *
 * @param zone
 *   the zone segment (`graph`, ...)
 * @param key
 *   the full object key (the bucket is configuration and is not recorded)
 * @param sourceRef
 *   the input path relative to the producing run directory
 * @param table
 *   the exported table the file belongs to, or None for a run descriptor
 * @param bytes
 *   body length
 * @param sha256
 *   body content hash (`sha256:<hex>`)
 */
final case class StagedObject(
    zone: String,
    key: String,
    sourceRef: String,
    table: Option[String],
    bytes: Long,
    sha256: String
)

object StagedObject {
  implicit val rw: ReadWriter[StagedObject] = macroRW
}

/**
 * The run manifest of one S3 staging load (schema `s3-staging-manifest-v1`), written to the reports
 * zone after every object was stored or found unchanged. It lists only deterministic facts (no
 * timestamps, no outcomes), so a reload of the same run produces the same bytes and the write is a
 * no-op; outcomes, rejects, and retries go to the run ledger instead.
 *
 * `provenance` is the producing run's Provenance, copied from its validated RunManifest.
 * `sourceLoadManifestSha256` and `sourceRunManifestSha256` hash the two descriptors the load was
 * driven by. `objects` is sorted by key.
 */
final case class S3StagingManifest(
    schemaVersion: String,
    layoutVersion: String,
    runId: String,
    snapshot: String,
    stage: String,
    codeVersion: String,
    loadManifestSchemaVersion: String,
    sourceLoadManifestSha256: String,
    sourceRunManifestSha256: String,
    provenance: Provenance,
    objects: Vector[StagedObject]
)

object S3StagingManifest {
  val SchemaVersion = "s3-staging-manifest-v1"
  val Product = "storage.s3-staging"
  val FileName = "staging-manifest.json"

  implicit val rw: ReadWriter[S3StagingManifest] = macroRW
}
