package scholarchain.rag.graph

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, EvidenceType, MetricValue, QueryIntent}
import scholarchain.storage.ports.{CollaborationReadError, CollaborationReadPort}

/** CommunityAnalystAgent on the known graph: communities, cross edges, degree versus bridge. */
class CommunityAnalystAgentSpec extends AnyFunSuite {
  import GraphFixtures.*

  private def agent(port: CollaborationReadPort = reads(), o: String = "") =
    new CommunityAnalystAgent(port, graphSettings(o))

  private def comparison(port: CollaborationReadPort = reads(), o: String = "") = {
    val (names, rep) = named("Hub Researcher" -> H, "Bridge Researcher" -> B)
    completed(agent(port, o).run(plan(Vector(QueryIntent.CommunityComparison), names), rep))
  }

  private def bridges(
      names: Vector[(String, String)] = Vector.empty,
      port: CollaborationReadPort = reads()
  ) = {
    val (ns, rep) = named(names*)
    completed(
      agent(port).run(
        plan(
          Vector(QueryIntent.BridgeRanking),
          ns,
          Some(CollaborationMetric.BridgeScore),
          graphLimit = 2
        ),
        rep
      )
    )
  }

  test("community membership, size, cross-community edges, and neighbors are read and cited") {
    val run = comparison()
    val w = run.result.windows.head
    assert(
      w.memberships.map(m => (m.researcherId, m.communityLabel, m.communitySize)) == Vector(
        (H, C1, 5L),
        (B, C2, 3L)
      )
    )
    val c1 = w.communities.find(_.communityLabel == C1).get
    assert(c1.communityKey == key(C1) && c1.internalEdgeCount == 6L)
    assert(
      c1.size.map(_.value).contains("5") && c1.crossCommunityEdgeCount.map(_.value).contains("1")
    )
    assert(
      c1.members.map(_.researcherId) == Vector(H, A1, A2, A3, A4).sorted && !c1.membersTruncated
    )
    assert(
      c1.crossEdges.map(e => (e.communityA, e.communityB, e.jointPublicationCount)).head._3 == 2L
    )
    assert(c1.neighbors.map(n => (n.neighborLabel, n.crossEdgeCount)) == Vector(C2 -> 1))
    val c2 = w.communities.find(_.communityLabel == C2).get
    assert(c2.size.map(_.value).contains("3") && c2.neighbors.map(_.neighborLabel) == Vector(C1))
    // community-level METRIC evidence targets the community ID bound to the label and window
    val size = evidence(run, c1.size.get.evidenceId)
    assert(
      size.evidenceType == EvidenceType.Metric && size.metric.contains(
        CollaborationMetric.CommunitySize
      )
    )
    assert(size.targetId == key(C1) && size.communityId.contains(C1) && size.value.contains("5"))
    // COMMUNITY neighbor evidence: community target, related community label
    val nb = evidence(run, c1.neighbors.head.evidenceId)
    assert(nb.evidenceType == EvidenceType.Community && nb.targetId == key(C1))
    assert(nb.communityId.contains(C1) && nb.relatedCommunityId.contains(C2))
    // membership evidence targets the researcher
    val mem = evidence(run, w.memberships.head.evidenceId)
    assert(
      mem.evidenceType == EvidenceType.Community && mem.targetId == H && mem.communityId.contains(
        C1
      )
    )
    // bridge metrics of the named researchers come with the membership
    assert(
      w.metrics.map(f => (f.subjectId, f.metric, f.value)) == Vector(
        (H, CollaborationMetric.BridgeScore, "0"),
        (B, CollaborationMetric.BridgeScore, "0.5")
      )
    )
    assert(
      w.bridgeRows.map(b =>
        (b.researcherId, b.crossCommunityDegree, b.distinctCommunitiesConnected)
      ) == Vector((H, 0L, 1L), (B, 1L, 2L))
    )
    assert(run.complete, run.missing)
    assertValidEvidence(run)
  }

  test("community labels are untrusted data: kept exactly, encoded in URIs, no extra reads") {
    val port = new RecordingReads(reads())
    val run = comparison(port)
    assert(C2.contains(Injection) && C2.contains("&"))
    val labels =
      run.evidence.flatMap(e => e.communityId.toVector ++ e.relatedCommunityId.toVector).toSet
    assert(labels == Set(C1, C2))
    val cross = run.evidence.filter(_.evidenceType == EvidenceType.CoauthorEdge)
    assert(cross.nonEmpty)
    cross.foreach { e =>
      assert(e.sourceUri.contains(URLEncoder.encode(C2, StandardCharsets.UTF_8)))
      assert(!e.sourceUri.contains(Injection) && !e.sourceUri.contains("& rank=1"))
    }
    val perCommunity =
      Vector("community", "communityMembers", "crossCommunityEdges", "neighboringCommunities")
    assert(port.calls.map(_.method) == "researcherMetrics" +: (perCommunity ++ perCommunity))
  }

  test("bounded community reads report truncation; an exceeded scan bound is missing evidence") {
    val cut = comparison(o = "scholarchain.rag.agents.graph.max-community-members = 2")
    val c1 = cut.result.windows.head.communities.find(_.communityLabel == C1).get
    assert(c1.members.size == 2 && c1.membersTruncated)
    assert(
      cut.missing.exists(m => m.code == MissingCode.Truncated && m.operation == "communityMembers")
    )
    val scan = comparison(reads(limits = Limits.copy(maxNeighborScanEdges = 0)))
    assert(scan.result.windows.head.communities.forall(_.neighbors.isEmpty))
    assert(scan.missing.count(_.code == MissingCode.ScanBoundExceeded) == 2)
  }

  test("high direct degree and high bridge importance are told apart from stored rankings") {
    val run = bridges()
    val w = run.result.windows.head
    def profile(id: String) = w.profiles.find(_.researcherId == id).get
    val hub = profile(H)
    assert(hub.contrast == DegreeBridgeContrast.HighDegreeNotHighBridge)
    assert(
      hub.degreeStanding.status == StandingStatus.InTop && hub.degreeStanding.competitionRank
        .contains(1)
    )
    assert(hub.bridgeStanding.status == StandingStatus.BelowTop)
    assert(
      hub.directDegree.map(_.value).contains("4") && hub.bridgeScore.map(_.value).contains("0")
    )
    assert(hub.bridgeRow.map(_.crossCommunityDegree).contains(0L))
    val bridge = profile(B)
    assert(bridge.contrast == DegreeBridgeContrast.HighBridgeNotHighDegree)
    assert(
      bridge.bridgeStanding.status == StandingStatus.InTop && bridge.degreeStanding.status == StandingStatus.BelowTop
    )
    assert(
      bridge.directDegree.map(_.value).contains("2") && bridge.bridgeScore
        .map(_.value)
        .contains("0.5")
    )
    assert(
      bridge.bridgeRow
        .map(b => (b.crossCommunityDegree, b.distinctCommunitiesConnected, b.bridgeMeasure))
        .contains((1L, 2L, BridgeMeasure))
    )
    val a1 = profile(A1)
    assert(a1.contrast == DegreeBridgeContrast.HighDegreeAndHighBridge)
    assert(a1.bridgeScore.map(_.value).contains(MetricValue.ofDouble(4.0 / 9.0).toOption.get))
    assert(a1.weightedDegree.map(_.value).contains("7"))
    // the degree ranking cuts the A1/A2 tie at 3 coauthors: surfaced
    assert(
      w.rankings
        .find(_.metric == CollaborationMetric.DistinctCoauthorCount)
        .exists(_.tieBeyondLimit)
    )
    assert(w.profiles.head.researcherId == B)
    assertValidEvidence(run)
  }

  test("a named researcher with neither high degree nor high bridge importance is NEITHER_HIGH") {
    val run = bridges(Vector("Quiet Researcher" -> X2))
    val x2 = run.result.windows.head.profiles.find(_.researcherId == X2).get
    assert(x2.contrast == DegreeBridgeContrast.NeitherHigh)
    assert(x2.directDegree.map(_.value).contains("1") && x2.weightedDegree.isEmpty)
  }

  test("without a stored ranking the contrast is UNDETERMINED, never guessed") {
    val failing = new RecordingReads(
      reads(),
      fail = Map("rankResearchers" -> CollaborationReadError.Timeout("rankResearchers", 800L))
    )
    val run = bridges(Vector("Hub Researcher" -> H), failing)
    val hub = run.result.windows.head.profiles.find(_.researcherId == H).get
    assert(hub.contrast == DegreeBridgeContrast.Undetermined)
    assert(hub.degreeStanding.reason.contains("RANKING_UNAVAILABLE"))
    assert(hub.directDegree.map(_.value).contains("4"))
    assert(run.missing.count(_.code == MissingCode.Timeout) == 2)
  }

  test("a tied cutoff with an unknown value is UNDETERMINED; a known tied value counts as high") {
    val r = RankingResult(
      CollaborationMetric.DistinctCoauthorCount,
      W,
      2,
      Vector(
        RankingPosition(1, H, "4", 1, 1L, false, "evidence:v1:a"),
        RankingPosition(2, A1, "3", 2, 2L, true, "evidence:v1:b")
      ),
      8L,
      3,
      StatsVersion,
      Run,
      truncated = true,
      tieBeyondLimit = true
    )
    val m = CollaborationMetric.DistinctCoauthorCount
    assert(GraphReads.standing(m, Some(r), A2, None).status == StandingStatus.Undetermined)
    val tied = GraphReads.standing(m, Some(r), A2, Some("3"))
    assert(
      tied.status == StandingStatus.TiedAtCutoff && tied.competitionRank.contains(
        2
      ) && tied.status.high
    )
    assert(GraphReads.standing(m, Some(r), B, Some("2")).status == StandingStatus.BelowTop)
    assert(
      GraphReads.standing(m, Some(r), B, Some("9")).reason.contains("VALUE_ABOVE_RANKED_CUTOFF")
    )
    val noTie = r.copy(tieBeyondLimit = false)
    assert(GraphReads.standing(m, Some(noTie), B, None).status == StandingStatus.BelowTop)
    val whole = r.copy(truncated = false)
    assert(GraphReads.standing(m, Some(whole), B, None).status == StandingStatus.NotRanked)
  }

  test("an unloaded window is missing evidence for every community read") {
    val (names, rep) = named("Hub Researcher" -> H)
    val p = plan(
      Vector(QueryIntent.CommunityComparison),
      names,
      window = Some(scholarchain.rag.agents.AgentTestSupport.W2010)
    )
    val run = completed(agent().run(p, rep))
    assert(run.result.windows.head.memberships.isEmpty && run.evidence.isEmpty)
    assert(codes(run) == Vector(MissingCode.WindowNotLoaded))
  }
}
