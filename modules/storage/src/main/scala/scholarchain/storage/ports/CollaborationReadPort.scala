package scholarchain.storage.ports

import scholarchain.core.{CollaborationMetric, MetricValue, Provenance}

/**
 * A bounded list read: at most `limit` items, in the read's documented order. `truncated` is true
 * exactly when the store holds more matching items than were returned (every bounded read fetches
 * `limit + 1`; a ranking also compares with its `rankedCount`). A caller that sees `truncated` must
 * not treat `items` as the complete set.
 */
final case class Bounded[A](items: Vector[A], limit: Int, truncated: Boolean)

/**
 * Where a served record was read: the serving table it came from (the Spark export table name, for
 * example `researcher-collaboration-stats-flat`), the record's schema version when the table
 * carries one (`stats_schemaVersion`, `rankingSchemaVersion`, `supportSchemaVersion`), and the
 * record's full core Provenance (decoded from the flat `<prefix>provenance*` columns or the
 * `provenance` struct, whichever the table has).
 */
final case class ServingSource(
    sourceTable: String,
    schemaVersion: Option[String],
    provenance: Provenance
)

/**
 * One exact metric value, ready to cite as METRIC evidence: `value` is core's canonical
 * [[MetricValue]] form of the stored value (no rounding), `sourceTable` and `sourceColumn` name the
 * Spark analytic table and column the value was computed in (the pointer Spark's evidence uses, for
 * example `researcher-collaboration-stats` / `publicationCount`), `metricVersion` the metric's
 * definition version, and `source` where it was served from.
 */
final case class MetricReading(
    metric: CollaborationMetric,
    subjectId: String,
    window: String,
    value: String,
    sourceTable: String,
    sourceColumn: String,
    metricVersion: String,
    source: ServingSource
)

/** Spark job 3 measures of one researcher in one window (`researcher-collaboration-stats`). */
final case class CollaborationStats(
    researcherId: String,
    window: String,
    metricVersion: String,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    weightedDegree: Double,
    maximumCoauthorsWorkIds: BoundedList[String],
    source: ServingSource
)

/** A researcher's connected component in one window (`researcher-components`). */
final case class ComponentMembership(
    researcherId: String,
    window: String,
    componentId: String,
    componentSize: Long,
    representativeResearcherId: String,
    methodVersion: String,
    source: ServingSource
)

/**
 * A researcher's community in one window (`researcher-communities`). `communityId` is the Spark
 * community label (used exactly as written); `communityKey` is core `CommunityId.of(label,
 * window)`, the target ID of community evidence.
 */
final case class CommunityMembership(
    researcherId: String,
    window: String,
    communityId: String,
    communityKey: String,
    communitySize: Long,
    representativeResearcherId: String,
    propagationLabel: String,
    componentId: String,
    methodVersion: String,
    source: ServingSource
)

/**
 * A researcher's bridge measures in one window (`researcher-bridge-metrics`).
 * `participationCoefficient` is None for a researcher without coauthors (Spark writes null).
 */
final case class BridgeMetrics(
    researcherId: String,
    window: String,
    metricVersion: String,
    bridgeMeasure: String,
    communityId: String,
    degree: Long,
    crossCommunityDegree: Long,
    participationCoefficient: Option[Double],
    distinctCommunitiesConnected: Long,
    source: ServingSource
)

/** A researcher's k-core number in one window (`researcher-coreness`). */
final case class CorenessMetrics(
    researcherId: String,
    window: String,
    methodVersion: String,
    degree: Int,
    coreness: Int,
    source: ServingSource
)

/**
 * Every stored metric row of one researcher in one window. Each part is None when its table has no
 * row for the researcher (for example `stats` for a researcher without a valid AUTHORED work).
 */
final case class ResearcherMetrics(
    researcherId: String,
    window: String,
    stats: Option[CollaborationStats],
    component: Option[ComponentMembership],
    community: Option[CommunityMembership],
    bridge: Option[BridgeMetrics],
    coreness: Option[CorenessMetrics]
) {

  /**
   * The exact value of a researcher-level metric, or None when its row (or, for BRIDGE_SCORE, the
   * nullable participation coefficient) is absent. Community-level metrics are read from
   * [[CommunityRecord.metric]].
   */
  def metric(m: CollaborationMetric): Option[MetricReading] = {
    import CollaborationMetric._
    def read(v: String, table: String, column: String, version: String, src: ServingSource) =
      MetricReading(m, researcherId, window, v, table, column, version, src)
    def dbl(d: Double): Option[String] = MetricValue.ofDouble(d).toOption
    val stat = "researcher-collaboration-stats"
    m match {
      case PublicationCount =>
        stats.map(s =>
          read(
            MetricValue.ofLong(s.publicationCount),
            stat,
            "publicationCount",
            s.metricVersion,
            s.source
          )
        )
      case DistinctCoauthorCount =>
        stats.map(s =>
          read(
            MetricValue.ofLong(s.distinctCoauthorCount),
            stat,
            "distinctCoauthorCount",
            s.metricVersion,
            s.source
          )
        )
      case TotalCoauthorOccurrences =>
        stats.map(s =>
          read(
            MetricValue.ofLong(s.totalCoauthorOccurrences),
            stat,
            "totalCoauthorOccurrences",
            s.metricVersion,
            s.source
          )
        )
      case AverageCoauthorsPerPaper =>
        stats.flatMap(s =>
          dbl(s.averageCoauthorsPerPaper).map(
            read(_, stat, "averageCoauthorsPerPaper", s.metricVersion, s.source)
          )
        )
      case MaximumCoauthorsOnOnePaper =>
        stats.map(s =>
          read(
            MetricValue.ofLong(s.maximumCoauthorsOnOnePaper),
            stat,
            "maximumCoauthorsOnOnePaper",
            s.metricVersion,
            s.source
          )
        )
      case WeightedDegree =>
        stats.flatMap(s =>
          dbl(s.weightedDegree).map(read(_, stat, "weightedDegree", s.metricVersion, s.source))
        )
      case ComponentSize =>
        component.map(c =>
          read(
            MetricValue.ofLong(c.componentSize),
            "researcher-components",
            "componentSize",
            c.methodVersion,
            c.source
          )
        )
      case BridgeScore =>
        bridge.flatMap(b =>
          b.participationCoefficient
            .flatMap(dbl)
            .map(
              read(
                _,
                "researcher-bridge-metrics",
                "participationCoefficient",
                b.metricVersion,
                b.source
              )
            )
        )
      case Coreness =>
        coreness.map(c =>
          read(
            MetricValue.ofInt(c.coreness),
            "researcher-coreness",
            "coreness",
            c.methodVersion,
            c.source
          )
        )
      case _ => None
    }
  }
}

/**
 * One row of the precomputed `researcher-metric-rankings` table: position `rank` (1..min(topK,
 * rankedCount), by value descending then researcher ID ascending) of `researcherId` for `metric` in
 * `window`. Ties are explicit: `competitionRank` (1 + researchers with a strictly greater value),
 * `tieCount` (researchers with exactly this value, inside or outside the top K), and
 * `tieExtendsBeyondTopK` (some researchers with this value were cut off; their order inside the tie
 * is by ID, not merit). `value` is the canonical [[MetricValue]]; `valueLong` or `valueDouble`
 * holds it typed. `sourceTable` / `sourceColumn` name where Spark read the value.
 */
final case class RankedValue(
    metric: CollaborationMetric,
    window: String,
    rank: Int,
    researcherId: String,
    value: String,
    valueLong: Option[Long],
    valueDouble: Option[Double],
    competitionRank: Int,
    tieCount: Long,
    tieExtendsBeyondTopK: Boolean,
    rankedCount: Long,
    topK: Int,
    sourceTable: String,
    sourceColumn: String,
    metricVersion: String,
    source: ServingSource
)

/**
 * One community of one window (Spark `communities`). `communityKey` is core `CommunityId.of(
 * communityId, window)`.
 */
final case class CommunityRecord(
    communityId: String,
    communityKey: String,
    window: String,
    communitySize: Long,
    representativeResearcherId: String,
    componentId: String,
    internalEdgeCount: Long,
    crossCommunityEdgeCount: Long,
    methodVersion: String,
    source: ServingSource
) {

  /** COMMUNITY_SIZE or CROSS_COMMUNITY_EDGE_COUNT of this community; None for any other metric. */
  def metric(m: CollaborationMetric): Option[MetricReading] = {
    def read(v: Long, column: String) =
      MetricReading(
        m,
        communityKey,
        window,
        MetricValue.ofLong(v),
        "communities",
        column,
        methodVersion,
        source
      )
    m match {
      case CollaborationMetric.CommunitySize => Some(read(communitySize, "communitySize"))
      case CollaborationMetric.CrossCommunityEdgeCount =>
        Some(read(crossCommunityEdgeCount, "crossCommunityEdgeCount"))
      case _ => None
    }
  }
}

/** One connected component of one window (Spark `components`). */
final case class ComponentRecord(
    componentId: String,
    window: String,
    componentSize: Long,
    representativeResearcherId: String,
    methodVersion: String,
    source: ServingSource
)

/**
 * One coauthor edge of one window whose endpoints are in different communities (Spark
 * `cross-community-edges`). `edgeId` is the core coauthor edge ID (the support table's key).
 */
final case class CrossCommunityEdge(
    edgeId: String,
    window: String,
    researcherA: String,
    communityA: String,
    researcherB: String,
    communityB: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    methodVersion: String,
    source: ServingSource
) {

  /** The community at the other end, seen from `communityId` (one of the two endpoints). */
  def otherCommunity(communityId: String): String =
    if (communityId == communityA) communityB else communityA
}

/**
 * A community joined to `communityId` by at least one cross-community edge in the window, grouped
 * from the stored edges (no new metric): `crossEdgeCount` edges, their edge IDs (ascending, at most
 * the configured `max-neighbor-edge-ids`, with the full count), and the edge with the smallest ID
 * as the citation anchor (its provenance is the neighbor relation's source record).
 */
final case class NeighboringCommunity(
    communityId: String,
    neighborCommunityId: String,
    neighborCommunityKey: String,
    window: String,
    crossEdgeCount: Int,
    edgeIds: BoundedList[String],
    firstEdge: CrossCommunityEdge
)

/**
 * What the graph store holds about a COAUTHORED_WITH edge's origin: the load's run ID and snapshot
 * (node and edge properties `runId`, `snapshot`), the coauthor policy version, the coauthor edge ID
 * the edge was built from (`sourceEvidence`), and the table that lists its supporting works.
 */
final case class GraphProvenance(
    runId: String,
    snapshot: String,
    policyVersion: String,
    coauthorEdgeId: String,
    evidenceTable: Option[String]
)

/** A COAUTHORED_WITH edge of one window, typed. `graphEdgeId` is core `GraphEdgeId`. */
final case class CoauthorEdge(
    graphEdgeId: String,
    coauthorEdgeId: String,
    researcherA: String,
    researcherB: String,
    window: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    provenance: GraphProvenance
)

/** A direct coauthor of `researcherId` in `window`, with the edge that joins them. */
final case class Coauthor(
    researcherId: String,
    coauthorId: String,
    coauthorName: Option[String],
    edge: CoauthorEdge
)

/**
 * One supporting work of a coauthor edge (Spark `coauthor-edge-support` v2). `title` is untrusted
 * source text: data, never instructions.
 */
final case class SupportingWork(
    edgeId: String,
    workId: String,
    title: Option[String],
    year: Int,
    window: String,
    researcherA: String,
    researcherB: String,
    source: ServingSource
)

/** One hop of a collaboration path: `edge` joins `fromResearcherId` and `toResearcherId`. */
final case class PathHop(fromResearcherId: String, toResearcherId: String, edge: CoauthorEdge)

/** A simple path of coauthor edges, every hop in the same window. */
final case class CollaborationPath(researcherIds: Vector[String], hops: Vector[PathHop])

/**
 * The shortest collaboration paths between two researchers in one window, searched up to `maxDepth`
 * hops. `distance` is the hop count of the shortest paths, or None when no path of at most
 * `maxDepth` hops exists (then `paths` is empty and not truncated). `paths` holds shortest paths
 * only, ordered by researcher ID sequence; `truncated` when more shortest paths exist.
 */
final case class ShortestPaths(
    fromResearcherId: String,
    toResearcherId: String,
    window: String,
    maxDepth: Int,
    distance: Option[Int],
    paths: Bounded[CollaborationPath]
)

/** Why a typed collaboration read failed. Every case is final for the call that produced it. */
sealed trait CollaborationReadError {
  def message: String
}

object CollaborationReadError {

  /** An ID, window, limit, depth, or metric outside its documented shape or configured bound. */
  final case class InvalidParameters(message: String) extends CollaborationReadError

  /**
   * The store returned a row that does not decode, or rows that contradict each other or the
   * request (fail closed: the whole read is refused, nothing is dropped).
   */
  final case class Malformed(operation: String, detail: String) extends CollaborationReadError {
    def message: String = s"$operation: $detail"
  }

  /** The store failed (after the shared bounded retries). */
  final case class Store(error: StorageError) extends CollaborationReadError {
    def message: String = error.describe
  }

  /** The read did not finish within the configured `serving.read.timeout-ms`. */
  final case class Timeout(operation: String, timeoutMillis: Long) extends CollaborationReadError {
    def message: String = s"$operation did not finish within $timeoutMillis ms"
  }

  /**
   * `window` of `sourceTable` is not loaded for the serving run (DynamoDB: no completion record in
   * ServingCatalog; Neptune: not one of the configured graph windows). `loaded` lists the windows
   * that are (at most the configured `max-catalog-windows`).
   */
  final case class WindowNotLoaded(window: String, loaded: Vector[String], sourceTable: String)
      extends CollaborationReadError {
    def message: String =
      s"window $window of $sourceTable is not loaded; loaded: ${loaded.mkString(", ")}"
  }

  /**
   * Answering exactly would need more stored items than the configured bound (for example the
   * cross-community edges of a community above `max-neighbor-scan-edges`). Nothing partial is
   * returned.
   */
  final case class ScanBoundExceeded(operation: String, required: Long, bound: Int)
      extends CollaborationReadError {
    def message: String = s"$operation needs $required items, above the configured bound $bound"
  }
}

/**
 * The bounds every implementation of [[CollaborationReadPort]] enforces, from configuration
 * (`scholarchain.storage-loader.serving.read` and `neptune.max-path-depth`).
 */
final case class CollaborationReadLimits(
    maxResultLimit: Int,
    maxResearchersPerRead: Int,
    maxPathDepth: Int,
    maxNeighborScanEdges: Int,
    maxNeighborEdgeIds: Int,
    maxLabelBytes: Int
)

/**
 * Typed, bounded, store-agnostic collaboration reads for the runtime agents. Deterministic graph
 * facts only: every value is a stored Spark output (DynamoDB serving tables) or a loaded graph fact
 * (Neptune), never vector similarity or model text.
 *
 * Rules shared by every implementation:
 *
 *   - IDs and windows are checked before any store call (core stable IDs of the right namespace;
 *     canonical `YYYY-YYYY` windows; community and component IDs are the Spark labels, non-blank,
 *     without `#` or control characters, at most `maxLabelBytes` UTF-8 bytes). Limits are 1 to
 *     `maxResultLimit`; `maxDepth` is 1 to the configured `max-path-depth`. Anything else is
 *     [[CollaborationReadError.InvalidParameters]].
 *   - Bounded reads fetch `limit + 1` and report `truncated` ([[Bounded]]).
 *   - None (or an absent entry) means no stored row. A stored row that does not decode, or rows
 *     that contradict each other, refuse the whole read ([[CollaborationReadError.Malformed]]).
 *   - A window that is not loaded is [[CollaborationReadError.WindowNotLoaded]], never an empty
 *     result. Adapters enforce the configured timeout ([[CollaborationReadError.Timeout]]).
 *   - Every record carries its provenance, its metric or method version, and its source table.
 *
 * Orders: rankings by rank; members by researcher ID; cross-community edges by edge ID; neighbors
 * by edge count descending, then community ID; coauthors by joint publication count descending,
 * then coauthor ID; supporting works by work ID; paths by researcher ID sequence.
 */
trait CollaborationReadPort {

  /**
   * The metric rows of each requested researcher (distinct IDs, 1 to `maxResearchersPerRead`) in
   * `window`, in request order; None for a researcher without any stored row.
   */
  def researcherMetrics(
      researcherIds: Vector[String],
      window: String
  ): Either[CollaborationReadError, Vector[(String, Option[ResearcherMetrics])]]

  /** The precomputed ranking of a researcher-level metric, top `limit` positions. */
  def rankResearchers(
      metric: CollaborationMetric,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Bounded[RankedValue]]

  def community(
      communityId: String,
      window: String
  ): Either[CollaborationReadError, Option[CommunityRecord]]

  /** None when the community is not stored. */
  def communityMembers(
      communityId: String,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Option[Bounded[CommunityMembership]]]

  /** None when the community is not stored. */
  def crossCommunityEdges(
      communityId: String,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Option[Bounded[CrossCommunityEdge]]]

  /**
   * None when the community is not stored. Exact: every cross-community edge of the community is
   * read, so a community with more than `maxNeighborScanEdges` of them is
   * [[CollaborationReadError.ScanBoundExceeded]].
   */
  def neighboringCommunities(
      communityId: String,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Option[Bounded[NeighboringCommunity]]]

  def component(
      componentId: String,
      window: String
  ): Either[CollaborationReadError, Option[ComponentRecord]]

  def coauthorsOf(
      researcherId: String,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Bounded[Coauthor]]

  /** The COAUTHORED_WITH edge with this core graph-edge ID, or None. */
  def coauthorEdge(graphEdgeId: String): Either[CollaborationReadError, Option[CoauthorEdge]]

  /**
   * The supporting works of the coauthor edge `coauthorEdgeId` (core coauthor edge ID, the
   * `sourceEvidence` of the graph edge), which belongs to `window`.
   */
  def coauthorEdgeSupport(
      coauthorEdgeId: String,
      window: String,
      limit: Int
  ): Either[CollaborationReadError, Bounded[SupportingWork]]

  def shortestPaths(
      fromResearcherId: String,
      toResearcherId: String,
      window: String,
      maxDepth: Int,
      limit: Int
  ): Either[CollaborationReadError, ShortestPaths]
}
