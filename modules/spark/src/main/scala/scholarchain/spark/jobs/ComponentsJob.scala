package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, Column, DataFrame}
import scholarchain.core.SourceType
import scholarchain.spark.graph.ConnectedLabels
import scholarchain.spark.{Producers, ProvenanceColumn, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/** Columns and helpers shared by the graph-analytics jobs (4, 6, 7, 8). */
private[jobs] object GraphTables {

  /** The vertex set of each window: every row of the window's `researchers` table. */
  def vertices(researchers: DataFrame): DataFrame =
    researchers.select(
      F.col(Windows.Label),
      F.col(Windows.Start),
      F.col(Windows.End),
      F.col("researcherId")
    )

  /** Undirected window edges as `window`, `src`, `dst` (researcher IDs). */
  def pairs(edges: DataFrame): DataFrame =
    edges.select(
      F.col(Windows.Label),
      F.col("researcherA").as("src"),
      F.col("researcherB").as("dst")
    )

  /** A row provenance for a derived graph record. */
  def provenance(recordId: Column, producer: String, method: String, ctx: RunContext): Column =
    ProvenanceColumn(
      F.lit(SourceType.ScholarChain.wire),
      recordId,
      F.lit(ctx.snapshot),
      ctx.runId,
      producer,
      F.lit(method),
      ctx.derivedFrom
    )

  /** `prefix:window:representative`, the readable ID of a component or community. */
  def groupId(prefix: String, representative: Column): Column =
    F.concat(F.lit(prefix + ":"), F.col(Windows.Label), F.lit(":"), representative)
}

/**
 * Job 4: connected components of the researcher coauthorship graph, per window.
 *
 * The graph of window W: vertices are the researchers of W (table `researchers`, which includes
 * researchers without any coauthor), edges are W's `coauthor-edges` (weights ignored). Components
 * come from [[ConnectedLabels.computeByWindow]] (minimum-label propagation, exact, bounded by
 * `components.max-iterations`, checkpointed every `checkpoint-interval` iterations).
 *
 * Outputs:
 *   - `researcher-components`: one row per (window, researcher): `componentId`, `componentSize`,
 *     and `representativeResearcherId` (the smallest researcher ID of the component). A researcher
 *     without edges is a singleton component of size 1.
 *   - `components`: one row per (window, component) with its size.
 *
 * `componentId` is `component:<window>:<representativeResearcherId>`: the same membership gives the
 * same ID on every run.
 *
 * Integrity (job `j4-components`): an edge whose endpoints got different components
 * (`COMPONENT_EDGE_SPLIT`) and a labelled vertex that is not a researcher of the window
 * (`COMPONENT_VERTEX_NOT_RESEARCHER`). Both must be empty.
 *
 * Shuffles: the label loop (see [[ConnectedLabels]]), the left join of researchers to labels by
 * (window, researcherId), the size aggregation by (window, componentId) and its join back, and the
 * two endpoint joins of the split check. The membership is checkpointed (read by jobs 6 and 7, the
 * writer, and the reports).
 */
object ComponentsJob {

  val MethodVersion = "spark-components-min-label-v1"

  final case class Output(
      membership: DataFrame,
      components: DataFrame,
      violations: DataFrame,
      iterationsByWindow: Map[String, Int]
  )

  def run(
      researchers: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int,
      ctx: RunContext
  ): Output = {
    val spark = researchers.sparkSession
    import spark.implicits._
    val v = GraphTables.vertices(researchers)
    val cc =
      ConnectedLabels.computeByWindow(GraphTables.pairs(edges), maxIterations, checkpointInterval)
    val labels = cc.labels.select(F.col(Windows.Label), $"vertex".as("researcherId"), $"label")
    val withId = v
      .joinFresh(labels, Seq(Windows.Label, "researcherId"), "left")
      .withColumn("representativeResearcherId", F.coalesce($"label", $"researcherId"))
      .withColumn("componentId", GraphTables.groupId("component", $"representativeResearcherId"))
    val sizes =
      withId.groupBy(Windows.Label, "componentId").agg(F.count(F.lit(1)).as("componentSize"))
    val membership = withId
      .joinFresh(sizes, Seq(Windows.Label, "componentId"))
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          $"componentId",
          $"componentSize",
          $"representativeResearcherId",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"researcherId", Producers.Components, MethodVersion, ctx)
        )): _*
      )
      .checkpoint()
    val components = membership
      .groupBy(
        F.col(Windows.Label),
        F.col(Windows.Start),
        F.col(Windows.End),
        $"componentId",
        $"representativeResearcherId"
      )
      .agg(F.count(F.lit(1)).as("componentSize"))
      .select(
        (Windows.columns ++ Seq(
          $"componentId",
          $"componentSize",
          $"representativeResearcherId",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"componentId", Producers.Components, MethodVersion, ctx)
        )): _*
      )

    val m = membership.select(Windows.Label, "researcherId", "componentId")
    val split = edges
      .joinFresh(
        m.toDF(Windows.Label, "researcherA", "componentA"),
        Seq(Windows.Label, "researcherA")
      )
      .joinFresh(
        m.toDF(Windows.Label, "researcherB", "componentB"),
        Seq(Windows.Label, "researcherB")
      )
      .where($"componentA" =!= $"componentB")
    val strays = labels
      .joinFresh(
        v.select(Windows.Label, "researcherId"),
        Seq(Windows.Label, "researcherId"),
        "left_anti"
      )
      .joinFreshBroadcast(
        edges.select(Windows.Label, Windows.Start, Windows.End).distinct(),
        Seq(Windows.Label)
      )
    val violations = Integrity
      .rows(
        split,
        "j4-components",
        F.lit("COMPONENT_EDGE_SPLIT"),
        $"researcherA",
        $"researcherB",
        F.lit(null),
        F.lit(null)
      )
      .unionByName(
        Integrity.rows(
          strays,
          "j4-components",
          F.lit("COMPONENT_VERTEX_NOT_RESEARCHER"),
          $"researcherId",
          F.lit(null),
          F.lit(null),
          F.lit(null)
        )
      )
    Output(membership, components, violations, cc.iterationsByWindow)
  }
}
