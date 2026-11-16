# Inputs of the network module. Owner: infra-engineer.

variable "name_prefix" {
  description = "Resource name prefix."
  type        = string
}

variable "vpc_cidr" {
  description = "VPC CIDR. Must be a /16 (split into /20 subnets per tier and AZ)."
  type        = string

  validation {
    condition     = can(cidrhost(var.vpc_cidr, 0)) && endswith(var.vpc_cidr, "/16")
    error_message = "vpc_cidr must be a valid /16 CIDR."
  }
}

variable "az_count" {
  description = "Availability Zones used (2..4)."
  type        = number

  validation {
    condition     = var.az_count >= 2 && var.az_count <= 4
    error_message = "az_count must be 2..4."
  }
}

variable "nat_mode" {
  description = "single (one NAT, course), per-az (one NAT per AZ, persistent), or none (no internet egress; every AWS API then needs an interface endpoint)."
  type        = string

  validation {
    condition     = contains(["single", "per-az", "none"], var.nat_mode)
    error_message = "nat_mode must be single, per-az, or none."
  }
}

variable "interface_endpoint_services" {
  description = "Interface VPC endpoint service suffixes (com.amazonaws.<region>.<suffix>). Each costs per AZ-hour; see the README for the justification of each."
  type        = list(string)
  default     = []

  validation {
    condition = alltrue([for s in var.interface_endpoint_services : contains([
      "ecr.api", "ecr.dkr", "logs", "secretsmanager", "sqs", "sts", "bedrock-runtime", "s3vectors", "states", "elasticmapreduce", "kms", "monitoring",
    ], s)])
    error_message = "interface_endpoint_services contains an unreviewed service suffix."
  }
}

variable "alb_ingress_cidrs" {
  description = "IPv4 CIDRs allowed to reach the ALB listener. The only CIDR ingress in the VPC. Supplied per environment."
  type        = list(string)

  validation {
    condition     = alltrue([for c in var.alb_ingress_cidrs : can(cidrhost(c, 0)) && can(regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}/[0-9]{1,2}$", c))])
    error_message = "alb_ingress_cidrs must be valid IPv4 CIDRs (IPv6 such as ::/0 is not accepted)."
  }
}

variable "alb_listener_ports" {
  description = "ALB listener ports opened to alb_ingress_cidrs (80 for HTTP, 443 for HTTPS)."
  type        = list(number)
}

variable "api_container_port" {
  description = "API container port (scholarchain.api.server.port)."
  type        = number
}

variable "neptune_port" {
  description = "Neptune port."
  type        = number
  default     = 8182
}

variable "enable_flow_logs" {
  description = "Create VPC flow logs (REJECT only) to flow_logs_bucket_arn. A plain bool known at plan time; it alone decides whether the flow log exists. true requires flow_logs_bucket_arn."
  type        = bool
  default     = false
}

variable "flow_logs_bucket_arn" {
  description = "Logs bucket ARN for VPC flow logs. Required when enable_flow_logs = true; ignored otherwise. May be unknown until apply."
  type        = string
  default     = null
}
