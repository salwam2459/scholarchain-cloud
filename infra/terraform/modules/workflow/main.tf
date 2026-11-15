# Workflow and messaging: Step Functions state machines, the pipeline-events SQS queue with its DLQ,
# and the EventBridge rule that feeds it. Owner: infra-engineer.
# SECURITY CHANGE: the Step Functions role (iam:PassRole) and the queue policy need human review.
#
# State machines
#   bounded-pipeline     CreateCluster (transient EMR, modules/emr run_job_flow_parameters) ->
#                        Hadoop step -> Spark step -> TerminateCluster -> loader tasks (ECS RunTask,
#                        one at a time). Any failure caught by a state terminates the cluster,
#                        then fails. Every state has a timeout, and the execution timeout is at
#                        least the sum of the longest path (create + 2 steps + terminate +
#                        max_loader_tasks loaders; precondition on the state machine), so the
#                        execution timeout never fires before a state's own timeout and Catch.
#   Backstop when the Catch path cannot run (the execution is ABORTED by a human, or Step Functions
#   itself fails): no automatic terminate is wired here (it would need a Lambda or a second state
#   machine that finds the cluster). The cluster then stops through its own bounds: idle
#   auto-termination (AutoTerminationPolicy, emr idle_timeout_seconds) once no step runs, and the
#   bootstrap max-lifetime halt (emr max_lifetime_minutes) in every case. Transient clusters carry
#   the tag scholarchain:state-machine so an operator can find a leftover cluster; the
#   pipeline-events queue receives every ABORTED, FAILED, or TIMED_OUT execution.
#   serving-load         The loader tasks alone (Phase 13), for a Spark run that already finished
#                        (scripts/run-bounded-pipeline.sh --pipeline load starts it).
#   embedding-ingestion  ECS RunTask of the ingestion task (ingest --execute --run-dir) then the
#                        retrieval smoke (smoke --execute).
# Inputs are per execution (run-scoped paths, step arguments, loader runs), so the state machines
# hold no run data. The container command is NOT taken from the input: each state builds it with
# States.Array from the task's fixed ["-main", "<class>"] prefix (var.*_command_prefix, the same
# list as the task definition) plus validated per-run values, so an execution input can choose the
# loader target, manifest, run ID, and run directory, but never another main class or flag.
#   loaderRuns item: {"target": "dynamodb" | "serving-rows" | "neptune",
#                     "manifest": "s3://<curated>/<root>/.../_reports/load-manifests/<dynamodb|neptune>.json",
#                     "runId": "run:v1:<64 hex>"}
#   LoaderMain itself refuses a manifest path or run ID of the wrong shape (exit 2) and a manifest
#   of another run (exit 4) before any write (WO-13-01).
#   ingestion input: {"runDir": "s3://<curated>/<root>/..."}
#
# Messaging: the application code uses NO SQS queue (Phase 8 human decision 2: manifest-driven batch
# queue instead of SQS). The one queue here carries workflow events (execution status changes and
# EMR step failures) for operators and the smoke test; its DLQ catches EventBridge delivery failures.

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}
data "aws_region" "current" {}

locals {
  partition  = data.aws_partition.current.partition
  account_id = data.aws_caller_identity.current.account_id
  region     = data.aws_region.current.region
  name       = "${var.name_prefix}-workflow"

  create_cluster_timeout = 1800
  terminate_timeout      = 1200
  # Terminate retries are bounded on their own (not by max_retries), so the worst case is fixed:
  # (retries + 1) attempts x timeout + backoff 30 x (2^retries - 1) seconds.
  terminate_max_retries = 1
  terminate_worst_case  = (local.terminate_max_retries + 1) * local.terminate_timeout + 30 * (pow(2, local.terminate_max_retries) - 1)
  # Longest successful path; the execution timeout must cover it.
  pipeline_required_seconds = local.create_cluster_timeout + 2 * var.step_timeout_seconds + local.terminate_worst_case + var.max_loader_tasks * var.task_timeout_seconds
  # The loaders-only machine: max_loader_tasks tasks one after another, plus a fixed margin for the
  # Pass and Choice states, so its execution timeout never pre-empts a task's own timeout.
  serving_load_timeout_seconds = var.max_loader_tasks * var.task_timeout_seconds + 300

  # "'-main', 'scholarchain...LoaderMain'" for States.Array (validated: no quote can appear).
  loader_prefix_args    = join(", ", [for a in var.loader_command_prefix : "'${a}'"])
  ingestion_prefix_args = join(", ", [for a in var.ingestion_command_prefix : "'${a}'"])
  loader_targets        = ["dynamodb", "serving-rows", "neptune"]

  # One loader run: validate the target, then RunTask with the built command. Shared by the
  # bounded-pipeline and serving-load machines.
  loader_states = {
    CountLoaders = {
      Type       = "Pass"
      Parameters = { "count.$" = "States.ArrayLength($.loaderRuns)" }
      ResultPath = "$.loaderCount"
      Next       = "CheckLoaderBound"
    }
    CheckLoaderBound = {
      Type    = "Choice"
      Choices = [{ Variable = "$.loaderCount.count", NumericGreaterThan = var.max_loader_tasks, Next = "LoaderBoundExceeded" }]
      Default = "Loaders"
    }
    LoaderBoundExceeded = { Type = "Fail", Error = "ScholarChainLoaderBoundExceeded", Cause = "More loader runs than max_loader_tasks; the execution timeout would not cover them." }
    Loaders = {
      Type           = "Map"
      ItemsPath      = "$.loaderRuns"
      MaxConcurrency = 1
      ResultPath     = null
      ItemProcessor = {
        ProcessorConfig = { Mode = "INLINE" }
        StartAt         = "CheckLoaderRun"
        States = {
          CheckLoaderRun = {
            Type = "Choice"
            Choices = [{
              And = concat(
                [for f in ["target", "manifest", "runId"] : { Variable = "$.${f}", IsString = true }],
                [{ Or = [for t in local.loader_targets : { Variable = "$.target", StringEquals = t }] }],
                [{ Variable = "$.manifest", StringMatches = "s3://*/_reports/load-manifests/*.json" }],
                [{ Variable = "$.runId", StringMatches = "run:v1:*" }],
              )
              Next = "RunLoader"
            }]
            Default = "LoaderRunRejected"
          }
          LoaderRunRejected = { Type = "Fail", Error = "ScholarChainLoaderRunRejected", Cause = "A loaderRuns item needs target dynamodb, serving-rows, or neptune, an s3:// manifest under _reports/load-manifests/, and a run:v1 run ID." }
          RunLoader = {
            Type     = "Task"
            Resource = "arn:${local.partition}:states:::ecs:runTask.sync"
            Parameters = {
              Cluster              = var.ecs_cluster_arn
              TaskDefinition       = var.task_definition_arns["loader"]
              LaunchType           = "FARGATE"
              NetworkConfiguration = local.network
              Overrides = {
                ContainerOverrides = [{
                  Name        = "loader"
                  "Command.$" = "States.Array(${local.loader_prefix_args}, $.target, '--manifest', $.manifest, '--run-id', $.runId)"
                }]
              }
            }
            TimeoutSeconds = var.task_timeout_seconds
            End            = true
          }
        }
      }
      Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "PipelineFailed" }]
      Next  = "PipelineSucceeded"
    }
    PipelineFailed    = { Type = "Fail", Error = "ScholarChainPipelineFailed", Cause = "A pipeline state failed; see the execution history and the EMR step or task logs." }
    PipelineSucceeded = { Type = "Succeed" }
  }

  network = {
    AwsvpcConfiguration = {
      Subnets        = var.app_subnet_ids
      SecurityGroups = [var.worker_security_group_id]
      AssignPublicIp = "DISABLED"
    }
  }

  terminate = {
    Type     = "Task"
    Resource = "arn:${local.partition}:states:::elasticmapreduce:terminateCluster.sync"
    Parameters = {
      "ClusterId.$" = "$.cluster.ClusterId"
    }
    ResultPath     = null
    TimeoutSeconds = local.terminate_timeout
    Retry          = [{ ErrorEquals = ["States.ALL"], IntervalSeconds = 30, MaxAttempts = local.terminate_max_retries, BackoffRate = 2 }]
  }

  emr_step = {
    for s in ["Hadoop", "Spark"] : s => {
      Type     = "Task"
      Resource = "arn:${local.partition}:states:::elasticmapreduce:addStep.sync"
      Parameters = {
        "ClusterId.$" = "$.cluster.ClusterId"
        Step = {
          Name            = "scholarchain-${lower(s)}"
          ActionOnFailure = "CONTINUE"
          HadoopJarStep = {
            Jar      = "command-runner.jar"
            "Args.$" = s == "Hadoop" ? "$.hadoopStepArgs" : "$.sparkStepArgs"
          }
        }
      }
      ResultPath     = null
      TimeoutSeconds = var.step_timeout_seconds
      Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "TerminateAfterFailure" }]
    }
  }

  pipeline_definition = {
    Comment        = "ScholarChain bounded pipeline: transient EMR (Hadoop, Spark) then loaders"
    TimeoutSeconds = var.pipeline_timeout_seconds
    StartAt        = "CreateCluster"
    States = merge(local.loader_states, {
      CreateCluster = {
        Type       = "Task"
        Resource   = "arn:${local.partition}:states:::elasticmapreduce:createCluster.sync"
        Parameters = merge(var.run_job_flow_parameters, { "Name.$" = "$.clusterName", Tags = concat([for k, v in var.cluster_tags : { Key = k, Value = v }], [{ Key = "scholarchain:state-machine", Value = "${var.name_prefix}-bounded-pipeline" }]) })
        ResultSelector = {
          "ClusterId.$" = "$.ClusterId"
        }
        ResultPath     = "$.cluster"
        TimeoutSeconds = local.create_cluster_timeout
        Catch          = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "PipelineFailed" }]
        Next           = "HadoopStep"
      }
      HadoopStep = merge(local.emr_step["Hadoop"], { Next = "SparkStep" })
      SparkStep  = merge(local.emr_step["Spark"], { Next = "TerminateCluster" })
      TerminateCluster = merge(local.terminate, {
        Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.error", Next = "PipelineFailed" }]
        Next  = "CountLoaders"
      })
      TerminateAfterFailure = merge(local.terminate, {
        Catch = [{ ErrorEquals = ["States.ALL"], ResultPath = "$.terminateError", Next = "PipelineFailed" }]
        Next  = "PipelineFailed"
      })
    })
  }

  serving_load_definition = {
    Comment        = "ScholarChain serving load: loader tasks for a finished Spark run (DynamoDB, serving rows, Neptune)"
    TimeoutSeconds = local.serving_load_timeout_seconds
    StartAt        = "CountLoaders"
    States         = local.loader_states
  }

  ingestion_definition = {
    Comment        = "ScholarChain embedding ingestion: ingest then retrieval smoke"
    TimeoutSeconds = var.ingestion_timeout_seconds
    StartAt        = "CheckInput"
    States = {
      CheckInput = {
        Type = "Choice"
        Choices = [{
          And  = [{ Variable = "$.runDir", IsString = true }, { Variable = "$.runDir", StringMatches = "s3://*" }]
          Next = "Ingest"
        }]
        Default = "InputRejected"
      }
      InputRejected = { Type = "Fail", Error = "ScholarChainIngestionInputRejected", Cause = "The input needs runDir, an s3:// run directory." }
      Ingest = {
        Type     = "Task"
        Resource = "arn:${local.partition}:states:::ecs:runTask.sync"
        Parameters = {
          Cluster              = var.ecs_cluster_arn
          TaskDefinition       = var.task_definition_arns["ingestion"]
          LaunchType           = "FARGATE"
          NetworkConfiguration = local.network
          Overrides = {
            ContainerOverrides = [{ Name = "ingestion", "Command.$" = "States.Array(${local.ingestion_prefix_args}, 'ingest', '--execute', '--run-dir', $.runDir)" }]
          }
        }
        ResultPath     = null
        TimeoutSeconds = var.ingestion_timeout_seconds
        Next           = "Smoke"
      }
      Smoke = {
        Type     = "Task"
        Resource = "arn:${local.partition}:states:::ecs:runTask.sync"
        Parameters = {
          Cluster              = var.ecs_cluster_arn
          TaskDefinition       = var.task_definition_arns["ingestion"]
          LaunchType           = "FARGATE"
          NetworkConfiguration = local.network
          Overrides = {
            # smoke reads no run directory (EmbeddingIngestion refuses --run-dir with smoke).
            ContainerOverrides = [{ Name = "ingestion", "Command.$" = "States.Array(${local.ingestion_prefix_args}, 'smoke', '--execute')" }]
          }
        }
        ResultPath     = null
        TimeoutSeconds = var.task_timeout_seconds
        End            = true
      }
    }
  }
}

# ------------------------------------------------------------------ Step Functions role
resource "aws_iam_role" "sfn" {
  name                 = "${local.name}-sfn"
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "states.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = { StringEquals = { "aws:SourceAccount" = local.account_id } }
    }]
  })
  tags = { component = "workflow" }
}

data "aws_iam_policy_document" "sfn" {
  statement {
    sid       = "EmrRunJobFlow"
    effect    = "Allow"
    actions   = ["elasticmapreduce:RunJobFlow"]
    resources = ["*"]
  }

  statement {
    sid       = "EmrClusterControl"
    effect    = "Allow"
    actions   = ["elasticmapreduce:DescribeCluster", "elasticmapreduce:TerminateJobFlows", "elasticmapreduce:AddJobFlowSteps", "elasticmapreduce:DescribeStep", "elasticmapreduce:CancelSteps", "elasticmapreduce:AddTags", "elasticmapreduce:PutManagedScalingPolicy", "elasticmapreduce:PutAutoTerminationPolicy"]
    resources = ["arn:${local.partition}:elasticmapreduce:${local.region}:${local.account_id}:cluster/*"]
  }

  statement {
    sid       = "PassEmrRoles"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = [var.emr_service_role_arn, var.emr_instance_role_arn]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["elasticmapreduce.amazonaws.com", "ec2.amazonaws.com"]
    }
  }

  statement {
    sid       = "EcsRunTask"
    effect    = "Allow"
    actions   = ["ecs:RunTask"]
    resources = [for a in values(var.task_definition_arns) : replace(a, "/:[0-9]+$/", ":*")]
    condition {
      test     = "ArnEquals"
      variable = "ecs:cluster"
      values   = [var.ecs_cluster_arn]
    }
  }

  statement {
    sid       = "EcsTaskControl"
    effect    = "Allow"
    actions   = ["ecs:StopTask", "ecs:DescribeTasks"]
    resources = ["arn:${local.partition}:ecs:${local.region}:${local.account_id}:task/*"]
  }

  statement {
    sid       = "PassTaskRoles"
    effect    = "Allow"
    actions   = ["iam:PassRole"]
    resources = concat([var.task_execution_role_arn], values(var.task_role_arns))
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["ecs-tasks.amazonaws.com"]
    }
  }

  # .sync integrations create and use these managed EventBridge rules.
  statement {
    sid     = "SyncIntegrationRules"
    effect  = "Allow"
    actions = ["events:PutTargets", "events:PutRule", "events:DescribeRule"]
    resources = [for r in [
      "StepFunctionsGetEventsForEMRRunJobFlowRule",
      "StepFunctionsGetEventsForEMRAddJobFlowStepsRule",
      "StepFunctionsGetEventsForEMRTerminateJobFlowsRule",
      "StepFunctionsGetEventsForECSTaskRule",
    ] : "arn:${local.partition}:events:${local.region}:${local.account_id}:rule/${r}"]
  }

  statement {
    sid       = "LogDelivery"
    effect    = "Allow"
    actions   = ["logs:CreateLogDelivery", "logs:GetLogDelivery", "logs:UpdateLogDelivery", "logs:DeleteLogDelivery", "logs:ListLogDeliveries", "logs:PutResourcePolicy", "logs:DescribeResourcePolicies", "logs:DescribeLogGroups"]
    resources = ["*"]
  }

  statement {
    sid       = "DenyOutsideWorkflow"
    effect    = "Deny"
    actions   = ["iam:CreateRole", "iam:AttachRolePolicy", "iam:PutRolePolicy", "s3:DeleteObject", "s3:DeleteBucket", "dynamodb:*", "neptune-db:*", "s3vectors:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "sfn" {
  name   = "emr-ecs-orchestration"
  role   = aws_iam_role.sfn.id
  policy = data.aws_iam_policy_document.sfn.json
}

resource "aws_cloudwatch_log_group" "sfn" {
  for_each          = toset(["bounded-pipeline", "serving-load", "embedding-ingestion"])
  name              = "/aws/vendedlogs/states/${var.name_prefix}-${each.value}"
  retention_in_days = var.log_retention_days
  kms_key_id        = var.logs_kms_key_arn
  tags              = { component = "workflow" }
}

resource "aws_sfn_state_machine" "pipeline" {
  name       = "${var.name_prefix}-bounded-pipeline"
  role_arn   = aws_iam_role.sfn.arn
  type       = "STANDARD"
  definition = jsonencode(local.pipeline_definition)

  logging_configuration {
    log_destination        = "${aws_cloudwatch_log_group.sfn["bounded-pipeline"].arn}:*"
    include_execution_data = false
    level                  = "ERROR"
  }

  tags = { component = "workflow" }

  depends_on = [aws_iam_role_policy.sfn]

  lifecycle {
    precondition {
      condition     = var.pipeline_timeout_seconds >= local.pipeline_required_seconds
      error_message = "pipeline_timeout_seconds must be >= create + 2 x step + worst-case terminate (with retries and backoff) + max_loader_tasks x task (${local.pipeline_required_seconds}s), or the execution timeout pre-empts a state's Catch and skips the cluster terminate."
    }
  }
}

resource "aws_sfn_state_machine" "serving_load" {
  name       = "${var.name_prefix}-serving-load"
  role_arn   = aws_iam_role.sfn.arn
  type       = "STANDARD"
  definition = jsonencode(local.serving_load_definition)

  logging_configuration {
    log_destination        = "${aws_cloudwatch_log_group.sfn["serving-load"].arn}:*"
    include_execution_data = false
    level                  = "ERROR"
  }

  tags = { component = "workflow" }

  depends_on = [aws_iam_role_policy.sfn]
}

resource "aws_sfn_state_machine" "ingestion" {
  name       = "${var.name_prefix}-embedding-ingestion"
  role_arn   = aws_iam_role.sfn.arn
  type       = "STANDARD"
  definition = jsonencode(local.ingestion_definition)

  logging_configuration {
    log_destination        = "${aws_cloudwatch_log_group.sfn["embedding-ingestion"].arn}:*"
    include_execution_data = false
    level                  = "ERROR"
  }

  tags = { component = "workflow" }

  depends_on = [aws_iam_role_policy.sfn]
}

# ------------------------------------------------------------------ pipeline events queue
resource "aws_sqs_queue" "events_dlq" {
  name                              = "${var.name_prefix}-pipeline-events-dlq"
  message_retention_seconds         = var.dlq_retention_seconds
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300
  tags                              = { component = "workflow" }
}

resource "aws_sqs_queue" "events" {
  name                              = "${var.name_prefix}-pipeline-events"
  message_retention_seconds         = var.queue_retention_seconds
  visibility_timeout_seconds        = 60
  receive_wait_time_seconds         = 20
  kms_master_key_id                 = var.kms_key_arn
  kms_data_key_reuse_period_seconds = 300

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.events_dlq.arn
    maxReceiveCount     = var.max_receive_count
  })

  tags = { component = "workflow" }
}

resource "aws_sqs_queue_redrive_allow_policy" "events_dlq" {
  queue_url = aws_sqs_queue.events_dlq.id
  redrive_allow_policy = jsonencode({
    redrivePermission = "byQueue"
    sourceQueueArns   = [aws_sqs_queue.events.arn]
  })
}

resource "aws_cloudwatch_event_rule" "workflow" {
  name        = "${var.name_prefix}-workflow-events"
  description = "ScholarChain state machine status changes and EMR step failures"
  event_pattern = jsonencode({
    "$or" = [
      {
        source        = ["aws.states"]
        "detail-type" = ["Step Functions Execution Status Change"]
        detail = {
          stateMachineArn = [aws_sfn_state_machine.pipeline.arn, aws_sfn_state_machine.serving_load.arn, aws_sfn_state_machine.ingestion.arn]
          status          = ["SUCCEEDED", "FAILED", "TIMED_OUT", "ABORTED"]
        }
      },
      {
        source        = ["aws.emr"]
        "detail-type" = ["EMR Step Status Change"]
        detail        = { state = ["FAILED", "CANCELLED"] }
      },
    ]
  })
  tags = { component = "workflow" }
}

resource "aws_cloudwatch_event_target" "events_queue" {
  rule = aws_cloudwatch_event_rule.workflow.name
  arn  = aws_sqs_queue.events.arn

  retry_policy {
    maximum_event_age_in_seconds = 3600
    maximum_retry_attempts       = var.max_retries
  }

  dead_letter_config {
    arn = aws_sqs_queue.events_dlq.arn
  }
}

data "aws_iam_policy_document" "events_queue" {
  for_each = {
    events = aws_sqs_queue.events.arn
    dlq    = aws_sqs_queue.events_dlq.arn
  }

  statement {
    sid       = "EventBridgeSend"
    effect    = "Allow"
    actions   = ["sqs:SendMessage"]
    resources = [each.value]
    principals {
      type        = "Service"
      identifiers = ["events.amazonaws.com"]
    }
    condition {
      test     = "ArnEquals"
      variable = "aws:SourceArn"
      values   = [aws_cloudwatch_event_rule.workflow.arn]
    }
  }

  statement {
    sid       = "DenyInsecureTransport"
    effect    = "Deny"
    actions   = ["sqs:*"]
    resources = [each.value]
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
}

resource "aws_sqs_queue_policy" "events" {
  for_each = {
    events = aws_sqs_queue.events.id
    dlq    = aws_sqs_queue.events_dlq.id
  }
  queue_url = each.value
  policy    = data.aws_iam_policy_document.events_queue[each.key].json
}
