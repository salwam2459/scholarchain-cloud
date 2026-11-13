# Phase 10: review report

The verdict and findings of code-reviewer for the whole Phase 10 diff, verbatim. The orchestrator assembled this file and changed nothing inside the report.

Scope sent to the reviewer: `modules/services/**` (service-engineer, Chunks A to D), `modules/storage/**` (storage-engineer, the Chunk B and Chunk C unblocks) and `tests/contracts/**` (test-engineer, fixture repair). `docs/agent-runs/**` was excluded. The work order listed the five human decisions of the phase and the six risks the human accepted after the Chunk D report, and asked the reviewer not to raise those risks as findings unless the implementation was worse than described.

---

**Phase 10 review: APPROVE, with three minor findings.** None of the three blocks the phase. None involves correctness, data loss, security or ownership. Each one is a small gap against a stated claim or invariant, and each has a named owner.

I reviewed the diff by reading the files in the repository, with no git access. I read in full: every main source under `modules/services/src/main/scala/scholarchain/services/api/**` and `api-example.conf`. I read the services test support and the LifecycleSpec, ResilienceSpec, OpsApiSpec, ContractExamplesSpec and RequiredBehaviorSpec suites. On the storage side I read `QueryAuditTable`, `QueryAuditPort`, `EvidenceBundleTable`, `EvidenceLookup`, `EvidenceLookupPort`, `Tables`, `GraphExplorationPort`, `GraphExplorationRules`, `NeptuneGraphExploration`, `InMemoryGraphExploration`, `NeptuneRowDecoder`, `CollaborationTemplates`, `ReadDeadline`, `ExplorationSettings`, `Retrier`, `StorageError` and `GraphExplorationSpec`. I also read the head of `NeptuneCollaborationReads`, the `ReadTemplates` param-kind section, the `StorageKit.storedBundleItem` call sites, and spec lines 1576 to 1659.

**Spec gate**
- **Routes do not embed retrieval algorithms:** holds. `routes/Routes.scala` only parses HTTP and calls services. RequiredBehaviorSpec lines 153 to 178 check this.
- **Error responses include trace IDs:** holds. `ApiResponse.error` puts `requestId` and `traceId` in the body, and `Router` adds the `X-Request-Id` and `X-Trace-Id` headers to every response.
- **Health checks do not expose secrets:** holds. `/healthz` returns only `{schemaVersion, status}` and makes no downstream call. `/readyz` returns names, fixed reason codes and counts only.
- **Request and response examples match contract tests:** holds. ContractExamplesSpec compares each example's key structure, recursively, against a live response, for every response type.
- **End-to-end test reaches an evidence-backed answer with bounded fixtures:** holds. LifecycleSpec drives the real `CollaborationAnswerPipeline` with main-scope fake models and in-memory ports, and reaches a verified answer, the cited evidence and the explain record.

**Claims I confirmed**
- **Guard coverage:** every downstream call goes through the guard under its own dependency name. Startup refuses a dependency without a resilience policy (`ApiApplication.build`).
- **Retries:** only a plain `StorageError.Transient` is retried. `RetriesExhausted` is not retried, so the guard does not multiply storage's retries (`Downstream.scala:64-69`). The workflow is held to `max-attempts = 1` (`ResilientGuard.scala:130`).
- **Breaker:** it moves through closed, open and half-open. Readiness reports open circuits.
- **Idempotency and sync timeout:** Idempotency-Key replay and the 409 conflict work. A sync timeout runs `expire` before returning 504, so the job is FAILED with TIMEOUT.
- **API key:** it is held only as a SHA-256 digest and compared with `MessageDigest.isEqual`. `toString` is redacted, and the key is never logged or returned.
- **Metrics:** `/metrics` is not routed when disabled, so it returns 404. Its labels are fixed sets.
- **Graph bounds and cursor:** out-of-range values get 422 and are never clamped. The cursor binding is checked in services, and storage re-binds its own cursor to the run, node, window, edge types and depth.
- **Explain:** it returns hashes, codes and stored scores only, with no claim text, prompt or model text.
- **Storage pointers:** writes are conditional creates and idempotent, with a Conflict that keeps the stored item. `get` and `list` refuse any key containing `#`. Integrity checks run on read. Two sessions for one query ID give `AmbiguousQuery`, which explain returns as 409 without the session IDs.
- **Neighbors:** the order is total (depth, then count descending, then ID). Expansion is breadth-first and bounded by max-fanout and max-expanded-nodes. GraphExplorationSpec checks the bounds and that paging has no gaps or duplicates at several page sizes.
- **Ownership and scope:** every changed path belongs to the agent that changed it. The Phase 8 ingestion files and core are unchanged, and services code is Scala 3.

**Findings**

1. **Minor. A refused half-open workflow trial returns 503 CIRCUIT_OPEN without Retry-After** (`modules/services/src/main/scala/scholarchain/services/api/query/QueryService.scala:172-173`, with `jobs/JobRunner.scala:188-198`).
   - Failing input: after `open-millis`, two SYNC `POST /v1/query` requests arrive together with `half-open-max-calls = 1`.
   - What happens: `CircuitBreaker.openFor` returns None in the half-open state, so `submit` admits both. The second job's `acquire` returns `Left(1L)`, so it ends as `CircuitOpen`. `JobError` keeps only the code and message, and `QueryService` rebuilds `ApiError(e.code, e.message, jobId)`, so the retry hint is lost.
   - Impact: this contradicts the claim that an open circuit returns 503 with Retry-After, and the `ErrorCode.CircuitOpen` doc that says "Sent with Retry-After". Clients get no backoff hint.
   - Owner: service-engineer.

2. **Minor. Storage's neighbor cursor length is never checked against `max-cursor-bytes`** (`modules/storage/src/main/scala/scholarchain/storage/serving/GraphExplorationRules.scala:240-251` and `264-278`; `config/ExplorationSettings.scala:82`).
   - Failing input: `graph-exploration.max-cursor-bytes = 256`. It passes validation, which only requires a value of at least 1.
   - What happens: a cursor holds the run ID (about 71 characters) and two researcher IDs (about 85 each, for derived identity IDs), so it is roughly 450 base64url characters. `decode` refuses it as longer than `max-cursor-bytes` (line 291).
   - Impact: every second page fails with 400 INVALID_CURSOR and the neighborhood cannot be paged. Nothing checks this at startup or when the cursor is encoded.
   - Owner: storage-engineer.

3. **Minor. The Retry-After value for 429 is hardcoded** (`modules/services/src/main/scala/scholarchain/services/api/query/QueryService.scala:53`, `val RetryAfterSeconds = 1L`).
   - Failing input: a deployment that wants a longer backoff for CAPACITY_EXCEEDED cannot configure one.
   - Impact: this breaks the invariant that thresholds are configured and not hardcoded. Every other bound in the API is in `api-example.conf`.
   - Owner: service-engineer.

Report contract follows.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 review (services Chunks A-D, storage exploration/evidence/audit pointers, tests/contracts re-keys)
VERDICT: APPROVE
FINDINGS:
  - [minor] modules/services/src/main/scala/scholarchain/services/api/query/QueryService.scala:172-173 (with jobs/JobRunner.scala:188-198) - two SYNC queries after open-millis with half-open-max-calls=1; the second job fails CircuitOpen(…,1) inside the runner - 503 CIRCUIT_OPEN with no Retry-After header (JobError drops retryAfterSeconds), contradicting the ErrorCode.CircuitOpen contract - owner: service-engineer
  - [minor] modules/storage/src/main/scala/scholarchain/storage/serving/GraphExplorationRules.scala:240-251,264-278 and config/ExplorationSettings.scala:82 - graph-exploration.max-cursor-bytes=256 (passes validation); emitted cursor is about 450 chars - next-page cursor is always refused (InvalidParameters, then 400 INVALID_CURSOR), paging silently broken; no startup or encode-time check - owner: storage-engineer
  - [minor] modules/services/src/main/scala/scholarchain/services/api/query/QueryService.scala:53 - any deployment needing a different 429 backoff - RetryAfterSeconds=1 hardcoded, against "no hardcoded thresholds" - owner: service-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Spec gate items verified by reading: thin routes (Routes.scala, RequiredBehaviorSpec:153-178); trace IDs in all errors (Messages.scala:118-123, Router.scala:117-121); health/readiness bodies have no secrets (Readiness.scala, OpsApiSpec); examples match live responses by recursive key structure (ContractExamplesSpec); end-to-end evidence-backed answer through the real pipeline (LifecycleSpec, LifecycleFixtures). Claims confirmed: guard per dependency, transient-only and non-multiplying retries, workflow max-attempts=1, breaker states and /readyz reporting, idempotency replay and conflict, 504 consistent with job state, SHA-256 digest and constant-time key compare, /healthz with no downstream call, /metrics 404 when disabled with fixed labels, refuse-not-clamp bounds, cursor binding, explain without text or chain of thought, create-only conditional pointers, pointers never returned by get/list, integrity on read, ambiguity never guessed, total neighbor order, bounded expansion, ownership, Phase 8 and core untouched.
ASSUMPTIONS: The changed-file set equals the git status snapshot plus the services api/** and storage files listed by glob. Unmodified storage tests (EvidenceLookupSpec, QueryAuditLookupSpec) were reviewed by test titles only.
RISKS: The /readyz probes run unauthenticated downstream reads on every call (bounded by the probe pool, which returns BUSY when full). The services MemoryItemStore test fake ignores startAfter, so multi-page evidence pointer reads are covered only by the storage tests. A half-open trial on the inline workflow has no attempt timeout, so a hung trial keeps the workflow circuit half-open until the run returns.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator routes the minor findings (optional repair) to service-engineer and storage-engineer, confirms sbt check output from the owning agents' reports, then the human gate.
```
