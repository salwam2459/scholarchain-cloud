package scholarchain.rag.embedding

import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale

import scholarchain.core.Sha256
import scholarchain.rag.EmbeddingSettings
import scholarchain.storage.ports.{EmbeddingPort, EmbeddingResult, StorageError}

/**
 * A deterministic, local, NON-SEMANTIC [[EmbeddingPort]] for tests and local smoke runs (provider
 * `local-hashing`, model ID [[LocalHashingEmbedder.ModelId]]). It hashes word unigrams and bigrams
 * into `dimensions` signed buckets (feature hashing with SHA-256) and L2-normalizes the result.
 * Text is lowercased (Locale.ROOT) and diacritics are removed before tokenizing, so it ranks by
 * shared words only. It never calls a network service; `inputTokens` is its word count.
 *
 * Its rankings are exact and reproducible, which is what local smoke assertions need; they say
 * nothing about Titan's rankings, which are checked separately with top-k tolerance.
 */
final class LocalHashingEmbedder private (val dimensions: Int, val modelVersion: String)
    extends EmbeddingPort {

  def embed(input: String): Either[StorageError, EmbeddingResult] =
    if (input == null) Left(StorageError.Permanent("local-hashing", "the embedding input is null"))
    else Right(EmbeddingResult(vectorOf(input), LocalHashingEmbedder.tokens(input).size.toLong))

  private def vectorOf(text: String): Vector[Float] = {
    val acc = new Array[Double](dimensions)
    val tokens = LocalHashingEmbedder.tokens(text)
    val features = tokens ++ tokens.zip(tokens.drop(1)).map { case (a, b) => s"$a $b" }
    features.foreach { f =>
      val h = Sha256.hex(f.getBytes(StandardCharsets.UTF_8))
      val bucket = (java.lang.Long.parseLong(h.substring(0, 8), 16) % dimensions).toInt
      val sign = if (Character.digit(h.charAt(8), 16) % 2 == 0) 1.0 else -1.0
      acc(bucket) += sign
    }
    val norm = math.sqrt(acc.map(x => x * x).sum)
    if (norm == 0.0) {
      // An input with no word characters still needs a direction: a fixed unit vector.
      Vector.tabulate(dimensions)(i => if (i == 0) 1f else 0f)
    } else acc.toVector.map(x => (x / norm).toFloat)
  }
}

object LocalHashingEmbedder {
  val ModelId = "token-hash-v1"

  /** The embedder for these settings; refused unless they name provider local-hashing. */
  def fromSettings(settings: EmbeddingSettings): Either[String, LocalHashingEmbedder] =
    if (settings.provider != EmbeddingProvider.LocalHashing)
      Left(s"provider is ${settings.provider.wire}, not ${EmbeddingProvider.LocalHashing.wire}")
    else if (settings.modelId != ModelId)
      Left(s"local-hashing model ID must be $ModelId, configured '${settings.modelId}'")
    else if (!settings.normalize) Left("local-hashing vectors are always normalized")
    else Right(new LocalHashingEmbedder(settings.dimensions, settings.modelVersion))

  private val Marks = "\\p{M}+".r
  private val NonWord = "[^\\p{L}\\p{N}]+".r

  def tokens(text: String): Vector[String] = {
    val folded = Marks.replaceAllIn(
      Normalizer.normalize(Option(text).getOrElse(""), Normalizer.Form.NFD),
      ""
    )
    NonWord.split(folded.toLowerCase(Locale.ROOT)).toVector.filter(_.nonEmpty)
  }
}
