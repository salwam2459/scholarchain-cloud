#!/usr/bin/env bash
# run-bounded-pipeline.sh - bounded EMR runs: the Hadoop pipeline J01 to J09 (Phase 4) or the Spark
# collaboration pipeline (Phase 6).
#
# Owner: infra-engineer (scripts/**). Executor: deploy-engineer only (docs/agents.md section 6,
# lifecycle stage L18), after the human approves the run configuration checksum.
#
# WHAT IT DOES
#   --pipeline hadoop (default): submits scholarchain.hadoop.jobs.HadoopPipeline (scope full: J01,
#   J02, J07, J08, J03, J04, J05, J06, J09; or scope teams: J01, J07, J08) as EMR steps.
#   --pipeline spark: submits scholarchain.spark.jobs.CollaborationPipeline (Spark jobs 1 to 11)
#   as one spark-submit step, on a J09 export and an entity-resolution decisions run.
#   Both run on an EXISTING, Terraform-managed EMR 7.x cluster, on bounded local inputs that the
#   script stages to S3 under content-addressed keys. It waits with a hard deadline, then collects
#   the step records, the run's reports, and the step logs as evidence.
#   --pipeline load (Phase 13): runs the loader tasks (LoaderMain dynamodb, serving-rows, neptune)
#   for a finished Spark run through the Terraform state machine scholarchain-<env>-serving-load;
#   documented in scripts/lib/serving-load.sh, configuration infra/runs/serving-load.example.conf.
#   A Spark run's evidence directory gets serving-load.input.json and the values for that
#   configuration (SPARK_RUN_DIR, RUN_ID, SNAPSHOT).
#
# WHAT IT NEVER DOES
#   Create, modify, or terminate a cluster, bucket, role, or any other resource (Terraform owns
#   them); run terraform; delete or overwrite S3 objects (staging skips an existing key of the same
#   size and refuses one of a different size; outputs go to new run-scoped paths); prompt.
#
# MODES
#   default (dry run)  Validates the configuration, builds the input manifest, computes the run ID
#                      (Hadoop) or the nonce the job derives it from (Spark), and prints every S3
#                      key, step, argument, bound, and AWS call it WOULD make.
#                      Makes no AWS call and writes nothing outside a temporary directory.
#                      It also prints 'resolved sha256: <hex>' and its canonical list: every value
#                      the file checksum does not pin (env: references except AWS_PROFILE, and
#                      --evidence-root, --cluster-id, and --run-id when given, as EVIDENCE_ROOT,
#                      EMR_CLUSTER_ID, and RUN_ID), see "CANONICAL FORM" in lib/pipeline-common.sh.
#                      So a different cluster ID or run ID at --execute refuses like a changed
#                      environment value. Argument values must be plain [A-Za-z0-9._:/=+,@%~-]
#                      text of the documented form (no whitespace or newline).
#   --execute          Requires --approved-config-sha256 equal to the sha256 of the --config file
#                      (the human-approved run configuration), --approved-resolved-sha256 equal to
#                      the resolved sha256 of this run (the human-approved dry-run digest; the
#                      digest of the empty list when nothing is resolved, still required), and a
#                      clean Git tree. A missing or different value refuses before any AWS call.
#                      (--pipeline load keeps its own gate in lib/serving-load.sh.)
#
# BOUNDS (configuration keys, each also checked against the ceilings below)
#   Cluster:  state WAITING, release label == EMR_RELEASE_LABEL (emr-7.x.y), no termination
#             protection, idle auto-termination set and <= EMR_EXPECTED_IDLE_TIMEOUT_SECONDS,
#             requested instances (primary included) <= EMR_MAX_INSTANCES and managed-scaling
#             maximum + 1 (the primary, which managed scaling does not count) <= EMR_MAX_INSTANCES
#             (WO-15-EB-3 R1; EMR_MAX_INSTANCES <= CEIL_INSTANCES, both total instances), instance types within
#             EMR_ALLOWED_INSTANCE_TYPES, no pending or running steps. Instance groups are read from
#             'emr describe-cluster' (Cluster.InstanceGroups); an instance-fleet cluster refuses.
#             A failed AWS CLI read refuses with the CLI's (masked) error, never parsed as 0.
#   Runtime:  the pipeline step runs under 'timeout STEP_TIMEOUT_MINUTES' on the cluster, and the two
#             fetch steps (jar and configuration) under 'timeout AWS_CLI_TIMEOUT_SECONDS'; the client
#             cancels every unfinished step at MAX_WALL_MINUTES. The cluster's bootstrap halt
#             (max_lifetime_minutes in Terraform) is the backstop.
#   Cost:     EMR_CLUSTER_HOURLY_USD_ESTIMATE * (MAX_WALL_MINUTES + idle timeout) <= COST_BOUND_USD.
#   Input:    MAX_INPUT_BYTES total over the staged files.
#   Capacity: (WO-15-EB-3, only with CAPACITY_TIMELINE=1; off otherwise, so other configurations,
#             their checksums, and resolved digests are unchanged) read-only EMR reads into
#             <attempt>/capacity/: the managed scaling policy and an instance-group snapshot before
#             add-steps, an instance-group snapshot every CAPACITY_SNAPSHOT_SECONDS while the steps
#             run (at most CAPACITY_MAX_SNAPSHOTS in all), every page of emr list-instances at the
#             steps' end and after a CAPACITY_POST_RUN_MINUTES window that ends before the idle
#             auto-termination. See "EMR capacity timeline" in lib/pipeline-common.sh.
#   Spark:    driver memory, executor memory and cores, and the dynamic-allocation maximum come from
#             SPARK_* keys; the driver runs in client mode on the primary node, so the step timeout
#             and a step cancel stop the whole application; one YARN attempt; checkpoints go to a
#             run-scoped HDFS directory (gone with the ephemeral cluster) and the job file must set
#             checkpoint-interval = 1.
#
# OUTPUT PATHS (never overwritten)
#   hadoop: <OUTPUT_S3_URI>/<job>/snapshot=<SNAPSHOT>/run_id=<run token>/ (the pipeline reuses
#           finished jobs of the same run ID) and
#           <OUTPUT_S3_URI>/pipeline/snapshot=<SNAPSHOT>/run_id=<run token>/_reports/pipeline.json
#   spark:  <OUTPUT_S3_URI>/spark-collaboration/snapshot=<SNAPSHOT>/run_id=<run token>/ with the run
#           ID computed by the job from a fresh nonce (the job refuses an existing directory)
#   Evidence: <evidence root>/<run token or spark-<nonce>>/attempt-<UTC time>/ (never reused).
#             The evidence root is --evidence-root when given (then the configuration's
#             EVIDENCE_ROOT is ignored, and an env: reference there is not read, so its variable
#             need not be set), otherwise EVIDENCE_ROOT. Absolute, no '..', outside the repository
#             or under releases/. The root used is recorded in run-config.env.txt.
#
# USAGE: bash scripts/run-bounded-pipeline.sh --config <file> [--pipeline hadoop|spark|load]
#        [--execute --approved-config-sha256 <hex> --approved-resolved-sha256 <hex>]
#        [--run-id run:v1:<hex> (hadoop only)] [--cluster-id j-...] [--evidence-root <dir>]
# Configuration: infra/runs/hadoop-smoke.example.conf and infra/runs/spark-collaboration.example.conf
# document every key. A value may be 'env:NAME' or 'env:NAME/suffix' (NAME is SCHOLARCHAIN_* or
# AWS_PROFILE; only the AWS_PROFILE key may reference AWS_PROFILE; see SC_ENV_REF_RE in
# lib/pipeline-common.sh): the file checksum then covers the reference and the suffix, the
# resolved values and the --evidence-root, --cluster-id, and --run-id values are pinned by
# --approved-resolved-sha256, and the
# evidence gets run-config.env.txt (every resolved value, the profile by name only) and
# run-config.resolved.txt (the canonical list; its sha256 is the resolved digest). AWS CLI error
# output is shown with an environment-sourced profile name masked.
# Step markers: '==> [run-bounded-pipeline] <STEP>' for grep.
# Exit codes: 0 pipeline step completed; 1 a step failed or was cancelled; 2 usage error or
# refusal, or (CAPACITY_TIMELINE=1) the pipeline completed but a capacity read failed after
# submission (recorded in capacity/errors.txt); 124 the wall-clock bound was reached and unfinished
# steps were cancelled; 130 interrupted.
set -euo pipefail

SC_TAG='[run-bounded-pipeline]'
# shellcheck source=lib/pipeline-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/pipeline-common.sh"

# Absolute ceilings for a smoke run (Phase 4 decision 2: AWS spend under 25 USD). Configuration
# may only lower them. Raising one is a reviewed script change plus a human cost approval.
# CEIL_INSTANCES counts every instance, primary included (EMR_MAX_INSTANCES <= it), so a cluster
# whose MaximumCapacityUnits (core and task units) is above 3 is refused (Terraform's
# max_capacity_units allows 4; the course uses 3).
readonly CEIL_INSTANCES=4
readonly CEIL_STEP_MINUTES=150
readonly CEIL_WALL_MINUTES=180
readonly CEIL_IDLE_SECONDS=7200
readonly CEIL_COST_USD=25
# Spark ceilings, sized to at most 4 m5.xlarge-class nodes (4 vCPU, 16 GiB each).
readonly CEIL_SPARK_DRIVER_MIB=8192
readonly CEIL_SPARK_EXECUTOR_MIB=12288
readonly CEIL_SPARK_EXECUTOR_CORES=4
readonly CEIL_SPARK_MAX_EXECUTORS=16
readonly CEIL_SPARK_INPUT_FILES=2000

readonly RUN_STAGE='hadoop.emr-smoke-pipeline'
readonly PIPELINE_CLASS='scholarchain.hadoop.jobs.HadoopPipeline'
readonly SPARK_STAGE='spark.collaboration-pipeline'
readonly SPARK_CLASS='scholarchain.spark.jobs.CollaborationPipeline'
readonly SPARK_OUTPUT_DIR='spark-collaboration'

usage() {
  sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'
}

# ------------------------------------------------------------------ arguments
config=''
pipeline='hadoop'
execute=0
approved_sha=''
approved_resolved_sha=''
run_id_arg=''
cluster_id_arg=''
evidence_root_arg=''
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) need_value "$@"; config="$2"; shift 2 ;;
    --pipeline) need_value "$@"; pipeline="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --dry-run) execute=0; shift ;;
    --approved-config-sha256) need_value "$@"; approved_sha="$2"; shift 2 ;;
    --approved-resolved-sha256) need_value "$@"; approved_resolved_sha="$2"; shift 2 ;;
    --run-id) need_value "$@"; run_id_arg="$2"; shift 2 ;;
    --cluster-id) need_value "$@"; cluster_id_arg="$2"; shift 2 ;;
    --evidence-root) need_value "$@"; evidence_root_arg="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
case "$pipeline" in hadoop | spark | load) ;; *) sc_die "--pipeline must be 'hadoop', 'spark', or 'load', got '$pipeline'" ;; esac
[ -n "$config" ] || sc_die "--config <file> is required (see infra/runs/hadoop-smoke.example.conf, spark-collaboration.example.conf, or serving-load.example.conf)"
[ "$pipeline" = hadoop ] || [ -z "$run_id_arg" ] ||
  sc_die "--run-id applies to --pipeline hadoop only; a Spark run always uses a fresh nonce and the job never overwrites (load: RUN_ID in the configuration)"
mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)

# Phase 13: the load mode has its own configuration keys and AWS calls (no EMR cluster), so it is
# dispatched before the EMR configuration below; every Hadoop and Spark behaviour is unchanged.
if [ "$pipeline" = load ]; then
  [ -z "$cluster_id_arg" ] || sc_die "--cluster-id does not apply to --pipeline load"
  for tool in sha256sum jq git timeout; do command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"; done
  # shellcheck source=lib/serving-load.sh
  . "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/serving-load.sh"
  sl_main "$config" "$execute" "$approved_sha" "$evidence_root_arg"
  exit 2 # sl_main always exits itself; reaching this line is an internal error
fi

for tool in sha256sum awk sed git timeout; do
  command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"
done
if [ "$pipeline" = spark ]; then
  for tool in find sort; do command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"; done
fi

# ------------------------------------------------------------------ configuration
# --evidence-root takes precedence over EVIDENCE_ROOT and --cluster-id over EMR_CLUSTER_ID: the
# configuration's reference is then not read (its variable need not be set). Every argument value
# that the file checksum does not pin (--evidence-root, --cluster-id, --run-id) joins the resolved
# digest (human decision, WO-15-EA-I-R2) and is validated by sc_cfg_arg before it is recorded.
# SC_CFG_DEFER_ENV is reset first, so an inherited value can never defer a key.
# shellcheck disable=SC2034 # read by sc_load_config (lib/pipeline-common.sh)
SC_CFG_DEFER_ENV=''
if [ -n "$evidence_root_arg" ]; then
  sc_cfg_arg --evidence-root EVIDENCE_ROOT "$evidence_root_arg" '^(/|[A-Za-z]:/)' "an absolute path"
fi
if [ -n "$cluster_id_arg" ]; then
  sc_cfg_arg --cluster-id EMR_CLUSTER_ID "$cluster_id_arg" '^j-[A-Z0-9]{8,20}$' "an EMR cluster ID (j-...)"
fi
if [ -n "$run_id_arg" ]; then
  sc_cfg_arg --run-id RUN_ID "$run_id_arg" "$SC_RUN_ID_RE" "run:v1:<64 hex>"
fi
if [ "$pipeline" = hadoop ]; then
  sc_step "CONFIG mode=$mode file=$config"
  sc_load_config "$config"
else
  sc_step "CONFIG pipeline=spark mode=$mode file=$config"
  sc_load_config "$config" SC_SPARK_RUN_KEYS
fi
config_sha="$(sc_sha256 "$config")"
sc_note "config sha256: $config_sha"
# Phase 15: values given as env:NAME[/suffix] (names only here; the evidence gets run-config.env.txt).
sc_cfg_env_note
if [ "$pipeline" = hadoop ]; then
  sc_validate_shared_config
  scope="$SC_SCOPE"
else
  snapshot="$(sc_cfg SNAPSHOT)"
  sc_match SNAPSHOT "$snapshot" "$SC_SNAPSHOT_RE" "a snapshot label [A-Za-z0-9][A-Za-z0-9._-]*"
  sc_match SAMPLE_LABEL "$(sc_cfg SAMPLE_LABEL)" '^[A-Za-z0-9][A-Za-z0-9._=+,-]*$' "a sample label"
  sc_uint MAX_INPUT_BYTES "$(sc_cfg MAX_INPUT_BYTES)" 1 2147483648
fi

region="$(sc_cfg AWS_REGION)"
sc_match AWS_REGION "$region" '^[a-z]{2}(-[a-z]+)+-[0-9]$' "a Region code"
profile="$(sc_cfg_or AWS_PROFILE '')"
# The profile value is never printed (a literal one is in the file, an env: one is not): the
# refusal names its source only, and AWS CLI stderr is masked (awsc).
profile_src="${SC_CFG_ENV[AWS_PROFILE]:+environment variable ${SC_CFG_ENV[AWS_PROFILE]}}"
[[ -z "$profile" || "$profile" =~ ^[A-Za-z0-9._-]+$ ]] ||
  sc_die "AWS_PROFILE (from ${profile_src:-the configuration file}) must be a profile name [A-Za-z0-9._-]+"
profile_mask=''
profile_mask_name=''
if [ -n "${SC_CFG_ENV[AWS_PROFILE]:-}" ]; then
  profile_mask="$profile"
  profile_mask_name="${SC_CFG_ENV[AWS_PROFILE]}"
fi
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
# WO-15-EB-3: the optional EMR capacity timeline (CAPACITY_* keys; off unless CAPACITY_TIMELINE=1,
# then SC_CAP_ON=1). See "EMR capacity timeline" in lib/pipeline-common.sh.
sc_capacity_config "$wall_minutes" "$idle_expected" "$cli_timeout"

raw_uri="$(sc_cfg RAW_S3_URI)"
artifacts_uri="$(sc_cfg ARTIFACTS_S3_URI)"
output_uri="$(sc_cfg OUTPUT_S3_URI)"
for k in RAW_S3_URI ARTIFACTS_S3_URI OUTPUT_S3_URI; do
  sc_match "$k" "$(sc_cfg "$k")" "$SC_S3_URI_RE" "an s3://bucket/prefix URI without a trailing slash"
done

if [ "$pipeline" = hadoop ]; then
  jar="$(sc_repo_path HADOOP_JAR "$(sc_cfg HADOOP_JAR)")"
  conf_xml="$(sc_repo_path HADOOP_CONF_XML "$(sc_cfg HADOOP_CONF_XML)")"
  input_root="$(sc_repo_path LOCAL_INPUT_ROOT "$(sc_cfg LOCAL_INPUT_ROOT)")"
  [ -f "$conf_xml" ] || sc_die "HADOOP_CONF_XML not found: $conf_xml"
else
  jar="$(sc_repo_path SPARK_JAR "$(sc_cfg SPARK_JAR)")"
  # The job file is part of the approved code state: repository-relative, so the clean-tree check covers it.
  job_conf="$(sc_repo_path SPARK_JOB_CONFIG "$(sc_cfg SPARK_JOB_CONFIG)")"
  [ -f "$job_conf" ] || sc_die "SPARK_JOB_CONFIG not found: $job_conf"
  export_root="$(sc_local_path SPARK_LOCAL_HADOOP_EXPORT "$(sc_cfg SPARK_LOCAL_HADOOP_EXPORT)")"
  er_root="$(sc_local_path SPARK_LOCAL_ER_DECISIONS "$(sc_cfg SPARK_LOCAL_ER_DECISIONS)")"
  bench_file="$(sc_local_path SPARK_PATH_BENCHMARKS "$(sc_cfg SPARK_PATH_BENCHMARKS)")"
  mem_mib() { case "$1" in *g) printf '%s' "$((${1%g} * 1024))" ;; *m) printf '%s' "${1%m}" ;; esac; }
  drv_mem="$(sc_cfg SPARK_DRIVER_MEMORY)"
  sc_match SPARK_DRIVER_MEMORY "$drv_mem" '^[1-9][0-9]*[mg]$' "a JVM memory size such as 2g"
  sc_uint SPARK_DRIVER_MEMORY-MiB "$(mem_mib "$drv_mem")" 512 "$CEIL_SPARK_DRIVER_MIB"
  exe_mem="$(sc_cfg SPARK_EXECUTOR_MEMORY)"
  sc_match SPARK_EXECUTOR_MEMORY "$exe_mem" '^[1-9][0-9]*[mg]$' "a JVM memory size such as 4g"
  sc_uint SPARK_EXECUTOR_MEMORY-MiB "$(mem_mib "$exe_mem")" 512 "$CEIL_SPARK_EXECUTOR_MIB"
  exe_cores="$(sc_cfg SPARK_EXECUTOR_CORES)"
  sc_uint SPARK_EXECUTOR_CORES "$exe_cores" 1 "$CEIL_SPARK_EXECUTOR_CORES"
  max_exec="$(sc_cfg SPARK_MAX_EXECUTORS)"
  sc_uint SPARK_MAX_EXECUTORS "$max_exec" 1 "$CEIL_SPARK_MAX_EXECUTORS"
  checkpoint_uri="$(sc_cfg SPARK_CHECKPOINT_URI)"
  sc_match SPARK_CHECKPOINT_URI "$checkpoint_uri" '^hdfs:///[A-Za-z0-9._=+-]+(/[A-Za-z0-9._=+-]+)*$' \
    "an hdfs:///path without a trailing slash (cluster-local, removed with the cluster)"
  [[ "$checkpoint_uri/" != */../* ]] || sc_die "SPARK_CHECKPOINT_URI must not contain '..'"
fi

# Precedence: --evidence-root, else EVIDENCE_ROOT (literal or env:). Validation (absolute, no '..',
# outside the repository or under releases/; Git Bash /c/... form) is sc_evidence_root.
if [ -n "$evidence_root_arg" ]; then
  evidence_root="$(sc_evidence_root "$evidence_root_arg")" || exit 2
  evidence_root_src='--evidence-root'
else
  evidence_root="$(sc_evidence_root "$(sc_cfg EVIDENCE_ROOT)")" || exit 2
  evidence_root_src="EVIDENCE_ROOT${SC_CFG_ENV[EVIDENCE_ROOT]:+ (environment variable ${SC_CFG_ENV[EVIDENCE_ROOT]})}"
fi

# Resolved-values digest: what --approved-resolved-sha256 must equal (CANONICAL FORM in
# lib/pipeline-common.sh). The profile is not in the list and is never printed.
resolved_sha="$(sc_resolved_sha256)"
resolved_list="$(sc_resolved_lines)"
sc_step "RESOLVED sha256=$resolved_sha"
sc_note "canonical list (scholarchain-resolved-config-v1; KEY=value, byte order, AWS_PROFILE excluded):"
if [ -n "$resolved_list" ]; then
  printf '%s\n' "$resolved_list" | sed 's/^/      /'
else
  sc_note "  <empty list: nothing resolved from the environment or arguments; digest of zero bytes>"
fi
sc_note "evidence root:   $evidence_root (from $evidence_root_src)"

if [ "$pipeline" = hadoop ]; then
  sc_note "scope:           $scope"
else
  sc_note "pipeline:        spark-collaboration ($SPARK_CLASS)"
  sc_note "snapshot:        $snapshot"
fi
sc_note "sample:          $(sc_cfg SAMPLE_LABEL)"
profile_shown="${profile:-<default credential chain>}"
[ -z "${SC_CFG_ENV[AWS_PROFILE]:-}" ] || profile_shown="<value of ${SC_CFG_ENV[AWS_PROFILE]}>"
sc_note "region:          $region  profile: $profile_shown  account: $account"
sc_note "cluster:         ${cluster_id:-<by name> $cluster_name}  release: $release"
sc_note "bounds:          instances<=$max_instances types=$allowed_types step<=${step_minutes}m wall<=${wall_minutes}m idle<=${idle_expected}s"
if [ "$pipeline" = spark ]; then
  sc_note "spark bounds:    driver=$drv_mem (client mode) executor=${exe_mem}x${exe_cores}cores maxExecutors=$max_exec yarnAttempts=1"
fi
sc_note "cost estimate:   $estimate USD (bound $cost_bound USD; hourly estimate $hourly USD)"
if [ "$SC_CAP_ON" = 1 ]; then
  sc_note "capacity:        snapshot every ${SC_CAP_INTERVAL}s (at most $SC_CAP_MAX), post-run window ${SC_CAP_POST_S}s, evidence <attempt>/capacity/"
fi

# ------------------------------------------------------------------ git and artifacts
sc_step "GIT"
sc_git_state
code_version="$(sc_code_version)"
sc_note "HEAD: $SC_GIT_SHA dirty=$SC_GIT_DIRTY code-version=$code_version"
if [ "$SC_GIT_DIRTY" = 1 ]; then
  [ "$execute" = 0 ] || sc_die "the working tree is dirty; commit or stash before an EMR run"
  sc_warn "working tree is dirty; --execute would refuse"
fi

work="$(mktemp -d)"
cleanup_work() { rm -rf -- "$work"; }
trap cleanup_work EXIT

json_str() { sc_json_str "$1"; }
# capacity_dry_run_notes before|during|after: the capacity-timeline reads in the dry-run call list
# (nothing when CAPACITY_TIMELINE is off, so that output is unchanged).
capacity_dry_run_notes() {
  [ "$SC_CAP_ON" = 1 ] || return 0
  case "$1" in
    before) sc_note "emr get-managed-scaling-policy, describe-cluster instance groups -> capacity/ (read; CAPACITY_TIMELINE=1)" ;;
    during) sc_note "emr describe-cluster instance groups every ${SC_CAP_INTERVAL}s, at most $SC_CAP_MAX snapshots in all (read)" ;;
    after)
      sc_note "emr describe-cluster instance groups and every page of emr list-instances at the steps' end (read)"
      sc_note "emr describe-cluster instance groups every ${SC_CAP_INTERVAL}s for ${SC_CAP_POST_S}s, then every page of emr list-instances (read)"
      ;;
  esac
}
# steps.json is built by sc_emr_steps_json (lib/pipeline-common.sh): the flattened step objects
# that 'aws emr add-steps --steps' accepts (Type CUSTOM_JAR, Name, ActionOnFailure, Jar, Args),
# never the API's nested HadoopJarStep shape, which the AWS CLI rejects (WO-15-EA-R5).

# Files the execute phase stages, in order: local path and S3 URI.
stage_src=()
stage_dst=()

if [ "$pipeline" = hadoop ]; then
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

  # ---------------------------------------------------------------- inputs
  sc_step "INPUTS root=$input_root"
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

  # ---------------------------------------------------------------- run ID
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

  # ---------------------------------------------------------------- plan the steps
  sc_step "PLAN"
  remote_dir="/home/hadoop/scholarchain/$token"
  remote_jar="$remote_dir/$jar_name"
  remote_conf="$remote_dir/$conf_name"
  sc_pipeline_defines "$scope" "$run_id" "$output_uri" input_s3
  pipeline_args=(
    timeout --kill-after=60s "$((step_minutes * 60))s"
    hadoop jar "$remote_jar" "$PIPELINE_CLASS" -conf "$remote_conf" "${SC_DEFINES[@]}"
  )
  short="${token:7:12}"
  sc_emr_steps_json "$jar_s3" "$remote_jar" "$conf_s3" "$remote_conf" \
    "$cli_timeout" "scholarchain $short 1/3 fetch-jar" "scholarchain $short 2/3 fetch-conf" \
    "scholarchain $short 3/3 hadoop-pipeline-$scope" "${pipeline_args[@]}" > "$work/steps.json"

  sc_note "steps (command-runner.jar, ActionOnFailure=CANCEL_AND_WAIT):"
  sc_note "  1/3 timeout --kill-after=10s ${cli_timeout}s aws s3 cp $jar_s3 $remote_jar"
  sc_note "  2/3 timeout --kill-after=10s ${cli_timeout}s aws s3 cp $conf_s3 $remote_conf"
  sc_note "  3/3 ${pipeline_args[*]:0:9}"
  for ((i = 9; i < ${#pipeline_args[@]}; i += 2)); do
    sc_note "        ${pipeline_args[$i]} ${pipeline_args[$((i + 1))]}"
  done
  sc_note "outputs: $output_uri/<job>/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/"
  sc_note "summary: $output_uri/pipeline/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/pipeline.json"
  sc_note "evidence: $evidence_root/$token/attempt-<UTC time>/"

  stage_src=("$jar" "$conf_xml")
  stage_dst=("$jar_s3" "$conf_s3")
  for i in "${!SC_IN_KIND[@]}"; do stage_src+=("${SC_IN_ABS[$i]}"); stage_dst+=("$(input_s3 "$i")"); done

  if [ "$execute" = 0 ]; then
    sc_step "DRY-RUN AWS calls that --execute would make, in order (none was made):"
    sc_note "sts get-caller-identity                       (read; must equal $account)"
    if [ -n "$cluster_id" ]; then
      sc_note "emr describe-cluster --cluster-id $cluster_id (read)"
    else
      sc_note "emr list-clusters --active, name=$cluster_name (read; exactly one match)"
    fi
    sc_note "emr describe-cluster (state), get-auto-termination-policy, describe-cluster (instance groups),"
    sc_note "    get-managed-scaling-policy, list-steps --step-states PENDING RUNNING (read; bounds)"
    sc_note "s3api head-object, then s3 cp only for missing keys: jar, conf, ${#SC_IN_KIND[@]} inputs (write)"
    sc_note "s3 ls pipeline summary (read; a completed run is not resubmitted)"
    capacity_dry_run_notes before
    sc_note "emr add-steps --steps file://steps.json (3 steps; write)"
    sc_note "emr describe-step every ${poll_seconds}s until terminal or ${wall_minutes} min (read)"
    capacity_dry_run_notes during
    sc_note "emr cancel-steps for unfinished steps at the deadline or on interrupt (write)"
    sc_note "s3 cp run reports and step logs into the evidence directory (read)"
    capacity_dry_run_notes after
    sc_step "DRY-RUN steps.json"
    sed 's/^/    /' "$work/steps.json"
    sc_note "to execute (after the human approves both values): --execute --approved-config-sha256 $config_sha --approved-resolved-sha256 $resolved_sha"
    sc_step "DONE mode=dry-run aws_calls=0"
    exit 0
  fi
else
  # ================================================================ Spark collaboration pipeline
  sc_step "ARTIFACTS"
  jar_sha='<missing>'
  if [ -f "$jar" ]; then
    jar_sha="$(sc_sha256 "$jar")"
  else
    [ "$execute" = 0 ] || sc_die "SPARK_JAR not found: $jar (build it with 'sbt sparkAnalytics/assembly')"
    sc_warn "SPARK_JAR not found: $jar (build it with 'sbt sparkAnalytics/assembly')"
  fi
  conf_sha="$(sc_sha256 "$job_conf")"
  jar_name="$(basename "$jar")"
  conf_name="$(basename "$job_conf")"
  jar_s3="$artifacts_uri/spark/git=${SC_GIT_SHA:0:12}/jar-sha256=$jar_sha/$jar_name"
  conf_s3="$artifacts_uri/spark/conf-sha256=$conf_sha/$conf_name"
  sc_note "jar:        $jar (sha256 $jar_sha)"
  sc_note "            -> $jar_s3"
  sc_note "job config: $job_conf (sha256 $conf_sha)"
  sc_note "            -> $conf_s3"

  sc_step "JOB-CONFIG $job_conf"
  sc_check_spark_job_config "$job_conf" "$execute"

  # ---------------------------------------------------------------- inputs
  sc_step "INPUTS"
  sc_note "hadoop export:   $export_root"
  sc_collect_tree hadoop-export "$export_root" "$execute" "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}"
  sc_note "er decisions:    $er_root"
  sc_collect_tree er-decisions "$er_root" "$execute" file:_reports/summary.json \
    dir:decisions/kind=mention optdir:adjudicated-decisions/kind=mention
  sc_note "path benchmarks: $bench_file"
  bench_name="$(basename "$bench_file")"
  sc_collect_tree path-benchmarks "$(dirname "$bench_file")" "$execute" "file:$bench_name"
  if [ "${SC_TREE_PRESENT[path-benchmarks]}" = 1 ]; then
    bench_pairs="$(grep -c '[^[:space:]]' "$bench_file" || true)"
    [ "$bench_pairs" -le "$SC_SPARK_MAX_BENCHMARKS" ] ||
      sc_die "SPARK_PATH_BENCHMARKS has $bench_pairs pairs, above scholarchain.spark.paths.max-benchmark-pairs=$SC_SPARK_MAX_BENCHMARKS"
    sc_note "benchmark pairs: $bench_pairs (bound $SC_SPARK_MAX_BENCHMARKS)"
  fi
  [ "${#SC_IN_KIND[@]}" -le "$CEIL_SPARK_INPUT_FILES" ] ||
    sc_die "inputs are ${#SC_IN_KIND[@]} files, above the ceiling of $CEIL_SPARK_INPUT_FILES"
  [ "$SC_IN_TOTAL_BYTES" -le "$(sc_cfg MAX_INPUT_BYTES)" ] ||
    sc_die "inputs total $SC_IN_TOTAL_BYTES bytes, above MAX_INPUT_BYTES=$(sc_cfg MAX_INPUT_BYTES)"
  sc_write_manifest "$work/input-manifest.txt"
  input_digest="sha256:$(sc_sha256 "$work/input-manifest.txt")"
  tree_uri() { printf '%s/spark/%s/tree-sha256=%s' "$raw_uri" "$1" "${SC_TREE_DIGEST[$1]}"; }
  input_s3() { printf '%s/%s' "$(tree_uri "${SC_IN_KIND[$1]}")" "${SC_IN_REL[$1]}"; }
  for i in "${!SC_IN_KIND[@]}"; do
    sc_note "$(printf '%-16s %10s B  %s' "${SC_IN_KIND[$i]}" "${SC_IN_BYTES[$i]}" "${SC_IN_REL[$i]}")"
    sc_note "                 -> $(input_s3 "$i")"
  done
  sc_note "total: $SC_IN_TOTAL_BYTES bytes in ${#SC_IN_KIND[@]} files (bounds $(sc_cfg MAX_INPUT_BYTES) bytes, $CEIL_SPARK_INPUT_FILES files)"
  sc_note "staging manifest digest: $input_digest"

  # ---------------------------------------------------------------- run ID
  sc_step "RUN-ID"
  nonce="$(sc_nonce)"
  token="spark-$nonce"
  sc_note "nonce: $nonce"
  sc_note "run ID: computed by the job, run:v1 from fingerprint($SPARK_STAGE, $code_version,"
  sc_note "        job input digest over the staged files, digest of the job settings) and the nonce;"
  sc_note "        the job writes it to _reports/ and --execute reads it back from the new run_id directory"
  sc_note "handle: $token (remote directory, checkpoint directory, evidence directory)"

  # ---------------------------------------------------------------- plan the steps
  sc_step "PLAN"
  remote_dir="/home/hadoop/scholarchain/$token"
  remote_jar="$remote_dir/$jar_name"
  remote_conf="$remote_dir/$conf_name"
  checkpoint_dir="$checkpoint_uri/$token"
  snap_prefix="$output_uri/$SPARK_OUTPUT_DIR/snapshot=$snapshot"
  # Client deploy mode: the driver is the step process on the primary node, so 'timeout' and
  # cancel-steps end the application, and --config is a plain local file for java.io.File.
  pipeline_args=(
    timeout --kill-after=60s "$((step_minutes * 60))s"
    spark-submit --deploy-mode client --class "$SPARK_CLASS" --name "scholarchain-$token"
    --driver-memory "$drv_mem" --executor-memory "$exe_mem" --executor-cores "$exe_cores"
    --conf spark.dynamicAllocation.enabled=true
    --conf "spark.dynamicAllocation.maxExecutors=$max_exec"
    --conf spark.yarn.maxAppAttempts=1
    --conf spark.cleaner.referenceTracking.cleanCheckpoints=true
    "$remote_jar"
    --config "$remote_conf"
    --hadoop-export "$(tree_uri hadoop-export)"
    --er-decisions "$(tree_uri er-decisions)"
    --output-root "$output_uri"
    --checkpoint-dir "$checkpoint_dir"
    --path-benchmarks "$(tree_uri path-benchmarks)/$bench_name"
    --nonce "$nonce"
    --code-version "$code_version"
    --snapshot "$snapshot"
  )
  short="${nonce:0:12}"
  sc_emr_steps_json "$jar_s3" "$remote_jar" "$conf_s3" "$remote_conf" \
    "$cli_timeout" "scholarchain $short 1/3 fetch-jar" "scholarchain $short 2/3 fetch-job-config" \
    "scholarchain $short 3/3 spark-collaboration" "${pipeline_args[@]}" > "$work/steps.json"

  sc_note "steps (command-runner.jar, ActionOnFailure=CANCEL_AND_WAIT):"
  sc_note "  1/3 timeout --kill-after=10s ${cli_timeout}s aws s3 cp $jar_s3 $remote_jar"
  sc_note "  2/3 timeout --kill-after=10s ${cli_timeout}s aws s3 cp $conf_s3 $remote_conf"
  sc_note "  3/3 ${pipeline_args[*]:0:4}"
  i=4
  while [ "$i" -lt "${#pipeline_args[@]}" ]; do
    a="${pipeline_args[$i]}"
    if [[ "$a" == --* ]] && [ $((i + 1)) -lt "${#pipeline_args[@]}" ] && [[ "${pipeline_args[$((i + 1))]}" != --* ]]; then
      sc_note "        $a ${pipeline_args[$((i + 1))]}"
      i=$((i + 2))
    else
      sc_note "        $a"
      i=$((i + 1))
    fi
  done
  sc_note "outputs: $snap_prefix/run_id=<run token from the job>/<table>/window=YYYY-YYYY/ and _reports/"
  sc_note "checkpoints: $checkpoint_dir (HDFS on the cluster; cleaned as references are released)"
  sc_note "evidence: $evidence_root/$token/attempt-<UTC time>/"

  stage_src=("$jar" "$job_conf")
  stage_dst=("$jar_s3" "$conf_s3")
  for i in "${!SC_IN_KIND[@]}"; do stage_src+=("${SC_IN_ABS[$i]}"); stage_dst+=("$(input_s3 "$i")"); done

  if [ "$execute" = 0 ]; then
    sc_step "DRY-RUN AWS calls that --execute would make, in order (none was made):"
    sc_note "sts get-caller-identity                       (read; must equal $account)"
    if [ -n "$cluster_id" ]; then
      sc_note "emr describe-cluster --cluster-id $cluster_id (read)"
    else
      sc_note "emr list-clusters --active, name=$cluster_name (read; exactly one match)"
    fi
    sc_note "emr describe-cluster (state), get-auto-termination-policy, describe-cluster (instance groups),"
    sc_note "    get-managed-scaling-policy, list-steps --step-states PENDING RUNNING (read; bounds)"
    sc_note "s3api head-object, then s3 cp only for missing keys: jar, job config, ${#SC_IN_KIND[@]} inputs (write)"
    sc_note "s3 ls $snap_prefix/ (read; existing run directories)"
    capacity_dry_run_notes before
    sc_note "emr add-steps --steps file://steps.json (3 steps; write)"
    sc_note "emr describe-step every ${poll_seconds}s until terminal or ${wall_minutes} min (read)"
    capacity_dry_run_notes during
    sc_note "emr cancel-steps for unfinished steps at the deadline or on interrupt (write)"
    sc_note "s3 ls $snap_prefix/ (read; the one new run_id directory is this run)"
    sc_note "s3 cp the new run's _reports/ and the step logs into the evidence directory (read)"
    capacity_dry_run_notes after
    sc_note "then (no AWS call) serving-load.input.json for --pipeline load: dynamodb, serving-rows, neptune"
    sc_note "    with manifests <run dir>/_reports/load-manifests/{dynamodb,neptune}.json and the job's run ID"
    sc_step "DRY-RUN steps.json"
    sed 's/^/    /' "$work/steps.json"
    sc_note "to execute (after the human approves both values): --execute --approved-config-sha256 $config_sha --approved-resolved-sha256 $resolved_sha"
    sc_step "DONE mode=dry-run pipeline=spark aws_calls=0"
    exit 0
  fi
fi

# ================================================================== execute
[ -n "$approved_sha" ] || sc_die "--execute needs --approved-config-sha256 (the human-approved sha256 of $config)"
[ "$approved_sha" = "$config_sha" ] || sc_die "config sha256 $config_sha does not match --approved-config-sha256 $approved_sha"
# The second human-approved value: the digest of the resolved account, bucket, evidence-root,
# cluster-ID, and run-ID values (sc_resolved_sha256), recomputed above from this run's environment
# and arguments.
sc_check_resolved_approval "$approved_resolved_sha" "$resolved_sha"
command -v aws >/dev/null 2>&1 || sc_die "the AWS CLI is not installed"

export AWS_PAGER=''
profile_args=()
[ -z "$profile" ] || profile_args=(--profile "$profile")
# Every AWS call is bounded by a client-side timeout. Output is text with CR removed (Windows CLI).
# stderr goes to a private file and is re-emitted on stderr with an environment-sourced profile
# name masked (sc_mask_value), so the CLI's own messages (for example "The config profile (<name>)
# could not be found") never print it; callers that capture stderr get the masked text.
awsc() {
  local errf rc=0
  errf="$(mktemp "$work/awsc-stderr.XXXXXX")"
  timeout "$cli_timeout" aws --region "$region" "${profile_args[@]}" \
    --cli-connect-timeout 15 --cli-read-timeout "$cli_timeout" "$@" 2> "$errf" | tr -d '\r' || rc=$?
  sc_mask_value "$profile_mask" "$profile_mask_name" < "$errf" >&2
  rm -f -- "$errf"
  return "$rc"
}

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
evidence="$evidence_root/$token/attempt-$stamp"
[ ! -e "$evidence" ] || sc_die "evidence directory already exists: $evidence"
mkdir -p -- "$evidence/steps" "$evidence/reports" "$evidence/step-logs"
cp -- "$work/input-manifest.txt" "$work/steps.json" "$evidence/"
cp -- "$config" "$evidence/run-config.conf"
# Always written: the values the file checksum does not pin, the evidence root used, and the
# canonical resolved list whose sha256 is the approved --approved-resolved-sha256.
sc_write_cfg_env "$evidence/run-config.env.txt" "$evidence_root"
sc_resolved_lines > "$evidence/run-config.resolved.txt"
[ "$(sc_sha256 "$evidence/run-config.resolved.txt")" = "$resolved_sha" ] ||
  sc_die "internal: run-config.resolved.txt does not hash to the resolved sha256"
[ "$pipeline" = hadoop ] || cp -- "$job_conf" "$evidence/job-config.conf"
sc_step "EVIDENCE $evidence"

# Every AWS read whose output is parsed goes through sc_aws_out (lib/pipeline-common.sh): the
# output is captured into a variable first, and a failed call refuses with the CLI's own (masked)
# error text, so a failure is never parsed as empty output or 0 (WO-15-EA-R4; never a process
# substitution, which discards the exit status). sc_aws_out assigns its first argument by name.
actual_account='' ids='' c_desc='' c_idle='' c_max='' busy=''
sc_step "AWS-IDENTITY"
sc_aws_out actual_account "sts get-caller-identity" awsc sts get-caller-identity --query Account --output text
[ "$actual_account" = "$account" ] || sc_die "caller account $actual_account is not EXPECTED_ACCOUNT_ID $account"
sc_note "account $actual_account"

sc_step "CLUSTER-RESOLVE"
if [ -z "$cluster_id" ]; then
  sc_aws_out ids "emr list-clusters --active" awsc emr list-clusters --active --query "Clusters[?Name=='$cluster_name'].Id" --output text
  read -r -a id_list <<< "$ids"
  [ "${#id_list[@]}" -eq 1 ] || sc_die "expected exactly one active cluster named $cluster_name, found ${#id_list[@]}: ${ids:-none}"
  cluster_id="${id_list[0]}"
  sc_match cluster-id "$cluster_id" '^j-[A-Z0-9]{8,20}$' "an EMR cluster ID"
fi
sc_note "cluster $cluster_id"

sc_step "CLUSTER-VERIFY"
sc_aws_out c_desc "emr describe-cluster --cluster-id $cluster_id (state)" awsc emr describe-cluster --cluster-id "$cluster_id" \
  --query 'Cluster.[Status.State,ReleaseLabel,TerminationProtected,LogUri]' --output text
c_state='' c_release='' c_protected='' c_log_uri=''
read -r c_state c_release c_protected c_log_uri <<< "$c_desc" || true
sc_note "state=$c_state release=$c_release terminationProtected=$c_protected logUri=$c_log_uri"
[ "$c_state" = WAITING ] || sc_die "cluster state is $c_state; only WAITING is accepted"
[ "$c_release" = "$release" ] || sc_die "cluster release $c_release is not EMR_RELEASE_LABEL $release"
[ "$c_protected" = False ] || sc_die "cluster has termination protection; the smoke cluster must not"
sc_aws_out c_idle "emr get-auto-termination-policy --cluster-id $cluster_id" awsc emr get-auto-termination-policy \
  --cluster-id "$cluster_id" --query 'AutoTerminationPolicy.IdleTimeout' --output text
[[ "$c_idle" =~ ^[0-9]+$ ]] || sc_die "cluster has no idle auto-termination policy"
[ "$c_idle" -le "$idle_expected" ] || sc_die "cluster idle timeout ${c_idle}s exceeds EMR_EXPECTED_IDLE_TIMEOUT_SECONDS=$idle_expected"
# The capacity post-run window must also end before the cluster's own (possibly shorter) timeout.
[ "$SC_CAP_ON" = 0 ] || sc_capacity_check_idle "$c_idle"
# Instance groups from describe-cluster (the AWS CLI v2 has no 'emr list-instance-groups'): the
# allowlist and the 2..EMR_MAX_INSTANCES bound on RequestedInstanceCount; a failed call, or no
# instance groups (an instance-fleet cluster), refuses and is never counted as 0.
sc_emr_instance_count awsc "$cluster_id" "$allowed_types" "$max_instances"
instances="$SC_EMR_INSTANCES"
sc_note "instance groups: $SC_EMR_GROUPS (requested=$instances running=$SC_EMR_RUNNING)"
sc_aws_out c_max "emr get-managed-scaling-policy --cluster-id $cluster_id" awsc emr get-managed-scaling-policy \
  --cluster-id "$cluster_id" --query 'ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits' --output text
[[ "$c_max" =~ ^[0-9]+$ ]] || sc_die "cluster has no managed scaling policy (expected from Terraform)"
# WO-15-EB-3 R1: MaximumCapacityUnits counts core and task units, not the primary, so the cluster can
# reach c_max + 1 instances; that, like the requested count above (MASTER included), must fit.
sc_emr_scaling_bound "$c_max" "$max_instances"
sc_aws_out busy "emr list-steps --cluster-id $cluster_id" awsc emr list-steps --cluster-id "$cluster_id" \
  --step-states PENDING RUNNING --query 'length(Steps)' --output text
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
  local cp_out
  sc_aws_out cp_out "s3 cp to $dst" awsc s3 cp --only-show-errors "$src" "$dst"
  sc_note "uploaded $dst"
}
for i in "${!stage_src[@]}"; do stage "${stage_src[$i]}" "${stage_dst[$i]}"; done

# Spark: the run_id directories of this snapshot before submission; the one new directory after
# the step is this run (the cluster had no pending or running step, and the nonce is fresh).
# sc_s3_ls: an empty prefix (exit 1, no error text) is an empty listing; any other failure
# refuses (rc 2) with the CLI's error instead of being read as "no run directories".
list_spark_runs() {
  local listing
  listing="$(sc_s3_ls "s3 ls $snap_prefix/" awsc s3 ls "$snap_prefix/")" || return 2
  printf '%s\n' "$listing" |
    awk '$1 == "PRE" { print $2 }' | sed -n 's#^\(run_id=run-v1-[0-9a-f]\{64\}\)/$#\1#p' | LC_ALL=C sort
}

summary_uri=''
step_ids=()
timed_out=0
interrupted=0
already_complete=0
if [ "$pipeline" = hadoop ]; then
  summary_uri="$output_uri/pipeline/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/pipeline.json"
  summary_listing="$(sc_s3_ls "s3 ls $summary_uri" awsc s3 ls "$summary_uri")"
  if printf '%s\n' "$summary_listing" | grep -qE '[[:blank:]]pipeline\.json$'; then already_complete=1; fi
else
  list_spark_runs > "$evidence/runs-before.txt" || sc_die "could not list the existing run directories under $snap_prefix/ (see the error above)"
  sc_note "existing run directories under $snap_prefix/: $(wc -l < "$evidence/runs-before.txt" | tr -d ' ')"
fi

if [ "$already_complete" = 1 ]; then
  sc_step "SUBMIT skipped: $summary_uri exists (run already complete)"
else
  sc_step "SUBMIT"
  # WO-15-EB-3: the managed scaling policy and the first instance-group snapshot, before add-steps;
  # a failed read refuses here, while nothing is submitted.
  if [ "$SC_CAP_ON" = 1 ]; then
    sc_step "CAPACITY start $evidence/capacity"
    sc_capacity_start awsc "$cluster_id" "$evidence/capacity"
  fi
  # file://steps.json is resolved against the working directory (a relative path, so the Windows
  # CLI under Git Bash reads it without path conversion), hence the subshell in $work.
  awsc_in_work() { (cd "$work" && awsc "$@"); }
  sc_aws_out ids "emr add-steps --cluster-id $cluster_id" awsc_in_work emr add-steps --cluster-id "$cluster_id" \
    --steps file://steps.json --query 'StepIds' --output text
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
    # A due capacity snapshot (bounded by SC_CAP_MAX; a failed read is recorded, never fatal).
    [ "$SC_CAP_ON" = 0 ] || sc_capacity_tick awsc "$cluster_id" wait
    sleep "$poll_seconds"
  done
  trap - INT TERM
  if [ "$SC_CAP_ON" = 1 ]; then
    cap_steps_end="$(sc_cap_now)"
    sc_step "CAPACITY steps-end"
    # R1: the post-run window starts at EMR's step EndDateTime (client detection only as fallback).
    sc_capacity_window_start awsc "$cluster_id" "$cap_steps_end" "${step_ids[@]}"
    sc_note "capacity window start: $SC_CAP_WINDOW_START ($SC_CAP_WINDOW_SRC)"
    sc_capacity_take awsc "$cluster_id" steps-end
    sc_capacity_record_instances awsc "$cluster_id" steps-end
  fi
fi

sc_step "COLLECT"
for id in "${step_ids[@]}"; do
  awsc emr describe-step --cluster-id "$cluster_id" --step-id "$id" --output json > "$evidence/steps/$id.json" ||
    sc_warn "describe-step $id failed"
done
spark_run_dir=''
spark_run_id='unknown'
if [ "$pipeline" = hadoop ]; then
  awsc s3 cp --only-show-errors --recursive "$output_uri/" "$evidence/reports/" \
    --exclude '*' --include "*/snapshot=$(sc_cfg SNAPSHOT)/run_id=$token/_reports/*" ||
    sc_warn "report copy failed"
else
  # After the steps ran, a failed listing warns (the summary is still written) and finds no new run.
  if ! list_spark_runs > "$evidence/runs-after.txt"; then
    sc_warn "could not list the run directories under $snap_prefix/ after the run (see the error above)"
    cp -- "$evidence/runs-before.txt" "$evidence/runs-after.txt"
  fi
  new_runs="$(LC_ALL=C comm -13 "$evidence/runs-before.txt" "$evidence/runs-after.txt")"
  printf '%s\n' "$new_runs" | sed '/^$/d' > "$evidence/runs-new.txt"
  new_count="$(wc -l < "$evidence/runs-new.txt" | tr -d ' ')"
  if [ "$new_count" = 1 ]; then
    spark_run_dir="$snap_prefix/$(cat "$evidence/runs-new.txt")"
    spark_run_id="$(sed 's/^run_id=run-v1-/run:v1:/' "$evidence/runs-new.txt")"
    sc_note "run directory $spark_run_dir"
    awsc s3 cp --only-show-errors --recursive "$spark_run_dir/_reports/" "$evidence/reports/" ||
      sc_warn "report copy failed"
    # Phase 13: the loader input of this run for '--pipeline load' (scripts/lib/serving-load.sh).
    # serving-rows reads the same dynamodb.json manifest as dynamodb (LoaderMain, WO-13-01).
    {
      printf '{"loaderRuns":['
      for lt in dynamodb serving-rows neptune; do
        [ "$lt" = dynamodb ] || printf ','
        printf '{"target":"%s","manifest":%s,"runId":%s}' "$lt" \
          "$(json_str "$spark_run_dir/_reports/load-manifests/$([ "$lt" = neptune ] && echo neptune || echo dynamodb).json")" \
          "$(json_str "$spark_run_id")"
      done
      printf ']}\n'
    } > "$evidence/serving-load.input.json"
    sc_note "loader input: $evidence/serving-load.input.json"
    sc_note "next (load): --pipeline load with SPARK_RUN_DIR=$spark_run_dir RUN_ID=$spark_run_id SNAPSHOT=$snapshot"
  else
    sc_warn "found $new_count new run directories under $snap_prefix/ (expected 1; see runs-new.txt); reports not copied"
  fi
fi
log_base="${c_log_uri/#s3n:\/\//s3://}"
log_base="${log_base%/}"
for id in "${step_ids[@]}"; do
  awsc s3 cp --only-show-errors --recursive "$log_base/$cluster_id/steps/$id/" "$evidence/step-logs/$id/" ||
    sc_warn "step logs for $id not copied (EMR pushes step logs about every 5 minutes; fetch them later)"
done
report_count="$(find "$evidence/reports" -type f -name '*.json' | wc -l | tr -d ' ')"
sc_note "reports collected: $report_count"

# WO-15-EB-3: the post-run window (scale-in), measured from EMR's step end time (R1) and bounded by
# CAPACITY_POST_RUN_MINUTES, which with the worst-case final reads ends before the idle
# auto-termination; then the final instance list (provisioned and released times). An interrupt
# ends the window without the final list: the steps have already ended, so it is recorded
# (capacityWindowInterrupted=1, record incomplete) and the exit code follows the step outcome
# (sc_exit_decision), never 130.
if [ -n "$SC_CAP_DIR" ]; then
  if [ "$interrupted" = 0 ]; then
    sc_step "CAPACITY post-run window until $((SC_CAP_WINDOW_START + SC_CAP_POST_S)) (step end $SC_CAP_WINDOW_START from $SC_CAP_WINDOW_SRC + ${SC_CAP_POST_S}s)"
    trap 'SC_CAP_STOP=1' INT TERM
    sc_capacity_post_window awsc "$cluster_id" "$((SC_CAP_WINDOW_START + SC_CAP_POST_S))"
    trap - INT TERM
    [ "$SC_CAP_STOP" = 1 ] || sc_capacity_record_instances awsc "$cluster_id" post-run
  fi
  sc_capacity_finish
  sc_note "capacity: complete=$SC_CAP_COMPLETE snapshots=$SC_CAP_COUNT errors=$SC_CAP_ERRORS instanceLists=$SC_CAP_LISTS"
fi

final_state='SKIPPED-ALREADY-COMPLETE'
if [ "${#step_ids[@]}" -eq 3 ]; then
  final_state="$(awsc emr describe-step --cluster-id "$cluster_id" --step-id "${step_ids[2]}" --query 'Step.Status.State' --output text || echo UNKNOWN)"
fi
if [ "$pipeline" = hadoop ]; then
  {
    printf 'schema=scholarchain-emr-smoke-run-v1\n'
    printf 'runId=%s\nrunToken=%s\nstage=%s\nnonce=%s\n' "$run_id" "$token" "$RUN_STAGE" "${nonce:-resumed}"
    printf 'snapshot=%s\nscope=%s\nsample=%s\n' "$(sc_cfg SNAPSHOT)" "$scope" "$(sc_cfg SAMPLE_LABEL)"
    printf 'gitSha=%s\ncodeVersion=%s\njarSha256=%s\nconfSha256=%s\nconfigFileSha256=%s\n' \
      "$SC_GIT_SHA" "$code_version" "$jar_sha" "$conf_sha" "$config_sha"
    printf 'resolvedConfigSha256=%s\nevidenceRoot=%s\n' "$resolved_sha" "$evidence_root"
    printf 'inputDigest=%s\nconfigDigest=%s\ninputBytes=%s\n' "$input_digest" "$config_digest" "$SC_IN_TOTAL_BYTES"
    printf 'region=%s\naccount=%s\nclusterId=%s\nrelease=%s\ninstances=%s\n' "$region" "$account" "$cluster_id" "$c_release" "$instances"
    printf 'stepIds=%s\npipelineStepState=%s\ntimedOut=%s\ninterrupted=%s\ncostEstimateUsd=%s\n' \
      "${step_ids[*]:-}" "$final_state" "$timed_out" "$interrupted" "$estimate"
    printf 'outputRoot=%s\nsummary=%s\nreportsCollected=%s\n' "$output_uri" "$summary_uri" "$report_count"
    sc_capacity_summary_lines
  } > "$evidence/run-summary.txt"
else
  {
    printf 'schema=scholarchain-emr-spark-run-v1\n'
    printf 'runId=%s\nhandle=%s\nstage=%s\nnonce=%s\n' "$spark_run_id" "$token" "$SPARK_STAGE" "$nonce"
    printf 'snapshot=%s\nsample=%s\n' "$snapshot" "$(sc_cfg SAMPLE_LABEL)"
    printf 'gitSha=%s\ncodeVersion=%s\njarSha256=%s\njobConfigSha256=%s\nconfigFileSha256=%s\n' \
      "$SC_GIT_SHA" "$code_version" "$jar_sha" "$conf_sha" "$config_sha"
    printf 'resolvedConfigSha256=%s\nevidenceRoot=%s\n' "$resolved_sha" "$evidence_root"
    printf 'stagingManifestDigest=%s\ninputBytes=%s\ninputFiles=%s\n' "$input_digest" "$SC_IN_TOTAL_BYTES" "${#SC_IN_KIND[@]}"
    printf 'hadoopExportTree=%s\nerDecisionsTree=%s\npathBenchmarksTree=%s\n' \
      "${SC_TREE_DIGEST[hadoop-export]}" "${SC_TREE_DIGEST[er-decisions]}" "${SC_TREE_DIGEST[path-benchmarks]}"
    printf 'region=%s\naccount=%s\nclusterId=%s\nrelease=%s\ninstances=%s\n' "$region" "$account" "$cluster_id" "$c_release" "$instances"
    printf 'driverMemory=%s\nexecutorMemory=%s\nexecutorCores=%s\nmaxExecutors=%s\ncheckpointDir=%s\n' \
      "$drv_mem" "$exe_mem" "$exe_cores" "$max_exec" "$checkpoint_dir"
    printf 'stepIds=%s\npipelineStepState=%s\ntimedOut=%s\ninterrupted=%s\ncostEstimateUsd=%s\n' \
      "${step_ids[*]:-}" "$final_state" "$timed_out" "$interrupted" "$estimate"
    printf 'outputRoot=%s\nrunDir=%s\nreportsCollected=%s\n' "$output_uri" "${spark_run_dir:-unknown}" "$report_count"
    printf 'loaderInput=%s\n' "$([ -f "$evidence/serving-load.input.json" ] && echo serving-load.input.json || echo none)"
    sc_capacity_summary_lines
  } > "$evidence/run-summary.txt"
fi
sc_step "SUMMARY"
sed 's/^/    /' "$evidence/run-summary.txt"

# R1: one tested decision (lib/pipeline-common.sh sc_exit_decision): 130 interrupted during the
# steps, 124 wall-clock bound, else the step outcome (0, or 2 for COMPLETED with an incomplete
# capacity record; 1 for any other state). Markers: 'DONE rc=<n> ...'.
done_line="$(sc_exit_decision "$interrupted" "$timed_out" "$final_state" "$([ -n "$SC_CAP_DIR" ] && echo 1 || echo 0)" "$SC_CAP_COMPLETE")"
done_rc="${done_line%% *}"
sc_step "DONE rc=$done_rc ${done_line#* }"
exit "$done_rc"
