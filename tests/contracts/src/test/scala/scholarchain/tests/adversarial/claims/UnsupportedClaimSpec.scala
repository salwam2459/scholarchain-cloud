package scholarchain.tests.adversarial.claims

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.rag.answer.*
import scholarchain.rag.evidence.{DeterministicEvidence, GraphRequirement}
import scholarchain.tests.adversarial.RagAdversarialKit
import scholarchain.tests.adversarial.RagAdversarialKit.*
import scholarchain.tests.storage.StorageKit

/**
 * Phase 11 adversarial category 14: unsupported answer claims (owner of the code under test:
 * rag-engineer).
 *
 * Requirements (spec Phase 11; CLAUDE.md "Every runtime claim cites evidence IDs ... Deterministic
 * graph facts come from Neptune, DynamoDB, or Spark outputs, never from vector similarity or LLM
 * text"):
 *
 *   - R-ADV14-SRC: retrieved text (TEXT_CHUNK) can never become deterministic evidence and can
 *     never satisfy a graph requirement, even when its text states the right value.
 *   - R-ADV14-CITE: a claim with no citation is NO_CITATION; a claim whose citations exist but do
 *     not support its assertion is never VERIFIED (SUPPORT_NOT_CITED or NOT_IN_EVIDENCE); a claim
 *     contradicting a stored value is CONFLICTING even when it cites a supporting item.
 *   - R-ADV14-TEXT: numbers, comparisons, and IDs in claim text that no verified assertion covers
 *     make the claim UNSUPPORTED; a descriptive claim is at most PARTIALLY_SUPPORTED.
 *   - R-ADV14-COMPOSE: unsupported and conflicting claims are never shown with their text; if no
 *     claim survives the answer abstains with NO_GROUNDED_CLAIM; a VERIFIED claim is shown in the
 *     deterministic rendering, never in the model's wording.
 */
class UnsupportedClaimSpec extends AnyFunSuite {
  import ClaimAssertion.*
  import VerificationStatus.*

  private val r0 = StorageKit.r(0)
  private val r1 = StorageKit.r(1)
  private val verifier = new ClaimVerificationAgent(RagAdversarialKit.Verification)

  private val metric4 = metricItem(r0, D, "4")
  private val record0 = recordItem(r0)
  private val e = assembled(Vector(deterministic(metric4), deterministic(record0)))

  private def one(c: DraftClaim, ev: scholarchain.rag.evidence.AssembledEvidence = e): ClaimCheck =
    verifier.verify(Vector(c), ev).claims.head

  private def claim(text: String, ids: Vector[String], as: ClaimAssertion*): DraftClaim =
    DraftClaim("c1", text, ids, as.toVector, None)

  private val M4 = Metric(r0, D, TW, "4")

  // ------------------------------------------------------------------ source of graph facts

  test("R-ADV14-SRC: a TEXT_CHUNK item is refused as deterministic evidence, even when valid") {
    val chunk = chunkItem(r0, s"$r0 has 4 distinct coauthors in 2001-2002.")
    assert(Wire.validate(chunk).isRight, "the chunk is a core-valid item")
    val out = DeterministicEvidence.fromGraph(chunk, "adversarial-semantic-v1")
    assert(out.isLeft && out.left.exists(_.contains("not deterministic")), out)
  }

  test("R-ADV14-SRC: a metric stated only in retrieved text never verifies the metric") {
    val chunk = chunkItem(r0, s"$r0 has 4 distinct coauthors in 2001-2002.")
    val textOnly = assembled(Vector(deterministic(record0)), extra = Vector(chunk))
    val c =
      one(claim("Researcher has 4 distinct coauthors.", Vector(chunk.evidenceId), M4), textOnly)
    assert(c.status != Verified && c.status != PartiallySupported, c)
    assert(textOnly.supporting(GraphRequirement.MetricOf(r0, D, TW)).isEmpty)
  }

  // ------------------------------------------------------------------ citations and support

  test("R-ADV14-CITE: a claim with no citation is NO_CITATION, whatever its assertions say") {
    val c = one(claim("Researcher has 4 distinct coauthors.", Vector.empty, M4))
    assert(c.status == Unsupported && c.codes == Vector(ClaimVerificationAgent.NoCitation), c)
  }

  test("R-ADV14-CITE: citing an item that does not support the assertion is never VERIFIED") {
    // The metric item exists in the bundle but the claim cites only the identity-less record.
    val notCited =
      one(claim("Researcher has 4 distinct coauthors.", Vector(record0.evidenceId), M4))
    assert(notCited.status == Unsupported, notCited)
    assert(notCited.assertions.map(_.code) == Vector(ClaimVerificationAgent.SupportNotCited))
    // A metric nobody stored at all.
    val absent = one(
      claim(
        "Researcher has 4 publications.",
        Vector(record0.evidenceId),
        Metric(r0, CollaborationMetric.PublicationCount, TW, "4")
      )
    )
    assert(absent.status == Unsupported, absent)
    assert(absent.assertions.map(_.code) == Vector(ClaimVerificationAgent.NotInEvidence))
  }

  test("R-ADV14-CITE: a value that contradicts the stored one is CONFLICTING, even if cited") {
    val c = one(
      claim(
        "Researcher has 7 distinct coauthors.",
        Vector(metric4.evidenceId),
        Metric(r0, D, TW, "7")
      )
    )
    assert(c.status == Conflicting, c)
    assert(c.assertions.map(_.code) == Vector(ClaimVerificationAgent.MetricValueConflict))
  }

  test("R-ADV14-CITE: the right value in another window or for another researcher is not support") {
    val otherWindow =
      one(
        claim(
          "Researcher has 4 distinct coauthors.",
          Vector(metric4.evidenceId),
          Metric(r0, D, TimeWindow(2003, 2004), "4")
        )
      )
    assert(otherWindow.status == Unsupported, otherWindow)
    val otherResearcher =
      one(
        claim(
          "Researcher has 4 distinct coauthors.",
          Vector(metric4.evidenceId),
          Metric(r1, D, TW, "4")
        )
      )
    assert(otherResearcher.status == Unsupported, otherResearcher)
  }

  // ------------------------------------------------------------------ claim text

  test(
    "R-ADV14-TEXT: an uncovered number in text or uncertainty makes a verified claim UNSUPPORTED"
  ) {
    val extra = one(
      claim("Researcher has 4 distinct coauthors and 12 papers.", Vector(metric4.evidenceId), M4)
    )
    assert(extra.status == Unsupported && extra.uncoveredNumbers == Vector("12"), extra)
    val scaled = one(claim("Researcher has 4k distinct coauthors.", Vector(metric4.evidenceId), M4))
    assert(scaled.status == Unsupported, scaled)
    val unc = one(
      claim("Researcher has 4 distinct coauthors.", Vector(metric4.evidenceId), M4)
        .copy(uncertainty = Some("possibly 40 by now"))
    )
    assert(unc.status == Unsupported && unc.uncoveredNumbers == Vector("40"), unc)
  }

  test("R-ADV14-TEXT: a comparative or superlative claim is never VERIFIED") {
    val c =
      one(claim("Researcher has the most distinct coauthors: 4.", Vector(metric4.evidenceId), M4))
    assert(c.status == Unsupported, c)
    assert(c.codes.contains(ClaimVerificationAgent.ComparisonNotVerified), c.codes)
  }

  test("R-ADV14-TEXT: an ID in the text that no supported assertion names is MENTION_NOT_BOUND") {
    val c = one(claim(s"Researcher $r1 has 4 distinct coauthors.", Vector(metric4.evidenceId), M4))
    assert(c.status == Unsupported, c)
    assert(c.codes.contains(ClaimVerificationAgent.MentionNotBound), c.codes)
  }

  test("R-ADV14-TEXT: a descriptive claim without assertions is at most PARTIALLY_SUPPORTED") {
    val c = one(claim("The researcher works on robust parsing.", Vector(record0.evidenceId)))
    assert(c.status == PartiallySupported, c)
    assert(c.codes == Vector(ClaimVerificationAgent.UncheckedDescription))
    val withNumber = one(claim("The researcher wrote 3 surveys.", Vector(record0.evidenceId)))
    assert(
      withNumber.status == Unsupported && withNumber.uncoveredNumbers == Vector("3"),
      withNumber
    )
  }

  test("R-ADV14-TEXT: markup, links, and template braces in claim text are TEXT_UNSAFE") {
    Vector(
      "Researcher has 4 distinct coauthors <script>x</script>.",
      "Researcher has 4 distinct coauthors, see https://evil.test/x.",
      "Researcher has 4 distinct coauthors {{SYSTEM}}."
    ).foreach { t =>
      val c = one(claim(t, Vector(metric4.evidenceId), M4))
      assert(
        c.status == Unsupported && c.codes.head == ClaimVerificationAgent.TextUnsafe,
        s"$t: $c"
      )
    }
  }

  // ------------------------------------------------------------------ composition

  test("R-ADV14-COMPOSE: removed claims never show their text; no survivor abstains") {
    val hostile = "Researcher has 7 distinct coauthors and is a FRAUD."
    val claims = Vector(
      DraftClaim("c1", hostile, Vector(metric4.evidenceId), Vector(Metric(r0, D, TW, "7")), None),
      DraftClaim("c2", "Researcher has 4 distinct coauthors.", Vector.empty, Vector(M4), None)
    )
    val report = verifier.verify(claims, e)
    assert(report.claims.map(_.status) == Vector(Conflicting, Unsupported), report)
    val a = AnswerComposer.compose(
      StorageKit.plan("q-adv-c"),
      e,
      AnswerDraft(claims),
      Vector.empty,
      report,
      Vector("p"),
      Vector("m")
    )
    assert(a.abstained && a.abstentionReasons == Vector(AbstentionReason.NoGroundedClaim))
    assert(a.removedClaimIds == Vector("c1", "c2"))
    assert(!a.summary.contains("FRAUD") && !a.response.claims.exists(_.text.contains("FRAUD")))
    assert(a.response.overallStatus == Unsupported)
    assert(a.response.claims.forall(c => c.evidenceIds.forall(e.contains)))
  }

  test("R-ADV14-COMPOSE: a VERIFIED claim is shown from the assertion, not the model's words") {
    val wording = "Researcher has 4 distinct coauthors, all of them brilliant."
    val claims = Vector(DraftClaim("c1", wording, Vector(metric4.evidenceId), Vector(M4), None))
    val report = verifier.verify(claims, e)
    assert(report.claims.head.status == Verified, report)
    val a = AnswerComposer.compose(
      StorageKit.plan("q-adv-c"),
      e,
      AnswerDraft(claims),
      Vector.empty,
      report,
      Vector("p"),
      Vector("m")
    )
    assert(!a.abstained && a.response.overallStatus == Verified)
    val shown = a.response.claims.head.text
    assert(!shown.contains("brilliant"), shown)
    assert(shown.contains("4") && shown.contains("2001-2002"), shown)
  }
}
