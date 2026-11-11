package scholarchain.storage.items

import java.time.Clock

import scholarchain.core._
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

/**
 * One stored query of a session: the core [[QueryPlan]], the provenance of the data release it was
 * answered against, and, once answered, the evidence bundle and answer hash.
 */
final case class QuerySessionRecord(
    sessionId: String,
    queryId: String,
    plan: QueryPlan,
    provenance: ItemProvenance,
    createdAt: String,
    expiresAt: Long,
    version: Long,
    evidenceBundleId: Option[String],
    answerSha256: Option[String]
)

/**
 * The QuerySession table, the only table with TTL. See [[Tables]] for the access patterns and the
 * TTL justification.
 *
 * Item layout (`query-session-item-v1`): `sessionId` (pk, a core token), `queryId` (sk, the plan's
 * query ID), `plan` (QueryPlan wire JSON), `plannerVersion`, the provenance attributes of the
 * served data release, `schemaVersion`, `contentSha256` (over those content attributes only),
 * `createdAt` (ISO-8601 UTC), `expiresAt` (N, epoch seconds: createdAt plus
 * `dynamodb.query-session-ttl-seconds`), `version` (N, starts at 1), and after the answer
 * `evidenceBundleId` and `answerSha256`.
 *
 * Conditions: the create is `attribute_not_exists(sessionId)`; a retried create of the same plan is
 * Unchanged (times and TTL are not content), a different plan under the same key is a Conflict.
 * Recording the answer is `version = :expected AND attribute_not_exists(answerSha256)` and sets
 * `version` to expected + 1; recording the same answer again is Unchanged, a different one is a
 * Conflict.
 *
 * Reads ignore items whose `expiresAt` has passed, because TTL deletion happens some time after
 * expiry, not at it.
 */
final class QuerySessionTable(
    store: ItemStore,
    tableName: String,
    writer: ConditionalItemWriter,
    limits: DynamoDbLimits,
    clock: Clock
) {
  import QuerySessionTable._

  private val definition = Tables.QuerySession
  private val keys = definition.keys

  def create(
      sessionId: String,
      plan: QueryPlan,
      provenance: Provenance,
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val queryId = if (plan eq null) "" else Option(plan.queryId).getOrElse("")
    val key = ItemKey(keys, Option(sessionId).getOrElse(""), queryId)
    val errors =
      Checks.token("$.sessionId", sessionId) ++
        (if (plan eq null) Vector(ValidationError("$.plan", ValidationCode.MissingField, "null"))
         else QueryPlan.validator.errorsAt(plan, "$.plan")) ++
        (if (provenance eq null)
           Vector(ValidationError("$.provenance", ValidationCode.MissingField, "null"))
         else Provenance.validator.errorsAt(provenance, "$.provenance"))
    if (errors.nonEmpty)
      ItemWriteOutcome.Rejected(
        tableName,
        key,
        RejectReason.InvalidRecord,
        errors.map(e => s"${e.path}: ${e.message}").mkString("; ")
      )
    else {
      val now = clock.instant()
      val S = AttributeValue.S
      val content = key.attributes ++ Map(
        Plan -> S(Wire.encode(plan)),
        "plannerVersion" -> S(plan.plannerVersion),
        Attr.SchemaVersion -> S(definition.itemSchemaVersion)
      ) ++ ItemProvenance.fromCore(provenance).attributes
      val item = Item(
        content ++ Map(
          CreatedAt -> S(now.toString),
          Attr.ExpiresAt -> AttributeValue.long(now.getEpochSecond + limits.querySessionTtlSeconds),
          Version -> AttributeValue.long(1L)
        )
      )
      writer.create(tableName, definition, item, content.keySet, onRetry)
    }
  }

  /** Attaches the answer's evidence bundle and answer hash, conditioned on `expectedVersion`. */
  def recordAnswer(
      sessionId: String,
      queryId: String,
      expectedVersion: Long,
      evidenceBundleId: String,
      answerSha256: String,
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val key = ItemKey(keys, sessionId, queryId)
    if (!StableId.isWellFormed(evidenceBundleId, Vector(IdNamespace.EvidenceBundle)))
      ItemWriteOutcome.Rejected(
        tableName,
        key,
        RejectReason.InvalidRecord,
        s"not an evidence bundle ID: '$evidenceBundleId'"
      )
    else if (!Sha256.isContentHash(answerSha256))
      ItemWriteOutcome.Rejected(
        tableName,
        key,
        RejectReason.InvalidRecord,
        s"not a content hash: '$answerSha256'"
      )
    else
      writer.update(
        tableName,
        definition,
        key,
        Map(
          EvidenceBundleId -> AttributeValue.S(evidenceBundleId),
          AnswerSha256 -> AttributeValue.S(answerSha256),
          Version -> AttributeValue.long(expectedVersion + 1)
        ),
        Condition.And(
          Condition.Equals(Version, AttributeValue.long(expectedVersion)),
          Condition.AttributeNotExists(AnswerSha256)
        ),
        answerSha256,
        existing =>
          existing.string(AnswerSha256).contains(answerSha256) &&
            existing.string(EvidenceBundleId).contains(evidenceBundleId),
        onRetry
      )
  }

  /** One query of a session; None when absent or expired. */
  def get(sessionId: String, queryId: String): Either[StorageError, Option[QuerySessionRecord]] =
    store.get(tableName, ItemKey(keys, sessionId, queryId)).flatMap {
      case None => Right(None)
      case Some(item) =>
        recordOf(item) match {
          case Left(e)                          => Left(EntityLinkCacheTable.corrupt(tableName)(e))
          case Right(r) if expired(r.expiresAt) => Right(None)
          case Right(r)                         => Right(Some(r))
        }
    }

  /** The unexpired queries of a session, one bounded page; the flag is true when more exist. */
  def list(sessionId: String): Either[StorageError, (Vector[QuerySessionRecord], Boolean)] =
    store.query(tableName, keys, sessionId, None, limits.queryPageLimit, None).flatMap { page =>
      val decoded = page.items.map(recordOf)
      decoded.collectFirst { case Left(e) => e } match {
        case Some(e) => Left(EntityLinkCacheTable.corrupt(tableName)(e))
        case None =>
          Right(
            (
              decoded.collect { case Right(r) if !expired(r.expiresAt) => r },
              page.lastKey.isDefined
            )
          )
      }
    }

  private def expired(expiresAt: Long): Boolean = expiresAt <= clock.instant().getEpochSecond
}

object QuerySessionTable {
  val Plan = "plan"
  val CreatedAt = "createdAt"
  val Version = "version"
  val EvidenceBundleId = "evidenceBundleId"
  val AnswerSha256 = "answerSha256"

  def recordOf(item: Item): Either[String, QuerySessionRecord] = {
    val keys = Tables.QuerySession.keys
    for {
      sessionId <- item.string(keys.partitionKey).toRight("sessionId missing")
      queryId <- item.string(keys.sortKey).toRight("queryId missing")
      json <- item.string(Plan).toRight(s"$Plan missing")
      plan <- Wire.decode[QueryPlan](json).left.map(_.map(_.message).mkString("; "))
      _ <- if (plan.queryId == queryId) Right(()) else Left("plan queryId differs from the key")
      prov <- ItemProvenance.decode(item)
      created <- item.string(CreatedAt).toRight(s"$CreatedAt missing")
      expires <- item.long(Attr.ExpiresAt).toRight(s"${Attr.ExpiresAt} missing")
      version <- item.long(Version).toRight(s"$Version missing")
    } yield QuerySessionRecord(
      sessionId,
      queryId,
      plan,
      prov,
      created,
      expires,
      version,
      item.string(EvidenceBundleId),
      item.string(AnswerSha256)
    )
  }
}
