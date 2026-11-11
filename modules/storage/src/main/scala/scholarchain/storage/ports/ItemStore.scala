package scholarchain.storage.ports

import java.nio.charset.StandardCharsets

/**
 * A key-value attribute (DynamoDB semantics, no SDK types). Only the three scalar types the
 * ScholarChain tables use exist; structured records are stored as one JSON string attribute.
 */
sealed trait AttributeValue {

  /** A stable rendering used for content hashing: `<type>:<value>`. */
  def canonical: String
}

object AttributeValue {
  final case class S(value: String) extends AttributeValue {
    def canonical: String = s"S:$value"
  }

  /** A number in its decimal string form (as DynamoDB transports numbers). */
  final case class N(value: String) extends AttributeValue {
    def canonical: String = s"N:$value"
  }

  final case class Bool(value: Boolean) extends AttributeValue {
    def canonical: String = s"BOOL:$value"
  }

  def long(n: Long): N = N(n.toString)
}

/** One stored item: attribute name to value. */
final case class Item(attributes: Map[String, AttributeValue]) {
  def string(name: String): Option[String] = attributes.get(name).collect {
    case AttributeValue.S(v) => v
  }
  def long(name: String): Option[Long] = attributes.get(name).collect {
    case AttributeValue.N(v) if v.toLongOption.isDefined => v.toLong
  }
  def bool(name: String): Option[Boolean] = attributes.get(name).collect {
    case AttributeValue.Bool(v) => v
  }
  def ++(more: Map[String, AttributeValue]): Item = Item(attributes ++ more)
}

/** The partition and sort key attribute names of a table. Both keys are string (S) attributes. */
final case class KeySchema(partitionKey: String, sortKey: String)

/** The full primary key of one item. */
final case class ItemKey(schema: KeySchema, partitionValue: String, sortValue: String) {
  def attributes: Map[String, AttributeValue] = Map(
    schema.partitionKey -> AttributeValue.S(partitionValue),
    schema.sortKey -> AttributeValue.S(sortValue)
  )
  def describe: String = s"${schema.partitionKey}=$partitionValue,${schema.sortKey}=$sortValue"
  def partitionBytes: Int = partitionValue.getBytes(StandardCharsets.UTF_8).length
  def sortBytes: Int = sortValue.getBytes(StandardCharsets.UTF_8).length
}

object ItemKey {

  /** The key of `item` under `schema`, when both key attributes are non-empty strings. */
  def of(schema: KeySchema, item: Item): Option[ItemKey] =
    for {
      p <- item.string(schema.partitionKey).filter(_.nonEmpty)
      s <- item.string(schema.sortKey).filter(_.nonEmpty)
    } yield ItemKey(schema, p, s)
}

/**
 * A condition on the item currently stored under the written key (DynamoDB condition expression
 * semantics: a missing item behaves as an item without attributes). Adapters render it to an
 * expression with placeholder names and values, so no attribute name or value is ever spliced into
 * expression text.
 */
sealed trait Condition

object Condition {
  final case class AttributeNotExists(name: String) extends Condition
  final case class AttributeExists(name: String) extends Condition
  final case class Equals(name: String, value: AttributeValue) extends Condition
  final case class And(left: Condition, right: Condition) extends Condition

  /** Evaluates the condition against the stored item (None when no item exists). */
  def holds(condition: Condition, stored: Option[Item]): Boolean = {
    val attrs = stored.map(_.attributes).getOrElse(Map.empty[String, AttributeValue])
    condition match {
      case AttributeNotExists(n) => !attrs.contains(n)
      case AttributeExists(n)    => attrs.contains(n)
      case Equals(n, v)          => attrs.get(n).contains(v)
      case And(l, r)             => holds(l, stored) && holds(r, stored)
    }
  }
}

/** One page of a bounded key query. `lastKey` is set when more items may follow. */
final case class ItemPage(items: Vector[Item], lastKey: Option[ItemKey])

/**
 * The key-value item store port (DynamoDB semantics, no SDK types).
 *
 * There is no unconditional single-item write and no delete in this port: every `putIf` and
 * `updateIf` carries a [[Condition]], and a failed condition is
 * [[StorageError.PreconditionFailed]]. `batchPut` is the one unconditional write (BatchWriteItem
 * cannot carry conditions); callers use it only for items whose keys can never be reused (see
 * `scholarchain.storage.items.BatchItemWriter`). Cleanup of stored items is a human-approved
 * operation outside the application (CLAUDE.md, data destruction).
 */
trait ItemStore {

  /** The item under `key` (strongly consistent read), or None. */
  def get(table: String, key: ItemKey): Either[StorageError, Option[Item]]

  /** Writes `item` only if `condition` holds for the item currently stored under its key. */
  def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit]

  /**
   * Sets attributes of the item under `key` only if `condition` holds (key attributes excluded).
   */
  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit]

  /**
   * Writes up to the configured batch size of items to one table in one request. Returns the items
   * the store did not process (to be retried by the caller), or an error for the request.
   */
  def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]]

  /**
   * Items whose partition key equals `partitionValue` and, when given, whose sort key starts with
   * `sortPrefix`, in ascending sort-key order, at most `limit` per page (strongly consistent).
   */
  def query(
      table: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage]
}
