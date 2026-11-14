#!/usr/bin/env bash
# package.sh - build the services image from a clean commit and push it to ECR tagged by Git SHA.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer and infra-engineer
#   (docs/agents.md section 6, permission ask).
#
# WHAT IT DOES
#   1. refuses a dirty tree; the tag is the full 40-hex HEAD SHA (never 'latest')
#   2. sbt -batch services/Docker/publishLocal with the build version set to that SHA (the
#      image name scholarchain-services comes from build.sbt; the build is not edited)
#   3. dry run (default): prints the image, the target <repo>:<sha>, and the push it WOULD do
#   4. --execute: refuses if <repo>:<sha> already exists (tags are IMMUTABLE; an existing tag is
#      reported with its digest and nothing is pushed), logs in to ECR with a short-lived token
#      piped to docker (never printed). docker keeps the token only in a temporary DOCKER_CONFIG
#      directory (mode 700) that an EXIT trap logs out of and deletes, also after a failure.
#      Then it tags, pushes, and records the pushed digest.
# NEVER: push a tag other than the SHA, overwrite a tag, delete an image, run Terraform.
#
# USAGE: bash scripts/package.sh <env> --outputs <outputs.json> [--execute] [--sbt-timeout-minutes N]
#   --outputs: terraform output -json of the environment (deploy.sh saves it); gives the repository.
# Environment: AWS_PROFILE, SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, SCHOLARCHAIN_EVIDENCE_ROOT.
# Exit codes: 0 pushed, already present, or dry run; 1 build or push failed; 2 refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[package]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
outputs=''
execute=0
sbt_minutes=30
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --outputs) need_value "$@"; outputs="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --sbt-timeout-minutes) need_value "$@"; sbt_minutes="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] && [ -n "$outputs" ] || sc_die "usage: bash scripts/package.sh <env> --outputs <outputs.json> [--execute]"
sc_uint --sbt-timeout-minutes "$sbt_minutes" 5 120

dc_step PRECHECK
dc_require_tools git jq sbt docker timeout tee sha256sum
[ "$execute" = 0 ] || dc_require_tools aws
dc_env_dir "$env_name" > /dev/null
[ -f "$outputs" ] || sc_die "outputs file not found: $outputs"
dc_require_clean_tree
sha="$SC_GIT_SHA"
repo_url="$(jq -r '.stack.value.ecr_repository_url // empty' "$outputs")"
region="$(jq -r '.stack.value.core_environment.SCHOLARCHAIN_AWS_REGION // empty' "$outputs")"
[[ "$repo_url" =~ ^[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com/[a-z0-9._/-]+$ ]] || sc_die "outputs.json has no ECR repository URL"
registry="${repo_url%%/*}"
repo_name="${repo_url#*/}"
target="$repo_url:$sha"
local_image="scholarchain-services:$sha"
evidence="$(dc_evidence_dir package "$env_name" "${sha:0:12}")"
exec > >(tee -a "$evidence/run.log") 2>&1
sc_note "git=$sha target=$target mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)"
dc_ok PRECHECK

dc_step BUILD
(cd "$SC_REPO_ROOT" && timeout --kill-after=30s "$((sbt_minutes * 60))" \
  sbt -batch "set ThisBuild / version := \"$sha\"" services/Docker/publishLocal) ||
  dc_fail "BUILD sbt services/Docker/publishLocal failed"
docker image inspect "$local_image" > "$evidence/local-image.json" || dc_fail "BUILD local image $local_image not found after the build"
dc_ok "BUILD $local_image id=$(jq -r '.[0].Id' "$evidence/local-image.json")"

if [ "$execute" = 0 ]; then
  sc_note "dry run: would check $target, log in to $registry, docker tag $local_image $target, docker push $target"
  printf 'DONE status=DRY_RUN image=%s target=%s aws_mutations=0 evidence=%s\n' "$local_image" "$target" "$evidence"
  exit 0
fi

dc_only_profile_credentials
account="$(dc_expected_account)"
[ "${registry%%.*}" = "$account" ] || sc_die "registry account ${registry%%.*} is not SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
awsj() {
  timeout --kill-after=10s 120 aws --profile "$AWS_PROFILE" --region "$region" --output json \
    --cli-connect-timeout 15 --cli-read-timeout 90 "$@"
}

dc_step TAG-CHECK
if awsj ecr describe-images --repository-name "$repo_name" --image-ids "imageTag=$sha" > "$evidence/existing.json" 2> "$evidence/existing.err"; then
  digest="$(jq -r '.imageDetails[0].imageDigest' "$evidence/existing.json")"
  sc_note "tag $sha already in ECR (immutable); nothing pushed"
  printf 'DONE status=ALREADY_PRESENT target=%s digest=%s aws_mutations=0 evidence=%s\n' "$target" "$digest" "$evidence"
  exit 0
fi
grep -q ImageNotFoundException "$evidence/existing.err" || sc_die "describe-images failed: $(head -c 300 "$evidence/existing.err")"
dc_ok TAG-CHECK

dc_step PUSH
# docker login stores the ECR token in $DOCKER_CONFIG/config.json. A private, temporary
# DOCKER_CONFIG keeps it out of ~/.docker; the EXIT trap logs out and deletes it whatever happens
# (a failed push included). The token goes from the AWS CLI to docker on a pipe, never echoed.
docker_cfg="$(mktemp -d)"
chmod 700 "$docker_cfg"
cleanup_docker_cfg() {
  DOCKER_CONFIG="$docker_cfg" docker logout "$registry" > /dev/null 2>&1 || true
  rm -rf -- "$docker_cfg"
}
trap cleanup_docker_cfg EXIT
export DOCKER_CONFIG="$docker_cfg"
awsj ecr get-login-password | docker login --username AWS --password-stdin "$registry" > /dev/null ||
  dc_fail "PUSH docker login to $registry failed"
docker tag "$local_image" "$target"
timeout --kill-after=30s 1800 docker push "$target" || dc_fail "PUSH docker push $target failed"
awsj ecr describe-images --repository-name "$repo_name" --image-ids "imageTag=$sha" > "$evidence/pushed.json"
digest="$(jq -r '.imageDetails[0].imageDigest' "$evidence/pushed.json")"
[[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]] || dc_fail "PUSH ECR has no digest for $target"
dc_ok "PUSH digest=$digest"

printf 'DONE status=PUSHED target=%s digest=%s evidence=%s\n' "$target" "$digest" "$evidence"
