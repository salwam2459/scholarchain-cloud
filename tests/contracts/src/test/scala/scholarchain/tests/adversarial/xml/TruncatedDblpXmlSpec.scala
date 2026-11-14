package scholarchain.tests.adversarial.xml

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.dblp.*
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Phase 11, category 1: malformed and truncated DBLP XML (extends `AdversarialXmlSpec`, which
 * covers split layouts, entities, one unclosed record, and a list of malformed records).
 *
 * Requirements (modules/hadoop/docs/J01-dblp-extract.md):
 *   - R-XML-T1 "A record cut off by the end of the input is rejected as TRUNCATED_RECORD"; a cut
 *     record must never reach the normalizer as a parsed, accepted record with partial fields.
 *   - R-XML-T2 "Read complete DBLP publication records": for a dump cut at any byte, every record
 *     wholly before the cut is read Complete with exactly its bytes; at most one record (the one
 *     the cut falls in) is not Complete, and it is TRUNCATED. Nothing after the cut is invented.
 *   - R-XML-T3 a well-formed record end tag (XML 1.0 `ETag ::= '</' Name S? '>'`) closes the
 *     record.
 *   - R-XML-T4 markup inside a record that looks like a record boundary never yields a partial
 *     accept of that record.
 */
class TruncatedDblpXmlSpec extends AnyFunSuite {

  private val records: Vector[String] = Vector(
    article(
      "journals/adv/T1",
      authors(Seq("Jürgen Müller", "王伟", "محمد علي")) +
        "<title>Trunc &uuml;ber 𝔘 one.</title><year>2021</year><ee>https://doi.org/10.0000/adv.t1</ee>"
    ),
    """<inproceedings mdate="2024-01-01" key="conf/adv/T2"><author orcid="0000-0002-1825-0097">Ana Synth</author><title>Two.</title><booktitle>ADV</booktitle><year>2020</year></inproceedings>""",
    article(
      "journals/adv/T3",
      authors(Seq("Bo Example")) + "<title>Three.</title><year>2019</year>"
    )
  )

  private def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  test("R-XML-T1: every proper byte prefix of a valid record is a parse reject, never an accept") {
    records.foreach { rec =>
      assert(accepted(rec).work.title.nonEmpty, "the whole record is accepted")
      val bytes = utf8(rec)
      val accepts = (0 until bytes.length).flatMap { k =>
        // Decoding a prefix cut inside a multi-byte character gives U+FFFD, as a lenient reader
        // would; J01 decodes strictly, so this is the weaker (more permissive) input.
        val prefix = new String(bytes, 0, k, StandardCharsets.UTF_8)
        outcome(prefix) match {
          case Left(code) =>
            assert(Set("MALFORMED_XML", "UNDECLARED_ENTITY").contains(code), s"k=$k: $code")
            None
          case Right(o) => Some(k -> o)
        }
      }
      assert(accepts.isEmpty, s"prefixes of ${rec.take(60)} parsed: ${accepts.take(3)}")
    }
  }

  test(
    "R-XML-T2: a dump cut at every byte keeps earlier records Complete, the cut one TRUNCATED"
  ) {
    val doc = utf8(document(records))
    val whole = scan(doc, 0, Long.MaxValue)
    assert(whole.map(_.status).forall(_ == RecordStatus.Complete))
    assert(whole.size == records.size)
    (0 to doc.length).foreach { k =>
      val cut = java.util.Arrays.copyOf(doc, k)
      val got = scan(cut, 0, Long.MaxValue)
      val completeBefore = whole.filter(r => r.offset + r.totalLength <= k)
      val complete = got.filter(_.status == RecordStatus.Complete)
      assert(summary(complete) == summary(completeBefore), s"cut at $k: complete records differ")
      val others = got.filterNot(_.status == RecordStatus.Complete)
      assert(others.size <= 1, s"cut at $k: ${others.map(r => (r.offset, r.status))}")
      others.foreach { r =>
        assert(r.status == RecordStatus.Truncated, s"cut at $k: ${r.status}")
        assert(r == got.last, s"cut at $k: the truncated record is the last one")
        assert(whole.exists(_.offset == r.offset), s"cut at $k: invented record at ${r.offset}")
        assert(r.offset + r.totalLength == k.toLong, s"cut at $k: kept to the cut, not beyond")
        // The truncated bytes never parse into an accepted record.
        assert(outcome(new String(r.bytes, StandardCharsets.UTF_8)).isLeft, s"cut at $k")
      }
      // Every record is either read whole, or is the single truncated one, or starts after the cut
      // (or its start tag is itself cut before the delimiter, so it is not a record yet).
      whole.foreach { w =>
        val seen = got.exists(_.offset == w.offset)
        val tagCut = w.offset + w.element.length + 2 > k
        assert(seen || tagCut, s"cut at $k: record at ${w.offset} lost")
      }
    }
  }

  test("R-XML-T2: two-way splits of a truncated dump read the same records as one scan") {
    val doc = utf8(document(records))
    val k = doc.length - 40 // inside the last record
    val cut = java.util.Arrays.copyOf(doc, k)
    val expected = summary(scan(cut, 0, Long.MaxValue))
    assert(expected.last._3 == RecordStatus.Truncated)
    (0 to k).foreach { s =>
      val parts = summary(scan(cut, 0, s.toLong) ++ scan(cut, s, k.toLong))
      assert(parts == expected, s"split at $s")
    }
  }

  test("R-XML-T1: a record cut inside a 4-byte UTF-8 character is TRUNCATED and not parsed") {
    val rec = records.head
    val bytes = utf8(rec)
    val astral = utf8("𝔘")
    val at = bytes.indexOfSlice(astral.toSeq)
    assert(at > 0 && astral.length == 4)
    (1 to 3).foreach { inside =>
      val cut = java.util.Arrays.copyOf(bytes, at + inside)
      val got = scan(cut, 0, Long.MaxValue)
      assert(got.map(_.status) == Vector(RecordStatus.Truncated), s"inside=$inside")
      assert(got.head.bytes.sameElements(cut), "the kept bytes are exactly the input bytes")
    }
  }

  test("R-XML-T3: '</article >' and '</article\\n>' (well-formed end tags) close the record") {
    val base = article("journals/adv/Ws", authors(Seq("Wes Pace")) + "<title>Space end.</title>")
    val variants = Vector(
      base.dropRight("</article>".length) + "</article >",
      base.dropRight("</article>".length) + "</article\n>"
    )
    variants.foreach { v =>
      assert(accepted(v).work.title == "Space end.", "the StAX parser accepts the end tag")
      val doc = utf8(document(Seq(v, records(2))))
      val got = scan(doc, 0, Long.MaxValue)
      assert(
        got.map(r => (r.element, r.status)) ==
          Vector("article" -> RecordStatus.Complete, "article" -> RecordStatus.Complete),
        s"${v.takeRight(14).replace("\n", "\\n")}: ${got.map(r => (r.offset, r.status))}"
      )
    }
  }

  test("R-XML-T4: a closing tag inside CDATA or a comment never yields a partial accept") {
    val cases = Vector(
      "cdata" -> article(
        "journals/adv/Cd",
        authors(Seq("Cy Data")) + "<title><![CDATA[a </article> b]]> tail.</title><year>2020</year>"
      ),
      "comment" -> article(
        "journals/adv/Cm",
        authors(Seq("Co Ment")) + "<title>x <!-- </article> --> y.</title><year>2020</year>"
      )
    )
    cases.foreach { case (label, rec) =>
      val full = accepted(rec)
      val doc = utf8(document(Seq(rec, records(2))))
      val got = scan(doc, 0, Long.MaxValue)
      val first = got.head
      outcome(new String(first.bytes, StandardCharsets.UTF_8)) match {
        case Right(a: DblpOutcome.Accepted) =>
          assert(a.work.title == full.work.title, s"$label: accepted with a different title")
        case _ => () // rejected: acceptable (documented scanner limit), never partial
      }
      // The record after it is still read whole.
      assert(
        got.exists(r =>
          r.status == RecordStatus.Complete &&
            new String(r.bytes, StandardCharsets.UTF_8) == records(2)
        ),
        s"$label: the following record was lost: ${got.map(r => (r.offset, r.status))}"
      )
    }
  }

  test("R-XML-T1: a record whose end tag names another record type is MALFORMED_XML") {
    val rec =
      """<article mdate="2024-01-01" key="journals/adv/Mx"><title>T.</title></inproceedings>"""
    assert(outcome(rec) == Left("MALFORMED_XML"))
    val doc = utf8(document(Seq(rec, records(2))))
    val got = scan(doc, 0, Long.MaxValue)
    // The mismatched record runs to the next record start: UNCLOSED, and the next one is whole.
    assert(got.map(_.status) == Vector(RecordStatus.Unclosed, RecordStatus.Complete))
    assert(new String(got(1).bytes, StandardCharsets.UTF_8) == records(2))
  }

  test("R-XML-T1: a stray end tag and garbage between records are skipped, records kept") {
    val text = "</article>junk &amp; <notarecord>x</notarecord>" + records(1) + "</inproceedings>" +
      records(2)
    val got = scan(utf8(document(Seq(text))), 0, Long.MaxValue)
    assert(
      got.map(r => (r.element, r.status)) ==
        Vector("inproceedings" -> RecordStatus.Complete, "article" -> RecordStatus.Complete)
    )
    assert(
      got.map(r => new String(r.bytes, StandardCharsets.UTF_8)) == Vector(records(1), records(2))
    )
  }

  test("R-XML-T1: a nested record is UNCLOSED; duplicated fields are flagged, never silent") {
    val nested = article("journals/adv/N1", "<title>Outer.</title>" + records(2))
    val doc = utf8(document(Seq(nested)))
    val got = scan(doc, 0, Long.MaxValue)
    // Records never nest: the outer one is UNCLOSED where the inner start tag begins.
    assert(got.map(_.status) == Vector(RecordStatus.Unclosed, RecordStatus.Complete))
    assert(new String(got(1).bytes, StandardCharsets.UTF_8) == records(2))
    // Documented (DblpNormalizer): the first title is kept and MULTIPLE_TITLES is recorded.
    val twoTitles =
      article("journals/adv/N2", "<author>Two T</author><title>A.</title><title>B.</title>")
    val a = accepted(twoTitles)
    assert(a.work.title == "A.")
    assert(a.issues.contains("MULTIPLE_TITLES"), a.issues)
  }
}
