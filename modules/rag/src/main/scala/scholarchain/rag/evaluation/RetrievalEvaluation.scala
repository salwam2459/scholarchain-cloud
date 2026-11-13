package scholarchain.rag.evaluation

import scholarchain.core.{CollaborationMetric, EvidenceType, MetricValue, TimeWindow}
import scholarchain.rag.evidence.{DeterministicEvidence, GraphRequirement}
import scholarchain.rag.semantic.SemanticEvidence

/**
 * Deterministic graph retrieval and semantic retrieval are evaluated separately (Phase 9 gate):
 * [[GraphRetrievalEvaluation]] takes only [[DeterministicEvidence]] and judges it against
 * known-graph expectations; [[SemanticRetrievalEvaluation]] takes only [[SemanticEvidence]] and
 * judges it against relevance labels. Neither signature can see the other's results.
 */
sealed trait GraphExpectation {
  def id: String
}

object GraphExpectation {

  /** The stored value of `metric` for `targetId` in `window` is exactly `value`. */
  final case class MetricValueIs(
      id: String,
      targetId: String,
      metric: CollaborationMetric,
      window: TimeWindow,
      value: String
  ) extends GraphExpectation

  /** A shortest path with exactly these researchers, in this order. */
  final case class PathIs(id: String, researcherIds: Vector[String], window: TimeWindow)
      extends GraphExpectation

  /** The researcher belongs to the community labelled `communityLabel`. */
  final case class MemberOf(
      id: String,
      researcherId: String,
      communityLabel: String,
      window: TimeWindow
  ) extends GraphExpectation

  /** The coauthor edge is cited. */
  final case class EdgeCited(id: String, edgeId: String) extends GraphExpectation

  /** The researcher's store identity is cited. */
  final case class IdentityCited(id: String, researcherId: String) extends GraphExpectation
}

sealed abstract class ExpectationStatus(val wire: String)

object ExpectationStatus {

  /** Evidence states the expected fact and nothing contradicts it. */
  case object Correct extends ExpectationStatus("CORRECT")

  /** Evidence about the same subject states a different value, path length, or community. */
  case object Conflicting extends ExpectationStatus("CONFLICTING")

  /** No evidence about the expected fact. */
  case object Missing extends ExpectationStatus("MISSING")
}

final case class ExpectationResult(
    id: String,
    status: ExpectationStatus,
    evidenceIds: Vector[String],
    detail: String
)

/**
 * `accuracy` = correct / expected; `conflictRate` = conflicting / expected (0 when nothing is
 * expected).
 */
final case class GraphEvaluationReport(
    version: String,
    expected: Int,
    correct: Int,
    conflicting: Int,
    missing: Int,
    accuracy: Double,
    conflictRate: Double,
    results: Vector[ExpectationResult]
)

/**
 * Graph evidence correctness against known-graph expectations (`graph-retrieval-eval-v1`). Values
 * are compared as exact decimals (`BigDecimal.compareTo`), never as text or doubles.
 *
 *   - MetricValueIs: CORRECT when some METRIC item for the target, metric, and window holds the
 *     value and none holds another; CONFLICTING when any holds another value; else MISSING.
 *   - PathIs: CORRECT when a GRAPH_PATH item has exactly the sequence; CONFLICTING when a path
 *     between the same endpoints has another number of hops (a different shortest distance); else
 *     MISSING (an equally short alternative path is not a conflict).
 *   - MemberOf: CORRECT when a COMMUNITY item places the researcher in the label in the window;
 *     CONFLICTING when it places the researcher in another label; else MISSING.
 *   - EdgeCited, IdentityCited: CORRECT when cited, else MISSING.
 */
object GraphRetrievalEvaluation {
  val Version = "graph-retrieval-eval-v1"

  def evaluate(
      expectations: Vector[GraphExpectation],
      evidence: Vector[DeterministicEvidence]
  ): GraphEvaluationReport = {
    import GraphExpectation.*
    def ids(es: Vector[DeterministicEvidence]) = es.map(_.evidenceId)
    def sat(r: GraphRequirement) = evidence.filter(GraphRequirement.satisfiedBy(r, _))
    val results = expectations.map {
      case MetricValueIs(id, t, m, w, v) =>
        val found = sat(GraphRequirement.MetricOf(t, m, w))
        val expected = MetricValue.parse(v)
        val (same, other) = found.partition(e =>
          e.item.value.flatMap(MetricValue.parse).zip(expected).exists { case (a, b) =>
            a.compareTo(b) == 0
          }
        )
        if (other.nonEmpty)
          ExpectationResult(
            id,
            ExpectationStatus.Conflicting,
            ids(other),
            s"stored ${other.flatMap(_.item.value).distinct.mkString(",")}, expected $v"
          )
        else if (same.nonEmpty) ExpectationResult(id, ExpectationStatus.Correct, ids(same), "")
        else ExpectationResult(id, ExpectationStatus.Missing, Vector.empty, "no METRIC evidence")
      case PathIs(id, path, w) =>
        val exact = sat(GraphRequirement.PathOf(path, w))
        val sameEnds = evidence.filter { e =>
          val i = e.item
          i.evidenceType == EvidenceType.GraphPath && i.window.contains(w) &&
          i.graphPath.exists(p =>
            p.headOption == path.headOption && p.lastOption == path.lastOption
          )
        }
        val otherLength = sameEnds.filter(_.item.graphPath.exists(_.size != path.size))
        if (otherLength.nonEmpty)
          ExpectationResult(
            id,
            ExpectationStatus.Conflicting,
            ids(otherLength),
            s"a path of another length between the same endpoints"
          )
        else if (exact.nonEmpty) ExpectationResult(id, ExpectationStatus.Correct, ids(exact), "")
        else ExpectationResult(id, ExpectationStatus.Missing, Vector.empty, "no such path")
      case MemberOf(id, r, label, w) =>
        val exact = sat(GraphRequirement.MembershipOf(r, label, w))
        val other = evidence.filter { e =>
          val i = e.item
          i.evidenceType == EvidenceType.Community && i.targetId == r && i.window.contains(w) &&
          !i.communityId.contains(label)
        }
        if (other.nonEmpty)
          ExpectationResult(id, ExpectationStatus.Conflicting, ids(other), "another community")
        else if (exact.nonEmpty) ExpectationResult(id, ExpectationStatus.Correct, ids(exact), "")
        else ExpectationResult(id, ExpectationStatus.Missing, Vector.empty, "no membership")
      case EdgeCited(id, edge) =>
        val found = sat(GraphRequirement.CoauthorEdgeOf(edge))
        if (found.nonEmpty) ExpectationResult(id, ExpectationStatus.Correct, ids(found), "")
        else ExpectationResult(id, ExpectationStatus.Missing, Vector.empty, "edge not cited")
      case IdentityCited(id, r) =>
        val found = sat(GraphRequirement.IdentityOf(r))
        if (found.nonEmpty) ExpectationResult(id, ExpectationStatus.Correct, ids(found), "")
        else ExpectationResult(id, ExpectationStatus.Missing, Vector.empty, "identity not cited")
    }
    val n = results.size
    val correct = results.count(_.status == ExpectationStatus.Correct)
    val conflicting = results.count(_.status == ExpectationStatus.Conflicting)
    def rate(x: Int) = if (n == 0) 0.0 else x.toDouble / n
    GraphEvaluationReport(
      Version,
      n,
      correct,
      conflicting,
      n - correct - conflicting,
      rate(correct),
      rate(conflicting),
      results
    )
  }
}

/** One labelled semantic query: the documents (document type, subject ID) that are relevant. */
final case class SemanticRelevanceCase(id: String, relevant: Vector[(String, String)])

/**
 * `precisionAtK` = relevant among the first k retrieved / retrieved among the first k (0 when none
 * is retrieved); `recallAtK` = relevant among the first k / relevant labels (1 when there are no
 * labels); `reciprocalRank` = 1 / rank of the first relevant item (0 when none).
 */
final case class SemanticCaseResult(
    id: String,
    k: Int,
    retrieved: Int,
    relevant: Int,
    relevantRetrieved: Int,
    precisionAtK: Double,
    recallAtK: Double,
    reciprocalRank: Double,
    ranked: Vector[(String, String)]
)

final case class SemanticEvaluationReport(
    version: String,
    cases: Vector[SemanticCaseResult],
    meanPrecisionAtK: Double,
    meanRecallAtK: Double,
    meanReciprocalRank: Double
)

/**
 * Semantic retrieval quality against relevance labels (`semantic-retrieval-eval-v1`). Items are
 * taken in context order (their merged rank); a document counts once even when several of its
 * chunks were retrieved.
 */
object SemanticRetrievalEvaluation {
  val Version = "semantic-retrieval-eval-v1"

  def evaluateCase(
      c: SemanticRelevanceCase,
      evidence: Vector[SemanticEvidence],
      k: Int
  ): SemanticCaseResult = {
    val ranked = evidence.sortBy(_.rank).map(e => e.documentType -> e.subjectId).distinct
    val top = ranked.take(math.max(0, k))
    val relevant = c.relevant.distinct
    val hit = top.count(relevant.contains)
    val first = top.indexWhere(relevant.contains)
    SemanticCaseResult(
      c.id,
      k,
      top.size,
      relevant.size,
      hit,
      if (top.isEmpty) 0.0 else hit.toDouble / top.size,
      if (relevant.isEmpty) 1.0 else hit.toDouble / relevant.size,
      if (first < 0) 0.0 else 1.0 / (first + 1),
      top
    )
  }

  def summarize(results: Vector[SemanticCaseResult]): SemanticEvaluationReport = {
    def mean(f: SemanticCaseResult => Double) =
      if (results.isEmpty) 0.0 else results.map(f).sum / results.size
    SemanticEvaluationReport(
      Version,
      results,
      mean(_.precisionAtK),
      mean(_.recallAtK),
      mean(_.reciprocalRank)
    )
  }
}
