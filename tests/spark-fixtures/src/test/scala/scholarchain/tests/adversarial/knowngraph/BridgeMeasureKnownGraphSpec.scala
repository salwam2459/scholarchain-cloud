package scholarchain.tests.adversarial.knowngraph

import org.apache.spark.sql.DataFrame
import scholarchain.spark.SparkJobSettings
import scholarchain.spark.jobs.BridgeJob
import scholarchain.sparkfixtures.{EdgeRow, FixtureGraph, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureGraph.Graph

/** A hand-assigned community of one researcher (the job 6 membership columns job 7 reads). */
final case class HandCommunityRow(window: String, researcherId: String, communityId: String)

/**
 * Phase 11, category 8 (bridge known graphs), test-engineer.
 *
 * Requirement R-BRIDGE (job 7 scaladoc): for researcher i with distinct coauthors N(i), k_i =
 * |N(i)|; `crossCommunityDegree` = coauthors outside c(i); P_i = 1 - sum_s (k_is / k_i)^2, null for
 * k_i = 0; `distinctCommunitiesConnected` = |{c(i)} union c(N(i))|. Job 7 is fed hand-assigned
 * communities here, so every value is fixed by hand and independent of the seeded label
 * propagation of job 6 (the existing fixtures go through job 6). Graph-theoretic bridges and
 * articulation points are not a production output; the cases below pin how the community-relative
 * bridge measures behave on the structures those terms describe.
 * {{{
 *   2160 cycle c1..c6, one community K      every vertex k 2, cross 0, P 0, connected 1
 *        (a cycle has no bridge edge: nothing crosses)
 *   2161 star h - l1, l2, l3, l4; communities h, l1 in S1; l2 S2; l3 S3; l4 S4
 *        h:  k 4, cross 3, P = 1 - 4 (1/4)^2 = 0.75, connected 4
 *        l1: k 1, cross 0, P 0, connected 1;  l2, l3, l4: k 1, cross 1, P 0, connected 2
 *   2162 articulation x between triangles {a, b, x} and {x, d, e}; a, b, x in A; d, e in D;
 *        z isolated in Z
 *        x: k 4, cross 2, P = 1 - (1/2)^2 - (1/2)^2 = 0.5, connected 2
 *        a, b: k 2, cross 0, P 0, connected 1;  d, e: k 2 (each other and x), cross 1, P 0.5,
 *        connected 2;  z: k 0, cross 0, P null, connected 1
 * }}}
 */
class BridgeMeasureKnownGraphSpec extends SparkFixtureSuite {

  private def g(year: Int, vs: Seq[String], es: Seq[(String, String, Long)]) =
    Graph(s"$year-$year", year, year, vs, es)

  private val graphs = Seq(
    g(2160, (1 to 6).map(i => s"c$i"), (1 to 6).map(i => (s"c$i", s"c${i % 6 + 1}", 1L))),
    g(
      2161,
      Seq("h", "l1", "l2", "l3", "l4"),
      Seq(("h", "l1", 1L), ("h", "l2", 3L), ("h", "l3", 1L), ("h", "l4", 1L))
    ),
    g(
      2162,
      Seq("a", "b", "x", "d", "e", "z"),
      Seq(
        ("a", "b", 1L),
        ("a", "x", 1L),
        ("b", "x", 1L),
        ("x", "d", 1L),
        ("x", "e", 1L),
        ("d", "e", 1L)
      )
    )
  )

  private val communities: Seq[HandCommunityRow] =
    (1 to 6).map(i => HandCommunityRow("2160-2160", s"c$i", "K")) ++
      Seq("h" -> "S1", "l1" -> "S1", "l2" -> "S2", "l3" -> "S3", "l4" -> "S4").map { case (v, c) =>
        HandCommunityRow("2161-2161", v, c)
      } ++
      Seq("a" -> "A", "b" -> "A", "x" -> "A", "d" -> "D", "e" -> "D", "z" -> "Z").map {
        case (v, c) => HandCommunityRow("2162-2162", v, c)
      }

  private def runWith(edges: DataFrame): BridgeJob.Output = {
    val spark = FixtureSpark.spark
    import spark.implicits._
    BridgeJob.run(
      FixtureGraph.researchers(spark, graphs),
      edges,
      communities.toDF(),
      FixtureGraph.degrees(spark, graphs),
      SparkJobSettings.SupportedBridgeMeasure,
      FixtureSpark.ctx
    )
  }

  private lazy val out = runWith(FixtureGraph.edges(FixtureSpark.spark, graphs))

  /** (k, cross, P or None, connected) per (window, researcher). */
  private lazy val values: Map[(String, String), (Long, Long, Option[Double], Long)] =
    FixtureGraph.byResearcher(out.metrics).map { case (k, r) =>
      val p = r.fieldIndex("participationCoefficient")
      k -> (
        (
          r.getAs[Long]("degree"),
          r.getAs[Long]("crossCommunityDegree"),
          if (r.isNullAt(p)) None else Some(r.getDouble(p)),
          r.getAs[Long]("distinctCommunitiesConnected")
        )
      )
    }

  private def expect(year: Int, expected: Map[String, (Long, Long, Option[Double], Long)]): Unit = {
    val w = s"$year-$year"
    val got = values.filter(_._1._1 == w).map { case ((_, v), x) => v -> x }
    assert(got.keySet == expected.keySet, w)
    expected.foreach { case (v, (k, cross, p, conn)) =>
      val (gk, gc, gp, gconn) = got(v)
      assert((gk, gc, gconn) == ((k, cross, conn)), s"$w $v")
      assert(gp.isDefined == p.isDefined, s"$w $v participation defined")
      p.foreach(e => assert(close(gp.get, e), s"$w $v participation ${gp.get} != $e"))
    }
  }

  fixtureTest("R-BRIDGE: a cycle inside one community has no cross-community coauthor") {
    expect(2160, (1 to 6).map(i => s"c$i" -> ((2L, 0L, Some(0.0), 1L))).toMap)
  }

  fixtureTest("R-BRIDGE: a star centre spanning four communities, measures by hand") {
    expect(
      2161,
      Map(
        "h" -> ((4L, 3L, Some(0.75), 4L)),
        "l1" -> ((1L, 0L, Some(0.0), 1L)),
        "l2" -> ((1L, 1L, Some(0.0), 2L)),
        "l3" -> ((1L, 1L, Some(0.0), 2L)),
        "l4" -> ((1L, 1L, Some(0.0), 2L))
      )
    )
  }

  fixtureTest("R-BRIDGE: an articulation researcher between two triangles, and an isolated one") {
    expect(
      2162,
      Map(
        "x" -> ((4L, 2L, Some(0.5), 2L)),
        "a" -> ((2L, 0L, Some(0.0), 1L)),
        "b" -> ((2L, 0L, Some(0.0), 1L)),
        "d" -> ((2L, 1L, Some(0.5), 2L)),
        "e" -> ((2L, 1L, Some(0.5), 2L)),
        "z" -> ((0L, 0L, None, 1L))
      )
    )
    val comm = FixtureGraph.byResearcher(out.metrics).map { case (k, r) =>
      k -> r.getAs[String]("communityId")
    }
    assert(comm(("2162-2162", "x")) == "A" && comm(("2162-2162", "z")) == "Z")
    assert(out.violations.count() == 0L, "k_i equals the distinct coauthor count everywhere")
  }

  /**
   * A duplicated c1-c2 row (a canonical job 2 table never has one) would count c2 twice in k_c1.
   * Job 7 counts edge rows, so the duplicate must surface as BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS
   * for both endpoints (k 3 against 2 distinct coauthors), never pass silently.
   */
  fixtureTest("R-BRIDGE: a duplicated edge row is reported as a degree mismatch, not hidden") {
    val spark = FixtureSpark.spark
    import spark.implicits._
    val dup = EdgeRow(
      "2160-2160",
      2160,
      2160,
      "edge:2160-2160:c1:c2",
      "c1",
      "c2",
      1L,
      2160,
      2160,
      Seq("work:dup"),
      "coauthor-edge-support"
    )
    val run = runWith(FixtureGraph.edges(spark, graphs).union(Seq(dup).toDF()))
    val v = run.violations
      .collect()
      .map(r => (r.getAs[String]("code"), r.getAs[String]("subjectId")))
      .toSet
    assert(
      v == Set(
        ("BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS", "c1"),
        ("BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS", "c2")
      )
    )
  }
}
