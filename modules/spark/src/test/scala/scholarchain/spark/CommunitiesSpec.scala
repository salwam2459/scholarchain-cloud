package scholarchain.spark

import org.apache.spark.sql.Row
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.GraphFixtures.G
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.jobs.{BridgeJob, CommunitiesJob, ComponentsJob}

/**
 * Jobs 6 and 7 on hand-checkable window graphs: community assignment on clear community structure,
 * a tie case, determinism under a fixed seed, the oscillation that the partial update prevents,
 * cross-community edges, and cross-community degree, participation coefficient, and distinct
 * communities connected computed by hand. Needs the Spark runtime.
 */
class CommunitiesSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val a = Seq("a1", "a2", "a3", "a4")
  private val b = Seq("b1", "b2", "b3", "b4")

  // Two 4-cliques (weight 3) joined by one bridge a1-b1 (weight 1), and an isolated researcher z.
  // A label can cross the bridge only through a1 or b1, where one internal neighbour (3) always
  // outscores the bridge (1), so the communities are exactly the two cliques on every seed.
  private val cliques = G(
    "2001-2002",
    2001,
    2002,
    a ++ b :+ "z",
    GraphFixtures.clique(a, 3L) ++ GraphFixtures.clique(b, 3L) :+ (("a1", "b1", 1L))
  )

  // Tie case: triangles {p1, p2, p3} and {q1, q2, q3} (weight 2), and x tied to p1 and q1
  // (weight 1 each). x scores both triangle labels 1, so the seeded tie-break decides its side.
  private val p = Seq("p1", "p2", "p3")
  private val q = Seq("q1", "q2", "q3")
  private val tie = G(
    "2003-2004",
    2003,
    2004,
    p ++ q :+ "x",
    GraphFixtures.clique(p, 2L) ++ GraphFixtures.clique(q, 2L) ++ Seq(
      ("x", "p1", 1L),
      ("x", "q1", 1L)
    )
  )

  // One edge: a perfect two-vertex tie.
  private val pair = G("2005-2006", 2005, 2006, Seq("m", "n"), Seq(("m", "n", 1L)))

  private val graphs = Seq(cliques, tie, pair)
  private val params = LabelPropagation.Params(50, 2, 11L, 0.5)

  final private class Run(
      val communities: CommunitiesJob.Output,
      val bridges: BridgeJob.Output
  )

  private def runWith(pr: LabelPropagation.Params): Run = {
    val spark = SparkTestSupport.spark
    val researchers = GraphFixtures.researchers(spark, graphs)
    val edges = GraphFixtures.edges(spark, graphs)
    val components = ComponentsJob.run(researchers, edges, 20, 2, SparkTestSupport.ctx)
    val c =
      CommunitiesJob.run(researchers, edges, components.membership, pr, 20, SparkTestSupport.ctx)
    val br = BridgeJob.run(
      researchers,
      edges,
      c.membership,
      GraphFixtures.stats(spark, graphs),
      SparkJobSettings.SupportedBridgeMeasure,
      SparkTestSupport.ctx
    )
    new Run(c, br)
  }

  private lazy val run: Run = runWith(params)

  private def communityOf(r: Run): Map[(String, String), String] =
    GraphFixtures.byResearcher(r.communities.membership).map { case (k, row) =>
      k -> row.getAs[String]("communityId")
    }

  private def members(r: Run, w: String): Set[Set[String]] =
    communityOf(r).toSeq
      .collect { case ((`w`, id), c) => c -> id }
      .groupBy(_._1)
      .values
      .map(_.map(_._2).toSet)
      .toSet

  test("clear structure: the two cliques are the two communities, the isolated researcher alone") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(members(run, "2001-2002") == Set(a.toSet, b.toSet, Set("z")))
    val c = communityOf(run)
    assert(c(("2001-2002", "a3")) == "community:2001-2002:a1")
    assert(c(("2001-2002", "b4")) == "community:2001-2002:b1")
    assert(c(("2001-2002", "z")) == "community:2001-2002:z")
    assert(run.communities.propagation("2001-2002").converged)
  }

  test("community table: size, component, internal and cross-community edge counts") {
    SparkTestSupport.requireSparkRuntime(this)
    val rows = run.communities.communities
      .where("window = '2001-2002'")
      .collect()
      .map(r => r.getAs[String]("communityId") -> r)
      .toMap
    def v(id: String) = {
      val r = rows(s"community:2001-2002:$id")
      (
        r.getAs[Long]("communitySize"),
        r.getAs[Long]("internalEdgeCount"),
        r.getAs[Long]("crossCommunityEdgeCount"),
        r.getAs[String]("componentId")
      )
    }
    assert(v("a1") == ((4L, 6L, 1L, "component:2001-2002:a1")))
    assert(v("b1") == ((4L, 6L, 1L, "component:2001-2002:a1")))
    assert(v("z") == ((1L, 0L, 0L, "component:2001-2002:z")))
    assert(run.communities.violations.count() == 0)
  }

  test("cross-community edges: exactly the bridge, with both communities and its weight") {
    SparkTestSupport.requireSparkRuntime(this)
    val x = run.communities.crossEdges.where("window = '2001-2002'").collect()
    assert(x.length == 1)
    val e = x.head
    assert(
      (
        e.getAs[String]("researcherA"),
        e.getAs[String]("communityA"),
        e.getAs[String]("researcherB"),
        e.getAs[String]("communityB"),
        e.getAs[Long]("jointPublicationCount")
      ) ==
        (("a1", "community:2001-2002:a1", "b1", "community:2001-2002:b1", 1L))
    )
  }

  private def bridge(r: Run, w: String, id: String): (Long, Long, Option[Double], Long) = {
    val row: Row = GraphFixtures.byResearcher(r.bridges.metrics)((w, id))
    (
      row.getAs[Long]("degree"),
      row.getAs[Long]("crossCommunityDegree"),
      Option(row.getAs[Any]("participationCoefficient")).map(_.asInstanceOf[Double]),
      row.getAs[Long]("distinctCommunitiesConnected")
    )
  }

  test("bridge measures by hand: the bridge endpoint, an inner member, the isolated researcher") {
    SparkTestSupport.requireSparkRuntime(this)
    // a1: coauthors a2, a3, a4 (own community) and b1: k = 4, k_own = 3, k_b = 1.
    // P = 1 - (3/4)^2 - (1/4)^2 = 6/16 = 0.375; communities connected {A, B} = 2.
    assert(bridge(run, "2001-2002", "a1") == ((4L, 1L, Some(0.375), 2L)))
    assert(bridge(run, "2001-2002", "b1") == ((4L, 1L, Some(0.375), 2L)))
    // a2: three coauthors, all in A: P = 1 - 1 = 0, one community.
    assert(bridge(run, "2001-2002", "a2") == ((3L, 0L, Some(0.0), 1L)))
    // z: no coauthors: P undefined, its own community only.
    assert(bridge(run, "2001-2002", "z") == ((0L, 0L, None, 1L)))
    assert(run.bridges.violations.count() == 0)
  }

  test("tie case: x joins exactly one triangle, and its measures follow by hand") {
    SparkTestSupport.requireSparkRuntime(this)
    val m = members(run, "2003-2004")
    assert(m == Set(p.toSet + "x", q.toSet) || m == Set(p.toSet, q.toSet + "x"))
    val xWithP = m.contains(p.toSet + "x")
    // x: k = 2, one coauthor in each triangle: P = 1 - 1/4 - 1/4 = 0.5, cross 1, connects 2.
    assert(bridge(run, "2003-2004", "x") == ((2L, 1L, Some(0.5), 2L)))
    // The other triangle's anchor sees x outside: k = 3 split 2:1, P = 1 - 4/9 - 1/9 = 4/9.
    val other = if (xWithP) "q1" else "p1"
    val (k, cross, pc, connected) = bridge(run, "2003-2004", other)
    assert((k, cross, connected) == ((3L, 1L, 2L)))
    assert(math.abs(pc.get - 4.0 / 9.0) < 1e-12)
    val same = if (xWithP) "p1" else "q1"
    assert(bridge(run, "2003-2004", same) == ((3L, 0L, Some(0.0), 1L)))
  }

  test("a single edge (perfect tie) ends as one community named after its smaller member") {
    SparkTestSupport.requireSparkRuntime(this)
    val c = communityOf(run)
    assert(
      c(("2005-2006", "m")) == "community:2005-2006:m" && c(
        ("2005-2006", "n")
      ) == "community:2005-2006:m"
    )
    assert(run.communities.propagation("2005-2006").converged)
  }

  test("the same seed gives the same assignment on a rerun; the tie-break follows the seed") {
    SparkTestSupport.requireSparkRuntime(this)
    val again = runWith(params)
    assert(communityOf(again) == communityOf(run))
    assert(again.communities.propagation == run.communities.propagation)
    // Over several seeds both sides of the tie occur: the side is the seeded hash, not ID order.
    val sides = (1L to 8L).map { s =>
      members(runWith(params.copy(seed = s)), "2003-2004").contains(p.toSet + "x")
    }.toSet
    assert(sides == Set(true, false))
  }

  test("fully synchronous updates oscillate on a single edge; the bound reports it") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val out = LabelPropagation.compute(
      Seq(("w", "m"), ("w", "n")).toDF("window", "vertex"),
      Seq(("w", "m", "n", 1L)).toDF("window", "src", "dst", "weight"),
      LabelPropagation.Params(6, 2, 11L, 1.0)
    )
    assert(
      out.status("w") == LabelPropagation.WindowStatus(6, converged = false, unstableAtStop = 2L)
    )
    assert(out.passes == 6)
  }
}
