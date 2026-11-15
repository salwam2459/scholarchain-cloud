# Inputs of the ScholarChain stack. Owner: infra-engineer.
# Every value comes from an environment's <env>.tfvars (committed, no secrets) or from TF_VAR_*
# set by scripts/plan.sh (image tag, and account-specific values the human keeps out of the
# repository). No default names an account, bucket, endpoint, model, or threshold that the code
# does not already define.

# ------------------------------------------------------------------ environment
variable "environment" {
  description = "Environment name (core scholarchain.environment; tags; name prefix scholarchain-<environment>)."
  type        = string

  validation {
    condition     = can(regex("^[a-z][a-z0-9]{1,15}$", var.environment))
    error_message = "environment must be 2-16 of a-z 0-9 starting with a letter, with no \"-\": IAM wildcards <prefix>-* must never match another environment (scholarchain-prod-* would match scholarchain-prod-eu-*)."
  }
}

variable "environment_kind" {
  description = "ephemeral (course: cleanup mode allowed) or persistent (deletion protection always on)."
  type        = string

  validation {
    condition     = contains(["ephemeral", "persistent"], var.environment_kind)
    error_message = "environment_kind must be ephemeral or persistent."
  }
}

variable "cleanup_mode" {
  description = "Disable deletion protection and enable force_destroy so a human-approved destroy can remove the environment. Ephemeral only."
  type        = bool
  default     = false
}

variable "required_tags" {
  description = "course, project, environment, owner, expiration (YYYY-MM-DD); the same map as the provider default_tags."
  type        = map(string)
}

# ------------------------------------------------------------------ naming and storage layout
variable "bucket_name_suffix" {
  description = "Suffix that makes the S3 and vector bucket names globally unique (names: scholarchain-<env>-<zone>-<suffix>)."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{2,20}$", var.bucket_name_suffix))
    error_message = "bucket_name_suffix must be 3-21 of a-z 0-9 -."
  }
}

variable "bucket_name_overrides" {
  description = "Exact names for raw, curated, artifacts, or logs (for importing existing buckets such as the Phase 8 curated bucket)."
  type        = map(string)
  default     = {}
}

variable "vector_bucket_name_override" {
  description = "Exact vector bucket name (for importing the Phase 8 vector bucket), or null."
  type        = string
  default     = null
}

variable "s3_root_prefix" {
  description = "scholarchain.storage-loader.s3.root-prefix."
  type        = string
}

variable "s3_versioning" {
  description = "Versioning per bucket (raw, curated, artifacts, logs)."
  type        = map(bool)
}

variable "s3_noncurrent_version_days" {
  description = "Noncurrent version expiry."
  type        = number
}

variable "s3_log_retention_days" {
  description = "Expiry of the logs bucket and <root>/logs/."
  type        = number
}

variable "dynamodb_table_prefix" {
  description = "Core storage.dynamodb-table-prefix."
  type        = string
}

variable "vector_index_names" {
  description = "Physical index names by logical name (core storage.vector-indexes). The Phase 8 configuration used the logical names."
  type        = map(string)
  default = {
    "researcher-profile-v1"        = "researcher-profile-v1"
    "collaboration-community-v1"   = "collaboration-community-v1"
    "paper-abstract-v1"            = "paper-abstract-v1"
    "collaboration-path-v1"        = "collaboration-path-v1"
    "topic-institution-summary-v1" = "topic-institution-summary-v1"
  }
}

variable "vector_index_spec" {
  description = "vector-index-spec of embedding-ingestion-example.conf (code)."
  type = object({
    dimension           = number
    distance_metric     = string
    data_type           = string
    non_filterable_keys = list(string)
  })
  default = {
    dimension           = 1024
    distance_metric     = "cosine"
    data_type           = "float32"
    non_filterable_keys = ["schema", "textKey", "textSha256", "modelVersion", "runId", "snapshot", "sourceKey", "sourceVersion", "chunkId"]
  }
}

variable "vector_sse_type" {
  description = "Vector bucket encryption: AES256 (Phase 8 bucket) or aws:kms (data CMK)."
  type        = string
}

# ------------------------------------------------------------------ security and cost foundation
variable "kms_deletion_window_days" {
  description = "KMS deletion window."
  type        = number
}

variable "alert_email_addresses" {
  description = "Alert subscribers (set with TF_VAR_alert_email_addresses; never committed)."
  type        = list(string)
  default     = []
}

variable "budget" {
  description = "Optional monthly budget."
  type = object({
    enabled               = bool
    limit_usd             = number
    thresholds_percent    = list(number)
    filter_by_project_tag = bool
  })
}

variable "activate_cost_allocation_tags" {
  description = "Activate cost allocation tags (payer account only)."
  type        = bool
  default     = false
}

variable "deployer_trusted_principal_arns" {
  description = "Principals that may assume the deployment role (TF_VAR_; empty = no role)."
  type        = list(string)
  default     = []
}

# ------------------------------------------------------------------ network
variable "vpc_cidr" {
  description = "VPC /16."
  type        = string
}

variable "az_count" {
  description = "AZs (2..4)."
  type        = number
}

variable "nat_mode" {
  description = "single, per-az, or none."
  type        = string
}

variable "interface_endpoint_services" {
  description = "Interface endpoint service suffixes."
  type        = list(string)
  default     = []
}

variable "alb_ingress_cidrs" {
  description = "Approved ingress CIDRs of the ALB (TF_VAR_ or tfvars)."
  type        = list(string)
}

variable "vpc_flow_logs_enabled" {
  description = "VPC flow logs (REJECT) to the logs bucket."
  type        = bool
  default     = true
}

# ------------------------------------------------------------------ runtime
variable "image_tag" {
  description = "40-hex Git SHA of the services image (scripts/plan.sh sets it from HEAD)."
  type        = string
}

variable "workloads" {
  description = "Task sizing, command, and extra environment per workload."
  type = map(object({
    cpu         = number
    memory      = number
    command     = list(string)
    environment = map(string)
  }))
}

variable "config_file_path" {
  description = "SCHOLARCHAIN_CONFIG_FILE inside the container: the versioned HOCON file packaged in the image (WO-13-01)."
  type        = string
  default     = "/opt/docker/conf/scholarchain.conf"

  validation {
    condition     = var.config_file_path != null && can(regex("^/[A-Za-z0-9._/-]+\\.conf$", var.config_file_path))
    error_message = "config_file_path must be an absolute path to a .conf file in the image (every entry point refuses to start without it)."
  }
}

variable "graph_window" {
  description = "SCHOLARCHAIN_GRAPH_WINDOW: the one YYYY-YYYY graph window loaded into Neptune and served (storage-loader.neptune.windows, metrics-window, rag windows). Must be a window of the Spark run."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{4}-[0-9]{4}$", var.graph_window)) && try(tonumber(split("-", var.graph_window)[0]) <= tonumber(split("-", var.graph_window)[1]), false)
    error_message = "graph_window must be YYYY-YYYY with the first year not after the second."
  }
}

variable "serving" {
  # The job registry mode is deliberately not an input: the packaged file's default "durable" (the
  # shared DynamoDB registry) is the only mode that keeps Idempotency-Key replay correct across
  # several api tasks (Phase 11 R3).
  description = "What the api serves: run_id (run:v1:<64 hex>) and snapshot of the loaded Spark run. Required when api_service_enabled."
  type = object({
    run_id   = optional(string)
    snapshot = optional(string)
  })
  default = {}

  validation {
    condition     = var.serving.run_id == null || can(regex("^run:v1:[0-9a-f]{64}$", var.serving.run_id))
    error_message = "serving.run_id must be a core run ID run:v1:<64 lowercase hex>."
  }
  validation {
    condition     = var.serving.snapshot == null || can(regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$", var.serving.snapshot))
    error_message = "serving.snapshot must be a snapshot label [A-Za-z0-9][A-Za-z0-9._-]*."
  }
}

variable "api_service_enabled" {
  description = "Create the ALB and api service (needs Neptune, serving.run_id and snapshot, and api_key_secret_arn)."
  type        = bool
}

variable "api_container_port" {
  description = "scholarchain.api.server.port."
  type        = number
}

variable "api_autoscaling" {
  description = "API autoscaling bounds."
  type = object({
    min                 = number
    max                 = number
    cpu_target_percent  = number
    requests_per_target = number
  })
}

variable "api_key_secret_arn" {
  description = "Secrets Manager ARN of the single shared API key (Phase 11 decision 3: accepted residual risk). TF_VAR_ only."
  type        = string
  default     = null

  validation {
    condition     = var.api_key_secret_arn == null || can(regex("^arn:aws[a-z-]*:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+$", var.api_key_secret_arn))
    error_message = "api_key_secret_arn must be a Secrets Manager secret ARN."
  }
}

variable "api_key_secret_kms_key_arn" {
  description = "CMK of the API key secret, or null for the AWS-managed key."
  type        = string
  default     = null
}

variable "certificate_arn" {
  description = "ACM certificate for HTTPS, or null (HTTP only)."
  type        = string
  default     = null
}

variable "alb_idle_timeout_seconds" {
  description = "ALB idle timeout."
  type        = number
  default     = 60
}

variable "container_insights" {
  description = "ECS Container Insights."
  type        = bool
  default     = false
}

variable "embedding_model_id" {
  description = "Core models.embedding-model-id (Phase 8 decision 1)."
  type        = string
}

variable "llm_model_ids" {
  description = "Bedrock LLM model IDs the API may call (core models.llm-model-id is the first). Empty until rag-engineer and the human choose one."
  type        = list(string)
  default     = []
}

variable "bedrock_inference_profile_arns" {
  description = "Extra Bedrock inference-profile ARNs the API may invoke."
  type        = list(string)
  default     = []
}

variable "log_retention_days" {
  description = "CloudWatch Logs retention."
  type        = number

  validation {
    condition     = contains([1, 3, 5, 7, 14, 30, 60, 90, 120, 150, 180, 365, 400, 545, 731, 1096, 1827, 2192, 2557, 2922, 3288, 3653], var.log_retention_days)
    error_message = "log_retention_days must be a CloudWatch Logs retention value."
  }
}

# ------------------------------------------------------------------ data services
variable "neptune" {
  description = "Neptune Serverless v2 settings. enabled = false creates no cluster (course default; persistent environments must enable it)."
  type = object({
    enabled               = bool
    engine_version        = string
    min_ncu               = number
    max_ncu               = number
    reader_count          = number
    backup_retention_days = number
    deletion_protection   = bool # Neptune only; independent of cleanup_mode so the course Neptune window never touches other resources
    final_snapshot        = bool # take a final snapshot when the cluster is deleted
  })
}

variable "emr" {
  description = "EMR settings (run configurations must agree: EMR_RELEASE_LABEL, EMR_MAX_INSTANCES, EMR_ALLOWED_INSTANCE_TYPES, EMR_EXPECTED_IDLE_TIMEOUT_SECONDS)."
  type = object({
    release_label        = string
    instance_type        = string
    core_count           = number
    max_capacity_units   = number
    spot_task_enabled    = bool
    idle_timeout_seconds = number
    max_lifetime_minutes = number
    spark_max_executors  = number
    cluster_enabled      = bool
    extra_input_prefixes = list(string)
  })
}

variable "workflow" {
  description = "Step Functions and queue bounds."
  type = object({
    pipeline_timeout_seconds  = number
    step_timeout_seconds      = number
    task_timeout_seconds      = number
    ingestion_timeout_seconds = number
    max_retries               = number
    max_loader_tasks          = number
    queue_retention_seconds   = number
    dlq_retention_seconds     = number
    max_receive_count         = number
  })
}

variable "alarm_thresholds" {
  description = "Alarm thresholds."
  type = object({
    api_error_lines_per_5m       = number
    api_5xx_per_5m               = number
    api_p95_seconds              = number
    ecs_cpu_percent              = number
    ecs_memory_percent           = number
    neptune_cpu_percent          = number
    dynamodb_throttles_per_5m    = number
    bedrock_input_tokens_per_day = number
  })
}

variable "plaintext_min_prefix_length" {
  description = "Smallest IPv4 prefix length an alb_ingress_cidrs entry may have while the listener is plaintext HTTP (no certificate_arn)."
  type        = number
  default     = 24

  validation {
    condition     = var.plaintext_min_prefix_length >= 8 && var.plaintext_min_prefix_length <= 32
    error_message = "plaintext_min_prefix_length must be 8..32."
  }
}
