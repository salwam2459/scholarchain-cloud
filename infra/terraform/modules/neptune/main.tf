# Amazon Neptune (Serverless v2). Owner: infra-engineer.
# SECURITY CHANGE: IAM database authentication, the bulk-load role, and the data-plane policies need
# human review in the plan.
#
# Why Serverless v2: the graph is loaded in bounded batches and read by a low-traffic API; a
# provisioned instance would bill 24h for idle capacity. min_ncu/max_ncu bound cost and are
# variables (course 1..2.5, persistent per tfvars). One writer instance (db.serverless); readers are
# optional (reader_count) for persistent environments.
# Data plane (modules/storage/.../neptune/NeptuneData.scala, neptunedata SDK):
#   loader   StartLoaderJob, GetLoaderJobStatus (NeptuneBulkLoader); openCypher format
#   runtime  ExecuteOpenCypherQuery through AllowlistedGraphReader, read-only
# IAM auth is on; the runtime policy grants only read data actions and explicitly denies write,
# delete, reset, and loader actions. UNVERIFIED (aws-docs MCP not connected): whether
# neptune-db:connect is still required alongside the fine-grained data actions; it is NOT granted to
# the runtime because, as a legacy action, it may allow all data actions. If readiness then fails
# with AccessDenied, review before adding it.
# The bulk-load role is assumed by Neptune (rds.amazonaws.com) and reads only <root>/graph/ of the
# curated bucket (NeptuneManifestLoader stages under S3Zone.Graph).

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}
data "aws_region" "current" {}

locals {
  family       = "neptune${join(".", slice(split(".", var.engine_version), 0, 2))}"
  data_arn     = "arn:${data.aws_partition.current.partition}:neptune-db:${data.aws_region.current.region}:${data.aws_caller_identity.current.account_id}:${aws_neptune_cluster.this.cluster_resource_id}/*"
  identifier   = "${var.name_prefix}-graph"
  curated_arn  = "arn:${data.aws_partition.current.partition}:s3:::${var.curated_bucket_name}"
  graph_prefix = "${var.root_prefix}/graph/"
}

resource "aws_neptune_subnet_group" "this" {
  name       = local.identifier
  subnet_ids = var.subnet_ids
  tags       = { component = "neptune" }
}

resource "aws_neptune_cluster_parameter_group" "this" {
  name        = local.identifier
  family      = local.family
  description = "ScholarChain Neptune cluster parameters"

  parameter {
    name  = "neptune_enable_audit_log"
    value = "1"
  }

  # Server-side bound on every query (milliseconds); the application's own deadlines are lower.
  parameter {
    name  = "neptune_query_timeout"
    value = tostring(var.query_timeout_ms)
  }

  tags = { component = "neptune" }
}

resource "aws_iam_role" "bulk_load" {
  name                 = "${var.name_prefix}-neptune-bulk-load"
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "rds.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = { StringEquals = { "aws:SourceAccount" = data.aws_caller_identity.current.account_id } }
    }]
  })
  tags = { component = "neptune" }
}

resource "aws_iam_role_policy" "bulk_load" {
  name = "graph-staging-read"
  role = aws_iam_role.bulk_load.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "ListGraphPrefix"
        Effect    = "Allow"
        Action    = ["s3:ListBucket", "s3:GetBucketLocation"]
        Resource  = local.curated_arn
        Condition = { StringLike = { "s3:prefix" = ["${local.graph_prefix}*"] } }
      },
      {
        Sid      = "ReadGraphObjects"
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${local.curated_arn}/${local.graph_prefix}*"
      },
      {
        Sid      = "DecryptLake"
        Effect   = "Allow"
        Action   = ["kms:Decrypt"]
        Resource = var.kms_key_arn
      },
    ]
  })
}

# Created before the cluster so Neptune writes the audit export into a log group with retention
# and the logs CMK, instead of creating an unencrypted, never-expiring one itself.
resource "aws_cloudwatch_log_group" "audit" {
  name              = "/aws/neptune/${local.identifier}/audit"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.logs_kms_key_arn
  tags              = { component = "neptune" }
}

resource "aws_neptune_cluster" "this" {
  cluster_identifier                   = local.identifier
  engine                               = "neptune"
  engine_version                       = var.engine_version
  neptune_subnet_group_name            = aws_neptune_subnet_group.this.name
  neptune_cluster_parameter_group_name = aws_neptune_cluster_parameter_group.this.name
  vpc_security_group_ids               = [var.security_group_id]
  port                                 = var.port
  iam_database_authentication_enabled  = true
  storage_encrypted                    = true
  kms_key_arn                          = var.kms_key_arn
  backup_retention_period              = var.backup_retention_days
  preferred_backup_window              = "07:00-08:00"
  deletion_protection                  = var.deletion_protection
  skip_final_snapshot                  = var.skip_final_snapshot
  final_snapshot_identifier            = var.skip_final_snapshot ? null : "${local.identifier}-final"
  apply_immediately                    = var.apply_immediately
  iam_roles                            = [aws_iam_role.bulk_load.arn]
  enable_cloudwatch_logs_exports       = ["audit"]

  serverless_v2_scaling_configuration {
    min_capacity = var.min_ncu
    max_capacity = var.max_ncu
  }

  tags = { component = "neptune" }

  depends_on = [aws_cloudwatch_log_group.audit]

  lifecycle {
    precondition {
      condition     = var.max_ncu >= var.min_ncu
      error_message = "max_ncu must be >= min_ncu."
    }
  }
}

resource "aws_neptune_cluster_instance" "this" {
  count = 1 + var.reader_count

  identifier                   = "${local.identifier}-${count.index}"
  cluster_identifier           = aws_neptune_cluster.this.id
  instance_class               = "db.serverless"
  engine                       = "neptune"
  neptune_subnet_group_name    = aws_neptune_subnet_group.this.name
  publicly_accessible          = false
  auto_minor_version_upgrade   = true
  apply_immediately            = var.apply_immediately
  preferred_maintenance_window = "sun:08:00-sun:09:00"
  tags                         = { component = "neptune" }
}

# ------------------------------------------------------------------ data-plane policies
data "aws_iam_policy_document" "runtime_read" {
  statement {
    sid       = "GraphReadOnly"
    effect    = "Allow"
    actions   = ["neptune-db:ReadDataViaQuery", "neptune-db:GetQueryStatus"]
    resources = [local.data_arn]
  }

  statement {
    sid    = "DenyGraphWrites"
    effect = "Deny"
    actions = [
      "neptune-db:WriteDataViaQuery",
      "neptune-db:DeleteDataViaQuery",
      "neptune-db:ResetDatabase",
      "neptune-db:StartLoaderJob",
      "neptune-db:CancelLoaderJob",
      "neptune-db:CancelQuery",
      "neptune-db:StartMLDataProcessingJob",
      "neptune-db:StartMLModelTrainingJob",
      "neptune-db:StartMLModelTransformJob",
      "neptune-db:DeleteStatistics",
      "neptune-db:ManageStatistics",
    ]
    resources = [local.data_arn]
  }
}

resource "aws_iam_policy" "runtime_read" {
  name        = "${var.policy_name_prefix}neptune-runtime-read"
  description = "ScholarChain runtime: read-only openCypher on the Neptune cluster; explicit deny of writes, deletes, reset, and bulk load."
  policy      = data.aws_iam_policy_document.runtime_read.json
}

data "aws_iam_policy_document" "loader" {
  statement {
    sid       = "BulkLoad"
    effect    = "Allow"
    actions   = ["neptune-db:StartLoaderJob", "neptune-db:GetLoaderJobStatus", "neptune-db:ReadDataViaQuery"]
    resources = [local.data_arn]
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = ["neptune-db:ResetDatabase", "neptune-db:DeleteDataViaQuery", "neptune-db:CancelLoaderJob"]
    resources = [local.data_arn]
  }
}

resource "aws_iam_policy" "loader" {
  name        = "${var.policy_name_prefix}neptune-loader"
  description = "ScholarChain Neptune loader: StartLoaderJob and GetLoaderJobStatus; explicit deny of reset and delete."
  policy      = data.aws_iam_policy_document.loader.json
}
