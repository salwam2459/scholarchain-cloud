package scholarchain.er.policy

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{MatchDecision, MatchDecisionId, MatchOutcome, SourceType, Wire}
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.context.EntityContext

class DecisionEngineSpec extends AnyFunSuite {
  private val policy = TestData.policy

  private def decide(c: MatchCandidate, ctx: EntityContext = EntityContext.empty): Decided =
    DecisionEngine
      .decide(c, ctx, policy, TestData.stamp)
      .fold(e => fail(e.mkString("; ")), identity)

  /** Strong non-ID evidence: identical name, two shared coauthors, same venue, same year. */
  private val strongJ06 = TestData.nameOnlyJ06 ++ Map(
    "coauthorOverlap" -> 3.0,
    "coauthorJaccard" -> 0.6,
    "venueKnown" -> 1.0,
    "sameVenue" -> 1.0,
    "yearKnown" -> 1.0,
    "yearGap" -> 0.0,
    "titleTokenJaccard" -> 0.5
  )

  private def dblp(key: String, title: String, authors: Author*) =
    TestData.work(SourceType.Dblp, key, title, Some(2020), authors.toVector)

  // ---- exact-ID conflict never merges

  test("different ORCIDs (J06 flags) give CONFLICT, even with evidence that would accept") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val j06 = strongJ06 ++ Map("orcidBothKnown" -> 1.0, "orcidEqual" -> 0.0)
    val withoutOrcid = decide(TestData.mentionCandidate(wa, 1, wb, 1, strongJ06))
    assert(withoutOrcid.decision.decision == MatchOutcome.Accepted, "the evidence alone accepts")
    val d = decide(TestData.mentionCandidate(wa, 1, wb, 1, j06))
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.path == MatchPath.ExactId)
    assert(d.decision.rulesFired.contains("exact-id.orcid.conflict"))
    assert(d.decision.reasonCodes.contains("AUTHORITATIVE_ID_CONFLICT"))
    assert(d.decision.reasonCodes.contains("CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE"))
    assert(d.decision.features.get("er.orcidAgreement").contains(0.0))
  }

  test("different ORCIDs from context give CONFLICT even when a source ID agrees") {
    val wa = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "T1",
      Some(2020),
      Vector(Author("Ana Synth", Some(TestData.OrcidA), Some("A5")))
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W2",
      "T2",
      Some(2020),
      Vector(Author("Ana Synth", Some(TestData.OrcidB), Some("A5")))
    )
    val d = decide(
      TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06),
      TestData.context(Vector(wa, wb))
    )
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.decision.reasonCodes.contains("ID_AGREES_OPENALEX_AUTHOR"))
    assert(d.decision.reasonCodes.contains("CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE"))
  }

  test("context and J06 that contradict on ORCID are treated as a conflict, never an agreement") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth", Some(TestData.OrcidA)))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth", Some(TestData.OrcidA)))
    val j06 = TestData.nameOnlyJ06 ++ Map("orcidBothKnown" -> 1.0, "orcidEqual" -> 0.0)
    val d = decide(TestData.mentionCandidate(wa, 1, wb, 1, j06), TestData.context(Vector(wa, wb)))
    assert(d.decision.decision == MatchOutcome.Conflict)
  }

  test("an unsupported ORCID conflict is still CONFLICT, marked as not supported") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val j06 = TestData.nameOnlyJ06 ++ Map("orcidBothKnown" -> 1.0, "orcidEqual" -> 0.0)
    val d = decide(TestData.mentionCandidate(wa, 1, wb, 1, j06))
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.decision.reasonCodes.contains("CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE"))
  }

  // ---- exact-ID agreement

  test("equal ORCIDs give ACCEPTED on the exact-ID path with the configured confidence") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("A. Synth"))
    val d = decide(
      TestData.mentionCandidate(
        wa,
        1,
        wb,
        1,
        TestData.nameOnlyJ06 ++ Map("orcidBothKnown" -> 1.0, "orcidEqual" -> 1.0)
      )
    )
    assert(d.decision.decision == MatchOutcome.Accepted)
    assert(d.path == MatchPath.ExactId)
    assert(d.decision.confidence == policy.exactIdConfidence)
    assert(d.decision.reasonCodes.contains("EXACT_ID_MATCH_ORCID"))
  }

  test("equal ORCIDs with different first initials give CONFLICT (name contradiction)") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth", Some(TestData.OrcidA)))
    val wb = dblp("conf/b/B1", "T2", Author("Kim Synth", Some(TestData.OrcidA)))
    val d = decide(
      TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06),
      TestData.context(Vector(wa, wb))
    )
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.decision.reasonCodes.contains("EXACT_ID_NAME_CONTRADICTION"))
  }

  test("an equal OpenAlex author ID gives ACCEPTED with the source-ID confidence") {
    val wa = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "T1",
      Some(2020),
      Vector(Author("Ana Synth", None, Some("A5")))
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W2",
      "T2",
      Some(2001),
      Vector(Author("Ana Synth", None, Some("A5")))
    )
    val d = decide(
      TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06),
      TestData.context(Vector(wa, wb))
    )
    assert(d.decision.decision == MatchOutcome.Accepted)
    assert(d.path == MatchPath.ExactId)
    assert(d.decision.confidence == policy.sourceIdConfidence)
    assert(d.decision.rulesFired.contains("source-id.openalex-author.agree"))
  }

  test("equal dblp homonym keys accept; different ones are negative evidence, not a conflict") {
    val wa = dblp("conf/a/A1", "T1", Author("Wei Wang 0001"))
    val wb = dblp("conf/b/B1", "T2", Author("Wei Wang 0001"))
    val wc = dblp("conf/c/C1", "T3", Author("Wei Wang 0002"))
    val ctx = TestData.context(Vector(wa, wb, wc))
    val same = decide(TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06), ctx)
    assert(same.decision.decision == MatchOutcome.Accepted)
    assert(same.decision.reasonCodes.contains("SOURCE_ID_MATCH_DBLP_PERSON"))
    val diff = decide(TestData.mentionCandidate(wa, 1, wc, 1, TestData.nameOnlyJ06), ctx)
    assert(diff.path == MatchPath.Probabilistic)
    assert(diff.decision.decision != MatchOutcome.Accepted)
    assert(diff.decision.reasonCodes.contains("SOURCE_ID_DISAGREES_DBLP_PERSON"))
    assert(diff.decision.features.get("er.externalIdAgreement").contains(0.0))
  }

  test("a score above accept never overrules a source split: different homonyms stay UNRESOLVED") {
    val wa = dblp("conf/a/A1", "Graph Mining", Author("Wei Wang 0001"), Author("Bo Lee"))
    val wc = dblp("conf/c/C1", "Graph Mining", Author("Wei Wang 0002"), Author("Bo Lee"))
    val wd = dblp("conf/d/D1", "Graph Mining", Author("Wei Wang"), Author("Bo Lee"))
    val ctx = TestData.context(Vector(wa, wc, wd))
    val split = decide(TestData.mentionCandidate(wa, 1, wc, 1, strongJ06), ctx)
    assert(split.decision.features("er.score") >= policy.settings.acceptThreshold)
    assert(split.decision.decision == MatchOutcome.Unresolved)
    assert(split.path == MatchPath.Probabilistic)
    assert(split.decision.rulesFired.contains("source-id.disagreement.blocks-accept"))
    assert(split.decision.reasonCodes.contains("SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT"))
    assert(
      !split.llmBandEligible || split.decision.features("er.score") <= policy.settings.llmBandMax
    )
    val noNumber = decide(TestData.mentionCandidate(wa, 1, wd, 1, strongJ06), ctx)
    assert(noNumber.decision.decision == MatchOutcome.Accepted, "no homonym number: no split")
  }

  // ---- deterministic bibliographic

  test("the same work in two sources, same author slot, gives ACCEPTED (deterministic)") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "Graph <i>Mining</i>.",
      Some(2020),
      Vector(Author("Bo Lee"), Author("Ana Synth"))
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W9",
      "Graph mining",
      Some(2020),
      Vector(Author("Bo Lee"), Author("Synth, Ana"))
    )
    val d = decide(
      TestData.mentionCandidate(wa, 2, wb, 2, TestData.nameOnlyJ06),
      TestData.context(Vector(wa, wb))
    )
    assert(d.decision.decision == MatchOutcome.Accepted)
    assert(d.path == MatchPath.DeterministicBibliographic)
    assert(d.decision.confidence == policy.deterministicConfidence)
  }

  test("the deterministic rule needs the same slot, the same year, and two sources") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "Graph Mining",
      Some(2020),
      Vector(Author("Ana Synth"), Author("Ana Synth"))
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W9",
      "Graph Mining",
      Some(2020),
      Vector(Author("Ana Synth"), Author("Bo Lee"))
    )
    val ctx = TestData.context(Vector(wa, wb))
    assert(
      decide(
        TestData.mentionCandidate(wa, 2, wb, 1, TestData.nameOnlyJ06),
        ctx
      ).path != MatchPath.DeterministicBibliographic
    )
    val wbYear = wb.copy(year = Some(2021))
    assert(
      decide(
        TestData.mentionCandidate(wa, 1, wbYear, 1, TestData.nameOnlyJ06),
        TestData.context(Vector(wa, wbYear))
      ).path !=
        MatchPath.DeterministicBibliographic
    )
    val wd = dblp("conf/d/D1", "Graph Mining", Author("Ana Synth"), Author("Bo Lee"))
    val we = dblp("conf/e/E1", "Graph Mining", Author("Ana Synth"), Author("Bo Lee"))
    assert(
      decide(
        TestData.mentionCandidate(wd, 1, we, 1, TestData.nameOnlyJ06),
        TestData.context(Vector(wd, we))
      ).path !=
        MatchPath.DeterministicBibliographic,
      "one source is not two sources"
    )
  }

  test("without context the deterministic rule uses the J06 title, year, and coauthor features") {
    val wa = dblp("conf/a/A1", "Graph Mining", Author("Ana Synth"))
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W9",
      "Graph Mining",
      Some(2020),
      Vector(Author("Ana Synth"))
    )
    val j06 = TestData.nameOnlyJ06 ++ Map(
      "sameSource" -> 0.0,
      "titleTokenJaccard" -> 1.0,
      "yearKnown" -> 1.0,
      "yearGap" -> 0.0,
      "coauthorJaccard" -> policy.deterministicMinCoauthorJaccard
    )
    assert(
      decide(
        TestData.mentionCandidate(wa, 1, wb, 1, j06)
      ).path == MatchPath.DeterministicBibliographic
    )
    val weak =
      j06 ++ Map("coauthorJaccard" -> math.nextDown(policy.deterministicMinCoauthorJaccard))
    assert(decide(TestData.mentionCandidate(wa, 1, wb, 1, weak)).path == MatchPath.Probabilistic)
  }

  // ---- given-name conflict (er-rules-v2; adversarial findings D1 and D2, synthetic records)

  private val twinsTitle = "Twins of the Collaboration Graph"
  private val twinsDblp = TestData.work(
    SourceType.Dblp,
    "conf/adv/Twins21",
    twinsTitle,
    Some(2021),
    Vector(Author("Wei Wang"), Author("Wen Wang"), Author("Li Chen"))
  )
  private val twinsOpenAlexReordered = TestData.work(
    SourceType.OpenAlex,
    "W7000000003",
    twinsTitle,
    Some(2021),
    Vector(Author("Wen Wang"), Author("Wei Wang"), Author("Li Chen"))
  )
  private val twinsOpenAlexSameOrder = TestData.work(
    SourceType.OpenAlex,
    "W7000000004",
    twinsTitle,
    Some(2021),
    Vector(Author("Wei Wang"), Author("Wen Wang"), Author("Li Chen"))
  )

  /** J06 features of Wei Wang vs Wen Wang on one paper, as the review finding reports them. */
  private val weiWenJ06 = TestData.nameOnlyJ06 ++ Map(
    "sameSource" -> 0.0,
    "nameExact" -> 0.0,
    "firstTokenEqual" -> 0.0,
    "nameTokenJaccard" -> (1.0 / 3.0),
    "nameJaroWinkler" -> 0.933,
    "coauthorOverlap" -> 2.0,
    "coauthorJaccard" -> 1.0,
    "titleTokenJaccard" -> 1.0,
    "yearKnown" -> 1.0,
    "yearGap" -> 0.0,
    "venueKnown" -> 1.0,
    "sameVenue" -> 1.0
  )

  test("given-name conflict: full first given names that differ conflict; initials never do") {
    import scholarchain.er.normalization.ErNormalization.parseName
    def conflict(a: String, b: String) =
      DecisionEngine.givenNamesConflict(parseName(a), parseName(b))
    assert(conflict("Wei Wang", "Wen Wang"))
    assert(conflict("Shuya Wang", "Sheng Wang"))
    assert(!conflict("Wei Wang", "Wei Wang"))
    assert(!conflict("W. Wang", "Wen Wang"), "an initial is compatible")
    assert(!conflict("Jon Smith", "Jonathan Smith"), "a prefix is compatible")
    assert(!conflict("Wang", "Wei Wang"), "no given name is not a conflict")
    assert(!conflict("Wei-Ming Wang", "Wei Wang"))
  }

  test("D1: a reordered author list never gives a deterministic accept across given names") {
    // DBLP slot 1 is Wei Wang; OpenAlex slot 1 is Wen Wang (same title, year, team size).
    val c = TestData.mentionCandidate(twinsDblp, 1, twinsOpenAlexReordered, 1, weiWenJ06)
    val d = decide(c, TestData.context(Vector(twinsDblp, twinsOpenAlexReordered)))
    assert(d.path != MatchPath.DeterministicBibliographic)
    assert(d.decision.decision != MatchOutcome.Accepted, d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNamesDiffer))
    assert(!d.llmBandEligible)
    // Control: the same person in the same slot of the same paper is still a deterministic accept.
    val same = TestData.mentionCandidate(
      twinsDblp,
      1,
      twinsOpenAlexSameOrder,
      1,
      weiWenJ06 ++ Map("firstTokenEqual" -> 1.0, "nameExact" -> 1.0, "nameJaroWinkler" -> 1.0)
    )
    val ds = decide(same, TestData.context(Vector(twinsDblp, twinsOpenAlexSameOrder)))
    assert(ds.path == MatchPath.DeterministicBibliographic)
    assert(ds.decision.decision == MatchOutcome.Accepted)
  }

  test("D1: without context the deterministic rule needs J06 firstTokenEqual, and never accepts") {
    // DBLP Wei Wang (slot 1) vs OpenAlex Wen Wang (slot 2), J06 features only.
    val c = TestData.mentionCandidate(twinsDblp, 1, twinsOpenAlexSameOrder, 2, weiWenJ06)
    val d = decide(c)
    assert(d.path != MatchPath.DeterministicBibliographic)
    assert(d.decision.decision != MatchOutcome.Accepted, d.decision.reasonCodes)
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNamesDiffer))
    // The score alone would accept: the guard holds it, it is not a low score.
    assert(d.decision.features("er.score") >= policy.settings.acceptThreshold)
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNameBlocksAccept))
    assert(d.decision.rulesFired.contains("given-name.conflict.blocks-accept"))
    // Control: with firstTokenEqual the same J06 evidence is a deterministic accept.
    val ok = decide(
      TestData.mentionCandidate(
        twinsDblp,
        1,
        twinsOpenAlexSameOrder,
        1,
        weiWenJ06 ++ Map("firstTokenEqual" -> 1.0)
      )
    )
    assert(ok.path == MatchPath.DeterministicBibliographic)
  }

  test("D2: different-slot coauthors with conflicting given names are not accepted by score") {
    // DBLP Wei Wang (slot 1) vs OpenAlex Wen Wang (slot 2), same paper, same order, with context.
    val c = TestData.mentionCandidate(twinsDblp, 1, twinsOpenAlexSameOrder, 2, weiWenJ06)
    val d = decide(c, TestData.context(Vector(twinsDblp, twinsOpenAlexSameOrder)))
    assert(d.path == MatchPath.Probabilistic)
    assert(d.decision.features("er.score") >= policy.settings.acceptThreshold, "score accepts")
    assert(d.decision.decision == MatchOutcome.Unresolved)
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNameBlocksAccept))
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNamesDiffer))
    assert(d.decision.rulesFired.contains("given-name.conflict.blocks-accept"))
    assert(!d.llmBandEligible)
    assert(!d.decision.reasonCodes.contains("LLM_BAND_ELIGIBLE"))
  }

  test(
    "a given-name conflict with a score below accept keeps its outcome and is not band-eligible"
  ) {
    val wa = dblp("conf/a/A1", "T1", Author("Wei Wang"))
    val wb = dblp("conf/b/B1", "T2", Author("Wen Wang"))
    val j06 = TestData.nameOnlyJ06 ++ Map(
      "nameExact" -> 0.0,
      "firstTokenEqual" -> 0.0,
      "nameJaroWinkler" -> 0.933,
      "coauthorOverlap" -> 1.0
    )
    val d = decide(TestData.mentionCandidate(wa, 1, wb, 1, j06), TestData.context(Vector(wa, wb)))
    assert(d.path == MatchPath.Probabilistic)
    assert(d.decision.features("er.score") < policy.settings.acceptThreshold)
    assert(!d.decision.reasonCodes.contains(DecisionEngine.GivenNameBlocksAccept))
    assert(d.decision.reasonCodes.contains(DecisionEngine.GivenNamesDiffer))
    assert(!d.llmBandEligible)
  }

  // ---- probabilistic path and thresholds

  test(
    "an identical name alone is UNRESOLVED on the probabilistic path; LLM band marking is consistent"
  ) {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val d = decide(TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06))
    assert(d.decision.decision == MatchOutcome.Unresolved)
    assert(d.path == MatchPath.Probabilistic)
    assert(d.decision.reasonCodes.contains("SCORE_BETWEEN_THRESHOLDS"))
    assert(d.llmBandEligible == d.decision.reasonCodes.contains("LLM_BAND_ELIGIBLE"))
    assert(d.decision.features("er.score") == d.decision.confidence)
    assert(d.decision.reasonCodes.contains("FEATURE_UNAVAILABLE_CITATIONNEIGHBORHOOD"))
  }

  test("strong evidence is ACCEPTED and different first initials are REJECTED") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val acc = decide(TestData.mentionCandidate(wa, 1, wb, 1, strongJ06))
    assert(acc.decision.decision == MatchOutcome.Accepted && acc.path == MatchPath.Probabilistic)
    assert(acc.decision.confidence >= policy.settings.acceptThreshold)
    val rej = decide(
      TestData.mentionCandidate(
        wa,
        1,
        wb,
        1,
        TestData.nameOnlyJ06 ++ Map("firstInitialEqual" -> 0.0, "nameJaroWinkler" -> 0.5)
      )
    )
    assert(rej.decision.decision == MatchOutcome.Rejected)
    assert(rej.decision.confidence <= policy.settings.rejectThreshold)
  }

  test("an environment threshold change moves the same candidate across the boundary") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
    val score = decide(c).decision.confidence
    val lowered = ErPolicy
      .load(
        TestData.env ++ Map(
          "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> score.toString,
          "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> score.toString,
          "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.4"
        )
      )
      .fold(e => fail(e.mkString), identity)
    val d = DecisionEngine.decide(c, EntityContext.empty, lowered, TestData.stamp).toOption.get
    assert(d.decision.decision == MatchOutcome.Accepted)
  }

  // ---- work candidates (exact-ID only)

  test("work candidates: DOI conflict, arXiv agreement, and no ID") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "T",
      Some(2020),
      Vector(Author("X Y")),
      doi = Some("10.1/a"),
      arxiv = Some("2101.00001")
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "T",
      Some(2020),
      Vector(Author("X Y")),
      doi = Some("10.1/b")
    )
    val wc = TestData.work(
      SourceType.OpenAlex,
      "W2",
      "T",
      Some(2020),
      Vector(Author("X Y")),
      arxiv = Some("arXiv:2101.00001v3")
    )
    val wd = TestData.work(SourceType.OpenAlex, "W3", "T", Some(2020), Vector(Author("X Y")))
    val ctx = TestData.context(Vector(wa, wb, wc, wd))
    val conflict =
      decide(TestData.workCandidate(wa, wb, Map("doiBothKnown" -> 1.0, "doiEqual" -> 0.0)), ctx)
    assert(conflict.decision.decision == MatchOutcome.Conflict)
    assert(conflict.decision.reasonCodes.contains("ID_CONFLICT_DOI"))
    val accept = decide(TestData.workCandidate(wa, wc, Map("doiBothKnown" -> 0.0)), ctx)
    assert(accept.decision.decision == MatchOutcome.Accepted)
    assert(accept.decision.reasonCodes.contains("EXACT_ID_MATCH_ARXIV"))
    val none = decide(TestData.workCandidate(wa, wd, Map("doiBothKnown" -> 0.0)), ctx)
    assert(none.decision.decision == MatchOutcome.Unresolved)
    assert(none.path == MatchPath.NotModeled)
    assert(none.decision.reasonCodes.contains("WORK_NOT_MODELED"))
  }

  test("a work pair sharing arXiv but with different DOIs is a CONFLICT, not a merge") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "T",
      Some(2020),
      Vector(Author("X Y")),
      doi = Some("10.1/a"),
      arxiv = Some("2101.00001")
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "T",
      Some(2020),
      Vector(Author("X Y")),
      doi = Some("10.1/b"),
      arxiv = Some("2101.00001")
    )
    val d = decide(
      TestData.workCandidate(wa, wb, Map("doiBothKnown" -> 1.0, "doiEqual" -> 0.0)),
      TestData.context(Vector(wa, wb))
    )
    assert(d.decision.decision == MatchOutcome.Conflict)
    assert(d.decision.reasonCodes.contains("ID_AGREES_ARXIV"))
  }

  // ---- the decision record

  test("every decision is a valid core MatchDecision with full audit fields") {
    val wa = dblp("conf/a/A1", "T1", Author("Ana Synth"))
    val wb = dblp("conf/b/B1", "T2", Author("Ana Synth"))
    val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
    val d = decide(c).decision
    assert(Wire.validate(d).isRight)
    assert(d.sourceId == c.entityA && d.targetId == c.entityB)
    assert(
      Right(d.decisionId) == MatchDecisionId.of(c.entityA, c.entityB, "er-v2", TestData.erRunId)
    )
    assert(d.policyVersion == "er-v2")
    assert(d.modelVersion.isEmpty && d.promptVersion.isEmpty, "no LLM in this policy")
    assert(d.runId == TestData.erRunId && d.decidedAt == TestData.stamp.decidedAt)
    assert(d.provenance.sourceRecordId == c.candidateKey)
    assert(d.provenance.policyVersion.contains(policy.provenanceVersion))
    assert(d.provenance.derivedFrom == Vector(c.entityA, c.entityB, c.workA, c.workB))
    assert(d.features.keySet.contains("j06.nameJaroWinkler"))
    assert(d.rulesFired.head == "features.j06")
    assert(d.reasonCodes.nonEmpty)
  }

  test("decisions are deterministic for deterministic input") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "Graph Mining",
      Some(2020),
      Vector(Author("Ana Synth"), Author("Bo Lee"))
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W9",
      "Graph Mining II",
      Some(2019),
      Vector(Author("A. Synth"))
    )
    val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
    val ctx1 = TestData.context(Vector(wa, wb))
    val ctx2 = TestData.context(Vector(wa, wb))
    val a = Wire.encode[MatchDecision](decide(c, ctx1).decision)
    val b = Wire.encode[MatchDecision](decide(c, ctx2).decision)
    assert(a == b)
  }
}
