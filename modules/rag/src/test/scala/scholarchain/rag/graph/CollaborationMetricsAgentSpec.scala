package scholarchain.rag.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, EvidenceType, MetricValue, QueryIntent}
import scholarchain.rag.planner.{MetricScope, PlannedStep, PlanStep}
import scholarchain.storage.ports.CollaborationReadError

/** CollaborationMetricsAgent on the known graph: exact stored values, rankings, ties, gaps. */
class CollaborationMetricsAgentSpec extends AnyFunSuite {
  import GraphFixtures.*

  private def agent(
      port: scholarchain.storage.ports.CollaborationReadPort = reads(),
      o: String = ""
  ) =
    new CollaborationMetricsAgent(port, graphSettings(o))

  private def ranking(m: CollaborationMetric, limit: Int = 10) =
    completed(
      agent().run(
        plan(Vector(QueryIntent.ResearcherRanking), metric = Some(m), graphLimit = limit),
        report()
      )
    )

  test("ranking by each researcher-level metric returns the stored positions with exact values") {
    CollaborationMetric.researcherLevel.foreach { m =>
      val run = ranking(m)
      val r = run.result.windows.head.rankings.head
      val stored = rankingsFor(metrics, m)
      assert(r.metric == m)
      assert(r.positions.map(_.researcherId) == stored.map(_.researcherId), m)
      assert(r.positions.map(_.value) == stored.map(_.value), m)
      assert(r.positions.map(_.competitionRank) == stored.map(_.competitionRank), m)
      assert(r.metricVersion == stored.head.metricVersion && r.runId == Run, m)
      assert(r.topK == TopK && r.rankedCount == All.size.toLong, m)
      r.positions.foreach { p =>
        val e = evidence(run, p.evidenceId)
        assert(e.evidenceType == EvidenceType.Metric && e.metric.contains(m))
        assert(e.value.contains(p.value) && e.targetId == p.researcherId)
        assert(e.sourceUri.contains(s"rank=${p.rank}"))
      }
      assertValidEvidence(run)
      // Spark ranked 8 researchers and kept 3: the ranking is not the whole population
      assert(r.truncated && codes(run).contains(MissingCode.Truncated), m)
    }
  }

  test("a tie that extends beyond the returned positions is surfaced, not hidden") {
    // publications: H 5, then A1, A2, A3 tied at 4; Spark keeps 3 positions
    val run = ranking(CollaborationMetric.PublicationCount)
    val r = run.result.windows.head.rankings.head
    assert(r.positions.map(_.value) == Vector("5", "4", "4"))
    assert(r.positions.map(_.competitionRank) == Vector(1, 2, 2))
    assert(r.positions.drop(1).forall(p => p.tieCount == 3L && p.tieExtendsBeyondTopK))
    assert(r.tieBeyondLimit)
    assert(codes(run).contains(MissingCode.TieBeyondLimit))
    // the tied researchers kept are the two smallest IDs (order inside a tie is by ID)
    assert(r.positions.drop(1).map(_.researcherId) == Vector(A1, A2, A3).sorted.take(2))
  }

  test("a tie inside the requested limit is not reported as beyond it") {
    // distinct coauthors: H 4, A1 3, A2 3 (tieCount 2), A3, B, X1 at 2 beyond top K
    val run = ranking(CollaborationMetric.DistinctCoauthorCount, limit = 3)
    val r = run.result.windows.head.rankings.head
    assert(r.positions.map(_.value) == Vector("4", "3", "3"))
    assert(!r.tieBeyondLimit && !codes(run).contains(MissingCode.TieBeyondLimit))
    // limit 2 cuts the A1/A2 tie: now it extends beyond what was returned
    val cut = ranking(CollaborationMetric.DistinctCoauthorCount, limit = 2)
    assert(cut.result.windows.head.rankings.head.tieBeyondLimit)
  }

  test("Double metrics keep the exact stored binary value, never a rounded form") {
    val (names, rep) = named("Hub Researcher" -> H)
    val run = completed(agent().run(plan(Vector(QueryIntent.MaximumTeamSize), names), rep))
    val w = run.result.windows.head
    val avg = w.subjectMetrics.find(_.metric == CollaborationMetric.AverageCoauthorsPerPaper).get
    val exact = MetricValue.ofDouble(2.0 / 3.0).toOption.get
    assert(avg.value == exact)
    assert(exact == "0.66666666666666662965923251249478198587894439697265625")
    assert(avg.value != (2.0 / 3.0).toString)
    assert(new java.math.BigDecimal(avg.value).compareTo(new java.math.BigDecimal(2.0 / 3.0)) == 0)
    assert(evidence(run, avg.evidenceId).value.contains(exact))
    val max = w.subjectMetrics.find(_.metric == CollaborationMetric.MaximumCoauthorsOnOnePaper).get
    assert(max.value == "6" && max.metricVersion == StatsVersion && max.runId == Run)
    assert(max.sourceTable == "researcher-collaboration-stats")
    assert(max.sourceColumn == "maximumCoauthorsOnOnePaper")
    // the largest-team works are cited, and Spark's cut of that list is reported
    val works = w.maxTeamWorks.head
    assert(works.workIds == Vector(work(900), work(901)) && works.truncated && works.total == 3)
    works.evidenceIds.foreach(id =>
      assert(evidence(run, id).evidenceType == EvidenceType.SourceRecord)
    )
    assert(
      run.missing.exists(m => m.code == MissingCode.Truncated && m.operation.contains("works"))
    )
    assertValidEvidence(run)
  }

  test("the bridge score's evidence names the Spark column and metric version it came from") {
    val run = ranking(CollaborationMetric.BridgeScore)
    val top = run.result.windows.head.rankings.head.positions.head
    assert(top.researcherId == B && top.value == "0.5")
    val e = evidence(run, top.evidenceId)
    assert(e.sourceUri.contains("column=participationCoefficient"))
    assert(e.sourceUri.contains(s"metricVersion=$BridgeVersion"))
    val second = run.result.windows.head.rankings.head.positions(1)
    assert(
      second.researcherId == A1 && second.value == MetricValue.ofDouble(4.0 / 9.0).toOption.get
    )
  }

  test("component lookup returns the stored component with its evidence") {
    val (names, rep) = named("Ada One" -> A1)
    val run = completed(agent().run(plan(Vector(QueryIntent.ComponentLookup), names), rep))
    val w = run.result.windows.head
    assert(w.components.map(c => (c.componentId, c.componentSize)) == Vector(Component -> 8L))
    assert(
      w.subjectMetrics.map(f => (f.metric, f.value)) == Vector(
        CollaborationMetric.ComponentSize -> "8"
      )
    )
    assert(evidence(run, w.components.head.evidenceId).sourceUri.contains("componentSize=8"))
    assert(run.complete)
    assertValidEvidence(run)
  }

  test("a window that is not loaded is missing evidence, never an empty or zero result") {
    val (names, rep) = named("Hub Researcher" -> H)
    val p = plan(
      Vector(QueryIntent.ComponentLookup),
      names,
      window = Some(scholarchain.rag.agents.AgentTestSupport.W2010)
    )
    val run = completed(agent().run(p, rep))
    assert(run.result.windows.head.subjectMetrics.isEmpty && run.evidence.isEmpty)
    val m = run.missing.find(_.code == MissingCode.WindowNotLoaded).get
    assert(m.window.contains("2010-2019") && m.detail.contains(W))
  }

  test("a temporal comparison runs every step once per comparison window") {
    import scholarchain.rag.agents.AgentTestSupport.W2010
    val (names, rep) = named("Hub Researcher" -> H)
    val p = plan(Vector(QueryIntent.TemporalComparison), names, comparison = Vector(W2010, TW))
    val run = completed(agent().run(p, rep))
    assert(run.windows == Vector("2010-2019", W))
    assert(run.result.windows.head.subjectMetrics.isEmpty)
    assert(
      run.result.windows(1).subjectMetrics.map(f => f.metric -> f.value) == Vector(
        CollaborationMetric.PublicationCount -> "5",
        CollaborationMetric.DistinctCoauthorCount -> "4",
        CollaborationMetric.WeightedDegree -> "7"
      )
    )
    assert(run.missing.count(_.code == MissingCode.WindowNotLoaded) == 1)
  }

  test("timeouts, store errors, and exceptions become missing evidence") {
    val m = CollaborationMetric.WeightedDegree
    val p = plan(Vector(QueryIntent.ResearcherRanking), metric = Some(m))
    val timeout = new RecordingReads(
      reads(),
      fail = Map("rankResearchers" -> CollaborationReadError.Timeout("rankResearchers", 2000L))
    )
    val t = completed(agent(timeout).run(p, report()))
    assert(t.result.windows.head.rankings.isEmpty && t.evidence.isEmpty)
    assert(codes(t) == Vector(MissingCode.Timeout))
    assert(t.reads.map(_.outcome) == Vector(MissingCode.Timeout))
    val malformed = new RecordingReads(
      reads(),
      fail =
        Map("rankResearchers" -> CollaborationReadError.Malformed("rankResearchers", "bad row"))
    )
    assert(codes(completed(agent(malformed).run(p, report()))) == Vector(MissingCode.Malformed))
    val boom = new RecordingReads(reads(), throwOn = Set("rankResearchers"))
    assert(codes(completed(agent(boom).run(p, report()))) == Vector(MissingCode.StoreException))
  }

  test("an absent stored value is missing evidence, never zero") {
    val (names, rep) = named("Spare" -> A4)
    val noStats = metrics.map(r => if (r.researcherId == A4) r.copy(stats = None) else r)
    val p =
      plan(Vector(QueryIntent.ResearcherRanking), names, Some(CollaborationMetric.PublicationCount))
    val run = completed(agent(reads(noStats)).run(p, rep))
    assert(run.result.windows.head.subjectMetrics.isEmpty)
    assert(run.missing.exists(x => x.code == MissingCode.ValueAbsent && x.subjectId.contains(A4)))
    val unknown = named("Nobody" -> scholarchain.rag.agents.AgentTestSupport.researcherId("nobody"))
    val run2 =
      completed(agent().run(plan(Vector(QueryIntent.ComponentLookup), unknown._1), unknown._2))
    assert(codes(run2).contains(MissingCode.NoStoredRow))
  }

  test("only RESOLVED researchers are read; ambiguous names are reported, not guessed") {
    val port = new RecordingReads(reads())
    val rep = report(ambiguousName("J. Smith"))
    val run =
      completed(agent(port).run(plan(Vector(QueryIntent.ComponentLookup), Vector("J. Smith")), rep))
    assert(port.calls.isEmpty)
    assert(codes(run).toSet == Set(MissingCode.SubjectNotResolved, MissingCode.NoResolvedSubjects))
    assert(run.missing.head.detail.contains("AMBIGUOUS"))
  }

  test("the store-read bound stops further reads and reports them") {
    val (names, rep) = named("Hub Researcher" -> H)
    val port = new RecordingReads(reads())
    val p = plan(Vector(QueryIntent.ResearcherRanking), names, Some(CollaborationMetric.Coreness))
    val run =
      completed(agent(port, "scholarchain.rag.agents.graph.max-store-reads = 1").run(p, rep))
    assert(port.calls.map(_.method) == Vector("rankResearchers"))
    assert(codes(run).contains(MissingCode.ReadBoundExceeded))
    assert(run.reads.map(_.outcome).last == MissingCode.ReadBoundExceeded)
  }

  test("plans that are invalid, over bounds, tampered, or mismatched are refused before any read") {
    val port = new RecordingReads(reads())
    val a = agent(port)
    val p = plan(Vector(QueryIntent.ResearcherRanking), metric = Some(CollaborationMetric.Coreness))
    val tampered = p.copy(steps =
      p.steps :+ PlannedStep(
        Some(QueryIntent.ResearcherRanking),
        p.plan.operations.head,
        PlanStep.MetricRead(CollaborationMetric.CommunitySize, MetricScope.Ranking)
      )
    )
    assert(refused(a.run(tampered, report())) == Vector("GRAPH_PLAN_NOT_ALLOWLISTED"))
    val over = plan(
      Vector(QueryIntent.ResearcherRanking),
      metric = Some(CollaborationMetric.Coreness),
      graphLimit = 51
    )
    assert(refused(a.run(over, report())).contains("GRAPH_PLAN_OVER_BOUNDS"))
    val invalid = p.copy(plan = p.plan.copy(schemaVersion = "query-plan-v1"))
    assert(refused(a.run(invalid, report())) == Vector("GRAPH_PLAN_INVALID"))
    val (names, rep) = named("Hub Researcher" -> H)
    val withNames = plan(Vector(QueryIntent.ComponentLookup), names)
    assert(refused(a.run(withNames, report())) == Vector("GRAPH_RESOLUTION_MISMATCH"))
    val forged = report(
      resolvedName("Hub Researcher", H).copy(status =
        scholarchain.rag.resolver.ResolutionStatus.Ambiguous
      )
    )
    assert(refused(a.run(withNames, forged)) == Vector("GRAPH_RESOLUTION_MISMATCH"))
    assert(refused(a.run(null, rep)) == Vector("GRAPH_PLAN_INVALID"))
    assert(port.calls.isEmpty)
  }

  test("a stored ranking value that is not canonical drops the ranking with no orphan evidence") {
    val m = CollaborationMetric.WeightedDegree
    val snap = snapshot()
    val bad = snap.rankings.map(r => if (r.metric == m && r.rank == 3) r.copy(value = "6.0") else r)
    val port = new scholarchain.storage.serving.InMemoryCollaborationReads(
      snap.copy(rankings = bad),
      Limits
    )
    val run = completed(
      agent(port).run(plan(Vector(QueryIntent.ResearcherRanking), metric = Some(m)), report())
    )
    assert(run.result.windows.head.rankings.isEmpty && run.evidence.isEmpty)
    assert(codes(run).contains(MissingCode.EvidenceInvalid))
  }
}
