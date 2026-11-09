# Phase 6: review report

The `code-reviewer` final report for the one independent Phase 6 review, verbatim. Read only, with no repair loop: there were no critical or major findings.

Review scope given by the human: `modules/spark`, `tests/spark-fixtures`, `build.sbt`, `project/BuildPolicy.scala`, `scripts/run-bounded-pipeline.sh`, `infra/runs/spark-collaboration.example.conf`, and any core change made in Phase 6. The orchestrator added `scripts/lib/pipeline-common.sh`, the companion file changed with the script. No core file was changed.

---

## Phase 6 code review: APPROVE, no critical or major findings

I read every changed file in scope in full, plus the core and Hadoop contracts they touch. I could not run anything and did not see the WSL run outputs, so the test and run claims below are unverified.

### Gate items, checked against the code

- **Real distributed analytics.** Every job is Spark DataFrame work: the identity, components and refinement loops in `graph/ConnectedLabels.scala`, label propagation in `graph/LabelPropagation.scala`, the h-index coreness loop in `graph/Coreness.scala`, and the bounded BFS in `graph/BoundedBfs.scala`, plus the join and aggregation jobs.
- **No full graph on the driver.** The only `collect()` calls return small results:
  - per-window counts (`IterationCounts`);
  - per-partition contract-check totals (`ContractChecks.check`);
  - per-file (path, bytes, SHA-256) tuples (`ExportJob.checksums`);
  - the benchmark query rows, capped by `paths.max-benchmark-pairs` (`Reports.paths`);
  - the distinct (table, column) pairs cited by summaries (`SemanticSummaryJob.verify`).
- **Pair weights and distinct coauthor counts.** Checked by hand-built tests in `KnownGraphSpec.scala` and `CollaborationFixtureSpec.scala`: canonical pairs, duplicates within a work collapsed, self pairs dropped after a merge, and P, C, T, A, M, W and the M works per window.
- **Components, communities, paths and k-core.** Tested on hand-checkable graphs: `ComponentsSpec`, `CommunitiesSpec`, `PathsSpec`, `CorenessSpec` and the four matching `*FixtureSpec` files. The tests assert exact values: ties, the depth bound, unreachable pairs, oscillation under fully synchronous updates, seed determinism, exact means such as 9/5 and 20/12, and h-index lists.
- **Bridge measures.** Cross-community degree, participation coefficient and distinct communities connected are defined and their limits stated in `BridgeJob.scala` (lines 12-31) and in `Reports.GraphDefinitions` and `Reports.GraphLimitations`. The unused bridge sample size and seed are recorded as unused.
- **Time windows in outputs.** Every table is written partitioned by `window=YYYY-YYYY` (`Outputs.writeWindowed`). Rows carry `windowStartYear` and `windowEndYear`, and the temporal table also carries `fromWindow` and its years. Settings validation rejects overlapping comparisons.
- **Partition and shuffle behavior.** Documented per job in `CollaborationPipeline.ShuffleBoundaries` (lines 136-237) and in each job's scaladoc. The summary also gets the plan exchange counts, the partition settings and the stage shuffle metrics.

### Project invariants

- **Provenance.** Every output row gets the core Provenance shape (`ProvenanceColumn`) with source, record ID, snapshot, run ID, producer, policy or method version, and the upstream run IDs. The run manifest is a core `RunManifest`, and the reproduction manifest hashes every input file.
- **Bounds and configuration.** Every iteration limit, depth, sample size, seed, cap and partition count is a required config key with no default in code (`SparkJobSettings.fromSpark`). Input and output locations are job arguments. No bucket, account or endpoint is hardcoded, and the example config uses dummy values.
- **Ownership.** Each changed path belongs to its owner in `docs/agents.md`:
  - `modules/spark/**`: spark-engineer;
  - `tests/spark-fixtures/**`: test-engineer;
  - `build.sbt` and `project/BuildPolicy.scala`: build-engineer;
  - `scripts/**` and `infra/runs/**`: infra-engineer.
  - Core: the git status at session start lists no `modules/core` path, so core was not changed. `project/Versions.scala` was not changed either.
- **Module boundaries and Scala versions.** `sparkAnalytics` (Scala 2.12) depends only on the 2.12 build of core. `sparkFixtureTests` is 2.12, depends only on `sparkAnalytics`, and is registered in `BuildPolicy` with its required Scala version and the same-Scala-version check. Spark is `Provided` scope.
- **Entity resolution.** Only ACCEPTED final decisions form clusters. Any non-ACCEPTED final decision or a second ORCID iD inside a cluster blocks the merge, so a reversed or superseded decision can only prevent a merge, never cause one. `IdentityResolutionSpec` tests each of these rules.
- **Script safety** (`scripts/run-bounded-pipeline.sh` with `scripts/lib/pipeline-common.sh`):
  - The Spark dry run exits at line 546 before any `aws` call.
  - `--execute` needs a matching `--approved-config-sha256`, a clean Git tree, the input trees to exist, and `checkpoint-interval = 1`.
  - Staging uploads only missing content-addressed keys, and an existing key with another size is refused.
  - The job refuses an existing output directory and writes with `ErrorIfExists`.
  - Driver, executor, executor-count, step, wall-clock, cost, byte and file-count limits are all enforced.
  - Config values are checked against a whitelist pattern and never sourced.
  - I read the new Spark branch statement by statement and found no syntax fault, but none of this replaces the `bash -n` and dry run the human still has to perform.
- **Secrets.** None. Only an AWS profile name and dummy values appear.

### Tests that could pass on broken code

None found. The Spark tests are skipped on Windows only through an explicit assume with a message that points to the WSL run, so `sbt check` on Windows does not exercise Spark behavior. The WSL module and fixture runs are the real evidence.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 6 independent read-only code review (modules/spark/**, tests/spark-fixtures/**, build.sbt, project/BuildPolicy.scala, scripts/run-bounded-pipeline.sh, scripts/lib/pipeline-common.sh, infra/runs/spark-collaboration.example.conf; core unchanged)
VERDICT: APPROVE
FINDINGS:
  - none at critical or major severity
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). The claims of 91/91 module tests, 34/34 fixture tests, and sbt check with Spark tests canceled on Windows are not verified by this review.
VALIDATION RESULTS: Gate items and project invariants checked against the code as summarized above. No modules/core path appears in the session-start git status.
ASSUMPTIONS: The session-start git status snapshot is accurate (no modules/core or project/Versions.scala change). The real WSL run used a job config equivalent to the canonical settings recorded in its reproduction manifest; that config file is not in the repository.
RISKS:
  - Oversize teams: Hadoop J08 does not expand teams above scholarchain.hadoop.team.max-expansion-size (500 in modules/hadoop/conf/local-bounded.xml; modules/hadoop/docs/J07-J08-team-and-pairs.md lines 142-146). Spark job 3 takes T_r, A_r and M_r from AUTHORED records but C_r and W_r from coauthor edges, so a researcher on a team of more than 500 authors gets C_r and W_r below T_r and M_r. Graph metrics leave out those collaborations. This is not hidden: each affected researcher gets a WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES integrity violation. But Reports.Limitations (Reports.scala line 49) says W_r equals T_r "by construction", which is false when such teams exist. Minor; the human should check the integrity-violation counts of run be631441...43ad.
  - Supporting works of an edge are identified only by the work ID set; for an exact view use the coauthor-edge-support table.
  - BoundedBfs uses local checkpoints on passes between reliable checkpoints. The script refuses --execute unless checkpoint-interval = 1, but a manual spark-submit with a larger interval on a cluster that loses executors could fail.
MANUAL ACTION REQUIRED: Run `bash -n` and the Spark dry run of scripts/run-bounded-pipeline.sh (no agent could run them). Check the integrity-violation counts (code WEIGHTED_DEGREE_NE_TOTAL_COAUTHOR_OCCURRENCES) in the final run's _reports/summary.json.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 6 (docs/agent-runs/phase-06/human-gate.md).
```
