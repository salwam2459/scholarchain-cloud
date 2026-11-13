package scholarchain.services.api

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.{Level, LoggerContext}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.scalatest.funsuite.AnyFunSuite
import org.slf4j.LoggerFactory

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.http.*
import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/**
 * The spec's required HTTP behavior across every route: /v1 versioning and API-key auth on every
 * business route, request and trace IDs on every response and every error class, and no secrets or
 * request bodies in the logs.
 */
class HttpBehaviorSpec extends AnyFunSuite {

  private def concrete(template: String): String =
    template.split("/", -1).map(s => if (Route.isParam(s)) "x-1" else s).mkString("/")

  test(
    "every business route is versioned under /v1 and needs the API key; only ops routes are open"
  ) {
    withApi("scholarchain.api.metrics.enabled = true") { api =>
      val (business, ops) = api.app.routes.partition(_.template.startsWith("/v1/"))
      assert(
        business.map(r => s"${r.method} ${r.template}").toSet == Set(
          "POST /v1/query",
          "GET /v1/jobs/{jobId}",
          "GET /v1/jobs/{jobId}/result",
          "GET /v1/evidence/{evidenceId}",
          "GET /v1/graph/nodes/{nodeId}",
          "GET /v1/graph/nodes/{nodeId}/neighbors",
          "GET /v1/explain/{queryId}"
        )
      )
      assert(business.forall(_.authenticated))
      assert(ops.map(_.template).toSet == Set("/healthz", "/readyz", "/metrics"))
      assert(ops.filter(_.authenticated).map(_.template) == Vector("/metrics"))
      business.foreach { r =>
        val resp = api.app.handle(ApiRequest(r.method, concrete(r.template), Seq.empty, "{}"))
        assert(resp.status == 401, s"${r.template}: ${resp.body}")
        assert(resp.header("WWW-Authenticate").isDefined)
      }
      assert(api.workflow.calls.get == 0 && api.graph.nodeCalls.isEmpty)
    }
  }

  test("every response and every error class carries the request and trace IDs") {
    withApi("scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1") {
      api =>
        val json = "Content-Type" -> "application/json"
        val gate = api.workflow.block()
        assert(api.post("""{"question": "q?", "mode": "ASYNC"}""").status == 202)
        assert(api.workflow.started.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
        assert(api.post("""{"question": "q?", "mode": "ASYNC"}""").status == 202)
        val capacity = api.post("""{"question": "q?", "mode": "ASYNC"}""")
        gate.countDown()
        api.awaitTerminal("q-1")
        api.awaitTerminal("q-2")
        api.graph.failWith = Some(CollaborationReadError.Timeout("node", 1L))
        val timeout = api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}")
        api.graph.failWith = Some(CollaborationReadError.Malformed("node", "bad row"))
        val failed = api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}")
        api.graph.failWith = Some(CollaborationReadError.Store(StorageError.Transient("n", "t")))
        val unavailable = api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}")
        assert(api.post("""{"question":"a"}""", Seq(json, "Idempotency-Key" -> "k")).status == 200)
        val reused = api.post("""{"question":"b"}""", Seq(json, "Idempotency-Key" -> "k"))
        val errors = Vector(
          400 -> api.post("{bad"),
          401 -> api.get("/v1/jobs/q-1", auth = false),
          404 -> api.get("/v1/jobs/q-404"),
          405 -> api.get("/v1/query"),
          409 -> reused,
          413 -> api.post(s"""{"question": "${"z" * 20000}"}"""),
          415 -> api.post("{}", Seq("Content-Type" -> "text/plain")),
          422 -> api.post("""{"question": "q?", "constraints": {"depth": 9}}"""),
          429 -> capacity,
          502 -> failed,
          503 -> unavailable,
          504 -> timeout
        )
        errors.foreach { case (status, r) =>
          assert(r.status == status, s"expected $status: ${r.body}")
          val e = upickle.default.read[ErrorEnvelope](r.body).error
          assert(e.status == status && e.schemaVersion == "api-error-v1")
          assert(r.header("X-Trace-Id").contains(e.traceId) && e.traceId.matches("[0-9a-f]{32}"))
          assert(r.header("X-Request-Id").contains(e.requestId) && e.requestId.nonEmpty)
        }
        // successful and operations responses carry them too
        for (
          r <- Vector(
            api.get("/v1/jobs/q-1"),
            api.get("/healthz", auth = false),
            api.get("/readyz", auth = false),
            api.get("/metrics")
          )
        )
          assert(r.header("X-Trace-Id").isDefined && r.header("X-Request-Id").isDefined, r.body)
    }
  }

  test("a handler exception is 500 INTERNAL with the trace ID and no exception detail") {
    val (s, key) = loadSettings()
    val boom = Route(
      "GET",
      "/v1/boom",
      authenticated = true,
      (_, _, _) => throw new IllegalStateException("db password=hunter2")
    )
    val router = new Router(
      Vector(boom),
      new ApiKeyAuth("X-Api-Key", key),
      128,
      s.server.maxRequestBytes,
      new SequentialIds,
      () => System.nanoTime()
    )
    val r = router.handle(ApiRequest("GET", "/v1/boom", Seq("X-Api-Key" -> TestKey), ""))
    assert(r.status == 500)
    val e = upickle.default.read[ErrorEnvelope](r.body).error
    assert(e.code == "INTERNAL" && r.header("X-Trace-Id").contains(e.traceId))
    assert(!r.body.contains("hunter2") && !r.body.contains("IllegalStateException"))
  }

  test("no secrets, credentials, or request bodies in the logs across mixed traffic") {
    val ctx = LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext]
    val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val app = ctx.getLogger("scholarchain")
    val previous = app.getLevel
    val appender = new ListAppender[ILoggingEvent]()
    appender.setContext(ctx)
    appender.start()
    root.addAppender(appender)
    app.setLevel(Level.DEBUG)
    val marker = "Secret Question Marker 7f3a"
    val wrongKey = "wrong-dummy-key-1111111111111111111111"
    try {
      withApi("scholarchain.api.metrics.enabled = true", realPipeline = false) { api =>
        val json = "Content-Type" -> "application/json"
        api.post(s"""{"question": "$marker"}""")
        api.post(
          s"""{"question": "$marker", "mode": "ASYNC"}""",
          Seq(json, "Idempotency-Key" -> "idem-1")
        )
        api.post(s"""{"question": "$marker" BROKEN""")
        api.post(s"""{"question": "$marker"}""", Seq(json, "X-Api-Key" -> wrongKey), auth = false)
        api.workflow.behavior = FakeWorkflow.Fail
        api.post(s"""{"question": "$marker"}""")
        api.graph.throwIt = true
        api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}")
        api.graph.throwIt = false
        api.store.failReads = Some(StorageError.Transient("Query", "prod-table throttled"))
        api.get(s"/v1/evidence/${EvidenceFixtures.metricItem("4").evidenceId}")
        api.get("/readyz", auth = false)
        api.get("/metrics")
        api.awaitTerminal("q-2")
      }
    } finally {
      root.detachAppender(appender)
      app.setLevel(previous)
    }
    val events = appender.list.asScala.toVector
    val text = events
      .map(e =>
        e.getFormattedMessage + Option(e.getThrowableProxy)
          .map(t => s" ${t.getClassName}: ${t.getMessage}")
          .getOrElse("")
      )
      .mkString("\n")
    // the capture worked: access lines and the workflow failure were logged
    assert(text.contains("POST /v1/query status=200"), text)
    assert(text.contains("POST /v1/query status=401"))
    assert(text.contains("workflow failure"))
    for (
      s <- Vector(
        TestKey,
        wrongKey,
        marker,
        "BROKEN",
        "example.internal",
        "prod-table",
        "idem-1",
        "X-Api-Key"
      )
    )
      assert(!text.contains(s), s"the logs contain '$s'")
    assert(!text.contains("\"question\""), "no request body JSON in the logs")
  }
}
