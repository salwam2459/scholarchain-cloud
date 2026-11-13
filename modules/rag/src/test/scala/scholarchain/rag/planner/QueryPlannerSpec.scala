package scholarchain.rag.planner

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, QueryIntent, QueryOperation, SchemaVersions, Wire}
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.llm.AttemptStatus

/**
 * QueryPlannerAgent with the deterministic fake model: question classification, extraction of
 * names, windows, topics, venues, institutions, and the ranking metric, and the allowlisted steps
 * each plan gets. Questions the policy cannot plan are refused (the query abstains).
 */
class QueryPlannerSpec extends AnyFunSuite {
  import AgentTestSupport.*
  import PlanStep.*

  private val fake = new FakePlannerModel()
  private val agent = planner(fake)

  private def plan(q: String) = agent.plan("q-1", q)

  test("most distinct coauthors ranks by C_r (DISTINCT_COAUTHOR_COUNT) in the named window") {
    val o = plan("Which researchers have the most distinct coauthors in 2020-2026?")
    val ep = planned(o)
    val p = ep.plan
    assert(o.isInstanceOf[PlannerOutcome.Planned])
    assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.Model)
    assert(p.schemaVersion == SchemaVersions.QueryPlan.current)
    assert(p.intents == Vector(QueryIntent.ResearcherRanking))
    assert(p.rankingMetric.contains(CollaborationMetric.DistinctCoauthorCount))
    assert(p.window.contains(W2020))
    assert(p.operations == Vector(QueryOperation.RankResearchers))
    assert(
      ep.steps.map(_.step) ==
        Vector(MetricRead(CollaborationMetric.DistinctCoauthorCount, MetricScope.Ranking))
    )
    assert(Wire.validate(p).isRight)
    assert(
      p.plannerVersion.contains("model:query-planner-prompt-v1:" + FakePlannerModel.ModelVersion)
    )
    assert(o.audit.modelAttempts.map(_.status) == Vector(AttemptStatus.Valid))
  }

  test("strongest repeated collaboration ranks by the documented weighted measure W_r") {
    val p = planned(plan("Who has the strongest repeated collaboration in 2010-2019?")).plan
    assert(p.intents == Vector(QueryIntent.ResearcherRanking))
    assert(p.rankingMetric.contains(CollaborationMetric.WeightedDegree))
    assert(p.window.contains(W2010))
  }

  test("bridge researchers rank by the selected bridge metric and fetch degree for contrast") {
    val ep = planned(plan("Who are the bridge researchers in 2020-2026?"))
    assert(ep.plan.intents == Vector(QueryIntent.BridgeRanking))
    assert(ep.plan.rankingMetric.contains(CollaborationMetric.BridgeScore))
    assert(
      ep.steps.map(_.step) == Vector(
        MetricRead(CollaborationMetric.BridgeScore, MetricScope.Ranking),
        MetricRead(CollaborationMetric.DistinctCoauthorCount, MetricScope.Ranking),
        MetricRead(CollaborationMetric.BridgeScore, MetricScope.RankedResearchers),
        MetricRead(CollaborationMetric.DistinctCoauthorCount, MetricScope.RankedResearchers),
        MetricRead(CollaborationMetric.WeightedDegree, MetricScope.RankedResearchers)
      )
    )
  }

  test("a ranking with no stated metric is refused: there is no universal ranking formula") {
    val o = plan("Who are the top researchers in 2020-2026?")
    assert(refusal(o).contains("POLICY_RANKING_METRIC_UNSPECIFIED"))
    val two = plan("Which researchers have the most papers and the most distinct coauthors?")
    assert(refusal(two).contains("RULES_RANKING_METRIC_AMBIGUOUS"))
  }

  test("a shortest path names exactly two researchers and uses the bounded path templates") {
    val ep =
      planned(plan("What is the shortest path between Jie Liu 0001 and Ada Lovelace in 2020-2026?"))
    assert(ep.plan.intents == Vector(QueryIntent.ShortestPath))
    assert(ep.plan.researcherNames == Vector("Jie Liu 0001", "Ada Lovelace"))
    assert(
      ep.plan.operations == Vector(QueryOperation.ResolveResearchers, QueryOperation.FindPaths)
    )
    assert(
      ep.steps.map(_.step) == Vector(
        GraphTemplate("researcher-candidates-by-name"),
        GraphTemplate("coauthors"),
        GraphTemplate("collaboration-paths"),
        GraphTemplate("coauthor-edge-evidence"),
        GraphTemplate("shared-works")
      )
    )
    assert(ep.plan.limits.maxPathDepth == 3)
    val one = plan("What is the shortest path from Ada Lovelace in 2020-2026?")
    assert(refusal(one).contains("POLICY_TWO_NAMES_REQUIRED:SHORTEST_PATH"))
  }

  test("direct coauthors and coauthor counts of a named researcher") {
    val ep = planned(plan("Who are the coauthors of Ada Lovelace in 2020-2026?"))
    assert(ep.plan.intents == Vector(QueryIntent.DirectCoauthors))
    assert(ep.plan.researcherNames == Vector("Ada Lovelace"))
    assert(ep.steps.map(_.step).contains(GraphTemplate("coauthors")))
    assert(
      ep.steps
        .map(_.step)
        .contains(
          MetricRead(CollaborationMetric.DistinctCoauthorCount, MetricScope.Subject)
        )
    )
    val count = planned(plan("How many distinct coauthors does Grace Hopper have?")).plan
    assert(count.intents == Vector(QueryIntent.DirectCoauthors))
    assert(count.researcherNames == Vector("Grace Hopper"))
    assert(count.window.isEmpty)
  }

  test("maximum team size, component, and community questions") {
    val team = planned(plan("What is the largest team size of Ada Lovelace?"))
    assert(team.plan.intents == Vector(QueryIntent.MaximumTeamSize))
    assert(team.plan.researcherNames == Vector("Ada Lovelace"))
    assert(
      team.steps
        .map(_.step)
        .contains(
          MetricRead(CollaborationMetric.MaximumCoauthorsOnOnePaper, MetricScope.Subject)
        )
    )
    val global = planned(plan("Which paper has the most authors on a single paper in 2020-2026?"))
    assert(global.plan.intents == Vector(QueryIntent.MaximumTeamSize))
    assert(
      global.steps.map(_.step) ==
        Vector(MetricRead(CollaborationMetric.MaximumCoauthorsOnOnePaper, MetricScope.Ranking))
    )
    val comp = planned(plan("Which connected component is Grace Hopper in?")).plan
    assert(comp.intents == Vector(QueryIntent.ComponentLookup))
    assert(
      refusal(plan("How big is the largest component?")).contains(
        "POLICY_NAMES_REQUIRED:COMPONENT_LOOKUP"
      )
    )
    val comm = planned(plan("Compare the communities of Ada Lovelace and Grace Hopper"))
    assert(comm.plan.intents.contains(QueryIntent.CommunityComparison))
    assert(comm.plan.researcherNames == Vector("Ada Lovelace", "Grace Hopper"))
    assert(comm.steps.map(_.step).contains(VectorSearch("collaboration-community-v1")))
    assert(comm.steps.map(_.step).contains(GraphTemplate("researcher")))
    // community facts never come from vectors alone: a community question needs a researcher
    assert(
      refusal(plan("Which communities exist in 2020-2026?"))
        .contains("POLICY_NAMES_REQUIRED:COMMUNITY_COMPARISON")
    )
  }

  test("temporal comparison of named windows, and over all analysis windows when none is named") {
    val named = planned(
      plan("How did Ada Lovelace's collaborations change between 2010-2019 and 2020-2026?")
    ).plan
    assert(named.intents == Vector(QueryIntent.TemporalComparison))
    assert(named.comparisonWindows == Vector(W2010, W2020))
    assert(named.window.isEmpty)
    assert(named.researcherNames == Vector("Ada Lovelace"))
    assert(named.operations.contains(QueryOperation.TemporalTrend))
    val all = planned(plan("How has Grace Hopper's collaboration breadth changed over time?")).plan
    assert(all.comparisonWindows == Windows)
    val oneWindow = plan("How has Grace Hopper's collaboration changed in 2020-2026?")
    assert(refusal(oneWindow).contains("POLICY_TWO_COMPARISON_WINDOWS_REQUIRED"))
  }

  test("topic, venue, and institution filters are extracted and use only semantic steps") {
    val topic = planned(
      plan(
        "Which researchers working on graph neural networks have the most distinct coauthors in 2020-2026?"
      )
    )
    assert(topic.plan.topics == Vector("graph neural networks"))
    assert(topic.plan.intents.toSet == Set(QueryIntent.ResearcherRanking, QueryIntent.TopicFilter))
    assert(
      topic.steps.collect { case PlannedStep(Some(QueryIntent.TopicFilter), op, s) => op -> s } ==
        Vector(
          QueryOperation.SemanticContext -> VectorSearch("researcher-profile-v1"),
          QueryOperation.SemanticContext -> VectorSearch("paper-abstract-v1")
        )
    )
    val venue =
      planned(plan("Which researchers published in KDD have the most distinct coauthors?")).plan
    assert(venue.venues == Vector("KDD"))
    val inst = planned(
      plan("Who are the coauthors of Ada Lovelace at Carnegie Mellon University in 2020-2026?")
    ).plan
    assert(inst.institutions == Vector("Carnegie Mellon University"))
    assert(inst.researcherNames == Vector("Ada Lovelace"))
    assert(inst.intents.toSet == Set(QueryIntent.DirectCoauthors, QueryIntent.InstitutionFilter))
  }

  test("semantic explanation adds descriptive context steps only") {
    val ep = planned(plan("Tell me about the research focus of Grace Hopper"))
    assert(ep.plan.intents == Vector(QueryIntent.SemanticExplanation))
    assert(
      ep.steps.collect { case PlannedStep(Some(_), _, s) => s }.forall(_.isInstanceOf[VectorSearch])
    )
  }

  test("a window the graph was not built for is refused, not widened") {
    val o = plan("Which researchers have the most distinct coauthors in 2015?")
    assert(refusal(o).contains("POLICY_WINDOW_NOT_AVAILABLE:2015-2015"))
  }

  test("top N can lower the configured graph limit but never raise it") {
    val p3 = planned(plan("Who are the top 3 researchers by distinct coauthors in 2020-2026?"))
    assert(p3.plan.limits.graphLimit == 3)
    val big = plan("Who are the top 5000 researchers by distinct coauthors in 2020-2026?")
    assert(planned(big).plan.limits.graphLimit == settings().planner.limits.graphLimit)
    assert(big.audit.warnings == Vector("PLAN_LIMIT_CLAMPED:10"))
  }

  test("a question with no supported intent is refused") {
    val o = plan("What is the weather in Chicago?")
    assert(refusal(o).contains("RULES_NO_SUPPORTED_INTENT"))
  }

  test("bad questions are refused before any model call") {
    val counting = new scholarchain.rag.llm.ScriptedLlmClient(_ =>
      scholarchain.rag.llm.ScriptedReply.Failure("must not be called")
    )
    val a = planner(counting)
    assert(refusal(a.plan("q-1", "   ")) == Vector("QUESTION_EMPTY"))
    assert(refusal(a.plan("q-1", "x" * 601)) == Vector("QUESTION_TOO_LONG"))
    assert(
      refusal(a.plan("q-1", "who\u0000 are the coauthors of Ada Lovelace")) ==
        Vector("QUESTION_CONTROL_CHARACTERS")
    )
    assert(
      refusal(a.plan("bad id!", "Who are the coauthors of Ada Lovelace?")) ==
        Vector("QUESTION_INVALID_QUERY_ID")
    )
    assert(counting.callCount == 0)
  }

  test("the deterministic fallback produces the same plan as the fake model") {
    val q = "What is the shortest path between Jie Liu 0001 and Ada Lovelace in 2020-2026?"
    val failing = scholarchain.rag.llm.ScriptedLlmClient.sequence(
      scholarchain.rag.llm.ScriptedReply.Failure("offline")
    )
    val o = planner(failing).plan("q-1", q)
    assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.DeterministicFallback)
    val viaModel = planned(plan(q))
    val viaRules = planned(o)
    assert(viaRules.steps == viaModel.steps)
    assert(viaRules.plan.copy(plannerVersion = "") == viaModel.plan.copy(plannerVersion = ""))
    assert(viaRules.plan.plannerVersion.contains("rules:" + PlanRules.Version))
  }
}
