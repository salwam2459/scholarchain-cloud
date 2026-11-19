# Phase 14: prompts

The human's prompts to the orchestrator for Phase 14, verbatim and in order. The orchestrator assembled this file on the human's explicit instruction ("Follow the standing evidence process") and changed nothing inside the prompts. The prompts were recovered from the Phase 14 orchestrator session transcripts. As in Phase 13, short session control messages (here, one "continue without auto-mode" sent right after Prompt 1) are not listed as prompts.

---

## Prompt 1: fix the flow log count defect (verbatim, as received November 16, 2026)

Phase 14 plan run found a real defect. Use the infra-engineer agent to fix it.

infra/terraform/modules/network/main.tf line 50, resource aws_flow_log.this, count = var.flow_logs_bucket_arn == null ? 0 : 1. This fails during terraform plan with "Invalid count argument" because flow_logs_bucket_arn is passed in from another module's output that is itself being created in this same apply, so its value is unknown at plan time and Terraform cannot resolve the count.

Fix it so the count does not depend on a value that can only be known after apply. The usual fix is a separate boolean variable, such as enable_flow_logs, decided independently of any resource attribute, used for the count, while the bucket ARN itself is still used inside the resource body where an unknown-until-apply value is fine.

After the fix, run terraform fmt -check and terraform validate for the course and prod environments and the network module. Then one read only code-reviewer pass on just this change. Record it as repair-05.md under docs/agent-runs/phase-14/, referencing Phase 13's human-gate.md status as the baseline. Report back when ready for the human to replan.

---

## Prompt 2: SSE KMS header on the EMR bootstrap object (verbatim, as received November 17, 2026)

Work order for infra engineer.

Problem: the first terraform apply for course failed with an S3 PutObject AccessDenied error. The data lake module has a bucket policy that denies any PutObject that does not set the SSE KMS encryption header. The resource modules/emr/main.tf aws_s3_object.bootstrap_max_lifetime does not set that header, so it gets denied.

Fix needed: add explicit server_side_encryption and kms_key_id arguments to that aws_s3_object resource, using the same KMS key the bucket itself uses.

Also check the rest of the codebase for any other aws_s3_object resource that writes into a bucket protected by this same deny policy and is missing the same arguments. Fix any that are found the same way.

After the fix, run terraform fmt and terraform validate for the affected module and for course and prod. Then run one read only code reviewer pass on the change.

Record this as the next repair file under docs/agent-runs/phase-14, same format as the earlier repair files in that phase.

Report back when done.

---

## Prompt 3: loosen the bucket policy (verbatim, as received November 17, 2026)

Work order for infra engineer.

Decision on F1: loosen the bucket policy instead of changing application code or scripts.

Change the deny statement so it only denies a PutObject that explicitly sets the encryption header to something other than aws:kms. Do not deny a PutObject that sends no header at all. The bucket already has default encryption set to the same KMS key, so an upload with no header is still encrypted with that key.

Also fix F5 in the same change. Update the policy comment so it correctly describes what the policy denies.

Check whether this also needs a statement about multipart uploads, since the reviewer flagged that as unchecked. Make sure a multipart upload with no header is not denied either.

After the fix, run terraform fmt and terraform validate for the data lake module and for course and prod. Then run one read only code reviewer pass on the change, and have it specifically check that F1 through F5 are all resolved.

Record this as the next repair file under docs/agent-runs/phase-14, same format as the earlier repair files in that phase.

Report back when done.

---

## Prompt 4: CloudWatch dashboard metrics shape (verbatim, as received November 18, 2026)

Work order for infra engineer.

Problem: the real course apply failed on module.stack.module.observability.aws_cloudwatch_dashboard.this. AWS rejected the dashboard body. The error says widget 2's metrics property has entries that are plain values instead of arrays, and CloudWatch requires metrics to be an array of arrays of strings.

Fix needed: find where the dashboard body is built in modules/observability/main.tf around line 326, and fix the metrics construction for that widget so each entry is a proper array of strings, matching what CloudWatch Dashboard expects.

After the fix, run terraform validate for the observability module and for course and prod. Then run one read only code reviewer pass on the change, and have it check the other widgets in the same dashboard for the same mistake.

Record this as the next repair file under docs/agent-runs/phase-14, same format as the earlier repair files in that phase.

Report back when done.
