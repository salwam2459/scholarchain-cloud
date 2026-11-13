package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.Config
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.ports.GraphExplorationLimits

/**
 * Bounds of the graph exploration reads (`GraphExplorationPort`). The reads run on their own
 * bounded pool, so a large neighborhood expansion never holds the threads of the other serving
 * reads.
 *
 * @param limits
 *   the port bounds (depth, page size, fanout, expanded nodes, cursor bytes, deadline)
 * @param maxConcurrentReads
 *   the threads that run exploration calls under their deadline
 * @param maxQueuedReads
 *   the calls that may wait for a thread; more are refused as transient
 */
final case class GraphExplorationSettings(
    limits: GraphExplorationLimits,
    maxConcurrentReads: Int,
    maxQueuedReads: Int
)

/**
 * Bounds of the evidence-by-ID read (`EvidenceLookupPort`), on its own bounded pool (the fast path:
 * an evidence lookup never waits behind a graph expansion).
 *
 * @param maxCitations
 *   the most citing bundles listed for one evidence ID
 * @param timeoutMillis
 *   the wall-time budget of one lookup (its store calls and retries)
 * @param maxConcurrentReads
 *   the threads that run lookups under the deadline
 * @param maxQueuedReads
 *   the lookups that may wait for a thread; more are refused as transient
 */
final case class EvidenceLookupSettings(
    maxCitations: Int,
    timeoutMillis: Long,
    maxConcurrentReads: Int,
    maxQueuedReads: Int
)

/**
 * Loads `scholarchain.storage-loader.graph-exploration` and
 * `scholarchain.storage-loader.evidence-lookup`. Like `serving` and `query-audit`, each section is
 * separate from [[StorageLoaderSettings]], so deployments that do not serve these reads need none
 * of it. Each fails closed: every key is required, `__UNSET__` and empty values are refused, every
 * value is an integer >= 1, and there is no default in code.
 *
 * {{{
 * scholarchain.storage-loader.graph-exploration {
 *   max-depth, max-result-limit, max-fanout, max-expanded-nodes, max-cursor-bytes, timeout-ms,
 *   max-concurrent-reads, max-queued-reads
 * }
 * scholarchain.storage-loader.evidence-lookup {
 *   max-citations, timeout-ms, max-concurrent-reads, max-queued-reads
 * }
 * }}}
 *
 * Cross-checks against `neptune.max-result-limit` (page size and fanout) are made when the Neptune
 * adapter is built, where both sections are known.
 */
object ExplorationSettings {
  val GraphRoot: String = s"${StorageLoaderSettings.Root}.graph-exploration"
  val EvidenceRoot: String = s"${StorageLoaderSettings.Root}.evidence-lookup"

  private type Errors = scala.collection.mutable.Builder[String, Vector[String]]

  def graph(c: Config): Either[Vector[String], GraphExplorationSettings] = {
    val errors = Vector.newBuilder[String]
    def p(k: String): Int = int(c, s"$GraphRoot.$k", errors)
    val s = GraphExplorationSettings(
      GraphExplorationLimits(
        maxDepth = p("max-depth"),
        maxResultLimit = p("max-result-limit"),
        maxFanout = p("max-fanout"),
        maxExpandedNodes = p("max-expanded-nodes"),
        maxCursorBytes = p("max-cursor-bytes"),
        timeoutMillis = positive(c, s"$GraphRoot.timeout-ms", errors)
      ),
      maxConcurrentReads = p("max-concurrent-reads"),
      maxQueuedReads = p("max-queued-reads")
    )
    done(errors, s)
  }

  def evidence(c: Config): Either[Vector[String], EvidenceLookupSettings] = {
    val errors = Vector.newBuilder[String]
    def p(k: String): Int = int(c, s"$EvidenceRoot.$k", errors)
    val s = EvidenceLookupSettings(
      maxCitations = p("max-citations"),
      timeoutMillis = positive(c, s"$EvidenceRoot.timeout-ms", errors),
      maxConcurrentReads = p("max-concurrent-reads"),
      maxQueuedReads = p("max-queued-reads")
    )
    done(errors, s)
  }

  private def done[A](errors: Errors, a: A): Either[Vector[String], A] = {
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(a)
  }

  private def int(c: Config, key: String, errors: Errors): Int = {
    val n = positive(c, key, errors)
    if (n > Int.MaxValue) { errors += s"$key: must be <= ${Int.MaxValue}"; 0 }
    else n.toInt
  }

  private def positive(c: Config, key: String, errors: Errors): Long =
    Try(c.getString(key).trim).toEither match {
      case Left(e) => errors += s"$key: ${e.getMessage}"; 0L
      case Right(v) if v == ConfigLoader.Placeholder =>
        errors += s"$key: still ${ConfigLoader.Placeholder}"; 0L
      case Right(v) if v.isEmpty => errors += s"$key: empty"; 0L
      case Right(v) =>
        v.toLongOption match {
          case None             => errors += s"$key: not an integer: '$v'"; 0L
          case Some(n) if n < 1 => errors += s"$key: must be >= 1, got $n"; 0L
          case Some(n)          => n
        }
    }
}
