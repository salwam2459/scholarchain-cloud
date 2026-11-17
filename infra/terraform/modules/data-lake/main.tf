# Data lake buckets. Owner: infra-engineer.
# SECURITY CHANGE: bucket policies and encryption need human review in the plan.
#
# Buckets and zones (zones are code-defined prefixes, scholarchain.storage.objects.S3Zone, under
# the configured root prefix scholarchain.storage-loader.s3.root-prefix):
#   raw        core storage.raw-bucket: <root>/raw/ (acquired datasets) and the EMR input staging
#              prefix used by scripts/run-bounded-pipeline.sh (RAW_S3_URI)
#   curated    core storage.curated-bucket: <root>/curated/ (Hadoop and ER outputs), <root>/graph/
#              (Spark tables, Neptune staging), <root>/semantic-context/ (RAG text referenced from
#              vector metadata), <root>/reports/ (manifests, embedding checkpoints), <root>/logs/
#   artifacts  job jars, EMR bootstrap actions, Step Functions inputs (ARTIFACTS_S3_URI); infra only
#   logs       EMR logs, ALB access logs, S3 server access logs, VPC flow logs; infra only. SSE-S3,
#              because ALB access logs and S3 server access logging cannot write to an SSE-KMS
#              default-encrypted target.
# Every bucket: public access block (all four), BucketOwnerEnforced, TLS-only policy, lifecycle
# rules (abort incomplete uploads; expire noncurrent versions; expire logs), force_destroy only in
# cleanup mode. raw, curated, and artifacts use SSE-KMS with the data CMK and S3 Bucket Keys.

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}
data "aws_elb_service_account" "this" {}

locals {
  kms_buckets = {
    raw       = var.bucket_names.raw
    curated   = var.bucket_names.curated
    artifacts = var.bucket_names.artifacts
  }
  all_buckets = merge(local.kms_buckets, { logs = var.bucket_names.logs })
  account_id  = data.aws_caller_identity.current.account_id
  partition   = data.aws_partition.current.partition
  logs_arn    = "arn:${local.partition}:s3:::${var.bucket_names.logs}"
}

resource "aws_s3_bucket" "this" {
  for_each      = local.all_buckets
  bucket        = each.value
  force_destroy = var.force_destroy
  tags          = { Name = each.value, component = "data-lake", zone = each.key }

  lifecycle {
    precondition {
      condition     = can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", each.value))
      error_message = "Bucket name ${each.value} is not a valid S3 bucket name."
    }
  }
}

resource "aws_s3_bucket_public_access_block" "this" {
  for_each                = aws_s3_bucket.this
  bucket                  = each.value.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "this" {
  for_each = aws_s3_bucket.this
  bucket   = each.value.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "kms" {
  for_each = local.kms_buckets
  bucket   = aws_s3_bucket.this[each.key].id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = var.kms_key_arn
    }
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "logs" {
  bucket = aws_s3_bucket.this["logs"].id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_versioning" "this" {
  for_each = aws_s3_bucket.this
  bucket   = each.value.id
  versioning_configuration {
    # "Disabled" is valid only for a bucket that was never versioned (new buckets and the Phase 8
    # curated bucket). Once Enabled, versioning can only be Suspended: turning a true into false
    # later is a reviewed change to "Suspended", not a tfvars flip.
    status = lookup(var.versioning, each.key, false) ? "Enabled" : "Disabled"
  }
}

resource "aws_s3_bucket_logging" "this" {
  for_each      = local.kms_buckets
  bucket        = aws_s3_bucket.this[each.key].id
  target_bucket = aws_s3_bucket.this["logs"].id
  target_prefix = "s3-access/${each.value}/"
}

resource "aws_s3_bucket_lifecycle_configuration" "data" {
  for_each = local.kms_buckets
  bucket   = aws_s3_bucket.this[each.key].id

  rule {
    id     = "abort-incomplete-multipart"
    status = "Enabled"
    filter {}
    abort_incomplete_multipart_upload {
      days_after_initiation = var.abort_multipart_days
    }
  }

  rule {
    id     = "expire-noncurrent-versions"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = var.noncurrent_version_days
    }
  }

  dynamic "rule" {
    for_each = each.key == "curated" ? [1] : []
    content {
      id     = "expire-application-logs"
      status = "Enabled"
      filter {
        prefix = "${var.root_prefix}/logs/"
      }
      expiration {
        days = var.log_retention_days
      }
    }
  }

  depends_on = [aws_s3_bucket_versioning.this]
}

resource "aws_s3_bucket_lifecycle_configuration" "logs" {
  bucket = aws_s3_bucket.this["logs"].id

  rule {
    id     = "expire-logs"
    status = "Enabled"
    filter {}
    expiration {
      days = var.log_retention_days
    }
    noncurrent_version_expiration {
      noncurrent_days = 1
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = var.abort_multipart_days
    }
  }

  depends_on = [aws_s3_bucket_versioning.this]
}

# ------------------------------------------------------------------ bucket policies
data "aws_iam_policy_document" "tls_only" {
  for_each = local.kms_buckets

  statement {
    sid     = "DenyInsecureTransport"
    effect  = "Deny"
    actions = ["s3:*"]
    resources = [
      "arn:${local.partition}:s3:::${each.value}",
      "arn:${local.partition}:s3:::${each.value}/*",
    ]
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

  # Denies a write (PutObject, CopyObject, CreateMultipartUpload) only when it explicitly sends an
  # x-amz-server-side-encryption header whose value is not exactly "aws:kms", for example AES256
  # (SSE-S3) or aws:kms:dsse (DSSE-KMS). Both conditions are ANDed: Null = false means the header is
  # present, StringNotEquals means its value differs. Allowed: no header (bucket default encryption
  # applies: SSE-KMS with the data CMK and an S3 Bucket Key) and an explicit aws:kms header. UploadPart
  # and CompleteMultipartUpload carry no such header and are not denied. Residual risk: the key ID is
  # not restricted, so an explicit aws:kms header naming another key (or the aws/s3 managed key) is
  # accepted. A key-ID restriction is possible without denying headerless writes (a separate Deny
  # pairing Null s3:x-amz-server-side-encryption = false with a key-ID check), but by human decision
  # in Phase 14 it was deliberately not added.
  statement {
    sid       = "DenyOtherEncryption"
    effect    = "Deny"
    actions   = ["s3:PutObject"]
    resources = ["arn:${local.partition}:s3:::${each.value}/*"]
    principals {
      type        = "*"
      identifiers = ["*"]
    }
    condition {
      test     = "StringNotEquals"
      variable = "s3:x-amz-server-side-encryption"
      values   = ["aws:kms"]
    }
    condition {
      test     = "Null"
      variable = "s3:x-amz-server-side-encryption"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "data" {
  for_each = local.kms_buckets
  bucket   = aws_s3_bucket.this[each.key].id
  policy   = data.aws_iam_policy_document.tls_only[each.key].json

  depends_on = [aws_s3_bucket_public_access_block.this]
}

data "aws_iam_policy_document" "logs" {
  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [local.logs_arn, "${local.logs_arn}/*"]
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

  statement {
    sid       = "S3ServerAccessLogs"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${local.logs_arn}/s3-access/*"]
    principals {
      type        = "Service"
      identifiers = ["logging.s3.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }

  # ALB access logs: the Regional ELB account (looked up, not hardcoded).
  statement {
    sid       = "AlbAccessLogs"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${local.logs_arn}/alb/AWSLogs/${local.account_id}/*"]
    principals {
      type        = "AWS"
      identifiers = [data.aws_elb_service_account.this.arn]
    }
  }

  statement {
    sid       = "VpcFlowLogsWrite"
    effect    = "Allow"
    actions   = ["s3:PutObject"]
    resources = ["${local.logs_arn}/vpc-flow-logs/AWSLogs/${local.account_id}/*"]
    principals {
      type        = "Service"
      identifiers = ["delivery.logs.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }

  statement {
    sid       = "VpcFlowLogsAcl"
    effect    = "Allow"
    actions   = ["s3:GetBucketAcl"]
    resources = [local.logs_arn]
    principals {
      type        = "Service"
      identifiers = ["delivery.logs.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

resource "aws_s3_bucket_policy" "logs" {
  bucket = aws_s3_bucket.this["logs"].id
  policy = data.aws_iam_policy_document.logs.json

  depends_on = [aws_s3_bucket_public_access_block.this]
}
