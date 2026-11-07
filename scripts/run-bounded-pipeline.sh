#!/usr/bin/env bash
# run-bounded-pipeline.sh - bounded EMR smoke run of the Hadoop pipeline J01 to J09.
#
# Owner: infra-engineer (scripts/**). Executor: deploy-engineer only (docs/agents.md section 6,
# lifecycle stage L18), after the human approves the run configuration checksum.
#
# WHAT IT DOES
#   Submits scholarchain.hadoop.jobs.HadoopPipeline (scope full: J01, J02, J07, J08, J03, J04, J05,
#   J06, J09; or scope teams: J01, J07, J08) as EMR steps to an EXISTING, Terraform-managed EMR 7.x
#   cluster (infra/terraform/modules/emr-smoke), on a bounded local sample that it stages to S3
#   under content-addressed keys. It waits with a hard deadline, then collects the step records,
#   every counters and pipeline report of the run, and the step logs as evidence.
#
# WHAT IT NEVER DOES
#   Create, modify, or terminate a cluster, bucket, role, or any other resource (Terraform owns
#   them); run terraform; delete or overwrite S3 objects (staging skips an existing key of the same
#   size and refuses one of a different size; outputs go to new run-scoped paths); prompt.
#
# MODES
#   default (dry run)  Validates the configuration, builds the input manifest, computes the run ID,
#                      and prints every S3 key, step, -D property, bound, and AWS call it WOULD make.
#                      Makes no AWS call and writes nothing outside a temporary directory.
#   --execute          Requires --approved-config-sha256 equal to the sha256 of the --config file
#                      (the human-approved run configuration) and a clean Git tree.
#
# BOUNDS (configuration keys, each also checked against the ceilings below)
#   Cluster:  state WAITING, release label == EMR_RELEASE_LABEL (emr-7.x.y), no termination
#             protection, idle auto-termination set and <= EMR_EXPECTED_IDLE_TIMEOUT_SECONDS,
#             instances and managed-scaling maximum <= EMR_MAX_INSTANCES, instance types within
#             EMR_ALLOWED_INSTANCE_TYPES, no pending or running steps.
#   Runtime:  the pipeline step runs under 'timeout STEP_TIMEOUT_MINUTES' on the cluster; the client
#             cancels every unfinished step at MAX_WALL_MINUTES. The cluster's bootstrap halt
#             (max_lifetime_minutes in Terraform) is the backstop.
#   Cost:     EMR_CLUSTER_HOURLY_USD_ESTIMATE * (MAX_WALL_MINUTES + idle timeout) <= COST_BOUND_USD.
#   Input:    MAX_INPUT_BYTES total over the sample files.
#
# OUTPUT PATHS (idempotent; the pipeline reuses finished jobs of the same run ID)
#   <OUTPUT_S3_URI>/<job>/snapshot=<SNAPSHOT>/run_id=<run token>/
#   <OUTPUT_S3_URI>/pipeline/snapshot=<SNAPSHOT>/run_id=<run token>/_reports/pipeline.json
#   Evidence: <EVIDENCE_ROOT>/<run token>/attempt-<UTC time>/ (never reused)
#
# USAGE: bash scripts/run-bounded-pipeline.sh --config <file> [--execute --approved-config-sha256 <hex>]
#        [--run-id run:v1:<hex>] [--cluster-id j-...] [--evidence-root <dir>]
# Configuration: infra/runs/hadoop-smoke.example.conf documents every key.
# Step markers: '==> [run-bounded-pipeline] <STEP>' for grep.
# Exit codes: 0 pipeline step completed; 1 a step failed or was cancelled; 2 usage error or
# refusal; 124 the wall-clock bound was reached and unfinished steps were cancelled; 130 interrupted.
set -euo pipefail

SC_TAG='[run-bounded-pipeline]'
# shellcheck source=lib/pipeline-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/pipeline-common.sh"

# Absolute ceilings for a smoke run (Phase 4 decision 2: AWS spend under 25 USD). Configuration
# may only lower them. Raising one is a reviewed script change plus a human cost approval.
readonly CEIL_INSTANCES=4
readonly CEIL_STEP_MINUTES=150
readonly CEIL_WALL_MINUTES=180
readonly CEIL_IDLE_SECONDS=7200
readonly CEIL_COST_USD=25

readonly RUN_STAGE='hadoop.emr-smoke-pipeline'
readonly PIPELINE_CLASS='scholarchain.hadoop.jobs.HadoopPipeline'

usage() {
  sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
}

# ------------------------------------------------------------------ arguments
config=''
execute=0
approved_sha=''
run_id_arg=''
cluster_id_arg=''
evidence_root_arg=''
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) need_value "$@"; config="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --dry-run) execute=0; shift ;;
    --approved-config-sha256) need_value "$@"; approved_sha="$2"; shift 2 ;;
    --run-id) need_value "$@"; run_id_arg="$2"; shift 2 ;;
    --cluster-id) need_value "$@"; cluster_id_arg="$2"; shift 2 ;;
    --evidence-root) need_value "$@"; evidence_root_arg="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$config" ] || sc_die "--config <file> is required (see infra/runs/hadoop-smoke.example.conf)"
mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)

for tool in sha256sum awk sed git timeout; do
  command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"
done

# ------------------------------------------------------------------ configuration
sc_step "CONFIG mode=$mode file=$config"
sc_load_config "$config"
config_sha="$(sc_sha256 "$config")"
sc_note "config sha256: $config_sha"
sc_validate_shared_config
scope="$SC_SCOPE"

region="$(sc_cfg AWS_REGION)"
sc_match AWS_REGION "$region" '^[a-z]{2}(-[a-z]+)+-[0-9]$' "a Region code"
profile="$(sc_cfg_or AWS_PROFILE '')"
[ -z "$profile" ] || sc_match AWS_PROFILE "$profile" '^[A-Za-z0-9._-]+$' "a profile name"
account="$(sc_cfg EXPECTED_ACCOUNT_ID)"
sc_match EXPECTED_ACCOUNT_ID "$account" '^[0-9]{12}$' "a 12-digit account ID"

cluster_id="${cluster_id_arg:-$(sc_cfg_or EMR_CLUSTER_ID '')}"
cluster_name="$(sc_cfg_or EMR_CLUSTER_NAME '')"
[ -n "$cluster_id" ] || [ -n "$cluster_name" ] || sc_die "set EMR_CLUSTER_ID, EMR_CLUSTER_NAME, or --cluster-id"
[ -z "$cluster_id" ] || sc_match EMR_CLUSTER_ID "$cluster_id" '^j-[A-Z0-9]{8,20}$' "an EMR cluster ID (j-...)"
[ -z "$cluster_name" ] || sc_match EMR_CLUSTER_NAME "$cluster_name" '^[A-Za-z0-9._-]{1,64}$' "a cluster name"

release="$(sc_cfg EMR_RELEASE_LABEL)"
sc_match EMR_RELEASE_LABEL "$release" '^emr-7\.[0-9]+\.[0-9]+$' "an EMR 7.x release label (emr-7.x.y)"
max_instances="$(sc_cfg EMR_MAX_INSTANCES)"
sc_uint EMR_MAX_INSTANCES "$max_instances" 2 "$CEIL_INSTANCES"
allowed_types="$(sc_cfg EMR_ALLOWED_INSTANCE_TYPES)"
sc_match EMR_ALLOWED_INSTANCE_TYPES "$allowed_types" '^[a-z0-9]+\.[a-z0-9]+(,[a-z0-9]+\.[a-z0-9]+)*$' "a comma list of instance types"
idle_expected="$(sc_cfg EMR_EXPECTED_IDLE_TIMEOUT_SECONDS)"
sc_uint EMR_EXPECTED_IDLE_TIMEOUT_SECONDS "$idle_expected" 60 "$CEIL_IDLE_SECONDS"

step_minutes="$(sc_cfg STEP_TIMEOUT_MINUTES)"
sc_uint STEP_TIMEOUT_MINUTES "$step_minutes" 5 "$CEIL_STEP_MINUTES"
wall_minutes="$(sc_cfg MAX_WALL_MINUTES)"
sc_uint MAX_WALL_MINUTES "$wall_minutes" "$((step_minutes + 5))" "$CEIL_WALL_MINUTES"
poll_seconds="$(sc_cfg POLL_SECONDS)"
sc_uint POLL_SECONDS "$poll_seconds" 15 300
cli_timeout="$(sc_cfg AWS_CLI_TIMEOUT_SECONDS)"
sc_uint AWS_CLI_TIMEOUT_SECONDS "$cli_timeout" 10 600

hourly="$(sc_cfg EMR_CLUSTER_HOURLY_USD_ESTIMATE)"
sc_decimal EMR_CLUSTER_HOURLY_USD_ESTIMATE "$hourly" 100
cost_bound="$(sc_cfg COST_BOUND_USD)"
sc_decimal COST_BOUND_USD "$cost_bound" "$CEIL_COST_USD"
cost_estimate() { awk -v h="$hourly" -v m="$wall_minutes" -v s="$1" 'BEGIN { printf "%.2f", h * (m + s / 60) / 60 }'; }
estimate="$(cost_estimate "$idle_expected")"
awk -v e="$estimate" -v b="$cost_bound" 'BEGIN { exit !(e + 0 <= b + 0) }' ||
  sc_die "cost estimate $estimate USD exceeds COST_BOUND_USD=$cost_bound"

raw_uri="$(sc_cfg RAW_S3_URI)"
artifacts_uri="$(sc_cfg ARTIFACTS_S3_URI)"
output_uri="$(sc_cfg OUTPUT_S3_URI)"
for k in RAW_S3_URI ARTIFACTS_S3_URI OUTPUT_S3_URI; do
  sc_match "$k" "$(sc_cfg "$k")" "$SC_S3_URI_RE" "an s3://bucket/prefix URI without a trailing slash"
done

jar="$(sc_repo_path HADOOP_JAR "$(sc_cfg HADOOP_JAR)")"
conf_xml="$(sc_repo_path HADOOP_CONF_XML "$(sc_cfg HADOOP_CONF_XML)")"
input_root="$(sc_repo_path LOCAL_INPUT_ROOT "$(sc_cfg LOCAL_INPUT_ROOT)")"
[ -f "$conf_xml" ] || sc_die "HADOOP_CONF_XML not found: $conf_xml"

evidence_root="${evidence_root_arg:-$(sc_cfg EVIDENCE_ROOT)}"
case "$evidence_root" in /* | [A-Za-z]:/*) ;; *) sc_die "EVIDENCE_ROOT must be an absolute path, got '$evidence_root'" ;; esac
# Git Bash: compare C:/... and /c/... forms consistently.
if command -v cygpath >/dev/null 2>&1; then evidence_root="$(cygpath -u "$evidence_root")"; fi
if sc_is_inside_repo "$evidence_root" && [[ "$evidence_root/" != "$SC_REPO_ROOT/releases/"* ]]; then
  sc_die "EVIDENCE_ROOT must be outside the repository or under releases/, got '$evidence_root'"
fi

sc_note "scope:           $scope"
sc_note "sample:          $(sc_cfg SAMPLE_LABEL)"
sc_note "region:          $region  profile: ${profile:-<default credential chain>}  account: $account"
sc_note "cluster:         ${cluster_id:-<by name> $cluster_name}  release: $release"
sc_note "bounds:          instances<=$max_instances types=$allowed_types step<=${step_minutes}m wall<=${wall_minutes}m idle<=${idle_expected}s"
sc_note "cost estimate:   $estimate USD (bound $cost_bound USD; hourly estimate $hourly USD)"

# ------------------------------------------------------------------ git and artifacts
sc_step "GIT"
sc_git_state
code_version="$(sc_code_version)"
sc_note "HEAD: $SC_GIT_SHA dirty=$SC_GIT_DIRTY code-version=$code_version"
if [ "$SC_GIT_DIRTY" = 1 ]; then
  [ "$execute" = 0 ] || sc_die "the working tree is dirty; commit or stash before an EMR run"
  sc_warn "working tree is dirty; --execute would refuse"
fi

sc_step "ARTIFACTS"
jar_sha='<missing>'
if [ -f "$jar" ]; then
  jar_sha="$(sc_sha256 "$jar")"
else
  [ "$execute" = 0 ] || sc_die "HADOOP_JAR not found: $jar (build it with 'sbt hadoop/assembly')"
  sc_warn "HADOOP_JAR not found: $jar (build it with 'sbt hadoop/assembly')"
fi
conf_sha="$(sc_sha256 "$conf_xml")"
jar_name="$(basename "$jar")"
conf_name="$(basename "$conf_xml")"
jar_s3="$artifacts_uri/hadoop/git=${SC_GIT_SHA:0:12}/jar-sha256=$jar_sha/$jar_name"
conf_s3="$artifacts_uri/hadoop/conf-sha256=$conf_sha/$conf_name"
sc_note "jar:  $jar (sha256 $jar_sha)"
sc_note "      -> $jar_s3"
sc_note "conf: $conf_xml (sha256 $conf_sha)"
sc_note "      -> $conf_s3"

# ------------------------------------------------------------------ inputs
sc_step "INPUTS root=$input_root"
work="$(mktemp -d)"
cleanup_work() { rm -rf -- "$work"; }
trap cleanup_work EXIT
sc_collect_inputs "$scope" "$input_root" "$(sc_cfg MAX_INPUT_BYTES)"
sc_write_manifest "$work/input-manifest.txt"
input_digest="sha256:$(sc_sha256 "$work/input-manifest.txt")"
config_digest="sha256:$conf_sha"
input_s3() { printf '%s/%s/sha256=%s/%s' "$raw_uri" "${SC_IN_KIND[$1]}" "${SC_IN_SHA[$1]}" "$(basename "${SC_IN_REL[$1]}")"; }
for i in "${!SC_IN_KIND[@]}"; do
  sc_note "$(printf '%-16s %10s B  %s' "${SC_IN_KIND[$i]}" "${SC_IN_BYTES[$i]}" "${SC_IN_REL[$i]}")"
  sc_note "                 -> $(input_s3 "$i")"
done
sc_note "total: $SC_IN_TOTAL_BYTES bytes in ${#SC_IN_KIND[@]} files (bound $(sc_cfg MAX_INPUT_BYTES))"
sc_note "input digest:  $input_digest"
sc_note "config digest: $config_digest"

# ------------------------------------------------------------------ run ID
sc_step "RUN-ID"
nonce=''
if [ -n "$run_id_arg" ]; then
  sc_match --run-id "$run_id_arg" "$SC_RUN_ID_RE" "run:v1:<64 hex>"
  run_id="$run_id_arg"
  sc_note "resuming run $run_id (finished jobs are reused by HadoopPipeline)"
else
  nonce="$(sc_nonce)"
  if [ -f "$jar" ] && sc_compute_run_id "$jar" "$RUN_STAGE" "$code_version" "$input_digest" "$config_digest" "$nonce"; then
    run_id="$SC_RUN_ID"
    sc_note "fingerprint: $SC_RUN_FINGERPRINT"
  else
    [ "$execute" = 0 ] || sc_die "could not compute the run ID with RunIdTool from $jar (needs java and a current 'sbt hadoop/assembly')"
    sc_warn "RunIdTool unavailable (java missing or $jar predates RunIdTool); the dry run uses a placeholder run ID"
    run_id="run:v1:$(printf '0%.0s' {1..64})"
  fi
fi
token="$(sc_run_token "$run_id")"
sc_note "run ID: $run_id"
sc_note "token:  $token"
sc_note "stage:  $RUN_STAGE  nonce: ${nonce:-<resumed>}"

# ------------------------------------------------------------------ plan the steps
sc_step "PLAN"
remote_dir="/home/hadoop/scholarchain/$token"
remote_jar="$remote_dir/$jar_name"
remote_conf="$remote_dir/$conf_name"
sc_pipeline_defines "$scope" "$run_id" "$output_uri" input_s3
pipeline_args=(
  timeout --kill-after=60s "$((step_minutes * 60))s"
  hadoop jar "$remote_jar" "$PIPELINE_CLASS" -conf "$remote_conf" "${SC_DEFINES[@]}"
)

json_str() { local s="${1//\\/\\\\}"; s="${s//\"/\\\"}"; printf '"%s"' "$s"; }
json_args() {
  local first=1 a
  printf '['
  for a in "$@"; do
    [ "$first" = 1 ] || printf ','
    first=0
    json_str "$a"
  done
  printf ']'
}
step_json() { # name, args...
  local name="$1"
  shift
  printf '{"Name":%s,"ActionOnFailure":"CANCEL_AND_WAIT","HadoopJarStep":{"Jar":"command-runner.jar","Args":%s}}' \
    "$(json_str "$name")" "$(json_args "$@")"
}
short="${token:7:12}"
{
  printf '[\n'
  step_json "scholarchain $short 1/3 fetch-jar" aws s3 cp --only-show-errors "$jar_s3" "$remote_jar"
  printf ',\n'
  step_json "scholarchain $short 2/3 fetch-conf" aws s3 cp --only-show-errors "$conf_s3" "$remote_conf"
  printf ',\n'
  step_json "scholarchain $short 3/3 hadoop-pipeline-$scope" "${pipeline_args[@]}"
  printf '\n]\n'
} > "$work/steps.json"

sc_note "steps (command-runner.jar, ActionOnFailure=CANCEL_AND_WAIT):"
sc_note "  1/3 aws s3 cp $jar_s3 $remote_jar"
sc_note "  2/3 aws s3 cp $conf_s3 $remote_conf"
sc_note "  3/3 ${pipeline_args[*]:0:9}"
for ((i = 9; i < ${#pipeline_args[@]}; i += 2)); do
  sc_note "        ${pipeline_args[$i]} ${pipeline_args[$((i + 1))]}"
done
sc_note "outputs: $output_uri/<job>/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/"
sc_note "summary: $output_uri/pipeline/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/pipeline.json"
sc_note "evidence: $evidence_root/$token/attempt-<UTC time>/"

if [ "$execute" = 0 ]; then
  sc_step "DRY-RUN AWS calls that --execute would make, in order (none was made):"
  sc_note "sts get-caller-identity                       (read; must equal $account)"
  if [ -n "$cluster_id" ]; then
    sc_note "emr describe-cluster --cluster-id $cluster_id (read)"
  else
    sc_note "emr list-clusters --active, name=$cluster_name (read; exactly one match)"
  fi
  sc_note "emr describe-cluster, get-auto-termination-policy, list-instance-groups,"
  sc_note "    get-managed-scaling-policy, list-steps --step-states PENDING RUNNING (read; bounds)"
  sc_note "s3api head-object, then s3 cp only for missing keys: jar, conf, ${#SC_IN_KIND[@]} inputs (write)"
  sc_note "s3 ls pipeline summary (read; a completed run is not resubmitted)"
  sc_note "emr add-steps --steps file://steps.json (3 steps; write)"
  sc_note "emr describe-step every ${poll_seconds}s until terminal or ${wall_minutes} min (read)"
  sc_note "emr cancel-steps for unfinished steps at the deadline or on interrupt (write)"
  sc_note "s3 cp run reports and step logs into the evidence directory (read)"
  sc_step "DRY-RUN steps.json"
  sed 's/^/    /' "$work/steps.json"
  sc_step "DONE mode=dry-run aws_calls=0"
  exit 0
fi

# ================================================================== execute
[ -n "$approved_sha" ] || sc_die "--execute needs --approved-config-sha256 (the human-approved sha256 of $config)"
[ "$approved_sha" = "$config_sha" ] || sc_die "config sha256 $config_sha does not match --approved-config-sha256 $approved_sha"
command -v aws >/dev/null 2>&1 || sc_die "the AWS CLI is not installed"

export AWS_PAGER=''
profile_args=()
[ -z "$profile" ] || profile_args=(--profile "$profile")
# Every AWS call is bounded by a client-side timeout. Output is text with CR removed (Windows CLI).
awsc() {
  timeout "$cli_timeout" aws --region "$region" "${profile_args[@]}" \
    --cli-connect-timeout 15 --cli-read-timeout "$cli_timeout" "$@" | tr -d '\r'
}

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
evidence="$evidence_root/$token/attempt-$stamp"
[ ! -e "$evidence" ] || sc_die "evidence directory already exists: $evidence"
mkdir -p -- "$evidence/steps" "$evidence/reports" "$evidence/step-logs"
cp -- "$work/input-manifest.txt" "$work/steps.json" "$evidence/"
cp -- "$config" "$evidence/run-config.conf"
sc_step "EVIDENCE $evidence"

sc_step "AWS-IDENTITY"
actual_account="$(awsc sts get-caller-identity --query Account --output text)"
[ "$actual_account" = "$account" ] || sc_die "caller account $actual_account is not EXPECTED_ACCOUNT_ID $account"
sc_note "account $actual_account"

sc_step "CLUSTER-RESOLVE"
if [ -z "$cluster_id" ]; then
  ids="$(awsc emr list-clusters --active --query "Clusters[?Name=='$cluster_name'].Id" --output text)"
  read -r -a id_list <<< "$ids"
  [ "${#id_list[@]}" -eq 1 ] || sc_die "expected exactly one active cluster named $cluster_name, found ${#id_list[@]}: ${ids:-none}"
  cluster_id="${id_list[0]}"
  sc_match cluster-id "$cluster_id" '^j-[A-Z0-9]{8,20}$' "an EMR cluster ID"
fi
sc_note "cluster $cluster_id"

sc_step "CLUSTER-VERIFY"
read -r c_state c_release c_protected c_log_uri < <(awsc emr describe-cluster --cluster-id "$cluster_id" \
  --query 'Cluster.[Status.State,ReleaseLabel,TerminationProtected,LogUri]' --output text)
sc_note "state=$c_state release=$c_release terminationProtected=$c_protected logUri=$c_log_uri"
[ "$c_state" = WAITING ] || sc_die "cluster state is $c_state; only WAITING is accepted"
[ "$c_release" = "$release" ] || sc_die "cluster release $c_release is not EMR_RELEASE_LABEL $release"
[ "$c_protected" = False ] || sc_die "cluster has termination protection; the smoke cluster must not"
c_idle="$(awsc emr get-auto-termination-policy --cluster-id "$cluster_id" --query 'AutoTerminationPolicy.IdleTimeout' --output text)"
[[ "$c_idle" =~ ^[0-9]+$ ]] || sc_die "cluster has no idle auto-termination policy"
[ "$c_idle" -le "$idle_expected" ] || sc_die "cluster idle timeout ${c_idle}s exceeds EMR_EXPECTED_IDLE_TIMEOUT_SECONDS=$idle_expected"
instances=0
while read -r itype icount; do
  [ -n "${itype:-}" ] || continue
  [[ ",$allowed_types," == *",$itype,"* ]] || sc_die "instance type $itype is not in EMR_ALLOWED_INSTANCE_TYPES"
  instances=$((instances + icount))
done < <(awsc emr list-instance-groups --cluster-id "$cluster_id" \
  --query 'InstanceGroups[].[InstanceType,RequestedInstanceCount]' --output text)
[ "$instances" -ge 2 ] && [ "$instances" -le "$max_instances" ] || sc_die "cluster requests $instances instances; bound is 2..$max_instances"
c_max="$(awsc emr get-managed-scaling-policy --cluster-id "$cluster_id" \
  --query 'ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits' --output text)"
[[ "$c_max" =~ ^[0-9]+$ ]] || sc_die "cluster has no managed scaling policy (expected from Terraform)"
[ "$c_max" -le "$max_instances" ] || sc_die "managed scaling maximum $c_max exceeds EMR_MAX_INSTANCES=$max_instances"
busy="$(awsc emr list-steps --cluster-id "$cluster_id" --step-states PENDING RUNNING --query 'length(Steps)' --output text)"
[ "$busy" = 0 ] || sc_die "cluster has $busy pending or running steps"
estimate="$(cost_estimate "$c_idle")"
sc_note "instances=$instances scalingMax=$c_max idle=${c_idle}s busySteps=0 costEstimate=${estimate}USD"

sc_step "STAGE"
# stage <local file> <s3 uri>: uploads only when the key is missing. A key that exists with another
# size is refused: keys are content-addressed, so that means corruption or a collision.
stage() {
  local src="$1" dst="$2" bucket key size remote err
  bucket="${dst#s3://}"; key="${bucket#*/}"; bucket="${bucket%%/*}"
  size="$(sc_file_bytes "$src")"
  if remote="$(awsc s3api head-object --bucket "$bucket" --key "$key" --query ContentLength --output text 2>"$work/head.err")"; then
    [ "$remote" = "$size" ] || sc_die "$dst exists with $remote bytes, local file has $size"
    sc_note "present  $dst"
    return 0
  fi
  err="$(cat "$work/head.err")"
  [[ "$err" == *"Not Found"* || "$err" == *"404"* ]] || sc_die "head-object $dst failed: $err"
  awsc s3 cp --only-show-errors "$src" "$dst" >/dev/null
  sc_note "uploaded $dst"
}
stage "$jar" "$jar_s3"
stage "$conf_xml" "$conf_s3"
for i in "${!SC_IN_KIND[@]}"; do stage "${SC_IN_ABS[$i]}" "$(input_s3 "$i")"; done

summary_uri="$output_uri/pipeline/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/pipeline.json"
step_ids=()
timed_out=0
interrupted=0
if awsc s3 ls "$summary_uri" >/dev/null 2>&1; then
  sc_step "SUBMIT skipped: $summary_uri exists (run already complete)"
else
  sc_step "SUBMIT"
  ids="$(cd "$work" && awsc emr add-steps --cluster-id "$cluster_id" --steps file://steps.json --query 'StepIds' --output text)"
  read -r -a step_ids <<< "$ids"
  [ "${#step_ids[@]}" -eq 3 ] || sc_die "add-steps returned ${#step_ids[@]} step IDs: $ids"
  printf '%s\n' "${step_ids[@]}" > "$evidence/step-ids.txt"
  sc_note "steps ${step_ids[*]}"

  cancel_unfinished() {
    sc_step "CANCEL unfinished steps"
    awsc emr cancel-steps --cluster-id "$cluster_id" --step-ids "${step_ids[@]}" \
      --step-cancellation-option SEND_INTERRUPT --output text || sc_warn "cancel-steps failed; the on-cluster timeout and the cluster bounds still apply"
  }
  on_interrupt() { interrupted=1; trap - INT TERM; cancel_unfinished; }
  trap on_interrupt INT TERM

  sc_step "WAIT deadline=${wall_minutes}m poll=${poll_seconds}s"
  deadline=$(($(date +%s) + wall_minutes * 60))
  declare -A last_state=()
  poll_errors=0
  while [ "$interrupted" = 0 ]; do
    all_done=1
    for id in "${step_ids[@]}"; do
      # A failed poll must not end the script (set -e) before unfinished steps are cancelled.
      if s="$(awsc emr describe-step --cluster-id "$cluster_id" --step-id "$id" --query 'Step.Status.State' --output text)"; then
        poll_errors=0
      else
        s=POLL-ERROR
        poll_errors=$((poll_errors + 1))
      fi
      if [ "${last_state[$id]:-}" != "$s" ]; then sc_step "STEP $id $s"; last_state[$id]="$s"; fi
      case "$s" in COMPLETED | FAILED | CANCELLED | INTERRUPTED) ;; *) all_done=0 ;; esac
    done
    [ "$all_done" = 0 ] || break
    if [ "$poll_errors" -ge 5 ]; then sc_warn "5 consecutive poll errors"; timed_out=1; cancel_unfinished; break; fi
    if [ "$(date +%s)" -ge "$deadline" ]; then timed_out=1; cancel_unfinished; break; fi
    sleep "$poll_seconds"
  done
  trap - INT TERM
fi

sc_step "COLLECT"
for id in "${step_ids[@]}"; do
  awsc emr describe-step --cluster-id "$cluster_id" --step-id "$id" --output json > "$evidence/steps/$id.json" ||
    sc_warn "describe-step $id failed"
done
awsc s3 cp --only-show-errors --recursive "$output_uri/" "$evidence/reports/" \
  --exclude '*' --include "*/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/*" ||
  sc_warn "report copy failed"
log_base="${c_log_uri/#s3n:\/\//s3://}"
log_base="${log_base%/}"
for id in "${step_ids[@]}"; do
  awsc s3 cp --only-show-errors --recursive "$log_base/$cluster_id/steps/$id/" "$evidence/step-logs/$id/" ||
    sc_warn "step logs for $id not copied (EMR pushes step logs about every 5 minutes; fetch them later)"
done
report_count="$(find "$evidence/reports" -type f -name '*.json' | wc -l | tr -d ' ')"
sc_note "reports collected: $report_count"

final_state='SKIPPED-ALREADY-COMPLETE'
if [ "${#step_ids[@]}" -eq 3 ]; then
  final_state="$(awsc emr describe-step --cluster-id "$cluster_id" --step-id "${step_ids[2]}" --query 'Step.Status.State' --output text || echo UNKNOWN)"
fi
{
  printf 'schema=scholarchain-emr-smoke-run-v1\n'
  printf 'runId=%s\nrunToken=%s\nstage=%s\nnonce=%s\n' "$run_id" "$token" "$RUN_STAGE" "${nonce:-resumed}"
  printf 'snapshot=%s\nscope=%s\nsample=%s\n' "$(sc_cfg SNAPSHOT)" "$scope" "$(sc_cfg SAMPLE_LABEL)"
  printf 'gitSha=%s\ncodeVersion=%s\njarSha256=%s\nconfSha256=%s\nconfigFileSha256=%s\n' \
    "$SC_GIT_SHA" "$code_version" "$jar_sha" "$conf_sha" "$config_sha"
  printf 'inputDigest=%s\nconfigDigest=%s\ninputBytes=%s\n' "$input_digest" "$config_digest" "$SC_IN_TOTAL_BYTES"
  printf 'region=%s\naccount=%s\nclusterId=%s\nrelease=%s\ninstances=%s\n' "$region" "$account" "$cluster_id" "$c_release" "$instances"
  printf 'stepIds=%s\npipelineStepState=%s\ntimedOut=%s\ninterrupted=%s\ncostEstimateUsd=%s\n' \
    "${step_ids[*]:-}" "$final_state" "$timed_out" "$interrupted" "$estimate"
  printf 'outputRoot=%s\nsummary=%s\nreportsCollected=%s\n' "$output_uri" "$summary_uri" "$report_count"
} > "$evidence/run-summary.txt"
sc_step "SUMMARY"
sed 's/^/    /' "$evidence/run-summary.txt"

if [ "$interrupted" = 1 ]; then sc_step "DONE rc=130 (interrupted)"; exit 130; fi
if [ "$timed_out" = 1 ]; then sc_step "DONE rc=124 (wall-clock bound reached)"; exit 124; fi
case "$final_state" in
  COMPLETED | SKIPPED-ALREADY-COMPLETE) sc_step "DONE rc=0 state=$final_state"; exit 0 ;;
  *) sc_step "DONE rc=1 state=$final_state"; exit 1 ;;
esac
