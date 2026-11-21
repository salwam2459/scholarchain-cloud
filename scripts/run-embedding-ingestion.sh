#!/usr/bin/env bash
# run-embedding-ingestion.sh - Phase 8: create the S3 Vectors bucket, the five indexes, the text
# bucket, and the RunLedger table when absent, then run the bounded Titan embedding ingestion and
# the live retrieval smoke through the services entry point.
#
# Owner: infra-engineer (scripts/**). Executor: the HUMAN only, from a WSL terminal (Phase 8 human
# decision: no agent mutates AWS; Phase 12 Terraform formalizes these resources).
#
# ENVIRONMENT: WSL Ubuntu, run from the Linux mirror of the checkout (bash scripts/wsl-sync.sh from
#   Git Bash first). Reasons: the Spark run directory lives on the WSL file system, JDK 17 and sbt
#   are already set up there (Phases 4 to 6), and the staged bin/services launcher is a Linux shell
#   script. Git Bash, MSYS, and Cygwin are refused. Needs in WSL: bash 4.4+, AWS CLI v2 with the
#   's3vectors' command, jq, sbt, java (JDK 17), timeout, sha256sum, and the 'scholarchain' profile
#   configured for the WSL user (the script never reads ~/.aws; it passes --profile and AWS_PROFILE).
#
# MODES
#   default (dry run)  Read-only AWS calls only: sts get-caller-identity, s3vectors get-vector-bucket
#                      and get-index, s3api head-bucket, get-bucket-location,
#                      get-public-access-block, get-bucket-encryption, dynamodb describe-table,
#                      describe-time-to-live, describe-continuous-backups, bedrock
#                      get-foundation-model. Builds with 'sbt -batch services/stage', runs the
#                      offline 'services plan', prints the bounds, the cost estimate, and every
#                      create call --execute would make. Ends 'DONE mode=dry-run ... aws_mutations=0'.
#   --execute          Requires --approved-config-sha256 equal to the sha256 of --config (printed by
#                      the dry run). Same preflight; refuses on any problem; then creates each ABSENT
#                      resource, runs 'services ingest --execute' and 'services smoke --execute'.
#                      Ends 'DONE mode=execute ...' with counts, latency, and cost.
#   Order: the offline plan and every bound are checked BEFORE any resource is created, so a plan
#   mismatch or a budget refusal leaves the account untouched.
#
# WHAT IT NEVER DOES
#   Delete, overwrite, or modify an existing resource (an existing resource with another
#   configuration is refused, never "fixed"); create IAM, KMS, SQS, OpenSearch, or Terraform state;
#   make a bucket public; read credential files or print credentials; prompt.
#   The only mutating AWS CLI operations are: s3api create-bucket, put-public-access-block,
#   put-bucket-encryption, put-bucket-tagging; s3vectors create-vector-bucket, create-index;
#   dynamodb create-table, update-continuous-backups (only on a table this run created). Data writes
#   (PutVectors, PutObject, BatchWriteItem) are made by the services entry point.
#
# MINIMUM IAM FOR THE PROFILE (document only; this script creates no IAM)
#   sts:GetCallerIdentity (no permission needed)
#   bedrock:GetFoundationModel (preflight) and bedrock:InvokeModel on
#     arn:aws:bedrock:<region>::foundation-model/amazon.titan-embed-text-v2:0
#   s3vectors:GetVectorBucket, CreateVectorBucket on the vector bucket;
#     s3vectors:GetIndex, CreateIndex, GetVectors, PutVectors, QueryVectors on the five indexes
#   s3:ListBucket (also used by HeadBucket), s3:GetBucketLocation, s3:GetBucketPublicAccessBlock,
#     s3:GetEncryptionConfiguration, s3:CreateBucket, s3:PutBucketPublicAccessBlock,
#     s3:PutEncryptionConfiguration, s3:PutBucketTagging on the bucket;
#     s3:PutObject, s3:GetObject, s3:AbortMultipartUpload on <root>/semantic-context/* and
#     <root>/reports/storage.embedding-queue/*
#   dynamodb:DescribeTable, DescribeTimeToLive, DescribeContinuousBackups, CreateTable, TagResource,
#     UpdateContinuousBackups, BatchWriteItem, PutItem, Query on the RunLedger table
#   No delete action is needed or used.
#
# BOUNDS (configuration keys; the script ceilings below may only be lowered by configuration)
#   MAX_VECTORS, MAX_ITEMS, MAX_ITEMS_PER_RUN, per-index caps; MAX_INPUT_TOKENS (estimated before,
#   checked after); COST_CEILING (estimate from plan counts and configured prices; UNPRICED warns);
#   MAX_WALL_MINUTES with per-phase timeouts; INGEST_TIME_BUDGET_SECONDS inside the queue.
#
# IDEMPOTENT: a rerun finds every resource (created=0), the queue reports the vectors as unchanged
#   or resumed with inputTokens=0, and the smoke runs again (a few queries).
#
# EVIDENCE: <EVIDENCE_ROOT>/embedding-ingestion/<mode>-<UTC time>/ holds run.log (all output),
#   run-config.conf, deployment.conf, aws/ (every AWS CLI command, response, and error),
#   build-manifest.txt, plan/ingest/smoke stdout, stderr, and extracted JSON, estimate.txt,
#   inventory.txt (what cleanup must cover), and done.txt (every DONE line).
#
# USAGE: bash scripts/run-embedding-ingestion.sh --config <file> [--no-build]
#        [--execute --approved-config-sha256 <hex>]
#   --no-build  reuse modules/services/target/universal/stage (its jars are still hashed).
# Configuration: infra/runs/embedding-ingestion.example.conf documents every key.
# Step markers: '==> [run-embedding-ingestion] <STEP>' for grep.
# Exit codes: 0 success; 1 failed (including smoke failure or token budget exceeded); 2 usage
# error, preflight problem, or refusal; 3 ingest stopped by a bound (rerun resumes); 124 a phase
# timeout (rerun resumes); 130 interrupted.
set -euo pipefail

SC_TAG='[run-embedding-ingestion]'
# shellcheck source=lib/pipeline-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/pipeline-common.sh"

# Script ceilings (Phase 8 human decision: the full 2020-2026 window, 25,091 vectors).
readonly CEIL_MAX_VECTORS=25091
readonly CEIL_TOKENS=60000000
readonly CEIL_COST=25
readonly CEIL_WALL_MINUTES=300

readonly LOGICAL_INDEXES=(researcher-profile-v1 collaboration-community-v1 paper-abstract-v1 collaboration-path-v1 topic-institution-summary-v1)
readonly INDEX_KEYS=(INDEX_RESEARCHER_PROFILE_V1 INDEX_COLLABORATION_COMMUNITY_V1 INDEX_PAPER_ABSTRACT_V1 INDEX_COLLABORATION_PATH_V1 INDEX_TOPIC_INSTITUTION_SUMMARY_V1)
readonly CAP_KEYS=(CAP_RESEARCHER_PROFILE_V1 CAP_COLLABORATION_COMMUNITY_V1 CAP_PAPER_ABSTRACT_V1 CAP_COLLABORATION_PATH_V1 CAP_TOPIC_INSTITUTION_SUMMARY_V1)
readonly INDEX_ENV_VARS=(SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1 SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1 SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1 SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1 SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1)
# Price keys of this file, in the order of the HOCON keys under scholarchain.ingestion.pricing.
readonly PRICE_KEYS=(PRICE_BEDROCK_TITAN_V2_PER_1K_INPUT_TOKENS PRICE_S3VECTORS_PUT_PER_GB PRICE_S3VECTORS_STORAGE_PER_GB_MONTH PRICE_S3VECTORS_QUERY_PER_1K_REQUESTS PRICE_S3VECTORS_GET_PER_1K_REQUESTS PRICE_S3_PUT_PER_1K PRICE_S3_GET_PER_1K PRICE_DYNAMODB_WRITE_PER_MILLION)
readonly PRICE_HOCON=(bedrock-titan-v2-per-1k-input-tokens s3vectors-put-per-gb s3vectors-storage-per-gb-month s3vectors-query-per-1k-requests s3vectors-get-per-1k-requests s3-put-per-1k s3-get-per-1k dynamodb-write-per-million)

SC_EMBED_KEYS=(
  AWS_PROFILE AWS_REGION EXPECTED_ACCOUNT_ID AWS_CLI_TIMEOUT_SECONDS
  ENVIRONMENT CURATED_BUCKET RAW_BUCKET S3_ROOT_PREFIX VECTOR_BUCKET "${INDEX_KEYS[@]}"
  INDEX_DIMENSION INDEX_DISTANCE_METRIC INDEX_DATA_TYPE INDEX_NON_FILTERABLE_KEYS
  DYNAMODB_TABLE_PREFIX RUN_LEDGER_TABLE DYNAMODB_POINT_IN_TIME_RECOVERY DYNAMODB_DELETION_PROTECTION
  TAG_COURSE TAG_PROJECT TAG_ENVIRONMENT TAG_OWNER TAG_EXPIRATION
  EMBEDDING_MODEL_ID
  RUN_DIR EXPECTED_RUN_ID EXPECTED_PLAN_ID EXPECTED_ITEMS_PLANNED EXPECTED_SMOKE_IN_PLAN
  SELECTION_WINDOWS SELECTION_SEED MAX_ITEMS MAX_ITEMS_PER_RUN "${CAP_KEYS[@]}"
  MAX_VECTORS MAX_INPUT_TOKENS SMOKE_MAX_INPUT_TOKENS SMOKE_MAX_QUERIES SMOKE_MAX_TEXT_READS
  VECTOR_METADATA_BYTES_ESTIMATE COST_CEILING
  MAX_WALL_MINUTES SBT_TIMEOUT_MINUTES PLAN_TIMEOUT_MINUTES INGEST_TIME_BUDGET_SECONDS
  INGEST_TIMEOUT_MINUTES SMOKE_TIMEOUT_MINUTES
  PRICE_CURRENCY "${PRICE_KEYS[@]}" PRICES_SOURCE PRICES_TAKEN_ON
  EVIDENCE_ROOT LOCAL_JAVA_HOME
)

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

# ------------------------------------------------------------------ arguments
config=''
execute=0
approved_sha=''
build=1
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) need_value "$@"; config="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --dry-run) execute=0; shift ;;
    --approved-config-sha256) need_value "$@"; approved_sha="$2"; shift 2 ;;
    --no-build) build=0; shift ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$config" ] || sc_die "--config <file> is required (see infra/runs/embedding-ingestion.example.conf)"
mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)

# ------------------------------------------------------------------ DONE line and exit handling
evidence=''
mutations=0
DONE_PRINTED=0
tee_pid=''
emit_done() {
  local line="DONE mode=$mode $*"
  printf '%s\n' "$line"
  if [ -n "$evidence" ] && [ -d "$evidence" ]; then printf '%s\n' "$line" >> "$evidence/done.txt"; fi
  DONE_PRINTED=1
}
on_exit() {
  local rc=$?
  trap - EXIT
  if [ "$DONE_PRINTED" = 0 ]; then
    local st=FAILED
    case "$rc" in 0) st=COMPLETE ;; 2) st=REFUSED ;; 3) st=STOPPED ;; 124) st=TIMED_OUT ;; 130) st=INTERRUPTED ;; esac
    emit_done "status=$st rc=$rc aws_mutations=$mutations evidence=${evidence:-none}"
  fi
  restore_fds
  exit "$rc"
}
# restore_fds: back to the terminal and let the log tee finish (it may already have died on Ctrl-C).
restore_fds() {
  if [ -n "$tee_pid" ]; then
    exec 1>&3 2>&4
    wait "$tee_pid" 2>/dev/null || true
    tee_pid=''
  fi
}
trap on_exit EXIT
on_interrupt() {
  trap - INT TERM
  restore_fds
  sc_warn "interrupted; checkpointed batches are kept and a rerun resumes"
  exit 130
}
trap on_interrupt INT TERM

# ------------------------------------------------------------------ host and tools
case "$(uname -s)" in
  Linux) ;;
  MINGW* | MSYS* | CYGWIN*) sc_die "run this script inside WSL Ubuntu, from the Linux mirror (bash scripts/wsl-sync.sh, then: cd ~/src/scholarchain-cloud)" ;;
  *) sc_die "unsupported host $(uname -s); this script runs in WSL Ubuntu" ;;
esac
if [ -z "${WSL_DISTRO_NAME:-}" ] && ! grep -qi microsoft /proc/sys/kernel/osrelease 2>/dev/null; then
  sc_warn "this Linux host does not look like WSL; continuing (the run directory must still be local)"
fi
[ "${BASH_VERSINFO[0]}" -gt 4 ] || { [ "${BASH_VERSINFO[0]}" -eq 4 ] && [ "${BASH_VERSINFO[1]}" -ge 4 ]; } ||
  sc_die "bash 4.4 or newer is required"
for tool in aws jq sha256sum awk sed timeout tee find sort paste cut xargs; do
  command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed (jq: sudo apt-get install -y jq)"
done
# The JVM's default credential chain reads environment keys before the profile, so a stray key in
# the shell would make the entry point use a different identity than the CLI. Names only are checked.
for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN; do
  [ -z "${!v:-}" ] || sc_die "environment variable $v is set; unset it so that only the named profile is used"
done

# ------------------------------------------------------------------ configuration
sc_step "CONFIG mode=$mode file=$config"
# WO-15-EA-I-R2: no key is deferred here, whatever the caller's environment holds.
# shellcheck disable=SC2034 # read by sc_load_config (lib/pipeline-common.sh)
SC_CFG_DEFER_ENV=''
sc_load_config "$config" SC_EMBED_KEYS
config_sha="$(sc_sha256 "$config")"
sc_note "config sha256: $config_sha"
if [ "$execute" = 1 ]; then
  [ -n "$approved_sha" ] || sc_die "--execute needs --approved-config-sha256 (run the dry run first; it prints configSha256)"
  [ "$approved_sha" = "$config_sha" ] || sc_die "config sha256 $config_sha does not match --approved-config-sha256 $approved_sha"
fi

PROBLEMS=()
problem() { PROBLEMS+=("$*"); printf '==> %s PROBLEM: %s\n' "$SC_TAG" "$*" >&2; }

profile="$(sc_cfg AWS_PROFILE)"
sc_match AWS_PROFILE "$profile" '^[A-Za-z0-9._-]+$' "a profile name"
region="$(sc_cfg AWS_REGION)"
sc_match AWS_REGION "$region" '^[a-z]{2}(-[a-z]+)+-[0-9]$' "a Region code"
account="$(sc_cfg EXPECTED_ACCOUNT_ID)"
sc_match EXPECTED_ACCOUNT_ID "$account" '^[0-9]{12}$' "a 12-digit account ID"
cli_timeout="$(sc_cfg AWS_CLI_TIMEOUT_SECONDS)"
sc_uint AWS_CLI_TIMEOUT_SECONDS "$cli_timeout" 10 600

env_name="$(sc_cfg ENVIRONMENT)"
sc_match ENVIRONMENT "$env_name" '^[a-z][a-z0-9-]{0,31}$' "an environment name"
curated="$(sc_cfg CURATED_BUCKET)"
sc_match CURATED_BUCKET "$curated" '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$' "an S3 bucket name"
raw_bucket="$(sc_cfg RAW_BUCKET)"
sc_match RAW_BUCKET "$raw_bucket" '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$' "an S3 bucket name"
root_prefix="$(sc_cfg S3_ROOT_PREFIX)"
sc_match S3_ROOT_PREFIX "$root_prefix" '^[A-Za-z0-9._=+-]+(/[A-Za-z0-9._=+-]+)*$' "a key prefix without leading or trailing '/'"
[[ "/$root_prefix/" != */../* ]] || sc_die "S3_ROOT_PREFIX must not contain '..'"
vbucket="$(sc_cfg VECTOR_BUCKET)"
sc_match VECTOR_BUCKET "$vbucket" '^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$' "a vector bucket name (3-63 of a-z 0-9 -)"
index_names=()
declare -A seen_index=()
for i in "${!INDEX_KEYS[@]}"; do
  n="$(sc_cfg "${INDEX_KEYS[$i]}")"
  sc_match "${INDEX_KEYS[$i]}" "$n" '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$' "an index name (3-63 of a-z 0-9 . -)"
  [ -z "${seen_index[$n]:-}" ] || sc_die "${INDEX_KEYS[$i]}: physical index name '$n' is already used by ${seen_index[$n]}"
  seen_index[$n]="${INDEX_KEYS[$i]}"
  index_names+=("$n")
done
dim="$(sc_cfg INDEX_DIMENSION)"
sc_uint INDEX_DIMENSION "$dim" 1 4096
metric="$(sc_cfg INDEX_DISTANCE_METRIC)"
case "$metric" in cosine | euclidean) ;; *) sc_die "INDEX_DISTANCE_METRIC must be cosine or euclidean, got '$metric'" ;; esac
dtype="$(sc_cfg INDEX_DATA_TYPE)"
[ "$dtype" = float32 ] || sc_die "INDEX_DATA_TYPE must be float32, got '$dtype'"
nf_keys="$(sc_cfg INDEX_NON_FILTERABLE_KEYS)"
sc_match INDEX_NON_FILTERABLE_KEYS "$nf_keys" '^[A-Za-z][A-Za-z0-9]*(,[A-Za-z][A-Za-z0-9]*)*$' "a comma list of metadata keys"
nf_json="$(printf '%s' "$nf_keys" | jq -R -c 'split(",")')"
table_prefix="$(sc_cfg DYNAMODB_TABLE_PREFIX)"
ledger_suffix="$(sc_cfg RUN_LEDGER_TABLE)"
sc_match RUN_LEDGER_TABLE "$ledger_suffix" '^[A-Za-z0-9_.-]+$' "a table name"
table="$table_prefix$ledger_suffix"
sc_match "RunLedger table name" "$table" '^[A-Za-z0-9_.-]{3,255}$' "a DynamoDB table name (3-255 of A-Z a-z 0-9 _ . -)"
pitr="$(sc_cfg DYNAMODB_POINT_IN_TIME_RECOVERY)"
case "$pitr" in true | false) ;; *) sc_die "DYNAMODB_POINT_IN_TIME_RECOVERY must be true or false" ;; esac
delprot="$(sc_cfg DYNAMODB_DELETION_PROTECTION)"
case "$delprot" in true | false) ;; *) sc_die "DYNAMODB_DELETION_PROTECTION must be true or false" ;; esac
tag_names=(course project environment owner expiration)
tag_values=()
for k in TAG_COURSE TAG_PROJECT TAG_ENVIRONMENT TAG_OWNER TAG_EXPIRATION; do
  v="$(sc_cfg "$k")"
  sc_match "$k" "$v" '^[A-Za-z0-9._:/=+@-]{1,128}$' "a tag value without commas"
  tag_values+=("$v")
done
sc_match TAG_EXPIRATION "$(sc_cfg TAG_EXPIRATION)" '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' "a date YYYY-MM-DD"
model_id="$(sc_cfg EMBEDDING_MODEL_ID)"
sc_match EMBEDDING_MODEL_ID "$model_id" '^[a-z0-9.-]+:[0-9]+$' "a Bedrock model ID"

run_dir="$(sc_cfg RUN_DIR)"
case "$run_dir" in /*) ;; *) sc_die "RUN_DIR must be an absolute Linux path, got '$run_dir'" ;; esac
[[ "$run_dir/" != */../* ]] || sc_die "RUN_DIR must not contain '..'"
! sc_is_inside_repo "$run_dir" || sc_die "RUN_DIR must be outside the repository"
exp_run_id="$(sc_cfg_or EXPECTED_RUN_ID '')"
[ -z "$exp_run_id" ] || sc_match EXPECTED_RUN_ID "$exp_run_id" "$SC_RUN_ID_RE" "run:v1:<64 hex>"
exp_plan_id="$(sc_cfg_or EXPECTED_PLAN_ID '')"
[ -z "$exp_plan_id" ] || sc_match EXPECTED_PLAN_ID "$exp_plan_id" '^[0-9a-f]{64}$' "64 hex characters"
exp_items="$(sc_cfg EXPECTED_ITEMS_PLANNED)"
exp_smoke="$(sc_cfg EXPECTED_SMOKE_IN_PLAN)"
sc_match EXPECTED_SMOKE_IN_PLAN "$exp_smoke" '^[0-9]+/[0-9]+$' "a/b"

windows="$(sc_cfg SELECTION_WINDOWS)"
sc_match SELECTION_WINDOWS "$windows" '^[0-9]{4}-[0-9]{4}(,[0-9]{4}-[0-9]{4})*$' "a comma list of YYYY-YYYY"
seed="$(sc_cfg SELECTION_SEED)"
sc_match SELECTION_SEED "$seed" '^[A-Za-z0-9._-]{1,64}$' "a seed token"
max_vectors="$(sc_cfg MAX_VECTORS)"
sc_uint MAX_VECTORS "$max_vectors" 1 "$CEIL_MAX_VECTORS"
max_items="$(sc_cfg MAX_ITEMS)"
sc_uint MAX_ITEMS "$max_items" 1 "$max_vectors"
max_items_run="$(sc_cfg MAX_ITEMS_PER_RUN)"
sc_uint MAX_ITEMS_PER_RUN "$max_items_run" 1 "$max_vectors"
sc_uint EXPECTED_ITEMS_PLANNED "$exp_items" 1 "$max_items"
caps=()
for k in "${CAP_KEYS[@]}"; do
  v="$(sc_cfg "$k")"
  sc_uint "$k" "$v" 0 "$max_items"
  caps+=("$v")
done
max_tokens="$(sc_cfg MAX_INPUT_TOKENS)"
sc_uint MAX_INPUT_TOKENS "$max_tokens" 1 "$CEIL_TOKENS"
smoke_tokens="$(sc_cfg SMOKE_MAX_INPUT_TOKENS)"
sc_uint SMOKE_MAX_INPUT_TOKENS "$smoke_tokens" 0 "$max_tokens"
smoke_queries="$(sc_cfg SMOKE_MAX_QUERIES)"
sc_uint SMOKE_MAX_QUERIES "$smoke_queries" 1 1000
smoke_reads="$(sc_cfg SMOKE_MAX_TEXT_READS)"
sc_uint SMOKE_MAX_TEXT_READS "$smoke_reads" 0 100000
meta_bytes="$(sc_cfg VECTOR_METADATA_BYTES_ESTIMATE)"
sc_uint VECTOR_METADATA_BYTES_ESTIMATE "$meta_bytes" 1 65536
cost_ceiling="$(sc_cfg COST_CEILING)"
sc_decimal COST_CEILING "$cost_ceiling" "$CEIL_COST"

wall_min="$(sc_cfg MAX_WALL_MINUTES)"
sc_uint MAX_WALL_MINUTES "$wall_min" 10 "$CEIL_WALL_MINUTES"
sbt_min="$(sc_cfg SBT_TIMEOUT_MINUTES)"
sc_uint SBT_TIMEOUT_MINUTES "$sbt_min" 1 60
plan_min="$(sc_cfg PLAN_TIMEOUT_MINUTES)"
sc_uint PLAN_TIMEOUT_MINUTES "$plan_min" 1 60
ingest_budget_s="$(sc_cfg INGEST_TIME_BUDGET_SECONDS)"
sc_uint INGEST_TIME_BUDGET_SECONDS "$ingest_budget_s" 60 $((CEIL_WALL_MINUTES * 60))
ingest_min="$(sc_cfg INGEST_TIMEOUT_MINUTES)"
sc_uint INGEST_TIMEOUT_MINUTES "$ingest_min" $((ingest_budget_s / 60 + 10)) "$CEIL_WALL_MINUTES"
smoke_min="$(sc_cfg SMOKE_TIMEOUT_MINUTES)"
sc_uint SMOKE_TIMEOUT_MINUTES "$smoke_min" 1 60
phase_sum=$((sbt_min + plan_min + ingest_min + smoke_min + 5))
[ "$phase_sum" -le "$wall_min" ] ||
  sc_die "SBT+PLAN+INGEST+SMOKE timeouts plus 5 minutes is $phase_sum, above MAX_WALL_MINUTES=$wall_min"

currency="$(sc_cfg_or PRICE_CURRENCY '')"
[ -z "$currency" ] || sc_match PRICE_CURRENCY "$currency" '^[A-Z]{3}$' "an ISO 4217 code"
prices=()
priced=0
for k in "${PRICE_KEYS[@]}"; do
  v="$(sc_cfg_or "$k" '')"
  if [ -n "$v" ]; then
    [[ "$v" =~ ^[0-9]+(\.[0-9]+)?$ ]] || sc_die "$k must be a non-negative decimal, got '$v'"
    priced=$((priced + 1))
  fi
  prices+=("$v")
done
prices_source="$(sc_cfg_or PRICES_SOURCE '')"
prices_taken="$(sc_cfg_or PRICES_TAKEN_ON '')"
if [ "$priced" -gt 0 ]; then
  [ -n "$currency" ] || sc_die "PRICE_CURRENCY is required when a price is set"
  sc_match PRICES_SOURCE "$prices_source" '^https://[A-Za-z0-9._/:=+%~-]+$' "the https URL the prices were taken from"
  sc_match PRICES_TAKEN_ON "$prices_taken" '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' "the date YYYY-MM-DD the prices were taken"
fi

evidence_root="$(sc_cfg EVIDENCE_ROOT)"
case "$evidence_root" in /*) ;; *) sc_die "EVIDENCE_ROOT must be an absolute Linux path, got '$evidence_root'" ;; esac
[[ "$evidence_root/" != */../* ]] || sc_die "EVIDENCE_ROOT must not contain '..'"
! sc_is_inside_repo "$evidence_root" || sc_die "EVIDENCE_ROOT must be outside the repository"
java_home="$(sc_cfg_or LOCAL_JAVA_HOME '')"

# Placeholders still present: listed as problems (dry run reports them, --execute refuses).
for k in "${SC_EMBED_KEYS[@]}"; do
  case "${SC_CFG[$k]:-}" in *CHANGE_ME* | *change-me*) problem "$k still holds a placeholder (CHANGE_ME / change-me)" ;; esac
done
[ "$account" != 000000000000 ] || problem "EXPECTED_ACCOUNT_ID is the dummy 000000000000"

# ------------------------------------------------------------------ evidence directory and log
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
evidence="$evidence_root/embedding-ingestion/$mode-$stamp"
[ ! -e "$evidence" ] || sc_die "evidence directory already exists: $evidence"
mkdir -p -- "$evidence/aws" "$evidence/requests"
exec 3>&1 4>&2
exec > >(tee -a "$evidence/run.log") 2>&1
tee_pid=$!
cp -- "$config" "$evidence/run-config.conf"
sc_step "EVIDENCE $evidence"
start_epoch="$(date +%s)"

sc_note "mode:           $mode (aws mutations allowed: $([ "$execute" = 1 ] && echo yes || echo no))"
sc_note "region/profile: $region / $profile  expected account: $account"
sc_note "vector bucket:  $vbucket  indexes: ${index_names[*]}"
sc_note "index spec:     dimension=$dim metric=$metric dataType=$dtype nonFilterable=$nf_keys"
sc_note "text bucket:    s3://$curated/$root_prefix/  (raw-bucket setting: $raw_bucket, not touched)"
sc_note "RunLedger:      $table  PITR=$pitr deletionProtection=$delprot (applied only on create)"
sc_note "model:          $model_id"
sc_note "run directory:  $run_dir"
sc_note "selection:      windows=$windows seed=$seed maxItems=$max_items maxItemsPerRun=$max_items_run"
for i in "${!LOGICAL_INDEXES[@]}"; do sc_note "                ${LOGICAL_INDEXES[$i]} cap=${caps[$i]}"; done
sc_note "bounds:         maxVectors=$max_vectors maxInputTokens=$max_tokens costCeiling=$cost_ceiling ${currency:-<no currency>}"
sc_note "time:           wall<=${wall_min}m sbt<=${sbt_min}m plan<=${plan_min}m ingest<=${ingest_min}m (queue budget ${ingest_budget_s}s) smoke<=${smoke_min}m"
if [ "$priced" -gt 0 ]; then
  sc_note "prices:         $priced of ${#PRICE_KEYS[@]} set, $currency, from $prices_source taken $prices_taken"
else
  sc_note "prices:         none set (cost=UNPRICED)"
fi

# ------------------------------------------------------------------ static checks of the repository
sc_step "STATIC-CHECKS"
example_conf="$SC_REPO_ROOT/modules/services/src/main/resources/scholarchain/services/embedding-ingestion-example.conf"
if [ ! -f "$example_conf" ]; then
  problem "services example configuration not found: $example_conf"
else
  spec_block="$(awk '/^vector-index-spec[ \t]*\{/ { f = 1; next } f && /^\}/ { exit } f { print }' "$example_conf")"
  s_dim="$(printf '%s\n' "$spec_block" | sed -n 's/^[[:space:]]*dimension[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p')"
  s_metric="$(printf '%s\n' "$spec_block" | sed -n 's/^[[:space:]]*distance-metric[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p')"
  s_dtype="$(printf '%s\n' "$spec_block" | sed -n 's/^[[:space:]]*data-type[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p')"
  s_keys="$(printf '%s\n' "$spec_block" | sed -n 's/^[[:space:]]*non-filterable-keys[[:space:]]*=[[:space:]]*\[\(.*\)\].*/\1/p' | tr -d ' "')"
  sc_note "loader index spec: dimension=$s_dim metric=$s_metric dataType=$s_dtype nonFilterable=$s_keys"
  [ "$s_dim" = "$dim" ] || problem "INDEX_DIMENSION=$dim differs from the loader's vector-index-spec dimension '$s_dim'"
  [ "$s_metric" = "$metric" ] || problem "INDEX_DISTANCE_METRIC=$metric differs from the loader's '$s_metric'"
  [ "$s_dtype" = "$dtype" ] || problem "INDEX_DATA_TYPE=$dtype differs from the loader's '$s_dtype'"
  [ "$(printf '%s' "$s_keys" | tr ',' '\n' | LC_ALL=C sort | paste -sd, -)" = \
    "$(printf '%s' "$nf_keys" | tr ',' '\n' | LC_ALL=C sort | paste -sd, -)" ] ||
    problem "INDEX_NON_FILTERABLE_KEYS differs from the loader's non-filterable-keys '$s_keys'"
fi
if [ -d "$run_dir" ]; then
  sc_note "run directory present"
else
  problem "RUN_DIR is not a directory: $run_dir"
fi
if git -C "$SC_REPO_ROOT" rev-parse HEAD >/dev/null 2>&1; then
  sc_git_state
  sc_note "git: $SC_GIT_SHA dirty=$SC_GIT_DIRTY"
else
  SC_GIT_SHA='unavailable'
  SC_GIT_DIRTY='unknown'
  sc_note "git: unavailable (WSL mirror without .git; the build manifest below identifies the code)"
fi

# ------------------------------------------------------------------ AWS CLI wrapper
# aws_call <ro|rw> <label> <timeout seconds> <service> <operation> [args...]
# Sets AWS_RC, AWS_JSON (response file), AWS_ERRF (stderr file). Read-only calls are limited to
# get-/describe-/head-/list-/wait operations; mutations to create-/put-/update- and only with --execute.
aws_n=0
AWS_RC=0
AWS_JSON=''
AWS_ERRF=''
aws_call() {
  local kind="$1" label="$2" secs="$3" base
  shift 3
  local svc="$1" op="$2"
  if [ "$kind" = ro ]; then
    case "$op" in get-* | describe-* | head-* | list-* | wait) ;; *) sc_die "internal: aws $svc $op is not a read-only call" ;; esac
  else
    [ "$execute" = 1 ] || sc_die "internal: aws $svc $op attempted without --execute"
    case "$op" in create-* | put-* | update-*) ;; *) sc_die "internal: aws $svc $op is not an allowed mutation" ;; esac
  fi
  aws_n=$((aws_n + 1))
  base="$(printf '%s/aws/%03d-%s' "$evidence" "$aws_n" "$label")"
  AWS_JSON="$base.json"
  AWS_ERRF="$base.err"
  printf 'aws --profile %s --region %s %s\n' "$profile" "$region" "$*" > "$base.cmd"
  sc_note "aws $([ "$kind" = ro ] && echo read || echo WRITE): $svc $op [$label]"
  set +e
  timeout --kill-after=10s "$secs" aws --profile "$profile" --region "$region" --output json \
    --cli-connect-timeout 15 --cli-read-timeout "$secs" "$@" > "$AWS_JSON" 2> "$AWS_ERRF"
  AWS_RC=$?
  set -e
  if [ "$kind" = rw ] && [ "$AWS_RC" = 0 ]; then mutations=$((mutations + 1)); fi
  return 0
}
aws_err() { tr -d '\r' < "$AWS_ERRF" | sed '/^[[:space:]]*$/d' | head -n 3 | tr '\n' ' '; }
aws_err_has() { grep -Eq "$1" "$AWS_ERRF"; }
# rw_or_die: a failed mutation ends the run (exit 1); the evidence keeps the error.
rw_or_die() {
  if [ "$AWS_RC" != 0 ]; then
    printf '==> %s FAILED: %s: %s\n' "$SC_TAG" "$1" "$(aws_err)" >&2
    exit 1
  fi
}

# ------------------------------------------------------------------ preflight: identity
sc_step "PREFLIGHT identity"
export AWS_PAGER=''
sc_note "aws cli: $(aws --version 2>&1 | tr -d '\r' | head -n 1) (s3vectors needs a recent AWS CLI v2)"
aws_call ro sts-identity "$cli_timeout" sts get-caller-identity
if [ "$AWS_RC" = 0 ]; then
  actual_account="$(jq -r '.Account' "$AWS_JSON")"
  sc_note "account $actual_account ($(jq -r '.Arn' "$AWS_JSON" | sed 's#^arn:aws:[a-z]*::[0-9]*:##'))"
  [ "$actual_account" = "$account" ] || problem "profile $profile resolves to account $actual_account, not EXPECTED_ACCOUNT_ID $account"
else
  problem "sts get-caller-identity failed for profile $profile (for SSO: aws sso login --profile $profile): $(aws_err)"
fi

# ------------------------------------------------------------------ preflight: resources
# State per resource: absent | found | mismatch | error. Only 'absent' is ever created.
sc_step "PREFLIGHT vector bucket $vbucket"
vb_state=error
vb_arn="arn:aws:s3vectors:$region:$account:bucket/$vbucket"
aws_call ro get-vector-bucket "$cli_timeout" s3vectors get-vector-bucket --vector-bucket-name "$vbucket"
if [ "$AWS_RC" = 0 ]; then
  vb_state=found
  vb_arn="$(jq -r '.vectorBucket.vectorBucketArn // empty' "$AWS_JSON")"
  vb_arn="${vb_arn:-arn:aws:s3vectors:$region:$account:bucket/$vbucket}"
  sc_note "found: $vb_arn sse=$(jq -r '.vectorBucket.encryptionConfiguration.sseType // "default"' "$AWS_JSON")"
elif aws_err_has 'NotFoundException'; then
  vb_state=absent
  sc_note "absent"
else
  problem "s3vectors get-vector-bucket $vbucket failed: $(aws_err)"
fi

# index_mismatch <get-index response>: prints one reason per difference from the configured spec.
index_mismatch() {
  jq -r --argjson dim "$dim" --arg metric "$metric" --arg dtype "$dtype" --argjson keys "$nf_json" '
    .index as $i | [
      (if $i.dimension != $dim then "dimension \($i.dimension) != \($dim)" else empty end),
      (if $i.distanceMetric != $metric then "distanceMetric \($i.distanceMetric) != \($metric)" else empty end),
      (if $i.dataType != $dtype then "dataType \($i.dataType) != \($dtype)" else empty end),
      ((($i.metadataConfiguration.nonFilterableMetadataKeys // []) | sort) as $have
        | if $have != ($keys | sort) then "nonFilterableMetadataKeys \($have | join(",")) != \($keys | sort | join(","))" else empty end)
    ] | .[]' "$1"
}

idx_state=()
idx_arn=()
for i in "${!index_names[@]}"; do
  n="${index_names[$i]}"
  sc_step "PREFLIGHT index ${LOGICAL_INDEXES[$i]} -> $n"
  idx_arn[i]="$vb_arn/index/$n"
  if [ "$vb_state" = absent ]; then
    idx_state[i]=absent
    sc_note "absent (vector bucket absent)"
    continue
  fi
  if [ "$vb_state" != found ]; then
    idx_state[i]=error
    sc_note "not checked (vector bucket state $vb_state)"
    continue
  fi
  aws_call ro "get-index-$n" "$cli_timeout" s3vectors get-index --vector-bucket-name "$vbucket" --index-name "$n"
  if [ "$AWS_RC" = 0 ]; then
    reasons="$(index_mismatch "$AWS_JSON")" || reasons="get-index response not readable"
    a="$(jq -r '.index.indexArn // empty' "$AWS_JSON")"
    [ -z "$a" ] || idx_arn[i]="$a"
    if [ -z "$reasons" ]; then
      idx_state[i]=found
      sc_note "found, definition matches"
    else
      idx_state[i]=mismatch
      problem "index $n exists with another definition (refused; it is never changed or deleted): $(printf '%s' "$reasons" | paste -sd ';' -)"
    fi
  elif aws_err_has 'NotFoundException'; then
    idx_state[i]=absent
    sc_note "absent"
  else
    idx_state[i]=error
    problem "s3vectors get-index $n failed: $(aws_err)"
  fi
done

sc_step "PREFLIGHT S3 bucket $curated"
s3_state=error
aws_call ro head-bucket "$cli_timeout" s3api head-bucket --bucket "$curated" --expected-bucket-owner "$account"
if [ "$AWS_RC" = 0 ]; then
  s3_state=found
  aws_call ro get-bucket-location "$cli_timeout" s3api get-bucket-location --bucket "$curated" --expected-bucket-owner "$account"
  if [ "$AWS_RC" = 0 ]; then
    loc="$(jq -r '.LocationConstraint // "us-east-1"' "$AWS_JSON")"
    [ "$loc" != EU ] || loc=eu-west-1
    [ -n "$loc" ] || loc=us-east-1
    [ "$loc" = "$region" ] || { s3_state=mismatch; problem "bucket $curated is in $loc, not $region"; }
  else
    s3_state=error
    problem "get-bucket-location $curated failed: $(aws_err)"
  fi
  aws_call ro get-public-access-block "$cli_timeout" s3api get-public-access-block --bucket "$curated" --expected-bucket-owner "$account"
  if [ "$AWS_RC" = 0 ]; then
    pab="$(jq -r '.PublicAccessBlockConfiguration | [.BlockPublicAcls, .IgnorePublicAcls, .BlockPublicPolicy, .RestrictPublicBuckets] | all' "$AWS_JSON")"
    [ "$pab" = true ] || { s3_state=mismatch; problem "bucket $curated does not block all public access (refused; the script never changes an existing bucket)"; }
  elif aws_err_has 'NoSuchPublicAccessBlockConfiguration'; then
    s3_state=mismatch
    problem "bucket $curated has no Block Public Access configuration (refused)"
  else
    s3_state=error
    problem "get-public-access-block $curated failed: $(aws_err)"
  fi
  aws_call ro get-bucket-encryption "$cli_timeout" s3api get-bucket-encryption --bucket "$curated" --expected-bucket-owner "$account"
  if [ "$AWS_RC" = 0 ]; then
    sse="$(jq -r '.ServerSideEncryptionConfiguration.Rules[0].ApplyServerSideEncryptionByDefault.SSEAlgorithm // empty' "$AWS_JSON")"
    [ -n "$sse" ] || { s3_state=mismatch; problem "bucket $curated has no default encryption rule (refused)"; }
    sc_note "default encryption: ${sse:-none}"
  else
    s3_state=mismatch
    problem "bucket $curated: default encryption not readable or absent: $(aws_err)"
  fi
  [ "$s3_state" != found ] || sc_note "found, in $region, owned by $account, public access blocked, encrypted"
elif aws_err_has '(Not Found|404)'; then
  s3_state=absent
  sc_note "absent"
elif aws_err_has '(Forbidden|403)'; then
  problem "bucket $curated exists but is not accessible as account $account (another owner, or missing s3:ListBucket); choose another CURATED_BUCKET"
else
  problem "s3api head-bucket $curated failed: $(aws_err)"
fi

sc_step "PREFLIGHT RunLedger table $table"
tb_state=error
tb_arn="arn:aws:dynamodb:$region:$account:table/$table"
aws_call ro describe-table "$cli_timeout" dynamodb describe-table --table-name "$table"
if [ "$AWS_RC" = 0 ]; then
  tb_arn="$(jq -r '.Table.TableArn' "$AWS_JSON")"
  reasons="$(jq -r '.Table as $t | [
      (if ([$t.KeySchema[] | select(.KeyType == "HASH") | .AttributeName] != ["runId"]) then "partition key is not runId" else empty end),
      (if ([$t.KeySchema[] | select(.KeyType == "RANGE") | .AttributeName] != ["eventKey"]) then "sort key is not eventKey" else empty end),
      (if ([$t.AttributeDefinitions[] | select(.AttributeName == "runId" or .AttributeName == "eventKey") | .AttributeType] | unique) != ["S"] then "key attributes are not both type S" else empty end),
      (if (($t.GlobalSecondaryIndexes // []) | length) > 0 then "has global secondary indexes" else empty end),
      (if (($t.LocalSecondaryIndexes // []) | length) > 0 then "has local secondary indexes" else empty end),
      (if ($t.BillingModeSummary.BillingMode // "PROVISIONED") != "PAY_PER_REQUEST" then "billing mode is not PAY_PER_REQUEST" else empty end),
      (if $t.TableStatus != "ACTIVE" then "status \($t.TableStatus)" else empty end)
    ] | .[]' "$AWS_JSON")" || reasons="describe-table response not readable"
  tb_state=found
  if [ -n "$reasons" ]; then
    tb_state=mismatch
    problem "table $table exists with another definition (refused): $(printf '%s' "$reasons" | paste -sd ';' -)"
  fi
  aws_call ro describe-time-to-live "$cli_timeout" dynamodb describe-time-to-live --table-name "$table"
  if [ "$AWS_RC" = 0 ]; then
    ttl="$(jq -r '.TimeToLiveDescription.TimeToLiveStatus // "DISABLED"' "$AWS_JSON")"
    [ "$ttl" = DISABLED ] || { tb_state=mismatch; problem "table $table has TTL $ttl; RunLedger is audit data and must not expire (refused)"; }
  else
    problem "describe-time-to-live $table failed: $(aws_err)"
  fi
  aws_call ro describe-continuous-backups "$cli_timeout" dynamodb describe-continuous-backups --table-name "$table"
  if [ "$AWS_RC" = 0 ]; then
    pstat="$(jq -r '.ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus // "DISABLED"' "$AWS_JSON")"
    sc_note "point-in-time recovery: $pstat"
    [ "$pstat" = ENABLED ] || sc_warn "existing table $table has point-in-time recovery $pstat (recommended ENABLED; not changed by this script)"
  else
    sc_warn "describe-continuous-backups $table failed: $(aws_err)"
  fi
  [ "$tb_state" != found ] || sc_note "found, definition matches"
elif aws_err_has 'ResourceNotFoundException'; then
  tb_state=absent
  sc_note "absent"
else
  problem "dynamodb describe-table $table failed: $(aws_err)"
fi

sc_step "PREFLIGHT Bedrock model $model_id"
aws_call ro get-foundation-model "$cli_timeout" bedrock get-foundation-model --model-identifier "$model_id"
if [ "$AWS_RC" = 0 ]; then
  m_status="$(jq -r '.modelDetails.modelLifecycle.status // "UNKNOWN"' "$AWS_JSON")"
  m_out="$(jq -r '(.modelDetails.outputModalities // []) | join(",")' "$AWS_JSON")"
  sc_note "lifecycle=$m_status output=$m_out"
  [ "$m_status" = ACTIVE ] || problem "model $model_id lifecycle is $m_status, not ACTIVE"
  [[ ",$m_out," == *,EMBEDDING,* ]] || problem "model $model_id does not output EMBEDDING"
else
  problem "bedrock get-foundation-model $model_id failed: $(aws_err)"
fi

# ------------------------------------------------------------------ build
sc_step "BUILD"
if [ -n "$java_home" ]; then
  [ -x "$java_home/bin/java" ] || sc_die "LOCAL_JAVA_HOME has no bin/java: $java_home"
  export JAVA_HOME="$java_home"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
stage_dir="$SC_REPO_ROOT/modules/services/target/universal/stage"
bin="$stage_dir/bin/services"
if [ "$build" = 1 ]; then
  if command -v sbt >/dev/null 2>&1 && command -v java >/dev/null 2>&1; then
    sc_note "sbt -batch services/stage (timeout ${sbt_min}m; also kept in sbt-stage.log)"
    set +e
    (cd "$SC_REPO_ROOT" && timeout --kill-after=30s "${sbt_min}m" sbt -batch services/stage < /dev/null) 2>&1 |
      tee "$evidence/sbt-stage.log" | sed 's/^/    sbt: /'
    rc="${PIPESTATUS[0]}"
    set -e
    [ "$rc" = 0 ] || problem "sbt -batch services/stage failed with exit $rc (see $evidence/sbt-stage.log)"
  else
    problem "sbt or java is not on PATH (set LOCAL_JAVA_HOME, install sbt in WSL)"
  fi
else
  sc_note "--no-build: reusing $stage_dir"
fi
build_digest='<missing>'
if [ -x "$bin" ] && [ -d "$stage_dir/lib" ]; then
  (cd "$stage_dir" && find lib bin -type f -print | LC_ALL=C sort | xargs -r sha256sum) > "$evidence/build-manifest.txt"
  build_digest="$(sc_sha256 "$evidence/build-manifest.txt")"
  sc_note "staged: $bin ($(wc -l < "$evidence/build-manifest.txt" | tr -d ' ') files, manifest sha256 $build_digest)"
else
  problem "staged launcher not found: $bin"
fi

# ------------------------------------------------------------------ deployment configuration
hq() { printf '"%s"' "$1"; }
hlist() {
  local -a a
  local out='' x
  IFS=',' read -r -a a <<< "$1"
  for x in "${a[@]}"; do out+="${out:+, }\"$x\""; done
  printf '[%s]' "$out"
}
deploy_conf="$evidence/deployment.conf"
{
  printf '# Generated by scripts/run-embedding-ingestion.sh from run configuration sha256 %s.\n' "$config_sha"
  printf '# Regenerated on every run; do not edit. No secret or credential is written here.\n'
  printf 'include classpath("scholarchain/services/embedding-ingestion-example.conf")\n\n'
  printf 'scholarchain {\n'
  printf '  config-version = 1\n'
  printf '  environment = %s\n' "$(hq "$env_name")"
  printf '  aws.region = %s\n' "$(hq "$region")"
  printf '  storage {\n'
  printf '    raw-bucket = %s\n' "$(hq "$raw_bucket")"
  printf '    curated-bucket = %s\n' "$(hq "$curated")"
  printf '    dynamodb-table-prefix = %s\n' "$(hq "$table_prefix")"
  printf '    vector-bucket = %s\n' "$(hq "$vbucket")"
  printf '    vector-indexes {\n'
  for i in "${!LOGICAL_INDEXES[@]}"; do printf '      %s = %s\n' "${LOGICAL_INDEXES[$i]}" "$(hq "${index_names[$i]}")"; done
  printf '    }\n'
  printf '  }\n'
  printf '  models.embedding-model-id = %s\n' "$(hq "$model_id")"
  printf '  storage-loader {\n'
  printf '    s3.root-prefix = %s\n' "$(hq "$root_prefix")"
  printf '    dynamodb.tables.run-ledger = %s\n' "$(hq "$ledger_suffix")"
  printf '    embedding-queue {\n'
  printf '      max-items-per-run = %s\n' "$max_items_run"
  printf '      time-budget-seconds = %s\n' "$ingest_budget_s"
  printf '      selection {\n'
  printf '        windows = %s\n' "$(hlist "$windows")"
  printf '        seed = %s\n' "$(hq "$seed")"
  printf '        max-items = %s\n' "$max_items"
  printf '        per-index-max-items {\n'
  for i in "${!LOGICAL_INDEXES[@]}"; do printf '          %s = %s\n' "${LOGICAL_INDEXES[$i]}" "${caps[$i]}"; done
  printf '        }\n'
  printf '      }\n'
  printf '    }\n'
  printf '  }\n'
  printf '  rag.embedding {\n'
  printf '    region = %s\n' "$(hq "$region")"
  printf '    credentials-profile = %s\n' "$(hq "$profile")"
  printf '  }\n'
  printf '  ingestion.pricing {\n'
  printf '    # Prices from %s, taken on %s (run configuration).\n' "${prices_source:-<not set>}" "${prices_taken:-<not set>}"
  [ -z "$currency" ] || printf '    currency = %s\n' "$(hq "$currency")"
  for i in "${!PRICE_KEYS[@]}"; do
    [ -z "${prices[$i]}" ] || printf '    %s = %s\n' "${PRICE_HOCON[$i]}" "$(hq "${prices[$i]}")"
  done
  printf '  }\n'
  printf '}\n'
} > "$deploy_conf"
sc_note "deployment file: $deploy_conf (sha256 $(sc_sha256 "$deploy_conf"))"

# The entry point runs in a clean environment: only these variables, so no stray SCHOLARCHAIN_*,
# SCHOLARCHAIN_VECTOR_INDEX (removed key), or AWS_* setting of the shell can change it.
app_env=(
  "HOME=$HOME" "PATH=$PATH" "LANG=C.UTF-8"
  "AWS_PROFILE=$profile" "AWS_REGION=$region"
  "SCHOLARCHAIN_CONFIG_FILE=$deploy_conf"
  "SCHOLARCHAIN_AWS_REGION=$region"
  "SCHOLARCHAIN_ENVIRONMENT=$env_name"
  "SCHOLARCHAIN_RAW_BUCKET=$raw_bucket"
  "SCHOLARCHAIN_CURATED_BUCKET=$curated"
  "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX=$table_prefix"
  "SCHOLARCHAIN_VECTOR_BUCKET=$vbucket"
  "SCHOLARCHAIN_EMBEDDING_MODEL_ID=$model_id"
)
for i in "${!INDEX_ENV_VARS[@]}"; do app_env+=("${INDEX_ENV_VARS[$i]}=${index_names[$i]}"); done
[ -z "${JAVA_HOME:-}" ] || app_env+=("JAVA_HOME=$JAVA_HOME")
# Optional locations of the CLI and SDK configuration files (paths only; never read here).
for v in AWS_CONFIG_FILE AWS_SHARED_CREDENTIALS_FILE USER TMPDIR; do
  [ -z "${!v:-}" ] || app_env+=("$v=${!v}")
done

# run_app <name> <timeout minutes> <args...>: runs bin/services, stdout and stderr shown live and
# kept in <name>.stdout / <name>.stderr. Sets APP_RC and APP_DONE (its DONE line).
APP_RC=0
APP_DONE=''
run_app() {
  local name="$1" mins="$2"
  shift 2
  sc_note "bin/services $* (timeout ${mins}m)"
  set +e
  env -i "${app_env[@]}" timeout --kill-after=30s "${mins}m" "$bin" "$@" \
    2> >(tee "$evidence/$name.stderr" >&2) | tee "$evidence/$name.stdout"
  APP_RC="${PIPESTATUS[0]}"
  set -e
  APP_DONE="$(grep '^DONE mode=' "$evidence/$name.stdout" | tail -n 1 || true)"
  # Every JSON value the entry point printed (one or several lines each), as one array.
  if ! grep -v '^DONE ' "$evidence/$name.stdout" | jq -s '.' > "$evidence/$name.json" 2>/dev/null; then
    sc_warn "$name stdout is not a clean JSON stream; $name.json is empty"
    printf '[]\n' > "$evidence/$name.json"
  fi
  sc_note "$name exit $APP_RC"
}
field() { printf '%s\n' "$1" | tr ' ' '\n' | sed -n "s/^$2=//p" | head -n 1; }

# ------------------------------------------------------------------ offline plan
sc_step "PLAN (offline, no AWS call)"
plan_ok=0
docs=0 batches=0 chars=0 items_planned=0
if [ -x "$bin" ] && [ -d "$run_dir" ]; then
  run_app plan "$plan_min" plan --run-dir "$run_dir"
  jq '.[] | select(.kind == "plan-summary")' "$evidence/plan.json" > "$evidence/plan-summary.json" || true
  sc_note "plan: $APP_DONE"
  p_status="$(field "$APP_DONE" status)"
  items_planned="$(field "$APP_DONE" itemsPlanned)"
  p_smoke="$(field "$APP_DONE" smokeInPlan)"
  p_run="$(field "$APP_DONE" runId)"
  p_plan="$(field "$APP_DONE" planId)"
  docs="$(jq -r '.render.documents // 0 | floor' "$evidence/plan-summary.json" 2>/dev/null || echo 0)"
  batches="$(jq -r '.batches // 0' "$evidence/plan-summary.json" 2>/dev/null || echo 0)"
  chars="$(jq -r '.render.embeddingInputChars // 0 | floor' "$evidence/plan-summary.json" 2>/dev/null || echo 0)"
  plan_ok=1
  [ "$APP_RC" = 0 ] || { plan_ok=0; problem "services plan exited $APP_RC"; }
  [ "$p_status" = PLANNED ] || { plan_ok=0; problem "plan status is '${p_status:-none}', not PLANNED"; }
  [ "$items_planned" = "$exp_items" ] || { plan_ok=0; problem "plan itemsPlanned=${items_planned:-none}, expected $exp_items"; }
  [ "$p_smoke" = "$exp_smoke" ] || { plan_ok=0; problem "plan smokeInPlan=${p_smoke:-none}, expected $exp_smoke"; }
  [ -z "$exp_run_id" ] || [ "$p_run" = "$exp_run_id" ] || { plan_ok=0; problem "plan runId=${p_run:-none}, expected $exp_run_id"; }
  [ -z "$exp_plan_id" ] || [ "$p_plan" = "$exp_plan_id" ] || { plan_ok=0; problem "plan planId=${p_plan:-none}, expected $exp_plan_id"; }
  [[ "$docs" =~ ^[0-9]+$ ]] || docs=0
  [[ "$batches" =~ ^[0-9]+$ ]] || batches=0
  [[ "$chars" =~ ^[0-9]+$ ]] || chars=0
  [ "$docs" -le "$max_vectors" ] || { plan_ok=0; problem "plan renders $docs documents (vectors), above MAX_VECTORS=$max_vectors"; }
  [[ "$items_planned" =~ ^[0-9]+$ ]] && [ "$items_planned" -le "$max_vectors" ] ||
    { plan_ok=0; problem "plan itemsPlanned=${items_planned:-none} is above MAX_VECTORS=$max_vectors"; }
  sc_note "documents=$docs batches=$batches embeddingInputChars=$chars"
  jq -r '.itemsByIndex // {} | to_entries[] | "    itemsByIndex \(.key)=\(.value)"' "$evidence/plan-summary.json" 2>/dev/null || true
else
  problem "plan not run (staged launcher or RUN_DIR missing)"
fi

# ------------------------------------------------------------------ bounds: tokens and cost
sc_step "BOUNDS"
est_tokens=$((chars + smoke_tokens))
sc_note "token estimate: <= $est_tokens (1 token per embedding-input character, plus $smoke_tokens for smoke); budget $max_tokens"
[ "$est_tokens" -le "$max_tokens" ] || problem "estimated input tokens $est_tokens exceed MAX_INPUT_TOKENS=$max_tokens"
# Conservative request counts from the plan: one text object per document, one checkpoint per batch
# plus plan.json, a HEAD and a GET per object, one GetVectors per document, and RunLedger writes of
# one per document and batch.
est_bytes=$((docs * (4 * dim + meta_bytes)))
est_s3_put=$((docs + batches + 1))
est_s3_get=$((2 * (docs + batches + 1) + smoke_reads))
est_v_get=$((docs + 10))
est_ddb=$((docs + batches + 10))
cost_status=UNPRICED
est_cost='UNPRICED'
if [ "$priced" = "${#PRICE_KEYS[@]}" ]; then
  est_cost="$(awk -v t="$est_tokens" -v b="$est_bytes" -v q="$smoke_queries" -v vg="$est_v_get" -v sp="$est_s3_put" \
    -v sg="$est_s3_get" -v dd="$est_ddb" -v p1="${prices[0]}" -v p2="${prices[1]}" -v p3="${prices[2]}" -v p4="${prices[3]}" \
    -v p5="${prices[4]}" -v p6="${prices[5]}" -v p7="${prices[6]}" -v p8="${prices[7]}" 'BEGIN {
      gb = 1073741824
      printf "%.6f", t / 1000 * p1 + b / gb * p2 + b / gb * p3 + q / 1000 * p4 + vg / 1000 * p5 + sp / 1000 * p6 + sg / 1000 * p7 + dd / 1000000 * p8 }')"
  cost_status=PRICED
fi
{
  printf 'schema=scholarchain-embedding-cost-precheck-v1\n'
  printf 'note=ESTIMATE from plan counts and configured prices; conservative; not a bill\n'
  printf 'documents=%s\nbatches=%s\nembeddingInputChars=%s\n' "$docs" "$batches" "$chars"
  printf 'inputTokensUpperEstimate=%s\nputVectorsBytesEstimate=%s\nsmokeQueries=%s\n' "$est_tokens" "$est_bytes" "$smoke_queries"
  printf 's3VectorsGetRequests=%s\ns3PutRequests=%s\ns3GetRequests=%s\ndynamodbWrites=%s\n' "$est_v_get" "$est_s3_put" "$est_s3_get" "$est_ddb"
  printf 'pricesSet=%s/%s\ncurrency=%s\npricesSource=%s\npricesTakenOn=%s\n' "$priced" "${#PRICE_KEYS[@]}" "${currency:-none}" "${prices_source:-none}" "${prices_taken:-none}"
  printf 'estimate=%s\nceiling=%s\n' "$est_cost" "$cost_ceiling"
} > "$evidence/estimate.txt"
sed 's/^/    /' "$evidence/estimate.txt"
if [ "$cost_status" = PRICED ]; then
  awk -v e="$est_cost" -v c="$cost_ceiling" 'BEGIN { exit !(e + 0 <= c + 0) }' ||
    problem "cost estimate $est_cost $currency exceeds COST_CEILING=$cost_ceiling"
else
  sc_warn "cost is UNPRICED ($priced of ${#PRICE_KEYS[@]} prices set): the ceiling COST_CEILING=$cost_ceiling cannot be checked"
fi

# ------------------------------------------------------------------ what --execute creates
would_create=()
create_plan() { would_create+=("$1"); sc_note "WOULD CREATE: $1"; }
sc_step "CREATE-PLAN"
if [ "$s3_state" = absent ]; then
  create_plan "s3 bucket $curated: s3api create-bucket$([ "$region" = us-east-1 ] || printf ' --create-bucket-configuration LocationConstraint=%s' "$region"); put-public-access-block (all four true); put-bucket-encryption (SSE-S3 AES256); put-bucket-tagging (${tag_names[*]})"
fi
if [ "$vb_state" = absent ]; then
  create_plan "vector bucket $vbucket: s3vectors create-vector-bucket --encryption-configuration sseType=AES256"
fi
for i in "${!index_names[@]}"; do
  [ "${idx_state[$i]}" != absent ] ||
    create_plan "index ${index_names[$i]}: s3vectors create-index --data-type $dtype --dimension $dim --distance-metric $metric --metadata-configuration nonFilterableMetadataKeys=$nf_keys"
done
if [ "$tb_state" = absent ]; then
  create_plan "table $table: dynamodb create-table runId(S,HASH) eventKey(S,RANGE) PAY_PER_REQUEST deletionProtection=$delprot tags; wait table-exists$([ "$pitr" = true ] && printf '; update-continuous-backups PointInTimeRecoveryEnabled=true')"
fi
[ "${#would_create[@]}" -gt 0 ] || sc_note "nothing to create: every resource exists with the expected definition"

found_count=0
for s in "$vb_state" "$s3_state" "$tb_state" "${idx_state[@]}"; do [ "$s" != found ] || found_count=$((found_count + 1)); done

# ------------------------------------------------------------------ inventory for cleanup
write_inventory() {
  {
    printf 'schema=scholarchain-phase08-inventory-v1\n'
    printf '# Resources cleanup must cover (human-only, scripts/cleanup.sh). state: created by this run, found, absent.\n'
    printf 'account=%s\nregion=%s\n' "$account" "$region"
    printf 'vector-bucket\t%s\t%s\n' "$vb_arn" "$vb_state"
    for i in "${!index_names[@]}"; do printf 'vector-index\t%s\t%s\n' "${idx_arn[$i]}" "${idx_state[$i]}"; done
    printf 's3-bucket\tarn:aws:s3:::%s\t%s\n' "$curated" "$s3_state"
    printf 's3-prefix\ts3://%s/%s/semantic-context/\ttext objects (per index, snapshot, schema, run)\n' "$curated" "$root_prefix"
    printf 's3-prefix\ts3://%s/%s/reports/storage.embedding-queue/\tcheckpoints (plan.json, batch-NNNNNN.json)\n' "$curated" "$root_prefix"
    printf 'dynamodb-table\t%s\t%s\tdeletionProtection=%s (as created by this script)\n' "$tb_arn" "$tb_state" "$delprot"
  } > "$evidence/inventory.txt"
}
write_inventory

# ------------------------------------------------------------------ dry run ends here
if [ "$execute" = 0 ] || [ "${#PROBLEMS[@]}" -gt 0 ]; then
  sc_step "PROBLEMS ${#PROBLEMS[@]}"
  for p in "${PROBLEMS[@]}"; do sc_note "- $p"; done
  status=READY
  [ "${#PROBLEMS[@]}" = 0 ] || status=NOT_READY
  if [ "$execute" = 1 ]; then
    status=REFUSED
    sc_step "REFUSED: --execute makes no AWS change while preflight problems remain"
  else
    sc_note "next: bash scripts/run-embedding-ingestion.sh --config $config --execute --approved-config-sha256 $config_sha"
  fi
  emit_done "status=$status problems=${#PROBLEMS[@]} would_create=${#would_create[@]} found=$found_count itemsPlanned=${items_planned:-0} documents=$docs batches=$batches estimatedInputTokens<=$est_tokens tokenBudget=$max_tokens cost=$est_cost costCeiling=$cost_ceiling configSha256=$config_sha buildManifestSha256=$build_digest aws_mutations=$mutations evidence=$evidence"
  [ "$status" = READY ] && exit 0
  exit 2
fi

# ================================================================== execute
[ "$plan_ok" = 1 ] || sc_die "internal: plan not verified"

created=()
json_file() { printf '%s' "$2" > "$evidence/requests/$1"; printf 'file://%s/requests/%s' "$evidence" "$1"; }
tags_s3="$(for i in "${!tag_names[@]}"; do printf '{"Key":"%s","Value":"%s"}\n' "${tag_names[$i]}" "${tag_values[$i]}"; done | jq -s -c '{TagSet: .}')"
tags_ddb="$(for i in "${!tag_names[@]}"; do printf '{"Key":"%s","Value":"%s"}\n' "${tag_names[$i]}" "${tag_values[$i]}"; done | jq -s -c '.')"

if [ "$s3_state" = absent ]; then
  sc_step "CREATE s3 bucket $curated"
  if [ "$region" = us-east-1 ]; then
    aws_call rw create-bucket "$cli_timeout" s3api create-bucket --bucket "$curated"
  else
    aws_call rw create-bucket "$cli_timeout" s3api create-bucket --bucket "$curated" --create-bucket-configuration "LocationConstraint=$region"
  fi
  rw_or_die "create-bucket $curated"
  created+=("s3-bucket:$curated")
  s3_state=created
  aws_call ro wait-bucket-exists 300 s3api wait bucket-exists --bucket "$curated" --expected-bucket-owner "$account"
  [ "$AWS_RC" = 0 ] || { printf '==> %s FAILED: bucket %s not visible: %s\n' "$SC_TAG" "$curated" "$(aws_err)" >&2; exit 1; }
  aws_call rw put-public-access-block "$cli_timeout" s3api put-public-access-block --bucket "$curated" --expected-bucket-owner "$account" \
    --public-access-block-configuration BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
  rw_or_die "put-public-access-block $curated"
  aws_call rw put-bucket-encryption "$cli_timeout" s3api put-bucket-encryption --bucket "$curated" --expected-bucket-owner "$account" \
    --server-side-encryption-configuration "$(json_file s3-encryption.json '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]}')"
  rw_or_die "put-bucket-encryption $curated"
  aws_call rw put-bucket-tagging "$cli_timeout" s3api put-bucket-tagging --bucket "$curated" --expected-bucket-owner "$account" \
    --tagging "$(json_file s3-tags.json "$tags_s3")"
  rw_or_die "put-bucket-tagging $curated"
fi

if [ "$vb_state" = absent ]; then
  sc_step "CREATE vector bucket $vbucket"
  aws_call rw create-vector-bucket "$cli_timeout" s3vectors create-vector-bucket --vector-bucket-name "$vbucket" \
    --encryption-configuration "$(json_file vector-bucket-encryption.json '{"sseType":"AES256"}')"
  rw_or_die "create-vector-bucket $vbucket"
  created+=("vector-bucket:$vbucket")
  vb_state=created
  aws_call ro get-vector-bucket-after "$cli_timeout" s3vectors get-vector-bucket --vector-bucket-name "$vbucket"
  [ "$AWS_RC" = 0 ] || { printf '==> %s FAILED: vector bucket %s not readable after create: %s\n' "$SC_TAG" "$vbucket" "$(aws_err)" >&2; exit 1; }
  a="$(jq -r '.vectorBucket.vectorBucketArn // empty' "$AWS_JSON")"
  if [ -n "$a" ]; then
    vb_arn="$a"
    for i in "${!index_names[@]}"; do idx_arn[i]="$vb_arn/index/${index_names[$i]}"; done
  fi
fi

meta_cfg="$(json_file index-metadata.json "$(jq -n -c --argjson k "$nf_json" '{nonFilterableMetadataKeys: $k}')")"
for i in "${!index_names[@]}"; do
  [ "${idx_state[$i]}" = absent ] || continue
  n="${index_names[$i]}"
  sc_step "CREATE index ${LOGICAL_INDEXES[$i]} -> $n"
  aws_call rw "create-index-$n" "$cli_timeout" s3vectors create-index --vector-bucket-name "$vbucket" --index-name "$n" \
    --data-type "$dtype" --dimension "$dim" --distance-metric "$metric" --metadata-configuration "$meta_cfg"
  rw_or_die "create-index $n"
  created+=("vector-index:$n")
  idx_state[i]=created
  aws_call ro "get-index-after-$n" "$cli_timeout" s3vectors get-index --vector-bucket-name "$vbucket" --index-name "$n"
  [ "$AWS_RC" = 0 ] || { printf '==> %s FAILED: index %s not readable after create: %s\n' "$SC_TAG" "$n" "$(aws_err)" >&2; exit 1; }
  reasons="$(index_mismatch "$AWS_JSON")" || reasons="get-index response not readable"
  [ -z "$reasons" ] || { printf '==> %s FAILED: created index %s does not match: %s\n' "$SC_TAG" "$n" "$reasons" >&2; exit 1; }
  a="$(jq -r '.index.indexArn // empty' "$AWS_JSON")"
  [ -z "$a" ] || idx_arn[i]="$a"
  sc_note "created and verified"
done

if [ "$tb_state" = absent ]; then
  sc_step "CREATE RunLedger table $table"
  dp_flag=--no-deletion-protection-enabled
  [ "$delprot" = false ] || dp_flag=--deletion-protection-enabled
  aws_call rw create-table "$cli_timeout" dynamodb create-table --table-name "$table" \
    --attribute-definitions AttributeName=runId,AttributeType=S AttributeName=eventKey,AttributeType=S \
    --key-schema AttributeName=runId,KeyType=HASH AttributeName=eventKey,KeyType=RANGE \
    --billing-mode PAY_PER_REQUEST "$dp_flag" --tags "$(json_file ddb-tags.json "$tags_ddb")"
  rw_or_die "create-table $table"
  created+=("dynamodb-table:$table")
  tb_state=created
  a="$(jq -r '.TableDescription.TableArn // empty' "$AWS_JSON")"
  [ -z "$a" ] || tb_arn="$a"
  aws_call ro wait-table-exists 600 dynamodb wait table-exists --table-name "$table"
  [ "$AWS_RC" = 0 ] || { printf '==> %s FAILED: table %s did not become ACTIVE: %s\n' "$SC_TAG" "$table" "$(aws_err)" >&2; exit 1; }
  if [ "$pitr" = true ]; then
    aws_call rw update-continuous-backups "$cli_timeout" dynamodb update-continuous-backups --table-name "$table" \
      --point-in-time-recovery-specification PointInTimeRecoveryEnabled=true
    rw_or_die "update-continuous-backups $table"
  fi
fi
write_inventory
sc_note "resources: created=${#created[@]} found=$found_count (${created[*]:-nothing created})"

# ------------------------------------------------------------------ ingest
sc_step "INGEST"
run_app ingest "$ingest_min" ingest --execute --run-dir "$run_dir"
ingest_rc="$APP_RC"
ingest_done="$APP_DONE"
jq '[.[] | select(has("indexes") and has("planId"))] | last // {}' "$evidence/ingest.json" > "$evidence/ingest-summary.json" || printf '{}\n' > "$evidence/ingest-summary.json"
jq '[.[] | select(.kind == "cost-estimate")] | last // {}' "$evidence/ingest.json" > "$evidence/ingest-cost.json" || printf '{}\n' > "$evidence/ingest-cost.json"
sc_note "ingest: $ingest_done"
i_status="$(field "$ingest_done" status)"
i_tokens="$(field "$ingest_done" inputTokens)"
[[ "$i_tokens" =~ ^[0-9]+$ ]] || i_tokens=0
retries="$(jq -r '(.retriesByOperation // {}) | [.[]] | add // 0' "$evidence/ingest-summary.json")"
vps="$(jq -r '.timings.vectorsPerSecond // 0' "$evidence/ingest-summary.json")"
wall_s="$(jq -r '((.timings.wallMillis // 0) / 1000 | floor)' "$evidence/ingest-summary.json")"
by_index="$(jq -r '[(.indexes // [])[] | "\(.index):\(.embedded + .unchanged + .resumed)"] | join(",")' "$evidence/ingest-summary.json")"
write_inventory

ingest_fields() {
  printf 'embedded=%s unchanged=%s resumed=%s rejected=%s duplicates=%s retries=%s inputTokens=%s putVectorsRequests=%s s3ObjectsCreated=%s ledgerItems=%s ledgerErrors=%s vectorsByIndex=%s vectorsPerSecond=%s ingestWallSeconds=%s' \
    "$(field "$ingest_done" embedded)" "$(field "$ingest_done" unchanged)" "$(field "$ingest_done" resumed)" \
    "$(field "$ingest_done" rejected)" "$(field "$ingest_done" duplicates)" "$retries" "$i_tokens" \
    "$(field "$ingest_done" putVectorsRequests)" "$(field "$ingest_done" s3ObjectsCreated)" \
    "$(field "$ingest_done" ledgerItems)" "$(field "$ingest_done" ledgerErrors)" "${by_index:-none}" "$vps" "$wall_s"
}
res_fields="created=${#created[@]} found=$found_count createdList=$(IFS=,; printf '%s' "${created[*]:-none}")"

case "$ingest_rc" in
  0) ;;
  3)
    sc_step "INGEST STOPPED by a bound (resumable): rerun the same command; checkpointed batches are kept"
    emit_done "status=STOPPED $res_fields $(ingest_fields) smoke=NOT_RUN cost=$(field "$ingest_done" cost) aws_mutations=$mutations evidence=$evidence"
    exit 3
    ;;
  124 | 137)
    sc_step "INGEST TIMED OUT after ${ingest_min}m (resumable): rerun the same command"
    emit_done "status=TIMED_OUT $res_fields $(ingest_fields) smoke=NOT_RUN cost=UNKNOWN aws_mutations=$mutations evidence=$evidence"
    exit 124
    ;;
  2)
    emit_done "status=INGEST_REFUSED $res_fields $(ingest_fields) smoke=NOT_RUN cost=$(field "$ingest_done" cost) aws_mutations=$mutations evidence=$evidence"
    exit 2
    ;;
  *)
    emit_done "status=INGEST_${i_status:-FAILED} rc=$ingest_rc $res_fields $(ingest_fields) smoke=NOT_RUN cost=$(field "$ingest_done" cost) aws_mutations=$mutations evidence=$evidence"
    exit 1
    ;;
esac

# ------------------------------------------------------------------ smoke
sc_step "SMOKE"
elapsed_min=$((($(date +%s) - start_epoch) / 60))
[ $((elapsed_min + smoke_min)) -le "$wall_min" ] || {
  sc_warn "not enough wall time left for the smoke (${elapsed_min}m used of ${wall_min}m); run it again with a rerun"
  emit_done "status=STOPPED reason=TIME_BUDGET $res_fields $(ingest_fields) smoke=NOT_RUN cost=$(field "$ingest_done" cost) aws_mutations=$mutations evidence=$evidence"
  exit 3
}
run_app smoke "$smoke_min" smoke --execute
smoke_rc="$APP_RC"
smoke_done="$APP_DONE"
jq '[.[] | select(.kind == "smoke-summary")] | last // {}' "$evidence/smoke.json" > "$evidence/smoke-summary.json" || printf '{}\n' > "$evidence/smoke-summary.json"
jq '[.[] | select(.kind == "smoke-case")]' "$evidence/smoke.json" > "$evidence/smoke-cases.json" || printf '[]\n' > "$evidence/smoke-cases.json"
sc_note "smoke: $smoke_done"
s_tokens="$(jq -r '.bedrock.inputTokens // 0 | floor' "$evidence/smoke-summary.json")"
[[ "$s_tokens" =~ ^[0-9]+$ ]] || s_tokens=0

# ------------------------------------------------------------------ totals
total_tokens=$((i_tokens + s_tokens))
c_ingest="$(field "$ingest_done" cost)"
c_smoke="$(field "$smoke_done" cost)"
if [[ "$c_ingest" == ESTIMATE:*:* && "$c_smoke" == ESTIMATE:*:* ]]; then
  cur="$(printf '%s' "$c_ingest" | cut -d: -f2)"
  cost="ESTIMATE:$(awk -v a="${c_ingest##*:}" -v b="${c_smoke##*:}" -v cur="$cur" 'BEGIN { printf "%s:%.6f", cur, a + b }')"
else
  cost=UNPRICED
fi
final=COMPLETE
rc=0
if [ "$smoke_rc" != 0 ]; then final=SMOKE_FAILED; rc=1; fi
if [ "$total_tokens" -gt "$max_tokens" ]; then
  final=TOKEN_BUDGET_EXCEEDED
  rc=1
  sc_warn "reported input tokens $total_tokens exceed MAX_INPUT_TOKENS=$max_tokens"
fi
idem=no
[ "${#created[@]}" = 0 ] && [ "$(field "$ingest_done" embedded)" = 0 ] && [ "$i_tokens" = 0 ] && idem=yes
sc_step "SUMMARY"
sc_note "inventory: $evidence/inventory.txt"
sed 's/^/    /' "$evidence/inventory.txt"
emit_done "status=$final $res_fields $(ingest_fields) smokeTokens=$s_tokens totalInputTokens=$total_tokens tokenBudget=$max_tokens smoke=$(field "$smoke_done" status) smokeCases=$(field "$smoke_done" cases) smokePassed=$(field "$smoke_done" passed) smokeFailed=$(field "$smoke_done" failed) p50Ms=$(field "$smoke_done" p50Ms) p95Ms=$(field "$smoke_done" p95Ms) ingestCost=${c_ingest:-UNKNOWN} smokeCost=${c_smoke:-UNKNOWN} cost=$cost rerunNoop=$idem aws_mutations=$mutations evidence=$evidence"
exit "$rc"
