package scholarchain.rag.answer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.graph.GraphFixtures
import scholarchain.rag.pipeline.PipelineFixtures

/**
 * The final-answer rule: VERIFIED kept, PARTIALLY_SUPPORTED kept and labeled, UNSUPPORTED and
 * CONFLICTING removed (text never shown, labeled placeholder kept), overall status by rule.
 */
class AnswerComposerSpec extends AnyFunSuite {
  import GraphFixtures.{H, TW}

  private val w = PipelineFixtures.world()
  private val r = w.pipeline.answer(
    "s",
    "q-c-1",
    "How many distinct coauthors does \"Hub Researcher\" have? Which community is \"Hub Researcher\" in?"
  )
  private val e = r.assembled.get
  private val plan = r.plan.get.plan
  private val D = CollaborationMetric.DistinctCoauthorCount
  private val metric =
    e.deterministic.find(d => d.item.metric.contains(D) && d.item.targetId == H).get.evidenceId
  private val verifier = new ClaimVerificationAgent(PipelineFixtures.settings().verification)

  private def compose(claims: DraftClaim*) = {
    val d = AnswerDraft(claims.toVector)
    AnswerComposer.compose(
      plan,
      e,
      d,
      Vector.empty,
      verifier.verify(d.claims, e),
      Vector("p"),
      Vector("m")
    )
  }

  private val good = DraftClaim(
    "good",
    "Hub Researcher has 4 distinct coauthors.",
    Vector(metric),
    Vector(ClaimAssertion.Metric(H, D, TW, "4")),
    None
  )
  private val bad = DraftClaim(
    "bad",
    "Hub Researcher has 999 distinct coauthors.",
    Vector(metric),
    Vector(ClaimAssertion.Metric(H, D, TW, "999")),
    None
  )
  private val invented =
    DraftClaim("inv", "Hub Researcher won 7 awards.", Vector(metric), Vector.empty, None)
  private val described = DraftClaim(
    "ctx",
    "The community is described in retrieved text.",
    e.semantic.take(1).map(_.evidenceId),
    Vector.empty,
    None
  )

  test("removed claims never show their text; kept claims are labeled by status") {
    val a = compose(good, bad, invented, described)
    val byId = a.response.claims.map(c => c.claimId -> c).toMap
    assert(
      byId("good").verificationStatus == VerificationStatus.Verified && byId(
        "good"
      ).text == "Hub Researcher has stored DISTINCT_COAUTHOR_COUNT 4 in 2020-2026."
    )
    assert(byId("bad").verificationStatus == VerificationStatus.Conflicting)
    assert(byId("inv").verificationStatus == VerificationStatus.Unsupported)
    Vector("bad", "inv").foreach { id =>
      assert(byId(id).text.startsWith(s"Not shown: claim $id was "))
      assert(byId(id).uncertainty.exists(_.startsWith("Removed by verification")))
    }
    assert(!a.response.summary.contains("999") && !a.response.summary.contains("awards"))
    assert(
      a.response.summary.contains(
        "Not shown (failed verification): bad (CONFLICTING), inv (UNSUPPORTED)."
      )
    )
    assert(a.removedClaimIds == Vector("bad", "inv"))
    if (described.evidenceIds.nonEmpty) {
      assert(byId("ctx").verificationStatus == VerificationStatus.PartiallySupported)
      assert(a.response.summary.contains("[Partially supported: it is descriptive text"))
    }
    assert(a.response.overallStatus == VerificationStatus.Conflicting)
    assert(
      Wire.validate(a.response).isRight && AnswerResponse.checkAgainst(a.response, e.bundle).isEmpty
    )
  }

  test("overall status: all VERIFIED is VERIFIED; no kept claim abstains with NO_GROUNDED_CLAIM") {
    assert(compose(good).response.overallStatus == VerificationStatus.Verified)
    val none = compose(bad, invented)
    assert(none.abstained && none.abstentionReasons == Vector(AbstentionReason.NoGroundedClaim))
    assert(none.response.overallStatus == VerificationStatus.Unsupported)
    assert(none.response.summary.startsWith("Abstained: no drafted claim could be verified"))
  }

  test(
    "the summary defines the measures present, states the ranking basis, and lists missing evidence"
  ) {
    val a = compose(good)
    assert(a.response.summary.contains("Collaboration breadth (DISTINCT_COAUTHOR_COUNT, C_r)"))
    assert(a.response.summary.contains("Collaboration intensity (WEIGHTED_DEGREE, W_r"))
    val ranked = w.pipeline.answer(
      "s",
      "q-c-2",
      "Which researchers have the most distinct coauthors in 2020-2026?"
    )
    assert(
      ranked.answer.summary.contains(
        "Ranking basis: the stored DISTINCT_COAUTHOR_COUNT value computed by Spark; no composite score is used."
      )
    )
    val temporal = w.pipeline.answer(
      "s",
      "q-c-3",
      "How did the collaboration of \"Hub Researcher\" change between 2010-2019 and 2020-2026?"
    )
    assert(temporal.answer.summary.contains("Missing evidence: WINDOW_NOT_LOADED"))
  }

  test(
    "a VERIFIED claim shows text rendered from its verified assertions, never the draft wording"
  ) {
    // "Zed Unknown" is no stored name in the bundle, so binding cannot see it; rendering drops it
    val embellished = DraftClaim(
      "emb",
      "Hub Researcher has 4 distinct coauthors, all through Zed Unknown.",
      Vector(metric),
      Vector(ClaimAssertion.Metric(H, D, TW, "4")),
      Some("Zed Unknown says so.")
    )
    val a = compose(embellished)
    val c = a.response.claims.head
    assert(c.verificationStatus == VerificationStatus.Verified)
    assert(c.text == "Hub Researcher has stored DISTINCT_COAUTHOR_COUNT 4 in 2020-2026.")
    assert(c.uncertainty.isEmpty)
    assert(!a.response.summary.contains("Zed Unknown"))
    assert(a.response.summary.contains(c.text))
    assert(VerifiedClaimRendering.Version == "verified-claim-rendering-v1")
    assert(AnswerComposer.Version == "answer-composition-v2")
  }

  test("a VERIFIED report for a claim without assertions is shown only as partially supported") {
    val d = AnswerDraft(Vector(invented))
    val honest = verifier.verify(d.claims, e)
    val forged = honest.copy(claims =
      honest.claims.map(_.copy(status = VerificationStatus.Verified, codes = Vector.empty))
    )
    val a = AnswerComposer.compose(plan, e, d, Vector.empty, forged, Vector("p"), Vector("m"))
    val c = a.response.claims.head
    assert(c.verificationStatus == VerificationStatus.PartiallySupported)
    assert(a.response.summary.contains("[Partially supported: it is descriptive text"))
    assert(a.response.overallStatus == VerificationStatus.PartiallySupported)
  }
}
