package scholarchain.storage.fakes

import java.time.Instant

import scholarchain.core._
import scholarchain.core.config.RuntimeBounds
import scholarchain.storage.items.{QueryAuditTable, Tables}
import scholarchain.storage.ports.{AttributeValue, Item, QueryAuditLimits}

/**
 * The two core QueryAudit fixtures (`modules/core` test `Fixtures.queryAudit` and
 * `refusedQueryAudit`), rebuilt over the storage record fixtures (storage tests do not depend on
 * core's test classes): an answered query, and a query the planner refused (no plan, no bundle).
 */
object AuditFixtures {
  import RecordFixtures._

  val AuditSessionId = "session-synthetic-1"
  val RefusedQueryId = "qry-synthetic-3"

  val bounds: RuntimeBounds = RuntimeBounds(6, 100, 30, 50, 3, 8000)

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

  private val theBundle = bundle()

  val auditProvenance: Provenance = Provenance(
    SchemaVersions.Provenance.current,
    SourceType.ScholarChain,
    QueryId,
    Snapshot,
    runId,
    "rag.query-audit",
    Some("query-audit-stage-1"),
    Vector(theBundle.bundleId)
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
    Some(theBundle.bundleId),
    theBundle.items.map(_.evidenceId),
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
        Sha256.contentHash(answer().claims.head.text)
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

  /**
   * Replaces `contentSha256` with the hash of the item's current content (simulates a writer bug).
   */
  def reseal(item: Item): Item =
    item ++ Map(
      "contentSha256" -> AttributeValue.S(QueryAuditTable.recomputedHash(item))
    )
}

/** A QueryAudit table over an in-memory item store, with the shared test settings. */
final class AuditEnv(limitsOverride: Option[QueryAuditLimits] = None) {
  val settings = TestSupport.settings()
  val tableName = "test-QueryAudit"
  val store = new InMemoryItemStore(Map(tableName -> Tables.QueryAudit.keys), 4)
  val sleeper = new RecordingSleeper
  val retrier = TestSupport.retrier(settings.retry, sleeper)
  val clock = new TestClock(Instant.parse("2026-11-12T09:00:00Z"))
  val limits: QueryAuditLimits =
    limitsOverride.getOrElse(QueryAuditTable.limitsOf(settings.dynamodb))
  val retries = scala.collection.mutable.Buffer.empty[String]
  val table = new QueryAuditTable(
    store,
    tableName,
    retrier,
    limits,
    AuditFixtures.bounds,
    clock,
    a => retries += a.operation
  )

  def stored: Vector[Item] = store.items(tableName)

  /** The audit items only (query pointer items share the table). */
  def audits: Vector[Item] =
    stored.filter(_.string("schemaVersion").contains(Tables.QueryAudit.itemSchemaVersion))

  /** The query pointer items only. */
  def pointers: Vector[Item] =
    stored.filter(_.string("schemaVersion").contains(Tables.QueryAuditPointer.itemSchemaVersion))
}
