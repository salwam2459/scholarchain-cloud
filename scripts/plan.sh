#!/usr/bin/env bash
# plan.sh - non-destructive Terraform plan of one ScholarChain environment, saved with its checksum.
#
# Owner: infra-engineer (scripts/**). Executor: infra-engineer (docs/agents.md section 6,
#   permission ask), and the human. Only when the work order authorizes a plan against an account.
#
# WHAT IT DOES
#   init (real S3 backend, partial config from --backend-config, lock file read-only), validate,
#   plan -out with <env>.tfvars and TF_VAR_* inputs, then writes into a NEW evidence directory:
#     plan.tfplan     the saved plan (the only thing deploy.sh will apply)
#     plan.sha256     sha256 of plan.tfplan: the checksum the human records in human-gate.md
#     plan.txt        the FULL 'terraform show' text (also printed in full to stdout; never truncated)
#     plan.json       'terraform show -json' (input of the summary)
#     summary.txt     add, change, destroy, replace, import counts; stateful replacements and
#                     deletions; IAM and security changes; high-cost creates
#     (summary.txt and metadata.txt are for human review only: deploy.sh recomputes every gate
#      from 'terraform show -json plan.tfplan' after the checksum matches, because these side
#      files are not covered by the checksum)
#     metadata.txt    schema, environment, git SHA, image tag, dirty flag, account, Region,
#                     Terraform version, lock-file sha256
# WHAT IT NEVER DOES
#   apply, destroy, import outside a reviewed import block, state surgery, prompt, or print a
#   secret (Terraform holds none: secrets are ARNs). It refuses static AWS keys in the environment.
#
# REQUIRED ENVIRONMENT (names only; values are the human's and are never committed)
#   AWS_PROFILE                        the planning profile (read access is enough for plan)
#   SCHOLARCHAIN_EXPECTED_ACCOUNT_ID   12-digit account; becomes TF_VAR_expected_account_id
#   SCHOLARCHAIN_EVIDENCE_ROOT         absolute directory outside the repository
#   TF_VAR_tag_course, TF_VAR_tag_owner, TF_VAR_bucket_name_suffix
# OPTIONAL: TF_VAR_api_key_secret_arn, TF_VAR_alb_ingress_cidrs, TF_VAR_alert_email_addresses,
#   TF_VAR_deployer_trusted_principal_arns, TF_VAR_phase8_import (course).
#
# USAGE: bash scripts/plan.sh <env> --backend-config <file> [--image-tag <40-hex sha>]
#        [--allow-dirty] [--timeout-minutes N]
#   --image-tag   default: git HEAD. The image is tagged with this SHA by scripts/package.sh.
#   --allow-dirty plan a dirty tree for review only; metadata records dirty=1 and deploy.sh refuses
#                 such a plan.
# Step markers: '::step:: [plan] NAME', '::ok:: [plan] NAME', '::fail:: [plan] NAME'.
# Exit codes: 0 plan saved (with or without changes); 1 Terraform failed; 2 usage error or refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[plan]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
backend_config=''
image_tag=''
allow_dirty=0
timeout_minutes=30
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --backend-config) need_value "$@"; backend_config="$2"; shift 2 ;;
    --image-tag) need_value "$@"; image_tag="$2"; shift 2 ;;
    --allow-dirty) allow_dirty=1; shift ;;
    --timeout-minutes) need_value "$@"; timeout_minutes="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] || sc_die "usage: bash scripts/plan.sh <env> --backend-config <file>"
sc_uint --timeout-minutes "$timeout_minutes" 5 120
tf_secs=$((timeout_minutes * 60))

dc_step PRECHECK
dc_require_tools terraform git jq sha256sum timeout tee
env_dir="$(dc_env_dir "$env_name")"
[ -n "$backend_config" ] || sc_die "--backend-config <file> is required (copy $env_dir/backend.hcl.example outside the repository)"
[ -f "$backend_config" ] || sc_die "backend config file not found: $backend_config"
dc_only_profile_credentials
account="$(dc_expected_account)"
export TF_VAR_expected_account_id="$account"
for v in TF_VAR_tag_course TF_VAR_tag_owner TF_VAR_bucket_name_suffix; do
  [ -n "${!v:-}" ] || sc_die "$v must be set"
done
sc_git_state
if [ "$SC_GIT_DIRTY" = 1 ] && [ "$allow_dirty" = 0 ]; then
  git -C "$SC_REPO_ROOT" status --porcelain >&2
  sc_die "the working tree is dirty; commit first, or pass --allow-dirty for a review-only plan (deploy.sh refuses it)"
fi
[ -n "$image_tag" ] || image_tag="$SC_GIT_SHA"
[[ "$image_tag" =~ ^[0-9a-f]{40}$ ]] || sc_die "--image-tag must be a full 40-hex Git SHA"
export TF_VAR_image_tag="$image_tag"
# Provenance as plan inputs: stored in plan.tfplan and so covered by its checksum (deploy.sh reads
# them back from the plan, never from metadata.txt).
export TF_VAR_source_git_sha="$SC_GIT_SHA"
if [ "$SC_GIT_DIRTY" = 1 ]; then TF_VAR_source_git_dirty=true; else TF_VAR_source_git_dirty=false; fi
export TF_VAR_source_git_dirty
lock="$env_dir/.terraform.lock.hcl"
[ -f "$lock" ] || sc_die "missing $lock (the provider lock file is committed)"
evidence="$(dc_evidence_dir plan "$env_name" "${SC_GIT_SHA:0:12}")"
exec > >(tee -a "$evidence/run.log") 2>&1
sc_note "environment=$env_name account=$account profile=$AWS_PROFILE git=$SC_GIT_SHA dirty=$SC_GIT_DIRTY image_tag=$image_tag"
sc_note "evidence=$evidence"
dc_ok PRECHECK

dc_step INIT
dc_tf "$env_dir" "$tf_secs" init -input=false -no-color -reconfigure -lockfile=readonly \
  -backend-config="$backend_config" || dc_fail "INIT terraform init failed"
dc_ok INIT

dc_step VALIDATE
dc_tf "$env_dir" 600 validate -no-color || dc_fail "VALIDATE terraform validate failed"
dc_ok VALIDATE

dc_step PLAN
set +e
dc_tf "$env_dir" "$tf_secs" plan -input=false -no-color -lock-timeout=300s -detailed-exitcode \
  -var-file="$env_name.tfvars" -out="$evidence/plan.tfplan"
plan_rc=$?
set -e
case "$plan_rc" in
  0) has_changes=0 ;;
  2) has_changes=1 ;;
  *) dc_fail "PLAN terraform plan failed (rc=$plan_rc)" ;;
esac
dc_ok "PLAN changes=$has_changes"

dc_step SHOW
# Full text, never filtered or truncated: printed to stdout and saved.
dc_tf "$env_dir" 600 show -no-color "$evidence/plan.tfplan" | tee "$evidence/plan.txt"
dc_tf "$env_dir" 600 show -json "$evidence/plan.tfplan" > "$evidence/plan.json"
dc_ok SHOW

dc_step CHECKSUM
plan_sha="$(sc_sha256 "$evidence/plan.tfplan")"
printf '%s  plan.tfplan\n' "$plan_sha" > "$evidence/plan.sha256"
dc_ok "CHECKSUM plan_sha256=$plan_sha"

dc_step SUMMARY
dc_plan_summary "$evidence/plan.json" > "$evidence/summary.txt"
region="$(jq -r '.configuration.provider_config.aws.expressions.region.constant_value // .variables.aws_region.value // "unknown"' "$evidence/plan.json")"
{
  printf 'schema=%s\nenvironment=%s\ngit_sha=%s\ndirty=%s\nimage_tag=%s\naccount=%s\nregion=%s\n' \
    "$DC_PLAN_SCHEMA" "$env_name" "$SC_GIT_SHA" "$SC_GIT_DIRTY" "$image_tag" "$account" "$region"
  printf 'terraform_version=%s\nlock_sha256=%s\nplan_sha256=%s\nhas_changes=%s\n' \
    "$(terraform version -json | jq -r .terraform_version)" "$(sc_sha256 "$lock")" "$plan_sha" "$has_changes"
} > "$evidence/metadata.txt"
cat "$evidence/summary.txt"
grep -E '^Plan: |^No changes\.' "$evidence/plan.txt" || true
stateful="$(dc_summary_value "$evidence/summary.txt" stateful_replace_or_delete)"
if [ "${stateful:-0}" != 0 ]; then
  sc_warn "the plan replaces or deletes $stateful stateful resources (STATEFUL lines above); deploy.sh refuses it unless the human approves that exact count"
fi
dc_ok SUMMARY

printf 'DONE status=PLANNED environment=%s add=%s change=%s destroy=%s replace=%s import=%s stateful=%s security=%s highCost=%s plan_sha256=%s git_sha=%s dirty=%s evidence=%s\n' \
  "$env_name" \
  "$(dc_summary_value "$evidence/summary.txt" add)" "$(dc_summary_value "$evidence/summary.txt" change)" \
  "$(dc_summary_value "$evidence/summary.txt" destroy)" "$(dc_summary_value "$evidence/summary.txt" replace)" \
  "$(dc_summary_value "$evidence/summary.txt" import)" "$stateful" \
  "$(dc_summary_value "$evidence/summary.txt" security_changes)" "$(dc_summary_value "$evidence/summary.txt" high_cost_creates)" \
  "$plan_sha" "$SC_GIT_SHA" "$SC_GIT_DIRTY" "$evidence"
