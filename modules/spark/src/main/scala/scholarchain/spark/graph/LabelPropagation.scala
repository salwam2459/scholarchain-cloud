package scholarchain.spark.graph

import org.apache.spark.sql.{functions => F, DataFrame}
import org.apache.spark.storage.StorageLevel
import scholarchain.spark.FreshJoins._

/**
 * Weighted label propagation (Raghavan, Albert, Kumara 2007) on DataFrames, every window an
 * independent graph, with a seeded random partial update that makes the result deterministic and
 * prevents the two-cycle oscillation of fully synchronous label propagation.
 *
 * Input: `vertices` (`window`, `vertex`) and `edges` (`window`, `src`, `dst`, `weight` as long,
 * undirected; self loops are ignored and duplicate pairs have their weights summed). Output:
 * `window`, `vertex`, `label` for every input vertex, and the status of each window.
 *
 * Definition (method version [[LabelPropagation.MethodVersion]]):
 *
 *   - every vertex starts with its own ID as label;
 *   - in pass t, the score of label L at vertex v is the sum of `weight` over v's neighbours whose
 *     current label is L (v's own label scores 0 unless a neighbour also holds it);
 *   - v is stable when its current label has the maximum score (ties with the current label keep
 *     it; an isolated vertex is always stable);
 *   - an unstable vertex is selected for update in pass t when `pmod(xxhash64(seed, t, window, v),
 *     10^6) < updateProbability * 10^6`; a selected unstable vertex takes the maximum-score label,
 *     ties broken by the smallest `xxhash64(seed, window, v, L)` and then by the smallest L. Other
 *     vertices keep their label;
 *   - a window has converged at the first pass in which every vertex of it is stable (the Raghavan
 *     stopping rule). Its labels never change afterwards.
 *
 * Spark's `xxhash64` is a fixed function, so the same input, seed, and probability give the same
 * labels on every run and cluster size. `updateProbability = 1` is fully synchronous propagation
 * (which can oscillate on bipartite parts, for example a single edge).
 *
 * Bound: at most `maxIterations` passes. A window still unstable after them is reported as not
 * converged with the number of unstable vertices, and its labels are those that number describes
 * (every label assignment is a valid partition; the report states which windows did not converge).
 * This is never silent.
 *
 * Shuffles per pass: one join of directed edges to labels on (window, neighbour), one aggregation
 * by (window, vertex, label), and one aggregation by (window, vertex). The state of each pass is
 * persisted, and checkpointed every `checkpointInterval` passes; the per-window count of unstable
 * vertices is the only data sent to the driver.
 */
object LabelPropagation {

  val MethodVersion = "spark-weighted-lpa-v1"

  final case class Params(
      maxIterations: Int,
      checkpointInterval: Int,
      seed: Long,
      updateProbability: Double
  )

  /** `iterations`: passes until the window was observed stable (or the bound). */
  final case class WindowStatus(iterations: Int, converged: Boolean, unstableAtStop: Long)

  final case class Outcome(labels: DataFrame, status: Map[String, WindowStatus], passes: Int)

  private val W = "window"
  private val Resolution = 1000000L

  def compute(vertices: DataFrame, edges: DataFrame, p: Params): Outcome = {
    require(p.maxIterations >= 1, "maxIterations must be >= 1")
    require(p.checkpointInterval >= 1, "checkpointInterval must be >= 1")
    require(p.updateProbability > 0.0 && p.updateProbability <= 1.0, "updateProbability in (0, 1]")
    val threshold = math.round(p.updateProbability * Resolution)
    val directed = edges
      .select(F.col(W), F.col("src").as("a"), F.col("dst").as("b"), F.col("weight"))
      .union(edges.select(F.col(W), F.col("dst").as("a"), F.col("src").as("b"), F.col("weight")))
      .where(F.col("a") =!= F.col("b"))
      .groupBy(W, "a", "b")
      .agg(F.sum("weight").cast("long").as("weight"))
      .persist(StorageLevel.MEMORY_AND_DISK)
    val initial =
      vertices.select(F.col(W), F.col("vertex")).distinct().withColumn("label", F.col("vertex"))
    val windows = IterationCounts.windows(initial)

    var state: DataFrame = null
    var labels: DataFrame = initial
    var pass = 0
    var unstable: Map[String, Long] = Map("" -> 1L)
    val stableAt = scala.collection.mutable.Map.empty[String, Int]
    while (unstable.nonEmpty && pass < p.maxIterations) {
      pass += 1
      val proposals = directed
        .joinFresh(labels.select(F.col(W), F.col("vertex").as("b"), F.col("label")), Seq(W, "b"))
        .select(
          F.col(W),
          F.col("a").as("vertex"),
          F.col("label"),
          F.col("weight"),
          F.lit(0).as("own")
        )
      val own = labels.select(
        F.col(W),
        F.col("vertex"),
        F.col("label"),
        F.lit(0L).as("weight"),
        F.lit(1).as("own")
      )
      val scores = own
        .unionByName(proposals)
        .groupBy(W, "vertex", "label")
        .agg(F.sum("weight").as("score"), F.max("own").as("own"))
      val tie = F.xxhash64(F.lit(p.seed), F.col(W), F.col("vertex"), F.col("label"))
      val aggregated = scores
        .groupBy(W, "vertex")
        .agg(
          F.min(
            F.struct((-F.col("score")).as("negScore"), tie.as("tie"), F.col("label").as("label"))
          ).as("best"),
          F.max(F.when(F.col("own") === 1, F.col("label"))).as("current"),
          F.max(F.when(F.col("own") === 1, F.col("score"))).as("currentScore")
        )
        .select(
          F.col(W),
          F.col("vertex"),
          F.col("current"),
          (F.col("currentScore") === -F.col("best.negScore")).as("stable"),
          F.col("best.label").as("bestLabel")
        )
      val selected =
        F.pmod(
          F.xxhash64(F.lit(p.seed), F.lit(pass), F.col(W), F.col("vertex")),
          F.lit(Resolution)
        ) <
          F.lit(threshold)
      val withNext = aggregated.withColumn(
        "nextLabel",
        F.when(!F.col("stable") && selected, F.col("bestLabel")).otherwise(F.col("current"))
      )
      val next =
        if (pass % p.checkpointInterval == 0) withNext.checkpoint(eager = true)
        else withNext.persist(StorageLevel.MEMORY_AND_DISK)
      unstable = IterationCounts.byWindow(next.where(!F.col("stable")))
      windows
        .filterNot(w => unstable.contains(w) || stableAt.contains(w))
        .foreach(w => stableAt(w) = pass)
      if (state != null) state.unpersist()
      state = next
      labels = state.select(F.col(W), F.col("vertex"), F.col("nextLabel").as("label"))
    }
    val result =
      if (state == null) initial.checkpoint(eager = true)
      else
        state
          .select(F.col(W), F.col("vertex"), F.col("current").as("label"))
          .checkpoint(eager = true)
    if (state != null) state.unpersist()
    directed.unpersist()
    val status = windows.map { w =>
      w -> stableAt
        .get(w)
        .fold(WindowStatus(pass, converged = false, unstable.getOrElse(w, 0L)))(t =>
          WindowStatus(t, converged = true, 0L)
        )
    }.toMap
    Outcome(result, status, pass)
  }
}
