package scholarchain.spark

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.jobs.CollaborationPipeline

/**
 * Upstream run-identity rule of the pipeline (pure; no Spark runtime, runs on every OS): an empty
 * Hadoop export fails closed, a zero-row ER decision table is valid, and non-empty tables must
 * carry exactly their report's run ID.
 */
class UpstreamRunIdsSpec extends AnyFunSuite {

  private val h = SparkTestSupport.runId('1')
  private val er = SparkTestSupport.runId('2')
  private val other = SparkTestSupport.runId('9')

  private def check(hadoop: Vector[String], decisions: Vector[String]): Unit =
    CollaborationPipeline.checkUpstreamRunIds("s3://export-root", hadoop, h, decisions, er)

  test("a zero-row ER decision table is valid input") {
    check(Vector(h), Vector.empty)
  }

  test("matching run IDs pass") {
    check(Vector(h), Vector(er))
  }

  test("an export with no valid record fails closed with a message naming the condition") {
    val e = intercept[IllegalStateException](check(Vector.empty, Vector(er)))
    assert(e.getMessage.contains("s3://export-root holds no valid record in any table"))
    assert(e.getMessage.contains("empty Hadoop export fails closed"))
    assert(!e.getMessage.contains("manifest says"))
    // Also when the decision table is empty too: the export condition is the one reported.
    val e2 = intercept[IllegalStateException](check(Vector.empty, Vector.empty))
    assert(e2.getMessage.contains("empty Hadoop export fails closed"))
  }

  test("non-empty tables still must carry exactly their report's run ID") {
    val e1 = intercept[IllegalStateException](check(Vector(other), Vector(er)))
    assert(e1.getMessage.contains("manifest says"))
    val e2 = intercept[IllegalStateException](check(Vector(h, other).sorted, Vector(er)))
    assert(e2.getMessage.contains("manifest says"))
    val e3 = intercept[IllegalStateException](check(Vector(h), Vector(other)))
    assert(e3.getMessage.contains("ER summary says"))
    val e4 = intercept[IllegalStateException](check(Vector(h), Vector(er, other).sorted))
    assert(e4.getMessage.contains("ER summary says"))
  }
}
