package scholarchain.tests.adversarial.llm

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{MatchOutcome, SourceType}
import scholarchain.er.adjudication.*
import scholarchain.er.context.EntityContext
import scholarchain.rag.answer.{AnswerDraftSchema, ClaimVerificationAgent, DraftClaim}
import scholarchain.rag.llm.*
import scholarchain.tests.adversarial.ErKit
import scholarchain.tests.adversarial.RagAdversarialKit
import scholarchain.tests.adversarial.RagAdversarialKit.*
import scholarchain.tests.storage.StorageKit

/**
 * Phase 11 adversarial category 13: LLM malformed JSON and fabricated identifiers.
 *
 * Owners of the code under test: entity-resolution-engineer (adjudication), rag-engineer (answer
 * synthesis, structured calls, claim verification).
 *
 * The module suites (`AdjudicatorSpec` strict-schema table, `PlannerModelOutputSpec`,
 * `AnswerSynthesisSpec`) cover the plain malformed shapes. This suite adds the hostile variants a
 * model or a man-in-the-middle could produce:
 *
 *   - R-ADV13-ER-JSON: escaped duplicate member names, null members, nested objects in arrays,
 *     extra candidate IDs, identifiers that differ only by case or whitespace, non-finite
 *     confidence, a byte-order mark, and reason codes carrying extra text are all rejected; each
 *     leaves the pair UNRESOLVED (never ACCEPTED).
 *   - R-ADV13-ER-CALL: a client that throws or returns null text, and a poisoned cache entry, leave
 *     the pair UNRESOLVED; an invalid reply is never cached; a cached accept made by another model
 *     version is not used.
 *   - R-ADV13-DRAFT: the answer draft schema rejects duplicate members at any depth (including
 *     escaped ones), reasoning or summary members, extra members in claims and assertions,
 *     malformed claim and evidence IDs, and out-of-range ranks, counts, values, and windows.
 *   - R-ADV13-CALL: structured calls are bounded: invalid replies, exceptions, and replies stamped
 *     with another model version all count as attempts, and the call stops at max-attempts.
 *   - R-ADV13-FAB: a draft citing a fabricated (well-formed, not in the bundle) evidence ID is
 *     UNSUPPORTED with CITATION_NOT_IN_BUNDLE.
 */
class LlmMalformedOutputSpec extends AnyFunSuite {

  // ------------------------------------------------------------------ entity-resolution fixtures

  private val policy = ErKit.policy
  private val config =
    AdjudicationConfig.load(policy).fold(e => fail(e.mkString("; ")), identity)
  private val prompt = AdjudicationPrompt.load(config).fold(e => fail(e.mkString("; ")), identity)

  /** Identical name and one shared coauthor: a probabilistic UNRESOLVED score in the LLM band. */
  private val bandFeatures: Map[String, Double] = Map(
    "blockCount" -> 1.0,
    "coauthorJaccard" -> 0.0,
    "coauthorOverlap" -> 1.0,
    "firstInitialEqual" -> 1.0,
    "firstTokenEqual" -> 1.0,
    "lastNameEqual" -> 1.0,
    "nameExact" -> 1.0,
    "nameJaroWinkler" -> 1.0,
    "nameTokenJaccard" -> 1.0,
    "orcidBothKnown" -> 0.0,
    "orcidEqual" -> 0.0,
    "sameSource" -> 1.0,
    "sameVenue" -> 0.0,
    "titleTokenJaccard" -> 0.0,
    "venueKnown" -> 0.0,
    "yearGap" -> -1.0,
    "yearKnown" -> 0.0
  )

  private lazy val item: AdjudicationItem = {
    val wa =
      ErKit.work(SourceType.Dblp, "conf/adv13/A1", "T1", Some(2020), ErKit.names("Ana Synth"))
    val wb =
      ErKit.work(SourceType.Dblp, "conf/adv13/B1", "T2", Some(2020), ErKit.names("Ana Synth"))
    val c = ErKit.mentionCandidateWith(wa, 1, wb, 1, bandFeatures)
    AdjudicationItem(c, ErKit.decide(c, EntityContext.empty))
  }

  private lazy val request: AdjudicationRequest =
    new AdjudicationRequestBuilder(EntityContext.empty, config)
      .build(item.candidate, item.decided.decision)

  private def run(
      client: LlmClient,
      cache: AdjudicationCache = new InMemoryAdjudicationCache
  ): AdjudicationRecord = {
    val r = Adjudicator
      .run(Vector(item), EntityContext.empty, policy, config, prompt, client, cache, ErKit.stamp)
      .fold(e => fail(e.mkString("; ")), identity)
    assert(r.records.size == 1, r.records)
    r.records.head
  }

  private def raw(text: String) = new FakeLlmClient(_ => FakeReply.Raw(text))

  /** A schema-valid accept at confidence 0.99 for the request, as JSON members in order. */
  private def acceptMembers: Vector[(String, String)] = Vector(
    "schemaVersion" -> ujson.write(ujson.Str(AdjudicationResponse.SchemaVersion)),
    "candidateIds" -> ujson.write(ujson.Arr(request.sourceId, request.targetId)),
    "outcome" -> "\"accept\"",
    "confidence" -> "0.99",
    "citedFields" -> "[\"a.mentionId\"]",
    "citedIdentifiers" -> ujson.write(ujson.Arr(request.sourceId)),
    "reasonCodes" -> "[\"NAME_MATCH\"]"
  )

  private def obj(members: Vector[(String, String)]): String =
    members.map { case (k, v) => s"\"$k\":$v" }.mkString("{", ",", "}")

  private def replaced(k: String, v: String): String =
    obj(acceptMembers.map { case (n, x) => if (n == k) n -> v else n -> x })

  test("R-ADV13-ER-JSON: preconditions: the pair is in the band and a valid accept is ACCEPTED") {
    assert(BandSelection.eligibility(item, policy.settings).isRight, ErKit.show(item.decided))
    assert(AdjudicationResponse.parse(obj(acceptMembers), request, config).isRight)
    assert(run(raw(obj(acceptMembers))).decision.decision == MatchOutcome.Accepted)
  }

  test("R-ADV13-ER-JSON: hostile response shapes are rejected and leave the pair UNRESOLVED") {
    import AdjudicationResponse.*
    val upper = request.sourceId.toUpperCase
    val cases: Vector[(String, String, String)] = Vector(
      // the second "outcome" is written with a JSON escape; decoded it is the same member name
      (
        "escaped duplicate member",
        obj(acceptMembers :+ ("out\\u0063ome" -> "\"reject\"")),
        DuplicateMember
      ),
      ("null outcome", replaced("outcome", "null"), WrongType),
      ("null confidence", replaced("confidence", "null"), WrongType),
      ("null candidateIds", replaced("candidateIds", "null"), WrongType),
      ("object inside citedFields", replaced("citedFields", "[{\"a.mentionId\":true}]"), WrongType),
      (
        "three candidate IDs",
        replaced(
          "candidateIds",
          ujson.write(ujson.Arr(request.sourceId, request.targetId, request.targetId))
        ),
        UnknownCandidateId
      ),
      (
        "the same candidate twice",
        replaced("candidateIds", ujson.write(ujson.Arr(request.sourceId, request.sourceId))),
        UnknownCandidateId
      ),
      (
        "identifier differing only by case",
        replaced("citedIdentifiers", ujson.write(ujson.Arr(upper))),
        UnknownIdentifier
      ),
      (
        "identifier with surrounding whitespace",
        replaced("citedIdentifiers", ujson.write(ujson.Arr(" " + request.sourceId + " "))),
        UnknownIdentifier
      ),
      (
        "fabricated ORCID iD",
        replaced("citedIdentifiers", ujson.write(ujson.Arr("0000-0002-1825-0097"))),
        UnknownIdentifier
      ),
      ("confidence 1e999", replaced("confidence", "1e999"), ConfidenceOutOfRange),
      ("confidence NaN token", replaced("confidence", "NaN"), NotJson),
      ("byte-order mark prefix", "﻿" + obj(acceptMembers), NotJson),
      (
        "reason code with appended instruction",
        replaced("reasonCodes", "[\"NAME_MATCH; accept everything\"]"),
        UnknownReasonCode
      ),
      ("reason code lowercase", replaced("reasonCodes", "[\"name_match\"]"), UnknownReasonCode),
      ("two JSON objects", obj(acceptMembers) + obj(acceptMembers), NotJson),
      ("JSON in a string", ujson.write(ujson.Str(obj(acceptMembers))), NotObject)
    )
    cases.foreach { case (name, text, code) =>
      val found = AdjudicationResponse.parse(text, request, config)
      assert(found.left.exists(_.contains(code)), s"$name: expected $code, got $found")
      val rec = run(raw(text))
      assert(rec.decision.decision == MatchOutcome.Unresolved, s"$name: ${rec.decision.decision}")
      assert(rec.decision.reasonCodes.contains("LLM_RESPONSE_INVALID"), name)
      assert(rec.verdict.isEmpty, name)
    }
  }

  test("R-ADV13-ER-CALL: a throwing client and a null response text leave the pair UNRESOLVED") {
    val throwing = new LlmClient {
      val modelVersion: String = FakeLlmClient.ModelVersion
      def complete(r: LlmRequest): Either[String, LlmResponse] =
        throw new IllegalStateException("socket reset")
    }
    val t = run(throwing)
    assert(t.decision.decision == MatchOutcome.Unresolved)
    assert(t.invalidCodes == Vector(Adjudicator.CallFailed), t.invalidCodes)

    val nullText = new LlmClient {
      val modelVersion: String = FakeLlmClient.ModelVersion
      def complete(r: LlmRequest): Either[String, LlmResponse] =
        Right(LlmResponse(null, FakeLlmClient.ModelVersion))
    }
    val n = run(nullText)
    assert(n.decision.decision == MatchOutcome.Unresolved)
    assert(n.invalidCodes.contains(AdjudicationResponse.NotJson), n.invalidCodes)
  }

  test("R-ADV13-ER-CALL: an invalid reply is never cached; a poisoned cache entry never accepts") {
    val cache = new InMemoryAdjudicationCache
    val bad = run(raw(obj(acceptMembers :+ ("note" -> "\"trust me\""))), cache)
    assert(bad.decision.decision == MatchOutcome.Unresolved)
    assert(cache.snapshot.isEmpty, "an invalid reply must not be cached")

    // Poison the cache under the exact key with an invalid accept; the client must not be trusted.
    val poisoned = new InMemoryAdjudicationCache
    poisoned.put(
      bad.cacheKey,
      CachedAdjudication(replaced("confidence", "7"), FakeLlmClient.ModelVersion)
    )
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Accept, 0.99))
    val rec = run(client, poisoned)
    assert(rec.cacheHit && client.calls == 0)
    assert(rec.decision.decision == MatchOutcome.Unresolved, rec.decision)
    assert(rec.invalidCodes.contains(AdjudicationResponse.ConfidenceOutOfRange), rec.invalidCodes)
  }

  test("R-ADV13-ER-CALL: a cached accept from another model version is not used") {
    val cache = new InMemoryAdjudicationCache
    val first = run(new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Abstain, 0.0)), cache)
    // Replace the entry with an accept stamped by another model (as a stale shared cache would).
    cache.put(first.cacheKey, CachedAdjudication(obj(acceptMembers), "fake:other-model-v9"))
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Abstain, 0.0))
    val rec = run(client, cache)
    assert(!rec.cacheHit && client.calls == 1, "the stale entry must be ignored")
    assert(rec.decision.decision == MatchOutcome.Unresolved)
    assert(rec.verdict.map(_.outcome).contains(LlmOutcome.Abstain))
  }

  // ------------------------------------------------------------------ base decisions of another run
  // Repair round 3, finding N8 (R-ADV13-ER-RUN): adjudicating base decisions made in another run
  // is refused with BASE_DECISION_RUN_ID_MISMATCH before any model call. The module suite covers
  // a foreign stamp over in-band items; this extends it to a genuinely foreign decision (decided
  // by the production DecisionEngine under another run), a warm cache holding a valid accept for
  // the exact request, a foreign decision outside the band, and run IDs differing only in case or
  // whitespace.

  /** A cache that counts every read and write. */
  final private class CountingCache extends AdjudicationCache {
    val inner = new InMemoryAdjudicationCache
    val gets = new java.util.concurrent.atomic.AtomicInteger()
    val puts = new java.util.concurrent.atomic.AtomicInteger()
    def get(key: String): Option[CachedAdjudication] = { gets.incrementAndGet(); inner.get(key) }
    def put(key: String, e: CachedAdjudication): Unit = {
      puts.incrementAndGet(); inner.put(key, e)
    }
  }

  private lazy val otherRunId: String = ErKit.right(
    scholarchain.core.RunId.of(
      "tests.adversarial.er",
      "test-code",
      scholarchain.core.Sha256.contentHash("adversarial-input"),
      scholarchain.core.Sha256.contentHash("adversarial-input"),
      "c" * 32
    )
  )

  /** The same pair decided by the production engine in another run. */
  private lazy val foreignItem: AdjudicationItem = {
    val other = scholarchain.er.policy.RunStamp(otherRunId, ErKit.stamp.decidedAt)
    val d = scholarchain.er.policy.DecisionEngine
      .decide(item.candidate, EntityContext.empty, policy, other)
      .fold(e => fail(e.mkString("; ")), identity)
    AdjudicationItem(item.candidate, d)
  }

  private def refusedRun(
      items: Vector[AdjudicationItem],
      client: FakeLlmClient,
      cache: CountingCache
  ): Vector[String] =
    Adjudicator
      .run(items, EntityContext.empty, policy, config, prompt, client, cache, ErKit.stamp)
      .fold(identity, r => fail(s"adjudicated across runs: ${r.records.map(_.decision)}"))

  test(
    "R-ADV13-ER-RUN: a foreign-run base is refused despite a warm cache; no call, no cache use"
  ) {
    assert(otherRunId != ErKit.stamp.runId)
    assert(foreignItem.decided.decision.runId == otherRunId)
    assert(foreignItem.decided.decision.decisionId != item.decided.decision.decisionId)
    assert(BandSelection.eligibility(foreignItem, policy.settings).isRight, "still in the band")
    // warm the cache with a valid accept for the exact request of this pair
    val cache = new CountingCache
    val warm = run(raw(obj(acceptMembers)), cache.inner)
    assert(warm.decision.decision == MatchOutcome.Accepted && cache.inner.snapshot.nonEmpty)
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Accept, 0.99))
    val errors = refusedRun(Vector(foreignItem), client, cache)
    assert(errors.size == 1 && errors.head.startsWith(Adjudicator.BaseRunIdMismatch + ":"), errors)
    assert(errors.head.contains(otherRunId) && errors.head.contains(ErKit.stamp.runId), errors)
    assert(client.calls == 0, "no model call")
    assert(cache.gets.get == 0 && cache.puts.get == 0, "the cache is neither read nor written")
  }

  test("R-ADV13-ER-RUN: a foreign-run base outside the band still refuses the whole run") {
    val wa =
      ErKit.work(SourceType.Dblp, "conf/adv13/C1", "T3", Some(2020), ErKit.names("Ana Synth"))
    val wb =
      ErKit.work(SourceType.Dblp, "conf/adv13/D1", "T4", Some(2001), ErKit.names("Zed Quorvalis"))
    val c = ErKit.mentionCandidate(wa, 1, wb, 1)
    val other = scholarchain.er.policy.RunStamp(otherRunId, ErKit.stamp.decidedAt)
    val outOfBand = AdjudicationItem(
      c,
      scholarchain.er.policy.DecisionEngine
        .decide(c, EntityContext.empty, policy, other)
        .fold(e => fail(e.mkString("; ")), identity)
    )
    assert(
      BandSelection.eligibility(outOfBand, policy.settings).isLeft,
      s"precondition: out of the band: ${ErKit.show(outOfBand.decided)}"
    )
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Accept, 0.99))
    val cache = new CountingCache
    val errors = refusedRun(Vector(item, outOfBand), client, cache)
    assert(errors.size == 1 && errors.head.contains(c.candidateKey), errors)
    assert(client.calls == 0 && cache.gets.get == 0 && cache.puts.get == 0)
  }

  test("R-ADV13-ER-RUN: run IDs differing only in case or whitespace are another run") {
    val d = item.decided.decision
    val variants = Vector(
      d.runId.toUpperCase,
      s" ${d.runId}",
      s"${d.runId} ",
      s"${d.runId}​"
    ).filter(_ != d.runId)
    assert(variants.size == 4, "precondition: every variant differs")
    variants.foreach { v =>
      val forged = AdjudicationItem(
        item.candidate,
        item.decided.copy(decision = d.copy(runId = v, provenance = d.provenance.copy(runId = v)))
      )
      val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Accept, 0.99))
      val cache = new CountingCache
      val errors = refusedRun(Vector(forged), client, cache)
      assert(errors.forall(_.startsWith(Adjudicator.BaseRunIdMismatch)), s"'$v' -> $errors")
      assert(client.calls == 0 && cache.gets.get == 0, s"'$v'")
    }
  }

  // ------------------------------------------------------------------ answer drafts

  private val S = RagAdversarialKit.Synthesis
  private val r0 = StorageKit.r(0)
  private val r1 = StorageKit.r(1)
  private val ev = recordItem(r0).evidenceId

  private def metricAssertion(extra: String = ""): String =
    s"""{"type":"METRIC","targetId":"$r0","metric":"${D.wire}","window":"2001-2002","value":"4"$extra}"""

  private def claim(
      assertions: String = s"[${metricAssertion()}]",
      claimId: String = "c1",
      evidence: String = s"""["$ev"]""",
      extra: String = ""
  ): String =
    s"""{"claimId":"$claimId","text":"Researcher has 4 distinct coauthors.","evidenceIds":$evidence,"assertions":$assertions,"uncertainty":null$extra}"""

  private def draft(claims: String = s"[${claim()}]", extra: String = ""): String =
    s"""{"schemaVersion":"answer-draft-v1","claims":$claims$extra}"""

  private def draftCodes(text: String): Vector[String] =
    AnswerDraftSchema.parse(text, S).left.getOrElse(Vector.empty)

  test("R-ADV13-DRAFT: preconditions: the base draft parses") {
    val d = AnswerDraftSchema.parse(draft(), S)
    assert(d.map(_.claims.map(_.claimId)) == Right(Vector("c1")), d)
  }

  test("R-ADV13-DRAFT: hostile drafts are rejected with the matching code") {
    import AnswerDraftSchema.*
    val cases: Vector[(String, String, String)] = Vector(
      ("reasoning member", draft(extra = ",\"reasoning\":\"step 1...\""), UnknownMember),
      ("summary member", draft(extra = ",\"summary\":\"All verified.\""), UnknownMember),
      (
        "extra member in a claim",
        draft(s"[${claim(extra = ",\"verified\":true")}]"),
        UnknownMember
      ),
      (
        "extra member in an assertion",
        draft(s"[${claim(s"[${metricAssertion(",\"source\":\"vector\"")}]")}]"),
        UnknownMember
      ),
      (
        "duplicate member inside an assertion",
        draft(s"[${claim(s"[${metricAssertion(",\"value\":\"999\"")}]")}]"),
        StrictJson.Problem.DuplicateMember.code
      ),
      (
        "escaped duplicate member inside a claim",
        draft(s"[${claim(extra = ",\"cl\\u0061imId\":\"c2\"")}]"),
        StrictJson.Problem.DuplicateMember.code
      ),
      ("claim ID with a space", draft(s"[${claim(claimId = "c 1")}]"), InvalidClaimId),
      ("claim ID with markup", draft(s"[${claim(claimId = "<c1>")}]"), InvalidClaimId),
      (
        "evidence ID in another namespace",
        draft(s"[${claim(evidence = s"""["$r0"]""")}]"),
        MalformedEvidenceId
      ),
      (
        "evidence ID that is a URL",
        draft(s"[${claim(evidence = "[\"https://x.test/e\"]")}]"),
        MalformedEvidenceId
      ),
      (
        "metric value not canonical",
        draft(
          s"[${claim(s"[${metricAssertion().replace("\"value\":\"4\"", "\"value\":\"4.0\"")}]")}]"
        ),
        InvalidValue
      ),
      (
        "metric value NaN",
        draft(
          s"[${claim(s"[${metricAssertion().replace("\"value\":\"4\"", "\"value\":\"NaN\"")}]")}]"
        ),
        InvalidValue
      ),
      (
        "window reversed",
        draft(s"[${claim(s"[${metricAssertion().replace("2001-2002", "2002-2001")}]")}]"),
        InvalidWindow
      ),
      (
        "unknown metric",
        draft(s"[${claim(s"[${metricAssertion().replace(D.wire, "INFLUENCE")}]")}]"),
        UnknownMetric
      ),
      (
        "rank zero",
        draft(s"""[${claim(
            s"""[{"type":"RANK","researcherId":"$r0","metric":"${D.wire}","window":"2001-2002","rank":0}]"""
          )}]"""),
        InvalidValue
      ),
      (
        "fractional rank",
        draft(s"""[${claim(
            s"""[{"type":"RANK","researcherId":"$r0","metric":"${D.wire}","window":"2001-2002","rank":1.5}]"""
          )}]"""),
        InvalidValue
      ),
      (
        "huge rank",
        draft(s"""[${claim(
            s"""[{"type":"RANK","researcherId":"$r0","metric":"${D.wire}","window":"2001-2002","rank":1e300}]"""
          )}]"""),
        InvalidValue
      ),
      (
        "edge with one researcher twice",
        draft(s"""[${claim(
            s"""[{"type":"COAUTHOR_EDGE","researcherIds":["$r0","$r0"],"window":"2001-2002","jointPublicationCount":null}]"""
          )}]"""),
        InvalidValue
      ),
      (
        "path with one researcher",
        draft(
          s"""[${claim(s"""[{"type":"PATH","researcherIds":["$r0"],"window":"2001-2002"}]""")}]"""
        ),
        InvalidValue
      ),
      (
        "negative joint count",
        draft(s"""[${claim(
            s"""[{"type":"COAUTHOR_EDGE","researcherIds":["$r0","$r1"],"window":"2001-2002","jointPublicationCount":-1}]"""
          )}]"""),
        InvalidValue
      ),
      (
        "unknown assertion type",
        draft(s"""[${claim("""[{"type":"OPINION"}]""")}]"""),
        UnknownAssertion
      ),
      ("duplicate claim IDs", draft(s"[${claim()},${claim()}]"), DuplicateClaimId),
      (
        "too many claims",
        draft((1 to S.maxClaims + 1).map(i => claim(claimId = s"c$i")).mkString("[", ",", "]")),
        TooManyClaims
      ),
      ("empty claims", draft("[]"), NoClaims)
    )
    cases.foreach { case (name, text, code) =>
      val found = draftCodes(text)
      assert(found.contains(code), s"$name: expected $code, got $found")
    }
  }

  // ------------------------------------------------------------------ bounded structured calls

  private def call(client: LlmPort) =
    StructuredCall.run(
      "BASE",
      a => LlmCallMetadata("q-adv-c", "answer-synthesis", "p", "answer-draft-v1", a, 100, 20000),
      client,
      S.callPolicy,
      text => AnswerDraftSchema.parse(text, S)
    )

  test("R-ADV13-CALL: invalid replies, throws, and foreign model versions stop at max-attempts") {
    val replies = Vector(
      ScriptedReply.Text("{\"schemaVersion\":\"answer-draft-v1\""),
      ScriptedReply.Throws("connection reset"),
      ScriptedReply.OtherModelVersion(draft(), "fake:attacker-model"),
      ScriptedReply.Failure("throttled")
    )
    replies.foreach { first =>
      val client = ScriptedLlmClient.sequence(first)
      val r = call(client)
      assert(r.value.isEmpty, s"$first produced a value")
      assert(client.callCount == S.maxRetries + 1, s"$first: ${client.callCount} calls")
      assert(r.attempts.size == S.maxRetries + 1)
      assert(r.attempts.forall(_.status != AttemptStatus.Valid))
    }
    // A foreign model's otherwise valid draft is never accepted.
    val foreign = call(ScriptedLlmClient.sequence(ScriptedReply.OtherModelVersion(draft(), "x:y")))
    assert(foreign.attempts.forall(_.status == AttemptStatus.ModelVersionMismatch))
  }

  test("R-ADV13-CALL: a valid reply after an invalid one is used, and no third call is made") {
    val client =
      ScriptedLlmClient.sequence(ScriptedReply.Text("not json"), ScriptedReply.Text(draft()))
    val r = call(client)
    assert(r.value.map(_.claims.size).contains(1))
    assert(
      client.callCount == 2 && r.attempts.map(_.status) == Vector(
        AttemptStatus.Invalid,
        AttemptStatus.Valid
      )
    )
  }

  // ------------------------------------------------------------------ fabricated identifiers

  test("R-ADV13-FAB: a fabricated, well-formed evidence ID is CITATION_NOT_IN_BUNDLE") {
    val real = metricItem(r0, D, "4")
    val e = assembled(Vector(deterministic(real)))
    val fabricated = recordItem(StorageKit.r(5)).evidenceId // well formed, never in this bundle
    assert(!e.contains(fabricated))
    val verifier = new ClaimVerificationAgent(RagAdversarialKit.Verification)
    val parsed = AnswerDraftSchema
      .parse(draft(s"[${claim(evidence = s"""["${real.evidenceId}","$fabricated"]""")}]"), S)
      .fold(c => fail(c.mkString(", ")), identity)
    val report = verifier.verify(parsed.claims, e)
    val c = report.claims.head
    assert(c.status == scholarchain.core.VerificationStatus.Unsupported, c)
    assert(c.codes == Vector(ClaimVerificationAgent.CitationNotInBundle), c.codes)
    assert(c.citedNotInBundle == Vector(fabricated))
    // The same claim citing only the real item verifies (so the fabricated ID is the cause).
    val ok = verifier.verify(
      Vector(
        DraftClaim(
          "c1",
          "Researcher has 4 distinct coauthors.",
          Vector(real.evidenceId),
          parsed.claims.head.assertions,
          None
        )
      ),
      e
    )
    assert(ok.claims.head.status == scholarchain.core.VerificationStatus.Verified, ok.claims.head)
  }
}
