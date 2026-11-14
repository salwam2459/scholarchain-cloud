# Pinned versions of this environment root. Owner: infra-engineer.
# Terraform CLI: any 1.x from 1.10 (S3 backend native locking, use_lockfile). The AWS provider is
# pinned exactly; .terraform.lock.hcl in this directory records its checksums and is committed.
# 6.73.0 was selected by 'terraform init -backend=false' in Phase 12 and its schema (including
# aws_s3vectors_vector_bucket, aws_s3vectors_index, aws_s3vectors_vector_bucket_policy) validated
# this configuration. Upgrading is a dependency change with its own plan review.
terraform {
  required_version = ">= 1.10.0, < 2.0.0"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "= 6.73.0"
    }
  }

  # Remote state: S3 with native lock files. Settings come from a partial configuration file
  # (backend.hcl, copied from backend.hcl.example and kept outside Git history if it names the
  # account): terraform init -backend-config=backend.hcl. See infra/terraform/README.md.
  backend "s3" {}
}
