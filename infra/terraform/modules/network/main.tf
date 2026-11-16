# Network: VPC over at least two AZs, public subnets (ALB and NAT only), private application and
# data subnets, NAT (single or per AZ), gateway and optional interface endpoints, and the security
# groups chained by service role. Owner: infra-engineer.
# SECURITY CHANGE: security groups, NACL-free design, and endpoint policies need human review.
#
# Tiers
#   public  ALB and NAT gateways only. map_public_ip_on_launch = false: nothing else lands here.
#   app     ECS Fargate tasks, EMR nodes, interface endpoints. Egress through NAT.
#   data    Neptune only. The data route table has NO default route (no internet egress at all).
# Security groups (SG-to-SG references; the only CIDR ingress is var.alb_ingress_cidrs on the ALB):
#   alb  <- allowed CIDRs on the listener port(s)
#   api  <- alb on the container port
#   worker (ingestion and loader tasks) <- nothing
#   neptune <- api, worker on 8182
#   endpoints (interface VPC endpoints) <- api, worker on 443 (modules/emr adds the EMR groups)
#   EMR managed groups: see modules/emr (they live in the EMR module because EMR edits their rules).

data "aws_availability_zones" "available" {
  state = "available"
}

locals {
  azs = slice(data.aws_availability_zones.available.names, 0, var.az_count)

  # /16 split into /20s: public 0..(n-1), app 4..(4+n-1), data 8..(8+n-1). Up to 4 AZs.
  public_cidrs = [for i in range(var.az_count) : cidrsubnet(var.vpc_cidr, 4, i)]
  app_cidrs    = [for i in range(var.az_count) : cidrsubnet(var.vpc_cidr, 4, 4 + i)]
  data_cidrs   = [for i in range(var.az_count) : cidrsubnet(var.vpc_cidr, 4, 8 + i)]

  nat_count = var.nat_mode == "none" ? 0 : (var.nat_mode == "single" ? 1 : var.az_count)

  # The EMR managed policies (AmazonEMRServicePolicy_v2) act only on resources with this tag.
  emr_tag = { "for-use-with-amazon-emr-managed-policies" = "true" }
}

resource "aws_vpc" "this" {
  cidr_block           = var.vpc_cidr
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = "${var.name_prefix}-vpc", component = "network" }
}

# Default security group with no rules: nothing can use it by accident.
resource "aws_default_security_group" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name_prefix}-default-deny", component = "network" }
}

# count is keyed on the plain bool enable_flow_logs: the bucket ARN is created in the same apply
# and is unknown at plan time, so it must not decide count (Invalid count argument).
resource "aws_flow_log" "this" {
  count                = var.enable_flow_logs ? 1 : 0
  vpc_id               = aws_vpc.this.id
  traffic_type         = "REJECT"
  log_destination_type = "s3"
  log_destination      = "${var.flow_logs_bucket_arn}/vpc-flow-logs/"
  tags                 = { component = "network" }

  lifecycle {
    precondition {
      condition     = var.flow_logs_bucket_arn != null
      error_message = "enable_flow_logs = true requires flow_logs_bucket_arn (the logs bucket ARN)."
    }
  }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name_prefix}-igw", component = "network" }
}

resource "aws_subnet" "public" {
  count                   = var.az_count
  vpc_id                  = aws_vpc.this.id
  cidr_block              = local.public_cidrs[count.index]
  availability_zone       = local.azs[count.index]
  map_public_ip_on_launch = false
  tags                    = { Name = "${var.name_prefix}-public-${local.azs[count.index]}", tier = "public", component = "network" }
}

resource "aws_subnet" "app" {
  count             = var.az_count
  vpc_id            = aws_vpc.this.id
  cidr_block        = local.app_cidrs[count.index]
  availability_zone = local.azs[count.index]
  tags = merge(local.emr_tag, {
    Name = "${var.name_prefix}-app-${local.azs[count.index]}", tier = "app", component = "network"
  })
}

resource "aws_subnet" "data" {
  count             = var.az_count
  vpc_id            = aws_vpc.this.id
  cidr_block        = local.data_cidrs[count.index]
  availability_zone = local.azs[count.index]
  tags              = { Name = "${var.name_prefix}-data-${local.azs[count.index]}", tier = "data", component = "network" }
}

# ------------------------------------------------------------------ routing
resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name_prefix}-public", component = "network" }
}

resource "aws_route" "public_internet" {
  route_table_id         = aws_route_table.public.id
  destination_cidr_block = "0.0.0.0/0"
  gateway_id             = aws_internet_gateway.this.id
}

resource "aws_route_table_association" "public" {
  count          = var.az_count
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

resource "aws_eip" "nat" {
  count  = local.nat_count
  domain = "vpc"
  tags   = { Name = "${var.name_prefix}-nat-${count.index}", component = "network" }
}

resource "aws_nat_gateway" "this" {
  count         = local.nat_count
  allocation_id = aws_eip.nat[count.index].id
  subnet_id     = aws_subnet.public[count.index].id
  tags          = { Name = "${var.name_prefix}-nat-${count.index}", component = "network" }

  depends_on = [aws_internet_gateway.this]
}

# One app route table per AZ so per-AZ NAT keeps traffic in its AZ; with a single NAT every table
# points at NAT 0 (cross-AZ data charges, accepted for the course environment).
resource "aws_route_table" "app" {
  count  = var.az_count
  vpc_id = aws_vpc.this.id
  tags   = merge(local.emr_tag, { Name = "${var.name_prefix}-app-${local.azs[count.index]}", component = "network" })
}

resource "aws_route" "app_nat" {
  count                  = local.nat_count == 0 ? 0 : var.az_count
  route_table_id         = aws_route_table.app[count.index].id
  destination_cidr_block = "0.0.0.0/0"
  nat_gateway_id         = aws_nat_gateway.this[local.nat_count == 1 ? 0 : count.index].id
}

resource "aws_route_table_association" "app" {
  count          = var.az_count
  subnet_id      = aws_subnet.app[count.index].id
  route_table_id = aws_route_table.app[count.index].id
}

# Data tier: local routes and the gateway endpoints only. No internet route.
resource "aws_route_table" "data" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${var.name_prefix}-data", component = "network" }
}

resource "aws_route_table_association" "data" {
  count          = var.az_count
  subnet_id      = aws_subnet.data[count.index].id
  route_table_id = aws_route_table.data.id
}

# ------------------------------------------------------------------ gateway endpoints (no hourly cost)
data "aws_region" "current" {}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${data.aws_region.current.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = concat(aws_route_table.app[*].id, [aws_route_table.data.id])
  tags              = { Name = "${var.name_prefix}-s3", component = "network" }
}

resource "aws_vpc_endpoint" "dynamodb" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${data.aws_region.current.region}.dynamodb"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = aws_route_table.app[*].id
  tags              = { Name = "${var.name_prefix}-dynamodb", component = "network" }
}

# ------------------------------------------------------------------ interface endpoints (optional, hourly cost per AZ)
resource "aws_vpc_endpoint" "interface" {
  for_each = toset(var.interface_endpoint_services)

  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${data.aws_region.current.region}.${each.value}"
  vpc_endpoint_type   = "Interface"
  private_dns_enabled = true
  subnet_ids          = aws_subnet.app[*].id
  security_group_ids  = [aws_security_group.endpoints.id]
  tags                = { Name = "${var.name_prefix}-${each.value}", component = "network" }
}

# ------------------------------------------------------------------ security groups
resource "aws_security_group" "alb" {
  name        = "${var.name_prefix}-alb"
  description = "ScholarChain public ALB: approved ingress CIDRs only"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name_prefix}-alb", component = "network" }
}

resource "aws_security_group" "api" {
  name        = "${var.name_prefix}-api"
  description = "ScholarChain API tasks: ingress from the ALB only"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name_prefix}-api", component = "network" }
}

resource "aws_security_group" "worker" {
  name        = "${var.name_prefix}-worker"
  description = "ScholarChain ingestion and loader tasks: no ingress"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name_prefix}-worker", component = "network" }
}

resource "aws_security_group" "neptune" {
  name        = "${var.name_prefix}-neptune"
  description = "ScholarChain Neptune: 8182 from api and worker tasks only"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name_prefix}-neptune", component = "network" }
}

resource "aws_security_group" "endpoints" {
  name        = "${var.name_prefix}-endpoints"
  description = "ScholarChain interface VPC endpoints: 443 from in-VPC workloads"
  vpc_id      = aws_vpc.this.id
  tags        = { Name = "${var.name_prefix}-endpoints", component = "network" }
}

resource "aws_vpc_security_group_ingress_rule" "alb_listener" {
  for_each = { for p in setproduct(var.alb_ingress_cidrs, var.alb_listener_ports) : "${p[0]}-${p[1]}" => p }

  security_group_id = aws_security_group.alb.id
  description       = "Approved ingress to the ALB listener"
  cidr_ipv4         = each.value[0]
  from_port         = each.value[1]
  to_port           = each.value[1]
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "alb_to_api" {
  security_group_id            = aws_security_group.alb.id
  description                  = "ALB to API tasks"
  referenced_security_group_id = aws_security_group.api.id
  from_port                    = var.api_container_port
  to_port                      = var.api_container_port
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "api_from_alb" {
  security_group_id            = aws_security_group.api.id
  description                  = "API container port from the ALB"
  referenced_security_group_id = aws_security_group.alb.id
  from_port                    = var.api_container_port
  to_port                      = var.api_container_port
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "neptune_from" {
  for_each = {
    api    = aws_security_group.api.id
    worker = aws_security_group.worker.id
  }
  security_group_id            = aws_security_group.neptune.id
  description                  = "Neptune 8182 from ${each.key} tasks"
  referenced_security_group_id = each.value
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
  ip_protocol                  = "tcp"
}

# Task egress: Neptune by SG reference, and HTTPS (443) for AWS APIs (Bedrock, DynamoDB, S3,
# S3 Vectors, Secrets Manager, ECR, Logs) through the endpoints or the NAT. The AWS public
# endpoints have no fixed CIDR, so 0.0.0.0/0 on 443 is the narrowest workable egress; it is
# egress only and the data tier has no route to it.
resource "aws_vpc_security_group_egress_rule" "tasks_to_neptune" {
  for_each = {
    api    = aws_security_group.api.id
    worker = aws_security_group.worker.id
  }
  security_group_id            = each.value
  description                  = "${each.key} to Neptune"
  referenced_security_group_id = aws_security_group.neptune.id
  from_port                    = var.neptune_port
  to_port                      = var.neptune_port
  ip_protocol                  = "tcp"
}

resource "aws_vpc_security_group_egress_rule" "tasks_https" {
  for_each = {
    api    = aws_security_group.api.id
    worker = aws_security_group.worker.id
  }
  security_group_id = each.value
  description       = "${each.key} HTTPS to AWS APIs (endpoints or NAT)"
  cidr_ipv4         = "0.0.0.0/0"
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
}

resource "aws_vpc_security_group_ingress_rule" "endpoints_from" {
  for_each = {
    api    = aws_security_group.api.id
    worker = aws_security_group.worker.id
  }
  security_group_id            = aws_security_group.endpoints.id
  description                  = "HTTPS from ${each.key}"
  referenced_security_group_id = each.value
  from_port                    = 443
  to_port                      = 443
  ip_protocol                  = "tcp"
}
