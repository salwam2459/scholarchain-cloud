package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.items.{ItemWriteOutcome, RunLedgerTable}
import scholarchain.storage.loaders.{JobOutcome, LoadPartResult, StagingStatus}
import scholarchain.storage.objects.WriteOutcome
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.{VectorDocument, VectorLoadContext}
import scholarchain.tests.storage.StorageKit.*

/**
 * Store failure handling (Phase 7 S3 Vectors: "Batch writes, retry transient failures, and record
 * rejected vectors"; storage-wide bounded retries; "nothing is silently dropped").
 *
 * Requirements covered:
 *   - R-FAIL-EXHAUST: a transient error that persists is retried exactly up to `max-attempts`, with
 *     bounded delays, every retry is a RETRIED ledger event, and the input ends as a STORE_FAILURE
 *     reject.
 *   - R-FAIL-PERM: permanent errors are not retried.
 *   - R-FAIL-PARTIAL: a partial batch failure is recorded per input in the ledger (the written part
 *     as STORED, the failed part as REJECTED), the load is Incomplete, and a rerun finishes the
 *     load without rewriting what was already stored.
 *   - R-FAIL-LEDGER: the RunLedger table keeps unwritten events buffered (never lost), writes them
 *     on a later flush exactly once, refuses events beyond its buffer bound, and keeps every item
 *     within `max-item-bytes` so one event can never block the ledger.
 *   - R-FAIL-NEP: a failed, unfinished, or unknown-status bulk-load job is recorded, writes no
 *     completion marker, blocks registration, and a rerun loads again.
 */
class StoreFailureSpec extends AnyFunSuite {

  private val loc = ObjectLocation(Buckets.curated, "adv/test/graph/x/part-0.parquet")
  private val transient = StorageError.Transient("op", "throttled")

  // ------------------------------------------------------------------ exhaustion and permanence

  test(
    "R-FAIL-EXHAUST: a persistent transient error is retried max-attempts times, then rejected"
  ) {
    val store = new FakeObjectStore
    store.failAlways("head", transient)
    val sleeper = new NoSleep
    val retries = scala.collection.mutable.ArrayBuffer.empty[(String, Int)]
    val out = objectWriter(store, sleeper).write(
      loc,
      ObjectSource.bytes(utf8("b")),
      None,
      None,
      objectProvenance(),
      a => retries += ((a.operation, a.attempt))
    )
    assert(
      out match {
        case WriteOutcome.Rejected(_, RejectReason.StoreFailure, d) =>
          d.contains("RetriesExhausted")
        case _ => false
      },
      out
    )
    assert(store.count("head") == Settings.retry.maxAttempts)
    assert(retries.toVector == Vector(("HeadObject", 1), ("HeadObject", 2)))
    assert(sleeper.delays.toVector == Vector(10L, 20L), "exponential, capped by max-delay")
    assert(store.count("putIfAbsent") == 0)
  }

  test("R-FAIL-EXHAUST: the backoff ceiling never exceeds max-delay-ms however many attempts") {
    val p = scholarchain.storage.retry.RetryPolicy(70, 10L, 25L)
    assert((1 to 70).map(p.ceilingMillis).forall(c => c >= 0 && c <= 25L))
    assert(p.ceilingMillis(1) == 10L && p.ceilingMillis(2) == 20L && p.ceilingMillis(3) == 25L)
  }

  test("R-FAIL-PERM: permanent, integrity, and precondition errors are not retried") {
    Vector(
      StorageError.Permanent("PutObject", "AccessDenied"),
      StorageError.Integrity("PutObject", "BadDigest")
    ).foreach { e =>
      val store = new FakeObjectStore
      store.failAlways("putIfAbsent", e)
      val sleeper = new NoSleep
      val out = objectWriter(store, sleeper).write(
        loc,
        ObjectSource.bytes(utf8("b")),
        None,
        None,
        objectProvenance(),
        _ => ()
      )
      assert(out.isInstanceOf[WriteOutcome.Rejected], out)
      assert(store.count("putIfAbsent") == 1 && sleeper.delays.isEmpty, e)
      assert(store.objects.isEmpty)
    }
  }

  test("R-FAIL-EXHAUST: S3 staging records every retry and reject and writes no staging manifest") {
    val h = new LoaderHarness(SyntheticRun.build())
    val first = h.run.tables("works").files.head.path
    assert(
      h.run.tables("works").files.head.bytes <= Settings.s3.singlePutMaxBytes,
      "single-PUT path"
    )
    // Every write to the works file fails transiently; everything else works.
    val flaky = new FakeObjectStore {
      override def putIfAbsent(
          l: ObjectLocation,
          b: Array[Byte],
          s: String,
          m: Map[String, String]
      ) =
        if (l.key.endsWith(first)) {
          calls += "putIfAbsent"; Left(StorageError.Transient("PutObject", "503"))
        } else super.putIfAbsent(l, b, s, m)
    }
    val loader = new scholarchain.storage.loaders.S3StagingLoader(
      flaky,
      Buckets,
      Settings,
      h.ledger,
      retrier()
    )
    val rep = loader.stage(h.directory)
    assert(rep.status == StagingStatus.Incomplete, rep)
    assert(rep.rejected.map(_.reason) == Vector(RejectReason.StoreFailure))
    assert(rep.stagingManifest.isEmpty)
    assert(h.ledger.retried.count(_.subject.endsWith(first)) == Settings.retry.maxAttempts - 1)
    assert(h.ledger.rejected.map(_.reason) == Vector(RejectReason.StoreFailure))
    assert(h.ledger.finished.map(f => (f.rejected, f.complete)) == Vector((1, false)))
    // A rerun against a healthy store completes and rewrites nothing already stored.
    val stored = flaky.objects.size
    val rerun = new scholarchain.storage.loaders.S3StagingLoader(
      { val s = new FakeObjectStore; flaky.objects.foreach { case (l, o) => s.objects(l) = o }; s },
      Buckets,
      Settings,
      new FakeLedger,
      retrier()
    ).stage(h.directory)
    assert(rerun.status == StagingStatus.Complete && rerun.stored.size == 1, rerun)
    assert(rerun.unchanged.size == stored)
  }

  // ------------------------------------------------------------------ partial vector batches

  private val ctx = VectorLoadContext(RunIdValue, Snapshot, "adv", SourceType.ScholarChain, None)

  private def docs(n: Int): Vector[VectorDocument] = (0 until n).toVector.map { i =>
    val t = s"profile text $i"
    VectorDocument(
      "researcher-profile-v1",
      "RESEARCHER_PROFILE",
      r(i),
      TW,
      s"summary-$i",
      "semantic-summary-v1",
      "semantic-summaries/window=2001-2002",
      None,
      t,
      "render-v1",
      new FakeContentProvider().embed(t),
      "embed-v1",
      FilterAttributes(Vector(r(i)), Vector.empty, Vector.empty, Vector.empty, Vector("DBLP"))
    )
  }

  test("R-FAIL-PARTIAL: a failed second PutVectors batch is recorded per vector; rerun completes") {
    val h = new LoaderHarness(SyntheticRun.build())
    // Batches of 2: batch 1 succeeds, batch 2 fails permanently.
    val failing = new FakeVectorStore(Settings.s3vectors.indexes.map(_.spec)) {
      override def put(i: String, vs: Vector[StoredVector]) =
        if (putBatches.nonEmpty) {
          calls += "put"; Left(StorageError.Permanent("PutVectors", "ValidationException"))
        } else super.put(i, vs)
    }
    val w = new scholarchain.storage.vectors.VectorWriter(
      failing,
      objectWriter(h.objects),
      Buckets,
      Settings,
      retrier(),
      h.ledger
    )
    val out = w.write(ctx, docs(4))
    assert(
      out.stored == 2 && out.rejected.map(_.reason) == Vector(
        RejectReason.StoreFailure,
        RejectReason.StoreFailure
      )
    )
    assert(h.ledger.stored.size == 2 && h.ledger.rejected.size == 2)
    assert((h.ledger.stored.map(_.subject) ++ h.ledger.rejected.map(_.subject)).distinct.size == 4)
    assert(failing.count("put") == 2, "a permanent failure is not retried")
    // Their text objects were written before PutVectors; a rerun reuses them (Unchanged) and the
    // two stored vectors are Unchanged.
    val textPuts = h.objects.count("putIfAbsent")
    val healed = new FakeVectorStore(Settings.s3vectors.indexes.map(_.spec))
    healed.indexes ++= failing.indexes
    val again = new scholarchain.storage.vectors.VectorWriter(
      healed,
      objectWriter(h.objects),
      Buckets,
      Settings,
      retrier(),
      new FakeLedger
    )
      .write(ctx, docs(4))
    assert(again.stored == 2 && again.unchanged == 2 && again.rejected.isEmpty)
    assert(h.objects.count("putIfAbsent") == textPuts, "text objects are not rewritten")
    assert(healed.allStored.size == 4)
  }

  test("R-FAIL-EXHAUST: transient PutVectors failures exhaust the budget and reject the batch") {
    val h = new LoaderHarness(SyntheticRun.build())
    h.vectors.failAlways("put", StorageError.Transient("PutVectors", "ThrottlingException"))
    val out = h.vectorWriter.write(ctx, docs(2))
    assert(out.rejected.size == 2 && out.rejected.forall(_.reason == RejectReason.StoreFailure))
    assert(h.vectors.count("put") == Settings.retry.maxAttempts)
    assert(h.ledger.retried.count(_.operation == "PutVectors") == Settings.retry.maxAttempts - 1)
    assert(h.vectors.allStored.isEmpty)
  }

  test("R-FAIL-PARTIAL: a vector load with a failed batch is Incomplete and registers nothing") {
    val h = new LoaderHarness(SyntheticRun.build())
    h.vectors.failNext("put", StorageError.Permanent("PutVectors", "x"))
    val rep = h.vectorLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete)
    assert(rep.registrations.isEmpty && h.dy.store.items(h.dy.names.artifactRegistry).isEmpty)
    val failed = rep.written.rejected.size
    assert(failed >= 1 && rep.written.rejected.forall(_.reason == RejectReason.StoreFailure))
    assert(
      rep.written.stored + failed == SyntheticRun.summaryRows.size,
      "every row is accounted for"
    )
    assert(h.ledger.finished.map(f => (f.rejected, f.complete)) == Vector((failed, false)))
    val rerun = h.vectorLoader.load(h.directory)
    assert(rerun.status == StagingStatus.Complete, rerun)
    assert(
      rerun.written.stored == failed && rerun.written.unchanged == SyntheticRun.summaryRows.size - failed
    )
  }

  test(
    "R-FAIL-PARTIAL: a DynamoDB registry outage is recorded, the load is Incomplete, rerun works"
  ) {
    val h = new LoaderHarness(SyntheticRun.build())
    h.dy.store
      .failAlways("putIf", StorageError.Transient("PutItem", "ProvisionedThroughputExceeded"))
    val rep = h.dynamoLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete)
    assert(rep.rejected.map(_.reason) == Vector(RejectReason.StoreFailure))
    assert(h.ledger.retried.size == Settings.retry.maxAttempts - 1)
    assert(h.ledger.rejected.map(_.reason) == Vector(RejectReason.StoreFailure))
    h.dy.store.heal("putIf")
    assert(h.dynamoLoader.load(h.directory).created.size == 1)
  }

  // ------------------------------------------------------------------ RunLedger table

  test("R-FAIL-LEDGER: events survive a ledger outage and are written once after it heals") {
    val dy = dynamo()
    val ledger = dy.ledger()
    dy.store.failAlways("batchPut", StorageError.Permanent("BatchWriteItem", "ResourceNotFound"))
    val events = (1 to 5).map(i =>
      LoadEvent.Stored(RunIdValue, "s3", s"k$i", Sha256.contentHash(s"$i"), i.toLong)
    )
    val results = events.map(ledger.record)
    assert(results.exists(_.isLeft), "an outage must be reported to the loader")
    assert(ledger.pending == 5, "no event may be dropped during the outage")
    dy.store.heal("batchPut")
    assert(ledger.flush() == Right(()))
    assert(ledger.pending == 0)
    val written =
      dy.store.items(dy.names.runLedger).map(i => RunLedgerTable.eventOf(i).toOption.get)
    assert(written.collect { case s: LoadEvent.Stored => s }.sortBy(_.subject) == events.toVector)
  }

  test("R-FAIL-LEDGER: unprocessed ledger items stay buffered and are written by a later flush") {
    val dy = dynamo()
    val ledger = dy.ledger()
    dy.store.unprocessed = (_, sent) => sent.take(1)
    val events = (1 to 3).map(i =>
      LoadEvent.Unchanged(RunIdValue, "s3", s"k$i", Sha256.contentHash(s"$i"), 0L)
    )
    events.foreach(ledger.record)
    assert(ledger.pending >= 1)
    dy.store.unprocessed = (_, _) => Vector.empty
    assert(ledger.flush() == Right(()) && ledger.pending == 0)
    val written =
      dy.store.items(dy.names.runLedger).flatMap(i => RunLedgerTable.eventOf(i).toOption)
    assert(
      written.collect { case u: LoadEvent.Unchanged => u }.sortBy(_.subject) == events.toVector
    )
    // The ledger's own retries were recorded in the same table.
    assert(written.exists(_.isInstanceOf[LoadEvent.Retried]))
    val keys = dy.store.items(dy.names.runLedger).map(_.string("eventKey").get)
    assert(keys.distinct.size == keys.size)
  }

  test("R-FAIL-LEDGER: beyond ledger-buffer-max-items new events are refused, not silently lost") {
    val dy = dynamo()
    val ledger = dy.ledger()
    dy.store.failAlways("batchPut", StorageError.Permanent("BatchWriteItem", "down"))
    val max = Settings.dynamodb.ledgerBufferMaxItems
    val results = (1 to max + 5).map(i =>
      ledger.record(LoadEvent.Stored(RunIdValue, "s3", s"k$i", Sha256.contentHash("x"), 1L))
    )
    assert(ledger.pending == max)
    assert(results.drop(max).forall(_.isLeft))
  }

  test("R-FAIL-LEDGER: an event with a long multi-byte subject still fits one ledger item") {
    // Subjects are item keys, object keys, and row subjects built from exported values (names,
    // titles); the item layout promises "an item always fits" (free text is capped).
    val dy = dynamo()
    val ledger = dy.ledger()
    val subject = "researchers/window=2001-2002/" + "研究者" * 1500
    val detail = "conflicting labels: " + "名前" * 3000
    val e = LoadEvent.Rejected(RunIdValue, "neptune", subject, RejectReason.KeyConflict, detail)
    val res = ledger.record(e)
    val after =
      ledger.record(LoadEvent.Finished(RunIdValue, "neptune", "map-run", 0, 0, 1, complete = false))
    assert(res == Right(()) && after == Right(()), s"record: $res / $after")
    assert(ledger.pending == 0, s"${ledger.pending} event(s) stuck in the ledger buffer")
    val items = dy.store.items(dy.names.runLedger)
    assert(items.size == 2)
    assert(
      items.forall(i =>
        scholarchain.storage.items.ItemContent.estimatedBytes(i) <= Settings.dynamodb.maxItemBytes
      )
    )
  }

  // ------------------------------------------------------------------ Neptune jobs

  test("R-FAIL-NEP: a failed load job is recorded with its error log; no marker; no registration") {
    val h = new LoaderHarness(SyntheticRun.build())
    h.bulk.statuses = Vector("LOAD_IN_PROGRESS", "LOAD_FAILED")
    h.bulk.errorLog = (1 to 9).toVector.map(i =>
      LoadErrorEntry("PARSING_ERROR", s"bad row $i", "nodes/x.csv", i.toLong)
    )
    val rep = h.neptuneLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete)
    val nodePart = rep.parts.head
    assert(
      nodePart match {
        case LoadPartResult.Ran("nodes", _, f: JobOutcome.Failed) =>
          f.status.errors.size == Settings.neptune.errorsPerPage
        case _ => false
      },
      nodePart
    )
    assert(rep.parts(1).isInstanceOf[LoadPartResult.NotAttempted], "edges wait for nodes")
    assert(!h.objects.objects.keys.exists(_.key.endsWith("load-nodes.json")))
    assert(rep.registrations.isEmpty)
    val rej = h.ledger.rejected.filter(_.reason == RejectReason.StoreFailure)
    assert(
      rej.size == 1 && rej.head.detail.contains("bad row 1") && !rej.head.detail.contains(
        "bad row 5"
      )
    )
    h.bulk.statuses = Vector("LOAD_COMPLETED")
    val rerun = h.neptuneLoader.load(h.directory)
    assert(rerun.status == StagingStatus.Complete && h.bulk.requests.size == 3)
  }

  test(
    "R-FAIL-NEP: a job still running after max-polls is LOAD_NOT_FINISHED, polled a bounded time"
  ) {
    val h = new LoaderHarness(SyntheticRun.build())
    h.bulk.statuses = Vector("LOAD_IN_PROGRESS")
    val rep = h.neptuneLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete)
    assert(h.bulk.count("status") == Settings.neptune.maxPolls)
    assert(h.ledger.rejected.map(_.reason) == Vector(RejectReason.LoadNotFinished))
    assert(!h.objects.objects.keys.exists(_.key.endsWith("load-nodes.json")))
  }

  test("R-FAIL-NEP: an unknown job status fails closed; a start outage is recorded") {
    val h = new LoaderHarness(SyntheticRun.build())
    h.bulk.statuses = Vector("LOAD_SOMETHING_NEW")
    assert(h.neptuneLoader.load(h.directory).status == StagingStatus.Incomplete)
    val h2 = new LoaderHarness(SyntheticRun.build())
    h2.bulk.failAlways("start", StorageError.Transient("StartLoaderJob", "503"))
    val rep = h2.neptuneLoader.load(h2.directory)
    assert(rep.parts.head.isInstanceOf[LoadPartResult.StartFailed], rep.parts)
    assert(h2.bulk.count("start") == Settings.retry.maxAttempts)
    assert(h2.ledger.rejected.exists(_.reason == RejectReason.StoreFailure))
  }

  test("R-FAIL-NEP: a ledger that cannot record surfaces as ledger errors and an Incomplete load") {
    val h = new LoaderHarness(SyntheticRun.build())
    h.ledger.failing = Some(StorageError.Permanent("RecordLoadEvent", "ledger down"))
    val rep = h.dynamoLoader.load(h.directory)
    assert(rep.ledgerErrors.nonEmpty)
    assert(rep.status == StagingStatus.Incomplete, "an unaudited load must not report Complete")
    assert(rep.outcomes.forall(_.isInstanceOf[ItemWriteOutcome.Created]))
  }
}
