package scholarchain.storage.ports

/**
 * A read-only view of one configured vector index, for consumers that cross-check their own
 * settings against storage (rag's `RagSettings.crossCheck`). Implemented by
 * `scholarchain.storage.config.VectorIndexSettings`; the values are exactly the configured ones.
 */
trait VectorIndexView {

  /** One of core's logical index names (`storage.vector-indexes.<logical name>`). */
  def logicalName: String

  /** The document types the loader routes into this index. */
  def documentTypes: Vector[String]

  /** The vector dimension of this index. */
  def dimension: Int
}

/**
 * A read-only view of the configured S3 Vectors bounds that a consumer must fit. Implemented by
 * `scholarchain.storage.config.S3VectorsSettings`; no value here is a default or a constant, each
 * comes from `scholarchain.storage-loader.s3vectors` (see that class for the meaning of each
 * bound).
 */
trait VectorStoreLimits {
  def maxMetadataBytes: Int
  def maxFilterableMetadataBytes: Int
  def maxMetadataKeys: Int
  def maxListValues: Int
  def maxValueBytes: Int
  def maxTextBytes: Int
  def maxTopK: Int

  /** The configured indexes, in core's logical-index order. */
  def indexes: Vector[VectorIndexView]
}

/**
 * A read-only view of the configured embedding-adapter bounds that a consumer must fit. Implemented
 * by `scholarchain.storage.config.BedrockLimits`; the values come from
 * `scholarchain.storage-loader.bedrock`.
 */
trait EmbeddingLimits {

  /** The longest embedding input (code points) the adapter accepts. */
  def maxInputChars: Int

  /** The output dimensions the configured model accepts. */
  def allowedDimensions: Set[Int]
}
