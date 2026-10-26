This file is the orchestrator's relay of the agent report as given in this session, not the verbatim agent output.

# Phase 2 repair 01: Scala 2.12 for Spark

## Work order (human to orchestrator)

Not yet. First use the build-engineer agent for a repair to the build, based on the course instructor's answer that Spark jobs may use Scala 2.12 while the project stays Scala 3 with a core module that compiles for both versions. EMR 7.x runs Spark 3.5.x on Scala 2.12 (all 7.x releases list Scala 2.12.17 or 2.12.18).

Changes:
- sparkAnalytics compiles with Scala 2.12 (pin 2.12.18 in the version ledger) and uses the Spark 3.5.x Scala 2.12 artifacts, with Spark Provided. Pin the Spark version to one used by a current EMR 7.x release, for example 3.5.6.
- core cross-builds for Scala 3.3.6 and Scala 2.12.18. sparkAnalytics depends on the Scala 2.12 build of core.
- Every other module stays Scala 3.
- Choose a uPickle version that supports Scala 2.12 and Scala 3, pin it, and say which one in the report.
- Remove the Scala 2.13 Spark workaround and the scala-xml exclusion if they are no longer needed.
- Extend the build policy check so it fails if core is not cross-built, if sparkAnalytics is not on Scala 2.12, or if any module other than core and sparkAnalytics is cross-built.
- Record the rule in the report: code in core must compile on both Scala 3 and Scala 2.12, so no enums, given/using, or opaque types there.

Change only the build files you own. Run sbt clean and sbt check, then report the updated version ledger and any compatibility risk. Do not run the code reviewer yet. Stop for my approval.

## Result (build-engineer report as given in this session)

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
