# Phase 10 repair 01: Retry-After on every CIRCUIT_OPEN path, a configured 429 Retry-After, and a floor for the neighbor cursor size

- **Finding:** code-reviewer, the Phase 10 independent review (`review-report.md`). Verdict APPROVE with three minor findings.
  - [minor] F1: a half-open workflow trial that was refused returned 503 CIRCUIT_OPEN without Retry-After. With `half-open-max-calls = 1`, two SYNC queries arriving together after `open-millis` were both admitted. The second ended as CircuitOpen inside the runner, and `JobError` dropped the retry hint (`QueryService.scala:172-173`, `JobRunner.scala:188-198`). Owner: service-engineer.
  - [minor] F2: storage's neighbor cursor length was never checked against `graph-exploration.max-cursor-bytes`. A value such as 256 passed validation, but a real cursor is about 450 characters, so every second page failed with 400 INVALID_CURSOR (`GraphExplorationRules.scala:240-251,264-278`, `ExplorationSettings.scala:82`). Owner: storage-engineer.
  - [minor] F3: the 429 Retry-After was hardcoded (`QueryService.scala:53`, `RetryAfterSeconds = 1L`), against the "no hardcoded thresholds" invariant. Owner: service-engineer.
- **Human decision:** fix all three now, not as known limits. F1 and F3 go to service-engineer. F2 goes to storage-engineer, as a floor checked at startup so that a value like 256 cannot silently break paging. Each fix needs a test and a passing `sbt check`.
- **Owners and order:** storage-engineer (F2) first, so service-engineer could confirm its cursor limit check against storage's final floor. Then service-engineer (F1 and F3). They ran one after the other, not in parallel, to avoid two concurrent `sbt check` runs on one working tree.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (Phase 10 state) | `sbt check` exit 0 (service-engineer, Chunk D): 3100 reported, 2936 succeeded, 0 failed, 0 errors, 164 canceled (other modules). Services 123, storage 420, contracts 317 |
| Repair F2: `NeighborCursor.floor` derived by encoding a worst-case cursor (longest core run ID and researcher IDs, longest loaded window, every edge type, `max-depth`, count 2^53 - 1). The value is refused below the floor when `NeptuneGraphExploration` is built. An encode-time check never emits a cursor above `max-cursor-bytes` | storage-engineer | Floor = ceil(4 × 376 / 3) = **502** for `max-depth` 1 to 9 with `YYYY-YYYY` windows. GraphExplorationSpec 21 passed (3 new: 256 and 501 refused and 502 accepted at build; a worst-case cursor pages end to end at exactly 502; the encode-time check). `sbt check` exit 0, 0 failed in every suite (storage 423, services 123, contracts 317). Services fixtures use 512, so there was no BLOCKED-ON for service-engineer |
| Repair F1 and F3: `JobError.retryAfterSeconds` carried from the guard's CircuitOpen through sync 503, job status, the 409 JOB_FAILED result, and async. The 429 hint moved to `scholarchain.api.query.capacity-retry-after-seconds` (1 to 3600). The half-open refusal hint moved to `scholarchain.api.resilience.<dependency>.half-open-retry-after-millis` (1 to `open-millis`) | service-engineer | Repair01Spec, 4 new tests. Both behavior tests failed with their fixes temporarily reverted and passed when the fixes were restored. `sbt check` exit 0 after the last source change: 3107 reported, 2943 succeeded, 0 failed, 0 errors, 164 canceled (other modules). Services 127 passed. Contract examples unchanged and still matching |
| Re-review (human decision: re-check only the three fixes) | code-reviewer | VERDICT: APPROVE. F1, F2 and F3 resolved, no new findings. The 502 floor was recounted by hand and the worst case checked against core `StableIds.scala`. Three residual notes, no action needed: `NeptuneGraphExploration.apply` relies on `ServingSettings` to validate the run ID; `InMemoryGraphExploration` (a test double) has only the encode-time check; the startup floor applies only once a deployment builds the Neptune adapter |

Orchestrator check after the re-review (the reviewer has no shell, so it could not diff): `git status` lists 84 changed or untracked paths under `modules`, `tests`, `infra`, `scripts`, `project`, `build.sbt` and `prompts`. Every one is under `modules/services`, `modules/storage` or `tests/contracts`. Nothing changed under `modules/core`, `modules/rag`, `modules/hadoop`, `modules/spark`, `modules/entity-resolution`, `infra`, `scripts`, `project`, `build.sbt`, `prompts` or `.claude`.

The 164 canceled tests are the same set as in every Phase 10 run: Hadoop and Spark runtime tests that cancel on Windows by design, plus existing assume guards. Tests tagged RequiresAws are excluded by tag.

New deployment requirements from this repair:
- `graph-exploration.max-cursor-bytes` must be at least 502. The floor is higher for a larger `max-depth` or longer windows.
- `scholarchain.api.query.capacity-retry-after-seconds` must be set.
- `scholarchain.api.resilience.<dependency>.half-open-retry-after-millis` must be set for each of the five dependencies.

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports. The finding is in `review-report.md`.

---

## Repair: storage-engineer, finding 2 (verbatim)

## Phase 10 repair-01, finding 2: cursor length floor

The finding is fixed. A `max-cursor-bytes` value too small to hold a real cursor is now refused when the Neptune adapter is built, and a cursor longer than the bound is never emitted. `sbt check` passed after my last source change (exit 0, "all check steps passed"). Services' example config and tests still pass, so there is no BLOCKED-ON for service-engineer. Nothing committed, no review started.

### Floor formula and value
- **Where it is checked:** `NeighborCursor.floor(maxDepth, windows)`, inside `NeptuneGraphExploration.apply`. A smaller value is refused with: "graph-exploration.max-cursor-bytes N is below the floor F: the longest cursor this graph can emit (...)".
- **How it is computed:** the real cursor encoder (unpadded base64url of the cursor JSON) is run on a worst-case cursor built from the core ID rules, with no hand-set constants:
  - **Run ID:** `run:v1:` plus 64 hex, 71 characters, built with core `StableId.derive`.
  - **Researcher IDs:** the longest researcher ID is used for both the start node and the neighbor. That is `researcher-identity:v1:` plus 64 hex, 87 characters; an ORCID-based ID is only 39.
  - **Window:** the longest loaded window from `neptune.windows`.
  - **Edge types:** every supported edge type.
  - **Depth:** `max-depth` as both maxDepth and depth.
  - **Count:** the largest exact count, 2^53 - 1 (16 digits).
- **Formula:** `floor = ceil(4 * J / 3)`, where J is the byte length of `{"v":1,"run":<run>,"node":<id>,"window":<window>,"types":["COAUTHORED_WITH"],"maxDepth":<d>,"depth":<d>,"count":9007199254740991,"id":<id>}`.
- **Value:** J = 376, so the **floor is 502**. That holds for `max-depth` 1 to 9 with 9-character (`YYYY-YYYY`) windows. Each extra digit of `max-depth` adds 2 to J, and each extra window character adds 1. I checked J by hand, and a test checks that a real worst-case cursor is exactly 502 characters.
- **Not checked at settings load:** the floor depends on the loaded windows, and `ExplorationSettings.graph(c)` doesn't know them. Checking at adapter build meets the "at load or build" requirement and keeps the `graph(c)` signature unchanged for services.
- **For service-engineer:** services' fixtures use `maxCursorBytes = 512`, which is at least 502. Its own `max-cursor-chars` check is derived from `maxCursorBytes` and is unaffected. The services example config doesn't set storage's `max-cursor-bytes`; a deployment needs a value of at least 502. `InMemoryGraphExploration` (the test double services uses) does not check the floor at construction; it is covered by the encode-time check only.

### Encode-time check
`GraphExplorationRules.pageOf` now returns an `Either`. If the next-page cursor would be longer than `max-cursor-bytes`, the read fails with `Store(StorageError.Permanent("neighbors/cursor", "... is N bytes, above max-cursor-bytes M ..."))` and no cursor is emitted. A last page needs no cursor and is still served. Both the Neptune and in-memory adapters use this.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 10 repair-01, finding 2 (neighbor cursor length never checked against max-cursor-bytes)
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\GraphExplorationRules.scala (NeighborCursor.floor, LongestResearcherId, LongestRunId; pageOf encode-time check)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\NeptuneGraphExploration.scala (floor refusal in apply)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\serving\InMemoryGraphExploration.scala (uses the encode-time check)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\serving\GraphExplorationSpec.scala (3 new tests; the memory() helper now reads nodes with default limits)
  C:\Users\majee\scholarchain-cloud\modules\storage\docs\serving-tables.md (floor, formula, value)
COMMANDS RUN:
  sbt -batch storage/compile (success)
  sbt -batch storage/scalafmt storage/Test/scalafmt + testOnly GraphExplorationSpec (first run 20/21: my memory() helper hit the new floor; fixed; rerun 21/21)
  sbt -batch check (exit 0, "all check steps passed")
TEST RESULTS: GraphExplorationSpec 21 passed (18 existing + 3 new):
  - "the cursor floor is derived from the longest core IDs and refused below it at build": 256 and 501 refused with a message naming the floor; 502 accepted; the floor grows with the digits of max-depth.
  - "at the floor, a worst-case cursor (longest IDs, largest count) pages end to end": researcher-identity IDs and count 2^53 - 1; the longest cursor is exactly 502; every page follows; every neighbor is returned.
  - "encode-time check": with max-cursor-bytes 64, a page with more results fails with Store(Permanent("neighbors/cursor")), and a last page is still served.
  The first fails without the build check, the second without an exact floor, the third without the encode check.
  sbt check suites: 171, 123, 753, 753, 256 (1 canceled), 423 (storage), 108 (27 canceled), 35 (102 canceled), 0 (34 Spark fixture tests canceled on Windows by design), 317 (contracts); 0 failed.
VALIDATION RESULTS: Hand count of the worst-case JSON gives J = 376, so ceil(4 * 376 / 3) = 502, matching the computed floor and the cursor observed in the test.
ASSUMPTIONS: Every cursor's window is one of neptune.windows (others are WindowNotLoaded before any cursor is emitted). IDs are ASCII, so JSON escaping never makes a cursor longer.
RISKS: InMemoryGraphExploration does not check the floor when constructed (it is a test double; services' fixtures construct it with 512). Only the encode-time check protects it.
MANUAL ACTION REQUIRED: A deployment's graph-exploration.max-cursor-bytes must be at least 502 (or more for a larger max-depth or longer windows).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-checks finding 2.
```

---

## Repair: service-engineer, findings 1 and 3 (verbatim)

Findings 1 and 3 are fixed. `sbt check` passed (exit 0) after my last source change; I saw `all check steps passed; updated .claude/.last-test-run`. All changes are under `modules/services/**`. Nothing is committed and no review was started.

**Results**
- Services module: 127 tests, 0 failed. That is 16 ingestion tests plus 111 API tests; 4 are new, in `Repair01Spec`.
- Whole `sbt check`: 3107 tests reported, 2943 succeeded, 0 failed, 0 errors, 164 canceled. The canceled tests are in other modules, the same set as all phase. Tests tagged RequiresAws are excluded by design.
- Both behavior tests fail without their fix. I temporarily reverted each fix (JobRunner dropping the hint; the 429 back to `1L`), and the two tests failed. I then restored both files before the final `sbt check`.

**Finding 1: the retry hint survives every CIRCUIT_OPEN path**
- `JobError` now carries `retryAfterSeconds`, and `JobRunner` copies it from the guard's `CircuitOpen` error when a job fails.
- Sync: `QueryService` now puts the hint back on the 503 when it rebuilds the response from the failed job.
- Admission refusal (circuit fully open) already had it.
- Job status: the error view gained `retryAfterSeconds`. It is null when there is no hint, and existing examples still match.
- Job result: the 409 JOB_FAILED for a job refused this way now also sends `Retry-After`. You asked for the hint on every path, and it tells the client when resubmitting can work.
- The test reproduces the reported case deterministically: `half-open-max-calls = 1`, the trial query held in flight on a gate, and a second SYNC request sent while it runs. That request gets 503 CIRCUIT_OPEN with `Retry-After: 3` (from 2500 ms), the trace ID in both header and body, and the job ID. The test also checks the job status (`retryAfterSeconds: 3`), the 409 result with `Retry-After: 3`, the same hint on an ASYNC request, and that the circuit closes once the trial succeeds.

**Finding 3: hardcoded retry hints moved to configuration**

The sweep of `services/api` found two behavioral constants, both now required configuration with no code default:

| Was | Now |
|---|---|
| `QueryService.RetryAfterSeconds = 1L` (the 429 Retry-After) | `scholarchain.api.query.capacity-retry-after-seconds`, integer 1..3600, example value 1 |
| `ResilientGuard` breaker `Left(1L)` (the hint for a call refused while half-open trials are full; this is the hint that finding 1 lost) | `scholarchain.api.resilience.<dependency>.half-open-retry-after-millis` for all five dependencies, at least 1 and at most that dependency's `open-millis`, example value 1000 |

Tests cover a configured `Retry-After: 7` on a 429; refusal at load when the key is missing, `__UNSET__`, 0, 3601 or non-numeric; and the half-open key refused when `__UNSET__`, 0, or above `open-millis`.

The other numbers the sweep found are not tunable bounds, so I left them in code:
- `GraphApiSettings.CursorOverheadBytes = 128`: the size of the services cursor's fixed wrapper, used only in a startup check against the configured cursor length.
- `ApiSettings.MinimumKeyChars = 16`: a security floor on the configured `auth.min-key-chars`. Making it configurable would allow weakening it.
- Loader validation ranges, such as port 0..65535, ID lengths 8..1024 and `max-request-bytes` of at least 256: these bound configured values; they are not behavior.
- Readiness probe threads equal the number of probes (derived).
- The guard pool's 60 s keep-alive has no effect, because core and maximum threads are equal.
- The transport's 8 KiB read buffer is an I/O detail; the body bound itself is configured.
- 16-byte trace IDs are the W3C format.
- The rounding of milliseconds to Retry-After seconds (at least 1, rounded up) is a unit conversion.

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 10 repair-01, findings 1 and 3.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\Repair01Spec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\Jobs.scala (JobError.retryAfterSeconds)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobRunner.scala (keeps the hint on failure)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobService.scala (Retry-After on JOB_FAILED for a circuit refusal)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryService.scala (sync Retry-After from the job; configured 429 hint; constant removed)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiModels.scala (JobErrorView.retryAfterSeconds)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala (query.capacity-retry-after-seconds)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\resilience\ResilientGuard.scala (BreakerPolicy.halfOpenRetryAfterMillis, loaded and validated)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf (both new keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ResilienceSpec.scala (the half-open refusal now asserts the configured hint)
COMMANDS RUN:
  sbt -batch services/scalafmtAll + testOnly scholarchain.services.api.* (111/111)
  Revert check: JobRunner and QueryService fixes temporarily reverted, testOnly Repair01Spec (2 failed as expected: the finding 1 and finding 3 behavior tests); both files restored
  sbt -batch check (exit 0; "all check steps passed; updated .claude/.last-test-run")
TEST RESULTS: services 127 passed, 0 failed (111 API, 4 new). Whole sbt check: 3107 reported, 2943 succeeded, 0 failed, 0 errors, 164 canceled (other modules), RequiresAws excluded by tag.
VALIDATION RESULTS: sbt check passed (format, buildPolicyCheck, compile, all tests, markTestRun). Contract examples are unchanged and still match.
ASSUMPTIONS:
  1. Sending Retry-After on the 409 JOB_FAILED for a job refused by an open circuit counts as "where relevant"; other failed jobs send none.
  2. half-open-retry-after-millis may not exceed open-millis, since an open circuit's own hint is at most open-millis.
RISKS: none new. The per-task in-memory state risk from Chunk A is unchanged.
MANUAL ACTION REQUIRED: none. Deployments must set the two new keys (both are in api-example.conf).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-check of findings 1 and 3, then the human gate.
```

---

## Re-review: code-reviewer (verbatim)

## Phase 10 repair-01 re-review (code-reviewer, read-only)

All three fixes hold up against the code. I found no new defects. Verdict: **APPROVE**.

One limit on this review: I have no shell, so I could not diff against the pre-repair tree. The "only the listed files changed" claim is checked against file contents and ownership paths, not against a diff.

### F2 (storage-engineer): resolved

- **The floor is enforced.** `NeptuneGraphExploration.apply` (`NeptuneGraphExploration.scala:150-155`) refuses `maxCursorBytes < NeighborCursor.floor(l.maxDepth, neptune.windows)`.
- **The floor follows the config.** `NeighborCursor.floor` (`GraphExplorationRules.scala:326-340`) runs the real `encode` on a worst-case cursor. It takes the longest window from `neptune.windows`, every `SupportedEdgeTypes`, `maxDepth` as both maxDepth and depth, `ReadTemplates.MaxExactCount` and the longest run and researcher IDs.
- **The worst case is really the worst case.** I checked this against core `StableIds.scala`:
  - Hashed IDs are a fixed-length `<ns>:v1:<64 hex>` (pattern line 195). ORCID IDs are a fixed 39 characters (lines 378, 418-419). So `researcher-identity:v1:` plus 64 hex (87 characters) is the longest form the start-node and decode checks accept (`IdNamespace.researcherNamespaces`, line 61).
  - `run:v1:` plus 64 hex is fixed length. Serving run IDs are checked with `RunId.isWellFormed` at load (`ServingSettings.scala:163-164`).
  - A count can never exceed 16 digits: the decoder caps it at 2^53-1 (`NeptuneRowDecoder.scala:33`, `GraphExplorationRules.scala:377`).
  - Depth is at most maxDepth. Edge types are a distinct subset of the supported list, and the window must be one of `neptune.windows` before any cursor is built (lines 102-103).
  - Every ID is ASCII, so JSON escaping cannot make a cursor longer.
- **The 502 figure checks out by hand.** The worst-case JSON is J = 7+80+97+21+28+13+10+25+95 = 376 bytes, and ceil(4 × 376 / 3) = 502.
- **The encode-time check works.** `pageOf` (lines 255-279) returns `Store(Permanent("neighbors/cursor", ...))` instead of emitting a cursor longer than the bound. A last page has no cursor, so it is still served. `InMemoryGraphExploration.scala:71-75` uses it.
- **The tests would fail without the fix** (`GraphExplorationSpec.scala:626-675`):
  - 256 and 501 refused at build, 502 accepted, and the floor grows with max-depth: fails without the build check.
  - A worst-case cursor pages end to end and its longest cursor is exactly 502: fails if the floor is not exact.
  - With 64 bytes, a typed error and a served last page: fails without the encode check.

### F1 (service-engineer): resolved

- `JobError` now carries `retryAfterSeconds` (`Jobs.scala:34`), and `JobRunner.scala:192-197` copies it from `f.toApiError`.
- `CircuitOpen.toApiError` is the only failure that sets a hint (`Downstream.scala:49-58`). So timeout errors (`JobRunner.scala:216`) and other failures carry none.
- Every CIRCUIT_OPEN path now sends Retry-After:
  - admission refusal (`QueryService.scala:81-82`)
  - the sync 503 rebuilt from the failed job, including an idempotent replay (`QueryService.scala:169-178`)
  - the job status view (`QueryService.scala:250`, `ApiModels.scala:120`)
  - the 409 JOB_FAILED result (`JobService.scala:52-61`)
  - the answer-store guard path (`JobService.scala:49`)
  - async, through status and result
- A JOB_FAILED for any other cause gets `None`, so no Retry-After header is sent (`Messages.scala:121`).
- Contract examples:
  - `job-status.json` has `"error": null`, so the new field does not change its shape.
  - `ContractExamplesSpec` still compares shapes and is unchanged.
  - Adding the field without a `job-status-v1` version bump is acceptable because the contract has not been released yet (this is still uncommitted Phase 10).
- **The tests would fail without the fix.** `Repair01Spec.scala:31-78` holds the half-open trial on a gate. A second SYNC request then expects a 503 with `Retry-After: 3`, the status view with `Some(3L)`, a 409 with `Retry-After: 3`, and the async hint. Without the fix the hint was dropped, so these assertions fail.

### F3 (service-engineer): resolved

- **The 429 hint is required config.** It is read with `long("query.capacity-retry-after-seconds", 1L, 3600L)` (`ApiSettings.scala:306`) and used at `QueryService.scala:143`. The constant is gone.
- **The half-open hint is required config.** It is `half-open-retry-after-millis`, required and at least 1 (`ResilientGuard.scala:120`), checked to be at most `open-millis` (lines 137-138), and used at line 171.
- **Both keys are in the example config.** `api-example.conf` sets line 43 and all five dependencies (lines 102, 114, 126, 138, 150).
- **The tests would fail without the fix.** `Repair01Spec.scala:90-146` expects a configured `Retry-After: 7` on a 429, which fails against the old `1L`. It also covers refusal of a missing, `__UNSET__`, 0, 3601 or non-numeric value. The `ResilienceSpec.scala:196-205` breaker now expects the configured 750.
- **The constants left in code are acceptable.** None is a tunable threshold, so none breaks the invariant:
  - `CursorOverheadBytes = 128` is the fixed size of the services cursor wrapper, used only in a startup check (`ApiSettings.scala:131,144`).
  - `MinimumKeyChars = 16` is a security floor on the configured `auth.min-key-chars` (line 274).
  - The 1..3600 range and the other loader ranges bound configured values.
  - The pool keep-alive has no effect because core and maximum threads are equal.
  - The 8 KiB read buffer, the 16-byte trace IDs and the millisecond-to-second rounding are format or unit details.

### Scope

Every file named in `repair-01.md` is under `modules/storage/**` (storage-engineer) or `modules/services/**` (service-engineer). The changes I read are limited to the three fixes. `InMemoryGraphExploration` changed only in its use of `pageOf`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 10 repair-01 re-review (F1, F2, F3 only)
VERDICT: APPROVE
FINDINGS:
  - none new. F1 resolved; F2 resolved; F3 resolved (evidence above).
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Worst-case cursor JSON counted by hand: J = 376 bytes, floor ceil(4*376/3) = 502, matching the claim and the GraphExplorationSpec exact-length assertion. Checked every CIRCUIT_OPEN response path for Retry-After and confirmed non-circuit JOB_FAILED sends none.
ASSUMPTIONS: ujson writes whole doubles as integers (the count in the cursor), which the exact-502 test confirms. "Only the listed files changed" was checked by reading the files and their ownership paths, not by a git diff (no shell).
RISKS: (1) NeptuneGraphExploration.apply does not itself check that servingRunId is a well-formed core run ID; it relies on ServingSettings.read (ServingSettings.scala:163). The encode-time check in pageOf is the backstop. (2) InMemoryGraphExploration has no floor check at construction, only the encode-time check; it is a test double. (3) NeptuneGraphExploration is not yet wired into the services main composition, so the startup floor applies only once a deployment builds it.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human gate for Phase 10 (repair-01 accepted)
```
