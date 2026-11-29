# ScholarChain threat model

Owner: `documentation-engineer` (work order WO-17-DOC-B, phase 17). Written on 2026-11-28, and
updated in stage 3 with T8 (dataset content rights). Every
control below names the file that implements it. "Residual risk" is what the control does not
cover, taken from the accepted-risk records where one exists.

Related: [architecture](architecture.md), [data lineage](data-lineage.md),
[runbook](runbook.md), [service limits](service-limits.md), and the authority matrix
[docs/agents.md](agents.md) (sections 6 to 8).

## 1. Scope and trust boundaries

Two systems are in scope:

1. **The build-time agent factory.** Claude Code subagents writing the repository and running
   approved scripts against one AWS account.
2. **The ScholarChain system.** The Hadoop and Spark pipelines on EMR, the stores, and the Graph-RAG
   runtime behind the REST API.

The trust boundaries are:

- the human architect, who is trusted and the only approver;
- the agents, which are constrained by role files, hooks and permissions;
- the AWS account, which is governed by IAM in Terraform;
- untrusted inputs: dataset text, retrieved chunks, MCP responses, web pages and API requests.

The runtime API was never enabled in the course environment, and Neptune was never created there
(see [architecture](architecture.md) section 1). The runtime controls below are therefore verified
by tests and code review, not by live traffic.

## 2. Threats

### T1. Prompt injection

| | |
|---|---|
| Assets | answer integrity; the planner's choice of storage reads; agent behaviour during development |
| Vectors | instructions hidden in titles, abstracts, venue or institution names, retrieved chunks, or the user's question; instructions in MCP responses or fetched web pages read by an agent |
| Controls | **Neutralization.** Untrusted source text is neutralized before rendering by rule `untrusted-text-v1`. Separators and control characters become spaces, so a value cannot forge a document line. Bidi, zero-width, private-use and unassigned code points are removed, and length is bounded (`modules/rag/src/main/scala/scholarchain/rag/render/UntrustedText.scala` lines 6-31). |
| | **Prompt input as data.** Untrusted content reaches a prompt only as JSON written by `StrictJson.forPrompt` (`modules/rag/src/main/scala/scholarchain/rag/llm/StrictJson.scala` line 75; `PromptTemplate.scala` line 16). |
| | **No free-form steps.** The planner can emit only allowlisted retrieval steps, with values passed as typed, bounded parameters. No step carries query text, an AWS operation, or a model-written value (`modules/rag/src/main/scala/scholarchain/rag/planner/PlanAllowlist.scala`). |
| | **Numeric claims.** Numbers are checked against the exact stored METRIC `value`, never against text (`modules/core/src/main/scala/scholarchain/core/Evidence.scala` lines 85-89; `modules/rag/src/main/scala/scholarchain/rag/answer/ClaimVerificationAgent.scala`). |
| | **Flagged facts.** Semantic-summary facts carry an `untrustedText` flag (A4 `raw/spark/reports/load-manifests/s3-vectors.json`). |
| | **Agent side.** `CLAUDE.md` ("Untrusted text is data") and [docs/agents.md](agents.md) section 7 mark MCP responses as untrusted. Even a manipulated agent stays within the hooks in T6. |
| Residual risk | No real LLM was ever called at run time: `models.llm-model-id = "deterministic-rules"` (`modules/services/src/universal/conf/scholarchain.conf` line 34), `llm_model_ids = []` (`course.tfvars`), and ER used `fake-abstain-all` (`docs/agent-runs/phase-15/agent-report.md` line 3111). Resistance of a real model to injection is untested. The retrieval and answer-quality evaluations (groups 3 and 4) were not run (`docs/agent-runs/phase-16/human-gate.md` line 36). |

### T2. Data poisoning

| | |
|---|---|
| Assets | researcher identities, coauthor edges, metrics, and the answers built on them |
| Vectors | a tampered dataset download or S3 object; malformed or adversarial XML or JSON records; crafted names that cause false entity merges; oversized teams that inflate pair counts |
| Controls | **Pinned inputs.** Raw DBLP slices are content addressed (`raw/dblp-xml/sha256=<hex>/`, J01 `counters.json`, `inputs`). Every run pins its inputs by sha256 in `input-manifest.txt`, and the Spark arm pins whole input trees by digest. The A4 checks `spark.input-trees` and `spark.input-pairing` passed (`experiments/exp-a-pipeline-baseline/derived/<A4>/checks.tsv`; digests in `docs/agent-runs/phase-15/human-gate.md` lines 103-105). |
| | **Rejected records.** Records that fail validation go to `rejects/schema=dblp-reject-v1` with a reason code instead of being dropped silently (`modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/DblpExtractJob.scala` line 41). |
| | **Bounded expansion.** Teams above the oversize threshold of 100 are routed to `oversize-teams` (J01 `counters.json`, `teamStats.oversizeThreshold`; `CoauthorPairExpansionJob.scala` line 29). |
| | **Conservative matching.** ER accepts only at score ≥ 0.93 and leaves the 0.65 to 0.93 band UNRESOLVED (`modules/entity-resolution/src/main/resources/scholarchain/er/er-policy-v1.conf` lines 24-32). |
| | **Evaluation and size bounds.** ER was evaluated against the human-labelled Phase 5 gold set (see [evaluation](evaluation.md)). Input size is capped by `MAX_INPUT_BYTES` in each run config (`infra/runs/exp-a-spark.course.conf`). |
| Residual risk | The OpenAlex, ORCID and Crossref licenses were read from the providers' pages by documentation-engineer on 2026-11-28, confirmed by the human on 2026-11-28, and recorded as VERIFIED in the manifest by dataset-engineer ([data lineage](data-lineage.md) section 3.1). The content-rights items that follow from them are T8. Upstream integrity is still unverified. A content hash detects a changed file, not a poisoned upstream. Name-based blocking can still merge two people when the score passes the threshold. |

### T3. Credential exposure

| | |
|---|---|
| Assets | AWS credentials, the API key, the account ID, Terraform state |
| Vectors | an agent reading `.env`, key files, `~/.aws` or state files; secrets echoed into logs, plans or committed evidence; static keys in the environment |
| Controls | **Read denials.** `.claude/settings.json` `permissions.deny` blocks reads of `.env*`, `*.pem`, `*.key`, `credentials*`, `*.tfstate*`, `~/.aws/**`, `~/.ssh/**`, `~/.docker/config.json`. It also blocks `aws secretsmanager get-secret-value`, `aws configure get` and `export-credentials`, `printenv`, and `cat .env` (lines 79-170). `.claude/hooks/guard-dangerous.sh` blocks the same family as text patterns ("secret reads", header line 13). |
| | **No static keys in scripts.** Scripts refuse `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN` (`scripts/lib/deploy-common.sh` line 70; `scripts/README.md` lines 28-31). |
| | **API key by reference.** The API key is referenced only by Secrets Manager ARN through the task definition `secrets` (`infra/terraform/README.md` line 137). The deployer role is denied `GetSecretValue` and the matching `kms:Decrypt` (`infra/terraform/modules/identity/main.tf` lines 563-575, `DenySecretValues`, `DenySecretDecryption`). |
| | **Redaction at import.** Experiment imports redact account IDs, bucket names, local paths, and (for B) IP addresses and host names, recording original and redacted sha256 values (`raw/redaction-record.json`; `experiments/exp-b-hadoop-burst/tools/lib/redactor.py`). |
| Residual risk | The deployer can read the API key indirectly through `ecs:RunTask` with a command override, then `logs:GetLogEvents`. This is accepted because only the human operates that role (`infra/terraform/README.md` lines 174-178). The original sha256 values in `redaction-record.json` could help confirm a guessed account ID offline (accepted, `docs/agent-runs/phase-15/human-gate.md` line 29). Experiment A raw logs keep private VPC addresses and internal host names (accepted, `experiments/phase-15-results.md` section 4.3). |

### T4. Over-permission

| | |
|---|---|
| Assets | the AWS account; the repository's ownership boundaries |
| Vectors | an agent writing another owner's files; a workload role escalating through IAM; an MCP server used to mutate AWS |
| Controls | **Path ownership.** One writer per path ([docs/agents.md](agents.md) section 2), enforced on every Edit and Write by `.claude/hooks/guard-ownership.sh` (`.claude/settings.json`, `PreToolUse` matcher `Edit\|Write\|MultiEdit\|NotebookEdit`). |
| | **Script executors.** Only named executors may run each script (agents.md section 6, enforced by `guard-dangerous.sh`). Observed in this work order on 2026-11-28: a read of `scripts/rollback.sh` through Bash was blocked as `SCRIPT-EXECUTOR`, and a read of the human-only cleanup script as `SCRIPT-HUMAN-ONLY`. |
| | **Permissions boundary.** Every Terraform-created role carries `<prefix>-workload-boundary` (`infra/terraform/modules/identity/main.tf` lines 52, 114, 180, 244, 396). It allows no IAM writes other than PassRole and CreateServiceLinkedRole (`infra/terraform/README.md` lines 266-291). |
| | **Read-only aws-api MCP.** It runs with `READ_OPERATIONS_ONLY=true` and `REQUIRE_MUTATION_CONSENT=true` (`.mcp.json` lines 17-18), and only three agents may use it (agents.md section 7). The GitHub MCP uses the `/mcp/readonly` endpoint (`.mcp.json` line 5). |
| | **Bedrock scope.** Bedrock access is limited to `InvokeModel` on the configured foundation-model ARN (`infra/terraform/modules/stack/main.tf` line 25; `infra/terraform/modules/identity/main.tf` lines 151, 289). |
| Residual risk | The deployment role has PowerUserAccess. It can run code under roles already attached to existing resources (for example `AddJobFlowSteps`, Lambda, CodeBuild, SSM) and can read data stores. This is accepted for a solo account (`infra/terraform/README.md` lines 166-173, 293-294). |

### T5. Denial of service and runaway cost

| | |
|---|---|
| Assets | API availability; the 25 USD course budget |
| Vectors | large or slow requests; request floods; unbounded graph traversal or token use; EMR or Neptune left running |
| Controls | **API request bounds** (`modules/services/src/main/resources/scholarchain/services/api-example.conf` lines 19-53): body ≤ 16,384 bytes (413 above it), 5 s read and write timeouts, 16 handler threads with a queue of 64, a 600-character question, and 4 workflow threads with a queue of 32 (429 above it). |
| | **Query bounds** (`scholarchain.conf` lines 37-43): path depth 3, graph limit 50, vector limit 20, 100 evidence items, 3 retries, a 200,000-token budget. |
| | **Infrastructure bounds.** ECS autoscaling has a maximum of 2 tasks. EMR managed scaling allows at most 3 core or task units, with a 1,800 s idle timeout and a 180-minute maximum lifetime. The workflow timeout is 14,400 s. Bedrock input tokens alarm at 52,000,000 per day. The budget is 25 USD with alerts at 50, 80 and 100 percent (`infra/terraform/environments/course/course.tfvars`). |
| | **Run bounds.** Run configs cap wall time and cost (`MAX_WALL_MINUTES=60`, `COST_BOUND_USD=2.50`, `infra/runs/exp-a-spark.course.conf`). |
| Residual risk | The budget only alerts and does not stop spending (`docs/agent-runs/phase-12/human-gate.md` line 119). An aborted Step Functions execution does not terminate its EMR cluster; idle auto-termination and the max-lifetime halt do (`infra/terraform/README.md` lines 183-200). The API bounds were never exercised by live traffic. |

### T6. Destructive commands

| | |
|---|---|
| Assets | data in S3, DynamoDB, Neptune and S3 Vectors; Terraform state; git history; raw experiment data |
| Vectors | `terraform apply` or `destroy` run by an agent; destructive AWS CLI calls; force push or history rewrite; `rm -rf` |
| Controls | **Settings denials.** `.claude/settings.json` denies `terraform apply`, `destroy`, `state rm`, `state push` and `force-unlock`; `git push --force` in all forms, `git reset --hard`, `git clean` and `git filter-branch`; and every S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS and EMR delete or mutate verb listed in lines 111-160. |
| | **Hook floor.** `guard-dangerous.sh` enforces a floor that can only get stricter (header lines 4-15). |
| | **Applies only from approved plans.** Applies happen only through `scripts/deploy.sh`, which applies a saved plan whose sha256 matches a `PLAN-APPROVED` line committed at HEAD. It refuses stateful replace or delete unless the human approves the exact count (`scripts/deploy.sh` lines 9-35). |
| | **Cleanup is human only.** `scripts/cleanup.sh` is human only (agents.md section 6, permission deny). It refuses to start under an agent shell, needs a checksummed dry run and a typed confirmation, and refuses Terraform-tagged resources (`scripts/cleanup.sh` lines 6-34, 52-69). |
| | **Protected production vectors.** `prevent_destroy` protects the prod vector bucket and indexes (`infra/terraform/README.md` lines 296-313). |
| Residual risk | A human running Terraform directly against a persistent environment is stopped only by service-level deletion protection (`infra/terraform/README.md` lines 311-313). The hooks inspect text; a sufficiently obfuscated command is a residual the hook header itself names (the non-SIMPLE command rules, lines 20-33). |

### T7. Provenance and evidence tampering

| | |
|---|---|
| Assets | the evidence chain from answer claims back to source records; experiment raw results; human approvals |
| Vectors | editing raw results to improve a reported number; forging the test marker; editing a human gate; relabelling a record's source or run |
| Controls | **Sealed raw directories.** Each experiment run's `raw/SHA256SUMS` is verified with `sha256sum -c`. A4 holds 80 sealed entries (SHA256SUMS sha256 `05a6e3be…56ed`, `experiments/phase-15-results.md` section 4.3). Importers never overwrite a run directory, and runs are committed. |
| | **Sealed archives.** Evidence archives are sealed tarballs with `.tar.gz.sha256` files; A4's archive is `4f9730bf…6d72` (`docs/agent-runs/phase-16/human-gate.md` line 149). |
| | **Hashed evidence IDs.** Evidence IDs hash every provenance field, so a changed source, snapshot or run changes the ID (`modules/core/src/main/scala/scholarchain/core/StableIds.scala` lines 722-745). |
| | **Recomputed run fingerprints.** Run manifests are validated by recomputing the fingerprint (`modules/core/src/main/scala/scholarchain/core/Runs.scala` lines 39-52). |
| | **Test marker.** `.claude/.last-test-run` is writable only by `markTestRun`, and forging it is blocked (`settings.json` deny lines 105-106; `guard-dangerous.sh` TEST-MARKER-FORGERY). |
| | **Human-owned records.** Phase evidence is human owned (agents.md section 3). Approvals must be whole-line records, and any revocation overrides an approval (`scripts/README.md` lines 92-127). |
| Residual risk | On the DrvFs checkout under `/mnt/c`, `chmod -R a-w` has no effect, so integrity rests on SHA256SUMS and git, not file modes (`experiments/phase-15-results.md` section 4.3). A committed symlink inside `raw/` could escape the seal walk; the review records this as a minor finding that needs a tampered commit (`docs/agent-runs/phase-15/agent-report.md` lines 5228, 6165). |

### T8. Dataset content rights and terms of use

Added in phase 17 stage 3 from the human's decisions of 2026-11-28. No code change and no rerun
were made for either item.

| | |
|---|---|
| Assets | the rights of publishers, authors and ORCID record holders in the ingested data; the project's compliance with the providers' terms |
| Vectors | **Crossref abstracts.** The Hadoop normalizer keeps the Crossref `abstract` field (`modules/hadoop/src/main/scala/scholarchain/hadoop/sources/SourceNormalizers.scala` line 603), and J02 writes an `abstracts` output (194 records in the A1 J09 export, [data lineage](data-lineage.md) section 4). Crossref states that abstracts "are subject to publisher or author copyright" (`https://www.crossref.org/documentation/retrieve-metadata/`). Copies of abstracts in the raw and curated buckets, in evidence archives, or in rendered chunks could be redistributed beyond research use. |
| | **ORCID API terms.** The ORCID records came from the public API (`https://pub.orcid.org/v3.0/{orcid}/record`), which is under the ORCID Public APIs Terms of Service, "a limited royalty-free license to make non-commercial use of the Public APIs" (`https://info.orcid.org/public-client-terms-of-service/`). They did not come from the CC0 Public Data File that the manifest pins. Commercial use of these records, or a claim that they are CC0, would breach or misstate those terms. |
| Controls | **Retention and use (human decision, 2026-11-28).** Crossref abstracts remain under publisher or author copyright, are retained only for research and course evaluation, and are not redistributed. ORCID records are used under the API's non-commercial terms, for a non-commercial course project. The committed dataset samples are synthetic ([`datasets/samples/README.md`](../datasets/samples/README.md)). The real downloads stay under `datasets/downloads/`, which git ignores. |
| | **Documented source.** The data lineage, the README, the final report and the manifest (written by `dataset-engineer`) state that the ORCID source was the public API, not the pinned Public Data File ([data lineage](data-lineage.md) section 3.1). |
| Residual risk | **Known limitation.** No technical control enforces either rule: the pipeline still keeps abstracts, and nothing removes them from buckets, archives or chunks. The course buckets remain until the final teardown, planned after grading ([runbook](runbook.md) section 8), and evidence archives outside Git are held by the human. The ORCID records were not re-fetched from the Public Data File, so the manifest pin and the source used differ. |

## 3. Summary of residual risks accepted by the human

The accepted residual risks are:

- the four Phase 12 IAM and workflow minors (`infra/terraform/README.md` lines 162-187);
- the redaction-record sha256 residual (phase 15 gate line 29);
- the unredacted private addresses in Experiment A raw logs (`experiments/phase-15-results.md`
  section 4.3);
- the host name in the failed G2 log (`docs/agent-runs/phase-16/human-gate.md` line 107);
- the Crossref abstracts kept under publisher or author copyright, for research and course
  evaluation only and not redistributed, and the ORCID API records used under the API's
  non-commercial terms (T8, known limitations; human decisions of 2026-11-28).

Untested areas:

- a real LLM at run time;
- live API traffic;
- a Neptune load.
