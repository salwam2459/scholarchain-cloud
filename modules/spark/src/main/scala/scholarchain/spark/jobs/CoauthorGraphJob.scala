package scholarchain.spark.jobs

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, DataFrame, Dataset}
import scholarchain.core.{CoauthorEdgeId, CoauthorPair, SourceType, TimeWindow}
import scholarchain.spark.io.PairRow
import scholarchain.spark.{Producers, ProvenanceColumn, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 2: the temporal weighted coauthorship graph, one edge set per configured window.
 *
 * Steps:
 *   1. Map each Hadoop mention-pair candidate (J08, via J09) onto canonical researcher IDs.
 *      Integrity violations (a mention without an identity, a work that is not a node, a pair year
 *      that differs from the work year, a year outside every window is not a violation) are emitted
 *      to `integrity-violations` (job `j2-pairs`) and counted.
 *   2. Drop self pairs: both mentions resolved to the same researcher. They are emitted to
 *      `dropped-self-pairs` and counted.
 *   3. Canonical order: researcherA sorts strictly before researcherB (core `CoauthorPair`, plain
 *      string order, which equals Spark's UTF-8 binary order for the ASCII stable IDs).
 *   4. Collapse duplicates within one work (two mention pairs of the same work that map to the same
 *      researcher pair count once), then aggregate per (window, researcherA, researcherB):
 *      `jointPublicationCount` (distinct works), `firstCollaborationYear`, `lastCollaborationYear`,
 *      and `representativeWorkIds` (the first `maxRepresentativeWorkIds` work IDs in ascending
 *      order, a deterministic bounded sample).
 *   5. `edgeId` is core `CoauthorEdgeId.of`(A, B, window, coauthor policy version). The complete
 *      list of supporting works is the `coauthor-edge-support` table, keyed by `edgeId`; every edge
 *      row carries `supportTable` as the stable pointer to it.
 *
 * Shuffles: two joins of the pairs to the mention identity (by mentionA, then mentionB), one join
 * to the work nodes (by workId), the per-work distinct, the aggregation by (window, A, B), the
 * ranking window for representative works (same keys), and the join of edges back to the support
 * rows. Window assignment is a broadcast join. The windowed per-work pairs and the edges are
 * checkpointed (job 3 and the reports read them; the checkpoint also cuts the lineage).
 */
object CoauthorGraphJob {

  val SupportTable = "coauthor-edge-support"

  /**
   * Schema of [[SupportTable]], also written in its column `supportSchemaVersion`. v2 (Phase 9)
   * adds `title` (the supporting work's title, copied from `works`: untrusted source text, data
   * only) and `supportSchemaVersion`; v1 (Phase 6) had neither. Columns, in order: `window`,
   * `windowStartYear`, `windowEndYear`, `edgeId`, `researcherA`, `researcherB`, `workId`, `year`
   * (int, the work's publication year), `title`, `supportSchemaVersion`, `provenance` (the pair
   * candidate's source, source record ID, and snapshot; this run; job 2; the coauthor policy).
   */
  val SupportSchemaVersion = "spark-coauthor-edge-support-v2"

  final case class Output(
      edges: DataFrame,
      support: DataFrame,
      selfPairs: DataFrame,
      violations: DataFrame,
      stats: Map[String, Long]
  )

  /** The edge ID (pure; fails loudly when the pair is not canonical or the window invalid). */
  def edgeId(a: String, b: String, start: Int, end: Int, policy: String): String =
    CoauthorEdgeId
      .of(a, b, TimeWindow(start, end), policy)
      .fold(r => throw new IllegalArgumentException(s"coauthor edge ID: $r"), identity)

  /**
   * The edge ID, or null for an impossible input. Used inside Spark, where an expression may be
   * evaluated on rows that a later filter would remove; the job fails afterwards if any edge got a
   * null ID.
   */
  def edgeIdOrNull(a: String, b: String, start: Int, end: Int, policy: String): String =
    CoauthorEdgeId.of(a, b, TimeWindow(start, end), policy).fold(_ => null, x => x)

  /** Canonical order of a researcher pair (core rule; None for a self pair). */
  def canonical(x: String, y: String): Option[(String, String)] =
    CoauthorPair.canonical(x, y).toOption

  def run(
      pairs: Dataset[PairRow],
      mentionIdentity: DataFrame,
      workNodes: DataFrame,
      windows: DataFrame,
      coauthorPolicyVersion: String,
      maxRepresentativeWorkIds: Int,
      ctx: RunContext
  ): Output = {
    val spark = pairs.sparkSession
    import spark.implicits._

    val ident = mentionIdentity.select($"mentionId", $"researcherId")
    val mapped = pairs
      .toDF()
      .joinFresh(ident.toDF("mentionA", "researcherOfA"), Seq("mentionA"), "left")
      .joinFresh(ident.toDF("mentionB", "researcherOfB"), Seq("mentionB"), "left")
      .joinFresh(
        workNodes.select(
          $"workId",
          $"year".as("workYear"),
          $"title".as("workTitle"),
          F.lit(true).as("workExists")
        ),
        Seq("workId"),
        "left"
      )
      .withColumn(
        "violationCodes",
        F.filter(
          F.array(
            F.when($"researcherOfA".isNull, F.lit("PAIR_MENTION_A_UNMAPPED")),
            F.when($"researcherOfB".isNull, F.lit("PAIR_MENTION_B_UNMAPPED")),
            F.when($"workExists".isNull, F.lit("PAIR_WORK_NODE_MISSING")),
            F.when(
              $"workExists".isNotNull && !($"year" <=> $"workYear"),
              F.lit("PAIR_YEAR_MISMATCH")
            )
          ),
          c => c.isNotNull
        )
      )
    val windowed = Windows.assign(mapped, windows, $"year").checkpoint()

    val violations = Integrity.rows(
      windowed
        .where(F.size($"violationCodes") > 0)
        .withColumn("code", F.explode($"violationCodes")),
      "j2-pairs",
      $"code",
      $"mentionA",
      $"mentionB",
      $"workId",
      $"year"
    )
    val valid = windowed.where(F.size($"violationCodes") === 0)

    val selfPairs = valid
      .where($"researcherOfA" === $"researcherOfB")
      .select(
        (Windows.columns ++ Seq(
          $"researcherOfA".as("researcherId"),
          $"mentionA",
          $"mentionB",
          $"workId",
          $"year",
          ProvenanceColumn(
            $"source",
            $"sourceRecordId",
            $"snapshot",
            ctx.runId,
            Producers.Graph,
            F.lit(coauthorPolicyVersion),
            ctx.derivedFrom
          )
        )): _*
      )

    // Canonical order. Spark string comparison is binary UTF-8 order, equal to core's String order
    // on the ASCII stable IDs (a test pins this against core CoauthorPair.canonical).
    val perWork = valid
      .where($"researcherOfA" =!= $"researcherOfB")
      .select(
        (Windows.columns ++ Seq(
          F.least($"researcherOfA", $"researcherOfB").as("researcherA"),
          F.greatest($"researcherOfA", $"researcherOfB").as("researcherB"),
          $"workId",
          $"year",
          $"workTitle",
          $"source",
          $"sourceRecordId",
          $"snapshot"
        )): _*
      )
    val mappedPairs = perWork.count()
    val support = perWork
      .dropDuplicates(Windows.Label, "researcherA", "researcherB", "workId")
      .checkpoint()

    val keys = Seq(Windows.Label, Windows.Start, Windows.End, "researcherA", "researcherB")
    val aggregated = support
      .groupBy(keys.map(F.col): _*)
      .agg(
        F.count(F.lit(1)).as("jointPublicationCount"),
        F.min("year").as("firstCollaborationYear"),
        F.max("year").as("lastCollaborationYear")
      )
    val representative = support
      .withColumn(
        "rank",
        F.row_number()
          .over(
            Window
              .partitionBy(Windows.Label, "researcherA", "researcherB")
              .orderBy($"workId")
          )
      )
      .where($"rank" <= maxRepresentativeWorkIds)
      .groupBy(Windows.Label, "researcherA", "researcherB")
      .agg(
        F.sort_array(F.collect_list("workId")).as("representativeWorkIds"),
        F.min("workId").as("firstWorkId")
      )
    val edgeIdUdf =
      F.udf((a: String, b: String, s: Int, e: Int) =>
        edgeIdOrNull(a, b, s, e, coauthorPolicyVersion)
      )
    val edges = aggregated
      .joinFresh(representative, Seq(Windows.Label, "researcherA", "researcherB"))
      .withColumn(
        "edgeId",
        edgeIdUdf($"researcherA", $"researcherB", F.col(Windows.Start), F.col(Windows.End))
      )
      .select(
        (Windows.columns ++ Seq(
          $"edgeId",
          $"researcherA",
          $"researcherB",
          F.lit(coauthorPolicyVersion).as("policyVersion"),
          $"jointPublicationCount",
          $"firstCollaborationYear",
          $"lastCollaborationYear",
          $"representativeWorkIds",
          F.lit(SupportTable).as("supportTable"),
          ProvenanceColumn(
            F.lit(SourceType.ScholarChain.wire),
            $"firstWorkId",
            F.lit(ctx.snapshot),
            ctx.runId,
            Producers.Graph,
            F.lit(coauthorPolicyVersion),
            ctx.derivedFrom
          )
        )): _*
      )
      .checkpoint()
    val missingIds = edges.where($"edgeId".isNull).count()
    if (missingIds > 0)
      throw new IllegalStateException(s"$missingIds coauthor edge(s) have no valid core edge ID")

    val supportTable = support
      .joinFresh(
        edges.select(Windows.Label, "researcherA", "researcherB", "edgeId"),
        Seq(Windows.Label, "researcherA", "researcherB")
      )
      .select(
        (Windows.columns ++ Seq(
          $"edgeId",
          $"researcherA",
          $"researcherB",
          $"workId",
          $"year",
          $"workTitle".as("title"),
          F.lit(SupportSchemaVersion).as("supportSchemaVersion"),
          ProvenanceColumn(
            $"source",
            $"sourceRecordId",
            $"snapshot",
            ctx.runId,
            Producers.Graph,
            F.lit(coauthorPolicyVersion),
            ctx.derivedFrom
          )
        )): _*
      )

    val pairsRead = pairs.count()
    val withoutWindow = mapped.where($"year".isNull).count()
    val stats = Map(
      "pairCandidatesRead" -> pairsRead,
      "pairCandidatesWithoutYear" -> withoutWindow,
      "windowedPairRows" -> windowed.count(),
      "windowedPairRowsWithViolations" -> windowed.where(F.size($"violationCodes") > 0).count(),
      "selfPairsDropped" -> selfPairs.count(),
      "mappedResearcherPairRows" -> mappedPairs,
      "duplicateWithinWorkCollapsed" -> (mappedPairs - support.count())
    )
    Output(edges, supportTable, selfPairs, violations, stats)
  }
}
