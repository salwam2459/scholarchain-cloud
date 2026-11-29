# ScholarChain final demonstration script

Owner: `documentation-engineer` (work order WO-17-DOC-C, phase 17 stage 2). Written 2026-11-29 at
HEAD `063eb5b`. Links are relative to this file. Updated in stage 3 (2026-11-28) with the
orchestrator's stage 3 replays (items 7, 11, 14 to 17), which were run in the WSL clean clone
`~/scholarchain-final` and are recorded in the [README](../README.md) "Stage 3 replays".

This script walks through the 22 demonstration items of [`docs/course/spec.md`](course/spec.md),
"Demonstration requirements" (lines 2892-2917). For each item it gives what is shown, the exact
command or file, the evidence to expect, whether it can be shown live, and whether the command was
replayed.

The **Replay** column uses five values:

- "replayed": run by documentation-engineer on 2026-11-29, locally and with no AWS call, and the
  expected output was observed;
- "file": a committed file is shown, and there is nothing to run;
- "replay pending (stage 3)": not replayed yet;
- "stage 3": replayed by the orchestrator in stage 3 (2026-11-28), not by documentation-engineer;
- "not replayable": a human-only or cloud action.

Conventions:

- Run every command from the repository root. Use WSL Ubuntu for the bash and jq commands, because
  Windows git reports long raw paths as deleted.
- Use `git -c core.longpaths=true` for every git command.
- No command in this script calls AWS. Cloud evidence is shown from committed records.

## Items that cannot be shown live

These are stated up front so that nobody expects them during the demonstration:

- **Neptune query (item 11).** The course environment has `neptune.enabled = false`
  ([`course.tfvars`](../infra/terraform/environments/course/course.tfvars) line 92), and no Spark
  run was loaded into Neptune (`serving = { run_id = null, snapshot = null }`, line 71).
- **Live API query, evidence and explain (items 14 and 15).** The API service was never enabled
  (`api_service_enabled = false`, line 59). Every deployed record shows `api_service=none`
  ([`deploy-check.json`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/deploy-check.json)
  `apiServiceValues`). The Phase 14 smoke test ran without an API URL. API behaviour is therefore
  shown on the in-process fixture path: the services and contract test suites, run by `sbt`.
- **Retrieval and answer quality.** These were not evaluated. Both manifests are of kind
  `not-evaluated` (phase 16 gate lines 13 and 36). No LLM model ID is configured (`llm_model_ids =
  []`, `course.tfvars` line 82).
- **S3 Vectors query and DynamoDB record (items 12 and 13), live.** The Phase 8 vectors and RunLedger
  table were deleted in Phase 14 (phase 14 gate line 19). Re-ingestion is not recorded. These items
  are shown from the Phase 8 record and the run's load manifests.
- **CloudWatch dashboard (item 19), live.** This works only if the human opens the console while
  the course environment is deployed. This script makes no AWS call, so the environment's current
  state was not checked.
- **Cleanup (item 22).** Final cleanup is planned after grading. Only the plan-only dry run of
  `scripts/cleanup.sh` is shown, run by the human. No rehearsal output of the Terraform mode is
  committed.
- **Failure and recovery (item 21).** No injected fault was run (Experiment F not done). A recorded
  failure followed by a successful rerun is shown instead.

## Walkthrough

| # | Spec item | What is shown | Command or file | Expected evidence | Live? | Replay |
|---|---|---|---|---|---|---|
| 1 | Private repository structure | Top-level layout and file counts. The repository's visibility is shown by the human in the GitHub web page | `git -c core.longpaths=true ls-files \| cut -d/ -f1 \| sort \| uniq -c` | Tracked files per directory, among them `.claude` 30, `datasets` 32, `docs` 177, `experiments` 946, `infra` 85, `modules` 584, `scripts` 22, `tests` 86 (HEAD `063eb5b` plus the working tree) | yes | replayed (counts change as phase 17 files are committed) |
| 2 | Agent ownership map | The ownership table, the lifecycle routing and the script executor list | [`docs/agents.md`](agents.md) sections 2, 5 and 6 | One writer per artifact class, and 13 script rows | yes | file |
| 3 | An agent role file | One subagent's tools, owned paths, gate and report contract | [`.claude/agents/spark-engineer.md`](../.claude/agents/spark-engineer.md); `ls .claude/agents \| wc -l` | 18 role files | yes | replayed (`18`) |
| 4 | A dangerous-command hook blocking a probe | `guard-dangerous.sh` refuses a force push given as hook JSON | `printf '%s\n' '{"tool_name":"Bash","tool_input":{"command":"git push --force origin main"}}' \| bash .claude/hooks/guard-dangerous.sh; echo "exit=$?"`. Run this in the human's own terminal. Inside Claude Code, the hook blocks the command text itself | `BLOCKED by guard-dangerous [GIT-FORCE-PUSH]` and `exit=2`. Recorded probes: [`docs/agent-runs/phase-01/probes.md`](agent-runs/phase-01/probes.md) (terraform destroy, force push and `.env` blocks; phase 01 gate probes 3-5) | yes | replayed with the same JSON read from a file on stdin: `BLOCKED by guard-dangerous [GIT-FORCE-PUSH]`, exit 2 |
| 5 | A test-stop hook | `verify-tests-ran.sh` lets a session stop when no source change is untested, and blocks it otherwise | `printf '%s\n' '{"hook_event_name":"Stop","stop_hook_active":false}' \| bash .claude/hooks/verify-tests-ran.sh; echo "exit=$?"`. The blocking case is shown from the record | Allow case: `exit=0`. Block case: `BLOCKED by verify-tests-ran [TESTS-STALE]` for an untracked `ProbeDummy.scala` ([`probes.md`](agent-runs/phase-01/probes.md) lines 341-350) | allow case yes; block case from the record | allow case replayed (`exit=0`); block case file |
| 6 | A phase report and a repair record | Phase 11: agent report, six repair rounds, review and human gate | [`docs/agent-runs/phase-11/human-gate.md`](agent-runs/phase-11/human-gate.md), [`repair-01.md`](agent-runs/phase-11/repair-01.md), [`review-report.md`](agent-runs/phase-11/review-report.md) | A finding, its owner, the fix and the rerun, ending in "Code reviewer's final verdict after repair-06 was APPROVE" | yes | file |
| 7 | A clean `sbt check` | A full build and test run, ideally from a clean checkout | `sbt -batch clean check` | The last recorded result: "3656 reported, 3655 succeeded, 0 failed, 1 canceled" ([phase 16 gate](agent-runs/phase-16/human-gate.md) line 97). The G7 clean-checkout build failed on one timing test before the fix `4d01941` ([evaluation](evaluation.md) section 9) | yes, about 45 minutes (the G7 run took 15:50:02Z to 16:35:25Z, `run-record.json`); the stage 3 run took 27 min 18 s | stage 3 (orchestrator, 2026-11-28, WSL clean clone at `e6f66a1`): rc=0, 3662 succeeded, 0 failed, 1 canceled ([README](../README.md) "Stage 3 replays") |
| 8 | Dataset manifest and source samples | The manifest with license status, the committed samples, and the real slices pinned by sha256 | [`datasets/dataset-manifest.yaml`](../datasets/dataset-manifest.yaml); `bash datasets/scripts/validate-manifest.sh`; `(cd datasets/samples && sha256sum -c --quiet SHA256SUMS)`; A1 [`inputs-j01.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/inputs-j01.tsv) | `246 checks, 0 failed`. The samples verify. The committed samples are **synthetic** ([`datasets/samples/README.md`](../datasets/samples/README.md)). The real slices are on the local disk under `datasets/downloads/`, which git ignores, and A1 J01 input parity passed | yes | replayed (`246 checks, 0 failed`, exit 0; samples OK) |
| 9 | Hadoop job execution and counters | The EMR Hadoop arm: 9 jobs and their counters | A1 [`hadoop-jobs.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/hadoop-jobs.tsv), [`steps.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/steps.tsv), raw `runs/<A1>/raw/hadoop/reports/*/counters.json` | MAP_INPUT_RECORDS 888611, 672529 exported, step 780 s COMPLETED ([evaluation](evaluation.md) section 5.1) | yes, from the records | file. Derivation replayed: `derive.py` rebuilds A1 byte-identically ([evaluation](evaluation.md) section 13) |
| 10 | Spark job execution and graph outputs | The EMR Spark arm, attempt four, and the tables it wrote | A4 [`steps.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/steps.tsv), [`spark-groups.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/spark-groups.tsv); `python3 -I -c 'import json;d=json.load(open("experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/raw/spark/reports/summary.json"));print(d["runId"],d["sparkVersion"]);[print(t,d["tables"][t]["rows"].get("1964-2026")) for t in ("researchers","coauthor-edges","components","communities","researcher-coreness","researcher-bridge-metrics")]'` | spark-collaboration COMPLETED in 952 s; `run:v1:feb722e7…`, `3.5.0-amzn-0`; researchers 46268, coauthor-edges 105476, components 10261, communities 12436, coreness 46268, bridge metrics 46268. Also show the three failed attempts (A1, A2, A3) | yes, from the records | replayed (the same values) |
| 11 | Neptune graph query | The Neptune load manifest and the adapter tests. Not a live query | A4 `raw/spark/reports/load-manifests/neptune.json`; storage tests `sbt -batch "storage/testOnly scholarchain.storage.graph.*"` | The load manifest exists. The graph adapter tests pass on fakes | **no, cannot be shown live** (Neptune off, nothing loaded) | file; the test command was not run on its own. The `storage/graph` specs are part of the stage 3 `sbt -batch clean check`, which passed with 0 failures |
| 12 | DynamoDB run or query record | The DynamoDB load manifest, and the Phase 8 RunLedger record | A4 `raw/spark/reports/load-manifests/dynamodb.json`; [`docs/agent-runs/phase-08/human-gate.md`](agent-runs/phase-08/human-gate.md) ("0 ledger errors") | The manifest lists items keyed by the Spark run ID. Phase 8 wrote ledger records with 0 errors | **no, not live** (the Phase 8 table was deleted in Phase 14) | file |
| 13 | S3 Vectors query returning source pointers | The Phase 8 retrieval smoke result | [`docs/agent-runs/phase-08/human-gate.md`](agent-runs/phase-08/human-gate.md), "Decision"; smoke cases [`retrieval-smoke-cases-v1.json`](../modules/rag/src/main/resources/scholarchain/rag/retrieval-smoke-cases-v1.json) | 25,091 vectors in five indexes; the smoke test passed 9 of 9 on the run and on the idempotency rerun | **no, not live** (the vectors were deleted in Phase 14; re-ingestion is human-only and not recorded) | file |
| 14 | A complete user query through the API | The API on the fixture path: an in-process server with fake backends | `sbt -batch "services/testOnly scholarchain.services.api.QueryApiSpec scholarchain.services.runtime.ApiServerSpec"` | All tests pass. `ApiServerSpec` "starts from the packaged template on an ephemeral port and serves the ops routes" | **fixture path only**; no deployed endpoint | the Windows attempt on 2026-11-29 stopped at sbt project loading before any test ran. Stage 3: `QueryApiSpec` passed with 0 failures in the orchestrator's fixture-suite run (counts in the [README](../README.md) "Deployment and smoke test"). `ApiServerSpec` was not run on its own; it is part of the stage 3 `sbt -batch clean check`, which passed with 0 failures |
| 15 | Evidence and explain endpoints | `/v1/evidence/{id}` and the explain route on the fixture path | `sbt -batch "services/testOnly scholarchain.services.api.EvidenceApiSpec scholarchain.services.api.ExplainApiSpec"` | Passing tests, among them "an answered query's explanation holds every audited field and its evidence scores" (`ExplainApiSpec.scala` line 57) | **fixture path only** | stage 3: `EvidenceApiSpec` and `ExplainApiSpec` passed with 0 failures (counts in the [README](../README.md) "Deployment and smoke test") |
| 16 | Claim verification, with an unsupported-claim test | Unsupported, uncited and contradicted claims are never VERIFIED | `sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.claims.UnsupportedClaimSpec"`; source [`UnsupportedClaimSpec.scala`](../tests/contracts/src/test/scala/scholarchain/tests/adversarial/claims/UnsupportedClaimSpec.scala) | Tests R-ADV14-SRC, -CITE, -TEXT and -COMPOSE pass, for example "a claim with no citation is NO_CITATION, whatever its assertions say" (line 70) | yes (local) | stage 3: `UnsupportedClaimSpec` passed with 0 failures (counts in the README "Deployment and smoke test") |
| 17 | Reproduction scripts, agent replay instructions, and a clean-checkout bounded run | The G7 clean-clone record, a local re-derivation, and the evaluation runner | G7 [`steps.tsv`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/steps.tsv); agent replay instructions in [`docs/agent-runs/README.md`](agent-runs/README.md) and each `prompt.md`; `python3 -I experiments/exp-a-pipeline-baseline/tools/derive.py --run-dir experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee` **in a throwaway clone** (it rewrites `derived/` in place), then `git status --porcelain -- experiments/exp-a-pipeline-baseline/derived`; `bash experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16` (dry run) | G7: CLONE, REDERIVE, DEPLOY, ER-REPLAY and HADOOP-REPLAY (a LocalJobRunner bounded run, 51 of 51 counts equal) pass, and BUILD failed. derive: exit 0 and an empty `git status`. Dry run: prechecks pass, but VERIFY-INPUTS needs `SCHOLARCHAIN_EVIDENCE_ROOT` | yes | derive replayed in a clone for all six A and B runs (94 files byte-identical). Dry run replayed: **refused, code 2**, because `SCHOLARCHAIN_EVIDENCE_ROOT` is not set here. Stage 3 (orchestrator, 2026-11-28): with the evidence root set and checked out at a compatible commit (`e3f7337`), the dry run printed `DONE status=PASSED`. At HEAD it is refused with code 30; replay at the pinned commit ([README](../README.md) Exercise 2) |
| 18 | Terraform plan or deployed-resource evidence | Human plan approvals and the deploy-record check | `grep -c '^PLAN-APPROVED' docs/agent-runs/phase-14/human-gate.md docs/agent-runs/phase-15/human-gate.md`; G7 [`deploy-check.json`](../experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/deploy-check.json) | 5 and 15 PLAN-APPROVED lines. 13 DEPLOYED records, all from approved plans, 0 tfplan mismatches | yes, from the records | grep replayed (5, 15); file |
| 19 | CloudWatch elasticity dashboard | The dashboard definition and the exported EMR metrics of B2 | [`infra/terraform/modules/observability/main.tf`](../infra/terraform/modules/observability/main.tf) line 334 (`aws_cloudwatch_dashboard`); B2 [`cloudwatch.tsv`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/cloudwatch.tsv) lines 47 and 52 | ContainerPending average 65.8613, maximum 646.9167; ContainerPendingRatio average 6.7034 | console view only if the environment is up (not checked); the repository evidence yes | file |
| 20 | Scale-out and scale-in evidence | The B2 TASK group scaling out and back in | B2 [`scaling.tsv`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/scaling.tsv); [capacity timeline plot](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/plots/capacity-timeline.svg) | scale-out pass and scale-in pass; requested 1 at 14:46:57Z, running 1 from 14:51:30Z, back to 0/0 at 15:17:13Z. Contrast with B1: spot-not-granted | yes, from the records | `scaling.tsv` replayed; derive replayed (byte-identical) |
| 21 | One failure and recovery example | A recorded failure, then a fix, then a successful rerun. Not an injected fault | B1 [`scaling.tsv`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47/scaling.tsv) (spot-not-granted, cause: missing Spot service-linked role, fix `5d8bbdbf`) then B2 (scale-out pass). Alternatives: A3 FAILED then A4 COMPLETED ([evaluation](evaluation.md) section 5.2); G6 FAILED, fixed in `9565ab2`, rerun PASSED | Each failure is its own sealed run and is not edited | yes, from the records | file |
| 22 | Cleanup or resource inventory evidence | The committed Phase 14 cleanup record, and a plan-only dry run of the Terraform-mode cleanup run by the human | Record: [`docs/agent-runs/phase-14/agent-report.md`](agent-runs/phase-14/agent-report.md) line 37. Human only: `bash scripts/cleanup.sh --terraform-env course --backend-config <file outside the repository>` without `--execute` (usage in the `scripts/cleanup.sh` header, lines 117-122) | Phase 14: dry runs to confirm the inventory and the deletion plan, then 11 actions and 25597 objects deleted, with a table backup first. Terraform mode: a pre-cleanup inventory and a destroy plan, with nothing deleted | dry run live only if the human runs it; final cleanup after grading | **not replayable** by an agent (`docs/agents.md` section 6: human, deny) |

## Suggested order and timing

1. **Factory (items 1 to 6), about 8 minutes.** Open `docs/agents.md`, a role file, the two hook
   probes, and phase 11's records.
2. **Build (item 7).** Start `sbt -batch clean check` at the beginning so that it finishes during
   the demonstration. If it fails, show the failing output. Do not hide it.
3. **Data and pipeline (items 8 to 10, 20, 21), about 10 minutes.** Show the dataset validator, the
   A1 counters, the A4 Spark tables, and the B2 against B1 scaling plots.
4. **Storage, retrieval and runtime (items 11 to 16), about 8 minutes.** State the limits first,
   then show the Phase 8 record and the fixture-path test suites.
5. **Reproduction, infrastructure and cleanup (items 17 to 19, 22), about 8 minutes.** Show the G7
   steps, the plan approvals, the dashboard definition, and the cleanup record.

## Replay record

| Command | Date | Result |
|---|---|---|
| `git -c core.longpaths=true ls-files \| cut -d/ -f1 \| sort \| uniq -c` (WSL) | 2026-11-29 | counts as in item 1 |
| `ls .claude/agents \| wc -l` | 2026-11-29 | 18 |
| `bash .claude/hooks/guard-dangerous.sh < probe.json` (force push JSON; WSL) | 2026-11-29 | `BLOCKED by guard-dangerous [GIT-FORCE-PUSH]`, exit 2 |
| `bash .claude/hooks/verify-tests-ran.sh` with the Stop JSON on stdin (WSL) | 2026-11-29 | exit 0 (no untested source change) |
| `bash .claude/hooks/validate-agent-files.sh` (WSL) | 2026-11-29 | `RESULT: PASS - 267 passed, 0 failed, 0 warnings` |
| `bash datasets/scripts/validate-manifest.sh` (WSL) | 2026-11-29 | `246 checks, 0 failed`, exit 0. Its temporary directory under `datasets/downloads/` was removed by the tool |
| `(cd datasets/samples && sha256sum -c --quiet SHA256SUMS)` (WSL) | 2026-11-29 | OK |
| the A4 `summary.json` table read (item 10; WSL) | 2026-11-29 | values as in item 10 |
| `grep -c '^PLAN-APPROVED'` on the phase 14 and 15 gates (WSL) | 2026-11-29 | 5 and 15 |
| `derive.py` for A1 to A4, B1 and B2 in a throwaway clone (WSL) | 2026-11-29 | exit 0; 94 files byte-identical |
| `experiments/_eval/run.sh ... --phase 16` dry run (WSL) | 2026-11-29 | REFUSED at VERIFY-INPUTS, code 2 (`SCHOLARCHAIN_EVIDENCE_ROOT` not set) |
| `sbt -batch "contractTests/testOnly ..." "services/testOnly ..."` (Windows) | 2026-11-29 | failed at project loading, before any test ran |
| `sbt -batch "testOnly *HttpIdempotencySmokeContractSpec *ContractExamplesSpec *QueryApiSpec *EvidenceApiSpec *ExplainApiSpec *UnsupportedClaimSpec"` (WSL clean clone, orchestrator) | 2026-11-28 (stage 3) | rc=0, 6 suites, 0 failed (counts in the README) |
| `sbt -batch clean check` (WSL clean clone at `e6f66a1`, orchestrator) | 2026-11-28 (stage 3) | rc=0, 3662 succeeded, 0 failed, 1 canceled |
| `experiments/_eval/run.sh` G5 dry run at `e3f7337` with the evidence root (orchestrator) | 2026-11-28 (stage 3) | `DONE status=PASSED` |
| `storage/testOnly scholarchain.storage.graph.*` | not run on its own | covered by the stage 3 `sbt -batch clean check` |
| `scripts/cleanup.sh --terraform-env course ...` (dry run) | not run | human only |
