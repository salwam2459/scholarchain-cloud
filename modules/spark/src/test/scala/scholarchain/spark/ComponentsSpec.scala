package scholarchain.spark

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.GraphFixtures.G
import scholarchain.spark.graph.ConnectedLabels
import scholarchain.spark.jobs.ComponentsJob

/**
 * Job 4 on hand-checkable window graphs: multiple components, singletons, window independence,
 * per-window iteration counts, and the component table. Needs the Spark runtime.
 */
class ComponentsSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  // 2001-2002: chain a-b-c, pair d-e, singletons f and s.
  // 2003-2004: the same IDs, other edges: a-d, c-d (component {a, c, d}), b singleton.
  private val w1 = G(
    "2001-2002",
    2001,
    2002,
    Seq("a", "b", "c", "d", "e", "f", "s"),
    Seq(("b", "a", 1L), ("b", "c", 2L), ("d", "e", 1L))
  )
  private val w2 =
    G("2003-2004", 2003, 2004, Seq("a", "b", "c", "d"), Seq(("a", "d", 1L), ("d", "c", 1L)))

  private lazy val out: ComponentsJob.Output = {
    val spark = SparkTestSupport.spark
    ComponentsJob.run(
      GraphFixtures.researchers(spark, Seq(w1, w2)),
      GraphFixtures.edges(spark, Seq(w1, w2)),
      20,
      2,
      SparkTestSupport.ctx
    )
  }

  test("every researcher gets its component; singletons are components of size 1") {
    SparkTestSupport.requireSparkRuntime(this)
    val rows = GraphFixtures.byResearcher(out.membership)
    def comp(w: String, r: String) =
      (rows((w, r)).getAs[String]("componentId"), rows((w, r)).getAs[Long]("componentSize"))
    Seq("a", "b", "c").foreach(r => assert(comp("2001-2002", r) == ("component:2001-2002:a", 3L)))
    Seq("d", "e").foreach(r => assert(comp("2001-2002", r) == ("component:2001-2002:d", 2L)))
    assert(comp("2001-2002", "f") == ("component:2001-2002:f", 1L))
    assert(comp("2001-2002", "s") == ("component:2001-2002:s", 1L))
    assert(rows.size == 11)
  }

  test("windows are independent graphs") {
    SparkTestSupport.requireSparkRuntime(this)
    val rows = GraphFixtures.byResearcher(out.membership)
    Seq("a", "c", "d").foreach { r =>
      assert(rows(("2003-2004", r)).getAs[String]("componentId") == "component:2003-2004:a")
    }
    assert(rows(("2003-2004", "b")).getAs[Long]("componentSize") == 1L)
    assert(rows(("2003-2004", "a")).getAs[Int](Windows.Start) == 2003)
  }

  test("component table: sizes, largest fraction, and singleton count per window") {
    SparkTestSupport.requireSparkRuntime(this)
    val c = out.components
      .collect()
      .map(r =>
        (r.getAs[String]("window"), r.getAs[String]("componentId")) -> r
          .getAs[Long]("componentSize")
      )
      .toMap
    val w1Sizes = c.collect { case (("2001-2002", _), n) => n }.toSeq.sorted
    assert(w1Sizes == Seq(1L, 1L, 2L, 3L))
    // Largest component fraction 3/7, two singleton researchers.
    assert(w1Sizes.max.toDouble / w1Sizes.sum == 3.0 / 7.0)
    assert(w1Sizes.count(_ == 1L) == 2)
    assert(c.collect { case (("2003-2004", _), n) => n }.toSeq.sorted == Seq(1L, 3L))
    assert(out.violations.count() == 0)
  }

  test("iterations per window: diameter + 1 (the confirming iteration)") {
    SparkTestSupport.requireSparkRuntime(this)
    // Chain a-b-c has diameter 2 in both windows: 3 iterations each.
    assert(out.iterationsByWindow == Map("2001-2002" -> 3, "2003-2004" -> 3))
  }

  test("a window converging earlier keeps its count while a longer one continues") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val edges =
      Seq(("x", "1", "2"), ("y", "1", "2"), ("y", "2", "3"), ("y", "3", "4"), ("y", "4", "5"))
        .toDF("window", "src", "dst")
    val r = ConnectedLabels.computeByWindow(edges, 20, 1)
    assert(r.iterationsByWindow == Map("x" -> 2, "y" -> 5) && r.iterations == 5)
    assert(
      r.labels.where("window = 'y'").select("label").distinct().as[String].collect().toSeq == Seq(
        "1"
      )
    )
  }

  test(
    "an edge endpoint that is not a researcher of the window is reported, not dropped silently"
  ) {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    val g = G("2001-2002", 2001, 2002, Seq("a"), Seq(("a", "z", 1L)))
    val o = ComponentsJob.run(
      GraphFixtures.researchers(spark, Seq(g)),
      GraphFixtures.edges(spark, Seq(g)),
      20,
      2,
      SparkTestSupport.ctx
    )
    assert(
      o.violations.select("code").collect().map(_.getString(0)).toSeq == Seq(
        "COMPONENT_VERTEX_NOT_RESEARCHER"
      )
    )
  }
}
