package scholarchain.tests.adversarial.api

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.http.ApiResponse
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports.*
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial categories 18 and 19, after repair R3 (durable job registry): two service
 * tasks are one service. Two `ApiApplication`s (each its own executor, guard, ID generator, and
 * registry call pool) share one `InMemoryJobRegistry.Store` (storage's DynamoDB single-item
 * semantics) and nothing else, standing for two ECS tasks over the one DynamoDB table.
 *
 * Requirements (services QueryService and RegistryJobs scaladoc; spec "Idempotency-Key support for
 * POST operations", "typed errors with trace IDs"):
 *   - R-ADV18-XTASK-REPLAY a retry with the same Idempotency-Key on task B replays task A's job
 *     (SYNC: the identical answer; ASYNC: the same job ID) and runs nothing on B.
 *   - R-ADV18-XTASK-GET `GET /v1/jobs/{id}` and its result on task B find a job task A created.
 *   - R-ADV18-XTASK-REUSE a different body under that key on task B is 409 IDEMPOTENCY_KEY_REUSED,
 *     and starts nothing on either task.
 *   - R-ADV19-REGISTRY a registry Timeout is 504 TIMEOUT, Throttled is 503 DOWNSTREAM_UNAVAILABLE
 *     with Retry-After, StoreFailure is 502 DOWNSTREAM_FAILURE; each carries a 32-hex trace ID that
 *     matches the response header, and no registry message, class name, or stack frame; the
 *     workflow never runs; a key whose submission failed is not left bound to a job that never ran.
 *
 * Owner of the code under test: service-engineer (RegistryJobs, QueryService, JobService);
 * storage-engineer (JobRegistry).
 */
class CrossTaskRegistrySpec extends AnyFunSuite {

  private def replayed(r: ApiResponse): Boolean = r.header("Idempotent-Replayed").contains("true")

  /** Two tasks over one shared registry store; B's IDs never collide with A's. */
  private def twoTasks[A](f: (Api, Api, InMemoryJobRegistry.Store) => A): A = {
    val store = new InMemoryJobRegistry.Store
    val s = load()._1.registry
    val a = new Api(registry = Some(InMemoryJobRegistry(s, store)))
    val b = new Api(ids = new PrefixedIds("b"), registry = Some(InMemoryJobRegistry(s, store)))
    try f(a, b, store)
    finally { a.close(); b.close() }
  }

  test("R-ADV18-XTASK-REPLAY: a SYNC retry on task B returns task A's answer; B runs nothing") {
    twoTasks { (a, b, _) =>
      val body = """{"question": "Who coauthored with Ada?", "mode": "SYNC"}"""
      val first = a.postKeyed(body, "idem-x-sync")
      val retry = b.postKeyed(body, "idem-x-sync")
      assert(first.status == 200, first.body)
      assert(retry.status == 200, retry.body)
      assert(!replayed(first) && replayed(retry))
      assert(json(retry) == json(first), "the replay is A's stored answer, unchanged")
      assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0)
    }
  }

  test("R-ADV18-XTASK-REPLAY: an ASYNC retry on task B returns A's job ID without a second run") {
    twoTasks { (a, b, _) =>
      val body = """{"question": "async across tasks?", "mode": "ASYNC"}"""
      val first = a.postKeyed(body, "idem-x-async")
      assert(first.status == 202, first.body)
      val jobId = json(first)("jobId").str
      a.awaitTerminal(jobId)
      // whitespace and key order do not matter on the other task either
      val retry =
        b.postKeyed("""{ "mode" : "ASYNC", "question":"async across tasks?" }""", "idem-x-async")
      assert(retry.status == 202, retry.body)
      assert(replayed(retry) && json(retry)("jobId").str == jobId)
      assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0)
      // and back on A: still the one job
      val again = a.postKeyed(body, "idem-x-async")
      assert(again.status == 202 && replayed(again) && json(again)("jobId").str == jobId)
    }
  }

  test("R-ADV18-XTASK-GET: GET /v1/jobs/{id} and its result on task B find A's job") {
    twoTasks { (a, b, _) =>
      val r = a.post("""{"question": "found on B?", "mode": "ASYNC"}""")
      assert(r.status == 202, r.body)
      val jobId = json(r)("jobId").str
      val onA = a.awaitTerminal(jobId)
      assert(onA("state").str == "SUCCEEDED")
      val onB = b.get(s"/v1/jobs/$jobId")
      assert(onB.status == 200, onB.body)
      assert(json(onB) == onA, "both tasks read the one record")
      val result = b.get(s"/v1/jobs/$jobId/result")
      assert(result.status == 200, result.body)
      assert(json(result)("queryId").str == jobId)
      assert(b.workflow.calls.get == 0)
      // a job ID that neither task created is 404 on both
      Seq(a, b).foreach(t => assert(t.get("/v1/jobs/q-999").status == 404))
    }
  }

  test("R-ADV18-XTASK-REUSE: the same key with a different body on task B is 409, no run") {
    twoTasks { (a, b, _) =>
      val first = a.postKeyed("""{"question": "original?", "mode": "ASYNC"}""", "idem-x-reuse")
      assert(first.status == 202, first.body)
      val jobId = json(first)("jobId").str
      a.awaitTerminal(jobId)
      Seq(
        """{"question": "different?", "mode": "ASYNC"}""",
        """{"question": "original?", "mode": "SYNC"}""",
        """{"question": "original?", "mode": "ASYNC", "sessionId": "s-b"}"""
      ).foreach { v =>
        val r = b.postKeyed(v, "idem-x-reuse")
        assert(r.status == 409, s"$v -> ${r.status} ${r.body}")
        assert(error(r)("code").str == "IDEMPOTENCY_KEY_REUSED", r.body)
        assert(error(r)("traceId").str.matches("[0-9a-f]{32}"), r.body)
        assert(!replayed(r))
      }
      assert(a.workflow.calls.get == 1 && b.workflow.calls.get == 0)
      assert(json(b.get(s"/v1/jobs/$jobId"))("state").str == "SUCCEEDED", "A's job is untouched")
    }
  }

  // ------------------------------------------------------------------ typed registry failures

  /**
   * A registry that returns a scripted [[RegistryError]] for the next calls of the named operations
   * (claim, lookup, release, createJob, getJob, transition) and otherwise delegates to storage's
   * in-process registry. The scripted messages carry canaries that must never reach a response.
   */
  final private class FaultyRegistry(inner: JobRegistry & AutoCloseable)
      extends JobRegistry
      with AutoCloseable {
    val faults = new ConcurrentLinkedQueue[(String, RegistryError)]()
    val calls = new ConcurrentLinkedQueue[String]()
    private def scripted[A](op: String)(real: => Either[RegistryError, A]) = {
      calls.add(op)
      faults.synchronized {
        val next = Option(faults.peek()).filter(_._1 == op)
        next.foreach(_ => faults.poll())
        next.map(_._2)
      } match {
        case Some(e) => Left(e)
        case None    => real
      }
    }
    def claim(key: String, fp: String, jobId: String, now: Instant) =
      scripted("claim")(inner.claim(key, fp, jobId, now))
    def lookup(key: String, now: Instant) = scripted("lookup")(inner.lookup(key, now))
    def release(entry: IdempotencyEntry, now: Instant) =
      scripted("release")(inner.release(entry, now))
    def createJob(jobId: String, status: JobStatus, payload: String, now: Instant) =
      scripted("createJob")(inner.createJob(jobId, status, payload, now))
    def getJob(jobId: String, now: Instant) = scripted("getJob")(inner.getJob(jobId, now))
    def transition(jobId: String, v: Long, to: JobStatus, payload: String, now: Instant) =
      scripted("transition")(inner.transition(jobId, v, to, payload, now))
    def close(): Unit = inner.close()
  }

  private val Canary = "ADV-REGISTRY-CANARY arn:aws:iam::123456789012:role/registry"

  private val cases: Vector[(String, String => RegistryError, Int, String)] = Vector(
    ("Timeout", op => RegistryError.Timeout(op, 1234567L), 504, "TIMEOUT"),
    (
      "Throttled",
      op => RegistryError.Throttled(op, s"ProvisionedThroughputExceededException $Canary"),
      503,
      "DOWNSTREAM_UNAVAILABLE"
    ),
    (
      "StoreFailure",
      op => RegistryError.StoreFailure(op, s"AccessDeniedException $Canary"),
      502,
      "DOWNSTREAM_FAILURE"
    )
  )

  private def withFaulty[A](f: (Api, FaultyRegistry) => A): A = {
    val reg = new FaultyRegistry(InMemoryJobRegistry(load()._1.registry))
    val api = new Api(registry = Some(reg))
    try f(api, reg)
    finally api.close()
  }

  private def assertTypedFailure(r: ApiResponse, status: Int, code: String, kind: String): Unit = {
    assert(r.status == status, s"$kind -> ${r.status} ${r.body}")
    val e = error(r)
    assert(e("code").str == code, s"$kind -> ${r.body}")
    val trace = e("traceId").str
    assert(trace.matches("[0-9a-f]{32}"), s"$kind: trace ID '$trace'")
    assert(r.header("X-Trace-Id").contains(trace), s"$kind: header ${r.headers}")
    if (kind == "Throttled") assert(r.header("Retry-After").contains("1"), s"${r.headers}")
    val text = r.body + r.headers.mkString
    Seq(
      "ADV-REGISTRY-CANARY",
      "arn:aws",
      "Exception",
      "RegistryError",
      "1234567",
      "outcome unknown",
      "\tat "
    ).foreach(x => assert(!text.contains(x), s"$kind response leaks '$x': $text"))
  }

  test("R-ADV19-REGISTRY: a failing claim of a keyed query is a typed error; nothing runs") {
    cases.foreach { case (kind, err, status, code) =>
      withFaulty { (api, reg) =>
        reg.faults.add("claim" -> err("claim"))
        val body = """{"question": "keyed failure?", "mode": "ASYNC"}"""
        val r = api.postKeyed(body, s"idem-fail-$kind")
        assertTypedFailure(r, status, code, kind)
        assert(api.workflow.calls.get == 0, kind)
        // the key was never bound: the retry runs as an original
        val retry = api.postKeyed(body, s"idem-fail-$kind")
        assert(retry.status == 202 && !replayed(retry), s"$kind retry: ${retry.body}")
        api.awaitTerminal(json(retry)("jobId").str)
        assert(api.workflow.calls.get == 1, kind)
      }
    }
  }

  test("R-ADV19-REGISTRY: a failing job create is a typed error; the key is given back") {
    cases.foreach { case (kind, err, status, code) =>
      withFaulty { (api, reg) =>
        reg.faults.add("createJob" -> err("createJob"))
        val body = """{"question": "create failure?", "mode": "ASYNC"}"""
        val r = api.postKeyed(body, s"idem-create-$kind")
        assertTypedFailure(r, status, code, kind)
        assert(api.workflow.calls.get == 0, kind)
        val retry = api.postKeyed(body, s"idem-create-$kind")
        assert(retry.status == 202 && !replayed(retry), s"$kind retry: ${retry.body}")
        api.awaitTerminal(json(retry)("jobId").str)
        assert(api.workflow.calls.get == 1, s"$kind: exactly one run, by the retry")
      }
    }
  }

  test("R-ADV19-REGISTRY: an unkeyed query whose create fails is a typed error and runs nothing") {
    cases.foreach { case (kind, err, status, code) =>
      withFaulty { (api, reg) =>
        reg.faults.add("createJob" -> err("createJob"))
        val r = api.post("""{"question": "unkeyed failure?", "mode": "SYNC"}""")
        assertTypedFailure(r, status, code, kind)
        assert(api.workflow.calls.get == 0, kind)
      }
    }
  }

  test("R-ADV19-REGISTRY: a failing job read on GET /v1/jobs/{id} and /result is a typed error") {
    cases.foreach { case (kind, err, status, code) =>
      withFaulty { (api, reg) =>
        val a = api.post("""{"question": "read me", "mode": "ASYNC"}""")
        val jobId = json(a)("jobId").str
        api.awaitTerminal(jobId)
        reg.faults.add("getJob" -> err("getJob"))
        assertTypedFailure(api.get(s"/v1/jobs/$jobId"), status, code, kind)
        reg.faults.add("getJob" -> err("getJob"))
        assertTypedFailure(api.get(s"/v1/jobs/$jobId/result"), status, code, kind)
        // the failure is not cached: the next read succeeds
        val ok = api.get(s"/v1/jobs/$jobId")
        assert(ok.status == 200 && json(ok)("state").str == "SUCCEEDED", s"$kind: ${ok.body}")
      }
    }
  }

  test("R-ADV19-REGISTRY: a failing key lookup while admission is full is a typed error") {
    // QueryService: without a free slot a keyed request looks its key up (a bound key replays).
    cases.foreach { case (kind, err, status, code) =>
      val reg = new FaultyRegistry(InMemoryJobRegistry(load()._1.registry))
      val api = new Api(
        "scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1",
        registry = Some(reg)
      )
      try {
        val gate = api.workflow.block()
        assert(api.post("""{"question": "f1", "mode": "ASYNC"}""").status == 202)
        assert(api.workflow.started.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
        assert(api.post("""{"question": "f2", "mode": "ASYNC"}""").status == 202)
        reg.faults.add("lookup" -> err("lookup"))
        val r = api.postKeyed("""{"question": "full lookup?", "mode": "ASYNC"}""", s"idem-l-$kind")
        assertTypedFailure(r, status, code, kind)
        gate.countDown()
        assert(api.workflow.calls.get <= 2, kind)
      } finally api.close()
    }
  }
}
