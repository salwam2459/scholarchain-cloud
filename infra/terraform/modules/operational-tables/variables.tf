# Inputs of the operational-tables module. Owner: infra-engineer.

variable "table_prefix" {
  description = "Core storage.dynamodb-table-prefix."
  type        = string

  validation {
    condition     = can(regex("^[A-Za-z0-9_.-]*$", var.table_prefix))
    error_message = "table_prefix may only contain A-Z a-z 0-9 _ . -"
  }
}

variable "table_names" {
  description = "Unprefixed names; must equal scholarchain.storage-loader.dynamodb.tables.* (defaults from embedding-ingestion-example.conf)."
  type = object({
    run_ledger        = string
    entity_link_cache = string
    query_session     = string
    evidence_bundle   = string
    artifact_registry = string
  })
  default = {
    run_ledger        = "RunLedger"
    entity_link_cache = "EntityLinkCache"
    query_session     = "QuerySession"
    evidence_bundle   = "EvidenceBundle"
    artifact_registry = "ArtifactRegistry"
  }

  validation {
    condition     = length(distinct(values(var.table_names))) == 5 && alltrue([for n in values(var.table_names) : can(regex("^[A-Za-z0-9_.-]+$", n))])
    error_message = "The five table names must be distinct and match [A-Za-z0-9_.-]+ (StorageLoaderSettings: table names must be distinct)."
  }
}

variable "deletion_protection_enabled" {
  description = "Deletion protection on all five tables. false only in cleanup mode."
  type        = bool
}

variable "point_in_time_recovery_enabled" {
  description = "PITR on RunLedger, EntityLinkCache, EvidenceBundle, ArtifactRegistry."
  type        = bool
  default     = true
}

variable "query_session_point_in_time_recovery_enabled" {
  description = "PITR on QuerySession (disposable session state that expires by TTL). Default off."
  type        = bool
  default     = false
}

variable "policy_name_prefix" {
  description = "Prefix of the IAM policy names."
  type        = string
}
