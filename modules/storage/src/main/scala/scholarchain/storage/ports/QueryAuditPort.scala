package scholarchain.storage.ports

import scholarchain.core.QueryAudit

/**
 * Bounds of the query-audit store. Every value is configured (the DynamoDB-backed store takes them
 * from `scholarchain.storage-loader.dynamodb`); none is a constant in code.
 *
 * @param maxItemBytes
 *   the largest stored item (estimated as attribute-name plus value UTF-8 bytes, an upper estimate
 *   of the DynamoDB item size); a larger audit is refused (TOO_LARGE), never truncated
 * @param maxPartitionKeyBytes
 *   the longest `sessionId` (UTF-8 bytes)
 * @param maxSortKeyBytes
 *   the longest `queryId` (UTF-8 bytes)
 * @param queryPageLimit
 *   the most audits one session listing returns
 */
final case class QueryAuditLimits(
    maxItemBytes: Int,
    maxPartitionKeyBytes: Int,
    maxSortKeyBytes: Int,
    queryPageLimit: Int
)

/**
 * One stored audit: the record as core decoded and validated it, the item's content hash, the time
 * the first successful write recorded it (ISO-8601 UTC; not content, so a retried write keeps the
 * first time), and the estimated stored item size.
 */
final case class StoredQueryAudit(
    audit: QueryAudit,
    contentSha256: String,
    recordedAt: String,
    bytes: Long
)

/** The typed result of one audit write. A write never overwrites a stored audit. */
sealed trait AuditWriteOutcome {
  def sessionId: String
  def queryId: String
}

object AuditWriteOutcome {

  /** No audit existed under (sessionId, queryId); this call stored it. */
  final case class Recorded(sessionId: String, queryId: String, contentSha256: String, bytes: Long)
      extends AuditWriteOutcome

  /** An identical audit was already stored (for example a retried write); nothing was written. */
  final case class Unchanged(sessionId: String, queryId: String, contentSha256: String)
      extends AuditWriteOutcome

  /**
   * A different audit (or an item whose content no longer matches its hash) is stored under the
   * key. The stored item was left as it was.
   */
  final case class Conflict(
      sessionId: String,
      queryId: String,
      existingSha256: Option[String],
      newSha256: String,
      detail: String
  ) extends AuditWriteOutcome

  /**
   * The audit was refused before any store call: INVALID_RECORD (core validation or the configured
   * runtime bounds), INVALID_KEY (a key above its byte bound), or TOO_LARGE (the item is above
   * `maxItemBytes`). Nothing was written.
   */
  final case class Refused(sessionId: String, queryId: String, reason: RejectReason, detail: String)
      extends AuditWriteOutcome
}

/**
 * The durable, write-once store of runtime query audits (core [[QueryAudit]], `query-audit-v1`),
 * keyed by (`sessionId`, `queryId`). One audit is written for every query, including queries that
 * end without a plan or without an evidence bundle.
 *
 *   - `record` validates the audit with core (`Wire.validate`) and the configured runtime bounds
 *     (`QueryAudit.checkBounds`), refuses an oversized item rather than truncating it, and creates
 *     the item only if the key is free. Writing the same audit again is `Unchanged`; a different
 *     audit under the same key is `Conflict`. `Left` is a store failure (after the bounded retry
 *     budget for transient errors): the caller does not know whether the audit was stored and may
 *     call `record` again with the same audit, which then resolves to `Recorded` or `Unchanged`.
 *   - `get` returns the stored audit decoded and validated by core. A stored item that does not
 *     decode, does not validate, does not match its key, or does not match its content hash is
 *     `Left(StorageError.Malformed)`; it is never returned as data (fail closed). Runtime bounds
 *     are not re-applied on read, so a record stays readable after a bound is lowered.
 */
trait QueryAuditPort {
  def record(audit: QueryAudit): Either[StorageError, AuditWriteOutcome]
  def get(sessionId: String, queryId: String): Either[StorageError, Option[StoredQueryAudit]]
}
