# Inputs of the workflow module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "run_job_flow_parameters" {
  description = "RunJobFlow parameters from modules/emr."
  type        = any
}

variable "cluster_tags" {
  description = "Tags set on transient clusters (RunJobFlow does not inherit provider default tags)."
  type        = map(string)
}

variable "emr_service_role_arn" {
  description = "EMR service role."
  type        = string
}

variable "emr_instance_role_arn" {
  description = "EMR instance role."
  type        = string
}

variable "ecs_cluster_arn" {
  description = "ECS cluster ARN."
  type        = string
}

variable "task_definition_arns" {
  description = "Task definition ARNs by workload (ingestion and loader are used)."
  type        = map(string)
}

variable "task_execution_role_arn" {
  description = "Task execution role."
  type        = string
}

variable "task_role_arns" {
  description = "Task roles passed to RunTask."
  type        = map(string)
}

variable "app_subnet_ids" {
  description = "Private app subnets for tasks."
  type        = list(string)
}

variable "worker_security_group_id" {
  description = "Worker security group."
  type        = string
}

variable "kms_key_arn" {
  description = "Data CMK (SQS)."
  type        = string
}

variable "logs_kms_key_arn" {
  description = "Logs CMK."
  type        = string
}

variable "log_retention_days" {
  description = "Log retention."
  type        = number
}

variable "pipeline_timeout_seconds" {
  description = "Whole bounded-pipeline execution timeout (ceiling 8 h). Must be >= create (1800) + 2 x step + worst-case terminate (2 x 1200 + 30 = 2430) + max_loader_tasks x task (checked by a precondition)."
  type        = number

  validation {
    condition     = var.pipeline_timeout_seconds >= 600 && var.pipeline_timeout_seconds <= 28800
    error_message = "pipeline_timeout_seconds must be 600..28800."
  }
}

variable "step_timeout_seconds" {
  description = "One EMR step timeout (ceiling 150 min, the CEIL_STEP_MINUTES of run-bounded-pipeline.sh)."
  type        = number

  validation {
    condition     = var.step_timeout_seconds >= 300 && var.step_timeout_seconds <= 9000
    error_message = "step_timeout_seconds must be 300..9000."
  }
}

variable "task_timeout_seconds" {
  description = "One ECS task timeout (loader or smoke)."
  type        = number

  validation {
    condition     = var.task_timeout_seconds >= 60 && var.task_timeout_seconds <= 14400
    error_message = "task_timeout_seconds must be 60..14400."
  }
}

variable "ingestion_timeout_seconds" {
  description = "Embedding-ingestion execution timeout (Phase 8 MAX_WALL_MINUTES 240 = 14400)."
  type        = number

  validation {
    condition     = var.ingestion_timeout_seconds >= 600 && var.ingestion_timeout_seconds <= 14400
    error_message = "ingestion_timeout_seconds must be 600..14400."
  }
}

variable "max_retries" {
  description = "Bounded retries (terminate-cluster retries and EventBridge delivery attempts)."
  type        = number

  validation {
    condition     = var.max_retries >= 0 && var.max_retries <= 5
    error_message = "max_retries must be 0..5."
  }
}

variable "queue_retention_seconds" {
  description = "Pipeline events queue retention."
  type        = number

  validation {
    condition     = var.queue_retention_seconds >= 60 && var.queue_retention_seconds <= 1209600
    error_message = "queue_retention_seconds must be 60..1209600."
  }
}

variable "dlq_retention_seconds" {
  description = "DLQ retention (>= queue retention)."
  type        = number

  validation {
    condition     = var.dlq_retention_seconds >= 60 && var.dlq_retention_seconds <= 1209600
    error_message = "dlq_retention_seconds must be 60..1209600."
  }
}

variable "max_receive_count" {
  description = "Receives before a message moves to the DLQ."
  type        = number

  validation {
    condition     = var.max_receive_count >= 1 && var.max_receive_count <= 10
    error_message = "max_receive_count must be 1..10."
  }
}

variable "permissions_boundary_arn" {
  description = "Workload permissions boundary (modules/identity) attached to every role of this module."
  type        = string
}

variable "max_loader_tasks" {
  description = "Most loader commands one execution may run (the CountLoaders state refuses more); part of the timeout arithmetic."
  type        = number

  validation {
    condition     = var.max_loader_tasks >= 0 && var.max_loader_tasks <= 10
    error_message = "max_loader_tasks must be 0..10."
  }
}

variable "loader_command_prefix" {
  description = "The loader task's fixed command prefix [\"-main\", \"<LoaderMain class>\"] (the task definition's command); Step Functions appends the target, --manifest, and --run-id."
  type        = list(string)

  validation {
    condition     = length(var.loader_command_prefix) == 2 && alltrue([for a in var.loader_command_prefix : can(regex("^[A-Za-z0-9._-]+$", a))])
    error_message = "loader_command_prefix must be two tokens of [A-Za-z0-9._-] (they are quoted into a States.Array intrinsic)."
  }
}

variable "ingestion_command_prefix" {
  description = "The ingestion task's fixed command prefix [\"-main\", \"<EmbeddingIngestionMain class>\"]; Step Functions appends ingest --execute --run-dir <dir>, or smoke --execute."
  type        = list(string)

  validation {
    condition     = length(var.ingestion_command_prefix) == 2 && alltrue([for a in var.ingestion_command_prefix : can(regex("^[A-Za-z0-9._-]+$", a))])
    error_message = "ingestion_command_prefix must be two tokens of [A-Za-z0-9._-] (they are quoted into a States.Array intrinsic)."
  }
}
