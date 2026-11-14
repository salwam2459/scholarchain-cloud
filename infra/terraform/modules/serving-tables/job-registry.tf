# DynamoDB job and idempotency registry and its query-service policy (Phase 11 repair R3, human
# decision: a durable registry shared by every ECS task). Owner: infra-engineer.
# SECURITY CHANGE: requires human review of this file and of the plan's IAM diff.
#
# Specification: modules/storage/docs/job-registry.md (owner storage-engineer) and
# scholarchain.storage.jobs.ItemStoreJobRegistry.
#   - deployed name = table_prefix + job_registry_table_name (core storage.dynamodb-table-prefix +
#     scholarchain.storage-loader.job-registry.table; the services example uses "JobRegistry")
#   - partition key pk (S, HASH), sort key sk (S, RANGE); no other attribute declared
#   - PAY_PER_REQUEST (request-driven, bursty traffic; no provisioned capacity to bound)
#   - no GSI, no LSI, no stream
#   - TTL enabled on expiresAt (Number, epoch seconds). Both item kinds (idempotency bindings and
#     job records) are disposable runtime state; the durable query record lives in QuerySession,
#     EvidenceBundle, and QueryAudit. TTL deletion is lazy, so the registry code treats
#     expiresAt <= now as absent. TTL deletes are done by the DynamoDB service and need no caller
#     permission.
#   - server-side encryption with the DynamoDB AWS-owned key, hard-wired like the other six tables
#     (Phase 9 human decision 8); no KMS input and no KMS IAM statement
#   - deletion protection: variable job_registry_deletion_protection_enabled, default true, the
#     same default as the serving tables (the table holds in-flight idempotency state; removing it
#     is a human cleanup step)
#   - point-in-time recovery: variable job_registry_point_in_time_recovery_enabled, DEFAULT FALSE.
#     Decision (infra, Phase 11 R3, the spec leaves it to infra): the data is disposable and
#     expires within job-retention-seconds, so a restore would only resurrect expired or stale
#     bindings; PITR would add continuous-backup cost for no recovery value. A human may turn it on
#     per environment.
#
# Why this module: like QueryAudit, the table shares the table prefix, the encryption choice, the
# tags, and the human review unit with the serving tables. It is a separate resource (TTL, a
# different access pattern) and a separate IAM policy.
#
# IAM (the query-service ECS task role only; the loader role gets nothing on this table):
#   - Allow dynamodb:GetItem, dynamodb:PutItem, dynamodb:UpdateItem on this one table ARN. No
#     index/* ARN (the table has no index); no wildcard.
#   - Explicit Deny of dynamodb:DeleteItem, dynamodb:BatchWriteItem, dynamodb:Scan,
#     dynamodb:Query, dynamodb:PartiQLInsert, dynamodb:PartiQLUpdate, dynamodb:PartiQLDelete and
#     dynamodb:PartiQLSelect on this table ARN, so a later Allow cannot open a delete, batch,
#     scan, query, or PartiQL path. UNVERIFIED in Phase 11 (aws-docs MCP did not connect): the
#     action names were not re-checked against
#     https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazondynamodb.html
#   - ACCEPTED RESIDUAL RISK (the same as QueryAudit, Phase 9 human decision 7): every write's
#     condition expression (attribute_not_exists(pk) on claim and create; observed jobId,
#     bindingState, expiresAt on take-over; version and status on transition; ACTIVE binding on
#     release) is enforced by ItemStoreJobRegistry and its tests, NOT by IAM. IAM has no condition
#     key that requires a ConditionExpression, so a compromised task role could overwrite or
#     update registry items unconditionally. Impact is bounded to disposable runtime state that
#     expires by TTL.
#   - ROLE: no ECS task role exists in Terraform yet (Phase 12 creates the ECS services). The
#     module therefore always creates the managed policy and outputs its ARN and JSON
#     (job_registry_policy_arn, job_registry_policy_json) for Phase 12 to attach, and attaches it
#     only when job_registry_role_name is set. It must not be the loader role.
#
# Service limits the registry code relies on (from the storage spec; UNVERIFIED in Phase 11, the
# aws-docs MCP server did not connect): item size 400 KB (max-payload-bytes <= 393216), partition
# key length 2048 bytes (max-id-bytes <= 1024), TTL deletion is lazy (reads ignore expired items).
# Re-verify against
# https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html and
# https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html before the plan.
#
# The table is stateful. Renaming it (prefix or configured name) REPLACES it; deletion protection
# makes such an apply fail, and the plan review must reject any replacement of this resource.

locals {
  job_registry_table_name = "${var.table_prefix}${var.job_registry_table_name}"
}

resource "aws_dynamodb_table" "job_registry" {
  name                        = local.job_registry_table_name
  billing_mode                = "PAY_PER_REQUEST"
  hash_key                    = "pk"
  range_key                   = "sk"
  deletion_protection_enabled = var.job_registry_deletion_protection_enabled
  table_class                 = "STANDARD"
  stream_enabled              = false

  attribute {
    name = "pk"
    type = "S"
  }

  attribute {
    name = "sk"
    type = "S"
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }

  point_in_time_recovery {
    enabled = var.job_registry_point_in_time_recovery_enabled
  }

  # Human decision 8: AWS-owned key (see the same block in main.tf).
  server_side_encryption {
    enabled = false
  }

  tags = merge(local.common_tags, {
    Name      = local.job_registry_table_name
    component = "job-registry"
  })

  lifecycle {
    precondition {
      condition     = length(local.job_registry_table_name) >= 3 && length(local.job_registry_table_name) <= 255
      error_message = "A DynamoDB table name must be 3-255 characters: ${local.job_registry_table_name}"
    }

    precondition {
      condition = !contains(
        concat(values(var.table_names), [var.query_audit_table_name]),
        var.job_registry_table_name
      )
      error_message = "job_registry_table_name must differ from every serving table name and from query_audit_table_name."
    }
  }
}

data "aws_iam_policy_document" "job_registry" {
  statement {
    sid       = "JobRegistryConditionalReadWrite"
    effect    = "Allow"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:UpdateItem"]
    resources = [aws_dynamodb_table.job_registry.arn]
  }

  # An explicit Deny wins over any Allow in the same account.
  statement {
    sid    = "JobRegistryDenyOtherDataAccess"
    effect = "Deny"
    actions = [
      "dynamodb:BatchWriteItem",
      "dynamodb:DeleteItem",
      "dynamodb:PartiQLDelete",
      "dynamodb:PartiQLInsert",
      "dynamodb:PartiQLSelect",
      "dynamodb:PartiQLUpdate",
      "dynamodb:Query",
      "dynamodb:Scan",
    ]
    resources = [aws_dynamodb_table.job_registry.arn]
  }
}

resource "aws_iam_policy" "job_registry" {
  name        = "${var.policy_name_prefix}job-registry-query-service"
  description = "ScholarChain query service: GetItem, PutItem, and UpdateItem (conditions enforced by application) on the job registry table; explicit Deny of delete, batch, scan, query, and PartiQL."
  policy      = data.aws_iam_policy_document.job_registry.json
  tags        = merge(local.common_tags, { component = "job-registry" })
}

resource "aws_iam_role_policy_attachment" "job_registry" {
  count = var.job_registry_role_name == null ? 0 : 1

  role       = var.job_registry_role_name
  policy_arn = aws_iam_policy.job_registry.arn

  lifecycle {
    precondition {
      condition     = var.job_registry_role_name != var.loader_role_name
      error_message = "The job registry policy must not be attached to the loader role."
    }
  }
}
