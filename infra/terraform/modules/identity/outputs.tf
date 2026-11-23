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

output "ec2_spot_service_linked_role_arn" {
  description = "AWSServiceRoleForEC2Spot ARN when this stack creates it, or null. The emr module orders its Spot task group after it."
  value       = one(aws_iam_service_linked_role.ec2_spot[*].arn)
}

output "permissions_boundary_arn" {
  description = "Workload permissions boundary; every role in this configuration except the deployer carries it."
  value       = aws_iam_policy.boundary.arn
}
