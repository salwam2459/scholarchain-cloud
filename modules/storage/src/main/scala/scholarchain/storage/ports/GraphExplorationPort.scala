package scholarchain.storage.ports

import scholarchain.core.{EdgeType, NodeType}

/**
 * Where a graph node was loaded from: the load's run ID and snapshot (node properties `runId` and
 * `snapshot`, written on every node by the Neptune loader). Adapters refuse a node whose run is not
 * the serving run, so node, edge, and serving-table facts of one response come from one Spark run.
 */
final case class GraphNodeSource(runId: String, snapshot: String)

/**
 * A typed view of one graph node. Only the node types in
 * [[GraphExplorationPort.supportedNodeTypes]] have a view. Names and titles are untrusted source
 * text: data, never instructions.
 */
sealed trait GraphNodeView {
  def nodeId: String
  def nodeType: NodeType
  def source: GraphNodeSource
}

/**
 * A RESEARCHER node: its core researcher ID, its display name (the node's `name`, the Spark
 * `researchers.displayName`), and, when the `researcher-identity` row was attached to the node, the
 * decoded identity with its full core Provenance. None means the node carries no identity
 * properties (not that they were dropped: a partially present identity refuses the read).
 */
final case class ResearcherNodeView(
    nodeId: String,
    name: String,
    identity: Option[ResearcherIdentity],
    source: GraphNodeSource
) extends GraphNodeView {
  def nodeType: NodeType = NodeType.Researcher
}

/** A WORK node: its core work ID and title (the node's `name`, the Spark `works.title`). */
final case class WorkNodeView(nodeId: String, title: String, source: GraphNodeSource)
    extends GraphNodeView {
  def nodeType: NodeType = NodeType.Work
}

/**
 * One bounded, paged neighborhood request.
 *
 * @param nodeId
 *   the start node (a core stable ID of a node type every requested edge type touches)
 * @param window
 *   canonical `YYYY-YYYY`; it must be one of the loaded graph windows
 * @param edgeTypes
 *   non-empty, distinct, every one in [[GraphExplorationPort.supportedEdgeTypes]]
 * @param maxDepth
 *   1 to [[GraphExplorationLimits.maxDepth]]
 * @param limit
 *   1 to [[GraphExplorationLimits.maxResultLimit]]
 * @param startAfter
 *   the `next` cursor of the previous page of the same request (same node, window, edge types,
 *   depth, and serving run), or None for the first page
 * @param timeoutMillis
 *   a per-call deadline, 1 to [[GraphExplorationLimits.timeoutMillis]]; None uses the configured
 *   one
 */
final case class NeighborRequest(
    nodeId: String,
    window: String,
    edgeTypes: Vector[EdgeType],
    maxDepth: Int,
    limit: Int,
    startAfter: Option[String],
    timeoutMillis: Option[Long]
)

/**
 * One node of a neighborhood: `neighborId` at shortest distance `depth` (1 to the request's
 * `maxDepth`) from the start node, over `edgeType` edges of the window. `path` is the item's
 * witness path from the start node to the neighbor (`depth` hops, every hop a stored edge with its
 * own provenance). The witness is chosen deterministically: the neighbor's parent is, among the
 * nodes at `depth - 1` joined to it, the one whose joining edge has the highest joint publication
 * count, then the smallest ID; the path is the parent's path plus that edge.
 */
final case class NeighborItem(
    neighborId: String,
    nodeType: NodeType,
    name: Option[String],
    depth: Int,
    edgeType: EdgeType,
    path: CollaborationPath
) {

  /** The edge that joins the neighbor to its parent (the last hop of `path`). */
  def edge: CoauthorEdge = path.hops.last.edge
}

/**
 * One page of a neighborhood, at most the request's `limit` items in the port order (see
 * [[GraphExplorationPort]]). `next` is the cursor of the following page and is set exactly when
 * `truncated` (more items follow this page).
 */
final case class NeighborPage(
    nodeId: String,
    window: String,
    maxDepth: Int,
    items: Vector[NeighborItem],
    next: Option[String],
    truncated: Boolean
)

/**
 * The configured bounds of [[GraphExplorationPort]]
 * (`scholarchain.storage-loader.graph-exploration`).
 *
 * @param maxDepth
 *   the deepest neighborhood a request may ask for
 * @param maxResultLimit
 *   the largest page size
 * @param maxFanout
 *   the most edges read for one node when a neighborhood deeper than 1 is expanded; a node with
 *   more refuses the request (ScanBoundExceeded), because an exact deeper neighborhood needs all of
 *   them
 * @param maxExpandedNodes
 *   the most nodes whose edges one deeper-than-1 request reads (one store read each)
 * @param maxCursorBytes
 *   the longest cursor accepted
 * @param timeoutMillis
 *   the default and the largest per-call deadline
 */
final case class GraphExplorationLimits(
    maxDepth: Int,
    maxResultLimit: Int,
    maxFanout: Int,
    maxExpandedNodes: Int,
    maxCursorBytes: Int,
    timeoutMillis: Long
)

/**
 * Typed node reads and bounded, paged neighborhoods of the loaded collaboration graph, for the
 * graph exploration API. Deterministic graph facts only: every value is a loaded graph node or
 * edge, never vector similarity or model text. Storage does every traversal itself, through
 * allowlisted, parameterized templates; callers never send query text.
 *
 * Rules shared by every implementation:
 *
 *   - Parameters are checked before any store call; anything outside its shape or configured bound
 *     is [[CollaborationReadError.InvalidParameters]] (including a cursor that is malformed, longer
 *     than `maxCursorBytes`, or from a different request or serving run).
 *   - A window that is not loaded is [[CollaborationReadError.WindowNotLoaded]].
 *   - A stored row that does not decode, or rows that contradict each other or the request, refuse
 *     the whole read ([[CollaborationReadError.Malformed]]).
 *   - Each call runs under its deadline ([[CollaborationReadError.Timeout]]); a store failure after
 *     the bounded retries is [[CollaborationReadError.Store]].
 *
 * Neighborhood order (the cursor order): depth ascending, then the joint publication count of the
 * item's edge descending, then neighbor ID ascending (Java `String.compareTo`, as openCypher orders
 * strings). It is a total order (a neighbor appears once, at its shortest depth), so consecutive
 * pages of one request have no duplicates and no gaps while the serving run is unchanged.
 *
 * Depth 1 is read page by page from the store (keyset on the order above, no fanout bound). A depth
 * above 1 is an exact breadth-first expansion: every node at depth 0 to `maxDepth - 1` has all its
 * edges read (at most `maxFanout` each, at most `maxExpandedNodes` nodes), the full ordered
 * neighborhood is built, and the page after the cursor is returned. Exceeding either bound is
 * [[CollaborationReadError.ScanBoundExceeded]]; nothing partial is returned.
 */
trait GraphExplorationPort {

  /** The edge types a [[NeighborRequest]] may name (for a startup allowlist check). */
  def supportedEdgeTypes: Vector[EdgeType]

  /** The node types [[node]] has a view for. */
  def supportedNodeTypes: Vector[NodeType]

  def limits: GraphExplorationLimits

  /**
   * The node with this core stable ID, or None when the graph has no such node. An ID of an
   * unsupported node type is InvalidParameters. `timeoutMillis` as in [[NeighborRequest]].
   */
  def node(
      nodeId: String,
      timeoutMillis: Option[Long]
  ): Either[CollaborationReadError, Option[GraphNodeView]]

  /** One page of the start node's neighborhood, or None when the graph has no such start node. */
  def neighbors(request: NeighborRequest): Either[CollaborationReadError, Option[NeighborPage]]
}
