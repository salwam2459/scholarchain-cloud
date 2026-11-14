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

  /**
   * The start tag of another record appeared before this record's closing tag (records never nest,
   * so this record is unclosed). Bytes end just before that start tag, which begins the next
   * record. Without this rule an unclosed record would swallow the records after it, and the result
   * would depend on the split layout.
   */
  case object Unclosed extends RecordStatus(3)

  val values: Vector[RecordStatus] = Vector(Complete, Oversize, Truncated, Unclosed)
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
 * Unclosed records: a record start tag (`<name` + delimiter, for a record element name) is
 * recognized everywhere, inside a record exactly as between records. When one appears before the
 * open record's closing tag, the open record ends there as [[RecordStatus.Unclosed]] and the new
 * record starts at that `<`. A split that starts inside the unclosed record finds the same start
 * tag first, so every record is read exactly once and the result does not depend on the split
 * points (or on whether the file is one unsplit gzip stream).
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

  /** Bytes read by a tag-name lookahead inside a record that still belong to that record. */
  private val queued = new java.util.ArrayDeque[Integer]()

  /** A record start tag found inside an unclosed record: (offset, name, delimiter byte). */
  private var pending: Option[(Long, String, Int)] = None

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

  /** After a consumed `<`: the lower-case name that follows and the byte after it (or -1). */
  private def readTagName(): (String, Int) = {
    val name = new StringBuilder
    var c = read()
    while (c >= 0 && isLowerAscii(c) && name.length <= maxNameLength) {
      name.append(c.toChar)
      c = read()
    }
    (name.toString, c)
  }

  private def isRecordStart(name: String, c: Int): Boolean =
    c >= 0 && (isXmlSpace(c) || c == '>' || c == '/') && elements.contains(name)

  private val EndOfInput = -1
  private val Interrupted = -2

  /**
   * The next byte of an open record: a byte, -1 at the end of the input, or [[Interrupted]] when a
   * record start tag begins here (it is then stored in `pending` and is not part of this record).
   */
  private def recordByte(): Int =
    if (!queued.isEmpty) queued.poll().intValue
    else {
      val b = read()
      if (b != '<') b
      else {
        val tagStart = pos - 1
        val (name, c) = readTagName()
        if (isRecordStart(name, c)) {
          pending = Some((tagStart, name, c))
          Interrupted
        } else {
          name.foreach(ch => queued.add(Integer.valueOf(ch.toInt)))
          if (c == '<') unread(c) // re-examined as a possible record start
          else if (c >= 0) queued.add(Integer.valueOf(c))
          '<'
        }
      }
    }

  /** The next record owned by this split, or None when the split is exhausted. */
  def next(): Option[ScannedRecord] = {
    var result: Option[ScannedRecord] = None
    while (result.isEmpty && !finished) {
      val start = pending
      pending = None
      start match {
        // A record that interrupted an unclosed one: owned by this split only if it starts here.
        case Some((offset, name, delimiter)) =>
          if (offset >= endPos) finished = true
          else result = Some(readRecord(offset, name, delimiter))
        case None => result = scanForRecord()
      }
    }
    result
  }

  /** Scans between records for the next record start tag owned by this split. */
  private def scanForRecord(): Option[ScannedRecord] = {
    var result: Option[ScannedRecord] = None
    while (result.isEmpty && !finished) {
      val b = read()
      if (b < 0) finished = true
      else if (b == '<') {
        val tagStart = pos - 1
        if (tagStart >= endPos) finished = true
        else {
          val (name, c) = readTagName()
          if (isRecordStart(name, c)) result = Some(readRecord(tagStart, name, c))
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

    // 1. Finish the opening tag; '>' inside a quoted attribute value does not end it. In both
    //    steps a record start tag ends the record as Unclosed (XML allows no raw '<' in a tag).
    var selfClosing = false
    var eof = false
    var interrupted = false
    if (delimiter != '>') {
      var quote = -1
      var prev = delimiter
      var done = false
      while (!done) {
        val c = recordByte()
        if (c == Interrupted) { interrupted = true; done = true }
        else if (c == EndOfInput) { eof = true; done = true }
        else {
          keep(c)
          if (quote >= 0) { if (c == quote) quote = -1 }
          else if (c == '"' || c == '\'') quote = c
          else if (c == '>') { selfClosing = prev == '/'; done = true }
          prev = c
        }
      }
    }

    // 2. Find the closing tag, XML 1.0 `ETag ::= '</' Name S? '>'`: the prefix `</name`, then any
    //    XML whitespace, then '>'. Any other byte after the full name (`</articlex>`) is not a
    //    close. '<' occurs only once in the prefix, so a mismatch restarts cleanly.
    if (!eof && !interrupted && !selfClosing) {
      val prefix = ("</" + name).getBytes(StandardCharsets.US_ASCII)
      var matched = 0
      var done = false
      while (!done) {
        val c = recordByte()
        if (c == Interrupted) { interrupted = true; done = true }
        else if (c == EndOfInput) { eof = true; done = true }
        else {
          keep(c)
          if (matched == prefix.length) {
            if (c == '>') done = true
            else if (!isXmlSpace(c)) matched = if (c == '<') 1 else 0
          } else if (c == prefix(matched)) matched += 1
          else matched = if (c == '<') 1 else 0
        }
      }
    }

    val status =
      if (interrupted) RecordStatus.Unclosed
      else if (eof) RecordStatus.Truncated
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
