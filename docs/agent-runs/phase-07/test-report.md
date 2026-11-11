# Phase 7: test report

Assembled by the orchestrator from command output that the owning agents reported observing. The orchestrator ran no tests itself. The `test-engineer` step 4 report is reproduced verbatim at the end. Tests used local fakes only. No AWS integration test was run: the `RequiresAws` specs exist as skeletons, are excluded from `sbt check`, and running them is deferred to Phase 12 or later, as the work order states.

## Results

| Check | Where | Result | Reported by |
|---|---|---|---|
| Step 4 storage contract tests, first run | Windows | 148 run, 146 passed, 2 failed (D1 in ReadOnlyGraphPortSpec, D2 in StoreFailureSpec). `sbt check` exit 1, marker not written. | test-engineer |
| After repair-01 | Windows | `sbt check` exit 0: 2088 reported, 1958 succeeded, 0 failed, 130 canceled. The 148 storage contract tests pass unchanged. | storage-engineer |
| After repair-02 part 3 (five-index config) | Windows | `sbt check` exit 0: 2159 reported, 2029 succeeded, 0 failed, 130 canceled. tests/contracts 245/245, storage contract subtotal 158 passed. | test-engineer |
| Spark module and fixture tests after repair-02 part 4 | WSL | sparkAnalytics 97/97, sparkFixtureTests 34/34 | spark-engineer |
| Full local Spark rerun, jobs 1 to 11, v2 export | WSL | rc=0 first attempt, run `run:v1:f223cc7d27370bfc02482a165fb7808936c87c6d31790d0eadc671b6317a37e0`, 0 integrity violations, row counts equal to Phase 6 for all 24 tables, duplicateItemKeys 0 in all 11 DynamoDB tables, 30,654 PUBLISHED_IN rows with 0 null policy versions, 843 files re-hashed with 0 mismatches | spark-engineer |
| Core v2 fixtures and contract tests (repair-02 part 5) | Windows | `sbt check` exit 0; core3 640 and core2_12 640, 0 failed | domain-engineer |
| Storage v2 loaders, JsonLinesRowSource, Neptune load check against fixed PUBLISHED_IN rows (repair-02 part 6), the last source change of the phase | Windows | `sbt check` exit 0. Suites 171, 640, 640, 272, 101 (25 canceled), 20 (77 canceled), 245, and one with 34 canceled; 0 failed. New storage tests: JsonLinesRowSourceSpec 18, NeptuneV2LoadSpec 9, DynamoDbV2LoaderSpec 9, RowSourceSettingsSpec 2. | storage-engineer |
| Read-only probe of the real v2 run against fakes (deleted afterwards) | Windows reading WSL | 24 tables, 420 JSON Lines files, 1,503,519 rows verified with 0 failures; all 11 DynamoDB mappings have distinct keys; PUBLISHED_IN 30,654 rows kept, 2 filtered, 0 rejects, 15,327 edges, FakeNeptune load completed and a reload left the graph unchanged | storage-engineer |
| Final confirmation (StorageKit follow-up), no file changed | Windows | `sbt -batch check` exit 0: 2225 reported, 2089 passed, 0 failed, 136 canceled. core3 640, core2_12 640, hadoop 101 (25 canceled), entityResolution 171, sparkAnalytics 20 (77 canceled), storage 272, contractTests 245 (16 suites), sparkFixtureTests 0 (34 canceled). StorageKit needed no change. | test-engineer |

The canceled tests are the Spark and Hadoop runtime tests that cancel on Windows by design; their real evidence is the WSL runs.

---

## test-engineer final report, step 4 (verbatim)

## Phase 7 Step 4: storage adversarial and contract tests

I added 148 storage tests under `tests/contracts/src/test/scala/scholarchain/tests/storage/`. 146 pass and 2 fail. Both failures are real defects in storage code, so `sbt check` fails and the test marker was not written. Status is FAILED (BLOCKED-ON storage-engineer). I weakened no test and changed nothing outside `tests/**`.

### Per-category results (from the `sbt check` log)

| Category | Suite | Tests | Pass | Fail | Defect and owner |
|---|---|---|---|---|---|
| 1. Serialization (S3 metadata and staging manifest, all 5 DynamoDB item types, all 6 RunLedger event types, Neptune CSV, vector metadata, core load-manifest fixtures) | StorageSerializationSpec | 24 | 24 | 0 | none |
| 2. Idempotent reload (S3 including multipart, DynamoDB, Neptune, S3 Vectors, all four together) | IdempotentReloadSpec | 8 | 8 | 0 | none |
| 3. Missing or malformed metadata and manifests | MalformedMetadataSpec | 26 | 26 | 0 | none |
| 4. Duplicate vector keys (within a batch, across batches, across loads, duplicate export rows) | DuplicateVectorKeySpec | 9 | 9 | 0 | none |
| 5a. Neptune COAUTHORED_WITH endpoint and evidence validation | NeptuneEdgeValidationSpec | 20 | 20 | 0 | none |
| 5b. Read-only graph port (CypherGuard and the allowlisted reader) | ReadOnlyGraphPortSpec | 15 | 14 | 1 | **D1**, storage-engineer |
| 6. DynamoDB conditional writes, UnprocessedItems, TTL | ConditionalWriteSpec | 22 | 22 | 0 | none |
| Store failure handling (retries exhausted, permanent errors, partial batches, RunLedger, Neptune jobs) | StoreFailureSpec | 16 | 15 | 1 | **D2**, storage-engineer |
| Broken-fake self-check | BrokenFakeSelfCheckSpec | 8 | 8 | 0 | none |
| **Total** | 9 suites | **148** | **146** | **2** | 0 canceled |

**Category 3 coverage:**
- **Vectors:** unknown key (including `text`), wrong type, each missing required key, oversized list or value, control characters, malformed IDs, and over-budget metadata are all refused.
- **Long text:** text over the limit is refused with no write. Accepted long text is stored in the S3 semantic-context zone and the vector metadata carries only its key and hash. A query result carrying text in its metadata is refused.
- **S3 objects:** missing, non-ASCII or oversized provenance is refused before any store call. A foreign or different existing object is a KEY_CONFLICT and is not overwritten.
- **Load manifests:** 15 kinds of tampering (missing, malformed, wrong target, mismatched run, bad checksum, and so on) are each refused by all four loaders before any store call, with the refusal recorded in the ledger.

**Category 5a coverage:** dangling and wrong-type endpoints, non-canonical and self pairs, null, empty and forged evidence pointers, count and year mismatches, works not authored by both endpoints, missing support table, year inversion, edge IDs that are not the recomputed `GraphEdgeId.of`, non-core node IDs, and conflicting node labels.

**Category 5b coverage:** case games, comments, string-literal tricks, `;` chaining, and parameter injection.

### Defects (failing tests kept in place)

**D1 (storage-engineer, low severity).** `CypherGuard.readOnly` (`modules/storage/.../graph/ReadTemplates.scala`) treats a `//` comment as running to `\n` only. Cypher lexers end a line comment at CR or LF, so text after a bare `\r` is code to the database but is blanked by the guard.
- Failing input: `"MATCH (n) RETURN n // trailing note\rCREATE (m:RESEARCHER {name: 'x'})"` is accepted.
- Output: `ReadOnlyGraphPortSpec.this.refused(q) was false guard accepted a CREATE that follows a CR-terminated line comment (ReadOnlyGraphPortSpec.scala:84)`.
- Impact: this breaks the guard's own rule that "a false acceptance is not" acceptable. It can only be reached by whoever authors templates; runtime callers cannot submit query text.

**D2 (storage-engineer, medium severity).** `RunLedgerTable.capped` cuts free text by UTF-16 character count, against a cap that is in bytes (`max-item-bytes / 4`). The subject is also written twice (as `subject` and `sourceRecordId`).
- Failing input: a Rejected event whose subject is 4500 CJK characters (13500 bytes, written twice).
- Output: `record: Right(()) / Left(Permanent(BatchWriteItem,1 item(s) above max-item-bytes 20000)) (StoreFailureSpec.scala:319)`.
- Impact: `BatchItemWriter` refuses the whole batch and the oversized item stays buffered for good, so the ledger stays stuck from then on and the `Finished` event is never written. The ledger's own claim that "an item always fits" is false for multi-byte names and titles.

### Broken-fake demonstration
`BrokenFakeSelfCheckSpec` runs the same assertion blocks the real suites use against four deliberately broken fakes. Each one is caught (TestFailedException, logged by `info`):
- an item store that ignores conditions;
- an object store with a stale HEAD that ignores If-None-Match;
- a vector store that keeps duplicate keys;
- a batch store that drops items it reports as written.

One of my own test bugs was found and fixed along the way: the flaky-PUT test first targeted a file that goes through multipart upload, so the fault was never hit.

```text
STATUS: FAILED
OWNER: test-engineer
WORK ORDER: Phase 7, Step 4 of 6. Adversarial and cross-module contract tests for the Phase 7 storage layer.
FILES CREATED: (all under C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\)
  StorageFakes.scala, StorageKit.scala, SyntheticRun.scala, LoaderHarness.scala,
  StorageSerializationSpec.scala, IdempotentReloadSpec.scala, MalformedMetadataSpec.scala,
  DuplicateVectorKeySpec.scala, NeptuneEdgeValidationSpec.scala, ReadOnlyGraphPortSpec.scala,
  ConditionalWriteSpec.scala, StoreFailureSpec.scala, BrokenFakeSelfCheckSpec.scala
FILES MODIFIED: none
COMMANDS RUN: sbt -batch "contractTests/Test/compile"; sbt -batch "contractTests/testOnly scholarchain.tests.storage.*" (per suite while writing); sbt -batch "contractTests/Test/scalafmt" (formats only tests/contracts; reformatted only my 13 files); sbt -batch check (exit 1, log at C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\13ea8dd0-01ec-4117-a01f-e38f96a7f8e7\scratchpad\check.log). One Bash command was blocked by guard-dangerous (TEST-MARKER-FORGERY) because my grep pattern named the marker file; I dropped that part and did not retry it.
TEST RESULTS: sbt check. Policy, format and compile steps passed. Test result blocks, in the order printed:
  601/0 (0 canceled); 212/0; 171/0; 601/0; 101/0 (25 canceled); 20/0 (71 canceled);
  sparkFixtureTests 0 run (34 canceled, by design on Windows: Spark needs winutils.exe);
  contractTests 233 passed / 2 failed / 0 canceled (235 run).
  Overall: 1941 run, 1939 passed, 2 failed, 130 canceled.
  New storage suites: 148 run, 146 passed, 2 failed, 0 canceled (per-suite table above).
  Failing: ReadOnlyGraphPortSpec "R-RO-GUARD: a line comment ended by a bare carriage return does not hide a write" (storage-engineer);
  StoreFailureSpec "R-FAIL-LEDGER: an event with a long multi-byte subject still fits one ledger item" (storage-engineer).
  The existing hadoop adversarial suites (87 tests) all passed.
VALIDATION RESULTS: git status -- ':!tests' is identical to the session-start snapshot (no production edits). No AWS calls, no Docker, no RequiresAws tests. The marker was not written because check failed.
ASSUMPTIONS: The fakes follow the port scaladoc semantics and were written independently of storage's own test fakes. Rows reach the loaders through a fake ExportRowSource because there is no production Parquet reader yet, so the synthetic files are only hash and length checked. D1 assumes Neptune lexes openCypher comments like other Cypher lexers (a comment ends at CR or LF).
RISKS: (1) No production ExportRowSource exists, so the Neptune and vector loaders have only been exercised with fake rows. (2) Spark's PUBLISHED_IN mapping has no policyVersionColumn and is refused as UNSUPPORTED_MAPPING. This is known and tested by storage, but a real Neptune load can then never reach COMPLETE (spark-engineer and storage-engineer to decide). (3) The SDK adapters (S3ObjectStore, DynamoDbItemStore, S3VectorsAdapters) are not covered here; that is deferred to Phase 12 AWS tests. (4) Behaviour when two writers run concurrently is checked only by simulated races.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: storage-engineer
BLOCKED-ON EVIDENCE: D1 and D2 above, with exact inputs and failure output. Fix files: modules/storage/src/main/scala/scholarchain/storage/graph/ReadTemplates.scala (CypherGuard.blankLiterals: end the line comment at '\r' or '\n') and modules/storage/src/main/scala/scholarchain/storage/items/RunLedgerTable.scala (capped/itemOf: cap free text by UTF-8 bytes, accounting for the subject being written twice).
NEXT GATE: storage-engineer fixes D1 and D2. test-engineer reruns sbt check, expecting 148/148 storage tests and the marker written. Then code-reviewer.
```
