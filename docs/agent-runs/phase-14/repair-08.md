# Phase 14 repair 08: CloudWatch dashboard metrics must be an array of arrays

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

- Phase 14 committed so far: `d246edc` (repair-05), `db74100` (first course plan approved),
  `66bfb3c` (repair-06 and repair-07), `b35d515` (apply blockers recorded, second course plan
  approved).
- Second approved course plan: `plan_sha256=2a34c3bb92840d0d9e254ecf73148f58da638c36367fdd0469196d5f5567ea30`
  against `git_sha=66bfb3cd54960cff230ecc8b623ff7763a3404f8`.
- The working tree was clean before this repair.

## Failure

The real course apply, run with the second approved plan, failed on
`module.stack.module.observability.aws_cloudwatch_dashboard.this`. AWS rejected the dashboard body.
In widget 2, the `metrics` property held plain values instead of arrays. CloudWatch requires
`metrics` to be an array of arrays of strings, where each row may end with a rendering-options
object.

## Root cause

In `infra/terraform/modules/observability/main.tf` (dashboard `locals`), three widgets built
`metrics` as `flatten([for ... : [[row], [row]]])`:

- "Step Functions executions"
- "DynamoDB throttle events"
- "Bedrock invocations and input tokens (LLM and embedding usage)"

Terraform's `flatten()` is recursive. It collapsed the rows into one flat list of strings, not just
the per-key level. In course the API widgets are disabled (`local.api` is false), so the Step
Functions widget is at index 2, which matches the AWS error. infra-engineer reproduced this
locally: the HEAD expressions rendered that widget's metrics as one flat list of 16 strings.

## Fix (WO-14-R08, infra-engineer)

- In the three widgets, `flatten([...])` is now `concat([], [...]...)`. This joins the per-key
  rows one level only. It is also safe for empty input, because `concat([])` returns `[]`.
- The combined list is now `local.widgets_all`. The new
  `widgets = [for w in local.widgets_all : w if length(w.properties.metrics) > 0]` omits any widget
  with no metrics, so CloudWatch never receives an empty metric widget. At least two widgets always
  remain ("API error log lines" and "Pipeline events queue and DLQ" are unconditional).
- Comments explain both points.

Final diff:

```diff
--- a/infra/terraform/modules/observability/main.tf
+++ b/infra/terraform/modules/observability/main.tf
@@ -265,7 +265,11 @@ resource "aws_cloudwatch_metric_alarm" "emr_apps_failed" {
 locals {
   widget = { width = 12, height = 6, type = "metric" }
 
-  widgets = concat(
+  # Each metric widget's "metrics" must be an array of rows, each row an array of strings
+  # (optionally ending with a rendering-options object). flatten() is recursive and would collapse
+  # the rows into one flat list of strings, which CloudWatch rejects. Per-key rows are therefore
+  # joined one level only with concat([], [...]...), which is also safe when the input is empty.
+  widgets_all = concat(
@@ -288,24 +292,24 @@ locals {
-      merge(local.widget, { properties = { title = "Step Functions executions", region = var.region, stat = "Sum", period = 300, metrics = flatten([
+      merge(local.widget, { properties = { title = "Step Functions executions", region = var.region, stat = "Sum", period = 300, metrics = concat([], [
         for k, arn in var.state_machine_arns : [
           ["AWS/States", "ExecutionsSucceeded", "StateMachineArn", arn],
           ["AWS/States", "ExecutionsFailed", "StateMachineArn", arn],
         ]
-      ]) } }),
-      merge(local.widget, { properties = { title = "DynamoDB throttle events", region = var.region, stat = "Sum", period = 300, metrics = flatten([
+      ]...) } }),
+      merge(local.widget, { properties = { title = "DynamoDB throttle events", region = var.region, stat = "Sum", period = 300, metrics = concat([], [
         for k, t in var.dynamodb_table_names : [
           ["AWS/DynamoDB", "ReadThrottleEvents", "TableName", t],
           ["AWS/DynamoDB", "WriteThrottleEvents", "TableName", t],
         ]
-      ]) } }),
-      merge(local.widget, { properties = { title = "Bedrock invocations and input tokens (LLM and embedding usage)", region = var.region, stat = "Sum", period = 3600, metrics = flatten([
+      ]...) } }),
+      merge(local.widget, { properties = { title = "Bedrock invocations and input tokens (LLM and embedding usage)", region = var.region, stat = "Sum", period = 3600, metrics = concat([], [
         for m in var.bedrock_model_ids : [
           ["AWS/Bedrock", "Invocations", "ModelId", m],
           ["AWS/Bedrock", "InputTokenCount", "ModelId", m],
         ]
-      ]) } }),
+      ]...) } }),
@@ -321,6 +325,10 @@ locals {
       ] } }),
     ] : w if var.neptune_enabled],
   )
+
+  # A metric widget whose metrics list is empty (no state machines, tables, or model IDs) is
+  # omitted rather than sent to CloudWatch with no metrics.
+  widgets = [for w in local.widgets_all : w if length(w.properties.metrics) > 0]
 }
```

## WO-14-R08 report (infra-engineer), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R08 (Phase 14 repair 08, L15)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\observability\main.tf
COMMANDS RUN (WSL, Terraform v1.17.2; terraform is not on the Git Bash PATH):
  - terraform console with -var-file for two-key and empty inputs, on the old (HEAD) and new dashboard locals, in a scratchpad directory; plus one all-enabled run on the new locals
  - terraform fmt -check -recursive (infra/terraform)
  - For modules/observability, environments/course and environments/prod: TF_DATA_DIR=$(mktemp -d) terraform init -backend=false -input=false, then terraform validate, then rm -rf of the temp TF_DATA_DIR
  - tfsec modules/observability
  - rm modules/observability/.terraform.lock.hcl (created by init; none existed before). The course and prod lock files existed before and are unchanged.
  - Removed scratchpad files; git status; git diff
TEST RESULTS: The old expressions reproduce the defect (index 2 is flat when api=false). The new expressions render a list of rows for two keys, omit the widget for empty inputs, and produce 10 valid widgets with everything enabled.
VALIDATION RESULTS: fmt PASS (FMT_OK) / validate PASS for modules/observability, environments/course and environments/prod ("Success! The configuration is valid.", after INIT_OK each) / plan NOT RUN (not authorized): add, change, destroy unknown / bash -n N/A (no scripts changed) / security scan: tfsec modules/observability found no problems (0 critical, high, medium or low)
ASSUMPTIONS: AWS accepts a dashboard with the remaining widgets when some are omitted. Map keys for state_machine_arns, dynamodb_table_names and bedrock_model_ids are known at plan time (only the values may be unknown), as the existing for_each alarms already require.
RISKS: The approved course plan checksum is stale, so a new plan and human approval are needed before apply. The next plan should show an in-place update of module.stack.module.observability.aws_cloudwatch_dashboard.this (dashboard_body). I have not checked whether the earlier failed apply left other resources partly created; only a plan will show that. Dashboard rendering was checked locally only, not against the CloudWatch PutDashboard API.
MANUAL ACTION REQUIRED: The human reviews the diff, authorizes a new course plan (bash scripts/plan.sh course) in a follow-up work order, and records the new plan checksum in the phase-14 human-gate.md before deploy-engineer retries the apply.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer reviews the diff; then a plan work order for infra-engineer; human plan approval (L16); deploy-engineer apply through scripts/deploy.sh (L17)
```

Local rendering check from the same report (scratchpad, `terraform console`, deleted afterwards):

| Case | Old (HEAD) | New |
|---|---|---|
| Two state machines, two tables, two model IDs, api=false | The three widgets are flat string lists (the bug) | Each widget has 4 rows of 4 strings, in key order |
| Empty map, map and list | The three widgets render `"metrics":[]` | Those three widgets are omitted; 2 widgets remain |
| api, EMR and Neptune all enabled | not run | 10 widgets, all with row arrays; the latency widget keeps `{"stat":"p50"}` / `["...",{"stat":"p95"}]` |

## WO-14-R08R review (code-reviewer), verbatim

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-14-R08R (Phase 14, L14), read-only review of WO-14-R08 by infra-engineer
VERDICT: APPROVE
FINDINGS:
  - [minor] infra/terraform/modules/observability/main.tf:272-331 - input: any future dashboard edit that brings back a flat metrics list (for example a recursive flatten) - impact: `terraform validate` and tfsec cannot catch a wrong dashboard-body shape; it shows up only at apply, as in this incident. No `.tftest.hcl` exists under infra/ (Glob returned nothing). This is a risk note, not a defect in this change. - owner: infra-engineer
  - [minor] infra/terraform/stack/main.tf:374 feeding observability/main.tf:308-311 - input: `embedding_model_id` equal to one of `llm_model_ids` - impact: the Bedrock widget plots the same rows twice. CloudWatch accepts this; it is cosmetic only (the alarms use toset and are not affected). Note: the full path is infra/terraform/modules/stack/main.tf:374. - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Code reading only. Verified that every metrics row is an array, that the "." and "..." shorthand rows are consistent with the rows before them, that the filter's lengths are known at plan time, and that the widgets list cannot be empty. infra-engineer's fmt, validate, tfsec and console results were not observed by me or by the orchestrator.
ASSUMPTIONS: CloudWatch PutDashboard accepts widgets without x and y (auto-layout). Terraform treats a for-expression condition that depends only on known lengths as known at plan time.
RISKS: The dashboard-body shape is confirmed only by a successful apply. Until then, the fix rests on code reading plus infra-engineer's unobserved console run.
MANUAL ACTION REQUIRED: The human should re-plan the course environment, check the plan, and re-approve it before the next apply attempt.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator obtains a fresh course plan from infra-engineer (scripts/plan.sh). The human records the new plan checksum in phase-14 human-gate.md. Then deploy-engineer applies it through scripts/deploy.sh.
```

Other widgets in the same dashboard, as checked by the review (summary):

| Widget | Rows | Verdict |
|---|---|---|
| API requests, 5xx | `"."` row matches the 4-element first row | OK |
| API latency p50 / p95 | `["...", { stat = "p95" }]` | OK (valid shorthand) |
| API ECS CPU / memory | `"."` row matches the 6-element first row | OK |
| API error log lines | single row, no dimensions (matches the metric filter) | OK |
| Pipeline events queue and DLQ | `["...", dlq]` replaces only the last value | OK |
| EMR long-running cluster | `"."` rows match the 4-element first row | OK |
| Neptune CPU and serverless capacity | `"."` row matches the 4-element first row | OK |
| Step Functions, DynamoDB, Bedrock | fixed in this repair | OK |

The review found no other `flatten` use, no null input reaching `jsonencode` (nullable inputs are
only in guarded widgets), and no layout field that PutDashboard would reject.

## Final finding status

| ID | Status |
|---|---|
| Dashboard metrics not an array of arrays (3 widgets) | RESOLVED (not yet confirmed by a live apply) |
| Review minor 1: no test catches dashboard-body shape | OPEN, risk note. Possible follow-up: a `.tftest.hcl` for the observability module. Human decision. |
| Review minor 2: Bedrock widget duplicates rows if the embedding model is also an LLM model | OPEN, cosmetic. Human decision. |

## Orchestrator notes

- The orchestrator saw the diff (`git diff`) and the tree state (only
  `infra/terraform/modules/observability/main.tf` modified, plus this file). The orchestrator did
  not observe infra-engineer's fmt, validate, tfsec, or console output directly.
- The second approved course plan (`2a34c3bb...`, `66bfb3c`) is stale because the dashboard body
  changes.
- The failed apply partly ran. Resources it created are in state and may be billing now. The fresh
  plan will show what remains.

## Status

Ready for the human to do three things:

1. Review and commit this repair.
2. Authorize a fresh `bash scripts/plan.sh course` (infra-engineer), and `prod` if wanted.
3. Record the new checksum in the Phase 14 `human-gate.md`, then retry the apply through
   `deploy-engineer`.

Expected plan: a create of `module.stack.module.observability.aws_cloudwatch_dashboard.this` (the
failed create left no state) or an in-place update of `dashboard_body`. Also expect the creates of
any resources the failed apply did not reach, and no destroy or replace of stateful resources.
