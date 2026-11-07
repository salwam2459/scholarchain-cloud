package scholarchain.core

/**
 * Wire schema versions, one per record type.
 *
 * Rule: any change to a record's JSON (field added, removed, renamed, retyped, or a vocabulary
 * token changed) bumps that record's version and updates its frozen wire example. A reader accepts
 * only the versions listed in `accepted`; anything else is rejected as UNSUPPORTED_SCHEMA_VERSION.
 */
object SchemaVersions {

  final case class Schema(recordType: String, current: String, accepted: Set[String])

  private def only(recordType: String, version: String): Schema =
    Schema(recordType, version, Set(version))

  val Provenance: Schema = only("Provenance", "provenance-v1")
  val WorkRecord: Schema = only("WorkRecord", "work-record-v1")
  val AuthorMention: Schema = only("AuthorMention", "author-mention-v1")
  val CanonicalResearcher: Schema = only("CanonicalResearcher", "canonical-researcher-v1")
  val AuthorshipRecord: Schema = only("AuthorshipRecord", "authorship-v1")
  val PublicationTeam: Schema = only("PublicationTeam", "publication-team-v1")
  val CoauthorPairCandidate: Schema = only("CoauthorPairCandidate", "coauthor-pair-candidate-v1")
  val CoauthorEdge: Schema = only("CoauthorEdge", "coauthor-edge-v1")
  val ResearcherMetrics: Schema = only("ResearcherMetrics", "researcher-metrics-v1")
  val Venue: Schema = only("Venue", "venue-v1")
  val Institution: Schema = only("Institution", "institution-v1")
  val Topic: Schema = only("Topic", "topic-v1")
  val MatchDecision: Schema = only("MatchDecision", "match-decision-v1")
  val GraphNode: Schema = only("GraphNode", "graph-node-v1")
  val GraphEdge: Schema = only("GraphEdge", "graph-edge-v1")
  val EvidenceItem: Schema = only("EvidenceItem", "evidence-item-v1")
  val EvidenceBundle: Schema = only("EvidenceBundle", "evidence-bundle-v1")
  val QueryPlan: Schema = only("QueryPlan", "query-plan-v1")
  val AnswerClaim: Schema = only("AnswerClaim", "answer-claim-v1")
  val AnswerResponse: Schema = only("AnswerResponse", "answer-response-v1")
  val RunManifest: Schema = only("RunManifest", "run-manifest-v1")

  // Phase 4: mention-level records written by Hadoop before entity resolution.
  val MentionPublicationTeam: Schema =
    only("MentionPublicationTeam", "mention-publication-team-v1")
  val AuthorPaperRecord: Schema = only("AuthorPaperRecord", "author-paper-v1")
  val MentionPairCandidate: Schema = only("MentionPairCandidate", "mention-pair-candidate-v1")

  // Phase 5: entity-resolution inputs written by Hadoop (J06 candidates, J02 ORCID profiles). The
  // version strings are the ones the Phase 4 Hadoop stand-ins already wrote, so existing outputs
  // stay readable.
  val MatchCandidate: Schema = only("MatchCandidate", "hadoop-match-candidate-v1")
  val OrcidProfile: Schema = only("OrcidProfile", "orcid-profile-v1")

  val all: Vector[Schema] = Vector(
    Provenance,
    WorkRecord,
    AuthorMention,
    CanonicalResearcher,
    AuthorshipRecord,
    PublicationTeam,
    CoauthorPairCandidate,
    CoauthorEdge,
    ResearcherMetrics,
    Venue,
    Institution,
    Topic,
    MatchDecision,
    GraphNode,
    GraphEdge,
    EvidenceItem,
    EvidenceBundle,
    QueryPlan,
    AnswerClaim,
    AnswerResponse,
    RunManifest,
    MentionPublicationTeam,
    AuthorPaperRecord,
    MentionPairCandidate,
    MatchCandidate,
    OrcidProfile
  )
}

/**
 * The registry of record types that do not carry a `provenance` field, with the reason. Every other
 * record type in [[SchemaVersions.all]] must carry Provenance, and its validator rejects a missing
 * one. The human accepted exactly these four exceptions in Phase 3 (repair 01). Adding one is a
 * contract change that needs human approval.
 */
object ProvenancePolicy {
  val exemptions: Map[String, String] = Map(
    "Provenance" -> "it is the provenance record itself",
    "QueryPlan" -> "request type derived from untrusted user input; carries plannerVersion",
    "AnswerClaim" -> "response type; grounded through evidenceIds that point at EvidenceItems",
    "AnswerResponse" ->
      "response type; points at its EvidenceBundle and records prompt and model versions"
  )

  def carriesProvenance(schema: SchemaVersions.Schema): Boolean =
    !exemptions.contains(schema.recordType)
}
