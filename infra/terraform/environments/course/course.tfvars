# Course environment inputs. Owner: infra-engineer. NO SECRETS, NO ACCOUNT ID.
# scripts/plan.sh passes this file with -var-file and the account-specific values as TF_VAR_*
# (see variables.tf). Every bound below is a reviewed default; raising an EMR, ECS, Neptune, or
# Bedrock bound is an expensive scale change that needs human approval (docs/agents.md section 8).

aws_region  = "us-east-1" # Phase 8 resources and the Titan v2 model are in us-east-1
environment = "course"

# Required tags: project = scholarchain and environment are fixed in main.tf; course and owner come
# from TF_VAR_tag_course and TF_VAR_tag_owner (not committed).
tag_expiration = "2026-12-31"

settings = {
  environment_kind = "ephemeral"
  cleanup_mode     = false # set true only for the final human-approved teardown (README "Cleanup mode")

  # Storage layout. Kept equal to the Phase 8 run configuration so the Phase 8 import keeps names
  # and the existing objects under the root prefix stay addressable.
  s3_root_prefix             = "scholarchain/dev"
  dynamodb_table_prefix      = "scholarchain-dev-"
  vector_sse_type            = "AES256" # the Phase 8 vector bucket is AES256; aws:kms would replace it
  s3_versioning              = { raw = true, curated = false, artifacts = true, logs = false }
  s3_noncurrent_version_days = 30
  s3_log_retention_days      = 30

  kms_deletion_window_days = 7
  budget = {
    enabled               = true
    limit_usd             = 25 # course bound: Phase 8 human gate, "well under the 25 dollar budget"
    thresholds_percent    = [50, 80, 100]
    filter_by_project_tag = false
  }

  # Network: two AZs, gateway endpoints only (S3, DynamoDB: no hourly cost). The default between run
  # windows is nat_mode = "none": an always-on NAT gateway alone is about 33 USD per month (README
  # "Cost"). Use nat_mode = "single" only for a bounded run window (EMR, ingestion, or loader tasks
  # need it to reach ECR, Bedrock, KMS, STS, CloudWatch, the EMR control plane, and S3 Vectors; EMR
  # 7.x gets no automatic EMR service endpoint), then set it back to "none"; each change goes
  # through plan.sh, human approval, and deploy.sh. "single" is one NAT gateway with one elastic IP
  # in the first public subnet (first AZ, the AZ of the EMR subnet); every app route table gets
  # 0.0.0.0/0 to it. The data tier never gets an internet route.
  # PHASE 15 RUN WINDOW (WO-15-R01): "single" is ON for the Phase 15 EMR experiment window. Set it
  # back to "none" when the window closes (plan.sh, human approval, deploy.sh).
  vpc_cidr                    = "10.42.0.0/16"
  az_count                    = 2
  nat_mode                    = "single"
  interface_endpoint_services = []
  vpc_flow_logs_enabled       = true

  # Runtime. The HTTP entry point exists (Phase 13, WO-13-01), so api_service_enabled is usable.
  # It stays false by default for COST, not for a code reason: a running API needs the ALB (about
  # 16 USD per month), at least one Fargate task of 1 vCPU / 2 GiB (about 36 USD per month), a
  # Neptune cluster (about 117 USD per month at 1 NCU), and NAT or interface endpoints to pull the
  # image (about 33 USD per month for one NAT), which together exceed the 25 USD course budget
  # several times over if left on (README "Cost"). Turn it on only for a bounded API window:
  # neptune.enabled = true, nat_mode = "single", serving.run_id and serving.snapshot set to the
  # loaded Spark run, TF_VAR_api_key_secret_arn and TF_VAR_alb_ingress_cidrs set, then plan.sh,
  # human approval, deploy.sh, smoke-test.sh; afterwards back to false through the same path.
  api_service_enabled = false
  api_container_port  = 8080 # SCHOLARCHAIN_API_PORT is set from this value (modules/compute)
  api_autoscaling     = { min = 1, max = 2, cpu_target_percent = 60, requests_per_target = 200 }
  container_insights  = false
  config_file_path    = "/opt/docker/conf/scholarchain.conf" # packaged in the image (WO-13-01)

  # HUMAN DECISION (storage-engineer recommendation in infra/runs/storage-serving.example.conf): the
  # spanning window of the Spark run. It must be one of the run's windows, or the loaders refuse.
  graph_window = "1964-2026"

  # The loaded Spark run the api serves (run:v1:<64 hex> and its snapshot label). Required before
  # api_service_enabled = true; set them from the run ledger of the load (run-bounded-pipeline.sh).
  serving = { run_id = null, snapshot = null }

  # Commands are exactly ["-main", "<class>"]; the image entrypoint is /opt/docker/bin/services.
  # Step Functions appends the per-run arguments (modules/workflow): loader target, --manifest,
  # --run-id; ingestion ingest --execute --run-dir, or smoke --execute.
  workloads = {
    api       = { cpu = 1024, memory = 2048, command = ["-main", "scholarchain.services.runtime.ApiServerMain"], environment = {} }
    ingestion = { cpu = 1024, memory = 4096, command = ["-main", "scholarchain.services.ingestion.EmbeddingIngestionMain"], environment = {} }
    loader    = { cpu = 1024, memory = 4096, command = ["-main", "scholarchain.services.runtime.LoaderMain"], environment = {} }
  }
  embedding_model_id = "amazon.titan-embed-text-v2:0" # Phase 8 human decision 1
  llm_model_ids      = []                             # chosen later by rag-engineer and the human
  log_retention_days = 14

  # Neptune Serverless v2 bills its minimum NCU every hour it exists (about 117 USD per month at
  # 1 NCU, README "Cost"), so the course creates it only for a bounded load and query window:
  # enabled = true, plan, approve, deploy; afterwards enabled = false, plan, approve, deploy
  # (README "Neptune window"). The course cluster has its own deletion_protection = false and no
  # final snapshot because it holds nothing that is not reloadable from <root>/graph/; ending a
  # window never needs cleanup_mode and never touches another stateful resource.
  neptune = {
    enabled               = false
    engine_version        = "1.4.8.1" # required when enabled: a verified engine version, for example 1.N.N.N
    min_ncu               = 1
    max_ncu               = 2.5
    reader_count          = 0
    backup_retention_days = 1
    deletion_protection   = false
    final_snapshot        = false
  }

  # Managed scaling counts core and task units, not the primary: max_capacity_units = 3 allows
  # 1 primary + 3 core/task instances (4; here 2 core + 1 Spot task). Run configurations therefore
  # need EMR_MAX_INSTANCES >= 4 (infra/runs/exp-b-hadoop.course.conf); m5.xlarge, idle 1800.
  emr = {
    release_label        = "emr-7.0.0"
    instance_type        = "m5.xlarge"
    core_count           = 1
    max_capacity_units   = 3
    spot_task_enabled    = true
    idle_timeout_seconds = 1800
    max_lifetime_minutes = 180
    spark_max_executors  = 8
    cluster_enabled      = true # EMR cluster on for the Phase 15 Experiment B window, with NAT enabled
    extra_input_prefixes = []
  }

  workflow = {
    # 1800 create + 2 x 3000 steps + 2430 worst-case terminate + 2 x 1800 loaders = 13830 <= 14400
    pipeline_timeout_seconds  = 14400
    step_timeout_seconds      = 3000
    task_timeout_seconds      = 1800
    ingestion_timeout_seconds = 14400
    max_retries               = 2
    max_loader_tasks          = 2
    queue_retention_seconds   = 345600
    dlq_retention_seconds     = 1209600
    max_receive_count         = 5
  }

  alarm_thresholds = {
    api_error_lines_per_5m       = 10
    api_5xx_per_5m               = 5
    api_p95_seconds              = 25
    ecs_cpu_percent              = 85
    ecs_memory_percent           = 85
    neptune_cpu_percent          = 80
    dynamodb_throttles_per_5m    = 0
    bedrock_input_tokens_per_day = 52000000 # Phase 8 MAX_INPUT_TOKENS
  }
}
