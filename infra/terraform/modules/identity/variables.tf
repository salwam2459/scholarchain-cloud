# Inputs of the identity module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix (role names: <prefix>-<workload>-task, at most 64 characters)."
  type        = string

  validation {
    condition     = length(var.name_prefix) <= 40
    error_message = "name_prefix must be at most 40 characters so role names stay within 64."
  }
}

variable "curated_bucket_name" {
  description = "Curated bucket (core storage.curated-bucket)."
  type        = string
}

variable "root_prefix" {
  description = "scholarchain.storage-loader.s3.root-prefix."
  type        = string
}

variable "kms_key_arn" {
  description = "Data CMK."
  type        = string
}

variable "ecr_repository_arn" {
  description = "Services image repository ARN."
  type        = string
}

variable "log_group_arns" {
  description = "Task log group ARNs."
  type        = list(string)
}

variable "api_key_secret_arn" {
  description = "Secrets Manager ARN of the API key (SCHOLARCHAIN_API_KEY). Referenced only; the value is never read by Terraform."
  type        = string
  default     = null
}

variable "api_key_secret_kms_key_arn" {
  description = "Customer-managed KMS key of that secret, or null for the AWS-managed secretsmanager key."
  type        = string
  default     = null
}

variable "runtime_bedrock_resource_arns" {
  description = "Bedrock model or inference-profile ARNs the API may invoke (query embedding and answer synthesis)."
  type        = list(string)
  default     = []
}

variable "embedding_bedrock_resource_arns" {
  description = "Bedrock model ARNs the embedding ingestion may invoke."
  type        = list(string)
  default     = []
}

variable "api_policy_arns" {
  description = "Managed policies attached to the api task role, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "loader_policy_arns" {
  description = "Managed policies attached to the loader task role, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "ingestion_policy_arns" {
  description = "Managed policies attached to the ingestion task role, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "deployer_trusted_principal_arns" {
  description = "Principals that may assume the deployment role. Empty = no deployment role (the human deploys with their own profile)."
  type        = list(string)
  default     = []
}

variable "deployer_require_mfa" {
  description = "Require MFA on the deployment role trust."
  type        = bool
  default     = true
}

variable "ec2_spot_service_linked_role_enabled" {
  description = "Create the account-wide EC2 Spot service-linked role AWSServiceRoleForEC2Spot (spot.amazonaws.com), which EMR needs to provision a Spot task group. The stack passes emr.spot_task_enabled."
  type        = bool
  default     = false
}
