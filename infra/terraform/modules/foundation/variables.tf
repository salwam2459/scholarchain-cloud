# Inputs of the foundation module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix, for example scholarchain-course."
  type        = string
}

variable "log_group_name_patterns" {
  description = "Log group name patterns the logs key serves (for example /scholarchain-course/*). Nothing else may use the key."
  type        = list(string)
}

variable "kms_deletion_window_days" {
  description = "KMS key deletion window (7..30). Persistent environments use 30."
  type        = number

  validation {
    condition     = var.kms_deletion_window_days >= 7 && var.kms_deletion_window_days <= 30
    error_message = "kms_deletion_window_days must be 7..30."
  }
}

variable "alert_email_addresses" {
  description = "Email subscribers of the alerts topic. Supplied per environment outside the repository (TF_VAR_), default none."
  type        = list(string)
  default     = []
}

variable "budget" {
  description = "Optional monthly cost budget that notifies the alerts topic."
  type = object({
    enabled               = bool
    limit_usd             = number
    thresholds_percent    = list(number)
    filter_by_project_tag = bool
  })

  validation {
    condition     = !var.budget.enabled || (var.budget.limit_usd > 0 && var.budget.limit_usd <= 1000)
    error_message = "budget.limit_usd must be in (0, 1000] when the budget is enabled."
  }
}

variable "project_tag_value" {
  description = "Value of the project tag, used by the budget cost filter."
  type        = string
}

variable "activate_cost_allocation_tags" {
  description = "Activate course, project, environment, owner as cost allocation tags (payer-account permission needed)."
  type        = bool
  default     = false
}

variable "s3vectors_kms_enabled" {
  description = "Grant the S3 Vectors indexing service principal kms:Decrypt on the data key (vector bucket uses aws:kms)."
  type        = bool
  default     = false
}
