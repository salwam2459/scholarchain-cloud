# Observability: dashboard, alarms (to the alerts topic), and a log
# metric filter for API error lines. Owner: infra-engineer.
#
# Metric sources
#   AWS-native: ALB (latency, 5xx), ECS (CPU, memory), SQS (queue and DLQ depth), Step Functions
#   (failed and timed-out executions), Neptune (CPU, serverless capacity), DynamoDB (read and write
#   throttle events per table), Bedrock (invocations, input tokens, throttles per model ID), EMR
#   (long-running cluster only; transient-cluster failures surface as Step Functions failures and
#   EMR step events on the pipeline-events queue).
#   Application: the code emits NO CloudWatch custom metrics. ApiMetrics exposes Prometheus text at
#   /metrics (scholarchain_http_requests_total, scholarchain_http_request_duration_ms_sum and _max,
#   scholarchain_downstream_calls_total, scholarchain_query_runs), disabled by default
#   (scholarchain.api.metrics.enabled = false), and there is no S3 Vectors client metric in any
#   namespace. Scraping /metrics into CloudWatch is a later decision (Phase 14). The one
#   application-derived metric here is a log metric filter counting ERROR lines of the api log group.

locals {
  ns         = "ScholarChain/${var.environment}"
  api        = var.api_enabled
  alarm_args = { alarm_actions = [var.alerts_topic_arn], ok_actions = [var.alerts_topic_arn] }
}

resource "aws_cloudwatch_log_metric_filter" "api_errors" {
  name           = "${var.name_prefix}-api-error-lines"
  log_group_name = var.api_log_group_name
  pattern        = "ERROR"

  metric_transformation {
    name          = "ApiErrorLogLines"
    namespace     = local.ns
    value         = "1"
    default_value = "0"
  }
}

# ------------------------------------------------------------------ alarms
resource "aws_cloudwatch_metric_alarm" "api_errors" {
  alarm_name          = "${var.name_prefix}-api-error-lines"
  alarm_description   = "API logged ERROR lines above the bound"
  namespace           = local.ns
  metric_name         = "ApiErrorLogLines"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.thresholds.api_error_lines_per_5m
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "alb_5xx" {
  count               = local.api ? 1 : 0
  alarm_name          = "${var.name_prefix}-api-5xx"
  alarm_description   = "API target 5xx responses"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HTTPCode_Target_5XX_Count"
  dimensions          = { LoadBalancer = var.alb_arn_suffix }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.thresholds.api_5xx_per_5m
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "alb_latency" {
  count               = local.api ? 1 : 0
  alarm_name          = "${var.name_prefix}-api-latency-p95"
  alarm_description   = "API p95 target response time above the bound"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "TargetResponseTime"
  dimensions          = { LoadBalancer = var.alb_arn_suffix, TargetGroup = var.target_group_arn_suffix }
  extended_statistic  = "p95"
  period              = 300
  evaluation_periods  = 2
  threshold           = var.thresholds.api_p95_seconds
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "ecs" {
  for_each            = local.api ? { CPUUtilization = var.thresholds.ecs_cpu_percent, MemoryUtilization = var.thresholds.ecs_memory_percent } : {}
  alarm_name          = "${var.name_prefix}-api-${lower(each.key)}"
  alarm_description   = "API service ${each.key} above the bound"
  namespace           = "AWS/ECS"
  metric_name         = each.key
  dimensions          = { ClusterName = var.ecs_cluster_name, ServiceName = var.api_service_name }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 3
  threshold           = each.value
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "dlq_depth" {
  alarm_name          = "${var.name_prefix}-pipeline-events-dlq-depth"
  alarm_description   = "Workflow events that EventBridge could not deliver"
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  dimensions          = { QueueName = var.queue_names.dlq }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "sfn_failed" {
  for_each = {
    for p in setproduct(keys(var.state_machine_arns), ["ExecutionsFailed", "ExecutionsTimedOut"]) : "${p[0]}-${p[1]}" => { sm = p[0], metric = p[1] }
  }
  alarm_name          = "${var.name_prefix}-${each.key}"
  alarm_description   = "State machine ${each.value.sm}: ${each.value.metric}"
  namespace           = "AWS/States"
  metric_name         = each.value.metric
  dimensions          = { StateMachineArn = var.state_machine_arns[each.value.sm] }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "neptune_cpu" {
  count               = var.neptune_enabled ? 1 : 0
  alarm_name          = "${var.name_prefix}-neptune-cpu"
  alarm_description   = "Neptune CPU above the bound"
  namespace           = "AWS/Neptune"
  metric_name         = "CPUUtilization"
  dimensions          = { DBClusterIdentifier = var.neptune_cluster_identifier }
  statistic           = "Average"
  period              = 300
  evaluation_periods  = 3
  threshold           = var.thresholds.neptune_cpu_percent
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "neptune_capacity" {
  count               = var.neptune_enabled ? 1 : 0
  alarm_name          = "${var.name_prefix}-neptune-at-max-ncu"
  alarm_description   = "Neptune serverless capacity at the configured maximum (bound reached)"
  namespace           = "AWS/Neptune"
  metric_name         = "ServerlessDatabaseCapacity"
  dimensions          = { DBClusterIdentifier = var.neptune_cluster_identifier }
  statistic           = "Maximum"
  period              = 300
  evaluation_periods  = 3
  threshold           = var.neptune_max_ncu
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "dynamodb_throttles" {
  for_each            = var.dynamodb_table_names
  alarm_name          = "${var.name_prefix}-ddb-throttles-${each.key}"
  alarm_description   = "DynamoDB throttle events on ${each.value}"
  comparison_operator = "GreaterThanThreshold"
  evaluation_periods  = 1
  threshold           = var.thresholds.dynamodb_throttles_per_5m
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions

  metric_query {
    id          = "throttles"
    expression  = "FILL(r, 0) + FILL(w, 0)"
    label       = "Read and write throttle events"
    return_data = true
  }

  metric_query {
    id = "r"
    metric {
      namespace   = "AWS/DynamoDB"
      metric_name = "ReadThrottleEvents"
      dimensions  = { TableName = each.value }
      period      = 300
      stat        = "Sum"
    }
  }

  metric_query {
    id = "w"
    metric {
      namespace   = "AWS/DynamoDB"
      metric_name = "WriteThrottleEvents"
      dimensions  = { TableName = each.value }
      period      = 300
      stat        = "Sum"
    }
  }
}

resource "aws_cloudwatch_metric_alarm" "bedrock_tokens" {
  for_each            = toset(var.bedrock_model_ids)
  alarm_name          = "${var.name_prefix}-bedrock-tokens-${replace(each.value, "/[^A-Za-z0-9-]/", "-")}"
  alarm_description   = "Bedrock input tokens per day above the budget for ${each.value}"
  namespace           = "AWS/Bedrock"
  metric_name         = "InputTokenCount"
  dimensions          = { ModelId = each.value }
  statistic           = "Sum"
  period              = 86400
  evaluation_periods  = 1
  threshold           = var.thresholds.bedrock_input_tokens_per_day
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "bedrock_throttles" {
  for_each            = toset(var.bedrock_model_ids)
  alarm_name          = "${var.name_prefix}-bedrock-throttles-${replace(each.value, "/[^A-Za-z0-9-]/", "-")}"
  alarm_description   = "Bedrock throttled invocations for ${each.value}"
  namespace           = "AWS/Bedrock"
  metric_name         = "InvocationThrottles"
  dimensions          = { ModelId = each.value }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

resource "aws_cloudwatch_metric_alarm" "emr_apps_failed" {
  count               = var.emr_cluster_enabled ? 1 : 0
  alarm_name          = "${var.name_prefix}-emr-apps-failed"
  alarm_description   = "YARN applications failed on the long-running EMR cluster"
  namespace           = "AWS/ElasticMapReduce"
  metric_name         = "AppsFailed"
  dimensions          = { JobFlowId = var.emr_cluster_id }
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 0
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"
  alarm_actions       = local.alarm_args.alarm_actions
  ok_actions          = local.alarm_args.ok_actions
}

# ------------------------------------------------------------------ dashboard
locals {
  widget = { width = 12, height = 6, type = "metric" }

  # Each metric widget's "metrics" must be an array of rows, each row an array of strings
  # (optionally ending with a rendering-options object). flatten() is recursive and would collapse
  # the rows into one flat list of strings, which CloudWatch rejects. Per-key rows are therefore
  # joined one level only with concat([], [...]...), which is also safe when the input is empty.
  widgets_all = concat(
    [for w in [
      merge(local.widget, { properties = { title = "API requests, 5xx", region = var.region, stat = "Sum", period = 300, metrics = [
        ["AWS/ApplicationELB", "RequestCount", "LoadBalancer", var.alb_arn_suffix],
        [".", "HTTPCode_Target_5XX_Count", ".", "."],
      ] } }),
      merge(local.widget, { properties = { title = "API latency p50 / p95", region = var.region, period = 300, metrics = [
        ["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", var.alb_arn_suffix, { stat = "p50" }],
        ["...", { stat = "p95" }],
      ] } }),
      merge(local.widget, { properties = { title = "API ECS CPU / memory", region = var.region, stat = "Average", period = 300, metrics = [
        ["AWS/ECS", "CPUUtilization", "ClusterName", var.ecs_cluster_name, "ServiceName", var.api_service_name],
        [".", "MemoryUtilization", ".", ".", ".", "."],
      ] } }),
    ] : w if local.api],
    [
      merge(local.widget, { properties = { title = "API error log lines", region = var.region, stat = "Sum", period = 300, metrics = [
        [local.ns, "ApiErrorLogLines"],
      ] } }),
      merge(local.widget, { properties = { title = "Pipeline events queue and DLQ", region = var.region, stat = "Maximum", period = 300, metrics = [
        ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", var.queue_names.events],
        ["...", var.queue_names.dlq],
      ] } }),
      merge(local.widget, { properties = { title = "Step Functions executions", region = var.region, stat = "Sum", period = 300, metrics = concat([], [
        for k, arn in var.state_machine_arns : [
          ["AWS/States", "ExecutionsSucceeded", "StateMachineArn", arn],
          ["AWS/States", "ExecutionsFailed", "StateMachineArn", arn],
        ]
      ]...) } }),
      merge(local.widget, { properties = { title = "DynamoDB throttle events", region = var.region, stat = "Sum", period = 300, metrics = concat([], [
        for k, t in var.dynamodb_table_names : [
          ["AWS/DynamoDB", "ReadThrottleEvents", "TableName", t],
          ["AWS/DynamoDB", "WriteThrottleEvents", "TableName", t],
        ]
      ]...) } }),
      merge(local.widget, { properties = { title = "Bedrock invocations and input tokens (LLM and embedding usage)", region = var.region, stat = "Sum", period = 3600, metrics = concat([], [
        for m in var.bedrock_model_ids : [
          ["AWS/Bedrock", "Invocations", "ModelId", m],
          ["AWS/Bedrock", "InputTokenCount", "ModelId", m],
        ]
      ]...) } }),
    ],
    [for w in [
      merge(local.widget, { properties = { title = "EMR long-running cluster", region = var.region, stat = "Maximum", period = 300, metrics = [
        ["AWS/ElasticMapReduce", "IsIdle", "JobFlowId", var.emr_cluster_id],
        [".", "AppsFailed", ".", "."],
        [".", "ContainerPending", ".", "."],
      ] } }),
    ] : w if var.emr_cluster_enabled],
    [for w in [
      merge(local.widget, { properties = { title = "Neptune CPU and serverless capacity", region = var.region, stat = "Maximum", period = 300, metrics = [
        ["AWS/Neptune", "CPUUtilization", "DBClusterIdentifier", var.neptune_cluster_identifier],
        [".", "ServerlessDatabaseCapacity", ".", "."],
      ] } }),
    ] : w if var.neptune_enabled],
  )

  # A metric widget whose metrics list is empty (no state machines, tables, or model IDs) is
  # omitted rather than sent to CloudWatch with no metrics.
  widgets = [for w in local.widgets_all : w if length(w.properties.metrics) > 0]
}

resource "aws_cloudwatch_dashboard" "this" {
  dashboard_name = "${var.name_prefix}-overview"
  dashboard_body = jsonencode({ widgets = local.widgets })
}
