# Phase 16 results: evaluation suite

Owner: documentation-engineer. Work order WO-16-D1, written 2026-11-24 at HEAD `e0d2f26` (main).
This report copies numbers from the frozen raw outputs of the phase 16 evaluation runs and from the
phase 16 human gate. It does not compute new metrics. Every number names the file it comes from.
Paths are relative to the repository root, and the links are relative to this file. Ratios are
rounded to 4 decimal places; the cited files hold the exact values.

Dated corrections: on 2026-11-28 (phase 17 stage 3) two correction notes were added in sections 13
and 14, because Spark attempt four later completed on EMR. The original text is kept unchanged above
each note.

Each group has a **Measured** part (values copied from a frozen file) and, where needed, an
**Interpretation** part. Interpretation is labelled and is never a metric.

Sources that apply to every group:

- Work order: [`docs/agent-runs/phase-16/prompt.md`](../docs/agent-runs/phase-16/prompt.md), lines
  7-28. Correction D6 (line 5): the gold set is the Phase 5 file, not "the Phase 6 gold set".
- Human decisions, approvals and run notes:
  [`docs/agent-runs/phase-16/human-gate.md`](../docs/agent-runs/phase-16/human-gate.md), cited below
  as "gate line N".
- Run contract and runner: [`experiments/README.md`](../experiments/README.md), sections 5 and 9.
- Format precedent: [`experiments/phase-15-results.md`](../experiments/phase-15-results.md).

## 1. Runs of record

Every run below was sealed by the runner (`raw/SHA256SUMS`) and committed (frozen) before the next
run (gate line 64). For this report, `sha256sum -c --quiet SHA256SUMS` was replayed in every run
directory and passed (section 12). Times are UTC, copied from each `raw/run-record.json`.

| Group | Run ID | Outcome | code.commitSha | Manifest sha256 (prefix) | Started, ended | Frozen at |
|---|---|---|---|---|---|---|
| G1 entity resolution | `eval-er-gold.20261124T151054Z.491b3ec2584a` | PASSED (succeeded, exit 0) | `11874a9` | `2bfe06d66b6a` (gate line 52) | 15:10:54Z, 15:11:32Z | `4cbb555` |
| G2 graph correctness | `eval-graph-correctness.20261124T165139Z.b33b85284b5a` | **FAILED** (exit 1), negative result | `11874a9` | `dcc6239c3b51` (gate line 53) | 16:51:39Z, 16:52:49Z | `ed47aea` |
| G2 graph correctness (final) | `eval-graph-correctness.20261124T183734Z.497fefdafd2d` | PASSED (succeeded, exit 0) | `90b4771` | `1e649dd54ea7` (gate line 88) | 18:37:34Z, 18:39:03Z | `fc441b4` |
| G3 retrieval | none: manifest of kind `not-evaluated` | not evaluated | n/a | `6c0def24d7eb` (gate line 36, approval pending) | n/a | n/a |
| G4 answer quality | none: manifest of kind `not-evaluated` | not evaluated | n/a | `e04da5ae8b96` (gate line 36, approval pending) | n/a | n/a |
| G5 performance and elasticity | `eval-perf-elasticity.20261124T151506Z.6fae8de3090a` | PASSED (succeeded, exit 0) | `11874a9` | `a59d82ed14c9` (gate line 54) | 15:15:06Z, 15:15:09Z | `825e7a0` |
| G6 agentic factory | `eval-factory-metrics.20261124T151724Z.72f7b877c4f2` | **FAILED** (exit 1), negative result | `11874a9` | `e4c8196867a8` (gate line 55) | 15:17:24Z, 15:17:35Z | `bf2501b` |
| G6 agentic factory (final) | `eval-factory-metrics.20261124T154049Z.a14188feecfa` | PASSED (succeeded, exit 0) | `9565ab2` | `48cf21aa6b7d` (gate line 74) | 15:40:49Z, 15:41:00Z | `28a451e` |
| G7 reproducibility | `eval-reproducibility.20261124T122548Z.c969f345df61` | **FAILED** (exit 1), earlier attempt | `aab4832` | `7a285f5f8e04` (gate line 34) | 12:25:48Z, 12:40:47Z | `d0b570f` |
| G7 reproducibility (record) | `eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` | **FAILED** (exit 1), the G7 record | `11874a9` | `262b3be1b8b2` (gate line 56) | 15:50:02Z, 16:35:25Z | `cfddac4` |

All runs were local and AWS-free, with every budget at 0 and a cost bound of 0.00 (gate line 14;
`experiments/README.md` section 9). G7 run `f1d73ee1ccb9` stays FAILED. By human decision it is the
G7 record and is not rerun (gate line 80).

## 2. G1 Entity resolution

Run: [`experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/).
Results: [`er-v1-metrics.json`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-metrics.json),
[`er-v2-metrics.json`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v2-metrics.json),
[`er-v1-reference-check.json`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/er-v1-reference-check.json),
[`gold-changes-er-v1-to-er-v2.tsv`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/results/gold-changes-er-v1-to-er-v2.tsv),
and the per-pair tables `er-v1-pairs.tsv` and `er-v2-pairs.tsv` (220 rows each).

### 2.1 Measured

**Gold set (Phase 5, decision D6).** The gold set is
[`docs/agent-runs/phase-05/gold/gold-review-labels.csv`](../docs/agent-runs/phase-05/gold/gold-review-labels.csv):
220 labelled pairs (105 `same`, 107 `different`, 8 `unsure`), sample seed 20261107, sampler
`er-review-queue-v1` (`reproduced.labels`, `reproduced.inputs` in both metrics files). The metrics
record its sha256 as `13cb9ab25b4e2f66573059eb5096ee73b33217796e9a62a108ff74ece8fd50bb`, and the
committed file hashes to that value (replayed, section 12). Unsure pairs are kept apart and enter no
metric, so 212 pairs are labelled `same` or `different`.

**Decisions evaluated.**

- er-v1: decisions run `run:v1:77a47b12…`, adjudication run `run:v1:dd1cd66d…`. These are "the Phase 5
  runs the gold sample was drawn from" (`notes` in `er-v1-metrics.json`).
- er-v2: decisions and adjudication run `run:v1:c777d56a…` (Experiment A ER output; `inputs.tsv`
  row `er-v2-decisions`). Each gold pair's outcome, stratum and path come from that run, joined by
  candidate key (`systemDecisionsCheck`).
- Both read 384514 candidates and 15328 works (`reproduced.inputs`).

**Treatments.** ACCEPTED is a merge. Under `unresolved-as-not-merged`, REJECTED, CONFLICT and
UNRESOLVED count as not merged. Under `decided-only`, UNRESOLVED pairs are left out
(`experiments/eval-er-gold/tools/evaluate.py` line 42). Coverage is the share of labelled pairs with a decided outcome.

**Confusion matrix, unweighted gold pairs** (`reproduced.overall.unweighted.confusion`):

| Label | er-v1 ACCEPTED | er-v1 CONFLICT | er-v1 REJECTED | er-v1 UNRESOLVED | er-v2 ACCEPTED | er-v2 CONFLICT | er-v2 REJECTED | er-v2 UNRESOLVED |
|---|---|---|---|---|---|---|---|---|
| same (105) | 87 | 0 | 0 | 18 | 87 | 0 | 0 | 18 |
| different (107) | 11 | 20 | 25 | 51 | 1 | 20 | 25 | 61 |
| unsure (8) | 2 | 0 | 0 | 6 | 2 | 0 | 0 | 6 |

Error counts (`reproduced.errors.counts`): er-v1 has 11 false positives, 18 false negatives that are
unresolved, and 0 decided false negatives. er-v2 has 1, 18 and 0.

**Precision, recall and F1, unweighted.** Wilson score intervals use z = 1.96 on the unweighted
gold-pair counts (`intervals.method`). The bootstrap uses 2000 resamples, seed 20261123, and
type-7 percentile quantiles 0.025 and 0.975. It covers only the `unresolved-as-not-merged`
treatment, and all 2000 resamples were defined (`bootstrap`).

| Policy | Treatment | Precision [Wilson 95%] | Recall [Wilson 95%] | F1 | Bootstrap 95%: P, R, F1 |
|---|---|---|---|---|---|
| er-v1 | unresolved-as-not-merged | 0.8878 (87/98) [0.8101, 0.9362] | 0.8286 (87/105) [0.7452, 0.8887] | 0.8571 | [0.8210, 0.9468], [0.7568, 0.8980], [0.8057, 0.9041] |
| er-v1 | decided-only | 0.8878 [0.8101, 0.9362] | 1.0000 (87/87) [0.9577, 1.0000] | 0.9405 | not computed |
| er-v2 | unresolved-as-not-merged | 0.9886 (87/88) [0.9384, 0.9980] | 0.8286 (87/105) [0.7452, 0.8887] | 0.9016 | [0.9615, 1.0000], [0.7568, 0.8980], [0.8557, 0.9423] |
| er-v2 | decided-only | 0.9886 [0.9384, 0.9980] | 1.0000 (87/87) [0.9577, 1.0000] | 0.9943 | not computed |

**Coverage and unresolved rate** (`reproduced.overall.unweighted`, `intervals.overall`,
`unresolvedRate`, `reproduced.fullRun`):

| Policy | Coverage on gold [Wilson] | Unresolved rate on gold [Wilson] | Unresolved rate, full population | Full-run outcomes (ACCEPTED, CONFLICT, REJECTED, UNRESOLVED) |
|---|---|---|---|---|
| er-v1 | 0.6745 (143/212) [0.6088, 0.7340] | 0.3255 (69/212) [0.2660, 0.3912] | 0.4545 (167470 of 368495 mention decisions) | 53755, 4438, 142832, 167470 |
| er-v2 | 0.6274 (133/212) [0.5605, 0.6896] | 0.3726 (79/212) [0.3104, 0.4395] | 0.4796 (176716 of 368495) | 44509, 4438, 142832, 176716 |

**Metrics by matching path, unweighted** (`reproduced.byPath`, `intervals.byPath`). Exact-id and
deterministic-bibliographic are identical under both policies.

| Path | Policy | Pairs (labelled) | Coverage [Wilson] | Precision [Wilson] | Recall, unresolved-as-not-merged [Wilson] | Recall, decided-only [Wilson] | F1 (unres. / decided) | Unresolved rate [Wilson] |
|---|---|---|---|---|---|---|---|---|
| exact-id | both | 50 (49) | 1.0000 [0.9273, 1.0000] | 1.0000 (29/29) [0.8830, 1.0000] | 1.0000 [0.8830, 1.0000] | 1.0000 [0.8830, 1.0000] | 1.0000 / 1.0000 | 0 [0, 0.0727] |
| deterministic-bibliographic | both | 30 (30) | 1.0000 [0.8865, 1.0000] | 1.0000 (30/30) [0.8865, 1.0000] | 1.0000 [0.8865, 1.0000] | 1.0000 [0.8865, 1.0000] | 1.0000 / 1.0000 | 0 [0, 0.1135] |
| probabilistic | er-v1 | 140 (133) | 0.4812 [0.3980, 0.5654] | 0.7179 (28/39) [0.5622, 0.8346] | 0.6087 (28/46) [0.4646, 0.7361] | 1.0000 [0.8794, 1.0000] | 0.6588 / 0.8358 | 0.5188 [0.4346, 0.6020] |
| probabilistic | er-v2 | 140 (133) | 0.4060 [0.3263, 0.4910] | 0.9655 (28/29) [0.8282, 0.9939] | 0.6087 (28/46) [0.4646, 0.7361] | 1.0000 [0.8794, 1.0000] | 0.7467 / 0.9825 | 0.5940 [0.5090, 0.6737] |

In the exact-id path, all 20 `different` pairs are CONFLICT and count as true negatives under both
treatments.

**llm-adjudicated path: not measured.** Both metrics files record `status` "not yet measured" with
the reason "all-abstain fake client fake:er-adjudicator-fake-v1: every adjudicated pair stays
UNRESOLVED". The adjudication block shows `llmClient` `fake-abstain-all`, 500 selected and 500
abstained (`reproduced.adjudication`). Gold pairs in the LLM band: 40 for er-v1 (17 same, 20
different, 3 unsure) and 22 for er-v2 (17, 2, 3). None was adjudicated in the run
(`goldPairsInLlmBandAdjudicatedInRun` 0). **Model adjudication quality is therefore not measured.**

**Stratum-weighted figures** (`reproduced.overall.weighted`, `bootstrap.stratumWeighted`). The
weights come from 10 strata over 368495 mention decisions (`reproduced.strata`;
`weightedPopulationRepresented` 1).

| Policy | Treatment | Precision | Recall | F1 | Bootstrap 95%: P, R, F1 | Coverage | Unresolved rate |
|---|---|---|---|---|---|---|---|
| er-v1 | unresolved-as-not-merged | 0.8164 | 0.5059 | 0.6247 | [0.7184, 0.8999], [0.4246, 0.6081], [0.5447, 0.7098] | 0.5455 | 0.4545 |
| er-v1 | decided-only | 0.8164 | 1.0000 | 0.8989 | not computed | | |
| er-v2 | unresolved-as-not-merged | 0.9801 | 0.4709 | 0.6361 | [0.9380, 1.0000], [0.4385, 0.5198], [0.6020, 0.6832] | 0.5204 | 0.4796 |
| er-v2 | decided-only | 0.9801 | 1.0000 | 0.9899 | not computed | | |

**er-v1 reference check: reproduced, 0 differences.** `er-v1-reference-check.json` records
`result` "reproduced" and `differences` [] against reference `er-v1-evaluation-metrics.json` (sha256
`d96bb4d767a0…`). The rule is "every compared field equal; numbers as IEEE doubles, exactly". The
compared top-level keys are inputs, policy, adjudication, labels, overall, byPath, strata,
weightedPopulationRepresented, errors and fullRun. Two of them were compared only in part
(`comparedPartially`, `er-v1-reference-check.json` lines 2-5): `errors` "counts only", and `inputs`
"every field except pairsTraced". `driver-stdout.txt` prints
`OK policy=er-v1 pairs=220 f1=0.8571428571428572 reference=reproduced`.

**notReproduced** (verbatim from both metrics files, lines 185-191):

```text
"errors.byCategory, errors.items": "cause categories and notes are a fixed reading of features in ErrorNotes.scala, not metrics"
"inputs.pairsTraced": "this tool joins labels to decisions by candidate key and checks the decision fields; it does not re-trace each pair to its J06 candidate and work records"
"schemaVersion, evaluationVersion, evaluationId, scope, treatment": "fixed report text and the evaluation ID preimage (grid config), not metrics"
"sensitivity": "the threshold sweep needs the per-decision scoring rules (Sweep.scala), not part of the required metrics"
"workResolution": "descriptive; work resolution is not evaluated as a model"
```

**Changes between policies** (`gold-changes-er-v1-to-er-v2.tsv`, 28 rows). Ten pairs changed
outcome, all labelled `different`, from ACCEPTED (probabilistic/accepted) to UNRESOLVED
(probabilistic/unresolved-outside-llm-band). Eighteen pairs changed only stratum, all labelled
`different` and UNRESOLVED under both policies, from unresolved-llm-band to
unresolved-outside-llm-band.

### 2.2 Interpretation (not a metric)

- The fall in false positives from 11 to 1 equals the 10 outcome changes in the change table. Every
  one of them is a `different` pair that er-v2 no longer accepts.
- er-v2's gold-set figures are optimistic. `er-v2-metrics.json` `notes` reads: "Optimistic: the
  er-v2 given-name guard was derived from these same gold labels
  (docs/agent-runs/phase-05/human-gate.md:35; accepted with this known limitation in
  docs/agent-runs/phase-11/human-gate.md:23), so they are not an independent test set for er-v2.
  er-v1 predates the labels."
- Recall under `unresolved-as-not-merged` is the same for both policies (87/105). The difference
  between the policies is in precision and coverage.

## 3. G2 Graph correctness

Final run: [`experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/),
at code.commitSha `90b4771`, which includes the GraphAudit empty-table fix (gate line 86). Results:
[`graph-audit.json`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/graph-audit.json),
[`provenance-audit.tsv`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/provenance-audit.tsv),
[`known-graph.json`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/known-graph.json),
[`known-graph-source.tsv`](../experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/raw/results/known-graph-source.tsv).

### 3.1 Measured

**Input.** The input is the Phase 6 local Spark output (`spark-c-20261109T024139Z`, run
`run-v1-be631441…`) and the J09 export of run `run-v1-77cece8b…`. Both are pinned by tree digest in
`raw/inputs.tsv`, where every row has status `ok`. The audit is read-only Spark 3.5.6
(`sparkVersion`). No Spark job was rerun (decision D4, gate line 10).

**Table sizes** (`tables`): 96135 researcher rows, 30656 work rows, 106782 authored rows, 213543
coauthor edges and 218200 support rows. J09 has 109129 pair candidates and 15328 works. Edges per
window: 1964-1999 11154, 2000-2009 16514, 2010-2019 28427, 2020-2026 50791, 1964-2026 106657.

**Referential integrity** (`integrity`). Every check has 0 violations:

| Check | Violations | Denominator |
|---|---|---|
| edge endpoint not a researcher of the edge's window | 0 | 427086 edge endpoints |
| support edgeId not an edge | 0 | 218200 support rows |
| support workId not a work of the support row's window | 0 | 218200 support rows |
| support endpoints or window differ from the edge's | 0 | 218200 support rows |
| authored researcherId not a researcher of the window | 0 | 106782 authored rows |
| authored workId not a work of the window | 0 | 106782 authored rows |
| edge not in canonical order or a self edge | 0 | 213543 edges |
| edge with a null key | 0 | 213543 edges |

**Duplicate rate** (`duplicates`). Every check has 0 violations:

| Check | Violations | Denominator |
|---|---|---|
| duplicate (window, researcherId) | 0 | 96135 researcher rows |
| duplicate (window, workId) | 0 | 30656 work rows |
| duplicate (window, researcherId, workId, mentionId) authored row | 0 | 106782 authored rows |
| duplicate edgeId | 0 | 213543 edges |
| duplicate (window, researcherA, researcherB) | 0 | 213543 edges |
| duplicate (edgeId, workId) support row | 0 | 218200 support rows |

**Orphan rate** (`orphans`):

| Check | Violations | Denominator | Rate |
|---|---|---|---|
| edge without a support row | 0 | 213543 edges | 0 |
| researcher without an authored row in its window | 0 | 96135 researcher rows | 0 |
| **work without an authored row in its window** | **810** | **30656 work rows** | **0.0264** |

The 810 of 30656 work rows without an authored row in their window is a measured, non-zero result.
The run does not record a cause, and this report claims none.

**Isolated researchers** (`isolatedResearchers`, reported apart from the checks): 3885 of 96135.
The tool's note reads "researchers with no coauthor edge in any window (single-author or
self-pair-only work); not an integrity error".

**Coauthor edge support rate** (`edgeSupport`): 213543 of 213543 edges are supported (rate 1), with
0 edges without support and 0 count mismatches. The rule is "support rows name exactly
jointPublicationCount distinct works and span firstCollaborationYear..lastCollaborationYear".

**Recorded integrity-violations table**: `recordedIntegrityViolations` is `{}`. The Phase 6 run's own
`_reports/summary.json` records `"integrityViolations": []` and `"identityViolations": 0` (checked by
the orchestrator, gate line 84).

**Sampled provenance audit** (`provenanceAudit`; one row per edge in `provenance-audit.tsv`, 100
data rows): window 1964-2026, seed 20261123, 100 requested, 100 sampled, **100 passed, 0 failed**.
The pass rate is 1 with a **Wilson 95% interval of [0.9630, 1.0000]**. Edges are sampled "ordered by
sha256("<seed>:<edgeId>") then edgeId; the first n". The rule is "every support row matches a J09
pair candidate (workId, sourceRecordId, year; mentions mapped through authored to the two
researchers) and a J09 work (workId, sourceRecordId); support works equal jointPublicationCount".

**Known small-graph suites** (`known-graph.json`, `allPassed` true): 7 suites, 55 tests, all passed,
with 0 failures, 0 errors and 0 skipped.

| Suite | Covers (verbatim) | Tests passed |
|---|---|---|
| `scholarchain.spark.KnownGraphSpec` | degree, weights, first and last years, representative works, canonical edges and support (jobs 1 to 3) | 13 of 13 |
| `scholarchain.spark.ComponentsSpec` | connected components per window | 6 of 6 |
| `scholarchain.spark.ConnectedLabelsSpec` | connected-label propagation (component labels) | 5 of 5 |
| `scholarchain.spark.PathsSpec` | bounded shortest paths, ties, depth bound, unreachable pairs | 11 of 11 |
| `scholarchain.spark.CommunitiesSpec` | communities, cross-community edges and bridge measures | 8 of 8 |
| `scholarchain.spark.CorenessSpec` | k-core (coreness) | 8 of 8 |
| `scholarchain.spark.TemporalSpec` | temporal changes between windows | 4 of 4 |

**Where the known small-graph results come from.** They are the JUnit reports of the G7 fresh-clone
build, run `eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` (`known-graph-source.tsv`; its
`sha256sums` value `32eaae6c…` equals the sha256 of that run's `raw/SHA256SUMS`, replayed in section
12). That G7 run **failed in BUILD** on an unrelated `tests/contracts` timing test (section 8). The
human decided that G2 uses this run's Spark test reports and states where they come from (gate line
80). The seven Spark suites passed in that build.

**Negative result: G2 run `eval-graph-correctness.20261124T165139Z.b33b85284b5a` FAILED** (frozen
`ed47aea`, at code.commitSha `11874a9`). In its `results/driver-failures.tsv`, step GRAPH-AUDIT
records "GraphAudit.java exited 1". Its `driver-stderr.txt` line 42 holds
`org.apache.spark.sql.AnalysisException: [UNABLE_TO_INFER_SCHEMA] Unable to infer schema for Parquet`.
The gate records the cause: GraphAudit.java:279 could not infer a Parquet schema from the pinned
Phase 6 integrity-violations directory, which holds only `_SUCCESS` (gate line 84). The known small
graphs passed in that run too (7 suites, 55 tests, `driver-stdout.txt`). The fix is at `90b4771`
(section 10).

### 3.2 Interpretation (not a metric)

- The manifest's null hypothesis names a referential-integrity violation, a failed sampled edge or a
  failed suite. None occurred. The 810 orphan work rows belong to the orphan checks, not to
  referential integrity. They remain a measured fact with no cause assigned.

## 4. G3 Retrieval: not evaluated

Manifest: [`experiments/eval-retrieval/manifest.json`](../experiments/eval-retrieval/manifest.json),
`kind` `not-evaluated`, approval `pending` (gate lines 13 and 36). There is no run.

**Reason** (manifest `workload.reason`): the serving path was never enabled. The course environment
sets `api_service_enabled = false`
([`infra/terraform/environments/course/course.tfvars`](../infra/terraform/environments/course/course.tfvars)
line 59; the comment at line 50 says the HTTP entry point exists). Every deployed run records
`api_service=none`: G7 `deploy-check.json` gives `apiServiceValues` `["none"]` over its 13
deployed records.

**Versioned benchmark questions and labels that exist** (the manifest inventory; each sha256 was
replayed against the blob at HEAD and matched, section 12):

| Path | What it is | sha256 |
|---|---|---|
| [`modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-questions-v1.json`](../modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-questions-v1.json) | `benchmark-questions-v1`: 45 questions over the known-graph-v1 fixture, with 7 model behaviours | `9967915c…` |
| [`modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-expected-v1.json`](../modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-expected-v1.json) | `benchmark-expected-v1`: 45 expected answers derived by hand from the fixture; `reviewStatus` `NEEDS_INDEPENDENT_HUMAN_REVIEW` | `edc3e224…` |
| [`modules/rag/src/main/resources/scholarchain/rag/retrieval-smoke-cases-v1.json`](../modules/rag/src/main/resources/scholarchain/rag/retrieval-smoke-cases-v1.json) | `retrieval-smoke-cases-v1`: 9 cases with expected neighbours from Spark run `run:v1:9f597a61` (window 2020-2026); smoke checks, not graded relevance labels | `959ecc84…` |

The manifest also inventories the versioned prompts and schemas under `prompts/` (8 files). Those
are the prompts under evaluation, not labels.

**Missing data** (manifest `missingData`, verbatim):

- "No retrieval results for graph-only, vector-only or fused retrieval: the API service and its
  retrievers were never deployed."
- "No relevance labels for real retrieved results: retrieval-smoke-cases-v1 holds expected
  neighbours for 9 smoke cases, not per-result relevance judgements."
- "No graded relevance labels, so nDCG cannot be computed even with results."
- "benchmark-expected-v1 is marked NEEDS_INDEPENDENT_HUMAN_REVIEW and covers the known-graph
  fixture, not the real corpus."

So recall at K, precision at K, MRR and nDCG were not computed for any mode.

## 5. G4 Answer quality: not evaluated

Manifest: [`experiments/eval-answer-quality/manifest.json`](../experiments/eval-answer-quality/manifest.json),
`kind` `not-evaluated`, approval `pending` (gate lines 13 and 36). There is no run. The reason and
the inventory are the same as for G3 (section 4).

**Missing data** (manifest `missingData`, verbatim):

- "No synthesized answers: the serving path that runs the answer synthesis prompt was never enabled."
- "No evaluation of claims, edges, paths or publications in answers, because no answer exists."
- "No human rating rubric for usefulness and clarity exists in the repository, and no human ratings
  were collected."
- "No separate judge prompt exists; an LLM-judged evaluation would need its own versioned prompt
  distinct from the answer prompt (law 3)."
- "benchmark-expected-v1 is marked NEEDS_INDEPENDENT_HUMAN_REVIEW; its gate (injection resistance,
  abstention recall, no unverified claims) applies to the fixture, not to real answers."

So claim support rate, edge, path and publication validity, identifier and numerical accuracy,
contradiction rate, abstention quality and the human rubric were not measured.

## 6. G5 Performance and elasticity

Run: [`experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261124T151506Z.6fae8de3090a/raw/`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261124T151506Z.6fae8de3090a/raw/).
Results: [`perf-elasticity.tsv`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261124T151506Z.6fae8de3090a/raw/results/perf-elasticity.tsv)
(cited as "tsv line N") and
[`perf-elasticity.json`](../experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261124T151506Z.6fae8de3090a/raw/results/perf-elasticity.json).
Source runs are the four Phase 15 runs A1, A2, B1 and B2 (see
[`experiments/phase-15-results.md`](../experiments/phase-15-results.md) section 1). The run also
records the three Phase 15 archives by sha256, with `sidecarAgrees` true and `contentRead` false
(`archives`).

### 6.1 Measured

**All four source runs are partial** (`outcome` "partial" for each run in `perf-elasticity.json`;
column 3 of every tsv row).

**Throughput.** The basis is "MAP_INPUT_RECORDS summed over J01 to J09 and the exported J09
records, over the hadoop-pipeline-full step wall time" (`throughput.basis`). Inputs are 888611
records and exports are 672529 records in every completed Hadoop arm.

| Run | Hadoop step wall (s) | Input records/s | Exported records/s | Source |
|---|---|---|---|---|
| A1 `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4` | 780 (COMPLETED) | 1139.2449 | 862.2167 | tsv lines 2, 4, 5 |
| A2 `exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde` | no Hadoop arm (Spark step FAILED after 20 s) | none | none | tsv line 17 |
| B1 `exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47` | 2746 (COMPLETED) | 323.6020 | 244.9122 | tsv lines 29-31 |
| B2 `exp-b-hadoop-burst.20261123T144255Z.019d29e6c024` | 1792 (COMPLETED) | 495.8767 | 375.2952 | tsv lines 50-52 |

A1's Spark step FAILED after 248 s (tsv line 3).

**Errors** (tsv): no run reports a failed map or reduce. NUM_FAILED_MAPS and NUM_FAILED_REDUCES are
0 in every run, and in A1, B1 and B2 "0 of 9 jobs report the counter".

| Run | NUM_KILLED_MAPS | NUM_KILLED_REDUCES | Steps not completed | Run failures recorded | tsv lines |
|---|---|---|---|---|---|
| A1 | 6 | 6 | 1 | 5 | 8-11 |
| A2 | 0 | 0 | 1 | 13 | 20-23 |
| B1 | 7 | 9 | 0 | 4 | 34-37 |
| B2 | 8 | 10 | 0 | 3 | 55-58 |

**Scaling (B only).**

| Run | Scale-out | Steps start to request (s) | Request to provisioned (s) | Task instance created to ready (s) | Scale-in | Steps end to released (s) | Steps end to instance end (s) | tsv lines |
|---|---|---|---|---|---|---|---|---|
| B1 | **spot-not-granted (FAIL)** | 188 | none | none | **no-scale-in-within-window (FAIL)** | none | none | 38-44 |
| B2 | scale-out (pass) | 197 | 273 | 171 | scale-in (pass) | 207 | 163 | 59-65 |

B2's scaling events (`perf-elasticity.json`, B2 `scaling.events`): 1 scale-out request, 2
scale-out provisioned rows, 1 scale-in request, 1 scale-in release, 0 Spot reclaims, and a peak of 4
requested and 4 running. B2's request row is at 2026-11-23T14:46:57Z, its provisioned row at
14:51:30Z, and its released row at 15:17:13Z. The B1 criteria are scale-out FAIL
(spot-not-granted) and scale-in FAIL (no-scale-in-within-window). Phase 15 records the B1 cause as
the missing AWSServiceRoleForEC2Spot service-linked role (`experiments/phase-15-results.md`
section 3, B1).

**Estimated cost, not billed.** Each run's `cost.kind` is "estimate recorded by the run (hourly
estimate x bounded wall time), not billed cost".

| Run | Estimated USD | Cost bound USD | tsv line |
|---|---|---|---|
| A1 | 2.16 | 5.00 | 12 |
| A2 | 1.08 | 5.00 | 24 |
| B1 | 1.45 | 2.50 | 45 |
| B2 | 1.45 | 2.50 | 66 |

**p50, p95 and p99: not available.** Every run has the three latency rows empty with "not
available" (tsv lines 13-15, 25-27, 46-48, 67-69). The reason is "no request-serving load was run:
the serving path was never enabled (api_service_enabled = false; every deployed run shows
api_service=none), so no request latency exists to report" (`perf-elasticity.json` lines 79, 177,
259, 404).

**Recovery time: not measured.** Every run has an empty `recoveryTime` row with "not measured" (tsv
lines 16, 28, 49, 70). The reason is "no failure-recovery experiment (failure injection) was run;
the failed attempts of A and B are recorded failures, not injected faults with a measured recovery"
(`perf-elasticity.json` lines 86, 184, 266, 411).

**No interval is computed.** `variability.note` (`perf-elasticity.json` line 510) says: "the
completed Hadoop runs read the same pinned inputs but differ in configuration (A: 4 reducers on 3
instances; B: 16 reducers with a task-group scale-out), so they are not repeats of one
configuration and no interval is computed; each B attempt is a single observation of its scaling
behaviour". The recorded wall times are A1 780 s, B1 2746 s and B2 1792 s
(`variability.hadoopPipelineWallSeconds`).

### 6.2 Interpretation (not a metric)

- The throughput figures are not comparable as a speed result. The configurations differ, and n is
  1 per configuration (the run's own note above; Phase 15 limitations).

## 7. G6 Agentic software factory

Final run: [`experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/),
at code.commitSha `9565ab2`, which includes the excerpt-masking fix. Results:
[`factory-metrics.json`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/results/factory-metrics.json)
and the items table
[`factory-items.tsv`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/results/factory-items.tsv).
The items table has 440 rows (lines 2-441). Each row gives rule, phase, file, line, detail and
excerpt, so every count below traces to file and line citations. Counting rules:
[`experiments/eval-factory-metrics/counting-rules.json`](../experiments/eval-factory-metrics/counting-rules.json)
(`rulesSha256` `e9d6c4f9…` in `factory-metrics.json`).

Method, from `factory-metrics.json`: "deterministic pattern counts over git blobs at the commit; no
model judging". It read 117 markdown files of 152 listed. The rule scope, verbatim from
`counting-rules.json`:

> Every file under docs/agent-runs/ in the tree of code.commitSha, read with git (git ls-tree, git
> show), never the working tree. Files named prompt*.md are work orders, which quote the report
> contract, so they are excluded from every line rule. Counts are exact counts of the rule as
> written; a rule marked needsHumanConfirmation is a pattern match whose items a human must confirm
> before the count is reported as the metric. No model or LLM judges anything.

The human's reporting rules for R1, R3, R6, R7 and R8 are binding (gate line 67).

### 7.1 Measured metrics (rules that need no human confirmation)

**R1 first-pass acceptance rate by agent.** Items: tsv lines 2-34.

Rule (verbatim): "A unit is a distinct (phase, agent) pair where the agent appears in an OWNER line
(regex unitLine) of a file matching unitFiles in that phase. The unit is accepted on the first pass
when no file matching repairFiles in the same phase has an OWNER line naming the same agent. Rate
per agent = accepted units / units. Phases without any unit file are listed, not counted."

Regexes (verbatim):

```text
unitFiles:   ^docs/agent-runs/phase-[0-9]{2}/agent-report[^/]*\.md$
repairFiles: ^docs/agent-runs/phase-[0-9]{2}/repair-[0-9]+[^/]*\.md$
unitLine:    ^\s*\**OWNER:?\**\s*`?([a-z][a-z-]*[a-z])`?
```

Overall: 18 of 33 units were accepted on the first pass, a rate of 0.5455.

The 33 units include `orchestrator`, which has no `.claude/agents/` file: it is the main session,
and it was counted from `docs/agent-runs/phase-00/agent-report.md:69` (tsv line 2), accepted 1 of 1.
Without it, 17 of 32 subagent units were accepted on the first pass, a rate of 0.5313 (derived here
by subtracting that one unit; not a field of `factory-metrics.json`).

| Agent | Accepted / units | Rate |
|---|---|---|
| build-engineer | 3 / 4 | 0.75 |
| dataset-engineer | 0 / 1 | 0.00 |
| domain-engineer | 1 / 3 | 0.3333 |
| experiment-engineer | 0 / 1 | 0.00 |
| factory-engineer | 1 / 1 | 1.00 |
| hadoop-engineer | 1 / 1 | 1.00 |
| infra-engineer | 3 / 5 | 0.60 |
| orchestrator | 1 / 1 | 1.00 |
| rag-engineer | 0 / 2 | 0.00 |
| service-engineer | 1 / 3 | 0.3333 |
| spark-engineer | 3 / 3 | 1.00 |
| storage-engineer | 1 / 4 | 0.25 |
| test-engineer | 3 / 4 | 0.75 |

Denominator gap: **phases 01, 04, 05 and 14 have no OWNER line in their agent reports and are
excluded from the denominator.** Each has an `agent-report.md` at `9565ab2`, and the unitLine regex
matches 0 lines in each (replayed, section 12). Phases 15 and 16 have no agent report and are listed
in `phasesWithoutAgentReport`.

**R2 number of BLOCKED-ON events.** Items: tsv lines 35-78.

Rule (verbatim): "Each line that starts a report status with BLOCKED-ON (regex line) in any
non-prompt .md file is one event, counted per phase. The value of the BLOCKED-ON OWNER line that
follows within the same report (first match of ownerLine within the next 40 lines) is recorded as
the routed owner."

```text
files:     ^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\.md$
line:      ^\s*\**STATUS:?\**\s*BLOCKED-ON
ownerLine: ^\s*\**BLOCKED-ON OWNER:?\**\s*(.+)$
```

Count: 44. Per phase: 01 5, 03 1, 06 1, 07 3, 08 1, 09 9, 10 3, 11 11, 13 10. For 18 events no
routed owner line was found (`byRoutedOwner` "<none found>"). The full routed-owner list is in
`factory-metrics.json` `results.R2.byRoutedOwner`.

**R4 number and severity of reviewer findings.** Items: tsv lines 100-254.

Rule (verbatim): "In each file matching files, a finding is a bullet line with a bracketed severity
(regex bullet). A file with no bullet finding is counted with the numbered bold form (regex
numbered) instead, so a finding listed in both forms counts once. Counted per phase and severity
(critical, major, minor). A review file with severity words but no finding line of either form is
listed for human confirmation and counted as 0."

```text
files:        ^docs/agent-runs/phase-[0-9]{2}/review-report[^/]*\.md$
bullet:       ^\s*[-*]\s+\**\[(critical|major|minor)\]\**
numbered:     ^\s*[0-9]+\.\s+\*\*\[(critical|major|minor)\]\*\*
severityWord: \b(critical|major|minor)\b
```

Count: 151 findings, of which 1 is critical, 41 major and 109 minor.

| Phase | Critical | Major | Minor |
|---|---|---|---|
| 02 | 0 | 1 | 10 |
| 03 | 0 | 12 | 34 |
| 08 | 0 | 1 | 0 |
| 09 | 0 | 3 | 1 |
| 10 | 0 | 0 | 3 |
| 11 | 0 | 4 | 4 |
| 12 | 1 | 18 | 20 |
| 13 | 0 | 2 | 37 |

Four review files have severity words but no finding line, so they count as 0 and are listed for
human confirmation: phase-04 (2 severity-word lines), phase-05 (2), phase-06 (4) and phase-07 (4)
`review-report.md` (`reviewFilesWithoutFindingLines`; the 4 "no finding line" rows in the items
table).

**R5 repair iterations per phase.** Items: tsv lines 255-289.

Rule (verbatim): "Each file directly under a phase directory whose name matches repair-NN with an
optional suffix and ends in .md is one repair iteration of that phase (directories such as
repair-03-evidence/ are not counted)."

```text
files: ^docs/agent-runs/phase-([0-9]{2})/repair-[0-9]+[^/]*\.md$
```

Count: 35 over 17 phases, 14 of which have repairs. Per phase: 00 0, 01 2, 02 2, 03 5, 04 1, 05 1,
06 0, 07 2, 08 1, 09 1, 10 1, 11 6, 12 2, 13 4, 14 4, 15 3, 16 0.

### 7.2 Unconfirmed pattern counts (R3, R6, R7, R8): interpretation, not metrics

By the human's decision (gate line 67), R3, R6 and R7 are **unconfirmed pattern counts**. No human
has confirmed their items (`needsHumanConfirmation` true). They are reported as interpretation, not
as metrics. The false-positive examples below are taken from the items table, and the false-negative
risks are this report's reading of the regex. Both are **interpretation**.

**R3 ownership violations caught: 21 unconfirmed pattern matches.** Items: tsv lines 79-99. Per
phase: 00 1, 01 11, 02 1, 03 2, 11 3, 12 1, 13 1, 15 1.

- Rule (verbatim): "Each line in any non-prompt .md file that names the ownership guard or an
  ownership refusal (regex line). One line is one candidate item; the same incident told twice
  counts twice until a human merges it."
- Regex (verbatim, case-insensitive), with files `^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\.md$`:

  ```text
  guard-ownership|ownership violation|outside (its|my|the agent's|their) owned paths|not (the|an) owner of|unowned path|declined? .{0,40}owner
  ```

- False-positive examples (interpretation):
  - tsv line 80, `docs/agent-runs/phase-01/agent-report.md:23`, and tsv line 81, `:39`, list the
    hook file by name.
  - tsv line 83, `docs/agent-runs/phase-01/probes.md:100`, is a git status line (`A
    .claude/hooks/guard-ownership.sh`).
  - tsv line 96, `docs/agent-runs/phase-11/review-report.md:23` ("I found no ownership violation"),
    and tsv line 99, `docs/agent-runs/phase-15/repair-02.md:216` ("No security widening, ownership
    violation, ... was found"), are negations.
  - tsv lines 85-90, `docs/agent-runs/phase-01/probes.md:578-610`, retell one probe in which the
    hook never ran ("No write was attempted").
- False-negative risks (interpretation): an ownership refusal worded without any of these phrases
  (for example "belongs to", or a bare `BLOCKED-ON <owner>`) is not counted. Prompt files and files
  outside `docs/agent-runs/` are not read.

**R6 manual interventions: 14 unconfirmed pattern matches.** Items: tsv lines 290-303. Per phase:
00 1, 03 1, 04 1, 05 1, 06 1, 07 1, 08 1, 09 1, 10 1, 12 2, 13 3.

- Rule (verbatim): "Each line in a human gate file (files) that records a manual human action
  (regex line)."
- Regex (verbatim, case-insensitive), with files `^docs/agent-runs/phase-[0-9]{2}/human-gate[^/]*\.md$`:

  ```text
  \bmanual(ly)?\b|\bby hand\b|\bthe human (edited|fixed|wrote|saved|ran|changed|corrected|removed|added|deleted|replaced|restored|reverted|committed)\b
  ```

- False-positive examples (interpretation):
  - tsv line 290, `docs/agent-runs/phase-00/human-gate.md:17`, reads "Manual changes: none to the
    generated file."
  - tsv lines 291-298 (phases 03 to 10) are "Manual changes" headings, which match whatever the
    section holds.
  - tsv lines 300-303, `docs/agent-runs/phase-12/human-gate.md:127` and
    `docs/agent-runs/phase-13/human-gate.md:12, 13, 158`, list manual actions to be done before a
    deployment, not actions recorded as done.
- False-negative risks (interpretation): a human action worded without these phrases is not
  counted. For example, `docs/agent-runs/phase-16/human-gate.md:18` at `9565ab2` ("removed during
  the disk cleanup on the human's instruction") does not match the regex (replayed, section 12).
  Agent reports and repair files that record human actions are outside the file scope.

**R7 tests or hooks that prevented an unsafe action: 133 unconfirmed pattern matches.** Items: tsv
lines 304-436. Per phase: 00 2, 01 19, 02 9, 03 11, 06 3, 07 7, 08 7, 09 12, 10 5, 11 30, 12 3,
13 23, 15 1, 16 1.

- Rule (verbatim): "Each line in any non-prompt .md file where a guard hook, a hook, a test or a
  check is named together with blocking, denying, refusing, preventing or catching, in either order
  within 120 characters (regex line)."
- Regex (verbatim, case-insensitive), with files `^docs/agent-runs/phase-[0-9]{2}/(?!prompt)[^/]+\.md$`:

  ```text
  (guard-(ownership|dangerous)\.sh|\bhooks?\b|\btests?\b|\bchecks?\b).{0,120}\b(blocked|denied|refused|prevented|caught|stopped)\b|\b(blocked|denied|refused|prevented|caught|stopped)\b.{0,120}(guard-(ownership|dangerous)\.sh|\bhooks?\b)
  ```

- False-positive examples (interpretation):
  - tsv line 310, `docs/agent-runs/phase-01/probes.md:31`, quotes the report contract.
  - tsv line 325, `docs/agent-runs/phase-02/agent-report.md:101`, and tsv line 409,
    `docs/agent-runs/phase-12/agent-report.md:136`, are guard false positives that blocked safe
    commands.
  - tsv line 408, `docs/agent-runs/phase-11/review-report.md:87`, describes product behaviour
    ("repeated headers refused").
  - tsv line 415, `docs/agent-runs/phase-13/agent-report.md:574`, describes an IAM design ("denied
    secret reads by design").
  - tsv line 432, `docs/agent-runs/phase-13/repair-04.md:29`, records that `markTestRun` did not run.
  - tsv lines 311-313, 314-316 and 322-324 (`docs/agent-runs/phase-01/probes.md:233-248, 298-312,
    634-648`) each count one block three times: in the tool result, in the orchestrator's narration,
    and in the narration's quote of the hook output.
- False-negative risks (interpretation): a block narrated with another verb ("blocks", "rejects",
  "refusal") or more than 120 characters from the named hook or test is not counted. For example,
  `docs/agent-runs/phase-16/human-gate.md:45` and `:50` at `9565ab2` (a SCRIPT-HUMAN-ONLY block, and
  a validator refusal with code 30) do not match (replayed, section 12). Shell logs and raw outputs
  outside `docs/agent-runs/*.md` are not read.

**R8 agent-generated artifacts that required substantial human rewrite.** By the human's decision
(gate line 67), R8 is reported as **one confirmed human rewrite** plus the unconfirmed pattern count.

- **Confirmed item (human decision, gate line 67):** `docs/agent-runs/phase-14/agent-report.md`.
  Its plan approval lines carried commit hashes that `human-gate.md` did not support, and they were
  rewritten on human instruction.
- **Unconfirmed pattern count: 5** (interpretation, not a metric). Items: tsv lines 437-441. Per
  phase: README 1, 00 1, 01 1, 03 1, 16 1. The failed run counted 4. The fifth item is new:
  `docs/agent-runs/phase-16/human-gate.md:67` (gate line 78).
- Rule (verbatim): "Each line in a human gate file or the agent-runs README (files) that records a
  human rewrite or a human-authored replacement (regex line)."
- Regex (verbatim, case-insensitive), with files
  `^docs/agent-runs/(phase-[0-9]{2}/human-gate[^/]*\.md|README\.md)$`:

  ```text
  rewr(o|i)te|rewritten|human[- ]authored|the human saved|replaced by the human|the human (re)?wrote|substantial(ly)? (edit|chang|rewr)
  ```

- **The pattern scope cannot find the confirmed item.** The rule reads only human-gate files and the
  agent-runs README. The confirmed rewrite is of an agent report, and the phase 14 human gate at
  `9565ab2` has no line that matches the regex (R8 `perPhase` has no phase 14).
- False-positive examples (interpretation):
  - tsv line 441, `docs/agent-runs/phase-16/human-gate.md:67`, is the human's reporting decision,
    which quotes the R8 wording itself.
  - tsv line 440, `docs/agent-runs/phase-03/human-gate.md:23` ("Human authored: prompts, decisions,
    and this note"), names human-owned files, not rewritten agent artifacts.
  - tsv lines 437 and 439 (`docs/agent-runs/README.md:25`, `docs/agent-runs/phase-01/human-gate.md:21`)
    record the human saving factory-engineer's draft because that agent could not write the path.
- False-negative risks (interpretation): rewrites recorded outside human-gate files, in commit
  messages, or in other words.

**Negative result: G6 run `eval-factory-metrics.20261124T151724Z.72f7b877c4f2` FAILED** (frozen
`bf2501b`, at code.commitSha `11874a9`). Its `run-record.json` `exitStatus.reason` (line 27) is "raw
output holds a local absolute path". Its `failures[0].message` (line 33) is "raw output holds a local
absolute path (left as written, never edited): results/factory-items.tsv:434". count.py had copied
an excerpt of `docs/agent-runs/phase-13/repair-04.md:605` that holds the repository's local path
(gate line 66). The fix and its tests are in section 10. In the final run, row 434 holds the masked
excerpt. Its R1-R7 counts equal the failed run's, and R8 went from 4 to 5 (gate line 78;
`factory-metrics.json` of both runs).

## 8. G7 Reproducibility

The G7 record (human decision, gate line 80: "this run is the G7 record: every reproduction step
passed, the build failed on one timing assertion") is run
[`experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/).
Its outcome is **FAILED** (exit 1, frozen `cfddac4`). Its `run-record.json` failures are EXECUTE
("the driver exited 1") and BUILD ("sbt -batch clean check exit 1 in the fresh clone
(sbt-clean-check.log)").

### 8.1 Measured

**Step outcome.** `steps.tsv` has 9 rows of 6 step kinds (CLONE, REDERIVE, DEPLOY, BUILD, ER-REPLAY,
HADOOP-REPLAY). Five step kinds passed, with all 4 REDERIVE rows passing, and **BUILD failed**
(`steps.tsv` line 8). Clean-checkout build success, a G7 measure in the work order (prompt.md line
17), is therefore **no**.

**Steps** (`results/steps.tsv`, verbatim rows):

| Step | Result | Detail |
|---|---|---|
| CLONE | pass | fresh clone at 11874a93ce3bfa525b48de15ec461a1547593c56, tree clean |
| REDERIVE exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4 | pass | 14 derived files byte-identical |
| REDERIVE exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde | pass | 14 derived files byte-identical |
| REDERIVE exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47 | pass | 19 derived files byte-identical |
| REDERIVE exp-b-hadoop-burst.20261123T144255Z.019d29e6c024 | pass | 19 derived files byte-identical |
| DEPLOY | pass | every DEPLOYED record is from an approved plan (deploy-check.json) |
| BUILD | **fail** | sbt -batch clean check exit 1 in the fresh clone (sbt-clean-check.log) |
| ER-REPLAY | pass | summary.json equal to er-exp-a-20261121T223026Z apart from runId |
| HADOOP-REPLAY | pass | record counts equal to A1 for every job and export table |

**REDERIVE** (`results/rederive.tsv`): 4 of 4 Phase 15 runs re-derived with derive exit 0 and
`changed` none, which is 66 derived files byte-identical (14 + 14 + 19 + 19).

**HADOOP-REPLAY** (`results/hadoop-replay.json`, `results/hadoop-replay.tsv`): a local
LocalJobRunner replay (`replayRunId` `run:v1:75a6e71c…`) on Experiment A's pinned inputs, compared
with A1 (`a1Derived` `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4`). **51 of 51 record
counts are equal**, with `differences` [] over 9 jobs. The 51 are 36 job counters (MAP_INPUT_RECORDS,
MAP_OUTPUT_RECORDS, REDUCE_INPUT_RECORDS and REDUCE_OUTPUT_RECORDS for each of 9 jobs) and 15 export
tables. Nine of the 51 are REDUCE_OUTPUT_RECORDS rows that are 0 in both A1 and the replay
(`hadoop-replay.tsv` lines 5, 11, 17, 23, 29, 35, 41, 47 and 53), so 42 equal counts are non-trivial
and 9 are 0 = 0. No other compared count is 0. Another 18 rows are kind `information` and are never compared (SPILLED_RECORDS and
REDUCE_SHUFFLE_BYTES per job). The tool's header says they "depend on the runner, the reducer count
and the machine" (`experiments/eval-reproducibility/tools/compare-hadoop.py` lines 6-10). In the
information rows, REDUCE_SHUFFLE_BYTES differs from A1 in 7 of 9 jobs, and SPILLED_RECORDS is equal
in 9 of 9.

| Export table | A1 records | Replay records |
|---|---|---|
| abstracts | 194 | 194 |
| author-affiliations | 892 | 892 |
| author-mentions | 54787 | 54787 |
| author-paper | 53391 | 53391 |
| exact-matches | 23230 | 23230 |
| institutions | 405 | 405 |
| match-candidates | 384514 | 384514 |
| orcid-profiles | 199 | 199 |
| pair-candidates | 109129 | 109129 |
| source-extras | 394 | 394 |
| teams | 14923 | 14923 |
| topics | 160 | 160 |
| venues | 49 | 49 |
| work-links | 14934 | 14934 |
| works | 15328 | 15328 |

**ER-REPLAY** (`results/er-replay.json`): `differences` [] against
`er-exp-a-20261121T223026Z`, with only `runId` masked ("runId is derived from the code version"; both
are `run:v1:c777d56a…`). `driver-stdout.txt` prints `OK differences=0`.

**DEPLOY** (`results/deploy-check.json`): no new deployment (`newDeployment` false). The check
covers 23 deploy records: 13 DEPLOYED, 4 FAILED and 6 REFUSED. All 13 DEPLOYED records are from an
approved plan, and `tfplanMismatches` is 0. The rule is "DEPLOYED, sha256(plan.tfplan) equals the
logged plan_sha256, an unrevoked PLAN-APPROVED record names it, and its git_sha equals the deployed
git_sha". The DEPLOYED records' gates are `docs/agent-runs/phase-15/human-gate.md` (11) and
`docs/agent-runs/phase-14/human-gate.md` (2). `apiServiceValues` is `["none"]`.

**BUILD** (`results/build.json`, `results/sbt-clean-check.log`): `sbtCleanCheckExit` 1 and `passed`
false. The JUnit reports hold **2108 of 2108 tests in 237 suites, with 1 failure**, 0 errors and 0
skipped.

| Report module | Suites | Tests | Failures |
|---|---|---|---|
| modules/entity-resolution | 13 | 189 | 0 |
| modules/hadoop | 16 | 141 | 0 |
| modules/rag | 33 | 259 | 0 |
| modules/services | 26 | 204 | 0 |
| modules/spark | 15 | 149 | 0 |
| modules/storage | 67 | 490 | 0 |
| tests/contracts | 54 | 613 | **1** |
| tests/spark-fixtures | 13 | 63 | 0 |

The one failure is in `scholarchain.tests.adversarial.api.DownstreamTimeoutSpec`. The test is
"R-ADV19-TO-SYNC: a hung workflow makes a SYNC query 504 with its job ID; the job agrees", with the
message "1983 was not less than 1500 a SYNC query with a 200 ms deadline over a 2500 ms workflow
took 1983 ms (status 504, body {... "code":"TIMEOUT" ...})" (`sbt-clean-check.log` lines 4068-4069,
4713-4716). The response was the correct 504 TIMEOUT, slower than its bound (gate line 79). The gate
also records that WSL was not killed in this run: peak use was 5586 MB of 7943 MB, with no swap used
(gate line 79).

**Gap: `build.json` leaves out the two core suites.** `sbt-clean-check.log` has two test summaries
of 774 tests in 19 suites each, both passing: lines 3359-3361 and 3374-3376. `build.json` has no
`modules/core` entry. The log's 10 "Tests:" summary lines total 3654 succeeded, 1 failed and 1
canceled, which is 2108 + 2 x 774 = 3656 tests.

- Interpretation: the core module builds to `modules/core/target/jvm-2.12` and
  `modules/core/target/jvm-3` (log lines 38-49). `experiments/eval-reproducibility/tools/reports.py` copies only
  `<module>/target/test-reports` (lines 8 and 26). That would explain why the core reports are not
  in the summary.

**Earlier attempt: `eval-reproducibility.20261124T122548Z.c969f345df61` FAILED** (frozen `d0b570f`,
commit message "Freeze the failed G7 reproducibility attempt (WSL killed for low memory)"; at
code.commitSha `aab4832`). Its `run-record.json` reason is "the run ended before the driver
finished". Its `steps.tsv` shows CLONE, the four REDERIVE rows (14, 14, 19 and 19 files
byte-identical) and DEPLOY passing, and no BUILD row. Its `driver-stdout.txt` ends at `== BUILD`.
The rerun followed after the WSL memory limit was raised (gate line 58).

**Follow-up test change (after the G7 record, which stays FAILED).** Commit `4d01941` ("Gate the
DownstreamTimeoutSpec timeout tests instead of bounding wall-clock time", test-engineer WO-16-T2,
reviewed by code-reviewer WO-16-RV1, APPROVE) changes `ApiKit.scala` and `DownstreamTimeoutSpec.scala`
under `tests/contracts`. Its commit message records "sbt check passed (3655 succeeded, 0 failed)".
The gate records the same check as "3656 reported, 3655 succeeded, 0 failed, 1 canceled" (gate
line 97). That result was not replayed for this report. G7 was not rerun after the change (gate line
80), so the G7 record is unchanged.

### 8.2 Interpretation (not a metric)

- **Human characterisation (quoted human decision, gate line 80):** "this run is the G7 record:
  every reproduction step passed, the build failed on one timing assertion". This is the human's
  reading. The measured step outcome is in 8.1: 5 of 6 step kinds passed, BUILD failed, and
  clean-checkout build success is no.
- **Diagnosis (test-engineer WO-16-T1, read-only, gate line 90), an interpretation:** verdict (a),
  the timing bound was too tight under full build load, with no services defect. The recorded
  evidence: "The router logged the request at 1982 ms, under the 2000 ms registry timeout and the
  2500 ms workflow sleep, with the job-deadline message. The contract suites run in parallel in
  sbt's JVM while the Spark fixture JVM starts up. Warm isolated runs took 206-234 ms
  (phase-13/repair-03.md:569-576). GC or safepoint pauses are not excluded."
- **Residual risk of the diagnosis:** it is an inference from one slow run. GC or safepoint pauses
  are not excluded, and a slow timeout path in services under load is not disproven by a
  measurement. The timeout itself was correct (504 TIMEOUT).
- The G7 record remains FAILED.

## 9. Confidence intervals and variability

| Group | Intervals or variability reported | Source |
|---|---|---|
| G1 | Wilson 95% intervals on every unweighted proportion (overall and by path), and a 2000-resample percentile bootstrap for P, R and F1, unweighted and stratum-weighted | `er-v1-metrics.json`, `er-v2-metrics.json` (`intervals`, `bootstrap`) |
| G2 | Wilson 95% interval [0.9630, 1.0000] on the provenance pass rate. Integrity, duplicate and orphan figures are a census of the tables, so no interval applies. | `graph-audit.json` `provenanceAudit.wilson95` |
| G5 | No interval. The run says "no interval is computed" because A and B differ in configuration (section 6) | `perf-elasticity.json` `variability` |
| G6 | No interval. The counts are exact counts over a fixed git tree. Repeat: the failed and the final run give identical R1-R7 counts, and R8 differs by one new item | gate line 78; both `factory-metrics.json` files |
| G7 | Determinism checks rather than intervals: REDERIVE byte-identical in both G7 runs (`c969f345df61` and `f1d73ee1ccb9`), ER-REPLAY 0 differences, and HADOOP-REPLAY 51 of 51 equal (42 non-trivial, 9 are 0 = 0) | both `steps.tsv` files, `er-replay.json`, `hadoop-replay.json` |
| G2 (repeat) | The known small-graph suites gave 7 suites and 55 tests passing in both G2 runs | both `driver-stdout.txt` files |

## 10. Process record (facts, with the gate lines)

- **Manifest re-pins.** The first approvals at code.commitSha `aab4832` were superseded. After the
  `.gitattributes` commit `07666d8` and the constitutional commit `11874a9`, the validator refused
  the G1 run (code 30). By human decision, all five evaluation manifests were re-pinned to `11874a9`
  with nothing else changed, re-validated and re-approved (gate lines 48-56). G6 was re-pinned to
  `9565ab2` (gate lines 72-74), and G2 to `90b4771` (gate lines 86-88).
- **count.py fix (G6).** Commit `9565ab2` (experiment-engineer WO-16-E4) masks local root paths in
  excerpts. `test-tools.sh` gave passed=22 failed=4 before the fix and passed=26 failed=0 after it.
  `experiments/_eval/tests/test-run.sh` gave passed=45 failed=0. On the tree at `11874a9`, the fixed
  tool gives counts, items and line citations identical to the frozen failed run, and only the
  excerpt at row 434 is masked (gate line 72).
- **GraphAudit fix (G2).** Commit `90b4771` (experiment-engineer WO-16-E7) counts an empty
  integrity-violations table as zero. `test-tools.sh` gave passed=27 failed=2 before the fix and
  passed=29 failed=0 after it, and `test-run.sh` gave passed=45 failed=0. sbt check passed (3655
  succeeded, 0 failed, 1 canceled), with DownstreamTimeoutSpec passing in that run (gate line 86).
- **Author reset.** The G1 freeze commit's author was reset to the Windows identity, with content
  unchanged (gate line 65).
- **Run-order deviation.** The gate's planned order was that G7 runs on a clean tree directly after
  the G6 freeze, and that the count.py fix, the G6 re-pin and the G6 rerun follow the G7 freeze (gate
  line 68). In fact G7 waited for the WSL memory confirmation, and the G6 work ran first. G7 started
  at 2026-11-24T15:50:02Z with head `28a451e` (G7 `run-record.json` lines 16 and 78), after the G6
  rerun was frozen at `28a451e`. The gate records the deviation (gate line 98). Results are
  unaffected: the G7 clone is at code.commitSha `11874a9` (`steps.tsv` line 2), and the runner binds
  the tools to code.commitSha (BIND-TOOLS, `experiments/README.md` section 9).
- **Open items.** These are not resolved in this phase. Nothing below is claimed fixed:
  - Two wall-clock-bound tests remain in
    [`DownstreamTimeoutSpec.scala`](../tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/DownstreamTimeoutSpec.scala):
    the request-timeout GRAPH test at line 194 ("R-ADV19-TO-GRAPH: a lower request timeoutMillis
    bounds the wait below the policy", which asserts `ms < 1200` at line 201) and R-ADV19-TO-EVID at
    line 205 (which asserts `ms < 1500` at line 210). Owner: `test-engineer`.
  - code-reviewer's minor finding on R-ADV19-TO-GRAPH (WO-16-RV1, APPROVE): the configured 150 ms
    attempt deadline is no longer shown end to end. It is recorded verbatim in
    [`docs/agent-runs/phase-16/review-report.md`](../docs/agent-runs/phase-16/review-report.md) line
    13. That file's RISKS line (line 20) also names the two wall-clock tests above. The end-of-phase
    review WO-16-RV2 (REQUEST_CHANGES, minor findings only, gate line 99) is recorded in the same
    file. Owner: `test-engineer`.
  - Superseded approvals are marked only in prose ("superseded" or "supersedes", gate lines 50, 72 and
    86). The gate has no `EXPERIMENT-REVOKED` line (0 occurrences). As code-reviewer WO-16-RV2
    reports, the validator would therefore still accept a superseded checksum at stage 22 (exit 22),
    although other stages refuse such a run today. Owner: `human`.
  - `experiments/eval-graph-correctness/tools/GraphAudit.java` lines 280-281: a missing
    `integrity-violations/` directory is read as an empty stream, so it is reported as zero recorded
    violations, not as an error. Owner: `experiment-engineer`.
  - `.gitattributes` line 55 (`experiments/**/raw/** text eol=lf`): future raw files with CRLF, or
    binary types not listed as binary (for example `.crc`, extensionless `part-*`, `.snappy`, `.avro`,
    `.tar`), would be normalised. None exists today: 07666d8 rehashed 246 tracked raw files and
    SHA256SUMS with 0 changes (gate line 96). Owner: `build-engineer`.
  - The failed G2 run's `driver-stderr.txt` line 2 records the host name. The human's decision covered
    the WSL user name only (gate line 85). Not decided.
  - Deferred infra finding (3) (gate line 46): every `scripts/*.sh` is mode 100644 in the git index
    (`git ls-files -s`, replayed). The human decided on no change: "nothing on file modes since every
    documented command runs the scripts through bash" (gate line 100). Owner: `infra-engineer`.
  - The `.claude/settings.json` part of WO-16-F2 takes effect only after a session restart (gate line
    44). Owner: `human`.
  - `docs/agent-runs/phase-16/agent-report.md` (`docs/agents.md` section 10) has not been assembled.
    Owner: `human` / orchestrator.
  - Two rows of [`scripts/README.md`](../scripts/README.md) carry qualifiers that
    [`docs/agents.md`](../docs/agents.md) section 6 does not: `plan.sh` lists "infra-engineer (and
    the human)" (line 54) against `infra-engineer`, and `rollback.sh` lists "deploy-engineer (in a
    deployment), incident-responder" (line 57) against `deploy-engineer`, `incident-responder`.
    Owner: `infra-engineer`.

## 11. Gate check (work order line 25)

**"Evaluation data is not generated by the prompt that produces the answer under evaluation": met.**

- No LLM judge was used in any run. All seven evaluation manifests set `limits.modelCallBudget` 0
  and `costBoundUsd` "0.00", and the runner's LIMITS step requires every budget to be 0
  (`experiments/README.md` section 9; gate line 14 for the approved cost bound). G6's method is "deterministic pattern counts over git blobs at the commit; no
  model judging" (`factory-metrics.json`).
- The G1 labels are human labels from Phase 5. The README says to label them without opening the
  system decisions ([`docs/agent-runs/phase-05/gold/README.md`](../docs/agent-runs/phase-05/gold/README.md)).
  The G1 adjudication used an all-abstain fake client, not a model.
- G2, G5 and G7 compare pipeline outputs, counters and test reports.
- G3 and G4, the only groups whose subject is prompt output, were not evaluated (sections 4 and 5).

**"Benchmark questions and relevance labels are versioned": met for what exists. Graded relevance
labels do not exist.**

- Benchmark questions: `modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-questions-v1.json`.
- Expected answers: `modules/rag/src/test/resources/scholarchain/rag/benchmark/benchmark-expected-v1.json`,
  marked `NEEDS_INDEPENDENT_HUMAN_REVIEW`.
- Retrieval smoke cases: `modules/rag/src/main/resources/scholarchain/rag/retrieval-smoke-cases-v1.json`.
- ER gold labels: `docs/agent-runs/phase-05/gold/gold-review-labels.csv`.
- Each is committed and pinned by sha256. The G3 and G4 inventories were checked against the blob at
  HEAD, and the G1 labels' sha256 was checked against the metrics (section 12).
- No graded relevance labels and no per-result relevance judgements exist (section 4, missing data).

**"The report separates measured facts from interpretation": met.** Each group has a Measured part.
Interpretation is in labelled subsections (2.2, 3.2, 6.2, 8.2) or marked "interpretation" inline.
R3, R6, R7 and R8's pattern counts are reported as unconfirmed interpretation, not as metrics
(section 7.2).

**"Negative results remain": met.** Every FAILED run is committed and sealed, and its
`SHA256SUMS` verifies (section 12):

| Run | Outcome | Frozen at | Where |
|---|---|---|---|
| `eval-graph-correctness.20261124T165139Z.b33b85284b5a` | FAILED (GraphAudit crashed on an empty integrity-violations table) | `ed47aea` | `experiments/eval-graph-correctness/runs/` |
| `eval-factory-metrics.20261124T151724Z.72f7b877c4f2` | FAILED (a local path in an excerpt) | `bf2501b` | `experiments/eval-factory-metrics/runs/` |
| `eval-reproducibility.20261124T122548Z.c969f345df61` | FAILED (run ended before the driver finished; WSL killed for low memory) | `d0b570f` | `experiments/eval-reproducibility/runs/` |
| `eval-reproducibility.20261124T155002Z.f1d73ee1ccb9` | FAILED (BUILD: one timing assertion), the G7 record | `cfddac4` | `experiments/eval-reproducibility/runs/` |

Other negative results kept in this report: G5's B1 scale-out and scale-in failures, the 810 orphan
work rows in G2, and the R1 denominator gap in G6.

**Confidence intervals or variability where repeated runs are feasible (work order line 19):**
section 9. **Threats to validity and missing data:** sections 13 and 14.

## 12. Verification replayed for this report

Commands run by documentation-engineer on 2026-11-24 (Git Bash on Windows, Python 3.13 with `-I`),
with the observed result:

| Command (summary) | Result |
|---|---|
| `sha256sum -c --quiet SHA256SUMS` in each of the 8 `raw/` directories in section 1 | all OK (12, 9, 10, 8, 8, 8, 11 and 255 entries) |
| `git log --format=%h -- <run dir>` for each of the 8 runs | `4cbb555`, `ed47aea`, `fc441b4`, `825e7a0`, `bf2501b`, `28a451e`, `d0b570f`, `cfddac4`, as in section 1 |
| `sha256sum docs/agent-runs/phase-05/gold/gold-review-labels.csv` | `13cb9ab2…50bb`, equal to `labelsSha256` |
| `git show HEAD:<path> \| sha256sum` for the three benchmark files and `prompts/answer-synthesis-prompt-v1.txt` | equal to the G3 and G4 inventory sha256 values |
| `sha256sum` of G7 `f1d73ee1ccb9/raw/SHA256SUMS` | `32eaae6c…4153`, equal to `known-graph-source.tsv` |
| R1 `unitLine` regex over `git show 9565ab2:docs/agent-runs/phase-{01,04,05,14}/agent-report.md` | 0 matching lines in each |
| R6 regex on `9565ab2:docs/agent-runs/phase-16/human-gate.md` line 18; R7 regex on lines 45 and 50 | no match (false-negative examples in section 7.2) |
| `awk` over G7 `hadoop-replay.tsv` for compared rows with A1 value 0 | 9 rows, all REDUCE_OUTPUT_RECORDS (lines 5, 11, ..., 53), replay also 0 |
| `ls .claude/agents` for an orchestrator file | none |
| `grep -c EXPERIMENT-REVOKED docs/agent-runs/phase-16/human-gate.md` | 0 |
| `git ls-files -s scripts/*.sh` | mode 100644 |
| Relative link check of this file (every `](...)` target resolved from `reports/`) | 36 links (35 unique), 0 broken |
| Existence check of every backticked repository path in this file against `git ls-files` | 57 paths; all tracked except `modules/core/target/jvm-2.12` and `modules/core/target/jvm-3` (build output directories quoted from the log), `docs/agent-runs/phase-16/review-report.md` (present in the working tree, not yet committed) and `docs/agent-runs/phase-16/agent-report.md` (named as not assembled, section 10) |

Each other figure in this report was read from the cited frozen file and not recomputed.

## 13. Threats to validity

- **G1 sample and label independence.** There are 220 pairs from one stratified sample (seed
  20261107) drawn from the er-v1 run. Eight `unsure` pairs are excluded from every metric. er-v2's
  figures are optimistic, because its given-name guard was derived from these labels (section 2.2).
  The weighted figures depend on the stratum weights of the er-v1 sample.
- **G1 adjudication.** The LLM path was not exercised (all-abstain fake client), so the LLM-band
  pairs stay UNRESOLVED. This lowers coverage and recall under `unresolved-as-not-merged` compared
  with a working adjudicator.
- **G1 tracing.** The tool joins labels to decisions by candidate key and does not re-trace each pair
  to J06 records (`notReproduced.inputs.pairsTraced`).
- **G2 input.** The audit covers one local Spark output from Phase 6, not an EMR run. The EMR Spark
  arms of Experiment A failed (gate line 18; `experiments/phase-15-results.md` section 2). The
  provenance sample is 100 edges of one window (1964-2026).

  > **Correction (2026-11-28, phase 17 stage 3, documentation-engineer).** The sentence "The EMR
  > Spark arms of Experiment A failed" was true when this report was written on 2026-11-24. It is no
  > longer true. Spark attempt four completed on EMR on 2026-11-28: run
  > `exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee` (A4), cluster
  > `j-06793071YRG91EJ0CVGA`, step `s-00372101H7C9BLABPF57`, "COMPLETED, rc=0; step 952 s"
  > ([`experiments/phase-15-results.md`](../experiments/phase-15-results.md) section 2.1;
  > [`derived/.../summary.json`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/summary.json);
  > [`docs/agent-runs/phase-16/human-gate.md`](../docs/agent-runs/phase-16/human-gate.md) lines
  > 149 and 152). The G2 statement itself still holds: G2 audited the Phase 6 local output, not
  > A4. The original sentence is kept above, unchanged.
- **G2 known graphs.** The suites are hand-built fixtures, and their reports come from a G7 build
  that failed on an unrelated test.
- **G5.** There is one run per configuration and A and B are confounded. Costs are estimates.
  Timing resolution and CloudWatch caps are as stated in `experiments/phase-15-results.md`
  section 6. All four source runs are partial.
- **G6.** The counts are regex counts over `docs/agent-runs/**/*.md`, excluding prompts. R3, R6, R7
  and R8 have both false positives and false negatives (section 7.2). R1 excludes four phases from
  its denominator, and it counts `orchestrator`, which has no `.claude/agents/` file, as a unit
  (18/33 with it, 17/32 without it; section 7.1). R1 is a repair-file proxy: a REQUEST_CHANGES
  verdict fixed without a `repair-NN.md` file naming the agent counts as first-pass acceptance. A
  finding written in a form other than the two R4 forms is not counted.
- **G7.** The clone is at `11874a9`, not at the final G2 or G6 commits. The Hadoop replay is compared
  by record counts only, not by record content. Of its 51 equal counts, 9 are REDUCE_OUTPUT_RECORDS
  rows that are 0 in both A1 and the replay, so they cannot detect a difference; 42 are non-trivial
  (section 8.1). No Spark replay was run (decision D4). Deployment is evidenced by Phase 14 and 15
  records, with no new deploy. The build's pass or fail depends on wall-clock assertions under load
  (section 8.2, diagnosis and its residual risk).

## 14. Missing data

- G3: all retrieval results (graph-only, vector-only, fused), relevance labels for real results,
  graded labels, recall at K, precision at K, MRR and nDCG (section 4).
- G4: all answers, claim and evidence validity, accuracy, contradiction rate, abstention quality, a
  human rating rubric, human ratings, and a separate judge prompt (section 5).
- G5: p50, p95 and p99 latency (no request-serving load), recovery time (no failure injection), and
  billed cost (only estimates exist).
- G1: model adjudication quality on the LLM band, and the threshold sensitivity sweep
  (`notReproduced.sensitivity`).
- G2: a cause for the 810 work rows without an authored row in their window.
- G7: the two core test suites in `build.json`, and a passing `sbt clean check` within a G7 run.
- Spark on EMR: no successful EMR Spark run exists (gate line 18). The local Apache Spark 3.5.0
  reproduction directory was removed in a disk cleanup, and the 3.5.6 comparison did not complete
  (gate line 18).

  > **Correction (2026-11-28, phase 17 stage 3, documentation-engineer).** "No successful EMR Spark
  > run exists" was true on 2026-11-24 and is no longer true. Spark attempt four (A4,
  > `exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee`) completed on EMR on 2026-11-28 with
  > rc=0, and all 19 of its import checks passed
  > ([`experiments/phase-15-results.md`](../experiments/phase-15-results.md) section 2.1;
  > [`docs/agent-runs/phase-16/human-gate.md`](../docs/agent-runs/phase-16/human-gate.md) lines
  > 149 and 152). It is one observation (n=1). The G5 rerun that reads A3 and A4 is
  > `eval-perf-elasticity.20261129T005220Z.1131c9b7266a`
  > ([`experiments/eval-perf-elasticity/runs/`](../experiments/eval-perf-elasticity/runs/)). The
  > missing local Apache Spark comparison above is unchanged. The original bullet is kept above,
  > unchanged.
