package scholarchain.rag.audit

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.pipeline.{PipelineFixtures, PipelineResult}
import scholarchain.storage.ports.*

/**
 * The audit stage builds one core QueryAudit (`query-audit-v1`) for every query outcome, validates
 * it, and persists it durably through the storage QueryAuditPort (storage's in-memory port, no AWS)
 * in addition to the QuerySession and EvidenceBundle items. Every audit write outcome is explicit;
 * a failed audit is reported with the answer, never dropped.
 */
class AuditStageSpec extends AnyFunSuite {
  import PipelineFixtures.ref

  private val q = "How many distinct coauthors does \"Hub Researcher\" have in 2020-2026?"

  /** A port wrapper that records calls and can fail or throw on chosen calls. */
  final private class ScriptedPort(
      underlying: QueryAuditPort,
      failCalls: Set[Int] = Set.empty,
      throwCalls: Set[Int] = Set.empty
  ) extends QueryAuditPort {
    val calls: mutable.Buffer[QueryAudit] = mutable.Buffer.empty
    def record(audit: QueryAudit): Either[StorageError, AuditWriteOutcome] = {
      calls += audit
      val n = calls.size
      if (throwCalls.contains(n)) throw new IllegalStateException(s"store exploded on call $n")
      else if (failCalls.contains(n))
        Left(StorageError.RetriesExhausted("PutItem", 3, StorageError.Transient("PutItem", "503")))
      else underlying.record(audit)
    }
    def get(sessionId: String, queryId: String) = underlying.get(sessionId, queryId)
  }

  private def stored(w: PipelineFixtures.World, r: PipelineResult): QueryAudit =
    w.audits
      .get(r.audit.sessionId, r.audit.queryId)
      .fold(e => fail(e.describe), identity)
      .getOrElse(fail(s"no audit stored for ${r.audit.queryId}"))
      .audit

  /** The audit fields the Phase 9 spec (item 10) lists, read from a stored record. */
  private val specFields: Vector[(String, QueryAudit => Vector[Any])] = Vector(
    "queryPlan" -> (a => a.plan.toVector),
    "resolvedResearcherIds" -> (_.resolvedResearcherIds),
    "evidenceIds" -> (_.evidenceIds),
    "metricVersions" -> (_.metricVersions),
    "graphRunIds" -> (_.graphRunIds),
    "promptVersions" -> (_.promptVersions),
    "modelVersions" -> (_.modelVersions),
    "tokens" -> (_.tokens),
    "latencyMillis" -> (a => Vector(a.latencyMillis).filter(_ > 0)),
    "verificationResult" -> (a => a.overallStatus.toVector ++ a.claims),
    "answerSha256" -> (_.answerSha256.toVector)
  )

  test("an answered query: item writes as before, and the durable audit is recorded and valid") {
    val w = PipelineFixtures.world()
    val r = w.pipeline.answer("session-1", "q-a-1", q)
    val p = r.persistence
    assert(
      p.steps.map(s => s.step -> s.outcome) == Vector(
        "query-session.create" -> "Created",
        "evidence-bundle.put" -> "Created",
        "evidence-bundle.attach-answer" -> "Updated",
        "query-session.record-answer" -> "Updated"
      ),
      p.steps
    )
    assert(p.audit.isInstanceOf[AuditWrite.Recorded], p.audit)
    assert(p.auditAttempts == 1 && p.complete && r.auditFailure.isEmpty)
    val a = stored(w, r)
    assert(a == r.audit)
    assert(Wire.validate(a).isRight && QueryAudit.checkBounds(a, PipelineFixtures.Bounds).isEmpty)
    val session = w.sessions.get("session-1", "q-a-1").toOption.flatten.get
    val bundle = w.bundles.get("q-a-1", r.assembled.get.bundle.bundleId).toOption.flatten.get
    assert(session.answerSha256 == a.answerSha256 && bundle.answer == r.response)
    assert(a.answerSha256.contains(Sha256.contentHash(Wire.encode(r.response.get))))
    assert(a.evidenceBundleId.contains(bundle.bundle.bundleId))
  }

  test("every audit field the spec lists is persisted, with the values the stages produced") {
    val w = PipelineFixtures.world()
    val r = w.pipeline.answer("session-1", "q-a-2", q)
    val a = stored(w, r)
    specFields.foreach { case (name, read) => assert(read(a).nonEmpty, s"$name not persisted") }
    assert(AuditStage.PersistedFields.map(_._1) == specFields.map(_._1))
    assert(a.plan.contains(r.plan.get.plan))
    assert(a.resolvedResearcherIds == Vector(ref("hub")))
    assert(a.resolutions.map(_.status) == Vector(NameResolutionStatus.Resolved))
    assert(a.evidenceIds == r.assembled.get.bundle.items.map(_.evidenceId))
    assert(a.citedEvidenceIds.nonEmpty && a.citedEvidenceIds.forall(a.evidenceIds.contains))
    assert(a.metricVersions.contains("spark-collaboration-stats-v1"))
    assert(a.graphRunIds == Vector(scholarchain.rag.graph.GraphFixtures.Run))
    assert(a.promptVersions == Vector("query-planner-prompt-v1", "answer-synthesis-prompt-v1"))
    assert(a.modelVersions.size == 2 && a.promptTemplateHashes.size == 2)
    assert(a.promptTemplateHashes.forall(Sha256.isContentHash))
    val synth = a.tokens.find(_.stage == "answer-synthesis").get
    assert(synth.attempts == 1 && synth.estimatedPromptTokens > 0)
    assert(synth.reportedInputTokens.contains(1000L) && synth.reportedOutputTokens.contains(200L))
    // the fake planner reports no usage: absent, not zero
    assert(a.tokens.find(_.stage == "query-planner").get.reportedInputTokens.isEmpty)
    assert(a.latencyMillis > 0 && a.stageLatencyMillis.map(_.stage).contains("claim-verification"))
    assert(a.stageLatencyMillis.forall(_.millis <= a.latencyMillis))
    assert(a.overallStatus.contains(VerificationStatus.Verified))
    assert(a.claims.map(_.claimId) == r.verification.get.claims.map(_.claimId))
    assert(a.claims.forall(c => Sha256.isContentHash(c.textSha256)))
    assert(a.stageVersions.contains("claim-verification-v2"))
    assert(a.stageVersions.contains(AuditStage.Version))
    assert(!a.abstained && a.abstentionReasons.isEmpty)
    // provenance: SCHOLARCHAIN, the query, and the configured serving run and snapshot
    assert(a.provenance.sourceDataset == SourceType.ScholarChain)
    assert(a.provenance.sourceRecordId == "q-a-2")
    assert(a.provenance.runId == AgentTestSupport.AuditRunId)
    assert(a.provenance.snapshot == "serving-test-2026-11")
    assert(a.provenance.derivedFrom == a.evidenceBundleId.toVector)
  }

  test("the audit holds no answer text, claim text, or model output (hashes only)") {
    val w = PipelineFixtures.world()
    val r = w.pipeline.answer("session-1", "q-a-3", q)
    val json = Wire.encode(stored(w, r))
    r.response.get.claims.foreach(c => assert(!json.contains(c.text), c.text))
    assert(!json.contains(r.response.get.summary))
  }

  test("a planner refusal is audited: refusal codes, no plan, no bundle, abstained") {
    val w = PipelineFixtures.world()
    val r = w.pipeline.answer("session-1", "q-a-5", "Rank the top researchers in 2020-2026.")
    assert(r.response.isEmpty && r.persistence.steps.isEmpty)
    assert(r.persistence.audit.isInstanceOf[AuditWrite.Recorded], r.persistence.audit)
    val a = stored(w, r)
    assert(
      a.plan.isEmpty && a.plannerRefusal.nonEmpty && a.plannerRefusal == r.audit.plannerRefusal
    )
    assert(a.evidenceBundleId.isEmpty && a.resolutions.isEmpty && a.answerSha256.isEmpty)
    assert(a.abstained && a.abstentionReasons.contains("PLAN_REFUSED"))
    assert(a.provenance.runId == AgentTestSupport.AuditRunId && a.provenance.derivedFrom.isEmpty)
  }

  test("ambiguous and unknown names are audited with every candidate and none resolved") {
    val w = PipelineFixtures.world()
    val amb =
      w.pipeline.answer("session-1", "q-a-6", "How many distinct coauthors does \"Jie Liu\" have?")
    val a = stored(w, amb)
    assert(a.resolutions.map(_.status) == Vector(NameResolutionStatus.Ambiguous))
    assert(a.resolutions.head.candidateIds.toSet == PipelineFixtures.Ambiguous.map(ref).toSet)
    assert(a.resolvedResearcherIds.isEmpty && a.abstained && a.resolutions.head.reasons.nonEmpty)
    val unknown =
      w.pipeline.answer(
        "session-1",
        "q-a-7",
        "How many distinct coauthors does \"Nobody Known\" have?"
      )
    val u = stored(w, unknown)
    assert(u.resolutions.map(_.status) == Vector(NameResolutionStatus.Abstained))
    assert(u.resolvedResearcherIds.isEmpty && u.abstained && u.abstentionReasons.nonEmpty)
  }

  test("an evidence-insufficient query (window not loaded) is audited") {
    val w = PipelineFixtures.world()
    val r = w.pipeline.answer(
      "session-1",
      "q-a-8",
      "How many distinct coauthors did \"Hub Researcher\" have in 2010-2019?"
    )
    val a = stored(w, r)
    assert(r.answer.abstained && a.abstained && a.abstentionReasons == r.answer.abstentionReasons)
    assert(a.plan.isDefined && a.resolvedResearcherIds == Vector(ref("hub")))
    assert(r.auditFailure.isEmpty)
  }

  test("a replayed query is Unchanged everywhere, never an overwrite") {
    val w = PipelineFixtures.world()
    val first = w.pipeline.answer("session-1", "q-a-9", q)
    val again = w.pipeline.answer("session-1", "q-a-9", q)
    assert(again.audit == first.audit)
    assert(again.persistence.steps.forall(_.outcome == "Unchanged"), again.persistence.steps)
    assert(again.persistence.audit.isInstanceOf[AuditWrite.Unchanged], again.persistence.audit)
    assert(again.persistence.complete && again.auditFailure.isEmpty)
  }

  test("a different audit under the same key is a Conflict: reported, and the stored one kept") {
    val w = PipelineFixtures.world()
    val first = w.pipeline.answer("session-1", "q-a-10", q)
    val other = w.pipeline.answer(
      "session-1",
      "q-a-10",
      "How many distinct coauthors does \"Ada One\" have in 2020-2026?"
    )
    assert(other.persistence.audit.isInstanceOf[AuditWrite.Conflict], other.persistence.audit)
    assert(other.auditFailure.exists(_.startsWith("AUDIT_CONFLICT")) && !other.persistence.complete)
    assert(stored(w, first) == first.audit)
  }

  test("an audit above the store's item bound is Refused (TOO_LARGE) and reported") {
    val audits =
      PipelineFixtures.memoryAudits(PipelineFixtures.AuditLimits.copy(maxItemBytes = 3000))
    val w = PipelineFixtures.world(audits = audits)
    val r = w.pipeline.answer("session-1", "q-a-11", q)
    assert(r.persistence.audit == AuditWrite.Refused("TOO_LARGE", r.persistence.audit.detail))
    assert(r.auditFailure.exists(_.startsWith("AUDIT_REFUSED:TOO_LARGE")))
    assert(audits.get("session-1", "q-a-11") == Right(None))
  }

  test("an audit above the runtime bounds is Invalid and is never sent to the store") {
    val port = new ScriptedPort(PipelineFixtures.memoryAudits())
    val w = PipelineFixtures.world(
      audits = port,
      auditBounds = PipelineFixtures.Bounds.copy(maxEvidenceItems = 2)
    )
    val r = w.pipeline.answer("session-1", "q-a-12", q)
    assert(r.persistence.audit.isInstanceOf[AuditWrite.Invalid], r.persistence.audit)
    assert(r.persistence.auditAttempts == 0 && port.calls.isEmpty)
    assert(r.auditFailure.exists(_.startsWith("AUDIT_INVALID")))
  }

  test("store errors are retried within max-store-attempts, then reported as StoreFailed") {
    val flaky = new ScriptedPort(PipelineFixtures.memoryAudits(), failCalls = Set(1))
    val r1 = PipelineFixtures.world(audits = flaky).pipeline.answer("session-1", "q-a-13", q)
    assert(
      r1.persistence.audit.isInstanceOf[AuditWrite.Recorded] && r1.persistence.auditAttempts == 2
    )
    assert(flaky.calls.distinct.size == 1) // the same audit both times

    val down = new ScriptedPort(PipelineFixtures.memoryAudits(), failCalls = Set(1, 2, 3))
    val r2 = PipelineFixtures.world(audits = down).pipeline.answer("session-1", "q-a-14", q)
    assert(r2.persistence.audit.isInstanceOf[AuditWrite.StoreFailed], r2.persistence.audit)
    assert(r2.persistence.auditAttempts == 2 && down.calls.size == 2) // max-store-attempts = 2
    assert(r2.auditFailure.exists(_.contains("RetriesExhausted")))
    assert(r2.response.isDefined) // the answer is returned, with the audit failure beside it

    val throwing = new ScriptedPort(PipelineFixtures.memoryAudits(), throwCalls = Set(1, 2))
    val r3 = PipelineFixtures.world(audits = throwing).pipeline.answer("session-1", "q-a-15", q)
    assert(r3.auditFailure.exists(_.contains("store exploded")), r3.persistence.audit)
  }
}
