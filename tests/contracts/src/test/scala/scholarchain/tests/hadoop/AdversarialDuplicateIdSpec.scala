package scholarchain.tests.hadoop

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.core.normalization.{Identifiers, TextNormalization}
import scholarchain.hadoop.sources.{SourceNormalizers, SourceOutcome}
import scholarchain.tests.hadoop.AdversarialSupport.*
import scholarchain.tests.hadoop.SourceEnvelopes.*

/**
 * Duplicate identifiers: dblp keys, DOIs across works and sources, ORCID iDs, arXiv IDs.
 *
 * The J01, J02, J03, and J07 reducers detect duplicates and conflicts by meeting on a key, so these
 * tests pin the property they depend on: every spelling of one identifier yields one key (so the
 * copies meet in one reducer), identical records yield byte-identical payloads (DUPLICATE), and
 * different records under one key yield different payloads (CONFLICT).
 *
 * Requirements covered:
 *   - R-DUP-1 (J01 reducer): copies of one dblp key are grouped by their (WorkRecord, links) JSON;
 *     one distinct payload is a duplicate, several are a conflict.
 *   - R-DUP-2 (J03 identifier normalization `hadoop-identifiers-v1`): "two spellings of one
 *     identifier meet in one reducer"; index key `<scheme>|<normalized value>`.
 *   - R-DUP-3 (J02 reducer key `<source>|<source record ID>`): copies of one ORCID record or one
 *     OpenAlex work meet under one record key.
 */
class AdversarialDuplicateIdSpec extends AnyFunSuite {

  private val body =
    "<author>Ana Synth</author><author>Bo Example</author><title>Same Work.</title><year>2020</year>" +
      "<journal>Adv. J.</journal><ee>https://doi.org/10.0000/ADV.Dup</ee>"

  test("R-DUP-1: the same record under whitespace-padded keys gives one work ID and equal JSON") {
    val base = accepted(article("journals/adv/Dup20", body))
    Vector(" journals/adv/Dup20 ", "\njournals/adv/Dup20\t").foreach { k =>
      val other = accepted(article(k, body))
      assert(other.work.workId == base.work.workId, s"'$k'")
      assert(Wire.encode(other.work) == Wire.encode(base.work), s"'$k' must be a DUPLICATE")
      assert(upickle.default.write(other.links) == upickle.default.write(base.links), s"'$k'")
    }
  }

  test("R-DUP-1: two different records under one dblp key give one work ID but different JSON") {
    val a = accepted(article("journals/adv/Conf20", body))
    val b = accepted(article("journals/adv/Conf20", body.replace("Same Work.", "Different Work.")))
    val c = accepted(article("journals/adv/Conf20", body.replace("<year>2020", "<year>2021")))
    assert(Set(a, b, c).map(_.work.workId).size == 1)
    assert(Set(a, b, c).map(x => Wire.encode(x.work)).size == 3, "every variant is a CONFLICT copy")
    // Mention IDs repeat across the conflicting copies: they are a function of (source, key, position).
    assert(a.work.authors.map(_.mentionId) == b.work.authors.map(_.mentionId))
  }

  test("R-DUP-1: element type and mdate differences under one key are conflicts, not duplicates") {
    val a = accepted(article("conf/adv/Typ20", "<title>T.</title>"))
    val b = accepted(
      """<inproceedings mdate="2024-01-01" key="conf/adv/Typ20"><title>T.</title></inproceedings>"""
    )
    val c =
      accepted("""<article mdate="2025-05-05" key="conf/adv/Typ20"><title>T.</title></article>""")
    assert(a.work.workId == b.work.workId && b.work.workId == c.work.workId)
    assert(Wire.encode(a.work) == Wire.encode(b.work), "the WorkRecord alone is equal")
    val payload = (x: scholarchain.hadoop.dblp.DblpOutcome.Accepted) =>
      Wire.encode(x.work) + "\u0000" + upickle.default.write(x.links)
    assert(Set(a, b, c).map(payload).size == 3, "the (WorkRecord, links) payload differs")
  }

  test(
    "R-DUP-2: one DOI written eight ways across DBLP, OpenAlex, Crossref, ORCID meets on one key"
  ) {
    val spellings = Vector(
      "10.0000/ADV.Dup",
      " 10.0000/adv.dup ",
      "doi:10.0000/Adv.Dup",
      "DOI:10.0000/adv.DUP",
      "https://doi.org/10.0000/ADV.DUP",
      "http://dx.doi.org/10.0000/adv.dup",
      "HTTPS://DOI.ORG/10.0000/adv.dup",
      "doi: https://doi.org/10.0000/adv.dup"
    )
    val keys =
      spellings.map(s => Identifiers.normalize(Identifiers.Doi_, s).map(Identifiers.key("doi", _)))
    assert(keys.distinct == Vector(Right("doi|10.0000/adv.dup")), keys)
    // DBLP <ee> resolver links reach the same normalized DOI.
    val fromLinks = Vector("https://doi.org/10.0000/ADV.Dup", "http://dx.doi.org/10.0000/adv.dup")
      .map(TextNormalization.doiFromLink)
    assert(fromLinks.distinct == Vector(Right(Some("10.0000/adv.dup"))))
  }

  test(
    "R-DUP-2: two different DBLP works sharing one DOI keep the DOI on both (J03 sees a conflict)"
  ) {
    val a = accepted(article("journals/adv/ShareA", body))
    val b = accepted(article("conf/adv/ShareB", body.replace("Same Work.", "Another Work.")))
    assert(a.work.workId != b.work.workId)
    assert(a.work.doi == Some("10.0000/adv.dup") && b.work.doi == a.work.doi)
  }

  test("R-DUP-2: OpenAlex and Crossref copies of one DOI carry the same normalized join DOI") {
    val oa = SourceNormalizers.openAlex(
      doiEnvelope(
        requested = Some("10.0000/ADV.Dup"),
        record = Some(openAlexRecord(doi = "https://doi.org/10.0000/adv.DUP"))
      ),
      ctx
    )
    val cr = SourceNormalizers.crossref(
      doiEnvelope(
        requested = Some("https://doi.org/10.0000/adv.dup"),
        record = Some(crossrefRecord(doi = "10.0000/ADV.DUP"))
      ),
      ctx
    )
    (oa, cr) match {
      case (SourceOutcome.Accepted(o), SourceOutcome.Accepted(c)) =>
        assert(o.work.get.doi == Some("10.0000/adv.dup") && c.work.get.doi == o.work.get.doi)
        assert(
          !o.issues.contains("DOI_MISMATCH_REQUESTED_USED") && !c.issues.contains(
            "DOI_MISMATCH_REQUESTED_USED"
          )
        )
        assert(c.work.get.workId == WorkId.of(WorkIdNamespace.Doi, "10.0000/adv.dup").toOption.get)
      case other => fail(other.toString)
    }
  }

  test("R-DUP-3: one OpenAlex work fetched for two requested DOIs meets under one record key") {
    def line(req: String) =
      doiEnvelope(
        requested = Some(req),
        record = Some(openAlexRecord(id = "https://openalex.org/w777"))
      )
    val outs = Vector("10.0000/adv.req1", "10.0000/adv.req2").map(r =>
      SourceNormalizers.openAlex(line(r), ctx)
    )
    val bundles = outs.collect { case SourceOutcome.Accepted(b) => b }
    assert(bundles.size == 2)
    assert(bundles.map(_.recordKey).distinct == Vector("OPENALEX|W777"))
    assert(
      bundles.map(_.work.get.doi) == Vector(Some("10.0000/adv.req1"), Some("10.0000/adv.req2"))
    )
  }

  test("R-DUP-2: ORCID iD spellings (URL forms, lowercase x, padding) give one normalized iD") {
    val o = orcidWithX
    val spellings = Vector(
      o,
      o.toLowerCase,
      s"https://orcid.org/$o",
      s"http://orcid.org/${o.toLowerCase}",
      s"  HTTPS://ORCID.ORG/$o  "
    )
    assert(spellings.map(Identifiers.orcid).distinct == Vector(Right(o)), spellings)
    assert(
      spellings
        .map(s =>
          Identifiers.normalize(Identifiers.OrcidScheme, s).map(Identifiers.key("orcid", _))
        )
        .distinct ==
        Vector(Right(s"orcid|$o"))
    )
  }

  test("R-DUP-3: duplicate ORCID profile lines in different spellings meet under one record key") {
    val o = orcidWithX
    val lines = Vector(
      orcidEnvelope(requested = Some(o), recordOrcid = Some(o)),
      orcidEnvelope(
        requested = Some(s"https://orcid.org/${o.toLowerCase}"),
        recordOrcid = Some(o.toLowerCase)
      ),
      orcidEnvelope(
        requested = Some(s"http://orcid.org/$o"),
        recordOrcid = Some(s"https://orcid.org/$o")
      )
    )
    val keys = lines.map(l => SourceNormalizers.orcid(l, ctx)).map {
      case SourceOutcome.Accepted(b) => b.recordKey
      case other                     => fail(other.toString)
    }
    assert(keys.distinct == Vector(s"ORCID|$o"))
  }

  test("R-DUP-2: one ORCID on two authors of one paper is kept on both mentions, never merged") {
    val o = orcidFor(7)
    val a = accepted(
      article(
        "journals/adv/SameOrcid",
        s"""<author orcid="$o">Ana Synth</author><author orcid="https://orcid.org/$o">A. Synth</author><title>T.</title>"""
      )
    )
    assert(a.work.authors.map(_.orcid) == Vector(Some(o), Some(o)))
    assert(a.work.authors.map(_.mentionId).distinct.size == 2)
  }

  test("R-DUP-2: an ORCID with a wrong check character is refused, never matched to a neighbor") {
    val o = orcidFor(7)
    val wrong = o.dropRight(1) + (if (o.last == '1') "2" else "1")
    assert(Identifiers.orcid(wrong).isLeft)
    val a = accepted(
      article(
        "journals/adv/BadCheck",
        s"""<author orcid="$wrong">Ana Synth</author><title>T.</title>"""
      )
    )
    assert(a.work.authors.head.orcid.isEmpty && a.issues.contains("ORCID_INVALID_DROPPED"))
  }

  test(
    "R-DUP-2: arXiv versions, prefixes, and URLs meet; OpenAlex IDs meet across case and prefix"
  ) {
    val ax = Vector(
      "2101.00001",
      "arXiv:2101.00001v3",
      "ARXIV:2101.00001",
      "https://arxiv.org/abs/2101.00001v1",
      "http://arxiv.org/pdf/2101.00001v2.pdf"
    )
    assert(ax.map(Identifiers.arxiv).distinct == Vector(Right("2101.00001")), ax)
    val oaIds =
      Vector("W123", "w123", "https://openalex.org/W123", "HTTP://OPENALEX.ORG/w123", " W123 ")
    assert(oaIds.map(Identifiers.openAlexWork).distinct == Vector(Right("W123")), oaIds)
    assert(Identifiers.openAlexWork("A123").isLeft && Identifiers.openAlexAuthor("W123").isLeft)
  }

  test("R-DUP-2: distinct identifiers that differ only in a confusable character do not meet") {
    val latin = Identifiers.normalize(Identifiers.Doi_, "10.0000/adv.a")
    val cyrillic = Identifiers.normalize(Identifiers.Doi_, "10.0000/adv.а")
    assert(latin.isRight && cyrillic.isRight && latin != cyrillic)
  }
}
