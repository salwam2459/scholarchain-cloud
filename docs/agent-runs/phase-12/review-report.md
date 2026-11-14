# Phase 12: review report

This file holds the code-reviewer verdicts and findings for the three Phase 12 review rounds, verbatim. The orchestrator assembled it and changed nothing inside the reports.

| Round | Scope | Verdict | Findings |
|---|---|---|---|
| 1 | infra-engineer initial L15 diff (`infra/terraform/**`, `scripts/**`) | REQUEST_CHANGES | 0 critical, 5 major (M1-M5), 5 minor (m1-m5) |
| 2 | After repair-01 | REQUEST_CHANGES | M2-M5 and m1-m5 verified fixed; M1 partly fixed; 1 new major (N1), 4 new minor (N2-N5) |
| 3 | After repair-02 | APPROVE | N1-N5, R-a and R-b verified fixed; 4 new minor, all accepted by the human as residual risks (see `human-gate.md`) |

Orchestrator check of the write scope. The reviewer has no git access, so the orchestrator ran `git status --short` and `git diff --quiet HEAD -- scripts/run-bounded-pipeline.sh infra/terraform/modules/serving-tables/iam.tf` after rounds 2 and 3.
- Every change was under `infra/**` and `scripts/**`.
- Both named files were unchanged from HEAD.

---

## Round 1: code-reviewer report (verbatim)

## Phase 12 review of infra-engineer's L15 diff: REQUEST_CHANGES

I found no critical findings, 5 major and 5 minor. The biggest problem is the optional deployment role. If a human turns it on, it can make itself an account administrator. The other majors are a cleanup mode whose `--execute` cannot succeed, deploy gates that read unprotected side files, a persistent environment that allows a plaintext-HTTP API, and a course configuration that will overrun the 25 USD budget.

All Phase 12 changes are under `infra/terraform/**` and `scripts/**`, both owned by infra-engineer. Git status shows `run-bounded-pipeline.sh` and `serving-tables/iam.tf` unchanged. I could not diff `cleanup.sh` against HEAD; its only Terraform-mode text is the dispatch block (lines 134-144) and the usage text (lines 117-121).

### Checked and correct
- **Names match the code.**
  - The five vector index keys and the `SCHOLARCHAIN_*` variable names match `scholarchain-defaults.conf`.
  - The DynamoDB key schemas match `Tables.scala` and the smoke test.
  - The Neptune endpoint format `https://host:port` matches `NeptuneData.client`.
  - The container user 10001 matches `build.sbt`.
- **The agent's context claims hold.**
  - Only one `main` exists (`EmbeddingIngestion`). There is no HTTP server, so the API service is rightly off.
  - No application SQS matches Phase 8 decision 2. OpenSearch unused matches Phase 7 decision 1.
  - Job registry PITR is off: the stack does not pass the variable, so the default `false` applies (Phase 11 decision 7).
  - `VERIFY-ME` fails the engine-version check in `neptune/variables.tf:12-15`, so a plan fails until a real version is set. This is intentional and documented.
- **Provider pins.** Exact `= 6.73.0` in the roots, module ranges `>= 6.0.0, < 7.0.0`, and lock files with all-platform `zh:` hashes.
- **Saved-plan deploy.** `deploy.sh` compares `plan.tfplan` against the human-approved sha256 and applies only that saved file.

### Findings
- **[major] `infra/terraform/modules/identity/main.tf:315-378` – deployer role escalates to full admin.**
  - Failing input: `TF_VAR_deployer_trusted_principal_arns='["arn:aws:iam::<acct>:role/Human"]'`.
  - The role gets PowerUserAccess (which includes `sts:*`) plus `iam:AttachRolePolicy`, `PutRolePolicy`, `DeleteRolePolicy`, `UpdateAssumeRolePolicy`, `CreateRole` and `PassRole` on `role/${prefix}-*`. There is no `iam:PolicyARN` condition, no permissions boundary, and no `iam:PassedToService` on PassRole.
  - The role's own name, `${prefix}-deployer` (line 317), matches that prefix. It can delete its own deny policy (lines 365-370), attach `AdministratorAccess` to itself, and drop the MFA condition. Or it can create `${prefix}-x` with AdministratorAccess and assume it.
  - The comment at lines 312-314 says the prefix limits IAM writes, which is false. The phase's least-privilege deployment requirement is not met.
  - Fix: require a permissions boundary on create/put/attach, constrain `iam:PolicyARN`, exclude the deployer role from its own resources, and add `PassedToService`.
  - Owner: infra-engineer.
- **[major] `scripts/lib/terraform-cleanup.sh:86-93,132` – cleanup `--execute` always refuses.**
  - `--execute` runs a new `plan -destroy -out` and requires its sha256 to equal the one from the dry run. Terraform plan files are not byte-stable: the plan records a timestamp and the zip entries carry the creation time. This is Terraform behaviour, not visible in the repo.
  - Failing input: dry run, then `--execute --approved-destroy-plan-sha256 <dry-run sha>`. The result is "plans differ" every time.
  - Impact: the course cleanup mode cannot complete, which invites ad hoc destruction.
  - Fix: `--execute` should take the dry run's evidence directory and apply that saved `destroy.tfplan`.
  - Owner: infra-engineer.
- **[major] `scripts/deploy.sh:95-109` (also line 136) – deploy gates read unprotected side files.**
  - The dirty-tree, git SHA, image tag and stateful-change gates read `metadata.txt` and `summary.txt`. The checksum covers only `plan.tfplan`, so these text files are not protected.
  - Failing input: a plan made with `--allow-dirty`, or one that replaces `aws_s3vectors_index`, then editing `dirty=0` or `stateful_replace_or_delete=0`. Deploy then passes without `--accept-stateful-changes`.
  - Fix: recompute the summary and the facts from `terraform show -json "$plan_dir/plan.tfplan"` after the checksum matches.
  - Owner: infra-engineer.
- **[major] `infra/terraform/modules/compute/main.tf:207-232` with `modules/stack/main.tf:56-69` and `environments/prod/prod.tfvars` – plaintext API in a persistent environment.**
  - Failing input: `prod.tfvars` with `api_service_enabled = true`, no `certificate_arn`, and `alb_ingress_cidrs = ["0.0.0.0/0"]`.
  - Port 80 then forwards to the API, and the shared `SCHOLARCHAIN_API_KEY` travels in cleartext over the internet.
  - No precondition requires HTTPS when `environment_kind = "persistent"`. The README's HTTP justification (line 158) covers only the course environment.
  - Owner: infra-engineer.
- **[major] `infra/terraform/environments/course/course.tfvars:26-38,56-62` – course setup exceeds its own budget.**
  - It runs one NAT gateway (`nat_mode = "single"`) plus a Neptune Serverless writer at `min_ncu = 1` around the clock, with a `limit_usd = 25` budget.
  - At public list prices, which I could not verify from the repo, the NAT alone is about 33 USD a month and Neptune at 1 NCU is about 115 USD a month. The 25 USD bound is exceeded within days, and the budget only sends alerts.
  - The "Phase 4 decision 2" cited at line 29 does not exist. The 25 USD figure appears only in Phase 8's human gate, line 89.
  - Owner: infra-engineer.
- **[minor] `scripts/cleanup.sh:142` with `scripts/lib/terraform-cleanup.sh:60,68,88-109` – errors ignored inside `tc_main`.**
  - `tc_main ... || tc_rc=$?` turns off `set -e` for the whole function.
  - If `terraform show -json` fails, `destroy-plan.json` is empty. jq then prints nothing and exits 0, so the run reports zero refusals and `DONE ... status=READY`, even for `environment_kind = persistent`.
  - `--execute` is still refused, because the empty plan region fails the checks at lines 110 and 134.
  - Owner: infra-engineer.
- **[minor] Phase 12 cites human decisions that do not say what is claimed (`operational-tables/main.tf:16-20`, `foundation/main.tf:10`, `README.md:92,153`).**
  - "Phase 9 human decision 8" is cited for the AWS-owned key. Decision 8 is about affiliation limits; the AWS-owned key decision is 12 and covers only the audit table. Using it for the five new operational tables was never decided by the human.
  - QuerySession PITR off cites Phase 11 decision 7, which covers only the job registry.
  - "ResearcherMetricCache not implemented (Phase 7 decision 2)" leaves out the Phase 9 decision 3 reversal.
  - So the agent's tfsec "false positive" for DynamoDB is only partly supported.
  - Owner: infra-engineer.
- **[minor] `scripts/smoke-test.sh:11-12` against lines 39-46 and 99 – documented options do not exist.** The header documents `--expect-*` options; there are none, and `1024 cosine float32` is hardcoded. Owner: infra-engineer.
- **[minor] `scripts/package.sh:14,100-104` – registry token is stored on disk.** The header says the token is "never printed or stored". In fact `docker login` writes it to `~/.docker/config.json`, and a failed push exits at line 103 before the logout at line 104. Owner: infra-engineer.
- **[minor] The cluster is not terminated on every outcome (`emr/main.tf:7`, `workflow/main.tf:8,70`).**
  - The comments say "terminates the cluster in every outcome", but an execution-level timeout or abort skips the Catch path.
  - The course timeout (`pipeline_timeout_seconds` 10800) is shorter than create (3600) plus two steps (2×3600) plus terminate (1800).
  - Only the idle timeout and the max-lifetime halt act as backstops.
  - Owner: infra-engineer.

### Risks I could not verify from the repo
- The prod vector bucket uses `aws:kms`, and the data key policy (`foundation/main.tf:26-56`) has no S3 Vectors service principal. Background indexing may fail.
- In prod, the KMS keys and S3 buckets have no `prevent_destroy`. A human destroy would schedule the data key for deletion.
- The import ID formats for S3 Vectors are marked UNVERIFIED by the agent.
- I have not seen the agent's report, so its tfsec "false positive" list is not verified; I checked only the README's exceptions table.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 12 (L14) review of infra-engineer Phase 12 diff (L15): infra/terraform/** and scripts/**
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] infra/terraform/modules/identity/main.tf:315-378 - TF_VAR_deployer_trusted_principal_arns non-empty - deployer (named ${prefix}-deployer, matching role/${prefix}-*) can AttachRolePolicy AdministratorAccess to itself or a new prefix role (no PolicyARN condition, no permissions boundary, PassRole without PassedToService, DeleteRolePolicy removes its own deny); full account admin - owner: infra-engineer
  - [major] scripts/lib/terraform-cleanup.sh:86-93,132 - dry run then --execute with the printed sha - execute re-plans and requires a byte-identical plan file; Terraform plan files are not byte-stable, so the cleanup can never execute - owner: infra-engineer
  - [major] scripts/deploy.sh:95-109,136 - edit plan-dir metadata.txt dirty=0 or summary.txt stateful_replace_or_delete=0 - dirty-plan and stateful-replacement gates bypassed; side files are not covered by the approved checksum; recompute from show -json of plan.tfplan - owner: infra-engineer
  - [major] infra/terraform/modules/compute/main.tf:207-232 (stack/main.tf:56-69, prod.tfvars) - prod api_service_enabled=true, no certificate_arn, alb_ingress_cidrs 0.0.0.0/0 - shared API key sent over public plaintext HTTP; no persistent-env HTTPS precondition - owner: infra-engineer
  - [major] infra/terraform/environments/course/course.tfvars:26-38,56-62 - course plan as committed - always-on single NAT plus Neptune at 1 NCU exceed the 25 USD budget within days (list prices not verifiable in repo); line 29 cites a non-existent Phase 4 decision - owner: infra-engineer
  - [minor] scripts/cleanup.sh:142 with scripts/lib/terraform-cleanup.sh:60,68,88-109 - terraform show -json fails - errexit is off inside tc_main; empty plan JSON gives zero refusals and dry-run READY even for a persistent env (execute still refused by the region checks at lines 110 and 134) - owner: infra-engineer
  - [minor] infra/terraform/modules/operational-tables/main.tf:16-20, modules/foundation/main.tf:10, infra/terraform/README.md:92,153 - n/a - wrong human-decision citations (Phase 9 decision 12, not 8, AWS-owned key for the audit table only; Phase 11 decision 7 is job registry only; Phase 9 decision 3 reversed Phase 7 decision 2); tfsec DynamoDB justification only partly supported - owner: infra-engineer
  - [minor] scripts/smoke-test.sh:11-12 - --expect-* options - documented options do not exist; index spec hardcoded at line 99 - owner: infra-engineer
  - [minor] scripts/package.sh:14,100-104 - docker push fails - ECR token stays in ~/.docker/config.json, contrary to the "never stored" header - owner: infra-engineer
  - [minor] infra/terraform/modules/emr/main.tf:7, modules/workflow/main.tf:8,70 - execution-level timeout (10800 s, shorter than the state timeouts added up) or abort - transient cluster not terminated by the state machine; only idle and max-lifetime backstops - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Read every listed Terraform and script file. Checked against modules/core scholarchain-defaults.conf, modules/storage Tables.scala, EntityLinkCacheTable.scala, NeptuneData.scala, modules/services api-example.conf, build.sbt, .gitignore, guard-dangerous.sh, and the human-gate files for phases 4, 8, 9 and 11. Confirmed: provider pins; required tags; budget; at least 2 AZs and a data tier with no internet route; SG-to-SG chaining; ECR IMMUTABLE with scan on push; bounded ECS, EMR and Neptune limits; five indexes and DynamoDB tables matching the code; job registry PITR off; Neptune VERIFY-ME fails validation by design; no HTTP main; no application SQS; OpenSearch unused; executors consistent with docs/agents.md section 6.
ASSUMPTIONS: Terraform plan files embed a creation timestamp (Terraform behaviour, not visible in the repo). AWS list prices are approximate public figures. The changed-file set is the git status in the work order. cleanup.sh's Phase 8 mode is assumed unchanged apart from the dispatch block (no HEAD diff available).
RISKS: Prod data KMS key policy has no S3 Vectors service principal for an aws:kms vector bucket (unverified). Prod KMS keys and S3 buckets have no prevent_destroy. S3 Vectors import ID formats are unverified. The agent's tfsec report was not provided to the reviewer.
MANUAL ACTION REQUIRED: Do not set TF_VAR_deployer_trusted_principal_arns until the deployer finding is fixed.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: infra-engineer repairs the major findings; code-reviewer re-review; human plan review
```

---

## Round 2: code-reviewer re-review after repair-01 (verbatim)

## Phase 12 re-review after infra-engineer repair-01: REQUEST_CHANGES

Nine of the ten findings are fixed, and one new major remains. M1 is only partly fixed: the new workload boundary allows `iam:PassRole` on `"*"`. The deployer can therefore still run code as roles in the account that the boundary does not cover. M2–M5 and m1–m5 hold against the current files, plus four new minors.

### Status of each finding
- **M1 (deployer escalation): partly fixed.**
  - Holds:
    - `CreateRole`, `PutRolePolicy`, `DeleteRolePolicy`, `DetachRolePolicy` and `PutRolePermissionsBoundary` are conditioned on `iam:PermissionsBoundary` (identity `main.tf` 400-409).
    - `AttachRolePolicy` also has an `iam:PolicyARN` allowlist (411-426).
    - The deployer cannot change itself or the boundary, including through `CreatePolicyVersion` or `SetDefaultPolicyVersion` (470-478).
    - `DeleteRolePermissionsBoundary` is denied (480-485).
    - `PassRole` is limited to prefix roles and five services (450-460).
    - Lambda tricks are closed, because `lambda.amazonaws.com` is not a pass target.
    - A broad `<prefix>-*` customer policy is still capped by the boundary.
    - The boundary itself grants no `sts:AssumeRole` and no IAM writes beyond `PassRole` and `CreateServiceLinkedRole`.
    - All 8 workload roles carry the boundary (grep confirmed).
  - New gap: the boundary's `iam:PassRole` on `"*"` (finding 1 below).
- **M2 (cleanup re-plans on `--execute`): fixed.** `--execute` copies the dry run's saved `destroy.tfplan`, checks its sha256 against the approval, recomputes refusals from `show -json` of that copy (fails closed), and applies only that copy (`terraform-cleanup.sh` 134-191).
- **M3 (deploy gates read side files): fixed.**
  - `deploy.sh` copies the plan, checks the sha256 and derives every gate from `show -json` of the copy (lines 101-145).
  - `plan.sh` exports `TF_VAR_source_git_sha` and `TF_VAR_source_git_dirty` (91-93); both are required root variables.
  - In a persistent environment a stateful replace or delete is refused with no override.
- **M4 (plaintext API in prod): fixed.** Persistent plus API now requires `certificate_arn`; an enabled API needs at least one CIDR; plaintext HTTP may not be open to `0.0.0.0/0` (`stack/main.tf` 70-81). A residual bypass is finding 5.
- **M5 (course over budget): fixed.**
  - Course defaults to `nat_mode = "none"` and `neptune.enabled = false`; a persistent environment requires Neptune enabled.
  - The budget citation now points to the Phase 8 gate.
  - The disabled-Neptune path is handled in the endpoint, policies, alarms and smoke test.
- **m1 (errors ignored in `tc_main`): fixed.** `cleanup.sh:144` calls `tc_main` as a plain command, and each step checks its own result.
- **m2 (citations): fixed.** The AWS-owned key and QuerySession PITR choices are now marked PROPOSED, with correct citations.
  - The pre-existing Phase 9 serving-tables comments still say "decision 8". That does not matter: those files were accepted in Phase 9 and now carry no new decision.
- **m3 (smoke-test options): fixed.** The `--expect-*` options are implemented and validated.
- **m4 (ECR token on disk): fixed.** `package.sh` uses a temporary `DOCKER_CONFIG` with mode 700, and an EXIT trap logs out and deletes it.
- **m5 (cluster not terminated on timeout): fixed for timeouts.**
  - A precondition now covers the longest path, and loaders are bounded (CountLoaders and CheckLoaderBound).
  - The abort path still has no automatic terminate. I accept that as documented, because both backstops end the cluster after the longest path to terminate: idle timeout 1800 s, and max-lifetime 180 min (course) and 240 min (prod). That path is 7800 s in course and 12600 s in prod.
- **Extra (S3 Vectors KMS grant): present.** `indexing.s3vectors.amazonaws.com` is granted `kms:Decrypt` with an `aws:SourceAccount` condition, only when the vector bucket uses `aws:kms`. The principal name is marked UNVERIFIED.

### New findings
1. **[major] `infra/terraform/modules/identity/main.tf:339` – boundary allows `iam:PassRole` on `"*"`.**
   - The boundary also allows `ecs:RunTask`, `ec2:*` and `elasticmapreduce:*` (336-337). None of these is limited to prefix roles.
   - Failing input, all steps allowed by the deployer's own policy:
     1. Create `${prefix}-x` with the boundary attached and a trust policy naming the deployer (400-409).
     2. Give it an inline policy with `iam:PassRole *`, `ecs:RunTask`, `ec2:RunInstances` and `elasticmapreduce:RunJobFlow`.
     3. Assume it (PowerUserAccess allows `sts:AssumeRole`).
     4. From that role, do one of: `ecs:RunTask` with `overrides.taskRoleArn` set to any account role trusting `ecs-tasks`; `ec2:RunInstances` with any existing instance profile; or `RunJobFlow` with any EMR roles.
   - Impact: code runs as roles outside the boundary, which defeats the M1 fix.
   - Fix: limit the boundary's `PassRole` to `role/${prefix}-*` with `iam:PassedToService`.
   - Owner: infra-engineer.
2. **[minor] `infra/terraform/modules/identity/main.tf:366-368,437,444-447` – prefix wildcards overlap across environments.**
   - Failing input: two environments where one name is a prefix of the other, for example `prod` and `prod-eu`. The deployer of `scholarchain-prod` matches `scholarchain-prod-eu-*`.
   - It can `CreatePolicyVersion` and `SetDefaultPolicyVersion` on `scholarchain-prod-eu-workload-boundary`, and `UpdateAssumeRolePolicy` on `scholarchain-prod-eu-deployer`, which has no condition. The deny at 477 covers only its own deployer ARN and its own boundary ARN.
   - Impact: the other environment's boundary can be widened, then its deployer assumed, giving unbounded roles.
   - Fix: deny on `*-workload-boundary` and `*-deployer`, or validate that environment prefixes cannot overlap.
   - Owner: infra-engineer.
3. **[minor] `infra/terraform/modules/stack/main.tf:153,167-168` with `environments/course/course.tfvars:60-63` – turning Neptune off unprotects everything.**
   - Failing input: setting `neptune.enabled = false` after a load window.
   - This requires `cleanup_mode = true`, which also turns off DynamoDB deletion protection and turns on `force_destroy` for S3, the vector bucket and ECR, for the whole environment, including the imported Phase 8 vectors and RunLedger. It also sets `skip_final_snapshot`.
   - Impact: the routine cost cycle exposes all data to deletion.
   - Fix: give Neptune its own deletion-protection and snapshot setting.
   - Owner: infra-engineer.
4. **[minor] `infra/terraform/modules/workflow/main.tf:41,59` – timeout precondition ignores terminate retries.**
   - The precondition counts terminate once (1800 s). The real terminate path can take `(max_retries + 1) × 1800` plus backoff.
   - Failing input: `max_retries = 5`, `step_timeout_seconds = 9000`, `pipeline_timeout_seconds = 28800`, `max_loader_tasks = 0`.
   - The precondition needs 21600 s and passes, but the failure-path terminate can run to 1800 + 18000 + 10800 = 30600 s. The execution timeout then fires before terminate completes.
   - The current course and prod values are within bounds.
   - Owner: infra-engineer.
5. **[minor] `infra/terraform/modules/stack/main.tf:78-81` – the "not open to the world" check compares one exact string.**
   - Failing input: `alb_ingress_cidrs = ["0.0.0.0/1", "128.0.0.0/1"]` in an ephemeral environment without a certificate.
   - Impact: a plaintext HTTP listener open to the whole internet passes the check.
   - Fix: reject any prefix length below a set bound, not just the literal `0.0.0.0/0`.
   - Owner: infra-engineer.

### Human running Terraform directly in prod
This is not a finding, but a residual risk for the human. A direct `terraform destroy`, or a replacement outside `deploy.sh`, is blocked for Neptune and DynamoDB by deletion protection. It is blocked for non-empty S3 buckets and ECR by `force_destroy` / `force_delete` being off. KMS key deletion can be cancelled within 30 days. The five vector indexes have no protection: Terraform would delete them and their vectors permanently, and they can only be rebuilt by paying again for embedding.

### Not verified
I could not confirm the write scope or that `run-bounded-pipeline.sh` and `serving-tables/iam.tf` are unchanged from HEAD, because I have no git access. Globbing `infra/` shows only Terraform files, and `iam.tf` reads identically to my first review. Please run `git status` and `git diff --stat HEAD -- scripts/run-bounded-pipeline.sh infra/terraform/modules/serving-tables/iam.tf` to confirm.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 12 (L14) re-review after infra-engineer repair-01 (M1-M5, m1-m5, regressions)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] infra/terraform/modules/identity/main.tf:339 - deployer creates bounded ${prefix}-x with inline iam:PassRole * plus ecs:RunTask/ec2:RunInstances/RunJobFlow, assumes it, runs a task or instance with any existing non-prefix role - boundary PassRole on "*" lets code run under unbounded roles; M1 escalation not closed - owner: infra-engineer
  - [minor] infra/terraform/modules/identity/main.tf:366-368,437,444-447 - environments "prod" and "prod-eu" in one account - prod deployer can widen scholarchain-prod-eu-workload-boundary and retrust scholarchain-prod-eu-deployer (no condition on UpdateAssumeRolePolicy) - owner: infra-engineer
  - [minor] infra/terraform/modules/stack/main.tf:153,167-168; environments/course/course.tfvars:60-63 - neptune.enabled=false after a load window - needs cleanup_mode=true, which unprotects every table, bucket, vector bucket and ECR, and skips the Neptune final snapshot - owner: infra-engineer
  - [minor] infra/terraform/modules/workflow/main.tf:41,59 - max_retries=5, step 9000, pipeline 28800, max_loader_tasks 0 - precondition passes at 21600 s but the failure-path terminate can take 30600 s; execution timeout cuts the terminate - owner: infra-engineer
  - [minor] infra/terraform/modules/stack/main.tf:78-81 - alb_ingress_cidrs ["0.0.0.0/1","128.0.0.0/1"], no certificate, ephemeral - plaintext listener open to the whole internet passes the guard - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: M2, M3, M4, M5 and m1-m5 verified fixed in the current files. M1 partly fixed (see finding 1). Abort-path residual accepted as documented: idle 1800 s and max-lifetime 180/240 min both exceed the longest path to terminate (7800/12600 s). Phase 9 "decision 8" comments in serving-tables are pre-existing and carry no new decision; not blocking. S3 Vectors KMS grant present and conditional.
ASSUMPTIONS: iam:PermissionsBoundary is evaluated on PutRolePolicy, DeleteRolePolicy, DetachRolePolicy and AttachRolePolicy (AWS documents this; the agent marks it UNVERIFIED). The S3 Vectors indexing principal name is unverified.
RISKS: The five vector indexes have no deletion protection outside deploy.sh (a direct human destroy loses the vectors). AmazonEMRServicePolicy_v2 actions may fall outside the boundary's service list (agent-flagged UNVERIFIED). PowerUserAccess still lets the deployer read any Secrets Manager value. Write scope and HEAD-unchanged files not verifiable without git.
MANUAL ACTION REQUIRED: Orchestrator: run git status and git diff --stat HEAD for scripts/run-bounded-pipeline.sh and infra/terraform/modules/serving-tables/iam.tf. Do not enable the deployer role until finding 1 is fixed.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: infra-engineer repair-02 (finding 1 required; minors recommended), then code-reviewer re-review, then human plan review
```

---

## Round 3: code-reviewer re-review after repair-02 (verbatim)

## Phase 12 re-review after infra-engineer repair-02: APPROVE

All seven repair items (N1–N5, R-a, R-b) hold against the current files. No critical or major finding remains, and I found four new minors. One needs your explicit acceptance in the human gate before anyone uses the deployer role: keeping PowerUserAccess on that role (finding 1).

### Status of each item
- **N1 (boundary PassRole on `"*"`): fixed.**
  - The boundary's general allow no longer contains `iam:PassRole` (`identity/main.tf` 329-339).
  - PassRole is now allowed only for `role/<prefix>-*`, and only to the five services that run them (347-357).
  - Instance-profile hand-off is denied (372-377), and passing any environment's deployer role is denied (379-384).
  - The boundary's `GetSecretValue` is limited to the API key ARN (360-368).
  - EC2 launch templates and RunInstances still require PassRole, so a bounded role cannot launch them with a role outside the prefix.
  - CloudFormation, CodeBuild, Glue, Lambda and SSM are not in the boundary, so bounded roles cannot use them.
  - What remains is through PowerUserAccess on the deployer itself (finding 1).
- **N2 (prefix overlap across environments): fixed.**
  - Environment names now match `^[a-z][a-z0-9]{1,15}$` in `stack/variables.tf:13` and `deploy-common.sh:46`.
  - Because the `-` delimiter is required, `scholarchain-prod-*` cannot match `scholarchain-prod2-…`, so "prod" vs "prod2" is safe.
  - The `DenySelfAndBoundaryChanges` statement (519-526) also covers `scholarchain-*-deployer` and `scholarchain-*-workload-boundary` for every environment.
- **N3 (Neptune toggle needed cleanup mode): fixed.**
  - Neptune deletion protection is `protect && neptune.deletion_protection` (stack:172).
  - Final snapshots are skipped when `cleanup_mode || !final_snapshot` (stack:173).
  - The persistent-environment precondition requires both settings on (stack:65).
  - Closing a course window with `enabled = false` creates a stateful delete. `deploy.sh` allows it in an ephemeral environment only with `--accept-stateful-changes N` (line 143), and always refuses it in a persistent one (line 142).
  - The fixed snapshot name is finding 3.
- **N4 (timeout arithmetic ignored terminate retries): fixed.**
  - Terminate is now bounded independently: 1 retry, a 1200 s timeout, and a worst case of 2×1200 + 30 = 2430 s (`workflow/main.tf` 38-45, 63).
  - The precondition is at 334-336.
  - Course: 1800 + 6000 + 2430 + 3600 = 13830 s, within 14400. Prod: 1800 + 10800 + 2430 + 10800 = 25830 s, within 28800.
- **N5 (plaintext listener CIDR check): fixed.**
  - Every plaintext-listener CIDR must have a prefix length of at least `plaintext_min_prefix_length` (default 24, range 8..32) (stack:78-85, variables:351-360).
  - The network module accepts IPv4 CIDRs only (`network/variables.tf:56`).
- **R-a (vector destroy protection): fixed.**
  - The bucket and the indexes each have a `this` and a `protected` copy selected by count/for_each; only `protected` has `prevent_destroy` (vectors 38-114). The stack sets protection for persistent environments (stack:140).
  - The course import targets `aws_s3vectors_vector_bucket.this[0]` and `aws_s3vectors_index.this[each.key]` (imports.tf 54, 60). Those are the unprotected copies that exist in course.
  - The outputs resolve in both modes through `one(concat(...))` and `merge(...)`.
- **R-b (deployer reading secrets): fixed as written.** The deployer is denied `GetSecretValue`, `BatchGetSecretValue`, and `kms:Decrypt` via Secrets Manager (554-571). An indirect path remains (finding 2).

### New findings
1. **[minor, needs your acceptance] PowerUserAccess still lets the deployer run code as roles outside this project.**
   - Files: `infra/terraform/modules/identity/main.tf:440-444`; the claim at 343-346 also overstates the boundary.
   - PowerUserAccess allows several actions that run code under a role already attached to a resource, without needing PassRole:
     - `lambda:UpdateFunctionCode` on an existing function
     - `codebuild:StartBuild` with a buildspec override
     - `ssm:SendCommand` to existing instances
     - `elasticmapreduce:AddJobFlowSteps` on an existing cluster
   - The boundary's own `elasticmapreduce:*` on `"*"` allows the same EMR step path for bounded roles.
   - Failing input: any such resource already in the account that carries a role outside the prefix. The code then runs with that role's rights.
   - This repo creates no such resources, so it only matters if other projects share the account.
   - The comment at 343-346 says a bounded role "can never launch anything with a role outside the prefix". That is not true for EMR steps on existing clusters.
   - Fix options: replace PowerUserAccess with service-scoped statements and scope the boundary's EMR and ECS actions to the prefix, or record the risk as accepted.
   - Owner: infra-engineer.
2. **[minor] `infra/terraform/modules/identity/main.tf:554-571` with the api task definition – the API key can still be read indirectly.**
   - Failing input: the deployer calls `ecs:RunTask` on the api task definition with a command override that prints the environment.
   - The execution role injects `SCHOLARCHAIN_API_KEY` into the container, and the deployer can read it back with `logs:GetLogEvents`.
   - Impact: the shared API key is exposed, despite R-b. This applies only to that one secret, and only to the human who assumes the deployer role.
   - Owner: infra-engineer.
3. **[minor] `infra/terraform/modules/neptune/main.tf:125` – fixed final snapshot name.**
   - Failing input: prod deletes its Neptune cluster a second time.
   - The final snapshot is always named `${identifier}-final`, so the second delete fails with "snapshot already exists". It fails closed (no data loss), but blocks the delete.
   - Fix: add a suffix to the name.
   - Owner: infra-engineer.
4. **[minor] `infra/terraform/modules/workflow/main.tf:96-97` – a timed-out cluster creation is never terminated.**
   - Failing input: `createCluster.sync` hits its 1800 s timeout after the cluster was actually created.
   - The Catch goes straight to `PipelineFailed`, with no terminate step.
   - The idle-timeout and max-lifetime limits still stop the cluster, so this is covered the same way as the abort path, which I accepted earlier.
   - Owner: infra-engineer.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 12 (L14) re-review after infra-engineer repair-02 (N1-N5, R-a, R-b, regressions)
VERDICT: APPROVE
FINDINGS:
  - [minor] infra/terraform/modules/identity/main.tf:440-444 (and claim at 343-346) - an existing Lambda, CodeBuild project, EC2 instance with an instance profile, or EMR cluster holding a role outside the prefix - PowerUserAccess (and the boundary's elasticmapreduce:* on *) lets code run under that role without PassRole - human acceptance needed - owner: infra-engineer
  - [minor] infra/terraform/modules/identity/main.tf:554-571 - deployer RunTask of the api task definition with a command override that prints the environment - API key shown in CloudWatch logs despite the secret-read deny - owner: infra-engineer
  - [minor] infra/terraform/modules/neptune/main.tf:125 - second deletion of the prod Neptune cluster - fixed final snapshot name already exists; delete fails (fails closed) - owner: infra-engineer
  - [minor] infra/terraform/modules/workflow/main.tf:96-97 - createCluster.sync times out after the cluster exists - no terminate on that Catch path; idle timeout and max-lifetime still stop the cluster - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: N1, N2, N3, N4, N5, R-a and R-b verified in current files (line references above). Environment-name prefix overlap is impossible under the new regex (the "-" delimiter is required). Timeout arithmetic rechecked: course 13830 <= 14400, prod 25830 <= 28800. Vector import addresses match the course this-copies; outputs resolve in both modes. Neptune window close is allowed only in ephemeral environments with --accept-stateful-changes.
ASSUMPTIONS: Write scope and HEAD-unchanged files (run-bounded-pipeline.sh, serving-tables/iam.tf) are left to the orchestrator's git check, as stated in the work order. iam:PermissionsBoundary evaluation on Put, Delete, Detach and AttachRolePolicy is as AWS documents it (marked UNVERIFIED by the agent).
RISKS: Other prod stateful resources (S3 buckets, DynamoDB, KMS keys) rely on deletion protection, force_destroy=false, and the KMS deletion window instead of prevent_destroy. The EMR v2 managed-policy coverage by the boundary is unverified until a real run. The S3 Vectors indexing principal name is unverified.
MANUAL ACTION REQUIRED: Human: record acceptance of finding 1 (PowerUserAccess confused-deputy reach) in human-gate.md before setting TF_VAR_deployer_trusted_principal_arns. Orchestrator: confirm write scope with git.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: Human plan review and phase 12 human gate
```

---

## L01 guard hook review: code-reviewer report on factory-engineer's change (contract block verbatim)

This review is separate from the three L15 rounds. It covers the factory-engineer guard fix that the human ordered in prompt 3. The reviewer's prose body gave the same findings in more detail. It describes each failing input by shape, not as a ready-to-run bypass string, because an earlier attempt at the report was stopped by a safety classifier. The contract block follows.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 12 (L14) read-only review of factory-engineer L01 change to guard-dangerous.sh, validate-agent-files.sh, tests/guard-dangerous.test.sh
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [critical] .claude/hooks/guard-dangerous.sh:516,845-850,864-870,914-923 - data heredoc (cat/tee) whose output goes to a process substitution running a bare shell - heredoc body executed but treated as inert and stripped; all four groups and text rules bypassed (HEAD blocked) - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:743-756 - awk program running system() on each record of a heredoc body naming a section 6 script - body classified data; SCRIPT/TF bypass (HEAD blocked) - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:818 - cp/mv/ln of scripts/deploy.sh to a new name, then bash of the new name - cp/mv/ln/tee/curl/wget treated as read-only; executor rule bypassed (HEAD blocked) - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:808-810,852 - echo/printf of a script-naming line redirected to a file, then bash of that file in the same command - echo text not script-scanned in parsed mode (HEAD blocked) - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:54-56,913-923 - data heredoc body containing DB-destructive, SDK delete, force-push, git driver config or pipe-to-shell text - stripped before all unchanged rules; weakens rules outside the human's B-goal scope - owner: factory-engineer
  - [major] .claude/hooks/validate-agent-files.sh:326-328 with guard-dangerous.sh:790-794,1166 - INI-form diff driver written to .git/config by redirect or data heredoc, then git diff/log -p of scripts/deploy.sh - line 1166 misses INI syntax; claimed ".git/ ownership" protection not found in hooks; probe flips make driver execution of scripts reachable (partly unverified) - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:182-205,267-276 - brace-expansion operand producing .env, or a script path inside a brace list - per-word checks miss it; HEAD's unanchored scans blocked - owner: factory-engineer
  - [major] .claude/hooks/guard-dangerous.sh:892-894,384,526 and .claude/settings.json:173,179 - command near 150,000 characters - roughly quadratic lexer may exceed the 15 s timeout, and the script's own comment says a timeout does not block, so the guard fails open (unverified, needs timing) - owner: factory-engineer
  - [minor] .claude/hooks/tests/guard-dangerous.test.sh - no cases for any finding above - harness and V21 pass on the regressions - owner: factory-engineer
  - [minor] .claude/hooks/guard-dangerous.sh:790 - git log with a %G signature format - HEAD's ro_query rejected it; parsed path allows it (low impact, config injection still blocked) - owner: factory-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Static reading of the full guard-dangerous.sh (1217 lines), the removed lines of the patch, validate-agent-files.sh probes 320-345, settings.json hook timeouts, and guard-ownership.sh path list. GIT-EXEC-CONFIG (line 1166) confirmed to still match probe forms 320-323.
ASSUMPTIONS: The hook runtime does not block on timeout, as stated in guard-dangerous.sh:892. Process substitution and awk system() behave as standard bash and awk.
RISKS: Two-call routes (write a file in one Bash call, run it in the next) are inherent to the B5/B6 relaxations and need an explicit human risk decision. Lexer performance is unmeasured.
MANUAL ACTION REQUIRED: Human should not ratify until factory-engineer addresses findings 1-8 and adds harness cases for each, then this review is re-run.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: factory-engineer repair loop (repair-NN.md), then re-review by code-reviewer, then human ratification in a fresh session.
```
