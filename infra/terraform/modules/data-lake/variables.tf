# Inputs of the data-lake module. Owner: infra-engineer.

variable "bucket_names" {
  description = "Globally unique bucket names: raw (core storage.raw-bucket), curated (core storage.curated-bucket), artifacts, logs."
  type = object({
    raw       = string
    curated   = string
    artifacts = string
    logs      = string
  })

  validation {
    condition     = length(distinct(values(var.bucket_names))) == 4
    error_message = "The four bucket names must be distinct."
  }
}

variable "root_prefix" {
  description = "scholarchain.storage-loader.s3.root-prefix (for example scholarchain/dev); no leading or trailing '/'."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$", var.root_prefix))
    error_message = "root_prefix must be '/'-separated segments of [A-Za-z0-9._-]."
  }
}

variable "kms_key_arn" {
  description = "Data CMK ARN for raw, curated, artifacts."
  type        = string
}

variable "versioning" {
  description = "Versioning per bucket key (raw, curated, artifacts, logs). true = Enabled, false = Suspended."
  type        = map(bool)
}

variable "force_destroy" {
  description = "Allow Terraform to delete non-empty buckets. true only in cleanup mode of an ephemeral environment."
  type        = bool
}

variable "noncurrent_version_days" {
  description = "Days before noncurrent object versions expire."
  type        = number

  validation {
    condition     = var.noncurrent_version_days >= 1 && var.noncurrent_version_days <= 365
    error_message = "noncurrent_version_days must be 1..365."
  }
}

variable "abort_multipart_days" {
  description = "Days before incomplete multipart uploads are aborted."
  type        = number
  default     = 7
}

variable "log_retention_days" {
  description = "Days before objects in the logs bucket and under <root>/logs/ expire."
  type        = number

  validation {
    condition     = var.log_retention_days >= 1 && var.log_retention_days <= 3650
    error_message = "log_retention_days must be 1..3650."
  }
}
