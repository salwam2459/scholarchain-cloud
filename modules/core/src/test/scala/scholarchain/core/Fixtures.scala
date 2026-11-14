package scholarchain.core

import scholarchain.core.resolution.{
  MatchCandidate,
  MatchCandidateKind,
  OrcidEmployment,
  OrcidProfile
}

/**
 * Synthetic records used by the core tests. All identifiers, names, and DOIs are synthetic: the DOI
 * uses prefix 10.0000 with a `synthetic` suffix, and the ORCID iDs are in the 0000-0000-0000 block
 * (outside the assignment ranges recorded in datasets/dataset-manifest.yaml) with valid MOD 11-2
 * check characters.
 */
object Fixtures {

  def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(s"fixture construction failed: $m"), a => a)

  val Snapshot = "2026-10-31"
  val DblpKey = "synthetic/conf/Example1"
  val DoiValue = "10.0000/synthetic.work.1"
  val OrcidA = "0000-0000-0000-001X"
  val OrcidB = "0000-0000-0000-0028"
  val CoauthorPolicy = "coauthor-policy-1"
  val ErPolicy = "er-policy-1"
  val QueryId = "qry-synthetic-1"
  val ExcerptText = "A bounded supporting excerpt."

  val Stage = "hadoop.parse-dblp"
  val CodeVersion = "code-0.1.0"
  val InputManifestDigest: String = Sha256.contentHash("synthetic input manifest 1")
  val ConfigDigest: String = Sha256.contentHash("synthetic config 1")
  val Nonce1 = "6f1c2a9e4b7d3c5a8e0f1b2d3c4a5e6f"
  val Nonce2 = "00112233445566778899aabbccddeeff"

  val fingerprint: String = ok(
    RunFingerprint.of(Stage, CodeVersion, InputManifestDigest, ConfigDigest)
  )
  val runId: String = ok(RunId.of(Stage, CodeVersion, InputManifestDigest, ConfigDigest, Nonce1))
  val runId2: String = ok(RunId.of(Stage, CodeVersion, InputManifestDigest, ConfigDigest, Nonce2))
  val workId: String = ok(WorkId.of(WorkIdNamespace.Doi, DoiValue))
  val venueId: String = ok(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", "synthetic/conf"))
  val researcherA: String = ok(ResearcherId.orcid(OrcidA))
  val researcherB: String = ok(ResearcherId.orcid(OrcidB))
  val identityResearcher: String = ok(ResearcherId.identity(ErPolicy, "anchor-1"))
  val window: TimeWindow = TimeWindow(2015, 2026)
  val coauthorEdgeId: String = ok(
    CoauthorEdgeId.of(researcherA, researcherB, window, CoauthorPolicy)
  )
  val textHash: String = Sha256.contentHash(ExcerptText)
  val chunkId: String = ok(ChunkId.of(workId, Snapshot, "abstract", 0, textHash))

  val provenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.Dblp,
    DblpKey,
    Snapshot,
    runId,
    "hadoop.parse-dblp",
    None,
    Vector.empty
  )

  val derivedProvenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.ScholarChain,
    workId,
    Snapshot,
    runId,
    "spark.coauthor-graph",
    Some(CoauthorPolicy),
    Vector(workId)
  )

  val mention1: AuthorMention = AuthorMention(
    SchemaVersions.AuthorMention.current,
    ok(MentionId.of(SourceType.Dblp, DblpKey, 1)),
    workId,
    SourceType.Dblp,
    DblpKey,
    1,
    "Ada Example",
    "ada example",
    Some(OrcidA),
    None,
    provenance
  )

  val mention2: AuthorMention = AuthorMention(
    SchemaVersions.AuthorMention.current,
    ok(MentionId.of(SourceType.Dblp, DblpKey, 2)),
    workId,
    SourceType.Dblp,
    DblpKey,
    2,
    "Bo Sample",
    "bo sample",
    None,
    Some("synthetic/person2"),
    provenance
  )

  val work: WorkRecord = WorkRecord(
    SchemaVersions.WorkRecord.current,
    workId,
    WorkIdNamespace.Doi,
    DoiValue,
    SourceType.Dblp,
    DblpKey,
    "A Synthetic Study of Coauthorship",
    "a synthetic study of coauthorship",
    Some(2020),
    Some(venueId),
    Some(DoiValue),
    None,
    Vector(mention1, mention2),
    None,
    provenance
  )

  val venue: Venue = Venue(
    SchemaVersions.Venue.current,
    venueId,
    "dblp-venue",
    "synthetic/conf",
    "Synthetic Conference",
    provenance
  )

  val institution: Institution = Institution(
    SchemaVersions.Institution.current,
    ok(EntityKeyId.of(IdNamespace.Institution, "synthetic-institution", "inst-1")),
    "synthetic-institution",
    "inst-1",
    "Synthetic Institute",
    Some("ZZ"),
    provenance
  )

  val topic: Topic = Topic(
    SchemaVersions.Topic.current,
    ok(EntityKeyId.of(IdNamespace.Topic, "synthetic-topic", "topic-1")),
    "synthetic-topic",
    "topic-1",
    "distributed systems",
    provenance
  )

  val canonicalResearcher: CanonicalResearcher = CanonicalResearcher(
    SchemaVersions.CanonicalResearcher.current,
    researcherA,
    Some(ExternalId(ExternalIdScheme.Orcid, OrcidA)),
    None,
    ErPolicy,
    "Ada Example",
    Vector(ExternalId(ExternalIdScheme.Orcid, OrcidA)),
    Vector(mention1.mentionId),
    0.97,
    provenance.copy(producer = "entity-resolution.resolve", policyVersion = Some(ErPolicy))
  )

  val identityOnlyResearcher: CanonicalResearcher = canonicalResearcher.copy(
    researcherId = identityResearcher,
    idBasis = None,
    identityAnchor = Some("anchor-1"),
    displayName = "Bo Sample",
    externalIds = Vector.empty,
    mentionIds = Vector(mention2.mentionId),
    confidence = 0.8
  )

  val matchDecision: MatchDecision = MatchDecision(
    SchemaVersions.MatchDecision.current,
    ok(MatchDecisionId.of(mention1.mentionId, researcherA, ErPolicy, runId)),
    mention1.mentionId,
    researcherA,
    Map(
      "orcidExact" -> 1.0,
      "nameSimilarity" -> 0.92,
      "venueOverlap" -> 0.5,
      "coauthorOverlap" -> 0.25,
      "affiliationMatch" -> 0.0
    ),
    Vector("EXACT_ORCID"),
    MatchOutcome.Accepted,
    0.97,
    Vector("ORCID_MATCH"),
    ErPolicy,
    None,
    None,
    "2026-10-31T12:00:00Z",
    runId,
    provenance.copy(producer = "entity-resolution.resolve", policyVersion = Some(ErPolicy))
  )

  /**
   * Phase 11 (repair 01): the LLM adjudication that supersedes [[matchDecision]] in the same run.
   */
  val adjudicatedDecision: MatchDecision = matchDecision.copy(
    decisionId = ok(
      MatchDecisionId.adjudicated(
        mention1.mentionId,
        researcherA,
        ErPolicy,
        runId,
        "synthetic-model-1",
        "er-adjudication-prompt-1"
      )
    ),
    rulesFired = Vector("EXACT_ORCID", "llm-adjudication"),
    reasonCodes = Vector("ORCID_MATCH", "LLM_ADJUDICATED"),
    modelVersion = Some("synthetic-model-1"),
    promptVersion = Some("er-adjudication-prompt-1")
  )

  val authorship: AuthorshipRecord = AuthorshipRecord(
    SchemaVersions.AuthorshipRecord.current,
    workId,
    researcherA,
    mention1.mentionId,
    1,
    Some(2020),
    0.97,
    Some(matchDecision.decisionId),
    provenance.copy(producer = "entity-resolution.resolve", policyVersion = Some(ErPolicy))
  )

  val team: PublicationTeam = PublicationTeam(
    SchemaVersions.PublicationTeam.current,
    workId,
    Some(2020),
    Vector(researcherA, researcherB),
    2,
    provenance.copy(producer = "hadoop.team-extraction")
  )

  val pairCandidate: CoauthorPairCandidate = CoauthorPairCandidate(
    SchemaVersions.CoauthorPairCandidate.current,
    researcherA,
    researcherB,
    workId,
    2020,
    1,
    2,
    2,
    provenance.copy(producer = "hadoop.pair-expansion")
  )

  // ---- Phase 4 mention-level records (before entity resolution)

  /** The third author slot of the synthetic work (mention1 and mention2 are slots 1 and 2). */
  val mentionId3: String = ok(MentionId.of(SourceType.Dblp, DblpKey, 3))

  /** Three author mentions in source author order (not sorted: b139..., 8168..., 7ebe...). */
  val mentionTeam: MentionPublicationTeam = MentionPublicationTeam(
    SchemaVersions.MentionPublicationTeam.current,
    workId,
    SourceType.Dblp,
    DblpKey,
    Some(2020),
    Vector(mention1.mentionId, mention2.mentionId, mentionId3),
    provenance.copy(producer = "hadoop.publication-team")
  )

  val authorPaper: AuthorPaperRecord = AuthorPaperRecord(
    SchemaVersions.AuthorPaperRecord.current,
    mention2.mentionId,
    workId,
    SourceType.Dblp,
    DblpKey,
    2,
    Some(2020),
    provenance.copy(producer = "hadoop.publication-team")
  )

  /** Slots 3 and 1 of the team: mention 3 (7ebe...) sorts first, so A is at position 3. */
  val mentionPair: MentionPairCandidate = MentionPairCandidate(
    SchemaVersions.MentionPairCandidate.current,
    mentionId3,
    mention1.mentionId,
    workId,
    SourceType.Dblp,
    DblpKey,
    Some(2020),
    3,
    1,
    3,
    provenance.copy(producer = "hadoop.pair-expansion")
  )

  // ---- Phase 5 entity-resolution inputs

  val OpenAlexWorkKey = "W0000000001"
  val openAlexWorkId: String = ok(WorkId.of(WorkIdNamespace.OpenAlexWork, OpenAlexWorkKey))

  /** The first author slot of the synthetic OpenAlex work (94bc..., which sorts before b139...). */
  val openAlexMentionId: String = ok(MentionId.of(SourceType.OpenAlex, OpenAlexWorkKey, 1))

  val CandidateFeatureVersion = "candidate-features-1"

  /** A cross-source mention candidate: OpenAlex slot 1 (A) and DBLP slot 1 (B). */
  val matchCandidate: MatchCandidate = MatchCandidate(
    SchemaVersions.MatchCandidate.current,
    MatchCandidate.keyOf(openAlexMentionId, mention1.mentionId),
    MatchCandidateKind.Mention,
    openAlexMentionId,
    mention1.mentionId,
    SourceType.OpenAlex,
    SourceType.Dblp,
    openAlexWorkId,
    workId,
    Vector("M0|example|a", "M1|example|a|y2020"),
    Vector(
      "blockCount" -> 2.0,
      "nameExact" -> 1.0,
      "nameJaroWinkler" -> 0.987654,
      "yearGap" -> -1.0
    ),
    CandidateFeatureVersion,
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      MatchCandidate.keyOf(openAlexMentionId, mention1.mentionId),
      Snapshot,
      runId,
      "hadoop.j06-candidate-join",
      Some(CandidateFeatureVersion),
      Vector(openAlexMentionId, mention1.mentionId)
    )
  )

  /** A work candidate: the DOI work (A) and the OpenAlex work (B). */
  val workCandidate: MatchCandidate = matchCandidate.copy(
    candidateKey = MatchCandidate.keyOf(workId, openAlexWorkId),
    kind = MatchCandidateKind.Work,
    entityA = workId,
    entityB = openAlexWorkId,
    sourceA = SourceType.Dblp,
    sourceB = SourceType.OpenAlex,
    workA = workId,
    workB = openAlexWorkId,
    blockKeys = Vector("W0|synthetic|work"),
    features = Vector("doiBothKnown" -> 0.0, "titleExact" -> 1.0),
    provenance = matchCandidate.provenance.copy(
      sourceRecordId = MatchCandidate.keyOf(workId, openAlexWorkId),
      derivedFrom = Vector(workId, openAlexWorkId)
    )
  )

  val orcidEmployment: OrcidEmployment = OrcidEmployment(
    Some(institution.institutionId),
    "Synthetic Institute",
    None,
    Some(2015),
    None
  )

  val orcidProfile: OrcidProfile = OrcidProfile(
    SchemaVersions.OrcidProfile.current,
    OrcidA,
    researcherA,
    Some("Ada"),
    Some("Example"),
    None,
    "ada example",
    Vector(orcidEmployment),
    Vector(DoiValue),
    2,
    Some("2026-10-01T00:00:00Z"),
    None,
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.Orcid,
      OrcidA,
      Snapshot,
      runId,
      "hadoop.j02-source-normalize",
      Some("source-normalization-1"),
      Vector.empty
    )
  )

  // ---- Phase 9 affiliations

  val affiliationProvenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.OpenAlex,
    OpenAlexWorkKey,
    Snapshot,
    runId,
    "hadoop.j02-source-normalize",
    Some("source-normalization-1"),
    Vector.empty
  )

  /** OpenAlex slot 1: one identified institution and its raw affiliation string. */
  val openAlexAffiliation: AuthorAffiliation = AuthorAffiliation(
    SchemaVersions.AuthorAffiliation.current,
    openAlexMentionId,
    openAlexWorkId,
    SourceType.OpenAlex,
    OpenAlexWorkKey,
    1,
    Vector(institution.institutionId),
    Vector("Synthetic Institute, Example City"),
    affiliationProvenance
  )

  /** Crossref slot 2 of the DOI work: raw names only (Crossref identifies no institutions). */
  val crossrefAffiliation: AuthorAffiliation = AuthorAffiliation(
    SchemaVersions.AuthorAffiliation.current,
    ok(MentionId.of(SourceType.Crossref, DoiValue, 2)),
    workId,
    SourceType.Crossref,
    DoiValue,
    2,
    Vector.empty,
    Vector("Example Lab", "Synthetic University"),
    affiliationProvenance.copy(sourceDataset = SourceType.Crossref, sourceRecordId = DoiValue)
  )

  val coauthorEdge: CoauthorEdge = CoauthorEdge(
    SchemaVersions.CoauthorEdge.current,
    coauthorEdgeId,
    researcherA,
    researcherB,
    window,
    CoauthorPolicy,
    1L,
    2020,
    2020,
    Vector(workId),
    derivedProvenance
  )

  val metrics: ResearcherMetrics = ResearcherMetrics(
    SchemaVersions.ResearcherMetrics.current,
    researcherA,
    window,
    "metrics-1",
    4L,
    3L,
    6L,
    1.5,
    2L,
    6.0,
    "cc-1",
    3L,
    Some("community-1"),
    Some("approximateBetweenness"),
    Some(0.25),
    Some(2),
    derivedProvenance.copy(producer = "spark.metrics")
  )

  val graphNode: GraphNode = GraphNode(
    SchemaVersions.GraphNode.current,
    researcherA,
    NodeType.Researcher,
    "Ada Example",
    Map("displayName" -> "Ada Example"),
    derivedProvenance.copy(producer = "storage.neptune-loader")
  )

  val graphEdge: GraphEdge = GraphEdge(
    SchemaVersions.GraphEdge.current,
    ok(
      GraphEdgeId
        .of(EdgeType.CoauthoredWith, researcherA, researcherB, CoauthorPolicy, coauthorEdgeId)
    ),
    EdgeType.CoauthoredWith,
    researcherA,
    researcherB,
    CoauthorPolicy,
    coauthorEdgeId,
    Map(
      "jointPublicationCount" -> "1",
      "firstCollaborationYear" -> "2020",
      "lastCollaborationYear" -> "2020",
      "window" -> "2015-2026"
    ),
    derivedProvenance.copy(producer = "storage.neptune-loader")
  )

  /** Sets the evidence ID recomputed from the item's own fields. */
  def withEvidenceId(e: EvidenceItem): EvidenceItem = e.copy(evidenceId = ok(EvidenceId.ofItem(e)))

  val textEvidence: EvidenceItem = withEvidenceId(
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      "",
      EvidenceType.TextChunk,
      chunkId,
      Some(workId),
      "urn:scholarchain:synthetic:chunk:1",
      Some(chunkId),
      None,
      None,
      None,
      None,
      None,
      None,
      0.842,
      Some(ExcerptText),
      Some(textHash),
      provenance.copy(producer = "rag.semantic-context")
    )
  )

  val metricEvidence: EvidenceItem = withEvidenceId(
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      "",
      EvidenceType.Metric,
      researcherA,
      None,
      "urn:scholarchain:synthetic:metrics:1",
      None,
      None,
      Some(CollaborationMetric.DistinctCoauthorCount),
      Some(MetricValue.ofLong(metrics.distinctCoauthorCount)),
      Some(window),
      None,
      None,
      1.0,
      None,
      None,
      derivedProvenance.copy(producer = "rag.collaboration-metrics")
    )
  )

  val bundle: EvidenceBundle = EvidenceBundle(
    SchemaVersions.EvidenceBundle.current,
    ok(EvidenceBundleId.of(QueryId, Vector(textEvidence.evidenceId, metricEvidence.evidenceId))),
    QueryId,
    Vector(textEvidence, metricEvidence),
    false,
    derivedProvenance.copy(producer = "rag.evidence-builder")
  )

  val queryPlan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan.current,
    QueryId,
    "Which researchers have the most distinct coauthors since 2015?",
    Vector(QueryIntent.ResearcherRanking, QueryIntent.TopicFilter),
    Vector(QueryOperation.RankResearchers, QueryOperation.CollaborationMetrics),
    Vector.empty,
    Some(window),
    Vector.empty,
    Vector("distributed systems"),
    Vector.empty,
    Vector.empty,
    Some(CollaborationMetric.DistinctCoauthorCount),
    QueryLimits(100, 30, 6, 50),
    "planner-1"
  )

  /** A v2 plan that uses every new field: a temporal comparison at one venue and institution. */
  val temporalQueryPlan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan.current,
    "qry-synthetic-2",
    "How did Example Researcher's collaborations at Example University change?",
    Vector(QueryIntent.TemporalComparison, QueryIntent.InstitutionFilter),
    Vector(
      QueryOperation.ResolveResearchers,
      QueryOperation.CollaborationMetrics,
      QueryOperation.TemporalTrend
    ),
    Vector("Example Researcher"),
    None,
    Vector(TimeWindow(2010, 2014), TimeWindow(2015, 2026)),
    Vector.empty,
    Vector("Example Conference"),
    Vector("Example University"),
    Some(CollaborationMetric.DistinctCoauthorCount),
    QueryLimits(100, 30, 6, 50),
    "planner-2"
  )

  val claim: AnswerClaim = AnswerClaim(
    SchemaVersions.AnswerClaim.current,
    "claim-1",
    "The researcher has 3 distinct coauthors in the 2015 to 2026 window.",
    Vector(metricEvidence.evidenceId),
    VerificationStatus.Verified,
    Some("Depends on the identity-resolution policy and dataset snapshots.")
  )

  val answer: AnswerResponse = AnswerResponse(
    SchemaVersions.AnswerResponse.current,
    QueryId,
    "One researcher ranked by distinct coauthors.",
    Vector(claim),
    bundle.bundleId,
    VerificationStatus.Verified,
    Vector("synthesis-prompt-1"),
    Vector("model-placeholder")
  )

  val runManifest: RunManifest = RunManifest(
    SchemaVersions.RunManifest.current,
    runId,
    Nonce1,
    fingerprint,
    Stage,
    CodeVersion,
    InputManifestDigest,
    ConfigDigest,
    "2026-10-31T11:00:00Z",
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      InputManifestDigest,
      Snapshot,
      runId,
      Stage,
      None,
      Vector.empty
    )
  )

  val communityEvidence: EvidenceItem = withEvidenceId(
    metricEvidence.copy(
      evidenceType = EvidenceType.Community,
      sourceUri = "urn:scholarchain:synthetic:community:1",
      metric = None,
      value = None,
      communityId = Some("community-1")
    )
  )

  val pathEvidence: EvidenceItem = withEvidenceId(
    metricEvidence.copy(
      evidenceType = EvidenceType.GraphPath,
      targetId = researcherB,
      sourceUri = "urn:scholarchain:synthetic:path:1",
      graphPath = Some(Vector(researcherA, researcherB)),
      metric = None,
      value = None,
      window = None
    )
  )

  // Phase 9 community-level evidence (evidence-item-v2). The labels are synthetic stand-ins for
  // the Spark `communityId` column.
  val CommunityLabel1 = "community-1"
  val CommunityLabel2 = "community-2"
  val communityId1: String = ok(CommunityId.of(CommunityLabel1, window))

  /** COMMUNITY_SIZE of community-1 in the window, targeting the community ID. */
  val communitySizeEvidence: EvidenceItem = withEvidenceId(
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      "",
      EvidenceType.Metric,
      communityId1,
      None,
      "urn:scholarchain:synthetic:communities:1",
      None,
      None,
      Some(CollaborationMetric.CommunitySize),
      Some(MetricValue.ofLong(2L)),
      Some(window),
      Some(CommunityLabel1),
      None,
      1.0,
      None,
      None,
      derivedProvenance.copy(producer = "rag.community-analyst")
    )
  )

  /** community-1 neighbors community-2 in the window (COMMUNITY evidence, community target). */
  val neighborCommunityEvidence: EvidenceItem = withEvidenceId(
    communitySizeEvidence.copy(
      evidenceType = EvidenceType.Community,
      sourceUri = "urn:scholarchain:synthetic:cross-community-edges:1",
      metric = None,
      value = None,
      relatedCommunityId = Some(CommunityLabel2)
    )
  )

  /** WEIGHTED_DEGREE of researcher A (a Double metric) with the exact value of 1.5. */
  val weightedDegreeEvidence: EvidenceItem = withEvidenceId(
    metricEvidence.copy(
      metric = Some(CollaborationMetric.WeightedDegree),
      value = Some(ok(MetricValue.ofDouble(1.5)))
    )
  )

  /** SOURCE_RECORD evidence for the work as parsed from DBLP, with no text. */
  val dblpSourceEvidence: EvidenceItem = withEvidenceId(
    EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      "",
      EvidenceType.SourceRecord,
      workId,
      Some(workId),
      "urn:scholarchain:synthetic:dblp:1",
      None,
      None,
      None,
      None,
      None,
      None,
      None,
      1.0,
      None,
      None,
      provenance.copy(producer = "rag.source-records")
    )
  )

  /** The same work in the same run, from the OpenAlex record, with no text. */
  val openAlexSourceEvidence: EvidenceItem = withEvidenceId(
    dblpSourceEvidence.copy(
      sourceUri = "urn:scholarchain:synthetic:openalex:1",
      provenance = dblpSourceEvidence.provenance.copy(
        sourceDataset = SourceType.OpenAlex,
        sourceRecordId = "W0000000001"
      )
    )
  )

  // ---- Phase 9 query audit (query-audit-v1)

  val AuditSessionId = "session-synthetic-1"
  val RefusedQueryId = "qry-synthetic-3"

  /** The ranking plan with two requested names, so the audit carries both resolution shapes. */
  val auditPlan: QueryPlan = queryPlan.copy(researcherNames = Vector("Ada Example", "Bo Sample"))

  val resolvedName: NameResolutionAudit = NameResolutionAudit(
    NameResolutionStatus.Resolved,
    Some(researcherA),
    Vector(researcherA),
    Vector("RESOLVER_UNIQUE_CANDIDATE")
  )

  val ambiguousName: NameResolutionAudit = NameResolutionAudit(
    NameResolutionStatus.Ambiguous,
    None,
    Vector(researcherA, researcherB),
    Vector("RESOLVER_MULTIPLE_CANDIDATES")
  )

  val auditProvenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.ScholarChain,
    QueryId,
    Snapshot,
    runId,
    "rag.query-audit",
    Some("query-audit-stage-1"),
    Vector(bundle.bundleId)
  )

  /** An answered query: a plan, a bundle, one verified claim, and model token counts. */
  val queryAudit: QueryAudit = QueryAudit(
    SchemaVersions.QueryAudit.current,
    AuditSessionId,
    QueryId,
    Some(auditPlan),
    Vector.empty,
    Vector(resolvedName, ambiguousName),
    Vector(researcherA),
    Some(bundle.bundleId),
    bundle.items.map(_.evidenceId),
    Vector(metricEvidence.evidenceId),
    Vector("metrics-1"),
    Vector(runId),
    Vector(runId),
    Vector("synthesis-prompt-1"),
    Vector(Sha256.contentHash("synthetic synthesis template 1")),
    Vector("model-placeholder"),
    Vector("query-planner-1", "researcher-resolution-1", "claim-verification-1"),
    Vector(
      StageTokenUsage("query-planner", 0, 0L, None, None),
      StageTokenUsage("answer-synthesis", 1, 1200L, Some(1180L), Some(240L))
    ),
    650L,
    Vector(StageLatency("query-planner", 3L), StageLatency("answer-synthesis", 410L)),
    Some(VerificationStatus.Verified),
    Vector(
      ClaimVerificationAudit(
        "claim-1",
        VerificationStatus.Verified,
        Vector("OK"),
        Sha256.contentHash(claim.text)
      )
    ),
    false,
    Vector.empty,
    Some(Sha256.contentHash("synthetic answer 1")),
    auditProvenance
  )

  /** A query the planner refused: no plan, no bundle, no answer; it abstains. */
  val refusedQueryAudit: QueryAudit = QueryAudit(
    SchemaVersions.QueryAudit.current,
    AuditSessionId,
    RefusedQueryId,
    None,
    Vector("PLAN_NOT_ALLOWLISTED"),
    Vector.empty,
    Vector.empty,
    None,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector("query-planner-1"),
    Vector(StageTokenUsage("query-planner", 2, 900L, Some(880L), None)),
    120L,
    Vector(StageLatency("query-planner", 118L)),
    None,
    Vector.empty,
    true,
    Vector("PLAN_REFUSED", "PLAN_NOT_ALLOWLISTED"),
    None,
    auditProvenance.copy(sourceRecordId = RefusedQueryId, derivedFrom = Vector.empty)
  )
}
