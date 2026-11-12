package scholarchain.services.ingestion

import java.util.concurrent.atomic.AtomicLong

import scholarchain.rag.EmbeddingSettings
import scholarchain.rag.embedding.EmbeddingProvider
import scholarchain.storage.bedrock.{TitanEmbeddingAdapter, TitanModelBinding}
import scholarchain.storage.config.BedrockLimits
import scholarchain.storage.dynamodb.DynamoDbItemStore
import scholarchain.storage.ports._
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.s3vectors.{S3Vectors, S3VectorsLoaderStore, S3VectorsSearch}

/** The S3 Vectors ports of one vector bucket: writes, index definitions, and similarity search. */
final case class VectorBackend(
    store: VectorStore,
    catalog: VectorIndexCatalog,
    search: VectorSearchExecutor
)

/**
 * The only place the entry point obtains networked ports. Nothing here is called before every
 * offline check has passed, and `plan` mode never calls it at all (tests prove this with a factory
 * that fails on any call).
 */
trait IngestionBackends {

  /** The embedding port for rag's embedding settings, or every reason it cannot be built. */
  def embedding(
      settings: EmbeddingSettings,
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], EmbeddingPort]

  def objectStore(region: String): ObjectStore

  def vectors(region: String, vectorBucket: String): VectorBackend

  def items(region: String): ItemStore
}

/**
 * The production backends: storage's AWS SDK adapters. Bedrock uses the configured named profile
 * (rag's `embedding.credentials-profile`) or the default chain; S3, S3 Vectors, and DynamoDB use
 * the SDK default provider chain (for example `AWS_PROFILE` set by the calling script). This code
 * reads no credential file and logs no credential.
 */
object SdkBackends extends IngestionBackends {

  def embedding(
      settings: EmbeddingSettings,
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], EmbeddingPort] =
    if (settings.provider != EmbeddingProvider.Bedrock)
      Left(
        Vector(
          s"scholarchain.rag.embedding.provider is '${settings.provider.wire}'; live modes need '${EmbeddingProvider.Bedrock.wire}'"
        )
      )
    else TitanEmbeddingAdapter.create(binding, limits)

  def objectStore(region: String): ObjectStore = new S3ObjectStore(S3ObjectStore.client(region))

  def vectors(region: String, vectorBucket: String): VectorBackend = {
    val client = S3Vectors.client(region)
    val store = new S3VectorsLoaderStore(client, vectorBucket)
    VectorBackend(store, store, new S3VectorsSearch(client, vectorBucket))
  }

  def items(region: String): ItemStore = new DynamoDbItemStore(DynamoDbItemStore.client(region))
}

/** Counts GetIndex calls (billed S3 Vectors requests) for the cost estimate. */
final class CountingCatalog(underlying: VectorIndexCatalog) extends VectorIndexCatalog {
  val calls = new AtomicLong
  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] = {
    calls.incrementAndGet()
    underlying.describe(indexName)
  }
}

/**
 * The index definitions exactly as configured, for the offline `plan` mode: the manifest header
 * check then verifies the manifest only. The real indexes are verified by `ingest` and `smoke`.
 */
final class ConfiguredIndexCatalog(specs: Vector[VectorIndexSpec]) extends VectorIndexCatalog {
  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] =
    Right(specs.find(_.name == indexName))
}

/** Counts items the RunLedger wrote (DynamoDB write requests) for the cost estimate. */
final class CountingItemStore(underlying: ItemStore) extends ItemStore {
  val itemsWritten = new AtomicLong
  def get(table: String, key: ItemKey): Either[StorageError, Option[Item]] =
    underlying.get(table, key)
  def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit] = {
    val r = underlying.putIf(table, item, condition)
    if (r.isRight) itemsWritten.incrementAndGet()
    r
  }
  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] = {
    val r = underlying.updateIf(table, key, set, condition)
    if (r.isRight) itemsWritten.incrementAndGet()
    r
  }
  def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]] = {
    val r = underlying.batchPut(table, items)
    r.foreach(unprocessed => itemsWritten.addAndGet((items.size - unprocessed.size).toLong))
    r
  }
  def query(
      table: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] =
    underlying.query(table, schema, partitionValue, sortPrefix, limit, startAfter)
}

/** Counts model calls and reported input tokens (the query embeddings of the smoke run). */
final class CountingEmbeddingPort(underlying: EmbeddingPort) extends EmbeddingPort {
  val invocations = new AtomicLong
  val failures = new AtomicLong
  val inputTokens = new AtomicLong
  def modelVersion: String = underlying.modelVersion
  def dimensions: Int = underlying.dimensions
  def embed(input: String): Either[StorageError, EmbeddingResult] = {
    val r = underlying.embed(input)
    r match {
      case Right(res) =>
        invocations.incrementAndGet(); inputTokens.addAndGet(math.max(0L, res.inputTokens))
      case Left(_) => failures.incrementAndGet()
    }
    r
  }
}

/** Remembers the hits of the latest query, so the smoke run can check every hit's text. */
final class CapturingQuery(underlying: VectorQueryPort) extends VectorQueryPort {
  @volatile private var latest: Vector[VectorHit] = Vector.empty
  def reset(): Unit = latest = Vector.empty
  def last: Vector[VectorHit] = latest
  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[MetadataCondition]
  ): Either[VectorQueryError, Vector[VectorHit]] = {
    val r = underlying.query(index, vector, topK, filter)
    latest = r.getOrElse(Vector.empty)
    r
  }
}
