package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import Fixtures.ok

/**
 * Feature tests for the canonical metric value form (evidence-item-v2 `value`). Expected strings
 * are written out by hand; the long expansion of 0.1 is the exact value of the Double nearest 0.1
 * (`Decimal(0.1)` in Python gives the same digits).
 */
class MetricValueSpec extends AnyFunSuite {

  test("Long values are written as java.lang.Long.toString") {
    assert(MetricValue.ofLong(0L) == "0")
    assert(MetricValue.ofLong(3L) == "3")
    assert(MetricValue.ofLong(Long.MaxValue) == "9223372036854775807")
    assert(MetricValue.ofLong(Long.MinValue) == "-9223372036854775808")
    assert(MetricValue.ofInt(2) == "2")
  }

  test("Double values are the exact decimal of the binary value, plain, no trailing zeros") {
    assert(ok(MetricValue.ofDouble(0.0)) == "0")
    assert(ok(MetricValue.ofDouble(-0.0)) == "0")
    assert(ok(MetricValue.ofDouble(3.0)) == "3")
    assert(ok(MetricValue.ofDouble(2.5)) == "2.5")
    assert(ok(MetricValue.ofDouble(-0.25)) == "-0.25")
    assert(ok(MetricValue.ofDouble(1e20)) == "100000000000000000000")
    assert(
      ok(MetricValue.ofDouble(0.1)) == "0.1000000000000000055511151231257827021181583404541015625"
    )
    assert(MetricValue.ofDouble(Double.NaN).isLeft)
    assert(MetricValue.ofDouble(Double.PositiveInfinity).isLeft)
    assert(MetricValue.ofDouble(Double.NegativeInfinity).isLeft)
  }

  test("a Long and a Double with the same integral value have the same form") {
    assert(ok(MetricValue.ofDouble(42.0)) == MetricValue.ofLong(42L))
  }

  test("MaxLength is the length of the longest canonical Double") {
    val smallest = ok(MetricValue.ofDouble(-Double.MinPositiveValue))
    assert(smallest.length == MetricValue.MaxLength)
    assert(ok(MetricValue.ofDouble(-Double.MaxValue)).length < MetricValue.MaxLength)
    assert(MetricValue.isCanonicalDouble(smallest))
    assert(!MetricValue.isCanonical(smallest + "1"))
  }

  test("grammar: one spelling per number") {
    Vector("0", "3", "-3", "2.5", "-0.25", "0.001", "10").foreach(s =>
      assert(MetricValue.isCanonical(s), s)
    )
    Vector(
      "",
      "-0",
      "+3",
      "03",
      "3.",
      "3.0",
      "2.50",
      ".5",
      "-.5",
      "1e3",
      "1E3",
      " 3",
      "3 ",
      "0x10",
      "NaN",
      "Infinity",
      "1,000",
      "٣", // ARABIC-INDIC DIGIT THREE
      null
    ).foreach(s => assert(!MetricValue.isCanonical(s), String.valueOf(s)))
  }

  test("counts: non-negative integers that fit in a Long") {
    assert(MetricValue.isCanonicalCount("0"))
    assert(MetricValue.isCanonicalCount("9223372036854775807"))
    assert(!MetricValue.isCanonicalCount("9223372036854775808"))
    assert(!MetricValue.isCanonicalCount("-1"))
    assert(!MetricValue.isCanonicalCount("1.5"))
  }

  test("doubles: only the canonical form of a finite Double is accepted") {
    assert(MetricValue.isCanonicalDouble("2.5"))
    assert(MetricValue.isCanonicalDouble("3"))
    assert(
      MetricValue.isCanonicalDouble("0.1000000000000000055511151231257827021181583404541015625")
    )
    assert(!MetricValue.isCanonicalDouble("0.1")) // not the exact value of any Double
    assert(!MetricValue.isCanonicalDouble("9" * 400)) // beyond Double range
  }

  test("every finite Double round-trips through its canonical form exactly") {
    val samples = Vector(
      0.1,
      1.0 / 3.0,
      2.0 / 3.0,
      123456.789,
      -7.25,
      Double.MinPositiveValue,
      java.lang.Double.MIN_NORMAL,
      Double.MaxValue,
      math.Pi
    )
    samples.foreach { d =>
      val s = ok(MetricValue.ofDouble(d))
      assert(MetricValue.isCanonicalDouble(s), s)
      assert(new java.math.BigDecimal(s).doubleValue == d, s)
      assert(MetricValue.parse(s).map(_.compareTo(new java.math.BigDecimal(d))) == Some(0), s)
    }
  }

  test("isCanonicalFor follows the metric's kind") {
    assert(MetricValue.isCanonicalFor(CollaborationMetric.PublicationCount, "4"))
    assert(!MetricValue.isCanonicalFor(CollaborationMetric.PublicationCount, "4.5"))
    assert(MetricValue.isCanonicalFor(CollaborationMetric.WeightedDegree, "4.5"))
    assert(MetricValue.isCanonicalFor(CollaborationMetric.WeightedDegree, "4"))
    assert(MetricValue.isCanonicalFor(CollaborationMetric.BridgeScore, "-0.5"))
    assert(!MetricValue.isCanonicalFor(CollaborationMetric.CommunitySize, "-1"))
  }
}
