package scholarchain.storage.rows

import java.io.{ByteArrayInputStream, InputStream, IOException}
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.config.JsonLinesSettings
import scholarchain.storage.fakes._
import scholarchain.storage.ports._

class JsonLinesRowSourceSpec extends AnyFunSuite {
  private val W = "2001-2002"
  private val Other = "2003-2004"
  private val Columns = Vector(
    ExportColumn("id", "string"),
    ExportColumn("n", "bigint"),
    ExportColumn("year", "int"),
    ExportColumn("score", "double"),
    ExportColumn("flag", "boolean"),
    ExportColumn("tags", "array<string>"),
    ExportColumn("provenance", "struct<policyVersion:string,derivedFrom:array<string>>"),
    ExportColumn("window", "string")
  )

  private def lineFor(
      id: String,
      window: String = W,
      n: String = "9007199254740993",
      provenance: String = """{"policyVersion":"er-v1","derivedFrom":["run:v1:a"]}"""
  ): String =
    s"""{"id":"$id","n":$n,"year":2001,"score":0.5,"flag":true,"tags":["x","y"],""" +
      s""""provenance":$provenance,"window":"$window"}"""

  private val L1 = lineFor("a")
  private val L2 =
    """{"id":"b","n":null,"year":null,"score":2,"flag":false,"tags":[],""" +
      """"provenance":{"policyVersion":null,"derivedFrom":null},"window":"2001-2002"}"""

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  /**
   * A table whose copy holds `bodies` (window -> file bodies, in order); the manifest's hashes and
   * lengths are those of the bodies, and `rowsByWindow` defaults to their line counts.
   */
  final private case class Fixture(
      bodies: Vector[(String, Array[Byte])],
      rowsByWindow: Option[Map[String, Long]] = None,
      columns: Vector[ExportColumn] = Columns
  ) {
    val files: Vector[(String, Array[Byte])] = bodies.zipWithIndex.map { case ((w, b), i) =>
      s"jsonl/t/window=$w/part-0000$i-c000.json" -> b
    }
    val counts: Map[String, Long] = rowsByWindow.getOrElse(
      bodies.groupBy(_._1).map { case (w, bs) =>
        w -> bs.map(b => new String(b._2, StandardCharsets.UTF_8).count(_ == '\n').toLong).sum
      }
    )
    val copy: JsonLinesCopy = JsonLinesCopy.of(
      "jsonl/t",
      counts.values.sum,
      counts,
      files.map { case (p, b) => ExportFile(p, b.length.toLong, TestSupport.sha(b)) }.sortBy(_.path)
    )
    val table: ExportTable = ExportTable(
      "t",
      "t",
      "parquet",
      "window",
      Vector("id"),
      uniqueKey = true,
      counts.values.sum,
      counts,
      0L,
      columns,
      0L,
      0L,
      ExportTable.checksumOf(Vector.empty),
      Vector.empty,
      Some(copy)
    )
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (p, b) => m(p) = b.clone() }
      m("jsonl/t/window=2001-2002/_SUCCESS") = Array.emptyByteArray
      new InMemoryRunDirectory(m)
    }
  }

  private def read(
      fx: Fixture,
      dir: RunDirectory = null,
      maxRows: Int = 100,
      settings: JsonLinesSettings = JsonLinesFixtures.Settings,
      window: String = W
  ): Either[StorageError, Vector[ExportRow]] =
    new JsonLinesFixtures.Reader(settings).source
      .rows(Option(dir).getOrElse(fx.directory()), fx.table, window, maxRows)

  private def one(body: String): Fixture = Fixture(Vector(W -> utf8(body)))

  private def malformed(r: Either[StorageError, Vector[ExportRow]], fragment: String): Unit =
    r match {
      case Left(StorageError.Malformed(op, msg)) =>
        assert(op == JsonLinesRowSource.Operation)
        assert(msg.contains(fragment), msg)
      case other => fail(s"expected Malformed containing '$fragment', got $other")
    }

  private def integrity(r: Either[StorageError, Vector[ExportRow]], fragment: String): Unit =
    r match {
      case Left(StorageError.Integrity(_, msg)) => assert(msg.contains(fragment), msg)
      case other => fail(s"expected Integrity containing '$fragment', got $other")
    }

  test("scan delivers each verified file once, in manifest order, and fails closed on a bad file") {
    val fx = Fixture(Vector(W -> utf8(L1 + "\n"), W -> utf8(L2 + "\n" + lineFor("c") + "\n")))
    val pieces = mutable.Buffer.empty[Vector[String]]
    val src = new JsonLinesFixtures.Reader().source
    val n = src.scan(fx.directory(), fx.table, W, 100)(rs =>
      pieces += rs.map(_.at("id")).collect { case CellValue.Text(s) => s }
    )
    assert(n == Right(3L))
    assert(pieces.toVector == Vector(Vector("a"), Vector("b", "c")))
    // A tampered second file: the first file was delivered, the call fails, nothing of file 2.
    val dir = fx.directory()
    dir.files("jsonl/t/window=2001-2002/part-00001-c000.json") =
      utf8(L2 + "\n" + lineFor("x") + "\n")
    val seen = mutable.Buffer.empty[Int]
    val r = src.scan(dir, fx.table, W, 100)(rs => seen += rs.size)
    assert(r.left.exists(_.isInstanceOf[StorageError.Integrity]))
    assert(seen.toVector == Vector(1))
  }

  test("reads every file of the window in manifest order, with exact values and nested structs") {
    val fx = Fixture(
      Vector(
        W -> utf8(L1 + "\n"),
        W -> utf8(L2 + "\n"),
        Other -> utf8(lineFor("c", window = Other) + "\n")
      )
    )
    val rows = read(fx).fold(e => fail(e.describe), identity)
    assert(rows.size == 2)
    val Vector(a, b) = rows
    assert(a.at("id") == CellValue.Text("a"))
    assert(a.at("n") == CellValue.Integral(9007199254740993L), "no floating-point rounding")
    assert(a.at("year") == CellValue.Integral(2001L))
    assert(a.at("score") == CellValue.Decimal(0.5) && a.at("flag") == CellValue.Bool(true))
    assert(a.at("tags") == CellValue.Items(Vector(CellValue.Text("x"), CellValue.Text("y"))))
    assert(a.at("provenance.policyVersion") == CellValue.Text("er-v1"))
    assert(
      a.lookup("provenance.derivedFrom")
        .contains(CellValue.Items(Vector(CellValue.Text("run:v1:a"))))
    )
    assert(a.at("window") == CellValue.Text(W))
    assert(b.at("n") == CellValue.Null && b.at("score") == CellValue.Decimal(2.0))
    assert(b.lookup("provenance.policyVersion").contains(CellValue.Null))
    assert(b.at("tags") == CellValue.Items(Vector.empty))
    // The other window is read on its own, and an empty window needs no file.
    assert(read(fx, window = Other).map(_.map(_.at("id"))) == Right(Vector(CellValue.Text("c"))))
    assert(read(fx, window = "2005-2006") == Right(Vector.empty))
  }

  test("a read buffer of one byte gives the same rows") {
    val fx = Fixture(Vector(W -> utf8(L1 + "\n" + L2 + "\n")))
    assert(read(fx, settings = JsonLinesSettings(1, 4096)) == read(fx))
    assert(read(fx).map(_.size) == Right(2))
  }

  test("a v1 table (no JSON Lines copy) or an unsupported column type is refused") {
    val fx = one(L1 + "\n")
    val v1 = fx.table.copy(jsonLines = None)
    val r = new JsonLinesFixtures.Reader().source.rows(fx.directory(), v1, W, 100)
    assert(
      r.left.exists(e =>
        e.isInstanceOf[StorageError.Permanent] && e.message.contains("no JSON Lines copy")
      )
    )
    val mapType = Fixture(
      Vector(W -> utf8("""{"id":"a","m":null,"window":"2001-2002"}""" + "\n")),
      columns = Vector(
        ExportColumn("id", "string"),
        ExportColumn("m", "map<string,string>"),
        ExportColumn("window", "string")
      )
    )
    assert(
      read(mapType).left.exists(e =>
        e.isInstanceOf[StorageError.Permanent] && e.message.contains("map")
      )
    )
  }

  test("a malformed line fails closed") {
    malformed(read(one(L1 + "\n" + """{"id":""" + "\n")), "line 2: not valid JSON")
    malformed(read(one(L1 + " x\n")), "not valid JSON")
    malformed(read(one("[1,2]\n")), "one JSON object")
    malformed(read(one(L1 + "\n\n" + L2 + "\n")), "line 2: empty line")
  }

  test("a byte order mark fails closed") {
    malformed(read(one("﻿" + L1 + "\n")), "byte order mark")
    malformed(read(one("﻿" + L1)), "byte order mark")
  }

  test("a carriage return or another raw control byte fails closed") {
    malformed(read(one(L1 + "\r\n")), "carriage return")
    malformed(read(one(L1.replace("\"x\"", "\"x\ty\"") + "\n")), "raw control byte 0x09")
  }

  test("a missing final newline fails closed") {
    malformed(read(one(L1 + "\n" + L2)), "line 2: the last line has no final newline")
  }

  test("invalid UTF-8 fails closed") {
    val bytes = utf8(L1 + "\n")
    val bad = bytes.clone()
    val at = new String(bytes, StandardCharsets.UTF_8).indexOf("\"x\"") + 1
    bad(at) = 0xc3.toByte
    bad(at + 1) = 0x28.toByte
    malformed(read(Fixture(Vector(W -> bad))), "not valid UTF-8")
  }

  test("duplicate, missing, or undeclared members and missing struct fields fail closed") {
    malformed(
      read(one(L1.replace("{\"id\":\"a\",", "{\"id\":\"a\",\"id\":\"b\",") + "\n")),
      "duplicate member 'id'"
    )
    malformed(
      read(one(L1.replace("\"flag\":true,", "") + "\n")),
      "no member for declared columns flag"
    )
    malformed(
      read(one(L1.replace("{\"id\"", "{\"extra\":1,\"id\"") + "\n")),
      "undeclared members extra"
    )
    malformed(
      read(one(lineFor("a", provenance = """{"policyVersion":"er-v1"}""") + "\n")),
      "struct 'provenance' has no member for declared fields derivedFrom"
    )
    malformed(
      read(one(lineFor("a", provenance = """{"nope":"er-v1","derivedFrom":[]}""") + "\n")),
      "struct 'provenance' has no member for declared fields policyVersion"
    )
  }

  test("a value of the wrong type or outside its range fails closed") {
    malformed(read(one(lineFor("a", n = "\"7\"") + "\n")), "n: a bigint value holds a string")
    malformed(
      read(one(lineFor("a", n = "1.5") + "\n")),
      "n: a bigint value holds a fractional number"
    )
    malformed(read(one(lineFor("a", n = "9223372036854775808") + "\n")), "outside the bigint range")
    malformed(
      read(one(L1.replace("\"year\":2001", "\"year\":3000000000") + "\n")),
      "outside the int range"
    )
    malformed(
      read(one(lineFor("a", provenance = """{"policyVersion":7,"derivedFrom":[]}""") + "\n")),
      "provenance.policyVersion: a string value holds an integer"
    )
  }

  test("a line longer than max-line-bytes fails closed without buffering it") {
    malformed(
      read(one(L1 + "\n"), settings = JsonLinesSettings(7, 40)),
      "longer than jsonl.max-line-bytes 40"
    )
  }

  test("a line count that differs from rowsByWindow fails closed") {
    integrity(
      read(Fixture(Vector(W -> utf8(L1 + "\n" + L2 + "\n")), rowsByWindow = Some(Map(W -> 3L)))),
      "2 lines in 1 files, the manifest declares 3"
    )
  }

  test("a hash or length mismatch fails closed, and takes precedence over format problems") {
    val fx = one(L1 + "\n")
    val dir = fx.directory()
    val path = fx.files.head._1
    dir.files(path) = utf8(L1.replace("\"a\"", "\"z\"") + "\n")
    integrity(read(fx, dir), "declared sha256:")
    dir.files(path) = utf8(L1 + "\n" + L2 + "\n")
    integrity(read(fx, dir), "the store holds")
    dir.files(path) = utf8(L1.replace("\"a\"", "\"a") + "\n\n")
    integrity(read(fx, dir), "declared sha256:")
  }

  test("a stream longer than the declared length is not read past it") {
    val fx = one(L1 + "\n")
    val long = utf8(L1 + "\n" + L2 + "\n")
    var served = 0
    val dir = new RunDirectory {
      def describe: String = "lying"
      def source(p: String): Either[StorageError, Option[ObjectSource]] =
        Right(Some(new ObjectSource {
          def length: Long = fx.files.head._2.length.toLong
          def openStream(): InputStream = new ByteArrayInputStream(long) {
            override def read(b: Array[Byte], off: Int, len: Int): Int = {
              val n = super.read(b, off, len); if (n > 0) served += n; n
            }
          }
        }))
    }
    integrity(read(fx, dir), "streamed more")
    assert(served < long.length)
  }

  test("a missing file is NotFound") {
    val fx = one(L1 + "\n")
    val dir = fx.directory()
    dir.files.remove(fx.files.head._1)
    assert(read(fx, dir).left.exists(_.isInstanceOf[StorageError.NotFound]))
  }

  test("a row whose partition value is not the file's window fails closed") {
    integrity(
      read(one(lineFor("a", window = Other) + "\n")),
      "window is '2003-2004' in the file of window 2001-2002"
    )
  }

  test("more rows than maxRows are refused before or while reading") {
    val fx = Fixture(Vector(W -> utf8(L1 + "\n" + L2 + "\n")))
    assert(
      read(fx, maxRows = 1).left.exists(e =>
        e.isInstanceOf[StorageError.Permanent] && e.message.contains("above the bound 1")
      )
    )
    val lying = Fixture(Vector(W -> utf8(L1 + "\n" + L2 + "\n")), rowsByWindow = Some(Map(W -> 1L)))
    assert(
      read(lying, maxRows = 1).left.exists(e =>
        e.isInstanceOf[StorageError.Permanent] && e.message.contains("more lines than the bound")
      )
    )
  }

  test("a stream failure re-reads the whole file under the bounded retry budget") {
    val fx = Fixture(Vector(W -> utf8(L1 + "\n" + L2 + "\n")))
    val body = fx.files.head._2
    var failures = 1
    var opens = 0
    val dir = new RunDirectory {
      def describe: String = "flaky"
      def source(p: String): Either[StorageError, Option[ObjectSource]] =
        Right(Some(new ObjectSource {
          def length: Long = body.length.toLong
          def openStream(): InputStream = {
            opens += 1
            val fail = failures > 0
            failures -= 1
            new ByteArrayInputStream(body) {
              override def read(b: Array[Byte], off: Int, len: Int): Int =
                if (fail && pos > body.length / 2) throw new IOException("connection reset")
                else super.read(b, off, len)
            }
          }
        }))
    }
    val reader = new JsonLinesFixtures.Reader()
    val r = reader.source.rows(dir, fx.table, W, 100)
    assert(r.map(_.size) == Right(2), "partial rows of the failed attempt are discarded")
    assert(opens == 2 && reader.retries.size == 1)
    assert(reader.retries.head.error.isInstanceOf[StorageError.Transient])

    failures = 100
    opens = 0
    val again = new JsonLinesFixtures.Reader()
    val exhausted = again.source.rows(dir, fx.table, W, 100)
    val attempts = TestSupport.settings().retry.maxAttempts
    assert(exhausted.left.exists(_.isInstanceOf[StorageError.RetriesExhausted]))
    assert(opens == attempts && again.retries.size == attempts - 1)
  }
}
