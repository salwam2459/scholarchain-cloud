package scholarchain.tests.adversarial.api

import java.time.Instant

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.config.JobRegistrySettings
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports.*
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial category 19, repair round 3 finding N6: job-registry expiries cannot
 * overflow. Storage bounds both retentions at 2592000 s at load, and a registry built without the
 * loader computes every expiry overflow-safely (InvalidRequest before any store call, never a
 * StoreFailure, never an exception). Owners of the code under test: storage-engineer
 * (JobRegistrySettings, ItemStoreJobRegistry); service-engineer (RegistryJobs, QueryService).
 *
 * The storage module suite covers the loader bound for 2592001 and Long.MaxValue against its own
 * fixture, and claim and createJob overflow on one registry. This suite extends it:
 *
 *   - R-ADV19-EXPIRY-LOAD: storage's loader, applied to the section the services example ships,
 *     refuses Long.MaxValue, values past the Long range, and malformed numbers for both retentions,
 *     each naming its key; it accepts the exact bound.
 *   - R-ADV19-EXPIRY-OP: under settings built without the loader, a transition of a job another
 *     (bounded) task created is InvalidRequest and leaves the job unchanged; the store sees no
 *     write.
 *   - R-ADV19-EXPIRY-API: a durable API over such a registry answers a keyed or unkeyed query with
 *     a typed 500 INTERNAL carrying a trace ID and no registry detail, and never runs the workflow.
 */
class RegistryExpirySpec extends AnyFunSuite {

  private val Root = JobRegistrySettings.Root
  private val Max = JobRegistrySettings.MaxRetentionSeconds

  /** The registry section exactly as the services example ships it. */
  private val shipped: Config = ConfigFactory.parseString(configText("")).resolve()

  private def loadWith(edits: (String, String)*) =
    JobRegistrySettings.fromConfig(
      edits.foldLeft(shipped) { case (c, (k, v)) =>
        c.withValue(s"$Root.$k", ConfigValueFactory.fromAnyRef(v))
      },
      Vector.empty
    )

  test("R-ADV19-EXPIRY-LOAD: precondition: the shipped section loads directly through storage") {
    val s = loadWith()
    assert(s.isRight, s)
    assert(s.toOption.get.jobRetentionSeconds <= Max)
  }

  test("R-ADV19-EXPIRY-LOAD: out-of-range and malformed retentions are refused naming the key") {
    val hostile = Vector(
      Long.MaxValue.toString,
      (Long.MaxValue - 1).toString,
      "9223372036854775808",
      "18446744073709551615",
      (Max + 1).toString,
      "-1",
      "0",
      "2592000.5",
      "2.592e6",
      "0x278D00",
      "2592000s",
      "+2592001"
    )
    val bad = for {
      k <- Vector("idempotency-retention-seconds", "job-retention-seconds")
      v <- hostile
      // keep idempotency <= job retention satisfied by raising job retention to the bound when the
      // idempotency key is the one under test, so the edited key is the only possible cause
      edits =
        if (k == "idempotency-retention-seconds")
          Seq(k -> v, "job-retention-seconds" -> Max.toString)
        else Seq(k -> v, "idempotency-retention-seconds" -> "1")
      r = loadWith(edits*)
      if !r.left.toOption.exists(_.exists(_.startsWith(s"$Root.$k")))
    } yield s"$k = $v -> $r"
    assert(bad.isEmpty, bad.mkString("\n"))
  }

  test("R-ADV19-EXPIRY-LOAD: the exact bound loads, and its expiry is now + 30 days") {
    val s = loadWith(
      "idempotency-retention-seconds" -> Max.toString,
      "job-retention-seconds" -> Max.toString
    ).fold(e => fail(e.mkString("; ")), identity)
    val reg = InMemoryJobRegistry(s)
    try {
      val t0 = Instant.parse("2026-11-13T00:00:00Z")
      reg.claim("idem-bound", "sha256:" + "a" * 64, "job-bound", t0) match {
        case Right(c) => assert(c.entry.expiresAt == t0.plusSeconds(Max), c)
        case other    => fail(s"claim at the bound: $other")
      }
    } finally reg.close()
  }

  // ------------------------------------------------------------------ registry operations

  private val T0 = Instant.parse("2026-11-13T10:00:00Z")

  private def bounded: JobRegistrySettings = load()._1.registry

  /** Settings built without the loader, as a composition bypassing it could: overflowing. */
  private def overflowing: JobRegistrySettings =
    bounded.copy(idempotencyRetentionSeconds = Long.MaxValue, jobRetentionSeconds = Long.MaxValue)

  private def invalid[A](what: String, e: Either[RegistryError, A]): Unit =
    assert(e.left.exists(_.isInstanceOf[RegistryError.InvalidRequest]), s"$what -> $e")

  test("R-ADV19-EXPIRY-OP: an overflowing transition of another task's job is InvalidRequest") {
    val store = new InMemoryJobRegistry.Store
    val good = InMemoryJobRegistry(bounded, store)
    val bad = InMemoryJobRegistry(overflowing, store)
    try {
      assert(good.createJob("job-x", JobStatus.Queued, "{}", T0).isRight)
      val before = store.snapshot
      invalid("transition", bad.transition("job-x", 1L, JobStatus.Running, "{}", T0))
      invalid("claim", bad.claim("idem-x", "sha256:" + "b" * 64, "job-y", T0))
      invalid("createJob", bad.createJob("job-y", JobStatus.Queued, "{}", T0))
      assert(store.snapshot == before, "no item was written or changed")
      // the bounded task still owns a working job
      val j = good.getJob("job-x", T0).toOption.flatten
      assert(j.map(_.version).contains(1L) && j.map(_.status).contains(JobStatus.Queued), j)
      assert(good.transition("job-x", 1L, JobStatus.Running, "{}", T0).isRight)
      // and reads by the overflowing task are unaffected (no expiry is computed)
      assert(bad.getJob("job-x", T0).toOption.flatten.map(_.version).contains(2L))
    } finally { good.close(); bad.close() }
  }

  test(
    "R-ADV19-EXPIRY-OP: a claim at the end of time is InvalidRequest even with bounded settings"
  ) {
    val atBound = loadWith(
      "idempotency-retention-seconds" -> Max.toString,
      "job-retention-seconds" -> Max.toString
    ).fold(e => fail(e.mkString("; ")), identity)
    val reg = InMemoryJobRegistry(atBound)
    try {
      Vector(Instant.MAX, Instant.MAX.minusSeconds(Max - 1)).foreach { now =>
        invalid(s"claim at $now", reg.claim("idem-end", "sha256:" + "c" * 64, "job-end", now))
        invalid(s"createJob at $now", reg.createJob("job-end", JobStatus.Queued, "{}", now))
      }
      // the latest start whose expiry (the last representable epoch second) fits still works
      val edge = Instant.ofEpochSecond(Instant.MAX.getEpochSecond - Max)
      assert(reg.createJob("job-edge", JobStatus.Queued, "{}", edge).isRight)
    } finally reg.close()
  }

  // ------------------------------------------------------------------ through the API

  test("R-ADV19-EXPIRY-API: a durable API over an overflowing registry fails typed, runs nothing") {
    val reg = InMemoryJobRegistry(overflowing)
    val api = new Api(registry = Some(reg))
    try {
      Vector(
        "keyed" -> api.postKeyed("""{"question": "overflow?", "mode": "ASYNC"}""", "idem-ovf"),
        "unkeyed sync" -> api.post("""{"question": "overflow?", "mode": "SYNC"}"""),
        "unkeyed async" -> api.post("""{"question": "overflow?", "mode": "ASYNC"}""")
      ).foreach { case (what, r) =>
        assert(r.status == 500, s"$what -> ${r.status} ${r.body}")
        val e = error(r)
        assert(e("code").str == "INTERNAL", s"$what -> ${r.body}")
        val trace = e("traceId").str
        assert(trace.matches("[0-9a-f]{32}") && r.header("X-Trace-Id").contains(trace), r.body)
        val text = r.body + r.headers.mkString
        Seq("InvalidRequest", "representable", "9223372036854775807", "Exception", "\tat ")
          .foreach(x => assert(!text.contains(x), s"$what leaks '$x': $text"))
      }
      assert(api.workflow.calls.get == 0, "no workflow ran")
    } finally api.close()
  }
}
