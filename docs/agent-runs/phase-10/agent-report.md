# Phase 10: agent reports

The final reports of the owning agents for Phase 10, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports. The independent review is in `review-report.md`.

The work order named service-engineer for four chunks (A to D, spec lines 1576 to 1659). The chunks were run one after another. Chunk B stopped once with BLOCKED-ON, and Chunk C stopped once for the explain route, because a storage read they needed did not exist. The orchestrator routed each blocker to its named owner:
- storage-engineer: evidence lookup by ID, typed graph node read, and a bounded, paged neighbor read (Chunk B); QueryAudit lookup by query ID (Chunk C).
- test-engineer: two contract tests that read the EvidenceBundle table by position, after storage added evidence pointer items.

| # | Agent | Work order | Status |
|---|---|---|---|
| 1 | service-engineer | Chunk A: Query API and Jobs API, shared HTTP foundations | COMPLETE |
| 2 | service-engineer | Chunk B: Evidence API and Graph exploration API | BLOCKED-ON storage-engineer; human (cursor key) |
| 3 | storage-engineer | Chunk B unblock: evidence by ID, typed node read, bounded paged neighbors | BLOCKED-ON test-engineer |
| 4 | test-engineer | Fixture repair: two EvidenceBundle contract tests | COMPLETE |
| 5 | service-engineer | Chunk B rerun | COMPLETE |
| 6 | service-engineer | Chunk C: explain, healthz, readyz, metrics | BLOCKED-ON storage-engineer (explain only); human (score components) |
| 7 | storage-engineer | Chunk C unblock: QueryAudit by query ID | COMPLETE |
| 8 | service-engineer | Chunk C rerun: explain | COMPLETE |
| 9 | service-engineer | Chunk D: resilience, cross-route HTTP behavior, required test list | COMPLETE |

Notes from the orchestrator, outside the verbatim reports:
- Interruptions:
  - Step 1 (service-engineer) was terminated by an API rate limit (HTTP 429) just before writing its tests, and was resumed with a message and the same work order. The report covers the whole step.
- Human decisions during the phase:
  - Chunk B cursor: the unkeyed hash binding. The cursor carries a hash of the query parameters, and every bound is re-checked on every page. No signing key and no new secret.
  - Chunk C score components: explain returns each evidence item's stored score, with no per-score breakdown.
  - After the Chunk D report, on the six risks:
    1. Per-instance, in-memory job, idempotency, breaker and metrics state is accepted as a known limit for a single-instance deployment; revisit only if a later phase runs more than one copy.
    2. The missing Terraform and IAM for the EvidenceBundle table is deferred to Phase 12; infra-engineer writes it there with everything else.
    3. Evidence and audits written before the pointer change returning 404 is accepted as a known limit.
    4. No community node views, coauthorship as the only neighbor edge type, and no runtime main with live adapters or a production LLM port are accepted as known limits.
    5. Abandoned attempts running until storage's own deadline is accepted as correct by design.
    6. The JDK server dropping connections when the handler pool and queue are full is accepted as a known limit for now.
- Items deferred or left for the human:
  - No live AWS run; a bounded live run is deferred to Phase 12 onward, as decided in the phase work order.
  - The aws-api, aws-docs, terraform and github MCP servers did not connect this session. No agent relied on a newly verified service limit.
  - A deployment must set `scholarchain.api.server.host` and `port`, `scholarchain.api.graph.default-window`, and inject `SCHOLARCHAIN_API_KEY` from a Secrets Manager ARN (infra-engineer).

---

## 1. service-engineer, Chunk A

Chunk A (Query API and Jobs API) is done and `sbt check` passed (exit 0) after my last source change. I observed `all check steps passed; updated .claude/.last-test-run`. Nothing is committed and no review was started.

**Decision for you:** job state and idempotency records live in a bounded in-memory registry inside each service task. Once the API runs on more than one task, a repeated request or a job lookup can reach a task that has never seen it. That needs either sticky routing or a durable job/idempotency store (a storage-engineer gap, which would revisit human decision 3). Details are under RISKS.

**Resume note:** the run was interrupted by a rate limit just before the tests. I checked the files on disk first; the main sources and test support were intact, and I finished from there.

**Repair during the gate:** the first `sbt check` failed one of my tests. The test assumed a new async job would still be QUEUED in the 202 response, but under full-build load a worker had already started it. The API correctly reports the current state, so I fixed the assertion and added a test that forces a job to stay QUEUED (one worker, second job waits). After that the new suites passed three runs in a row (35/35 each) and the full `sbt check` passed.

**Routes added**

| Method | Path | Auth | Delegates to | Success |
|---|---|---|---|---|
| POST | `/v1/query` | API key | `QueryService.submit` | 200 `query-response-v1` (SYNC); 202 `job-reference-v1` with `Location: /v1/jobs/{id}` (ASYNC) |
| GET | `/v1/jobs/{jobId}` | API key | `JobService.status` | 200 `job-status-v1` |
| GET | `/v1/jobs/{jobId}/result` | API key | `JobService.result` | 200 `query-response-v1` |

- Routes only parse and render HTTP; the logic is in `QueryService`, `JobService` and `JobRunner`.
- No route has any retrieval code. The workflow is rag's `CollaborationAnswerPipeline`, reached through the `QueryWorkflow` port.
- A query's job ID is its query ID.
- A finished job's answer is read back from the existing EvidenceBundle table, so the client gets the stored, audited answer. If the stored item has no answer, it falls back to the workflow's answer and the `audit` field reports the failure code.

**Status-code mapping** (`ErrorCode` in `ApiError.scala`; every error body is `api-error-v1` with `code`, `status`, `message`, `requestId`, `traceId`, optional `jobId`, and `details`)

| Status | Codes | When |
|---|---|---|
| 400 | INVALID_JSON | body is not UTF-8 or not well-formed JSON, or is empty |
| 400 | INVALID_REQUEST | not an object, or a field is unknown, missing, mistyped or too long |
| 400 | INVALID_HEADER | Idempotency-Key malformed or sent twice |
| 401 | UNAUTHORIZED | key missing, wrong or sent twice; includes a `WWW-Authenticate` challenge |
| 403 | FORBIDDEN | defined, not emitted yet |
| 404 | NOT_FOUND / JOB_NOT_FOUND | no such route / job unknown, malformed or too long |
| 405 | METHOD_NOT_ALLOWED | with an `Allow` header |
| 409 | IDEMPOTENCY_KEY_REUSED | same key, different body |
| 409 | IDEMPOTENCY_REPLAY_UNAVAILABLE | key known but its job is no longer retained |
| 409 | JOB_NOT_FINISHED / JOB_FAILED | result requested too early / job ended without a result |
| 413 | PAYLOAD_TOO_LARGE | body above `max-request-bytes` |
| 415 | UNSUPPORTED_MEDIA_TYPE | body is not `application/json` |
| 422 | UNSUPPORTED_CONSTRAINT | unknown constraint, or `timeoutMillis` above the mode's limit |
| 429 | CAPACITY_EXCEEDED | executor or a registry is full; `Retry-After: 1` |
| 502 | DOWNSTREAM_FAILURE | workflow threw, or a non-retryable storage error |
| 503 | DOWNSTREAM_UNAVAILABLE | transient storage error or retries exhausted |
| 504 | TIMEOUT | sync query past its deadline; includes the job ID |
| 500 | INTERNAL | handler exception; only the class name is logged, with the trace ID |

- I added 405, 413 and 415 beyond the required list because they are the standard HTTP statuses for those cases.
- Query limits such as `maxPathDepth` or `graphLimit` are refused with 422. The pipeline only takes a question, so they could not be honored and are not silently ignored. The only supported constraint is `timeoutMillis`.

**Timeout and bounds config keys** (all under `scholarchain.api`, all required, `__UNSET__` refused at startup, nothing defaulted in code; example file is `api-example.conf`)
- `settings-version`
- `server.{host, port, backlog, handler-threads, handler-queue-capacity, max-request-bytes}`
- `auth.{header, key-env-var, min-key-chars}` (minimum allowed is 16)
- `ids.{max-request-id-chars, max-idempotency-key-chars, max-session-id-chars, max-job-id-chars}`
- `query.{max-question-chars, default-mode, sync-timeout-millis, async-timeout-millis}`
- `jobs.{worker-threads, queue-capacity, max-retained, retention-seconds}`
- `idempotency.{max-records, retention-seconds}`

Startup also refuses `max-retained` below `worker-threads + queue-capacity`, and idempotency retention longer than job retention.

**Timeout policy**
- Every query is a job with a deadline: the mode's timeout, or a lower `constraints.timeoutMillis`.
- At the deadline an unfinished job becomes FAILED with TIMEOUT. A queued job then never starts.
- A running workflow is not interrupted, because it may be mid-way through a conditional store write. Its late result is discarded, since finished states never change.
- A sync call waits at most until its deadline.
- Every downstream call goes through `DownstreamGuard`. Today it makes one attempt; Chunk D's retries and circuit breakers plug in there per dependency (`graph-rag-workflow`, `evidence-bundle-store`).

**Dependency graph**
- `services` depends on `core`, `rag` (`CollaborationAnswerPipeline`, `PipelineResult`, `FinalAnswer`, `AuditWrite`) and `storage` (`EvidenceBundleTable`, `StorageError`). Nothing else.
- Inside the module: routes call QueryService and JobService. QueryService uses the parser, job store, idempotency store and runner. The runner calls the workflow through the guard. JobService reads stored answers through the guard.
- HTTP uses the JDK's built-in server (`com.sun.net.httpserver`), so no new library or build change was needed.

**Authentication method**
- A single API key in the `X-Api-Key` header (the header name is configured).
- The config file holds only an environment-variable name (`SCHOLARCHAIN_API_KEY`). The deployment fills that variable from Secrets Manager by ARN.
- The key is kept only as its SHA-256 digest and compared with `MessageDigest.isEqual`, so the check takes the same time whatever key is sent.
- `ApiKey.toString` is redacted. Tests confirm the key is never logged or echoed in a body or header.
- Request IDs: a valid `X-Request-Id` is kept, otherwise one is generated. Trace IDs come from a valid W3C `traceparent`, otherwise are random. Both are returned on every response and in every error body. Logs carry method, route template, status, latency and the two IDs, never headers or bodies.

**Test counts**
- Services module: 51 tests (16 existing ingestion tests unchanged, 35 new), 0 failed.
- New suites: QueryApiSpec 23, ApiSettingsSpec 5, PipelineQueryWorkflowSpec 2, HttpTransportSpec 1, ContractExamplesSpec 2.
- Whole `sbt check`: 2984 tests reported; 2820 succeeded, 0 failed, 0 errors, 164 canceled (all in other modules, none mine). Tests tagged RequiresAws are excluded by design.

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk A of 4: Query API (POST /v1/query) and Jobs API (GET /v1/jobs/{jobId}, GET /v1/jobs/{jobId}/result), plus shared HTTP foundations.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiError.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiModels.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\Downstream.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\ApiKeyAuth.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\JdkHttpTransport.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\Messages.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\Router.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobRunner.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\Jobs.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobService.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\StoredAnswers.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryRequestParser.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryService.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryWorkflow.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\routes\Routes.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiTestSupport.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\QueryApiSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiSettingsSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\PipelineQueryWorkflowSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\HttpTransportSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ContractExamplesSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\{query-request-sync,query-request-async,query-response,job-reference,job-status,error}.json
FILES MODIFIED: none (the Phase 8 ingestion code is untouched)
COMMANDS RUN:
  sbt -batch services/compile  (success)
  sbt -batch services/Test/compile "services/testOnly scholarchain.services.api.*"  (34/34 passed)
  sbt -batch services/scalafmtAll  (success)
  sbt -batch check  (exit 1: the QueryApiSpec race described above)
  sbt -batch services/scalafmtAll + 3x "services/testOnly scholarchain.services.api.*"  (35/35 passed each time)
  sbt -batch check  (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 51 passed, 0 failed (35 new). Whole sbt check: 2984 reported, 2820 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed, including the format check, buildPolicyCheck, compile, all tests and markTestRun. The contract examples decode into the models and have the same field structure as live responses.
ASSUMPTIONS:
  1. The API key value reaches the task as an environment variable that ECS fills from Secrets Manager by ARN; the services code never calls Secrets Manager.
  2. "No new store" allows a bounded in-memory registry for in-flight job state and idempotency records inside each task. Durable query state stays in QuerySession, EvidenceBundle and QueryAudit, written by rag's AuditStage, and job results are read back from EvidenceBundle.
  3. Job ID equals query ID. The only supported request constraint is timeoutMillis.
  4. No runtime entry point (main) is wired yet: rag has no production LLM adapter (only fakes), and no live run is in scope.
RISKS:
  1. Job and idempotency state is per task and in memory. With more than one ECS task, a replay or job lookup can land on a task that never saw it and get 404 or a new run. This needs sticky routing or a durable job/idempotency store before scaling out (storage-engineer, plus a human decision on decision 3).
  2. A workflow that runs past its deadline keeps running and may still write its audit and bundle items after the job is reported as TIMEOUT.
  3. Sync queries hold an HTTP handler thread for up to sync-timeout-millis; handler-threads limits how many can wait at once.
  4. PipelineQueryWorkflow is tested on constructed PipelineResults, not on a real pipeline run. Chunk D's full query-to-evidence lifecycle test should drive the real pipeline with fakes. That probably means rebuilding rag test fixtures inside services, or asking for a rag test-fixtures dependency (a build-engineer change).
  5. Retries and circuit breakers are not implemented yet; DownstreamGuard.direct makes one attempt (Chunk D).
MANUAL ACTION REQUIRED: none for Chunk A. Before any deployment, infra-engineer must inject SCHOLARCHAIN_API_KEY from a Secrets Manager ARN in the ECS task definition.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Chunks B to D, then code-reviewer APPROVE on the phase diff.
```

---

## 2. service-engineer, Chunk B (BLOCKED-ON)

Chunk B is blocked and I changed no files. Storage has no way to look up evidence by its ID, and no paged neighbor read. Building either inside services would mean bypassing the storage port or writing graph traversal in the services module, both forbidden. Two contract gaps need storage-engineer, and one decision needs the human. The exact interfaces I need are below.

**What I checked**
- `CollaborationReadPort`, `GraphPorts.scala`, the allowlisted templates in `ReadTemplates.scala`, `EvidenceBundleTable`, `QuerySessionTable`, `QueryAuditTable`, and the in-memory and DynamoDB/Neptune serving reads.
- A grep of storage main for an evidence-by-ID read, and for any `startAfter`, cursor or offset parameter in the collaboration reads, found nothing.

**Gap 1: evidence lookup by ID (`GET /v1/evidence/{evidenceId}`)**
- `EvidenceBundleTable` is keyed by queryId and bundleId, and its only reads are `get(queryId, bundleId)` and `list(queryId)`.
- An evidence ID (`evidence:v1:<sha256>`) is derived from content, and nothing indexes it. No table, port or template reads an EvidenceItem by its ID.
- The only workaround would be scanning the bundles of jobs held in Chunk A's in-memory registry. That would return 404 for real evidence created on another task or after retention, so I did not do it.

**Gap 2: bounded, paged neighbor read (`GET /v1/graph/nodes/{nodeId}/neighbors`)**
- `coauthorsOf(researcherId, window, limit)` and the Neptune `coauthors` template return depth 1 only, with a limit and no start position.
- Depth above 1 would mean calling `coauthorsOf` repeatedly in services, which is a breadth-first search there. That is forbidden.
- Paging by over-fetching and slicing cannot go past `maxResultLimit`, and it re-reads every earlier page.
- Only COAUTHORED_WITH has a typed neighbor read, so an edge-type allowlist would hold one type.

**Gap 3 (smaller): typed node read (`GET /v1/graph/nodes/{nodeId}`)**
- The only node read is the allowlisted `researcher` template through `GraphReadPort.read`. It covers researchers only and returns raw JSON properties.
- `CollaborationReadPort` has `researcherMetrics`, `community` and `component`, but no node record, display name or provenance for works.
- I could build the node route on `read("researcher")` if a typed read is out of scope, but it shares bounds and types with the neighbors route, so I held it until Gap 2 is designed.

**Requested interfaces**

1. storage-engineer, evidence by ID (core `EvidenceItem` and `EvidenceBundle` are enough; no domain-engineer change):
```scala
final case class EvidenceRef(queryId: String, bundleId: String)
final case class StoredEvidenceItem(item: EvidenceItem, citedIn: BoundedList[EvidenceRef])
trait EvidenceLookupPort {
  /** The stored item with this evidence:v1: ID (validated by core on read), or None. */
  def evidence(evidenceId: String): Either[StorageError, Option[StoredEvidenceItem]]
}
```
- It needs an evidenceId-keyed record written when a bundle is put. One option needs no new infrastructure: pointer items in the existing EvidenceBundle table, for example pk `evidence#<evidenceId>` and sk `<bundleId>`.
- A secondary index or a new table would be new infrastructure, which human decision 2 rules out. Storage-engineer should confirm which option fits.

2. storage-engineer, typed node read and paged neighbors, on `CollaborationReadPort` or a sibling port, with in-memory, DynamoDB and Neptune versions:
```scala
sealed trait GraphNodeView   // ResearcherNode(id, displayName, identity fields, provenance), WorkNode(id, title, year, provenance), CommunityNode(CommunityRecord)
def node(nodeId: String): Either[CollaborationReadError, Option[GraphNodeView]]

final case class NeighborPosition(depth: Int, jointPublicationCount: Long, neighborId: String) // or an opaque storage key
final case class NeighborRequest(nodeId: String, window: String, edgeTypes: Vector[String],
                                 maxDepth: Int, limit: Int, startAfter: Option[NeighborPosition])
final case class Neighbor(nodeId: String, depth: Int, edgeType: String, via: CoauthorEdge, displayName: Option[String])
final case class NeighborPage(items: Vector[Neighbor], next: Option[NeighborPosition], truncated: Boolean)
def neighbors(r: NeighborRequest): Either[CollaborationReadError, NeighborPage]
```
- Order must be stable and documented, for example depth ascending, then joint publication count descending, then neighbor ID.
- Storage should do any multi-hop expansion inside its bounds (`maxDepth` up to a configured storage maximum, `limit` up to `maxResultLimit`) and publish its supported edge types, so the services allowlist can be checked against them at startup.
- Existing errors stay: `InvalidParameters`, `Timeout`, `WindowNotLoaded`, `ScanBoundExceeded`.
- A per-call deadline parameter is preferred. Without one, services can only enforce a request timeout from outside and cannot cancel the read.

**Human decision: cursor signing key**
- A cursor a client cannot forge needs a keyed signature (HMAC), and that needs a key.
- Option (a): a new Secrets Manager secret. That is a security change: infra-engineer authors it and you approve.
- Option (b): reuse the API key as the signing key. Workable, but it gives one key two jobs.
- Option (c): an unkeyed hash. It still rejects a cursor used with different parameters, but a determined client could forge one.
- I recommend (a). Once the storage ports exist, I can build the cursor format and its 400 handling under any of the three.

**Once unblocked, the planned design**

*Routes*

| Method | Path | Auth |
|---|---|---|
| GET | `/v1/evidence/{evidenceId}` | API key |
| GET | `/v1/graph/nodes/{nodeId}` | API key |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | API key |

All three would be thin, with every downstream call going through `DownstreamGuard` and its own dependency name.

*New error codes*

| Status | Code | When |
|---|---|---|
| 404 | `EVIDENCE_NOT_FOUND` | evidence ID malformed, unknown or not stored (same rule as `JOB_NOT_FOUND`) |
| 404 | `NODE_NOT_FOUND` | node ID malformed or unknown |
| 400 | `INVALID_CURSOR` | cursor fails its check, or belongs to other parameters |
| 422 | `UNSUPPORTED_CONSTRAINT` (existing) | depth, limit or timeout above its maximum, or an edge type outside the allowlist; never clamped |
| 503 / 502 / 504 | existing codes | storage `Store` / `Malformed` / `Timeout` |

*New config keys* (all under `scholarchain.api.graph`)
- `max-depth`, checked at startup to be at most storage's maximum depth
- `max-limit`, checked at startup to be at most `maxResultLimit`
- `edge-types`, the allowlist, checked against storage's supported types
- `default-window`
- `max-timeout-millis`
- `cursor-key-env-var`, only if option (a) is chosen

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk B of 4: Evidence API (GET /v1/evidence/{evidenceId}) and Graph exploration API (GET /v1/graph/nodes/{nodeId}, GET /v1/graph/nodes/{nodeId}/neighbors).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: read-only inspection of the storage ports and templates; one grep for evidence-by-ID reads and cursor/offset parameters (no matches)
TEST RESULTS: no tests added. The last observed run was Chunk A's `sbt check` (exit 0): services 51 passed, 0 failed; whole build 2984 reported, 2820 succeeded, 0 failed, 0 errors, 164 canceled. No source has changed since.
VALIDATION RESULTS: not re-run; nothing changed after the passing Chunk A `sbt check`.
ASSUMPTIONS:
  1. "No new AWS infrastructure" rules out a secondary index or a new table for evidence-by-ID lookup unless the human decides otherwise.
  2. Multi-hop neighbor expansion is graph traversal and belongs in storage or the store's query language, not in services.
RISKS:
  1. If storage can only offer depth 1 (COAUTHORED_WITH), the configured maximum depth is effectively fixed at 1 and the edge-type allowlist holds a single type.
  2. Without a per-call deadline on the storage read, a timed-out graph request keeps its read running in the background until storage's own timeout.
MANUAL ACTION REQUIRED: human decision on the cursor signing key ((a) new Secrets Manager secret via infra-engineer, recommended; (b) reuse the API key; (c) unkeyed hash).
BLOCKED-ON OWNER: storage-engineer (EvidenceLookupPort; typed node read; bounded, paged neighbors read). The human decides the cursor key; infra-engineer authors the secret if (a) is chosen.
BLOCKED-ON EVIDENCE: EvidenceBundleTable reads only by (queryId, bundleId) or queryId. CollaborationReadPort.coauthorsOf and the Neptune `coauthors` template are depth 1 with a limit and no start position. No `startAfter`, cursor or offset exists in the CollaborationReadPort or serving read sources. The only node read is the untyped `researcher` template through GraphReadPort.read.
NEXT GATE: storage-engineer delivers the interfaces above, with in-memory versions for tests; then Chunk B is re-run and must pass `sbt check`.
```

---

## 3. storage-engineer, Chunk B unblock (BLOCKED-ON)

## Phase 10 Chunk B storage unblock: BLOCKED-ON test-engineer

The three reads are built and their storage tests pass, but `sbt check` fails. Two contract tests in `tests/contracts` (owned by test-engineer) assume the EvidenceBundle table holds nothing except bundle items. My new evidence pointer items live in that table, so those tests now pick up a pointer. I can't edit `tests/**`, and I did not pick a key prefix just to keep their ordering assumption true. Every other suite passed. No live AWS run, nothing committed, no review started.

### Your findings, checked
1. Correct. The table had only (queryId, bundleId) and queryId reads. There was no read by evidence ID.
2. Correct. `coauthorsOf` and the `coauthors` / `coauthors-of` templates are depth 1, take a limit, and have no start position. Only COAUTHORED_WITH had a typed neighbor read.
3. Correct. The only node read was the untyped `researcher` template, reached through `GraphReadPort.read`.

### Fit with the human scope decisions
- **No new infrastructure.** Pointers sit in the existing EvidenceBundle table under its existing keys: pk `queryId` = `evidence#<evidenceId>`, sk `bundleId`. A core query ID cannot contain `#` (core rule `[A-Za-z0-9][A-Za-z0-9._:-]*`), so a pointer can never land in a real query's partition.
- **Create-only.** Pointers are written only with a conditional create (`attribute_not_exists(queryId)`). They are never updated, deleted or given a TTL, which matches the Phase 9 create-only decision.
- **No core or Terraform change needed.** Note that `infra/terraform` defines no EvidenceBundle table at all. It only has the five serving tables and QueryAudit. That gap predates this work; it is listed under risks.

### Changes from the proposed interfaces
- **Evidence lookup error type.** It returns `CollaborationReadError` instead of `StorageError`, so services can tell an invalid ID, a timeout, corrupt data and a store failure apart.
- **Neighbors return `Option[NeighborPage]`.** None means the start node does not exist, so the route can return 404 rather than an empty page.
- **Per-call deadline.** `NeighborRequest` has a new `timeoutMillis` field, and `node` takes `timeoutMillis` as a second argument.
- **New traits, not new methods on `CollaborationReadPort`.** rag's test wrapper implements that trait, so adding abstract methods would break its build. `InMemoryCollaborationReads` and `CollaborationSnapshot` are unchanged.
- **Separate thread pools.** Graph exploration and evidence lookup each get their own bounded pool, so an evidence lookup never waits behind a graph expansion.
- **No community node view.** Neptune has no community nodes. Communities live in DynamoDB under their Spark label, and a `community:v1:<hash>` ID cannot be turned back into a label and window without an index. Node views cover RESEARCHER and WORK only. Other ID types return InvalidParameters.
- **No DynamoDB neighbor reader.** DynamoDB holds no coauthor edges, so neighbors have a Neptune adapter and an in-memory one, matching how `coauthorsOf` is served today.

### Final Scala signatures
Package `scholarchain.storage.ports`:
```scala
final case class GraphNodeSource(runId: String, snapshot: String)
sealed trait GraphNodeView { def nodeId: String; def nodeType: NodeType; def source: GraphNodeSource }
final case class ResearcherNodeView(nodeId: String, name: String, identity: Option[ResearcherIdentity], source: GraphNodeSource) extends GraphNodeView
final case class WorkNodeView(nodeId: String, title: String, source: GraphNodeSource) extends GraphNodeView
final case class NeighborRequest(nodeId: String, window: String, edgeTypes: Vector[EdgeType], maxDepth: Int, limit: Int, startAfter: Option[String], timeoutMillis: Option[Long])
final case class NeighborItem(neighborId: String, nodeType: NodeType, name: Option[String], depth: Int, edgeType: EdgeType, path: CollaborationPath) { def edge: CoauthorEdge }
final case class NeighborPage(nodeId: String, window: String, maxDepth: Int, items: Vector[NeighborItem], next: Option[String], truncated: Boolean)
final case class GraphExplorationLimits(maxDepth: Int, maxResultLimit: Int, maxFanout: Int, maxExpandedNodes: Int, maxCursorBytes: Int, timeoutMillis: Long)
trait GraphExplorationPort {
  def supportedEdgeTypes: Vector[EdgeType]
  def supportedNodeTypes: Vector[NodeType]
  def limits: GraphExplorationLimits
  def node(nodeId: String, timeoutMillis: Option[Long]): Either[CollaborationReadError, Option[GraphNodeView]]
  def neighbors(request: NeighborRequest): Either[CollaborationReadError, Option[NeighborPage]]
}
final case class EvidenceRef(queryId: String, bundleId: String)
final case class StoredEvidenceItem(item: EvidenceItem, citedIn: Bounded[EvidenceRef])
trait EvidenceLookupPort { def evidence(evidenceId: String): Either[CollaborationReadError, Option[StoredEvidenceItem]] }
```

Implementations and builders:
```scala
NeptuneGraphExploration(graph: GraphReadPort, neptune: NeptuneSettings, servingRunId: String, settings: GraphExplorationSettings): Either[String, NeptuneGraphExploration] // AutoCloseable
new InMemoryGraphExploration(nodes: Vector[GraphNodeView], snapshot: CollaborationSnapshot, servingRunId: String, limits: GraphExplorationLimits)
EvidenceLookup.fromSettings(store: ItemStore, tableName: String, settings: EvidenceLookupSettings, queryPageLimit: Int, retrier: Retrier): EvidenceLookup // AutoCloseable
ExplorationSettings.graph(c: Config): Either[Vector[String], GraphExplorationSettings]
ExplorationSettings.evidence(c: Config): Either[Vector[String], EvidenceLookupSettings]
final case class GraphExplorationSettings(limits: GraphExplorationLimits, maxConcurrentReads: Int, maxQueuedReads: Int)
final case class EvidenceLookupSettings(maxCitations: Int, timeoutMillis: Long, maxConcurrentReads: Int, maxQueuedReads: Int)
ReadDeadline.runWithin[A](operation: String, millis: Long)(body: (String => Unit) => Either[CollaborationReadError, A])  // new
```

### Ordering contract
- **Order.** Depth ascending, then the joint publication count of the item's edge descending, then neighbor ID ascending. This is a total order: each neighbor appears once, at its shortest depth.
- **Witness path.** A neighbor's parent is the node one level up whose edge to it has the highest joint publication count, then the smallest ID.
- **Depth 1.** Read from Neptune one page at a time, continuing from the last item returned, using `coauthors-of` and then `coauthors-after`. There is no limit on how many coauthors the start node has.
- **Depth 2 or more.** An exact breadth-first expansion that builds the full ordered neighborhood and returns the page after the cursor.
  - Each expanded node may have at most `max-fanout` edges, and at most `max-expanded-nodes` nodes may be expanded per call.
  - Going over either bound returns `ScanBoundExceeded`. Nothing partial is returned.
- **Cursor.** An opaque base64url token tied to the serving run, node, window, edge types and maxDepth. It is length-checked against `max-cursor-bytes`, and a cursor from another request or another serving run is refused.
- **Depth is real at every level.** Every hop is a stored edge with its own provenance, checked against core IDs and the serving run.

### Supported edge types, node types and depth
- Edge types: `COAUTHORED_WITH` only.
- Node views: `RESEARCHER` and `WORK`.
- Depth maximum: `graph-exploration.max-depth`, from configuration.

### New config keys
All are required, with no defaults in code. Each section is optional for deployments that don't serve these reads.
- `scholarchain.storage-loader.graph-exploration.{max-depth, max-result-limit, max-fanout, max-expanded-nodes, max-cursor-bytes, timeout-ms, max-concurrent-reads, max-queued-reads}`
  - `max-result-limit` and `max-fanout` must be at most `neptune.max-result-limit`. This is checked when the adapter is built.
- `scholarchain.storage-loader.evidence-lookup.{max-citations, timeout-ms, max-concurrent-reads, max-queued-reads}`

### Stored layout, retries and idempotency
- **Pointer item layout** (`evidence-pointer-item-v1`, one per evidence item):
  - Keys: pk `evidence#<evidenceId>`, sk `<bundleId>`.
  - Attributes: `evidenceId`, `citedQueryId`, `evidenceType`, `targetId`, `itemSha256`, the evidence item's own provenance, `schemaVersion` and `contentSha256`.
  - No text is copied into a pointer.
- **Writes.** One conditional PutItem per pointer, under the existing bounded retries. No batch writes, because batch writes can't carry conditions.
- **Order and retries.** `put` writes the bundle first, then the pointers. It reports success only when every pointer is Created or Unchanged. A retried `put` fills in any missing pointers. Different content under an existing pointer key is a Conflict and is never overwritten.
- **Bundle reads.** `EvidenceBundleTable.get` and `list` return nothing for an `evidence#` key, so a pointer is never read as a bundle.
- **Lookup.** Reads at most `max-citations + 1` pointers, paged by `query-page-limit`, then fetches the first citing bundle with GetItem. It checks the pointer's content hash, that the bundle matches the pointer, and that the item hashes to `itemSha256`. Store calls use the shared bounded retries.

```text
STATUS: BLOCKED-ON
OWNER: storage-engineer
WORK ORDER: Phase 10 Chunk B unblock: evidence by ID, typed node read, bounded paged neighbors
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\GraphExplorationPort.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\EvidenceLookupPort.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\ExplorationSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EvidenceLookup.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\GraphExplorationRules.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\NeptuneGraphExploration.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\InMemoryGraphExploration.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\NeptuneRowDecoder.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\serving\GraphExplorationSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\EvidenceLookupSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\ExplorationSettingsSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EvidenceBundleTable.scala (pointer writes in put; get and list skip pointer keys)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\Tables.scala (E3 access pattern, EvidencePointer layout)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\CollaborationTemplates.scala (coauthors-after, researcher-node, work-node)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\ReadTemplates.scala (ParamKind.Count)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\NeptuneCollaborationReads.scala (uses the shared NeptuneRowDecoder; behavior unchanged)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\ReadDeadline.scala (runWithin per-call deadline)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RecordTablesSpec.scala (reads the bundle item by key, not .head)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\serving\NeptuneCollaborationReadsSpec.scala (allowlist ids)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\graph\ReadTemplatesSpec.scala (a valid call for each new template)
  C:\Users\majee\scholarchain-cloud\modules\storage\docs\serving-tables.md (E3 layout, exploration, config keys)
COMMANDS RUN:
  sbt -batch storage/compile (success)
  sbt -batch storage/Test/compile (success)
  sbt -batch "storage/testOnly <new and affected specs>" (success after two fixes: a null test clue, and the ReadTemplatesSpec call map)
  sbt -batch storage/scalafmt storage/Test/scalafmt (only storage files changed)
  sbt -batch check (FAILED, exit 1, in contractTests only)
TEST RESULTS:
  sbt check: storage 60 suites, 409 passed, 0 failed (includes GraphExplorationSpec, EvidenceLookupSpec, ExplorationSettingsSpec, EvidenceBundleTableSpec). Other modules passed: 753, 51, 171, 256 (1 canceled), 753, 108 (27 canceled), 35 (102 canceled); the Spark fixture suite had 34 canceled because it is skipped on Windows by design.
  contractTests: 314 passed, 2 failed:
    StorageSerializationSpec "R-SER-DDB: a stored answer that does not hash to answerSha256 is refused on read" (line 139)
    ConditionalWriteSpec "R-COND-UPDATE: the answer is attached under the bundle hash; others are conflicts" (line 222)
VALIDATION RESULTS: New tests cover found, not found, bounds refused, paging across 2 or more pages with no duplicates or gaps (depth 1 and depth 2 or more, several page sizes), cursors from another request or another serving run, ScanBoundExceeded on fanout and on expanded nodes, Timeout under a per-call deadline, store failure, Malformed for tampered rows, idempotent and conflicting pointer writes, completing pointers after an interrupted put, bounded citations, and in-memory results matching Neptune on every page and error.
ASSUMPTIONS: Neptune compares string IDs in Java String.compareTo order (IDs are ASCII). A WORK node carries only name, runId and snapshot, which is what the loader writes. The evidence item returned is the one in the first citing bundle; its score is specific to that bundle.
RISKS:
  - No Terraform defines the EvidenceBundle table (infra/terraform has only the five serving tables and QueryAudit), and no IAM policy grants the audit role PutItem or the evidence API role Query/GetItem on it. This predates this work; routing to infra-engineer is needed before deployment.
  - Not built: community node views (no reverse index from community ID to label), AUTHORED and PUBLISHED_IN neighbors, and a DynamoDB neighbor reader (DynamoDB holds no coauthor edges).
  - Neighborhoods deeper than 1 recompute the whole expansion for every page; cost is bounded by max-expanded-nodes reads per call.
  - Bundles stored before this change have no pointers until they are put again.
  - The aws-docs MCP server failed to connect, so no service limit was re-verified. No new limit is relied on; item and key byte limits are enforced by the existing dynamodb.* configuration.
MANUAL ACTION REQUIRED: Route the two contract-test failures to test-engineer. Route the missing EvidenceBundle Terraform and IAM to infra-engineer. service-engineer must add the two new config sections to its configuration.
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE: tests/contracts/src/test/scala/scholarchain/tests/storage/StorageSerializationSpec.scala:139 and ConditionalWriteSpec.scala:222 read `dy.store.items(dy.names.evidenceBundle).head` as the bundle item. EvidenceBundleTable.put now also writes pointer items (pk `evidence#<evidenceId>`), which sort before the bundle in the fake store. Observed failures: "dy.bundles.get(b.queryId, b.bundleId).isLeft was false" (the tampered answer was planted on a pointer), and a contentSha256 mismatch in the attachAnswer condition. Fix: read the bundle by key, for example `dy.store.items(...).find(_.string("queryId").contains(b.queryId)).get`. No production defect.
NEXT GATE: test-engineer fixes the two contract tests, then storage-engineer reruns sbt check and observes it pass, then code-reviewer reviews the schema and failure handling.
```

---

## 4. test-engineer, fixture repair (EvidenceBundle contract tests)

The diagnosis is confirmed: this was a fixture assumption, not a production defect. Both contract tests now pick the bundle item by its key, and the final `sbt check` exited 0 with 2853 succeeded and 0 failed. No production file was edited.

**Why `.head` picked a pointer.** The test fake `FakeItemStore` (`tests/contracts/src/test/scala/scholarchain/tests/storage/StorageFakes.scala`, line 202) stores each table as a map sorted by (pk, sk). Pointer partition keys start with `evidence#`, which sorts before the fixture query ID `q-adv-1`. So `.head` returned a pointer. In the serialization test the tamper was planted on a pointer and the read never saw it. In the conditional-write test the hash read was the pointer's `contentSha256`, not the bundle's. Real DynamoDB does not guarantee any order across partitions either, so the old positional selection was fragile anyway.

**Production behaviour I checked and found correct** (`EvidenceBundleTable.scala`):
- `get` and `list` return nothing, without a store call, for any query ID containing `#`, which no core query ID can contain.
- Pointers are conditional creates under their own keys, written only after the bundle is stored. They never overlap a bundle key.
- `attachAnswer` reads and updates only the bundle key. Nothing needs to go to storage-engineer.

**Repairs** (all files under `tests/contracts/src/test/scala/scholarchain/tests/storage/`):
- **`StorageKit.scala`**: new helper `storedBundleItem(dy, b)`. It filters the table on `queryId == b.queryId` and `bundleId == b.bundleId`, asserts exactly one match, and asserts that the match has a `record` attribute, so it really is a bundle.
- **`StorageSerializationSpec.scala`, "R-SER-DDB: a stored answer that does not hash to answerSha256 is refused on read"**: now selects the bundle by key and asserts the answer was attached before tampering. It also asserts the tamper changed the real bundle item's `answer`, and still asserts that `get(queryId, bundleId).isLeft`. That is stronger than before.
- **`ConditionalWriteSpec.scala`, "R-COND-UPDATE: the answer is attached under the bundle hash; others are conflicts"**: `bundleHash` now comes from `storedBundleItem(dy, b)`. The checks on the update condition, the Unchanged retry, the Conflict for a different answer, and the "table unchanged after the conflict" assertion are all kept as they were.
- **New test (the optional one), "R-SER-DDB: evidence pointer items are never returned by EvidenceBundle get or list"**: stores a two-item bundle and checks:
  - exactly 2 pointer items exist;
  - `list(queryId)` returns only the bundle;
  - for each pointer partition, `get(pk, bundleId)` is `Right(None)` and `list(pk)` is empty.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 10 fixture repair. Re-key two EvidenceBundle contract tests from position to (queryId, bundleId) after evidence pointer items were added; optionally assert that pointers are never returned by get or list.
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\StorageKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\StorageSerializationSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\ConditionalWriteSpec.scala
COMMANDS RUN:
  sbt -Dsbt.supershell=false check  -> EXIT=0, "all check steps passed; updated .claude/.last-test-run", "[success] Total time: 67 s" (full log: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0a1a4c29-800d-4812-a510-7499795614a9\scratchpad\check1.log)
  git status --short -- ':!tests'  (the non-test changes listed are the ones already present at session start, from other agents; none made by me)
TEST RESULTS:
  Aggregate (observed): "tests reported: 3017 (succeeded 2853, failed 0, errors 0, skipped 0, ignored 0, canceled 164, pending 0)". Tests tagged RequiresAws are excluded and not counted.
  ScalaTest runner summaries (observed): 51/0/0, 753/0/0, 753/0/0, 171/0/1 canceled (256 run), 108/0/27 canceled, 35/0/102 canceled, 409/0/0, 0/0/34 canceled, 317/0/0 (succeeded/failed/canceled). Summaries print interleaved across projects in parallel, so I did not map each line to a project.
  Target tests observed passing:
    - R-SER-DDB: a stored answer that does not hash to answerSha256 is refused on read
    - R-COND-UPDATE: the answer is attached under the bundle hash; others are conflicts
    - R-SER-DDB: evidence pointer items are never returned by EvidenceBundle get or list (new)
  Failing tests: none.
VALIDATION RESULTS: sbt check passed, including the format check and compile. No production edits; every file I changed is under tests/**.
ASSUMPTIONS: The 164 canceled tests come from existing assume/cancel guards; none are in the changed tests.
RISKS: Other tests/** suites that read the EvidenceBundle table by position would hit the same issue. A search for `.items(dy.names.evidenceBundle).head` found only the two repaired sites.
MANUAL ACTION REQUIRED: none (changes left uncommitted as instructed)
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator review of the tests/** diff; human gate for Phase 10.
```

---

## 5. service-engineer, Chunk B rerun

Chunk B is done: the Evidence API and the Graph exploration API are built on storage's new ports, and `sbt check` passed (exit 0) after my last source change. I saw `all check steps passed; updated .claude/.last-test-run`. I touched nothing outside `modules/services/**`. Nothing is committed and no review was started.

**Results**
- Services module: 73 tests, 0 failed. That is 16 existing ingestion tests plus 57 API tests; 22 of the API tests are new in this chunk. The new API suites passed two runs in a row.
- Whole `sbt check`: 3039 tests reported, 2875 succeeded, 0 failed, 0 errors, 164 canceled. The canceled tests are in other modules, the same set as at Chunk A. Tests tagged RequiresAws are excluded by design.

**Routes added**

| Method | Path | Auth | Delegates to | Guard dependency |
|---|---|---|---|---|
| GET | `/v1/evidence/{evidenceId}` | API key | `EvidenceService.evidence` → storage `EvidenceLookupPort` | `evidence-lookup` |
| GET | `/v1/graph/nodes/{nodeId}` | API key | `GraphService.node` → `GraphExplorationPort.node` | `graph-exploration` |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | API key | `GraphService.neighbors` → `GraphExplorationPort.neighbors` | `graph-exploration` |

- Routes only parse and render HTTP. Every read and every traversal is storage's; services checks parameters and renders results.
- The evidence response carries the provenance, the source record, the source URI, the graph path or text pointer (chunk ID and text hash), the metric fields, the citing bundles, and compact supporting content. That content is the item's text cut to a configured length, with `contentTruncated` set when cut.
- Neighbor items keep the port's order: depth, then joint publication count descending, then neighbor ID. Each item includes its full witness path (node IDs plus each stored edge with its load provenance).

**Status-code additions**

| Status | Code | When |
|---|---|---|
| 404 | EVIDENCE_NOT_FOUND | malformed evidence ID (no store call, same rule as JOB_NOT_FOUND), or no stored bundle cites it |
| 404 | NODE_NOT_FOUND | malformed node ID (no read), or the graph has no such node |
| 400 | INVALID_CURSOR | cursor does not decode, is too long, belongs to other parameters, or storage refuses it |
| 422 | UNSUPPORTED_NODE_TYPE | community or other unsupported node ID, or edge types that do not join this node (e.g. neighbors of a work) |
| 422 | NEIGHBORHOOD_TOO_LARGE | storage's fanout or expansion bound was exceeded (`ScanBoundExceeded`); nothing partial is returned |
| 422 | UNSUPPORTED_CONSTRAINT (existing) | depth, limit or timeout outside 1..max; an edge type not on the allowlist; a window that is not loaded. Never clamped. |
| 400 | INVALID_REQUEST (existing) | non-integers, malformed window, unknown or repeated query parameters |
| 504 / 503 / 502 | existing codes | storage Timeout / transient store failure / non-retryable store failure, malformed stored rows, or an exception |

`DownstreamFailure` gained a `TimedOut` case (mapped to 504) and an `ofRead` helper. Only timeouts, store failures and malformed stored data count as dependency failures, so Chunk D's circuit breakers will not trip on callers' 4xx mistakes.

**New config keys** (in `api-example.conf`; all required, `__UNSET__` refused)
- `scholarchain.api.graph`:
  - `edge-types` (allowlist, currently `["COAUTHORED_WITH"]`)
  - `default-window` (`__UNSET__` in the example, so a deployment must set it)
  - `default-depth` / `max-depth` (1 / 2)
  - `default-limit` / `max-limit` (20 / 50)
  - `max-timeout-millis` (3000; also the default deadline)
  - `max-cursor-chars` (2048)
- `scholarchain.api.evidence.max-content-chars` (600)
- Load-time checks: each default must not exceed its maximum, the default window must be canonical, and every edge type must be a real edge type.
- Startup check against the port, in the new `ApiApplication.build`, which returns every problem and refuses to build: each allowlisted edge type must be in `supportedEdgeTypes`; `max-depth`, `max-limit` and `max-timeout-millis` must be within the port's `maxDepth`, `maxResultLimit` and `timeoutMillis`; and `max-cursor-chars` must fit the port's longest cursor once wrapped.
- `ApiApplication` now takes a single `ApiPorts` value (workflow, answers, evidence, graph). Chunk A's tests were moved onto `build`.

**Cursor (the unkeyed option you chose)**
- Format `graph-cursor-v1`: base64url of `{"v":1,"b":<binding>,"s":<storage cursor>}`.
- The binding is a SHA-256 hash of node, window, sorted edge types, depth and limit. A mismatch is a 400 before any read. Storage separately binds its own cursor to the serving run, node, window, edge types and depth.
- Every bound is checked on every page before the cursor is read; the test sends depth 3 with a valid cursor and gets 422.
- **For the record:** the binding is a hash, not a signature, so a client can hand-craft a cursor. Such a cursor can only move to a position inside the same bounded, ordered neighborhood, and depth, edge types, limit and timeout are enforced on every page whatever the cursor says.

**Dependency-graph additions**
- `EvidenceService` → storage `EvidenceLookupPort`, with the DynamoDB `EvidenceLookup` over the existing EvidenceBundle table.
- `GraphService` → storage `GraphExplorationPort`, with `NeptuneGraphExploration` in deployment and `InMemoryGraphExploration` in tests.
- No new modules, libraries or build changes. Services still depends only on core, rag and storage.

**Tests covering the required list**
- Evidence found, with every required field asserted for a metric item, a text item (pointer plus truncated content) and a graph-path item (path plus two citing bundles).
- Missing evidence, and a malformed ID that makes no store call.
- Unauthorized on all three routes.
- Researcher node found (with identity), work node found, unknown node, malformed node ID, community node ID.
- Neighbors: depth 2 adds a second-degree neighbor while depth 3 is refused with no read; allowlist; limit; timeout, including that a lower deadline reaches the port. Every out-of-bound value is refused and none are clamped.
- Pagination over 3 pages, matching the single-page result in order with no duplicates.
- Bad cursors: garbage, other depth, other limit, other window, other node, too long, and a forged storage position. All give 400.
- Graph timeout 504, store unavailable 503, malformed 502, exception 502 with no message leak, scan bound 422, window not loaded 422.
- Startup cross-checks.
- Three new contract examples (`evidence.json`, `graph-node.json`, `graph-neighbors.json`) match the field structure of live responses.

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk B rerun: Evidence API (GET /v1/evidence/{evidenceId}) and Graph exploration API (GET /v1/graph/nodes/{nodeId}, GET /v1/graph/nodes/{nodeId}/neighbors).
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\GraphModels.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\evidence\EvidenceService.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\graph\GraphService.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\GraphFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\EvidenceApiSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\GraphApiSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\{evidence,graph-node,graph-neighbors}.json
FILES MODIFIED (all within the uncommitted Chunk A files under modules/services):
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala (ApiPorts, build with the startup check, new routes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala (graph and evidence sections, GraphApiSettings.problems)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiError.scala (5 new codes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiModels.scala (paths)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\Downstream.scala (TimedOut, ofRead)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\Messages.scala (query string, QueryParams)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\JdkHttpTransport.scala (raw query)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\routes\Routes.scala (EvidenceRoutes, GraphRoutes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf (graph and evidence keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\{ApiTestSupport,ApiSettingsSpec,ContractExamplesSpec}.scala
COMMANDS RUN:
  sbt -batch services/compile (success)
  sbt -batch services/Test/compile + testOnly api.* (test compile errors: ambiguous Limits/CoauthorEdge names, fixed)
  sbt -batch testOnly api.* (suites aborted: a work ID built with the hashed derive instead of WorkId.of, fixed in the fixture)
  sbt -batch testOnly api.* (55/55 passed)
  sbt -batch services/scalafmtAll + 2x testOnly api.* (57/57 passed each time)
  sbt -batch check (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 73 passed, 0 failed (57 API, 22 new in this chunk). Whole sbt check: 3039 reported, 2875 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed (format, buildPolicyCheck, compile, all tests, markTestRun). The new contract examples match live response structure. The startup check refuses settings that exceed the port, with each problem listed.
ASSUMPTIONS:
  1. A malformed evidence ID or node ID gets 404, the same rule as JOB_NOT_FOUND. A well-formed ID of an unsupported node type gets 422 UNSUPPORTED_NODE_TYPE.
  2. Services checks every parameter before calling storage. So when storage refuses parameters on a request that carries a cursor, the refusal is reported as INVALID_CURSOR (stale serving run or a forged position).
  3. A window that is not loaded is a 422 constraint error that lists the loaded windows (not secret).
  4. The cursor binding includes the page size, so changing `limit` mid-pagination needs a fresh first page.
RISKS:
  1. The cursor is unkeyed, by human decision. Forging one can only move the start position within the same bounded, ordered neighborhood.
  2. `graph.default-window` must be set per deployment. A window outside the loaded graph windows is not caught at startup; it fails on each request with 422.
  3. Retries and circuit breakers are still `DownstreamGuard.direct`; per-dependency policy for graph-exploration and evidence-lookup comes in Chunk D.
  4. The in-memory graph port never times out, so the 504 path is tested by injecting storage's Timeout error through a test wrapper.
MANUAL ACTION REQUIRED: none. Each deployment must set scholarchain.api.graph.default-window.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Chunk C (explain/audit, healthz, readyz, metrics), then Chunk D, then code-reviewer APPROVE.
```

---

## 6. service-engineer, Chunk C (BLOCKED-ON, explain only)

Chunk C is half done. `/healthz`, `/readyz` and `/metrics` are built and tested, and `sbt check` passed (exit 0) after my last change. `GET /v1/explain/{queryId}` is blocked on storage-engineer: there is no way to read the durable audit by query ID alone. I wrote no explain code. Nothing outside `modules/services/**` changed, nothing is committed, and no review was started.

**Results**
- Services module: 83 tests, 0 failed. That is 16 ingestion tests plus 67 API tests; 10 of the API tests are new in this chunk.
- Whole `sbt check`: 3049 tests reported, 2875 succeeded, 0 failed, 0 errors, 164 canceled. The canceled tests are in other modules, the same set as before. Tests tagged RequiresAws are excluded by design.

**Why explain is blocked**
- `QueryAuditPort` has only `record(audit)` and `get(sessionId, queryId)`. `QueryAuditTable` adds `list(sessionId)`. Its key is (sessionId, queryId), with no query-ID index.
- The route has only the query ID. Chunk A's in-memory job registry knows the sessionId only while it still holds the job and only on the task that ran it. Using it would return 404 for audits that durably exist, which is the cross-task problem we already avoided for evidence lookup.
- Interface needed from storage-engineer (core's `QueryAudit` is enough, so domain-engineer has nothing to do):
```scala
// scholarchain.storage.ports
trait QueryAuditPort {
  ...
  /** The stored audit of this query, whichever session it belongs to (query IDs are unique), or None. */
  def getByQueryId(queryId: String): Either[StorageError, Option[StoredQueryAudit]]
}
```
  - Plus the same method on `QueryAuditTable` and `InMemoryQueryAudits`.
  - Storage-engineer chooses the storage layout. A pointer item in the existing QueryAudit table (for example pk `query#<queryId>`, sk `<sessionId>`, written with the audit) needs no new infrastructure. A secondary index would conflict with human decision 2.
- Second gap, for you or rag-engineer to decide: "score components". `QueryAudit` stores no scores. The only scores are the single `score` on each EvidenceItem in the bundle, which I can read through `evidenceBundleId`. If one score per evidence item is acceptable, explain needs nothing more. If the spec means a breakdown of each score, nothing records that today and rag-engineer would have to add it.
- Everything else explain must return is in `QueryAudit`:
  - plan
  - stages executed (`stageLatencyMillis`)
  - prompt and model versions
  - evidence IDs and cited evidence IDs
  - counters (tokens, latency)
  - verification status (overall status and per-claim codes and hashes)
- None of those fields holds model reasoning, prompts or model output, so the "structured fields only" rule is easy to meet once the read exists.

**Routes added**

| Method | Path | Auth | What it does |
|---|---|---|---|
| GET | `/healthz` | none | Liveness. Always `200 {"schemaVersion":"health-v1","status":"UP"}`; makes no downstream call. |
| GET | `/readyz` | none | Readiness. 200 READY or 503 NOT_READY with a `readiness-v1` body. |
| GET | `/metrics` | set by `metrics.require-api-key` | Prometheus text. Only routed when `metrics.enabled = true`; otherwise 404 NOT_FOUND, the same response as an unknown path. |

- `/readyz` runs one probe per dependency in parallel, each bounded by `ops.readiness-timeout-millis`. Each probe reads a sentinel key that never exists, so a miss counts as a healthy, cheap read:
  - `graph-rag-workflow`: a new `QueryWorkflow.ready()`. The rag pipeline has no probe of its own, so it reports ready; its stores are probed separately.
  - `evidence-bundle-store`: a GetItem of a sentinel bundle.
  - `evidence-lookup`: a sentinel evidence ID.
  - `graph-exploration`: a sentinel node, under the probe deadline.
- Probes call the ports directly, not through the guard, so readiness traffic can never open a circuit.
- The service is not ready if any probe is DOWN, if the guard reports an open circuit, or if the query executor is saturated (all workers busy and the queue full).
- Reasons are closed codes: UNAVAILABLE, FAILED, TIMEOUT, REFUSED, BUSY, CIRCUIT_OPEN, or the workflow's own code.
- **Chunk D hook:** `DownstreamGuard` now has `def openCircuits: Vector[String] = Vector.empty`. Chunk D's breaker guard only has to override it, and readiness already reports each open circuit as DOWN with CIRCUIT_OPEN.

**Metrics**
- Built on JDK atomics only; no new library.
- Counters:
  - `scholarchain_http_requests_total`, plus `..._duration_ms_sum` and `..._duration_ms_max`. Labels are method, route template and status class.
  - `scholarchain_downstream_calls_total`, by dependency and outcome (success, unavailable, failed, timeout). A `MeteredGuard` wrapper collects it, applied only when metrics are enabled.
  - `scholarchain_query_runs`, active and queued.
- Every label comes from a closed set. Route labels are templates, never paths, and unknown HTTP methods become `OTHER`. A test confirms the metrics never contain IDs, the question text, the key, trace IDs or the raw method.
- Calls where storage refuses the request's parameters (4xx) count as `success` for the dependency, because the dependency answered.

**Metrics auth choice:** whether `/metrics` needs the API key is a config setting (`scholarchain.api.metrics.require-api-key`). The example config sets `enabled = false` and `require-api-key = true`, so it stays off and key-protected until the Phase 14 deployment model decides. Both settings are tested.

**Status-code additions:** none. `/readyz` NOT_READY uses 503 with the readiness body, not the error envelope.

**Config keys added** (both required, no defaults in code)
- `scholarchain.api.ops.readiness-timeout-millis` (example: 1000)
- `scholarchain.api.metrics.enabled` and `scholarchain.api.metrics.require-api-key` (strict booleans; example: false and true)

**Dependency-graph additions**
- `OpsRoutes` uses `ReadinessService` and `ApiMetrics`.
- `ReadinessService` probes the workflow, `StoredAnswers`, `EvidenceLookupPort` and `GraphExplorationPort`, and reads `DownstreamGuard.openCircuits` and `JobRunner` saturation.
- When metrics are enabled, every service's guard is a `MeteredGuard` wrapping the base guard, and the `Router` reports each request to `ApiMetrics`.
- No new modules or libraries.

**Tests added (OpsApiSpec, 10)**
- Healthz returns 200 with only `schemaVersion` and `status`, needs no key, and makes zero port calls.
- Readyz returns 200 READY with all four checks UP and the executor not saturated.
- Graph down: readyz 503 with graph-exploration UNAVAILABLE while healthz stays 200. The same holds for a failing store plus a workflow that reports `NOT_CONFIGURED`.
- A probe slower than its deadline is DOWN with TIMEOUT, and readyz still answers in under 2 seconds.
- A saturated executor gives 503 and recovers to 200 when the jobs finish.
- An open circuit gives 503 with CIRCUIT_OPEN.
- Health and readiness bodies contain no API key, no key variable name, no header name, no host, no table name, no store messages and no run ID.
- Metrics disabled: `/metrics` is 404 NOT_FOUND, the same as an unknown route, with or without the key.
- Metrics enabled: 401 without the key; with it, exact counters after traffic and no leaks.
- `require-api-key = false` serves `/metrics` without the key.
- The ops and metrics settings are required and strictly typed.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk C of 4: Explain and audit API (GET /v1/explain/{queryId}) plus /healthz, /readyz, /metrics.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\ApiMetrics.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\OpsApiSpec.scala
FILES MODIFIED (all within the uncommitted Phase 10 files under modules/services):
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala (metrics, metered guard, readiness, ops routes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala (OpsSettings, MetricsSettings)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\Downstream.scala (openCircuits hook)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryWorkflow.scala (ready())
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobRunner.scala (activeRuns, queuedRuns, saturated)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\Router.scala (request observer)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\routes\Routes.scala (OpsRoutes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf (ops and metrics keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\{ApiTestSupport,GraphFixtures}.scala (guard injection, workflow readiness, probe delay)
COMMANDS RUN:
  sbt -batch services/compile (success, twice)
  sbt -batch services/scalafmtAll + testOnly scholarchain.services.api.* (67/67 passed)
  sbt -batch check (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 83 passed, 0 failed (67 API, 10 new). Whole sbt check: 3049 reported, 2885 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed (format, buildPolicyCheck, compile, all tests, markTestRun).
ASSUMPTIONS:
  1. Liveness and readiness need no API key (load balancer and ECS health checks), and their bodies hold only names, closed codes and counts.
  2. Readiness probes bypass the guard, so probe traffic never opens a circuit; open circuits are read from the guard instead.
  3. The rag pipeline has no self-check, so the workflow probe reports ready unless a QueryWorkflow overrides ready(); its stores are probed separately.
RISKS:
  1. Each /readyz request runs the four probes; there is no caching or single-flight. Probe threads are bounded, and extra concurrent calls get BUSY (DOWN), so an aggressive health-check interval could flap readiness.
  2. Metrics counters are per task and in memory, and reset on restart.
  3. Explain is not implemented until storage provides a read by query ID.
MANUAL ACTION REQUIRED: decide whether "score components" means one score per evidence item (already stored) or a per-score breakdown (needs rag-engineer).
BLOCKED-ON OWNER: storage-engineer (QueryAuditPort.getByQueryId plus QueryAuditTable and InMemoryQueryAudits). Human or rag-engineer on the score-components question.
BLOCKED-ON EVIDENCE: QueryAuditPort exposes only record(audit) and get(sessionId, queryId); QueryAuditTable adds only list(sessionId); the key is (sessionId, queryId) with no query-ID index. QueryAudit has no score fields; the only scores are EvidenceItem.score in the bundle.
NEXT GATE: storage-engineer delivers getByQueryId; then Chunk C explain is re-run with its tests and must pass sbt check.
```

---

## 7. storage-engineer, Chunk C unblock (QueryAudit by query ID)

## Phase 10 Chunk C unblock: QueryAudit by query ID (COMPLETE)

The explain API can now read a query's audit by query ID alone. `sbt check` passed after the last source change (exit 0, "all check steps passed"). No test in `tests/**` reads the QueryAudit table, so test-engineer has nothing to fix this time. Nothing committed, no review started.

**Phase 9 constraints check out; no BLOCKED-ON.**
- The QueryAudit IAM policy allows GetItem, PutItem and Query on the table ARN, with no `dynamodb:LeadingKeys` condition.
- The explicit Deny of update, delete, batch and PartiQL writes stays as it is (decision 11 in `human-gate.md`; you called it decision 7, which there is mandatory provenance).
- The pointer is written only with a create-only conditional PutItem, so it fits that decision.
- It carries the audit's full provenance, as decision 7 requires.
- The key schema is unchanged (`sessionId`, `queryId`, both strings). Session IDs are core tokens and cannot contain `#`, so a pointer key can never be a real session's key.
- No Terraform, IAM, index or table change is needed.

### Final signature (package `scholarchain.storage.ports`)
```scala
trait QueryAuditLookupPort {
  def getByQueryId(queryId: String): Either[AuditLookupError, Option[StoredQueryAudit]]
}
sealed trait AuditLookupError { def message: String }
object AuditLookupError {
  final case class InvalidQueryId(message: String) extends AuditLookupError
  final case class AmbiguousQuery(queryId: String, sessionIds: Vector[String]) extends AuditLookupError
  final case class Store(error: StorageError) extends AuditLookupError
}
```
`QueryAuditTable` and `InMemoryQueryAudits` both implement it, alongside `QueryAuditPort`.

### Changes from the requested shape
- **Separate trait.** `getByQueryId` is on a new `QueryAuditLookupPort` trait rather than on `QueryAuditPort`. rag's `AuditStageSpec` implements `QueryAuditPort`, so a new abstract method there would break rag's build.
- **Error type.** It returns `AuditLookupError` instead of `StorageError`, so services can tell these cases apart:
  - an invalid ID (no store call);
  - one query ID found in two sessions (`AmbiguousQuery`);
  - a store failure or corrupt data (`Store`, holding a `StorageError`).

### Stored layout (`query-audit-pointer-item-v1`, one per audit, same QueryAudit table)
- **Keys:** pk `sessionId` = `query#<queryId>`, sk `queryId` = the audit's sessionId.
- **Attributes:**
  - `pointerQueryId` and `auditSessionId`;
  - `auditContentSha256`, the audit item's own content hash;
  - the audit's provenance: `sourceDataset`, `sourceRecordId`, `snapshot`, `runId`, `producer`, `policyVersion`;
  - `schemaVersion`, and `contentSha256` over all of the above.
- No record text is copied into the pointer.

**Writes**
- `record` writes the audit first, then the pointer, each as a PutItem with `attribute_not_exists(sessionId)` under the shared bounded retries.
- The pointer's key sizes and item size are checked before anything is written; an oversize pointer refuses the whole record.
- An identical retry is Unchanged.
- A different pointer already under the key returns Conflict, and the stored pointer is kept.
- If the pointer write fails, `record` returns `Left`. A retried `record` sees the audit as Unchanged and creates the missing pointer.

**Reads**
- `getByQueryId` reads the pointer partition (at most 2 items, enough to detect a second session).
  - No pointer: None.
  - Two sessions: `AmbiguousQuery`.
  - One session: GetItem of the audit, which must exist, decode exactly as `get` does, and match the pointer's `auditContentSha256`. Anything else is `Store(Malformed)`.
- `get` and `list` refuse a `query#` key before any store call, so a pointer is never returned as an audit. `InMemoryQueryAudits.recorded` also leaves pointers out.

### IAM and Terraform implications
- None. The runtime role's existing PutItem, GetItem and Query on the QueryAudit table cover both the pointer write and the lookup.
- Residual risk, the same as the one already accepted in Phase 9: IAM cannot force a PutItem to be conditional, so a pointer could be overwritten. The integrity checks on read catch it, and point-in-time recovery is the recovery path.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 10 Chunk C unblock: read the QueryAudit by query ID
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\QueryAuditLookupSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\QueryAuditPort.scala (QueryAuditLookupPort, AuditLookupError)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\QueryAuditTable.scala (pointer write in record, getByQueryId, shared pointer codec, in-memory port)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\Tables.scala (access pattern U3, QueryAuditPointer layout)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\AuditFixtures.scala (AuditEnv.audits and AuditEnv.pointers)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\QueryAuditTableSpec.scala (reads audit items only; the lost-response call sequence now includes the pointer PutItem)
  C:\Users\majee\scholarchain-cloud\modules\storage\docs\serving-tables.md (U3 section)
COMMANDS RUN:
  sbt -batch storage/compile (success)
  sbt -batch storage/scalafmt storage/Test/scalafmt + testOnly QueryAuditLookupSpec, QueryAuditTableSpec, InMemoryQueryAuditsSpec (27 passed)
  sbt -batch check (exit 0; "all check steps passed")
  A shell command that also listed .claude/.last-test-run was blocked by the guard-dangerous hook (TEST-MARKER-FORGERY). Nothing in it ran, and I did not retry the marker part.
TEST RESULTS: sbt check: 753, 753, 83, 256 (1 canceled), 171, 420 (storage), 108 (27 canceled), 35 (102 canceled), 0 (34 Spark fixture tests canceled on Windows by design), 317 (contracts); 0 failed. QueryAuditLookupSpec covers found, not found, idempotent retry, an interrupted record later completed, conflict, pointer never returned by get, list or recorded, malformed ID, store failure (permanent, and transient after the retry budget), ambiguity across two sessions, integrity (tampered pointer, pointer to a missing audit, hash mismatch), and the in-memory port agreeing with the table.
VALIDATION RESULTS: Checked the QueryAudit Terraform and IAM (read-only) and Phase 9 decisions 7 and 11: no LeadingKeys or attribute conditions, and the existing actions are enough. No positional QueryAudit reads exist in tests/**.
ASSUMPTIONS: Query IDs are unique across sessions; a duplicate is reported as AmbiguousQuery, never resolved by guessing. The 2-pointer read is a fixed one-versus-more-than-one check, not a configurable bound.
RISKS: Audits recorded before this change have no pointer until they are recorded again, so getByQueryId returns None for them. Pointers can be overwritten by an unconditional PutItem (the accepted decision-11 risk); read-side integrity checks detect it. aws-docs MCP was unavailable, so no service limit was re-verified; none is newly relied on.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer reviews schema and failure handling for Chunk B (graph exploration, evidence pointers) and Chunk C (query pointers).
```

---

## 8. service-engineer, Chunk C rerun (explain)

`GET /v1/explain/{queryId}` is done, and `sbt check` passed (exit 0) after my last source change. I saw `all check steps passed; updated .claude/.last-test-run`. Nothing outside `modules/services/**` changed, nothing is committed, and no review was started.

**Results**
- Services module: 92 tests, 0 failed. That is 16 ingestion tests plus 76 API tests; 9 of the API tests are new explain tests.
- Whole `sbt check`: 3069 tests reported, 2905 succeeded, 0 failed, 0 errors, 164 canceled. The canceled tests are in other modules, the same set as before. Tests tagged RequiresAws are excluded by design.

**Chunk A bug fixed on the way.** The first `sbt check` this round failed one Chunk A test: a sync query could return 504 while its job still showed RUNNING. The sync wait sometimes wakes a moment before the deadline (clock rounding), and then nothing expired the job. `QueryService` now expires the job itself when a sync wait ends unfinished. If the job finished in that same moment, its answer is returned instead. Either way the response and the job state now agree. The existing timeout test covers this; after the fix it passed three runs in a row, and the full gate passed.

**Route added**

| Method | Path | Auth | Delegates to | Guard dependencies |
|---|---|---|---|---|
| GET | `/v1/explain/{queryId}` | API key | `ExplainService.explain` | `query-audit-lookup` (storage `QueryAuditLookupPort.getByQueryId`), then `evidence-bundle-store` for the scores |

- The response is `explain-v1`, built only from the stored `QueryAudit` and its bundle:
  - `plan`, the core QueryPlan, or null with `plannerRefusal`
  - `stagesExecuted`, each stage with its milliseconds, plus `stageVersions`
  - `promptVersions` and `promptTemplateHashes`
  - `modelVersions`
  - `evidenceBundleId`, `evidenceIds` and `citedEvidenceIds`
  - `scores`: each evidence item's stored `score`, as you decided (no breakdown)
  - `scoresAvailable`: false when the audit names a bundle that was never stored
  - `counters`: latency, tokens per stage, and evidence, cited and claim counts
  - `verification`: overall status, per-claim status and codes with text hashes, and the abstention
  - `answerSha256`, `recordedAt` and `auditContentSha256`
  - `provenance` and `links.self`
- The test checks the exact top-level field set. It confirms no field anywhere is named reasoning, thought, prompt, output, completion, text or summary. The body contains no claim text, answer summary, untrusted retrieved text or API key.
- A bundle is accepted only if its query ID, bundle ID and item set match the audit; otherwise the response is 502.

**Status-code additions**

| Status | Code | When |
|---|---|---|
| 404 | QUERY_NOT_FOUND | malformed ID (no lookup call, same rule as JOB_NOT_FOUND), the port's InvalidQueryId, or no audit recorded (including audits recorded before the pointer change) |
| 409 | QUERY_AMBIGUOUS | storage returned AmbiguousQuery |
| 503 / 502 | existing codes | transient store failure or retries exhausted / non-retryable or malformed audit, or a bundle that doesn't match |

The other session IDs are not returned in the 409. I chose 409 rather than 502 because the store answered correctly: the conflict is in the state of what the ID names, and no retry by the client can fix it. As a 409 it also never counts as a dependency failure, so repeated requests for one bad key cannot trip Chunk D's circuit breaker.

**Config keys:** none new. The query-ID bound reuses `scholarchain.api.ids.max-job-id-chars`, because query IDs are job IDs.

**Dependency-graph additions**
- `ExplainService` reads storage's `QueryAuditLookupPort` (guard `query-audit-lookup`) and the new `StoredBundles` port (guard `evidence-bundle-store`).
- `StoredBundles` is implemented by the existing `EvidenceBundleAnswers` over `EvidenceBundleTable.get`.
- `ApiPorts` gained `bundles` and `audits`.
- `/readyz` gained a fifth probe, `query-audit-lookup`, which reads a sentinel query ID and counts a miss as UP.
- `/metrics` now counts the explain route template.
- No new modules or libraries.

**Tests added (ExplainApiSpec, 9)**
- Explain found after a real query through the API: every field asserted, plus the no-leak checks.
- An abstained query: plan present, no bundle, abstention reported.
- An audit whose bundle was never stored gives `scoresAvailable: false`; a bundle with the wrong items or from another query gives 502.
- Not found: an unknown ID, malformed IDs (no lookup call), and the port's InvalidQueryId.
- Unauthorized: no lookup call when the key is missing or wrong.
- Ambiguous query: 409 with no session IDs in the body.
- Store transient gives 503 with no store message; malformed gives 502.
- The audit-lookup probe failing makes readyz 503 while healthz stays 200.
- Explain traffic appears in the metrics.
- Also changed: `ContractExamplesSpec` checks the new `explain.json` against a live response, and `OpsApiSpec` now expects the fifth probe.

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk C rerun: GET /v1/explain/{queryId}.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\explain\ExplainService.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\AuditFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ExplainApiSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\explain.json
FILES MODIFIED (all within the uncommitted Phase 10 files under modules/services):
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala (ports, explain service and route, readiness probe, metrics template)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiError.scala (QUERY_NOT_FOUND, QUERY_AMBIGUOUS)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiModels.scala (explain path)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\StoredAnswers.scala (StoredBundles)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala (query-audit-lookup probe)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\routes\Routes.scala (ExplainRoutes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryService.scala (sync timeout race fix)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\{ApiTestSupport,GraphApiSpec,OpsApiSpec,ContractExamplesSpec}.scala
COMMANDS RUN:
  sbt -batch services/scalafmtAll + testOnly api.* (test compile error: Set type in a test helper, fixed)
  sbt -batch testOnly api.* (75 passed, 1 failed: the mismatch test's substitute bundle held the same item; fixture fixed and a bundle ID/query check added)
  sbt -batch scalafmtAll + 2x testOnly api.* (76/76 each)
  sbt -batch check (exit 1: Chunk A sync-timeout race, fixed in QueryService)
  sbt -batch scalafmtAll + 3x testOnly api.* (76/76 each)
  sbt -batch check (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 92 passed, 0 failed (76 API, 9 new). Whole sbt check: 3069 reported, 2905 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed (format, buildPolicyCheck, compile, all tests, markTestRun). explain.json matches the structure of a live response.
ASSUMPTIONS:
  1. The session ID is returned in the explain body, because it is part of the audit's key and provenance. The other sessions of an ambiguous query are not returned.
  2. The plan is returned whole, including the user's question and extracted names (untrusted user text, data only), because the spec requires the QueryPlan.
  3. A bundle that is not stored is reported as `scoresAvailable: false` rather than as an error, because the audit is still valid without it.
RISKS:
  1. Audits recorded before the storage pointer change return 404, as storage-engineer documented.
  2. Readiness now runs five probes per call, on a pool of five threads.
  3. Retries and circuit breakers are still DownstreamGuard.direct until Chunk D.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Chunk D (cross-cutting retries and circuit breakers, the full required test list, the query-to-evidence lifecycle), then code-reviewer APPROVE.
```

---

## 9. service-engineer, Chunk D

Chunk D is done, and with it all of Phase 10. `sbt check` passed (exit 0) after my last source change; I saw `all check steps passed; updated .claude/.last-test-run`.
- All my changes are under `modules/services/**`. The storage and `tests/` changes in the working tree are storage-engineer's and test-engineer's from earlier chunks.
- Nothing is committed and no review was started.
- The lifecycle test drives the real rag `CollaborationAnswerPipeline` using only main-scope classes, so no build change and no rag test fixtures were needed.

**Results**
- Services module: 123 tests, 0 failed. That is 16 ingestion tests plus 107 API tests; 31 of the API tests are new in this chunk. The API suites passed three runs in a row.
- Whole `sbt check`: 3100 tests reported, 2936 succeeded, 0 failed, 0 errors, 164 canceled. The canceled tests are in other modules, the same set as all phase. Tests tagged RequiresAws are excluded by design.

**What Chunk D added**
- **Resilient guard.** `DownstreamGuard.direct` is replaced in production by `ResilientGuard`, built by `ApiApplication.build` from configuration. For each of the five dependencies it applies an attempt timeout, bounded retries with backoff, and a circuit breaker.
- **Circuit breaker states.** Closed, open and half-open; fail-fast 503 CIRCUIT_OPEN with Retry-After; `/readyz` reports open circuits.
- **Workflow admission.** An open workflow circuit refuses new queries before any job is created.
- **Real-pipeline lifecycle tests.** POST sync and async, then the cited evidence, then explain.
- **Required-test suite.** One test per spec item, under the spec's own names.
- **Cross-route audit tests:**
  - every `/v1` route requires the API key;
  - request and trace IDs are present on every error class, 400 through 504;
  - a handler exception gives 500 with no detail leaked;
  - a log-capture test over mixed traffic.
- **Contract examples.** Added `health.json` and `readiness.json`, plus a check that every JSON response type has an example.

**Route table (final)**

| Method | Path | Auth | Handler → service → port | Guard dependency |
|---|---|---|---|---|
| POST | `/v1/query` | API key | QueryRoutes → QueryService → JobRunner → rag `CollaborationAnswerPipeline` | graph-rag-workflow |
| GET | `/v1/jobs/{jobId}` | API key | JobRoutes → JobService (job registry) | — |
| GET | `/v1/jobs/{jobId}/result` | API key | JobRoutes → JobService → EvidenceBundleTable | evidence-bundle-store |
| GET | `/v1/evidence/{evidenceId}` | API key | EvidenceRoutes → EvidenceService → EvidenceLookupPort | evidence-lookup |
| GET | `/v1/graph/nodes/{nodeId}` | API key | GraphRoutes → GraphService → GraphExplorationPort.node | graph-exploration |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | API key | GraphRoutes → GraphService → GraphExplorationPort.neighbors (cursor paging) | graph-exploration |
| GET | `/v1/explain/{queryId}` | API key | ExplainRoutes → ExplainService → QueryAuditLookupPort, then the bundle read | query-audit-lookup, evidence-bundle-store |
| GET | `/healthz` | none | liveness, no downstream call | — |
| GET | `/readyz` | none | ReadinessService: 5 direct probes, open circuits, executor saturation | — |
| GET | `/metrics` | `metrics.require-api-key` | only routed when `metrics.enabled`; otherwise 404 like an unknown route | — |

**Status-code mapping (final)**

| Status | Codes |
|---|---|
| 200 | OK; READY on `/readyz` |
| 202 | async query accepted, with `Location` |
| 400 | INVALID_JSON, INVALID_REQUEST, INVALID_HEADER, INVALID_CURSOR |
| 401 | UNAUTHORIZED, with `WWW-Authenticate` |
| 403 | FORBIDDEN (defined, not used with a single API key) |
| 404 | NOT_FOUND, JOB_NOT_FOUND, EVIDENCE_NOT_FOUND, NODE_NOT_FOUND, QUERY_NOT_FOUND |
| 405 | METHOD_NOT_ALLOWED, with `Allow` |
| 409 | IDEMPOTENCY_KEY_REUSED, IDEMPOTENCY_REPLAY_UNAVAILABLE, JOB_NOT_FINISHED, JOB_FAILED, QUERY_AMBIGUOUS |
| 413 | PAYLOAD_TOO_LARGE |
| 415 | UNSUPPORTED_MEDIA_TYPE |
| 422 | UNSUPPORTED_CONSTRAINT, UNSUPPORTED_NODE_TYPE, NEIGHBORHOOD_TOO_LARGE |
| 429 | CAPACITY_EXCEEDED, with `Retry-After` |
| 500 | INTERNAL |
| 502 | DOWNSTREAM_FAILURE |
| 503 | DOWNSTREAM_UNAVAILABLE; CIRCUIT_OPEN (new), with `Retry-After`; NOT_READY body on `/readyz` |
| 504 | TIMEOUT |

Every error uses the `api-error-v1` body with `code`, `status`, `message`, `requestId`, `traceId`, optional `jobId`, and `details`.

**Timeout policy (final)**

*Request deadlines*
- Sync query: `query.sync-timeout-millis` (5 s in tests). Async job: `query.async-timeout-millis`.
- A request's `constraints.timeoutMillis` may only lower its deadline.
- At the deadline the job becomes FAILED with TIMEOUT. A queued run never starts; a running one is not interrupted, and its late result is discarded.
- A sync request returns 504 with the job ID, and the job state always agrees with the response (the Chunk C fix).
- Graph requests: `graph.max-timeout-millis`, or a lower `timeoutMillis` from the request.
- Readiness probes: `ops.readiness-timeout-millis`.

*Per-dependency settings* (`scholarchain.api.resilience.<dependency>`, every number required, example values shown)

| Dependency | max-attempts | backoff base / max (ms) | call-budget (ms) | attempt-timeout (ms) | max-concurrent | failure-threshold | open (ms) | half-open calls |
|---|---|---|---|---|---|---|---|---|
| graph-rag-workflow | 1 (enforced at load) | 0 / 0 | 120000 | inline (job deadline) | query executor | 5 | 30000 | 1 |
| evidence-bundle-store | 3 | 50 / 400 | 2000 | 1000 | 16 | 5 | 10000 | 1 |
| evidence-lookup | 3 | 50 / 400 | 2000 | 1000 | 16 | 5 | 10000 | 1 |
| graph-exploration | 2 | 100 / 400 | 3000, also capped by the request timeout | 3000 | 8 | 5 | 10000 | 1 |
| query-audit-lookup | 3 | 50 / 400 | 2000 | 1000 | 8 | 5 | 10000 | 1 |

*What the guard does on each call*
- The breaker is checked first; an open circuit fails fast.
- Each attempt runs on that dependency's own thread pool. A full pool is refused at once as BUSY; that is not retried and not counted against the breaker.
- Each attempt is limited to the smaller of `attempt-timeout-millis` and the remaining budget.
- Only plain `Transient` store failures are retried. Never retried:
  - `Failed`, `TimedOut`, `CircuitOpen`;
  - storage's `RetriesExhausted`;
  - 4xx-class refusals, which travel inside a successful result;
  - the workflow, because a start is not idempotent: it calls the models and writes the write-once audit for its query ID.
- Backoff is full jitter up to `min(max, base × 2^(n-1))`. A retry starts only if elapsed time, plus the backoff, plus one more attempt as long as the last still fits within `min(call-budget-millis, the caller's remaining request deadline)`.
- Graph attempts pass the port only the time left in the request.

*How the two retry layers compose*
- Storage's own retrier (for example EvidenceLookup's three attempts) works inside one guard attempt.
- Its `RetriesExhausted` is never retried again, so the attempts never multiply. Tested: one evidence call makes exactly 3 store calls, not 9.
- Reads with no storage retrier, such as the stored-answer GetItem, are retried by the guard; tested at exactly 3.
- The total wall time is bounded by the budget plus at most one attempt timeout, and that timeout is itself capped by the remaining budget.
- In deployment, storage also enforces its own deadlines: ReadDeadline pools for graph and evidence, and the SDK `apiCallTimeout` on the DynamoDB runtime client.

**Dependency graph (final)**

*Modules:* services depends on core, rag and storage only. No build change, no new library. HTTP uses the JDK's built-in `com.sun.net.httpserver`; JSON uses uPickle.

*Inside services:*
- Routes (HTTP only) call QueryService, JobService, EvidenceService, GraphService, ExplainService and the ops routes.
- QueryService uses QueryRequestParser, the job and idempotency registries, JobRunner (bounded executor and deadlines), and the guard's open-circuit check.
- JobRunner calls the QueryWorkflow port, implemented by `PipelineQueryWorkflow` over rag's `CollaborationAnswerPipeline`.
- JobService and ExplainService read `StoredAnswers` / `StoredBundles`, both over storage's `EvidenceBundleTable`.
- EvidenceService calls storage `EvidenceLookupPort`; GraphService calls `GraphExplorationPort`; ExplainService also calls `QueryAuditLookupPort`.
- Every downstream call goes through `ResilientGuard`, wrapped by `MeteredGuard` when metrics are enabled.
- ReadinessService probes the five ports directly, plus the guard's open circuits and JobRunner saturation.
- ApiMetrics is fed by the router's request observer and by `MeteredGuard`.

**Authentication method**
- A single API key in the configured header (`X-Api-Key`), on every `/v1` route.
- The config holds only the environment-variable name (`SCHOLARCHAIN_API_KEY`); ECS fills the variable from Secrets Manager by ARN.
- The key is kept only as a SHA-256 digest and compared with `MessageDigest.isEqual`, so the check takes the same time whatever key is sent.
- Missing, wrong or repeated keys all get 401 with a challenge.
- `/healthz` and `/readyz` are open. `/metrics` needs the key when `require-api-key = true`, which is the example default, and metrics are disabled by default until the Phase 14 deployment model decides.

**Required tests → test names**

| Required test | Where it is tested |
|---|---|
| successful synchronous query | RequiredBehaviorSpec "successful synchronous query" (real pipeline); also QueryApiSpec "a synchronous query returns 200 with the verified, evidence-backed answer" |
| asynchronous query path | RequiredBehaviorSpec "asynchronous query path" (real pipeline); QueryApiSpec "an asynchronous query: 202 job reference, job status through RUNNING to SUCCEEDED, result" |
| invalid JSON | RequiredBehaviorSpec "invalid JSON"; QueryApiSpec "invalid JSON is 400 INVALID_JSON with the trace ID, and the workflow is not run" |
| unsupported query constraint | RequiredBehaviorSpec "unsupported query constraint"; QueryApiSpec "an unsupported query constraint is 422 UNSUPPORTED_CONSTRAINT and is never ignored" |
| missing evidence | RequiredBehaviorSpec "missing evidence"; EvidenceApiSpec "missing evidence is 404 EVIDENCE_NOT_FOUND; a malformed ID is 404 without a store call" |
| idempotent repeated request | RequiredBehaviorSpec "idempotent repeated request" (real pipeline); QueryApiSpec idempotency tests (4) |
| timeout and downstream failure | RequiredBehaviorSpec "timeout and downstream failure"; ResilienceSpec, 11 tests whose names start "timeout and downstream failure:" (bounded retries, non-retryable cases, budget, attempt timeout, busy pool, breaker open, half-open and recovery, half-open trial limit, open circuit 503 with Retry-After plus readiness plus half-open recovery through the API, workflow circuit, storage composition); QueryApiSpec timeout and workflow-failure tests |
| unauthorized request | RequiredBehaviorSpec "unauthorized request"; QueryApiSpec 401 tests; HttpBehaviorSpec "every business route is versioned under /v1 and needs the API key; only ops routes are open" |
| health and readiness distinction | RequiredBehaviorSpec "health and readiness distinction"; OpsApiSpec "a down dependency makes readyz 503 while healthz stays 200" |
| full query-to-evidence lifecycle with fakes | LifecycleSpec "full query-to-evidence lifecycle with fakes: synchronous query, evidence, explain" and "...: asynchronous query, job, result, evidence"; RequiredBehaviorSpec "full query-to-evidence lifecycle with fakes" |

**Spec gate checklist**

| Gate | Result | Evidence |
|---|---|---|
| Routes do not embed retrieval algorithms | PASS | RequiredBehaviorSpec "routes and services embed no retrieval or graph algorithm" scans every services API source file for collaboration, vector, LLM and Cypher ports, traversal reads, and queues, and checks `Routes.scala` imports no storage or rag. Every traversal is storage's `GraphExplorationPort`; all reasoning is rag's pipeline. |
| Error responses include trace IDs | PASS | HttpBehaviorSpec "every response and every error class carries the request and trace IDs" covers 400, 401, 404, 405, 409, 413, 415, 422, 429, 502, 503 and 504, plus the 500 test and the CIRCUIT_OPEN test in ResilienceSpec. |
| Health checks do not expose secrets | PASS | OpsApiSpec checks the health and readiness bodies for the key, key variable, header, host, table names, store messages and run ID. HttpBehaviorSpec's log-capture test shows no key, wrong key, request body, question text, idempotency key, header name or store or exception message in logs at DEBUG over mixed traffic. |
| Request and response examples match contract tests | PASS | ContractExamplesSpec (5 tests): 12 example files, the request examples accepted live, each response example's field structure equal to a live response, and every response schema has an example. |
| An end-to-end API test reaches an evidence-backed answer with bounded fixtures | PASS | LifecycleSpec (2 tests): the real `CollaborationAnswerPipeline` with rag's `FakePlannerModel` and `FakeAnswerModel`, storage's in-memory reads and audits, and a 5-researcher, 4-edge fixture. The answer is VERIFIED with "DISTINCT_COAUTHOR_COUNT 4"; every cited evidence ID resolves through `/v1/evidence` to the stored bundle with provenance; `/v1/explain` matches the bundle, scores and answer hash. |

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 10, Chunk D of 4: cross-cutting HTTP behavior on every route, plus the full required test list.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\resilience\ResilientGuard.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\LifecycleFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\LifecycleSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ResilienceSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\HttpBehaviorSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\RequiredBehaviorSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\{health,readiness}.json
FILES MODIFIED (all within the uncommitted Phase 10 files under modules/services):
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\Downstream.scala (retryable, CircuitOpen, budget-aware guard trait, openFor)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiError.scala (CIRCUIT_OPEN)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala (resilience section)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala (ResilientGuard by default, policy check, guard closed on shutdown)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryService.scala (open-circuit admission)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobRunner.scala (job deadline passed to the guard)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\graph\GraphService.scala (request deadline passed to the guard; remaining time per attempt)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\{ApiMetrics,Readiness}.scala (circuit_open / CIRCUIT_OPEN outcomes)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf (resilience keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\{ApiTestSupport,GraphApiSpec,OpsApiSpec,ContractExamplesSpec}.scala
COMMANDS RUN:
  sbt -batch testOnly LifecycleSpec (compile errors: name clashes and a missing import, fixed; then 2/2 passed)
  sbt -batch services/Test/compile (one unused-import warning, fixed)
  sbt -batch testOnly api.* (78/78 on the resilient guard)
  sbt -batch testOnly ResilienceSpec (12/12); testOnly HttpBehaviorSpec (4/4)
  sbt -batch services/scalafmtAll + 3x testOnly api.* (107/107 each)
  sbt -batch check (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 123 passed, 0 failed (107 API, 31 new in Chunk D). Whole sbt check: 3100 reported, 2936 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed (format, buildPolicyCheck, compile, all tests, markTestRun). All five spec gate items PASS with test evidence (table above).
ASSUMPTIONS:
  1. The breaker counts every failed attempt (unavailable, failed including malformed data, timed out); caller-side 4xx refusals and BUSY refusals do not count.
  2. Readiness probes bypass the guard, so probe traffic cannot trip a circuit; open circuits are reported from the guard.
  3. An open workflow circuit also refuses an idempotent replay of a finished job; the client retries after Retry-After.
  4. The lifecycle fixture copies rag's agent configuration schema (configuration values only, not rag code), with my own values.
RISKS:
  1. Job state, idempotency records, breakers and metrics are per task and in memory; multi-task deployments need sticky routing or durable stores. Carried since Chunk A.
  2. An abandoned attempt (attempt timeout, or a timed-out job) keeps running in the background until storage's own deadline; nothing interrupts it mid-write, by design.
  3. When the HTTP handler pool and its queue are both full, the JDK server drops the connection without a response, so no IDs can be returned.
  4. There is still no runtime main that wires live AWS adapters and a production LLM port; a bounded live run is deferred to Phase 12+ as decided.
MANUAL ACTION REQUIRED: none. A deployment must set scholarchain.api.server.host/port and graph.default-window, and inject SCHOLARCHAIN_API_KEY from Secrets Manager (infra-engineer).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the Phase 10 services diff (APPROVE required), then the human gate.
```
