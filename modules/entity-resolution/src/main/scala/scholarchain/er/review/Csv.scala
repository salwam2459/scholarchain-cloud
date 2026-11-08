package scholarchain.er.review

/**
 * RFC 4180 CSV writing and reading for the review-queue files.
 *
 * Writing: records end with CRLF; a field is quoted when it contains a comma, a double quote, CR,
 * or LF, and inner double quotes are doubled. Text from source records is untrusted data, so a
 * field that starts with `=`, `+`, `-`, `@`, TAB, or CR (a spreadsheet formula trigger) is prefixed
 * with an apostrophe and quoted ([[FormulaGuard]]); [[unguard]] restores the source text. Files are
 * UTF-8 with a byte-order mark, so spreadsheet programs detect the encoding.
 */
object Csv {
  val Bom: String = "\uFEFF"
  val FormulaGuard: Char = '\''
  private val FormulaStarts = "=+-@\t\r"

  /** A formula trigger first, or an apostrophe before a guarded text (so [[unguard]] is exact). */
  def needsGuard(s: String): Boolean =
    s.nonEmpty && (FormulaStarts.indexOf(s.charAt(0).toInt) >= 0 ||
      (s.charAt(0) == FormulaGuard && needsGuard(s.substring(1))))

  def field(s: String): String = {
    val guarded = needsGuard(s)
    val text = if (guarded) s"$FormulaGuard$s" else s
    val quote = guarded || text.exists(c => c == ',' || c == '"' || c == '\n' || c == '\r')
    if (quote) "\"" + text.replace("\"", "\"\"") + "\"" else text
  }

  def record(cells: Seq[String]): String = cells.map(field).mkString(",") + "\r\n"

  /** A whole file: BOM, header record, data records. */
  def render(header: Seq[String], rows: Seq[Seq[String]]): String = {
    val sb = new StringBuilder(Bom)
    sb.append(record(header))
    rows.foreach(r => sb.append(record(r)))
    sb.toString
  }

  /** Removes the formula guard that [[field]] added to a cell. */
  def unguard(cell: String): String =
    if (cell.length >= 2 && cell.charAt(0) == FormulaGuard && needsGuard(cell.substring(1)))
      cell.substring(1)
    else cell

  /**
   * Parses RFC 4180 text (a leading BOM is skipped; CRLF or LF record ends). Left on an
   * unterminated quoted field or a quote inside an unquoted field.
   */
  def parse(text: String): Either[String, Vector[Vector[String]]] = {
    val s = if (text.startsWith(Bom)) text.substring(1) else text
    val rows = Vector.newBuilder[Vector[String]]
    var row = Vector.newBuilder[String]
    val cell = new StringBuilder
    var i = 0
    var inQuotes = false
    var cellStarted = false
    var rowPending = false
    var error: Option[String] = None
    def endCell(): Unit = { row += cell.toString; cell.clear(); cellStarted = false }
    def endRow(): Unit = {
      endCell(); rows += row.result(); row = Vector.newBuilder[String]; rowPending = false
    }
    while (i < s.length && error.isEmpty) {
      val c = s.charAt(i)
      rowPending = true
      if (inQuotes) {
        if (c == '"') {
          if (i + 1 < s.length && s.charAt(i + 1) == '"') { cell.append('"'); i += 1 }
          else inQuotes = false
        } else cell.append(c)
      } else
        c match {
          case '"' if !cellStarted && cell.isEmpty => inQuotes = true; cellStarted = true
          case '"' => error = Some(s"quote inside unquoted field at $i")
          case ',' => endCell()
          case '\r' if i + 1 < s.length && s.charAt(i + 1) == '\n' => endRow(); i += 1
          case '\n'                                                => endRow()
          case other => cell.append(other); cellStarted = true
        }
      i += 1
    }
    if (error.isDefined) Left(error.get)
    else if (inQuotes) Left("unterminated quoted field")
    else {
      if (rowPending) endRow()
      Right(rows.result())
    }
  }
}
