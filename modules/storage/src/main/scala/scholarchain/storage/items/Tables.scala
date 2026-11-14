package scholarchain.storage.items

import java.nio.charset.StandardCharsets

import scholarchain.core.{Provenance, Sha256, SourceType}
import scholarchain.storage.config.DynamoDbTableNames
import scholarchain.storage.ports.{AttributeValue, Item, KeySchema}

/**
 * The schema of one DynamoDB table as the storage module uses it.
 *
 * @param logical
 *   the table's role (the spec name)
 * @param keys
 *   partition and sort key attribute names (both strings)
 * @param ttlAttribute
 *   the TTL attribute (epoch seconds, Number), or None when items never expire
 * @param itemSchemaVersion
 *   the version of the item layout written to the table
 */
final case class TableDefinition(
    logical: String,
    keys: KeySchema,
    ttlAttribute: Option[String],
    itemSchemaVersion: String
)

/**
 * The ScholarChain DynamoDB item tables: the five loader tables (Phase 7) and QueryAudit (Phase 9).
 * For each, the stated access patterns come first and the keys are chosen to serve exactly those
 * patterns. No table has a secondary index, because no stated pattern needs one: every read below
 * is a GetItem on the full key or a Query on the partition key (optionally with a sort-key prefix).
 * Reverse lookups (for example "which mentions resolve to researcher R") are graph facts and are
 * served by Neptune `RESOLVES_TO`, not here.
 *
 * '''RunLedger''' (append-only audit of loader outcomes, rejects, and retries)
 *   - R1: list every event of one run in recording order (audit of a load, the rejects and retries
 *     of a run): Query(runId), paged and bounded. Events carry `target`, `eventType`, and
 *     `sessionId` attributes, so one loader or one session is selected from the R1 result.
 *   - keys: pk `runId`, sk `eventKey` = `<recordedAt ISO-8601>#<sessionId>#<sequence>`. A refused
 *     manifest without a run ID uses pk [[RunLedgerTable.UnknownRun]].
 *   - TTL: none. The ledger is audit data and must not expire.
 *
 * '''EntityLinkCache''' (entity-resolution MatchDecisions for runtime lookup)
 *   - L1: the decision for one (source, policy version, run, target): GetItem.
 *   - L2: every candidate decision of one source record under one policy version and run:
 *     Query(sourceId, linkKey prefix `<policyVersion>#<runId>#`).
 *   - keys: pk `sourceId`, sk `linkKey` = `<policyVersion>#<runId>#<targetId>`.
 *   - One authoritative decision per key: an LLM adjudication (match-decision-v2, its own decision
 *     ID) replaces the pair's policy-stage decision with a hash-conditioned PutItem; see
 *     [[EntityLinkCacheTable]] for the supersedes rule. IAM is unchanged (PutItem and GetItem).
 *   - Item schema: `entity-link-cache-item-v2` is written (it added `supersedesDecisionId` and the
 *     replace semantics); `entity-link-cache-item-v1` items are read-only policy-stage records.
 *   - TTL: none. The cache is the runtime's only copy of linkage decisions (entity resolution is a
 *     batch stage, so a miss cannot be recomputed at request time); entries are superseded by
 *     policy version and run, not by time. Old versions are removed by the human cleanup procedure.
 *
 * '''QuerySession''' (runtime conversation state: the plan of each query and its result pointer)
 *   - Q1: one query of a session: GetItem(sessionId, queryId).
 *   - Q2: the queries of one session, for follow-up context: Query(sessionId), bounded.
 *   - keys: pk `sessionId`, sk `queryId`.
 *   - TTL: yes, attribute `expiresAt`, duration `dynamodb.query-session-ttl-seconds`. Session state
 *     is disposable conversational context; the durable record of an answer (its evidence bundle
 *     and the answer itself) lives in EvidenceBundle, which never expires. Reads ignore items past
 *     `expiresAt` because TTL deletion is not immediate.
 *
 * '''EvidenceBundle''' (the bounded evidence of one answer, and the answer that cites it)
 *   - E1: the bundle cited by an answer: GetItem(queryId, bundleId) (an AnswerResponse carries
 *     both).
 *   - E2: every bundle assembled for one query: Query(queryId).
 *   - E3 (Phase 10): the bundles that cite one evidence ID, for the evidence API:
 *     Query(`evidence#<evidenceId>`), bounded. Served by pointer items in the same table, written
 *     with the bundle ([[EvidencePointer]]): pk `evidence#<evidenceId>`, sk `<bundleId>`. A pointer
 *     partition can never collide with a query's: a query ID is a core token, which cannot contain
 *     `#`. No index is needed (a GSI on an evidence attribute was rejected: the item would have to
 *     carry every evidence ID of the bundle, and a GSI is eventually consistent).
 *   - keys: pk `queryId`, sk `bundleId`.
 *   - TTL: none. Evidence is audit data and must not expire silently.
 *
 * '''ArtifactRegistry''' (which exported tables a run produced, where, and with what checksum)
 *   - A1: every artifact of one run: Query(runId).
 *   - A2: the artifacts of one run for one load target: Query(runId, artifactKey prefix
 *     `<target>#`).
 *   - A3: one artifact of one run: GetItem(runId, artifactKey).
 *   - keys: pk `runId`, sk `artifactKey` = `<target>#<table>`.
 *   - TTL: none. The registry is the lineage record of loaded data.
 *
 * '''QueryAudit''' (Phase 9: the durable audit record of every runtime query, core `QueryAudit`)
 *   - U1: the audit of one query: GetItem(sessionId, queryId). The runtime knows both IDs for every
 *     query (QuerySession is keyed the same way), including queries refused before a plan or a
 *     bundle exists, so finding an audit never depends on an evidence bundle.
 *   - U2: the audits of one session in queryId order, for a session-level audit review:
 *     Query(sessionId), paged and bounded.
 *   - keys: pk `sessionId`, sk `queryId`, the record's own key (core states that the audit's key is
 *     (`sessionId`, `queryId`)). The alternative pk `queryId` / sk `<sessionId>#query-audit-v1` was
 *     rejected: it cannot serve U2 without a secondary index, and a schema version in the key would
 *     let a later schema write a second, different audit of the same query instead of being refused
 *     as a conflict. The record's schema version is the attribute `auditSchemaVersion`.
 *   - U3 (Phase 10): the audit of one query by query ID alone (the explain API has no session ID):
 *     Query(`query#<queryId>`), at most two items, then GetItem(sessionId, queryId). Served by
 *     create-only pointer items in the same table ([[QueryAuditPointer]]): pk `query#<queryId>`, sk
 *     `<sessionId>`, written with the audit. A pointer partition never collides with a session's: a
 *     session ID is a core token, which cannot contain `#`. No index (a GSI on `queryId` would be
 *     new infrastructure and eventually consistent).
 *   - TTL: none. Audit data must not expire; QuerySession (TTL) is not the audit record.
 *   - Not part of [[Tables.all]]: its name is configured in its own section
 *     (`scholarchain.storage-loader.query-audit.table`), so loader deployments need none of it.
 */
object Tables {
  val RunLedger: TableDefinition =
    TableDefinition("RunLedger", KeySchema("runId", "eventKey"), None, "run-ledger-item-v1")
  val EntityLinkCache: TableDefinition =
    TableDefinition(
      "EntityLinkCache",
      KeySchema("sourceId", "linkKey"),
      None,
      "entity-link-cache-item-v2"
    )
  val QuerySession: TableDefinition =
    TableDefinition(
      "QuerySession",
      KeySchema("sessionId", "queryId"),
      Some(Attr.ExpiresAt),
      "query-session-item-v1"
    )
  val EvidenceBundle: TableDefinition =
    TableDefinition(
      "EvidenceBundle",
      KeySchema("queryId", "bundleId"),
      None,
      "evidence-bundle-item-v1"
    )

  /**
   * The evidence pointer items of the EvidenceBundle table (access pattern E3): same table and key
   * schema, their own item layout. Not in [[all]]: it is not a separate table.
   */
  val EvidencePointer: TableDefinition =
    TableDefinition(
      "EvidenceBundle",
      KeySchema("queryId", "bundleId"),
      None,
      "evidence-pointer-item-v1"
    )

  val ArtifactRegistry: TableDefinition =
    TableDefinition(
      "ArtifactRegistry",
      KeySchema("runId", "artifactKey"),
      None,
      "artifact-registry-item-v1"
    )

  /**
   * The query pointer items of the QueryAudit table (access pattern U3, Phase 10): same table and
   * key schema, their own item layout. Not a separate table.
   */
  val QueryAuditPointer: TableDefinition =
    TableDefinition(
      "QueryAudit",
      KeySchema("sessionId", "queryId"),
      None,
      "query-audit-pointer-item-v1"
    )

  val QueryAudit: TableDefinition =
    TableDefinition(
      "QueryAudit",
      KeySchema("sessionId", "queryId"),
      None,
      "query-audit-item-v1"
    )

  /** The five loader tables named under `dynamodb.tables` (QueryAudit is configured separately). */
  val all: Vector[TableDefinition] =
    Vector(RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry)

  /** The deployed name of each table, from the resolved configuration. */
  def nameOf(definition: TableDefinition, names: DynamoDbTableNames): String =
    definition match {
      case RunLedger        => names.runLedger
      case EntityLinkCache  => names.entityLinkCache
      case QuerySession     => names.querySession
      case EvidenceBundle   => names.evidenceBundle
      case ArtifactRegistry => names.artifactRegistry
      case other            => throw new IllegalArgumentException(s"unknown table ${other.logical}")
    }
}

/** Attribute names shared by every table. */
object Attr {
  val SourceDataset = "sourceDataset"
  val SourceRecordId = "sourceRecordId"
  val Snapshot = "snapshot"
  val RunId = "runId"
  val Producer = "producer"
  val PolicyVersion = "policyVersion"
  val SchemaVersion = "schemaVersion"
  val ContentSha256 = "contentSha256"
  val ExpiresAt = "expiresAt"

  /** Separator inside composite sort keys; key components must not contain it. */
  val KeySeparator = "#"
}

/**
 * The provenance attributes written on every item: source dataset, source record ID, snapshot, run
 * ID, producer, and policy version (when one applies). The item schema version is written as
 * `schemaVersion` beside them.
 */
final case class ItemProvenance(
    sourceDataset: SourceType,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    producer: String,
    policyVersion: Option[String]
) {
  def attributes: Map[String, AttributeValue] =
    Map(
      Attr.SourceDataset -> AttributeValue.S(sourceDataset.wire),
      Attr.SourceRecordId -> AttributeValue.S(sourceRecordId),
      Attr.Snapshot -> AttributeValue.S(snapshot),
      Attr.RunId -> AttributeValue.S(runId),
      Attr.Producer -> AttributeValue.S(producer)
    ) ++ policyVersion.map(v => Attr.PolicyVersion -> AttributeValue.S(v))
}

object ItemProvenance {
  def fromCore(p: Provenance): ItemProvenance =
    ItemProvenance(
      p.sourceDataset,
      p.sourceRecordId,
      p.snapshot,
      p.runId,
      p.producer,
      p.policyVersion
    )

  def decode(item: Item): Either[String, ItemProvenance] =
    for {
      ds <- item.string(Attr.SourceDataset).toRight(s"${Attr.SourceDataset} missing")
      dataset <- SourceType.fromWire(ds).toRight(s"${Attr.SourceDataset}: unknown '$ds'")
      rid <- item.string(Attr.SourceRecordId).toRight(s"${Attr.SourceRecordId} missing")
      snap <- item.string(Attr.Snapshot).toRight(s"${Attr.Snapshot} missing")
      run <- item.string(Attr.RunId).toRight(s"${Attr.RunId} missing")
      prod <- item.string(Attr.Producer).toRight(s"${Attr.Producer} missing")
    } yield ItemProvenance(dataset, rid, snap, run, prod, item.string(Attr.PolicyVersion))
}

/** Content hashing and size estimation of items. */
object ItemContent {

  /**
   * The content hash of the named attributes of `item`: [[Sha256.contentHash]] of one
   * `<name>=<canonical value>` line per present attribute, in ascending name order. Volatile
   * attributes (write times, TTL, version counters) are never part of a table's content set, so a
   * retried write of the same record hashes the same.
   */
  def hash(item: Item, names: Set[String]): String =
    Sha256.contentHash(
      item.attributes.toVector
        .filter { case (n, _) => names.contains(n) }
        .sortBy(_._1)
        .map { case (n, v) => s"$n=${v.canonical}" }
        .mkString("\n")
    )

  /**
   * An upper estimate of the stored item size: attribute-name UTF-8 bytes plus value bytes
   * (strings: UTF-8 length; numbers: decimal digits, which is at least the stored size; booleans:
   * 1).
   */
  def estimatedBytes(item: Item): Long =
    item.attributes.iterator.map { case (n, v) =>
      n.getBytes(StandardCharsets.UTF_8).length.toLong + (v match {
        case AttributeValue.S(s)    => s.getBytes(StandardCharsets.UTF_8).length.toLong
        case AttributeValue.N(s)    => s.length.toLong
        case AttributeValue.Bool(_) => 1L
      })
    }.sum
}
