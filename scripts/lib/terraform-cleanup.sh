# shellcheck shell=bash
# terraform-cleanup.sh - the Terraform mode of scripts/cleanup.sh (Phase 12): destroy one
# EPHEMERAL Terraform environment through a reviewed, checksummed, SAVED destroy plan.
#
# Owner: infra-engineer (scripts/**). Sourced by scripts/cleanup.sh only when its first argument is
#   --terraform-env; never executed directly. Executor: the HUMAN only (docs/agents.md section 6:
#   cleanup.sh is human-only, permission deny; lifecycle L23 with pre- and post-cleanup inventories).
#   Refuses when CLAUDECODE is set (defense in depth; the fence is the permission deny and the hooks).
#
# MODES
#   dry run (default)  terraform init (real backend), 'terraform state list' -> PRE-CLEANUP
#                      INVENTORY (every resource printed), 'terraform plan -destroy -out
#                      destroy.tfplan', the FULL destroy plan text, its sha256, and every refusal,
#                      all in a new evidence directory. No AWS mutation.
#   --execute --plan-dir <that dry-run evidence directory>
#                      Does NOT re-plan (a new plan file never has the same bytes). It copies the
#                      saved destroy.tfplan into a new evidence directory, requires its sha256 to
#                      equal --approved-destroy-plan-sha256, recomputes every refusal from
#                      'terraform show -json' of that copy (never from the dry run's side files),
#                      requires --account and --region equal to the plan, reads a typed
#                      confirmation from /dev/tty, applies exactly that saved file, then writes the
#                      POST-CLEANUP INVENTORY (state list) and verifies it is empty. Terraform itself
#                      rejects the saved plan if the state changed after the dry run.
# REFUSALS
#   environment_kind is not 'ephemeral' (persistent environments are never destroyed by a script);
#   cleanup_mode was not applied first, i.e. any resource in the plan's prior state still has
#   deletion protection on (DynamoDB tables, Neptune cluster, ALB) or force_destroy/force_delete off
#   (S3 buckets, the vector bucket, ECR). The QueryAudit table is always protected (Phase 9,
#   hard-wired) and therefore always listed: removing it needs a reviewed change to
#   modules/serving-tables first. Also: a dirty tree; account or Region mismatch; plan JSON that
#   cannot be read (fail closed).
# PRESERVATION (Phase 13; cleanup policy: keep state, logs, and final reports)
#   - Terraform state lives in the separate bootstrap/state-backend root and is never in this
#     destroy plan; the local evidence directories are outside the repository and untouched.
#   - The destroy removes the environment's buckets (raw, curated, artifacts, logs), log groups,
#     and tables with their contents (cleanup mode turned force_destroy on). The dry run lists every
#     such record-holding resource as a PRESERVE line, so the human sees what is lost.
#   - --execute therefore REQUIRES --preserved-evidence-archive <archive.tar.gz>: a sealed archive
#     from scripts/archive-evidence.sh (outside the repository, with its .sha256 file matching, and
#     holding SHA256SUMS). Its path and sha256 are recorded in preservation.txt before anything is
#     destroyed. An S3 copy inside this environment does not count: it is destroyed with it.
# Every command's status is checked explicitly: cleanup.sh calls tc_main outside any '||' or 'if'
#   context, so errexit stays in force, and each Terraform and jq step also tests its own result.
# Order for a course teardown (human): set settings.cleanup_mode = true in course.tfvars, commit,
#   plan.sh + approval + deploy.sh (turns protection off), then this dry run, then --execute.
#
# USAGE: bash scripts/cleanup.sh --terraform-env <env> --backend-config <file>
#        [--execute --plan-dir <dry-run evidence dir> --approved-destroy-plan-sha256 <hex>
#         --account <12 digits> --region <code> --preserved-evidence-archive <archive.tar.gz>]
# Environment: AWS_PROFILE, SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, SCHOLARCHAIN_EVIDENCE_ROOT, and the
#   TF_VAR_* inputs of scripts/plan.sh (dry run only).

# tc_refusals <plan json> <out file>: one line per refusal; returns non-zero when the JSON is not a
# readable destroy plan (fail closed).
tc_refusals() {
  jq -e '(.variables | type) == "object" and ((.resource_changes // []) | type) == "array"' "$1" > /dev/null || return 1
  jq -r '
    (.variables.settings.value.environment_kind // "unknown") as $kind
    | (if $kind != "ephemeral" then "environment_kind is \($kind); only an ephemeral environment may be destroyed by cleanup.sh" else empty end),
      ((.prior_state.values.root_module // {}) | .. | objects | select(has("type") and has("values") and has("address")) |
        (if (.type == "aws_dynamodb_table" and .values.deletion_protection_enabled == true) then "\(.address): DynamoDB deletion protection is on"
         elif (.type == "aws_neptune_cluster" and .values.deletion_protection == true) then "\(.address): Neptune deletion protection is on"
         elif (.type == "aws_lb" and .values.enable_deletion_protection == true) then "\(.address): ALB deletion protection is on"
         elif (.type == "aws_s3_bucket" and .values.force_destroy != true) then "\(.address): force_destroy is off (a non-empty bucket would block the destroy)"
         elif (.type == "aws_s3vectors_vector_bucket" and .values.force_destroy != true) then "\(.address): force_destroy is off"
         elif (.type == "aws_ecr_repository" and .values.force_delete != true) then "\(.address): force_delete is off"
         else empty end))
  ' "$1" > "$2" || return 1
}

tc_main() {
  local env_name='' backend='' execute=0 approved='' arg_account='' arg_region='' plan_dir='' preserved=''
  [ "${1:-}" = --terraform-env ] || sc_die "internal: tc_main expects --terraform-env first"
  while [ "$#" -gt 0 ]; do
    case "$1" in
      --terraform-env) [ -n "${2:-}" ] || sc_die "--terraform-env needs a value"; env_name="$2"; shift 2 ;;
      --backend-config) [ -n "${2:-}" ] || sc_die "--backend-config needs a value"; backend="$2"; shift 2 ;;
      --execute) execute=1; shift ;;
      --plan-dir) [ -n "${2:-}" ] || sc_die "--plan-dir needs a value"; plan_dir="$2"; shift 2 ;;
      --approved-destroy-plan-sha256) [ -n "${2:-}" ] || sc_die "option needs a value"; approved="$2"; shift 2 ;;
      --account) [ -n "${2:-}" ] || sc_die "--account needs a value"; arg_account="$2"; shift 2 ;;
      --region) [ -n "${2:-}" ] || sc_die "--region needs a value"; arg_region="$2"; shift 2 ;;
      --preserved-evidence-archive) [ -n "${2:-}" ] || sc_die "--preserved-evidence-archive needs a value"; preserved="$2"; shift 2 ;;
      *) sc_die "unknown argument in --terraform-env mode: $1" ;;
    esac
  done
  if [ "$execute" = 1 ]; then
    [ -n "$plan_dir" ] || sc_die "--execute needs --plan-dir <the dry run's evidence directory>"
    [[ "$approved" =~ ^[0-9a-f]{64}$ ]] || sc_die "--execute needs --approved-destroy-plan-sha256 <64 hex>"
    [ -n "$arg_account" ] && [ -n "$arg_region" ] || sc_die "--execute needs --account and --region"
    [ -n "$preserved" ] || sc_die "--execute needs --preserved-evidence-archive <archive.tar.gz from scripts/archive-evidence.sh> (cleanup policy: final reports are kept outside the environment)"
  else
    [ -z "$plan_dir" ] && [ -z "$approved" ] && [ -z "$preserved" ] || sc_die "--plan-dir, --approved-destroy-plan-sha256, and --preserved-evidence-archive belong to --execute"
  fi

  # shellcheck source=deploy-common.sh
  . "$SC_LIB_DIR/deploy-common.sh"
  # shellcheck disable=SC2034 # read by the sourced helpers
  SC_TAG='[cleanup-terraform]'

  [ -z "${CLAUDECODE:-}" ] ||
    sc_die "scripts/cleanup.sh is human-only (docs/agents.md section 6); run it from your own terminal, not from an agent session"
  case "$(uname -s)" in Linux | Darwin) ;; *) sc_die "run this script in WSL Ubuntu or another Linux or macOS shell" ;; esac

  dc_step PRECHECK
  dc_require_tools terraform git jq sha256sum timeout tee
  local env_dir account evidence
  env_dir="$(dc_env_dir "$env_name")"
  [ -f "$backend" ] || sc_die "--backend-config file not found: $backend"
  dc_only_profile_credentials
  account="$(dc_expected_account)"
  export TF_VAR_expected_account_id="$account"
  dc_require_clean_tree
  export TF_VAR_image_tag="$SC_GIT_SHA" TF_VAR_source_git_sha="$SC_GIT_SHA" TF_VAR_source_git_dirty=false
  evidence="$(dc_evidence_dir cleanup-terraform "$env_name" "$([ "$execute" = 1 ] && echo execute || echo dry-run)")"
  exec > >(tee -a "$evidence/run.log") 2>&1
  sc_note "environment=$env_name account=$account git=$SC_GIT_SHA mode=$([ "$execute" = 1 ] && echo execute || echo dry-run) evidence=$evidence"
  dc_ok PRECHECK

  dc_step INIT
  if ! dc_tf "$env_dir" 1800 init -input=false -no-color -reconfigure -lockfile=readonly -backend-config="$backend"; then
    dc_fail "INIT terraform init failed"
  fi
  dc_ok INIT

  dc_step PRE-CLEANUP-INVENTORY
  if ! dc_tf "$env_dir" 600 state list > "$evidence/pre-inventory.txt"; then
    dc_fail "PRE-CLEANUP-INVENTORY terraform state list failed"
  fi
  sed 's/^/    /' "$evidence/pre-inventory.txt"
  local n_pre
  n_pre="$(grep -c . "$evidence/pre-inventory.txt" || true)"
  dc_ok "PRE-CLEANUP-INVENTORY resources=$n_pre"

  local plan_file="$evidence/destroy.tfplan" sha
  if [ "$execute" = 0 ]; then
    dc_step PLAN-DESTROY
    if ! dc_tf "$env_dir" 3600 plan -destroy -input=false -no-color -lock-timeout=300s \
      -var-file="$env_name.tfvars" -out="$plan_file"; then
      dc_fail "PLAN-DESTROY terraform plan -destroy failed"
    fi
    if ! dc_tf "$env_dir" 600 show -no-color "$plan_file" > "$evidence/destroy-plan.txt"; then
      dc_fail "PLAN-DESTROY terraform show failed"
    fi
    cat "$evidence/destroy-plan.txt"
  else
    dc_step LOAD-SAVED-PLAN
    [ -f "$plan_dir/destroy.tfplan" ] || sc_die "$plan_dir has no destroy.tfplan (pass the dry run's evidence directory)"
    cp -- "$plan_dir/destroy.tfplan" "$plan_file"
  fi
  sha="$(sc_sha256 "$plan_file")"
  printf '%s  destroy.tfplan\n' "$sha" > "$evidence/destroy-plan.sha256"
  if [ "$execute" = 1 ]; then
    [ "$sha" = "$approved" ] || sc_die "saved destroy plan sha256 $sha is not --approved-destroy-plan-sha256 $approved"
  fi
  if ! dc_tf "$env_dir" 600 show -json "$plan_file" > "$evidence/destroy-plan.json"; then
    dc_fail "terraform show -json of the destroy plan failed"
  fi
  [ -s "$evidence/destroy-plan.json" ] || dc_fail "terraform show -json produced no output; refusing"
  dc_ok "DESTROY-PLAN destroy_plan_sha256=$sha"

  dc_step REFUSALS
  local plan_region refusals deletes
  tc_refusals "$evidence/destroy-plan.json" "$evidence/refusals.txt" ||
    dc_fail "REFUSALS the destroy plan JSON is not readable (no variables or resource_changes); refusing"
  plan_region="$(jq -r '.variables.aws_region.value // empty' "$evidence/destroy-plan.json")"
  [ -n "$plan_region" ] || printf 'plan has no aws_region variable\n' >> "$evidence/refusals.txt"
  if [ "$execute" = 1 ]; then
    [ "$plan_region" = "$arg_region" ] || printf 'plan Region %s differs from --region %s\n' "$plan_region" "$arg_region" >> "$evidence/refusals.txt"
    [ "$arg_account" = "$account" ] || printf -- '--account %s differs from SCHOLARCHAIN_EXPECTED_ACCOUNT_ID\n' "$arg_account" >> "$evidence/refusals.txt"
  fi
  deletes="$(jq '[(.resource_changes // [])[] | select(.change.actions | index("delete"))] | length' "$evidence/destroy-plan.json")" ||
    dc_fail "REFUSALS could not count deletions"
  [[ "$deletes" =~ ^[0-9]+$ ]] || dc_fail "REFUSALS deletion count is not a number"
  refusals="$(grep -c . "$evidence/refusals.txt" || true)"
  sed 's/^/    REFUSAL: /' "$evidence/refusals.txt"
  dc_ok "REFUSALS count=$refusals deletes=$deletes (apply settings.cleanup_mode = true through plan.sh and deploy.sh first)"

  dc_step PRESERVATION
  # Record-holding resources this destroy removes with their contents.
  jq -r '(.resource_changes // [])[] | select((.change.actions | index("delete")) and
      (.type == "aws_s3_bucket" or .type == "aws_s3vectors_vector_bucket" or .type == "aws_cloudwatch_log_group" or .type == "aws_dynamodb_table"))
    | "PRESERVE\t\(.type)\t\(.address)\t\(.change.before.bucket // .change.before.name // .change.before.vector_bucket_name // "")"' \
    "$evidence/destroy-plan.json" > "$evidence/preserve.txt" || dc_fail "PRESERVATION could not list record-holding resources"
  sed 's/^/    /' "$evidence/preserve.txt"
  sc_note "kept: Terraform state (bootstrap/state-backend, not in this plan) and the local evidence directories"
  if [ "$execute" = 1 ]; then
    case "$preserved" in /*) ;; *) sc_die "--preserved-evidence-archive must be an absolute path" ;; esac
    ! sc_is_inside_repo "$preserved" || sc_die "--preserved-evidence-archive must be outside the repository"
    [[ "$preserved" == *.tar.gz ]] && [ -f "$preserved" ] && [ ! -L "$preserved" ] || sc_die "--preserved-evidence-archive is not a .tar.gz file: $preserved"
    [ -f "$preserved.sha256" ] || sc_die "missing $preserved.sha256 (seal the archive with scripts/archive-evidence.sh)"
    local psha
    psha="$(sc_sha256 "$preserved")"
    [ "$(cut -d' ' -f1 "$preserved.sha256")" = "$psha" ] || sc_die "$preserved does not match its .sha256 file"
    # Listing to a file first: 'tar | grep -q' would end tar with SIGPIPE and fail under pipefail.
    timeout 300 tar -tzf "$preserved" > "$evidence/preserved-archive-listing.txt" || sc_die "$preserved is not a readable tar.gz archive"
    grep -qE '(^|/)SHA256SUMS$' "$evidence/preserved-archive-listing.txt" || sc_die "$preserved holds no SHA256SUMS (not an archive-evidence.sh archive)"
    printf 'archive=%s\nsha256=%s\nrecordedAt=%s\n' "$preserved" "$psha" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$evidence/preservation.txt"
    dc_ok "PRESERVATION archive=$preserved sha256=$psha"
  else
    dc_ok "PRESERVATION record_holders=$(grep -c . "$evidence/preserve.txt" || true) (--execute will require --preserved-evidence-archive)"
  fi

  if [ "$execute" = 0 ]; then
    local st=READY
    [ "$refusals" = 0 ] || st=NOT_READY
    sc_note "next (human): bash scripts/archive-evidence.sh --gather ... (final reports), then add --execute --plan-dir $evidence --approved-destroy-plan-sha256 $sha --account $account --region $plan_region --preserved-evidence-archive <archive.tar.gz>"
    printf 'DONE mode=dry-run status=%s resources=%s deletes=%s refusals=%s destroy_plan_sha256=%s aws_mutations=0 evidence=%s\n' \
      "$st" "$n_pre" "$deletes" "$refusals" "$sha" "$evidence"
    [ "$st" = READY ] && return 0
    return 2
  fi
  if [ "$refusals" != 0 ]; then
    printf 'DONE mode=execute status=REFUSED refusals=%s destroy_plan_sha256=%s aws_mutations=0 evidence=%s\n' "$refusals" "$sha" "$evidence"
    return 2
  fi

  dc_step CONFIRM
  { : < /dev/tty; } 2>/dev/null || sc_die "no terminal: the confirmation is read from /dev/tty"
  local phrase="DESTROY $deletes IN $account $plan_region" answer=''
  printf 'This destroys %s resources of %s (see destroy-plan.txt of the dry run) and cannot be undone.\nType exactly "%s" within 120s:\n> ' "$deletes" "$env_name" "$phrase" > /dev/tty
  IFS= read -r -t 120 answer < /dev/tty || sc_die "no confirmation within 120s; nothing was destroyed"
  [ "$answer" = "$phrase" ] || sc_die "the confirmation did not match; nothing was destroyed"
  dc_ok "CONFIRM at $(date -u +%Y-%m-%dT%H:%M:%SZ)"

  dc_step DESTROY
  local rc=0
  dc_tf "$env_dir" 7200 apply -input=false -no-color -lock-timeout=300s "$plan_file" || rc=$?

  dc_step POST-CLEANUP-INVENTORY
  local inv_ok=1
  dc_tf "$env_dir" 600 state list > "$evidence/post-inventory.txt" || inv_ok=0
  sed 's/^/    /' "$evidence/post-inventory.txt"
  local n_post
  n_post="$(grep -c . "$evidence/post-inventory.txt" || true)"
  if [ "$rc" = 0 ] && [ "$inv_ok" = 1 ] && [ "$n_post" = 0 ]; then
    printf 'DONE mode=execute status=COMPLETE destroyed=%s remaining=0 destroy_plan_sha256=%s evidence=%s\n' "$deletes" "$sha" "$evidence"
    return 0
  fi
  printf 'DONE mode=execute status=INCOMPLETE apply_rc=%s inventory_ok=%s remaining=%s destroy_plan_sha256=%s evidence=%s\n' "$rc" "$inv_ok" "$n_post" "$sha" "$evidence"
  return 1
}
