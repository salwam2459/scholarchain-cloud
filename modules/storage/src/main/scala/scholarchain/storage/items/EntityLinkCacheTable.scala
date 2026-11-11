package scholarchain.storage.items

import scholarchain.core.{MatchDecision, Wire}
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

/**
 * The EntityLinkCache table: core [[MatchDecision]] records, for runtime lookup of how a source
 * record (mention) was linked under one policy version and run. See [[Tables]] for the access
 * patterns.
 *
 * Item layout (`entity-link-cache-item-v1`): `sourceId` (pk), `linkKey` (sk,
 * `<policyVersion>#<runId>#<targetId>`), `decisionId`, `targetId`, `decision` (MatchOutcome token),
 * `confidence` (N), `matchPolicyVersion`, `decidedAt`, `record` (the MatchDecision wire JSON), the
 * provenance attributes from the decision's Provenance, `schemaVersion`, and `contentSha256`. Every
 * attribute is content, so any difference is a conflict. No TTL.
 *
 * Writes are conditional creates; a decision is never replaced. A new run or policy version has a
 * new sort key, so it is added beside the old one.
 */
final class EntityLinkCacheTable(
    store: ItemStore,
    tableName: String,
    writer: ConditionalItemWriter,
    limits: DynamoDbLimits
) {
  import EntityLinkCacheTable._

  private val definition = Tables.EntityLinkCache

  def put(decision: MatchDecision, onRetry: RetryAttempt => Unit): ItemWriteOutcome =
    itemOf(decision) match {
      case Left((key, reason, detail)) =>
        ItemWriteOutcome.Rejected(tableName, key, reason, detail)
      case Right(item) =>
        writer.create(tableName, definition, item, item.attributes.keySet, onRetry)
    }

  /** The decision for one (source, policy version, run, target), or None. */
  def get(
      sourceId: String,
      policyVersion: String,
      runId: String,
      targetId: String
  ): Either[StorageError, Option[MatchDecision]] =
    store
      .get(tableName, ItemKey(definition.keys, sourceId, linkKey(policyVersion, runId, targetId)))
      .flatMap {
        case None       => Right(None)
        case Some(item) => decisionOf(item).map(Some(_)).left.map(corrupt(tableName))
      }

  /**
   * Every candidate decision of `sourceId` under `policyVersion` and `runId`, at most one page of
   * `query-page-limit` items. `lastKey` in the page tells the caller more exist.
   */
  def candidates(
      sourceId: String,
      policyVersion: String,
      runId: String
  ): Either[StorageError, (Vector[MatchDecision], Boolean)] =
    store
      .query(
        tableName,
        definition.keys,
        sourceId,
        Some(s"$policyVersion${Attr.KeySeparator}$runId${Attr.KeySeparator}"),
        limits.queryPageLimit,
        None
      )
      .flatMap { page =>
        val decoded = page.items.map(decisionOf)
        decoded.collectFirst { case Left(e) => e } match {
          case Some(e) => Left(corrupt(tableName)(e))
          case None    => Right((decoded.collect { case Right(d) => d }, page.lastKey.isDefined))
        }
      }
}

object EntityLinkCacheTable {
  val Record = "record"

  def linkKey(policyVersion: String, runId: String, targetId: String): String =
    Vector(policyVersion, runId, targetId).mkString(Attr.KeySeparator)

  /** The item of a decision, or the reject (key, reason, detail) when it may not be stored. */
  def itemOf(d: MatchDecision): Either[(ItemKey, RejectReason, String), Item] = {
    val keys = Tables.EntityLinkCache.keys
    def safe(s: String) = if (s eq null) "" else s
    val key = ItemKey(
      keys,
      safe(if (d eq null) null else d.sourceId),
      if (d eq null) "" else linkKey(safe(d.policyVersion), safe(d.runId), safe(d.targetId))
    )
    if (d eq null) Left((key, RejectReason.InvalidRecord, "decision is null"))
    else
      Wire.validate(d) match {
        case Left(errors) =>
          Left(
            (
              key,
              RejectReason.InvalidRecord,
              errors.map(e => s"${e.path}: ${e.message}").mkString("; ")
            )
          )
        case Right(_)
            if Vector(d.policyVersion, d.runId, d.targetId).exists(_.contains(Attr.KeySeparator)) =>
          Left(
            (
              key,
              RejectReason.InvalidKey,
              s"policy version, run ID, and target ID must not contain '${Attr.KeySeparator}'"
            )
          )
        case Right(_) =>
          val S = AttributeValue.S
          Right(
            Item(
              key.attributes ++ Map(
                "decisionId" -> S(d.decisionId),
                "targetId" -> S(d.targetId),
                "decision" -> S(d.decision.wire),
                "confidence" -> AttributeValue.N(BigDecimal(d.confidence).bigDecimal.toPlainString),
                "matchPolicyVersion" -> S(d.policyVersion),
                "decidedAt" -> S(d.decidedAt),
                Record -> S(Wire.encode(d)),
                Attr.SchemaVersion -> S(Tables.EntityLinkCache.itemSchemaVersion)
              ) ++ ItemProvenance.fromCore(d.provenance).attributes
            )
          )
      }
  }

  /** Decodes and validates the stored decision, and checks that it belongs under the item's key. */
  def decisionOf(item: Item): Either[String, MatchDecision] = {
    val keys = Tables.EntityLinkCache.keys
    for {
      json <- item.string(Record).toRight(s"$Record missing")
      d <- Wire.decode[MatchDecision](json).left.map(_.map(_.message).mkString("; "))
      _ <-
        if (
          item.string(keys.partitionKey).contains(d.sourceId) &&
          item.string(keys.sortKey).contains(linkKey(d.policyVersion, d.runId, d.targetId))
        ) Right(())
        else Left("the stored decision does not match the item key")
    } yield d
  }

  private[items] def corrupt(table: String)(detail: String): StorageError =
    StorageError.Permanent("GetItem", s"$table: unreadable item: $detail")
}
