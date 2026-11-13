package scholarchain.services.api

import scala.collection.mutable

import scholarchain.core.*
import scholarchain.storage.ports.*
import scholarchain.storage.serving.{CollaborationSnapshot, InMemoryGraphExploration}

/**
 * A known collaboration graph in window 2020-2026 (storage's in-memory exploration port, no AWS):
 *
 * {{{
 *   hub - a1 (5), hub - a2 (4), hub - a3 (4), hub - a4 (2), hub - a5 (1)
 *   a1 - x1 (3), a2 - x1 (1), x1 - y1 (2)            lonely: a node without edges
 *   w1: a WORK node
 * }}}
 *
 * Depth 1 of hub: a1..a5; depth 2 adds x1 (parent a1, the higher count); depth 3 adds y1.
 */
object GraphFixtures {
  val Window = "2020-2026"
  val Snapshot = "dblp-2026-01"
  val ServingRun: String = EvidenceFixtures.RunIdValue

  def rid(anchor: String): String =
    ResearcherId
      .identity("er-v1+spark-identity-cluster-v1", anchor)
      .fold(e => throw new AssertionError(e), identity)

  private def derive(ns: String, parts: String*): String =
    StableId.derive(ns, parts.toVector).fold(e => throw new AssertionError(e), identity)

  val Hub: String = rid("hub")
  val Lonely: String = rid("lonely")
  val Work: String =
    WorkId
      .of(WorkIdNamespace.OpenAlexWork, "W2741809807")
      .fold(e => throw new AssertionError(e), identity)
  val Community: String =
    CommunityId.of("c7", TimeWindow(2020, 2026)).fold(e => throw new AssertionError(e), identity)

  val People: Vector[String] = Vector("hub", "a1", "a2", "a3", "a4", "a5", "x1", "y1", "lonely")
  val Names: Map[String, String] = People.map(a => rid(a) -> s"Name ${a.toUpperCase}").toMap

  val Edges: Vector[(String, String, Long)] = Vector(
    ("hub", "a1", 5L),
    ("hub", "a2", 4L),
    ("hub", "a3", 4L),
    ("hub", "a4", 2L),
    ("hub", "a5", 1L),
    ("a1", "x1", 3L),
    ("a2", "x1", 1L),
    ("x1", "y1", 2L)
  )

  def edge(a: String, b: String, n: Long): scholarchain.storage.ports.CoauthorEdge = {
    val coauthor = derive(IdNamespace.CoauthorEdge, rid(a), rid(b), Window)
    scholarchain.storage.ports.CoauthorEdge(
      derive(IdNamespace.GraphEdge, rid(a), rid(b), Window),
      coauthor,
      rid(a),
      rid(b),
      Window,
      n,
      2021,
      2025,
      GraphProvenance(
        ServingRun,
        Snapshot,
        "coauthor-policy-v1",
        coauthor,
        Some("coauthor-edge-support")
      )
    )
  }

  val HubIdentity: ResearcherIdentity = ResearcherIdentity(
    researcherId = Hub,
    nameKey = "name hub",
    displayName = "Name HUB",
    externalIds = BoundedList(Vector.empty, 0, truncated = false),
    identityConfidence = 1.0,
    resolutionStatus = IdentityResolutionStatus.Merged,
    reasonCodes = BoundedList(Vector("NO_MATCH_CANDIDATE"), 1, truncated = false),
    mentionCount = 3L,
    affiliationInstitutions = BoundedList(Vector.empty, 0, truncated = false),
    affiliationInstitutionsUnnamedCount = 0,
    affiliationRawStrings = BoundedList(Vector.empty, 0, truncated = false),
    affiliationMentionCount = 0L,
    identityPolicyVersion = "er-v1+spark-identity-cluster-v1",
    identitySchemaVersion = "spark-researcher-identity-v2",
    propertiesWindow = Window,
    provenance = EvidenceFixtures.provenance("hub", "spark.collaboration-identity")
  )

  val PortLimits: GraphExplorationLimits =
    GraphExplorationLimits(
      maxDepth = 3,
      maxResultLimit = 50,
      maxFanout = 20,
      maxExpandedNodes = 20,
      maxCursorBytes = 512,
      timeoutMillis = 5000L
    )

  def exploration(limits: GraphExplorationLimits = PortLimits): InMemoryGraphExploration = {
    val src = GraphNodeSource(ServingRun, Snapshot)
    val nodes: Vector[GraphNodeView] =
      People.map(a =>
        ResearcherNodeView(rid(a), Names(rid(a)), if (a == "hub") Some(HubIdentity) else None, src)
      ) :+ WorkNodeView(Work, "A stored work title", src)
    new InMemoryGraphExploration(
      nodes,
      CollaborationSnapshot(
        loadedWindows = Vector(Window),
        metrics = Vector.empty,
        rankings = Vector.empty,
        communities = Vector.empty,
        components = Vector.empty,
        crossEdges = Vector.empty,
        coauthorEdges = Edges.map { case (a, b, n) => edge(a, b, n) },
        researcherNames = Names,
        support = Vector.empty
      ),
      ServingRun,
      limits
    )
  }
}

/**
 * The graph port under test control: it delegates to `inner`, records every request, and can be
 * made to fail with a typed error or to throw.
 */
final class ScriptedGraph(inner: GraphExplorationPort) extends GraphExplorationPort {
  val requests: mutable.Buffer[NeighborRequest] = mutable.Buffer.empty
  val nodeCalls: mutable.Buffer[(String, Option[Long])] = mutable.Buffer.empty
  @volatile var failWith: Option[CollaborationReadError] = None
  @volatile var throwIt: Boolean = false
  @volatile var delayMillis: Long = 0L

  def supportedEdgeTypes: Vector[EdgeType] = inner.supportedEdgeTypes
  def supportedNodeTypes: Vector[NodeType] = inner.supportedNodeTypes
  def limits: GraphExplorationLimits = inner.limits

  private def scripted[A](real: => Either[CollaborationReadError, A]) = {
    if (delayMillis > 0) Thread.sleep(delayMillis)
    if (throwIt) throw new IllegalStateException("neptune endpoint example.internal reset")
    else failWith.fold(real)(Left(_))
  }

  def node(nodeId: String, timeoutMillis: Option[Long]) = synchronized {
    nodeCalls += ((nodeId, timeoutMillis))
    scripted(inner.node(nodeId, timeoutMillis))
  }

  def neighbors(request: NeighborRequest) = synchronized {
    requests += request
    scripted(inner.neighbors(request))
  }
}
