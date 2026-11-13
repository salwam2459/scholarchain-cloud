package scholarchain.services.api

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.resilience.{ResilienceSettings, ResilientGuard}

/**
 * Phase 10 repair-01. Finding 1: every CIRCUIT_OPEN response carries Retry-After, including a
 * half-open workflow trial refused inside the job runner. Finding 3: the 429 Retry-After and the
 * half-open refusal hint are configured, not constants.
 */
class Repair01Spec extends AnyFunSuite {

  private val clock = new AtomicLong(1000000000L)

  private def guard(overrides: String): ResilientGuard =
    new ResilientGuard(loadSettings(overrides)._1.resilience, () => clock.get, _ => (), c => c)

  private val HalfOpen =
    """scholarchain.api.resilience.graph-rag-workflow.failure-threshold = 1
      |scholarchain.api.resilience.graph-rag-workflow.open-millis = 4000
      |scholarchain.api.resilience.graph-rag-workflow.half-open-max-calls = 1
      |scholarchain.api.resilience.graph-rag-workflow.half-open-retry-after-millis = 2500
      |""".stripMargin

  test(
    "finding 1: a SYNC query refused while the half-open trial is in flight is 503 CIRCUIT_OPEN with Retry-After and the trace ID"
  ) {
    val g = guard(HalfOpen)
    withApi(HalfOpen, guard = Some(g)) { api =>
      api.workflow.behavior = FakeWorkflow.Fail
      assert(api.post("""{"question": "q?"}""").status == 502) // q-1 fails: the circuit opens
      assert(g.states("graph-rag-workflow") == "OPEN")
      clock.addAndGet(4001L * 1000000L) // past open-millis: half-open

      // the trial (q-2) is admitted and holds the only half-open slot
      api.workflow.behavior = FakeWorkflow.Answer
      val gate = api.workflow.block()
      val trial = new Thread(() => { api.post("""{"question": "trial?"}"""); () })
      trial.start()
      assert(api.workflow.started.tryAcquire(1, 5, TimeUnit.SECONDS)) // q-1's start
      assert(api.workflow.started.tryAcquire(1, 5, TimeUnit.SECONDS)) // the trial is running
      assert(g.openFor("graph-rag-workflow").isEmpty, "half-open: admission lets the request in")

      // a concurrent SYNC request: admitted, then refused by the breaker inside the runner
      val r = api.post("""{"question": "concurrent?"}""")
      assert(r.status == 503, r.body)
      val e = upickle.default.read[ErrorEnvelope](r.body).error
      assert(e.code == "CIRCUIT_OPEN" && e.jobId.contains("q-3"))
      assert(
        r.header("Retry-After").contains("3"),
        "ceil(2500 ms) = 3 s, from half-open-retry-after-millis"
      )
      assert(r.header("X-Trace-Id").contains(e.traceId) && e.traceId.matches("[0-9a-f]{32}"))

      // the refused job reports the hint in its status, and its result is 409 with Retry-After
      val status = upickle.default.read[JobStatusView](api.get("/v1/jobs/q-3").body)
      assert(status.error.contains(JobErrorView("CIRCUIT_OPEN", e.message, Some(3L))))
      val result = api.get("/v1/jobs/q-3/result")
      assert(result.status == 409 && result.header("Retry-After").contains("3"))

      // an ASYNC request in the same state: the job fails the same way, the hint is kept
      val ref = json(api.post("""{"question": "async?", "mode": "ASYNC"}"""))
      val done = api.awaitTerminal(ref("jobId").str)
      assert(
        done("error")("code").str == "CIRCUIT_OPEN" && done("error")("retryAfterSeconds").num == 3
      )

      gate.countDown()
      trial.join(5000)
      assert(g.states("graph-rag-workflow") == "CLOSED", "the trial succeeded")
    }
  }

  test("finding 1: admission refusal by an open workflow circuit also carries Retry-After") {
    val g = guard(HalfOpen)
    withApi(HalfOpen, guard = Some(g)) { api =>
      api.workflow.behavior = FakeWorkflow.Fail
      api.post("""{"question": "q?"}""")
      val r = api.post("""{"question": "q?"}""")
      assert(r.status == 503 && r.header("Retry-After").contains("4"))
    }
  }

  test("finding 3: the 429 Retry-After is query.capacity-retry-after-seconds") {
    withApi(
      """scholarchain.api.jobs.worker-threads = 1
        |scholarchain.api.jobs.queue-capacity = 1
        |scholarchain.api.query.capacity-retry-after-seconds = 7
        |""".stripMargin
    ) { api =>
      val gate = api.workflow.block()
      val body = """{"question": "q?", "mode": "ASYNC"}"""
      assert(api.post(body).status == 202)
      assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
      assert(api.post(body).status == 202)
      val refused = api.post(body)
      assert(refused.status == 429 && refused.header("Retry-After").contains("7"))
      gate.countDown()
      api.awaitTerminal("q-1")
      api.awaitTerminal("q-2")
    }
  }

  test("finding 3: a missing, unset, or out-of-range retry hint is refused at load") {
    def errors(o: String): Vector[String] =
      ApiSettings
        .fromConfig(ConfigFactory.parseString(configText(o)).resolve(), Map(KeyEnvVar -> TestKey))
        .swap
        .toOption
        .getOrElse(Vector.empty)
    val key = "scholarchain.api.query.capacity-retry-after-seconds"
    assert(errors("").isEmpty)
    assert(errors(s"$key = __UNSET__") == Vector(s"$key: still __UNSET__"))
    assert(errors(s"$key = 0") == Vector(s"$key: must be in [1, 3600], got 0"))
    assert(errors(s"$key = 3601") == Vector(s"$key: must be in [1, 3600], got 3601"))
    assert(errors(s"$key = soon") == Vector(s"$key: not an integer: soon"))
    val missing = ApiSettings.fromConfig(
      ConfigFactory.parseString(configText("")).resolve().withoutPath(key),
      Map(KeyEnvVar -> TestKey)
    )
    assert(missing.swap.toOption.get.exists(_.startsWith(s"$key: ")))

    val h = "scholarchain.api.resilience.evidence-lookup.half-open-retry-after-millis"
    def resilience(o: String): Vector[String] =
      ResilienceSettings
        .fromConfig(ConfigFactory.parseString(configText(o)).resolve())
        .swap
        .toOption
        .getOrElse(Vector.empty)
    assert(resilience(s"$h = __UNSET__") == Vector(s"$h: still __UNSET__"))
    assert(resilience(s"$h = 0") == Vector(s"$h: must be >= 1, got 0"))
    assert(
      resilience(s"$h = 20000").exists(
        _.contains("half-open-retry-after-millis 20000 is above open-millis 10000")
      )
    )
    val (s, _) = loadSettings()
    assert(s.query.capacityRetryAfterSeconds == 1L)
    assert(s.resilience.values.forall(_.breaker.halfOpenRetryAfterMillis == 1000L))
  }
}
