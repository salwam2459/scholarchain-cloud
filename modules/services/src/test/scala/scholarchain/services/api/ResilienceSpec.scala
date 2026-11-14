package scholarchain.services.api

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.ops.ReadinessView
import scholarchain.services.api.resilience.*
import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/**
 * Required test "timeout and downstream failure": attempt timeouts, bounded retries (transient
 * only, within the budget, composed with storage's retrier), and the circuit breaker (closed, open,
 * half-open, recovery), at the guard and through the API.
 */
class ResilienceSpec extends AnyFunSuite {

  /** A clock the test moves; sleeping moves it too. */
  final class FakeClock {
    val nanos = new AtomicLong(1000000000L)
    def now(): Long = nanos.get
    def advance(ms: Long): Unit = { nanos.addAndGet(ms * 1000000L); () }
  }

  private def policy(
      attempts: Int = 3,
      base: Long = 100,
      max: Long = 400,
      budget: Long = 10000,
      threshold: Int = 1000,
      open: Long = 5000,
      halfOpen: Int = 1,
      isolation: Option[Isolation] = None
  ) =
    DependencyPolicy(
      RetryPolicy(attempts, base, max, budget),
      BreakerPolicy(threshold, open, halfOpen, 1L),
      isolation
    )

  private def guardOf(p: DependencyPolicy, clock: FakeClock, sleeps: mutable.Buffer[Long]) =
    new ResilientGuard(
      Map("dep" -> p),
      () => clock.now(),
      ms => { sleeps += ms; clock.advance(ms) },
      ceiling => ceiling // no jitter: the backoff is its ceiling
    )

  private val transient = DownstreamFailure.Unavailable("dep", "Transient", retryable = true)

  // ---- retries

  test(
    "timeout and downstream failure: only transient failures are retried, at most max-attempts, with exponential backoff"
  ) {
    val clock = new FakeClock
    val sleeps = mutable.Buffer.empty[Long]
    val g = guardOf(policy(attempts = 4, base = 100, max = 250), clock, sleeps)
    val calls = new AtomicInteger()
    val ok = g.call("dep")(if (calls.incrementAndGet() < 3) Left(transient) else Right("v"))
    assert(ok == Right("v") && calls.get == 3)
    assert(sleeps == mutable.Buffer(100L, 200L))

    calls.set(0); sleeps.clear()
    assert(g.call("dep")({ calls.incrementAndGet(); Left(transient) }) == Left(transient))
    assert(calls.get == 4, "bounded by max-attempts")
    assert(sleeps == mutable.Buffer(100L, 200L, 250L), "capped by max-backoff-millis")
  }

  test(
    "timeout and downstream failure: non-transient failures, timeouts, storage-exhausted retries, and 4xx refusals are never retried"
  ) {
    val clock = new FakeClock
    val g = guardOf(policy(attempts = 5), clock, mutable.Buffer.empty)
    val once = Vector[Either[DownstreamFailure, Either[String, Int]]](
      Left(DownstreamFailure.Failed("dep", "Malformed")),
      Left(DownstreamFailure.TimedOut("dep", "Timeout")),
      Left(
        DownstreamFailure.ofStorage(
          "dep",
          StorageError.RetriesExhausted("Get", 3, StorageError.Transient("Get", "x"))
        )
      ),
      Right(Left("422 refusal"))
    )
    once.foreach { r =>
      val calls = new AtomicInteger()
      assert(g.call("dep")({ calls.incrementAndGet(); r }) == r)
      assert(calls.get == 1, s"$r was retried")
    }
  }

  test(
    "timeout and downstream failure: retries stop when another attempt would not fit the budget or the request deadline"
  ) {
    val clock = new FakeClock
    val sleeps = mutable.Buffer.empty[Long]
    val g = guardOf(policy(attempts = 10, base = 100, max = 100, budget = 1000), clock, sleeps)
    val calls = new AtomicInteger()
    // each attempt takes 400 ms: attempt 1 ends at 400, (400 + 100 + 400) < 1000 so one retry; at
    // 900, (900 + 100 + 400) >= 1000 so no more
    g.call("dep")({ calls.incrementAndGet(); clock.advance(400); Left(transient) })
    assert(calls.get == 2 && sleeps == mutable.Buffer(100L))

    // the caller's deadline is lower than the configured budget: it wins
    calls.set(0)
    g.call("dep", Some(500L))({ calls.incrementAndGet(); clock.advance(400); Left(transient) })
    assert(calls.get == 1)
  }

  test(
    "timeout and downstream failure: an isolated attempt past attempt-timeout-millis is TimedOut and is not waited for"
  ) {
    val clock = new FakeClock
    val g = new ResilientGuard(
      Map("dep" -> policy(isolation = Some(Isolation(100L, 2)))),
      () => System.nanoTime()
    )
    try {
      val release = new CountDownLatch(1)
      val t0 = System.nanoTime()
      val r = g.call("dep")({ release.await(5, TimeUnit.SECONDS); Right(1) })
      val ms = (System.nanoTime() - t0) / 1000000L
      release.countDown()
      assert(r == Left(DownstreamFailure.TimedOut("dep", "AttemptTimeout")))
      assert(ms < 2000L, s"waited $ms ms")
    } finally g.close()
    assert(clock.now() > 0)
  }

  test(
    "timeout and downstream failure: an exception inside an isolated attempt is Failed with its class, not its message"
  ) {
    // Its own guard with an attempt timeout far above any scheduling delay: under full-build load
    // a 100 ms attempt timeout could expire before the throwing attempt is even scheduled, which
    // made the combined case above flaky (a TimedOut instead of a Failed, both correct outcomes).
    val g = new ResilientGuard(
      Map("dep" -> policy(isolation = Some(Isolation(10000L, 2)))),
      () => System.nanoTime()
    )
    try
      assert(
        g.call("dep")(throw new IllegalStateException("secret endpoint")) ==
          Left(DownstreamFailure.Failed("dep", "java.lang.IllegalStateException"))
      )
    finally g.close()
  }

  test(
    "timeout and downstream failure: a full dependency pool refuses at once and does not count against the breaker"
  ) {
    val g = new ResilientGuard(
      Map("dep" -> policy(threshold = 1, isolation = Some(Isolation(5000L, 1)))),
      () => System.nanoTime()
    )
    try {
      val hold = new CountDownLatch(1)
      val inside = new CountDownLatch(1)
      val t = new Thread(() => {
        g.call("dep")({ inside.countDown(); hold.await(5, TimeUnit.SECONDS); Right(1) }); ()
      })
      t.start()
      assert(inside.await(5, TimeUnit.SECONDS))
      assert(g.call("dep")(Right(2)) == Left(DownstreamFailure.Unavailable("dep", "Busy", false)))
      hold.countDown()
      t.join(5000)
      assert(g.openCircuits.isEmpty && g.call("dep")(Right(3)) == Right(3))
    } finally g.close()
  }

  // ---- breaker

  test(
    "timeout and downstream failure: the breaker opens after failure-threshold failures, half-opens after open-millis, and recovers"
  ) {
    val clock = new FakeClock
    val g = guardOf(policy(attempts = 1, threshold = 2, open = 5000), clock, mutable.Buffer.empty)
    val calls = new AtomicInteger()
    def failing = g.call("dep")({
      calls.incrementAndGet(); Left(DownstreamFailure.Failed("dep", "x"))
    })
    failing; failing
    assert(g.states("dep") == "OPEN" && g.openCircuits == Vector("dep"))
    val refused = g.call("dep")({ calls.incrementAndGet(); Right(1) })
    assert(refused == Left(DownstreamFailure.CircuitOpen("dep", 5000L)))
    assert(calls.get == 2, "an open circuit does not call the dependency")
    val e = refused.swap.toOption.get.toApiError
    assert(e.code == ErrorCode.CircuitOpen && e.retryAfterSeconds.contains(5L))

    clock.advance(5001)
    assert(g.openCircuits.isEmpty && g.states("dep") == "HALF_OPEN")
    failing // the trial fails: open again for open-millis
    assert(g.states("dep") == "OPEN" && calls.get == 3)
    clock.advance(5001)
    assert(g.call("dep")({ calls.incrementAndGet(); Right(7) }) == Right(7)) // trial succeeds
    assert(g.states("dep") == "CLOSED")
    assert(g.call("dep")(Right(8)) == Right(8) && calls.get == 4)
  }

  test(
    "timeout and downstream failure: half-open lets at most half-open-max-calls trials through at once"
  ) {
    val clock = new FakeClock
    val b = new CircuitBreaker(BreakerPolicy(1, 1000, 2, 750L), () => clock.now())
    assert(b.acquire() == Right(()))
    b.record(false)
    assert(b.acquire().isLeft)
    clock.advance(1001)
    assert(b.acquire() == Right(()) && b.acquire() == Right(()))
    assert(
      b.acquire() == Left(750L),
      "a third concurrent trial is refused, told half-open-retry-after-millis"
    )
    b.release()
    assert(b.acquire() == Right(()), "a released trial slot is free again")
    b.record(true)
    assert(b.stateName == "CLOSED")
  }

  test("timeout and downstream failure: an unconfigured dependency fails closed") {
    val g = guardOf(policy(), new FakeClock, mutable.Buffer.empty)
    assert(
      g.call("other")(Right(1)) == Left(DownstreamFailure.Failed("other", "UnconfiguredDependency"))
    )
  }

  // ---- through the API

  private def apiGuard(overrides: String, clock: FakeClock): (String, ResilientGuard) = {
    val (s, _) = loadSettings(overrides)
    (overrides, new ResilientGuard(s.resilience, () => clock.now(), _ => (), c => c))
  }

  test(
    "timeout and downstream failure: an open graph circuit is 503 CIRCUIT_OPEN with trace ID and Retry-After, readyz reports it, and a half-open trial recovers"
  ) {
    val clock = new FakeClock
    val (o, guard) = apiGuard(
      """scholarchain.api.resilience.graph-exploration.failure-threshold = 2
        |scholarchain.api.resilience.graph-exploration.open-millis = 4000
        |""".stripMargin,
      clock
    )
    withApi(o, guard = Some(guard)) { api =>
      val hub = s"/v1/graph/nodes/${GraphFixtures.Hub}"
      api.graph.failWith =
        Some(CollaborationReadError.Store(StorageError.Transient("Neptune", "throttled")))
      val first = api.get(hub)
      assert(first.status == 503, first.body)
      assert(
        api.graph.nodeCalls.size == 2,
        "the transient failure was retried once (max-attempts 2)"
      )
      assert(guard.states("graph-exploration") == "OPEN")

      api.graph.failWith = None
      val open = api.get(hub)
      assert(open.status == 503 && open.header("Retry-After").contains("4"))
      val e = upickle.default.read[ErrorEnvelope](open.body).error
      assert(e.code == "CIRCUIT_OPEN" && open.header("X-Trace-Id").contains(e.traceId))
      assert(api.graph.nodeCalls.size == 2, "fail fast: the port was not called")

      val ready = api.get("/readyz", auth = false)
      assert(ready.status == 503)
      val v = upickle.default.read[ReadinessView](ready.body)
      assert(v.checks.find(_.name == "graph-exploration").exists(_.reason.contains("CIRCUIT_OPEN")))
      assert(api.get("/healthz", auth = false).status == 200)

      clock.advance(4001)
      assert(api.get(hub).status == 200, "the half-open trial succeeded")
      assert(guard.states("graph-exploration") == "CLOSED")
      assert(api.get("/readyz", auth = false).status == 200)
    }
  }

  test(
    "timeout and downstream failure: an open workflow circuit refuses new queries with 503 CIRCUIT_OPEN before a job exists"
  ) {
    val clock = new FakeClock
    val (o, guard) =
      apiGuard("scholarchain.api.resilience.graph-rag-workflow.failure-threshold = 2", clock)
    withApi(o, guard = Some(guard)) { api =>
      api.workflow.behavior = FakeWorkflow.Fail
      assert(api.post("""{"question": "q?"}""").status == 502)
      assert(api.post("""{"question": "q?"}""").status == 502)
      val r = api.post("""{"question": "q?"}""")
      assert(r.status == 503 && r.header("Retry-After").isDefined, r.body)
      assert(upickle.default.read[ErrorEnvelope](r.body).error.code == "CIRCUIT_OPEN")
      assert(
        api.workflow.calls.get == 2 && api.app.jobs.size == 2,
        "no job and no run for the refused query"
      )
      api.workflow.behavior = FakeWorkflow.Answer
      clock.advance(30001)
      assert(api.post("""{"question": "q?"}""").status == 200)
    }
  }

  test(
    "timeout and downstream failure: retries compose with storage's retrier without multiplying"
  ) {
    withApi() { api =>
      // the evidence lookup is retried by storage (3 attempts); its RetriesExhausted is not retried again
      api.store.failReads = Some(StorageError.Transient("Query", "throttled"))
      val id = EvidenceFixtures.metricItem("4").evidenceId
      assert(api.get(s"/v1/evidence/$id").status == 503)
      assert(api.store.callCount("Query") == 3)
      api.store.failReads = None

      // the stored-answer read has no storage retrier: the guard retries its transient failure
      // (evidence-bundle-store max-attempts 3), and no more
      val ref = json(api.post("""{"question": "q?", "mode": "ASYNC"}"""))
      assert(api.awaitTerminal(ref("jobId").str)("state").str == "SUCCEEDED")
      val gets = api.store.callCount("GetItem")
      api.store.failReads = Some(StorageError.Transient("GetItem", "throttled"))
      assert(api.get(s"/v1/jobs/${ref("jobId").str}/result").status == 503)
      assert(api.store.callCount("GetItem") - gets == 3)
    }
  }

  test("resilience settings are required per dependency and the workflow is never retried") {
    def errors(o: String) =
      ResilienceSettings
        .fromConfig(ConfigFactory.parseString(configText(o)).resolve())
        .swap
        .toOption
        .getOrElse(Vector.empty)
    assert(errors("").isEmpty)
    assert(
      errors("scholarchain.api.resilience.graph-rag-workflow.max-attempts = 2").exists(
        _.contains("graph-rag-workflow.max-attempts must be 1")
      )
    )
    assert(
      errors("scholarchain.api.resilience.evidence-lookup.base-backoff-millis = 900").exists(
        _.contains("base-backoff-millis 900 is above max-backoff-millis")
      )
    )
    assert(
      errors("scholarchain.api.resilience.graph-exploration.attempt-timeout-millis = 9000").exists(
        _.contains("attempt-timeout-millis 9000 is above call-budget-millis")
      )
    )
    assert(
      errors("scholarchain.api.resilience.query-audit-lookup.open-millis = __UNSET__").exists(
        _.contains("query-audit-lookup.open-millis: still __UNSET__")
      )
    )
    val (s, _) = loadSettings()
    assert(s.resilience.keySet == ResilienceSettings.Dependencies.map(_._1).toSet)
    assert(s.resilience("graph-rag-workflow").isolation.isEmpty)
    assert(s.resilience("evidence-lookup").isolation.contains(Isolation(1000L, 16)))
  }
}
