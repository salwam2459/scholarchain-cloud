# shellcheck shell=bash
# deploy-common.sh - shared helpers for plan.sh, deploy.sh, rollback.sh, smoke-test.sh,
# package.sh, archive-evidence.sh, check.sh, and the Terraform mode of cleanup.sh.
#
# Owner: infra-engineer (scripts/**). Sourced, never executed. Reuses pipeline-common.sh (step
# markers, sc_die, sc_sha256, sc_git_state, sc_is_inside_repo) and adds:
#   - greppable markers: '::step:: [tag] NAME', '::ok:: [tag] NAME', '::fail:: [tag] NAME reason'
#     (in addition to the '==> [tag]' lines of pipeline-common.sh)
#   - environment-name and Git-SHA validation, the clean-tree gate, the evidence directory
#   - Terraform invocation helpers that never prompt and never truncate output
#   - plan summary extraction from 'terraform show -json' (jq)
# Nothing here calls AWS or Terraform on its own; callers decide.

# pipeline-common.sh declares readonly variables, so it is sourced only once (cleanup.sh has
# already sourced it when it dispatches to the Terraform mode).
if ! declare -F sc_git_state > /dev/null; then
  # shellcheck source=pipeline-common.sh
  . "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pipeline-common.sh"
fi

dc_step() { printf '::step:: %s %s\n' "$SC_TAG" "$*"; }
dc_ok() { printf '::ok:: %s %s\n' "$SC_TAG" "$*"; }
dc_fail() { printf '::fail:: %s %s\n' "$SC_TAG" "$*" >&2; exit 1; }

DC_TF_ROOT="$SC_REPO_ROOT/infra/terraform"
readonly DC_TF_ROOT
# shellcheck disable=SC2034 # used by plan.sh and deploy.sh
readonly DC_PLAN_SCHEMA='scholarchain-plan-v1'

# Resource types whose replacement or deletion loses data. A plan that replaces or deletes one is
# flagged and deploy.sh refuses it unless the human approved that exact count.
DC_STATEFUL_TYPES='["aws_s3_bucket","aws_s3vectors_vector_bucket","aws_s3vectors_index","aws_dynamodb_table","aws_neptune_cluster","aws_neptune_cluster_instance","aws_kms_key","aws_ecr_repository","aws_sqs_queue","aws_cloudwatch_log_group"]'
# Resource types that change permissions; listed separately in the summary for the security review.
DC_IAM_TYPES='["aws_iam_role","aws_iam_policy","aws_iam_role_policy","aws_iam_role_policy_attachment","aws_iam_instance_profile","aws_kms_key","aws_s3_bucket_policy","aws_s3vectors_vector_bucket_policy","aws_sqs_queue_policy","aws_sns_topic_policy","aws_security_group","aws_vpc_security_group_ingress_rule","aws_vpc_security_group_egress_rule","aws_s3_bucket_public_access_block"]'
# Resource types with a material hourly or capacity cost.
DC_COST_TYPES='["aws_nat_gateway","aws_neptune_cluster_instance","aws_emr_cluster","aws_lb","aws_vpc_endpoint","aws_ecs_service","aws_emr_instance_group"]'

# dc_require_tools <tool>...
dc_require_tools() {
  local t
  for t in "$@"; do command -v "$t" >/dev/null 2>&1 || sc_die "'$t' is not installed"; done
}

# dc_env_dir <env>: validates the name and prints the environment directory.
dc_env_dir() {
  [[ "$1" =~ ^[a-z][a-z0-9]{1,15}$ ]] || sc_die "environment name '$1' must be 2-16 of a-z 0-9 starting with a letter, no '-' (matches modules/stack)"
  local d="$DC_TF_ROOT/environments/$1"
  [ -d "$d" ] || sc_die "no environment directory $d"
  [ -f "$d/$1.tfvars" ] || sc_die "missing variable file $d/$1.tfvars"
  printf '%s' "$d"
}

# dc_require_clean_tree: refuses a dirty working tree (tracked or untracked changes).
dc_require_clean_tree() {
  sc_git_state
  [ "$SC_GIT_DIRTY" = 0 ] || {
    git -C "$SC_REPO_ROOT" status --porcelain >&2
    sc_die "the working tree is dirty; commit or remove the changes above first"
  }
}

# dc_only_profile_credentials: refuses static credentials in the environment (names checked only).
dc_only_profile_credentials() {
  local v
  for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN; do
    [ -z "${!v:-}" ] || sc_die "environment variable $v is set; unset it so that only the named AWS_PROFILE is used"
  done
  [ -n "${AWS_PROFILE:-}" ] || sc_die "AWS_PROFILE must name the profile to use"
  [[ "$AWS_PROFILE" =~ ^[A-Za-z0-9._-]+$ ]] || sc_die "AWS_PROFILE has unexpected characters"
}

# dc_expected_account: prints SCHOLARCHAIN_EXPECTED_ACCOUNT_ID after validation.
dc_expected_account() {
  local a="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
  [[ "$a" =~ ^[0-9]{12}$ ]] && [ "$a" != 000000000000 ] || sc_die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be the real 12-digit account ID"
  printf '%s' "$a"
}

# dc_evidence_dir <kind> <env> <label>: creates and prints a new evidence directory outside the
# repository under SCHOLARCHAIN_EVIDENCE_ROOT (absolute). Never reuses a directory.
dc_evidence_dir() {
  local root="${SCHOLARCHAIN_EVIDENCE_ROOT:-}" d
  case "$root" in /*) ;; *) sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must be an absolute path outside the repository" ;; esac
  [[ "$root/" != */../* ]] || sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must not contain '..'"
  ! sc_is_inside_repo "$root" || sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must be outside the repository"
  d="$root/$1/$2/$(date -u +%Y%m%dT%H%M%SZ)-$3"
  [ ! -e "$d" ] || sc_die "evidence directory already exists: $d"
  mkdir -p -- "$d"
  printf '%s' "$d"
}

# dc_tf <dir> <timeout seconds> <args...>: terraform with no prompts and no color. Output is
# passed through untouched (never truncated); the caller tees it into the evidence directory.
dc_tf() {
  local dir="$1" secs="$2"
  shift 2
  TF_IN_AUTOMATION=1 TF_INPUT=0 timeout --kill-after=30s "$secs" terraform -chdir="$dir" "$@"
}

# dc_plan_summary <plan.json>: one 'key=value' line per count, then the itemised lists.
# Counts: add, change, destroy, replace, import, noop; stateful replacements and deletions; IAM and
# security-relevant changes; high-cost resources created.
dc_plan_summary() {
  jq -r --argjson st "$DC_STATEFUL_TYPES" --argjson iam "$DC_IAM_TYPES" --argjson cost "$DC_COST_TYPES" '
    def acts: .change.actions;
    def is_replace: (acts | index("delete") != null and index("create") != null);
    (.resource_changes // []) as $rc
    | [$rc[] | select(acts == ["create"])] as $add
    | [$rc[] | select(acts == ["update"])] as $chg
    | [$rc[] | select(acts == ["delete"])] as $del
    | [$rc[] | select(is_replace)] as $rep
    | [$rc[] | select(.change.importing != null)] as $imp
    | [$rc[] | select((is_replace or acts == ["delete"]) and (.type as $t | $st | index($t) != null))] as $stateful
    | [$rc[] | select((acts != ["no-op"] and acts != ["read"]) and (.type as $t | $iam | index($t) != null))] as $sec
    | [$rc[] | select((acts | index("create") != null) and (.type as $t | $cost | index($t) != null))] as $hc
    | "add=\($add | length)",
      "change=\($chg | length)",
      "destroy=\($del | length)",
      "replace=\($rep | length)",
      "import=\($imp | length)",
      "stateful_replace_or_delete=\($stateful | length)",
      "security_changes=\($sec | length)",
      "high_cost_creates=\($hc | length)",
      ($stateful[] | "STATEFUL\t\(.change.actions | join("+"))\t\(.address)"),
      ($rep[] | "REPLACE\t\(.address)"),
      ($del[] | "DESTROY\t\(.address)"),
      ($imp[] | "IMPORT\t\(.address)"),
      ($sec[] | "SECURITY\t\(.change.actions | join("+"))\t\(.address)"),
      ($hc[] | "COST\t\(.address)")
  ' "$1"
}

# dc_summary_value <summary file> <key>
dc_summary_value() { sed -n "s/^$2=//p" "$1" | head -n 1; }
