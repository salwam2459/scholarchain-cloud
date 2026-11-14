output "vector_bucket_name" {
  description = "Vector bucket name (core storage.vector-bucket)."
  value       = local.bucket.vector_bucket_name
}

output "vector_bucket_arn" {
  description = "Vector bucket ARN."
  value       = local.bucket.vector_bucket_arn
}

output "index_names" {
  description = "Physical index names by logical name (core storage.vector-indexes)."
  value       = { for k, i in local.indexes : k => i.index_name }
}

output "index_arns" {
  description = "Index ARNs by logical name."
  value       = { for k, i in local.indexes : k => i.index_arn }
}

output "writer_policy_arn" {
  description = "Writer policy ARN."
  value       = aws_iam_policy.writer.arn
}

output "reader_policy_arn" {
  description = "Runtime reader policy ARN."
  value       = aws_iam_policy.reader.arn
}
