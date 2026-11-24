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
