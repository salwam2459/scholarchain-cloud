package scholarchain.spark.graph

import org.apache.spark.sql.{functions => F, DataFrame}
import org.apache.spark.storage.StorageLevel
import scholarchain.spark.FreshJoins._

/**
 * Connected components of an undirected graph by minimum-label propagation, on DataFrames.
 *
 * Two entry points:
 *
 *   - [[compute]]: input edges with string columns `src` and `dst` (one graph). Output `vertex`,
 *     `label`.
 *   - [[computeByWindow]]: input edges with string columns `window`, `src`, `dst`. Every window is
 *     an independent graph (a vertex ID in two windows is two vertices); all windows run in one
 *     loop. Output `window`, `vertex`, `label`, plus the iterations each window needed.
 *
 * In both, `label` is the smallest vertex ID (plain string order) in the vertex's component, for
 * every vertex that has at least one edge. Isolated vertices are not in the output; callers add
 * them with their own ID as label.
 *
 * Algorithm: every vertex starts with its own ID. Each iteration, every vertex takes the minimum of
 * its label and its neighbours' labels. The labels stop changing after at most (component diameter
 * + 1) iterations. The loop is bounded by `maxIterations` (configuration); not converging within it
 * is an error, never a partial result.
 *
 * Iterations per window: the number of iterations up to and including the first one in which no
 * label of that window changed. Once a window has an iteration without change, its labels never
 * change again (the update is a deterministic function of the window's own labels), so the count is
 * exact even though all windows share one loop. The total is the loop length (the maximum).
 *
 * Shuffles per iteration: one join (edges to labels on window and neighbour ID), one aggregation
 * (min per window and vertex), and one join to count changed labels per window (the only action; at
 * most one row per window reaches the driver). The edge set is persisted for the whole loop. Every
 * `checkpointInterval` iterations the labels are checkpointed (reliable checkpoint, which needs
 * `SparkContext.setCheckpointDir`) so the lineage and the query plan stay bounded; other iterations
 * persist the labels.
 */
object ConnectedLabels {

  final case class Outcome(labels: DataFrame, iterations: Int)

  final case class WindowedOutcome(
      labels: DataFrame,
      iterationsByWindow: Map[String, Int],
      iterations: Int
  )

  private val W = "window"

  def compute(edges: DataFrame, maxIterations: Int, checkpointInterval: Int): Outcome = {
    val out = computeByWindow(
      edges.select(F.lit("").as(W), F.col("src"), F.col("dst")),
      maxIterations,
      checkpointInterval
    )
    Outcome(out.labels.drop(W), out.iterations)
  }

  def computeByWindow(
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int
  ): WindowedOutcome = {
    require(maxIterations >= 1, "maxIterations must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val undirected = edges
      .select(F.col(W), F.col("src").as("a"), F.col("dst").as("b"))
      .union(edges.select(F.col(W), F.col("dst").as("a"), F.col("src").as("b")))
      .where(F.col("a") =!= F.col("b"))
      .distinct()
      .persist(StorageLevel.MEMORY_AND_DISK)
    var labels: DataFrame = undirected
      .select(F.col(W), F.col("a").as("vertex"))
      .distinct()
      .withColumn("label", F.col("vertex"))
      .persist(StorageLevel.MEMORY_AND_DISK)
    val lastChange = scala.collection.mutable.Map.empty[String, Int]
    var iterations = 0
    var changed: Map[String, Long] = Map("" -> 1L)
    while (changed.nonEmpty) {
      if (iterations >= maxIterations) {
        undirected.unpersist()
        throw new IllegalStateException(
          s"connected labels did not converge within $maxIterations iterations " +
            s"(${changed.values.sum} labels still changing)"
        )
      }
      iterations += 1
      val proposals = undirected
        .joinFresh(labels.select(F.col(W), F.col("vertex").as("b"), F.col("label")), Seq(W, "b"))
        .select(F.col(W), F.col("a").as("vertex"), F.col("label"))
      val aggregated = labels
        .union(proposals)
        .groupBy(W, "vertex")
        .agg(F.min("label").as("label"))
      val next =
        if (iterations % checkpointInterval == 0) aggregated.checkpoint(eager = true)
        else aggregated.persist(StorageLevel.MEMORY_AND_DISK)
      changed = IterationCounts.byWindow(
        next
          .withColumnRenamed("label", "nextLabel")
          .joinFresh(labels, Seq(W, "vertex"))
          .where(F.col("nextLabel") =!= F.col("label"))
      )
      changed.keys.foreach(w => lastChange(w) = iterations)
      labels.unpersist()
      labels = next
    }
    undirected.unpersist()
    val windows = IterationCounts.windows(labels)
    WindowedOutcome(
      labels,
      windows.map(w => w -> (lastChange.getOrElse(w, 0) + 1)).toMap,
      iterations
    )
  }
}

/** Small per-window counts used by the iterative algorithms (at most one row per window). */
private[spark] object IterationCounts {

  /** Row count per window of `df` (column `window`); windows with zero rows are absent. */
  def byWindow(df: DataFrame): Map[String, Long] =
    df.groupBy("window")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap

  /** Distinct windows present in `df`. */
  def windows(df: DataFrame): Vector[String] =
    df.select("window").distinct().collect().map(_.getString(0)).toVector.sorted
}
