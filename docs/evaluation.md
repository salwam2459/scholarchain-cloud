# ScholarChain evaluation

Owner: `documentation-engineer` (work order WO-17-DOC-C, phase 17 stage 2). Written 2026-11-29 at
HEAD `063eb5b`.

This file collects every experiment and evaluation that has committed runs. For each one it gives
the method, where the raw and derived results are, the result tables, the plots, the uncertainty,
and the threats to validity. Every number is copied from a committed file, and each one names its
file and run ID. Nothing here was recomputed except where a row says "derived here", and those rows
show the arithmetic. Links are relative to this file.

The two detailed result records stay authoritative. This file summarizes them and links back:

- [`experiments/phase-15-results.md`](../experiments/phase-15-results.md): Experiments A and B,
  amended in phase 16 for Spark attempts three and four.
- [`reports/phase-16-results.md`](../reports/phase-16-results.md): evaluation groups G1 to G7.
  That report was written before Spark attempt four and before the G5 rerun, so sections 6 and 14
  of it are superseded on those two points. See section 12 below ("Stale records").

Related documents: [architecture](architecture.md), [data lineage](data-lineage.md),
[threat model](threat-model.md), [service limits](service-limits.md), [runbook](runbook.md),
[API reference](api-reference.md), [deliverables](deliverables.md), the
[final report](../reports/final-report.md) and the [demo script](demo-script.md).

## 1. What was evaluated, and what was not

| Item | Status | Runs of record (run ID) | Result record |
|---|---|---|---|
| Experiment A, Hadoop and Spark baseline | Hadoop arm COMPLETED (A1). Spark arm FAILED in attempts one to three and COMPLETED in attempt four (A4, n=1) | `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4` (A1), `...20261121T211814Z.fae3f2d19dde` (A2), `...20261128T180612Z.a59ba1fdfbd7` (A3), `...20261128T215155Z.a5c95a68edee` (A4) | [phase-15-results.md](../experiments/phase-15-results.md) sections 2 and 2.1 |
| Experiment B, Hadoop burst | B1: steps COMPLETED, scale-out FAILED (spot-not-granted). B2: scale-out and scale-in observed | `exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47` (B1), `exp-b-hadoop-burst.20261123T144255Z.019d29e6c024` (B2) | [phase-15-results.md](../experiments/phase-15-results.md) section 3 |
| G1 entity resolution (`eval-er-gold`) | PASSED | `eval-er-gold.20261124T151054Z.491b3ec2584a` | [phase-16-results.md](../reports/phase-16-results.md) section 2 |
| G2 graph correctness (`eval-graph-correctness`) | first run FAILED (kept), final run PASSED | `eval-graph-correctness.20261124T165139Z.b33b85284b5a`, `eval-graph-correctness.20261124T183734Z.497fefdafd2d` | section 3 of the same |
| G3 retrieval (`eval-retrieval`) | **not evaluated** (manifest kind `not-evaluated`, no run) | none | section 4 of the same |
| G4 answer quality (`eval-answer-quality`) | **not evaluated** (manifest kind `not-evaluated`, no run) | none | section 5 of the same |
| G5 performance and elasticity (`eval-perf-elasticity`) | PASSED, first run and rerun | `eval-perf-elasticity.20261124T151506Z.6fae8de3090a`, rerun with the Spark arm `eval-perf-elasticity.20261129T005220Z.1131c9b7266a` | section 7 below; first run in section 6 of the same |
| G6 agentic factory (`eval-factory-metrics`) | first run FAILED (kept), final run PASSED | `eval-factory-metrics.20261124T151724Z.72f7b877c4f2`, `eval-factory-metrics.20261124T154049Z.a14188feecfa` | section 7 of the same |
| G7 reproducibility (`eval-reproducibility`) | FAILED, both runs. The second is the G7 record by human decision | `eval-reproducibility.20261124T122548Z.c969f345df61`, `eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` | section 8 of the same |
| Experiments C, D, E and F | **not done** (no manifest, no approval, no run) | none | [phase-15-results.md](../experiments/phase-15-results.md) section 5 |

G3 and G4 are recorded as not evaluated. The human's gate decision is in
[`docs/agent-runs/phase-16/human-gate.md`](../docs/agent-runs/phase-16/human-gate.md) line 13
("Group 3 and 4 get a manifest of kind not evaluated with the reason, no run") and line 36. Their
approval stays `pending` (manifest `approval.status`, replayed in section 13).

## 2. Common method

The common method is defined in [`experiments/README.md`](../experiments/README.md) sections 2 to 5
and 9.

- **Manifest and approval.** Each experiment has one JSON manifest. A manifest is approved by a
  human `EXPERIMENT-APPROVED` line in the phase human gate. That line carries the manifest's
  canonical sha256. A superseded approval is revoked by an `EXPERIMENT-REVOKED` line. The current
  checksums are listed in section 13.
- **Cloud runs (A, B).** These ran on Amazon EMR in the `course` environment through
  `scripts/run-bounded-pipeline.sh`. deploy-engineer was the executor, and the human approved each
  plan. experiment-engineer imported the evidence with
  `experiments/<id>/tools/import-pipeline-evidence.sh`, which redacts it (`raw/redaction-record.json`)
  and seals it with `raw/SHA256SUMS`. `experiments/<id>/tools/derive.py` rebuilds the derived
  tables and plots from `raw/`. The unredacted originals are kept in sealed archives in the evidence
  root, outside the repository ([phase-15-results.md](../experiments/phase-15-results.md) sections
  2.1 and 4.3).
- **Local evaluations (G1 to G7).** These ran through `experiments/_eval/run.sh`, under human
  decision D1 (gate line 7). The run is AWS-free: credentials are unset and an `aws` shim fails.
  Every budget is 0 and the cost bound is 0.00. The run is write-once and sealed, and it is
  committed ("frozen") before the next run (gate line 64).
- **No model judging.** No evaluation used an LLM judge. Every evaluation manifest sets
  `modelCallBudget` 0 ([phase-16-results.md](../reports/phase-16-results.md) section 11).

## 3. G1 entity resolution against the Phase 5 gold set

Run [`eval-er-gold.20261124T151054Z.491b3ec2584a/raw/`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/).
Results are in [`er-v1-metrics.json`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-metrics.json)
and [`er-v2-metrics.json`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v2-metrics.json).

**Method.** The gold set is
[`docs/agent-runs/phase-05/gold/gold-review-labels.csv`](../docs/agent-runs/phase-05/gold/gold-review-labels.csv).
It holds 220 pairs that the human labelled (105 same, 107 different, 8 unsure), from seed 20261107.
The 8 unsure pairs enter no metric, so 212 pairs are scored. ACCEPTED counts as a merge. The table
reports two treatments of UNRESOLVED: `unresolved-as-not-merged` and `decided-only`. Intervals are
Wilson 95% intervals, plus a 2000-resample percentile bootstrap with seed 20261123.

Unweighted gold pairs (`reproduced.overall.unweighted`, `intervals`, `bootstrap` in each metrics
file):

| Policy | Treatment | Precision [Wilson 95%] | Recall [Wilson 95%] | F1 | Bootstrap 95% F1 |
|---|---|---|---|---|---|
| er-v1 | unresolved-as-not-merged | 0.8878 (87/98) [0.8101, 0.9362] | 0.8286 (87/105) [0.7452, 0.8887] | 0.8571 | [0.8057, 0.9041] |
| er-v1 | decided-only | 0.8878 [0.8101, 0.9362] | 1.0000 (87/87) [0.9577, 1.0000] | 0.9405 | not computed |
| er-v2 | unresolved-as-not-merged | 0.9886 (87/88) [0.9384, 0.9980] | 0.8286 (87/105) [0.7452, 0.8887] | 0.9016 | [0.8557, 0.9423] |
| er-v2 | decided-only | 0.9886 [0.9384, 0.9980] | 1.0000 (87/87) [0.9577, 1.0000] | 0.9943 | not computed |

Coverage on the gold set is 0.6745 for er-v1 and 0.6274 for er-v2. The unresolved rate over the
full population of 368495 mention decisions is 0.4545 for er-v1 and 0.4796 for er-v2. The
path-level tables (exact-id, deterministic-bibliographic and probabilistic) and the stratum-weighted
figures are in [phase-16-results.md](../reports/phase-16-results.md) section 2.1.

**Not measured.** The `llm-adjudicated` path was not measured. The adjudication used an all-abstain
fake client (`fake-abstain-all`): 500 pairs were selected and 500 abstained. Model adjudication
quality is therefore unknown.

**Validity.** The er-v2 figures are optimistic. Its given-name guard was derived from these same
labels, so they are not an independent test set for er-v2 (`notes` in `er-v2-metrics.json`;
`docs/agent-runs/phase-11/human-gate.md` decision 6). The er-v1 reference check reproduced the
earlier evaluation with 0 differences (`er-v1-reference-check.json`).

## 4. G2 graph correctness

The final run is [`eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/),
with results in [`graph-audit.json`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/graph-audit.json)
and [`known-graph.json`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/known-graph.json).

**Method.** A read-only Spark 3.5.6 audit of the Phase 6 local Spark output
(`spark-c-20261109T024139Z`) and its J09 input. It is not an audit of the EMR Spark run A4. The
audit checks referential integrity and duplicates over the full tables, then a sampled provenance
audit of 100 edges. The run also includes the known small-graph test suites.

| Check family | Result | Denominator | Source field |
|---|---|---|---|
| Referential integrity (8 checks) | 0 violations each | 427086 edge endpoints, 218200 support rows, 106782 authored rows, 213543 edges | `integrity` |
| Duplicates (6 checks) | 0 violations each | 96135 researcher rows, 30656 work rows, 213543 edges, and others | `duplicates` |
| Edge without support | 0 | 213543 edges | `orphans` |
| Researcher without an authored row | 0 | 96135 researcher rows | `orphans` |
| **Work without an authored row in its window** | **810 (rate 0.0264)** | 30656 work rows | `orphans` |
| Edge support rate | 213543 of 213543 (rate 1) | 213543 edges | `edgeSupport` |
| Sampled provenance audit | 100 of 100 passed, Wilson 95% [0.9630, 1.0000] | 100 edges, window 1964-2026, seed 20261123 | `provenanceAudit` |
| Known small-graph suites | 7 suites, 55 tests, all passed | 55 tests | `known-graph.json` |

The 810 orphan work rows are a measured non-zero result, and the run records no cause for them. The
known small-graph reports come from the JUnit reports of the G7 build, run
`eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` (`known-graph-source.tsv`). The human decided
this at gate line 80.

**Negative result kept.** Run `eval-graph-correctness.20261124T165139Z.b33b85284b5a` FAILED with
`[UNABLE_TO_INFER_SCHEMA]` on an integrity-violations directory that holds only `_SUCCESS` (gate
line 84). The fix is at commit `90b4771` (gate line 86), and the repair is recorded in
[`docs/agent-runs/phase-16/repair-03.md`](../docs/agent-runs/phase-16/repair-03.md), which is marked
reconstructed.

## 5. Experiment A: Hadoop and Spark baseline

Manifest [`experiments/exp-a-pipeline-baseline/manifest.json`](../experiments/exp-a-pipeline-baseline/manifest.json),
current approval `67fc3eda…` (phase 16 gate line 144, cost bound 5.00 USD). The derived tables are
under [`experiments/exp-a-pipeline-baseline/derived/`](../experiments/exp-a-pipeline-baseline/derived/).

**Method.** The bounded DBLP corpus (snapshot `dblp-2026-11-05`) runs through the 9 Hadoop jobs
J01 to J09, and then through the Spark collaboration pipeline, on EMR 7.0.0 with m5.xlarge
instances. The Spark arm reads the Hadoop arm's J09 export and does not reparse the raw data. Each
attempt is a separate cluster and a separate imported run.

### 5.1 Hadoop arm (A1)

Source: [`derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/)
(`summary.json`, [`hadoop-jobs.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/hadoop-jobs.tsv),
[`steps.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/steps.tsv)).
The raw counters are under `runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/raw/hadoop/reports/`.

| Field | Value |
|---|---|
| Cluster | j-0691913U7LESAC3WADU, 3 instances |
| Jobs | 9 (J01 to J09), step COMPLETED |
| MAP_INPUT_RECORDS | 888611 |
| Exported records | 672529 |
| TOTAL_LAUNCHED_MAPS / TOTAL_LAUNCHED_REDUCES | 187 / 37 |
| NUM_KILLED_MAPS / NUM_KILLED_REDUCES | 6 / 6 |
| REDUCE_SHUFFLE_BYTES | 305711685 |
| hadoop-pipeline-full step wall time | 780 s (784 s summed over all steps) |
| Checks | 41 passed, 2 failed (`hadoop.commit`, and `spark.step-state` for the failed Spark attempt two) |
| Estimated cost | 2.16 USD for the two arms (1.08 per arm), not billed |

![A1 step durations](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/plots/step-durations.svg)

![A1 Hadoop records per job](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/plots/hadoop-records.svg)

### 5.2 Spark arm: four attempts

Sources: each run's `derived/<run>/steps.tsv`, `checks.tsv` and `summary.json`; the phase 16 gate,
sections "Experiment A attempt three" and "attempt four" (lines 124 to 156); and
[phase-15-results.md](../experiments/phase-15-results.md) section 2.1. The run labels are not the
attempt numbers.

| Attempt | Run | Cluster | Result | Step wall | Recorded cause |
|---|---|---|---|---|---|
| one | A2 `...20261121T211814Z.fae3f2d19dde` | j-0691913U7LESAC3WADU | FAILED | 20 s | `IllegalStateException: export manifest lists no author-affiliations table`. The J09 export predates Phase 9 (A2 `steps.tsv`) |
| two | A1 `...20261121T210223Z.f697f3dcc4d4` | j-072942910AZQLB02A2DX | FAILED | 248 s | `[INTERNAL_ERROR] Failure when resolving conflicting references in Join: Join LeftOuter, conflicting attribute window`, on EMR Spark 3.5.0-amzn-0 (A1 `steps.tsv`) |
| three | A3 `...20261128T180612Z.a59ba1fdfbd7` | j-07630492EHUA1TBFQQV0 | FAILED | 258 s | The same analyzer error on the next join. **This cause rests on the gate record** (gate line 137). The sealed `stderr.gz` ends at 18:21:45Z, before the failure, and EMR recorded no FailureDetails (A3 `steps.tsv` failure column `absent`; A3 NOTE 1) |
| four | A4 `...20261128T215155Z.a5c95a68edee` | j-06793071YRG91EJ0CVGA | **COMPLETED**, rc=0 | 952 s | none. FreshJoins fix `9c1424d`; 19 of 19 checks passed (A4 `checks.tsv`) |

A4 is marked `partial` because the importer marks a run without a Hadoop arm as partial (A4
`failures.tsv` COPY row). It is not marked partial because of a failed check.

A4 next to A1. The values come from each run's `summary.json` and `steps.tsv`, as tabulated in
[phase-15-results.md](../experiments/phase-15-results.md) section 2.1:

| Field | Hadoop arm (A1) | Spark arm (A4) |
|---|---|---|
| Main step wall time | 780 s | 952 s |
| Instances at submission | 3 (bound 3) | 3 (bound 4) |
| Jobs / stages / tasks | 9 jobs; 187 maps, 37 reduces | 2411 / 2425 / 13117 |
| Input records | 888611 (MAP_INPUT_RECORDS) | 29352400 (listener sum over job groups; re-reads counted) |
| Output records | 672529 | 4140676 |
| Shuffle | 305711685 B reduce shuffle | read 12518797186 B, write 12205335245 B |
| Estimated cost | 1.08 USD | 1.45 USD |

Graph outputs that A4 itself recorded (`raw/spark/reports/summary.json` of run
`exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee`, field `tables`, window 1964-2026; Spark
pipeline run ID `run:v1:feb722e7…`, `sparkVersion` 3.5.0-amzn-0): 46268 researchers, 105476
coauthor edges, 109129 edge-support rows, 10261 components, 12436 communities, 11194
cross-community edges, 46268 coreness rows and 46268 bridge-metric rows. `integrityViolations` is
`[]` and `identityViolations` is 0. These are the run's own report. G2 did not audit them (section
4).

![A4 Spark shuffle by job group](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/plots/spark-shuffle.svg)

![A4 step durations](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/plots/step-durations.svg)

The A4 job groups (16 rows, from checks to `spark.j9-temporal`) are in
[`spark-groups.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/spark-groups.tsv).
The step-duration plots of the failed attempts are
[A2](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde/plots/step-durations.svg)
and [A3](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7/plots/step-durations.svg).
The A2, A3 and A4 `hadoop-records.svg` files, and the A1, A2 and A3 `spark-shuffle.svg` files, are
placeholders of 251 or 252 bytes that read "no data in raw/", because those runs have no arm of
that kind.

**The two arms are not a speed comparison.** They ran on different clusters on different days
(2026-11-21 and 2026-11-28), and the Spark arm reads the Hadoop arm's output
([phase-15-results.md](../experiments/phase-15-results.md) section 2.1).

## 6. Experiment B: Hadoop burst with 16 reducers and a Spot task group

Manifest [`experiments/exp-b-hadoop-burst/manifest.json`](../experiments/exp-b-hadoop-burst/manifest.json),
approval `7d9e19d7…` (phase 15 gate line 157, cost bound 2.50 USD). The derived tables are under
[`experiments/exp-b-hadoop-burst/derived/`](../experiments/exp-b-hadoop-burst/derived/).

**Method.** The same pinned inputs as A, run with 16 reducers per job. The cluster has managed
scaling 2,3,2,2 and a Spot TASK group. The runner records capacity snapshots (snapshot cadence 60
s, taken at 30 s step polls) and the list-instances pages at steps end and after the run. derive.py
turns them into `capacity-timeline.tsv`, `scale-events.tsv`, `instances.tsv` and `scaling.tsv`.

| Criterion | B1 `...20261123T032448Z.bd4b91da4d47` | B2 `...20261123T144255Z.019d29e6c024` | Source |
|---|---|---|---|
| Steps | COMPLETED, 2746 s | COMPLETED, 1792 s | `steps.tsv` |
| Scale-out | **FAIL** (spot-not-granted) | pass (scale-out via TASK) | `scaling.tsv` line 2 |
| Scale-in | **FAIL** (no-scale-in-within-window) | pass | `scaling.tsv` line 3 |
| Spot interruption | none | none | `scaling.tsv` line 4 |
| Scaling bounds | as approved (peak requested 4, running 3) | as approved (peak requested 4, running 4, bound 4) | `scaling.tsv` line 5 |
| Output parity with A | pass, 672529 records | all 16 rows equal, 672529 records | `summary.json`, `output-parity.tsv` |
| `hadoop.reducers-16` | **FAIL** | **FAIL** | `checks.tsv` |
| Checks | 43 passed, 2 failed | 44 passed, 1 failed | `summary.json` |
| Estimated cost | 1.45 USD | 1.45 USD | `summary.json` |

The B1 cause is recorded in its first NOTE: the account lacked the AWSServiceRoleForEC2Spot
service-linked role. The fix is commit `5d8bbdbf` (phase 15 gate line 146).

B2 scaling latencies (`summary.json` `capacity.scaleOut` and `capacity.scaleIn`):

| Interval | Seconds |
|---|---|
| First step start to the scale-out request row | 197 |
| Request row to the provisioned row | 273 |
| Task instance creation to ready (list-instances) | 171 |
| Latest step end to the released row | 207 |
| Latest step end to the instance end | 163 |

B2 capacity timeline. The TASK group ig-002307428EEM7OUSOWUW has requested 1 at 14:46:57Z and
running 1 from 14:51:30Z through 15:12:57Z. It is back to 0/0 at 15:17:13Z
([`capacity-timeline.tsv`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/capacity-timeline.tsv)
lines 16, 32, 112 and 124;
[`scale-events.tsv`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/scale-events.tsv)
lines 3 to 6).

![B2 capacity timeline](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/plots/capacity-timeline.svg)

![B2 instance lifetimes](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/plots/instance-lifetimes.svg)

![B1 capacity timeline (Spot never granted)](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/plots/capacity-timeline.svg)

Other B plots:
[B1 instance lifetimes](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/plots/instance-lifetimes.svg),
[B1 step durations](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/plots/step-durations.svg),
[B1 Hadoop records](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/plots/hadoop-records.svg),
[B2 step durations](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/plots/step-durations.svg),
[B2 Hadoop records](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/plots/hadoop-records.svg).

**Failed criterion kept.** `hadoop.reducers-16` fails in both B runs: the net launched reducers are
15 or 14 for most jobs. The raw logs cannot say whether the killed attempts were speculative. By
human decision this stays a failed success criterion. It is not relaxed and not rerun
([phase-15-results.md](../experiments/phase-15-results.md) sections 4.5 and 8). The spec gate "at
least one scale-out and one scale-in event" is met by B2 alone.

**B against A is descriptive only.** B differs from A in more than partitioning: the Spot group, a
different cluster, and a jar from a later commit. Each configuration has n=1
([phase-15-results.md](../experiments/phase-15-results.md) section 3, "B versus A").

## 7. G5 performance and elasticity (rerun with the Spark arm)

The latest run is
[`eval-perf-elasticity.20261129T005220Z.1131c9b7266a/raw/`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261129T005220Z.1131c9b7266a/raw/),
at code.commitSha `5d6c099`, with manifest `efea95a3…` (phase 16 gate line 155) and the outcome
`succeeded` (`run-record.json`). Results are in
[`perf-elasticity.tsv`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261129T005220Z.1131c9b7266a/raw/results/perf-elasticity.tsv)
(cited as "tsv line N") and
[`perf-elasticity.json`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261129T005220Z.1131c9b7266a/raw/results/perf-elasticity.json).
The first G5 run, `eval-perf-elasticity.20261124T151506Z.6fae8de3090a`, covered A1, A2, B1 and B2
only. Its approval `a59d82ed…` was revoked when this rerun was approved (gate line 156). Both runs
stay committed.

**Method.** `collect.py` reads only the committed, redacted derived tables of A1 to A4, B1 and B2,
and checks each `raw/SHA256SUMS`. It verifies the five evidence archives by digest only, against
their sidecar files.

| Run | Arm | Step state, wall (s) | Input records/s | Output or exported records/s | tsv lines |
|---|---|---|---|---|---|
| A1 | Hadoop | COMPLETED, 780 | 1139.2449 | 862.2167 | 2, 4, 5 |
| A1 | Spark (attempt two) | FAILED, 248 | not produced | not produced | 3, 6, 7 |
| A2 | Spark (attempt one) | FAILED, 20 | not produced | not produced | 30-32 |
| A3 | Spark (attempt three) | FAILED, 258 | not produced | not produced | 55-57 |
| A4 | Spark (attempt four) | COMPLETED, 952 | 30832.3529 | 4349.4496 | 80-82 |
| B1 | Hadoop | COMPLETED, 2746 | 323.6020 | 244.9122 | 105-107 |
| B2 | Hadoop | COMPLETED, 1792 | 495.8767 | 375.2952 | 126-128 |

The A4 Spark input rate counts records that several jobs read once per job. The basis is stated in
`perf-elasticity.json` line 468.

| Run | Killed maps / reduces | Steps not completed | Failures recorded | Estimated cost (USD, not billed) | tsv lines |
|---|---|---|---|---|---|
| A1 | 6 / 6 | 1 | 5 | 2.16 | 21-25 |
| A2 | 0 / 0 | 1 | 13 | 1.08 | 46-50 |
| A3 | 0 / 0 | 1 | 6 | 1.45 | 71-75 |
| A4 | 0 / 0 | 0 | 3 | 1.45 | 96-100 |
| B1 | 7 / 9 | 0 | 4 | 1.45 | 110-113, 121 |
| B2 | 8 / 10 | 0 | 3 | 1.45 | 131-134, 142 |

The B scaling rows are tsv lines 114-120 (B1) and 135-141 (B2). They match section 6.

**Not available or not measured.** Request latency p50, p95 and p99 is empty for every run, with
the reason "no request-serving load was run: the serving path was never enabled". Recovery time is
empty, with the reason that "no failure-recovery experiment (failure injection) was run" (tsv lines
26-29, 51-54, 76-79, 101-104, 122-125 and 143-146; `perf-elasticity.json` lines 94 and 101).

**Variability** (`perf-elasticity.json` `variability`, lines 849 to 860). No interval is computed.
The completed Hadoop runs differ in configuration. For Spark, the run records "1 of the 4 given runs
with a Spark step completed it; no interval is computed from a single observation".

## 8. G6 agentic factory metrics

The final run is
[`eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/),
at code.commitSha `9565ab2`. Results are in
[`factory-metrics.json`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/results/factory-metrics.json)
and [`factory-items.tsv`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/results/factory-items.tsv),
which has 440 item rows. The counting rules are in
[`counting-rules.json`](../experiments/eval-factory-metrics/counting-rules.json).

**Method.** Deterministic regex counts over the git blobs of `docs/agent-runs/` at commit
`9565ab2`, with prompt files excluded. No model is involved.

| Rule | Value | Status |
|---|---|---|
| R1 first-pass acceptance | 18 of 33 units (0.5455). Without the `orchestrator` unit: 17 of 32 (0.5313, derived in phase-16-results section 7.1) | metric. Phases 01, 04, 05 and 14 have no OWNER line and are excluded from the denominator |
| R2 BLOCKED-ON events | 44 | metric |
| R4 reviewer findings | 151 (1 critical, 41 major, 109 minor) | metric |
| R5 repair iterations | 35 over 17 phases | metric, at `9565ab2` |
| R3 ownership violations caught | 21 | **unconfirmed pattern count**, not a metric (gate line 67) |
| R6 manual interventions | 14 | **unconfirmed pattern count** |
| R7 tests or hooks that prevented an unsafe action | 133 | **unconfirmed pattern count** |
| R8 substantial human rewrite | 1 confirmed (`docs/agent-runs/phase-14/agent-report.md`), plus 5 pattern matches | confirmed item by human decision (gate line 67) |

The per-agent R1 table and the false-positive and false-negative examples for R3, R6, R7 and R8 are
in [phase-16-results.md](../reports/phase-16-results.md) sections 7.1 and 7.2.

Facts that changed after the G6 run, which the counts do not include:

- Commit `063eb5b` added seven reconstructed phase 16 repair records
  (`docs/agent-runs/phase-16/repair-01.md` to `repair-07.md`, each marked "RECONSTRUCTED in Phase
  17"). It also added review and test-report indexes for phases 02, 03, 05, 09, 10, 12, 14 and 15.
  R5's phase 16 count of 0 therefore predates those records.
- R1 counts phase 12 factory-engineer as accepted on the first pass. The phase 12 gate (line 5 and
  lines 83 to 105) records the guard hook change as **not ratified and reverted**. R1 is a
  repair-file proxy and does not see that rejection.

**Negative result kept.** Run `eval-factory-metrics.20261124T151724Z.72f7b877c4f2` FAILED, because
raw output held a local absolute path (gate line 66). It is kept, and the fix is commit `9565ab2`.

## 9. G7 reproducibility

The G7 record is
[`eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/).
Its outcome is **FAILED**, exit 1, frozen at `cfddac4` (`run-record.json`).

| Step | Result | Source |
|---|---|---|
| CLONE | pass, fresh clone at `11874a9` | `results/steps.tsv` |
| REDERIVE A1, A2, B1, B2 | pass, 66 derived files byte-identical | `results/rederive.tsv` |
| DEPLOY | pass: 13 DEPLOYED records, all from approved plans, 0 tfplan mismatches | `results/deploy-check.json` |
| BUILD (`sbt -batch clean check`) | **fail**: 2108 tests in the reports, 1 failure (`DownstreamTimeoutSpec` R-ADV19-TO-SYNC, "1983 was not less than 1500") | `results/build.json`, `results/sbt-clean-check.log` |
| ER-REPLAY | pass, 0 differences | `results/er-replay.json` |
| HADOOP-REPLAY | pass, 51 of 51 record counts equal (42 non-trivial, 9 are 0 = 0) | `results/hadoop-replay.json`, `results/hadoop-replay.tsv` |

The timing test was changed after the freeze, in commit `4d01941`. The gate records `sbt check` with
"3656 reported, 3655 succeeded, 0 failed, 1 canceled" (gate line 97). G7 was not rerun (gate line
80), so the G7 record stays FAILED. A clean-checkout build is a phase 17 gate item. In stage 3
(2026-11-28) the orchestrator ran `sbt -batch clean check` in the WSL clean clone
`~/scholarchain-final` at `e6f66a1`: rc=0, 3662 succeeded, 0 failed, 1 canceled (README, "Stage 3
replays"). That build ran outside G7, so it does not change the G7 record. G7 itself cannot be
re-executed against the current evidence root, because its `deploy-records` input has drifted
(section 13). The earlier attempt `eval-reproducibility.20261124T122548Z.c969f345df61`
FAILED when WSL was killed for low memory (gate line 58).

The REDERIVE step covered the four phase 15 runs. Section 12 records a replay in this work order
that also covers A3 and A4.

## 10. Experiments C to F: not done

No manifest, approval or run exists for C (embedding backlog), D (query load), E (retrieval modes)
or F (failure and recovery). The verifiable facts and the recorded reasons are in
[phase-15-results.md](../experiments/phase-15-results.md) section 5. The application has no SQS
embedding queue. The API service was never enabled (`api_service_enabled = false`,
[`course.tfvars`](../infra/terraform/environments/course/course.tfvars) line 59). Neptune is off in
the course environment (line 92). OpenSearch is not implemented. The F design was not built.
Consequently:

- no query latency (p50, p95, p99), throughput under load, ECS task scaling, Neptune latency,
  DynamoDB throttling or LLM latency was measured;
- no injected failure or recovery time was measured. The failed A and B attempts are recorded
  failures, not injected faults;
- G3 retrieval and G4 answer quality were not evaluated (section 1).

## 11. Uncertainty

- **n=1 everywhere in the cloud.** Exactly one Spark run completed (A4). Each B attempt is a single
  observation of its scaling behaviour, and B has one run with scaling evidence (B2). A has one
  completed Hadoop run (A1). No variance can be estimated, and the G5 run computes no interval
  (section 7).
- **Estimates, not billed cost.** Every cost figure is the run script's estimate: hourly estimate
  x (MAX_WALL_MINUTES + idle timeout / 60) / 60 ([phase-15-results.md](../experiments/phase-15-results.md)
  section 4.4). No billed figure exists in the repository.
- **The Spot task group.** The A4 cluster carries a Spot task group that Spark dynamic allocation
  may or may not have used, so A4 was not strictly at minimum capacity. A4's CloudWatch export
  shows TaskNodesRunning maximum 0.0 over 63 datapoints. That is a cluster-wide 60 s reading, and it
  does not remove the limitation (phase-15-results section 2.1).
- **Unexplained variation.** Locally, Parquet bytes vary from run to run, and the per-job listener
  job counts shift between `j5-paths`, `j6-communities` and `j7-bridges` while the rows stay
  identical. Neither is explained, and A4 does not explain them (manifest limitation 8;
  phase-15-results section 2.1).
- **Attempt three's cause** rests on the human gate record (gate line 137), not on a sealed log
  line (section 5.2).
- **The FreshJoins fix** has one EMR test, A4. Before A4 the only proof was local, on Apache Spark
  3.5.0, at row level (gate line 139).
- **Timing resolution** is about 60 s plus one poll for capacity rows. CloudWatch is exported at a
  60 s period and is capped at 100 metrics per cluster. A1, B1 and B2 hit that cap. The runner
  host's clock synchronization was not recorded for the phase 15 runs. The local G5 rerun records
  `timedatectl` NTPSynchronized `true` (`run-record.json` `clock`).
- **Where intervals exist.** G1 has Wilson and bootstrap intervals (section 3). G2 has a Wilson
  interval on the provenance sample. The integrity and duplicate figures are a census of the
  tables, so no interval applies to them. G6 counts are exact counts over a fixed tree.

## 12. Threats to validity

- **Construct.** G6 uses regex proxies. R1 treats "no repair file names the agent" as first-pass
  acceptance, and it misses the phase 12 hook rejection (section 8). R3, R6 and R7 have known false
  positives and false negatives.
- **Internal.** In B, partitioning is confounded with the Spot group, the cluster and the commit.
  In A, the arms ran on different clusters and days. B1, A2 and A3 were imported against
  superseded approvals through the note path, so some of their checks fail by design
  ([phase-15-results.md](../experiments/phase-15-results.md) section 6).
- **External.** Everything runs on one bounded corpus (snapshot `dblp-2026-11-05`; 888611 Hadoop
  input records) and one instance type (m5.xlarge on EMR 7.0.0). The results say nothing about the
  full DBLP dump or about other cluster shapes.
- **Label independence.** The er-v2 gold-set figures are optimistic (section 3). The benchmark
  answers for G3 and G4 are marked `NEEDS_INDEPENDENT_HUMAN_REVIEW` and cover a fixture only
  ([phase-16-results.md](../reports/phase-16-results.md) section 4).
- **G2 scope.** G2 audits the Phase 6 local Spark output, not A4. The A4 table counts in section 5.2
  are the run's self-report.
- **Evidence handling.** The A raw step logs keep private VPC addresses and internal host names,
  which the human accepted. On DrvFs, raw/ file modes are not enforced, so integrity rests on
  `SHA256SUMS` and git (phase-15-results section 4.3).
- **Stale records.** [phase-16-results.md](../reports/phase-16-results.md) sections 13 and 14 say
  "no successful EMR Spark run exists". That was true at commit `e0d2f26` and is superseded by A4.
  Its section 6 describes the first G5 run, which predates A3 and A4.

## 13. Replays done for this file

All of these were run in WSL Ubuntu on 2026-11-29 against the working tree at HEAD `063eb5b`. They
were local and AWS-free. The scripts are in the documentation-engineer scratchpad, outside the
repository, and nothing under `experiments/**` was written.

| Command (summary) | Observed result |
|---|---|
| `sha256sum -c --quiet SHA256SUMS` in each of the 15 committed `raw/` directories | all OK (entries: G1 12; G6 8 and 8; G2 9 and 10; G5 8 and 8; G7 11 and 255; A1 72, A2 47, A3 35, A4 80; B1 56, B2 54) |
| `bash experiments/_contract/validate-experiment-manifest.sh --checksum` on all 9 manifests | eval-er-gold `2bfe06d6…`, eval-graph-correctness `1e649dd5…`, eval-perf-elasticity `efea95a3…`, eval-factory-metrics `48cf21aa…`, eval-reproducibility `262b3be1…`, exp-a `67fc3eda…`, exp-b `7d9e19d7…`, eval-retrieval `6c0def24…` (pending), eval-answer-quality `e04da5ae…` (pending). Each approved one equals the latest gate approval |
| `jq` over each `raw/run-record.json` | outcomes and code.commitSha as in section 1 |
| `python3 -I experiments/eval-perf-elasticity/tools/collect.py --repo . --run A1=… … --run B2=…` (no `--archive`; output to the scratchpad) | `OK runs=6 archives=0`. The tsv is byte-identical to the committed G5 rerun. The JSON is identical apart from the `archives` block, which is empty without the evidence root |
| `python3 -I experiments/<exp>/tools/derive.py --run-dir experiments/<exp>/runs/<runId>` for A1, A2, A3, A4, B1 and B2, in a throwaway clone of HEAD | exit 0 for all six. `git status` of each derived directory was empty: 14 + 14 + 14 + 14 + 19 + 19 = 94 files byte-identical |
| `bash experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16` (dry run) | KIND, VALIDATE-MANIFEST (sha256 `efea95a3…`), LIMITS, BIND-TOOLS and CLOCK passed. VERIFY-INPUTS refused with code 2, because `SCHOLARCHAIN_EVIDENCE_ROOT` is not set in this environment (the archives are outside the repository). `DONE status=REFUSED run_id=none exit=2`. A dry run needs the evidence root. With the evidence root set and at a compatible commit it passed in stage 3 (section 13.1) |

Not replayed here: the full `run.sh --execute` of any group except G5 (README, Exercise 2), and
every cloud command. `sbt -batch clean check` was replayed by the orchestrator in stage 3 (below).

### 13.1 Replaying an evaluation: at the manifest's pinned commit, not at HEAD

By the human's decision of 2026-11-28, an evaluation is replayed at its manifest's pinned commit,
not at HEAD, and the manifests are not re-pinned. The reason is stage 30 of
`experiments/_contract/validate-experiment-manifest.sh --check-repo`, which `run.sh` calls: it
refuses when HEAD differs from the manifest's `code.commitSha` outside `experiments/**`,
`docs/agent-runs/**` and `releases/**`, and on any change under `experiments/_contract/**` (the
validator header, lines 34-36). The phase 17 documentation commit `e6f66a1` touches `README.md`,
`docs/**` and `reports/**`, so at HEAD every phase 16 dry run is refused with code 30.

Procedure: in a throwaway clone, take the **last compatible commit**, the latest commit `C` after
the pin for which `git diff --no-renames --name-only <pin> C` lists nothing outside the three
allowed trees and nothing under `experiments/_contract/`; check it out; then run
`SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16`.
The loop that computes `C` is in the README, Exercise 2. documentation-engineer replayed it with
git only on 2026-11-28 in the main checkout at `e6f66a1`.

| Group | Manifest | Pin | Last compatible commit | Stage 3 dry run (orchestrator, 2026-11-28) |
|---|---|---|---|---|
| G1 | `eval-er-gold` | `11874a9` | `fc441b4` | at `fc441b4`: `DONE status=PASSED run_id=none exit=0` |
| G2 | `eval-graph-correctness` | `90b4771` | `fc441b4` | at `fc441b4`: `DONE status=PASSED run_id=none exit=0` |
| G6 | `eval-factory-metrics` | `9565ab2` | `fc441b4` | at `fc441b4`: `DONE status=PASSED run_id=none exit=0` |
| G5 | `eval-perf-elasticity` | `5d6c099` | `063eb5b` | at `e3f7337` (also compatible): `DONE status=PASSED` |
| G7 | `eval-reproducibility` | `11874a9` | `fc441b4` | at `fc441b4`, with `datasets/downloads` linked in: **REFUSED at VERIFY-INPUTS, code 2** (input drift, below) |
| G3, G4 | `eval-retrieval`, `eval-answer-quality` | `aab4832` | `d0b570f` | REFUSED at KIND, code 2, by design (kind `not-evaluated`) |
| all | any | n/a | HEAD `e6f66a1` | REFUSED, code 30 |

**G7 input drift.** The only VERIFY-INPUTS error was
`deploy-records: tree evidence:deploy/course has sha256 2b950d9a9c73cfc994caed348c1d939a0681f57d7e636b2d26b7e75c845ff689, pinned 418396dfb250c7895ec0960831d3db81f4d6a11b5ff2160d3dceaf78ecf141d4`.
The live `deploy/course` tree has grown to 25 deploy records since the pin; G7 checked 23
(section 9). The drift is in the input, not in the result: the frozen G7 `raw/SHA256SUMS` still
verifies (the table above). A G7 replay also needs `datasets/downloads/`, which git ignores and a
clone lacks; without it the dataset inputs are unavailable too.
