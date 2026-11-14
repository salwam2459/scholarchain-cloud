# Least-privilege access to the five serving tables. Owner: infra-engineer.
# SECURITY CHANGE: requires human review of this file and of the plan's IAM diff.
#
# - Loader role: dynamodb:PutItem and dynamodb:GetItem only. The loader
#   (scholarchain.storage.serving.ServingRowLoader) writes every item through
#   ConditionalItemWriter.create, which sends PutItem with attribute_not_exists(pk) and, on a
#   condition failure, re-reads the item with GetItem (unchanged-or-conflict check); the catalog
#   check is also a GetItem. It never calls UpdateItem, DeleteItem, BatchWriteItem, Query, Scan,
#   or PartiQL on these tables (checked against modules/storage in Phase 11 repair R5).
#   Explicit Deny (Phase 11 repair R5, the same pattern as query-audit.tf, human decision 7
#   option A) of dynamodb:UpdateItem, dynamodb:DeleteItem, dynamodb:BatchWriteItem,
#   dynamodb:PartiQLInsert, dynamodb:PartiQLUpdate and dynamodb:PartiQLDelete on the five table
#   ARNs, so a later Allow attached to the loader role cannot open an update, delete, batch, or
#   PartiQL write path to serving items.
#   ACCEPTED RESIDUAL RISK (the same as QueryAudit): "create-only" is enforced by the
#   application, NOT by IAM. IAM has no condition key that requires a ConditionExpression on
#   PutItem, so the loader role can technically send an unconditional PutItem that overwrites an
#   existing serving item. The guarantee comes from ConditionalItemWriter.create and its tests;
#   point-in-time recovery (variable, default on) is the recovery path. UNVERIFIED in Phase 11
#   (aws-docs MCP did not connect): the six action names and the absence of such a condition key
#   were not re-checked against
#   https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazondynamodb.html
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
  # PutItem is create-only by application code (attribute_not_exists(pk)), not by IAM.
  statement {
    sid       = "ServingTablesCreateOnlyWrite"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = local.table_arns
  }

  # Phase 11 repair R5. An explicit Deny wins over any Allow in the same account.
  statement {
    sid    = "ServingTablesDenyNonCreateWrites"
    effect = "Deny"
    actions = [
      "dynamodb:BatchWriteItem",
      "dynamodb:DeleteItem",
      "dynamodb:PartiQLDelete",
      "dynamodb:PartiQLInsert",
      "dynamodb:PartiQLUpdate",
      "dynamodb:UpdateItem",
    ]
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
  description = "ScholarChain serving-row loader: GetItem and PutItem (create-only by application) on the five serving tables; explicit Deny of update, delete, batch, and PartiQL writes."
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
