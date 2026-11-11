package scholarchain.storage.objects

import java.nio.charset.StandardCharsets

import scholarchain.core.{RunId, Sha256, SourceType}

/**
 * The provenance of one stored object.
 *
 * @param sourceDataset
 *   the dataset of the primary input (`SCHOLARCHAIN` for derived products)
 * @param sourceRecordId
 *   the producer's primary source record ID (from the producing run's Provenance)
 * @param sourceRef
 *   where the object's bytes came from, relative to the producing run (for example a Spark file
 *   path); together with `runId` it identifies the input exactly
 * @param snapshot
 *   the dataset snapshot label
 * @param runId
 *   the `run:v1:` ID of the producing run
 * @param producer
 *   the producing stage
 * @param schemaVersion
 *   the schema version that describes the object
 * @param policyVersion
 *   the producer's policy version, when one applies
 */
final case class ObjectProvenance(
    sourceDataset: SourceType,
    sourceRecordId: String,
    sourceRef: String,
    snapshot: String,
    runId: String,
    producer: String,
    schemaVersion: String,
    policyVersion: Option[String]
)

/** The content hash and length plus the provenance, as stored in object user metadata. */
final case class StoredMetadata(sha256: String, contentLength: Long, provenance: ObjectProvenance)

/**
 * User metadata of every object the storage module writes (`x-amz-meta-` prefix added by S3). Keys
 * are lower case; values must be printable ASCII. The full set must fit the configured
 * `max-metadata-bytes` (sum of UTF-8 key and value bytes).
 *
 * | key                 | value                                    |
 * |:--------------------|:-----------------------------------------|
 * | sc-layout           | [[ObjectLayout.LayoutVersion]]           |
 * | sc-content-sha256   | `sha256:<64 hex>` of the body            |
 * | sc-content-length   | body length in bytes                     |
 * | sc-source-dataset   | SourceType wire token                    |
 * | sc-source-record-id | producer's source record ID              |
 * | sc-source-ref       | input path relative to the producing run |
 * | sc-snapshot         | snapshot label                           |
 * | sc-run-id           | `run:v1:` ID                             |
 * | sc-producer         | producing stage                          |
 * | sc-schema-version   | schema version of the object             |
 * | sc-policy-version   | policy version (absent when none)        |
 */
object ObjectMetadata {
  val Layout = "sc-layout"
  val ContentSha256 = "sc-content-sha256"
  val ContentLength = "sc-content-length"
  val SourceDataset = "sc-source-dataset"
  val SourceRecordId = "sc-source-record-id"
  val SourceRef = "sc-source-ref"
  val Snapshot = "sc-snapshot"
  val RunIdKey = "sc-run-id"
  val Producer = "sc-producer"
  val SchemaVersion = "sc-schema-version"
  val PolicyVersion = "sc-policy-version"

  def encode(m: StoredMetadata): Map[String, String] = {
    val p = m.provenance
    Map(
      Layout -> ObjectLayout.LayoutVersion,
      ContentSha256 -> m.sha256,
      ContentLength -> m.contentLength.toString,
      SourceDataset -> p.sourceDataset.wire,
      SourceRecordId -> p.sourceRecordId,
      SourceRef -> p.sourceRef,
      Snapshot -> p.snapshot,
      RunIdKey -> p.runId,
      Producer -> p.producer,
      SchemaVersion -> p.schemaVersion
    ) ++ p.policyVersion.map(PolicyVersion -> _)
  }

  /** Checks a metadata map before it is written: complete, printable ASCII, and within the size. */
  def check(metadata: Map[String, String], maxBytes: Int): Vector[String] = {
    val size = metadata.iterator.map { case (k, v) =>
      k.getBytes(StandardCharsets.UTF_8).length + v.getBytes(StandardCharsets.UTF_8).length
    }.sum
    val nonAscii = metadata.toVector.sortBy(_._1).collect {
      case (k, v) if !(k + v).forall(c => c >= 0x20 && c < 0x7f) => s"$k: not printable ASCII"
    }
    val sizeErrors =
      if (size > maxBytes) Vector(s"metadata is $size bytes, above the $maxBytes byte bound")
      else Vector.empty
    decode(metadata).left.getOrElse(Vector.empty) ++ nonAscii ++ sizeErrors
  }

  /** Reads metadata written by [[encode]]; every required field must be present and well formed. */
  def decode(metadata: Map[String, String]): Either[Vector[String], StoredMetadata] = {
    val lower = metadata.map { case (k, v) => k.toLowerCase(java.util.Locale.ROOT) -> v }
    val errors = Vector.newBuilder[String]
    def req(k: String): String = lower.get(k).filter(_.nonEmpty) match {
      case Some(v) => v
      case None    => errors += s"$k: missing"; ""
    }
    val layout = req(Layout)
    if (layout.nonEmpty && layout != ObjectLayout.LayoutVersion)
      errors += s"$Layout: unsupported '$layout'"
    val sha = req(ContentSha256)
    if (sha.nonEmpty && !Sha256.isContentHash(sha)) errors += s"$ContentSha256: not a content hash"
    val lengthText = req(ContentLength)
    val length = lengthText.toLongOption.filter(_ >= 0)
    if (lengthText.nonEmpty && length.isEmpty)
      errors += s"$ContentLength: not a length: '$lengthText'"
    val datasetText = req(SourceDataset)
    val dataset = SourceType.fromWire(datasetText)
    if (datasetText.nonEmpty && dataset.isEmpty) errors += s"$SourceDataset: unknown '$datasetText'"
    val runId = req(RunIdKey)
    if (runId.nonEmpty && !RunId.isWellFormed(runId)) errors += s"$RunIdKey: not a run ID"
    val recordId = req(SourceRecordId)
    val ref = req(SourceRef)
    val snapshot = req(Snapshot)
    val producer = req(Producer)
    val schema = req(SchemaVersion)
    val policy = lower.get(PolicyVersion)
    if (policy.exists(_.isEmpty)) errors += s"$PolicyVersion: empty when present"
    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        StoredMetadata(
          sha,
          length.get,
          ObjectProvenance(dataset.get, recordId, ref, snapshot, runId, producer, schema, policy)
        )
      )
  }
}
