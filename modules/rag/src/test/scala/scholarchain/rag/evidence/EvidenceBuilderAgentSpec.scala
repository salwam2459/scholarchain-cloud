package scholarchain.rag.evidence

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.agents.AgentTestSupport.W2020
import scholarchain.rag.graph.{CommunitiesResult, GraphAgentOutcome, GraphFixtures, MissingCode}
import scholarchain.rag.resolver.ResolutionStatus
import scholarchain.rag.semantic.{SemanticFixtures, SemanticOutcome}
import scholarchain.storage.ports.CollaborationReadError

/** EvidenceBuilderAgent: bounded, deduplicated, valid v2 bundles with separate sections. */
class EvidenceBuilderAgentSpec extends AnyFunSuite {
  import EvidenceFixtures.*
  import GraphFixtures.{A1, B, H, X1}

  test("it assembles a valid v2 bundle: identity, metrics, paths, communities, works, semantics") {
    val a = build()
    assertValidBundle(a)
    assert(a.policyVersion == "evidence-assembly-v1" && a.queryId == "q-evidence-1")
    val cats = a.deterministic.map(_.category).distinct
    Vector(
      EvidenceCategory.IdentityResolved,
      EvidenceCategory.Metric,
      EvidenceCategory.GraphPath,
      EvidenceCategory.Community,
      EvidenceCategory.CoauthorEdge,
      EvidenceCategory.GraphRecord,
      EvidenceCategory.PublicationSupport
    ).foreach(c => assert(cats.contains(c), c))
    // canonical IDs and identity-resolution confidence, cited by identity evidence
    assert(
      a.identities.map(i => (i.requestedName, i.status, i.researcherId)) == Vector(
        (HubName, ResolutionStatus.Resolved, Some(H)),
        (XName, ResolutionStatus.Resolved, Some(X1))
      )
    )
    a.identities.flatMap(_.candidates).foreach { c =>
      assert(c.identityConfidence == 1.0 && c.evidenceId.exists(a.contains))
      val item = a.bundle.items.find(i => c.evidenceId.contains(i.evidenceId)).get
      assert(item.evidenceType == EvidenceType.SourceRecord && item.targetId == c.researcherId)
      assert(
        item.sourceUri.startsWith("graph:RESEARCHER?") && item.sourceUri
          .contains("identityConfidence=1&")
      )
      assert(item.text.contains(c.displayName), "the display name is the item's untrusted text")
    }
    assert(
      a.supporting(GraphRequirement.IdentityOf(H)).map(_.category) == Vector(
        EvidenceCategory.IdentityResolved
      )
    )
    // graph facts
    assert(a.supporting(GraphRequirement.PathOf(Vector(H, A1, B, X1), W2020)).size == 1)
    assert(
      a.supporting(GraphRequirement.MetricOf(H, CollaborationMetric.DistinctCoauthorCount, W2020))
        .map(_.item.value) == Vector(Some("4"))
    )
    assert(a.supporting(GraphRequirement.MembershipOf(H, GraphFixtures.C1, W2020)).size == 1)
    assert(
      a.supporting(GraphRequirement.CoauthorEdgeOf(GraphFixtures.edgeBetween(H, A1).graphEdgeId))
        .size == 1
    )
    // semantic context: present, TEXT_CHUNK only, after every deterministic item
    assert(a.semantic.nonEmpty && a.semantic.forall(_.item.evidenceType == EvidenceType.TextChunk))
    assert(a.deterministic.forall(_.item.evidenceType != EvidenceType.TextChunk))
    // priority order
    val ps = a.deterministic.map(_.category.priority)
    assert(ps == ps.sorted)
    // provenance of the bundle
    val p = a.bundle.provenance
    assert(
      p.producer == EvidenceBuilderAgent.Producer && p.policyVersion.contains(
        "evidence-assembly-v1"
      )
    )
    assert(p.sourceRecordId == "q-evidence-1" && p.runId == GraphFixtures.Run)
    assert(p.derivedFrom == a.sourceRuns)
    assert(!a.bundle.truncated && a.truncations.isEmpty)
    assert(a.budget.items == a.bundle.items.size && a.budget.tokens <= a.budget.maxTokens)
    assert(
      a.stageVersions == Vector(
        "researcher-resolution-v1",
        "collaboration-metrics-v1",
        "path-finder-v1",
        "community-analyst-v1",
        "semantic-context-agent-v1",
        "evidence-assembly-v1"
      )
    )
  }

  test(
    "a semantic item never lands in the deterministic section, even when a graph run carries one"
  ) {
    val ep = plan()
    val sem = semanticOf(semanticRun(ep))
    val planted = sem.evidence.head.item
    assert(DeterministicEvidence.fromGraph(planted, "collaboration-metrics-v1").isLeft)
    val runs = graphRuns(ep)
    val tampered = runs.copy(metrics = runs.metrics.map {
      case GraphAgentOutcome.Completed(r) =>
        GraphAgentOutcome.Completed(r.copy(evidence = r.evidence :+ planted))
      case other => other
    })
    val a = build(ep, graph = Some(tampered), semantic = Some(None))
    assertValidBundle(a)
    assert(
      !a.contains(planted.evidenceId) && a.deterministic.forall(
        _.item.evidenceType != EvidenceType.TextChunk
      )
    )
    assert(
      a.gaps.exists(g =>
        g.missing.code == EvidenceGapCode.EvidenceMisplaced && g.stage == "collaboration-metrics-v1"
      )
    )
    // with the real semantic run it is kept, but in the semantic section only
    val b = build(ep, graph = Some(tampered))
    assert(b.semantic.exists(_.evidenceId == planted.evidenceId))
    assert(!b.deterministic.exists(_.evidenceId == planted.evidenceId))
    // in the types: a graph requirement cannot be given semantic evidence
    val req: GraphRequirement =
      GraphRequirement.MetricOf(H, CollaborationMetric.DistinctCoauthorCount, W2020)
    val s = b.semantic.head
    assert(s.item.evidenceType == EvidenceType.TextChunk)
    assertTypeError("GraphRequirement.satisfiedBy(req, s)")
    assertDoesNotCompile("new DeterministicEvidence(s.item, EvidenceCategory.Metric, \"x\")")
    assert(GraphRequirement.satisfiedBy(req, b.supporting(req).head))
  }

  test("duplicates by evidence ID are removed, keeping the first (highest priority)") {
    val ep = plan()
    val runs = graphRuns(ep)
    val paths = runs.paths.collect { case GraphAgentOutcome.Completed(r) => r }.get
    val doubled = runs.copy(communities =
      Some(
        GraphAgentOutcome.Completed(
          paths.copy(
            agentVersion = "community-analyst-v1",
            result = CommunitiesResult(Vector.empty)
          )
        )
      )
    )
    val clean = build(ep, graph = Some(runs.copy(communities = None)), semantic = Some(None))
    val a = build(ep, graph = Some(doubled), semantic = Some(None))
    assert(a.duplicatesRemoved == paths.evidence.size)
    assert(a.bundle.items == clean.bundle.items)
    assert(
      a.deterministic
        .filter(d => paths.evidence.exists(_.evidenceId == d.evidenceId))
        .forall(_.origin == "path-finder-v1")
    )
  }

  test("maxEvidenceItems keeps the highest-priority items and records every cut item") {
    val full = build()
    val ep = plan(maxEvidenceItems = 5)
    val a = build(ep, semantic = Some(Some(semanticRun(ep))))
    assertValidBundle(a)
    assert(a.bundle.items.size == 5 && a.bundle.truncated && a.semantic.isEmpty)
    assert(a.deterministic.map(_.evidenceId) == full.deterministic.take(5).map(_.evidenceId))
    assert(
      a.deterministic.take(2).map(_.category) == Vector.fill(2)(EvidenceCategory.IdentityResolved)
    )
    assert(a.truncations.size == full.bundle.items.size - 5)
    assert(a.truncations.forall(_.reason == TruncationReason.ItemBound))
    assert(a.truncations.map(_.evidenceId) == full.bundle.items.drop(5).map(_.evidenceId))
    assert(a.truncations.takeRight(full.semantic.size).forall(_.category == "SEMANTIC_CONTEXT"))
    assert(build(ep, semantic = Some(Some(semanticRun(ep)))).bundle == a.bundle, "deterministic")
  }

  test(
    "the semantic item bound and the token budget are applied, skipping only what does not fit"
  ) {
    val one = build(overrides = "scholarchain.rag.agents.evidence.max-semantic-items = 1")
    assert(one.semantic.size == 1 && one.semantic.head.contextId == "S1")
    assert(
      one.truncations.nonEmpty && one.truncations.forall(
        _.reason == TruncationReason.SemanticItemBound
      )
    )

    val full = build()
    val detTokens = full.deterministic.map(d => EvidenceBuilderAgent.tokenCost(d.item, 3)).sum
    val semCosts = full.semantic.map(s => EvidenceBuilderAgent.tokenCost(s.item, 3))
    val smallest = semCosts.min
    val budget = detTokens + smallest
    val a = build(overrides = s"scholarchain.rag.agents.evidence.max-bundle-tokens = $budget")
    assertValidBundle(a)
    assert(a.deterministic.map(_.evidenceId) == full.deterministic.map(_.evidenceId))
    assert(a.budget.tokens <= budget && a.budget.maxTokens == budget)
    assert(
      a.semantic.size == 1 && EvidenceBuilderAgent.tokenCost(a.semantic.head.item, 3) == smallest
    )
    assert(a.truncations.forall(_.reason == TruncationReason.TokenBudget))
    assert(a.truncations.size == full.semantic.size - 1)
    assert(a.bundle.truncated)
    // the cost rule: UTF-8 bytes of the core JSON over bytes-per-token, rounded up
    val i = full.bundle.items.head
    val bytes = Wire.encode(i).getBytes("UTF-8").length
    assert(EvidenceBuilderAgent.tokenCost(i, 3) == (bytes + 2) / 3)
  }

  test("unresolved names, refused or missing stages, and graph gaps are recorded explicitly") {
    val ep = plan(names = Vector(HubName, "Jie Liu"))
    val r = resolution(resolved(HubName, "hub"), ambiguous("Jie Liu", "jl1", "jl2"))
    val a = build(ep, r, semantic = Some(None))
    assertValidBundle(a)
    val jie = a.identities.find(_.requestedName == "Jie Liu").get
    assert(
      jie.status == ResolutionStatus.Ambiguous && jie.researcherId.isEmpty && jie.candidates.size == 2
    )
    assert(
      jie.candidates.forall(c => c.identityConfidence == 0.95 && c.evidenceId.exists(a.contains))
    )
    assert(a.deterministic.count(_.category == EvidenceCategory.IdentityCandidate) == 2)
    assert(
      a.gaps.exists(g =>
        g.missing.code == EvidenceGapCode.IdentityNotResolved && g.missing.detail.contains(
          "Jie Liu"
        )
      )
    )
    // the graph agents' own gaps are carried with their stage
    assert(
      a.gaps.exists(g =>
        g.stage == "path-finder-v1" && g.missing.code == MissingCode.PathNeedsTwoResearchers
      ) ||
        a.gaps.exists(g => g.missing.code == MissingCode.SubjectNotResolved)
    )
    // the plan has vector steps and no semantic run was given
    assert(
      a.gaps.exists(g =>
        g.missing.code == EvidenceGapCode.StageNotRun && g.stage == "semantic-context"
      )
    )

    val refusedRuns = GraphRuns(
      Some(
        GraphAgentOutcome
          .Refused("q-evidence-1", "collaboration-metrics-v1", Vector("GRAPH_PLAN_INVALID"))
      ),
      None,
      None
    )
    val b = build(
      graph = Some(refusedRuns),
      semantic = Some(
        Some(
          SemanticOutcome.Refused(
            "q-evidence-1",
            "semantic-context-agent-v1",
            Vector("SEMANTIC_PLAN_INVALID")
          )
        )
      )
    )
    assert(b.gaps.count(_.missing.code == EvidenceGapCode.StageRefused) == 2)
    assert(b.gaps.count(_.missing.code == EvidenceGapCode.StageNotRun) == 2)

    val other = semanticRun(plan(queryId = "another-query"))
    val c = build(semantic = Some(Some(other)))
    assert(c.semantic.isEmpty && c.gaps.exists(_.missing.code == EvidenceGapCode.RunQueryMismatch))
  }

  test("store failures leave identity evidence only, and no evidence at all is an explicit Empty") {
    val failing = new GraphFixtures.RecordingReads(
      GraphFixtures.reads(),
      fail = Vector(
        "researcherMetrics",
        "coauthorsOf",
        "shortestPaths",
        "community",
        "coauthorEdgeSupport"
      )
        .map(_ -> CollaborationReadError.Timeout("read", 50L))
        .toMap
    )
    val ep = plan()
    val a = build(ep, graph = Some(graphRuns(ep, port = failing)), semantic = Some(None))
    assert(a.deterministic.forall(_.category == EvidenceCategory.IdentityResolved))
    assert(a.gaps.exists(_.missing.code == MissingCode.Timeout))

    val bare = plan(names = Vector.empty, intents = Vector(QueryIntent.SemanticExplanation))
    val empty = builder().build(
      bare,
      resolution(),
      GraphRuns(None, None, None),
      Some(
        SemanticOutcome.Completed(
          semanticOf(
            SemanticFixtures.agent(port = new SemanticFixtures.FailingVectors(None)).run(bare)
          )
        )
      )
    )
    empty match {
      case EvidenceOutcome.Empty(q, ids, gaps, _) =>
        assert(q == "q-evidence-1" && ids.isEmpty && gaps.nonEmpty)
      case other => fail(s"expected Empty, got $other")
    }
  }

  test("the builder refuses an invalid or tampered plan and a resolution for other names") {
    val ep = plan()
    def codes(o: EvidenceOutcome) = o match {
      case EvidenceOutcome.Refused(_, rs) => rs
      case other                          => fail(s"expected a refusal, got $other")
    }
    val g = GraphRuns(None, None, None)
    assert(
      codes(builder().build(null, defaultResolution, g, None)) == Vector(
        EvidenceBuilderAgent.PlanInvalid
      )
    )
    assert(
      codes(builder().build(ep.copy(steps = ep.steps.drop(1)), defaultResolution, g, None)) ==
        Vector(EvidenceBuilderAgent.PlanNotAllowlisted)
    )
    assert(
      codes(builder().build(ep, resolution(resolved(HubName, "hub")), g, None)) ==
        Vector(EvidenceBuilderAgent.ResolutionMismatch)
    )
    assert(
      codes(builder().build(plan(maxEvidenceItems = 101), defaultResolution, g, None)) ==
        Vector(EvidenceBuilderAgent.PlanOverBounds)
    )
  }
}
