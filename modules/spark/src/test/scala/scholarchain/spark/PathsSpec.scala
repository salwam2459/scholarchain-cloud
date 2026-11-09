package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import org.apache.spark.sql.{functions => F, DataFrame, Row}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.ResearcherId
import scholarchain.spark.GraphFixtures.G
import scholarchain.spark.jobs.{ComponentsJob, PathsJob}
import scholarchain.spark.jobs.PathsJob.Benchmark

/**
 * Job 5 on hand-checkable graphs: shortest paths with a deterministic tie-break, the depth bound,
 * unreachable pairs, absent endpoints, hop evidence, window independence, and the path-length
 * estimate on graphs with known answers. Benchmark-file parsing runs without Spark.
 */
class PathsSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val vs = Seq("p1", "p2", "p3", "p4", "c1", "c2", "c3", "c4", "c5", "c6", "u1", "u2", "u3")
  private val chain =
    Seq("c1", "c2", "c3", "c4", "c5", "c6").sliding(2).map(p => (p(0), p(1), 1L)).toSeq
  // 1001: a diamond p1-{p2,p3}-p4 (two shortest p1-p4 paths), a 6-chain, u1-u3, and u2 isolated.
  private val g1 = G(
    "1001-1001",
    1001,
    1001,
    vs,
    Seq(("p1", "p3", 1L), ("p3", "p4", 1L), ("p1", "p2", 3L), ("p2", "p4", 2L), ("u1", "u3", 1L)) ++
      chain
  )
  // 1002: the same researchers, only a direct p1-p4 edge.
  private val g2 = G("1002-1002", 1002, 1002, vs, Seq(("p1", "p4", 1L)))

  private val benchmarks = Seq(
    Benchmark("tie", "p1", "p4"),
    Benchmark("tie-reverse", "p4", "p1"),
    Benchmark("at-bound", "c1", "c5"),
    Benchmark("beyond-bound", "c1", "c6"),
    Benchmark("unreachable", "u1", "u2"),
    Benchmark("absent", "p1", "zz")
  )

  private def edgesWithEvidence(gs: Seq[G]): DataFrame =
    GraphFixtures
      .edges(SparkTestSupport.spark, gs)
      .withColumn(
        "representativeWorkIds",
        F.array(F.concat(F.lit("work:"), F.col("researcherA"), F.lit("-"), F.col("researcherB")))
      )
      .withColumn("supportTable", F.lit("coauthor-edge-support"))

  private def windowsOf(gs: Seq[G]): DataFrame = {
    val spark = SparkTestSupport.spark
    import spark.implicits._
    gs.map(g => (g.window, g.start, g.end)).toDF(Windows.Label, Windows.Start, Windows.End)
  }

  private def runOn(gs: Seq[G], bs: Seq[Benchmark], settings: PathSettings): PathsJob.Output = {
    val spark = SparkTestSupport.spark
    val researchers = GraphFixtures.researchers(spark, gs)
    val edges = edgesWithEvidence(gs)
    val membership = ComponentsJob.run(researchers, edges, 20, 2, SparkTestSupport.ctx).membership
    PathsJob.run(
      researchers,
      edges,
      membership,
      windowsOf(gs),
      bs,
      settings,
      2,
      SparkTestSupport.ctx
    )
  }

  private lazy val out = runOn(Seq(g1, g2), benchmarks, PathSettings(4, 10, 3, 5L, 10, 0.9))

  private lazy val queries: Map[(String, String), Row] =
    out.queries
      .collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("benchmarkId")) -> r)
      .toMap

  private def q(w: String, b: String): Row = queries((w, b))
  private def status(w: String, b: String): String = q(w, b).getAs[String]("status")
  private def path(w: String, b: String): Seq[String] = q(w, b).getAs[Seq[String]]("path")

  test("ties: the lexicographically smallest shortest path, with the number of shortest paths") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(status("1001-1001", "tie") == "FOUND")
    assert(q("1001-1001", "tie").getAs[Int]("distance") == 2)
    assert(path("1001-1001", "tie") == Seq("p1", "p2", "p4"))
    assert(q("1001-1001", "tie").getAs[Long]("shortestPathCount") == 2L)
    assert(!q("1001-1001", "tie").getAs[Boolean]("shortestPathCountSaturated"))
    // From the other end the smallest is p4, p2, p1 (not the reverse of a fixed parent choice).
    assert(path("1001-1001", "tie-reverse") == Seq("p4", "p2", "p1"))
    assert(q("1001-1001", "tie-reverse").getAs[Long]("shortestPathCount") == 2L)
  }

  test("depth bound: a path of exactly max-depth hops is found, a longer one is not") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(status("1001-1001", "at-bound") == "FOUND")
    assert(path("1001-1001", "at-bound") == Seq("c1", "c2", "c3", "c4", "c5"))
    val beyond = q("1001-1001", "beyond-bound")
    assert(beyond.getAs[String]("status") == "DEPTH_BOUND_REACHED")
    assert(
      beyond.isNullAt(beyond.fieldIndex("distance")) && beyond.isNullAt(beyond.fieldIndex("path"))
    )
    assert(beyond.getAs[Int]("maxDepth") == 4)
    assert(beyond.getAs[String]("sourceComponentId") == beyond.getAs[String]("targetComponentId"))
  }

  test("unreachable pairs and endpoints outside the window") {
    SparkTestSupport.requireSparkRuntime(this)
    val u = q("1001-1001", "unreachable")
    assert(u.getAs[String]("status") == "UNREACHABLE" && u.isNullAt(u.fieldIndex("distance")))
    assert(u.getAs[String]("sourceComponentId") != u.getAs[String]("targetComponentId"))
    assert(status("1001-1001", "absent") == "ENDPOINT_NOT_IN_WINDOW")
    assert(
      q("1001-1001", "absent").isNullAt(q("1001-1001", "absent").fieldIndex("targetComponentId"))
    )
  }

  test("windows are independent graphs") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(path("1002-1002", "tie") == Seq("p1", "p4"))
    assert(q("1002-1002", "tie").getAs[Long]("shortestPathCount") == 1L)
    assert(status("1002-1002", "at-bound") == "UNREACHABLE")
    assert(queries.size == benchmarks.size * 2)
    assert(q("1002-1002", "tie").getAs[String]("queryId") == "path-query:1002-1002:tie")
  }

  test("hop evidence: one row per hop with the coauthor edge, its weight, and its works") {
    SparkTestSupport.requireSparkRuntime(this)
    val hops =
      out.hops.where("queryId = 'path-query:1001-1001:tie'").orderBy("hopIndex").collect().toSeq
    assert(
      hops.map(_.getAs[String]("hopId")) ==
        Seq("path-query:1001-1001:tie#0", "path-query:1001-1001:tie#1")
    )
    assert(
      hops.map(h => (h.getAs[String]("fromResearcherId"), h.getAs[String]("toResearcherId"))) ==
        Seq(("p1", "p2"), ("p2", "p4"))
    )
    assert(
      hops.map(_.getAs[String]("edgeId")) == Seq("edge:1001-1001:p1:p2", "edge:1001-1001:p2:p4")
    )
    assert(hops.map(_.getAs[Long]("jointPublicationCount")) == Seq(3L, 2L))
    assert(
      hops.map(_.getAs[Seq[String]]("representativeWorkIds")) == Seq(
        Seq("work:p1-p2"),
        Seq("work:p2-p4")
      )
    )
    // Reverse direction: hop endpoints follow the path, the edge keeps its canonical order.
    val rev =
      out.hops.where("queryId = 'path-query:1001-1001:tie-reverse'").orderBy("hopIndex").collect()
    assert(
      rev.head.getAs[String]("fromResearcherId") == "p4" && rev.head.getAs[String](
        "researcherA"
      ) == "p2"
    )
    // Every FOUND query has exactly `distance` hops; no other query has hops.
    val found = queries.values.filter(_.getAs[String]("status") == "FOUND")
    val hopCounts =
      out.hops.groupBy("queryId").count().collect().map(r => r.getString(0) -> r.getLong(1)).toMap
    assert(
      hopCounts == found
        .map(r => r.getAs[String]("queryId") -> r.getAs[Int]("distance").toLong)
        .toMap
    )
    assert(out.violations.count() == 0)
  }

  // Path-length estimates.
  private val cycle = Seq("x1", "x2", "x3", "x4", "x5", "x6")
  private def ring(xs: Seq[String]) = (xs :+ xs.head).sliding(2).map(p => (p(0), p(1), 1L)).toSeq
  private def line(xs: Seq[String]) = xs.sliding(2).map(p => (p(0), p(1), 1L)).toSeq

  private def estimates(gs: Seq[G], s: PathSettings): Map[String, Row] =
    runOn(gs, Seq.empty, s).estimates.collect().map(r => r.getAs[String]("componentId") -> r).toMap

  test("estimate on a 6-cycle from one sampled source: the exact mean 9/5, as for any source") {
    SparkTestSupport.requireSparkRuntime(this)
    val e = estimates(
      Seq(G("2001-2001", 2001, 2001, cycle, ring(cycle))),
      PathSettings(4, 10, 1, 5L, 10, 0.9)
    )
    val r = e("component:2001-2001:x1")
    assert(r.getAs[Long]("sampledSources") == 1L && !r.getAs[Boolean]("exact"))
    assert(r.getAs[Long]("reachablePairsObserved") == 5L && r.getAs[Long]("expectedPairs") == 5L)
    assert(math.abs(r.getAs[Double]("averagePathLength") - 1.8) < 1e-12)
    // Distances 1, 1, 2, 2, 3: 4 of 5 pairs (0.8) are within 2, so the 0.9 quantile is 3.
    assert(r.getAs[Int]("effectiveDiameter") == 3 && r.getAs[Int]("maxObservedDistance") == 3)
    assert(r.getAs[Double]("effectiveDiameterQuantile") == 0.9 && r.getAs[String]("seed") == "5")
  }

  test("estimate with every member sampled is exact: path P4 20/12, star K1,3 18/12") {
    SparkTestSupport.requireSparkRuntime(this)
    val p4 = Seq("y1", "y2", "y3", "y4")
    val star = Seq("s0", "s1", "s2", "s3")
    val p6 = Seq("z1", "z2", "z3", "z4", "z5", "z6")
    val e = estimates(
      Seq(
        G("2002-2002", 2002, 2002, p4, line(p4)),
        G("2003-2003", 2003, 2003, star, Seq(("s0", "s1", 1L), ("s0", "s2", 1L), ("s0", "s3", 1L))),
        G("2004-2004", 2004, 2004, p6 :+ "lonely", line(p6))
      ),
      PathSettings(4, 10, 10, 5L, 3, 0.5)
    )
    val path4 = e("component:2002-2002:y1")
    assert(path4.getAs[Boolean]("exact") && !path4.getAs[Boolean]("reachedDepthBound"))
    assert(math.abs(path4.getAs[Double]("averagePathLength") - 20.0 / 12.0) < 1e-12)
    // P4 pairs: 6 at 1, 4 at 2, 2 at 3: the 0.5 quantile is 1, the diameter 3 (equal to the bound).
    assert(
      path4.getAs[Int]("effectiveDiameter") == 1 && path4.getAs[Int]("maxObservedDistance") == 3
    )
    val st = e("component:2003-2003:s0")
    assert(
      st.getAs[Boolean]("exact") && math.abs(st.getAs[Double]("averagePathLength") - 1.5) < 1e-12
    )
    // P6 has diameter 5 > estimate max-depth 3: flagged, never exact, pairs beyond 3 hops missing.
    val path6 = e("component:2004-2004:z1")
    assert(path6.getAs[Boolean]("reachedDepthBound") && !path6.getAs[Boolean]("exact"))
    assert(path6.getAs[Long]("reachablePairsObserved") < path6.getAs[Long]("expectedPairs"))
    assert(path6.getAs[Int]("maxObservedDistance") == 3)
    // The isolated researcher has no estimate (component of size 1).
    assert(!e.contains("component:2004-2004:lonely") && e.size == 3)
  }

  test("estimate sampling follows the documented seeded SHA-256 rank") {
    SparkTestSupport.requireSparkRuntime(this)
    val p4 = Seq("y1", "y2", "y3", "y4")
    def hex(s: String) =
      MessageDigest
        .getInstance("SHA-256")
        .digest(s.getBytes(StandardCharsets.UTF_8))
        .map(b => "%02x".format(b & 0xff))
        .mkString
    // Mean distance from each vertex of P4: ends 2, inner 4/3.
    val fromSource = Map("y1" -> 2.0, "y2" -> 4.0 / 3, "y3" -> 4.0 / 3, "y4" -> 2.0)
    Seq(1L, 2L, 3L, 4L, 5L).foreach { seed =>
      val chosen = p4.minBy(v => (hex(s"$seed:2002-2002:$v"), v))
      val r = estimates(
        Seq(G("2002-2002", 2002, 2002, p4, line(p4))),
        PathSettings(4, 10, 1, seed, 10, 0.9)
      )(
        "component:2002-2002:y1"
      )
      assert(
        math.abs(r.getAs[Double]("averagePathLength") - fromSource(chosen)) < 1e-12,
        s"seed $seed"
      )
    }
  }

  test("long searches stay bounded: every pass cuts the plan even without a reliable checkpoint") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    // A 36-hop chain; the checkpoint interval exceeds the depth, so only the per-pass local
    // checkpoints cut the lineage (without them the plan triples per pass).
    val ids = (0 to 36).map(i => f"k$i%02d")
    val chainEdges =
      ids.sliding(2).map(p => ("9999-9999", p(0), p(1))).toSeq.toDF("window", "src", "dst")
    val found = graph.BoundedBfs
      .shortestPaths(
        chainEdges,
        Seq(("9999-9999", "q", "k00", "k36")).toDF("window", "queryId", "source", "target"),
        40,
        1000
      )
      .found
      .collect()
    assert(found.length == 1 && found.head.getAs[Int]("distance") == 36)
    assert(found.head.getAs[Seq[String]]("path") == ids)
    val hist = graph.BoundedBfs
      .distanceHistogram(chainEdges, Seq(("9999-9999", "k00")).toDF("window", "source"), 40, 1000)
    assert(hist.passes == 37 && hist.truncated.count() == 0)
    assert(hist.histogram.agg(F.sum("pairs")).head().getLong(0) == 36L)
  }

  // Benchmark file parsing (no Spark).
  private val r1 = ResearcherId.identity("p", "mention:a").toOption.get
  private val r2 = ResearcherId.identity("p", "mention:b").toOption.get
  private def line(id: String, s: String, t: String) =
    s"""{"benchmarkId": "$id", "sourceResearcherId": "$s", "targetResearcherId": "$t"}"""

  test("benchmark file: valid lines parse in order; blank lines are skipped") {
    val text = Seq(line("b1", r1, r2), "", line("b-2.x", r2, r1)).mkString("\n")
    assert(
      PathsJob.parseBenchmarks(text, 2) == Right(
        Vector(Benchmark("b1", r1, r2), Benchmark("b-2.x", r2, r1))
      )
    )
  }

  test(
    "benchmark file: malformed, duplicate, self, unknown-field, and over-cap input is rejected"
  ) {
    def errors(text: String, cap: Int = 10) =
      PathsJob.parseBenchmarks(text, cap).left.getOrElse(Vector.empty)
    assert(errors("{not json").exists(_.contains("not a JSON object")))
    assert(
      errors(Seq(line("b1", r1, r2), line("b1", r2, r1)).mkString("\n"))
        .exists(_.contains("duplicate"))
    )
    assert(errors(line("b1", r1, r1)).exists(_.contains("same researcher")))
    assert(errors(line("b1", r1, "not-an-id")).exists(_.contains("malformed targetResearcherId")))
    assert(errors(line("bad id", r1, r2)).exists(_.contains("malformed benchmarkId")))
    assert(
      errors(s"""{"benchmarkId": "b", "sourceResearcherId": "$r1"}""").exists(_.contains("fields"))
    )
    assert(
      errors(Seq(line("a", r1, r2), line("b", r2, r1)).mkString("\n"), 1)
        .exists(_.contains("exceed"))
    )
    assert(errors("\n\n").exists(_.contains("no pairs")))
  }
}
