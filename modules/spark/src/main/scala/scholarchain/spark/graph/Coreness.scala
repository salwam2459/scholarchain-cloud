package scholarchain.spark.graph

import org.apache.spark.sql.{functions => F, DataFrame}
import org.apache.spark.storage.StorageLevel
import scholarchain.spark.FreshJoins._

/**
 * Coreness (k-core index) of every vertex of an undirected simple graph, every window an
 * independent graph, by the h-index iteration (Lü, Zhou, Zhang, Stanley 2016; the distributed form
 * of Montresor, De Pellegrini, Miorandi 2013).
 *
 * Coreness of v: the largest k such that v belongs to a subgraph in which every vertex has degree
 * at least k (the k-core). Edge weights are ignored; an isolated vertex has coreness 0.
 *
 * Algorithm: every vertex with at least one edge starts with its degree. In each pass, every vertex
 * takes min(its value, H(neighbour values)), where H of a list is its h-index (the largest h such
 * that at least h entries are >= h). The values never increase and reach the coreness exactly; the
 * loop stops at the first pass in which no value of any window changes. The bound `maxIterations`
 * comes from configuration; not converging within it is an error, never a partial result.
 * Iterations per window are counted as in [[ConnectedLabels]] (up to and including the first pass
 * without change).
 *
 * Input: `edges` (`window`, `src`, `dst`; self loops and duplicate pairs are removed). Output:
 * `window`, `vertex`, `degree`, `coreness` for every vertex with at least one edge (callers add
 * isolated vertices with degree and coreness 0).
 *
 * Shuffles per pass: one join of directed edges to the values on (window, neighbour) and one
 * aggregation by (window, vertex) that collects the neighbour values (the list of one vertex is
 * bounded by its degree). The state is persisted, checkpointed every `checkpointInterval` passes;
 * the per-window count of changed values is the only data sent to the driver.
 */
object Coreness {

  val MethodVersion = "spark-kcore-hindex-v1"

  final case class Outcome(values: DataFrame, iterationsByWindow: Map[String, Int], passes: Int)

  private val W = "window"

  /** h-index of a list of non-negative integers, as a Spark expression (sorted descending). */
  def hIndex(values: org.apache.spark.sql.Column): org.apache.spark.sql.Column =
    F.aggregate(
      F.sort_array(values, asc = false),
      F.lit(0),
      (acc, x) => F.when(x > acc, acc + 1).otherwise(acc)
    )

  def compute(edges: DataFrame, maxIterations: Int, checkpointInterval: Int): Outcome = {
    require(maxIterations >= 1, "maxIterations must be >= 1")
    require(checkpointInterval >= 1, "checkpointInterval must be >= 1")
    val directed = edges
      .select(F.col(W), F.col("src").as("a"), F.col("dst").as("b"))
      .union(edges.select(F.col(W), F.col("dst").as("a"), F.col("src").as("b")))
      .where(F.col("a") =!= F.col("b"))
      .distinct()
      .persist(StorageLevel.MEMORY_AND_DISK)
    val degrees = directed
      .groupBy(F.col(W), F.col("a").as("vertex"))
      .agg(F.count(F.lit(1)).cast("int").as("degree"))
      .checkpoint(eager = true)
    val windows = IterationCounts.windows(degrees)
    var values: DataFrame = degrees.select(F.col(W), F.col("vertex"), F.col("degree").as("core"))
    var state: DataFrame = null
    var pass = 0
    val lastChange = scala.collection.mutable.Map.empty[String, Int]
    var changed: Map[String, Long] = Map("" -> 1L)
    while (changed.nonEmpty) {
      if (pass >= maxIterations) {
        if (state != null) state.unpersist()
        directed.unpersist()
        throw new IllegalStateException(
          s"coreness did not converge within $maxIterations iterations " +
            s"(${changed.values.sum} values still changing)"
        )
      }
      pass += 1
      val neighbour = directed
        .joinFresh(
          values.select(F.col(W), F.col("vertex").as("b"), F.col("core").as("v")),
          Seq(W, "b")
        )
        .select(F.col(W), F.col("a").as("vertex"), F.col("v"), F.lit(false).as("self"))
      val self =
        values.select(F.col(W), F.col("vertex"), F.col("core").as("v"), F.lit(true).as("self"))
      val next0 = self
        .unionByName(neighbour)
        .groupBy(W, "vertex")
        .agg(
          F.max(F.when(F.col("self"), F.col("v"))).as("previous"),
          F.collect_list(F.when(!F.col("self"), F.col("v"))).as("neighbourValues")
        )
        .select(
          F.col(W),
          F.col("vertex"),
          F.col("previous"),
          F.least(F.col("previous"), hIndex(F.col("neighbourValues"))).as("core")
        )
      val next =
        if (pass % checkpointInterval == 0) next0.checkpoint(eager = true)
        else next0.persist(StorageLevel.MEMORY_AND_DISK)
      changed = IterationCounts.byWindow(next.where(F.col("core") =!= F.col("previous")))
      changed.keys.foreach(w => lastChange(w) = pass)
      if (state != null) state.unpersist()
      state = next
      values = state.select(F.col(W), F.col("vertex"), F.col("core"))
    }
    val out = degrees
      .joinFresh(values, Seq(W, "vertex"))
      .select(F.col(W), F.col("vertex"), F.col("degree"), F.col("core").as("coreness"))
      .checkpoint(eager = true)
    state.unpersist()
    directed.unpersist()
    Outcome(out, windows.map(w => w -> (lastChange.getOrElse(w, 0) + 1)).toMap, pass)
  }
}
