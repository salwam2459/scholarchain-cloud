#!/usr/bin/env bash
# package.sh - build the Hadoop and Spark job artifacts and the services image from a clean commit,
# record their checksums and Git-SHA-derived tags, and optionally push the image to ECR.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer and infra-engineer
#   (docs/agents.md section 6, permission ask).
#
# WHAT IT DOES
#   1. refuses a dirty tree; every tag derives from the full 40-hex HEAD SHA (never 'latest')
#   2. jobs (--artifacts jobs|all): sbt -batch packageJobs (build.sbt alias: hadoop/assembly,
#      entityResolution/assembly, sparkAnalytics/assembly; the build version is not changed, so
#      the JAR names stay the ones infra/runs/*.example.conf name). Exactly one new JAR per module
#      must appear. Writes into the evidence directory:
#        artifacts.sha256   sha256sum lines, repository-relative paths (sha256sum -c compatible)
#        artifacts.json     module, path, bytes, sha256, git SHA, and the content-addressed S3 key
#                           <ARTIFACTS_S3_URI>/<hadoop|spark|entity-resolution>/git=<sha12>/jar-sha256=<sha256>/<jar>
#                           that scripts/run-bounded-pipeline.sh stages to (same layout)
#   3. image (--artifacts image|all): sbt -batch services/Docker/publishLocal with the build
#      version set to the SHA (image scholarchain-services:<sha>; the build file is not edited)
#   4. dry run (default): prints the image, the target <repo>:<sha>, and the push it WOULD do
#   5. --execute (image only): refuses if <repo>:<sha> already exists (tags are IMMUTABLE; an
#      existing tag is reported with its digest and nothing is pushed), logs in to ECR with a
#      short-lived token piped to docker (never printed). docker keeps the token only in a
#      temporary DOCKER_CONFIG directory (mode 700) that an EXIT trap logs out of and deletes, also
#      after a failure. Then it tags, pushes, and records the pushed digest in image.txt.
#   The job JARs are uploaded by scripts/run-bounded-pipeline.sh --execute (create-only,
#   content-addressed), never here, so a JAR is only ever staged by the approved pipeline run.
# NEVER: push a tag other than the SHA, overwrite a tag, delete an image, run Terraform, upload JARs.
#
# USAGE: bash scripts/package.sh <env> [--artifacts jobs|image|all] [--outputs <outputs.json>]
#        [--execute] [--sbt-timeout-minutes N]
#   --outputs: terraform output -json of the environment (deploy.sh saves it); required for the
#              image (it names the ECR repository and Region).
# Environment: SCHOLARCHAIN_EVIDENCE_ROOT; for --execute also AWS_PROFILE and
#   SCHOLARCHAIN_EXPECTED_ACCOUNT_ID.
# Step markers: '::step:: [package] NAME', '::ok::', '::fail::'. Final line 'DONE status=...'.
# Exit codes: 0 built (and pushed, already present, or dry run); 1 build or push failed; 2 refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[package]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
outputs=''
execute=0
artifacts=all
sbt_minutes=30
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --outputs) need_value "$@"; outputs="$2"; shift 2 ;;
    --artifacts) need_value "$@"; artifacts="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --sbt-timeout-minutes) need_value "$@"; sbt_minutes="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] || sc_die "usage: bash scripts/package.sh <env> [--artifacts jobs|image|all] [--outputs <outputs.json>] [--execute]"
case "$artifacts" in jobs) do_jobs=1; do_image=0 ;; image) do_jobs=0; do_image=1 ;; all) do_jobs=1; do_image=1 ;;
  *) sc_die "--artifacts must be jobs, image, or all, got '$artifacts'" ;; esac
[ "$do_image" = 1 ] || [ "$execute" = 0 ] || sc_die "--execute pushes the image; it needs --artifacts image or all"
sc_uint --sbt-timeout-minutes "$sbt_minutes" 5 120

dc_step PRECHECK
dc_require_tools git jq sbt timeout tee sha256sum find
[ "$do_image" = 0 ] || dc_require_tools docker
[ "$execute" = 0 ] || dc_require_tools aws
dc_env_dir "$env_name" > /dev/null
dc_require_clean_tree
sha="$SC_GIT_SHA"
sha12="${sha:0:12}"
if [ "$do_image" = 1 ]; then
  [ -n "$outputs" ] || sc_die "--outputs <outputs.json> is required for the image (it names the ECR repository)"
  [ -f "$outputs" ] || sc_die "outputs file not found: $outputs"
  repo_url="$(jq -r '.stack.value.ecr_repository_url // empty' "$outputs")"
  region="$(jq -r '.stack.value.core_environment.SCHOLARCHAIN_AWS_REGION // empty' "$outputs")"
  [[ "$repo_url" =~ ^[0-9]{12}\.dkr\.ecr\.[a-z0-9-]+\.amazonaws\.com/[a-z0-9._/-]+$ ]] || sc_die "outputs.json has no ECR repository URL"
  registry="${repo_url%%/*}"
  repo_name="${repo_url#*/}"
  target="$repo_url:$sha"
  local_image="scholarchain-services:$sha"
fi
evidence="$(dc_evidence_dir package "$env_name" "$sha12")"
exec > >(tee -a "$evidence/run.log") 2>&1
sc_note "git=$sha artifacts=$artifacts mode=$([ "$execute" = 1 ] && echo execute || echo dry-run) evidence=$evidence"
dc_ok PRECHECK

# ------------------------------------------------------------------ job artifacts
jobs_count=0
if [ "$do_jobs" = 1 ]; then
  dc_step BUILD-JOBS
  stamp="$evidence/.build-start"
  : > "$stamp"
  sleep 1 # mtime granularity: every JAR written by this build is strictly newer than the stamp
  (cd "$SC_REPO_ROOT" && timeout --kill-after=30s "$((sbt_minutes * 60))" sbt -batch packageJobs) ||
    dc_fail "BUILD-JOBS sbt packageJobs failed"
  # module directory -> S3 kind (run-bounded-pipeline.sh uses hadoop/ and spark/)
  declare -A job_kind=([modules/hadoop]=hadoop [modules/entity-resolution]=entity-resolution [modules/spark]=spark)
  : > "$evidence/artifacts.sha256"
  printf '[]' > "$evidence/artifacts.json"
  for mod in modules/hadoop modules/entity-resolution modules/spark; do
    mapfile -t jars < <(cd "$SC_REPO_ROOT" && find "$mod/target" -maxdepth 2 -type f -name 'scholarchain-*.jar' -newer "$stamp" | LC_ALL=C sort)
    [ "${#jars[@]}" = 1 ] || dc_fail "BUILD-JOBS expected exactly one new JAR under $mod/target, found ${#jars[@]}: ${jars[*]:-none}"
    jar="${jars[0]}"
    jsha="$(sc_sha256 "$SC_REPO_ROOT/$jar")"
    bytes="$(sc_file_bytes "$SC_REPO_ROOT/$jar")"
    printf '%s  %s\n' "$jsha" "$jar" >> "$evidence/artifacts.sha256"
    key="${job_kind[$mod]}/git=$sha12/jar-sha256=$jsha/$(basename "$jar")"
    jq --arg m "$mod" --arg p "$jar" --arg s "$jsha" --argjson b "$bytes" --arg g "$sha" --arg k "$key" \
      '. + [{module: $m, path: $p, bytes: $b, sha256: $s, gitSha: $g, artifactKey: ("<ARTIFACTS_S3_URI>/" + $k)}]' \
      "$evidence/artifacts.json" > "$evidence/artifacts.json.tmp"
    mv -- "$evidence/artifacts.json.tmp" "$evidence/artifacts.json"
    sc_note "$jar sha256=$jsha bytes=$bytes"
    sc_note "    -> <ARTIFACTS_S3_URI>/$key"
    jobs_count=$((jobs_count + 1))
  done
  rm -f -- "$stamp"
  (cd "$SC_REPO_ROOT" && sha256sum -c --quiet "$evidence/artifacts.sha256") || dc_fail "BUILD-JOBS checksum re-verification failed"
  dc_ok "BUILD-JOBS jars=$jobs_count git_tag=git=$sha12 sums=$evidence/artifacts.sha256"
fi

if [ "$do_image" = 0 ]; then
  printf 'DONE status=BUILT artifacts=jobs jars=%s git_sha=%s aws_mutations=0 evidence=%s\n' "$jobs_count" "$sha" "$evidence"
  exit 0
fi

# ------------------------------------------------------------------ services image
dc_step BUILD
(cd "$SC_REPO_ROOT" && timeout --kill-after=30s "$((sbt_minutes * 60))" \
  sbt -batch "set ThisBuild / version := \"$sha\"" services/Docker/publishLocal) ||
  dc_fail "BUILD sbt services/Docker/publishLocal failed"
docker image inspect "$local_image" > "$evidence/local-image.json" || dc_fail "BUILD local image $local_image not found after the build"
local_id="$(jq -r '.[0].Id' "$evidence/local-image.json")"
printf 'image_tag=%s\nlocal_image=%s\nlocal_image_id=%s\ntarget=%s\n' "$sha" "$local_image" "$local_id" "$target" > "$evidence/image.txt"
dc_ok "BUILD $local_image id=$local_id"

if [ "$execute" = 0 ]; then
  sc_note "dry run: would check $target, log in to $registry, docker tag $local_image $target, docker push $target"
  printf 'DONE status=DRY_RUN image=%s target=%s jars=%s aws_mutations=0 evidence=%s\n' "$local_image" "$target" "$jobs_count" "$evidence"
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
  printf 'digest=%s\npushed=no (already present)\n' "$digest" >> "$evidence/image.txt"
  sc_note "tag $sha already in ECR (immutable); nothing pushed"
  printf 'DONE status=ALREADY_PRESENT target=%s digest=%s jars=%s aws_mutations=0 evidence=%s\n' "$target" "$digest" "$jobs_count" "$evidence"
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
printf 'digest=%s\npushed=yes\n' "$digest" >> "$evidence/image.txt"
dc_ok "PUSH digest=$digest"

printf 'DONE status=PUSHED target=%s digest=%s jars=%s evidence=%s\n' "$target" "$digest" "$jobs_count" "$evidence"
