package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.Config
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.retry.RetryPolicy

/**
 * Bounds of the durable job registry (`JobRegistry`: Idempotency-Key bindings and job records, one
 * DynamoDB table).
 *
 * @param table
 *   the configured (unprefixed) table name; the deployed name is core's
 *   `storage.dynamodb-table-prefix` followed by it ([[resolve]])
 * @param idempotencyRetentionSeconds
 *   how long an Idempotency-Key binding lives (also its DynamoDB TTL); at most
 *   `jobRetentionSeconds`, so a replayed key always finds its job
 * @param jobRetentionSeconds
 *   how long a job record lives after its last write (also its DynamoDB TTL)
 * @param timeoutMillis
 *   the wall-time budget of one registry call, its store calls and retries included
 * @param apiCallTimeoutMillis
 *   the SDK API-call timeout of one DynamoDB request; below `timeoutMillis`, so an abandoned call
 *   ends on its own
 * @param maxConcurrentCalls
 *   the threads that run registry calls under the deadline
 * @param maxQueuedCalls
 *   the calls that may wait for a thread; more are refused as Throttled
 * @param maxIdBytes
 *   the largest Idempotency-Key, job ID, or fingerprint (UTF-8 bytes)
 * @param maxPayloadBytes
 *   the largest job payload (UTF-8 bytes); the item stays below the DynamoDB item size limit
 * @param retry
 *   the bounded retry budget of transient store failures (throttling included)
 */
final case class JobRegistrySettings(
    table: String,
    idempotencyRetentionSeconds: Long,
    jobRetentionSeconds: Long,
    timeoutMillis: Long,
    apiCallTimeoutMillis: Long,
    maxConcurrentCalls: Int,
    maxQueuedCalls: Int,
    maxIdBytes: Int,
    maxPayloadBytes: Int,
    retry: RetryPolicy
) {
  def resolve(prefix: String): JobRegistrySettings = copy(table = prefix + table)
}

/**
 * Loads `scholarchain.storage-loader.job-registry`. Like `query-audit`, the section is separate
 * from [[StorageLoaderSettings]], so deployments that run no query service need none of it. It
 * fails closed: every key is required, `__UNSET__` and empty values are refused, there is no
 * default in code, and the table name must differ from every other configured table name.
 *
 * {{{
 * scholarchain.storage-loader.job-registry {
 *   table = "JobRegistry"
 *   idempotency-retention-seconds = 86400
 *   job-retention-seconds = 86400
 *   timeout-ms = 2000
 *   api-call-timeout-ms = 1500
 *   max-concurrent-calls = 16
 *   max-queued-calls = 64
 *   max-id-bytes = 512
 *   max-payload-bytes = 262144
 *   retry { max-attempts = 3, base-delay-ms = 50, max-delay-ms = 400 }
 * }
 * }}}
 *
 * Checks: every number >= 1 (`retry.base-delay-ms` >= 0); both retentions <=
 * [[MaxRetentionSeconds]]; `idempotency-retention-seconds` <= `job-retention-seconds`;
 * `api-call-timeout-ms` < `timeout-ms`; `max-id-bytes` <= [[MaxIdBytes]] (the item key prefixes
 * plus the ID stay within the DynamoDB partition key bound); `max-payload-bytes` <=
 * [[MaxPayloadBytes]] (the item stays below the 400 KB DynamoDB item size limit with room for the
 * other attributes).
 */
object JobRegistrySettings {
  val Root: String = s"${StorageLoaderSettings.Root}.job-registry"

  /** The partition key holds `job#<jobId>`; DynamoDB partition keys are at most 2048 bytes. */
  val MaxIdBytes: Int = 1024

  /**
   * The largest `idempotency-retention-seconds` and `job-retention-seconds`: 2592000 s (30 days),
   * the same bound the query API applies. A registry binding or job is disposable request state
   * (DynamoDB TTL), and the bound keeps every expiry (`now` plus a retention) far inside the
   * `Instant` range, so an expiry can never overflow at request time.
   */
  val MaxRetentionSeconds: Long = 2592000L

  /** DynamoDB items are at most 400 KB (409600 bytes); the other attributes need < 10 KB. */
  val MaxPayloadBytes: Int = 393216

  private val SafeTableName = "[A-Za-z0-9_.-]+".r

  private type Errors = scala.collection.mutable.Builder[String, Vector[String]]

  def fromConfig(
      c: Config,
      otherTables: Vector[String]
  ): Either[Vector[String], JobRegistrySettings] = {
    val errors = Vector.newBuilder[String]
    def key(k: String) = s"$Root.$k"
    val table = text(c, key("table"), errors) match {
      case Some(v) if !SafeTableName.matches(v) =>
        errors += s"${key("table")}: must match [A-Za-z0-9_.-]+: '$v'"; ""
      case Some(v) if otherTables.contains(v) =>
        errors += s"${key("table")}: '$v' is already another table's name"; ""
      case Some(v) => v
      case None    => ""
    }
    def p(k: String): Long = number(c, key(k), 1L, errors)
    def i(k: String): Int = {
      val n = p(k)
      if (n > Int.MaxValue) { errors += s"${key(k)}: must be <= ${Int.MaxValue}"; 0 }
      else n.toInt
    }
    def retention(k: String): Long = {
      val n = p(k)
      if (n > MaxRetentionSeconds) {
        errors += s"${key(k)}: must be <= $MaxRetentionSeconds (30 days), got $n"; 0L
      } else n
    }
    val idemRetention = retention("idempotency-retention-seconds")
    val jobRetention = retention("job-retention-seconds")
    val timeout = p("timeout-ms")
    val apiTimeout = p("api-call-timeout-ms")
    val concurrent = i("max-concurrent-calls")
    val queued = i("max-queued-calls")
    val maxId = i("max-id-bytes")
    val maxPayload = i("max-payload-bytes")
    val attempts = i("retry.max-attempts")
    val base = number(c, key("retry.base-delay-ms"), 0L, errors)
    val maxDelay = number(c, key("retry.max-delay-ms"), 0L, errors)
    if (idemRetention > 0 && jobRetention > 0 && idemRetention > jobRetention)
      errors += s"${key("idempotency-retention-seconds")} ($idemRetention) must be <= " +
        s"${key("job-retention-seconds")} ($jobRetention), so a replayed key finds its job"
    if (timeout > 0 && apiTimeout > 0 && apiTimeout >= timeout)
      errors += s"${key("api-call-timeout-ms")} ($apiTimeout) must be < ${key("timeout-ms")} ($timeout)"
    if (maxId > MaxIdBytes) errors += s"${key("max-id-bytes")}: must be <= $MaxIdBytes"
    if (maxPayload > MaxPayloadBytes)
      errors += s"${key("max-payload-bytes")}: must be <= $MaxPayloadBytes"
    val retry = RetryPolicy.validated(math.max(attempts, 1), base, maxDelay) match {
      case Left(es) => es.foreach(e => errors += s"${key("retry")}: $e"); None
      case Right(r) => Some(r)
    }
    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        JobRegistrySettings(
          table,
          idemRetention,
          jobRetention,
          timeout,
          apiTimeout,
          concurrent,
          queued,
          maxId,
          maxPayload,
          retry.get
        )
      )
  }

  private def text(c: Config, key: String, errors: Errors): Option[String] =
    Try(c.getString(key).trim).toEither match {
      case Left(e) => errors += s"$key: ${e.getMessage}"; None
      case Right(v) if v == ConfigLoader.Placeholder =>
        errors += s"$key: still ${ConfigLoader.Placeholder}"; None
      case Right(v) if v.isEmpty => errors += s"$key: empty"; None
      case Right(v)              => Some(v)
    }

  private def number(c: Config, key: String, lo: Long, errors: Errors): Long =
    text(c, key, errors) match {
      case None => 0L
      case Some(v) =>
        v.toLongOption match {
          case None              => errors += s"$key: not an integer: '$v'"; 0L
          case Some(n) if n < lo => errors += s"$key: must be >= $lo, got $n"; 0L
          case Some(n)           => n
        }
    }
}
