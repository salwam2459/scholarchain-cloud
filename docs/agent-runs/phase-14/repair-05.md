# Phase 14 repair 05: plan-time-unknown count on aws_flow_log.this

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

Phase 13 `human-gate.md` status: **APPROVE** (build, deployment and experiment automation; L12,
L13, L15, L20, plus the L10 storage key check). That gate recorded no plan checksum. No agent
ran terraform plan in Phase 13, because the real plan depends on the Phase 12 bootstrap backend,
which the human applies. Phase 13 commits: `bbb187d` (phase) and `b3848e3` (commit-hash record).
This repair starts from that tree. The working tree was clean at `b3848e3` when this repair began.

## Finding

Source: the human's Phase 14 `terraform plan` run.

- File: `infra/terraform/modules/network/main.tf:50`, `resource "aws_flow_log" "this"`.
- Code: `count = var.flow_logs_bucket_arn == null ? 0 : 1`.
- Input: `modules/stack/main.tf:164` passes
  `var.vpc_flow_logs_enabled ? module.data_lake.bucket_arns["logs"] : null`. The bucket ARN comes
  from `aws_s3_bucket.this[*].arn`, which is created in the same apply and is unknown at plan time.
- Failure: `terraform plan` stops with "Invalid count argument".
- Owner: `infra-engineer` (L15).

## Fix (WO-14-R05, infra-engineer)

- `modules/network/variables.tf`: new input `enable_flow_logs` (bool, default `false`). Updated
  description for `flow_logs_bucket_arn`.
- `modules/network/main.tf`: `count = var.enable_flow_logs ? 1 : 0`. The ARN is still used in
  `log_destination`. A `lifecycle.precondition` makes "enabled with a null ARN" fail with a clear
  error. If the ARN is unknown, the check waits until apply.
- `modules/stack/main.tf`: `enable_flow_logs = var.vpc_flow_logs_enabled`. The course and prod
  environments needed no change, since both tfvars set `vpc_flow_logs_enabled = true`.

Diff (from `git diff` at the end of WO-14-R05):

```diff
--- a/infra/terraform/modules/network/main.tf
+++ b/infra/terraform/modules/network/main.tf
+# count is keyed on the plain bool enable_flow_logs: the bucket ARN is created in the same apply
+# and is unknown at plan time, so it must not decide count (Invalid count argument).
 resource "aws_flow_log" "this" {
-  count                = var.flow_logs_bucket_arn == null ? 0 : 1
+  count                = var.enable_flow_logs ? 1 : 0
   vpc_id               = aws_vpc.this.id
   traffic_type         = "REJECT"
   log_destination_type = "s3"
   log_destination      = "${var.flow_logs_bucket_arn}/vpc-flow-logs/"
   tags                 = { component = "network" }
+
+  lifecycle {
+    precondition {
+      condition     = var.flow_logs_bucket_arn != null
+      error_message = "enable_flow_logs = true requires flow_logs_bucket_arn (the logs bucket ARN)."
+    }
+  }
 }
--- a/infra/terraform/modules/network/variables.tf
+++ b/infra/terraform/modules/network/variables.tf
+variable "enable_flow_logs" {
+  description = "Create VPC flow logs (REJECT only) to flow_logs_bucket_arn. A plain bool known at plan time; it alone decides whether the flow log exists. true requires flow_logs_bucket_arn."
+  type        = bool
+  default     = false
+}
+
 variable "flow_logs_bucket_arn" {
-  description = "Logs bucket ARN for VPC flow logs (REJECT only), or null to disable."
+  description = "Logs bucket ARN for VPC flow logs. Required when enable_flow_logs = true; ignored otherwise. May be unknown until apply."
--- a/infra/terraform/modules/stack/main.tf
+++ b/infra/terraform/modules/stack/main.tf
   api_container_port          = var.api_container_port
+  enable_flow_logs            = var.vpc_flow_logs_enabled
   flow_logs_bucket_arn        = var.vpc_flow_logs_enabled ? module.data_lake.bucket_arns["logs"] : null
```

## WO-14-R05 report (infra-engineer), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R05 (Phase 14 repair 05, L15): make aws_flow_log.this count plan-time known
FILES CREATED: none (temporary network-module .terraform/ and .terraform.lock.hcl from init were removed)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\infra\terraform\modules\network\main.tf
  C:\Users\majee\scholarchain-cloud\infra\terraform\modules\network\variables.tf
  C:\Users\majee\scholarchain-cloud\infra\terraform\modules\stack\main.tf
COMMANDS RUN (WSL, Terraform v1.17.2):
  terraform fmt -check -recursive (infra/terraform) -> exit 0
  modules/network: terraform init -backend=false -> exit 0; terraform validate -> "Success! The configuration is valid."
  environments/course: terraform init -backend=false -> exit 1, "Error: No valid credential sources found" /
    "failed to refresh cached credentials, no EC2 IMDS role found" (existing .terraform holds an initialised S3 backend);
    terraform validate with the existing .terraform -> "Success! The configuration is valid.";
    with TF_DATA_DIR=/tmp/wo14r05-course-data: init -backend=false -> exit 0, validate -> "Success! The configuration is valid." (temp dir deleted)
  environments/prod: terraform init -backend=false -> exit 0; terraform validate -> "Success! The configuration is valid."
  tfsec modules/network -> 8 passed, 1 MEDIUM (aws-ec2-require-vpc-flow-logs-for-all-vpcs, main.tf:36-41); same result on the pre-change tree (checked with git stash / stash pop)
  git status --porcelain --ignored infra/ -> only the 3 modified files plus pre-existing ignored .terraform/ and bootstrap state files
TEST RESULTS: no sbt or application tests apply (Terraform-only change)
VALIDATION RESULTS: fmt PASS / validate PASS (network, course, prod) / plan NOT RUN (forbidden by the work order) / bash -n N/A (no scripts changed) / security scan tfsec on network: 0 critical, 0 high, 1 medium, the same before and after; whole-repo scan not run
ASSUMPTIONS: enable_flow_logs defaults to false, matching the old null-ARN default. The stack keeps passing a null ARN when flow logs are disabled (the precondition is not evaluated then because count is 0).
RISKS:
  - The fix is unproven until the human re-runs scripts/plan.sh course; validate does not exercise plan-time unknowns.
  - modules/serving-tables/job-registry.tf:155 count is keyed on module.identity.role_names["api"]. It should be known at plan time because the role name is set literally in config; if it ever becomes computed (for example name_prefix-generated), the same error would occur. Not changed.
  - The tfsec MEDIUM flags the module alone because enable_flow_logs defaults to false; both environments set vpc_flow_logs_enabled = true.
  - environments/course/.terraform holds a backend-initialised state, so a plain `terraform init -backend=false` there needs AWS credentials. Use a separate TF_DATA_DIR for offline validation.
MANUAL ACTION REQUIRED: Human re-runs `bash scripts/plan.sh course` (and prod if needed), confirms "Invalid count argument" is gone, and reviews the plan (expected: aws_flow_log.this planned with count 1).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer diff review; human plan re-run and plan-checksum approval
```

## WO-14-R05R report (code-reviewer), verbatim

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-14-R05R (Phase 14, L14) - review of WO-14-R05 (infra-engineer) aws_flow_log count fix
VERDICT: APPROVE
FINDINGS:
  - none
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Verified by reading the files: network/main.tf:49-65, network/variables.tf:77-87, stack/main.tf:12,141-166,292-294, stack/variables.tf:181-185, environments/{course,prod}/main.tf (local.s = var.settings), environments/{course,prod}/variables.tf:96-99, course.tfvars:13,43, prod.tfvars:9,35,104, data-lake/outputs.tf:6-9, identity/outputs.tf:15-21, identity/main.tf:111-116,177-182, serving-tables/job-registry.tf:154-166. Flow-log count depends only on tfvars-derived bools and is known at plan; precondition is deferred when the ARN is unknown; address aws_flow_log.this[0] preserved with identical attributes; the stack module is the only caller; changes are confined to infra/**. The job-registry count depends on an IAM role name set in config and is known at plan.
ASSUMPTIONS: The infra-engineer's fmt/validate/tfsec results were not re-run by this reviewer. Standard Terraform semantics: preconditions with unknown results are deferred to apply, and resource names set in config are known at plan.
RISKS: terraform plan not yet run for course or prod, so the absence of "Invalid count argument" is shown by reading the code, not observed. No Terraform test guards against a computed value returning to this count.
MANUAL ACTION REQUIRED: Run plan for environments/course and environments/prod through scripts/plan.sh (infra-engineer). Confirm the plan shows no create, destroy or replace for module.stack.module.network.aws_flow_log.this[0] and no count error. Human approves the plan checksum.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer plan via scripts/plan.sh for course and prod, then human plan approval (L16).
```

## Orchestrator notes

- One point in the reviewer's MANUAL ACTION needs correcting. It says the plan should show "no
  create" for `aws_flow_log.this[0]`. Nothing has been applied, because the earlier plan failed,
  so on a first plan this resource will show as a **create** (count 1). "No replace" applies only
  once the resource exists in state. infra-engineer's expectation ("planned with count 1") is the
  right one.
- `environments/course/.terraform` is initialised against the S3 backend. Offline validation there
  needs a separate `TF_DATA_DIR`, which matters for the human's own runs.
- Leftover risk: no Terraform test pins this count, so a computed value could come back
  unnoticed. Only plan catches this class of defect.

## Status

Ready for the human to re-run the plan (`bash scripts/plan.sh course`, and `prod` if wanted).
Changes are uncommitted. The human records the outcome and plan checksum in the Phase 14
`human-gate.md`.
