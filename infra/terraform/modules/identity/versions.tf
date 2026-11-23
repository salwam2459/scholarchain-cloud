terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = ">= 6.0.0, < 7.0.0"
      # aws.untagged: same account and Region, no default_tags (EC2 Spot service-linked role only).
      configuration_aliases = [aws.untagged]
    }
  }
}
