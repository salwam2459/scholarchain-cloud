package scholarchain.er.adjudication

import scala.collection.immutable.TreeMap

import scholarchain.core.Sha256

/** One cached adjudication: the raw response text and the model version that produced it. */
final case class CachedAdjudication(responseText: String, modelVersion: String)

/**
 * A cache of adjudication responses keyed by [[AdjudicationCache.key]]. Only responses that passed
 * [[AdjudicationResponse.parse]] are stored, so an invalid or failed call is retried by a later
 * run. A hit is validated again before use (validation is deterministic).
 *
 * This module has only [[InMemoryAdjudicationCache]]. A persistent cache (for example on DynamoDB)
 * is a storage adapter and belongs to `storage-engineer`.
 */
trait AdjudicationCache {
  def get(key: String): Option[CachedAdjudication]
  def put(key: String, entry: CachedAdjudication): Unit
}

object AdjudicationCache {
  val KeyVersion = "er-adjudication-cache-v1"

  /**
   * `SHA-256("er-adjudication-cache-v1" LF inputHash LF promptVersion LF modelVersion LF
   * policyVersion)`, written as `sha256:<hex>`. Each part must be non-empty and free of line
   * breaks, so different part tuples never give the same joined text.
   */
  def key(
      inputHash: String,
      promptVersion: String,
      modelVersion: String,
      policyVersion: String
  ): Either[String, String] = {
    val parts = Vector(KeyVersion, inputHash, promptVersion, modelVersion, policyVersion)
    if (parts.exists(p => p == null || p.isEmpty || p.exists(c => c == '\n' || c == '\r')))
      Left("cache key parts must be non-empty and free of line breaks")
    else Right(Sha256.contentHash(parts.mkString("\n")))
  }
}

/** A local, deterministic cache: entries are held in key order. Not shared between processes. */
final class InMemoryAdjudicationCache extends AdjudicationCache {
  private var entries: TreeMap[String, CachedAdjudication] = TreeMap.empty

  def get(key: String): Option[CachedAdjudication] = synchronized(entries.get(key))
  def put(key: String, entry: CachedAdjudication): Unit =
    synchronized { entries = entries.updated(key, entry) }

  /** Every entry in key order. */
  def snapshot: Vector[(String, CachedAdjudication)] = synchronized(entries.toVector)
}
