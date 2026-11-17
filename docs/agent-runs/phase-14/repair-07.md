# Phase 14 repair 07: loosen DenyOtherEncryption to allow headerless writes (F1 to F5)

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.
**SECURITY CHANGE** (bucket policy on raw, curated, artifacts). The human chose the direction.

## Baseline

- Phase 13 `human-gate.md` status: **APPROVE**. Commits `bbb187d` and `b3848e3`.
- Phase 14 committed so far: `d246edc` (repair-05) and `db74100` (course plan approved).
- Repair-06 (`modules/emr/main.tf`, SSE-KMS on the bootstrap object) and `repair-06.md` are still
  **uncommitted**. This repair builds on that tree.
- The untracked `test_output.json` at the repo root is not part of this phase's work. No agent
  touched it.

## Findings addressed

These are from the repair-06 review (WO-14-R06R). Every finding is owned by `infra-engineer`.

- **F1 [major]** `modules/data-lake/main.tf:188-204`. `StringNotEqualsIfExists
  s3:x-amz-server-side-encryption ["aws:kms"]` denied every PutObject that sent no SSE header.
  Writes that relied on default encryption were denied, including those from
  `S3ObjectStore.putIfAbsent`. The comment "(or rely on default encryption)" was false.
- **F2 [major]** `scripts/run-bounded-pipeline.sh:647`: `aws s3 cp` with no `--sse`.
- **F3 [major]** `scripts/run-experiment.sh:190`: `s3api put-object` with no SSE.
- **F4 [minor]** `scripts/archive-evidence.sh:270,272`: the same as F3.
- **F5 [minor]** `modules/data-lake/main.tf:188-189`. The comment said "another key is refused",
  but the policy has no key-ID condition.
- **Unverified risk**: under the IfExists form, multipart UploadPart and CompleteMultipartUpload
  calls (no SSE header, authorized as `s3:PutObject`) would be denied.

## Human decision

Loosen the bucket policy rather than change application code or scripts. Deny only a PutObject
that explicitly sets the header to something other than `aws:kms`. Do not deny a write with no
header, because bucket default encryption applies the same KMS key. Fix F5 by making the comment
accurate. Make sure headerless multipart uploads are not denied.

## Fix (WO-14-R07, infra-engineer)

`modules/data-lake/main.tf`, statement `DenyOtherEncryption`:

- The condition is now two conditions in one statement, which IAM ANDs together:
  `StringNotEquals ... ["aws:kms"]` and `Null ... ["false"]` (the header is present).
  - Denied: an explicit `AES256` or `aws:kms:dsse` header.
  - Allowed: no header, which gets the bucket default of SSE-KMS with the data CMK and an S3 Bucket
    Key, and an explicit `aws:kms` header.
- Multipart: no extra statement is needed. UploadPart and CompleteMultipartUpload carry no SSE
  header, so the statement does not apply to them.
- The comment was rewritten (F5). It states the residual risk that the key ID is not restricted.
- Other bucket policies (logs, bootstrap state, S3 Vectors) do not have this defect and were not
  changed.

`modules/emr/main.tf`: a comment-only correction above `aws_s3_object.bootstrap_max_lifetime`. The
old comment said the policy requires the header, which is no longer true. The attributes from
repair-06 are unchanged.

**Repair loop (N1):** the first review returned REQUEST_CHANGES on one comment sentence at
`data-lake/main.tf:195`. That sentence claimed a key-ID restriction would necessarily deny
headerless writes. The false rationale came from the orchestrator's work order, not from
infra-engineer. infra-engineer reworded the sentence (comment only), and the re-review approved.

Final diff:

```diff
--- a/infra/terraform/modules/data-lake/main.tf
+++ b/infra/terraform/modules/data-lake/main.tf
-  # Objects must be written with the bucket's KMS key (or rely on default encryption); an explicit
-  # SSE-S3 or another key is refused.
+  # Denies a write (PutObject, CopyObject, CreateMultipartUpload) only when it explicitly sends an
+  # x-amz-server-side-encryption header whose value is not exactly "aws:kms", for example AES256
+  # (SSE-S3) or aws:kms:dsse (DSSE-KMS). Both conditions are ANDed: Null = false means the header is
+  # present, StringNotEquals means its value differs. Allowed: no header (bucket default encryption
+  # applies: SSE-KMS with the data CMK and an S3 Bucket Key) and an explicit aws:kms header. UploadPart
+  # and CompleteMultipartUpload carry no such header and are not denied. Residual risk: the key ID is
+  # not restricted, so an explicit aws:kms header naming another key (or the aws/s3 managed key) is
+  # accepted. A key-ID restriction is possible without denying headerless writes (a separate Deny
+  # pairing Null s3:x-amz-server-side-encryption = false with a key-ID check), but by human decision
+  # in Phase 14 it was deliberately not added.
   statement {
     sid       = "DenyOtherEncryption"
     effect    = "Deny"
@@
     condition {
-      test     = "StringNotEqualsIfExists"
+      test     = "StringNotEquals"
       variable = "s3:x-amz-server-side-encryption"
       values   = ["aws:kms"]
     }
+    condition {
+      test     = "Null"
+      variable = "s3:x-amz-server-side-encryption"
+      values   = ["false"]
+    }
   }
--- a/infra/terraform/modules/emr/main.tf   (comment only in this repair; attributes are repair-06)
+++ b/infra/terraform/modules/emr/main.tf
+# The explicit x-amz-server-side-encryption = aws:kms header and kms_key_id pin this object to the
+# data CMK, the same key the artifacts bucket default encryption would also apply (stack wires
+# module.foundation.data_kms_key_arn into both modules). The data-lake bucket policy
+# (DenyOtherEncryption) no longer requires the header; it denies only an explicit non-aws:kms value.
+# An SSE-KMS ETag is not the content MD5, so change detection uses source_hash instead of etag.
```

## WO-14-R07 report (infra-engineer), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R07 (Phase 14 repair 07, L15, SECURITY CHANGE: bucket policy)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\data-lake\main.tf (DenyOtherEncryption statement and its comment only)
COMMANDS RUN (all in WSL, repo at /mnt/c/Users/majee/scholarchain-cloud):
  - tfsec . --no-color in modules/data-lake (before the edit)
  - terraform version; terraform fmt -check -recursive in infra/terraform
  - for modules/data-lake, environments/course, environments/prod: TF_DATA_DIR=$(mktemp -d /tmp/tfwo14r07.XXXX) terraform init -backend=false -input=false; terraform validate; then rm -rf of the temp dir, and removal of any lock file the init created
  - tfsec . --no-color in modules/data-lake (after the edit)
  - git status --short
TEST RESULTS: not applicable (Terraform only, no application source changed)
VALIDATION RESULTS:
  - terraform: v1.17.2
  - fmt -check -recursive: exit 0, no output
  - init -backend=false: exit 0 in all three directories
  - validate: "Success! The configuration is valid." exit 0 for modules/data-lake, environments/course and environments/prod
  - cleanup: the modules/data-lake/.terraform.lock.hcl created by init was removed; the environment lock files already existed and git status shows them unmodified; no /tmp/tfwo14r07* directories remain
  - plan: not run (not authorized)
  - bash -n: not applicable (no scripts changed)
  - tfsec v1.28.14, before: passed 0, ignored 0, critical 0, high 0, medium 0, low 0, "No problems detected!"
  - tfsec v1.28.14, after: identical, "No problems detected!" (passed 0 means tfsec runs no checks against this statement)
  - git status after: M infra/terraform/modules/data-lake/main.tf, M infra/terraform/modules/emr/main.tf (repair-06, untouched), ?? docs/agent-runs/phase-14/repair-06.md, ?? test_output.json (untouched)
ASSUMPTIONS:
  - The IAM semantics (IfExists true when the key is missing, negated operators true when the key is missing, Null "false" means present, conditions in one statement ANDed) and the S3 facts (UploadPart and CompleteMultipartUpload take no encryption header; header values AES256, aws:kms, aws:kms:dsse; the condition key does not reflect bucket default encryption) come from memory. The aws-docs, aws-api and terraform MCP servers failed to connect ("Connection closed") and WebFetch was not used.
  - aws_iam_policy_document renders the two conditions as separate StringNotEquals and Null operators on the same key in one statement. This is standard provider behavior; the rendered JSON was not inspected because no plan was run.
RISKS:
  - Residual: the KMS key ID is not restricted. An explicit aws:kms header naming another key or the aws/s3 managed key is accepted (deliberate; a key-ID condition would deny writes with no header).
  - DSSE-KMS (aws:kms:dsse) writes are denied. Intended, but a future DSSE writer would be refused.
  - The comment at infra/terraform/modules/emr/main.tf:288-289 is now inaccurate; it was left unchanged per the work order.
  - tfsec reports 0 checks passed for this module, so the scan gives no real assurance for this policy.
  - Not verified against live S3; the plan and a live write are still needed to confirm.
MANUAL ACTION REQUIRED:
  - Human security review of the changed bucket policy (raw, curated, artifacts buckets).
  - Authorize a scripts/plan.sh run for environments/course and record a new plan checksum: this changes 3 aws_s3_bucket_policy resources in place, so the previously approved plan checksum is superseded.
  - Decide whether to update the stale EMR comment.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer reviews the diff of modules/data-lake/main.tf; then the human authorizes a non-destructive plan (scripts/plan.sh course) and approves the new checksum before deploy-engineer may deploy.
```

Two items in this report were superseded afterwards. The stale EMR comment was fixed in follow-up
1. The rationale "(deliberate; a key-ID condition would deny writes with no header)" was corrected
in follow-up 2 (N1).

## WO-14-R07 follow-up 1 (infra-engineer, EMR comment), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R07 follow-up (EMR bootstrap object comment correction)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf (comment lines 288-292 only; the resource and the repair-06 attributes are unchanged). Earlier in WO-14-R07: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\data-lake\main.tf
COMMANDS RUN (WSL, Terraform v1.17.2):
  - terraform fmt -check -recursive (in infra/terraform)
  - in modules/emr: TF_DATA_DIR=$(mktemp -d /tmp/tfwo14r07e.XXXX) terraform init -backend=false -input=false; terraform validate; then rm -rf of the temp dir and removal of the lock file the init created
  - git status --short
TEST RESULTS: not applicable (comment-only change)
VALIDATION RESULTS:
  - fmt: FMT_EXIT=0, no output
  - init: INIT_EXIT=0
  - validate: "Success! The configuration is valid." VALIDATE_EXIT=0
  - cleanup: HAD_LOCK=0, then REMOVED_CREATED_LOCK; NO_TEMP_LEFT
  - plan: not run (not authorized)
  - bash -n: not applicable
  - security scan: not rerun (comment-only change)
  - git status: M infra/terraform/modules/data-lake/main.tf, M infra/terraform/modules/emr/main.tf, ?? docs/agent-runs/phase-14/repair-06.md, ?? test_output.json (untouched)
ASSUMPTIONS: none beyond those in the main WO-14-R07 report
RISKS: none new. The risks from the main WO-14-R07 report still stand: the KMS key ID is not restricted, and a new plan checksum is needed.
MANUAL ACTION REQUIRED: as in the main WO-14-R07 report: human security review of the bucket policy, a plan run authorized by the human, and approval of the new checksum
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer reviews both diffs, then the human authorizes scripts/plan.sh course
```

## WO-14-R07R first review (code-reviewer), verbatim

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-14-R07R (Phase 14, L14), review of WO-14-R07 by infra-engineer
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] infra/terraform/modules/data-lake/main.tf:195 - rationale says a key-ID condition "would also deny headerless writes"; a Null(SSE)=false AND key-id Null/StringNotEquals statement would not - misleads future security review into believing key pinning is infeasible - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: F1 RESOLVED; F2 RESOLVED; F3 RESOLVED; F4 RESOLVED; F5 RESOLVED WITH RESIDUAL RISK (N1); multipart risk RESOLVED. TLS-only deny intact (data-lake/main.tf:169-186). No Allow added and no public access opened. SSE-KMS default with the data CMK on raw, curated and artifacts (66-76, stack/main.tf:146). Ownership clean (infra/** only). Policy logic verified against file contents.
ASSUMPTIONS: IAM and S3 semantics (absent key under negated operators, Null, ANDed conditions, CopyObject destination default encryption, multipart authorization under s3:PutObject) come from reviewer knowledge, not fetched AWS docs; the AWS docs MCP was unavailable to infra-engineer and the reviewer has no fetch tool. Terraform state not inspected.
RISKS: (1) Accepted residual risk: an explicit aws:kms header with another key or the aws/s3 managed key is accepted. (2) Headerless writers still need kms:GenerateDataKey/Decrypt on the data CMK; this is unchanged by this diff and was not re-verified here. (3) No plan was run and tfsec ran 0 checks, so there is no machine assurance of the policy diff. (4) The plan checksum approved in commit db74100 is stale.
MANUAL ACTION REQUIRED: Human must run a fresh plan through scripts/plan.sh (by infra-engineer) after N1 is fixed, confirm only 3 in-place aws_s3_bucket_policy.data updates plus the repair-06 bootstrap object change, and record the new checksum in human-gate.md.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer rewords data-lake/main.tf:195, reruns fmt and validate, then a fresh plan for human approval; quick re-review of the comment-only change.
```

Resolution table from the same review:

| ID | Verdict | Evidence (summary) |
|---|---|---|
| F1 [major] | RESOLVED | S3ObjectStore.scala:52-61 sends no header. `Null false` is false, so the ANDed Deny does not apply. Storage multipart is also headerless and allowed. |
| F2 [major] | RESOLVED | `run-bounded-pipeline.sh:647` is headerless and not denied. A CLI multipart upload is also headerless. |
| F3 [major] | RESOLVED | `run-experiment.sh:190-191` is headerless and not denied. |
| F4 [minor] | RESOLVED | `archive-evidence.sh:270,272` is headerless and not denied. |
| F5 [minor] | RESOLVED WITH RESIDUAL RISK (then N1) | The false claim was removed and the residual risk is stated. The rationale at line 195 was overstated. |
| Multipart | RESOLVED | CreateMultipartUpload is allowed with no header and with `aws:kms`. UploadPart and Complete carry no header and are not denied. |

The same review also verified the following:

- Headerless writes get the data CMK default (data-lake/main.tf:66-76, stack/main.tf:146).
- A headerless CopyObject gets the destination bucket default.
- `DenyInsecureTransport`, the public access block, BucketOwnerEnforced and the logs bucket policy
  are unchanged.
- The EMR comment is accurate.

## WO-14-R07 follow-up 2 (infra-engineer, N1), verbatim

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-14-R07 repair loop, finding N1 (comment accuracy)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\data-lake\main.tf (comment lines 195-197 only; the policy statements are unchanged)
COMMANDS RUN (WSL, Terraform v1.17.2):
  - terraform fmt -check -recursive (in infra/terraform)
  - in modules/data-lake: TF_DATA_DIR=$(mktemp -d /tmp/tfwo14r07n.XXXX) terraform init -backend=false -input=false; terraform validate; then rm -rf of the temp dir and removal of the lock file the init created
  - sed -n '188,198p' main.tf (to confirm the comment text)
  - git status --short
TEST RESULTS: not applicable (comment-only change)
VALIDATION RESULTS:
  - fmt: FMT_EXIT=0, no output
  - init: INIT_EXIT=0
  - validate: "Success! The configuration is valid." VALIDATE_EXIT=0
  - cleanup: HAD_LOCK=0, then REMOVED_CREATED_LOCK; NO_TEMP_LEFT
  - plan: not run (not authorized)
  - bash -n: not applicable
  - security scan: not rerun (comment-only change)
  - git status: M infra/terraform/modules/data-lake/main.tf, M infra/terraform/modules/emr/main.tf, ?? docs/agent-runs/phase-14/repair-06.md, ?? test_output.json (untouched)
ASSUMPTIONS: none new
RISKS: as before: the KMS key ID is not restricted, so explicit aws:kms writes naming another key are accepted. This is now documented as a human decision.
MANUAL ACTION REQUIRED: unchanged: human security review, a plan run authorized by the human, and approval of the new checksum
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of modules/data-lake/main.tf and modules/emr/main.tf, then the human authorizes scripts/plan.sh course
```

## WO-14-R07R re-review (code-reviewer), verbatim

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-14-R07R (Phase 14, L14), re-review of N1 fix by infra-engineer
VERDICT: APPROVE
FINDINGS: none
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: N1 RESOLVED (data-lake/main.tf:195-197). F1-F5 and multipart RESOLVED. DenyOtherEncryption conditions unchanged at lines 207-216 (StringNotEquals aws:kms; Null false). TLS-only deny intact (169-186). Change stays within infra/**.
ASSUMPTIONS: IAM and S3 semantics are from reviewer knowledge (no AWS docs fetched). fmt and validate results are as reported by infra-engineer; I did not observe them.
RISKS: Accepted residual risk: an explicit aws:kms header with a non-data-CMK key, or with no key ID, is accepted. No plan has been run yet. The plan checksum approved in db74100 is stale.
MANUAL ACTION REQUIRED: Fresh plan via scripts/plan.sh (infra-engineer). The human checks for 3 in-place aws_s3_bucket_policy.data updates plus the repair-06 bootstrap object change, then records the new checksum in human-gate.md.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer fresh plan, then human plan approval (L16)
```

## Final finding status

| ID | Status |
|---|---|
| F1 | RESOLVED |
| F2 | RESOLVED (no script change; headerless writes are now allowed) |
| F3 | RESOLVED (no script change) |
| F4 | RESOLVED (no script change) |
| F5 | RESOLVED. Residual risk accepted by human decision: the key ID is not restricted. |
| Multipart | RESOLVED |
| N1 | RESOLVED |

## Orchestrator notes

- The IAM and S3 semantics were checked only from the knowledge of two agents. The AWS docs MCP
  servers were down and no fetch was made. tfsec ran 0 checks on this policy. Neither the plan nor
  a live write has confirmed the behavior yet.
- An explicit `aws:kms:dsse` (DSSE-KMS) write is now denied. Nothing in the repo sends it.
- The course plan checksum approved in `db74100` is stale, because of repair-06 and this repair.
- The partial course apply (repair-06) left billable resources running.

## Status

Ready for the human to do four things:

1. Review the bucket policy change as a security change.
2. Commit repair-06 and repair-07. Both are uncommitted.
3. Re-run `bash scripts/plan.sh course`, and `prod` if wanted.
4. Record the new checksum in the Phase 14 `human-gate.md`.

Expected plan:

- In-place updates to the 3 `aws_s3_bucket_policy.data` resources (raw, curated, artifacts).
- `module.stack.module.emr.aws_s3_object.bootstrap_max_lifetime` as a create (the failed create
  left no state) or an update.
- The creates of the remaining resources the failed apply did not reach.
- No destroy or replace of existing resources.
