output "table_names" {
  description = "Deployed table names by logical key."
  value       = { for k, t in aws_dynamodb_table.this : k => t.name }
}

output "table_arns" {
  description = "Table ARNs by logical key."
  value       = { for k, t in aws_dynamodb_table.this : k => t.arn }
}

output "loader_policy_arn" {
  description = "Loader policy ARN."
  value       = aws_iam_policy.loader.arn
}

output "runtime_policy_arn" {
  description = "Runtime policy ARN."
  value       = aws_iam_policy.runtime.arn
}

output "ingestion_policy_arn" {
  description = "Embedding-ingestion policy ARN."
  value       = aws_iam_policy.ingestion.arn
}
