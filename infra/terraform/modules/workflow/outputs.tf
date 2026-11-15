output "state_machine_arns" {
  description = "State machine ARNs."
  value = {
    bounded_pipeline    = aws_sfn_state_machine.pipeline.arn
    serving_load        = aws_sfn_state_machine.serving_load.arn
    embedding_ingestion = aws_sfn_state_machine.ingestion.arn
  }
}

output "state_machine_names" {
  description = "State machine names (CloudWatch dimension)."
  value = {
    bounded_pipeline    = aws_sfn_state_machine.pipeline.name
    serving_load        = aws_sfn_state_machine.serving_load.name
    embedding_ingestion = aws_sfn_state_machine.ingestion.name
  }
}

output "events_queue_url" {
  description = "Pipeline events queue URL."
  value       = aws_sqs_queue.events.id
}

output "queue_names" {
  description = "Queue names (CloudWatch dimension)."
  value = {
    events = aws_sqs_queue.events.name
    dlq    = aws_sqs_queue.events_dlq.name
  }
}

output "sfn_role_arn" {
  description = "Step Functions role."
  value       = aws_iam_role.sfn.arn
}
