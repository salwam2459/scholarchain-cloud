package scholarchain.storage.items

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.DynamoEnv
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

class BatchItemWriterSpec extends AnyFunSuite {
  private val schema = Tables.RunLedger.keys

  private def items(n: Int): Vector[Item] =
    (1 to n).toVector.map(i =>
      Item(
        Map(
          "runId" -> AttributeValue.S("run-a"),
          "eventKey" -> AttributeValue.S(f"e$i%03d"),
          "body" -> AttributeValue.S(s"event $i")
        )
      )
    )

  private def setup() = {
    val env = new DynamoEnv
    (env, new BatchItemWriter(env.store, env.retrier, env.limits), env.names.runLedger)
  }

  test("UnprocessedItems are resubmitted alone, with backoff, until the batch is written") {
    val (env, writer, table) = setup()
    env.store.unprocessedScript.enqueue(2, 1)
    val retries = mutable.Buffer.empty[RetryAttempt]
    val r = writer.putAll(table, schema, items(4), retries += _)
    assert(r.complete && r.written == 4, r)
    assert(env.store.items(table).size == 4)
    assert(env.store.batchSizes == Seq(4, 2, 1))
    assert(retries.map(_.attempt) == Seq(1, 2))
    assert(retries.forall(_.operation == "BatchWriteItem"))
    assert(env.sleeper.delays == Seq(100L, 200L))
  }

  test("persistent UnprocessedItems stop after exactly the configured attempts and are returned") {
    val (env, writer, table) = setup()
    (1 to 10).foreach(_ => env.store.unprocessedScript.enqueue(1))
    val r = writer.putAll(table, schema, items(6), _ => ())
    val max = env.settings.retry.maxAttempts
    assert(env.store.calls.count(_ == "BatchWriteItem") == max)
    assert(r.error.exists(_.isInstanceOf[StorageError.RetriesExhausted]), r)
    // The last unprocessed item of batch 1 plus the whole of batch 2, which was never attempted.
    assert(r.written == 3)
    assert(r.unprocessed.map(_.string("eventKey").get) == Vector("e004", "e005", "e006"))
    assert(env.store.items(table).size == 3)
  }

  test("batches are bounded by the configured item count and byte size") {
    val (env, writer, table) = setup()
    assert(writer.putAll(table, schema, items(10), _ => ()).complete)
    assert(env.store.batchSizes == Seq(4, 4, 2))
    val small = new BatchItemWriter(
      env.store,
      env.retrier,
      env.limits.copy(batchWriteMaxBytes = ItemContent.estimatedBytes(items(1).head) * 2)
    )
    assert(small.chunk(items(5)).map(_.size) == Vector(2, 2, 1))
  }

  test("duplicate keys, incomplete keys, and oversized items are refused before any request") {
    val (env, writer, table) = setup()
    val dup = items(2) :+ items(1).head
    assert(writer.putAll(table, schema, dup, _ => ()).error.isDefined)
    val noKey = Vector(Item(Map("runId" -> AttributeValue.S("r"))))
    assert(writer.putAll(table, schema, noKey, _ => ()).error.isDefined)
    val big =
      Vector(items(1).head ++ Map("body" -> AttributeValue.S("x" * (env.limits.maxItemBytes + 1))))
    assert(writer.putAll(table, schema, big, _ => ()).error.isDefined)
    assert(env.store.calls.isEmpty)
  }

  test("a permanent request error stops the write and returns every unwritten item") {
    val (env, writer, table) = setup()
    env.store.failures.enqueue(StorageError.Permanent("BatchWriteItem", "AccessDenied"))
    val r = writer.putAll(table, schema, items(5), _ => ())
    assert(r.error.exists(_.isInstanceOf[StorageError.Permanent]))
    assert(r.written == 0 && r.unprocessed.size == 5)
    assert(env.store.calls == Seq("BatchWriteItem"))
  }
}
