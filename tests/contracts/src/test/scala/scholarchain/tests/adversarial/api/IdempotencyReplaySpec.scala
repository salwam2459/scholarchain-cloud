package scholarchain.tests.adversarial.api

import java.time.Instant
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.http.ApiResponse
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial category 18: replayed workflow and idempotency on the Query and Jobs APIs
 * (spec "Idempotency-Key support for POST operations"; services QueryService contract: the same key
 * with the same normalized request replays the original job without a second workflow run, a
 * different request is 409 IDEMPOTENCY_KEY_REUSED, a refused submission keeps no key record). Owner
 * of the code under test: service-engineer.
 */
class IdempotencyReplaySpec extends AnyFunSuite {

  private def concurrently[A](n: Int)(f: Int => A): Vector[A] = {
    val pool = Executors.newFixedThreadPool(n)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    val go = new CountDownLatch(1)
    try {
      val fs = (0 until n).map(i => Future { go.await(10, TimeUnit.SECONDS); f(i) })
      go.countDown()
      Await.result(Future.sequence(fs.toVector), 30.seconds)
    } finally pool.shutdownNow()
  }

  private def replayed(r: ApiResponse): Boolean = r.header("Idempotent-Replayed").contains("true")

  test("R-ADV18-SYNC: a SYNC replay returns the identical body, marked replayed, with one run") {
    withApi() { api =>
      val body = """{"question": "Who coauthored with Ada?", "mode": "SYNC"}"""
      val first = api.postKeyed(body, "idem-sync-1")
      val second = api.postKeyed(body, "idem-sync-1")
      assert(first.status == 200, first.body)
      assert(second.status == 200, second.body)
      assert(!replayed(first))
      assert(replayed(second))
      assert(json(first) == json(second), "a replay must return the original answer unchanged")
      assert(api.workflow.calls.get == 1, "a replay must not run the workflow a second time")
    }
  }

  test("R-ADV18-NORM: whitespace and key order do not change the fingerprint (replay, one run)") {
    withApi() { api =>
      val a = api.postKeyed("""{"question":"q one?","mode":"ASYNC","sessionId":"s-x"}""", "idem-n")
      val b = api.postKeyed(
        "{\n  \"sessionId\" : \"s-x\",\n\t\"mode\":\"ASYNC\" ,  \"question\":\"q one?\"\n}",
        "idem-n"
      )
      assert(a.status == 202 && b.status == 202, s"${a.body} ${b.body}")
      assert(replayed(b))
      assert(json(a)("jobId") == json(b)("jobId"))
      api.awaitTerminal(json(a)("jobId").str)
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV18-REUSE: the same key with any changed field is 409 and starts nothing") {
    withApi() { api =>
      val original = """{"question": "q?", "mode": "ASYNC", "sessionId": "s-orig"}"""
      val first = api.postKeyed(original, "idem-reuse")
      assert(first.status == 202, first.body)
      val jobId = json(first)("jobId").str
      api.awaitTerminal(jobId)
      val variants = Vector(
        """{"question": "q? ", "mode": "ASYNC", "sessionId": "s-orig"}""",
        """{"question": "Q?", "mode": "ASYNC", "sessionId": "s-orig"}""",
        """{"question": "q?", "mode": "SYNC", "sessionId": "s-orig"}""",
        """{"question": "q?", "mode": "ASYNC", "sessionId": "s-other"}""",
        """{"question": "q?", "mode": "ASYNC"}""",
        """{"question": "q?", "mode": "ASYNC", "sessionId": "s-orig", "constraints": {"timeoutMillis": 7}}"""
      )
      variants.foreach { v =>
        val r = api.postKeyed(v, "idem-reuse")
        assert(r.status == 409, s"$v -> ${r.status} ${r.body}")
        assert(error(r)("code").str == "IDEMPOTENCY_KEY_REUSED", r.body)
        assert(!replayed(r))
      }
      assert(api.workflow.calls.get == 1, "no reuse attempt may run the workflow")
      // the original job is untouched and still replayable
      val again = api.postKeyed(original, "idem-reuse")
      assert(again.status == 202 && replayed(again) && json(again)("jobId").str == jobId)
      assert(json(api.get(s"/v1/jobs/$jobId"))("state").str == "SUCCEEDED")
      // a refused attempt leaves no job behind: only q-1 (the original) exists
      (2 to 1 + variants.size + 1).foreach { n =>
        assert(api.get(s"/v1/jobs/q-$n").status == 404, s"q-$n must not exist")
      }
    }
  }

  test("R-ADV18-CONC: 16 concurrent identical keyed requests make one job and one workflow run") {
    withApi("scholarchain.api.jobs.worker-threads = 2") { api =>
      val gate = api.workflow.block()
      val body = """{"question": "concurrent q?", "mode": "ASYNC"}"""
      val rs = concurrently(16)(_ => api.postKeyed(body, "idem-conc"))
      gate.countDown()
      assert(rs.forall(_.status == 202), rs.map(r => s"${r.status} ${r.body}").mkString("\n"))
      val jobIds = rs.map(r => json(r)("jobId").str).distinct
      assert(jobIds.size == 1, s"one job for one key, got $jobIds")
      assert(rs.count(r => !replayed(r)) == 1, "exactly one original; every other is a replay")
      api.awaitTerminal(jobIds.head)
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV18-CONC: concurrent different bodies under one key: one wins, the rest are 409") {
    withApi("scholarchain.api.jobs.worker-threads = 2") { api =>
      val gate = api.workflow.block()
      val rs = concurrently(12)(i =>
        api.postKeyed(s"""{"question": "variant $i?", "mode": "ASYNC"}""", "idem-race")
      )
      gate.countDown()
      val accepted = rs.filter(_.status == 202)
      val conflicts = rs.filter(_.status == 409)
      assert(accepted.size == 1, rs.map(r => s"${r.status} ${r.body}").mkString("\n"))
      assert(conflicts.size == 11)
      assert(conflicts.forall(r => error(r)("code").str == "IDEMPOTENCY_KEY_REUSED"))
      api.awaitTerminal(json(accepted.head)("jobId").str)
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV18-SYNC-CONC: concurrent SYNC replays wait for the one run and return its answer") {
    withApi("scholarchain.api.jobs.worker-threads = 2") { api =>
      val gate = api.workflow.block()
      val body = """{"question": "sync conc?", "mode": "SYNC"}"""
      val pool = Executors.newFixedThreadPool(8)
      implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
      try {
        val fs = (0 until 8).map(_ => Future(api.postKeyed(body, "idem-sync-conc")))
        assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        gate.countDown()
        val rs = Await.result(Future.sequence(fs.toVector), 30.seconds)
        assert(rs.forall(_.status == 200), rs.map(r => s"${r.status} ${r.body}").mkString("\n"))
        assert(rs.map(r => json(r)("queryId").str).distinct.size == 1)
        assert(rs.map(json).distinct.size == 1, "every replay carries the one stored answer")
        assert(api.workflow.calls.get == 1)
      } finally pool.shutdownNow()
    }
  }

  test("R-ADV18-CAP: a key refused with 429 keeps no record; the retry runs as an original") {
    withApi("scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1") {
      api =>
        val gate = api.workflow.block()
        assert(api.post("""{"question": "fill 1", "mode": "ASYNC"}""").status == 202)
        assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
        assert(api.post("""{"question": "fill 2", "mode": "ASYNC"}""").status == 202)
        val body = """{"question": "keyed", "mode": "ASYNC"}"""
        val refused = api.postKeyed(body, "idem-cap")
        assert(refused.status == 429, refused.body)
        assert(error(refused)("code").str == "CAPACITY_EXCEEDED")
        assert(refused.header("Retry-After").isDefined)
        gate.countDown()
        api.awaitTerminal("q-1")
        api.awaitTerminal("q-2")
        assert(api.get("/v1/jobs/q-3").status == 404, "the refused job must not be retained")
        val retry = api.postKeyed(body, "idem-cap")
        assert(retry.status == 202, retry.body)
        assert(!replayed(retry), "the refused attempt must not be replayed")
        api.awaitTerminal(json(retry)("jobId").str)
        assert(api.workflow.calls.get == 3)
    }
  }

  test(
    "R-ADV18-FULL: with every admission slot taken a 429 writes nothing; a bound key still replays"
  ) {
    // Phase 11 repair R3: the in-process idempotency record cap is gone; admission is bounded by
    // the executor slots (jobs.worker-threads + jobs.queue-capacity), reserved before any registry
    // write (QueryService step 2).
    val store = new InMemoryJobRegistry.Store
    val o = "scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1"
    val api = new Api(o, registry = Some(InMemoryJobRegistry(load(o)._1.registry, store)))
    try {
      val gate = api.workflow.block()
      val bodyA = """{"question": "a", "mode": "ASYNC"}"""
      val a = api.postKeyed(bodyA, "idem-full-a")
      assert(a.status == 202, a.body)
      assert(api.workflow.started.tryAcquire(5, TimeUnit.SECONDS))
      assert(api.post("""{"question": "fill", "mode": "ASYNC"}""").status == 202)
      val itemsBefore = store.snapshot.keySet
      val callsBefore = store.calls
      // full: a new key and an unkeyed request are refused and write nothing
      val b = api.postKeyed("""{"question": "b", "mode": "ASYNC"}""", "idem-full-b")
      assert(b.status == 429, b.body)
      assert(error(b)("code").str == "CAPACITY_EXCEEDED")
      assert(b.header("Retry-After").isDefined)
      assert(error(b)("traceId").str.nonEmpty)
      val plain = api.post("""{"question": "c", "mode": "ASYNC"}""")
      assert(plain.status == 429 && error(plain)("code").str == "CAPACITY_EXCEEDED", plain.body)
      assert(store.snapshot.keySet == itemsBefore, "a 429 writes no key binding and no job record")
      // full: the bound key still replays its job, and runs nothing
      val again = api.postKeyed(bodyA, "idem-full-a")
      assert(again.status == 202, again.body)
      assert(replayed(again) && json(again)("jobId").str == json(a)("jobId").str)
      // full: a bound key with another body is still 409, not 429
      val reuse = api.postKeyed("""{"question": "a2", "mode": "ASYNC"}""", "idem-full-a")
      assert(reuse.status == 409 && error(reuse)("code").str == "IDEMPOTENCY_KEY_REUSED")
      assert(store.snapshot.keySet == itemsBefore, "a replay and a 409 write nothing either")
      assert(store.calls > callsBefore, "the replay was answered from the registry")
      assert(api.workflow.calls.get == 1)
      gate.countDown()
      api.awaitTerminal(json(a)("jobId").str)
      api.awaitTerminal("q-2")
      // the refused key was never bound: once slots are free it runs as an original
      val retry = api.postKeyed("""{"question": "b", "mode": "ASYNC"}""", "idem-full-b")
      assert(retry.status == 202 && !replayed(retry), retry.body)
      api.awaitTerminal(json(retry)("jobId").str)
      assert(api.workflow.calls.get == 3)
    } finally api.close()
  }

  test("R-ADV18-FAILED: replaying a failed SYNC job returns its error and never reruns it") {
    withApi() { api =>
      api.workflow.throwMessage = Some("boom")
      val body = """{"question": "will fail", "mode": "SYNC"}"""
      val first = api.postKeyed(body, "idem-fail")
      api.workflow.throwMessage = None
      val second = api.postKeyed(body, "idem-fail")
      assert(first.status == 502, first.body)
      assert(second.status == first.status, second.body)
      assert(error(second)("code") == error(first)("code"))
      assert(error(second)("jobId") == error(first)("jobId"))
      assert(api.workflow.calls.get == 1, "a replay of a failed job must not start a new run")
    }
  }

  test("R-ADV18-EXPIRY: after idempotency retention the key is free for a new request") {
    val clock = new MovableClock(Instant.parse("2026-11-01T00:00:00Z"))
    val api = new Api(
      "scholarchain.storage-loader.job-registry.idempotency-retention-seconds = 2\n" +
        "scholarchain.storage-loader.job-registry.job-retention-seconds = 2",
      clock = clock
    )
    try {
      val a = api.postKeyed("""{"question": "first", "mode": "ASYNC"}""", "idem-exp")
      assert(a.status == 202)
      api.awaitTerminal("q-1")
      assert(api.postKeyed("""{"question": "other", "mode": "ASYNC"}""", "idem-exp").status == 409)
      clock.advanceSeconds(10)
      val b = api.postKeyed("""{"question": "other", "mode": "ASYNC"}""", "idem-exp")
      assert(b.status == 202, b.body)
      assert(!replayed(b) && json(b)("jobId").str != "q-1")
    } finally api.close()
  }

  test("R-ADV18-COLLIDE: a colliding generated query ID never overwrites or reruns a job") {
    val api = new Api(ids = new FixedQueryIds("q-same", "q-same"))
    try {
      val a = api.post("""{"question": "first", "mode": "ASYNC"}""")
      assert(a.status == 202)
      val before = api.awaitTerminal("q-same")
      val b = api.post("""{"question": "second", "mode": "ASYNC"}""")
      assert(b.status >= 400, s"a duplicate job ID must be refused: ${b.status} ${b.body}")
      val after = json(api.get("/v1/jobs/q-same"))
      assert(after == before, "the existing job record must be unchanged")
      assert(api.workflow.calls.get == 1)
      assert(!api.workflow.runs.toArray.exists(_.toString.contains("second")))
    } finally api.close()
  }

  test("R-ADV18-JOBS: repeated Jobs API reads are side-effect free and byte-identical") {
    withApi() { api =>
      val a = api.post("""{"question": "jobs replay", "mode": "ASYNC"}""")
      val jobId = json(a)("jobId").str
      api.awaitTerminal(jobId)
      val statuses = (1 to 5).map(_ => api.get(s"/v1/jobs/$jobId").body).distinct
      val results = (1 to 5).map(_ => api.get(s"/v1/jobs/$jobId/result").body).distinct
      assert(statuses.size == 1 && results.size == 1)
      assert(ujson.read(results.head)("queryId").str == jobId)
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV18-HDR: Idempotency-Key is honored only on POST /v1/query, never on GET routes") {
    withApi() { api =>
      val a = api.post("""{"question": "x", "mode": "ASYNC"}""")
      api.awaitTerminal(json(a)("jobId").str)
      val r = api.get(s"/v1/jobs/${json(a)("jobId").str}", Seq("Idempotency-Key" -> "idem-get"))
      assert(r.status == 200 && !replayed(r))
      // a key first seen on a GET is not recorded: a POST with it is an original
      val p = api.postKeyed("""{"question": "y", "mode": "ASYNC"}""", "idem-get")
      assert(p.status == 202 && !replayed(p))
    }
  }
}
