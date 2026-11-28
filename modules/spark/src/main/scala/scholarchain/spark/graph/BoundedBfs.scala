package scholarchain.spark.graph

import scala.collection.mutable.ArrayBuffer

import org.apache.spark.sql.{functions => F, DataFrame}
import org.apache.spark.storage.StorageLevel
import scholarchain.spark.FreshJoins._

/**
 * Depth-bounded breadth-first search on DataFrames, every window an independent undirected graph.
 * Many searches run in one loop (one per query or per sampled source); the loop never collects the
 * graph or any frontier. Only row counts reach the driver (a few per pass).
 *
 * Input edges: `window`, `src`, `dst` (string IDs; self loops and duplicate pairs are removed, both
 * directions are added).
 *
 * Shuffles per pass: one join of the frontier to the directed edges on (window, vertex), one left
 * anti join against the visited set on (window, search, vertex), and one aggregation (or distinct)
 * by (window, search, vertex).
 *
 * Checkpointing: each pass's new state (frontier, visited set, hits) refers to the previous state
 * more than once, so without a lineage cut the query plan would grow exponentially with the pass
 * count (persisting does not cut a plan). Every pass therefore cuts it: every `checkpointInterval`
 * passes with a reliable checkpoint (files under the checkpoint directory, needs
 * `SparkContext.setCheckpointDir`), on the other passes with an eager local checkpoint (executor
 * blocks, memory and disk). Each state is materialized before the next pass reads it. Superseded
 * states are not released by hand: Spark's ContextCleaner frees their blocks (and, with
 * `spark.cleaner.referenceTracking.cleanCheckpoints`, their checkpoint files) once nothing refers
 * to them, so a stage that adaptive execution abandoned can never read a released block. A local
 * checkpoint cannot be recomputed if an executor is lost, so on a cluster with executor churn set
 * `checkpoint-interval = 1` (reliable checkpoint every pass).
 */
object BoundedBfs {

  val MethodVersion = "spark-bounded-bfs-lexmin-v1"

  /**
   * Shortest-path counts are summed exactly in decimal and saturate at this value
   * (`pathCountSaturated` is then true). A numeric safety bound, not a tuning threshold.
   */
  val PathCountSaturation: Long = 1L << 50

  private val W = "window"

  final case class PathOutcome(found: DataFrame, activeAtStop: DataFrame, passes: Int)

  final case class HistogramOutcome(histogram: DataFrame, truncated: DataFrame, passes: Int)

  private def directed(edges: DataFrame): DataFrame = {
    val d = edges
      .select(F.col(W), F.col("src").as("vertex"), F.col("dst").as("next"))
      .union(edges.select(F.col(W), F.col("dst").as("vertex"), F.col("src").as("next")))
      .where(F.col("vertex") =!= F.col("next"))
      .distinct()
      .persist(StorageLevel.MEMORY_AND_DISK)
    d.count()
    d
  }

  /** Materializes `df` and cuts its plan: reliable checkpoint every `checkpointInterval` passes. */
  private def keep(df: DataFrame, pass: Int, checkpointInterval: Int): DataFrame =
    if (pass % checkpointInterval == 0) df.checkpoint(eager = true)
    else df.localCheckpoint(eager = true)

  /** Materializes `df` and cuts its plan (eager local checkpoint). */
  private def cut(df: DataFrame): DataFrame = df.localCheckpoint(eager = true)

  /** A small input read on every pass (no plan growth): persisted and materialized. */
  private def materialize(df: DataFrame): DataFrame = {
    val p = df.persist(StorageLevel.MEMORY_AND_DISK)
    p.count()
    p
  }

  /**
   * Shortest paths for point-to-point queries (`window`, `queryId`, `source`, `target`; source and
   * target differ), up to `maxDepth` hops.
   *
   * Tie-breaking: of all shortest paths from source to target, the result is the lexicographically
   * smallest sequence of vertex IDs (plain string order, element by element). Every vertex at
   * distance d keeps the smallest of its candidate paths; every candidate has the same length d +
   * 1, so the smallest full path to the target extends the smallest path to one of its
   * predecessors, and the rule is exact. `pathCount` is the number of distinct shortest paths
   * (summed over predecessors in decimal, saturating at [[PathCountSaturation]]).
   *
   * A query stops expanding in the pass that reaches its target. Output `found`: `window`,
   * `queryId`, `distance`, `path` (vertex IDs, source first), `pathCount`, `pathCountSaturated`.
   * `activeAtStop`: (`window`, `queryId`) of unfinished queries whose frontier was still non-empty
   * when the depth bound stopped the loop (the target may lie beyond the bound).
   */
  def shortestPaths(
      edges: DataFrame,
      queries: DataFrame,
      maxDepth: Int,
      checkpointInterval: Int
  ): PathOutcome = {
    require(maxDepth >= 1, "maxDepth must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val adj = directed(edges)
    val targets = materialize(
      queries.select(F.col(W), F.col("queryId"), F.col("target").as("vertex"))
    )
    var frontier: DataFrame = cut(
      queries.select(
        F.col(W),
        F.col("queryId"),
        F.col("source").as("vertex"),
        F.array(F.col("source")).as("path"),
        F.lit(1L).as("pathCount"),
        F.lit(false).as("pathCountSaturated")
      )
    )
    var visited: DataFrame = cut(frontier.select(W, "queryId", "vertex"))
    val hitParts = ArrayBuffer.empty[DataFrame]
    val saturation = F.lit(PathCountSaturation).cast("decimal(38,0)")
    var depth = 0
    var active = frontier.count()
    while (active > 0 && depth < maxDepth) {
      depth += 1
      val next = keep(
        frontier
          .joinFresh(adj, Seq(W, "vertex"))
          .select(
            F.col(W),
            F.col("queryId"),
            F.col("next").as("vertex"),
            F.concat(F.col("path"), F.array(F.col("next"))).as("path"),
            F.col("pathCount"),
            F.col("pathCountSaturated")
          )
          .joinFresh(visited, Seq(W, "queryId", "vertex"), "left_anti")
          .groupBy(W, "queryId", "vertex")
          .agg(
            F.min("path").as("path"),
            F.sum(F.col("pathCount").cast("decimal(38,0)")).as("total"),
            F.max("pathCountSaturated").as("anySaturated")
          )
          .select(
            F.col(W),
            F.col("queryId"),
            F.col("vertex"),
            F.col("path"),
            F.least(F.col("total"), saturation).cast("long").as("pathCount"),
            (F.col("anySaturated") || F.col("total") > saturation).as("pathCountSaturated")
          ),
        depth,
        checkpointInterval
      )
      val hits = cut(
        next
          .joinFresh(targets, Seq(W, "queryId", "vertex"))
          .select(
            F.col(W),
            F.col("queryId"),
            F.lit(depth).as("distance"),
            F.col("path"),
            F.col("pathCount"),
            F.col("pathCountSaturated")
          )
      )
      hitParts += hits
      val nextVisited =
        keep(visited.unionByName(next.select(W, "queryId", "vertex")), depth, checkpointInterval)
      val nextFrontier =
        cut(next.joinFresh(hits.select(W, "queryId"), Seq(W, "queryId"), "left_anti"))
      visited = nextVisited
      frontier = nextFrontier
      active = frontier.count()
    }
    val empty = targets
      .where(F.lit(false))
      .select(
        F.col(W),
        F.col("queryId"),
        F.lit(0).as("distance"),
        F.array(F.col("vertex")).as("path"),
        F.lit(1L).as("pathCount"),
        F.lit(false).as("pathCountSaturated")
      )
    val foundOut = hitParts.foldLeft(empty)(_ unionByName _).checkpoint(eager = true)
    val activeOut = frontier.select(W, "queryId").distinct().checkpoint(eager = true)
    targets.unpersist()
    adj.unpersist()
    PathOutcome(foundOut, activeOut, depth)
  }

  /**
   * Distance histogram of single-source searches (`window`, `source`), up to `maxDepth` hops.
   * Output `histogram`: `window`, `source`, `distance` (>= 1), `pairs` (vertices first reached at
   * that distance). `truncated`: (`window`, `source`) of searches that still had an unvisited
   * vertex beyond the depth bound (their histogram is incomplete).
   */
  def distanceHistogram(
      edges: DataFrame,
      sources: DataFrame,
      maxDepth: Int,
      checkpointInterval: Int
  ): HistogramOutcome = {
    require(maxDepth >= 1, "maxDepth must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val adj = directed(edges)
    def expand(f: DataFrame, v: DataFrame): DataFrame =
      f.joinFresh(adj, Seq(W, "vertex"))
        .select(F.col(W), F.col("source"), F.col("next").as("vertex"))
        .distinct()
        .joinFresh(v, Seq(W, "source", "vertex"), "left_anti")
    val start = sources.select(F.col(W), F.col("source"), F.col("source").as("vertex")).distinct()
    var frontier: DataFrame = cut(start)
    var visited: DataFrame = cut(start)
    val parts = ArrayBuffer.empty[DataFrame]
    var depth = 0
    var active = frontier.count()
    while (active > 0 && depth < maxDepth) {
      depth += 1
      val next = keep(expand(frontier, visited), depth, checkpointInterval)
      parts += cut(
        next
          .groupBy(W, "source")
          .agg(F.count(F.lit(1)).as("pairs"))
          .select(F.col(W), F.col("source"), F.lit(depth).as("distance"), F.col("pairs"))
      )
      val nextVisited = keep(visited.unionByName(next), depth, checkpointInterval)
      visited = nextVisited
      frontier = next
      active = frontier.count()
    }
    val empty = start
      .where(F.lit(false))
      .select(F.col(W), F.col("source"), F.lit(0).as("distance"), F.lit(0L).as("pairs"))
    val histogramOut = parts.foldLeft(empty)(_ unionByName _).checkpoint(eager = true)
    val truncated =
      expand(frontier, visited).select(W, "source").distinct().checkpoint(eager = true)
    adj.unpersist()
    HistogramOutcome(histogramOut, truncated, depth)
  }
}
