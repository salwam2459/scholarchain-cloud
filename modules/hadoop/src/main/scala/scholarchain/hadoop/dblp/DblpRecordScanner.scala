package scholarchain.hadoop.dblp

import java.io.{ByteArrayOutputStream, InputStream}
import java.nio.charset.StandardCharsets

/** How a scanned record ended. */
sealed abstract class RecordStatus(val code: Int)
object RecordStatus {

  /** The closing tag was found and every byte was kept. */
  case object Complete extends RecordStatus(0)

  /**
   * The closing tag was found but the record was longer than the byte bound; bytes are a prefix.
   */
  case object Oversize extends RecordStatus(1)

  /** The input ended before the closing tag (for example a byte-range prefix of the dump). */
  case object Truncated extends RecordStatus(2)

  val values: Vector[RecordStatus] = Vector(Complete, Oversize, Truncated)
  def fromCode(code: Int): RecordStatus =
    values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"status $code"))
}

/**
 * One top-level DBLP record as raw bytes.
 *
 * @param offset
 *   absolute byte offset of the record's `<` in the file
 * @param element
 *   the record element name (for example `article`)
 * @param bytes
 *   the record bytes from its `<` to the end of its closing tag (a prefix when oversize)
 * @param totalLength
 *   the full record length in bytes (also counted when bytes were not kept)
 */
final case class ScannedRecord(
    offset: Long,
    element: String,
    bytes: Array[Byte],
    totalLength: Long,
    status: RecordStatus
) {
  def text(charsetName: String): String = new String(bytes, charsetName)
}

/** The top-level element names of the dblp DTD (`<!ELEMENT dblp (...)*>`). Schema facts. */
object DblpSchema {
  val TopLevelElements: Vector[String] = Vector(
    "article",
    "inproceedings",
    "proceedings",
    "book",
    "incollection",
    "phdthesis",
    "mastersthesis",
    "www",
    "person",
    "data"
  )
}

/**
 * Finds complete top-level DBLP records in a byte range of one file, without ever splitting a
 * record.
 *
 * Split rule (the classic "owner of the opening tag" rule): a record belongs to the split whose
 * byte range `[startPos, endPos)` contains the `<` of its opening tag. The scanner starts at
 * `startPos` (the stream must already be positioned there), skips any tail of a record that began
 * before `startPos`, returns every record whose opening `<` is before `endPos`, and reads past
 * `endPos` to finish the last one. Every record is therefore returned by exactly one split,
 * whatever the split points are, including the real dump's layout where a closing and the next
 * opening tag share a line (`</incollection><incollection ...>`).
 *
 * Why this is safe for DBLP: the scanned bytes are ASCII-compatible (ISO-8859-1 or UTF-8; every
 * byte of a UTF-8 multibyte character is >= 0x80, so it never equals `<`, `/`, `>`, or a letter).
 * XML forbids a raw `<` in text and in attribute values, so `<name` followed by whitespace, `>` or
 * `/` occurs only as markup, and record elements do not nest. Field elements that share a prefix
 * with a record name (`<booktitle>` versus `<book>`) are rejected by the delimiter check.
 *
 * Memory is bounded: at most `maxRecordBytes` bytes of a record are kept; a longer record is still
 * scanned to its end and returned as [[RecordStatus.Oversize]]. The scanner holds no static state.
 */
final class DblpRecordScanner(
    input: InputStream,
    startPos: Long,
    endPos: Long,
    maxRecordBytes: Int,
    elements: Set[String] = DblpSchema.TopLevelElements.toSet
) {
  require(startPos >= 0, "startPos must be >= 0")
  require(endPos >= startPos, "endPos must be >= startPos")
  require(maxRecordBytes >= 1, "maxRecordBytes must be >= 1")

  private val maxNameLength = elements.map(_.length).max
  private val buffer = new Array[Byte](64 * 1024)
  private var bufLen = 0
  private var bufPos = 0
  private var pushedBack = -1
  private var pos: Long = startPos
  private var finished = false

  /** Absolute position of the next unread byte. */
  def position: Long = pos

  private def read(): Int =
    if (pushedBack >= 0) {
      val b = pushedBack
      pushedBack = -1
      pos += 1
      b
    } else {
      if (bufPos >= bufLen) {
        bufLen = input.read(buffer, 0, buffer.length)
        bufPos = 0
      }
      if (bufLen <= 0) { bufLen = 0; -1 }
      else {
        val b = buffer(bufPos) & 0xff
        bufPos += 1
        pos += 1
        b
      }
    }

  private def unread(b: Int): Unit = {
    pushedBack = b
    pos -= 1
  }

  private def isLowerAscii(b: Int): Boolean = b >= 'a' && b <= 'z'
  private def isXmlSpace(b: Int): Boolean = b == ' ' || b == '\t' || b == '\n' || b == '\r'

  /** The next record owned by this split, or None when the split is exhausted. */
  def next(): Option[ScannedRecord] = {
    var result: Option[ScannedRecord] = None
    while (result.isEmpty && !finished) {
      val b = read()
      if (b < 0) finished = true
      else if (b == '<') {
        val tagStart = pos - 1
        if (tagStart >= endPos) finished = true
        else {
          val name = new StringBuilder
          var c = read()
          while (c >= 0 && isLowerAscii(c) && name.length <= maxNameLength) {
            name.append(c.toChar)
            c = read()
          }
          val delimiter = c >= 0 && (isXmlSpace(c) || c == '>' || c == '/')
          if (delimiter && elements.contains(name.toString))
            result = Some(readRecord(tagStart, name.toString, c))
          else if (c >= 0) unread(c) // c may itself be '<'
        }
      }
    }
    result
  }

  /** Reads one record whose `<name` was consumed; `delimiter` is the byte after the name. */
  private def readRecord(offset: Long, name: String, delimiter: Int): ScannedRecord = {
    val kept = new ByteArrayOutputStream(math.min(maxRecordBytes, 8192))
    var total = 0L
    def keep(byte: Int): Unit = {
      if (total < maxRecordBytes) kept.write(byte)
      total += 1
    }
    keep('<')
    name.getBytes(StandardCharsets.US_ASCII).foreach(x => keep(x & 0xff))
    keep(delimiter)

    // 1. Finish the opening tag; '>' inside a quoted attribute value does not end it.
    var selfClosing = false
    var eof = false
    if (delimiter != '>') {
      var quote = -1
      var prev = delimiter
      var done = false
      while (!done) {
        val c = read()
        if (c < 0) { eof = true; done = true }
        else {
          keep(c)
          if (quote >= 0) { if (c == quote) quote = -1 }
          else if (c == '"' || c == '\'') quote = c
          else if (c == '>') { selfClosing = prev == '/'; done = true }
          prev = c
        }
      }
    }

    // 2. Find the closing tag. '<' occurs only once in the pattern, so a mismatch restarts cleanly.
    if (!eof && !selfClosing) {
      val closing = ("</" + name + ">").getBytes(StandardCharsets.US_ASCII)
      var matched = 0
      var done = false
      while (!done) {
        val c = read()
        if (c < 0) { eof = true; done = true }
        else {
          keep(c)
          if (c == closing(matched)) {
            matched += 1
            if (matched == closing.length) done = true
          } else matched = if (c == '<') 1 else 0
        }
      }
    }

    val status =
      if (eof) RecordStatus.Truncated
      else if (total > maxRecordBytes) RecordStatus.Oversize
      else RecordStatus.Complete
    if (eof) finished = true
    ScannedRecord(offset, name, kept.toByteArray, total, status)
  }

  /** Fraction of the split consumed, in [0, 1]. */
  def progress: Float =
    if (endPos == startPos || endPos == Long.MaxValue) (if (finished) 1.0f else 0.0f)
    else math.min(1.0f, (pos - startPos).toFloat / (endPos - startPos).toFloat)
}
