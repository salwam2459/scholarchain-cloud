package scholarchain.rag.embedding

/**
 * The embedding providers ScholarChain knows. `Bedrock` is the production provider (Amazon Bedrock,
 * Titan Text Embeddings V2 by the human's Phase 8 decision); `LocalHashing` is the deterministic,
 * non-semantic test embedder [[LocalHashingEmbedder]]. Which one is used is configuration.
 */
sealed abstract class EmbeddingProvider(val wire: String)

object EmbeddingProvider {
  case object Bedrock extends EmbeddingProvider("bedrock")
  case object LocalHashing extends EmbeddingProvider("local-hashing")
  val values: Vector[EmbeddingProvider] = Vector(Bedrock, LocalHashing)
  def fromWire(s: String): Option[EmbeddingProvider] = values.find(_.wire == s)
}

/**
 * The parsed parts of an embedding model version string.
 *
 * @param inputFormat
 *   the version of the rule that turns a rendered document into the string that is embedded
 *   ([[EmbeddingInput.Version]])
 */
final case class EmbeddingModelVersionParts(
    provider: EmbeddingProvider,
    modelId: String,
    dimensions: Int,
    normalized: Boolean,
    inputFormat: String
)

/**
 * Embedding model versioning (formula `embedding-model-v1`).
 *
 * {{{
 * embedding-model-v1|<provider>|<model id>|dim=<dimensions>|<normalized or unnormalized>|<input format>
 * }}}
 *
 * Example (the Phase 8 production setting, values from configuration):
 * `embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1`.
 *
 * Every part that changes the vector of a given text is in the string: the provider, the model ID
 * (which carries the model's own version suffix, for example `:0`), the output dimensions, whether
 * the output is normalized, and the version of the embedding-input rule. So a change of model,
 * dimensions, normalization, or input rule always gives a new version string, and storage's
 * VectorWriter refuses to re-embed an existing key under a different version
 * (`ModelVersionConflict`): the new vectors go into a new versioned index. Parts that do not change
 * the vector are deliberately not in the string: the AWS Region and the credentials profile (the
 * same model ID is the same model in every Region) and batch sizes.
 *
 * The string is stored as the `modelVersion` metadata of every vector. It contains no whitespace
 * and no control character; `|` separates the parts and may not occur inside one.
 */
object EmbeddingModelVersion {
  val Formula = "embedding-model-v1"

  private val Token = "[A-Za-z0-9._:/@+-]+".r

  def of(
      provider: EmbeddingProvider,
      modelId: String,
      dimensions: Int,
      normalized: Boolean,
      inputFormat: String
  ): Either[String, String] =
    if (provider == null) Left("embedding provider is missing")
    else if (modelId == null || !Token.matches(modelId))
      Left(s"embedding model ID '$modelId' must be one token of [A-Za-z0-9._:/@+-]")
    else if (dimensions < 1) Left(s"embedding dimensions must be >= 1, got $dimensions")
    else if (inputFormat == null || !Token.matches(inputFormat))
      Left(s"embedding input format '$inputFormat' must be one token")
    else
      Right(
        Vector(
          Formula,
          provider.wire,
          modelId,
          s"dim=$dimensions",
          if (normalized) "normalized" else "unnormalized",
          inputFormat
        ).mkString("|")
      )

  def of(parts: EmbeddingModelVersionParts): Either[String, String] =
    of(parts.provider, parts.modelId, parts.dimensions, parts.normalized, parts.inputFormat)

  /** Parses a version string; only strings that [[of]] produces are accepted. */
  def parse(version: String): Either[String, EmbeddingModelVersionParts] = {
    val parts = Option(version).map(_.split("\\|", -1).toVector).getOrElse(Vector.empty)
    parts match {
      case Vector(Formula, p, model, dim, norm, input) =>
        val parsed = for {
          provider <- EmbeddingProvider.fromWire(p).toRight(s"unknown embedding provider '$p'")
          d <- Option(dim)
            .filter(_.startsWith("dim="))
            .flatMap(_.drop(4).toIntOption)
            .toRight(s"malformed dimensions part '$dim'")
          n <- norm match {
            case "normalized"   => Right(true)
            case "unnormalized" => Right(false)
            case other          => Left(s"malformed normalization part '$other'")
          }
        } yield EmbeddingModelVersionParts(provider, model, d, n, input)
        parsed.flatMap(ps =>
          of(ps).flatMap(canonical =>
            if (canonical == version) Right(ps)
            else Left(s"'$version' is not the canonical form '$canonical'")
          )
        )
      case _ => Left(s"'$version' is not an $Formula string")
    }
  }
}
