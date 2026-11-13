# Least-privilege access to the five serving tables. Owner: infra-engineer.
# SECURITY CHANGE: requires human review of this file and of the plan's IAM diff.
#
# - Loader role: dynamodb:PutItem (conditional create, attribute_not_exists(pk)) and
#   dynamodb:GetItem (unchanged-or-conflict re-read and catalog check). No BatchWriteItem,
#   UpdateItem, DeleteItem, Scan, or table-management action.
# - Runtime role: dynamodb:GetItem and dynamodb:Query only. No write action.
#   (The runtime role's separate QueryAudit write policy is in query-audit.tf; it covers only the
#   QueryAudit table and does not widen this read-only policy.)
# Resources are exactly the five table ARNs (no index/* ARN: the tables have no index; no
# wildcard). The roles are not created here; they belong to the environment root, and this
# module only attaches one managed policy to each.
# No KMS statement (human decision 8): every table uses the DynamoDB AWS-owned key, which needs
# no caller KMS permission. Moving to a customer-managed key needs both a table change and
# reviewed KMS statements here.

locals {
  table_arns = sort([for t in aws_dynamodb_table.serving : t.arn])
}

data "aws_iam_policy_document" "loader" {
  statement {
    sid       = "ServingTablesCreateOnlyWrite"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = local.table_arns
  }
}

data "aws_iam_policy_document" "runtime" {
  statement {
    sid       = "ServingTablesRead"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:Query"]
    resources = local.table_arns
  }
}

resource "aws_iam_policy" "loader" {
  name        = "${var.policy_name_prefix}serving-tables-loader"
  description = "ScholarChain serving-row loader: GetItem and PutItem on the five serving tables."
  policy      = data.aws_iam_policy_document.loader.json
  tags        = local.common_tags
}

resource "aws_iam_policy" "runtime" {
  name        = "${var.policy_name_prefix}serving-tables-runtime-read"
  description = "ScholarChain runtime: GetItem and Query on the five serving tables."
  policy      = data.aws_iam_policy_document.runtime.json
  tags        = local.common_tags
}

resource "aws_iam_role_policy_attachment" "loader" {
  role       = var.loader_role_name
  policy_arn = aws_iam_policy.loader.arn

  lifecycle {
    precondition {
      condition     = var.loader_role_name != var.runtime_role_name
      error_message = "The loader and runtime roles must be different roles."
    }
  }
}

resource "aws_iam_role_policy_attachment" "runtime" {
  role       = var.runtime_role_name
  policy_arn = aws_iam_policy.runtime.arn
}
