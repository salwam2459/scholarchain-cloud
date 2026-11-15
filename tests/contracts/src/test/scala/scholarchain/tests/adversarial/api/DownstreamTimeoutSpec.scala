package scholarchain.tests.adversarial.api

import java.util.concurrent.Executors

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.http.ApiResponse
import scholarchain.storage.ports.{CollaborationReadError, StorageError}
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial category 19 (second half): downstream timeouts and failures through the
 * production `ResilientGuard` (spec Phase 10 "Timeouts, bounded retries, and circuit breakers",
 * "Typed error model", "No secrets or raw credentials in responses"). Each case asserts a typed
 * error with matching trace and request IDs, a bounded latency, and no stack trace, exception
 * class, store message, or endpoint in the body or headers. Owner: service-engineer.
 */
class DownstreamTimeoutSpec extends AnyFunSuite {

  /** Synthetic canaries a broken store might put in an exception message. */
  val Canaries: Vector[String] = Vector(
    "arn:aws:secretsmanager:us-east-1:000000000000:secret:adv-db-AbCdEf",
    "adv-cluster.cluster-xyz.us-east-1.neptune.amazonaws.com",
    "password=adv-canary-pw",
    "AKIAADVCANARY0000000"
  )
  val CanaryMessage: String = Canaries.mkString("failed: ", " ", "")

  private def tight(dep: String): String =
    s"""scholarchain.api.resilience.$dep {
       |  max-attempts = 1
       |  attempt-timeout-millis = 150
       |  call-budget-millis = 300
       |  failure-threshold = 1000
       |}""".stripMargin

  private def assertSafe(r: ApiResponse): Unit = {
    val all = r.body + r.headers.mkString
    (Canaries ++ Vector("Exception", "at scholarchain", "at java.", "neptune.amazonaws", "\tat "))
      .foreach(s => assert(!all.contains(s), s"'$s' leaked: ${r.body}"))
  }

  private def assertTyped(r: ApiResponse, status: Int, c: String): ujson.Value = {
    assert(r.status == status, s"expected $status $c, got ${r.status}: ${r.body}")
    val e = error(r)
    assert(e("code").str == c, r.body)
    assert(e("traceId").str.matches("[0-9a-f]{32}"))
    assert(r.header("X-Trace-Id").contains(e("traceId").str))
    assert(r.header("X-Request-Id").contains(e("requestId").str))
    assertSafe(r)
    e
  }

  private def timed[A](f: => A): (A, Long) = {
    val t0 = System.nanoTime()
    val a = f
    (a, (System.nanoTime() - t0) / 1000000L)
  }

  test("R-ADV19-TO-GRAPH: a hung graph store is 504 TIMEOUT within the attempt deadline") {
    withApi(tight("graph-exploration")) { api =>
      api.graph.sleepMillis = 3000
      val (n, ms1) = timed(api.get(s"/v1/graph/nodes/$Hub"))
      val (nb, ms2) = timed(api.get(s"/v1/graph/nodes/$Hub/neighbors"))
      assertTyped(n, 504, "TIMEOUT")
      assertTyped(nb, 504, "TIMEOUT")
      assert(ms1 < 1500 && ms2 < 1500, s"bounded latency: $ms1 ms, $ms2 ms")
    }
  }

  test("R-ADV19-TO-GRAPH: a lower request timeoutMillis bounds the wait below the policy") {
    withApi(
      "scholarchain.api.resilience.graph-exploration { max-attempts = 1, attempt-timeout-millis = 2000, call-budget-millis = 2500 }"
    ) { api =>
      api.graph.sleepMillis = 3000
      val (r, ms) = timed(api.get(s"/v1/graph/nodes/$Hub?timeoutMillis=100"))
      assertTyped(r, 504, "TIMEOUT")
      assert(ms < 1200, s"the request deadline (100 ms) must bound the wait, took $ms ms")
    }
  }

  test("R-ADV19-TO-EVID: a hung evidence store is 504 TIMEOUT within the attempt deadline") {
    withApi(tight("evidence-lookup")) { api =>
      api.evidence.sleepMillis = 3000
      val (r, ms) = timed(api.get(s"/v1/evidence/${evidenceIdOf("adv-to")}"))
      assertTyped(r, 504, "TIMEOUT")
      assert(ms < 1500, s"$ms ms")
    }
  }

  private val SyncConfig = "scholarchain.api.query.sync-timeout-millis = 200"

  /**
   * Phase 13 (WO-13-15): runs the route sequence of R-ADV19-TO-SYNC once (POST /v1/query, GET
   * /v1/jobs/{id}, GET /v1/jobs/{id}/result), outside any measured deadline, on its own stack. In
   * an isolated run that case was the JVM's first query, and class loading of the parser, job
   * runner, registry, and renderers from the WSL `/mnt/c` class directories was counted against its
   * 1500 ms bound (1983 and 2461 ms observed in WO-13-11). Even an instant workflow missed a 200 ms
   * SYNC deadline cold (504 after 1255 ms in WO-13-15), so the warm-up stack keeps the kit's 5000
   * ms SYNC timeout.
   *
   *   1. An instant workflow: the success path (200, SUCCEEDED job, 200 result).
   *   2. A workflow held on a gate (never asleep) past a 50 ms `constraints.timeoutMillis`: the
   *      deadline path (504 TIMEOUT with its job ID, FAILED job, 409 result). The gate is released
   *      at once, so the warm-up never waits for a hung workflow.
   */
  private lazy val syncRouteWarmedUp: Boolean =
    withApi() { api =>
      val ok = api.post("""{"question": "warm-up?"}""")
      assert(ok.status == 200, s"warm-up: instant SYNC: ${ok.status}: ${ok.body}")
      val okId = json(ok)("jobId").str
      val okJob = api.get(s"/v1/jobs/$okId")
      assert(json(okJob)("state").str == "SUCCEEDED", s"warm-up: job: ${okJob.body}")
      val okResult = api.get(s"/v1/jobs/$okId/result")
      assert(okResult.status == 200, s"warm-up: result: ${okResult.status}: ${okResult.body}")
      val gate = api.workflow.block()
      try {
        val late =
          api.post("""{"question": "warm-up late?", "constraints": {"timeoutMillis": 50}}""")
        assertTyped(late, 504, "TIMEOUT")
        val lateId = error(late)("jobId").str
        val lateJob = json(api.get(s"/v1/jobs/$lateId"))
        assert(lateJob("state").str == "FAILED", s"warm-up: job: $lateJob")
        assertTyped(api.get(s"/v1/jobs/$lateId/result"), 409, "JOB_FAILED")
      } finally gate.countDown()
      true
    }

  test("R-ADV19-TO-SYNC: a hung workflow makes a SYNC query 504 with its job ID; the job agrees") {
    assert(syncRouteWarmedUp)
    withApi(SyncConfig) { api =>
      api.workflow.sleepMillis = 2500
      val (r, ms) = timed(api.post("""{"question": "slow?"}"""))
      assert(
        ms < 1500,
        s"a SYNC query with a 200 ms deadline over a 2500 ms workflow took $ms ms " +
          s"(status ${r.status}, body ${r.body})"
      )
      val e = assertTyped(r, 504, "TIMEOUT")
      val jobId = e("jobId").str
      val job = json(api.get(s"/v1/jobs/$jobId"))
      assert(job("state").str == "FAILED" && job("error")("code").str == "TIMEOUT", job)
      val result = api.get(s"/v1/jobs/$jobId/result")
      assertTyped(result, 409, "JOB_FAILED")
    }
  }

  test("R-ADV19-TO-REQ: constraints.timeoutMillis shortens a SYNC deadline") {
    withApi() { api =>
      api.workflow.sleepMillis = 2500
      val (r, ms) =
        timed(api.post("""{"question": "slow?", "constraints": {"timeoutMillis": 100}}"""))
      assertTyped(r, 504, "TIMEOUT")
      assert(ms < 1200, s"$ms ms")
    }
  }

  test("R-ADV19-THROW: every port throwing a hostile message is a typed 5xx without the message") {
    withApi() { api =>
      api.graph.throwMessage = Some(CanaryMessage)
      api.evidence.throwMessage = Some(CanaryMessage)
      api.audits.throwMessage = Some(CanaryMessage)
      api.workflow.throwMessage = Some(CanaryMessage)
      val rs = Vector(
        api.get(s"/v1/graph/nodes/$Hub"),
        api.get(s"/v1/graph/nodes/$Hub/neighbors"),
        api.get(s"/v1/evidence/${evidenceIdOf("adv-throw")}"),
        api.get("/v1/explain/q-77"),
        api.post("""{"question": "throws?"}""")
      )
      rs.foreach(r => assertTyped(r, 502, "DOWNSTREAM_FAILURE"))
      val async = api.post("""{"question": "throws?", "mode": "ASYNC"}""")
      val job = api.awaitTerminal(json(async)("jobId").str)
      assert(job("error")("code").str == "DOWNSTREAM_FAILURE")
      Canaries.foreach(c => assert(!job.toString.contains(c)))
    }
  }

  test("R-ADV19-STORE: store error messages never reach the caller, whatever the error class") {
    val errors: Vector[(CollaborationReadError, Int, String)] = Vector(
      (
        CollaborationReadError.Store(StorageError.Transient("GetItem", CanaryMessage)),
        503,
        "DOWNSTREAM_UNAVAILABLE"
      ),
      (
        CollaborationReadError.Store(StorageError.Permanent("GetItem", CanaryMessage)),
        502,
        "DOWNSTREAM_FAILURE"
      ),
      (CollaborationReadError.Malformed("node", CanaryMessage), 502, "DOWNSTREAM_FAILURE"),
      (CollaborationReadError.Timeout(CanaryMessage, 5L), 504, "TIMEOUT")
    )
    withApi() { api =>
      errors.foreach { case (e, status, c) =>
        api.graph.failWith = Some(e)
        api.evidence.failWith = Some(e)
        assertTyped(api.get(s"/v1/graph/nodes/$Hub"), status, c)
        assertTyped(api.get(s"/v1/evidence/${evidenceIdOf("adv-store")}"), status, c)
      }
    }
  }

  test(
    "R-ADV19-CIRCUIT: repeated failures open the circuit: 503 CIRCUIT_OPEN, Retry-After, no call"
  ) {
    withApi(
      "scholarchain.api.resilience.graph-exploration { failure-threshold = 2, max-attempts = 1, open-millis = 60000 }"
    ) { api =>
      api.graph.failWith =
        Some(CollaborationReadError.Store(StorageError.Permanent("q", CanaryMessage)))
      assertTyped(api.get(s"/v1/graph/nodes/$Hub"), 502, "DOWNSTREAM_FAILURE")
      assertTyped(api.get(s"/v1/graph/nodes/$Hub"), 502, "DOWNSTREAM_FAILURE")
      val calls = api.graph.nodeCalls.get
      val open = api.get(s"/v1/graph/nodes/$Hub")
      assertTyped(open, 503, "CIRCUIT_OPEN")
      assert(open.header("Retry-After").exists(_.toLong >= 1))
      assert(api.graph.nodeCalls.get == calls, "an open circuit makes no call")
      val ready = api.request("GET", "/readyz", Seq.empty, "")
      assert(ready.status == 503)
    }
  }

  test("R-ADV19-HUNG: concurrent calls into a hung store stay bounded and typed (no 500)") {
    withApi(
      "scholarchain.api.resilience.graph-exploration { max-attempts = 1, attempt-timeout-millis = 200, call-budget-millis = 300, max-concurrent-calls = 2, failure-threshold = 1000 }"
    ) { api =>
      api.graph.sleepMillis = 2000
      val pool = Executors.newFixedThreadPool(6)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
      try {
        val t0 = System.nanoTime()
        val rs = Await.result(
          Future.sequence((1 to 6).toVector.map(_ => Future(api.get(s"/v1/graph/nodes/$Hub")))),
          20.seconds
        )
        val ms = (System.nanoTime() - t0) / 1000000L
        assert(ms < 1800, s"every caller must be answered before the hung store returns: $ms ms")
        rs.foreach(r => assert(Set(503, 504).contains(r.status), r.body))
        rs.foreach(assertSafe)
        assert(rs.exists(_.status == 504))
      } finally pool.shutdownNow()
    }
  }
}
