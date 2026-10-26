This file is the orchestrator's relay of the agent report as given in this session, not the verbatim agent output.

# Phase 2 code-reviewer reports

## Review 1: after repair 01. VERDICT: REQUEST_CHANGES

I'm requesting changes. One major finding: the test marker can be written without the build policy or format checks having run. There are also seven minor findings. The nine files otherwise meet most of the Phase 2 gate, and every changed path is owned by build-engineer.

**What passes (checked against the actual lines)**
- **No application logic (item 1):** there are no `src/**` files under `modules/` or `tests/`. `BuildPolicy.scala` contains only build policy.
- **Module graph (item 2):** it matches the CLAUDE.md boundaries and has no cycles (`build.sbt:114-192`). `contractTests` no longer depends on `sparkAnalytics` (`build.sbt:190`), and nothing depends on it.
- **Pinning (item 3):** every library and plugin version refers to `Versions.*`. `build.properties` and `.scalafmt.conf` are mirrored and checked (`BuildPolicy.scala:162-165`). `dockerUpdateLatest := false`.
- **Scopes (item 4):** Hadoop and Spark are Provided, ScalaTest is Test, and logback is Runtime (`build.sbt:45,93,120-121,140`).
- **One JSON library, one test framework (item 5):** uPickle and ScalaTest only.
- **The `check` alias (item 6):** it runs in the right order (`build.sbt:273-276`). `Def.sequential` means a failing test aborts before `writeMarker` runs.
- **Environment and secrets (item 7):** no environment variables, secrets, endpoints or registry settings.
- **Cross build (item 8):** matches the work order exactly (`build.sbt:101-143`). The Scala-version, single-matrix and same-binary-version rules are enforced at `BuildPolicy.scala:151-194`. The Scala 2.13 workaround and the scala-xml exclusion are gone.
- **Container and line endings:** the image uses a pinned Temurin JRE tag, user and group 10001, and RAM-percentage heap flags (`build.sbt:170-181`). `.gitattributes:7` sets `*.sh text eol=lf`, and the `.scalafmt.conf` per-folder dialects are as described.

**Major**
1. **`build.sbt:257-266`, `BuildPolicy.scala:273`: the marker claims "sbt check passed" when check did not run.**
   - `markTestRun` runs only the tests. It never runs `buildPolicyCheck`, `scalafmtSbtCheck`, `scalafmtCheckAll` or `Test/compile`. Yet it writes `sbt check passed at ...`.
   - **Failing input:** add `"io.circe" %% "circe-core" % "<v>"` (or a badly formatted file), then run `sbt markTestRun`. Tests pass and the marker is written.
   - **Impact:** `.claude/hooks/verify-tests-ran.sh:5,46` and `.claude/commands/deploy.md:20` treat the marker as proof that `sbt check` passed. Code that violates the policy or the formatting rules clears both gates.
   - The comment at `build.sbt:255-256` ("cannot forge the marker") is also overstated. `sbt 'set moduleTests := {}' markTestRun` forges it, and only the permission prompt stands in the way.
   - **Fix:** put the policy, format and compile steps inside `markTestRun`'s own sequence.
   - Owner: build-engineer.

**Minor**
2. **`BuildPolicy.scala:233-234`: pinning is matched by value, not by where the version comes from.**
   - Any version string equal to some ledger value passes.
   - **Failing input:** `"org.example" % "x" % "17"` (matches `javaRelease`), or an inline `"2.0.17"` typed into `build.sbt`.
   - `project/plugins.sbt`, `project/project/build.sbt`, `dependencyOverrides` and jars dropped into `lib/` are not checked at all.
   - Owner: build-engineer.
3. **`BuildPolicy.scala:43-67,236-246`: the deny-lists compare exact names and are incomplete.**
   - **Failing input:** `"io.circe" % "circe-core_3"` (the name carries the suffix, so it slips through), `jackson-databind`, `gson`, `junit`/`junit-interface`, `log4j-core`.
   - This is mitigated only by finding 2's ledger check, which is itself weak.
   - Owner: build-engineer.
4. **`BuildPolicy.scala:130-131,153,161`: the root project is exempt from every rule.**
   - **Failing input:** `root.dependsOn(sparkAnalytics)`, or `libraryDependencies += <any library>` on root. No violation is reported, and `./src` would compile without the shared settings.
   - Owner: build-engineer.
5. **`build.sbt:46-48,257-265`: tests skipped by the RequiresAws tag are invisible, and zero tests counts as a pass.**
   - The `-l scholarchain.tags.RequiresAws` exclusion applies to every module. ScalaTest does not count excluded tests in its summary.
   - **Failing input:** a non-AWS suite tagged with that name, or a build with no tests at all (the current state). Either way the marker is still written.
   - **Fix:** log how many tests were excluded, or require that at least one test ran.
   - Owner: build-engineer.
6. **`.gitattributes:4`: dataset files are normalized by `* text=auto`.**
   - `*.xml`, `*.dtd`, `*.csv`, `*.tsv` and `*.jsonl` get no `eol`/`-text` rule. CRLF in upstream files is normalized on commit, and Windows checkouts with autocrlf turn it back into CRLF.
   - **Impact:** dataset sample checksums drift away from the upstream source, which breaks provenance.
   - Owner: build-engineer.
7. **`.gitignore:50`: the global `*.log` rule can hide evidence.**
   - Command-output logs under `docs/agent-runs/**` or raw results under `experiments/**` would silently never be committed.
   - **Fix:** scope the rule to build and runtime locations.
   - Owner: build-engineer.
8. **`.claude/agents/build-engineer.md:27` and `docs/course/spec.md:1011` still say "Scala 3 everywhere".**
   - The approved design builds `sparkAnalytics` and `core2_12` on Scala 2.12. There is no `docs/agent-runs/phase-02/` decision record yet.
   - The constitution and the build disagree until the human records the decision and the build-engineer law is amended.
   - Owner: human (decision record), then factory-engineer (law amendment).

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 2 read-only review of build.sbt, project/build.properties, project/plugins.sbt, project/Versions.scala, project/BuildPolicy.scala, project/project/build.sbt, .scalafmt.conf, .gitignore, .gitattributes
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] build.sbt:257-266 (marker text BuildPolicy.scala:273) - add a circe dependency or misformat a file, then run `sbt markTestRun` - marker "sbt check passed" is written without buildPolicyCheck, scalafmt checks, or Test/compile; verify-tests-ran.sh and /deploy precondition accept it; `set moduleTests := {}` also forges it despite build.sbt:255-256 claim - owner: build-engineer
  - [minor] project/BuildPolicy.scala:233-234 - `"org.example" % "x" % "17"` or inline "2.0.17" in build.sbt - passes the pin check by coincidental value match; plugins.sbt, project/project/build.sbt, dependencyOverrides, unmanaged lib/ jars unchecked - owner: build-engineer
  - [minor] project/BuildPolicy.scala:43-67,236-246 - `"io.circe" % "circe-core_3"`, jackson-databind, gson, junit, junit-interface, log4j-core - second JSON, test, or logging library not detected by exact-name denylists - owner: build-engineer
  - [minor] project/BuildPolicy.scala:130-131,153,161 - `root.dependsOn(sparkAnalytics)` or root libraryDependencies - root is exempt from every graph, binary, and library rule - owner: build-engineer
  - [minor] build.sbt:46-48,257-265 - suite tagged scholarchain.tags.RequiresAws, or zero discovered tests - excluded tests are invisible in output and the marker is written with no tests run - owner: build-engineer
  - [minor] .gitattributes:4 - CRLF DBLP XML, DTD, CSV, TSV, or JSONL sample committed or checked out on Windows - EOL normalization changes bytes, dataset checksums and provenance drift - owner: build-engineer
  - [minor] .gitignore:50 - command-output .log under docs/agent-runs/** or raw results under experiments/** - evidence silently not committed - owner: build-engineer
  - [minor] .claude/agents/build-engineer.md:27 (and docs/course/spec.md:1011) - "Scala 3 everywhere" vs approved Scala 2.12 sparkAnalytics/core2_12 design; no docs/agent-runs/phase-02 decision record - constitution and build disagree - owner: human (record), factory-engineer (law amendment)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Items 1-5, 7, 8 verified conforming in file contents; item 6 alias order conforms and a failing test blocks the marker, but markTestRun alone bypasses the policy, format, and compile steps (major finding). Ownership: all reviewed paths are build-engineer paths; module and test target/ output is gitignored. contractTests no longer depends on sparkAnalytics; the Scala 2.13 workaround and scala-xml exclusion are absent.
ASSUMPTIONS: The sbt-projectmatrix row ids are core3 and core2_12, and sourceDirectory resolves to modules/core/src, as build.sbt:231-233 states. The build-engineer report that sbt Test/compile and sbt check pass was not reproduced. The Scala 2.12 cross build is human-approved per this work order.
RISKS: Hadoop 3.4.1 and Spark 3.5.6 compile versions may be newer than the EMR 7.x release's runtime patch versions (cannot be verified from the files). entityResolution's assembly bundles logback-classic and slf4j-api 2.x, which can clash with the EMR Hadoop logging binding. Spec "empty module source roots" cannot be tracked by git without placeholder files under paths owned by other agents.
MANUAL ACTION REQUIRED: Human to record the Scala 2.12 Spark decision in docs/agent-runs/phase-02/human-gate.md.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: build-engineer repair (major finding first, then the minors), rerun sbt Test/compile and sbt check, then re-review by code-reviewer; factory-engineer amendment of build-engineer law 1 after the human decision.
```

## Review 2: fresh re-review after repair 02. VERDICT: APPROVE

I re-reviewed the ten files and checked each claim against the file contents. I didn't trust the builder's descriptions or run anything. The verdict is **APPROVE**: repair 02 fixes findings 1, 4, 6 and 7, does the partial fix ordered for 5, leaves 2 and 3 open as you accepted, and adds no defect worth blocking on. I could not observe `sbt check` or the plugin's internals, because this role has no shell.

### Prior findings

| # | Status | What the files show |
|---|---|---|
| 1 | **FIXED** | `C:\Users\majee\scholarchain-cloud\build.sbt:269-295`: `markTestRun` is now a `Def.sequential` chain. In order it runs `buildPolicyCheck`, `(Compile / scalafmtSbtCheck).all(everyProject)`, `scalafmtCheckAll.all(everyProject)`, `(Test / compile).all(everyProject)`, `TestTally.reset()`, the module tests, the contract tests, and finally the step that writes the marker. Each step only starts after the previous one finishes, so sbt's parallel engine cannot reorder them, and any failure stops the chain before the marker is written. The tests are called directly (lines 276-277), so `set moduleTests := {}` or `set awsFreeContractTests := {}` no longer skips them. `everyProject` covers the root and both core builds (line 220). The marker text (`BuildPolicy.scala:290-296`) lists exactly the steps that ran. The comment at lines 261-268 is accurate and no longer overclaims: it says plainly that a deliberate `set` override of the called tasks, `eval`, or `consoleProject` is not prevented. The `check` alias (lines 302-305) is still correct; it ends with `markTestRun`, which repeats the earlier steps. |
| 2 | **OPEN-ACCEPTED** | Unchanged. `BuildPolicy.scala:249` still checks whether a version value appears anywhere in the ledger, not which entry it came from. `plugins.sbt`, `project/project/build.sbt`, `dependencyOverrides` and `lib/` jars are still not checked. |
| 3 | **OPEN-ACCEPTED** | Unchanged. `BuildPolicy.scala:44-62` still matches exact names only. For example, `"io.circe" % "circe-core_3"`, `jackson-databind` and `junit` are not caught. |
| 4 | **FIXED** | The root now maps to the module name `"root"` (`BuildPolicy.scala:86`, `allowedDirect` line 18). It is part of `known`, so it gets the Scala-version rule (line 152, which requires `Versions.scala`), the binary-version match rule (lines 153-160), the dependency-graph rule (lines 142-150, where root may depend on nothing) and the library rules (line 162). A new check (lines 163-168) rejects any library the root declares other than the Scala library sbt adds automatically. The root's path is worked out as `""` (`build.sbt:239`). If that ever fails, the project is reported as unknown, so the check fails closed rather than skipping it. |
| 5 | **PARTIAL-AS-ORDERED** | `C:\Users\majee\scholarchain-cloud\project\TestTally.scala` counts results by status and prints succeeded, failed, errors, skipped, ignored, canceled and pending. `build.sbt:280-289` prints how many test source files mention `RequiresAws`. Zero tests still counts as a pass, as you allowed. The listener can't change test outcomes: it only increments `AtomicLong` counters in an immutable map, so it is thread-safe across the parallel and forked runs. `Status.values()` covers every status, so it can't hit a missing key and throw. Counts are reset right before the tests run. |
| 6 | **FIXED** | `C:\Users\majee\scholarchain-cloud\.gitattributes`. Git applies the last matching line. `*.xml`, `*.dtd`, `*.csv`, `*.tsv` and `*.jsonl` get `-text` (lines 30-34), and `*.json` does not match `.jsonl`. `datasets/** -text !eol` (line 35) comes after the LF rules for `*.json`, `*.md` and so on, so it wins inside `datasets/`. `datasets/**/*.sh text eol=lf` (line 40) comes after that, so those scripts stay LF, including ones directly under `datasets/`. `*.sh text eol=lf` has no slash, so it matches at any depth and still covers `.claude/hooks/*.sh`. |
| 7 | **FIXED** | `C:\Users\majee\scholarchain-cloud\.gitignore` no longer has a blanket `*.log`. sbt logs sit under `target/`. Terraform crash logs, Derby logs and JVM `hs_err` / `replay` logs are each anchored to the repo root, `infra/`, `modules/` or `tests/` (lines 39-42, 55-63). Logs under `docs/agent-runs/**` and `experiments/**` match no rule, so they can be tracked. |
| 8 | **OPEN** | Outside these files (the constitutional repair). Not re-checked. |

### Checks for regressions
- **Version pinning:** every version in `build.sbt` and `plugins.sbt` comes from `Versions.*`. The two mirror checks still exist (`BuildPolicy.scala:169-172`), and `build.properties` (1.11.7) and `.scalafmt.conf` (3.9.4) match the ledger.
- **Dependency scopes:**
  - Hadoop and Spark are `Provided`.
  - ScalaTest is `Test`.
  - logback is `Runtime`.
- **Single libraries:** uPickle is the only JSON library and ScalaTest the only test framework.
- **No secrets or endpoints:** a search for `sys.env`, `getenv`, `sys.props`, `System.getProperty`, `resolvers`, `dependencyOverrides` and URLs found nothing.
- **Cross-build:** core builds for Scala 3 and 2.12. `sparkAnalytics` builds only for 2.12 and depends on core's 2.12 build.
- **Dependency graph:** the edges at `build.sbt:116-194` match the CLAUDE.md table, there are no cycles, and nothing depends on the test suite.

### New findings (all minor, none blocking)
1. **[minor]** `TestTally.scala:26-37` with `build.sbt:286`. The summary is only printed after every test step has passed, so it will always show "failed 0, errors 0". If a test fails, the chain stops before the summary prints. This is cosmetic; it doesn't hide or change any result. Owner: `build-engineer`.
2. **[minor]** `build.sbt:280-285`. The count of AWS-tagged files is a plain text search for `RequiresAws`. It also counts the file that defines the tag, and any comment or identifier that contains the word, so a suite with no tagged tests can still show 1 or more. The printed figure is approximate, but it doesn't affect whether the gate passes. Owner: `build-engineer`.
3. **[minor]** `build.sbt:302-305`. The `check` alias runs the policy, format and compile steps, then `markTestRun` runs them again. This is extra time only, not a correctness problem. Owner: `build-engineer`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 2 fresh re-review after repair 02 (build.sbt, project/build.properties, project/plugins.sbt, project/Versions.scala, project/BuildPolicy.scala, project/TestTally.scala, project/project/build.sbt, .scalafmt.conf, .gitignore, .gitattributes)
VERDICT: APPROVE
FINDINGS:
  - [minor] project/TestTally.scala:26-37 (printed at build.sbt:286) - any run that prints the summary - failed/errors are always 0 because the summary only prints after every test step passed; cosmetic, no masking - owner: build-engineer
  - [minor] build.sbt:280-285 - a test file that only defines the RequiresAws tag, or mentions it in a comment - the tagged-file count goes up although no test is tagged; the printed figure is approximate, gate outcome unaffected - owner: build-engineer
  - [minor] build.sbt:302-305 - `sbt check` - policy, format, and Test/compile run twice (alias steps, then again inside markTestRun); extra time only - owner: build-engineer
  Prior findings: 1 FIXED; 2 OPEN-ACCEPTED; 3 OPEN-ACCEPTED; 4 FIXED; 5 PARTIAL-AS-ORDERED; 6 FIXED; 7 FIXED; 8 OPEN (outside scope, separate constitutional repair)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: All ten scoped files read in full; each status above is backed by the cited lines. Searched build files for env/property reads, resolvers, dependencyOverrides, and URLs: none found.
ASSUMPTIONS: Standard sbt 1.11 behavior: Def.sequential runs its steps strictly in order; ScopeFilter .all skips projects where the key is undefined; sbt-scalafmt defines scalafmtSbtCheck under Compile/Test and scalafmtCheckAll per project; forked test events reach testListeners; IO.relativize(base, base) returns Some(""), and if it does not the root is reported as unknown (fail-closed).
RISKS: Accepted limits remain: pin check is by value not ledger origin (2); exact-name deny-lists (3); zero tests counts as a pass (5). Which build files sbt-scalafmt's scalafmtSbtCheck covers (for example project/project/build.sbt) depends on the plugin and was not checked here.
MANUAL ACTION REQUIRED: Human to observe a passing `sbt check` run (definition of done item 1); finding 8 still awaits its constitutional repair.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 2 (record in docs/agent-runs/phase-02/human-gate.md) after observing `sbt check` output.
```
