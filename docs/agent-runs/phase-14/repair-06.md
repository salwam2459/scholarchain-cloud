# Phase 14 repair 06: SSE-KMS header on the EMR bootstrap object

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

- Phase 13 `human-gate.md` status: **APPROVE**. Commits `bbb187d` and `b3848e3`.
- Phase 14 so far: repair-05 (flow log count) was committed as `d246edc`. The course plan was
  approved as `db74100`, with its checksum recorded in `docs/agent-runs/phase-14/human-gate.md`.
- At the start of this repair, the working tree was clean at `db74100` apart from an untracked
  `test_output.json`, which no agent touched.

## Finding

Source: the human's first `terraform apply` of the course environment.

- Failure: S3 `PutObject` AccessDenied.
- Resource: `infra/terraform/modules/emr/main.tf:288`, `aws_s3_object.bootstrap_max_lifetime`,
  writing into the artifacts bucket.
- Cause: `modules/data-lake/main.tf` statement `DenyOtherEncryption` (lines 190-204) denies
  `s3:PutObject` with `StringNotEqualsIfExists s3:x-amz-server-side-encryption = aws:kms`. A
  request with no SSE header matches, so it is denied. The object sent no header.
- Owner: `infra-engineer` (L15).

## Fix (WO-14-R06, infra-engineer)

`modules/emr/main.tf` was the only file modified:

- `server_side_encryption = "aws:kms"` and `kms_key_id = var.kms_key_arn`, the same data CMK
  (`module.foundation.data_kms_key_arn`) that the stack wires into the data lake as the bucket
  default key. No new variable and no hardcoded ARN.
- `bucket_key_enabled = true`, matching the bucket setting.
- `etag = filemd5(...)` was replaced by `source_hash = filemd5(...)`, because an SSE-KMS ETag is not
  the content MD5 (AWS provider 6.73.0).

Diff:

```diff
--- a/infra/terraform/modules/emr/main.tf
+++ b/infra/terraform/modules/emr/main.tf
 # ------------------------------------------------------------------ bootstrap: max-lifetime halt
+# The data-lake bucket policy (DenyOtherEncryption) refuses a PutObject without
+# x-amz-server-side-encryption = aws:kms, so the header is sent explicitly. kms_key_id is the same
+# data CMK the artifacts bucket uses by default (stack wires module.foundation.data_kms_key_arn into
+# both modules); without it S3 would fall back to the AWS managed aws/s3 key. An SSE-KMS ETag is not
+# the content MD5, so change detection uses source_hash instead of etag.
 resource "aws_s3_object" "bootstrap_max_lifetime" {
-  bucket       = var.bucket_names.artifacts
-  key          = local.bootstrap_key
-  content      = file("${path.module}/bootstrap/max-lifetime.sh")
-  content_type = "text/x-shellscript"
-  etag         = filemd5("${path.module}/bootstrap/max-lifetime.sh")
-  tags         = { component = "emr" }
+  bucket                 = var.bucket_names.artifacts
+  key                    = local.bootstrap_key
+  content                = file("${path.module}/bootstrap/max-lifetime.sh")
+  content_type           = "text/x-shellscript"
+  server_side_encryption = "aws:kms"
+  kms_key_id             = var.kms_key_arn
+  bucket_key_enabled     = true
+  source_hash            = filemd5("${path.module}/bootstrap/max-lifetime.sh")
+  tags                   = { component = "emr" }
 }
```

Sweep result: there is no other Terraform resource that writes objects into a bucket under this
policy. Script uploads with no SSE header were found, but were not fixed in this repair (see F2 to
F4 below).

## WO-14-R06 report (infra-engineer), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R06 (Phase 14 repair 06, L15): the SSE-KMS header on the EMR bootstrap object
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf
COMMANDS RUN: terraform version; terraform fmt -check -recursive (infra/terraform); TF_DATA_DIR=<tmp> terraform init -backend=false and terraform validate in modules/emr, environments/course, environments/prod; tfsec modules/emr; git status/diff --stat; read-only greps and reads
TEST RESULTS: not applicable (no application source changed; sbt check not required for this infra-only change)
VALIDATION RESULTS: fmt pass (exit 0) / validate pass in emr, course, prod / plan not run (not authorized) / bash -n not applicable / tfsec modules/emr: 0 findings
ASSUMPTIONS: The policy has no key-ID condition, so matching the header plus the same CMK is enough. `module.foundation.data_kms_key_arn` is the artifacts bucket's default key, as in stack/main.tf lines 146 and 311.
RISKS: (a) The next plan will update or replace `bootstrap_max_lifetime`: the encryption settings change and etag is swapped for source_hash. It is a small stateless object, and the cluster depends_on it, so expect a create or update of it in the plan. (b) The role running apply needs kms:GenerateDataKey and kms:Encrypt on the data CMK; check the deploy role's key access if a KMS AccessDenied follows. (c) The script uploads listed in finding 3 will fail with the same AccessDenied until they are fixed. (d) The comment at data-lake/main.tf:188 is misleading. A different option would be to change the policy so it only denies an explicit non-KMS header, using a `Null` plus `StringNotEquals` pair, and let default encryption apply. That is an IAM/security change that needs your decision; I did not make it. (e) Application loaders in `modules/storage` that PUT into these buckets need the same header. I did not check them; they belong to storage-engineer.
MANUAL ACTION REQUIRED: Human reviews the diff. infra-engineer then produces a new plan through `scripts/plan.sh course`, and the human records the new checksum before deploy-engineer reapplies. Decide whether to open a work order for the script SSE-KMS uploads and/or the policy wording.
BLOCKED-ON OWNER: none for this fix. Follow-ups: infra-engineer (script uploads, new work order); storage-engineer (check application PutObject headers); human (decision on the policy option).
BLOCKED-ON EVIDENCE: scripts/run-bounded-pipeline.sh:647, scripts/run-experiment.sh:190, scripts/archive-evidence.sh:270,272 have no --sse/--sse-kms-key-id; data-lake/main.tf:199-203 StringNotEqualsIfExists denies uploads with no header.
NEXT GATE: code-reviewer review of the diff, then a fresh non-destructive plan and human approval of its checksum, then deploy-engineer.
```

Reported command output (summary from the same report): `terraform fmt -check -recursive` exit 0.
In modules/emr, environments/course and environments/prod, `TF_DATA_DIR=<tmp> terraform init
-backend=false` exited 0 and `terraform validate` printed "Success! The configuration is valid."
`tfsec modules/emr` (v1.28.14): 30 passed, 0 findings. Temporary data dirs and the module lock
file were removed. Afterwards, `git status` showed only `M infra/terraform/modules/emr/main.tf` and the
untracked `test_output.json`.

## WO-14-R06R report (code-reviewer), verbatim

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-14-R06R (Phase 14, L14) review of WO-14-R06 change to infra/terraform/modules/emr/main.tf
VERDICT: APPROVE
FINDINGS:
  - [major] infra/terraform/modules/data-lake/main.tf:188-204 - S3ObjectStore.putIfAbsent (modules/storage/.../S3ObjectStore.scala:52-61) sends no SSE header to the curated bucket - StringNotEqualsIfExists denies it, so every loader and ingestion write fails, and the line 188 comment "(or rely on default encryption)" is false - owner: infra-engineer
  - [major] scripts/run-bounded-pipeline.sh:647 - aws s3 cp of the job JAR and config to artifacts and inputs to raw with no --sse - the first bounded pipeline run fails at STAGE with AccessDenied - owner: infra-engineer
  - [major] scripts/run-experiment.sh:190 - s3api put-object with no --server-side-encryption to a KMS bucket prefix - SEAL uploads fail after raw/ is already sealed read-only - owner: infra-engineer
  - [minor] scripts/archive-evidence.sh:270,272 - put-object with no SSE header when --upload-uri names raw, curated, or artifacts - the archive upload fails - owner: infra-engineer
  - [minor] infra/terraform/modules/data-lake/main.tf:188-189 - PutObject with aws:kms and a different KMS key ID - allowed, contrary to the comment "another key is refused" - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Points 1, 2, 3, 5, and 6 verified from file contents. Point 4: deployer role path verified sufficient (key policy delegates to IAM via root; PowerUserAccess covers kms; DenySecretDecryption is limited to the secretsmanager ViaService). The first-apply human principal is not in code and could not be verified. Point 7: the approved plan 263f6476...17cc is stale; expect a CREATE for the bootstrap object.
ASSUMPTIONS: The failed apply left no state entry for bootstrap_max_lifetime (standard behavior for a failed create). The infra-engineer fmt, validate, and tfsec results are taken as reported, not observed.
RISKS: (a) The human AWS_PROFILE used for the first apply must have IAM kms:GenerateDataKey on the data CMK. Not verifiable from code, but likely if it was able to create that key. (b) UNVERIFIED: whether s3:x-amz-server-side-encryption is present in the request context for UploadPart. If it is absent, the IfExists deny also blocks multipart uploads (large JARs or inputs) even when the CreateMultipartUpload request sends --sse aws:kms. Take this into account in the F1 fix. (c) The partial apply has left billable resources running in the account.
MANUAL ACTION REQUIRED: Human commits the change, re-runs scripts/plan.sh for course (and prod, to confirm the change), confirms the bootstrap object shows as create and nothing shows destroy or replace, and records the new plan checksum in phase-14 human-gate.md before scripts/deploy.sh. Human decides the routing for F1 to F5 (infra-engineer policy fix, or storage-engineer explicit SSE).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human plan re-run and checksum approval (L16), then deploy-engineer apply (L17). Separate repair work order for F1 to F5 to infra-engineer before any bounded pipeline run (L18) or storage load.
```

## Orchestrator notes

- The verdict is APPROVE for this change. F1 to F5 were already there before it and do not block
  the next course apply. They do block the first bounded pipeline run (F2) and every storage loader
  or ingestion write (F1).
- F1 is a routing decision for the human, and it is a security change. There are two options:
  - (a) infra-engineer narrows the policy so that only an explicit non-KMS header is denied, using a
    `Null` plus `StringNotEquals` pair, and default bucket encryption then covers writes that send
    no header.
  - (b) Keep the strict policy and have every writer send explicit SSE-KMS. That means
    storage-engineer changes `S3ObjectStore` and infra-engineer changes the three scripts, with the
    data CMK ARN as a new config input.
- Option (a) would also fix F2 to F4 without script changes. Neither option has been started.
- The approved course plan checksum in `human-gate.md` is now stale. A new plan and checksum are
  required before `scripts/deploy.sh`.
- The partial apply left billable resources running in the course account.

## Status

Ready for the human to commit this change, re-run `bash scripts/plan.sh course` (and `prod` if
wanted), and record the new checksum. Expected plan: CREATE for
`module.stack.module.emr.aws_s3_object.bootstrap_max_lifetime` and the other resources the failed
apply did not create. No destroy or replace. Changes are uncommitted.
