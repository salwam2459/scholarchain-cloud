# Phase 8: test report

Assembled by the orchestrator from command output that the owning agents reported observing, and from the DONE lines and evidence files of the bounded AWS run, which the human ran. The orchestrator ran no tests itself. It read the run's evidence files (`done.txt`, `ingest-summary.json`, `smoke-summary.json`, `ingest-cost.json`, `estimate.txt`, `inventory.txt`) in WSL. The test-engineer step 7 report is reproduced verbatim at the end.

## Local results

| Check | Where | Result | Reported by |
|---|---|---|---|
| Step 1, rag | Windows | rag 55 passed, 0 failed, 1 canceled (RealRunRenderSpec, opt-in; it passed when enabled); `sbt check` 0 failed | rag-engineer |
| Step 2, bedrockruntime dependency | Windows | `sbt check` exit 0: 2281 reported, 2144 succeeded, 0 failed, 137 canceled | build-engineer |
| Step 3, Spark summaries | WSL and Windows | sparkAnalytics 100/100 and sparkFixtureTests 34/34 in WSL; `sbt check` exit 0 on Windows: 2284 reported, 2144 succeeded, 0 failed, 140 canceled | spark-engineer |
| Step 3, full local WSL rerun | WSL | run 9f597a61, semantic-summaries 144,663 rows, 0 integrity violations | spark-engineer |
| Step 4, storage | Windows | `sbt check` exit 0: 2179 succeeded, 0 failed, 140 canceled; storage 307/307 | storage-engineer |
| Step 5, rag | Windows | `sbt check` exit 0: 2330 reported, 2190 succeeded, 0 failed, 140 canceled; rag 66 succeeded, 1 canceled; RealRunRenderSpec on 9f597a61 passed with 0 refusals | rag-engineer |
| Step 6 and follow-up, services | Windows | services 16/16; `sbt check` exit 0: 2346 reported, 2206 succeeded, 0 failed, 140 canceled | service-engineer |
| Step 7, contract tests | Windows | contract tests 316/0/0 (71 new, 245 from Phase 7); `sbt check` exit 0: 2417 reported, 2277 succeeded, 0 failed, 140 canceled | test-engineer |
| Step 8, script | Windows | `bash -n` passes; shellcheck not installed; no AWS call, no run | infra-engineer |
| Build fix, `services/stage` | Windows and WSL | stage exit 0 with no scaladoc (Windows); `sbt check` exit 0: 2417 / 2277 / 0 / 140. The original crash did not reproduce on Windows or in the WSL mirror. | build-engineer |
| repair-01 | Windows | `sbt check` exit 0: 2424 reported, 2284 succeeded, 0 failed, 140 canceled (the last source change of the phase) | storage-engineer, rag-engineer |

The canceled tests are the Spark runtime and fixture tests, which cancel on Windows by design; their real evidence is the WSL runs. Tests tagged `RequiresAws` are excluded from `sbt check`.

## Bounded AWS ingestion (run by the human in WSL, us-east-1)

Run `run:v1:9f597a61ec0bfad9a36dab74e2959242296d015053d8ff13891fd92a437c9b31`, snapshot `dblp-2026-11-05`, plan `7bcf5df9c7a9698fb92e61e9f03e9c66a48713c03170bfe4719e48bd6ad50ceb`. Embedding model version `embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1`.

Evidence folders are under `~/scholarchain-runs/evidence/embedding-ingestion/` in WSL.

| Run | Result | Evidence |
|---|---|---|
| First dry run | Failed at staging: `sbt -batch services/stage` exit 1 (storage scaladoc crashed with InvocationTargetException). Fixed by build-engineer; see `agent-report.md` step 9. | `sbt-stage.log` in that run's folder |
| Dry run | `status=READY problems=0 would_create=8 found=0 itemsPlanned=25091`, `aws_mutations=0` | `dry-run-20261112T001641Z` |
| Execute | `status=COMPLETE created=8 embedded=25091 unchanged=0 resumed=0 rejected=0 duplicates=0 retries=2 ledgerErrors=0 smoke=PASSED 9/9 p50Ms=296.233 p95Ms=931.433 aws_mutations=12 cost=UNPRICED` | `execute-20261112T004111Z` |
| Rerun with `--no-build` | `status=COMPLETE created=0 found=8 embedded=0 resumed=25091 inputTokens=0 putVectorsRequests=0 s3ObjectsCreated=0 smoke=PASSED 9/9 p50Ms=200.345 p95Ms=981.534 aws_mutations=0 rerunNoop=yes` | `execute-20261112T021141Z` |

### Execute run detail

- **Throughput:** 25,091 vectors in 5,145 s of wall time, which is 4.88 vectors/s and 169 tokens/s. Plan 10.7 s, embed 1,006 s, write 4,129 s.
- **Bedrock:** 25,091 invocations, 0 failed, 869,541 input tokens. The token budget was 52,000,000. The 2 retries were both InvokeModel.
- **Rejected records:** 0 in every index. RunLedger: 25,600 items, 0 errors.
- **Duplicates:** 0 within the plan. On the rerun, all 505 batches resumed from their S3 checkpoints with no Bedrock, PutVectors or object writes. The skip by text hash and model version was not exercised live, because the indexes were new; its evidence is the local contract tests.
- **Index counts:** these are vectors written, from the run summary; neither run counted vectors by listing the index.

  | Index | Vectors |
  |---|---|
  | researcher-profile-v1 | 17,713 |
  | collaboration-community-v1 | 2,926 |
  | paper-abstract-v1 | 4,039 |
  | collaboration-path-v1 | 8 |
  | topic-institution-summary-v1 | 405 |
  | Total | 25,091 |

  All five indexes are float32, 1,024 dimensions, cosine distance.
- **Retrieval smoke:** 9/9 passed (top 5, filtered), and 45/45 hit texts were fetched through `textKey` and matched `textSha256`, with no model-version mismatch.

  | Latency | Min | p50 | p95 | Max |
  |---|---|---|---|---|
  | All 9 queries | 157 ms | 296 ms | 931 ms | 931 ms |

  Per index, p50 / p95:
  - researcher-profile-v1: 718 / 931 ms
  - collaboration-community-v1: 296 / 459 ms
  - paper-abstract-v1: 172 / 484 ms
  - collaboration-path-v1: 195 / 195 ms
  - topic-institution-summary-v1: 157 / 189 ms
- **Object counts:**
  - S3: 25,597 objects created (25,091 text objects and 506 checkpoints), 151,583,684 B.
  - S3 Vectors: 505 PutVectors requests carrying 25,091 vectors, 132,549,006 B (storage's logical-size estimate). 505 GetVectors requests.
  - S3 GET-class: 26,102 (HEAD and GET).
  - DynamoDB: 25,600 RunLedger items.
- **Cost:** UNPRICED. No `PRICE_*` value was set in the human's config (0 of 8), so the run reported quantities without dollar amounts.
- **Resources created:** the S3 Vectors bucket and its five indexes, one S3 bucket, and the RunLedger DynamoDB table (deletion protection false). They are listed in that run's `inventory.txt` for cleanup with `scripts/cleanup.sh`, which only the human runs.

---

## test-engineer final report, step 7 (verbatim)

## Phase 8 step 7 (test-engineer): adversarial and cross-module tests for embedding and S3 Vectors ingestion

I wrote 71 new tests in 10 suites under `tests/contracts`. All 71 pass, and so does the final `sbt -batch check` (exit code 0). None of the tests found a production defect, so no failing test is assigned to an owner. Below the report block are five lower-severity risks, routed to their owners.

Everything was done with in-process fakes I wrote from the port contracts, plus the independent Phase 7 fakes. No AWS call, network or Docker was used. Nothing is committed.

Corrections I made to my own tests before the final run (none of them weakens a check against production behaviour):
- **Settings typo:** my own suite settings had `max-value-bytes = 256`. That is too small for the text keys storage derives, so storage refused every vector as INVALID_METADATA, with the reason recorded. I set it to 1024, the value the example config uses.
- **Cost test R-P8-SVC-5:** my first assertion required the printed line costs to add up to the printed total. The lines are each rounded to 6 decimals, so they do not (observed 0.000089 against 0.000088). The test now recomputes every line and the total from the printed quantity, per and price with exact decimals and compares the 6-decimal results. The mismatch itself is risk 1 below.
- Two test-expectation and naming fixes (a missing fact name, an ambiguous import).

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 8, step 7 - local adversarial and cross-module contract tests for the embedding and S3 Vectors ingestion path (spec lines 1434-1483)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\EmbeddingKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\RagKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\IngestionRunFixture.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\KeyTextIntegritySpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\SelectionBoundsSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\EmbeddingLedgerSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\CostAndCountsSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\PointerIntegritySpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\MetricsNotFromSimilaritySpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\HostileTextSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\RetrievalSmokeContractSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\InstitutionRoutingSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\embedding\IngestionEntryPointSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\StorageKit.scala
    (DocTypes: topic-institution-summary-v1 -> "INSTITUTION", was "TOPIC_INSTITUTION_SUMMARY"; work-order item 10)
COMMANDS RUN:
  sbt -batch "contractTests/testOnly scholarchain.tests.embedding.*"   (several iterations while writing)
  sbt -batch "contractTests/testOnly scholarchain.tests.embedding.* scholarchain.tests.storage.*"
  sbt -batch "contractTests/Test/scalafmt" "contractTests/testOnly scholarchain.tests.embedding.IngestionEntryPointSpec"   (formats the test project only)
  sbt -batch check   (repository root, Windows, after the last change)  -> EXIT=0
  git status --short -- ':!tests'   (only files that other agents own and that were already changed; none from me)
TEST RESULTS (sbt -batch check, from the observed output; succeeded/failed/canceled, suites in brackets):
  contract-tests (tests/contracts) [26]: 316 / 0 / 0   (71 new Phase 8 tests + 245 existing Phase 7 tests)
    new suites: KeyTextIntegritySpec 9/0/0, SelectionBoundsSpec 6/0/0, EmbeddingLedgerSpec 7/0/0,
    CostAndCountsSpec 5/0/0, PointerIntegritySpec 9/0/0, MetricsNotFromSimilaritySpec 5/0/0,
    HostileTextSpec 13/0/0, RetrievalSmokeContractSpec 4/0/0, InstitutionRoutingSpec 4/0/0,
    IngestionEntryPointSpec 9/0/0
  spark-fixture-tests [6]: 0 / 0 / 34
  core jvm-3 [14]: 640 / 0 / 0
  core jvm-2.12 [14]: 640 / 0 / 0
  storage [46]: 307 / 0 / 0
  entityResolution [13]: 171 / 0 / 0
  services [3]: 16 / 0 / 0
  rag [11]: 66 / 0 / 1   (RealRunRenderSpec: SCHOLARCHAIN_RAG_REAL_RUN_DIR not set)
  hadoop [14]: 101 / 0 / 25
  sparkAnalytics [11]: 20 / 0 / 80
  Build total: "tests reported: 2417 (succeeded 2277, failed 0, errors 0, skipped 0, ignored 0, canceled 140, pending 0)".
  Tests tagged RequiresAws are excluded by the build and not counted. Exit code 0.
  Mapping of log blocks to projects: services, entityResolution, sparkAnalytics, spark-fixtures and contract-tests match their test-report suite and test counts exactly; core, storage, rag and hadoop are assigned by suite counts and canceled-test content. The blocks add up exactly to 2277 succeeded and 140 canceled.
  Failing tests: none, so no owner is named.
VALIDATION RESULTS:
  - check printed "all check steps passed; updated .claude/.last-test-run". That file was written by the build's markTestRun task, not by me.
  - I edited no production file. My writes are only under tests/.
ASSUMPTIONS:
  - "Oversized values (refused, not truncated)" is read against rag's documented rules. Oversized documents, embedding inputs and texts are refused, and that is tested. A single untrusted value longer than the cap is cut with a " [truncated]" marker and a truncated flag, as untrusted-text-v1 documents; I tested that it is marked, not that it is refused (risk 4).
  - Retrieval smoke "pass" is shown two ways: an end-to-end local run on a synthetic corpus, and a check that the bundled retrieval-smoke-cases-v1 suite parses and fits the bounds. The bundled cases expect real subjects of run 9f597a61, which are not test data I may use.
  - Crash points are simulated with an exception thrown right after a text PUT, right after a PutVectors, and right before a checkpoint write.
RISKS (none of these has a failing test):
  1. service-engineer, low. In the cost JSON each line cost is rounded to 6 decimals on its own, so the printed lines can fail to add up to the printed total (observed 0.000089 against 0.000088). The total itself is exact.
  2. storage-engineer, low to medium. A checkpointed batch is resumed without re-checking its text, and the plan ID does not include the text provider or template version. So a template change under the same run and model version reports COMPLETE with "resumed" vectors and never raises KEY_CONFLICT. Each key still points at its old, hash-consistent text, so nothing is silently re-pointed, but the new rendering is silently not ingested. This is the documented behaviour.
  3. storage-engineer / rag-engineer, low. No startup cross-check ensures the derived textKey fits s3vectors.max-value-bytes. A too-small setting rejects every vector at write time (recorded, not silent) instead of refusing at startup.
  4. rag-engineer / human, informational. Untrusted values over max-untrusted-value-chars are cut with a marker rather than refused. This follows rag's documented rule but differs from the work order's wording.
  5. rag-engineer, low. SemanticContextBuilder's identity check compares index, document type, subject and window, but not sourceKey or chunk. A pointer redirected to another document of the same subject, with a rewritten hash, would be accepted. This needs write access to vector metadata.
  Also: infra/runs/embedding-ingestion.example.conf and scripts/run-embedding-ingestion.sh are untracked and were not in the visible part of the start-of-task status snapshot. I did not create them.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of tests/contracts/**/embedding/** and the StorageKit change; the orchestrator routes risks 1-5 to service-engineer, storage-engineer and rag-engineer; human gate.
```

### Gate item to tests

| Gate item / work-order item | Tests (suite: requirement) |
|---|---|
| Same key cannot silently refer to different text (item 1) | KeyTextIntegritySpec: R-P8-KEY-2 (KEY_CONFLICT, stored vector and text kept, also on a later run), KEY-3 (MODEL_VERSION_CONFLICT), KEY-4 (0 calls and 0 tokens for unchanged text, new plan and same plan), KEY-5 (crash after text PUT, after PutVectors, before checkpoint, failed checkpoint; each rerun matches a clean run); MetricsNotFromSimilaritySpec: MET-2 (changed metric is KEY_CONFLICT) |
| Model version stored (item 2) | KeyTextIntegritySpec: KEY-1; PointerIntegritySpec: MV-1 (mismatch dropped, wrong query embedder refused); IngestionEntryPointSpec: SVC-1 (exact production model version string), SVC-6 (modelVersionMatches) |
| Text fetchable through its S3 pointer (item 3) | PointerIntegritySpec: PTR-1, PTR-2 (replaced, missing, truncated, hash rewritten, redirected, unreadable text, each dropped with its reason and never in the context); IngestionEntryPointSpec: SVC-6 (smoke flags a tampered text as MISMATCH) |
| Retrieval smoke tests pass | RetrievalSmokeContractSpec: SMK-1 (bundled suite parses and fits max-top-k), SMK-2 (exact rank-1 neighbours PASSED), SMK-3 (wrong expectation fails, ties fail, IN_TOP_K passes) |
| Metrics come from stores, not similarity (item 4) | MetricsNotFromSimilaritySpec: MET-1 (no metric value or name in the embedding input), MET-2 (metric-only differences embed identically but hash differently), MET-3 (origin, `spark:` evidence, CITE_EVIDENCE_AFTER_STORE_VERIFICATION, RANKING_ONLY), MET-4 (unknown table refused) |
| Hostile text (item 5) | HostileTextSpec: HOS-1 (injection in names, titles, venues), HOS-2 (control, format, surrogate characters, exact output), HOS-3 (confusables kept as written; confusable in a subject ID refused), HOS-4 (oversized document, input and text refused; over-long value marked), HOS-5 (37 authors: anchor plus first 8 in numeric order, total cap, byte budget keeps the largest prefix that fits, anchor-only overflow refused) |
| Bounded selection (item 6) | SelectionBoundsSpec: SEL-1 (any row order or file split gives the same plan), SEL-2 (caps match ranks I recompute; max-items), SEL-3 (duplicates all refused, never merged), SEL-4 (max-items-per-run and time budget stop between batches and resume to the clean state) |
| RunLedger (item 7) | EmbeddingLedgerSpec: LED-1 (failure reason recorded; rerun embeds only the failed input), LED-2 (InvokeModel and PutVectors throttling retries in the ledger), LED-3 (RetriesExhausted after max-attempts), LED-4 (no text in ledger events, production RunLedgerTable items, or summary), LED-5 (run SUMMARY and FINISHED agree with the summary) |
| Cost and counts (item 8) | CostAndCountsSpec: CNT-1 (counts equal what the fakes received; PutVectors bytes recomputed), CNT-2 (rerun reports only its own work), COST-1 (UNPRICED), COST-2 (exact decimal arithmetic), COST-3 (bad pricing refused); IngestionEntryPointSpec: SVC-5 |
| Services entry point (item 9) | IngestionEntryPointSpec: SVC-1 (plan builds no backend), SVC-2 (--execute required), SVC-3 (cross-check failures exit 2), SVC-4 (DONE line last, counts equal JSON and stores, no rendered text in output, rerun resumes, STOPPED exits 3) |
| Contract alignment (item 10) | StorageKit.scala:53 now "INSTITUTION"; InstitutionRoutingSpec: ROUTE-1 (kit routes INSTITUTION, rag agrees), ROUTE-2 (TOPIC_INSTITUTION_SUMMARY row refused by the Phase 7 loader and the queue), ROUTE-3 (routing it fails the cross-check, and rag still refuses to render it); IngestionEntryPointSpec: SVC-3 (that routing exits 2) |

The full `sbt -batch check` log is at `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\13ea8dd0-01ec-4117-a01f-e38f96a7f8e7\scratchpad\check.log`.
