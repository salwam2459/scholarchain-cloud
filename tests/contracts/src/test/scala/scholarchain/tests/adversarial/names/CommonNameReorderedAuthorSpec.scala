package scholarchain.tests.adversarial.names

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{MatchOutcome, SourceType}
import scholarchain.er.context.EntityContext
import scholarchain.er.normalization.ErNormalization
import scholarchain.er.policy.MatchPath
import scholarchain.hadoop.teams.{PairExpansion, TeamSlot}
import scholarchain.tests.adversarial.ErKit.*
import scholarchain.tests.hadoop.AdversarialSupport

/**
 * Phase 11, categories 4 and 9: common author names, reordered author lists, and common-name
 * researcher resolution, through Hadoop J01 / J06 features and the entity-resolution rules.
 * (`AdversarialCommonNameSpec` covers the J05 block keys of common names.)
 *
 * Requirements (modules/entity-resolution/docs/er-v1-policy.md; CLAUDE.md "auditable researcher
 * identities"; course spec, "common-name researcher-resolution cases"):
 *   - R-CN-ER-1 name order variants of one person (`Family, Given`, suffixes, case) give one ER
 *     name key, so they are compared as one name.
 *   - R-CN-ER-2 no over-merge on name alone: two mentions that share only a common name (no ID, no
 *     coauthor, venue, or title evidence) are never ACCEPTED.
 *   - R-CN-ER-3 a source split (different dblp homonym numbers) is never overruled by a score.
 *   - R-CN-ER-4 the deterministic same-work rule merges the same author slot of one work in two
 *     sources. Two different coauthors of one paper who share a family name and first initial (`Wei
 *     Wang`, `Wen Wang`) must never be ACCEPTED as one researcher, whether or not one source lists
 *     the authors in another order, with or without the context records.
 *   - R-CN-ER-5 reordered author lists: J01 assigns mention IDs by source position, and the set of
 *     coauthor name pairs a work induces does not depend on the author order.
 *   - R-CN-ER-6 two people with one name on one paper are two mentions, are paired as coauthors,
 *     and can never be offered to ER as a candidate (core: two slots of one work are different
 *     people).
 */
class CommonNameReorderedAuthorSpec extends AnyFunSuite {

  test("R-CN-ER-1: order, case, and suffix variants of one name give one ER name key") {
    val variants =
      Vector(
        "Wei Wang",
        "Wang, Wei",
        "WANG, Wei",
        "Wei Wang Jr.",
        "Wang, Wei, Jr.",
        "Wei Wang 0003"
      )
    val parsed = variants.map(ErNormalization.parseName)
    assert(parsed.map(_.key).distinct == Vector("wei wang"), variants.zip(parsed.map(_.key)))
    assert(parsed.map(_.family).distinct == Vector("wang"))
    assert(parsed.map(_.initials).distinct == Vector("w"))
  }

  // Two works by two different "Wei Wang"s: different topics, venues, years, and coauthors.
  private val w1 = work(
    SourceType.Dblp,
    "journals/adv/WangA20",
    "Quantum Error Correction Codes",
    Some(2020),
    names("Wei Wang", "Ann Adams"),
    Some("journals/qec")
  )
  private val w2 = work(
    SourceType.Dblp,
    "journals/adv/WangB08",
    "Medieval Manuscript Digitization",
    Some(2008),
    names("Wei Wang", "Bob Brown"),
    Some("journals/hist")
  )

  test("R-CN-ER-2: name-only evidence between two common-name mentions is never ACCEPTED") {
    val c = mentionCandidate(w1, 1, w2, 1)
    assert(c.featureMap("nameExact") == 1.0 && c.featureMap("coauthorOverlap") == 0.0)
    Vector(context(w1, w2), EntityContext.empty).foreach { ctx =>
      val d = decide(c, ctx)
      assert(d.decision.decision != MatchOutcome.Accepted, show(d))
    }
  }

  test(
    "R-CN-ER-2: a common name in the same venue and year, with no shared coauthor, is not merged"
  ) {
    val a = work(
      SourceType.Dblp,
      "conf/adv/WangC21",
      "Sparse Tensor Compilers",
      Some(2021),
      names("Wei Wang", "Cat Clark", "Dan Davis"),
      Some("conf/adv")
    )
    val b = work(
      SourceType.OpenAlex,
      "W7000000001",
      "Federated Recommendation at Scale",
      Some(2021),
      names("Wei Wang", "Eve Evans", "Fay Ford"),
      Some("conf/adv")
    )
    val d = decide(mentionCandidate(a, 1, b, 1), context(a, b))
    assert(d.decision.decision != MatchOutcome.Accepted, show(d))
  }

  test("R-CN-ER-3: different dblp homonym numbers stay apart even with all other evidence equal") {
    val a = work(
      SourceType.Dblp,
      "conf/adv/H1",
      "Graph Partitioning Heuristics",
      Some(2019),
      names("Wei Wang 0001", "Cat Clark", "Dan Davis"),
      Some("conf/adv")
    )
    val b = work(
      SourceType.Dblp,
      "conf/adv/H2",
      "Graph Partitioning Heuristics Revisited",
      Some(2019),
      names("Wei Wang 0002", "Cat Clark", "Dan Davis"),
      Some("conf/adv")
    )
    val c = mentionCandidate(a, 1, b, 1)
    assert(c.featureMap("coauthorJaccard") == 1.0, "J05/J06 see the same coauthors")
    val d = decide(c, context(a, b))
    assert(d.decision.decision != MatchOutcome.Accepted, show(d))
    assert(d.decision.reasonCodes.exists(_.startsWith("SOURCE_ID_DISAGREES_")), show(d))
  }

  // One paper with two coauthors "Wei Wang" and "Wen Wang", in DBLP and in OpenAlex.
  private val paperTitle = "Coauthors Who Share a Family Name"
  private val dblpPaper = work(
    SourceType.Dblp,
    "conf/adv/Twins21",
    paperTitle,
    Some(2021),
    names("Wei Wang", "Wen Wang", "Li Chen"),
    Some("conf/adv")
  )
  private val oaSameOrder = work(
    SourceType.OpenAlex,
    "W7000000002",
    paperTitle,
    Some(2021),
    names("Wei Wang", "Wen Wang", "Li Chen")
  )
  private val oaReordered = work(
    SourceType.OpenAlex,
    "W7000000003",
    paperTitle,
    Some(2021),
    names("Wen Wang", "Wei Wang", "Li Chen")
  )

  test("R-CN-ER-4: the same slot of one work in two sources is ACCEPTED (control case)") {
    val d = decide(mentionCandidate(dblpPaper, 1, oaSameOrder, 1), context(dblpPaper, oaSameOrder))
    assert(d.decision.decision == MatchOutcome.Accepted, show(d))
    assert(d.path == MatchPath.DeterministicBibliographic, show(d))
  }

  test("R-CN-ER-4: with context, 'Wei Wang' is never merged with 'Wen Wang' of a reordered list") {
    // DBLP position 1 is Wei; OpenAlex lists Wen first. Same title, year, position, team size.
    val c = mentionCandidate(dblpPaper, 1, oaReordered, 1)
    val d = decide(c, context(dblpPaper, oaReordered))
    assert(
      d.decision.decision != MatchOutcome.Accepted,
      s"'Wei Wang' (DBLP pos 1) merged with 'Wen Wang' (OpenAlex pos 1): ${show(d)}"
    )
  }

  test("R-CN-ER-4: without context, 'Wei Wang' is never merged with coauthor 'Wen Wang'") {
    // The J06 row alone (ResolveCandidates without --works): DBLP Wei (pos 1) vs OpenAlex Wen
    // (pos 2) of the same paper, author lists in the same order.
    val c = mentionCandidate(dblpPaper, 1, oaSameOrder, 2)
    val d = decide(c, EntityContext.empty)
    assert(
      d.decision.decision != MatchOutcome.Accepted,
      s"'Wei Wang' merged with coauthor 'Wen Wang' from J06 features: ${show(d)} " +
        s"features=${c.features.mkString(",")}"
    )
  }

  test("R-CN-ER-4: with context, different-slot coauthors of one paper are not ACCEPTED") {
    val d = decide(mentionCandidate(dblpPaper, 1, oaSameOrder, 2), context(dblpPaper, oaSameOrder))
    assert(d.decision.decision != MatchOutcome.Accepted, show(d))
  }

  test("R-CN-ER-5: J01 mention IDs follow source order; name pairs do not depend on the order") {
    val order1 = Seq("Ana Synth", "Bo Example", "Cy Fixture", "Dee Probe", "Wei Wang")
    val order2 = Seq("Wei Wang", "Dee Probe", "Ana Synth", "Cy Fixture", "Bo Example")
    def namePairs(key: String, ns: Seq[String]) = {
      val a = AdversarialSupport.accepted(
        AdversarialSupport.article(
          key,
          AdversarialSupport.authors(ns) + "<title>Reorder.</title><year>2020</year>"
        )
      )
      assert(a.work.authors.map(_.rawName) == ns.toVector, "positions follow the source order")
      assert(a.work.authors.map(_.position) == (1 to ns.size).toVector)
      val byId = a.work.authors.map(m => m.mentionId -> m.rawName).toMap
      val e = PairExpansion.expand(a.work.authors.map(m => TeamSlot(m.mentionId, m.position)))
      assert(e.pairs.size.toLong == PairExpansion.expectedPairCount(ns.size))
      (
        a.work.authors.map(_.mentionId),
        e.pairs.map(p => Set(byId(p.a.memberId), byId(p.b.memberId))).toSet
      )
    }
    val (ids1, pairs1) = namePairs("journals/adv/Ord", order1)
    val (ids2, pairs2) = namePairs("journals/adv/Ord", order2)
    assert(ids1 == ids2, "same key: mention IDs depend on position only")
    assert(pairs1 == pairs2, "the same people are paired whatever the author order")
    assert(pairs1.size == 10)
  }

  test(
    "R-CN-ER-6: two 'Wei Wang's on one paper are two mentions, one pair, and never a candidate"
  ) {
    val a = AdversarialSupport.accepted(
      AdversarialSupport.article(
        "journals/adv/TwoWang",
        AdversarialSupport.authors(
          Seq("Wei Wang", "Ann Adams", "Wei Wang")
        ) + "<title>Two.</title><year>2020</year>"
      )
    )
    val ms = a.work.authors
    assert(ms.map(_.normalizedName) == Vector("wei wang", "ann adams", "wei wang"))
    assert(ms.map(_.mentionId).distinct.size == 3)
    val e = PairExpansion.expand(ms.map(m => TeamSlot(m.mentionId, m.position)))
    assert(e.selfPairs == 0L && e.pairs.size == 3)
    val wangs = Set(ms(0).mentionId, ms(2).mentionId)
    assert(e.pairs.count(p => Set(p.a.memberId, p.b.memberId) == wangs) == 1)
    // A J06 candidate between the two slots of one work is refused by core validation.
    val twin = work(
      SourceType.Dblp,
      "journals/adv/TwoWang",
      "Two.",
      None,
      names("Wei Wang", "Ann Adams", "Wei Wang")
    )
    val refused =
      try { mentionCandidate(twin, 1, twin, 3); None }
      catch { case e: IllegalArgumentException => Some(e.getMessage) }
    assert(refused.exists(_.contains("two mentions of one work are never a candidate")), refused)
  }
}
