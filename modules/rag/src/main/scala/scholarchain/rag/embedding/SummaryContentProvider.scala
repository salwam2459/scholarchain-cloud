package scholarchain.rag.embedding

import scholarchain.rag.RagSettings
import scholarchain.rag.render.{DocumentRenderer, LabelIndex, PreparedDocument}
import scholarchain.storage.ports.{
  EmbeddingPort,
  PreparedText,
  RenderedChunk,
  VectorContentProvider,
  VectorSourceRow,
  VectorTextProvider
}

/**
 * The rendering stage behind storage's embedding queue: renders a semantic-summary row with the
 * versioned templates and hands storage, per document, the text, template version, embedding input
 * (rule `embedding-input-v1`, a pure function of the text), and filter attributes
 * ([[scholarchain.rag.render.FilterIds]]).
 *
 * It renders only. It holds no [[EmbeddingPort]] and makes no model call, so storage's
 * `EmbeddingQueue` can compare the text hash and model version with what is already stored, and
 * skip unchanged text, before any token is spent. This is the provider the ingestion path uses
 * (services wire it as the queue's `VectorTextProvider`).
 *
 * Storage owns everything after this: text objects, vector keys, metadata, idempotency, embedding
 * calls, batching, retries, and the run ledger. This class writes nothing and calls no store.
 *
 * A refusal (Left) names the reason; storage records the row as rejected. Nothing is truncated to
 * make a row fit: an oversized document or embedding input is refused.
 */
final class SummaryContentProvider private (renderer: DocumentRenderer) extends VectorTextProvider {

  /** The rendered documents of a row (for inspection and tests). No model call. */
  def documents(row: VectorSourceRow): Either[String, Vector[PreparedDocument]] =
    renderer.render(row)

  /** Storage's [[VectorTextProvider]]: the rendered chunks of a row. No model call. */
  def prepare(row: VectorSourceRow): Either[String, Vector[PreparedText]] =
    documents(row).map(_.map(SummaryContentProvider.toPreparedText))
}

object SummaryContentProvider {

  def create(settings: RagSettings, labels: LabelIndex): SummaryContentProvider =
    new SummaryContentProvider(new DocumentRenderer(settings, labels))

  def toPreparedText(d: PreparedDocument): PreparedText =
    PreparedText(d.chunkId, d.text, d.template.id, d.embeddingInput, d.attributes)
}

/**
 * Render-then-embed for storage's direct `S3VectorsManifestLoader` ([[VectorContentProvider]]):
 * every chunk of every row is embedded through the port, with no unchanged-text check first, so a
 * rerun spends the tokens again. NOT for the ingestion path: the bounded run and services use
 * storage's `EmbeddingQueue` with [[SummaryContentProvider]] (`prepare`), which embeds only text
 * that is not already stored. Kept for small local loads and tests only.
 */
final class EagerEmbeddingContentProvider private (
    texts: SummaryContentProvider,
    settings: RagSettings,
    port: EmbeddingPort
) extends VectorContentProvider {

  def render(row: VectorSourceRow): Either[String, Vector[RenderedChunk]] =
    texts.documents(row).flatMap { docs =>
      docs.foldLeft[Either[String, Vector[RenderedChunk]]](Right(Vector.empty)) { (acc, d) =>
        acc.flatMap { done =>
          EmbeddingCheck
            .embedOne(port, settings.embedding, d.embeddingInput)
            .map(v =>
              done :+ RenderedChunk(
                d.chunkId,
                d.text,
                d.template.id,
                v,
                settings.embedding.modelVersion,
                d.attributes
              )
            )
        }
      }
    }
}

object EagerEmbeddingContentProvider {

  /** Refused unless the port reports the configured model version and dimensions. */
  def create(
      settings: RagSettings,
      labels: LabelIndex,
      port: EmbeddingPort
  ): Either[String, EagerEmbeddingContentProvider] =
    EmbeddingCheck
      .compatible(port, settings.embedding)
      .map(_ =>
        new EagerEmbeddingContentProvider(
          SummaryContentProvider.create(settings, labels),
          settings,
          port
        )
      )
}
