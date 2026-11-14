# S3 Vectors: the vector bucket and the five required indexes. Owner: infra-engineer.
# SECURITY CHANGE: the vector bucket policy and the IAM policies need human review in the plan.
#
# Specification (code): core storage.vector-bucket and storage.vector-indexes.<logical> (physical
# names, five fixed logical keys: modules/core/src/main/resources/scholarchain-defaults.conf);
# scholarchain.storage-loader.s3vectors.indexes.<logical> (vector-index-spec in
# modules/services/src/main/resources/scholarchain/services/embedding-ingestion-example.conf):
# dimension 1024, distance-metric cosine, data-type float32, non-filterable-keys [schema, textKey,
# textSha256, modelVersion, runId, snapshot, sourceKey, sourceVersion, chunkId]. The loader refuses
# to run unless GetIndex matches its configuration exactly, so these values must not drift.
#
# Every index attribute (dimension, metric, data type, metadata configuration) is immutable in the
# service: a change REPLACES the index and deletes its vectors. The plan review must reject any
# replacement of aws_s3vectors_index or aws_s3vectors_vector_bucket (scripts/plan.sh flags it).
#
# Encryption: sse_type AES256 (S3-managed) or aws:kms with the data CMK. The Phase 8 bucket was
# created with AES256, so the course environment keeps AES256 to import it without replacement.
# UNVERIFIED (provider 6.73.0 schema read locally; service behaviour not checked, aws-docs MCP not
# connected): whether changing encryption_configuration or tags in place is supported, and the
# s3vectors IAM action names below.

#
# Destroy protection: lifecycle.prevent_destroy must be a literal, so each resource exists twice and
# var.prevent_destroy selects one by count / for_each. Persistent environments use the
# "protected" blocks (prevent_destroy = true: Terraform refuses any plan that would destroy or
# replace them, also outside scripts/deploy.sh); ephemeral environments use "this" so the course
# cleanup can remove them. The mode is fixed per environment; switching an existing environment
# between modes changes resource addresses and needs reviewed 'moved' blocks.

locals {
  bucket     = one(concat(aws_s3vectors_vector_bucket.protected, aws_s3vectors_vector_bucket.this))
  indexes    = merge(aws_s3vectors_index.protected, aws_s3vectors_index.this)
  bucket_arn = local.bucket.vector_bucket_arn
  index_arns = [for i in local.indexes : i.index_arn]
  encryption = var.sse_type == "aws:kms" ? [{ sse_type = "aws:kms", kms_key_arn = var.kms_key_arn }] : [{ sse_type = "AES256", kms_key_arn = null }]
}

resource "aws_s3vectors_vector_bucket" "this" {
  count = var.prevent_destroy ? 0 : 1

  vector_bucket_name       = var.vector_bucket_name
  encryption_configuration = local.encryption
  force_destroy            = var.force_destroy
  tags                     = { component = "vectors" }

  lifecycle {
    precondition {
      condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.vector_bucket_name))
      error_message = "vector_bucket_name must be 3-63 of a-z 0-9 - (the rule scripts/cleanup.sh applies)."
    }
    precondition {
      condition     = var.sse_type != "aws:kms" || var.kms_key_arn != null
      error_message = "sse_type aws:kms needs kms_key_arn."
    }
  }
}

resource "aws_s3vectors_vector_bucket" "protected" {
  count = var.prevent_destroy ? 1 : 0

  vector_bucket_name       = var.vector_bucket_name
  encryption_configuration = local.encryption
  force_destroy            = false
  tags                     = { component = "vectors" }

  lifecycle {
    prevent_destroy = true

    precondition {
      condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.vector_bucket_name))
      error_message = "vector_bucket_name must be 3-63 of a-z 0-9 - (the rule scripts/cleanup.sh applies)."
    }
    precondition {
      condition     = var.sse_type != "aws:kms" || var.kms_key_arn != null
      error_message = "sse_type aws:kms needs kms_key_arn."
    }
  }
}

resource "aws_s3vectors_index" "this" {
  for_each = var.prevent_destroy ? {} : var.index_names

  vector_bucket_name = aws_s3vectors_vector_bucket.this[0].vector_bucket_name
  index_name         = each.value
  data_type          = var.index_spec.data_type
  dimension          = var.index_spec.dimension
  distance_metric    = var.index_spec.distance_metric

  metadata_configuration {
    non_filterable_metadata_keys = var.index_spec.non_filterable_keys
  }

  tags = { component = "vectors", logical_index = each.key }
}

resource "aws_s3vectors_index" "protected" {
  for_each = var.prevent_destroy ? var.index_names : {}

  vector_bucket_name = aws_s3vectors_vector_bucket.protected[0].vector_bucket_name
  index_name         = each.value
  data_type          = var.index_spec.data_type
  dimension          = var.index_spec.dimension
  distance_metric    = var.index_spec.distance_metric

  metadata_configuration {
    non_filterable_metadata_keys = var.index_spec.non_filterable_keys
  }

  tags = { component = "vectors", logical_index = each.key }

  lifecycle {
    prevent_destroy = true
  }
}


# ------------------------------------------------------------------ bucket policy
# Deny every data-plane write and every delete to principals other than the writer roles and the
# deployment role; the runtime reader can only query and get.
data "aws_iam_policy_document" "bucket" {
  statement {
    sid    = "DenyWritesExceptWriters"
    effect = "Deny"
    actions = [
      "s3vectors:PutVectors",
      "s3vectors:DeleteVectors",
    ]
    resources = concat([local.bucket_arn], local.index_arns)
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnNotEquals"
      variable = "aws:PrincipalArn"
      values   = var.writer_role_arns
    }
  }

  statement {
    sid    = "DenyStructureChangesExceptDeployer"
    effect = "Deny"
    actions = [
      "s3vectors:DeleteIndex",
      "s3vectors:DeleteVectorBucket",
      "s3vectors:CreateIndex",
      "s3vectors:PutVectorBucketPolicy",
      "s3vectors:DeleteVectorBucketPolicy",
    ]
    resources = concat([local.bucket_arn], local.index_arns)
    principals {
      type        = "AWS"
      identifiers = ["*"]
    }
    condition {
      test     = "ArnNotEquals"
      variable = "aws:PrincipalArn"
      values   = var.admin_principal_arns
    }
  }
}

resource "aws_s3vectors_vector_bucket_policy" "this" {
  count             = var.bucket_policy_enabled ? 1 : 0
  vector_bucket_arn = local.bucket_arn
  policy            = data.aws_iam_policy_document.bucket.json
}

# ------------------------------------------------------------------ IAM policies
# Writer (services.embedding-ingestion, Phase 8 agent report): GetIndex, GetVectors, PutVectors on
# the five indexes; GetVectorBucket on the bucket (preflight); QueryVectors for the smoke step.
data "aws_iam_policy_document" "writer" {
  statement {
    sid       = "VectorBucketRead"
    effect    = "Allow"
    actions   = ["s3vectors:GetVectorBucket", "s3vectors:ListIndexes"]
    resources = [local.bucket_arn]
  }

  statement {
    sid       = "IndexWrite"
    effect    = "Allow"
    actions   = ["s3vectors:GetIndex", "s3vectors:GetVectors", "s3vectors:PutVectors", "s3vectors:QueryVectors"]
    resources = local.index_arns
  }

  dynamic "statement" {
    for_each = var.sse_type == "aws:kms" ? [1] : []
    content {
      sid       = "VectorKms"
      effect    = "Allow"
      actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
      resources = [var.kms_key_arn]
    }
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = ["s3vectors:DeleteVectors", "s3vectors:DeleteIndex", "s3vectors:DeleteVectorBucket", "s3vectors:CreateIndex"]
    resources = concat([local.bucket_arn], local.index_arns)
  }
}

resource "aws_iam_policy" "writer" {
  name        = "${var.policy_name_prefix}vectors-writer"
  description = "ScholarChain embedding ingestion: read, put, and query vectors in the five indexes; no delete."
  policy      = data.aws_iam_policy_document.writer.json
}

# Runtime reader: QueryVectors (with GetVectors for returned metadata) and GetIndex
# (VectorChecks.verifyIndexes); no write.
data "aws_iam_policy_document" "reader" {
  statement {
    sid       = "IndexRead"
    effect    = "Allow"
    actions   = ["s3vectors:GetIndex", "s3vectors:GetVectors", "s3vectors:QueryVectors"]
    resources = local.index_arns
  }

  dynamic "statement" {
    for_each = var.sse_type == "aws:kms" ? [1] : []
    content {
      sid       = "VectorKmsDecrypt"
      effect    = "Allow"
      actions   = ["kms:Decrypt"]
      resources = [var.kms_key_arn]
    }
  }

  statement {
    sid       = "DenyWrites"
    effect    = "Deny"
    actions   = ["s3vectors:PutVectors", "s3vectors:DeleteVectors", "s3vectors:DeleteIndex", "s3vectors:DeleteVectorBucket", "s3vectors:CreateIndex"]
    resources = concat([local.bucket_arn], local.index_arns)
  }
}

resource "aws_iam_policy" "reader" {
  name        = "${var.policy_name_prefix}vectors-runtime-read"
  description = "ScholarChain runtime: query and get vectors in the five indexes; explicit deny of writes."
  policy      = data.aws_iam_policy_document.reader.json
}
