package scholarchain.rag.pipeline

import scholarchain.core.{AnswerResponse, EvidenceBundle, QueryAudit, SchemaVersions, StageLatency}
import scholarchain.rag.answer.*
import scholarchain.rag.audit.*
import scholarchain.rag.evidence.*
import scholarchain.rag.graph.*
import scholarchain.rag.llm.AttemptRecord
import scholarchain.rag.planner.{
  ExecutionPlan,
  PlannerOutcome,
  PlanSource,
  PlanStep,
  QueryPlannerAgent
}
import scholarchain.rag.resolver.{ResearcherResolverAgent, ResolutionReport}
import scholarchain.rag.semantic.{SemanticContextAgent, SemanticOutcome}

/**
 * Everything one query produced, stage by stage, plus its core audit record and what was persisted.
 * `auditFailure` is set when the durable QueryAudit is not stored; a caller that returns the answer
 * must report it with the answer (the answer is never presented as audited when it is set).
 */
final case class PipelineResult(
    planner: PlannerOutcome,
    resolution: Option[ResolutionReport],
    graph: Option[GraphRuns],
    semantic: Option[SemanticOutcome],
    evidence: Option[EvidenceOutcome],
    synthesis: Option[SynthesisOutcome],
    verification: Option[VerificationReport],
    answer: FinalAnswer,
    audit: QueryAudit,
    persistence: AuditPersistence
) {
  def auditFailure: Option[String] = persistence.auditFailure

  def plan: Option[ExecutionPlan] = planner match {
    case PlannerOutcome.Planned(p, _, _) => Some(p)
    case _                               => None
  }
  def assembled: Option[AssembledEvidence] = evidence.collect { case EvidenceOutcome.Assembled(e) =>
    e
  }
  def response: Option[AnswerResponse] = answer match {
    case a: FinalAnswer.WithBundle => Some(a.response)
    case _                         => None
  }
}

/**
 * The runtime collaboration-analysis workflow (`collaboration-pipeline-v2`), in fixed order:
 * QueryPlannerAgent, ResearcherResolverAgent, the graph agents a plan has steps for
 * (CollaborationMetricsAgent, PathFinderAgent, CommunityAnalystAgent), SemanticContextAgent when
 * the plan has vector steps, EvidenceBuilderAgent, AnswerSynthesisAgent (or its deterministic
 * abstention), ClaimVerificationAgent, AnswerComposer, and the audit stage. Every stage receives
 * only typed outputs of earlier stages; user text reaches storage only as typed parameters chosen
 * by the allowlisted plan. `nanoTime` is injected so tests are deterministic.
 *
 * Every query outcome (planner refused, identity ambiguous or abstained, evidence empty or refused,
 * answered) produces one core [[QueryAudit]], which the mandatory [[AuditStage]] validates and
 * writes durably; v2 differs from v1 only in that audit (v1 kept a rag-local record and persisted
 * only queries with a plan and a bundle).
 */
final class CollaborationAnswerPipeline(
    planner: QueryPlannerAgent,
    resolver: ResearcherResolverAgent,
    metrics: CollaborationMetricsAgent,
    paths: PathFinderAgent,
    communities: CommunityAnalystAgent,
    semantic: SemanticContextAgent,
    evidence: EvidenceBuilderAgent,
    synthesis: AnswerSynthesisAgent,
    verifier: ClaimVerificationAgent,
    audit: AuditStage,
    nanoTime: () => Long
) {
  import CollaborationAnswerPipeline.*

  def answer(sessionId: String, queryId: String, question: String): PipelineResult = {
    val start = nanoTime()
    val latencies = Vector.newBuilder[StageLatency]
    def timed[A](stage: String)(f: => A): A = {
      val t0 = nanoTime()
      val a = f
      latencies += StageLatency(stage, (nanoTime() - t0) / 1000000L)
      a
    }
    def elapsed(): Long = (nanoTime() - start) / 1000000L

    val planned = timed("query-planner")(planner.plan(queryId, question))
    planned match {
      case PlannerOutcome.Refused(q, reasons, pa) =>
        val answer = AnswerComposer.withoutBundle(
          q,
          AbstentionReason.PlanRefused +: reasons,
          Vector.empty,
          Vector.empty
        )
        // a refused plan may still have spent model attempts: their prompt and model are audited
        val record = auditRecord(
          sessionId,
          q,
          None,
          reasons,
          None,
          None,
          None,
          answer,
          PlannerFacts(
            pa.promptVersion,
            pa.promptTemplateHash,
            pa.declaredModelVersion,
            pa.modelAttempts.nonEmpty,
            pa.modelAttempts
          ),
          None,
          Vector.empty,
          elapsed(),
          latencies.result()
        )
        PipelineResult(
          planned,
          None,
          None,
          None,
          None,
          None,
          None,
          answer,
          record,
          audit.persist(record, None, None)
        )
      case PlannerOutcome.Planned(ep, source, pa) =>
        val resolution = timed("researcher-resolver")(resolver.resolve(ep.plan))
        def run[R](kind: GraphAgentKind)(f: => GraphAgentOutcome[R]): Option[GraphAgentOutcome[R]] =
          if (GraphStepRouting.stepsOf(ep, kind).isEmpty) None else Some(timed(kind.wire)(f))
        val graph = GraphRuns(
          run(GraphAgentKind.Metrics)(metrics.run(ep, resolution)),
          run(GraphAgentKind.Paths)(paths.run(ep, resolution)),
          run(GraphAgentKind.Communities)(communities.run(ep, resolution))
        )
        val vector = ep.steps.exists(_.step match {
          case PlanStep.VectorSearch(_) => true
          case _                        => false
        })
        val sem = if (vector) Some(timed("semantic-context")(semantic.run(ep))) else None
        val built = timed("evidence-builder")(evidence.build(ep, resolution, graph, sem))
        val synth = timed("answer-synthesis")(synthesis.synthesize(ep, built))
        val plannerPrompt =
          if (source == PlanSource.Model) Vector(pa.promptVersion) else Vector.empty
        val plannerModel =
          if (source == PlanSource.Model) Vector(pa.declaredModelVersion) else Vector.empty
        def versions(called: Boolean) =
          (
            (plannerPrompt ++ (if (called) Vector(synthesis.promptVersion)
                               else Vector.empty)).distinct,
            (plannerModel ++ (if (called) Vector(synthesis.modelVersion)
                              else Vector.empty)).distinct
          )
        val (verification, answer) = (built, synth) match {
          case (EvidenceOutcome.Assembled(e), d: SynthesisOutcome.Drafted) =>
            val report = timed("claim-verification")(verifier.verify(d.draft.claims, e))
            val (pv, mv) = versions(d.audit.modelCalled)
            (
              Some(report),
              AnswerComposer.compose(ep.plan, e, d.draft, d.abstentionReasons, report, pv, mv)
            )
          case (EvidenceOutcome.Assembled(e), n: SynthesisOutcome.NoDraft) =>
            val (pv, mv) = versions(n.audit.modelCalled)
            (None, AnswerComposer.noDraft(ep.plan, e, n.reasons, pv, mv))
          case (_, n: SynthesisOutcome.NoBundle) =>
            (None, AnswerComposer.withoutBundle(n.queryId, n.reasons, n.identities, n.gaps))
          case (_, other) =>
            (
              None,
              AnswerComposer.withoutBundle(
                other.queryId,
                Vector(AbstentionReason.EvidenceEmpty),
                Vector.empty,
                Vector.empty
              )
            )
        }
        val assembled = built match {
          case EvidenceOutcome.Assembled(e) => Some(e)
          case _                            => None
        }
        val record = auditRecord(
          sessionId,
          ep.plan.queryId,
          Some(ep),
          Vector.empty,
          Some(resolution),
          assembled,
          verification,
          answer,
          PlannerFacts(
            pa.promptVersion,
            pa.promptTemplateHash,
            pa.declaredModelVersion,
            pa.modelAttempts.nonEmpty,
            pa.modelAttempts
          ),
          Some(synth.audit),
          graph.metrics.toVector.flatMap(versionOf) ++ graph.paths.toVector.flatMap(versionOf) ++
            graph.communities.toVector.flatMap(versionOf),
          elapsed(),
          latencies.result()
        )
        val bundle: Option[EvidenceBundle] = assembled.map(_.bundle)
        val response = answer match {
          case a: FinalAnswer.WithBundle => Some(a.response)
          case _                         => None
        }
        PipelineResult(
          planned,
          Some(resolution),
          Some(graph),
          sem,
          Some(built),
          Some(synth),
          verification,
          answer,
          record,
          audit.persist(record, bundle, response)
        )
    }
  }

  /**
   * The core QueryAudit (`query-audit-v1`) of one query outcome. Prompt version, template hash, and
   * model version are listed for each model stage that made at least one model attempt (so every
   * stage with token usage names its prompt and model); token usage is listed for every model stage
   * that ran, with zero attempts when no model was called. Latency is measured up to the audit
   * stage (the audit's own write is not part of it).
   */
  private def auditRecord(
      sessionId: String,
      queryId: String,
      ep: Option[ExecutionPlan],
      plannerRefusal: Vector[String],
      resolution: Option[ResolutionReport],
      e: Option[AssembledEvidence],
      verification: Option[VerificationReport],
      answer: FinalAnswer,
      planner: PlannerFacts,
      synthesis: Option[SynthesisAudit],
      graphVersions: Vector[String],
      latencyMillis: Long,
      stageLatencies: Vector[StageLatency]
  ): QueryAudit = {
    val response = answer match {
      case a: FinalAnswer.WithBundle => Some(a.response)
      case _                         => None
    }
    val synthCalled = synthesis.filter(s => s.modelCalled || s.attempts.nonEmpty).toVector
    val plannerCalled = if (planner.usedModel) Vector(planner) else Vector.empty
    val bundleId = e.map(_.bundle.bundleId)
    QueryAudit(
      schemaVersion = SchemaVersions.QueryAudit.current,
      sessionId = sessionId,
      queryId = queryId,
      plan = ep.map(_.plan),
      plannerRefusal = plannerRefusal,
      resolutions = resolution.toVector.flatMap(_.names.map(QueryAuditParts.resolution)),
      resolvedResearcherIds = resolution.toVector.flatMap(_.resolvedIds),
      evidenceBundleId = bundleId,
      evidenceIds = e.toVector.flatMap(_.bundle.items.map(_.evidenceId)),
      citedEvidenceIds = response.toVector.flatMap(_.claims.flatMap(_.evidenceIds)).distinct,
      metricVersions = e.toVector.flatMap(QueryAuditParts.metricVersions),
      graphRunIds = e.toVector.flatMap(QueryAuditParts.graphRunIds),
      semanticRunIds = e.toVector.flatMap(QueryAuditParts.semanticRunIds),
      promptVersions =
        (plannerCalled.map(_.promptVersion) ++ synthCalled.map(_.promptVersion)).distinct,
      promptTemplateHashes =
        (plannerCalled.map(_.templateHash) ++ synthCalled.map(_.promptTemplateHash)).distinct,
      modelVersions =
        (plannerCalled.map(_.modelVersion) ++ synthCalled.map(_.declaredModelVersion)).distinct,
      stageVersions =
        (Vector(QueryPlannerAgent.Version) ++ resolution.map(_.policyVersion).toVector ++
          graphVersions ++ e.toVector.flatMap(_.stageVersions) ++ e.map(_.policyVersion).toVector ++
          synthesis.map(_.agentVersion).toVector ++ verification.map(_.version).toVector ++
          Vector(AnswerComposer.Version, Version, AuditStage.Version)).distinct,
      tokens = Vector(QueryAuditParts.tokens(QueryPlannerAgent.Stage, planner.attempts)) ++
        synthesis.toVector.map(s => QueryAuditParts.tokens(AnswerSynthesisAgent.Stage, s.attempts)),
      latencyMillis = latencyMillis,
      stageLatencyMillis = stageLatencies,
      overallStatus = response.map(_.overallStatus),
      claims =
        if (response.isEmpty) Vector.empty
        else verification.toVector.flatMap(QueryAuditParts.claims),
      abstained = answer.abstained,
      abstentionReasons = answer.abstentionReasons,
      answerSha256 = response.map(QueryAuditParts.answerHash),
      provenance = audit.provenance(queryId, bundleId)
    )
  }
}

object CollaborationAnswerPipeline {
  val Version = "collaboration-pipeline-v2"

  /** The planner facts the audit needs. */
  final private case class PlannerFacts(
      promptVersion: String,
      templateHash: String,
      modelVersion: String,
      usedModel: Boolean,
      attempts: Vector[AttemptRecord]
  )

  private def versionOf[R](o: GraphAgentOutcome[R]): Vector[String] = o match {
    case GraphAgentOutcome.Completed(run)   => Vector(run.agentVersion)
    case GraphAgentOutcome.Refused(_, v, _) => Vector(v)
  }
}
