# Outputs of the stack. No secret value is output (the API key is referenced only by ARN inside
# the task definition and never appears here).

output "name_prefix" {
  description = "Resource name prefix."
  value       = local.name_prefix
}

output "core_environment" {
  description = "Core configuration (SCHOLARCHAIN_* variables) every task receives."
  value       = local.core_environment
}

output "bucket_names" {
  description = "Data lake buckets."
  value       = module.data_lake.bucket_names
}

output "vector_bucket_name" {
  description = "Vector bucket."
  value       = module.vectors.vector_bucket_name
}

output "vector_index_names" {
  description = "Vector indexes by logical name."
  value       = module.vectors.index_names
}

output "dynamodb_tables" {
  description = "Every DynamoDB table by logical name."
  value = merge(
    module.operational_tables.table_names,
    module.serving_tables.table_names,
    { query_audit = module.serving_tables.query_audit_table_name, job_registry = module.serving_tables.job_registry_table_name },
  )
}

output "neptune_endpoint" {
  description = "Core storage.neptune-endpoint."
  value       = var.neptune.enabled ? module.neptune[0].endpoint : null
}

output "neptune_load_role_arn" {
  description = "scholarchain.storage-loader.neptune.load-role-arn."
  value       = var.neptune.enabled ? module.neptune[0].bulk_load_role_arn : null
}

output "ecr_repository_url" {
  description = "ECR repository for scripts/package.sh."
  value       = module.compute.ecr_repository_url
}

output "image" {
  description = "Image the task definitions reference."
  value       = module.compute.image
}

output "ecs_cluster_name" {
  description = "ECS cluster."
  value       = module.compute.cluster_name
}

output "api_service_name" {
  description = "API service, or null."
  value       = module.compute.api_service_name
}

output "api_url" {
  description = "API base URL, or null."
  value       = module.compute.api_url
}

output "api_key_secret_arn" {
  description = "ARN (a reference, not the value) of the API key secret; scripts/smoke-test.sh reads the value at run time without printing it. Null when unset."
  value       = var.api_key_secret_arn
}

output "serving" {
  description = "Graph window and served run the workloads are configured with."
  value = {
    graph_window = var.graph_window
    run_id       = var.serving.run_id
    snapshot     = var.serving.snapshot
  }
}

output "task_definition_families" {
  description = "Task definition families by workload."
  value       = module.compute.task_definition_families
}

output "task_definition_arns" {
  description = "Task definition ARNs by workload."
  value       = module.compute.task_definition_arns
}

output "state_machine_arns" {
  description = "Step Functions state machines."
  value       = module.workflow.state_machine_arns
}

output "pipeline_events_queue_url" {
  description = "Workflow events queue."
  value       = module.workflow.events_queue_url
}

output "task_role_arns" {
  description = "Task roles by workload."
  value       = module.identity.role_arns
}

output "deployer_role_arn" {
  description = "Deployment role, or null."
  value       = module.identity.deployer_role_arn
}

output "dashboard_name" {
  description = "CloudWatch dashboard."
  value       = module.observability.dashboard_name
}

output "alerts_topic_arn" {
  description = "Alerts topic."
  value       = module.foundation.alerts_topic_arn
}

# Values a run configuration (infra/runs/*.example.conf) must agree with.
output "run_configuration_values" {
  description = "Keys of infra/runs/hadoop-smoke and spark-collaboration configurations that must equal Terraform."
  value = {
    EMR_CLUSTER_NAME                  = "${local.name_prefix}-emr"
    EMR_CLUSTER_ID                    = module.emr.cluster_id
    EMR_RELEASE_LABEL                 = var.emr.release_label
    EMR_MAX_INSTANCES                 = var.emr.max_capacity_units
    EMR_ALLOWED_INSTANCE_TYPES        = var.emr.instance_type
    EMR_EXPECTED_IDLE_TIMEOUT_SECONDS = var.emr.idle_timeout_seconds
    RAW_S3_URI                        = "s3://${module.data_lake.bucket_names["raw"]}/${local.root}/raw"
    ARTIFACTS_S3_URI                  = "s3://${module.data_lake.bucket_names["artifacts"]}/jobs"
    OUTPUT_S3_URI_HADOOP              = "s3://${module.data_lake.bucket_names["curated"]}/${local.root}/curated"
    OUTPUT_S3_URI_SPARK               = "s3://${module.data_lake.bucket_names["curated"]}/${local.root}/graph"
  }
}
