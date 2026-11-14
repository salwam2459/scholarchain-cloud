# Inputs of the serving-tables module. Owner: infra-engineer.
# Every value is supplied by the composing environment; nothing here names an account, Region,
# endpoint, or secret.

variable "table_prefix" {
  description = "Core storage.dynamodb-table-prefix (for example scholarchain-dev-). Deployed name = prefix + configured name."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]*$", var.table_prefix))
    error_message = "table_prefix may only contain A-Z a-z 0-9 _ . -"
  }
}

variable "table_names" {
  description = "Configured (unprefixed) names; must equal scholarchain.storage-loader.serving.tables.* of the loader and runtime configuration."
  type = object({
    researcher_metrics    = string
    collaboration_groups  = string
    metric_rankings       = string
    coauthor_edge_support = string
    serving_catalog       = string
  })
  default = {
    researcher_metrics    = "ResearcherMetrics"
    collaboration_groups  = "CollaborationGroups"
    metric_rankings       = "MetricRankings"
    coauthor_edge_support = "CoauthorEdgeSupport"
    serving_catalog       = "ServingCatalog"
  }

  validation {
    condition = alltrue([
      for n in values(var.table_names) : can(regex("^[A-Za-z0-9_.-]+$", n))
    ])
    error_message = "Every configured table name must match [A-Za-z0-9_.-]+ (ServingSettings.tables)."
  }

  validation {
    condition     = length(distinct(values(var.table_names))) == 5
    error_message = "The five configured table names must be distinct."
  }
}

variable "query_audit_table_name" {
  description = "Configured (unprefixed) QueryAudit table name; must equal scholarchain.storage-loader.query-audit.table. Deployed name = table_prefix + this name."
  type        = string
  default     = "QueryAudit"

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]+$", var.query_audit_table_name))
    error_message = "query_audit_table_name must match [A-Za-z0-9_.-]+."
  }
}

variable "job_registry_table_name" {
  description = "Configured (unprefixed) job registry table name; must equal scholarchain.storage-loader.job-registry.table. Deployed name = table_prefix + this name. It must also differ from every other configured DynamoDB table name (RunLedger, QuerySession, and so on), which this module cannot see."
  type        = string
  default     = "JobRegistry"

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]+$", var.job_registry_table_name))
    error_message = "job_registry_table_name must match [A-Za-z0-9_.-]+."
  }
}

variable "job_registry_deletion_protection_enabled" {
  description = "Deletion protection on the job registry table. Persistent environments keep true; cleanup turns it off as a reviewed human step."
  type        = bool
  default     = true
}

variable "job_registry_point_in_time_recovery_enabled" {
  description = "Point-in-time recovery on the job registry table. Default false: the items are disposable runtime state that expires by TTL (see job-registry.tf)."
  type        = bool
  default     = false
}

variable "job_registry_role_name" {
  description = "Name of the existing query-service ECS task role that gets the job registry policy. null (default) creates the policy without attaching it; Phase 12 attaches it through this input or the job_registry_policy_arn output."
  type        = string
  default     = null

  validation {
    condition     = var.job_registry_role_name == null || can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", var.job_registry_role_name))
    error_message = "job_registry_role_name must be null or an IAM role name (1-64 of A-Z a-z 0-9 + = , . @ _ -)."
  }
}

# Encryption has no input (Phase 9 human decision 8): all seven tables use the DynamoDB AWS-owned
# key, hard-wired in main.tf, query-audit.tf, and job-registry.tf. Moving any table to a
# customer-managed key needs a reviewed change to this module (table encryption plus the matching
# KMS IAM statements), not an environment input.

variable "point_in_time_recovery_enabled" {
  description = "Point-in-time recovery on the five tables (recommended by storage-engineer for audit data)."
  type        = bool
  default     = true
}

variable "deletion_protection_enabled" {
  description = "Deletion protection on the five tables. Persistent environments keep true; cleanup turns it off as a reviewed human step."
  type        = bool
  default     = true
}

variable "loader_role_name" {
  description = "Name of the existing serving-row loader IAM role. Gets PutItem and GetItem on the five tables."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", var.loader_role_name))
    error_message = "loader_role_name must be an IAM role name (1-64 of A-Z a-z 0-9 + = , . @ _ -)."
  }
}

variable "runtime_role_name" {
  description = "Name of the existing runtime (read) IAM role. Gets only GetItem and Query on the five tables."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9+=,.@_-]{1,64}$", var.runtime_role_name))
    error_message = "runtime_role_name must be an IAM role name (1-64 of A-Z a-z 0-9 + = , . @ _ -)."
  }
}

variable "policy_name_prefix" {
  description = "Prefix of the four IAM policy names this module creates (for example scholarchain-dev-)."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9+=,.@_-]{1,96}$", var.policy_name_prefix))
    error_message = "policy_name_prefix must be 1-96 of A-Z a-z 0-9 + = , . @ _ -"
  }
}

variable "tags" {
  description = "Required tags: course, project, environment, owner, expiration (YYYY-MM-DD). Extra keys are allowed."
  type        = map(string)

  validation {
    condition = alltrue([
      for k in ["course", "project", "environment", "owner", "expiration"] :
      length(trimspace(lookup(var.tags, k, ""))) > 0
    ])
    error_message = "tags must set non-empty course, project, environment, owner, and expiration."
  }

  validation {
    condition     = can(regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$", lookup(var.tags, "expiration", "")))
    error_message = "tags.expiration must be YYYY-MM-DD."
  }
}
