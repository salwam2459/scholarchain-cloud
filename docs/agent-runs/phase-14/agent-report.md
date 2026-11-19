# Phase 14: agent reports

A summary of the real work done in Phase 14, assembled by the orchestrator on the human's explicit instruction. Each owning agent's final report and each code-reviewer report are already recorded verbatim in `repair-05.md` through `repair-08.md`, and are not copied here. Live AWS actions in this phase (plan, apply, cleanup, deploy, smoke test, EMR cluster test) were run by the human through the approved scripts and are recorded in `human-gate.md`. No agent ran `terraform apply`, `deploy.sh`, `smoke-test.sh`, `cleanup.sh`, or any other command against AWS.

Baseline: Phase 13 `human-gate.md` status APPROVE, commits `bbb187d` and `b3848e3`.

---

## 1. Before the first apply: flow log count (repair-05)

- Failure. The human's first course `terraform plan` stopped with "Invalid count argument" at `infra/terraform/modules/network/main.tf:50` (`aws_flow_log.this`). The count depended on the logs bucket ARN, which is unknown until apply.
- Repair. WO-14-R05, `infra-engineer`. Added a plain boolean `enable_flow_logs` that drives the count, kept the ARN in the resource body, and added a precondition so "enabled with a null ARN" fails clearly. `fmt` and `validate` passed for the network module, course, and prod.
- Review. WO-14-R05R, `code-reviewer`: VERDICT APPROVE.
- Commit. `d246edc`.
- Plan approved. 190 to add, 0 to change, 0 to destroy. `plan_sha256=263f647618c79442038e0910860eeb933cdf1bdc6a77d81e3c7288c8151317cc git_sha=d246edc30295b67a97319e63861d9e74635867be`.

## 2. First apply: three blockers

The human ran `deploy.sh` against the approved plan. It stopped partway through, with three separate problems.

### Blocker 1: EMR account level subscription

EMR needs a one time, account level service subscription that only the AWS root user can turn on, and it had never been turned on for this account. Fix: the human activated it as root. No code change was needed and no agent was involved.

### Blocker 2: S3 PutObject denied for a missing encryption header (repair-06, repair-07)

- Failure. S3 `PutObject` AccessDenied on `aws_s3_object.bootstrap_max_lifetime` (`infra/terraform/modules/emr/main.tf`). The data lake `DenyOtherEncryption` statement used `StringNotEqualsIfExists`, so a request with no SSE header was denied. The object sent no header.
- Repair 06. WO-14-R06, `infra-engineer`. Added `server_side_encryption = "aws:kms"`, `kms_key_id = var.kms_key_arn` (the same data CMK as the bucket default), and `bucket_key_enabled = true`. Replaced `etag` with `source_hash`, because an SSE KMS ETag is not the content MD5. WO-14-R06R, `code-reviewer`: VERDICT APPROVE. That review also raised findings F1 to F5: the policy denied every headerless write, which affected `S3ObjectStore.putIfAbsent`, `run-bounded-pipeline.sh`, `run-experiment.sh`, and `archive-evidence.sh`, and the policy comment was inaccurate. It also flagged a risk to multipart uploads that it had not checked.
- Human decision. Loosen the bucket policy instead of changing application code or scripts.
- Repair 07 (security change: bucket policy). WO-14-R07, `infra-engineer`. `DenyOtherEncryption` now combines `StringNotEquals ["aws:kms"]` with `Null ["false"]`, so it denies only a write that explicitly sets a non KMS header. Headerless writes get the bucket default (SSE KMS with the same CMK). Multipart UploadPart and CompleteMultipartUpload carry no header, so the statement does not apply to them. The comment was rewritten (F5). F2 to F4 needed no code change once the policy was loosened. The first review (WO-14-R07R) returned REQUEST_CHANGES on a comment accuracy finding (N1). `infra-engineer` fixed N1, and the re review returned VERDICT APPROVE.
- Commit. `66bfb3c` (repair-06 and repair-07).

### Blocker 3: DynamoDB RunLedger name collision with Phase 8 leftovers

- Failure. The table the apply wanted to create collided with `scholarchain-dev-RunLedger`, a table left over from Phase 8 testing. Phase 8 had also left behind a curated bucket and a vector bucket with five vector indexes. None of these were tracked by Terraform.
- Human decision. Delete the leftovers with `cleanup.sh` instead of importing them, because DynamoDB table names cannot be changed and an import would have forced an immediate replace.
- Fix. The human ran `cleanup.sh`: a dry run to confirm the inventory, a second dry run to confirm the deletion plan, then the real run with a table backup taken first. Result: 11 actions, 25597 objects deleted, table backup created, nothing left behind.

Replan approved. 35 to add, 6 to change, 0 to destroy, 3 to replace. `plan_sha256=2a34c3bb92840d0d9e254ecf73148f58da638c36367fdd0469196d5f5567ea30 git_sha=66bfb3cd54960cff230ecc8b623ff7763a3404f8`.

## 3. Second apply: CloudWatch dashboard body (repair-08)

- Failure. The second apply got much further, but then failed on `module.stack.module.observability.aws_cloudwatch_dashboard.this`. AWS rejected the dashboard body because widget 2's `metrics` held plain values instead of arrays.
- Root cause. Three widgets built `metrics` with a recursive `flatten()`, which collapsed each widget's rows into one flat list of strings.
- Repair. WO-14-R08, `infra-engineer`. Replaced `flatten([...])` with `concat([], [...]...)`, which keeps each row as an array, and dropped any widget that would end up with no metrics. `fmt` and `validate` passed for the observability module, course, and prod. tfsec found no problems. WO-14-R08R, `code-reviewer`: VERDICT APPROVE, with one minor risk note: no `.tftest.hcl` exists to catch a wrong dashboard shape before apply.
- Commit. `45f8953`.
- Plan approved. 1 to add, 4 to change, 0 to destroy, 3 to replace. `plan_sha256=4cae98c039fac825c5049515df669b88bd312c8274f16a42672cdf235d7935ca git_sha=45f89530fcc2bcf6f3dbc4706637fc993cc6ffa5`.

## 4. Deploy and smoke test

The human ran the deploy through `deploy.sh`. Recorded in `human-gate.md` as the Phase 14 final state: the deploy succeeded, the image digests match the deployed task revisions, `smoke-test.sh` passed with 0 failures, and no critical alarms fired. The deployment report is archived under the evidence root.

## 5. EMR cluster activation test (deferred to Phase 15)

- `course.tfvars` `emr.cluster_enabled` was changed from `false` to `true` (commit `2ca0fcc`) so that the bounded pipeline could use a real cluster. Plan approved: 3 to add, 5 to change, 0 to destroy, 3 to replace. `plan_sha256=9e2c97f30b4372a24eb6fbc9d89467ab0366124c9151c1127083237ed31c00f8 git_sha=2ca0fcc54bcd52c40a4ad4e7d35a0acc2849169d`.
- Result. The cluster failed to boot. Every instance timed out during bootstrap. The cluster never reached Terraform state, so turning it back off needed no destroy.
- Decision. The cluster was turned back off (commit `8eb047f`), and the bounded pipeline run moves to Phase 15. The final Phase 14 plan was approved: 0 to add, 4 to change, 0 to destroy, 3 to replace. `plan_sha256=442c4bd5dc9f52849903e4c36c29695d2a3addb98dc6fa9bde6665bb4731843f git_sha=8eb047fc4a978e39a7bf6902736b61d8c3475e20`.

## Open items carried to Phase 15

- Diagnose the EMR bootstrap timeout, then run the bounded Hadoop, Spark, and load pipeline.
- The repair-08 reviewer noted that dashboard shape errors are only caught at apply, because there is no Terraform test (owner `infra-engineer`).
