package scholarchain.storage.fakes

import java.time.{Clock, Instant, ZoneId, ZoneOffset}

import scholarchain.core._
import scholarchain.storage.config.{DynamoDbTableNames, StorageLoaderSettings}
import scholarchain.storage.items._
import scholarchain.storage.ports.KeySchema
import scholarchain.storage.retry.Retrier

/** Valid core records (every ID recomputed) for the DynamoDB table tests. */
object RecordFixtures {
  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)

  val Snapshot = "synthetic-2026-11-01"
  val ErPolicy = "er-policy-1"
  val QueryId = "qry-synthetic-1"
  val ExcerptText = "A bounded supporting excerpt."

  /** The stored DISTINCT_COAUTHOR_COUNT that `metricEvidence` cites (and the answer claims). */
  val MetricCount: Long = 3L

  val runId: String = TestSupport.RunIdValue
  val runId2: String = ok(
    RunId.of(
      "entity-resolution.resolve",
      "codev2",
      Sha256.contentHash("in2"),
      Sha256.contentHash("cfg2"),
      "00112233445566778899aabbccddeeff"
    )
  )
  val workId: String = ok(WorkId.of(WorkIdNamespace.Doi, "10.0000/synthetic.work.1"))
  val researcherA: String = ok(ResearcherId.orcid("0000-0000-0000-001X"))
  val researcherB: String = ok(ResearcherId.orcid("0000-0000-0000-0028"))
  val mention1: String = ok(MentionId.of(SourceType.Dblp, "synthetic/conf/Example1", 1))
  val window: TimeWindow = TimeWindow(2015, 2026)

  val provenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.Dblp,
    "synthetic/conf/Example1",
    Snapshot,
    runId,
    "entity-resolution.resolve",
    Some(ErPolicy),
    Vector.empty
  )

  def decision(target: String = researcherA, confidence: Double = 0.97, run: String = runId) =
    MatchDecision(
      SchemaVersions.MatchDecision.current,
      ok(MatchDecisionId.of(mention1, target, ErPolicy, run)),
      mention1,
      target,
      Map("orcidExact" -> 1.0, "nameSimilarity" -> 0.92),
      Vector("EXACT_ORCID"),
      MatchOutcome.Accepted,
      confidence,
      Vector("ORCID_MATCH"),
      ErPolicy,
      None,
      None,
      "2026-10-31T12:00:00Z",
      run,
      provenance.copy(runId = run)
    )

  private val derived = provenance.copy(
    sourceDataset = SourceType.ScholarChain,
    sourceRecordId = workId,
    producer = "rag.evidence-builder",
    policyVersion = Some("coauthor-policy-1"),
    derivedFrom = Vector(workId)
  )

  private def withId(e: EvidenceItem): EvidenceItem = e.copy(evidenceId = ok(EvidenceId.ofItem(e)))

  val textEvidence: EvidenceItem = {
    val hash = Sha256.contentHash(ExcerptText)
    val chunk = ok(ChunkId.of(workId, Snapshot, "abstract", 0, hash))
    withId(
      EvidenceItem(
        SchemaVersions.EvidenceItem.current,
        "",
        EvidenceType.TextChunk,
        chunk,
        Some(workId),
        "urn:scholarchain:synthetic:chunk:1",
        Some(chunk),
        None,
        None,
        None,
        None,
        None,
        None,
        0.842,
        Some(ExcerptText),
        Some(hash),
        provenance
      )
    )
  }

  val metricEvidence: EvidenceItem = withId(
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
      Some(MetricValue.ofLong(MetricCount)),
      Some(window),
      None,
      None,
      1.0,
      None,
      None,
      derived
    )
  )

  def bundle(items: Vector[EvidenceItem] = Vector(textEvidence, metricEvidence)): EvidenceBundle =
    EvidenceBundle(
      SchemaVersions.EvidenceBundle.current,
      ok(EvidenceBundleId.of(QueryId, items.map(_.evidenceId))),
      QueryId,
      items,
      false,
      derived
    )

  val queryPlan: QueryPlan = QueryPlan(
    SchemaVersions.QueryPlan.current,
    QueryId,
    "Which researchers have the most distinct coauthors since 2015?",
    Vector(QueryIntent.ResearcherRanking),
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

  def answer(
      b: EvidenceBundle = bundle(),
      summary: String = "One researcher ranked."
  ): AnswerResponse =
    AnswerResponse(
      SchemaVersions.AnswerResponse.current,
      QueryId,
      summary,
      Vector(
        AnswerClaim(
          SchemaVersions.AnswerClaim.current,
          "claim-1",
          "The researcher has 3 distinct coauthors in the 2015 to 2026 window.",
          Vector(metricEvidence.evidenceId),
          VerificationStatus.Verified,
          None
        )
      ),
      b.bundleId,
      VerificationStatus.Verified,
      Vector("synthesis-prompt-1"),
      Vector("model-placeholder")
    )
}

/** A mutable test clock. */
final class TestClock(var now: Instant) extends Clock {
  override def getZone: ZoneId = ZoneOffset.UTC
  override def withZone(zone: ZoneId): Clock = this
  override def instant(): Instant = now
}

/** The DynamoDB test environment: settings, an in-memory store with every table, and the tables. */
final class DynamoEnv(overrides: String = "") {
  val settings: StorageLoaderSettings = TestSupport.settings(overrides)
  val limits = settings.dynamodb
  val names: DynamoDbTableNames = DynamoDbTableNames.resolve("test-", limits.tables)
  val schemas: Map[String, KeySchema] =
    Tables.all.map(d => Tables.nameOf(d, names) -> d.keys).toMap
  val store = new InMemoryItemStore(schemas, limits.batchWriteMaxItems)
  val sleeper = new RecordingSleeper
  val retrier: Retrier = TestSupport.retrier(settings.retry, sleeper)
  val clock = new TestClock(Instant.parse("2026-11-09T10:00:00Z"))
  val writer = new ConditionalItemWriter(store, retrier, limits)
  val links = new EntityLinkCacheTable(store, names.entityLinkCache, writer, limits)
  val sessions = new QuerySessionTable(store, names.querySession, writer, limits, clock)
  val evidence = new EvidenceBundleTable(store, names.evidenceBundle, writer, limits)
  val registry = new ArtifactRegistryTable(store, names.artifactRegistry, writer, limits)
  def ledger(session: String = "0123456789abcdef0123456789abcdef"): RunLedgerTable =
    new RunLedgerTable(store, names.runLedger, retrier, limits, clock, session, "storage.test")
}
