package scholarchain.tests.adversarial.api

import java.time.Clock

import com.typesafe.config.ConfigFactory

import scholarchain.core.*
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
import scholarchain.services.api.http.ApiResponse
import scholarchain.services.api.jobs.EvidenceBundleAnswers
import scholarchain.services.api.query.PipelineQueryWorkflow
import scholarchain.storage.config.{DynamoDbLimits, DynamoDbTableNames}
import scholarchain.storage.items.*
import scholarchain.storage.ports.*
import scholarchain.storage.serving.{CollaborationSnapshot, InMemoryCollaborationReads}
import scholarchain.tests.storage.{FakeItemStore, StorageKit}

/**
 * The real rag `CollaborationAnswerPipeline` over a bounded synthetic graph (one researcher, "Adv
 * Hub", with three coauthors in 2020-2026), built only from main-scope classes: rag's deterministic
 * FakePlannerModel and FakeAnswerModel, storage's in-memory collaboration reads and query audits,
 * and storage's EvidenceBundle and QuerySession tables over the contract suite's FakeItemStore.
 * Synthetic data only; owner: test-engineer.
 */
object PipelineKit {
  val Window = "2020-2026"
  val TW: TimeWindow = TimeWindow(2020, 2026)
  val RunIdValue = "run:v1:6b1e0c7d4c1f4b2a9e8d7c6b5a49382716051f2e3d4c5b6a79881726354a5b6c"
  val Snapshot = "adv-dblp-2026-01"
  val Bounds: RuntimeBounds = RuntimeBounds(4, 50, 20, 100, 3, 200000)
  val Question = "Who are the coauthors of \"Adv Hub\"?"

  val TableNames: DynamoDbTableNames =
    DynamoDbTableNames(
      "advp-RunLedger",
      "advp-EntityLinkCache",
      "advp-QuerySession",
      "advp-EvidenceBundle",
      "advp-ArtifactRegistry"
    )
  val Limits: DynamoDbLimits =
    DynamoDbLimits(TableNames, 3600L, 400000, 2048, 1024, 25, 16000000L, 100, 50, 1000000L)

  private def ok[A](e: Either[String, A]): A = e.fold(m => throw new AssertionError(m), identity)
  def rid(a: String): String = ok(ResearcherId.identity("adv-er-v1", a))
  private def derive(ns: String, parts: String*): String = ok(StableId.derive(ns, parts.toVector))

  val People: Vector[(String, String)] =
    Vector("hub" -> "Adv Hub", "c1" -> "Cora One", "c2" -> "Cora Two", "c3" -> "Cora Three")
  val Hub: String = rid("hub")
  val Work: String = ok(WorkId.of(WorkIdNamespace.DblpKey, "conf/adv/hub-2021"))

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

  def identityOf(anchor: String, name: String): ResearcherIdentity = ResearcherIdentity(
    researcherId = rid(anchor),
    nameKey = TextNormalization.normalizeName(name),
    displayName = name,
    externalIds = BoundedList(Vector.empty, 0, truncated = false),
    identityConfidence = 1.0,
    resolutionStatus = IdentityResolutionStatus.Singleton,
    reasonCodes = BoundedList(Vector("NO_MATCH_CANDIDATE"), 1, truncated = false),
    mentionCount = 3L,
    affiliationInstitutions = BoundedList(Vector.empty, 0, truncated = false),
    affiliationInstitutionsUnnamedCount = 0,
    affiliationRawStrings = BoundedList(Vector.empty, 0, truncated = false),
    affiliationMentionCount = 0L,
    identityPolicyVersion = "adv-er-v1",
    identitySchemaVersion = "spark-researcher-identity-v2",
    propertiesWindow = Window,
    provenance = prov(anchor, "spark.collaboration-identity")
  )

  val Identities: Vector[ResearcherIdentity] = People.map { case (a, n) => identityOf(a, n) }

  def edge(a: String, b: String, n: Long): scholarchain.storage.ports.CoauthorEdge = {
    val coauthor = derive(IdNamespace.CoauthorEdge, rid(a), rid(b), Window)
    scholarchain.storage.ports.CoauthorEdge(
      derive(IdNamespace.GraphEdge, rid(a), rid(b), Window),
      coauthor,
      rid(a),
      rid(b),
      Window,
      n,
      2021,
      2025,
      GraphProvenance(
        RunIdValue,
        Snapshot,
        "coauthor-policy-v1",
        coauthor,
        Some("coauthor-edge-support")
      )
    )
  }

  private def stats(anchor: String, coauthors: Long) =
    CollaborationStats(
      rid(anchor),
      Window,
      "metric-v1",
      publicationCount = 5L,
      distinctCoauthorCount = coauthors,
      totalCoauthorOccurrences = 6L,
      averageCoauthorsPerPaper = 2.0,
      maximumCoauthorsOnOnePaper = 3L,
      weightedDegree = 6.0,
      maximumCoauthorsWorkIds = BoundedList(Vector(Work), 1, truncated = false),
      source = ServingSource(
        "researcher-collaboration-stats-flat",
        Some("spark-collaboration-stats-v1"),
        prov(anchor, "spark.collaboration-stats")
      )
    )

  val Facts: CollaborationSnapshot = CollaborationSnapshot(
    loadedWindows = Vector(Window),
    metrics = People.map { case (a, _) =>
      scholarchain.storage.ports.ResearcherMetrics(
        rid(a),
        Window,
        Some(stats(a, if (a == "hub") 3L else 1L)),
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
    coauthorEdges =
      Vector("c1" -> 3L, "c2" -> 2L, "c3" -> 1L).map { case (a, n) => edge("hub", a, n) },
    researcherNames = People.map { case (a, n) => rid(a) -> n }.toMap,
    support = Vector.empty
  )

  val ReadLimits: CollaborationReadLimits = CollaborationReadLimits(50, 10, 4, 100, 5, 512)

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
       |    snapshot = "adv-serving-2026-11"
       |    max-store-attempts = 2
       |  }
       |}
       |""".stripMargin

  def agentsEither(text: String = AgentsConfig): Either[Vector[String], AgentSettings] =
    AgentSettings.fromConfig(ConfigFactory.parseString(text).resolve(), Bounds, Vector(TW))

  lazy val Agents: AgentSettings =
    agentsEither().fold(e => throw new AssertionError(e.mkString("; ")), identity)

  final class IdentityReads(all: Vector[ResearcherIdentity]) extends GraphReadPort {
    def researcherCandidatesByName(nameKey: String, limit: Int) =
      Right(ResearcherCandidates.select(nameKey, limit, all))
    def read(templateId: String, parameters: Map[String, QueryParam]) =
      Right(Vector.empty[ujson.Obj])
  }

  private object NoSemantic extends EmbeddingPort with VectorQueryPort with TextReader {
    val modelVersion = "local-hashing:none"
    val dimensions = 8
    def embed(input: String): Either[StorageError, EmbeddingResult] =
      Left(StorageError.Permanent("embed", "no semantic index in this fixture"))
    def query(index: String, vector: Vector[Float], topK: Int, filter: Option[MetadataCondition]) =
      Right(Vector.empty[VectorHit])
    def read(ref: TextReference, maxBytes: Long): Either[String, Option[Array[Byte]]] = Right(None)
  }

  /** The tables and audit store the pipeline persists into, over one fake item store. */
  final class Stores(clock: Clock = Clock.systemUTC()) {
    val store = new FakeItemStore(
      Map(
        TableNames.querySession -> Tables.QuerySession.keys,
        TableNames.evidenceBundle -> Tables.EvidenceBundle.keys
      )
    )
    val writer = new ConditionalItemWriter(store, StorageKit.retrier(), Limits)
    val sessions = new QuerySessionTable(store, TableNames.querySession, writer, Limits, clock)
    val bundles = new EvidenceBundleTable(store, TableNames.evidenceBundle, writer, Limits)
    val audits = new InMemoryQueryAudits(QueryAuditTable.limitsOf(Limits), Bounds, clock)

    /** Everything persisted, as text (items of both tables and every stored audit). */
    def bundleItems: Vector[Item] = store.items(TableNames.evidenceBundle)
    def sessionItems: Vector[Item] = store.items(TableNames.querySession)
  }

  // ------------------------------------------------------------------ API over the real pipeline

  /**
   * The outer bound of the one-time warm-up query. It guards against a hang only and is never an
   * asserted latency: the warm-up exists to pay class loading outside every asserted deadline.
   */
  val WarmUpSyncTimeoutMillis = 300000L

  /**
   * Phase 13 (WO-13-09). The first query over the real pipeline loads the rag, storage, and
   * services query-path classes on the query-worker thread. In WSL with the repository on `/mnt/c`
   * that cold start took longer than ApiKit's 5000 ms `sync-timeout-millis` (observed 504 TIMEOUT
   * after 10587 ms), so the first SYNC query of a suite run in isolation answered 504 while the
   * same scenario answers 200 warm. This runs the exact route sequence of the pipeline suites once
   * (keyed SYNC POST, keyed replay, explain) under a hang-guard deadline, on throwaway stores,
   * before any suite builds its measured API. Every suite assertion, including the 5000 ms
   * deadline, is kept. A real defect on this path still fails here, with the status and body in the
   * message. Returns the warm-up's duration in milliseconds.
   */
  lazy val warmedUpMillis: Long = {
    val t0 = System.nanoTime()
    val s = new Stores()
    val api = newApi(s, s"scholarchain.api.query.sync-timeout-millis = $WarmUpSyncTimeoutMillis")
    try {
      val body = s"""{"question": ${ujson.write(ujson.Str(Question))}, "mode": "SYNC"}"""
      val first = api.postKeyed(body, "adv-warm-up")
      val queryId = answeredQueryId(first, "warm-up query")
      val replay = api.postKeyed(body, "adv-warm-up")
      if (replay.status != 200)
        throw new AssertionError(s"warm-up replay: ${replay.status} ${replay.body}")
      val explain = api.get(s"/v1/explain/$queryId")
      if (explain.status != 200)
        throw new AssertionError(s"warm-up explain: ${explain.status} ${explain.body}")
    } finally api.close()
    (System.nanoTime() - t0) / 1000000L
  }

  private def newApi(s: Stores, overrides: String): ApiKit.Api =
    new ApiKit.Api(
      overrides,
      workflowOverride = Some(new PipelineQueryWorkflow(pipeline(s))),
      storedOverride = Some(new EvidenceBundleAnswers(s.bundles)),
      auditsOverride = Some(s.audits)
    )

  /**
   * The ApiKit composition with the real pipeline as its workflow, the stores' bundles as stored
   * answers, and the stores' audits as the explain source, under ApiKit's deadlines (5000 ms SYNC)
   * unless `overrides` changes them. The shared warm-up runs first, once per JVM.
   */
  def pipelineApi(s: Stores, overrides: String = ""): ApiKit.Api = {
    if (warmedUpMillis < 0L) throw new AssertionError("warm-up did not run")
    newApi(s, overrides)
  }

  /**
   * The `queryId` of a 200 ANSWERED query response. Any other answer (for example a 504 TIMEOUT)
   * fails with its status, error code, and body, never with a missing-key exception.
   */
  def answeredQueryId(r: ApiResponse, what: String): String = {
    val parsed = scala.util.Try(ujson.read(r.body)).toOption
    val status = parsed.flatMap(_.objOpt).flatMap(_.get("status")).flatMap(_.strOpt)
    val code = parsed
      .flatMap(_.objOpt)
      .flatMap(_.get("error"))
      .flatMap(_.objOpt)
      .flatMap(_.get("code"))
      .flatMap(_.strOpt)
    if (r.status != 200 || !status.contains("ANSWERED"))
      throw new AssertionError(
        s"$what: expected 200 ANSWERED, got ${r.status}" + code.fold("")(c => s" $c") +
          status.fold("")(st => s" $st") + s": ${r.body}"
      )
    parsed.flatMap(_.objOpt).flatMap(_.get("queryId")).flatMap(_.strOpt) match {
      case Some(id) => id
      case None => throw new AssertionError(s"$what: a 200 ANSWERED body has no queryId: ${r.body}")
    }
  }

  def pipeline(s: Stores): CollaborationAnswerPipeline = {
    val a = Agents
    val reads = new InMemoryCollaborationReads(Facts, ReadLimits)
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
      a.semantic
    )
    new CollaborationAnswerPipeline(
      QueryPlannerAgent
        .load(a.planner, new FakePlannerModel())
        .fold(e => throw new AssertionError(e.mkString("; ")), identity),
      new ResearcherResolverAgent(new IdentityReads(Identities), a.resolver),
      new CollaborationMetricsAgent(reads, a.graph),
      new PathFinderAgent(reads, a.graph),
      new CommunityAnalystAgent(reads, a.graph),
      semantic,
      new EvidenceBuilderAgent(a.evidence, Bounds),
      AnswerSynthesisAgent
        .load(a.synthesis, new FakeAnswerModel())
        .fold(e => throw new AssertionError(e.mkString("; ")), identity),
      new ClaimVerificationAgent(a.verification),
      new AuditStage(s.sessions, s.bundles, s.audits, a.audit, Bounds),
      () => System.nanoTime()
    )
  }
}
