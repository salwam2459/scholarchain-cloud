# ScholarChain operations runbook

Owner: `documentation-engineer` (work order WO-17-DOC-B, phase 17). Written on 2026-11-28.
Updated in phase 17 stage 3 (2026-11-28) with the human's stage 2 decisions on the smoke-test gap
(section 3) and the final infrastructure state (section 8). Updated again in stage 3 with the
orchestrator's replays (section 0, sections 4.7 and 4.8) and the human's decision to replay
evaluations at the pinned commit, not at HEAD (section 4.8).

This runbook covers deployment, smoke tests, common failures, rollback, incident escalation, and
cleanup for the `course` environment. Every procedure runs through an approved script in
`scripts/`. Who may run each script is fixed in [docs/agents.md](agents.md) section 6, and
`scripts/README.md` is the scripts' own reference.

Related: [architecture](architecture.md), [service limits](service-limits.md),
[threat model](threat-model.md), [demo script](demo-script.md), [deliverables](deliverables.md).

## 0. Replay status of every command in this runbook

| Command | Status | Evidence |
|---|---|---|
| `bash scripts/check.sh --skip-sbt` (WSL, `/mnt/c` checkout) | **replayed 2026-11-28** by this work order: `DONE status=FAILED failed=10 skipped=sbt-check` | section 4.6 below |
| `terraform init -backend=false` + `terraform validate` in a native WSL clone | **replayed 2026-11-28**: all three roots "Success! The configuration is valid." | section 4.6 below |
| `bash scripts/plan.sh course --backend-config <file>` | replay pending (stage 3) | human |
| `bash scripts/package.sh course --artifacts jobs` (dry-run form) | replay pending (stage 3) | human |
| `bash scripts/run-bounded-pipeline.sh` (dry-run form) | replay pending (stage 3) | human |
| `bash scripts/run-experiment.sh` (dry-run form) | replay pending (stage 3) | human |
| `bash scripts/deploy.sh ...` | not rerun; documented from the run of 2026-11-28 | section 2 |
| `bash scripts/smoke-test.sh ...` | not rerun; documented from the runs of 2026-11-19. The gap after 2026-11-19 is covered by the API fixture suites (human decision) | section 3 |
| `bash scripts/rollback.sh ...` | not rerun; **never executed** against a live service | section 5 |
| `bash scripts/archive-evidence.sh ...` | not rerun; documented from the archives of 2026-11-22 to 2026-11-28 | section 6 |
| cleanup script, Phase 8 mode | not rerun (human only); documented from the runs of 2026-11-17 | section 8 |
| cleanup script, `--terraform-env` dry run (the plan-only rehearsal) | not yet run (human only) | section 8 |
| `sbt check` in a native WSL clone with 16 GB swap | not replayed by this work order (memory and time). **Replayed in stage 3** by the orchestrator as `sbt -batch clean check` (2026-11-28, clean clone at `e6f66a1`): rc=0, 3662 succeeded, 0 failed, 1 canceled | section 4.7 |
| `bash scripts/check.sh --skip-sbt` in the native WSL clean clone, provider cache cleared | **replayed in stage 3** by the orchestrator (2026-11-28, `e6f66a1`): every gate ok except SHELLCHECK on the seven experiment files (accepted as cosmetic). The full `check.sh` at `91137e7` (2026-11-28/29) failed 11 gates because of silent on-disk corruption, not code; its local result is **not obtained**. The clean-checkout result is the CI final gate (next row), which passed (README "Build, format, test, and package") | sections 4.6 and 9 |
| CI final gate, `.github/workflows/final-gate.yml` (GitHub Actions) | **passed** on the first attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410> (`sbt clean check` 22m55s, `scripts/check.sh --require-all-tools` 16m52s, Terraform fmt, init and validate passed per root). Not replayed by documentation-engineer: the source is the human's report (`docs/agent-runs/phase-17/human-gate.md`, "Final gate CI result"); the job log is not archived in the repository | README "Build, format, test, and package" |
| `experiments/_eval/run.sh --manifest <manifest> --phase 16` (dry run) | **replayed in stage 3** by the orchestrator at each manifest's last compatible commit, not at HEAD | section 4.8 |

The WSL evidence root is `$HOME/scholarchain-evidence/` (`SCHOLARCHAIN_EVIDENCE_ROOT`). Its
subdirectories are `deploy/course/`, `smoke/course/`, `archive/course/`, `plan/course/`,
`package/course/`, and `cleanup/`. The directory names below were listed read-only on 2026-11-28.
No file in it was changed.

## 1. Prerequisites

The prerequisites are listed in `scripts/README.md` lines 9-31:

- **Environment.** Linux or WSL 2. Git Bash is not supported, because it has no `jq`.
- **Windows clone: long paths (human decision, 2026-11-29).** Before `git clone` on Windows, run
  `git config --global core.longpaths true`. Paths under
  `experiments/*/runs/*/raw/hadoop/reports/...` exceed the Windows 260-character limit. Without the
  setting, checkout fails on those run directories and `git status` shows false ` D` (deleted)
  lines for them; nothing was deleted in the repository. See section 9, item 5.
- **Tools.** bash 4.4 or later, jq 1.6 or later, terraform 1.17.x (1.17.2 observed on
  2026-11-28), AWS CLI v2, and sbt with a JDK 17.
- **Credentials.** Only a named `AWS_PROFILE`. Every AWS script refuses static keys in the
  environment.
- **Required variables.** `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID` names the account and is never
  committed. `SCHOLARCHAIN_EVIDENCE_ROOT` is an absolute path outside the repository.
- **Backend configuration.** A copy of `infra/terraform/environments/<env>/backend.hcl.example`
  kept outside the repository.
- **MCP servers (optional for operations).** `aws-api` and `aws-docs` need `uvx` (from `uv`), and
  `terraform` needs Docker ([docs/agents.md](agents.md) section 7). In stage 3 (2026-11-28) `uv`
  was not installed, so `aws-api` and `aws-docs` could not start, and the `terraform` MCP server
  failed to connect in that session. The scripts in this runbook do not use MCP.

## 2. Deployment

Order (`scripts/README.md` lines 66-90):

1. `bash scripts/check.sh` passes, and `sbt check` passed on this commit.
2. `bash scripts/package.sh course --artifacts jobs`, then after the first apply
   `bash scripts/package.sh course --outputs <outputs.json> --execute` to push the image. The image
   tag is the 40-hex commit SHA. *Replay pending (stage 3).*
3. `bash scripts/plan.sh course --backend-config <file outside the repo>` writes the saved plan,
   its sha256, a summary of add, change, destroy, IAM and stateful changes, and `approval.txt`.
   *Replay pending (stage 3).* The human reviews the plan and commits the
   `PLAN-APPROVED environment=course plan_sha256=<64 hex> git_sha=<40 hex> approver=<handle> approved_on=<YYYY-MM-DD>`
   line, on its own line, into `docs/agent-runs/phase-NN/human-gate.md`.
4. Apply exactly that plan:

   ```text
   bash scripts/deploy.sh course --plan-dir <plan evidence dir> \
     --approved-plan-sha256 <hex> \
     --human-gate docs/agent-runs/phase-NN/human-gate.md \
     --backend-config <file>
   ```

   deploy.sh refuses (exit 2, nothing changed) in any of these cases (`scripts/deploy.sh` lines
   9-35):
   - the tree is dirty;
   - the copied plan's sha256 differs from `--approved-plan-sha256`;
   - the gate at HEAD has no matching whole-line approval, or has a revocation;
   - the account differs from the expected one;
   - HEAD is neither the planned commit nor a descendant that changes only `docs/agent-runs/` or
     `releases/`;
   - the image is missing from ECR;
   - the plan has stateful replace or delete changes and the human did not approve the exact count
     with `--accept-stateful-changes N`.
5. Run the smoke test (section 3).

Executor: `deploy-engineer` (permission ask).

**Most recent real run.** Evidence
`$HOME/scholarchain-evidence/deploy/course/20261128T214530Z-872dcecdb9fe/`, 2026-11-28 (phase 16,
Experiment A attempt four):

- `DONE status=DEPLOYED environment=course git_sha=661cccc9b342e799eee067b9374d6624077fd973 plan_sha256=4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1`;
- image digest `sha256:536095e5…92d5ad`;
- revisions `scholarchain-course-api:19`, `-ingestion:19`, `-loader:19`;
- `api_service=none`.

The plan approval is in `docs/agent-runs/phase-15/human-gate.md` line 170. The
directory holds `deployed.json`, `outputs.json`, `plan.tfplan`, `revisions.json`, `run.log`,
`summary.txt` and the three task definitions.

**All deploy runs.** There are 25 runs under `deploy/course/`, from 2026-11-17 to 2026-11-28: 15
DEPLOYED, 4 FAILED during apply, and 6 REFUSED before any change (DONE lines read on
2026-11-28). The failures and refusals are listed in section 4.

`releases/` is empty. No `deployed.json` has been copied into a release record (`scripts/deploy.sh`
line 46 says deploy-engineer copies it there). That is an open gap for `deploy-engineer`.

## 3. Smoke tests

```text
bash scripts/smoke-test.sh course --outputs <deploy evidence>/outputs.json
```

Executors: `deploy-engineer` and `incident-responder` (permission ask).

- **Read only.** The smoke test makes only read-only checks, and reports `aws_mutations=0`. When
  the API is enabled, `SCHOLARCHAIN_SMOKE_SECRET_PROFILE` must name a profile that may read the
  API key; the deployer role is denied secret reads (`scripts/README.md` lines 79-81).
- **Steps.** IDENTITY, DYNAMODB, VECTORS, NEPTUNE, WORKFLOW, ECS, then the HTTP checks: health,
  readiness, auth error, bad request, bounded query, evidence fetch, idempotent replay.

**Most recent real run.** Evidence
`$HOME/scholarchain-evidence/smoke/course/20261119T045216Z-84991e1404f3/`, 2026-11-19, after deploy
`20261119T045008Z-546464eb861c` (git `8eb047fc`):

- `DONE status=PASSED environment=course failures=0 aws_mutations=0`;
- all 12 DynamoDB tables ACTIVE;
- all 5 vector indexes at 1024, cosine, float32;
- "Neptune is disabled in course (neptune.enabled = false); check skipped";
- 3 state machines found and the DLQ empty;
- the 3 task definitions on the deployed image;
- "api service not enabled; HTTP checks skipped".

The phase 14 gate records it at line 55. An earlier run, `20261119T020146Z-8921eafcb159`, also
PASSED.

**Gap.** The 13 deploys after 2026-11-19 have no smoke-test run under `smoke/course/`, and the HTTP
checks have never run, because the API service was never enabled.

**How the gap is covered (human decision, phase 17 stage 2).** The smoke-test gap is covered by the
API fixture suites in stage 3, and it is stated as such. The suites are:

- `HttpIdempotencySmokeContractSpec`
  ([`tests/contracts/.../HttpIdempotencySmokeContractSpec.scala`](../tests/contracts/src/test/scala/scholarchain/tests/runtime/HttpIdempotencySmokeContractSpec.scala)),
  which sends the exact smoke-test HTTP requests to the API over a loopback server;
- `ContractExamplesSpec`, `QueryApiSpec`, `EvidenceApiSpec` and `ExplainApiSpec`
  ([`modules/services/src/test/scala/scholarchain/services/api/`](../modules/services/src/test/scala/scholarchain/services/api/)).

They passed in stage 3 with 0 failures. Their pass counts are recorded in one place, the README
section "Deployment and smoke test". These suites do not touch AWS. They cover the HTTP contract, not the deployed resources, and
**the deployed endpoint is not enabled**.

## 4. Common failures and their real occurrences

### 4.1 EMR Spark: "conflicting attributes: window"

- **Symptom.** The Spark step fails with `[INTERNAL_ERROR] Failure when resolving conflicting
  references in Join ... conflicting attribute window`.
- **Occurrences.**
  - Experiment A Spark attempt two (A1), cluster `j-072942910AZQLB02A2DX`, 2026-11-22, at
    `CollaborationStatsJob.scala:96`.
  - Attempt three (A3), cluster `j-07630492EHUA1TBFQQV0`, step `s-09040372AFRB5UL3AY7N`, 2026-11-28
    at 18:23:19Z, on the next join after a partial fix.
- **Cause.** Amazon's Spark fork on EMR 7.0.0 (`3.5.0-amzn-0`). Apache Spark 3.5.0 runs the same
  code (`docs/agent-runs/phase-16/human-gate.md` line 18).
- **Fix.** `FreshJoins`, commit `9c1424d`, applied to all 132 joins. Attempt four (A4) completed on
  `j-06793071YRG91EJ0CVGA` (`experiments/phase-15-results.md` section 2.1).
- **Rule.** Prove a Spark change on one bounded EMR run before relying on it (see
  [service limits](service-limits.md) section 2.2).

### 4.2 Spot task group never provisions

- **Symptom.** TASK group requested 1, running 0, for the whole run.
- **Occurrence.** Experiment B attempt one, cluster `j-0143207BXQ2VJZ9N3KO`, 2026-11-23
  (`docs/agent-runs/phase-15/human-gate.md` line 146; `experiments/phase-15-results.md` section 3).
- **Cause.** The account had no `AWSServiceRoleForEC2Spot` role.
- **Fix.** The role was added in Terraform (commit `5d8bbdbf`; gate line 140), then the work went
  through plan, approval and deploy. Attempt two scaled out and in. See
  [service limits](service-limits.md) section 2.1.

### 4.3 deploy.sh refuses: experiments/ changes on top of a planned commit

- **Symptom.**
  `REFUSED: HEAD <sha> is not the planned commit <sha>, nor a descendant that changes only docs/agent-runs/ or releases/`.
- **Occurrence.** `$HOME/scholarchain-evidence/deploy/course/20261123T024927Z-575932ccb16a/`,
  2026-11-23. HEAD `575932cc` carried the Experiment B manifest approval under `experiments/` on
  top of the planned commit `5f3246cd`.
- **Fix.** Replan at the approval commit (gate line 137), have the new checksum approved, and
  deploy (`20261123T031537Z-b67f1df0e61e`, DEPLOYED).
- **Related refusal.** `20261123T030849Z-575932ccb16a` refused because the new
  `plan_sha256=cc49a938…` had no PLAN-APPROVED line at HEAD yet: commit the gate line first. The
  same refusal happened on 2026-11-20 (`20261120T225854Z-bf24747f8226`).
- **Consequence.** Because of this rule, the Experiment B attempt-two manifest approval was
  recorded after the run (gate line 155; `experiments/phase-15-results.md` section 8, decision 3).

### 4.4 Cluster idles out before `--execute`

- **Symptom.** `run-bounded-pipeline.sh --execute` refuses at the cluster state check. No AWS write
  happens.
- **Occurrences.** The 1,800 s idle timer ended these clusters before execute
  (`docs/agent-runs/phase-15/human-gate.md`):
  - `j-01761142G7TBZDBNRMEN` (line 55);
  - `j-02159413459NV9J89PXO` (line 67);
  - `j-0122345YEBEVGBBWX8H` (line 79);
  - `j-01872673UB2RO9VA0EJY` (line 117);
  - `j-0140413126UCCMV1P7W4` (line 150).
- **Fix.** Recreate the cluster through plan, approval and deploy. Then rerun the dry run, because
  the resolved-values digest includes the cluster ID, and get the new digest recorded before
  execute (`scripts/lib/pipeline-common.sh` lines 214-217).
- **Prevention.** Start the execute within 30 minutes of the cluster reaching WAITING.

### 4.5 Local disk floors

- **Occurrence 1.** On 2026-11-24 the Spark reproduction filled C: (190 MB free of 460 GB) and WSL
  failed with `execvpe(bash) failed: I/O error`. The Apache 3.5.6 comparison run did not complete
  (`docs/agent-runs/phase-16/agent-report.md` line 101; phase 16 gate line 18).
- **Occurrence 2.** The dataset fetch scripts refuse a full download with less than 60 GiB free
  (`MIN_FREE_BYTES` in `datasets/scripts/fetch-crossref.sh` line 46 and `fetch-orcid.sh` line 47).
  The human's disk once showed about 12 GiB free (`docs/agent-runs/phase-03/repair-02-datasets.md`
  line 51).
- **Fix.** Free space on the Windows drive that holds the WSL virtual disk. Deleting files inside
  WSL does not shrink the virtual disk file. Remove local Spark checkpoints and outputs under
  `~/scholarchain-runs/local/` only on the human's instruction, as on 2026-11-24 (phase 16 gate
  line 18).

### 4.6 `terraform validate` fails under `/mnt/c`: provider cache symlink

- **Symptom.** The TERRAFORM-VALIDATE gate of `check.sh` fails with
  `Error while installing hashicorp/aws v6.73.0: cannot install package into ... because it is a symlink`.
- **Replay 1, 2026-11-28 (this work order).**
  `bash scripts/check.sh --skip-sbt` from `/mnt/c/Users/<user>/scholarchain-cloud` in WSL gave:
  - that error for the three roots;
  - `::fail:: [check] terraform init bootstrap/state-backend`, `... environments/course`,
    `... environments/prod`;
  - `DONE status=FAILED failed=10 skipped=sbt-check`.

  The other 7 failures were SHELLCHECK findings in experiment-owned test scripts (section 9).
  Passing gates were AGENT-CONSTITUTION, JSON-CONFIG (9 files), HOOK-SYNTAX (6), BASH-SYNTAX (39),
  SCRIPTS-TESTS (`passed=636 failed=0`), EXPERIMENT-CONTRACT (`passed=153 failed=0`),
  EXPERIMENT-MANIFESTS (9) and TERRAFORM-FMT.
- **Earlier occurrence.** A variant on 2026-11-23: "there is no package for
  registry.terraform.io/hashicorp/aws 6.73.0 cached in .terraform/providers"
  (`docs/agent-runs/phase-15/agent-report.md` line 3168).
- **Fix.** Delete `.terraform/providers` and run `terraform init -backend=false` in a native WSL
  clone (on the Linux file system, not `/mnt/c`).
- **Replay 2, 2026-11-28 (this work order).** A fresh `git clone` into `$HOME` in WSL, then
  `rm -rf .terraform/providers && terraform init -backend=false -input=false && terraform validate`
  in `environments/course`, `environments/prod` and `bootstrap/state-backend`, with Terraform
  v1.17.2. Each root gave `init rc=0` and "Success! The configuration is valid." The clone was
  deleted afterwards.
- **Clone warning.** The clone's checkout failed on one corrupt object (section 9, since repaired by
  the human). Only
  `infra/terraform` was restored for this replay.

### 4.7 sbt runs out of memory

- **Occurrences.**
  - `sbt check` in WSL was "killed for low system memory, did not finish" on 2026-11-23
    (`docs/agent-runs/phase-15/agent-report.md` lines 7167-7170).
  - The G7 clean-clone `sbt clean check` lost its WSL VM on 2026-11-24
    (`docs/agent-runs/phase-16/agent-report.md` line 612).
  - Phase 6 Spark tests were run in groups after full runs were killed
    (`docs/agent-runs/phase-06/agent-report.md` line 153).
- **Fix.** Run `sbt check` in a native WSL clone with 16 GB of swap configured for WSL. After the
  memory limit was raised, the G7 rerun peaked at 5,586 MB of 7,943 MB with no swap used (phase
  16 gate line 79). A later check recorded "about 7.2 GB available plus 16 GB swap in WSL"
  (`docs/agent-runs/phase-16/agent-report.md` line 921).
- **Not replayed** by this work order. **Stage 3:** the orchestrator ran `sbt -batch clean check`
  in the native WSL clean clone `~/scholarchain-final` at `e6f66a1` on 2026-11-28: rc=0, 10 test
  blocks, 3662 succeeded, 0 failed, 1 canceled, no `[error]` lines, total time 1164 s, wall time
  27 min 18 s. It did not run out of memory.

### 4.8 Evaluation dry run refused with code 30 at HEAD

- **Symptom.** `experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16`
  is refused with code 30, from stage 30 of the manifest validator, whose message reads "HEAD ...
  differs from $.code.commitSha ... outside experiments/** (except experiments/_contract/**),
  docs/agent-runs/**, releases/**" (`experiments/_contract/validate-experiment-manifest.sh`
  line 313).
- **Occurrence.** Stage 3, 2026-11-28, clean clone at HEAD `e6f66a1`: every phase 16 evaluation was
  refused, because the phase 17 documentation commit changed `README.md`, `docs/**` and
  `reports/**`. An earlier occurrence on the G1 run led to the phase 16 re-pinning to `11874a9`
  (`reports/phase-16-results.md` section 10).
- **Fix (human decision, 2026-11-28).** Replay at the manifest's pinned commit, not at HEAD, and do
  not re-pin the manifests. In a throwaway clone, check out the last compatible commit (the latest
  commit `C` after `code.commitSha` with `git diff --no-renames --name-only <pin> C` empty outside
  `experiments/**`, `docs/agent-runs/**` and `releases/**`, and empty under
  `experiments/_contract/**`; the loop is in the README, Exercise 2), then run:

  ```text
  SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence \
  SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local \
  bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16
  ```

- **Stage 3 results.** `eval-er-gold`, `eval-factory-metrics` and `eval-graph-correctness` at
  `fc441b4`, and `eval-perf-elasticity` at `e3f7337`: `DONE status=PASSED`. `eval-retrieval` and
  `eval-answer-quality` are refused at KIND by design.
- **G7 input drift.** `eval-reproducibility` at `fc441b4`, with `datasets/downloads` linked in from
  the working repository (it is git-ignored and absent from a clone), was refused at VERIFY-INPUTS
  with code 2 and one error: the `deploy-records` tree `evidence:deploy/course` hashes to
  `2b950d9a…ff689`, pinned `418396df…41d4`. The deploy tree has grown to 25 records since the pin.
  This cannot be fixed without changing the evidence root or re-pinning, and neither is done. The
  frozen G7 record's `raw/SHA256SUMS` still verifies ([evaluation](evaluation.md) section 13.1).

### 4.9 Other recorded apply failures

| Evidence directory | Date | Cause, from `run.log` | Fix |
|---|---|---|---|
| `20261117T023727Z-db74100a779d` | 2026-11-17 | the EMR security configuration was rejected (400) before the account's EMR subscription was active; a bootstrap object upload was denied (403) by the bucket encryption policy; the DynamoDB `scholarchain-dev-RunLedger` table collided with a Phase 8 leftover | root activates the EMR subscription; repair-06 and repair-07; Phase 8 cleanup (phase 14 gate lines 13-19) |
| `20261118T222717Z-b35d515d7d1a` | 2026-11-18 | CloudWatch dashboard body rejected | repair-08 (phase 14 gate line 29) |
| `20261119T024418Z-d127e986f348`, `20261120T202324Z-44646716ecb6` | 2026-11-19, 2026-11-20 | EMR cluster went to TERMINATING during create (bootstrap timeout) | intra-cluster egress rules, phase 15 repair-03 (phase 15 gate line 15) |
| `20261118T220530Z-b35d515d7d1a`, `20261120T230625Z-c632fce8ce2d`, `20261120T230908Z-c632fce8ce2d` | 2026-11-18, 2026-11-20 | REFUSED: image for the planned commit not in ECR | run `scripts/package.sh course ... --execute` first |

## 5. Rollback

```text
bash scripts/rollback.sh course --outputs <outputs.json> --list
bash scripts/rollback.sh course --outputs <outputs.json> \
  --target scholarchain-course-api:<revision> --confirm-environment course
```

- **Executors.** `deploy-engineer` inside an active `/deploy` run, and `incident-responder` for
  every other rollback (agents.md section 5 routing notes and section 6; `.claude/commands/rollback.md`).
- **What it does.** It rolls the api ECS service back to an older ACTIVE task-definition revision
  whose image tag exists in ECR, then waits for steady state.
- **What it never does.** It never runs Terraform, deletes anything, or reads a secret.
- **Follow-up.** It prints the step the human must take next: plan and deploy the target commit, so
  that Terraform and the service agree again (`scripts/rollback.sh` lines 2-28).

**Real evidence: none.** `rollback.sh` has never been executed. No rollback directory exists under
the evidence root, and no phase record mentions a rollback run. It could not have done anything in
course, because the api ECS service was never created (`api_service=none` in every deploy). The
deploy failures above were all apply-time failures with no running service to restore; each was
fixed forward through a new plan. Earlier api revisions, for example `scholarchain-course-api:18`
from deploy `20261128T175930Z-3a04249993cb`, would be the candidate targets; whether they are
still ACTIVE was not checked (that needs `--list` against AWS).

## 6. Archiving evidence

```text
bash scripts/archive-evidence.sh --gather --env course --label <label> \
  [--plan-dir ...] [--deploy-dir ...] [--smoke-dir ...] [--pipeline-evidence ... (repeat)] \
  [--experiment-run experiments/<id>/runs/<run>] [--metrics-from <UTC> --metrics-to <UTC> --metrics-cluster-id j-...]
```

Executors: `deploy-engineer` and `experiment-engineer` (permission ask). The script writes
`<root>/archive/<env>/<UTC>-<label>/` with `INDEX.json`, then seals it into a `.tar.gz` with a
`.tar.gz.sha256` file. The CloudWatch export is read only and capped at 100 EMR metrics per
cluster (`scripts/archive-evidence.sh` lines 8-45).

Real archives under `$HOME/scholarchain-evidence/archive/course/`:

| Archive | Date | tar.gz sha256 | Source |
|---|---|---|---|
| `20261122T175956Z-exp-a-close-p15` | 2026-11-22 | `6fcd793f…d188c` (104 entries) | `experiments/phase-15-results.md` section 4.3 |
| `20261123T045420Z-exp-b-a1-p15` | 2026-11-23 | `8649563a…0808` (53 entries) | same |
| `20261123T183629Z-exp-b-a2-p15` | 2026-11-23 | `0aebd054…f289` (51 entries) | same |
| `20261128T225300Z-exp-a-a3-p15` | 2026-11-28 | `3894d874…5429b91` (32 entries) | `docs/agent-runs/phase-16/human-gate.md` line 149 |
| `20261128T225308Z-exp-a-a4-p15` | 2026-11-28 | `4f9730bf…5546d72` (77 entries) | same |

The most recent is the A4 archive. Each archive's `pipeline/1` is byte-identical to the imported
attempt directory (`experiments/phase-15-results.md` section 2.1). No deployment or smoke archive
was gathered with `--deploy-dir` or `--smoke-dir`. The deploy and smoke evidence stays in its
own directories.

## 7. Incident escalation

An incident is anything outside an active deployment that needs diagnosis, rollback or recovery.
It belongs to `incident-responder` (lifecycle L19, `/incident` and `/rollback`;
[docs/agents.md](agents.md) section 5), with reports under `docs/incidents/`. A console change is an
incident, not a fix (`CLAUDE.md`, "Invariants").

Stop and escalate to the human with `STATUS: BLOCKED-ON` (agents.md section 8) for:

- **Data destruction.** Explicit written approval naming the resources is required, and an agent
  never performs it.
- **Security changes.** IAM, KMS, security groups, public access, secrets, authentication, or MCP
  and permission widening.
- **Terraform.** Any `terraform apply` or `destroy`, and any deployment.
- **Expensive scale changes.** EMR capacity, ECS maximums, Neptune, OpenSearch, experiment
  concurrency, or model budgets.
- **Ambiguous ownership.**
- **An incident touching data integrity or security, or one that needs destructive recovery.**
- **A major dependency upgrade.**

No incident report exists yet: there is no `docs/incidents/` directory as of 2026-11-28.

## 8. Cleanup (human only)

The cleanup script is executor `human`, permission deny (agents.md section 6). It refuses to start
in an agent shell (`CLAUDECODE` set). Agents only list the affected resources and stop; this
document was written without running it.

**Phase 8 mode, real run on 2026-11-17.** This mode removes CLI-created resources named in a
config. Phase 14 used it to remove the Phase 8 leftovers before the first full apply (phase 14
gate line 19). Evidence `$HOME/scholarchain-evidence/cleanup/`:

| Directory | DONE line (account digits removed) |
|---|---|
| `dry-run-20261117T032034Z` | `mode=dry-run status=READY refusals=0 actions=0 objectsToDelete=0 aws_mutations=0` |
| `dry-run-20261117T032707Z` | `mode=dry-run status=READY refusals=0 actions=11 objectsToDelete=25597 aws_mutations=0` |
| `execute-20261117T032958Z` | `mode=execute status=REFUSED rc=2 aws_mutations=0`: "no confirmation within 120s; nothing was deleted" |
| `execute-20261117T033727Z` | `mode=execute status=COMPLETE actions=11 deletedObjects=25597 stillPresent=0` with a RunLedger table backup, `aws_mutations=36` |

Each run used the same `configSha256=a5d91906…59a7` and wrote `pre-inventory.txt`, and the execute
run also wrote `post-inventory.txt`.

**Terraform mode (final teardown).** Sequence (`infra/terraform/README.md` lines 336-347;
`scripts/lib/terraform-cleanup.sh` lines 6-51):

1. Set `settings.cleanup_mode = true` in `course.tfvars`, commit, run `plan.sh`, get the human's
   approval, and run `deploy.sh`. This turns deletion protection off and `force_destroy` on.
2. **Plan-only rehearsal.** Run the cleanup script with `--terraform-env course --backend-config <file>`
   and no `--execute`. It writes the pre-cleanup inventory (`terraform state list`) and the saved
   destroy plan with its sha256, and destroys nothing.
3. Execute with `--execute --plan-dir <dry-run dir> --approved-destroy-plan-sha256 <hex> --account
   <id> --region us-east-1 --preserved-evidence-archive <archive>` and a typed confirmation. It
   applies only the checksummed saved plan and never re-plans.
4. QueryAudit keeps deletion protection in every mode, so a reviewed change must remove it before
   the destroy can complete.

**Status.**

- Neither the plan-only rehearsal nor the Terraform-mode teardown has run. No `cleanup-terraform`
  directory exists under the evidence root.
- The planned cleanup date is after grading. No exact date is recorded in the repository.
- The resources carry `tag_expiration = "2026-12-31"` (`course.tfvars`).
- **Final state before cleanup (human decision, phase 17 stage 2).** `nat_mode = "single"` and
  `emr.cluster_enabled = true` stay in `course.tfvars` (lines 46 and 114) and are documented as the
  final state. The tfvars comment still says to return `nat_mode` to `"none"` after a run window.
  By the human's decision that is not done, and the NAT is removed by the final teardown instead.
- **What keeps costing money until the teardown.** The always-on baseline and the single NAT
  gateway. The NAT accrues an hourly charge plus a per-GB data-processing charge until cleanup,
  about 0.045 USD per hour plus data, or about 33 USD per month, by the repository's UNVERIFIED
  list-price estimate (`infra/terraform/README.md` line 93). That is not billed cost. Details are in
  [service limits](service-limits.md) section 9.
- **EMR.** The human confirmed on 2026-11-28 that no EMR cluster is running. With
  `cluster_enabled = true`, a later course plan adds a terminated cluster again (as in the phase 15
  recreations, `docs/agent-runs/phase-15/human-gate.md` line 40), so step 1 of the
  teardown (the `cleanup_mode` plan) must be read for an EMR add before approval.

## 9. Open findings from this work order

1. **Corrupt local git objects (human). Resolved.**
   - **What was found.** In the Windows checkout,
     `.git/objects/1d/f923b468fe5a86947a41cace64fd9a27fc70fe` failed to inflate ("incorrect header
     check"). It is the blob of
     `modules/spark/src/main/scala/scholarchain/spark/identity/IdentityResolution.scala` (introduced
     by `9c1424d`). A local `git clone` then checked out with "Clone succeeded, but checkout failed".
   - **Resolution.** The phase 17 human gate (`docs/agent-runs/phase-17/human-gate.md`, stage 2
     human checks) records that the human repaired the two corrupt blobs `1df923b4` and `28d4ad33`
     (for `IdentityResolution.scala` and `BridgeJob.scala`), that `git fsck` is clean, and that
     `main` is pushed. The stage 3 replays then ran in the clean clone `~/scholarchain-final` at
     `e6f66a1`.
   - **Later commit-object corruption.** Commit object `9749e5b8` became corrupt on the Windows
     disk after a clean clone had copied it intact. The same gate ("Storage incident during the
     final gate") records that the human repaired it by moving the corrupt objects aside to
     `../corrupt-objects`, and that the orchestrator observed `git fsck` rc=0 on the Windows
     repository on 2026-11-29.
2. **SHELLCHECK findings (experiment-engineer). Resolved as accepted cosmetic findings.** ShellCheck
   reported findings on 7 files:
   - `experiments/_eval/tests/test-run.sh`;
   - the `tools/test-tools.sh` files of `eval-er-gold`, `eval-factory-metrics`,
     `eval-graph-correctness`, `eval-perf-elasticity` and `eval-reproducibility`;
   - `experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh`.

   The stage 3 `check.sh --skip-sbt` run failed on these seven files. The human accepted the
   findings as cosmetic on 2026-11-28 (phase 17 stage 3 decision 1,
   `docs/agent-runs/phase-17/human-gate.md`); the files are not edited because frozen experiment
   approvals bind them. `scripts/check.sh` lists all seven with their accepted codes in
   `SC_ACCEPTED` (lines 100 to 106), and `check.sh --require-all-tools` passed in the CI final gate
   at `5f29c6d`. The four SC2100 hits in `experiments/eval-reproducibility/tools/test-tools.sh`
   (lines 17 to 20) are false positives on run-ID strings; ShellCheck's suggested `$((..))` rewrite
   would break them. The full local `check.sh` result is still **not obtained** (item 6).
3. **TERRAFORM-VALIDATE fails on the `/mnt/c` checkout (infra-engineer, informational).** See
   section 4.6. The configuration itself validates in a native clone.
4. **No release record (deploy-engineer).** `releases/` is empty.
5. **False ` D` lines in a Windows checkout (human, prerequisite).** A Windows clone made without
   `git config --global core.longpaths true` fails checkout on the long run-directory paths under
   `experiments/*/runs/*/raw/hadoop/reports/...`, and `git status` then lists those files as
   ` D` (deleted) with "Filename too long" warnings. These are not real deletions. Run
   `git config --global core.longpaths true` before `git clone` on Windows (section 1).
6. **Full local `check.sh` not obtained: on-disk corruption, hardware question unresolved (human).** On 2026-11-28/29 the full
   `bash scripts/check.sh` at `91137e7` in the WSL clean clone failed 11 gates because of silent
   on-disk corruption, not code. 5 of the 2001 clone files (`experiments/README.md`,
   `experiments/_contract/lib/manifest-rules.jq`, `run-record-rules.jq`, `schema-subset.jq`, and
   `experiments/_contract/examples/query-load.pending.json`) no longer matched their git blobs,
   although they had passed at the earlier `--skip-sbt` run. The sbt launcher's cached jars failed
   with `NoClassDefFoundError: sbt/internal/util/Terminal$` after an earlier passing
   `sbt clean check`. On the Windows disk one git object (commit `9749e5b8`) became corrupt after a
   clean clone had copied it intact. The 5 evidence-archive digests and the 6 local `SHA256SUMS`
   files verified. The local result is recorded as "not obtained". The hardware question is
   unresolved (human-reported, 2026-11-29): two scheduled memory-test runs logged no result, and
   the second ended in a shutdown; chkdsk C: is clean; the SSD reports healthy. Protections in
   place: the repository is verified on origin, `git fsck` runs before every push, and the final
   gate runs in CI on a GitHub-hosted runner. The CI final gate
   (`.github/workflows/final-gate.yml`) passed at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`,
   run <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410> (human-reported);
   it is the clean-checkout result.
