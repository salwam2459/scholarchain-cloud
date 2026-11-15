# Phase 13: test report

The test-engineer final report for WO-13-06, verbatim, assembled by the orchestrator. Repairs that follow from it are recorded in repair-NN.md files.

---

STATUS: BLOCKED-ON

# WO-13-06 test report (test-engineer, L13)

The routed NeptuneTimeoutSpec failure was not a product defect. I stabilized the test and it now passes, in WSL too. I added 67 hostile and contract tests for the Phase 13 runtime and automation. Three of them fail because they expose production defects in service-engineer's code. Per my role they stay in place, so `sbt check` stays red on both platforms (one of the three fails on Windows only). I made no production edits.

## Part 1: NeptuneTimeoutSpec

**Verdict: not a product defect.** It was cold-JVM and loaded-JVM timing, the same cause service-engineer found for the services suites.
- `ReadDeadline.runWithin` returns the body's own result as soon as it completes (`f.get(millis)`). It turns a result into `Timeout` only on `TimeoutException`.
- So the deadline adds no latency to an immediate error. Nothing can drop a `Store` result that has already completed.
- The whole multi-depth shortest-path read runs as one in-memory task on the pool thread. A `Timeout` therefore means that thread did not finish within 150 ms, which matches class loading from `/mnt/c` or a busy JVM.
- No routing to storage-engineer is needed.

**Fix** (in `NeptuneTimeoutSpec.scala` only). Two other tests in the suite expect an immediate answer under the same 150 ms deadline and race it the same way: the all-depths-empty control and the exception test. All three changed:
- A one-time warm-up (`lazy val warmedUp`) loads the adapter, templates, codec and pool threads outside any measured deadline.
- They now use `NoRaceDeadline = 60000` ms, which no scheduling delay can reach.
- The store-failure test still asserts `Left(Store(Transient("ExecuteOpenCypherQuery","ThrottlingException")))`, never `Timeout`, never empty.
- It now also asserts that depth 2 is not re-sent, that depth 3 is never sent, and that the error returned in under 3000 ms. That last check proves the deadline adds no latency, so the test is stronger than before.
- The two hang tests keep the 150 ms deadline, because their expected answer is the `Timeout`.

**Observed:** 9/9 passed in the WSL full run and in both Windows runs.

## Part 2 and Part 3: new suites

All under `tests/contracts/src/test/scala/scholarchain/tests/`:

| Suite | Tests | Covers |
|---|---|---|
| `runtime/LoaderMainHostileSpec` | 17 | LoaderMain: usage, config refusal, run-ID check, traversal, bounded output |
| `runtime/DeploymentConfigHostileSpec` | 14 | template from environment only, secret filtering, refusals, literal scan |
| `runtime/ApiServerHostileSpec` | 15 | auth, body size, malformed bodies, timeouts, drain via the shutdown hook, /metrics |
| `runtime/HttpIdempotencySmokeContractSpec` | 7 | HTTP idempotency replay and the smoke-test.sh contract |
| `automation/AutomationStaticContractSpec` | 14 | scripts and Terraform, read-only |
| `runtime/RuntimeKit.scala` | — | shared harness and fakes |

What the passing tests established:
- **LoaderMain.** Every usage error exits 2 before any networked port is built. Config refusal exits 3 with no store contact. A manifest of another run (11 variants, all three targets, S3 and local) exits 4 with reads only, and the item store and bulk loader are never built. A missing or oversize manifest exits 4, and a transient read failure exits 5. `..` in the manifest path never writes or succeeds. An over-long argument is never echoed back whole.
- **DeploymentConfig.** No variable whose name contains KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL or SESSION, and no variable without the SCHOLARCHAIN_ prefix, is substituted into a value (36 names). A required `${SECRET}` substitution is refused without its value appearing. System properties are never read. The template contains no account ID, ARN, URL, Region, model ID or secret literal.
- **API server.** 15 missing, wrong, near-miss, duplicated or misplaced keys each give 401 with a challenge and a trace ID, and the key never appears in the response, logs or status line. A body over the limit gives 413 `PAYLOAD_TOO_LARGE`, the documented code (the work order said 400). A malformed body gives 400 with a trace ID equal to `X-Trace-Id`. A slow workflow gives 504 at the sync timeout over HTTP. The captured hook refuses new connections at once, lets an in-flight request finish, cuts a stuck one off at the drain budget, and is idempotent. `/metrics` is 404 while disabled.
- **Idempotency.** A replay over HTTP returns 200 with `Idempotent-Replayed: true`, the same queryId, jobId, status and bundle, and runs the workflow once. A changed body gives 409. A replay without the key gives 401. The exact requests smoke-test.sh sends hold, including `/readyz` READY.
- **Static checks.**
  - Strict mode is `set -euo pipefail` in every top-level script.
  - Only `deploy.sh` and `lib/terraform-cleanup.sh` run `terraform apply`. The cleanup library is sourced only by the human-only `cleanup.sh`.
  - Both apply only a saved `"$plan_file"`. In deploy.sh that comes after the clean-tree, checksum, approval and STS gates. In terraform-cleanup.sh it comes after the typed confirmation.
  - `plan.sh` never applies, and no script runs `terraform destroy` or `-auto-approve`.
  - Every local `aws` call runs under `timeout`.
  - The course and prod tfvars commands are exactly `-main <class>`, and each class exists with a static `main`.
  - The Step Functions loader and ingestion commands parse with the real CLI parsers.
  - smoke-test.sh's query-timeout bound (25000) fits the template's sync timeout (25000).

## Defects found (failing tests left in place)

All three are owned by service-engineer.

1. **[Medium] Unknown configuration keys are accepted.** Test: `DeploymentConfigHostileSpec` "R-P13-CONF-REFUSE: an unknown key in a services section refuses the start (exit 3)". Input: an overlay with `scholarchain.api.runtime.shutdown.drain-second = 5`. Observed:
   ```
   api: '...drain-second = 5' -> SERVING {"drainSeconds":20,...}
   loader: ... -> exit 4, built ArrayBuffer(objects)
   ```
   All 6 typos were accepted by both the API and the loader. The impact is that a misspelt bound is silently replaced by its default. The work order requires this; WO-13-01 never documented it, so service-engineer or the human should confirm it is wanted.

2. **[Medium] No transport request-read timeout (a slowloris-type hold).** Test: `ApiServerHostileSpec` "R-P13-API-TIMEOUT: clients that stall mid-request do not block the health check". Input: `handler-threads = 1` and one client that stops mid-request. Observed:
   ```
   partial headers: GET /healthz got no answer in 10 s
   partial body: GET /healthz got no answer in 10 s
   declared huge body, after its 413: GET /healthz got no answer in 10 s
   ```
   The JDK HttpServer reads headers and bodies on the handler pool with no time limit. After a 413 it also keeps draining the declared body. With the template's 16 threads, 16 stalled clients would block `/healthz` and fail the ALB health check.

3. **[Low, Windows hosts only] `s3:/` typo exits 1 instead of 2.** Test: `LoaderMainHostileSpec` "R-P13-LOADER-USAGE: a location that is no valid local path (s3:/ typo) is 2, never 1". Input: `--manifest s3:/p13-curated-bucket/r/_reports/load-manifests/dynamodb.json`. Observed: `{"error":"java.nio.file.InvalidPathException",...,"status":"FAILED","exitCode":1}`. The cause is that `LoaderApp.load` calls `Paths.get(p)` without catching `InvalidPathException`. On Linux this path is valid and the test passes.

## Test I broke and fixed

The WSL run had one more failure: the existing `LogRedactionSpec` "R-ADV20-LOG" (`logs.contains("POST /v1/query status=200")`, line 119). My auth test caused it. It used the shared `ApiKit.capturingLogs`, which sets and restores the global logger level, and that disabled the INFO access lines LogRedactionSpec checks when both ran in parallel. I replaced it with `RuntimeKit.appendedLogs`, which never changes a level. The final Windows run passes LogRedactionSpec. That fix came after the WSL run, so the WSL run has not re-checked it.

## Risks
- The fourth WSL failure above was fixed after the WSL run, so no WSL run has confirmed the fix.
- The static script checks are pattern-based. The aws-timeout scan deliberately skips messages, `aws --version` and tool lists.
- The on-cluster `aws s3 cp` steps that `run-bounded-pipeline.sh` builds (lines 370, 372, 511, 513) have no `timeout` of their own; they run on EMR, not locally. Low, for infra-engineer.
- `..` and `.` segments in an S3 manifest URI are accepted and used as literal keys. No write or other bucket is reachable, but rejecting them would be hardening. Low, for service-engineer.
- The Windows Spark and Hadoop suites cancel as before, so only WSL runs those tests.

```text
STATUS: BLOCKED-ON
OWNER: test-engineer
WORK ORDER: WO-13-06 (Phase 13, L13)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\runtime\RuntimeKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\runtime\LoaderMainHostileSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\runtime\DeploymentConfigHostileSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\runtime\ApiServerHostileSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\runtime\HttpIdempotencySmokeContractSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\automation\AutomationStaticContractSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\neptune\NeptuneTimeoutSpec.scala
COMMANDS RUN:
  sbt -batch "contractTests/Test/scalafmt" "contractTests/testOnly <new suites + neptune>" (Windows, several iterations; last: 71 passed / 3 failed in 6 suites, before the final log-capture change)
  sbt -batch check (Windows, 1st full): rc=1
  WSL: bash scripts/check.sh (includes sbt -batch check): DONE status=FAILED failed=1 skipped=none, CHECK_RC=1; sbt Total time 2310 s
  sbt -batch "contractTests/Test/scalafmt" check (Windows, final, after the last change): rc=1
  git status --porcelain -- ':!tests' (diffed against the start-of-work snapshot: identical, 39 pre-existing entries)
  A guard false positive (SECRET-READ) blocked one inline python edit; not retried, done with the Edit tool instead.
TEST RESULTS (observed):
  Windows final sbt check (after the last change), passed/failed/canceled per project:
    core Scala 3: 774/0/0; core Scala 2.12: 774/0/0; entityResolution: 189/0/0; rag: 258/0/1; services: 186/0/0; storage: 480/0/0
    hadoop: 0/0/63 (canceled on Windows, as before)
    sparkAnalytics and sparkFixtureTests: 110/0/27 and 40/0/108 (canceled on Windows, as before; the log does not say which line is which)
    contractTests: 605/3/0. Failures: R-P13-CONF-REFUSE (unknown key), R-P13-LOADER-USAGE (s3:/ typo), R-P13-API-TIMEOUT (stalled clients). Owner of all three: service-engineer.
  WSL sbt check (inside check.sh; ran before the final log-capture change):
    774/0, 774/0, 189/0, 258/0 (1 canceled), 186/0, 480/0, Spark 137/0 and 148/0, hadoop 63/0
    contractTests: 605/3. Failures: R-P13-CONF-REFUSE and R-P13-API-TIMEOUT (service-engineer); R-ADV20-LOG (caused by my test, fixed afterwards, passes in the final Windows run). R-P13-LOADER-USAGE passes on Linux.
  NeptuneTimeoutSpec: 9/9 passed in WSL and on Windows.
  New tests: 67 (Loader 17, DeploymentConfig 14, ApiServer 15, HttpIdempotency/Smoke 7, AutomationStatic 14).
VALIDATION RESULTS (WSL scripts/check.sh, per gate):
  AGENT-CONSTITUTION ok; JSON-CONFIG ok files=9; HOOK-SYNTAX ok files=6; BASH-SYNTAX ok files=21; SHELLCHECK ok files=21
  EXPERIMENT-CONTRACT ok (87 passed / 0 failed); EXPERIMENT-MANIFESTS ok manifests=0
  TERRAFORM-FMT ok; TERRAFORM-VALIDATE ok roots=3
  SECURITY-SCAN: WARN only, not fatal without --strict (modules 548 passed/119 potential; prod 308/75; bootstrap 10/1; same as WO-13-03)
  SBT-CHECK: FAILED
  Final line: DONE status=FAILED failed=1 skipped=none
ASSUMPTIONS:
  - "An oversize body gives 400": I asserted the documented 413 PAYLOAD_TOO_LARGE instead, and 400 for malformed bodies.
  - "Unknown key refused with exit 3" is a requirement from this work order. WO-13-01 never documented it.
  - test-engineer executed only scripts/check.sh. Every other script was read with Read and Grep only.
RISKS: see "Risks" above.
MANUAL ACTION REQUIRED: none from the human, beyond deciding whether unknown-key refusal is required (finding 1).
BLOCKED-ON OWNER: service-engineer (findings 1, 2, 3)
BLOCKED-ON EVIDENCE: the three failing tests and the observed outputs quoted in "Defects found" above.
NEXT GATE: service-engineer fixes findings 1-3 (or the human rules on finding 1), then sbt check is rerun on Windows and in WSL, then code-reviewer review.
```
