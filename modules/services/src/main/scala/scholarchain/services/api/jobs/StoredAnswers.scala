package scholarchain.services.api.jobs

import scholarchain.core.{AnswerResponse, EvidenceBundle}
import scholarchain.storage.items.EvidenceBundleTable
import scholarchain.storage.ports.StorageError

/**
 * Read access to the answers the workflow's audit stage stored with their evidence bundles. The
 * Jobs API serves a finished job's answer from here, so the result a client reads is the stored,
 * audited one.
 */
trait StoredAnswers {
  def find(queryId: String, bundleId: String): Either[StorageError, Option[AnswerResponse]]
}

/**
 * Read access to the stored evidence bundles (decoded and validated by core on every read). The
 * Explain API reads each evidence item's stored `score` from here.
 */
trait StoredBundles {
  def bundle(queryId: String, bundleId: String): Either[StorageError, Option[EvidenceBundle]]
}

/** The EvidenceBundle table (`EvidenceBundleTable.get`, access pattern E1). */
final class EvidenceBundleAnswers(table: EvidenceBundleTable)
    extends StoredAnswers
    with StoredBundles {
  def find(queryId: String, bundleId: String): Either[StorageError, Option[AnswerResponse]] =
    table.get(queryId, bundleId).map(_.flatMap(_.answer))

  def bundle(queryId: String, bundleId: String): Either[StorageError, Option[EvidenceBundle]] =
    table.get(queryId, bundleId).map(_.map(_.bundle))
}
