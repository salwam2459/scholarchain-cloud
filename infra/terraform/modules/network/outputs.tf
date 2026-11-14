output "vpc_id" {
  description = "VPC ID."
  value       = aws_vpc.this.id
}

output "vpc_cidr" {
  description = "VPC CIDR."
  value       = aws_vpc.this.cidr_block
}

output "public_subnet_ids" {
  description = "Public subnets (ALB, NAT only)."
  value       = aws_subnet.public[*].id
}

output "app_subnet_ids" {
  description = "Private application subnets (ECS, EMR, interface endpoints)."
  value       = aws_subnet.app[*].id
}

output "data_subnet_ids" {
  description = "Private data subnets without internet route (Neptune)."
  value       = aws_subnet.data[*].id
}

output "s3_gateway_endpoint_id" {
  description = "S3 gateway endpoint ID."
  value       = aws_vpc_endpoint.s3.id
}

output "security_group_ids" {
  description = "Security groups by role."
  value = {
    alb       = aws_security_group.alb.id
    api       = aws_security_group.api.id
    worker    = aws_security_group.worker.id
    neptune   = aws_security_group.neptune.id
    endpoints = aws_security_group.endpoints.id
  }
}
