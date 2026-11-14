# Inputs of the neptune module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "engine_version" {
  description = "Neptune engine version (for example 1.4.x.y). Required; verify with a read-only 'aws neptune describe-db-engine-versions' before the plan. The parameter group family is derived (neptune<major>.<minor>)."
  type        = string

  validation {
    condition     = can(regex("^1\\.[0-9]+\\.[0-9]+\\.[0-9]+$", var.engine_version))
    error_message = "engine_version must look like 1.N.N.N (a verified Neptune engine version)."
  }
}

variable "subnet_ids" {
  description = "Data-tier subnets (no internet route)."
  type        = list(string)
}

variable "security_group_id" {
  description = "Neptune security group."
  type        = string
}

variable "port" {
  description = "Neptune port."
  type        = number
  default     = 8182
}

variable "kms_key_arn" {
  description = "Data CMK for storage encryption and staged-object decryption."
  type        = string
}

variable "min_ncu" {
  description = "Serverless v2 minimum NCU."
  type        = number

  validation {
    condition     = var.min_ncu >= 1 && var.min_ncu <= 16
    error_message = "min_ncu must be 1..16."
  }
}

variable "max_ncu" {
  description = "Serverless v2 maximum NCU (cost bound)."
  type        = number

  validation {
    condition     = var.max_ncu >= 1 && var.max_ncu <= 32
    error_message = "max_ncu must be 1..32 (raising it beyond 32 is an expensive scale change for the human)."
  }
}

variable "reader_count" {
  description = "Serverless reader instances in addition to the writer (0..2)."
  type        = number
  default     = 0

  validation {
    condition     = var.reader_count >= 0 && var.reader_count <= 2
    error_message = "reader_count must be 0..2."
  }
}

variable "query_timeout_ms" {
  description = "neptune_query_timeout (server-side bound on every query)."
  type        = number
  default     = 30000
}

variable "backup_retention_days" {
  description = "Automated backup retention (1..35)."
  type        = number
}

variable "deletion_protection" {
  description = "Neptune deletion protection. false only in cleanup mode."
  type        = bool
}

variable "skip_final_snapshot" {
  description = "Skip the final snapshot on delete. true only in cleanup mode."
  type        = bool
}

variable "apply_immediately" {
  description = "Apply modifications immediately instead of in the maintenance window."
  type        = bool
  default     = false
}

variable "curated_bucket_name" {
  description = "Curated bucket (core storage.curated-bucket)."
  type        = string
}

variable "root_prefix" {
  description = "scholarchain.storage-loader.s3.root-prefix."
  type        = string
}

variable "policy_name_prefix" {
  description = "Prefix of the IAM policy names."
  type        = string
}

variable "logs_kms_key_arn" {
  description = "Logs CMK for the audit log group."
  type        = string
}

variable "log_retention_days" {
  description = "Audit log retention."
  type        = number
}

variable "permissions_boundary_arn" {
  description = "Workload permissions boundary (modules/identity) attached to every role of this module."
  type        = string
}
