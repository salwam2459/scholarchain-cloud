package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.{Config, ConfigValueType}
import scholarchain.core.TimeWindow
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.ports.EmbeddingLimits
import scholarchain.storage.retry.RetryPolicy

/**
 * The deterministic selection of a bounded subset of the export (rule `embedding-selection-v1`, see
 * `scholarchain.storage.embedding.EmbeddingPlanner`).
 *
 * @param windows
 *   the summary windows read (canonical `YYYY-YYYY`, each a manifest window)
 * @param seed
 *   a token mixed into every row's rank; a different seed selects a different (equally
 *   deterministic) subset
 * @param perIndexMaxItems
 *   the most rows selected per logical index (exactly the five logical names; 0 selects none)
 * @param maxItems
 *   the most rows in the whole plan
 */
final case class EmbeddingSelection(
    windows: Vector[String],
    seed: String,
    perIndexMaxItems: Map[String, Int],
    maxItems: Int
)

/**
 * Bounds of one embedding queue invocation. Every value is configured; none is a default in code.
 *
 * @param maxItemsPerRun
 *   the most plan rows one invocation processes (batches already checkpointed do not count); the
 *   rest stays pending for the next invocation
 * @param embedBatchSize
 *   rows per plan batch: the unit of checkpointing; its vectors are written in PutVectors calls of
 *   at most `s3vectors.batch-size`
 * @param concurrency
 *   the most embedding calls in flight at once
 * @param timeBudgetMillis
 *   no new batch starts once this much wall time has passed (configured in seconds)
 * @param summaryMaxRecords
 *   the most reject and duplicate records listed in the run summary (counts are always complete;
 *   the run ledger holds every record)
 */
final case class EmbeddingQueueSettings(
    selection: EmbeddingSelection,
    maxItemsPerRun: Int,
    embedBatchSize: Int,
    concurrency: Int,
    timeBudgetMillis: Long,
    summaryMaxRecords: Int
)

/**
 * Amazon Bedrock transport bounds for the Titan embedding adapter. The model ID, dimensions,
 * normalization, Region, credentials profile, and model version are not here: they are rag's model
 * policy (`scholarchain.rag.embedding` and core's `models.embedding-model-id`), handed to the
 * adapter by the composition root as a `TitanModelBinding`.
 *
 * @param maxInputChars
 *   the service's longest input in characters (code points); a longer input is refused before any
 *   call
 * @param allowedDimensions
 *   the output dimensions the model accepts
 * @param apiCallTimeoutMillis
 *   the SDK timeout of one whole InvokeModel call
 * @param apiCallAttemptTimeoutMillis
 *   the SDK timeout of one HTTP attempt
 * @param retry
 *   the bounded retry budget of InvokeModel (shared `Retrier`, full jitter); SDK retries are off
 */
final case class BedrockLimits(
    maxInputChars: Int,
    allowedDimensions: Set[Int],
    apiCallTimeoutMillis: Long,
    apiCallAttemptTimeoutMillis: Long,
    retry: RetryPolicy
) extends EmbeddingLimits

/** The embedding queue and Bedrock sections, read together. */
final case class EmbeddingIngestionSettings(queue: EmbeddingQueueSettings, bedrock: BedrockLimits)

/**
 * Reads `scholarchain.storage-loader.embedding-queue` and `scholarchain.storage-loader.bedrock`
 * from the same HOCON file as [[StorageLoaderSettings]]. They are a separate read so that loaders
 * that do not embed need neither section. Every key is required, `__UNSET__` is refused, and
 * loading fails closed with every problem listed.
 *
 * {{{
 * scholarchain.storage-loader {
 *   embedding-queue {
 *     max-items-per-run, embed-batch-size, concurrency, time-budget-seconds, summary-max-records
 *     selection {
 *       windows = [ ... ], seed, max-items
 *       per-index-max-items { <exactly the five logical index names> = <rows> }
 *     }
 *   }
 *   bedrock {
 *     max-input-chars, allowed-dimensions = [ ... ], api-call-timeout-ms,
 *     api-call-attempt-timeout-ms, retry { max-attempts, base-delay-ms, max-delay-ms }
 *   }
 * }
 * }}}
 *
 * Cross-checks with the loaded storage settings: `s3vectors.max-text-bytes` must not exceed
 * `s3.max-object-bytes` (every text becomes one object), and `max-items-per-run` must be at least
 * `embed-batch-size` (else no batch could ever run).
 */
object EmbeddingQueueSettings {
  val Root: String = StorageLoaderSettings.Root
  val SeedPattern = "[A-Za-z0-9._-]{1,64}".r

  def fromConfig(
      c: Config,
      storage: StorageLoaderSettings
  ): Either[Vector[String], EmbeddingIngestionSettings] = parse(c, Some(storage))

  /**
   * The reads and checks of [[fromConfig]]; the cross-checks with the storage settings run only
   * when they are given (`None` only for the key discovery of [[StorageLoaderKeys]]).
   */
  private[config] def parse(
      c: Config,
      storageOpt: Option[StorageLoaderSettings]
  ): Either[Vector[String], EmbeddingIngestionSettings] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def raw(k: String): Option[String] =
      Try(c.getString(at(k)).trim).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; None
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"; None
        case Right(v) if v.isEmpty => errors += s"${at(k)}: empty"; None
        case Right(v)              => Some(v)
      }
    def long(k: String, lo: Long): Long =
      raw(k)
        .flatMap(v =>
          v.toLongOption match {
            case None              => errors += s"${at(k)}: not an integer: $v"; None
            case Some(n) if n < lo => errors += s"${at(k)}: must be >= $lo, got $n"; None
            case Some(n)           => Some(n)
          }
        )
        .getOrElse(0L)
    def int(k: String, lo: Int): Int = {
      val n = long(k, lo.toLong)
      if (n > Int.MaxValue) { errors += s"${at(k)}: must be <= ${Int.MaxValue}"; 0 }
      else n.toInt
    }
    def strings(k: String): Vector[String] =
      Try(c.getStringList(at(k))).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; Vector.empty
        case Right(list) =>
          val vs = Vector.from(list.toArray(new Array[String](0))).map(_.trim)
          if (vs.isEmpty) errors += s"${at(k)}: empty"
          if (vs.contains(ConfigLoader.Placeholder))
            errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"
          if (vs.distinct.size != vs.size) errors += s"${at(k)}: not distinct"
          vs
      }

    val q = "embedding-queue"
    val windows = strings(s"$q.selection.windows")
    windows.foreach { w =>
      TimeWindow.parse(w) match {
        case Left(e) => errors += s"${at(s"$q.selection.windows")}: $e"
        case Right(tw) if s"${tw.startYear}-${tw.endYear}" != w =>
          errors += s"${at(s"$q.selection.windows")}: '$w' is not canonical YYYY-YYYY text"
        case Right(_) => ()
      }
    }
    val seed = raw(s"$q.selection.seed").getOrElse("")
    if (seed.nonEmpty && !SeedPattern.matches(seed))
      errors += s"${at(s"$q.selection.seed")}: must match $SeedPattern"
    val capsKey = s"$q.selection.per-index-max-items"
    val logical = S3VectorsSettings.RequiredIndexes
    val capKeys: Vector[String] =
      Try {
        if (
          c.hasPath(at(capsKey)) && c.getValue(at(capsKey)).valueType() == ConfigValueType.OBJECT
        ) {
          val ks = c.getObject(at(capsKey)).keySet()
          (ks.toArray(new Array[String](ks.size())): Array[String]).toVector.sorted
        } else {
          errors += s"${at(capsKey)}: must be an object keyed by the logical indexes ${logical.mkString(", ")}"
          Vector.empty[String]
        }
      }.getOrElse(Vector.empty)
    capKeys.filterNot(logical.contains).foreach { k =>
      errors += s"${at(s"$capsKey.$k")}: unknown logical index '$k'"
    }
    val caps = logical.map(n => n -> int(s"$capsKey.$n", 0)).toMap
    val selection = EmbeddingSelection(windows, seed, caps, int(s"$q.selection.max-items", 1))

    val queue = EmbeddingQueueSettings(
      selection = selection,
      maxItemsPerRun = int(s"$q.max-items-per-run", 1),
      embedBatchSize = int(s"$q.embed-batch-size", 1),
      concurrency = int(s"$q.concurrency", 1),
      timeBudgetMillis = long(s"$q.time-budget-seconds", 1L) * 1000L,
      summaryMaxRecords = int(s"$q.summary-max-records", 0)
    )
    if (
      queue.maxItemsPerRun > 0 && queue.embedBatchSize > 0 && queue.maxItemsPerRun < queue.embedBatchSize
    )
      errors += s"${at(s"$q.max-items-per-run")}: ${queue.maxItemsPerRun} is below embed-batch-size ${queue.embedBatchSize}"
    if (caps.values.forall(_ == 0) && capKeys.nonEmpty)
      errors += s"${at(capsKey)}: every cap is 0, nothing would be selected"
    storageOpt.foreach { storage =>
      if (storage.s3vectors.maxTextBytes.toLong > storage.s3.maxObjectBytes)
        errors += s"${at("s3vectors.max-text-bytes")}: ${storage.s3vectors.maxTextBytes} is above s3.max-object-bytes ${storage.s3.maxObjectBytes}"
    }

    val b = "bedrock"
    val dims = Try(c.getIntList(at(s"$b.allowed-dimensions"))).toEither match {
      case Left(e) => errors += s"${at(s"$b.allowed-dimensions")}: ${e.getMessage}"; Set.empty[Int]
      case Right(list) =>
        val ds = Vector.from(list.toArray(new Array[Integer](0))).map(_.intValue)
        if (ds.isEmpty) errors += s"${at(s"$b.allowed-dimensions")}: empty"
        storageOpt.foreach { storage =>
          ds.filter(d => d < storage.s3vectors.minDimension || d > storage.s3vectors.maxDimension)
            .foreach(d =>
              errors += s"${at(s"$b.allowed-dimensions")}: $d is outside s3vectors [${storage.s3vectors.minDimension}, ${storage.s3vectors.maxDimension}]"
            )
        }
        ds.toSet
    }
    val retry = RetryPolicy.validated(
      int(s"$b.retry.max-attempts", 1),
      long(s"$b.retry.base-delay-ms", 0L),
      long(s"$b.retry.max-delay-ms", 0L)
    )
    retry.left.foreach(_.foreach(e => errors += s"${at(s"$b.retry")}: $e"))
    val callTimeout = long(s"$b.api-call-timeout-ms", 1L)
    val attemptTimeout = long(s"$b.api-call-attempt-timeout-ms", 1L)
    if (callTimeout > 0 && attemptTimeout > callTimeout)
      errors += s"${at(s"$b.api-call-attempt-timeout-ms")}: $attemptTimeout exceeds api-call-timeout-ms $callTimeout"
    val maxInputChars = int(s"$b.max-input-chars", 1)

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      retry.map(r =>
        EmbeddingIngestionSettings(
          queue,
          BedrockLimits(maxInputChars, dims, callTimeout, attemptTimeout, r)
        )
      )
  }
}
