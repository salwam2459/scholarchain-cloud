package scholarchain.rag.embedding

import scholarchain.rag.EmbeddingSettings
import scholarchain.storage.ports.EmbeddingPort

/**
 * rag's model policy applied to storage's [[EmbeddingPort]] (the only embedding interface rag uses;
 * the production port is storage's Titan adapter, and rag never imports an AWS SDK).
 *
 * A port is usable only when it reports exactly the configured model version and dimensions. Every
 * vector it returns is checked: the configured dimensions, finite components, and a non-zero
 * direction (cosine needs one). An empty input, or one longer than `embedding.max-input-chars`, is
 * refused before any call. Error text never contains the input.
 */
object EmbeddingCheck {

  /** Right when `port` reports the configured model version and dimensions. */
  def compatible(port: EmbeddingPort, settings: EmbeddingSettings): Either[String, Unit] =
    if (port.modelVersion != settings.modelVersion)
      Left(
        s"the embedding port reports model version '${port.modelVersion}', the configuration is '${settings.modelVersion}'"
      )
    else if (port.dimensions != settings.dimensions)
      Left(
        s"the embedding port has ${port.dimensions} dimensions, configured ${settings.dimensions}"
      )
    else Right(())

  /** One checked embedding of `input` through `port` (one model call at most). */
  def embedOne(
      port: EmbeddingPort,
      settings: EmbeddingSettings,
      input: String
  ): Either[String, Vector[Float]] =
    for {
      _ <- compatible(port, settings)
      _ <-
        if (input == null || input.trim.isEmpty) Left("the embedding input is empty")
        else {
          val n = input.codePointCount(0, input.length)
          if (n > settings.maxInputChars)
            Left(
              s"the embedding input has $n characters, above embedding.max-input-chars ${settings.maxInputChars}"
            )
          else Right(())
        }
      result <- port.embed(input).left.map(e => s"embedding failed: ${e.describe}")
      v = result.vector
      _ <-
        if (v.size != settings.dimensions)
          Left(s"the vector has ${v.size} components, configured ${settings.dimensions}")
        else if (v.exists(f => f.isNaN || f.isInfinite))
          Left("the vector has a non-finite component")
        else if (v.forall(_ == 0f)) Left("the vector is all zeros")
        else Right(())
    } yield v
}
