package scholarchain.storage.ports

import scholarchain.core.ExportTable

/**
 * One embedding as the model returned it: the vector and the input token count the service reported
 * for the call (the billing unit of the cost report).
 */
final case class EmbeddingResult(vector: Vector[Float], inputTokens: Long)

/**
 * The embedding model port (no SDK types). The production adapter is
 * `scholarchain.storage.bedrock.TitanEmbeddingAdapter` (Amazon Bedrock InvokeModel, Titan Text
 * Embeddings V2); rag adapts its `Embedder` to this port, and tests use in-process fakes.
 *
 * One call embeds one input (Titan V2 takes one `inputText` per InvokeModel call), so a failure is
 * always attributable to exactly one input and no other input's tokens are lost with it. Batching
 * and concurrency belong to the caller (`scholarchain.storage.embedding.EmbeddingQueue`), retries
 * to the shared `Retrier`.
 *
 * Errors: throttling, 5xx responses, timeouts, and network failures are [[StorageError.Transient]];
 * validation, access, and quota errors are [[StorageError.Permanent]]; a response that breaks the
 * model contract (wrong dimension, non-finite component, missing token count) is
 * [[StorageError.Malformed]]. No error message, log line, or ledger record may contain the input
 * text.
 */
trait EmbeddingPort {

  /**
   * The embedding model version string (rag's `embedding-model-v1` formula); stored as
   * `modelVersion` metadata of every vector it produces.
   */
  def modelVersion: String

  /** The number of components of every returned vector. */
  def dimensions: Int

  def embed(input: String): Either[StorageError, EmbeddingResult]
}

/**
 * One rendered chunk of a source row, before embedding.
 *
 * @param text
 *   the authoritative document text, stored in ordinary S3 and hashed for the idempotency check
 * @param textFormatVersion
 *   the rendering template version (rag-engineer)
 * @param embeddingInput
 *   the string that is embedded; a pure function of `text` (rag's `embedding-input-v1` rule), so
 *   the text hash plus the model version determine the vector
 */
final case class PreparedText(
    chunkId: Option[String],
    text: String,
    textFormatVersion: String,
    embeddingInput: String,
    attributes: FilterAttributes
)

/**
 * Renders one source row without embedding it (rag's templates; services adapt rag's
 * `SummaryContentProvider.prepare` to it). Rendering is separate from embedding so that unchanged
 * text is detected, and skipped, before any model call. Left is a refusal with a reason.
 */
trait VectorTextProvider {
  def prepare(row: VectorSourceRow): Either[String, Vector[PreparedText]]
}

/**
 * Streams one window of an exported table in verified pieces: `onRows` receives the rows of one
 * file (or one bounded piece) only after that piece passed every integrity and format check of the
 * source, so a retried piece is never delivered twice. The result is the number of rows delivered,
 * or the first error; after an error the caller must discard everything it received for the call.
 * At most `maxRows` rows are delivered.
 */
trait ExportRowScanner {
  def scan(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  )(onRows: Vector[ExportRow] => Unit): Either[StorageError, Long]
}

object ExportRowScanner {

  /** A scanner over any [[ExportRowSource]]: the whole window is one piece. */
  def whole(source: ExportRowSource): ExportRowScanner = new ExportRowScanner {
    def scan(run: RunDirectory, table: ExportTable, window: String, maxRows: Int)(
        onRows: Vector[ExportRow] => Unit
    ): Either[StorageError, Long] =
      source.rows(run, table, window, maxRows).map { rows =>
        if (rows.nonEmpty) onRows(rows)
        rows.size.toLong
      }
  }
}

/**
 * The descriptor of one deterministic embedding plan (`embedding-plan-v1`). `planId` is the SHA-256
 * hex of the plan's inputs (see `scholarchain.storage.embedding.EmbeddingPlanner`); the batch IDs
 * list the plan's batches in order.
 */
final case class EmbeddingPlanDescriptor(
    schemaVersion: String,
    planId: String,
    runId: String,
    snapshot: String,
    modelVersion: String,
    windows: Vector[String],
    seed: String,
    perIndexMaxItems: Map[String, Int],
    maxItems: Int,
    embedBatchSize: Int,
    itemsByIndex: Map[String, Int],
    batchIds: Vector[String]
)

object EmbeddingPlanDescriptor {
  val SchemaVersion = "embedding-plan-v1"
  implicit val rw: upickle.default.ReadWriter[EmbeddingPlanDescriptor] = upickle.default.macroRW
}

/**
 * The completion record of one plan batch (`embedding-checkpoint-v1`). A batch is checkpointed only
 * when every vector of it is stored or was already stored unchanged, so a rerun skips it entirely;
 * every other batch is attempted again and its completed vectors resolve to unchanged without a
 * model call.
 */
final case class BatchCheckpoint(
    schemaVersion: String,
    planId: String,
    batch: Int,
    batchId: String,
    index: String,
    items: Int,
    vectors: Int,
    stored: Int,
    unchanged: Int,
    inputTokens: Long
)

object BatchCheckpoint {
  val SchemaVersion = "embedding-checkpoint-v1"
  implicit val rw: upickle.default.ReadWriter[BatchCheckpoint] = upickle.default.macroRW
}

/**
 * The durable state of the embedding queue: the plan descriptor and one create-only completion
 * record per finished batch. Nothing is ever overwritten or deleted: a record that exists with
 * different content is a conflict, reported as Left.
 */
trait EmbeddingCheckpointStore {

  /** Records the descriptor; Right when it was created or already exists with the same bytes. */
  def recordPlan(plan: EmbeddingPlanDescriptor): Either[String, Unit]

  /** The completion record of batch `batch` of `plan`, or None when the batch has none. */
  def completed(
      plan: EmbeddingPlanDescriptor,
      batch: Int
  ): Either[StorageError, Option[BatchCheckpoint]]

  /** Records a completed batch; Right when created or already present with the same bytes. */
  def markCompleted(
      plan: EmbeddingPlanDescriptor,
      checkpoint: BatchCheckpoint
  ): Either[String, Unit]
}
