package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.Config
import scholarchain.core.RunId
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.ports.CollaborationReadLimits

/**
 * The configured (unprefixed) names of the five serving tables. The deployed name is core's
 * `storage.dynamodb-table-prefix` followed by the configured name ([[ServingTableNames.resolve]]).
 */
final case class ServingTableNames(
    researcherMetrics: String,
    collaborationGroups: String,
    metricRankings: String,
    coauthorEdgeSupport: String,
    servingCatalog: String
) {
  def all: Vector[String] =
    Vector(
      researcherMetrics,
      collaborationGroups,
      metricRankings,
      coauthorEdgeSupport,
      servingCatalog
    )
}

object ServingTableNames {
  def resolve(prefix: String, n: ServingTableNames): ServingTableNames =
    ServingTableNames(
      prefix + n.researcherMetrics,
      prefix + n.collaborationGroups,
      prefix + n.metricRankings,
      prefix + n.coauthorEdgeSupport,
      prefix + n.servingCatalog
    )
}

/**
 * Bounds of the serving-row loader.
 *
 * @param maxRowsPerWindow
 *   the most rows of one table partition held in memory while its items are written; a larger
 *   partition is refused (TOO_LARGE), not partially loaded
 */
final case class ServingLoadSettings(maxRowsPerWindow: Int)

/**
 * Bounds of the typed collaboration reads.
 *
 * @param runId
 *   the Spark run whose serving items the reads select (every serving key is run-scoped)
 * @param timeoutMillis
 *   the wall-time budget of one port operation (all its store calls and retries); also the SDK
 *   API-call timeout of the read clients
 * @param maxConcurrentReads
 *   the threads that run port operations under the timeout
 * @param maxQueuedReads
 *   the operations that may wait for a thread; more are refused as transient
 * @param maxResultLimit
 *   the largest `limit` a bounded read accepts (Neptune-backed reads also need it to be at most
 *   `neptune.max-result-limit`)
 * @param maxResearchersPerRead
 *   the most researcher IDs of one `researcherMetrics` call
 * @param maxNeighborScanEdges
 *   the most cross-community edges `neighboringCommunities` reads for one community
 * @param maxNeighborEdgeIds
 *   the most edge IDs listed per neighboring community
 * @param maxCatalogWindows
 *   the most loaded windows listed in a `WindowNotLoaded` error
 * @param maxLabelBytes
 *   the longest community or component ID (UTF-8 bytes) a read accepts
 */
final case class ServingReadSettings(
    runId: String,
    timeoutMillis: Long,
    maxConcurrentReads: Int,
    maxQueuedReads: Int,
    maxResultLimit: Int,
    maxResearchersPerRead: Int,
    maxNeighborScanEdges: Int,
    maxNeighborEdgeIds: Int,
    maxCatalogWindows: Int,
    maxLabelBytes: Int
) {

  /** The port bounds, with the graph's configured path depth. */
  def limits(maxPathDepth: Int): CollaborationReadLimits =
    CollaborationReadLimits(
      maxResultLimit,
      maxResearchersPerRead,
      maxPathDepth,
      maxNeighborScanEdges,
      maxNeighborEdgeIds,
      maxLabelBytes
    )
}

/**
 * Loads `scholarchain.storage-loader.serving`. The section is separate from
 * [[StorageLoaderSettings]] (like the `jsonl` and `item-key-scan` sections) so deployments that
 * neither load nor read serving tables need none of it; each part is loaded explicitly and fails
 * closed: every key is required, `__UNSET__` is refused, and there is no default in code.
 *
 * {{{
 * scholarchain.storage-loader.serving {
 *   tables {
 *     researcher-metrics, collaboration-groups, metric-rankings, coauthor-edge-support,
 *     serving-catalog
 *   }
 *   load { max-rows-per-window }
 *   read {
 *     run-id, timeout-ms, max-concurrent-reads, max-queued-reads, max-result-limit,
 *     max-researchers-per-read, max-neighbor-scan-edges, max-neighbor-edge-ids,
 *     max-catalog-windows, max-label-bytes
 *   }
 * }
 * }}}
 */
object ServingSettings {
  val Root: String = s"${StorageLoaderSettings.Root}.serving"
  private val SafeTableName = "[A-Za-z0-9_.-]+".r

  private type Errors = scala.collection.mutable.Builder[String, Vector[String]]

  def tables(c: Config): Either[Vector[String], ServingTableNames] = {
    val errors = Vector.newBuilder[String]
    def name(k: String): String = {
      val v = text(c, s"$Root.tables.$k", errors)
      if (v.nonEmpty && !SafeTableName.matches(v))
        errors += s"$Root.tables.$k: must match [A-Za-z0-9_.-]+: '$v'"
      v
    }
    val n = ServingTableNames(
      name("researcher-metrics"),
      name("collaboration-groups"),
      name("metric-rankings"),
      name("coauthor-edge-support"),
      name("serving-catalog")
    )
    if (n.all.forall(_.nonEmpty) && n.all.distinct.size != n.all.size)
      errors += s"$Root.tables: table names must be distinct"
    done(errors, n)
  }

  def load(c: Config): Either[Vector[String], ServingLoadSettings] = {
    val errors = Vector.newBuilder[String]
    val rows = positive(c, s"$Root.load.max-rows-per-window", errors)
    done(errors, ServingLoadSettings(rows.toInt))
  }

  def read(c: Config): Either[Vector[String], ServingReadSettings] = {
    val errors = Vector.newBuilder[String]
    def p(k: String): Int = {
      val n = positive(c, s"$Root.read.$k", errors)
      if (n > Int.MaxValue) { errors += s"$Root.read.$k: must be <= ${Int.MaxValue}"; 0 }
      else n.toInt
    }
    val run = text(c, s"$Root.read.run-id", errors)
    if (run.nonEmpty && !RunId.isWellFormed(run))
      errors += s"$Root.read.run-id: not a core run ID: '$run'"
    val s = ServingReadSettings(
      runId = run,
      timeoutMillis = positive(c, s"$Root.read.timeout-ms", errors),
      maxConcurrentReads = p("max-concurrent-reads"),
      maxQueuedReads = p("max-queued-reads"),
      maxResultLimit = p("max-result-limit"),
      maxResearchersPerRead = p("max-researchers-per-read"),
      maxNeighborScanEdges = p("max-neighbor-scan-edges"),
      maxNeighborEdgeIds = p("max-neighbor-edge-ids"),
      maxCatalogWindows = p("max-catalog-windows"),
      maxLabelBytes = p("max-label-bytes")
    )
    done(errors, s)
  }

  private def done[A](errors: Errors, a: A): Either[Vector[String], A] = {
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(a)
  }

  private def text(c: Config, key: String, errors: Errors): String =
    Try(c.getString(key).trim).toEither match {
      case Left(e) => errors += s"$key: ${e.getMessage}"; ""
      case Right(v) if v == ConfigLoader.Placeholder =>
        errors += s"$key: still ${ConfigLoader.Placeholder}"; ""
      case Right(v) if v.isEmpty => errors += s"$key: empty"; ""
      case Right(v)              => v
    }

  private def positive(c: Config, key: String, errors: Errors): Long = {
    val v = text(c, key, errors)
    if (v.isEmpty) 0L
    else
      v.toLongOption match {
        case None             => errors += s"$key: not an integer: '$v'"; 0L
        case Some(n) if n < 1 => errors += s"$key: must be >= 1, got $n"; 0L
        case Some(n)          => n
      }
  }
}
