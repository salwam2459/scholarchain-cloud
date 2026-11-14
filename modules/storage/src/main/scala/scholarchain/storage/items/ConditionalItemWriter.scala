package scholarchain.storage.items

import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/** The typed result of one conditional item write. A write never overwrites a different item. */
sealed trait ItemWriteOutcome {
  def table: String
  def key: ItemKey
}

object ItemWriteOutcome {

  /** No item existed under the key; this call created it. */
  final case class Created(table: String, key: ItemKey, contentSha256: String, bytes: Long)
      extends ItemWriteOutcome

  /** The conditional update was applied. */
  final case class Updated(table: String, key: ItemKey, contentSha256: String)
      extends ItemWriteOutcome

  /** An identical item (or an identical update) was already stored; nothing was written. */
  final case class Unchanged(table: String, key: ItemKey, contentSha256: String, bytes: Long)
      extends ItemWriteOutcome

  /**
   * A different item is stored under the key (or the update's precondition no longer holds for a
   * different value). The stored item was left as it was.
   */
  final case class Conflict(
      table: String,
      key: ItemKey,
      existingSha256: Option[String],
      newSha256: String,
      detail: String
  ) extends ItemWriteOutcome

  /** The item was refused before or during the write; see `reason`. */
  final case class Rejected(table: String, key: ItemKey, reason: RejectReason, detail: String)
      extends ItemWriteOutcome

  /** The ledger event of an outcome (`target` is the load target, normally `dynamodb`). */
  def eventOf(runId: String, target: String, o: ItemWriteOutcome): LoadEvent = {
    val subject = s"${o.table}/${o.key.describe}"
    o match {
      case Created(_, _, sha, n)   => LoadEvent.Stored(runId, target, subject, sha, n)
      case Updated(_, _, sha)      => LoadEvent.Stored(runId, target, subject, sha, 0L)
      case Unchanged(_, _, sha, n) => LoadEvent.Unchanged(runId, target, subject, sha, n)
      case Conflict(_, _, _, _, detail) =>
        LoadEvent.Rejected(runId, target, subject, RejectReason.KeyConflict, detail)
      case Rejected(_, _, reason, detail) =>
        LoadEvent.Rejected(runId, target, subject, reason, detail)
    }
  }
}

/**
 * Create-only and version- or hash-conditioned item writes.
 *
 * Idempotency strategy:
 *
 *   - '''Create''' is `PutItem` with `attribute_not_exists(<partition key>)`, so it succeeds only
 *     when no item has the key. The item carries `contentSha256`, the hash of the table's content
 *     attributes (never write times, TTL, or version counters). On `ConditionalCheckFailed` the
 *     stored item is read (strongly consistent) and its content hash is recomputed: equal to the
 *     new hash is [[ItemWriteOutcome.Unchanged]], anything else is [[ItemWriteOutcome.Conflict]],
 *     and the stored item is never overwritten. A retried put whose first response was lost
 *     resolves to Unchanged the same way.
 *   - '''Update''' is `UpdateItem` with a caller-supplied condition on a version counter or a
 *     content hash. On `ConditionalCheckFailed` the stored item is read: no item is a reject
 *     ([[RejectReason.ItemMissing]]), an item that already carries the same update is Unchanged,
 *     anything else is Conflict.
 *
 * Before any call the item is checked: both key attributes present, key values within the
 * configured byte bounds, the estimated item size within `max-item-bytes`, the provenance
 * attributes and the table's item schema version present, and the TTL attribute present exactly
 * when the table defines one. Every store call runs under the shared [[Retrier]].
 */
final class ConditionalItemWriter(store: ItemStore, retrier: Retrier, limits: DynamoDbLimits) {

  /** Adds `contentSha256` (over `contentNames`) and creates the item if its key is free. */
  def create(
      table: String,
      definition: TableDefinition,
      item: Item,
      contentNames: Set[String],
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val sha = ItemContent.hash(item, contentNames)
    val full = item ++ Map(Attr.ContentSha256 -> AttributeValue.S(sha))
    check(table, definition, full) match {
      case Left(rejected) => rejected
      case Right(key) =>
        val bytes = ItemContent.estimatedBytes(full)
        retrier.run("PutItem", onRetry)(
          store.putIf(table, full, Condition.AttributeNotExists(definition.keys.partitionKey))
        ) match {
          case Right(()) => ItemWriteOutcome.Created(table, key, sha, bytes)
          case Left(_: StorageError.PreconditionFailed) =>
            retrier.run("GetItem", onRetry)(store.get(table, key)) match {
              case Right(Some(existing)) => compare(table, key, existing, contentNames, sha, bytes)
              case Right(None) =>
                ItemWriteOutcome.Rejected(
                  table,
                  key,
                  RejectReason.StoreFailure,
                  "conditional create failed but no item exists under the key"
                )
              case Left(e) =>
                ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
            }
          case Left(e) =>
            ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
        }
    }
  }

  /**
   * Applies `set` to the item under `key` if `condition` holds. `alreadyApplied` decides, after a
   * failed condition, whether the stored item already carries this update (then Unchanged).
   * `updateSha256` identifies the update in the outcome (for example the hash of an attached
   * record).
   */
  def update(
      table: String,
      definition: TableDefinition,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition,
      updateSha256: String,
      alreadyApplied: Item => Boolean,
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val reserved =
      Set(
        definition.keys.partitionKey,
        definition.keys.sortKey,
        Attr.ContentSha256,
        Attr.SchemaVersion
      )
    val touched = set.keySet.intersect(reserved)
    val setBytes = ItemContent.estimatedBytes(Item(set))
    if (touched.nonEmpty)
      ItemWriteOutcome.Rejected(
        table,
        key,
        RejectReason.InvalidRecord,
        s"an update may not set ${touched.toVector.sorted.mkString(", ")}"
      )
    else if (set.contains(Attr.ExpiresAt) && definition.ttlAttribute.isEmpty)
      ItemWriteOutcome.Rejected(
        table,
        key,
        RejectReason.InvalidRecord,
        s"${definition.logical} has no TTL; ${Attr.ExpiresAt} may not be set"
      )
    else if (setBytes > limits.maxItemBytes.toLong)
      ItemWriteOutcome.Rejected(
        table,
        key,
        RejectReason.TooLarge,
        s"update is about $setBytes bytes, above max-item-bytes ${limits.maxItemBytes}"
      )
    else
      retrier.run("UpdateItem", onRetry)(store.updateIf(table, key, set, condition)) match {
        case Right(()) => ItemWriteOutcome.Updated(table, key, updateSha256)
        case Left(_: StorageError.PreconditionFailed) =>
          retrier.run("GetItem", onRetry)(store.get(table, key)) match {
            case Right(None) =>
              ItemWriteOutcome.Rejected(
                table,
                key,
                RejectReason.ItemMissing,
                "no item exists under the key"
              )
            case Right(Some(existing)) if alreadyApplied(existing) =>
              ItemWriteOutcome.Unchanged(table, key, updateSha256, 0L)
            case Right(Some(existing)) =>
              ItemWriteOutcome.Conflict(
                table,
                key,
                existing.string(Attr.ContentSha256),
                updateSha256,
                "the update's condition does not hold and the stored item carries a different value"
              )
            case Left(e) =>
              ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
          }
        case Left(e) =>
          ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
      }
  }

  /**
   * Replaces the item under `item`'s key only while the stored item still carries `expectedSha256`
   * (its `contentSha256`): `PutItem` conditioned on that hash, so a concurrent writer can never be
   * overwritten blind. Used only by a table rule that names which stored record a new one
   * supersedes (see [[EntityLinkCacheTable]]). On a failed condition the stored item is read:
   * identical content to the new item is Unchanged (another writer applied the same replacement),
   * anything else is Conflict, and nothing is overwritten.
   */
  def replace(
      table: String,
      definition: TableDefinition,
      item: Item,
      contentNames: Set[String],
      expectedSha256: String,
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val sha = ItemContent.hash(item, contentNames)
    val full = item ++ Map(Attr.ContentSha256 -> AttributeValue.S(sha))
    check(table, definition, full) match {
      case Left(rejected) => rejected
      case Right(key) =>
        val bytes = ItemContent.estimatedBytes(full)
        val condition = Condition.Equals(Attr.ContentSha256, AttributeValue.S(expectedSha256))
        retrier.run("PutItem", onRetry)(store.putIf(table, full, condition)) match {
          case Right(()) => ItemWriteOutcome.Updated(table, key, sha)
          case Left(_: StorageError.PreconditionFailed) =>
            retrier.run("GetItem", onRetry)(store.get(table, key)) match {
              case Right(Some(existing)) => compare(table, key, existing, contentNames, sha, bytes)
              case Right(None) =>
                ItemWriteOutcome.Rejected(
                  table,
                  key,
                  RejectReason.ItemMissing,
                  "the item to be replaced no longer exists"
                )
              case Left(e) =>
                ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
            }
          case Left(e) =>
            ItemWriteOutcome.Rejected(table, key, RejectReason.StoreFailure, e.describe)
        }
    }
  }

  /**
   * The configured retry `max-attempts`. A table rule that reads, decides, and writes conditionally
   * bounds its re-read rounds by it.
   */
  def maxAttempts: Int = retrier.policy.maxAttempts

  /** A strongly consistent read under the shared retry policy. */
  def read(
      table: String,
      key: ItemKey,
      onRetry: RetryAttempt => Unit
  ): Either[StorageError, Option[Item]] =
    retrier.run("GetItem", onRetry)(store.get(table, key))

  /** The checks every created item must pass; Right is its key. */
  def check(
      table: String,
      definition: TableDefinition,
      item: Item
  ): Either[ItemWriteOutcome.Rejected, ItemKey] = {
    val keys = definition.keys
    val fallback = ItemKey(
      keys,
      item.string(keys.partitionKey).getOrElse(""),
      item.string(keys.sortKey).getOrElse("")
    )
    def reject(reason: RejectReason, detail: String) =
      Left(ItemWriteOutcome.Rejected(table, fallback, reason, detail))
    ItemKey.of(keys, item) match {
      case None =>
        reject(
          RejectReason.InvalidKey,
          s"${keys.partitionKey} and ${keys.sortKey} must be non-empty strings"
        )
      case Some(key) if key.partitionBytes > limits.maxPartitionKeyBytes =>
        reject(
          RejectReason.InvalidKey,
          s"partition key is ${key.partitionBytes} bytes, above ${limits.maxPartitionKeyBytes}"
        )
      case Some(key) if key.sortBytes > limits.maxSortKeyBytes =>
        reject(
          RejectReason.InvalidKey,
          s"sort key is ${key.sortBytes} bytes, above ${limits.maxSortKeyBytes}"
        )
      case Some(key) =>
        val size = ItemContent.estimatedBytes(item)
        val schema = item.string(Attr.SchemaVersion)
        val ttl = definition.ttlAttribute
        val ttlErrors =
          (if (ttl.isEmpty && item.attributes.contains(Attr.ExpiresAt))
             Vector(s"${definition.logical} has no TTL; ${Attr.ExpiresAt} may not be written")
           else Vector.empty) ++
            ttl.toVector.collect {
              case a if item.long(a).forall(_ <= 0L) =>
                s"${definition.logical} items need a positive epoch-seconds $a"
            }
        if (size > limits.maxItemBytes.toLong)
          reject(
            RejectReason.TooLarge,
            s"item is about $size bytes, above max-item-bytes ${limits.maxItemBytes}"
          )
        else if (!schema.contains(definition.itemSchemaVersion))
          reject(
            RejectReason.InvalidMetadata,
            s"${Attr.SchemaVersion} must be ${definition.itemSchemaVersion}, got ${schema.getOrElse("none")}"
          )
        else if (ttlErrors.nonEmpty) reject(RejectReason.InvalidMetadata, ttlErrors.mkString("; "))
        else
          ItemProvenance.decode(item) match {
            case Left(e) => reject(RejectReason.InvalidMetadata, s"provenance: $e")
            case Right(p)
                if Vector(p.sourceRecordId, p.snapshot, p.runId, p.producer).exists(_.isEmpty) =>
              reject(RejectReason.InvalidMetadata, "provenance attributes must be non-empty")
            case Right(_) => Right(key)
          }
    }
  }

  private def compare(
      table: String,
      key: ItemKey,
      existing: Item,
      contentNames: Set[String],
      sha: String,
      bytes: Long
  ): ItemWriteOutcome = {
    val stored = existing.string(Attr.ContentSha256)
    val recomputed = ItemContent.hash(existing, contentNames)
    if (stored.contains(recomputed) && recomputed == sha)
      ItemWriteOutcome.Unchanged(table, key, sha, bytes)
    else
      ItemWriteOutcome.Conflict(
        table,
        key,
        stored,
        sha,
        if (!stored.contains(recomputed))
          s"the stored item's ${Attr.ContentSha256} (${stored.getOrElse("none")}) does not match its content ($recomputed)"
        else s"stored content $recomputed differs from new content $sha"
      )
  }
}
