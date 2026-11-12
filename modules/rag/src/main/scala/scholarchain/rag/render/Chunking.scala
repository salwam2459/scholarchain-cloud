package scholarchain.rag.render

import scholarchain.rag.ChunkingSettings

/**
 * Chunking policy `chunking-v1`.
 *
 * Summary documents (researcher profiles, communities, paths, paper title-and-venue summaries,
 * institution summaries) are never chunked: one source row is one document and one vector, with no
 * chunk ID. A summary document larger than `rendering.max-document-bytes`, or an embedding input
 * longer than `embedding.max-input-chars`, refuses the row; nothing is truncated.
 *
 * Abstracts (long untrusted text) are chunked, and only when their source dataset is one of
 * `chunking.permitted-abstract-sources` (a licensing decision in configuration; an abstract from
 * any other source is not rendered or embedded at all):
 *
 *   1. The abstract is neutralized ([[UntrustedText]]) without a length cut.
 *   2. It is split into sentences after `.`, `!`, or `?` followed by a space.
 *   3. Sentences are packed greedily, in order, into chunks of at most `max-chunk-chars` code
 *      points (sentences joined by one space).
 *   4. Each chunk after the first starts with the last `overlap-sentences` sentences of the chunk
 *      before it, as long as the overlap leaves room for at least one new sentence, so the split
 *      always advances.
 *   5. A sentence longer than `max-chunk-chars` is cut at the last space at or before the bound (or
 *      exactly at the bound when it has no space) into consecutive pieces.
 *   6. More than `max-chunks-per-document` chunks refuses the row.
 *
 * The split depends only on the text and the settings, so it is deterministic. Each chunk becomes
 * one document of template `paper-abstract-text-v1` whose chunk ID is core's `ChunkId.of(work ID,
 * source version, WORK, ordinal, content hash of the chunk text)`.
 */
object Chunking {
  val PolicyVersion = "chunking-v1"

  private val SentenceEnd = "(?<=[.!?]) ".r

  def split(neutralText: String, settings: ChunkingSettings): Either[String, Vector[String]] = {
    val max = settings.maxChunkChars
    def len(s: String) = s.codePointCount(0, s.length)
    val sentences = SentenceEnd
      .split(neutralText)
      .toVector
      .map(_.trim)
      .filter(_.nonEmpty)
      .flatMap(s => if (len(s) <= max) Vector(s) else hardSplit(s, max))
    if (sentences.isEmpty) Left("the abstract is empty")
    else {
      val chunks = Vector.newBuilder[Vector[String]]
      var current = Vector.empty[String]
      var i = 0
      while (i < sentences.size) {
        val s = sentences(i)
        val candidate = current :+ s
        if (current.isEmpty || len(candidate.mkString(" ")) <= max) {
          current = candidate
          i += 1
        } else {
          chunks += current
          val overlap = current.takeRight(settings.overlapSentences)
          current =
            if (overlap.nonEmpty && len((overlap :+ s).mkString(" ")) <= max) overlap
            else Vector.empty
        }
      }
      if (current.nonEmpty) chunks += current
      val out = chunks.result().map(_.mkString(" "))
      if (out.size > settings.maxChunksPerDocument)
        Left(
          s"the abstract needs ${out.size} chunks, above max-chunks-per-document ${settings.maxChunksPerDocument}"
        )
      else Right(out)
    }
  }

  private def hardSplit(sentence: String, max: Int): Vector[String] = {
    val out = Vector.newBuilder[String]
    var rest = sentence
    while (rest.codePointCount(0, rest.length) > max) {
      val bound = rest.offsetByCodePoints(0, max)
      val space = rest.lastIndexOf(' ', bound)
      val cut = if (space > 0) space else bound
      out += rest.substring(0, cut).trim
      rest = rest.substring(cut).trim
    }
    if (rest.nonEmpty) out += rest
    out.result().filter(_.nonEmpty)
  }
}
