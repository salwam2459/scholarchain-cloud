package scholarchain.rag.retrieval

import scholarchain.core.TimeWindow
import scholarchain.rag.EmbeddingSettings
import scholarchain.rag.embedding.{EmbeddingCheck, EmbeddingInput}
import scholarchain.storage.ports.{EmbeddingPort, MetadataCondition, VectorHit, VectorQueryPort}
import scholarchain.storage.ports.VectorMetadataKeys

/**
 * Semantic retrieval through storage's bounded [[VectorQueryPort]]: embeds the query text through
 * storage's [[EmbeddingPort]] (the query is neutralized like any untrusted text) and asks one index
 * for its nearest documents, optionally restricted to one summary window.
 *
 * The result is ranking only. It never answers a count, a path, a component, or a bridge question;
 * those come from the graph and metric stores.
 */
final class SemanticRetriever(
    embedder: EmbeddingPort,
    settings: EmbeddingSettings,
    port: VectorQueryPort
) {

  def search(
      index: String,
      query: String,
      topK: Int,
      window: Option[TimeWindow]
  ): Either[String, Vector[VectorHit]] = {
    val input = EmbeddingInput.forQuery(query, settings.maxInputChars)
    for {
      vector <- EmbeddingCheck.embedOne(embedder, settings, input)
      hits <- port
        .query(index, vector, topK, window.map(SemanticRetriever.windowFilter))
        .left
        .map(_.message)
    } yield hits
  }
}

object SemanticRetriever {

  /**
   * Exactly the documents of one summary window. Storage's filter builder allows only range
   * operators on the number keys, so equality is a closed range on both keys (a wider window such
   * as 1964-2026 would otherwise also match its sub-windows).
   */
  def windowFilter(w: TimeWindow): MetadataCondition = {
    import MetadataCondition.{AllOf, AtLeast, AtMost}
    val s = w.startYear.toLong
    val e = w.endYear.toLong
    AllOf(
      Vector(
        AtLeast(VectorMetadataKeys.WindowStart, s),
        AtMost(VectorMetadataKeys.WindowStart, s),
        AtLeast(VectorMetadataKeys.WindowEnd, e),
        AtMost(VectorMetadataKeys.WindowEnd, e)
      )
    )
  }
}
