package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.storage.ports._

/**
 * An in-process [[ItemStore]] with DynamoDB write semantics, for Docker-free tests:
 *
 *   - Every table has a key schema; an item without both string key attributes, or an unknown
 *     table, is a permanent error (ValidationException, ResourceNotFoundException).
 *   - `putIf` and `updateIf` evaluate the [[Condition]] against the stored item exactly as DynamoDB
 *     does (a missing item has no attributes) and fail with PreconditionFailed without writing. A
 *     put replaces the whole item; an update whose condition holds on a missing item creates it
 *     (DynamoDB upsert semantics).
 *   - `batchPut` is unconditional, refuses more than `batchMaxItems` items or duplicate keys in one
 *     call, and returns the last `n` items unprocessed when a test scripts `n`.
 *   - `query` returns ascending sort-key order with a `lastKey` when the limit cut the result.
 *   - `failures` injects one error per call (any operation), first in first out; `lostResponses`
 *     makes the next puts apply the write and then report a transient failure.
 */
final class InMemoryItemStore(schemas: Map[String, KeySchema], batchMaxItems: Int)
    extends ItemStore {
  val tables: mutable.Map[String, mutable.TreeMap[(String, String), Item]] =
    mutable.Map.empty
  val unprocessedScript: mutable.Queue[Int] = mutable.Queue.empty
  val failures: mutable.Queue[StorageError] = mutable.Queue.empty
  var lostResponses: Int = 0
  val calls: mutable.Buffer[String] = mutable.Buffer.empty
  val batchSizes: mutable.Buffer[Int] = mutable.Buffer.empty

  def items(table: String): Vector[Item] =
    tables.get(table).map(_.values.toVector).getOrElse(Vector.empty)

  def item(table: String, pk: String, sk: String): Option[Item] =
    tables.get(table).flatMap(_.get((pk, sk)))

  /** Replaces an item directly (test setup only; bypasses conditions). */
  def seed(table: String, item: Item): Unit = {
    val s = schemas(table)
    val k = ItemKey.of(s, item).get
    tables.getOrElseUpdate(table, mutable.TreeMap.empty)((k.partitionValue, k.sortValue)) = item
  }

  private def keyed(table: String, item: Item): Either[StorageError, (String, String)] =
    schemas.get(table) match {
      case None => Left(StorageError.Permanent("op", s"ResourceNotFoundException: $table"))
      case Some(s) =>
        ItemKey
          .of(s, item)
          .map(k => (k.partitionValue, k.sortValue))
          .toRight(StorageError.Permanent("op", "ValidationException: key attributes missing"))
    }

  private def injected(op: String): Option[StorageError] = {
    calls += op
    if (failures.nonEmpty) Some(failures.dequeue()) else None
  }

  private def table(name: String) = tables.getOrElseUpdate(name, mutable.TreeMap.empty)

  def get(t: String, key: ItemKey): Either[StorageError, Option[Item]] =
    injected("GetItem") match {
      case Some(e) => Left(e)
      case None =>
        if (!schemas.contains(t)) Left(StorageError.Permanent("GetItem", s"no table $t"))
        else Right(tables.get(t).flatMap(_.get((key.partitionValue, key.sortValue))))
    }

  def putIf(t: String, item: Item, condition: Condition): Either[StorageError, Unit] =
    injected("PutItem") match {
      case Some(e) => Left(e)
      case None =>
        keyed(t, item).flatMap { k =>
          val existing = tables.get(t).flatMap(_.get(k))
          if (!Condition.holds(condition, existing))
            Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailedException"))
          else {
            table(t)(k) = item
            if (lostResponses > 0) {
              lostResponses -= 1
              Left(StorageError.Transient("PutItem", "response lost after the write"))
            } else Right(())
          }
        }
    }

  def updateIf(
      t: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] =
    injected("UpdateItem") match {
      case Some(e) => Left(e)
      case None =>
        if (!schemas.contains(t)) Left(StorageError.Permanent("UpdateItem", s"no table $t"))
        else {
          val k = (key.partitionValue, key.sortValue)
          val existing = tables.get(t).flatMap(_.get(k))
          if (!Condition.holds(condition, existing))
            Left(StorageError.PreconditionFailed("UpdateItem", "ConditionalCheckFailedException"))
          else {
            table(t)(k) = existing.getOrElse(Item(key.attributes)) ++ set
            Right(())
          }
        }
    }

  def batchPut(t: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    injected("BatchWriteItem") match {
      case Some(e) => Left(e)
      case None =>
        batchSizes += items.size
        if (items.size > batchMaxItems)
          Left(
            StorageError.Permanent("BatchWriteItem", s"ValidationException: ${items.size} items")
          )
        else {
          val keys = items.map(keyed(t, _))
          keys.collectFirst { case Left(e) => e } match {
            case Some(e) => Left(e)
            case None =>
              val ks = keys.collect { case Right(k) => k }
              if (ks.distinct.size != ks.size)
                Left(
                  StorageError.Permanent("BatchWriteItem", "ValidationException: duplicate keys")
                )
              else {
                val n = math.min(
                  items.size,
                  if (unprocessedScript.nonEmpty) unprocessedScript.dequeue() else 0
                )
                val (done, left) = items.zip(ks).splitAt(items.size - n)
                done.foreach { case (i, k) => table(t)(k) = i }
                Right(left.map(_._1))
              }
          }
        }
    }

  def query(
      t: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] =
    injected("Query") match {
      case Some(e) => Left(e)
      case None =>
        val all = tables
          .get(t)
          .map(_.toVector)
          .getOrElse(Vector.empty)
          .collect {
            case ((p, s), i) if p == partitionValue && sortPrefix.forall(s.startsWith) => (s, i)
          }
          .filter { case (s, _) => startAfter.forall(a => s > a.sortValue) }
        val page = all.take(limit)
        val last =
          if (all.size > limit) page.lastOption.map { case (s, _) =>
            ItemKey(schema, partitionValue, s)
          }
          else None
        Right(ItemPage(page.map(_._2), last))
    }
}
