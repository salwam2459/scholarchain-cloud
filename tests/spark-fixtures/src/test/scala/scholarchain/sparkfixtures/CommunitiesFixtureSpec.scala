package scholarchain.sparkfixtures

import org.apache.spark.sql.Row
import scholarchain.spark.SparkJobSettings
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.jobs.{BridgeJob, CommunitiesJob, ComponentsJob}
import scholarchain.sparkfixtures.FixtureGraph.{clique, Graph}

/**
 * Phase 6 gate: community assignment behaviour (job 6) and the bridge measures (job 7) on
 * hand-checkable fixtures.
 *
 * Window 2020-2020, "clear structure":
 * {{{
 *   K4 {a,b,c,d} weight 2   --- d-e weight 1 ---   K4 {e,f,g,h} weight 2
 *   triangle {p,q,r} weight 1 (its own component)
 *   z isolated
 * }}}
 * Why two communities: label L can enter the right clique only through e. At e, a label held only
 * by d scores 1, any label held by one of f, g, h scores at least 2, so e never takes a left label
 * (and symmetrically d never takes a right one). Inside a K4 any split is unstable (a vertex sees
 * at least as much weight on another label), so each clique ends with one label. The triangle
 * likewise. Communities (ID = smallest member): community:2020-2020:a {a,b,c,d}, :e {e,f,g,h}, :p
 * {p,q,r}, :z {z}. Internal edges 6, 6, 3, 0; cross-community edges: exactly d-e (weight 1), so the
 * a and e communities have one cross edge each.
 *
 * Bridge measures by hand (k = distinct coauthors, P = 1 - sum_s (k_s / k)^2):
 *   - d: neighbours a, b, c (own community) and e (other): k 4, cross 1, P = 1 - (9 + 1)/16 =
 *     0.375, distinct communities connected 2. e: the same by symmetry.
 *   - a: k 3, all in its community: cross 0, P 0, connected 1. p: k 2, cross 0, P 0, connected 1.
 *   - z: k 0, cross 0, P undefined (null), connected 1 (its own).
 *
 * Window 2021-2021, "tie": triangle {a,b,c} weight 3, triangle {e,f,g} weight 3, and m joined to c
 * and to e with weight 1 each. A left label at e scores at most 1 against at least 3 from f or g,
 * so labels never cross m; m's own label scores at most 1 at c against at least 3, so no triangle
 * takes it. m sees exactly one label from each side, each with score 1: a tie. The tie keeps m in
 * exactly one of the two triangle communities (decided by the seeded hash), never alone. Either
 * way: two communities (:a and :e), sizes {4, 3}; m: k 2, cross 1, P = 1 - (1/4 + 1/4) = 0.5,
 * connected 2. The triangle member next to m on the side m did not join (c or e) has k 3, cross 1,
 * P = 1 - (4/9 + 1/9) = 4/9, connected 2; the one on m's side has cross 0, P 0, connected 1.
 */
class CommunitiesFixtureSpec extends SparkFixtureSuite {

  private val clear = Graph(
    "2020-2020",
    2020,
    2020,
    Seq("a", "b", "c", "d", "e", "f", "g", "h", "p", "q", "r", "z"),
    clique(Seq("a", "b", "c", "d"), 2L) ++ clique(Seq("e", "f", "g", "h"), 2L) ++
      Seq(("d", "e", 1L)) ++ clique(Seq("p", "q", "r"), 1L)
  )
  private val tie = Graph(
    "2021-2021",
    2021,
    2021,
    Seq("a", "b", "c", "e", "f", "g", "m"),
    clique(Seq("a", "b", "c"), 3L) ++ clique(Seq("e", "f", "g"), 3L) ++
      Seq(("c", "m", 1L), ("m", "e", 1L))
  )
  private val graphs = Seq(clear, tie)

  final private class Run(
      val j4: ComponentsJob.Output,
      val j6: CommunitiesJob.Output,
      val j7: BridgeJob.Output
  )

  private def runWith(seed: Long): Run = {
    val spark = FixtureSpark.spark
    val ctx = FixtureSpark.ctx
    val v = FixtureGraph.researchers(spark, graphs)
    val e = FixtureGraph.edges(spark, graphs)
    val j4 = ComponentsJob.run(v, e, 20, 2, ctx)
    val j6 =
      CommunitiesJob.run(v, e, j4.membership, LabelPropagation.Params(60, 2, seed, 0.5), 20, ctx)
    val j7 = BridgeJob.run(
      v,
      e,
      j6.membership,
      FixtureGraph.degrees(spark, graphs),
      SparkJobSettings.SupportedBridgeMeasure,
      ctx
    )
    new Run(j4, j6, j7)
  }

  private lazy val run = runWith(11L)

  private def communityOf(r: Run): Map[(String, String), String] =
    FixtureGraph.byResearcher(r.j6.membership).map { case (k, row) =>
      k -> row.getAs[String]("communityId")
    }

  private def groups(r: Run, window: String): Set[Set[String]] =
    communityOf(r)
      .filter(_._1._1 == window)
      .groupBy(_._2)
      .values
      .map(_.keySet.map(_._2))
      .toSet

  fixtureTest("two dense groups joined by one bridge edge are two communities") {
    assert(run.j6.propagation("2020-2020").converged)
    val w = "2020-2020"
    assert(
      groups(run, w) == Set(
        Set("a", "b", "c", "d"),
        Set("e", "f", "g", "h"),
        Set("p", "q", "r"),
        Set("z")
      )
    )
    val c = communityOf(run)
    assert(c((w, "a")) == s"community:$w:a")
    assert(c((w, "h")) == s"community:$w:e")
    assert(c((w, "z")) == s"community:$w:z")
  }

  fixtureTest("community table: sizes, internal and cross-community edge counts, component") {
    val w = "2020-2020"
    val rows = run.j6.communities
      .where(s"window = '$w'")
      .collect()
      .map(x =>
        x.getAs[String]("communityId") -> (
          (
            x.getAs[Long]("communitySize"),
            x.getAs[Long]("internalEdgeCount"),
            x.getAs[Long]("crossCommunityEdgeCount"),
            x.getAs[String]("componentId")
          )
        )
      )
      .toMap
    assert(
      rows == Map(
        s"community:$w:a" -> ((4L, 6L, 1L, s"component:$w:a")),
        s"community:$w:e" -> ((4L, 6L, 1L, s"component:$w:a")),
        s"community:$w:p" -> ((3L, 3L, 0L, s"component:$w:p")),
        s"community:$w:z" -> ((1L, 0L, 0L, s"component:$w:z"))
      )
    )
  }

  fixtureTest(
    "cross-community edges: exactly the bridge d-e with both communities and its weight"
  ) {
    val cross = run.j6.crossEdges.where("window = '2020-2020'").collect()
    assert(cross.length == 1)
    val x = cross.head
    assert(x.getAs[String]("researcherA") == "d" && x.getAs[String]("researcherB") == "e")
    assert(x.getAs[String]("communityA") == "community:2020-2020:a")
    assert(x.getAs[String]("communityB") == "community:2020-2020:e")
    assert(x.getAs[Long]("jointPublicationCount") == 1L)
  }

  fixtureTest("communities never span components; the integrity check is empty") {
    val comp = FixtureGraph.byResearcher(run.j4.membership).map { case (k, row) =>
      k -> row.getAs[String]("componentId")
    }
    communityOf(run).groupBy(x => (x._1._1, x._2)).foreach { case (_, members) =>
      assert(members.keySet.map(comp).size == 1, s"community spans components: $members")
    }
    FixtureGraph.byResearcher(run.j6.membership).foreach { case (k, row) =>
      assert(row.getAs[String]("componentId") == comp(k))
    }
    assert(run.j6.violations.count() == 0L)
  }

  private def bridge(r: Run, w: String, v: String): Row =
    FixtureGraph.byResearcher(r.j7.metrics)((w, v))

  private def check(row: Row, k: Long, cross: Long, pc: Option[Double], connected: Long): Unit = {
    assert(row.getAs[Long]("degree") == k, s"degree of $row")
    assert(row.getAs[Long]("crossCommunityDegree") == cross, s"cross degree of $row")
    pc match {
      case None    => assert(row.isNullAt(row.fieldIndex("participationCoefficient")), s"$row")
      case Some(p) => assert(close(row.getAs[Double]("participationCoefficient"), p), s"$row")
    }
    assert(row.getAs[Long]("distinctCommunitiesConnected") == connected, s"connected of $row")
  }

  fixtureTest("bridge measures by hand: bridge endpoints, inner members, isolated researcher") {
    val w = "2020-2020"
    check(bridge(run, w, "d"), 4, 1, Some(0.375), 2)
    check(bridge(run, w, "e"), 4, 1, Some(0.375), 2)
    check(bridge(run, w, "a"), 3, 0, Some(0.0), 1)
    check(bridge(run, w, "p"), 2, 0, Some(0.0), 1)
    check(bridge(run, w, "z"), 0, 0, None, 1)
    assert(run.j7.violations.count() == 0L)
  }

  fixtureTest("tie: m joins exactly one triangle community, and the measures follow by hand") {
    val w = "2021-2021"
    assert(run.j6.propagation(w).converged)
    val gs = groups(run, w)
    val left = Set("a", "b", "c")
    val right = Set("e", "f", "g")
    assert(gs == Set(left + "m", right) || gs == Set(left, right + "m"), s"$gs")
    val mLeft = gs.contains(left + "m")
    check(bridge(run, w, "m"), 2, 1, Some(0.5), 2)
    val (joined, other) = if (mLeft) ("c", "e") else ("e", "c")
    check(bridge(run, w, joined), 3, 0, Some(0.0), 1)
    check(bridge(run, w, other), 3, 1, Some(4.0 / 9.0), 2)
    check(bridge(run, w, "a"), 2, 0, Some(0.0), 1)
  }

  fixtureTest("determinism: the same seed gives the same assignment; IDs depend only on members") {
    val again = runWith(11L)
    assert(communityOf(again) == communityOf(run))
    val labels = (r: Run) =>
      FixtureGraph.byResearcher(r.j6.membership).map { case (k, row) =>
        k -> row.getAs[String]("propagationLabel")
      }
    assert(labels(again) == labels(run))
    val otherSeed = runWith(12345L)
    assert(
      communityOf(otherSeed).filter(_._1._1 == "2020-2020") ==
        communityOf(run).filter(_._1._1 == "2020-2020"),
      "the clear structure has one answer, so its community IDs cannot depend on the seed"
    )
  }
}
