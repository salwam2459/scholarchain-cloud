package scholarchain.core

/**
 * Closed vocabularies used on the wire. Each is a sealed abstract class with case objects (no
 * `enum`, so the same source compiles on Scala 3.3.6 and Scala 2.12.18). Adding, removing, or
 * renaming a token is a wire change and bumps the schema version of every record that carries it.
 */

/** The dataset a record came from. `SCHOLARCHAIN` marks records derived by a pipeline stage. */
sealed abstract class SourceType(val wire: String) extends WireToken
object SourceType extends WireEnum[SourceType]("SourceType") {
  case object Dblp extends SourceType("DBLP")
  case object OpenAlex extends SourceType("OPENALEX")
  case object Orcid extends SourceType("ORCID")
  case object Crossref extends SourceType("CROSSREF")
  case object ScholarChain extends SourceType("SCHOLARCHAIN")
  val values: Vector[SourceType] = Vector(Dblp, OpenAlex, Orcid, Crossref, ScholarChain)
}

/** Entity-resolution outcome (docs/course/spec.md, "Entity linkage policy"). */
sealed abstract class MatchOutcome(val wire: String) extends WireToken
object MatchOutcome extends WireEnum[MatchOutcome]("MatchOutcome") {
  case object Accepted extends MatchOutcome("ACCEPTED")
  case object Rejected extends MatchOutcome("REJECTED")
  case object Unresolved extends MatchOutcome("UNRESOLVED")
  case object Conflict extends MatchOutcome("CONFLICT")
  val values: Vector[MatchOutcome] = Vector(Accepted, Rejected, Unresolved, Conflict)
}

/** What an evidence item points at. */
sealed abstract class EvidenceType(val wire: String) extends WireToken
object EvidenceType extends WireEnum[EvidenceType]("EvidenceType") {
  case object SourceRecord extends EvidenceType("SOURCE_RECORD")
  case object CoauthorEdge extends EvidenceType("COAUTHOR_EDGE")
  case object GraphPath extends EvidenceType("GRAPH_PATH")
  case object Metric extends EvidenceType("METRIC")
  case object Community extends EvidenceType("COMMUNITY")
  case object MatchDecision extends EvidenceType("MATCH_DECISION")
  case object TextChunk extends EvidenceType("TEXT_CHUNK")
  val values: Vector[EvidenceType] =
    Vector(SourceRecord, CoauthorEdge, GraphPath, Metric, Community, MatchDecision, TextChunk)
}

/** Collaboration measures a query may rank by (docs/course/spec.md, "What must be measured"). */
sealed abstract class CollaborationMetric(val wire: String) extends WireToken
object CollaborationMetric extends WireEnum[CollaborationMetric]("CollaborationMetric") {
  case object PublicationCount extends CollaborationMetric("PUBLICATION_COUNT")
  case object DistinctCoauthorCount extends CollaborationMetric("DISTINCT_COAUTHOR_COUNT")
  case object TotalCoauthorOccurrences extends CollaborationMetric("TOTAL_COAUTHOR_OCCURRENCES")
  case object AverageCoauthorsPerPaper extends CollaborationMetric("AVERAGE_COAUTHORS_PER_PAPER")
  case object MaximumCoauthorsOnOnePaper
      extends CollaborationMetric("MAXIMUM_COAUTHORS_ON_ONE_PAPER")
  case object WeightedDegree extends CollaborationMetric("WEIGHTED_DEGREE")
  case object ComponentSize extends CollaborationMetric("COMPONENT_SIZE")
  case object BridgeScore extends CollaborationMetric("BRIDGE_SCORE")
  case object Coreness extends CollaborationMetric("CORENESS")
  val values: Vector[CollaborationMetric] = Vector(
    PublicationCount,
    DistinctCoauthorCount,
    TotalCoauthorOccurrences,
    AverageCoauthorsPerPaper,
    MaximumCoauthorsOnOnePaper,
    WeightedDegree,
    ComponentSize,
    BridgeScore,
    Coreness
  )
}

/** Steps a runtime query plan may contain. */
sealed abstract class QueryOperation(val wire: String) extends WireToken
object QueryOperation extends WireEnum[QueryOperation]("QueryOperation") {
  case object ResolveResearchers extends QueryOperation("RESOLVE_RESEARCHERS")
  case object RankResearchers extends QueryOperation("RANK_RESEARCHERS")
  case object CollaborationMetrics extends QueryOperation("COLLABORATION_METRICS")
  case object FindPaths extends QueryOperation("FIND_PATHS")
  case object CommunityAnalysis extends QueryOperation("COMMUNITY_ANALYSIS")
  case object BridgeAnalysis extends QueryOperation("BRIDGE_ANALYSIS")
  case object SemanticContext extends QueryOperation("SEMANTIC_CONTEXT")
  case object TemporalTrend extends QueryOperation("TEMPORAL_TREND")
  val values: Vector[QueryOperation] = Vector(
    ResolveResearchers,
    RankResearchers,
    CollaborationMetrics,
    FindPaths,
    CommunityAnalysis,
    BridgeAnalysis,
    SemanticContext,
    TemporalTrend
  )
}

/** Claim verification result (docs/course/spec.md, "ClaimVerificationAgent"). */
sealed abstract class VerificationStatus(val wire: String) extends WireToken
object VerificationStatus extends WireEnum[VerificationStatus]("VerificationStatus") {
  case object Verified extends VerificationStatus("VERIFIED")
  case object PartiallySupported extends VerificationStatus("PARTIALLY_SUPPORTED")
  case object Unsupported extends VerificationStatus("UNSUPPORTED")
  case object Conflicting extends VerificationStatus("CONFLICTING")
  val values: Vector[VerificationStatus] =
    Vector(Verified, PartiallySupported, Unsupported, Conflicting)
}

/**
 * Graph node classes. `idNamespaces` lists the stable-ID namespaces a node of this class may use.
 */
sealed abstract class NodeType(val wire: String, val idNamespaces: Vector[String]) extends WireToken
object NodeType extends WireEnum[NodeType]("NodeType") {
  case object Researcher
      extends NodeType(
        "RESEARCHER",
        Vector(IdNamespace.Researcher, IdNamespace.ResearcherIdentity)
      )
  case object AuthorMention extends NodeType("AUTHOR_MENTION", Vector(IdNamespace.Mention))
  case object Work extends NodeType("WORK", Vector(IdNamespace.Work))
  case object Venue extends NodeType("VENUE", Vector(IdNamespace.Venue))
  case object Institution extends NodeType("INSTITUTION", Vector(IdNamespace.Institution))
  case object Topic extends NodeType("TOPIC", Vector(IdNamespace.Topic))
  case object TextChunk extends NodeType("TEXT_CHUNK", Vector(IdNamespace.Chunk))
  case object DatasetSnapshot
      extends NodeType("DATASET_SNAPSHOT", Vector(IdNamespace.DatasetSnapshot))
  val values: Vector[NodeType] =
    Vector(Researcher, AuthorMention, Work, Venue, Institution, Topic, TextChunk, DatasetSnapshot)
}

/**
 * Graph edge classes. `undirected` edges store their endpoints in canonical order (`fromId` sorts
 * strictly before `toId`). `fromTypes` and `toTypes` restrict the endpoint node classes; an empty
 * vector means any node class.
 */
sealed abstract class EdgeType(
    val wire: String,
    val undirected: Boolean,
    val fromTypes: Vector[NodeType],
    val toTypes: Vector[NodeType]
) extends WireToken
object EdgeType extends WireEnum[EdgeType]("EdgeType") {
  case object Authored
      extends EdgeType("AUTHORED", false, Vector(NodeType.Researcher), Vector(NodeType.Work))
  case object ResolvesTo
      extends EdgeType(
        "RESOLVES_TO",
        false,
        Vector(NodeType.AuthorMention),
        Vector(NodeType.Researcher)
      )
  case object CoauthoredWith
      extends EdgeType(
        "COAUTHORED_WITH",
        true,
        Vector(NodeType.Researcher),
        Vector(NodeType.Researcher)
      )
  case object PublishedIn
      extends EdgeType("PUBLISHED_IN", false, Vector(NodeType.Work), Vector(NodeType.Venue))
  case object AffiliatedWith
      extends EdgeType(
        "AFFILIATED_WITH",
        false,
        Vector(NodeType.Researcher),
        Vector(NodeType.Institution)
      )
  case object HasTopic
      extends EdgeType(
        "HAS_TOPIC",
        false,
        Vector(NodeType.Work, NodeType.Researcher),
        Vector(NodeType.Topic)
      )
  case object DerivedFrom extends EdgeType("DERIVED_FROM", false, Vector.empty, Vector.empty)
  case object SupportedBy extends EdgeType("SUPPORTED_BY", false, Vector.empty, Vector.empty)
  val values: Vector[EdgeType] = Vector(
    Authored,
    ResolvesTo,
    CoauthoredWith,
    PublishedIn,
    AffiliatedWith,
    HasTopic,
    DerivedFrom,
    SupportedBy
  )

  /**
   * Property keys every COAUTHORED_WITH edge must carry (docs/course/spec.md), each with a typed
   * value checked by GraphEdge's validator: `jointPublicationCount` a positive integer,
   * `firstCollaborationYear` and `lastCollaborationYear` non-negative integer years (first <=
   * last), and `window` the graph window as `<start>-<end>` (canonical [[TimeWindow]] text) that
   * contains both years.
   */
  val CoauthoredWithRequiredProperties: Vector[String] =
    Vector("jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear", "window")
}

/** The authoritative identifier a work ID is derived from. */
sealed abstract class WorkIdNamespace(val wire: String) extends WireToken
object WorkIdNamespace extends WireEnum[WorkIdNamespace]("WorkIdNamespace") {
  case object Doi extends WorkIdNamespace("doi")
  case object DblpKey extends WorkIdNamespace("dblp")
  case object OpenAlexWork extends WorkIdNamespace("openalex")
  case object Arxiv extends WorkIdNamespace("arxiv")
  val values: Vector[WorkIdNamespace] = Vector(Doi, DblpKey, OpenAlexWork, Arxiv)
}

/**
 * External researcher identifier schemes. All three are stored as ExternalId values; only `orcid`
 * is a validated scheme that can become a researcher ID (see ResearcherId).
 */
sealed abstract class ExternalIdScheme(val wire: String) extends WireToken
object ExternalIdScheme extends WireEnum[ExternalIdScheme]("ExternalIdScheme") {
  case object Orcid extends ExternalIdScheme("orcid")
  case object OpenAlexAuthor extends ExternalIdScheme("openalex-author")
  case object DblpPerson extends ExternalIdScheme("dblp-person")
  val values: Vector[ExternalIdScheme] = Vector(Orcid, OpenAlexAuthor, DblpPerson)
}

/** Machine-readable validation failure classes. */
sealed abstract class ValidationCode(val wire: String) extends WireToken
object ValidationCode extends WireEnum[ValidationCode]("ValidationCode") {
  case object DecodeFailure extends ValidationCode("DECODE_FAILURE")
  case object MissingField extends ValidationCode("MISSING_FIELD")
  case object MissingProvenance extends ValidationCode("MISSING_PROVENANCE")
  case object UnsupportedSchemaVersion extends ValidationCode("UNSUPPORTED_SCHEMA_VERSION")
  case object MalformedId extends ValidationCode("MALFORMED_ID")
  case object IdMismatch extends ValidationCode("ID_MISMATCH")
  case object ConfidenceOutOfRange extends ValidationCode("CONFIDENCE_OUT_OF_RANGE")
  case object NonCanonicalPair extends ValidationCode("NON_CANONICAL_PAIR")
  case object InvalidWindow extends ValidationCode("INVALID_WINDOW")
  case object InvalidValue extends ValidationCode("INVALID_VALUE")
  val values: Vector[ValidationCode] = Vector(
    DecodeFailure,
    MissingField,
    MissingProvenance,
    UnsupportedSchemaVersion,
    MalformedId,
    IdMismatch,
    ConfidenceOutOfRange,
    NonCanonicalPair,
    InvalidWindow,
    InvalidValue
  )
}
