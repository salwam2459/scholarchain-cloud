# ScholarChain Terraform

Owner: `infra-engineer`. Phase 12 (L15). Everything here is authored and checked locally
(`terraform fmt`, `terraform init -backend=false`, `terraform validate`, `tfsec`). Nothing has been
planned or applied against AWS. Plans run through `scripts/plan.sh`. Applies run only through
`scripts/deploy.sh`, after the human records the plan checksum. Destroys run only through
`scripts/cleanup.sh --terraform-env`, which only the human runs.

## Layout

```text
infra/terraform/
  bootstrap/state-backend/   one-time root: state bucket and KMS key (local state, human-applied)
  environments/
    course/                  ephemeral course environment: course.tfvars, imports.tf (Phase 8)
    prod/                    persistent environment: prod.tfvars
  modules/
    stack/                   composition: every environment calls only this module
    foundation/              KMS keys (data, logs), alerts SNS topic, optional budget, cost tags
    network/                 VPC, 2-4 AZs, public/app/data subnets, NAT, endpoints, security groups
    data-lake/               raw, curated, artifacts, and logs buckets
    operational-tables/      RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry
    serving-tables/          Phase 9/11: five serving tables, QueryAudit, JobRegistry (unchanged semantics)
    vectors/                 S3 Vectors bucket and the five indexes
    neptune/                 Neptune Serverless v2, bulk-load role, data-plane policies
    emr/                     EMR 7.x roles, security groups, security configuration, optional cluster
    identity/                ECS execution role, api, loader, and ingestion task roles, deployer role
    compute/                 ECR, ECS cluster, task definitions, api service, ALB, Cloud Map
    workflow/                Step Functions (bounded pipeline, embedding ingestion), events queue and DLQ
    observability/           dashboard, alarms, log metric filter
```

Each environment root has three parts. `versions.tf` pins Terraform `>= 1.10, < 2.0` and
`hashicorp/aws = 6.73.0`, and the committed `.terraform.lock.hcl` records the provider checksums.
`providers.tf` sets `allowed_account_ids` and `default_tags`. `main.tf` holds one `module "stack"`.
The environments differ only in their tfvars.

## Remote state

- Backend: `s3` with native S3 lock files (`use_lockfile = true`, Terraform 1.10 and later), so
  no DynamoDB lock table is needed. The `backend "s3" {}` block is empty. Its settings come from a
  partial configuration file passed with `-backend-config`. Copy `backend.hcl.example` to a
  location outside the repository. `scripts/plan.sh` refuses to run without that file.
- One key per environment: `scholarchain/<env>/terraform.tfstate`.
- The state bucket is created once by `bootstrap/state-backend`. It is versioned (noncurrent
  versions expire after 90 days), uses SSE-KMS with `alias/scholarchain-tfstate`, is TLS-only, has
  public access blocked, uses BucketOwnerEnforced ownership, and has `prevent_destroy`. The
  human applies it with local state and can later migrate that state into the bucket.
- Plans contain no secret values. Secrets are only Secrets Manager ARNs. State files are never
  read by agents, and the guard hook blocks them.

## Environments and inputs

| Input | Where | Notes |
|---|---|---|
| Bounds, sizes, names, model IDs | `<env>.tfvars` | committed, no secrets, no account ID |
| `TF_VAR_expected_account_id` | from `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID` (plan.sh) | `allowed_account_ids` |
| `TF_VAR_tag_course`, `TF_VAR_tag_owner` | human shell | required tags. `project` and `environment` are fixed in code. `expiration` is in tfvars. |
| `TF_VAR_bucket_name_suffix` | human shell | makes bucket names globally unique |
| `TF_VAR_image_tag` | plan.sh (HEAD SHA) | the image tag is the 40-hex Git SHA |
| `TF_VAR_api_key_secret_arn` | human shell | the single shared API key, referenced by ARN (Phase 11 decision 3) |
| `TF_VAR_alb_ingress_cidrs` | human shell | the only CIDR ingress in the VPC |
| `TF_VAR_alert_email_addresses`, `TF_VAR_deployer_trusted_principal_arns` | human shell | optional |
| `TF_VAR_phase8_import` | human shell (course) | see the Phase 8 import plan |

`course` (ephemeral) uses gateway endpoints only. Between bounded run windows it has no NAT
(`nat_mode = "none"`). `course.tfvars` currently sets `nat_mode = "single"` (one NAT gateway) for
the Phase 15 EMR run window; each change goes through plan.sh, human approval, and deploy.sh.
Neptune is off by default (`neptune.enabled = false`). EMR is transient, through Step Functions.
The budget is 25 USD with alerts at 50, 80, and 100 percent, and logs are kept 14 days.

`prod` (persistent) uses a NAT per AZ, interface endpoints, an SSE-KMS vector bucket, Neptune at 1
to 8 NCU with one reader and 7-day backups, and 90-day logs. Deletion protection is always on, and
the API is HTTPS only.

Both tfvars set the verified `neptune.engine_version = "1.4.8.1"` (commit f7f9a33). The neptune
module checks only the format (`1.N.N.N`), and only when Neptune is enabled; it does not check that
the version exists. Before changing it, list the available versions with the read-only
`aws neptune describe-db-engine-versions --engine neptune`.

## Cost (course bound: 25 USD)

The 25 USD figure comes from the Phase 8 human gate ("well under the 25 dollar budget"). The
monthly budget limit is `settings.budget.limit_usd`, and the alert thresholds are
`settings.budget.thresholds_percent`.

The prices below are UNVERIFIED us-east-1 list-price estimates (aws-docs MCP not connected).
Re-check them before relying on them.

| Toggle (course) | Always-on estimate | Course default |
|---|---|---|
| Baseline: 2 KMS keys, about 25 alarms, 1 dashboard, S3, DynamoDB on demand, SNS, SQS, flow logs | about 5 to 8 USD per month | on |
| `nat_mode = "single"`: one NAT gateway, about 0.045 USD per hour plus data | about 33 USD per month | off; enable only for run windows |
| `interface_endpoint_services`: each endpoint about 0.01 USD per hour per AZ, 2 AZs | about 15 USD per month each | none |
| `neptune.enabled`: Serverless v2 at 1 NCU minimum, about 0.16 USD per NCU-hour | about 117 USD per month | off; enable only for load and query windows |
| `api_service_enabled`: ALB about 0.0225 USD per hour, plus Fargate 1 vCPU / 2 GiB about 0.05 USD per hour | about 16 USD plus 36 USD per month | off |
| EMR transient run: 2 x m5.xlarge EC2 plus EMR, about 0.48 USD per hour | per run only | per run |
| Embedding ingestion (Phase 8 sized) | Titan tokens, per run | per run |

How the course fits: keep the baseline always on. Turn NAT and Neptune on only for bounded windows
(each toggle is a tfvars change, then plan, human approval, and deploy). With that, about 20 hours
of NAT plus 40 hours of Neptune at 1 NCU plus 4 EMR hours comes to roughly 1 + 6.5 + 2 = 9.5 USD,
plus the baseline. That stays under 25 USD only if the windows stay that short. RISK: if Neptune
or the NAT is left on, the budget is exceeded within days; the budget alerts at 50 percent are the
safety net.

### Neptune window (course)

Neptune has its own `neptune.deletion_protection` and `neptune.final_snapshot` settings,
independent of `cleanup_mode`. Course: both `false`, because the cluster holds nothing that cannot
be reloaded from `<root>/graph/`. Persistent environments: a precondition requires both `true`.
A Neptune window never touches another stateful resource.

1. Open: set `neptune.enabled = true`, commit, run `scripts/plan.sh course`, get human approval,
   run `scripts/deploy.sh`. Then load the graph through the loader task
   (`scripts/run-bounded-pipeline.sh --pipeline load`, the `serving-load` state machine).
2. Close: set `neptune.enabled = false`, commit, run plan.sh. The summary shows the cluster and
   its instance as STATEFUL deletes. With human approval of that exact count, run deploy.sh with
   `--accept-stateful-changes <count>`.

The NAT window works the same way through `nat_mode`, without a stateful change.

## Code-to-Terraform mapping

| Code (authority) | Terraform |
|---|---|
| core `storage.raw-bucket`, `storage.curated-bucket` | `module.data_lake` raw, curated |
| core `storage.sample-bucket` (required key, not read by any runtime path) | set to the raw bucket |
| `S3Zone` raw, curated, graph, semantic-context, reports, logs under `s3.root-prefix` | prefixes in IAM and lifecycle |
| core `storage.vector-bucket`, `storage.vector-indexes.*` (5 logical keys) | `module.vectors` |
| `vector-index-spec` (1024, cosine, float32, 9 non-filterable keys) | `vector_index_spec` default |
| `Tables.all` RunLedger, EntityLinkCache, QuerySession (TTL `expiresAt`), EvidenceBundle, ArtifactRegistry | `module.operational_tables` |
| `ServingTables` (5), `QueryAuditTable`, `ItemStoreJobRegistry` | `module.serving_tables` |
| core `storage.neptune-endpoint`, storage-loader `neptune.load-role-arn` | `module.neptune` outputs |
| core `storage.dynamodb-table-prefix` | `dynamodb_table_prefix` |
| core `models.embedding-model-id`, `models.llm-model-id` | `embedding_model_id`, `llm_model_ids` |
| api `auth.key-env-var` = `SCHOLARCHAIN_API_KEY` | task definition `secrets` (by ARN) |
| `SCHOLARCHAIN_CONFIG_FILE` (services DeploymentConfig, image `/opt/docker/conf/scholarchain.conf`) | `config_file_path` |
| services conf `${?SCHOLARCHAIN_GRAPH_WINDOW}`, `${?SCHOLARCHAIN_S3_ROOT_PREFIX}`, `${?SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN}` | `graph_window`, `s3_root_prefix`, `module.neptune` bulk-load role |
| api `server.port` (`${?SCHOLARCHAIN_API_PORT}`), serving `run-id` and snapshot | `api_container_port`, `serving.run_id`, `serving.snapshot` |
| entry points `ApiServerMain`, `LoaderMain`, `EmbeddingIngestionMain` | `workloads.<w>.command` = `["-main", "<class>"]` |
| build.sbt `Docker / packageName` = `scholarchain-services` | ECR `scholarchain-<env>/services` |

ResearcherMetricCache: Phase 7 decision 2 ("not implemented") was reversed by Phase 9 human
decision 3 (H2), which approved a "ResearcherMetricCache style" DynamoDB store for per-researcher,
per-window metric, community, component, cross-community edge, and edge-support reads. That store
is the five serving tables of `modules/serving-tables` (ResearcherMetrics, CollaborationGroups,
MetricRankings, CoauthorEdgeSupport, ServingCatalog), matching
`scholarchain.storage.serving.ServingTables`. No separate table named ResearcherMetricCache exists
in the code, so none is added.

## Phase 12 decisions (proposed here, ACCEPTED by the human in the Phase 12 human gate)

| | Decision | Why | Status |
|---|---|---|---|
| a | AWS-owned key for the five operational tables (RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry) | consistent with modules/serving-tables, which has no KMS input. Phase 9 decision 12 covered only the audit table. | ACCEPTED by the human in the Phase 12 human gate |
| b | PITR off on QuerySession | disposable session state that expires by TTL. Phase 11 decision 7 covered only the job registry. | ACCEPTED by the human in the Phase 12 human gate |
| c | Neptune and NAT off by default in course, on only for run windows | the 25 USD course bound | ACCEPTED by the human in the Phase 12 human gate |
| d | No general `prevent_destroy`. deploy.sh refuses every stateful delete or replace in a persistent environment, and cleanup.sh refuses persistent environments. | `prevent_destroy` cannot vary by environment and would block the course cleanup | ACCEPTED by the human in the Phase 12 human gate. `prevent_destroy` stays on the prod vector bucket and indexes (the `protected` copies in modules/vectors). |
| e | Workload permissions boundary on every role, and the bounded deployment role (PowerUserAccess plus prefix-limited, boundary-conditioned IAM) | removes IAM escalation paths while keeping Terraform deployable | ACCEPTED by the human in the Phase 12 human gate |

## Accepted residual risks (Phase 12 human gate)

These are code-reviewer round 3 findings 1 to 4, accepted by the human.

1. **PowerUserAccess and existing-resource reach** (`modules/identity/main.tf`, deployer section).
   The boundary blocks passing roles outside `role/<prefix>-*`. It does not block running code
   under a role already attached to an existing resource, for example
   `elasticmapreduce:AddJobFlowSteps` on an existing cluster. The deployment role's
   PowerUserAccess can also reach other roles' permissions through Lambda UpdateFunctionCode,
   CodeBuild StartBuild, or SSM SendCommand. Accepted for a solo, non-shared account. If the
   account is ever shared, revisit this (for example, replace PowerUserAccess with a per-service
   deployer policy) BEFORE setting `TF_VAR_deployer_trusted_principal_arns`.
2. **API key readable indirectly by the deployer** (`modules/identity/main.tf`, the
   `DenySecretValues` and `DenySecretDecryption` statements). The deployer cannot read the secret
   directly. It can still run `ecs:RunTask` on the api task definition with a command override
   that prints the environment, then read the output with `logs:GetLogEvents`. Accepted because
   the deployment role is only ever operated by the human.
3. **Neptune fixed final snapshot name** (`modules/neptune/main.tf`, `final_snapshot_identifier`
   = `<identifier>-final`, for example `scholarchain-prod-graph-final`). A second deletion of the
   prod cluster requires the human to rename or delete the existing `<identifier>-final` snapshot
   manually first, or the delete fails.
4. **createCluster.sync timeout has no terminate** (`modules/workflow/main.tf`, the CreateCluster
   state's Catch). If cluster creation times out or fails, the Catch goes straight to
   PipelineFailed without a TerminateCluster step, so a cluster that was still being created can
   outlive the execution. It is stopped by its idle auto-termination and the bootstrap max-lifetime
   halt.

## Other documented residuals

These are not among the four accepted minors; they are recorded for completeness.

- **`prevent_destroy` only on the vector resources.** A human running Terraform directly against
  a persistent environment, outside deploy.sh and cleanup.sh, is stopped for the other stateful
  resources only by service-level protection: DynamoDB and Neptune deletion protection, S3
  `force_destroy = false`, and the 30-day KMS window.
- **Aborted pipeline executions.** A Step Functions execution that is aborted, or whose Catch
  cannot run, does not terminate its transient EMR cluster. The cluster stops through idle
  auto-termination or the max-lifetime halt (at most 180 minutes in course) and can be found by
  its `scholarchain:state-machine` tag.

## OpenSearch decision

ScholarChain does not use OpenSearch. Phase 7 human decision 1 says "OpenSearch is not
implemented", and no module under `modules/` has an OpenSearch client or a hot or hybrid retrieval
tier. Vector retrieval is S3 Vectors only, and deterministic graph facts come from Neptune and
DynamoDB. There is no OpenSearch module. Adding one needs an implemented and evaluated tier first.

## Services and messaging

- One container image. `ApiApplication` runs query, graph and vector retrieval, ranking, answer
  synthesis, verification, evidence, explain, and jobs in one process. It is deployed as one ECS
  service that scales horizontally, and the durable job registry makes multi-task operation safe.
  Separate per-stage services would need network APIs that the code does not have.
- The api service, the ALB, and the related alarms are created only when
  `api_service_enabled = true`. Since Phase 13 the entry points exist (WO-13-01) and the flag is
  usable; it stays `false` in course.tfvars for cost (ALB, task, Neptune, and NAT together exceed
  the 25 USD bound if left on; open a bounded API window as course.tfvars describes) and in
  prod.tfvars until an ACM certificate and a loaded run exist. A plan-time precondition requires,
  for an enabled API: Neptune enabled, `serving.run_id` and `serving.snapshot`,
  `api_key_secret_arn`, and NAT or the ECR, Secrets Manager, and Logs interface endpoints.
- Commands (Phase 13). The image entrypoint `/opt/docker/bin/services` has no default main class,
  so every task definition's command is exactly `["-main", "<class>"]` (a precondition checks the
  class per workload): api `scholarchain.services.runtime.ApiServerMain`, loader
  `scholarchain.services.runtime.LoaderMain`, ingestion
  `scholarchain.services.ingestion.EmbeddingIngestionMain`. Every task gets
  `SCHOLARCHAIN_CONFIG_FILE=/opt/docker/conf/scholarchain.conf` (packaged in the image),
  `SCHOLARCHAIN_S3_ROOT_PREFIX`, `SCHOLARCHAIN_GRAPH_WINDOW` (`graph_window`), and, when Neptune is
  enabled, `SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN`. The api also gets `SCHOLARCHAIN_API_PORT` (=
  `api_container_port`), `SCHOLARCHAIN_SERVING_RUN_ID`, `SCHOLARCHAIN_SERVING_SNAPSHOT`, and the key
  `SCHOLARCHAIN_API_KEY` through the task definition's `secrets` (by ARN). The ALB health check is
  `/healthz`; `/readyz` is for smoke tests; the api `stopTimeout` is 30 s (validated >= 25, above
  the 20 s graceful drain).
- `ingestion` and `loader` are on-demand tasks run by Step Functions. The state machines never
  take a command from their input: they build it with `States.Array` from the task's fixed
  `["-main", "<class>"]` prefix plus validated values. Loader input items are
  `{"target": "dynamodb" | "serving-rows" | "neptune", "manifest": "s3://.../_reports/load-manifests/<dynamodb|neptune>.json", "runId": "run:v1:..."}`
  (`serving-rows` reads `dynamodb.json`); ingestion input is `{"runDir": "s3://..."}` (ingest
  `--execute --run-dir`, then `smoke --execute`).
- `serving-load` state machine (Phase 13): the loader tasks alone, for a Spark run that already
  finished (the Spark run of `scripts/run-bounded-pipeline.sh --pipeline spark` runs on an
  existing cluster and has no loader stage). `scripts/run-bounded-pipeline.sh --pipeline load`
  starts it. Its timeout is `max_loader_tasks x task_timeout_seconds + 300`. Course
  `max_loader_tasks = 2`, so a full load (three targets) is two executions.
- Residual (Phase 13): `storage-loader.neptune.load-role-arn` is required by every entry point,
  and the bulk-load role exists only with the Neptune cluster. With `neptune.enabled = false` the
  variable is left unset on purpose and every workload refuses to start (exit 3) instead of using
  a fake ARN. In course, loaders, ingestion, and the api therefore run only inside a Neptune
  window. Making the key optional when no Neptune target is used is a `service-engineer` change.
- The application uses no SQS queue (Phase 8 human decision 2). The `pipeline-events` queue and
  its DLQ carry EventBridge workflow events only.
- Transient EMR clusters are terminated by the state machine on success and on every caught
  failure. The execution timeout is at least the longest path (create + 2 steps + terminate +
  `max_loader_tasks` loaders), enforced by a precondition, so it never pre-empts a Catch.
  - If the execution is aborted, or Step Functions cannot run the Catch, nothing terminates the
    cluster automatically (that would need a Lambda or a reaper state machine). The cluster then
    stops through idle auto-termination and the bootstrap max-lifetime halt.
  - Every such execution reaches the pipeline-events queue, and the cluster carries the tag
    `scholarchain:state-machine` so an operator can find it.
- An enabled API in a persistent environment requires `certificate_arn`. Then the HTTP listener
  only redirects to HTTPS.
  - The shared API key would otherwise cross the network in plaintext.
  - Any enabled API needs at least one `alb_ingress_cidrs` entry. A plaintext listener can never
    be open to `0.0.0.0/0`. All of this is enforced by plan-time preconditions.

## IAM: permissions boundary and the deployment role

Every role the configuration creates (task roles, EMR, Neptune bulk load, Step Functions) carries
the `<prefix>-workload-boundary` permissions boundary. Its only IAM actions are PassRole,
CreateServiceLinkedRole, and a few reads.

The optional deployment role has PowerUserAccess. For IAM, it may create, change, or attach
policies to `<prefix>-*` roles only when the boundary is attached (`iam:PermissionsBoundary`). It
may attach only `<prefix>-*` policies and AmazonEMRServicePolicy_v2 (`iam:PolicyARN` allowlist). It
may pass roles only to ECS tasks, EMR, EC2, Step Functions, and RDS/Neptune (`iam:PassedToService`).

It may never delete a boundary, change itself or the boundary policy, attach
AdministratorAccess, IAMFullAccess, or PowerUserAccess, or create users, keys, or groups. Changes
to the deployment role or the boundary are applied by a human administrator.

Further limits:
- **Other environments.** It may not change any other environment's deployment role or boundary
  (`scholarchain-*-deployer`, `scholarchain-*-workload-boundary`). Environment names contain no
  `-`, so a `<prefix>-*` wildcard never matches another environment.
- **Secrets.** It cannot read secret values (`secretsmanager:GetSecretValue` and `kms:Decrypt`
  through Secrets Manager are denied). A deploy only references the API key by ARN.

The boundary passes roles only within this environment's prefix, and only to the services that
run them (`iam:PassedToService`). It never passes any deployment role. It denies attaching or
replacing instance profiles on running instances. It allows `secretsmanager:GetSecretValue` only
on the configured API key ARN.

Residual: PowerUserAccess still lets the deployer read data stores (S3 objects, DynamoDB items)
and SSM parameters. Narrowing that needs a per-service deployer policy, which is not done here.

## Destroy protection by environment

S3 Vectors bucket and indexes: `modules/vectors` has two copies of each resource. A persistent
environment uses the copies with `lifecycle.prevent_destroy = true`, so Terraform refuses any plan
that would destroy or replace them, even outside deploy.sh. Course uses the unprotected copies.

Other stateful resources in a persistent environment are protected as follows:

| Resource | Protection |
|---|---|
| DynamoDB tables, Neptune | service-level deletion protection |
| S3 buckets | `force_destroy = false`, so a non-empty bucket cannot be deleted |
| KMS keys | 30-day deletion window |
| Everything stateful | deploy.sh refuses any stateful delete or replace; cleanup.sh refuses persistent environments |

Residual: a human running the Terraform CLI directly against a persistent environment, outside the
approved scripts, is stopped only by those service-level protections. Everything except the
vector resources lacks `prevent_destroy`.

## Phase 8 import plan

Phase 8 created eight resources with the AWS CLI: the curated bucket, the vector bucket, five
indexes, and the RunLedger table. Phase 11 decision 2 deferred their import to Phase 12.
`environments/course/imports.tf` holds `import` blocks that are inactive by default. To use them:

1. Keep the course tfvars aligned with Phase 8: `vector_sse_type = "AES256"`,
   `dynamodb_table_prefix = "scholarchain-dev-"`, `s3_root_prefix = "scholarchain/dev"`, and the
   default index names and spec.
2. Set `TF_VAR_phase8_import='{"enabled":true,"curated_bucket":"<name>","vector_bucket":"<name>","run_ledger_table":"scholarchain-dev-RunLedger"}'`,
   copying the names from the Phase 8 `inventory.txt`.
3. Run `scripts/plan.sh course`. The summary must show `import=10` (bucket, its public access block
   and encryption, the vector bucket, five indexes, and the table) and
   `stateful_replace_or_delete=0`. Reject the plan if any of these resources shows "must be
   replaced".
4. The human approves the checksum, and `deploy.sh` applies it.

After the import, the resources carry the `managed-by` marker tag, so the Phase 8 mode of
`cleanup.sh` refuses them. They are removed only through Terraform. UNVERIFIED: the import ID
format of the two S3 Vectors resource types (assumed to be the ARN).

## Cleanup mode

`settings.cleanup_mode = true` is allowed only when `environment_kind = "ephemeral"`. A plan-time
precondition enforces this. Cleanup mode turns off deletion protection (operational and serving
tables, JobRegistry, Neptune, ALB), turns on `force_destroy` and `force_delete` (S3, S3 Vectors,
ECR), and sets `skip_final_snapshot`. Sequence (human): commit the tfvars change, plan, approve,
deploy, then `bash scripts/cleanup.sh --terraform-env course --backend-config <file>` as a dry run
(it writes the pre-cleanup inventory and the full destroy plan with its checksum). Then rerun it
with `--execute --plan-dir <dry-run evidence dir> --approved-destroy-plan-sha256 <hex> --account
<id> --region <r>` and a typed confirmation. The execute run applies the saved destroy plan of the
dry run after checking its checksum; it never re-plans. QueryAudit keeps deletion protection in every mode (Phase 9, hard-wired), so the
destroy is refused until a reviewed change removes it.

## Justified scanner exceptions

| Finding class | Reason |
|---|---|
| DynamoDB not CMK-encrypted | AWS-owned key: Phase 9 human decision 12 for QueryAudit; Phase 12 decision a (accepted in the Phase 12 human gate) for the other tables |
| Logs bucket SSE-S3 | ALB access logs and S3 server access logs cannot write to SSE-KMS targets |
| ECR AES256 | images hold no data or secrets |
| Task, EMR, and ALB egress 0.0.0.0/0 on 443 | AWS public endpoints have no fixed CIDR. Egress only, and the data tier has no route. |
| Public ALB | the approved ingress, limited to `alb_ingress_cidrs` |
| HTTP listener (course only) | no certificate in the course account. Refused in a persistent environment and toward 0.0.0.0/0. Setting `certificate_arn` enables HTTPS and makes 80 redirect to 443. |
| Wildcard actions (`s3:*` and others) in `<prefix>-workload-boundary` | a permissions boundary is a ceiling, not a grant. Every role's own policies stay least-privilege. The point of the boundary is what it leaves out: IAM writes other than PassRole. The `s3:*` in data-lake policies are Deny (TLS-only) statements. |
| `iam:PassRole` on `role/<prefix>-*` (boundary and deployer) | This is the narrowing itself: only this environment's roles, only with `iam:PassedToService` in the five running services, and never a deployment role (explicit Deny). |
| EMR in-transit encryption off | needs a certificate provider. Traffic stays inside private subnets. |
