# Runtime compute: ECR, ECS cluster, Fargate task definitions, the API service with bounded
# autoscaling, the ALB (approved ingress), and Cloud Map discovery. Owner: infra-engineer.
# SECURITY CHANGE: the ALB listener, the secret reference, and task networking need human review.
#
# Workloads (how modules/services actually composes them, build.sbt: one image
# scholarchain-services, sbt-native-packager entrypoint /opt/docker/bin/services):
#   api        ApiApplication composes query, graph retrieval, vector retrieval, ranking, answer
#              synthesis, verification, evidence, explain, and jobs IN ONE PROCESS (QueryWorkflow
#              calls them inline; Downstream guards each dependency). Splitting them into separate
#              ECS services would need network APIs between them that do not exist in the code, so
#              they run as one service that scales horizontally (the durable job registry makes
#              that safe, Phase 11 R3). Independent scaling of a stage is not possible today and is
#              recorded as a limitation, not invented here.
#   ingestion  EmbeddingIngestionMain (plan | ingest --execute | smoke --execute): an on-demand
#              task (RunTask from Step Functions), never a service.
#   loader     LoaderMain (dynamodb | serving-rows | neptune --manifest <uri> --run-id <id>): an
#              on-demand task (RunTask from Step Functions), never a service.
# Phase 13 (WO-13-01): the image ENTRYPOINT is /opt/docker/bin/services, which has no default main
# class any more (three mains), so every workload's command starts with "-main <class>" (checked
# by the precondition below). The per-run arguments (manifest URI, run ID, run directory) are never
# in a task definition: Step Functions appends them through container overrides (modules/workflow).
# The api service is created only when api_service_enabled = true (cost: see course.tfvars).

data "aws_region" "current" {}

locals {
  region    = data.aws_region.current.region
  image     = "${aws_ecr_repository.services.repository_url}:${var.image_tag}"
  https     = var.certificate_arn != null
  log_names = { for w in ["api", "ingestion", "loader"] : w => "${var.log_group_prefix}/ecs/${w}" }

  base_environment = [for k, v in var.core_environment : { name = k, value = v }]

  # The main class each workload must run (modules/services, WO-13-01). bin/services without
  # -main exits 1, and a wrong class would run another entry point under this workload's role.
  workload_main_class = {
    api       = "scholarchain.services.runtime.ApiServerMain"
    loader    = "scholarchain.services.runtime.LoaderMain"
    ingestion = "scholarchain.services.ingestion.EmbeddingIngestionMain"
  }

  # The api listens on api_container_port; SCHOLARCHAIN_API_PORT makes the server agree with the
  # port mapping and the target group (scholarchain.conf: port = ${?SCHOLARCHAIN_API_PORT}).
  api_environment = { SCHOLARCHAIN_API_PORT = tostring(var.api_container_port) }

  linux_params = {
    readonlyRootFilesystem = true
    user                   = "10001:10001"
    mountPoints            = [{ sourceVolume = "tmp", containerPath = "/tmp", readOnly = false }]
  }
}

# ------------------------------------------------------------------ ECR
resource "aws_ecr_repository" "services" {
  name                 = var.repository_name
  image_tag_mutability = "IMMUTABLE"
  force_delete         = var.force_destroy

  image_scanning_configuration {
    scan_on_push = true
  }

  # AES256 (AWS-managed): images carry no data or secrets; a CMK would add a KMS call per layer
  # pull for no confidentiality gain. Revisit if images ever embed configuration.
  encryption_configuration {
    encryption_type = "AES256"
  }

  tags = { component = "compute" }
}

resource "aws_ecr_lifecycle_policy" "services" {
  repository = aws_ecr_repository.services.name
  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "Expire untagged images after 7 days"
        selection    = { tagStatus = "untagged", countType = "sinceImagePushed", countUnit = "days", countNumber = 7 }
        action       = { type = "expire" }
      },
      {
        rulePriority = 2
        description  = "Keep the newest N Git-SHA images (rollback window)"
        selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = var.image_retention_count }
        action       = { type = "expire" }
      },
    ]
  })
}

# ------------------------------------------------------------------ logs
resource "aws_cloudwatch_log_group" "workload" {
  for_each          = local.log_names
  name              = each.value
  retention_in_days = var.log_retention_days
  kms_key_id        = var.logs_kms_key_arn
  tags              = { component = "compute", workload = each.key }
}

# ------------------------------------------------------------------ cluster
resource "aws_ecs_cluster" "this" {
  name = "${var.name_prefix}-cluster"

  setting {
    name  = "containerInsights"
    value = var.container_insights ? "enabled" : "disabled"
  }

  tags = { component = "compute" }
}

resource "aws_ecs_cluster_capacity_providers" "this" {
  cluster_name       = aws_ecs_cluster.this.name
  capacity_providers = ["FARGATE", "FARGATE_SPOT"]

  default_capacity_provider_strategy {
    capacity_provider = "FARGATE"
    weight            = 1
    base              = 0
  }
}

# ------------------------------------------------------------------ task definitions
resource "aws_ecs_task_definition" "workload" {
  for_each = var.workloads

  family                   = "${var.name_prefix}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = tostring(each.value.cpu)
  memory                   = tostring(each.value.memory)
  execution_role_arn       = var.task_execution_role_arn
  task_role_arn            = var.task_role_arns[each.key]

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  volume {
    name = "tmp"
  }

  container_definitions = jsonencode([merge(local.linux_params, {
    name      = each.key
    image     = local.image
    essential = true
    command   = each.value.command
    environment = concat(local.base_environment, [
      for k, v in merge(each.value.environment, each.key == "api" ? local.api_environment : {}) : { name = k, value = v }
    ])
    secrets = each.key == "api" && var.api_key_secret_arn != null ? [
      { name = var.api_key_env_var, valueFrom = var.api_key_secret_arn }
    ] : []
    portMappings = each.key == "api" ? [{ containerPort = var.api_container_port, protocol = "tcp", name = "http" }] : []
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.workload[each.key].name
        awslogs-region        = local.region
        awslogs-stream-prefix = each.key
      }
    }
    # SIGTERM -> graceful drain (scholarchain.api.runtime.shutdown.drain-seconds = 20) -> SIGKILL
    # at stopTimeout, so the api value must exceed the drain (variable validation: >= 25).
    stopTimeout = each.key == "api" ? var.api_stop_timeout_seconds : 30
  })])

  tags = { component = "compute", workload = each.key, git_sha = var.image_tag }

  lifecycle {
    precondition {
      condition     = contains(["api", "ingestion", "loader"], each.key)
      error_message = "workloads keys must be api, ingestion, loader."
    }
    precondition {
      # Exactly the main class: per-run values (manifest, run ID, run directory) are appended by
      # Step Functions container overrides (modules/workflow), never stored in a task definition.
      condition     = length(each.value.command) == 2 && try(each.value.command[0] == "-main" && each.value.command[1] == local.workload_main_class[each.key], false)
      error_message = "workloads.${each.key}.command must be exactly [\"-main\", \"${lookup(local.workload_main_class, each.key, "?")}\"]: the image entrypoint bin/services has no default main class (WO-13-01)."
    }
  }
}

# ------------------------------------------------------------------ ALB (approved ingress)
resource "aws_lb" "api" {
  count = var.api_service_enabled ? 1 : 0

  name                       = substr("${var.name_prefix}-api", 0, 32)
  load_balancer_type         = "application"
  internal                   = false
  subnets                    = var.public_subnet_ids
  security_groups            = [var.alb_security_group_id]
  drop_invalid_header_fields = true
  enable_deletion_protection = var.alb_deletion_protection
  idle_timeout               = var.alb_idle_timeout_seconds

  access_logs {
    bucket  = var.logs_bucket_name
    prefix  = "alb"
    enabled = true
  }

  tags = { component = "compute" }
}

resource "aws_lb_target_group" "api" {
  count = var.api_service_enabled ? 1 : 0

  name                 = substr("${var.name_prefix}-api", 0, 32)
  port                 = var.api_container_port
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = var.vpc_id
  deregistration_delay = 30

  # /healthz needs no API key (Phase 10 ops routes); /readyz is for deeper checks in smoke tests.
  health_check {
    path                = "/healthz"
    matcher             = "200"
    interval            = 15
    timeout             = 5
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }

  tags = { component = "compute" }
}

resource "aws_lb_listener" "http" {
  count             = var.api_service_enabled ? 1 : 0
  load_balancer_arn = aws_lb.api[0].arn
  port              = 80
  protocol          = "HTTP"

  dynamic "default_action" {
    for_each = local.https ? [1] : []
    content {
      type = "redirect"
      redirect {
        port        = "443"
        protocol    = "HTTPS"
        status_code = "HTTP_301"
      }
    }
  }

  dynamic "default_action" {
    for_each = local.https ? [] : [1]
    content {
      type             = "forward"
      target_group_arn = aws_lb_target_group.api[0].arn
    }
  }
}

resource "aws_lb_listener" "https" {
  count             = var.api_service_enabled && local.https ? 1 : 0
  load_balancer_arn = aws_lb.api[0].arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = var.tls_policy
  certificate_arn   = var.certificate_arn

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.api[0].arn
  }
}

# ------------------------------------------------------------------ service discovery
resource "aws_service_discovery_private_dns_namespace" "this" {
  name        = var.discovery_namespace
  description = "ScholarChain internal service discovery"
  vpc         = var.vpc_id
  tags        = { component = "compute" }
}

resource "aws_service_discovery_service" "api" {
  count = var.api_service_enabled ? 1 : 0
  name  = "api"

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this.id
    routing_policy = "MULTIVALUE"
    dns_records {
      type = "A"
      ttl  = 10
    }
  }

  # ECS reports task health to Cloud Map (failure_threshold is fixed at 1 by AWS).
  health_check_custom_config {}

  tags = { component = "compute" }
}

# ------------------------------------------------------------------ API service
resource "aws_ecs_service" "api" {
  count = var.api_service_enabled ? 1 : 0

  name                               = "api"
  cluster                            = aws_ecs_cluster.this.id
  task_definition                    = aws_ecs_task_definition.workload["api"].arn
  desired_count                      = var.api_autoscaling.min
  launch_type                        = "FARGATE"
  platform_version                   = "LATEST"
  enable_execute_command             = false
  propagate_tags                     = "SERVICE"
  health_check_grace_period_seconds  = 60
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  wait_for_steady_state              = false

  network_configuration {
    subnets          = var.app_subnet_ids
    security_groups  = [var.api_security_group_id]
    assign_public_ip = false
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.api[0].arn
    container_name   = "api"
    container_port   = var.api_container_port
  }

  service_registries {
    registry_arn = aws_service_discovery_service.api[0].arn
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  tags = { component = "compute", workload = "api" }

  lifecycle {
    # Autoscaling owns the running count between min and max.
    ignore_changes = [desired_count]

    # The server refuses to start without its key (ApiKeyAuth, min-key-chars 32), so a service
    # without the secret reference would only crash-loop behind the ALB.
    precondition {
      condition     = var.api_key_secret_arn != null
      error_message = "api_service_enabled needs api_key_secret_arn (TF_VAR_api_key_secret_arn): the api container reads its key from Secrets Manager."
    }
  }

  depends_on = [aws_lb_listener.http]
}

resource "aws_appautoscaling_target" "api" {
  count              = var.api_service_enabled ? 1 : 0
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.api[0].name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.api_autoscaling.min
  max_capacity       = var.api_autoscaling.max
}

resource "aws_appautoscaling_policy" "api_cpu" {
  count              = var.api_service_enabled ? 1 : 0
  name               = "cpu-target"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.api[0].service_namespace
  resource_id        = aws_appautoscaling_target.api[0].resource_id
  scalable_dimension = aws_appautoscaling_target.api[0].scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = var.api_autoscaling.cpu_target_percent
    scale_in_cooldown  = 300
    scale_out_cooldown = 60
    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}

resource "aws_appautoscaling_policy" "api_requests" {
  count              = var.api_service_enabled ? 1 : 0
  name               = "requests-per-target"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.api[0].service_namespace
  resource_id        = aws_appautoscaling_target.api[0].resource_id
  scalable_dimension = aws_appautoscaling_target.api[0].scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = var.api_autoscaling.requests_per_target
    scale_in_cooldown  = 300
    scale_out_cooldown = 60
    predefined_metric_specification {
      predefined_metric_type = "ALBRequestCountPerTarget"
      resource_label         = "${aws_lb.api[0].arn_suffix}/${aws_lb_target_group.api[0].arn_suffix}"
    }
  }
}
