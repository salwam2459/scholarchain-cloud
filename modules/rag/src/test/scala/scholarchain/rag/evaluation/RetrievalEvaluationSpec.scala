package scholarchain.rag.evaluation

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.agents.AgentTestSupport.W2020
import scholarchain.rag.evidence.{EvidenceFixtures, GraphRuns}
import scholarchain.rag.graph.GraphFixtures
import scholarchain.rag.retrieval.{RetrievalSmokeCases, SmokeCase}
import scholarchain.rag.semantic.{SemanticFixtures, SemanticOutcome}
import scholarchain.storage.ports.CollaborationReadError

/**
 * Deterministic graph retrieval and semantic retrieval are evaluated separately: graph evidence
 * against known-graph expectations, semantic retrieval against relevance labels over the real
 * Spark-run fixture, each through its own entry point, and neither result moves when the other side
 * is changed, broken, or absent.
 */
class RetrievalEvaluationSpec extends AnyFunSuite {
  import EvidenceFixtures.*
  import GraphExpectation.*
  import GraphFixtures.{edgeBetween, A1, B, C1, C2, H, X1}

  // ---- graph

  private val expectations: Vector[GraphExpectation] = Vector(
    IdentityCited("identity-hub", H),
    IdentityCited("identity-x1", X1),
    MetricValueIs(
      "distinct-coauthors-hub",
      H,
      CollaborationMetric.DistinctCoauthorCount,
      W2020,
      "4"
    ),
    MetricValueIs(
      "distinct-coauthors-x1",
      X1,
      CollaborationMetric.DistinctCoauthorCount,
      W2020,
      "2"
    ),
    PathIs("path-hub-x1", Vector(H, A1, B, X1), W2020),
    EdgeCited("edge-hub-a1", edgeBetween(H, A1).graphEdgeId),
    EdgeCited("edge-a1-b", edgeBetween(A1, B).graphEdgeId),
    EdgeCited("edge-b-x1", edgeBetween(B, X1).graphEdgeId),
    MemberOf("community-hub", H, C1, W2020),
    MemberOf("community-x1", X1, C2, W2020)
  )

  private def graphReport(semantic: Option[SemanticOutcome], graph: Option[GraphRuns] = None) = {
    val ep = plan()
    GraphRetrievalEvaluation.evaluate(
      expectations,
      build(
        ep,
        graph = Some(graph.getOrElse(graphRuns(ep))),
        semantic = Some(semantic)
      ).deterministic
    )
  }

  test("graph evidence is correct against the known graph") {
    val r = graphReport(None)
    assert(r.version == "graph-retrieval-eval-v1")
    assert(r.results.filter(_.status != ExpectationStatus.Correct) == Vector.empty)
    assert(r.expected == 10 && r.correct == 10 && r.accuracy == 1.0 && r.conflictRate == 0.0)
    info(
      s"graph evaluation: ${r.correct}/${r.expected} correct, ${r.conflicting} conflicting, ${r.missing} missing"
    )
  }

  test(
    "the graph evaluation detects wrong values, wrong path lengths, wrong communities, and gaps"
  ) {
    val ep = plan()
    val det = build(ep, semantic = Some(None)).deterministic
    val r = GraphRetrievalEvaluation.evaluate(
      Vector(
        MetricValueIs("wrong-value", H, CollaborationMetric.DistinctCoauthorCount, W2020, "5"),
        MetricValueIs(
          "same-value-other-spelling",
          H,
          CollaborationMetric.DistinctCoauthorCount,
          W2020,
          "4"
        ),
        PathIs("wrong-length", Vector(H, A1, X1), W2020),
        MemberOf("wrong-community", H, C2, W2020),
        MetricValueIs("not-read", A1, CollaborationMetric.DistinctCoauthorCount, W2020, "3"),
        PathIs("not-read-path", Vector(GraphFixtures.A4, H), W2020)
      ),
      det
    )
    assert(
      r.results.map(_.status) == Vector(
        ExpectationStatus.Conflicting,
        ExpectationStatus.Correct,
        ExpectationStatus.Conflicting,
        ExpectationStatus.Conflicting,
        ExpectationStatus.Missing,
        ExpectationStatus.Missing
      )
    )
    assert(r.results.head.detail.contains("stored 4, expected 5"))
    // a broken metric store: the stored-value expectations become missing, never guessed
    val broken = new GraphFixtures.RecordingReads(
      GraphFixtures.reads(),
      fail = Map("researcherMetrics" -> CollaborationReadError.Timeout("read", 50L))
    )
    val b = graphReport(None, Some(graphRuns(ep, port = broken)))
    assert(
      b.results.filter(_.id.startsWith("distinct")).forall(_.status == ExpectationStatus.Missing)
    )
    assert(
      b.results.filter(_.id.startsWith("community")).forall(_.status == ExpectationStatus.Missing)
    )
    assert(b.results.find(_.id == "path-hub-x1").get.status == ExpectationStatus.Correct)
  }

  test("the graph evaluation does not depend on semantic retrieval") {
    val ep = plan()
    val none = graphReport(None)
    val real = graphReport(Some(semanticRun(ep)))
    val failed = graphReport(
      Some(SemanticFixtures.agent(port = new SemanticFixtures.FailingVectors(None)).run(ep))
    )
    val refused = graphReport(
      Some(
        SemanticOutcome.Refused(
          ep.plan.queryId,
          "semantic-context-agent-v1",
          Vector("SEMANTIC_PLAN_INVALID")
        )
      )
    )
    assert(real == none && failed == none && refused == none)
  }

  // ---- semantic

  /** The intents whose allowlisted vector steps query exactly this index first. */
  private def intentsFor(index: String): Vector[QueryIntent] = index match {
    case "researcher-profile-v1"        => Vector(QueryIntent.TopicFilter)
    case "paper-abstract-v1"            => Vector(QueryIntent.TopicFilter)
    case "topic-institution-summary-v1" => Vector(QueryIntent.InstitutionFilter)
    case "collaboration-community-v1"   => Vector(QueryIntent.CommunityComparison)
    case "collaboration-path-v1" =>
      Vector(QueryIntent.ShortestPath, QueryIntent.SemanticExplanation)
  }

  private lazy val cases: Vector[SmokeCase] =
    RetrievalSmokeCases.load().fold(e => fail(e.mkString("; ")), _.cases)

  private def semanticReport(port: Option[scholarchain.storage.ports.CollaborationReadPort]) = {
    val results = cases.map { c =>
      val ep = SemanticFixtures.plan(
        c.query,
        intentsFor(c.index),
        names = if (c.index == "collaboration-path-v1") Vector(HubName, XName) else Vector.empty,
        window = Some(c.window),
        queryId = s"q-${c.id}"
      )
      val run = SemanticFixtures.completed(SemanticFixtures.agent().run(ep))
      // the graph side is run (or broken) beside it; the semantic evaluation never reads it
      port.foreach { p =>
        val r = resolution(
          ep.plan.researcherNames.map(n => resolved(n, if (n == HubName) "hub" else "x1"))*
        )
        graphRuns(ep, r, p)
      }
      SemanticRetrievalEvaluation.evaluateCase(
        SemanticRelevanceCase(c.id, Vector(c.expectedDocumentType -> c.expectedSubjectId)),
        run.evidence,
        k = 5
      )
    }
    SemanticRetrievalEvaluation.summarize(results)
  }

  test("semantic retrieval finds every labelled document of the real fixture within the top 5") {
    val r = semanticReport(None)
    assert(r.version == "semantic-retrieval-eval-v1")
    assert(r.cases.size == 9)
    assert(r.meanRecallAtK == 1.0, r.cases.filter(_.recallAtK < 1.0))
    // round-robin merge: a document ranked first in its own index is at most at merged position
    // (number of indexes the plan queries), so RR >= 1/4 for the four-index path plan, 1/2 else
    r.cases.foreach { c =>
      val floor =
        if (cases.find(_.id == c.id).exists(_.index == "collaboration-path-v1")) 0.25 else 0.5
      assert(c.reciprocalRank >= floor, c)
    }
    info(
      f"semantic evaluation: ${r.cases.size} cases, recall@5 ${r.meanRecallAtK}%.3f, " +
        f"precision@5 ${r.meanPrecisionAtK}%.3f, MRR ${r.meanReciprocalRank}%.3f"
    )
  }

  test("the semantic evaluation does not depend on graph retrieval") {
    val alone = semanticReport(None)
    val withGraph = semanticReport(Some(GraphFixtures.reads()))
    val failingGraph = semanticReport(
      Some(
        new GraphFixtures.RecordingReads(
          GraphFixtures.reads(),
          throwOn =
            Set("researcherMetrics", "coauthorsOf", "shortestPaths", "rankResearchers", "community")
        )
      )
    )
    assert(withGraph == alone && failingGraph == alone)
    // and the semantic section of an assembled bundle is the same with and without graph runs
    val ep = plan()
    val sem = semanticRun(ep)
    val withRuns = build(ep, semantic = Some(Some(sem))).semantic
    val noRuns =
      build(ep, graph = Some(GraphRuns(None, None, None)), semantic = Some(Some(sem))).semantic
    assert(withRuns == noRuns)
  }

  test("the semantic metrics follow their definitions") {
    val ep = plan()
    val ev = SemanticFixtures.completed(semanticRun(ep)).evidence
    val labels = ev.map(e => e.documentType -> e.subjectId).distinct
    val second = SemanticRetrievalEvaluation.evaluateCase(
      SemanticRelevanceCase("second", Vector(labels(1))),
      ev,
      5
    )
    assert(
      second.reciprocalRank == 0.5 && second.recallAtK == 1.0 && second.precisionAtK == 1.0 / second.retrieved
    )
    val absent = SemanticRetrievalEvaluation.evaluateCase(
      SemanticRelevanceCase("absent", Vector("WORK" -> "work:v1:dblp:none")),
      ev,
      5
    )
    assert(absent.reciprocalRank == 0.0 && absent.recallAtK == 0.0 && absent.precisionAtK == 0.0)
    val top1 =
      SemanticRetrievalEvaluation.evaluateCase(SemanticRelevanceCase("k1", labels.take(2)), ev, 1)
    assert(top1.retrieved == 1 && top1.recallAtK == 0.5 && top1.precisionAtK == 1.0)
  }
}
