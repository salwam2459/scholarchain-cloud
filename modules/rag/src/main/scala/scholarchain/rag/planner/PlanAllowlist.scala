package scholarchain.rag.planner

import scholarchain.core.{CollaborationMetric, QueryIntent, QueryOperation, QueryPlan}
import scholarchain.core.config.VectorIndexNames

/** Whose values a metric read returns. */
sealed abstract class MetricScope(val wire: String)

object MetricScope {

  /** The resolved researchers named in the question. */
  case object Subject extends MetricScope("SUBJECT")

  /** The top `graphLimit` researchers of the window by this metric. */
  case object Ranking extends MetricScope("RANKING")

  /** The researchers a ranking step of the same plan returned. */
  case object RankedResearchers extends MetricScope("RANKED_RESEARCHERS")
}

/**
 * One allowlisted retrieval step. There is no free-form step: a graph step names an allowlisted
 * storage read template by ID (values travel only as typed parameters, bounded by storage), a
 * metric step names a Spark-computed metric, and a vector step names one of the five logical S3
 * Vectors indexes. No step carries query text, an AWS operation, or a model-written value.
 */
sealed trait PlanStep {
  def describe: String
}

object PlanStep {
  final case class GraphTemplate(templateId: String) extends PlanStep {
    def describe: String = s"graph:$templateId"
  }
  final case class MetricRead(metric: CollaborationMetric, scope: MetricScope) extends PlanStep {
    def describe: String = s"metric:${metric.wire}@${scope.wire}"
  }
  final case class VectorSearch(logicalIndex: String) extends PlanStep {
    def describe: String = s"vector:$logicalIndex"
  }
}

/** A step with the intent it serves (None for researcher resolution) and its core operation. */
final case class PlannedStep(intent: Option[QueryIntent], operation: QueryOperation, step: PlanStep)

/**
 * A validated core QueryPlan (`query-plan-v2`) and the allowlisted steps derived from it. Later
 * stages execute only these steps, and only after [[PlanAllowlist.verify]] accepts them.
 */
final case class ExecutionPlan(
    plan: QueryPlan,
    steps: Vector[PlannedStep],
    allowlistVersion: String
)

/**
 * Plan allowlist `plan-allowlist-v1`: the only steps a plan can contain, as a pure function of its
 * intents, whether it names researchers, and its ranking metric. The model never selects a step.
 *
 * | Intent               | Operations                                        | Steps                                                                                                                                                      |
 * |:---------------------|:--------------------------------------------------|:-----------------------------------------------------------------------------------------------------------------------------------------------------------|
 * | (names present)      | RESOLVE_RESEARCHERS                               | graph researcher-candidates-by-name, graph coauthors (disambiguation)                                                                                      |
 * | RESEARCHER_RANKING   | RANK_RESEARCHERS                                  | metric rankingMetric@RANKING (+@SUBJECT with names)                                                                                                        |
 * | MAXIMUM_TEAM_SIZE    | COLLABORATION_METRICS (names) or RANK_RESEARCHERS | names: MAXIMUM_COAUTHORS_ON_ONE_PAPER@SUBJECT, AVERAGE_COAUTHORS_PER_PAPER@SUBJECT, graph works-of-researcher; else MAXIMUM_COAUTHORS_ON_ONE_PAPER@RANKING |
 * | DIRECT_COAUTHORS     | FIND_PATHS, COLLABORATION_METRICS                 | graph coauthors, coauthor-edge-evidence, shared-works; DISTINCT_COAUTHOR_COUNT, TOTAL_COAUTHOR_OCCURRENCES, WEIGHTED_DEGREE @SUBJECT                       |
 * | SHORTEST_PATH        | FIND_PATHS                                        | graph collaboration-paths, coauthor-edge-evidence, shared-works                                                                                            |
 * | COMPONENT_LOOKUP     | COLLABORATION_METRICS                             | graph researcher, COMPONENT_SIZE@SUBJECT                                                                                                                   |
 * | COMMUNITY_COMPARISON | COMMUNITY_ANALYSIS                                | graph researcher (membership), vector collaboration-community-v1 (context)                                                                                 |
 * | BRIDGE_RANKING       | BRIDGE_ANALYSIS, COLLABORATION_METRICS            | BRIDGE_SCORE and DISTINCT_COAUTHOR_COUNT @RANKING; BRIDGE_SCORE, DISTINCT_COAUTHOR_COUNT, WEIGHTED_DEGREE @RANKED_RESEARCHERS; names: both @SUBJECT        |
 * | TEMPORAL_COMPARISON  | TEMPORAL_TREND                                    | names: PUBLICATION_COUNT, DISTINCT_COAUTHOR_COUNT, WEIGHTED_DEGREE (or rankingMetric) @SUBJECT; the other intents' steps run once per comparison window    |
 * | TOPIC_FILTER         | SEMANTIC_CONTEXT                                  | vector researcher-profile-v1, paper-abstract-v1                                                                                                            |
 * | INSTITUTION_FILTER   | SEMANTIC_CONTEXT                                  | vector topic-institution-summary-v1                                                                                                                        |
 * | SEMANTIC_EXPLANATION | SEMANTIC_CONTEXT                                  | vector researcher-profile-v1, collaboration-community-v1, paper-abstract-v1 (+ collaboration-path-v1 with SHORTEST_PATH)                                   |
 *
 * BRIDGE_RANKING reads both stored rankings (bridge score and direct degree) and both values for
 * every ranked and named researcher, so the community analyst can state from stored positions only
 * whether a researcher stands out by direct degree, by structural bridge importance, or by both (no
 * composite score). Those extra steps were added in the same uncommitted phase that introduced this
 * allowlist, so no plan was ever derived without them and the version is unchanged.
 *
 * Venues are carried in the plan as a semantic filter only (no graph template filters by venue).
 * Vector steps give descriptive context; they never answer a count, path, component, community, or
 * bridge question.
 */
object PlanAllowlist {
  val Version = "plan-allowlist-v1"

  // storage read template IDs (scholarchain.storage.graph.ReadTemplates); a test checks each exists
  val CandidatesByName = "researcher-candidates-by-name"
  val Coauthors = "coauthors"
  val CoauthorEdgeEvidence = "coauthor-edge-evidence"
  val WorksOfResearcher = "works-of-researcher"
  val SharedWorks = "shared-works"
  val CollaborationPaths = "collaboration-paths"
  val Researcher = "researcher"

  val GraphTemplateIds: Vector[String] = Vector(
    CandidatesByName,
    Coauthors,
    CoauthorEdgeEvidence,
    WorksOfResearcher,
    SharedWorks,
    CollaborationPaths,
    Researcher
  )

  val ResearcherProfileIndex = "researcher-profile-v1"
  val CommunityIndex = "collaboration-community-v1"
  val PaperAbstractIndex = "paper-abstract-v1"
  val PathIndex = "collaboration-path-v1"
  val InstitutionIndex = "topic-institution-summary-v1"

  /** The five logical index names (core's list); a vector step may name only these. */
  val VectorIndexes: Vector[String] = VectorIndexNames.LogicalNames

  /** Metrics compared across windows when the question names researchers and no metric. */
  val TemporalDefaultMetrics: Vector[CollaborationMetric] = Vector(
    CollaborationMetric.PublicationCount,
    CollaborationMetric.DistinctCoauthorCount,
    CollaborationMetric.WeightedDegree
  )

  import PlanStep.*
  import QueryOperation.*

  private def g(i: Option[QueryIntent], op: QueryOperation, id: String) =
    PlannedStep(i, op, GraphTemplate(id))
  private def m(i: QueryIntent, op: QueryOperation, x: CollaborationMetric, s: MetricScope) =
    PlannedStep(Some(i), op, MetricRead(x, s))
  private def v(i: QueryIntent, index: String) =
    PlannedStep(Some(i), SemanticContext, VectorSearch(index))

  /** The steps of a plan, in a fixed order (resolution first, then intents in plan order). */
  def stepsFor(plan: QueryPlan): Vector[PlannedStep] = {
    val names = plan.researcherNames.nonEmpty
    val intents = plan.intents
    val resolution =
      if (names)
        Vector(
          g(None, ResolveResearchers, CandidatesByName),
          g(None, ResolveResearchers, Coauthors)
        )
      else Vector.empty
    val perIntent = intents.flatMap { i =>
      val si = Some(i)
      i match {
        case QueryIntent.ResearcherRanking =>
          plan.rankingMetric.toVector.flatMap(x =>
            m(i, RankResearchers, x, MetricScope.Ranking) +:
              (if (names) Vector(m(i, RankResearchers, x, MetricScope.Subject)) else Vector.empty)
          )
        case QueryIntent.MaximumTeamSize =>
          if (names)
            Vector(
              m(
                i,
                CollaborationMetrics,
                CollaborationMetric.MaximumCoauthorsOnOnePaper,
                MetricScope.Subject
              ),
              m(
                i,
                CollaborationMetrics,
                CollaborationMetric.AverageCoauthorsPerPaper,
                MetricScope.Subject
              ),
              g(si, CollaborationMetrics, WorksOfResearcher)
            )
          else
            Vector(
              m(
                i,
                RankResearchers,
                CollaborationMetric.MaximumCoauthorsOnOnePaper,
                MetricScope.Ranking
              )
            )
        case QueryIntent.DirectCoauthors =>
          Vector(
            g(si, FindPaths, Coauthors),
            g(si, FindPaths, CoauthorEdgeEvidence),
            g(si, FindPaths, SharedWorks),
            m(
              i,
              CollaborationMetrics,
              CollaborationMetric.DistinctCoauthorCount,
              MetricScope.Subject
            ),
            m(
              i,
              CollaborationMetrics,
              CollaborationMetric.TotalCoauthorOccurrences,
              MetricScope.Subject
            ),
            m(i, CollaborationMetrics, CollaborationMetric.WeightedDegree, MetricScope.Subject)
          )
        case QueryIntent.ShortestPath =>
          Vector(
            g(si, FindPaths, CollaborationPaths),
            g(si, FindPaths, CoauthorEdgeEvidence),
            g(si, FindPaths, SharedWorks)
          )
        case QueryIntent.ComponentLookup =>
          Vector(
            g(si, CollaborationMetrics, Researcher),
            m(i, CollaborationMetrics, CollaborationMetric.ComponentSize, MetricScope.Subject)
          )
        case QueryIntent.CommunityComparison =>
          Vector(g(si, CommunityAnalysis, Researcher)) :+
            PlannedStep(si, CommunityAnalysis, VectorSearch(CommunityIndex))
        case QueryIntent.BridgeRanking =>
          Vector(
            m(i, BridgeAnalysis, CollaborationMetric.BridgeScore, MetricScope.Ranking),
            m(i, BridgeAnalysis, CollaborationMetric.DistinctCoauthorCount, MetricScope.Ranking),
            m(i, BridgeAnalysis, CollaborationMetric.BridgeScore, MetricScope.RankedResearchers),
            m(
              i,
              CollaborationMetrics,
              CollaborationMetric.DistinctCoauthorCount,
              MetricScope.RankedResearchers
            ),
            m(
              i,
              CollaborationMetrics,
              CollaborationMetric.WeightedDegree,
              MetricScope.RankedResearchers
            )
          ) ++
            (if (names)
               Vector(
                 m(i, BridgeAnalysis, CollaborationMetric.BridgeScore, MetricScope.Subject),
                 m(
                   i,
                   BridgeAnalysis,
                   CollaborationMetric.DistinctCoauthorCount,
                   MetricScope.Subject
                 )
               )
             else Vector.empty)
        case QueryIntent.TemporalComparison =>
          if (!names) Vector.empty
          else {
            val ms =
              if (plan.rankingMetric.nonEmpty) plan.rankingMetric.toVector
              else TemporalDefaultMetrics
            ms.map(x => m(i, TemporalTrend, x, MetricScope.Subject))
          }
        case QueryIntent.TopicFilter =>
          Vector(v(i, ResearcherProfileIndex), v(i, PaperAbstractIndex))
        case QueryIntent.InstitutionFilter =>
          Vector(v(i, InstitutionIndex))
        case QueryIntent.SemanticExplanation =>
          Vector(v(i, ResearcherProfileIndex), v(i, CommunityIndex), v(i, PaperAbstractIndex)) ++
            (if (intents.contains(QueryIntent.ShortestPath)) Vector(v(i, PathIndex))
             else Vector.empty)
      }
    }
    (resolution ++ perIntent).distinct
  }

  /** The core operations of a plan: those of its steps plus TEMPORAL_TREND, in core order. */
  def operationsFor(plan: QueryPlan): Vector[QueryOperation] = {
    val used = stepsFor(plan).map(_.operation).toSet ++
      (if (plan.intents.contains(QueryIntent.TemporalComparison)) Set(TemporalTrend) else Set.empty)
    QueryOperation.values.filter(used.contains)
  }

  /**
   * Why an execution plan is not allowlisted (empty when it is): its steps must be exactly the
   * steps this allowlist derives from its QueryPlan, its operations exactly the derived operations,
   * every graph step an allowlisted template ID, every vector step one of the five logical indexes,
   * and the allowlist version this one.
   */
  def verify(ep: ExecutionPlan): Vector[String] = {
    val expected = stepsFor(ep.plan)
    Vector(
      (ep.allowlistVersion != Version) -> s"allowlist version ${ep.allowlistVersion} is not $Version",
      (ep.steps != expected) -> "steps differ from the steps the allowlist derives from the plan",
      (ep.plan.operations != operationsFor(ep.plan)) ->
        "operations differ from the operations the allowlist derives from the plan"
    ).collect { case (true, e) => e } ++
      ep.steps.collect {
        case PlannedStep(_, _, GraphTemplate(id)) if !GraphTemplateIds.contains(id) =>
          s"graph template $id is not allowlisted"
        case PlannedStep(_, _, VectorSearch(ix)) if !VectorIndexes.contains(ix) =>
          s"vector index $ix is not allowlisted"
      }
  }
}
