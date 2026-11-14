# DynamoDB operational tables: the five loader tables of scholarchain.storage.items.Tables.all.
# Owner: infra-engineer.
# SECURITY CHANGE: the IAM policies at the bottom need human review in the plan.
#
# Specification (code): modules/storage/src/main/scala/scholarchain/storage/items/Tables.scala.
# Deployed name = core storage.dynamodb-table-prefix + scholarchain.storage-loader.dynamodb.tables.*
#   RunLedger        pk runId     sk eventKey     no TTL  (audit, append-only)
#   EntityLinkCache  pk sourceId  sk linkKey      no TTL  (only runtime copy of linkage decisions)
#   QuerySession     pk sessionId sk queryId      TTL expiresAt (disposable session state)
#   EvidenceBundle   pk queryId   sk bundleId     no TTL  (evidence audit; also E3 pointer items)
#   ArtifactRegistry pk runId     sk artifactKey  no TTL  (lineage of loaded data)
# No table has a GSI or LSI: every access pattern in Tables.scala is GetItem on the full key or
# Query on the partition key. PAY_PER_REQUEST: traffic is bursty (batch loads, then sparse runtime
# reads), so on-demand avoids idle provisioned capacity and needs no autoscaling bounds; the cost
# bound comes from the application's bounded concurrency and the budget alarm.
# Encryption: the DynamoDB AWS-owned key. ACCEPTED in the Phase 12 human gate (decision a); Phase 9
# human decision 12 covers only the QueryAudit table. Chosen for consistency with
# modules/serving-tables, which has no KMS input.
# PITR: on for the four durable tables (variable). Off by default for QuerySession: ACCEPTED in the
# Phase 12 human gate (decision b); Phase 11 human decision 7 covers only the job registry. The
# reasoning is the same: disposable state that expires by TTL.
# ResearcherMetricCache: Phase 9 human decision 3 (H2) reversed Phase 7 decision 2 and approved a
# "ResearcherMetricCache style" DynamoDB store for per-researcher, per-window metric, community,
# component, cross-community edge, and edge-support reads. That store is the five serving tables
# in modules/serving-tables (ResearcherMetrics, CollaborationGroups, MetricRankings,
# CoauthorEdgeSupport, ServingCatalog; scholarchain.storage.serving.ServingTables), which the
# Phase 9 Terraform defines. No separate table named ResearcherMetricCache exists in the code.

locals {
  definitions = {
    run_ledger = {
      name = var.table_names.run_ledger, pk = "runId", sk = "eventKey", ttl = null
      pitr = var.point_in_time_recovery_enabled
    }
    entity_link_cache = {
      name = var.table_names.entity_link_cache, pk = "sourceId", sk = "linkKey", ttl = null
      pitr = var.point_in_time_recovery_enabled
    }
    query_session = {
      name = var.table_names.query_session, pk = "sessionId", sk = "queryId", ttl = "expiresAt"
      pitr = var.query_session_point_in_time_recovery_enabled
    }
    evidence_bundle = {
      name = var.table_names.evidence_bundle, pk = "queryId", sk = "bundleId", ttl = null
      pitr = var.point_in_time_recovery_enabled
    }
    artifact_registry = {
      name = var.table_names.artifact_registry, pk = "runId", sk = "artifactKey", ttl = null
      pitr = var.point_in_time_recovery_enabled
    }
  }
}

resource "aws_dynamodb_table" "this" {
  for_each = local.definitions

  name                        = "${var.table_prefix}${each.value.name}"
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = each.value.pk
  range_key                   = each.value.sk
  deletion_protection_enabled = var.deletion_protection_enabled
  table_class                 = "STANDARD"
  stream_enabled              = false

  attribute {
    name = each.value.pk
    type = "S"
  }

  attribute {
    name = each.value.sk
    type = "S"
  }

  dynamic "ttl" {
    for_each = each.value.ttl == null ? [] : [each.value.ttl]
    content {
      attribute_name = ttl.value
      enabled        = true
    }
  }

  point_in_time_recovery {
    enabled = each.value.pitr
  }

  # AWS-owned key (enabled = false, no kms_key_arn). ACCEPTED in the Phase 12 human gate (decision a).
  server_side_encryption {
    enabled = false
  }

  tags = { Name = "${var.table_prefix}${each.value.name}", component = "operational-tables", table = each.key }

  lifecycle {
    precondition {
      condition     = length("${var.table_prefix}${each.value.name}") >= 3 && length("${var.table_prefix}${each.value.name}") <= 255
      error_message = "A DynamoDB table name must be 3-255 characters."
    }
  }
}

locals {
  arn = { for k, t in aws_dynamodb_table.this : k => t.arn }

  # Writes the application never makes on any operational table; an explicit Deny stops a later
  # Allow from opening them.
  deny_always = [
    "dynamodb:DeleteItem",
    "dynamodb:PartiQLDelete",
    "dynamodb:PartiQLInsert",
    "dynamodb:PartiQLSelect",
    "dynamodb:PartiQLUpdate",
    "dynamodb:Scan",
  ]
}

# ------------------------------------------------------------------ loader policy
# Code paths (modules/storage/.../items): RunLedgerTable.putAll -> BatchItemWriter -> BatchWriteItem;
# EntityLinkCacheTable create/replace/read -> PutItem (conditional), GetItem; ArtifactRegistryTable
# create/get -> PutItem (conditional), GetItem. RunLedger Query is the read-back of a run (R1).
data "aws_iam_policy_document" "loader" {
  statement {
    sid       = "RunLedgerAppend"
    effect    = "Allow"
    actions   = ["dynamodb:BatchWriteItem", "dynamodb:PutItem", "dynamodb:Query"]
    resources = [local.arn.run_ledger]
  }

  statement {
    sid       = "EntityLinkAndArtifactCreate"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query"]
    resources = [local.arn.entity_link_cache, local.arn.artifact_registry]
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = concat(local.deny_always, ["dynamodb:UpdateItem"])
    resources = values(local.arn)
  }

  statement {
    sid       = "DenyRuntimeTables"
    effect    = "Deny"
    actions   = ["dynamodb:*"]
    resources = [local.arn.query_session, local.arn.evidence_bundle]
  }
}

resource "aws_iam_policy" "loader" {
  name        = "${var.policy_name_prefix}operational-tables-loader"
  description = "ScholarChain loaders: append RunLedger; create and read EntityLinkCache and ArtifactRegistry; deny deletes, scans, PartiQL, and runtime tables."
  policy      = data.aws_iam_policy_document.loader.json
}

# ------------------------------------------------------------------ runtime policy
# QuerySessionTable: create (PutItem), update (UpdateItem), get, query. EvidenceBundleTable: create
# (bundle and pointer PutItem), update, read, query; EvidenceLookup: GetItem, Query. The runtime
# reads EntityLinkCache and ArtifactRegistry and never writes them, and never touches RunLedger.
data "aws_iam_policy_document" "runtime" {
  statement {
    sid       = "SessionAndEvidenceReadWrite"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:Query", "dynamodb:UpdateItem"]
    resources = [local.arn.query_session, local.arn.evidence_bundle]
  }

  statement {
    sid       = "LinkageAndLineageRead"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:Query"]
    resources = [local.arn.entity_link_cache, local.arn.artifact_registry]
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = concat(local.deny_always, ["dynamodb:BatchWriteItem"])
    resources = values(local.arn)
  }

  statement {
    sid       = "DenyLoaderOwnedWrites"
    effect    = "Deny"
    actions   = ["dynamodb:PutItem", "dynamodb:UpdateItem"]
    resources = [local.arn.entity_link_cache, local.arn.artifact_registry, local.arn.run_ledger]
  }
}

resource "aws_iam_policy" "runtime" {
  name        = "${var.policy_name_prefix}operational-tables-runtime"
  description = "ScholarChain runtime: QuerySession and EvidenceBundle read and write; EntityLinkCache and ArtifactRegistry read; deny deletes, scans, batch writes, PartiQL."
  policy      = data.aws_iam_policy_document.runtime.json
}

# ------------------------------------------------------------------ embedding ingestion policy
# services.embedding-ingestion writes only RunLedger (Phase 8 agent report: BatchWriteItem,
# PutItem; Query for the read-back).
data "aws_iam_policy_document" "ingestion" {
  statement {
    sid       = "RunLedgerAppend"
    effect    = "Allow"
    actions   = ["dynamodb:BatchWriteItem", "dynamodb:PutItem", "dynamodb:Query"]
    resources = [local.arn.run_ledger]
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = concat(local.deny_always, ["dynamodb:UpdateItem"])
    resources = values(local.arn)
  }
}

resource "aws_iam_policy" "ingestion" {
  name        = "${var.policy_name_prefix}operational-tables-ingestion"
  description = "ScholarChain embedding ingestion: append RunLedger only."
  policy      = data.aws_iam_policy_document.ingestion.json
}
