package scholarchain.storage.rows

import java.io.{InputStream, IOException, UncheckedIOException}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.security.MessageDigest

import scala.collection.mutable

import scholarchain.core.{ExportFile, ExportTable, JsonLinesCopy, SchemaVersions}
import scholarchain.storage.config.JsonLinesSettings
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * The production [[ExportRowSource]]: reads one window of a table's JSON Lines copy (load manifest
 * `spark-load-manifest-v2`, [[JsonLinesCopy]]) through the [[RunDirectory]] port, which in a
 * deployment is an `ObjectStoreRunDirectory` over the [[ObjectStore]] port. No Spark or Parquet
 * library is involved.
 *
 * What is read: the copy's files under `<copy path>/<partition column>=<window>/`, in the
 * manifest's (ascending path) order. Nothing outside the manifest's file list is read, so Spark's
 * `_SUCCESS` and `.crc` side files are ignored.
 *
 * Verification, all before any row is returned (fail closed, typed errors):
 *
 *   - the table has a JSON Lines copy in the supported format, and every column type is one the
 *     reader maps ([[SparkType]]); else [[StorageError.Permanent]];
 *   - the window's declared row count is at most `maxRows`, and no more than `maxRows` lines are
 *     parsed; else [[StorageError.Permanent]] (the port's bound);
 *   - each file exists ([[StorageError.NotFound]]) with the declared length, both by the store's
 *     reported length and by the bytes streamed, and the streamed bytes hash to the declared
 *     SHA-256; else [[StorageError.Integrity]]. A file is never read past its declared length;
 *   - the file is UTF-8 without a byte order mark, has no carriage return or other raw control
 *     byte, every line (at most `max-line-bytes`) ends with `\n` (also the last), and there is no
 *     empty line; else [[StorageError.Malformed]];
 *   - each line is one JSON object with distinct member names whose members are exactly the table's
 *     columns, every struct object has exactly its declared fields, and every value has its
 *     column's type (integers exactly, with no floating-point rounding); else
 *     [[StorageError.Malformed]];
 *   - each row's partition column holds the window, and the window's line count equals the copy's
 *     `rowsByWindow`; else [[StorageError.Integrity]].
 *
 * When a file fails both its hash and its format, the hash failure is reported: tampering or
 * truncation is the cause to investigate.
 *
 * Mapping: JSON null is `CellValue.Null`; a struct is `CellValue.Struct` keyed by field name, so a
 * dotted path such as `provenance.policyVersion` resolves through [[ExportRow.at]]; an array is
 * `CellValue.Items`; integer columns are `Integral`, `float`/`double` are `Decimal`.
 *
 * Retries: an `IOException` while opening or streaming a file is [[StorageError.Transient]]; the
 * whole file is then read again from byte 0 (its partial rows are discarded) under `retrier`, whose
 * budget comes from configuration, and each retry is reported to `onRetry` (wired to the run ledger
 * by the composition root). Every other error is final. Reading has no side effect, so a retry or a
 * rerun returns the same rows.
 */
final class JsonLinesRowSource(
    settings: JsonLinesSettings,
    retrier: Retrier,
    onRetry: RetryAttempt => Unit
) extends ExportRowSource
    with ExportRowScanner {
  import JsonLinesRowSource._

  def rows(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  ): Either[StorageError, Vector[ExportRow]] = {
    val out = Vector.newBuilder[ExportRow]
    scan(run, table, window, maxRows)(out ++= _).map(_ => out.result())
  }

  /**
   * The same reads and checks as [[rows]], delivered one file at a time: a file's rows reach
   * `onRows` only after the whole file passed its length, hash, and format checks (a retried file
   * is read again from byte 0 and delivered once). The window's total row count is checked after
   * the last file; on any Left the caller discards what it received.
   */
  def scan(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  )(onRows: Vector[ExportRow] => Unit): Either[StorageError, Long] =
    for {
      copy <- copyOf(table)
      schema <- schemaOf(table)
      expected = Option(copy.rowsByWindow).flatMap(_.get(window)).getOrElse(0L)
      _ <-
        if (expected <= maxRows.toLong) Right(())
        else
          Left(
            StorageError.Permanent(
              Operation,
              s"${table.table}/window=$window declares $expected rows, above the bound $maxRows"
            )
          )
      prefix = s"${copy.path}/${table.partitionColumn}=$window/"
      files = copy.files.filter(f => (f ne null) && (f.path ne null) && f.path.startsWith(prefix))
      read <- files.foldLeft[Either[StorageError, Long]](Right(0L)) {
        case (Right(acc), f) =>
          retrier
            .run(Operation, onRetry)(
              readFile(run, f, table, schema, window, maxRows - acc.toInt)
            )
            .map { rs =>
              if (rs.nonEmpty) onRows(rs)
              acc + rs.size
            }
        case (left, _) => left
      }
      _ <-
        if (read == expected) Right(())
        else
          Left(
            StorageError.Integrity(
              Operation,
              s"${table.table}/window=$window: $read lines in ${files.size} files, the " +
                s"manifest declares $expected rows"
            )
          )
    } yield read

  private def copyOf(table: ExportTable): Either[StorageError, JsonLinesCopy] =
    Option(table.jsonLines).flatten.filter(_ ne null) match {
      case None =>
        Left(
          StorageError.Permanent(
            Operation,
            s"table '${table.table}' has no JSON Lines copy (a ${SchemaVersions.LoadManifestV1} " +
              s"table); this reader needs a ${SchemaVersions.LoadManifestV2} manifest"
          )
        )
      case Some(c) if !JsonLinesCopy.SupportedFormats.contains(c.format) =>
        Left(
          StorageError.Permanent(
            Operation,
            s"table '${table.table}': unsupported JSON Lines format '${c.format}'"
          )
        )
      case Some(c) if (c.files eq null) || (c.path eq null) =>
        Left(StorageError.Permanent(Operation, s"table '${table.table}': incomplete copy"))
      case Some(c) => Right(c)
    }

  private def schemaOf(table: ExportTable): Either[StorageError, Vector[(String, SparkType)]] = {
    val columns = Option(table.columns).getOrElse(Vector.empty).filter(_ ne null)
    val parsed = columns.map(c => (c.name, SparkType.parse(c.columnType)))
    parsed.collectFirst { case (n, Left(why)) => (n, why) } match {
      case Some((n, why)) =>
        Left(
          StorageError.Permanent(
            Operation,
            s"table '${table.table}' column '$n': $why; the JSON Lines reader does not map it"
          )
        )
      case None if columns.isEmpty =>
        Left(StorageError.Permanent(Operation, s"table '${table.table}' declares no columns"))
      case None => Right(parsed.collect { case (n, Right(t)) => (n, t) })
    }
  }

  /** Streams one file: hash, length, line framing, and row decoding in a single pass. */
  private def readFile(
      run: RunDirectory,
      f: ExportFile,
      table: ExportTable,
      schema: Vector[(String, SparkType)],
      window: String,
      budget: Int
  ): Either[StorageError, Vector[ExportRow]] =
    run.source(f.path) match {
      case Left(e) => Left(e)
      case Right(None) =>
        Left(StorageError.NotFound(Operation, s"${run.describe}/${f.path} does not exist"))
      case Right(Some(src)) if src.length != f.bytes =>
        Left(
          StorageError.Integrity(
            Operation,
            s"${f.path}: declared ${f.bytes} bytes, the store holds ${src.length}"
          )
        )
      case Right(Some(src)) =>
        try {
          val in = src.openStream()
          try new FileScan(f, table, schema, window, budget).run(in)
          finally in.close()
        } catch {
          case e @ (_: IOException | _: UncheckedIOException) =>
            Left(
              StorageError.Transient(
                Operation,
                s"${f.path}: ${e.getClass.getSimpleName}: ${e.getMessage}"
              )
            )
        }
    }

  final private class FileScan(
      f: ExportFile,
      table: ExportTable,
      schema: Vector[(String, SparkType)],
      window: String,
      budget: Int
  ) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val out = Vector.newBuilder[ExportRow]
    private var rowCount = 0
    private var line = new Array[Byte](math.min(settings.maxLineBytes, InitialLineBytes))
    private var lineLength = 0
    private var lineNumber = 1L
    private var problem: Option[StorageError] = None

    private def malformed(why: String): Unit =
      if (problem.isEmpty)
        problem = Some(StorageError.Malformed(Operation, s"${f.path} line $lineNumber: $why"))

    def run(in: InputStream): Either[StorageError, Vector[ExportRow]] = {
      val buf = new Array[Byte](settings.readBufferBytes)
      var total = 0L
      var r = in.read(buf)
      while (r >= 0 && total <= f.bytes) {
        if (r > 0) {
          val n = math.min(r.toLong, f.bytes + 1 - total).toInt
          digest.update(buf, 0, n)
          total += n
          if (problem.isEmpty) bytes(buf, n)
        }
        if (total <= f.bytes) r = in.read(buf)
      }
      val sha = "sha256:" + digest.digest().map(b => f"${b & 0xff}%02x").mkString
      if (total != f.bytes)
        Left(
          StorageError.Integrity(
            Operation,
            s"${f.path}: declared ${f.bytes} bytes, streamed ${
                if (total > f.bytes) "more" else total.toString
              }"
          )
        )
      else if (sha != f.sha256)
        Left(StorageError.Integrity(Operation, s"${f.path}: declared ${f.sha256}, content $sha"))
      else {
        if (problem.isEmpty && lineLength > 0) {
          if (lineNumber == 1L && startsWithBom) malformed("starts with a UTF-8 byte order mark")
          else malformed("the last line has no final newline")
        }
        problem.toLeft(out.result())
      }
    }

    private def startsWithBom: Boolean =
      lineLength >= 3 && line(0) == 0xef.toByte && line(1) == 0xbb.toByte && line(2) == 0xbf.toByte

    private def bytes(buf: Array[Byte], n: Int): Unit = {
      var i = 0
      while (i < n && problem.isEmpty) {
        val b = buf(i)
        if (b == '\n') { endOfLine(); lineNumber += 1 }
        else if (b == '\r') malformed("carriage return (CR) byte; lines must end with LF only")
        else if (b >= 0 && b < 0x20) malformed(f"raw control byte 0x$b%02x")
        else if (lineLength >= settings.maxLineBytes)
          malformed(s"longer than jsonl.max-line-bytes ${settings.maxLineBytes}")
        else {
          if (lineLength == line.length)
            line = java.util.Arrays.copyOf(line, math.min(settings.maxLineBytes, line.length * 2))
          line(lineLength) = b
          lineLength += 1
        }
        i += 1
      }
    }

    private def endOfLine(): Unit = {
      if (lineLength == 0) malformed("empty line")
      else if (lineNumber == 1L && startsWithBom) malformed("starts with a UTF-8 byte order mark")
      else if (rowCount >= budget)
        problem = Some(
          StorageError.Permanent(
            Operation,
            s"${table.table}/window=$window has more lines than the bound of the read"
          )
        )
      else
        decodeUtf8(line, lineLength).flatMap(JsonLinesRowSource.parseRow(_, schema)) match {
          case Left(why) => malformed(why)
          case Right(row) =>
            row.at(table.partitionColumn) match {
              case CellValue.Text(`window`) =>
                out += row
                rowCount += 1
              case other =>
                problem = Some(
                  StorageError.Integrity(
                    Operation,
                    s"${f.path} line $lineNumber: ${table.partitionColumn} is ${describe(other)} " +
                      s"in the file of window $window"
                  )
                )
            }
        }
      lineLength = 0
    }
  }
}

object JsonLinesRowSource {
  val Operation = "ReadJsonLines"

  /** The first line buffer; it doubles up to `max-line-bytes`. */
  private val InitialLineBytes = 8192

  private def decodeUtf8(bytes: Array[Byte], n: Int): Either[String, String] =
    try
      Right(
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, 0, n))
          .toString
      )
    catch { case e: CharacterCodingException => Left(s"not valid UTF-8 (${e.getMessage})") }

  // ---- JSON values with exact numbers and the member order of the line

  sealed private trait JV
  private case object JNull extends JV
  final private case class JStr(value: String) extends JV
  final private case class JBool(value: Boolean) extends JV
  final private case class JNum(text: String, integral: Boolean) extends JV
  final private case class JArr(items: Vector[JV]) extends JV
  final private case class JObj(fields: Vector[(String, JV)]) extends JV

  final private class DuplicateMember(name: String)
      extends RuntimeException(s"duplicate member '$name'")

  /** A ujson visitor that keeps number text (no rounding) and refuses duplicate member names. */
  private object Builder extends upickle.core.Visitor[Any, JV] {
    def visitArray(length: Int, index: Int): upickle.core.ArrVisitor[Any, JV] =
      new upickle.core.ArrVisitor[Any, JV] {
        private val items = Vector.newBuilder[JV]
        def subVisitor: upickle.core.Visitor[?, ?] = Builder
        def visitValue(v: Any, index: Int): Unit = items += v.asInstanceOf[JV]
        def visitEnd(index: Int): JV = JArr(items.result())
      }
    def visitObject(
        length: Int,
        jsonableKeys: Boolean,
        index: Int
    ): upickle.core.ObjVisitor[Any, JV] =
      new upickle.core.ObjVisitor[Any, JV] {
        private val fields = Vector.newBuilder[(String, JV)]
        private val seen = mutable.HashSet.empty[String]
        private var key: String = ""
        def visitKey(index: Int): upickle.core.Visitor[?, ?] = Builder
        def visitKeyValue(v: Any): Unit = v match {
          case JStr(k) =>
            if (!seen.add(k)) throw new DuplicateMember(k)
            key = k
          case _ => throw new IllegalArgumentException("a member name is not a string")
        }
        def subVisitor: upickle.core.Visitor[?, ?] = Builder
        def visitValue(v: Any, index: Int): Unit = fields += key -> v.asInstanceOf[JV]
        def visitEnd(index: Int): JV = JObj(fields.result())
      }
    def visitNull(index: Int): JV = JNull
    def visitFalse(index: Int): JV = JBool(false)
    def visitTrue(index: Int): JV = JBool(true)
    def visitFloat64StringParts(s: CharSequence, decIndex: Int, expIndex: Int, index: Int): JV =
      JNum(s.toString, decIndex == -1 && expIndex == -1)
    def visitFloat64(d: Double, index: Int): JV = JNum(java.lang.Double.toString(d), false)
    def visitFloat32(d: Float, index: Int): JV = JNum(java.lang.Float.toString(d), false)
    def visitInt32(i: Int, index: Int): JV = JNum(i.toString, true)
    def visitInt64(i: Long, index: Int): JV = JNum(i.toString, true)
    def visitUInt64(i: Long, index: Int): JV = JNum(java.lang.Long.toUnsignedString(i), true)
    def visitFloat64String(s: String, index: Int): JV = JNum(s, false)
    def visitString(s: CharSequence, index: Int): JV = JStr(s.toString)
    def visitChar(s: Char, index: Int): JV = JStr(s.toString)
    def visitBinary(bytes: Array[Byte], offset: Int, len: Int, index: Int): JV =
      throw new IllegalArgumentException("binary values are not JSON")
    def visitExt(tag: Byte, bytes: Array[Byte], offset: Int, len: Int, index: Int): JV =
      throw new IllegalArgumentException("extension values are not JSON")
  }

  /**
   * One line as a row of `schema`: a JSON object whose members are exactly the columns, each of its
   * column's type. Left explains the first problem (no line content is echoed).
   */
  private[rows] def parseRow(
      text: String,
      schema: Vector[(String, SparkType)]
  ): Either[String, ExportRow] =
    (try Right(ujson.transform(ujson.Readable.fromString(text), Builder))
    catch {
      case e: DuplicateMember => Left(s"not a JSON object with distinct members: ${e.getMessage}")
      case e: Exception       => Left(s"not valid JSON (${e.getClass.getSimpleName})")
    }).flatMap {
      case o: JObj => members(o, schema, "").map(cells => ExportRow(cells))
      case other   => Left(s"a line must be one JSON object, found ${kind(other)}")
    }

  private def members(
      o: JObj,
      declared: Vector[(String, SparkType)],
      at: String
  ): Either[String, Map[String, CellValue]] = {
    val where = if (at.isEmpty) "the row" else s"struct '$at'"
    val present = o.fields.map(_._1).toSet
    val missing = declared.map(_._1).filterNot(present.contains)
    val extra = o.fields.map(_._1).filterNot(n => declared.exists(_._1 == n))
    if (missing.nonEmpty)
      Left(s"$where has no member for declared ${fieldWord(at)} ${missing.mkString(", ")}")
    else if (extra.nonEmpty)
      Left(s"$where has undeclared members ${extra.mkString(", ")}")
    else {
      val values = o.fields.toMap
      declared.foldLeft[Either[String, Map[String, CellValue]]](Right(Map.empty)) {
        case (Right(acc), (n, t)) =>
          cell(values(n), t, if (at.isEmpty) n else s"$at.$n").map(v => acc + (n -> v))
        case (left, _) => left
      }
    }
  }

  private def fieldWord(at: String): String = if (at.isEmpty) "columns" else "fields"

  private def cell(v: JV, t: SparkType, path: String): Either[String, CellValue] =
    (v, t) match {
      case (JNull, _)                      => Right(CellValue.Null)
      case (JStr(s), SparkType.StringType) => Right(CellValue.Text(s))
      case (JNum(text, true), SparkType.IntegralType(name, lo, hi)) =>
        text.toLongOption.filter(n => n >= lo && n <= hi) match {
          case Some(n) => Right(CellValue.Integral(n))
          case None    => Left(s"$path: $text is outside the $name range")
        }
      case (JNum(text, _), SparkType.FractionalType(_)) =>
        text.toDoubleOption.filter(d => !d.isNaN && !d.isInfinite) match {
          case Some(d) => Right(CellValue.Decimal(d))
          case None    => Left(s"$path: $text is not a finite number")
        }
      case (JBool(b), SparkType.BooleanType) => Right(CellValue.Bool(b))
      case (JArr(items), SparkType.ArrayType(element)) =>
        items.zipWithIndex
          .foldLeft[Either[String, Vector[CellValue]]](Right(Vector.empty)) {
            case (Right(acc), (x, i)) => cell(x, element, s"$path[$i]").map(acc :+ _)
            case (left, _)            => left
          }
          .map(CellValue.Items(_))
      case (o: JObj, s: SparkType.StructType) => members(o, s.fields, path).map(CellValue.Struct(_))
      case (other, _) => Left(s"$path: a ${t.simpleString} value holds ${kind(other)}")
    }

  private def kind(v: JV): String = v match {
    case JNull          => "null"
    case JStr(_)        => "a string"
    case JBool(_)       => "a boolean"
    case JNum(_, true)  => "an integer"
    case JNum(_, false) => "a fractional number"
    case JArr(_)        => "an array"
    case JObj(_)        => "an object"
  }

  private def describe(c: CellValue): String = c match {
    case CellValue.Text(s) => s"'${s.take(64)}'"
    case CellValue.Null    => "null"
    case other             => other.getClass.getSimpleName
  }
}
