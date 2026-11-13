package scholarchain.rag.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, QueryIntent}
import scholarchain.rag.agents.{AgentTestSupport, GraphAgentSettings}
import scholarchain.rag.planner.{PlanAllowlist, PlanStep}

/** Step routing, plan acceptance, source-URI encoding, and the graph settings group. */
class GraphRoutingSpec extends AnyFunSuite {
  import GraphFixtures.*

  private val everyIntent = QueryIntent.values.map { i =>
    val names = Vector("Ada Lovelace", "Grace Hopper")
    val metric = i match {
      case QueryIntent.ResearcherRanking => Some(CollaborationMetric.DistinctCoauthorCount)
      case QueryIntent.BridgeRanking     => Some(CollaborationMetric.BridgeScore)
      case _                             => None
    }
    val comparison =
      if (i == QueryIntent.TemporalComparison) Vector(AgentTestSupport.W2010, TW) else Vector.empty
    plan(Vector(i), names, metric, comparison = comparison)
  }

  test("every graph or metric step of every intent has exactly one graph agent") {
    everyIntent.foreach { ep =>
      ep.steps.foreach { s =>
        val owner = GraphStepRouting.owner(s)
        s.step match {
          case PlanStep.VectorSearch(_) => assert(owner.isEmpty)
          case _ if s.intent.isEmpty => assert(owner.isEmpty) // resolution belongs to the resolver
          case _                     => assert(owner.isDefined, s)
        }
      }
      val kinds = Vector(GraphAgentKind.Metrics, GraphAgentKind.Paths, GraphAgentKind.Communities)
      val routed = kinds.flatMap(k => GraphStepRouting.stepsOf(ep, k))
      assert(routed.distinct.size == routed.size)
    }
  }

  test("bridge ranking reads both stored rankings, so degree and bridge standing are comparable") {
    val ep =
      plan(Vector(QueryIntent.BridgeRanking), Vector("A"), Some(CollaborationMetric.BridgeScore))
    val steps = GraphStepRouting.stepsOf(ep, GraphAgentKind.Communities).map(_.step)
    assert(
      steps.contains(
        PlanStep.MetricRead(
          CollaborationMetric.BridgeScore,
          scholarchain.rag.planner.MetricScope.Ranking
        )
      )
    )
    assert(
      steps.contains(
        PlanStep.MetricRead(
          CollaborationMetric.DistinctCoauthorCount,
          scholarchain.rag.planner.MetricScope.Ranking
        )
      )
    )
    assert(PlanAllowlist.verify(ep).isEmpty)
  }

  test("windows: the comparison windows, else the plan window, else the default window") {
    val s = graphSettings()
    val (names, rep) = named("Hub" -> H)
    def windows(ep: scholarchain.rag.planner.ExecutionPlan) =
      GraphInputs.accept(ep, rep, GraphAgentKind.Metrics, s).toOption.get.windowLabels
    assert(windows(plan(Vector(QueryIntent.ComponentLookup), names, window = None)) == Vector(W))
    assert(
      windows(
        plan(Vector(QueryIntent.ComponentLookup), names, window = Some(AgentTestSupport.W2010))
      ) == Vector("2010-2019")
    )
    val trend = plan(
      Vector(QueryIntent.TemporalComparison),
      names,
      comparison = Vector(TW, AgentTestSupport.W2010)
    )
    assert(windows(trend) == Vector(W, "2010-2019"))
    val elsewhere = plan(
      Vector(QueryIntent.ComponentLookup),
      names,
      window = Some(scholarchain.core.TimeWindow(1990, 1999))
    )
    assert(
      GraphInputs.accept(elsewhere, rep, GraphAgentKind.Metrics, s) == Left(
        Vector("GRAPH_WINDOW_NOT_AVAILABLE")
      )
    )
  }

  test("source URIs encode every value, so a label cannot add or change a parameter") {
    val u =
      GraphEvidence.uri("serving", Vector("a/b", "c d"), Vector("k" -> "v&rank=1", "n" -> "x=y"))
    assert(u == "serving:a%2Fb/c+d?k=v%26rank%3D1&n=x%3Dy")
  }

  test("graph settings load, and misfits with storage's read bounds are reported") {
    val g = graphSettings()
    assert(g.defaultWindow == TW && g.maxStoreReads == 60 && g.maxSupportWorksPerEdge == 3)
    val planner = AgentTestSupport.settings().planner.limits
    assert(GraphAgentSettings.crossCheck(g, planner, Limits).isEmpty)
    val tight = Limits.copy(maxResearchersPerRead = 2, maxPathDepth = 2, maxResultLimit = 4)
    val problems = GraphAgentSettings.crossCheck(g, planner, tight)
    assert(problems.exists(_.contains("max-researchers-per-read")))
    assert(problems.exists(_.contains("max-path-depth")))
    assert(problems.exists(_.contains("graph-limit")))
    assert(problems.exists(_.contains("max-community-members")))
    val bad = AgentTestSupport.settingsEither(
      "scholarchain.rag.agents.graph.default-window = \"1990-1999\""
    )
    assert(bad.left.toOption.get.exists(_.contains("not one of graph.windows")))
    val over =
      AgentTestSupport.settingsEither("scholarchain.rag.agents.graph.max-community-members = 51")
    assert(over.left.toOption.get.exists(_.contains("max-community-members: must be <= 50")))
  }
}
