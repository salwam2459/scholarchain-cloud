# ScholarChain environment composition. Owner: infra-engineer.
#
# Every environment root (infra/terraform/environments/<env>) calls this one module with its own
# variable file, so environments differ only in reviewed inputs, never in structure.
# Cleanup mode (cleanup_mode = true, allowed only when environment_kind = "ephemeral") turns off
# deletion protection (DynamoDB operational and serving tables, Neptune, ALB) and turns on
# force_destroy (S3, S3 Vectors, ECR) and skip_final_snapshot, so that a human-approved destroy can
# remove the course environment. QueryAudit keeps deletion protection in every mode (hard-wired in
# modules/serving-tables, Phase 9); removing it is a reviewed change, not a variable.

locals {
  name_prefix = "scholarchain-${var.environment}"
  protect     = !var.cleanup_mode
  root        = var.s3_root_prefix

  bucket_names = {
    for z in ["raw", "curated", "artifacts", "logs"] :
    z => lookup(var.bucket_name_overrides, z, "${local.name_prefix}-${z}-${var.bucket_name_suffix}")
  }
  vector_bucket_name = coalesce(var.vector_bucket_name_override, "${local.name_prefix}-vectors-${var.bucket_name_suffix}")

  region    = module.foundation.region
  partition = module.foundation.partition

  embedding_model_arns = ["arn:${local.partition}:bedrock:${local.region}::foundation-model/${var.embedding_model_id}"]
  llm_model_arns       = [for m in var.llm_model_ids : "arn:${local.partition}:bedrock:${local.region}::foundation-model/${m}"]

  log_group_patterns = [
    "/${local.name_prefix}/*",
    "/aws/vendedlogs/states/${local.name_prefix}-*",
    "/aws/neptune/${local.name_prefix}-graph/*",
  ]

  # Core configuration (modules/core/src/main/resources/scholarchain-defaults.conf); the variable
  # names are the ones ConfigLoader reads. Bounds, thresholds, and the storage-loader, rag, and api
  # sections come from the versioned HOCON file at SCHOLARCHAIN_CONFIG_FILE, packaged in the image
  # (modules/services/src/universal/conf/scholarchain.conf, WO-13-01). Its deployment-specific
  # keys resolve from the SCHOLARCHAIN_* variables below; an unset one fails the start closed.
  core_environment = merge(
    {
      SCHOLARCHAIN_ENVIRONMENT           = var.environment
      SCHOLARCHAIN_AWS_REGION            = local.region
      SCHOLARCHAIN_RAW_BUCKET            = module.data_lake.bucket_names["raw"]
      SCHOLARCHAIN_SAMPLE_BUCKET         = module.data_lake.bucket_names["raw"]
      SCHOLARCHAIN_CURATED_BUCKET        = module.data_lake.bucket_names["curated"]
      SCHOLARCHAIN_NEPTUNE_ENDPOINT      = var.neptune.enabled ? module.neptune[0].endpoint : "unused-neptune-disabled"
      SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX = var.dynamodb_table_prefix
      SCHOLARCHAIN_VECTOR_BUCKET         = module.vectors.vector_bucket_name
      SCHOLARCHAIN_EMBEDDING_MODEL_ID    = var.embedding_model_id
      # Every workload (WO-13-01): the config file, the storage root prefix, and the one graph
      # window the storage-loader and rag sections read.
      SCHOLARCHAIN_CONFIG_FILE    = var.config_file_path
      SCHOLARCHAIN_S3_ROOT_PREFIX = local.root
      SCHOLARCHAIN_GRAPH_WINDOW   = var.graph_window
    },
    { for k, v in module.vectors.index_names : "SCHOLARCHAIN_VECTOR_INDEX_${upper(replace(k, "-", "_"))}" => v },
    length(var.llm_model_ids) == 0 ? {} : { SCHOLARCHAIN_LLM_MODEL_ID = var.llm_model_ids[0] },
    # storage-loader.neptune.load-role-arn. Without a Neptune cluster there is no bulk-load role,
    # and the variable is left unset on purpose: the packaged file then keeps "__UNSET__" and every
    # workload refuses to start (exit 3, config refused) instead of running against a fake ARN.
    # So in the course environment loaders, ingestion, and the api run only inside a Neptune
    # window (README "Neptune window"); see the residual in infra/terraform/README.md.
    var.neptune.enabled ? { SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN = module.neptune[0].bulk_load_role_arn } : {},
  )

  # api-only variables: which loaded Spark run the API serves. They change with each data release
  # and are reviewed tfvars inputs, never per-request values. SCHOLARCHAIN_API_PORT is set by
  # modules/compute from api_container_port; SCHOLARCHAIN_API_JOB_REGISTRY_MODE is left unset so
  # the file default "durable" applies.
  api_environment = merge(
    var.serving.run_id == null ? {} : { SCHOLARCHAIN_SERVING_RUN_ID = var.serving.run_id },
    var.serving.snapshot == null ? {} : { SCHOLARCHAIN_SERVING_SNAPSHOT = var.serving.snapshot },
  )

  workloads = {
    for k, w in var.workloads : k => merge(w, {
      environment = merge(w.environment, k == "api" ? local.api_environment : {})
    })
  }
}

# Plan-time guards: refused combinations fail the plan with a reason.
resource "terraform_data" "guards" {
  input = { environment = var.environment, kind = var.environment_kind, cleanup = var.cleanup_mode }

  lifecycle {
    precondition {
      condition     = !var.cleanup_mode || var.environment_kind == "ephemeral"
      error_message = "cleanup_mode is allowed only in an ephemeral environment (environment_kind = ephemeral)."
    }
    precondition {
      condition     = var.environment_kind != "persistent" || (var.nat_mode == "per-az" && var.neptune.enabled && var.neptune.deletion_protection && var.neptune.final_snapshot && var.neptune.backup_retention_days >= 7)
      error_message = "A persistent environment needs nat_mode = per-az, Neptune enabled with deletion protection and a final snapshot, and Neptune backups of at least 7 days."
    }
    # The shared API key travels in a request header, so a persistent API is HTTPS only (the HTTP
    # listener then only redirects to 443).
    precondition {
      condition     = !(var.environment_kind == "persistent" && var.api_service_enabled) || var.certificate_arn != null
      error_message = "A persistent environment with api_service_enabled needs certificate_arn (HTTPS); plaintext HTTP would expose the API key."
    }
    precondition {
      condition     = !var.api_service_enabled || length(var.alb_ingress_cidrs) > 0
      error_message = "api_service_enabled needs at least one approved CIDR in alb_ingress_cidrs."
    }
    # ApiServerMain needs a real Neptune endpoint (a placeholder fails the start with exit 1), the
    # served run, and the API key; without them the service only crash-loops behind the ALB.
    precondition {
      condition     = !var.api_service_enabled || (var.neptune.enabled && var.serving.run_id != null && var.serving.snapshot != null && var.api_key_secret_arn != null)
      error_message = "api_service_enabled needs neptune.enabled = true, serving.run_id and serving.snapshot (the loaded Spark run), and api_key_secret_arn."
    }
    # Without NAT or interface endpoints, tasks in the private app subnets cannot pull from ECR or
    # read Secrets Manager, so the service would never become healthy.
    precondition {
      condition     = !var.api_service_enabled || var.nat_mode != "none" || length(setintersection(toset(var.interface_endpoint_services), toset(["ecr.api", "ecr.dkr", "secretsmanager", "logs"]))) == 4
      error_message = "api_service_enabled needs nat_mode single or per-az, or the ecr.api, ecr.dkr, secretsmanager, and logs interface endpoints."
    }
    precondition {
      # Any wide range counts, not only the literal 0.0.0.0/0 (0.0.0.0/1 + 128.0.0.0/1 is the same);
      # the network module accepts IPv4 CIDRs only, so ::/0 cannot be supplied at all.
      condition = !(var.api_service_enabled && var.certificate_arn == null) || alltrue([
        for c in var.alb_ingress_cidrs : tonumber(split("/", c)[1]) >= var.plaintext_min_prefix_length
      ])
      error_message = "A plaintext HTTP listener may only be open to CIDRs of prefix length >= plaintext_min_prefix_length; set certificate_arn or narrow alb_ingress_cidrs."
    }
  }
}

module "foundation" {
  source = "../foundation"

  name_prefix                   = local.name_prefix
  log_group_name_patterns       = local.log_group_patterns
  kms_deletion_window_days      = var.kms_deletion_window_days
  alert_email_addresses         = var.alert_email_addresses
  budget                        = var.budget
  project_tag_value             = var.required_tags["project"]
  activate_cost_allocation_tags = var.activate_cost_allocation_tags
  s3vectors_kms_enabled         = var.vector_sse_type == "aws:kms"
}

module "data_lake" {
  source = "../data-lake"

  bucket_names            = local.bucket_names
  root_prefix             = local.root
  kms_key_arn             = module.foundation.data_kms_key_arn
  versioning              = var.s3_versioning
  force_destroy           = var.cleanup_mode
  noncurrent_version_days = var.s3_noncurrent_version_days
  log_retention_days      = var.s3_log_retention_days
}

module "network" {
  source = "../network"

  name_prefix                 = local.name_prefix
  vpc_cidr                    = var.vpc_cidr
  az_count                    = var.az_count
  nat_mode                    = var.nat_mode
  interface_endpoint_services = var.interface_endpoint_services
  alb_ingress_cidrs           = var.alb_ingress_cidrs
  alb_listener_ports          = var.certificate_arn == null ? [80] : [80, 443]
  api_container_port          = var.api_container_port
  enable_flow_logs            = var.vpc_flow_logs_enabled
  flow_logs_bucket_arn        = var.vpc_flow_logs_enabled ? module.data_lake.bucket_arns["logs"] : null
}

module "operational_tables" {
  source = "../operational-tables"

  table_prefix                = var.dynamodb_table_prefix
  deletion_protection_enabled = local.protect
  policy_name_prefix          = "${local.name_prefix}-"
}

module "vectors" {
  source = "../vectors"

  vector_bucket_name = local.vector_bucket_name
  prevent_destroy    = var.environment_kind == "persistent"
  index_names        = var.vector_index_names
  index_spec         = var.vector_index_spec
  sse_type           = var.vector_sse_type
  kms_key_arn        = var.vector_sse_type == "aws:kms" ? module.foundation.data_kms_key_arn : null
  force_destroy      = var.cleanup_mode
  policy_name_prefix = "${local.name_prefix}-"
  writer_role_arns   = [module.identity.role_arns["ingestion"]]
  admin_principal_arns = compact([
    module.identity.deployer_role_arn,
  ])
}

# Neptune is optional in the ephemeral course environment (neptune.enabled): Serverless v2 bills
# its minimum NCU every hour it exists, so the course creates it only for bounded load and query
# windows (README "Cost"). Persistent environments must enable it (guard above).
module "neptune" {
  source = "../neptune"
  count  = var.neptune.enabled ? 1 : 0

  name_prefix              = local.name_prefix
  permissions_boundary_arn = module.identity.permissions_boundary_arn
  engine_version           = var.neptune.engine_version
  subnet_ids               = module.network.data_subnet_ids
  security_group_id        = module.network.security_group_ids["neptune"]
  kms_key_arn              = module.foundation.data_kms_key_arn
  logs_kms_key_arn         = module.foundation.logs_kms_key_arn
  log_retention_days       = var.log_retention_days
  min_ncu                  = var.neptune.min_ncu
  max_ncu                  = var.neptune.max_ncu
  reader_count             = var.neptune.reader_count
  backup_retention_days    = var.neptune.backup_retention_days
  deletion_protection      = local.protect && var.neptune.deletion_protection
  skip_final_snapshot      = var.cleanup_mode || !var.neptune.final_snapshot
  curated_bucket_name      = module.data_lake.bucket_names["curated"]
  root_prefix              = local.root
  policy_name_prefix       = "${local.name_prefix}-"
}

module "compute" {
  source = "../compute"

  name_prefix              = local.name_prefix
  repository_name          = "${local.name_prefix}/services"
  image_tag                = var.image_tag
  force_destroy            = var.cleanup_mode
  log_group_prefix         = "/${local.name_prefix}"
  log_retention_days       = var.log_retention_days
  logs_kms_key_arn         = module.foundation.logs_kms_key_arn
  container_insights       = var.container_insights
  workloads                = local.workloads
  core_environment         = local.core_environment
  task_execution_role_arn  = module.identity.task_execution_role_arn
  task_role_arns           = module.identity.role_arns
  api_key_secret_arn       = var.api_key_secret_arn
  api_container_port       = var.api_container_port
  api_service_enabled      = var.api_service_enabled
  api_autoscaling          = var.api_autoscaling
  vpc_id                   = module.network.vpc_id
  public_subnet_ids        = module.network.public_subnet_ids
  app_subnet_ids           = module.network.app_subnet_ids
  alb_security_group_id    = module.network.security_group_ids["alb"]
  api_security_group_id    = module.network.security_group_ids["api"]
  logs_bucket_name         = module.data_lake.bucket_names["logs"]
  certificate_arn          = var.certificate_arn
  alb_deletion_protection  = local.protect && var.environment_kind == "persistent"
  alb_idle_timeout_seconds = var.alb_idle_timeout_seconds
  discovery_namespace      = "${var.environment}.scholarchain.internal"
}

module "identity" {
  source = "../identity"

  providers = {
    aws          = aws
    aws.untagged = aws.untagged
  }

  name_prefix                     = local.name_prefix
  curated_bucket_name             = module.data_lake.bucket_names["curated"]
  root_prefix                     = local.root
  kms_key_arn                     = module.foundation.data_kms_key_arn
  ecr_repository_arn              = module.compute.ecr_repository_arn
  log_group_arns                  = values(module.compute.log_group_arns)
  api_key_secret_arn              = var.api_key_secret_arn
  api_key_secret_kms_key_arn      = var.api_key_secret_kms_key_arn
  runtime_bedrock_resource_arns   = concat(local.embedding_model_arns, local.llm_model_arns, var.bedrock_inference_profile_arns)
  embedding_bedrock_resource_arns = local.embedding_model_arns
  deployer_trusted_principal_arns = var.deployer_trusted_principal_arns

  # Account-wide EC2 Spot service-linked role, only where the EMR Spot task group is enabled.
  ec2_spot_service_linked_role_enabled = var.emr.spot_task_enabled

  api_policy_arns = merge(
    {
      operational = module.operational_tables.runtime_policy_arn
      vectors     = module.vectors.reader_policy_arn
    },
    var.neptune.enabled ? { neptune = module.neptune[0].runtime_read_policy_arn } : {},
  )
  loader_policy_arns = merge(
    { operational = module.operational_tables.loader_policy_arn },
    var.neptune.enabled ? { neptune = module.neptune[0].loader_policy_arn } : {},
  )
  ingestion_policy_arns = {
    operational = module.operational_tables.ingestion_policy_arn
    vectors     = module.vectors.writer_policy_arn
  }
}

# Phase 9 and 11 module, unchanged semantics: five serving tables, QueryAudit, the job registry, and
# their policies. The loader role is the loader task role; the runtime role and the job registry
# role are the api task role (the query service).
module "serving_tables" {
  source = "../serving-tables"

  table_prefix                             = var.dynamodb_table_prefix
  point_in_time_recovery_enabled           = true
  deletion_protection_enabled              = local.protect
  job_registry_deletion_protection_enabled = local.protect
  loader_role_name                         = module.identity.role_names["loader"]
  runtime_role_name                        = module.identity.role_names["api"]
  job_registry_role_name                   = module.identity.role_names["api"]
  policy_name_prefix                       = "${local.name_prefix}-"
  tags                                     = var.required_tags
}

module "emr" {
  source = "../emr"

  permissions_boundary_arn     = module.identity.permissions_boundary_arn
  name_prefix                  = local.name_prefix
  release_label                = var.emr.release_label
  vpc_id                       = module.network.vpc_id
  subnet_ids                   = module.network.app_subnet_ids
  endpoints_security_group_id  = module.network.security_group_ids["endpoints"]
  bucket_names                 = module.data_lake.bucket_names
  input_prefixes               = concat(["${local.root}/raw/"], var.emr.extra_input_prefixes)
  output_prefixes              = ["${local.root}/curated/", "${local.root}/graph/"]
  kms_key_arn                  = module.foundation.data_kms_key_arn
  instance_type                = var.emr.instance_type
  core_count                   = var.emr.core_count
  max_capacity_units           = var.emr.max_capacity_units
  spot_task_enabled            = var.emr.spot_task_enabled
  spot_service_linked_role_arn = module.identity.ec2_spot_service_linked_role_arn
  idle_timeout_seconds         = var.emr.idle_timeout_seconds
  max_lifetime_minutes         = var.emr.max_lifetime_minutes
  spark_max_executors          = var.emr.spark_max_executors
  cluster_enabled              = var.emr.cluster_enabled
  cluster_name                 = "${local.name_prefix}-emr"
}

module "workflow" {
  source = "../workflow"

  permissions_boundary_arn  = module.identity.permissions_boundary_arn
  name_prefix               = local.name_prefix
  run_job_flow_parameters   = module.emr.run_job_flow_parameters
  cluster_tags              = var.required_tags
  emr_service_role_arn      = module.emr.service_role_arn
  emr_instance_role_arn     = module.emr.instance_role_arn
  ecs_cluster_arn           = module.compute.cluster_arn
  task_definition_arns      = module.compute.task_definition_arns
  task_execution_role_arn   = module.identity.task_execution_role_arn
  task_role_arns            = { loader = module.identity.role_arns["loader"], ingestion = module.identity.role_arns["ingestion"] }
  loader_command_prefix     = var.workloads["loader"].command
  ingestion_command_prefix  = var.workloads["ingestion"].command
  app_subnet_ids            = module.network.app_subnet_ids
  worker_security_group_id  = module.network.security_group_ids["worker"]
  kms_key_arn               = module.foundation.data_kms_key_arn
  logs_kms_key_arn          = module.foundation.logs_kms_key_arn
  log_retention_days        = var.log_retention_days
  pipeline_timeout_seconds  = var.workflow.pipeline_timeout_seconds
  step_timeout_seconds      = var.workflow.step_timeout_seconds
  task_timeout_seconds      = var.workflow.task_timeout_seconds
  ingestion_timeout_seconds = var.workflow.ingestion_timeout_seconds
  max_retries               = var.workflow.max_retries
  max_loader_tasks          = var.workflow.max_loader_tasks
  queue_retention_seconds   = var.workflow.queue_retention_seconds
  dlq_retention_seconds     = var.workflow.dlq_retention_seconds
  max_receive_count         = var.workflow.max_receive_count
}

module "observability" {
  source = "../observability"

  name_prefix                = local.name_prefix
  environment                = var.environment
  region                     = local.region
  alerts_topic_arn           = module.foundation.alerts_topic_arn
  api_log_group_name         = module.compute.log_group_names["api"]
  alb_arn_suffix             = module.compute.alb_arn_suffix
  target_group_arn_suffix    = module.compute.target_group_arn_suffix
  ecs_cluster_name           = module.compute.cluster_name
  api_service_name           = module.compute.api_service_name
  queue_names                = module.workflow.queue_names
  state_machine_arns         = module.workflow.state_machine_arns
  neptune_cluster_identifier = var.neptune.enabled ? module.neptune[0].cluster_identifier : null
  neptune_enabled            = var.neptune.enabled
  neptune_max_ncu            = var.neptune.max_ncu
  emr_cluster_id             = module.emr.cluster_id
  emr_cluster_enabled        = var.emr.cluster_enabled
  api_enabled                = var.api_service_enabled
  bedrock_model_ids          = concat([var.embedding_model_id], var.llm_model_ids)
  thresholds                 = var.alarm_thresholds

  dynamodb_table_names = merge(
    module.operational_tables.table_names,
    module.serving_tables.table_names,
    {
      query_audit  = module.serving_tables.query_audit_table_name
      job_registry = module.serving_tables.job_registry_table_name
    },
  )
}
