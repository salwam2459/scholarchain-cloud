# Remote-state bootstrap: the S3 bucket and KMS key that hold every environment's Terraform state.
# Owner: infra-engineer. Applied ONCE by the human (it cannot store its own state remotely before it
# exists); its local terraform.tfstate stays on the human's machine (gitignored) or is migrated into
# the bucket afterwards with 'terraform init -migrate-state' by the human.
# SECURITY CHANGE: bucket policy and key policy need human review.
#
# Locking: S3 native lock files (use_lockfile = true in each backend.hcl, Terraform >= 1.10), so no
# DynamoDB lock table is needed. The bucket is versioned so a corrupted state can be restored.

terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
  }
}

variable "aws_region" {
  description = "Region of the state bucket."
  type        = string
}

variable "expected_account_id" {
  description = "Account the credentials must resolve to (TF_VAR_expected_account_id)."
  type        = string

  validation {
    condition     = can(regex("^[0-9]{12}$", var.expected_account_id))
    error_message = "expected_account_id must be 12 digits."
  }
}

variable "state_bucket_name" {
  description = "Globally unique state bucket name (TF_VAR_state_bucket_name)."
  type        = string
}

variable "tags" {
  description = "Required tags: course, project, environment, owner, expiration."
  type        = map(string)
}

provider "aws" {
  region              = var.aws_region
  allowed_account_ids = [var.expected_account_id]
  default_tags {
    tags = merge(var.tags, { "managed-by" = "terraform", component = "tfstate" })
  }
}

data "aws_partition" "current" {}

resource "aws_kms_key" "state" {
  description             = "ScholarChain Terraform state"
  enable_key_rotation     = true
  deletion_window_in_days = 30
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "AccountAdministration"
      Effect    = "Allow"
      Principal = { AWS = "arn:${data.aws_partition.current.partition}:iam::${var.expected_account_id}:root" }
      Action    = "kms:*"
      Resource  = "*"
    }]
  })
}

resource "aws_kms_alias" "state" {
  name          = "alias/scholarchain-tfstate"
  target_key_id = aws_kms_key.state.key_id
}

resource "aws_s3_bucket" "state" {
  bucket        = var.state_bucket_name
  force_destroy = false

  lifecycle {
    prevent_destroy = true
  }
}

resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = aws_s3_bucket.state.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}

resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.state.arn
    }
    bucket_key_enabled = true
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "state" {
  bucket = aws_s3_bucket.state.id
  rule {
    id     = "keep-state-history-bounded"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 90
    }
    abort_incomplete_multipart_upload {
      days_after_initiation = 7
    }
  }
  depends_on = [aws_s3_bucket_versioning.state]
}

resource "aws_s3_bucket_policy" "state" {
  bucket = aws_s3_bucket.state.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "DenyInsecureTransport"
      Effect    = "Deny"
      Principal = "*"
      Action    = "s3:*"
      Resource  = [aws_s3_bucket.state.arn, "${aws_s3_bucket.state.arn}/*"]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
  depends_on = [aws_s3_bucket_public_access_block.state]
}

output "state_bucket" {
  description = "State bucket for backend.hcl."
  value       = aws_s3_bucket.state.bucket
}

output "state_kms_alias" {
  description = "KMS alias for backend.hcl kms_key_id."
  value       = aws_kms_alias.state.name
}
