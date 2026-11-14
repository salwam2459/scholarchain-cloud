# Version constraints of the serving-tables child module. Owner: infra-engineer.
#
# A child module states a bounded range; the environment roots (infra/terraform/environments/*)
# pin the exact provider version and commit .terraform.lock.hcl. deletion_protection_enabled on
# aws_dynamodb_table needs a 5.x provider.
# Phase 12: the upper bound moved from < 6.0.0 to < 7.0.0 because the environment roots pin
# hashicorp/aws 6.73.0 (a 6.x release whose schema has the aws_s3vectors_* resources). Only this
# constraint changed; no resource, IAM statement, or variable of this module changed. The Phase 12
# report records the local init and validate run of this module against 6.73.0.
terraform {
  required_version = ">= 1.6.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 5.0.0, < 7.0.0"
    }
  }
}
