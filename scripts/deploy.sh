#!/usr/bin/env bash
# deploy.sh - apply ONE human-approved saved plan, then verify the deployed revision.
#
# Owner: infra-engineer (scripts/**). Executor: deploy-engineer only (docs/agents.md section 6,
#   lifecycle L17, permission ask), after the human recorded the plan checksum in the phase
#   human-gate.md. The work order must quote that checksum; it is passed as
#   --approved-plan-sha256 (alias --plan-sha256) and compared with the plan file byte for byte.
#
# GATES (any failure refuses before anything changes; exit 2)
#   - clean Git tree
#   - plan.tfplan is copied into this run's evidence directory; sha256 of the COPY equals
#     --approved-plan-sha256 (and plan.sha256 when present). Only that copy is read and applied.
#   - the human approval: --human-gate docs/agent-runs/phase-NN/human-gate.md, as committed at
#     HEAD (never the working copy), holds exactly one record
#       PLAN-APPROVED environment=<env> plan_sha256=<64 hex> git_sha=<40 hex> approver=<handle> approved_on=<YYYY-MM-DD>
#     for this checksum (plan.sh prints it in approval.txt), with the plan's environment and
#     commit, and no line containing PLAN-REVOKED and plan_sha256=<hex> for it. The approval is a
#     whole-line record (bare, or after '- ' or '* ', optionally in one pair of backticks, nothing
#     else on the line), so a quoted or annotated copy approves nothing; a revocation counts
#     wherever it appears on a line (scripts/README.md "Gate record lines")
#   - every other gate is computed from 'terraform show -json' of that checksummed copy, never from
#     metadata.txt or summary.txt (side files the checksum does not cover):
#       variables.environment == <env>; variables.expected_account_id == SCHOLARCHAIN_EXPECTED_ACCOUNT_ID
#       == the caller's account (sts get-caller-identity, read-only); variables.source_git_dirty ==
#       false; variables.image_tag == variables.source_git_sha; and HEAD is that planned commit, or
#       a descendant whose only changes since it are under docs/agent-runs/ or releases/ (so the
#       commit that records the approval does not invalidate the plan; any code change does,
#       including a rename out of a code path: git diff --no-renames lists both paths)
#       stateful replace-or-delete count from resource_changes: in a persistent environment
#       (settings.environment_kind) it must be 0, no override; in an ephemeral one it must be 0 or
#       equal --accept-stateful-changes N (the count the human approved)
#   - when the ECR repository already exists, the image <repo>:<git sha> exists in it
#     (scripts/package.sh pushes it; tags are immutable)
# APPLY: 'terraform apply' of the saved plan file only. A saved plan never prompts and applies
#   exactly what was reviewed; a stale plan (state changed since) is rejected by Terraform itself.
# VERIFY (exit 1 with evidence on any mismatch)
#   - every task definition family's latest revision uses image <repo>:<git sha>
#   - the ECR image digest of that tag is recorded
#   - api service (when enabled): primary deployment uses the planned task definition; it reaches
#     steady state within --stable-timeout-minutes; every running task's container imageDigest
#     equals the ECR digest of <git sha>
#   - outputs.json (terraform output -json) is saved for smoke-test.sh
# RECORD: deployed.json in the evidence directory: environment, planned and HEAD commits, plan
#   sha256, approver and date, image and ECR digest, every task definition family with its
#   deployed revision ARN and image, and the api service's primary task definition and the image
#   digests of its running tasks. deploy-engineer copies it into releases/<release-id>/.
# NEVER: plan, destroy, import, state surgery, prompt, or read a secret value.
#
# USAGE: bash scripts/deploy.sh <env> --plan-dir <evidence dir from plan.sh>
#        --approved-plan-sha256 <hex> --human-gate docs/agent-runs/phase-NN/human-gate.md
#        --backend-config <file> [--accept-stateful-changes N] [--stable-timeout-minutes N]
# Environment: AWS_PROFILE (deployment profile), SCHOLARCHAIN_EXPECTED_ACCOUNT_ID,
#   SCHOLARCHAIN_EVIDENCE_ROOT.
# Step markers: '::step:: [deploy] NAME', '::ok::', '::fail::'. Final line 'DONE status=...'.
# Exit codes: 0 deployed and verified; 1 apply or verification failed; 2 refusal (nothing changed).
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[deploy]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
plan_dir=''
approved_sha=''
backend_config=''
human_gate=''
accept_stateful=0
stable_minutes=15
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --plan-dir) need_value "$@"; plan_dir="$2"; shift 2 ;;
    --approved-plan-sha256 | --plan-sha256) need_value "$@"; approved_sha="$2"; shift 2 ;;
    --human-gate) need_value "$@"; human_gate="$2"; shift 2 ;;
    --backend-config) need_value "$@"; backend_config="$2"; shift 2 ;;
    --accept-stateful-changes) need_value "$@"; accept_stateful="$2"; shift 2 ;;
    --stable-timeout-minutes) need_value "$@"; stable_minutes="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] && [ -n "$plan_dir" ] && [ -n "$approved_sha" ] && [ -n "$backend_config" ] && [ -n "$human_gate" ] ||
  sc_die "usage: bash scripts/deploy.sh <env> --plan-dir <dir> --approved-plan-sha256 <hex> --human-gate docs/agent-runs/phase-NN/human-gate.md --backend-config <file>"
human_gate="${human_gate#./}"
[[ "$approved_sha" =~ ^[0-9a-f]{64}$ ]] || sc_die "--approved-plan-sha256 must be 64 lowercase hex characters"
sc_uint --accept-stateful-changes "$accept_stateful" 0 1000
sc_uint --stable-timeout-minutes "$stable_minutes" 1 60

DONE_PRINTED=0
applied=0
on_exit() {
  local rc=$?
  if [ "$DONE_PRINTED" = 0 ]; then
    local st=FAILED
    case "$rc" in 0) st=DEPLOYED ;; 2) st=REFUSED ;; 130) st=INTERRUPTED ;; esac
    printf 'DONE status=%s rc=%s environment=%s applied=%s evidence=%s\n' "$st" "$rc" "$env_name" "$applied" "${evidence:-none}"
  fi
}
trap on_exit EXIT
trap 'exit 130' INT TERM

# ------------------------------------------------------------------ gates
dc_step PRECHECK
dc_require_tools terraform git jq sha256sum timeout tee aws
env_dir="$(dc_env_dir "$env_name")"
[ -f "$backend_config" ] || sc_die "backend config file not found: $backend_config"
dc_only_profile_credentials
account="$(dc_expected_account)"
export TF_VAR_expected_account_id="$account"
dc_require_clean_tree
[ -f "$plan_dir/plan.tfplan" ] || sc_die "plan directory $plan_dir has no plan.tfplan (run scripts/plan.sh)"
evidence="$(dc_evidence_dir deploy "$env_name" "${SC_GIT_SHA:0:12}")"
exec > >(tee -a "$evidence/run.log") 2>&1
# The copy is what is verified and applied, so the source file cannot change between check and use.
plan_file="$evidence/plan.tfplan"
cp -- "$plan_dir/plan.tfplan" "$plan_file"
actual_sha="$(sc_sha256 "$plan_file")"
[ "$actual_sha" = "$approved_sha" ] || sc_die "plan.tfplan sha256 $actual_sha is not the human-approved $approved_sha"
if [ -f "$plan_dir/plan.sha256" ]; then
  [ "$(cut -d' ' -f1 "$plan_dir/plan.sha256")" = "$actual_sha" ] || sc_die "plan.sha256 in $plan_dir does not match plan.tfplan"
fi
sc_note "environment=$env_name account=$account git=$SC_GIT_SHA plan_sha256=$actual_sha evidence=$evidence"
dc_ok "PRECHECK checksum matches the approval"

dc_step INIT
dc_tf "$env_dir" 1800 init -input=false -no-color -reconfigure -lockfile=readonly \
  -backend-config="$backend_config" || dc_fail "INIT terraform init failed"
dc_ok INIT

# Every remaining gate comes from the checksummed plan itself.
dc_step PLAN-FACTS
dc_tf "$env_dir" 600 show -json "$plan_file" > "$evidence/plan.json" || sc_die "terraform show -json of the approved plan failed"
jq -e '(.format_version | type) == "string" and (.variables | type) == "object" and ((.resource_changes // []) | type) == "array"' \
  "$evidence/plan.json" > /dev/null || sc_die "the approved plan's JSON has no variables or resource_changes; refusing"
pv() { jq -r --arg k "$1" '.variables[$k].value | if type == "string" or type == "boolean" or type == "number" then tostring else error("missing") end' "$evidence/plan.json"; }
p_env="$(pv environment)" || sc_die "the plan has no environment variable"
p_account="$(pv expected_account_id)" || sc_die "the plan has no expected_account_id variable"
p_region="$(pv aws_region)" || sc_die "the plan has no aws_region variable"
p_image="$(pv image_tag)" || sc_die "the plan has no image_tag variable"
p_sha="$(pv source_git_sha)" || sc_die "the plan has no source_git_sha variable (made by an older plan.sh?)"
p_dirty="$(pv source_git_dirty)" || sc_die "the plan has no source_git_dirty variable"
p_kind="$(jq -r '.variables.settings.value.environment_kind // "unknown"' "$evidence/plan.json")"
[ "$p_env" = "$env_name" ] || sc_die "the plan is for environment '$p_env', not '$env_name'"
[ "$p_account" = "$account" ] || sc_die "the plan's account $p_account is not SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
[ "$p_dirty" = false ] || sc_die "the plan was made from a dirty tree (--allow-dirty); it cannot be deployed"
dc_code_equivalent "$p_sha" ||
  sc_die "HEAD $SC_GIT_SHA is not the planned commit $p_sha, nor a descendant that changes only docs/agent-runs/ or releases/"
[ "$p_image" = "$p_sha" ] || sc_die "the planned image tag $p_image is not the planned commit $p_sha; deploy only images built from the deployed code"
image_tag="$p_image"
region="$p_region"
[[ "$region" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || sc_die "the plan's region '$region' is not a Region code"
dc_plan_summary "$evidence/plan.json" > "$evidence/summary.txt" || sc_die "could not summarize the approved plan"
stateful="$(dc_summary_value "$evidence/summary.txt" stateful_replace_or_delete)"
[[ "$stateful" =~ ^[0-9]+$ ]] || sc_die "stateful change count not readable from the approved plan"
if [ "$stateful" != 0 ]; then
  grep "^STATEFUL$(printf '\t')" "$evidence/summary.txt" >&2 || true
  [ "$p_kind" != persistent ] || sc_die "the plan replaces or deletes $stateful stateful resources in persistent environment $env_name; refused without override (this is the prevent_destroy equivalent for persistent environments)"
  [ "$stateful" = "$accept_stateful" ] || sc_die "the plan replaces or deletes $stateful stateful resources; pass --accept-stateful-changes $stateful only if the human approved exactly that"
fi
dc_ok "PLAN-FACTS environment=$p_env kind=$p_kind git=$p_sha head=$SC_GIT_SHA dirty=$p_dirty image=$p_image stateful=$stateful"

dc_step APPROVAL
dc_plan_approval "$human_gate" "$env_name" "$actual_sha" "$p_sha"
dc_ok "APPROVAL $human_gate approver=$DC_APPROVER approved_on=$DC_APPROVED_ON plan_sha256=$actual_sha"

awsj() {
  timeout --kill-after=10s 120 aws --profile "$AWS_PROFILE" --region "$region" --output json \
    --cli-connect-timeout 15 --cli-read-timeout 90 "$@"
}

dc_step IDENTITY
caller="$(awsj sts get-caller-identity | jq -r '.Account | strings')" || sc_die "sts get-caller-identity failed"
[ "$caller" = "$account" ] || sc_die "credentials resolve to account $caller, not $account"
dc_ok "IDENTITY account=$caller region=$region"

# Pre-apply image check when the repository already exists (it does after the first deploy).
repo_name="$(jq -r '[.planned_values.root_module.child_modules[]?.child_modules[]?.resources[]? | select(.type == "aws_ecr_repository") | .values.name][0] // empty' "$evidence/plan.json")"
image_digest=''
if [ -n "$repo_name" ]; then
  dc_step IMAGE-PRECHECK
  if awsj ecr describe-repositories --repository-names "$repo_name" > "$evidence/ecr-repo.json" 2> "$evidence/ecr-repo.err"; then
    awsj ecr describe-images --repository-name "$repo_name" --image-ids "imageTag=$image_tag" > "$evidence/ecr-image.json" 2> "$evidence/ecr-image.err" ||
      sc_die "image $repo_name:$image_tag is not in ECR; run scripts/package.sh $env_name first ($(head -c 300 "$evidence/ecr-image.err"))"
    image_digest="$(jq -r '.imageDetails[0].imageDigest | strings' "$evidence/ecr-image.json")"
    [[ "$image_digest" =~ ^sha256:[0-9a-f]{64}$ ]] || sc_die "ECR returned no digest for $repo_name:$image_tag"
    dc_ok "IMAGE-PRECHECK $repo_name:$image_tag digest=$image_digest"
  elif grep -q RepositoryNotFoundException "$evidence/ecr-repo.err"; then
    sc_note "repository $repo_name does not exist yet; this apply creates it (run package.sh afterwards)"
  else
    sc_die "describe-repositories failed: $(head -c 300 "$evidence/ecr-repo.err")"
  fi
fi

# ------------------------------------------------------------------ apply
dc_step APPLY
applied=1
dc_tf "$env_dir" 7200 apply -input=false -no-color -lock-timeout=300s "$plan_file" ||
  dc_fail "APPLY terraform apply of the saved plan failed; see run.log; rollback: scripts/rollback.sh (deploy-engineer) or incident-responder"
dc_ok APPLY

dc_step OUTPUTS
dc_tf "$env_dir" 600 output -json > "$evidence/outputs.json"
out() { jq -r ".stack.value.$1 // empty" "$evidence/outputs.json"; }
repo_url="$(out ecr_repository_url)"
cluster="$(out ecs_cluster_name)"
service="$(out api_service_name)"
expected_image="$repo_url:$image_tag"
dc_ok "OUTPUTS cluster=$cluster api_service=${service:-none} image=$expected_image"

# ------------------------------------------------------------------ verify the deployed revision
dc_step VERIFY-TASK-DEFINITIONS
problems=0
printf '[]' > "$evidence/revisions.json"
while IFS=$'\t' read -r workload family; do
  [ -n "$family" ] || continue
  awsj ecs describe-task-definition --task-definition "$family" > "$evidence/taskdef-$family.json"
  img="$(jq -r '.taskDefinition.containerDefinitions[0].image' "$evidence/taskdef-$family.json")"
  rev="$(jq -r '.taskDefinition.taskDefinitionArn' "$evidence/taskdef-$family.json")"
  jq --arg w "$workload" --arg f "$family" --arg a "$rev" --arg i "$img" \
    --argjson r "$(jq '.taskDefinition.revision' "$evidence/taskdef-$family.json")" \
    --argjson c "$(jq -c '.taskDefinition.containerDefinitions[0].command // []' "$evidence/taskdef-$family.json")" \
    '. + [{workload: $w, family: $f, revision: $r, taskDefinitionArn: $a, image: $i, command: $c}]' \
    "$evidence/revisions.json" > "$evidence/revisions.json.tmp" && mv -- "$evidence/revisions.json.tmp" "$evidence/revisions.json"
  if [ "$img" = "$expected_image" ]; then
    sc_note "ok   $rev image=$img"
  else
    sc_note "FAIL $rev image=$img expected=$expected_image"
    problems=$((problems + 1))
  fi
done < <(jq -r '.stack.value.task_definition_families | to_entries[] | "\(.key)\t\(.value)"' "$evidence/outputs.json")
[ "$problems" = 0 ] || dc_fail "VERIFY-TASK-DEFINITIONS $problems task definitions do not use $expected_image"
dc_ok VERIFY-TASK-DEFINITIONS

dc_step VERIFY-IMAGE
if [ -z "$image_digest" ]; then
  if awsj ecr describe-images --repository-name "${repo_url#*/}" --image-ids "imageTag=$image_tag" > "$evidence/ecr-image.json" 2> "$evidence/ecr-image.err"; then
    image_digest="$(jq -r '.imageDetails[0].imageDigest | strings' "$evidence/ecr-image.json")"
  fi
fi
if [ -z "$image_digest" ]; then
  if [ -n "$service" ]; then dc_fail "VERIFY-IMAGE $expected_image is not in ECR and the api service needs it"; fi
  sc_warn "IMAGE_MISSING $expected_image: run scripts/package.sh $env_name, then smoke-test.sh"
else
  dc_ok "VERIFY-IMAGE digest=$image_digest"
fi

if [ -n "$service" ]; then
  dc_step VERIFY-SERVICE
  want_td="$(jq -r '.stack.value.task_definition_arns.api' "$evidence/outputs.json")"
  deadline=$(($(date +%s) + stable_minutes * 60))
  while :; do
    awsj ecs describe-services --cluster "$cluster" --services "$service" > "$evidence/service.json"
    read -r primary_td rollout running desired < <(jq -r '.services[0] | (.deployments[] | select(.status == "PRIMARY")) as $p
      | "\($p.taskDefinition) \($p.rolloutState // "UNKNOWN") \(.runningCount) \(.desiredCount)"' "$evidence/service.json")
    sc_note "primary=$primary_td rollout=$rollout running=$running desired=$desired"
    [ "$primary_td" = "$want_td" ] || dc_fail "VERIFY-SERVICE primary deployment uses $primary_td, expected $want_td"
    [ "$rollout" != FAILED ] || dc_fail "VERIFY-SERVICE the deployment circuit breaker rolled back (rolloutState FAILED)"
    if [ "$rollout" = COMPLETED ] && [ "$running" = "$desired" ]; then break; fi
    [ "$(date +%s)" -lt "$deadline" ] || dc_fail "VERIFY-SERVICE not steady within ${stable_minutes} min"
    sleep 15
  done
  mapfile -t tasks < <(awsj ecs list-tasks --cluster "$cluster" --service-name "$service" --desired-status RUNNING | jq -r '.taskArns[]')
  [ "${#tasks[@]}" -gt 0 ] || dc_fail "VERIFY-SERVICE no running task"
  awsj ecs describe-tasks --cluster "$cluster" --tasks "${tasks[@]}" > "$evidence/tasks.json"
  bad="$(jq -r --arg td "$want_td" --arg d "$image_digest" '[.tasks[] | select(.taskDefinitionArn != $td or (.containers[0].imageDigest // "") != $d)] | length' "$evidence/tasks.json")"
  [ "$bad" = 0 ] || dc_fail "VERIFY-SERVICE $bad running tasks do not run $want_td with digest $image_digest"
  dc_ok "VERIFY-SERVICE ${#tasks[@]} tasks run $want_td digest=$image_digest"
fi

dc_step RECORD
service_json='null'
if [ -n "$service" ]; then
  service_json="$(jq -c --arg n "$service" --arg td "$want_td" \
    '{name: $n, primaryTaskDefinition: $td, runningTasks: [.tasks[] | {taskArn, taskDefinitionArn, imageDigest: (.containers[0].imageDigest // null)}]}' \
    "$evidence/tasks.json")"
fi
jq -n --arg env "$env_name" --arg kind "$p_kind" --arg planned "$p_sha" --arg head "$SC_GIT_SHA" \
  --arg plan "$actual_sha" --arg gate "$human_gate" --arg approver "$DC_APPROVER" --arg on "$DC_APPROVED_ON" \
  --arg image "$expected_image" --arg digest "${image_digest:-}" --arg at "$(dc_utc_now)" --arg region "$region" \
  --slurpfile revs "$evidence/revisions.json" --argjson svc "$service_json" \
  '{schema: "scholarchain-deployment-v1", environment: $env, environmentKind: $kind, region: $region,
    plannedGitSha: $planned, headGitSha: $head, planSha256: $plan,
    approval: {gateFile: $gate, approver: $approver, approvedOn: $on},
    image: $image, imageDigest: (if $digest == "" then null else $digest end),
    taskDefinitions: $revs[0], apiService: $svc, deployedAt: $at}' > "$evidence/deployed.json"
dc_ok "RECORD $evidence/deployed.json"

DONE_PRINTED=1
printf 'DONE status=DEPLOYED environment=%s git_sha=%s plan_sha256=%s image=%s digest=%s revisions=%s api_service=%s evidence=%s\n' \
  "$env_name" "$p_sha" "$actual_sha" "$expected_image" "${image_digest:-missing}" \
  "$(jq -r '[.[] | "\(.family):\(.revision)"] | join(",")' "$evidence/revisions.json")" "${service:-none}" "$evidence"
