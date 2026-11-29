# ScholarChain HTTP API route reference

Owner: `documentation-engineer` (work order WO-17-DOC-A, phase 17 stage 2). Written on 2026-11-29
from the source and tests in `modules/services` at commit `063eb5b`.

This file is the route reference for deliverable D11/D17. The repository has no separate OpenAPI
document. The wire contracts are the Scala models cited below and the reference examples under
[`modules/services/src/test/resources/scholarchain/services/api/examples/`](../modules/services/src/test/resources/scholarchain/services/api/examples/).
`ContractExamplesSpec` checks those examples against live responses
([`ContractExamplesSpec.scala`](../modules/services/src/test/scala/scholarchain/services/api/ContractExamplesSpec.scala)).

**Deployment status.** The course environment has never served this API. `api_service_enabled = false`
([`infra/terraform/environments/course/course.tfvars:59`](../infra/terraform/environments/course/course.tfvars)),
and the smoke tests of 2026-11-19 logged "api service not enabled; HTTP checks skipped" (see the
README section "Deployment and smoke test"). Every JSON body in this file is a **contract example
from the test resources**. None of them comes from a deployed run, and their IDs and values are
placeholders (for example `q-1`, `aaaa...`).

Every citation is `path:line` and was taken from the source at `063eb5b`.

## 1. Routes

| Method | Path | Auth | Success | Handler | Service |
|---|---|---|---|---|---|
| POST | `/v1/query` | API key | 200 `query-response-v1` (SYNC), 202 `job-reference-v1` (ASYNC) | `routes/Routes.scala:33-56` | `query/QueryService.scala:50-251` |
| GET | `/v1/jobs/{jobId}` | API key | 200 `job-status-v1` | `routes/Routes.scala:98-105` | `jobs/JobService.scala:41` |
| GET | `/v1/jobs/{jobId}/result` | API key | 200 `query-response-v1` | `routes/Routes.scala:106-111` | `jobs/JobService.scala:43-82` |
| GET | `/v1/evidence/{evidenceId}` | API key | 200 `evidence-v1` | `routes/Routes.scala:59-77` | `evidence/EvidenceService.scala:7-27` |
| GET | `/v1/graph/nodes/{nodeId}` | API key | 200 `graph-node-v1` | `routes/Routes.scala:80-87` | `graph/GraphService.scala:164-175` |
| GET | `/v1/graph/nodes/{nodeId}/neighbors` | API key | 200 `graph-neighbors-v1` | `routes/Routes.scala:88-93` | `graph/GraphService.scala:177-209` |
| GET | `/v1/explain/{queryId}` | API key | 200 `explain-v1` | `routes/Routes.scala:162-180` | `explain/ExplainService.scala:52-96` |
| GET | `/healthz` | none | 200 `health-v1` | `routes/Routes.scala:134-140` | `ops/Readiness.scala:159-164` |
| GET | `/readyz` | none | 200 READY or 503 NOT_READY, `readiness-v2` | `routes/Routes.scala:141-149` | `ops/Readiness.scala:166-234` |
| GET | `/metrics` | API key when `metrics.require-api-key` | 200 Prometheus text | `routes/Routes.scala:150-158` | `ops/ApiMetrics.scala:11-49` |

Paths are relative to `modules/services/src/main/scala/scholarchain/services/api/`. The path
constants are in `ApiModels.scala:37-54`. All business routes are versioned under `/v1`
(`ApiModels.scala:38`).

`/metrics` is routed only when `metrics.enabled` is true. The example configuration and the
packaged configuration both set it to false (`modules/services/src/main/resources/scholarchain/services/api-example.conf:107-110`,
`modules/services/src/universal/conf/scholarchain.conf:108`), so in both `/metrics` returns 404
exactly like an unknown path (`routes/Routes.scala:122-123`).

## 2. Request pipeline (every route)

The router handles each request in this order (`http/Router.scala:40-55`, code at 68-129):

1. Request and trace IDs are assigned (`http/Messages.scala:158-185`).
2. The route is looked up by path. A path with no route is 404 `NOT_FOUND`. A path that exists
   only for other methods is 405 `METHOD_NOT_ALLOWED` with an `Allow` header
   (`http/Router.scala:91-101`, `http/Messages.scala:126`). For any path under `/v1`,
   authentication is checked first, so an unauthenticated caller cannot discover which routes exist
   (`http/Router.scala:73-76`).
3. API-key authentication runs for authenticated routes (`http/ApiKeyAuth.scala:16-28`).
4. The body bound is applied. A body longer than `server.max-request-bytes` is 413
   `PAYLOAD_TOO_LARGE` (`http/Router.scala:81-87`). The example value is 16384 bytes
   (`api-example.conf:22`).
5. The handler runs. An exception is 500 `INTERNAL`. Its class name is logged with the trace ID,
   and its message is never logged (`http/Router.scala:110-116`).

Every response carries `X-Request-Id`, `X-Trace-Id`, `Cache-Control: no-store`, and
`X-Content-Type-Options: nosniff` (`http/Router.scala:117-121`). The access log has one line per
request with method, route template, status, latency, and the two IDs. Headers, bodies, and keys are
never logged (`http/Router.scala:122-126`).

### 2.1 Trace and request IDs

- `X-Request-Id`: a caller value is kept when it matches `[A-Za-z0-9][A-Za-z0-9._:-]*` and is at
  most `ids.max-request-id-chars` long (128 in the example). Otherwise a `req-<UUID>` is generated
  (`http/Messages.scala:169-176`, `http/Messages.scala:146`, `api-example.conf:36`).
- `X-Trace-Id`: the trace-id field of a valid W3C `traceparent` header (32 lower-case hex digits,
  not all zero, version not `ff`). Otherwise 128 random bits as 32 hex digits
  (`http/Messages.scala:170`, `http/Messages.scala:177-182`, `http/Messages.scala:147-152`).
- Both IDs also appear in every error body (`ApiModels.scala:165-175`).

### 2.2 Authentication

- The method is an API key in the header named by `auth.header`, which is `X-Api-Key` in both
  configurations (`api-example.conf:30`, `universal/conf/scholarchain.conf:66`).
- The key value is not in any configuration file. `auth.key-env-var` names the environment variable
  `SCHOLARCHAIN_API_KEY`, which the ECS task definition fills from AWS Secrets Manager by ARN
  (`api-example.conf:9-11`, `api-example.conf:31`). A configured key shorter than
  `auth.min-key-chars` (32) refuses the start (`api-example.conf:32`).
- The presented value is hashed with SHA-256 and compared with `MessageDigest.isEqual`, so the
  comparison takes the same time for every pair of equal-length digests
  (`http/ApiKeyAuth.scala:7-24`).
- A missing, repeated, or wrong key is 401 `UNAUTHORIZED` with
  `WWW-Authenticate: ApiKey header="X-Api-Key"` (`http/ApiKeyAuth.scala:13-28`,
  `http/Router.scala:107`).
- `403 FORBIDDEN` is defined in the error model (`ApiError.scala:36-37`), but no route returns it.
  There is one API key and no per-caller permission model.

## 3. Error model (`api-error-v1`)

Every error response has this envelope (`ApiModels.scala:165-199`, built in
`http/Messages.scala:122-127`):

```json
{
  "error": {
    "schemaVersion": "api-error-v1",
    "code": "UNSUPPORTED_CONSTRAINT",
    "status": 422,
    "message": "the request asks for a query constraint the API does not support",
    "requestId": "req-1",
    "traceId": "00000000000000000000000000000001",
    "jobId": null,
    "details": [
      { "field": "$.constraints.maxPathDepth", "issue": "not a supported constraint (supported: timeoutMillis)" }
    ]
  }
}
```

The body above is the contract example
[`examples/error.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/error.json),
not a run. `message` is a fixed, caller-safe sentence. It never holds secrets, stack traces, store
messages, or model output (`ApiError.scala:160-164`). `Retry-After` is set when the error carries
`retryAfterSeconds` (`http/Messages.scala:125`).

Each code maps to exactly one HTTP status (`ApiError.scala:16-152`):

| Status | Codes | Typical cause |
|---|---|---|
| 400 | `INVALID_JSON`, `INVALID_REQUEST`, `INVALID_HEADER`, `INVALID_CURSOR` | body is not UTF-8 JSON; schema violation; malformed or repeated `Idempotency-Key`; bad neighbor cursor |
| 401 | `UNAUTHORIZED` | missing, repeated, or wrong API key |
| 403 | `FORBIDDEN` | defined, never returned (section 2.2) |
| 404 | `NOT_FOUND`, `JOB_NOT_FOUND`, `EVIDENCE_NOT_FOUND`, `NODE_NOT_FOUND`, `QUERY_NOT_FOUND` | unknown path or ID; a malformed ID is treated as unknown |
| 405 | `METHOD_NOT_ALLOWED` | path exists for other methods (with `Allow`) |
| 409 | `IDEMPOTENCY_KEY_REUSED`, `IDEMPOTENCY_REPLAY_UNAVAILABLE`, `JOB_NOT_FINISHED`, `JOB_FAILED`, `QUERY_AMBIGUOUS` | idempotency conflict or incompatible job or audit state |
| 413 | `PAYLOAD_TOO_LARGE` | body above `server.max-request-bytes` |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | `POST /v1/query` without `application/json` |
| 422 | `UNSUPPORTED_CONSTRAINT`, `UNSUPPORTED_NODE_TYPE`, `NEIGHBORHOOD_TOO_LARGE` | valid JSON or parameters outside the supported set or bounds |
| 429 | `CAPACITY_EXCEEDED` | executor or registry full, with `Retry-After` (`query/QueryService.scala:187-192`) |
| 500 | `INTERNAL` | unexpected failure, reported with its trace ID |
| 502 | `DOWNSTREAM_FAILURE` | non-retryable store error or malformed stored data (`Downstream.scala:37-40`) |
| 503 | `DOWNSTREAM_UNAVAILABLE`, `CIRCUIT_OPEN` | transient failure or open circuit, `CIRCUIT_OPEN` with `Retry-After` (`Downstream.scala:26-58`) |
| 504 | `TIMEOUT` | deadline reached (`Downstream.scala:42-46`, `query/QueryService.scala:245-247`) |

## 4. `POST /v1/query`

Route: `routes/Routes.scala:27-56`. Parser: `query/QueryRequestParser.scala:58-199`. Service:
`query/QueryService.scala:24-251`.

### 4.1 Request (`query-request-v1`)

`Content-Type` must be `application/json` (parameters allowed, case-insensitive), otherwise 415
(`routes/Routes.scala:17-22`, `routes/Routes.scala:40-41`). The accepted fields are exactly
`question`, `mode`, `sessionId`, and `constraints` (`query/QueryRequestParser.scala:203`).

| Field | Type | Rule | Source |
|---|---|---|---|
| `question` | string, required | not blank, at most `query.max-question-chars` code points (600), well-formed Unicode | `QueryRequestParser.scala:109-120`, `api-example.conf:43` |
| `mode` | `"SYNC"` or `"ASYNC"`, optional | default `query.default-mode` (`SYNC`) | `QueryRequestParser.scala:121-134`, `api-example.conf:44` |
| `sessionId` | token, optional | `[A-Za-z0-9][A-Za-z0-9._:-]*`, at most 128 characters; a new `s-<UUID>` is generated when absent | `QueryRequestParser.scala:135-148`, `query/QueryService.scala:134` |
| `constraints.timeoutMillis` | integer, optional | 1 to the mode's timeout (SYNC 25000, ASYNC 120000) | `QueryRequestParser.scala:149-174`, `api-example.conf:45-46` |

`timeoutMillis` is the only supported constraint (`QueryRequestParser.scala:204`). Any other key
in `constraints` is 422 `UNSUPPORTED_CONSTRAINT`. An unknown top-level field is 400
`INVALID_REQUEST`. Graph depth, result counts, and evidence limits are not request parameters.
They come only from configuration and the allowlisted query plan, and asking for them is refused,
never silently ignored (`QueryRequestParser.scala:70-77`).

**Difference from the course specification.** `docs/course/spec.md` lines 2392-2424 show a request
with `constraints.yearFrom`, `topics`, an `analysis` block, a `retrieval` block (`graphLimit`,
`vectorLimit`, `maxPathDepth`), and an `output` block. The implementation does not accept those
fields. Time windows, topics, and ranking metrics are extracted from `question` by the query
planner, and the limits come from configuration. The specification allows different endpoint
shapes when the contract is internally consistent (spec line 2390).

Contract examples (not runs):
[`query-request-sync.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/query-request-sync.json)

```json
{
  "question": "Who are the coauthors of \"Hub Researcher\"?",
  "mode": "SYNC",
  "sessionId": "s-client-7",
  "constraints": { "timeoutMillis": 5000 }
}
```

[`query-request-async.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/query-request-async.json):
`{"question": "Who are the coauthors of \"Hub Researcher\"?", "mode": "ASYNC"}`.

### 4.2 Idempotency-Key

- The header is optional. It must be sent at most once, match `[A-Za-z0-9][A-Za-z0-9._:-]*`, and
  be at most `ids.max-idempotency-key-chars` (128) long. Otherwise the request is 400
  `INVALID_HEADER` (`query/QueryService.scala:59-83`, `api-example.conf:37`).
- The key is bound in the durable job registry (DynamoDB table `JobRegistry`, shared by every task)
  to the request fingerprint and a new query ID (`query/QueryService.scala:28-44`,
  `api-example.conf:65-81`).
- The fingerprint is SHA-256 over the normalized `question`, `mode`, `sessionId`, and
  `timeoutMillis`, so whitespace and key order do not matter (`query/QueryRequestParser.scala:32-55`).
- The same key with the same fingerprint replays the original job. No second workflow runs. The
  response has the original status and body shape plus `Idempotent-Replayed: true`
  (`routes/Routes.scala:24-53`).
- The same key with another fingerprint is 409 `IDEMPOTENCY_KEY_REUSED`. A key whose job is no
  longer retained is 409 `IDEMPOTENCY_REPLAY_UNAVAILABLE` (`ApiError.scala:79-83`,
  `query/QueryService.scala:217-221`).
- Key bindings and job records are kept for `idempotency-retention-seconds` and
  `job-retention-seconds` (3600 each in the example, at most 30 days) (`api-example.conf:72-73`).

### 4.3 Admission and bounds

- An executor slot is reserved before anything is written. Without a free slot the request is 429
  `CAPACITY_EXCEEDED` with `Retry-After: query.capacity-retry-after-seconds` (1 in the example)
  (`query/QueryService.scala:32-35`, `query/QueryService.scala:187-192`, `api-example.conf:47`).
- `jobs.worker-threads = 4` workflow runs and `jobs.queue-capacity = 32` queued runs per task
  (`api-example.conf:51-52`).
- An open `graph-rag-workflow` circuit refuses new queries with 503 `CIRCUIT_OPEN`
  (`query/QueryService.scala:85-94`).

### 4.4 Responses

SYNC: 200 `query-response-v1` (`ApiModels.scala:66-97`). Fields: `schemaVersion`, `queryId`,
`sessionId`, `jobId`, `mode`, `status` (`ANSWERED` or `ABSTAINED`), `summary`, `answer` (the core
`answer-response-v1` with claims, evidence IDs, and verification status, or null when the workflow
abstained before an evidence bundle existed), `abstentionReasons`, `audit` (`stored`,
`failureCode`), and `links` (`self`, `result`). The query ID and the job ID are the same value
(`query/QueryService.scala:131-133`).

Contract example (not a run):
[`query-response.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/query-response.json)

```json
{
  "schemaVersion": "query-response-v1",
  "queryId": "q-1",
  "sessionId": "s-1",
  "jobId": "q-1",
  "mode": "SYNC",
  "status": "ANSWERED",
  "summary": "Hub Researcher has 4 distinct coauthors in 2020-2026.",
  "answer": {
    "schemaVersion": "answer-response-v1",
    "queryId": "q-1",
    "summary": "Hub Researcher has 4 distinct coauthors in 2020-2026.",
    "claims": [
      {
        "schemaVersion": "answer-claim-v1",
        "claimId": "c1",
        "text": "Hub Researcher has stored DISTINCT_COAUTHOR_COUNT 4 in 2020-2026.",
        "evidenceIds": ["evidence:v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"],
        "verificationStatus": "VERIFIED",
        "uncertainty": null
      }
    ],
    "evidenceBundleId": "evidence-bundle:v1:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "overallStatus": "VERIFIED",
    "promptVersions": ["answer-synthesis-prompt-v1"],
    "modelVersions": ["fake:answer-v1"]
  },
  "abstentionReasons": [],
  "audit": { "stored": true, "failureCode": null },
  "links": { "self": "/v1/jobs/q-1", "result": "/v1/jobs/q-1/result" }
}
```

The model version `fake:answer-v1` shows that this example comes from the test fake. It is not a
Bedrock answer.

ASYNC: 202 `job-reference-v1` with a `Location` header naming the job (`routes/Routes.scala:50-52`,
`ApiModels.scala:99-114`). Example:
[`job-reference.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/job-reference.json).

A SYNC query that passes its deadline returns 504 `TIMEOUT` with `jobId` set, so the client can
poll the job (`query/QueryService.scala:228-249`).

## 5. Jobs

`GET /v1/jobs/{jobId}` returns `job-status-v1` (`ApiModels.scala:126-157`). `state` is `QUEUED`,
`RUNNING`, `SUCCEEDED`, or `FAILED`. `stage` is `queued`, `graph-rag-workflow`, or `completed`.
`stagesCompleted` lists the workflow stages that ran, and `error` is set exactly when `state` is
`FAILED`. Example:
[`job-status.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/job-status.json).

`GET /v1/jobs/{jobId}/result` returns the `query-response-v1` of a `SUCCEEDED` job. When the
workflow answered over an evidence bundle, the answer is read back from the EvidenceBundle table,
so the result is the stored, audited answer (`jobs/JobService.scala:9-17`, `jobs/JobService.scala:43-60`).
`QUEUED` and `RUNNING` are 409 `JOB_NOT_FINISHED`. `FAILED` is 409 `JOB_FAILED` with the job's error
code in `details` (`jobs/JobService.scala:61-80`).

A job ID that is malformed, longer than `ids.max-job-id-chars` (128), unknown, or no longer retained
is 404 `JOB_NOT_FOUND` (`jobs/JobService.scala:32-39`, `api-example.conf:39`). A job that is not
terminal at its deadline is expired to `FAILED` with `TIMEOUT` when it is read
(`jobs/JobService.scala:18-22`).

## 6. `GET /v1/evidence/{evidenceId}`

Service: `evidence/EvidenceService.scala:7-79`. The route takes no query parameters. Any query
string is 400 `INVALID_REQUEST` (`routes/Routes.scala:65-74`).

- The response is the stored, audited evidence item (`evidence-v1`, `GraphModels.scala:9`). Fields
  include `evidenceType`, `targetId`, `workId`, `sourceUri`, `sourceRecord` (source dataset,
  source record ID, snapshot, run ID, producer, policy version), `provenance`, `graphPath` or
  `textPointer`, metric fields, `content` (at most `evidence.max-content-chars`, 600), and `citedIn`
  (the queries and bundles that cite it) (`api-example.conf:97-99`).
- An ID that is not a core `evidence:v1:` ID is 404 `EVIDENCE_NOT_FOUND` without a store call.
- Store failures are 503 or 502, a timeout is 504, and malformed stored data is 502
  (`evidence/EvidenceService.scala:13-16`).

Example (not a run):
[`evidence.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/evidence.json).

## 7. Graph exploration

Service: `graph/GraphService.scala:91-397`. Dependency name in the resilience guard:
`graph-exploration` (`graph/GraphService.scala:394`).

### 7.1 `GET /v1/graph/nodes/{nodeId}`

The only query parameter is `timeoutMillis`, 1 to `graph.max-timeout-millis` (3000). It defaults
to that maximum (`graph/GraphService.scala:164-175`, `api-example.conf:93`). An ill-formed node ID
is 404 `NODE_NOT_FOUND`. A well-formed ID of a node type with no view is 422 `UNSUPPORTED_NODE_TYPE`
(`graph/GraphService.scala:106-118`). Example:
[`graph-node.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/graph-node.json).

### 7.2 `GET /v1/graph/nodes/{nodeId}/neighbors`

Allowed parameters: `window`, `edgeTypes`, `depth`, `limit`, `timeoutMillis`, and `cursor`
(`graph/GraphService.scala:395-396`). An unknown, repeated, or badly percent-encoded parameter is
400 (`http/Messages.scala:54-102`).

| Parameter | Rule | Default | Maximum (example configuration) | Source |
|---|---|---|---|---|
| `window` | canonical `YYYY-YYYY`, one of the loaded windows | `graph.default-window` (must be set) | n/a | `GraphService.scala:213-226`, `api-example.conf:88` |
| `edgeTypes` | comma-separated, no repeats, each in the `graph.edge-types` allowlist | the allowlist | allowlist is `COAUTHORED_WITH` only | `GraphService.scala:259-283`, `api-example.conf:87` |
| `depth` | integer | 1 | 2 | `GraphService.scala:240`, `api-example.conf:89-90` |
| `limit` | integer page size | 20 | 50 | `GraphService.scala:241`, `api-example.conf:91-92` |
| `timeoutMillis` | integer | 3000 | 3000 | `GraphService.scala:242-248`, `api-example.conf:93` |
| `cursor` | opaque `graph-cursor-v1` value from `nextCursor` | none | `graph.max-cursor-chars` 2048 | `GraphService.scala:50-89`, `api-example.conf:94` |

Bounds are enforced, never clamped. A value outside 1 to the maximum, or an edge type outside the
allowlist, is 422 `UNSUPPORTED_CONSTRAINT`. A non-integer or a malformed window is 400
`INVALID_REQUEST`. Every bound is checked again on every page (`graph/GraphService.scala:91-99`,
`graph/GraphService.scala:132-148`). The packaged configuration uses the same depth and limit
maxima (`universal/conf/scholarchain.conf:99-101`). A neighborhood too large to expand within the
store's fanout bound is 422 `NEIGHBORHOOD_TOO_LARGE` with no partial result. A window that is not
loaded is 422 and names the loaded windows (`graph/GraphService.scala:286-297`).

**Pagination.** When a page is truncated, `truncated` is true and `nextCursor` and `links.next` are
set. `links.self` and `links.next` repeat the full query string (`graph/GraphService.scala:343-390`).
The cursor is base64url of `{"v":1,"b":<binding>,"s":<storage cursor>}`. The binding is the SHA-256
of node, window, sorted edge types, depth, and limit. A cursor reused with other parameters, one
that does not decode, or one that is too long is 400 `INVALID_CURSOR`. The binding is a hash, not a
signature. The source documents why a forged cursor gains nothing: every bound is checked before the
cursor is read (`graph/GraphService.scala:50-63`).

**Difference from the course specification.** Spec lines 2519-2530 list `direction`, `depth`
1..3, `limit` 1..200, and five edge types. The implementation has no `direction` parameter and, as
configured, allows depth up to 2, limit up to 50, and `COAUTHORED_WITH` only. Requests beyond those
bounds are rejected, which satisfies the requirement that unbounded exploration is refused.

Example (not a run):
[`graph-neighbors.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/graph-neighbors.json).

## 8. `GET /v1/explain/{queryId}`

Service: `explain/ExplainService.scala`. The route takes no query parameters (`routes/Routes.scala:168-177`).

The response (`explain-v1`, `explain/ExplainService.scala:96`) is read from the durable query audit
(`query-audit-v1`) and the evidence bundle it names. It contains the normalized query plan or the
planner refusal, the stages executed with their latency, stage versions, prompt versions and
prompt-template hashes, model versions, evidence and cited evidence IDs, stored scores, token and
latency counters, claim verification outcomes (claims are bound by `textSha256`, and their text is
not returned), the answer hash, and provenance. It holds no answer or claim text, no prompt text, no
model output, and no model reasoning (`explain/ExplainService.scala:52-58`). The plan carries the
user's question, which is untrusted data.

- An unknown query ID is 404 `QUERY_NOT_FOUND`.
- A query ID with audits in more than one session is 409 `QUERY_AMBIGUOUS`
  (`ApiError.scala:63-74`, `explain/ExplainService.scala:138`).

Example (not a run):
[`explain.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/explain.json).

## 9. Health, readiness, and metrics

- `GET /healthz` returns `{"schemaVersion":"health-v1","status":"UP"}` while the process can
  answer. It needs no auth and makes no downstream call (`routes/Routes.scala:118-119`,
  `ops/Readiness.scala:159-164`).
- `GET /readyz` returns `readiness-v2`. Each dependency probe runs in parallel under
  `ops.readiness-timeout-millis` (1000). A probe that is still running is DOWN with `TIMEOUT`, and
  one that cannot be scheduled is DOWN with `BUSY`. An open circuit marks its dependency DOWN with
  `CIRCUIT_OPEN`. The status is READY (200) only when every check is UP and the executor is not
  saturated, otherwise NOT_READY (503). The body also reports `executor` and the `jobRegistry` mode
  (`ops/Readiness.scala:166-234`, `api-example.conf:102-104`). `readiness-v1` is retired
  (`ops/Readiness.scala:241-249`). Example:
  [`readiness.json`](../modules/services/src/test/resources/scholarchain/services/api/examples/readiness.json).
- `GET /metrics` returns Prometheus text format 0.0.4. Labels are closed sets: route template, never
  the raw path; method; status class; and dependency outcome codes. No user text or ID can reach
  the output (`ops/ApiMetrics.scala:11-18`, `ops/ApiMetrics.scala:48`). It is disabled in both
  configurations (section 1).

## 10. Resilience bounds

Each downstream dependency (`graph-rag-workflow`, `evidence-bundle-store`, `evidence-lookup`,
`graph-exploration`, `query-audit-lookup`, `job-registry`) has a configured maximum number of
attempts, backoff, call budget, attempt timeout, concurrency, and circuit breaker
(`api-example.conf:112-191`). Only plain transient store failures are retried, and storage's own
`RetriesExhausted` is not retried again (`Downstream.scala:60-69`). The Graph-RAG workflow is never
retried because it is not idempotent (`api-example.conf:118`).

## 11. Tests that exercise these routes

These suites run inside `sbt check`. The counts below come from the JUnit XML archived by the
phase 16 G7 reproducibility run
`experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/`.
They were read from the committed files on 2026-11-29 and not rerun in this stage (see the README
replay record).

| Suite | Tests, failures | Archived report |
|---|---|---|
| `scholarchain.services.api.ContractExamplesSpec` | 6, 0 | [`TEST-...ContractExamplesSpec.xml`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/modules/services/TEST-scholarchain.services.api.ContractExamplesSpec.xml) |
| `scholarchain.services.api.QueryApiSpec` | 25, 0 | [`TEST-...QueryApiSpec.xml`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/modules/services/TEST-scholarchain.services.api.QueryApiSpec.xml) |
| `scholarchain.services.runtime.ApiServerSpec` | 8, 0 | [`TEST-...ApiServerSpec.xml`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/modules/services/TEST-scholarchain.services.runtime.ApiServerSpec.xml) |
| `scholarchain.tests.runtime.HttpIdempotencySmokeContractSpec` | 7, 0 | [`TEST-...HttpIdempotencySmokeContractSpec.xml`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/tests/contracts/TEST-scholarchain.tests.runtime.HttpIdempotencySmokeContractSpec.xml) |

`HttpIdempotencySmokeContractSpec` serves the API over a real loopback HTTP server and sends the
exact request shapes that `scripts/smoke-test.sh` sends: health, readiness, the unauthenticated 401,
the unknown-field 400, the SYNC query with `constraints.timeoutMillis`, and the Idempotency-Key
replay
([`tests/contracts/src/test/scala/scholarchain/tests/runtime/HttpIdempotencySmokeContractSpec.scala:12-26`](../tests/contracts/src/test/scala/scholarchain/tests/runtime/HttpIdempotencySmokeContractSpec.scala)).
This is the fixture path for the API examples, because the deployed smoke test skipped its HTTP checks.
