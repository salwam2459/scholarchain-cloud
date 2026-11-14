package scholarchain.hadoop.dblp

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.TestSupport

class DblpRecordScannerSpec extends AnyFunSuite {

  private def scan(bytes: Array[Byte], start: Int, end: Long, max: Int = 1 << 20) = {
    val in = new ByteArrayInputStream(bytes, start, bytes.length - start)
    val s = new DblpRecordScanner(in, start.toLong, end, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector
  }

  private def summary(rs: Vector[ScannedRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, StandardCharsets.ISO_8859_1), r.status))

  private val mainBytes = TestSupport.mainDocument.getBytes(StandardCharsets.ISO_8859_1)

  test("finds every top-level record of the dump layout, whole and in order") {
    val rs = scan(mainBytes, 0, Long.MaxValue)
    assert(rs.size == TestSupport.mainRecords.size)
    rs.zip(TestSupport.mainRecords).foreach { case (r, expected) =>
      assert(new String(r.bytes, StandardCharsets.ISO_8859_1) == expected)
      assert(r.status == RecordStatus.Complete)
      assert(r.totalLength == expected.length.toLong)
      assert(mainBytes(r.offset.toInt) == '<'.toByte)
    }
    assert(
      rs.map(_.element).distinct.toSet == Set("article", "inproceedings", "www", "proceedings")
    )
  }

  test("closing and opening tags on one line (</article><inproceedings ...>) are both found") {
    val text =
      "<dblp>\n<article key=\"a/b/1\"><title>T</title>\n</article><inproceedings key=\"c/d/2\">" +
        "<title>U</title></inproceedings></dblp>"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.map(_.element) == Vector("article", "inproceedings"))
    assert(new String(rs(1).bytes, StandardCharsets.US_ASCII).startsWith("<inproceedings key"))
  }

  test("every two-way split point returns each record exactly once") {
    val all = summary(scan(mainBytes, 0, Long.MaxValue))
    (0 to mainBytes.length).foreach { k =>
      val left = summary(scan(mainBytes, 0, k.toLong))
      val right = summary(scan(mainBytes, k, mainBytes.length.toLong))
      assert(left ++ right == all, s"split at byte $k")
    }
  }

  test("three-way splits over many split points return each record exactly once") {
    val all = summary(scan(mainBytes, 0, Long.MaxValue))
    val n = mainBytes.length
    for {
      k1 <- 0 to n by 13
      k2 <- k1 to n by 29
    } {
      val parts = summary(scan(mainBytes, 0, k1.toLong)) ++
        summary(scan(mainBytes, k1, k2.toLong)) ++
        summary(scan(mainBytes, k2, n.toLong))
      assert(parts == all, s"splits at $k1 and $k2")
    }
  }

  test("a split that starts inside a record skips its tail; the earlier split reads past its end") {
    val rs = scan(mainBytes, 0, Long.MaxValue)
    val second = rs(1)
    val mid = (second.offset + 5).toInt // inside "<inproceedings"
    val left = scan(mainBytes, 0, mid.toLong)
    val right = scan(mainBytes, mid, mainBytes.length.toLong)
    assert(left.last.offset == second.offset, "the record whose '<' is before the split end")
    assert(left.last.status == RecordStatus.Complete)
    assert(right.head.offset == rs(2).offset)
  }

  test("field elements that share a prefix with a record name are not records") {
    val text = "<dblp><inproceedings key=\"c/x/1\"><booktitle>B</booktitle><title>T</title>" +
      "</inproceedings><bookish/><book key=\"b/x/2\"><title>Bk</title></book></dblp>"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.map(_.element) == Vector("inproceedings", "book"))
    assert(new String(rs(0).bytes, StandardCharsets.US_ASCII).contains("<booktitle>B</booktitle>"))
  }

  test("a '>' inside a quoted attribute value does not end the opening tag") {
    val text = "<article key=\"a/b>c/1\" note='x>y'><title>T</title></article>"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.size == 1)
    assert(new String(rs(0).bytes, StandardCharsets.US_ASCII) == text)
  }

  test("a self-closing record ends at its tag") {
    val text =
      "<dblp><article key=\"a/b/1\"/><article key=\"a/b/2\"><title>T</title></article></dblp>"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(
      rs.map(r => new String(r.bytes, StandardCharsets.US_ASCII)) ==
        Vector("<article key=\"a/b/1\"/>", "<article key=\"a/b/2\"><title>T</title></article>")
    )
  }

  test("an oversize record keeps a bounded prefix, its full length, and scanning continues") {
    val big = "<article key=\"a/b/1\"><title>" + ("x" * 500) + "</title></article>"
    val text = "<dblp>" + big + "<article key=\"a/b/2\"><title>T</title></article></dblp>"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue, max = 100)
    assert(rs.size == 2)
    assert(rs(0).status == RecordStatus.Oversize)
    assert(rs(0).bytes.length == 100)
    assert(rs(0).totalLength == big.length.toLong)
    assert(rs(1).status == RecordStatus.Complete)
  }

  test("a record cut off by the end of input is reported as truncated") {
    val text = "<dblp><article key=\"a/b/1\"><title>T</title></article><article key=\"a/b/2\"><ti"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.map(_.status) == Vector(RecordStatus.Complete, RecordStatus.Truncated))
  }

  // Repair D1: an unclosed record in the middle of the input.
  private val unclosedRecords = Vector(
    "<article key=\"a/b/1\"><title>One</title></article>",
    "<article key=\"a/b/Broken\"><author>Bro Ken</author><title>Missing close.</title>",
    "<inproceedings key=\"c/d/AfterOne\"><title>After one.</title><booktitle>B</booktitle>" +
      "</inproceedings>",
    "<article key=\"a/b/AfterTwo\"><title>After two.</title></article>",
    "<book key=\"b/c/Book\"><title>Book.</title></book>"
  )
  private val unclosedText = "<dblp>" + unclosedRecords.mkString("\n") + "\n</dblp>\n"
  private val unclosedBytes = unclosedText.getBytes(StandardCharsets.US_ASCII)

  test("repair D1: an unclosed record ends at the next record start tag; nothing is swallowed") {
    val rs = scan(unclosedBytes, 0, Long.MaxValue)
    assert(rs.map(_.offset) == unclosedRecords.map(r => unclosedText.indexOf(r).toLong))
    assert(
      rs.map(_.status) == Vector(
        RecordStatus.Complete,
        RecordStatus.Unclosed,
        RecordStatus.Complete,
        RecordStatus.Complete,
        RecordStatus.Complete
      )
    )
    // The unclosed record keeps its bytes up to (not including) the next record's '<'.
    assert(new String(rs(1).bytes, StandardCharsets.US_ASCII) == unclosedRecords(1) + "\n")
    assert(rs(1).totalLength == unclosedRecords(1).length + 1L)
    rs.drop(2).zip(unclosedRecords.drop(2)).foreach { case (r, expected) =>
      assert(new String(r.bytes, StandardCharsets.US_ASCII) == expected)
    }
  }

  test("repair D1: with an unclosed record, every two-way and small split layout reads the same") {
    val whole = summary(scan(unclosedBytes, 0, Long.MaxValue))
    (0 to unclosedBytes.length).foreach { k =>
      val parts =
        scan(unclosedBytes, 0, k.toLong) ++ scan(unclosedBytes, k, unclosedBytes.length.toLong)
      assert(summary(parts) == whole, s"split at $k")
    }
    (1 to 40).foreach { size =>
      val parts = (0 until unclosedBytes.length by size).toVector.flatMap { s =>
        scan(unclosedBytes, s, math.min(s + size, unclosedBytes.length).toLong)
      }
      assert(summary(parts) == whole, s"split size $size")
    }
  }

  test("repair D1: an opening tag left open by a missing quote is also ended by the next record") {
    val text = "<dblp><article key=\"a/b/1><title>T</title></article>" +
      "<article key=\"a/b/2\"><title>U</title></article></dblp>"
    val bytes = text.getBytes(StandardCharsets.US_ASCII)
    val whole = scan(bytes, 0, Long.MaxValue)
    assert(whole.map(_.status) == Vector(RecordStatus.Unclosed, RecordStatus.Complete))
    assert(whole(1).offset == text.indexOf("<article key=\"a/b/2\"").toLong)
    (0 to bytes.length).foreach { k =>
      val parts = scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong)
      assert(summary(parts) == summary(whole), s"split at $k")
    }
  }

  test("repair D1: an unclosed last record still runs to the end of input as truncated") {
    val text = "<dblp><article key=\"a/b/1\"><title>T</title></article>" +
      "<article key=\"a/b/2\"><title>U</title></dblp>\n"
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.map(_.status) == Vector(RecordStatus.Complete, RecordStatus.Truncated))
    assert(new String(rs(1).bytes, StandardCharsets.US_ASCII).endsWith("</dblp>\n"))
  }

  test("repair D5: an end tag with whitespace before '>' closes the record, for every split") {
    val ends = Vector("</article >", "</article\n>", "</article \t\r\n >", "</article>")
    ends.foreach { end =>
      val first = "<article key=\"a/b/1\"><title>T</title>" + end
      val second = "<article key=\"a/b/2\"><title>U</title></article>"
      val text = "<dblp>\n" + first + second + "\n</dblp>\n"
      val bytes = text.getBytes(StandardCharsets.US_ASCII)
      val whole = scan(bytes, 0, Long.MaxValue)
      assert(
        whole.map(_.status) == Vector(RecordStatus.Complete, RecordStatus.Complete),
        s"end tag ${end.replace("\n", "\\n")}"
      )
      assert(new String(whole(0).bytes, StandardCharsets.US_ASCII) == first)
      assert(new String(whole(1).bytes, StandardCharsets.US_ASCII) == second)
      (0 to bytes.length).foreach { k =>
        val parts = scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong)
        assert(summary(parts) == summary(whole), s"split at $k")
      }
    }
  }

  test("repair D5: '</articlex>', '</article x>', and '</ article>' do not close an article") {
    val notEnds = Vector("</articlex>", "</article x>", "</ article>", "</articl>", "</article/>")
    notEnds.foreach { notEnd =>
      val text = "<dblp><article key=\"a/b/1\"><title>T</title>" + notEnd +
        "<article key=\"a/b/2\"><title>U</title></article></dblp>"
      val bytes = text.getBytes(StandardCharsets.US_ASCII)
      val whole = scan(bytes, 0, Long.MaxValue)
      assert(
        whole.map(_.status) == Vector(RecordStatus.Unclosed, RecordStatus.Complete),
        s"non-end tag $notEnd"
      )
      assert(whole(1).offset == text.indexOf("<article key=\"a/b/2\"").toLong)
    }
  }

  test("UTF-8 multibyte characters pass through unchanged and never look like markup") {
    val text = "<dblp><article key=\"a/b/1\"><author>Jürgen Müller</author>" +
      "<title>漢字 and Ωmega ≤ 𝔘</title></article></dblp>"
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    val all = scan(bytes, 0, Long.MaxValue)
    assert(all.size == 1)
    assert(new String(all(0).bytes, StandardCharsets.UTF_8).contains("漢字 and Ωmega ≤ 𝔘"))
    (0 to bytes.length).foreach { k =>
      val parts = scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong)
      assert(parts.map(_.offset) == all.map(_.offset), s"split at $k")
    }
  }

  test("header, DOCTYPE, comments, and the root element are not records") {
    val text =
      "<?xml version=\"1.0\"?><!DOCTYPE dblp SYSTEM \"dblp.dtd\"><!-- <article> --><dblp>" +
        "</dblp>"
    // The comment contains "<article>": comments never occur between dblp records in the dump, but
    // if one did, the scanner would see a record start. This test pins today's behavior explicitly.
    val rs = scan(text.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue)
    assert(rs.map(_.status) == Vector(RecordStatus.Truncated))
    val clean = "<?xml version=\"1.0\"?><!DOCTYPE dblp SYSTEM \"dblp.dtd\"><dblp></dblp>"
    assert(scan(clean.getBytes(StandardCharsets.US_ASCII), 0, Long.MaxValue).isEmpty)
  }

  test("progress stays within [0, 1]") {
    val in = new ByteArrayInputStream(mainBytes)
    val s = new DblpRecordScanner(in, 0L, mainBytes.length.toLong, 1 << 20)
    while (s.next().isDefined) assert(s.progress >= 0.0f && s.progress <= 1.0f)
    assert(s.progress == 1.0f)
  }
}
