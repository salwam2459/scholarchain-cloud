package scholarchain.tests.adversarial.edges

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.er.context.EntityContext
import scholarchain.er.identifiers.{ExactIds, IdFamily, IdScheme}
import scholarchain.er.policy.MatchPath
import scholarchain.tests.adversarial.ErKit.*

/**
 * Phase 11, category 6: coauthor edges whose researcher endpoints are unresolved or conflicting.
 *
 * Mention-level pairs (J08) become researcher-level edges only after entity resolution (Spark
 * `IdentityResolution`, Scala 2.12, covered by `tests/spark-fixtures`). This suite attacks the
 * Scala 3 side of that hand-off: the ER decisions that must stay CONFLICT or non-ACCEPTED, and the
 * core contracts that must refuse an edge whose endpoints are not resolved researchers.
 *
 * Requirements (er-v1-policy.md rules 1 to 5; core `CoauthorEdge`, `CoauthorEdgeId`,
 * `CoauthorPair`, `MentionPairCandidate`, `MatchDecision` scaladoc; CLAUDE.md "only ACCEPTED pairs
 * merge"):
 *   - R-EDGE-1 an authoritative ORCID conflict is a CONFLICT whatever the other evidence, even when
 *     the deterministic same-work rule would otherwise accept; it is marked as supported.
 *   - R-EDGE-2 one ORCID in two spellings agrees; an invalid ORCID is audited and is no evidence.
 *   - R-EDGE-3 a candidate whose endpoints are missing from the ER context, with name-only J06
 *     features, is never ACCEPTED, and the missing features are reported.
 *   - R-EDGE-4 a researcher-level coauthor edge needs two well-formed, distinct researcher IDs in
 *     canonical order: mention IDs (unresolved endpoints), a merge-induced self pair, a reversed
 *     pair, or a forged edge ID are refused, never repaired.
 *   - R-EDGE-5 a mention pair whose mention IDs do not match their positions or work is refused.
 *   - R-EDGE-6 a decision record cannot be forged: its ID is recomputed from (source, target,
 *     policy, run), and its run must match its provenance.
 */
class UnresolvedConflictingEndpointSpec extends AnyFunSuite {

  private val title = "Endpoints Under Conflict"

  private def pair(orcidA: Option[String], orcidB: Option[String]) = {
    val a = work(
      SourceType.Dblp,
      "conf/adv/End21",
      title,
      Some(2021),
      Vector(Author("Ana Synth", orcidA), Author("Bo Example")),
      Some("conf/adv")
    )
    val b = work(
      SourceType.OpenAlex,
      "W7100000001",
      title,
      Some(2021),
      Vector(Author("Ana Synth", orcidB), Author("Bo Example"))
    )
    (a, b)
  }

  test("R-EDGE-1: a same-slot cross-source pair with different ORCIDs is CONFLICT, not merged") {
    val (a, b) = pair(Some(orcidFor(11)), Some(orcidFor(12)))
    val c = mentionCandidate(a, 1, b, 1)
    Vector(context(a, b), EntityContext.empty).foreach { ctx =>
      val d = decide(c, ctx)
      assert(d.decision.decision == MatchOutcome.Conflict, show(d))
      assert(d.path == MatchPath.ExactId, show(d))
      assert(d.decision.reasonCodes.contains("AUTHORITATIVE_ID_CONFLICT"), show(d))
      assert(d.decision.reasonCodes.contains("ID_CONFLICT_ORCID"), show(d))
      assert(!d.llmBandEligible, "a conflict is never sent to the LLM")
    }
    // Control: without ORCIDs the same pair is merged by the deterministic same-work rule.
    val (a0, b0) = pair(None, None)
    val d0 = decide(mentionCandidate(a0, 1, b0, 1), context(a0, b0))
    assert(d0.decision.decision == MatchOutcome.Accepted, show(d0))
    assert(d0.path == MatchPath.DeterministicBibliographic, show(d0))
  }

  test("R-EDGE-1: an ORCID conflict marked only in the J06 flags still wins over context") {
    val (a, b) = pair(None, None)
    val forged = mentionCandidate(a, 1, b, 1).featureMap ++
      Map("orcidBothKnown" -> 1.0, "orcidEqual" -> 0.0)
    val d = decide(mentionCandidateWith(a, 1, b, 1, forged), context(a, b))
    assert(d.decision.decision == MatchOutcome.Conflict, show(d))
  }

  test("R-EDGE-2: one ORCID in URL, lowercase, and padded spellings agrees and is ACCEPTED") {
    val x = scholarchain.tests.hadoop.SourceEnvelopes.orcidWithX
    val spellings = Vector(x, "https://orcid.org/" + x.toLowerCase + " ", " http://orcid.org/" + x)
    // The ER identifier sets agree for every raw spelling.
    val sets =
      spellings.map(s => scholarchain.er.identifiers.IdSet.empty.add(IdScheme.Orcid, Some(s)))
    assert(sets.map(_.get(IdScheme.Orcid)).distinct == Vector(Set(x)), sets)
    // J01/J02 store the normalized iD (core AuthorMention requires it), so J06 sees one string.
    val (a, b) =
      pair(Some(right(Orcid.normalize(spellings(1)))), Some(right(Orcid.normalize(spellings(2)))))
    assert((a.authors ++ b.authors).forall(m => Wire.validate(m).isRight))
    val d = decide(mentionCandidate(a, 1, b, 1), context(a, b))
    assert(d.decision.decision == MatchOutcome.Accepted, show(d))
    assert(d.path == MatchPath.ExactId, show(d))
    assert(d.decision.reasonCodes.contains("EXACT_ID_MATCH_ORCID"), show(d))
  }

  test("R-EDGE-2: an invalid ORCID (wrong check character) is audited and is no evidence") {
    val good = orcidFor(21)
    val bad = good.dropRight(1) + (if (good.last == '0') "1" else "0")
    assert(!Orcid.isValid(bad))
    val (a, b) = pair(Some(good), Some(bad))
    val ctx = context(a, b)
    val mb = ctx.mentions(b.authors.head.mentionId)
    assert(mb.ids.get(IdScheme.Orcid).isEmpty)
    assert(mb.ids.invalid == Vector("orcid" -> bad))
    val ma = ctx.mentions(a.authors.head.mentionId)
    val cmp = ExactIds.compare(ma.ids, mb.ids, IdFamily.Person)
    assert(!cmp.agreements.contains(IdScheme.Orcid) && !cmp.disagreements.contains(IdScheme.Orcid))
  }

  test("R-EDGE-3: endpoints missing from the context with name-only J06 features stay apart") {
    val (a, b) = pair(None, None)
    val nameOnly = Map(
      "blockCount" -> 1.0,
      "coauthorJaccard" -> 0.0,
      "coauthorOverlap" -> 0.0,
      "firstInitialEqual" -> 1.0,
      "firstTokenEqual" -> 1.0,
      "lastNameEqual" -> 1.0,
      "nameExact" -> 1.0,
      "nameJaroWinkler" -> 1.0,
      "nameTokenJaccard" -> 1.0,
      "orcidBothKnown" -> 0.0,
      "orcidEqual" -> 0.0,
      "sameSource" -> 0.0,
      "sameVenue" -> 0.0,
      "titleTokenJaccard" -> 0.0,
      "venueKnown" -> 0.0,
      "yearGap" -> -1.0,
      "yearKnown" -> 0.0
    )
    val d = decide(mentionCandidateWith(a, 1, b, 1, nameOnly), EntityContext.empty)
    assert(d.decision.decision != MatchOutcome.Accepted, show(d))
    assert(d.decision.rulesFired.contains("features.j06"), show(d))
    assert(
      d.decision.reasonCodes.exists(_.startsWith("FEATURE_UNAVAILABLE_")),
      s"missing context must be visible: ${show(d)}"
    )
  }

  // ---- core contracts for researcher-level edges

  private val window = TimeWindow(2015, 2024)
  private val policyVersion = "coauthor-v1"
  private val idA = right(ResearcherId.identity("spark-identity-cluster-v1", "mention:anchor:a"))
  private val idB = right(ResearcherId.identity("spark-identity-cluster-v1", "mention:anchor:b"))
  private val orcidR = right(ResearcherId.orcid(orcidFor(31)))
  private val (lo, hi) = right(CoauthorPair.canonical(idA, idB))
  private val workRef = right(WorkId.of(WorkIdNamespace.DblpKey, "conf/adv/Edge"))

  private def edge(a: String, b: String, id: Option[String] = None): CoauthorEdge =
    CoauthorEdge(
      SchemaVersions.CoauthorEdge.current,
      id.getOrElse(
        CoauthorEdgeId.of(a, b, window, policyVersion).getOrElse("coauthor-edge:v1:" + "0" * 64)
      ),
      a,
      b,
      window,
      policyVersion,
      1L,
      2020,
      2020,
      Vector(workRef),
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        "edge-fixture",
        "adversarial-snapshot-1",
        erRunId,
        "tests.adversarial",
        Some(policyVersion),
        Vector(workRef)
      )
    )

  private def errors(e: CoauthorEdge): Vector[String] =
    Wire.validate(e).left.toOption.getOrElse(Vector.empty).map(x => s"${x.path} ${x.code}")

  test("R-EDGE-4: a valid researcher edge validates (control) and its ID is recomputable") {
    assert(errors(edge(lo, hi)).isEmpty)
    val (first, second) = right(CoauthorPair.canonical(orcidR, idA))
    assert(first == idA, "identity IDs sort before ORCID-based IDs")
    assert(errors(edge(first, second)).isEmpty)
  }

  /** The structured validation errors of `e`: (field, code), the field without its root path. */
  private def issues(e: CoauthorEdge): Set[(String, ValidationCode)] =
    Wire
      .validate(e)
      .left
      .toOption
      .getOrElse(Vector.empty)
      .map(x => x.path.split('.').last -> x.code)
      .toSet

  test("R-EDGE-4: mention IDs (unresolved endpoints) are refused as researcher endpoints") {
    val m1 = right(MentionId.of(SourceType.Dblp, "conf/adv/Edge", 1))
    val m2 = right(MentionId.of(SourceType.Dblp, "conf/adv/Edge", 2))
    val (x, y) = right(CoauthorPair.canonical(m1, m2))
    assert(CoauthorEdgeId.of(x, y, window, policyVersion).isLeft)
    // No edge ID can be derived for mention endpoints, so any edge ID is a forgery; the endpoint
    // checks are asserted by their own field and code, so the refusal is attributable to them.
    val errs = issues(edge(x, y, Some("coauthor-edge:v1:" + "1" * 64)))
    assert(errs.contains("researcherA" -> ValidationCode.MalformedId), errs)
    assert(errs.contains("researcherB" -> ValidationCode.MalformedId), errs)
  }

  test("R-EDGE-4: one resolved and one unresolved endpoint: only the mention endpoint is refused") {
    val m1 = right(MentionId.of(SourceType.Dblp, "conf/adv/Edge", 1))
    val (p, q) = right(CoauthorPair.canonical(lo, m1))
    assert(CoauthorEdgeId.of(p, q, window, policyVersion).isLeft)
    val (mentionField, resolvedField) =
      if (p == m1) ("researcherA", "researcherB") else ("researcherB", "researcherA")
    val errs = issues(edge(p, q, Some("coauthor-edge:v1:" + "2" * 64)))
    assert(errs.contains(mentionField -> ValidationCode.MalformedId), errs)
    assert(
      !errs.contains(resolvedField -> ValidationCode.MalformedId),
      s"the resolved endpoint $resolvedField is well formed: $errs"
    )
  }

  test("R-EDGE-4: a merge-induced self pair is refused at every layer, by the pair check") {
    assert(CoauthorPair.canonical(lo, lo).isLeft)
    assert(CoauthorEdgeId.of(lo, lo, window, policyVersion).isLeft)
    val errs = issues(edge(lo, lo, Some("coauthor-edge:v1:" + "3" * 64)))
    assert(errs.contains("researcherB" -> ValidationCode.NonCanonicalPair), errs)
    // the endpoints are well-formed researcher IDs, and a non-canonical pair is not re-derived:
    // the refusal comes from the pair check alone
    assert(!errs.exists(_._2 == ValidationCode.MalformedId), errs)
    assert(!errs.exists(_._1 == "edgeId"), errs)
  }

  test("R-EDGE-4: a reversed pair and a forged edge ID are refused, never reordered") {
    assert(CoauthorEdgeId.of(hi, lo, window, policyVersion).isLeft)
    val good = right(CoauthorEdgeId.of(lo, hi, window, policyVersion))
    val reversed = issues(edge(hi, lo, Some(good)))
    assert(reversed == Set("researcherB" -> ValidationCode.NonCanonicalPair), reversed)
    val otherWindow = right(CoauthorEdgeId.of(lo, hi, TimeWindow(2000, 2024), policyVersion))
    val forged = issues(edge(lo, hi, Some(otherWindow)))
    assert(forged == Set("edgeId" -> ValidationCode.IdMismatch), s"forged edge ID: $forged")
    val otherPolicy = right(CoauthorEdgeId.of(lo, hi, window, "coauthor-v2"))
    val forgedPolicy = issues(edge(lo, hi, Some(otherPolicy)))
    assert(forgedPolicy == Set("edgeId" -> ValidationCode.IdMismatch), forgedPolicy)
  }

  test("R-EDGE-5: a mention pair whose IDs do not match positions or work is refused") {
    val key = "conf/adv/Pos"
    val m = (1 to 3).map(p => right(MentionId.of(SourceType.Dblp, key, p))).toVector
    val wid = right(WorkId.of(WorkIdNamespace.DblpKey, key))
    def cand(a: (String, Int), b: (String, Int), rec: String = key, team: Int = 3) =
      right(
        MentionPairCandidate.canonical(
          a,
          b,
          wid,
          SourceType.Dblp,
          rec,
          Some(2020),
          team,
          prov(SourceType.Dblp, rec)
        )
      )
    assert(Wire.validate(cand(m(0) -> 1, m(1) -> 2)).isRight, "control")
    assert(Wire.validate(cand(m(0) -> 2, m(1) -> 1)).isLeft, "swapped positions")
    assert(Wire.validate(cand(m(0) -> 1, m(2) -> 2)).isLeft, "position 3 mention at 2")
    assert(Wire.validate(cand(m(0) -> 1, m(1) -> 2, rec = "conf/adv/Other")).isLeft, "other work")
    assert(Wire.validate(cand(m(0) -> 1, m(2) -> 3, team = 2)).isLeft, "position beyond team")
    assert(
      MentionPairCandidate
        .canonical(
          m(0) -> 1,
          m(0) -> 1,
          wid,
          SourceType.Dblp,
          key,
          None,
          3,
          prov(SourceType.Dblp, key)
        )
        .isLeft
    )
  }

  test("R-EDGE-6: a forged or tampered decision record fails core validation") {
    val (a, b) = pair(Some(orcidFor(41)), Some(orcidFor(42)))
    val d = decide(mentionCandidate(a, 1, b, 1), context(a, b)).decision
    assert(d.decision == MatchOutcome.Conflict && Wire.validate(d).isRight)
    // Flip the outcome to ACCEPTED: still valid as a record, so the ID scheme must bind the policy
    // and run; tamper with those and the record is refused.
    val otherRun = right(
      RunId.of(
        "tests.adversarial.er",
        "test-code",
        Sha256.contentHash("x"),
        Sha256.contentHash("y"),
        "c" * 32
      )
    )
    assert(Wire.validate(d.copy(runId = otherRun)).isLeft, "run differs from provenance and ID")
    assert(Wire.validate(d.copy(policyVersion = "er-v0")).isLeft, "policy not in the decision ID")
    assert(
      Wire.validate(d.copy(sourceId = d.targetId, targetId = d.sourceId)).isLeft,
      "swapped endpoints"
    )
    assert(Wire.validate(d.copy(confidence = 1.5)).isLeft)
  }
}
