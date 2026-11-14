#!/usr/bin/env bash
# rollback.sh - roll the api ECS service back to an earlier, already-registered task definition.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer (inside an active /deploy run) and
#   incident-responder (every other rollback) per docs/agents.md section 6 (permission ask).
#
# WHY THIS SHAPE: images are immutable and tagged by Git SHA, and every deploy registers a new task
#   definition revision, so the previous good revision still references its own image. Rolling the
#   service back to it is one bounded, reversible ECS call. It does NOT change Terraform state: the
#   next plan would roll the service forward again. The script therefore prints the follow-up the
#   human must take: check out the commit of the target image, plan, approve, and deploy it, so
#   Terraform and the running service agree again (an incident record documents the drift window).
#
# GATES (refuse with exit 2 before any change)
#   - --target is <family>:<revision> of the api family from outputs.json, and that revision is
#     ACTIVE and older than the current primary
#   - the target's image is <repo>:<40-hex sha> and that tag exists in ECR (digest recorded)
#   - --confirm-environment equals the environment argument (no interactive prompt)
#   - caller account equals SCHOLARCHAIN_EXPECTED_ACCOUNT_ID
# VERIFY: the service reaches steady state on the target within --stable-timeout-minutes and every
#   running task runs the target revision with the target image digest; otherwise exit 1.
# NEVER: run Terraform, delete a task definition or image, scale the service, or read a secret.
#
# USAGE: bash scripts/rollback.sh <env> --outputs <outputs.json from deploy.sh>
#        --target <family>:<revision> --confirm-environment <env> [--stable-timeout-minutes N]
#        [--list]   print the last revisions of the api family with their images, change nothing
# Environment: AWS_PROFILE, SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, SCHOLARCHAIN_EVIDENCE_ROOT.
# Exit codes: 0 rolled back and verified (or --list); 1 the rollback did not verify; 2 refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[rollback]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
outputs=''
target=''
confirm=''
list_only=0
stable_minutes=15
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --outputs) need_value "$@"; outputs="$2"; shift 2 ;;
    --target) need_value "$@"; target="$2"; shift 2 ;;
    --confirm-environment) need_value "$@"; confirm="$2"; shift 2 ;;
    --stable-timeout-minutes) need_value "$@"; stable_minutes="$2"; shift 2 ;;
    --list) list_only=1; shift ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] && [ -n "$outputs" ] || sc_die "usage: bash scripts/rollback.sh <env> --outputs <outputs.json> (--list | --target <family:rev> --confirm-environment <env>)"
sc_uint --stable-timeout-minutes "$stable_minutes" 1 60

dc_step PRECHECK
dc_require_tools jq aws timeout tee sha256sum
dc_env_dir "$env_name" > /dev/null
[ -f "$outputs" ] || sc_die "outputs file not found: $outputs"
dc_only_profile_credentials
account="$(dc_expected_account)"
out() { jq -r ".stack.value.$1 // empty" "$outputs"; }
cluster="$(out ecs_cluster_name)"
service="$(out api_service_name)"
family="$(jq -r '.stack.value.task_definition_families.api // empty' "$outputs")"
repo_url="$(out ecr_repository_url)"
region="$(jq -r '.stack.value.core_environment.SCHOLARCHAIN_AWS_REGION // empty' "$outputs")"
[ -n "$cluster" ] && [ -n "$family" ] && [ -n "$repo_url" ] && [ -n "$region" ] || sc_die "outputs file lacks cluster, api family, repository, or Region"
[ -n "$service" ] || sc_die "the api service is not enabled in $env_name; nothing to roll back"
awsj() {
  timeout --kill-after=10s 120 aws --profile "$AWS_PROFILE" --region "$region" --output json \
    --cli-connect-timeout 15 --cli-read-timeout 90 "$@"
}
caller="$(awsj sts get-caller-identity | jq -r '.Account | strings')" || sc_die "sts get-caller-identity failed"
[ "$caller" = "$account" ] || sc_die "credentials resolve to account $caller, not $account"
dc_ok "PRECHECK cluster=$cluster service=$service family=$family"

if [ "$list_only" = 1 ]; then
  dc_step LIST
  awsj ecs list-task-definitions --family-prefix "$family" --sort DESC --max-items 10 | jq -r '.taskDefinitionArns[]' |
    while IFS= read -r arn; do
      printf '%s\t%s\n' "$arn" "$(awsj ecs describe-task-definition --task-definition "$arn" | jq -r '.taskDefinition.containerDefinitions[0].image')"
    done
  dc_ok LIST
  printf 'DONE status=LISTED environment=%s aws_mutations=0\n' "$env_name"
  exit 0
fi

[ "$confirm" = "$env_name" ] || sc_die "--confirm-environment must equal '$env_name'"
[[ "$target" =~ ^([A-Za-z0-9_-]+):([0-9]+)$ ]] || sc_die "--target must be <family>:<revision>"
[ "${BASH_REMATCH[1]}" = "$family" ] || sc_die "--target family ${BASH_REMATCH[1]} is not the api family $family"
target_rev="${BASH_REMATCH[2]}"
evidence="$(dc_evidence_dir rollback "$env_name" "$family-$target_rev")"
exec > >(tee -a "$evidence/run.log") 2>&1

dc_step TARGET
awsj ecs describe-task-definition --task-definition "$target" > "$evidence/target.json"
status="$(jq -r '.taskDefinition.status' "$evidence/target.json")"
target_arn="$(jq -r '.taskDefinition.taskDefinitionArn' "$evidence/target.json")"
image="$(jq -r '.taskDefinition.containerDefinitions[0].image' "$evidence/target.json")"
[ "$status" = ACTIVE ] || sc_die "target $target is $status, not ACTIVE"
[[ "$image" == "$repo_url:"* ]] || sc_die "target image $image is not from $repo_url"
tag="${image##*:}"
[[ "$tag" =~ ^[0-9a-f]{40}$ ]] || sc_die "target image tag $tag is not a Git SHA"
awsj ecr describe-images --repository-name "${repo_url#*/}" --image-ids "imageTag=$tag" > "$evidence/target-image.json" ||
  sc_die "image $image is no longer in ECR"
digest="$(jq -r '.imageDetails[0].imageDigest | strings' "$evidence/target-image.json")"
awsj ecs describe-services --cluster "$cluster" --services "$service" > "$evidence/service-before.json"
current="$(jq -r '.services[0].deployments[] | select(.status == "PRIMARY") | .taskDefinition' "$evidence/service-before.json")"
current_rev="${current##*:}"
[ "$target_rev" -lt "$current_rev" ] || sc_die "target revision $target_rev is not older than the current $current_rev"
dc_ok "TARGET $target_arn image=$image digest=$digest (current $current)"

dc_step UPDATE-SERVICE
awsj ecs update-service --cluster "$cluster" --service "$service" --task-definition "$target_arn" > "$evidence/update-service.json"
dc_ok UPDATE-SERVICE

dc_step VERIFY
deadline=$(($(date +%s) + stable_minutes * 60))
while :; do
  awsj ecs describe-services --cluster "$cluster" --services "$service" > "$evidence/service-after.json"
  read -r primary rollout running desired < <(jq -r '.services[0] | (.deployments[] | select(.status == "PRIMARY")) as $p
    | "\($p.taskDefinition) \($p.rolloutState // "UNKNOWN") \(.runningCount) \(.desiredCount)"' "$evidence/service-after.json")
  sc_note "primary=$primary rollout=$rollout running=$running desired=$desired"
  [ "$rollout" != FAILED ] || dc_fail "VERIFY the rollback deployment failed (rolloutState FAILED)"
  if [ "$primary" = "$target_arn" ] && [ "$rollout" = COMPLETED ] && [ "$running" = "$desired" ]; then break; fi
  [ "$(date +%s)" -lt "$deadline" ] || dc_fail "VERIFY not steady within ${stable_minutes} min"
  sleep 15
done
mapfile -t tasks < <(awsj ecs list-tasks --cluster "$cluster" --service-name "$service" --desired-status RUNNING | jq -r '.taskArns[]')
[ "${#tasks[@]}" -gt 0 ] || dc_fail "VERIFY no running task"
awsj ecs describe-tasks --cluster "$cluster" --tasks "${tasks[@]}" > "$evidence/tasks.json"
bad="$(jq -r --arg td "$target_arn" --arg d "$digest" '[.tasks[] | select(.taskDefinitionArn != $td or (.containers[0].imageDigest // "") != $d)] | length' "$evidence/tasks.json")"
[ "$bad" = 0 ] || dc_fail "VERIFY $bad running tasks are not on $target_arn with digest $digest"
dc_ok "VERIFY ${#tasks[@]} tasks on $target_arn"

sc_warn "Terraform drift: the service now runs $target_arn while state expects $current. Follow-up (human): check out commit $tag, run scripts/plan.sh $env_name, approve, scripts/deploy.sh."
printf 'DONE status=ROLLED_BACK environment=%s from=%s to=%s image=%s digest=%s evidence=%s\n' \
  "$env_name" "$current" "$target_arn" "$image" "$digest" "$evidence"
