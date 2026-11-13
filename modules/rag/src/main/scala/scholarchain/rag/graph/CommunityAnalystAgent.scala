package scholarchain.rag.graph

import scholarchain.core.{CollaborationMetric, CommunityId, MetricValue}
import scholarchain.rag.agents.GraphAgentSettings
import scholarchain.rag.planner.{ExecutionPlan, MetricScope, PlanAllowlist, PlanStep}
import scholarchain.rag.resolver.ResolutionReport
import scholarchain.storage.ports.*

/** The community and bridge analysis of one window. */
final case class WindowCommunities(
    window: String,
    memberships: Vector[MembershipFact],
    bridgeRows: Vector[BridgeRowFact],
    communities: Vector[CommunityFact],
    rankings: Vector[RankingResult],
    metrics: Vector[MetricFact],
    profiles: Vector[DegreeBridgeProfile]
)

final case class CommunitiesResult(windows: Vector[WindowCommunities])

/**
 * CommunityAnalystAgent (`community-analyst-v1`). Deterministic: no model call. It executes only
 * the steps [[GraphStepRouting]] gives it (COMMUNITY_COMPARISON graph steps and every
 * BRIDGE_RANKING step) of a plan [[GraphInputs.accept]] accepted, once per execution window.
 *
 * COMMUNITY_COMPARISON (`graph:researcher`), for each resolved researcher:
 * `researcherMetrics(ids, window)` gives the membership (COMMUNITY evidence), the bridge row
 * (SOURCE_RECORD: degree, cross-community degree, communities reached, measure) and BRIDGE_SCORE
 * (METRIC). For each distinct community: `community(label, window)` (COMMUNITY_SIZE and
 * CROSS_COMMUNITY_EDGE_COUNT, community-level METRIC evidence), `communityMembers` (at most
 * `max-community-members`), `crossCommunityEdges` (at most `max-cross-community-edges`,
 * COAUTHOR_EDGE evidence), and `neighboringCommunities` (at most `max-neighbor-communities`,
 * COMMUNITY neighbor evidence).
 *
 * BRIDGE_RANKING: the stored rankings of BRIDGE_SCORE and DISTINCT_COAUTHOR_COUNT
 * (`rankResearchers`, top graphLimit), then `researcherMetrics` for every ranked and resolved
 * researcher, and one [[DegreeBridgeProfile]] per researcher (bridge-ranked first, then
 * degree-ranked, then named), keeping direct degree and bridge importance apart and classifying
 * them by [[DegreeBridgeContrast.of]] from stored positions only. No composite score.
 *
 * Community labels are Spark labels used exactly as stored (data, never instructions). Every
 * failure, unloaded window, absent row, truncation, and bound becomes [[MissingEvidence]].
 */
final class CommunityAnalystAgent(port: CollaborationReadPort, settings: GraphAgentSettings) {
  import CommunityAnalystAgent.*

  def run(ep: ExecutionPlan, resolution: ResolutionReport): GraphAgentOutcome[CommunitiesResult] =
    GraphInputs.accept(ep, resolution, GraphAgentKind.Communities, settings) match {
      case Left(reasons) => GraphAgentOutcome.Refused(GraphInputs.queryIdOf(ep), Version, reasons)
      case Right(in) =>
        val ctx = new GraphReadContext(settings.maxStoreReads)
        val steps = in.steps.map(_.step)
        val membership = steps.contains(PlanStep.GraphTemplate(PlanAllowlist.Researcher))
        val subjectScoped = membership || steps.exists {
          case PlanStep.MetricRead(_, MetricScope.Subject) => true
          case _                                           => false
        }
        if (subjectScoped) ctx.subjectGaps(in, "communities:SUBJECT")
        val result =
          CommunitiesResult(in.windowLabels.map(w => window(ctx, in, steps, membership, w)))
        GraphAgentOutcome.Completed(ctx.run(Version, in, result))
    }

  private def window(
      ctx: GraphReadContext,
      in: GraphInputs,
      steps: Vector[PlanStep],
      membership: Boolean,
      w: String
  ): WindowCommunities = {
    val limit = in.plan.limits.graphLimit
    val rankingMetrics = steps.collect { case PlanStep.MetricRead(m, MetricScope.Ranking) => m }
    val rankedMetrics =
      steps.collect { case PlanStep.MetricRead(m, MetricScope.RankedResearchers) => m }
    val subjectMetrics = steps.collect { case PlanStep.MetricRead(m, MetricScope.Subject) => m }
    val bridge = rankingMetrics.contains(CollaborationMetric.BridgeScore)

    val rankings = rankingMetrics.distinct.flatMap(m => GraphReads.ranking(ctx, port, m, w, limit))
    val rankedIds = rankings.flatMap(_.positions.map(_.researcherId)).distinct
    val subjectsNeeded = membership || subjectMetrics.nonEmpty
    val ids = (rankedIds ++ (if (subjectsNeeded) in.subjects else Vector.empty)).distinct
    val rows =
      if (ids.isEmpty) Map.empty[String, Option[ResearcherMetrics]]
      else GraphReads.researcherMetrics(ctx, port, ids, w, settings.maxResearchersPerRead)

    val metricFacts =
      (for {
        id <- rankedIds
        m <- rankedMetrics.distinct
        f <- GraphReads.metricFact(ctx, rows, id, w, m, MetricScope.RankedResearchers)
      } yield f) ++
        (for {
          id <- in.subjects
          m <- (subjectMetrics ++ (if (membership) Vector(CollaborationMetric.BridgeScore)
                                   else Vector.empty)).distinct
          f <- GraphReads.metricFact(ctx, rows, id, w, m, MetricScope.Subject)
        } yield f)

    val bridgeIds = if (bridge) ids else if (membership) in.subjects else Vector.empty
    val bridgeRows = bridgeIds.flatMap(id => bridgeRowOf(ctx, rows, id, w))
    val memberships =
      if (membership) in.subjects.flatMap(id => membershipOf(ctx, rows, id, w)) else Vector.empty
    val communities =
      memberships.map(_.communityLabel).distinct.flatMap(label => communityOf(ctx, label, w))

    val profiles =
      if (!bridge) Vector.empty
      else {
        val bridgeRanking = rankings.find(_.metric == CollaborationMetric.BridgeScore)
        val degreeRanking = rankings.find(_.metric == CollaborationMetric.DistinctCoauthorCount)
        ids.map { id =>
          def fact(m: CollaborationMetric) =
            metricFacts.find(f => f.subjectId == id && f.metric == m)
          val degree = fact(CollaborationMetric.DistinctCoauthorCount)
          val score = fact(CollaborationMetric.BridgeScore)
          val ds = GraphReads.standing(
            CollaborationMetric.DistinctCoauthorCount,
            degreeRanking,
            id,
            degree.map(_.value)
          )
          val bs =
            GraphReads.standing(
              CollaborationMetric.BridgeScore,
              bridgeRanking,
              id,
              score.map(_.value)
            )
          DegreeBridgeProfile(
            id,
            w,
            degree,
            fact(CollaborationMetric.WeightedDegree),
            score,
            bridgeRows.find(_.researcherId == id),
            ds,
            bs,
            DegreeBridgeContrast.of(ds, bs)
          )
        }
      }
    WindowCommunities(w, memberships, bridgeRows, communities, rankings, metricFacts, profiles)
  }

  private def row(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      w: String,
      op: String
  ): Option[ResearcherMetrics] =
    rows.get(id).flatMap {
      case None =>
        ctx.miss(MissingCode.NoStoredRow, op, Some(id), Some(w), "no stored metric row"); None
      case Some(r) => Some(r)
    }

  private def membershipOf(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      w: String
  ): Option[MembershipFact] = {
    val op = s"graph:${PlanAllowlist.Researcher}"
    row(ctx, rows, id, w, op).flatMap { r =>
      r.community match {
        case None =>
          ctx.miss(MissingCode.ValueAbsent, op, Some(id), Some(w), "no stored community row"); None
        case Some(m) => membershipFact(ctx, m, id, w, op)
      }
    }
  }

  private def membershipFact(
      ctx: GraphReadContext,
      m: CommunityMembership,
      id: String,
      w: String,
      op: String
  ): Option[MembershipFact] = {
    val keyOk = GraphEvidence.window(w).flatMap(CommunityId.of(m.communityId, _)) ==
      Right(m.communityKey)
    if (m.researcherId != id || m.window != w || !keyOk) {
      ctx.miss(
        MissingCode.Inconsistent,
        op,
        Some(id),
        Some(w),
        "membership row for another researcher, window, or community key"
      )
      None
    } else
      ctx.cite(GraphEvidence.membership(m), op, Some(id), Some(w)).map { eid =>
        MembershipFact(
          id,
          w,
          m.communityId,
          m.communityKey,
          m.communitySize,
          m.methodVersion,
          m.source.provenance.runId,
          eid
        )
      }
  }

  private def bridgeRowOf(
      ctx: GraphReadContext,
      rows: Map[String, Option[ResearcherMetrics]],
      id: String,
      w: String
  ): Option[BridgeRowFact] = {
    val op = "bridge-row"
    rows.get(id).flatMap(_.flatMap(_.bridge)) match {
      case None =>
        if (rows.get(id).exists(_.isDefined))
          ctx.miss(MissingCode.ValueAbsent, op, Some(id), Some(w), "no stored bridge row")
        None
      case Some(b) =>
        ctx.cite(GraphEvidence.bridgeRow(b), op, Some(id), Some(w)).map { eid =>
          BridgeRowFact(
            id,
            w,
            b.bridgeMeasure,
            b.communityId,
            b.degree,
            b.crossCommunityDegree,
            b.participationCoefficient.flatMap(d => MetricValue.ofDouble(d).toOption),
            b.distinctCommunitiesConnected,
            b.metricVersion,
            b.source.provenance.runId,
            eid
          )
        }
    }
  }

  private def communityOf(
      ctx: GraphReadContext,
      label: String,
      w: String
  ): Option[CommunityFact] = {
    val op = "community"
    ctx.read("community", Some(w), Some(label))(port.community(label, w)).toOption.flatMap {
      case None =>
        ctx.miss(MissingCode.NoStoredRow, op, Some(label), Some(w), "community is not stored"); None
      case Some(c) if c.communityId != label || c.window != w =>
        ctx.miss(
          MissingCode.Inconsistent,
          op,
          Some(label),
          Some(w),
          "community row for another label or window"
        )
        None
      case Some(c) =>
        def metric(m: CollaborationMetric) =
          c.metric(m).flatMap { r =>
            ctx.cite(GraphEvidence.metric(r, Some(label)), op, Some(label), Some(w)).map { eid =>
              MetricFact(
                m,
                MetricScope.Subject,
                c.communityKey,
                w,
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
        val size = metric(CollaborationMetric.CommunitySize)
        val cross = metric(CollaborationMetric.CrossCommunityEdgeCount)

        val members = ctx
          .read(
            "communityMembers",
            Some(w),
            Some(label),
            Some(settings.maxCommunityMembers),
            truncatedOf = (o: Option[Bounded[CommunityMembership]]) => o.exists(_.truncated)
          )(port.communityMembers(label, w, settings.maxCommunityMembers))
          .toOption
          .flatten
        val memberFacts = members.toVector.flatMap(_.items).flatMap { m =>
          if (m.communityId != label) {
            ctx.miss(
              MissingCode.Inconsistent,
              "communityMembers",
              Some(m.researcherId),
              Some(w),
              "member of another community"
            )
            None
          } else membershipFact(ctx, m, m.researcherId, w, "communityMembers")
        }

        val edges = ctx
          .read(
            "crossCommunityEdges",
            Some(w),
            Some(label),
            Some(settings.maxCrossCommunityEdges),
            truncatedOf = (o: Option[Bounded[CrossCommunityEdge]]) => o.exists(_.truncated)
          )(port.crossCommunityEdges(label, w, settings.maxCrossCommunityEdges))
          .toOption
          .flatten
        val edgeFacts = edges.toVector.flatMap(_.items).flatMap { e =>
          if (e.window != w || (e.communityA != label && e.communityB != label)) {
            ctx.miss(
              MissingCode.Inconsistent,
              "crossCommunityEdges",
              Some(e.edgeId),
              Some(w),
              "edge does not touch the community"
            )
            None
          } else
            ctx
              .cite(GraphEvidence.crossEdge(e), "crossCommunityEdges", Some(e.edgeId), Some(w))
              .map { eid =>
                CrossEdgeFact(
                  e.edgeId,
                  e.researcherA,
                  e.communityA,
                  e.researcherB,
                  e.communityB,
                  e.jointPublicationCount,
                  e.firstCollaborationYear,
                  e.lastCollaborationYear,
                  eid
                )
              }
        }

        val neighbors = ctx
          .read(
            "neighboringCommunities",
            Some(w),
            Some(label),
            Some(settings.maxNeighborCommunities),
            truncatedOf = (o: Option[Bounded[NeighboringCommunity]]) => o.exists(_.truncated)
          )(port.neighboringCommunities(label, w, settings.maxNeighborCommunities))
          .toOption
          .flatten
        val neighborFacts = neighbors.toVector.flatMap(_.items).flatMap { n =>
          if (n.communityId != label || n.window != w || n.neighborCommunityId == label) {
            ctx.miss(
              MissingCode.Inconsistent,
              "neighboringCommunities",
              Some(n.neighborCommunityId),
              Some(w),
              "neighbor of another community"
            )
            None
          } else
            ctx
              .cite(
                GraphEvidence.neighbor(n),
                "neighboringCommunities",
                Some(n.neighborCommunityId),
                Some(w)
              )
              .map(eid =>
                NeighborFact(
                  n.neighborCommunityId,
                  n.neighborCommunityKey,
                  n.crossEdgeCount,
                  n.edgeIds.values,
                  n.edgeIds.truncated,
                  eid
                )
              )
        }

        Some(
          CommunityFact(
            label,
            c.communityKey,
            w,
            size,
            cross,
            c.internalEdgeCount,
            c.methodVersion,
            c.source.provenance.runId,
            memberFacts,
            members.exists(_.truncated),
            edgeFacts,
            edges.exists(_.truncated),
            neighborFacts,
            neighbors.exists(_.truncated)
          )
        )
    }
  }
}

object CommunityAnalystAgent {
  val Version = "community-analyst-v1"
}
