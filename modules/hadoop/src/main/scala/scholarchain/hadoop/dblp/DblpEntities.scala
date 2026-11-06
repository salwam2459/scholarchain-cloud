package scholarchain.hadoop.dblp

import java.util.regex.Pattern

/**
 * The general entities declared in dblp.dtd (for example `<!ENTITY uuml "&#252;">`), resolved to
 * text, and a substitution that rewrites entity references in one record so that the record can be
 * parsed on its own with DTD processing switched off.
 *
 * Every reference `&name;` other than the five XML built-ins becomes numeric character references
 * (`&#252;`), so a declared value can never inject markup. A reference to an undeclared entity is
 * an error, never silently dropped. Parameter entities (`<!ENTITY % ...>`) are ignored: they only
 * shape the DTD's content models. Declarations whose value is not plain text or numeric character
 * references are rejected when the DTD is loaded.
 */
final case class DblpEntities(values: Map[String, String]) {

  /** The record text with every non-built-in entity reference replaced, or the first problem. */
  def substitute(recordText: String): Either[String, String] = {
    val m = DblpEntities.Reference.matcher(recordText)
    val sb = new java.lang.StringBuilder(recordText.length + 16)
    var last = 0
    var problem: Option[String] = None
    while (problem.isEmpty && m.find()) {
      val name = m.group(1)
      sb.append(recordText, last, m.start())
      if (DblpEntities.BuiltIn.contains(name)) sb.append(m.group())
      else
        values.get(name) match {
          case Some(v) =>
            v.codePoints().forEach(cp => { sb.append("&#").append(cp).append(';'); () })
          case None => problem = Some(s"undeclared entity &$name;")
        }
      last = m.end()
    }
    problem match {
      case Some(p) => Left(p)
      case None =>
        sb.append(recordText, last, recordText.length)
        Right(sb.toString)
    }
  }
}

object DblpEntities {
  val BuiltIn: Set[String] = Set("amp", "lt", "gt", "quot", "apos")

  private val Reference = Pattern.compile("&([A-Za-z_][A-Za-z0-9._-]*);")
  private val Declaration =
    Pattern.compile("<!ENTITY\\s+([A-Za-z_][A-Za-z0-9._-]*)\\s+(\"([^\"]*)\"|'([^']*)')\\s*>")
  private val CharRef = Pattern.compile("&#(x[0-9A-Fa-f]+|[0-9]+);")
  private val Comment = Pattern.compile("(?s)<!--.*?-->")

  /** Resolves `&#NNN;` and `&#xHH;` in a declared value; any other `&` or `<` is an error. */
  private def resolveValue(name: String, raw: String): Either[String, String] = {
    val m = CharRef.matcher(raw)
    val sb = new java.lang.StringBuilder
    var last = 0
    var problem: Option[String] = None
    while (problem.isEmpty && m.find()) {
      sb.append(raw, last, m.start())
      val digits = m.group(1)
      val cp =
        try {
          if (digits.startsWith("x")) Integer.parseInt(digits.substring(1), 16)
          else Integer.parseInt(digits)
        } catch { case _: NumberFormatException => -1 }
      if (cp < 0 || !Character.isValidCodePoint(cp)) problem = Some(s"entity $name: bad $raw")
      else sb.appendCodePoint(cp)
      last = m.end()
    }
    problem match {
      case Some(p) => Left(p)
      case None =>
        sb.append(raw, last, raw.length)
        val text = sb.toString
        val literalPart = CharRef.matcher(raw).replaceAll("")
        if (literalPart.contains("&") || literalPart.contains("<") || text.isEmpty)
          Left(s"entity $name: value is not plain text or character references: $raw")
        else Right(text)
    }
  }

  /** Parses the general entity declarations of a DTD. Duplicate names keep the first (XML rule). */
  def fromDtd(dtdText: String): Either[String, DblpEntities] = {
    val withoutComments = Comment.matcher(dtdText).replaceAll(" ")
    val m = Declaration.matcher(withoutComments)
    val builder = scala.collection.mutable.LinkedHashMap.empty[String, String]
    var problem: Option[String] = None
    while (problem.isEmpty && m.find()) {
      val name = m.group(1)
      val raw = Option(m.group(3)).getOrElse(m.group(4))
      resolveValue(name, raw) match {
        case Left(p)  => problem = Some(p)
        case Right(v) => if (!builder.contains(name)) builder.put(name, v)
      }
    }
    problem match {
      case Some(p)                 => Left(p)
      case None if builder.isEmpty => Left("the DTD declares no general entities")
      case None                    => Right(DblpEntities(builder.toMap))
    }
  }
}
