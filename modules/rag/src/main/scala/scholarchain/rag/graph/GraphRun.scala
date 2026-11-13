package scholarchain.rag.graph

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.{ResearcherMetrics as _, *}
import scholarchain.rag.agents.GraphAgentSettings
import scholarchain.rag.planner.{ExecutionPlan, PlanAllowlist, PlannedStep, PlanPolicy, PlanStep}
import scholarchain.rag.resolver.{ResolutionReport, ResolutionStatus}
import scholarchain.storage.ports.*

/** The three deterministic graph agents. Each allowlisted graph or metric step has exactly one. */
sealed abstract class GraphAgentKind(val wire: String)

object GraphAgentKind {
  case object Metrics extends GraphAgentKind("COLLABORATION_METRICS_AGENT")
  case object Paths extends GraphAgentKind("PATH_FINDER_AGENT")
  case object Communities extends GraphAgentKind("COMMUNITY_ANALYST_AGENT")
}

/**
 * Which graph agent executes a plan step (rule `graph-step-routing-v1`), by the intent it serves:
 *
 *   - CollaborationMetricsAgent: every step of RESEARCHER_RANKING, MAXIMUM_TEAM_SIZE,
 *     COMPONENT_LOOKUP, and TEMPORAL_COMPARISON, and the metric steps of DIRECT_COAUTHORS;
 *   - PathFinderAgent: the graph steps of DIRECT_COAUTHORS and every step of SHORTEST_PATH;
 *   - CommunityAnalystAgent: the graph steps of COMMUNITY_COMPARISON and every step of
 *     BRIDGE_RANKING.
 *
 * Researcher resolution steps (no intent) belong to the resolver, and vector steps to the semantic
 * context stage: they route to no graph agent.
 */
object GraphStepRouting {
  val Version = "graph-step-routing-v1"

  def owner(s: PlannedStep): Option[GraphAgentKind] =
    (s.intent, s.step) match {
      case (None, _)                           => None
      case (_, PlanStep.VectorSearch(_))       => None
      case (Some(QueryIntent.ShortestPath), _) => Some(GraphAgentKind.Paths)
      case (Some(QueryIntent.DirectCoauthors), PlanStep.GraphTemplate(_)) =>
        Some(GraphAgentKind.Paths)
      case (Some(QueryIntent.CommunityComparison), _) => Some(GraphAgentKind.Communities)
      case (Some(QueryIntent.BridgeRanking), _)       => Some(GraphAgentKind.Communities)
      case (Some(QueryIntent.TopicFilter), _) | (Some(QueryIntent.InstitutionFilter), _) |
          (Some(QueryIntent.SemanticExplanation), _) =>
        None
      case _ => Some(GraphAgentKind.Metrics)
    }

  def stepsOf(ep: ExecutionPlan, kind: GraphAgentKind): Vector[PlannedStep] =
    ep.steps.filter(s => owner(s).contains(kind))
}

/**
 * A plan accepted for graph execution: the windows to read (in order), the RESOLVED researcher IDs
 * (distinct, in name order), and the names that did not resolve.
 */
final case class GraphInputs(
    plan: QueryPlan,
    steps: Vector[PlannedStep],
    windows: Vector[TimeWindow],
    subjects: Vector[String],
    unresolved: Vector[(String, String)]
) {
  def windowLabels: Vector[String] = windows.map(PlanPolicy.windowLabel)
}

object GraphInputs {

  /** The plan's query ID for a refusal ("" when there is no plan). */
  def queryIdOf(ep: ExecutionPlan): String =
    Option(ep).flatMap(e => Option(e.plan)).flatMap(p => Option(p.queryId)).getOrElse("")

  /**
   * Accepts only a core-valid `query-plan-v2` inside the configured runtime bounds whose steps are
   * exactly the allowlisted ones, and a resolution report for exactly the plan's names in which
   * only RESOLVED names carry a researcher ID. Windows: the comparison windows (core requires at
   * least two for a TEMPORAL_COMPARISON), else the plan window, else `default-window`; each must be
   * a configured analysis window. Refusal codes: `GRAPH_PLAN_INVALID`, `GRAPH_PLAN_OVER_BOUNDS`,
   * `GRAPH_PLAN_NOT_ALLOWLISTED`, `GRAPH_RESOLUTION_MISMATCH`, `GRAPH_WINDOW_NOT_AVAILABLE`.
   */
  def accept(
      ep: ExecutionPlan,
      resolution: ResolutionReport,
      kind: GraphAgentKind,
      s: GraphAgentSettings
  ): Either[Vector[String], GraphInputs] =
    if (ep == null || ep.plan == null) Left(Vector("GRAPH_PLAN_INVALID"))
    else {
      val plan = ep.plan
      val invalid = Wire.validate(plan).isLeft
      val over = !invalid && QueryPlan.checkBounds(plan, s.bounds).nonEmpty
      val notAllowed = !invalid && PlanAllowlist.verify(ep).nonEmpty
      val mismatch = resolution == null || resolution.names == null || {
        val ns = resolution.names
        ns.map(_.requestedName) != plan.researcherNames ||
        ns.exists(n =>
          (n.status == ResolutionStatus.Resolved) !=
            n.researcherId.exists(id =>
              StableId.isWellFormed(id, IdNamespace.researcherNamespaces)
            ) ||
            (n.status != ResolutionStatus.Resolved && n.researcherId.isDefined)
        )
      }
      val windows =
        if (invalid) Vector.empty
        else if (plan.comparisonWindows.nonEmpty) plan.comparisonWindows
        else Vector(plan.window.getOrElse(s.defaultWindow))
      val unavailable = windows.exists(w => !s.availableWindows.contains(w))
      val reasons = Vector(
        invalid -> "GRAPH_PLAN_INVALID",
        over -> "GRAPH_PLAN_OVER_BOUNDS",
        notAllowed -> "GRAPH_PLAN_NOT_ALLOWLISTED",
        (!invalid && mismatch) -> "GRAPH_RESOLUTION_MISMATCH",
        (!invalid && unavailable) -> "GRAPH_WINDOW_NOT_AVAILABLE"
      ).collect { case (true, r) => r }
      if (reasons.nonEmpty) Left(reasons)
      else
        Right(
          GraphInputs(
            plan,
            GraphStepRouting.stepsOf(ep, kind),
            windows.distinct,
            resolution.resolvedIds.distinct,
            resolution.names.collect {
              case n if n.status != ResolutionStatus.Resolved => n.requestedName -> n.status.wire
            }
          )
        )
    }
}

/**
 * The bounded read context of one agent run: it makes port calls up to `maxStoreReads`, records
 * every call, turns every failure into [[MissingEvidence]], and collects evidence items (distinct
 * by ID, first-cited order). Agents call the port only inside [[read]].
 */
final class GraphReadContext(maxStoreReads: Int) {
  private val readLog = mutable.ArrayBuffer.empty[ReadRecord]
  private val missingLog = mutable.ArrayBuffer.empty[MissingEvidence]
  private val items = mutable.LinkedHashMap.empty[String, EvidenceItem]
  private var calls = 0

  def reads: Vector[ReadRecord] = readLog.toVector
  def missing: Vector[MissingEvidence] = missingLog.toVector.distinct
  def evidence: Vector[EvidenceItem] = items.values.toVector

  def miss(
      code: String,
      operation: String,
      subject: Option[String],
      window: Option[String],
      detail: String
  ): Unit = missingLog += MissingEvidence(code, operation, subject, window, detail)

  private def codeOf(e: CollaborationReadError): String = e match {
    case _: CollaborationReadError.InvalidParameters => MissingCode.InvalidParameters
    case _: CollaborationReadError.Malformed         => MissingCode.Malformed
    case _: CollaborationReadError.Store             => MissingCode.StoreError
    case _: CollaborationReadError.Timeout           => MissingCode.Timeout
    case _: CollaborationReadError.WindowNotLoaded   => MissingCode.WindowNotLoaded
    case _: CollaborationReadError.ScanBoundExceeded => MissingCode.ScanBoundExceeded
  }

  /**
   * One port call. Returns the value, or Left with the missing code after recording it (the read
   * bound, a port error, or an exception thrown by the port). `truncatedOf` marks a truncated
   * result in the read log and records TRUNCATED missing evidence.
   */
  def read[A](
      method: String,
      window: Option[String],
      subject: Option[String],
      limit: Option[Int] = None,
      maxDepth: Option[Int] = None,
      truncatedOf: A => Boolean = (_: A) => false
  )(call: => Either[CollaborationReadError, A]): Either[String, A] = {
    def log(outcome: String) =
      readLog += ReadRecord(method, window, subject, limit, maxDepth, outcome)
    if (calls >= maxStoreReads) {
      log(MissingCode.ReadBoundExceeded)
      miss(
        MissingCode.ReadBoundExceeded,
        method,
        subject,
        window,
        s"graph.max-store-reads $maxStoreReads reached; read not made"
      )
      Left(MissingCode.ReadBoundExceeded)
    } else {
      calls += 1
      val result: Either[Throwable, Either[CollaborationReadError, A]] =
        try Right(call)
        catch { case NonFatal(e) => Left(e) }
      result match {
        case Left(e) =>
          log(MissingCode.StoreException)
          miss(
            MissingCode.StoreException,
            method,
            subject,
            window,
            s"the collaboration read port threw ${e.getClass.getSimpleName}"
          )
          Left(MissingCode.StoreException)
        case Right(Left(e)) =>
          val code = codeOf(e)
          log(code)
          miss(code, method, subject, window, Option(e.message).getOrElse(code))
          Left(code)
        case Right(Right(a)) =>
          val cut = truncatedOf(a)
          log(if (cut) "OK_TRUNCATED" else "OK")
          if (cut)
            miss(
              MissingCode.Truncated,
              method,
              subject,
              window,
              s"the store holds more items than the ${limit.fold("")(n => s"$n ")}returned"
            )
          Right(a)
      }
    }
  }

  /** Adds a built evidence item and returns its ID, or records EVIDENCE_INVALID. */
  def cite(
      built: Either[String, EvidenceItem],
      operation: String,
      subject: Option[String],
      window: Option[String]
  ): Option[String] =
    built match {
      case Right(item) =>
        items.getOrElseUpdate(item.evidenceId, item)
        Some(item.evidenceId)
      case Left(reason) =>
        miss(MissingCode.EvidenceInvalid, operation, subject, window, reason)
        None
    }

  def run[R](agentVersion: String, inputs: GraphInputs, result: R): GraphAgentRun[R] =
    GraphAgentRun(
      agentVersion,
      inputs.plan.queryId,
      inputs.windowLabels,
      result,
      evidence,
      missing,
      reads
    )

  /** SUBJECT_NOT_RESOLVED for every unresolved name, and NO_RESOLVED_SUBJECTS when none is left. */
  def subjectGaps(inputs: GraphInputs, operation: String): Unit = {
    inputs.unresolved.foreach { case (name, status) =>
      miss(
        MissingCode.SubjectNotResolved,
        operation,
        None,
        None,
        s"name not resolved ($status); its facts are not read: $name"
      )
    }
    if (inputs.subjects.isEmpty)
      miss(
        MissingCode.NoResolvedSubjects,
        operation,
        None,
        None,
        "no RESOLVED researcher ID for a researcher-scoped step"
      )
  }
}

/** Reads shared by the agents: batched researcher metrics and stored rankings. */
object GraphReads {

  /**
   * The stored metric rows of `ids` in `window`, in batches of `maxResearchersPerRead`. A
   * researcher of a failed batch is absent from the map (the failure is already recorded); a
   * researcher without any stored row maps to None.
   */
  def researcherMetrics(
      ctx: GraphReadContext,
      port: CollaborationReadPort,
      ids: Vector[String],
      window: String,
      batch: Int
  ): Map[String, Option[ResearcherMetrics]] =
    ids.distinct
      .grouped(math.max(1, batch))
      .flatMap { group =>
        ctx
          .read("researcherMetrics", Some(window), Some(group.mkString(",")), Some(group.size))(
            port.researcherMetrics(group, window)
          )
          .fold(_ => Vector.empty, identity)
      }
      .toMap

  /**
   * The exact value of `metric` for `id`, as a cited [[MetricFact]]; NO_STORED_ROW or VALUE_ABSENT
   * missing evidence when the store has none.
   */
  def metricFact(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      window: String,
      metric: CollaborationMetric,
      scope: scholarchain.rag.planner.MetricScope
  ): Option[MetricFact] = {
    val op = s"metric:${metric.wire}@${scope.wire}"
    rows.get(id) match {
      case None => None // the batch read failed; recorded by the read
      case Some(None) =>
        ctx.miss(MissingCode.NoStoredRow, op, Some(id), Some(window), "no stored metric row")
        None
      case Some(Some(row)) =>
        row.metric(metric) match {
          case None =>
            ctx.miss(
              MissingCode.ValueAbsent,
              op,
              Some(id),
              Some(window),
              s"no stored ${metric.wire} value (row absent or value null)"
            )
            None
          case Some(r) if r.subjectId != id || r.window != window || r.metric != metric =>
            ctx.miss(
              MissingCode.Inconsistent,
              op,
              Some(id),
              Some(window),
              "reading is for another subject"
            )
            None
          case Some(r) =>
            ctx.cite(GraphEvidence.metric(r), op, Some(id), Some(window)).map { eid =>
              MetricFact(
                metric,
                scope,
                id,
                window,
                r.value,
                r.metricVersion,
                r.source.provenance.runId,
                r.sourceTable,
                r.sourceColumn,
                r.source.sourceTable,
                eid
              )
            }
        }
    }
  }

  private def num(v: String): Option[java.math.BigDecimal] = MetricValue.parse(v)

  /**
   * The stored ranking of `metric` in `window`, top `limit`, with every position cited. Ties are
   * surfaced: TIE_EXTENDS_BEYOND_LIMIT when the last position's value is held by researchers that
   * were not returned. A position whose evidence cannot be built drops the whole ranking (a ranking
   * with a hole would misstate the positions after it).
   */
  def ranking(
      ctx: GraphReadContext,
      port: CollaborationReadPort,
      metric: CollaborationMetric,
      window: String,
      limit: Int
  ): Option[RankingResult] = {
    val op = s"metric:${metric.wire}@RANKING"
    ctx
      .read(
        "rankResearchers",
        Some(window),
        Some(metric.wire),
        Some(limit),
        truncatedOf = (b: Bounded[RankedValue]) => b.truncated
      )(port.rankResearchers(metric, window, limit))
      .toOption
      .flatMap { b =>
        val wrong = b.items.exists(r => r.metric != metric || r.window != window)
        if (wrong) {
          ctx.miss(
            MissingCode.Inconsistent,
            op,
            None,
            Some(window),
            "ranking rows for another metric or window"
          )
          None
        } else {
          val built = b.items.map(r => r -> GraphEvidence.rankingPosition(r))
          val firstBad = built.collectFirst { case (r, Left(e)) => (r, e) }
          firstBad.foreach { case (r, e) =>
            ctx.miss(MissingCode.EvidenceInvalid, op, Some(r.researcherId), Some(window), e)
          }
          if (firstBad.isDefined) None
          else {
            val cited = built.map { case (r, e) =>
              r -> ctx.cite(e, op, Some(r.researcherId), Some(window))
            }
            val positions = cited.map { case (r, id) =>
              RankingPosition(
                r.rank,
                r.researcherId,
                r.value,
                r.competitionRank,
                r.tieCount,
                r.tieExtendsBeyondTopK,
                id.get
              )
            }
            val tieBeyond = positions.lastOption.exists { last =>
              val v = num(last.value)
              val returned = positions
                .count(p => num(p.value).zip(v).exists { case (a, c) => a.compareTo(c) == 0 })
              last.tieCount > returned.toLong
            }
            if (tieBeyond)
              ctx.miss(
                MissingCode.TieBeyondLimit,
                op,
                positions.lastOption.map(_.researcherId),
                Some(window),
                s"the value of position ${positions.size} is shared by researchers that were not returned (order inside a tie is by researcher ID)"
              )
            if (positions.isEmpty)
              ctx.miss(
                MissingCode.NoRankedResearchers,
                op,
                None,
                Some(window),
                "no researcher is ranked"
              )
            val head = b.items.headOption
            Some(
              RankingResult(
                metric,
                window,
                limit,
                positions,
                head.map(_.rankedCount).getOrElse(0L),
                head.map(_.topK).getOrElse(0),
                head.map(_.metricVersion).getOrElse(""),
                head.map(_.source.provenance.runId).getOrElse(""),
                b.truncated,
                tieBeyond
              )
            )
          }
        }
      }
  }

  /** Standing of `id` in `r` (see [[StandingStatus]]), from stored positions and values only. */
  def standing(
      metric: CollaborationMetric,
      r: Option[RankingResult],
      id: String,
      value: Option[String]
  ): Standing =
    r match {
      case None =>
        Standing(metric, StandingStatus.Undetermined, 0, None, None, Some("RANKING_UNAVAILABLE"))
      case Some(rk) =>
        val cutoff = rk.positions.size
        rk.positions.find(_.researcherId == id) match {
          case Some(p) =>
            Standing(
              metric,
              StandingStatus.InTop,
              cutoff,
              Some(p.competitionRank),
              Some(p.evidenceId),
              None
            )
          case None if rk.positions.isEmpty =>
            Standing(metric, StandingStatus.Undetermined, 0, None, None, Some("RANKING_EMPTY"))
          case None if !rk.truncated =>
            Standing(metric, StandingStatus.NotRanked, cutoff, None, None, None)
          case None =>
            val last = rk.positions.last
            (value.flatMap(num), num(last.value)) match {
              case (Some(v), Some(lv)) =>
                val c = v.compareTo(lv)
                if (c < 0)
                  Standing(
                    metric,
                    StandingStatus.BelowTop,
                    cutoff,
                    None,
                    Some(last.evidenceId),
                    None
                  )
                else if (c == 0)
                  Standing(
                    metric,
                    StandingStatus.TiedAtCutoff,
                    cutoff,
                    Some(last.competitionRank),
                    Some(last.evidenceId),
                    None
                  )
                else
                  Standing(
                    metric,
                    StandingStatus.Undetermined,
                    cutoff,
                    None,
                    Some(last.evidenceId),
                    Some("VALUE_ABOVE_RANKED_CUTOFF")
                  )
              case _ if !rk.tieBeyondLimit =>
                Standing(metric, StandingStatus.BelowTop, cutoff, None, Some(last.evidenceId), None)
              case _ =>
                Standing(
                  metric,
                  StandingStatus.Undetermined,
                  cutoff,
                  None,
                  Some(last.evidenceId),
                  Some("VALUE_UNKNOWN_AT_TIED_CUTOFF")
                )
            }
        }
    }
}
