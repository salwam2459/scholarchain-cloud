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
          writer.create(tableName, definition, item, item.attributes.keySet, onRetry)
      }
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

  def get(queryId: String, bundleId: String): Either[StorageError, Option[StoredEvidence]] =
    store.get(tableName, ItemKey(keys, queryId, bundleId)).flatMap {
      case None => Right(None)
      case Some(item) =>
        storedOf(item).map(Some(_)).left.map(EntityLinkCacheTable.corrupt(tableName))
    }

  /** The bundles of one query, one bounded page; the flag is true when more exist. */
  def list(queryId: String): Either[StorageError, (Vector[StoredEvidence], Boolean)] =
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
