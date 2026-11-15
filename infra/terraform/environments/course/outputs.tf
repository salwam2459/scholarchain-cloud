# Outputs of this environment root. No secret values. scripts/deploy.sh and smoke-test.sh read
# these with 'terraform output -json'.

output "stack" {
  description = "Every stack output (names, ARNs, endpoints, core configuration, run configuration values)."
  value = {
    name_prefix              = module.stack.name_prefix
    core_environment         = module.stack.core_environment
    bucket_names             = module.stack.bucket_names
    vector_bucket_name       = module.stack.vector_bucket_name
    vector_index_names       = module.stack.vector_index_names
    dynamodb_tables          = module.stack.dynamodb_tables
    neptune_endpoint         = module.stack.neptune_endpoint
    neptune_load_role_arn    = module.stack.neptune_load_role_arn
    ecr_repository_url       = module.stack.ecr_repository_url
    image                    = module.stack.image
    ecs_cluster_name         = module.stack.ecs_cluster_name
    api_service_name         = module.stack.api_service_name
    api_url                  = module.stack.api_url
    api_key_secret_arn       = module.stack.api_key_secret_arn
    serving                  = module.stack.serving
    task_definition_families = module.stack.task_definition_families
    task_definition_arns     = module.stack.task_definition_arns
    state_machine_arns       = module.stack.state_machine_arns
    pipeline_events_queue    = module.stack.pipeline_events_queue_url
    task_role_arns           = module.stack.task_role_arns
    deployer_role_arn        = module.stack.deployer_role_arn
    dashboard_name           = module.stack.dashboard_name
    alerts_topic_arn         = module.stack.alerts_topic_arn
    run_configuration_values = module.stack.run_configuration_values
  }
}

output "deployment_source" {
  description = "Commit, tree state, and image tag the applied plan was made from."
  value = {
    git_sha   = var.source_git_sha
    dirty     = var.source_git_dirty
    image_tag = var.image_tag
  }
}
