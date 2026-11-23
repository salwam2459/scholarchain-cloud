# Provider of this environment root. Owner: infra-engineer.
# allowed_account_ids makes every plan fail unless the credentials resolve to the expected account,
# which scripts/plan.sh passes as TF_VAR_expected_account_id (never committed).
# default_tags apply the required tags to every taggable resource; managed-by = terraform is the
# marker tag scripts/cleanup.sh (Phase 8 mode) refuses to delete.

provider "aws" {
  region              = var.aws_region
  allowed_account_ids = [var.expected_account_id]

  default_tags {
    tags = merge(local.required_tags, {
      "managed-by"                   = "terraform"
      "scholarchain:terraform-stack" = var.environment
    })
  }
}

# Same account and Region guard, no default_tags. Used only for the account-wide EC2 Spot
# service-linked role (modules/identity aws_iam_service_linked_role.ec2_spot), so its tags_all is
# empty and the provider never calls iam:TagRole on an AWS-owned role.
provider "aws" {
  alias               = "untagged"
  region              = var.aws_region
  allowed_account_ids = [var.expected_account_id]
}
