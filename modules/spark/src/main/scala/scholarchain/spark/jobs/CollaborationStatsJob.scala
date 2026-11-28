package scholarchain.spark.jobs

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, DataFrame}
import scholarchain.core.SourceType
import scholarchain.spark.{Producers, ProvenanceColumn, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 3: collaboration breadth and team-size statistics per researcher and window, each measure in
 * its own column (metric version `spark-collaboration-stats-v1`). No composite score.
 *
 * Definitions, for researcher r and window W (works with year in W, valid AUTHORED edges only):
 *
 *   - k(w): the number of distinct canonical researchers on work w (resolved team size; two
 *     mentions merged into one researcher count once).
 *   - P_r `publicationCount`: distinct works of r in W.
 *   - T_r `totalCoauthorOccurrences`: sum over r's works of (k(w) - 1).
 *   - A_r `averageCoauthorsPerPaper`: T_r / P_r.
 *   - M_r `maximumCoauthorsOnOnePaper`: max over r's works of (k(w) - 1).
 *   - `maximumCoauthorsWorkIds`: the works with k(w) - 1 = M_r, ascending, at most
 *     `maxResponsibleWorkIds` of them; `maximumCoauthorsWorkCount` is how many works reach M_r, so
 *     a truncated list is visible.
 *   - C_r `distinctCoauthorCount`: distinct neighbours of r in the window's coauthor edges.
 *   - W_r `weightedDegree`: sum of `jointPublicationCount` over r's edges in the window.
 *
 * T_r is computed from AUTHORED teams and W_r from the job 2 edges, independently. With unit weight
 * per joint work they must agree; every disagreement is emitted to `integrity-violations` (job
 * `j3-stats`, code `WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES`).
 *
 * Shuffles: distinct (researcher, work) per window, team size by work, the per-researcher
 * aggregation, the ranking window for the M_r works, the edge-endpoint aggregation, and the joins
 * on (window, researcherId).
 */
object CollaborationStatsJob {

  final case class Output(stats: DataFrame, violations: DataFrame)

  /**
   * The two sides of the researcher metrics LeftOuter join on (window, researcherId), before the
   * join is formed: `researcherMetrics` (P_r, T_r, M_r and the M_r works) and `endpoints` (C_r and
   * W_r from the job 2 edges). `perResearcher` is also used by the orphan-endpoint check.
   *
   * `endpoints` re-aliases `window` in both edge selects, so every column it exposes has a fresh
   * attribute ID (`researcherId`, `distinctCoauthorCount` and `weightedDegreeLong` are aliases
   * already). Without that, `window` keeps the attribute ID of the shared `Windows.frame` through
   * the checkpointed job 1 and job 2 frames, and the join relies on the analyzer deduplicating its
   * right side; Amazon's EMR 3.5.0-amzn-0 runtime failed there with `Conflicting attributes:
   * "window"` (WO-16-S1). Values, names, types and nullability are unchanged.
   */
  final private[spark] case class JoinSides(
      perResearcher: DataFrame,
      researcherMetrics: DataFrame,
      endpoints: DataFrame
  )

  private[spark] def joinSides(
      authored: DataFrame,
      edges: DataFrame,
      maxResponsibleWorkIds: Int
  ): JoinSides = {
    val spark = authored.sparkSession
    import spark.implicits._

    val byWork = authored
      .select(Windows.Label, "researcherId", "workId")
      .distinct()
      .checkpoint()
    val teamSize = byWork
      .groupBy(Windows.Label, "workId")
      .agg(F.count(F.lit(1)).as("resolvedTeamSize"))
    val perPaper = byWork
      .joinFresh(teamSize, Seq(Windows.Label, "workId"))
      .withColumn("coauthors", $"resolvedTeamSize" - 1)
    val perResearcher = perPaper
      .groupBy(Windows.Label, "researcherId")
      .agg(
        F.count(F.lit(1)).as("publicationCount"),
        F.sum("coauthors").as("totalCoauthorOccurrences"),
        F.max("coauthors").as("maximumCoauthorsOnOnePaper")
      )
    val responsible = perPaper
      .joinFresh(
        perResearcher.select(Windows.Label, "researcherId", "maximumCoauthorsOnOnePaper"),
        Seq(Windows.Label, "researcherId")
      )
      .where($"coauthors" === $"maximumCoauthorsOnOnePaper")
      .withColumn(
        "rank",
        F.row_number()
          .over(Window.partitionBy(Windows.Label, "researcherId").orderBy($"workId"))
      )
      .groupBy(Windows.Label, "researcherId")
      .agg(
        F.sort_array(F.collect_list(F.when($"rank" <= maxResponsibleWorkIds, $"workId")))
          .as("maximumCoauthorsWorkIds"),
        F.count(F.lit(1)).as("maximumCoauthorsWorkCount")
      )
    val endpoints = edges
      .select(
        F.col(Windows.Label).as(Windows.Label),
        $"researcherA".as("researcherId"),
        $"jointPublicationCount"
      )
      .union(
        edges
          .select(
            F.col(Windows.Label).as(Windows.Label),
            $"researcherB".as("researcherId"),
            $"jointPublicationCount"
          )
      )
      .groupBy(Windows.Label, "researcherId")
      .agg(
        F.count(F.lit(1)).as("distinctCoauthorCount"),
        F.sum("jointPublicationCount").as("weightedDegreeLong")
      )
    JoinSides(
      perResearcher,
      perResearcher.joinFresh(responsible, Seq(Windows.Label, "researcherId")),
      endpoints
    )
  }

  def run(
      authored: DataFrame,
      edges: DataFrame,
      maxResponsibleWorkIds: Int,
      ctx: RunContext
  ): Output = {
    val spark = authored.sparkSession
    import spark.implicits._

    val JoinSides(perResearcher, researcherMetrics, endpoints) =
      joinSides(authored, edges, maxResponsibleWorkIds)
    val windowCols = authored.select(Windows.Label, Windows.Start, Windows.End).distinct()

    val stats = researcherMetrics
      .joinFresh(endpoints, Seq(Windows.Label, "researcherId"), "left")
      .joinFreshBroadcast(windowCols, Seq(Windows.Label))
      .na
      .fill(0L, Seq("distinctCoauthorCount", "weightedDegreeLong"))
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          F.lit(Producers.MetricVersion).as("metricVersion"),
          $"publicationCount",
          $"distinctCoauthorCount",
          $"totalCoauthorOccurrences",
          ($"totalCoauthorOccurrences".cast("double") / $"publicationCount".cast("double"))
            .as("averageCoauthorsPerPaper"),
          $"maximumCoauthorsOnOnePaper",
          $"weightedDegreeLong".cast("double").as("weightedDegree"),
          $"maximumCoauthorsWorkIds",
          $"maximumCoauthorsWorkCount",
          ProvenanceColumn(
            F.lit(SourceType.ScholarChain.wire),
            $"researcherId",
            F.lit(ctx.snapshot),
            ctx.runId,
            Producers.Stats,
            F.lit(Producers.MetricVersion),
            ctx.derivedFrom
          )
        )): _*
      )
      .checkpoint()

    // Edge endpoints with no AUTHORED work in the window would be missing from `stats`.
    val orphanEndpoints = endpoints
      .joinFresh(
        perResearcher.select(Windows.Label, "researcherId"),
        Seq(Windows.Label, "researcherId"),
        "left_anti"
      )
      .joinFreshBroadcast(windowCols, Seq(Windows.Label))
    val violations = Integrity
      .rows(
        stats.where($"weightedDegree" =!= $"totalCoauthorOccurrences".cast("double")),
        "j3-stats",
        F.lit("WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES"),
        $"researcherId",
        F.lit(null),
        F.lit(null),
        F.lit(null)
      )
      .unionByName(
        Integrity.rows(
          orphanEndpoints,
          "j3-stats",
          F.lit("EDGE_ENDPOINT_WITHOUT_AUTHORED_WORK"),
          $"researcherId",
          F.lit(null),
          F.lit(null),
          F.lit(null)
        )
      )
    Output(stats, violations)
  }
}
