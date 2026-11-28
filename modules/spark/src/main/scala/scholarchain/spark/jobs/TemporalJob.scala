package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, Column, DataFrame}
import scholarchain.spark.{Producers, RunContext, WindowComparison, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 9: temporal collaboration analysis. For every configured comparison (`temporal.comparisons`,
 * an earlier window `from` and a later window `to` that do not overlap; settings validation
 * rejects overlapping or reversed pairs, so the all-years window is never compared with a window
 * inside it), one row per researcher present in either window (`researcher-temporal-changes`,
 * partitioned by the `to` window, `comparisonId` = `<from>><to>`).
 *
 * Metrics are the per-window values the earlier jobs computed (no recomputation, no new metric),
 * each as `<m>From`, `<m>To`, and `<m>Delta` = to - from (null when either side is missing or
 * undefined):
 *
 *   - breadth: `publicationCount`, `distinctCoauthorCount` (job 3);
 *   - team size: `averageCoauthorsPerPaper`, `maximumCoauthorsOnOnePaper` (job 3; coauthors per
 *     paper = resolved team size - 1);
 *   - component and community: `componentSize` (job 4), `communitySize` (job 6);
 *   - bridge behavior: `crossCommunityDegree`, `participationCoefficient`,
 *     `distinctCommunitiesConnected` (job 7).
 *
 * Membership change. Component and community IDs are window-local labels and are never matched
 * across windows by ID. The documented rule (version [[TemporalJob.MetricVersion]]): let S be the
 * researchers present in both windows; for researcher r present in both, `componentOverlapJaccard`
 * = |C_from(r) ∩ C_to(r) ∩ S| / |(C_from(r) ∪ C_to(r)) ∩ S|, where C_w(r) is r's component in
 * window w (`communityOverlapJaccard` likewise for communities). 1 means r's group kept exactly
 * the same continuing members; values near 0 mean r's group was rebuilt. Null for researchers in
 * only one window (`presence` FROM_ONLY or TO_ONLY).
 *
 * Shuffles: the left joins of the per-window tables by (window, researcherId), the full outer join
 * of the two sides by (comparisonId, researcherId), three aggregations each for the component and
 * community overlap by (comparisonId, group IDs) and their joins back. Checkpointed.
 */
object TemporalJob {

  val MetricVersion = "spark-temporal-v1"

  /**
   * The DynamoDB item sort key column of `researcher-temporal-changes`: `<comparisonId>#<window>`
   * (for example `2001-2002>2003-2004#2003-2004`). The table's unique key is (comparisonId,
   * researcherId, window); a DynamoDB item key has two parts, so the item key is (researcherId,
   * comparisonWindowKey). Comparison IDs and window labels never contain `#`, so the column is an
   * injective encoding of (comparisonId, window) and the item key is unique over the whole table.
   */
  val ItemSortKey = "comparisonWindowKey"
  val ItemKeySeparator = "#"

  val Metrics: Vector[String] = Vector(
    "publicationCount",
    "distinctCoauthorCount",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "componentSize",
    "communitySize",
    "crossCommunityDegree",
    "participationCoefficient",
    "distinctCommunitiesConnected"
  )

  val Limitations: Vector[String] = Vector(
    "Only configured, non-overlapping window pairs are compared. The all-years window overlaps " +
      "every other window (it contains their records), so it is never compared with them; its " +
      "results stand alone.",
    "Windows have different lengths (for example 36 years against 10 or 7), and the counts are " +
      "not normalized per year; a delta mixes real change with window length.",
    "Topics and institutions carry no year (rule ALL, repeated in every window), so they have no " +
      "temporal change and are excluded from job 9.",
    "Component and community IDs are window-local and never matched by ID. Membership change is " +
      "the Jaccard overlap of the researcher's groups restricted to researchers present in both " +
      "windows (rule spark-temporal-v1); researchers who enter or leave do not count.",
    "Community labels come from seeded label propagation, so part of a community change can come " +
      "from the method (tie-breaking, update order) and not from collaboration.",
    "Researcher identity is window-independent: the same researcher ID is the same person in both " +
      "windows, so presence changes are publication activity, not identity changes.",
    "Researchers present in only one window (FROM_ONLY, TO_ONLY) have null deltas, not zero."
  )

  private def side(per: DataFrame, suffix: String): DataFrame =
    per.select(
      (Seq(F.col(Windows.Label).as(s"window$suffix"), F.col("researcherId")) ++
        (Metrics ++ Seq("componentId", "communityId")).map(m => F.col(m).as(m + suffix)) :+
        F.lit(true).as(s"present$suffix")): _*
    )

  def run(
      researchers: DataFrame,
      stats: DataFrame,
      componentMembership: DataFrame,
      communityMembership: DataFrame,
      bridgeMetrics: DataFrame,
      windows: DataFrame,
      comparisons: Vector[WindowComparison],
      ctx: RunContext
  ): DataFrame = {
    val spark = researchers.sparkSession
    import spark.implicits._
    val w = Windows.Label
    val key = Seq(w, "researcherId")
    val per = researchers
      .select(w, "researcherId")
      .joinFresh(
        stats.select(
          F.col(w),
          $"researcherId",
          $"publicationCount",
          $"distinctCoauthorCount",
          $"averageCoauthorsPerPaper",
          $"maximumCoauthorsOnOnePaper"
        ),
        key,
        "left"
      )
      .joinFresh(
        componentMembership.select(w, "researcherId", "componentId", "componentSize"),
        key,
        "left"
      )
      .joinFresh(
        communityMembership.select(w, "researcherId", "communityId", "communitySize"),
        key,
        "left"
      )
      .joinFresh(
        bridgeMetrics.select(
          w,
          "researcherId",
          "crossCommunityDegree",
          "participationCoefficient",
          "distinctCommunitiesConnected"
        ),
        key,
        "left"
      )
    val pairs = comparisons
      .map(c => (c.id, c.from, c.to))
      .toDF("comparisonId", "windowFrom", "windowTo")
    val from = side(per, "From").joinFreshBroadcast(pairs, Seq("windowFrom"))
    val to = side(per, "To").joinFreshBroadcast(pairs, Seq("windowTo"))
    val combined = from
      .drop("windowFrom", "windowTo")
      .joinFresh(
        to.drop("windowFrom", "windowTo"),
        Seq("comparisonId", "researcherId"),
        "full_outer"
      )
      .joinFreshBroadcast(pairs, Seq("comparisonId"))
      .na
      .fill(false, Seq("presentFrom", "presentTo"))

    def overlap(group: String): DataFrame = {
      val gf = group + "From"
      val gt = group + "To"
      val both = combined.where($"presentFrom" && $"presentTo")
      val inter = both.groupBy("comparisonId", gf, gt).agg(F.count(F.lit(1)).as("inter"))
      val a = both.groupBy("comparisonId", gf).agg(F.count(F.lit(1)).as("a"))
      val b = both.groupBy("comparisonId", gt).agg(F.count(F.lit(1)).as("b"))
      inter
        .joinFresh(a, Seq("comparisonId", gf))
        .joinFresh(b, Seq("comparisonId", gt))
        .select(
          $"comparisonId",
          F.col(gf),
          F.col(gt),
          ($"inter".cast("double") / ($"a" + $"b" - $"inter").cast("double"))
            .as(group.stripSuffix("Id") + "OverlapJaccard")
        )
    }
    val withOverlap = combined
      .joinFresh(
        overlap("componentId"),
        Seq("comparisonId", "componentIdFrom", "componentIdTo"),
        "left"
      )
      .joinFresh(
        overlap("communityId"),
        Seq("comparisonId", "communityIdFrom", "communityIdTo"),
        "left"
      )
    val fromWindow = windows.select(
      F.col(w).as("windowFrom"),
      F.col(Windows.Start).as("fromWindowStartYear"),
      F.col(Windows.End).as("fromWindowEndYear")
    )
    val toWindow = windows.select(F.col(w).as("windowTo"), F.col(Windows.Start), F.col(Windows.End))
    def metricCols(m: String): Seq[Column] =
      Seq(
        F.col(m + "From"),
        F.col(m + "To"),
        (F.col(m + "To") - F.col(m + "From")).as(m + "Delta")
      )
    withOverlap
      .joinFreshBroadcast(fromWindow, Seq("windowFrom"))
      .joinFreshBroadcast(toWindow, Seq("windowTo"))
      .select(
        (Seq(
          $"windowTo".as(w),
          F.col(Windows.Start),
          F.col(Windows.End),
          $"comparisonId",
          $"windowFrom".as("fromWindow"),
          $"fromWindowStartYear",
          $"fromWindowEndYear",
          $"researcherId",
          F.concat($"comparisonId", F.lit(ItemKeySeparator), $"windowTo").as(ItemSortKey),
          F.when($"presentFrom" && $"presentTo", F.lit("BOTH"))
            .when($"presentFrom", F.lit("FROM_ONLY"))
            .otherwise(F.lit("TO_ONLY"))
            .as("presence")
        ) ++ Metrics.flatMap(metricCols) ++ Seq(
          $"componentIdFrom",
          $"componentIdTo",
          $"componentOverlapJaccard",
          $"communityIdFrom",
          $"communityIdTo",
          $"communityOverlapJaccard",
          F.lit(MetricVersion).as("metricVersion"),
          GraphTables.provenance(
            F.concat($"comparisonId", F.lit(":"), $"researcherId"),
            Producers.Temporal,
            MetricVersion,
            ctx
          )
        )): _*
      )
      .checkpoint()
  }
}
