# Phase 13: repair 02

The orchestrator assembled this file on the human's explicit instruction ("Follow the standing evidence process"). Agent reports are verbatim.

## Context

- Finding: test-engineer finding 1 (WO-13-06), the R-P13-CONF-REFUSE case. After WO-13-07, two typos in the `scholarchain.storage-loader` section were still accepted (see `repair-01.md`).
- Human decision, quoted: storage keys: "Extend to storage (Recommended)".
- Work orders: WO-13-08 (storage-engineer, `modules/storage/**`) and WO-13-09 (test-engineer, `tests/**`, R-ADV20-AUDIT WSL timing). They ran in parallel. Each ran only targeted tests.
- Still owed: service-engineer wires `StorageLoaderSettings.unknownKeys` into `DeploymentConfig.unknownKeys`, then runs the full `sbt check` on Windows and in WSL with no other sbt running.

---

## WO-13-08: storage-engineer report (verbatim)

STATUS: BLOCKED-ON

The work is done, but I can't report COMPLETE. The Stop hook (verify-tests-ran, TESTS-STALE) requires a passing `sbt check` after the last source change. The work order forbids me from running it, so the full check is still owed. I did not touch the test marker.

I also have direct evidence that another sbt instance was writing the same `target/` directories during my runs: class files vanished mid-run three times (core types not found, missing storage TASTy files, `NoClassDefFoundError: scholarchain/core/VerificationStatus`). It is probably in WSL, where Windows `tasklist` cannot see it. `sbt check` needs to run with no other sbt active.

**Where it stands:**
- `StorageLoaderSettings.unknownKeys(c)` is in place. It returns key paths only, never values.
- `StorageLoaderSettings.fromConfig` refuses unknown keys itself, so every caller is protected now, before services wires anything in.
- Result: the contract test case R-P13-CONF-REFUSE already passes, and DeploymentConfigHostileSpec is 14/0. Both typos now give exit 3 with no backend built, for the api and for the loader.

**How the check works:**
- **Coverage:** the whole `scholarchain.storage-loader` tree: settings-version, retry, s3, dynamodb (with tables), neptune, s3vectors (with columns, indexes and each logical index spec), jsonl, item-key-scan, embedding-queue (with selection and per-index-max-items), bedrock (with retry), serving (tables, load, read), query-audit, graph-exploration, evidence-lookup, and job-registry (with retry).
- **What it refuses:** unknown keys, null values, empty objects, a section given as a single value (`retry = 5` or `retry = null`), and the root itself set to a non-object.
- **Messages:** `<path>: unknown key (no storage setting reads it; check the spelling)` or `<path>: must be a section (an object of settings)`. The path is cut at 200 characters, and an unknown section is reported once, at its own path.
- **Where the known keys come from:** each storage reader is run once against an empty config wrapped in a recording proxy, and every leaf path it asks for is a known key. So the list is the parsers' own reads, not a hand-kept copy.
- **Limit of that approach:** it relies on every reader reading all its keys unconditionally, which they do today because they collect every error. If a reader ever reads a key conditionally, that key becomes "unknown" and is refused; the shipped-config test catches that.
- **Why fromConfig refuses too:** the api, the loader and the ingestion startup all call it. It checks the whole section, including sibling sections it doesn't parse, so a deployment that sets serving or job-registry keys still loads.
- **Why the sibling readers don't check:** ServingSettings, JobRegistrySettings and the others are left as they were, because the composition code collects their errors together and would list each typo twice.
- **Index specs:** a typo inside an index spec is reported once, by the existing, more specific message.

**Config files in the repo:**
- **Still accepted:** none of the shipped HOCON files would now be refused, and a test checks them all: `modules/services/src/universal/conf/scholarchain.conf`, `api-example.conf`, `embedding-ingestion-example.conf` (service-engineer) and `infra/runs/storage-serving.example.conf` (infra-engineer).
- **Not HOCON:** `infra/runs/embedding-ingestion.example.conf` is a KEY=VALUE file for `scripts/run-embedding-ingestion.sh`. The HOCON that script writes sets only known keys.
- **Elsewhere:** the storage-loader references in Terraform are all known keys, and no test fixture in another module broke.

**One problem for service-engineer and test-engineer, not caused by this change:**
- In one large combined contract run, the `ApiServerHostileSpec` test "R-P13-API-DRAIN: the hook refuses new connections..." hung in `RunningServer.shutdown` (`ApiServer.scala:61`, `CountDownLatch.await`).
- The api had started normally, so storage config was not involved.
- I stopped my own sbt JVM (PID 29440).
- The spec passed 15/0 when run alone.

**CONTRACT FOR service-engineer**
```scala
// scholarchain.storage.config.StorageLoaderSettings
def unknownKeys(c: com.typesafe.config.Config): Vector[String]
```
Call it on the resolved file in `DeploymentConfig.unknownKeys`:
```scala
UnknownKeys.problems(file, Namespace, Set.empty, delegated = Sections) ++
  ApiSettings.unknownKeys(file) ++ RuntimeSettings.unknownKeys(file) ++
  IngestionSettings.unknownKeys(file) ++ StorageLoaderSettings.unknownKeys(file)
```
- It returns an empty Vector when the section is absent.
- Keep `storage-loader` in `Sections`.
- The wiring is still worth doing, because then every unknown key in the file is listed in one refusal before any reader runs.
- The `DeploymentConfig` scaladoc that says storage-loader is "left to its owner" should be updated.

```text
STATUS: BLOCKED-ON
OWNER: storage-engineer
WORK ORDER: WO-13-08 (Phase 13, L10): storage-loader unknown-key refusal for R-P13-CONF-REFUSE
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderKeys.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\StorageLoaderUnknownKeysSpec.scala (10 tests)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala (unknownKeys; fromConfig refuses unknown keys; value checks moved to private[config] parse; scaladoc)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\EmbeddingQueueSettings.scala (fromConfig delegates to private[config] parse(c, Option[StorageLoaderSettings]); cross-checks unchanged when Some)
COMMANDS RUN:
  sbt -batch "storage/scalafmt; storage/Test/scalafmt; storage/testOnly scholarchain.storage.config.*" (run 1: compile failed, core types missing, concurrent build; run 2: 37/1, the shipped-config test parsed a KEY=VALUE run file; test fixed)
  sbt -batch "storage/scalafmt; storage/Test/scalafmt; storage/scalafmtCheckAll; storage/test" -> success, 490/0
  sbt -batch "contractTests/testOnly scholarchain.tests.runtime.DeploymentConfigHostileSpec" plus the runtime, storage, embedding, adversarial.config and adversarial.api suites (run 4: rag compile failed, storage TASTy missing, concurrent build; run 5: DeploymentConfigHostileSpec 14/0, no failures up to ConfigOmissionSpec, then a hang in ApiServerHostileSpec R-P13-API-DRAIN; I stopped my own sbt JVM, PID 29440)
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.config.ConfigOmissionSpec" "services/test" -> 17/0; services hit NoClassDefFoundError from the concurrent build
  sbt -batch "contractTests/testOnly scholarchain.tests.runtime.ApiServerHostileSpec" -> 15/0
  sbt -batch "services/test" -> 201/0
  NOT RUN: sbt check (forbidden by the work order)
TEST RESULTS:
  storage: 490/0/0 (no storage source changed after this run)
  contractTests DeploymentConfigHostileSpec: 14/0/0, including the R-P13-CONF-REFUSE unknown-key case
  ConfigOmissionSpec: 17/0, including R-ADV21-STORAGE and R-ADV21-INGEST
  ApiServerHostileSpec alone: 15/0
  services: 201/0/0
VALIDATION RESULTS: storage/scalafmtCheckAll passed; sbt check not run, so .claude/.last-test-run is stale (Stop hook TESTS-STALE)
ASSUMPTIONS:
  - Every entry point loads StorageLoaderSettings.fromConfig (ApiComposition, LoaderMain, ingestion Startup), so checking the whole section there protects every caller.
  - Shipped-config discovery: every .conf under modules/ and infra/ (target/ excluded) that mentions storage-loader; KEY=VALUE script run files are told apart from HOCON and not parsed.
RISKS:
  - Key discovery depends on readers reading their keys unconditionally; a future conditional read fails closed (the key is refused) and the shipped-config test catches it.
  - Key discovery uses a java.lang.reflect.Proxy over the Config interface; subtree accessors (getValue, getObject, getConfig) are not recorded.
  - Another sbt instance was overwriting target/ during this work; the results above come from runs that compiled cleanly.
  - ApiServerHostileSpec R-P13-API-DRAIN hung once under combined load (RunningServer.shutdown await) and passed alone. Owner: service-engineer / test-engineer.
MANUAL ACTION REQUIRED: run sbt check with no other sbt instance active (Windows and WSL)
BLOCKED-ON OWNER: orchestrator, to schedule the full sbt check (planned as service-engineer's run after the DeploymentConfig wiring)
BLOCKED-ON EVIDENCE: Stop hook "[TESTS-STALE] source changes newer than .claude/.last-test-run"; the work order says "Do NOT run the full sbt check"; class files went missing mid-run three times, which shows a concurrent sbt writing the same target/
NEXT GATE: service-engineer adds StorageLoaderSettings.unknownKeys(file) to DeploymentConfig.unknownKeys and updates its scaladoc; then sbt check on Windows and in WSL with no concurrent sbt; then code-reviewer reviews the storage-loader key schema and the failure handling.
```

### Orchestrator note

The concurrent sbt that storage-engineer saw was very likely WO-13-09 (test-engineer), which was running targeted WSL tests against the same `target/` directories at the same time. The orchestrator held the full `sbt check` until WO-13-09 finished. The R-P13-API-DRAIN hang under combined load goes to service-engineer in the wiring work order.

---

## WO-13-09: test-engineer report (verbatim)

STATUS: BLOCKED-ON
OWNER: test-engineer
WORK ORDER: WO-13-09 (Phase 13, L13): R-ADV20-AUDIT fails in WSL with a cold-start 504; shared warm-up; clear failure mode

Summary: The diagnosis holds. This is environment timing, not a production defect. I stabilized it in tests/** and kept every assertion, including ApiKit's 5000 ms SYNC deadline. Both affected suites pass 12/0 in WSL and on Windows. The status is BLOCKED-ON only because the stop hook requires `sbt check`, and the work order forbids me from running it. service-engineer runs it next.

Diagnosis evidence (all observed):
- Before the change, WSL isolated run (`-z R-ADV20-AUDIT`): it reproduced. The Router logged `POST /v1/query status=504 millis=10587`, and the test then failed with `NoSuchElementException: key not found: queryId` (1 min 2 s).
- After the change, the same isolated run in WSL passed 2/0. The test printed `shared pipeline warm-up (once per JVM): 37017 ms`. That is how long the first pipeline query took cold with no deadline in the way. The measured query then answered 200 ANSWERED inside the unchanged 5000 ms SYNC deadline.
- WSL two-suite run: warm-up 2283 ms (the classes were already loaded by the earlier WorkflowReplaySpec direct-pipeline test), 12/0.
- Windows two-suite run: warm-up 858 ms, 12/0.
- So a cold first query takes 0.9 s to 37 s depending on how fast classes load from /mnt/c, and a warm one answers well inside 5 s. Nothing points to a defect on the in-process router path.

What changed (tests/** only):
- PipelineKit.scala:
  - `lazy val warmedUpMillis` runs once per JVM (thread-safe lazy val). It replays the pipeline suites' exact route sequence (keyed SYNC POST, keyed replay, GET /v1/explain) on throwaway Stores. Its deadline is `WarmUpSyncTimeoutMillis = 300000`, which only guards against a hang and is never an asserted latency. A real defect still fails the warm-up with its status and body.
  - `pipelineApi(s, overrides)` warms up first, then builds the ApiKit.Api over the real pipeline with ApiKit's normal deadlines (5000 ms SYNC).
  - `answeredQueryId(r, what)` fails with `"<what>: expected 200 ANSWERED, got 504 TIMEOUT: <body>"` instead of a missing-key exception.
- LogRedactionSpec.scala: R-ADV20-AUDIT now uses `pipelineApi` and `answeredQueryId`, and records the warm-up time. I added "R-ADV20-AUDIT: harness: a 504 TIMEOUT fails with its status and code, not a missing key". It proves a synthetic 504 TIMEOUT body yields that message, a 200 ABSTAINED is refused, and a 200 ANSWERED returns its queryId.
- WorkflowReplaySpec.scala: R-ADV18-API now uses the same helpers.
- Scope: these two are the only contractTests suites that run a real pipeline under a short sync deadline. I checked the rest by grep for PipelineQueryWorkflow and CollaborationAnswerPipeline. ConfigOmissionSpec and DeploymentConfigHostileSpec only load config. ApiServerHostileSpec's 300 ms timeout case uses the scripted workflow, and its 504 is the expected result.

FILES CREATED: none
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\PipelineKit.scala
- C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\WorkflowReplaySpec.scala
- C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\redaction\LogRedactionSpec.scala
(NeptuneTimeoutSpec.scala and the untracked tests/.../automation and tests/.../runtime dirs predate this work order; I did not touch them here.)
COMMANDS RUN:
- WSL: `sbt -batch "contractTests/testOnly ...LogRedactionSpec -- -z R-ADV20-AUDIT"` before the change: failed, 0/1 (504 after 10587 ms, then key not found: queryId)
- WSL: `sbt -batch contractTests/Test/scalafmt contractTests/Test/scalafmtCheck "contractTests/testOnly ...LogRedactionSpec -- -z R-ADV20-AUDIT"`: the first attempt died compiling storage (shared-target race, see RISKS). The retry passed: scalafmt [success], scalafmtCheck [success], 2/0.
- WSL: `sbt -batch "contractTests/testOnly ...LogRedactionSpec ...WorkflowReplaySpec"`: two attempts died in compile (race: rag, hadoop, and entityResolution reported "value core is not a member of scholarchain"; core and rag sources are unmodified and define the missing symbols). The third attempt passed 12/0.
- Windows: the same two-suite command. The first attempt could not start because another sbt held the boot-server lock. The retry passed 12/0.
- NOT run: full `sbt check` (forbidden by the work order).
TEST RESULTS:
- Windows: LogRedactionSpec 8/0/0, WorkflowReplaySpec 4/0/0 (total 12 passed, 0 failed, 0 skipped)
- WSL: LogRedactionSpec 8/0/0, WorkflowReplaySpec 4/0/0 (total 12/0/0)
- WSL isolated `-z R-ADV20-AUDIT`: 2/0/0
- No failing tests; no production defects found.
VALIDATION RESULTS: contractTests Test/scalafmtCheck passed (WSL). `git status -- ':!tests'` shows no changes of mine outside tests/** (the other entries come from service-engineer, infra-engineer, and storage-engineer work in progress).
ASSUMPTIONS:
- A 300 s hang-guard deadline on the one-time warm-up is acceptable because the warm-up asserts nothing about latency. The asserted 5000 ms deadline on the measured query is unchanged.
- WorkflowReplaySpec's direct-pipeline tests already warmed it in a full-suite run. That is why only the isolated `-z` run exposed the failure.
RISKS:
- Windows and WSL builds share the same target/ directories. Concurrent sbt runs (here, the parallel Windows build) delete each other's classes mid-compile (NoSuchFileException on classes.bak, and "core is not a member of scholarchain"), and each platform switch forces a full recompile of 13 to 22 minutes in WSL. service-engineer's two-platform `sbt check` must run with no other sbt active. Separating per-platform target dirs would be build-engineer's call.
- The cold 504 came back at 10587 ms against a 5000 ms sync timeout. The timeout response itself was probably delayed by class-loader lock contention (the earlier diagnostic also saw 5028 ms). After the warm-up I did not observe it again, and I did not look into it further.
- Stale `Diag$.class` and `Diag.tasty` exist under tests/contracts/target/.../redaction with no source, probably left by an earlier diagnostic. Being in target/, they are harmless.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: service-engineer (per the work order, runs the full `sbt check` on Windows and in WSL; the verify-tests-ran stop hook reports TESTS-STALE until then)
BLOCKED-ON EVIDENCE: the stop hook output "BLOCKED by verify-tests-ran [TESTS-STALE] ... Required action: run 'sbt check'". The work order says "Do NOT run the full sbt check: storage-engineer is working in parallel, and service-engineer will run the full check on both platforms afterwards." I did not create or touch .claude/.last-test-run.
NEXT GATE: service-engineer `sbt check` on Windows and in WSL, run one at a time with no other sbt active; then code-reviewer.

---

## WO-13-10: service-engineer report (verbatim)

Orchestrator note: this agent stalled once (no progress for 600 s, while its WSL `sbt check` was running). The orchestrator checked that no sbt or java process was left on either platform and resumed the same session. The report below is its final hand-back.

WO-13-10 is done except one step. Both fixes are in with feature tests. The full `sbt check` passed on Windows and in WSL after my last source change. I could not run `bash scripts/check.sh`: the ownership hook blocks service-engineer from executing it.

**Task 1: storage-loader typos now in the single refusal**
- `DeploymentConfig.unknownKeys` now ends with `++ StorageLoaderSettings.unknownKeys(file)`, exactly as storage-engineer's contract says. `storage-loader` stays in `Sections`.
- The scaladoc no longer says storage-loader is "left to its owner". It now says the refusal is one list, built before any reader runs, with key paths only and never values.
- The header of `scholarchain.conf` now says unknown keys are refused with exit 3, naming the path and never the value.
- New test in `UnknownKeySpec`: "R-P13-CONF-REFUSE: one refusal lists a storage-loader typo with the services typos (exit 3)". It uses `scholarchain.storage-loader.s3.max-part` next to `scholarchain.api.server.max-request-byte` and checks:
  - `DeploymentConfig.load` names both keys and never prints the value.
  - The API server exits 3 (`ServerExit.ConfigRefused`) on the storage typo alone, with no backend built. It never reads storage-loader, so only this wiring can refuse it.
  - The loader exits 3 with exactly one problems line naming both keys.
- With the wiring line taken out (temporarily), the test failed. It passes with the wiring.

**Task 2: the shutdown hang was a real defect in `ApiServer.scala`, not in the test harness**
- **Cause:** the second caller of `RunningServer.shutdown()` waited on `done.await()` with no timeout (old line 61). If the first call was interrupted, `InterruptedException` from `Thread.sleep` in the drain escaped, because `NonFatal` does not catch it. `done.countDown()` never ran, so any later caller waited forever.
- **How the hostile spec triggers it:** its `finally` calls `pool.shutdownNow()`, which interrupts the hook thread mid-drain, then calls `s.server.shutdown()`, which is the hanging call. Under load, a slow assertion or `stopping.get` timeout sends the test into that `finally`. So the hang also hid whatever assertion actually failed in the big run.
- **Fix — shutdown is now bounded in every case:**
  - The first call always finishes: `report` is set and `done.countDown()` runs in a `finally`.
  - An interrupt during the drain or the job wait closes the transport at once, still closes everything, and the interrupt flag is restored afterwards.
  - Closing the app and adapters runs on a daemon thread that is waited on for at most `CloseBudgetMillis = 3000`. A close that blocks longer is abandoned and logged.
  - A concurrent or later caller waits at most `waitBudgetMillis` (drain seconds × 1000 + 3000 + 50). Past that it returns the current in-flight counts instead of hanging.
- **Two new tests in `ApiServerSpec`:**
  - "R-P13-API-DRAIN: an interrupted drain still stops the server; a later call never hangs"
  - "R-P13-API-DRAIN: a blocking adapter close is abandoned at the close budget"
  - Both failed against the old `ApiServer` (temporarily swapped back in); both pass now. Nothing under `tests/**` needs to change, so this is not blocked on test-engineer.

**Task 3: checks**

No sbt or java process was running on Windows (`tasklist`) or in WSL (`ps`) before each run.

| Project | Windows (succeeded / failed / canceled) | WSL (succeeded / failed / canceled) |
|---|---|---|
| core, Scala 3 | 774 / 0 / 0 | 774 / 0 / 0 |
| core, Scala 2.12 | 774 / 0 / 0 | 774 / 0 / 0 |
| entityResolution | 189 / 0 / 0 | 189 / 0 / 0 |
| rag | 258 / 0 / 1 | 258 / 0 / 1 |
| services (26 suites) | 204 / 0 / 0 | 204 / 0 / 0 |
| storage | 490 / 0 / 0 | 490 / 0 / 0 |
| hadoop | 110 / 0 / 27 | 137 / 0 / 0 |
| sparkAnalytics | 40 / 0 / 108 | 148 / 0 / 0 |
| tests/spark-fixtures | 0 / 0 / 63 | 63 / 0 / 0 |
| contractTests | 609 / 0 / 0 | 609 / 0 / 0 |
| **Total** | **3448 / 0 / 199** | **3646 / 0 / 1** |

- sbt prints no project names in its summaries. I matched them by suite counts and the test-report folders; the hadoop and spark mapping is inferred.
- Windows observed final lines: `tests reported: 3647 (succeeded 3448, failed 0, errors 0, skipped 0, ignored 0, canceled 199, pending 0)`, `all check steps passed; updated ...\.claude\.last-test-run`, `[success] Total time: 110 s (0:01:50.0), completed Nov 15, 2026, 1:18:27 AM`.
- WSL observed final lines: `tests reported: 3647 (succeeded 3646, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0)`, `all check steps passed; updated /mnt/c/.../.claude/.last-test-run`, `[success] Total time: 2125 s (0:35:25.0), completed Nov 15, 2026, 10:27:40 AM`.
- The Windows run is still current: no file under `modules/services/src` is newer than its log, so I did not rerun it.
- **Earlier WSL run, before the restart, failed once:** contractTests 608/1. `DownstreamTimeoutSpec` "R-ADV19-TO-GRAPH: a hung graph store is 504 TIMEOUT within the attempt deadline" reported `2965 was not less than 1500 bounded latency: 2965 ms, 451 ms (DownstreamTimeoutSpec.scala:70)`. The router itself logged `status=504 millis=2855` for that in-process call, against a 150 ms attempt timeout and 300 ms call budget.
  - The same test passed on Windows (632 ms) and on the WSL rerun (499 ms).
  - I did not change `ResilientGuard`. Its timed wait (`fut.get(timeout)`) is bounded, so I believe the delay was outside it: JVM, class-loading or scheduling stalls on `/mnt/c` under a 35-minute loaded build. That is a belief, not something I proved.
- **`bash scripts/check.sh` was not run.** Even a read-only grep naming that file was refused: `BLOCKED by guard-dangerous [SCRIPT-EXECUTOR] service-engineer is not an approved executor of scripts/check.sh. Approved: infra-engineer deploy-engineer test-engineer documentation-engineer`.

**Task 4: write scope.** `git status` shows my edits only under `modules/services/**`. All five files I touched sit in folders that were already untracked from Phase 13. Every change outside `modules/services` was already in the working tree before I started. Nothing is committed. `.claude/.last-test-run` was written only by `markTestRun`.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: WO-13-10 (Phase 13, L12)
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\runtime\DeploymentConfig.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\runtime\ApiServer.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\universal\conf\scholarchain.conf
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\runtime\UnknownKeySpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\runtime\ApiServerSpec.scala
COMMANDS RUN:
  tasklist / WSL ps checks before each sbt run: no sbt or java running
  sbt -batch check (Windows, first try): exit 1, scalafmtCheck on ApiServer.scala
  sbt -batch services/scalafmt services/Test/scalafmt: [success]
  sbt services/testOnly ApiServerSpec UnknownKeySpec: 13/1, a test-side line-count assertion, then fixed
  negative check with the old ApiServer and no wiring: 11/3, all 3 new tests failed as expected; sources restored and byte-compared
  sbt -batch check (Windows): exit 0, [success] Total time: 110 s, completed Nov 15, 2026, 1:18:27 AM
  sbt -batch check (WSL, first run): exit 1, contractTests 608/1 (DownstreamTimeoutSpec timing)
  sbt -batch check (WSL, rerun after the VM restart): exit 0, [success] Total time: 2125 s, completed Nov 15, 2026, 10:27:40 AM
  bash scripts/check.sh (WSL): NOT RUN, blocked by guard-dangerous SCRIPT-EXECUTOR
TEST RESULTS:
  Windows: 3647 reported, 3448 succeeded, 0 failed, 199 canceled
  WSL: 3647 reported, 3646 succeeded, 0 failed, 1 canceled
  services: 204/0 on both platforms (3 new tests)
  per-project counts are in the table above
VALIDATION RESULTS: sbt check passed on Windows and in WSL after the last source change; scripts/check.sh not run
ASSUMPTIONS:
  CloseBudgetMillis = 3000 is a code constant like JdkHttpTransport.PoolStopMillis, not a configuration key; the shutdown bound is drain-seconds plus 3 s
  hadoop and spark rows were matched to sbt summaries by suite counts and test-report folders
RISKS:
  DownstreamTimeoutSpec R-ADV19-TO-GRAPH asserts wall time under 1500 ms and failed once under heavy WSL load (router-measured 2855 ms); not reproduced; test-engineer may want more margin, and a guard bound gap is not fully ruled out
  ApiServerHostileSpec R-P13-API-DRAIN can no longer hang, but whatever slow assertion first sent it into its finally under load is unknown and could still fail visibly
  a blocking adapter close is now abandoned on a daemon thread after 3 s instead of being waited for
MANUAL ACTION REQUIRED: an approved executor runs bash scripts/check.sh in WSL; code-reviewer review of this diff
BLOCKED-ON OWNER: test-engineer (or infra-engineer, documentation-engineer, deploy-engineer) for the scripts/check.sh run only
BLOCKED-ON EVIDENCE: "BLOCKED by guard-dangerous [SCRIPT-EXECUTOR] service-engineer is not an approved executor of scripts/check.sh. Approved: infra-engineer deploy-engineer test-engineer documentation-engineer"
NEXT GATE: code-reviewer APPROVE; scripts/check.sh in WSL by an approved executor
```

### Orchestrator note

Both platforms passed `sbt check` after the last source change. The `scripts/check.sh` run goes to test-engineer (an approved executor in `docs/agents.md` section 6). The single read-only code review runs at the same time, since it writes nothing.

---
