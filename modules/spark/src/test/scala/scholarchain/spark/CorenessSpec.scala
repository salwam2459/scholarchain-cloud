package scholarchain.spark

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.GraphFixtures.G
import scholarchain.spark.graph.Coreness
import scholarchain.spark.jobs.CorenessJob

/**
 * Job 8: k-core coreness on small known graphs, each in its own window (the windows also show that
 * window graphs are independent, since vertex IDs repeat across them). Needs the Spark runtime.
 */
class CorenessSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val k4a = Seq("a1", "a2", "a3", "a4")
  private val k4b = Seq("b1", "b2", "b3", "b4")
  private val k5 = Seq("v1", "v2", "v3", "v4", "v5")

  private val graphs = Seq(
    // Path v1 - v2 - v3 - v4: every vertex has coreness 1.
    G(
      "1001-1001",
      1001,
      1001,
      Seq("v1", "v2", "v3", "v4"),
      Seq(("v1", "v2", 1L), ("v2", "v3", 1L), ("v3", "v4", 1L))
    ),
    // Triangle v1 v2 v3 plus pendant v4 on v1: triangle 2, pendant 1.
    G(
      "1002-1002",
      1002,
      1002,
      Seq("v1", "v2", "v3", "v4"),
      GraphFixtures.clique(Seq("v1", "v2", "v3"), 1L) :+ (("v1", "v4", 1L))
    ),
    // 5-clique: 4 everywhere.
    G("1003-1003", 1003, 1003, k5, GraphFixtures.clique(k5, 1L)),
    // Two 4-cliques joined by the bridge a1-b1: 3 everywhere (the bridge adds no core).
    G(
      "1004-1004",
      1004,
      1004,
      k4a ++ k4b,
      GraphFixtures.clique(k4a, 1L) ++ GraphFixtures.clique(k4b, 1L) :+ (("a1", "b1", 1L))
    ),
    // Star centre c with leaves l1..l3, and an isolated researcher z: 1 and 0.
    G(
      "1005-1005",
      1005,
      1005,
      Seq("c", "l1", "l2", "l3", "z"),
      Seq(("c", "l1", 1L), ("c", "l2", 1L), ("c", "l3", 1L))
    )
  )

  private lazy val out: CorenessJob.Output = {
    val spark = SparkTestSupport.spark
    CorenessJob.run(
      GraphFixtures.researchers(spark, graphs),
      GraphFixtures.edges(spark, graphs),
      20,
      2,
      SparkTestSupport.ctx
    )
  }

  private lazy val rows = GraphFixtures.byResearcher(out.coreness)
  private def core(w: String, v: String): (Int, Int) =
    (rows((w, v)).getAs[Int]("coreness"), rows((w, v)).getAs[Int]("degree"))

  test("path: coreness 1 everywhere") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(Seq("v1", "v2", "v3", "v4").map(v => core("1001-1001", v)._1) == Seq(1, 1, 1, 1))
  }

  test(
    "triangle plus pendant: 2 on the triangle (including the degree-3 vertex), 1 on the pendant"
  ) {
    SparkTestSupport.requireSparkRuntime(this)
    assert(core("1002-1002", "v1") == ((2, 3)))
    assert(core("1002-1002", "v2") == ((2, 2)) && core("1002-1002", "v3") == ((2, 2)))
    assert(core("1002-1002", "v4") == ((1, 1)))
  }

  test("5-clique: coreness 4") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(k5.map(v => core("1003-1003", v)) == k5.map(_ => (4, 4)))
  }

  test("two 4-cliques joined by a bridge: coreness 3, also on the degree-4 bridge endpoints") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(core("1004-1004", "a1") == ((3, 4)) && core("1004-1004", "b1") == ((3, 4)))
    (k4a.tail ++ k4b.tail).foreach(v => assert(core("1004-1004", v) == ((3, 3)), v))
  }

  test("star and isolated researcher: leaves and centre 1, isolated 0; one row per researcher") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(core("1005-1005", "c") == ((1, 3)))
    Seq("l1", "l2", "l3").foreach(v => assert(core("1005-1005", v) == ((1, 1))))
    assert(core("1005-1005", "z") == ((0, 0)))
    assert(out.coreness.count() == graphs.map(_.vertices.size).sum)
    assert(out.violations.count() == 0)
  }

  test("iterations per window: a clique is final at its degrees, others need one update") {
    SparkTestSupport.requireSparkRuntime(this)
    // Path: degrees 1,2,2,1 -> 1,1,1,1 in pass 1; pass 2 confirms. The 5-clique: pass 1 only.
    // Star: centre 3 -> 1 in pass 1. Bridged 4-cliques: a1, b1 4 -> 3 in pass 1.
    // Triangle plus pendant: v1 3 -> 2 in pass 1; pass 2 confirms.
    assert(
      out.iterationsByWindow == Map(
        "1001-1001" -> 2,
        "1002-1002" -> 2,
        "1003-1003" -> 1,
        "1004-1004" -> 2,
        "1005-1005" -> 2
      )
    )
  }

  test("h-index expression on known lists") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val lists =
      Seq(Seq(3, 3, 1), Seq(5), Seq.empty[Int], Seq(1, 1, 1, 1), Seq(4, 4, 4, 4, 4), Seq(0, 0))
    val h = lists.toDF("v").select(Coreness.hIndex($"v")).as[Int].collect().toSeq
    assert(h == Seq(2, 1, 0, 1, 4, 0))
  }

  test("not converging within the bound is an error, not a partial result") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val path = Seq(("w", "1", "2"), ("w", "2", "3"), ("w", "3", "4")).toDF("window", "src", "dst")
    val e = intercept[IllegalStateException](Coreness.compute(path, 1, 1))
    assert(e.getMessage.contains("did not converge within 1 iterations"))
  }
}
