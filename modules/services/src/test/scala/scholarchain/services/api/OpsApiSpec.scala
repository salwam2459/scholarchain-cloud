package scholarchain.services.api

import java.util.concurrent.TimeUnit

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.ops.{HealthView, ReadinessView}
import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/** Feature tests of /healthz, /readyz, and /metrics. */
class OpsApiSpec extends AnyFunSuite {

  private def readiness(api: TestApi): (Int, ReadinessView) = {
    val r = api.get("/readyz", auth = false)
    (r.status, upickle.default.read[ReadinessView](r.body))
  }

  private def down(v: ReadinessView): Map[String, Option[String]] =
    v.checks.filter(_.status == "DOWN").map(c => c.name -> c.reason).toMap

  /** Text that must never appear in an operations body. */
  private def assertNoSecrets(body: String): Unit =
    for (
      s <- Vector(
        TestKey,
        KeyEnvVar,
        "X-Api-Key",
        "127.0.0.1",
        "EvidenceBundle",
        "example.internal",
        "ThrottlingException",
        EvidenceFixtures.RunIdValue
      )
    ) assert(!body.contains(s), s"body leaks '$s': $body")

  private val AllChecks =
    Vector(
      "graph-rag-workflow",
      "evidence-bundle-store",
      "evidence-lookup",
      "graph-exploration",
      "query-audit-lookup",
      "job-registry"
    )

  test("healthz is 200 UP without the API key and makes no downstream call") {
    withApi() { api =>
      val r = api.get("/healthz", auth = false)
      assert(r.status == 200, r.body)
      assert(upickle.default.read[HealthView](r.body) == HealthView("health-v1", "UP"))
      assert(ujson.read(r.body).obj.keySet == Set("schemaVersion", "status"))
      assert(api.graph.nodeCalls.isEmpty && api.store.calls.isEmpty)
      assertNoSecrets(r.body)
    }
  }

  test("readyz is 200 READY when every dependency answers and the executor has room") {
    withApi() { api =>
      val (status, v) = readiness(api)
      assert(status == 200)
      assert(v.schemaVersion == "readiness-v2" && v.status == "READY")
      assert(v.checks.map(_.name) == AllChecks)
      assert(v.checks.forall(c => c.status == "UP" && c.reason.isEmpty))
      assert(!v.executor.saturated)
      assert(api.graph.nodeCalls.size == 1, "graph-exploration was probed")
      assert(api.store.callCount("GetItem") >= 1 && api.store.callCount("Query") >= 1)
    }
  }

  test("a down dependency makes readyz 503 while healthz stays 200") {
    withApi() { api =>
      api.graph.failWith = Some(
        CollaborationReadError.Store(StorageError.Transient("Neptune", "endpoint example.internal"))
      )
      val (status, v) = readiness(api)
      assert(status == 503 && v.status == "NOT_READY")
      assert(down(v) == Map("graph-exploration" -> Some("UNAVAILABLE")))
      assert(api.get("/healthz", auth = false).status == 200)

      api.graph.failWith = None
      api.store.failReads =
        Some(StorageError.Permanent("GetItem", "AccessDenied on EvidenceBundle"))
      api.workflow.readiness = Left("NOT_CONFIGURED")
      val (s2, v2) = readiness(api)
      assert(s2 == 503)
      assert(
        down(v2) == Map(
          "graph-rag-workflow" -> Some("NOT_CONFIGURED"),
          "evidence-bundle-store" -> Some("FAILED"),
          "evidence-lookup" -> Some("FAILED")
        )
      )
      val h = api.get("/healthz", auth = false)
      assert(h.status == 200)
      val r = api.get("/readyz", auth = false)
      assertNoSecrets(h.body)
      assertNoSecrets(r.body)
    }
  }

  test("a probe that does not answer within readiness-timeout-millis is DOWN with TIMEOUT") {
    // every probe's first call in a cold JVM loads its classes; under a 200 ms deadline that alone
    // can make a healthy probe TIMEOUT, so the probe classes are loaded first (see warmUp)
    warmUp()
    withApi("scholarchain.api.ops.readiness-timeout-millis = 200") { api =>
      api.graph.delayMillis = 3000L
      val t0 = System.nanoTime()
      val (status, v) = readiness(api)
      val elapsed = (System.nanoTime() - t0) / 1000000L
      assert(status == 503 && down(v) == Map("graph-exploration" -> Some("TIMEOUT")))
      assert(elapsed < 2000L, s"readyz took $elapsed ms")
    }
  }

  test("a saturated query executor makes readyz 503") {
    withApi("scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1") {
      api =>
        val gate = api.workflow.block()
        assert(api.post("""{"question": "q?", "mode": "ASYNC"}""").status == 202)
        assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
        assert(api.post("""{"question": "q?", "mode": "ASYNC"}""").status == 202)
        val (status, v) = readiness(api)
        assert(status == 503 && v.executor.saturated)
        assert(v.executor.activeRuns == 1 && v.executor.queuedRuns == 1)
        assert(v.checks.forall(_.status == "UP"))
        gate.countDown()
        api.awaitTerminal("q-1")
        api.awaitTerminal("q-2")
        assert(readiness(api)._1 == 200)
    }
  }

  test("an open circuit in the guard makes readyz 503 (the Chunk D hook)") {
    val open = new DownstreamGuard {
      def call[A](d: String, budgetMillis: Option[Long] = None)(
          f: => Either[DownstreamFailure, A]
      ): Either[DownstreamFailure, A] = DownstreamGuard.direct.call(d)(f)
      override def openCircuits: Vector[String] = Vector("graph-exploration", "other-store")
    }
    withApi(guard = Some(open)) { api =>
      val (status, v) = readiness(api)
      assert(status == 503)
      assert(
        down(v) == Map(
          "graph-exploration" -> Some("CIRCUIT_OPEN"),
          "other-store" -> Some("CIRCUIT_OPEN")
        )
      )
      assert(api.get("/healthz", auth = false).status == 200)
    }
  }

  // ---- metrics

  test("with metrics disabled, /metrics is 404 NOT_FOUND exactly like an unknown route") {
    withApi() { api =>
      assert(!api.settings.metrics.enabled)
      for (auth <- Vector(true, false)) {
        val m = api.get("/metrics", auth = auth)
        val u = api.get("/no-such-route", auth = auth)
        assert(m.status == 404 && u.status == 404)
        val code = (r: http.ApiResponse) => upickle.default.read[ErrorEnvelope](r.body).error.code
        assert(code(m) == "NOT_FOUND" && code(m) == code(u))
      }
    }
  }

  test("with metrics enabled, counters by route template, status class, and dependency appear") {
    withApi(
      "scholarchain.api.metrics.enabled = true\nscholarchain.api.metrics.require-api-key = true"
    ) { api =>
      val question = "Who are the coauthors of \"Secret Question Text\"?"
      assert(api.post(s"""{"question": ${ujson.write(question)}}""").status == 200)
      assert(api.get("/v1/jobs/q-404").status == 404)
      api.graph.failWith = Some(CollaborationReadError.Timeout("node", 10L))
      assert(api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}").status == 504)
      api.app.handle(http.ApiRequest("BREW", "/v1/query", Seq("X-Api-Key" -> TestKey), ""))

      assert(api.get("/metrics", auth = false).status == 401)
      val r = api.get("/metrics")
      assert(r.status == 200)
      assert(r.header("Content-Type").contains("text/plain; version=0.0.4; charset=utf-8"))
      val m = r.body
      assert(
        m.contains(
          """scholarchain_http_requests_total{method="POST",route="/v1/query",status="2xx"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_http_requests_total{method="GET",route="/v1/jobs/{jobId}",status="4xx"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_http_requests_total{method="GET",route="/v1/graph/nodes/{nodeId}",status="5xx"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_http_requests_total{method="OTHER",route="<unmatched>",status="4xx"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_downstream_calls_total{dependency="graph-rag-workflow",outcome="success"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_downstream_calls_total{dependency="graph-exploration",outcome="timeout"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_http_request_duration_ms_sum{method="POST",route="/v1/query",status="2xx"}"""
        )
      )
      assert(m.contains("""scholarchain_query_runs{state="queued"} 0"""))
      for (
        s <- Vector(
          "Secret Question Text",
          "q-1",
          "q-404",
          TestKey,
          GraphFixtures.Hub,
          "req-",
          "BREW"
        )
      )
        assert(!m.contains(s), s"metrics leak '$s'")
    }
  }

  test("metrics.require-api-key = false serves /metrics without the key") {
    withApi(
      "scholarchain.api.metrics.enabled = true\nscholarchain.api.metrics.require-api-key = false"
    ) { api =>
      val r = api.get("/metrics", auth = false)
      assert(r.status == 200 && r.body.contains("scholarchain_http_requests_total"))
    }
  }

  test("ops and metrics settings are required and typed") {
    val (s, _) = loadSettings()
    assert(s.ops == OpsSettings(1000L) && s.metrics == MetricsSettings(false, true))
    val e = ApiSettings
      .fromConfig(
        com.typesafe.config.ConfigFactory
          .parseString(configText("scholarchain.api.metrics.enabled = maybe"))
          .resolve(),
        Map(KeyEnvVar -> TestKey)
      )
      .swap
      .toOption
      .get
    assert(e == Vector("scholarchain.api.metrics.enabled: not a boolean (true or false)"))
  }
}
