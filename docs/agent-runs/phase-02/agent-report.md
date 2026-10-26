This file is the orchestrator's relay of the agent report as given in this session, not the verbatim agent output.

# Phase 2 build-engineer reports

## Report 1: initial Phase 2 build (work order in prompt.md)

I've built the sbt build and pinned versions, and `sbt check` passes from a clean state. The main open issue is the Spark runtime on EMR. As far as I know, stock EMR 7.x ships Spark compiled for Scala 2.12, and Scala 3 code can only use Scala 2.13 libraries. So the Spark job JAR probably won't run on EMR's built-in Spark. I didn't check this against AWS docs; it needs your decision before Phase 6.

I couldn't create the empty module and top-level directories. Each one belongs to another agent, so they are listed under BLOCKED-ON below. Git doesn't track empty directories anyway, so each owner creates theirs with its first files.

### Version ledger (`project/Versions.scala`)

| Entry | Version | Scope / use |
|---|---|---|
| sbt | 1.11.7 | also in `project/build.properties` |
| scala | 3.3.6 | Scala 3 LTS, all projects |
| javaRelease | 17 | compile target for all bytecode |
| scalafmt | 3.9.4 | also in `.scalafmt.conf` |
| sbtScalafmt | 2.5.5 | plugin |
| sbtAssembly | 2.3.1 | plugin |
| sbtNativePackager | 1.11.1 | plugin |
| upickle | 4.1.0 | Compile, in `core`; the only JSON library |
| scalatest | 3.2.19 | Test, all projects; the only test framework |
| slf4j | 2.0.17 | Compile (logging API): `entityResolution`, `storage`, `rag`, `services` |
| logback | 1.5.18 | Runtime: `entityResolution`, `services` |
| hadoop | 3.4.1 | Provided: `hadoop-client-api`, `hadoop-client-runtime` |
| spark | 3.5.6 | Provided: `spark-sql`, Scala 2.13 build, used from Scala 3 |
| javaRuntimeImage | `eclipse-temurin:21.0.8_9-jre-noble` | services image base |

- **Plugin versions:** `project/plugins.sbt` has no version literals. A small `project/project/build.sbt` makes the ledger readable there too.
- **Mirror checks:** the sbt version in `build.properties` and the scalafmt version in `.scalafmt.conf` must be literals. `buildPolicyCheck` verifies both match the ledger.
- **Resolution:** all library and plugin versions downloaded from Maven Central. The Docker image tag was not checked because Docker isn't installed.

### Module dependency graph

```
core              <- (none)                 [upickle]
hadoop            -> core                   [hadoop: Provided]
entityResolution  -> core
sparkAnalytics    -> core                   [spark-sql 2.13: Provided]
storage           -> core
rag               -> core, storage
services          -> core, rag, storage     [Docker image]
contractTests     -> all seven              (tests/contracts; nothing depends on it)
root              aggregates all eight
```

There are no cycles. `buildPolicyCheck` runs first in `check` and enforces the `CLAUDE.md` boundaries, both direct and transitive. It also enforces the scope rules, pinning, the single JSON library and test framework, and what `core` may not contain.

### Aliases and `markTestRun`

- **`check`:** `buildPolicyCheck; scalafmtSbtCheck; scalafmtCheckAll; Test/compile; markTestRun`.
- **`markTestRun`:** runs all seven module test suites, then the contract tests in `tests/contracts`, then writes `.claude/.last-test-run`. Because the tests run inside the same task, `sbt markTestRun` on its own can't create the marker without passing tests.
- **AWS-free tests:** tests tagged `scholarchain.tags.RequiresAws` are skipped in every project. `domain-engineer` or `test-engineer` still need to define that tag.
- **`fmt`:** formats build files and sources.
- **`packageJobs`:** builds fat JARs for `hadoop`, `entityResolution` and `sparkAnalytics`.
- **`dockerLocal`:** `services/Docker/publishLocal`.

### Environment inputs

The build reads no environment variables; a search of the build files found no `getenv` or `sys.env`. Only the sbt launcher reads `JAVA_HOME`, `SBT_OPTS` and `JAVA_OPTS`. There are no secrets, endpoints, registries, account IDs or deploy steps in the build.

One future gap: Spark or Hadoop tests that write files on Windows will likely need `HADOOP_HOME` and `winutils.exe`. If that happens, it has to be documented.

### Packaging choices

- **Job JARs (`packageJobs`):** they include the Scala 3 library, the Scala 2.13 library, uPickle and `core`, and leave out Hadoop and Spark. I confirmed zero `org/apache/hadoop` and zero `org/apache/spark` classes in each JAR, which are about 8.7 MB.
- **Services image:** built with sbt-native-packager.
  - Pinned base image and a multi-stage build.
  - Non-root `USER 10001:10001`.
  - Heap flags `-XX:InitialRAMPercentage=50.0`, `-XX:MaxRAMPercentage=75.0` and `-XX:+ExitOnOutOfMemoryError`, confirmed in the staged `application.ini`.
  - No registry is set, and the image is not retagged as latest.
  - The image has no start script yet, because `services` has no main class until `service-engineer` adds one.
- **No `compose.yaml`:** nothing needs a local emulator yet, and Docker isn't installed. I'd add one when storage contract tests need DynamoDB Local or similar.
- **Not created:** `.jvmopts`, `.sbtopts` and `docker/` weren't needed.

### Compatibility risks

1. **High: EMR's Spark is built for Scala 2.12, as far as I know.** Scala 3 jobs need Spark's 2.13 build at runtime. Options:
   - an EMR release that ships Spark for Scala 2.13 or Spark 4.x;
   - EMR Serverless or EMR on EKS with a custom image containing a Scala 2.13 Spark;
   - a later version bump by `dependency-updater`.

   Locally, Scala 3 calling Spark 3.5.6 (2.13 build) through the DataFrame API worked in a probe. Spark's implicit encoders (`spark.implicits._`) won't work from Scala 3, so stick to `Row`, schemas and Java APIs.
2. **Medium:** Spark's `scala-xml_2.13` clashed with ScalaTest's `scala-xml_3` and broke the `sparkAnalytics` build. I removed `scala-xml_3` from that module only. That only matters for ScalaTest's HTML and JUnit-XML reports, which the build doesn't use.
3. **Low:** Hadoop MapReduce uses plain Java APIs, so Scala version doesn't matter there. The job JAR bundles its own Scala libraries; if they clash on EMR, `mapreduce.job.classloader=true` is the fallback.
4. **sbt 2.0.11:** I pinned sbt 1.11.7, not 2.x. I'm not confident that sbt-scalafmt, sbt-assembly and sbt-native-packager have stable sbt 2 releases, and I didn't test them. sbt 2 also changes how `test` behaves. Your 2.0.11 launcher started 1.11.7 without problems. Moving to sbt 2 is a separate decision for you.
5. The base image tag hasn't been confirmed to exist. Pinning it by digest would be stronger.
6. **Warnings:** I left out `-Werror` because Scala 3.3's unused-code warnings can be wrong. I can add it if you want warnings to fail the build.

### Java 21 / EMR verdict

- **Building on Java 21:** works. Everything compiles to Java 17 bytecode, which runs on 17 or 21.
- **Spark 3.5:** officially supports Java 8, 11 and 17; Java 21 support is official only from Spark 4.0. A local Spark run on Java 21 passed here.
- **Hadoop 3.4.1:** officially supports Java 8 and 11. Java 21 is not supported upstream.
- **EMR 7.x:** defaults to Amazon Corretto 17. Whether any EMR release supports Java 21 is unconfirmed; `infra-engineer` can check the AWS docs.
- **Recommendation:** use **Java 17 for EMR jobs**. Java 21 is fine for local development and the ECS services image.

### Hook issue for factory-engineer

`guard-dangerous.sh` blocked a Bash call because an `echo` label contained the words "AWS tag exclusion"; it read it as an `aws` command. No AWS call was involved, and I reran the same sbt probe without the label. Separately, the guard blocks even a read-only `ls` of the test marker, so the marker write can only be confirmed from sbt's own log line.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phase 2 - create the ScholarChain sbt multi-project build and repository skeleton (docs/course/spec.md, Phase 2), with human decisions: uPickle, ScalaTest, explicit sbt pin, .gitattributes LF for *.sh, Java 21/EMR verdict.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\build.sbt
  C:\Users\majee\scholarchain-cloud\project\build.properties
  C:\Users\majee\scholarchain-cloud\project\plugins.sbt
  C:\Users\majee\scholarchain-cloud\project\Versions.scala
  C:\Users\majee\scholarchain-cloud\project\BuildPolicy.scala
  C:\Users\majee\scholarchain-cloud\project\project\build.sbt
  C:\Users\majee\scholarchain-cloud\.scalafmt.conf
  C:\Users\majee\scholarchain-cloud\.gitignore
  C:\Users\majee\scholarchain-cloud\.gitattributes
FILES MODIFIED: none (no pre-existing file touched)
COMMANDS RUN (all output observed):
  sbt Test/compile -> first run: scaladoc comment error in BuildPolicy.scala (fixed); second run: scala-xml _3/_2.13 cross-version conflict in sparkAnalytics (fixed); third run: [success]
  sbt fmt -> reformatted build.sbt, BuildPolicy.scala, Versions.scala
  sbt check -> [success]; "build policy: OK"; "tests passed; updated ...\.claude\.last-test-run"
  Probe A: sbt "set core/Test/unmanagedSourceDirectories += <scratch>/probe-pass" markTestRun -> 1 test passed (uPickle on Scala 3); RequiresAws-tagged test excluded; marker updated
  Probe B: sbt "set storage/Test/unmanagedSourceDirectories += <scratch>/probe-fail" markTestRun -> 1 TEST FAILED, task aborted, no marker-update line
  Probe C: sbt "set sparkAnalytics/Test/... <scratch>/probe-spark" sparkAnalytics/test -> Spark 3.5.6 (2.13 build) DataFrame job from Scala 3 on Java 21, Windows, local[1]: passed
  Probe D: buildPolicyCheck with injected Spark-in-core, compile-scope scalatest, circe, munit, latest.release, compile-scope logback -> 10 violations, failed as intended
  Probe E: injected cyclic edges -> rejected by sbt ("Cyclic reference"); injected services->hadoop and storage->entityResolution -> 4 violations including transitive reach
  sbt packageJobs services/Docker/stage -> success; JARs contain 0 Spark and 0 Hadoop classes; Dockerfile and application.ini inspected
  sbt clean; sbt Test/compile -> [success]; sbt check -> [success], marker updated (final run, after the last source change)
  bash .claude/hooks/validate-agent-files.sh -> RESULT: PASS - 221 passed, 0 failed
  git check-attr eol -> .claude/hooks/*.sh: lf, build.sbt: lf
TEST RESULTS: No module or contract test sources exist yet; check runs zero tests and passes. Probes A-C show test execution, AWS-tag exclusion, and fail-closed marker behaviour.
VALIDATION RESULTS: sbt check PASS (clean state); buildPolicyCheck rules each probed with a failing input; constitution validator PASS. The final git status shows only the 9 files above (all untracked).
ASSUMPTIONS:
  - Contract tests that need AWS carry the ScalaTest tag "scholarchain.tags.RequiresAws" (to be defined by domain-engineer or test-engineer).
  - entityResolution runs as a standalone JVM job (it may not depend on hadoop or spark), so it gets a fat JAR and Runtime logback.
  - Hadoop and Spark jobs get no logging backend; EMR provides it.
  - Only dependencies needed by Phase 2 are pinned; AWS SDK, HTTP, and config libraries are added by build-engineer when a module owner requests them.
RISKS: EMR Spark Scala 2.12 vs Scala 3 (high, needs a human decision); Java 21 not officially supported by Spark 3.5, Hadoop 3.4, or EMR 7 by default (use Java 17 on EMR); scala-xml_3 exclusion in sparkAnalytics; base image tag not checked (no Docker); Windows winutils/HADOOP_HOME for Spark or Hadoop file writes in tests; sbt 1.11.7 chosen over sbt 2.x; the services image has no start script until a main class exists.
MANUAL ACTION REQUIRED:
  1. Human: decide the EMR Spark runtime strategy for Scala 3 (see risk 1) before Phase 6.
  2. Human: decide whether to stay on sbt 1.11.7 or plan an sbt 2.x migration.
  3. Human: optionally run `git add --renormalize .` when committing, so .gitattributes applies to tracked files (hooks are already LF in index and worktree).
  4. Install Docker to exercise `sbt dockerLocal` (`services/Docker/stage` already verified).
BLOCKED-ON OWNER: (only for directory creation outside build-engineer ownership; no write was attempted)
  - modules/core/src/{main,test}/scala -> domain-engineer
  - modules/hadoop/src/{main,test}/scala -> hadoop-engineer
  - modules/entity-resolution/src/{main,test}/scala -> entity-resolution-engineer
  - modules/spark/src/{main,test}/scala -> spark-engineer
  - modules/storage/src/{main,test}/scala -> storage-engineer
  - modules/rag/src/{main,test}/scala and prompts/ -> rag-engineer
  - modules/services/src/{main,test}/scala -> service-engineer
  - tests/{contracts,integration,end-to-end,adversarial} -> test-engineer
  - datasets/{scripts,schemas,samples} -> dataset-engineer
  - infra/terraform/{environments,modules}, scripts/ -> infra-engineer
  - releases/ -> deploy-engineer
  - experiments/, load-tests/ -> experiment-engineer
  - reports/ -> documentation-engineer
  - docs/incidents/ -> incident-responder
  - guard-dangerous.sh false positive on "aws" text in an echo label -> factory-engineer
BLOCKED-ON EVIDENCE: docs/agents.md section 2 assigns each path above to the named agent; guard-ownership.sh blocks build-engineer writes there. Git does not track empty directories, so each owner creates the root with its first file. sbt compiles with the roots absent (observed).
NEXT GATE: code-reviewer review of the 9 files (expect APPROVE / REQUEST_CHANGES), then human ratification in docs/agent-runs/phase-02/human-gate.md. Changes are left uncommitted.
```

## Report 2: repair 01 (Scala 2.12 for Spark; work order in repair-01.md)

I've made the repair: `sparkAnalytics` now builds on Scala 2.12.18 against Spark 3.5.6, and `core` builds for both Scala 3.3.6 and 2.12.18. Everything else stays Scala 3. `sbt clean`, `sbt Test/compile` and `sbt check` all passed after the last change, and the new policy rules fail on bad inputs as intended.

**How the cross-build works:** I added the sbt-projectmatrix plugin. It turns `core` into two sbt projects, `core3` and `core2_12`, both using the same `modules/core` sources. `sparkAnalytics` depends on `core2_12`; every other module depends on `core3`. A plain `crossScalaVersions` setting wouldn't work here, because a module can't pick which Scala build of `core` it depends on that way.

**uPickle choice:** I kept 4.1.0. It is published for both Scala 2.12 and Scala 3; both resolved, and the same shared source round-trips JSON identically on both builds.

**Removed workarounds:** the Scala 2.13 Spark setting and the scala-xml exclusion are both gone. Spark and ScalaTest now resolve the same Scala 2.12 scala-xml, so the conflict no longer occurs.

### Rule for code in `core`

Shared sources in `modules/core/src/*/scala` must compile on both Scala 3.3.6 and Scala 2.12.18. That means no `enum`, no `given`/`using`, no opaque types, no extension methods, no top-level definitions and no `derives`. Use sealed traits with case classes, `implicit val rw: ReadWriter[T] = macroRW` in companion objects, and plain implicits. Code for only one version can go in `src/*/scala-3` or `src/*/scala-2.12`. `domain-engineer` should record this rule in `modules/core`.

### Version ledger (`project/Versions.scala`)

| Entry | Version | Scope / use |
|---|---|---|
| sbt | 1.11.7 | mirrored in `project/build.properties` and checked |
| scala | 3.3.6 | core3, hadoop, entityResolution, storage, rag, services, contractTests |
| scala212 (new) | 2.12.18 | core2_12 and sparkAnalytics |
| javaRelease | 17 | bytecode target on both Scala lines |
| scalafmt | 3.9.4 | mirrored in `.scalafmt.conf` and checked |
| sbtScalafmt | 2.5.5 | plugin |
| sbtAssembly | 2.3.1 | plugin |
| sbtNativePackager | 1.11.1 | plugin |
| sbtProjectMatrix (new) | 0.11.0 | plugin, for the core cross-build |
| upickle | 4.1.0 | Compile (core), both Scala builds |
| scalatest | 3.2.19 | Test, both Scala builds |
| slf4j | 2.0.17 | Compile (logging API): entityResolution, storage, rag, services |
| logback | 1.5.18 | Runtime: entityResolution, services |
| hadoop | 3.4.1 | Provided |
| spark | 3.5.6 | Provided, now the Scala 2.12 build (`spark-sql_2.12`) |
| javaRuntimeImage | `eclipse-temurin:21.0.8_9-jre-noble` | services image base |

### Module dependency graph

```
core (matrix, modules/core) ── core3     [Scala 3.3.6]   upickle_3
                            └─ core2_12  [Scala 2.12.18] upickle_2.12
hadoop            [3.3.6]   -> core3                 hadoop-client-api/runtime: Provided
entityResolution  [3.3.6]   -> core3
sparkAnalytics    [2.12.18] -> core2_12              spark-sql_2.12: Provided
storage           [3.3.6]   -> core3
rag               [3.3.6]   -> core3, storage
services          [3.3.6]   -> core3, rag, storage
contractTests     [3.3.6]   -> core3, hadoop, entityResolution, storage, rag, services
root aggregates all ten projects; there are no cycles.
```

`contractTests` no longer depends on `sparkAnalytics`, because a Scala 3 suite can't use Scala 2.12 classes. Spark outputs should be checked through the file contracts defined in `core`.

### New policy rules (each probed with a failing input)

- **`core` must build for exactly Scala 3.3.6 and 2.12.18, through the matrix.** Moving `core2_12` to 3.3.6 failed with "`'core' must build for Scala 2.12.18 and 3.3.6 only (found 3.3.6)`".
- **`sparkAnalytics` must be Scala 2.12.18 only.** Setting it to 3.3.6 failed with the matching message.
- **No other module may be cross-built.** Giving `storage` two Scala versions failed twice: on the version set, and because only `core` may cross-build.
- **A project may only depend on a project with the same Scala binary version.** Wiring `rag` to `core2_12` failed. This rule also fired in the other probes, where `sparkAnalytics` ended up depending on a mismatched build.
- **No regressions:** Spark in `core`, circe in `rag`, and a `services -> hadoop` edge still produced six violations.

### Packaging (`packageJobs`, observed)

| JAR | Size | Spark / Hadoop classes | Scala runtime inside |
|---|---|---|---|
| `scholarchain-spark-analytics-0.1.0.jar` | 1.15 MB | 0 / 0 | only Scala 2.12 libraries (uPickle 4.1.0 and its dependencies); no Scala 3 code and no standard library, since EMR supplies Scala 2.12 |
| `scholarchain-hadoop-0.1.0.jar` | 8.76 MB | 0 / 0 | bundles the Scala 3 library and the 2.13 standard library (Hadoop provides no Scala) |
| `scholarchain-entity-resolution-0.1.0.jar` | 9.81 MB | 0 / 0 | same as the Hadoop JAR |

On the runtime classpath, the Spark build resolves only `_2.12` artifacts plus `scala-library-2.12.18`.

A local probe ran a Spark 3.5.6 job on Scala 2.12.18 with core's uPickle on the classpath. It passed on Java 21 and Windows. Spark's `spark.implicits._` encoders now work, which removes the earlier "DataFrame API only" limit for Spark code.

### Compatibility risks

1. **Formatting dialects.** `.scalafmt.conf` now sets one dialect per source folder:
   - shared `core` code uses `scala212source3`;
   - `core/src/*/scala-3` uses `scala3`;
   - `core/src/*/scala-2.12` and `modules/spark/src` use `scala212`.

   The shared `core` dialect can still accept a few Scala 3-only constructs that Scala 2.12 then rejects. The compile step of `sbt check` catches these, because both `core` builds always compile. These folder rules haven't been tried on real `core` sources yet.
2. **uPickle macros differ between versions.** Use `macroRW` in companion objects, which works on both. `derives ReadWriter` is Scala 3 only. Default values, `@key`, sealed hierarchies and `Option` encoding should be covered by `core` tests that run on both builds; `moduleTests` already runs `core3` and `core2_12`.
3. **Scala 2.12.18 with a Java 17 target.** `-release 17` was accepted and the probes ran on Java 21. EMR 7.x defaults to Java 17, which fits.
   - EMR ships Scala 2.12.17 or 2.12.18 depending on release. Code compiled with 2.12.18 can call 2.12.17 library methods that 2.12.18 doesn't have. This is low risk, but `dependency-updater` should match `scala212` to the chosen EMR release.
   - `-Xsource:3` on 2.12 changes a few compiler behaviours. That's intended, to keep shared code close to Scala 3.
4. **Spark version.** 3.5.6 should match the Spark 3.5.x on the target EMR 7.x release. Confirm against that release's notes when `infra-engineer` picks it in Phase 12.
5. **Generated directories.** sbt-projectmatrix creates `.sbt/matrix/`, which is now in `.gitignore`. sbt also creates `modules/*/target` and `tests/contracts/target`; these are build output and are ignored.
6. **Carried over from the first report:** the base image tag hasn't been confirmed (no Docker installed); Windows Spark or Hadoop tests that write files will need `HADOOP_HOME` and `winutils`; sbt is pinned to 1.11.7, not 2.x; the services image has no start script until a main class exists.

### Java 21 / EMR verdict

Unchanged. Java 21 is fine for building and running tests locally, and for the services container. Use Java 17 for EMR jobs, which is EMR 7.x's default Corretto 17. All bytecode targets Java 17.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phase 2 repair 01 - sparkAnalytics on Scala 2.12.18 with Spark 3.5.6 Scala 2.12 artifacts (Provided); core cross-built for Scala 3.3.6 and 2.12.18; other modules Scala 3 only; uPickle version for both lines; remove the 2.13 Spark and scala-xml workarounds; extend buildPolicyCheck for the cross-build rules.
FILES CREATED: none in this repair (Phase 2 files remain untracked)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\project\Versions.scala (added scala212, sbtProjectMatrix; Spark comment; ledger map)
  C:\Users\majee\scholarchain-cloud\project\plugins.sbt (added sbt-projectmatrix)
  C:\Users\majee\scholarchain-cloud\project\BuildPolicy.scala (logical modules by location; Scala version, cross-build, and binary-match rules)
  C:\Users\majee\scholarchain-cloud\build.sbt (core project matrix; sparkAnalytics on 2.12; per-version scalac options; workarounds removed; contractTests no longer depends on sparkAnalytics; policy collects Scala versions)
  C:\Users\majee\scholarchain-cloud\.scalafmt.conf (dialect per folder for core and spark)
  C:\Users\majee\scholarchain-cloud\.gitignore (.sbt/)
COMMANDS RUN (output observed):
  sbt projects Test/compile -> success; projects core3, core2_12 listed
  sbt fmt; sbt clean
  sbt check -> FAILED once (policy read the matrix's synthetic location .sbt/matrix/*); fixed by locating projects via sourceDirectory
  sbt check -> success
  Policy probes: core2_12 on 3.3.6 -> 2 violations; sparkAnalytics on 3.3.6 + storage cross-built + rag->core2_12 -> 5 violations; regression (Spark in core, circe, services->hadoop) -> 6 violations
  core3/test core2_12/test sparkAnalytics/test with scratch probes -> 3 passed (Scala 3 stdlib 2.13.16; 2.12.18; Spark 3.5.6 on 2.12.18)
  sbt clean packageJobs -> 3 JARs built; contents inspected (table above); show sparkAnalytics/Runtime/fullClasspath -> only _2.12 artifacts
  sbt clean; sbt Test/compile -> success; sbt check -> success, "tests passed; updated ...\.claude\.last-test-run" (final run, after the last source change)
  bash .claude/hooks/validate-agent-files.sh -> PASS 221/0/0
  grep for for3Use2_13|scala-xml|ExclusionRule in the build -> no matches
TEST RESULTS: No repository test sources exist yet; check passes with zero tests. Scratch probes: 3/3 passed. They are not part of the repository.
VALIDATION RESULTS: buildPolicyCheck OK on the real build; every new rule fails on its probe input; constitution validator PASS.
ASSUMPTIONS: uPickle 4.1.0 suits both lines (both resolved and both probes passed); Spark 3.5.6 matches the target EMR 7.x release; Spark contract tests are file-contract tests in core3/contractTests, or a future Scala 2.12 suite under tests/** added by build-engineer on request.
RISKS: scalafmt dialect overlap in shared core code (caught by dual compile); uPickle macro differences (use macroRW; test on both builds); Scala 2.12.18 vs EMR 2.12.17 runtime; Spark 3.5.6 vs the chosen EMR release; carried-over risks 6 above.
MANUAL ACTION REQUIRED:
  1. Human: approve this repair (sbt-projectmatrix 0.11.0 is a new plugin in the ledger).
  2. domain-engineer (via orchestrator): adopt the core cross-compile rule (no enum, given/using, opaque types, extension methods, top-level definitions, or derives in shared core sources; use macroRW).
  3. infra-engineer (Phase 12): confirm the EMR 7.x release's Spark and Scala patch versions; dependency-updater aligns spark and scala212 if they differ.
  4. Carried over: directory roots owned by other agents (first report), `git add --renormalize .` at commit, Docker for dockerLocal.
BLOCKED-ON OWNER: unchanged from the first Phase 2 report (directory roots owned by other agents; guard-dangerous false positive -> factory-engineer)
BLOCKED-ON EVIDENCE: docs/agents.md section 2 ownership rows; no writes attempted outside build-engineer paths.
NEXT GATE: human approval of this repair (code-reviewer not run or requested, per the work order). Changes are left uncommitted.
```

## Report 3: repair 02 (review findings; work order in repair-02.md)

I fixed the five findings in scope (1, 4, 5, 6 and 7) and left findings 2, 3 and 8 alone. After the last change, `sbt clean` then `sbt check` passed, and the constitution validator passed (221 passed, 0 failed). Every rule I changed fails when given a bad input. Everything is uncommitted.

### Per-finding summary

**Finding 1 (major), `markTestRun` now runs every step of `check` itself** (`build.sbt` 213-220, 261-296)
- It runs, in order: the policy check, both format checks over every project, `Test/compile` over every project, the module tests, the contract tests, and only then writes the marker. If any step fails, nothing is written.
- The tests are called directly, so `set moduleTests := {}` no longer skips them.
- The comment at 261-268 now says what this protects against and what it doesn't. It does not stop a deliberate in-session override such as `set markTestRun := ...`, redefining `test` or `scalafmtCheckAll` with `set`, or `eval`/`consoleProject`. Those count as build edits, and the hooks and code review cover them.
- The marker text in `writeMarker` (`project/BuildPolicy.scala` 286-296) now lists the steps that passed instead of "sbt check passed".
- The `check` alias (around line 303) still lists the steps, so failures show up early. The cost is about 7 seconds of repeated format checking, since `markTestRun` runs them again.

**Finding 4 (minor), the root project is now checked** (`project/BuildPolicy.scala` 18, 86, 130-140, 163-180, 227-230)
- The root counts as a module like the others, so the Scala version, binary-match, graph and library rules all apply to it.
- It may have no classpath dependencies.
- It may declare no libraries apart from the Scala library sbt adds automatically.
- The message for an empty allow-list now says "allowed: none".

**Finding 5 (minor, partial fix as ordered), test counts are printed**
- New file `project/TestTally.scala`: a build-level test listener counts results by status, wired in at `build.sbt` 50-51.
- After the tests, `markTestRun` prints `tests reported: N (succeeded, failed, errors, skipped, ignored, canceled, pending)`.
- I can't count tests excluded by the `RequiresAws` tag, because ScalaTest drops them before they run and sends no event for them. The summary says so, and instead prints how many test source files mention `RequiresAws`.
- Zero tests still counts as a pass, and there is no minimum-test rule.

**Finding 6 (minor), dataset bytes are never converted** (`.gitattributes` 26-40)
- `*.xml`, `*.dtd`, `*.csv`, `*.tsv`, `*.jsonl` and `datasets/**` are set to `-text` (and `datasets/**` also clears `eol`). These rules come after the text rules, so they win.
- **Choice for `datasets/**/*.sh`: kept as LF.** These are repository scripts written by `dataset-engineer`, not upstream data, so no upstream checksum applies. They need LF to run under bash, the same problem the hooks had. A final rule restores LF for them.

**Finding 7 (minor), no blanket `*.log` ignore** (`.gitignore` 38-42, 49-62)
- sbt and tool logs are already covered by `target/`.
- I added anchored ignores only for the logs tools write to working directories: Terraform `crash.log` / `crash.*.log` at the repository root and under `infra/**`, plus Spark's `derby.log` and JVM `hs_err_pid*.log` / `replay_pid*.log` at the root and under `modules/**` and `tests/**`.
- Logs under `docs/agent-runs/` and `experiments/` stay trackable.

### Probe results (scratch `set` probes and scratch sources only, nothing committed)

| Probe | Result |
|---|---|
| `markTestRun` with circe added to `rag` | Failed at the policy check (2 violations); no marker line |
| `markTestRun` with a badly formatted scratch source in `core3` | Failed at the format check ("1 files must be formatted"); no marker line |
| `set moduleTests := {}`, `set awsFreeContractTests := {}`, plus a failing test in `storage` | The test still ran and failed (`*** 1 TEST FAILED ***`); no marker line |
| Root depends on `sparkAnalytics`, plus upickle declared on the root | Rejected with 3 violations: forbidden edge, Scala binary mismatch, and the root-library rule |
| Root depends on `hadoop` | Rejected: "'root' must not depend on 'hadoop' (allowed: none)" |
| Passing run: 1 normal test and 1 `RequiresAws`-tagged test | "Total number of tests run: 1"; "tests reported: 1 (succeeded 1, ...)"; "1 test source file(s) reference RequiresAws"; marker updated |
| Final `sbt check` after a clean | Passed; "tests reported: 0 ..."; "all check steps passed; updated ...\.claude\.last-test-run" |

**`git check-attr`:**

| Path | text | eol |
|---|---|---|
| `.claude/hooks/x.sh` | set | lf |
| `datasets/scripts/x.sh` | set | lf |
| `build.sbt` | set | lf |
| `datasets/samples/x.xml` | unset | unspecified |
| `datasets/schemas/x.json` | unset | unspecified |
| `datasets/dataset-manifest.yaml` | unset | unspecified |
| top-level `x.csv` | unset | unspecified |

**`git check-ignore -v --no-index`:**
- Ignored: `target/streams/x.log`, `modules/core/target/x.log`, `project/target/x.log`, `derby.log`, `modules/spark/derby.log`, `hs_err_pid123.log`, `modules/hadoop/hs_err_pid9.log`, `crash.log`, `infra/terraform/environments/dev/crash.log`.
- Not ignored: `docs/agent-runs/phase-02/x.log`, `experiments/x/x.log`, `experiments/run1/raw/derby.log`.

### New risks

1. `-text` on `*.xml` applies everywhere, including future resource files such as `logback.xml`. Those, and text files under `datasets/` such as the manifest and schemas, will be committed with whatever line endings the author's editor used, CRLF included. That is the price of byte-exact dataset files.
2. The test tally is shared state inside the sbt session and is reset at the start of each `markTestRun`. Two `markTestRun` runs at once in one session would mix their counts; `check` never does that.
3. Two more guard-hook false positives for `factory-engineer`. A path argument `scripts/deploy.sh` given to `git check-attr` was blocked as a script execution. A read-only `git check-attr` that included `.claude/hooks/x.sh` was blocked as a "constitution shell write", although the same path had passed in an earlier `check-attr`. In both cases I narrowed the read-only query rather than working around a blocked action. The hooks-path result comes from the earlier, unblocked run.
4. Someone else created `docs/agent-runs/phase-02/decisions.md`, which is human-owned. I did not touch it.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phase 2 repair 02 - fix code-reviewer findings 1, 4, 5 (partial), 6, 7; findings 2, 3, 8 explicitly out of scope and untouched.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\project\TestTally.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\build.sbt (testListeners; everyProject; markTestRun runs all check steps in order; corrected comment)
  C:\Users\majee\scholarchain-cloud\project\BuildPolicy.scala (root policed; root-library rule; "allowed: none"; marker text)
  C:\Users\majee\scholarchain-cloud\.gitattributes (dataset -text block; LF for datasets/**/*.sh)
  C:\Users\majee\scholarchain-cloud\.gitignore (removed *.log; anchored crash, derby, hs_err, replay logs)
COMMANDS RUN (output observed):
  sbt fmt; sbt check -> first run FAILED (unscoped scalafmtSbtCheck reference inside markTestRun); fixed with Compile / scalafmtSbtCheck; second run success
  Probes in the table above (all observed)
  git check-attr text eol (sample paths); git check-ignore -v --non-matching --no-index (sample log paths)
  sbt fmt; sbt clean; sbt check -> success (final, after the last change)
  bash .claude/hooks/validate-agent-files.sh -> RESULT: PASS - 221 passed, 0 failed, 0 warnings
TEST RESULTS: No repository tests exist yet; final check reports "tests reported: 0". Scratch probes behaved as intended (failures blocked the marker; passing run counted 1 test and 1 tag-referencing file).
VALIDATION RESULTS: buildPolicyCheck OK on the real build; new root rules and markTestRun steps each fail on their probe input; attributes and ignores as listed above.
ASSUMPTIONS: The Scala library sbt adds automatically is the only acceptable root libraryDependency; datasets/**/*.sh are repository source and need LF; dataset-engineer keeps upstream data under datasets/ or in the listed extensions.
RISKS: -text on all *.xml and datasets/** keeps CRLF if authored that way; session-shared test tally; tag-excluded tests are not countable (only referencing files are counted); check repeats about 7 s of format checking; guard-dangerous false positives (report to factory-engineer).
MANUAL ACTION REQUIRED:
  1. Human: approve repair 02.
  2. Human: when committing, `git add --renormalize .` is safe; tracked files are not affected by the new dataset rules (no dataset files exist yet).
  3. Carried over: directory roots owned by other agents, Docker for dockerLocal, EMR release confirmation (infra-engineer, Phase 12).
BLOCKED-ON OWNER: factory-engineer (guard-dangerous false positives: an aws keyword in echo text, a script path given as a git check-attr argument, and a read-only check-attr on a .claude/hooks path); otherwise unchanged from earlier Phase 2 reports.
BLOCKED-ON EVIDENCE: Hook messages SCRIPT-EXECUTOR and CONSTITUTION-SHELL-WRITE observed on read-only git check-attr commands in this repair; AWS-MUTATION on an echo label in the original Phase 2 run.
NEXT GATE: human approval of repair 02 (code-reviewer not run or requested, per the work order). Changes are left uncommitted.
```
