package scholarchain.services.api

import java.time.Instant
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.http.{ApiResponse, IdGenerator}
import scholarchain.services.api.jobs.{JobRecord, JobRecordCodec, JobStage, JobState}
import scholarchain.services.api.query.QueryRequestParser
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports.{JobStatus, StorageError}

/**
 * Phase 11 repair R3 (human decision: durable registry). Idempotency-Key bindings and job records
 * live in storage's shared job registry, so two service tasks behave as one service: a retry that
 * lands on the other task replays, `GET /v1/jobs/{id}` works on either task, a reused key is 409 on
 * either task, and registry failures are typed errors with trace IDs. Two [[TestApi]] instances
 * stand for two ECS tasks; they share one `InMemoryJobRegistry.Store` (DynamoDB single-item
 * semantics) and nothing else.
 */
class JobRegistryApiSpec extends AnyFunSuite {

  /** IDs of a second task: its own query, session, request, and trace IDs. */
  final class TaskIds(prefix: String) extends IdGenerator {
    private val n = new AtomicInteger()
    def requestId(): String = s"$prefix-req-${n.incrementAndGet()}"
    def traceId(): String = f"${n.incrementAndGet() + 0xb000}%032x"
    def queryId(): String = s"$prefix-q-${n.incrementAndGet()}"
    def sessionId(): String = s"$prefix-s-${n.incrementAndGet()}"
  }

  private val Json = "Content-Type" -> "application/json"
  private def keyed(k: String) = Seq(Json, "Idempotency-Key" -> k)
  private def replayed(r: ApiResponse) = r.header(routes.Render.ReplayedHeader).contains("true")
  private def error(r: ApiResponse) = json(r)("error")

  /** Two tasks over one shared registry store. */
  private def twoTasks[A](overrides: String = "")(
      f: (TestApi, TestApi, InMemoryJobRegistry.Store) => A
  ): A = {
    val store = new InMemoryJobRegistry.Store
    val s = loadSettings(overrides)._1.registry
    val a = new TestApi(overrides, registry = Some(InMemoryJobRegistry(s, store)))
    val b = new TestApi(
      overrides,
      registry = Some(InMemoryJobRegistry(s, store)),
      ids = new TaskIds("b")
    )
    try f(a, b, store)
    finally { a.close(); b.close() }
  }

  /** One task over a registry store the test can fault. */
  private def oneTask[A](
      overrides: String = ""
  )(f: (TestApi, InMemoryJobRegistry.Store) => A): A = {
    val store = new InMemoryJobRegistry.Store
    val api = new TestApi(
      overrides,
      registry = Some(InMemoryJobRegistry(loadSettings(overrides)._1.registry, store))
    )
    try f(api, store)
    finally api.close()
  }

  test("a SYNC retry with the same Idempotency-Key on task B replays task A's job") {
    twoTasks() { (a, b, _) =>
      val body = """{"question": "Who coauthored with Ada?", "mode": "SYNC"}"""
      val first = a.post(body, keyed("idem-two-tasks"))
      val retry = b.post(body, keyed("idem-two-tasks"))
      assert(first.status == 200, first.body)
      assert(retry.status == 200, retry.body)
      assert(!replayed(first) && replayed(retry))
      assert(json(retry) == json(first), "the replay is the original answer, unchanged")
      assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0, "one run, on task A only")
    }
  }

  test("an ASYNC retry on task B returns task A's job reference without a second run") {
    twoTasks() { (a, b, _) =>
      val body = """{"question": "async two tasks?", "mode": "ASYNC"}"""
      val first = a.post(body, keyed("idem-async-two"))
      val jobId = json(first)("jobId").str
      a.awaitTerminal(jobId)
      val retry = b.post(body, keyed("idem-async-two"))
      assert(first.status == 202 && retry.status == 202, retry.body)
      assert(replayed(retry) && json(retry)("jobId").str == jobId)
      assert(b.workflow.calls.get == 0)
    }
  }

  test("GET /v1/jobs/{id} and its result on task B find a job task A ran") {
    twoTasks() { (a, b, _) =>
      val r = a.post("""{"question": "found anywhere?", "mode": "ASYNC"}""")
      val jobId = json(r)("jobId").str
      val onA = a.awaitTerminal(jobId)
      val onB = b.awaitTerminal(jobId)
      assert(onA("state").str == "SUCCEEDED")
      assert(onB == onA, "both tasks read the one record")
      val result = b.get(s"/v1/jobs/$jobId/result")
      assert(result.status == 200, result.body)
      assert(json(result)("queryId").str == jobId)
      assert(json(result)("answer")("claims").arr.nonEmpty)
      assert(b.get("/v1/jobs/q-unknown").status == 404)
    }
  }

  test("the same Idempotency-Key with a different body on task B is 409 and starts nothing") {
    twoTasks() { (a, b, _) =>
      val first = a.post("""{"question": "original?", "mode": "ASYNC"}""", keyed("idem-reuse-b"))
      assert(first.status == 202)
      a.awaitTerminal(json(first)("jobId").str)
      val reuse = b.post("""{"question": "different?", "mode": "ASYNC"}""", keyed("idem-reuse-b"))
      assert(reuse.status == 409, reuse.body)
      assert(error(reuse)("code").str == "IDEMPOTENCY_KEY_REUSED")
      assert(error(reuse)("traceId").str.nonEmpty)
      assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0)
    }
  }

  test("a SYNC replay on task B while task A still runs the job waits for A's answer") {
    twoTasks() { (a, b, _) =>
      val gate = a.workflow.block()
      val body = """{"question": "still running?", "mode": "SYNC"}"""
      val pool = Executors.newFixedThreadPool(2)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
      try {
        val onA = Future(a.post(body, keyed("idem-wait")))
        assert(a.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
        val onB = Future(b.post(body, keyed("idem-wait")))
        Thread.sleep(150) // B is polling the registry: the job is RUNNING on A
        assert(!onB.isCompleted)
        gate.countDown()
        val (ra, rb) = (Await.result(onA, 30.seconds), Await.result(onB, 30.seconds))
        assert(ra.status == 200 && rb.status == 200, s"${ra.body} ${rb.body}")
        assert(replayed(rb) && json(rb) == json(ra))
        assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0)
      } finally pool.shutdownNow()
    }
  }

  test("concurrent identical keyed requests spread over two tasks make one job and one run") {
    twoTasks("scholarchain.api.jobs.worker-threads = 2") { (a, b, _) =>
      val gate = a.workflow.block()
      b.workflow.gate = a.workflow.gate
      val body = """{"question": "spread?", "mode": "ASYNC"}"""
      val pool = Executors.newFixedThreadPool(12)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
      try {
        val fs =
          (0 until 12).map(i => Future((if (i % 2 == 0) a else b).post(body, keyed("idem-spread"))))
        val rs = Await.result(Future.sequence(fs.toVector), 30.seconds)
        gate.countDown()
        assert(rs.forall(_.status == 202), rs.map(r => s"${r.status} ${r.body}").mkString("\n"))
        val ids = rs.map(r => json(r)("jobId").str).distinct
        assert(ids.size == 1, ids)
        assert(rs.count(r => !replayed(r)) == 1, "exactly one original")
        a.awaitTerminal(ids.head)
        assert(a.workflow.calls.get + b.workflow.calls.get == 1)
      } finally pool.shutdownNow()
    }
  }

  test("a key whose first request stopped before its job was created is run by the retry") {
    // Task A claimed the key and stopped (for example its ECS task was replaced) before it created
    // the job record: the binding names a job that does not exist. The retry on task B creates that
    // job under the bound ID and runs it, exactly once.
    twoTasks() { (a, b, store) =>
      val body = """{"question": "orphaned key?", "mode": "SYNC"}"""
      val fp = new QueryRequestParser(a.settings.query, a.settings.ids)
        .parse(body.getBytes("UTF-8"))
        .fold(e => fail(e.toString), _.fingerprint)
      val raw = InMemoryJobRegistry(a.settings.registry, store)
      try assert(raw.claim("idem-orphan", fp, "q-orphan", Instant.now()).isRight)
      finally raw.close()
      val retry = b.post(body, keyed("idem-orphan"))
      assert(retry.status == 200, retry.body)
      assert(json(retry)("jobId").str == "q-orphan")
      assert(b.workflow.calls.get == 1 && a.workflow.calls.get == 0)
      val again = a.post(body, keyed("idem-orphan"))
      assert(again.status == 200 && replayed(again) && json(again) == json(retry))
      assert(a.workflow.calls.get == 0)
    }
  }

  test(
    "a job left RUNNING by a stopped task is FAILED with TIMEOUT on any task after its deadline"
  ) {
    twoTasks() { (a, b, store) =>
      val past = Instant.now().minusSeconds(60)
      val record = JobRecord(
        "q-stranded",
        "q-stranded",
        "s-stranded",
        QueryMode.Async,
        JobState.Running,
        JobStage.Workflow,
        past,
        Some(past),
        None,
        past.plusSeconds(10),
        None,
        None,
        "sha256:" + "0" * 64
      )
      val raw = InMemoryJobRegistry(a.settings.registry, store)
      try
        assert(
          raw
            .createJob("q-stranded", JobStatus.Running, JobRecordCodec.encode(record), past)
            .isRight
        )
      finally raw.close()
      val r = b.get("/v1/jobs/q-stranded")
      assert(r.status == 200, r.body)
      assert(json(r)("state").str == "FAILED")
      assert(json(r)("error")("code").str == "TIMEOUT")
      assert(json(a.get("/v1/jobs/q-stranded"))("state").str == "FAILED", "and so for every task")
    }
  }

  test("a registry timeout is 504 TIMEOUT with a trace ID; the refused query keeps no slot") {
    val o =
      """scholarchain.storage-loader.job-registry.timeout-ms = 150
        |scholarchain.storage-loader.job-registry.api-call-timeout-ms = 100
        |scholarchain.api.jobs.worker-threads = 1
        |scholarchain.api.jobs.queue-capacity = 1""".stripMargin
    oneTask(o) { (api, store) =>
      store.delayMillis = 400
      (1 to 3).foreach { _ =>
        val r = api.post("""{"question": "slow registry?", "mode": "ASYNC"}""")
        assert(r.status == 504, r.body)
        assert(error(r)("code").str == "TIMEOUT")
        assert(error(r)("traceId").str.matches("[0-9a-f]{32}"))
        assert(!r.body.contains("job-registry.timeout") && !r.body.contains("ms (outcome"))
      }
      val k = api.post("""{"question": "slow keyed?", "mode": "ASYNC"}""", keyed("idem-slow"))
      assert(k.status == 504 && error(k)("code").str == "TIMEOUT", k.body)
      store.delayMillis = 0
      Thread.sleep(500) // abandoned registry calls end
      // two slots: three refused queries gave theirs back
      val ok = (1 to 2).map(i => api.post(s"""{"question": "ok $i?", "mode": "ASYNC"}"""))
      assert(ok.forall(_.status == 202), ok.map(_.body))
      assert(api.workflow.calls.get <= 2)
    }
  }

  test("a throttled registry is 503 DOWNSTREAM_UNAVAILABLE with Retry-After; a failing one 502") {
    oneTask() { (api, store) =>
      val throttle =
        StorageError.Transient("PutItem", "HTTP 400 ThrottlingException: rate exceeded")
      (1 to 20).foreach(_ => store.failures.add(throttle))
      val t = api.post("""{"question": "throttled?", "mode": "ASYNC"}""")
      assert(t.status == 503, t.body)
      assert(error(t)("code").str == "DOWNSTREAM_UNAVAILABLE")
      assert(t.header("Retry-After").contains("1"))
      assert(!t.body.contains("ThrottlingException"), "no store message")
      store.failures.clear()

      val denied =
        StorageError.Permanent("GetItem", "AccessDeniedException: arn:aws:iam::123456789012:role/x")
      store.failures.add(denied)
      val g = api.get("/v1/jobs/q-1")
      assert(g.status == 502, g.body)
      assert(error(g)("code").str == "DOWNSTREAM_FAILURE")
      assert(!g.body.contains("arn:aws") && !g.body.contains("AccessDenied"))
      assert(error(g)("traceId").str.nonEmpty)
    }
  }

  test("a failing registry opens its circuit: 503 CIRCUIT_OPEN, and readyz reports it DOWN") {
    val o = "scholarchain.api.resilience.job-registry.failure-threshold = 2"
    oneTask(o) { (api, store) =>
      val denied = StorageError.Permanent("GetItem", "AccessDeniedException")
      (1 to 4).foreach(_ => store.failures.add(denied))
      assert(api.get("/v1/jobs/q-1").status == 502)
      assert(api.get("/v1/jobs/q-2").status == 502)
      val open = api.post("""{"question": "open?", "mode": "ASYNC"}""")
      assert(open.status == 503, open.body)
      assert(error(open)("code").str == "CIRCUIT_OPEN" && open.header("Retry-After").isDefined)
      store.failures.clear()
      val ready = api.get("/readyz", auth = false)
      assert(ready.status == 503)
      val check = json(ready)("checks").arr.find(_("name").str == "job-registry").get
      assert(check("status").str == "DOWN" && check("reason").str == "CIRCUIT_OPEN")
    }
  }

  test("readyz probes the job registry: a failing registry is DOWN with a closed reason") {
    oneTask() { (api, store) =>
      val up = json(api.get("/readyz", auth = false))("checks").arr
      assert(up.exists(c => c("name").str == "job-registry" && c("status").str == "UP"))
      store.failures.add(StorageError.Permanent("GetItem", "ResourceNotFoundException: table"))
      val down = api.get("/readyz", auth = false)
      assert(down.status == 503)
      val c = json(down)("checks").arr.find(_("name").str == "job-registry").get
      assert(c("status").str == "DOWN" && c("reason").str == "FAILED")
      assert(!down.body.contains("ResourceNotFound"))
    }
  }

  test("a generated job ID already in use is 500 INTERNAL and the existing job is untouched") {
    val store = new InMemoryJobRegistry.Store
    val s = loadSettings()._1.registry
    val fixed = new IdGenerator {
      private val inner = new SequentialIds
      def requestId(): String = inner.requestId()
      def traceId(): String = inner.traceId()
      def queryId(): String = "q-same"
      def sessionId(): String = inner.sessionId()
    }
    val api = new TestApi(registry = Some(InMemoryJobRegistry(s, store)), ids = fixed)
    try {
      val first = api.post("""{"question": "first?", "mode": "ASYNC"}""")
      assert(first.status == 202)
      val before = api.awaitTerminal("q-same")
      val second = api.post("""{"question": "second?", "mode": "ASYNC"}""", keyed("idem-same"))
      assert(second.status == 500, second.body)
      assert(error(second)("code").str == "INTERNAL")
      assert(json(api.get("/v1/jobs/q-same")) == before)
      assert(api.workflow.calls.get == 1)
      // the key given back: with a fresh ID generator the same key runs as an original
      val other =
        new TestApi(registry = Some(InMemoryJobRegistry(s, store)), ids = new TaskIds("c"))
      try {
        val retry = other.post("""{"question": "second?", "mode": "ASYNC"}""", keyed("idem-same"))
        assert(retry.status == 202 && !replayed(retry), retry.body)
      } finally other.close()
    } finally api.close()
  }

  test("a query refused for capacity writes nothing to the registry") {
    oneTask("scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1") {
      (api, store) =>
        val gate = api.workflow.block()
        assert(api.post("""{"question": "fill 1", "mode": "ASYNC"}""").status == 202)
        assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
        assert(api.post("""{"question": "fill 2", "mode": "ASYNC"}""").status == 202)
        val items = store.snapshot.size
        val refused = api.post("""{"question": "keyed", "mode": "ASYNC"}""", keyed("idem-full"))
        val plain = api.post("""{"question": "plain", "mode": "ASYNC"}""")
        assert(refused.status == 429 && plain.status == 429)
        assert(store.snapshot.size == items, "no key binding and no job record")
        gate.countDown()
    }
  }

  test("closing the application closes the registry it runs on") {
    val store = new InMemoryJobRegistry.Store
    val registry = InMemoryJobRegistry(loadSettings()._1.registry, store)
    val api = new TestApi(registry = Some(registry))
    assert(registry.getJob("q-x", Instant.now()).isRight)
    api.close()
    assert(registry.getJob("q-x", Instant.now()).isLeft, "a closed registry takes no calls")
  }

  test("a job record is stored as api-job-record-v1 and read back unchanged") {
    oneTask() { (api, store) =>
      val r = api.post("""{"question": "stored?", "mode": "SYNC"}""")
      assert(r.status == 200, r.body)
      val jobId = json(r)("jobId").str
      val payload = store.snapshot.values
        .find(_.string("jobId").contains(jobId))
        .flatMap(_.string("payload"))
        .getOrElse(fail("no job item"))
      assert(payload.contains(JobRecordCodec.Schema))
      assert(!payload.contains(TestKey), "the API key is never stored")
      assert(!payload.contains("X-Api-Key"))
      val raw = InMemoryJobRegistry(api.settings.registry, store)
      try {
        val stored = raw.getJob(jobId, Instant.now()).toOption.flatten.get
        val decoded = JobRecordCodec.decode(stored).fold(e => fail(e), identity)
        assert(decoded.state == JobState.Succeeded && decoded.outcome.flatMap(_.answer).isDefined)
        assert(JobRecordCodec.decode(stored.copy(payload = "{}")) == Left("MalformedJobRecord"))
        assert(
          JobRecordCodec.decode(stored.copy(jobId = "q-other")) == Left("MalformedJobRecord"),
          "a payload never describes another job"
        )
      } finally raw.close()
    }
  }
}
