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
  // Phase 11 (repair 01): match decision v2 binds the decision stage into the decision ID (see
  // scholarchain.core.MatchDecisionId), so an LLM adjudication no longer shares its ID with the
  // policy decision it supersedes. The JSON shape is unchanged. v1 stays accepted for policy-stage
  // decisions only: their ID formula is unchanged, so a v1 policy decision is still unambiguous. A
  // v1 adjudicated decision (modelVersion and promptVersion set) is rejected, because its stored ID
  // is the ID of its base decision.
  val MatchDecisionV1: String = "match-decision-v1"
  val MatchDecisionV2: String = "match-decision-v2"
  val MatchDecision: Schema =
    Schema("MatchDecision", MatchDecisionV2, Set(MatchDecisionV1, MatchDecisionV2))
  val GraphNode: Schema = only("GraphNode", "graph-node-v1")
  val GraphEdge: Schema = only("GraphEdge", "graph-edge-v1")
  // Phase 9: evidence item v2 adds the typed exact `value` (required on METRIC) and
  // `relatedCommunityId`, and lets METRIC and COMMUNITY evidence target a community ID; the evidence
  // ID formula gains both fields. Evidence bundle v2 is v1 with v2 items (bundle ID formula
  // unchanged). Neither v1 is accepted: a v1 METRIC item has no value to verify against (accepting
  // it would bring back numeric checks on untrusted text), its stored evidence ID was computed
  // with the v1 part list, and no runtime wrote v1 items or bundles before Phase 9.
  val EvidenceItem: Schema = only("EvidenceItem", "evidence-item-v2")
  val EvidenceBundle: Schema = only("EvidenceBundle", "evidence-bundle-v2")
  // Phase 9: query plan v2 adds intents, venues, institutions, and comparisonWindows. v1 is not
  // accepted: no runtime wrote v1 plans before Phase 9, and a v1 plan has no intents to recover.
  // The two Phase 9 CollaborationMetric tokens (COMMUNITY_SIZE, CROSS_COMMUNITY_EDGE_COUNT) are
  // part of v2 from the start: v2 is introduced in the same uncommitted phase, so no v2 plan was
  // written without them, and the frozen v2 examples are unchanged.
  val QueryPlan: Schema = only("QueryPlan", "query-plan-v2")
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

  // Phase 7: Spark run descriptors read by the storage loaders. The v1 strings are the ones the
  // Phase 6 Spark job already writes, so existing outputs stay readable. Load manifest v2 (Phase 7,
  // repair 02) adds the JSON Lines copy of every table and the DynamoDB item-key duplicate count;
  // v1 stays accepted (see scholarchain.core.LoadManifest for the per-version rules).
  val LoadManifestV1: String = "spark-load-manifest-v1"
  val LoadManifestV2: String = "spark-load-manifest-v2"
  val LoadManifest: Schema =
    Schema("LoadManifest", LoadManifestV2, Set(LoadManifestV1, LoadManifestV2))
  val ReproductionManifest: Schema =
    only("ReproductionManifest", "spark-reproduction-manifest-v1")

  // Phase 9: per-mention affiliations, written by Hadoop J02 and read by Spark and the runtime.
  val AuthorAffiliation: Schema = only("AuthorAffiliation", "author-affiliation-v1")

  // Phase 9: the durable runtime audit record of one query (audit stage). It carries Provenance
  // (no new exemption).
  val QueryAudit: Schema = only("QueryAudit", "query-audit-v1")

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
    OrcidProfile,
    LoadManifest,
    ReproductionManifest,
    AuthorAffiliation,
    QueryAudit
  )
}

/**
 * The registry of record types that do not carry a `provenance` field, with the reason. Every other
 * record type in [[SchemaVersions.all]] must carry Provenance, and its validator rejects a missing
 * one. The human accepted the first four exceptions in Phase 3 (repair 01) and the two Phase 7
 * run-descriptor exceptions (LoadManifest, ReproductionManifest) in Phase 7 (repair 02), as they
 * are. Adding one is a contract change that needs human approval.
 */
object ProvenancePolicy {
  val exemptions: Map[String, String] = Map(
    "Provenance" -> "it is the provenance record itself",
    "QueryPlan" -> "request type derived from untrusted user input; carries plannerVersion",
    "AnswerClaim" -> "response type; grounded through evidenceIds that point at EvidenceItems",
    "AnswerResponse" ->
      "response type; points at its EvidenceBundle and records prompt and model versions",
    "LoadManifest" ->
      ("run descriptor (accepted, Phase 7): names its run by runId, snapshot, stage, and " +
        "codeVersion and points at the run's RunManifest, which carries the Provenance"),
    "ReproductionManifest" ->
      ("run descriptor (accepted, Phase 7): carries the validated run identity (runId, " +
        "fingerprint, nonce, upstream run IDs); the run's RunManifest carries the Provenance")
  )

  /** The exceptions the human accepted in Phase 3 (repair 01). */
  val acceptedPhase3: Set[String] = Set("Provenance", "QueryPlan", "AnswerClaim", "AnswerResponse")

  /** The exceptions the human accepted in Phase 7 (repair 02). */
  val acceptedPhase7: Set[String] = Set("LoadManifest", "ReproductionManifest")

  /** Every human-accepted exception; equals the keys of [[exemptions]]. */
  val accepted: Set[String] = acceptedPhase3 ++ acceptedPhase7

  def carriesProvenance(schema: SchemaVersions.Schema): Boolean =
    !exemptions.contains(schema.recordType)
}
