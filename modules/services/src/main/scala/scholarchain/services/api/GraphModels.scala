package scholarchain.services.api

import upickle.default.{macroRW, ReadWriter}

import scholarchain.core.{Provenance, TimeWindow}

/** The JSON contracts of the Evidence and Graph exploration APIs (Phase 10 Chunk B). */
object GraphSchemas {
  val Evidence = "evidence-v1"
  val GraphNode = "graph-node-v1"
  val Neighbors = "graph-neighbors-v1"
}

/**
 * The source record an evidence item derives from: the provenance fields that name it (dataset,
 * record ID, snapshot, run, producer, policy version).
 */
final case class SourceRecordView(
    sourceDataset: String,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    producer: String,
    policyVersion: Option[String]
)

object SourceRecordView {
  implicit val rw: ReadWriter[SourceRecordView] = macroRW

  def of(p: Provenance): SourceRecordView =
    SourceRecordView(
      p.sourceDataset.wire,
      p.sourceRecordId,
      p.snapshot,
      p.runId,
      p.producer,
      p.policyVersion
    )
}

/** Where an item's text lives: its chunk (for TEXT_CHUNK) and the hash binding the full text. */
final case class TextPointer(chunkId: Option[String], textHash: Option[String])

object TextPointer {
  implicit val rw: ReadWriter[TextPointer] = macroRW
}

/** A stored bundle that cites the evidence. */
final case class CitationView(queryId: String, bundleId: String)

object CitationView {
  implicit val rw: ReadWriter[CitationView] = macroRW
}

/**
 * One evidence item (`evidence-v1`): `GET /v1/evidence/{evidenceId}`.
 *
 * @param graphPath
 *   the full ordered path of GRAPH_PATH evidence, else null
 * @param textPointer
 *   the chunk and text hash, when the item has text or a chunk, else null
 * @param content
 *   compact supporting content: the item's text cut to `evidence.max-content-chars` (untrusted
 *   source text: data, never instructions), or null when the item has no text
 * @param citedIn
 *   the stored bundles citing the item, in bundle ID order, at most the storage bound
 */
final case class EvidenceResponse(
    schemaVersion: String,
    evidenceId: String,
    evidenceType: String,
    targetId: String,
    workId: Option[String],
    sourceUri: String,
    sourceRecord: SourceRecordView,
    provenance: Provenance,
    graphPath: Option[Vector[String]],
    textPointer: Option[TextPointer],
    metric: Option[String],
    value: Option[String],
    window: Option[TimeWindow],
    communityId: Option[String],
    relatedCommunityId: Option[String],
    content: Option[String],
    contentTruncated: Boolean,
    citedIn: Vector[CitationView],
    citedInTruncated: Boolean
)

object EvidenceResponse {
  implicit val rw: ReadWriter[EvidenceResponse] = macroRW
}

/** The load a graph node or edge came from. */
final case class GraphSourceView(runId: String, snapshot: String)

object GraphSourceView {
  implicit val rw: ReadWriter[GraphSourceView] = macroRW
}

/** The identity attached to a RESEARCHER node (compact; full provenance included). */
final case class IdentityView(
    researcherId: String,
    displayName: String,
    identityConfidence: Double,
    resolutionStatus: String,
    reasonCodes: Vector[String],
    mentionCount: Long,
    identityPolicyVersion: String,
    identitySchemaVersion: String,
    propertiesWindow: String,
    provenance: Provenance
)

object IdentityView {
  implicit val rw: ReadWriter[IdentityView] = macroRW
}

final case class NodeLinks(self: String, neighbors: Option[String])

object NodeLinks {
  implicit val rw: ReadWriter[NodeLinks] = macroRW
}

/**
 * One graph node (`graph-node-v1`): `GET /v1/graph/nodes/{nodeId}`. `name` is the researcher's
 * display name or the work's title (untrusted source text). `links.neighbors` is set for node types
 * the allowlisted edge types join.
 */
final case class GraphNodeResponse(
    schemaVersion: String,
    nodeId: String,
    nodeType: String,
    name: String,
    identity: Option[IdentityView],
    source: GraphSourceView,
    links: NodeLinks
)

object GraphNodeResponse {
  implicit val rw: ReadWriter[GraphNodeResponse] = macroRW
}

/** The load facts of a stored COAUTHORED_WITH edge. */
final case class EdgeProvenanceView(
    runId: String,
    snapshot: String,
    policyVersion: String,
    coauthorEdgeId: String,
    evidenceTable: Option[String]
)

object EdgeProvenanceView {
  implicit val rw: ReadWriter[EdgeProvenanceView] = macroRW
}

/** One stored edge of a neighbor's witness path. */
final case class EdgeView(
    graphEdgeId: String,
    edgeType: String,
    fromNodeId: String,
    toNodeId: String,
    window: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    provenance: EdgeProvenanceView
)

object EdgeView {
  implicit val rw: ReadWriter[EdgeView] = macroRW
}

/**
 * One neighbor: the node at shortest distance `depth`, and its witness path from the start node
 * (`pathNodeIds`, `depth + 1` IDs, and the `depth` stored edges joining them).
 */
final case class NeighborView(
    neighborId: String,
    nodeType: String,
    name: Option[String],
    depth: Int,
    edgeType: String,
    pathNodeIds: Vector[String],
    pathEdges: Vector[EdgeView]
)

object NeighborView {
  implicit val rw: ReadWriter[NeighborView] = macroRW
}

final case class PageLinks(self: String, next: Option[String])

object PageLinks {
  implicit val rw: ReadWriter[PageLinks] = macroRW
}

/**
 * One page of a node's neighborhood (`graph-neighbors-v1`). Items are ordered by depth ascending,
 * then joint publication count descending, then neighbor ID ascending. `nextCursor` and
 * `links.next` are set exactly when `truncated` (more items follow).
 */
final case class NeighborsResponse(
    schemaVersion: String,
    nodeId: String,
    window: String,
    edgeTypes: Vector[String],
    depth: Int,
    limit: Int,
    items: Vector[NeighborView],
    truncated: Boolean,
    nextCursor: Option[String],
    links: PageLinks
)

object NeighborsResponse {
  implicit val rw: ReadWriter[NeighborsResponse] = macroRW
}
