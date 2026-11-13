# DynamoDB QueryAudit table and its runtime write policy (Phase 9 audit stage).
# Owner: infra-engineer.
# SECURITY CHANGE: requires human review of this file and of the plan's IAM diff.
#
# Specification: modules/storage/docs/serving-tables.md, section "QueryAudit table" (owner
# storage-engineer), and scholarchain.storage.items.QueryAuditTable.
#   - partition key sessionId (S, HASH), sort key queryId (S, RANGE); no other attribute declared
#   - PAY_PER_REQUEST, no GSI, no LSI
#   - NO TTL: audit data must not expire (no ttl block is declared, so TTL stays disabled)
#   - point-in-time recovery and deletion protection are ALWAYS on. Unlike the five serving
#     tables they are not variables: this table is the only durable audit copy, so turning either
#     off needs a reviewed change to this file, not an environment input.
#   - server-side encryption with the DynamoDB AWS-owned key, hard-wired like the serving tables
#     (human decision 8); no KMS input and no KMS IAM statement
#
# Why this module and not a sibling: the table shares the table prefix, the encryption choice,
# the runtime role, the tags, and the human review unit with the serving tables. A sibling module
# would duplicate those inputs and allow the two to diverge. It is a separate resource (different key
# schema) and a separate IAM policy (different action set), so neither the serving-table loop nor
# the read-only runtime policy changes.
#
# IAM (runtime role only; the loader role gets nothing on this table):
#   - dynamodb:PutItem, dynamodb:GetItem, dynamodb:Query on this one table ARN.
#   - No UpdateItem, DeleteItem, BatchWriteItem, Scan, or table-management action; no index/*
#     ARN (the table has no index); no wildcard.
#   - Explicit Deny (human decision 7, option A) of dynamodb:UpdateItem, dynamodb:DeleteItem,
#     dynamodb:BatchWriteItem, dynamodb:PartiQLInsert, dynamodb:PartiQLUpdate and
#     dynamodb:PartiQLDelete on this table ARN, so a later Allow attached to the runtime role
#     cannot grant an update, delete, batch, or PartiQL write path to audit items. UNVERIFIED in
#     Phase 9 (aws-docs MCP did not connect): the six action names were not re-checked against
#     https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazondynamodb.html
#   - "PutItem is always conditional" is NOT enforceable in IAM: DynamoDB offers no condition key
#     that requires a ConditionExpression (the DynamoDB keys cover LeadingKeys, Attributes,
#     Select, ReturnValues, and ReturnConsumedCapacity). The guarantee comes from the application
#     (QueryAuditTable always sends attribute_not_exists(sessionId)) and its tests. Consequence:
#     a compromised runtime role could overwrite an audit item; PITR is the recovery path.
#     UNVERIFIED in Phase 9 (aws-docs MCP did not connect); verify against
#     https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazondynamodb.html
#     dynamodb:Attributes was considered and not adopted: it would pin the item layout owned by
#     storage-engineer into IAM and does not enforce the condition either.
#   - ACCEPTED RESIDUAL RISK (human decision 7, options A plus C): create-only is enforced by the
#     application, not IAM. QueryAuditTable sends PutItem with attribute_not_exists(sessionId),
#     and its tests cover it. An unconditional PutItem overwrite by the runtime role is
#     recoverable through point-in-time recovery but is not prevented. Point-in-time recovery
#     and deletion protection stay always on (hard-wired below, not variables).

locals {
  query_audit_table_name = "${var.table_prefix}${var.query_audit_table_name}"
}

resource "aws_dynamodb_table" "query_audit" {
  name                        = local.query_audit_table_name
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = "sessionId"
  range_key                   = "queryId"
  deletion_protection_enabled = true
  table_class                 = "STANDARD"

  attribute {
    name = "sessionId"
    type = "S"
  }

  attribute {
    name = "queryId"
    type = "S"
  }

  point_in_time_recovery {
    enabled = true
  }

  # Human decision 8: AWS-owned key (see the same block in main.tf).
  server_side_encryption {
    enabled = false
  }

  tags = merge(local.common_tags, {
    Name      = local.query_audit_table_name
    component = "query-audit"
  })

  lifecycle {
    precondition {
      condition     = length(local.query_audit_table_name) >= 3 && length(local.query_audit_table_name) <= 255
      error_message = "A DynamoDB table name must be 3-255 characters: ${local.query_audit_table_name}"
    }

    precondition {
      condition     = !contains(values(var.table_names), var.query_audit_table_name)
      error_message = "query_audit_table_name must differ from every serving table name."
    }
  }
}

data "aws_iam_policy_document" "query_audit_runtime" {
  statement {
    sid       = "QueryAuditCreateAndRead"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query"]
    resources = [aws_dynamodb_table.query_audit.arn]
  }

  # Human decision 7, option A. An explicit Deny wins over any Allow in the same account.
  statement {
    sid    = "QueryAuditDenyNonCreateWrites"
    effect = "Deny"
    actions = [
      "dynamodb:BatchWriteItem",
      "dynamodb:DeleteItem",
      "dynamodb:PartiQLDelete",
      "dynamodb:PartiQLInsert",
      "dynamodb:PartiQLUpdate",
      "dynamodb:UpdateItem",
    ]
    resources = [aws_dynamodb_table.query_audit.arn]
  }
}

resource "aws_iam_policy" "query_audit_runtime" {
  name        = "${var.policy_name_prefix}query-audit-runtime"
  description = "ScholarChain runtime audit stage: PutItem (create-only by application), GetItem, and Query on the QueryAudit table; explicit Deny of update, delete, batch, and PartiQL writes."
  policy      = data.aws_iam_policy_document.query_audit_runtime.json
  tags        = merge(local.common_tags, { component = "query-audit" })
}

resource "aws_iam_role_policy_attachment" "query_audit_runtime" {
  role       = var.runtime_role_name
  policy_arn = aws_iam_policy.query_audit_runtime.arn
}
