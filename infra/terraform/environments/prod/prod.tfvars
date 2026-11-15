# Persistent (prod) environment inputs. Owner: infra-engineer. NO SECRETS, NO ACCOUNT ID.
# scripts/plan.sh passes this file with -var-file and the account-specific values as TF_VAR_*.
# Deletion protection is always on (cleanup mode is refused for environment_kind = persistent).

aws_region     = "us-east-1"
environment    = "prod"
tag_expiration = "2027-06-30"

settings = {
  environment_kind = "persistent"
  cleanup_mode     = false

  s3_root_prefix             = "scholarchain/prod"
  dynamodb_table_prefix      = "scholarchain-prod-"
  vector_sse_type            = "aws:kms"
  s3_versioning              = { raw = true, curated = true, artifacts = true, logs = false }
  s3_noncurrent_version_days = 90
  s3_log_retention_days      = 365

  kms_deletion_window_days = 30
  budget = {
    enabled               = true
    limit_usd             = 200
    thresholds_percent    = [50, 80, 100]
    filter_by_project_tag = true
  }

  # Interface endpoints: ECR (api and dkr) and Logs keep image pulls and log delivery off the NAT;
  # Secrets Manager keeps the API key fetch private; STS for task credentials; Bedrock runtime and
  # S3 Vectors keep model and vector calls in the VPC. s3vectors endpoint availability is UNVERIFIED.
  vpc_cidr                    = "10.43.0.0/16"
  az_count                    = 2
  nat_mode                    = "per-az"
  interface_endpoint_services = ["ecr.api", "ecr.dkr", "logs", "secretsmanager", "sts", "bedrock-runtime"]
  vpc_flow_logs_enabled       = true

  # The HTTP entry point exists (Phase 13). The api stays off here because a persistent API must be
  # HTTPS only (modules/stack precondition) and no ACM certificate exists yet, and because no Spark
  # run has been loaded into prod (serving.run_id and serving.snapshot are required).
  api_service_enabled = false
  certificate_arn     = null # an ACM certificate ARN is REQUIRED before api_service_enabled = true (HTTPS only)
  api_container_port  = 8080 # SCHOLARCHAIN_API_PORT is set from this value (modules/compute)
  api_autoscaling     = { min = 2, max = 6, cpu_target_percent = 60, requests_per_target = 200 }
  container_insights  = true
  config_file_path    = "/opt/docker/conf/scholarchain.conf"
  graph_window        = "1964-2026" # HUMAN DECISION: must be a window of the loaded Spark run
  serving             = { run_id = null, snapshot = null }
  workloads = {
    api       = { cpu = 1024, memory = 2048, command = ["-main", "scholarchain.services.runtime.ApiServerMain"], environment = {} }
    ingestion = { cpu = 2048, memory = 8192, command = ["-main", "scholarchain.services.ingestion.EmbeddingIngestionMain"], environment = {} }
    loader    = { cpu = 1024, memory = 4096, command = ["-main", "scholarchain.services.runtime.LoaderMain"], environment = {} }
  }
  embedding_model_id = "amazon.titan-embed-text-v2:0"
  llm_model_ids      = []
  log_retention_days = 90

  neptune = {
    enabled               = true
    engine_version        = "1.4.8.1"
    min_ncu               = 1
    max_ncu               = 8
    reader_count          = 1
    backup_retention_days = 7
    deletion_protection   = true
    final_snapshot        = true
  }

  emr = {
    release_label        = "emr-7.0.0"
    instance_type        = "m5.xlarge"
    core_count           = 2
    max_capacity_units   = 4
    spot_task_enabled    = false
    idle_timeout_seconds = 1800
    max_lifetime_minutes = 300
    spark_max_executors  = 16
    cluster_enabled      = false
    extra_input_prefixes = []
  }

  workflow = {
    # 1800 create + 2 x 5400 steps + 2430 worst-case terminate + 3 x 3600 loaders = 25830 <= 28800
    pipeline_timeout_seconds  = 28800
    step_timeout_seconds      = 5400
    task_timeout_seconds      = 3600
    ingestion_timeout_seconds = 14400
    max_retries               = 3
    max_loader_tasks          = 3
    queue_retention_seconds   = 1209600
    dlq_retention_seconds     = 1209600
    max_receive_count         = 5
  }

  alarm_thresholds = {
    api_error_lines_per_5m       = 10
    api_5xx_per_5m               = 5
    api_p95_seconds              = 25
    ecs_cpu_percent              = 80
    ecs_memory_percent           = 80
    neptune_cpu_percent          = 75
    dynamodb_throttles_per_5m    = 0
    bedrock_input_tokens_per_day = 52000000
  }
}
