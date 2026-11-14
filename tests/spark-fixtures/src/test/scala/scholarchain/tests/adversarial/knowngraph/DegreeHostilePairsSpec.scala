package scholarchain.tests.adversarial.knowngraph

import scholarchain.core.{CoauthorEdgeId, MatchOutcome, TimeWindow}
import scholarchain.sparkfixtures.{FixtureCollab, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureCollab.{Decision, Work}
import scholarchain.tests.adversarial.AdversarialChain
import scholarchain.tests.adversarial.AdversarialChain.pair

/**
 * Phase 11, category 8 (distinct-degree known graph), test-engineer.
 *
 * Requirement R-DEG (spec: "distinct coauthor count C_r vs weighted collaborations"; job 2 and job
 * 3 scaladoc): C_r counts distinct coauthors, W_r sums joint works, and neither is inflated by
 * hostile Hadoop J08 pair rows. Existing fixtures cover the merge-induced self pair and pairs
 * collapsing within one work from distinct mention slots; this suite attacks the pair table itself.
 *
 * Window 2080-2081. Works (mention -> person), decisions p1~p2, p2~p3, q1~q2 ACCEPTED:
 * {{{
 *   wA 2080: m:p1 P, m:q1 Q
 *   wB 2081: m:q2 Q, m:p2 P
 *   wC 2080: m:p3 P, m:r1 R
 * }}}
 * Pair rows: the three honest pairs, plus seven hostile rows:
 * {{{
 *   h1 (p1, q1, wA, 2080)          exact replay of the honest wA row       collapses
 *   h2 (q1, p1, wA, 2080)          reversed order and positions           collapses
 *   h3 (p1, p1, wA, 2080)          one mention paired with itself         dropped self pair
 *   h4 (p1, m:ghost, wA, 2080)     unknown mention B                      PAIR_MENTION_B_UNMAPPED
 *   h5 (p3, r1, wZ, 2080)          work wZ is not a work node             PAIR_WORK_NODE_MISSING
 *   h6 (p3, r1, wC, 2081)          year differs from the work year 2080   PAIR_YEAR_MISMATCH
 *   h7 (p3, r1, wC, no year)       belongs to no window                   counted, no row
 * }}}
 * By hand: edges P-Q (2 joint works wA, wB, years 2080..2081) and P-R (1, wC, 2080). P: C 2, W 3, T
 * 3 (three works of resolved team size 2). Q: C 1, W 2, T 2. R: C 1, W 1, T 1. Counters: read 10;
 * without year 1; windowed rows 9; rows with violations 3; self pairs 1; mapped researcher pair
 * rows 5 (3 honest + h1 + h2); collapsed 5 - 3 support rows = 2.
 */
class DegreeHostilePairsSpec extends SparkFixtureSuite {

  private val W = "2080-2081"
  private val acc = MatchOutcome.Accepted.wire
  private val works = Seq(
    Work("wA", 2080, Seq("m:p1" -> "Pia", "m:q1" -> "Quinn")),
    Work("wB", 2081, Seq("m:q2" -> "Quinn", "m:p2" -> "Pia")),
    Work("wC", 2080, Seq("m:p3" -> "Pia", "m:r1" -> "Rae"))
  )
  private val decisions =
    Seq(Decision("m:p1", "m:p2", acc), Decision("m:p2", "m:p3", acc), Decision("m:q1", "m:q2", acc))
  private val hostile = Seq(
    pair("m:p1", "m:q1", "wA", Some(2080), 1, 2, 2),
    pair("m:q1", "m:p1", "wA", Some(2080), 2, 1, 2),
    pair("m:p1", "m:p1", "wA", Some(2080), 1, 1, 2),
    pair("m:p1", "m:ghost", "wA", Some(2080), 1, 3, 2),
    pair("m:p3", "m:r1", "wZ", Some(2080), 1, 2, 2),
    pair("m:p3", "m:r1", "wC", Some(2081), 1, 2, 2),
    pair("m:p3", "m:r1", "wC", None, 1, 2, 2)
  )

  private val P = FixtureCollab.researcherOf("m:p1")
  private val Q = FixtureCollab.researcherOf("m:q1")
  private val R = FixtureCollab.researcherOf("m:r1")

  private lazy val chain = AdversarialChain.run(
    FixtureSpark.spark,
    works,
    decisions,
    FixtureCollab.pairs(works) ++ hostile,
    Vector(TimeWindow(2080, 2081))
  )

  fixtureTest("R-DEG: replayed, reversed, and self pairs never add an edge or a joint work") {
    val edges = chain.j2.edges.collect().map { e =>
      Set(e.getAs[String]("researcherA"), e.getAs[String]("researcherB")) -> (
        (
          e.getAs[Long]("jointPublicationCount"),
          e.getAs[Int]("firstCollaborationYear"),
          e.getAs[Int]("lastCollaborationYear"),
          e.getAs[Seq[String]]("representativeWorkIds"),
          e.getAs[String]("edgeId")
        )
      )
    }
    assert(edges.length == 2, "exactly P-Q and P-R")
    def id(x: String, y: String) =
      CoauthorEdgeId
        .of(Seq(x, y).min, Seq(x, y).max, TimeWindow(2080, 2081), FixtureSpark.CoauthorPolicy)
        .toOption
        .get
    assert(
      edges.toMap == Map(
        Set(P, Q) -> ((2L, 2080, 2081, Seq("wA", "wB"), id(P, Q))),
        Set(P, R) -> ((1L, 2080, 2080, Seq("wC"), id(P, R)))
      )
    )
    val support = chain.j2.support.collect().map(_.getAs[String]("workId")).sorted.toSeq
    assert(support == Seq("wA", "wB", "wC"), "no support row from wZ, the ghost, or a replay")
  }

  fixtureTest("R-DEG: C_r (distinct coauthors) and W_r (joint works) per researcher, by hand") {
    val s = AdversarialChain.byResearcher(chain.j3.stats).map { case ((_, r), row) =>
      r -> (
        (
          row.getAs[Long]("publicationCount"),
          row.getAs[Long]("distinctCoauthorCount"),
          row.getAs[Long]("totalCoauthorOccurrences"),
          row.getAs[Double]("weightedDegree")
        )
      )
    }
    assert(s == Map(P -> ((3L, 2L, 3L, 3.0)), Q -> ((2L, 1L, 2L, 2.0)), R -> ((1L, 1L, 1L, 1.0))))
    assert(chain.j3.violations.count() == 0L, "W_r = T_r: the hostile rows changed nothing")
  }

  fixtureTest("R-DEG: each hostile row is accounted for: self pair, violations, and counters") {
    val self = chain.j2.selfPairs.collect()
    assert(self.length == 1)
    assert(self.head.getAs[String]("researcherId") == P)
    assert(self.head.getAs[String]("mentionA") == "m:p1")
    assert(self.head.getAs[String]("mentionB") == "m:p1")
    assert(self.head.getAs[String]("workId") == "wA")
    val v =
      chain.j2.violations.collect().map(r => (r.getAs[String]("code"), r.getAs[String]("workId")))
    assert(
      v.sorted.toSeq == Seq(
        ("PAIR_MENTION_B_UNMAPPED", "wA"),
        ("PAIR_WORK_NODE_MISSING", "wZ"),
        ("PAIR_YEAR_MISMATCH", "wC")
      )
    )
    assert(chain.j2.violations.collect().forall(_.getAs[String]("window") == W))
    assert(
      chain.j2.stats == Map(
        "pairCandidatesRead" -> 10L,
        "pairCandidatesWithoutYear" -> 1L,
        "windowedPairRows" -> 9L,
        "windowedPairRowsWithViolations" -> 3L,
        "selfPairsDropped" -> 1L,
        "mappedResearcherPairRows" -> 5L,
        "duplicateWithinWorkCollapsed" -> 2L
      )
    )
  }
}
