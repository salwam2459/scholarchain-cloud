package scholarchain.tests.hadoop

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.dblp.DblpOutcome
import scholarchain.hadoop.sources.{SourceNormalizers, SourceOutcome}
import scholarchain.tests.hadoop.AdversarialSupport.*
import scholarchain.tests.hadoop.SourceEnvelopes.*

/**
 * Missing and degenerate fields in DBLP records and in OpenAlex, Crossref, and ORCID envelopes.
 *
 * Requirements covered:
 *   - R-MISS-1 (J01 reject conditions): a selected element without a key is `MISSING_KEY`; no
 *     non-blank title is `MISSING_TITLE`; a core validator error is `SCHEMA_FAILURE`. Missing year,
 *     authors, venue, and DOI are field issues on an accepted record, never silent drops.
 *   - R-MISS-2 (J02 reject conditions): no usable `requested_doi` / `requested_orcid`, no valid
 *     OpenAlex W ID or Crossref DOI is `MISSING_KEY`; non-200 or missing record is
 *     `UNSUPPORTED_ENVELOPE`; no title is `MISSING_TITLE`; an author without a name is
 *     `MISSING_AUTHOR_NAME`; not a JSON object is `MALFORMED_JSON`; wrong TSV width is
 *     `MALFORMED_ROW`. "Nothing is dropped silently": every line is accepted, skipped, or rejected.
 */
class AdversarialMissingFieldSpec extends AnyFunSuite {

  // ------------------------------------------------------------------ DBLP (J01)

  test("R-MISS-1: absent, empty, and blank key attributes are MISSING_KEY with no key") {
    Vector(
      """<article mdate="2024-01-01"><title>T.</title></article>""",
      """<article key=""><title>T.</title></article>""",
      """<article key="   &#10;&#9; "><title>T.</title></article>"""
    ).foreach { xml =>
      val r = rejected(xml)
      assert(r.code == "MISSING_KEY" && r.key.isEmpty, xml)
    }
  }

  test("R-MISS-1: absent, empty, blank, and markup-only titles are MISSING_TITLE with the key") {
    Vector(
      "",
      "<title></title>",
      "<title>   \n  </title>",
      "<title><i> </i><sub></sub></title>",
      "<title/>"
    ).zipWithIndex.foreach { case (t, i) =>
      val key = s"journals/adv/NoTitle$i"
      val r = rejected(article(key, "<author>Ana Synth</author>" + t + "<year>2020</year>"))
      assert(r.code == "MISSING_TITLE" && r.key == Some(key), t)
    }
  }

  test(
    "R-MISS-1: a record with only key and title is accepted with exactly the missing-field issues"
  ) {
    val a = accepted(article("journals/adv/Bare1", "<title>Only a title.</title>"))
    assert(a.issues.toSet == Set("YEAR_MISSING", "NO_AUTHORS", "VENUE_MISSING"))
    assert(a.work.year.isEmpty && a.work.authors.isEmpty && a.work.venueId.isEmpty)
    assert(a.work.doi.isEmpty && a.work.arxivId.isEmpty && a.venue.isEmpty)
    assert(Wire.validate(a.work).isRight)
    assert(a.work.provenance.sourceRecordId == "journals/adv/Bare1")
    assert(a.work.provenance.runId == runId && a.work.provenance.snapshot == Snapshot)
  }

  test("R-MISS-1: empty, padded, non-ASCII, and out-of-range years give the documented issue") {
    val cases = Vector(
      "<year></year>" -> (None, "YEAR_MALFORMED"),
      "<year>  2020 \n</year>" -> (Some(2020), ""),
      "<year>２０２０</year>" -> (None, "YEAR_MALFORMED"), // fullwidth digits are not ASCII digits
      "<year>20 20</year>" -> (None, "YEAR_MALFORMED"),
      "<year>0000</year>" -> (None, "YEAR_OUT_OF_RANGE"),
      "<year>-200</year>" -> (None, "YEAR_MALFORMED"),
      "<year>02020</year>" -> (None, "YEAR_MALFORMED")
    )
    cases.zipWithIndex.foreach { case ((y, (year, issue)), i) =>
      val a = accepted(article(s"journals/adv/Year$i", s"<title>T.</title>$y"))
      assert(a.work.year == year, y)
      if (issue.nonEmpty) assert(a.issues.contains(issue), s"$y: ${a.issues}")
      else assert(!a.issues.exists(_.startsWith("YEAR_")), s"$y: ${a.issues}")
    }
  }

  test("R-MISS-1: blank venue, two-segment key, and missing ee give no venue and no DOI") {
    val blankVenue = accepted(article("journals/adv/V1", "<title>T.</title><journal>  </journal>"))
    assert(blankVenue.venue.isEmpty && blankVenue.issues.contains("VENUE_MISSING"))
    val shortKey = accepted(article("journals/V2", "<title>T.</title><journal>J.</journal>"))
    assert(shortKey.venue.isEmpty && shortKey.issues.contains("VENUE_MISSING"))
    val noEe = accepted(article("journals/adv/V3", "<title>T.</title><journal>J.</journal>"))
    assert(noEe.work.doi.isEmpty && !noEe.issues.contains("DOI_INVALID_DROPPED"))
    assert(noEe.venue.map(_.sourceKey) == Some("journals/adv"))
  }

  test(
    "R-MISS-1: DOI links that are not 10.x/y DOIs are dropped with DOI_INVALID_DROPPED, record kept"
  ) {
    Vector(
      "https://doi.org/11.1000/x",
      "https://doi.org/10.1000",
      "https://doi.org/doi:",
      "https://dx.doi.org/%20"
    ).zipWithIndex
      .foreach { case (ee, i) =>
        val a = accepted(article(s"journals/adv/Doi$i", s"<title>T.</title><ee>$ee</ee>"))
        assert(a.work.doi.isEmpty, ee)
        assert(a.issues.contains("DOI_INVALID_DROPPED"), s"$ee: ${a.issues}")
        assert(a.links.ees == Vector(ee.trim), "the raw ee is kept in work-links")
      }
  }

  test("R-MISS-1: blank author names reject the whole record as SCHEMA_FAILURE") {
    Vector(
      "<author></author>",
      "<author>   </author>",
      "<author><i></i></author>",
      "<author>-- .</author>"
    ).zipWithIndex
      .foreach { case (au, i) =>
        val key = s"journals/adv/BlankAuthor$i"
        val r = rejected(article(key, "<author>Ana Synth</author>" + au + "<title>T.</title>"))
        assert(r.code == "SCHEMA_FAILURE" && r.key == Some(key), s"$au: $r")
        assert(r.reasons.exists(_.contains("authors[1]")), s"$au: ${r.reasons}")
      }
  }

  test("R-MISS-1: an invalid ORCID attribute is dropped and flagged, never guessed") {
    val a = accepted(
      article(
        "journals/adv/Orc1",
        s"""<author orcid="0000-0000-0000-0000">Ana Synth</author><author orcid="">Bo Ex</author>""" +
          s"""<author orcid="https://orcid.org/${orcidFor(1)}">Cy Ok</author><title>T.</title>"""
      )
    )
    assert(a.work.authors.map(_.orcid) == Vector(None, None, Some(orcidFor(1))))
    assert(a.issues.contains("ORCID_INVALID_DROPPED"))
  }

  // ------------------------------------------------------------------ OpenAlex (J02)

  private def oa(line: String) = SourceNormalizers.openAlex(line, ctx)
  private def cr(line: String) = SourceNormalizers.crossref(line, ctx)
  private def orc(line: String) = SourceNormalizers.orcid(line, ctx)

  private def rejectedWith(o: SourceOutcome): (String, Option[String]) = o match {
    case SourceOutcome.Rejected(c, k, reasons) =>
      assert(reasons.nonEmpty, "a reject carries a reason")
      (c, k)
    case other => fail(s"expected a reject, got $other")
  }

  test("R-MISS-2: OpenAlex envelopes without a usable requested DOI are MISSING_KEY") {
    assert(rejectedWith(oa(doiEnvelope(requested = None))) == ("MISSING_KEY", None))
    assert(rejectedWith(oa(doiEnvelope(requested = Some(ujson.Null)))) == ("MISSING_KEY", None))
    assert(rejectedWith(oa(doiEnvelope(requested = Some("   ")))) == ("MISSING_KEY", None))
    assert(
      rejectedWith(oa(doiEnvelope(requested = Some("not-a-doi")))) == (
        "MISSING_KEY",
        Some("not-a-doi")
      )
    )
    assert(rejectedWith(oa(doiEnvelope(requested = Some(42)))) == ("MISSING_KEY", None))
  }

  test("R-MISS-2: OpenAlex records without a valid W ID are MISSING_KEY under the requested DOI") {
    Vector[ujson.Value](
      ujson.Null,
      "",
      123,
      "https://openalex.org/A100",
      "W",
      "https://openalex.org/W12x"
    )
      .foreach { id =>
        val got = rejectedWith(oa(doiEnvelope(record = Some(openAlexRecord(id = id)))))
        assert(got == ("MISSING_KEY", Some("10.0000/adv.alpha")), s"id $id")
      }
  }

  test(
    "R-MISS-2: OpenAlex non-200, string status, and missing or null record are UNSUPPORTED_ENVELOPE"
  ) {
    Vector(
      doiEnvelope(status = 404),
      doiEnvelope(status = "200"),
      doiEnvelope(status = ujson.Null),
      doiEnvelope(record = None),
      doiEnvelope(record = Some(ujson.Null)),
      doiEnvelope(record = Some(ujson.Arr()))
    ).foreach { line =>
      assert(rejectedWith(oa(line)) == ("UNSUPPORTED_ENVELOPE", Some("10.0000/adv.alpha")), line)
    }
  }

  test("R-MISS-2: OpenAlex without title or with an unnamed author is rejected, not trimmed") {
    val noTitle = openAlexRecord(title = ujson.Null)
    assert(rejectedWith(oa(doiEnvelope(record = Some(noTitle)))) == ("MISSING_TITLE", Some("W100")))
    val unnamed = openAlexRecord(authorships =
      ujson.Arr(
        openAlexAuthor("Ana Synth"),
        ujson.Obj("author" -> ujson.Obj("id" -> "https://openalex.org/A2"))
      )
    )
    assert(
      rejectedWith(oa(doiEnvelope(record = Some(unnamed)))) == ("MISSING_AUTHOR_NAME", Some("W100"))
    )
  }

  test(
    "R-MISS-2: OpenAlex missing returned DOI, year, and authors are counted issues on an accept"
  ) {
    val rec = openAlexRecord(doi = ujson.Null, year = ujson.Null, authorships = ujson.Arr())
    oa(doiEnvelope(record = Some(rec))) match {
      case SourceOutcome.Accepted(b) =>
        val w = b.work.get
        assert(w.doi == Some("10.0000/adv.alpha"), "joins on the requested DOI")
        assert(w.year.isEmpty && w.authors.isEmpty)
        assert(
          Set("RETURNED_DOI_MISSING", "DOI_MISMATCH_REQUESTED_USED", "YEAR_MISSING", "NO_AUTHORS")
            .subsetOf(b.issues.toSet),
          b.issues
        )
        assert(b.extras.get.returnedDoi.isEmpty && !b.extras.get.doiMatch)
      case other => fail(other.toString)
    }
  }

  test("R-MISS-2: an invalid OpenAlex author ID is dropped and flagged, the mention is kept") {
    val rec = openAlexRecord(authorships =
      ujson.Arr(openAlexAuthor("Ana Synth", id = "https://openalex.org/W9"))
    )
    oa(doiEnvelope(record = Some(rec))) match {
      case SourceOutcome.Accepted(b) =>
        assert(
          b.work.get.authors.map(a => (a.rawName, a.sourcePersonKey)) == Vector(("Ana Synth", None))
        )
        assert(b.issues.contains("OPENALEX_AUTHOR_ID_INVALID_DROPPED"))
      case other => fail(other.toString)
    }
  }

  // ------------------------------------------------------------------ Crossref (J02)

  private def crLine(rec: ujson.Value) = doiEnvelope(record = Some(rec))

  test("R-MISS-2: Crossref records without a valid DOI are MISSING_KEY under the requested DOI") {
    Vector[ujson.Value](ujson.Null, "", "garbage", "11.0000/x", ujson.Arr("10.0000/adv.alpha"))
      .foreach { d =>
        assert(
          rejectedWith(cr(crLine(crossrefRecord(doi = d)))) == (
            "MISSING_KEY",
            Some("10.0000/adv.alpha")
          ),
          s"$d"
        )
      }
  }

  test("R-MISS-2: Crossref empty, blank, and non-string titles are MISSING_TITLE") {
    Vector[ujson.Value](
      ujson.Arr(),
      ujson.Arr("  "),
      ujson.Arr(ujson.Null),
      ujson.Null,
      "Not An Array"
    )
      .foreach { t =>
        assert(
          rejectedWith(cr(crLine(crossrefRecord(title = t)))) == (
            "MISSING_TITLE",
            Some("10.0000/adv.alpha")
          ),
          s"$t"
        )
      }
  }

  test("R-MISS-2: a Crossref author with no given, family, or name is MISSING_AUTHOR_NAME") {
    val rec = crossrefRecord(authors =
      ujson.Arr(
        ujson.Obj("given" -> "Ana", "family" -> "Synth"),
        ujson.Obj("sequence" -> "additional")
      )
    )
    assert(rejectedWith(cr(crLine(rec))) == ("MISSING_AUTHOR_NAME", Some("10.0000/adv.alpha")))
  }

  test(
    "R-MISS-2: a Crossref record without issued or published dates is accepted with YEAR_MISSING"
  ) {
    cr(crLine(crossrefRecord(issued = None))) match {
      case SourceOutcome.Accepted(b) =>
        assert(b.work.get.year.isEmpty && b.issues.contains("YEAR_MISSING"))
      case other => fail(other.toString)
    }
  }

  // ------------------------------------------------------------------ ORCID (J02)

  test("R-MISS-2: ORCID envelopes without a valid requested iD are MISSING_KEY") {
    assert(rejectedWith(orc(orcidEnvelope(requested = None))) == ("MISSING_KEY", None))
    val badCheck = orcidFor(1).dropRight(1) + (if (orcidFor(1).last == '0') "1" else "0")
    assert(rejectedWith(orc(orcidEnvelope(requested = Some(badCheck))))._1 == "MISSING_KEY")
    assert(rejectedWith(orc(orcidEnvelope(requested = Some("0000-0000"))))._1 == "MISSING_KEY")
  }

  test(
    "R-MISS-2: an ORCID record without its own iD is MISSING_KEY; non-200 is UNSUPPORTED_ENVELOPE"
  ) {
    assert(
      rejectedWith(orc(orcidEnvelope(recordOrcid = None))) == ("MISSING_KEY", Some(orcidFor(1)))
    )
    assert(
      rejectedWith(orc(orcidEnvelope(recordOrcid = Some("junk")))) == (
        "MISSING_KEY",
        Some(orcidFor(1))
      )
    )
    assert(rejectedWith(orc(orcidEnvelope(status = 404)))._1 == "UNSUPPORTED_ENVELOPE")
  }

  // ------------------------------------------------------------------ every line has an outcome

  test("R-MISS-2: non-object JSON lines are MALFORMED_JSON for all three source normalizers") {
    Vector("", "{", "[]", "null", "\"str\"", "42", "{\"a\":1}}", "﻿").foreach { line =>
      assert(code(oa(line)) == "MALFORMED_JSON", s"openalex '$line'")
      assert(code(cr(line)) == "MALFORMED_JSON", s"crossref '$line'")
      assert(code(orc(line)) == "MALFORMED_JSON", s"orcid '$line'")
    }
  }

  test("R-MISS-2: DOI-request and fetch-status rows with missing columns or keys are rejected") {
    assert(
      code(
        SourceNormalizers.doiRequest("10.0000/x\tjournals/adv/K\tarticle\t2020", ctx)
      ) == "MALFORMED_ROW"
    )
    assert(code(SourceNormalizers.doiRequest("", ctx)) == "MALFORMED_ROW")
    assert(
      code(SourceNormalizers.doiRequest("\tjournals/adv/K\tarticle\t2020\t3", ctx)) == "MISSING_KEY"
    )
    assert(
      code(SourceNormalizers.doiRequest("10.0000/x\t\tarticle\t2020\t3", ctx)) == "MISSING_KEY"
    )
    assert(
      code(
        SourceNormalizers.doiRequest("10.0000/x\tjournals/adv/K\tarticle\t\t", ctx)
      ) == "ACCEPTED"
    )
    assert(
      code(SourceNormalizers.fetchStatus("10.0000/x", SourceType.OpenAlex, ctx)) == "MALFORMED_ROW"
    )
    assert(
      code(
        SourceNormalizers.fetchStatus("\tmiss\t404", SourceType.OpenAlex, ctx)
      ) == "MALFORMED_ROW"
    )
    assert(
      code(
        SourceNormalizers.fetchStatus("10.0000/x\t\t404", SourceType.Crossref, ctx)
      ) == "MALFORMED_ROW"
    )
  }

  test("R-MISS-1: every DBLP adversarial record yields exactly one explicit outcome") {
    val records = Vector(
      """<article><title>T.</title></article>""",
      article("journals/adv/O1", ""),
      article("journals/adv/O2", "<title>T.</title>"),
      article("journals/adv/O3", "<author></author><title>T.</title>"),
      article("phd/adv/O4", "<title>T.</title>"),
      """<www key="homepages/adv/O5"><title>H.</title></www>"""
    )
    val outcomes = records.map(outcome(_)).map {
      case Right(DblpOutcome.Accepted(_, _, _, _)) => "ACCEPTED"
      case Right(DblpOutcome.Rejected(c, _, _))    => c
      case Right(DblpOutcome.Skipped(c))           => c
      case Left(c)                                 => c
    }
    assert(
      outcomes == Vector(
        "MISSING_KEY",
        "MISSING_TITLE",
        "ACCEPTED",
        "SCHEMA_FAILURE",
        "SKIPPED_KEY_PREFIX",
        "SKIPPED_ELEMENT"
      )
    )
  }
}
