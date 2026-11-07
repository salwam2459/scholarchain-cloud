package scholarchain.tests.hadoop

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.dblp.*
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Adversarial XML input for J01 (DBLP record input format, entities, parser, normalizer).
 *
 * Requirements covered (docs/agent-runs/phase-04/prompt.md,
 * modules/hadoop/docs/J01-dblp-extract.md):
 *   - R-XML-1 "Read complete DBLP publication records without splitting an XML record across
 *     mappers"; J01 contract: "Every record therefore reaches exactly one mapper, for any split
 *     points."
 *   - R-XML-2 J01 contract: "Every non-built-in `&name;` becomes numeric character references, and
 *     an undeclared entity is rejected as `UNDECLARED_ENTITY`"; DTD support and external entities
 *     are off.
 *   - R-XML-3 Malformed records are rejected as `MALFORMED_XML`; records cut off by the end of the
 *     input are `TRUNCATED_RECORD`; records over `max-record-bytes` are `OVERSIZE_RECORD`.
 */
class AdversarialXmlSpec extends AnyFunSuite {

  // ------------------------------------------------------------------ split boundaries

  /** Records chosen to sit on, straddle, and resemble split boundaries and record markup. */
  private val hostileRecords: Vector[String] = Vector(
    // 0: '>' and the other quote character inside quoted attribute values
    """<article mdate="2024-01-01" key="journals/adv/A1" note='a>b "q"' extra="x>y"><author>Ana Synth</author><title>Quoted &gt; attributes.</title><year>2020</year></article>""",
    // 1: shares a line with 0; <booktitle> must not be taken for <book>
    """<inproceedings mdate="2024-01-01" key="conf/adv/B2"><author>Bo Example</author><title>Booktitle trap.</title><booktitle>BOOK</booktitle><year>2021</year></inproceedings>""",
    // 2: a real <book> record
    """<book mdate="2024-01-01" key="books/adv/C3"><author>Cy Fixture</author><title>Book.</title><year>2019</year></book>""",
    // 3: multibyte UTF-8 in every field, including a 4-byte character
    """<article mdate="2024-01-01" key="journals/adv/D4"><author>Jürgen Müller</author><author>王伟</author><author>محمد علي</author><title>漢字 Ωmega 𝔘 ≤ naïve.</title><year>2022</year></article>""",
    // 4: escaped markup in text that spells a record start tag
    """<article mdate="2024-01-01" key="journals/adv/E5"><author>Eve Sample</author><title>Escaped &lt;article key="fake"&gt; text.</title><year>2018</year></article>""",
    // 5: a self-closing top-level record
    """<data mdate="2024-01-01" key="data/adv/F6"/>""",
    // 6: a field element whose name starts with a record name, and a near-miss closing tag
    """<article mdate="2024-01-01" key="journals/adv/G7"><author>Gus Test</author><articlex>x</articlex><title>Near-miss closing tags.</title><year>2017</year></article>""",
    // 7: a long title so that small splits fall deep inside one record
    s"""<inproceedings mdate="2024-01-01" key="conf/adv/H8"><author>Hal Long</author><title>${"Long " * 60}title.</title><year>2016</year></inproceedings>"""
  )

  private val hostileDoc: Array[Byte] = document(hostileRecords).getBytes(StandardCharsets.UTF_8)

  test("R-XML-1: a whole-file scan finds each hostile record whole, complete, and in order") {
    val all = scan(hostileDoc, 0, Long.MaxValue)
    assert(
      all.map(_.element) ==
        Vector(
          "article",
          "inproceedings",
          "book",
          "article",
          "article",
          "data",
          "article",
          "inproceedings"
        )
    )
    assert(all.forall(_.status == RecordStatus.Complete))
    all.zip(hostileRecords).foreach { case (r, expected) =>
      assert(new String(r.bytes, StandardCharsets.UTF_8) == expected)
      assert(r.totalLength == expected.getBytes(StandardCharsets.UTF_8).length.toLong)
      assert(hostileDoc(r.offset.toInt) == '<'.toByte)
    }
  }

  test("R-XML-1: fixed split sizes of 1 to 97 bytes read every record exactly once") {
    val all = summary(scan(hostileDoc, 0, Long.MaxValue))
    assert(all.size == hostileRecords.size)
    (1 to 97).foreach { size =>
      val parts = summary(scanSplits(hostileDoc, fixedSplits(hostileDoc.length, size)))
      assert(parts == all, s"split size $size")
    }
  }

  test("R-XML-1: splits that end exactly on, just before, and just after each record's '<'") {
    val all = scan(hostileDoc, 0, Long.MaxValue)
    val expected = summary(all)
    for {
      r <- all
      d <- -2 to 2
    } {
      val k = (r.offset + d).toInt
      val parts =
        summary(scan(hostileDoc, 0, k.toLong) ++ scan(hostileDoc, k, hostileDoc.length.toLong))
      assert(parts == expected, s"split at ${r.offset} + $d")
    }
  }

  test("R-XML-1: 2000 seeded random four-way split layouts read every record exactly once") {
    val all = summary(scan(hostileDoc, 0, Long.MaxValue))
    val rnd = new scala.util.Random(441L)
    (1 to 2000).foreach { _ =>
      val cuts = Vector.fill(3)(rnd.nextInt(hostileDoc.length + 1)).sorted
      val bounds = (0 +: cuts) :+ hostileDoc.length
      val splits = bounds.sliding(2).map(v => (v(0), v(1).toLong)).toVector
      assert(summary(scanSplits(hostileDoc, splits)) == all, s"cuts $cuts")
    }
  }

  test("R-XML-3: an unclosed final record before </dblp> is one TRUNCATED record for any split") {
    val recs = Vector(hostileRecords(0), hostileRecords(1)) :+
      """<article mdate="2024-01-01" key="journals/adv/Unclosed"><author>Una Closed</author><title>Never closed."""
    val bytes = document(recs).getBytes(StandardCharsets.UTF_8)
    val all = scan(bytes, 0, Long.MaxValue)
    assert(
      all.map(_.status) == Vector(
        RecordStatus.Complete,
        RecordStatus.Complete,
        RecordStatus.Truncated
      )
    )
    assert(
      new String(all(2).bytes, StandardCharsets.UTF_8)
        .startsWith("<article mdate=\"2024-01-01\" key=\"journals/adv/Unclosed\"")
    )
    assert(new String(all(2).bytes, StandardCharsets.UTF_8).endsWith("</dblp>\n"), "kept to EOF")
    val expected = summary(all)
    (0 to bytes.length).foreach { k =>
      val parts = summary(scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong))
      assert(parts == expected, s"split at $k")
    }
  }

  test(
    "R-XML-3: an unclosed record at EOF with no </dblp> at all is TRUNCATED, nothing else lost"
  ) {
    val text = hostileRecords(0) + "<article key=\"journals/adv/Eof\"><title>T</ti"
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    val all = scan(bytes, 0, Long.MaxValue)
    assert(
      all.map(r => (r.offset, r.status)) ==
        Vector(
          (0L, RecordStatus.Complete),
          (hostileRecords(0).getBytes(StandardCharsets.UTF_8).length.toLong, RecordStatus.Truncated)
        )
    )
  }

  /**
   * An article whose closing tag is missing, followed by valid records of another and of the same
   * type. Expected by R-XML-1: the set of records read does not depend on the split layout, and the
   * valid records after the broken one are still read (as records, or at worst as rejects).
   */
  private val unclosedMiddle: Vector[String] = Vector(
    hostileRecords(0),
    """<article mdate="2024-01-01" key="journals/adv/Broken"><author>Bro Ken</author><title>Missing close.</title>""",
    """<inproceedings mdate="2024-01-01" key="conf/adv/AfterOne"><author>Af Ter</author><title>After one.</title><year>2020</year></inproceedings>""",
    """<article mdate="2024-01-01" key="journals/adv/AfterTwo"><author>Af Ter Two</author><title>After two.</title><year>2020</year></article>""",
    hostileRecords(2)
  )

  private def offsetsOf(doc: String, records: Seq[String]): Vector[Long] = {
    val bytes = doc.getBytes(StandardCharsets.UTF_8)
    val s = new String(bytes, StandardCharsets.ISO_8859_1)
    records
      .map(r =>
        s.indexOf(new String(r.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1))
          .toLong
      )
      .toVector
  }

  test(
    "R-XML-1: with an unclosed record in the middle, every split layout reads the same records"
  ) {
    val text = document(unclosedMiddle)
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    val whole = scan(bytes, 0, Long.MaxValue).map(_.offset)
    val differing = (0 to bytes.length).filter { k =>
      (scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong)).map(_.offset) != whole
    }
    assert(
      differing.isEmpty,
      s"whole-file offsets $whole differ from ${differing.size} two-way layouts, first at byte " +
        s"${differing.headOption.getOrElse(-1)}: " +
        differing.headOption
          .map(k => (scan(bytes, 0, k.toLong) ++ scan(bytes, k, bytes.length.toLong)).map(_.offset))
          .getOrElse(Vector.empty)
    )
  }

  test("R-XML-1: valid records after an unclosed record are not swallowed into it (none lost)") {
    val text = document(unclosedMiddle)
    val offs = offsetsOf(text, unclosedMiddle)
    val whole = scan(text.getBytes(StandardCharsets.UTF_8), 0, Long.MaxValue)
    val found = whole.map(_.offset)
    // Evidence for the report: what the record that starts at the unclosed one became.
    val broken = whole.find(_.offset == offs(1))
    val evidence = broken.map { r =>
      val txt = new String(r.bytes, StandardCharsets.UTF_8)
      s"record at ${r.offset}: status ${r.status}, ${r.totalLength} bytes, ends with " +
        s"'${txt.takeRight(40)}', J01 outcome ${outcome(txt).left.getOrElse("parsed")}"
    }
    val clue = s"read $found; ${evidence.getOrElse("no record at the unclosed offset")}"
    assert(found.contains(offs(2)), s"conf/adv/AfterOne at ${offs(2)} not read; $clue")
    assert(found.contains(offs(3)), s"journals/adv/AfterTwo at ${offs(3)} not read; $clue")
  }

  test("R-XML-3: an oversize record (max-record-bytes from config + 1) is bounded at any split") {
    val max = confInt(MaxRecordBytesKey)
    val head = """<article mdate="2024-01-01" key="journals/adv/Huge"><title>"""
    val tail = "</title></article>"
    val big = head + ("x" * (max + 1 - head.length - tail.length)) + tail
    assert(big.length == max + 1)
    val text = hostileRecords(0) + big + hostileRecords(1)
    val bytes = text.getBytes(StandardCharsets.UTF_8)
    val all = scan(bytes, 0, Long.MaxValue, max)
    assert(
      all.map(_.status) == Vector(
        RecordStatus.Complete,
        RecordStatus.Oversize,
        RecordStatus.Complete
      )
    )
    assert(all(1).bytes.length == max)
    assert(all(1).totalLength == (max + 1).toLong)
    val start = all(1).offset.toInt
    val expected = summary(all)
    Vector(
      start - 1,
      start,
      start + 1,
      start + max / 2,
      start + max,
      start + max + 1,
      start + max + 2
    )
      .foreach { k =>
        val parts =
          summary(scan(bytes, 0, k.toLong, max) ++ scan(bytes, k, bytes.length.toLong, max))
        assert(parts == expected, s"split at $k")
      }
  }

  // ------------------------------------------------------------------ entities

  test("R-XML-2: DTD named entities and decimal, hex, and astral references decode exactly") {
    val a = accepted(
      article(
        "journals/adv/Ent1",
        "<author>J&uuml;rgen M&ouml;ller-&Auml;rger</author><author>&#74;os&#xE9; Gro&szlig;</author>" +
          "<title>&frakU;nicode &#x1D518; and caf&eacute; &amp; more.</title><year>2020</year>"
      )
    )
    assert(a.work.authors.map(_.rawName) == Vector("Jürgen Möller-Ärger", "José Groß"))
    assert(a.work.title == "𝔘nicode 𝔘 and café & more.")
    assert(a.work.authors.map(_.normalizedName) == Vector("jurgen moller arger", "jose groß"))
  }

  test("R-XML-2: an undeclared entity is UNDECLARED_ENTITY, names are case-sensitive") {
    assert(
      outcome(article("journals/adv/Ent2", "<author>A &nope; B</author><title>T.</title>")) ==
        Left("UNDECLARED_ENTITY")
    )
    // Only `uuml` is declared; `Uuml` is a different, undeclared entity.
    assert(
      outcome(article("journals/adv/Ent3", "<author>&Uuml;ber</author><title>T.</title>")) ==
        Left("UNDECLARED_ENTITY")
    )
    val reason =
      parser.parse(article("journals/adv/Ent2", "<title>&nope;</title>")).left.toOption.get
    assert(reason.code == "UNDECLARED_ENTITY" && reason.message.contains("&nope;"))
  }

  test("R-XML-2: an external (SYSTEM) entity is never declared, so it is UNDECLARED_ENTITY") {
    assert(!entities.values.contains("xxe"))
    assert(
      outcome(article("journals/adv/Xxe", "<title>&xxe;</title>")) == Left("UNDECLARED_ENTITY")
    )
  }

  test("R-XML-2: an entity whose value spells markup cannot inject an element") {
    val a = accepted(
      article(
        "journals/adv/Inj",
        "<author>Real Person</author><title>Before &inj; after &lt2;b&gt;.</title>"
      )
    )
    assert(a.work.authors.map(_.rawName) == Vector("Real Person"))
    assert(a.work.title == "Before <author>Injected Person</author> after <b>.")
  }

  test("R-XML-2: a built-in entity followed by a name is literal text, not a second expansion") {
    val a = accepted(article("journals/adv/Amp", "<title>&amp;uuml; stays &amp;#252;.</title>"))
    assert(a.work.title == "&uuml; stays &#252;.")
  }

  test("R-XML-2: a DTD whose entity refers to another entity is refused at load (no expansion)") {
    val laughs = "<!ENTITY lol \"lol\"><!ENTITY lol2 \"&lol;&lol;&lol;\">"
    assert(DblpEntities.fromDtd(laughs).isLeft)
    val badCodePoint = "<!ENTITY ok \"&#65;\"><!ENTITY bad \"&#x110000;\">"
    assert(DblpEntities.fromDtd(badCodePoint).isLeft)
  }

  test("R-XML-3: invalid numeric character references are MALFORMED_XML") {
    Vector("&#0;", "&#x0;", "&#xD800;", "&#x110000;", "&#xFFFE;", "&#99999999999;").foreach { ref =>
      assert(
        outcome(article("journals/adv/Ncr", s"<title>bad $ref ref.</title>")) == Left(
          "MALFORMED_XML"
        ),
        ref
      )
    }
  }

  test("R-XML-3: a bare or unterminated ampersand is MALFORMED_XML") {
    assert(
      outcome(article("journals/adv/Bare", "<title>Tom & Jerry.</title>")) == Left("MALFORMED_XML")
    )
    assert(
      outcome(article("journals/adv/Semi", "<title>M&uuml ller.</title>")) == Left("MALFORMED_XML")
    )
  }

  // ------------------------------------------------------------------ malformed records

  test("R-XML-3: structurally malformed records are MALFORMED_XML, never partial accepts") {
    val cases = Vector(
      "mismatched field tags" -> article("journals/adv/M1", "<title>T.</year>"),
      "duplicate attribute" -> """<article key="journals/adv/M2" key="journals/adv/M2b"><title>T.</title></article>""",
      "unquoted attribute" -> """<article key=journals/adv/M3><title>T.</title></article>""",
      "unclosed inline element" -> article("journals/adv/M4", "<title>A <i>b.</title>"),
      "second root after the record" ->
        (article("journals/adv/M5", "<title>T.</title>") + "<article key=\"journals/adv/M6\"/>"),
      "text after the record" -> (article("journals/adv/M7", "<title>T.</title>") + "trailing"),
      "record cut before its closing tag" -> """<article key="journals/adv/M8"><title>T.</title>""",
      "DOCTYPE with an internal subset" ->
        """<!DOCTYPE article [<!ENTITY e "x">]><article key="journals/adv/M9"><title>&e;</title></article>""",
      "empty input" -> ""
    )
    cases.foreach { case (label, xml) =>
      val got = outcome(xml)
      // The DOCTYPE case declares `e` locally; entity substitution runs first, so it is refused as
      // UNDECLARED_ENTITY before the (DTD-off) parser could see the DOCTYPE. Both are rejects.
      val expected = if (label.startsWith("DOCTYPE")) "UNDECLARED_ENTITY" else "MALFORMED_XML"
      assert(got == Left(expected), s"$label: $got")
    }
    val doctypeOnly =
      """<!DOCTYPE article [<!ELEMENT article ANY>]><article key="journals/adv/M10"><title>T.</title></article>"""
    assert(outcome(doctypeOnly) == Left("MALFORMED_XML"), "a DOCTYPE inside a record is refused")
  }

  test("R-XML-3: CDATA, comments, and processing instructions inside a record keep exact text") {
    val a = accepted(
      article(
        "journals/adv/Cdata",
        "<author>Ana <!-- hidden -->Synth</author><title><![CDATA[a < b && c]]> <?pi x?>end.</title>"
      )
    )
    assert(a.work.authors.map(_.rawName) == Vector("Ana Synth"))
    assert(a.work.title == "a < b && c end.")
  }
}
