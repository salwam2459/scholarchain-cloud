Phase 12 human gate

The orchestrator drafted this file on the human's explicit instruction (prompt 3 in prompt.md), for human review before commit. Nothing is committed.

Status. Infrastructure and scripts (L15): APPROVE. code-reviewer's third-round verdict, after repair-02, was APPROVE with no critical or major findings remaining. Guard hook change (L01): NOT RATIFIED. code-reviewer returned REQUEST_CHANGES with 1 critical and 7 major findings. See "Guard hook change" below.

Scope of the phase. infra-engineer authored the full Terraform tree under infra/terraform and the operational scripts under scripts. Nothing touched AWS: no terraform plan, apply, destroy, real-backend init, import, or aws call was made by any agent. There is therefore no plan checksum in this gate.

Prompt note. Prompt 1 arrived cut off at "Those commands". The orchestrator read it as "those commands are reserved for a later human-gated step". The human did not correct that reading.

Decisions made during this phase, in order.

1. Four remaining minor findings from code-reviewer round 3. Accepted as residual risks. No repair round, because none is critical or major and the gate requires only that no critical or major finding remains.

1a. PowerUserAccess on the deployer, and reach through existing resources (identity/main.tf deployer section). The deployer can run code under roles already attached to existing resources: Lambda UpdateFunctionCode, CodeBuild StartBuild, SSM SendCommand, and EMR AddJobFlowSteps on an existing cluster. Accepted because this is a solo account, not shared. If the account is ever shared, this must be revisited before TF_VAR_deployer_trusted_principal_arns is set.

1b. API key readable through CloudWatch Logs. The deployer could run the api task definition with a command override that prints its environment, then read the logs. Accepted, because the deployer is only ever operated by the human.

1c. Neptune final snapshot name collision. The final snapshot is always named <identifier>-final, so a second deletion of the prod cluster fails. It fails closed and no data is lost. Accepted. If this happens, the human must rename or delete the existing <identifier>-final snapshot manually before the delete can proceed.

1d. EMR cluster not terminated after a createCluster.sync timeout. Accepted. The idle timeout and the max lifetime already backstop it.

2. The misleading boundary comment at identity/main.tf lines 343 to 346. Fixed outside a repair round, as ordered. The comment now says what the boundary blocks and what it does not: PassRole only to role/<prefix>-* for the five listed services, instance-profile hand-off denied, deployer roles never passable. It also names the existing-resource and PowerUserAccess reach accepted in 1a. Comment only; no policy, resource or variable changed. terraform fmt -check and validate passed.

3. The five decisions proposed in infra/terraform/README.md. All five accepted as proposed. The README and the module comments now say ACCEPTED, and no "PROPOSED" remains under infra/terraform.

3a. The AWS-owned key on the five new operational DynamoDB tables: RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry. Phase 9 decision 12 covered only QueryAudit; this extends it.

3b. Point in time recovery off on QuerySession. It is short-lived and expires through TTL. This matches the job registry, Phase 11 decision 7.

3c. Course defaults with NAT and Neptune off except during bounded run windows, to stay within the 25 USD course budget from the Phase 8 human gate. Each window is a tfvars change, a plan, human approval and a deploy.

3d. Destroy protection through the deploy.sh and cleanup.sh guards rather than prevent_destroy everywhere. deploy.sh refuses any stateful replace or delete in a persistent environment, and cleanup.sh refuses persistent environments. The exception: prevent_destroy stays on the vector bucket and the five indexes in prod.

3e. The permissions boundary and deployer design as built and reviewed.

4. Guard hook gap. The human ordered factory-engineer to fix it in this phase: close the bash -n executor bypass for scripts run from inside scripts/, and stop ordinary words such as "aws spend" and "apply" in prose from triggering it. Outcome below.

5. Known follow-ups recorded for later phases. No decision needed now.

5a. Phase 13, service-engineer. There is no HTTP server entry point for ApiApplication, no loader entry points for DynamoDbManifestLoader, NeptuneManifestLoader and ServingRowLoader, and the deployment HOCON for SCHOLARCHAIN_CONFIG_FILE is not packaged into the image. Until these exist, api_service_enabled stays false and the api and loader commands stay empty.

5b. Phase 14, experiment-engineer. There is no experiment manifest format under experiments/**, so scripts/run-experiment.sh was not authored.

Defects found and resolved, by repair file.

repair-01.md. Round 1: M1 to M5 (major) and m1 to m5 (minor).
- M1. The deployer could escalate to admin.
- M2. cleanup --execute could never match its checksum.
- M3. The deploy gates read side files that the approved checksum did not cover.
- M4. The API could run over plaintext HTTP in a persistent environment.
- M5. The course configuration exceeded the 25 USD budget.
All fixed except m5, which was partly fixed (no automatic terminate on abort). The re-review raised N1 to N5.

repair-02.md. Round 2: N1 to N5, plus two routed risks, R-a and R-b.
- N1 (major). The workload boundary allowed PassRole on "*".
- N2. Prefix wildcards overlapped across environments.
- N3. Ending a Neptune window needed cleanup_mode.
- N4. The timeout check ignored terminate retries.
- N5. The plaintext check matched only the literal 0.0.0.0/0.
- R-a. The vector indexes had no protection against a direct destroy.
- R-b. The deployer could read secrets.
All fixed, R-a in part (see 3d). The re-review returned APPROVE with the four minors in decision 1.

Write scope, checked by the orchestrator with git after rounds 2 and 3: every L15 change is under infra/** and scripts/**. scripts/run-bounded-pipeline.sh and infra/terraform/modules/serving-tables/iam.tf are unchanged from HEAD. The only change to serving-tables is versions.tf, where the provider upper bound went from < 6.0.0 to < 7.0.0.

Checks reported by infra-engineer (WSL: terraform 1.17.2, tfsec 1.28.14, shellcheck 0.8.0; checkov not installed).

terraform fmt -check -recursive: rc 0.

terraform init -backend=false and terraform validate: "Success! The configuration is valid." for the three roots (course, prod, bootstrap/state-backend) and all 13 modules. Provider hashicorp/aws pinned to exactly 6.73.0 in the roots; modules use >= 6.0.0, < 7.0.0.

bash -n through scripts/check.sh: ok, 16 files.

shellcheck: fails only on the four pre-Phase-12 scripts accepted as cosmetic in Phase 11 (pipeline-common.sh, run-bounded-pipeline.sh, run-embedding-ingestion.sh, wsl-sync.sh). No warnings in any new or edited script.

tfsec after repair-02:
- modules: 546 passed, 119 potential;
- environments/prod: 307 passed, 75 potential;
- bootstrap: 10 passed, 1 potential.
Every class is justified in the README scanner table.

Guard hook change (L01, factory-engineer). Not ratified.

What factory-engineer delivered:
- modified .claude/hooks/guard-dangerous.sh: a shell-aware lexer and command classifier for the TF-APPLY-DESTROY, AWS-*, SECRET-READ and SCRIPT-EXECUTOR rules;
- modified .claude/hooks/validate-agent-files.sh: two probes flipped to allow read-only git diff and git log -p of a script, and a new V21 check;
- new .claude/hooks/tests/guard-dangerous.test.sh.

It reported a regression harness result of 155 passed, 0 failed, and a validator result of 268 passed, 0 failed, 0 warnings. The full patch is saved as docs/agent-runs/phase-12/guard-dangerous-L01.patch. The orchestrator verified its sha256 as 1092eca60d4d7e06517a388ec6a9b4dbe7e726120e23f2abd92c9ccc3754a766, and the file sha256 values match the report.

code-reviewer verdict: REQUEST_CHANGES. The new guard allows several inputs that HEAD blocked, against the order not to weaken any true positive. The reviewer worked from the code only and ran nothing.
- Critical: a here-document reaching a shell through process substitution is treated as inert data and stripped before every rule.
- Major: awk system() running its here-document input.
- Major: cp, mv and ln treated as read-only, so a script can be run under a new name. This reopens goal A.
- Major: echo or printf written to a file and then run.
- Major: data here-document stripping applied to every rule, not only the four groups in scope (DB-destructive, SDK delete, force push, git driver config, pipe to shell).
- Major: the validator probe flips rely on a .git/ ownership protection the reviewer could not find, so an INI-form diff driver planted in .git/config could run a script through git diff.
- Major: brace expansion hides .env and script names from the per-word checks.
- Major, plausible: a large command may exceed the 15 s hook timeout and fail open.
- Minor: the harness has no cases for any of these.
- Minor: git log --format=%G is now allowed.

Human decision. Revert, not repair in place. The three hook files, guard-dangerous.sh, validate-agent-files.sh, and the new test file, have been reverted to their Phase 11 committed versions. The weakened guard is no longer active. The repair is routed to factory-engineer as its own task, to be finished and re-reviewed before Phase 14, since that phase runs real applies against AWS. It does not block or delay the Phase 12 infrastructure commit, which is unrelated code.

Remaining risk.

1. Resolved. The modified guard-dangerous.sh was reverted to its Phase 11 committed version before this gate closed. The guard hook fix itself remains open work, tracked separately, to finish before Phase 14.

2. Every AWS fact marked UNVERIFIED stays UNVERIFIED, because the terraform, aws-api, aws-docs and github MCP servers did not connect in this session. That includes:
- the minimum provider version for S3 Vectors;
- the S3 Vectors import ID formats and IAM action names;
- the S3 Vectors indexing KMS principal;
- the Neptune engine versions and parameter family;
- the emr-7.0.0 component versions;
- whether the boundary covers AmazonEMRServicePolicy_v2;
- iam:PermissionsBoundary evaluation on Put, Delete, Detach and AttachRolePolicy.

3. Cost. 25 USD holds only if NAT and Neptune windows stay short, by the agent's estimate about 20 hours of NAT and 40 hours of Neptune a month. The budget only sends alerts.

4. Other documented residuals in the README:
- prevent_destroy covers only the vector resources; other prod stateful resources rely on service-level protection;
- an aborted pipeline execution leaves its EMR cluster running until idle timeout or max lifetime;
- the deployer keeps PowerUserAccess data-store and SSM reads;
- QueryAudit's hard-wired deletion protection blocks a full course teardown until a reviewed serving-tables change.

Manual actions before any deployment, in order.

1. Review the IAM, KMS, security group and bucket policy changes, and the tfsec results in the README.
2. Set a verified neptune.engine_version in course.tfvars and prod.tfvars. It is set to VERIFY-ME, so any plan fails until then.
3. Apply infra/terraform/bootstrap/state-backend once with local state. Fill in a backend.hcl kept outside the repository.
4. Run the first apply of the boundary and deployer changes with an administrator principal. The deployer is denied changes to itself and to the boundary.
5. Do not set TF_VAR_deployer_trusted_principal_arns unless decision 1a still holds (solo account).
6. Run bash scripts/plan.sh course --backend-config <file>.
7. Check the plan summary: stateful_replace_or_delete is 0. With the Phase 8 import, check that there are 10 imports and no "must be replaced" on the vector bucket, the indexes, the curated bucket or RunLedger. The vector bucket import target is aws_s3vectors_vector_bucket.this[0].
8. Record plan_sha256 in a later gate.
9. Optionally re-run bash -n and shellcheck yourself on deploy.sh, rollback.sh, smoke-test.sh, archive-evidence.sh and cleanup.sh.

Accepted commit hash. Pending. Not committed; awaiting human review of this file.
