package scholarchain.storage.items

import java.time.{Clock, Instant}

import scala.collection.mutable
import scala.util.Try

import scholarchain.core._
import scholarchain.core.config.RuntimeBounds
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * The QueryAudit table: the durable, write-once audit record of every runtime query (core
 * [[QueryAudit]], `query-audit-v1`). See [[Tables.QueryAudit]] for the access patterns and the key
 * choice. Audit data: no TTL, never updated, never deleted by the application.
 *
 * Item layout (`query-audit-item-v1`):
 *
 *   - `sessionId` (S, pk) and `queryId` (S, sk), equal to the record's fields.
 *   - `record` (S): the QueryAudit wire JSON (core `Wire.encode`). It is the only copy of the
 *     record's lists; it holds no answer text, claim text, model output, or secret (core content
 *     rule), only the plan's untrusted user text.
 *   - Derived attributes, for operators and for cross-checks on read: `auditSchemaVersion` (S, the
 *     record's core schema version), `abstained` (BOOL), `latencyMillis` (N), `evidenceBundleId`
 *     (S, only with a bundle), `answerSha256` (S, only with an answer), and the provenance
 *     attributes `sourceDataset`, `sourceRecordId`, `snapshot`, `runId`, `producer`,
 *     `policyVersion` (S; the last only when set).
 *   - `schemaVersion` (S): the item layout version.
 *   - `contentSha256` (S): [[ItemContent.hash]] of every attribute above.
 *   - `recordedAt` (S, ISO-8601 UTC): when the first successful write happened. Not content.
 *
 * Write: `PutItem` with `attribute_not_exists(sessionId)` under the shared [[Retrier]]. On
 * `ConditionalCheckFailed` the stored item is read (strongly consistent) and its content hash
 * recomputed: equal to the new hash is Unchanged, anything else is Conflict. A put whose response
 * was lost is retried and resolves to Unchanged the same way. Before any call the audit is
 * validated, checked against the runtime bounds, and its key and estimated size are checked against
 * the configured bounds; a refusal writes nothing.
 *
 * Read: the item must hold exactly the attributes above, its content must match `contentSha256`,
 * `record` must decode and validate with core, and the key and derived attributes must equal the
 * record's. Anything else is `StorageError.Malformed` (fail closed).
 */
final class QueryAuditTable(
    store: ItemStore,
    tableName: String,
    retrier: Retrier,
    limits: QueryAuditLimits,
    bounds: RuntimeBounds,
    clock: Clock,
    onRetry: RetryAttempt => Unit
) extends QueryAuditPort {
  import QueryAuditTable._

  private val keys = Tables.QueryAudit.keys

  def record(audit: QueryAudit): Either[StorageError, AuditWriteOutcome] =
    prepare(audit, bounds, limits, clock.instant()) match {
      case Left(refused) => Right(refused)
      case Right(p) =>
        retrier.run("PutItem", onRetry)(
          store.putIf(tableName, p.item, Condition.AttributeNotExists(keys.partitionKey))
        ) match {
          case Right(()) =>
            Right(AuditWriteOutcome.Recorded(p.sessionId, p.queryId, p.contentSha256, p.bytes))
          case Left(_: StorageError.PreconditionFailed) =>
            retrier.run("GetItem", onRetry)(store.get(tableName, p.key)).flatMap {
              case Some(existing) => Right(compare(existing, p))
              case None =>
                Left(
                  StorageError.Permanent(
                    "PutItem",
                    s"$tableName: conditional create failed but no item exists under ${p.key.describe}"
                  )
                )
            }
          case Left(e) => Left(e)
        }
    }

  def get(sessionId: String, queryId: String): Either[StorageError, Option[StoredQueryAudit]] =
    keyOf(sessionId, queryId, "GetItem").flatMap { key =>
      retrier.run("GetItem", onRetry)(store.get(tableName, key)).flatMap {
        case None => Right(None)
        case Some(item) =>
          storedOf(item).map(Some(_)).left.map(malformed(tableName, "GetItem"))
      }
    }

  /**
   * The audits of one session in ascending `queryId` order, one bounded page of at most
   * `queryPageLimit`; the flag is true when more exist. Any unreadable item fails the whole page.
   */
  def list(sessionId: String): Either[StorageError, (Vector[StoredQueryAudit], Boolean)] =
    if (Checks.token("$.sessionId", sessionId).nonEmpty)
      Left(StorageError.Permanent("Query", s"$tableName: not a session ID: '$sessionId'"))
    else
      retrier
        .run("Query", onRetry)(
          store.query(tableName, keys, sessionId, None, limits.queryPageLimit, None)
        )
        .flatMap { page =>
          val decoded = page.items.map(storedOf)
          decoded.collectFirst { case Left(e) => e } match {
            case Some(e) => Left(malformed(tableName, "Query")(e))
            case None    => Right((decoded.collect { case Right(s) => s }, page.lastKey.isDefined))
          }
        }
}

/**
 * The item codec and write rules of the QueryAudit table, shared by [[QueryAuditTable]] and the
 * pure [[InMemoryQueryAudits]], so both refuse, store, compare, and decode identically.
 */
object QueryAuditTable {
  val Record = "record"
  val AuditSchemaVersion = "auditSchemaVersion"
  val Abstained = "abstained"
  val LatencyMillis = "latencyMillis"
  val EvidenceBundleId = "evidenceBundleId"
  val AnswerSha256 = "answerSha256"
  val RecordedAt = "recordedAt"

  /** Attributes outside the content hash. */
  val NonContent: Set[String] = Set(RecordedAt, Attr.ContentSha256)

  /** The audit bounds from the shared DynamoDB limits. */
  def limitsOf(d: DynamoDbLimits): QueryAuditLimits =
    QueryAuditLimits(d.maxItemBytes, d.maxPartitionKeyBytes, d.maxSortKeyBytes, d.queryPageLimit)

  /** A checked item, ready for a conditional create. */
  final case class Prepared(
      key: ItemKey,
      item: Item,
      contentSha256: String,
      bytes: Long
  ) {
    def sessionId: String = key.partitionValue
    def queryId: String = key.sortValue
  }

  private def describe(errors: Vector[ValidationError]): String =
    errors.map(e => s"${e.path}: ${e.message}").mkString("; ")

  private[items] def malformed(table: String, op: String)(detail: String): StorageError =
    StorageError.Malformed(op, s"$table: unreadable query audit item: $detail")

  private[items] def keyOf(
      sessionId: String,
      queryId: String,
      op: String
  ): Either[StorageError, ItemKey] = {
    val errors = Checks.token("$.sessionId", sessionId) ++ Checks.token("$.queryId", queryId)
    if (errors.nonEmpty) Left(StorageError.Permanent(op, s"invalid audit key: ${describe(errors)}"))
    else Right(ItemKey(Tables.QueryAudit.keys, sessionId, queryId))
  }

  /** Every content attribute except `record`, derived from a valid audit. */
  def derivedAttributes(a: QueryAudit): Map[String, AttributeValue] = {
    val S = AttributeValue.S
    val keys = Tables.QueryAudit.keys
    Map(
      keys.partitionKey -> S(a.sessionId),
      keys.sortKey -> S(a.queryId),
      AuditSchemaVersion -> S(a.schemaVersion),
      Abstained -> AttributeValue.Bool(a.abstained),
      LatencyMillis -> AttributeValue.long(a.latencyMillis),
      Attr.SchemaVersion -> S(Tables.QueryAudit.itemSchemaVersion)
    ) ++
      a.evidenceBundleId.map(id => EvidenceBundleId -> S(id)) ++
      a.answerSha256.map(h => AnswerSha256 -> S(h)) ++
      ItemProvenance.fromCore(a.provenance).attributes
  }

  /**
   * Validates `audit` (core validator, then the runtime bounds), builds its item with `recordedAt`,
   * and checks the key and estimated item size. Left is the refusal; nothing is written for it.
   */
  def prepare(
      audit: QueryAudit,
      bounds: RuntimeBounds,
      limits: QueryAuditLimits,
      recordedAt: Instant
  ): Either[AuditWriteOutcome.Refused, Prepared] = {
    val sessionId = if (audit eq null) "" else Option(audit.sessionId).getOrElse("")
    val queryId = if (audit eq null) "" else Option(audit.queryId).getOrElse("")
    def refuse(reason: RejectReason, detail: String) =
      Left(AuditWriteOutcome.Refused(sessionId, queryId, reason, detail))
    if (audit eq null) refuse(RejectReason.InvalidRecord, "audit is null")
    else
      Wire.validate(audit) match {
        case Left(errors) => refuse(RejectReason.InvalidRecord, describe(errors))
        case Right(valid) =>
          val bound = QueryAudit.checkBounds(valid, bounds)
          val key = ItemKey(Tables.QueryAudit.keys, sessionId, queryId)
          if (bound.nonEmpty)
            refuse(RejectReason.InvalidRecord, s"above the runtime bounds: ${describe(bound)}")
          else if (key.partitionBytes > limits.maxPartitionKeyBytes)
            refuse(
              RejectReason.InvalidKey,
              s"sessionId is ${key.partitionBytes} bytes, above ${limits.maxPartitionKeyBytes}"
            )
          else if (key.sortBytes > limits.maxSortKeyBytes)
            refuse(
              RejectReason.InvalidKey,
              s"queryId is ${key.sortBytes} bytes, above ${limits.maxSortKeyBytes}"
            )
          else {
            val content =
              Item(derivedAttributes(valid) + (Record -> AttributeValue.S(Wire.encode(valid))))
            val sha = ItemContent.hash(content, content.attributes.keySet)
            val item = content ++ Map(
              Attr.ContentSha256 -> AttributeValue.S(sha),
              RecordedAt -> AttributeValue.S(recordedAt.toString)
            )
            val bytes = ItemContent.estimatedBytes(item)
            if (bytes > limits.maxItemBytes.toLong)
              refuse(
                RejectReason.TooLarge,
                s"the audit item is about $bytes bytes, above max-item-bytes " +
                  s"${limits.maxItemBytes}; it is refused, not truncated"
              )
            else Right(Prepared(key, item, sha, bytes))
          }
      }
  }

  /** The content hash recomputed from a stored item's content attributes. */
  def recomputedHash(item: Item): String =
    ItemContent.hash(item, item.attributes.keySet -- NonContent)

  /** The outcome of a create that found `existing` under the key. */
  def compare(existing: Item, p: Prepared): AuditWriteOutcome = {
    val stored = existing.string(Attr.ContentSha256)
    val recomputed = recomputedHash(existing)
    if (stored.contains(recomputed) && recomputed == p.contentSha256)
      AuditWriteOutcome.Unchanged(p.sessionId, p.queryId, p.contentSha256)
    else
      AuditWriteOutcome.Conflict(
        p.sessionId,
        p.queryId,
        stored,
        p.contentSha256,
        if (!stored.contains(recomputed))
          s"the stored item's ${Attr.ContentSha256} (${stored.getOrElse("none")}) does not " +
            s"match its content ($recomputed)"
        else s"a different audit ($recomputed) is stored under the key; it was kept"
      )
  }

  /** Decodes and checks a stored item (see [[QueryAuditTable]], Read). */
  def storedOf(item: Item): Either[String, StoredQueryAudit] = {
    val keys = Tables.QueryAudit.keys
    for {
      sha <- item.string(Attr.ContentSha256).toRight(s"${Attr.ContentSha256} missing")
      _ <-
        if (sha == recomputedHash(item)) Right(())
        else Left(s"the item's content does not match its ${Attr.ContentSha256}")
      layout = item.string(Attr.SchemaVersion)
      _ <-
        if (layout.contains(Tables.QueryAudit.itemSchemaVersion)) Right(())
        else
          Left(
            s"${Attr.SchemaVersion} must be ${Tables.QueryAudit.itemSchemaVersion}, " +
              s"got ${layout.getOrElse("none")}"
          )
      json <- item.string(Record).toRight(s"$Record missing")
      audit <- Wire.decode[QueryAudit](json).left.map(e => s"$Record: ${describe(e)}")
      _ <-
        if (
          item.string(keys.partitionKey).contains(audit.sessionId) &&
          item.string(keys.sortKey).contains(audit.queryId)
        ) Right(())
        else Left("the stored audit does not match the item key")
      derived = derivedAttributes(audit)
      expectedNames = derived.keySet ++ NonContent + Record
      _ <-
        if (item.attributes.keySet == expectedNames) Right(())
        else {
          val extra = (item.attributes.keySet -- expectedNames).toVector.sorted
          val missing = (expectedNames -- item.attributes.keySet).toVector.sorted
          Left(
            s"unexpected attribute set (extra: ${extra.mkString(",")}; " +
              s"missing: ${missing.mkString(",")})"
          )
        }
      differs = derived.collect { case (n, v) if !item.attributes.get(n).contains(v) => n }
      _ <-
        if (differs.isEmpty) Right(())
        else Left(s"attributes differ from the record: ${differs.toVector.sorted.mkString(",")}")
      at <- item.string(RecordedAt).toRight(s"$RecordedAt missing")
      _ <- Try(Instant.parse(at)).toEither.left.map(_ => s"$RecordedAt is not an instant: '$at'")
    } yield StoredQueryAudit(audit, sha, at, ItemContent.estimatedBytes(item))
  }
}

/**
 * A pure in-memory [[QueryAuditPort]] for consumers' tests (it needs no storage test fakes and no
 * AWS). It applies exactly the DynamoDB table's rules through the shared [[QueryAuditTable]] codec:
 * the same validation, runtime bounds, key and size refusals, write-once comparison, and
 * fail-closed decoding of every read. It never fails with a store error. Thread-safe.
 */
final class InMemoryQueryAudits(limits: QueryAuditLimits, bounds: RuntimeBounds, clock: Clock)
    extends QueryAuditPort {
  import QueryAuditTable._

  private val items = mutable.TreeMap.empty[(String, String), Item]

  def record(audit: QueryAudit): Either[StorageError, AuditWriteOutcome] =
    prepare(audit, bounds, limits, clock.instant()) match {
      case Left(refused) => Right(refused)
      case Right(p) =>
        items.synchronized {
          items.get((p.sessionId, p.queryId)) match {
            case Some(existing) => Right(compare(existing, p))
            case None =>
              items((p.sessionId, p.queryId)) = p.item
              Right(AuditWriteOutcome.Recorded(p.sessionId, p.queryId, p.contentSha256, p.bytes))
          }
        }
    }

  def get(sessionId: String, queryId: String): Either[StorageError, Option[StoredQueryAudit]] =
    keyOf(sessionId, queryId, "GetItem").flatMap { _ =>
      items.synchronized(items.get((sessionId, queryId))) match {
        case None => Right(None)
        case Some(item) =>
          storedOf(item).map(Some(_)).left.map(malformed("in-memory", "GetItem"))
      }
    }

  /** Every stored audit in (sessionId, queryId) order. */
  def recorded: Vector[QueryAudit] =
    items.synchronized(items.values.toVector).flatMap(i => storedOf(i).toOption.map(_.audit))
}
