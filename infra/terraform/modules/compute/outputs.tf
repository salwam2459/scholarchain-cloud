output "ecr_repository_url" {
  description = "ECR repository URL (scripts/package.sh pushes <url>:<git sha>)."
  value       = aws_ecr_repository.services.repository_url
}

output "ecr_repository_arn" {
  description = "ECR repository ARN."
  value       = aws_ecr_repository.services.arn
}

output "image" {
  description = "Image reference every task definition uses."
  value       = local.image
}

output "cluster_name" {
  description = "ECS cluster name."
  value       = aws_ecs_cluster.this.name
}

output "cluster_arn" {
  description = "ECS cluster ARN."
  value       = aws_ecs_cluster.this.arn
}

output "task_definition_arns" {
  description = "Task definition ARNs by workload."
  value       = { for k, t in aws_ecs_task_definition.workload : k => t.arn }
}

output "task_definition_families" {
  description = "Task definition families by workload."
  value       = { for k, t in aws_ecs_task_definition.workload : k => t.family }
}

output "log_group_arns" {
  description = "Workload log group ARNs."
  value       = { for k, g in aws_cloudwatch_log_group.workload : k => g.arn }
}

output "log_group_names" {
  description = "Workload log group names."
  value       = { for k, g in aws_cloudwatch_log_group.workload : k => g.name }
}

output "api_service_name" {
  description = "API service name, or null."
  value       = var.api_service_enabled ? aws_ecs_service.api[0].name : null
}

output "api_url" {
  description = "Public API base URL, or null."
  value       = var.api_service_enabled ? "${var.certificate_arn != null ? "https" : "http"}://${aws_lb.api[0].dns_name}" : null
}

output "alb_arn_suffix" {
  description = "ALB ARN suffix (CloudWatch dimension), or null."
  value       = var.api_service_enabled ? aws_lb.api[0].arn_suffix : null
}

output "target_group_arn_suffix" {
  description = "Target group ARN suffix (CloudWatch dimension), or null."
  value       = var.api_service_enabled ? aws_lb_target_group.api[0].arn_suffix : null
}
