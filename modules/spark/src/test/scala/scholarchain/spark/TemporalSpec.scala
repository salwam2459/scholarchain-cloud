package scholarchain.spark

import org.apache.spark.sql.Row
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.jobs.TemporalJob

/**
 * Job 9 on a two-window fixture with hand-written per-window tables.
 *
 * {{{
 *   2001-2002: researchers r1 r2 r3 r4; components {r1 r2 r3} {r4}; communities {r1 r2} {r3} {r4}
 *   2003-2004: researchers r1 r2 r3 r5; components {r1 r2} {r3 r5};  communities {r1 r2} {r3 r5}
 * }}}
 * Continuing researchers S = {r1, r2, r3}. Component overlap: r1 and r2 keep {r1, r2} of {r1, r2,
 * r3}: 2/3; r3 keeps {r3} of {r1, r2, r3}: 1/3. Community overlap restricted to S: r1 and r2 {r1,
 * r2} in both: 1; r3 {r3} in both: 1 (r5 is new and does not count).
 */
class TemporalSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val a = "2001-2002"
  private val b = "2003-2004"

  private lazy val rows: Map[String, Row] = {
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val windows =
      Seq((a, 2001, 2002), (b, 2003, 2004)).toDF(Windows.Label, Windows.Start, Windows.End)
    val members = Seq(
      // window, researcher, component, componentSize, community, communitySize
      (a, "r1", "component:a:r1", 3L, "community:a:r1", 2L),
      (a, "r2", "component:a:r1", 3L, "community:a:r1", 2L),
      (a, "r3", "component:a:r1", 3L, "community:a:r3", 1L),
      (a, "r4", "component:a:r4", 1L, "community:a:r4", 1L),
      (b, "r1", "component:b:r1", 2L, "community:b:r1", 2L),
      (b, "r2", "component:b:r1", 2L, "community:b:r1", 2L),
      (b, "r3", "component:b:r3", 2L, "community:b:r3", 2L),
      (b, "r5", "component:b:r3", 2L, "community:b:r3", 2L)
    )
    val researchers = members.map(m => (m._1, m._2)).toDF(Windows.Label, "researcherId")
    val components = members
      .map(m => (m._1, m._2, m._3, m._4))
      .toDF(Windows.Label, "researcherId", "componentId", "componentSize")
    val communities = members
      .map(m => (m._1, m._2, m._5, m._6))
      .toDF(Windows.Label, "researcherId", "communityId", "communitySize")
    val stats = Seq(
      // window, researcher, P, C, A, M
      (a, "r1", 2L, 2L, 1.5, 2L),
      (a, "r2", 1L, 1L, 1.0, 1L),
      (a, "r3", 1L, 1L, 1.0, 1L),
      (a, "r4", 1L, 0L, 0.0, 0L),
      (b, "r1", 3L, 1L, 2.0, 3L),
      (b, "r2", 1L, 1L, 1.0, 1L),
      (b, "r3", 1L, 1L, 1.0, 1L),
      (b, "r5", 1L, 1L, 1.0, 1L)
    ).toDF(
      Windows.Label,
      "researcherId",
      "publicationCount",
      "distinctCoauthorCount",
      "averageCoauthorsPerPaper",
      "maximumCoauthorsOnOnePaper"
    )
    val bridges = Seq(
      // window, researcher, cross-community degree, participation coefficient, communities connected
      (a, "r1", 1L, Some(0.5), 2L),
      (a, "r2", 0L, Some(0.0), 1L),
      (a, "r3", 1L, Some(0.0), 2L),
      (a, "r4", 0L, None, 1L),
      (b, "r1", 0L, Some(0.0), 1L),
      (b, "r2", 0L, Some(0.0), 1L),
      (b, "r3", 0L, Some(0.0), 1L),
      (b, "r5", 0L, Some(0.0), 1L)
    ).toDF(
      Windows.Label,
      "researcherId",
      "crossCommunityDegree",
      "participationCoefficient",
      "distinctCommunitiesConnected"
    )
    TemporalJob
      .run(
        researchers,
        stats,
        components,
        communities,
        bridges,
        windows,
        Vector(WindowComparison(a, b)),
        SparkTestSupport.ctx
      )
      .collect()
      .map(r => r.getAs[String]("researcherId") -> r)
      .toMap
  }

  test("one row per researcher of either window, partitioned by the later window") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(rows.keySet == Set("r1", "r2", "r3", "r4", "r5"))
    assert(rows.values.forall(_.getAs[String](Windows.Label) == b))
    assert(rows.values.forall(_.getAs[String]("fromWindow") == a))
    assert(rows.values.forall(_.getAs[String]("comparisonId") == s"$a>$b"))
    assert(rows("r1").getAs[Int]("fromWindowStartYear") == 2001)
    assert(rows("r1").getAs[Int](Windows.Start) == 2003)
    assert(Seq("r1", "r2", "r3").forall(r => rows(r).getAs[String]("presence") == "BOTH"))
    assert(rows("r4").getAs[String]("presence") == "FROM_ONLY")
    assert(rows("r5").getAs[String]("presence") == "TO_ONLY")
  }

  test("breadth and team-size deltas are to minus from") {
    SparkTestSupport.requireSparkRuntime(this)
    val r1 = rows("r1")
    assert(
      r1.getAs[Long]("distinctCoauthorCountFrom") == 2L && r1.getAs[Long](
        "distinctCoauthorCountTo"
      ) == 1L
    )
    assert(r1.getAs[Long]("distinctCoauthorCountDelta") == -1L)
    assert(r1.getAs[Long]("publicationCountDelta") == 1L)
    assert(r1.getAs[Double]("averageCoauthorsPerPaperDelta") == 0.5)
    assert(r1.getAs[Long]("maximumCoauthorsOnOnePaperDelta") == 1L)
    assert(r1.getAs[Long]("componentSizeDelta") == -1L)
  }

  test("bridge deltas; null where a side is missing or the measure is undefined") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(rows("r1").getAs[Long]("crossCommunityDegreeDelta") == -1L)
    assert(rows("r1").getAs[Double]("participationCoefficientDelta") == -0.5)
    assert(rows("r1").getAs[Long]("distinctCommunitiesConnectedDelta") == -1L)
    val r4 = rows("r4")
    Seq("distinctCoauthorCountDelta", "participationCoefficientDelta", "participationCoefficientTo")
      .foreach(c => assert(r4.isNullAt(r4.fieldIndex(c)), c))
    assert(r4.isNullAt(r4.fieldIndex("participationCoefficientFrom")))
    val r5 = rows("r5")
    assert(r5.isNullAt(r5.fieldIndex("distinctCoauthorCountFrom")))
    assert(r5.getAs[Long]("distinctCoauthorCountTo") == 1L)
  }

  test("membership change by the documented overlap rule, never by matching IDs") {
    SparkTestSupport.requireSparkRuntime(this)
    def j(r: String, c: String) = rows(r).getAs[Double](c)
    assert(math.abs(j("r1", "componentOverlapJaccard") - 2.0 / 3) < 1e-12)
    assert(math.abs(j("r2", "componentOverlapJaccard") - 2.0 / 3) < 1e-12)
    assert(math.abs(j("r3", "componentOverlapJaccard") - 1.0 / 3) < 1e-12)
    assert(j("r1", "communityOverlapJaccard") == 1.0 && j("r3", "communityOverlapJaccard") == 1.0)
    assert(rows("r1").getAs[String]("componentIdFrom") == "component:a:r1")
    assert(rows("r1").getAs[String]("componentIdTo") == "component:b:r1")
    Seq("r4", "r5").foreach { r =>
      assert(rows(r).isNullAt(rows(r).fieldIndex("componentOverlapJaccard")), r)
      assert(rows(r).isNullAt(rows(r).fieldIndex("communityOverlapJaccard")), r)
    }
  }
}
