package scholarchain.tests.adversarial.doi

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{Doi, MatchOutcome, SourceType}
import scholarchain.core.normalization.{Identifiers, TextNormalization}
import scholarchain.er.context.EntityContext
import scholarchain.er.identifiers.{ExactIds, IdFamily, IdScheme, IdSet}
import scholarchain.er.normalization.ErNormalization
import scholarchain.er.policy.MatchPath
import scholarchain.tests.adversarial.ErKit.*

/**
 * Phase 11, category 3: duplicate and conflicting DOI records, end to end through the Hadoop J06
 * work features and the entity-resolution work rules (`AdversarialDuplicateIdSpec` covers the
 * Hadoop normalizers and J02 record keys).
 *
 * Requirements (modules/entity-resolution/docs/er-v1-policy.md, work candidates; core `WorkId` /
 * `Identifiers` scaladoc):
 *   - R-DOI-1 spellings of one DOI (resolver URL, `doi:`, case, padding) are one join key, and two
 *     records carrying it are ACCEPTED on the exact-ID path.
 *   - R-DOI-2 two different DOIs are an authoritative CONFLICT, never merged, whatever the title,
 *     year, and authors say; an arXiv disagreement is a conflict even when the DOI agrees.
 *   - R-DOI-3 contradictory evidence (context says equal, J06 flags say different, or flags that
 *     are internally inconsistent) never produces ACCEPTED.
 *   - R-DOI-4 an unparseable DOI is no evidence (neither agreement nor conflict) and is audited.
 *   - R-DOI-5 "two spellings of one identifier meet in one reducer" (core `Identifiers`): a DOI
 *     padded or split by invisible or non-ASCII space characters is either refused or normalized to
 *     the clean DOI, never a third, distinct DOI.
 *   - R-DOI-6 duplicate copies of one work ID in the ER context never union their DOIs.
 */
class DuplicateConflictingDoiSpec extends AnyFunSuite {

  private val title = "Conflicting Identifier Resolution in Scholarly Graphs"
  private val team = names("Ana Synth", "Bo Example", "Cy Fixture")

  private def dblp(key: String, doi: Option[String], arxiv: Option[String] = None) =
    work(SourceType.Dblp, key, title, Some(2020), team, Some("conf/adv"), doi, arxiv)

  private def crossref(doi: String, arxiv: Option[String] = None) =
    work(SourceType.Crossref, doi, title, Some(2020), team, None, Some(doi), arxiv)

  test("R-DOI-1: every spelling of one DOI normalizes to one join key in core, Hadoop, and ER") {
    val spellings = Vector(
      "10.0000/ADV.Dup",
      "  10.0000/adv.dup  ",
      "https://doi.org/10.0000/adv.dup",
      "HTTP://DX.DOI.ORG/10.0000/ADV.DUP",
      "doi:10.0000/adv.dup",
      "doi:https://doi.org/10.0000/adv.dup"
    )
    spellings.foreach { s =>
      assert(Doi.normalize(s) == Right("10.0000/adv.dup"), s)
      assert(Identifiers.doi(s) == Right("10.0000/adv.dup"), s)
      assert(ErNormalization.doi(s) == Right("10.0000/adv.dup"), s)
    }
    // ER-only prefixes, on top of core's.
    Vector("DOI: 10.0000/adv.dup", "doi 10.0000/adv.dup", "https://www.doi.org/10.0000/ADV.DUP")
      .foreach(s => assert(ErNormalization.doi(s) == Right("10.0000/adv.dup"), s))
  }

  test("R-DOI-1: a DBLP and a Crossref record of one DOI in different spellings are ACCEPTED") {
    // J01 and J02 store the normalized DOI; the spellings differ only in the raw sources.
    val a = dblp("conf/adv/Dup20", Some(right(Doi.normalize("https://doi.org/10.0000/ADV.Dup"))))
    val b = crossref(right(Doi.normalize("doi:10.0000/adv.dup ")))
    val d = decide(workCandidate(a, b), context(a, b))
    assert(d.decision.decision == MatchOutcome.Accepted, show(d))
    assert(d.path == MatchPath.ExactId)
    assert(d.decision.rulesFired.contains("exact-id.doi.agree"), show(d))
    assert(d.decision.reasonCodes.contains("EXACT_ID_MATCH_DOI"), show(d))
    assert(d.decision.confidence == policy.exactIdConfidence)
  }

  test("R-DOI-2: different DOIs on records identical in every other field are a CONFLICT") {
    val a = dblp("conf/adv/DupA", Some("10.0000/adv.one"))
    val b = crossref("10.0000/adv.two")
    val c = workCandidate(a, b)
    // The J06 work features see an exact title, year, and author match.
    assert(c.featureMap("titleExact") == 1.0 && c.featureMap("authorLastNameJaccard") == 1.0)
    assert(c.featureMap("doiBothKnown") == 1.0 && c.featureMap("doiEqual") == 0.0)
    Vector(context(a, b), EntityContext.empty).foreach { ctx =>
      val d = decide(c, ctx)
      assert(d.decision.decision == MatchOutcome.Conflict, show(d))
      assert(d.decision.reasonCodes.contains("AUTHORITATIVE_ID_CONFLICT"), show(d))
      assert(d.decision.reasonCodes.contains("ID_CONFLICT_DOI"), show(d))
    }
  }

  test("R-DOI-2: the same DOI but different arXiv IDs is a CONFLICT that records the agreement") {
    val a =
      dblp("conf/adv/DupX", Some("10.0000/adv.same"), Some(right(Identifiers.arxiv("2101.00001"))))
    val b = crossref("10.0000/adv.same", Some(right(Identifiers.arxiv("arXiv:2101.99999v2"))))
    val d = decide(workCandidate(a, b), context(a, b))
    assert(d.decision.decision == MatchOutcome.Conflict, show(d))
    assert(d.decision.reasonCodes.contains("ID_CONFLICT_ARXIV"), show(d))
    assert(d.decision.reasonCodes.contains("ID_AGREES_DOI"), show(d))
    // Versions of one arXiv ID are one ID: with the same base the pair is ACCEPTED.
    val b2 = crossref("10.0000/adv.same", Some(right(Identifiers.arxiv("arXiv:2101.00001v3"))))
    val d2 = decide(workCandidate(a, b2), context(a, b2))
    assert(d2.decision.decision == MatchOutcome.Accepted, show(d2))
  }

  test("R-DOI-3: context says the DOIs agree, the J06 flags say they differ: CONFLICT") {
    val a = dblp("conf/adv/Flag1", Some("10.0000/adv.flag"))
    val b = crossref("10.0000/adv.flag")
    val forged = workCandidate(a, b).featureMap ++ Map("doiBothKnown" -> 1.0, "doiEqual" -> 0.0)
    val d = decide(workCandidateWith(a, b, forged), context(a, b))
    assert(d.decision.decision == MatchOutcome.Conflict, show(d))
    assert(!d.decision.reasonCodes.contains("EXACT_ID_MATCH_DOI"), show(d))
  }

  test("R-DOI-3: internally inconsistent J06 flags (equal but not both known) are no evidence") {
    val a = dblp("conf/adv/Flag2", None)
    val b = crossref("10.0000/adv.flag2")
    val forged = workCandidate(a, b).featureMap ++ Map("doiBothKnown" -> 0.0, "doiEqual" -> 1.0)
    val d = decide(workCandidateWith(a, b, forged), EntityContext.empty)
    assert(d.decision.decision == MatchOutcome.Unresolved, show(d))
    assert(d.decision.reasonCodes.contains("WORK_NOT_MODELED"), show(d))
  }

  test("R-DOI-4: an unparseable DOI on one side is audited and gives no ID evidence") {
    val bad = Vector("10.0000", "not-a-doi", "11.0000/adv.x", "https://doi.org/", "   ")
    bad.foreach { raw =>
      assert(ErNormalization.doi(raw).isLeft, raw)
      val ids = IdSet.empty.add(IdScheme.Doi, Some(raw))
      assert(ids.get(IdScheme.Doi).isEmpty, raw)
      assert(ids.invalid == Vector("doi" -> raw), raw)
      val good = IdSet.empty.add(IdScheme.Doi, Some("10.0000/adv.ok"))
      val cmp = ExactIds.compare(ids, good, IdFamily.Work)
      assert(cmp.agreements.isEmpty && cmp.disagreements.isEmpty, raw)
    }
    // J01 drops an invalid DOI (flagged), so the stored record has none: no evidence.
    val a = dblp("conf/adv/Bad1", None)
    val b = crossref("10.0000/adv.ok")
    val d = decide(workCandidate(a, b), context(a, b))
    assert(d.decision.decision == MatchOutcome.Unresolved, show(d))
    assert(d.path == MatchPath.NotModeled, show(d))
    // A raw invalid DOI that did reach a record is never turned into an agreement.
    val raw = dblp("conf/adv/Bad2", Some("not-a-doi"))
    val d2 = decide(workCandidate(raw, b), context(raw, b))
    assert(d2.decision.decision != MatchOutcome.Accepted, show(d2))
  }

  test("R-DOI-5: invisible or non-ASCII space noise never yields a third, distinct DOI") {
    val clean = "10.0000/adv.noise"
    val noisy = Vector(
      "zero width space" -> "10.0000/adv.no​ise",
      "soft hyphen" -> "10.0000/adv.noi­se",
      "byte order mark" -> "﻿10.0000/adv.noise",
      "trailing no-break space" -> "10.0000/adv.noise ",
      "trailing thin space" -> "10.0000/adv.noise ",
      "trailing ideographic space" -> "10.0000/adv.noise　"
    )
    val bad = noisy.flatMap { case (label, raw) =>
      Vector("core Doi.normalize" -> Doi.normalize(raw), "ER doi" -> ErNormalization.doi(raw))
        .collect {
          case (fn, Right(v)) if v != clean =>
            s"$label via $fn -> '${v.map(c => if (c < 0x80) c.toString else f"<U+${c.toInt}%04X>").mkString}'"
        }
    }
    assert(bad.isEmpty, bad.mkString("; "))
  }

  test("R-DOI-5: a DOI from a dblp <ee> link and from Crossref meet for every spelling") {
    val links = Vector(
      "https://doi.org/10.0000/ADV.Link",
      "http://dx.doi.org/10.0000/adv.link",
      "  https://doi.org/10.0000/adv.link\n"
    )
    links.foreach { l =>
      assert(TextNormalization.doiFromLink(l) == Right(Some("10.0000/adv.link")), l)
    }
    assert(TextNormalization.doiFromLink("https://example.org/10.0000/adv.link") == Right(None))
  }

  test("R-DOI-6: two different copies under one work ID never union their DOIs in the context") {
    val first = dblp("conf/adv/Twin", Some("10.0000/adv.first"))
    val second = dblp("conf/adv/Twin", Some("10.0000/adv.second"))
    assert(first.workId == second.workId)
    val ctx = EntityContext.build(Iterator(first, second), Iterator.empty, Map.empty)
    val ids = ctx.works(first.workId).ids.get(IdScheme.Doi)
    assert(ids == Set("10.0000/adv.first"), "first copy wins; DOIs are never unioned")
    // So a third record with the second copy's DOI conflicts instead of agreeing by union.
    val other = crossref("10.0000/adv.second")
    val d = decide(
      workCandidate(first, other),
      EntityContext.build(Iterator(first, second, other), Iterator.empty, Map.empty)
    )
    assert(d.decision.decision == MatchOutcome.Conflict, show(d))
  }
}
