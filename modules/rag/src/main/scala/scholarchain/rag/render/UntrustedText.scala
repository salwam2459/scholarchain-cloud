package scholarchain.rag.render

/** An untrusted value after neutralization, and whether it was cut to the length bound. */
final case class NeutralText(value: String, truncated: Boolean)

/**
 * Neutralization of untrusted source text (titles, venue names, display names, abstracts, and
 * institution names) before it enters a rendered document (rule `untrusted-text-v1`).
 *
 * Untrusted text is data, never instructions. The rule makes it inert inside the line-oriented
 * document format and keeps it deterministic:
 *
 *   1. An unpaired surrogate becomes U+FFFD.
 *   2. Every line or paragraph separator, control character (Cc, including CR, LF, and TAB), and
 *      other whitespace becomes one ASCII space. A value can therefore never start a new document
 *      line, so it can never forge a header, a section marker, or a store-fact line.
 *   3. Invisible format characters (Cf: bidirectional overrides and isolates, zero-width
 *      characters, the byte-order mark, soft hyphens), private-use (Co), and unassigned (Cn) code
 *      points are removed, so nothing hidden survives that a reader or model could see differently.
 *   4. Runs of spaces collapse to one; the value is trimmed.
 *   5. A value longer than the bound (code points) is cut at the bound and marked
 *      [[UntrustedText.TruncationMarker]]; [[NeutralText.truncated]] records the cut.
 *
 * Quotes and backslashes are not removed here: the document codec writes every value as a JSON
 * string literal, which escapes them. No Unicode normalization form is applied (the text is kept as
 * the source wrote it, apart from the steps above).
 */
object UntrustedText {
  val Version = "untrusted-text-v1"
  val TruncationMarker = " [truncated]"

  def neutralize(text: String, maxChars: Int): NeutralText = {
    val source = Option(text).getOrElse("")
    val sb = new java.lang.StringBuilder(source.length)
    var i = 0
    while (i < source.length) {
      val cp = source.codePointAt(i)
      val width = Character.charCount(cp)
      val isLoneSurrogate =
        width == 1 && Character.isSurrogate(source.charAt(i))
      if (isLoneSurrogate) sb.append('�')
      else {
        Character.getType(cp) match {
          case Character.CONTROL | Character.LINE_SEPARATOR | Character.PARAGRAPH_SEPARATOR |
              Character.SPACE_SEPARATOR =>
            sb.append(' ')
          case Character.FORMAT | Character.PRIVATE_USE | Character.UNASSIGNED |
              Character.SURROGATE =>
            ()
          case _ =>
            if (Character.isWhitespace(cp)) sb.append(' ') else sb.appendCodePoint(cp)
        }
      }
      i += width
    }
    val collapsed = sb.toString.split(' ').iterator.filter(_.nonEmpty).mkString(" ")
    val length = collapsed.codePointCount(0, collapsed.length)
    if (length <= maxChars) NeutralText(collapsed, truncated = false)
    else {
      val end = collapsed.offsetByCodePoints(0, maxChars)
      NeutralText(collapsed.substring(0, end).trim + TruncationMarker, truncated = true)
    }
  }
}
