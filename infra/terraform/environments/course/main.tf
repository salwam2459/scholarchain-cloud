# Course environment (ephemeral). Owner: infra-engineer.
# Cost posture: no NAT between bounded run windows (nat_mode = "single" is currently on for the
# Phase 15 EMR run window; see course.tfvars), no Neptune by default, no interface endpoints,
# transient EMR through Step Functions (no long-running cluster), api service off by default for
# cost (it is usable since Phase 13; see course.tfvars), budget on.
# Cleanup mode is an explicit, reviewed tfvars change (settings.cleanup_mode = true) followed by a
# human-approved plan; see infra/terraform/README.md "Cleanup mode".

locals {
  s = var.settings

  required_tags = {
    course      = var.tag_course
    project     = "scholarchain"
    environment = var.environment
    owner       = var.tag_owner
    expiration  = var.tag_expiration
  }

  phase8_overrides = var.phase8_import.enabled ? { curated = var.phase8_import.curated_bucket } : {}

  # Physical index names (core storage.vector-indexes); Phase 8 used the logical names.
  vector_index_names = lookup(local.s, "vector_index_names", {
    "researcher-profile-v1"        = "researcher-profile-v1"
    "collaboration-community-v1"   = "collaboration-community-v1"
    "paper-abstract-v1"            = "paper-abstract-v1"
    "collaboration-path-v1"        = "collaboration-path-v1"
    "topic-institution-summary-v1" = "topic-institution-summary-v1"
  })
}

module "stack" {
  source = "../../modules/stack"

  providers = {
    aws          = aws
    aws.untagged = aws.untagged
  }

  environment      = var.environment
  environment_kind = local.s.environment_kind
  cleanup_mode     = lookup(local.s, "cleanup_mode", false)
  required_tags    = local.required_tags

  bucket_name_suffix          = var.bucket_name_suffix
  bucket_name_overrides       = merge(lookup(local.s, "bucket_name_overrides", {}), local.phase8_overrides)
  vector_bucket_name_override = var.phase8_import.enabled ? var.phase8_import.vector_bucket : lookup(local.s, "vector_bucket_name_override", null)
  s3_root_prefix              = local.s.s3_root_prefix
  s3_versioning               = local.s.s3_versioning
  s3_noncurrent_version_days  = local.s.s3_noncurrent_version_days
  s3_log_retention_days       = local.s.s3_log_retention_days
  dynamodb_table_prefix       = local.s.dynamodb_table_prefix
  vector_sse_type             = local.s.vector_sse_type
  vector_index_names          = local.vector_index_names

  kms_deletion_window_days        = local.s.kms_deletion_window_days
  alert_email_addresses           = var.alert_email_addresses
  budget                          = local.s.budget
  activate_cost_allocation_tags   = lookup(local.s, "activate_cost_allocation_tags", false)
  deployer_trusted_principal_arns = var.deployer_trusted_principal_arns

  vpc_cidr                    = local.s.vpc_cidr
  az_count                    = local.s.az_count
  nat_mode                    = local.s.nat_mode
  interface_endpoint_services = lookup(local.s, "interface_endpoint_services", [])
  alb_ingress_cidrs           = var.alb_ingress_cidrs
  vpc_flow_logs_enabled       = lookup(local.s, "vpc_flow_logs_enabled", true)

  image_tag                  = var.image_tag
  workloads                  = local.s.workloads
  config_file_path           = lookup(local.s, "config_file_path", "/opt/docker/conf/scholarchain.conf")
  graph_window               = local.s.graph_window
  serving                    = lookup(local.s, "serving", {})
  api_service_enabled        = local.s.api_service_enabled
  api_container_port         = local.s.api_container_port
  api_autoscaling            = local.s.api_autoscaling
  api_key_secret_arn         = var.api_key_secret_arn
  api_key_secret_kms_key_arn = lookup(local.s, "api_key_secret_kms_key_arn", null)
  certificate_arn            = lookup(local.s, "certificate_arn", null)
  container_insights         = lookup(local.s, "container_insights", false)
  embedding_model_id         = local.s.embedding_model_id
  llm_model_ids              = lookup(local.s, "llm_model_ids", [])
  log_retention_days         = local.s.log_retention_days

  neptune          = local.s.neptune
  emr              = local.s.emr
  workflow         = local.s.workflow
  alarm_thresholds = local.s.alarm_thresholds
}

# The Phase 8 RunLedger keeps its name only when the table prefix still produces it.
check "phase8_run_ledger_name" {
  assert {
    condition     = !var.phase8_import.enabled || var.phase8_import.run_ledger_table == module.stack.dynamodb_tables["run_ledger"]
    error_message = "phase8_import.run_ledger_table must equal settings.dynamodb_table_prefix + RunLedger, or the import would target a different table."
  }
}
