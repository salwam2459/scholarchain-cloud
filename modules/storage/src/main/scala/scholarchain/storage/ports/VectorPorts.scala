package scholarchain.storage.ports

/** The distance metric of a vector index (S3 Vectors semantics, no SDK types). */
sealed abstract class DistanceMetric(val wire: String)

object DistanceMetric {
  case object Cosine extends DistanceMetric("cosine")
  case object Euclidean extends DistanceMetric("euclidean")
  val values: Vector[DistanceMetric] = Vector(Cosine, Euclidean)
  def fromWire(s: String): Option[DistanceMetric] = values.find(_.wire == s)
}

/** The element type of the vectors of an index. S3 Vectors stores 32-bit floats only. */
sealed abstract class VectorDataType(val wire: String)

object VectorDataType {
  case object Float32 extends VectorDataType("float32")
  val values: Vector[VectorDataType] = Vector(Float32)
  def fromWire(s: String): Option[VectorDataType] = values.find(_.wire == s)
}

/**
 * The definition of one vector index, as infra-engineer's Terraform provisions it and as the
 * configuration states it. `name` is the physical index name inside the configured vector bucket,
 * from core (`storage.vector-indexes.<logical name>`); the other fields come from
 * `scholarchain.storage-loader.s3vectors.indexes`. `nonFilterableKeys` are fixed at index creation.
 */
final case class VectorIndexSpec(
    name: String,
    dimension: Int,
    distanceMetric: DistanceMetric,
    dataType: VectorDataType,
    nonFilterableKeys: Set[String]
)

/**
 * One metadata value (S3 Vectors metadata types used by ScholarChain): a string, an integral
 * number, a boolean, or a list of strings. Numbers are integral only (years); no float metadata
 * exists.
 */
sealed trait MetadataValue

object MetadataValue {
  final case class Str(value: String) extends MetadataValue
  final case class Num(value: Long) extends MetadataValue
  final case class Bool(value: Boolean) extends MetadataValue
  final case class StrList(values: Vector[String]) extends MetadataValue
}

/** A vector as written: key, float32 components, and metadata. */
final case class StoredVector(
    key: String,
    data: Vector[Float],
    metadata: Map[String, MetadataValue]
)

/** A vector as read back for the idempotency check: key and metadata (components not returned). */
final case class ExistingVector(key: String, metadata: Map[String, MetadataValue])

/** One raw similarity-search result: key, distance (when returned), and metadata. */
final case class RawVectorHit(
    key: String,
    distance: Option[Double],
    metadata: Map[String, MetadataValue]
)

/**
 * The vector write port (S3 Vectors semantics, no SDK types), used only by the storage loader. The
 * adapter is bound to one vector bucket (core setting `storage.vector-bucket`); `indexName` is the
 * physical index name.
 *
 * There is no delete in this port. Removing vectors is data destruction (CLAUDE.md, section 8 of
 * docs/agents.md): a human-approved operation outside the application.
 */
trait VectorStore {

  /**
   * The vectors stored under `keys` (with metadata, without components). Keys that do not exist are
   * absent from the result. At most the configured `max-get-keys` keys per call.
   */
  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]]

  /**
   * Writes one batch (PutVectors). The call writes the whole batch or fails; on failure nothing is
   * assumed written. PutVectors replaces an existing vector under the same key, so callers must
   * never send a key whose stored content differs (see
   * `scholarchain.storage.vectors.VectorWriter`).
   */
  def put(indexName: String, vectors: Vector[StoredVector]): Either[StorageError, Unit]
}

/**
 * The similarity-search seam behind [[VectorQueryPort]]. `filter` is already rendered to the S3
 * Vectors filter syntax by `scholarchain.storage.vectors.VectorFilters`. It does no checking of its
 * own: `scholarchain.storage.vectors.BoundedVectorQuery` is the only caller.
 */
trait VectorSearchExecutor {
  def search(
      indexName: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[ujson.Obj]
  ): Either[StorageError, Vector[RawVectorHit]]
}

/** Reads the live definition of an index (GetIndex); None when the index does not exist. */
trait VectorIndexCatalog {
  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]]
}

/**
 * Creates an index from its configured definition. Vector buckets and indexes are provisioned by
 * infra-engineer's Terraform, so there is deliberately no production implementation: only the
 * in-process fake implements this port, and the loader never creates indexes at runtime (it
 * verifies them through [[VectorIndexCatalog]] and refuses to load into a missing or different
 * index).
 */
trait VectorIndexProvisioner {
  def create(spec: VectorIndexSpec): Either[StorageError, Unit]
}

/** A filter condition on one filterable metadata key. Built only by `VectorFilters`. */
sealed trait MetadataCondition

object MetadataCondition {
  final case class Equals(key: String, value: MetadataValue) extends MetadataCondition

  /** The string key equals one of `values`; for a list key, any element equals one of them. */
  final case class AnyOf(key: String, values: Vector[String]) extends MetadataCondition
  final case class AtLeast(key: String, value: Long) extends MetadataCondition
  final case class AtMost(key: String, value: Long) extends MetadataCondition
  final case class AllOf(conditions: Vector[MetadataCondition]) extends MetadataCondition
}

/** The text reference of a result: an ordinary S3 location and the content hash of the text. */
final case class TextReference(bucket: String, key: String, sha256: String)

/** One decoded search result. `metadata` is the validated metadata map. */
final case class VectorHit(
    key: String,
    distance: Option[Double],
    text: TextReference,
    modelVersion: String,
    documentType: String,
    subjectId: String,
    metadata: Map[String, MetadataValue]
)

/** Why a vector query was refused or failed. */
sealed trait VectorQueryError {
  def message: String
}

object VectorQueryError {

  /** The logical index name is not one of the configured indexes. */
  final case class UnknownIndex(message: String) extends VectorQueryError

  /** The query vector, topK, or filter is invalid or outside its configured bound. */
  final case class InvalidQuery(message: String) extends VectorQueryError

  /** A result breaks the bound or carries metadata that fails the schema. */
  final case class MalformedResult(message: String) extends VectorQueryError

  final case class Store(error: StorageError) extends VectorQueryError {
    def message: String = error.describe
  }
}

/**
 * The bounded vector query port for runtime services and `rag`. `index` is a logical index name
 * (for example `researcher-profile-v1`); topK is at most the configured `max-top-k`; the query
 * vector must have the index's dimension. Vector similarity supplies semantic context only: graph
 * facts and metrics come from Neptune, DynamoDB, or Spark outputs.
 */
trait VectorQueryPort {
  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[MetadataCondition]
  ): Either[VectorQueryError, Vector[VectorHit]]
}

/**
 * The structured input of one vector, as the manifest loader reads it from an exported row. The
 * content cell is passed as is (for semantic summaries, the `facts` array of structs); rendering it
 * to text is the embedding stage's job, not storage's.
 */
final case class VectorSourceRow(
    index: String,
    documentType: String,
    subjectId: String,
    window: String,
    sourceKey: String,
    sourceVersion: String,
    content: CellValue,
    metadata: Map[String, CellValue]
)

/**
 * The compact filter attributes of one vector that only the renderer can know (they come from the
 * content, not from a column). Every list is optional except `sources`.
 */
final case class FilterAttributes(
    researcherIds: Vector[String],
    communityIds: Vector[String],
    topicIds: Vector[String],
    institutionIds: Vector[String],
    sources: Vector[String]
)

/**
 * One rendered and embedded chunk of a source row. `chunkId` is a core `chunk:v1:` ID and is
 * required when a row yields more than one chunk. `textFormatVersion` names the rendering template
 * version; `modelVersion` the embedding model version (both owned by rag-engineer).
 */
final case class RenderedChunk(
    chunkId: Option[String],
    text: String,
    textFormatVersion: String,
    embedding: Vector[Float],
    modelVersion: String,
    attributes: FilterAttributes
)

/**
 * Renders and embeds one source row. Implemented by the embedding stage (Phase 8, rag-engineer's
 * templates and model policy); storage never computes embeddings, chooses models, or renders text.
 * Left is a refusal with a reason; the row is then recorded as rejected.
 */
trait VectorContentProvider {
  def render(row: VectorSourceRow): Either[String, Vector[RenderedChunk]]
}
