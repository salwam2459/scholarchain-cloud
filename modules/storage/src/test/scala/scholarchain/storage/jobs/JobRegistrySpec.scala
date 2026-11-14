package scholarchain.storage.jobs

import java.time.Instant
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}

import scala.jdk.CollectionConverters._

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.core.exception.ApiCallTimeoutException

import scholarchain.core.Sha256
import scholarchain.storage.config.JobRegistrySettings
import scholarchain.storage.dynamodb.DynamoDbItemStore
import scholarchain.storage.items.Expressions
import scholarchain.storage.ports._
import scholarchain.storage.ports.JobStatus._
import scholarchain.storage.retry.{Jitter, Retrier, Sleeper}

object JobRegistryFixtures {
  val Hocon: String =
    """scholarchain.storage-loader.job-registry {
      |  table = "JobRegistry"
      |  idempotency-retention-seconds = 600
      |  job-retention-seconds = 3600
      |  timeout-ms = 2000
      |  api-call-timeout-ms = 1500
      |  max-concurrent-calls = 8
      |  max-queued-calls = 64
      |  max-id-bytes = 128
      |  max-payload-bytes = 4096
      |  retry { max-attempts = 3, base-delay-ms = 1, max-delay-ms = 4 }
      |}
      |""".stripMargin

  def settings(overrides: String = ""): JobRegistrySettings =
    JobRegistrySettings
      .fromConfig(
        ConfigFactory
          .parseString(overrides)
          .withFallback(ConfigFactory.parseString(Hocon))
          .resolve(),
        Vector("QuerySession", "QueryAudit")
      )
      .fold(e => throw new IllegalArgumentException(e.mkString("; ")), identity)

  val T0: Instant = Instant.parse("2026-11-13T10:00:00Z")
  val Fp1: String = Sha256.contentHash("request-1")
  val Fp2: String = Sha256.contentHash("request-2")

  /** The test module's general in-memory ItemStore made atomic per call (DynamoDB semantics). */
  final class Synchronized(underlying: ItemStore) extends ItemStore {
    def get(t: String, k: ItemKey) = synchronized(underlying.get(t, k))
    def putIf(t: String, i: Item, c: Condition) = synchronized(underlying.putIf(t, i, c))
    def updateIf(t: String, k: ItemKey, s: Map[String, AttributeValue], c: Condition) =
      synchronized(underlying.updateIf(t, k, s, c))
    def batchPut(t: String, i: Vector[Item]) = synchronized(underlying.batchPut(t, i))
    def query(
        t: String,
        s: KeySchema,
        p: String,
        sp: Option[String],
        l: Int,
        a: Option[ItemKey]
    ) = synchronized(underlying.query(t, s, p, sp, l, a))
  }
}

/**
 * The registry contract, run against both stores: the fake's own store and the module's general
 * in-memory ItemStore. Every behaviour below is the contract services rely on.
 */
abstract class JobRegistryContract(label: String) extends AnyFunSuite {
  import JobRegistryFixtures._

  /** A registry and a hook that injects the next store failures. */
  def make(s: JobRegistrySettings): (ItemStoreJobRegistry, Seq[StorageError] => Unit)

  private def fresh(s: JobRegistrySettings = settings()) = make(s)

  private def right[A](e: Either[RegistryError, A]): A = e.fold(x => fail(x.describe), identity)

  // ---- Idempotency-Key

  test(s"$label: the first claim is Created; the same fingerprint again is Replayed") {
    val (r, _) = fresh()
    val c1 = right(r.claim("key-1", Fp1, "job-a", T0))
    assert(
      c1 == IdempotencyClaim.Created(
        IdempotencyEntry("key-1", Fp1, "job-a", T0, T0.plusSeconds(600))
      )
    )
    // A retry on another task proposes its own job ID; it gets the original job.
    val c2 = right(r.claim("key-1", Fp1, "job-b", T0.plusSeconds(5)))
    assert(c2 == IdempotencyClaim.Replayed(c1.entry), c2)
    assert(right(r.lookup("key-1", T0.plusSeconds(5))) == Some(c1.entry))
    r.close()
  }

  test(s"$label: the same key with a different fingerprint is a Conflict and keeps the binding") {
    val (r, _) = fresh()
    right(r.claim("key-1", Fp1, "job-a", T0))
    val c = r.claim("key-1", Fp2, "job-b", T0.plusSeconds(1))
    assert(c.left.exists(_.isInstanceOf[RegistryError.Conflict]), c)
    assert(right(r.lookup("key-1", T0.plusSeconds(1))).map(_.jobId) == Some("job-a"))
    r.close()
  }

  test(s"$label: a claim whose response was lost is still this caller's Created on retry") {
    val (r, inject) = fresh()
    right(r.claim("key-1", Fp1, "job-a", T0))
    // The same call repeated (same job ID and fingerprint) is the caller's own binding.
    assert(right(r.claim("key-1", Fp1, "job-a", T0)).isInstanceOf[IdempotencyClaim.Created])
    inject(Seq(StorageError.Transient("PutItem", "HTTP 500 InternalServerError: m")))
    assert(right(r.claim("key-2", Fp1, "job-c", T0)).isInstanceOf[IdempotencyClaim.Created])
    r.close()
  }

  test(s"$label: an expired binding no longer binds; the next claim takes the key over") {
    val (r, _) = fresh()
    right(r.claim("key-1", Fp1, "job-a", T0))
    val later = T0.plusSeconds(600) // expiresAt <= now: expired (TTL deletion is lazy)
    assert(right(r.lookup("key-1", later)) == None)
    val c = right(r.claim("key-1", Fp2, "job-b", later))
    assert(c.isInstanceOf[IdempotencyClaim.Created] && c.entry.jobId == "job-b", c)
    assert(right(r.lookup("key-1", later)).map(_.fingerprint) == Some(Fp2))
    r.close()
  }

  test(s"$label: release frees the key only for the binding it names; no item is deleted") {
    val (r, _) = fresh()
    val e = right(r.claim("key-1", Fp1, "job-a", T0)).entry
    assert(right(r.release(e.copy(jobId = "job-x"), T0)) == false)
    assert(right(r.lookup("key-1", T0)).isDefined)
    assert(right(r.release(e, T0)) == true)
    assert(right(r.release(e, T0)) == true, "a repeated release is still true")
    assert(right(r.lookup("key-1", T0)) == None)
    val c = right(r.claim("key-1", Fp2, "job-b", T0.plusSeconds(1)))
    assert(c.isInstanceOf[IdempotencyClaim.Created], c)
    // The old entry cannot release the new binding.
    assert(right(r.release(e, T0.plusSeconds(1))) == false)
    assert(
      r.release(IdempotencyEntry("never", Fp1, "j", T0, T0), T0)
        .left
        .exists(_.isInstanceOf[RegistryError.NotFound])
    )
    r.close()
  }

  test(s"$label: concurrent claims of one key resolve to exactly one winner") {
    val (r, _) = fresh()
    (1 to 5).foreach { round =>
      val key = s"race-$round"
      val n = 16
      val pool = Executors.newFixedThreadPool(n)
      val start = new CountDownLatch(1)
      val out = new ConcurrentLinkedQueue[Either[RegistryError, IdempotencyClaim]]()
      (1 to n).foreach { i =>
        pool.submit(new Runnable {
          def run(): Unit = { start.await(); out.add(r.claim(key, Fp1, s"job-$round-$i", T0)); () }
        })
      }
      start.countDown()
      pool.shutdown()
      assert(pool.awaitTermination(30, TimeUnit.SECONDS))
      val results = out.asScala.toVector
      assert(results.size == n && results.forall(_.isRight), results)
      val created = results.collect { case Right(c: IdempotencyClaim.Created) => c }
      val replayed = results.collect { case Right(c: IdempotencyClaim.Replayed) => c }
      assert(created.size == 1, s"exactly one winner: $results")
      assert(replayed.size == n - 1)
      assert(replayed.forall(_.entry.jobId == created.head.entry.jobId), "every loser replays it")
    }
    r.close()
  }

  test(s"$label: concurrent takeovers of an expired key also have exactly one winner") {
    val (r, _) = fresh()
    right(r.claim("key-1", Fp1, "job-old", T0))
    val later = T0.plusSeconds(601)
    val n = 12
    val pool = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    val out = new ConcurrentLinkedQueue[Either[RegistryError, IdempotencyClaim]]()
    (1 to n).foreach { i =>
      pool.submit(new Runnable {
        def run(): Unit = {
          start.await(); out.add(r.claim("key-1", Fp2, s"job-new-$i", later)); ()
        }
      })
    }
    start.countDown()
    pool.shutdown()
    assert(pool.awaitTermination(30, TimeUnit.SECONDS))
    val results = out.asScala.toVector
    assert(results.count(_.exists(_.isInstanceOf[IdempotencyClaim.Created])) == 1, results)
    assert(results.count(_.exists(_.isInstanceOf[IdempotencyClaim.Replayed])) == n - 1, results)
    r.close()
  }

  // ---- Job records

  test(
    s"$label: a job is created at version 1, read back, and a repeated create is AlreadyExists"
  ) {
    val (r, _) = fresh()
    val j = right(r.createJob("job-a", Queued, """{"stage":"queued"}""", T0))
    assert(j.isInstanceOf[JobCreate.Created] && j.job.version == 1L && j.job.status == Queued)
    assert(j.job.expiresAt == T0.plusSeconds(3600))
    assert(right(r.getJob("job-a", T0)) == Some(j.job))
    assert(
      right(r.createJob("job-a", Queued, """{"stage":"queued"}""", T0)) == JobCreate.AlreadyExists(
        j.job
      )
    )
    val other = r.createJob("job-a", Queued, """{"stage":"other"}""", T0)
    assert(other.left.exists(_.isInstanceOf[RegistryError.Conflict]), other)
    assert(right(r.getJob("missing", T0)) == None)
    r.close()
  }

  test(s"$label: transitions move forward by version; a terminal state never changes") {
    val (r, _) = fresh()
    right(r.createJob("job-a", Queued, "q", T0))
    val running = right(r.transition("job-a", 1L, Running, "r1", T0.plusSeconds(1)))
    assert(running.version == 2L && running.status == Running)
    val stage = right(r.transition("job-a", 2L, Running, "r2", T0.plusSeconds(2)))
    assert(stage.version == 3L && stage.payload == "r2", "a RUNNING job may record a new stage")
    val back = r.transition("job-a", 3L, Queued, "q", T0.plusSeconds(3))
    assert(back.left.exists(_.isInstanceOf[RegistryError.Conflict]), back)
    val done = right(r.transition("job-a", 3L, Succeeded, "s", T0.plusSeconds(4)))
    assert(done.version == 4L && done.status.terminal)
    assert(done.expiresAt == T0.plusSeconds(4 + 3600), "a terminal write refreshes the retention")
    Vector(Queued, Running, Failed, Succeeded).foreach { to =>
      val again = r.transition("job-a", 4L, to, "x", T0.plusSeconds(5))
      assert(again.left.exists(_.isInstanceOf[RegistryError.Conflict]), (to, again))
    }
    assert(right(r.getJob("job-a", T0.plusSeconds(5))) == Some(done))
    r.close()
  }

  test(s"$label: a stale version is a Conflict; a repeated applied transition returns the record") {
    val (r, _) = fresh()
    right(r.createJob("job-a", Queued, "q", T0))
    val running = right(r.transition("job-a", 1L, Running, "r", T0))
    assert(right(r.transition("job-a", 1L, Running, "r", T0)) == running, "an idempotent repeat")
    val stale = r.transition("job-a", 1L, Failed, "f", T0)
    assert(stale.left.exists(_.isInstanceOf[RegistryError.Conflict]), stale)
    val missing = r.transition("nope", 1L, Running, "r", T0)
    assert(missing.left.exists(_.isInstanceOf[RegistryError.NotFound]), missing)
    r.close()
  }

  test(s"$label: concurrent transitions from one version: exactly one applies") {
    val (r, _) = fresh()
    right(r.createJob("job-a", Running, "r", T0))
    val n = 16
    val pool = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    val out = new ConcurrentLinkedQueue[Either[RegistryError, StoredJob]]()
    (1 to n).foreach { i =>
      pool.submit(new Runnable {
        def run(): Unit = {
          start.await()
          out.add(r.transition("job-a", 1L, if (i % 2 == 0) Succeeded else Failed, s"p$i", T0)); ()
        }
      })
    }
    start.countDown()
    pool.shutdown()
    assert(pool.awaitTermination(30, TimeUnit.SECONDS))
    val results = out.asScala.toVector
    val wins = results.collect { case Right(j) => j }
    assert(wins.size == 1, results)
    assert(results.count(_.left.exists(_.isInstanceOf[RegistryError.Conflict])) == n - 1)
    assert(right(r.getJob("job-a", T0)) == Some(wins.head))
    r.close()
  }

  test(s"$label: an expired job reads as absent and cannot transition") {
    val (r, _) = fresh()
    right(r.createJob("job-a", Queued, "q", T0))
    val later = T0.plusSeconds(3600)
    assert(right(r.getJob("job-a", later)) == None)
    assert(
      r.transition("job-a", 1L, Running, "r", later)
        .left
        .exists(_.isInstanceOf[RegistryError.NotFound])
    )
    r.close()
  }

  // ---- bounds and typed failures

  test(s"$label: oversized or malformed arguments are refused before any store call") {
    val (r, _) = fresh()
    def invalid[A](e: Either[RegistryError, A]) =
      assert(e.left.exists(_.isInstanceOf[RegistryError.InvalidRequest]), e)
    invalid(r.claim("k" * 129, Fp1, "job", T0))
    invalid(r.claim("", Fp1, "job", T0))
    invalid(r.claim("key\n", Fp1, "job", T0))
    invalid(r.claim("key", null, "job", T0))
    invalid(r.createJob("job", Queued, "x" * 4097, T0))
    invalid(r.createJob("job", null, "x", T0))
    invalid(r.transition("job", 0L, Running, "x", T0))
    invalid(r.getJob("job", null))
    r.close()
  }

  test(s"$label: an expiry outside the time range is InvalidRequest, never a StoreFailure") {
    def invalid[A](e: Either[RegistryError, A]) =
      assert(e.left.exists(_.isInstanceOf[RegistryError.InvalidRequest]), e)
    // Settings built without the loader (which bounds both retentions): Long overflow.
    val huge = settings().copy(idempotencyRetentionSeconds = Long.MaxValue)
    val (h, _) = fresh(huge.copy(jobRetentionSeconds = Long.MaxValue))
    invalid(h.claim("key-1", Fp1, "job-a", T0))
    invalid(h.createJob("job-a", Queued, "{}", T0))
    assert(right(h.getJob("job-a", T0)).isEmpty, "nothing was written")
    h.close()
    // Loaded settings, but `now` at the end of the Instant range: beyond Instant.MAX.
    val (r, _) = fresh()
    invalid(r.claim("key-1", Fp1, "job-a", Instant.MAX))
    invalid(r.createJob("job-a", Queued, "{}", Instant.MAX))
    right(r.createJob("job-b", Queued, "{}", T0))
    invalid(r.transition("job-b", 1L, Running, "{}", Instant.MAX))
    assert(right(r.getJob("job-b", T0)).map(_.version).contains(1L), "the job is unchanged")
    // The bound itself works end to end.
    val (m, _) = fresh(
      settings().copy(
        idempotencyRetentionSeconds = JobRegistrySettings.MaxRetentionSeconds,
        jobRetentionSeconds = JobRegistrySettings.MaxRetentionSeconds
      )
    )
    val j = right(m.createJob("job-c", Queued, "{}", T0)).asInstanceOf[JobCreate.Created].job
    assert(j.expiresAt == T0.plusSeconds(2592000L))
    r.close(); m.close()
  }

  test(s"$label: throttling is retried within the budget, then Throttled; other errors typed") {
    val (r, inject) = fresh()
    val throttle = StorageError.Transient("PutItem", "HTTP 400 ThrottlingException: Rate exceeded")
    inject(Seq(throttle, throttle))
    assert(right(r.claim("key-1", Fp1, "job-a", T0)).isInstanceOf[IdempotencyClaim.Created])
    inject(Seq(throttle, throttle, throttle))
    val t = r.claim("key-2", Fp1, "job-b", T0)
    assert(t.left.exists(_.isInstanceOf[RegistryError.Throttled]), t)
    inject(Seq(StorageError.Permanent("GetItem", "HTTP 400 AccessDeniedException: no")))
    val d = r.getJob("job-a", T0)
    assert(d.left.exists(_.isInstanceOf[RegistryError.StoreFailure]), d)
    inject(Seq(StorageError.Permanent("GetItem", "client: ApiCallTimeoutException: 1500 ms")))
    assert(r.getJob("job-a", T0) == Left(RegistryError.Timeout("getJob", 1500)))
    r.close()
  }
}

class InMemoryJobRegistrySpec extends JobRegistryContract("in-memory fake") {
  def make(s: JobRegistrySettings) = {
    val store = new InMemoryJobRegistry.Store
    (InMemoryJobRegistry(s, store), (es: Seq[StorageError]) => es.foreach(store.failures.add))
  }
}

class ItemStoreJobRegistrySpec extends JobRegistryContract("item-store adapter") {
  def make(s: JobRegistrySettings) = {
    val fake =
      new scholarchain.storage.fakes.InMemoryItemStore(
        Map(s.table -> ItemStoreJobRegistry.Keys),
        25
      )
    val r = new ItemStoreJobRegistry(
      new JobRegistryFixtures.Synchronized(fake),
      s,
      new Retrier(s.retry, (_: Long) => (), Jitter.uniform),
      new RegistryDeadline(s.timeoutMillis, s.maxConcurrentCalls, s.maxQueuedCalls)
    )
    (r, (es: Seq[StorageError]) => fake.synchronized(es.foreach(fake.failures.enqueue(_))))
  }
}

class JobRegistryBehaviourSpec extends AnyFunSuite {
  import JobRegistryFixtures._

  test("a slow store is a Timeout within timeout-ms; abandoned calls free their queue slots") {
    val s = settings("""scholarchain.storage-loader.job-registry {
                       |  timeout-ms = 100, api-call-timeout-ms = 50
                       |  max-concurrent-calls = 1, max-queued-calls = 1 }""".stripMargin)
    val store = new InMemoryJobRegistry.Store
    val r = InMemoryJobRegistry(s, store)
    store.delayMillis = 400
    val t0 = System.nanoTime()
    assert(r.getJob("job-a", T0) == Left(RegistryError.Timeout("getJob", 100)))
    assert((System.nanoTime() - t0) / 1000000L < 3000L)
    // The thread is still busy; the next call waits in the queue slot and times out (not refused).
    assert(r.getJob("job-a", T0) == Left(RegistryError.Timeout("getJob", 100)))
    store.delayMillis = 0
    val ok = Iterator.continually(r.getJob("job-a", T0)).take(50).find(_.isRight)
    assert(ok.contains(Right(None)), ok)
    r.close()
  }

  test("the stored items follow the documented layout, with the TTL attribute in epoch seconds") {
    val store = new InMemoryJobRegistry.Store
    val r = InMemoryJobRegistry(settings(), store)
    r.claim("client-key", Fp1, "job-a", T0)
    r.createJob("job-a", Queued, "{}", T0)
    val items = store.snapshot.values.toVector
    val idem = items.find(_.string("recordType").contains("IDEMPOTENCY")).get
    assert(idem.string("pk").contains(s"idempotency#${Sha256.hexOfUtf8("client-key")}"))
    assert(idem.string("sk").contains("idempotency"))
    assert(
      !idem.attributes.values.exists(_ == AttributeValue.S("client-key")),
      "raw key not stored"
    )
    assert(idem.long("expiresAt").contains(T0.getEpochSecond + 600))
    val job = items.find(_.string("recordType").contains("JOB")).get
    assert(job.string("pk").contains("job#job-a") && job.string("sk").contains("job"))
    assert(
      job.long("version").contains(1L) && job.long("expiresAt").contains(T0.getEpochSecond + 3600)
    )
    assert(job.string("schemaVersion").contains(ItemStoreJobRegistry.JobSchema))
    r.close()
  }

  test("a tampered job item is an unreadable StoreFailure, never a job") {
    val store = new InMemoryJobRegistry.Store
    val r = InMemoryJobRegistry(settings(), store)
    r.createJob("job-a", Queued, "{}", T0)
    val k = ItemStoreJobRegistry.jobKey("job-a")
    val stored = store.snapshot.values.find(_.string("pk").contains(k.partitionValue)).get
    store.updateIf(
      "JobRegistry",
      k,
      Map("payload" -> AttributeValue.S("{\"x\":1}")),
      Condition.AttributeExists("pk")
    )
    assert(stored.string("payload").contains("{}"))
    val out = r.getJob("job-a", T0)
    assert(
      out.left.exists(e =>
        e.isInstanceOf[RegistryError.StoreFailure] && e.message.contains("unreadable")
      ),
      out
    )
    r.close()
  }

  test("transition conditions render to placeholder-only DynamoDB expressions") {
    val c = Condition.And(
      Condition.Equals(ItemStoreJobRegistry.Version, AttributeValue.long(3L)),
      Condition.Equals(ItemStoreJobRegistry.Status, AttributeValue.S("RUNNING"))
    )
    val e = Expressions.condition(c)
    assert(e.expression == "(#c0 = :c1) AND (#c2 = :c3)")
    assert(e.names == Map("#c0" -> "version", "#c2" -> "status"))
  }

  test("an SDK API-call timeout is named in the adapter's error, so the registry types it") {
    val e = DynamoDbItemStore.classify("GetItem", ApiCallTimeoutException.create(1500L))
    assert(e.message.contains(ItemStoreJobRegistry.ApiCallTimeout), e)
    assert(!e.transient, "classified as before: a non-retryable client exception")
  }

  test("the retry budget and sleeper are honoured (bounded retries)") {
    val s = settings()
    val store = new InMemoryJobRegistry.Store
    val sleeps = new ConcurrentLinkedQueue[Long]()
    val sleeper = new Sleeper { def sleep(ms: Long): Unit = { sleeps.add(ms); () } }
    val r = InMemoryJobRegistry(s, store, sleeper)
    val throttle = StorageError.Transient("GetItem", "HTTP 400 ThrottlingException: m")
    (1 to 10).foreach(_ => store.failures.add(throttle))
    val before = store.calls
    assert(r.getJob("job-a", T0).left.exists(_.isInstanceOf[RegistryError.Throttled]))
    assert(store.calls - before == s.retry.maxAttempts)
    assert(sleeps.size == s.retry.maxAttempts - 1)
    r.close()
  }
}

class JobRegistrySettingsSpec extends AnyFunSuite {
  import JobRegistryFixtures._

  private def load(overrides: String) =
    JobRegistrySettings.fromConfig(
      ConfigFactory.parseString(overrides).withFallback(ConfigFactory.parseString(Hocon)).resolve(),
      Vector("QuerySession", "QueryAudit")
    )

  test("a complete section loads and resolves with the table prefix") {
    val s = settings()
    assert(s.table == "JobRegistry" && s.resolve("test-").table == "test-JobRegistry")
    assert(s.idempotencyRetentionSeconds == 600 && s.jobRetentionSeconds == 3600)
    assert(s.retry.maxAttempts == 3)
  }

  test("missing, placeholder, unsafe, reused, and inconsistent values are refused") {
    def refused(o: String, hint: String): Unit =
      load(o) match {
        case Left(errors) => assert(errors.exists(_.contains(hint)), errors)
        case Right(s)     => fail(s"expected a refusal ($hint), got $s")
      }
    val r = JobRegistrySettings.Root
    assert(JobRegistrySettings.fromConfig(ConfigFactory.empty(), Vector.empty).isLeft)
    refused(s"""$r.table = "__UNSET__"""", "still __UNSET__")
    refused(s"""$r.table = "Job Registry"""", "must match")
    refused(s"""$r.table = "QuerySession"""", "already another table's name")
    refused(s"$r.timeout-ms = 0", "must be >= 1")
    refused(s"$r.idempotency-retention-seconds = 7200", "so a replayed key finds its job")
    refused(s"$r.api-call-timeout-ms = 2000", "must be <")
    refused(s"$r.max-id-bytes = 4096", "max-id-bytes: must be <=")
    refused(s"$r.max-payload-bytes = 500000", "max-payload-bytes: must be <=")
    refused(s"$r.retry.max-delay-ms = 0", "max-delay-ms")
    refused(s"""$r.max-queued-calls = "many"""", "not an integer")
  }

  test("both retentions are bounded at 2592000 s (30 days) at load, naming the key") {
    val r = JobRegistrySettings.Root
    assert(JobRegistrySettings.MaxRetentionSeconds == 2592000L)
    for {
      k <- Vector("idempotency-retention-seconds", "job-retention-seconds")
      v <- Vector("2592001", Long.MaxValue.toString)
    } {
      // keep idempotency <= job retention satisfied, so the bound is the only refusal
      val other =
        if (k == "job-retention-seconds") s"$r.idempotency-retention-seconds = 600" else ""
      val o = s"$r.$k = $v\n$other\n" +
        (if (k == "idempotency-retention-seconds") s"$r.job-retention-seconds = 600" else "")
      load(o) match {
        case Left(errors) =>
          assert(errors.exists(_.startsWith(s"$r.$k: must be <= 2592000 (30 days)")), errors)
        case Right(s) => fail(s"$r.$k = $v accepted: $s")
      }
    }
    val atBound = load(
      s"$r.idempotency-retention-seconds = 2592000\n$r.job-retention-seconds = 2592000"
    )
    assert(
      atBound.map(s => (s.idempotencyRetentionSeconds, s.jobRetentionSeconds)) ==
        Right((2592000L, 2592000L))
    )
  }
}
