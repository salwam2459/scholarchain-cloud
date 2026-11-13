# Version constraints of the serving-tables child module. Owner: infra-engineer.
#
# A child module states a bounded range; the environment root that composes it (Phase 12) pins
# the exact provider version and commits .terraform.lock.hcl. deletion_protection_enabled on
# aws_dynamodb_table needs a 5.x provider. UNVERIFIED in Phase 9: the terraform MCP server did
# not connect, so the registry was not re-checked.
terraform {
  required_version = ">= 1.6.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 5.0.0, < 6.0.0"
    }
  }
}
