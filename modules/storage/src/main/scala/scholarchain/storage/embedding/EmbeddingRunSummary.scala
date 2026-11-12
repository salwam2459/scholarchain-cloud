package scholarchain.storage.embedding

import upickle.default.{macroRW, ReadWriter}

/**
 * Per logical index counts of one invocation.
 *
 * @param scannedRows
 *   rows of the index read in the selected windows
 * @param plannedItems
 *   rows of the index in the plan
 * @param embedded
 *   vectors embedded and written by this invocation (one model call each)
 * @param unchanged
 *   vectors whose key already held the same text and model version (no model call)
 * @param resumed
 *   vectors of batches checkpointed by an earlier invocation (not touched)
 * @param rejected
 *   vectors or rows refused by this invocation, duplicates excluded
 * @param duplicates
 *   rows or vectors refused because their identity or key occurs more than once
 */
final case class IndexCounts(
    index: String,
    physicalName: String,
    scannedRows: Int,
    plannedItems: Int,
    embedded: Int,
    unchanged: Int,
    resumed: Int,
    rejected: Int,
    duplicates: Int
) {

  /** Vectors this plan holds in the index after the invocation. */
  def inIndex: Int = embedded + unchanged + resumed
}

object IndexCounts {
  implicit val rw: ReadWriter[IndexCounts] = macroRW
}

/** One refused row, vector, or batch: subject, RejectReason wire token, and detail (no text). */
final case class RejectRecord(subject: String, reason: String, detail: String)

object RejectRecord {
  implicit val rw: ReadWriter[RejectRecord] = macroRW
}

/** Duplicate handling: every occurrence of the identity or key was refused, none was merged. */
final case class DuplicateRecord(index: String, subject: String, occurrences: Int, level: String)

object DuplicateRecord {
  implicit val rw: ReadWriter[DuplicateRecord] = macroRW
}

/** Amazon Bedrock usage: successful calls, failed calls, and the reported input tokens. */
final case class BedrockUsage(
    invocations: Long,
    failedInvocations: Long,
    inputTokens: Long,
    retries: Long
)

object BedrockUsage {
  implicit val rw: ReadWriter[BedrockUsage] = macroRW
}

/**
 * S3 Vectors request counts. `putBytes` is the estimated logical payload of every PutVectors call
 * (key, 4 bytes per component, metadata).
 */
final case class VectorRequestCounts(
    putRequests: Long,
    putVectors: Long,
    putBytes: Long,
    getRequests: Long,
    getKeys: Long
)

object VectorRequestCounts {
  implicit val rw: ReadWriter[VectorRequestCounts] = macroRW
}

/**
 * Ordinary S3 request and object counts (text objects and checkpoint records together).
 * `writeRequests` counts every PUT-class request (single PUTs, multipart creates, parts, and
 * completes); `objectsCreated`/`bytesCreated` are new objects only.
 */
final case class ObjectRequestCounts(
    writeRequests: Long,
    headRequests: Long,
    readRequests: Long,
    objectsCreated: Long,
    bytesCreated: Long,
    bytesUploaded: Long,
    bytesRead: Long,
    textObjectsCreated: Long,
    checkpointObjectsCreated: Long
)

object ObjectRequestCounts {
  implicit val rw: ReadWriter[ObjectRequestCounts] = macroRW
}

/** Wall time split: planning (scan and selection), embedding calls, and everything else. */
final case class QueueTimings(
    wallMillis: Long,
    planMillis: Long,
    embedMillis: Long,
    writeMillis: Long,
    vectorsPerSecond: Double,
    tokensPerSecond: Double
)

object QueueTimings {
  implicit val rw: ReadWriter[QueueTimings] = macroRW
}

/**
 * The structured result of one embedding queue invocation, printed by the ingestion entry point
 * (`toJson`). Prices are not part of it: the cost estimate multiplies these inputs (tokens, PUT
 * requests and bytes, S3 objects and bytes) by configured or report-side prices.
 *
 * Status: `COMPLETE` (every plan batch is checkpointed), `INCOMPLETE` (some batch has a reject and
 * stays pending), `STOPPED` (a per-invocation bound stopped it; `stopReason` says which), or
 * `REFUSED` (nothing was attempted; `refusal` says why).
 */
final case class EmbeddingRunSummary(
    status: String,
    stopReason: Option[String],
    planId: String,
    runId: String,
    snapshot: String,
    modelVersion: String,
    batchesTotal: Int,
    batchesResumed: Int,
    batchesProcessed: Int,
    batchesCheckpointed: Int,
    batchesPending: Int,
    itemsPlanned: Int,
    itemsProcessed: Int,
    indexes: Vector[IndexCounts],
    rejectsByReason: Map[String, Long],
    retriesByOperation: Map[String, Long],
    rejects: Vector[RejectRecord],
    rejectsListed: Int,
    rejectsTotal: Int,
    duplicates: Vector[DuplicateRecord],
    duplicatesTotal: Int,
    bedrock: BedrockUsage,
    vectors: VectorRequestCounts,
    objects: ObjectRequestCounts,
    timings: QueueTimings,
    refusal: Vector[String],
    ledgerErrors: Vector[String]
) {
  def vectorsEmbedded: Int = indexes.map(_.embedded).sum
  def vectorsUnchanged: Int = indexes.map(_.unchanged).sum
  def vectorsResumed: Int = indexes.map(_.resumed).sum
  def vectorsInIndexes: Int = indexes.map(_.inIndex).sum
  def toJson: String = upickle.default.write(this, indent = 2)
}

object EmbeddingRunSummary {
  val Complete = "COMPLETE"
  val Incomplete = "INCOMPLETE"
  val Stopped = "STOPPED"
  val Refused = "REFUSED"

  val StopTimeBudget = "TIME_BUDGET"
  val StopMaxItemsPerRun = "MAX_ITEMS_PER_RUN"
  val StopCheckpointFailure = "CHECKPOINT_FAILURE"

  implicit val rw: ReadWriter[EmbeddingRunSummary] = macroRW
}
