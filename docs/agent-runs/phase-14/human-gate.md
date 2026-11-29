Phase 14 human gate

Status. First plan approved and a real apply was attempted. The apply hit three problems and stopped partway through. All three are now fixed. A new plan has been generated and is approved below. Not yet applied.

First plan reviewed. Course environment, 190 resources to add, 0 to change, 0 to destroy, 0 to replace, 0 to import. Plan checksum 263f647618c79442038e0910860eeb933cdf1bdc6a77d81e3c7288c8151317cc, against commit d246edc30295b67a97319e63861d9e74635867be.

Review performed directly against the saved plan text. Checked for open inbound access, found none, only the expected outbound HTTPS rules and the public subnet's default route to the internet gateway. Checked every Principal equal to a star, all seven are Deny statements enforcing encrypted and secure transport, the standard safe pattern. Checked every Resource equal to a star, four are KMS key policies scoped to the key itself with conditions limiting which AWS service can use them, two are the permissions boundary already reviewed across three rounds in Phase 12. Nothing new or unexpected found.

Separately, this phase found and fixed a real defect before this plan could even run. The flow log resource's count depended on a value only known after apply. Fixed, reviewed APPROVE, recorded in repair-05.md.

PLAN-APPROVED environment=course plan_sha256=263f647618c79442038e0910860eeb933cdf1bdc6a77d81e3c7288c8151317cc git_sha=d246edc30295b67a97319e63861d9e74635867be approver=salwa approved_on=2026-11-15

First real apply. Run with deploy.sh against the approved plan above. It stopped partway through with three separate problems.

Problem one. EMR requires a one time account level service subscription that only the AWS root user can activate. This had never been turned on for this account. Fixed by activating it as root. No code change needed.

Problem two. The data lake bucket policy denied any upload that did not explicitly set the SSE KMS encryption header. The EMR module's bootstrap object upload did not set that header, so it was denied. Root caused from the live bucket policy and the module code. Fixed in two steps, recorded in repair-06.md and repair-07.md. Repair-06 added the explicit encryption arguments to the bootstrap object. Repair-07 loosened the bucket policy itself so it only denies an explicit non KMS header, instead of requiring the header on every upload. This also fixed four related findings in the application's storage writes and in three scripts, none of which needed any code change once the policy was loosened. Both repairs got a read only code review with a final verdict of APPROVE.

Problem three. The DynamoDB table name the apply wanted to create collided with a leftover table from Phase 8 testing, named scholarchain-dev-RunLedger. Along with that table, Phase 8 also left a leftover curated bucket and a leftover vector bucket with five vector indexes, all from earlier bounded ingestion testing, none of them tracked by Terraform. Decision made to delete all of these with cleanup.sh rather than import them, since DynamoDB table names cannot be changed and an import would have forced an immediate replace anyway. Run with a dry run first to confirm the inventory, a second dry run to confirm the deletion plan, then executed for real with a table backup taken first. Result, 11 actions, 25597 objects deleted, table backup created, nothing left behind.

New plan after the fixes. Course environment, 35 to add, 6 to change in place, 0 to destroy, 3 to replace, 0 to import. Plan checksum 2a34c3bb92840d0d9e254ecf73148f58da638c36367fdd0469196d5f5567ea30, against commit 66bfb3cd54960cff230ecc8b623ff7763a3404f8.

Review of the new plan. The 35 adds are the resources the first apply never reached. The 3 changes to the data lake bucket policies are the repair-07 fix taking effect. The 3 replacements are the api, ingestion, and loader ECS task definitions. Task definitions are immutable in AWS, so any change to the container image forces a new revision rather than an update, and the image tag embeds the commit sha, which changed with this commit. Nothing stateful is destroyed, the old revision simply stops being active. The remaining 3 in place changes are the step function IAM policy and the two step function state machines, which reference the task definition ARNs directly. Terraform cannot compute their new value at plan time because it depends on a resource being replaced, so it shows the whole block as unknown, even though the actual permissions are not substantively changing. Destroy count is 0 throughout.

PLAN-APPROVED environment=course plan_sha256=2a34c3bb92840d0d9e254ecf73148f58da638c36367fdd0469196d5f5567ea30 git_sha=66bfb3cd54960cff230ecc8b623ff7763a3404f8 approver=salwa approved_on=2026-11-18

Next steps. Run deploy.sh with this approved plan. Then push the service images with package.sh once the ECR repos and real task definitions exist. Then run smoke-test.sh. Then run the bounded pipeline for hadoop, then spark, then load. Then archive the evidence.

Second apply attempt. Ran with deploy.sh against the plan approved above. It got much further this time, creating most of the remaining resources, but failed on module.stack.module.observability.aws_cloudwatch_dashboard.this. AWS rejected the dashboard body because three widgets used flatten() to build their metrics list, which collapsed each row into one flat list of strings instead of keeping rows as arrays. Fixed in repair-08.md by switching to concat with the splat operator so each row stays an array, and by leaving out any widget that would end up with no metrics. Read only code review verdict APPROVE.

New plan after the dashboard fix. Course environment, 1 to add, 4 to change in place, 0 to destroy, 3 to replace, 0 to import. Plan checksum 4cae98c039fac825c5049515df669b88bd312c8274f16a42672cdf235d7935ca, against commit 45f89530fcc2bcf6f3dbc4706637fc993cc6ffa5.

Review of this plan. The 1 add is the CloudWatch dashboard itself, now fixed. The 3 replacements are again the api, ingestion, and loader task definitions, since the image tag is tied to the commit sha and this commit changed it, same as the previous plan. An image was pushed to ECR for this exact commit before this plan was approved. The 4 in place changes are the step function state machines and the step function IAM policy, which reference the task definition ARNs and update downstream of the task definition replacement. Destroy count is 0.

PLAN-APPROVED environment=course plan_sha256=4cae98c039fac825c5049515df669b88bd312c8274f16a42672cdf235d7935ca git_sha=45f89530fcc2bcf6f3dbc4706637fc993cc6ffa5 approver=salwa approved_on=2026-11-18

Next steps. Retry deploy.sh with this approved plan. Then run smoke-test.sh. Then run the bounded pipeline for hadoop, then spark, then load. Then archive the evidence.

EMR cluster turned on. course.tfvars emr.cluster_enabled changed from false to true, so the real hadoop and spark pipeline run can use an actual cluster. This will cost real money per hour while the cluster runs, and it gets turned off again once the pipeline run finishes.

New plan after turning on the cluster. Course environment, 3 to add, 5 to change in place, 0 to destroy, 3 to replace, 0 to import. Plan checksum 9e2c97f30b4372a24eb6fbc9d89467ab0366124c9151c1127083237ed31c00f8, against commit 2ca0fcc54bcd52c40a4ad4e7d35a0acc2849169d.

Review. The 3 adds are the EMR cluster, its managed scaling policy, and a new alarm for failed EMR applications, all expected from turning the toggle on. The 3 replacements are again the api, ingestion, and loader task definitions, since the image tag is tied to the commit sha and this commit changed it. An image was pushed to ECR for this exact commit before approval. The 5 in place changes are the step function state machines and IAM policy from the task definition replacement, plus the CloudWatch dashboard picking up the new EMR alarm widget. Destroy count is 0.

PLAN-APPROVED environment=course plan_sha256=9e2c97f30b4372a24eb6fbc9d89467ab0366124c9151c1127083237ed31c00f8 git_sha=2ca0fcc54bcd52c40a4ad4e7d35a0acc2849169d approver=salwa approved_on=2026-11-18

Next steps. Apply this plan. Then build the real hadoop run configuration from the deployed outputs, get it approved, and run the bounded pipeline.

EMR cluster test. Turned the cluster on to try the pipeline run, but it failed to boot and every instance timed out during bootstrap. The cluster never made it into Terraform state, so turning it back off needed no destroy. The pipeline run is phase 15 work, so it moves there.

Final plan for phase 14. Course environment, 0 to add, 4 to change in place, 0 to destroy, 3 to replace, 0 to import. Plan checksum 442c4bd5dc9f52849903e4c36c29695d2a3addb98dc6fa9bde6665bb4731843f, against commit 8eb047fc4a978e39a7bf6902736b61d8c3475e20. The 3 replacements are again the api, ingestion, and loader task definitions from the commit's new image tag, with the image already pushed to ECR. The 4 in place changes are the same step function references as before. Destroy count is 0.

PLAN-APPROVED environment=course plan_sha256=442c4bd5dc9f52849903e4c36c29695d2a3addb98dc6fa9bde6665bb4731843f git_sha=8eb047fc4a978e39a7bf6902736b61d8c3475e20 approver=salwa approved_on=2026-11-18

Phase 14 status. Deploy succeeded, image digests match the deployed revisions, smoke test passed with 0 failures, no critical alarms. The deployment report is archived under the evidence root.

Retroactive ratification, recorded 2026-11-28 in Phase 17. Commit 374a534 on 2026-11-19 added a DynamoDB delete and batch write block to .claude/hooks/guard-dangerous.sh. The change was made on the human's instruction, only tightens the hook, and was not recorded in any gate at the time. It is ratified by salwa on 2026-11-28. The missing record is noted as a factory process gap in reports/final-report.md.
