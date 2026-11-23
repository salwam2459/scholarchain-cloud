# Inputs of the emr module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "release_label" {
  description = "EMR release label (emr-7.x.y); must equal EMR_RELEASE_LABEL of the run configuration."
  type        = string

  validation {
    condition     = can(regex("^emr-7\\.[0-9]+\\.[0-9]+$", var.release_label))
    error_message = "release_label must be an EMR 7.x label (Spark 3.5 on Scala 2.12, Java 17)."
  }
}

variable "vpc_id" {
  description = "VPC ID."
  type        = string
}

variable "subnet_ids" {
  description = "Private app subnets; the cluster uses the first."
  type        = list(string)
}

variable "endpoints_security_group_id" {
  description = "Interface endpoint security group (EMR nodes get HTTPS ingress to it)."
  type        = string
}

variable "bucket_names" {
  description = "Data lake bucket names (raw, curated, artifacts, logs)."
  type = object({
    raw       = string
    curated   = string
    artifacts = string
    logs      = string
  })
}

variable "input_prefixes" {
  description = "Key prefixes of the raw bucket the cluster may read (RAW_S3_URI of the run configurations must be under one)."
  type        = list(string)
}

variable "output_prefixes" {
  description = "Key prefixes of the curated bucket the cluster may write (OUTPUT_S3_URI must be under one)."
  type        = list(string)
}

variable "kms_key_arn" {
  description = "Data CMK."
  type        = string
}

variable "instance_type" {
  description = "Instance type of every group (EMR_ALLOWED_INSTANCE_TYPES must contain it)."
  type        = string
}

variable "core_count" {
  description = "On-demand core nodes (1..2)."
  type        = number

  validation {
    condition     = var.core_count >= 1 && var.core_count <= 2
    error_message = "core_count must be 1..2."
  }
}

variable "max_capacity_units" {
  description = "Managed scaling maximum in instances of the core and task groups; the primary node is NOT counted, so the cluster can reach 1 + max_capacity_units instances. scripts/run-bounded-pipeline.sh refuses 1 + this above EMR_MAX_INSTANCES (at most CEIL_INSTANCES = 4)."
  type        = number

  validation {
    condition     = var.max_capacity_units >= 2 && var.max_capacity_units <= 4
    error_message = "max_capacity_units must be 2..4 core and task units (the primary is not counted; the bounded-pipeline runner accepts at most 3, i.e. 4 instances)."
  }
}

variable "spot_task_enabled" {
  description = "Add a Spot task group (long-running cluster) and let managed scaling use Spot above the on-demand primary and core."
  type        = bool
  default     = false
}

variable "spot_service_linked_role_arn" {
  description = "AWSServiceRoleForEC2Spot ARN (identity module), or null. Used only as a dependency: the Spot task group is created after it."
  type        = string
  default     = null
}

variable "spot_max_price_usd" {
  description = "Maximum Spot price per instance-hour for the task group."
  type        = number
  default     = 0.2
}

variable "ebs_size_gb" {
  description = "gp3 volume per node (GiB)."
  type        = number
  default     = 64
}

variable "idle_timeout_seconds" {
  description = "Idle auto-termination (<= EMR_EXPECTED_IDLE_TIMEOUT_SECONDS; ceiling 7200)."
  type        = number

  validation {
    condition     = var.idle_timeout_seconds >= 60 && var.idle_timeout_seconds <= 7200
    error_message = "idle_timeout_seconds must be 60..7200."
  }
}

variable "max_lifetime_minutes" {
  description = "Bootstrap halt: the primary node shuts down (terminating the cluster) after this many minutes."
  type        = number

  validation {
    condition     = var.max_lifetime_minutes >= 30 && var.max_lifetime_minutes <= 360
    error_message = "max_lifetime_minutes must be 30..360."
  }
}

variable "spark_max_executors" {
  description = "spark.dynamicAllocation.maxExecutors cluster default (ceiling 16, CEIL_SPARK_MAX_EXECUTORS)."
  type        = number

  validation {
    condition     = var.spark_max_executors >= 1 && var.spark_max_executors <= 16
    error_message = "spark_max_executors must be 1..16."
  }
}

variable "cluster_enabled" {
  description = "Create the long-running (idle auto-terminating) cluster for scripts/run-bounded-pipeline.sh. Expensive scale change: human approval."
  type        = bool
  default     = false
}

variable "cluster_name" {
  description = "Long-running cluster name (EMR_CLUSTER_NAME of the run configuration)."
  type        = string
}

variable "permissions_boundary_arn" {
  description = "Workload permissions boundary (modules/identity) attached to every role of this module."
  type        = string
}
