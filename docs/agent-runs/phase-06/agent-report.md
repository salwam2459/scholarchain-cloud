# Phase 6: agent reports

The final reports of the owning agents in Phase 6, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

The phase ran as planned chunks A, B and C plus the gate fixture tests (the fixture tests are sometimes called chunk D). The EMR dry-run script in chunk C belongs to infra-engineer (`scripts/**`). The Scala 2.12 fixture test project needed a build change by build-engineer before test-engineer could write the suites.

| # | Agent | Work order | Status |
|---|---|---|---|
| 1 | spark-engineer | Chunk A: jobs 1 to 3 | COMPLETE |
| 2 | spark-engineer | Chunk B: jobs 4, 6, 7, 8 | COMPLETE |
| 3 | spark-engineer | Chunk C: jobs 5, 9, 10, 11, run manifest | COMPLETE |
| 4 | infra-engineer | Chunk C: EMR Spark dry-run mode of `scripts/run-bounded-pipeline.sh` | BLOCKED-ON (script execution reserved to deploy-engineer or the human) |
| 5 | build-engineer | Scala 2.12 fixture test project `sparkFixtureTests` | COMPLETE |
| 6 | test-engineer | Gate fixture tests | COMPLETE |

Notes from the orchestrator, outside the verbatim reports:
- Chunk A was interrupted by the end of an earlier session and resumed with a message. Its report covers the whole chunk.
- After delivering its report, the chunk B agent hit a usage-limit error. The report was already complete and nothing was redone.
- The dry-run results of `scripts/run-bounded-pipeline.sh` were not observed in the Phase 6 session. See `test-report.md`.

---

## 1. spark-engineer, chunk A (jobs 1 to 3)

## Phase 6 chunk A (jobs 1-3): report

On your resume message: the session had not actually ended. I continued from the existing state. The uncommitted sources in `modules/spark` were already there and nothing was restarted. Five earlier run attempts under `/home/salwamajeed4/scholarchain-runs/local/spark-a-20261108T224806Z/` died partway because the WSL VM was killed (details under Risks). Their logs are kept as `attempt2-stderr.txt` to `attempt5-stderr.txt` plus `attempt4-mem.log` and `attempt5-mem.log`. The sixth attempt finished, and all the figures below come from it.

All three jobs work. `sbt check` passed on Windows, all 41 Spark module tests passed in WSL, and the real-data run finished with zero integrity violations and zero failed contract checks. No build or core change was needed, so there is nothing BLOCKED-ON. One thing needs your attention: the rule that turns ACCEPTED links into researchers left 11,090 mentions unmerged. It should be ratified by entity-resolution-engineer (Risk 1).

### Inputs used
- **Hadoop run:** `run-v1-77cece8b…5af`, J09 export at `…/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=run-v1-77cece8b…5af`.
- **Why that run:** the ER `invocation.txt` shows the decisions were made from this run's J06 candidates and J01/J02 works. The pipeline also checks it: every export record carries run ID `run:v1:77cece8b…`, the same as the export manifest, and every decision names a mention that exists (0 identity violations). The other Hadoop run (`7db6dae6…`) was not used.
- **ER decisions:** `er-repair-20261108T212608Z/decisions-run`, ER run `run:v1:dd1cd66d…8c`, policy er-v1.
  - Base decisions: 368,495 (ACCEPTED 53,755, REJECTED 142,832, UNRESOLVED 167,470, CONFLICT 4,438).
  - Adjudicated decisions: 500, all UNRESOLVED. Each supersedes the base decision for its pair.
- **Rejected input lines:** 0 across all 9 input tables. All 557 input files are listed with their sizes in `_reports/input-manifest.txt`.

### Windows used
- From the run config file (`spark-a.conf`): 1964-1999, 2000-2009, 2010-2019, 2020-2026 and an all-years window 1964-2026.
- Inclusion rule, the same for every table: publication year y with start ≤ y ≤ end, both ends inclusive. Rows without a year belong to no window; there were 0 such rows here.
- Every output path has `window=YYYY-YYYY` and every row has `windowStartYear` and `windowEndYear`.
- The all-years window overlaps the others, so it counts each record a second time.
- Topics and institutions have no year. They are repeated in every window (rule ALL) and should not be compared across windows.

### Identity rule (job 1), `er-v1+spark-identity-cluster-v1`
1. Clusters are the connected components of the ACCEPTED links. They are computed with distributed min-label propagation, which took 10 iterations here, with a checkpoint every 5 and a limit of 50.
2. A cluster is not merged if any two of its mentions have a non-ACCEPTED decision, or if it carries two different ORCID iDs. This keeps "only ACCEPTED pairs merge" true even after transitive closure.
3. A mention that is not merged becomes its own SINGLETON researcher, with reason codes.
4. The researcher ID is `researcher:v1:orcid:…` only when exactly one ORCID iD is present and no other researcher has it. Otherwise it is `researcher-identity:v1:` built from the core formula, using the smallest member mention ID as the anchor.

| Identity result | Count |
|---|---|
| Mentions | 54,787 |
| Researchers | 48,419 (4,231 merged, 44,188 singleton) |
| Researchers with an ORCID-based ID | 6,593 |
| Researchers marked `ORCID_SHARED_ACROSS_RESEARCHERS` | 6,375 |
| Clusters with more than one mention | 5,246 |
| Clusters not merged because of a contradiction | 1,015 (11,090 mentions) |
| Largest researcher | 28 mentions |

### Row counts per window

| Table | 1964-1999 | 2000-2009 | 2010-2019 | 2020-2026 | 1964-2026 |
|---|---|---|---|---|---|
| researchers | 8,488 | 9,390 | 12,894 | 17,713 | 47,650 |
| works (all sources) | 4,044 | 3,437 | 3,808 | 4,039 | 15,328 |
| authored | 9,571 | 10,356 | 14,065 | 19,399 | 53,391 |
| preserved-mentions | 7,607 | 8,375 | 11,610 | 16,596 | 44,188 |
| venues | 18 | 18 | 19 | 16 | 49 |
| topics / institutions | 160 / 405 | same | same | same | same |
| coauthor-edges | 11,154 | 16,514 | 28,427 | 50,791 | 106,657 |
| coauthor-edge-support | 11,628 | 16,891 | 29,034 | 51,547 | 109,100 |
| researcher-collaboration-stats | 8,488 | 9,390 | 12,894 | 17,713 | 47,650 |
| dropped-self-pairs | 0 | 0 | 0 | 3 | 3 |

- Largest jointPublicationCount per window: 5, 4, 5, 5, 6.
- Pair candidates: 109,129 read. 218,252 researcher-pair rows across windows. 6 self-pair rows dropped. 52 duplicate pairs within the same work collapsed.
- In 1964-2026, 47,650 of the 48,419 researchers appear. The other 769 have mentions only on OpenAlex or Crossref works, which have no AUTHORED edges.

### Integrity violations
- `integrity-violations` is empty for every check: authored, work-venue, pairs, and the W_r = T_r check.
- Identity violations: 0.
- Post-write dangling edge checks: all 0.
- Every written row was checked against its core contract, with 0 invalid:
  - 213,543 coauthor edges as `CoauthorEdge`
  - 96,135 researchers as `CanonicalResearcher`
  - 106,782 authored rows as `AuthorshipRecord`
- The known-graph tests show that planted violations are emitted and counted, not silently dropped.

### Distributions (min / median / p95 / max, percentile_approx with accuracy 10000)

| Window | P_r | C_r | M_r |
|---|---|---|---|
| 1964-1999 | 1 / 1 / 2 / 17 | 0 / 2 / 7 / 53 | 0 / 2 / 7 / 32 |
| 2000-2009 | 1 / 1 / 2 / 9 | 0 / 3 / 8 / 39 | 0 / 3 / 8 / 32 |
| 2010-2019 | 1 / 1 / 2 / 12 | 0 / 3 / 11 / 53 | 0 / 3 / 10 / 30 |
| 2020-2026 | 1 / 1 / 2 / 21 | 0 / 5 / 12 / 97 | 0 / 5 / 10 / 36 |
| 1964-2026 | 1 / 1 / 2 / 28 | 0 / 4 / 11 / 113 | 0 / 3 / 9 / 36 |

T_r, A_r and W_r are in `summary.json`. W_r equals T_r in every window, as expected, since each joint work has weight 1.

### Partitions and shuffle boundaries
- Input partitions: one per gzip file (author-paper 8, pair-candidates 8, decisions 3, the others 1 or 2). Shuffle partitions 8, output partitions 4, adaptive execution on.
- Each table is written as up to 4 files per window, Parquet partitioned by `window`.
- Shuffle boundaries:
  - **Identity:** decision ranking by pair; two mention-existence joins; per iteration of the clustering, one join, one minimum and one change count; contradiction joins by mention and label; aggregations by cluster key and by ORCID iD.
  - **Job 1:** author-paper joins by mentionId, researcherId and workId; distinct researchers and venues per window.
  - **Job 2:** joins by mentionA, mentionB and workId; the per-work duplicate drop; the group-by on (window, A, B); the ranking for representative works; joining the support table back to the edges.
  - **Job 3:** distinct (researcher, work); team size by work; aggregation by researcher; ranking of the M_r works; aggregation of edge endpoints.
  - **Output:** one repartition by (window, keys) per table.
  - Assigning windows uses a broadcast join and adds no shuffle.
- Shuffle bytes written per job: identity 618 MB, job 1 30 MB, job 2 140 MB, job 3 72 MB, output 315 MB. Per-group stage, task and record counts are in the summary.
- Intermediates that are read more than once are checkpointed. This keeps query plans small: without it, an earlier test run ran out of memory building plan strings. The plan files are in `_reports/plans/*.txt`; tables written from a checkpoint show 0 exchanges because the checkpoint replaces the earlier plan.
- Nothing is collected to the driver except counts, per-window aggregates and per-partition check totals.

### Rerun
1. `bash scripts/wsl-sync.sh` from the Windows checkout.
2. In WSL:
   ```
   cd /home/salwamajeed4/scholarchain-runs/local/spark-a-20261108T224806Z
   CODE_VERSION=git-6d7ba58ded48-dirty REUSE_CLASSPATH=1 bash run.sh $(od -An -tx1 -N16 /dev/urandom | tr -d ' \n')
   ```
   Drop `REUSE_CLASSPATH=1` to re-export the classpath with sbt.
3. The run writes to a new `run_id` directory. An existing output is never overwritten.

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 6 chunk A of 3: jobs 1 (canonical researcher and authorship tables), 2 (temporal weighted coauthorship graph), 3 (P_r, C_r, T_r, A_r, M_r, W_r and the M_r work IDs per researcher and window)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\SparkJobSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\Windows.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\RunContext.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\ContractChecks.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\StageMetrics.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\graph\ConnectedLabels.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\identity\IdentityResolution.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\io\Inputs.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\io\Outputs.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CanonicalAuthorshipJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CoauthorGraphJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationStatsJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationPipeline.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\Reports.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\resources\config\spark-test-v1.conf
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\{SparkTestSupport,KnownGraph,KnownGraphSpec,IdentityResolutionSpec,IdentityRulesSpec,ConnectedLabelsSpec,PipelineSpec,SparkJobSettingsSpec}.scala
  Outside the repository: /home/salwamajeed4/scholarchain-runs/local/spark-a-20261108T224806Z/{spark-a.conf,run.sh,classpath.txt,nonce.txt,mem.log,run-stdout.txt,run-stderr.txt,attempt*-stderr.txt,attempt*-mem.log,output/,checkpoints/}
FILES MODIFIED: none (no build, core, script or constitution file was touched; changes are uncommitted)
COMMANDS RUN:
  sbt -batch sparkAnalytics/compile, sparkAnalytics/scalafmtAll, sparkAnalytics/Test/compile, sparkAnalytics/test (Windows)
  bash scripts/wsl-sync.sh (several times, rc=0)
  WSL: sbt -batch "sparkAnalytics/testOnly <suites>" in two groups; earlier full sbt sparkAnalytics/test attempts were killed when the WSL VM died
  WSL: bash run.sh <nonce> (attempts 1-5 killed by VM deaths; attempt 6 succeeded)
  sbt -batch check (Windows, after the last source change)
TEST RESULTS:
  Windows sbt check: rc=0, "all check steps passed; updated .claude/.last-test-run"; 1,489 tests reported (1,436 succeeded, 0 failed, 53 canceled; 28 of the cancels are Spark-runtime tests in sparkAnalytics)
  WSL module tests: group 1 (PipelineSpec, ConnectedLabelsSpec, SparkJobSettingsSpec, IdentityRulesSpec) 23/23 passed; group 2 (KnownGraphSpec, IdentityResolutionSpec) 18/18 passed; 41 of 41 total
VALIDATION RESULTS:
  Local run: run:v1:ae7c82f8ffcfbe9124e43c2633a0f0b1aff97184d77ed27cd834220b2dad9ca6
  Output: /home/salwamajeed4/scholarchain-runs/local/spark-a-20261108T224806Z/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-ae7c82f8ffcfbe9124e43c2633a0f0b1aff97184d77ed27cd834220b2dad9ca6/ (141 MB; 12 tables plus _reports/{summary.json,run-manifest.json,input-manifest.txt,settings.txt,plans/,identity-violations/,input-rejects/})
  0 input rejects, 0 integrity violations, 0 identity violations, 0 dangling edges, 0 invalid rows against the core contracts
ASSUMPTIONS:
  1. Turning ACCEPTED links into clusters is done by the rule spark-identity-cluster-v1 described above, which applies the scope decision literally. The rule and its anchor choice live in Spark code.
  2. AUTHORED edges come only from the Hadoop author-paper table (dblp works). OpenAlex and Crossref works are Work nodes without authorship, because no work-level link was ACCEPTED and attributing them would count the same paper twice.
  3. Team size k(w) counts distinct resolved researchers per work. A singleton keeps confidence 1.0 (no merge is claimed). M_r work lists are capped by configuration (10 here, ascending), with the full count kept in maximumCoauthorsWorkCount.
  4. The core graph config group requires the bridge keys, so the run config gives placeholder values (cross-community-degree, 100, 1). Jobs 1-3 do not read them.
  5. Identity-level diagnostics (identity violations, input rejects) have no year and are written under _reports/ rather than into windowed tables. Both were empty in this run.
RISKS:
  1. 1,015 accepted clusters (11,090 mentions) were not merged because they contain a REJECTED, UNRESOLVED or CONFLICT pair, or two ORCID iDs. As a result 6,375 researchers share an ORCID iD and fall back to identity-based IDs. This makes the graph more split than an ORCID-aware rule would. It is an identity-policy question for entity-resolution-engineer to ratify or replace.
  2. The probabilistic false merges in Phase 5 (precision 71.8%) carry into this graph.
  3. Host memory: the WSL VM was killed by Windows six times (memory logs show the VM near 4.9 GB including page cache). The full module suite therefore ran as two groups, and the real run needed a 1 GB heap, serial GC, local[2] and checkpoint cleanup. These are JVM and run settings in run.sh only, not code changes.
  4. Plan exchange counts in the summary are taken before the output repartition, so checkpointed tables show 0 exchanges.
MANUAL ACTION REQUIRED: None needed for chunk A. Optionally, give WSL more headroom on the host before running chunks B and C.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none (no build.sbt, Versions.scala or core change was needed)
NEXT GATE: code-reviewer review of modules/spark/**; entity-resolution-engineer decision on the cluster rule (Risk 1); then chunk B (jobs 4, 6, 7, 8), which can reuse ConnectedLabels and the windowed coauthor-edges and researchers tables
```

---

## 2. spark-engineer, chunk B (jobs 4, 6, 7, 8)

## Phase 6 chunk B (jobs 4, 6, 7, 8): report

Jobs 4, 6, 7 and 8 are built and wired into `CollaborationPipeline`. All module tests pass in WSL (66 of 66). `sbt check` passed on Windows after the last source change; there the 51 Spark runtime tests cancel with the usual message and the 15 pure Spark tests pass. The real bounded run in WSL finished with rc=0 and no integrity violations. No new dependency was needed and no core contract changed: the existing core `graph.bridge.*` keys fit, and the new parameters are Spark-only keys under `scholarchain.spark.*`.

### What was built (all under `modules/spark`, uncommitted)
- **Job 4, components** (`jobs/ComponentsJob.scala`). I extended `graph/ConnectedLabels.scala` with `computeByWindow`, so all windows run in one bounded, checkpointed loop. Identity keeps the old `compute` API and its tests still pass. Iterations are counted exactly per window.
  - Outputs: `researcher-components` and `components`.
  - `componentId = component:<window>:<smallest member researcherId>`. Researchers without coauthors are singleton components.
- **Job 6, communities** (`graph/LabelPropagation.scala`, `jobs/CommunitiesJob.scala`). The method is `spark-weighted-lpa-v1+connected-refinement-v1`:
  - Weighted label propagation on Spark SQL only (no GraphX), with edge weight = `jointPublicationCount`.
  - Each pass, an unstable vertex updates with the configured probability. The choice uses a seeded `xxhash64`, so results are deterministic and the two-cycle oscillation of fully synchronous propagation is avoided.
  - Ties go to the smallest seeded hash, then the smallest label. A window stops when every vertex holds a maximum-score label.
  - A refinement step then makes each community a connected component of the same-label subgraph. This matters in practice: the run shows 20 labels in 1964-2026 that were split this way.
  - Outputs: `researcher-communities`, `communities` (size, component, internal and cross-community edge counts) and `cross-community-edges`.
  - If a window does not converge within the bound, it is reported with its unstable vertex count rather than failing the run.
- **Job 7, bridges** (`jobs/BridgeJob.scala`). Output table `researcher-bridge-metrics`. All measures are exact and unweighted, each in its own column:
  - `degree`, checked against job 3 `distinctCoauthorCount`.
  - `crossCommunityDegree`.
  - `participationCoefficient` = 1 − Σ_s (k_is/k_i)², null when k_i = 0.
  - `distinctCommunitiesConnected` = number of distinct communities among the researcher and its coauthors.
  - `graph.bridge.measure` must equal `cross-community-degree+participation-coefficient`. `sample-size` and `seed` are recorded but marked unused, since nothing is sampled.
- **Job 8, k-core** (`graph/Coreness.scala`, `jobs/CorenessJob.scala`). Exact h-index iteration that fails loudly if it does not converge. Output `researcher-coreness`; isolated researchers get 0.
- **New config keys**, all required, with no defaults in code: `scholarchain.spark.components.max-iterations`, `communities.max-iterations`, `communities.seed`, `communities.update-probability` (must be in (0, 1]), `kcore.max-iterations`. The existing `checkpoint-interval` is reused.
- **Pipeline and summary**:
  - `Stage` is renamed to `spark.collaboration-pipeline`.
  - Every new table is written under `window=YYYY-YYYY`, and every row carries window start and end, `methodVersion` and provenance.
  - The new integrity codes go to `integrity-violations`: `COMPONENT_EDGE_SPLIT`, `COMPONENT_VERTEX_NOT_RESEARCHER`, `COMMUNITY_SPANS_COMPONENTS`, `BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS`, `CORENESS_EXCEEDS_DEGREE`, `CORENESS_VERTEX_NOT_RESEARCHER`.
  - New post-write checks: missing rows, extra rows and duplicates for every per-researcher graph table, plus cross-edge and community-to-component references.
  - `summary.json` has a new `graphAnalytics` section: results per window, parameters, definitions and limitations.
  - Shuffle boundaries are documented per job, and stage metrics are kept per job group.

### Real run (WSL, local[2], 1 GB heap, serial GC)
- **Run directory:** `/home/salwamajeed4/scholarchain-runs/local/spark-b-20261109T001026Z/`
- **Output:** `.../output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-f2c72c9cf63cc700374662a69aad2e710c833bee84507c66566c8376a5cf80d0/`
- **Inputs:** same as chunk A (same input digest `sha256:230a1c90…061f`). The jobs 1-3 edge counts per window are identical to chunk A.
- **Duration and memory:** about 9.5 minutes; the VM peaked at 2.37 GB used and did not crash.
- **Parameters:** seed 1, update probability 0.5, checkpoint interval 5. Iteration caps: components and refinement 100, communities 60, k-core 100.

| window | researchers | components | largest fraction | singletons | communities (singletons) | community size min/med/p95/max | cross edges |
|---|---|---|---|---|---|---|---|
| 1964-1999 | 8488 | 3274 | 0.00636 (54) | 1137 | 3438 (1137) | 1/2/6/33 | 487 |
| 2000-2009 | 9390 | 2673 | 0.00884 (83) | 457 | 2923 (457) | 1/3/7/33 | 861 |
| 2010-2019 | 12894 | 2840 | 0.00900 (116) | 225 | 3258 (225) | 1/3/8/33 | 1852 |
| 2020-2026 | 17713 | 2687 | 0.02529 (448) | 126 | 3542 (126) | 1/4/10/47 | 4938 |
| 1964-2026 | 47650 | 10838 | 0.01087 (518) | 1940 | 12832 (1940) | 1/3/9/46 | 9302 |

Distributions as min/median/p95/max. Participation coefficient is over researchers with at least one coauthor; it is null for exactly the singleton researchers.

| window | coreness | cross-community degree | participation coefficient | distinct communities connected |
|---|---|---|---|---|
| 1964-1999 | 0/2/7/32 | 0/0/1/21 | 0/0/0.444/0.876 | 1/1/2/9 |
| 2000-2009 | 0/3/8/32 | 0/0/1/19 | 0/0/0.46/0.785 | 1/1/2/7 |
| 2010-2019 | 0/3/10/30 | 0/0/1/26 | 0/0/0.444/0.805 | 1/1/2/6 |
| 2020-2026 | 0/5/10/36 | 0/0/2/67 | 0/0/0.5/0.900 | 1/1/3/16 |
| 1964-2026 | 0/3/9/36 | 0/0/2/84 | 0/0/0.5/0.913 | 1/1/2/21 |

**Iterations to convergence** (1964-1999 / 2000-2009 / 2010-2019 / 2020-2026 / 1964-2026):
- Components: 6 / 10 / 6 / 13 / 14
- Label propagation: 15 / 20 / 18 / 16 / 21, all converged with 0 unstable vertices
- Refinement: 4 / 4 / 5 / 4 / 5
- Coreness: 2 / 3 / 3 / 3 / 3

**Integrity:**
- The `integrity-violations` table is empty and identity violations are 0.
- Every post-write check is 0, including all coverage and duplicate checks on the four per-researcher tables.
- Contract checks found 0 invalid rows (213,543 edges, 96,135 researchers, 106,782 authored rows) and there were 0 input rejects.

**Partitions:** 8 shuffle partitions and 4 output partitions; every new table has 4 files per window. The physical plans have 0 exchanges for the checkpointed tables and 8 for `communities`.

**Shuffle per new job** (from `stageMetrics`):

| job | jobs/stages/tasks | shuffle read | shuffle write |
|---|---|---|---|
| j4-components | 94/94/642 | 1,395,640,418 B | 1,395,640,418 B |
| j6-communities | 189/189/1197 | 3,086,869,384 B | 3,041,982,832 B |
| j7-bridges | 9/9/28 | 165,833,435 B | 165,833,435 B |
| j8-kcore | 26/26/163 | 200,855,830 B | 200,855,830 B |

**Rerun steps:**
1. `bash scripts/wsl-sync.sh` from Git Bash.
2. In WSL: `CODE_VERSION=6d7ba58ded48a7c41828de39984f231075f08542-dirty bash /home/salwamajeed4/scholarchain-runs/local/spark-b-20261109T001026Z/run.sh <new 32-hex nonce>`
3. The same nonce plus the same output root is refused (`output exists`). The run ID is derived from the fingerprint plus the nonce, and the original nonce is in `nonce.txt`.

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 6 chunk B of 3: jobs 4 (components), 6 (communities), 7 (bridges), 8 (k-core)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\graph\LabelPropagation.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\graph\Coreness.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\ComponentsJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CommunitiesJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\BridgeJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CorenessJob.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\GraphFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\ComponentsSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CommunitiesSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\CorenessSpec.scala
FILES MODIFIED (chunk A files, all still untracked):
  modules/spark/src/main/scala/scholarchain/spark/{SparkJobSettings.scala, RunContext.scala, graph/ConnectedLabels.scala, jobs/CollaborationPipeline.scala, jobs/Reports.scala}
  modules/spark/src/test/scala/scholarchain/spark/{SparkTestSupport.scala, SparkJobSettingsSpec.scala, PipelineSpec.scala}
  modules/spark/src/test/resources/config/spark-test-v1.conf
COMMANDS RUN:
  sbt -batch sparkAnalytics/scalafmtAll sparkAnalytics/Test/compile (Windows): success
  bash scripts/wsl-sync.sh: rc=0
  WSL, 1 GB heap, serial GC, split groups: sbt sparkAnalytics/testOnly with
    {ComponentsSpec, CorenessSpec, ConnectedLabelsSpec, SparkJobSettingsSpec} -> 27 passed
    {CommunitiesSpec} -> 8 passed
    {PipelineSpec} -> 6 passed
    {KnownGraphSpec, IdentityResolutionSpec, IdentityRulesSpec} -> 25 passed
  WSL real run: run.sh -> rc=0, "spark collaboration run complete: .../run_id=run-v1-f2c72c9c…80d0"
  sbt -batch check (Windows, after the last source change): "all check steps passed; updated .claude/.last-test-run"
    (1514 tests reported: 1438 succeeded, 0 failed, 76 canceled; Spark: 15 succeeded, 51 canceled on Windows)
TEST RESULTS:
  Spark module in WSL: 66/66 passed. Known-graph tests cover:
  - components: multiple components, singletons, window independence, exact per-window iterations, stray endpoints reported
  - communities: two weighted 4-cliques plus a bridge give exactly the two cliques; single-edge tie; triangle tie case where x joins exactly one side; same seed gives the identical assignment; seeds 1-8 produce both tie outcomes; fully synchronous updates (p=1) oscillate and are reported as not converged
  - bridges, by hand: participation coefficient 0.375, 0, null, 0.5 and 4/9; cross-community degree; distinct communities connected
  - k-core: path 1; triangle plus pendant 2/2/2/1; K5 4; two K4 plus a bridge 3; star 1; isolated 0; h-index expression; non-convergence is an error
  - settings validation and pipeline end to end
VALIDATION RESULTS: real run integrity violations 0, identity violations 0, every post-write and coverage check 0, contract-check invalid rows 0, label propagation converged in all 5 windows; per-window figures above
ASSUMPTIONS: the vertex set of each window is that window's `researchers` table, so researchers without coauthors are included as singletons; graph measures ignore edge weights except label-propagation votes; community and component IDs are named after their smallest member and are not matched across windows (temporal comparison is job 9, chunk C)
RISKS:
  - Label propagation convergence is probabilistic, not guaranteed; non-convergence is reported rather than raised.
  - Label propagation shuffles about 3 GB on this 107k-edge graph, because every pass reprocesses all windows; dropping converged windows from the loop would cut this, and it is not done.
  - Coreness maxima of 30-36 come from large single-paper teams; this limitation is stated in the summary.
  - The bounded sample is very fragmented (largest component at most 2.5% of researchers).
  - 1.2 GB of checkpoint residue is left in the run directory (outside the repo, not deleted).
  - The stage rename changes the run fingerprint compared with chunk A, on purpose.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of modules/spark (chunks A and B), then chunk C (jobs 5, 9, 10, 11)
```

---

## 3. spark-engineer, chunk C (jobs 5, 9, 10, 11)

Phase 6 chunk C is done. Jobs 5, 9, 10 and 11 are built and wired into `CollaborationPipeline`. `sbt check` passes on Windows, all 91 Spark tests pass in WSL, and one full local run of all eleven jobs on the real inputs finished with exit code 0. It took three attempts. The first two failed and are described under the run below. No core or build change was needed, and nothing is committed.

**Stray processes (asked first):** none. At the start there was no java or sbt process in WSL (5.2 GB available). At the end there were 0 again.

## What was built (all in `modules/spark`)
- **Job 5, paths** (`jobs/PathsJob.scala`, `graph/BoundedBfs.scala`)
  - A distributed BFS answers every benchmark pair in every window in one loop. The depth bound is `paths.max-depth`.
  - Each query gets one of four statuses: FOUND, UNREACHABLE (the endpoints are in different job 4 components), DEPTH_BOUND_REACHED (same component, but the path is longer than the bound) or ENDPOINT_NOT_IN_WINDOW.
  - Ties go to the lexicographically smallest shortest path. The number of shortest paths is also recorded, summed exactly and capped at 2^50.
  - `path-evidence` has one row per hop: edge ID, joint publication count, first and last year, representative work IDs, and a pointer to the full support table.
  - Path-length estimate: per component of 2 or more researchers, BFS from a seeded sample of sources (smallest SHA-256 of `seed:window:researcherId`). It gives the mean path length (unbiased), the effective diameter at quantile q, and the largest distance observed, plus `exact` and `reachedDepthBound` flags.
  - Benchmark pairs come from an input file (`--path-benchmarks`, JSON lines). The file is validated, capped by `paths.max-benchmark-pairs`, and fails loudly rather than being truncated.
  - Nothing is collected to the driver except counts.
- **Job 9, temporal** (`jobs/TemporalJob.scala`)
  - Compares the configured window pairs (`temporal.comparisons`). Settings reject pairs that overlap or are reversed, so the all-years window is never compared.
  - For each metric it writes the from value, the to value and the delta: publication count, distinct coauthors, average and maximum coauthors per paper, component size, community size, and the three bridge measures.
  - Membership change uses one documented rule: Jaccard overlap of the researcher's component or community, counting only researchers present in both windows. IDs are never matched across windows.
  - The table is partitioned by the later window. Limitations are written into the summary.
- **Job 10, summaries** (`jobs/SemanticSummaryJob.scala`)
  - Built only from the tables already written. Kinds: RESEARCHER_PROFILE, COMMUNITY, COLLABORATION_PATH, WORK.
  - Every fact carries evidence pointers (table, window, key, column, value). Titles, display names and venue names are flagged `untrustedText`. There are no prompts.
  - A check after writing confirms that every pointer resolves to that exact value and every fact matches its first pointer.
  - No TOPIC summaries: the inputs do not link topics to works or researchers, so any topic statement would be invented.
- **Job 11, export** (`jobs/ExportJob.scala`)
  - Each table is described by key columns, rows per window, a duplicate-key count, its schema, a SHA-256 for every file (hashed on the executors) and a table checksum.
  - Four load manifests are written as local JSON files: neptune (node and edge mappings), dynamodb (suggested item keys), s3-vectors and s3. No AWS calls.
- **Run manifest:** `_reports/reproduction-manifest.json` holds the arguments, the config file hash, the config digest, every setting, every input file with its SHA-256, the benchmark file hash, windows, comparisons, upstream run IDs, Spark settings and the outputs. The input digest now includes those file SHA-256 values.
- **New config keys** under `scholarchain.spark`: `paths.{max-depth, max-benchmark-pairs}`, `paths.estimate.{sample-size, seed, max-depth, effective-diameter-quantile}`, `temporal.comparisons`, `semantic.{max-coauthors-per-profile, max-members-per-community, min-community-size, max-work-summaries}`.

## Path tests (`PathsSpec`, 11 tests)
- A diamond graph gives `[p1,p2,p4]` with 2 shortest paths; reversed it gives `[p4,p2,p1]`.
- A path of exactly the bound (4 hops) is FOUND; 5 hops is DEPTH_BOUND_REACHED.
- Pairs in different components are UNREACHABLE; an absent endpoint is ENDPOINT_NOT_IN_WINDOW; windows are independent.
- Hop rows carry the right edge IDs, weights (3 and 2) and works.
- Estimates match known answers: a 6-cycle from one source gives 1.8 with effective diameter 3; P4 gives 20/12 and the 4-node star gives 1.5, both exact; P6 against a bound of 3 is flagged. The sampled source matches the documented SHA-256 rule for 5 seeds.
- A 36-hop chain with no reliable checkpoint inside the loop stays bounded.
- Benchmark-file rejection cases are covered.

`TemporalSpec`, `SparkJobSettingsSpec` and `PipelineSpec` cover the rest:
- Temporal deltas and Jaccard values on a two-window fixture: 2/3, 1/3 and 1, with nulls where a side is missing.
- Summary values equal the stats table. A test that changes a fact value reports one mismatch per profile; changing the pointer value as well reports one unresolved pointer per profile.
- Manifest row counts, checksums and per-file SHA-256 match the written tables. The reproduction manifest's input hashes match the files. The tables are identical across two nonces.

## The real run
**Run ID** `run:v1:be631441f80783ab74dee398fd111ee712cb7e64d7b9762dd81758852a1843ad`

**Output** `/home/salwamajeed4/scholarchain-runs/local/spark-c-20261109T024139Z/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-be631441…43ad/`

Same inputs as chunk B. Run settings: `local[2]`, `-Xmx1g`, about 12 minutes, at least 591 MB of free memory, 0 ERROR lines in the log.

**Earlier attempts in the same directory**
- **Attempt 1:** the driver ran out of heap rendering a query plan. The BFS loop state referenced the previous state twice per pass, so the plan grew exponentially. Fix: every pass is now local-checkpointed, with a reliable checkpoint every `checkpoint-interval` passes.
- **Attempt 2:** the out-of-memory error was in the summary verifier, which cached the exploded facts. It now runs without a cache. I also removed explicit block release from the BFS (Spark's ContextCleaner frees old states instead), because my release had caused benign block-not-found errors in stages Spark had already abandoned.
- Their logs are kept as `attempt1-*` and `attempt2-*`. The attempt 2 partial output was moved, not deleted, to `attempt2-partial/`. The checkpoint folders of all three attempts in this directory are removed (0.6 GB from the earlier attempts, then 2.2 GB from the final run).

**Benchmark outcomes** (8 pairs from `benchmarks.jsonl`, max-depth 8). I chose them from the chunk B tables with a throwaway rule kept outside the repo in `benchmark-selector/`.

| Window | Result |
|---|---|
| 1964-1999 | all 8 ENDPOINT_NOT_IN_WINDOW |
| 2000-2009 | all 8 ENDPOINT_NOT_IN_WINDOW |
| 2010-2019 | FOUND 2 (distance 1; distance 2 with 2 shortest paths), UNREACHABLE 2, ENDPOINT_NOT_IN_WINDOW 4 |
| 2020-2026 | FOUND 3 (distances 1, 2, 5), DEPTH_BOUND_REACHED 2, UNREACHABLE 1, ENDPOINT_NOT_IN_WINDOW 2 |
| 1964-2026 | FOUND 4, DEPTH_BOUND_REACHED 2, UNREACHABLE 2 |

All 4 statuses occur on real data. The two decade windows exercise only one status, because every selected endpoint is a later researcher.

**Path-length estimate** (sample 16, seed 1, estimate max-depth 40, q = 0.9). No component reached the depth bound.

| Window | Components | Exact | Largest component |
|---|---|---|---|
| 1964-1999 | 2137 | 2112 | size 54: mean 1.487, effective diameter 2, max 2 |
| 2000-2009 | 2216 | 2183 | size 83: mean 2.821, effective diameter 4, max 6 |
| 2010-2019 | 2615 | 2549 | size 116: mean 2.259, effective diameter 3, max 5 |
| 2020-2026 | 2561 | 2436 | size 448: mean 6.205, effective diameter 11, max 13 |
| 1964-2026 | 8898 | 8649 | size 518: mean 6.376, effective diameter 11, max 14 |

**Temporal comparisons**

| Comparison | Both / from only / to only | Mean component Jaccard | Mean community Jaccard | Mean change in distinct coauthors |
|---|---|---|---|---|
| 1964-1999 > 2000-2009 | 167 / 8321 / 9223 | 0.888 | 0.905 | +0.15 |
| 2000-2009 > 2010-2019 | 263 / 9127 / 12631 | 0.860 | 0.890 | +0.81 |
| 2010-2019 > 2020-2026 | 378 / 12516 / 17335 | 0.739 | 0.807 | +1.90 |

1964-2026 is not compared.

**Summaries:** 112,007 records:
- researcher profiles: 8,488 / 9,390 / 12,894 / 17,713 / 47,650 across the five windows (1964-1999 through 1964-2026)
- communities: 13,807
- paths: 40
- works: 25

Verification checked 2,575,889 facts and pointers: 0 unresolved, 0 mismatches, 0 facts without evidence.

**New tables** (Parquet, `window=` partitions):

| Table | Rows | Files |
|---|---|---|
| `path-queries` | 40 | 17 |
| `path-evidence` | 21 | 11 |
| `path-length-estimates` | 18,427 | 20 |
| `researcher-temporal-changes` | 69,961 | 12 |
| `semantic-summaries` | 112,007 (119 MB) | 20 |

All 24 tables have 0 duplicate keys. `integrity-violations` has 0 rows.

**Manifests** in `_reports/load-manifests/`:
- `neptune.json`: 5 node tables, 3 edge mappings, 5 property tables
- `dynamodb.json`: 11 tables
- `s3-vectors.json`: 1 table
- `s3.json`: 24 tables

I re-hashed all 423 data files independently in Python: 0 mismatches. The input digest recomputes.

**Run manifest**
- `run-manifest.json` (core contract): fingerprint `sha256:637f7b55…`, input digest `sha256:f37f1022…` (557 input files), config digest `sha256:ef22cb88…`.
- `reproduction-manifest.json`: config file hash `sha256:47a84d71…`, benchmark file hash `sha256:03315bf2…`.

**Integrity:** 0 violations, 0 identity violations, all 27 post-write dangling checks at 0, contract checks invalid 0.

**Shuffle metrics for the new jobs** (`summary.json` → `stageMetrics`):

| Job | Jobs | Stages | Tasks | Shuffle read | Shuffle write |
|---|---|---|---|---|---|
| j5 paths | 372 | 371 | 2047 | 2.84 GB (28.3M records) | 2.89 GB |
| j9 temporal | 44 | — | 97 | 325 MB | 128 MB |
| j10 summaries | 31 | — | 159 | 757 MB | 757 MB |
| j11 export | 93 | — | 130 | 114 MB | 114 MB |

BFS passes: 8 for the queries, 18 for the estimate.

**Stage DAG / plans:** `_reports/plans/<table>.txt`. The new tables are checkpointed, so their plans show a scan of the checkpoint only. The per-job shuffle boundaries are in `summary.json` → `shuffleBoundaries`, the per-group DAG counts in `stageMetrics`. The Spark UI was disabled.

**To rerun:** in WSL, `cd /home/salwamajeed4/scholarchain-runs/local/spark-c-20261109T024139Z && CODE_VERSION=6d7ba58ded48a7c41828de39984f231075f08542-dirty bash run.sh <new 32-hex nonce>`, after `bash scripts/wsl-sync.sh`. The mirror's spark module was synced after the last source change; re-run the sync if anything changes, because `run.sh` takes its classpath from the mirror.

## What the EMR dry-run script needs (for infra-engineer)
- **Assembly:** `sbt sparkAnalytics/assembly` produces `modules/spark/target/scala-2.12/scholarchain-spark-analytics-0.1.0.jar` (Scala 2.12.18, Spark 3.5.6 provided, Typesafe Config shaded).
- **Main class:** `scholarchain.spark.jobs.CollaborationPipeline`
- **Arguments** (all required except `--master`): `--config <local file on the driver>`, `--hadoop-export <J09 run_id dir>`, `--er-decisions <ER decisions-run dir>`, `--output-root`, `--checkpoint-dir`, `--path-benchmarks <file>`, `--nonce <32 hex>`, `--code-version`, `--snapshot`. Do not pass `--master` on EMR.
- **Config file:** read with `java.io.File`, so in cluster deploy mode ship it with `--files` and pass its bare name. Every key under `scholarchain.graph` (windows, coauthor-policy-version, bridge.*) and every `scholarchain.spark.*` key listed in `SparkJobSettings.requiredKeys` must be set. Use `checkpoint-interval = 1` on clusters where executors can be lost, because local checkpoints cannot be recomputed.
- **Input and output layout:**
  - Inputs: `<export>/_reports/export-manifest.json`, `<export>/export/{works,author-mentions,author-paper,pair-candidates,venues,topics,institutions}/`, `<er>/_reports/summary.json`, `<er>/decisions/kind=mention/`, and optionally `<er>/adjudicated-decisions/kind=mention/`.
  - Output: `<output-root>/spark-collaboration/snapshot=<s>/run_id=<run>/<table>/window=YYYY-YYYY/` plus `_reports/`. The run refuses to overwrite an existing output.
- **Resource bounds (local reference):** one driver at 1 GB heap with 2 cores, shuffle-partitions 8, output-partitions 4, about 12 minutes, about 3 GB of checkpoint files at peak (2.2 GB measured for this run). The cap comes from config.

## Not blocked, but worth a decision before Phase 7
- The load manifest (`spark-load-manifest-v1`) and the reproduction manifest are JSON files owned by Spark, not core contracts. If the Scala 3 loaders must read them as typed records, domain-engineer should add a core contract. The shape: `schemaVersion`, `target`, `runId`, `snapshot`, `windows`, then per table `{table, path, partitionColumn, keyColumns, uniqueKey, rows, rowsByWindow, duplicateKeys, columns[{name,type}], files[{path,bytes,sha256}], checksum}` plus target fields (nodeType, idColumn, edgeType, fromColumn, toColumn, partitionKeyColumn, sortKeyColumn, vectorKeyColumn, …).
- The Neptune manifest does not precompute GraphEdge IDs; it names the columns needed to derive them with core `GraphEdgeId.of`.

```text
STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 6 chunk C of 3: jobs 5, 9, 10, 11 plus run manifest, counts, invariants, checkpointing
FILES CREATED: modules/spark/src/main/scala/scholarchain/spark/graph/BoundedBfs.scala; modules/spark/src/main/scala/scholarchain/spark/jobs/{PathsJob,TemporalJob,SemanticSummaryJob,ExportJob}.scala; modules/spark/src/test/scala/scholarchain/spark/{PathsSpec,TemporalSpec}.scala
FILES MODIFIED: modules/spark/src/main/scala/scholarchain/spark/{SparkJobSettings,RunContext}.scala; modules/spark/src/main/scala/scholarchain/spark/jobs/{CollaborationPipeline,Reports}.scala; modules/spark/src/test/resources/config/spark-test-v1.conf; modules/spark/src/test/scala/scholarchain/spark/{SparkTestSupport,SparkJobSettingsSpec,PipelineSpec}.scala (all were already uncommitted chunk A/B files)
COMMANDS RUN: sbt sparkAnalytics/scalafmtAll; sbt sparkAnalytics/Test/compile; bash scripts/wsl-sync.sh; WSL sbt sparkAnalytics/testOnly in 3 groups; WSL run.sh (3 attempts: OOM, OOM, success rc=0); Python checksum re-verification; sbt -batch check (Windows)
TEST RESULTS: WSL: PipelineSpec 13/13; PathsSpec+TemporalSpec+SparkJobSettingsSpec+IdentityRulesSpec+ConnectedLabelsSpec 38/38; KnownGraphSpec+IdentityResolutionSpec+ComponentsSpec+CommunitiesSpec+CorenessSpec 40/40 (91 total, 0 failed). Windows sbt check: success, 1539 tests reported, 1443 succeeded, 0 failed, 96 canceled (71 of them Spark runtime tests, canceled on Windows by design)
VALIDATION RESULTS: full 11-job real run rc=0; 0 integrity violations; 0 identity violations; 27/27 dangling checks at 0; 0 duplicate keys in 24 tables; summary evidence 2,575,889 pointers, 0 unresolved, 0 mismatches; 423/423 file checksums re-verified; input digest recomputes
ASSUMPTIONS: benchmark pairs picked from chunk B tables (same inputs give the same IDs); manifests are Spark-owned JSON; topic summaries omitted (no topic links in the inputs); temporal table partitioned by its later window
RISKS: decade windows only exercise ENDPOINT_NOT_IN_WINDOW for the chosen benchmarks; local checkpoints are lost with an executor (use checkpoint-interval=1 on EMR); profiles cover every researcher (47,650 in 1964-2026), a cost for later embedding; manifest/reproduction formats are not core contracts yet
MANUAL ACTION REQUIRED: none (attempt-1/2 logs and attempt2-partial/ output remain in the run directory)
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of modules/spark; infra-engineer EMR dry-run script from the requirements above
```

---

## 4. infra-engineer, chunk C (EMR Spark dry-run script)

I've added a Spark mode to `scripts/run-bounded-pipeline.sh` and written an example Spark run config, but I could not run the main script's syntax check or either dry run. The guard hook stops me from executing that script in any form. The Phase 4 human gate records the same block, and the human ran those checks then. So deploy-engineer or the human needs to run the three commands listed under NEXT GATE.

**Design** (the Spark side reuses the Phase 4 design wherever it applies):
- **Selection:** `--pipeline spark` turns the mode on. The default stays `hadoop`, so the Hadoop path is the same code, wrapped in branches.
- **Config keys:** a Spark config has its own key set, `SC_SPARK_RUN_KEYS`. A Hadoop key in a Spark file is refused, and so is a Spark key in a Hadoop file.
- **Dry run:** no AWS call. It does all of this, writing only to a temp dir:
  - validates the config, including a static check of the Spark job's HOCON file;
  - builds the input manifest;
  - prints the nonce, every S3 key, the three steps, every spark-submit argument, every bound, and every AWS call `--execute` would make;
  - prints `steps.json`.
- **`--execute`:** same guards as Hadoop:
  - checks: approved config sha256, clean Git tree, account, cluster state, release label, termination protection, idle timeout, instance and scaling caps, no busy steps, and the cost bound;
  - staging: content-addressed, skips an existing key of the same size, refuses one of a different size;
  - runtime: on-cluster step timeout, client-side wall clock that cancels unfinished steps, interrupt handling;
  - evidence: written to a new directory per attempt.
- **Run ID:** the Spark job computes its own run ID from inputs it hashes on the cluster plus a digest of its settings, so the script can't predict it. The dry run prints the fresh nonce and the rule. `--execute` finds the run as the one new `run_id=` directory under the snapshot prefix (listed before and after the step). `--run-id` is refused in Spark mode because the job never overwrites.
- **Bounds from config:** driver memory, executor memory and cores, max executors, step timeout, wall clock, input bytes and cost. Hard ceilings in the script: driver 8g, executor 12g and 4 cores, 16 executors, 2000 input files. The run uses one YARN attempt, and checkpoints go to `hdfs:///…/spark-<nonce>`.
- **Static job-config check:**
  - all 31 required keys present (core, the graph group, and the 24 keys of `SparkJobSettings.requiredKeys`), none `__UNSET__`;
  - `config-version` is 1, and windows are distinct `YYYY-YYYY`;
  - the bridge measure is the supported one;
  - the benchmark file has no more lines than `max-benchmark-pairs`;
  - `checkpoint-interval = 1`: a dry run warns, `--execute` refuses.

**Departures from spark-engineer's notes, for review:**
- **Client deploy mode instead of cluster mode.** In cluster mode, the step timeout and cancel-steps kill only the spark-submit client and the YARN application keeps running, so the wall-clock bound wouldn't hold. In client mode the driver is the step process. The job config is fetched by step 2 and passed as a local path, so `--files` isn't needed.
- **`--driver-cores` dropped**, because it does nothing in client mode.
- **No checkpoint byte cap.** An HDFS space quota needs HDFS superuser rights, which a step can't count on. Instead checkpoints sit in run-scoped HDFS that disappears with the ephemeral cluster, and `spark.cleaner.referenceTracking.cleanCheckpoints=true` frees them as the job releases them.

**Gaps that block the real run (Phases 14 and 15):**
1. **No production Spark job config exists.** The only HOCON is the test fixture `modules/spark/src/test/resources/config/spark-test-v1.conf`, which uses `checkpoint-interval = 2` and test values; that path is also still untracked. The example config points at it only so the dry run works. A reviewed, committed EMR job file is needed (BLOCKED-ON spark-engineer).
2. **There is no Terraform at all.** `infra/terraform/` holds only `.gitkeep`; the human set the `emr-smoke` draft aside for Phase 12. So I couldn't check whether the module can run a Spark step, and I changed no Terraform. Phase 12 needs:
   - Spark in the cluster's applications, plus dynamic allocation and the external shuffle service;
   - instance-role reads on `<raw>/inputs/spark/*` and `<artifacts>/jobs/spark/*`;
   - instance-role writes on `<curated>/spark/*` (the Phase 4 prefixes were raw `inputs/`, artifacts `jobs/`, curated `hadoop/`).
3. **The `/run-pipeline` command doc is out of date.** `.claude/commands/run-pipeline.md` describes `run-bounded-pipeline.sh <env> <subset> [--max-core-nodes N]`, which doesn't match the script since Phase 4. That file belongs to factory-engineer; reported only.

```text
STATUS: BLOCKED-ON
OWNER: infra-engineer
WORK ORDER: Phase 6, chunk C, infrastructure part: bounded EMR Spark run as a dry-run-capable mode of scripts/run-bounded-pipeline.sh (decisions 1 and 7: dry run only, no AWS calls).
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\infra\runs\spark-collaboration.example.conf
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\scripts\run-bounded-pipeline.sh (added --pipeline spark; execute phase now shared by both modes: stage list, submit, wait, cancel, collect)
  C:\Users\majee\scholarchain-cloud\scripts\lib\pipeline-common.sh (sc_load_config takes an optional key-set name, default SC_CONFIG_KEYS, so run-local-pipeline.sh is unchanged; added SC_SPARK_RUN_KEYS, sc_local_path, sc_collect_tree, sc_hocon_flatten, SC_SPARK_JOB_REQUIRED_KEYS, sc_check_spark_job_config)
COMMANDS RUN:
  bash -n scripts/lib/pipeline-common.sh -> LIB-SYNTAX-OK
  bash -n scripts/run-local-pipeline.sh -> LOCAL-SYNTAX-OK (file unchanged; it sources the changed lib)
  scratch harness sourcing only the lib (scratchpad\libtest.sh, output scratchpad\libtest.out): rc=0, 0 UNEXPECTED, ALL-DONE. Covers flattening the fixture (32 keys); fixture accepted with a checkpoint-interval warning in dry mode, refused in strict mode, accepted with interval 1; a bad file refused with exactly 4 problems (placeholder, missing key, reversed window, duplicate window); include and unclosed block refused; multi-line list read; tree collection (skips .crc, keeps _SUCCESS, sha256 tree digest); missing required dir refused; missing root warns in dry mode and refuses in strict; unsafe file name refused; key sets refuse each other's keys; '..' refused.
  scratch harness (scratchpad\cfgtest.sh): the Spark example loads with the Spark key set (31 keys); the Hadoop example still loads and validates (42 keys, scope=full); the Spark example is refused by the Hadoop key set (unknown key SPARK_JAR).
  BLOCKED by guard-dangerous [SCRIPT-EXECUTOR] (infra-engineer is not an approved executor; not retried or rephrased):
    bash scripts/run-bounded-pipeline.sh --config infra/runs/hadoop-smoke.example.conf (baseline Hadoop dry run)
    cp of the script to scratch (for a diff baseline; git HEAD holds the original)
    bash -n scripts/run-bounded-pipeline.sh
  Not run, therefore: the Spark dry run and the post-change Hadoop dry run.
  shellcheck: not installed (command -v found nothing). terraform, checkov, tfsec, trivy: not installed, and there is no Terraform to check.
TEST RESULTS: No script tests exist in the repo (tests/ has nothing for scripts). Lib harness passed as above. sbt check not run: no file it covers (modules/**, build) was touched.
VALIDATION RESULTS: fmt n/a / validate n/a / plan n/a (no Terraform in infra/terraform, none changed) / bash -n: lib OK, run-local OK, run-bounded-pipeline.sh NOT RUN (hook); a Grep count of block keywords balances (if/fi 35/35, loops/done 17/17, case/esac matched), which is not a syntax check / security scan n/a (no Terraform; no scanner installed)
ASSUMPTIONS:
  - Inputs are local directories (Phase 4 J09 run directory, Phase 5 ER decisions run directory, a benchmark JSONL file) staged under RAW_S3_URI/spark/<kind>/tree-sha256=<digest>/. Reading an export already in S3 is not supported yet.
  - SPARK_JOB_CONFIG must be repository-relative, so the clean-tree check covers it.
  - The Hadoop dry-run output should be unchanged: the only edits on that path are a new pipeline branch, the temp dir created one step earlier (silent), the JSON helpers moved (silent), and staging driven by an ordered list. Not observed, because the dry run is blocked.
  - The script's staging-manifest digest is not the job's input digest. The job's run manifest in _reports/ is authoritative.
RISKS:
  - run-bounded-pipeline.sh has not been syntax-checked or executed by any party since this change.
  - SC_SPARK_JOB_REQUIRED_KEYS copies SparkJobSettings.requiredKeys and can drift; the job's loader remains the authority.
  - The HOCON static check reads only a plain subset (include, substitutions, quoted keys and inline objects are refused). It doesn't check value types beyond windows, the bridge measure, checkpoint-interval and max-benchmark-pairs.
  - The new run directory is found by listing before and after the step. A concurrent writer to the same snapshot prefix would make the count differ from 1; the script then warns and skips report copy, but the step state still decides the exit code.
  - HDFS checkpoints have no byte cap (about 3 GB peak locally). HDFS capacity of the 2 to 3 node cluster is the limit.
  - The example SPARK_JOB_CONFIG points at an untracked file (spark-engineer's uncommitted Phase 6 tree).
MANUAL ACTION REQUIRED:
  1. The human (as in Phase 4) or deploy-engineer runs the three commands under NEXT GATE and records the output.
  2. For the real run: an AWS account, the Phase 12 Terraform with the Spark gaps above, a reviewed EMR job HOCON with checkpoint-interval = 1, a filled copy of the example with its sha256 approved by the human.
  3. What deploy-engineer must supply for the real run:
     - --approved-config-sha256 of that copy, and a clean tree at the approved commit;
     - the SPARK_JAR built by 'sbt sparkAnalytics/assembly' at that commit;
     - real SPARK_LOCAL_HADOOP_EXPORT, SPARK_LOCAL_ER_DECISIONS and SPARK_PATH_BENCHMARKS;
     - EMR_CLUSTER_ID or EMR_CLUSTER_NAME, EXPECTED_ACCOUNT_ID, AWS_PROFILE and the bucket URIs from terraform output;
     - the hourly price estimate and the cost bound;
     - --pipeline spark --execute.
BLOCKED-ON OWNER: deploy-engineer or human (bash -n and the dry runs of run-bounded-pipeline.sh); spark-engineer (the EMR job config, before the real run only); factory-engineer (out-of-date invocation in .claude/commands/run-pipeline.md, not blocking)
BLOCKED-ON EVIDENCE: guard-dangerous.sh [SCRIPT-EXECUTOR]: "infra-engineer is not an approved executor of scripts/run-bounded-pipeline.sh. Approved: deploy-engineer". docs/agent-runs/phase-04/human-gate.md, manual change 2: "I ran the syntax check and dry run of the EMR smoke script myself, because the guard hook blocks agents from running it." infra/terraform contains only .gitkeep.
NEXT GATE:
  Run from the repository root, no AWS calls:
    bash -n scripts/run-bounded-pipeline.sh
    bash scripts/run-bounded-pipeline.sh --pipeline spark --config infra/runs/spark-collaboration.example.conf
    bash scripts/run-bounded-pipeline.sh --config infra/runs/hadoop-smoke.example.conf
  Expected for the Spark dry run:
    - WARNs: dirty tree; checkpoint-interval 2; the three /home/CHANGE_ME input locations not found (every input of a missing tree shows as tree-sha256=<absent>);
    - the 3-step steps.json;
    - final line '==> [run-bounded-pipeline] DONE mode=dry-run pipeline=spark aws_calls=0'.
  The Hadoop dry run should end with 'DONE mode=dry-run aws_calls=0', with output the same as Phase 4's.
  Then code-reviewer reviews the diff.
```

---

## 5. build-engineer (Scala 2.12 fixture test project)

I added the Scala 2.12 test project `sparkFixtureTests` at `tests/spark-fixtures`. It is in the root aggregate, `buildPolicyCheck` and `sbt check`. `sbt -batch check` passed on Windows (exit 0) and `sparkFixtureTests/Test/compile` succeeded. The project has no sources yet, so `check` runs zero fixture tests for now.

**Project definition (`build.sbt`)**
- `sparkFixtureTests` depends only on `sparkAnalytics`, which brings in the Scala 2.12 build of `core`.
- It uses `commonSettings` and the same `platformTestSettings` as the module: forked, serial, `-Xmx2g` plus `sparkJavaModuleOptions`. I confirmed with `show`: Scala 2.12.18, fork true, parallelExecution false, and the same Java options.
- It declares spark-sql 3.5.6 as Provided. I moved that dependency into one shared `sparkSqlProvided` val, and `sparkAnalytics` now uses it too. Its effective dependency is unchanged.
- No new dependency and no new ledger entry. The resolved libraries are scala-library 2.12.18, scalatest 3.2.19 (test) and spark-sql 3.5.6 (provided).

**Wiring**
- A new `testSuiteProjects` list holds `contractTests` and `sparkFixtureTests`.
- The root aggregate is now the module projects plus that list.
- `awsFreeContractTests` and `markTestRun` both run `Test/test` over that list, so the fixture tests run in `sbt check` before the marker is written. `Test/compile` in `check` already covers every project.

**Policy (`project/BuildPolicy.scala`)**
- `tests/spark-fixtures` maps to `sparkFixtureTests`, which is listed as a test suite.
- `requiredScala` for it is Scala 2.12.18 only.

I checked the rules against a made-up bad dependency graph with `sbt eval`, without editing files. The policy reported:
- the suite depending on Scala 3 `storage` or `contractTests`;
- `sparkAnalytics` depending on the suite;
- the resulting cycle;
- the suite depending on another test suite.

**For test-engineer**
- Put sources in `tests/spark-fixtures/src/test/scala/scholarchain/...` and resources in `tests/spark-fixtures/src/test/resources/`. They must be Scala 2.12 code that also compiles under `-Xsource:3`, with the unused-imports, privates and locals warnings on.
- The suite can see `sparkAnalytics` main code, `core` (2.12), Spark (provided) and ScalaTest. It cannot see the module's test helpers such as `SparkTestSupport` or `GraphFixtures`; the dependency is compile-only, as the work order asked. The suite needs its own session helper and a Windows `assume(!isWindows, ...)` cancel guard like the module's.
- Tests tagged `scholarchain.tags.RequiresAws` are excluded.

**Running the tests**
- In `sbt check`, the suite runs after the module tests and before `markTestRun` writes `.claude/.last-test-run`. On its own: `sbt sparkFixtureTests/test`.
- On Windows, Spark local-mode tests cancel through each test's own guard, as in the module.
- In WSL: `bash scripts/wsl-sync.sh`, then in `~/src/scholarchain-cloud` run `sbt -batch sparkFixtureTests/test` or `sbt check`. The tests run for real in a forked JVM with the Spark options.

STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phase 6. Add a Scala 2.12 cross-module test project (`sparkFixtureTests`, `tests/spark-fixtures`) depending on `sparkAnalytics`, with the same Spark Provided dependency and the same `platformTestSettings` and Spark JVM options. No sources. Wire it into the root aggregate, `buildPolicyCheck` and `sbt check`. Existing ledger entries only, no new dependency, nothing else changed.
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\build.sbt, C:\Users\majee\scholarchain-cloud\project\BuildPolicy.scala (formatted with `sbt scalafmtSbt`)
COMMANDS RUN:
- `sbt -batch buildPolicyCheck scalafmtSbtCheck sparkFixtureTests/Test/compile show ...`: the first run failed the format check on BuildPolicy.scala; after `sbt -batch scalafmtSbt`, the rerun showed "build policy: OK", the format check passed, Test/compile passed, and the settings above.
- `sbt -batch eval { BuildPolicy.violations(<made-up bad graph>) }`: printed the violations listed above.
- `sbt -batch check`: exit 0.
TEST RESULTS: `sbt check`: "tests reported: 1539 (succeeded 1443, failed 0, errors 0, skipped 0, ignored 0, canceled 96, pending 0)". The 96 canceled are the existing Windows Spark and Hadoop runtime cancels. sparkFixtureTests ran zero tests because it has no sources. The run ended "all check steps passed; updated C:\Users\majee\scholarchain-cloud\.claude\.last-test-run" and "[success] Total time: 20 s".
VALIDATION RESULTS: build policy OK; `scalafmtSbtCheck` and `scalafmtCheckAll` passed; `sparkFixtureTests/Test/compile` succeeded; the policy rejected every case in the bad graph.
ASSUMPTIONS: A compile-only dependency on `sparkAnalytics` (no `test->test`) meets "depends on sparkAnalytics". The suite gets its own Spark session and Windows-cancel helper. I did not create the `tests/spark-fixtures` directory, which is test-engineer's path; sbt does not need it to exist.
RISKS: 1) Fixture suites start their own Spark session in a separate forked JVM, which adds startup time. Suites in this project share one forked JVM, so they should share one session through a support object, as the module does. 2) On Windows these tests are only canceled, never run. The real Spark fixture evidence comes from WSL. 3) Spark 3.5.6 runs on Java 21 locally (Java 17 in WSL) with the add-opens flags. EMR 7.x runs Spark 3.5.x on Scala 2.12, so match the binary version, not the exact patch.
MANUAL ACTION REQUIRED: none. Changes are uncommitted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of build.sbt and project/BuildPolicy.scala; then test-engineer writes suites under tests/spark-fixtures/src/test/**, runs `sbt check` on Windows and `sbt sparkFixtureTests/test` in WSL.

---

## 6. test-engineer (gate fixture tests)

All 34 Phase 6 gate fixture tests pass in WSL (6 suites, 0 failed, 0 canceled), and `sbt check` passed on Windows, where these suites cancel by design. No production defect was found, so nothing goes to spark-engineer. My first `sbt check` attempt crashed the JVM for lack of Windows memory and left three crash logs in the repo root; they need a manual cleanup (see below).

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 6, gate fixture tests (docs/agent-runs/phase-06/prompt.md). The gate items covered are "Distinct coauthor counts and pair weights pass small known-graph tests" and "Connected components, community assignment behavior, path queries, and k-core or equivalent tests are demonstrated on hand-checkable fixtures."

FILES CREATED (all in C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\sparkfixtures\):
- FixtureSpark.scala: the one SparkSession per forked JVM (local[2], 2 shuffle partitions, UI off, checkpoint directory set), the `assume(!isWindows, ...)` cancel guard with a clear message, cache release after each suite, and a fixture SparkJobSettings.
- FixtureGraph.scala: builders for the researchers and coauthor-edges table shapes used by jobs 4 to 8, written independently of the module's GraphFixtures.
- FixtureCollab.scala: builds the inputs of jobs 1 to 3 (works, mentions, author-paper rows, all-slot pair candidates, decisions), runs identity, then jobs 1, 2 and 3 as the pipeline wires them.
- CollaborationFixtureSpec.scala, ComponentsFixtureSpec.scala, CommunitiesFixtureSpec.scala, PathsFixtureSpec.scala, CorenessFixtureSpec.scala, AdversarialFixtureSpec.scala.
- Each suite's header comment gives the edge list and the hand derivation of every expected number.
- Nothing was placed under tests/spark-fixtures/src/test/resources: all data is inline and synthetic.

FILES MODIFIED: none. `git status -- ':!tests'` shows only the pre-existing uncommitted changes of other agents.

COMMANDS RUN:
- `sbt -batch sparkFixtureTests/Test/scalafmt sparkFixtureTests/Test/compile` (Windows): compiles under Scala 2.12 with `-Xsource:3` and the unused-warning flags, with no warnings.
- `sbt -batch check` (Windows), first attempt: rc=1. The JVM could not reserve memory ("The paging file is too small", errno 1455). No test ran.
- `sbt -batch check` (Windows), retry: rc=0, ending with "all check steps passed; updated .claude/.last-test-run". Totals: 1573 reported, 1443 succeeded, 0 failed, 0 errors, 130 canceled. sparkFixtureTests on Windows: 0 succeeded, 0 failed, 34 canceled (by design).
- `bash scripts/wsl-sync.sh`: rc=0, run twice (before the per-suite runs and before the final run).
- WSL (`~/src/scholarchain-cloud`, OpenJDK 17.0.21): `sbt -batch "sparkFixtureTests/testOnly ..."` in two groups for memory (2 suites: 9/9 passed; 4 suites: 25/25 passed).
- WSL: final full run `sbt -batch sparkFixtureTests/test`: 34 run, 34 succeeded, 0 failed, 0 canceled, 0 ignored. "All tests passed."

TEST RESULTS (final WSL run, passed/failed/canceled):
- CollaborationFixtureSpec 9/0/0:
  - identity: only ACCEPTED links merge; REJECTED, UNRESOLVED, CONFLICT never do
  - job 2: pair weights, first and last years per window, outside years excluded
  - job 2: one canonical edge per pair (reversed pair merged), core edge IDs
  - job 2: support rows and representative works for A-B; no support from w5 or w6
  - job 2: the self pair from the a3-a4 merge is dropped; duplicates within w3 collapse
  - job 3: P, C, T, A, M, M works, W per researcher and window, by hand
  - job 3: W_r equals T_r on consistent data, so no stats violation is emitted
  - job 1: researchers per window are those with AUTHORED works in the window
  - job 9: presence, deltas, and component overlap for W1 > W2, by hand
- CommunitiesFixtureSpec 7/0/0:
  - two dense groups joined by one bridge edge are two communities
  - community table: sizes, internal and cross-community edge counts, component
  - cross-community edges: exactly the bridge d-e with both communities and its weight
  - communities never span components; the integrity check is empty
  - bridge measures by hand: bridge endpoints, inner members, isolated researcher
  - tie: m joins exactly one triangle community, and the measures follow by hand
  - determinism: the same seed gives the same assignment; IDs depend only on members
- ComponentsFixtureSpec 4/0/0:
  - every researcher gets its component; isolated researchers are singletons
  - windows are independent graphs: shared IDs do not join components across windows
  - component table: one row per component with its size; no integrity violation
  - summary: largest-component fraction and singleton count per window
- CorenessFixtureSpec 5/0/0:
  - path: coreness 1 everywhere (weights ignored)
  - triangle plus pendant: triangle 2, pendant 1
  - 5-clique: coreness 4
  - two 4-cliques joined by a bridge: coreness 3, including the degree-4 endpoints
  - star and isolated researcher: centre and leaves 1, isolated 0
- PathsFixtureSpec 5/0/0:
  - shortest distance, path count, and the deterministic lexicographic tie-break
  - depth bound: exactly max-depth hops is found, one hop more is not
  - unreachable pairs and endpoints that are not researchers of the window
  - hop evidence: one row per hop with the coauthor edge, its weight, and its works
  - path-length estimate equals the exact answer on fully sampled components
- AdversarialFixtureSpec 4/0/0:
  - a window graph with researchers but no edges: everything is a singleton
  - a completely empty graph: every job runs and every output is empty
  - an edge to a researcher missing from the window is an integrity violation
  - hostile Unicode names are data: kept exactly, never merged by name, never parsed

Failing tests: none, so no owning agent to name.

VALIDATION RESULTS (coverage by work-order item):
1. Pair weights and distinct counts:
   - Duplicate A-B pair across works w1, w2, w3, and the same pair reversed (B,A) on w2.
   - Self pair from the ACCEPTED merge of a3 and a4: 2 dropped rows, one each for 2003-2004 and 2001-2004.
   - The 5 mapped pairs on w3 collapse to 3, giving 4 collapsed rows.
   - REJECTED g1-h1, UNRESOLVED u1-u2 and CONFLICT k1-k2 do not merge, and their reason codes are checked.
   - Checked per researcher and window: P_r, C_r, T_r, A_r, M_r, the M_r work IDs (bounded list plus complete count, including a truncated case), W_r, jointPublicationCount, first and last year.
   - Three windows: 2001-2002, 2003-2004, 2001-2004. Every boundary year from 2001 to 2004 is included; works in 2000 and 2005 are excluded.
   - Edge IDs equal core `CoauthorEdgeId.of`; every pair is in canonical order.
2. Components:
   - 5 components, including 2 singletons.
   - Run summary (`Reports.graphAnalytics`): largest fraction 4/11 and singleton count 2; a second window gives 2/3 and 1.
   - Windows that reuse the same IDs stay independent graphs.
3. Communities:
   - Two weighted K4 groups joined by one bridge give two communities, plus a separate triangle component and an isolated researcher.
   - Checked: sizes, internal edges 6/6/3/0, the single cross-community edge, and that no community spans components.
   - Bridge measures by hand: cross degree, participation coefficient 0.375 / 0 / 0.5 / 4/9 and null for no coauthors, distinct communities connected.
   - Tie vertex m joins exactly one community.
   - The same seed reruns identically; a different seed gives the same community IDs on the clear structure.
4. Paths:
   - Distance 2 with 2 shortest paths and the lexicographic tie-break [s,a,t].
   - Depth bound 4: a 4-hop path is FOUND, a 5-hop path is DEPTH_BOUND_REACHED.
   - UNREACHABLE across components and for a singleton; ENDPOINT_NOT_IN_WINDOW for a vertex absent from one window and for an unknown ID.
   - Hop evidence: edge ID, weight 5, works, support pointer, hop IDs.
   - Path-length estimate exact on a 6-vertex path (mean 7/3, effective diameter 4, max 5, 30 pairs), on a 4-cycle (4/3, 2, 2) and on a 3-vertex star (4/3, 2, 2).
5. K-core: path, triangle plus pendant, K5, two K4 joined by a bridge, star, isolated vertex. Every window reuses the same IDs.
6. Adversarial:
   - Empty graph, as a window with vertices but no edges and as fully empty inputs, for jobs 1 to 8.
   - An edge to a researcher who has no AUTHORED work in the window is reported by job 3 (EDGE_ENDPOINT_WITHOUT_AUTHORED_WORK), job 4 (COMPONENT_VERTEX_NOT_RESEARCHER), job 8 (CORENESS_VERTEX_NOT_RESEARCHER) and job 7 (BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS).
   - Hostile names (bidi override, combining mark plus emoji plus zero-width joiner, SQL, a prompt-injection sentence, a `${jndi:...}` template) are kept exactly; two mentions with the same name and no ACCEPTED link are not merged.

ASSUMPTIONS:
- The graph-only jobs (4 to 8) do not check the researcher ID format, so their fixtures use readable vertex IDs like "a" and "s" for hand-checkability. Jobs 1 to 3 use real core identity IDs.
- Hostile bidi and emoji characters are built from code points: Scala 2.12 rejects literal bidi characters in source.

RISKS:
- Two jobs pass an edge to a non-researcher endpoint through without a violation of their own. Job 6 silently leaves it out of cross-community and internal edge counts. Job 5's search can route a path through the non-researcher vertex. The pipeline still reports the edge through jobs 3, 4, 7 and 8, so this is not a gate failure. No test asserts a job 6 or job 5 violation because none is documented. spark-engineer may want to decide whether those jobs should report it too.
- The community tests assert the documented invariants plus a derivation that holds for any seed; they do not assert which side the tie breaks to.
- Not covered: job 10 (semantic summaries) and job 11 (export), which the work order did not list.

MANUAL ACTION REQUIRED:
- The failed first `sbt check` left three JVM crash logs in the repo root: C:\Users\majee\scholarchain-cloud\hs_err_pid1908.log, hs_err_pid28876.log and hs_err_pid40196.log (all 22:19:33-34; .gitignore excludes them). I may not delete files outside tests/**, so please delete them by hand.
- Windows ran out of memory while the WSL VM was holding memory; the retry worked a minute later.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of tests/spark-fixtures/** together with spark-engineer's Phase 6 work, then the human gate.
