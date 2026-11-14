package scholarchain.storage.items

import scholarchain.core.{EvidenceBundleId, IdNamespace, StableId}
import scholarchain.storage.config.EvidenceLookupSettings
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.retry.Retrier
import scholarchain.storage.serving.ReadDeadline

/**
 * The DynamoDB [[EvidenceLookupPort]] over the EvidenceBundle table (access pattern E3, see
 * [[Tables]] and [[EvidenceBundleTable]]):
 *
 *   1. Query(`evidence#<evidenceId>`), strongly consistent, paged by `dynamodb.query-page-limit`,
 *      until `max-citations + 1` pointers or the end. Every pointer is checked: its layout version,
 *      its `contentSha256` against its content, its evidence ID, a core token query ID, and a
 *      well-formed bundle ID in the sort key.
 *   1. GetItem(citedQueryId, bundleId) of the first pointer (smallest bundle ID), decoded and
 *      validated by core like every bundle read; the item with the evidence ID must be in it and
 *      its wire JSON must hash to the pointer's `itemSha256`.
 *
 * Every store call runs under the shared bounded retries; the whole lookup runs under its own
 * deadline on its own bounded pool (`evidence-lookup`). [[close]] stops the pool.
 */
final class EvidenceLookup(
    store: ItemStore,
    tableName: String,
    settings: EvidenceLookupSettings,
    queryPageLimit: Int,
    retrier: Retrier,
    deadline: ReadDeadline
) extends EvidenceLookupPort
    with AutoCloseable {
  import EvidenceBundleTable._

  private val keys = Tables.EvidenceBundle.keys
  private type R[A] = Either[CollaborationReadError, A]

  private def attempt[A](op: String)(call: => Either[StorageError, A]): R[A] =
    retrier.run(op, _ => ())(call).left.map(Store(_))

  private def pointers(evidenceId: String, max: Int, step: String => Unit): R[Vector[Item]] = {
    val pk = pointerPartition(evidenceId)
    @annotation.tailrec
    def loop(acc: Vector[Item], after: Option[ItemKey]): R[Vector[Item]] = {
      step("Query")
      val want = math.min(max - acc.size, queryPageLimit)
      attempt("Query")(store.query(tableName, keys, pk, None, want, after)) match {
        case Left(e) => Left(e)
        case Right(page) =>
          val all = acc ++ page.items
          if (all.size >= max || page.lastKey.isEmpty) Right(all.take(max))
          else loop(all, page.lastKey)
      }
    }
    loop(Vector.empty, None)
  }

  private val Token = "[A-Za-z0-9][A-Za-z0-9._:-]*".r

  /** The reference a pointer item holds, or why it is refused. */
  private def refOf(evidenceId: String, item: Item): Either[String, (EvidenceRef, String)] = {
    val contentNames = item.attributes.keySet - Attr.ContentSha256
    for {
      schema <- item.string(Attr.SchemaVersion).toRight(s"${Attr.SchemaVersion} missing")
      _ <-
        if (schema == Tables.EvidencePointer.itemSchemaVersion) Right(())
        else Left(s"${Attr.SchemaVersion} is $schema, not a pointer layout")
      sha <- item.string(Attr.ContentSha256).toRight(s"${Attr.ContentSha256} missing")
      _ <-
        if (ItemContent.hash(item, contentNames) == sha) Right(())
        else Left(s"${Attr.ContentSha256} does not match the pointer's content")
      id <- item.string(PointerEvidenceId).toRight(s"$PointerEvidenceId missing")
      _ <- if (id == evidenceId) Right(()) else Left(s"pointer is for $id, not $evidenceId")
      q <- item.string(PointerQueryId).toRight(s"$PointerQueryId missing")
      _ <- if (Token.matches(q)) Right(()) else Left(s"$PointerQueryId is not a core query ID")
      b <- item.string(keys.sortKey).toRight(s"${keys.sortKey} missing")
      _ <-
        if (StableId.isWellFormed(b, Vector(IdNamespace.EvidenceBundle))) Right(())
        else Left(s"${keys.sortKey} is not a core bundle ID")
      itemSha <- item.string(PointerItemSha256).toRight(s"$PointerItemSha256 missing")
      _ <- ItemProvenance.decode(item)
    } yield (EvidenceRef(q, b), itemSha)
  }

  def evidence(evidenceId: String): R[Option[StoredEvidenceItem]] =
    if (evidenceId == null || !StableId.isWellFormed(evidenceId, Vector(IdNamespace.Evidence)))
      Left(InvalidParameters("not a core evidence ID"))
    else
      deadline.run("evidence", "Query") { step =>
        val max = settings.maxCitations
        pointers(evidenceId, max + 1, step).flatMap { items =>
          val refs = items.zipWithIndex.map { case (i, n) =>
            refOf(evidenceId, i).left.map(e => s"pointer ${n + 1}: $e")
          }
          refs.collectFirst { case Left(e) => e } match {
            case Some(e) => Left(Malformed("evidence", e))
            case None =>
              val all = refs.collect { case Right(r) => r }
              all.headOption match {
                case None => Right(None)
                case Some((first, itemSha)) =>
                  step("GetItem")
                  attempt("GetItem")(
                    store.get(tableName, ItemKey(keys, first.queryId, first.bundleId))
                  ).flatMap {
                    case None =>
                      Left(Malformed("evidence", s"pointer to a missing bundle ${first.bundleId}"))
                    case Some(bundleItem) =>
                      bundleOf(bundleItem)
                        .flatMap { b =>
                          if (
                            b.queryId != first.queryId ||
                            EvidenceBundleId.of(b.queryId, b.items.map(_.evidenceId)) != Right(
                              first.bundleId
                            )
                          ) Left("the cited bundle does not match the pointer")
                          else
                            b.items.find(_.evidenceId == evidenceId) match {
                              case None => Left("the cited bundle does not hold the evidence")
                              case Some(i) if itemSha256(i) != itemSha =>
                                Left("the bundle's item differs from the item the pointer recorded")
                              case Some(i) =>
                                val cited = all.map(_._1)
                                Right(
                                  Some(
                                    StoredEvidenceItem(
                                      i,
                                      Bounded(cited.take(max), max, cited.size > max)
                                    )
                                  )
                                )
                            }
                        }
                        .left
                        .map(Malformed("evidence", _))
                  }
              }
          }
        }
      }

  def close(): Unit = deadline.close()
}

object EvidenceLookup {

  /** The lookup with its own deadline pool, from the `evidence-lookup` section. */
  def fromSettings(
      store: ItemStore,
      tableName: String,
      settings: EvidenceLookupSettings,
      queryPageLimit: Int,
      retrier: Retrier
  ): EvidenceLookup =
    new EvidenceLookup(
      store,
      tableName,
      settings,
      queryPageLimit,
      retrier,
      new ReadDeadline(settings.timeoutMillis, settings.maxConcurrentReads, settings.maxQueuedReads)
    )
}
