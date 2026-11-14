package scholarchain.tests.adversarial.knowngraph

import org.apache.spark.sql.Row
import scholarchain.core.{CoauthorEdgeId, MatchOutcome, TimeWindow}
import scholarchain.spark.PathSettings
import scholarchain.spark.jobs.{ComponentsJob, PathsJob}
import scholarchain.spark.jobs.PathsJob.Benchmark
import scholarchain.sparkfixtures.{FixtureCollab, FixtureGraph, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureCollab.{Decision, Work}
import scholarchain.sparkfixtures.FixtureGraph.Graph

/**
 * Phase 11, category 8 (bounded shortest path known graphs), test-engineer.
 *
 * Requirement R-PATH (job 5 and `BoundedBfs` scaladoc): FOUND carries the exact shortest distance,
 * the exact number of shortest paths, and the lexicographically smallest shortest path; a path
 * longer than `max-depth` inside one component is DEPTH_BOUND_REACHED; different components are
 * UNREACHABLE; every hop of a found path is evidence naming the real job 2 coauthor edge (core
 * `CoauthorEdgeId`), its weight, and its works. Existing fixtures cover a diamond tie (2 paths) and
 * hand-named edge IDs; these cases add many-way ties and edge IDs from the real job 2 chain.
 *
 * Window 2170-2170, the 3 x 3 grid g<r><c> (r, c in 0..2; unit edges between horizontal and
 * vertical neighbours, 12 edges):
 * {{{
 *   corner  g00 -> g22   distance 4, C(4,2) = 6 shortest paths, smallest [g00,g01,g02,g12,g22]
 *   anti    g02 -> g20   distance 4, 6 paths, smallest [g02,g01,g00,g10,g20]
 *   centre  g11 -> g00   distance 2, 2 paths ([g11,g01,g00] < [g11,g10,g00])
 *   apart   g00 -> q     UNREACHABLE (q, r form their own component)
 * }}}
 * With max-depth 3 instead of 4: corner and anti are DEPTH_BOUND_REACHED, centre is unchanged.
 *
 * Path-length estimate on the grid (sample 10 >= 9 members, so exact): unordered pairs by Manhattan
 * distance d1 12, d2 14, d3 8, d4 2 (36 pairs, sum 72); ordered: 72 pairs, mean 2.0; cumulative 12,
 * 26, 34 of 36 -> the first d with >= 0.9 is 3; max 4.
 */
class PathTiesEvidenceSpec extends SparkFixtureSuite {

  private val GW = "2170-2170"
  private def cell(r: Int, c: Int) = s"g$r$c"
  private val gridEdges: Seq[(String, String, Long)] =
    (for { r <- 0 to 2; c <- 0 to 1 } yield (cell(r, c), cell(r, c + 1), 1L)) ++
      (for { r <- 0 to 1; c <- 0 to 2 } yield (cell(r, c), cell(r + 1, c), 1L))
  private val grid = Graph(
    GW,
    2170,
    2170,
    (for { r <- 0 to 2; c <- 0 to 2 } yield cell(r, c)) ++ Seq("q", "r"),
    gridEdges :+ (("q", "r", 1L))
  )

  private val gridBench = Seq(
    Benchmark("corner", "g00", "g22"),
    Benchmark("anti", "g02", "g20"),
    Benchmark("centre", "g11", "g00"),
    Benchmark("apart", "g00", "q")
  )

  private def gridRun(maxDepth: Int): PathsJob.Output = {
    val spark = FixtureSpark.spark
    val v = FixtureGraph.researchers(spark, Seq(grid))
    val e = FixtureGraph.edges(spark, Seq(grid))
    val j4 = ComponentsJob.run(v, e, 20, 2, FixtureSpark.ctx)
    PathsJob.run(
      v,
      e,
      j4.membership,
      FixtureGraph.windows(spark, Seq(grid)),
      gridBench,
      PathSettings(maxDepth, 10, 10, 3L, 10, 0.9),
      2,
      FixtureSpark.ctx
    )
  }

  private lazy val depth4 = gridRun(4)
  private lazy val depth3 = gridRun(3)

  private def queries(o: PathsJob.Output): Map[String, Row] =
    o.queries.collect().map(r => r.getAs[String]("benchmarkId") -> r).toMap

  private def found(q: Row, d: Int, path: Seq[String], count: Long): Unit = {
    val id = q.getAs[String]("benchmarkId")
    assert(q.getAs[String]("status") == PathsJob.Found, id)
    assert(q.getAs[Int]("distance") == d, id)
    assert(q.getAs[Long]("shortestPathCount") == count, id)
    assert(q.getAs[Seq[String]]("path") == path, id)
    assert(!q.getAs[Boolean]("shortestPathCountSaturated"), id)
  }

  fixtureTest("R-PATH: six-way ties on a grid: exact count and the lexicographic smallest path") {
    val q = queries(depth4)
    found(q("corner"), 4, Seq("g00", "g01", "g02", "g12", "g22"), 6L)
    found(q("anti"), 4, Seq("g02", "g01", "g00", "g10", "g20"), 6L)
    found(q("centre"), 2, Seq("g11", "g01", "g00"), 2L)
    assert(q("apart").getAs[String]("status") == PathsJob.Unreachable)
    assert(depth4.hops.count() == 4L + 4L + 2L, "one hop row per hop of each FOUND path")
    assert(depth4.violations.count() == 0L)
  }

  fixtureTest("R-PATH: a tighter depth bound turns the 4-hop ties into DEPTH_BOUND_REACHED") {
    val q = queries(depth3)
    Seq("corner", "anti").foreach { id =>
      val r = q(id)
      assert(r.getAs[String]("status") == PathsJob.DepthBoundReached, id)
      assert(r.isNullAt(r.fieldIndex("distance")) && r.isNullAt(r.fieldIndex("path")), id)
      assert(r.getAs[Int]("maxDepth") == 3, id)
    }
    found(q("centre"), 2, Seq("g11", "g01", "g00"), 2L)
    assert(q("apart").getAs[String]("status") == PathsJob.Unreachable)
    assert(depth3.hops.count() == 2L, "no evidence for a path that was not found")
  }

  fixtureTest("R-PATH: grid path-length estimate equals the hand-computed exact value") {
    val est = depth4.estimates
      .collect()
      .map(r => r.getAs[String]("componentId") -> r)
      .toMap
    assert(est.keySet == Set(s"component:$GW:g00", s"component:$GW:q"))
    val g = est(s"component:$GW:g00")
    assert(g.getAs[Boolean]("exact") && !g.getAs[Boolean]("reachedDepthBound"))
    assert(g.getAs[Long]("reachablePairsObserved") == 72L)
    assert(close(g.getAs[Double]("averagePathLength"), 2.0))
    assert(g.getAs[Int]("effectiveDiameter") == 3)
    assert(g.getAs[Int]("maxObservedDistance") == 4)
    val qr = est(s"component:$GW:q")
    assert(qr.getAs[Long]("reachablePairsObserved") == 2L)
    assert(close(qr.getAs[Double]("averagePathLength"), 1.0))
  }

  /**
   * Window 2171-2171 through the real chain (identity, jobs 1, 2, 4, 5). Works: wp1 (s1, x1), wp2
   * (x2, t1), wp3 (s2, x3), wp4 (s3, y1), wp5 (y2, t2); ACCEPTED s1~s2~s3, x1~x2~x3, y1~y2, t1~t2.
   * Researchers S, X, Y, T. Edges S-X 2 (wp1, wp3), X-T 1 (wp2), S-Y 1 (wp4), Y-T 1 (wp5). Query S
   * -> T: distance 2, 2 shortest paths; the path is [S, min(X, Y), T] by the tie-break rule. Each
   * hop names the job 2 edge: core CoauthorEdgeId of the canonical pair, the window, and the
   * coauthor policy; its joint count and representative works are the job 2 values.
   */
  fixtureTest("R-PATH: hop evidence names the job 2 edges (core edge IDs, weights, works)") {
    val spark = FixtureSpark.spark
    val acc = MatchOutcome.Accepted.wire
    val works = Seq(
      Work("wp1", 2171, Seq("m:s1" -> "Sol", "m:x1" -> "Xan")),
      Work("wp2", 2171, Seq("m:x2" -> "Xan", "m:t1" -> "Tam")),
      Work("wp3", 2171, Seq("m:s2" -> "Sol", "m:x3" -> "Xan")),
      Work("wp4", 2171, Seq("m:s3" -> "Sol", "m:y1" -> "Yul")),
      Work("wp5", 2171, Seq("m:y2" -> "Yul", "m:t2" -> "Tam"))
    )
    val decisions = Seq(
      Decision("m:s1", "m:s2", acc),
      Decision("m:s2", "m:s3", acc),
      Decision("m:x1", "m:x2", acc),
      Decision("m:x2", "m:x3", acc),
      Decision("m:y1", "m:y2", acc),
      Decision("m:t1", "m:t2", acc)
    )
    val window = TimeWindow(2171, 2171)
    val chain = FixtureCollab.run(spark, works, decisions, Vector(window), 2, 2)
    val S = FixtureCollab.researcherOf("m:s1")
    val X = FixtureCollab.researcherOf("m:x1")
    val Y = FixtureCollab.researcherOf("m:y1")
    val T = FixtureCollab.researcherOf("m:t1")
    val j4 = ComponentsJob.run(chain.vertices, chain.j2.edges, 20, 2, FixtureSpark.ctx)
    val out = PathsJob.run(
      chain.vertices,
      chain.j2.edges,
      j4.membership,
      chain.windows,
      Seq(Benchmark("s-t", S, T)),
      PathSettings(4, 10, 10, 3L, 10, 0.9),
      2,
      FixtureSpark.ctx
    )
    val mid = Seq(X, Y).min
    val q = out.queries.collect()
    assert(q.length == 1)
    found(q.head, 2, Seq(S, mid, T), 2L)
    def edgeId(a: String, b: String) =
      CoauthorEdgeId
        .of(Seq(a, b).min, Seq(a, b).max, window, FixtureSpark.CoauthorPolicy)
        .toOption
        .get
    val hops = out.hops.collect().sortBy(_.getAs[Int]("hopIndex"))
    assert(hops.length == 2)
    val expected = Seq((S, mid), (mid, T))
    val works2 = Map(
      Set(S, X) -> ((2L, Seq("wp1", "wp3"))),
      Set(X, T) -> ((1L, Seq("wp2"))),
      Set(S, Y) -> ((1L, Seq("wp4"))),
      Set(Y, T) -> ((1L, Seq("wp5")))
    )
    hops.zip(expected).zipWithIndex.foreach { case ((h, (from, to)), i) =>
      assert(h.getAs[String]("hopId") == s"path-query:2171-2171:s-t#$i")
      assert(h.getAs[String]("fromResearcherId") == from && h.getAs[String]("toResearcherId") == to)
      assert(h.getAs[String]("edgeId") == edgeId(from, to), s"hop $i edge ID")
      val (n, ws) = works2(Set(from, to))
      assert(h.getAs[Long]("jointPublicationCount") == n, s"hop $i weight")
      assert(h.getAs[Seq[String]]("representativeWorkIds") == ws, s"hop $i works")
      assert(h.getAs[String]("supportTable") == "coauthor-edge-support")
    }
    val edgeIds = chain.j2.edges.collect().map(_.getAs[String]("edgeId")).toSet
    assert(hops.forall(h => edgeIds.contains(h.getAs[String]("edgeId"))), "every hop edge exists")
    assert(out.violations.count() == 0L)
  }
}
