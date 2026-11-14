# Inputs of the vectors module. Owner: infra-engineer.

variable "vector_bucket_name" {
  description = "Core storage.vector-bucket."
  type        = string
}

variable "index_names" {
  description = "Physical index names keyed by the five logical names (core storage.vector-indexes)."
  type        = map(string)

  validation {
    condition = toset(keys(var.index_names)) == toset([
      "researcher-profile-v1", "collaboration-community-v1", "paper-abstract-v1", "collaboration-path-v1", "topic-institution-summary-v1",
    ])
    error_message = "index_names must have exactly the five logical keys of core storage.vector-indexes."
  }

  validation {
    condition     = length(distinct(values(var.index_names))) == 5 && alltrue([for n in values(var.index_names) : can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", n))])
    error_message = "Physical index names must be distinct and 3-63 of a-z 0-9 . - (core requires distinct values)."
  }
}

variable "index_spec" {
  description = "Shared index specification; must equal vector-index-spec of the storage-loader configuration."
  type = object({
    dimension           = number
    distance_metric     = string
    data_type           = string
    non_filterable_keys = list(string)
  })

  validation {
    condition     = var.index_spec.dimension >= 1 && var.index_spec.dimension <= 4096 && contains(["cosine", "euclidean"], var.index_spec.distance_metric) && var.index_spec.data_type == "float32"
    error_message = "index_spec: dimension 1..4096 (s3vectors min/max-dimension), metric cosine or euclidean, data_type float32."
  }

  validation {
    condition     = length(var.index_spec.non_filterable_keys) <= 10
    error_message = "At most 10 non-filterable keys (s3vectors.max-non-filterable-keys)."
  }
}

variable "sse_type" {
  description = "AES256 or aws:kms. The Phase 8 bucket uses AES256."
  type        = string

  validation {
    condition     = contains(["AES256", "aws:kms"], var.sse_type)
    error_message = "sse_type must be AES256 or aws:kms."
  }
}

variable "kms_key_arn" {
  description = "Data CMK ARN, required when sse_type = aws:kms."
  type        = string
  default     = null
}

variable "force_destroy" {
  description = "Allow Terraform to delete the vector bucket with indexes and vectors. Cleanup mode only."
  type        = bool
}

variable "bucket_policy_enabled" {
  description = "Attach the restrictive vector bucket policy. UNVERIFIED that s3vectors bucket policies accept aws:PrincipalArn conditions; keep off until verified."
  type        = bool
  default     = false
}

variable "writer_role_arns" {
  description = "Roles allowed to PutVectors (the bucket policy denies others)."
  type        = list(string)
  default     = []
}

variable "admin_principal_arns" {
  description = "Principals allowed to change the bucket structure (the deployment role)."
  type        = list(string)
  default     = []
}

variable "policy_name_prefix" {
  description = "Prefix of the IAM policy names."
  type        = string
}

variable "prevent_destroy" {
  description = "Use the prevent_destroy resource blocks (persistent environments). Fixed per environment."
  type        = bool
  default     = false
}
