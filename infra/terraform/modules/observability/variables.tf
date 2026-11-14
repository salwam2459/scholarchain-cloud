# Inputs of the observability module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "environment" {
  description = "Environment name (custom metric namespace ScholarChain/<environment>)."
  type        = string
}

variable "region" {
  description = "Region shown on dashboard widgets."
  type        = string
}

variable "alerts_topic_arn" {
  description = "Alerts SNS topic."
  type        = string
}

variable "api_log_group_name" {
  description = "API log group name."
  type        = string
}

variable "alb_arn_suffix" {
  description = "ALB ARN suffix, or null when the api service is disabled."
  type        = string
  default     = null
}

variable "target_group_arn_suffix" {
  description = "Target group ARN suffix, or null."
  type        = string
  default     = null
}

variable "ecs_cluster_name" {
  description = "ECS cluster name."
  type        = string
}

variable "api_service_name" {
  description = "API service name, or null."
  type        = string
  default     = null
}

variable "queue_names" {
  description = "Pipeline events queue names (events, dlq)."
  type        = map(string)
}

variable "state_machine_arns" {
  description = "State machine ARNs by key."
  type        = map(string)
}

variable "neptune_cluster_identifier" {
  description = "Neptune cluster identifier, or null when Neptune is disabled."
  type        = string
  default     = null
}

variable "neptune_enabled" {
  description = "Whether the Neptune cluster exists; known at plan time."
  type        = bool
}

variable "neptune_max_ncu" {
  description = "Configured Neptune maximum NCU (alarm when reached)."
  type        = number
}

variable "dynamodb_table_names" {
  description = "Every ScholarChain DynamoDB table, keyed by a static logical name."
  type        = map(string)
}

variable "bedrock_model_ids" {
  description = "Bedrock model IDs to watch (embedding and LLM)."
  type        = list(string)
}

variable "emr_cluster_id" {
  description = "Long-running EMR cluster ID, or null."
  type        = string
  default     = null
}

variable "thresholds" {
  description = "Alarm thresholds (configured, never hardcoded)."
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

variable "api_enabled" {
  description = "Whether the api service (and ALB) exists; known at plan time."
  type        = bool
}

variable "emr_cluster_enabled" {
  description = "Whether the long-running EMR cluster exists; known at plan time."
  type        = bool
}
