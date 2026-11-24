package scholarchain.tests.adversarial.api

import java.time.{Clock, Instant, ZoneId, ZoneOffset}
import java.util.concurrent.{CountDownLatch, Semaphore, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.{Level, LoggerContext}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.typesafe.config.ConfigFactory
import org.slf4j.LoggerFactory

import scholarchain.core.*
import scholarchain.services.api.*
import scholarchain.services.api.http.{ApiRequest, ApiResponse, IdGenerator}
import scholarchain.services.api.jobs.{StoredAnswers, StoredBundles}
import scholarchain.services.api.query.{QueryWorkflow, WorkflowOutcome}
import scholarchain.storage.ports.*

/**
 * Shared harness for the Phase 11 chunk D API suites (owner: test-engineer). It composes the real
 * services `ApiApplication` (routes, auth, parser, idempotency, job runner, production
 * `ResilientGuard`) over scripted in-process ports. Nothing reaches AWS. The API key is a dummy
 * local placeholder, never a credential; every "secret" below is a synthetic canary.
 */
object ApiKit {

  /** Dummy local API key (an approved placeholder, not a credential). */
  val TestKey = "adv-dummy-api-key-0000000000000000000000"
  val KeyEnvVar = "SCHOLARCHAIN_API_KEY"
  val Json: (String, String) = "Content-Type" -> "application/json"

  /** Millisecond backoff, and breakers that do not open during the feature-style cases. */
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

  /** The required job-registry mode key (Phase 11 repair round 3, N5; no default). */
  val RegistryModeKey = "scholarchain.api.jobs.registry-mode"

  /**
   * The services example file with the deployment-specific values a test deployment sets. The
   * example ships `jobs.registry-mode` as `__UNSET__`; the kit opts in to `in-process-local` (one
   * process), and [[Api]] switches to `durable` when it is given a shared registry.
   */
  def configText(overrides: String): String =
    s"""include classpath("scholarchain/services/api-example.conf")
       |$RegistryModeKey = "in-process-local"
       |scholarchain.api.server.host = "127.0.0.1"
       |scholarchain.api.server.port = 0
       |scholarchain.api.query.sync-timeout-millis = 5000
       |scholarchain.api.query.async-timeout-millis = 10000
       |scholarchain.api.graph.default-window = "2020-2026"
       |$FastResilience
       |$overrides
       |""".stripMargin

  def loadEither(
      overrides: String = "",
      env: Map[String, String] = Map(KeyEnvVar -> TestKey)
  ): Either[Vector[String], (ApiSettings, ApiKey)] =
    ApiSettings.fromConfig(ConfigFactory.parseString(configText(overrides)).resolve(), env)

  def load(
      overrides: String = "",
      env: Map[String, String] = Map(KeyEnvVar -> TestKey)
  ): (ApiSettings, ApiKey) =
    loadEither(overrides, env).fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def rid(anchor: String): String =
    ResearcherId
      .identity("adv-identity-v1", anchor)
      .fold(e => throw new AssertionError(e), identity)

  val Hub: String = rid("adv-hub")

  def evidenceIdOf(key: String): String =
    StableId
      .derive(IdNamespace.Evidence, Vector(key))
      .fold(e => throw new AssertionError(e), identity)

  /** Parses the typed error body (`api-error-v1`). */
  def error(r: ApiResponse): ujson.Value = ujson.read(r.body)("error")

  def json(r: ApiResponse): ujson.Value = ujson.read(r.body)

  /** Deterministic identifiers: `q-<n>`, `s-<n>`, `req-<n>`, 32-hex trace IDs. */
  final class SequentialIds extends IdGenerator {
    private val q = new AtomicInteger()
    private val s = new AtomicInteger()
    private val r = new AtomicInteger()
    private val t = new AtomicInteger()
    def requestId(): String = s"req-${r.incrementAndGet()}"
    def traceId(): String = f"${t.incrementAndGet() + 0xabc000}%032x"
    def queryId(): String = s"q-${q.incrementAndGet()}"
    def sessionId(): String = s"s-${s.incrementAndGet()}"
  }

  /**
   * Identifiers of a second service task: `<prefix>-q-<n>`, `<prefix>-s-<n>`, `<prefix>-req-<n>`,
   * so two tasks over one shared job registry never generate the same job ID.
   */
  final class PrefixedIds(prefix: String) extends IdGenerator {
    private val inner = new SequentialIds
    private val n = new AtomicInteger()
    def requestId(): String = s"$prefix-req-${n.incrementAndGet()}"
    def traceId(): String = inner.traceId()
    def queryId(): String = s"$prefix-q-${n.incrementAndGet()}"
    def sessionId(): String = s"$prefix-s-${n.incrementAndGet()}"
  }

  /** An IdGenerator whose query IDs are scripted (to force collisions). */
  final class FixedQueryIds(ids: String*) extends IdGenerator {
    private val inner = new SequentialIds
    private val next = new AtomicInteger()
    def requestId(): String = inner.requestId()
    def traceId(): String = inner.traceId()
    def queryId(): String = ids(math.min(next.getAndIncrement(), ids.size - 1))
    def sessionId(): String = inner.sessionId()
  }

  /** A clock tests move by hand. */
  final class MovableClock(start: Instant) extends Clock {
    private val now = new AtomicReference[Instant](start)
    def advanceSeconds(s: Long): Unit = { now.updateAndGet(_.plusSeconds(s)); () }
    def getZone: ZoneId = ZoneOffset.UTC
    override def withZone(zone: ZoneId): Clock = this
    def instant(): Instant = now.get()
  }

  /**
   * A scripted Graph-RAG workflow. It abstains (no bundle, so job results need no store read),
   * counts its runs, can wait on a gate, can sleep, and can throw with a hostile message.
   */
  final class ScriptedWorkflow extends QueryWorkflow {
    val calls = new AtomicInteger()
    val started = new Semaphore(0)
    val runs = new java.util.concurrent.ConcurrentLinkedQueue[(String, String, String)]()
    @volatile var gate: Option[CountDownLatch] = None
    @volatile var sleepMillis: Long = 0L
    @volatile var throwMessage: Option[String] = None
    @volatile var readiness: Either[String, Unit] = Right(())
    override def ready(): Either[String, Unit] = readiness

    /** How long a run waits on its gate before going on anyway (bounds a defect's hang). */
    @volatile var gateTimeoutMillis: Long = 30000L

    /** Gated runs that got past their gate (released or timed out). */
    val pastGate = new AtomicInteger()

    def block(): CountDownLatch = { val l = new CountDownLatch(1); gate = Some(l); l }

    def run(sessionId: String, queryId: String, question: String): WorkflowOutcome = {
      calls.incrementAndGet()
      runs.add((sessionId, queryId, question))
      started.release()
      gate.foreach { g =>
        g.await(gateTimeoutMillis, TimeUnit.MILLISECONDS)
        pastGate.incrementAndGet()
      }
      if (sleepMillis > 0) Thread.sleep(sleepMillis)
      throwMessage.foreach(m => throw new IllegalStateException(m))
      WorkflowOutcome(
        queryId,
        s"no evidence was found for query $queryId",
        None,
        abstained = true,
        Vector("EVIDENCE_EMPTY"),
        Vector("query-planner"),
        auditStored = true,
        auditFailureCode = None
      )
    }
  }

  val PortLimits: GraphExplorationLimits = GraphExplorationLimits(
    maxDepth = 3,
    maxResultLimit = 50,
    maxFanout = 20,
    maxExpandedNodes = 20,
    maxCursorBytes = 512,
    timeoutMillis = 5000L
  )

  /** A scripted graph port: one known researcher (`Hub`), empty neighborhoods, fault hooks. */
  final class ScriptedGraph extends GraphExplorationPort {
    val nodeCalls = new AtomicInteger()
    val neighborCalls = new AtomicInteger()
    @volatile var sleepMillis: Long = 0L
    @volatile var throwMessage: Option[String] = None
    @volatile var failWith: Option[CollaborationReadError] = None

    /**
     * When set, every call waits on this gate (bounded by `gateTimeoutMillis`) before answering.
     */
    @volatile var gate: Option[CountDownLatch] = None
    @volatile var gateTimeoutMillis: Long = 30000L

    /** Gated calls that got past their gate (released or timed out). */
    val pastGate = new AtomicInteger()

    def block(): CountDownLatch = { val l = new CountDownLatch(1); gate = Some(l); l }

    def supportedEdgeTypes: Vector[EdgeType] = Vector(EdgeType.CoauthoredWith)
    def supportedNodeTypes: Vector[NodeType] = Vector(NodeType.Researcher)
    def limits: GraphExplorationLimits = PortLimits

    private def scripted[A](a: => A): Either[CollaborationReadError, A] = {
      gate.foreach { g =>
        g.await(gateTimeoutMillis, TimeUnit.MILLISECONDS)
        pastGate.incrementAndGet()
      }
      if (sleepMillis > 0) Thread.sleep(sleepMillis)
      throwMessage.foreach(m => throw new IllegalStateException(m))
      failWith.fold[Either[CollaborationReadError, A]](Right(a))(Left(_))
    }

    def node(nodeId: String, timeoutMillis: Option[Long]) = {
      nodeCalls.incrementAndGet()
      scripted(
        if (nodeId == Hub)
          Some(ResearcherNodeView(Hub, "Adv Hub", None, GraphNodeSource("run:adv", "adv-snap")))
        else None
      )
    }

    def neighbors(request: NeighborRequest) = {
      neighborCalls.incrementAndGet()
      scripted(
        if (request.nodeId == Hub)
          Some(
            NeighborPage(
              request.nodeId,
              request.window,
              request.maxDepth,
              Vector.empty,
              None,
              truncated = false
            )
          )
        else None
      )
    }
  }

  /** A scripted evidence port: nothing stored, plus fault hooks. */
  final class ScriptedEvidence extends EvidenceLookupPort {
    val calls = new AtomicInteger()
    @volatile var sleepMillis: Long = 0L
    @volatile var throwMessage: Option[String] = None
    @volatile var failWith: Option[CollaborationReadError] = None
    def evidence(evidenceId: String): Either[CollaborationReadError, Option[StoredEvidenceItem]] = {
      calls.incrementAndGet()
      if (sleepMillis > 0) Thread.sleep(sleepMillis)
      throwMessage.foreach(m => throw new IllegalStateException(m))
      failWith.fold[Either[CollaborationReadError, Option[StoredEvidenceItem]]](Right(None))(
        Left(_)
      )
    }
  }

  /** Scripted audit lookup: nothing stored, plus a store-failure hook. */
  final class ScriptedAudits extends QueryAuditLookupPort {
    val calls = new AtomicInteger()
    @volatile var failWith: Option[StorageError] = None
    @volatile var throwMessage: Option[String] = None
    def getByQueryId(queryId: String): Either[AuditLookupError, Option[StoredQueryAudit]] = {
      calls.incrementAndGet()
      throwMessage.foreach(m => throw new IllegalStateException(m))
      failWith.fold[Either[AuditLookupError, Option[StoredQueryAudit]]](Right(None))(e =>
        Left(AuditLookupError.Store(e))
      )
    }
  }

  /** Stored answers and bundles: nothing stored, plus a store-failure hook. */
  final class ScriptedStore extends StoredAnswers with StoredBundles {
    val calls = new AtomicInteger()
    @volatile var failWith: Option[StorageError] = None
    def find(queryId: String, bundleId: String): Either[StorageError, Option[AnswerResponse]] = {
      calls.incrementAndGet()
      failWith.toLeft(None)
    }
    def bundle(queryId: String, bundleId: String): Either[StorageError, Option[EvidenceBundle]] = {
      calls.incrementAndGet()
      failWith.toLeft(None)
    }
  }

  /** One composed API over scripted ports. */
  final class Api(
      overrides: String = "",
      val clock: Clock = Clock.systemUTC(),
      ids: IdGenerator = new SequentialIds,
      env: Map[String, String] = Map(KeyEnvVar -> TestKey),
      workflowOverride: Option[QueryWorkflow] = None,
      storedOverride: Option[StoredAnswers & StoredBundles] = None,
      auditsOverride: Option[QueryAuditLookupPort] = None,
      registry: Option[JobRegistry] = None
  ) extends AutoCloseable {
    val workflow = new ScriptedWorkflow
    val graph = new ScriptedGraph
    val evidence = new ScriptedEvidence
    val audits = new ScriptedAudits
    val store = new ScriptedStore
    val (settings, key) =
      load(
        if (registry.isDefined) RegistryModeKey + " = \"durable\"\n" + overrides else overrides,
        env
      )
    private val stored = storedOverride.getOrElse(store)
    val app: ApiApplication = ApiApplication
      .build(
        settings,
        key,
        ApiPorts(
          workflowOverride.getOrElse(workflow),
          stored,
          stored,
          evidence,
          graph,
          auditsOverride.getOrElse(audits),
          registry
        ),
        ids,
        clock,
        () => System.nanoTime()
      )
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

    def downstreamCalls: Int =
      workflow.calls.get + graph.nodeCalls.get + graph.neighborCalls.get + evidence.calls.get +
        audits.calls.get + store.calls.get

    def request(
        method: String,
        target: String,
        headers: Seq[(String, String)],
        body: String
    ): ApiResponse = app.handle(ApiRequest(method, target, headers, body))

    def post(
        body: String,
        headers: Seq[(String, String)] = Seq(Json),
        auth: Boolean = true
    ): ApiResponse =
      request("POST", "/v1/query", if (auth) headers :+ ("X-Api-Key" -> TestKey) else headers, body)

    def postKeyed(body: String, idem: String): ApiResponse =
      post(body, Seq(Json, "Idempotency-Key" -> idem))

    def get(path: String, headers: Seq[(String, String)] = Seq.empty, auth: Boolean = true) =
      request("GET", path, if (auth) headers :+ ("X-Api-Key" -> TestKey) else headers, "")

    /** Polls a job until it is terminal (bounded to 10 s). */
    def awaitTerminal(jobId: String): ujson.Value = {
      val end = System.nanoTime() + 10000000000L
      var last = json(get(s"/v1/jobs/$jobId"))
      while (!Set("SUCCEEDED", "FAILED").contains(last("state").str) && System.nanoTime() < end) {
        Thread.sleep(5)
        last = json(get(s"/v1/jobs/$jobId"))
      }
      last
    }

    def close(): Unit = app.close()
  }

  def withApi[A](overrides: String = "")(f: Api => A): A = {
    val api = new Api(overrides)
    try f(api)
    finally api.close()
  }

  /** The concrete path of every business route (path parameters filled with a safe token). */
  val BusinessRoutes: Vector[(String, String)] = Vector(
    "POST" -> "/v1/query",
    "GET" -> "/v1/jobs/q-1",
    "GET" -> "/v1/jobs/q-1/result",
    "GET" -> s"/v1/evidence/${evidenceIdOf("adv")}",
    "GET" -> s"/v1/graph/nodes/$Hub",
    "GET" -> s"/v1/graph/nodes/$Hub/neighbors",
    "GET" -> "/v1/explain/q-1"
  )

  // ------------------------------------------------------------------ log capture

  /**
   * Runs `body` with every logback event (root logger, scholarchain at DEBUG) captured, and returns
   * the captured text: formatted messages, MDC, throwable class, message, and stack frames.
   */
  /**
   * The logback context. While another suite is still initializing SLF4J (parallel suites), the
   * factory is a temporary substitute; wait (bounded) for the real one.
   */
  def loggerContext(): LoggerContext = {
    val end = System.nanoTime() + 10000000000L
    var f = LoggerFactory.getILoggerFactory
    while (!f.isInstanceOf[LoggerContext] && System.nanoTime() < end) {
      Thread.sleep(10)
      f = LoggerFactory.getILoggerFactory
    }
    f match {
      case c: LoggerContext => c
      case other            => throw new AssertionError(s"logback is not the SLF4J backend: $other")
    }
  }

  def capturingLogs[A](body: => A): (A, String) = {
    val ctx = loggerContext()
    val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val app = ctx.getLogger("scholarchain")
    val previousApp = app.getLevel
    val appender = new ListAppender[ILoggingEvent]()
    appender.setContext(ctx)
    appender.start()
    root.addAppender(appender)
    app.setLevel(Level.DEBUG)
    val result =
      try body
      finally {
        root.detachAppender(appender)
        app.setLevel(previousApp)
      }
    val text = appender.list.asScala.toVector
      .map { e =>
        val t = Option(e.getThrowableProxy).map { tp =>
          s" ${tp.getClassName}: ${tp.getMessage} " +
            tp.getStackTraceElementProxyArray.map(_.getSTEAsString).mkString(" ")
        }
        e.getLoggerName + " " + e.getFormattedMessage + " " +
          e.getMDCPropertyMap.asScala.mkString(",") + t.getOrElse("")
      }
      .mkString("\n")
    (result, text)
  }
}
