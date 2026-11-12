package scholarchain.storage.items

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{DynamoEnv, RecordFixtures}
import scholarchain.storage.ports._

class RunLedgerTableSpec extends AnyFunSuite {
  private val run = RecordFixtures.runId

  private val events: Vector[LoadEvent] = Vector(
    LoadEvent.Stored(run, "dynamodb", "t/k", "sha256:" + "a" * 64, 12L),
    LoadEvent.Unchanged(run, "dynamodb", "t/k", "sha256:" + "b" * 64, 13L),
    LoadEvent.Rejected(run, "dynamodb", "t/k2", RejectReason.NonUniqueItemKey, "missing: window"),
    LoadEvent.Retried(run, "dynamodb", "t/k3", "PutItem", 2, 200L, "Transient(PutItem): 503"),
    LoadEvent.Finished(run, "dynamodb", "memory:run", 1, 1, 1, complete = false)
  )

  test("every event type round-trips through its ledger item, with provenance attributes") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val all = events :+ LoadEvent.ManifestRefused("", "s3", "memory:run/x.json", Vector("e1", "e2"))
    all.foreach(e => assert(ledger.record(e) == Right(())))
    assert(ledger.flush() == Right(()))
    val stored = env.store.items(env.names.runLedger).sortBy(_.string("eventKey").get)
    assert(stored.map(i => RunLedgerTable.eventOf(i).toOption.get).toSet == all.toSet)
    stored.foreach { i =>
      assert(i.string(Attr.SourceDataset).contains("SCHOLARCHAIN"))
      assert(i.string(Attr.SourceRecordId) == i.string("subject"))
      assert(i.string(Attr.Producer).contains("storage.test"))
      assert(i.string(Attr.SchemaVersion).contains(Tables.RunLedger.itemSchemaVersion))
      assert(!i.attributes.contains(Attr.ExpiresAt))
    }
    // A refusal without a run ID lands in the explicit unknown-run partition.
    assert(stored.exists(_.string("runId").contains(RunLedgerTable.UnknownRun)))
  }

  test("an embedding Summary event and an EMBEDDING_FAILED reject round-trip with exact counters") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val summary = LoadEvent.Summary(
      run,
      "s3-vectors",
      "embedding-plan/abc/run",
      Vector("embedded" -> 10001L, "skippedUnchanged" -> 0L, "inputTokens" -> 9007199254740993L)
    )
    val failed = LoadEvent.Rejected(
      run,
      "s3-vectors",
      "idx/vk-v1-" + "0" * 64,
      RejectReason.EmbeddingFailed,
      "RetriesExhausted(InvokeModel): gave up after 6 attempts"
    )
    assert(ledger.record(summary) == Right(()) && ledger.record(failed) == Right(()))
    assert(ledger.flush() == Right(()))
    val stored = env.store.items(env.names.runLedger)
    val back = stored.map(i => RunLedgerTable.eventOf(i).toOption.get).toSet
    assert(back == Set[LoadEvent](summary, failed))
    assert(stored.exists(_.string(RunLedgerTable.EventType).contains(RunLedgerTable.SummaryType)))
    assert(stored.exists(_.string("reason").contains("EMBEDDING_FAILED")))
  }

  test("events are buffered, written in batches, and flushed on the terminal event") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    events.take(3).foreach(ledger.record)
    assert(env.store.calls.isEmpty && ledger.pending == 3)
    ledger.record(events(3)) // the fourth event fills a batch (batch-write-max-items = 4)
    assert(env.store.batchSizes == Seq(4) && ledger.pending == 0)
    ledger.record(events(4)) // Finished flushes at once
    assert(env.store.batchSizes == Seq(4, 1))
    val keys = env.store.items(env.names.runLedger).map(_.string("eventKey").get)
    assert(keys.distinct.size == 5)
    assert(keys.forall(_.contains("#0123456789abcdef0123456789abcdef#")))
  }

  test("sort keys order by recording time and stay unique across sessions") {
    val env = new DynamoEnv
    val a = env.ledger("0123456789abcdef0123456789abcdef")
    val b = env.ledger("fedcba9876543210fedcba9876543210")
    a.record(events.head)
    env.clock.now = env.clock.now.plusMillis(5)
    b.record(events.head)
    a.flush(); b.flush()
    val keys = env.store.items(env.names.runLedger).map(_.string("eventKey").get).sorted
    assert(keys.size == 2)
    assert(keys.head.startsWith("2026-11-09T10:00:00.000Z#0123"))
    assert(keys(1).startsWith("2026-11-09T10:00:00.005Z#fedc"))
  }

  test("the ledger's own UnprocessedItems retries are recorded as RETRIED events in the table") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    env.store.unprocessedScript.enqueue(1)
    assert(ledger.record(events(4)) == Right(()))
    val decoded = env.store.items(env.names.runLedger).map(RunLedgerTable.eventOf(_).toOption.get)
    assert(decoded.contains(events(4)))
    val retried = decoded.collect { case r: LoadEvent.Retried => r }
    assert(retried.size == 1)
    assert(
      retried.head.operation == "BatchWriteItem" && retried.head.subject == env.names.runLedger
    )
    assert(ledger.pending == 0)
  }

  test("a failed flush keeps every event buffered, and a later flush writes them") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    env.store.failures.enqueue(StorageError.Permanent("BatchWriteItem", "AccessDenied"))
    assert(ledger.record(events(4)).isLeft)
    assert(ledger.pending == 1 && env.store.items(env.names.runLedger).isEmpty)
    assert(ledger.flush() == Right(()))
    assert(env.store.items(env.names.runLedger).size == 1)
  }

  test("a full buffer refuses new events with an error instead of dropping them silently") {
    val env = new DynamoEnv("scholarchain.storage-loader.dynamodb.ledger-buffer-max-items = 4")
    val ledger = env.ledger()
    (1 to 10).foreach(_ =>
      env.store.failures.enqueue(StorageError.Permanent("BatchWriteItem", "down"))
    )
    (1 to 4).foreach(_ => ledger.record(events.head))
    assert(ledger.pending == 4)
    assert(ledger.record(events.head).left.exists(_.message.contains("ledger-buffer-max-items")))
    assert(ledger.pending == 4)
  }

  test("long free text is cut with its length and hash, so the item always fits") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val long = "d" * (env.limits.maxItemBytes * 2)
    ledger.record(LoadEvent.Rejected(run, "dynamodb", "t/k", RejectReason.StoreFailure, long))
    assert(ledger.flush() == Right(()))
    val detail = env.store.items(env.names.runLedger).head.string("detail").get
    assert(detail.length <= env.limits.maxItemBytes / 4)
    assert(detail.contains(s"truncated ${long.length} chars, sha256:"))
  }

  // ---------------------------------------------------------------- repair-01, defect D2

  private def utf8(s: String): Int = s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length

  /** True when `s` has no unpaired surrogate (so a cut never split a pair). */
  private def wellFormed(s: String): Boolean =
    new String(s.getBytes(java.nio.charset.StandardCharsets.UTF_8), "UTF-8") == s

  private def fits(env: DynamoEnv): Boolean =
    env.store
      .items(env.names.runLedger)
      .forall(i => ItemContent.estimatedBytes(i) <= env.limits.maxItemBytes.toLong)

  test(
    "capped measures UTF-8 bytes: multi-byte text is cut to the byte budget, not the char count"
  ) {
    val cjk = "研" * 1000 // 1000 chars, 3000 bytes
    val cut = RunLedgerTable.capped(cjk, 500)
    assert(utf8(cut) <= 500, utf8(cut))
    assert(cut.startsWith("研" * 10) && wellFormed(cut))
    assert(cut.contains("truncated 1000 chars, " + scholarchain.core.Sha256.contentHash(cjk)))
    assert(cut.contains("3000 utf-8 bytes"))
    // Text within the byte budget is kept whole, even when its char count is below the budget.
    assert(RunLedgerTable.capped("研" * 100, 300) == "研" * 100)
    assert(RunLedgerTable.capped("研" * 101, 300) != "研" * 101)
  }

  test("capped never splits a code point: surrogate pairs and 3-byte chars at every budget") {
    val astral = "😀" * 400 // U+1F600, 4 UTF-8 bytes and 2 UTF-16 units each
    val mixed = ("aé研😀" * 200) // 1, 2, 3, and 4 byte code points
    (300 to 311).foreach { budget =>
      Vector(astral, mixed).foreach { text =>
        val cut = RunLedgerTable.capped(text, budget)
        assert(utf8(cut) <= budget, s"$budget: ${utf8(cut)}")
        assert(wellFormed(cut), s"$budget: split surrogate pair")
        val kept = cut.substring(0, cut.indexOf("...[truncated"))
        assert(text.startsWith(kept))
      }
    }
    assert(RunLedgerTable.utf8Bytes(mixed) == utf8(mixed).toLong)
    assert(RunLedgerTable.utf8Prefix("😀", 3) == "")
  }

  test("a multi-byte subject written twice and a multi-byte detail still fit one item") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val subject = "researchers/" + "研究者" * 2000
    val detail = "名前" * 5000
    assert(
      ledger.record(
        LoadEvent.Rejected(run, "neptune", subject, RejectReason.KeyConflict, detail)
      ) ==
        Right(())
    )
    assert(ledger.flush() == Right(()) && ledger.pending == 0)
    assert(fits(env))
    val item = env.store.items(env.names.runLedger).head
    val stored = item.string("subject").get
    assert(item.string(Attr.SourceRecordId).contains(stored))
    assert(utf8(stored) <= env.limits.maxItemBytes / 8 && wellFormed(stored))
    assert(stored.contains(scholarchain.core.Sha256.contentHash(subject)))
    assert(utf8(item.string("detail").get) <= env.limits.maxItemBytes / 4)
    assert(!item.attributes.contains(RunLedgerTable.FitError))
  }

  test("astral-plane subject and retry error fit and read back as the same event type") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val subject = "😀" * 6000
    val error = "𝄞" * 6000 // U+1D11E
    assert(ledger.record(LoadEvent.Retried(run, "s3", subject, "PutObject", 2, 10L, error)).isRight)
    assert(ledger.flush() == Right(()) && fits(env))
    val back = RunLedgerTable.eventOf(env.store.items(env.names.runLedger).head)
    assert(back.exists {
      case r: LoadEvent.Retried =>
        wellFormed(r.subject) && wellFormed(r.error) && r.subject.startsWith("😀")
      case _ => false
    })
  }

  test("a long refused-manifest error list stays a valid JSON array within the cap") {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val errors = (1 to 400).toVector.map(i => s"files[$i].path: \"bad\" 名前 " + "x" * 50)
    assert(ledger.record(LoadEvent.ManifestRefused(run, "s3", "m.json", errors)) == Right(()))
    assert(ledger.pending == 0 && fits(env))
    val item = env.store.items(env.names.runLedger).head
    assert(utf8(item.string("errors").get) <= env.limits.maxItemBytes / 4)
    val back = RunLedgerTable.eventOf(item)
    assert(
      back.exists {
        case m: LoadEvent.ManifestRefused =>
          m.errors.nonEmpty && m.errors.init == errors.take(m.errors.size - 1) &&
          m.errors.last.contains("truncated 400 errors")
        case _ => false
      },
      back
    )
  }

  test(
    "an item that still cannot fit falls back to hash references and does not block the buffer"
  ) {
    val env = new DynamoEnv
    val ledger = env.ledger()
    val target = "t" * (env.limits.maxItemBytes * 2) // target is not free text, so it is not capped
    assert(ledger.record(LoadEvent.Stored(run, target, "k", "sha256:" + "a" * 64, 1L)) == Right(()))
    assert(
      ledger.record(LoadEvent.Finished(run, "s3", "memory:run", 1, 0, 0, complete = true)) ==
        Right(())
    )
    assert(ledger.pending == 0 && fits(env))
    val items = env.store.items(env.names.runLedger).sortBy(_.long("sequence").get)
    assert(items.size == 2)
    val fallback = items.head
    assert(fallback.string(RunLedgerTable.FitError).exists(_.contains("max-item-bytes")))
    assert(
      fallback
        .string("target")
        .exists(t => t.contains(scholarchain.core.Sha256.contentHash(target)) && t.length < 200)
    )
    // Short values are kept, and the item reads back as the same event.
    assert(
      RunLedgerTable.eventOf(fallback) ==
        Right(
          LoadEvent.Stored(run, RunLedgerTable.reference(target), "k", "sha256:" + "a" * 64, 1L)
        )
    )
    assert(!items(1).attributes.contains(RunLedgerTable.FitError))
  }

  test("when even the fallback cannot fit, the event is refused and never buffered") {
    val env = new DynamoEnv("scholarchain.storage-loader.dynamodb.max-item-bytes = 300")
    val ledger = env.ledger()
    val r = ledger.record(LoadEvent.Rejected(run, "s3", "k", RejectReason.StoreFailure, "d" * 5000))
    assert(r.left.exists(_.message.contains("hash-reference ledger item")), r)
    assert(ledger.pending == 0)
    // The ledger is not stuck: the refusal left nothing behind, so flushing succeeds.
    assert(ledger.flush() == Right(()))
  }

  test("a session ID must be 32 lowercase hex characters") {
    val env = new DynamoEnv
    assertThrows[IllegalArgumentException](env.ledger("has#separator"))
    assert(RunLedgerTable.SessionPattern.matches(RunLedgerTable.newSessionId()))
  }
}
