package scholarchain.tests.adversarial.vectors

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.{
  BoundedVectorQuery,
  VectorDocument,
  VectorLoadContext,
  VectorWriter
}
import scholarchain.tests.storage.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Phase 11 adversarial categories 17 (S3 Vectors throttling or transient failure) and 11 (duplicate
 * vector keys and stale model versions). Owner of the code under test: storage-engineer.
 *
 * Existing coverage: `StoreFailureSpec` (permanent second-batch failure, exhausted PutVectors),
 * `EmbeddingLedgerSpec` (throttled InvokeModel and PutVectors through the queue),
 * `DuplicateVectorKeySpec` (duplicate keys within and across loads), `KeyTextIntegritySpec`
 * (MODEL_VERSION_CONFLICT), `PointerIntegritySpec` (MODEL_VERSION_MISMATCH hits). This suite adds:
 *
 *   - R-ADV17-LOST: a PutVectors whose response is lost after it was applied is retried within the
 *     budget; the replay is idempotent per key: no duplicate, no lost vector, no reject, and the
 *     ledger records the retry and exactly one STORED per vector.
 *   - R-ADV17-RETRY: transient PutVectors errors are retried with bounded, exponential backoff
 *     (never above max-delay-ms) and then succeed with each vector stored once.
 *   - R-ADV17-GET: a throttled GetVectors pre-check is bounded and then rejects the documents; no
 *     vector is written blind (which could overwrite a conflicting key) and no text object is
 *     written.
 *   - R-ADV17-TEXT: a throttled text-object PUT stops its batch before PutVectors, so a stored
 *     vector never points at a missing text.
 *   - R-ADV11-STALE: a key holding a vector of an older model version is never overwritten during a
 *     faulty load; the conflict is reported and the other documents load.
 *   - R-ADV11-DUPHIT: a query result that repeats a vector key is refused (or deduplicated), so one
 *     vector can never be counted as two pieces of context.
 */
class VectorFailureSpec extends AnyFunSuite {

  private val ctx = VectorLoadContext(RunIdValue, Snapshot, "adv-c", SourceType.ScholarChain, None)
  private val specs = Settings.s3vectors.indexes.map(_.spec)
  private val embed = new FakeContentProvider()

  private def docs(n: Int, model: String = "embed-v1"): Vector[VectorDocument] =
    (0 until n).toVector.map { i =>
      val t = s"adversarial profile text $i"
      VectorDocument(
        "researcher-profile-v1",
        "RESEARCHER_PROFILE",
        r(i),
        TW,
        s"summary-adv17-$i",
        "semantic-summary-v1",
        "semantic-summaries/window=2001-2002",
        None,
        t,
        "render-v1",
        embed.embed(t),
        model,
        FilterAttributes(Vector(r(i)), Vector.empty, Vector.empty, Vector.empty, Vector("DBLP"))
      )
    }

  /** Applies a PutVectors, then reports a transient error `lose` times (response lost). */
  final private class LosingStore(var lose: Int) extends FakeVectorStore(specs) {
    override def put(i: String, vs: Vector[StoredVector]): Either[StorageError, Unit] =
      super.put(i, vs) match {
        case Right(()) if lose > 0 =>
          lose -= 1
          Left(StorageError.Transient("PutVectors", "connection reset after write"))
        case other => other
      }
  }

  private def writer(
      store: FakeVectorStore,
      objects: FakeObjectStore,
      ledger: FakeLedger,
      sleeper: NoSleep
  ): VectorWriter =
    new VectorWriter(
      store,
      objectWriter(objects, sleeper),
      Buckets,
      Settings,
      retrier(sleeper),
      ledger
    )

  private def stored(store: FakeVectorStore): Map[String, StoredVector] =
    store.indexes.values.flatMap(_.toVector).toMap

  // ------------------------------------------------------------------ lost responses

  test("R-ADV17-LOST: a lost PutVectors response is retried idempotently: no duplicate, no loss") {
    val store = new LosingStore(1)
    val (objects, ledger, sleeper) = (new FakeObjectStore, new FakeLedger, new NoSleep)
    val out = writer(store, objects, ledger, sleeper).write(ctx, docs(4))
    assert(out.stored == 4 && out.rejected.isEmpty, out)
    assert(store.allStored.size == 4, "exactly one vector per document")
    assert(store.allStored.map(_.key).distinct.size == 4)
    assert(store.putBatches.size == 3, "two batches plus one retry of the lost one")
    assert(ledger.retried.count(_.operation == "PutVectors") == 1, ledger.events)
    assert(ledger.stored.size == 4 && ledger.rejected.isEmpty, ledger.events)
    assert(ledger.stored.map(_.subject).distinct.size == 4, "one STORED event per vector")
    // A rerun of the same load writes nothing.
    val again = writer(store, objects, new FakeLedger, new NoSleep).write(ctx, docs(4))
    assert(again.unchanged == 4 && again.stored == 0 && again.rejected.isEmpty, again)
    assert(store.putBatches.size == 3)
  }

  test("R-ADV17-RETRY: transient PutVectors errors back off within max-delay, then succeed") {
    val store = new FakeVectorStore(specs)
    store.failNext(
      "put",
      StorageError.Transient("PutVectors", "ThrottlingException"),
      StorageError.Transient("PutVectors", "ServiceUnavailableException")
    )
    val (objects, ledger, sleeper) = (new FakeObjectStore, new FakeLedger, new NoSleep)
    val out = writer(store, objects, ledger, sleeper).write(ctx, docs(2))
    assert(out.stored == 2 && out.rejected.isEmpty, out)
    assert(store.count("put") == 3 && store.allStored.size == 2)
    val retries = ledger.retried.filter(_.operation == "PutVectors")
    assert(retries.map(_.attempt) == Vector(1, 2), retries)
    assert(
      sleeper.delays.nonEmpty && sleeper.delays.forall(d =>
        d >= 0 && d <= Settings.retry.maxDelayMillis
      )
    )
    assert(retries.map(_.delayMillis) == Vector(10L, 20L), "exponential, full-jitter ceiling")
  }

  // ------------------------------------------------------------------ pre-check and text faults

  test("R-ADV17-GET: a throttled GetVectors check is bounded and nothing is written blind") {
    val store = new FakeVectorStore(specs)
    store.failAlways("get", StorageError.Transient("GetVectors", "ThrottlingException"))
    val (objects, ledger, sleeper) = (new FakeObjectStore, new FakeLedger, new NoSleep)
    val out = writer(store, objects, ledger, sleeper).write(ctx, docs(3))
    assert(out.stored == 0 && out.unchanged == 0, out)
    assert(
      out.rejected.size == 3 && out.rejected.forall(_.reason == RejectReason.StoreFailure),
      out
    )
    assert(store.count("get") == Settings.retry.maxAttempts, "one bounded GetVectors call chain")
    assert(store.count("put") == 0, "no PutVectors without the idempotency check")
    assert(objects.mutations == 0, "no text object written for an unchecked key")
    assert(ledger.rejected.size == 3)
  }

  test("R-ADV17-TEXT: a throttled text PUT stops its batch before PutVectors") {
    val store = new FakeVectorStore(specs)
    val objects = new FakeObjectStore
    objects.failAlways("putIfAbsent", StorageError.Transient("PutObject", "SlowDown"))
    val (ledger, sleeper) = (new FakeLedger, new NoSleep)
    val out = writer(store, objects, ledger, sleeper).write(ctx, docs(2))
    assert(out.stored == 0 && out.rejected.size == 2, out)
    assert(out.rejected.forall(_.reason == RejectReason.StoreFailure), out)
    assert(store.count("put") == 0 && store.allStored.isEmpty, "no vector without its text")
    // After the outage a rerun writes both text objects and both vectors.
    objects.heal("putIfAbsent")
    val again = writer(store, objects, new FakeLedger, new NoSleep).write(ctx, docs(2))
    assert(again.stored == 2 && store.allStored.size == 2, again)
    store.allStored.foreach { v =>
      v.metadata.get(VectorMetadataKeys.TextKey) match {
        case Some(MetadataValue.Str(k)) =>
          assert(
            objects.objects.keys.exists(_.key == k),
            s"vector ${v.key} points at a missing text"
          )
        case other => fail(s"no text key in ${v.key}: $other")
      }
    }
  }

  // ------------------------------------------------------------------ stale model versions

  test("R-ADV11-STALE: an older-model vector is never overwritten by a faulty reload") {
    val store = new LosingStore(0)
    val objects = new FakeObjectStore
    val first = writer(store, objects, new FakeLedger, new NoSleep).write(ctx, docs(1, "embed-v0"))
    assert(first.stored == 1)
    val staleBefore = stored(store)
    store.lose = 1 // the next PutVectors response is lost
    val ledger = new FakeLedger
    val out = writer(store, objects, ledger, new NoSleep).write(ctx, docs(3, "embed-v1"))
    assert(out.rejected.map(_.reason) == Vector(RejectReason.ModelVersionConflict), out)
    assert(out.stored == 2, out)
    val after = stored(store)
    staleBefore.foreach { case (k, v) => assert(after(k) == v, s"stale vector $k was overwritten") }
    assert(after.size == 3)
    assert(ledger.rejected.map(_.reason) == Vector(RejectReason.ModelVersionConflict))
  }

  // ------------------------------------------------------------------ duplicate hits

  test("R-ADV11-DUPHIT: a query result that repeats a vector key is refused or deduplicated") {
    val store = new FakeVectorStore(specs)
    val ds = docs(2)
    assert(
      writer(store, new FakeObjectStore, new FakeLedger, new NoSleep).write(ctx, ds).stored == 2
    )
    val vs = store.allStored.sortBy(_.key)
    val repeated = Vector(vs(0), vs(0), vs(1)).map(v => RawVectorHit(v.key, Some(0.1), v.metadata))
    val exec = new VectorSearchExecutor {
      def search(
          indexName: String,
          vector: Vector[Float],
          topK: Int,
          filter: Option[ujson.Obj]
      ): Either[StorageError, Vector[RawVectorHit]] = Right(repeated)
    }
    val q = new BoundedVectorQuery(exec, Settings.s3vectors, Buckets.curated)
    val out = q.query("researcher-profile-v1", ds(0).embedding, 5, None)
    out match {
      case Left(_: VectorQueryError.MalformedResult) => succeed
      case Left(other)                               => fail(s"unexpected error: $other")
      case Right(hits) =>
        assert(
          hits.map(_.key).distinct.size == hits.size,
          s"vector key ${vs(0).key} returned ${hits.count(_.key == vs(0).key)} times: $hits"
        )
    }
  }
}
