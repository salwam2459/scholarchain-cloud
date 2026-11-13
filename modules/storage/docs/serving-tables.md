# DynamoDB serving tables (Phase 9, human decision H2)

Owner: `storage-engineer`. Executable form: `scholarchain.storage.serving.ServingTables`.
Terraform for these tables belongs to `infra-engineer`; plan approval belongs to the human.

## Common design

- Five tables. Deployed name = core `storage.dynamodb-table-prefix` + configured name
  (`scholarchain.storage-loader.serving.tables.*`).
- Key schema for every table: partition key `pk` (S, HASH), sort key `sk` (S, RANGE). No other
  attribute is declared (DynamoDB needs only key attributes in the table definition).
- Capacity mode: on-demand (`PAY_PER_REQUEST`). Loads are bursty, reads are sporadic.
- TTL: none on any table. These rows are loaded Spark outputs and audit evidence, not disposable
  data.
- No GSI and no LSI. Community members and cross-community edges are adjacency items written by
  the loader. A GSI is eventually consistent, so a list read right after the window's completion
  record could be short without the reader knowing, and truncation could not be reported exactly.
- Keys are run-scoped. Every partition key starts with the Spark run ID (or is the run ID). Two runs
  never share a key. Loads are create-only, using a conditional `PutItem` with
  `attribute_not_exists(pk)`. Old runs are removed only through the human cleanup procedure.
- Recommended: point-in-time recovery on and deletion protection on. These are infra decisions.
- Encryption: server-side encryption at rest with the AWS-owned KMS key (the DynamoDB default), per
  human decision 8 (Phase 9). No customer-managed KMS key is used, and the Terraform module
  `infra/terraform/modules/serving-tables` no longer offers one. Moving to a customer-managed key
  needs a reviewed infra change (`infra-engineer` authors, the human approves the plan).

## Tables

| Configured name | Items | pk | sk |
|---|---|---|---|
| `ResearcherMetrics` | One per row of the five `-flat` Spark tables | `<runId>#<researcherId>` | `<window>#stats`, `#component`, `#community`, `#bridge`, `#coreness` |
| `CollaborationGroups` | Communities and components (`communities`, `components`), community members (copies of `researcher-communities-flat` rows), cross-community edges (two copies per `cross-community-edges` row, one under each endpoint community) | `<runId>#<communityId or componentId>` | `<window>` for the group row, `<window>#member#<researcherId>`, `<window>#edge#<edgeId>` |
| `MetricRankings` | One per `researcher-metric-rankings` row | `<runId>#<METRIC>#<window>` (`<runId>#` + Spark `rankingKey`) | the rank as 10 zero-padded digits |
| `CoauthorEdgeSupport` | One per `coauthor-edge-support` v2 row | `<runId>#<edgeId>` | `<workId>` |
| `ServingCatalog` | One per completely loaded (Spark table, window) | `<runId>` | `<sparkTable>#<window>` |

Access patterns. Every one is a strongly consistent `GetItem` or a `Query` on the partition key,
optionally with `begins_with(sk, ...)`:

- M1: `Query(ResearcherMetrics, pk, begins_with <window>#)` returns at most 5 items.
- G1: `GetItem(CollaborationGroups, pk, <window>)` reads one group row.
- G2: `Query(CollaborationGroups, pk, begins_with <window>#member#)` reads members by researcher ID.
- G3: `Query(CollaborationGroups, pk, begins_with <window>#edge#)` reads edges by edge ID.
- K1: `Query(MetricRankings, pk)` reads positions in rank order.
- S1: `Query(CoauthorEdgeSupport, pk)` reads supporting works by work ID.
- C1 and C2: `GetItem(ServingCatalog, runId, <table>#<window>)` and `Query(ServingCatalog, runId,
  begins_with <table>#)`.

## Item attributes (schema `serving-row-item-v1`)

- `pk` and `sk` (S), `schemaVersion` (S), `itemKind` (S), `exportTable` (S, the Spark table name).
- Normalized provenance: `sourceDataset`, `sourceRecordId`, `snapshot`, `runId`, `producer`,
  `policyVersion` (optional), `provenanceSchemaVersion` (all S), and `provenanceDerivedFrom` (S,
  a JSON array). These come from either the flat `<prefix>provenance*` columns or the `provenance`
  struct.
- `contentSha256` (S) holds the hash of every other attribute. It drives the
  unchanged-or-conflict decision.
- Every other Spark column is stored under its own name:
  - string as S
  - integer as N
  - boolean as BOOL
  - double as N, using the shortest decimal that reads back as the same double
  - null as an absent attribute

The catalog item (`serving-catalog-item-v1`) holds `exportTable`, `window`, `rows`, `items`,
`tableChecksum`, `jsonLinesChecksum`, and the run provenance.

## Service limits relied on (UNVERIFIED in Phase 9)

The aws-docs MCP server did not connect in this session, so none of these limits was re-checked
against current documentation. Each one is enforced through configuration, not code constants,
except the number range.

| Limit | Value assumed | Where enforced | Source to verify |
|---|---|---|---|
| Item size | 400 KB | `dynamodb.max-item-bytes` | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html |
| Partition key value | 2048 bytes | `dynamodb.max-partition-key-bytes` | same page |
| Sort key value | 1024 bytes | `dynamodb.max-sort-key-bytes` | same page |
| Query page | 1 MB per page | paging loop with `LastEvaluatedKey` | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Query.Pagination.html |
| Number precision and range | 38 digits, magnitude 1E-130 to below 1E126 | `ServingCodec.decimal` refuses values outside | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.NamingRulesDataTypes.html |
| Neptune openCypher query timeout | cluster parameter `neptune_query_timeout` | client side: `serving.read.timeout-ms` plus the SDK `apiCallTimeout` | https://docs.aws.amazon.com/neptune/latest/userguide/parameters.html |

## IAM needs (for infra-engineer)

- Loader role: `dynamodb:PutItem` and `dynamodb:GetItem` on the five tables. These writes are
  conditional.
- Runtime read role: `dynamodb:GetItem` and `dynamodb:Query` on the five tables only. It needs no
  write action.

## QueryAudit table (Phase 9 audit stage)

Executable form: `scholarchain.storage.items.QueryAuditTable` (port
`scholarchain.storage.ports.QueryAuditPort`, pure test double
`scholarchain.storage.items.InMemoryQueryAudits`). It stores core `QueryAudit`
(`query-audit-v1`): one write-once record per runtime query, including queries refused before a
plan and queries that end without an evidence bundle. QuerySession (TTL) and EvidenceBundle are not
the audit record.

| Property | Value |
|---|---|
| Configured name | `scholarchain.storage-loader.query-audit.table` (required, no default; suggested `QueryAudit`). Deployed name = core `storage.dynamodb-table-prefix` + configured name. |
| Partition key | `sessionId` (S, HASH) |
| Sort key | `queryId` (S, RANGE) |
| Other declared attributes | none |
| Indexes | none (no GSI, no LSI) |
| Capacity mode | on-demand (`PAY_PER_REQUEST`): one small write per query, sporadic reads |
| TTL | none. Do not enable TTL. Audit data must not expire. |
| Point-in-time recovery | on (required: this table is the only durable audit copy) |
| Deletion protection | on |
| Encryption | server-side encryption with the AWS-owned KMS key (human decision 8). A customer-managed key needs a reviewed infra change. |

Access patterns:

- U1: `GetItem(sessionId, queryId)`, strongly consistent.
- U2: `Query(sessionId)`, bounded by `dynamodb.query-page-limit`.

Item attributes (layout `query-audit-item-v1`): `sessionId`, `queryId`, `record` (QueryAudit wire
JSON), `auditSchemaVersion`, `abstained` (BOOL), `latencyMillis` (N), `evidenceBundleId` and
`answerSha256` (only when present), the provenance attributes `sourceDataset`, `sourceRecordId`,
`snapshot`, `runId`, `producer`, and `policyVersion`, plus `schemaVersion`, `contentSha256` (the
hash of all the above), and `recordedAt` (ISO-8601, not part of the content). The application never
updates or deletes an item.

Writes use `PutItem` with `attribute_not_exists(sessionId)`. An identical retry is Unchanged.
Different content under the same key is a Conflict, and nothing is overwritten. An item estimated
above `dynamodb.max-item-bytes` is refused (TOO_LARGE), never truncated.

IAM for the runtime role (the service that runs the audit stage):

- `dynamodb:PutItem` on the QueryAudit table ARN. Every put carries the condition expression
  above.
- `dynamodb:GetItem` and `dynamodb:Query` on the QueryAudit table ARN. `Query` is needed only for
  U2.
- No `UpdateItem`, `DeleteItem`, `BatchWriteItem`, or `Scan`. No other principal needs write
  access. Removal of old audits is the human cleanup procedure only.

Accepted residual risk (human decision, Phase 9): IAM cannot require that a `PutItem` carry a
condition expression, so the runtime role's `PutItem` permission could in principle overwrite an
existing audit item. Create-only is therefore enforced by `QueryAuditTable`, which sends every put
with `attribute_not_exists(sessionId)`. IAM explicitly denies `dynamodb:UpdateItem`,
`dynamodb:DeleteItem`, `dynamodb:BatchWriteItem`, and the PartiQL write actions
(`dynamodb:PartiQLInsert`, `dynamodb:PartiQLUpdate`, `dynamodb:PartiQLDelete`) on the table.
Point-in-time recovery is the recovery path if an item is ever overwritten.

Service limit relied on, UNVERIFIED in Phase 9 because the aws-docs MCP server did not connect:
an item size of 400 KB including attribute names, enforced by `dynamodb.max-item-bytes`. Source to
verify: https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html. The
key byte limits are the ones in the service-limit table above, enforced by
`dynamodb.max-partition-key-bytes` and `dynamodb.max-sort-key-bytes`.
