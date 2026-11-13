package scholarchain.rag.graph

import scholarchain.core.CollaborationMetric
import scholarchain.rag.agents.GraphAgentSettings
import scholarchain.rag.planner.{ExecutionPlan, MetricScope, PlanAllowlist, PlanStep}
import scholarchain.rag.resolver.ResolutionReport
import scholarchain.storage.ports.{CollaborationReadPort, ResearcherMetrics}

/** The metrics of one window. */
final case class WindowMetrics(
    window: String,
    subjectMetrics: Vector[MetricFact],
    rankings: Vector[RankingResult],
    components: Vector[ComponentFact],
    maxTeamWorks: Vector[MaxTeamWorks]
)

final case class MetricsResult(windows: Vector[WindowMetrics])

/**
 * CollaborationMetricsAgent (`collaboration-metrics-v1`). Deterministic: no model call. It executes
 * only the steps [[GraphStepRouting]] gives it, of a plan [[GraphInputs.accept]] accepted, once per
 * execution window, and returns the exact stored Spark values (canonical MetricValue strings) with
 * metric version, run ID, source table and column, each cited by a METRIC evidence item.
 *
 * Step to read (port `CollaborationReadPort`):
 *
 *   - `metric:<M>@RANKING`: `rankResearchers(M, window, graphLimit)`, the precomputed ranking
 *     (rank, competition rank, tie count, tie beyond top K; ties at the cutoff are surfaced);
 *   - `metric:<M>@SUBJECT`: `researcherMetrics(resolved IDs, window)` (batched), then the stored
 *     reading of M (`ResearcherMetrics.metric`);
 *   - `graph:researcher` (COMPONENT_LOOKUP): the component row of the same read;
 *   - `graph:works-of-researcher` (MAXIMUM_TEAM_SIZE): the stored `maximumCoauthorsWorkIds` of the
 *     stats row (the works with the largest team), each cited as a SOURCE_RECORD.
 *
 * Only RESOLVED researcher IDs are read. Every failure, unloaded window, absent row or value,
 * truncation, and bound becomes [[MissingEvidence]]; nothing is estimated.
 */
final class CollaborationMetricsAgent(port: CollaborationReadPort, settings: GraphAgentSettings) {
  import CollaborationMetricsAgent.*

  def run(ep: ExecutionPlan, resolution: ResolutionReport): GraphAgentOutcome[MetricsResult] =
    GraphInputs.accept(ep, resolution, GraphAgentKind.Metrics, settings) match {
      case Left(reasons) => GraphAgentOutcome.Refused(GraphInputs.queryIdOf(ep), Version, reasons)
      case Right(in) =>
        val ctx = new GraphReadContext(settings.maxStoreReads)
        val subjectScoped = in.steps.map(_.step).exists {
          case PlanStep.GraphTemplate(_)                   => true
          case PlanStep.MetricRead(_, MetricScope.Subject) => true
          case _                                           => false
        }
        if (subjectScoped) ctx.subjectGaps(in, "metrics:SUBJECT")
        val result = MetricsResult(in.windowLabels.map(w => window(ctx, in, w)))
        GraphAgentOutcome.Completed(ctx.run(Version, in, result))
    }

  private def window(ctx: GraphReadContext, in: GraphInputs, w: String): WindowMetrics = {
    val limit = in.plan.limits.graphLimit
    val rankingMetrics = in.steps
      .map(_.step)
      .collect { case PlanStep.MetricRead(m, MetricScope.Ranking) =>
        m
      }
      .distinct
    val subjectMetrics = in.steps
      .map(_.step)
      .collect { case PlanStep.MetricRead(m, MetricScope.Subject) =>
        m
      }
      .distinct
    val templates = in.steps.map(_.step).collect { case PlanStep.GraphTemplate(id) => id }.distinct
    val needRows = (subjectMetrics.nonEmpty || templates.nonEmpty) && in.subjects.nonEmpty

    val rankings = rankingMetrics.flatMap(m => GraphReads.ranking(ctx, port, m, w, limit))
    val rows: Map[String, Option[ResearcherMetrics]] =
      if (needRows)
        GraphReads.researcherMetrics(ctx, port, in.subjects, w, settings.maxResearchersPerRead)
      else Map.empty
    val facts = for {
      id <- in.subjects
      m <- subjectMetrics
      f <- GraphReads.metricFact(ctx, rows, id, w, m, MetricScope.Subject)
    } yield f
    val components =
      if (!templates.contains(PlanAllowlist.Researcher)) Vector.empty
      else in.subjects.flatMap(id => componentOf(ctx, rows, id, w))
    val maxTeams =
      if (!templates.contains(PlanAllowlist.WorksOfResearcher)) Vector.empty
      else in.subjects.flatMap(id => maxTeamOf(ctx, rows, id, w))
    WindowMetrics(w, facts, rankings, components, maxTeams)
  }

  private def componentOf(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      w: String
  ): Option[ComponentFact] = {
    val op = s"graph:${PlanAllowlist.Researcher}"
    rows.get(id).flatMap {
      case None =>
        ctx.miss(MissingCode.NoStoredRow, op, Some(id), Some(w), "no stored metric row"); None
      case Some(r) =>
        r.component match {
          case None =>
            ctx.miss(MissingCode.ValueAbsent, op, Some(id), Some(w), "no stored component row");
            None
          case Some(c) =>
            ctx.cite(GraphEvidence.component(c), op, Some(id), Some(w)).map { eid =>
              ComponentFact(
                id,
                w,
                c.componentId,
                c.componentSize,
                c.representativeResearcherId,
                c.methodVersion,
                c.source.provenance.runId,
                eid
              )
            }
        }
    }
  }

  private def maxTeamOf(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      w: String
  ): Option[MaxTeamWorks] = {
    val op = s"graph:${PlanAllowlist.WorksOfResearcher}"
    rows.get(id).flatMap {
      case None =>
        ctx.miss(MissingCode.NoStoredRow, op, Some(id), Some(w), "no stored metric row"); None
      case Some(r) =>
        r.stats match {
          case None =>
            ctx.miss(MissingCode.ValueAbsent, op, Some(id), Some(w), "no stored stats row"); None
          case Some(s) =>
            val ids = s.maximumCoauthorsWorkIds.values
            val cited = ids.flatMap(wid =>
              ctx.cite(GraphEvidence.maxTeamWork(s, wid), op, Some(id), Some(w)).map(wid -> _)
            )
            if (s.maximumCoauthorsWorkIds.truncated)
              ctx.miss(
                MissingCode.Truncated,
                op,
                Some(id),
                Some(w),
                s"Spark kept ${ids.size} of ${s.maximumCoauthorsWorkIds.total} largest-team work IDs"
              )
            Some(
              MaxTeamWorks(
                id,
                w,
                cited.map(_._1),
                s.maximumCoauthorsWorkIds.total,
                s.maximumCoauthorsWorkIds.truncated,
                cited.map(_._2)
              )
            )
        }
    }
  }
}

object CollaborationMetricsAgent {
  val Version = "collaboration-metrics-v1"

  /** The metrics this agent reads (every researcher-level metric; community-level ones are not). */
  val ReadableMetrics: Vector[CollaborationMetric] = CollaborationMetric.researcherLevel
}
