package scholarchain.storage.vectors

import scala.collection.mutable

import scholarchain.storage.metrics.{LatencyStats, Ticker}
import scholarchain.storage.ports._

/**
 * One measured vector query: the logical index, topK, whether a filter was applied, the number of
 * hits (or the error class), and the wall time of the whole bounded query in milliseconds.
 */
final case class QueryLatencySample(
    index: String,
    topK: Int,
    filtered: Boolean,
    hits: Int,
    outcome: String,
    millis: Double
)

object QueryLatencySample {
  implicit val rw: upickle.default.ReadWriter[QueryLatencySample] = upickle.default.macroRW
}

/**
 * A [[VectorQueryPort]] that measures every query of `underlying` (normally a
 * [[BoundedVectorQuery]]) and keeps the first `maxSamples` samples, for the live smoke report's
 * query latency. It adds no behavior: results and errors pass through unchanged.
 */
final class TimedVectorQuery(underlying: VectorQueryPort, ticker: Ticker, maxSamples: Int)
    extends VectorQueryPort {
  require(maxSamples >= 0, "maxSamples must be >= 0")
  private val kept = mutable.ArrayBuffer.empty[QueryLatencySample]
  private var total = 0L

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[MetadataCondition]
  ): Either[VectorQueryError, Vector[VectorHit]] = {
    val start = ticker.nanos()
    val r = underlying.query(index, vector, topK, filter)
    val millis = math.max(0L, ticker.nanos() - start).toDouble / 1e6
    synchronized {
      total += 1
      if (kept.size < maxSamples)
        kept += QueryLatencySample(
          index,
          topK,
          filter.isDefined,
          r.fold(_ => 0, _.size),
          r.fold(_.getClass.getSimpleName, _ => "OK"),
          millis
        )
    }
    r
  }

  def samples: Vector[QueryLatencySample] = synchronized(kept.toVector)
  def queries: Long = synchronized(total)

  /** Latency of the kept samples, overall and per logical index. */
  def latency: LatencyStats = LatencyStats.of(samples.map(_.millis))
  def latencyByIndex: Map[String, LatencyStats] =
    samples.groupBy(_.index).map { case (i, ss) => i -> LatencyStats.of(ss.map(_.millis)) }
}
