package scholarchain.storage.serving

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures.{
  coauthorEdgeId,
  pairsIn,
  windowOf,
  A,
  B,
  C,
  D,
  E,
  W1,
  W2
}
import scholarchain.storage.fakes.ServingFixtures._
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.ServingTables._

/** Typed DynamoDB reads of the serving tables, after a real load of Spark-shaped rows. */
class DynamoDbCollaborationReadsSpec extends AnyFunSuite {
  private val W = "2001-2004"
  private def comm(r: String) = communityOf(W, r)

  private def loaded(): ServingEnv = {
    val env = new ServingEnv
    assert(env.loader.load(build().directory()).status == StagingStatus.Complete)
    env
  }
  private lazy val env = loaded()
  private lazy val port = env.reads()
  private def ok[A](e: Either[CollaborationReadError, A]): A =
    e.fold(x => fail(x.message), identity)

  test("researcher metrics decode every flat table exactly; an unknown researcher is None") {
    val got = ok(port.researcherMetrics(Vector(C, E), W))
    assert(got.map(_._1) == Vector(C, E) && got(1)._2.isEmpty)
    val m = got.head._2.get
    val s = m.stats.get
    assert(
      s.publicationCount == 2 && s.distinctCoauthorCount == 3 && s.totalCoauthorOccurrences == 3
    )
    assert(
      s.averageCoauthorsPerPaper == 1.5 && s.maximumCoauthorsOnOnePaper == 2 && s.weightedDegree == 3.0
    )
    assert(s.maximumCoauthorsWorkIds == BoundedList(Vector(W2), 1, truncated = false))
    assert(
      s.source.sourceTable == "researcher-collaboration-stats-flat" && s.source.provenance.runId == Run
    )
    assert(s.source.schemaVersion.contains("spark-researcher-collaboration-stats-flat-v1"))
    assert(m.component.get.componentSize == 4 && m.community.get.communityId == comm(C))
    assert(m.community.get.communityKey == CommunityId.of(comm(C), windowOf(W)).toOption.get)
    assert(
      m.bridge.get.participationCoefficient
        .contains(4.0 / 9) && m.bridge.get.crossCommunityDegree == 3
    )
    assert(m.coreness.get.coreness == coreness(W)(C))
    val pc = m.metric(CollaborationMetric.BridgeScore).get
    assert(
      pc.value == MetricValue
        .ofDouble(4.0 / 9)
        .toOption
        .get && pc.sourceColumn == "participationCoefficient"
    )
    assert(m.metric(CollaborationMetric.PublicationCount).get.value == "2")
    assert(m.metric(CollaborationMetric.CommunitySize).isEmpty)
  }

  test("rankings keep Spark's tie fields; truncated when the population is larger") {
    val pub = ok(port.rankResearchers(CollaborationMetric.PublicationCount, W, 5))
    assert(pub.items.map(_.researcherId) == Vector(A, B) && pub.truncated)
    pub.items.foreach { r =>
      assert(
        r.competitionRank == 1 && r.tieCount == 3 && r.tieExtendsBeyondTopK && r.rankedCount == 4 && r.topK == TopK
      )
      assert(r.value == "2" && r.valueLong.contains(2L) && r.valueDouble.isEmpty)
      assert(
        r.sourceTable == "researcher-collaboration-stats" && r.sourceColumn == "publicationCount"
      )
    }
    val deg = ok(port.rankResearchers(CollaborationMetric.DistinctCoauthorCount, W, 2))
    assert(
      deg.items.map(r => (r.researcherId, r.competitionRank, r.tieCount, r.tieExtendsBeyondTopK)) ==
        Vector((C, 1, 1L, false), (A, 2, 2L, true))
    )
    val one = ok(port.rankResearchers(CollaborationMetric.AverageCoauthorsPerPaper, W, 1))
    assert(
      one.items.size == 1 && one.truncated && one.items.head.valueDouble
        .contains(1.5) && one.items.head.value == "1.5"
    )
    assert(
      port
        .rankResearchers(CollaborationMetric.CommunitySize, W, 2)
        .left
        .exists(_.isInstanceOf[InvalidParameters])
    )
    assert(
      port
        .rankResearchers(CollaborationMetric.Coreness, W, 21)
        .left
        .exists(_.isInstanceOf[InvalidParameters])
    )
  }

  test("communities, members, cross-community edges, and neighbors are bounded and exact") {
    val c = ok(port.community(comm(C), W)).get
    assert(c.communitySize == 1 && c.crossCommunityEdgeCount == 3 && c.internalEdgeCount == 0)
    assert(c.metric(CollaborationMetric.CrossCommunityEdgeCount).get.value == "3")
    assert(c.metric(CollaborationMetric.CommunitySize).get.subjectId == c.communityKey)
    val ab = comm(A)
    val m1 = ok(port.communityMembers(ab, W, 1)).get
    assert(m1.items.map(_.researcherId) == Vector(A) && m1.truncated)
    val m2 = ok(port.communityMembers(ab, W, 2)).get
    assert(m2.items.map(_.researcherId) == Vector(A, B) && !m2.truncated)
    val e2 = ok(port.crossCommunityEdges(comm(C), W, 2)).get
    assert(
      e2.items.size == 2 && e2.truncated && e2.items.map(_.edgeId) == e2.items.map(_.edgeId).sorted
    )
    assert(!ok(port.crossCommunityEdges(comm(C), W, 3)).get.truncated)
    val n = ok(port.neighboringCommunities(comm(C), W, 5)).get
    assert(
      n.items.map(x => (x.neighborCommunityId, x.crossEdgeCount)) == Vector(
        ab -> 2,
        comm(D) -> 1
      ) && !n.truncated
    )
    assert(
      n.items.head.edgeIds.total == 2 && n.items.head.edgeIds.truncated && n.items.head.edgeIds.values.size == 1
    )
    assert(n.items.head.neighborCommunityKey == CommunityId.of(ab, windowOf(W)).toOption.get)
    assert(ok(port.neighboringCommunities(comm(C), W, 1)).get.truncated)
    assert(ok(port.community("community:2001-2004:nobody", W)).isEmpty)
    assert(ok(port.communityMembers("community:2001-2004:nobody", W, 2)).isEmpty)
  }

  test("components; a group of the other kind is refused; support works are bounded") {
    val comp = ok(port.component(componentOf(W), W)).get
    assert(
      comp.componentSize == 4 && comp.representativeResearcherId == A && comp.source.sourceTable == "components"
    )
    assert(port.community(componentOf(W), W).left.exists(_.isInstanceOf[InvalidParameters]))
    val ab = coauthorEdgeId(A, B, W)
    val s1 = ok(port.coauthorEdgeSupport(ab, W, 1))
    assert(s1.items.map(_.workId) == Vector(W1, W2).sorted.take(1) && s1.truncated)
    val s = ok(port.coauthorEdgeSupport(ab, W, 5))
    assert(
      s.items.map(w => (w.workId, w.year)) == Vector(W1 -> 2001, W2 -> 2002).sortBy(
        _._1
      ) && !s.truncated
    )
    assert(s.items.exists(_.title.contains("Graphs, \"Quoted\"")))
    assert(s.items.head.source.provenance.sourceDataset == SourceType.Dblp)
    assert(
      port.coauthorEdgeSupport(ab, "2001-2002", 5).left.exists(_.isInstanceOf[InvalidParameters])
    )
  }

  test("a window that is not loaded is WindowNotLoaded with the loaded windows") {
    val r = port.component(componentOf(W), "2003-2004")
    assert(
      r == Left(WindowNotLoaded("2003-2004", Vector("2001-2002", "2001-2004"), ComponentsTable))
    )
    val fresh = new ServingEnv().reads()
    assert(
      fresh.rankResearchers(CollaborationMetric.Coreness, W, 1) == Left(
        WindowNotLoaded(W, Vector.empty, RankingsTable)
      )
    )
  }

  test("parameters are checked before any store call") {
    val e = new ServingEnv
    val p = e.reads()
    Vector(
      p.researcherMetrics(Vector("researcher:v1:nope"), W),
      p.researcherMetrics(Vector(A, A), W),
      p.researcherMetrics(Vector(A), "2001-04"),
      p.community("community:x#y", W),
      p.community("  ", W),
      p.communityMembers(comm(A), W, 0),
      p.coauthorEdgeSupport(A, W, 1)
    ).foreach(r => assert(r.left.exists(_.isInstanceOf[InvalidParameters]), r))
    assert(e.store.calls.isEmpty)
  }

  test("an undecodable or inconsistent stored row refuses the whole read (fail closed)") {
    val e = loaded()
    val metrics = nameOf(ResearcherMetricsTable, e.tables)
    val pk = runScoped(Run, C)
    val sk = metricSk(W, Kind.Stats)
    val item = e.store.item(metrics, pk, sk).get
    e.store.seed(metrics, item ++ Map("stats_publicationCount" -> AttributeValue.S("two")))
    assert(e.reads().researcherMetrics(Vector(A, C), W).left.exists(_.isInstanceOf[Malformed]))
    // A missing member item: the complete list disagrees with communitySize.
    val groups = nameOf(CollaborationGroups, e.tables)
    e.store.tables(groups).remove((runScoped(Run, comm(A)), memberSk(W, B)))
    val r = e.reads().communityMembers(comm(A), W, 5)
    assert(r.left.exists(x => x.isInstanceOf[Malformed] && x.message.contains("communitySize")), r)
    // A forged item of another run under a key of this run.
    val rk = e.store.items(nameOf(MetricRankings, e.tables)).head
    e.store.seed(
      nameOf(MetricRankings, e.tables),
      rk ++ Map("runId" -> AttributeValue.S(SparkRunFixture.UpstreamRunId))
    )
    val metric = CollaborationMetric.fromWire(rk.string("metric").get).get
    assert(
      e.reads()
        .rankResearchers(metric, rk.string("window").get, 2)
        .left
        .exists(_.isInstanceOf[Malformed])
    )
  }

  test("a read slower than serving.read.timeout-ms is a Timeout") {
    val e = loaded()
    val slow = e.reads(new SlowItemStore(e.store, 400), timeoutMillis = 50)
    val r = slow.researcherMetrics(Vector(A), W)
    assert(
      r.left.exists {
        case Timeout(op, 50) => op.startsWith("researcherMetrics"); case _ => false
      },
      r
    )
  }

  test("the in-memory port returns the same records for the same facts") {
    val researchers = Vector(A, B, C, D)
    val metrics = Windows.flatMap(w => ok(port.researcherMetrics(researchers, w)).flatMap(_._2))
    val rankings = for {
      w <- Windows; m <- CollaborationMetric.researcherLevel
      r <- ok(port.rankResearchers(m, w, 20)).items
    } yield r
    val communities = Windows.flatMap(w =>
      ServingFixtures.communities(w).map(ms => ok(port.community(s"community:$w:${ms.min}", w)).get)
    )
    val components = Windows.map(w => ok(port.component(componentOf(w), w)).get)
    val cross = communities
      .filter(_.window == W)
      .flatMap(c => ok(port.crossCommunityEdges(c.communityId, W, 20)).get.items)
      .distinct
    val support = Windows.flatMap(w =>
      pairsIn(w).flatMap { case ((a, b), _) =>
        ok(port.coauthorEdgeSupport(coauthorEdgeId(a, b, w), w, 20)).items
      }
    )
    val mem = new InMemoryCollaborationReads(
      CollaborationSnapshot(
        Windows,
        metrics,
        rankings,
        communities,
        components,
        cross,
        Vector.empty,
        Map.empty,
        support
      ),
      env.portLimits
    )
    assert(mem.researcherMetrics(Vector(C, E), W) == port.researcherMetrics(Vector(C, E), W))
    CollaborationMetric.researcherLevel.foreach(m =>
      Vector(1, 2, 3).foreach(n =>
        assert(mem.rankResearchers(m, W, n) == port.rankResearchers(m, W, n), (m, n))
      )
    )
    Vector(1, 2, 5).foreach { n =>
      assert(mem.communityMembers(comm(A), W, n) == port.communityMembers(comm(A), W, n))
      assert(mem.crossCommunityEdges(comm(C), W, n) == port.crossCommunityEdges(comm(C), W, n))
      assert(
        mem.neighboringCommunities(comm(C), W, n) == port.neighboringCommunities(comm(C), W, n)
      )
      assert(
        mem.coauthorEdgeSupport(coauthorEdgeId(A, B, W), W, n) == port.coauthorEdgeSupport(
          coauthorEdgeId(A, B, W),
          W,
          n
        )
      )
    }
    assert(mem.component(componentOf(W), W) == port.component(componentOf(W), W))
    assert(mem.community(comm(C), "2003-2004").left.exists(_.isInstanceOf[WindowNotLoaded]))
  }
}
