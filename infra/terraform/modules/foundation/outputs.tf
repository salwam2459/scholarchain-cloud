output "account_id" {
  description = "Account the provider is authenticated to."
  value       = local.account_id
}

output "partition" {
  description = "AWS partition."
  value       = local.partition
}

output "region" {
  description = "AWS Region of the provider."
  value       = local.region
}

output "data_kms_key_arn" {
  description = "ARN of the data CMK."
  value       = aws_kms_key.data.arn
}

output "logs_kms_key_arn" {
  description = "ARN of the CloudWatch Logs CMK."
  value       = aws_kms_key.logs.arn
}

output "alerts_topic_arn" {
  description = "ARN of the alerts SNS topic."
  value       = aws_sns_topic.alerts.arn
}
