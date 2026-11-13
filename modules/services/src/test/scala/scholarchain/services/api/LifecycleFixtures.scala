package scholarchain.services.api

import java.time.Clock

import com.typesafe.config.ConfigFactory

import scholarchain.core.{Provenance, SchemaVersions, SourceType, TimeWindow}
import scholarchain.core.config.RuntimeBounds
import scholarchain.core.normalization.TextNormalization
import scholarchain.rag.{ContextSettings, EmbeddingSettings}
import scholarchain.rag.agents.AgentSettings
import scholarchain.rag.answer.{AnswerSynthesisAgent, ClaimVerificationAgent, FakeAnswerModel}
import scholarchain.rag.audit.AuditStage
import scholarchain.rag.context.TextReader
import scholarchain.rag.embedding.EmbeddingProvider
import scholarchain.rag.evidence.EvidenceBuilderAgent
import scholarchain.rag.graph.{CollaborationMetricsAgent, CommunityAnalystAgent, PathFinderAgent}
import scholarchain.rag.pipeline.CollaborationAnswerPipeline
import scholarchain.rag.planner.{FakePlannerModel, QueryPlannerAgent}
import scholarchain.rag.resolver.ResearcherResolverAgent
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.rag.semantic.SemanticContextAgent
import scholarchain.services.api.query.PipelineQueryWorkflow
import scholarchain.storage.ports.*
import scholarchain.storage.serving.{CollaborationSnapshot, InMemoryCollaborationReads}

/**
 * The real rag Graph-RAG workflow (`CollaborationAnswerPipeline`) over bounded fixtures, built only
 * from main-scope classes: rag's deterministic FakePlannerModel and FakeAnswerModel, storage's
 * in-memory collaboration reads and query audits, and the API's in-memory tables. The graph is one
 * researcher ("Hub Researcher") with four coauthors in window 2020-2026.
 */
object LifecycleFixtures {
  val Window = "2020-2026"
  val TW: TimeWindow = TimeWindow(2020, 2026)
  val RunIdValue: String = EvidenceFixtures.RunIdValue
  val Snapshot = "dblp-2026-01"
  val Question = "Who are the coauthors of \"Hub Researcher\"?"

  val Bounds: RuntimeBounds = RuntimeBounds(4, 50, 20, 100, 3, 200000)

  private def rid(a: String) = GraphFixtures.rid(a)
  val People: Vector[(String, String)] = Vector(
    "hub" -> "Hub Researcher",
    "a1" -> "Ada One",
    "a2" -> "Ada Two",
    "a3" -> "Ada Three",
    "a4" -> "Ada Four"
  )
  val Hub: String = rid("hub")
  val Coauthors: Vector[String] = Vector("a1", "a2", "a3", "a4").map(rid)

  private def prov(record: String, producer: String) =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.Dblp,
      record,
      Snapshot,
      RunIdValue,
      producer,
      Some("metric-v1"),
      Vector.empty
    )

  def identityOf(anchor: String, name: String): ResearcherIdentity =
    GraphFixtures.HubIdentity.copy(
      researcherId = rid(anchor),
      nameKey = TextNormalization.normalizeName(name),
      displayName = name,
      resolutionStatus = IdentityResolutionStatus.Singleton,
      provenance = prov(anchor, "spark.collaboration-identity")
    )

  val Identities: Vector[ResearcherIdentity] = People.map { case (a, n) => identityOf(a, n) }

  private def stats(anchor: String, coauthors: Long) =
    CollaborationStats(
      rid(anchor),
      Window,
      "metric-v1",
      publicationCount = 6L,
      distinctCoauthorCount = coauthors,
      totalCoauthorOccurrences = 8L,
      averageCoauthorsPerPaper = 2.0,
      maximumCoauthorsOnOnePaper = 3L,
      weightedDegree = 8.0,
      maximumCoauthorsWorkIds = BoundedList(Vector(GraphFixtures.Work), 1, truncated = false),
      source = ServingSource(
        "researcher-collaboration-stats-flat",
        Some("spark-collaboration-stats-v1"),
        prov(anchor, "spark.collaboration-stats")
      )
    )

  val Edges: Vector[scholarchain.storage.ports.CoauthorEdge] =
    Vector("a1" -> 3L, "a2" -> 2L, "a3" -> 2L, "a4" -> 1L).map { case (a, n) =>
      GraphFixtures.edge("hub", a, n)
    }

  val CollaborationFacts: CollaborationSnapshot = CollaborationSnapshot(
    loadedWindows = Vector(Window),
    metrics = People.map { case (a, _) =>
      scholarchain.storage.ports.ResearcherMetrics(
        rid(a),
        Window,
        Some(stats(a, if (a == "hub") 4L else 1L)),
        None,
        None,
        None,
        None
      )
    },
    rankings = Vector.empty,
    communities = Vector.empty,
    components = Vector.empty,
    crossEdges = Vector.empty,
    coauthorEdges = Edges,
    researcherNames = People.map { case (a, n) => rid(a) -> n }.toMap,
    support = Vector.empty
  )

  val ReadLimits: CollaborationReadLimits = CollaborationReadLimits(50, 10, 4, 100, 5, 512)

  /** The `scholarchain.rag.agents` section (rag's configuration schema, test values). */
  val AgentsConfig: String =
    s"""scholarchain.rag.agents {
       |  settings-version = 1
       |  planner {
       |    prompt-resource = "scholarchain/rag/prompts/query-planner-prompt-v1.txt"
       |    prompt-version = "query-planner-prompt-v1"
       |    max-retries = 2
       |    max-question-chars = 600
       |    max-prompt-tokens = 2600
       |    max-output-tokens = 500
       |    max-response-chars = 4000
       |    bytes-per-token = 3
       |    max-intents = 5
       |    max-names = 4
       |    max-name-chars = 80
       |    max-name-tokens = 6
       |    max-filter-values = 4
       |    max-filter-value-chars = 80
       |    max-comparison-windows = 4
       |    limits { graph-limit = 10, vector-limit = 5, max-path-depth = 3, max-evidence-items = 40 }
       |  }
       |  resolver {
       |    max-candidates = 5
       |    min-identity-confidence = 0.9
       |    non-blocking-reason-codes = ["NO_MATCH_CANDIDATE", "NO_ACCEPTED_DECISION", "HAS_REJECTED_DECISION", "INVALID_ORCID_IGNORED"]
       |    accepted-identity-schema-versions = ["spark-researcher-identity-v2"]
       |    coauthor-context-limit = 3
       |    max-name-key-bytes = 256
       |  }
       |  graph {
       |    default-window = "$Window"
       |    max-store-reads = 60
       |    max-researchers-per-read = 4
       |    max-path-pairs = 3
       |    max-support-reads = 12
       |    max-support-works-per-edge = 3
       |    max-community-members = 5
       |    max-cross-community-edges = 5
       |    max-neighbor-communities = 3
       |  }
       |  semantic { max-vector-queries = 6 }
       |  evidence { max-semantic-items = 5, max-bundle-tokens = 40000, bytes-per-token = 3 }
       |  synthesis {
       |    prompt-resource = "scholarchain/rag/prompts/answer-synthesis-prompt-v1.txt"
       |    prompt-version = "answer-synthesis-prompt-v1"
       |    max-retries = 1
       |    max-prompt-tokens = 60000
       |    max-output-tokens = 4000
       |    max-response-chars = 60000
       |    bytes-per-token = 3
       |    max-claims = 40
       |    max-claim-chars = 1000
       |    max-citations-per-claim = 8
       |    max-assertions-per-claim = 4
       |    max-item-text-chars = 400
       |  }
       |  verification { min-rounded-decimals = 2 }
       |  audit {
       |    run-id = "$RunIdValue"
       |    snapshot = "serving-test-2026-11"
       |    max-store-attempts = 2
       |  }
       |}
       |""".stripMargin

  lazy val Agents: AgentSettings =
    AgentSettings
      .fromConfig(ConfigFactory.parseString(AgentsConfig).resolve(), Bounds, Vector(TW))
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  /** The resolver's identity read: candidates by name key over the fixture identities. */
  final class IdentityReads(all: Vector[ResearcherIdentity]) extends GraphReadPort {
    def researcherCandidatesByName(
        nameKey: String,
        limit: Int
    ): Either[GraphReadError, ResearcherCandidates] =
      Right(ResearcherCandidates.select(nameKey, limit, all))
    def read(
        templateId: String,
        parameters: Map[String, QueryParam]
    ): Either[GraphReadError, Vector[ujson.Obj]] = Right(Vector.empty)
  }

  /** Semantic ports for questions without vector steps (never called by the lifecycle question). */
  private object NoSemantic extends EmbeddingPort with VectorQueryPort with TextReader {
    val modelVersion = "local-hashing:none"
    val dimensions = 8
    def embed(input: String): Either[StorageError, EmbeddingResult] =
      Left(StorageError.Permanent("embed", "no semantic index in this fixture"))
    def query(
        index: String,
        vector: Vector[Float],
        topK: Int,
        filter: Option[MetadataCondition]
    ): Either[VectorQueryError, Vector[VectorHit]] = Right(Vector.empty)
    def read(ref: TextReference, maxBytes: Long): Either[String, Option[Array[Byte]]] = Right(None)
  }

  /** The real pipeline over these fixtures, persisting into the given tables and audit port. */
  def pipeline(
      sessions: scholarchain.storage.items.QuerySessionTable,
      bundles: scholarchain.storage.items.EvidenceBundleTable,
      audits: QueryAuditPort
  ): PipelineQueryWorkflow = {
    val s = Agents
    val reads = new InMemoryCollaborationReads(CollaborationFacts, ReadLimits)
    val semantic = new SemanticContextAgent(
      new SemanticRetriever(
        NoSemantic,
        EmbeddingSettings(
          EmbeddingProvider.LocalHashing,
          "local-hashing",
          8,
          true,
          "us-east-1",
          None,
          1000,
          NoSemantic.modelVersion
        ),
        NoSemantic
      ),
      NoSemantic,
      ContextSettings(5, 2, 2, 4096),
      s.semantic
    )
    new PipelineQueryWorkflow(
      new CollaborationAnswerPipeline(
        QueryPlannerAgent
          .load(s.planner, new FakePlannerModel())
          .fold(e => throw new AssertionError(e.mkString("; ")), identity),
        new ResearcherResolverAgent(new IdentityReads(Identities), s.resolver),
        new CollaborationMetricsAgent(reads, s.graph),
        new PathFinderAgent(reads, s.graph),
        new CommunityAnalystAgent(reads, s.graph),
        semantic,
        new EvidenceBuilderAgent(s.evidence, Bounds),
        AnswerSynthesisAgent
          .load(s.synthesis, new FakeAnswerModel())
          .fold(e => throw new AssertionError(e.mkString("; ")), identity),
        new ClaimVerificationAgent(s.verification),
        new AuditStage(sessions, bundles, audits, s.audit, Bounds),
        () => System.nanoTime()
      )
    )
  }

  /** The graph exploration view of the same facts (researcher nodes of the fixture people). */
  def exploration: GraphExplorationPort = {
    val src = GraphNodeSource(RunIdValue, Snapshot)
    new scholarchain.storage.serving.InMemoryGraphExploration(
      Identities.map(i => ResearcherNodeView(i.researcherId, i.displayName, Some(i), src)),
      CollaborationFacts,
      RunIdValue,
      GraphFixtures.PortLimits
    )
  }

  val clock: Clock = Clock.systemUTC()
}
