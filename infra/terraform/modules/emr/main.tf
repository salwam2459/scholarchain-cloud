# Amazon EMR 7.x (Hadoop and Spark). Owner: infra-engineer.
# SECURITY CHANGE: EMR roles, security groups, and the security configuration need human review.
#
# Two ways to get a cluster, both from the same definition (local.cluster):
#   transient (default, course)  Step Functions RunJobFlow with the parameters in the
#                                run_job_flow_parameters output (modules/workflow); the state
#                                machine terminates the cluster on success and on every failure a
#                                state catches. If the execution is aborted or Step Functions
#                                cannot run the Catch, the cluster stops through idle
#                                auto-termination and the max-lifetime halt (see modules/workflow).
#   long-running (cluster_enabled = true)  aws_emr_cluster below, for scripts/run-bounded-pipeline.sh,
#                                which needs an EXISTING WAITING cluster with: instance groups,
#                                managed scaling MaximumCapacityUnits + 1 (the primary, which
#                                managed scaling does not count) <= EMR_MAX_INSTANCES, idle
#                                auto-termination, no termination protection, a release label equal to
#                                EMR_RELEASE_LABEL, and the bootstrap max-lifetime halt. Every one of
#                                those is set here.
# Release: EMR 7.x runs Spark 3.5.x on Scala 2.12 and Corretto 17, matching project/Versions.scala
# (spark 3.5.6 Provided, scala212 2.12.18, javaRelease 17) and CLAUDE.md. The label is a required
# variable; UNVERIFIED (aws-docs MCP not connected) which exact Spark and Hadoop patch a given 7.x
# label ships.
# Capacity: primary 1 + core on-demand (HDFS and the Spark driver live there, so they are never
# Spot); optional task group on Spot (spot_task_enabled). Managed scaling counts core and task units
# only (see local.cluster): with core_count = 1 its minimum holds 2 core nodes. Spot failure handling: task nodes
# hold no HDFS blocks, YARN re-runs lost containers, the Spark job uses checkpoint-interval = 1
# (scripts/lib/pipeline-common.sh refuses anything else on EMR), and managed scaling is capped by
# max_capacity_units so a Spot reclaim never adds on-demand capacity beyond the bound.

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  partition     = data.aws_partition.current.partition
  account_id    = data.aws_caller_identity.current.account_id
  name          = "${var.name_prefix}-emr"
  raw_arn       = "arn:${local.partition}:s3:::${var.bucket_names.raw}"
  curated_arn   = "arn:${local.partition}:s3:::${var.bucket_names.curated}"
  artifacts_arn = "arn:${local.partition}:s3:::${var.bucket_names.artifacts}"
  logs_arn      = "arn:${local.partition}:s3:::${var.bucket_names.logs}"
  log_uri       = "s3://${var.bucket_names.logs}/emr/"
  bootstrap_key = "emr/bootstrap/max-lifetime.sh"
  emr_tag       = { "for-use-with-amazon-emr-managed-policies" = "true" }
}

# ------------------------------------------------------------------ security groups (EMR managed)
resource "aws_security_group" "primary" {
  name                   = "${local.name}-primary"
  description            = "EMR managed: primary node"
  vpc_id                 = var.vpc_id
  revoke_rules_on_delete = true
  tags                   = merge(local.emr_tag, { Name = "${local.name}-primary", component = "emr" })
}

resource "aws_security_group" "core" {
  name                   = "${local.name}-core"
  description            = "EMR managed: core and task nodes"
  vpc_id                 = var.vpc_id
  revoke_rules_on_delete = true
  tags                   = merge(local.emr_tag, { Name = "${local.name}-core", component = "emr" })
}

resource "aws_security_group" "service_access" {
  name                   = "${local.name}-service-access"
  description            = "EMR managed: service access for clusters in private subnets"
  vpc_id                 = var.vpc_id
  revoke_rules_on_delete = true
  tags                   = merge(local.emr_tag, { Name = "${local.name}-service-access", component = "emr" })
}

# Intra-cluster traffic. EMR adds ingress rules to these groups automatically when a cluster
# launches with them as emr_managed_master_security_group and emr_managed_slave_security_group:
# full TCP, UDP, and ICMP between primary and core (and each group to itself), plus TCP 8443 from
# the service access group into both. That ingress is not in this module and must not be
# duplicated here. The Phase 15 live check of the deployed security groups found no egress beyond
# this module's own rules (an observation, not a documented AWS guarantee), so the intra-cluster
# egress is declared here by the intra_cluster rules below: security group to security group
# only, TCP and UDP 0-65535, between primary and core and each group to itself. Other outbound
# rules, such as nodes_https, are declared separately.
locals {
  emr_intra_cluster_pairs = {
    primary_to_core = {
      from        = aws_security_group.primary.id
      to          = aws_security_group.core.id
      description = "primary to core and task nodes"
    }
    core_to_primary = {
      from        = aws_security_group.core.id
      to          = aws_security_group.primary.id
      description = "core and task nodes to primary"
    }
    core_to_core = {
      from        = aws_security_group.core.id
      to          = aws_security_group.core.id
      description = "core and task nodes to each other"
    }
    primary_to_primary = {
      from        = aws_security_group.primary.id
      to          = aws_security_group.primary.id
      description = "primary to itself"
    }
  }
  # One rule per (protocol, pair); keys are <pair>_<protocol>, for example primary_to_core_tcp.
  emr_intra_cluster_egress = merge([
    for protocol in ["tcp", "udp"] : {
      for pair, rule in local.emr_intra_cluster_pairs :
      "${pair}_${protocol}" => merge(rule, { protocol = protocol })
    }
  ]...)
}

resource "aws_vpc_security_group_egress_rule" "intra_cluster" {
  for_each                     = local.emr_intra_cluster_egress
  security_group_id            = each.value.from
  description                  = "EMR intra-cluster egress: ${each.value.description} (${upper(each.value.protocol)} 0-65535)"
  referenced_security_group_id = each.value.to
  from_port                    = 0
  to_port                      = 65535
  ip_protocol                  = each.value.protocol
}

# Service access for clusters in private subnets. This module declares: 9443 ingress on the
# service access group from the primary (service_access_from_primary), 9443 egress from the
# primary to the service access group (primary_to_service_access), and 8443 egress from the
# service access group to the primary and core nodes (service_access_to). EMR adds the matching
# 8443 ingress on the primary and core groups itself.
resource "aws_vpc_security_group_ingress_rule" "service_access_from_primary" {
  security_group_id            = aws_security_group.service_access.id
  description                  = "EMR service access 9443 from the primary node"
  referenced_security_group_id = aws_security_group.primary.id
  from_port                    = 9443
  to_port                      = 9443
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "primary_to_service_access" {
  security_group_id            = aws_security_group.primary.id
  description                  = "EMR primary 9443 egress to the service access group"
  referenced_security_group_id = aws_security_group.service_access.id
  from_port                    = 9443
  to_port                      = 9443
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "service_access_to" {
  for_each = {
    primary = aws_security_group.primary.id
    core    = aws_security_group.core.id
  }
  security_group_id            = aws_security_group.service_access.id
  description                  = "EMR service access 8443 to the ${each.key} nodes"
  referenced_security_group_id = each.value
  from_port                    = 8443
  to_port                      = 8443
  ip_protocol                  = "tcp"
}

# Nodes reach S3 (gateway endpoint), the EMR control plane, and package mirrors over HTTPS.
resource "aws_vpc_security_group_egress_rule" "nodes_https" {
  for_each = {
    primary = aws_security_group.primary.id
    core    = aws_security_group.core.id
  }
  security_group_id = each.value
  description       = "EMR ${each.key} HTTPS egress (S3, EMR, endpoints)"
  cidr_ipv4         = "0.0.0.0/0"
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "endpoints_from_emr" {
  for_each = {
    emr_primary = aws_security_group.primary.id
    emr_core    = aws_security_group.core.id
  }
  security_group_id            = var.endpoints_security_group_id
  description                  = "HTTPS from ${each.key}"
  referenced_security_group_id = each.value
  from_port                    = 443
  to_port                      = 443
  ip_protocol                  = "tcp"
}

# ------------------------------------------------------------------ IAM: service role
resource "aws_iam_role" "service" {
  name                 = "${local.name}-service"
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "elasticmapreduce.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = { StringEquals = { "aws:SourceAccount" = local.account_id } }
    }]
  })
  tags = { component = "emr" }
}

# AWS-managed v2 policy: acts only on resources tagged for-use-with-amazon-emr-managed-policies,
# which the network module sets on the app subnets and route tables and this module on its groups.
resource "aws_iam_role_policy_attachment" "service_v2" {
  role       = aws_iam_role.service.name
  policy_arn = "arn:${local.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2"
}

resource "aws_iam_role_policy" "service_extra" {
  name = "pass-instance-role-and-ebs-key"
  role = aws_iam_role.service.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid       = "PassInstanceRole"
        Effect    = "Allow"
        Action    = "iam:PassRole"
        Resource  = aws_iam_role.instance.arn
        Condition = { StringEquals = { "iam:PassedToService" = "ec2.amazonaws.com" } }
      },
      {
        Sid      = "EbsEncryptionKey"
        Effect   = "Allow"
        Action   = ["kms:CreateGrant", "kms:Decrypt", "kms:DescribeKey", "kms:Encrypt", "kms:GenerateDataKeyWithoutPlaintext", "kms:ReEncrypt*"]
        Resource = var.kms_key_arn
      },
    ]
  })
}

# Managed scaling runs under the service role; no separate autoscaling role is created (that role
# is only for the legacy custom automatic scaling policies, which are not used).

# ------------------------------------------------------------------ IAM: instance profile
resource "aws_iam_role" "instance" {
  name                 = "${local.name}-instance"
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "ec2.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
  tags = { component = "emr" }
}

data "aws_iam_policy_document" "instance" {
  statement {
    sid       = "ListBuckets"
    effect    = "Allow"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.raw_arn, local.curated_arn, local.artifacts_arn]
  }

  statement {
    sid       = "ReadInputsAndArtifacts"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = concat(["${local.artifacts_arn}/*"], [for p in var.input_prefixes : "${local.raw_arn}/${p}*"])
  }

  # Hadoop and Spark output committers write, read back, and remove their own _temporary objects,
  # so delete is granted on the run-scoped output prefixes only.
  statement {
    sid       = "ReadWriteOutputs"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload", "s3:ListMultipartUploadParts"]
    resources = [for p in var.output_prefixes : "${local.curated_arn}/${p}*"]
  }

  statement {
    sid       = "WriteClusterLogs"
    effect    = "Allow"
    actions   = ["s3:PutObject", "s3:GetObject"]
    resources = ["${local.logs_arn}/emr/*"]
  }

  statement {
    sid       = "ListLogsBucket"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.logs_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["emr/*"]
    }
  }

  statement {
    sid       = "LakeKey"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:Encrypt", "kms:GenerateDataKey", "kms:DescribeKey"]
    resources = [var.kms_key_arn]
  }

  # EMR on EC2 instance metadata calls used by the node agents.
  statement {
    sid       = "DescribeCluster"
    effect    = "Allow"
    actions   = ["elasticmapreduce:DescribeCluster", "elasticmapreduce:ListBootstrapActions", "elasticmapreduce:ListInstanceGroups", "elasticmapreduce:ListInstances", "elasticmapreduce:ListSteps"]
    resources = ["arn:${local.partition}:elasticmapreduce:*:${local.account_id}:cluster/*"]
  }

  statement {
    sid       = "DenyServingStores"
    effect    = "Deny"
    actions   = ["dynamodb:*", "neptune-db:*", "s3vectors:*", "bedrock:*", "secretsmanager:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "instance" {
  name   = "lake-and-artifacts"
  role   = aws_iam_role.instance.id
  policy = data.aws_iam_policy_document.instance.json
}

resource "aws_iam_instance_profile" "instance" {
  name = "${local.name}-instance"
  role = aws_iam_role.instance.name
  tags = { component = "emr" }
}

# ------------------------------------------------------------------ security configuration
resource "aws_emr_security_configuration" "this" {
  name = "${local.name}-encryption"
  configuration = jsonencode({
    EncryptionConfiguration = {
      EnableAtRestEncryption    = true
      EnableInTransitEncryption = false
      AtRestEncryptionConfiguration = {
        S3EncryptionConfiguration = {
          EncryptionMode = "SSE-KMS"
          AwsKmsKey      = var.kms_key_arn
        }
        LocalDiskEncryptionConfiguration = {
          EncryptionKeyProviderType = "AwsKms"
          AwsKmsKey                 = var.kms_key_arn
          EnableEbsEncryption       = true
        }
      }
    }
    InstanceMetadataServiceConfiguration = {
      MinimumInstanceMetadataServiceVersion = 2
      HttpPutResponseHopLimit               = 2
    }
  })
}

# ------------------------------------------------------------------ bootstrap: max-lifetime halt
# The explicit x-amz-server-side-encryption = aws:kms header and kms_key_id pin this object to the
# data CMK, the same key the artifacts bucket default encryption would also apply (stack wires
# module.foundation.data_kms_key_arn into both modules). The data-lake bucket policy
# (DenyOtherEncryption) no longer requires the header; it denies only an explicit non-aws:kms value.
# An SSE-KMS ETag is not the content MD5, so change detection uses source_hash instead of etag.
resource "aws_s3_object" "bootstrap_max_lifetime" {
  bucket                 = var.bucket_names.artifacts
  key                    = local.bootstrap_key
  content                = file("${path.module}/bootstrap/max-lifetime.sh")
  content_type           = "text/x-shellscript"
  server_side_encryption = "aws:kms"
  kms_key_id             = var.kms_key_arn
  bucket_key_enabled     = true
  source_hash            = filemd5("${path.module}/bootstrap/max-lifetime.sh")
  tags                   = { component = "emr" }
}

locals {
  bootstrap_path = "s3://${var.bucket_names.artifacts}/${local.bootstrap_key}"

  # EMR managed scaling counts core and task units only; the primary node is NOT counted (Phase 15
  # evidence: Experiment A's idle cluster requested 1 primary + 2 core). So min_units and
  # max_core_units below (1 + core_count) hold core_count + 1 core nodes, and max_units core plus
  # task units, i.e. 1 + max_units instances in all. The formulas are unchanged from Experiment A.
  cluster = {
    release_label   = var.release_label
    applications    = ["Hadoop", "Spark"]
    instance_type   = var.instance_type
    core_count      = var.core_count
    ebs_size_gb     = var.ebs_size_gb
    idle_timeout    = var.idle_timeout_seconds
    max_lifetime    = var.max_lifetime_minutes
    min_units       = 1 + var.core_count
    max_units       = var.max_capacity_units
    max_on_demand   = var.spot_task_enabled ? 1 + var.core_count : var.max_capacity_units
    max_core_units  = 1 + var.core_count
    subnet_id       = var.subnet_ids[0]
    service_role    = aws_iam_role.service.arn
    instance_prof   = aws_iam_instance_profile.instance.arn
    security_config = aws_emr_security_configuration.this.name
  }
}

# ------------------------------------------------------------------ long-running cluster (optional)
resource "aws_emr_cluster" "this" {
  count = var.cluster_enabled ? 1 : 0

  name                              = var.cluster_name
  release_label                     = local.cluster.release_label
  applications                      = local.cluster.applications
  service_role                      = aws_iam_role.service.arn
  security_configuration            = aws_emr_security_configuration.this.name
  log_uri                           = local.log_uri
  termination_protection            = false
  keep_job_flow_alive_when_no_steps = true
  visible_to_all_users              = true
  step_concurrency_level            = 1
  unhealthy_node_replacement        = true
  scale_down_behavior               = "TERMINATE_AT_TASK_COMPLETION"

  ec2_attributes {
    subnet_id                         = local.cluster.subnet_id
    instance_profile                  = aws_iam_instance_profile.instance.arn
    emr_managed_master_security_group = aws_security_group.primary.id
    emr_managed_slave_security_group  = aws_security_group.core.id
    service_access_security_group     = aws_security_group.service_access.id
  }

  master_instance_group {
    instance_type  = var.instance_type
    instance_count = 1
    ebs_config {
      size                 = var.ebs_size_gb
      type                 = "gp3"
      volumes_per_instance = 1
    }
  }

  core_instance_group {
    instance_type  = var.instance_type
    instance_count = var.core_count
    ebs_config {
      size                 = var.ebs_size_gb
      type                 = "gp3"
      volumes_per_instance = 1
    }
  }

  auto_termination_policy {
    idle_timeout = var.idle_timeout_seconds
  }

  bootstrap_action {
    name = "max-lifetime-halt"
    path = local.bootstrap_path
    args = [tostring(var.max_lifetime_minutes)]
  }

  configurations_json = jsonencode([
    {
      Classification = "spark-defaults"
      Properties = {
        "spark.dynamicAllocation.enabled"      = "true"
        "spark.dynamicAllocation.maxExecutors" = tostring(var.spark_max_executors)
        "spark.yarn.maxAppAttempts"            = "1"
      }
    },
    {
      Classification = "yarn-site"
      Properties = {
        "yarn.resourcemanager.am.max-attempts" = "1"
      }
    },
  ])

  tags = merge(local.emr_tag, { component = "emr" })

  depends_on = [aws_s3_object.bootstrap_max_lifetime, aws_iam_role_policy.instance, aws_iam_role_policy_attachment.service_v2]

  lifecycle {
    precondition {
      condition     = var.max_capacity_units >= 1 + var.core_count
      error_message = "max_capacity_units must be at least the managed-scaling minimum, 1 + core_count core units (the primary is not counted)."
    }
  }
}

resource "aws_emr_instance_group" "task_spot" {
  count = var.cluster_enabled && var.spot_task_enabled ? 1 : 0

  name           = "task-spot"
  cluster_id     = aws_emr_cluster.this[0].id
  instance_type  = var.instance_type
  instance_count = 0
  bid_price      = tostring(var.spot_max_price_usd)

  ebs_config {
    size                 = var.ebs_size_gb
    type                 = "gp3"
    volumes_per_instance = 1
  }

  # EMR cannot provision Spot capacity without AWSServiceRoleForEC2Spot (Phase 15 attempt one).
  # This edge, through the module input to the identity resource, orders only this resource.
  depends_on = [var.spot_service_linked_role_arn]
}

resource "aws_emr_managed_scaling_policy" "this" {
  count      = var.cluster_enabled ? 1 : 0
  cluster_id = aws_emr_cluster.this[0].id

  compute_limits {
    unit_type                       = "Instances"
    minimum_capacity_units          = local.cluster.min_units
    maximum_capacity_units          = var.max_capacity_units
    maximum_ondemand_capacity_units = local.cluster.max_on_demand
    maximum_core_capacity_units     = local.cluster.max_core_units
  }
}
