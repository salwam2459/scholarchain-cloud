package scholarchain.storage.vectors

import scholarchain.core.Sha256

/**
 * Vector keys (formula `vector-key-v1`). A key is derived only from what identifies the embedded
 * document, never from a clock, a random source, the text, or the model:
 *
 * {{{
 * vk-v1-<hex SHA-256 of "vector-key" US "v1" US logical index US document type US subject ID
 *        US window US source key US chunk ID>
 * }}}
 *
 * `US` is U+001F (no part may contain it). The window is the canonical `YYYY-YYYY` label; the
 * source key is the export's `vectorKeyColumn` value (for semantic summaries the `summaryId`, which
 * already hashes the summary version, kind, window, and subject); the chunk ID is a core
 * `chunk:v1:` ID or the empty string for an unchunked document. The key is 70 ASCII characters.
 *
 * Because neither the text nor the model version is a key part, re-embedding a document under the
 * same key is detectable: the stored text hash and model version are compared before every write
 * (see [[VectorWriter]]).
 */
object VectorKeys {
  val FormulaVersion = "vector-key-v1"
  val Prefix = "vk-v1-"
  val KeyLength: Int = Prefix.length + 64

  private val Separator = '\u001f'
  private val Pattern = "vk-v1-[0-9a-f]{64}".r

  def of(
      logicalIndex: String,
      documentType: String,
      subjectId: String,
      window: String,
      sourceKey: String,
      chunkId: Option[String]
  ): Either[String, String] = {
    val parts = Vector(logicalIndex, documentType, subjectId, window, sourceKey) ++
      Vector(chunkId.getOrElse(""))
    val named = Vector("index", "document type", "subject ID", "window", "source key", "chunk ID")
    named.zip(parts).collectFirst {
      case (n, p) if p == null                         => s"vector key $n is null"
      case (n, p) if n != "chunk ID" && p.trim.isEmpty => s"vector key $n is empty"
      case (n, p) if p.indexOf(Separator) >= 0 =>
        s"vector key $n contains the reserved separator U+001F"
    } match {
      case Some(problem) => Left(problem)
      case None =>
        Right(
          Prefix + Sha256.hexOfUtf8(
            (Vector("vector-key", "v1") ++ parts).mkString(Separator.toString)
          )
        )
    }
  }

  def isWellFormed(key: String): Boolean = key != null && Pattern.matches(key)
}
