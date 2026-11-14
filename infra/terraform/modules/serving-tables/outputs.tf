# Outputs of the serving-tables module. Owner: infra-engineer. No secret value is output.

output "table_names" {
  description = "Deployed names of the five serving tables, keyed by logical name."
  value       = { for k, t in aws_dynamodb_table.serving : k => t.name }
}

output "table_arns" {
  description = "ARNs of the five serving tables, keyed by logical name."
  value       = { for k, t in aws_dynamodb_table.serving : k => t.arn }
}

output "loader_policy_arn" {
  description = "ARN of the loader policy (GetItem, PutItem)."
  value       = aws_iam_policy.loader.arn
}

output "runtime_policy_arn" {
  description = "ARN of the runtime read policy (GetItem, Query)."
  value       = aws_iam_policy.runtime.arn
}

output "query_audit_table_name" {
  description = "Deployed name of the QueryAudit table."
  value       = aws_dynamodb_table.query_audit.name
}

output "query_audit_table_arn" {
  description = "ARN of the QueryAudit table."
  value       = aws_dynamodb_table.query_audit.arn
}

output "encryption_key_type" {
  description = "Server-side encryption key of all seven tables: AWS_OWNED (DynamoDB AWS-owned key, human decision 8). Not configurable."
  value       = "AWS_OWNED"
}

output "query_audit_runtime_policy_arn" {
  description = "ARN of the runtime audit policy (PutItem, GetItem, Query on QueryAudit only)."
  value       = aws_iam_policy.query_audit_runtime.arn
}

output "job_registry_table_name" {
  description = "Deployed name of the job registry table (scholarchain.storage-loader.job-registry.table with the prefix)."
  value       = aws_dynamodb_table.job_registry.name
}

output "job_registry_table_arn" {
  description = "ARN of the job registry table."
  value       = aws_dynamodb_table.job_registry.arn
}

output "job_registry_policy_arn" {
  description = "ARN of the query-service job registry policy (GetItem, PutItem, UpdateItem; explicit Deny of delete, batch, scan, query, PartiQL). Phase 12 attaches it to the query-service ECS task role when job_registry_role_name is not set."
  value       = aws_iam_policy.job_registry.arn
}

output "job_registry_policy_json" {
  description = "The job registry policy document (JSON), for review and for Phase 12 to attach. Contains only actions and the table ARN; no secret."
  value       = data.aws_iam_policy_document.job_registry.json
}
