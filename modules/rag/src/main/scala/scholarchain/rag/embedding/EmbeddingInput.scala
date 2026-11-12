package scholarchain.rag.embedding

import scholarchain.rag.render.{RenderedDocument, UntrustedText}

/**
 * What is embedded (rule `embedding-input-v1`). The embedding input is a pure function of the
 * rendered document, so a text hash plus a model version determine the vector:
 *
 * {{{
 * <kind phrase of the template>
 * <role>: <value>        one line per semantic line, in document order
 * }}}
 *
 * Store facts (counts, metrics, component and community IDs, path hops) are deliberately NOT part
 * of the embedding input. Similarity can therefore never be driven by, or be read as, a graph
 * metric: two documents that differ only in a metric value have the same embedding. Deterministic
 * graph facts come from the graph and metric stores, never from vector similarity.
 *
 * Query text is user text; [[forQuery]] neutralizes it with the same untrusted-text rule.
 */
object EmbeddingInput {
  val Version = "embedding-input-v1"

  def of(doc: RenderedDocument, kindPhrase: String): String =
    (kindPhrase +: doc.semantic.map(l => s"${l.role}: ${l.value}")).mkString("\n")

  def forQuery(query: String, maxChars: Int): String =
    UntrustedText.neutralize(query, maxChars).value
}
