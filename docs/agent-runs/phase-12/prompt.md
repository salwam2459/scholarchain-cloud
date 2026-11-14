# Phase 12: prompts

The human's prompts to the orchestrator for Phase 12, verbatim and in order. The orchestrator assembled this file on the human's explicit instruction and changed nothing inside the prompts.

Note: prompt 1 arrived cut off mid-sentence at "Those commands". The orchestrator read it as "those commands are reserved for a later human-gated step", passed that reading to infra-engineer, and asked the human to confirm or correct it. The human did not correct it.

---

## Prompt 1: start Phase 12 (verbatim, as received)

Start Phase 12 of ScholarChain under the standing gated process. Use the infra-engineer agent to create the ScholarChain AWS infrastructure under infra/terraform and the approved operational scripts under scripts.

Required Terraform modules or equivalent organization.

1. Foundation. Provider versions pinned. Remote state design documented. Required tags. Budget and cost allocation tags where the course account allows.

2. Network. VPC in at least two Availability Zones. Public subnets only for approved ingress components. Private application and data subnets. Route tables, NAT or controlled egress, and VPC endpoints where justified. Security groups chained by service role rather than broad CIDR access.

3. Identity and encryption. Least privilege roles for EMR, ECS tasks, Step Functions, deployment execution, loaders, and runtime readers. Separate runtime and deployment permissions. KMS keys or approved AWS managed encryption choices. Secrets Manager records referenced by ARN, never secret values in Terraform source or plans.

4. Data lake. Raw, curated, graph, RAG, artifact, log, and report S3 buckets or prefixes. Versioning where needed. Encryption, public access blocking, lifecycle rules, and deletion safeguards. Glue catalog resources when used.

5. EMR. Hadoop and Spark applications. Managed scaling or instance fleet policy. Log and bootstrap configuration. Bounded default capacity. Spot task capacity only when failure behavior is handled.

6. DynamoDB. Required tables and indexes, matching what already exists in code: RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry, ResearcherMetricCache, and the job registry table from Phase 11. On demand or autoscaled provisioned capacity with justification. Point in time recovery where appropriate, consistent with the decisions already made in earlier phases.

7. Neptune. Cluster or serverless configuration. Subnet and parameter groups. Encryption, backups, deletion protection for non ephemeral environments. Loader role and read only runtime role.

8. S3 Vectors. Vector bucket resources. Index resources for all 5 required indexes. Encryption, tags, and access policies. Use current Terraform provider resources supported at implementation time and pin the provider version.

9. Optional OpenSearch. Deploy only if an implemented and evaluated hot or hybrid tier actually uses it. If ScholarChain does not use one, state that plainly and skip this module.

10. Runtime compute. ECR repositories with immutable Git SHA tags and scan on push. ECS cluster and Fargate task definitions. Services for query, graph retrieval, vector retrieval, ranking, answer synthesis, verification, and workers, or a justified consolidation that preserves independent scaling where needed. Internal service discovery and approved ingress.

11. Workflow and messaging. Step Functions state machines. SQS queues and dead letter queues. EventBridge rules when used.

12. Observability. CloudWatch log groups. Dashboards and alarms. Metrics for EMR, ECS, SQS, Neptune, DynamoDB, S3 Vectors clients, API latency, LLM usage, and errors.

13. Cost and safety. Bounded defaults. Environment specific variable files without secrets. Deletion protection for stateful resources in persistent environments. An explicit cleanup mode for the course environment.

Required scripts: plan.sh, deploy.sh, rollback.sh, smoke-test.sh, run-bounded-pipeline.sh, cleanup.sh. scripts/cleanup.sh already exists from Phase 11, extend it rather than replace it, and keep run-bounded-pipeline.sh consistent with the existing one.

Script requirements. Bash strict mode. No interactive prompts inside agent run scripts. Refuse dirty source trees before deployment. Tag images by Git SHA. Print greppable step markers. Verify the deployed revision. Fail loudly with evidence. Never hide terraform plan output. Cleanup requires explicit human invocation and lists affected resources before deletion.

Do not run terraform plan, apply, init against a real backend, or anything that touches AWS. Those commands

---

## Prompt 2 (verbatim)

continue

---

## Prompt 3: gate decisions (verbatim)

Record these human decisions for Phase 12 and finish the gate.

On the four remaining minor findings. Accept all four as residual risks. Do not run a repair round for them, they are minor, not critical or major, and the gate only requires no critical or major finding remaining.
1. PowerUserAccess role reuse risk. Accepted because this is a solo account, not shared. Record that if the account is ever shared, this must be revisited before setting TF_VAR_deployer_trusted_principal_arns.
2. API key readable through CloudWatch Logs if the deployer runs a task that prints its environment. Accepted as residual risk since the deployer is only ever operated by the human.
3. Neptune final snapshot name collision on a second prod deletion. Accepted. Document that a manual snapshot rename or delete is needed if this happens.
4. EMR shutdown skip on timeout. Accepted. Already backstopped by the idle timeout and max lifetime.

Separately, not a repair round, have infra-engineer fix the misleading code comment at identity/main.tf lines 343 to 346 so it accurately describes what the boundary blocks.

On the five proposed decisions in the README under Decisions PROPOSED here. Accept all five as proposed.
a. Use the AWS owned key on the new DynamoDB tables.
b. Keep point in time recovery off on QuerySession.
c. Course defaults with NAT and Neptune off except during run windows.
d. Destroy protection through the deploy and cleanup guards rather than prevent_destroy everywhere, except where prevent_destroy already protects the vector bucket and indexes in prod.
e. The permissions boundary and deployer design as built and reviewed.

On the guard hook gap. Have factory-engineer fix it now, not later. Close the bash -n executor gap for scripts run from inside scripts/, and narrow the false positive matching so ordinary words like aws spend and apply inside other words or sentences stop triggering it.

On the two open items for service-engineer and experiment-engineer, the HTTP server entry point and the experiment manifest format. No decision needed now. Record them in human-gate.md as known follow ups for Phase 13 and Phase 14.

Finish assembling the evidence files under docs/agent-runs/phase-12/: prompt.md, the agent reports, the three review rounds, repair-01.md, repair-02.md, and human-gate.md with all of the above recorded. Do not commit yet. Paste the full human-gate.md back for human review first.
