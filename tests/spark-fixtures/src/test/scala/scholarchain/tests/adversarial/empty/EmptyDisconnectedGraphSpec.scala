package scholarchain.tests.adversarial.empty

import scholarchain.core.{MatchOutcome, TimeWindow}
import scholarchain.spark.{PathSettings, SparkJobSettings}
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.jobs.{
  BridgeJob,
  CommunitiesJob,
  ComponentsJob,
  CorenessJob,
  PathsJob,
  Reports
}
import scholarchain.spark.jobs.PathsJob.Benchmark
import scholarchain.sparkfixtures.{FixtureCollab, FixtureGraph, FixtureSpark, SparkFixtureSuite}
import scholarchain.sparkfixtures.FixtureCollab.{Decision, Work}
import scholarchain.sparkfixtures.FixtureGraph.Graph
import scholarchain.tests.adversarial.AdversarialChain

/**
 * Phase 11, category 7 (empty and disconnected graphs), test-engineer.
 *
 * Requirement R-EMPTY: zero edges, isolated researchers, many components, a configured window with
 * no data, and an empty Hadoop pair table never crash a job and never emit phantom rows; every
 * output is well-formed with the hand-computed values. Existing fixtures cover one edge-free window
 * of three researchers and a fully empty graph; this suite adds scale in the number of components,
 * an empty configured window in the run summary, and empty pair input through jobs 1 to 3.
 */
class EmptyDisconnectedGraphSpec extends SparkFixtureSuite {

  /**
   * Window 2100-2100: 20 disjoint edges u00-v00 .. u19-v19 and 10 isolated researchers z00 .. z09
   * (50 researchers). Window 2101-2101 is configured but has no researcher and no edge.
   *
   * By hand: 30 components (20 of size 2 named after u_i, 10 singletons); largest fraction 2/50;
   * coreness 1 on every u/v, 0 on every z; 30 communities (a single edge ends as one community
   * named after its smaller member, existing module behaviour), 0 cross edges; bridge: u/v k 1,
   * cross 0, P 0, connected 1; z P null; 20 exact path-length estimates (2 ordered pairs, mean 1,
   * effective diameter 1, max 1). Paths: u00 -> v00 FOUND 1; u00 -> u01 and z00 -> u00 UNREACHABLE.
   * In 2101-2101 every query is ENDPOINT_NOT_IN_WINDOW and the summary reports 0 researchers, 0
   * components, and a null fraction (not NaN, not a division error).
   */
  fixtureTest("R-EMPTY: 30 components with 10 isolated researchers, and an empty window") {
    val spark = FixtureSpark.spark
    val ctx = FixtureSpark.ctx
    val w = "2100-2100"
    def u(i: Int) = f"u$i%02d"
    def v(i: Int) = f"v$i%02d"
    def z(i: Int) = f"z$i%02d"
    val g = Graph(
      w,
      2100,
      2100,
      (0 until 20).flatMap(i => Seq(u(i), v(i))) ++ (0 until 10).map(z),
      (0 until 20).map(i => (u(i), v(i), 1L))
    )
    val vs = FixtureGraph.researchers(spark, Seq(g))
    val es = FixtureGraph.edges(spark, Seq(g))
    import spark.implicits._
    val windows = Seq(
      scholarchain.sparkfixtures.WindowRow(w, 2100, 2100),
      scholarchain.sparkfixtures.WindowRow("2101-2101", 2101, 2101)
    ).toDF()
    val j4 = ComponentsJob.run(vs, es, 20, 2, ctx)
    val j6 =
      CommunitiesJob.run(vs, es, j4.membership, LabelPropagation.Params(50, 2, 11L, 0.5), 20, ctx)
    val j7 = BridgeJob.run(
      vs,
      es,
      j6.membership,
      FixtureGraph.degrees(spark, Seq(g)),
      SparkJobSettings.SupportedBridgeMeasure,
      ctx
    )
    val j8 = CorenessJob.run(vs, es, 20, 2, ctx)
    val j5 = PathsJob.run(
      vs,
      es,
      j4.membership,
      windows,
      Seq(
        Benchmark("edge", "u00", "v00"),
        Benchmark("apart", "u00", "u01"),
        Benchmark("lone", "z00", "u00")
      ),
      PathSettings(4, 10, 10, 3L, 10, 0.9),
      2,
      ctx
    )

    val comp = FixtureGraph.byResearcher(j4.membership)
    assert(comp.size == 50)
    (0 until 20).foreach { i =>
      Seq(u(i), v(i)).foreach { x =>
        assert(comp((w, x)).getAs[String]("componentId") == s"component:$w:${u(i)}", x)
        assert(comp((w, x)).getAs[Long]("componentSize") == 2L, x)
      }
    }
    (0 until 10).foreach { i =>
      assert(comp((w, z(i))).getAs[String]("componentId") == s"component:$w:${z(i)}")
      assert(comp((w, z(i))).getAs[Long]("componentSize") == 1L)
    }
    assert(j4.components.count() == 30L && j4.violations.count() == 0L)

    val core = FixtureGraph.byResearcher(j8.coreness).map { case ((_, x), r) =>
      x -> r.getAs[Int]("coreness")
    }
    assert(core.count(_._2 == 1) == 40 && core.count(_._2 == 0) == 10)
    assert((0 until 10).forall(i => core(z(i)) == 0))

    val comm = FixtureGraph.byResearcher(j6.membership).map { case ((_, x), r) =>
      x -> r.getAs[String]("communityId")
    }
    (0 until 20).foreach { i =>
      assert(comm(u(i)) == s"community:$w:${u(i)}" && comm(v(i)) == comm(u(i)), u(i))
    }
    assert(j6.communities.count() == 30L && j6.crossEdges.count() == 0L)

    FixtureGraph.byResearcher(j7.metrics).foreach { case ((_, x), r) =>
      assert(r.getAs[Long]("crossCommunityDegree") == 0L, x)
      assert(r.getAs[Long]("distinctCommunitiesConnected") == 1L, x)
      val p = r.fieldIndex("participationCoefficient")
      if (x.startsWith("z")) assert(r.isNullAt(p) && r.getAs[Long]("degree") == 0L, x)
      else assert(r.getDouble(p) == 0.0 && r.getAs[Long]("degree") == 1L, x)
    }

    val q = j5.queries
      .collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("benchmarkId")) -> r)
      .toMap
    assert(q.size == 6, "3 benchmarks x 2 configured windows")
    assert(q((w, "edge")).getAs[String]("status") == PathsJob.Found)
    assert(q((w, "edge")).getAs[Int]("distance") == 1)
    assert(q((w, "edge")).getAs[Seq[String]]("path") == Seq("u00", "v00"))
    assert(q((w, "apart")).getAs[String]("status") == PathsJob.Unreachable)
    assert(q((w, "lone")).getAs[String]("status") == PathsJob.Unreachable)
    Seq("edge", "apart", "lone").foreach { id =>
      assert(q(("2101-2101", id)).getAs[String]("status") == PathsJob.EndpointNotInWindow, id)
    }
    assert(j5.hops.count() == 1L)
    val est = j5.estimates.collect()
    assert(est.length == 20)
    est.foreach { r =>
      assert(r.getAs[Long]("reachablePairsObserved") == 2L)
      assert(close(r.getAs[Double]("averagePathLength"), 1.0))
      assert(r.getAs[Int]("effectiveDiameter") == 1 && r.getAs[Int]("maxObservedDistance") == 1)
      assert(r.getAs[Boolean]("exact"))
    }
    Seq(j5.violations, j6.violations, j7.violations, j8.violations).foreach(x =>
      assert(x.count() == 0L)
    )

    val settings = FixtureSpark.settings(Vector(TimeWindow(2100, 2100), TimeWindow(2101, 2101)))
    val summary = Reports.graphAnalytics(
      settings,
      Map(
        "components" -> j4.components,
        "communities" -> j6.communities,
        "researcher-communities" -> j6.membership,
        "cross-community-edges" -> j6.crossEdges,
        "researcher-bridge-metrics" -> j7.metrics,
        "researcher-coreness" -> j8.coreness
      ),
      Reports.Iterations(
        j4.iterationsByWindow,
        j6.propagation,
        j6.refinementIterationsByWindow,
        j8.iterationsByWindow
      )
    )
    val c = summary("perWindow")(w)("components")
    assert(c("researchers").num == 50.0 && c("componentCount").num == 30.0)
    assert(c("largestComponentSize").num == 2.0)
    assert(close(c("largestComponentFraction").num, 2.0 / 50.0))
    assert(c("singletonResearchers").num == 10.0)
    val cm = summary("perWindow")(w)("communities")
    assert(cm("communityCount").num == 30.0 && cm("singletonCommunities").num == 10.0)
    assert(cm("communitiesOfTwoOrMore").num == 20.0 && cm("crossCommunityEdges").num == 0.0)
    assert(summary("perWindow")(w)("bridges")("participationCoefficientUndefined").num == 10.0)
    assert(summary("perWindow")(w)("coreness")("maxCoreness").num == 1.0)
    val e = summary("perWindow")("2101-2101")
    assert(e("components")("researchers").num == 0.0)
    assert(e("components")("componentCount").num == 0.0)
    assert(e("components")("largestComponentFraction").isNull)
    assert(e("communities")("communityCount").num == 0.0)
    assert(e("coreness")("maxCoreness").num == 0.0)
    assert(ujson.read(ujson.write(summary)) == summary, "the summary is valid JSON")
  }

  /**
   * Empty pair input, single-author works (window 2130-2131): s1 2130 (m:o1 Oda), s2 2131 (m:o2
   * Oda), s3 2130 (m:n1 Nil); o1~o2 ACCEPTED. Hadoop expands no pair, so the pair table is empty.
   * By hand: researchers O (2 works) and N (1); no edge, support, or self-pair row. Stats O: P 2, C
   * 0, T 0, A 0.0, M 0, M works [s1, s2] (both reach M = 0), count 2, W 0.0; N: P 1, C 0, T 0, A
   * 0.0, M 0, [s3], 1, W 0.0. No violation (W = T = 0). Graph jobs: two singleton components,
   * coreness 0, O -> N UNREACHABLE, no estimate.
   */
  fixtureTest("R-EMPTY: an empty pair table with single-author works gives zero-valued stats") {
    val spark = FixtureSpark.spark
    val works = Seq(
      Work("s1", 2130, Seq("m:o1" -> "Oda")),
      Work("s2", 2131, Seq("m:o2" -> "Oda")),
      Work("s3", 2130, Seq("m:n1" -> "Nil"))
    )
    assert(FixtureCollab.pairs(works).isEmpty)
    val chain = AdversarialChain.run(
      spark,
      works,
      Seq(Decision("m:o1", "m:o2", MatchOutcome.Accepted.wire)),
      Seq.empty,
      Vector(TimeWindow(2130, 2131))
    )
    val O = FixtureCollab.researcherOf("m:o1")
    val N = FixtureCollab.researcherOf("m:n1")
    assert(chain.j2.edges.count() == 0L && chain.j2.support.count() == 0L)
    assert(chain.j2.selfPairs.count() == 0L && chain.j2.stats("pairCandidatesRead") == 0L)
    val s = AdversarialChain.byResearcher(chain.j3.stats).map { case ((_, id), r) =>
      id -> (
        (
          r.getAs[Long]("publicationCount"),
          r.getAs[Long]("distinctCoauthorCount"),
          r.getAs[Long]("totalCoauthorOccurrences"),
          r.getAs[Double]("averageCoauthorsPerPaper"),
          r.getAs[Long]("maximumCoauthorsOnOnePaper"),
          r.getAs[Seq[String]]("maximumCoauthorsWorkIds"),
          r.getAs[Long]("maximumCoauthorsWorkCount"),
          r.getAs[Double]("weightedDegree")
        )
      )
    }
    assert(
      s == Map(
        O -> ((2L, 0L, 0L, 0.0, 0L, Seq("s1", "s2"), 2L, 0.0)),
        N -> ((1L, 0L, 0L, 0.0, 0L, Seq("s3"), 1L, 0.0))
      )
    )
    Seq(chain.j1.violations, chain.j2.violations, chain.j3.violations).foreach(v =>
      assert(v.count() == 0L)
    )
    val ctx = FixtureSpark.ctx
    val j4 = ComponentsJob.run(chain.vertices, chain.j2.edges, 20, 2, ctx)
    assert(j4.membership.collect().forall(_.getAs[Long]("componentSize") == 1L))
    assert(j4.membership.count() == 2L)
    val j8 = CorenessJob.run(chain.vertices, chain.j2.edges, 20, 2, ctx)
    assert(j8.coreness.collect().map(_.getAs[Int]("coreness")).toSeq == Seq(0, 0))
    val j5 = PathsJob.run(
      chain.vertices,
      chain.j2.edges,
      j4.membership,
      chain.windows,
      Seq(Benchmark("o-n", O, N)),
      PathSettings(4, 10, 10, 3L, 10, 0.9),
      2,
      ctx
    )
    assert(j5.queries.collect().map(_.getAs[String]("status")).toSeq == Seq(PathsJob.Unreachable))
    assert(j5.estimates.count() == 0L && j5.hops.count() == 0L)
  }

  /**
   * A two-author work mt1 (2140: m:k1 Kit, m:l1 Lev) whose pair candidate is missing (the pair
   * table is empty, for example a truncated J08 output). T_K = T_L = 1 from AUTHORED, but no edge
   * gives W = 0: the disagreement must be reported for both researchers as
   * WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES, and the graph must not invent the edge.
   */
  fixtureTest("R-EMPTY: an empty pair table under multi-author works is reported, not invented") {
    val spark = FixtureSpark.spark
    val works = Seq(Work("mt1", 2140, Seq("m:k1" -> "Kit", "m:l1" -> "Lev")))
    val chain =
      AdversarialChain.run(spark, works, Seq.empty, Seq.empty, Vector(TimeWindow(2140, 2140)))
    val K = FixtureCollab.researcherOf("m:k1")
    val L = FixtureCollab.researcherOf("m:l1")
    assert(chain.j2.edges.count() == 0L)
    val stats = AdversarialChain.byResearcher(chain.j3.stats)
    Seq(K, L).foreach { x =>
      val r = stats(("2140-2140", x))
      assert(r.getAs[Long]("totalCoauthorOccurrences") == 1L)
      assert(r.getAs[Long]("distinctCoauthorCount") == 0L)
      assert(r.getAs[Double]("weightedDegree") == 0.0)
    }
    assert(
      AdversarialChain.codes(chain.j3.violations).toSet == Set(
        ("WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES", K),
        ("WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES", L)
      )
    )
    val j4 = ComponentsJob.run(chain.vertices, chain.j2.edges, 20, 2, FixtureSpark.ctx)
    assert(j4.components.count() == 2L, "K and L stay two singleton components")
  }
}
