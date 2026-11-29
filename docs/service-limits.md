# ScholarChain service limits, Region, and bounds

Owner: `documentation-engineer` (work order WO-17-DOC-B, phase 17). Written on 2026-11-28.
Updated in phase 17 stage 3 (2026-11-28) with section 9, the final infrastructure state and the NAT
cost.

**How these limits were verified.** No live AWS quota or Service Quotas check was made for this
document, and none is claimed. Each value below is verified in exactly one of four ways, named in
the "Verified by" column:

- **TF**: read from committed Terraform or tfvars under `infra/terraform/`;
- **CFG**: read from a committed run or application configuration file;
- **GATE**: recorded in a human gate under `docs/agent-runs/`;
- **RUN**: observed in committed run evidence under `experiments/` (a value AWS returned during a
  real run).

A value that is only a design estimate is marked UNVERIFIED.

Related: [architecture](architecture.md), [runbook](runbook.md), [threat model](threat-model.md).

## 1. Region and account

| Item | Value | Verified by | Source |
|---|---|---|---|
| Region | `us-east-1` | TF, RUN | `infra/terraform/environments/course/course.tfvars` line 6 (`aws_region`); `region` in every Experiment A and B `derived/<run>/summary.json` |
| Why us-east-1 | the Phase 8 resources and the Titan Embed Text v2 model are there | TF | comment on `course.tfvars` line 6 |
| Account | never committed; passed as `TF_VAR_expected_account_id` from `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, checked by `allowed_account_ids` and by deploy.sh against `sts get-caller-identity` | TF | `infra/terraform/README.md` lines 33-36, 57; `scripts/deploy.sh` lines 23-24 |
| One-time EMR account subscription | had to be activated by the root user before the first EMR apply | GATE | `docs/agent-runs/phase-14/human-gate.md` line 15 |

## 2. Amazon EMR

| Item | Value | Verified by | Source |
|---|---|---|---|
| Release | `emr-7.0.0` | TF, CFG | `course.tfvars` `emr.release_label`; `EMR_RELEASE_LABEL=emr-7.0.0` in `infra/runs/exp-a-hadoop.course.conf`, `exp-a-spark.course.conf`, `exp-b-hadoop.course.conf` |
| Applications | Hadoop, Spark | TF | `infra/terraform/modules/emr/main.tf` line 379 |
| Spark runtime on that release | `3.5.0-amzn-0`, Scala `2.12.17` | RUN | A4 `raw/spark/reports/reproduction-manifest.json` (`sparkVersion`, `scalaVersion`) |
| Build-time Spark and Hadoop (Provided) | Spark `3.5.6`, Hadoop `3.4.1`, Scala `2.12.18` for `sparkAnalytics`, Java release 17 | CFG | `project/Versions.scala` lines 19-21, 46-47 |
| Instance type | `m5.xlarge` for every group | TF, CFG, RUN | `course.tfvars` `emr.instance_type`; `EMR_ALLOWED_INSTANCE_TYPES=m5.xlarge`; B2 `scaling.tsv` line 5 ("every row m5.xlarge") |
| Primary | 1, on demand | TF | `infra/terraform/modules/emr/main.tf` line 423 |
| Core | `core_count = 1` in tfvars; managed scaling holds `1 + core_count` = 2 core nodes minimum | TF, RUN | `infra/terraform/modules/emr/main.tf` lines 374-388; A4 CloudWatch `CoreNodesRunning` maximum 2.0 (`experiments/phase-15-results.md` section 2.1) |
| Managed scaling ceiling | `max_capacity_units = 3` core or task units (1 primary + 3 = 4 instances); maximum on demand 2 when the Spot group is on | TF, GATE | `course.tfvars` `emr` block comment; `infra/terraform/modules/emr/main.tf` lines 385-388, 506-509; phase 15 gate line 119 ("maximum on demand going from 3 to 2 and the ceiling staying at 3") |
| Spot task group | `spot_task_enabled = true`, bid ceiling 0.20 USD per instance-hour, 0 instances at creation | TF, GATE | `course.tfvars`; `infra/terraform/modules/emr/variables.tf` lines 95-99 (default 0.2); `infra/terraform/modules/emr/main.tf` lines 486-487; phase 15 gate line 119 |
| Idle auto-termination | 1,800 s | TF, CFG | `course.tfvars` `idle_timeout_seconds`; `EMR_EXPECTED_IDLE_TIMEOUT_SECONDS=1800` |
| Max lifetime | 180 minutes (bootstrap halt) | TF | `course.tfvars` `max_lifetime_minutes` |
| Run-config instance bound | A Hadoop `EMR_MAX_INSTANCES=3`; A Spark 4 (raised on 2026-11-27); B 4 | CFG, GATE | `infra/runs/exp-a-hadoop.course.conf` line 62; `exp-a-spark.course.conf`; `exp-b-hadoop.course.conf` line 77; phase 16 gate line 126 |
| Observed instances at submission | A1 3 (bound 3), A4 3 (bound 4); B2 peak running 4 (bound 4) | RUN | `experiments/phase-15-results.md` section 2.1 table and section 3 (B2 `scaling.tsv` line 5) |
| Hourly cost estimate | 0.72 USD (A Hadoop shape), 0.97 USD (with the Spot node) | CFG | `EMR_CLUSTER_HOURLY_USD_ESTIMATE` in the run configs. Estimates at list price, not billed cost. |
| CloudWatch export cap | at most 100 EMR metrics per cluster; A1, B1 and B2 hit it (102 listed, 100 exported) | RUN, CFG | `scripts/archive-evidence.sh` lines 36-45; `experiments/phase-15-results.md` section 4.2 |

### 2.1 Prerequisite: the EC2 Spot service-linked role

EMR cannot provision a Spot task group unless the account has the service-linked role
`AWSServiceRoleForEC2Spot` (`spot.amazonaws.com`). **Experiment B attempt one failed without it on
2026-11-23**:

- Run `exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47` on cluster `j-0143207BXQ2VJZ9N3KO`.
- Its steps completed, but the TASK group requested 1 and ran 0 from 03:29:56Z and never reached
  running.
- Its scale-out criterion is recorded as `spot-not-granted`, FAIL (`experiments/phase-15-results.md`
  section 3, B1).
- The gate records the cause (`docs/agent-runs/phase-15/human-gate.md` line 146): "the Spot group
  never provisioned, missing EC2 Spot service linked role", archive `20261123T045420Z-exp-b-a1-p15`.

The fix is Terraform (commit `5d8bbdbf`):

- `aws_iam_service_linked_role.ec2_spot` in `infra/terraform/modules/identity/main.tf` lines
  598-611. It is created when `emr.spot_task_enabled` is true
  (`infra/terraform/modules/stack/main.tf` line 271).
- The Spot task group is ordered after it (`infra/terraform/modules/emr/main.tf` line 495).

The plan that added the role was approved on 2026-11-23 (phase 15 gate line 141). Attempt two (B2)
scaled out and in on `j-0728104168HI78QOZS5V`. The role is account-wide and untagged (gate line
140). Later plans note that it "already exists from the previous apply" (gate line 148).

### 2.2 EMR Spark fork behaviour: "conflicting attributes: window"

EMR 7.0.0 runs Amazon's Spark fork `3.5.0-amzn-0`, not Apache Spark 3.5.0. Its analyzer rejected
self-derived joins (a DataFrame joined with a frame derived from itself) that Apache Spark 3.5.0
resolves.

| Spark attempt | Run | Cluster | Result | Recorded cause |
|---|---|---|---|---|
| two | A1 | `j-072942910AZQLB02A2DX` | FAILED after 248 s | `[INTERNAL_ERROR] Failure when resolving conflicting references in Join: Join LeftOuter, conflicting attribute window`, at `CollaborationStatsJob.scala:96`, on EMR Spark 3.5.0-amzn-0 |
| three | A3 | `j-07630492EHUA1TBFQQV0` | FAILED at 18:23:19Z on 2026-11-28 | the same error on the next join (the Inner window-columns join adding `distinctCoauthorCount` and `weightedDegreeLong`) after the LeftOuter-only fix at `eacece2c` |
| four | A4 | `j-06793071YRG91EJ0CVGA` | COMPLETED, rc=0, step 952 s | none |

Sources: `experiments/phase-15-results.md` section 2.1, and `docs/agent-runs/phase-16/human-gate.md`
lines 16-18 and 137-152.

- **Local reproduction.** The failure did not reproduce on Apache Spark 3.5.0 or 3.5.6 with
  identical code and inputs, and the EMR log shows a planner rule from Amazon's fork (phase 16 gate
  line 18).
- **The fix.** `FreshJoins`, commit `9c1424d71474e9b3e7ef0ac0d7f1d262b8141eb3`
  (`modules/spark/src/main/scala/scholarchain/spark/FreshJoins.scala`), gives both inputs of all 132
  Spark joins fresh attribute IDs (gate line 139).
- **Proof before EMR.** The only proof before attempt four was local, on Apache 3.5.0: row digests,
  4,140,676 row counts, JSONL bytes and `_SUCCESS` lists were identical to the unfixed runs (gate
  line 139).
- **The EMR test.** Attempt four is the one EMR test of the fix (n = 1), and it completed (gate
  line 149; run `exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee`, 19 of 19 checks passed).

Operational rule from this: a Spark change that passes locally on Apache Spark is not proven for
EMR until one bounded EMR run completes.

## 3. Amazon ECS on Fargate

| Item | Value | Verified by | Source |
|---|---|---|---|
| Services | one ECS service, `api`, created only when `api_service_enabled = true` | TF | `infra/terraform/modules/compute/main.tf` line 300; `infra/terraform/README.md` lines 215-221 |
| State in course | `api_service_enabled = false`; every deploy reported `api_service=none` | TF, GATE | `course.tfvars` line 59; deploy evidence DONE lines ([runbook](runbook.md) section 2) |
| api autoscaling | min 1, max 2, CPU target 60 percent, 200 requests per target | TF | `course.tfvars` `api_autoscaling` |
| Task sizes | api 1 vCPU / 2 GiB; ingestion and loader 1 vCPU / 4 GiB | TF | `course.tfvars` `workloads` |
| Loader concurrency | `max_loader_tasks = 2`, `task_timeout_seconds = 1800` | TF | `course.tfvars` `workflow` |
| api stop timeout | 30 s (validated ≥ 25, above the 20 s graceful drain) | TF | `infra/terraform/README.md` lines 231-233 |

## 4. Amazon Neptune

| Item | Value | Verified by | Source |
|---|---|---|---|
| Engine | Neptune Serverless v2, `engine_version = "1.4.8.1"` (verified in commit `f7f9a33`, format check only in the module) | TF | `course.tfvars` `neptune`; `infra/terraform/README.md` lines 76-79 |
| Capacity (course) | 1 to 2.5 NCU, 0 readers, 1-day backups | TF | `course.tfvars` |
| Capacity (prod) | 1 to 8 NCU, 1 reader | TF | `infra/terraform/environments/prod/prod.tfvars` lines 59-62 |
| State in course | `enabled = false`; never created; smoke test reports "Neptune is disabled in course" | TF, RUN | `course.tfvars`; smoke evidence of 2026-11-19 |
| Cost note | about 0.16 USD per NCU-hour, about 117 USD per month at 1 NCU | UNVERIFIED | `infra/terraform/README.md` lines 87-95 (labelled UNVERIFIED there) |

## 5. Amazon DynamoDB

| Item | Value | Verified by | Source |
|---|---|---|---|
| Billing | `PAY_PER_REQUEST` | TF | `infra/terraform/modules/operational-tables/main.tf` line 58; `infra/terraform/modules/serving-tables/job-registry.tf` line 69 |
| Tables (prefix `scholarchain-dev-`) | ArtifactRegistry, CoauthorEdgeSupport, CollaborationGroups, EntityLinkCache, EvidenceBundle, JobRegistry, MetricRankings, QueryAudit, QuerySession, ResearcherMetrics, RunLedger, ServingCatalog | TF, RUN | `infra/terraform/README.md` lines 22-23; the smoke test of 2026-11-19 found all 12 ACTIVE |
| Throttle alarm | `dynamodb_throttles_per_5m = 0` | TF | `course.tfvars` `alarm_thresholds` |
| Deletion protection | QueryAudit always on, in every mode | TF | `infra/terraform/README.md` lines 346-347 |

## 6. Amazon S3 and S3 Vectors

| Item | Value | Verified by | Source |
|---|---|---|---|
| Buckets | raw, curated, artifacts, logs; root prefix `scholarchain/dev` | TF | `infra/terraform/README.md` line 21; `course.tfvars` `s3_root_prefix` |
| Upload encryption rule | the data-lake policy denies only an explicit non-KMS header (repair-07) | GATE | `docs/agent-runs/phase-14/human-gate.md` line 17 |
| S3 Vectors indexes | 5 (researcher-profile-v1, collaboration-community-v1, paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1), 1024 dimensions, cosine, float32, 9 non-filterable keys | TF, RUN | `infra/terraform/modules/vectors/main.tf` lines 8, 80-103; `infra/terraform/modules/stack/variables.tf` line 111; smoke test of 2026-11-19 |
| Vector bucket SSE (course) | `AES256` | TF | `course.tfvars` `vector_sse_type` |
| Real ingestion volume | 25,091 vectors across the 5 indexes in Phase 8 (resources later deleted) | GATE | `docs/agent-runs/phase-08/human-gate.md` line 25 |
| OpenSearch | not implemented | TF | `infra/terraform/README.md` lines 202-207 |

## 7. Amazon Bedrock and model IDs

| Item | Value | Verified by | Source |
|---|---|---|---|
| Embedding model | `amazon.titan-embed-text-v2:0` | TF, CFG, GATE | `course.tfvars` `embedding_model_id`; `modules/services/src/main/resources/scholarchain/services/embedding-ingestion-example.conf` line 42; Phase 8 human decision 1 |
| IAM scope | `bedrock:InvokeModel` on that foundation-model ARN | TF | `infra/terraform/modules/stack/main.tf` line 25 |
| LLM model IDs | none: `llm_model_ids = []`; runtime `models.llm-model-id = "deterministic-rules"`; ER adjudication used a fake client | TF, CFG | `course.tfvars`; `modules/services/src/universal/conf/scholarchain.conf` line 34; `docs/agent-runs/phase-15/agent-report.md` line 3111 |
| Token alarm | `bedrock_input_tokens_per_day = 52000000` (the Phase 8 `MAX_INPUT_TOKENS`) | TF | `course.tfvars` `alarm_thresholds` |

## 8. Bounds from configuration files

| Bound | Value | Source |
|---|---|---|
| Max path depth, graph result limit, vector result limit | 3, 50, 20 | `modules/services/src/universal/conf/scholarchain.conf` lines 37-41 |
| Max evidence items, max retries, token budget | 100, 3, 200,000 (≥ planner 9,300 + synthesis 128,000 worst case) | same, lines 41-43 |
| Graph exploration | max depth 6, max result limit 100 | same, lines 215-216 |
| API request body, question length | 16,384 bytes; 600 code points | `modules/services/src/main/resources/scholarchain/services/api-example.conf` lines 22, 43 |
| Sync and async query deadlines | 25,000 ms; 120,000 ms | same, lines 45-46 |
| Handler threads and queue; workflow threads and queue | 16 and 64; 4 and 32 | same, lines 20-21, 51-52 |
| Job registry | 2,000 ms per call, 16 concurrent, 3 retries | same, lines 74-80 |
| ER thresholds | accept ≥ 0.93, reject ≤ 0.35, LLM band 0.65 to 0.93 | `modules/entity-resolution/src/main/resources/scholarchain/er/er-policy-v1.conf` lines 24-32 |
| Team oversize threshold | 100 authors | A1 J01 `counters.json` `teamStats.oversizeThreshold` |
| Workflow timeouts | pipeline 14,400 s, step 3,000 s, task 1,800 s, `max_retries = 2`, DLQ `max_receive_count = 5` | `course.tfvars` `workflow` |
| Experiment run bounds | `MAX_WALL_MINUTES=60`, `STEP_TIMEOUT_MINUTES=50`, `COST_BOUND_USD=2.50` per arm; Experiment A gate bound 5.00 USD, B 2.50 USD | `infra/runs/*.course.conf`; phase 15 gate lines 95, 157; phase 16 gate line 144 |
| Monthly budget | 25 USD, alerts at 50, 80, 100 percent | `course.tfvars` `budget` |
| Spark executors (Experiment A) | driver 2g, executor 4g with 2 cores, at most 4 executors | `infra/runs/exp-a-spark.course.conf` |

The core defaults file holds only `__UNSET__` placeholders. Loading fails closed until every
required key is set from the environment or a versioned file
(`modules/core/src/main/resources/scholarchain-defaults.conf` lines 1-16). No bucket, endpoint,
account ID, threshold or model ID is hardcoded there.

## 9. Final infrastructure state and the NAT cost

By the human's stage 2 decision in phase 17, the two toggles below stay as committed and are
documented as the final state of the course environment. Cleanup is planned after grading
([runbook](runbook.md) section 8).

| Toggle | Committed value | What it means | Verified by | Source |
|---|---|---|---|---|
| `emr.cluster_enabled` | `true` | Terraform creates the long-running, idle auto-terminating EMR cluster used by `scripts/run-bounded-pipeline.sh`. The module describes it as an "Expensive scale change: human approval." The cluster ends itself after 1,800 s idle and has a 180-minute lifetime bound. A later course plan re-adds a cluster that has terminated | TF, GATE | `infra/terraform/environments/course/course.tfvars` lines 111-112 and 114; `infra/terraform/modules/emr/variables.tf` line 138; the recreations in `docs/agent-runs/phase-15/human-gate.md` lines 40, 52, 64 and 76 |
| Running cluster | none | The human confirmed on 2026-11-28 that no EMR cluster is running | human statement (phase 17 stage 2 decisions) | not checked against AWS for this document |
| `nat_mode` | `"single"` | One NAT gateway with one elastic IP in the first public subnet. Every app route table sends `0.0.0.0/0` to it, and the data tier gets no internet route. The tfvars comment calls `"single"` a run-window setting and `"none"` the default between windows | TF | `course.tfvars` lines 34-46 |

**NAT cost.** A NAT gateway is charged per hour and per GB of data processed for as long as it
exists, so this one accrues charges until the final cleanup removes it.

| Item | Figure | Status | Source |
|---|---|---|---|
| NAT hourly charge | about 0.045 USD per hour, plus data | UNVERIFIED list-price estimate for us-east-1, not billed cost | `infra/terraform/README.md` line 93; the file labels its prices UNVERIFIED at line 87 |
| NAT always on | about 33 USD per month | UNVERIFIED list-price estimate, not billed cost | `infra/terraform/README.md` line 93; quoted in `docs/agent-runs/phase-15/human-gate.md` line 3 |
| NAT hourly part per day | about 1.08 USD (0.045 x 24, before data processing) | derived here; an illustration, not a measurement | the row above |
| NAT on since | 2026-11-19 | statement in a phase record | `docs/agent-runs/phase-15/agent-report.md` line 266 |
| Elastic IP of the NAT | 0.005 USD per in-use public IPv4 address per hour | list price from the AWS Price List file fetched on 2026-11-28 (offer `AmazonVPC`, Region `us-east-1`, publication date 2026-11-25T05:52:56Z); not billed cost | `https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AmazonVPC/current/us-east-1/index.json`, usage type `USE1-PublicIPv4:InUseAddress`, description "$0.005 per In-use public IPv4 address per hour" |

The NAT gateway's own hourly and per-GB prices are not in the `AmazonVPC` offer file, so the
repository's estimate above was not re-checked against an AWS price source. The Region is
`us-east-1` (`course.tfvars` line 6). Billed cost is not in the repository and is not claimed.
