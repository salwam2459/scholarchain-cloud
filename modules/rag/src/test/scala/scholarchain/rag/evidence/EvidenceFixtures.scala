package scholarchain.rag.evidence

import scholarchain.core.*
import scholarchain.core.normalization.TextNormalization
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.graph.*
import scholarchain.rag.planner.ExecutionPlan
import scholarchain.rag.resolver.*
import scholarchain.rag.semantic.{SemanticContextRun, SemanticFixtures, SemanticOutcome}
import scholarchain.storage.ports.CollaborationReadPort

/**
 * One query over the known graph of [[GraphFixtures]] (window 2020-2026) and the semantic fixture
 * index of [[SemanticFixtures]]: the plan, the resolution with store identities, the three graph
 * runs, and the semantic run.
 */
object EvidenceFixtures {
  import GraphFixtures.{H, X1}

  val HubName = "Hub Researcher"
  val XName = "X One"

  val intents: Vector[QueryIntent] = Vector(
    QueryIntent.DirectCoauthors,
    QueryIntent.ShortestPath,
    QueryIntent.CommunityComparison,
    QueryIntent.SemanticExplanation
  )

  def plan(
      maxEvidenceItems: Int = 80,
      names: Vector[String] = Vector(HubName, XName),
      question: String = "Wanli Chang collaboration hardware",
      queryId: String = "q-evidence-1",
      intents: Vector[QueryIntent] = intents
  ): ExecutionPlan =
    SemanticFixtures.plan(
      question,
      intents,
      names = names,
      maxEvidenceItems = maxEvidenceItems,
      queryId = queryId
    )

  def candidate(anchor: String, name: String, confidence: Double = 1.0): ResolverCandidate =
    ResolverCandidate(
      AgentTestSupport.researcher(anchor, name, confidence = confidence),
      CoauthorContext.Unavailable("COAUTHORS_NOT_READ"),
      Vector.empty
    )

  def resolved(name: String, anchor: String): NameResolution =
    NameResolution(
      name,
      TextNormalization.normalizeName(name),
      None,
      ResolutionStatus.Resolved,
      Some(AgentTestSupport.researcherId(anchor)),
      Vector(candidate(anchor, name)),
      Vector.empty,
      false,
      Vector(ResearcherResolverAgent.Unique)
    )

  def ambiguous(name: String, anchors: String*): NameResolution =
    NameResolution(
      name,
      TextNormalization.normalizeName(name),
      None,
      ResolutionStatus.Ambiguous,
      None,
      anchors.toVector.map(a => candidate(a, name, 0.95)),
      Vector.empty,
      false,
      Vector(ResearcherResolverAgent.Multiple)
    )

  def resolution(ns: NameResolution*): ResolutionReport =
    ResolutionReport(ResearcherResolverAgent.PolicyVersion, 0.9, ns.toVector)

  lazy val defaultResolution: ResolutionReport =
    resolution(resolved(HubName, "hub"), resolved(XName, "x1"))

  assert(defaultResolution.resolvedIds == Vector(H, X1))

  def graphRuns(
      ep: ExecutionPlan = plan(),
      r: ResolutionReport = defaultResolution,
      port: CollaborationReadPort = GraphFixtures.reads()
  ): GraphRuns = {
    val s = GraphFixtures.graphSettings()
    GraphRuns(
      Some(new CollaborationMetricsAgent(port, s).run(ep, r)),
      Some(new PathFinderAgent(port, s).run(ep, r)),
      Some(new CommunityAnalystAgent(port, s).run(ep, r))
    )
  }

  def semanticRun(ep: ExecutionPlan = plan()): SemanticOutcome =
    SemanticFixtures.agent().run(ep)

  def semanticOf(o: SemanticOutcome): SemanticContextRun = SemanticFixtures.completed(o)

  /**
   * Core bounds with a token budget that holds this query's whole evidence (about 15,000 tokens of
   * graph items and 10,600 of semantic documents at 3 bytes per token), so the untruncated bundle
   * is the baseline the bound tests cut from.
   */
  val Bounds: scholarchain.core.config.RuntimeBounds =
    AgentTestSupport.Bounds.copy(tokenBudget = 60000)

  def builder(overrides: String = ""): EvidenceBuilderAgent = {
    val s = AgentTestSupport
      .settingsEither(
        "scholarchain.rag.agents.evidence.max-bundle-tokens = 40000" + System.lineSeparator() +
          overrides,
        Bounds
      )
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)
    new EvidenceBuilderAgent(s.evidence, Bounds)
  }

  def assembled(o: EvidenceOutcome): AssembledEvidence = o match {
    case EvidenceOutcome.Assembled(e) => e
    case other => throw new AssertionError(s"expected assembled evidence, got $other")
  }

  def build(
      ep: ExecutionPlan = plan(),
      r: ResolutionReport = defaultResolution,
      graph: Option[GraphRuns] = None,
      semantic: Option[Option[SemanticOutcome]] = None,
      overrides: String = ""
  ): AssembledEvidence =
    assembled(
      builder(overrides).build(
        ep,
        r,
        graph.getOrElse(graphRuns(ep, r)),
        semantic.getOrElse(Some(semanticRun(ep)))
      )
    )

  /** The bundle is a valid `evidence-bundle-v2` whose ID and item IDs core recomputes. */
  def assertValidBundle(a: AssembledEvidence): Unit = {
    val b = a.bundle
    assert(b.schemaVersion == SchemaVersions.EvidenceBundle.current)
    assert(Wire.validate(b).isRight, Wire.validate(b))
    assert(EvidenceBundleId.of(b.queryId, b.items.map(_.evidenceId)) == Right(b.bundleId))
    b.items.foreach(i => assert(EvidenceId.ofItem(i) == Right(i.evidenceId)))
    assert(b.items == a.deterministic.map(_.item) ++ a.semantic.map(_.item))
    assert(b.items.map(_.evidenceId).distinct.size == b.items.size)
  }
}
