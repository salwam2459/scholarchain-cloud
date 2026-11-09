package scholarchain.sparkfixtures

import scholarchain.core.TimeWindow
import scholarchain.spark.SparkJobSettings
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.jobs.{BridgeJob, CommunitiesJob, ComponentsJob, CorenessJob, Reports}
import scholarchain.sparkfixtures.FixtureGraph.Graph

/**
 * Phase 6 gate: connected components on hand-checkable fixtures (job 4), and the per-window
 * largest-component fraction and singleton count of the run summary.
 *
 * Window 2010-2011, 11 researchers a..k, unit weights:
 * {{{
 *   a - b - c - d          path       component {a,b,c,d}  size 4  representative a
 *   e - f - g - e          triangle   component {e,f,g}    size 3  representative e
 *   h - i                  one edge   component {h,i}      size 2  representative h
 *   j, k                   isolated   two singletons       size 1 each
 * }}}
 * 5 components; largest fraction 4 / 11; 2 singleton researchers.
 *
 * Window 2012-2012 reuses the IDs a, b, k as an independent graph: one edge a - k, b isolated. So
 * components {a,k} (size 2, representative a) and {b}; fraction 2 / 3; 1 singleton. In 2010-2011 a
 * and k are in different components; the shared IDs must not connect the windows.
 */
class ComponentsFixtureSpec extends SparkFixtureSuite {

  private val g1 = Graph(
    "2010-2011",
    2010,
    2011,
    Seq("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k"),
    Seq(
      ("a", "b", 1L),
      ("c", "b", 1L),
      ("c", "d", 1L),
      ("e", "f", 1L),
      ("f", "g", 1L),
      ("g", "e", 1L),
      ("h", "i", 1L)
    )
  )
  private val g2 = Graph("2012-2012", 2012, 2012, Seq("a", "b", "k"), Seq(("k", "a", 1L)))
  private val graphs = Seq(g1, g2)

  final private class Run(
      val j4: ComponentsJob.Output,
      val summary: ujson.Value
  )

  private lazy val run: Run = {
    val spark = FixtureSpark.spark
    val ctx = FixtureSpark.ctx
    val v = FixtureGraph.researchers(spark, graphs)
    val e = FixtureGraph.edges(spark, graphs)
    val j4 = ComponentsJob.run(v, e, 20, 2, ctx)
    val j6 =
      CommunitiesJob.run(v, e, j4.membership, LabelPropagation.Params(50, 2, 11L, 0.5), 20, ctx)
    val j7 = BridgeJob.run(
      v,
      e,
      j6.membership,
      FixtureGraph.degrees(spark, graphs),
      SparkJobSettings.SupportedBridgeMeasure,
      ctx
    )
    val j8 = CorenessJob.run(v, e, 20, 2, ctx)
    val written = Map(
      "components" -> j4.components,
      "communities" -> j6.communities,
      "researcher-communities" -> j6.membership,
      "cross-community-edges" -> j6.crossEdges,
      "researcher-bridge-metrics" -> j7.metrics,
      "researcher-coreness" -> j8.coreness
    )
    val settings = FixtureSpark.settings(Vector(TimeWindow(2010, 2011), TimeWindow(2012, 2012)))
    val iterations = Reports.Iterations(
      j4.iterationsByWindow,
      j6.propagation,
      j6.refinementIterationsByWindow,
      j8.iterationsByWindow
    )
    new Run(j4, Reports.graphAnalytics(settings, written, iterations))
  }

  private def membership: Map[(String, String), (String, Long)] =
    FixtureGraph.byResearcher(run.j4.membership).map { case (k, row) =>
      k -> ((row.getAs[String]("componentId"), row.getAs[Long]("componentSize")))
    }

  fixtureTest("every researcher gets its component; isolated researchers are singletons") {
    val w = "2010-2011"
    def c(rep: String) = s"component:$w:$rep"
    val expected = Map(
      "a" -> ((c("a"), 4L)),
      "b" -> ((c("a"), 4L)),
      "c" -> ((c("a"), 4L)),
      "d" -> ((c("a"), 4L)),
      "e" -> ((c("e"), 3L)),
      "f" -> ((c("e"), 3L)),
      "g" -> ((c("e"), 3L)),
      "h" -> ((c("h"), 2L)),
      "i" -> ((c("h"), 2L)),
      "j" -> ((c("j"), 1L)),
      "k" -> ((c("k"), 1L))
    ).map { case (v, x) => (w, v) -> x }
    assert(membership.filter(_._1._1 == w) == expected)
  }

  fixtureTest("windows are independent graphs: shared IDs do not join components across windows") {
    val w = "2012-2012"
    assert(
      membership.filter(_._1._1 == w) == Map(
        (w, "a") -> ((s"component:$w:a", 2L)),
        (w, "k") -> ((s"component:$w:a", 2L)),
        (w, "b") -> ((s"component:$w:b", 1L))
      )
    )
    assert(membership(("2010-2011", "a"))._1 != membership(("2010-2011", "k"))._1)
  }

  fixtureTest("component table: one row per component with its size; no integrity violation") {
    val sizes = run.j4.components
      .collect()
      .map(x =>
        (x.getAs[String]("window"), x.getAs[String]("componentId")) -> x
          .getAs[Long]("componentSize")
      )
      .toMap
    assert(
      sizes == Map(
        ("2010-2011", "component:2010-2011:a") -> 4L,
        ("2010-2011", "component:2010-2011:e") -> 3L,
        ("2010-2011", "component:2010-2011:h") -> 2L,
        ("2010-2011", "component:2010-2011:j") -> 1L,
        ("2010-2011", "component:2010-2011:k") -> 1L,
        ("2012-2012", "component:2012-2012:a") -> 2L,
        ("2012-2012", "component:2012-2012:b") -> 1L
      )
    )
    assert(run.j4.violations.count() == 0L)
  }

  fixtureTest("summary: largest-component fraction and singleton count per window") {
    val c1 = run.summary("perWindow")("2010-2011")("components")
    assert(c1("researchers").num == 11.0)
    assert(c1("componentCount").num == 5.0)
    assert(c1("largestComponentSize").num == 4.0)
    assert(close(c1("largestComponentFraction").num, 4.0 / 11.0))
    assert(c1("singletonResearchers").num == 2.0)
    val c2 = run.summary("perWindow")("2012-2012")("components")
    assert(c2("researchers").num == 3.0)
    assert(close(c2("largestComponentFraction").num, 2.0 / 3.0))
    assert(c2("singletonResearchers").num == 1.0)
  }
}
