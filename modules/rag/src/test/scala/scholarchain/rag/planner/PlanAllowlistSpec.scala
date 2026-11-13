package scholarchain.rag.planner

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.core.config.VectorIndexNames
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.storage.graph.ReadTemplates

/**
 * Plan allowlist `plan-allowlist-v1`: every step names a storage read template that exists, a Spark
 * metric, or one of the five logical vector indexes; a plan whose steps or operations differ from
 * the derived ones is rejected.
 */
class PlanAllowlistSpec extends AnyFunSuite {
  import AgentTestSupport.*
  import PlanStep.*

  private def plan(
      intents: Vector[QueryIntent],
      names: Vector[String] = Vector.empty,
      metric: Option[CollaborationMetric] = None
  ): QueryPlan = {
    val draft = QueryPlan(
      SchemaVersions.QueryPlan.current,
      "q-1",
      "question",
      intents,
      Vector.empty,
      names,
      None,
      if (intents.contains(QueryIntent.TemporalComparison)) Vector(W2010, W2020) else Vector.empty,
      if (intents.contains(QueryIntent.TopicFilter)) Vector("graph mining") else Vector.empty,
      Vector.empty,
      if (intents.contains(QueryIntent.InstitutionFilter)) Vector("MIT") else Vector.empty,
      metric,
      settings().planner.limits,
      "test"
    )
    draft.copy(operations = PlanAllowlist.operationsFor(draft))
  }

  private val everyIntentPlan = QueryIntent.values.map { i =>
    val names = i match {
      case QueryIntent.ShortestPath => Vector("Ada Lovelace", "Grace Hopper")
      case _                        => Vector("Ada Lovelace")
    }
    val metric = i match {
      case QueryIntent.ResearcherRanking => Some(CollaborationMetric.DistinctCoauthorCount)
      case QueryIntent.BridgeRanking     => Some(CollaborationMetric.BridgeScore)
      case _                             => None
    }
    plan(Vector(i), names, metric)
  }

  test("every graph template the allowlist names exists in storage's read-template allowlist") {
    val storageIds = ReadTemplates.templates(3, 256).map(_.id).toSet
    assert(PlanAllowlist.GraphTemplateIds.toSet.subsetOf(storageIds))
    assert(PlanAllowlist.VectorIndexes == VectorIndexNames.LogicalNames)
  }

  test("every intent yields only allowlisted steps, and the derived plan validates and verifies") {
    everyIntentPlan.foreach { p =>
      val ep = ExecutionPlan(p, PlanAllowlist.stepsFor(p), PlanAllowlist.Version)
      assert(PlanAllowlist.verify(ep).isEmpty, p.intents)
      assert(Wire.validate(p).isRight, p.intents)
      ep.steps.foreach {
        case PlannedStep(_, _, GraphTemplate(id)) =>
          assert(PlanAllowlist.GraphTemplateIds.contains(id))
        case PlannedStep(_, op, VectorSearch(ix)) =>
          assert(PlanAllowlist.VectorIndexes.contains(ix))
          // vector steps give context only; they never sit under a metric, path, or bridge op
          assert(
            Set[QueryOperation](QueryOperation.SemanticContext, QueryOperation.CommunityAnalysis)
              .contains(op)
          )
        case PlannedStep(_, _, MetricRead(_, _)) => ()
      }
    }
  }

  test("graph and metric facts never come from vector steps: path, metric, bridge intents") {
    val deterministic = Set[QueryIntent](
      QueryIntent.ResearcherRanking,
      QueryIntent.MaximumTeamSize,
      QueryIntent.DirectCoauthors,
      QueryIntent.ShortestPath,
      QueryIntent.ComponentLookup,
      QueryIntent.CommunityComparison,
      QueryIntent.BridgeRanking
    )
    everyIntentPlan.filter(p => deterministic.contains(p.intents.head)).foreach { p =>
      val own = PlanAllowlist.stepsFor(p).filter(_.intent.isDefined)
      // every such intent has a deterministic (graph or metric) step
      assert(own.exists(s => !s.step.isInstanceOf[VectorSearch]), p.intents)
      // only community comparison adds descriptive context, beside its graph membership read
      if (p.intents.head == QueryIntent.CommunityComparison)
        assert(own.map(_.step).contains(GraphTemplate("researcher")))
      else assert(!own.exists(_.step.isInstanceOf[VectorSearch]), p.intents)
    }
  }

  test("a tampered execution plan is rejected") {
    val p = plan(Vector(QueryIntent.DirectCoauthors), Vector("Ada Lovelace"))
    val ok = ExecutionPlan(p, PlanAllowlist.stepsFor(p), PlanAllowlist.Version)
    val extra = ok.copy(steps =
      ok.steps :+ PlannedStep(None, QueryOperation.FindPaths, GraphTemplate("drop-everything"))
    )
    assert(PlanAllowlist.verify(extra).exists(_.contains("drop-everything is not allowlisted")))
    val badIndex = ok.copy(steps =
      ok.steps :+ PlannedStep(None, QueryOperation.SemanticContext, VectorSearch("all-indexes"))
    )
    assert(PlanAllowlist.verify(badIndex).exists(_.contains("all-indexes is not allowlisted")))
    val ops = ok.copy(plan = p.copy(operations = p.operations :+ QueryOperation.BridgeAnalysis))
    assert(PlanAllowlist.verify(ops).exists(_.contains("operations differ")))
    val version = ok.copy(allowlistVersion = "plan-allowlist-v0")
    assert(PlanAllowlist.verify(version).nonEmpty)
  }

  test("researcher resolution steps appear exactly when the plan names researchers") {
    val withNames = PlanAllowlist.stepsFor(plan(Vector(QueryIntent.DirectCoauthors), Vector("A B")))
    assert(
      withNames.take(2) == Vector(
        PlannedStep(
          None,
          QueryOperation.ResolveResearchers,
          GraphTemplate("researcher-candidates-by-name")
        ),
        PlannedStep(None, QueryOperation.ResolveResearchers, GraphTemplate("coauthors"))
      )
    )
    val ranking = plan(
      Vector(QueryIntent.ResearcherRanking),
      metric = Some(CollaborationMetric.PublicationCount)
    )
    assert(
      !PlanAllowlist.stepsFor(ranking).exists(_.operation == QueryOperation.ResolveResearchers)
    )
    assert(ranking.operations == Vector(QueryOperation.RankResearchers))
  }
}
