# Identity: ECS task execution role, one task role per runtime workload, and the optional
# deployment role. Owner: infra-engineer.
# SECURITY CHANGE: every role and policy in this file needs human review in the plan.
#
# Separation
#   runtime     api task role: reads serving data, writes only session, evidence, audit, and job
#               registry items; Neptune read-only; S3 Vectors query only; no IAM, no Terraform.
#   loaders     loader task role: create-only DynamoDB loads, Neptune bulk load, graph staging writes.
#   ingestion   embedding-ingestion task role: S3 Vectors writes, semantic-context text, RunLedger.
#   deployment  deployer role (optional): assumed by a named human principal for scripts/deploy.sh;
#               never trusted by ECS, EMR, or Step Functions.
# Policies owned by other modules are attached here by ARN (operational-tables, vectors, neptune);
# modules/serving-tables attaches its own policies to these roles by name (Phase 9 iam.tf,
# unchanged).

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}
data "aws_region" "current" {}

locals {
  partition   = data.aws_partition.current.partition
  account_id  = data.aws_caller_identity.current.account_id
  region      = data.aws_region.current.region
  curated_arn = "arn:${local.partition}:s3:::${var.curated_bucket_name}"
  root        = var.root_prefix

  ecs_trust = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "ecs-tasks.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = {
        StringEquals = { "aws:SourceAccount" = local.account_id }
        ArnLike      = { "aws:SourceArn" = "arn:${local.partition}:ecs:${local.region}:${local.account_id}:*" }
      }
    }]
  })

  # The api role never writes or deletes outside its tables; these are denied on every resource.
  runtime_denies = [
    "iam:*", "sts:AssumeRole", "s3:DeleteObject", "s3:DeleteBucket", "s3:PutBucketPolicy",
    "s3vectors:PutVectors", "s3vectors:DeleteVectors", "s3vectors:DeleteIndex", "s3vectors:DeleteVectorBucket",
    "dynamodb:DeleteTable", "dynamodb:UpdateTable", "neptune-db:ResetDatabase", "elasticmapreduce:*", "states:*",
  ]
}

# ------------------------------------------------------------------ task execution role
resource "aws_iam_role" "task_execution" {
  name                 = "${var.name_prefix}-ecs-execution"
  assume_role_policy   = local.ecs_trust
  permissions_boundary = aws_iam_policy.boundary.arn
  tags                 = { component = "identity" }
}

data "aws_iam_policy_document" "task_execution" {
  statement {
    sid       = "EcrAuth"
    effect    = "Allow"
    actions   = ["ecr:GetAuthorizationToken"]
    resources = ["*"]
  }

  statement {
    sid       = "EcrPull"
    effect    = "Allow"
    actions   = ["ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"]
    resources = [var.ecr_repository_arn]
  }

  statement {
    sid       = "Logs"
    effect    = "Allow"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = [for a in var.log_group_arns : "${a}:*"]
  }

  dynamic "statement" {
    for_each = var.api_key_secret_arn == null ? [] : [1]
    content {
      sid       = "ApiKeySecret"
      effect    = "Allow"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = [var.api_key_secret_arn]
    }
  }

  dynamic "statement" {
    for_each = var.api_key_secret_kms_key_arn == null ? [] : [1]
    content {
      sid       = "ApiKeySecretKey"
      effect    = "Allow"
      actions   = ["kms:Decrypt"]
      resources = [var.api_key_secret_kms_key_arn]
      condition {
        test     = "StringEquals"
        variable = "kms:ViaService"
        values   = ["secretsmanager.${local.region}.amazonaws.com"]
      }
    }
  }
}

resource "aws_iam_role_policy" "task_execution" {
  name   = "pull-logs-secret"
  role   = aws_iam_role.task_execution.id
  policy = data.aws_iam_policy_document.task_execution.json
}

# ------------------------------------------------------------------ api (runtime) task role
resource "aws_iam_role" "api" {
  name                 = "${var.name_prefix}-api-task"
  assume_role_policy   = local.ecs_trust
  permissions_boundary = aws_iam_policy.boundary.arn
  tags                 = { component = "identity", workload = "api" }
}

data "aws_iam_policy_document" "api" {
  # Evidence text pointers of vector hits (VectorWriter writes S3Zone.SemanticContext).
  statement {
    sid       = "ReadSemanticContext"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_arn}/${local.root}/semantic-context/*"]
  }

  statement {
    sid       = "ListSemanticContext"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.curated_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.root}/semantic-context/*"]
    }
  }

  statement {
    sid       = "LakeKeyDecrypt"
    effect    = "Allow"
    actions   = ["kms:Decrypt"]
    resources = [var.kms_key_arn]
  }

  dynamic "statement" {
    for_each = length(var.runtime_bedrock_resource_arns) == 0 ? [] : [1]
    content {
      sid       = "InvokeModels"
      effect    = "Allow"
      actions   = ["bedrock:InvokeModel"]
      resources = var.runtime_bedrock_resource_arns
    }
  }

  statement {
    sid       = "DenyNonRuntime"
    effect    = "Deny"
    actions   = local.runtime_denies
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "api" {
  name   = "runtime-reads"
  role   = aws_iam_role.api.id
  policy = data.aws_iam_policy_document.api.json
}

resource "aws_iam_role_policy_attachment" "api" {
  for_each   = var.api_policy_arns
  role       = aws_iam_role.api.name
  policy_arn = each.value
}

# ------------------------------------------------------------------ loader task role
resource "aws_iam_role" "loader" {
  name                 = "${var.name_prefix}-loader-task"
  assume_role_policy   = local.ecs_trust
  permissions_boundary = aws_iam_policy.boundary.arn
  tags                 = { component = "identity", workload = "loader" }
}

data "aws_iam_policy_document" "loader" {
  statement {
    sid       = "ListLake"
    effect    = "Allow"
    actions   = ["s3:ListBucket", "s3:GetBucketLocation"]
    resources = [local.curated_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.root}/graph/*", "${local.root}/curated/*", "${local.root}/reports/*"]
    }
  }

  statement {
    sid       = "ReadExports"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_arn}/${local.root}/graph/*", "${local.curated_arn}/${local.root}/curated/*", "${local.curated_arn}/${local.root}/reports/*"]
  }

  # S3StagingLoader writes staged objects to S3Zone.Graph and its manifest to S3Zone.Reports;
  # objects are create-only by application (content-addressed keys), no delete.
  statement {
    sid       = "WriteStaging"
    effect    = "Allow"
    actions   = ["s3:PutObject", "s3:AbortMultipartUpload"]
    resources = ["${local.curated_arn}/${local.root}/graph/*", "${local.curated_arn}/${local.root}/reports/*"]
  }

  statement {
    sid       = "LakeKey"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = ["iam:*", "s3:DeleteObject", "s3:DeleteBucket", "s3:PutBucketPolicy", "dynamodb:DeleteTable", "neptune-db:ResetDatabase", "s3vectors:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "loader" {
  name   = "staging-and-exports"
  role   = aws_iam_role.loader.id
  policy = data.aws_iam_policy_document.loader.json
}

resource "aws_iam_role_policy_attachment" "loader" {
  for_each   = var.loader_policy_arns
  role       = aws_iam_role.loader.name
  policy_arn = each.value
}

# ------------------------------------------------------------------ embedding ingestion task role
resource "aws_iam_role" "ingestion" {
  name                 = "${var.name_prefix}-ingestion-task"
  assume_role_policy   = local.ecs_trust
  permissions_boundary = aws_iam_policy.boundary.arn
  tags                 = { component = "identity", workload = "embedding-ingestion" }
}

data "aws_iam_policy_document" "ingestion" {
  statement {
    sid       = "ListPrefixes"
    effect    = "Allow"
    actions   = ["s3:ListBucket"]
    resources = [local.curated_arn]
    condition {
      test     = "StringLike"
      variable = "s3:prefix"
      values   = ["${local.root}/semantic-context/*", "${local.root}/reports/storage.embedding-queue/*", "${local.root}/graph/*"]
    }
  }

  # Text objects and checkpoints (Phase 8 S3 layout), create-only by application.
  statement {
    sid       = "WriteTextAndCheckpoints"
    effect    = "Allow"
    actions   = ["s3:GetObject", "s3:PutObject", "s3:AbortMultipartUpload"]
    resources = ["${local.curated_arn}/${local.root}/semantic-context/*", "${local.curated_arn}/${local.root}/reports/storage.embedding-queue/*"]
  }

  # The Spark run directory, when it is S3-hosted.
  statement {
    sid       = "ReadSparkRun"
    effect    = "Allow"
    actions   = ["s3:GetObject"]
    resources = ["${local.curated_arn}/${local.root}/graph/*"]
  }

  statement {
    sid       = "LakeKey"
    effect    = "Allow"
    actions   = ["kms:Decrypt", "kms:GenerateDataKey"]
    resources = [var.kms_key_arn]
  }

  dynamic "statement" {
    for_each = length(var.embedding_bedrock_resource_arns) == 0 ? [] : [1]
    content {
      sid       = "InvokeEmbeddingModel"
      effect    = "Allow"
      actions   = ["bedrock:InvokeModel", "bedrock:GetFoundationModel"]
      resources = var.embedding_bedrock_resource_arns
    }
  }

  statement {
    sid       = "DenyDestructive"
    effect    = "Deny"
    actions   = ["iam:*", "s3:DeleteObject", "s3:DeleteBucket", "s3:PutBucketPolicy", "dynamodb:DeleteTable", "s3vectors:DeleteVectors", "s3vectors:DeleteIndex", "s3vectors:DeleteVectorBucket", "neptune-db:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "ingestion" {
  name   = "text-checkpoints-bedrock"
  role   = aws_iam_role.ingestion.id
  policy = data.aws_iam_policy_document.ingestion.json
}

resource "aws_iam_role_policy_attachment" "ingestion" {
  for_each   = var.ingestion_policy_arns
  role       = aws_iam_role.ingestion.name
  policy_arn = each.value
}

# ------------------------------------------------------------------ permissions boundary
# Every role this configuration creates (the task roles here; the EMR, Neptune bulk-load, and Step
# Functions roles in their modules) carries this boundary. A role's effective permissions are the
# intersection of its policies and the boundary, so no workload role can hold an IAM write action
# other than iam:PassRole and iam:CreateServiceLinkedRole, whatever a later policy grants. The
# deployment role may create or change roles ONLY with this boundary attached (the
# iam:PermissionsBoundary condition below) and may not change the boundary itself.
# UNVERIFIED (aws-docs MCP not connected): that the service list covers every action of the
# AWS-managed AmazonEMRServicePolicy_v2, and that iam:PermissionsBoundary is evaluated on
# PutRolePolicy, DeleteRolePolicy, DetachRolePolicy, and AttachRolePolicy as on CreateRole. An EMR
# AccessDenied would point at a missing service here, to be added as a reviewed change.
data "aws_iam_policy_document" "boundary" {
  statement {
    sid    = "WorkloadServices"
    effect = "Allow"
    actions = [
      "s3:*", "s3vectors:*", "dynamodb:*", "neptune-db:*",
      "bedrock:InvokeModel", "bedrock:GetFoundationModel",
      "kms:Decrypt", "kms:Encrypt", "kms:GenerateDataKey*", "kms:DescribeKey", "kms:CreateGrant", "kms:ReEncrypt*",
      "logs:*", "cloudwatch:*", "sns:Publish", "sqs:*",
      "ecr:GetAuthorizationToken", "ecr:BatchCheckLayerAvailability", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer",
      "elasticmapreduce:*", "ec2:*", "resource-groups:ListGroupResources",
      "ecs:RunTask", "ecs:StopTask", "ecs:DescribeTasks",
      "events:PutTargets", "events:PutRule", "events:DescribeRule",
      "iam:CreateServiceLinkedRole", "iam:GetRole", "iam:GetInstanceProfile", "iam:ListInstanceProfiles", "iam:ListRolePolicies",
    ]
    resources = ["*"]
  }

  # What this boundary blocks: actions that hand a role to a service (ECS RunTask overrides, EC2
  # RunInstances with an instance profile, EMR RunJobFlow, EventBridge targets) need iam:PassRole on
  # that role, and PassRole is allowed ONLY on role/<prefix>-* and ONLY to the five services in
  # local.pass_services (iam:PassedToService). Instance-profile hand-off to running instances is
  # denied (DenyInstanceProfileHandOff), and no deployment role is ever passable
  # (DenyPassingDeploymentRoles).
  # What it does NOT block: actions that run code under a role ALREADY attached to an existing
  # resource need no PassRole. For example, elasticmapreduce:AddJobFlowSteps on an existing cluster
  # (allowed here by elasticmapreduce:*) runs under that cluster's instance role. Separately, the
  # deployment role's PowerUserAccess can reach other roles' permissions through Lambda
  # UpdateFunctionCode, CodeBuild StartBuild, or SSM SendCommand. Both are accepted residual risks
  # in the Phase 12 human gate for a solo, non-shared account (infra/terraform/README.md).
  statement {
    sid       = "PassOnlyPrefixRolesToRunningServices"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [local.prefix_roles]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = local.pass_services
    }
  }

  # Only the configured API key secret, never any other secret in the account.
  dynamic "statement" {
    for_each = var.api_key_secret_arn == null ? [] : [1]
    content {
      sid       = "OnlyTheApiKeySecret"
      effect    = "Allow"
      actions   = ["secretsmanager:GetSecretValue"]
      resources = [var.api_key_secret_arn]
    }
  }

  # Role-carrying actions no workload uses, closed even if ec2:* would allow them: attaching or
  # swapping an instance profile on a running instance, and passing the deployment role at all.
  statement {
    sid       = "DenyInstanceProfileHandOff"
    effect    = "Deny"
    actions   = ["ec2:AssociateIamInstanceProfile", "ec2:ReplaceIamInstanceProfileAssociation", "iam:AddRoleToInstanceProfile"]
    resources = ["*"]
  }

  statement {
    sid       = "DenyPassingDeploymentRoles"
    effect    = "Deny"
    actions   = ["iam:PassRole"]
    resources = [local.any_deployer]
  }
}

resource "aws_iam_policy" "boundary" {
  name        = "${var.name_prefix}-workload-boundary"
  description = "Permissions boundary of every ScholarChain workload role: no IAM writes except PassRole and CreateServiceLinkedRole."
  policy      = data.aws_iam_policy_document.boundary.json
  tags        = { component = "identity" }
}

# ------------------------------------------------------------------ deployment role (optional)
# Assumed only by the named human principals (MFA required by default) to run scripts/deploy.sh.
# What it can do:
#   - PowerUserAccess covers every non-IAM service (Terraform manages all of them here).
#   - IAM: it may create, change, or attach policies to roles named <prefix>-* ONLY with the
#     workload boundary attached (iam:PermissionsBoundary). It may attach only <prefix>-* policies
#     and AmazonEMRServicePolicy_v2 (iam:PolicyARN allowlist), pass roles only to the five services
#     that run them (iam:PassedToService), and never delete a permissions boundary.
#   - It may not change itself or the boundary policy (explicit Deny), so it cannot remove its own
#     limits. A change to this role or to the boundary is made by a human administrator; the
#     deployment role is refused with AccessDenied by design.
#   - It has no IAM user, access key, login profile, group, organization, or account action.
locals {
  deployer_arn = "arn:${local.partition}:iam::${local.account_id}:role/${var.name_prefix}-deployer"
  prefix_roles = "arn:${local.partition}:iam::${local.account_id}:role/${var.name_prefix}-*"
  prefix_pols  = "arn:${local.partition}:iam::${local.account_id}:policy/${var.name_prefix}-*"
  prefix_ips   = "arn:${local.partition}:iam::${local.account_id}:instance-profile/${var.name_prefix}-*"
  # Every environment's deployment role and boundary. Environment names contain no "-" (stack
  # validation), so a <prefix>-* wildcard never reaches another environment; these patterns
  # additionally deny IAM writes on all of them.
  project      = split("-", var.name_prefix)[0]
  any_deployer = "arn:${local.partition}:iam::${local.account_id}:role/${local.project}-*-deployer"
  any_boundary = "arn:${local.partition}:iam::${local.account_id}:policy/${local.project}-*-workload-boundary"
  attachable = [
    local.prefix_pols,
    "arn:${local.partition}:iam::aws:policy/service-role/AmazonEMRServicePolicy_v2",
  ]
  pass_services = ["ecs-tasks.amazonaws.com", "elasticmapreduce.amazonaws.com", "ec2.amazonaws.com", "states.amazonaws.com", "rds.amazonaws.com"]
}

resource "aws_iam_role" "deployer" {
  count = length(var.deployer_trusted_principal_arns) == 0 ? 0 : 1
  name  = "${var.name_prefix}-deployer"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { AWS = var.deployer_trusted_principal_arns }
      Action    = "sts:AssumeRole"
      Condition = var.deployer_require_mfa ? { Bool = { "aws:MultiFactorAuthPresent" = "true" } } : {}
    }]
  })
  max_session_duration = 3600
  tags                 = { component = "identity", workload = "deployment" }
}

resource "aws_iam_role_policy_attachment" "deployer_power_user" {
  count      = length(aws_iam_role.deployer)
  role       = aws_iam_role.deployer[0].name
  policy_arn = "arn:${local.partition}:iam::aws:policy/PowerUserAccess"
}

data "aws_iam_policy_document" "deployer" {
  statement {
    sid       = "BoundedRoleWrites"
    effect    = "Allow"
    actions   = ["iam:CreateRole", "iam:PutRolePolicy", "iam:DeleteRolePolicy", "iam:DetachRolePolicy", "iam:PutRolePermissionsBoundary"]
    resources = [local.prefix_roles]
    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.boundary.arn]
    }
  }

  statement {
    sid       = "BoundedRoleAttachAllowlisted"
    effect    = "Allow"
    actions   = ["iam:AttachRolePolicy"]
    resources = [local.prefix_roles]
    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.boundary.arn]
    }
    condition {
      test     = "ArnLike"
      variable = "iam:PolicyARN"
      values   = local.attachable
    }
  }

  statement {
    sid    = "RoleLifecycleAndReads"
    effect = "Allow"
    actions = [
      "iam:DeleteRole", "iam:GetRole", "iam:GetRolePolicy", "iam:ListAttachedRolePolicies", "iam:ListRolePolicies",
      "iam:ListInstanceProfilesForRole", "iam:TagRole", "iam:UntagRole", "iam:UpdateRole", "iam:UpdateAssumeRolePolicy",
      "iam:CreateInstanceProfile", "iam:DeleteInstanceProfile", "iam:GetInstanceProfile", "iam:AddRoleToInstanceProfile",
      "iam:RemoveRoleFromInstanceProfile", "iam:TagInstanceProfile", "iam:UntagInstanceProfile",
    ]
    resources = [local.prefix_roles, local.prefix_ips]
  }

  statement {
    sid    = "PrefixPolicies"
    effect = "Allow"
    actions = [
      "iam:CreatePolicy", "iam:CreatePolicyVersion", "iam:DeletePolicy", "iam:DeletePolicyVersion", "iam:SetDefaultPolicyVersion",
      "iam:GetPolicy", "iam:GetPolicyVersion", "iam:ListPolicyVersions", "iam:TagPolicy", "iam:UntagPolicy",
    ]
    resources = [local.prefix_pols]
  }

  statement {
    sid       = "PassRoleToRunningServices"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [local.prefix_roles]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = local.pass_services
    }
  }

  statement {
    sid       = "ServiceLinkedRoles"
    effect    = "Allow"
    actions   = ["iam:CreateServiceLinkedRole"]
    resources = ["arn:${local.partition}:iam::${local.account_id}:role/aws-service-role/*"]
  }

  # The deployment role can never change itself or the boundary (an explicit Deny wins).
  statement {
    sid    = "DenySelfAndBoundaryChanges"
    effect = "Deny"
    actions = [
      "iam:Attach*", "iam:Create*", "iam:Delete*", "iam:Detach*", "iam:Put*", "iam:Update*",
      "iam:Tag*", "iam:Untag*", "iam:SetDefaultPolicyVersion", "iam:AddRoleToInstanceProfile",
    ]
    resources = [local.deployer_arn, aws_iam_policy.boundary.arn, local.any_deployer, local.any_boundary]
  }

  statement {
    sid       = "DenyBoundaryRemoval"
    effect    = "Deny"
    actions   = ["iam:DeleteRolePermissionsBoundary"]
    resources = ["*"]
  }

  statement {
    sid       = "DenyAdminPolicies"
    effect    = "Deny"
    actions   = ["iam:AttachRolePolicy", "iam:AttachUserPolicy", "iam:AttachGroupPolicy"]
    resources = ["*"]
    condition {
      test     = "ArnLike"
      variable = "iam:PolicyARN"
      values = [
        "arn:${local.partition}:iam::aws:policy/AdministratorAccess",
        "arn:${local.partition}:iam::aws:policy/IAMFullAccess",
        "arn:${local.partition}:iam::aws:policy/PowerUserAccess",
      ]
    }
  }

  # Terraform only references secrets by ARN (the task definition's valueFrom); a deploy never
  # needs a secret value, so PowerUserAccess's secret reads are removed, including decryption
  # through Secrets Manager with any key.
  statement {
    sid       = "DenySecretValues"
    effect    = "Deny"
    actions   = ["secretsmanager:GetSecretValue", "secretsmanager:BatchGetSecretValue"]
    resources = ["*"]
  }

  statement {
    sid       = "DenySecretDecryption"
    effect    = "Deny"
    actions   = ["kms:Decrypt"]
    resources = ["*"]
    condition {
      test     = "StringLike"
      variable = "kms:ViaService"
      values   = ["secretsmanager.*.amazonaws.com"]
    }
  }

  statement {
    sid       = "DenyIdentityEscalation"
    effect    = "Deny"
    actions   = ["iam:CreateUser", "iam:CreateAccessKey", "iam:CreateLoginProfile", "iam:AttachUserPolicy", "iam:PutUserPolicy", "iam:CreateGroup", "iam:PutGroupPolicy", "organizations:*", "account:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "deployer" {
  count  = length(aws_iam_role.deployer)
  name   = "iam-bounded-within-prefix"
  role   = aws_iam_role.deployer[0].id
  policy = data.aws_iam_policy_document.deployer.json
}

# ------------------------------------------------------------------ EC2 Spot service-linked role
# Phase 15 Experiment B attempt one: the Spot task group stayed SUSPENDED at running 0 because
# EMR reported "Service-linked role AWSServiceRoleForEC2Spot for EC2 Spot Instances is required".
# Created only where the stack enables the EMR Spot task group (emr.spot_task_enabled). It is keyed
# on that flag alone, not on emr.cluster_enabled, so switching the cluster off does not delete an
# account-wide role while Spot capacity may still be terminating.
# SECURITY CHANGE: account-wide role with AWS-defined trust and permissions (no policy is authored
# here). The name is fixed by AWS: if the role already exists in the account, creation fails with
# "has been taken in this account", and the human adopts the existing role into state first.
# Removing it from configuration, or destroying the environment, deletes it account-wide.
# Untagged on purpose: aws.untagged has no default_tags and no tags are set here, so tags_all is
# empty and the provider makes no iam:TagRole call on this AWS-owned role.
resource "aws_iam_service_linked_role" "ec2_spot" {
  provider         = aws.untagged
  count            = var.ec2_spot_service_linked_role_enabled ? 1 : 0
  aws_service_name = "spot.amazonaws.com"
}
