package scholarchain.spark.jobs

import scala.util.Try

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, DataFrame, SparkSession}
import scholarchain.core.ResearcherId
import scholarchain.spark.graph.BoundedBfs
import scholarchain.spark.{PathSettings, Producers, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 5: researcher connectivity and path support, per window.
 *
 * Part 1, benchmark shortest paths. The benchmark pairs come from an input file (argument
 * `--path-benchmarks`, JSON lines, see [[PathsJob.parseBenchmarks]]), never from code. Every pair
 * is a query in every configured window (`queryId` = `path-query:<window>:<benchmarkId>`), solved
 * by the distributed depth-bounded BFS of [[BoundedBfs.shortestPaths]] (bound `paths.max-depth`),
 * all queries in one loop. Status per query:
 *
 *   - `ENDPOINT_NOT_IN_WINDOW`: the source or the target is not a researcher of the window (no
 *     search);
 *   - `FOUND`: a shortest path within the bound; `distance`, `shortestPathCount`, and `path` (the
 *     lexicographically smallest shortest path, source first) are set;
 *   - `UNREACHABLE`: the endpoints are in different job 4 components (no path of any length);
 *   - `DEPTH_BOUND_REACHED`: same component, so a path exists, but it is longer than the bound.
 *
 * Every found path is materialized as hop evidence (`path-evidence`, one row per hop, `hopId` =
 * `<queryId>#<hopIndex>`): the hop's endpoints, the coauthor edge (edge ID, joint publication
 * count, first and last year, representative work IDs), and `supportTable`, the pointer to the
 * complete supporting works of the edge.
 *
 * Part 2, path-length estimate per component of size >= 2 (`path-length-estimates`). Method
 * [[PathsJob.EstimateMethodVersion]]: in each component, rank the members by SHA-256 of
 * `<seed>:<window>:<researcherId>` (ties by ID) and take the first `paths.estimate.sample-size` as
 * BFS sources (a seeded uniform sample without replacement); run a BFS from each source
 * ([[BoundedBfs.distanceHistogram]], bound `paths.estimate.max-depth`). From the sampled distances:
 *
 *   - `averagePathLength`: mean distance over (sampled source, reached vertex) pairs, an unbiased
 *     estimate of the mean shortest-path length over the ordered pairs of the component (exact when
 *     every member is a source);
 *   - `effectiveDiameter`: the smallest d such that at least a fraction q
 *     (`paths.estimate.effective-diameter-quantile`) of the sampled pairs are at distance <= d;
 *   - `maxObservedDistance`: the largest sampled eccentricity, a lower bound on the diameter.
 *
 * `exact` is true when every member was a source and no search hit the bound; `reachedDepthBound`
 * marks components whose estimate is cut by the bound. No all-pairs computation and no collect of
 * the graph: the searches are distributed DataFrame joins, only counts reach the driver.
 *
 * Integrity (job `j5-paths`): `PATH_HOP_EDGE_MISSING` (a hop without a coauthor edge),
 * `PATH_COMPONENT_DISAGREEMENT` (a found path between different components, or an exhausted search
 * inside one component), `PATH_ESTIMATE_COVERAGE_MISMATCH` (an unbounded component search that did
 * not reach every member). All must be empty.
 *
 * Shuffles: the BFS passes (see [[BoundedBfs]]); the endpoint joins of the queries to the
 * membership by (window, researcherId); the hop join to the coauthor edges by (window, researcherA,
 * researcherB); the sample ranking window by (window, componentId); the histogram aggregations by
 * (window, componentId, distance) and (window, componentId). The query, hop, and estimate tables
 * are checkpointed.
 */
object PathsJob {

  val MethodVersion: String = BoundedBfs.MethodVersion
  val EstimateMethodVersion = "spark-path-length-sampled-bfs-v1"

  val Found = "FOUND"
  val Unreachable = "UNREACHABLE"
  val DepthBoundReached = "DEPTH_BOUND_REACHED"
  val EndpointNotInWindow = "ENDPOINT_NOT_IN_WINDOW"

  val TieBreakRule: String =
    "lexicographically smallest sequence of researcher IDs among all shortest paths (plain " +
      "string order, element by element)"

  final case class Benchmark(
      benchmarkId: String,
      sourceResearcherId: String,
      targetResearcherId: String
  )

  final case class Output(
      queries: DataFrame,
      hops: DataFrame,
      estimates: DataFrame,
      violations: DataFrame,
      queryPasses: Int,
      estimatePasses: Int
  )

  private val BenchmarkIdPattern = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}".r.pattern

  /**
   * Parses the benchmark file: one JSON object per non-blank line with exactly the string fields
   * `benchmarkId` (1 to 64 of `A-Z a-z 0-9 . _ -`, starting with a letter or digit, unique),
   * `sourceResearcherId`, and `targetResearcherId` (well-formed researcher IDs that differ). More
   * than `maxPairs` pairs is an error, never a silent truncation.
   */
  def parseBenchmarks(text: String, maxPairs: Int): Either[Vector[String], Vector[Benchmark]] = {
    val fields = Set("benchmarkId", "sourceResearcherId", "targetResearcherId")
    val lines = text.split("\n", -1).toVector.map(_.trim).zipWithIndex.filter(_._1.nonEmpty)
    val parsed = lines.map { case (line, i) =>
      val at = s"benchmark line ${i + 1}"
      Try(ujson.read(line)).toOption.flatMap(v => Try(v.obj).toOption) match {
        case None => Left(s"$at: not a JSON object")
        case Some(o) if o.keySet.toSet != fields =>
          Left(s"$at: fields must be exactly ${fields.toVector.sorted.mkString(", ")}")
        case Some(o) =>
          val values = fields.toVector.sorted.map(k => k -> Try(o(k).str).toOption).toMap
          if (values.values.exists(_.isEmpty)) Left(s"$at: every field must be a string")
          else {
            val b = Benchmark(
              values("benchmarkId").get,
              values("sourceResearcherId").get,
              values("targetResearcherId").get
            )
            if (!BenchmarkIdPattern.matcher(b.benchmarkId).matches())
              Left(s"$at: malformed benchmarkId '${b.benchmarkId}'")
            else if (!ResearcherId.isWellFormed(b.sourceResearcherId))
              Left(s"$at: malformed sourceResearcherId")
            else if (!ResearcherId.isWellFormed(b.targetResearcherId))
              Left(s"$at: malformed targetResearcherId")
            else if (b.sourceResearcherId == b.targetResearcherId)
              Left(s"$at: source and target are the same researcher")
            else Right(b)
          }
      }
    }
    val errors = parsed.collect { case Left(e) => e }
    val ok = parsed.collect { case Right(b) => b }
    val dup = ok.groupBy(_.benchmarkId).collect { case (id, bs) if bs.size > 1 => id }
    val all = errors ++ dup.toVector.sorted.map(id => s"duplicate benchmarkId '$id'") ++
      (if (ok.size > maxPairs)
         Vector(s"${ok.size} benchmark pairs exceed paths.max-benchmark-pairs = $maxPairs")
       else Vector.empty) ++
      (if (lines.isEmpty) Vector("the benchmark file has no pairs") else Vector.empty)
    if (all.nonEmpty) Left(all) else Right(ok)
  }

  def run(
      researchers: DataFrame,
      edges: DataFrame,
      componentMembership: DataFrame,
      windows: DataFrame,
      benchmarks: Seq[Benchmark],
      settings: PathSettings,
      checkpointInterval: Int,
      ctx: RunContext
  ): Output = {
    val spark = researchers.sparkSession
    import spark.implicits._
    require(
      benchmarks.forall(b => b.sourceResearcherId != b.targetResearcherId),
      "benchmark source and target must differ"
    )
    val w = Windows.Label
    val membership = componentMembership.select(w, "researcherId", "componentId", "componentSize")
    val graphEdges = GraphTables.pairs(edges)

    // Part 1: benchmark queries.
    val queries0 = benchmarksFrame(spark, benchmarks)
      .crossJoinFreshBroadcast(windows)
      .withColumn("queryId", F.concat(F.lit("path-query:"), F.col(w), F.lit(":"), $"benchmarkId"))
      .joinFresh(
        membership.select(
          F.col(w),
          $"researcherId".as("sourceResearcherId"),
          $"componentId".as("sourceComponentId")
        ),
        Seq(w, "sourceResearcherId"),
        "left"
      )
      .joinFresh(
        membership.select(
          F.col(w),
          $"researcherId".as("targetResearcherId"),
          $"componentId".as("targetComponentId")
        ),
        Seq(w, "targetResearcherId"),
        "left"
      )
      .checkpoint()
    val searchable = queries0
      .where($"sourceComponentId".isNotNull && $"targetComponentId".isNotNull)
      .select(
        F.col(w),
        $"queryId",
        $"sourceResearcherId".as("source"),
        $"targetResearcherId".as("target")
      )
    val bfs =
      BoundedBfs.shortestPaths(graphEdges, searchable, settings.maxDepth, checkpointInterval)
    val joined = queries0
      .joinFresh(bfs.found, Seq(w, "queryId"), "left")
      .joinFresh(
        bfs.activeAtStop.withColumn("activeAtStop", F.lit(true)),
        Seq(w, "queryId"),
        "left"
      )
      .withColumn("inWindow", $"sourceComponentId".isNotNull && $"targetComponentId".isNotNull)
      .withColumn("sameComponent", $"inWindow" && $"sourceComponentId" === $"targetComponentId")
      .withColumn(
        "status",
        F.when(!$"inWindow", F.lit(EndpointNotInWindow))
          .when($"distance".isNotNull, F.lit(Found))
          .when(!$"sameComponent", F.lit(Unreachable))
          .otherwise(F.lit(DepthBoundReached))
      )
    val queries = joined
      .select(
        (Windows.columns ++ Seq(
          $"queryId",
          $"benchmarkId",
          $"sourceResearcherId",
          $"targetResearcherId",
          $"status",
          $"distance",
          $"pathCount".as("shortestPathCount"),
          $"pathCountSaturated".as("shortestPathCountSaturated"),
          $"path",
          $"sourceComponentId",
          $"targetComponentId",
          F.lit(settings.maxDepth).as("maxDepth"),
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance($"queryId", Producers.Paths, MethodVersion, ctx)
        )): _*
      )
      .checkpoint()

    val hopRows = queries
      .where($"status" === Found)
      .select(
        F.col(w),
        $"queryId",
        $"benchmarkId",
        F.explode(
          F.expr(
            "transform(sequence(0, size(path) - 2), i -> " +
              "named_struct('hopIndex', i, 'fromResearcherId', path[i], 'toResearcherId', path[i + 1]))"
          )
        ).as("hop")
      )
      .select(
        F.col(w),
        $"queryId",
        $"benchmarkId",
        $"hop.hopIndex".as("hopIndex"),
        $"hop.fromResearcherId".as("fromResearcherId"),
        $"hop.toResearcherId".as("toResearcherId")
      )
      .withColumn("researcherA", F.least($"fromResearcherId", $"toResearcherId"))
      .withColumn("researcherB", F.greatest($"fromResearcherId", $"toResearcherId"))
      .joinFresh(
        edges.select(
          F.col(w),
          $"researcherA",
          $"researcherB",
          $"edgeId",
          $"jointPublicationCount",
          $"firstCollaborationYear",
          $"lastCollaborationYear",
          $"representativeWorkIds",
          $"supportTable"
        ),
        Seq(w, "researcherA", "researcherB"),
        "left"
      )
    val hopsAll = hopRows
      .joinFreshBroadcast(windows, Seq(w))
      .select(
        (Windows.columns ++ Seq(
          F.concat($"queryId", F.lit("#"), $"hopIndex".cast("string")).as("hopId"),
          $"queryId",
          $"benchmarkId",
          $"hopIndex",
          $"fromResearcherId",
          $"toResearcherId",
          $"edgeId",
          $"researcherA",
          $"researcherB",
          $"jointPublicationCount",
          $"firstCollaborationYear",
          $"lastCollaborationYear",
          $"representativeWorkIds",
          $"supportTable",
          F.lit(MethodVersion).as("methodVersion"),
          GraphTables.provenance(
            F.concat($"queryId", F.lit("#"), $"hopIndex".cast("string")),
            Producers.Paths,
            MethodVersion,
            ctx
          )
        )): _*
      )
      .checkpoint()

    // Part 2: path-length estimate per component of size >= 2.
    val ranked = componentMembership
      .where($"componentSize" >= 2)
      .withColumn(
        "sampleKey",
        F.sha2(
          F.concat_ws(":", F.lit(settings.estimateSeed.toString), F.col(w), $"researcherId"),
          256
        )
      )
      .withColumn(
        "sampleRank",
        F.row_number()
          .over(Window.partitionBy(w, "componentId").orderBy($"sampleKey", $"researcherId"))
      )
      .where($"sampleRank" <= settings.estimateSampleSize)
      .select(
        (Windows.columns ++ Seq($"componentId", $"componentSize", $"researcherId".as("source"))): _*
      )
      .checkpoint()
    val hist = BoundedBfs.distanceHistogram(
      graphEdges,
      ranked.select(F.col(w), $"source"),
      settings.estimateMaxDepth,
      checkpointInterval
    )
    val sourceComponent = ranked.select(w, "source", "componentId")
    val perDistance = hist.histogram
      .joinFresh(sourceComponent, Seq(w, "source"))
      .groupBy(w, "componentId", "distance")
      .agg(F.sum("pairs").as("pairs"))
    val totals = perDistance
      .groupBy(w, "componentId")
      .agg(
        F.sum("pairs").as("reachablePairsObserved"),
        F.sum($"pairs" * $"distance").as("distanceSum"),
        F.max("distance").as("maxObservedDistance")
      )
    val q = settings.effectiveDiameterQuantile
    val effective = perDistance
      .withColumn(
        "cumulative",
        F.sum("pairs")
          .over(
            Window
              .partitionBy(w, "componentId")
              .orderBy("distance")
              .rowsBetween(Window.unboundedPreceding, Window.currentRow)
          )
      )
      .joinFresh(totals.select(w, "componentId", "reachablePairsObserved"), Seq(w, "componentId"))
      .where($"cumulative".cast("double") >= F.lit(q) * $"reachablePairsObserved".cast("double"))
      .groupBy(w, "componentId")
      .agg(F.min("distance").as("effectiveDiameter"))
    val truncated = hist.truncated
      .joinFresh(sourceComponent, Seq(w, "source"))
      .select(w, "componentId")
      .distinct()
      .withColumn("reachedDepthBound", F.lit(true))
    val estimates = ranked
      .groupBy(
        F.col(w),
        F.col(Windows.Start),
        F.col(Windows.End),
        $"componentId",
        $"componentSize"
      )
      .agg(F.count(F.lit(1)).as("sampledSources"))
      .joinFresh(totals, Seq(w, "componentId"), "left")
      .joinFresh(effective, Seq(w, "componentId"), "left")
      .joinFresh(truncated, Seq(w, "componentId"), "left")
      .na
      .fill(false, Seq("reachedDepthBound"))
      .na
      .fill(0L, Seq("reachablePairsObserved", "distanceSum"))
      .select(
        (Windows.columns ++ Seq(
          $"componentId",
          $"componentSize",
          $"sampledSources",
          F.lit(settings.estimateSampleSize).as("sampleSize"),
          F.lit(settings.estimateSeed.toString).as("seed"),
          ($"sampledSources" === $"componentSize" && !$"reachedDepthBound").as("exact"),
          $"reachedDepthBound",
          F.lit(settings.estimateMaxDepth).as("maxDepth"),
          $"reachablePairsObserved",
          ($"sampledSources" * ($"componentSize" - 1)).as("expectedPairs"),
          F.when(
            $"reachablePairsObserved" > 0,
            $"distanceSum".cast("double") / $"reachablePairsObserved".cast("double")
          ).as("averagePathLength"),
          $"effectiveDiameter",
          F.lit(q).as("effectiveDiameterQuantile"),
          $"maxObservedDistance",
          F.lit(EstimateMethodVersion).as("methodVersion"),
          GraphTables.provenance($"componentId", Producers.Paths, EstimateMethodVersion, ctx)
        )): _*
      )
      .checkpoint()

    val violations = Integrity
      .rows(
        hopsAll.where($"edgeId".isNull),
        "j5-paths",
        F.lit("PATH_HOP_EDGE_MISSING"),
        $"fromResearcherId",
        $"toResearcherId",
        F.lit(null),
        F.lit(null)
      )
      .unionByName(
        Integrity.rows(
          joined.where(
            ($"distance".isNotNull && !$"sameComponent") ||
              ($"distance".isNull && $"sameComponent" && $"activeAtStop".isNull)
          ),
          "j5-paths",
          F.lit("PATH_COMPONENT_DISAGREEMENT"),
          $"sourceResearcherId",
          $"targetResearcherId",
          F.lit(null),
          F.lit(null)
        )
      )
      .unionByName(
        Integrity.rows(
          estimates.where(!$"reachedDepthBound" && $"reachablePairsObserved" =!= $"expectedPairs"),
          "j5-paths",
          F.lit("PATH_ESTIMATE_COVERAGE_MISMATCH"),
          $"componentId",
          F.lit(null),
          F.lit(null),
          F.lit(null)
        )
      )
    Output(queries, hopsAll, estimates, violations, bfs.passes, hist.passes)
  }

  private def benchmarksFrame(spark: SparkSession, benchmarks: Seq[Benchmark]): DataFrame = {
    import spark.implicits._
    benchmarks.toDF()
  }
}
