output "endpoint" {
  description = "Cluster writer endpoint as core storage.neptune-endpoint expects it (https://<host>:<port>)."
  value       = "https://${aws_neptune_cluster.this.endpoint}:${aws_neptune_cluster.this.port}"
}

output "reader_endpoint" {
  description = "Cluster reader endpoint (https://<host>:<port>)."
  value       = "https://${aws_neptune_cluster.this.reader_endpoint}:${aws_neptune_cluster.this.port}"
}

output "cluster_identifier" {
  description = "Cluster identifier."
  value       = aws_neptune_cluster.this.cluster_identifier
}

output "cluster_resource_id" {
  description = "Cluster resource ID (neptune-db ARNs)."
  value       = aws_neptune_cluster.this.cluster_resource_id
}

output "bulk_load_role_arn" {
  description = "Role passed as scholarchain.storage-loader.neptune.load-role-arn."
  value       = aws_iam_role.bulk_load.arn
}

output "runtime_read_policy_arn" {
  description = "Runtime read-only data-plane policy."
  value       = aws_iam_policy.runtime_read.arn
}

output "loader_policy_arn" {
  description = "Loader data-plane policy."
  value       = aws_iam_policy.loader.arn
}
