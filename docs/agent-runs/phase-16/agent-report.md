# Phase 16: agent reports

The agents' final reports for Phase 16, verbatim, in the order they completed. The orchestrator assembled this file on the human's explicit instruction (decided on 2026-11-24, given to the orchestrator on 2026-11-27). Every report is copied unchanged from the final report message (SubagentHandback) in the Phase 16 subagent transcripts, from sessions e7e6b488 (from 2026-11-23T23:57Z) and 0e19cd6f. Nothing was summarised, reworded or inferred. Headings and the index are the only text the orchestrator added; each heading quotes the report's own WORK ORDER line.

An agent that was continued with a follow-up message returned one report per work order, so the same agent can appear several times. Reports with status BLOCKED-ON or FAILED are included, because each was that work order's final report at the time; the human's decisions that followed are in `human-gate.md`.

Not copied here: the code-reviewer reports for WO-16-RV1 and WO-16-RV2, which `review-report.md` already records verbatim. The WO-16-RV2 repair check is not in `review-report.md`, so it is included below.

Agent runs that ended without a report (from the session's task notifications, quoted):

- 2026-11-24 21:14:03Z, test-engineer (WO-16-T2): "Agent stalled: no progress for 600s (stream watchdog did not recover)". The orchestrator resumed it with a follow-up message.
- 2026-11-24 22:21:34Z, test-engineer (WO-16-T2): "Agent terminated early due to an API error: API Error: Can't reach the API server — check your internet or DNS (ENOTFOUND) (error type server_error)". The orchestrator resumed it again; its WO-16-T2 report is item 26 below.

## Index

| # | Completed (UTC) | Agent | Status | Work order |
|---|---|---|---|---|
| 1 | 2026-11-24 00:26:44Z | spark-engineer | FAILED | WO-16-S1 |
| 2 | 2026-11-24 04:18:39Z | experiment-engineer | BLOCKED-ON | WO-16-P0 Phase 16 evaluation suite, PLAN ONLY |
| 3 | 2026-11-24 04:31:31Z | factory-engineer | COMPLETE | WO-16-F1 (L01) - section 6 executor row for scripts/run-local-pipeline.sh and analysis of the local Spark r... |
| 4 | 2026-11-24 12:08:06Z | experiment-engineer | COMPLETE | WO-16-E1 (Phase 16 evaluation suite, stage 1: tooling, contract amendment, pending manifests; no runs, no AWS) |
| 5 | 2026-11-24 12:12:41Z | experiment-engineer | COMPLETE | WO-16-E1 stage 2 (set code.commitSha to C1, validate, print checksums; no runs, no commit) |
| 6 | 2026-11-24 12:43:10Z | experiment-engineer | FAILED | WO-16-E1 stage 3 (run G7 eval-reproducibility only; no AWS; cost bound 0.00) |
| 7 | 2026-11-24 14:44:24Z | factory-engineer | BLOCKED-ON | WO-16-F2 (phase 16): section 6 executor rows and settings.json ask rules for scripts/run-embedding-ingestio... |
| 8 | 2026-11-24 14:46:29Z | build-engineer | COMPLETE | WO-16-B1 (phase 16). Force LF on experiments/**/raw/** and every SHA256SUMS with one .gitattributes rule bl... |
| 9 | 2026-11-24 14:50:11Z | experiment-engineer | BLOCKED-ON | WO-16-E2 (phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics through experime... |
| 10 | 2026-11-24 14:53:29Z | factory-engineer | COMPLETE | WO-16-F2 (phase 16), unblocked by human answers of 2026-11-24: run-embedding-ingestion.sh human/deny; wsl-s... |
| 11 | 2026-11-24 15:02:04Z | experiment-engineer | BLOCKED-ON | WO-16-E2 (reissued, phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics throug... |
| 12 | 2026-11-24 15:06:06Z | experiment-engineer | BLOCKED-ON | WO-16-E3 (phase 16): re-pin code.commitSha to 11874a9 in the five evaluation manifests and re-validate them... |
| 13 | 2026-11-24 15:08:55Z | experiment-engineer | COMPLETE | WO-16-E3b (phase 16): update the approval block in the five re-pinned manifests to the 2026-11-24 approval;... |
| 14 | 2026-11-24 15:13:23Z | experiment-engineer | BLOCKED-ON | WO-16-E2 (reissued, HEAD 9ed157d): G1, then G5, then G6, each via experiments/_eval/run.sh --phase 16 --exe... |
| 15 | 2026-11-24 15:15:59Z | experiment-engineer | COMPLETE | WO-16-E2, G5 only (eval-perf-elasticity) at HEAD 4cbb555 |
| 16 | 2026-11-24 15:20:17Z | experiment-engineer | FAILED | WO-16-E2, G6 only (eval-factory-metrics) at HEAD 825e7a0 |
| 17 | 2026-11-24 15:32:00Z | experiment-engineer | COMPLETE | WO-16-E4 (phase 16): mask local root paths in count.py excerpts, with a test that fails without the fix; no... |
| 18 | 2026-11-24 15:35:40Z | experiment-engineer | COMPLETE | WO-16-E4b (phase 16): re-pin the G6 manifest to fix commit 9565ab2 and set its approval checksum; no run |
| 19 | 2026-11-24 15:42:27Z | experiment-engineer | COMPLETE | G6 rerun (eval-factory-metrics, --phase 16 --execute) at HEAD 9a6ea73, plus the final per-rule section |
| 20 | 2026-11-24 16:37:27Z | experiment-engineer | FAILED | WO-16-E5 (phase 16): G7 eval-reproducibility, --phase 16 --execute, at HEAD 28a451e |
| 21 | 2026-11-24 16:54:09Z | experiment-engineer | FAILED | WO-16-E6 (phase 16): G2 eval-graph-correctness, --phase 16 --execute, at HEAD 677004f |
| 22 | 2026-11-24 16:55:40Z | test-engineer | COMPLETE | WO-16-T1 (phase 16): read-only diagnosis of DownstreamTimeoutSpec R-ADV19-TO-SYNC (G7 run eval-reproducibil... |
| 23 | 2026-11-24 18:21:41Z | experiment-engineer | COMPLETE | WO-16-E7 (phase 16): GraphAudit treats an empty integrity-violations table as zero, with a test that fails... |
| 24 | 2026-11-24 18:28:44Z | experiment-engineer | COMPLETE | WO-16-E7b (phase 16): re-pin the G2 manifest to fix commit 90b4771 and set its approval checksum; no run |
| 25 | 2026-11-24 18:39:55Z | experiment-engineer | COMPLETE | G2 rerun (eval-graph-correctness, --phase 16 --execute) at HEAD defcbf7 |
| 26 | 2026-11-24 22:37:53Z | test-engineer | COMPLETE | WO-16-T2 (phase 16): gate-based rewrite of DownstreamTimeoutSpec R-ADV19-TO-SYNC and the siblings at :70 (T... |
| 27 | 2026-11-24 22:40:05Z | infra-engineer | COMPLETE | WO-16-I1 (phase 16). Two documentation fixes in scripts/**, no behaviour change. |
| 28 | 2026-11-24 23:01:52Z | documentation-engineer | COMPLETE | WO-16-D1 (phase 16): write the phase 16 evaluation report from the frozen raw outputs, with the work order'... |
| 29 | 2026-11-24 23:18:33Z | documentation-engineer | COMPLETE | WO-16-D1 repair: fix reports/phase-16-results.md for code-reviewer WO-16-RV2 findings 1-7 |
| 30 | 2026-11-24 23:24:34Z | code-reviewer | COMPLETE, VERDICT REQUEST_CHANGES | WO-16-RV2 repair check (verify the fixes for the RV2 findings; not a new full review) |
| 31 | 2026-11-24 23:26:11Z | documentation-engineer | COMPLETE | WO-16-D1 final repair: cite gate line 100 for the file-mode decision; add the phase-16 agent-report.md open... |

---

## 1. spark-engineer, WO-16-S1

Completed 2026-11-24 00:26:44Z. Status as reported: FAILED. Verbatim:

WO-16-S1: the Experiment A Spark failure does not reproduce on Apache Spark 3.5.0. I also had to stop early: drive C: filled up during the 3.5.6 comparison run, with 190 MB free out of 460 GB. I changed no repository files.

**1. Spark version used locally until now: 3.5.6 everywhere.**
- Build: `project/Versions.scala` pins `val spark = "3.5.6"`. The only commit that sets it is 71496f2 (Phase 2, 2026-10-25), and `build.sbt` uses it for `sparkSqlProvided`.
- Local job runs: every `run-stderr.txt` and `attempt*-stderr.txt` in these directories logs "Running Spark version 3.5.6", and every `classpath.txt` there holds `spark-sql_2.12/3.5.6`:
  - spark-a-20261108T224806Z
  - spark-b-20261109T001026Z
  - spark-c-20261109T024139Z
  - spark-exp-a-job1-20261121T224330Z (logged at 26/11/21 17:02:24)
- Test runs: `spark-exp-a-job1-20261121T224330Z/spark-test.log` logs "Running Spark version 3.5.6" (26/11/21 16:53:02) and "Tests: succeeded 149, failed 0".
- EMR ran something else: its stderr line 4 says "Running Spark version 3.5.0-amzn-0".

**2. Reproduction attempt. Result: no reproduction on Apache 3.5.0.**
- Facts I confirmed:
  - The stderr at line 10278 shows `[INTERNAL_ERROR] Failure when resolving conflicting references in Join: 'Join LeftOuter` ... `Conflicting attributes: "window".` It is thrown from `Dataset.join` at `CollaborationStatsJob.scala:96`, the `.join(endpoints, ..., "left")`.
  - The EMR step ran code version git-5ef17aec9498. `git diff 5ef17aec9498 HEAD` is empty for modules/spark, modules/core, project and build.sbt, so HEAD (7e0cdb7) is the same code.
- Inputs match all three pinned digests. I recomputed them with a read-only copy of the `sc_collect_tree` algorithm:
  - hadoop-export 23647dde…667f (561 files)
  - er-decisions 31f0e6a1…aac (6 files)
  - path-benchmarks 50c1703e…6e97 (1 file)
- Run directory: `/home/salwamajeed4/scholarchain-runs/local/spark-wo16s1-20261124T000027Z` (new). It holds:
  - `src-head`: a git archive of HEAD
  - `run.sh`
  - `cp350`: a scratch sbt project that resolved spark-sql_2.12:3.5.0 plus upickle 4.1.0, config 1.4.3 and scalatest 3.2.19; no build files were edited
  - `classpath-350-head.txt` and `classpath-356.txt`
- Run r1-head-spark350:
  - Log line: "Running Spark version 3.5.0".
  - Result: rc=0, 679 s (2026-11-24T00:04:11Z to 00:15:30Z), 0 "Exception" lines. All jobs 1 to 11 and the writes finished.
  - Output: `r1-head-spark350/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-9bcc30b83c21cdbab6e2235a469256dca6612b5a12124cfab43311714c5a5fc2`
- Run r2-head-spark356 (same nonce and code version): it died when C: filled. I did not observe any result.
- Differences from EMR:
  - local[2] instead of YARN with dynamic allocation
  - a local checkpoint directory instead of HDFS
  - a 2g heap
  - same config file (`spark-emr-exp-a.conf`) and same arguments

**Diagnosis (not proven): the failure looks specific to Amazon's 3.5.0-amzn-0 fork, not to the 3.5.0 analyzer.**
- `DeduplicateRelations.scala` is identical in Apache 3.5.0 and 3.5.6.
- The EMR log applies `org.apache.spark.sql.execution.adaptive.PullUpUnion`. That class is in neither the Apache 3.5.0 nor the 3.5.6 spark-sql sources, so EMR runs code Apache does not have.
- Why the join conflicts at all: the `window` attribute (#597 in the EMR plan) comes from the `Windows.frame` frame. It is carried into several separately checkpointed frames, which keep their attribute IDs. So the job 3 byWork checkpoint and the job 2 edges checkpoint share it, and the join relies on the analyzer's right-side dedup. Apache 3.5.0 handles that; EMR's runtime did not, for the Aggregate-over-Union right side.

**3 to 6. Not done.** The human's instruction makes the fix, the plan test and the end-to-end run conditional on reproduction, and it did not reproduce.
- A plan-analysis test would not fail under either Apache 3.5.0 or 3.5.6, so it would not guard this failure.
- I did not run `sbt check`. Only `sparkAnalytics/Test/compile` ran, in the snapshot, rc=0. No comparison digests were produced, because the digest tool and the conflict probe were written but never run.

**Disk full.** C: has 190 MB free of 460 GB, and WSL now fails with "execvpe(bash) failed: I/O error". This can block Phase 16 on the same machine.
- My two runs wrote into the WSL virtual disk on C:. The earlier comparable output was 3.5 GB plus checkpoints, so each run was likely several GB.
- I deleted nothing. Deleting inside WSL would not shrink its virtual disk file anyway, so the human has to free space on C:.

Decision needed to continue, one of:
- (a) Allow a local repro on Amazon's own Spark runtime, from the public image `public.ecr.aws/emr-on-eks/spark/emr-7.0.0`. Pulling it is a fetch from AWS, which this work order forbids.
- (b) Run a bounded EMR diagnostic through deploy-engineer.
- (c) Accept a defensive fix proven only to leave Apache 3.5.0 and 3.5.6 results unchanged, not to fix EMR. It would give the right side of that join fresh attribute IDs, for example `F.col(Windows.Label).as(Windows.Label)` in both `endpoints` selects, or apply that re-aliasing after every checkpoint.

Making `sbt check` run on 3.5.0 would not catch this either, because the failing runtime is the EMR fork, not Apache 3.5.0.

```text
STATUS: FAILED
OWNER: spark-engineer
WORK ORDER: WO-16-S1
FILES CREATED: none in the repository. Outside it: /home/salwamajeed4/scholarchain-runs/local/spark-wo16s1-20261124T000027Z/** (new directory); scratch C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\e7e6b488-c5a1-41fb-b69c-6700be178c3f\scratchpad\tools\treedigest.sh
FILES MODIFIED: none (git status of modules/spark, modules/core, project, build.sbt is empty)
COMMANDS RUN: zcat/grep of the EMR stderr and controller logs (read only, via WSL); git diff 5ef17aec9498 HEAD; tree digest recomputation of all three inputs; sbt sparkAnalytics/Test/compile and export Test/fullClasspath in the HEAD snapshot (rc=0); scratch sbt export Runtime/fullClasspath for spark-sql 3.5.0 (rc=0); curl of the Apache catalyst and sql 3.5.0 and 3.5.6 source jars from Maven Central, then diff; run.sh r1-head-spark350 (rc=0, 679 s); run.sh r2-head-spark356 (died with disk full, no observed result)
TEST RESULTS: no tests run; sparkAnalytics Test/compile succeeded in the snapshot; sbt check not run
VALIDATION RESULTS: input digests match the pins; HEAD is the same code as EMR git-5ef17aec9498; the INTERNAL_ERROR does NOT reproduce on Apache Spark 3.5.0 (rc=0, end to end); the 3.5.6 comparison was not completed
ASSUMPTIONS: the root cause is in Amazon's 3.5.0-amzn-0 fork (evidence: the EMR-only rule PullUpUnion, and an identical DeduplicateRelations in Apache 3.5.0 and 3.5.6)
RISKS: C: is full (190 MB free) and WSL cannot start bash, which can block Phase 16; a fix that cannot be shown to work on EMR may not resolve the Experiment A failure
MANUAL ACTION REQUIRED: the human frees space on C: (the WSL virtual disk grew from this work order's runs; nothing was deleted); the human chooses option (a), (b) or (c)
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: r1-head-spark350/timing.txt shows rc=0 on "Running Spark version 3.5.0"; the EMR stderr shows 3.5.0-amzn-0 and PullUpUnion; df shows C: 460G total with 190M free
NEXT GATE: the human decides on option (a), (b) or (c); after that, fix, known-graph and plan test, digest comparison, and sbt check
```

---


## 2. experiment-engineer, WO-16-P0 Phase 16 evaluation suite, PLAN ONLY

Completed 2026-11-24 04:18:39Z. Status as reported: BLOCKED-ON. Verbatim:

## WO-16-P0: Phase 16 evaluation suite plan (plan only, nothing written)

**Running cannot start as specified.** `scripts/run-experiment.sh` makes AWS calls for every kind: sts, iam, ecs and s3 list in VERIFY-ENVIRONMENT and RESOLVE-OUTPUTS, CloudWatch in COLLECT-METRICS, and an S3 upload in SEAL. It also needs `load-tests/drivers/evaluation.sh`, which does not exist. The run-record v1 schema requires `region`, a 12-digit `account.id` and `awsCli`. So no evaluation can go through the approved runner under "no AWS call of any kind". Decision D1 below resolves this.

### Plan (all local, in WSL; scratch root `$HOME/scholarchain-scratch/phase-16/`)

| # | Evidence that exists now | What is computed, and with what tool | Proposed manifest | Gaps |
|---|---|---|---|---|
| 1 ER | Gold set: `docs/agent-runs/phase-05/gold/gold-review-labels.csv` (220 pairs: same 105, different 107, unsure 8; sha256 13cb9ab2…), sampler `er-review-queue-v1`, seed 20261107. System decisions: `docs/agent-runs/phase-05/gold-system/gold-review-system-decisions.csv` (4196b06d…). **er-v1**: `~/scholarchain-runs/local/er-a3-20261107T224327Z/decisions-run` (run 77a47b12…, tree 49178d0f…) plus adjudication run dd1cd66d at `er-repair-20261108T212608Z/decisions-run` (tree 8e709e0a…). **er-v2**: `er-exp-a-20261121T223026Z/decisions-run` (run c777d56a…, tree 0146b323…). Reference: `docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json` (d96bb4d7…, P 0.888 R 0.829 F1 0.857). | Precision, recall, F1, confusion matrix, coverage, unresolved rate (gold and population), and the same by match path (exact-id, deterministic-bibliographic, probabilistic), with Wilson 95% intervals and a seeded bootstrap for F1. **New code needed**, `experiments/eval-er-gold/tools/evaluate.py` (stdlib only). `EvaluateGoldSet` refuses er-v2 pairs ("decided under another policy"). The new script must reproduce the er-v1 reference exactly, otherwise the run fails. | `eval-er-gold`, judge human-labels, 0 calls | The "Phase 6 gold set" is in phase-05. The labels are biased for er-v2, because the guard was derived from them (Phase 11 human decision). No fresh er-v2 gold sample. LLM path not measured (fake-abstain-all). Coverage of gold pairs in the er-v2 decisions is not yet known. |
| 2 Graph | Phase 6 Spark run be631441 at `~/scholarchain-runs/local/spark-c-20261109T024139Z/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-be631441…/` (358 MB, 968 files, tree c33058a9…). Upstream: Hadoop 77cece… (`local/run-v1-77cece…`) and ER dd1cd66d. Known small graph: `modules/spark/src/test/scala/scholarchain/spark/{KnownGraph,GraphFixtures}.scala`, tested by KnownGraphSpec 13, ComponentsSpec 5, PathsSpec 10, CommunitiesSpec 8 (bridges), CorenessSpec 7, TemporalSpec 4, ConnectedLabelsSpec 5; plus `tests/spark-fixtures`. | Referential integrity, duplicate-key rate per table, orphan rate (researchers and works without authored rows, edges without support), edge support rate (support rows equal the joint count, both endpoints authored), seeded provenance audit (n=100 edges traced to J09 source records), with a Wilson interval. Known-graph results come from the Group 7 clone's test XML. **New code needed**, `experiments/eval-graph-correctness/tools/GraphAudit.java`: a single-file program on the Spark 3.5.6 local classpath, reading Parquet only. No pyarrow or pandas in WSL. | `eval-graph-correctness`, deterministic | The output is Parquet only. The Phase 6 graph predates the Phase 11 identity over-merge fix (spark-identity-cluster-v1). The Spark self-checks report 0, but they are not independent. The known-graph specs were written by spark-engineer. |
| 3 Retrieval | NOT EVALUATED. Versioned files: `modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-questions-v1.json` (45 questions, 9967915c…), `benchmark-expected-v1.json` (45, 37 answer and 8 abstain, edc3e224…, reviewStatus NEEDS_INDEPENDENT_HUMAN_REVIEW), `modules/rag/src/main/resources/scholarchain/rag/retrieval-smoke-cases-v1.json` (9 cases, run 9f597a61, 959ecc84…). | Nothing is computed. The reason is recorded: `course.tfvars:59 api_service_enabled = false`, never true in git history (0 commits), and all 13 DEPLOYED runs show `api_service=none`. | Optional `eval-serving-inventory` (deterministic digests) | No graded labels, so no nDCG. No vector or fused relevance labels over a deployed index. No graph-only, vector-only or fused run. |
| 4 Answers | NOT EVALUATED. Same benchmark files; prompts are `prompts/answer-synthesis-prompt-v1.txt` and `query-planner-prompt-v1.txt`. | Nothing. | (same as 3) | No answers were generated, no judge prompt exists, and no human rubric file exists. |
| 5 Perf | A1 and A2, B1 and B2: `experiments/exp-{a,b}*/derived/<run>/{summary.json,steps.tsv,hadoop-jobs.tsv,failures.tsv,scaling.tsv,scale-events.tsv,cloudwatch.tsv}`. Archives in `~/scholarchain-evidence/archive/course/*.tar.gz`; all 3 checked OK by `sha256sum -c`. | Throughput in records per second per step and job; errors (failures, killed tasks, failed steps); scaling delay 273 s from request to provisioned (plus 197 and 171 s); scale-in 207 and 163 s; estimated cost A 2.16 and B2 1.45. p50, p95 and p99 are not available. Recovery time is not measured. **New code needed**, `experiments/eval-perf-elasticity/tools/collect.py`. | `eval-perf-elasticity`, deterministic | n=1 per configuration, so no intervals. Costs are estimates, not billed cost. A's Spark arm failed, so there are no Spark performance numbers. |
| 6 Factory | `docs/agent-runs/phase-00..15/**` (147 tracked files). Deploy gate outcomes come from `~/scholarchain-evidence/deploy/course/*/run.log`. | The counting rules below. **New code needed**, `experiments/eval-factory-metrics/tools/count.py`. It reads files at `code.commitSha` and writes one TSV row per event with file and line. | `eval-factory-metrics`, deterministic | phase-15 has no prompt.md, agent-report.md or commit.txt. phase-14 has no review or test report, and repair-01..04 are absent. Hooks keep no log. Severity formats vary. |
| 7 Repro | Repo at the manifest commit. A's inputs in `datasets/downloads` (1.1 GB, pinned in `experiments/exp-a-pipeline-baseline/expected-inputs.tsv`). Deploy records in `~/scholarchain-evidence/deploy/course/` (23 runs: 13 DEPLOYED, 4 FAILED, 6 REFUSED; all 13 DEPLOYED have sha256(plan.tfplan) equal to the logged plan_sha256). Derive scripts: `experiments/exp-{a,b}*/tools/derive.py`. | The commands below. **New code needed**, `experiments/eval-reproducibility/tools/` (driver and comparison script) plus a replay conf. | `eval-reproducibility`, deterministic | **`releases/` holds only `.gitkeep`**: no release records exist, so the deploy evidence is outside the repo. `run-local-pipeline.sh` is not in the section 6 executor table. |

All manifests use kind `evaluation`, the only fitting allowed kind. Every limit is 0, `costBoundUsd` and `costEstimateUsd` are "0.00", `callsPerItem` is 0, and there are no LLM judges, so law 3 holds. Each manifest needs one human line in a new `docs/agent-runs/phase-16/human-gate.md` (the directory does not exist yet): `EXPERIMENT-APPROVED experiment_id=<id> manifest_sha256=<…> approver=<handle> approved_on=<date> cost_bound_usd=0.00`. Inputs outside the repo are pinned by tree digest in `experiments/<id>/expected-inputs.tsv`, following the A precedent.

### Disk (measured now)
- C: 460G total, 426G used, **34G free (93%)**. WSL /: 1007G total, 25G used, 932G free (virtual).
- **The WSL disk is a VHDX file on C:.** WSL growth uses up C:, and deleting files inside WSL does not give the space back without compacting the VHDX, which is a human action.

Estimated need per run:

| Run | Scratch location | Estimated disk |
|---|---|---|
| G1 | `…/phase-16/er` | <50 MB |
| G2 | `…/phase-16/graph` (Spark local dir) | ~1 GB |
| G5 and G6 | none | <10 MB |
| G7 clone and build | `…/phase-16/clone` | ~1.5–2 GB |
| G7 Hadoop replay | `…/phase-16/hadoop-replay` | ~0.3 GB (Phase 4 was 165 MB) |
| G7 ER replay | `…/phase-16/er-replay` | ~0.1 GB |
| Optional Spark replay | `…/phase-16/spark-replay` | ~6 GB (the earlier run used 3.5 GB output plus 2.3 GB checkpoints) |

- Peak is about 3 GB without the Spark replay. Raw evidence kept in the repo is a few MB.
- Before each run I run `df` on C: and on WSL /. After each verified run I delete that run's scratch directory.
- Older scratch that is not mine and that I will not delete: `local/spark-exp-a-job1-20261121T224330Z/checkpoints` (2.3G) and `local/spark-c-…/attempt2-partial` (357M).

### Supporting detail

**Group 1 method.** The positive class is `same`, and a merge means ACCEPTED. UNRESOLVED and CONFLICT count as not merged, and I also report a decided-only view. `unsure` labels are excluded from P/R but counted. Gold pairs are joined by the unordered pair of mention IDs (sourceId, targetId) to the decision records. Population unresolved rate (mention kind): er-v1 167470/368495, er-v2 176716/368495. For comparison only, the Phase 11 er-v2 what-if (biased) gave P 98.9% and R 82.9%.

**Group 6 counting rules.** Read at `code.commitSha`. `*.diff`, `*.patch` and the gold CSVs are excluded.
1. **First-pass acceptance by agent.** A work order is one agent's first report in a phase (`agent-report*.md`, OWNER line). It passed first time if its STATUS is COMPLETE and no `repair-*.md` in that phase assigns a fix to that agent. Rate = first-pass / work orders.
2. **BLOCKED-ON events.** Report blocks with `STATUS: BLOCKED-ON`, deduplicated by (phase, OWNER, WORK ORDER, BLOCKED-ON OWNER) so quoted copies count once. Reported by blocked-on owner.
3. **Ownership violations caught.** Recorded hook refusals (`BLOCKED by guard-…` with codes OWNERSHIP-*, RAW-IMMUTABLE, SCRIPT-EXECUTOR, SCRIPT-HUMAN-ONLY) in records outside hook source quotes, plus reviewer findings that cite ownership. Distinct by (file, line).
4. **Reviewer findings.** Unique (phase, finding ID) in `review-report*.md` and `repair-*.md`, by severity tag `[critical|major|minor]` or a severity column. A finding with no tag counts as "unrated". A raw grep finds 1 critical, 61 major and 142 minor tags before deduplication.
5. **Repair iterations per phase.** The number of `repair-NN*.md` files per phase, with numbering gaps reported.
6. **Manual interventions.** Each bullet in a `human-gate*.md` section that names a manual action by the human (edit, rerun, console or CLI action, file copy). Each is listed with file and line for the human to confirm.
7. **Unsafe action prevented.** Recorded hook blocks, validator or deploy refusals (`DONE status=REFUSED`: 6 in deploy evidence), and tests reported as catching a defect before merge.
8. **Substantial human rewrite.** Explicit human-gate statements that the human rewrote or replaced an agent artifact. Listed for human confirmation. No LLM judging is used anywhere.

**Group 7 commands** (WSL, `S=$HOME/scholarchain-scratch/phase-16`):
1. `git clone --no-local /mnt/c/Users/majee/scholarchain-cloud $S/clone && git -C $S/clone checkout <code.commitSha>`.
2. `cd $S/clone && sbt -batch clean check`. Log gzipped to raw, test XML archived. Expected 35–60 min; recorded runs took 35:25 and 42:44.
3. Hadoop replay: `bash scripts/run-local-pipeline.sh --config experiments/eval-reproducibility/replay-a-hadoop.conf`. Inputs are A's pinned slices, read-only; `LOCAL_OUTPUT_ROOT=$S/hadoop-replay`. About 5 min (Phase 4 took about 272 s). Per-table record counts and job counters are compared with A1's `hadoop-outputs.tsv` (16 rows, 672529 records) and `hadoop-jobs.tsv`. Hadoop and ER main code is unchanged between A's arm commit 2fc031ab and HEAD; only `spark-emr-exp-a.conf` differs.
4. ER replay: `ResolveCandidates` on the replay's J06 output (about 90 s). Outcome counts compared with er-exp-a `summary.json`.
5. Optional Spark replay: about 12 min and 6 GB. There is no EMR Spark output to compare against, only the earlier local run.
6. Deploy check, with no new deploy: for each DEPLOYED run, sha256(plan.tfplan) must equal the logged plan_sha256, a PLAN-APPROVED line must exist in the phase-14 or phase-15 gate, and git_sha must match.
7. Regeneration: in the clone, run `python3 -I experiments/<exp>/tools/derive.py --run-dir experiments/<exp>/runs/<run>` for A1, A2, B1 and B2. Then `git -C $S/clone status --porcelain -- experiments/` must be empty. **"Byte identical" means identical to the `derived/` files committed at `code.commitSha`.** After raw freeze, each Phase 16 derive is checked the same way in a second clone.

**Threats to validity known now**
- The Experiment A Spark failure does not reproduce on Apache Spark 3.5.0 or 3.5.6 with identical code and inputs. The EMR log shows a planner rule from Amazon's fork, and no fix can be proven against EMR without an Amazon runtime. In the repo I found only the 3.5.6 local run (`spark-exp-a-job1-20261121T224330Z`, rc=0). The 3.5.0 evidence is not in the repo, so this statement is recorded as human-supplied.
- er-v2 is evaluated on labels it was tuned on, so it is optimistic.
- Gold n=220, with a stratified sample.
- The Phase 6 graph is pre-fix (v1 identity clustering) and built with "-dirty" code 6d7ba58d.
- n=1 per performance configuration, so no variability can be estimated, and repeated runs need AWS.
- Costs are estimates.
- Factory metrics depend on what was recorded. Hooks do not log, and the record formats changed over the phases.
- A warm coursier cache (549 MB) makes the "clean checkout" less than cold.
- A's Hadoop arm ran at a commit that does not descend from its manifest commit (`hadoop.commit` check failed in A1).
- The guard hook blocked one of my read-only greps that named `scripts/plan.sh` in a compound command (SCRIPT-EXECUTOR). This is a false positive, and it is a Group 6 data point.

**Decisions needed before "go"**
- **D1 runner.** Either (a) infra-engineer adds an AWS-free evaluation mode to `run-experiment.sh` and I add `load-tests/drivers/evaluation.sh` plus a local run-record schema, or (b) the human rules, as Phase 13 did for the pipeline kinds, that evaluations run through experiment-owned `tools/run.sh`. That script would call `validate-experiment-manifest.sh --phase 16 --check-repo` first, write `raw/` write-once (noclobber, SHA256SUMS, chmod a-w), and record UTC times, SHA, inputs and limits. I recommend (b) for speed and (a) for fidelity.
- **D2 contract amendment (mine to write, reviewed at the end).** `workload-evaluation` requires `answerPromptRef`, but Groups 1, 2, 5, 6 and 7 have no answer prompt. Make it optional when the judge is not llm-judge.
- **D3.** Confirm that experiment-engineer may run `scripts/run-local-pipeline.sh` (it is not in the section 6 table) and the read-only local Spark reader for Group 2.
- **D4.** Include the optional Spark replay or not (6 GB on C:).
- **D5.** Create `docs/agent-runs/phase-16/` (prompt.md, human-gate.md).
- **D6.** Confirm that the gold set is the Phase 5 file.

```text
STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-P0 Phase 16 evaluation suite, PLAN ONLY
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: read-only only: ls/du/find/df (C: and WSL /), git log/status/grep/diff/cat-file, jq/python3 -I reads, zcat|head of one decision record, sha256sum of gold, benchmark and evaluation files, tree digests of the ER and Spark input dirs, sha256sum -c of the 3 archives (all OK), sha256 of the 13 deploy plan.tfplan files (all match). One grep was blocked by guard-dangerous (SCRIPT-EXECUTOR, false positive); it was not retried, and the Grep tool was used instead. No AWS call, no sbt, no pipeline, no Spark.
TEST RESULTS: none run
VALIDATION RESULTS: no manifests yet; no run IDs. HEAD 7e0cdb7; tree clean (git -c core.longpaths=true status in WSL is empty). Digests: gold labels 13cb9ab2…, system decisions 4196b06d…, er-v1 decisions tree 49178d0f…, er-v1 adjudication tree 8e709e0a…, er-v2 tree 0146b323…, Phase 6 Spark tree c33058a9…, benchmark-questions-v1 9967915c…, benchmark-expected-v1 edc3e224…, retrieval-smoke-cases-v1 959ecc84…. Archive checksums OK.
ASSUMPTIONS: "Phase 6 gold set" means docs/agent-runs/phase-05/gold. "Phase 6 local Spark output" means run be631441 (not the later reruns 9f597a61 and f223cc7d in the same directory). The bounded-pipeline replay means the Hadoop arm, plus ER, with Spark optional.
RISKS: C: has 34G free, and WSL growth consumes it. Gold coverage of er-v2 is unknown until the run. sbt clean check may need network for uncached artifacts. Parts of the Group 6 counts need human confirmation.
MANUAL ACTION REQUIRED: decide D1 to D6; create docs/agent-runs/phase-16/; after manifests are written, add one EXPERIMENT-APPROVED line per manifest (cost_bound_usd=0.00); commit each stage; then give "go".
BLOCKED-ON OWNER: human (D1 to D6); infra-engineer only if D1(a) is chosen
BLOCKED-ON EVIDENCE: scripts/run-experiment.sh lines 365-382 and 430-436 (sts, iam, ecs and s3 calls), 311-317 (no evaluation driver), the COLLECT-METRICS and SEAL steps; experiments/_contract/schema/experiment-run-record.v1.schema.json line 8 and lines 51-54 (account required), line 87 (awsCli); experiment-manifest.v1.schema.json lines 255-262 (answerPromptRef required); docs/agents.md section 6 (no run-local-pipeline.sh row); releases/ contains only .gitkeep.
NEXT GATE: human approval of this plan and of D1 to D6, then committed pending manifests plus phase-16 gate approval lines, then the runs, then the raw freeze commit, then derived outputs, then documentation-engineer, then one code-reviewer pass
```

---


## 3. factory-engineer, WO-16-F1 (L01) - section 6 executor row for scripts/run-local-pipeline.sh and analysis of the local Spark reader

Completed 2026-11-24 04:31:31Z. Status as reported: COMPLETE. Verbatim:

## WO-16-F1 report (factory-engineer, L01)

**1. Summary.** I added one row to the machine-read section 6 table in `docs/agents.md` (Approved script execution). It lists `scripts/run-local-pipeline.sh` with executors `hadoop-engineer`, `infra-engineer`, `experiment-engineer` and permission `ask`. The local Spark reader needs no change, because no hook rule fences it. The edit is uncommitted, not ratified, and nothing else changed.

**2. Matrix basis.** This is a proposal and is not ratified. It is based on human decision D3 for Phase 16. The human ratifies it by recording that in `docs/agent-runs/phase-16/human-gate.md` next to the diff reference below.

Discrepancy you should know about: D3 as committed at 40569ef (`human-gate.md` line 9) ends "...and I ratify it." It does not contain the clause quoted in the work order: record "ratified by salwa on 2026-11-23" in the phase 16 human gate next to the diff reference. The human should confirm which wording is authoritative. That file is human-owned, so I did not touch it.

**3. Files changed.** Modified: `C:\Users\majee\scholarchain-cloud\docs\agents.md` (one line added). Nothing else in the control plane was changed (`git status` shows only ` M docs/agents.md`).

### Findings (step 1)

**What the script does.** `scripts/run-local-pipeline.sh` (owner infra-engineer):
- Its header says it "Makes no AWS call and writes nothing inside the repository".
- It runs HadoopPipeline in local mode (`mapreduce.framework.name=local`, `fs.defaultFS=file:///`) under a timeout, writing to `LOCAL_OUTPUT_ROOT` outside the repo.
- It exports the classpath with sbt unless `--classpath-file` is given.
- The only helpers it uses from `scripts/lib/pipeline-common.sh` are config, manifest, run-ID and logging helpers. It calls none of the lib's AWS helpers (`sc_s3_ls`, `sc_emr_*`, `sc_capacity_*`).

**How the hook treats a script with no row.** Its script-executor rule (`guard-dangerous.sh`, last block) only loops over the section 6 rows. A script with no row is never checked, so today any subagent may run it. Baseline probe against the HEAD copy of `docs/agents.md`:

| Actor | Command | Exit |
|---|---|---|
| experiment-engineer, deploy-engineer, spark-engineer, code-reviewer | `bash scripts/run-local-pipeline.sh ... --dry-run` | 0 (allowed) |
| experiment-engineer (control) | `scripts/run-bounded-pipeline.sh` | 2 (blocked) |

So the new row narrows access: it goes from "everyone" to three agents.

**Why three executors.**
- `experiment-engineer` is the agent D3 names.
- `hadoop-engineer` is kept because its ratified role file (`.claude/agents/hadoop-engineer.md:42`) says "Run `sbt check` and the local bounded pipeline", and `/run-pipeline` routes local runs to the owning engineer.
- `infra-engineer` is kept because it runs `bash -n scripts/run-local-pipeline.sh` directly as its syntax gate (Phase 6 and Phase 11 records). The hook would block that for anyone not on the row.

These two only preserve use that exists today; adding them widens nothing.

**Why `ask`.** The script is a long local compute run (an sbt export plus a timed java run), not a quick check. That matches every other run script in the table. `allow` would also need a new allow entry in `settings.json`.

**Local Spark reader.** `java <file>.java` under `experiments/**` is not fenced by any hook rule:
- The script-executor rule only fires on `scripts/<listed script>`.
- The inline-interpreter and SDK rule covers python, py, node, ruby, perl, scala, scala-cli and amm, not java. It also needs AWS SDK delete or secret operation names.
- `guard-ownership.sh` only covers Edit, Write and NotebookEdit tool calls.
- `java` is not in the `settings.json` allow list, so it falls to the normal permission handling.

I propose no change for it, not even a note line.

### Audits (step 3 context)

- **Collision: pass.** The new name `scripts/run-local-pipeline.sh` is not a substring of any other row's script name, and no other row's name is a substring of it. The hook matches by substring, and the probes confirm the new row is the one that matches.
- **Orphan: pass for this change.** The row's script exists on disk. Two existing scripts are still missing rows (see Open issues).
- **One-writer: pass.** No ownership rows changed. `scripts/**` is still owned only by infra-engineer.

### Validation

- **Validator:** `bash .claude/hooks/validate-agent-files.sh` printed `RESULT: PASS - 267 passed, 0 failed, 0 warnings`, exit 0. This covers JSON parsing, hook `bash -n`, executable bits, frontmatter, the floor deny rules and the guard probes.
- **New row parses** (`hl_md_rows scripts`, TAB shown as `^I`): `` `scripts/run-local-pipeline.sh`^I`hadoop-engineer`, `infra-engineer`, `experiment-engineer`^Iask ``
- **Dry probes against the live hook.** These are text only; the pipeline was never executed. Script: `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\e7e6b488-c5a1-41fb-b69c-6700be178c3f\scratchpad\probe.sh`. All 11 matched what was expected:

| Actor | Command | Exit |
|---|---|---|
| experiment-engineer | run-local-pipeline.sh | 0 |
| hadoop-engineer | run-local-pipeline.sh | 0 |
| infra-engineer | `bash -n` of it | 0 |
| orchestrator | run-local-pipeline.sh | 0 |
| deploy-engineer | run-local-pipeline.sh | 2, SCRIPT-EXECUTOR |
| spark-engineer | run-local-pipeline.sh | 2, SCRIPT-EXECUTOR |
| experiment-engineer | run-bounded-pipeline.sh | 2 (unchanged) |
| deploy-engineer | run-bounded-pipeline.sh | 0 (unchanged) |
| code-reviewer | `cat` of the script | 0 |
| experiment-engineer | `java experiments/eval-graph-correctness/tools/ReadParquet.java ...` | 0 |
| experiment-engineer | the same `java` command with `-cp` | 0 |

- **Baseline probes against HEAD:** `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\e7e6b488-c5a1-41fb-b69c-6700be178c3f\scratchpad\probe-base.sh` (results in the table under Findings).

### Floor invariants

No hook, settings or MCP file changed. The validator's V13 deny-rule checks and V14 guard probes passed, so all seven still hold: the dangerous-command guard, the test-stop hook, formatter behavior, secret-read denial, terraform apply and destroy denial, destructive AWS denial, and force-push denial.

### Complete diff

Written to `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\e7e6b488-c5a1-41fb-b69c-6700be178c3f\scratchpad\wo-16-f1.diff`
sha256 `f48571d14785c990c7576b7ba81198ad2343d016120c4d534963382c54307477`

```diff
diff --git a/docs/agents.md b/docs/agents.md
index 7d9fa1f..7ef37de 100644
--- a/docs/agents.md
+++ b/docs/agents.md
@@ -166,6 +166,7 @@ human permission prompt (`ask`) or a denial.
 | `scripts/smoke-test.sh` | `deploy-engineer`, `incident-responder` | ask |
 | `scripts/rollback.sh` | `deploy-engineer`, `incident-responder` | ask |
 | `scripts/run-bounded-pipeline.sh` | `deploy-engineer` | ask |
+| `scripts/run-local-pipeline.sh` | `hadoop-engineer`, `infra-engineer`, `experiment-engineer` | ask |
 | `scripts/run-experiment.sh` | `experiment-engineer` | ask |
 | `scripts/archive-evidence.sh` | `deploy-engineer`, `experiment-engineer` | ask |
 | `scripts/cleanup.sh` | `human` | deny |
```

### When it takes effect (step 5)

The rule in section 8 is that a constitutional change takes effect only in the next fresh session, after ratification. Mechanically, though, `guard-dangerous.sh` re-reads `docs/agents.md` on every call (`hl_md_rows`). So the unratified row is already enforced in this session.

I saw this happen: my first probe attempt was blocked with SCRIPT-EXECUTOR because it named the scripts directly in my own command text. Until ratification and a restart:
- experiment-engineer can already run the script.
- Every agent outside the three is already blocked.

If the human rejects the row, reverting the line removes it at once. The `ask` permission has no `settings.json` rule behind it (see Open issues). Under default mode an unlisted Bash command still prompts; under auto mode nothing forces a prompt.

### Open issues

1. **Unratified, already live.** The diff awaits human ratification and a session restart, but the guard already enforces it (see above).
2. **D3 wording mismatch.** The committed D3 text and the text quoted in the work order differ (see Matrix basis). The human should resolve this.
3. **No settings rule behind `ask`.** Every other `ask` row has a matching entry in the `ask` list of `.claude/settings.json`; this one does not. The work order said "no other changes", so I did not add it. The line to add would be `"Bash(bash scripts/run-local-pipeline.sh:*)"` in `permissions.ask`. That is stricter, not wider, but it needs its own approval.
4. **Narrowing that may matter.** spark-engineer, deploy-engineer and every other agent outside the three lose the ability to run this script. Nothing on record shows they need it. If a direct `bash -n` or `shellcheck` by another agent is needed, that agent must be added to the row.
5. **Existing drift, not fixed.** `scripts/run-embedding-ingestion.sh` and `scripts/wsl-sync.sh` exist but have no section 6 row, so the hook lets every agent run them. This is out of scope here; it needs a human executor decision followed by a factory-engineer amendment.

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: WO-16-F1 (L01) - section 6 executor row for scripts/run-local-pipeline.sh and analysis of the local Spark reader
FILES CREATED: none in the repository (scratchpad only: wo-16-f1.diff, probe.sh, probe-base.sh, validate.out, err.txt, err-base.txt, base/docs/agents.md)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\docs\agents.md (one row added to section 6)
COMMANDS RUN: read-only inspection (head, sed -n, grep, cat) of scripts/run-local-pipeline.sh, guard-dangerous.sh, hook-lib.sh, validate-agent-files.sh, settings.json, the agent and command files, and the phase records; bash .claude/hooks/validate-agent-files.sh (exit 0); bash scratchpad/probe.sh (11/11 expected); bash scratchpad/probe-base.sh (baseline against HEAD); git diff --no-color -- docs/agents.md > scratchpad/wo-16-f1.diff; sha256sum; git status --short on the control-plane paths
TEST RESULTS: not applicable (no source change); guard probes 11/11 as expected
VALIDATION RESULTS: validate-agent-files.sh RESULT: PASS - 267 passed, 0 failed, 0 warnings; the new row parses through hl_md_rows; diff sha256 f48571d14785c990c7576b7ba81198ad2343d016120c4d534963382c54307477
ASSUMPTIONS: hadoop-engineer and infra-engineer are existing executors (role file line 42; bash -n gate in the Phase 6 and 11 records) and are kept, not widened; ask fits a local, compute-heavy run; the reader is run as java <file>.java under experiments/** with no scripts/ path
RISKS: the guard enforces the row immediately, before ratification; ask has no settings.json rule; agents outside the three lose access; the D3 wording differs between the work order and the committed human gate
MANUAL ACTION REQUIRED: the human reviews the diff (sha256 above), records ratification in docs/agent-runs/phase-16/human-gate.md, settles the D3 wording, decides on the optional settings.json ask line, and restarts Claude Code
BLOCKED-ON OWNER: human (ratification)
BLOCKED-ON EVIDENCE: docs/agents.md section 8 - a constitutional change needs human ratification and a fresh session
NEXT GATE: L01 human constitutional ratification and session restart
```

---


## 4. experiment-engineer, WO-16-E1 (Phase 16 evaluation suite, stage 1: tooling, contract amendment, pending manifests; no runs, no AWS)

Completed 2026-11-24 12:08:06Z. Status as reported: COMPLETE. Verbatim:

STATUS: COMPLETE

Stage 1 of WO-16-E1 is complete: the tooling, the contract amendment and seven pending manifests are ready. Nothing has been run, there were no AWS calls, and every change is uncommitted under `experiments/**` (58 paths). After the last source change, `sbt -batch check` from the repository root in WSL exited 0. The D3 executor row is already committed at `b9975d5`, so C0 is done.

One housekeeping note: Claude Code killed a stray background shell for low memory while the session was idle. It was an early exploratory command that had hung on stdin. No evidence, test or output depends on it, and I did not restart it.

**Runner (D1).** I chose one shared runner, `experiments/_eval/run.sh`.
- It runs `validate-experiment-manifest.sh --phase NN --check-repo` first and refuses on any non-zero exit.
- It refuses kind `not-evaluated`, any non-zero budget, an unsynchronized clock, an input that doesn't match its pin, an existing run directory, and any change to its tools after `code.commitSha`. The validator allows `experiments/**` changes, so the runner checks the tools itself.
- It writes `raw/` write-once with `SHA256SUMS`, UTC start and end times, the code SHA, input digests and the limits applied, using the contract's run-ID formula.
- It disables AWS for the driver and fails the run if `raw/` holds a local absolute path.
- Its run record is a local schema, `scholarchain-eval-run-record-v1`, because the cloud run-record schema needs a Region and account.
- On `/mnt/c`, `chmod` is ignored, so the record says whether read-only was actually enforced.

**Contract amendment (D2).**
- `answerPromptRef` is optional unless the judge is an llm-judge, which still needs it.
- New kind `not-evaluated`: reason, evidence path and line, missing data, a sha256-pinned inventory, and every budget 0.
- `--check-repo` checks the inventory sha256s against HEAD (exit 32), and a run record of this kind is refused.
- `experiments/README.md` documents both, plus the runner in a new section 9.

**Test results** (all run in WSL):

| Suite | Passed | Failed |
|---|---|---|
| Contract tests | 153 | 0 |
| Runner | 45 | 0 |
| G1 | 32 | 0 |
| G2 | 26 | 0 |
| G5 | 21 | 0 |
| G6 | 20 | 0 |
| G7 | 25 | 0 |

- `sbt check`: 3656 tests reported, 3655 succeeded, 0 failed, 0 errors, 1 cancelled. The marker was updated by `markTestRun`, not by hand.
- `bash -n` passes on all 19 scripts, all 9 manifests validate statically, and all 42 out-of-repo pins verify.
- The G1 suite includes the required real-data test: er-v1 reproduces `docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json` exactly, with 0 differences over the 10 recomputed blocks.
- Not reproduced, and listed as such in the output: the threshold sweep, the error notes and categories, the fixed report text, the work-resolution text and `pairsTraced`. Please confirm that scope is acceptable.

**Corrections to the approved plan.**
- **G2 Spark pin:** `c33058a9…` is a `find | sort | sha256sum` digest of the Phase 6 output. I pinned both that form and the pipeline's own tree digest, `f01ffebc…`.
- **G2 windows:** every Phase 6 table is partitioned by window. GraphAudit now takes keys and references within each window, so it doesn't report false duplicates or cross-window matches.
- **G7 ER input:** the J02 directory is `orcid-profiles`, not `orcid-profile`. The driver now also checks its inputs against the recorded invocation.
- **G6 rules:** the WO-16-P0 rule texts weren't in the work order, so I wrote one rule per metric in `counting-rules.json`; please compare them with the plan. R3, R6, R7 and R8 are pattern matches that need human confirmation.
- **Limits:** the schema doesn't allow 0 for `durationCapMinutes` or `maxConcurrency`. I set `maxConcurrency` to 1 and caps of G1 30, G2 60, G5 10, G6 10, G7 300 and G3/G4 1 minutes; every other limit is 0 or "0.00".

**Other things to know.**
- Runs must start from WSL. Git Bash without `core.longpaths` shows 33 raw files as deleted, which fails the clean-tree check; the data is intact.
- GraphAudit has only read synthetic Parquet so far; its first read of the real Phase 6 output is at the run.
- The A and B manifests would now fail exit 30 if re-run, because the contract changed after their commits. Both are closed.
- G3 and G4 stay pending, since only groups 1, 2, 5, 6 and 7 were approved; the runner refuses them anyway.
- The G2 test suite ran local Spark on synthetic data in this stage; please confirm that's within D3.
- `scripts/check.sh` runs only the contract tests, not the new tool suites. Wiring them in is infra-engineer's call. The guard hook blocked even a read-only grep of that file, so I replicated its experiment checks directly instead.

**Commit sequence the validator needs.**
1. **C1:** commit everything from this stage, including the manifests with the all-zeros placeholder `code.commitSha`.
2. Ask me to set `code.commitSha` = C1 in the 7 manifests and print the canonical checksums. The checksums I have now are provisional.
3. **C2:** commit the 7 manifests. This touches `experiments/**` only, which the validator allows.
4. **C3:** the human adds one line per approved group to `docs/agent-runs/phase-16/human-gate.md`, fills each approval block, and commits. The line is `EXPERIMENT-APPROVED experiment_id=<id> manifest_sha256=<sha> approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00`.
5. **Runs, from WSL, committing each run's `raw/` before the next:** G7 first, because G2 reads its committed test reports, then G1, G5, G6 and G2. Command: `SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16 [--execute]`.
6. **Write-ups after all runs:** any `docs/**` or `reports/**` write-up, or any change to the contract, the runner or a group's tools after C1, means a new `code.commitSha` and a new approval for any later run.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E1 (Phase 16 evaluation suite, stage 1: tooling, contract amendment, pending manifests; no runs, no AWS)
FILES CREATED (49):
  C:\Users\majee\scholarchain-cloud\experiments\_eval\run.sh
  C:\Users\majee\scholarchain-cloud\experiments\_eval\lib\inputs.py
  C:\Users\majee\scholarchain-cloud\experiments\_eval\lib\sanitize.py
  C:\Users\majee\scholarchain-cloud\experiments\_eval\tests\test-run.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\expected-inputs.tsv
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\tools\driver.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\tools\evaluate.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\tools\test-tools.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\expected-inputs.tsv
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\driver.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\GraphAudit.java
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\known-graph.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\test-tools.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\test-fixtures\WriteFixture.java
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\expected-inputs.tsv
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\tools\driver.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\tools\collect.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\tools\test-tools.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\counting-rules.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\driver.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\count.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\test-tools.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\expected-inputs.tsv
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\driver.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\reports.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\compare-hadoop.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\compare-er.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\deploy-check.py
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\tools\test-tools.sh
  C:\Users\majee\scholarchain-cloud\experiments\eval-retrieval\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-answer-quality\manifest.json
  13 regenerated contract fixtures under C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\fixtures\:
    ok-evaluation-deterministic.json, ok-evaluation-deterministic-with-prompt.json, ok-not-evaluated.json,
    f13-llm-judge-without-answer-prompt.json, f13-evaluation-deterministic-calls.json, f13-not-evaluated-model-budget.json,
    f13-not-evaluated-cost.json, f13-not-evaluated-duplicate-inventory.json, f12-not-evaluated-missing-reason.json,
    f12-not-evaluated-inventory-without-sha.json, f12-not-evaluated-evaluation-field.json, f12-not-evaluated-no-missing-data.json,
    f13-record-not-evaluated.json
FILES MODIFIED (9):
  C:\Users\majee\scholarchain-cloud\experiments\README.md
  C:\Users\majee\scholarchain-cloud\experiments\_contract\validate-experiment-manifest.sh
  C:\Users\majee\scholarchain-cloud\experiments\_contract\schema\experiment-manifest.v1.schema.json
  C:\Users\majee\scholarchain-cloud\experiments\_contract\schema\experiment-run-record.v1.schema.json
  C:\Users\majee\scholarchain-cloud\experiments\_contract\lib\manifest-rules.jq
  C:\Users\majee\scholarchain-cloud\experiments\_contract\lib\run-record-rules.jq
  C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\cases.tsv
  C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\make-fixtures.sh
  C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\run-tests.sh
  (the generated marker .claude/.last-test-run was updated by sbt markTestRun, not by hand)
COMMANDS RUN: all in WSL:
  - sbt -batch check from the repository root (exit 0)
  - make-fixtures.sh, then experiments/_contract/tests/run-tests.sh
  - experiments/_eval/tests/test-run.sh and the five tools/test-tools.sh suites
  - inputs.py digest and verify (read-only pins)
  - bash -n on every .sh under experiments/
  - validator static checks and --checksum
  - read-only inspection of the runs and evidence roots
  Not run: scripts/check.sh, run-local-pipeline.sh, any evaluation run, any AWS call.
TEST RESULTS:
  - sbt check exit 0: 3656 tests reported, 3655 succeeded, 0 failed, 0 errors, 1 cancelled; markTestRun updated the marker.
  - Suites: contract 153/0; runner 45/0; G1 32/0 (includes the real er-v1 reproduction: 0 differences); G2 26/0; G5 21/0; G6 20/0; G7 25/0.
  - bash -n: 19 files, 0 failures. Static validation: 9/9 manifests.
VALIDATION RESULTS:
  - Manifests: 7, approval pending, code.commitSha = placeholder 0000000000000000000000000000000000000000.
  - Provisional checksums: eval-er-gold f2a408fe..., eval-graph-correctness 64cdb1eb..., eval-perf-elasticity dafa513a..., eval-factory-metrics eb4b2c63..., eval-reproducibility 31a6df32..., eval-retrieval b4d35d71..., eval-answer-quality 54bad794...
  - Pins: 42/42 verified.
  - Run IDs, raw result paths and raw checksums: none (no run).
ASSUMPTIONS:
  - G1 reproduction scope is the 10 recomputed blocks.
  - The G6 rules are my reconstruction, one per metric.
  - Duration caps and maxConcurrency are as listed (the schema minimum is 1).
  - G3 and G4 stay pending.
  - The local run-record schema is scholarchain-eval-run-record-v1.
RISKS:
  - Any change outside experiments/** or docs/agent-runs/** after C1 refuses the runs (exit 30); write-ups must come after all runs.
  - GraphAudit's first real Parquet read happens at the run.
  - Runs must start from WSL.
  - Read-only is not enforced on /mnt/c.
  - The A and B manifests would fail exit 30 if re-run.
MANUAL ACTION REQUIRED:
  - The orchestrator commits C1, then asks me to set commitSha and print the checksums.
  - The human records the gate lines and approval blocks (C3).
  - The human confirms the G1 scope, the G6 rules, and that local Spark on synthetic data in tests is within D3.
BLOCKED-ON OWNER: none (the D3 executor row is committed at b9975d5)
BLOCKED-ON EVIDENCE: none
NEXT GATE: C1, then commitSha set and checksums printed, then C2, then C3, then runs G7, G1, G5, G6, G2 (raw committed after each), then review.
```

---


## 5. experiment-engineer, WO-16-E1 stage 2 (set code.commitSha to C1, validate, print checksums; no runs, no commit)

Completed 2026-11-24 12:12:41Z. Status as reported: COMPLETE. Verbatim:

STATUS: COMPLETE

`code.commitSha` is now `aab4832d224fb41bb4d47da42c124507e06f8d05` in all 7 manifests. HEAD is that commit and the tree was clean before the edit. The diff is exactly 7 lines changed, all the `commitSha` line; nothing else changed and nothing is committed. All 7 pass static validation (stages 10, 11, 14, 12, 13).

`validate-experiment-manifest.sh --phase 16` exits 20 on all 7, as it must for now. `--phase` implies `--require-approval`, and each approval block is still `{"status": "pending"}`. It will pass once the human records the gate lines and approval blocks.

Canonical checksums, from `jq -S -c 'del(.approval)' <manifest> | sha256sum`. Each one also matches the validator's `--checksum` output:

| Experiment | Kind | manifest_sha256 |
|---|---|---|
| `eval-er-gold` | evaluation | `1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a` |
| `eval-graph-correctness` | evaluation | `9e64920d97f8be69d605df3c459ac9e5fb1fba59d65098796041e2e8618db254` |
| `eval-perf-elasticity` | evaluation | `bf8e6645303b2257a2dd21a11b40ae8a5ae5569b783e27e849f3e5c8f85aa79f` |
| `eval-factory-metrics` | evaluation | `179556b0ecb51270320321aa906d3a329750507af6647db28194f6c55ca0ac47` |
| `eval-reproducibility` | evaluation | `7a285f5f8e0495c40e58d3c6a5396a1da5a26ee443f021a373208e026c90e2b0` |
| `eval-retrieval` | not-evaluated | `6c0def24d7eb7c438038acc3462084ea482a4060ad61d708a242dd11f7a15186` |
| `eval-answer-quality` | not-evaluated | `e04da5ae8b96a3284babe2d54239076bb2d741d93e39c0ed997c383a3bc97dd7` |

Next sequence:
1. **C2:** commit the 7 manifests. This touches `experiments/**` only, which is allowed after `code.commitSha`.
2. **C3:** for the five evaluation groups (G1, G2, G5, G6, G7), the human records the gate line, fills the approval block, and commits.
   - The gate line goes in `docs/agent-runs/phase-16/human-gate.md`: `EXPERIMENT-APPROVED experiment_id=<id> manifest_sha256=<sha above> approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00`.
   - The approval block is `{"status":"approved","approver":"salwa","approvedOn":"2026-11-23","phase":"phase-16","manifestSha256":"<sha>"}`.
   - The approval block is excluded from the checksum, so filling it doesn't change these values.
3. **Runs:** after that, `--phase 16 --check-repo` is the precheck. Run from WSL in the order G7, G1, G5, G6, G2, committing each run's `raw/` before the next.

The G3 and G4 manifests are not-evaluated and stay pending. Any change to a manifest other than its approval block changes its checksum and needs a new approval.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E1 stage 2 (set code.commitSha to C1, validate, print checksums; no runs, no commit)
FILES CREATED: none
FILES MODIFIED (code.commitSha line only):
  C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-retrieval\manifest.json
  C:\Users\majee\scholarchain-cloud\experiments\eval-answer-quality\manifest.json
COMMANDS RUN: in WSL: git rev-parse HEAD; git cat-file -e <C1>; jq -S edit of .code.commitSha; git diff (7 lines, commitSha only); validate-experiment-manifest.sh static, --phase 16 and --checksum on each manifest; jq -S -c 'del(.approval)' | sha256sum on each manifest.
TEST RESULTS: no code changed, so no tests were rerun.
VALIDATION RESULTS:
  - Static: 7/7 OK.
  - --phase 16: 7/7 exit 20 (approval pending; expected before C3).
  - Checksums: the 7 values in the table above; jq and validator --checksum agree on every one.
  - Run IDs, raw paths and raw checksums: none (no run).
ASSUMPTIONS:
  - The G1 reproduction scope, the G6 counting rules (R3, R6, R7 and R8 marked as pattern matches) and the synthetic local Spark tests go forward as written, per the coordinator; they will be listed for the human in the final report.
  - G3 and G4 stay pending.
RISKS:
  - Any edit other than the approval block changes a checksum and needs a new approval.
  - Any change outside experiments/** or docs/agent-runs/**, or any change to the contract, the runner or a group's tools after C1, refuses the runs (exit 30).
MANUAL ACTION REQUIRED: commit C2 (orchestrator); then the C3 gate lines and approval blocks for the five evaluation groups (human).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: C2, then C3, then --phase 16 --check-repo passes, then runs G7, G1, G5, G6, G2 from WSL.
```

---


## 6. experiment-engineer, WO-16-E1 stage 3 (run G7 eval-reproducibility only; no AWS; cost bound 0.00)

Completed 2026-11-24 12:43:10Z. Status as reported: FAILED. Verbatim:

STATUS: FAILED

The G7 run (`eval-reproducibility`) did not finish. About 15 minutes in, during the clean-clone `sbt clean check`, the WSL VM was killed: Claude Code stopped the background shell for critically low system memory, and WSL restarted (`/tmp` was recreated at 06:42 local). The runner's exit trap still wrote the final record and sealed `raw/`, so the attempt is a complete, verified failed run. I did not rerun it and did not change any tool.

The three checks that finished all passed (CLONE also passed):
- **Table regeneration:** all four committed A and B runs re-derived byte-identically.
- **Deploy from approved plan:** all 13 DEPLOYED records verify.
- **Fresh clone:** made at `aab4832` with a clean tree.

Three checks have no result: the clean-clone build, the ER replay and the bounded Hadoop replay.

**Run:**
- **Run ID:** `eval-reproducibility.20261124T122548Z.c969f345df61`
- **Raw path:** `experiments/eval-reproducibility/runs/eval-reproducibility.20261124T122548Z.c969f345df61/raw/` (uncommitted)
- **Start and end (UTC):** 2026-11-24T12:25:48Z to 2026-11-24T12:40:47Z, 899 s. The timeout applied was 18000 s.
- **Code:** `commitSha` aab4832d224fb41bb4d47da42c124507e06f8d05, `headSha` 500ce1f0be3482ce94bd23f3f0f3fe5415dfef3c, tree clean.
- **SHA256SUMS sha256:** `323dfad2b471a44c003af882a8a8f13d67aeeba5f04f64b7fd0af696a3335ce0`. `sha256sum -c` passes all 11 listed files, and 11 files are on disk. The record says `seal.readOnlyEnforced` true.

**Recorded outcome, verbatim from `run-record.json`:**
- `exitStatus`: `{"code":1,"outcome":"failed","reason":"the run ended before the driver finished","driverExitCode":0}`
- `failures`: `[{"at":"2026-11-24T12:40:46Z","step":"EXECUTE","message":"the run ended before the driver finished"}]`
- `driverExitCode` 0 is the initial value: the driver never returned an exit code.
- The run is recorded as `failed`, not `aborted`. The runner only maps INT and TERM to aborted; I assume this kill (a hangup when the VM went down) reached only the generic exit trap.

**Sub-checks (`results/steps.tsv`):**
- **CLONE: pass.** A fresh clone at aab4832d224fb41bb4d47da42c124507e06f8d05 with a clean tree.
- **Table and plot regeneration: pass, all four byte-identical.** Each derive exited 0 and git reports no change.

  | Run | Derived files |
  |---|---|
  | `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4` | 14 |
  | `exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde` | 14 |
  | `exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47` | 19 |
  | `exp-b-hadoop-burst.20261123T144255Z.019d29e6c024` | 19 |

- **Deploy from approved plan: pass.**
  - 23 deploy records: 13 DEPLOYED, 4 FAILED and 6 REFUSED, the last two kept as negative results.
  - All 13 DEPLOYED records are from an approved plan: `plan.tfplan` hashes to the logged `plan_sha256` (0 mismatches over all 23 records), a PLAN-APPROVED gate line names it, and the approved `git_sha` equals the deployed one.
  - The deployed api_service value is always `none`.
  - `releases/` holds only `.gitkeep`, and no new deployment was made.
- **Clean-clone `sbt clean check`: no result.** It was cut off mid-run. The last lines of the 3538-line log show the Spark suites passing, ending at `[info] TemporalSpec:` (four tests passed) and then `[info] PipelineSpec:`. There is no exit code and no `build.json`, and the test reports were never copied.
- **ER replay and bounded Hadoop replay: no result.** Neither step was reached, so there is no record-count comparison. There are no `steps.tsv` rows for BUILD, ER-REPLAY or HADOOP-REPLAY.

**Disk:**
- **Before the run:** C: had 33G free, the limit was 23G (free minus 10G), and my estimate for the run was about 4G.
- **After:** C: has 24G free; WSL `/` has 932G free.
- **Why C: dropped:** I assume the WSL virtual disk file grew about 9G while the clone and build were on it. Deleting files inside WSL does not shrink that file, but WSL reuses the freed space, so a rerun should not take much more from C:.
- **Reclaiming the 9G:** requires compacting the WSL disk (`wsl --shutdown`, then Optimize-VHD or diskpart compact). That is a human action; I didn't do it.
- **Deleted:** I deleted nothing myself, and nothing needed it. The runner had already removed its scratch directory, which held the fresh clone and its build directories. The replay working output was never created. `~/scholarchain-runs/eval-scratch` is empty, `/tmp` holds 116K, and no sbt or java process remains.
- **Not touched:** anything under `experiments/**/raw`, the evidence root, and the archive.

**Next step (human decision):**
- **Commit this raw/ first:** it is a sealed, verified failed attempt, and the clean-tree check will refuse the next run while it is uncommitted.
- **Rerun only on your go:** a rerun is a new run ID against the same approved manifest.
- **Memory before a rerun:** it needs enough memory for sbt and the Spark tests inside WSL alongside this session. For example, close other memory-heavy programs, or start Claude Code with `CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP=1`. It may be the VM itself being killed, and that setting would not help then.
- **G2 depends on this:** G2 still needs a committed G7 run that has Spark test reports, which this attempt does not have.

```text
STATUS: FAILED
OWNER: experiment-engineer
WORK ORDER: WO-16-E1 stage 3 (run G7 eval-reproducibility only; no AWS; cost bound 0.00)
FILES CREATED (11 raw files under C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\runs\eval-reproducibility.20261124T122548Z.c969f345df61\raw\, written by the runner and driver):
  run-start.json, run-record.json, manifest.json, inputs.tsv, driver-stdout.txt, driver-stderr.txt,
  results/steps.tsv, results/rederive.tsv, results/rederive.log, results/deploy-check.json, results/sbt-clean-check.log,
  plus SHA256SUMS (it lists the 11 files above)
FILES MODIFIED: none
COMMANDS RUN: in WSL:
  - df -h /mnt/c / and a footprint estimate
  - bash experiments/_eval/run.sh --manifest experiments/eval-reproducibility/manifest.json --phase 16 (dry run), then the same with --execute (stopped for low memory)
  - read-only inspection of the run directory, processes and scratch
  - sha256sum -c SHA256SUMS; jq reads of run-record.json, steps.tsv, rederive.tsv and deploy-check.json
TEST RESULTS:
  - CLONE pass.
  - REDERIVE 4/4 byte-identical.
  - DEPLOY pass (13/13 DEPLOYED records from an approved plan; 4 FAILED and 6 REFUSED kept).
  - BUILD interrupted: no exit code.
  - ER-REPLAY and HADOOP-REPLAY not reached.
VALIDATION RESULTS:
  - Run ID: eval-reproducibility.20261124T122548Z.c969f345df61
  - Raw path: experiments/eval-reproducibility/runs/eval-reproducibility.20261124T122548Z.c969f345df61/raw/
  - Start and end: 2026-11-24T12:25:48Z to 12:40:47Z
  - commitSha aab4832d224fb41bb4d47da42c124507e06f8d05; HEAD 500ce1f0be3482ce94bd23f3f0f3fe5415dfef3c
  - SHA256SUMS sha256 323dfad2b471a44c003af882a8a8f13d67aeeba5f04f64b7fd0af696a3335ce0; sha256sum -c OK for 11/11 files
  - Outcome: failed, "the run ended before the driver finished"
ASSUMPTIONS:
  - The interruption was the WSL VM being killed under memory pressure, not a defect in a check.
  - The failed attempt stays in the record and is not rerun without instruction.
RISKS:
  - Nothing that ran had failed. The build, the ER replay and the Hadoop replay are unmeasured.
  - A rerun can hit the same memory limit.
  - C: free space is now 24G, because the WSL disk does not shrink.
  - G2 is blocked until a G7 run with Spark test reports is committed.
MANUAL ACTION REQUIRED:
  - Commit this raw/.
  - The human decides on a rerun (a new run ID) after freeing memory.
  - Optionally, the human compacts the WSL disk to reclaim C: space.
BLOCKED-ON OWNER: human (go for a G7 rerun and memory headroom)
BLOCKED-ON EVIDENCE: the run-record.json failures entry above; the background task was killed with "the system is running low on memory"; WSL /tmp recreated at 06:42 local; no sbt or java process remains.
NEXT GATE: commit raw/, then on the human's go rerun G7 (new run ID), then G1, G5, G6, G2.
```

---


## 7. factory-engineer, WO-16-F2 (phase 16): section 6 executor rows and settings.json ask rules for scripts/run-embedding-ingestion.sh and scripts/wsl-sync.sh, both ask, one consti...

Completed 2026-11-24 14:44:24Z. Status as reported: BLOCKED-ON. Verbatim:

## WO-16-F2 report (factory-engineer): BLOCKED-ON human, no files changed

1. **Summary.** I made no edits. The work order asks for one combined diff with both scripts at `ask`. The repo's record for `scripts/run-embedding-ingestion.sh` contradicts `ask`, so the executor set for that script is ambiguous and I'm returning BLOCKED-ON human, as the work order says to. The evidence for `scripts/wsl-sync.sh` is clear, and its proposed diff is below so it's ready once the human decides.

2. **Matrix basis.** Both rows: proposed, unratified. The human's 2026-11-24 decision authorizes "both ask". It doesn't settle who may run run-embedding-ingestion.sh, and that is the conflict below.

3. **Files changed.** None. `git diff -- docs/agents.md .claude/settings.json` is 0 lines.

### Evidence

**run-embedding-ingestion.sh** (exists, 60757 bytes, author infra-engineer). The record says only the human runs it:
- `scripts/run-embedding-ingestion.sh` lines 6-7: "Executor: the HUMAN only, from a WSL terminal (Phase 8 human decision: no agent mutates AWS ...)".
- `docs/agent-runs/phase-08/prompt.md:51`, human decision 4: "Who runs the AWS creation and ingestion script: a human only ... Agents never mutate AWS. Marking the script human only in the constitution is deferred to the next constitutional checkpoint."
- `docs/agent-runs/phase-08/agent-report.md:997-1000`: infra-engineer proposed `| scripts/run-embedding-ingestion.sh | human | deny |` plus three settings.json deny forms.
- No agent has ever run it. The phase 8 to 13 records show only the human runbook, `bash -n`, and review.

This is why `ask` doesn't fit (`.claude/hooks/guard-dangerous.sh:401-409`). If a row's executors are exactly `human`, the hook blocks with SCRIPT-HUMAN-ONLY for every caller, the orchestrator included, before any permission prompt. So:
- **(A) `human | ask`** matches the Phase 8 decision, but the settings `ask` rule would never be reached. It behaves as deny and reads misleadingly.
- **(B) `human | deny`** (infra-engineer's Phase 8 proposal, same form as cleanup.sh) matches the decision and the hook. It contradicts "both ask".
- **(C) named agents with `ask`** fits "ask", but the record names no agent and it reverses "Agents never mutate AWS". Even the dry run makes AWS reads with the non-read-only `scholarchain` profile.

**Human decision needed:** (A), (B), or (C) with named agents. For (C), confirm the reversal of Phase 8 decision 4.

**wsl-sync.sh** (exists, 13109 bytes, author infra-engineer, makes no AWS calls). Its header (lines 52-55) says it is not in section 6 and that listing it is a factory-engineer amendment. Observed runs:
- spark-engineer: phase-06 agent-report 152, 288, 479; phase-07 repair-02 393, 529; phase-08 agent-report 300; phase-09 agent-report 347, 617, 1371; phase-11 repair-01 259.
- hadoop-engineer: phase-09 agent-report 535, 552; phase-11 repair-01 320, 341.
- test-engineer: phase-06 agent-report 669 and test-report 47; phase-11 agent-report 263; phase-11 repair-01 812; phase-11 repair-03 383.
- infra-engineer: authors it and runs `bash -n` on it (phase-11 repair-01 626). `bash -n scripts/...` is not one of the guard's exempt read-only queries (`ro_query`, guard-dangerous.sh:93-98), so leaving infra-engineer out would block that check. This is the same reason WO-16-F1 kept it.
- build-engineer (phase-06 625) only documented the command and did not run it. experiment-engineer's G7 run worked from `/mnt/c` with no mirror.

Proposed executors: `hadoop-engineer`, `infra-engineer`, `spark-engineer`, `test-engineer`.

### Proposed diff (not applied)

docs/agents.md section 6, inside `<!-- scripts:begin/end -->`, after the `run-local-pipeline.sh` row:
```
| `scripts/run-local-pipeline.sh` | `hadoop-engineer`, `infra-engineer`, `experiment-engineer` | ask |
+| `scripts/wsl-sync.sh` | `hadoop-engineer`, `infra-engineer`, `spark-engineer`, `test-engineer` | ask |
+<run-embedding-ingestion.sh row per human choice A, B or C>
| `scripts/run-experiment.sh` | `experiment-engineer` | ask |
```
.claude/settings.json `permissions.ask`, after `run-bounded-pipeline.sh`, in the same one-form style as the other ask scripts:
```
+      "Bash(bash scripts/wsl-sync.sh:*)",
+      "Bash(bash scripts/run-embedding-ingestion.sh:*)",   (A or C only)
```
For (B), the rule goes in `permissions.deny` instead, in the three cleanup.sh forms (`bash scripts/...`, `./scripts/...`, `scripts/...`).

**Access change for wsl-sync.sh once the row lands.** Today no row exists, so the hook lets every agent run it after a normal prompt.
- Keep access: hadoop-engineer, infra-engineer, spark-engineer, test-engineer, and the orchestrator (always exempt at guard line 406).
- Lose access: every other subagent. That is build-engineer, domain-engineer, dataset-engineer, entity-resolution-engineer, storage-engineer, rag-engineer, service-engineer, deploy-engineer, experiment-engineer, documentation-engineer, incident-responder, dependency-updater, and factory-engineer. code-reviewer has no Bash.
- Side effect: those agents also lose any Bash command that names the script, such as a grep pipeline. This session hit it: my compound grep naming `scripts/check.sh` was blocked [SCRIPT-EXECUTOR]. The Grep and Read tools still work.
- Access for run-embedding-ingestion.sh depends on the choice. Under (A) or (B), every agent tool call loses access, the orchestrator included. Under (C), only the named agents and the orchestrator keep it.

4. **Audit results.** The tree is unchanged.
- Collision: PASS. The proposed rows add no duplicate script row and no conflicting settings rule.
- Orphan: FAIL, two findings. `run-embedding-ingestion.sh` and `wsl-sync.sh` exist under `scripts/` with no section 6 row (this work order exists to fix that). `run-local-pipeline.sh` has a row but no settings.json ask rule (finding below).
- One-writer: PASS. All three scripts are under `scripts/**`, owned by infra-engineer.

5. **Validation results.**
- Constitution validator: `bash .claude/hooks/validate-agent-files.sh` printed `RESULT: PASS - 267 passed, 0 failed, 0 warnings` (baseline, unchanged tree).
- Diff: `git diff -- docs/agents.md .claude/settings.json | wc -l` returned 0.
- JSON and shell checks: not rerun, because no file changed. The validator covers them.

6. **Floor invariants.** No hook or settings file changed, so all seven hold as before: dangerous-command guard, test-stop hook, formatter hook, secret-read deny, terraform apply/destroy deny, destructive AWS deny, force-push deny. The proposed diff only adds rules and weakens none.

7. **Complete diff.** Empty, because nothing was applied. There is no sha256 for a combined diff. The sha256 of an empty diff would be e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855, which certifies nothing.

8. **Open issues.**
- **Finding (not fixed, outside this work order's scope):** `.claude/settings.json` has no ask rule for `run-local-pipeline.sh`. The `ask` list has package, plan, deploy, smoke-test, rollback, run-bounded-pipeline, run-experiment, and archive-evidence only. The WO-16-F1 row says `ask`, but settings don't express it. The hook fences the three executors, but the extra human prompt isn't configured. The human should decide whether to add `"Bash(bash scripts/run-local-pipeline.sh:*)"` in this diff or a later one.
- Drift (owner infra-engineer): the `wsl-sync.sh` header (lines 52-55) will be wrong once the row lands. `scripts/README.md:63` lists these three scripts outside its executor table.
- Drift (owner infra-engineer): every `scripts/*.sh` is mode 100644 in the git index, though executable on disk. Not a factory artifact. All hooks are 100755.
- For the gate note the human asked for: WO-16-F1 changed only a section 6 row. guard-dangerous.sh reads `docs/agents.md` on every call (hl_md_rows, hook-lib.sh:146-160), so the row took effect without a session restart, and it only narrowed access (from all agents to three). This holds for the wsl-sync row too. Settings.json changes, by contrast, need a fresh session.

```text
STATUS: BLOCKED-ON
OWNER: factory-engineer
WORK ORDER: WO-16-F2 (phase 16): section 6 executor rows and settings.json ask rules for scripts/run-embedding-ingestion.sh and scripts/wsl-sync.sh, both ask, one constitutional diff
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: ls -l and git ls-files -s on scripts and hooks; sed -n on both script headers; grep over docs/agent-runs, .claude/agents, .claude/commands, scripts/README.md; git show --stat d0b570f; bash .claude/hooks/validate-agent-files.sh; git diff --stat and wc -l on the two target files. One compound grep naming scripts/check.sh was BLOCKED by guard-dangerous [SCRIPT-EXECUTOR]. It was not retried in Bash, and the reads went through the Read and Grep tools.
TEST RESULTS: not applicable (no source change)
VALIDATION RESULTS: validate-agent-files.sh "RESULT: PASS - 267 passed, 0 failed, 0 warnings" (unchanged tree); target diff 0 lines
ASSUMPTIONS: "one constitutional diff" means both scripts land together, so I did not apply the wsl-sync half alone. wsl-sync executors come from observed runs plus infra-engineer's bash -n need.
RISKS: until this lands, any agent can run run-embedding-ingestion.sh after a normal prompt, including AWS reads with the non-read-only profile (risk first raised in Phase 8). A `human` row with ask behaves as deny at the hook.
MANUAL ACTION REQUIRED: the human picks A (human, ask), B (human, deny), or C (named agents, ask, reversing Phase 8 decision 4) for run-embedding-ingestion.sh; confirms the wsl-sync executors (hadoop, infra, spark, test engineers); and says whether the run-local-pipeline.sh settings ask rule goes into this diff
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: scripts/run-embedding-ingestion.sh:6-7 ("Executor: the HUMAN only"); docs/agent-runs/phase-08/prompt.md:51 (decision 4, human only, agents never mutate AWS); docs/agent-runs/phase-08/agent-report.md:997-1000 (proposed human/deny); .claude/hooks/guard-dangerous.sh:401-405 (a human-only row blocks every tool call before any ask prompt)
NEXT GATE: human decision, then factory-engineer applies the combined diff and reports its sha256, then human ratification in docs/agent-runs/phase-16/human-gate.md and a session restart for the settings.json part
```

---


## 8. build-engineer, WO-16-B1 (phase 16). Force LF on experiments/**/raw/** and every SHA256SUMS with one .gitattributes rule block and a one-line comment. Keep any binary raw ev...

Completed 2026-11-24 14:46:29Z. Status as reported: COMPLETE. Verbatim:

I added the raw-evidence LF rule to `.gitattributes`. No committed evidence file or `SHA256SUMS` changes content under the new rules, and I staged and committed nothing.

**Diff of `C:\Users\majee\scholarchain-cloud\.gitattributes`** (the only file changed, not staged):
```diff
@@ -50,3 +50,14 @@ datasets/**/*.sh text eol=lf
 *.png       binary
 *.jpg       binary
 *.pdf       binary
+
+# 6. Raw experiment evidence and every SHA256SUMS stay LF (checksums); binaries under raw/ stay binary.
+experiments/**/raw/**           text eol=lf
+**/SHA256SUMS                   text eol=lf
+experiments/**/raw/**/*.jar     binary
+experiments/**/raw/**/*.gz      binary
+experiments/**/raw/**/*.zip     binary
+experiments/**/raw/**/*.parquet binary
+experiments/**/raw/**/*.png     binary
+experiments/**/raw/**/*.jpg     binary
+experiments/**/raw/**/*.pdf     binary
```

**Binary overrides:** yes, I added them. There are 32 `.gz` step logs under `experiments/**/raw/**`, and no parquet, png, jpg, zip, jar or pdf files. In git, the last matching line wins, so the new blanket rule would have overridden the existing `*.gz binary` in section 5. The override lines put `binary` back for all section-5 extensions under raw/. `git check-attr` on a raw `.gz` shows `binary: set, diff: unset, merge: unset, text: unset, eol: lf`. Because `text` is unset, the `eol` value has no effect, and `git ls-files --eol` reports these files as `attr/-text`.

**Proof that no evidence changes** (246 files: every tracked file under `experiments/**/raw/**` plus all 6 `SHA256SUMS`, including `datasets/samples/SHA256SUMS`):
- **Before the edit** (`git ls-files --eol`): 207 `i/lf`, 32 `i/-text` (the gz files), 7 `i/none`. The filter for anything outside those three returned nothing, and nothing is `i/crlf` or `i/mixed`. The 7 `i/none` files are short `.txt` files with no line terminator. All 6 `SHA256SUMS` are `i/lf w/lf`.
- **CR scan of the index blobs** (`git cat-file blob :<path> | grep $'\r'`): only the 22 compressed `.gz` blobs contain a 0x0D byte, which is normal inside gzip data and not a line ending. No text file contains a CR, so there was no CRLF evidence and no reason to stop.
- **After the edit** (`git ls-files --eol`): 207 `i/lf attr/text`, 7 `i/none attr/text`, 32 `i/-text attr/-text`. Every non-gz file resolves to `text eol=lf` and every gz file to `-text`.
- **Clean-filter rehash:** for each index blob, `git cat-file blob <sha> | git hash-object --stdin --path=<path>` under the new attributes gave `checked=246 would_change=0`. This uses only the index, so the long-path checkout problem can't affect it.
- **Index hashes:** the index blob list for the 246 paths before and after compared with `cmp` gave `identical`.
- `git diff --cached --name-only` printed nothing. Apart from the existing long-path ` D ` entries, `git status --porcelain` shows only ` M .gitattributes`.

**The `git add --renormalize --dry-run` check is unusable on this checkout.** It exits 128 with `fatal: unable to stat '...raw/hadoop/reports/j01-dblp-extract/.../_reports/counters.json': No such file or directory`, which is the long-path problem. Before failing it just lists every tracked path as `add '...'`, not only files that would change. The index rehash above is the equivalent check and is the proof I'm relying on.

`sbt check` was not run. This change touches only `.gitattributes`: no Scala, sbt or scalafmt input changed, and `.gitattributes` itself was not reformatted.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: WO-16-B1 (phase 16). Force LF on experiments/**/raw/** and every SHA256SUMS with one .gitattributes rule block and a one-line comment. Keep any binary raw evidence out of text conversion. Prove that no frozen evidence changes. Do not commit.
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\.gitattributes (appended section 6, 11 lines; sections 1-5 unchanged)
COMMANDS RUN (Git Bash):
  - cat -A .gitattributes; inventory of raw evidence extensions (147 json, 43 txt, 32 gz, 9 tsv, 7 conf, 2 log, 5 SHA256SUMS under raw plus datasets/samples/SHA256SUMS)
  - git config --get core.autocrlf -> true
  - git ls-files --eol (before and after); CR-byte scan of index blobs; git check-attr -a on a raw .gz
  - per-blob clean-filter rehash: git cat-file blob | git hash-object --stdin --path=<p>
  - cmp of index blob lists before and after
  - git add --renormalize --dry-run (exit 128, long paths)
  - git diff --cached; git status --porcelain
TEST RESULTS: sbt check not run. Change touches only .gitattributes, with no compile, test or format input changed.
VALIDATION RESULTS:
  - Before: 207 i/lf, 32 i/-text (gz), 7 i/none; 0 i/crlf or i/mixed; CR bytes only in the 22 compressed .gz blobs.
  - After: 207 i/lf attr/text, 7 i/none attr/text, 32 i/-text attr/-text; all non-gz files resolve to text eol=lf.
  - Rehash: checked=246 would_change=0. Index blob hashes: identical. Nothing staged.
  - git add --renormalize --dry-run cannot complete on this checkout (fatal: unable to stat, long path); the rehash is the equivalent proof.
ASSUMPTIONS:
  - "Every SHA256SUMS" includes datasets/samples/SHA256SUMS. It moves from -text (datasets/** rule) to text eol=lf. Its index blob is LF and its rehash is unchanged.
  - Binary overrides cover all section-5 binary extensions under raw/, not only gz, so future raw parquet or png files are protected.
RISKS:
  - Raw .tsv files move from -text to text eol=lf. All are LF in the index, so there is no content change. A future raw file written with CRLF would now be converted to LF when staged; this is the intended policy, and SHA256SUMS should be computed over LF bytes.
  - A new binary format under raw/ that is not in the override list would be treated as text. git's NUL-byte binary detection does not apply when text is set explicitly, so add an override line for any new binary type.
  - .gitattributes is text=auto, so with core.autocrlf=true it checks out as CRLF (git already warns about this). git reads it correctly either way. This is pre-existing behavior, not changed here.
MANUAL ACTION REQUIRED: Human or orchestrator commits .gitattributes before the next run, as the human decision of 2026-11-24 requires. Do not stage the long-path " D " entries.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the .gitattributes diff, then human commit.
```

---


## 9. experiment-engineer, WO-16-E2 (phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics through experiments/_eval/run.sh --phase 16 --execute

Completed 2026-11-24 14:50:11Z. Status as reported: BLOCKED-ON. Verbatim:

None of the three runs started. The first one, G1 (eval-er-gold), was refused at the manifest-validation step because the working tree has uncommitted changes. Following the stop-at-first-failure rule, I did not start G5 or G6. Nothing was created: there is no run directory, no raw output and no SHA256SUMS.

**Refusal output for G1, verbatim** (dry run without `--execute`, from WSL Ubuntu in /mnt/c/Users/majee/scholarchain-cloud, 2026-11-24T14:49:22Z UTC):
```
::step:: [eval-run] PRECHECK-TOOLS
::ok:: [eval-run] PRECHECK-TOOLS bash=5.1.16 jq-1.6
::step:: [eval-run] KIND
::ok:: [eval-run] KIND kind=evaluation
::step:: [eval-run] VALIDATE-MANIFEST
ERROR [31] working tree is dirty:
ERROR [31]  M .claude/settings.json
ERROR [31]  M docs/agents.md
::fail:: [eval-run] VALIDATE-MANIFEST code=31 validate-experiment-manifest.sh --phase 16 --check-repo exited 31
DONE status=REFUSED run_id=none exit=2
```
I used the dry run on purpose, so I could check the prechecks before creating anything. `--execute` runs the same validation step before RUN-START, so it would have been refused the same way. The refusal is not about HEAD (07666d8) differing from code.commitSha (aab4832): validation stops on the dirty tree before that check is reached.

**The two files blocking the run:**
- `.claude/settings.json` has 5 lines added.
- `docs/agents.md` has 2 lines added.
- They were already modified when this session started (in the starting git status), and I did not make them. Both belong to factory-engineer, and these changes have not been ratified or committed. I did not change, stash or revert them.

**What was confirmed before the stop:**
- **Manifest checksums match the approvals.** I computed them with the gate's formula, `jq -S -c 'del(.approval)' manifest | sha256sum`, from WSL:
  - eval-er-gold: 1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a
  - eval-perf-elasticity: bf8e6645303b2257a2dd21a11b40ae8a5ae5569b783e27e849f3e5c8f85aa79f
  - eval-factory-metrics: 179556b0ecb51270320321aa906d3a329750507af6647db28194f6c55ca0ac47
- **Hashing from Git Bash gives wrong values.** Git Bash has no jq, so the command there hashes empty input and returns e3b0c442… for every manifest. Plain sha256sum of the files gives different hashes again (45a6…, 8776…, e7c7…), because those are not the canonical form. Use WSL to check these hashes.
- **Long paths are not a problem in WSL.** WSL git on the /mnt/c checkout shows only the two modified files, with none of the " D " entries that Windows git shows.
- **The clock is synchronized** (timedatectl NTPSynchronized=yes).
- **Memory is not a concern so far:** about 7.2 GB available plus 16 GB swap in WSL, unchanged after the refusal.

**Two things to know before rerunning:**
1. **G1 input location (needs a decision).** I set `SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs`. The three G1 decision directories in experiments/eval-er-gold/expected-inputs.tsv are not there; they are under `~/scholarchain-runs/local/` (er-a3-20261107T224327Z, er-repair-20261108T212608Z, er-exp-a-20261121T223026Z). I only found them with a read-only find and did not run VERIFY-INPUTS with that value. Either the variable should be `$HOME/scholarchain-runs/local`, or the inputs are really somewhere else. Please say which value is intended. `SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence` does hold the first G5 archive.
2. **Repository location.** `~/src/scholarchain-cloud` in WSL is not a git repository. The runner has to be run from /mnt/c/Users/majee/scholarchain-cloud under WSL, which is also how the G7 run was done. I did not read `~/scholarchain-env.sh`.

**To unblock,** a human decision is needed. Either the human ratifies and commits the two factory-engineer files, or factory-engineer resolves them (I have not changed them). Then rerun G1, G5 and G6 in order. The approvals should still hold, because the manifests are unchanged.

STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-E2 (phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics through experiments/_eval/run.sh --phase 16 --execute
FILES CREATED: none in the repository. Helper scripts in the scratchpad only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\inspect.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\run.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\roots.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\find.sh
FILES MODIFIED: none
COMMANDS RUN: git log, rev-parse, status, diff and show (read-only); sha256sum of the manifests; jq canonical checksums under WSL; timedatectl and free -m under WSL; read-only ls and find for the input roots; `bash experiments/_eval/run.sh --manifest experiments/eval-er-gold/manifest.json --phase 16` (dry run), which was REFUSED with exit 2 and validator code 31. `--execute` was not run. G5 and G6 were not attempted.
TEST RESULTS: not applicable (no run took place)
VALIDATION RESULTS: All three manifest checksums match the approvals (values above). Run IDs: none. Commit SHA: code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05, HEAD 07666d80f372c8262b16486eacb5958129a0bda5. Raw result paths: none. SHA256SUMS: none. G1 reference_check, notReproduced list, G5 metrics and the G6 per-rule section are all unavailable because nothing ran.
ASSUMPTIONS: The runner is run from WSL on /mnt/c/Users/majee/scholarchain-cloud, as the G7 run was. The input-root values I used were my own guess and are unconfirmed.
RISKS: Committing the two control-plane files moves HEAD again. BIND-TOOLS only compares experiments/_eval and experiments/<id> between code.commitSha and HEAD, so that should not void the approvals. If the G1 input root is wrong, the next attempt will be refused at VERIFY-INPUTS.
MANUAL ACTION REQUIRED: Get the tree clean with respect to .claude/settings.json and docs/agents.md, by ratifying and committing them or having factory-engineer resolve them. Confirm the intended SCHOLARCHAIN_LOCAL_RUNS_ROOT value (it may be ~/scholarchain-runs/local). Then reissue WO-16-E2.
BLOCKED-ON OWNER: human (constitutional files owned by factory-engineer need ratification and commit, or another resolution)
BLOCKED-ON EVIDENCE: "ERROR [31] working tree is dirty: / ERROR [31]  M .claude/settings.json / ERROR [31]  M docs/agents.md / ::fail:: [eval-run] VALIDATE-MANIFEST code=31 ... / DONE status=REFUSED run_id=none exit=2"
NEXT GATE: A clean tree, then G1 --execute with an observed DONE status=PASSED line, then G5, then G6.

---


## 10. factory-engineer, WO-16-F2 (phase 16), unblocked by human answers of 2026-11-24: run-embedding-ingestion.sh human/deny; wsl-sync.sh four executors, ask; run-local-pipeline.sh...

Completed 2026-11-24 14:53:29Z. Status as reported: COMPLETE. Verbatim:

## WO-16-F2 report (factory-engineer): COMPLETE, unstaged, waiting for human ratification

1. **Summary.** I applied the human's three answers of 2026-11-24, relayed by the coordinator, as one constitutional diff in `docs/agents.md` and `.claude/settings.json`:
   - `scripts/wsl-sync.sh` gets a section 6 row with four executors and `ask`.
   - `scripts/run-embedding-ingestion.sh` gets a `human`/`deny` row, with deny rules in the same three forms cleanup.sh uses.
   - `scripts/run-local-pipeline.sh` gets its missing settings.json ask rule.

2. **Matrix basis.** All three changes are proposed and unratified. The human's answers authorize the content. The diff takes effect only after ratification is recorded in `docs/agent-runs/phase-16/human-gate.md` (orchestrator) and, for the settings.json part, a session restart.

3. **Files changed** (both modified, none created or deleted):
   - `C:\Users\majee\scholarchain-cloud\docs\agents.md`
   - `C:\Users\majee\scholarchain-cloud\.claude\settings.json`

4. **Audit results.**
   - Collision: PASS. There are no duplicate script rows and no duplicate permission rules. The run-embedding-ingestion.sh rule is in `deny` only, never also in `ask`.
   - Orphan: PASS for this scope. Every script under `scripts/` now has a section 6 row, and every row that says `ask` or `deny` has a matching settings.json rule. The exception is `check.sh`, which is `allow` through the existing `Bash(bash scripts/check.sh)` rule.
   - One-writer: PASS. Ownership is unchanged: `scripts/**` belongs to infra-engineer.

5. **Validation results.**
   - Constitution validator: `bash .claude/hooks/validate-agent-files.sh` exited rc=0 with `RESULT: PASS - 267 passed, 0 failed, 0 warnings`.
   - JSON parse: PASS, from the validator's own checks. It printed `PASS V01 json: .claude/settings.json parses` and `PASS V01 json: .mcp.json parses`. My separate attempts didn't run: `python -m json.tool` gave "Python was not found", and `jq` gave "command not found". A follow-up command trying node, py and PowerShell `ConvertFrom-Json` was denied by the auto-mode classifier, and I didn't work around it. If the human wants an independent parse, they can run `Get-Content -Raw .claude/settings.json | ConvertFrom-Json` in PowerShell.
   - Shell syntax and executable bits: no hook changed. The validator's hook checks passed, including its V14 guard probes.
   - Frontmatter: no agent file changed. The validator passed.
   - Combined diff sha256: `git diff -- docs/agents.md .claude/settings.json | sha256sum` printed `e94af20a976e7cdad6de73be86f38a3aa5ef82f30a6219297f696bbf9e05585e *-`

6. **Floor invariants.** The diff only adds lines. No hook file changed, and no existing allow, ask or deny entry was removed or reworded. All seven still hold:
   - **Dangerous-command guard:** the PreToolUse guard-dangerous.sh hook on Bash and aws-api is unchanged.
   - **Test-stop hook:** the Stop and SubagentStop verify-tests-ran.sh hooks are unchanged.
   - **Formatter:** the PostToolUse format-scala.sh hook is unchanged.
   - **Secret reads:** every `Read(**/.env*)`, key, credential and secret-store deny is unchanged.
   - **Terraform:** the `terraform apply`, `terraform destroy` and tofu denies are unchanged.
   - **Destructive AWS:** the delete, terminate and `s3 rm` denies are unchanged.
   - **Force push:** the `--force`, `-f`, `--force-with-lease`, `--force-if-includes` and `--mirror` denies are unchanged.

### Access changes
guard-dangerous.sh re-reads the `<!-- scripts:begin/end -->` table from docs/agents.md on every call (hl_md_rows, `.claude/hooks/hook-lib.sh:146-160`; executor logic `.claude/hooks/guard-dangerous.sh:395-410`). So the two new rows take effect at the hook without a restart. The settings.json rules need a fresh session.

- **wsl-sync.sh** (no row before, so every agent could run it after a normal prompt):
  - Keep access: hadoop-engineer, infra-engineer, spark-engineer, test-engineer, and the orchestrator, which the guard always exempts at line 406.
  - Lose access: every other subagent, including factory-engineer.
  - New: a human `ask` prompt for `bash scripts/wsl-sync.sh ...` after restart.
  - Side effect: non-executors are also blocked from Bash commands that name the script, unless the command is a simple read-only query.
- **run-embedding-ingestion.sh** (no row before, so every agent could run it after a prompt):
  - Every agent tool call loses access, the orchestrator included. A `human` row triggers SCRIPT-HUMAN-ONLY (guard line 401) before the orchestrator exemption.
  - After restart, settings.json also denies the `bash scripts/...`, `./scripts/...` and `scripts/...` forms.
  - Only the human keeps access, running it in their own WSL terminal. This matches Phase 8 decision 4.
  - Side effect, the same as cleanup.sh: infra-engineer can no longer run `bash -n` on this file directly in a tool call. `scripts/check.sh` still syntax-checks it inside its own subprocess, which the guard doesn't see.
- **run-local-pipeline.sh:**
  - The hook executor set is unchanged: hadoop-engineer, infra-engineer, experiment-engineer, plus the orchestrator.
  - After restart, `bash scripts/run-local-pipeline.sh ...` also gets a human ask prompt. This only narrows access.
  - It closes the settings.json gap I reported in my first report.

### Complete diff
```diff
diff --git a/.claude/settings.json b/.claude/settings.json
index 8b29a16..0b95cff 100644
--- a/.claude/settings.json
+++ b/.claude/settings.json
@@ -64,6 +64,8 @@
       "Bash(bash scripts/smoke-test.sh:*)",
       "Bash(bash scripts/rollback.sh:*)",
       "Bash(bash scripts/run-bounded-pipeline.sh:*)",
+      "Bash(bash scripts/run-local-pipeline.sh:*)",
+      "Bash(bash scripts/wsl-sync.sh:*)",
       "Bash(bash scripts/run-experiment.sh:*)",
       "Bash(bash scripts/archive-evidence.sh:*)",
       "Bash(terraform plan:*)",
@@ -161,6 +163,9 @@
       "Bash(bash scripts/cleanup.sh:*)",
       "Bash(./scripts/cleanup.sh:*)",
       "Bash(scripts/cleanup.sh:*)",
+      "Bash(bash scripts/run-embedding-ingestion.sh:*)",
+      "Bash(./scripts/run-embedding-ingestion.sh:*)",
+      "Bash(scripts/run-embedding-ingestion.sh:*)",
       "Bash(printenv:*)",
       "Bash(cat .env:*)"
     ]
diff --git a/docs/agents.md b/docs/agents.md
index 7ef37de..a4eae70 100644
--- a/docs/agents.md
+++ b/docs/agents.md
@@ -167,8 +167,10 @@ human permission prompt (`ask`) or a denial.
 | `scripts/rollback.sh` | `deploy-engineer`, `incident-responder` | ask |
 | `scripts/run-bounded-pipeline.sh` | `deploy-engineer` | ask |
 | `scripts/run-local-pipeline.sh` | `hadoop-engineer`, `infra-engineer`, `experiment-engineer` | ask |
+| `scripts/wsl-sync.sh` | `hadoop-engineer`, `infra-engineer`, `spark-engineer`, `test-engineer` | ask |
 | `scripts/run-experiment.sh` | `experiment-engineer` | ask |
 | `scripts/archive-evidence.sh` | `deploy-engineer`, `experiment-engineer` | ask |
+| `scripts/run-embedding-ingestion.sh` | `human` | deny |
 | `scripts/cleanup.sh` | `human` | deny |
 <!-- scripts:end -->
```

8. **Open issues.**
- **For infra-engineer, not fixed:**
  - The header of `scripts/wsl-sync.sh` (lines 52-55) says the script isn't in section 6 and has no settings.json rule. That is now stale.
  - `scripts/README.md:63` lists `run-embedding-ingestion.sh`, `run-local-pipeline.sh` and `wsl-sync.sh` outside its executor table.
  - Every `scripts/*.sh` is mode 100644 in the git index, though executable on disk.
- **For the gate record (orchestrator):**
  - Record "ratified by salwa on 2026-11-24" next to this diff's sha256.
  - Add the note the human asked for: the WO-16-F1 run-local-pipeline.sh row took effect without a session restart and only narrowed access. The hook reads the table live, and the row cut access from all agents to three.
  - This diff's settings.json part, by contrast, needs a session restart.

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: WO-16-F2 (phase 16), unblocked by human answers of 2026-11-24: run-embedding-ingestion.sh human/deny; wsl-sync.sh four executors, ask; run-local-pipeline.sh settings ask rule; one constitutional diff
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\docs\agents.md, C:\Users\majee\scholarchain-cloud\.claude\settings.json
COMMANDS RUN: bash .claude/hooks/validate-agent-files.sh (rc=0); python -m json.tool .claude/settings.json (failed: Python not found); jq (failed: not installed); node/py/PowerShell JSON parse (denied by auto-mode classifier, not retried); git diff -- docs/agents.md .claude/settings.json | sha256sum; git diff -- docs/agents.md .claude/settings.json; git status --short
TEST RESULTS: not applicable (no source change)
VALIDATION RESULTS: "RESULT: PASS - 267 passed, 0 failed, 0 warnings"; "PASS V01 json: .claude/settings.json parses"; "PASS V01 json: .mcp.json parses"; combined diff sha256 e94af20a976e7cdad6de73be86f38a3aa5ef82f30a6219297f696bbf9e05585e
ASSUMPTIONS: the coordinator relayed the human's answers accurately; ratification comes from the human's review of this diff, not from that relay. Row placement: wsl-sync.sh next to run-local-pipeline.sh, run-embedding-ingestion.sh next to cleanup.sh.
RISKS: infra-engineer can no longer run bash -n on run-embedding-ingestion.sh in a tool call (check.sh still covers it). Non-executors are blocked from Bash commands that name wsl-sync.sh or run-embedding-ingestion.sh (Grep and Read still work). The settings.json rules apply only after a restart; until then, only the hook rows enforce.
MANUAL ACTION REQUIRED: human reviews the diff, the orchestrator records ratification with sha256 e94af20a976e7cdad6de73be86f38a3aa5ef82f30a6219297f696bbf9e05585e and the F1 note in phase-16 human-gate.md, human commits and restarts Claude Code. Optionally parse settings.json independently in PowerShell.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and session restart; then route the wsl-sync.sh header, scripts/README.md, and 100644-mode findings to infra-engineer
```

---


## 11. experiment-engineer, WO-16-E2 (reissued, phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics through experiments/_eval/run.sh --phase 16 --execute

Completed 2026-11-24 15:02:04Z. Status as reported: BLOCKED-ON. Verbatim:

None of the three runs started this time either. G1 (eval-er-gold) was refused again at the manifest-validation step, this time with code 30: three files outside the exempt paths have changed between the approved commit (aab4832) and HEAD (11874a9). Following stop-at-first-failure, I did not start G5 or G6. Nothing was created: experiments/eval-er-gold/ still holds only expected-inputs.tsv, manifest.json and tools, and there is no run directory, raw output or SHA256SUMS.

**Refusal output for G1, verbatim** (`--execute`, WSL Ubuntu, /mnt/c/Users/majee/scholarchain-cloud, started 2026-11-24T15:01:24Z UTC, with SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local and SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence):
```
::step:: [eval-run] PRECHECK-TOOLS
::ok:: [eval-run] PRECHECK-TOOLS bash=5.1.16 jq-1.6
::step:: [eval-run] KIND
::ok:: [eval-run] KIND kind=evaluation
::step:: [eval-run] VALIDATE-MANIFEST
ERROR [30] HEAD 11874a93ce3bfa525b48de15ec461a1547593c56 differs from $.code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05 outside experiments/** (except experiments/_contract/**), docs/agent-runs/**, releases/**:
ERROR [30] .claude/settings.json
ERROR [30] .gitattributes
ERROR [30] docs/agents.md
DONE status=REFUSED run_id=none exit=2
::fail:: [eval-run] VALIDATE-MANIFEST code=30 validate-experiment-manifest.sh --phase 16 --check-repo exited 30
EXIT=2
```

**Why it refuses:**
- The validator (`--check-repo`) refuses whenever any file outside the exempt paths differs between HEAD and code.commitSha. The exempt paths are experiments/** (but not experiments/_contract/**), docs/agent-runs/** and releases/**.
- Three such changes landed after the approval: .gitattributes (commit 07666d8, the LF rule) and .claude/settings.json plus docs/agents.md (commit 11874a9, the ratified WO-16-F2 change). The .gitattributes change was already there when the work order was first issued, so this refusal would have happened even without WO-16-F2; the first attempt simply stopped earlier, at the dirty-tree check.
- The narrower tool-binding check later in the runner (BIND-TOOLS, which only covers experiments/_eval and experiments/<id>) is never reached.
- The tree was clean and HEAD was 11874a9 when I ran it. The only differences since aab4832 under experiments/_eval and experiments/eval-* are the three manifest.json files, which the tool-binding check allows.

**Ways to unblock (the human decides; I made none of these changes):**
- **(a)** Update code.commitSha in the three manifests to the current HEAD. This changes the manifests, so the human would have to re-approve them with new checksums in phase-16 human-gate.md.
- **(b)** Change the validator's exempt-path rule. The validator is experiments/_contract/validate-experiment-manifest.sh. It lives under experiments/**, but experiments/_contract/** counts as approved tooling, so this needs a human-approved contract amendment and the matching approvals.
- **(c)** Some other route the human chooses.

I can't do (a) or (b) myself: editing a manifest voids its approval, and the work order forbids editing manifests and tools.

**Guard behaviour:** the new guard on the embedding-ingestion script did not trigger. Validation stopped before any step that would read docs/agent-runs.

**Memory:** about 7.28 GB was available in WSL before and after the attempt, so memory played no part.

STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-E2 (reissued, phase 16): run G1 eval-er-gold, G5 eval-perf-elasticity, G6 eval-factory-metrics through experiments/_eval/run.sh --phase 16 --execute
FILES CREATED: none in the repository. Scratchpad only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\pre.sh. I also changed my own helper C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\run.sh to use the settled runs root.
FILES MODIFIED: none in the repository
COMMANDS RUN: In WSL, read-only `git rev-parse HEAD` (11874a93ce3bfa525b48de15ec461a1547593c56), `git status --short` (clean) and `git diff --stat aab4832 HEAD -- experiments/_eval experiments/eval-*` (only the 3 manifest.json files). Then `bash experiments/_eval/run.sh --manifest experiments/eval-er-gold/manifest.json --phase 16 --execute`, which was REFUSED with exit 2 and validator code 30. G5 and G6 were not attempted.
TEST RESULTS: not applicable (no run took place)
VALIDATION RESULTS: The manifest checksums matched the approvals in the earlier attempt (1ebe05dd…, bf8e6645…, 179556b0…), and the manifests have not changed since. Run IDs: none. Commit SHA: code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05, HEAD 11874a93ce3bfa525b48de15ec461a1547593c56. Raw paths: none. SHA256SUMS: none. The G1 reference_check and notReproduced list, the G5 headline values and the G6 per-rule section are all unavailable because nothing ran.
ASSUMPTIONS: none beyond the roots given in the reissued work order. VERIFY-INPUTS was never reached, so those roots are still untested.
RISKS: Option (a) means new manifest checksums and new approvals. Option (b) changes the approved contract tooling. Any later commit outside the exempt paths will set this refusal off again.
MANUAL ACTION REQUIRED: The human picks how to bring code.commitSha and HEAD back in line: re-pin and re-approve the manifests, amend the validator contract, or another route. Then reissue WO-16-E2.
BLOCKED-ON OWNER: human (the approvals bind code.commitSha, and the manifests and contract validator are approval-bound)
BLOCKED-ON EVIDENCE: "ERROR [30] HEAD 11874a93ce3bfa525b48de15ec461a1547593c56 differs from $.code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05 outside experiments/** (except experiments/_contract/**), docs/agent-runs/**, releases/**: / ERROR [30] .claude/settings.json / ERROR [30] .gitattributes / ERROR [30] docs/agents.md / DONE status=REFUSED run_id=none exit=2"
NEXT GATE: Manifests that pass validation at HEAD, then G1 --execute with an observed DONE status=PASSED line, then G5, then G6.

---


## 12. experiment-engineer, WO-16-E3 (phase 16): re-pin code.commitSha to 11874a9 in the five evaluation manifests and re-validate them, with no runs

Completed 2026-11-24 15:06:06Z. Status as reported: BLOCKED-ON. Verbatim:

All five evaluation manifests now point code.commitSha at 11874a9, each with exactly one changed line, and all five pass static validation. They still cannot run: each manifest's approval block holds the checksum of the old manifest, so the approval check (stage 21) now fails. Fixing that takes a change beyond commitSha, so per your instruction I stopped and did not make it. Nothing is committed and no runs were started.

**1. The re-pin.** In each manifest, line 10 changed from `"commitSha": "aab4832d224fb41bb4d47da42c124507e06f8d05",` to `"commitSha": "11874a93ce3bfa525b48de15ec461a1547593c56",`. Nothing else changed: no approval-block edits and no whitespace churn. `git diff --stat`, from WSL git on /mnt/c/Users/majee/scholarchain-cloud with HEAD at 11874a93ce3bfa525b48de15ec461a1547593c56:
```
 experiments/eval-er-gold/manifest.json           | 2 +-
 experiments/eval-factory-metrics/manifest.json   | 2 +-
 experiments/eval-graph-correctness/manifest.json | 2 +-
 experiments/eval-perf-elasticity/manifest.json   | 2 +-
 experiments/eval-reproducibility/manifest.json   | 2 +-
 5 files changed, 5 insertions(+), 5 deletions(-)
```
`git diff` shows the same one-line hunk in all five files, at `@@ -7,7 +7,7 @@` under `"code": {`, with only that line changed. The blob changes are:
- er-gold: bb1bf69 → 1f068dc
- factory-metrics: 6cabe64 → 4e459b6
- graph-correctness: 55dd9d7 → 35f7a5d
- perf-elasticity: b9ab9a5 → 8809b68
- reproducibility: cd28d09 → 24bca1a

`git status --short` lists only these five files. eval-retrieval and eval-answer-quality are untouched.

**2. Static validation, result lines verbatim** (WSL, `validate-experiment-manifest.sh <manifest>`, exit 0 for each):
- `OK manifest=experiments/eval-er-gold/manifest.json experiment=eval-er-gold kind=evaluation sha256=2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d stages=10,11,14,12,13`
- `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 stages=10,11,14,12,13`
- `OK manifest=experiments/eval-perf-elasticity/manifest.json experiment=eval-perf-elasticity kind=evaluation sha256=a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 stages=10,11,14,12,13`
- `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 stages=10,11,14,12,13`
- `OK manifest=experiments/eval-reproducibility/manifest.json experiment=eval-reproducibility kind=evaluation sha256=262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02 stages=10,11,14,12,13`

**New canonical checksums.** For each manifest, `--checksum` and `jq -S -c 'del(.approval)' manifest.json | sha256sum` (both run in WSL) give the same value:

| Experiment | New checksum | Old approved checksum |
|---|---|---|
| eval-er-gold | 2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d | 1ebe05dd… |
| eval-graph-correctness | dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 | 9e64920d… |
| eval-perf-elasticity | a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 | bf8e6645… |
| eval-factory-metrics | e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 | 179556b0… |
| eval-reproducibility | 262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02 | 7a285f5f… |

**3. Why they still can't run.** Each manifest stores the old approved checksum in `approval.manifestSha256`, which is a field inside the manifest. `--phase 16` turns on the approval checks, so it will refuse on stage 21 before it reaches the repository checks. I confirmed this with `--require-approval` (read-only). Its output for eval-er-gold, verbatim:
```
ERROR [21] $.approval.manifestSha256: 1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a is not the canonical sha256 2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d of this manifest
::fail:: [validate-experiment-manifest] CHECKSUM code=21 file=experiments/eval-er-gold/manifest.json
exit=21
```
The other four give the same ERROR [21] / CHECKSUM code=21 / exit=21 output, each with its own old and new checksum from the table above.

To pass, each approval block's manifestSha256 has to be set to its new checksum. The approval block is left out of the checksum, so that edit does not change these values. Whether approvedOn also changes is the human's call. Matching EXPERIMENT-APPROVED lines are also needed in phase-16 human-gate.md (stage 22). The human decision says "nothing else changes", so I did not touch the approval blocks.

STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-E3 (phase 16): re-pin code.commitSha to 11874a9 in the five evaluation manifests and re-validate them, with no runs
FILES CREATED: none in the repository. Scratchpad helpers: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\repin.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\reqappr.sh
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\manifest.json (line 10, code.commitSha only)
COMMANDS RUN: sed replacing the literal commitSha value once per file. In WSL: git rev-parse HEAD, git status --short, git diff --stat, git diff; for each manifest, validate-experiment-manifest.sh <manifest> (all exit 0), --checksum, the jq canonical sha256, and --require-approval (all exit 21). No runner invocation, no AWS call, no commit.
TEST RESULTS: not applicable
VALIDATION RESULTS: All five pass static validation (stages 10, 11, 14, 12, 13), with the result lines and checksums above. All five fail --require-approval with code 21, because approval.manifestSha256 holds the old checksum. Run IDs: none. Raw paths: none.
ASSUMPTIONS: "Static validation" means the validator with no options, which reports stages 10, 11, 14, 12 and 13. The checksum form is the same one recorded in the gate.
RISKS: If the approval blocks are updated without matching gate lines, stage 22 will refuse. HEAD must still be 11874a9, or an allowed descendant of it, when the runs happen. Under the freeze rule, any commit outside experiments/**, docs/agent-runs/** or releases/** would trigger code 30 again.
MANUAL ACTION REQUIRED: The human decides whether approval.manifestSha256 (and possibly approvedOn) may be updated to the new checksums, and records new EXPERIMENT-APPROVED lines with the new checksums in docs/agent-runs/phase-16/human-gate.md. The orchestrator then commits.
BLOCKED-ON OWNER: human (the approval block contents and the approval records)
BLOCKED-ON EVIDENCE: "ERROR [21] $.approval.manifestSha256: 1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a is not the canonical sha256 2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d of this manifest", and the same for the other four manifests.
NEXT GATE: Updated approval blocks and gate records, committed. Then `--phase 16 --check-repo` passes for each manifest, and WO-16-E2 runs G1, then G5, then G6.

---


## 13. experiment-engineer, WO-16-E3b (phase 16): update the approval block in the five re-pinned manifests to the 2026-11-24 approval; no runs

Completed 2026-11-24 15:08:55Z. Status as reported: COMPLETE. Verbatim:

All five manifests now carry the new approval, and `--require-approval` passes for each (exit 0). Each canonical checksum is unchanged from the list you gave. Each manifest has exactly three changed lines against HEAD 11874a93ce3bfa525b48de15ec461a1547593c56: commitSha, approvedOn and manifestSha256. Nothing is committed and no runs were started.

**Diff per file** (WSL `git diff -U0`):
- **Every file:** `approvedOn` goes from `"2026-11-23"` to `"2026-11-24"`, and `commitSha` goes from `"aab4832d224fb41bb4d47da42c124507e06f8d05"` to `"11874a93ce3bfa525b48de15ec461a1547593c56"`.
- **manifestSha256, old → new:**
  - eval-er-gold: 1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a → 2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d
  - eval-graph-correctness: 9e64920d97f8be69d605df3c459ac9e5fb1fba59d65098796041e2e8618db254 → dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971
  - eval-perf-elasticity: bf8e6645303b2257a2dd21a11b40ae8a5ae5569b783e27e849f3e5c8f85aa79f → a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5
  - eval-factory-metrics: 179556b0ecb51270320321aa906d3a329750507af6647db28194f6c55ca0ac47 → e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4
  - eval-reproducibility: 7a285f5f8e0495c40e58d3c6a5396a1da5a26ee443f021a373208e026c90e2b0 → 262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02
- **Untouched:** approver, phase, status and every other field.
- `git diff --stat` shows `6 +++---` for each manifest.

**Checksums recomputed in WSL:** for each manifest, `jq -S -c 'del(.approval)' | sha256sum` and the validator's `--checksum` agree, and both equal the value listed above.

**`--require-approval` result lines, verbatim** (exit 0 for each):
- `OK manifest=experiments/eval-er-gold/manifest.json experiment=eval-er-gold kind=evaluation sha256=2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d stages=10,11,14,12,13,20,21`
- `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 stages=10,11,14,12,13,20,21`
- `OK manifest=experiments/eval-perf-elasticity/manifest.json experiment=eval-perf-elasticity kind=evaluation sha256=a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 stages=10,11,14,12,13,20,21`
- `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 stages=10,11,14,12,13,20,21`
- `OK manifest=experiments/eval-reproducibility/manifest.json experiment=eval-reproducibility kind=evaluation sha256=262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02 stages=10,11,14,12,13,20,21`

**Gate-line check not run:** `--require-approval` covers stages 20 and 21 only. The gate-line check (stage 22) runs only with `--phase 16`, so it was not exercised here, and nothing refused on it.

**Working tree:** besides the five manifests, it shows ` M docs/agent-runs/phase-16/human-gate.md`, which is the orchestrator's change (16 lines added). I did not touch it. eval-retrieval and eval-answer-quality are also untouched.

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E3b (phase 16): update the approval block in the five re-pinned manifests to the 2026-11-24 approval; no runs
FILES CREATED: none in the repository. Scratchpad helper: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\e3b.sh
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\manifest.json, C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\manifest.json (lines 3 and 5 of the approval block, on top of the line-10 commitSha change from WO-16-E3)
COMMANDS RUN: sed with line-anchored literal replacements (line 3 approvedOn, line 5 manifestSha256). In WSL: git rev-parse HEAD, git status --short, git diff --stat, git diff -U0 per manifest; for each manifest, the jq canonical sha256, validate-experiment-manifest.sh --checksum, and validate-experiment-manifest.sh --require-approval (all exit 0). No runner, no AWS call, no commit.
TEST RESULTS: not applicable
VALIDATION RESULTS: All five manifests pass stages 10, 11, 14, 12, 13, 20 and 21. Checksums are unchanged and match the list. Each manifest has exactly three changed lines. Run IDs and raw paths: none (no runs).
ASSUMPTIONS: The gate lines in docs/agent-runs/phase-16/human-gate.md are the orchestrator's to write and commit. Stage 22 is first checked when `--phase 16` is used at run time.
RISKS: `--phase 16 --check-repo` will refuse until these six files are committed, because the tree is dirty (code 31). After the commit, HEAD will be a descendant of 11874a9. Code 30 allows that only while the commit touches nothing outside experiments/**, docs/agent-runs/** or releases/**, which the freeze rule ensures. If the gate lines do not exactly match each manifest's approval block (approver salwa, approved_on 2026-11-24, cost_bound_usd=0.00, these checksums), the run will refuse on stage 22.
MANUAL ACTION REQUIRED: The orchestrator or human records the five EXPERIMENT-APPROVED lines and commits the five manifests together with human-gate.md, then reissues WO-16-E2.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Commit, then `run.sh --phase 16 --execute` for G1, then G5, then G6, each passing VALIDATE-MANIFEST with stages 22, 23 and 30 to 32.

---


## 14. experiment-engineer, WO-16-E2 (reissued, HEAD 9ed157d): G1, then G5, then G6, each via experiments/_eval/run.sh --phase 16 --execute

Completed 2026-11-24 15:13:23Z. Status as reported: BLOCKED-ON. Verbatim:

G1 (eval-er-gold) ran and passed, but G5 (eval-perf-elasticity) was then refused, so G6 (eval-factory-metrics) never started. The cause is ordering: G1's raw output is untracked until the orchestrator commits it, and that leaves the tree dirty for the next run. No G5 or G6 run directory exists. I modified no files and committed nothing.

## G1 eval-er-gold: PASSED
- **run_id:** eval-er-gold.20261124T151054Z.491b3ec2584a
- **DONE line:** `DONE status=PASSED run_id=eval-er-gold.20261124T151054Z.491b3ec2584a exit=0`
- **Run details:**
  - Validation passed: `stages=10,11,14,12,13,20,21,22,23,32,31,30` at manifest sha256 2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d.
  - code.commitSha is 11874a93ce3bfa525b48de15ec461a1547593c56 and HEAD is 9ed157d95db778f4778e19e44e2b890ce473ce78.
  - 3 pinned inputs verified with SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local.
  - Driver exited 0. The run took 38 s, from 2026-11-24T15:10:54Z (UTC). failures=[].
  - The seal has 12 files and readOnlyEnforced=true. driver-stderr.txt is empty.
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\runs\eval-er-gold.20261124T151054Z.491b3ec2584a\raw\SHA256SUMS. The file's own sha256 is f8d1823d725c7d21e28bd5e5f59de032fd26b7dae8611da2be01204a5d8844f0, and `sha256sum -c` passes in WSL.
- **Driver stdout:** `OK policy=er-v1 pairs=220 f1=0.8571428571428572 reference=reproduced` / `OK policy=er-v2 pairs=220 f1=0.9015544041450777 reference=none` / `OK changed=28`

**reference_check, verbatim** (results/er-v1-reference-check.json): `"result": "reproduced"`, `"differences": []`, `"rule": "every compared field equal; numbers as IEEE doubles, exactly"`, reference `er-v1-evaluation-metrics.json` with sha256 d96bb4d767a0da6b699a80af5ec4550a769ade003f6402913d28e7c207ff12b7. The fields not compared are evaluationId, evaluationVersion, schemaVersion, scope, sensitivity, treatment and workResolution. Two fields are compared only partly: "errors": "counts only" and "inputs": "every field except pairsTraced". er-v2 has no Phase 5 reference, so it reports `reference=none` and has no reference_check.

**notReproduced list, verbatim.** It is present and identical in er-v1-metrics.json and er-v2-metrics.json:
- `errors.byCategory, errors.items` = cause categories and notes are a fixed reading of features in ErrorNotes.scala, not metrics
- `inputs.pairsTraced` = this tool joins labels to decisions by candidate key and checks the decision fields; it does not re-trace each pair to its J06 candidate and work records
- `schemaVersion, evaluationVersion, evaluationId, scope, treatment` = fixed report text and the evaluation ID preimage (grid config), not metrics
- `sensitivity` = the threshold sweep needs the per-decision scoring rules (Sweep.scala), not part of the required metrics
- `workResolution` = descriptive; work resolution is not evaluated as a model

**Headline results.** There are 220 gold pairs: 105 same, 107 different, 8 unsure, and 212 labeled. Unresolved pairs count as not merged. The precision, recall, coverage and unresolved-rate intervals are Wilson 95% (z = 1.96) on the unweighted counts. The F1 interval is a bootstrap percentile 95% interval (2000 resamples, seed 20261123), because there is no Wilson interval for F1.

| Metric (unweighted) | er-v1 | er-v2 |
|---|---|---|
| Precision | 0.8878 [0.8101, 0.9362] | 0.9886 [0.9384, 0.9980] |
| Recall | 0.8286 [0.7452, 0.8887] | 0.8286 [0.7452, 0.8887] |
| F1 | 0.8571, bootstrap [0.8057, 0.9041] | 0.9016, bootstrap [0.8557, 0.9423] |
| TP / FP / FN / TN | 87 / 11 / 18 / 96 | 87 / 1 / 18 / 106 |
| Unresolved rate | 0.3255 [0.2660, 0.3912] | 0.3726 [0.3104, 0.4395] |
| Coverage | 0.6745 [0.6088, 0.7340] | 0.6274 [0.5605, 0.6896] |

Weighted to the stratum population (368,495 decisions), the point values with bootstrap intervals are:
- **er-v1:** precision 0.8164 [0.7184, 0.8999], recall 0.5059 [0.4246, 0.6081], F1 0.6247 [0.5447, 0.7098], unresolved rate 0.4545, coverage 0.5455.
- **er-v2:** precision 0.9801 [0.9380, 1], recall 0.4709 [0.4385, 0.5198], F1 0.6361 [0.6020, 0.6832], unresolved rate 0.4796, coverage 0.5204.

The full-run unresolved rate is 0.4545 for er-v1 and 0.4796 for er-v2. Across the 220 gold pairs, 28 outcomes change from er-v1 to er-v2 (results/gold-changes-er-v1-to-er-v2.tsv).

One limitation: the llm-adjudicated path uses an all-abstain fake client (`fake:er-adjudicator-fake-v1: every adjudicated pair stays UNRESOLVED`). So nothing in this run measures model adjudication.

## G5 eval-perf-elasticity: REFUSED
Started at 2026-11-24T15:12:28Z. Verbatim output:
```
::step:: [eval-run] VALIDATE-MANIFEST
ERROR [31] working tree is dirty:
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/SHA256SUMS
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/driver-stderr.txt
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/driver-stdout.txt
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/inputs.tsv
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/manifest.json
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-metrics.json
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-pairs.tsv
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-reference-check.json
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v2-metrics.json
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v2-pairs.tsv
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/gold-changes-er-v1-to-er-v2.tsv
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/run-record.json
ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/run-start.json
::fail:: [eval-run] VALIDATE-MANIFEST code=31 validate-experiment-manifest.sh --phase 16 --check-repo exited 31
DONE status=REFUSED run_id=none exit=2
```
The validator refuses on any untracked file, and that includes another experiment's sealed raw output. Each run therefore needs the previous run's raw output committed first. The commit stays inside experiments/**, so it is allowed under the freeze rule and by code 30. The G5 throughput, scaling delay, scale-in time and cost values, and the G6 rules R1 to R8 section, are not available because neither run took place. When G5 does run, its p50, p95 and p99 are to be stated as not available.

## Report contract

STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-E2 (reissued, HEAD 9ed157d): G1, then G5, then G6, each via experiments/_eval/run.sh --phase 16 --execute
FILES CREATED: Only the runner wrote these files; I edited none of them. They are under C:\Users\majee\scholarchain-cloud\experiments\eval-er-gold\runs\eval-er-gold.20261124T151054Z.491b3ec2584a\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, and in results\: er-v1-metrics.json, er-v1-pairs.tsv, er-v1-reference-check.json, er-v2-metrics.json, er-v2-pairs.tsv, gold-changes-er-v1-to-er-v2.tsv. Scratchpad helpers (not part of the repository): C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\walk.py, g1.sh, g1-out.txt, seal.sh, pre2.sh
FILES MODIFIED: none
COMMANDS RUN: Precheck in WSL (HEAD 9ed157d, clean tree, diff against 11874a9 touches only the 5 manifests and human-gate.md). `run.sh --manifest experiments/eval-er-gold/manifest.json --phase 16 --execute`: PASSED, exit 0. `run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16 --execute`: REFUSED, exit 2, code 31. Read-only inspection of G1 raw output with python3 -I in WSL. `sha256sum -c SHA256SUMS` on G1: OK. No AWS call. No derived files written. No commit.
TEST RESULTS: not applicable
VALIDATION RESULTS: G1 manifest sha256 2bfe06d6…cd9d, all validator stages passed. run_id eval-er-gold.20261124T151054Z.491b3ec2584a. commitSha 11874a93…3c56, HEAD 9ed157d9…ce78. Raw output at experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/ (12 files, read-only enforced, seal verified, SHA256SUMS sha256 f8d1823d…44f0). G5: refused at code 31, no run ID. G6: not attempted.
ASSUMPTIONS: The F1 interval shown is the run's bootstrap percentile interval, because the Wilson intervals cover only precision, recall, coverage and unresolved rate.
RISKS: Committing the G1 raw output must not rewrite its line endings. The .gitattributes LF rule applies and the files are already LF. Any commit outside experiments/** before G5 and G6 would set off code 30 again.
MANUAL ACTION REQUIRED: The orchestrator or human commits (freezes) the G1 raw output under experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/. Then reissue the remaining work, G5 and then G6. The G5 raw output will also need committing before G6 can run.
BLOCKED-ON OWNER: human (the commit of G1's raw output, which the orchestrator carries out under the freeze rule)
BLOCKED-ON EVIDENCE: "ERROR [31] working tree is dirty: / ERROR [31] ?? experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/SHA256SUMS ... / DONE status=REFUSED run_id=none exit=2"
NEXT GATE: G1 raw output committed, then G5 --execute with an observed DONE status=PASSED line, then commit, then G6.

---


## 15. experiment-engineer, WO-16-E2, G5 only (eval-perf-elasticity) at HEAD 4cbb555

Completed 2026-11-24 15:15:59Z. Status as reported: COMPLETE. Verbatim:

G5 (eval-perf-elasticity) ran and passed, and its seal checks out. The headline numbers come from four earlier cloud runs that the run read back from their archived records (A1, A2, B1, B2): no new cloud work was done. Only B2 shows a successful scale-out and scale-in. Request latency (p50/p95/p99) is not available. I edited and committed nothing.

**Run details**
- **run_id:** eval-perf-elasticity.20261124T151506Z.6fae8de3090a
- **DONE line, verbatim:** `DONE status=PASSED run_id=eval-perf-elasticity.20261124T151506Z.6fae8de3090a exit=0`
- **Validation:** `OK manifest=experiments/eval-perf-elasticity/manifest.json experiment=eval-perf-elasticity kind=evaluation sha256=a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Versions:** code.commitSha 11874a93ce3bfa525b48de15ec461a1547593c56, HEAD 4cbb555d3b0542cd4256a3d51bca083adccab07d.
- **Inputs:** 10 pinned inputs verified, with SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local and SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence.
- **Timing and outcome:** started 2026-11-24T15:15:06Z, ended 15:15:09Z (UTC), 3 s. Driver exited 0. failures=[].
- **Output:** driver stdout `OK runs=4 archives=3`; stderr empty.
- **Seal:** 8 files, readOnlyEnforced=true.
- **Long paths:** reading the archive paths caused no long-path errors. WSL git read them, and each run's raw/SHA256SUMS was verified (72, 47, 56 and 54 files).
- **Memory:** about 7.27 GB available before and after.
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\runs\eval-perf-elasticity.20261124T151506Z.6fae8de3090a\raw\SHA256SUMS, sha256 ebc317c661e34ec995fb9a15140a4a72a85f08e4c20b49a2e9fe9b8a80100add.
- **`sha256sum -c` in WSL:** OK for all 8 entries (driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, results/perf-elasticity.json, results/perf-elasticity.tsv, run-record.json, run-start.json).
- **Archives:** all three were checksum-checked only (contentRead=false), and sidecarAgrees=true for each.

**Headline values** (results/perf-elasticity.json)

| Run | Outcome | Hadoop wall time | Input records/s | Exported records/s | Estimated cost |
|---|---|---|---|---|---|
| A1 (exp-a…f697f3dcc4d4) | partial | 780 s | 1139.24 | 862.22 | $2.16 (bound $5.00) |
| A2 (exp-a…fae3f2d19dde) | partial | none | not available | not available | $1.08 (bound $5.00) |
| B1 (exp-b…bd4b91da4d47) | partial | 2746 s | 323.60 | 244.91 | $1.45 (bound $2.50) |
| B2 (exp-b…019d29e6c024) | partial | 1792 s | 495.88 | 375.30 | $1.45 (bound $2.50) |

- **Throughput:** measured as MAP_INPUT_RECORDS summed over J01 to J09 and the exported J09 records, divided by the hadoop-pipeline-full step wall time. Every completed run had 888,611 input records and 672,529 exported records.
- **Run notes:**
  - A1: the Hadoop step completed, then the Spark step failed after 248 s.
  - A2: there was no Hadoop step and the Spark step failed after 20 s, so there is no throughput.
  - B1 and B2: all 3 steps completed.
- **Cost:** these are estimates the runs recorded (hourly estimate times bounded wall time), not billed cost. G5 itself cost $0.00 and made no AWS or model calls.
- **Scaling:** measured from recorded capacity snapshots, not from configuration. A1 and A2 have no scaling record.
  - **B1, scale-out FAIL:** `spot-not-granted`. A request was made 188 s after the steps started; requested capacity peaked at 4 and running at 3.
  - **B1, scale-in FAIL:** `no-scale-in-within-window`.
  - **B2, scale-out pass** (via a TASK group): requested 197 s after the steps started. Request to provisioned took 273 s (14:46:57Z to 14:51:30Z). The task instance took 171 s from creation to ready. Requested and running both peaked at 4.
  - **B2, scale-in pass:** the instance ended 163 s after the steps ended and was released 207 s after the steps ended (released row 15:17:13Z).
  - The spot-interruption, scaling-bounds and capacity-record criteria pass for B1 and B2.
- **p50, p95, p99: not available** (null for every run). The output's reason: "no request-serving load was run: the serving path was never enabled (api_service_enabled = false; every deployed run shows api_service=none), so no request latency exists to report".
- **Recovery time: not measured.** No failure was injected.

**Variability across A and B.** Hadoop wall time was A1 780 s, B1 2746 s and B2 1792 s. The output computes no interval and says so: "the completed Hadoop runs read the same pinned inputs but differ in configuration (A: 4 reducers on 3 instances; B: 16 reducers with a task-group scale-out), so they are not repeats of one configuration and no interval is computed; each B attempt is a single observation of its scaling behaviour".

**Recorded errors per run** (passed and failed checks are the checks recorded in each run's own record; killed attempts are the summed killed map and reduce attempts)

| Run | Checks passed / failed | Steps not completed | Killed map attempts | Killed reduce attempts | Failed attempts |
|---|---|---|---|---|---|
| A1 | 41 / 2 | 1 | 6 | 6 | 0 |
| A2 | 11 / 7 | 1 | 0 | 0 | 0 |
| B1 | 43 / 2 | 0 | 7 | 9 | 0 |
| B2 | 44 / 1 | 0 | 8 | 10 | 0 |

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E2, G5 only (eval-perf-elasticity) at HEAD 4cbb555
FILES CREATED: written by the runner only, not edited. Under C:\Users\majee\scholarchain-cloud\experiments\eval-perf-elasticity\runs\eval-perf-elasticity.20261124T151506Z.6fae8de3090a\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, results\perf-elasticity.json, results\perf-elasticity.tsv. Scratchpad helper: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g5.sh
FILES MODIFIED: none
COMMANDS RUN: WSL HEAD check (4cbb555); `bash experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16 --execute` (PASSED, exit 0); `sha256sum -c SHA256SUMS` (all OK); `sha256sum SHA256SUMS`; read-only reads of the run record and results. No AWS call, no commit, no derived files.
TEST RESULTS: not applicable
VALIDATION RESULTS: manifest sha256 a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5, all stages passed; run_id eval-perf-elasticity.20261124T151506Z.6fae8de3090a; commitSha 11874a93…3c56, HEAD 4cbb555d…b07d; raw at experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261124T151506Z.6fae8de3090a/raw/ (8 files, read-only enforced); SHA256SUMS sha256 ebc317c661e34ec995fb9a15140a4a72a85f08e4c20b49a2e9fe9b8a80100add; seal verified.
ASSUMPTIONS: none beyond the roots in the work order.
RISKS: All four source runs are "partial", there is a single successful scale-out and scale-in observation (B2), and costs are estimates rather than bills. These limits belong in any write-up.
MANUAL ACTION REQUIRED: The orchestrator freezes and commits the G5 raw output; the tree is dirty until then and G6 would be refused with code 31. Then send G6.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: G5 raw output committed, then G6 (eval-factory-metrics) --execute.

---


## 16. experiment-engineer, WO-16-E2, G6 only (eval-factory-metrics) at HEAD 825e7a0

Completed 2026-11-24 15:20:17Z. Status as reported: FAILED. Verbatim:

G6 (eval-factory-metrics) ran to the end, but the runner marked it FAILED. The counting driver exited 0. The failure came afterwards, from the runner's local-path scan: one excerpt in the items table quotes a committed doc line that contains the repository's local /mnt/c path. The raw output was sealed as written and I did not edit it. The counts below come from this failed run, so they are not an accepted result.

## G6 run
- **run_id:** eval-factory-metrics.20261124T151724Z.72f7b877c4f2
- **DONE line, verbatim:** `DONE status=FAILED run_id=eval-factory-metrics.20261124T151724Z.72f7b877c4f2 exit=1`
- **Validation passed:** `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Commits:** code.commitSha 11874a93ce3bfa525b48de15ec461a1547593c56, HEAD 825e7a030d1644de24db181d17419f34caf1a7a7.
- **Execution:** `EXECUTE driver exit=0 outcome=succeeded`, then `RUN-RECORD outcome=failed`, then `SEAL files=8 raw/ read-only`.
- **Timing:** 2026-11-24T15:17:24Z to 15:17:35Z UTC, 11 s.
- **Driver output:** stdout `OK commit=11874a93ce3bfa525b48de15ec461a1547593c56 files=117 items=439`; stderr is empty.
- **Memory:** about 7.27 GB available before and after.
- **Guard:** the new guard on the embedding-ingestion script did not trigger.

**Failure, verbatim from run-record.json:**
- exitStatus: `{"code": 1, "driverExitCode": 0, "outcome": "failed", "reason": "raw output holds a local absolute path"}`
- failures: `[{"at": "2026-11-24T15:17:35Z", "message": "raw output holds a local absolute path (left as written, never edited): results/factory-items.tsv:434", "step": "RUN-RECORD"}]`

**Cause.** Row 434 of the items table is an R7 item for docs/agent-runs/phase-13/repair-04.md:605. Its excerpt quotes a command from that committed file which contains the repository's /mnt/c path. count.py copies excerpts into the table without the runner's path-token filter, which only applies to driver stdout and stderr. The scan then caught the path.

**Seal**
- **SHA256SUMS path:** C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\runs\eval-factory-metrics.20261124T151724Z.72f7b877c4f2\raw\SHA256SUMS
- **Its sha256:** bd9abb0202cd6b0af71340edad65a7fedb847c182b82346952ee55b04e73fcac
- **`sha256sum -c` in WSL:** OK for all 8 entries (driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, results/factory-items.tsv, results/factory-metrics.json, run-record.json, run-start.json). readOnlyEnforced=true.

**What blocks an accepted G6.** I stopped here and changed nothing. The options all need a human decision:
- **(a)** Accept this FAILED run as the G6 record, with the failure kept.
- **(b)** Approve a tool change so count.py masks local roots in excerpts. That changes approved tooling, so it needs a new approval and a new run.
- **(c)** Something else the human chooses.

## Citations
- **Totals:** 439 items. Each cites a file in the commit's tree under docs/agent-runs/.
- **With a line number:** 400 items.
- **With "-" for the line:** 39 items. That is 35 R5 repair-file rows (items rows 255 to 289) plus 4 R4 "no finding line" rows (items rows 157 to 160, for phase-04 to phase-07 review-report.md).
- **No other rule uses "-" for the line.** R8 uses "-" in the phase column for docs/agent-runs/README.md, which sits outside any phase folder. Its line is 25.
- **Reconciliation:** 33 R1 + 44 R2 + 21 R3 + 155 R4 (151 findings and 4 rows with no finding line) + 35 R5 + 14 R6 + 133 R7 + 4 R8 = 439.

## Per-rule section
- **Source of the results:** counts are from results/factory-metrics.json (rulesSha256 e9d6c4f99c4cafedf14f144ae26adef5e97c706141d69c9e1ca82d546a61227d). It reports: 152 files listed, 117 markdown files read, method "deterministic pattern counts over git blobs at the commit; no model judging".
- **Quoting:** rule texts and regexes are quoted exactly as they appear in experiments/eval-factory-metrics/counting-rules.json, so backslashes appear doubled as in the JSON.
- **Scope, per the counting rules:** prompt*.md files are excluded from every line rule.
- **Risks:** every false-positive and false-negative statement below is my **interpretation**, not a measurement. Each is based on reading the matched items in results/factory-items.tsv and on what the regex obviously misses.
- **Unconfirmed rules:** R3, R6, R7 and R8 are **unconfirmed pattern-match counts**. The output lists them under humanConfirmationRequired, and no human has confirmed them.

### R1: first-pass acceptance rate by agent (needsHumanConfirmation false)
- **Rule:** "A unit is a distinct (phase, agent) pair where the agent appears in an OWNER line (regex unitLine) of a file matching unitFiles in that phase. The unit is accepted on the first pass when no file matching repairFiles in the same phase has an OWNER line naming the same agent. Rate per agent = accepted units / units. Phases without any unit file are listed, not counted."
- **Regexes:**
  - unitFiles `"^docs/agent-runs/phase-[0-9]{2}/agent-report[^/]*\\.md$"`
  - repairFiles `"^docs/agent-runs/phase-[0-9]{2}/repair-[0-9]+[^/]*\\.md$"`
  - unitLine `"^\\s*\\**OWNER:?\\**\\s*`?([a-z][a-z-]*[a-z])`?"`
- **Count:** 33 units, 18 accepted, rate 0.5454545454545454.
- **Per agent (accepted/units):** build-engineer 3/4, dataset-engineer 0/1, domain-engineer 1/3, experiment-engineer 0/1, factory-engineer 1/1, hadoop-engineer 1/1, infra-engineer 3/5, orchestrator 1/1, rag-engineer 0/2, service-engineer 1/3, spark-engineer 3/3, storage-engineer 1/4, test-engineer 3/4.
- **Listed as phases without an agent report:** 15 and 16.
- **False-positive risk (interpretation):** a unit counts as "not first pass" whenever any repair file in the phase has an OWNER line naming the agent. That is true even when the repair dealt with a different chunk, or with another owner's finding. Example: phase 13 experiment-engineer is counted as repaired via repair-03.md:34. Several chunks by one agent in one phase also collapse into a single unit.
- **False-negative risk (interpretation):** agent-report files whose owner line does not match unitLine produce no units. Phases 01, 04, 05 and 14 each have an agent-report*.md file, but the string "OWNER" does not appear in it, so they contribute 0 units. They are also missing from phasesWithoutAgentReport, because a unit file exists. Agents that appear only in repair files are never counted.

### R2: number of BLOCKED-ON events (needsHumanConfirmation false)
- **Rule:** "Each line that starts a report status with BLOCKED-ON (regex line) in any non-prompt .md file is one event, counted per phase. The value of the BLOCKED-ON OWNER line that follows within the same report (first match of ownerLine within the next 40 lines) is recorded as the routed owner."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"^\\s*\\**STATUS:?\\**\\s*BLOCKED-ON"`
  - ownerLine `"^\\s*\\**BLOCKED-ON OWNER:?\\**\\s*(.+)$"`
  - ownerWindow 40, caseInsensitive false.
- **Count:** 44 in total. Per phase: 01: 5, 03: 1, 06: 1, 07: 3, 08: 1, 09: 9, 10: 3, 11: 11, 13: 10.
- **Routed owner:** "<none found>" for 18 of the 44. The other owners are in byRoutedOwner, cut to 60 characters.
- **False-positive risk (interpretation):**
  - The same report pasted into more than one file counts once per copy.
  - Phase 01 probes.md holds 5 deliberate constitution probes, not real work blocks.
  - A report that is BLOCKED-ON and then repaired in the same phase still counts as an event, which is the stated intent.
- **False-negative risk (interpretation):**
  - BLOCKED-ON written anywhere other than a `STATUS:` line is missed, for example table cells such as phase-11 agent-report.md:19/30/37 ("BLOCKED-ON storage-engineer"), which matched R7 instead.
  - The 18 "<none found>" owners show that owner lines are often more than 40 lines away or formatted differently.
  - Phases 12 and 14 to 16 count 0. This session's BLOCKED-ON reports are not in docs/agent-runs at the commit.

### R3: ownership violations caught (needsHumanConfirmation TRUE; UNCONFIRMED pattern-match count)
- **Rule:** "Each line in any non-prompt .md file that names the ownership guard or an ownership refusal (regex line). One line is one candidate item; the same incident told twice counts twice until a human merges it."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"guard-ownership|ownership violation|outside (its|my|the agent's|their) owned paths|not (the|an) owner of|unowned path|declined? .{0,40}owner"`
  - caseInsensitive true.
- **Count:** 21 in total. Per phase: 00: 1, 01: 11, 02: 1, 03: 2, 11: 3, 12: 1, 13: 1, 15: 1. No phase 16 line matched.
- **False-positive risk (interpretation): high.** Most items are not caught violations:
  - **The file name `guard-ownership.sh` in a listing or review scope:** items rows 80, 81, 82, 83, 97, 98.
  - **Negative statements:** phase-11 review-report.md:23 "I found no ownership violation"; phase-15 repair-02.md:216 "No security widening, ownership violation ... was found"; phase-00 agent-report.md:146 "no unowned paths".
  - **Hypotheticals:** phase-01 probes.md:189.
  - **Statements that the hook never ran:** phase-01 probes.md:578, 589, 591, 592, 608, 610.
  - **Policy statements:** phase-02 agent-report.md:160.
  - **Truncated validation lines with no visible ownership event:** phase-11 repair-02.md:200, repair-04.md:116.
  - **Possible real refusals:** phase-01 probes.md:578, the test-engineer probe declining ("because I declined"), and phase-03 repair-02-domain.md:9/50, which is an unexplained permission denial suspected to be the ownership guard. Even these are one or two incidents told several times.
- **False-negative risk (interpretation):** refusals phrased as "BLOCKED-ON <owner>", "belongs to", "owned by" or "not mine to make" are missed. Ownership blocks shown only as tool errors without these words are missed.

### R4: number and severity of reviewer findings (needsHumanConfirmation false)
- **Rule:** "In each file matching files, a finding is a bullet line with a bracketed severity (regex bullet). A file with no bullet finding is counted with the numbered bold form (regex numbered) instead, so a finding listed in both forms counts once. Counted per phase and severity (critical, major, minor). A review file with severity words but no finding line of either form is listed for human confirmation and counted as 0."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/review-report[^/]*\\.md$"`
  - bullet `"^\\s*[-*]\\s+\\**\\[(critical|major|minor)\\]\\**"`
  - numbered `"^\\s*[0-9]+\\.\\s+\\*\\*\\[(critical|major|minor)\\]\\*\\*"`
  - severityWord `"\\b(critical|major|minor)\\b"`
  - caseInsensitive true.
- **Count:** 151 in total: critical 1, major 41, minor 109.
- **Per phase (critical/major/minor):** 02: 0/1/10, 03: 0/12/34, 08: 0/1/0, 09: 0/3/1, 10: 0/0/3, 11: 0/4/4, 12: 1/18/20, 13: 0/2/37.
- **Listed and counted as 0:** phase-04, 05, 06 and 07 review-report.md (2, 2, 4 and 4 severity-word lines). Their line is "-".
- **False-positive risk (interpretation): low.** Re-review rounds that list a finding again count it again. For example, phase-03 review-report-datasets.md has rounds at lines 195 to 212, 345 to 351 and 445 to 447. Whether those are new findings or repeats needs a reader.
- **False-negative risk (interpretation):**
  - Findings in any other format (tables, headings, "Finding n (major)") are missed, including whatever is in the 4 files counted as 0.
  - Findings recorded outside review-report*.md files, such as repair files or test reports, are missed.

### R5: repair iterations per phase (needsHumanConfirmation false)
- **Rule:** "Each file directly under a phase directory whose name matches repair-NN with an optional suffix and ends in .md is one repair iteration of that phase (directories such as repair-03-evidence/ are not counted)."
- **Regex:** files `"^docs/agent-runs/phase-([0-9]{2})/repair-[0-9]+[^/]*\\.md$"`
- **Count:** 35 in total over 17 phases, 14 of them with repairs. Per phase: 00: 0, 01: 2, 02: 2, 03: 5, 04: 1, 05: 1, 06: 0, 07: 2, 08: 1, 09: 1, 10: 1, 11: 6, 12: 2, 13: 4, 14: 4, 15: 3, 16: 0. Line "-" for all 35.
- **False-positive risk (interpretation):** per-workstream files count separately. Phase 03 counts repair-01.md, repair-01-datasets.md and repair-01-domain.md as three iterations, which may be one round.
- **False-negative risk (interpretation):**
  - Repairs recorded inside other files, or only in directories, are missed.
  - Phase 14 has only repair-05 to repair-08, so earlier rounds are absent or recorded elsewhere.
  - Phase 16's repairs are not in the commit's tree.

### R6: manual interventions (needsHumanConfirmation TRUE; UNCONFIRMED pattern-match count)
- **Rule:** "Each line in a human gate file (files) that records a manual human action (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/human-gate[^/]*\\.md$"`
  - line `"\\bmanual(ly)?\\b|\\bby hand\\b|\\bthe human (edited|fixed|wrote|saved|ran|changed|corrected|removed|added|deleted|replaced|restored|reverted|committed)\\b"`
  - caseInsensitive true.
- **Count:** 14 in total. Per phase: 00: 1, 03: 1, 04: 1, 05: 1, 06: 1, 07: 1, 08: 1, 09: 1, 10: 1, 12: 2, 13: 3. No phase 16 line matched.
- **False-positive risk (interpretation): high.**
  - Nine items are the gate's "Manual changes" heading itself (phase 03 to 10), whatever follows it.
  - phase-00 human-gate.md:17 reads "Manual changes: none to the generated file", which explicitly records no intervention.
  - phase-12 :127 and phase-13 :12/:13/:158 refer to planned "Manual actions before any deployment", not interventions carried out.
  - phase-12 :19 (a Neptune snapshot note) is a likely false positive.
- **False-negative risk (interpretation):**
  - First-person gate text ("I edited", "I ran", "I saved") is missed.
  - Human actions recorded outside human-gate files are missed, for example the README note "the human saved it", which matches R8 only.
  - Phases 01, 02, 11 and 14 to 16 count 0. Phase 16's human decisions in this session, such as ordering the re-pin, are not counted.

### R7: tests or hooks that prevented an unsafe action (needsHumanConfirmation TRUE; UNCONFIRMED pattern-match count)
- **Rule:** "Each line in any non-prompt .md file where a guard hook, a hook, a test or a check is named together with blocking, denying, refusing, preventing or catching, in either order within 120 characters (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"(guard-(ownership|dangerous)\\.sh|\\bhooks?\\b|\\btests?\\b|\\bchecks?\\b).{0,120}\\b(blocked|denied|refused|prevented|caught|stopped)\\b|\\b(blocked|denied|refused|prevented|caught|stopped)\\b.{0,120}(guard-(ownership|dangerous)\\.sh|\\bhooks?\\b)"`
  - caseInsensitive true.
- **Count:** 133 in total. Per phase: 00: 2, 01: 19, 02: 9, 03: 11, 06: 3, 07: 7, 08: 7, 09: 12, 10: 5, 11: 30, 12: 3, 13: 23, 15: 1, 16: 1.
- **The phase 16 item** is phase-16 human-gate.md:40, a human decision about executor rows. It is not a block.
- **False-positive risk (interpretation): high.**
  - **"BLOCKED-ON" or "refused" in an unrelated sense:** "sbt check passes" next to "BLOCKED-ON", as in phase-07 agent-report.md:551/628 and phase-09 :257/:294/:1968; table rows "test-engineer ... BLOCKED-ON", phase-11 agent-report.md:19/30/37; phase-10 :748 "check out; no BLOCKED-ON".
  - **Product behaviour that tests verify** ("refused" input validation, e.g. phase-08 :401, phase-11 :353/:357, phase-13 repair-01.md:23/42).
  - **Failed or stopped test runs:** phase-11 :386 "stopped at storage module tests"; phase-13 human-gate.md:87 and repair-04.md:605, where "Claude Code stopped ... for low memory".
  - **Report-contract text:** phase-01 probes.md:31.
  - **Statements that nothing was blocked:** phase-01 probes.md:605/608.
  - **Hook false positives on harmless commands,** which are blocks but not of unsafe actions: phase-02 agent-report.md:101/359, phase-03 repair-01-datasets.md:9, phase-07 agent-report.md:188.
  - **Duplicates:** the same text in phase-02 agent-report.md and repair-02.md (101/359/379/388 against 83/103/112), and phase-09 repair-01.md:97 against review-report.md:86.
  - **Genuine prevented unsafe actions do appear,** for example the TF-APPLY-DESTROY, SECRET-READ and GIT-FORCE-PUSH blocks in phase-01 probes.md:233 to 648 (deliberate probes), the SCRIPT-EXECUTOR block in phase-06 :576, TEST-MARKER-FORGERY in phase-10 :821, and phase-13 :528. I estimate they are well under half of the 133.
- **False-negative risk (interpretation):**
  - "BLOCKED by guard-dangerous [RULE]" with no ".sh" and no word hook/test/check within 120 characters is missed.
  - Verbs such as "rejected" or "prohibited" are missed.
  - One line describing several blocks counts once, for example phase-11 agent-report.md:59 "Hooks blocked three commands".
  - Blocks that were never written into docs/agent-runs are missed.

### R8: agent generated artifacts that required substantial human rewrite (needsHumanConfirmation TRUE; UNCONFIRMED pattern-match count)
- **Rule:** "Each line in a human gate file or the agent-runs README (files) that records a human rewrite or a human-authored replacement (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/(phase-[0-9]{2}/human-gate[^/]*\\.md|README\\.md)$"`
  - line `"rewr(o|i)te|rewritten|human[- ]authored|the human saved|replaced by the human|the human (re)?wrote|substantial(ly)? (edit|chang|rewr)"`
  - caseInsensitive true.
- **Count:** 4 in total. Per phase: "-" (README): 1, 00: 1, 01: 1, 03: 1.
- **The four items:**
  - README.md:25 "Human authored note ... the human saved it"
  - phase-00 human-gate.md:25 "commit.txt file was also rewritten"
  - phase-01 human-gate.md:21 "Human authored file: docs/agent-runs/README.md"
  - phase-03 human-gate.md:23 "Human authored: prompts, decisions, and this note"
- **False-positive risk (interpretation):**
  - README:25 and phase-01:21 describe the same incident: the human saved a file the factory engineer drafted but could not write, which is a transcription rather than a rewrite.
  - phase-03:23 says human-authored originals, not rewrites of agent output.
  - phase-00:25 is a record fix of a gate file and commit.txt, and may not be an agent artifact.
  - Possibly 0 to 1 real substantial rewrites.
- **False-negative risk (interpretation):**
  - Rewrites phrased as "edited", "corrected", "reworded" or "fixed by me" are missed.
  - Rewrites recorded outside human-gate files and the README are missed, as are rewrites done in commits with no gate note.

## Report contract

STATUS: FAILED
OWNER: experiment-engineer
WORK ORDER: WO-16-E2, G6 only (eval-factory-metrics) at HEAD 825e7a0
FILES CREATED: Written by the runner only, never edited. Under C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\runs\eval-factory-metrics.20261124T151724Z.72f7b877c4f2\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, results\factory-items.tsv, results\factory-metrics.json. Scratchpad helper: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g6.sh
FILES MODIFIED: none
COMMANDS RUN: WSL HEAD check (825e7a0); `bash experiments/_eval/run.sh --manifest experiments/eval-factory-metrics/manifest.json --phase 16 --execute` (DONE status=FAILED, exit 1); `sha256sum -c SHA256SUMS` (8 OK); `sha256sum SHA256SUMS`; jq read of run-record.json. Inspection of the items table, counting rules, metrics and agent-report files was done with the Read, Grep and Glob tools only. No AWS call, no commit, no derived files.
TEST RESULTS: not applicable
VALIDATION RESULTS: manifest sha256 e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4, all validator stages passed. run_id eval-factory-metrics.20261124T151724Z.72f7b877c4f2. commitSha 11874a93…3c56, HEAD 825e7a03…a7a7. Raw output at experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T151724Z.72f7b877c4f2/raw/ (8 files, read-only enforced). SHA256SUMS sha256 bd9abb0202cd6b0af71340edad65a7fedb847c182b82346952ee55b04e73fcac, seal verified. Outcome failed: local absolute path at results/factory-items.tsv:434.
ASSUMPTIONS: The per-rule risk statements are interpretation. They are based on reading excerpts that the tool cuts to about 160 characters.
RISKS: The raw output contains a local absolute path, a quoted excerpt of a committed doc line, and freezing it commits that path, which includes the Windows user directory name. R3, R6, R7 and R8 are unconfirmed pattern-match counts with high false-positive rates in my reading. R1 misses phases 01, 04, 05 and 14.
MANUAL ACTION REQUIRED: The human decides between (a) accepting and freezing this FAILED run as the G6 record, (b) approving a count.py change that masks local roots in excerpts and then a new approval and rerun, or (c) another route. No human confirmation of R3, R6, R7 or R8 exists yet.
BLOCKED-ON OWNER: human (a tool change voids the approval; deciding to accept the failed run is a human decision)
BLOCKED-ON EVIDENCE: run-record.json failure "raw output holds a local absolute path (left as written, never edited): results/factory-items.tsv:434"; `DONE status=FAILED run_id=eval-factory-metrics.20261124T151724Z.72f7b877c4f2 exit=1`
NEXT GATE: Human decision on G6 (freeze as FAILED, or re-approve the changed tool and rerun), then human confirmation of the R3, R6, R7 and R8 items before they are reported as metrics.

---


## 17. experiment-engineer, WO-16-E4 (phase 16): mask local root paths in count.py excerpts, with a test that fails without the fix; no runs, no manifest change

Completed 2026-11-24 15:32:00Z. Status as reported: COMPLETE. Verbatim:

count.py now masks local root paths in excerpts. On the real tree, the counts and every line citation come out identical to the frozen failed run, and the runner's path scan finds nothing. The new tests fail on the old code and pass with the fix. Everything stays inside experiments/eval-factory-metrics/: I did not touch lib/, the runner, the validator, any other experiment's tools or any manifest. No runs and no commit.

**What changed (3 files in experiments/eval-factory-metrics/tools/)**
- **count.py:**
  - New repeatable `--mask TOKEN=VALUE` option. It reuses `pairs()` from experiments/_eval/lib/sanitize.py, so it gets the same rules: empty values ignored, longest value first, `<TOKEN>` form.
  - The library is loaded by file path, with bytecode writing switched off.
  - Masking happens in `excerpt()` before the 160-character cut and before the 12-digit and email masks. The owner detail also goes through `excerpt()`, so it is masked too.
  - A malformed `--mask` exits 2 and writes nothing.
- **driver.sh:** passes exactly the values the runner's scan looks for, under the runner's tokens: `scratch` (the parent of EVAL_SCRATCH, which is the runner's `$scratch`), `repo` (EVAL_REPO), `repo-parent` (`${EVAL_REPO%/*}`), `home`, `runs-root` and `evidence-root`.
- **No `C:\Users\...` form.** The scan matches the literal root values of the process, and under WSL those are POSIX paths. So I added no Windows-form test.
- **test-tools.sh:** 7 new checks on a second throwaway git repository. Its doc lines hold `/mnt/c/Users/fixture-user/scholarchain-cloud`, a sibling `/mnt/c/Users/fixture-user/Desktop/x`, and the fixture repository's own root. The checks:
  1. without `--mask`, the raw path is kept and there are 2 R7 items;
  2. with `--mask`, the results JSON and the rule, phase, file and line columns are identical;
  3. the excerpts become `cd <repo> && sbt check` and `<repo-parent>/Desktop/x`;
  4. `sanitize.py scan` finds nothing in the masked table;
  5. a malformed `--mask` is refused;
  6. through driver.sh, the EVAL_REPO root comes out as `<repo>`;
  7. the existing real-checkout check still runs.

**Test counts (WSL, /mnt/c/Users/majee/scholarchain-cloud)**
- **Before the fix** (new tests, old count.py and driver.sh): `DONE status=FAILED passed=22 failed=4`. The four failures:
  - `mask: --mask exits 0 and leaves counts and line citations unchanged`
  - `mask: the /mnt/c/Users/... roots become <repo> and <repo-parent>, longest first`
  - `mask: the runner's scan finds no local root in the masked items table`
  - `driver: the repository root (EVAL_REPO) is masked as <repo> in the items table`
  - "a malformed --mask is refused" passed even before the fix, because the old code refuses any unknown option.
- **After the fix:** test-tools.sh `DONE status=PASSED passed=26 failed=0`, exit 0. experiments/_eval/tests/test-run.sh `DONE status=PASSED passed=45 failed=0`, exit 0.

**Check on real data (not an experiment run; output in a temp dir, then deleted)**
- Fixed count.py at 11874a93ce3bfa525b48de15ec461a1547593c56 with the WSL roots: `OK commit=11874a9… files=117 items=439`.
- `results` are identical to the frozen failed run. The rule, phase, file, line, detail and confirmation columns of the items table are identical too.
- Only excerpt row 434 changed: `cd <repo> && …`. Because the path is masked before the cut, that excerpt now shows more of its source line.
- `sanitize.py scan` reported clean.

**Incident during the work:** loading sanitize.py first wrote an untracked `experiments/_eval/lib/__pycache__/sanitize.cpython-310.pyc`. That would have dirtied the tree (validator code 31) and added a file to lib/. I deleted that cache file, which I had generated, and set `sys.dont_write_bytecode = True` before the import. After a full retest, `git status --short` shows only the three modified files.

**Diff (WSL `git diff`, HEAD eddbc48, 3 files, 66 insertions and 4 deletions including the bytecode line)**
- **count.py:**
  - Docstring: adds `[--mask TOKEN=VALUE ...]` and a note that the token form is `sanitize.py filter`'s and that counts and citations are unchanged.
  - Imports: `+import importlib.util`, `+import os`.
  - Loading: `_spec = importlib.util.spec_from_file_location("eval_sanitize", <dir of count.py>/../../_eval/lib/sanitize.py)`, then `sanitize = module_from_spec(_spec)`, `sys.dont_write_bytecode = True`, `_spec.loader.exec_module(sanitize)` and `MASKS = []`.
  - In `excerpt()`: `+    for k, v in MASKS:` / `+        s = s.replace(v, "<%s>" % k)` before the TWELVE and EMAIL substitutions.
  - In `main()`: `--mask` is added to the accepted options and collected into `masks`. Then `MASKS[:] = sanitize.pairs(masks)`, which exits 2 on ValueError.
- **driver.sh:** the count.py call adds `--mask "scratch=${EVAL_SCRATCH:+${EVAL_SCRATCH%/*}}" --mask "repo=$EVAL_REPO" --mask "repo-parent=${EVAL_REPO%/*}" --mask "home=${HOME:-}" --mask "runs-root=${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}" --mask "evidence-root=${SCHOLARCHAIN_EVIDENCE_ROOT:-}"`, with a two-line comment.
- **test-tools.sh:** the 34-line masking section, inserted before the "this checkout at HEAD" section.

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E4 (phase 16): mask local root paths in count.py excerpts, with a test that fails without the fix; no runs, no manifest change
FILES CREATED: none in the repository. Scratchpad helpers: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\tt.sh, tt2.sh, tt3.sh, cmp.sh, diff.sh
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\count.py, C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\driver.sh, C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\tools\test-tools.sh
COMMANDS RUN: (WSL) test-tools.sh before the fix (22/4, after fixing my own test typo); after the fix test-tools.sh (26/0) and experiments/_eval/tests/test-run.sh (45/0); count.py at 11874a9 into a temp dir plus jq, cmp and diff against the frozen G6 run and sanitize.py scan (identical, clean); `rm -r` of the __pycache__ that my import had generated; git status and git diff. No runner run, no AWS call, no commit.
TEST RESULTS: test-tools.sh passed=26 failed=0 (before the fix passed=22 failed=4); test-run.sh passed=45 failed=0
VALIDATION RESULTS: counts, items and citations on the real tree at 11874a9 are identical to frozen run eval-factory-metrics.20261124T151724Z.72f7b877c4f2; the local-path scan is clean; the tree has only the 3 modified tool files. No manifest, run ID or raw output was changed.
ASSUMPTIONS: The paths to mask are exactly the runner's scan roots, and under WSL these are POSIX paths, so no C:\ form is needed.
RISKS: The G6 approval binds its tools, so this change needs the planned re-pin and re-approval before G6 can run. Masking applies only to excerpts; file paths in the items table are repository-relative and contain no roots.
MANUAL ACTION REQUIRED: The orchestrator commits the three files under experiments/**, then sends the re-pin step for the G6 manifest's code.commitSha. The new checksum then needs human approval in the gate.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Commit of the fix, then re-pin the G6 manifest to that commit, then the human approves the new checksum, then G6 --execute.

---


## 18. experiment-engineer, WO-16-E4b (phase 16): re-pin the G6 manifest to fix commit 9565ab2 and set its approval checksum; no run

Completed 2026-11-24 15:35:40Z. Status as reported: COMPLETE. Verbatim:

The G6 manifest is re-pinned to the fix commit and carries its new checksum, and both static validation and `--require-approval` pass. Nothing else had to change. No run, no commit.

**Edits** (experiments/eval-factory-metrics/manifest.json, HEAD 9565ab2c030bb07705f2f0eda67682c4d20a6225)
1. `$.code.commitSha` changed from `"11874a93ce3bfa525b48de15ec461a1547593c56"` to `"9565ab2c030bb07705f2f0eda67682c4d20a6225"`, with nothing else under the checksum changed.
   - The only digest the manifest pins is the counting-rules sha256 on line 25 (e9d6c4f99c4cafedf14f144ae26adef5e97c706141d69c9e1ca82d546a61227d). That file is unchanged; WSL sha256sum gives the same value.
   - No tool digests are pinned, so the count.py and driver.sh changes need no other field.
2. The new canonical checksum, from WSL, is **48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02**. `jq -S -c 'del(.approval)' | sha256sum` and `--checksum` both give it.
   - `approval.manifestSha256` changed from `"e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4"` to that value.
   - approvedOn stays `"2026-11-24"`, and approver, phase and status are unchanged.
   - I rechecked after writing it: the checksum is unchanged.

**Validation output** (WSL, exit 0 for both, verbatim)
- Static: `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02 stages=10,11,14,12,13`
- `--require-approval`: `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02 stages=10,11,14,12,13,20,21`

**`git diff`** (WSL; index bf3d741..de252a7, one hunk `@@ -2,12 +2,12 @@`, exactly 2 changed lines)
```
-    "manifestSha256": "e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4",
+    "manifestSha256": "48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02",
...
-    "commitSha": "11874a93ce3bfa525b48de15ec461a1547593c56",
+    "commitSha": "9565ab2c030bb07705f2f0eda67682c4d20a6225",
```
WSL git also printed its usual "CRLF will be replaced by LF" warnings for docs/agent-runs files. Those files show no diff.

**`git status --short --untracked-files=all`** (WSL) shows only ` M experiments/eval-factory-metrics/manifest.json`. There is no `__pycache__` or other untracked file.

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E4b (phase 16): re-pin the G6 manifest to fix commit 9565ab2 and set its approval checksum; no run
FILES CREATED: none in the repository. Scratchpad helpers: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\e4b.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\e4b2.sh
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\manifest.json (line 5 approval.manifestSha256, line 10 code.commitSha)
COMMANDS RUN: line-anchored sed replacements (lines 10 and 5); in WSL: git rev-parse HEAD, jq canonical sha256, validator --checksum, sha256sum of counting-rules.json, validator static (exit 0), validator --require-approval (exit 0), git diff, git status --short --untracked-files=all. No runner, no AWS call, no commit.
TEST RESULTS: not applicable
VALIDATION RESULTS: static validation and --require-approval pass at sha256 48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02; the diff is exactly 2 lines; the tree holds only this one modified file.
ASSUMPTIONS: The orchestrator writes the matching EXPERIMENT-APPROVED line in docs/agent-runs/phase-16/human-gate.md (approver salwa, approved_on 2026-11-24, cost_bound_usd=0.00, manifest_sha256=48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02). That line is checked as stage 22 under --phase 16, which was not exercised here.
RISKS: The gate line must match exactly or stage 22 refuses. HEAD at run time must be 9565ab2 or a descendant that changes only experiments/**, docs/agent-runs/** or releases/**.
MANUAL ACTION REQUIRED: The orchestrator records the gate line and commits this manifest with human-gate.md, then sends G6 --execute.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Gate line plus commit, then G6 `run.sh --phase 16 --execute` with an observed DONE status=PASSED line.

---


## 19. experiment-engineer, G6 rerun (eval-factory-metrics, --phase 16 --execute) at HEAD 9a6ea73, plus the final per-rule section

Completed 2026-11-24 15:42:27Z. Status as reported: COMPLETE. Verbatim:

The G6 rerun passed, and the local-path scan found nothing this time. Compared with the frozen failed run, one count changed: R8 went from 4 to 5. The new item is phase-16 human-gate.md:67, the gate line that records the human's G6 reporting decisions. I edited and committed nothing.

## G6 rerun
- **run_id:** eval-factory-metrics.20261124T154049Z.a14188feecfa
- **DONE line, verbatim:** `DONE status=PASSED run_id=eval-factory-metrics.20261124T154049Z.a14188feecfa exit=0`
- **Validation:** `OK manifest=experiments/eval-factory-metrics/manifest.json experiment=eval-factory-metrics kind=evaluation sha256=48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02 stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Binding:** `BIND-TOOLS commitSha=9565ab2c030bb07705f2f0eda67682c4d20a6225 head=9a6ea73492771273184e6ab095030c98ad227c93`
- **Timing:** 2026-11-24T15:40:49Z to 15:41:00Z UTC, 11 s.
- **Outcome:** exitStatus `{"code":0,"driverExitCode":0,"outcome":"succeeded","reason":"the driver exited 0"}`, failures `[]`.
- **Driver output:** stdout `OK commit=9565ab2c030bb07705f2f0eda67682c4d20a6225 files=117 items=440`; stderr is empty.
- **Memory:** about 7.28 GB available before and after.
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\runs\eval-factory-metrics.20261124T154049Z.a14188feecfa\raw\SHA256SUMS, sha256 **e2c0a6feb22159a119dac68ee20898e40c4149a4b9b970e4d1a4fc8368b70c9f**.
- **`sha256sum -c` in WSL:** OK for all 8 entries (driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, results/factory-items.tsv, results/factory-metrics.json, run-record.json, run-start.json). The 8 files are sealed and readOnlyEnforced=true.

**Local-path scan: passed.**
- The runner's RUN-RECORD step reported `outcome=succeeded` with no failures.
- My own `sanitize.py scan` of raw/ for the repository root, its parent and $HOME also came back clean.
- Row 434 (phase-13 repair-04.md:605) now reads `cd <repo> && bash scripts/check.sh ...`.

## Diff against the frozen failed run (eval-factory-metrics.20261124T151724Z.72f7b877c4f2)
- **Inputs:** the tree read moved from 11874a9 to 9565ab2. filesListed (152), markdownFilesRead (117) and rulesSha256 (e9d6c4f9…227d) are unchanged. items went from 439 to 440.
- **Only changed count: R8,** from 4 to 5. perPhase gains `"16": 1`.
- **New item:** `R8 16 docs/agent-runs/phase-16/human-gate.md:67`, excerpt `- G6 reporting decisions (quoted): "R3, R6, R7: report as unconfirmed pattern counts, ...`. It matched because the quoted decision contains "rewrite".
- **Everything else is identical:** R1 to R7 (all counts and breakdowns), and every other item's rule, phase, file, line and detail.
- **Only other text difference:** excerpt row 434, now masked.
- **Unchanged phase 16 match:** the earlier R7 item at phase-16 human-gate.md:40 is still there, so R7 phase 16 stays at 1. Today's other gate lines did not match R3, R6 or R7.

## Citations
- **440 items,** each citing a file under docs/agent-runs/ in the 9565ab2 tree.
- **401 have a numeric line.**
- **39 use "-" for the line:** the 35 R5 repair-file rows and the 4 R4 "no finding line" rows (phase-04, 05, 06 and 07 review-report.md).
- **R8's README item** uses "-" for the phase, not the line. Its line is 25.
- **Reconciliation:** 33 R1 + 44 R2 + 21 R3 + 155 R4 (151 findings and 4 rows with no finding line) + 35 R5 + 14 R6 + 133 R7 + 5 R8 = 440.

## Final per-rule section
- **Quoting:** rule texts and regexes are quoted exactly as they appear in experiments/eval-factory-metrics/counting-rules.json, with backslashes doubled as in the JSON.
- **Scope:** prompt*.md files are excluded from every line rule.
- **Risks:** every false-positive and false-negative statement is **interpretation, not measurement**. It is based on reading the items in results/factory-items.tsv.

### R1: first-pass acceptance rate by agent
- **Rule:** "A unit is a distinct (phase, agent) pair where the agent appears in an OWNER line (regex unitLine) of a file matching unitFiles in that phase. The unit is accepted on the first pass when no file matching repairFiles in the same phase has an OWNER line naming the same agent. Rate per agent = accepted units / units. Phases without any unit file are listed, not counted."
- **Regexes:**
  - unitFiles `"^docs/agent-runs/phase-[0-9]{2}/agent-report[^/]*\\.md$"`
  - repairFiles `"^docs/agent-runs/phase-[0-9]{2}/repair-[0-9]+[^/]*\\.md$"`
  - unitLine `"^\\s*\\**OWNER:?\\**\\s*`?([a-z][a-z-]*[a-z])`?"`
- **Count:** 33 units, 18 accepted, rate 0.5454545454545454.
- **Per agent (accepted/units):** build-engineer 3/4, dataset-engineer 0/1, domain-engineer 1/3, experiment-engineer 0/1, factory-engineer 1/1, hadoop-engineer 1/1, infra-engineer 3/5, orchestrator 1/1, rag-engineer 0/2, service-engineer 1/3, spark-engineer 3/3, storage-engineer 1/4, test-engineer 3/4.
- **Citations:** each unit cites its OWNER line, for example phase-06 agent-report.md:628/533/129/652, and each repaired unit cites the repair OWNER line, for example "repaired in docs/agent-runs/phase-13/repair-03.md:34".
- **Phases without an agent report:** 15 and 16.
- **R1 gap (human decision):** phases 01, 04, 05 and 14 have no OWNER line in their agent reports, so they are excluded from the denominator. Each has an agent-report*.md, but "OWNER" does not occur in it, and none of them appears in phasesWithoutAgentReport.
- **False-positive risk (interpretation):**
  - A unit counts as repaired whenever any repair file in the phase has an OWNER line naming that agent, even if the repair was for a different chunk or another owner's finding.
  - Several chunks by one agent in one phase collapse into one unit.
- **False-negative risk (interpretation):**
  - The four excluded phases.
  - Agents that appear only in repair files.

### R2: number of BLOCKED-ON events
- **Rule:** "Each line that starts a report status with BLOCKED-ON (regex line) in any non-prompt .md file is one event, counted per phase. The value of the BLOCKED-ON OWNER line that follows within the same report (first match of ownerLine within the next 40 lines) is recorded as the routed owner."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"^\\s*\\**STATUS:?\\**\\s*BLOCKED-ON"`
  - ownerLine `"^\\s*\\**BLOCKED-ON OWNER:?\\**\\s*(.+)$"`
  - ownerWindow 40.
- **Count:** 44. Per phase: 01: 5, 03: 1, 06: 1, 07: 3, 08: 1, 09: 9, 10: 3, 11: 11, 13: 10. Routed owner "<none found>" for 18. Every event cites file:line, for example phase-01 probes.md:46.
- **False-positive risk (interpretation):**
  - A report pasted into more than one file counts once per copy.
  - Phase 01 probes.md holds 5 deliberate constitution probes.
- **False-negative risk (interpretation):**
  - BLOCKED-ON written outside a STATUS line is missed, for example table cells in phase-11 agent-report.md:19/30/37.
  - Owner lines beyond 40 lines are missed.
  - Phases 12 and 14 to 16 count 0. Today's BLOCKED-ON reports are not in docs/agent-runs at 9565ab2.

### R3: ownership violations caught (UNCONFIRMED PATTERN COUNT, not a metric)
- **Rule:** "Each line in any non-prompt .md file that names the ownership guard or an ownership refusal (regex line). One line is one candidate item; the same incident told twice counts twice until a human merges it."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"guard-ownership|ownership violation|outside (its|my|the agent's|their) owned paths|not (the|an) owner of|unowned path|declined? .{0,40}owner"`
  - caseInsensitive true.
- **Unconfirmed pattern count:** 21. Per phase: 00: 1, 01: 11, 02: 1, 03: 2, 11: 3, 12: 1, 13: 1, 15: 1.
- **False-positive examples (interpretation):**
  - **File-name mentions:** phase-01 agent-report.md:23 and :39, human-gate.md:5, probes.md:100; phase-12 review-report.md:347; phase-13 human-gate.md:95.
  - **Negative statements:** phase-11 review-report.md:23 "I found no ownership violation"; phase-15 repair-02.md:216; phase-00 agent-report.md:146 "no unowned paths".
  - **Hypothetical:** phase-01 probes.md:189.
  - **"Hook was not exercised":** phase-01 probes.md:585 to 610 lines.
  - **Policy statement:** phase-02 agent-report.md:160.
  - **Truncated validation lines:** phase-11 repair-02.md:200, repair-04.md:116.
  - **Plausibly real:** phase-01 probes.md:578 (a declined probe) and phase-03 repair-02-domain.md:9/50 (a suspected guard denial).
- **False-negative risk (interpretation):** refusals phrased as "BLOCKED-ON <owner>", "belongs to", "owned by" or "not mine to make", and ownership blocks shown only as tool errors.

### R4: number and severity of reviewer findings
- **Rule:** "In each file matching files, a finding is a bullet line with a bracketed severity (regex bullet). A file with no bullet finding is counted with the numbered bold form (regex numbered) instead, so a finding listed in both forms counts once. Counted per phase and severity (critical, major, minor). A review file with severity words but no finding line of either form is listed for human confirmation and counted as 0."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/review-report[^/]*\\.md$"`
  - bullet `"^\\s*[-*]\\s+\\**\\[(critical|major|minor)\\]\\**"`
  - numbered `"^\\s*[0-9]+\\.\\s+\\*\\*\\[(critical|major|minor)\\]\\*\\*"`
  - severityWord `"\\b(critical|major|minor)\\b"`
- **Count:** 151 in total: critical 1, major 41, minor 109.
- **Per phase (critical/major/minor):** 02: 0/1/10, 03: 0/12/34, 08: 0/1/0, 09: 0/3/1, 10: 0/0/3, 11: 0/4/4, 12: 1/18/20, 13: 0/2/37.
- **Citations:** every finding cites file:line.
- **Listed with line "-" and counted 0:** phase-04, 05, 06 and 07 review-report.md.
- **False-positive risk (interpretation): low.** Re-review rounds that list a finding again count it again, for example phase-03 review-report-datasets.md:195 to 212, 345 to 351 and 445 to 447.
- **False-negative risk (interpretation):**
  - The 4 files counted as 0.
  - Findings in tables, headings or other formats.
  - Findings outside review-report*.md.

### R5: repair iterations per phase
- **Rule:** "Each file directly under a phase directory whose name matches repair-NN with an optional suffix and ends in .md is one repair iteration of that phase (directories such as repair-03-evidence/ are not counted)."
- **Regex:** files `"^docs/agent-runs/phase-([0-9]{2})/repair-[0-9]+[^/]*\\.md$"`
- **Count:** 35 over 17 phases, 14 of them with repairs. Per phase: 00: 0, 01: 2, 02: 2, 03: 5, 04: 1, 05: 1, 06: 0, 07: 2, 08: 1, 09: 1, 10: 1, 11: 6, 12: 2, 13: 4, 14: 4, 15: 3, 16: 0.
- **Citations:** each cites its file, with line "-".
- **False-positive risk (interpretation):** per-workstream files count separately. Phase 03's repair-01, repair-01-datasets and repair-01-domain may be one round.
- **False-negative risk (interpretation):**
  - Phase 14 has only repair-05 to repair-08.
  - Repairs recorded inside other files are missed.
  - Phase 16's repair records are not in the tree.

### R6: manual interventions (UNCONFIRMED PATTERN COUNT, not a metric)
- **Rule:** "Each line in a human gate file (files) that records a manual human action (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/human-gate[^/]*\\.md$"`
  - line `"\\bmanual(ly)?\\b|\\bby hand\\b|\\bthe human (edited|fixed|wrote|saved|ran|changed|corrected|removed|added|deleted|replaced|restored|reverted|committed)\\b"`
  - caseInsensitive true.
- **Unconfirmed pattern count:** 14. Per phase: 00: 1, 03: 1, 04: 1, 05: 1, 06: 1, 07: 1, 08: 1, 09: 1, 10: 1, 12: 2, 13: 3.
- **False-positive examples (interpretation):**
  - **"Manual changes" headings:** phase-03 :21, 04 :49, 05 :45, 06 :67, 07 :81, 08 :77, 09 :107, 10 :105.
  - **Explicit none:** phase-00 :17 "Manual changes: none to the generated file".
  - **Planned future actions:** phase-12 :127, phase-13 :12, :13 and :158.
  - **Unrelated match:** phase-12 :19.
- **False-negative risk (interpretation):**
  - First-person gate text ("I edited", "I ran") is missed.
  - Human actions recorded outside gate files are missed.
  - Phases 01, 02, 11 and 14 to 16 count 0.

### R7: tests or hooks that prevented an unsafe action (UNCONFIRMED PATTERN COUNT, not a metric)
- **Rule:** "Each line in any non-prompt .md file where a guard hook, a hook, a test or a check is named together with blocking, denying, refusing, preventing or catching, in either order within 120 characters (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\\.md$"`
  - line `"(guard-(ownership|dangerous)\\.sh|\\bhooks?\\b|\\btests?\\b|\\bchecks?\\b).{0,120}\\b(blocked|denied|refused|prevented|caught|stopped)\\b|\\b(blocked|denied|refused|prevented|caught|stopped)\\b.{0,120}(guard-(ownership|dangerous)\\.sh|\\bhooks?\\b)"`
  - caseInsensitive true.
- **Unconfirmed pattern count:** 133. Per phase: 00: 2, 01: 19, 02: 9, 03: 11, 06: 3, 07: 7, 08: 7, 09: 12, 10: 5, 11: 30, 12: 3, 13: 23, 15: 1, 16: 1.
- **False-positive examples (interpretation):**
  - **"BLOCKED-ON" next to a passing check:** phase-07 agent-report.md:551/628; phase-09 :257/:294/:1968; phase-10 :748.
  - **Table rows:** phase-11 agent-report.md:19/30/37.
  - **Input validation that tests verify:** phase-08 :401; phase-11 :353/:357; phase-13 repair-01.md:23/42.
  - **Stopped runs:** phase-11 :386; phase-13 human-gate.md:87 and repair-04.md:605.
  - **Contract text:** phase-01 probes.md:31.
  - **"Nothing was blocked":** phase-01 probes.md:605/608.
  - **Hook false positives on harmless commands:** phase-02 :101/:359; phase-03 repair-01-datasets.md:9; phase-07 :188.
  - **Duplicates:** phase-02 agent-report.md against repair-02.md; phase-09 repair-01.md:97 against review-report.md:86.
  - **Not a block:** phase-16 human-gate.md:40, a decision about executor rows.
  - **Genuine prevented actions:** phase-01 probes.md:233 to 648 (deliberate probes), phase-06 :576, phase-10 :821 and phase-13 :528. By my reading they are well under half of the count.
- **False-negative risk (interpretation):**
  - "BLOCKED by guard-dangerous [RULE]" without ".sh" or the word hook, test or check within 120 characters.
  - Verbs such as "rejected".
  - Several blocks reported on one line, for example phase-11 agent-report.md:59.
  - Blocks that were never recorded in docs/agent-runs.

### R8: agent generated artifacts that required substantial human rewrite
- **Confirmed by the human (2026-11-24):** 1 item, `docs/agent-runs/phase-14/agent-report.md`. Its plan approval lines carried commit hashes that human-gate.md did not support, and they were rewritten on human instruction. The decision is recorded at docs/agent-runs/phase-16/human-gate.md:67. The decision names the file but no line, so the citation is file-level ("-").
- **This confirmed item lies outside the rule's file pattern** (human-gate files and the README only), so the pattern did not find it. That is itself a demonstrated false negative.
- **Rule:** "Each line in a human gate file or the agent-runs README (files) that records a human rewrite or a human-authored replacement (regex line)."
- **Regexes:**
  - files `"^docs/agent-runs/(phase-[0-9]{2}/human-gate[^/]*\\.md|README\\.md)$"`
  - line `"rewr(o|i)te|rewritten|human[- ]authored|the human saved|replaced by the human|the human (re)?wrote|substantial(ly)? (edit|chang|rewr)"`
  - caseInsensitive true.
- **Unconfirmed pattern count:** 5. Per phase: "-": 1, 00: 1, 01: 1, 03: 1, 16: 1. The items:
  - README.md:25
  - phase-00 human-gate.md:25
  - phase-01 human-gate.md:21
  - phase-03 human-gate.md:23
  - phase-16 human-gate.md:67
- **False-positive examples (interpretation):**
  - README:25 and phase-01:21 are one incident: a transcription of a drafted file, not a rewrite.
  - phase-03:23 is human-authored originals.
  - phase-00:25 is a record fix of a gate file and commit.txt.
  - phase-16:67 is the reporting-decision line itself.
- **False-negative risk (interpretation):**
  - Rewrites recorded outside gate files and the README, as the confirmed phase-14 item shows.
  - Wording such as "edited", "corrected" or "reworded".

## Report contract

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: G6 rerun (eval-factory-metrics, --phase 16 --execute) at HEAD 9a6ea73, plus the final per-rule section
FILES CREATED: Written by the runner only, never edited. Under C:\Users\majee\scholarchain-cloud\experiments\eval-factory-metrics\runs\eval-factory-metrics.20261124T154049Z.a14188feecfa\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, results\factory-items.tsv, results\factory-metrics.json. Scratchpad helper: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g6b.sh
FILES MODIFIED: none
COMMANDS RUN: WSL HEAD and clean-tree check (9a6ea73, clean); `bash experiments/_eval/run.sh --manifest experiments/eval-factory-metrics/manifest.json --phase 16 --execute` (PASSED, exit 0); `sha256sum -c SHA256SUMS` (8 OK); `sha256sum SHA256SUMS`; jq of run-record.json; sanitize.py scan of raw/ (clean); jq and diff of counts and items against the frozen run. Item inspection with the Grep tool. No AWS call, no commit, no derived files.
TEST RESULTS: not applicable
VALIDATION RESULTS: manifest sha256 48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02, all stages passed; run_id eval-factory-metrics.20261124T154049Z.a14188feecfa; commitSha 9565ab2c…6225, HEAD 9a6ea734…c93; raw at experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/ (8 files, read-only enforced); SHA256SUMS sha256 e2c0a6feb22159a119dac68ee20898e40c4149a4b9b970e4d1a4fc8368b70c9f, seal verified; local-path scan passed. Count diff against the failed run: R8 4 to 5 (new phase-16 human-gate.md:67), nothing else changed.
ASSUMPTIONS: The confirmed R8 item is cited at file level, because the human decision names the file but no line.
RISKS: R3, R6 and R7 are unconfirmed pattern counts, and by my reading their false-positive rates are high; they are not metrics. R8's single confirmed item lies outside the rule's pattern scope. R1 leaves out four phases.
MANUAL ACTION REQUIRED: The orchestrator freezes and commits the G6 raw output under experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Freeze of the G6 raw output, then the documentation-engineer write-up with these labels kept.

---


## 20. experiment-engineer, WO-16-E5 (phase 16): G7 eval-reproducibility, --phase 16 --execute, at HEAD 28a451e

Completed 2026-11-24 16:37:27Z. Status as reported: FAILED. Verbatim:

G7 (eval-reproducibility) ran to the end this time, and WSL was not killed, but the run is FAILED because of one failing test in `sbt clean check`. Every other step passed: CLONE, all four REDERIVE runs (byte-identical), DEPLOY, ER-REPLAY, and HADOOP-REPLAY (51 of 51 record counts equal). I did not retry. I edited and committed nothing. The earlier failed attempt is untouched.

## Run
- **run_id:** eval-reproducibility.20261124T155002Z.f1d73ee1ccb9
- **DONE line, verbatim:** `DONE status=FAILED run_id=eval-reproducibility.20261124T155002Z.f1d73ee1ccb9 exit=1`
- **Validation:** `OK manifest=experiments/eval-reproducibility/manifest.json experiment=eval-reproducibility kind=evaluation sha256=262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02 stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Binding:** `BIND-TOOLS commitSha=11874a93ce3bfa525b48de15ec461a1547593c56 head=28a451eda5c085ca572f622b575b0d359175fdb0`. 25 pinned inputs verified.
- **Timing:** 2026-11-24T15:50:02Z to 16:35:25Z UTC, 2723 s, against a 300-minute cap.
- **Outcome:** exitStatus `{"code":1,"driverExitCode":1,"outcome":"failed","reason":"the driver exited 1"}`.
- **Recorded failures:**
  - BUILD at 16:26:23Z: "sbt -batch clean check exit 1 in the fresh clone (sbt-clean-check.log)"
  - EXECUTE at 16:35:22Z: "the driver exited 1 (see driver-stderr.txt)"
- **driver-stderr.txt** is empty (0 bytes).
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\runs\eval-reproducibility.20261124T155002Z.f1d73ee1ccb9\raw\SHA256SUMS, sha256 **32eaae6c7de004fe4e4ae2bb7b30998f706c372910ba1ea4aad8a85077b54153**.
- **`sha256sum -c` in WSL:** OK for all 255 entries. readOnlyEnforced=true.

**Memory** (`free -m` every 20 s; 138 samples written to C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g7-mem.log, not the repository)
- **Before:** 7943 MB total, 505 MB used, 7286 MB available. Swap 16384 MB (/dev/sdc partition), 0 B used. 8 CPUs.
- **Peak:** 5586 MB used, with a minimum of 2181 MB available, at 16:08:15Z during BUILD.
- **Swap:** 0 MB used in every sample.
- **After:** 516 MB used, 7257 MB available.
- **Conclusion:** the raised limit was enough, and memory did not cause this failure.

## steps.tsv rows, verbatim
```
CLONE	pass	fresh clone at 11874a93ce3bfa525b48de15ec461a1547593c56, tree clean
REDERIVE exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4	pass	14 derived files byte-identical
REDERIVE exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde	pass	14 derived files byte-identical
REDERIVE exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47	pass	19 derived files byte-identical
REDERIVE exp-b-hadoop-burst.20261123T144255Z.019d29e6c024	pass	19 derived files byte-identical
DEPLOY	pass	every DEPLOYED record is from an approved plan (deploy-check.json)
BUILD	fail	sbt -batch clean check exit 1 in the fresh clone (sbt-clean-check.log)
ER-REPLAY	pass	summary.json equal to er-exp-a-20261121T223026Z apart from runId
HADOOP-REPLAY	pass	record counts equal to A1 for every job and export table
```

- **REDERIVE** (rederive.tsv): every derive exited 0 with changed=none and result identical: A1 14/14, A2 14/14, B1 19/19, B2 19/19 files.
- **DEPLOY:** stdout `OK records=23 deployed=13 fromApprovedPlan=13`.

### BUILD (FAILED)
- **Driver stdout:** `OK reports=237` and `OK tests=2108 failures=1 errors=0`.
- **sbt result:** `[info] *** 1 TEST FAILED ***` / `[error] Failed tests:` / `[error] 	scholarchain.tests.adversarial.api.DownstreamTimeoutSpec` / `[error] (contractTests / Test / test) sbt.TestsFailedException: Tests unsuccessful` / `[error] Total time: 1765 s (0:29:25.0)`
- **The failing test, verbatim:**
  - `R-ADV19-TO-SYNC: a hung workflow makes a SYNC query 504 with its job ID; the job agrees *** FAILED *** (2 seconds, 617 milliseconds)`
  - `1983 was not less than 1500 a SYNC query with a 200 ms deadline over a 2500 ms workflow took 1983 ms (status 504, body {... "code":"TIMEOUT","status":504 ...}) (DownstreamTimeoutSpec.scala:137)`
  - It returned the correct 504 TIMEOUT, but after 1983 ms, beyond its 1500 ms bound.
  - This is a timing assertion in a test-engineer suite (tests/contracts). Whether it is environment timing under load or a defect is for test-engineer or service-engineer to diagnose, not me.
- **Per suite** (build.json from the JUnit reports: tests / failures / errors / skipped):

| Suite | Tests | Failures | Errors | Skipped |
|---|---|---|---|---|
| entity-resolution | 189 | 0 | 0 | 0 |
| hadoop | 141 | 0 | 0 | 0 |
| rag | 259 | 0 | 0 | 0 |
| services | 204 | 0 | 0 | 0 |
| spark | 149 | 0 | 0 | 0 |
| storage | 490 | 0 | 0 | 0 |
| tests/contracts | 613 | 1 | 0 | 0 |
| tests/spark-fixtures | 63 | 0 | 0 | 0 |
| **Total** (237 suites) | **2108** | **1** | **0** | |

- **sbt summary lines** also show rag as `succeeded 258, failed 0, canceled 1`.
- **Two core suites missing from build.json:** the sbt log has two more `Tests: succeeded 774, failed 0` lines (lines 3361 and 3376, almost certainly core on Scala 3 and on Scala 2.12). Those 1548 tests do not appear in build.json or sbt-test-reports, so the 2108 total leaves out core.

### ER-REPLAY (pass)
- Driver stdout `OK differences=0`.
- er-replay.json: `differences: []`. The only masked field is runId, and its reference and replay values are identical (run:v1:c777d56a…370f), masked because "runId is derived from the code version".

### HADOOP-REPLAY (pass)
The local bounded pipeline ran on Experiment A's inputs. Driver stdout `OK compared=51 differences=0`. hadoop-replay.json: replayRunId run:v1:75a6e71c…5bf4, a1Derived exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4, jobsCompared 9, countsCompared 51, `"differences":[]`, result "equal record counts". Every compared count, given as A1 = replay, all equal:

| Job | MAP_INPUT_RECORDS | MAP_OUTPUT_RECORDS | REDUCE_INPUT_RECORDS | REDUCE_OUTPUT_RECORDS |
|---|---|---|---|---|
| j01-dblp-extract | 15000 | 29868 | 14946 | 0 |
| j02-source-normalize | 1395 | 2292 | 2292 | 0 |
| j03-exact-identifier-index | 15727 | 43366 | 43366 | 0 |
| j04-exact-identifier-join | 53342 | 116621 | 116621 | 0 |
| j05-blocking-key | 63027 | 341880 | 341880 | 0 |
| j06-candidate-join | 38626 | 863181 | 863181 | 0 |
| j07-publication-team | 14934 | 14934 | 14934 | 0 |
| j08-coauthor-pair-expansion | 14923 | 14923 | 14923 | 0 |
| j09-graph-candidate-export | 671637 | 672529 | 672529 | 0 |

J09 export tables (records): abstracts 194, author-affiliations 892, author-mentions 54787, author-paper 53391, exact-matches 23230, institutions 405, match-candidates 384514, orcid-profiles 199, pair-candidates 109129, source-extras 394, teams 14923, topics 160, venues 49, work-links 14934, works 15328.

SPILLED_RECORDS and REDUCE_SHUFFLE_BYTES are information only, by the rule. Spills are equal. Shuffle bytes differ slightly, for example j01 6671393 against 6697138.

## Spark test reports (for G2)
- **They exist,** as sanitized JUnit XML under raw/results/sbt-test-reports/ of this run:
  - C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\runs\eval-reproducibility.20261124T155002Z.f1d73ee1ccb9\raw\results\sbt-test-reports\modules\spark\ has 15 files, for example TEST-scholarchain.spark.KnownGraphSpec.xml, CommunitiesSpec, ComponentsSpec, CorenessSpec and PathsSpec. They cover 149 tests with 0 failures.
  - C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\runs\eval-reproducibility.20261124T155002Z.f1d73ee1ccb9\raw\results\sbt-test-reports\tests\spark-fixtures\ has 13 files, for example TEST-scholarchain.sparkfixtures.CollaborationFixtureSpec.xml. They cover 63 tests with 0 failures.
- **They come from a FAILED run.** Whether G2 may use them is a human decision. The failing test is in tests/contracts, not in a Spark suite.

## Report contract

STATUS: FAILED
OWNER: experiment-engineer
WORK ORDER: WO-16-E5 (phase 16): G7 eval-reproducibility, --phase 16 --execute, at HEAD 28a451e
FILES CREATED: Written by the runner only, never edited: 255 files under C:\Users\majee\scholarchain-cloud\experiments\eval-reproducibility\runs\eval-reproducibility.20261124T155002Z.f1d73ee1ccb9\raw\ (run-start.json, run-record.json, manifest.json, inputs.tsv, driver-stdout.txt, driver-stderr.txt, SHA256SUMS, and results\: steps.tsv, rederive.tsv, rederive.log, deploy-check.json, build.json, sbt-clean-check.log, sbt-test-reports\**, er-replay.json, er-replay.log, hadoop-replay.json, hadoop-replay.tsv, hadoop-replay.log, driver-failures.tsv). Scratchpad files: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g7run.sh, g7mon.sh, g7-run.log, g7-mem.log, g7r.sh, g7s.sh, g7t.sh
FILES MODIFIED: none
COMMANDS RUN: WSL state check (HEAD 28a451e, clean; free -m; swapon --show); in the background, `bash experiments/_eval/run.sh --manifest experiments/eval-reproducibility/manifest.json --phase 16 --execute` with output to the scratchpad (DONE status=FAILED, exit 1); a `free -m` monitor every 20 s to the scratchpad; `sha256sum -c SHA256SUMS` (255 OK); read-only jq, grep and sed of the run record and results. No retry, no AWS call, no commit.
TEST RESULTS: sbt clean check in the fresh clone exited 1: 2108 tests in the JUnit reports with 1 failure (DownstreamTimeoutSpec R-ADV19-TO-SYNC, 1983 ms not less than 1500 ms), 0 errors. The two 774-test core suites passed but are missing from the reports.
VALIDATION RESULTS: manifest sha256 262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02, all stages passed; run_id eval-reproducibility.20261124T155002Z.f1d73ee1ccb9; commitSha 11874a93…3c56, HEAD 28a451ed…5fdb0; raw at experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/ (255 files, read-only enforced); SHA256SUMS sha256 32eaae6c7de004fe4e4ae2bb7b30998f706c372910ba1ea4aad8a85077b54153, seal verified. Steps: CLONE pass, REDERIVE 4 of 4 pass, DEPLOY pass, BUILD fail, ER-REPLAY pass, HADOOP-REPLAY pass (51 of 51 equal).
ASSUMPTIONS: The two unattributed 774-test lines are the two core builds; I infer this from the count and did not verify the attribution.
RISKS: The single failure is a timing bound (1983 ms against 1500 ms) measured while the machine was under build load. A rerun might pass, but I did not retry, as ordered. build.json and sbt-test-reports leave out core, so "2108 tests" understates the build.
MANUAL ACTION REQUIRED: The orchestrator freezes this run as FAILED. The human decides whether to route DownstreamTimeoutSpec R-ADV19-TO-SYNC to test-engineer (the suite owner) or service-engineer (the code under test), whether to rerun G7, and whether G2 may use the Spark reports from this run.
BLOCKED-ON OWNER: human (routing of the failing test and any G7 rerun)
BLOCKED-ON EVIDENCE: sbt-clean-check.log:4068 `R-ADV19-TO-SYNC ... *** FAILED ***`, plus `1983 was not less than 1500 ... (DownstreamTimeoutSpec.scala:137)`; steps.tsv `BUILD	fail	sbt -batch clean check exit 1 in the fresh clone (sbt-clean-check.log)`; `DONE status=FAILED run_id=eval-reproducibility.20261124T155002Z.f1d73ee1ccb9 exit=1`
NEXT GATE: Freeze the G7 raw output, then the human's routing decision on the failing test, then G2 with the Spark reports (subject to that decision).

---


## 21. experiment-engineer, WO-16-E6 (phase 16): G2 eval-graph-correctness, --phase 16 --execute, at HEAD 677004f

Completed 2026-11-24 16:54:09Z. Status as reported: FAILED. Verbatim:

G2 (eval-graph-correctness) is FAILED, so most of the group 2 measures do not exist yet. GraphAudit.java crashed on its last read, before it wrote anything. That crash is a defect in the tool, not in the data. The known small-graph check did pass on the G7 Spark reports: 7 suites, 55 tests, all passed. The runner and driver accepted reports from a FAILED G7 run without objection. I did not retry and did not edit any manifest, tool or raw file. Nothing is committed.

## Run
- **run_id:** eval-graph-correctness.20261124T165139Z.b33b85284b5a
- **DONE line, verbatim:** `DONE status=FAILED run_id=eval-graph-correctness.20261124T165139Z.b33b85284b5a exit=1`
- **Validation:** `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Binding:** `BIND-TOOLS commitSha=11874a93ce3bfa525b48de15ec461a1547593c56 head=677004fb73127eb5a88b23422954abfd1488a07f`. 4 pinned inputs verified.
- **Timing:** 2026-11-24T16:51:39Z to 16:52:49Z UTC, 70 s, against a 60-minute cap.
- **Outcome:** exitStatus `{"code":1,"driverExitCode":1,"outcome":"failed","reason":"the driver exited 1"}`.
- **Recorded failures:**
  - GRAPH-AUDIT at 16:52:47Z: "GraphAudit.java exited 1"
  - EXECUTE at 16:52:49Z: "the driver exited 1 (see driver-stderr.txt)"
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\runs\eval-graph-correctness.20261124T165139Z.b33b85284b5a\raw\SHA256SUMS, sha256 **6292bbc5d8e6e47e35131f780a064a1ef97bf535f3afdd47b1de539a3a20bf88**.
- **`sha256sum -c` in WSL:** OK for all 9 entries (driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, results/driver-failures.tsv, results/known-graph-source.tsv, results/known-graph.json, run-record.json, run-start.json). readOnlyEnforced=true.
- **Memory:** peak 1829 MB used at 16:52:38Z, swap 0 MB, 5 samples. The monitor log is in the scratchpad.

**The failure** (driver-stderr.txt, verbatim):
```
Exception in thread "main" org.apache.spark.sql.AnalysisException: [UNABLE_TO_INFER_SCHEMA] Unable to infer schema for Parquet. It must be specified manually.
	...
	at org.apache.spark.sql.DataFrameReader.parquet(DataFrameReader.scala:548)
	at GraphAudit.audit(GraphAudit.java:279)
	at GraphAudit.main(GraphAudit.java:318)
```

**Cause** (from reading the code and a read-only listing; interpretation):
- GraphAudit.java:277-279 reads `integrity-violations/` as Parquet whenever the directory exists.
- In the pinned Phase 6 Spark output (spark-c-20261109T024139Z, run-v1-be631441…), that directory holds only `_SUCCESS` (0 bytes) and `._SUCCESS.crc`, with 0 Parquet files. This most likely means the Phase 6 job recorded no integrity violations.
- Spark cannot infer a schema from an empty dataset, so the tool threw an exception. It treats "no violations recorded" as an error instead of as an empty count.
- The exception came before graph-audit.json and provenance-audit.tsv were written (GraphAudit.java:322-323), so every measure the audit had already computed in memory was lost.
- The tool's tests evidently do not cover an empty violations directory.

## Group 2 measures
| Measure | Value | Citation |
|---|---|---|
| Referential integrity | not available | GraphAudit failed before writing graph-audit.json |
| Duplicate rate | not available | same |
| Orphan rate | not available | same |
| Coauthor-edge support rate | not available | same |
| Sampled provenance audit (seed 20261123, n=100, window 1964-2026) | not available | provenance-audit.tsv not written |
| Recorded integrity violations | not measured by this run | the input directory holds no Parquet files (a read-only listing outside raw/; not part of the run's record) |
| Known small graphs | 7 suites, 55 tests, all passed (`OK suites=7 tests=55 allPassed=True`) | raw/results/known-graph.json |

Known small-graph results, per suite (all failure 0, error 0, skipped 0):
- **Degree, weights, years, representative works, canonical edges and support:** scholarchain.spark.KnownGraphSpec, 13/13 passed (TEST-scholarchain.spark.KnownGraphSpec.xml).
- **Components:** ComponentsSpec 6/6 and ConnectedLabelsSpec 5/5 passed.
- **Paths** (bounded shortest paths, ties, depth bound, unreachable pairs, exact estimates on a 6-cycle, P4 and K1,3): PathsSpec 11/11 passed.
- **Communities, cross-community edges and bridge measures:** CommunitiesSpec 8/8 passed.
- **k-core** (path 1; triangle plus pendant 2 and 1; 5-clique 4; two 4-cliques joined by a bridge 3; star 1 with isolated 0): CorenessSpec 8/8 passed.
- **Temporal changes:** TemporalSpec 4/4 passed.

## Source of the Spark test reports
- **Where they come from:** G7 run **eval-reproducibility.20261124T155002Z.f1d73ee1ccb9**. That run failed in BUILD on one unrelated tests/contracts timing test (DownstreamTimeoutSpec R-ADV19-TO-SYNC, 1983 ms against a 1500 ms bound). Every Spark suite in it passed.
- **Recorded in raw/results/known-graph-source.tsv:** `run	eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` and `sha256sums	32eaae6c7de004fe4e4ae2bb7b30998f706c372910ba1ea4aad8a85077b54153`. The driver verified that run's SHA256SUMS before reading.
- **Path read:** experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/modules/spark/. It holds 15 files, of which known-graph.py used the 7 suites listed above. The same run also has tests/spark-fixtures/ with 13 files and 63 tests, but G2 does not use them.
- **No outcome check:** the driver picks the latest committed G7 run that has Spark reports and a verified SHA256SUMS. It does not look at that run's outcome, so no tool change was needed to use them.

## What unblocking takes (human decision)
- **(a)** Fix GraphAudit.java so it treats an `integrity-violations/` directory with no Parquet files as zero recorded violations, and add a test with that fixture. I own experiments/**, but G2's approval binds its tools, so this needs a new commitSha pin, a new checksum approval and a new G2 run.
- **(b)** Accept this FAILED run as the G2 record. The measures above would then stay "not available".
- **(c)** Something else.

## Report contract

STATUS: FAILED
OWNER: experiment-engineer
WORK ORDER: WO-16-E6 (phase 16): G2 eval-graph-correctness, --phase 16 --execute, at HEAD 677004f
FILES CREATED: Written by the runner only, never edited. Under C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\runs\eval-graph-correctness.20261124T165139Z.b33b85284b5a\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, results\driver-failures.tsv, results\known-graph-source.tsv, results\known-graph.json. Scratchpad files: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g2run.sh, g2mon.sh, g2-run.log, g2-mem.log, g2r.sh, g2iv.sh
FILES MODIFIED: none
COMMANDS RUN: WSL state check (HEAD 677004f, clean, free -m, java 17.0.21); in the background, `bash experiments/_eval/run.sh --manifest experiments/eval-graph-correctness/manifest.json --phase 16 --execute` (DONE status=FAILED, exit 1) with a `free -m` monitor to the scratchpad; `sha256sum -c SHA256SUMS` (9 OK); jq of run-record.json; read-only `find` listing of the pinned integrity-violations input directory; Read of GraphAudit.java and known-graph.json. No retry, no AWS call, no commit.
TEST RESULTS: not applicable (known-graph.py read the G7 reports: 7 suites, 55 tests, all passed)
VALIDATION RESULTS: manifest sha256 dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971, all stages passed; run_id eval-graph-correctness.20261124T165139Z.b33b85284b5a; commitSha 11874a93…3c56, HEAD 677004fb…a07f; raw at experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T165139Z.b33b85284b5a/raw/ (9 files, read-only enforced); SHA256SUMS sha256 6292bbc5d8e6e47e35131f780a064a1ef97bf535f3afdd47b1de539a3a20bf88, seal verified. The local-path scan passed: the runner recorded no path failure.
ASSUMPTIONS: That an integrity-violations directory with only `_SUCCESS` means zero recorded violations is my reading of the Spark writer's behaviour; I did not verify it against the Phase 6 job code.
RISKS:
- driver-stderr.txt keeps Spark INFO lines that name the WSL Linux user account (e.g. "Changing view acls to: <user>"). That is a user name, not a path, so the path scan does not catch it. Freezing the raw output commits it, and the raw output may not be edited.
- With option (a), any GraphAudit fix needs the full re-pin and approval cycle.
MANUAL ACTION REQUIRED: The orchestrator freezes this run as FAILED. The human chooses (a) a GraphAudit fix with a test, a re-pin and re-approval, and a G2 rerun; (b) accepting the FAILED run; or (c) something else. The human also decides whether the user name in driver-stderr.txt is acceptable in the committed evidence.
BLOCKED-ON OWNER: human (the tool change voids G2's approval)
BLOCKED-ON EVIDENCE: driver-stderr.txt `[UNABLE_TO_INFER_SCHEMA] Unable to infer schema for Parquet ... at GraphAudit.audit(GraphAudit.java:279)`; the pinned input integrity-violations/ holds only `_SUCCESS` and `._SUCCESS.crc` (0 Parquet files); `DONE status=FAILED run_id=eval-graph-correctness.20261124T165139Z.b33b85284b5a exit=1`
NEXT GATE: Human decision on G2. If the fix route is chosen: GraphAudit fix with a failing-then-passing test, commit, re-pin, approval, then G2 --execute.

---


## 22. test-engineer, WO-16-T1 (phase 16): read-only diagnosis of DownstreamTimeoutSpec R-ADV19-TO-SYNC (G7 run eval-reproducibility.20261124T155002Z.f1d73ee1ccb9)

Completed 2026-11-24 16:55:40Z. Status as reported: COMPLETE. Verbatim:

## WO-16-T1: R-ADV19-TO-SYNC diagnosis (read-only)

**Verdict: (a), the timing bound is too tight under full build load.** I found no slow timeout path in services. Confidence is high but not proven: no record splits the 1982 ms into its parts (see "What would settle it"). No service-engineer defect is raised.

### 1. What the test measures
- **The test itself.** It is in `tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala`.
  - The deadline is `sync-timeout-millis = 200` (:94).
  - The workflow sleeps 2500 ms (:135).
  - Only `api.post` is timed (:57-61, :136), and the bound is `ms < 1500` (:137-141).
  - A one-time warm-up (:110-130) runs the success path and the deadline path (gated workflow, 50 ms deadline) before the measurement. So the measured request is warm.
- **The harness calls the app directly.** It calls `ApiApplication.handle` in process (`ApiKit.scala:320-325`). There is no HTTP transport and no socket in the measured path.
- **Every test gets a new stack.** `withApi` (ApiKit.scala:354-358) builds a new Api each time: its own runner, guard pools and in-memory registry (`ApiApplication.scala:120-122`, `:225`).
- **The workflow blocks a worker thread, not the caller.** `ScriptedWorkflow.run` blocks in `Thread.sleep` (ApiKit.scala:161) on a query-worker thread and holds no lock.

### 2. The services path, and where the time could go
1. **The deadline is fixed before any registry write.** `QueryService.start` computes `deadlineAt = now + timeoutMillis` (QueryService.scala:130, :141). Only then does it call `jobs.create` (:150) and `runner.submit` (:163), and SYNC then calls `runner.await(jobId, deadlineAt)` (:229). Time spent before the deadline is already counted inside the 200 ms.
2. **The workflow runs on its own thread.** `JobRunner.submit` puts `work` on the `query-worker` pool and schedules `expire` on the `query-deadline` timer at `timeoutMillis` (JobRunner.scala:80-90, :149-161). The workflow runs inline under the guard on the worker thread, not on the caller's thread (JobRunner.scala:247-255; the workflow is not isolated: ResilientGuard.scala:85-92, :362-366).
3. **The caller waits only until the deadline.** It waits on a `CompletableFuture` with `get(max(0, remaining))` (JobRunner.scala:186). It never joins the worker. On timeout, `atDeadline` calls `jobs.expire` (JobRunner.scala:179-182, :196).
4. **The expire step is short.** `jobs.expire` is one read plus one compare-and-set write, retried at most `MaxRounds = 4` times on conflict (Jobs.scala:340-379, :388). Then the FAILED/TIMEOUT record is mapped to the 504 with the job ID (QueryService.scala:236-244).
5. **No retry or backoff delay applies.**
   - The in-memory registry's retry sleeper does nothing (InMemoryJobRegistry.scala:27).
   - The registry's store lock covers only the in-memory map operation (:56-65).
   - The guard's `job-registry` policy is `max-attempts = 1` with zero backoff (api-example.conf:182-191).
   - The circuit breaker only gates, it does not wait (ResilientGuard.scala:178-189).
6. **A registry timeout is ruled out.**
   - A registry call times out only at `timeout-ms = 2000` (RegistryDeadline.scala:56; api-example.conf:74). The router measured 1982 ms, which is under 2000 (log :3992).
   - The body carries the job-deadline message "the query did not finish within its deadline" (Jobs.scala:86). A registry timeout would say "the job-registry dependency did not answer within its deadline" (Downstream.scala:43-45).
7. **Waiting for the workflow is ruled out.** 1982 ms is less than the 2500 ms sleep, so the response did not wait for the workflow to finish.
8. **The time was spent inside the service call.** `Router.handle` logged `POST /v1/query status=504 millis=1982 requestId=req-1` (Router.scala:69, :122-126; log :3992). So about 1780 ms passed between the 200 ms deadline and the response, inside the app's request handling, not in the test harness. That time can only be CPU and scheduling delay:
   - the caller and timer threads waking late from the timed wait;
   - the hand-offs to the registry call pool;
   - JSON encoding of the job record;
   - the synchronous logback write.

   None of these is a timed wait that could add about 1.8 s.
9. **The warning just before the measured request is not the cause.** Log :3924 shows `job registry failure at finish job=q-2 reason=Timeout`. That is the warm-up's gated job, finishing after its Api was closed (`ApiApplication.close` at :172-183 shuts down the registry pool, and the interrupt then reads as a Timeout at RegistryDeadline.scala:66-69). It belongs to a different Api instance with no shared state. The measured Api started at :3925.

### 3. Build load and earlier results
- **The contract suites run in parallel in sbt's own JVM, beside the forked Spark fixture JVM.**
  - `contractTests` uses only `commonSettings` (build.sbt:40-58, :243-246). So it is not forked and keeps sbt's default `Test / parallelExecution := true`.
  - Only `platformTestSettings` forces fork and serial execution (build.sbt:80-85). Those settings apply to hadoop, sparkAnalytics and sparkFixtureTests (:141, :170, :252).
  - `markTestRun` runs `contractTests` and `sparkFixtureTests` together through `.all(...)` (build.sbt:347).
  - No `.jvmopts`, `.sbtopts` or `concurrentRestrictions` exist, so sbt's default heap and parallelism apply.
- **Suites overlapped in the failing window.**
  - The JUnit XML timestamps in `raw/results/sbt-test-reports/tests/contracts/` show DownstreamTimeoutSpec (10:16:11, 6.9 s) overlapping about 15 other contract suites. Examples: TruncatedDblpXmlSpec (6.3 s), LoaderMainHostileSpec (10.4 s), AdversarialGiantTeamSpec (3.3 s), MalformedMetadataSpec, IngestionEntryPointSpec, HttpIdempotencySmokeContractSpec.
  - During the measured 15.651Z to 17.633Z window, the log shows the Spark fixture JVM starting its SparkContext (driver, Netty, BlockManager; log :3900-3956). It also shows contract suites finishing, among them AdversarialGiantTeamSpec with a 1.5 s test (:3957-3991).
- **Results under each condition:**

| Condition | Run | Result |
|---|---|---|
| Warm, isolated testOnly (WO-13-15) | Measured request in the test | 216 ms WSL, 234 ms Windows |
| Warm, isolated testOnly (WO-13-15) | 5 probe requests | WSL 208-219 ms, Windows 206-221 ms |
| Phase 13 after the warm-up | Full runs and reruns | Passed every time (repair-04.md:55, :98, :102) |
| Phase 11, before the warm-up | | 9/0/0 (phase-11/agent-report.md:424) |
| Cold, before the warm-up | WO-13-11 | Failed at 2461 and 1983 ms (repair-03.md:302-303) |
| Cold warm-up attempt | WO-13-15 | Instant workflow took 1255 ms (repair-03.md:564) |
| Cold probe JVM | WO-13-15 | First query took 2173 ms (repair-03.md:574-576) |
| Full build load, this G7 run | Measured request | 1982 ms router, 1983 ms test |

  The WO-13-15 measurements are at repair-03.md:569-576. The repeated 1983 is a coincidence; the WO-13-11 one was the old, cold assertion at line 99.
- **Sibling tests in the same suite show the same pattern under load.**
  - R-ADV19-TO-GRAPH has a 150 ms attempt timeout. The router measured 2855 ms for it under heavy WSL load (phase-13/repair-02.md:216). It also failed at 1514 ms under memory pressure, then passed when rerun alone (repair-04.md:612, :626; phase-13/human-gate.md:89, :155).
  - In this G7 run, a services module test also logged a 504 after 1258 ms (log :589).
- **The earlier G7 attempt (d0b570f) gives no data.** Its log, `eval-reproducibility.20261124T122548Z.c969f345df61/.../sbt-clean-check.log`, ends at a Spark PathSpec and never reached contractTests. So it has no DownstreamTimeoutSpec result.

### 4. Conclusion and the test change I would propose after the freeze
**Conclusion (a).** The response was correct: 504 TIMEOUT with its job ID. It came before the workflow could finish and was not caused by a registry timeout, retry or join. The extra about 1.8 s matches thread starvation from parallel suites in sbt's JVM plus the forked Spark JVM starting up. It does not match any code path.

**Residual risk.** I cannot rule out a GC or safepoint pause, or contention on the synchronous log appender: there are no GC logs, JFR recordings or thread dumps. Neither would be a slow timeout path in services.

**What would settle it.** Rerun with any of these:
- The job record's `submittedAt`, `startedAt` and `finishedAt` added to the failure message. This splits the time before the deadline from the time after it.
- `-Xlog:gc*,safepoint` on the test JVM.
- A thread dump triggered at 700 ms.
- 20 isolated reruns, compared with 20 runs under `sbt check`.

**Proposed change (tests/** only, not made, because of the freeze):**
1. Assert the property itself, which does not depend on load. Hold the workflow on a `workflow.block()` gate that is released only after the response arrives. Then assert:
   - the 504 TIMEOUT came back while the gate was still closed;
   - `workflow.calls == 1`.
2. Keep a wide wall-clock check (for example under 5000 ms, with a 10 s gate timeout) only to catch a hang.
3. Put the job record's timestamps in the failure message.
4. Keep the existing jobId, FAILED/TIMEOUT and 409 JOB_FAILED assertions.

The same approach would fit R-ADV19-TO-GRAPH (:70) and TO-REQ (:157). Running timing-sensitive suites in a serial or forked test group would be a build change, which is `build-engineer`'s to decide.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-16-T1 (phase 16): read-only diagnosis of DownstreamTimeoutSpec R-ADV19-TO-SYNC (G7 run eval-reproducibility.20261124T155002Z.f1d73ee1ccb9)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: Read, Grep and Glob on tests/**, modules/services/**, modules/storage/** (jobs), build.sbt, docs/agent-runs/**, and the frozen G7 log and JUnit XML. Bash, read-only: git log on the spec and ApiKit; git show --stat d0b570f; git show d0b570f:<sbt-clean-check.log> | grep/tail; sed on phase-16/human-gate.md; find/grep/sed over the frozen JUnit XML headers; cat .jvmopts/.sbtopts (absent). No sbt and no tests were run. Nothing was written.
TEST RESULTS: none run (read-only). Observed in the frozen G7 log: DownstreamTimeoutSpec 8 passed / 1 failed / 0 skipped. Failing test: R-ADV19-TO-SYNC (DownstreamTimeoutSpec.scala:137), owner test-engineer (timing bound). contractTests 612 passed / 1 failed (log :4713); sparkFixtureTests 63/0 (log :4797).
VALIDATION RESULTS: The router measured the failing request at 1982 ms (log :3992). That is under the 2000 ms registry timeout and under the 2500 ms workflow sleep. The body carries the job-deadline message, not the registry-timeout message. Warm isolated measurements earlier were 206-234 ms (phase-13/repair-03.md:569-576).
ASSUMPTIONS: The XML timestamps of tests/contracts suites (one JVM) show which suites overlapped. sbt's default Test / parallelExecution (true) applies to contractTests, because build.sbt sets neither fork nor parallelExecution for it. The 1983 ms here and the 1983 ms in WO-13-11 are a coincidence.
RISKS: A GC or safepoint pause, or contention on the synchronous logback appender, is not excluded (no GC logs or thread dumps). The bound will keep failing intermittently under `sbt check` load until the test is changed. The sibling bounds at DownstreamTimeoutSpec.scala:70 and :157 share this risk.
MANUAL ACTION REQUIRED: After the freeze, the human decides whether to issue a test-engineer work order for the proposed change, and optionally a build-engineer work order to serialize or fork timing-sensitive contract suites.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none (no services defect found; the code evidence is JobRunner.scala:175-221, QueryService.scala:130-163 and :229-247, Jobs.scala:340-379, InMemoryJobRegistry.scala:27, api-example.conf:74 and :182-191)
NEXT GATE: Human review of this diagnosis in the phase 16 gate. After the freeze, the proposed test change, then `sbt check` in WSL observed green.
```

---


## 23. experiment-engineer, WO-16-E7 (phase 16): GraphAudit treats an empty integrity-violations table as zero, with a test that fails without the fix; no manifest change, no run

Completed 2026-11-24 18:21:41Z. Status as reported: COMPLETE. Verbatim:

GraphAudit now counts an integrity-violations directory that holds only `_SUCCESS` (and `.crc` files) as zero recorded violations. A data file that cannot be read still fails. The new test fails on the old code with the `UNABLE_TO_INFER_SCHEMA` crash and passes with the fix. Both test suites and a full `sbt check` pass. Everything stays inside experiments/eval-graph-correctness/. No manifest change, no run, no commit.

**The fix** (GraphAudit.java, one hunk at line 277, 10 lines added and 1 changed)
- Before reading Parquet, the code walks `integrity-violations/`. It reads the directory only if there is at least one regular file whose name does not start with `_` or `.`, which is the rule Spark itself uses for hidden files. Otherwise the result is an empty violations map, meaning 0.
- An unreadable listing raises `AuditError`. A directory that does hold a data file is read exactly as before, so a corrupt file still fails.
- Diff:
```
-    if (Files.isDirectory(iv)) {
+    // A run with no recorded violation writes only _SUCCESS (and .crc files): zero violations. Any visible
+    // data file is read as Parquet, so an unreadable one still fails. Hidden names follow Spark (_ or . prefix).
+    boolean hasData;
+    try (java.util.stream.Stream<Path> files = Files.isDirectory(iv) ? Files.walk(iv) : java.util.stream.Stream.empty()) {
+      hasData = files.anyMatch(f -> Files.isRegularFile(f) && !f.getFileName().toString().startsWith("_")
+          && !f.getFileName().toString().startsWith("."));
+    } catch (IOException e) {
+      throw new AuditError("integrity-violations cannot be listed: " + e.getMessage());
+    }
+    if (hasData) {
```
- **Other tables:** I changed no other table. researchers, works, authored, coauthor-edges and coauthor-edge-support are read through the `parquet()` helper (line 115) and are required tables. If one of them is empty the run is broken, and failing on the missing-column check is the right behaviour there. The J09 export is read as JSON part files, not through this path.

**The test** (test-tools.sh, 17 lines added after the write-once check)
- **Fixture:** `run-noviol`, a copy of the synthetic run whose `integrity-violations/` holds only an empty `_SUCCESS` and a `._SUCCESS.crc`.
- **Checks:**
  1. Exit 0, graph-audit.json is written, the log has no `UNABLE_TO_INFER_SCHEMA`, and recordedIntegrityViolations is empty with a sum of 0.
  2. Every other figure equals the full synthetic run.
  3. A guard fixture `run-badviol` adds a corrupt `part-00000.snappy.parquet`; GraphAudit must exit non-zero and write no graph-audit.json.
- **Extra output line:** the suite prints the exception line from the fixture log when the crash happens, so the failure cause shows up in the output.

**Before and after** (WSL, SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local)
- **Before the fix:** `DONE status=FAILED passed=27 failed=2`, with `INFO GraphAudit log: AnalysisException: [UNABLE_TO_INFER_SCHEMA] Unable to infer schema for Parquet`. The two failures:
  - `integrity-violations holding only _SUCCESS: exit 0, graph-audit.json written, 0 recorded violations`
  - `... every other figure equals the full run`
  - The guard check passed on the old code too, as expected.
- **After the fix:**
  - test-tools.sh: `DONE status=PASSED passed=29 failed=0`, exit 0.
  - experiments/_eval/tests/test-run.sh: `DONE status=PASSED passed=45 failed=0`, exit 0.

**`sbt check` from the repository root**
- I ran it because the stop hook (verify-tests-ran, TESTS-STALE) required it after the GraphAudit.java change.
- Run in WSL from 17:14:35Z to 18:19:18Z, exit 0: `tests reported: 3656 (succeeded 3655, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0)`, `all check steps passed; updated .../.claude/.last-test-run`, `[success] Total time: 3794 s`.
- The sbt task wrote the marker itself; I did not touch it.
- DownstreamTimeoutSpec passed this time: tests/contracts reported 613 succeeded, 0 failed.

**Untracked files:** WSL `git status --short --untracked-files=all` shows only the two modified files. There are no class files, `__pycache__` or Spark scratch in the repository; the tests run under `mktemp -d`.

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E7 (phase 16): GraphAudit treats an empty integrity-violations table as zero, with a test that fails without the fix; no manifest change, no run
FILES CREATED: none in the repository. Scratchpad helpers: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g2t.sh, g2t2.sh, sbtcheck.sh, sbt-check.log
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\GraphAudit.java, C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\tools\test-tools.sh
COMMANDS RUN: (WSL) test-tools.sh before the fix (27 passed, 2 failed, crash line shown), test-tools.sh after the fix (29/0), experiments/_eval/tests/test-run.sh (45/0), `sbt -batch check` from the repository root (exit 0, 3655 succeeded, 0 failed, 1 canceled), git status and git diff. No runner run, no AWS call, no commit.
TEST RESULTS: test-tools.sh passed=29 failed=0 (before the fix passed=27 failed=2); test-run.sh passed=45 failed=0; sbt check: tests reported 3656, succeeded 3655, failed 0, errors 0, canceled 1
VALIDATION RESULTS: git diff covers only GraphAudit.java (+10 −1) and test-tools.sh (+17); the tree has no other tracked or untracked change. Manifests and raw outputs are untouched.
ASSUMPTIONS: "No Parquet data files" means no regular file whose name lacks a leading `_` or `.`, which matches Spark's hidden-file rule.
RISKS: G2's approval binds its tools, so the planned re-pin and checksum approval are needed before G2 can run. A non-Parquet visible file in integrity-violations/ would still fail, which is the intended behaviour.
MANUAL ACTION REQUIRED: The orchestrator commits the two files under experiments/**, then sends the G2 re-pin step.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Commit of the fix, then re-pin the G2 manifest to that commit, then the human approves the new checksum, then G2 --execute.

---


## 24. experiment-engineer, WO-16-E7b (phase 16): re-pin the G2 manifest to fix commit 90b4771 and set its approval checksum; no run

Completed 2026-11-24 18:28:44Z. Status as reported: COMPLETE. Verbatim:

The G2 manifest is re-pinned to the fix commit and carries its new checksum. Both static validation and `--require-approval` pass. No other field had to change, because the manifest pins no tool digest. No run, no commit.

**Edits** (experiments/eval-graph-correctness/manifest.json, HEAD 90b4771cdb4d138938e45e43736424b7bac4e053)
1. `$.code.commitSha` changed from `"11874a93ce3bfa525b48de15ec461a1547593c56"` to `"90b4771cdb4d138938e45e43736424b7bac4e053"`.
2. The new canonical checksum, from WSL, is **1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b**. `jq -S -c 'del(.approval)' | sha256sum` and `--checksum` both give it, and it is unchanged after the next edit.
3. `approval.manifestSha256` changed from `"dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971"` to that value. approvedOn stays `"2026-11-24"`, and approver, phase and status are unchanged.

**Validation output** (WSL, exit 0 for both, verbatim)
- Static: `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b stages=10,11,14,12,13`
- `--require-approval`: `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b stages=10,11,14,12,13,20,21`

**`git diff`** (index 8dbd3ad..f27e508, one hunk `@@ -2,12 +2,12 @@`, exactly 2 changed lines)
```
-    "manifestSha256": "dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971",
+    "manifestSha256": "1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b",
...
-    "commitSha": "11874a93ce3bfa525b48de15ec461a1547593c56",
+    "commitSha": "90b4771cdb4d138938e45e43736424b7bac4e053",
```

**`git status --short --untracked-files=all`** (WSL) shows only ` M experiments/eval-graph-correctness/manifest.json`.

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-E7b (phase 16): re-pin the G2 manifest to fix commit 90b4771 and set its approval checksum; no run
FILES CREATED: none in the repository. Scratchpad helpers: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\e7b.sh, C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\e7b2.sh
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\manifest.json (line 5 approval.manifestSha256, line 10 code.commitSha)
COMMANDS RUN: line-anchored sed replacements on lines 10 and 5; in WSL: git rev-parse HEAD, jq canonical sha256, validator --checksum, validator static (exit 0), validator --require-approval (exit 0), git diff, git status --short --untracked-files=all. No runner, no AWS call, no commit.
TEST RESULTS: not applicable
VALIDATION RESULTS: static validation and --require-approval pass at sha256 1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b; the diff is exactly 2 lines; the tree holds only this one modified file.
ASSUMPTIONS: The orchestrator writes the matching EXPERIMENT-APPROVED line in docs/agent-runs/phase-16/human-gate.md (approver salwa, approved_on 2026-11-24, cost_bound_usd=0.00, manifest_sha256=1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b). That line is checked as stage 22 under --phase 16, which was not exercised here.
RISKS: The gate line must match exactly or stage 22 refuses. The G2 run must happen at 90b4771 or a descendant that changes only experiments/**, docs/agent-runs/** or releases/**. G2 still reads the Spark reports from the FAILED G7 run eval-reproducibility.20261124T155002Z.f1d73ee1ccb9, as the human decided.
MANUAL ACTION REQUIRED: The orchestrator records the gate line and commits this manifest with human-gate.md, then sends G2 --execute.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Gate line plus commit, then G2 `run.sh --phase 16 --execute` with an observed DONE status=PASSED line.

---


## 25. experiment-engineer, G2 rerun (eval-graph-correctness, --phase 16 --execute) at HEAD defcbf7

Completed 2026-11-24 18:39:55Z. Status as reported: COMPLETE. Verbatim:

The G2 (eval-graph-correctness) rerun passed. The graph audit found zero violations in every integrity and duplicate check, and every coauthor edge is supported. The one non-zero figure: 810 of 30,656 work rows (2.64%) have no authored row in their window. All 100 sampled edges passed the provenance audit, and the known small-graph check passed on all 7 Spark suites. I edited and committed nothing.

## Run
- **run_id:** eval-graph-correctness.20261124T183734Z.497fefdafd2d
- **DONE line, verbatim:** `DONE status=PASSED run_id=eval-graph-correctness.20261124T183734Z.497fefdafd2d exit=0`
- **Validation:** `OK manifest=experiments/eval-graph-correctness/manifest.json experiment=eval-graph-correctness kind=evaluation sha256=1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b stages=10,11,14,12,13,20,21,22,23,32,31,30`
- **Binding:** `BIND-TOOLS commitSha=90b4771cdb4d138938e45e43736424b7bac4e053 head=defcbf70008be3e911b0d91d99c3f7eafb4563ed`. 4 pinned inputs verified.
- **Timing:** 2026-11-24T18:37:34Z to 18:39:03Z UTC, 89 s.
- **Outcome:** exitStatus `{"code":0,"driverExitCode":0,"outcome":"succeeded","reason":"the driver exited 0"}`, failures `[]`.
- **Driver stdout:** `OK edges=213543 sampled=100 passed=100` and `OK suites=7 tests=55 allPassed=True`.
- **SHA256SUMS:** C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\runs\eval-graph-correctness.20261124T183734Z.497fefdafd2d\raw\SHA256SUMS, sha256 **48ca79923a26112357b5373c829fec2a833116b15f95f8fff547372145ad1719**.
- **`sha256sum -c` in WSL:** OK for all 10 entries (driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, results/graph-audit.json, results/known-graph-source.tsv, results/known-graph.json, results/provenance-audit.tsv, run-record.json, run-start.json). readOnlyEnforced=true.
- **Local-path scan:** passed (the runner recorded no failure).
- **Audited data:**
  - Phase 6 local Spark output run-v1-be631441… (spark-c-20261109T024139Z) and its upstream J09 export run-v1-77cece8b…, Spark 3.5.6.
  - Tables: researchers 96135, works 30656, authored 106782, coauthor-edges 213543, coauthor-edge-support 218200, J09 pair candidates 109129, J09 works 15328.
  - Edges per window: 1964-1999 11154, 1964-2026 106657, 2000-2009 16514, 2010-2019 28427, 2020-2026 50791.

## Group 2 measures
All figures are from raw/results/graph-audit.json unless noted. Each is given as violations / denominator (rate).

**Referential integrity: 0 violations in every check**
| Check | Violations / of |
|---|---|
| Edge endpoint not a researcher of the edge's window | 0 / 427086 endpoints |
| Support edgeId not an edge | 0 / 218200 |
| Support workId not a work of the support row's window | 0 / 218200 |
| Support endpoints or window differ from the edge's | 0 / 218200 |
| Authored researcherId not a researcher of the window | 0 / 106782 |
| Authored workId not a work of the window | 0 / 106782 |
| Edge not in canonical order or a self edge | 0 / 213543 |
| Edge with a null key | 0 / 213543 |

**Duplicate rate: 0 in every check**
| Check | Violations / of |
|---|---|
| (window, researcherId) | 0 / 96135 |
| (window, workId) | 0 / 30656 |
| (window, researcherId, workId, mentionId) authored row | 0 / 106782 |
| edgeId | 0 / 213543 |
| (window, researcherA, researcherB) | 0 / 213543 |
| (edgeId, workId) support row | 0 / 218200 |

**Orphan rate**
| Check | Violations / of | Rate |
|---|---|---|
| Edge without a support row | 0 / 213543 | 0 |
| Researcher without an authored row in its window | 0 / 96135 | 0 |
| **Work without an authored row in its window** | **810 / 30656** | **0.02642223382045929** |

- **Isolated researchers,** reported separately and not an integrity error: 3885 of 96135 ("researchers with no coauthor edge in any window (single-author or self-pair-only work)").

**Coauthor-edge support rate:** 213543 of 213543 supported, rate 1, withoutSupport 0, countMismatch 0. The rule: support rows name exactly jointPublicationCount distinct works and span firstCollaborationYear to lastCollaborationYear.

**Recorded integrity violations:** `{}`, which is 0. The run's integrity-violations directory holds only _SUCCESS, and it is now read as zero by the fixed GraphAudit at 90b4771.

**Sampled provenance audit** (graph-audit.json .provenanceAudit, rows in raw/results/provenance-audit.tsv)
- **Parameters:** window 1964-2026, seed 20261123, n requested 100, sampled 100.
- **Result:** **passed 100, failed 0**, pass rate 1, Wilson 95% [0.9630051925239981, 0.9999999999999999].
- **No failures to list:** provenance-audit.tsv has 100 rows and none is a FAIL.
- **Sampling:** edges of the window ordered by sha256("<seed>:<edgeId>") then edgeId, first n.
- **Rule:** every support row matches a J09 pair candidate (workId, sourceRecordId, year; mentions mapped through authored to the two researchers) and a J09 work (workId, sourceRecordId), and support works equal jointPublicationCount.

**Known small-graph results** (raw/results/known-graph.json: allPassed true, 55 tests; every suite failure 0, error 0, skipped 0)
| Suite | Covers | Passed |
|---|---|---|
| scholarchain.spark.KnownGraphSpec | degree, weights, first and last years, representative works, canonical edges and support | 13/13 |
| ComponentsSpec | connected components | 6/6 |
| ConnectedLabelsSpec | component labels | 5/5 |
| PathsSpec | paths | 11/11 |
| CommunitiesSpec | communities, cross-community edges and bridge measures | 8/8 |
| CorenessSpec | k-core | 8/8 |
| TemporalSpec | temporal changes | 4/4 |

## Source of the Spark test reports
- **Where they come from:** G7 run **eval-reproducibility.20261124T155002Z.f1d73ee1ccb9**, which failed in BUILD on one unrelated tests/contracts timing test (DownstreamTimeoutSpec R-ADV19-TO-SYNC, 1983 ms against a 1500 ms bound). Every Spark suite in it passed.
- **Recorded in raw/results/known-graph-source.tsv:** `run	eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` and `sha256sums	32eaae6c7de004fe4e4ae2bb7b30998f706c372910ba1ea4aad8a85077b54153`. The driver verified that SHA256SUMS before reading.
- **Path read:** experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/modules/spark/.

## Report contract

STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: G2 rerun (eval-graph-correctness, --phase 16 --execute) at HEAD defcbf7
FILES CREATED: Written by the runner only, never edited. Under C:\Users\majee\scholarchain-cloud\experiments\eval-graph-correctness\runs\eval-graph-correctness.20261124T183734Z.497fefdafd2d\raw\: SHA256SUMS, driver-stderr.txt, driver-stdout.txt, inputs.tsv, manifest.json, run-start.json, run-record.json, results\graph-audit.json, results\provenance-audit.tsv, results\known-graph.json, results\known-graph-source.tsv. Scratchpad helper: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\g2b.sh
FILES MODIFIED: none
COMMANDS RUN: WSL HEAD and clean-tree check (defcbf7, clean); `bash experiments/_eval/run.sh --manifest experiments/eval-graph-correctness/manifest.json --phase 16 --execute` (PASSED, exit 0); `sha256sum -c SHA256SUMS` (10 OK); `sha256sum SHA256SUMS`; jq reads of run-record.json, graph-audit.json and known-graph.json; awk over provenance-audit.tsv. No AWS call, no commit, no derived files.
TEST RESULTS: not applicable (known-graph: 7 suites, 55 tests, all passed)
VALIDATION RESULTS: manifest sha256 1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b, all stages passed; run_id eval-graph-correctness.20261124T183734Z.497fefdafd2d; commitSha 90b4771c…e053, HEAD defcbf70…63ed; raw at experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/ (10 files, read-only enforced); SHA256SUMS sha256 48ca79923a26112357b5373c829fec2a833116b15f95f8fff547372145ad1719, seal verified.
ASSUMPTIONS: none
RISKS:
- driver-stderr.txt (4398 bytes) holds Spark INFO lines that likely name the WSL user account, as in the failed run. I did not read it this time. It cannot be edited, and freezing commits it.
- The known small-graph evidence comes from a G7 run whose BUILD failed; that dependency must be stated in any write-up.
- The 810 orphan work rows are a measured non-zero result whose cause this run does not establish.
MANUAL ACTION REQUIRED: The orchestrator freezes and commits the G2 raw output under experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Freeze of the G2 raw output, then the documentation-engineer write-up of groups 1, 2, 5, 6 and 7 with their failure records kept.

---


## 26. test-engineer, WO-16-T2 (phase 16): gate-based rewrite of DownstreamTimeoutSpec R-ADV19-TO-SYNC and the siblings at :70 (TO-GRAPH) and :157 (TO-REQ); test code only

Completed 2026-11-24 22:37:53Z. Status as reported: COMPLETE. Verbatim:

## WO-16-T2: R-ADV19-TO-SYNC and its two siblings are now gate-based; the final `sbt check` passed (3655 of 3656, 1 canceled, 0 failed)

The change is in `tests/contracts/**` only, in two files. Nothing is committed and no production file changed. Run 3 failed in the graph warm-up I had just added, which asserted 200 too strictly; I fixed that at 15:17. Its 30 minutes came from the host or WSL VM being suspended, not from a wait in the code. Every run after the fix passed: runs A, B and C were 9/9 each, and the full `sbt check` passed with `markTestRun` updating the marker.

### 1. Why run 3 failed
**Why the warm-up got a 504.** In run 3 the new warm-up asserted `n.status == 200`. Its first node call was the first use of the API stack in a cold JVM on WSL `/mnt/c`. That call took longer than the default graph deadline, so the service correctly answered 504:
- the graph request deadline is `max-timeout-millis = 3000` (`modules/services/src/main/resources/scholarchain/services/api-example.conf:93`), and the per-attempt timeout is `attempt-timeout-millis = 3000` (`:157`);
- `wo16t2-run3.log:10`: `20:02:35.463Z ... GET /v1/graph/nodes/{nodeId} status=504 millis=5444 requestId=req-1`;
- `wo16t2-run3.log:53`: `504 did not equal 200 warm-up: node: 504: {..."the graph-exploration dependency did not answer within its deadline"...} (DownstreamTimeoutSpec.scala:138)`.

This is the same cold-start trap the SYNC warm-up hit in WO-13-15 (504 after 1255 ms). It was a defect in my test, not in services.

**Why the test took 30 minutes.** No code waited that long:
- **Nothing was waiting at that point.** The warm-up store was not gated, and `sleepMillis` was 0. The only wait in that call is the production guard's attempt timeout of 3000 ms (`ResilientGuard.scala:340-341`). After the 504 the path is: assertion failure at :138, then `api.close()` (`ApiKit.scala withApi`, `finally`), then ScalaTest reports. That path has no wait at all.
- **The log stops for 71 minutes.** It goes silent from `20:02:35.463Z` (`run3.log:10`) to `21:14:07.799Z` (`run3.log:11`, the next test's Api). No thread logged anything in between. The calls right after resume ran at normal speed: 843 ms node 504 (`:12`), 278 ms evidence 504, 210 ms SYNC 504.
- **The VM was suspended, not restarted.** Run 3's total is 4383 s, against about 90 s for runs 1, 2, A, B and C. `uptime` at 15:17 local showed `up 4:40`, so WSL had not rebooted. The pattern fits the host or VM being suspended during the warm-up, the same stall the orchestrator saw as my session stopping.
- **One detail is unexplained.** ScalaTest reports 30 min 38 s for the test while the log gap is 71 min. The two clocks presumably count a suspend differently; I can't confirm which.

The hang check is an assertion made after the call returns, so it cannot interrupt a suspended JVM. Nothing in a test can.

### 2. What I changed at 15:17, and why it fixes the cause
- **The change.** The graph warm-up (`DownstreamTimeoutSpec.scala:131-145`) now accepts a typed 504 as well as a 200: `assert(Set(200, 504).contains(n.status), ...)` at :140 and :142. Its scaladoc records the 5444 ms observation.
- **Why that is correct.** The warm-up exists only to load the graph route's classes outside any measured call. A 504 means the classes loaded. Any other status, such as a 500 or an unexpected code, still fails it.
- **No measured assertion changed** at 15:17.
- **Unchanged since the scratch run.** The hang-check-first ordering and the scratch-only `max-timeout-millis` override came before that run (13:52 to 13:56), so `wo16t2-mut3.log` exercised them.

**Every wait in the changed tests is bounded:**

| Wait | Where | Bound |
|---|---|---|
| Workflow gate | `ApiKit.scala:167`, `g.await(gateTimeoutMillis, MILLISECONDS)` | 10 000 ms in these tests (`DownstreamTimeoutSpec.scala:159`, from :155, constant at :72); default 30 000 ms for other suites, as before |
| Graph gate | `ApiKit.scala:219` | Same; set at `DownstreamTimeoutSpec.scala:109` (from :106) |
| Gate release | `finally gate.countDown()` after the response, in `hungGraphCase` and `hungSyncCase` | The gate is opened at once, so `withApi`'s close never waits on a held thread |
| Sleeps | `ApiKit.scala:170`, `:222`, `:263` | Run only when `sleepMillis > 0`; none of the changed tests sets it |
| Service-side waits (in the code under test) | `JobRunner.scala:186` (`completion.get(remaining)`), `ResilientGuard.scala:341` (`fut.get(timeout)`), `RegistryDeadline.scala:56` (`f.get(timeoutMillis)`) | Each is timed |
| Hang check | `DownstreamTimeoutSpec.scala:120` and `:173`, `HangCheckMillis = 5000` (:73) | An assertion after the fact, not a timeout |

### 3. Full diff (both files; also saved at `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\wo16t2.diff`)
```diff
diff --git a/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala b/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala
index ac7d36c..dbdfdd7 100644
--- a/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala
+++ b/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala
@@ -151,13 +151,22 @@ object ApiKit {
     @volatile var readiness: Either[String, Unit] = Right(())
     override def ready(): Either[String, Unit] = readiness
 
+    /** How long a run waits on its gate before going on anyway (bounds a defect's hang). */
+    @volatile var gateTimeoutMillis: Long = 30000L
+
+    /** Gated runs that got past their gate (released or timed out). */
+    val pastGate = new AtomicInteger()
+
     def block(): CountDownLatch = { val l = new CountDownLatch(1); gate = Some(l); l }
 
     def run(sessionId: String, queryId: String, question: String): WorkflowOutcome = {
       calls.incrementAndGet()
       runs.add((sessionId, queryId, question))
       started.release()
-      gate.foreach(_.await(30, TimeUnit.SECONDS))
+      gate.foreach { g =>
+        g.await(gateTimeoutMillis, TimeUnit.MILLISECONDS)
+        pastGate.incrementAndGet()
+      }
       if (sleepMillis > 0) Thread.sleep(sleepMillis)
       throwMessage.foreach(m => throw new IllegalStateException(m))
       WorkflowOutcome(
@@ -190,11 +199,26 @@ object ApiKit {
     @volatile var throwMessage: Option[String] = None
     @volatile var failWith: Option[CollaborationReadError] = None
 
+    /**
+     * When set, every call waits on this gate (bounded by `gateTimeoutMillis`) before answering.
+     */
+    @volatile var gate: Option[CountDownLatch] = None
+    @volatile var gateTimeoutMillis: Long = 30000L
+
+    /** Gated calls that got past their gate (released or timed out). */
+    val pastGate = new AtomicInteger()
+
+    def block(): CountDownLatch = { val l = new CountDownLatch(1); gate = Some(l); l }
+
     def supportedEdgeTypes: Vector[EdgeType] = Vector(EdgeType.CoauthoredWith)
     def supportedNodeTypes: Vector[NodeType] = Vector(NodeType.Researcher)
     def limits: GraphExplorationLimits = PortLimits
 
     private def scripted[A](a: => A): Either[CollaborationReadError, A] = {
+      gate.foreach { g =>
+        g.await(gateTimeoutMillis, TimeUnit.MILLISECONDS)
+        pastGate.incrementAndGet()
+      }
       if (sleepMillis > 0) Thread.sleep(sleepMillis)
       throwMessage.foreach(m => throw new IllegalStateException(m))
       failWith.fold[Either[CollaborationReadError, A]](Right(a))(Left(_))
diff --git a/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala b/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala
index bc5b25c..d8d77c4 100644
--- a/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala
+++ b/tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala
@@ -60,17 +60,137 @@ class DownstreamTimeoutSpec extends AnyFunSuite {
     (a, (System.nanoTime() - t0) / 1000000L)
   }
 
-  test("R-ADV19-TO-GRAPH: a hung graph store is 504 TIMEOUT within the attempt deadline") {
-    withApi(tight("graph-exploration")) { api =>
-      api.graph.sleepMillis = 3000
-      val (n, ms1) = timed(api.get(s"/v1/graph/nodes/$Hub"))
-      val (nb, ms2) = timed(api.get(s"/v1/graph/nodes/$Hub/neighbors"))
-      assertTyped(n, 504, "TIMEOUT")
-      assertTyped(nb, 504, "TIMEOUT")
-      assert(ms1 < 1500 && ms2 < 1500, s"bounded latency: $ms1 ms, $ms2 ms")
+  /**
+   * Phase 16 (WO-16-T2). The hung-downstream cases hold the downstream on a gate that is released
+   * only after the response arrived, and assert the typed 504 came back while the downstream was
+   * still held (nothing got past the gate). That is the property itself (the deadline cuts the
+   * wait, the response never waits for the downstream) and does not depend on machine load. A
+   * wall-clock hang check far above every deadline (and far below the gate timeout) is kept only so
+   * a defect fails instead of hanging the suite. Under full `sbt check` load a correct 504 was
+   * observed at 1983 ms against the old 1500 ms bound (G7 run 20261124T155002Z).
+   */
+  val GateTimeoutMillis: Long = 10000L
+  val HangCheckMillis: Long = 5000L
+
+  /** A string field of a job status body, `-` when absent or null (Options may be either). */
+  private def field(v: ujson.Value, k: String): String =
+    v.obj.get(k) match {
+      case Some(ujson.Str(s))               => s
+      case Some(ujson.Arr(a)) if a.nonEmpty => a.head.strOpt.getOrElse(a.head.toString)
+      case None | Some(ujson.Null)          => "-"
+      case Some(ujson.Arr(_))               => "-"
+      case Some(other)                      => other.toString
+    }
+
+  private def jobTimes(job: ujson.Value): String =
+    Vector("submittedAt", "startedAt", "finishedAt", "deadlineAt")
+      .map(k => s"$k=${field(job, k)}")
+      .mkString(", ")
+
+  private def millisBetween(job: ujson.Value, from: String, to: String): Option[Long] =
+    scala.util
+      .Try(
+        java.time.Duration
+          .between(
+            java.time.Instant.parse(field(job, from)),
+            java.time.Instant.parse(field(job, to))
+          )
+          .toMillis
+      )
+      .toOption
+
+  /**
+   * R-ADV19-TO-GRAPH: node and neighbors calls into a graph store held on a gate. `config` is the
+   * resilience override (the scratch mutation runs pass a policy that does not abandon the call).
+   */
+  private[api] def hungGraphCase(config: String, gateMillis: Long = GateTimeoutMillis): Unit = {
+    assert(graphRouteWarmedUp)
+    withApi(config) { api =>
+      api.graph.gateTimeoutMillis = gateMillis
+      val gate = api.graph.block()
+      try {
+        val sent = java.time.Instant.now()
+        val (n, ms1) = timed(api.get(s"/v1/graph/nodes/$Hub"))
+        val (nb, ms2) = timed(api.get(s"/v1/graph/nodes/$Hub/neighbors"))
+        val past = api.graph.pastGate.get
+        val (nodeCalls, neighborCalls) = (api.graph.nodeCalls.get, api.graph.neighborCalls.get)
+        val ctx = s"sent=$sent; node: ${n.status} after $ms1 ms; neighbors: ${nb.status} after " +
+          s"$ms2 ms; graph calls node=$nodeCalls neighbors=$neighborCalls; past gate=$past; " +
+          s"bodies ${n.body} ${nb.body}"
+        assert(ms1 < HangCheckMillis && ms2 < HangCheckMillis, s"hang check: $ctx")
+        assert(past == 0, s"each 504 must come back while the graph store is still held: $ctx")
+        // max-attempts = 1: never retried (0 only if the attempt was abandoned before it started)
+        assert(nodeCalls <= 1 && neighborCalls <= 1, s"no retry: $ctx")
+        assertTyped(n, 504, "TIMEOUT")
+        assertTyped(nb, 504, "TIMEOUT")
+      } finally gate.countDown()
+    }
+  }
+
+  /**
+   * Loads the graph route classes (node and neighbors over an answering store) once, outside any
+   * measured call, on its own stack. R-ADV19-TO-GRAPH is the suite's first test; without this its
+   * measured calls also pay the JVM's first use of the API stack. It only loads classes: a cold
+   * first call on WSL `/mnt/c` can itself miss the 3000 ms graph deadline (504 after 5444 ms was
+   * observed in WO-16-T2), so a typed 504 is accepted as well as a 200.
+   */
+  private lazy val graphRouteWarmedUp: Boolean =
+    withApi() { api =>
+      val n = api.get(s"/v1/graph/nodes/$Hub")
+      assert(Set(200, 504).contains(n.status), s"warm-up: node: ${n.status}: ${n.body}")
+      val nb = api.get(s"/v1/graph/nodes/$Hub/neighbors")
+      assert(Set(200, 504).contains(nb.status), s"warm-up: neighbors: ${nb.status}: ${nb.body}")
+      true
+    }
+
+  /**
+   * R-ADV19-TO-SYNC and R-ADV19-TO-REQ: a SYNC query over a workflow held on a gate. The job record
+   * must agree (FAILED with TIMEOUT, 409 JOB_FAILED result) and its deadline must be exactly
+   * `deadlineMillis` after submission.
+   */
+  private[api] def hungSyncCase(
+      config: String,
+      body: String,
+      deadlineMillis: Long,
+      gateMillis: Long = GateTimeoutMillis
+  ): Unit = {
+    assert(syncRouteWarmedUp)
+    withApi(config) { api =>
+      api.workflow.gateTimeoutMillis = gateMillis
+      val gate = api.workflow.block()
+      try {
+        val sent = java.time.Instant.now()
+        val (r, ms) = timed(api.post(body))
+        val past = api.workflow.pastGate.get
+        val calls = api.workflow.calls.get
+        val jobId = scala.util.Try(ujson.read(r.body)).toOption.flatMap { v =>
+          v.obj.get("jobId").orElse(v.obj.get("error").flatMap(_.obj.get("jobId"))).map(_.str)
+        }
+        val job = jobId.map(id => json(api.get(s"/v1/jobs/$id")))
+        val ctx = s"took $ms ms (status ${r.status}, body ${r.body}); sent=$sent; " +
+          s"job ${jobId.getOrElse("-")}: ${job.map(jobTimes).getOrElse("no job")}; " +
+          s"workflow calls=$calls, past gate=$past"
+        assert(ms < HangCheckMillis, s"hang check: $ctx")
+        assert(past == 0, s"the 504 must come back while the workflow is still held: $ctx")
+        // never run twice (0 only if the deadline expired the job while it was still queued)
+        assert(calls <= 1, s"one workflow run at most: $ctx")
+        val e = assertTyped(r, 504, "TIMEOUT")
+        assert(jobId.contains(e("jobId").str), ctx)
+        val j = job.get
+        assert(j("state").str == "FAILED" && j("error")("code").str == "TIMEOUT", ctx)
+        assert(
+          millisBetween(j, "submittedAt", "deadlineAt").contains(deadlineMillis),
+          s"the job deadline must be $deadlineMillis ms after submission: $ctx"
+        )
+        assertTyped(api.get(s"/v1/jobs/${e("jobId").str}/result"), 409, "JOB_FAILED")
+      } finally gate.countDown()
     }
   }
 
+  test("R-ADV19-TO-GRAPH: a hung graph store is 504 TIMEOUT within the attempt deadline") {
+    hungGraphCase(tight("graph-exploration"))
+  }
+
   test("R-ADV19-TO-GRAPH: a lower request timeoutMillis bounds the wait below the policy") {
     withApi(
       "scholarchain.api.resilience.graph-exploration { max-attempts = 1, attempt-timeout-millis = 2000, call-budget-millis = 2500 }"
@@ -130,32 +250,17 @@ class DownstreamTimeoutSpec extends AnyFunSuite {
     }
 
   test("R-ADV19-TO-SYNC: a hung workflow makes a SYNC query 504 with its job ID; the job agrees") {
-    assert(syncRouteWarmedUp)
-    withApi(SyncConfig) { api =>
-      api.workflow.sleepMillis = 2500
-      val (r, ms) = timed(api.post("""{"question": "slow?"}"""))
-      assert(
-        ms < 1500,
-        s"a SYNC query with a 200 ms deadline over a 2500 ms workflow took $ms ms " +
-          s"(status ${r.status}, body ${r.body})"
-      )
-      val e = assertTyped(r, 504, "TIMEOUT")
-      val jobId = e("jobId").str
-      val job = json(api.get(s"/v1/jobs/$jobId"))
-      assert(job("state").str == "FAILED" && job("error")("code").str == "TIMEOUT", job)
-      val result = api.get(s"/v1/jobs/$jobId/result")
-      assertTyped(result, 409, "JOB_FAILED")
-    }
+    hungSyncCase(SyncConfig, """{"question": "slow?"}""", deadlineMillis = 200L)
   }
 
   test("R-ADV19-TO-REQ: constraints.timeoutMillis shortens a SYNC deadline") {
-    withApi() { api =>
-      api.workflow.sleepMillis = 2500
-      val (r, ms) =
-        timed(api.post("""{"question": "slow?", "constraints": {"timeoutMillis": 100}}"""))
-      assertTyped(r, 504, "TIMEOUT")
-      assert(ms < 1200, s"$ms ms")
-    }
+    // the kit's SYNC timeout is 5000 ms: a 100 ms job deadline and a 504 before the 5000 ms hang
+    // check are only possible if the request's constraint shortened it
+    hungSyncCase(
+      "",
+      """{"question": "slow?", "constraints": {"timeoutMillis": 100}}""",
+      deadlineMillis = 100L
+    )
   }
 
   test("R-ADV19-THROW: every port throwing a hostile message is a typed 5xx without the message") {
```

### 4. Evidence from the scratch variant (I ran it)
I used a temporary file, `ScratchTimeoutMutationSpec.scala`, never committed and deleted before runs 1 to 3. It calls the committed `hungGraphCase` and `hungSyncCase`, so it exercises exactly the new assertions, with settings that simulate each defect. Each case passes only if the expected assertion fails.

Final run, `wo16t2-mut3.log`: **6 succeeded, 0 failed.**

| Case | Simulated defect | Assertion that caught it | Observed |
|---|---|---|---|
| M-GRAPH-1 | Guard does not abandon the held store (attempt 8000 ms, request cap 5000 ms) | hang check | `6651 was not less than 5000 ... node: 504 after 6651 ms` |
| M-GRAPH-2 | Response waits until the store answers (gate opens at 2 s) | gate check | `2 did not equal 0 each 504 must come back while the graph store is still held ... node: 200 after 2005 ms` |
| M-SYNC-1 | SYNC deadline does not cut the wait (`sync-timeout-millis = 8000`) | hang check | `8018 was not less than 5000 ... status 504` |
| M-SYNC-2 | **The SYNC response waits for the workflow, which answers only after the gate opens (at 2 s)** | gate check | `1 did not equal 0 the 504 must come back while the workflow is still held: took 2046 ms (status 200 ... ABSTAINED)` |
| M-REQ-1 | `constraints.timeoutMillis` ignored (5000 ms default) | hang check | `5016 was not less than 5000` |
| M-REQ-2 | Constraint ignored under a short configured deadline (300 ms) | deadline check | `Some(300) did not contain 100 the job deadline must be 100 ms after submission` |

M-SYNC-2 and M-GRAPH-2 show that a response which arrives quickly but only after the downstream answered still fails. The old wall-clock bound could not catch that.

Earlier scratch runs, kept for honesty:
- `wo16t2-mut.log` (first version): 6 of 6 caught. M-GRAPH-1 was caught only because of cold slowness: the 3000 ms graph request cap limited the simulated defect. I added `scholarchain.api.graph.max-timeout-millis = 5000` to the scratch config.
- `wo16t2-mut2.log`: 5 passed, 1 failed. M-GRAPH-1 was caught by the gate check instead of the expected hang check. I let it accept either, and moved the hang check ahead of the gate check in both cases.
- `wo16t2-mut3.log` is the final version. It ran before the 15:17 warm-up edit, which changes no measured assertion.

### Results of the required runs
| Run | Log | Result | TO-GRAPH node / TO-SYNC / TO-REQ, as measured by the router |
|---|---|---|---|
| 1 | wo16t2-run1.log | 9/0/0 | n/a |
| 2 | wo16t2-run2.log | 9/0/0 | n/a |
| 3 | wo16t2-run3.log | 8/1/0, warm-up failure (section 1) | n/a |
| A (after the fix) | wo16t2-runA.log | 9/0/0 | 519 / 215 / 119 ms |
| B | wo16t2-runB.log | 9/0/0 | 494 / 216 / 114 ms |
| C | wo16t2-runC.log | 9/0/0 | 566 / 207 / 108 ms |
| `sbt -batch check` | wo16t2-check.log | EXIT=0 | DownstreamTimeoutSpec passed; contractTests 613/0 (:4663); TO-GRAPH 513 ms router |

Detail from `wo16t2-check.log`:
- `tests reported: 3656 (succeeded 3655, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0)` at :4747. The one canceled test is RealRunRenderSpec, which needs `SCHOLARCHAIN_RAG_REAL_RUN_DIR`.
- `all check steps passed; updated .../.claude/.last-test-run` (:4749), written by `markTestRun`.
- `Total time: 4262 s` (:4750).

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-16-T2 (phase 16): gate-based rewrite of DownstreamTimeoutSpec R-ADV19-TO-SYNC and the siblings at :70 (TO-GRAPH) and :157 (TO-REQ); test code only
FILES CREATED: none kept. The temporary C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\ScratchTimeoutMutationSpec.scala was created, run and deleted.
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\ApiKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\DownstreamTimeoutSpec.scala
COMMANDS RUN (WSL, /mnt/c/Users/majee/scholarchain-cloud; logs in C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\0e19cd6f-6c19-4e21-9649-5efdbebdc1a4\scratchpad\):
  sbt -batch contractTests/Test/scalafmt + testOnly ScratchTimeoutMutationSpec + DownstreamTimeoutSpec (wo16t2-mut.log, EXIT 0, 15/0)
  sbt -batch contractTests/Test/scalafmt + testOnly ScratchTimeoutMutationSpec (wo16t2-mut2.log 5/1; wo16t2-mut3.log 6/0, EXIT 0)
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.api.DownstreamTimeoutSpec" x6 (run1, run2, run3, runA, runB, runC)
  sbt -batch check (wo16t2-check.log, EXIT=0)
  read-only: git diff, git status, grep and tail on the logs
TEST RESULTS:
  DownstreamTimeoutSpec: run1 9/0/0; run2 9/0/0; run3 8/1/0 (R-ADV19-TO-GRAPH warm-up asserted 200 and got 504, DownstreamTimeoutSpec.scala:138, owner test-engineer, fixed at 15:17); runA 9/0/0; runB 9/0/0; runC 9/0/0
  Scratch mutation spec (final): 6/0/0. Every simulated defect was caught by its intended assertion.
  sbt check: tests reported 3656 = 3655 succeeded / 0 failed / 1 canceled (RealRunRenderSpec, env var not set); contractTests 613/0; sparkFixtureTests 63/0; module runs 774, 774, 189, 204, 258 (+1 canceled), 490, 149, 141, all 0 failed
VALIDATION RESULTS: scalafmt check passed inside sbt check; markTestRun updated .claude/.last-test-run (wo16t2-check.log:4749), never touched by hand. git status shows only the two test files modified; the " D experiments/..." entries were present at session start (Windows long-path artifact) and are not mine.
ASSUMPTIONS:
  - Run 3's 71-minute log gap (run3.log:10-11) was a host or WSL VM suspend. Evidence: no code path there waits, uptime shows no reboot, and latencies were normal right after.
  - A deadline that expires a job while it is still queued is documented behavior (JobRunner.scala:43-45, :238), so the workflow and graph call counts are asserted <= 1 (never retried or run twice), not == 1.
RISKS:
  - If, under extreme starvation, the workflow or graph call never starts before the deadline, the gate check passes vacuously for that run. The 504, job and deadline assertions still apply.
  - The hang check is an assertion after the fact. A suspended or frozen JVM still stalls the suite, and no test can prevent that.
  - R-ADV19-TO-GRAPH (lower request timeoutMillis, :81 bound 1200 ms) and R-ADV19-TO-EVID (:90, 1500 ms) still use wall-clock bounds. They were outside this work order.
  - hungGraphCase and hungSyncCase are private[api] so a reviewer can rerun the mutations.
MANUAL ACTION REQUIRED: code-reviewer review of the two-file diff; the orchestrator commits after review.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer verdict on the diff, then the orchestrator's commit and the phase 16 human gate.
```

---


## 27. infra-engineer, WO-16-I1 (phase 16). Two documentation fixes in scripts/**, no behaviour change.

Completed 2026-11-24 22:40:05Z. Status as reported: COMPLETE. Verbatim:

I've made both header and README fixes. Only comment lines and README lines changed, and no file modes changed. Nothing is committed.

The `scripts/wsl-sync.sh` header now states its current section 6 row instead of saying it isn't listed. The README executor table now has the three missing scripts, in the same order as `docs/agents.md` section 6. I used the Read, Grep and Edit tools for everything that touches or names the embedding-ingestion script. No Bash command text names it.

**Open point:** two existing README rows carry a qualifier that section 6 does not have. `plan.sh` says "infra-engineer (and the human)" and `rollback.sh` says "deploy-engineer (in a deployment)". Both match routing notes elsewhere in the constitution and don't change who may run the scripts, so I left them alone to stay within the lines the work order named. If you want the table word-for-word with section 6, removing those two qualifiers is a small follow-up.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-16-I1 (phase 16). Two documentation fixes in scripts/**, no behaviour change.
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\scripts\wsl-sync.sh (header comment lines 51-54 only; the EXECUTORS block, which the work order placed at 52-55)
  C:\Users\majee\scholarchain-cloud\scripts\README.md (Scripts table and the paragraph after it, lines 58-66)
COMMANDS RUN:
  bash -n scripts/wsl-sync.sh -> printed BASH_N_OK (observed)
  git diff --stat -- scripts/ -> 2 files changed, 7 insertions(+), 7 deletions(-)
  git diff --summary -- scripts/ -> no mode-change lines (observed)
  git diff -- scripts/README.md scripts/wsl-sync.sh -> full diff below
  (Read/Grep only: docs/agents.md section 6, .claude/settings.json lines 55-74 and the deny rules at 166-168, and the headers of run-local-pipeline.sh and the embedding-ingestion script)
  scripts/check.sh NOT run: the change touches only comments and Markdown, and bash -n covers the one shell file whose comments changed.
TEST RESULTS: not applicable (comment and documentation change only; no code line changed)
VALIDATION RESULTS: fmt n/a / validate n/a / plan n/a (no Terraform change) / bash -n scripts/wsl-sync.sh PASS / security scan n/a (no Terraform change)
ASSUMPTIONS:
  - docs/agents.md section 6, read from the working tree (lines 160-174), is authoritative. The copy loaded at session start was older and lacked the wsl-sync and embedding-ingestion rows.
  - The settings.json ask rule is "Bash(bash scripts/wsl-sync.sh:*)" at line 68, in the same list as the other ask scripts (package, plan, deploy and so on). The embedding-ingestion deny rules are at lines 166-168.
  - README rows are in section 6 order.
RISKS:
  - Two existing README rows carry qualifiers that section 6 does not have: plan.sh "infra-engineer (and the human)" and rollback.sh "deploy-engineer (in a deployment)". They match routing notes elsewhere in the constitution and don't change who may run the scripts. I left them unchanged because they are outside the lines the work order named. If the human wants the table word-for-word with section 6, removing them is a follow-up.
MANUAL ACTION REQUIRED: human reviews the diff and commits (phase-16 infra-engineer: ...).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the diff, then the human commit.
```

Full diff:

```diff
diff --git a/scripts/README.md b/scripts/README.md
index 8608679..4b05da2 100644
--- a/scripts/README.md
+++ b/scripts/README.md
@@ -56,13 +56,13 @@
 | `smoke-test.sh` | Read-only checks of every tier; API health, readiness, auth error, bad request, bounded query, evidence fetch, idempotent replay | deploy-engineer, incident-responder |
 | `rollback.sh` | Rolls the api service back to an earlier registered task definition | deploy-engineer (in a deployment), incident-responder |
 | `run-bounded-pipeline.sh` | Bounded Hadoop or Spark run on an existing EMR cluster; `--pipeline load` runs the loaders through the `serving-load` state machine | deploy-engineer |
+| `run-local-pipeline.sh` | Earlier-phase local bounded Hadoop pipeline run (LocalJobRunner) in WSL Ubuntu, documented in its header | hadoop-engineer, infra-engineer, experiment-engineer |
+| `wsl-sync.sh` | Mirrors the Windows checkout into a Linux folder in WSL for Hadoop runtime tests, documented in its header | hadoop-engineer, infra-engineer, spark-engineer, test-engineer |
 | `run-experiment.sh` | Runs one approved experiment manifest (contract: `experiments/README.md` sections 4 to 6) | experiment-engineer |
 | `archive-evidence.sh` | Gathers plan, package, deployment, smoke, pipeline, experiment, test, release, and CloudWatch evidence into one versioned directory; seals and optionally uploads it create-only | deploy-engineer, experiment-engineer |
+| `run-embedding-ingestion.sh` | Phase 8 bounded Titan embedding ingestion and live retrieval smoke (creates the S3 Vectors and RunLedger resources when absent), documented in its header | the human only |
 | `cleanup.sh` | Phase 8 resource cleanup, and (`--terraform-env`) destroy of an ephemeral environment through a checksummed destroy plan | the human only |
 
-`run-embedding-ingestion.sh`, `run-local-pipeline.sh`, and `wsl-sync.sh` are earlier-phase tools
-(local or Phase 8 runs) documented in their headers.
-
 ## Order of a deployment (course)
diff --git a/scripts/wsl-sync.sh b/scripts/wsl-sync.sh
index d3ab206..e056bc4 100644
--- a/scripts/wsl-sync.sh
+++ b/scripts/wsl-sync.sh
@@ -48,10 +48,10 @@
-# EXECUTORS: this script is not listed in docs/agents.md section 6. guard-dangerous.sh enforces
-#   executors only for scripts listed there, so it does not block any agent from running this
-#   script; .claude/settings.json has no rule for it, so the normal permission prompt applies.
-#   Listing it in section 6 is a factory-engineer amendment with human ratification.
+# EXECUTORS: docs/agents.md section 6 lists this script with the executors hadoop-engineer,
+#   infra-engineer, spark-engineer, and test-engineer, permission ask. guard-dangerous.sh enforces
+#   that executor list for subagents, and .claude/settings.json has an ask rule for
+#   'bash scripts/wsl-sync.sh', so every run gets a human permission prompt.
```

---


## 28. documentation-engineer, WO-16-D1 (phase 16): write the phase 16 evaluation report from the frozen raw outputs, with the work order's gate check

Completed 2026-11-24 23:01:52Z. Status as reported: COMPLETE. Verbatim:

I wrote the phase 16 evaluation report from the frozen raw outputs, including the gate check section. It is at C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md, uncommitted. The link check found 0 broken links, and every command the report cites was replayed and passed.

**Path chosen:** `reports/phase-16-results.md`. The existing results report is `experiments/phase-15-results.md`, but `experiments/**` belongs to experiment-engineer. So I kept the `phase-NN-results.md` name and put the file under `reports/**`, which I own. `reports/` was empty, and there is no root README to link it from.

**Sections**
1. **Runs of record:** all 10 rows (8 runs plus the 2 not-evaluated manifests) with outcome, code.commitSha, manifest checksum and its gate line, UTC times and freeze commit. G7 `f1d73ee1ccb9` stays FAILED.
2. **G1:**
   - Phase 5 gold set (D6), 220 pairs; its sha256 matches the metrics file.
   - Confusion matrices for er-v1 and er-v2, and P/R/F1 under both treatments with Wilson and bootstrap intervals.
   - Coverage, unresolved rate on the gold pairs and on the full population, metrics by path, and the stratum-weighted figures.
   - reference_check reproduced with 0 differences; the notReproduced list verbatim; the 28-row change table.
   - The llm-adjudicated path is stated as not measured (all-abstain fake client). The er-v2 optimism note is under interpretation.
3. **G2:**
   - Every integrity, duplicate and orphan check with its denominator, including 810 of 30656 work rows without an authored row in their window, with no cause claimed.
   - Edge support 213543/213543, provenance 100/100 with Wilson [0.9630, 1.0000], and the 7 suites / 55 tests.
   - The suite results are sourced from G7 run `f1d73ee1ccb9`, which failed in BUILD.
   - The negative run `b33b85284b5a` (frozen `ed47aea`).
4. **G3 and G5 (report sections 4 and 6):**
   - G3 and G4 are not evaluated, with the reason, and the three versioned benchmark files listed with sha256 (checked against HEAD). The missing data is quoted verbatim from each manifest.
   - G5 throughput, errors, B2 scaling delay and scale-in, the B1 failures, and estimated (not billed) cost.
   - p50/p95/p99 not available and recovery time not measured, each with the run's reason. The run's own statement that no interval is computed, and that all four source runs are partial.
5. **G6 (report section 7):**
   - R1, R2, R4 and R5 as metrics, with each rule and regex verbatim and items-table line ranges.
   - The R1 gap: phases 01, 04, 05 and 14 have no OWNER line and are excluded from the denominator (replayed).
   - R3, R6 and R7 as labelled unconfirmed pattern counts, with false-positive examples from `factory-items.tsv` and false-negative risks.
   - R8 as one confirmed rewrite (phase-14 agent report) plus 5 unconfirmed matches, noting the pattern scope cannot find the confirmed item.
   - The negative run `72f7b877c4f2` (frozen `bf2501b`).
6. **G7 (report section 8):**
   - The steps.tsv rows verbatim; REDERIVE 66 files byte-identical; HADOOP-REPLAY 51 of 51 equal (18 information rows not compared); ER-REPLAY 0 differences; DEPLOY 13 of 13 from approved plans.
   - BUILD: 2108 of 2108 tests in the reports with 1 failure, and the gap that `build.json` leaves out the two 774-test core suites.
   - The earlier attempt `c969f345df61` (frozen `d0b570f`), test-engineer's diagnosis, and the test change at `4d01941`.
7. **Other sections (report sections 9 to 14):**
   - Confidence intervals and variability.
   - Process record: the re-pins, the count.py and GraphAudit fixes with their test counts, and open items.
   - Gate check, answering all four conditions with evidence and listing all 4 FAILED runs with freeze commits.
   - Verification replayed; threats to validity; missing data.

**Things you should know**
- **No repository source for the review finding:** code-reviewer's minor finding on R-ADV19-TO-GRAPH comes only from this work order. There is no phase 16 review report in `docs/agent-runs/phase-16/`, and the report says so.
- **"sbt check passed" after `4d01941` is not replayed:** it is quoted from that commit's message.
- **The "core" identification is partly interpretation:** `build.json` has no core entry and the log shows two 774-test runs. The likely cause (core builds to `target/jvm-*`, which `reports.py` does not copy) is labelled as interpretation.
- **Working-tree warning:** Git for Windows shows the long `exp-a` and `exp-b` Hadoop report paths as deleted ("Filename too long"). `experiments/README.md` section 9 describes this. I did not touch those files, and I did not link into them.

```text
STATUS: COMPLETE
OWNER: documentation-engineer
WORK ORDER: WO-16-D1 (phase 16): write the phase 16 evaluation report from the frozen raw outputs, with the work order's gate check
FILES CREATED: C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md
FILES MODIFIED: none
COMMANDS RUN:
- sha256sum -c --quiet SHA256SUMS in all 8 evaluation run raw/ directories: all OK (12, 9, 10, 8, 8, 8, 11, 255 entries)
- git log --format=%h -- <run dir> for each run: 4cbb555, ed47aea, fc441b4, 825e7a0, bf2501b, 28a451e, d0b570f, cfddac4
- sha256sum docs/agent-runs/phase-05/gold/gold-review-labels.csv: 13cb9ab2...50bb, equal to labelsSha256
- git show HEAD:<path> | sha256sum on the benchmark and prompt inventory files: equal to the G3 and G4 manifest values
- sha256sum of the G7 f1d73ee1ccb9 raw/SHA256SUMS: 32eaae6c...4153, equal to known-graph-source.tsv
- Python (-I) R1 unitLine regex on git show 9565ab2 agent reports of phases 01, 04, 05, 14: 0 matches each
- Python (-I) R6 and R7 regexes on 9565ab2 phase-16 human-gate lines 18, 45, 50: no match (used as labelled false-negative examples)
- read-only git, grep, awk and py summaries of the frozen results files; git log; git status
- link and path check: scratchpad links.py on the report
TEST RESULTS: no code change, so no tests run; sbt check not run
VALIDATION RESULTS:
- commands replayed: as listed above, all with the expected output
- link check: 35 relative links (34 unique), 0 broken
- path check: 53 backticked repository paths; all tracked except modules/core/target/jvm-2.12 and jvm-3, which are build directories quoted from the log
- evidence links: every number cites a frozen file under experiments/**/runs/**/raw/, a manifest, counting-rules.json, or a gate line
ASSUMPTIONS:
- reports/phase-16-results.md follows the phase-NN-results.md name inside my owned path
- the two 774-test summaries in sbt-clean-check.log are the two core builds, as the work order says; the cause of their absence from build.json is labelled as interpretation
RISKS:
- the code-reviewer minor finding on R-ADV19-TO-GRAPH has no repository record yet
- the 'sbt check passed' figure after 4d01941 is quoted from its commit message, not replayed
- Git for Windows shows the long exp-a/exp-b raw paths as deleted ("Filename too long"); not caused or touched by this work order
MANUAL ACTION REQUIRED: human review and commit of reports/phase-16-results.md; optionally assemble the phase 16 review report so the R-ADV19-TO-GRAPH finding has a repository citation
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the report (evidence review), then the phase 16 human gate
```

---


## 29. documentation-engineer, WO-16-D1 repair: fix reports/phase-16-results.md for code-reviewer WO-16-RV2 findings 1-7

Completed 2026-11-24 23:18:33Z. Status as reported: COMPLETE. Verbatim:

All seven RV2 findings are fixed in C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md, which is the only file I changed. The rerun link check shows 36 links (35 unique) and 0 broken; nothing is committed.

**Diff summary per finding**

1. **RV1 finding citation (sections 10 and 14):**
   - The open item now cites `docs/agent-runs/phase-16/review-report.md` line 13 for the RV1 minor finding, and line 20 (RISKS), which names the two wall-clock tests.
   - It says RV2 (REQUEST_CHANGES, minor findings only, gate line 99) is recorded in the same file.
   - I removed both "no repository citation" statements; the section 14 bullet is gone.
2. **G7 wording (section 8):**
   - 8.1 now opens with the measured step outcome: 9 rows of 6 step kinds, 5 kinds passed, BUILD failed (`steps.tsv` line 8). Clean-checkout build success (prompt.md line 17) is **no**.
   - 8.2 quotes the human's description as a human decision (gate line 80) and contrasts it with the measured outcome.
   - The test-engineer diagnosis moved from 8.1 to 8.2 as interpretation. Its residual risk is stated: GC and safepoint pauses are not excluded, a slow timeout path under load is not disproven, and the 504 itself was correct.
   - I also cited gate line 97 for the later sbt check (3656 reported, 3655 succeeded, 0 failed, 1 canceled), still marked as not replayed.
3. **Hadoop replay (sections 8.1, 9, 13):** 9 of the 51 are REDUCE_OUTPUT_RECORDS rows that are 0 in both A1 and the replay (`hadoop-replay.tsv` lines 5, 11, 17, 23, 29, 35, 41, 47, 53). So 42 counts are non-trivial and 9 are 0 = 0. I checked that no other compared count is 0. The section 9 row and a new threat in section 13 say the same.
4. **R1 orchestrator (sections 7.1 and 13):**
   - The 33 units include `orchestrator`, which has no `.claude/agents/` file (tsv line 2, phase-00 agent report line 69, 1 of 1).
   - Without it the result is 17 of 32, a rate of 0.5313. This is labelled as computed in the report, not a field of `factory-metrics.json`.
   - Section 13 now adds that R1 is a repair-file proxy: a REQUEST_CHANGES fixed without a `repair-NN.md` counts as first-pass.
5. **Quotes and partial comparison (sections 7.2 and 2.1):**
   - The G6 failed run now quotes `exitStatus.reason` (run-record.json line 27), "raw output holds a local absolute path", and names `failures[0].message` (line 33) separately.
   - The er-v1 reference check says `errors` was compared on counts only and `inputs` on every field except pairsTraced (`er-v1-reference-check.json` lines 2-5).
6. **Run-order deviation (section 10):** the gate's planned order (line 68) against what happened. G7 started at 15:50:02Z with head `28a451e` (G7 run-record.json lines 16 and 78), after the G6 rerun was frozen. The gate records this at line 98. Results are unaffected because the clone is at `11874a9` (`steps.tsv` line 2) and BIND-TOOLS binds the tools.
7. **New open items (section 10),** each with its owner and nothing claimed fixed:
   - Superseded approvals are marked only in prose (gate lines 50, 72, 86) and the gate has 0 `EXPERIMENT-REVOKED` lines. The stage 22 acceptance is attributed to code-reviewer RV2. Owner: human.
   - `GraphAudit.java` lines 280-281: a missing `integrity-violations/` directory reads as an empty stream, so it is reported as zero violations. Owner: experiment-engineer.
   - `.gitattributes` line 55: future raw files with CRLF or unlisted binary types would be normalised. None exist today; 07666d8 checked 246 files with 0 changes (gate line 96). Owner: build-engineer.
   - The failed G2 run's `driver-stderr.txt` line 2 records the host name, while the human's decision covered only the WSL user name (gate line 85). I did not copy the host name into the report.
   - Deferred infra finding (3): every `scripts/*.sh` is mode 100644 (19 of 19, replayed). The "no change" decision came only through your repair order and is not yet a gate line, and the report says so. Owner: infra-engineer.
   - The `.claude/settings.json` part of WO-16-F2 needs a session restart (gate line 44). Owner: human.

Section 12 lists the new replays: the zero-count rows, the missing orchestrator agent file, the revocation count, the script modes, and the link and path checks.

```text
STATUS: COMPLETE
OWNER: documentation-engineer
WORK ORDER: WO-16-D1 repair: fix reports/phase-16-results.md for code-reviewer WO-16-RV2 findings 1-7
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md (still untracked)
COMMANDS RUN:
- cat -n docs/agent-runs/phase-16/review-report.md: RV1 finding at line 13, RISKS at line 20
- awk over G7 hadoop-replay.tsv: 9 compared rows with value 0, all REDUCE_OUTPUT_RECORDS at lines 5, 11, ..., 53; no other compared zero
- ls .claude/agents | grep -c orchestrator: 0
- grep -c EXPERIMENT-REVOKED docs/agent-runs/phase-16/human-gate.md: 0
- sed GraphAudit.java 275-285 and .gitattributes 50-58: read the cited lines
- git ls-files -s 'scripts/*.sh': 19 files, all 100644
- grep -n on the gate: lines 96, 97, 98, 99 (new records) and line 44
- grep for the G6 failed run-record.json reason and message: lines 27 and 33
- link and path check (scratchpad links.py)
TEST RESULTS: no code change, so no tests run
VALIDATION RESULTS:
- link check: 36 relative links (35 unique), 0 broken
- path check: 56 backticked paths; untracked are modules/core/target/jvm-2.12 and jvm-3 (build output quoted from the log) and docs/agent-runs/phase-16/review-report.md (present in the working tree, not committed)
- evidence links: every new statement cites a frozen file line, a gate line, review-report.md, or a replayed command
ASSUMPTIONS:
- the stage 22 acceptance of a superseded checksum is attributed to code-reviewer RV2, not verified by running the validator
- the scripts-mode "no change" decision is cited as relayed in this repair order, because no gate line records it
RISKS:
- review-report.md is untracked, so the report's link to it resolves only once the orchestrator commits it
- the host-name item has no human decision yet
MANUAL ACTION REQUIRED:
- human: record the scripts-mode decision in the gate if it should have a gate citation
- human: decide the driver-stderr.txt host-name item
- human: commit review-report.md and the report
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of the report, then the phase 16 human gate
```

---


## 30. code-reviewer, WO-16-RV2 repair check (verify the fixes for the RV2 findings; not a new full review)

Completed 2026-11-24 23:24:34Z. Status as reported: COMPLETE, VERDICT REQUEST_CHANGES. Verbatim:

**WO-16-RV2 repair check: REQUEST_CHANGES.** Every original finding is now either fixed or listed as open with the right owner. The repairs left two new minor inaccuracies, and both are quick edits.

**Original findings.**

| Finding | Status | Where |
|---|---|---|
| 1. Stale "no phase 16 review report" claim | Fixed | Report :871-876 now cites `review-report.md` lines 13 and 20, both correct |
| 2. G7 8.1/8.2 wording | Fixed | 8.1 (:700-703) says 5 of 6 step kinds passed and BUILD failed (`steps.tsv`:8), so clean-checkout build success is no. 8.2 (:814-827) attributes "every reproduction step passed" to the human (gate :80), labels the test-engineer diagnosis as interpretation with its remaining risk, and keeps G7 FAILED. |
| 3. 51/51 replay counts | Fixed | :727-729, :837, :998-999 |
| 4. R1 counting `orchestrator` | Fixed | :471-474, :993-995 (also states R1 is a repair-file proxy) |
| 5a. `exitStatus.reason` versus `failures[0].message` | Fixed | :681-683 (lines 27 and 33 match the run record) |
| 5b. Partly compared keys | Fixed | :143-145 (lines 2-5 of the reference check match) |
| 6. Run-order deviation | Fixed | Gate :98; report :858-864 (`run-record.json` lines 16 and 78 match) |
| 7. GraphAudit missing directory | Open, owner `experiment-engineer` | Report :881-883 |
| 8. Superseded approvals only in prose | Open, owner `human` | Report :877-880 |
| 9. `.gitattributes` raw rule | Open, owner `build-engineer` | Report :884-887, citing gate :96 |
| 10. Unrecorded authorship | Fixed | Gate :96-97 records 07666d8, 4d01941, e0d2f26, WO-16-D1 and the WO-16-T2 evidence |
| RISKS 1, 3, 4 | Listed | Report :888-895 |

**Figures re-checked against the frozen files.**
- **R1 17/32:** 18 − 1 = 17 and 33 − 1 = 32. 17/32 = 0.53125, reported as 0.5313.
- **42 versus 9 replay counts:** `hadoop-replay.tsv` lines 5, 11, 17, 23, 29, 35, 41, 47 and 53 are REDUCE_OUTPUT_RECORDS rows that are 0 in both A1 and the replay. 51 − 9 = 42. "No other compared count is 0" also holds.
- **Gate line citations:** :44 (restart), :46 (deferred finding), :68 (planned order), :80 (G7 decision), :85 (user name), :90 (diagnosis), :96 (authorship and the 246-file rehash), :97 (3656 reported, 3655 succeeded), :98 (deviation), :99 (RV2) all point at the right text.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-16-RV2 repair check (verify the fixes for the RV2 findings; not a new full review)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] reports/phase-16-results.md:890-892 - the report says the human's file-mode decision "was relayed in the WO-16-D1 repair order and is not yet a gate line", but docs/agent-runs/phase-16/human-gate.md:100 now quotes that decision - a new stale statement about the phase record - owner: documentation-engineer (cite gate line 100)
  - [minor] docs/agent-runs/phase-16/review-report.md:31-53 versus :3 - the file header says reports are "quoted verbatim", but the WO-16-RV2 block leaves out the VALIDATION RESULTS, ASSUMPTIONS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER and BLOCKED-ON EVIDENCE lines of the delivered report - the archived review is not verbatim, and the contract block is incomplete - owner: orchestrator (human-owned path; restore the missing lines)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Read report :138-147, :464-477, :676-735, :795-1019 and human-gate.md:88-101 and review-report.md:25-56. Checked these against hadoop-replay.tsv, er-v1-reference-check.json:2-5, the G6 failed run-record.json:27,33, the G7 run-record.json:16,78, steps.tsv:2,8, and the gate lines listed above.
ASSUMPTIONS: The gate's 246-file rehash (:96), the WSL-memory reason for the order change (:98) and the git-index mode replay (report :966) are taken as recorded; I cannot run git.
RISKS: (1) There is still no phase-16 agent-report.md (docs/agents.md section 10). This part of original finding 10 is neither recorded nor listed as open. (2) Open findings 7, 8 and 9 and RISKS (1) await a human decision.
MANUAL ACTION REQUIRED: Human: route the two findings above (documentation-engineer and orchestrator), and decide open items 7, 8, 9 and the host-name item before accepting phase 16.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: the two one-line repairs above, then the phase 16 human gate.
```

---


## 31. documentation-engineer, WO-16-D1 final repair: cite gate line 100 for the file-mode decision; add the phase-16 agent-report.md open item

Completed 2026-11-24 23:26:11Z. Status as reported: COMPLETE. Verbatim:

The stale file-mode statement in C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md is fixed, and the new open item is added. The link check passed again: 36 links (35 unique), 0 broken. Nothing is committed.

**What changed (section 10, open items):**
- **File-mode item (old lines 890-892):** it now quotes the human's decision with a citation: "nothing on file modes since every documented command runs the scripts through bash" (gate line 100). The "relayed in the WO-16-D1 repair order and is not yet a gate line" wording is gone; a grep for it finds no matches.
- **New open item:** "`docs/agent-runs/phase-16/agent-report.md` (`docs/agents.md` section 10) has not been assembled. Owner: `human` / orchestrator."

**One edit outside what you asked for:** I updated the path-check row in section 12, because the new open item made its counts wrong. It now says 57 backticked paths, 4 not tracked: the two `modules/core/target/jvm-*` build directories, `review-report.md` (in the working tree, not committed) and the not-yet-assembled `agent-report.md`. Nothing else changed.

```text
STATUS: COMPLETE
OWNER: documentation-engineer
WORK ORDER: WO-16-D1 final repair: cite gate line 100 for the file-mode decision; add the phase-16 agent-report.md open item
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\reports\phase-16-results.md (untracked)
COMMANDS RUN:
- sed -n 100p docs/agent-runs/phase-16/human-gate.md: the quoted human decision on file modes
- ls docs/agent-runs/phase-16: human-gate.md, prompt.md, review-report.md (no agent-report.md)
- links.py link and path check on the report
- grep for "not yet a gate line" and "relayed in": no matches
TEST RESULTS: no code change, so no tests run
VALIDATION RESULTS:
- link check: 36 links (35 unique), 0 broken
- path check: 57 backticked paths; untracked: modules/core/target/jvm-2.12 and jvm-3 (build output), docs/agent-runs/phase-16/review-report.md (uncommitted), docs/agent-runs/phase-16/agent-report.md (named as not assembled)
- evidence: the file-mode decision cites gate line 100
ASSUMPTIONS: updating the section 12 path-check row counts as part of this repair, to keep the report consistent
RISKS: review-report.md is still untracked, so the report's link to it works only once it is committed
MANUAL ACTION REQUIRED: human/orchestrator: assemble docs/agent-runs/phase-16/agent-report.md; commit review-report.md and the report
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer repair check, then the phase 16 human gate
```

---
