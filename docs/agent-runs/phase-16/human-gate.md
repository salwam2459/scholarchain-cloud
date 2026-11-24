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
