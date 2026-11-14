# Foundation: customer-managed KMS keys, the alerts SNS topic, the optional AWS Budget, and the
# optional cost-allocation tag activation. Owner: infra-engineer.
# SECURITY CHANGE: KMS key policies and the SNS topic policy need human review in the plan.
#
# Keys
#   data  S3 data lake (raw, curated, artifacts), the S3 Vectors bucket when sse_type = aws:kms,
#         Neptune storage, SQS queues, and the alerts SNS topic.
#   logs  CloudWatch Logs log groups only (the logs service needs a key-policy grant with an
#         encryption-context condition; keeping it separate keeps the data key policy small).
# DynamoDB tables use the AWS-owned key, so no DynamoDB grant is here. For QueryAudit that is Phase 9
# human decision 12; for every other table it is ACCEPTED in the Phase 12 human gate (decision a).
# Deletion of these keys: a persistent environment never deletes them through the approved path
# (deploy.sh refuses any stateful delete or replace in a persistent environment, and cleanup.sh
# refuses persistent environments); prevent_destroy is not used because it cannot vary by
# environment and would block the course cleanup.
# ECR uses AES256 (see modules/compute) and the logs bucket uses SSE-S3 (ALB access logs and S3
# server access logs do not support SSE-KMS targets), so neither appears in a key policy.

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}
data "aws_region" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  partition  = data.aws_partition.current.partition
  region     = data.aws_region.current.region
  root_arn   = "arn:${local.partition}:iam::${local.account_id}:root"
}

# ------------------------------------------------------------------ data key
data "aws_iam_policy_document" "data_key" {
  # Account root administers the key; IAM policies then grant use per role (no wildcard principal).
  statement {
    sid       = "AccountAdministration"
    effect    = "Allow"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [local.root_arn]
    }
  }

  # CloudWatch alarms and AWS Budgets publish to the KMS-encrypted alerts topic; EventBridge sends
  # pipeline events to the KMS-encrypted SQS queue. Scoped to this account by aws:SourceAccount.
  statement {
    sid       = "ServicePublishersUseKey"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["cloudwatch.amazonaws.com", "events.amazonaws.com", "budgets.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }

  # S3 Vectors with SSE-KMS: the service's background indexing reads the vectors with the bucket's
  # key. UNVERIFIED (aws-docs MCP not connected): the principal name
  # indexing.s3vectors.amazonaws.com and that kms:Decrypt is the only action it needs. Present only
  # when the vector bucket uses aws:kms (prod).
  dynamic "statement" {
    for_each = var.s3vectors_kms_enabled ? [1] : []
    content {
      sid       = "S3VectorsIndexingDecrypt"
      effect    = "Allow"
      actions   = ["kms:Decrypt"]
      resources = ["*"]
      principals {
        type        = "Service"
        identifiers = ["indexing.s3vectors.amazonaws.com"]
      }
      condition {
        test     = "StringEquals"
        variable = "aws:SourceAccount"
        values   = [local.account_id]
      }
    }
  }
}

resource "aws_kms_key" "data" {
  description             = "${var.name_prefix} data: S3 lake, S3 Vectors (when aws:kms), Neptune, SQS, SNS"
  enable_key_rotation     = true
  deletion_window_in_days = var.kms_deletion_window_days
  policy                  = data.aws_iam_policy_document.data_key.json
  tags                    = { component = "foundation", Name = "${var.name_prefix}-data" }
}

resource "aws_kms_alias" "data" {
  name          = "alias/${var.name_prefix}-data"
  target_key_id = aws_kms_key.data.key_id
}

# ------------------------------------------------------------------ logs key
data "aws_iam_policy_document" "logs_key" {
  statement {
    sid       = "AccountAdministration"
    effect    = "Allow"
    actions   = ["kms:*"]
    resources = ["*"]
    principals {
      type        = "AWS"
      identifiers = [local.root_arn]
    }
  }

  statement {
    sid    = "CloudWatchLogsUseKey"
    effect = "Allow"
    actions = [
      "kms:Decrypt",
      "kms:DescribeKey",
      "kms:Encrypt",
      "kms:GenerateDataKey*",
      "kms:ReEncrypt*",
    ]
    resources = ["*"]
    principals {
      type        = "Service"
      identifiers = ["logs.${local.region}.amazonaws.com"]
    }
    condition {
      test     = "ArnLike"
      variable = "kms:EncryptionContext:aws:logs:arn"
      values   = [for p in var.log_group_name_patterns : "arn:${local.partition}:logs:${local.region}:${local.account_id}:log-group:${p}"]
    }
  }
}

resource "aws_kms_key" "logs" {
  description             = "${var.name_prefix} CloudWatch Logs"
  enable_key_rotation     = true
  deletion_window_in_days = var.kms_deletion_window_days
  policy                  = data.aws_iam_policy_document.logs_key.json
  tags                    = { component = "foundation", Name = "${var.name_prefix}-logs" }
}

resource "aws_kms_alias" "logs" {
  name          = "alias/${var.name_prefix}-logs"
  target_key_id = aws_kms_key.logs.key_id
}

# ------------------------------------------------------------------ alerts topic
resource "aws_sns_topic" "alerts" {
  name              = "${var.name_prefix}-alerts"
  kms_master_key_id = aws_kms_key.data.arn
  tags              = { component = "foundation" }
}

data "aws_iam_policy_document" "alerts" {
  statement {
    sid       = "AccountOwner"
    effect    = "Allow"
    actions   = ["sns:GetTopicAttributes", "sns:Publish", "sns:Subscribe", "sns:SetTopicAttributes", "sns:ListSubscriptionsByTopic"]
    resources = [aws_sns_topic.alerts.arn]
    principals {
      type        = "AWS"
      identifiers = [local.root_arn]
    }
  }

  statement {
    sid       = "ServicePublishers"
    effect    = "Allow"
    actions   = ["sns:Publish"]
    resources = [aws_sns_topic.alerts.arn]
    principals {
      type        = "Service"
      identifiers = ["cloudwatch.amazonaws.com", "budgets.amazonaws.com", "events.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["sns:Publish"]
    resources = [aws_sns_topic.alerts.arn]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_sns_topic_policy" "alerts" {
  arn    = aws_sns_topic.alerts.arn
  policy = data.aws_iam_policy_document.alerts.json
}

# Email subscriptions need a human click to confirm; addresses are inputs, never committed values.
resource "aws_sns_topic_subscription" "alerts_email" {
  for_each  = toset(var.alert_email_addresses)
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = each.value
}

# ------------------------------------------------------------------ budget (optional)
resource "aws_budgets_budget" "monthly" {
  count = var.budget.enabled ? 1 : 0

  name         = "${var.name_prefix}-monthly"
  budget_type  = "COST"
  limit_amount = format("%.2f", var.budget.limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  # Scope the budget to this project's resources by the project tag when the tag is activated for
  # cost allocation; otherwise (filter_by_project_tag = false) the budget covers the whole account.
  dynamic "cost_filter" {
    for_each = var.budget.filter_by_project_tag ? [1] : []
    content {
      name   = "TagKeyValue"
      values = [format("user:project$%s", var.project_tag_value)]
    }
  }

  dynamic "notification" {
    for_each = var.budget.thresholds_percent
    content {
      comparison_operator       = "GREATER_THAN"
      threshold                 = notification.value
      threshold_type            = "PERCENTAGE"
      notification_type         = "ACTUAL"
      subscriber_sns_topic_arns = [aws_sns_topic.alerts.arn]
    }
  }

  notification {
    comparison_operator       = "GREATER_THAN"
    threshold                 = 100
    threshold_type            = "PERCENTAGE"
    notification_type         = "FORECASTED"
    subscriber_sns_topic_arns = [aws_sns_topic.alerts.arn]
  }
}

# Activating user tags for cost allocation is a payer-account action; a course member account may
# not allow it, so it is off by default.
resource "aws_ce_cost_allocation_tag" "required" {
  for_each = var.activate_cost_allocation_tags ? toset(["course", "project", "environment", "owner"]) : toset([])
  tag_key  = each.value
  status   = "Active"
}
