# DynamoDB serving tables (Phase 9, human decision H2). Owner: infra-engineer.
#
# Specification: modules/storage/docs/serving-tables.md (owner storage-engineer) and
# scholarchain.storage.serving.ServingTables. Five tables, each:
#   - partition key pk (S, HASH), sort key sk (S, RANGE); no other attribute declared
#   - PAY_PER_REQUEST (on-demand; no provisioned capacity to bound or forget)
#   - no TTL, no GSI, no LSI (reads are strongly consistent GetItem or Query on pk)
#   - point-in-time recovery and deletion protection (variables, default on)
#   - server-side encryption with the DynamoDB AWS-owned key, hard-wired (human decision 8); the
#     module has no KMS input, so it cannot be pointed at a customer-managed key without a
#     reviewed change
# Items are run-scoped and written create-only by the loader; this module never writes items.
# The QueryAudit table (different key schema, always-on PITR and deletion protection) is in
# query-audit.tf. The job registry table (TTL, PITR off by default) is in job-registry.tf.
#
# The tables are stateful. Renaming a table (prefix or configured name) REPLACES it and loses
# its data; deletion protection makes such an apply fail instead of deleting data, and the plan
# review must reject any replacement of these resources.

locals {
  tables = {
    researcher_metrics    = "${var.table_prefix}${var.table_names.researcher_metrics}"
    collaboration_groups  = "${var.table_prefix}${var.table_names.collaboration_groups}"
    metric_rankings       = "${var.table_prefix}${var.table_names.metric_rankings}"
    coauthor_edge_support = "${var.table_prefix}${var.table_names.coauthor_edge_support}"
    serving_catalog       = "${var.table_prefix}${var.table_names.serving_catalog}"
  }

  common_tags = merge(var.tags, {
    component = "serving-tables"
  })
}

resource "aws_dynamodb_table" "serving" {
  for_each = local.tables

  name                        = each.value
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = "pk"
  range_key                   = "sk"
  deletion_protection_enabled = var.deletion_protection_enabled
  table_class                 = "STANDARD"

  attribute {
    name = "pk"
    type = "S"
  }

  attribute {
    name = "sk"
    type = "S"
  }

  point_in_time_recovery {
    enabled = var.point_in_time_recovery_enabled
  }

  # Human decision 8: AWS-owned key. In the AWS provider, enabled = false with no kms_key_arn
  # selects the DynamoDB AWS-owned key (encryption at rest stays on; only the key owner differs).
  # Kept explicit so a plan shows the choice. Do not add kms_key_arn without a reviewed change.
  server_side_encryption {
    enabled = false
  }

  tags = merge(local.common_tags, {
    Name = each.value
  })

  lifecycle {
    precondition {
      condition     = length(each.value) >= 3 && length(each.value) <= 255
      error_message = "A DynamoDB table name must be 3-255 characters: ${each.value}"
    }
  }
}
