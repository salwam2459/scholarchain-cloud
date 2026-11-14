package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{CoauthorEdgeId, ResearcherId, TimeWindow}
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io.{AuthorPaperRow, EntityRow, MentionRow, PairRow, WorkRow}
import scholarchain.spark.jobs.{CanonicalAuthorshipJob, CoauthorGraphJob, CollaborationStatsJob}

/**
 * Jobs 1 to 3 on the hand-checkable [[KnownGraph]] fixture: pair weights, distinct coauthor counts,
 * self-pair drop after a merge, duplicate-pair aggregation, unresolved-mention preservation, the
 * authorship integrity check, and P_r, C_r, T_r, A_r, M_r, W_r per window. Needs the Spark runtime.
 */
class KnownGraphSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val s = SparkTestSupport.settings
  private val policy = s.identityPolicyVersion

  private def rid(anchor: String): String =
    ResearcherId.identity(policy, s"mention:$anchor").toOption.get
  private lazy val A = rid("a1")
  private lazy val AX = rid("a3x")
  private lazy val B = rid("b1")
  private lazy val C = rid("c1")
  private lazy val C2 = rid("c2")
  private lazy val D = rid("d1")
  private lazy val E = rid("e1")

  final private class Run(
      val identity: IdentityResolution.Output,
      val j1: CanonicalAuthorshipJob.Output,
      val j2: CoauthorGraphJob.Output,
      val j3: CollaborationStatsJob.Output
  )

  private lazy val run: Run = runJobs(KnownGraph.data(SparkTestSupport.spark))

  private def runJobs(d: KnownGraph.Data): Run = {
    val spark = SparkTestSupport.spark
    val windows = Windows.frame(spark, s.windows)
    val identity = IdentityResolution.resolve(
      d.mentions,
      d.decisions,
      IdentityResolution.Settings(
        s.acceptedErPolicyVersion,
        policy,
        s.identityMaxIterations,
        s.checkpointInterval
      )
    )
    val j1 = CanonicalAuthorshipJob.run(
      identity,
      d.works,
      d.authorPaper,
      d.empty,
      d.empty,
      d.empty,
      windows,
      policy,
      SparkTestSupport.ctx
    )
    val j2 = CoauthorGraphJob.run(
      d.pairs,
      identity.mentionIdentity,
      j1.workNodes,
      windows,
      s.coauthorPolicyVersion,
      s.maxRepresentativeWorkIds,
      SparkTestSupport.ctx
    )
    val j3 = CollaborationStatsJob.run(
      j1.authored,
      j2.edges,
      s.maxResponsibleWorkIds,
      SparkTestSupport.ctx
    )
    new Run(identity, j1, j2, j3)
  }

  private def rows(df: DataFrame, window: String): Array[Row] =
    df.where(df(Windows.Label) === window).collect()

  private def canonical(x: String, y: String): (String, String) = if (x < y) (x, y) else (y, x)

  private def edges(window: String): Map[(String, String), Row] =
    rows(run.j2.edges, window)
      .map(r => (r.getAs[String]("researcherA"), r.getAs[String]("researcherB")) -> r)
      .toMap

  test("identity: accepted links merge, the unresolved mention stays its own researcher") {
    SparkTestSupport.requireSparkRuntime(this)
    val researchers =
      run.identity.researchers.collect().map(r => r.getAs[String]("researcherId") -> r).toMap
    assert(researchers.keySet == Set(A, AX, B, C, C2, D, E))
    assert(
      researchers(A).getAs[Seq[String]]("mentionIds") == Seq(
        "mention:a1",
        "mention:a2",
        "mention:a3"
      )
    )
    assert(researchers(AX).getAs[String]("resolutionStatus") == "SINGLETON")
    assert(researchers(A).getAs[String]("resolutionStatus") == "MERGED")
    assert(researchers(A).getAs[String]("displayName") == "Alice")
    assert(researchers(A).getAs[Double]("confidence") == 0.94)
    assert(researchers(C2).getAs[String]("resolutionStatus") == "SINGLETON")
    val c2 = run.identity.mentionIdentity.where("mentionId = 'mention:c2'").head()
    assert(
      c2.getAs[Seq[String]]("reasonCodes") == Seq("HAS_UNRESOLVED_DECISION", "NO_ACCEPTED_DECISION")
    )
    assert(c2.getAs[Long]("decisionsUNRESOLVED") == 1L)
    val e1 = run.identity.mentionIdentity.where("mentionId = 'mention:e1'").head()
    assert(e1.getAs[Seq[String]]("reasonCodes") == Seq("NO_MATCH_CANDIDATE"))
  }

  test("job 1: unresolved mentions are preserved per window with their reason") {
    SparkTestSupport.requireSparkRuntime(this)
    val preserved = run.j1.tables("preserved-mentions")
    assert(
      rows(preserved, "2001-2004").map(_.getAs[String]("mentionId")).sorted.toSeq == Seq(
        "mention:a3x",
        "mention:c1",
        "mention:c2",
        "mention:e1"
      )
    )
    assert(
      rows(preserved, "2001-2002").map(_.getAs[String]("mentionId")).toSeq == Seq("mention:c1")
    )
  }

  test("job 1: authorship edges to missing nodes are counted and emitted, not silently dropped") {
    SparkTestSupport.requireSparkRuntime(this)
    val v = run.j1.violations.where("job = 'j1-authored'").collect()
    val codes = v
      .map(r => (r.getAs[String]("window"), r.getAs[String]("subjectId"), r.getAs[String]("code")))
      .toSet
    assert(codes.contains(("2001-2004", "mention:zz", "AUTHORED_MENTION_UNMAPPED")))
    assert(codes.contains(("2001-2004", "mention:d1", "AUTHORED_WORK_NODE_MISSING")))
    assert(codes.contains(("2001-2004", "mention:d1", "AUTHORED_MENTION_WORK_MISMATCH")))
    assert(codes.contains(("2003-2004", "mention:d1", "AUTHORED_WORK_NODE_MISSING")))
    // Every valid edge points to an existing researcher and work of its window.
    val authored = run.j1.tables("authored")
    assert(authored.where("workId = 'work:w9' or mentionId = 'mention:zz'").count() == 0)
    val windowsResearchers = run.j1.tables("researchers").select("window", "researcherId")
    assert(
      authored
        .select("window", "researcherId")
        .join(windowsResearchers, Seq("window", "researcherId"), "left_anti")
        .count() == 0
    )
    val windowsWorks = run.j1.tables("works").select("window", "workId")
    assert(
      authored
        .select("window", "workId")
        .join(windowsWorks, Seq("window", "workId"), "left_anti")
        .count() == 0
    )
    assert(rows(authored, "2001-2004").length == 12)
  }

  test("job 1: researchers per window are the researchers with AUTHORED edges in that window") {
    SparkTestSupport.requireSparkRuntime(this)
    val r = run.j1.tables("researchers")
    assert(rows(r, "2001-2002").map(_.getAs[String]("researcherId")).toSet == Set(A, B, C))
    assert(
      rows(r, "2003-2004").map(_.getAs[String]("researcherId")).toSet == Set(A, AX, B, C2, D, E)
    )
    assert(
      rows(r, "2001-2004").forall(x =>
        x.getAs[Int]("windowStartYear") == 2001 && x.getAs[Int]("windowEndYear") == 2004
      )
    )
  }

  test("job 2: pair weights, first and last years, and representative works per window") {
    SparkTestSupport.requireSparkRuntime(this)
    val all = edges("2001-2004")
    assert(
      all.keySet == Set(
        canonical(A, B),
        canonical(A, C),
        canonical(B, C),
        canonical(A, AX),
        canonical(AX, B),
        canonical(C2, E)
      )
    )
    val ab = all(canonical(A, B))
    assert(ab.getAs[Long]("jointPublicationCount") == 3L)
    assert(
      ab.getAs[Int]("firstCollaborationYear") == 2001 && ab.getAs[Int](
        "lastCollaborationYear"
      ) == 2003
    )
    // Bounded sample: the first two (max-representative-work-ids = 2) of w1, w2, w3.
    assert(ab.getAs[Seq[String]]("representativeWorkIds") == Seq("work:w1", "work:w2"))
    assert(all(canonical(A, C)).getAs[Long]("jointPublicationCount") == 1L)
    val (lo, hi) = canonical(A, B)
    assert(
      ab.getAs[String]("edgeId") == CoauthorEdgeId
        .of(lo, hi, TimeWindow(2001, 2004), "test-coauthor-policy")
        .toOption
        .get
    )

    val early = edges("2001-2002")
    assert(early(canonical(A, B)).getAs[Long]("jointPublicationCount") == 2L)
    assert(early(canonical(A, B)).getAs[Int]("lastCollaborationYear") == 2002)
    assert(early.keySet == Set(canonical(A, B), canonical(A, C), canonical(B, C)))
    val late = edges("2003-2004")
    assert(
      late.keySet == Set(canonical(A, B), canonical(A, AX), canonical(AX, B), canonical(C2, E))
    )
    assert(late(canonical(A, B)).getAs[Long]("jointPublicationCount") == 1L)
    assert(early(canonical(A, B)).getAs[String]("edgeId") != ab.getAs[String]("edgeId"))
  }

  test("job 2: every edge is in canonical order and the support table holds every joint work") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(run.j2.edges.where("researcherA >= researcherB").count() == 0)
    val (lo, hi) = canonical(A, B)
    val support = run.j2.support
      .where(s"window = '2001-2004' and researcherA = '$lo' and researcherB = '$hi'")
      .collect()
      .map(_.getAs[String]("workId"))
      .sorted
      .toSeq
    assert(support == Seq("work:w1", "work:w2", "work:w3"))
  }

  test("job 2: identity resolution produces no self pair; every w3 slot pair is a real edge") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(run.j2.selfPairs.count() == 0L)
    assert(run.j2.stats("selfPairsDropped") == 0L)
    assert(run.j2.stats("duplicateWithinWorkCollapsed") == 0L)
  }

  test("job 2: a self pair in the mention identity is dropped and the duplicate pair collapses") {
    SparkTestSupport.requireSparkRuntime(this)
    // Defensive path: map a3x to A directly (identity resolution never merges two slots of one
    // work, so this input can only come from a defective identity table).
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val forced = run.identity.mentionIdentity.withColumn(
      "researcherId",
      org.apache.spark.sql.functions
        .when($"mentionId" === "mention:a3x", A)
        .otherwise($"researcherId")
    )
    val j2 = CoauthorGraphJob.run(
      KnownGraph.data(spark).pairs,
      forced,
      run.j1.workNodes,
      Windows.frame(spark, s.windows),
      s.coauthorPolicyVersion,
      s.maxRepresentativeWorkIds,
      SparkTestSupport.ctx
    )
    val self = rows(j2.selfPairs, "2001-2004")
    assert(self.length == 1)
    assert(
      self.head.getAs[String]("researcherId") == A && self.head.getAs[String]("workId") == "work:w3"
    )
    assert(j2.edges.where(s"researcherA = researcherB").count() == 0)
    // (a3, a3x) on w3 (2003), once in each window containing 2003: 2001-2004 and 2003-2004.
    assert(j2.stats("selfPairsDropped") == 2L)
    assert(j2.stats("duplicateWithinWorkCollapsed") == 2L) // (a3,b3)+(a3x,b3) in two windows
    val ab = j2.edges
      .where(s"window = '2001-2004'")
      .collect()
      .map(r => (r.getAs[String]("researcherA"), r.getAs[String]("researcherB")) -> r)
      .toMap
    assert(ab(canonical(A, B)).getAs[Long]("jointPublicationCount") == 3L)
    val v = run.j2.violations
      .collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("code")))
      .toSet
    assert(
      v == Set(("2001-2002", "PAIR_MENTION_A_UNMAPPED"), ("2001-2004", "PAIR_MENTION_A_UNMAPPED"))
    )
  }

  test("job 3: P, C, T, A, M, W and the works responsible for M, per researcher and window") {
    SparkTestSupport.requireSparkRuntime(this)
    val st = rows(run.j3.stats, "2001-2004").map(r => r.getAs[String]("researcherId") -> r).toMap
    def check(
        r: String,
        p: Long,
        c: Long,
        t: Long,
        m: Long,
        w: Double,
        works: Seq[String],
        n: Long
    ): Unit = {
      val x = st(r)
      assert(x.getAs[Long]("publicationCount") == p, s"P of $r")
      assert(x.getAs[Long]("distinctCoauthorCount") == c, s"C of $r")
      assert(x.getAs[Long]("totalCoauthorOccurrences") == t, s"T of $r")
      assert(x.getAs[Long]("maximumCoauthorsOnOnePaper") == m, s"M of $r")
      assert(x.getAs[Double]("weightedDegree") == w, s"W of $r")
      assert(x.getAs[Double]("averageCoauthorsPerPaper") == t.toDouble / p, s"A of $r")
      assert(x.getAs[Seq[String]]("maximumCoauthorsWorkIds") == works, s"M works of $r")
      assert(x.getAs[Long]("maximumCoauthorsWorkCount") == n, s"M work count of $r")
    }
    // A and B: w1 (2 coauthors), w2 (1), w3 (2, AX is a coauthor); M_r = 2 on w1 and w3, capped at 1.
    check(A, 3, 3, 5, 2, 5.0, Seq("work:w1"), 2)
    check(B, 3, 3, 5, 2, 5.0, Seq("work:w1"), 2)
    check(AX, 1, 2, 2, 2, 2.0, Seq("work:w3"), 1)
    check(C, 1, 2, 2, 2, 2.0, Seq("work:w1"), 1)
    check(C2, 1, 1, 1, 1, 1.0, Seq("work:w5"), 1)
    check(E, 1, 1, 1, 1, 1.0, Seq("work:w5"), 1)
    // D: two solo works; M_r = 0 is reached by both, the list is capped at 1 (configured).
    check(D, 2, 0, 0, 0, 0.0, Seq("work:w4"), 2)
    assert(st.size == 7)

    val late = rows(run.j3.stats, "2003-2004").map(r => r.getAs[String]("researcherId") -> r).toMap
    assert(late(A).getAs[Long]("publicationCount") == 1L)
    assert(late(A).getAs[Long]("distinctCoauthorCount") == 2L)
    assert(late(A).getAs[Long]("maximumCoauthorsOnOnePaper") == 2L)
    assert(!late.contains(C))
    assert(run.j3.stats.columns.contains("metricVersion"))
    assert(!run.j3.stats.columns.exists(_.toLowerCase.contains("score")))
  }

  test("job outputs read twice are checkpointed: their plans start from the checkpoint") {
    SparkTestSupport.requireSparkRuntime(this)
    Seq(
      "mentionIdentity" -> run.identity.mentionIdentity,
      "researchers" -> run.identity.researchers,
      "authored" -> run.j1.authored,
      "edges" -> run.j2.edges,
      "stats" -> run.j3.stats
    ).foreach { case (name, df) =>
      val plan = df.queryExecution.analyzed
      assert(plan.isInstanceOf[org.apache.spark.sql.execution.LogicalRDD], s"$name: $plan")
    }
  }

  test("job 3: W_r = T_r on consistent data, so no stats violation is emitted") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(run.j3.violations.count() == 0)
  }

  test("every output row carries its window and the core provenance shape") {
    SparkTestSupport.requireSparkRuntime(this)
    val tables = run.j1.tables ++ Map(
      "edges" -> run.j2.edges,
      "support" -> run.j2.support,
      "stats" -> run.j3.stats
    )
    tables.foreach { case (name, df) =>
      assert(Seq("window", "windowStartYear", "windowEndYear").forall(df.columns.contains), name)
      assert(
        df.where("window is null or windowStartYear is null or windowEndYear is null").count() == 0,
        name
      )
      assert(df.schema("provenance").dataType.simpleString.contains("runId:string"), name)
    }
    assert(run.j2.edges.where(s"provenance.runId != '${SparkTestSupport.ctx.runId}'").count() == 0)
  }

  /**
   * Finding R1: dblp work sw (2001) has p1 "Wei Wang" (slot 1) and p2 "Wen Wang" (slot 2); the
   * OpenAlex mention q1 is on the OpenAlex record of the paper. ER accepts p1~q1 and p2~q1 and says
   * nothing about p1~p2. The ACCEPTED component {p1, p2, q1} holds two slots of one dblp author
   * list, so it is contradicted: three singleton researchers, and the real p1-p2 coauthor edge is
   * kept instead of being dropped as a self pair.
   */
  test("identity: two slots of one source work in an accepted cluster block the merge") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val h = KnownGraph.runIdH
    def mention(id: String, work: String, src: String, pos: Int, name: String) =
      MentionRow(s"mention:$id", s"work:$work", src, s"key/$work", pos, name, None, None, "snap", h)
    val mentions = Seq(
      mention("p1", "sw", "DBLP", 1, "Wei Wang"),
      mention("p2", "sw", "DBLP", 2, "Wen Wang"),
      mention("q1", "sw-oa", "OPENALEX", 1, "W. Wang")
    )
    val works =
      Seq(WorkRow("work:sw", "DBLP", "key/sw", "Title sw", Some(2001), None, None, 2, "snap", h))
    val authorPaper = mentions
      .filter(_.source == "DBLP")
      .map(x =>
        AuthorPaperRow(x.mentionId, x.workId, "DBLP", "key/sw", x.position, Some(2001), "snap", h)
      )
    val pairs = Seq(
      PairRow(
        "mention:p1",
        "mention:p2",
        "work:sw",
        "DBLP",
        "key/sw",
        Some(2001),
        1,
        2,
        2,
        "snap",
        h
      )
    )
    val decisions =
      Seq(KnownGraph.decision("p1", "q1", "ACCEPTED"), KnownGraph.decision("p2", "q1", "ACCEPTED"))
    val r = runJobs(
      KnownGraph.Data(
        mentions.toDS(),
        works.toDS(),
        authorPaper.toDS(),
        pairs.toDS(),
        decisions.toDS(),
        spark.emptyDataset[EntityRow]
      )
    )
    val ids = r.identity.mentionIdentity.collect().map(x => x.getAs[String]("mentionId") -> x).toMap
    Seq("p1", "p2", "q1").foreach { k =>
      val x = ids(s"mention:$k")
      assert(x.getAs[String]("resolutionStatus") == "SINGLETON", k)
      assert(x.getAs[String]("researcherId") == rid(k), k)
      assert(x.getAs[Seq[String]]("reasonCodes") == Seq("CLUSTER_SAME_SOURCE_WORK_MENTIONS"), k)
    }
    assert(r.identity.stats("researchers") == 3L && r.identity.stats("researchersMerged") == 0L)
    assert(r.identity.stats("clustersWithSameSourceWorkMentions") == 1L)
    assert(r.identity.stats("contradictedClusters") == 1L)
    assert(r.j2.selfPairs.count() == 0L && r.j2.stats("selfPairsDropped") == 0L)
    val e = r.j2.edges.where("window = '2001-2004'").collect()
    assert(e.length == 1)
    assert(
      (e.head.getAs[String]("researcherA"), e.head.getAs[String]("researcherB")) ==
        canonical(rid("p1"), rid("p2"))
    )
    assert(e.head.getAs[Long]("jointPublicationCount") == 1L)
  }
}
