package scholarchain.rag

import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.SourceType
import scholarchain.core.config.{ConfigLoader, ModelSettings}
import scholarchain.rag.embedding.{EmbeddingInput, EmbeddingModelVersion, EmbeddingProvider}
import scholarchain.rag.render.{DocumentTypes, FilterIds}
import scholarchain.storage.ports.{EmbeddingLimits, VectorStoreLimits}

/**
 * Embedding settings. The model ID is core's `models.embedding-model-id`; everything else comes
 * from `scholarchain.rag.embedding`. Nothing here is a default in code.
 *
 * @param credentialsProfile
 *   the AWS named profile the Bedrock adapter uses, or None for the default credential chain (an
 *   ECS task role); configured as `default-chain` for None
 * @param maxInputChars
 *   the longest embedding input (Unicode code points) a rendered document may have; a longer input
 *   is refused when the row is prepared, before any model call, and never truncated. Must not
 *   exceed storage's `bedrock.max-input-chars` ([[RagSettings.crossCheckEmbedding]]).
 *
 * There is no batch size here: storage's `EmbeddingPort` takes one input per call, and batching and
 * concurrency belong to storage's embedding queue (`embedding-queue.embed-batch-size`).
 */
final case class EmbeddingSettings(
    provider: EmbeddingProvider,
    modelId: String,
    dimensions: Int,
    normalize: Boolean,
    region: String,
    credentialsProfile: Option[String],
    maxInputChars: Int,
    modelVersion: String
)

/**
 * Rendering bounds.
 *
 * @param maxUntrustedValueChars
 *   the longest untrusted value (code points) kept in a document; longer values are cut and marked
 * @param maxLabelLines
 *   the most label-derived semantic lines of one role in a document (for example member names)
 * @param maxFilterIds
 *   the most IDs in one filter-attribute list (must not exceed storage's `max-list-values`)
 * @param maxFilterIdsTotal
 *   the most IDs in the four filter-attribute lists of one document together (rule
 *   [[scholarchain.rag.render.FilterIds]] `filter-ids-v1` says which are kept)
 * @param maxFilterableBytes
 *   the filterable-metadata budget of one document under storage's `vector-metadata-v1` size
 *   estimate (must not exceed storage's `max-filterable-metadata-bytes`); lowest-priority filter
 *   IDs are dropped until the document fits, and a document whose anchor ID alone does not fit is
 *   refused
 * @param maxDocumentBytes
 *   the largest rendered document (UTF-8 bytes; must not exceed storage's `max-text-bytes`); a
 *   larger document is refused, never truncated
 */
final case class RenderingSettings(
    maxUntrustedValueChars: Int,
    maxLabelLines: Int,
    maxFilterIds: Int,
    maxFilterIdsTotal: Int,
    maxFilterableBytes: Int,
    maxDocumentBytes: Int
)

/**
 * Chunking policy bounds ([[scholarchain.rag.render.Chunking]]).
 *
 * @param permittedAbstractSources
 *   the source datasets whose abstracts may be embedded (licensing decision); an abstract from any
 *   other source is not rendered at all
 */
final case class ChunkingSettings(
    maxChunkChars: Int,
    overlapSentences: Int,
    maxChunksPerDocument: Int,
    permittedAbstractSources: Vector[SourceType]
)

/** Bounds of the semantic context handed to the synthesis agent. */
final case class ContextSettings(
    maxItems: Int,
    maxSemanticLinesPerItem: Int,
    maxStoreFactsPerItem: Int,
    maxTextBytes: Int
)

final case class RagSettings(
    embedding: EmbeddingSettings,
    rendering: RenderingSettings,
    chunking: ChunkingSettings,
    context: ContextSettings
)

/**
 * Reads `scholarchain.rag` from the same versioned HOCON file that core's ConfigLoader reads. Every
 * key is required, `__UNSET__` is refused, and loading fails closed with every problem listed.
 *
 * {{{
 * scholarchain.rag {
 *   settings-version = 2
 *   embedding {
 *     provider = "bedrock"            # or "local-hashing" (tests only)
 *     dimensions = 1024               # must equal every index dimension
 *     normalize = true
 *     region = "us-east-1"
 *     credentials-profile = "default-chain"   # or an AWS named profile
 *     max-input-chars                 # <= storage bedrock.max-input-chars
 *   }
 *   rendering {
 *     max-untrusted-value-chars, max-label-lines, max-document-bytes,
 *     max-filter-ids, max-filter-ids-total, max-filterable-bytes
 *   }
 *   chunking {
 *     max-chunk-chars, overlap-sentences, max-chunks-per-document,
 *     permitted-abstract-sources = [ ... ]   # SourceType tokens, may be empty
 *   }
 *   context { max-items, max-semantic-lines-per-item, max-store-facts-per-item, max-text-bytes }
 * }
 * }}}
 *
 * The embedding model ID is core's `models.embedding-model-id` (SCHOLARCHAIN_EMBEDDING_MODEL_ID).
 */
object RagSettings {
  val Root = "scholarchain.rag"
  val SupportedVersions: Set[Int] = Set(2)
  val DefaultChain = "default-chain"

  private val Region = "[a-z]{2}(-[a-z]+)+-[0-9]+".r
  private val Profile = "[A-Za-z0-9_.+=@-]{1,64}".r

  def fromConfig(c: Config, models: ModelSettings): Either[Vector[String], RagSettings] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def raw(k: String): Option[String] =
      Try(c.getString(at(k)).trim).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; None
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"; None
        case Right(v) if v.isEmpty => errors += s"${at(k)}: empty"; None
        case Right(v)              => Some(v)
      }
    def int(k: String, lo: Int): Int =
      raw(k)
        .flatMap(v =>
          v.toIntOption match {
            case None              => errors += s"${at(k)}: not an integer: $v"; None
            case Some(n) if n < lo => errors += s"${at(k)}: must be >= $lo, got $n"; None
            case Some(n)           => Some(n)
          }
        )
        .getOrElse(lo)
    def bool(k: String): Boolean =
      raw(k) match {
        case Some("true")  => true
        case Some("false") => false
        case Some(v)       => errors += s"${at(k)}: not a boolean: $v"; false
        case None          => false
      }
    def strings(k: String): Vector[String] =
      Try(c.getStringList(at(k)).asScala.toVector.map(_.trim)).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; Vector.empty
        case Right(vs) =>
          if (vs.contains(ConfigLoader.Placeholder))
            errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"
          vs
      }

    val version = int("settings-version", 1)
    if (!SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"

    val provider = raw("embedding.provider").flatMap { p =>
      val found = EmbeddingProvider.fromWire(p)
      if (found.isEmpty)
        errors += s"${at("embedding.provider")}: '$p' is not one of ${EmbeddingProvider.values.map(_.wire).mkString(", ")}"
      found
    }
    val modelId = Option(models).map(_.embeddingModelId).filter(m => m != null && m.trim.nonEmpty)
    if (modelId.isEmpty) errors += "models.embedding-model-id: empty"
    val dimensions = int("embedding.dimensions", 1)
    val normalize = bool("embedding.normalize")
    val region = raw("embedding.region").getOrElse("")
    if (region.nonEmpty && !Region.matches(region))
      errors += s"${at("embedding.region")}: not an AWS Region name: '$region'"
    val profile = raw("embedding.credentials-profile") match {
      case Some(DefaultChain)            => None
      case Some(p) if Profile.matches(p) => Some(p)
      case Some(p) =>
        errors += s"${at("embedding.credentials-profile")}: '$p' is neither $DefaultChain nor a profile name"
        None
      case None => None
    }
    val maxInputChars = int("embedding.max-input-chars", 1)
    val modelVersion = (provider, modelId) match {
      case (Some(p), Some(m)) =>
        EmbeddingModelVersion.of(p, m, dimensions, normalize, EmbeddingInput.Version) match {
          case Left(e)  => errors += s"${at("embedding")}: $e"; ""
          case Right(v) => v
        }
      case _ => ""
    }

    val rendering = RenderingSettings(
      maxUntrustedValueChars = int("rendering.max-untrusted-value-chars", 16),
      maxLabelLines = int("rendering.max-label-lines", 1),
      maxFilterIds = int("rendering.max-filter-ids", 1),
      maxFilterIdsTotal = int("rendering.max-filter-ids-total", 1),
      maxFilterableBytes = int("rendering.max-filterable-bytes", 64),
      maxDocumentBytes = int("rendering.max-document-bytes", 256)
    )

    val sources = strings("chunking.permitted-abstract-sources").flatMap { s =>
      val t = SourceType.fromWire(s)
      if (t.isEmpty) errors += s"${at("chunking.permitted-abstract-sources")}: unknown source '$s'"
      t
    }
    val chunking = ChunkingSettings(
      maxChunkChars = int("chunking.max-chunk-chars", 64),
      overlapSentences = int("chunking.overlap-sentences", 0),
      maxChunksPerDocument = int("chunking.max-chunks-per-document", 1),
      permittedAbstractSources = sources.distinct
    )

    val context = ContextSettings(
      maxItems = int("context.max-items", 1),
      maxSemanticLinesPerItem = int("context.max-semantic-lines-per-item", 1),
      maxStoreFactsPerItem = int("context.max-store-facts-per-item", 0),
      maxTextBytes = int("context.max-text-bytes", 256)
    )
    if (context.maxTextBytes < rendering.maxDocumentBytes)
      errors += s"${at("context.max-text-bytes")}: ${context.maxTextBytes} is below rendering.max-document-bytes ${rendering.maxDocumentBytes}"

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        RagSettings(
          EmbeddingSettings(
            provider.get,
            modelId.get,
            dimensions,
            normalize,
            region,
            profile,
            maxInputChars,
            modelVersion
          ),
          rendering,
          chunking,
          context
        )
      )
  }

  /**
   * The problems between these settings and storage's S3 Vectors settings (empty when they fit):
   * every index has the embedding dimensions, routes exactly the document type this module renders
   * for it, and the rendering and context bounds fit storage's bounds.
   *
   * Filter budget: `rendering.max-filterable-bytes` must not exceed storage's
   * `max-filterable-metadata-bytes`, and `rendering.max-filter-ids-total` IDs at the longest
   * list-ID shape a template emits ([[FilterIds.worstCaseBytes]]) must fit both, so the byte guard
   * of [[FilterIds.select]] drops IDs only for subject IDs longer than any the templates expect.
   */
  def crossCheck(rag: RagSettings, vectors: VectorStoreLimits): Vector[String] = {
    val dims = vectors.indexes.collect {
      case i if i.dimension != rag.embedding.dimensions =>
        s"index ${i.logicalName} has dimension ${i.dimension}, the embedding model gives ${rag.embedding.dimensions}"
    }
    val routing = vectors.indexes.flatMap { i =>
      val expected = DocumentTypes.forIndex(i.logicalName)
      val unknown = i.documentTypes.filterNot(expected.contains)
      unknown.map(t =>
        s"index ${i.logicalName} routes document type $t, which rag renders for no index or for another index"
      ) ++ expected
        .filterNot(i.documentTypes.contains)
        .map(t => s"index ${i.logicalName} does not route document type $t")
    }
    val filterBudget =
      math.min(rag.rendering.maxFilterableBytes, vectors.maxFilterableMetadataBytes)
    val worst = FilterIds.worstCaseBytes(rag.rendering.maxFilterIdsTotal)
    val bounds = Vector(
      (rag.rendering.maxFilterIds > vectors.maxListValues) ->
        s"rendering.max-filter-ids ${rag.rendering.maxFilterIds} is above s3vectors.max-list-values ${vectors.maxListValues}",
      (rag.rendering.maxDocumentBytes > vectors.maxTextBytes) ->
        s"rendering.max-document-bytes ${rag.rendering.maxDocumentBytes} is above s3vectors.max-text-bytes ${vectors.maxTextBytes}",
      (rag.context.maxItems > vectors.maxTopK) ->
        s"context.max-items ${rag.context.maxItems} is above s3vectors.max-top-k ${vectors.maxTopK}",
      (rag.rendering.maxFilterableBytes > vectors.maxFilterableMetadataBytes) ->
        s"rendering.max-filterable-bytes ${rag.rendering.maxFilterableBytes} is above s3vectors.max-filterable-metadata-bytes ${vectors.maxFilterableMetadataBytes}",
      (worst > filterBudget) ->
        s"rendering.max-filter-ids-total ${rag.rendering.maxFilterIdsTotal} can need $worst filterable bytes (${FilterIds.Version} worst case), above the filterable budget $filterBudget",
      (rag.embedding.modelVersion.length > vectors.maxValueBytes) ->
        s"the model version is ${rag.embedding.modelVersion.length} bytes, above s3vectors.max-value-bytes ${vectors.maxValueBytes}"
    ).collect { case (true, m) => m }
    dims ++ routing ++ bounds
  }

  /**
   * The problems between these embedding settings and storage's Bedrock limits (empty when they
   * fit): the longest embedding input rag prepares must not exceed the longest input the adapter
   * accepts, and a Bedrock model's dimensions must be one the adapter allows.
   */
  def crossCheckEmbedding(rag: RagSettings, bedrock: EmbeddingLimits): Vector[String] =
    Vector(
      (rag.embedding.maxInputChars > bedrock.maxInputChars) ->
        s"embedding.max-input-chars ${rag.embedding.maxInputChars} is above bedrock.max-input-chars ${bedrock.maxInputChars}",
      (rag.embedding.provider == EmbeddingProvider.Bedrock &&
        !bedrock.allowedDimensions.contains(rag.embedding.dimensions)) ->
        s"embedding.dimensions ${rag.embedding.dimensions} is not one of bedrock.allowed-dimensions ${bedrock.allowedDimensions.toVector.sorted.mkString(", ")}"
    ).collect { case (true, m) => m }
}
