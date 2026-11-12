package scholarchain.storage.ports

/**
 * Why a loader rejected one input. Each reject is recorded in the [[LoadLedger]]; nothing is
 * silently dropped.
 */
sealed abstract class RejectReason(val wire: String)

object RejectReason {

  /** The content does not hash to the hash its producer declared. */
  case object HashMismatch extends RejectReason("HASH_MISMATCH")

  /** The content length differs from the declared length. */
  case object LengthMismatch extends RejectReason("LENGTH_MISMATCH")

  /** Different content (or content of unknown hash) already exists under the versioned key. */
  case object KeyConflict extends RejectReason("KEY_CONFLICT")

  /** The input exceeds a configured size or part-count bound. */
  case object TooLarge extends RejectReason("TOO_LARGE")

  /** The derived key is not a valid versioned key. */
  case object InvalidKey extends RejectReason("INVALID_KEY")

  /** The provenance metadata is incomplete, not ASCII, or too large. */
  case object InvalidMetadata extends RejectReason("INVALID_METADATA")

  /** The declared input file does not exist. */
  case object SourceMissing extends RejectReason("SOURCE_MISSING")

  /** The input file could not be read. */
  case object SourceUnreadable extends RejectReason("SOURCE_UNREADABLE")

  /** The store failed permanently or retries were exhausted. */
  case object StoreFailure extends RejectReason("STORE_FAILURE")

  /**
   * A suggested item key (partition key, sort key) does not cover the table's declared unique key,
   * so two rows could map to one item. The mapping is refused instead of dropping or overwriting.
   */
  case object NonUniqueItemKey extends RejectReason("NON_UNIQUE_ITEM_KEY")

  /** The record failed core validation (or a cross-record check) before it was written. */
  case object InvalidRecord extends RejectReason("INVALID_RECORD")

  /** A conditional update found no item under the key. */
  case object ItemMissing extends RejectReason("ITEM_MISSING")

  /**
   * A graph edge (or node property row) names an endpoint that is not among the accepted nodes, or
   * that is a node of the wrong type for the edge type.
   */
  case object DanglingEdge extends RejectReason("DANGLING_EDGE")

  /** A COAUTHORED_WITH edge's evidence pointer is missing or does not resolve to its works. */
  case object EvidenceUnresolved extends RejectReason("EVIDENCE_UNRESOLVED")

  /** A load-manifest mapping the loader cannot apply without inventing data (whole mapping). */
  case object UnsupportedMapping extends RejectReason("UNSUPPORTED_MAPPING")

  /** A bulk-load job had not reached a terminal status when the configured poll bound ran out. */
  case object LoadNotFinished extends RejectReason("LOAD_NOT_FINISHED")

  /** Two inputs of one load (or one batch) derive the same vector key; all of them are refused. */
  case object DuplicateKey extends RejectReason("DUPLICATE_KEY")

  /** A vector's component count differs from its index's configured dimension. */
  case object DimensionMismatch extends RejectReason("DIMENSION_MISMATCH")

  /** A vector has a non-finite component (NaN or infinity), or no direction for a cosine index. */
  case object InvalidVector extends RejectReason("INVALID_VECTOR")

  /** The vector key already holds the same text embedded with a different model version. */
  case object ModelVersionConflict extends RejectReason("MODEL_VERSION_CONFLICT")

  /**
   * The embedding model refused the input or failed permanently, returned a vector that breaks its
   * contract, or kept failing transiently for the whole bounded retry budget.
   */
  case object EmbeddingFailed extends RejectReason("EMBEDDING_FAILED")

  val values: Vector[RejectReason] = Vector(
    HashMismatch,
    LengthMismatch,
    KeyConflict,
    TooLarge,
    InvalidKey,
    InvalidMetadata,
    SourceMissing,
    SourceUnreadable,
    StoreFailure,
    NonUniqueItemKey,
    InvalidRecord,
    ItemMissing,
    DanglingEdge,
    EvidenceUnresolved,
    UnsupportedMapping,
    LoadNotFinished,
    DuplicateKey,
    DimensionMismatch,
    InvalidVector,
    ModelVersionConflict,
    EmbeddingFailed
  )
}

/**
 * One loader event. `target` names the store (`s3`, later `dynamodb`, `neptune`, `s3-vectors`).
 * `subject` is the object key, item key, or input path the event is about.
 */
sealed trait LoadEvent {
  def runId: String
  def target: String
  def subject: String
}

object LoadEvent {

  /** The upstream manifest failed decoding or core validation; nothing was loaded. */
  final case class ManifestRefused(
      runId: String,
      target: String,
      subject: String,
      errors: Vector[String]
  ) extends LoadEvent

  final case class Stored(
      runId: String,
      target: String,
      subject: String,
      sha256: String,
      bytes: Long
  ) extends LoadEvent

  /** The same content was already stored under the key; the write was a no-op. */
  final case class Unchanged(
      runId: String,
      target: String,
      subject: String,
      sha256: String,
      bytes: Long
  ) extends LoadEvent

  final case class Rejected(
      runId: String,
      target: String,
      subject: String,
      reason: RejectReason,
      detail: String
  ) extends LoadEvent

  /** A transient failure that will be retried after `delayMillis`. */
  final case class Retried(
      runId: String,
      target: String,
      subject: String,
      operation: String,
      attempt: Int,
      delayMillis: Long,
      error: String
  ) extends LoadEvent

  /**
   * Named counters of one unit of work (an embedding batch or a whole embedding run): counts,
   * tokens, request and byte totals, and timings in milliseconds. Names are short tokens in an
   * order fixed by the producer.
   */
  final case class Summary(
      runId: String,
      target: String,
      subject: String,
      counters: Vector[(String, Long)]
  ) extends LoadEvent

  /** The loader finished; `complete` is false when anything was rejected. */
  final case class Finished(
      runId: String,
      target: String,
      subject: String,
      stored: Int,
      unchanged: Int,
      rejected: Int,
      complete: Boolean
  ) extends LoadEvent
}

/**
 * The run ledger port: an append-only record of loader outcomes, rejects, and retries. The DynamoDB
 * RunLedger table adapter implements it (Phase 7 chunk B); tests use an in-memory fake.
 */
trait LoadLedger {
  def record(event: LoadEvent): Either[StorageError, Unit]

  /**
   * Writes any buffered events. A buffering ledger (the DynamoDB RunLedger batches its writes) also
   * flushes by itself on terminal events (`Finished`, `ManifestRefused`); unbuffered ledgers have
   * nothing to do.
   */
  def flush(): Either[StorageError, Unit] = Right(())
}
