# Phase 13: repair 01 (pre-review, failing tests from WO-13-06)

Assembled by the orchestrator.

Findings. Three failing tests from test-engineer's WO-13-06 (test-report.md, "Defects found"), all owned by service-engineer:
- R-P13-CONF-REFUSE: unknown config keys are accepted.
- R-P13-API-TIMEOUT: no transport request-read timeout.
- R-P13-LOADER-USAGE: an `s3:/` typo exits 1 on Windows.

Human decisions before the repair, as answered by the human:
- Unknown keys: "Refuse (Recommended)". The option as worded: an unknown key under the services-owned sections refuses the start with exit 3, and the core and storage sections stay as their owners validate them.
- Pre-review fix: "Fix both now (Recommended)".

Owner: service-engineer, work order WO-13-07.

Fix and rerun evidence: the service-engineer final report, verbatim below.

---

STATUS: BLOCKED-ON

Findings 2 and 3 are fixed on both platforms. Finding 1 is fixed for every services-owned section, but its acceptance test still fails, for two reasons:
- **Storage-owned keys (expected).** The test also expects typos under `scholarchain.storage-loader.*`, a storage-engineer section, to be refused. Per the human decision I did not touch storage's validation, so those two typos are still accepted.
- **New WSL failure (outside my files).** `R-ADV20-AUDIT` fails in WSL because of slow class loading from `/mnt/c`, not because of these changes (evidence below).

`sbt check` did not pass on either platform.

**Finding 1 (R-P13-CONF-REFUSE), partly fixed:**
- New `UnknownKeys.problems(config, root, known, delegated)` helper. A problem names only the key path (shortened to 200 characters), never a value. It also catches null values, empty objects and quoted keys.
- Each services reader lists the keys it reads:
  - `ApiSettings.Keys` covers `scholarchain.api` and delegates `runtime`.
  - `ResilienceSettings.Keys` is built from its dependency list.
  - `RuntimeSettings.Keys` covers `scholarchain.api.runtime`.
  - `IngestionSettings.Keys` covers `scholarchain.ingestion` and delegates `pricing`, which already refused unknown price keys.
  - Each `fromConfig` refuses its own unknown keys.
- `DeploymentConfig.load`, which ApiServerMain, LoaderMain and the ingestion `Startup` all use, refuses:
  - an unknown top-level child of `scholarchain` (the allowed list is core's sections, taken from `ConfigKeys.all` plus `config-version`, then `api`, `ingestion`, `storage-loader` and `rag`);
  - unknown keys in `api`, `api.runtime` and `ingestion`.
- Result: exit 3 for both mains. Keys outside `scholarchain` (helpers such as `vector-index-spec`) are not checked.
- The contents of the core sections, `storage-loader` and `rag` are left to their owners.
- The packaged template still loads cleanly.
- Of the test's 6 typos, 4 are now refused by both mains: `api.server.max-request-byte`, `api.runtime.shutdown.drain-second`, `api.query.sync-timout-millis` and `apii.server.port`.
- The 2 typos still accepted are `scholarchain.storage-loader.retry.max-attempt` and `scholarchain.storage-loader.dynamodb.max-manifest-byte`.

**Finding 2 (R-P13-API-TIMEOUT), fixed: how the read timeout works**
- **Why not the system properties.** The JDK server reads the request line and headers on its executor thread before any handler runs. `sun.net.httpserver.maxReqTime` and `maxRspTime` are copied once per JVM into static final fields of `ServerImpl` (I checked the JDK 21 source). They cannot be set per server, and whichever server starts first in a JVM fixes them; the services and contractTests suites are not forked. So I did not use them.
- **What I did instead.** New `RequestDeadlines` wraps the server's bounded pool.
  - Every exchange runs under a deadline that starts in a read phase when the server begins reading the request.
  - One watchdog thread checks the open deadlines every `timeout-check-millis` and interrupts the thread of any exchange that is past its deadline.
  - The server's connections are interruptible NIO channels, so the blocked read or write fails, the channel closes, and the thread returns to the pool.
- **Phases.** read (headers and body) → handle (no transport deadline; the router keeps its own timeouts) → write → linger after a 413. Phase changes and interrupts happen under one per-exchange lock, so an interrupt never reaches the router or a later exchange on the same thread. The interrupt flag is cleared after each exchange.
- **After a 413.** The response gets `Connection: close` and is flushed. The rest of the body is read and dropped for at most `oversize-linger-millis`, and then the connection is closed. It is never drained further.
  - The first version also stopped after `max-request-bytes` more bytes. In WSL (JDK 17) that reset the connection before the client read the 413 (`HttpTransportSpec`: "fixed content-length: 229, bytes received: 0"). So the linger is now bounded by time only.
- **New required keys** in `scholarchain.api.server`, added to the template and to `api-example.conf`. Each is bounded, and refused when unset or out of range:

| Key | Template default | Allowed range |
|---|---|---|
| `request-read-timeout-millis` | 5000 | 1 to 300000 |
| `response-write-timeout-millis` | 5000 | 1 to 300000 |
| `oversize-linger-millis` | 1000 | 0 to 300000, and at most the read timeout |
| `timeout-check-millis` | 100 | 1 to 10000, and at most the shorter timeout |

- No new library; nothing for build-engineer.

**Finding 3 (R-P13-LOADER-USAGE), fixed:**
- `LoaderCommand.locationProblem` runs when the command line is parsed, before any configuration is read, and gives exit 2 for:
  - anything starting with `s3:` in any case that is not a well-formed `s3://bucket/prefix`;
  - a path the platform cannot form (`InvalidPathException` is caught).
- `LoaderApp.load` reuses the same check.
- Optional hardening: **done.** A `.` or `..` segment in an S3 prefix gives exit 2. Dots inside a segment, such as `v1.2..3`, are still allowed.

**Not done:** the template's header comment does not mention the new unknown-key refusal. I left it because the Windows check had already started; the behavior is documented in the `DeploymentConfig` scaladoc.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: WO-13-07 (Phase 13, L12): routes R-P13-CONF-REFUSE, R-P13-API-TIMEOUT, R-P13-LOADER-USAGE from WO-13-06
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\UnknownKeys.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\RequestDeadlines.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\TransportDeadlineSpec.scala (7 tests)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\runtime\UnknownKeySpec.scala (5 tests)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\runtime\LoaderLocationSpec.scala (3 tests)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala (4 server keys, Keys, unknownKeys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\JdkHttpTransport.scala (deadlines, 413 close)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\resilience\ResilientGuard.scala (ResilienceSettings.Keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\ingestion\IngestionSettings.scala (Keys, unknownKeys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\runtime\DeploymentConfig.scala (Sections, unknownKeys in load)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\runtime\RuntimeSettings.scala (Keys, unknownKeys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\runtime\LoaderMain.scala (S3Uri, locationProblem at parse time)
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf (4 server keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\universal\conf\scholarchain.conf (4 server keys)
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\runtime\RuntimeTestSupport.scala (RecordingLoaderBackends)
COMMANDS RUN:
  sbt -batch services/Test/compile (ok); sbt services/test + contractTests/testOnly scholarchain.tests.runtime.* (services 186/0; runtime 51/1)
  sbt services/scalafmt, services/Test/scalafmt; targeted testOnly of the new specs (14/0), then after the linger fix TransportDeadlineSpec+HttpTransportSpec on Windows 8/0 and in WSL 8/0, ApiServerHostileSpec in WSL 15/0
  Windows sbt -batch check, run 1 (before the linger fix): RC=1, contractTests 607/1 (CONF-REFUSE only)
  WSL sbt -batch check, run 1 (before the linger fix): RC=1, services 199/1 (HttpTransportSpec 413 reset, which led to the linger fix); contractTests did not run
  Windows sbt -batch check, run 2 (after the last source change): RC=1
  WSL sbt -batch check, run 2 (after the last source change, /mnt/c/Users/majee/scholarchain-cloud): RC=1, total 2786 s
  WSL diagnostics: testOnly LogRedactionSpec (6/1), testOnly -z R-ADV20-AUDIT (0/1, 59 s); a scratch replica outside the repo (added only through an sbt `set` of an extra source directory in the scratchpad), run with runMain (200 in 2.4 s) and under the test runner (504 after 10.6 s and 5.0 s), plus a jstack thread dump
TEST RESULTS (run 2, after the last change; passed/failed/canceled):
  Windows: core 774/0/0 twice; entityResolution 189/0/0; rag 258/0/1; services 201/0/0; storage 480/0/0; hadoop 0/0/63 (canceled on Windows as before); Spark 110/0/27 and 40/0/108 (canceled on Windows as before)
    contractTests 607/1/0. The only failure is R-P13-CONF-REFUSE, for the 2 storage-loader typos (api SERVING and loader exit 4 for each)
  WSL: core 774/0/0 twice; entityResolution 189/0/0; rag 258/0/1; services 201/0/0; storage 480/0/0; Spark 148/0/0 and 137/0/0; hadoop 63/0/0
    contractTests 606/2/0. Failures: R-P13-CONF-REFUSE (same 2 storage-loader typos) and LogRedactionSpec R-ADV20-AUDIT (see RISKS)
  Passing in both: R-P13-API-TIMEOUT stalled-clients test (WSL 12.3 s), all 4 R-P13-LOADER-USAGE tests including the s3:/ typo, R-P13-LOADER-TRAVERSAL, all R-P13-API-SIZE tests
  First WSL confirmation of LogRedactionSpec: the 3 R-ADV20-LOG tests passed in WSL; R-ADV20-AUDIT failed (see RISKS)
VALIDATION RESULTS: in both runs the scalafmt check and compile passed; markTestRun did not run (tests failed), so .claude/.last-test-run was not updated
ASSUMPTIONS:
  - The deployment file's set of top-level sections belongs to services (DeploymentConfig), so `scholarchain.apii` is refused by services. Core's section names come from core's ConfigKeys registry, not a hand list.
  - The `scholarchain.ingestion` section also became strict, which makes all three entry points consistent. The human decision named api and the loader sections explicitly; ingestion is services-owned too.
  - A time-bounded linger after a 413 counts as "do not keep draining". `oversize-linger-millis = 0` closes at once.
RISKS:
  - R-ADV20-AUDIT fails in WSL, reproducibly in isolation. The jstack shows the query-worker thread inside sbt.internal.ManagedClassLoader.findClass, holding the class-loader lock while it reads class files from /mnt/c. The pipeline's cold start then exceeds ApiKit's `sync-timeout-millis = 5000` (504 TIMEOUT), and the test then throws "key not found: queryId". The same scenario returns 200 in 2.4 s under runMain and passes on Windows. The failing path is the in-process router (ApiKit calls app.handle) and does not use the transport; nothing I changed is on it. This is environment timing; the test's 5 s budget is test-engineer's ApiKit.
  - Clients that keep streaming a body past `oversize-linger-millis` after a 413 can still be reset before they read it. That is accepted by design.
  - One watchdog thread per server and one interrupt per expired exchange. Precision is `timeout-check-millis`.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: storage-engineer (finding 1, storage-loader keys); test-engineer (R-ADV20-AUDIT timing in WSL)
BLOCKED-ON EVIDENCE:
  - storage-engineer: DeploymentConfigHostileSpec "R-P13-CONF-REFUSE: an unknown key in a services section refuses the start (exit 3)" still lists, on Windows and in WSL:
      api: 'scholarchain.storage-loader.retry.max-attempt = 1' -> SERVING
      loader: 'scholarchain.storage-loader.retry.max-attempt = 1' -> exit 4, built ArrayBuffer(objects)
      api: 'scholarchain.storage-loader.dynamodb.max-manifest-byte = 64' -> SERVING
      loader: 'scholarchain.storage-loader.dynamodb.max-manifest-byte = 64' -> exit 4
    Suggested contract: storage exposes `StorageLoaderSettings.unknownKeys(config): Vector[String]` (or its known-key set) covering `scholarchain.storage-loader.*`, including job-registry, serving, query-audit, graph-exploration, evidence-lookup, embedding-queue and bedrock. Services would then call it from DeploymentConfig.unknownKeys, a one-line follow-up. Core (domain-engineer) and rag (rag-engineer) could do the same for their sections; the test does not cover those.
  - test-engineer: WSL `contractTests/testOnly ...LogRedactionSpec -- -z R-ADV20-AUDIT` fails in 59 s with java.util.NoSuchElementException: key not found: queryId. The diagnostic under the test runner got 504 TIMEOUT after 10634 ms and 5028 ms, and jstack shows the cold class loading from /mnt/c described in RISKS.
NEXT GATE: storage-engineer adds storage-loader unknown-key refusal; then service-engineer wires it into DeploymentConfig.unknownKeys; test-engineer rules on the R-ADV20-AUDIT budget in WSL; then sbt check on Windows and in WSL, then code-reviewer.
```
