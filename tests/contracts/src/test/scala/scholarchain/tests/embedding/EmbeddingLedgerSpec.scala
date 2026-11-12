package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.storage.ports.*
import scholarchain.tests.embedding.EmbeddingKit.*
import scholarchain.tests.storage.StorageKit

/**
 * RunLedger records of the embedding queue (owner: storage-engineer).
 *
 * Requirements covered:
 *   - R-P8-LED-1: a model refusal is a recorded EMBEDDING_FAILED reject with its reason; the batch
 *     stays pending and a rerun embeds only the failed input.
 *   - R-P8-LED-2: throttling retries of InvokeModel and of PutVectors reach the ledger, with the
 *     operation, attempt number, and vector subject; the summary counts them.
 *   - R-P8-LED-3: a transient failure that outlasts the retry budget is recorded as
 *     EMBEDDING_FAILED with a RetriesExhausted detail after exactly max-attempts calls.
 *   - R-P8-LED-4: no rendered text and no embedding input appears in any ledger event, in the
 *     production DynamoDB RunLedger items, or in the run summary, on success and error paths.
 *   - R-P8-LED-5: every invocation ends with one run SUMMARY and one FINISHED event whose counts
 *     equal the summary.
 */
class EmbeddingLedgerSpec extends AnyFunSuite {

  private val rows = QueueHarness.profiles(5)

  private def subject(i: Int): String = rows(i).at("subjectId") match {
    case CellValue.Text(t) => t
    case other             => fail(s"subject $other")
  }

  test("R-P8-LED-1: a model refusal is recorded with its reason; the rerun embeds only it") {
    val h = new QueueHarness(env(), rows)
    h.port.fail = in =>
      if (in.contains(subject(3)))
        Some(StorageError.Permanent("InvokeModel", "ValidationException: input refused"))
      else None
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Incomplete, s.toJson)
    assert(s.rejectsByReason.get(RejectReason.EmbeddingFailed.wire).contains(1L))
    assert(s.bedrock.failedInvocations == 1 && s.bedrock.invocations == 4)
    val rej = h.ledger.rejected.filter(_.reason == RejectReason.EmbeddingFailed)
    assert(rej.size == 1 && rej.head.detail.contains("ValidationException"), rej)
    assert(rej.head.subject.startsWith(StorageKit.IndexNames("researcher-profile-v1") + "/vk-v1-"))
    assert(s.batchesPending == 1 && h.storedVectors.size == 4)
    h.port.fail = _ => None
    val calls = h.port.calls
    val again = h.run()
    assert(again.status == EmbeddingRunSummary.Complete, again.toJson)
    assert(h.port.calls == calls + 1 && again.vectorsEmbedded == 1)
  }

  test("R-P8-LED-2: throttled InvokeModel calls are retried and every retry is in the ledger") {
    val h = new QueueHarness(env(), rows)
    var throttles = 0
    h.port.fail = in =>
      if (in.contains(subject(2)) && throttles < 2) {
        throttles += 1
        Some(StorageError.Transient("InvokeModel", "ThrottlingException"))
      } else None
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    val retried = h.ledger.retried.filter(_.operation == "InvokeModel")
    assert(retried.map(_.attempt) == Vector(1, 2), retried)
    assert(retried.forall(_.error.contains("ThrottlingException")))
    assert(retried.forall(_.subject.startsWith(StorageKit.IndexNames("researcher-profile-v1"))))
    assert(s.retriesByOperation.get("InvokeModel").contains(2L))
    assert(s.bedrock.retries == 2 && s.bedrock.invocations == 5)
    assert(h.sleeper.delays.size >= 2, "the retries back off through the sleeper")
  }

  test("R-P8-LED-2: throttled PutVectors calls are retried and reach the ledger") {
    val h = new QueueHarness(env(), rows)
    h.vectors.failNext(
      "put",
      StorageError.Transient("PutVectors", "TooManyRequestsException"),
      StorageError.Transient("PutVectors", "TooManyRequestsException")
    )
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    val retried = h.ledger.retried.filter(_.operation == "PutVectors")
    assert(retried.size == 2, h.ledger.retried)
    assert(s.retriesByOperation.get("PutVectors").contains(2L))
    assert(h.storedVectors.size == 5)
  }

  test("R-P8-LED-3: RetriesExhausted is recorded as EMBEDDING_FAILED after max-attempts calls") {
    val e = env()
    val h = new QueueHarness(e, rows)
    h.port.fail = in =>
      if (in.contains(subject(4))) Some(StorageError.Transient("InvokeModel", "ServiceUnavailable"))
      else None
    val s = h.run()
    val attempts = e.ingestion.bedrock.retry.maxAttempts
    assert(h.port.inputs.count(_.contains(subject(4))) == attempts)
    val rej = h.ledger.rejected.filter(_.reason == RejectReason.EmbeddingFailed)
    assert(rej.size == 1, rej)
    assert(rej.head.detail.contains("RetriesExhausted") && rej.head.detail.contains(s"$attempts"))
    assert(h.ledger.retried.count(_.operation == "InvokeModel") == attempts - 1)
    assert(s.status == EmbeddingRunSummary.Incomplete)
    assert(s.retriesByOperation.get("InvokeModel").contains((attempts - 1).toLong))
  }

  private val Marker = "QZXJ-SECRET-MARKER"

  /** Every outcome path: stored, unchanged, refused render, model failure, conflict. */
  private def noisyRun(h: QueueHarness): EmbeddingRunSummary = {
    h.fact.textOf = rows.indices.map(i => s"summary-p$i" -> s"$Marker text $i of profile").toMap
    h.fact.refuse = Set("summary-p0")
    var throttled = false
    h.port.fail = in =>
      if (in.contains(s"$Marker text 1 ")) Some(StorageError.Permanent("InvokeModel", "refused"))
      else if (in.contains(s"$Marker text 2 ") && !throttled) {
        throttled = true; Some(StorageError.Transient("InvokeModel", "ThrottlingException"))
      } else None
    val first = h.run()
    h.fact.textOf = h.fact.textOf.updated("summary-p3", s"$Marker changed text")
    h.replaceSummaries(rows.reverse)
    val second = h.run()
    assert(second.rejectsByReason.contains(RejectReason.KeyConflict.wire), second.toJson)
    first
  }

  private def assertNoText(where: String, s: String): Unit = {
    assert(!s.contains(Marker), s"$where contains rendered text: $s")
    assert(!s.contains("input of:"), s"$where contains an embedding input: $s")
  }

  test("R-P8-LED-4: no text or embedding input reaches the ledger events or the summary") {
    val h = new QueueHarness(env(), rows)
    val first = noisyRun(h)
    assert(first.rejectsByReason.contains(RejectReason.EmbeddingFailed.wire))
    assert(first.rejectsByReason.contains(RejectReason.InvalidRecord.wire))
    assert(h.ledger.retried.nonEmpty)
    h.ledger.events.foreach(e => assertNoText("ledger event", e.toString))
    assertNoText("summary", first.toJson)
  }

  test("R-P8-LED-4: the production DynamoDB RunLedger items hold no text either") {
    val dy = StorageKit.dynamo()
    val h = new QueueHarness(env(), rows)
    h.ledgerPort = dy.ledger()
    val first = noisyRun(h)
    val items = dy.store.items(dy.names.runLedger)
    assert(items.nonEmpty, "the RunLedger table received nothing")
    items.foreach(i => assertNoText("RunLedger item", i.toString))
    assertNoText("summary", first.toJson)
    assert(first.ledgerErrors.isEmpty, first.ledgerErrors)
    val all = items.map(_.toString).mkString("\n")
    assert(all.contains(RejectReason.EmbeddingFailed.wire) && all.contains("InvokeModel"))
  }

  test("R-P8-LED-5: one run SUMMARY and one FINISHED event agree with the summary") {
    val h = new QueueHarness(env(), rows)
    val s = h.run()
    val runSummaries = h.ledger.events
      .collect { case e: LoadEvent.Summary => e }
      .filter(_.subject.endsWith("/run"))
    assert(runSummaries.size == 1)
    val c = runSummaries.head.counters.toMap
    assert(c("embedded") == s.vectorsEmbedded.toLong && c("inputTokens") == s.bedrock.inputTokens)
    assert(c("putVectorsRequests") == s.vectors.putRequests)
    assert(c("s3ObjectsCreated") == s.objects.objectsCreated)
    assert(c("batchesTotal") == s.batchesTotal.toLong)
    val batchSummaries = h.ledger.events
      .collect { case e: LoadEvent.Summary => e }
      .filter(_.subject.contains("/batch-"))
    assert(batchSummaries.size == s.batchesProcessed)
    assert(
      batchSummaries.map(b => b.counters.toMap.apply("embedded")).sum == s.vectorsEmbedded.toLong
    )
    assert(h.ledger.finished.size == 1)
    val f = h.ledger.finished.head
    assert(f.complete && f.stored == 5 && f.rejected == 0)
    assert(h.ledger.events.last.isInstanceOf[LoadEvent.Finished])
  }
}
