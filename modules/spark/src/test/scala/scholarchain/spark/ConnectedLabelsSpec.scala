package scholarchain.spark

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.graph.ConnectedLabels

/** Minimum-label connected components on hand-checkable graphs. Needs the Spark runtime. */
class ConnectedLabelsSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private def labels(edges: Seq[(String, String)], maxIterations: Int = 20, interval: Int = 2) = {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val out = ConnectedLabels.compute(edges.toDF("src", "dst"), maxIterations, interval)
    (out.labels.as[(String, String)].collect().toMap, out.iterations)
  }

  test("a chain and a separate pair: every vertex takes its component's smallest ID") {
    // a - b - c - d (chain, diameter 3) and x - y.
    val (l, iterations) = labels(Seq("b" -> "a", "c" -> "b", "c" -> "d", "y" -> "x"))
    assert(l == Map("a" -> "a", "b" -> "a", "c" -> "a", "d" -> "a", "x" -> "x", "y" -> "x"))
    // d needs three steps to see "a", plus one iteration that confirms no change.
    assert(iterations == 4)
  }

  test("a triangle with a self loop and duplicate edges is one component") {
    val (l, _) = labels(Seq("p" -> "q", "q" -> "r", "r" -> "p", "p" -> "p", "q" -> "p"))
    assert(l == Map("p" -> "p", "q" -> "p", "r" -> "p"))
  }

  test("checkpointing every iteration gives the same labels") {
    val (l, _) = labels(Seq("b" -> "a", "c" -> "b", "c" -> "d"), interval = 1)
    assert(l.values.toSet == Set("a"))
  }

  test("not converging within the iteration bound is an error, not a partial result") {
    SparkTestSupport.requireSparkRuntime(this)
    val e = intercept[IllegalStateException](labels(Seq("b" -> "a", "c" -> "b", "c" -> "d"), 2))
    assert(e.getMessage.contains("did not converge within 2 iterations"))
  }

  test("no edges: no labels") {
    val (l, iterations) = labels(Seq.empty)
    assert(l.isEmpty && iterations == 1)
  }
}
