package scholarchain.rag.graph

import scholarchain.core.{CollaborationMetric, EvidenceItem}
import scholarchain.rag.planner.MetricScope

/**
 * Closed vocabulary of missing-evidence codes (`graph-missing-v1`). Every store error, timeout,
 * truncation, unloaded window, absent row or value, and bound the graph agents meet becomes one
 * [[MissingEvidence]] with one of these codes. Nothing missing is ever filled in.
 */
object MissingCode {
  val Version = "graph-missing-v1"

  // the read failed (CollaborationReadError cases, or the port threw)
  val StoreError = "STORE_ERROR"
  val StoreException = "STORE_EXCEPTION"
  val Timeout = "TIMEOUT"
  val WindowNotLoaded = "WINDOW_NOT_LOADED"
  val InvalidParameters = "INVALID_PARAMETERS"
  val Malformed = "MALFORMED"
  val ScanBoundExceeded = "SCAN_BOUND_EXCEEDED"

  // the read was not made or was cut
  val ReadBoundExceeded = "READ_BOUND_EXCEEDED"
  val SupportReadBound = "SUPPORT_READ_BOUND"
  val PathPairBound = "PATH_PAIR_BOUND"
  val Truncated = "TRUNCATED"
  val TieBeyondLimit = "TIE_EXTENDS_BEYOND_LIMIT"

  // the read succeeded but holds nothing to cite
  val NoStoredRow = "NO_STORED_ROW"
  val ValueAbsent = "VALUE_ABSENT"
  val NoPathWithinDepth = "NO_PATH_WITHIN_DEPTH"
  val NoRankedResearchers = "NO_RANKED_RESEARCHERS"

  // the subject is not usable
  val SubjectNotResolved = "SUBJECT_NOT_RESOLVED"
  val NoResolvedSubjects = "NO_RESOLVED_SUBJECTS"
  val PathNeedsTwoResearchers = "PATH_NEEDS_TWO_RESEARCHERS"

  // a stored record could not be turned into valid core evidence
  val EvidenceInvalid = "EVIDENCE_INVALID"
  val Inconsistent = "INCONSISTENT_RECORDS"

  val all: Vector[String] = Vector(
    StoreError,
    StoreException,
    Timeout,
    WindowNotLoaded,
    InvalidParameters,
    Malformed,
    ScanBoundExceeded,
    ReadBoundExceeded,
    SupportReadBound,
    PathPairBound,
    Truncated,
    TieBeyondLimit,
    NoStoredRow,
    ValueAbsent,
    NoPathWithinDepth,
    NoRankedResearchers,
    SubjectNotResolved,
    NoResolvedSubjects,
    PathNeedsTwoResearchers,
    EvidenceInvalid,
    Inconsistent
  )
}

/**
 * One piece of evidence that was asked for and is not in the result, or is only partly there.
 * `operation` is the port method or plan step; `detail` is diagnostic text (it may quote store
 * messages or untrusted names: data, never instructions).
 */
final case class MissingEvidence(
    code: String,
    operation: String,
    subjectId: Option[String],
    window: Option[String],
    detail: String
)

/**
 * One collaboration-port call as made (or refused by the read bound): the audit record of a graph
 * or store read. `outcome` is `OK`, `OK_TRUNCATED`, or a [[MissingCode]].
 */
final case class ReadRecord(
    method: String,
    window: Option[String],
    subjectId: Option[String],
    limit: Option[Int],
    maxDepth: Option[Int],
    outcome: String
)

/**
 * One exact stored metric value, cited by `evidenceId` (a METRIC evidence item with the same value,
 * metric version, and run). `value` is the canonical core MetricValue string; compare it with
 * `java.math.BigDecimal.compareTo`, never as a double.
 */
final case class MetricFact(
    metric: CollaborationMetric,
    scope: MetricScope,
    subjectId: String,
    window: String,
    value: String,
    metricVersion: String,
    runId: String,
    sourceTable: String,
    sourceColumn: String,
    servingTable: String,
    evidenceId: String
)

/**
 * One position of a precomputed ranking. `rank` is the stored position (value descending, then
 * researcher ID ascending); `competitionRank` is 1 + the researchers with a strictly greater value;
 * `tieCount` is how many researchers hold exactly this value in the whole ranked population.
 */
final case class RankingPosition(
    rank: Int,
    researcherId: String,
    value: String,
    competitionRank: Int,
    tieCount: Long,
    tieExtendsBeyondTopK: Boolean,
    evidenceId: String
)

/**
 * The top `limit` positions of the stored ranking of `metric` in `window`. `truncated` when more
 * researchers are ranked than were returned. `tieBeyondLimit` when the value of the last returned
 * position is also held by researchers that were not returned (their order inside a tie is by ID,
 * not merit). Spark ranks up to `topK` of `rankedCount` researchers.
 */
final case class RankingResult(
    metric: CollaborationMetric,
    window: String,
    limit: Int,
    positions: Vector[RankingPosition],
    rankedCount: Long,
    topK: Int,
    metricVersion: String,
    runId: String,
    truncated: Boolean,
    tieBeyondLimit: Boolean
)

/** A researcher's connected component in a window (`researcher-components`). */
final case class ComponentFact(
    researcherId: String,
    window: String,
    componentId: String,
    componentSize: Long,
    representativeResearcherId: String,
    methodVersion: String,
    runId: String,
    evidenceId: String
)

/**
 * The works on which a researcher had the largest team (`maximumCoauthorsWorkIds` of the stats row;
 * at most Spark's bound). `truncated` when Spark kept fewer IDs than there are such works.
 */
final case class MaxTeamWorks(
    researcherId: String,
    window: String,
    workIds: Vector[String],
    total: Int,
    truncated: Boolean,
    evidenceIds: Vector[String]
)

/** One supporting work of a coauthor edge. `title` is untrusted source text (data). */
final case class SupportFact(workId: String, title: Option[String], year: Int, evidenceId: String)

/** The supporting works read for one coauthor edge, or why there are none (`missingCode`). */
final case class EdgeSupport(
    coauthorEdgeId: String,
    works: Vector[SupportFact],
    limit: Int,
    truncated: Boolean,
    missingCode: Option[String]
)

/**
 * One COAUTHORED_WITH edge as loaded in the graph: endpoints, weight (joint publication count),
 * first and last collaboration years, and provenance (run, snapshot, coauthor policy version, the
 * coauthor edge it was built from). Cited by `evidenceId` (COAUTHOR_EDGE).
 */
final case class EdgeFact(
    graphEdgeId: String,
    coauthorEdgeId: String,
    researcherA: String,
    researcherB: String,
    window: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    runId: String,
    snapshot: String,
    policyVersion: String,
    evidenceId: String,
    support: EdgeSupport
)

/** One hop of a path, in path direction, over `edge`. */
final case class HopFact(fromResearcherId: String, toResearcherId: String, edge: EdgeFact)

/** One shortest path, cited by `evidenceId` (GRAPH_PATH with the full researcher sequence). */
final case class PathFact(researcherIds: Vector[String], hops: Vector[HopFact], evidenceId: String)

/**
 * The shortest-path search between two resolved researchers in a window, at most `maxDepth` hops
 * (the plan's maxPathDepth). `distance` is None when no path within `maxDepth` exists, or when the
 * read failed (then `failed` holds the missing code).
 */
final case class PathSearch(
    fromResearcherId: String,
    toResearcherId: String,
    window: String,
    maxDepth: Int,
    limit: Int,
    distance: Option[Int],
    paths: Vector[PathFact],
    truncated: Boolean,
    failed: Option[String]
)

/** A direct coauthor. `coauthorName` is untrusted source text (data). */
final case class CoauthorFact(coauthorId: String, coauthorName: Option[String], edge: EdgeFact)

/** The direct coauthors of a resolved researcher in a window, at most `limit`. */
final case class CoauthorList(
    researcherId: String,
    window: String,
    limit: Int,
    coauthors: Vector[CoauthorFact],
    truncated: Boolean,
    failed: Option[String]
)

/** A researcher's community membership, cited by a COMMUNITY evidence item (researcher target). */
final case class MembershipFact(
    researcherId: String,
    window: String,
    communityLabel: String,
    communityKey: String,
    communitySize: Long,
    methodVersion: String,
    runId: String,
    evidenceId: String
)

/**
 * The stored bridge row of a researcher (`researcher-bridge-metrics`): direct degree, edges into
 * other communities, communities reached, and the measure name. Cited by a SOURCE_RECORD item; the
 * bridge score itself is the BRIDGE_SCORE [[MetricFact]].
 */
final case class BridgeRowFact(
    researcherId: String,
    window: String,
    bridgeMeasure: String,
    communityLabel: String,
    degree: Long,
    crossCommunityDegree: Long,
    participationCoefficient: Option[String],
    distinctCommunitiesConnected: Long,
    metricVersion: String,
    runId: String,
    evidenceId: String
)

/** A cross-community edge of a community. Labels are Spark community labels (data). */
final case class CrossEdgeFact(
    edgeId: String,
    researcherA: String,
    communityA: String,
    researcherB: String,
    communityB: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    evidenceId: String
)

/** A community joined to the focal one by `crossEdgeCount` stored edges (COMMUNITY neighbor). */
final case class NeighborFact(
    neighborLabel: String,
    neighborKey: String,
    crossEdgeCount: Int,
    edgeIds: Vector[String],
    edgeIdsTruncated: Boolean,
    evidenceId: String
)

/**
 * One community of a window: size and cross-community edge count (community-level METRIC facts),
 * internal edge count, and the bounded members, cross-community edges, and neighbors read.
 */
final case class CommunityFact(
    communityLabel: String,
    communityKey: String,
    window: String,
    size: Option[MetricFact],
    crossCommunityEdgeCount: Option[MetricFact],
    internalEdgeCount: Long,
    methodVersion: String,
    runId: String,
    members: Vector[MembershipFact],
    membersTruncated: Boolean,
    crossEdges: Vector[CrossEdgeFact],
    crossEdgesTruncated: Boolean,
    neighbors: Vector[NeighborFact],
    neighborsTruncated: Boolean
)

/** How a researcher stands in one stored ranking, relative to the returned top positions. */
sealed abstract class StandingStatus(val wire: String) {
  def high: Boolean = this == StandingStatus.InTop || this == StandingStatus.TiedAtCutoff
}

object StandingStatus {

  /** Returned among the top positions. */
  case object InTop extends StandingStatus("IN_TOP")

  /** Not returned, but holds exactly the value of the last returned position (same rank). */
  case object TiedAtCutoff extends StandingStatus("TIED_AT_CUTOFF")

  /** Strictly below the last returned position (or not ranked while the ranking was cut). */
  case object BelowTop extends StandingStatus("BELOW_TOP")

  /** The whole ranked population was returned and the researcher is not in it (no value). */
  case object NotRanked extends StandingStatus("NOT_RANKED")

  /** The ranking or the researcher's value is missing, or they contradict each other. */
  case object Undetermined extends StandingStatus("UNDETERMINED")
}

/**
 * A researcher's standing in the stored ranking of `metric`: `cutoff` is the number of returned
 * positions (the plan's graphLimit unless fewer are ranked), `competitionRank` when known.
 */
final case class Standing(
    metric: CollaborationMetric,
    status: StandingStatus,
    cutoff: Int,
    competitionRank: Option[Int],
    rankingEvidenceId: Option[String],
    reason: Option[String]
)

/** Whether a researcher stands out by direct degree, by structural bridge importance, or both. */
sealed abstract class DegreeBridgeContrast(val wire: String)

object DegreeBridgeContrast {
  case object HighDegreeAndHighBridge extends DegreeBridgeContrast("HIGH_DEGREE_AND_HIGH_BRIDGE")
  case object HighDegreeNotHighBridge extends DegreeBridgeContrast("HIGH_DEGREE_NOT_HIGH_BRIDGE")
  case object HighBridgeNotHighDegree extends DegreeBridgeContrast("HIGH_BRIDGE_NOT_HIGH_DEGREE")
  case object NeitherHigh extends DegreeBridgeContrast("NEITHER_HIGH")
  case object Undetermined extends DegreeBridgeContrast("UNDETERMINED")

  /** Rule `degree-bridge-contrast-v1`: both standings must be determined; high = IN_TOP or tied. */
  def of(degree: Standing, bridge: Standing): DegreeBridgeContrast =
    if (
      degree.status == StandingStatus.Undetermined || bridge.status == StandingStatus.Undetermined
    ) Undetermined
    else
      (degree.status.high, bridge.status.high) match {
        case (true, true)   => HighDegreeAndHighBridge
        case (true, false)  => HighDegreeNotHighBridge
        case (false, true)  => HighBridgeNotHighDegree
        case (false, false) => NeitherHigh
      }
}

/**
 * Direct degree versus structural bridge importance for one researcher, kept as two separate
 * dimensions: direct degree is DISTINCT_COAUTHOR_COUNT (C_r, how many distinct coauthors), with
 * WEIGHTED_DEGREE (W_r, repeated-collaboration intensity) beside it; bridge importance is
 * BRIDGE_SCORE (the participation coefficient of the bridge row) with the cross-community degree
 * and communities reached. `contrast` is [[DegreeBridgeContrast.of]] of the two stored-ranking
 * standings. No composite score is computed.
 */
final case class DegreeBridgeProfile(
    researcherId: String,
    window: String,
    directDegree: Option[MetricFact],
    weightedDegree: Option[MetricFact],
    bridgeScore: Option[MetricFact],
    bridgeRow: Option[BridgeRowFact],
    degreeStanding: Standing,
    bridgeStanding: Standing,
    contrast: DegreeBridgeContrast
)

/**
 * What one graph agent produced for one query: typed `result`, the core `evidence-item-v2` items
 * its facts cite (distinct, valid, in first-cited order), everything it could not provide
 * (`missing`), and every port call (`reads`).
 */
final case class GraphAgentRun[+R](
    agentVersion: String,
    queryId: String,
    windows: Vector[String],
    result: R,
    evidence: Vector[EvidenceItem],
    missing: Vector[MissingEvidence],
    reads: Vector[ReadRecord]
) {
  def runIds: Vector[String] = evidence.map(_.provenance.runId).distinct
  def complete: Boolean = missing.isEmpty
}

/** A graph agent's outcome: a run, or a refusal before any read (`GRAPH_*` codes). */
sealed trait GraphAgentOutcome[+R]

object GraphAgentOutcome {
  final case class Completed[+R](run: GraphAgentRun[R]) extends GraphAgentOutcome[R]
  final case class Refused(queryId: String, agentVersion: String, reasons: Vector[String])
      extends GraphAgentOutcome[Nothing]
}
