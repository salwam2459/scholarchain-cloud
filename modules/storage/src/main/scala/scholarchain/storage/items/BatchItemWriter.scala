package scholarchain.storage.items

import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * The result of a batched write. `unprocessed` holds every item that is not known to be written
 * (the store's last UnprocessedItems plus every later batch that was not attempted); `error` is set
 * when the write stopped early.
 */
final case class BatchWriteResult(
    written: Int,
    unprocessed: Vector[Item],
    error: Option[StorageError]
) {
  def complete: Boolean = error.isEmpty && unprocessed.isEmpty
}

/**
 * Unconditional batched puts (BatchWriteItem).
 *
 * BatchWriteItem cannot carry condition expressions, so a put request overwrites whatever is stored
 * under its key. This writer is therefore used only for items whose keys are never reused: the
 * RunLedger, whose sort key contains a per-session random ID and a sequence number, so the only
 * item a put can ever replace is an earlier copy of itself (a retried batch). Every table whose
 * keys can collide with a different record (EntityLinkCache, QuerySession, EvidenceBundle,
 * ArtifactRegistry) is written with conditional single-item writes ([[ConditionalItemWriter]]).
 *
 * Bounds: batches hold at most `batch-write-max-items` items and `batch-write-max-bytes` estimated
 * bytes. A batch's UnprocessedItems are resubmitted, alone, with the shared retry policy's backoff
 * and attempt budget (the first submission counts as attempt 1); transient request errors use the
 * same budget. Each resubmission is reported through `onRetry`. Items with duplicate keys, or items
 * above `max-item-bytes`, are refused before any request.
 */
final class BatchItemWriter(store: ItemStore, retrier: Retrier, limits: DynamoDbLimits) {

  def putAll(
      table: String,
      schema: KeySchema,
      items: Vector[Item],
      onRetry: RetryAttempt => Unit
  ): BatchWriteResult = {
    val keys = items.map(ItemKey.of(schema, _))
    val oversized = items.filter(i => ItemContent.estimatedBytes(i) > limits.maxItemBytes.toLong)
    if (keys.exists(_.isEmpty))
      BatchWriteResult(
        0,
        items,
        Some(StorageError.Permanent("BatchWriteItem", "an item has no complete key"))
      )
    else if (keys.flatten.distinct.size != keys.size)
      BatchWriteResult(
        0,
        items,
        Some(StorageError.Permanent("BatchWriteItem", "items with duplicate keys in one write"))
      )
    else if (oversized.nonEmpty)
      BatchWriteResult(
        0,
        items,
        Some(
          StorageError.Permanent(
            "BatchWriteItem",
            s"${oversized.size} item(s) above max-item-bytes ${limits.maxItemBytes}"
          )
        )
      )
    else {
      val batches = chunk(items)
      var written = 0
      var index = 0
      var failure: Option[(Vector[Item], StorageError)] = None
      while (failure.isEmpty && index < batches.size) {
        val batch = batches(index)
        writeBatch(table, schema, batch, onRetry) match {
          case Right(()) => written += batch.size
          case Left((left, e)) =>
            written += batch.size - left.size
            failure = Some((left, e))
        }
        index += 1
      }
      failure match {
        case None => BatchWriteResult(written, Vector.empty, None)
        case Some((left, e)) =>
          BatchWriteResult(written, left ++ batches.drop(index).flatten, Some(e))
      }
    }
  }

  /** Greedy chunks within the item-count and byte bounds, in input order. */
  def chunk(items: Vector[Item]): Vector[Vector[Item]] = {
    val out = Vector.newBuilder[Vector[Item]]
    var current = Vector.empty[Item]
    var bytes = 0L
    items.foreach { i =>
      val n = ItemContent.estimatedBytes(i)
      if (
        current.nonEmpty &&
        (current.size >= limits.batchWriteMaxItems || bytes + n > limits.batchWriteMaxBytes)
      ) {
        out += current
        current = Vector.empty
        bytes = 0L
      }
      current :+= i
      bytes += n
    }
    if (current.nonEmpty) out += current
    out.result()
  }

  private def writeBatch(
      table: String,
      schema: KeySchema,
      batch: Vector[Item],
      onRetry: RetryAttempt => Unit
  ): Either[(Vector[Item], StorageError), Unit] = {
    var remaining = batch
    val result = retrier.run("BatchWriteItem", onRetry) {
      store.batchPut(table, remaining) match {
        case Left(e) => Left(e)
        case Right(unprocessed) if unprocessed.isEmpty =>
          remaining = Vector.empty
          Right(())
        case Right(unprocessed) =>
          val sentKeys = remaining.flatMap(ItemKey.of(schema, _)).toSet
          if (!unprocessed.forall(u => ItemKey.of(schema, u).exists(sentKeys.contains)))
            Left(
              StorageError.Permanent(
                "BatchWriteItem",
                "the store returned unprocessed items that were not sent"
              )
            )
          else {
            val unprocessedKeys = unprocessed.flatMap(ItemKey.of(schema, _)).toSet
            remaining =
              remaining.filter(i => ItemKey.of(schema, i).exists(unprocessedKeys.contains))
            Left(
              StorageError.Transient(
                "BatchWriteItem",
                s"${remaining.size} unprocessed item(s) of ${batch.size}"
              )
            )
          }
      }
    }
    result.left.map(e => (remaining, e))
  }
}
