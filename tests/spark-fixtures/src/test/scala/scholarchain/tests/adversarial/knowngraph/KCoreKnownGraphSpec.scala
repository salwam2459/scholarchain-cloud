package scholarchain.tests.adversarial.knowngraph

import scholarchain.spark.jobs.CorenessJob
import scholarchain.sparkfixtures.{EdgeRow, FixtureGraph, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureGraph.{clique, Graph}

/**
 * Phase 11, category 8 (k-core known graphs), test-engineer.
 *
 * Requirement R-KCORE (job 8 and `Coreness` scaladoc): coreness(v) is the largest k such that v
 * lies in a subgraph where every vertex has degree >= k; weights, duplicate rows, reversed rows,
 * and self loops do not count; an isolated researcher has coreness 0. Existing fixtures cover a
 * path, triangle plus pendant, K5, two K4 joined by a bridge, and a star. New graphs, each its own
 * window, values by hand as (degree, coreness):
 * {{{
 *   2150 K4 {a,b,c,d} with the path d - p1 - p2 - p3 attached at d
 *        a, b, c (3, 3); d (4, 3); p1 (2, 1); p2 (2, 1); p3 (1, 1)
 *        (the tail is a tree, so no 2-core reaches it; the K4 is the 3-core)
 *   2151 K4 {a,b,c,d}, x adjacent to a and b, and x - y
 *        a, b (4, 3); c, d (3, 3); x (3, 2); y (1, 1)
 *        (K4 + x is a 2-core: x keeps 2 neighbours; in the 3-core x has only 2, so it is peeled;
 *        degree 3 is not coreness 3)
 *   2152 cycle c1 .. c6                  every vertex (2, 2) (a cycle is a 2-core, not a 3-core)
 *   2153 complete bipartite K3,3 {a1,a2,a3} x {b1,b2,b3}
 *        every vertex (3, 3) (a 3-core with no triangle at all)
 *   2154 triangle a, b, c given as hostile rows: a-b twice, b-a reversed, a self loop c-c, b-c and
 *        a-c with weight 9; z isolated
 *        a, b, c (2, 2); z (0, 0) (no row inflates the degree or the coreness)
 * }}}
 */
class KCoreKnownGraphSpec extends SparkFixtureSuite {

  private def g(year: Int, vs: Seq[String], es: Seq[(String, String, Long)]) =
    Graph(s"$year-$year", year, year, vs, es)

  private val k4 = clique(Seq("a", "b", "c", "d"), 1L)
  private val cycle = (1 to 6).map(i => (s"c$i", s"c${i % 6 + 1}", 1L))
  private val bipartite =
    for { a <- Seq("a1", "a2", "a3"); b <- Seq("b1", "b2", "b3") } yield (a, b, 1L)

  private val graphs = Seq(
    g(
      2150,
      Seq("a", "b", "c", "d", "p1", "p2", "p3"),
      k4 ++ Seq(("d", "p1", 1L), ("p1", "p2", 1L), ("p2", "p3", 1L))
    ),
    g(
      2151,
      Seq("a", "b", "c", "d", "x", "y"),
      k4 ++ Seq(("x", "a", 1L), ("b", "x", 1L), ("x", "y", 1L))
    ),
    g(2152, (1 to 6).map(i => s"c$i"), cycle),
    g(2153, Seq("a1", "a2", "a3", "b1", "b2", "b3"), bipartite)
  )

  /** 2154: rows a canonical job 2 table would never contain, built directly. */
  private val hostileWindow = "2154-2154"
  private def row(a: String, b: String, w: Long) = EdgeRow(
    hostileWindow,
    2154,
    2154,
    s"edge:$hostileWindow:$a:$b",
    a,
    b,
    w,
    2154,
    2154,
    Seq(s"work:$a+$b"),
    "coauthor-edge-support"
  )
  private val hostileEdges = Seq(
    row("a", "b", 1L),
    row("a", "b", 1L),
    row("b", "a", 1L),
    row("c", "c", 1L),
    row("b", "c", 9L),
    row("a", "c", 9L)
  )

  private lazy val out: CorenessJob.Output = {
    val spark = FixtureSpark.spark
    import spark.implicits._
    val hostileGraph = g(2154, Seq("a", "b", "c", "z"), Seq.empty)
    val v = FixtureGraph.researchers(spark, graphs :+ hostileGraph)
    val e = FixtureGraph.edges(spark, graphs).union(hostileEdges.toDF())
    CorenessJob.run(v, e, 20, 2, FixtureSpark.ctx)
  }

  private lazy val values: Map[(String, String), (Int, Int)] =
    FixtureGraph.byResearcher(out.coreness).map { case (k, r) =>
      k -> ((r.getAs[Int]("degree"), r.getAs[Int]("coreness")))
    }

  private def expect(year: Int, expected: Map[String, (Int, Int)]): Unit = {
    val w = s"$year-$year"
    assert(values.filter(_._1._1 == w).map { case ((_, v), x) => v -> x } == expected, w)
  }

  fixtureTest("R-KCORE: a K4 with a path tail: the K4 is the 3-core, the tail stays at 1") {
    expect(
      2150,
      Map(
        "a" -> ((3, 3)),
        "b" -> ((3, 3)),
        "c" -> ((3, 3)),
        "d" -> ((4, 3)),
        "p1" -> ((2, 1)),
        "p2" -> ((2, 1)),
        "p3" -> ((1, 1))
      )
    )
  }

  fixtureTest("R-KCORE: a degree-3 vertex hanging on two K4 vertices has coreness 2, not 3") {
    expect(
      2151,
      Map(
        "a" -> ((4, 3)),
        "b" -> ((4, 3)),
        "c" -> ((3, 3)),
        "d" -> ((3, 3)),
        "x" -> ((3, 2)),
        "y" -> ((1, 1))
      )
    )
  }

  fixtureTest("R-KCORE: a 6-cycle is a 2-core; K3,3 is a 3-core without any triangle") {
    expect(2152, (1 to 6).map(i => s"c$i" -> ((2, 2))).toMap)
    expect(2153, Seq("a1", "a2", "a3", "b1", "b2", "b3").map(_ -> ((3, 3))).toMap)
  }

  fixtureTest("R-KCORE: duplicate, reversed, self-loop, and heavy rows do not inflate coreness") {
    expect(2154, Map("a" -> ((2, 2)), "b" -> ((2, 2)), "c" -> ((2, 2)), "z" -> ((0, 0))))
    assert(out.coreness.count() == 7L + 6L + 6L + 6L + 4L, "one row per researcher and window")
    assert(out.violations.count() == 0L)
  }
}
