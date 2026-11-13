package scholarchain.storage.ports

import scholarchain.core.EvidenceItem

/** A stored evidence bundle that holds an evidence item: its query and bundle IDs. */
final case class EvidenceRef(queryId: String, bundleId: String)

/**
 * One stored evidence item and the bundles that cite it.
 *
 * @param item
 *   the item as stored in the first citing bundle (smallest bundle ID). Every field that identifies
 *   evidence is part of its ID, so every citing bundle holds the same item except, possibly, its
 *   retrieval `score`, which is bundle-specific.
 * @param citedIn
 *   the citing bundles in bundle ID order, at most the configured `max-citations`; `truncated` when
 *   more bundles cite the item
 */
final case class StoredEvidenceItem(item: EvidenceItem, citedIn: Bounded[EvidenceRef])

/**
 * Evidence by evidence ID (`evidence:v1:<sha256>`), for the evidence API. The item is read from the
 * stored, audited bundle that cites it, never rebuilt.
 *
 *   - An ID that is not a core evidence ID is [[CollaborationReadError.InvalidParameters]] (no
 *     store call).
 *   - None means no stored bundle cites the ID.
 *   - A pointer that does not decode, points at a missing bundle, or at a bundle whose item differs
 *     from the one the pointer recorded refuses the read ([[CollaborationReadError.Malformed]]).
 *   - The read runs under its configured deadline ([[CollaborationReadError.Timeout]]); a store
 *     failure after the bounded retries is [[CollaborationReadError.Store]].
 */
trait EvidenceLookupPort {
  def evidence(evidenceId: String): Either[CollaborationReadError, Option[StoredEvidenceItem]]
}
