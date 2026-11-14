# Inputs of this environment root. Owner: infra-engineer.
# Committed values live in <env>.tfvars. Account-specific or personal values are passed by
# scripts/plan.sh as TF_VAR_* from the human's shell and are never committed: expected_account_id,
# tag_course, tag_owner, image_tag (HEAD SHA), api_key_secret_arn, alb_ingress_cidrs, alert_email_addresses,
# deployer_trusted_principal_arns, bucket_name_suffix, and phase8_import (course only).

variable "aws_region" {
  description = "AWS Region of the environment."
  type        = string

  validation {
    condition     = can(regex("^[a-z]{2}(-[a-z]+)+-[0-9]$", var.aws_region))
    error_message = "aws_region must be a Region code."
  }
}

variable "expected_account_id" {
  description = "12-digit account the credentials must resolve to (TF_VAR_expected_account_id)."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id)) && var.expected_account_id != "000000000000"
    error_message = "expected_account_id must be a real 12-digit account ID."
  }
}

variable "environment" {
  description = "Environment name."
  type        = string
}

variable "tag_course" {
  description = "Required tag course (TF_VAR_tag_course; personal course identifiers are not committed)."
  type        = string

  validation {
    condition     = length(trimspace(var.tag_course)) > 0 && !strcontains(upper(var.tag_course), "CHANGE_ME")
    error_message = "tag_course must be set (TF_VAR_tag_course)."
  }
}

variable "tag_owner" {
  description = "Required tag owner (TF_VAR_tag_owner; not committed)."
  type        = string

  validation {
    condition     = length(trimspace(var.tag_owner)) > 0 && !strcontains(upper(var.tag_owner), "CHANGE_ME")
    error_message = "tag_owner must be set (TF_VAR_tag_owner)."
  }
}

variable "tag_expiration" {
  description = "Required tag expiration (YYYY-MM-DD): the date after which the environment may be cleaned up."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$", var.tag_expiration))
    error_message = "tag_expiration must be YYYY-MM-DD."
  }
}

variable "image_tag" {
  description = "Full Git SHA of the services image (scripts/plan.sh sets it to HEAD)."
  type        = string
}

variable "bucket_name_suffix" {
  description = "Globally unique bucket name suffix (TF_VAR_bucket_name_suffix)."
  type        = string
}

variable "alb_ingress_cidrs" {
  description = "Approved ALB ingress CIDRs (TF_VAR_alb_ingress_cidrs, JSON list)."
  type        = list(string)
  default     = []
}

variable "api_key_secret_arn" {
  description = "Secrets Manager ARN of the API key (TF_VAR_api_key_secret_arn). The value is never read."
  type        = string
  default     = null
}

variable "alert_email_addresses" {
  description = "Alert subscribers (TF_VAR_alert_email_addresses, JSON list)."
  type        = list(string)
  default     = []
}

variable "deployer_trusted_principal_arns" {
  description = "Principals allowed to assume the deployment role (TF_VAR_, JSON list)."
  type        = list(string)
  default     = []
}

variable "settings" {
  description = "Every other stack input (see modules/stack/variables.tf), from <env>.tfvars."
  type        = any
}

variable "phase8_import" {
  description = "Import the Phase 8 CLI-created resources (curated bucket, vector bucket, five indexes, RunLedger). Disabled by default; see README 'Phase 8 import plan'. Names via TF_VAR_phase8_import."
  type = object({
    enabled          = bool
    curated_bucket   = string
    vector_bucket    = string
    run_ledger_table = string
  })
  default = {
    enabled          = false
    curated_bucket   = ""
    vector_bucket    = ""
    run_ledger_table = ""
  }
}

# Provenance of the plan, set by scripts/plan.sh. They are plan inputs, so they are stored inside
# the saved plan file and covered by its checksum. The deploy script reads them back from
# 'terraform show -json' of the approved plan file instead of trusting side files.
variable "source_git_sha" {
  description = "Full Git commit SHA the plan was made from (TF_VAR_source_git_sha, set by plan.sh)."
  type        = string

  validation {
    condition     = can(regex("^[0-9a-f]{40}$", var.source_git_sha))
    error_message = "source_git_sha must be a full 40-character lowercase Git SHA."
  }
}

variable "source_git_dirty" {
  description = "Whether the working tree had uncommitted changes when the plan was made (the deploy script refuses true)."
  type        = bool
}
