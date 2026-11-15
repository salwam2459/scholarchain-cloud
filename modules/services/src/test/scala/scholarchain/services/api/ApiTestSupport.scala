package scholarchain.services.api

import java.time.Clock
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

import com.typesafe.config.ConfigFactory

import scholarchain.core.*
import scholarchain.services.api.http.{ApiRequest, ApiResponse, IdGenerator}
import scholarchain.services.api.jobs.EvidenceBundleAnswers
import scholarchain.services.api.query.{QueryWorkflow, WorkflowOutcome}
import scholarchain.storage.config.{DynamoDbLimits, DynamoDbTableNames, EvidenceLookupSettings}
import scholarchain.storage.items.{
  ConditionalItemWriter,
  EvidenceBundleTable,
  EvidenceLookup,
  InMemoryQueryAudits,
  QueryAuditTable,
  QuerySessionTable,
  Tables
}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{Jitter, Retrier, RetryPolicy, Sleeper}

/**
 * An in-process [[ItemStore]] with DynamoDB conditional-write semantics (no AWS). Thread-safe:
 * workflow runs write from worker threads while tests read. Every call is recorded by name.
 */
final class MemoryItemStore(schemas: Map[String, KeySchema]) extends ItemStore {
  private val tables = mutable.Map.empty[String, mutable.TreeMap[(String, String), Item]]
  val calls: mutable.Buffer[String] = mutable.Buffer.empty
  @volatile var failReads: Option[StorageError] = None

  private def table(t: String) = tables.getOrElseUpdate(t, mutable.TreeMap.empty)

  def callCount(name: String): Int = synchronized(calls.count(_ == name))

  def get(t: String, key: ItemKey): Either[StorageError, Option[Item]] = synchronized {
    calls += "GetItem"
    failReads match {
      case Some(e) => Left(e)
      case None    => Right(tables.get(t).flatMap(_.get((key.partitionValue, key.sortValue))))
    }
  }

  def putIf(t: String, item: Item, condition: Condition): Either[StorageError, Unit] =
    synchronized {
      calls += "PutItem"
      schemas.get(t).flatMap(ItemKey.of(_, item)) match {
        case None => Left(StorageError.Permanent("PutItem", s"no table or key: $t"))
        case Some(k) =>
          val existing = table(t).get((k.partitionValue, k.sortValue))
          if (!Condition.holds(condition, existing))
            Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailedException"))
          else { table(t)((k.partitionValue, k.sortValue)) = item; Right(()) }
      }
    }

  def updateIf(
      t: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] = synchronized {
    calls += "UpdateItem"
    val k = (key.partitionValue, key.sortValue)
    val existing = table(t).get(k)
    if (!Condition.holds(condition, existing))
      Left(StorageError.PreconditionFailed("UpdateItem", "ConditionalCheckFailedException"))
    else { table(t)(k) = existing.getOrElse(Item(key.attributes)) ++ set; Right(()) }
  }

  def batchPut(t: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    Left(StorageError.Permanent("BatchWriteItem", "not used by the API"))

  def query(
      t: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] = synchronized {
    calls += "Query"
    failReads match {
      case Some(e) => Left(e)
      case None =>
        val all = tables.get(t).map(_.toVector).getOrElse(Vector.empty).collect {
          case ((p, s), i) if p == partitionValue && sortPrefix.forall(s.startsWith) => i
        }
        Right(ItemPage(all.take(limit), None))
    }
  }
}

/** Deterministic identifiers: `q-<n>`, `s-<n>`, `req-<n>`, and 32-hex trace IDs. */
final class SequentialIds extends IdGenerator {
  private val q = new AtomicInteger()
  private val s = new AtomicInteger()
  private val r = new AtomicInteger()
  private val t = new AtomicInteger()
  def requestId(): String = s"req-${r.incrementAndGet()}"
  def traceId(): String = f"${t.incrementAndGet()}%032x"
  def queryId(): String = s"q-${q.incrementAndGet()}"
  def sessionId(): String = s"s-${s.incrementAndGet()}"
}

/** Valid core evidence for a query: one stored METRIC item, its bundle, and a cited answer. */
object EvidenceFixtures {
  val RunIdValue = "run:v1:9f597a61ec0bfad9a36dab74e2959242296d015053d8ff13891fd92a437c9b31"
  val Window: TimeWindow = TimeWindow(2020, 2026)

  val ResearcherIdValue: String =
    ResearcherId
      .identity("er-v1+spark-identity-cluster-v1", "hub")
      .fold(e => throw new AssertionError(e), identity)

  def provenance(record: String, producer: String): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.Dblp,
      record,
      "dblp-2026-01",
      RunIdValue,
      producer,
      Some("collaboration-metrics-v1"),
      Vector.empty
    )

  def metricItem(value: String): EvidenceItem = {
    val draft = EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      "",
      EvidenceType.Metric,
      ResearcherIdValue,
      None,
      s"neptune://metric?metric=DISTINCT_COAUTHOR_COUNT&window=2020-2026&metricVersion=metric-v1",
      None,
      None,
      Some(CollaborationMetric.DistinctCoauthorCount),
      Some(value),
      Some(Window),
      None,
      None,
      1.0,
      None,
      None,
      provenance("hub", "spark.collaboration-metrics")
    )
    draft.copy(evidenceId =
      EvidenceId.ofItem(draft).fold(e => throw new AssertionError(e), identity)
    )
  }

  def bundle(queryId: String): EvidenceBundle = {
    val item = metricItem("4")
    val id = EvidenceBundleId
      .of(queryId, Vector(item.evidenceId))
      .fold(e => throw new AssertionError(e), identity)
    val b = EvidenceBundle(
      SchemaVersions.EvidenceBundle.current,
      id,
      queryId,
      Vector(item),
      truncated = false,
      provenance(queryId, "rag.evidence-builder").copy(sourceDataset = SourceType.ScholarChain)
    )
    Wire.validate(b).fold(e => throw new AssertionError(e.mkString("; ")), identity)
  }

  def answer(b: EvidenceBundle, summary: String): AnswerResponse = {
    val claim = AnswerClaim(
      SchemaVersions.AnswerClaim.current,
      "c1",
      "Hub Researcher has stored DISTINCT_COAUTHOR_COUNT 4 in 2020-2026.",
      Vector(b.items.head.evidenceId),
      VerificationStatus.Verified,
      None
    )
    val a = AnswerResponse(
      SchemaVersions.AnswerResponse.current,
      b.queryId,
      summary,
      Vector(claim),
      b.bundleId,
      VerificationStatus.Verified,
      Vector("answer-synthesis-prompt-v1"),
      Vector("fake:answer-v1")
    )
    Wire.validate(a).fold(e => throw new AssertionError(e.mkString("; ")), identity)
  }
}

/**
 * A scripted Graph-RAG workflow. `Answer` assembles a valid bundle and answer and, when `persist`
 * is set, stores them in the EvidenceBundle table the way the rag audit stage does; `Abstain`
 * returns an abstention without a bundle; `Fail` throws; any behavior waits on `gate` first.
 */
final class FakeWorkflow(
    bundles: EvidenceBundleTable,
    audits: Option[QueryAuditPort] = None
) extends QueryWorkflow {
  import FakeWorkflow.*

  /** Records the audit the way the rag audit stage does (always last); it must be stored. */
  private def audit(a: QueryAudit): Unit =
    audits.foreach(p =>
      assert(p.record(a).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]), s"audit refused")
    )

  val calls = new AtomicInteger()
  val questions: mutable.Buffer[(String, String, String)] = mutable.Buffer.empty
  @volatile var behavior: Behavior = Answer
  @volatile var persist: Boolean = true
  @volatile var gate: Option[CountDownLatch] = None
  @volatile var readiness: Either[String, Unit] = Right(())
  override def ready(): Either[String, Unit] = readiness
  val started = new java.util.concurrent.Semaphore(0)

  def block(): CountDownLatch = { val l = new CountDownLatch(1); gate = Some(l); l }

  def run(sessionId: String, queryId: String, question: String): WorkflowOutcome = {
    calls.incrementAndGet()
    questions.synchronized(questions += ((sessionId, queryId, question)))
    started.release()
    gate.foreach(_.await(30, TimeUnit.SECONDS))
    behavior match {
      case Answer =>
        val b = EvidenceFixtures.bundle(queryId)
        val a = EvidenceFixtures.answer(b, StoredSummary)
        if (persist) {
          assert(
            bundles
              .put(b, _ => ())
              .isInstanceOf[scholarchain.storage.items.ItemWriteOutcome.Created]
          )
          bundles.attachAnswer(a, _ => ())
        }
        audit(AuditFixtures.answered(sessionId, question, b, a))
        WorkflowOutcome(
          queryId,
          a.summary,
          Some(a.copy(summary = if (persist) a.summary else WorkflowOnlySummary)),
          abstained = false,
          Vector.empty,
          Stages,
          auditStored = persist,
          auditFailureCode = if (persist) None else Some("AUDIT_STORE_FAILED")
        )
      case Abstain =>
        audit(AuditFixtures.abstained(sessionId, queryId, question))
        WorkflowOutcome(
          queryId,
          "The question cannot be answered: no evidence was found for the question.",
          None,
          abstained = true,
          Vector("EVIDENCE_EMPTY"),
          Vector("query-planner", "researcher-resolver", "evidence-builder"),
          auditStored = true,
          auditFailureCode = None
        )
      case Fail => throw new IllegalStateException("store endpoint example.internal refused")
    }
  }
}

object FakeWorkflow {
  sealed trait Behavior
  case object Answer extends Behavior
  case object Abstain extends Behavior
  case object Fail extends Behavior

  val StoredSummary = "Hub Researcher has 4 distinct coauthors in 2020-2026."
  val WorkflowOnlySummary = "unstored workflow answer"
  val Stages: Vector[String] = Vector(
    "query-planner",
    "researcher-resolver",
    "collaboration-metrics",
    "evidence-builder",
    "answer-synthesis",
    "claim-verification"
  )
}

/** A composed API over fakes, with request helpers. */
final class TestApi(
    overrides: String = "",
    guard: Option[DownstreamGuard] = None,
    realPipeline: Boolean = false,
    registry: Option[JobRegistry] = None,
    val ids: IdGenerator = new SequentialIds,
    val clock: Clock = Clock.systemUTC()
) extends AutoCloseable {
  import ApiTestSupport.*

  val store = new MemoryItemStore(
    Map("EvidenceBundle" -> Tables.EvidenceBundle.keys, "QuerySession" -> Tables.QuerySession.keys)
  )
  val writer = new ConditionalItemWriter(
    store,
    new Retrier(
      RetryPolicy(3, 1L, 2L),
      new Sleeper { def sleep(m: Long): Unit = () },
      new Jitter { def draw(c: Long): Long = 0L }
    ),
    Limits
  )
  val bundles = new EvidenceBundleTable(store, "EvidenceBundle", writer, Limits)
  val audits = new InMemoryQueryAudits(
    QueryAuditTable.limitsOf(Limits),
    AuditFixtures.Bounds,
    Clock.systemUTC()
  )
  val auditLookup = new ScriptedAudits(audits)
  val storedBundles = new ScriptedBundles(new EvidenceBundleAnswers(bundles))
  val workflow = new FakeWorkflow(bundles, Some(audits))
  val sessions = new QuerySessionTable(store, "QuerySession", writer, Limits, Clock.systemUTC())

  /** The workflow the API runs: the scripted fake, or the real rag pipeline over fixtures. */
  val activeWorkflow: QueryWorkflow =
    if (realPipeline) LifecycleFixtures.pipeline(sessions, bundles, audits) else workflow

  /** A given (shared) registry stands for the durable one; none opts in to the in-process one. */
  val (settings, key) =
    loadSettings(
      (if (registry.isDefined) s"${JobRegistryMode.Key} = \"durable\"\n" else "") + overrides
    )

  val evidenceLookup = EvidenceLookup.fromSettings(
    store,
    "EvidenceBundle",
    EvidenceLookupSettings(maxCitations = 5, timeoutMillis = 5000L, 2, 8),
    Limits.queryPageLimit,
    new Retrier(
      RetryPolicy(3, 1L, 2L),
      new Sleeper { def sleep(m: Long): Unit = () },
      new Jitter { def draw(c: Long): Long = 0L }
    )
  )
  val graph = new ScriptedGraph(
    if (realPipeline) LifecycleFixtures.exploration else GraphFixtures.exploration()
  )
  val app: ApiApplication = ApiApplication
    .build(
      settings,
      key,
      ApiPorts(
        activeWorkflow,
        new EvidenceBundleAnswers(bundles),
        storedBundles,
        evidenceLookup,
        graph,
        auditLookup,
        registry
      ),
      ids,
      clock,
      () => System.nanoTime(),
      guard
    )
    .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def post(
      body: String,
      headers: Seq[(String, String)] = Seq("Content-Type" -> "application/json"),
      auth: Boolean = true
  ): ApiResponse =
    app.handle(ApiRequest("POST", "/v1/query", withAuth(headers, auth), body))

  def get(
      path: String,
      headers: Seq[(String, String)] = Seq.empty,
      auth: Boolean = true
  ): ApiResponse =
    app.handle(ApiRequest("GET", path, withAuth(headers, auth), ""))

  private def withAuth(h: Seq[(String, String)], auth: Boolean) =
    if (auth) h :+ ("X-Api-Key" -> TestKey) else h

  /** Polls the job until it is terminal (bounded). */
  def awaitTerminal(jobId: String): ujson.Value = {
    val end = System.nanoTime() + 10000000000L
    var last = ujson.read(get(s"/v1/jobs/$jobId").body)
    while (!Set("SUCCEEDED", "FAILED").contains(last("state").str) && System.nanoTime() < end) {
      Thread.sleep(10)
      last = ujson.read(get(s"/v1/jobs/$jobId").body)
    }
    last
  }

  def close(): Unit = { app.close(); evidenceLookup.close() }
}

object ApiTestSupport {

  /** A dummy test key (an approved local placeholder, not a credential). */
  val TestKey = "dummy-test-api-key-0000000000000000"
  val KeyEnvVar = "SCHOLARCHAIN_API_KEY"

  val TableNames: DynamoDbTableNames =
    DynamoDbTableNames(
      "RunLedger",
      "EntityLinkCache",
      "QuerySession",
      "EvidenceBundle",
      "ArtifactRegistry"
    )
  val Limits: DynamoDbLimits =
    DynamoDbLimits(TableNames, 3600L, 400000, 2048, 1024, 25, 16000000L, 100, 50, 1000000L)

  /**
   * Test resilience: millisecond backoff, and a breaker threshold high enough that the feature
   * tests that inject failures do not open circuits (the resilience tests set their own).
   */
  val FastResilience: String =
    scholarchain.services.api.resilience.ResilienceSettings.Dependencies
      .map { case (d, isolated) =>
        val base = s"scholarchain.api.resilience.$d"
        (Vector(s"$base.failure-threshold = 1000") ++
          (if (isolated)
             Vector(s"$base.base-backoff-millis = 1", s"$base.max-backoff-millis = 2")
           else Vector.empty)).mkString("\n")
      }
      .mkString("\n")

  /**
   * The example file with the deployment values a test sets, including the explicit opt-in to the
   * single-process registry (a test that passes a registry sets `durable` in its overrides).
   */
  def configText(overrides: String): String =
    s"""include classpath("scholarchain/services/api-example.conf")
       |scholarchain.api.jobs.registry-mode = "in-process-local"
       |scholarchain.api.server.host = "127.0.0.1"
       |scholarchain.api.server.port = 0
       |scholarchain.api.query.sync-timeout-millis = 5000
       |scholarchain.api.query.async-timeout-millis = 10000
       |scholarchain.api.graph.default-window = "2020-2026"
       |$FastResilience
       |$overrides
       |""".stripMargin

  def loadSettings(
      overrides: String = "",
      env: Map[String, String] = Map(KeyEnvVar -> TestKey)
  ): (ApiSettings, ApiKey) =
    ApiSettings
      .fromConfig(ConfigFactory.parseString(configText(overrides)).resolve(), env)
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def json(r: ApiResponse): ujson.Value = ujson.read(r.body)

  /** The synchronous deadline of the warm-up query only (the tests keep their own deadlines). */
  val WarmUpSyncTimeoutMillis = 120000L

  /**
   * One synchronous query through the API over the real rag pipeline, once per test JVM, under a
   * generous deadline and before any test measures a deadline. The first run in a cold JVM loads
   * and links the classes of the rag pipeline, the API, and the in-memory stores; with test classes
   * read from directories on a slow filesystem (WSL's `/mnt/c`, 9p) that alone took more than the
   * tests' 5 s synchronous deadline, so the first real-pipeline SYNC query of a run answered 504
   * TIMEOUT (a correct answer to a cold JVM, not a defect). The warm-up must answer 200: a broken
   * pipeline fails here, loudly, rather than being hidden. The lazy val makes concurrent suites
   * wait for one warm-up instead of loading the same classes in parallel under their deadlines.
   */
  private lazy val warmedUp: Unit = {
    val api = new TestApi(
      s"scholarchain.api.query.sync-timeout-millis = $WarmUpSyncTimeoutMillis",
      realPipeline = true
    )
    try {
      val r = api.post(s"""{"question": ${ujson.write(LifecycleFixtures.Question)}}""")
      if (r.status != 200) throw new AssertionError(s"warm-up query: ${r.status} ${r.body}")
      api.get("/readyz", auth = false)
      ()
    } finally api.close()
  }

  /** Runs the once-per-JVM warm-up (see [[warmedUp]]); later calls return at once. */
  def warmUp(): Unit = warmedUp

  def withApi[A](
      overrides: String = "",
      guard: Option[DownstreamGuard] = None,
      realPipeline: Boolean = false
  )(f: TestApi => A): A = {
    if (realPipeline) warmUp()
    val api = new TestApi(overrides, guard, realPipeline)
    try f(api)
    finally api.close()
  }
}
