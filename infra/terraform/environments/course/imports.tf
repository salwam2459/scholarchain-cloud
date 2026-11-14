# Phase 8 import plan (Phase 11 human decision 2: deferred to Phase 12). Owner: infra-engineer.
#
# Phase 8 scripts/run-embedding-ingestion.sh created 8 resources with the AWS CLI (Phase 8
# human-gate.md, "Manual changes"): the curated S3 bucket, the S3 Vectors bucket, its five
# indexes, and the RunLedger table. These import blocks adopt them into this state instead of
# recreating them (recreating would delete 25,091 vectors and the ledger).
#
# NOTHING IS IMPORTED until the human sets TF_VAR_phase8_import (enabled = true plus the three real
# names) and approves a plan that shows exactly these imports. No agent runs an import; the plan
# summary from scripts/plan.sh lists them under "import".
#
# Required matches, or the plan shows a REPLACE (reject the plan if it does):
#   - settings.vector_sse_type = "AES256" (Phase 8 create-vector-bucket sseType=AES256)
#   - settings.vector_index_spec unchanged (1024, cosine, float32, the 9 non-filterable keys)
#   - index names = the Phase 8 INDEX_* values (default: the logical names)
#   - settings.dynamodb_table_prefix = the Phase 8 DYNAMODB_TABLE_PREFIX (example scholarchain-dev-)
#   - settings.s3_root_prefix = the Phase 8 S3_ROOT_PREFIX (example scholarchain/dev), so the
#     existing semantic-context and checkpoint objects stay readable by the new task roles
# Expected in-place changes after import: tags (default_tags), S3 default encryption AES256 ->
# SSE-KMS for NEW objects (existing objects stay SSE-S3 and remain readable), RunLedger deletion
# protection and PITR per this environment. New sub-resources (ownership controls, versioning,
# lifecycle, logging, bucket policy) are created on the imported bucket.
# UNVERIFIED (terraform MCP and aws-docs MCP not connected): the import ID format of
# aws_s3vectors_vector_bucket (assumed: the vector bucket ARN) and aws_s3vectors_index (assumed:
# the index ARN), and whether a tag change on an S3 Vectors resource is in place. The plan must show
# "will be imported" and "update in-place" for them, never "must be replaced".

locals {
  p8         = var.phase8_import
  p8_on      = var.phase8_import.enabled
  vector_arn = "arn:aws:s3vectors:${var.aws_region}:${var.expected_account_id}:bucket/${var.phase8_import.vector_bucket}"
}

import {
  for_each = local.p8_on ? { curated = local.p8.curated_bucket } : {}
  to       = module.stack.module.data_lake.aws_s3_bucket.this[each.key]
  id       = each.value
}

import {
  for_each = local.p8_on ? { curated = local.p8.curated_bucket } : {}
  to       = module.stack.module.data_lake.aws_s3_bucket_public_access_block.this[each.key]
  id       = each.value
}

import {
  for_each = local.p8_on ? { curated = local.p8.curated_bucket } : {}
  to       = module.stack.module.data_lake.aws_s3_bucket_server_side_encryption_configuration.kms[each.key]
  id       = each.value
}

import {
  for_each = local.p8_on ? { this = local.vector_arn } : {}
  to       = module.stack.module.vectors.aws_s3vectors_vector_bucket.this[0]
  id       = each.value
}

import {
  for_each = local.p8_on ? local.vector_index_names : {}
  to       = module.stack.module.vectors.aws_s3vectors_index.this[each.key]
  id       = "${local.vector_arn}/index/${each.value}"
}

import {
  for_each = local.p8_on ? { run_ledger = local.p8.run_ledger_table } : {}
  to       = module.stack.module.operational_tables.aws_dynamodb_table.this[each.key]
  id       = each.value
}
