package scholarchain.storage.items

import scholarchain.core._
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

/** A stored evidence bundle and, once recorded, the answer that cites it. */
final case class StoredEvidence(bundle: EvidenceBundle, answer: Option[AnswerResponse])

/**
 * The EvidenceBundle table: core [[EvidenceBundle]] records and the [[AnswerResponse]] that cites
 * each. Audit data: no TTL. See [[Tables]] for the access patterns.
 *
 * Item layout (`evidence-bundle-item-v1`): `queryId` (pk), `bundleId` (sk), `record` (the bundle
 * wire JSON), `itemCount` (N), `truncated` (BOOL), the provenance attributes of the bundle's
 * Provenance, `schemaVersion`, `contentSha256`; after the answer, `answer` (AnswerResponse wire
 * JSON) and `answerSha256`. The layout version covers only the attribute set: `record` carries its
 * own core schema version (currently `evidence-bundle-v2`) and is decoded and validated by core
 * `Wire.decode` on every read, so a record core no longer accepts reads as a corrupt item.
 *
 * Conditions: the bundle is a conditional create (the bundle ID is content-derived, so a retried
 * write is Unchanged; a different bundle under the same ID, for example different scores, is a
 * Conflict). The answer is attached with `contentSha256 = :bundleHash AND
 * attribute_not_exists(answerSha256)`, after core's `AnswerResponse.checkAgainst` confirms that
 * every cited evidence ID is in the bundle. A bundle above `max-item-bytes` is rejected (TooLarge);
 * the configured runtime bound on evidence items keeps bundles small.
 *
 * Evidence pointers (access pattern E3, layout `evidence-pointer-item-v1`, Phase 10): after the
 * bundle is stored (Created or Unchanged), `put` writes one pointer item per evidence item, a
 * conditional create under pk `evidence#<evidenceId>`, sk `<bundleId>`, holding `evidenceId`,
 * `citedQueryId` (the bundle's query ID), `evidenceType`, `targetId`, `itemSha256` (SHA-256 of the
 * item's wire JSON in this bundle), the provenance attributes of the evidence item's own
 * Provenance, `schemaVersion`, and `contentSha256`. No text is copied: the evidence item is read
 * from the bundle, and `itemSha256` proves it is the item the pointer was written for. `put`
 * succeeds (Created or Unchanged, the bundle's outcome) only when every pointer is Created or
 * Unchanged; otherwise it returns the first failed pointer outcome, and a retried `put` completes
 * the pointers idempotently. Pointers are never updated or deleted.
 */
final class EvidenceBundleTable(
    store: ItemStore,
    tableName: String,
    writer: ConditionalItemWriter,
    limits: DynamoDbLimits
) {
  import EvidenceBundleTable._

  private val definition = Tables.EvidenceBundle
  private val keys = definition.keys

  def put(bundle: EvidenceBundle, onRetry: RetryAttempt => Unit): ItemWriteOutcome = {
    val key = ItemKey(
      keys,
      if (bundle eq null) "" else Option(bundle.queryId).getOrElse(""),
      if (bundle eq null) "" else Option(bundle.bundleId).getOrElse("")
    )
    if (bundle eq null)
      ItemWriteOutcome.Rejected(tableName, key, RejectReason.InvalidRecord, "bundle is null")
    else
      Wire.validate(bundle) match {
        case Left(errors) =>
          ItemWriteOutcome.Rejected(tableName, key, RejectReason.InvalidRecord, describe(errors))
        case Right(_) =>
          val S = AttributeValue.S
          val item = Item(
            key.attributes ++ Map(
              Record -> S(Wire.encode(bundle)),
              "itemCount" -> AttributeValue.long(bundle.items.size.toLong),
              "truncated" -> AttributeValue.Bool(bundle.truncated),
              Attr.SchemaVersion -> S(definition.itemSchemaVersion)
            ) ++ ItemProvenance.fromCore(bundle.provenance).attributes
          )
          writer.create(tableName, definition, item, item.attributes.keySet, onRetry) match {
            case stored @ (_: ItemWriteOutcome.Created | _: ItemWriteOutcome.Unchanged) =>
              putPointers(bundle, onRetry).getOrElse(stored)
            case refused => refused
          }
      }
  }

  /**
   * Writes one pointer item per evidence item of a stored bundle (conditional creates, in bundle
   * order), or returns the first pointer write that did not end Created or Unchanged. Pointers are
   * written only after the bundle is stored, so a pointer never points at a missing bundle; a put
   * interrupted between the two is completed by the next put of the same bundle (the bundle is then
   * Unchanged and the missing pointers are created, the present ones Unchanged).
   */
  private def putPointers(
      bundle: EvidenceBundle,
      onRetry: RetryAttempt => Unit
  ): Option[ItemWriteOutcome] = {
    val it = bundle.items.iterator
    var failed: Option[ItemWriteOutcome] = None
    while (failed.isEmpty && it.hasNext) {
      val p = pointerItem(bundle, it.next())
      writer.create(tableName, Tables.EvidencePointer, p, p.attributes.keySet, onRetry) match {
        case _: ItemWriteOutcome.Created | _: ItemWriteOutcome.Unchanged => ()
        case other                                                       => failed = Some(other)
      }
    }
    failed
  }

  /** Records the answer that cites a stored bundle (once; never replaced). */
  def attachAnswer(answer: AnswerResponse, onRetry: RetryAttempt => Unit): ItemWriteOutcome = {
    val key = ItemKey(
      keys,
      if (answer eq null) "" else Option(answer.queryId).getOrElse(""),
      if (answer eq null) "" else Option(answer.evidenceBundleId).getOrElse("")
    )
    if (answer eq null)
      ItemWriteOutcome.Rejected(tableName, key, RejectReason.InvalidRecord, "answer is null")
    else
      Wire.validate(answer) match {
        case Left(errors) =>
          ItemWriteOutcome.Rejected(tableName, key, RejectReason.InvalidRecord, describe(errors))
        case Right(_) =>
          writer.read(tableName, key, onRetry) match {
            case Left(e) =>
              ItemWriteOutcome.Rejected(tableName, key, RejectReason.StoreFailure, e.describe)
            case Right(None) =>
              ItemWriteOutcome.Rejected(
                tableName,
                key,
                RejectReason.ItemMissing,
                "no stored bundle under the answer's query and bundle IDs"
              )
            case Right(Some(item)) =>
              (bundleOf(item), item.string(Attr.ContentSha256)) match {
                case (Left(e), _) =>
                  ItemWriteOutcome.Rejected(tableName, key, RejectReason.StoreFailure, e)
                case (_, None) =>
                  ItemWriteOutcome.Rejected(
                    tableName,
                    key,
                    RejectReason.StoreFailure,
                    s"stored bundle has no ${Attr.ContentSha256}"
                  )
                case (Right(bundle), Some(bundleSha)) =>
                  val cross = AnswerResponse.checkAgainst(answer, bundle)
                  if (cross.nonEmpty)
                    ItemWriteOutcome.Rejected(
                      tableName,
                      key,
                      RejectReason.InvalidRecord,
                      describe(cross)
                    )
                  else {
                    val json = Wire.encode(answer)
                    val sha = Sha256.contentHash(json)
                    writer.update(
                      tableName,
                      definition,
                      key,
                      Map(Answer -> AttributeValue.S(json), AnswerSha256 -> AttributeValue.S(sha)),
                      Condition.And(
                        Condition.Equals(Attr.ContentSha256, AttributeValue.S(bundleSha)),
                        Condition.AttributeNotExists(AnswerSha256)
                      ),
                      sha,
                      _.string(AnswerSha256).contains(sha),
                      onRetry
                    )
                  }
              }
          }
      }
  }

  /**
   * The stored bundle, or None. A query ID in the pointer namespace (it contains `#`, which no core
   * query ID can) is None without a store call, so a pointer item is never read as a bundle.
   */
  def get(queryId: String, bundleId: String): Either[StorageError, Option[StoredEvidence]] =
    if (isPointerPartition(queryId)) Right(None)
    else
      store.get(tableName, ItemKey(keys, queryId, bundleId)).flatMap {
        case None => Right(None)
        case Some(item) =>
          storedOf(item).map(Some(_)).left.map(EntityLinkCacheTable.corrupt(tableName))
      }

  /**
   * The bundles of one query, one bounded page; the flag is true when more exist. A query ID in the
   * pointer namespace has none.
   */
  def list(queryId: String): Either[StorageError, (Vector[StoredEvidence], Boolean)] =
    if (isPointerPartition(queryId)) Right((Vector.empty, false))
    else
      store.query(tableName, keys, queryId, None, limits.queryPageLimit, None).flatMap { page =>
        val decoded = page.items.map(storedOf)
        decoded.collectFirst { case Left(e) => e } match {
          case Some(e) => Left(EntityLinkCacheTable.corrupt(tableName)(e))
          case None    => Right((decoded.collect { case Right(s) => s }, page.lastKey.isDefined))
        }
      }
}

object EvidenceBundleTable {
  val Record = "record"
  val Answer = "answer"
  val AnswerSha256 = "answerSha256"

  /** The partition-key prefix of evidence pointer items (`evidence#<evidenceId>`). */
  val PointerPrefix = "evidence" + Attr.KeySeparator
  val PointerEvidenceId = "evidenceId"
  val PointerQueryId = "citedQueryId"
  val PointerEvidenceType = "evidenceType"
  val PointerTargetId = "targetId"
  val PointerItemSha256 = "itemSha256"

  /** True for a partition-key value that no core query ID can take (it contains `#`). */
  def isPointerPartition(queryId: String): Boolean =
    queryId != null && queryId.contains(Attr.KeySeparator)

  def pointerPartition(evidenceId: String): String = PointerPrefix + evidenceId

  /** The SHA-256 of an evidence item's wire JSON, as recorded on its pointer. */
  def itemSha256(item: EvidenceItem): String = Sha256.contentHash(Wire.encode(item))

  /** The pointer item (without `contentSha256`, which the writer adds) of `item` in `bundle`. */
  def pointerItem(bundle: EvidenceBundle, item: EvidenceItem): Item = {
    val S = AttributeValue.S
    val key =
      ItemKey(Tables.EvidencePointer.keys, pointerPartition(item.evidenceId), bundle.bundleId)
    Item(
      key.attributes ++ Map(
        PointerEvidenceId -> S(item.evidenceId),
        PointerQueryId -> S(bundle.queryId),
        PointerEvidenceType -> S(item.evidenceType.wire),
        PointerTargetId -> S(item.targetId),
        PointerItemSha256 -> S(itemSha256(item)),
        Attr.SchemaVersion -> S(Tables.EvidencePointer.itemSchemaVersion)
      ) ++ ItemProvenance.fromCore(item.provenance).attributes
    )
  }

  private def describe(errors: Vector[ValidationError]): String =
    errors.map(e => s"${e.path}: ${e.message}").mkString("; ")

  def bundleOf(item: Item): Either[String, EvidenceBundle] = {
    val keys = Tables.EvidenceBundle.keys
    for {
      json <- item.string(Record).toRight(s"$Record missing")
      b <- Wire.decode[EvidenceBundle](json).left.map(_.map(_.message).mkString("; "))
      _ <-
        if (
          item.string(keys.partitionKey).contains(b.queryId) &&
          item.string(keys.sortKey).contains(b.bundleId)
        ) Right(())
        else Left("the stored bundle does not match the item key")
    } yield b
  }

  def storedOf(item: Item): Either[String, StoredEvidence] =
    for {
      b <- bundleOf(item)
      answer <- item.string(Answer) match {
        case None => Right(None)
        case Some(json) =>
          if (!item.string(AnswerSha256).contains(Sha256.contentHash(json)))
            Left("the stored answer does not match its answerSha256")
          else
            Wire
              .decode[AnswerResponse](json)
              .left
              .map(_.map(_.message).mkString("; "))
              .map(Some(_))
      }
    } yield StoredEvidence(b, answer)
}
