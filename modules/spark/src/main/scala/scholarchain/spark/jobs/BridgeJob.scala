package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, DataFrame}
import scholarchain.spark.{Producers, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 7: bridge measures per researcher and window, relative to the job 6 communities of the same
 * window (metric version [[BridgeJob.MetricVersion]]). Each measure is its own column; there is no
 * combined score. Both measures are exact (no sampling), so `graph.bridge.sample-size` and
 * `graph.bridge.seed` are not used.
 *
 * Definitions, for researcher i in window W, with N(i) its distinct coauthors in W, k_i = |N(i)|,
 * c(x) the community of x, and k_is = |{j in N(i) : c(j) = s}|:
 *
 *   - `degree` k_i (equals job 3 `distinctCoauthorCount`; checked).
 *   - `crossCommunityDegree` = |{j in N(i) : c(j) != c(i)}|, the number of coauthors outside i's
 *     own community.
 *   - `participationCoefficient` P_i = 1 - sum over communities s of (k_is / k_i)^2 (Guimerà and
 *     Amaral 2005), computed as (k_i^2 - sum k_is^2) / k_i^2. 0 when every coauthor is in one
 *     community, approaching 1 when coauthors spread evenly over many. Undefined (null) for k_i =
 *     0.
 *   - `distinctCommunitiesConnected` = |{c(i)} union {c(j) : j in N(i)}|, the number of distinct
 *     communities i directly connects (its own included): 1 for a researcher whose coauthors are
 *     all in its own community, or who has none.
 *
 * Limitations (also in the run summary): the measures are unweighted (a single joint paper counts
 * as much as many); they inherit every limit of the community method (a different seed or method
 * can move community borders and so these values); P_i depends on how many communities exist and is
 * high for low-degree researchers whose few coauthors happen to differ (for example P = 0.5 for k =
 * 2 split 1:1); these are local measures, not betweenness, so they do not measure the share of
 * shortest paths through i.
 *
 * Integrity (job `j7-bridges`): `BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS` when k_i differs from job 3
 * `distinctCoauthorCount`; must be empty.
 *
 * Shuffles: the two endpoint joins of the directed edges to the community membership by (window,
 * researcherId), the aggregation by (window, i, c(i), c(j)), the aggregation by (window, i), and
 * the left joins from the researchers by (window, researcherId).
 */
object BridgeJob {

  val MetricVersion = "spark-bridge-v1"

  final case class Output(metrics: DataFrame, violations: DataFrame)

  def run(
      researchers: DataFrame,
      edges: DataFrame,
      communityMembership: DataFrame,
      stats: DataFrame,
      bridgeMeasure: String,
      ctx: RunContext
  ): Output = {
    val spark = researchers.sparkSession
    import spark.implicits._
    val m = communityMembership.select(Windows.Label, "researcherId", "communityId")
    val directed = edges
      .select(F.col(Windows.Label), $"researcherA".as("i"), $"researcherB".as("j"))
      .union(edges.select(F.col(Windows.Label), $"researcherB".as("i"), $"researcherA".as("j")))
    val perCommunity = directed
      .joinFresh(m.toDF(Windows.Label, "i", "ci"), Seq(Windows.Label, "i"))
      .joinFresh(m.toDF(Windows.Label, "j", "cj"), Seq(Windows.Label, "j"))
      .groupBy(Windows.Label, "i", "ci", "cj")
      .agg(F.count(F.lit(1)).as("kis"))
    val perResearcher = perCommunity
      .groupBy(F.col(Windows.Label), $"i".as("researcherId"))
      .agg(
        F.sum($"kis").as("degree"),
        F.sum(F.when($"cj" =!= $"ci", $"kis").otherwise(0L)).as("crossCommunityDegree"),
        F.sum($"kis" * $"kis").as("sumSquares"),
        F.count(F.lit(1)).as("neighbourCommunities"),
        F.max(F.when($"cj" === $"ci", 1).otherwise(0)).as("ownAmongNeighbours")
      )
    val k = $"degree".cast("double")
    val metrics = GraphTables
      .vertices(researchers)
      .joinFresh(m, Seq(Windows.Label, "researcherId"), "left")
      .joinFresh(perResearcher, Seq(Windows.Label, "researcherId"), "left")
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          $"communityId",
          F.lit(MetricVersion).as("metricVersion"),
          F.lit(bridgeMeasure).as("bridgeMeasure"),
          F.coalesce($"degree", F.lit(0L)).as("degree"),
          F.coalesce($"crossCommunityDegree", F.lit(0L)).as("crossCommunityDegree"),
          F.when($"degree" > 0, (k * k - $"sumSquares".cast("double")) / (k * k))
            .as("participationCoefficient"),
          (F.coalesce($"neighbourCommunities", F.lit(0L)) +
            F.when(F.coalesce($"ownAmongNeighbours", F.lit(0)) === 1, 0L).otherwise(1L))
            .as("distinctCommunitiesConnected"),
          GraphTables.provenance($"researcherId", Producers.Bridges, MetricVersion, ctx)
        )): _*
      )
      .checkpoint()
    val mismatch = metrics
      .joinFresh(
        stats.select(Windows.Label, "researcherId", "distinctCoauthorCount"),
        Seq(Windows.Label, "researcherId"),
        "left"
      )
      .where(!(F.coalesce($"distinctCoauthorCount", F.lit(0L)) === $"degree"))
    val violations = Integrity.rows(
      mismatch,
      "j7-bridges",
      F.lit("BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS"),
      $"researcherId",
      F.lit(null),
      F.lit(null),
      F.lit(null)
    )
    Output(metrics, violations)
  }
}
