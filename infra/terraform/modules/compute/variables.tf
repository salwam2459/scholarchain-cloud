# Inputs of the compute module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "repository_name" {
  description = "ECR repository (build.sbt Docker / packageName scholarchain-services, prefixed per environment)."
  type        = string
}

variable "image_tag" {
  description = "Image tag: the full 40-hex Git commit SHA the image was built from (tags are immutable)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{40}$", var.image_tag))
    error_message = "image_tag must be a full 40-character lowercase Git SHA."
  }
}

variable "image_retention_count" {
  description = "Git-SHA images kept in ECR (rollback window)."
  type        = number
  default     = 20
}

variable "force_destroy" {
  description = "Allow deleting the ECR repository with images. Cleanup mode only."
  type        = bool
}

variable "log_group_prefix" {
  description = "Log group name prefix (/<name_prefix>)."
  type        = string
}

variable "log_retention_days" {
  description = "CloudWatch Logs retention."
  type        = number
}

variable "logs_kms_key_arn" {
  description = "Logs CMK."
  type        = string
}

variable "container_insights" {
  description = "ECS Container Insights (extra CloudWatch cost)."
  type        = bool
  default     = false
}

variable "workloads" {
  description = "Task sizing, command ([\"-main\", \"<main class>\"]), and extra environment per workload (api, ingestion, loader)."
  type = map(object({
    cpu         = number
    memory      = number
    command     = list(string)
    environment = map(string)
  }))

  validation {
    condition     = alltrue([for w in values(var.workloads) : w.cpu >= 256 && w.cpu <= 4096 && w.memory >= 512 && w.memory <= 16384])
    error_message = "Task cpu must be 256..4096 and memory 512..16384 (bounded defaults)."
  }
}

variable "core_environment" {
  description = "Core configuration environment variables (SCHOLARCHAIN_*), the same for every workload. No secret values."
  type        = map(string)
}

variable "task_execution_role_arn" {
  description = "Task execution role."
  type        = string
}

variable "task_role_arns" {
  description = "Task role per workload."
  type        = map(string)
}

variable "api_key_secret_arn" {
  description = "Secrets Manager ARN injected into the api container as api_key_env_var. Value never read by Terraform."
  type        = string
  default     = null
}

variable "api_key_env_var" {
  description = "scholarchain.api.auth.key-env-var."
  type        = string
  default     = "SCHOLARCHAIN_API_KEY"
}

variable "api_container_port" {
  description = "scholarchain.api.server.port; passed to the api container as SCHOLARCHAIN_API_PORT."
  type        = number

  validation {
    condition     = var.api_container_port >= 1024 && var.api_container_port <= 65535 && floor(var.api_container_port) == var.api_container_port
    error_message = "api_container_port must be an unprivileged port 1024..65535 (the container runs as uid 10001)."
  }
}

variable "api_stop_timeout_seconds" {
  description = "ECS stopTimeout of the api container: SIGTERM to SIGKILL. Must exceed the 20 s graceful drain (scholarchain.api.runtime.shutdown.drain-seconds)."
  type        = number
  default     = 30

  validation {
    condition     = var.api_stop_timeout_seconds >= 25 && var.api_stop_timeout_seconds <= 120
    error_message = "api_stop_timeout_seconds must be 25..120 (Fargate maximum 120; the drain is 20 s)."
  }
}

variable "api_service_enabled" {
  description = "Create the ALB, target group, and api service. Needs api_key_secret_arn."
  type        = bool
}

variable "api_autoscaling" {
  description = "Bounded autoscaling of the api service."
  type = object({
    min                 = number
    max                 = number
    cpu_target_percent  = number
    requests_per_target = number
  })

  validation {
    condition     = var.api_autoscaling.min >= 1 && var.api_autoscaling.max >= var.api_autoscaling.min && var.api_autoscaling.max <= 10
    error_message = "api_autoscaling: 1 <= min <= max <= 10 (raising the ceiling is an expensive scale change)."
  }
}

variable "vpc_id" {
  description = "VPC ID."
  type        = string
}

variable "public_subnet_ids" {
  description = "Public subnets (ALB only)."
  type        = list(string)
}

variable "app_subnet_ids" {
  description = "Private app subnets (tasks)."
  type        = list(string)
}

variable "alb_security_group_id" {
  description = "ALB security group."
  type        = string
}

variable "api_security_group_id" {
  description = "API task security group."
  type        = string
}

variable "logs_bucket_name" {
  description = "Logs bucket for ALB access logs."
  type        = string
}

variable "certificate_arn" {
  description = "ACM certificate ARN for HTTPS; null = HTTP only (course)."
  type        = string
  default     = null
}

variable "tls_policy" {
  description = "ALB TLS policy for HTTPS."
  type        = string
  default     = "ELBSecurityPolicy-TLS13-1-2-2021-06"
}

variable "alb_deletion_protection" {
  description = "ALB deletion protection."
  type        = bool
}

variable "alb_idle_timeout_seconds" {
  description = "ALB idle timeout; must exceed scholarchain.api.query.sync-timeout-millis."
  type        = number
  default     = 60
}

variable "discovery_namespace" {
  description = "Private DNS namespace for Cloud Map (for example course.scholarchain.internal)."
  type        = string
}
