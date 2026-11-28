package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, DataFrame}
import scholarchain.spark.graph.{ConnectedLabels, LabelPropagation}
import scholarchain.spark.{Producers, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 6: collaboration communities per window.
 *
 * Method (version [[CommunitiesJob.MethodVersion]]), chosen because it runs on the Spark SQL stack
 * already in the build (no GraphX or GraphFrames dependency) and scales linearly per pass:
 *
 *   1. Weighted label propagation ([[LabelPropagation]]) on the window's coauthor graph, edge
 *      weight = `jointPublicationCount`, with the configured seed, update probability, and
 *      iteration bound.
 *   2. Connectivity refinement: label propagation can give one label to vertices that are not
 *      connected through that label. A community is therefore a connected component of the subgraph
 *      of edges whose two endpoints share a label ([[ConnectedLabels]], bounded by
 *      `components.max-iterations`). Every community is connected and lies inside one component.
 *   3. `communityId` is `community:<window>:<representativeResearcherId>`, the smallest member ID,
 *      so the ID depends only on the membership, never on which label won.
 *
 * Limits (also in the run summary): label propagation optimizes no global objective (no modularity
 * guarantee); results depend on the seed through tie-breaking and update order; it tends to merge
 * weakly separated groups and gives no hierarchy; researchers without edges are singleton
 * communities; a window that did not converge within the bound is reported with its unstable count.
 *
 * Outputs: `researcher-communities` (window, researcher, community, size, the propagation label for
 * audit, and the component), `communities` (one row per community: size, component, internal and
 * cross-community edge counts), and `cross-community-edges` (every coauthor edge whose endpoints
 * are in different communities, with both community IDs and the edge weight and years).
 *
 * Integrity (job `j6-communities`): a community whose members are in more than one component
 * (`COMMUNITY_SPANS_COMPONENTS`); must be empty by construction.
 *
 * Shuffles: the propagation passes, the two label joins of the same-label edge filter, the
 * refinement loop, the membership joins by (window, researcherId), the size aggregation by (window,
 * communityId), and the endpoint joins of the cross-community edges. The membership and the
 * cross-community edges are checkpointed.
 */
object CommunitiesJob {

  val MethodVersion: String = LabelPropagation.MethodVersion + "+connected-refinement-v1"

  final case class Output(
      membership: DataFrame,
      communities: DataFrame,
      crossEdges: DataFrame,
      violations: DataFrame,
      propagation: Map[String, LabelPropagation.WindowStatus],
      refinementIterationsByWindow: Map[String, Int]
  )

  def run(
      researchers: DataFrame,
      edges: DataFrame,
      componentMembership: DataFrame,
      params: LabelPropagation.Params,
      refinementMaxIterations: Int,
      ctx: RunContext
  ): Output = {
    val spark = researchers.sparkSession
    import spark.implicits._
    val v = GraphTables.vertices(researchers)
    val lpa = LabelPropagation.compute(
      v.select(F.col(Windows.Label), $"researcherId".as("vertex")),
      edges.select(
        F.col(Windows.Label),
        $"researcherA".as("src"),
        $"researcherB".as("dst"),
        $"jointPublicationCount".as("weight")
      ),
      params
    )
    val labels = lpa.labels.select(F.col(Windows.Label), $"vertex".as("researcherId"), $"label")
    val sameLabel = edges
      .select(F.col(Windows.Label), $"researcherA", $"researcherB")
      .joinFresh(
        labels.toDF(Windows.Label, "researcherA", "labelA"),
        Seq(Windows.Label, "researcherA")
      )
      .joinFresh(
        labels.toDF(Windows.Label, "researcherB", "labelB"),
        Seq(Windows.Label, "researcherB")
      )
      .where($"labelA" === $"labelB")
    val refined = ConnectedLabels.computeByWindow(
      sameLabel.select(F.col(Windows.Label), $"researcherA".as("src"), $"researcherB".as("dst")),
      refinementMaxIterations,
      params.checkpointInterval
    )
    val withId = v
      .joinFresh(
        labels.withColumnRenamed("label", "propagationLabel"),
        Seq(Windows.Label, "researcherId")
      )
      .joinFresh(
        refined.labels.select(F.col(Windows.Label), $"vertex".as("researcherId"), $"label"),
        Seq(Windows.Label, "researcherId"),
        "left"
      )
      .withColumn("representativeResearcherId", F.coalesce($"label", $"researcherId"))
      .withColumn("communityId", GraphTables.groupId("community", $"representativeResearcherId"))
      .joinFresh(
        componentMembership.select(Windows.Label, "researcherId", "componentId"),
        Seq(Windows.Label, "researcherId")
      )
    val sizes =
      withId.groupBy(Windows.Label, "communityId").agg(F.count(F.lit(1)).as("communitySize"))
    val membership = withId
      .joinFresh(sizes, Seq(Windows.Label, "communityId"))
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          $"communityId",
          $"communitySize",
          $"representativeResearcherId",
          $"propagationLabel",
          $"componentId",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"researcherId", Producers.Communities, MethodVersion, ctx)
        )): _*
      )
      .checkpoint()

    val m = membership.select(Windows.Label, "researcherId", "communityId")
    val labelled = edges
      .joinFresh(
        m.toDF(Windows.Label, "researcherA", "communityA"),
        Seq(Windows.Label, "researcherA")
      )
      .joinFresh(
        m.toDF(Windows.Label, "researcherB", "communityB"),
        Seq(Windows.Label, "researcherB")
      )
    val crossEdges = labelled
      .where($"communityA" =!= $"communityB")
      .select(
        (Windows.columns ++ Seq(
          $"edgeId",
          $"researcherA",
          $"communityA",
          $"researcherB",
          $"communityB",
          $"jointPublicationCount",
          $"firstCollaborationYear",
          $"lastCollaborationYear",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"edgeId", Producers.Communities, MethodVersion, ctx)
        )): _*
      )
      .checkpoint()
    val internal = labelled
      .where($"communityA" === $"communityB")
      .groupBy(F.col(Windows.Label), $"communityA".as("communityId"))
      .agg(F.count(F.lit(1)).as("internalEdgeCount"))
    val crossIncidence = crossEdges
      .select(F.col(Windows.Label), $"communityA".as("communityId"))
      .union(crossEdges.select(F.col(Windows.Label), $"communityB".as("communityId")))
      .groupBy(Windows.Label, "communityId")
      .agg(F.count(F.lit(1)).as("crossCommunityEdgeCount"))
    val grouped = membership
      .groupBy(
        F.col(Windows.Label),
        F.col(Windows.Start),
        F.col(Windows.End),
        $"communityId",
        $"representativeResearcherId"
      )
      .agg(
        F.count(F.lit(1)).as("communitySize"),
        F.countDistinct($"componentId").as("componentCount"),
        F.min($"componentId").as("componentId")
      )
    val communities = grouped
      .joinFresh(internal, Seq(Windows.Label, "communityId"), "left")
      .joinFresh(crossIncidence, Seq(Windows.Label, "communityId"), "left")
      .na
      .fill(0L, Seq("internalEdgeCount", "crossCommunityEdgeCount"))
      .select(
        (Windows.columns ++ Seq(
          $"communityId",
          $"communitySize",
          $"representativeResearcherId",
          $"componentId",
          $"internalEdgeCount",
          $"crossCommunityEdgeCount",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"communityId", Producers.Communities, MethodVersion, ctx)
        )): _*
      )
    val violations = Integrity.rows(
      grouped.where($"componentCount" > 1),
      "j6-communities",
      F.lit("COMMUNITY_SPANS_COMPONENTS"),
      $"communityId",
      F.lit(null),
      F.lit(null),
      F.lit(null)
    )
    Output(membership, communities, crossEdges, violations, lpa.status, refined.iterationsByWindow)
  }
}
