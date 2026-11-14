package scholarchain.tests.adversarial.identity

import scholarchain.core.{MatchOutcome, TimeWindow}
import scholarchain.spark.PathSettings
import scholarchain.spark.jobs.{ComponentsJob, PathsJob}
import scholarchain.spark.jobs.PathsJob.Benchmark
import scholarchain.sparkfixtures.{FixtureCollab, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureCollab.{Decision, Work}
import scholarchain.tests.adversarial.AdversarialChain

/**
 * Phase 11, category 6 (Spark side): coauthor edges whose endpoints are not ACCEPTED or are
 * CONFLICT never merge researchers, so they never join graph neighbourhoods, components, or paths.
 * test-engineer.
 *
 * Requirement R-ID-GRAPH (`IdentityResolution` rules 1 to 4; CLAUDE.md "only ACCEPTED pairs
 * merge"). The module spec checks the identity rows of a contradicted cluster; existing fixtures
 * check single CONFLICT and UNRESOLVED pairs. This suite follows a transitive contradiction, a
 * two-direction contradiction, and an ACCEPTED decision naming an unknown mention through jobs 2,
 * 3, 4, and 5.
 *
 * Window 2110-2110. Works:
 * {{{
 *   w1: m:a1 Ana, m:b1 Ben     w2: m:a2 Ana, m:c1 Cal     w3: m:a3 Ana, m:d1 Dov
 *   w4: m:e1 Eli, m:g1 Gus     w5: m:e2 Eli, m:g2 Gus
 * }}}
 * Decisions: a1~a2 ACCEPTED, a2~a3 ACCEPTED, a1~a3 CONFLICT (transitive closure would merge a1 and
 * a3 against a CONFLICT); e1->e2 ACCEPTED and e2->e1 CONFLICT (the same pair in two directions);
 * g1~g2 ACCEPTED; a1~m:ghost ACCEPTED (unknown mention).
 *
 * By hand: the cluster {a1, a2, a3} is contradicted, so A1, A2, A3 are three researchers; {e1, e2}
 * is contradicted, so E1, E2 are two; G is merged; B, C, D are singletons: 9 researchers. Edges
 * A1-B, A2-C, A3-D, E1-G, E2-G (each 1 joint work). G: C 2, W 2. Components {A1,B}, {A2,C}, {A3,D}
 * (size 2) and {E1,E2,G} (size 3). Path A1 -> D: UNREACHABLE (a wrong merge would give FOUND at
 * distance 2 through A). Path E1 -> E2: FOUND, distance 2, through G. The ghost decision is one
 * identity violation (DECISION_TARGET_MENTION_UNKNOWN) and merges nothing.
 */
class ConflictEndpointGraphSpec extends SparkFixtureSuite {

  private val W = "2110-2110"
  private val acc = MatchOutcome.Accepted.wire
  private val con = MatchOutcome.Conflict.wire
  private val works = Seq(
    Work("w1", 2110, Seq("m:a1" -> "Ana", "m:b1" -> "Ben")),
    Work("w2", 2110, Seq("m:a2" -> "Ana", "m:c1" -> "Cal")),
    Work("w3", 2110, Seq("m:a3" -> "Ana", "m:d1" -> "Dov")),
    Work("w4", 2110, Seq("m:e1" -> "Eli", "m:g1" -> "Gus")),
    Work("w5", 2110, Seq("m:e2" -> "Eli", "m:g2" -> "Gus"))
  )
  private val decisions = Seq(
    Decision("m:a1", "m:a2", acc),
    Decision("m:a2", "m:a3", acc),
    Decision("m:a1", "m:a3", con),
    Decision("m:e1", "m:e2", acc),
    Decision("m:e2", "m:e1", con),
    Decision("m:g1", "m:g2", acc),
    Decision("m:a1", "m:ghost", acc)
  )

  private val r: Map[String, String] = Map(
    "A1" -> "m:a1",
    "A2" -> "m:a2",
    "A3" -> "m:a3",
    "B" -> "m:b1",
    "C" -> "m:c1",
    "D" -> "m:d1",
    "E1" -> "m:e1",
    "E2" -> "m:e2",
    "G" -> "m:g1"
  ).map { case (p, anchor) => p -> FixtureCollab.researcherOf(anchor) }
  private val person = r.map(_.swap)

  private lazy val chain = AdversarialChain.run(
    FixtureSpark.spark,
    works,
    decisions,
    FixtureCollab.pairs(works),
    Vector(TimeWindow(2110, 2110))
  )

  fixtureTest("R-ID-GRAPH: contradicted clusters stay apart; the ghost decision merges nothing") {
    val rows = chain.identity.researchers.collect()
    val byPerson = rows.map(x => person(x.getAs[String]("researcherId")) -> x).toMap
    assert(byPerson.keySet == r.keySet, "9 researchers")
    Seq("A1", "A2", "A3").foreach { p =>
      val x = byPerson(p)
      assert(x.getAs[Seq[String]]("mentionIds").size == 1, p)
      assert(x.getAs[String]("resolutionStatus") == "SINGLETON", p)
      assert(x.getAs[Seq[String]]("reasonCodes").contains("CLUSTER_CONTRADICTED_BY_CONFLICT"), p)
    }
    Seq("E1", "E2").foreach { p =>
      assert(byPerson(p).getAs[Seq[String]]("mentionIds").size == 1, p)
      assert(
        byPerson(p).getAs[Seq[String]]("reasonCodes").contains("CLUSTER_CONTRADICTED_BY_CONFLICT"),
        p
      )
    }
    assert(byPerson("G").getAs[Seq[String]]("mentionIds").toSet == Set("m:g1", "m:g2"))
    assert(byPerson("G").getAs[String]("resolutionStatus") == "MERGED")
    val v = chain.identity.identityViolations.collect()
    assert(v.length == 1)
    assert(v.head.getAs[String]("code") == "DECISION_TARGET_MENTION_UNKNOWN")
    assert(v.head.getAs[String]("targetId") == "m:ghost")
  }

  fixtureTest("R-ID-GRAPH: edges and degrees follow the unmerged endpoints") {
    val edges = chain.j2.edges
      .collect()
      .map(e =>
        Set(person(e.getAs[String]("researcherA")), person(e.getAs[String]("researcherB"))) ->
          e.getAs[Long]("jointPublicationCount")
      )
      .toMap
    assert(
      edges == Map(
        Set("A1", "B") -> 1L,
        Set("A2", "C") -> 1L,
        Set("A3", "D") -> 1L,
        Set("E1", "G") -> 1L,
        Set("E2", "G") -> 1L
      )
    )
    val c = AdversarialChain.byResearcher(chain.j3.stats).map { case ((_, id), x) =>
      person(id) -> ((x.getAs[Long]("distinctCoauthorCount"), x.getAs[Double]("weightedDegree")))
    }
    assert(c("G") == ((2L, 2.0)) && c("A1") == ((1L, 1.0)) && c("E1") == ((1L, 1.0)))
    assert(chain.j2.selfPairs.count() == 0L, "no merge, so no merge-induced self pair")
    assert(chain.j2.violations.count() == 0L && chain.j3.violations.count() == 0L)
  }

  fixtureTest("R-ID-GRAPH: components and paths never cross a CONFLICT") {
    val ctx = FixtureSpark.ctx
    val j4 = ComponentsJob.run(chain.vertices, chain.j2.edges, 20, 2, ctx)
    val comp = AdversarialChain.byResearcher(j4.membership).map { case ((_, id), x) =>
      person(id) -> ((x.getAs[String]("componentId"), x.getAs[Long]("componentSize")))
    }
    val groups = comp.groupBy(_._2._1).values.map(_.keySet).toSet
    assert(groups == Set(Set("A1", "B"), Set("A2", "C"), Set("A3", "D"), Set("E1", "E2", "G")))
    assert(comp("G")._2 == 3L && comp("A1")._2 == 2L)
    val out = PathsJob.run(
      chain.vertices,
      chain.j2.edges,
      j4.membership,
      chain.windows,
      Seq(Benchmark("a1-d", r("A1"), r("D")), Benchmark("e1-e2", r("E1"), r("E2"))),
      PathSettings(4, 10, 10, 3L, 10, 0.9),
      2,
      ctx
    )
    val q = out.queries.collect().map(x => x.getAs[String]("benchmarkId") -> x).toMap
    assert(q("a1-d").getAs[String]("status") == PathsJob.Unreachable)
    val e = q("e1-e2")
    assert(e.getAs[String]("status") == PathsJob.Found)
    assert(e.getAs[Int]("distance") == 2)
    assert(e.getAs[Seq[String]]("path") == Seq(r("E1"), r("G"), r("E2")))
    assert(e.getAs[String]("window") == W)
  }

  // ------------------------------------------------------------------ same-work transitive case

  /**
   * R-ID-SAMEWORK (Phase 11 repair R1, rule spark-identity-cluster-v2): two author slots of one
   * DBLP work are two coauthors, even when ER links each of them to a third mention. Works: x1
   * (2110): m:p1 "Pia", m:p2 "Pia" (two slots); x2 (2110): m:q1 "Pia", m:z1 "Zed". Decisions: p1~q1
   * ACCEPTED, p2~q1 ACCEPTED, and no p1~p2 decision at all. Transitive closure alone would give
   * {p1, p2, q1}; that cluster holds two slots of x1, so it is contradicted and not merged.
   *
   * By hand: researchers P1, P2, Q1 (singletons, CLUSTER_SAME_SOURCE_WORK_MENTIONS) and Z = 4.
   * Edges P1-P2 (x1) and Q1-Z (x2), 1 joint work each; no self pair. Components {P1, P2} and {Q1,
   * Z}. A wrong merge would give one researcher P with a dropped self pair on x1 and one edge P-Z.
   */
  private val sameWorkWorks = Seq(
    Work("x1", 2110, Seq("m:p1" -> "Pia", "m:p2" -> "Pia")),
    Work("x2", 2110, Seq("m:q1" -> "Pia", "m:z1" -> "Zed"))
  )
  private val sameWorkDecisions = Seq(Decision("m:p1", "m:q1", acc), Decision("m:p2", "m:q1", acc))
  private val sw: Map[String, String] =
    Map("P1" -> "m:p1", "P2" -> "m:p2", "Q1" -> "m:q1", "Z" -> "m:z1").map { case (p, a) =>
      p -> FixtureCollab.researcherOf(a)
    }
  private val swPerson = sw.map(_.swap)

  private lazy val sameWorkChain = AdversarialChain.run(
    FixtureSpark.spark,
    sameWorkWorks,
    sameWorkDecisions,
    FixtureCollab.pairs(sameWorkWorks),
    Vector(TimeWindow(2110, 2110))
  )

  fixtureTest("R-ID-SAMEWORK: two slots of one work linked through a third mention never merge") {
    val rows = sameWorkChain.identity.researchers.collect()
    val byPerson = rows.map(x => swPerson(x.getAs[String]("researcherId")) -> x).toMap
    assert(byPerson.keySet == sw.keySet, "4 researchers")
    Seq("P1", "P2", "Q1").foreach { p =>
      val x = byPerson(p)
      assert(x.getAs[Seq[String]]("mentionIds").size == 1, p)
      assert(x.getAs[String]("resolutionStatus") == "SINGLETON", p)
      assert(x.getAs[Seq[String]]("reasonCodes").contains("CLUSTER_SAME_SOURCE_WORK_MENTIONS"), p)
    }
    assert(byPerson("Z").getAs[String]("resolutionStatus") == "SINGLETON")
    assert(sameWorkChain.identity.identityViolations.count() == 0L)
  }

  fixtureTest("R-ID-SAMEWORK: the x1 slot pair stays a real edge; components stay apart") {
    val edges = sameWorkChain.j2.edges
      .collect()
      .map(e =>
        Set(swPerson(e.getAs[String]("researcherA")), swPerson(e.getAs[String]("researcherB"))) ->
          e.getAs[Long]("jointPublicationCount")
      )
      .toMap
    assert(edges == Map(Set("P1", "P2") -> 1L, Set("Q1", "Z") -> 1L))
    assert(sameWorkChain.j2.selfPairs.count() == 0L)
    assert(sameWorkChain.j2.stats("selfPairsDropped") == 0L)
    val j4 =
      ComponentsJob.run(sameWorkChain.vertices, sameWorkChain.j2.edges, 20, 2, FixtureSpark.ctx)
    val groups = AdversarialChain
      .byResearcher(j4.membership)
      .map { case ((_, id), x) => swPerson(id) -> x.getAs[String]("componentId") }
      .groupBy(_._2)
      .values
      .map(_.keySet)
      .toSet
    assert(groups == Set(Set("P1", "P2"), Set("Q1", "Z")))
  }
}
