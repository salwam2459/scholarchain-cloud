output "dashboard_name" {
  description = "CloudWatch dashboard name."
  value       = aws_cloudwatch_dashboard.this.dashboard_name
}

output "custom_metric_namespace" {
  description = "Namespace of the log-derived metric."
  value       = local.ns
}
