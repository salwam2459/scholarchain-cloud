package scholarchain.sparkfixtures

import scholarchain.spark.jobs.CorenessJob
import scholarchain.sparkfixtures.FixtureGraph.{clique, Graph}

/**
 * Phase 6 gate: k-core (job 8) on hand-checkable graphs. Each graph is its own window and the
 * vertex IDs repeat across windows, so the windows must stay independent graphs. Coreness of v =
 * the largest k such that v lies in a subgraph where every vertex has degree >= k (weights
 * ignored).
 * {{{
 *   2040 path a-b-c-d             every vertex is in the 1-core, no 2-core exists: all 1.
 *                                 degrees 1 2 2 1
 *   2041 triangle a,b,c + d-c     the triangle is a 2-core (each degree 2 inside); d has degree 1:
 *                                 a,b,c 2, d 1. degrees 2 2 3 1
 *   2042 K5 a..e                  the whole clique is a 4-core: all 4, degree 4
 *   2043 K4 {a,b,c,d} + K4 {e,f,g,h} + bridge d-e
 *                                 each K4 is a 3-core; no 4-core (removing degree-3 vertices
 *                                 peels everything): all 3, also d and e (degree 4)
 *   2044 star a - b,c,d,e + z     the star is a 1-core but not a 2-core (leaves have degree 1, and
 *                                 without them a has degree 0): all 1, a degree 4. z isolated: 0
 * }}}
 */
class CorenessFixtureSpec extends SparkFixtureSuite {

  private def g(year: Int, vs: Seq[String], es: Seq[(String, String, Long)]) =
    Graph(s"$year-$year", year, year, vs, es)

  private val graphs = Seq(
    g(2040, Seq("a", "b", "c", "d"), Seq(("a", "b", 1L), ("b", "c", 7L), ("c", "d", 1L))),
    g(
      2041,
      Seq("a", "b", "c", "d"),
      clique(Seq("a", "b", "c"), 1L) :+ (("d", "c", 1L))
    ),
    g(2042, Seq("a", "b", "c", "d", "e"), clique(Seq("a", "b", "c", "d", "e"), 1L)),
    g(
      2043,
      Seq("a", "b", "c", "d", "e", "f", "g", "h"),
      clique(Seq("a", "b", "c", "d"), 1L) ++ clique(Seq("e", "f", "g", "h"), 1L) :+ (("d", "e", 1L))
    ),
    g(
      2044,
      Seq("a", "b", "c", "d", "e", "z"),
      Seq(("a", "b", 1L), ("c", "a", 1L), ("a", "d", 1L), ("e", "a", 1L))
    )
  )

  private lazy val out: CorenessJob.Output = {
    val spark = FixtureSpark.spark
    CorenessJob.run(
      FixtureGraph.researchers(spark, graphs),
      FixtureGraph.edges(spark, graphs),
      20,
      2,
      FixtureSpark.ctx
    )
  }

  private lazy val values: Map[(String, String), (Int, Int)] =
    FixtureGraph.byResearcher(out.coreness).map { case (k, r) =>
      k -> ((r.getAs[Int]("degree"), r.getAs[Int]("coreness")))
    }

  private def expect(year: Int, expected: Map[String, (Int, Int)]): Unit = {
    val w = s"$year-$year"
    assert(values.filter(_._1._1 == w).map { case ((_, v), x) => v -> x } == expected, w)
  }

  fixtureTest("path: coreness 1 everywhere (weights ignored)") {
    expect(2040, Map("a" -> ((1, 1)), "b" -> ((2, 1)), "c" -> ((2, 1)), "d" -> ((1, 1))))
  }

  fixtureTest("triangle plus pendant: triangle 2, pendant 1") {
    expect(2041, Map("a" -> ((2, 2)), "b" -> ((2, 2)), "c" -> ((3, 2)), "d" -> ((1, 1))))
  }

  fixtureTest("5-clique: coreness 4") {
    expect(2042, Seq("a", "b", "c", "d", "e").map(_ -> ((4, 4))).toMap)
  }

  fixtureTest("two 4-cliques joined by a bridge: coreness 3, including the degree-4 endpoints") {
    expect(
      2043,
      Seq("a", "b", "c", "f", "g", "h").map(_ -> ((3, 3))).toMap ++
        Map("d" -> ((4, 3)), "e" -> ((4, 3)))
    )
  }

  fixtureTest("star and isolated researcher: centre and leaves 1, isolated 0") {
    expect(
      2044,
      Map(
        "a" -> ((4, 1)),
        "b" -> ((1, 1)),
        "c" -> ((1, 1)),
        "d" -> ((1, 1)),
        "e" -> ((1, 1)),
        "z" -> ((0, 0))
      )
    )
    assert(out.coreness.count() == 4L + 4L + 5L + 8L + 6L, "one row per researcher and window")
    assert(out.violations.count() == 0L)
  }
}
