output "task_execution_role_arn" {
  description = "ECS task execution role ARN."
  value       = aws_iam_role.task_execution.arn
}

output "role_arns" {
  description = "Task role ARNs by workload."
  value = {
    api       = aws_iam_role.api.arn
    loader    = aws_iam_role.loader.arn
    ingestion = aws_iam_role.ingestion.arn
  }
}

output "role_names" {
  description = "Task role names by workload."
  value = {
    api       = aws_iam_role.api.name
    loader    = aws_iam_role.loader.name
    ingestion = aws_iam_role.ingestion.name
  }
}

output "deployer_role_arn" {
  description = "Deployment role ARN, or null."
  value       = length(aws_iam_role.deployer) == 0 ? null : aws_iam_role.deployer[0].arn
}

output "permissions_boundary_arn" {
  description = "Workload permissions boundary; every role in this configuration except the deployer carries it."
  value       = aws_iam_policy.boundary.arn
}
