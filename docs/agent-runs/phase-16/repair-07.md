# Phase 16 repair 07: Experiment A Spark attempt three: the same analyzer conflict on the next join

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

Human record (quoted in `human-gate.md`, "Experiment A attempt four: approval"): attempt three failed on cluster
j-07630492EHUA1TBFQQV0, step s-09040372AFRB5UL3AY7N, at 18:23:19Z. The error was the same, conflicting attributes
window, on the Inner join adding distinctCoauthorCount and weightedDegreeLong (the line 139 join). The run was
imported as the recorded failure: exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7, commit 456d156.

## Owner and fix

- spark-engineer, WO-16-S3: FreshJoins. Every one of the 132 joins in modules/spark goes through one helper that
  re-aliases both inputs. A join audit was added to PipelineSpec. Commit 9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3.
  Local run C on Apache 3.5.0 was row-identical to A, A2 and B.
- Review: code-reviewer WO-16-RV5, APPROVE with three minor test findings, left open.
- Attempt four manifest: experiment-engineer WO-16-E4, checksum 67fc3eda..., commit 661cccc.

## Rerun evidence

Attempt four completed rc=0 on cluster j-06793071YRG91EJ0CVGA, step s-00372101H7C9BLABPF57, in 952 s. Run
exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee passed 19 of 19 import checks, commit 6169813
(experiments/phase-15-results.md section 2.1). G5 rerun eval-perf-elasticity.20261129T005220Z.1131c9b7266a: PASSED,
commit e3f7337.

## Agent reports

### spark-engineer, WO-16-S3

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1812, 2026-11-28T19:53:58.606Z. Verbatim:

````text
WO-16-S3 is blocked before run C: C: has 11 GB free, under the 15 GB floor. The fix, the regression tests, `sbt check` and the full Linux Spark suite are done and pass. The only thing missing is the end-to-end proof on Apache 3.5.0 (run C).

This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run (attempt four, the last cluster for this experiment).

**Disk.** C: had 23G free when this work order started and 11G before run C (2026-11-28T19:52:33Z, unchanged at handback, 19:53:15Z). The drop isn't from this work order's scratch:
- the WSL root holds 26G, the same as before;
- WSL /tmp is 43M;
- the run directory is 79M;
- the scratchpad is 66M.

Deleting all of it wouldn't get back above 15G. I kept the 79M run directory, `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s3-20261128T194048Z`, so run C can start straight away.

**1. The fix (working from HEAD 493735f; modules/spark at HEAD equals eacece2)**
- New shared helper `modules/spark/src/main/scala/scholarchain/spark/FreshJoins.scala`:
  - `fresh(df)` re-aliases every output column to itself: `df.select(df.queryExecution.analyzed.output.map(a => new Column(a).as(a.name)): _*)`. That keeps each column's name, position, type, nullability and metadata, and gives it a new attribute ID.
  - `joinFresh`, `joinFreshBroadcast` and `crossJoinFreshBroadcast` (an implicit class on `Dataset`) and `joinFreshOn` (condition joins) re-alias both inputs and then join.
  - Broadcast hints are kept: `F.broadcast` is applied on top of the re-aliased right input, directly under the join.
- All 132 join calls in modules/spark now go through it, across 19 files and every job, graph helper and identity step:
  - inner, left, left_anti, left_semi, full_outer, broadcast and cross joins;
  - the condition join in `Windows.assign`;
  - the integrity checks in `CollaborationPipeline`.
- There are no raw `.join(`, `.crossJoin(` or `joinWith(` calls left outside `FreshJoins.scala`; the static test checks this.
- `Windows.assign` now takes the year column by name. Both callers already pass `$"year"`.
- Scala 2.12 code. There is also a small test hook in the helper (`recording`) that reports each join; when unused it costs one volatile read per join.

**2. Regression tests** (added to `PipelineSpec.scala`, which already runs jobs 1 to 11 on its fixture)

The audit does one extra pipeline run with its own output directory. It collects the analyzed plan of every executed action through a QueryExecutionListener, which also sees each `checkpoint()` and so the plan of every checkpointed frame before it is cut. It also collects every helper join.

A plain walk of `queryExecution.analyzed` can't fail on Apache. `Dataset.join` runs `DeduplicateRelations` before it returns, so the children of every analyzed Join are already disjoint. The before-fix run shows this: in the line-139 plan the left side has `window#36357` while the right side's checkpoint was renewed by Apache. So the literal assertion is test (a) below, and tests (b) to (d) are the ones that catch the problem:

- (a) Every analyzed Join node has disjoint children. This is the EMR check; it passes on Apache before and after the fix.
- (b) Every Join child in every analyzed plan is a fresh re-alias projection. The test also checks that the line-139 join was actually seen.
- (c) Every helper join had disjoint sides. The line-139 join must be recorded, at least one join must have had inputs sharing an ID before re-aliasing (non-vacuous), and every file that calls the helper must have been exercised by the run.
- (d) Static: no raw join call remains outside `FreshJoins`.

`CollaborationStatsJoinSpec` is adapted. I removed its old precondition test (that the left side and the job 2 edges share `window`), because under this fix frames from different jobs no longer share that ID, by design. Its other three tests are unchanged.

**Before the fix.** I ran a HEAD snapshot whose call sites are unconverted, plus the final `FreshJoins.scala` and the final test files; the other 19 files are byte-identical to the fixed tree. Result: 4 succeeded, 3 failed.
- (a) passed (5 min 13 s).
- (b) FAILED: "job 3 window-columns join (CollaborationStatsJob, broadcast windowCols) has an input that is not re-aliased: (checkpoint) Inner join: left [window#36357, researcherId#39093, ... weightedDegreeLong ...]". It also reported the line-175 orphan join: "(command) Inner join: left [window#40942, ...] right hinted [window#36357, windowStartYear#36358, windowEndYear#36359]".
- (c) FAILED: "no FreshJoins join recorded for the job 3 window-columns join (CollaborationStatsJob, broadcast windowCols)".
- (d) FAILED: "132 raw join calls", including "CollaborationStatsJob.scala:139: .join(F.broadcast(windowCols), Seq(Windows.Label))".
- The three `CollaborationStatsJoinSpec` tests passed.

**After the fix.** WSL `sbt -batch sparkAnalytics/test` on Spark 3.5.6: rc=0, 156 succeeded, 0 failed, 0 canceled. All four audit tests pass. The audit recorded 187 joins; 32 of them had inputs sharing an ID before re-aliasing, at CoauthorGraphJob:205, CollaborationStatsJob:73 and 83, CommunitiesJob:94 and 112, ComponentsJob:103, ConnectedLabels:91 and 103, Coreness:78 and 108, IdentityResolution:314, PathsJob:193, 324 and 346, ServingExport:395, and TemporalJob:161.

**4. sbt check** after the last source change: RC=0, "tests reported: 3663 (succeeded 3458, failed 0, errors 0, skipped 0, ignored 0, canceled 205, pending 0)", "all check steps passed". Test (d) runs on Windows too and passes.

**3. End-to-end run on Apache 3.5.0 (run C): not run**
- Ready to start: the src-c snapshot is HEAD plus the working-tree modules/spark; the run, digest and row-digest tools are staged.
- The inputs re-verify against the pins:
  - hadoop-export: 561 files, 23647dde…667f
  - er-decisions: 6 files, 31f0e6a1…aac
  - path-benchmarks: 1 file, 50c1703e…6e97
- `spark-emr-exp-a.conf` is byte-identical to 2ac4ce6. So the same `--code-version git-2ac4ce6` and `--nonce 55b65e8b8bd9cea57706f84ec2730623` should give run_id `run-v1-f9629607…3af2`, and the saved runA, runA2 and runB row digests (479dc747…) are a valid baseline. I'll confirm the run_id from run C's output before comparing.

**5. Proposed commit message** (assumes run C meets the row-level criterion; I'll confirm or revise it after run C)
- Subject: `phase-16 spark-engineer: give both inputs of every Spark join fresh attribute IDs`
- Body: "Add FreshJoins, which re-aliases every output column of both join inputs to itself, and route all 132 joins in modules/spark through it (inner, outer, semi, anti, broadcast, cross and the window assignment join). Names, types, nullability, metadata, column order and broadcast hints are unchanged. EMR 3.5.0-amzn-0 failed in attempt three on the job 3 broadcast window-columns join with conflicting attributes: window, the next join after the WO-16-S2 fix. Adds a PipelineSpec join audit: every analyzed Join has disjoint children, every Join child is a fresh re-alias projection (seen through checkpoint plans), every helper join had disjoint sides, and no raw join call remains; it fails on the previous code at that join and passes now. Local Apache 3.5.0 run on the Experiment A inputs: <row-level result of run C>. This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run (attempt four, the last cluster for this experiment)."

**Risks**
- Not proven on EMR.
- When the same checkpoint feeds both sides of a join, Apache still renews one copy. EMR attempt three ran self-joins of this kind in jobs 1 and 2 without error, but job 3 onward has not run on EMR with this fix.
- The extra projections could cost some analysis time in the iterative graph loops; run C will show it.

```text
STATUS: BLOCKED-ON
OWNER: spark-engineer
WORK ORDER: WO-16-S3 (phase 16, L09): fresh attribute IDs on both sides of every join in modules/spark through one helper, plan-walk regression test, Apache 3.5.0 run C, cleanup
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\FreshJoins.scala; C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\org\apache\spark\ListenerBusDrain.scala
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\ Windows.scala, graph\BoundedBfs.scala, graph\ConnectedLabels.scala, graph\Coreness.scala, graph\LabelPropagation.scala, identity\IdentityResolution.scala, jobs\BridgeJob.scala, jobs\CanonicalAuthorshipJob.scala, jobs\CoauthorGraphJob.scala, jobs\CollaborationPipeline.scala, jobs\CollaborationStatsJob.scala, jobs\CommunitiesJob.scala, jobs\ComponentsJob.scala, jobs\CorenessJob.scala, jobs\PathsJob.scala, jobs\ResearcherIdentityExport.scala, jobs\SemanticSummaryJob.scala, jobs\ServingExport.scala, jobs\TemporalJob.scala; C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\PipelineSpec.scala and CollaborationStatsJoinSpec.scala (21 files modified, 398 insertions, 148 deletions; 2 files new)
COMMANDS RUN: bash scripts/wsl-sync.sh (twice, rc=0); sbt -batch sparkAnalytics/scalafmt sparkAnalytics/Test/scalafmt sparkAnalytics/Test/compile (success); WSL sbt testOnly PipelineSpec -z "join audit" on the unfixed call sites (an early draft run, then the final tests: 4 passed, 3 failed); WSL sbt -batch sparkAnalytics/test with the fix (rc=0, 156/0); sbt -batch check (RC=0); treedigest of the 3 inputs (match the pins); df -h /c (23G at start, 11G before run C)
TEST RESULTS: before the fix (final tests): 3 failed ((b) fresh projection, (c) helper record, (d) 132 raw calls including CollaborationStatsJob.scala:139), 4 passed ((a) and CollaborationStatsJoinSpec x3); after the fix: sparkAnalytics/test 156 succeeded, 0 failed, 0 canceled; sbt check 3663 reported, 3458 succeeded, 0 failed, 205 canceled
VALIDATION RESULTS: run C not run (disk floor); inputs re-verified; config identical to 2ac4ce6, so the saved row-digest baseline applies once run C confirms the same run_id
ASSUMPTIONS: Apache deduplicates conflicting join attributes inside Dataset.join, so the literal analyzed-plan disjointness test cannot fail on Apache; the fresh-projection, recorder and static tests are the ones that catch the defect
RISKS: unproven against Amazon's 3.5.0-amzn-0 fork; shared checkpoint leaves are still renewed by the analyzer (EMR passed such self-joins in jobs 1 and 2 in attempt three); possible extra analysis cost in iterative loops; results unproven end to end until run C
MANUAL ACTION REQUIRED: free space on C: to at least 15 GB (the 12 GB drop is outside WSL and outside this work order's scratch); then resume run C from the kept run directory
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: df -h /c at 2026-11-28T19:52:33Z and 19:53:15Z: "C: 460G 450G 11G 98%"; WSL root 26G used, WSL /tmp 43M, run directory 79M, scratchpad 66M
NEXT GATE: after space is freed: run C (fixed code, same arguments), row-level comparison against runA-rows.txt, runA2-rows.txt and runB-rows.txt, delete the run directory, report df; then code-reviewer; then EMR attempt four
```

Scratch logs are in `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\logs\`:
- s3-test-unfixed.txt
- s3-test-unfixed-full.log
- s3-test-fixed-full.log
- s3-sbt-check.log
- s3-input-digests.log
- df.log
````

### spark-engineer, WO-16-S3 resume (run C)

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1900, 2026-11-28T20:54:53.671Z. Verbatim:

````text
WO-16-S3 is complete: run C (the fixed code, every join re-aliased) gives rows identical to the earlier runs A, A2 and B, so the row-level criterion holds. Cleanup is done and C: has 21G free.

This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run (attempt four, the last cluster for this experiment).

**Run C**
- Source: src-c, which is HEAD 493735f plus the working-tree modules/spark. `diff -r` against the working tree showed no difference.
- Setup was the same as A, A2 and B: Apache Spark 3.5.0 runtime classpath, `spark-emr-exp-a.conf` (byte-identical to 2ac4ce6), local[2], 2g heap, local checkpoints.
- Arguments: `--code-version git-2ac4ce6`, `--nonce 55b65e8b8bd9cea57706f84ec2730623`.
- Inputs re-verified against the pins: hadoop-export 561 files 23647dde…667f, er-decisions 6 files 31f0e6a1…aac, path-benchmarks 1 file 50c1703e…6e97.
- Result: rc=0, 979 s (2026-11-28T20:29:33Z to 20:45:52Z), "Running Spark version 3.5.0", 0 exception lines.
- run_id is `run-v1-f9629607eb97d6df54b9f8a5cfff2d667f5c017fbbbd6814ae4f59c91c893af2`, the same as A, A2 and B. I confirmed it from the output path before comparing.
- Free space on C: was 22G before the build and before the run.

**Criterion (same `digest.sh` and `RowDigest`)**

| Check | C vs A | C vs A2 | C vs B |
|---|---|---|---|
| Row digests and row counts (284 leaf dirs, 4,140,676 rows) | identical | identical | identical |
| JSONL part bytes (559 files) | identical | identical | identical |
| `_SUCCESS` lists (174) | identical | identical | identical |

All four row digest files hash to 479dc74716699ae6dbc76423b7081a0f7b7101a18d9504dce542fc77fd1fb8df.

**Not the criterion, reported as observed**
- **Parquet bytes:** against each of A, A2 and B, all 535 non-empty Parquet files differ, across all 31 Parquet tables. The 561 JSONL and empty report files match. Run C's file list hashes to 3468b82f….
- **`_reports` against A2:**
  - Differing files: the four load manifests (part file names and checksums), the 31 plan files, and `run-manifest.json`, `reproduction-manifest.json` and `summary.json` (timestamps, checkpoint paths, checksums, listener metrics).
  - With exprId numbers, plan_id and the run-directory path masked, 30 of the 31 plan files are identical. The optimizer removes the new projections.
  - The exception is `plans/integrity-violations.txt`, which has two visible re-aliases: `Project [window#N AS window#N, researcherA#N AS researcherId#N]` and `Project [window#N AS window#N, queryId#N AS queryId#N, distance#N]`.
- **Per-job listener metrics in `summary.json`:**
  - j1 to j4, j8, j10 and j11 match A2. j9-temporal matches A2 exactly: 44 jobs, 97 tasks.
  - j5-paths: jobs 439→441, tasks 2622→2650, shuffleWriteRecords +148,431.
  - j6-communities: jobs 225→223, shuffleWriteRecords −186,934.
  - j7-bridges: jobs 9→8, shuffleWriteRecords −93,467.
  - So with the fix, Spark splits its work differently across these job groups, while the rows stay identical. I haven't explained it.
- **Wall time (single runs each):**

| Run | Seconds | Note |
|---|---|---|
| A | 1451 | `sbt check` ran at the same time |
| A2 | 955 | |
| B | 927 | |
| C | 979 | +24 s (+2.5%) vs A2, +52 s (+5.6%) vs B |

  One run each can't separate the cost of the extra projections from run-to-run noise.

**Cleanup and disk**
- Deleted the run directory `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s3-20261128T194048Z`, which held run C's output, checkpoints and the two source snapshots.
- Deleted an empty directory left by an earlier failed setup attempt: `spark-wo16s3-20261128T194027Z`, 16K, no files.
- Deleted my WSL /tmp test logs and the scratch tarballs.
- No `spark-wo16s*` directory remains. The scratchpad holds only digests, reports and logs (12M).

| When | C: free |
|---|---|
| Before run C | 22G |
| Right after deletion (20:54:07Z) | 17G |
| Final check | 21G |

**Source and tests:** no source changes since my previous report. `sbt check` passed after the last source change: RC=0, 3663 reported, 3458 succeeded, 0 failed, 205 canceled. Unchanged earlier evidence:
- WSL sparkAnalytics/test: 156/0.
- Before the fix, with the final test files: 3 failed, 4 passed. The fresh-projection, helper-record and static raw-join tests each named the CollaborationStatsJob.scala:139 broadcast windowCols join.

**Proposed commit message**
- Subject: `phase-16 spark-engineer: give both inputs of every Spark join fresh attribute IDs`
- Body: "Add FreshJoins, which re-aliases every output column of both join inputs to itself, and route all 132 joins in modules/spark through it (inner, outer, semi, anti, broadcast, cross and the window assignment join). Names, types, nullability, metadata, column order and broadcast hints are unchanged. EMR 3.5.0-amzn-0 failed in attempt three on the job 3 broadcast window-columns join with conflicting attributes: window, the next join after the previous fix. Adds a PipelineSpec join audit: every analyzed Join has disjoint children, every Join child is a fresh re-alias projection (seen through checkpoint plans), every helper join had disjoint sides, and no raw join call remains; it fails on the previous code at that join and passes now. Local check on Apache Spark 3.5.0 with the Experiment A inputs and the same run ID as the earlier runs, row-level criterion: row digests, row counts (4,140,676 rows in 284 directories), JSONL bytes and _SUCCESS lists identical to two unfixed runs and the previous fix. Parquet bytes vary run to run on this setup. Per-job listener counts shift between the paths, communities and bridges jobs with identical rows (not explained). Wall time 979 s against 927 to 955 s for single earlier runs. This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run (attempt four, the last cluster for this experiment)."

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: WO-16-S3 (phase 16, L09) resume: run C on Apache 3.5.0, row-level comparison with A, A2 and B, cleanup
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\FreshJoins.scala; C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\org\apache\spark\ListenerBusDrain.scala (both unchanged during the resume)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\ Windows.scala, graph\BoundedBfs.scala, graph\ConnectedLabels.scala, graph\Coreness.scala, graph\LabelPropagation.scala, identity\IdentityResolution.scala, jobs\BridgeJob.scala, jobs\CanonicalAuthorshipJob.scala, jobs\CoauthorGraphJob.scala, jobs\CollaborationPipeline.scala, jobs\CollaborationStatsJob.scala, jobs\CommunitiesJob.scala, jobs\ComponentsJob.scala, jobs\CorenessJob.scala, jobs\PathsJob.scala, jobs\ResearcherIdentityExport.scala, jobs\SemanticSummaryJob.scala, jobs\ServingExport.scala, jobs\TemporalJob.scala; C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\PipelineSpec.scala and CollaborationStatsJoinSpec.scala (no change during the resume; all uncommitted). Scratch only: scratchpad\runC\ (runC-files.txt, runC-rows.txt, _reports\, timing.txt, spark-version.txt, run-stdout.txt), scratchpad\logs\s3-c-compare.log, s3-c-reports.log, s3-c-plans.log, s3-stage-groups-differing.txt, s3-input-digests.log, df.log
COMMANDS RUN: df -h /c (22G, 22G); diff -r of the working tree against src-c (no difference); WSL sbt compile and export of the Runtime/fullClasspath for src-c and cp350 (rc=0, spark-sql_2.12 3.5.0); treedigest of the 3 inputs (match the pins); CODE_VERSION=git-2ac4ce6 bash run.sh runC src-c 55b65e8b8bd9cea57706f84ec2730623 (rc=0, 979 s, Spark 3.5.0); run_id check (match); digest.sh and RowDigest on run C (rc=0); comparisons against runA, runA2 and runB; rm -rf of the run directories spark-wo16s3-20261128T194048Z and spark-wo16s3-20261128T194027Z (empty) by literal path; rm of the WSL /tmp test logs and the scratch tarballs; df -h /c (17G right after, 21G final)
TEST RESULTS: no source change during the resume; last sbt check RC=0 (3663 reported, 3458 succeeded, 0 failed, 205 canceled); WSL sparkAnalytics/test 156/0; before the fix, the join audit failed 3 (naming CollaborationStatsJob.scala:139) and passed 4
VALIDATION RESULTS: row-level criterion met: run C row digests, row counts (4,140,676 rows in 284 leaf dirs), 559 JSONL files and 174 _SUCCESS identical to A, A2 and B; Parquet bytes differ in all 535 non-empty files (run-to-run variation, as before); plans identical to A2 after masking except two visible re-aliases in integrity-violations; j5 to j7 listener job counts differ (rows identical, not explained); wall time 979 s vs 955 s (A2) and 927 s (B)
ASSUMPTIONS: one run per variant, so the timing differences are not statistically separated from noise
RISKS: unproven against Amazon's 3.5.0-amzn-0 fork; shared checkpoint leaves are still renewed by the analyzer (EMR passed such self-joins in jobs 1 and 2 in attempt three); the j5 to j7 listener metric shifts are not explained
MANUAL ACTION REQUIRED: none for this work order
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of FreshJoins.scala, the 19 call-site files and the PipelineSpec join audit; then human commit; then EMR attempt four through deploy-engineer
```
````

### code-reviewer, WO-16-RV5

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1951, 2026-11-28T20:59:17.060Z. Verbatim:

````text
**WO-16-RV5 review of spark-engineer's WO-16-S3 change: APPROVE, with three minor findings.**

I found no correctness, schema or ownership defect. The three minor findings all concern how much the tests prove. None blocks the EMR attempt-four run.

I could not read a git diff: I have no shell, and there is no WO-16-S3 diff under `docs/agent-runs/phase-16`. So for "same join type, keys and side as before", I checked that each current call site is internally consistent and that the owner's identical-output evidence (run C against runs A, A2 and B) stands as the behavioral proof. I did not compare the old and new lines one by one.

**1. FreshJoins correctness** (`C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\FreshJoins.scala`)
- **Columns:** `fresh()` at line 29 builds each column from the analyzed output attribute (`new Column(a).as(a.name)`), not from a name lookup.
  - Duplicate names, dotted or special-character names, and struct columns are kept, in order.
  - The Spark 3.5 Alias keeps the child's data type, nullability and metadata. It drops only the dataset-id and column-position tags, which is what we want.
- **USING joins** (lines 92–109) run on the two fresh frames. Key-column semantics are unchanged: inner and left joins take the left key, and `full_outer` coalesces (`TemporalJob.scala:144-148`).
- **Condition join:** `joinFreshOn` builds the condition from the re-aliased right frame `r` (line 86). Its only call site, `Windows.scala:43-45`, uses `w(Start)` and `w(End)` from `r`, plus a `yearCol` given by name. Both callers pass `$"year"` (`CanonicalAuthorshipJob.scala:161`, `CoauthorGraphJob.scala:119`), and the windows frame has no column called `year`. Nothing refers back to a column bound to the original frames; my grep for `df("x")`-style references in `modules/spark` found only Map lookups.
- **Broadcast hint:** it wraps the fresh right frame directly under the join (line 73), so it stays on the right side. No other `broadcast(` or `.hint(` call remains in the jobs.
- **Count:** there are 132 helper call sites in 19 files, matching the owner's figure.

**2. Call sites and iterative loops**
- `ConnectedLabels:91,103`, `LabelPropagation:87`, `Coreness:78,108` and `BoundedBfs:122,131,151,165,203,206` keep their keys and join types, and left stays left.
- `fresh()` adds one Project per input per join. It reads the Dataset's cached `analyzed` plan and does not move any persist or checkpoint call.
- Cache lookup still matches, because the persisted subtree sits unchanged under the new Project.
- The faster-than-linear plan growth between checkpoints in `ConnectedLabels` (labels used twice per iteration) is unchanged and only gains a constant factor. Convergence cannot change, because values do not change.

**3. Remaining exposure to the same EMR failure**
- Self-joins work: two `fresh()` calls on one frame create two separate sets of new IDs, for example `BridgeJob.scala:62-63`, `IdentityResolution.scala:351-352`, and `pairs` used three times in `TemporalJob.scala:140-149`.
- Unions feed joins only through `fresh()`.
- No `intersect`, `except`, `intersectAll`, `exceptAll` or `spark.sql` call exists in `src/main`; I checked by grep.

**4. Tests**
- **(b) and (c)** cannot pass vacuously: both require that the job 3 window-columns join was seen, (c) also requires `sharedBefore` to be non-empty, and every file that calls the helpers must appear in the recorded sites.
- **Plan capture is deterministic.** `C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\org\apache\spark\ListenerBusDrain.scala` lives in test sources and touches only the private-to-Spark `SparkContext.listenerBus` and `waitUntilEmpty(Long)`. A timeout fails loudly. Spark tests run serially (`build.sbt:82-83`), so no other suite's joins can mix in.
- **The removed precondition** in `CollaborationStatsJoinSpec` is justified, because it can no longer hold by design. But see finding 2.

**5. Production hook, compatibility, ownership, secrets**
- The hook is a single volatile `Option`. The stack walk and the ID collection run only inside `observer.foreach` (line 74), so it does nothing when unused. It is `private[spark]` and not reentrant, as documented.
- The code is Scala 2.12-safe: a value class, existential types, no Scala 3 syntax.
- Every change is under `modules/spark/**`, which spark-engineer owns.
- No secrets or hardcoded endpoints. The 120 s drain timeout is test-only.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-16-RV5 (phase 16, L14) - read-only review of spark-engineer WO-16-S3 (FreshJoins fresh-identity joins), uncommitted on HEAD 493735f
VERDICT: APPROVE
FINDINGS:
  - [minor] modules/spark/src/test/scala/scholarchain/spark/PipelineSpec.scala:1651-1653 and :1688-1692 - the "job 3 window-columns join" predicate (right = window/start/end, left contains weightedDegreeLong) also matches the orphanEndpoints broadcast join at CollaborationStatsJob.scala:176, whose left (endpoints, left_anti) also carries weightedDegreeLong - if the line-140 join were removed or moved out of the run, the "line-139 join was recorded/seen" non-vacuity assertions in (b) and (c) would still pass on the line-176 join, and failure messages may name the wrong join - owner: spark-engineer (also match on publicationCount, or on the recorded site line)
  - [minor] modules/spark/src/test/scala/scholarchain/spark/CollaborationStatsJoinSpec.scala:80-88 - delete the re-alias at CollaborationStatsJob.scala:101 (F.col(Windows.Label).as(Windows.Label)) and the test still passes, because researcherMetrics' window is now a FreshJoins alias created inside joinFresh (CollaborationStatsJob.scala:120) and can never equal an edges ID - the test is now tautological and no longer guards the WO-16-S2 regression it describes (header lines 10-16); the doc at CollaborationStatsJob.scala:44-49 likewise describes a defense that joinFresh now makes redundant - owner: spark-engineer (relabel or remove; the protection now lives in the PipelineSpec join audit)
  - [minor] modules/spark/src/test/scala/scholarchain/spark/PipelineSpec.scala:1747 - static guard regex \.(join|crossJoin|joinWith)\( misses infix calls ("a join b"), ".join (" with a space, and the Dataset set operations intersect/intersectAll/except/exceptAll, which hit the same CheckAnalysis duplicate-attribute check ("conflicting references in Intersect/Except"), plus spark.sql JOIN strings - a future raw set operation on two frames derived from one checkpoint would pass (d), and pass (b) too, since (b) inspects only Join nodes - none exist today (grep of src/main: no intersect/except/sql calls) - owner: spark-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Read FreshJoins.scala, ListenerBusDrain.scala, Windows.scala, CollaborationStatsJob.scala, ConnectedLabels.scala, LabelPropagation.scala, Coreness.scala, BoundedBfs.scala, TemporalJob.scala:95-230, PipelineSpec.scala:1560-1754, CollaborationStatsJoinSpec.scala in full, and the join call sites of IdentityResolution, BridgeJob, CanonicalAuthorshipJob, CoauthorGraphJob, CollaborationPipeline by grep context. Verified: 132 helper call sites across 19 files; the only raw join calls are in FreshJoins.scala:86,98,108 (and the line-91 doc comment); the only joinFreshOn caller is Windows.scala:43, and its condition binds only to the re-aliased right frame plus by-name $"year"; the broadcast hint sits on the fresh right frame directly under the join; no intersect/except/sql in src/main; Test / fork := true and parallelExecution := false (build.sbt:82-83); observer cost when unused is one volatile read (FreshJoins.scala:74).
ASSUMPTIONS: No diff was supplied and I cannot run git. The "same join type, keys, side and select order as at eacece2c" check is therefore a check of each current call site's internal consistency, with the owner's identical-output evidence from Apache 3.5.0 run C (row digests, 4,140,676 row counts, JSONL bytes, _SUCCESS lists) as the behavioral proof. I did not compare old and new lines one by one. Spark 3.5 Alias metadata/nullability inheritance and Dataset.checkpoint firing QueryExecutionListener (withAction) are taken from Spark 3.5 source knowledge, consistent with the owner's observed listener capture.
RISKS: (1) Unproven on EMR 3.5.0-amzn-0. fresh() removes the top-level conflict that CheckAnalysis rejects, but inner duplicate relations (one checkpoint or LocalRelation reached from both sides) still go through the analyzer's relation-renewal path, whose Amazon behavior is unknown. Attempt three getting past the eacece2c-fixed LeftOuter join, which also re-aliased only the top-level output, is supporting evidence. Attempt four is the last cluster for this experiment. (2) The j5-j7 listener job-count shift is unexplained; rows are identical. (3) ListenerBusDrain relies on private Spark API (listenerBus, waitUntilEmpty(Long)), test-only, and may break on a Spark upgrade.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human decision on the minor findings (route to spark-engineer, or accept as open), then EMR Experiment A attempt four through the approved deploy-engineer path.
```
````

### experiment-engineer, WO-16-E4 (attempt four manifest)

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 2026, 2026-11-28T21:07:47.686Z. Verbatim:

````text
I revised the Experiment A manifest in place for attempt four. The static validator and test-tools.sh both pass in WSL. The canonical checksum with the approval block removed is **67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b**. Nothing was run on AWS, and the change is uncommitted.

**Attempt-three failure record: the cause is not recorded anywhere in the repo.**
- 3a04249 adds only the plan approval for attempt three to docs/agent-runs/phase-15/human-gate.md (plan_sha256 cdef897f…, git_sha 73fd7275…).
- 493735f adds only the cluster ID j-07630492EHUA1TBFQQV0 and the resolved Spark digest 3b2d2e76…6e08, "recorded after the Spark dry run (before --execute)".
- There is no imported run for attempt three under experiments/exp-a-pipeline-baseline/runs/ (the only runs are …20261121T210223Z.f697f3dcc4d4 and …20261121T211814Z.fae3f2d19dde), and no refused/ record.
- The step ID s-09040372AFRB5UL3AY7N, the time 18:23:19Z and the error text are not in the repo outside my new manifest text. I took them from the work order. The 9c1424d commit message also states the cause, but without the step ID.
- The manifest's own criterion says every attempt is imported as its own run, so attempt three still needs to be imported.

**Fields changed**
1. `approval`: now `{"status": "pending"}`. It held the attempt-three approval (manifestSha256 423f2fe7…, approver salwa, 2026-11-27, phase-16).
2. `code.commitSha`: 467df244109df22a0546707bd8c122a6b39b651d changed to 9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3.
3. `hypothesis.successCriteria[-1]` (limitation (8)): rewritten for attempt four; it is now 1793 characters.
   - Attempt one: cluster j-0691913U7LESAC3WADU; the 77cece8b export predates Phase 9 (no author-affiliations). This comes from limitation (4) of the statement.
   - Attempt two: its cluster, step, run ID, 248 s, and the LeftOuter conflict at CollaborationStatsJob.scala:96.
   - Attempt three: code 467df244 with the eacece2c fix, its cluster and step, 18:23:19Z, and the Inner broadcast windowCols join conflict (the distinctCoauthorCount and weightedDegreeLong join, then line 139).
   - The FreshJoins fix at 9c1424d is unproven against Amazon's 3.5.0-amzn-0 fork, and this run is its one EMR test.
   - Attempt four is the last cluster for this experiment, whatever the outcome.
   - The local proof on Apache 3.5.0 was row level: row digests, 4,140,676 rows, JSONL bytes and _SUCCESS lists, identical to two unfixed runs and to the eacece2c fix.
   - Parquet bytes vary run to run, and the listener job-count shifts across j5-paths, j6-communities and j7-bridges are unexplained. The job names come from the job IDs in modules/spark.
   - The Spot task group sentence is unchanged.
   - Dropped as superseded: the line-139 "next suspect" review note (now what actually happened), the eacece2c-run Parquet file counts, and the j9-temporal job-count figures.
4. `hypothesis.statement`: unchanged (1999 characters). It names no attempt number or Spark code commit; its 667a074 and 2fc031a references are the ER and Hadoop commits, which are still true.

**Unchanged and checked**
- Limits: capacity 4 (`emrMaxCapacityUnits` and `workload.emrRequestedMaxCapacityUnits`), `costEstimateUsd` 2.53, `costBoundUsd` 5.00, and every other limit and setting.
- The three pins match their HEAD blobs:
  - exp-a-hadoop.course.conf: d82c3823…cd9c
  - exp-a-spark.course.conf: 24693488…3baa
  - spark-emr-exp-a.conf: 8fb78026…9749
- The configs still hold EMR_MAX_INSTANCES 3 and 4, hourly estimates 0.72 and 0.97, and COST_BOUND_USD 2.50 for each arm.
- Between 467df24 and 9c1424d, the only files changed outside modules/spark/ are docs/agent-runs/** and experiments/**. Nothing changed after 9c1424d except the manifest.

**Git status note:** your snapshot showed `D` entries under the raw runs. Those are a Windows "Filename too long" artifact. `git -c core.longpaths=true status` is clean apart from the manifest, so no raw evidence was deleted and I touched none.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E4 (phase 16, L20): Experiment A (exp-a-pipeline-baseline) manifest for attempt four
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\manifest.json (git diff --stat: 3 insertions, 7 deletions)
COMMANDS RUN: git status (with and without core.longpaths), git log, git show 493735f 3a04249 9c1424d e09aa0b (read only); grep for the attempt-three IDs in the repo; git show HEAD:<pin> | sha256sum for the three pinned files; git diff --name-only 467df24 9c1424d; (WSL) bash experiments/_contract/validate-experiment-manifest.sh experiments/exp-a-pipeline-baseline/manifest.json; jq length checks; jq -S -c 'del(.approval)' manifest | sha256sum; bash experiments/exp-a-pipeline-baseline/tools/test-tools.sh
TEST RESULTS: test-tools.sh rc=0, "RESULT pass=184 fail=0", no FAIL lines; case 7M: "PASS manifest criterion, import tool, and derive.py name the same lineage and tree pins"
VALIDATION RESULTS: validator "OK manifest=experiments/exp-a-pipeline-baseline/manifest.json experiment=exp-a-pipeline-baseline kind=pipeline-baseline sha256=67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b stages=10,11,14,12,13", rc=0. Final checksum (WSL, jq -S -c 'del(.approval)' | sha256sum): 67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b. Run IDs: none (nothing run). code.commitSha = HEAD = 9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3. Pins match their HEAD blobs. Statement 1999 characters, last criterion 1793, longest criterion 1793 (limit 2000). Raw result paths: none new; existing raw untouched.
ASSUMPTIONS: The attempt-three step ID, 18:23:19Z and the error wording come from the work order, because the repo does not record them. The 4,140,676 row count and the listener-count shifts come from the 9c1424d commit message. "j5 to j7" means j5-paths, j6-communities and j7-bridges, per the job IDs in modules/spark and the commit message.
RISKS: Attempt three is not imported as a run and has no refused/ record, though the manifest's criterion requires every attempt to be imported. Its evidence must be imported (with --note if needed) and committed before or alongside attempt four, or the record of attempt three is incomplete. Leaving approval pending voids the old approval 423f2fe7… for any further run until the human approves 67fc3eda….
MANUAL ACTION REQUIRED: The human reviews the diff, approves manifest sha256 67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b, and the orchestrator fills the approval block and the phase-16 human-gate line. Decide when the attempt-three evidence (cluster j-07630492EHUA1TBFQQV0) is imported. Commit the change.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human approval of the attempt-four manifest checksum, then the plan approval and the Spark dry-run resolved-digest approval before --execute
```
````
