# Phase 16 repair 05: Experiment A Spark attempt two: EMR analyzer conflict on the CollaborationStatsJob LeftOuter join

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

Experiment A Spark attempt two (run exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4, cluster
j-072942910AZQLB02A2DX, step s-101701635YREPUC95YHH) failed after 248 s on EMR Spark 3.5.0-amzn-0 with
`[INTERNAL_ERROR] Failure when resolving conflicting references in Join: Join LeftOuter, conflicting attribute window`
at CollaborationStatsJob.scala:96 (experiments/phase-15-results.md section 2.1; manifest limitation 8).

## Owner and fix

- spark-engineer, WO-16-S1 (`agent-report.md` item 1, FAILED): the failure does not reproduce on Apache Spark 3.5.0.
  No repository change.
- spark-engineer, WO-16-S2: a defensive fresh-attribute-ID re-alias at the line 96 join. Commit
  eacece2c7725347f32b625ac39f0bfbf94d716bf. Local Apache 3.5.0 runs A (unfixed), B (fixed) and A2 (unfixed control).
  Because A2 also differed from A in Parquet bytes while rows matched, the human set the criterion to row level.
- Review: code-reviewer WO-16-RV3, APPROVE with two minor findings. Its RISKS name CollaborationStatsJob.scala:139
  as the next cross-checkpoint join.

## Rerun evidence

Attempt three ran at code.commitSha 467df244 and failed on the line 139 join. See repair-07.

## Agent reports

### spark-engineer, WO-16-S2

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 750, 2026-11-27T23:57:03.987Z. Verbatim:

````text
WO-16-S2 is blocked partway through: the fix, the regression test, `sbt check` and run A (the unfixed baseline on Apache 3.5.0) are all done, but I did not start run B. After run A, C: had 13 GB free, below the 15 GB floor, so there is no comparison between A and B.

This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run.

**1. The fix** (`modules/spark/src/main/scala/scholarchain/spark/jobs/CollaborationStatsJob.scala`, sha256 98d37ac26e22692ada6ce394d6bffe0ef02c45c83b9faad48f9a4a84b7b56036)
- Both `endpoints` selects now use `F.col(Windows.Label).as(Windows.Label)`. Every column the right side of the LeftOuter join exposes now has a new exprId; `researcherId`, `distinctCoauthorCount` and `weightedDegreeLong` were already aliases. No other join was changed. The `left_anti` orphan-endpoint check reads the same `endpoints` frame, so its input now also carries a fresh `window` ID, with no change to its values.
- Refactor so the test can reach the two sides:
  - New `private[spark] case class JoinSides(perResearcher, researcherMetrics, endpoints)` and `private[spark] def joinSides(authored, edges, maxResponsibleWorkIds)`, with the same frame code moved unchanged into them.
  - `run` calls `joinSides`, so the logical plan is the same. The public `run` signature is unchanged.
- The code is plain Scala 2.12.

**2. Regression test** (`modules/spark/src/test/scala/scholarchain/spark/CollaborationStatsJoinSpec.scala`, new)
- It runs jobs 1 and 2 on the KnownGraph fixture, takes the two sides from `joinSides`, and reads `queryExecution.analyzed.output` exprIds before any join exists. Four tests:
  - Precondition: the left side shares the `window` exprId with the job 2 edges, so the main test cannot pass vacuously.
  - The left and right outputs share no exprId.
  - The right side's exprIds are all new relative to the edges.
  - The right side keeps its column names, order, types and nullability.
- With the fix (`sbt -batch "sparkAnalytics/testOnly scholarchain.spark.CollaborationStatsJoinSpec"` in the WSL mirror): 4 succeeded, 0 failed.
- Without the fix (the two aliases removed by sed in the mirror, then restored, and `diff -q` confirmed the restore): 2 succeeded, 2 failed. The failure line was: `ArrayBuffer(("window", 175)) was not empty left Vector((window,175), (researcherId,3286), ...) and right ArrayBuffer((window,175), (researcherId,5122), (distinctCoauthorCount,5150), (weightedDegreeLong,5152)) share attribute IDs`. The "fresh from the edges" test also failed on `("window", 175)`.
- Full `sbt -batch sparkAnalytics/test` on Linux (Spark 3.5.6) after the last source change: rc=0, 153 succeeded, 0 failed, 0 canceled.

**3. End-to-end runs on Apache 3.5.0**
- Inputs were re-verified with a copy of the sc_collect_tree digest, using the same specs as `run-bounded-pipeline.sh` lines 530-536:
  - hadoop-export: 561 files, 23647dde871e78a40e05f62b8c5207cccc9227b3fb4d503aa9ca641d5761667f
  - er-decisions: 6 files, 31f0e6a1355016cd03e2889730f4271b8025dfdec5dcc99321e81a1a1b963aac
  - path-benchmarks: 1 file, 50c1703e961d47bcf944c694e2cf775be4a4290686b0bb05e07d007be60e6f97
  - All three match the pins.
- Run directory: `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s2-20261127T231012Z`
  - `src-a` is a git archive of HEAD 2ac4ce6. `src-b` is the same archive plus the fixed file; `diff -r` shows that is the only difference.
  - `cp350` is a scratch sbt project that resolves spark-sql_2.12 3.5.0, upickle 4.1.0 and config 1.4.3. The java classpath is the sparkAnalytics `Runtime/fullClasspath` (no Spark jars) followed by the 3.5.0 runtime.
  - Settings: `spark-emr-exp-a.conf`, `--master local[2]`, `-Xmx2g`, local `--checkpoint-dir`, `--snapshot dblp-2026-11-05`.
- Values used: `--code-version git-2ac4ce6` and `--nonce 55b65e8b8bd9cea57706f84ec2730623` (the first 32 hex characters of sha256("WO-16-S2")). That gives run_id `run-v1-f9629607eb97d6df54b9f8a5cfff2d667f5c017fbbbd6814ae4f59c91c893af2`. Run B must use the same two values.
- Run A (unfixed):
  - Log line: "Running Spark version 3.5.0". rc=0, 1451 s (2026-11-27T23:14:06Z to 23:38:17Z), 0 exception lines.
  - It took longer than r1's 679 s because `sbt check` ran at the same time for part of it.
  - Output was 3.5 GB plus 2.3 GB of checkpoints.
- Run A digests, computed before deletion:
  - `runA-files.txt` (sha256 d4b7a6036d33357bb4f1912ae44a9ab245f0499a7466f571df21029faee30cc4): per part file, the directory relative to the run root plus the content sha256, part file names left out, sorted with LC_ALL=C. It also has the sha256 of every `_reports/**` file by relative path and the list of `_SUCCESS` files: 1096 part files, 88 report files, 174 `_SUCCESS` files.
  - `runA-rows.txt` (sha256 479dc74716699ae6dbc76423b7081a0f7b7101a18d9504dce542fc77fd1fb8df): per leaf directory, the format, the row count, and a sha256 over all rows rendered as strings, sorted by Spark and streamed with toLocalIterator. Parquet rows use `Row.toString`; JSONL files are compared line by line.
  - Row counts include: coauthor-edges 211227, researcher-collaboration-stats 93467, authored 106782, jsonl 2070338 (141 directories).
  - Saved, with `_reports/` (1.9 MB), timing and the Spark version line, under `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\runA\`.
- Run A's output and checkpoints were then deleted. The run directory is now 107 MB: sources, compiled classes, classpaths and logs.
- Run B: not started, because of the disk floor. There is no comparison yet.
- Expected difference once B runs: `_reports/plans/` (62 files) probably prints exprIds, which this fix renumbers by design. If so, those report files will differ in bytes while part-file and row digests should match. I have not observed this.

**Disk** (log at `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\logs\df.log`)

| When | C: free |
|---|---|
| Before run A (23:14:01Z) | 27G (433G used of 460G) |
| Before run B, after run A was deleted (23:45:28Z) | 13G |
| At handback (23:56:21Z) | 13G |

The WSL virtual disk grew during run A, the digest pass and the builds. Deleting inside WSL did not give the space back to C:.

**4. sbt check**
- First run: RC=1 on a scalafmt check of the new spec. I ran `sbt -batch sparkAnalytics/Test/scalafmt` (formatting only).
- Rerun: RC=0, "tests reported: 3660 (succeeded 3457, failed 0, errors 0, skipped 0, ignored 0, canceled 203, pending 0)", "all check steps passed; updated .claude/.last-test-run".
- No source changed after that. The Spark runtime tests are canceled on Windows, which is why the Linux run above is the real Spark coverage.

**5. Proposed commit message**
Subject: `phase-16 spark-engineer: give the researcher metrics join's right side fresh attribute IDs`
Body: "Re-alias window in both endpoint selects of CollaborationStatsJob so the LeftOuter join on (window, researcherId) shares no attribute ID with its left side; no change to results or output schema. Adds CollaborationStatsJoinSpec, which asserts the two sides share no exprId. This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run."

```text
STATUS: BLOCKED-ON
OWNER: spark-engineer
WORK ORDER: WO-16-S2 (phase 16, L09): defensive fresh-attribute-ID fix for the CollaborationStatsJob researcher metrics LeftOuter join, regression test, local Apache 3.5.0 A/B proof
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CollaborationStatsJoinSpec.scala
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationStatsJob.scala (outside the repository: WSL run dir /home/salwamajeed4/scholarchain-runs/local/spark-wo16s2-20261127T231012Z, scratchpad run\, runA\, logs\)
COMMANDS RUN: bash scripts/wsl-sync.sh (twice, rc=0); WSL sbt testOnly CollaborationStatsJoinSpec with the fix (4/0) and without it (2 passed, 2 failed, then restored); treedigest of the 3 inputs (all match); WSL sbt compile and export of the classpaths for src-a, src-b, cp350 (rc=0); df before each step; CODE_VERSION=git-2ac4ce6 bash run.sh runA src-a 55b65e8b8bd9cea57706f84ec2730623 (rc=0, 1451 s, Spark 3.5.0); digest.sh and RowDigest on run A (rc=0); rm -rf runA/output runA/checkpoints; sbt -batch check (RC=1 scalafmt), sbt -batch sparkAnalytics/Test/scalafmt, sbt -batch check (RC=0); WSL sbt -batch sparkAnalytics/test (rc=0, 153/0)
TEST RESULTS: regression spec fails without the fix (2 of 4, shared window exprId 175) and passes with it (4/0); sparkAnalytics/test on Linux 153 succeeded, 0 failed; sbt check RC=0 (3660 reported, 3457 succeeded, 0 failed, 203 canceled)
VALIDATION RESULTS: input digests match the pins; run A (unfixed, Apache 3.5.0) rc=0 with file and row digests recorded; run B NOT RUN, so no A/B byte comparison yet
ASSUMPTIONS: same local settings as r1-head-spark350 (local[2], 2g heap, local checkpoints, spark-emr-exp-a.conf, pinned inputs); the 3.5.0 classpath is the project Runtime classpath plus the cp350 runtime, as in WO-16-S1
RISKS: unproven against Amazon's 3.5.0-amzn-0 fork; _reports/plans may differ in bytes between A and B because exprIds are renumbered (expected, not yet observed); C: at 13G free
MANUAL ACTION REQUIRED: human frees space on C: to at least 15 GB (for example by compacting the WSL virtual disk with wsl --shutdown and then Optimize-VHD or diskpart compact); then reissue run B
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: df -h /c at 2026-11-27T23:45:28Z and 23:56:21Z shows "C: 460G 448G 13G 98%", below the work order's 15 GB floor for starting a run
NEXT GATE: after space is freed: run B with src-b and the same code version and nonce, compare against runA-files.txt and runA-rows.txt, delete run B scratch, report df; then code-reviewer
```
````

### spark-engineer, WO-16-S2 resume (run B and A/B comparison)

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 869, 2026-11-28T00:51:10.914Z. Verbatim:

````text
WO-16-S2 resume: run B finished cleanly (rc=0, 927 s, Spark 3.5.0), but the A/B byte comparison fails, so the status is FAILED. Every one of the 535 non-empty Parquet part files differs in bytes between run A and run B. Every row-level digest matches exactly, and so do the row counts, the JSONL part files and the `_SUCCESS` lists. As you instructed, I kept run B's output and deleted nothing.

This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run.

The byte differences don't look caused by the fix. The job 1 tables differ too (`authored`, `works`, `researchers`, `venues`, `topics`, `institutions`, `preserved-mentions`, `researcher-identity`), and those are computed before job 3 from frames the fix never touches. The most likely cause is the order of rows inside each Parquet file under local[2]. Shuffle byte totals in `summary.json` differ by a few KB with identical record counts, which fits that. I can't prove it, because run A's files were deleted before the comparison as the work order required. A control run of the unfixed code a second time (A2), compared with A, would settle it.

**Run B**
- Source: src-b. `CollaborationStatsJob.scala` sha256 is 98d37ac26e22692ada6ce394d6bffe0ef02c45c83b9faad48f9a4a84b7b56036, the same in the repository and in src-b. The spec's sha256 is 995f3f3176c0463181afaed17b57ccd1cbca0383400550d7c4c91ef13fe6bd69.
- I made no source changes during the resume, so I didn't rerun `sbt check`. The last run was RC=0: 3660 reported, 3457 succeeded, 0 failed, 203 canceled.
- Settings matched run A: `--code-version git-2ac4ce6`, `--nonce 55b65e8b8bd9cea57706f84ec2730623`, same config, local[2], 2g heap, local checkpoints.
- Same run_id as A: `run-v1-f9629607eb97d6df54b9f8a5cfff2d667f5c017fbbbd6814ae4f59c91c893af2`.
- Run time 2026-11-28T00:27:50Z to 00:43:17Z, 0 exception lines, log line "Running Spark version 3.5.0". (Run A: rc=0, 1451 s, Spark 3.5.0.)

**Comparison method**
`digest.sh` and `RowDigest` were the same tools as for run A:
- Part files: directory path plus content sha256, part file names left out, sorted with LC_ALL=C.
- `_reports/**`: sha256 of each file by its path.
- `_SUCCESS`: the list of files.
- Rows: for each leaf directory, the row count and a sha256 over all rows as strings, sorted by Spark and streamed. Parquet rows use `Row.toString`; JSONL files are compared line by line.

**Results**

| Check | Result |
|---|---|
| Row digests (`runA-rows.txt` vs `runB-rows.txt`, 284 leaf directories) | Identical, both 479dc74716699ae6dbc76423b7081a0f7b7101a18d9504dce542fc77fd1fb8df |
| Row counts | Identical (part of the row digest lines) |
| `_SUCCESS` lists (174) | Identical |
| JSONL part file contents (559) | Identical |
| Two empty `_reports` Parquet files | Identical |
| Other Parquet part files | 535 differ, 535 new in B; the file lists hash to d4b7a603… (A) and 20b1ea07… (B) |

All 31 Parquet tables differ in every part file:
- authored, coauthor-edge-support, coauthor-edges: 20 files each
- communities: 10
- components, cross-community-edges, institutions, path-length-estimates, preserved-mentions: 20 each
- path-evidence: 11
- path-queries: 17
- researcher-temporal-changes: 12
- venues: 5
- researchers, works, topics, semantic-summaries, researcher-identity, researcher-metric-rankings, and the `-flat` and non-flat variants of bridge-metrics, collaboration-stats, communities, components and coreness: 20 each

**`_reports/**` files that differ, all of them**
- `plans/*.txt`, 31 files:
  - 30 differ only in exprId numbers (`#<n>`) and `plan_id` numbers.
  - `plans/integrity-violations.txt` has one change besides numbering, which is the intended change: `Project [window#N, researcherA#N AS researcherId#N]` became `Project [window#N AS window#N, researcherA#N AS researcherId#N]`.
  - Plan text only, no data.
- `summary.json`:
  - `startedAt` and `checkpointDir` (`runA` vs `runB` path).
  - 116 `checksum` values (part file names and contents).
  - 10 `shuffleReadBytes` and 10 `shuffleWriteBytes` values (a few bytes to KB apart, same record counts).
  - Group `spark.j9-temporal`: jobs 42 vs 45, stages 42 vs 45, tasks 95 vs 97, shuffleReadRecords 4333669 vs 4334985, shuffleWriteRecords 1445960 vs 1447276. This is listener accounting of Spark jobs; the temporal output rows are identical. I did not establish whether the fix or run-to-run variation causes it.
- `run-manifest.json`: `startedAt` only.
- `reproduction-manifest.json`: `startedAt`, plus the config, output-root and checkpoint-dir paths (src-a vs src-b, runA vs runB).
- `load-manifests/s3.json`, `neptune.json`, `dynamodb.json`, `s3-vectors.json`: part file paths (per-write UUIDs) and their sha256 checksums.
- `identity-violations/part-*.parquet` and `input-rejects/part-*.parquet`: file names only (new UUIDs); content identical.
- The `.crc` sidecars of all of the above.

**Disk (df -h /c)**

| When | C: free |
|---|---|
| Before run B (00:27:39Z) | 23G |
| After run B and digests, run B kept (00:50:17Z) | 16G |

The run directory `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s2-20261127T231012Z` is 5.9G and still exists; run A's output was already deleted.

**Decision for you**
- (a) Accept row-level equivalence as the criterion, given that tables the fix cannot reach also differ in bytes. Then I delete run B and the whole run directory.
- (b) Approve control run A2 (unfixed, same arguments, about 6 GB peak). If A and A2 also differ in Parquet bytes while their row digests match, the byte differences are proven to be run-to-run variation. C: has 16G free, so A2 needs run B deleted first. Run B's digests are already saved, so they would still be available for the comparison.

**Proposed commit message**
- Subject: `phase-16 spark-engineer: give the researcher metrics join's right side fresh attribute IDs`
- Body: "Re-alias window in both endpoint selects of CollaborationStatsJob so the LeftOuter join on (window, researcherId) shares no attribute ID with its left side. Adds CollaborationStatsJoinSpec, which asserts the two sides share no exprId (fails without the fix, passes with it). Local A/B on Apache Spark 3.5.0 with the Experiment A inputs: all 284 row-level digests, row counts and JSONL outputs identical; Parquet part bytes differ in every table, including job 1 tables the change cannot reach; plan reports differ only in exprId numbering and the new alias. This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run."
- If you choose (b) and A2 confirms the variation, add "control run shows Parquet bytes vary run to run" to the body.

```text
STATUS: FAILED
OWNER: spark-engineer
WORK ORDER: WO-16-S2 resume (run B and A/B comparison) for the WO-16-S2 defensive fresh-attribute-ID fix
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CollaborationStatsJoinSpec.scala (earlier in WO-16-S2; unchanged during the resume)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationStatsJob.scala (earlier; unchanged, sha256 98d37ac26e22692ada6ce394d6bffe0ef02c45c83b9faad48f9a4a84b7b56036). Scratch only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\runB\ (digests, _reports, timing, Spark version), scratchpad\logs\ab-compare.log, scratchpad\logs\plan-integrity-violations.diff, scratchpad\logs\summary-json.diff, scratchpad\logs\df.log
COMMANDS RUN: df -h /c (23G before run B, 16G after); sha256sum of the fixed source in the repository and in src-b (both 98d37ac2...); CODE_VERSION=git-2ac4ce6 bash run.sh runB src-b 55b65e8b8bd9cea57706f84ec2730623 (rc=0, 927 s, "Running Spark version 3.5.0"); digest.sh on run B (rc=0); RowDigest on run B (rc=0); cmp and diff of the A and B digest lists; diffs of the _reports files with exprId numbers masked
TEST RESULTS: no source change during the resume; last sbt check RC=0 (3660 reported, 3457 succeeded, 0 failed, 203 canceled); sparkAnalytics/test on Linux 153/0; regression spec fails without the fix (2 of 4) and passes with it (4/4)
VALIDATION RESULTS: row digests, row counts, _SUCCESS lists and JSONL part contents identical between A and B; Parquet part content digests differ in all 535 non-empty Parquet files of all 31 Parquet tables, including job 1 tables the fix cannot reach; _reports differ in timestamps, paths, file checksums and names, shuffle byte totals, j9-temporal listener counts, and plan exprId numbering plus the one new alias
ASSUMPTIONS: the Parquet byte differences come from run-to-run variation (likely the order of rows inside files under local[2]), not from the fix; evidence: unaffected upstream tables differ too and row-level content is identical; not proven without a control run
RISKS: unproven against Amazon's 3.5.0-amzn-0 fork; byte-identity was not shown; the j9-temporal job count difference (42 vs 45) is unexplained; C: at 16G free with run B (5.9G) still on the WSL disk
MANUAL ACTION REQUIRED: the human chooses (a) accept row-level equivalence, after which I delete run B and the whole run directory, or (b) approve a control run A2 (unfixed, same arguments) after run B is deleted
BLOCKED-ON OWNER: none (FAILED against the stated criterion; decision required from human via the orchestrator)
BLOCKED-ON EVIDENCE: scratchpad\logs\ab-compare.log ("ROWS IDENTICAL (284 leaf dirs)", "parquet part files A-only: 535, B-only: 535, common: 561"); runA\runA-files.txt sha256 d4b7a603... vs runB\runB-files.txt sha256 20b1ea07...; runA-rows.txt and runB-rows.txt both 479dc747...
NEXT GATE: human decision (a) or (b); then cleanup with df after deletion; then code-reviewer
```
````

### spark-engineer, WO-16-S2 control run A2 (human option b)

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 929, 2026-11-28T02:14:11.394Z. Verbatim:

````text
WO-16-S2 control run: the row-level criterion holds between run A (unfixed) and run B (fixed), and the cleanup is done. Case 1 holds, but it doesn't explain everything.

A2 is the unfixed code again, with identical arguments. It differs from A in 32 Parquet files while every row matches. So Parquet bytes vary from run to run on this setup. But that variation reached only 4 tables between A and A2, while B differed from A in every Parquet file of all 31 tables. That includes tables such as `works` and `researchers` that are byte identical in A and A2. This evidence doesn't explain why B's byte differences are so much wider. The 42 vs 45 j9-temporal job count is only partly explained (details below).

This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run.

**Steps and disk (df -h /c)**

| When | C: free |
|---|---|
| After deleting run B's output and checkpoints (01:50:03Z) | 25G |
| After A2, its digests, and deleting the whole run directory (02:13:25Z) | 25G |

- A2 ran 2026-11-28T01:50:08Z to 02:06:03Z: rc=0, 955 s, "Running Spark version 3.5.0", 0 exception lines.
- Source was src-a (HEAD 2ac4ce6) with `--code-version git-2ac4ce6` and `--nonce 55b65e8b8bd9cea57706f84ec2730623`, so run_id `run-v1-f9629607eb97d6df54b9f8a5cfff2d667f5c017fbbbd6814ae4f59c91c893af2`. Config, local[2], 2g heap and local checkpoints were the same as A and B.
- I made no source changes. `CollaborationStatsJob.scala` sha256 is still 98d37ac26e22692ada6ce394d6bffe0ef02c45c83b9faad48f9a4a84b7b56036, and `CollaborationStatsJoinSpec.scala` is 995f3f3176c0463181afaed17b57ccd1cbca0383400550d7c4c91ef13fe6bd69. The last `sbt check` was RC=0: 3660 reported, 3457 succeeded, 0 failed, 203 canceled.
- `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s2-20261127T231012Z` is deleted (`ls`: No such file or directory).

**Comparison (same `digest.sh` and `RowDigest`)**

| Check | A vs A2 | A vs B | B vs A2 |
|---|---|---|---|
| Row digests and row counts (284 leaf dirs) | identical | identical | identical |
| `_SUCCESS` lists (174) | identical | identical | — |
| JSONL part bytes (559) | identical | identical | — |
| Parquet part files that differ | 32 | 535 (all non-empty) | 535 (only the 559 JSONL and 2 empty report files match) |

- All three row digest files hash to 479dc74716699ae6dbc76423b7081a0f7b7101a18d9504dce542fc77fd1fb8df.
- File digest lists: A d4b7a603…, B 20b1ea07…, A2 324425b4….
- The 32 files that differ between A and A2: authored 4, coauthor-edge-support 4, coauthor-edges 4, semantic-summaries 20. Nothing else differs between A and A2 at the byte level.
- The footer of an A2 `works` file holds only `created_by=parquet-mr version 1.13.1`, `org.apache.spark.version=3.5.0` and the Spark schema JSON. There is no run-dependent value, so footers don't explain B's wider byte difference. That leaves row order and encoding inside files, or schema JSON in B, which I couldn't inspect because B was already deleted.
- The row digest would not see a nullability change. No report records the output schemas. Alias keeps its child's nullability, and `CollaborationStatsJoinSpec` pins the `endpoints` names, types and nullability. That covers the only frames the fix touches, not the `works` file schema directly.

**j9-temporal listener counts (from each run's `summary.json`)**

| Metric | A | B | A2 |
|---|---|---|---|
| jobs | 42 | 45 | 44 |
| stages | 42 | 45 | 44 |
| tasks | 95 | 97 | 97 |
| shuffleReadRecords | 4333669 | 4334985 | 4334394 |
| shuffleWriteRecords | 1445960 | 1447276 | 1446685 |
| shuffleWriteBytes | 123175495 | 127683211 | 123268911 |

- The same code gave 42 and 44 jobs, so the job count varies run to run, and B's 45 is within one job of that spread.
- B's j9 shuffle write is about 4.5 MB higher than both A and A2, while A and A2 differ by about 93 KB. That part is unexplained.
- Every other job group (j1 to j8, j3 included) has identical jobs, tasks, records and bytes in all three runs, except j10 and j11 shuffle bytes, which differ by 1 to 13 bytes and where B equals A2.
- Full table: `scratchpad\logs\stage-groups-A-B-A2.txt`.

**`_reports` A vs B** (unchanged from my previous report)
- 30 plan files differ only in exprId and plan_id numbering. `plans/integrity-violations.txt` also shows the new `window#N AS window#N` alias.
- `summary.json`, `run-manifest.json` and `reproduction-manifest.json` differ in timestamps, local paths, shuffle bytes and j9 counts.
- The load manifests and the two empty report Parquet files differ only in part file names and checksums.

**Proposed commit message**
- Subject: `phase-16 spark-engineer: give the researcher metrics join's right side fresh attribute IDs`
- Body: "Re-alias window in both endpoint selects of CollaborationStatsJob so the LeftOuter join on (window, researcherId) shares no attribute ID with its left side; output names, types and nullability unchanged. Adds CollaborationStatsJoinSpec, which asserts the two sides share no exprId (fails without the fix, passes with it). Local check on Apache Spark 3.5.0 with the Experiment A inputs, row-level criterion: row digests, row counts, JSONL bytes and _SUCCESS lists identical between the unfixed and fixed runs. Parquet bytes vary run to run on this setup (two unfixed runs differ in 32 Parquet files with identical rows); the fixed run differed in every Parquet file, more widely than that control, which is not explained. The j9-temporal listener job count varies run to run (42 and 44 unfixed, 45 fixed), and its larger shuffle-byte difference is unexplained. This fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run."

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: WO-16-S2 control run (human option b): A2 unfixed control on Apache 3.5.0, comparison with A and B, cleanup
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CollaborationStatsJoinSpec.scala (earlier in WO-16-S2; unchanged). Scratch only, under C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\: runA2\ (runA2-files.txt, runA2-rows.txt, _reports\, timing.txt, spark-version.txt, run-stdout.txt), logs\a-a2-compare.log, logs\stage-groups-A-B-A2.txt, logs\df.log, run\FooterDump.scala
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationStatsJob.scala (earlier in WO-16-S2; unchanged, sha256 98d37ac26e22692ada6ce394d6bffe0ef02c45c83b9faad48f9a4a84b7b56036)
COMMANDS RUN: rm -rf runB/output runB/checkpoints; df -h /c (25G); CODE_VERSION=git-2ac4ce6 bash run.sh runA2 src-a 55b65e8b8bd9cea57706f84ec2730623 (rc=0, 955 s, Spark 3.5.0); digest.sh and RowDigest on A2 (rc=0); comparisons A vs A2, A vs B, B vs A2; FooterDump on one A2 works part file; rm -rf of the whole run directory (confirmed absent); df -h /c (25G); sha256sum of both changed files
TEST RESULTS: no source change; last sbt check RC=0 (3660 reported, 3457 succeeded, 0 failed, 203 canceled); sparkAnalytics/test on Linux 153/0; regression spec fails without the fix (2 of 4) and passes with it (4/4)
VALIDATION RESULTS: row-level criterion met A vs B (row digests and counts for 284 leaf dirs, 559 JSONL files, 174 _SUCCESS); Case 1 holds: A vs A2 Parquet bytes differ in 32 files with identical rows; B vs A and A2 differ in all 535 Parquet files, wider than the control, unexplained; j9 job count A=42, A2=44, B=45, so it varies run to run; B's +4.5 MB j9 shuffle write is unexplained
ASSUMPTIONS: Row.toString row digests capture values but not schema nullability; nullability is covered by Alias semantics and the endpoints schema test, not by an output-file schema comparison
RISKS: unproven against Amazon's 3.5.0-amzn-0 fork; B's wider Parquet byte difference and j9 shuffle-byte difference are not explained, though rows are identical; output file schemas were not compared between A and B
MANUAL ACTION REQUIRED: none for this work order; one EMR run through deploy-engineer to test the fix on 3.5.0-amzn-0, when the human approves it
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of CollaborationStatsJob.scala and CollaborationStatsJoinSpec.scala; then human commit and a bounded EMR run
```
````

### code-reviewer, WO-16-RV3

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 970, 2026-11-28T02:17:24.109Z. Verbatim:

````text
WO-16-RV3 review: spark-engineer change for WO-16-S2 (CollaborationStatsJob window re-alias)

Verdict: APPROVE. There are no critical or major findings. There are two minor findings, which do not block.

I had no shell, so I could not see the HEAD 2ac4ce6 version. I checked "behavior-preserving" against your description of the original, not a byte diff. No other copy of the old code exists in the tree: a grep for `weightedDegreeLong` matches only the two files under review.

1. Refactor is behavior-preserving (`CollaborationStatsJob.scala`)
- The frames are unchanged in structure:
  - `byWork` with `distinct().checkpoint()` at lines 64-67
  - `teamSize` at 68-70 and `perPaper` at 71-73
  - `perResearcher` aggregates at 74-80
  - `responsible` (inner join, `where`, `row_number`, `collect_list` truncation) at 81-97
  - `endpoints` (union of the A and B endpoints, then aggregate) at 98-116
  - `researcherMetrics = perResearcher.join(responsible, ...)` at line 119
- `run` (lines 124-198) keeps the public signature `(DataFrame, DataFrame, Int, RunContext): Output`. Its only caller, `CollaborationPipeline.scala:528`, is unchanged.
- `run` still does all of these:
  - the LeftOuter join at line 138
  - the broadcast `windowCols` join at 139
  - `na.fill(0L)` on the two endpoint measures at 140-141
  - the output column order `Windows.columns ++ ...` at 142-165
  - `checkpoint()` at 166
  - the orphan-endpoint `left_anti` check plus broadcast join at 169-175
  - both violation codes at 176-196
- `F.broadcast` is applied only to `windowCols` (139, 175), as before.

2. Are the right-side attributes fresh, and do other joins hit the same conflict?
- The error text matches Spark's CheckAnalysis rule for `Join` with `!duplicateResolved`. That rule tests only `left.outputSet ∩ right.outputSet`.
- With the aliases at lines 100 and 107, `endpoints` outputs nothing but new attributes:
  - the `window` alias from the first union branch (a Union takes its first child's output)
  - `researcherId` (a new alias)
  - the two aggregate aliases at 114-115
- So the line 138 join is resolved before any deduplication rewrite runs, whatever the fork does with Union or PullUpUnion-style rewrites.
- Both union branches are aliased. Only the first decides the Union's output, but aliasing both keeps the branches symmetric.
- The `left_anti` at 170-173 had the same cross-relation conflict on `window` before the fix (endpoints from the edges frame against `perResearcher` from `byWork`). It is now conflict-free. The join at 175 is also conflict-free, because the `left_anti` output is the endpoints output.
- Line 139 still shares `window` between the left side (from the `byWork` checkpoint) and `windowCols` (from the `authored` checkpoint). These are two different checkpointed frames with the same attribute ID. EMR never reached this join, because it failed one line earlier.
  - This is the same no-union pattern as `CoauthorGraphJob.scala:236-240`: `support`, checkpointed at 173, joins `edges`, checkpointed at 231, sharing `window`, `researcherA` and `researcherB`.
  - That join is built eagerly before job 3, and it got past analysis on EMR.
  - So I list line 139 as a risk, not a finding. It is the next place to look if the EMR run fails again.

3. Nullability, metadata, column order, and the Parquet byte difference
- `Alias` keeps the child's type and nullability. `Column.as(String)` in 3.5 drops only the dataset-id and column-position metadata keys. The `window` column of `Windows.frame` (`Windows.scala:29-34`, a `toDF` of tuples) has no metadata.
- `researcher-collaboration-stats` cannot change:
  - In a USING LeftOuter join, the output key comes from the left side, so the `window` at line 138 is `researcherMetrics`'s, not the aliased one.
  - The final select fixes the column order.
- `integrity-violations`: the aliased `window` reaches only the second branch of `unionByName` (186-196). The union takes its names and types from the first branch, and its nullability is the OR of both branches, which is unchanged.
- `Outputs.writeWindowed` (`Outputs.scala:19-27`) writes with `partitionBy(Windows.Label)`. So `window` is not stored in any Parquet data file or footer schema at all.
- I find no code-level reason for B to differ in all 535 files:
  - Jobs 1, 2, 4, 5, 6 and 8 (`CollaborationPipeline.scala:502-565`) do not depend on job 3. Their plans are untouched by this change.
  - If their files also differ between A and B, the cause is not this diff.
- The likely cause is the run ID:
  - `runId` comes from `RunFingerprint.of(Stage, a.codeVersion, inputDigest, configDigest)` plus `a.nonce` (`CollaborationPipeline.scala:413-419`). It is written into every provenance struct (`CollaborationStatsJob.scala:159`, `CoauthorGraphJob.scala:224`).
  - So a different `--codeVersion` or `--nonce` for B would change every file. That is consistent with row digests staying the same only if those digests leave out `provenance.runId`.
- The owner should confirm by comparing the `run_id=` path tokens of A, A2 and B, and the footer `org.apache.spark.sql.parquet.row.metadata` per table.

4. Spec (`CollaborationStatsJoinSpec.scala`)
- It cannot pass vacuously:
  - The precondition test (lines 76-80) requires the left side to share exactly the `window` ID with `j2.edges`.
  - Tests at 82-95 check that `endpoints` shares no ID with the left side or with the edges.
  - The schema test at 97-109 pins names, types and nullability.
- It tests the real code: `joinSides` is the production function, and `run` destructures its result at lines 133-134. The sides are built from real job 1 and job 2 outputs (41-64).
- One limit: checking the output sets of the two sides is exactly what `duplicateResolved` tests, but nothing confirms that `run` joins these particular two sides. `KnownGraphSpec`'s value tests partly cover that.
- `requireSparkRuntime` (`SparkTestSupport.scala:25`) cancels these tests on Windows, so `sbt check` on Windows shows them as canceled. This follows the repo convention, and the owner reports a Linux pass of 153/0.

5. Scala 2.12, style, ownership, secrets
- Scala 2.12: no Scala 3 syntax. The pattern `val JoinSides(...) = ...`, `final private[spark] case class` and `.toSeq` on an Array all compile on 2.12.
- Style: the modifier order and layout match the file's other code. I could not run scalafmt.
- Ownership: both paths are under `modules/spark/**`, owned by `spark-engineer`.
- Secrets: none present. No hardcoded endpoints or IDs.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-16-RV3 (phase 16, L14) - review of spark-engineer WO-16-S2
VERDICT: APPROVE
FINDINGS:
  - [minor] C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationStatsJob.scala:169-196 - an edge endpoint with no AUTHORED work in the window (or a weightedDegree != totalCoauthorOccurrences row): no test in modules/spark/src/test produces either EDGE_ENDPOINT_WITHOUT_AUTHORED_WORK or WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES (grep finds 0 matches; KnownGraphSpec.scala:347 asserts only violations.count() == 0) - the left_anti path now runs on the aliased window, and a regression that silently drops orphan rows would pass every test - owner: spark-engineer
  - [minor] C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CollaborationStatsJoinSpec.scala:82-95 - the spec checks only the line-138 sides; the line-139 join (left from byWork, windowCols from authored, both carrying window exprId X) and the line-170 left_anti are not checked, because windowCols is built in run, outside joinSides - if the EMR fork also rejects the no-union cross-checkpoint case, no local test predicts it - owner: spark-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: The refactor keeps every frame, filter, join type, broadcast hint, the orphan check and the output column order (CollaborationStatsJob.scala:64-121, 133-196). The endpoints output IDs are all new (lines 100, 101, 107, 108, 114, 115), so the line-138 duplicateResolved check passes regardless of union rewrites. Data-file schemas cannot change: window is the partition directory (Outputs.scala:25), and the USING LeftOuter keeps the left key. The 535-file Parquet difference cannot come from this diff for tables of jobs 1, 2, 4, 5, 6 and 8; the likely cause is a runId difference via codeVersion or nonce (CollaborationPipeline.scala:413-419).
ASSUMPTIONS: The HEAD 2ac4ce6 code matches the work-order description (no git access). Spark 3.5 Column.as keeps type, nullability and non-dataset metadata. EMR analysed job 2 (CoauthorGraphJob.scala:236-240) before failing in job 3.
RISKS: The fix is unproven on 3.5.0-amzn-0. CollaborationStatsJob.scala:139 is the next cross-checkpoint join on the same window ID, mitigated by the CoauthorGraphJob.scala:236-240 precedent. These spec tests are canceled on Windows. The Parquet byte difference stays unexplained until the run IDs and footer schemas are compared.
MANUAL ACTION REQUIRED: Before accepting B as equivalent, have the owner compare the run_id tokens and the footer schemas (org.apache.spark.sql.parquet.row.metadata) of A, A2 and B per table. The EMR validation run needs the usual human cost approval.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: one bounded EMR run via deploy-engineer (human-approved), then the human gate
```
````
