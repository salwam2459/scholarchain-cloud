package scholarchain.rag.semantic

import scholarchain.core.*
import scholarchain.rag.{ContextSettings, RagSettings, RagTestSupport}
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.context.TextReader
import scholarchain.rag.planner.{ExecutionPlan, PlanAllowlist}
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.storage.ports.*

/**
 * The real semantic summaries of Spark run 9f597a61 (window 2020-2026), indexed with the
 * deterministic local-hashing embedder in storage-shaped in-memory fakes, plus plan helpers.
 */
object SemanticFixtures {
  import RagTestSupport.*

  val rag: RagSettings = RagTestSupport.settings()

  /** A fresh index holding every fixture row (rows can be replaced to plant hostile text). */
  def indexOf(rows: Vector[VectorSourceRow] = Fixture.rows): InMemoryVectorIndex = {
    val i = new InMemoryVectorIndex()
    val refused = ingest(i, provider(rag), rows)
    assert(refused.isEmpty, refused.mkString("\n"))
    i
  }

  lazy val index: InMemoryVectorIndex = indexOf()

  def agent(
      port: VectorQueryPort = index,
      reader: TextReader = index,
      overrides: String = "",
      context: ContextSettings = rag.context,
      embedding: EmbeddingPort = embedder(rag)
  ): SemanticContextAgent =
    new SemanticContextAgent(
      new SemanticRetriever(embedding, rag.embedding, port),
      reader,
      context,
      AgentTestSupport.settings(overrides).semantic
    )

  def plan(
      question: String,
      intents: Vector[QueryIntent],
      names: Vector[String] = Vector.empty,
      window: Option[TimeWindow] = Some(AgentTestSupport.W2020),
      comparison: Vector[TimeWindow] = Vector.empty,
      metric: Option[CollaborationMetric] = None,
      vectorLimit: Int = 5,
      maxEvidenceItems: Int = 40,
      queryId: String = "q-semantic-1"
  ): ExecutionPlan = {
    val base = AgentTestSupport.settings().planner.limits
    val draft = QueryPlan(
      SchemaVersions.QueryPlan.current,
      queryId,
      question,
      intents,
      Vector.empty,
      names,
      if (comparison.nonEmpty) None else window,
      comparison,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      metric,
      base.copy(vectorLimit = vectorLimit, maxEvidenceItems = maxEvidenceItems),
      "test"
    )
    val p = draft.copy(operations = PlanAllowlist.operationsFor(draft))
    ExecutionPlan(p, PlanAllowlist.stepsFor(p), PlanAllowlist.Version)
  }

  def completed(o: SemanticOutcome): SemanticContextRun = o match {
    case SemanticOutcome.Completed(r) => r
    case SemanticOutcome.Refused(_, _, rs) =>
      throw new AssertionError(s"expected a run, refused: ${rs.mkString(", ")}")
  }

  def refused(o: SemanticOutcome): Vector[String] = o match {
    case SemanticOutcome.Refused(_, _, rs) => rs
    case SemanticOutcome.Completed(_)      => throw new AssertionError("expected a refusal")
  }

  /** A vector port that fails or throws on every call, counting calls. */
  final class FailingVectors(error: Option[VectorQueryError], throwing: Boolean = false)
      extends VectorQueryPort {
    var calls = 0
    def query(
        index: String,
        vector: Vector[Float],
        topK: Int,
        filter: Option[MetadataCondition]
    ): Either[VectorQueryError, Vector[VectorHit]] = {
      calls += 1
      if (throwing) throw new IllegalStateException("vector store exploded")
      Left(error.getOrElse(VectorQueryError.InvalidQuery("refused")))
    }
  }

  /** An embedding port with the configured model version whose every call fails. */
  final class FailingEmbedder(version: String, dims: Int) extends EmbeddingPort {
    var calls = 0
    def modelVersion: String = version
    def dimensions: Int = dims
    def embed(input: String): Either[StorageError, EmbeddingResult] = {
      calls += 1
      Left(StorageError.Transient("embed", "throttled"))
    }
  }

  val WanliId =
    "researcher-identity:v1:97e3c2e33ecb466fd85c4dab9d0638e26510ad64194ccfc6ea766f8b5415d7dc"
}
