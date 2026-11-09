package scholarchain.sparkfixtures

import org.apache.spark.sql.Row
import scholarchain.spark.PathSettings
import scholarchain.spark.jobs.{ComponentsJob, PathsJob}
import scholarchain.spark.jobs.PathsJob.Benchmark
import scholarchain.sparkfixtures.FixtureGraph.Graph

/**
 * Phase 6 gate: path queries (job 5) on hand-checkable fixtures. Depth bound `maxDepth` = 4.
 *
 * Window 2030-2030 (W1), unit weights except s-a (weight 5):
 * {{{
 *   diamond:  s - a - t,  s - b - t           component {a,b,s,t}
 *   chain:    p0 - p1 - p2 - p3 - p4 - p5     component {p0..p5}
 *   z isolated
 * }}}
 * Window 2031-2031 (W2): s - a (weight 2), s - b; t, the chain, and z are not researchers there.
 *
 * Benchmarks (every benchmark is a query in every window), expected by hand:
 * {{{
 *   diamond   s -> t   W1 FOUND 2, paths [s,a,t] and [s,b,t]: 2 shortest, smallest [s,a,t]
 *                      W2 ENDPOINT_NOT_IN_WINDOW (t)
 *   reverse   t -> s   W1 FOUND 2, [t,a,s] (smaller than [t,b,s]), 2 shortest
 *   across    a -> b   W1 FOUND 2, [a,s,b] and [a,t,b]: 2 shortest, smallest [a,s,b]
 *                      W2 FOUND 2, only [a,s,b]: 1 shortest
 *   exact     p0 -> p4 W1 FOUND 4 = the bound exactly, [p0,p1,p2,p3,p4], 1 shortest
 *   exceeded  p0 -> p5 W1 DEPTH_BOUND_REACHED (5 hops > 4, same component), no path
 *   apart     s -> p0  W1 UNREACHABLE (different components)
 *   lonely    z -> s   W1 UNREACHABLE (z is a singleton component)
 *   ghost     s -> x   ENDPOINT_NOT_IN_WINDOW in both (x is nobody)
 * }}}
 * Every query with an endpoint outside W2 (t, p0, p4, p5, z, x) is ENDPOINT_NOT_IN_WINDOW in W2.
 *
 * Path-length estimate (sample size 10 >= every component, depth bound 10, quantile 0.9):
 *   - chain P6: unordered distance counts d1 5, d2 4, d3 3, d4 2, d5 1 (15 pairs, sum 35). Over
 *     ordered pairs: 30 pairs, sum 70, mean 7/3. Cumulative 5, 9, 12, 14, 15 of 15: the first d
 *     with at least 0.9 is 4 (14/15). Max distance 5. Exact (every member sampled).
 *   - W1 diamond C4: d1 4 pairs, d2 2 (s-t, a-b): ordered 12 pairs, sum 16, mean 4/3; 4/6 < 0.9 at
 *     d1, so effective diameter 2; max 2.
 *   - W2 star {s; a, b}: d1 2, d2 1 (a-b): ordered 6 pairs, sum 8, mean 4/3; effective 2; max 2.
 *   - z (size 1) gets no estimate.
 */
class PathsFixtureSpec extends SparkFixtureSuite {

  private val W1 = "2030-2030"
  private val W2 = "2031-2031"
  private val g1 = Graph(
    W1,
    2030,
    2030,
    Seq("s", "a", "b", "t", "p0", "p1", "p2", "p3", "p4", "p5", "z"),
    Seq(
      ("s", "a", 5L),
      ("s", "b", 1L),
      ("a", "t", 1L),
      ("b", "t", 1L),
      ("p0", "p1", 1L),
      ("p1", "p2", 1L),
      ("p2", "p3", 1L),
      ("p3", "p4", 1L),
      ("p4", "p5", 1L)
    )
  )
  private val g2 = Graph(W2, 2031, 2031, Seq("s", "a", "b"), Seq(("s", "a", 2L), ("s", "b", 1L)))
  private val graphs = Seq(g1, g2)

  private val benchmarks = Seq(
    Benchmark("diamond", "s", "t"),
    Benchmark("reverse", "t", "s"),
    Benchmark("across", "a", "b"),
    Benchmark("exact", "p0", "p4"),
    Benchmark("exceeded", "p0", "p5"),
    Benchmark("apart", "s", "p0"),
    Benchmark("lonely", "z", "s"),
    Benchmark("ghost", "s", "x")
  )

  private lazy val out: PathsJob.Output = {
    val spark = FixtureSpark.spark
    val ctx = FixtureSpark.ctx
    val v = FixtureGraph.researchers(spark, graphs)
    val e = FixtureGraph.edges(spark, graphs)
    val j4 = ComponentsJob.run(v, e, 20, 2, ctx)
    PathsJob.run(
      v,
      e,
      j4.membership,
      FixtureGraph.windows(spark, graphs),
      benchmarks,
      PathSettings(4, 10, 10, 3L, 10, 0.9),
      2,
      ctx
    )
  }

  private lazy val queries: Map[(String, String), Row] =
    out.queries
      .collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("benchmarkId")) -> r)
      .toMap

  private def found(w: String, id: String, d: Int, path: Seq[String], count: Long): Unit = {
    val q = queries((w, id))
    assert(q.getAs[String]("status") == PathsJob.Found, s"$w $id")
    assert(q.getAs[Int]("distance") == d, s"$w $id")
    assert(q.getAs[Seq[String]]("path") == path, s"$w $id")
    assert(q.getAs[Long]("shortestPathCount") == count, s"$w $id")
    assert(!q.getAs[Boolean]("shortestPathCountSaturated"))
  }

  private def status(w: String, id: String): String = queries((w, id)).getAs[String]("status")

  fixtureTest("shortest distance, path count, and the deterministic lexicographic tie-break") {
    found(W1, "diamond", 2, Seq("s", "a", "t"), 2)
    found(W1, "reverse", 2, Seq("t", "a", "s"), 2)
    found(W1, "across", 2, Seq("a", "s", "b"), 2)
    found(W2, "across", 2, Seq("a", "s", "b"), 1)
    assert(queries.size == benchmarks.size * 2)
    assert(
      queries((W1, "diamond")).getAs[String]("queryId") == s"path-query:$W1:diamond"
    )
  }

  fixtureTest("depth bound: exactly max-depth hops is found, one hop more is not") {
    found(W1, "exact", 4, Seq("p0", "p1", "p2", "p3", "p4"), 1)
    val q = queries((W1, "exceeded"))
    assert(q.getAs[String]("status") == PathsJob.DepthBoundReached)
    assert(q.isNullAt(q.fieldIndex("distance")) && q.isNullAt(q.fieldIndex("path")))
    assert(q.getAs[Int]("maxDepth") == 4)
  }

  fixtureTest("unreachable pairs and endpoints that are not researchers of the window") {
    assert(status(W1, "apart") == PathsJob.Unreachable)
    assert(status(W1, "lonely") == PathsJob.Unreachable)
    assert(status(W1, "ghost") == PathsJob.EndpointNotInWindow)
    Seq("diamond", "reverse", "exact", "exceeded", "apart", "lonely", "ghost").foreach { id =>
      assert(status(W2, id) == PathsJob.EndpointNotInWindow, s"$W2 $id")
    }
    assert(out.violations.count() == 0L)
  }

  fixtureTest("hop evidence: one row per hop with the coauthor edge, its weight, and its works") {
    val hops = out.hops
      .where(s"queryId = 'path-query:$W1:diamond'")
      .collect()
      .sortBy(_.getAs[Int]("hopIndex"))
    assert(hops.length == 2)
    val h0 = hops(0)
    assert(h0.getAs[String]("hopId") == s"path-query:$W1:diamond#0")
    assert(h0.getAs[String]("fromResearcherId") == "s" && h0.getAs[String]("toResearcherId") == "a")
    assert(h0.getAs[String]("researcherA") == "a" && h0.getAs[String]("researcherB") == "s")
    assert(h0.getAs[String]("edgeId") == FixtureGraph.edgeId(W1, "a", "s"))
    assert(h0.getAs[Long]("jointPublicationCount") == 5L)
    assert(h0.getAs[Seq[String]]("representativeWorkIds") == Seq(s"work:$W1:a+s"))
    assert(h0.getAs[String]("supportTable") == "coauthor-edge-support")
    val h1 = hops(1)
    assert(h1.getAs[String]("fromResearcherId") == "a" && h1.getAs[String]("toResearcherId") == "t")
    assert(h1.getAs[String]("edgeId") == FixtureGraph.edgeId(W1, "a", "t"))
    assert(h1.getAs[Long]("jointPublicationCount") == 1L)
    val exactHops = out.hops.where(s"queryId = 'path-query:$W1:exact'").count()
    assert(exactHops == 4L)
    val w2Hops = out.hops.where(s"queryId = 'path-query:$W2:across'").collect()
    assert(w2Hops.map(_.getAs[Long]("jointPublicationCount")).toSet == Set(2L, 1L), "W2 weights")
    assert(out.hops.count() == 2L + 2L + 2L + 4L + 2L, "hops of the five FOUND queries")
  }

  fixtureTest("path-length estimate equals the exact answer on fully sampled components") {
    val est = out.estimates
      .collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("componentId")) -> r)
      .toMap
    assert(
      est.keySet == Set(
        (W1, s"component:$W1:p0"),
        (W1, s"component:$W1:a"),
        (W2, s"component:$W2:a")
      ),
      "no estimate for the singleton z"
    )
    def check(k: (String, String), pairs: Long, mean: Double, eff: Int, max: Int): Unit = {
      val r = est(k)
      assert(r.getAs[Boolean]("exact"), s"$k")
      assert(!r.getAs[Boolean]("reachedDepthBound"), s"$k")
      assert(r.getAs[Long]("reachablePairsObserved") == pairs, s"$k")
      assert(r.getAs[Long]("expectedPairs") == pairs, s"$k")
      assert(close(r.getAs[Double]("averagePathLength"), mean), s"$k mean")
      assert(r.getAs[Int]("effectiveDiameter") == eff, s"$k effective")
      assert(r.getAs[Int]("maxObservedDistance") == max, s"$k max")
    }
    check((W1, s"component:$W1:p0"), 30L, 7.0 / 3.0, 4, 5)
    check((W1, s"component:$W1:a"), 12L, 4.0 / 3.0, 2, 2)
    check((W2, s"component:$W2:a"), 6L, 4.0 / 3.0, 2, 2)
  }
}
