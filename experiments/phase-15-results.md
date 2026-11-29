# Phase 15 results: data pipeline and elasticity experiments

Owner: experiment-engineer. Work order WO-15-R1, written 2026-11-23 at HEAD `47489d7` (main); amended
by WO-15-R2 (human close decisions) and WO-15-R3 (code-review fixes), both based on commit `95d4dfb`. Every
number below is copied from a repository file, a sealed archive, or a command output quoted in an
experiment-engineer report of this phase; each one names its source. Paths are relative to the
repository root. `A1`, `A2`, `A3`, `A4`, `B1` and `B2` abbreviate the run IDs below. This file
reports; it does not re-derive anything.

Amended in phase 16 by WO-16-EA-A4-IMPORT (2026-11-28/29, HEAD `456d156` at the attempt-four
import). The amendment adds Experiment A Spark attempts three and four, which ran in phase 16 under
the phase 16 gate (`docs/agent-runs/phase-16/human-gate.md`). Attempt four completed, so the Spark
arm now has a completed result (section 2.1). The run labels A1 to A4 are not attempt numbers: the
Spark attempts are one = A2, two = A1 (with the Hadoop arm), three = A3, four = A4.

## 1. Header

| Field | Value | Source |
|---|---|---|
| Phase | 15 (spec: `docs/course/spec.md`, "Phase 15: run the data pipeline and elasticity experiments") | `docs/course/spec.md` lines 2000-2069 |
| Region | us-east-1 (all six runs) | `region` in each `derived/<run>/summary.json` |
| Dataset snapshot | dblp-2026-11-05 | `dataset.snapshot` in both manifests; `datasetSnapshot` in each A `summary.json`; `hadoop.snapshot` check in each B `checks.tsv` |
| Environment | course | `target.environment` in both manifests |

Manifests and approvals (human gate: `docs/agent-runs/phase-15/human-gate.md`):

| Experiment | Manifest | Approved canonical sha256 (current) | Gate line | Superseded approval |
|---|---|---|---|---|
| A | `experiments/exp-a-pipeline-baseline/manifest.json` (code.commitSha `9ab89ff26c7ef8ea05a07e191eda6e0dd5b7058a`) | `a5953594671b521812197f727d7b593d5ac4206570dafb589b6db29a7eca423d` | line 95 (approved_on 2026-11-21, cost_bound_usd 5.00) | `c4ee7edab9192aab8fee2b98ef90ca9313d0fea2bd082bb11ecfb0ba4e8fa0dd`, line 21 (2026-11-20; approval commit fcc8bd6, per A2's NOTE) |
| A (phase 16, current) | `experiments/exp-a-pipeline-baseline/manifest.json` (code.commitSha `9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3`) | `67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b` | phase 16 gate, attempt four section (approved_on 2026-11-28, cost_bound_usd 5.00) | `423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7` (2026-11-27, attempt three, code.commitSha `467df244`), revoked in the phase 16 gate; that gate also revokes `a5953594…` |
| B | `experiments/exp-b-hadoop-burst/manifest.json` (code.commitSha `5d8bbdbf67b42abb198104c064a5996ee623565b`) | `7d9e19d7c2d0966f8432c0fae51b29fb369ff656706a76f3caeb1a240404578d` | line 157 (approved_on 2026-11-23, cost_bound_usd 2.50) | `d67b609770f8ef404edd0cc366a9a92827cf9d8af4b1646f794fbe152d1728c0`, line 124 (2026-11-22; approval commit 575932c; code.commitSha `6dcd6ccdd273e9fd713216b4b257d027b9871b8b`) |

Runs (step windows from each run's `derived/<run>/steps.tsv`; gitSha from `raw/<arm>/run-summary.txt`):

| Run | Arm | Cluster | Step window (UTC) | gitSha of the arm | Outcome |
|---|---|---|---|---|---|
| A1 `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4` | hadoop | j-0691913U7LESAC3WADU | 2026-11-21T21:03:21Z .. 21:16:35Z | 2fc031abb6f85904d4bc0947873f1cda8a697b4c | partial |
| A1 (same run) | spark | j-072942910AZQLB02A2DX | 2026-11-22T05:08:15Z .. 05:12:37Z | 5ef17aec94989861522df755afe676060db992b4 | (spark step FAILED) |
| A2 `exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde` | spark | j-0691913U7LESAC3WADU | 2026-11-21T21:42:26Z .. 21:43:00Z | 2fc031abb6f85904d4bc0947873f1cda8a697b4c | partial |
| A3 `exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7` (phase 16) | spark | j-07630492EHUA1TBFQQV0 | 2026-11-28T18:18:47Z .. 18:23:22Z | 493735fe9b4c1413c80a31751668ac16321c36e4 | partial (spark step FAILED) |
| A4 `exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee` (phase 16) | spark | j-06793071YRG91EJ0CVGA | 2026-11-28T22:03:31Z .. 22:19:38Z | 7ea517a522156d4e6830a205cd633af943fc2cd0 | partial (spark step COMPLETED; no Hadoop arm in this run) |
| B1 `exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47` | hadoop | j-0143207BXQ2VJZ9N3KO | 2026-11-23T03:26:48Z .. 04:12:51Z | 4fcfba664b932cdb826018ac4ca3b86cc4e51196 | partial |
| B2 `exp-b-hadoop-burst.20261123T144255Z.019d29e6c024` | hadoop | j-0728104168HI78QOZS5V | 2026-11-23T14:43:40Z .. 15:13:46Z | a54170633e2ec9d1d1dcc6b4daf999e11b33a82a | partial |

Commits of record: B tools merged `dd30a7c`; A address limitation `683ed56`; attempt-one attribution
decisions `c0cb194` and `90f8c59`; B1 imported `2d969cc`; B2 imported `47489d7`. Phase 16: A
attempt four approved `661cccc`; A3 imported `456d156`; A4 imported but not committed when this
amendment was written.

## 2. Experiment A (Hadoop and Spark baseline)

Sources: `experiments/exp-a-pipeline-baseline/derived/<run>/summary.json`, `results.md`,
`steps.tsv`, `checks.tsv`, `failures.tsv`.

**A1** (`derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/`). Outcome partial; checks
passed 41, failed 2 (`summary.json` checksPassed, checksFailed); 5 failures.
- Hadoop arm COMPLETED on 3 instances: 9 jobs, MAP_INPUT_RECORDS 888611, 672529 output records,
  TOTAL_LAUNCHED_MAPS 187, TOTAL_LAUNCHED_REDUCES 37, NUM_KILLED_MAPS 6, NUM_KILLED_REDUCES 6,
  REDUCE_SHUFFLE_BYTES 305711685. Step wall time: 784 s summed, 780 s for hadoop-pipeline-full.
  J01 input parity: pass, pass. Source: `summary.json` hadoop.*, j01InputParity, and `steps.tsv`.
- Reference parity with the Phase 4 local run: 352 equal, 8 different (information only, see the
  limitations). Source: `summary.json` referenceParity.
- Spark arm FAILED on j-072942910AZQLB02A2DX after 248 s with an
  `org.apache.spark.SparkException: [INTERNAL_ERROR]` join resolution error. Spark groups 0, so
  there are no shuffle figures. Source: `steps.tsv` row spark-collaboration.
- Failed checks: `hadoop.commit` (gitSha 2fc031ab does not descend from 9ab89ff2) and
  `spark.step-state`. Source: `checks.tsv`.
- Estimated cost: 2.16 against a cost bound of 5.00; 1.08 per arm (`summary.json`).

**A2** (`derived/exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde/`, Spark attempt 1).
Outcome partial; checks 11 passed, 7 failed; 13 failures.
- The spark-collaboration step FAILED after 20 s with `java.lang.IllegalStateException: export
  manifest lists no author-affiliations table`. Source: `steps.tsv`.
- The run executed under the superseded A manifest c4ee7eda…, so its commit, config, job-config and
  lineage checks fail by design. The failing checks are `spark.commit`, `spark.config-committed`,
  `spark.config-pinned`, `spark.job-config-pinned`, `spark.input-pairing`, `spark.input-trees` and
  `spark.step-state`. Source: `checks.tsv`, and `failures.tsv` row 2 (the NOTE).
- The run records three refused Hadoop attempts: 20261121T055511Z (j-01761142G7TBZDBNRMEN) and
  20261121T061600Z (j-02159413459NV9J89PXO), both refused at the cluster state check, and
  20261121T200332Z (j-0122345YEBEVGBBWX8H), refused at the add-steps payload check. Source:
  `failures.tsv` rows 3-5 and `results.md` lines 107-109.
- Estimated cost: 1.08.

A limitations (each in the `## Limitations` section of the A `results.md` files, A1 from line 107,
A2 from line 93):
- The cost is the run script's estimate, not billed cost (A1 line 109).
- One run at one capacity on one bounded corpus: a baseline, not a scaling curve (A1 line 110).
- raw/ holds redacted copies.
- CloudWatch coverage. A1's CloudWatch export for cluster j-0691913U7LESAC3WADU was truncated: 102
  metrics were listed and 100 exported (per-cluster cap 100). The 2 not exported are HDFSBytesRead
  JobId=job_1795294490677_0007 and HDFSBytesWritten JobId=job_1795294490677_0005 (A1 `results.md`
  line 122, A2 line 104).
- The address line (WO-15-EA-L1). A1 raw holds at least 326 private VPC IPv4 address occurrences
  and at least 4724 internal EC2 host name occurrences; A2 at least 2 and 19. They are present and
  unredacted in the committed raw step logs; the human accepted them as is, and B's import tooling
  redacts them, or refuses the import where it cannot. Source: A1 `results.md` line 125, A2 line
  111, and `summary.json` unredactedAddresses.

### 2.1 Spark arm: four attempts, completed in attempt four (phase 16 amendment)

Sources: the manifest's successCriteria entry 8 (limitation 8), the phase 16 gate
(`docs/agent-runs/phase-16/human-gate.md`, sections "Experiment A attempt three" and "attempt
four"), and each run's `derived/<run>/summary.json`, `steps.tsv`, `checks.tsv`, `failures.tsv` and
`spark-groups.tsv`.

| Spark attempt | Run | Cluster, step | Code | Result | Cause, as recorded |
|---|---|---|---|---|---|
| one | A2 | j-0691913U7LESAC3WADU | gitSha 2fc031ab, under the superseded manifest c4ee7eda (code.commitSha d24205a) | FAILED after 20 s | `java.lang.IllegalStateException: export manifest lists no author-affiliations table`: the 77cece8b Hadoop export predates Phase 9 (A2 `steps.tsv`; manifest limitation (4)) |
| two | A1 | j-072942910AZQLB02A2DX, s-101701635YREPUC95YHH | gitSha 5ef17aec | FAILED after 248 s | `[INTERNAL_ERROR] Failure when resolving conflicting references in Join: Join LeftOuter, conflicting attribute window`, at CollaborationStatsJob.scala:96, on EMR Spark 3.5.0-amzn-0 (manifest limitation 8) |
| three | A3 | j-07630492EHUA1TBFQQV0, s-09040372AFRB5UL3AY7N | code.commitSha 467df244 (gitSha 493735fe), with the eacece2c LeftOuter fix | FAILED at 18:23:19Z; step 258 s | the same analyzer error (conflicting attributes: window) on the next join, the Inner broadcast window-columns join that adds distinctCoauthorCount and weightedDegreeLong (then CollaborationStatsJob.scala:139) (phase 16 gate; manifest limitation 8) |
| four | A4 | j-06793071YRG91EJ0CVGA, s-00372101H7C9BLABPF57 | code.commitSha 9c1424d (FreshJoins; gitSha 7ea517a descends with experiment and evidence changes only, check `spark.commit` passed) | COMPLETED, rc=0; step 952 s | none |

Archives (evidence root, outside the repository; tar sha256 verified by the orchestrator, archive
`SHA256SUMS` verified in WSL by experiment-engineer; each archive's `pipeline/1` is byte-identical
(`diff -r`) to the original attempt directory that was imported):

| Attempt | Archive | tar.gz sha256 | Entries | Metrics listed / exported, window |
|---|---|---|---|---|
| three | 20261128T225300Z-exp-a-a3-p15 | `3894d874a464891b11898696a538696c2b283c049ef67cfc19c8a0e995429b91` | 32 | 48 / 48 for j-07630492EHUA1TBFQQV0, 2026-11-28T18:00:00Z..19:00:00Z, 60 s |
| four | 20261128T225308Z-exp-a-a4-p15 | `4f9730bfadbd2059d7e9f122d16ebcaafa4848d49ad9b85d0233af2dd5546d72` | 77 | 47 / 47 for j-06793071YRG91EJ0CVGA, 2026-11-28T21:20:00Z..23:40:00Z, 60 s |

**A3** (`derived/exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7/`, Spark attempt three).
Imported against the current manifest 67fc3eda… as the recorded failure, through
`--spark-attempt` with NOTEs, as attempt one was. Outcome partial; 16 checks passed, 2 failed
(`spark.step-state` FAILED, and `spark.commit` by design: 493735fe does not descend from 9c1424d);
6 failures. EMR recorded no FailureDetails (`steps.tsv` failure column `absent`). The sealed
`stderr.gz` of s-09040372AFRB5UL3AY7N was collected while the step was running and ends at
18:21:45Z, before the failure, so the cause above comes from the gate record, not from a sealed log
line (A3 NOTE 1). Estimated cost 1.45.

**A4** (`derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/`, Spark attempt four).
Outcome partial: the importer marks a run without a Hadoop attempt as partial (importer header,
"Outcome"; failures.tsv row `COPY no Hadoop attempt was imported`). All 19 checks passed, 0 failed,
including `spark.step-state` COMPLETED, `spark.run-directory` (one new run directory and
reports/summary.json), `spark.commit`, `spark.config-pinned`, `spark.job-config-pinned`,
`spark.resolved-sha256` (c9ca26c9…), `spark.input-pairing` and `spark.input-trees`. Failures: the two
NOTEs and the COPY row; no check failure.

Spark arm (A4) next to the Hadoop arm (A1), from each `summary.json` and `steps.tsv`:

| Field | Hadoop arm (A1) | Spark arm (A4) |
|---|---|---|
| cluster | j-0691913U7LESAC3WADU | j-06793071YRG91EJ0CVGA |
| step state | COMPLETED | COMPLETED |
| main step wall time | 780 s (hadoop-pipeline-full) | 952 s (spark-collaboration) |
| step wall time, all steps summed | 784 s | 957 s |
| instances (CLUSTER-VERIFY, before submission) | 3 (bound 3) | 3 (bound 4) |
| jobs | 9 | 2411 |
| stages | n/a | 2425 |
| tasks | TOTAL_LAUNCHED_MAPS 187, TOTAL_LAUNCHED_REDUCES 37 | 13117 |
| input records | MAP_INPUT_RECORDS 888611 | 29352400 (listener sum over job groups) |
| output records | 672529 | 4140676 |
| shuffle | REDUCE_SHUFFLE_BYTES 305711685 | read 12518797186 B / 121502960 records; write 12205335245 B / 117300309 records |
| Spark pipeline run ID | n/a | run:v1:feb722e715385cbb4f0b1902e42e56f2aae89a991a71171a734c344b64880aba |
| cost estimate | 1.08 USD (0.72 × 90 / 60) | 1.45 USD (0.97 × 90 / 60 = 1.455) |

The two arms ran on different clusters (2026-11-21 and 2026-11-28), and the Spark arm reads the
Hadoop arm's J09 export, so the rows are not a speed comparison. Spark's 16 job groups are in A4
`spark-groups.tsv`. Estimated sum for the two arms that completed: 1.08 + 1.45 = 2.53 USD, against
the 5.00 bound. These are estimates, not billed cost.

A4 CloudWatch (`cloudwatch.tsv`, cluster j-06793071YRG91EJ0CVGA, window above): TaskNodesRequested
and TaskNodesRunning have maximum 0.0 over 63 datapoints; CoreNodesRunning has maximum 2.0. This is a
cluster-wide 60 s reading over the metric window. It does not remove the limitation below.

Attempt-four limitations, which stay as the manifest states them (limitation 8):
- The course cluster carries a Spot task group that Spark dynamic allocation may or may not use, so
  the run is not strictly at minimum capacity.
- The FreshJoins fix was unproven against Amazon's 3.5.0-amzn-0 fork before attempt four. Attempt
  four is the one EMR test of it (n=1). Before that, the only proof was local, on Apache Spark 3.5.0,
  and at row level.
- Parquet bytes vary run to run locally, and the per-job listener job counts shift between
  j5-paths, j6-communities and j7-bridges while rows stay identical. Neither is explained, and this
  run does not explain them.
- Attempt four is the last cluster for this experiment (phase 16 gate).

## 3. Experiment B (Hadoop burst, 16 reducers, Spot task group)

Sources: `experiments/exp-b-hadoop-burst/derived/<run>/scaling.tsv`, `capacity-timeline.tsv`,
`scale-events.tsv`, `instances.tsv`, `summary.json`, `checks.tsv`, `baseline-comparison.tsv`,
`output-parity.tsv`, `results.md`.

### B1: attempt one, the Spot role failure (`derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/`)

The steps COMPLETED: hadoop-pipeline-full took 2746 s (`steps.tsv`). Outputs are 672529 records;
output parity and J01 parity pass (`summary.json`).

| Criterion | Outcome | Result | Cited row |
|---|---|---|---|
| scale-out | spot-not-granted | FAIL | `scaling.tsv` line 2. TASK ig-0857426XWNX8PBDL3FM requested 1, running 0 from 2026-11-23T03:29:56Z (`capacity-timeline.tsv` line 16); it never reached running 1 by the steps-end snapshot at 04:13:26Z (line 108). |
| scale-in | no-scale-in-within-window | FAIL | `scaling.tsv` line 3 |
| spot-interruption | none | pass | `scaling.tsv` line 4 |
| scaling-bounds | as-approved | pass | `scaling.tsv` line 5: policy 2,3,2,2; peak requested 4, peak running 3 |
| capacity-record | complete | pass | `scaling.tsv` line 6 |

The cause is recorded in B1's first NOTE (`failures.tsv`, `results.md` Failures): the account lacked
the AWSServiceRoleForEC2Spot service-linked role. The fix is commit 5d8bbdbf; the gate records it at
line 146 and in manifest limitation 11.

B1 was imported against the current manifest 7d9e19d7… through the note path, as the human decided
(gate, end of file, commit 90f8c59). Consequences:
- `hadoop.commit` fails by design (gitSha 4fcfba66 descends from 6dcd6ccd, not from 5d8bbdbf).
- `hadoop.reducers-16` also fails (section 4.5).
- 43 checks pass and 2 fail (`summary.json`).

### B2: attempt two, scale-out and scale-in observed (`derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/`)

The steps COMPLETED: hadoop-pipeline-full took 1792 s (`steps.tsv`). 44 checks pass and 1 fails
(`hadoop.reducers-16`).

| Criterion | Outcome | Result | Cited row |
|---|---|---|---|
| scale-out | scale-out (via TASK) | pass | `scaling.tsv` line 2. Request row 14:46:57Z, provisioned row 14:51:30Z; the steps-end list shows instance ci-0671539SZSIB3QXEH68, created 14:47:50Z and ready 14:50:41Z. |
| scale-in | scale-in | pass | `scaling.tsv` line 3. TASK back to requested 0, running 0 at 15:17:13Z; the instance ended 15:16:29Z. |
| spot-interruption | none | pass | `scaling.tsv` line 4 |
| scaling-bounds | as-approved | pass | `scaling.tsv` line 5: policy 2,3,2,2; peak requested 4, peak running 4, bound 4; every row m5.xlarge, MASTER and CORE ON_DEMAND, TASK SPOT |
| capacity-record | complete | pass | `scaling.tsv` line 6 |

Capacity timeline, TASK group ig-002307428EEM7OUSOWUW (`capacity-timeline.tsv`; times UTC,
2026-11-23):

| TASK requested/running | First row | Last row | Rows | Lines | Human's record |
|---|---|---|---|---|---|
| 0/0 | 14:43:30Z (submission) | 14:45:50Z | 3 | before 16 | |
| 1/0 | 14:46:57Z | 14:50:21Z | 4 | 16-28 | requested 1 at 14:46:57Z |
| 1/1 | 14:51:30Z | 15:12:57Z | 20 | 32-108 | running 1 from 14:51:30Z through 15:12:57Z |
| 0/1 | 15:14:08Z (steps-end) | 15:16:11Z | 3 | 112-120 | requested 0 at steps end 15:14:08Z |
| 0/0 | 15:17:13Z | 15:33:39Z | 17 | 124-188 | running 0 from 15:17:13Z |

Every derived time equals the human's record.

Scale events (`scale-events.tsv` lines 2-6):
- line 2: CORE running 1 to 2 at 14:44:42Z. The CORE group was at requested 2, running 1 in the
  submission snapshot, so this is neither a scale-out nor a loss under the interpretation lines;
- lines 3-6: TASK requested 0 to 1, running 0 to 1, requested 1 to 0, running 1 to 0, at the times
  in the table above.

The instance appears in both the steps-end and post-run lists (`instances.tsv` line 5, seenIn
`post-run,steps-end`). The raw list pages are `runs/<B2>/raw/hadoop/capacity/list-instances.steps-end.page-001.json`
and `list-instances.post-run.page-001.json`.

Latencies (`summary.json` capacity.scaleOut and capacity.scaleIn):

| Interval | Seconds |
|---|---|
| First step start to the request row | 197 |
| Request row to the provisioned row | 273 |
| Task instance creation to ready (from the list) | 171 |
| Latest step end to the released row | 207 |
| Latest step end to the instance end | 163 |

CloudWatch corroboration (`cloudwatch.tsv`):
- line 47: ContainerPending Average for j-0728104168HI78QOZS5V, 66 datapoints, average 65.8613,
  maximum 646.9167;
- line 52: ContainerPendingRatio, average 6.7034.

Output parity and cost:
- All 16 rows of `output-parity.tsv` (15 tables plus the total) equal A's; 672529 records.
- costEstimateUsd 1.45, within the 2.50 bound (`summary.json`).
- Failures: 2 NOTEs (the metrics cap, and the approval recorded after the run) plus the
  `hadoop.reducers-16` check (`failures.tsv`).

### B versus A (descriptive only)

`baseline-comparison.tsv` in each B derived directory compares B with A's pinned A1 tables. The
manifest limitations (6) and (7) and the B1 `results.md` limitation line 135 (B2 line 134) set the terms: one
run each (n=1), and B differs from A in more than partitioning (the Spot group, the capacity calls, a
different cluster, a jar from a later commit). The table therefore supports no speed claim.

As derived (B2 `baseline-comparison.tsv`):
- Configured reducers: 4 for A, 16 for B, per job.
- TOTAL_LAUNCHED_REDUCES: 16 or 17 for B against 4 or 5 for A.
- REDUCE_SHUFFLE_BYTES B/A ratios: 1.0088 to 1.3261.
- hadoop-pipeline-full step wall time: 780 s for A, 1792 s for B (ratio 2.2974). For B1 it is 2746 s
  (ratio 3.5205).

## 4. Gate check (`docs/course/spec.md` lines 2063-2069)

### 4.1 "At least one scale-out and one scale-in event are shown": met

B2 shows one TASK scale-out and one scale-in, in recorded rows and in the EMR list-instances timeline:
- `scaling.tsv` lines 2-3;
- `capacity-timeline.tsv` lines 16, 32, 112 and 124;
- `scale-events.tsv` lines 3-6;
- `instances.tsv` line 5 (steps-end and post-run).

B1 shows none (spot-not-granted). It is reported as its own run, not hidden.

### 4.2 "Metrics use synchronized timestamps": partly met

Clock of each source:
- Capacity rows (`raw/hadoop/capacity/instance-groups.tsv`, utc column): written by the runner from
  its local clock in UTC.
- EMR step timeline (`raw/hadoop/steps/*.json`): the AWS service clock, printed with a local offset
  (-06:00). The importer converts it to UTC with `date -u`, giving `import-record.json` steps
  startUtc and endUtc.
- list-instances CreationDateTime, ReadyDateTime and EndDateTime: the AWS service clock, with an
  offset. derive.py converts them to UTC epoch seconds (`to_epoch`) and writes UTC in `instances.tsv`.
- Each B `import-record.json` states its source in the field timeSource: "EMR step timeline and
  capacity snapshot times (AWS service clock and the runner clock, UTC); import time from the local
  clock" (B1 `raw/import-record.json` line 398, B2 line 395).
- CloudWatch AWS/ElasticMapReduce: exported at a 60 s period. `cloudwatch.tsv` keeps only the
  label, datapoint count, average and maximum. derive.py does not align CloudWatch timestamps with
  the capacity rows; it uses CloudWatch only as corroboration.

Consistency check in B2: the AWS-clock events precede the runner rows that observe them. The
instance was ready at 14:50:41Z, before the running-1 row at 14:51:30Z, and ended at 15:16:29Z,
before the 0/0 row at 15:17:13Z (`instances.tsv` line 5; `capacity-timeline.tsv` lines 32, 124).

Limits:
- The runner host's clock synchronization (for example NTP status) is not recorded in the repository.
- Capacity rows have the snapshot cadence as their resolution: snapshotSeconds 60, taken at 30 s
  step polls (`raw/hadoop/capacity/capacity-config.txt`; B `results.md` limitation lines).
- CloudWatch has a 60 s period.
- Both B CloudWatch exports hit the 100-metric per-cluster cap: 102 metrics listed, 100 exported.
  B1 and B2 `failures.tsv` NOTE rows; B1 `results.md` line 128, B2 line 127. A1's export was
  truncated the same way: 102 metrics listed, 100 exported; the 2 not exported are HDFSBytesRead
  JobId=job_1795294490677_0007 and HDFSBytesWritten JobId=job_1795294490677_0005 (A1 `results.md`
  line 122).

### 4.3 "Raw experiment data is preserved": met, with stated exceptions

- **Run seals.** Each run's `raw/SHA256SUMS` verifies with `sha256sum -c --quiet` (command output
  quoted in section 7): A1 72 files, A2 47, B1 56, B2 54. Phase 16: A3 35 entries (`raw/SHA256SUMS`
  sha256 `ffd0c0fd8e7d02fee7d9d9146954b55a66ae56922ee19dba191c132bcf8b8eac`) and A4 80 entries
  (`05a6e3be8878f5a5a72f3aa43dca9eb69d6de530df926283e0d0bf49951156ed`), both `sha256sum -c` OK at
  import; their archives are listed in section 2.1.
- **Sealed archives** in the evidence root, outside the repository. Each was verified by tar
  sha256, its `.tar.gz.sha256` file, and the archive `SHA256SUMS`:
  - 20261122T175956Z-exp-a-close-p15: `6fcd793fc5da9c09e615258d19f828a875d2ce0974457883a3cba8d5a70d188c`
    (SHA256SUMS of 104 entries OK);
  - 20261123T045420Z-exp-b-a1-p15: `8649563a8e79b8c3450f64f72a5fca4825d9b79b13ab67c218aca8d760dc0808`
    (53 entries; its pipeline/1 equals B1's attempt directory);
  - 20261123T183629Z-exp-b-a2-p15: `0aebd054b18f9e67598889243fefb9ebdefa7f58edd2e43cb7fe6ba9fdc0f289`
    (51 entries, 15 metric files; its pipeline/1 equals B2's attempt directory).
- **Redaction records.** Each run has `raw/redaction-record.json` giving the original and redacted
  sha256 of every changed file:
  - B1: 25 of 52 files redacted;
  - B2: 24 of 50 files redacted;
  - families in both: account-id, bucket-N, dns-N, ip-N, local-evidence-root.
- **Write-once.** raw/ is write-once by tool and by git. The importers never overwrite a run
  directory, and runs are committed (B1 `2d969cc`, B2 `47489d7`). The importers' `chmod -R a-w` has
  no effect on the DrvFs checkout under /mnt/c (the directories show drwxrwxrwx), so integrity rests
  on SHA256SUMS and git, not file modes.
- **Accepted exception.** A's raw step logs keep private VPC IPv4 addresses and internal EC2 host
  names; the human accepted them as is (A1 `results.md` line 125, A2 line 111).

### 4.4 "Costs and limits are stated": met

- **Formula.** The estimate is the run script's: hourly estimate × (MAX_WALL_MINUTES + idle timeout
  / 60) / 60, with inputs from `raw/<arm>/run-config.conf`.
  - A, per arm: 0.72 × (60 + 1800 / 60) / 60 = 1.08 (A1 sum 2.16, A2 1.08).
  - B, per run: 0.97 × (60 + 1800 / 60) / 60 = 1.455, printed as 1.45 (B1 1.45, B2 1.45).
  - Source: `summary.json` estimatedCostUsdSum and hadoop.costEstimateUsd; the B `hadoop.cost-estimate`
    check row in `checks.tsv`.
- **It is an estimate, not billed cost.** The A and B `results.md` limitations say so: A1 line 109,
  B1 line 134, B2 line 133.
- **Bounds.** Gate cost_bound_usd: A 5.00 (line 95), B 2.50 (line 157). Manifest limits:
  - A: costBoundUsd 5.00, costEstimateUsd 2.16, emrMaxCapacityUnits 3, durationCapMinutes 150;
  - B: costBoundUsd 2.50, costEstimateUsd 1.46, emrMaxCapacityUnits 4, durationCapMinutes 90,
    maxWallMinutes 60.
- **EMR capacity bounds.** For B: managed scaling 2,3,2,2 (`raw/hadoop/capacity/managed-scaling-policy.submission.json`,
  check `capacity.policy`); instance bound 4 (`capacity.instance-bound`); EMR_MAX_INSTANCES 4 in
  `run-config.conf`. For A: EMR_MAX_INSTANCES 3.

### 4.5 "Failures are reported, not edited out of existence": met

Failures recorded in this phase:
- **B1 Spot role failure.** spot-not-granted; its own run (section 3).
- **`hadoop.reducers-16` fails in both B runs.** Manifest criterion [3] requires TOTAL_LAUNCHED_REDUCES
  − NUM_KILLED_REDUCES − NUM_FAILED_REDUCES = 16 for every job. Every job has 16 configured reducers
  and NUM_FAILED_REDUCES is 0 or absent. Counts from each B `hadoop-jobs.tsv` (columns
  TOTAL_LAUNCHED_REDUCES and NUM_KILLED_REDUCES) and the `hadoop.reducers-16` row in `checks.tsv`:

  | Job | B1 launched/killed → net | B2 launched/killed → net |
  |---|---|---|
  | j01 | 16/1 → 15 FAIL | 16/1 → 15 FAIL |
  | j02 | 16/1 → 15 FAIL | 16/1 → 15 FAIL |
  | j03 | 16/1 → 15 FAIL | 16/1 → 15 FAIL |
  | j04 | 17/1 → 16 | 16/1 → 15 FAIL |
  | j05 | 17/1 → 16 | 17/1 → 16 |
  | j06 | 16/1 → 15 FAIL | 16/2 → 14 FAIL |
  | j07 | 16/1 → 15 FAIL | 16/1 → 15 FAIL |
  | j08 | 16/1 → 15 FAIL | 16/1 → 15 FAIL |
  | j09 | 16/1 → 15 FAIL | 17/1 → 16 |

  The raw files cannot show whether the killed reduce attempts were speculative. No B step log
  contains "speculat" or a reduce attempt ID; the only kill lines are the job-counter summaries
  ("Killed reduce tasks=N"); the JobCounter group has no speculative counter. The criterion was not
  changed. Human decision (section 8): it stays a failed success criterion in both B attempts, with
  the cause recorded as killed attempts that the raw logs cannot classify. It is not relaxed, not
  rerun, and kept separate from the spec gate.
- **`hadoop.commit` on B1, by design.** It was imported against the current manifest (B1 NOTE 1).
- **A failures.** Spark attempts one, two and three FAILED (sections 2 and 2.1), and each is its own
  imported run (A2, A1, A3). The A1 `hadoop.commit` failed. The A2 by-design checks failed, and so
  did the A3 `spark.commit`. Three refused A attempts are recorded in A2's failures. Spark attempt
  four (A4) COMPLETED with no failed check.
- **Metric caps.** A1, B1 and B2 (section 4.2).
- **Approvals recorded after B2 ran.** The gate says so at line 155; B2's NOTE records it. The
  human accepted this as recorded (section 8). The approvals that gated the execute were in the gate before the run: the plan (PLAN-APPROVED, gate
  line 149), the config checksum (1f852055…, line 128) and the resolved digest (ba9dafb2…, line 151). The manifest
  approval line followed because deploy.sh rejects experiments/ changes on top of a planned commit.
  The human's explanation is in the uncommitted extension of gate line 155. Gate line 137 records
  that "deploy.sh accepts only docs/agent-runs/ or releases/ changes on top of a planned commit".
- **Idle-out cluster recreations.** The gate records them: j-01761142G7TBZDBNRMEN (line 55),
  j-02159413459NV9J89PXO (line 67), j-0122345YEBEVGBBWX8H (line 79), j-01872673UB2RO9VA0EJY
  (line 117), and the plan rows at lines 40, 52, 64, 76, 88, 111 and 119. For B, j-0140413126UCCMV1P7W4
  idled out before execute, replaced by j-0728104168HI78QOZS5V (line 150).

### Overall

- **The full set of B success criteria is not met.** Criterion [3] ("Partitioning applied")
  fails in both B runs (`hadoop.reducers-16`), and B1 also fails [6] and [7]. Per the human's
  decision, [3] stays a recorded failure (section 8).
- **In B2, every other manifest criterion is met.** Each has a passing check or criterion row:
  - [0] completion: `hadoop.step-state`, `hadoop.not-timed-out`, `hadoop.not-interrupted`;
  - [1] inputs: `hadoop.input-digest`, `hadoop.j01-input-records`, the `input:` rows;
  - [2] configuration: `hadoop.config-pinned`, `hadoop.conf-xml`, `hadoop.resolved-sha256`. The
    resolved digest ba9dafb2… equals the gate's line 151;
  - [4] output parity: `hadoop.output-parity`, `hadoop.exported-counters`;
  - [5] to [9]: `scaling.tsv` lines 2-6;
  - [11] cost: `hadoop.cost-estimate`, `cost-bound`;
  - [12] one cluster per run: `hadoop.cluster-not-a`, `hadoop.cluster-one-run`, `hadoop.cluster-profile`;
  - [10]: rows cited; CloudWatch present, with the cap recorded;
  - [13]: every attempt imported.
- **The spec gate item 4.1 is met by B2 regardless of [3].** [3] concerns the configured partition
  count, not the scaling evidence.

## 5. Experiments C, D, E and F: not run

| Experiment | Status | Verifiable facts | Reason not run |
|---|---|---|---|
| C embedding backlog | not run | `experiments/` holds no C manifest (only `_contract`, `exp-a-pipeline-baseline`, `exp-b-hadoop-burst`, `README.md`). The gate has no EXPERIMENT-APPROVED line for C. `infra/terraform` defines one ECS service, `api` (`modules/compute/main.tf:300`), with scaling policies only for it (lines 354-381). No embedding-worker ECS service and no SQS-backlog scaling policy exist. Embedding ingestion is a Step Functions workflow (`infra/terraform/README.md:29`). Pointers for the reason: Phase 8 chose "Manifest driven batch queue design instead of SQS" (`docs/agent-runs/phase-08/human-gate.md:35`; `docs/agent-runs/phase-08/prompt.md:33`); the code describes "The bounded, manifest-driven embedding work queue (no SQS)" (`modules/storage/src/main/scala/scholarchain/storage/embedding/EmbeddingQueue.scala:44`); `infra/terraform/README.md:250` states "The application uses no SQS queue (Phase 8 human decision 2)"; `git grep` finds no SQS client (`SqsClient`, `ReceiveMessage`) under `modules/`. | the application has an in code, manifest driven embedding queue but no SQS queue and no SQS consumer, so the embedding backlog cannot be observed without new application code and Terraform. |
| D query load | not run | No D manifest under `experiments/`; only the contract example `experiments/_contract/examples/query-load.pending.json`. No EXPERIMENT-APPROVED line for D. The `api` ECS service has CPU and request scaling policies (`modules/compute/main.tf:363`, `:381`). Pointers for the reason: `api_service_enabled = false` (`infra/terraform/environments/course/course.tfvars:59`, commented at lines 50-58 as off for cost); in the git history of that file the setting has only ever been added as `false`. Neptune is off (`neptune.enabled = false`, `course.tfvars:92`). The deadline and the effort estimate are not recorded in the repository. | the API service was never enabled in the course environment, and D needs the live serving path with Neptune, DynamoDB, S3 Vectors and the LLM. Standing it up was estimated at days and was deprioritized to protect phases 16 and 17 before the November 25 deadline. |
| E retrieval modes | not run | No E manifest under `experiments/`. No EXPERIMENT-APPROVED line for E. OpenSearch is not implemented (`infra/terraform/README.md:202-207`); S3 Vectors indexes exist (`modules/vectors/main.tf:80`, `:96`). The serving path facts are as for D (`course.tfvars:59`, `:92`). | same serving path requirement as D. |
| F failure and recovery | not run | No F manifest under `experiments/`. No EXPERIMENT-APPROVED line for F. An events SQS queue with a dead-letter queue exists (`modules/workflow/main.tf:435`, `:443`), with a redrive policy (line 451, maxReceiveCount line 453), an event retry policy (line 494), and a Step Functions Retry on States.ALL for the EMR terminate step (line 148); `infra/terraform/README.md:250-251` documents that the `pipeline-events` queue and its DLQ carry EventBridge workflow events only. The approval of an F design (a Step Functions transient failure) was not found in the repository. | the design was approved as a Step Functions transient failure but not built, deprioritized for time. The deployed retry and dead letter configuration is documented in its place. |

Overall (human, verbatim): solo project under the deadline, scope cut to the phase gate on November 21. (This scope decision is not recorded elsewhere in the repository.)

## 6. Limitations

- n=1 per run. B1 did not scale, so B has one run with scaling evidence (B2). No variance estimate
  is possible.
- B versus A is confounded (manifest limitation (7)). The comparison is descriptive and supports no
  speed claim.
- Timing resolution is about 60 s plus one poll (manifest limitation (10)).
- CloudWatch exports are capped at 100 metrics per cluster, and A1, B1 and B2 hit the cap. CloudWatch
  values are cluster-wide aggregates at a 60 s period, and derive.py does not time-align them.
- The runner host clock synchronization is not recorded.
- Costs are estimates at list prices with the Spot bid ceiling, not billed cost.
- `hadoop.reducers-16` fails in both B attempts; the cause is killed attempts that the raw logs
  cannot classify as speculative or not. By the human's decision it stays a failed criterion, is
  not relaxed, and is not rerun (section 8).
- B1, A2 and A3 were imported against superseded approvals through the note path, so their commit,
  config and lineage checks fail by design (for A3 only `spark.commit` fails; its configuration and lineage checks pass).
- A raw keeps unredacted private addresses (accepted by the human).
- raw/ file modes are not enforced on DrvFs.
- The spec's Experiment B is "Hadoop and Spark burst" (`docs/course/spec.md` lines 2019-2022), but
  B ran the Hadoop arm only (B manifest `workload.pipeline` "hadoop", `manifest.json` line 309). No
  Spark arm succeeded in Phase 15 (A1 and A2 `summary.json` spark.stepState FAILED). In phase 16,
  Spark attempt three failed (A3) and attempt four completed (A4 `summary.json` spark.stepState
  COMPLETED), so a single (n=1) Spark baseline exists. There is still no Spark burst.
- A4, the Spark baseline, carries the attempt-four limitations in section 2.1: the Spot task group
  (not strictly minimum capacity), the fix unproven on EMR before this one run, and the unexplained
  Parquet byte and listener job-count variation.
- The A3 failure cause is recorded only in the phase 16 gate. Its sealed step stderr ends before the
  failure.
- The two Experiment A arms are separate runs on separate clusters (Hadoop A1, Spark A4). No single
  import holds both completed arms, so the `cluster-profile-consistent` check exists only in A1. The
  committed run configurations both pin emr-7.0.0 and m5.xlarge.
- Experiments C to F were not run; Phase 15 shows EMR elasticity only. The spec's other scaling
  rules (embedding workers, retrievers, rank and synthesis, DynamoDB, Step Functions and SQS) have no
  experiment evidence in this phase.
- B manifest erratum: the manifest says "16 tables" for output parity; A has 15 tables plus a total
  (B1 `results.md` line 139, B2 line 138).
- B interpretation lines: the reading of criteria [6] and [7] that derive.py applies is stated in B1
  `results.md` lines 140-144 (B2 lines 139-143) and in `summary.json` interpretation. The human
  confirmed the running-row reading (section 8).

## 7. Verification of cited paths

Every path cited above was checked with a script that tests each one; the command and its output
are quoted in the experiment-engineer reports of WO-15-R1 and WO-15-R2.

## 8. Human close decisions (2026-11-23)

Recorded verbatim, attributed to the human architect (relayed in work order WO-15-R2). None of these
decisions changes a scored result in a derived file.

1. Reducer criterion (section 4.5): "Reducer criterion: keep it as a failed success criterion in
   both B attempts, cause recorded as killed attempts that the raw logs cannot classify as
   speculative or not. Do not relax the criterion and do not rerun. It is separate from the spec
   gate and stays that way."
2. Running-row reading (B `results.md` interpretation lines; B2 `capacity-timeline.tsv` lines 32-112):
   "Running row reading: confirmed. A Spot node that is running by the steps end snapshot counts,
   and attempt two's node was running from 14:51:30Z through steps end, so the reading is
   conservative."
3. Approval timing (gate line 155, with the human's uncommitted explanation added to that line):
   "Approval timing: accepted as recorded. The human approvals that gated the execute, the plan,
   the config checksum and the resolved digest, were in the gate before the run. The manifest
   approval line followed because deploy.sh rejects experiments/ changes on top of a planned
   commit."
   The gate lines it refers to are line 149 (PLAN-APPROVED), line 128 (config checksum) and line 151
   (resolved digest). Gate line 137 records that "deploy.sh accepts only docs/agent-runs/ or
   releases/ changes on top of a planned commit".
