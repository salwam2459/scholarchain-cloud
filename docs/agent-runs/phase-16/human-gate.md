# Phase 16 human gate

Human decisions recorded by the orchestrator on the human's explicit instruction, 2026-11-23. Quoted as given.

## Plan decisions (2026-11-23)

- D1: "(b). Evaluations run through an experiment owned tools/run.sh that runs the manifest validator first and writes raw output write once with SHA256SUMS and UTC times. No change to run-experiment.sh."
- D2: "yes. answerPromptRef becomes optional when there is no LLM judge, reviewed at the end."
- D3: "yes, done properly. factory-engineer prepares the docs/agents.md executor row diff for experiment-engineer running scripts/run-local-pipeline.sh and the read only local Spark reader, and I ratify it: record "ratified by salwa on 2026-11-23" in the phase 16 human gate next to the diff reference. A constitutional change without recorded ratification is a rubric deduction, so it gets the record." (The orchestrator's first copy of this quote at 40569ef stopped after "I ratify it."; corrected to the full text.)
- D4: "no Spark replay."
- D5: "yes, create docs/agent-runs/phase-16/ with prompt.md holding the work order and human-gate.md."
- D6: "yes, the gold set is the Phase 5 file. My work order said Phase 6, correct that in prompt.md and state Phase 5 in the report."
- Groups 3 and 4: "Group 3 and 4 get a manifest of kind not evaluated with the reason, no run."
- Approvals: "I approve all evaluation manifests for groups 1, 2, 5, 6 and 7 at cost_bound_usd=0.00, approver salwa, approved_on 2026-11-23, once each passes the validator." The EXPERIMENT-APPROVED lines below are written with each manifest's final validated checksum.

## Experiment A Spark limitation (carried from Phase 15)

The Experiment A Spark failure does not reproduce on Apache Spark 3.5.0 or 3.5.6 with identical code and inputs. The EMR log shows a planner rule from Amazon's fork, and no fix can be proven against EMR without an Amazon runtime. No repository change was made. This rests on spark-engineer's session report (WO-16-S1, 2026-11-23). The reproduction directory, scholarchain-runs/local/spark-wo16s1-20261124T000027Z, was removed during the disk cleanup on the human's instruction, so no local artifact of the Apache 3.5.0 run remains. The 3.5.6 comparison run did not complete, because the disk filled.

## D3 constitutional change (WO-16-F1, factory-engineer)

- Diff: docs/agents.md section 6, one row added: `scripts/run-local-pipeline.sh` with executors hadoop-engineer, infra-engineer, experiment-engineer and permission ask. Diff sha256 f48571d14785c990c7576b7ba81198ad2343d016120c4d534963382c54307477. No row existed before, so the hook let every agent run the script; the row narrows that to three agents. hadoop-engineer and infra-engineer keep their existing use (hadoop-engineer role file line 42; infra-engineer bash -n gate). The local Spark reader (java under experiments/**) is fenced by no hook rule, so no change is made for it.
- validate-agent-files.sh: RESULT: PASS - 267 passed, 0 failed, 0 warnings.
- ratified by salwa on 2026-11-23

## Evaluation manifest approvals (groups 1, 2, 5, 6, 7)

Manifests at code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05, committed at 82b5e71. Checksums are `jq -S -c 'del(.approval)' manifest | sha256sum`, recomputed by the orchestrator and matching the validator's --checksum. Each manifest passed static validation; --phase 16 waits on these approvals.

EXPERIMENT-APPROVED experiment_id=eval-er-gold manifest_sha256=1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-graph-correctness manifest_sha256=9e64920d97f8be69d605df3c459ac9e5fb1fba59d65098796041e2e8618db254 approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-perf-elasticity manifest_sha256=bf8e6645303b2257a2dd21a11b40ae8a5ae5569b783e27e849f3e5c8f85aa79f approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-factory-metrics manifest_sha256=179556b0ecb51270320321aa906d3a329750507af6647db28194f6c55ca0ac47 approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-reproducibility manifest_sha256=7a285f5f8e0495c40e58d3c6a5396a1da5a26ee443f021a373208e026c90e2b0 approver=salwa approved_on=2026-11-23 cost_bound_usd=0.00

Groups 3 and 4 (eval-retrieval 6c0def24d7eb7c438038acc3462084ea482a4060ad61d708a242dd11f7a15186, eval-answer-quality e04da5ae8b96a3284babe2d54239076bb2d741d93e39c0ed997c383a3bc97dd7) are manifests of kind not-evaluated; their approval stays pending and they are not run.

## D3 carry-over constitutional change (WO-16-F2, factory-engineer)

- Human decision of 2026-11-24 (quoted): "D3 carry overs: factory-engineer adds the matching settings.json ask rule and executor rows for run-embedding-ingestion.sh and wsl-sync.sh, both ask, in one constitutional diff." factory-engineer returned BLOCKED-ON human. scripts/run-embedding-ingestion.sh lines 6-7 and phase 8 decision 4 make that script human only, and guard-dangerous.sh blocks a human-only row before any ask prompt. The human then chose (2026-11-24): run-embedding-ingestion.sh `human` / deny; wsl-sync.sh executors hadoop-engineer, infra-engineer, spark-engineer, test-engineer / ask; and the missing settings.json ask rule for run-local-pipeline.sh added in the same diff.
- Diff: docs/agents.md section 6, two rows added (`scripts/wsl-sync.sh` ask, `scripts/run-embedding-ingestion.sh` human deny). .claude/settings.json: ask rules for `bash scripts/run-local-pipeline.sh` and `bash scripts/wsl-sync.sh`, and deny rules for run-embedding-ingestion.sh in the three cleanup.sh forms. 7 lines added, none removed. Diff sha256 e94af20a976e7cdad6de73be86f38a3aa5ef82f30a6219297f696bbf9e05585e (recomputed by the orchestrator).
- validate-agent-files.sh: RESULT: PASS - 267 passed, 0 failed, 0 warnings (PASS V01 json: .claude/settings.json parses).
- Reviewed by the human, diff sha256 e94af20a976e7cdad6de73be86f38a3aa5ef82f30a6219297f696bbf9e05585e. ratified by salwa on 2026-11-24
- Note on the WO-16-F1 run-local-pipeline.sh row: it took effect without a session restart, because guard-dangerous.sh reads the section 6 table from docs/agents.md on every call (hook-lib.sh hl_md_rows). It only narrowed access: before it, no row existed and every agent could run the script; after it, three executors. The section 6 rows in this diff take effect the same way. Its settings.json rules take effect only after a session restart.
- Observed effect of the new human-only row: guard-dangerous.sh blocks any agent Bash command whose text names run-embedding-ingestion.sh, the orchestrator's included (SCRIPT-HUMAN-ONLY), not only invocations. The orchestrator's first attempt to write this record through a Bash heredoc was blocked that way; nothing ran, and the record was written with the file tools.
- Deferred findings for infra-engineer (routed as deferred by the human, 2026-11-24, and held until G2 finishes under the freeze rule below): (1) the scripts/wsl-sync.sh header, lines 52-55, still says the script has no section 6 row; (2) scripts/README.md:63 lists run-embedding-ingestion.sh, run-local-pipeline.sh and wsl-sync.sh outside its executor table; (3) every scripts/*.sh is mode 100644 in the git index.

## Re-pinned evaluation manifest approvals (2026-11-24)

The approvals at code.commitSha aab4832d224fb41bb4d47da42c124507e06f8d05 above are superseded. After the .gitattributes commit 07666d8 and the constitutional commit 11874a9, HEAD differed from aab4832 outside the validator's exempt paths, and the G1 run was refused (validate-experiment-manifest.sh code 30, `DONE status=REFUSED run_id=none exit=2`). Human decision of 2026-11-24 (quoted): "Option a. Set code.commitSha to 11874a9 in all five evaluation manifests, G1, G2, G5, G6 and G7, nothing else changes. Re validate each". Only code.commitSha changed under the checksum. Each manifest passed static validation. Checksums are `jq -S -c 'del(.approval)' manifest | sha256sum`, computed by experiment-engineer in WSL and recomputed by the orchestrator, and matching the validator's --checksum.

EXPERIMENT-APPROVED experiment_id=eval-er-gold manifest_sha256=2bfe06d66b6aa104119075e186057f4c08d0c7e2892ff7ec35e996eb4f41cd9d approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-graph-correctness manifest_sha256=dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-perf-elasticity manifest_sha256=a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-factory-metrics manifest_sha256=e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00
EXPERIMENT-APPROVED experiment_id=eval-reproducibility manifest_sha256=262b3be1b8b2fd40b1d2b1066ae4d4cb8b948afc0e011fdabdfde7d861d29d02 approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00

Run order (human decision 2026-11-24): G1, G5, G6, then G7 (rerun with a new run ID after the WSL memory limit was raised), then G2 once G7's Spark test reports exist.

Freeze rule (human decision 2026-11-24, quoted): "no commit touches anything outside experiments/**, docs/agent-runs/** or releases/**" until G2 finishes. The three infra-engineer findings stay deferred.

## Run notes and decisions (2026-11-24)

- Each run's sealed raw output is committed (frozen) before the next run, because the validator refuses any untracked file (code 31). Freezes so far: G1 at 4cbb555 (PASSED), G5 at 825e7a0 (PASSED), G6 at bf2501b (FAILED, kept as a negative result).
- Author identity: the G1 freeze was first committed from WSL git under a different identity. The commit was local and unpushed, so the orchestrator reset its author with `git commit --amend --no-edit --reset-author` from Windows git (content unchanged; resulting commit 4cbb555). Human decision (quoted): "keep commits under the Windows identity, note the one reset in the gate."
- G6 failure: run eval-factory-metrics.20261124T151724Z.72f7b877c4f2, `DONE status=FAILED run_id=eval-factory-metrics.20261124T151724Z.72f7b877c4f2 exit=1`, reason "raw output holds a local absolute path (left as written, never edited): results/factory-items.tsv:434". count.py copied an excerpt of docs/agent-runs/phase-13/repair-04.md:605 that holds the repository's local path. Human decision (quoted): "G6: option b. Freeze the current run as FAILED and keep it as a negative result. experiment-engineer fixes count.py to mask local root paths in excerpts, with a test that fails without the fix, re pins the G6 manifest to that commit, and the new checksum is approved: write its EXPERIMENT-APPROVED line, approver salwa, approved_on 2026-11-24, cost_bound_usd=0.00. Rerun G6. G7 runs right after the freeze, then G2."
- G6 reporting decisions (quoted): "R3, R6, R7: report as unconfirmed pattern counts, labelled as such, with the regex, the false positive examples and the false negative risks beside each, as interpretation, not as metrics." "R8: one confirmed human rewrite, docs/agent-runs/phase-14/agent-report.md, whose plan approval lines carried commit hashes not supported by human-gate.md and were rewritten on human instruction. Report R8 as that confirmed item plus the unconfirmed pattern count." "R1 gap: state that phases 01, 04, 05 and 14 have no OWNER line in their agent reports and are excluded from the denominator."
- Order: G7 runs on a clean tree directly after the G6 freeze. The count.py fix, the G6 re-pin and the G6 rerun follow the G7 freeze, because both are experiment-engineer work and the runner refuses a dirty tree. G2 runs last.

## G6 re-pin after the count.py fix (2026-11-24)

The count.py excerpt masking fix is committed at 9565ab2c030bb07705f2f0eda67682c4d20a6225 (experiment-engineer WO-16-E4). test-tools.sh gave passed=22 failed=4 before the fix and passed=26 failed=0 after it; experiments/_eval/tests/test-run.sh gave passed=45 failed=0. On the tree at 11874a9 the fixed tool gives counts, items and line citations identical to the frozen failed run; only the excerpt at row 434 is masked. The G6 manifest's code.commitSha is set to 9565ab2 and nothing else changed under the checksum (WO-16-E4b). The checksum was recomputed by the orchestrator in WSL. This line supersedes the G6 line at 11874a9 above, as the human decided.

EXPERIMENT-APPROVED experiment_id=eval-factory-metrics manifest_sha256=48cf21aa6b7ddb68e68304a81d3bc8b3ed2f40627dfe1ed1fc8095eec1884f02 approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00

## G6 rerun and G7 rerun (2026-11-24)

- G6 rerun: eval-factory-metrics.20261124T154049Z.a14188feecfa, `DONE status=PASSED`, frozen at 28a451e. One count differs from the failed run: R8 went from 4 to 5 (new item docs/agent-runs/phase-16/human-gate.md:67).
- G7 rerun: eval-reproducibility.20261124T155002Z.f1d73ee1ccb9, `DONE status=FAILED run_id=eval-reproducibility.20261124T155002Z.f1d73ee1ccb9 exit=1`, frozen at cfddac4. CLONE, REDERIVE (4 of 4 byte-identical), DEPLOY, ER-REPLAY (0 differences) and HADOOP-REPLAY (51 of 51 record counts equal) passed. BUILD failed on one test in the reports: tests/contracts DownstreamTimeoutSpec R-ADV19-TO-SYNC, "1983 was not less than 1500" (correct 504 TIMEOUT, slower than its bound). WSL was not killed: peak use was 5586 MB of 7943 MB, with no swap used.
- Human decisions (quoted): "test-engineer diagnoses DownstreamTimeoutSpec R-ADV19-TO-SYNC read only, no change during the freeze: timing bound too tight under full build load, or a real slow timeout path in services. G7 is not rerun, this run is the G7 record: every reproduction step passed, the build failed on one timing assertion. G2 runs now with this run's Spark test reports, stating where they come from."

## G2 failure, GraphAudit fix and re-pin (2026-11-24)

- G2 run eval-graph-correctness.20261124T165139Z.b33b85284b5a, `DONE status=FAILED run_id=eval-graph-correctness.20261124T165139Z.b33b85284b5a exit=1`, frozen at ed47aea as a negative result. GraphAudit.java:279 could not infer a Parquet schema from the pinned Phase 6 integrity-violations directory, which holds only _SUCCESS. The Phase 6 run's own _reports/summary.json records `"integrityViolations": []` and `"identityViolations": 0` (checked by the orchestrator). The known small graphs passed (7 suites, 55 tests) from the Spark reports of G7 run eval-reproducibility.20261124T155002Z.f1d73ee1ccb9.
- Human decisions (quoted): "G2: commit the failed run as a negative result. experiment-engineer fixes GraphAudit so an empty integrity-violations table counts as zero, with a test that fails without the fix, re pins G2, and the new checksum is approved: write the EXPERIMENT-APPROVED line, approver salwa, approved_on 2026-11-24, cost_bound_usd=0.00. Rerun G2." "The WSL user name in driver-stderr.txt: commit as is, it is a user name already present in 16 committed files, not a secret."
- Fix at 90b4771cdb4d138938e45e43736424b7bac4e053 (WO-16-E7). test-tools.sh gave passed=27 failed=2 before the fix and passed=29 failed=0 after it; test-run.sh gave passed=45 failed=0; sbt check passed (3655 succeeded, 0 failed, 1 canceled), with DownstreamTimeoutSpec passing in that run. The G2 manifest's code.commitSha is set to 90b4771, with nothing else changed under the checksum (WO-16-E7b). The checksum was recomputed by the orchestrator in WSL. This line supersedes the G2 line at 11874a9 above.

EXPERIMENT-APPROVED experiment_id=eval-graph-correctness manifest_sha256=1e649dd54ea71cac0155c7cae9852bd9586ecb80d54459d33701eb461a680d7b approver=salwa approved_on=2026-11-24 cost_bound_usd=0.00

- G7 diagnosis (test-engineer WO-16-T1, read-only): verdict (a), the timing bound is too tight under full build load; no services defect. The router logged the request at 1982 ms, under the 2000 ms registry timeout and the 2500 ms workflow sleep, with the job-deadline message. The contract suites run in parallel in sbt's JVM while the Spark fixture JVM starts up. Warm isolated runs took 206-234 ms (phase-13/repair-03.md:569-576). GC or safepoint pauses are not excluded.

## Work orders after G2, and record corrections (2026-11-24)

Recorded by the orchestrator. Facts only; the human's acceptance of the phase is not recorded here.

- Authorship of commits that the gate did not name: 07666d8 (.gitattributes LF rule) is build-engineer WO-16-B1, with the evidence that every tracked raw file and SHA256SUMS rehashes unchanged (246 checked, 0 would change). 4d01941 (DownstreamTimeoutSpec gating, tests/contracts only) is test-engineer WO-16-T2, reviewed by code-reviewer WO-16-RV1 (APPROVE, one minor finding; see review-report.md). e0d2f26 (the wsl-sync.sh header and the scripts/README.md executor table) is infra-engineer WO-16-I1: comment and Markdown lines only, bash -n passes, no file-mode change. reports/phase-16-results.md is documentation-engineer WO-16-D1.
- WO-16-T2 evidence (test-engineer scratchpad logs): DownstreamTimeoutSpec runs 9/0, 9/0, 8/1, then 9/0, 9/0 and 9/0 after the fix. The failing run's warm-up asserted 200 and got 504 on a cold first call, and its 71-minute log gap is attributed to a host or VM suspend. The scratch mutation spec gave 6/0 (every simulated defect caught). sbt check passed: 3656 reported, 3655 succeeded, 0 failed, 1 canceled.
- Run-order deviation: the plan above said G7 runs directly after the G6 freeze. In fact G7 was held for the WSL memory confirmation, and the count.py fix, the G6 re-pin and the G6 rerun ran first. G7 started at 2026-11-24T15:50:02Z with head 28a451e (G7 run-record.json). Results are unaffected: the G7 clone is at code.commitSha 11874a9, and the runner binds the tools.
- End-of-phase review: code-reviewer WO-16-RV2 gave REQUEST_CHANGES with minor findings only (see review-report.md). The report findings were routed to documentation-engineer.
- Human decision of 2026-11-24 on the third deferred infra-engineer finding (quoted): "The three infra-engineer findings, in one small commit: the wsl-sync.sh header, the scripts/README.md executor table, and nothing on file modes since every documented command runs the scripts through bash."

## Open-item decisions and revocation of superseded approvals (decided 2026-11-24, recorded 2026-11-27)

Recorded by the orchestrator on the human's explicit instruction. The decisions were made on 2026-11-24 and given to the orchestrator on 2026-11-27. Quoted as given:

- "Add EXPERIMENT-REVOKED lines for every superseded approval in the phase 16 gate, docs only." This answers code-reviewer WO-16-RV2 finding 8. No manifest, tool or run changed.
- "GraphAudit missing directory: leave open. .gitattributes follow up: leave open. Host name in the failed G2 log: accepted." These are WO-16-RV2 finding 7 (owner experiment-engineer), finding 9 (owner build-engineer) and RISKS (1).

Each line below revokes one approval that a later EXPERIMENT-APPROVED line in this gate superseded. The five aab4832 approvals were superseded by the 11874a9 re-pin, the eval-factory-metrics approval at 11874a9 by the re-pin to 9565ab2, and the eval-graph-correctness approval at 11874a9 by the re-pin to 90b4771. The current approval for each manifest is the latest EXPERIMENT-APPROVED line for it above, and no line below names its checksum.

EXPERIMENT-REVOKED manifest_sha256=1ebe05dd78f348cd8436908f974a9b3d325013b2fc7827d47beb1a7ec8acdf5a experiment_id=eval-er-gold (approved 2026-11-23 at code.commitSha aab4832, superseded 2026-11-24)
EXPERIMENT-REVOKED manifest_sha256=9e64920d97f8be69d605df3c459ac9e5fb1fba59d65098796041e2e8618db254 experiment_id=eval-graph-correctness (approved 2026-11-23 at code.commitSha aab4832, superseded 2026-11-24)
EXPERIMENT-REVOKED manifest_sha256=bf8e6645303b2257a2dd21a11b40ae8a5ae5569b783e27e849f3e5c8f85aa79f experiment_id=eval-perf-elasticity (approved 2026-11-23 at code.commitSha aab4832, superseded 2026-11-24)
EXPERIMENT-REVOKED manifest_sha256=179556b0ecb51270320321aa906d3a329750507af6647db28194f6c55ca0ac47 experiment_id=eval-factory-metrics (approved 2026-11-23 at code.commitSha aab4832, superseded 2026-11-24)
EXPERIMENT-REVOKED manifest_sha256=7a285f5f8e0495c40e58d3c6a5396a1da5a26ee443f021a373208e026c90e2b0 experiment_id=eval-reproducibility (approved 2026-11-23 at code.commitSha aab4832, superseded 2026-11-24)
EXPERIMENT-REVOKED manifest_sha256=e4c8196867a86ae451e5c712c0a91eeb626190a18835863aa9c99dbbb0b820b4 experiment_id=eval-factory-metrics (approved 2026-11-24 at code.commitSha 11874a9, superseded by the 9565ab2 re-pin)
EXPERIMENT-REVOKED manifest_sha256=dcc6239c3b51a09ea52a3d9f7e4aa6b85ed5224b9f7f1e049067b1a5339ba971 experiment_id=eval-graph-correctness (approved 2026-11-24 at code.commitSha 11874a9, superseded by the 90b4771 re-pin)

- Evidence files assembled on the same instruction: docs/agent-runs/phase-16/agent-report.md (the agents' final reports, verbatim), and for phase 15 prompt.md, agent-report.md and commit.txt (from the transcripts and git log only).

PHASE-ACCEPTED phase=16 approver=salwa accepted_on=2026-11-27 commit=2ac4ce6
Accepted against the phase 16 gate: evaluation data is not produced by the answer prompt, benchmark questions and labels are versioned, the report separates measured facts from interpretation, and every negative result remains, including the failed G6, G2 and G7 attempts. Groups 3 and 4 are recorded as not evaluated with the reason. G7's single failing timing assertion was fixed in 4d01941 after the freeze and is reproven by the phase 17 clean checkout build.

## Experiment A attempt three: approval (decided and recorded 2026-11-27)

The human's decisions, quoted: "The limitation stays where it is, as successCriteria entry 8, not a pass condition." "infra-engineer changes EMR_MAX_INSTANCES from 3 to 4 in infra/runs/exp-a-spark.course.conf ... No tfvars change, no cluster change." "Hourly estimate becomes 0.97, matching B's figure for the same cluster shape." "limits.emrMaxCapacityUnits and workload.emrRequestedMaxCapacityUnits both become 4, cost fields follow 0.97." "experiment-engineer re pins the manifest to the config and reports the final checksum. That checksum is approved: write the EXPERIMENT-APPROVED line for exp-a-pipeline-baseline attempt three, approver salwa, approved_on 2026-11-27, cost_bound_usd=5.00, add an EXPERIMENT-REVOKED line for a5953594 ..., fill the approval block, run the validator, commit." No cloud run was started on 2026-11-27.

- Code: Spark join fix eacece2c7725347f32b625ac39f0bfbf94d716bf. The manifest's code.commitSha is the config commit 467df244109df22a0546707bd8c122a6b39b651d. The fix is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by one EMR run.
- Spark run config infra/runs/exp-a-spark.course.conf, sha256 24693488375f4d0718ceedb223615856bcc8d9c247aabd6010b8e6ea81493baa (EMR_MAX_INSTANCES=4, hourly estimate 0.97). The Spark arm cost estimate is 1.45 USD; the experiment total is 2.53 USD, within the 5.00 bound.
- Review WO-16-RV4: REQUEST_CHANGES. The major finding (the per-arm bound was untested) was fixed by test-tools.sh case 7C2(d). The minor run-tests.sh cost-pin finding was fixed. Left open: stack outputs.tf:134 run_configuration_values.EMR_MAX_INSTANCES gives max_capacity_units (3), not units + 1 (existed before this work, infra-engineer). Left as they are: the Experiment B limitation (8) and experiments/phase-15-results.md, which are phase 15 records and now contradict attempt three.

EXPERIMENT-APPROVED experiment_id=exp-a-pipeline-baseline manifest_sha256=423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7 approver=salwa approved_on=2026-11-27 cost_bound_usd=5.00
EXPERIMENT-REVOKED manifest_sha256=a5953594671b521812197f727d7b593d5ac4206570dafb589b6db29a7eca423d experiment_id=exp-a-pipeline-baseline (approved 2026-11-21 in the phase 15 gate for attempt two at code.commitSha 9ab89ff, superseded by attempt three)

## Experiment A attempt four: approval (decided and recorded 2026-11-28)

The human's record and decisions, quoted: "Experiment A attempt three failed on cluster j-07630492EHUA1TBFQQV0, step s-09040372AFRB5UL3AY7N, at 18:23:19Z. The LeftOuter join fixed in eacece2c now resolves, the analyzer failed on the next join: the Inner join adding distinctCoauthorCount and weightedDegreeLong, the line 139 join the reviewer named. Same error, conflicting attributes window. Attempt three is preserved as failed with this cause." "The approval is given now: write the EXPERIMENT-APPROVED line for attempt four, approver salwa, approved_on 2026-11-28, cost_bound_usd=5.00, revoke 423f2fe7, fill the approval block, run the validator." "Attempt four is the last cluster for this experiment whatever the outcome."

- Code: FreshJoins fix 9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3, which gives both inputs of all 132 Spark joins fresh attribute IDs. It is unproven against Amazon's 3.5.0-amzn-0 fork and will be tested by this one EMR run. Local Apache 3.5.0 proof, row level: row digests, 4,140,676 row counts, JSONL bytes and _SUCCESS lists are identical to two unfixed runs and to the eacece2c fix.
- Review WO-16-RV5: APPROVE. Three minor test findings were left open (recorded in the 9c1424d commit message).
- Manifest limitation (8) names attempts one to three and their causes. Bounds, pins and costs are unchanged from attempt three: capacity 4, Spark config 24693488..., cost estimate 2.53 USD, bound 5.00.
- Not yet in the repository: attempt three's run evidence is not imported under experiments/exp-a-pipeline-baseline/runs/, and its step ID and cause are recorded only here, in the manifest and in the 9c1424d commit message.

EXPERIMENT-APPROVED experiment_id=exp-a-pipeline-baseline manifest_sha256=67fc3eda58291f3ef7849770e129a126458247ded19d11a85627e17884ec841b approver=salwa approved_on=2026-11-28 cost_bound_usd=5.00
EXPERIMENT-REVOKED manifest_sha256=423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7 experiment_id=exp-a-pipeline-baseline (approved 2026-11-27 for attempt three at code.commitSha 467df244, attempt three failed on EMR, superseded by attempt four)

## Experiment A attempt four result and G5 rerun approval (decided and recorded 2026-11-28)

The human's record and decisions, quoted: "Experiment A attempt four COMPLETED on EMR, rc=0, cluster j-06793071YRG91EJ0CVGA, attempt spark-0b8969ca6ccc9fc4533bbb901b8c79e1/attempt-20261128T215155Z. Attempt three FAILED on cluster j-07630492EHUA1TBFQQV0, attempt spark-bd3e474314b7a96d552f5ae3ade91566/attempt-20261128T180612Z." Archives: attempt three 20261128T225300Z-exp-a-a3-p15, sha256 3894d874a464891b11898696a538696c2b283c049ef67cfc19c8a0e995429b91; attempt four 20261128T225308Z-exp-a-a4-p15, sha256 4f9730bfadbd2059d7e9f122d16ebcaafa4848d49ad9b85d0233af2dd5546d72. "Then rerun phase 16 G5, local, reading the archives, with its manifest re pinned and approved at cost 0.00, approver salwa, approved_on 2026-11-28, so the Spark numbers appear in performance and elasticity."

- Attempt three imported as the recorded failure: run exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7, commit 456d15657562d9d78924b516a0a79b40129b75c9. Its sealed stderr ends at 18:21:45Z, before the failure, so its cause rests on this gate's attempt four section.
- Attempt four imported: run exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee, 19 of 19 checks passed, commit 6169813fc60d34f044536d791f0128f0690982e6, with experiments/phase-15-results.md section 2.1.
- G5 tools extended to A3 and A4: commit 5d6c09905ad30d14296eaeca120c46ab4b6b759f. The G5 manifest pins it as code.commitSha.

EXPERIMENT-APPROVED experiment_id=eval-perf-elasticity manifest_sha256=efea95a343275158fe3ededcfdee2e9f00f00f773e8ef19530e821f98123962f approver=salwa approved_on=2026-11-28 cost_bound_usd=0.00
EXPERIMENT-REVOKED manifest_sha256=a59d82ed14c9496bd4d0e48bcb436d09375b6c76f31c91387b0a6a469f0259e5 experiment_id=eval-perf-elasticity (approved 2026-11-24 at code.commitSha 11874a9, superseded by the rerun that reads Experiment A attempts three and four)
