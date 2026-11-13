package scholarchain.services.api

import java.util.concurrent.atomic.AtomicInteger

import scholarchain.core.*
import scholarchain.core.config.RuntimeBounds
import scholarchain.services.api.jobs.StoredBundles
import scholarchain.storage.ports.*

/**
 * Valid core QueryAudits (`query-audit-v1`) of the fake workflow's outcomes, shaped like the rag
 * audit stage's: versions, hashes, counts, and codes only, never answer text, claim text, prompts,
 * model output, or reasoning.
 */
object AuditFixtures {
  val Bounds: RuntimeBounds = RuntimeBounds(4, 50, 20, 100, 3, 200000)
  val Snapshot = "serving-test-2026-11"
  val ClaimText = "Hub Researcher has stored DISTINCT_COAUTHOR_COUNT 4 in 2020-2026."

  val PromptVersions: Vector[String] =
    Vector("query-planner-prompt-v1", "answer-synthesis-prompt-v1")
  val PromptHashes: Vector[String] =
    PromptVersions.map(v => Sha256.contentHash(s"template of $v"))
  val ModelVersions: Vector[String] = Vector("fake:planner-v1", "fake:answer-v1")
  val StageVersions: Vector[String] = Vector(
    "query-planner-v1",
    "evidence-builder-v2",
    "answer-synthesis-v1",
    "claim-verification-v1",
    "query-audit-stage-v2"
  )
  val Tokens: Vector[StageTokenUsage] = Vector(
    StageTokenUsage("query-planner", 1, 900L, Some(850L), Some(120L)),
    StageTokenUsage("answer-synthesis", 1, 2400L, Some(2300L), Some(400L))
  )

  def plan(queryId: String, question: String): QueryPlan =
    QueryPlan(
      SchemaVersions.QueryPlan.current,
      queryId,
      question,
      Vector(QueryIntent.DirectCoauthors),
      Vector(QueryOperation.CollaborationMetrics),
      Vector.empty,
      Some(TimeWindow(2020, 2026)),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      None,
      QueryLimits(10, 5, 3, 40),
      "query-planner-v1"
    )

  private def provenance(queryId: String, bundle: Option[String]) =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      queryId,
      Snapshot,
      EvidenceFixtures.RunIdValue,
      "rag.query-audit-stage",
      Some("query-audit-stage-v2"),
      bundle.toVector
    )

  def answered(
      sessionId: String,
      question: String,
      b: EvidenceBundle,
      a: AnswerResponse
  ): QueryAudit =
    QueryAudit(
      schemaVersion = SchemaVersions.QueryAudit.current,
      sessionId = sessionId,
      queryId = b.queryId,
      plan = Some(plan(b.queryId, question)),
      plannerRefusal = Vector.empty,
      resolutions = Vector.empty,
      resolvedResearcherIds = Vector.empty,
      evidenceBundleId = Some(b.bundleId),
      evidenceIds = b.items.map(_.evidenceId),
      citedEvidenceIds = a.claims.flatMap(_.evidenceIds).distinct,
      metricVersions = Vector("metric-v1"),
      graphRunIds = Vector(EvidenceFixtures.RunIdValue),
      semanticRunIds = Vector.empty,
      promptVersions = PromptVersions,
      promptTemplateHashes = PromptHashes,
      modelVersions = ModelVersions,
      stageVersions = StageVersions,
      tokens = Tokens,
      latencyMillis = 42L,
      stageLatencyMillis = FakeWorkflow.Stages.map(StageLatency(_, 5L)),
      overallStatus = Some(VerificationStatus.Verified),
      claims = Vector(
        ClaimVerificationAudit(
          "c1",
          VerificationStatus.Verified,
          Vector("METRIC_MATCH"),
          Sha256.contentHash(ClaimText)
        )
      ),
      abstained = false,
      abstentionReasons = Vector.empty,
      answerSha256 = Some(Sha256.contentHash(Wire.encode(a))),
      provenance = provenance(b.queryId, Some(b.bundleId))
    )

  def abstained(sessionId: String, queryId: String, question: String): QueryAudit =
    QueryAudit(
      schemaVersion = SchemaVersions.QueryAudit.current,
      sessionId = sessionId,
      queryId = queryId,
      plan = Some(plan(queryId, question)),
      plannerRefusal = Vector.empty,
      resolutions = Vector.empty,
      resolvedResearcherIds = Vector.empty,
      evidenceBundleId = None,
      evidenceIds = Vector.empty,
      citedEvidenceIds = Vector.empty,
      metricVersions = Vector.empty,
      graphRunIds = Vector.empty,
      semanticRunIds = Vector.empty,
      promptVersions = PromptVersions.take(1),
      promptTemplateHashes = PromptHashes.take(1),
      modelVersions = ModelVersions.take(1),
      stageVersions = StageVersions.take(1),
      tokens = Tokens.take(1),
      latencyMillis = 12L,
      stageLatencyMillis =
        Vector("query-planner", "researcher-resolver", "evidence-builder").map(StageLatency(_, 3L)),
      overallStatus = None,
      claims = Vector.empty,
      abstained = true,
      abstentionReasons = Vector("EVIDENCE_EMPTY"),
      answerSha256 = None,
      provenance = provenance(queryId, None)
    )
}

/** The audit lookup under test control: counts calls and can fail with a typed error. */
final class ScriptedAudits(inner: QueryAuditLookupPort) extends QueryAuditLookupPort {
  val calls = new AtomicInteger()
  @volatile var failWith: Option[AuditLookupError] = None

  def getByQueryId(queryId: String): Either[AuditLookupError, Option[StoredQueryAudit]] = {
    calls.incrementAndGet()
    failWith.fold(inner.getByQueryId(queryId))(Left(_))
  }
}

/** The bundle read under test control: it can return a substitute bundle. */
final class ScriptedBundles(inner: StoredBundles) extends StoredBundles {
  @volatile var substitute: Option[EvidenceBundle] = None

  def bundle(queryId: String, bundleId: String): Either[StorageError, Option[EvidenceBundle]] =
    substitute.fold(inner.bundle(queryId, bundleId))(b => Right(Some(b)))
}
