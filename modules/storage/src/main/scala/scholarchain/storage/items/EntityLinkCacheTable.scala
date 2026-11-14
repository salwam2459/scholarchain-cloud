package scholarchain.storage.items

import scholarchain.core.{MatchDecision, MatchDecisionId, Wire}
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

/**
 * The EntityLinkCache table: core [[MatchDecision]] records, for runtime lookup of how a source
 * record (mention) was linked under one policy version and run. See [[Tables]] for the access
 * patterns.
 *
 * Item layout (`entity-link-cache-item-v2`): `sourceId` (pk), `linkKey` (sk,
 * `<policyVersion>#<runId>#<targetId>`), `decisionId`, `targetId`, `decision` (MatchOutcome token),
 * `confidence` (N), `matchPolicyVersion`, `decidedAt`, `record` (the MatchDecision wire JSON), the
 * provenance attributes from the decision's Provenance, `schemaVersion`, and `contentSha256`. An
 * adjudicated decision also carries `supersedesDecisionId`, the policy-stage decision ID
 * ([[MatchDecisionId.of]]) of the same (source, target, policy version, run). Every attribute is
 * content, so any difference is a conflict. No TTL.
 *
 * Writes are conditional creates. A new run or policy version has a new sort key, so it is added
 * beside the old one.
 *
 * Supersedes rule (match-decision-v2). Since an LLM adjudication has its own decision ID
 * ([[MatchDecisionId.adjudicated]]) but the same (sourceId, targetId, policyVersion, runId) as the
 * policy-stage decision it revisits, both map to one item key. The key holds the authoritative
 * decision for the pair: the adjudicated one when it exists, else the policy-stage one.
 *   - An adjudicated decision whose key holds that pair's policy-stage decision replaces it with
 *     [[ConditionalItemWriter.replace]], conditioned on the stored content hash (Updated), so the
 *     result does not depend on load order and a concurrent writer is never overwritten blind. Each
 *     step is decided against a fresh read, so a writer that finds its own content already stored
 *     (the same adjudication landed by a concurrent writer) is Unchanged, whatever the
 *     interleaving.
 *   - A policy-stage decision whose key already holds an adjudication superseding it writes nothing
 *     and is Unchanged: the key already holds the authoritative record for it (a replayed load, or
 *     base and adjudicated files loaded in either order). Its content is not compared, because the
 *     superseded content is not kept; the stored adjudication names it by `supersedesDecisionId`.
 *   - Anything else under a taken key (a different policy-stage decision, a second adjudication by
 *     another model or prompt version, a corrupt stored item) is a Conflict, and the stored item is
 *     kept. Reads ([[get]], [[candidates]]) therefore return only authoritative decisions.
 *
 * Item schema versions. v2 (`entity-link-cache-item-v2`, [[Tables.EntityLinkCache]]) is the only
 * version written; it introduced `supersedesDecisionId` and the hash-conditioned replace above. v1
 * items ([[LegacyV1]]), written before the supersedes rule, are accepted read-only and treated as
 * policy-stage records:
 *   - a v1 item decodes only when it holds a policy-stage decision and no `supersedesDecisionId`
 *     (v1 had no adjudication semantics, so a v1 item holding an adjudication may be an
 *     order-dependent winner; it is refused as unreadable);
 *   - a v1 item is never rewritten in place: the same policy-stage decision again is Unchanged, an
 *     adjudication of its pair supersedes it with a v2 item (the hash-conditioned replace, as for a
 *     v2 policy-stage item), and anything else is a Conflict that keeps it;
 *   - any other or missing `schemaVersion` is refused as unreadable (fail closed).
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
        writer.create(tableName, definition, item, item.attributes.keySet, onRetry) match {
          case c: ItemWriteOutcome.Conflict => supersede(decision, item, c, onRetry)
          case other                        => other
        }
    }

  /**
   * Applies the supersedes rule after a create found a different item under the key.
   *
   * Every decision is taken against what is stored at that moment, never against an earlier read
   * (the create's read-back may be stale by now). Each round reads the item (strongly consistent)
   * and classifies it:
   *   - content identical to the new item: Unchanged (another writer already stored it, for example
   *     the same adjudication winning a supersede race after this writer's create failed);
   *   - the same policy-stage decision as an intact v1 item: Unchanged (never rewritten);
   *   - the pair's intact policy-stage decision, the new item an adjudication: a replace
   *     conditioned on the hash just read. If that condition fails, the next round re-reads and
   *     re-classifies, so an identical adjudication landed meanwhile is Unchanged and a different
   *     one is a Conflict;
   *   - an intact adjudication superseding the new policy-stage decision: Unchanged;
   *   - anything else (a different adjudication, a different policy-stage decision, a corrupt
   *     item): Conflict, and the stored item is kept.
   * Rounds are bounded by the configured retry `max-attempts`; exhausting them is a Conflict.
   */
  private def supersede(
      d: MatchDecision,
      item: Item,
      conflict: ItemWriteOutcome.Conflict,
      onRetry: RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val key = conflict.key
    val contentNames = item.attributes.keySet
    val newSha = ItemContent.hash(item, contentNames)
    val maxRounds = math.max(1, writer.maxAttempts)

    def conflictWith(existing: Item, detail: String) =
      ItemWriteOutcome.Conflict(tableName, key, existing.string(Attr.ContentSha256), newSha, detail)

    @annotation.tailrec
    def round(n: Int, last: ItemWriteOutcome.Conflict): ItemWriteOutcome =
      writer.read(tableName, key, onRetry) match {
        case Left(e) =>
          ItemWriteOutcome.Rejected(tableName, key, RejectReason.StoreFailure, e.describe)
        case Right(None) => last
        case Right(Some(existing)) =>
          val storedSha = existing.string(Attr.ContentSha256)
          val recomputed =
            ItemContent.hash(existing, existing.attributes.keySet - Attr.ContentSha256)
          val intact = storedSha.contains(recomputed)
          val legacy = existing.string(Attr.SchemaVersion).contains(LegacyV1)
          val decoded = decisionOf(existing)
          val replaced: Option[ItemWriteOutcome] = decoded match {
            case Right(stored) if intact && isAdjudicated(d) && !isAdjudicated(stored) =>
              Some(writer.replace(tableName, definition, item, contentNames, recomputed, onRetry))
            case _ => None
          }
          replaced match {
            case Some(c: ItemWriteOutcome.Conflict) if n < maxRounds => round(n + 1, c)
            case Some(c: ItemWriteOutcome.Conflict) =>
              c.copy(detail =
                s"${c.detail}; the stored item changed in each of $maxRounds supersede rounds"
              )
            case Some(other) => other
            case None =>
              decoded match {
                case Right(_) if intact && recomputed == newSha =>
                  ItemWriteOutcome.Unchanged(
                    tableName,
                    key,
                    newSha,
                    ItemContent.estimatedBytes(existing)
                  )
                case Right(stored) if intact && legacy && !isAdjudicated(d) && stored == d =>
                  ItemWriteOutcome.Unchanged(tableName, key, recomputed, 0L)
                case Right(stored)
                    if intact && !isAdjudicated(d) && isAdjudicated(stored) &&
                      existing.string(SupersedesDecisionId).contains(d.decisionId) =>
                  ItemWriteOutcome.Unchanged(tableName, key, recomputed, 0L)
                case _ if !intact =>
                  conflictWith(
                    existing,
                    s"the stored item's ${Attr.ContentSha256} (${storedSha.getOrElse("none")}) " +
                      s"does not match its content ($recomputed)"
                  )
                case Right(_) =>
                  conflictWith(
                    existing,
                    s"stored content $recomputed differs from new content $newSha"
                  )
                case Left(e) =>
                  conflictWith(existing, s"the stored item is unreadable: $e")
              }
          }
      }

    round(1, conflict)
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

  /**
   * The item schema written before the supersedes rule; read-only (see the class comment). The
   * written version is the `itemSchemaVersion` of [[Tables.EntityLinkCache]].
   */
  val LegacyV1 = "entity-link-cache-item-v1"

  /** On adjudicated items: the policy-stage decision ID the item supersedes. */
  val SupersedesDecisionId = "supersedesDecisionId"

  /** True for an LLM-adjudicated decision (core: both model and prompt versions set). */
  def isAdjudicated(d: MatchDecision): Boolean =
    d.modelVersion != null && d.modelVersion.isDefined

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
        case Right(_) if isAdjudicated(d) && supersededId(d).isLeft =>
          Left((key, RejectReason.InvalidRecord, supersededId(d).left.getOrElse("")))
        case Right(_) =>
          val S = AttributeValue.S
          val supersedes =
            if (isAdjudicated(d)) supersededId(d).toOption.map(SupersedesDecisionId -> S(_)).toMap
            else Map.empty[String, AttributeValue]
          Right(
            Item(
              key.attributes ++ supersedes ++ Map(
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

  /** The policy-stage decision ID of the decision's (source, target, policy version, run). */
  private def supersededId(d: MatchDecision): Either[String, String] =
    MatchDecisionId.of(d.sourceId, d.targetId, d.policyVersion, d.runId)

  /**
   * Decodes and validates the stored decision, and checks that it belongs under the item's key and
   * that its item schema version is readable: the current version, or a v1 ([[LegacyV1]]) item
   * holding a policy-stage decision without `supersedesDecisionId`.
   */
  def decisionOf(item: Item): Either[String, MatchDecision] = {
    val keys = Tables.EntityLinkCache.keys
    val current = Tables.EntityLinkCache.itemSchemaVersion
    val schema = item.string(Attr.SchemaVersion)
    for {
      _ <-
        if (schema.contains(current) || schema.contains(LegacyV1)) Right(())
        else
          Left(
            s"${Attr.SchemaVersion} must be $current or $LegacyV1, got ${schema.getOrElse("none")}"
          )
      json <- item.string(Record).toRight(s"$Record missing")
      d <- Wire.decode[MatchDecision](json).left.map(_.map(_.message).mkString("; "))
      _ <-
        if (
          item.string(keys.partitionKey).contains(d.sourceId) &&
          item.string(keys.sortKey).contains(linkKey(d.policyVersion, d.runId, d.targetId))
        ) Right(())
        else Left("the stored decision does not match the item key")
      _ <-
        if (
          schema.contains(LegacyV1) &&
          (isAdjudicated(d) || item.attributes.contains(SupersedesDecisionId))
        )
          Left(
            s"a $LegacyV1 item may hold only a policy-stage decision (v1 has no supersedes rule)"
          )
        else Right(())
    } yield d
  }

  private[items] def corrupt(table: String)(detail: String): StorageError =
    StorageError.Permanent("GetItem", s"$table: unreadable item: $detail")
}
