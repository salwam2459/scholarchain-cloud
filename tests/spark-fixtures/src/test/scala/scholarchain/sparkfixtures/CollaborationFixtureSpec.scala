package scholarchain.sparkfixtures

import org.apache.spark.sql.Row
import scholarchain.core.{CoauthorEdgeId, MatchOutcome, TimeWindow}
import scholarchain.spark.{SparkJobSettings, WindowComparison}
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.jobs.{BridgeJob, CommunitiesJob, ComponentsJob, TemporalJob}
import scholarchain.sparkfixtures.CollaborationFixtureSpec.S
import scholarchain.sparkfixtures.FixtureCollab.{Decision, Work}

/**
 * Phase 6 gate: "Distinct coauthor counts and pair weights pass small known-graph tests."
 *
 * Covers identity resolution and jobs 1, 2, 3 (and the job 9 comparison of two windows) on one
 * hand-checkable fixture. Everything below is derived by hand from this description.
 *
 * Windows (both ends inclusive): W1 = 2001-2002, W2 = 2003-2004, WA = 2001-2004.
 *
 * Works, in author-position order (mention -> person):
 * {{{
 *   w1 2001: m:a1 A, m:b1 B, m:c1 C          team {A,B,C}       k = 3
 *   w2 2002: m:b2 B, m:a2 A                  team {A,B}         k = 2  (pair B,A: reversed)
 *   w3 2003: m:a3 A, m:b3 B, m:d1 D          team {A,B,D}       k = 3
 *   w4 2004: m:c2 C, m:d2 D, m:e1 E          team {C,D,E}       k = 3
 *   w5 2000: m:a5 A, m:c3 C                  outside every window (one year before W1 and WA)
 *   w6 2005: m:d3 D, m:e2 E                  outside every window (one year after W2 and WA)
 *   w7 2004: m:g1 G, m:h1 H, m:e3 E          team {G,H,E}       k = 3  (g1-h1 REJECTED)
 *   w8 2003: m:u1 U1, m:k1 K1, m:b4 B        team {U1,K1,B}     k = 3
 *   w9 2004: m:u2 U2, m:k2 K2                team {U2,K2}       k = 2
 * }}}
 *
 * Decisions. ACCEPTED: a1-a2, a2-a3, a3-a5 (A = {a1, a2, a3, a5}); b1-b2, b2-b3, b3-b4 (B); c1-c2,
 * c2-c3 (C); d1-d2, d2-d3 (D); e1-e2, e2-e3 (E). Not merging: g1-h1 REJECTED, u1-u2 UNRESOLVED,
 * k1-k2 CONFLICT. So 11 researchers: A, B, C, D, E (merged) and G, H, U1, U2, K1, K2 (singletons).
 * A researcher's ID is the core identity ID of its smallest mention (A -> m:a1, ...).
 *
 * Phase 11 repair R1 (rule spark-identity-cluster-v2): until then w3 also carried a second A slot
 * (m:a4, ACCEPTED a3-a4 and a4-a5) and this spec expected the two slots to merge and the a3-a4 pair
 * to be dropped as a self pair. Two slots of one author list are two coauthors, so v2 refuses that
 * merge (CLUSTER_SAME_SOURCE_WORK_MENTIONS). The fixture no longer encodes it; the R1 split itself
 * is checked on the original data by the "R1" cases at the end of this spec.
 *
 * Pair candidates (Hadoop expands every slot pair of a work): w1 3, w2 1, w3 3, w4 3, w5 1, w6 1,
 * w7 3, w8 3, w9 1 = 19. Every pair maps to two distinct researchers, so no self pair is dropped,
 * and no work holds one researcher twice, so no duplicate collapses within a work. Windowed pair
 * rows: W1 4 (w1 3, w2 1), W2 13 (w3 3, w4 3, w7 3, w8 3, w9 1), WA 17 (W1's 4 plus W2's 13) = 34,
 * all mapped.
 *
 * Edges (jointPublicationCount = distinct joint works in the window, first year, last year):
 * {{{
 *   W1: A-B 2 (w1,w2) 2001..2002; A-C 1 2001; B-C 1 2001                              3 edges
 *   W2: A-B 1 (w3) 2003; A-D 1 2003; B-D 1 2003; C-D, C-E, D-E 1 2004 (w4 only, w6 is 2005);
 *       E-G, E-H, G-H 1 2004; U1-K1, U1-B, K1-B 1 2003; U2-K2 1 2004                    13 edges
 *   WA: A-B 3 (w1,w2,w3) 2001..2003; A-C 1 2001 (w5 is 2000); B-C 1 2001; plus the twelve W2 edges
 *       other than A-B                                                                 15 edges
 * }}}
 *
 * Statistics per researcher r and window (k(w) = distinct researchers on w): P = works, T = sum of
 * (k(w) - 1), A = T / P, M = max (k(w) - 1), M works = works reaching M (ascending, at most 2
 * listed, the count is complete), C = distinct neighbours, W = sum of joint counts over r's edges.
 * {{{
 *   W1  A: P2 T3 (2+1) A1.5 M2 [w1]/1 C2 {B,C} W3 (2+1)
 *       B: same as A                    C: P1 T2 A2 M2 [w1]/1 C2 W2
 *   W2  A: P1 T2 A2 M2 [w3]/1 C2 {B,D} W2
 *       B: P2 (w3,w8) T4 A2 M2 [w3,w8]/2 C4 {A,D,U1,K1} W4
 *       C: P1 T2 A2 M2 [w4]/1 C2 W2     D: P2 T4 A2 M2 [w3,w4]/2 C4 {A,B,C,E} W4
 *       E: P2 T4 A2 M2 [w4,w7]/2 C4 {C,D,G,H} W4
 *       G, H, U1, K1: P1 T2 A2 M2 [own work]/1 C2 W2
 *       U2, K2: P1 T1 A1 M1 [w9]/1 C1 W1
 *   WA  A: P3 T5 (2+1+2) A5/3 M2 [w1,w3]/2 C3 {B,C,D} W5 (3+1+1)
 *       B: P4 T7 (2+1+2+2) A1.75 M2 [w1,w3]/3 (w8 also reaches 2, truncated) C5 W7 (3+1+1+1+1)
 *       C: P2 (w1,w4) T4 A2 M2 [w1,w4]/2 C4 {A,B,D,E} W4
 *       D, E, G, H, U1, K1, U2, K2: as in W2 (their WA works are their W2 works)
 * }}}
 */
class CollaborationFixtureSpec extends SparkFixtureSuite {

  private val W1 = "2001-2002"
  private val W2 = "2003-2004"
  private val WA = "2001-2004"
  private val windows =
    Vector(TimeWindow(2001, 2002), TimeWindow(2003, 2004), TimeWindow(2001, 2004))

  private val works = Seq(
    Work("w1", 2001, Seq("m:a1" -> "Ada", "m:b1" -> "Bo", "m:c1" -> "Cy")),
    Work("w2", 2002, Seq("m:b2" -> "Bo", "m:a2" -> "Ada")),
    Work("w3", 2003, Seq("m:a3" -> "Ada", "m:b3" -> "Bo", "m:d1" -> "Di")),
    Work("w4", 2004, Seq("m:c2" -> "Cy", "m:d2" -> "Di", "m:e1" -> "Eve")),
    Work("w5", 2000, Seq("m:a5" -> "Ada", "m:c3" -> "Cy")),
    Work("w6", 2005, Seq("m:d3" -> "Di", "m:e2" -> "Eve")),
    Work("w7", 2004, Seq("m:g1" -> "Gil", "m:h1" -> "Gil", "m:e3" -> "Eve")),
    Work("w8", 2003, Seq("m:u1" -> "Uma", "m:k1" -> "Kai", "m:b4" -> "Bo")),
    Work("w9", 2004, Seq("m:u2" -> "Uma", "m:k2" -> "Kai"))
  )

  private val acc = MatchOutcome.Accepted.wire
  private val decisions = Seq(
    Decision("m:a1", "m:a2", acc),
    Decision("m:a2", "m:a3", acc),
    Decision("m:a3", "m:a5", acc),
    Decision("m:b1", "m:b2", acc),
    Decision("m:b2", "m:b3", acc),
    Decision("m:b3", "m:b4", acc),
    Decision("m:c1", "m:c2", acc),
    Decision("m:c2", "m:c3", acc),
    Decision("m:d1", "m:d2", acc),
    Decision("m:d2", "m:d3", acc),
    Decision("m:e1", "m:e2", acc),
    Decision("m:e2", "m:e3", acc),
    Decision("m:g1", "m:h1", MatchOutcome.Rejected.wire),
    Decision("m:u1", "m:u2", MatchOutcome.Unresolved.wire),
    Decision("m:k1", "m:k2", MatchOutcome.Conflict.wire)
  )

  private val r: Map[String, String] = Map(
    "A" -> "m:a1",
    "B" -> "m:b1",
    "C" -> "m:c1",
    "D" -> "m:d1",
    "E" -> "m:e1",
    "G" -> "m:g1",
    "H" -> "m:h1",
    "U1" -> "m:u1",
    "U2" -> "m:u2",
    "K1" -> "m:k1",
    "K2" -> "m:k2"
  ).map { case (p, anchor) => p -> FixtureCollab.researcherOf(anchor) }
  private val person: Map[String, String] = r.map(_.swap)

  private lazy val chain =
    FixtureCollab.run(FixtureSpark.spark, works, decisions, windows, 2, 2)

  private def edgeMap(window: String): Map[Set[String], (Long, Int, Int)] =
    chain.j2.edges
      .where(s"window = '$window'")
      .collect()
      .map { e =>
        Set(person(e.getAs[String]("researcherA")), person(e.getAs[String]("researcherB"))) -> (
          (
            e.getAs[Long]("jointPublicationCount"),
            e.getAs[Int]("firstCollaborationYear"),
            e.getAs[Int]("lastCollaborationYear")
          )
        )
      }
      .toMap

  private def e(a: String, b: String, n: Long, first: Int, last: Int) =
    Set(a, b) -> ((n, first, last))

  private val w2Edges = Map(
    e("A", "B", 1, 2003, 2003),
    e("A", "D", 1, 2003, 2003),
    e("B", "D", 1, 2003, 2003),
    e("C", "D", 1, 2004, 2004),
    e("C", "E", 1, 2004, 2004),
    e("D", "E", 1, 2004, 2004),
    e("E", "G", 1, 2004, 2004),
    e("E", "H", 1, 2004, 2004),
    e("G", "H", 1, 2004, 2004),
    e("U1", "K1", 1, 2003, 2003),
    e("U1", "B", 1, 2003, 2003),
    e("K1", "B", 1, 2003, 2003),
    e("U2", "K2", 1, 2004, 2004)
  )

  fixtureTest("identity: only ACCEPTED links merge; REJECTED, UNRESOLVED, CONFLICT never do") {
    val rows = chain.identity.researchers.collect()
    assert(rows.length == 11)
    val byId = rows.map(x => x.getAs[String]("researcherId") -> x).toMap
    assert(byId.keySet == r.values.toSet, "researcher IDs are the identity IDs of the anchors")
    def members(p: String) = byId(r(p)).getAs[Seq[String]]("mentionIds").toSet
    assert(members("A") == Set("m:a1", "m:a2", "m:a3", "m:a5"))
    assert(members("B") == Set("m:b1", "m:b2", "m:b3", "m:b4"))
    assert(members("G") == Set("m:g1") && members("H") == Set("m:h1"))
    assert(members("U1") == Set("m:u1") && members("U2") == Set("m:u2"))
    assert(members("K1") == Set("m:k1") && members("K2") == Set("m:k2"))
    def codes(p: String) = byId(r(p)).getAs[Seq[String]]("reasonCodes").toSet
    assert(codes("G") == Set("NO_ACCEPTED_DECISION", "HAS_REJECTED_DECISION"))
    assert(codes("U2") == Set("NO_ACCEPTED_DECISION", "HAS_UNRESOLVED_DECISION"))
    assert(codes("K1") == Set("NO_ACCEPTED_DECISION", "HAS_CONFLICT_DECISION"))
    val status = rows.groupBy(_.getAs[String]("resolutionStatus")).map { case (k, v) =>
      k -> v.length
    }
    assert(status == Map("MERGED" -> 5, "SINGLETON" -> 6))
  }

  fixtureTest("job 2: pair weights, first and last years per window, outside years excluded") {
    assert(
      edgeMap(W1) == Map(
        e("A", "B", 2, 2001, 2002),
        e("A", "C", 1, 2001, 2001),
        e("B", "C", 1, 2001, 2001)
      )
    )
    assert(edgeMap(W2) == w2Edges)
    val wa = w2Edges - Set("A", "B") ++
      Map(e("A", "B", 3, 2001, 2003), e("A", "C", 1, 2001, 2001), e("B", "C", 1, 2001, 2001))
    assert(wa.size == 15)
    assert(edgeMap(WA) == wa)
    assert(chain.j2.edges.count() == 3 + 13 + 15)
  }

  fixtureTest("job 2: one canonical edge per pair (reversed pair merged), core edge IDs") {
    val rows = chain.j2.edges.collect()
    rows.foreach { x =>
      val a = x.getAs[String]("researcherA")
      val b = x.getAs[String]("researcherB")
      val s = x.getAs[Int]("windowStartYear")
      val en = x.getAs[Int]("windowEndYear")
      assert(a.compareTo(b) < 0, s"edge not in canonical order: $a $b")
      val expected =
        CoauthorEdgeId.of(a, b, TimeWindow(s, en), FixtureSpark.CoauthorPolicy).toOption
      assert(Option(x.getAs[String]("edgeId")) == expected)
      assert(x.getAs[String]("supportTable") == "coauthor-edge-support")
    }
    val keys = rows.map(x =>
      (x.getAs[String]("window"), x.getAs[String]("researcherA"), x.getAs[String]("researcherB"))
    )
    assert(
      keys.distinct.length == keys.length,
      "the reversed pair (B,A) on w2 must not add an edge"
    )
  }

  fixtureTest("job 2: support rows and representative works for A-B; no support from w5 or w6") {
    val support = chain.j2.support.collect()
    val ab = support
      .filter(x =>
        x.getAs[String]("window") == WA &&
          Set(x.getAs[String]("researcherA"), x.getAs[String]("researcherB")) == Set(r("A"), r("B"))
      )
      .map(_.getAs[String]("workId"))
      .toSet
    assert(ab == Set("w1", "w2", "w3"))
    assert(!support.exists(x => Set("w5", "w6").contains(x.getAs[String]("workId"))))
    assert(support.length == 4 + 13 + 17, "support rows: W1 4 (w1 3, w2 1), W2 13, WA 17")
    val abEdge = chain.j2.edges
      .collect()
      .find(x =>
        x.getAs[String]("window") == WA &&
          Set(x.getAs[String]("researcherA"), x.getAs[String]("researcherB")) == Set(r("A"), r("B"))
      )
      .get
    assert(abEdge.getAs[Seq[String]]("representativeWorkIds") == Seq("w1", "w2"))
  }

  fixtureTest("job 2: pair counters by hand; no self pair, no within-work duplicate") {
    assert(chain.j2.selfPairs.count() == 0L)
    val st = chain.j2.stats
    assert(st("pairCandidatesRead") == 19L)
    assert(st("windowedPairRows") == 34L, "W1 4 + W2 13 + WA 17")
    assert(st("selfPairsDropped") == 0L)
    assert(st("mappedResearcherPairRows") == 34L)
    assert(st("duplicateWithinWorkCollapsed") == 0L)
    assert(chain.j2.violations.count() == 0L)
  }

  private def statsOf(row: Row): S = S(
    row.getAs[Long]("publicationCount"),
    row.getAs[Long]("distinctCoauthorCount"),
    row.getAs[Long]("totalCoauthorOccurrences"),
    row.getAs[Double]("averageCoauthorsPerPaper"),
    row.getAs[Long]("maximumCoauthorsOnOnePaper"),
    row.getAs[Seq[String]]("maximumCoauthorsWorkIds"),
    row.getAs[Long]("maximumCoauthorsWorkCount"),
    row.getAs[Double]("weightedDegree")
  )

  private val w2Stats: Map[String, S] = Map(
    "A" -> S(1, 2, 2, 2.0, 2, Seq("w3"), 1, 2),
    "B" -> S(2, 4, 4, 2.0, 2, Seq("w3", "w8"), 2, 4),
    "C" -> S(1, 2, 2, 2.0, 2, Seq("w4"), 1, 2),
    "D" -> S(2, 4, 4, 2.0, 2, Seq("w3", "w4"), 2, 4),
    "E" -> S(2, 4, 4, 2.0, 2, Seq("w4", "w7"), 2, 4),
    "G" -> S(1, 2, 2, 2.0, 2, Seq("w7"), 1, 2),
    "H" -> S(1, 2, 2, 2.0, 2, Seq("w7"), 1, 2),
    "U1" -> S(1, 2, 2, 2.0, 2, Seq("w8"), 1, 2),
    "K1" -> S(1, 2, 2, 2.0, 2, Seq("w8"), 1, 2),
    "U2" -> S(1, 1, 1, 1.0, 1, Seq("w9"), 1, 1),
    "K2" -> S(1, 1, 1, 1.0, 1, Seq("w9"), 1, 1)
  )

  private val expectedStats: Map[(String, String), S] =
    Map(
      (W1, "A") -> S(2, 2, 3, 1.5, 2, Seq("w1"), 1, 3),
      (W1, "B") -> S(2, 2, 3, 1.5, 2, Seq("w1"), 1, 3),
      (W1, "C") -> S(1, 2, 2, 2.0, 2, Seq("w1"), 1, 2)
    ) ++ w2Stats.map { case (p, s) => (W2, p) -> s } ++
      (w2Stats - "A" - "B" - "C").map { case (p, s) => (WA, p) -> s } ++ Map(
        (WA, "A") -> S(3, 3, 5, 5.0 / 3.0, 2, Seq("w1", "w3"), 2, 5),
        (WA, "B") -> S(4, 5, 7, 1.75, 2, Seq("w1", "w3"), 3, 7),
        (WA, "C") -> S(2, 4, 4, 2.0, 2, Seq("w1", "w4"), 2, 4)
      )

  fixtureTest("job 3: P, C, T, A, M, M works, W per researcher and window, by hand") {
    val rows = chain.j3.stats.collect()
    val actual = rows.map { x =>
      (x.getAs[String]("window"), person(x.getAs[String]("researcherId"))) -> statsOf(x)
    }.toMap
    assert(actual.keySet == expectedStats.keySet, "3 researchers in W1, 11 in W2, 11 in WA")
    expectedStats.foreach { case (k, exp) =>
      val got = actual(k)
      assert(close(got.a, exp.a), s"$k averageCoauthorsPerPaper ${got.a} != ${exp.a}")
      assert(got.copy(a = exp.a) == exp, s"$k")
    }
  }

  fixtureTest("job 3: W_r equals T_r on consistent data, so no stats violation is emitted") {
    assert(chain.j3.violations.count() == 0L)
    assert(chain.j1.violations.count() == 0L)
  }

  fixtureTest("job 1: researchers per window are those with AUTHORED works in the window") {
    val byWindow = chain.vertices
      .collect()
      .groupBy(_.getAs[String]("window"))
      .map { case (w, rs) => w -> rs.map(x => person(x.getAs[String]("researcherId"))).toSet }
    assert(byWindow(W1) == Set("A", "B", "C"))
    assert(byWindow(W2) == r.keySet)
    assert(byWindow(WA) == r.keySet)
  }

  /**
   * Job 9, comparison W1 > W2. Present in both: S = {A, B, C}; the eight others are TO_ONLY. A: P 2
   * -> 1 (delta -1), C 2 -> 2 (0), average 1.5 -> 2.0 (+0.5). B: C 2 -> 4 (+2). Component of A: in
   * W1 {A,B,C} (size 3); in W2 {A,B,C,D,E,G,H,U1,K1} (size 9; U2-K2 is separate), so the size delta
   * is 6 and the overlap restricted to S is {A,B,C} / {A,B,C} = 1.0 for A, B, and C.
   */
  fixtureTest("job 9: presence, deltas, and component overlap for W1 > W2, by hand") {
    val ctx = FixtureSpark.ctx
    val j4 = ComponentsJob.run(chain.vertices, chain.j2.edges, 20, 2, ctx)
    val j6 = CommunitiesJob.run(
      chain.vertices,
      chain.j2.edges,
      j4.membership,
      LabelPropagation.Params(50, 2, 11L, 0.5),
      20,
      ctx
    )
    val j7 = BridgeJob.run(
      chain.vertices,
      chain.j2.edges,
      j6.membership,
      chain.j3.stats,
      SparkJobSettings.SupportedBridgeMeasure,
      ctx
    )
    val changes = TemporalJob
      .run(
        chain.vertices,
        chain.j3.stats,
        j4.membership,
        j6.membership,
        j7.metrics,
        chain.windows,
        Vector(WindowComparison(W1, W2)),
        ctx
      )
      .collect()
    assert(changes.length == 11)
    val by = changes.map(x => person(x.getAs[String]("researcherId")) -> x).toMap
    assert(by.filter(_._2.getAs[String]("presence") == "BOTH").keySet == Set("A", "B", "C"))
    assert(by.values.forall(_.getAs[String]("window") == W2))
    assert(by.values.forall(_.getAs[String]("comparisonId") == s"$W1>$W2"))
    val a = by("A")
    assert(a.getAs[Long]("publicationCountFrom") == 2L && a.getAs[Long]("publicationCountTo") == 1L)
    assert(a.getAs[Long]("publicationCountDelta") == -1L)
    assert(a.getAs[Long]("distinctCoauthorCountDelta") == 0L)
    assert(close(a.getAs[Double]("averageCoauthorsPerPaperDelta"), 0.5))
    assert(a.getAs[Long]("componentSizeFrom") == 3L && a.getAs[Long]("componentSizeTo") == 9L)
    assert(a.getAs[Long]("componentSizeDelta") == 6L)
    assert(by("B").getAs[Long]("distinctCoauthorCountDelta") == 2L)
    Seq("A", "B", "C").foreach(p =>
      assert(close(by(p).getAs[Double]("componentOverlapJaccard"), 1.0))
    )
    val d = by("D")
    assert(d.getAs[String]("presence") == "TO_ONLY")
    assert(d.isNullAt(d.fieldIndex("publicationCountFrom")))
    assert(d.isNullAt(d.fieldIndex("publicationCountDelta")), "a missing side is null, not zero")
    assert(d.isNullAt(d.fieldIndex("componentOverlapJaccard")))
  }

  // ------------------------------------------------------------------ Phase 11 repair R1

  /**
   * The pre-R1 data: w3 carries two A slots (m:a3 "Ada", m:a4 "A. Ada") and ER ACCEPTED a3-a4 and
   * a4-a5, so the candidate cluster is {a1, a2, a3, a4, a5} and holds two slots of one DBLP work.
   * Rule spark-identity-cluster-v2 refuses the merge: the whole cluster is contradicted, so each of
   * its five mentions is its own researcher (A1..A5) with CLUSTER_SAME_SOURCE_WORK_MENTIONS, and
   * the a3-a4 pair is a real coauthor edge A3-A4, never a dropped self pair.
   *
   * By hand. Researchers: A1..A5 (singletons) and B, C, D, E (merged), G, H, U1, U2, K1, K2
   * (singletons) = 15; MERGED 4, SINGLETON 11. Edges: W1 A1-B, A1-C, B-C (w1, 2001), A2-B (w2,
   * 2002) = 4. W2: w3 gives A3-A4, A3-B, A3-D, A4-B, A4-D, B-D (2003), plus the ten edges of w4,
   * w7, w8, w9 = 16. WA: W1's 4 plus W2's 16 = 20. Pair counters: 22 candidates read; windowed rows
   * W1 4 + W2 16 + WA 20 = 40, all mapped; no self pair; no within-work duplicate.
   */
  private val r1Works = works.map {
    case w if w.id == "w3" =>
      w.copy(authors = Seq("m:a3" -> "Ada", "m:a4" -> "A. Ada", "m:b3" -> "Bo", "m:d1" -> "Di"))
    case w => w
  }
  private val r1Decisions =
    decisions.filterNot(_ == Decision("m:a3", "m:a5", acc)) ++
      Seq(Decision("m:a3", "m:a4", acc), Decision("m:a4", "m:a5", acc))

  private val r1: Map[String, String] =
    (r - "A") ++ (1 to 5).map(i => s"A$i" -> FixtureCollab.researcherOf(s"m:a$i"))
  private val r1Person: Map[String, String] = r1.map(_.swap)

  private lazy val r1Chain =
    FixtureCollab.run(FixtureSpark.spark, r1Works, r1Decisions, windows, 2, 2)

  fixtureTest("R1: two slots of one work never merge; the whole cluster is 5 singletons") {
    val rows = r1Chain.identity.researchers.collect()
    val byPerson = rows.map(x => r1Person(x.getAs[String]("researcherId")) -> x).toMap
    assert(byPerson.keySet == r1.keySet, "15 researchers")
    (1 to 5).map(i => s"A$i").foreach { p =>
      val x = byPerson(p)
      assert(x.getAs[Seq[String]]("mentionIds") == Seq(s"m:a${p.drop(1)}"), p)
      assert(x.getAs[String]("resolutionStatus") == "SINGLETON", p)
      assert(x.getAs[Seq[String]]("reasonCodes").contains("CLUSTER_SAME_SOURCE_WORK_MENTIONS"), p)
    }
    assert(
      byPerson("B").getAs[Seq[String]]("mentionIds").toSet == Set("m:b1", "m:b2", "m:b3", "m:b4")
    )
    assert(
      !byPerson("B").getAs[Seq[String]]("reasonCodes").contains("CLUSTER_SAME_SOURCE_WORK_MENTIONS")
    )
    val status = rows.groupBy(_.getAs[String]("resolutionStatus")).map { case (k, v) =>
      k -> v.length
    }
    assert(status == Map("MERGED" -> 4, "SINGLETON" -> 11))
    assert(r1Chain.identity.stats("clustersWithSameSourceWorkMentions") == 1L)
  }

  fixtureTest("R1: the a3-a4 pair is a real A3-A4 edge, never a dropped self pair") {
    def edges(window: String): Map[Set[String], (Long, Int, Int)] =
      r1Chain.j2.edges
        .where(s"window = '$window'")
        .collect()
        .map { x =>
          Set(r1Person(x.getAs[String]("researcherA")), r1Person(x.getAs[String]("researcherB"))) ->
            (
              (
                x.getAs[Long]("jointPublicationCount"),
                x.getAs[Int]("firstCollaborationYear"),
                x.getAs[Int]("lastCollaborationYear")
              )
            )
        }
        .toMap
    val w1 = Map(
      e("A1", "B", 1, 2001, 2001),
      e("A1", "C", 1, 2001, 2001),
      e("B", "C", 1, 2001, 2001),
      e("A2", "B", 1, 2002, 2002)
    )
    val w2 = (w2Edges - Set("A", "B") - Set("A", "D")) ++ Map(
      e("A3", "A4", 1, 2003, 2003),
      e("A3", "B", 1, 2003, 2003),
      e("A3", "D", 1, 2003, 2003),
      e("A4", "B", 1, 2003, 2003),
      e("A4", "D", 1, 2003, 2003)
    )
    assert(w2.size == 16)
    assert(edges(W1) == w1)
    assert(edges(W2) == w2)
    assert(edges(WA) == w1 ++ w2)
    assert(r1Chain.j2.edges.count() == 4L + 16L + 20L)
    assert(r1Chain.j2.selfPairs.count() == 0L, "no merge of two slots, so no self pair")
    val st = r1Chain.j2.stats
    assert(st("pairCandidatesRead") == 22L)
    assert(st("windowedPairRows") == 40L, "W1 4 + W2 16 + WA 20")
    assert(st("selfPairsDropped") == 0L)
    assert(st("mappedResearcherPairRows") == 40L)
    assert(st("duplicateWithinWorkCollapsed") == 0L)
    assert(r1Chain.j2.violations.count() == 0L)
  }
}

object CollaborationFixtureSpec {

  /** Expected job 3 values: P, C, T, A, M, M work IDs, M work count, W. */
  final case class S(
      p: Long,
      c: Long,
      t: Long,
      a: Double,
      m: Long,
      mWorks: Seq[String],
      mCount: Long,
      w: Double
  )
}
