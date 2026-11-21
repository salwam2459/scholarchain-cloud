#!/usr/bin/env bash
# run-local-pipeline.sh - local bounded Hadoop pipeline run (LocalJobRunner) in WSL Ubuntu.
#
# Owner: infra-engineer (scripts/**). Replaces the untracked ~/scholarchain-runs/run-bounded.sh
# that hadoop-engineer used in Phase 4 step 2, with the same inputs and the same HadoopPipeline
# options, driven by the same run configuration as scripts/run-bounded-pipeline.sh.
# Phase 4 decision 5: Hadoop runtime runs on Linux in WSL Ubuntu with JDK 17.
#
# WHAT IT DOES
#   1. Validates the run configuration and builds the input manifest (sha256 of every input).
#   2. Exports the hadoop module classpath with sbt (or reads --classpath-file).
#   3. Computes the run ID with core's RunIdTool (stage hadoop.local-bounded-pipeline).
#   4. Runs scholarchain.hadoop.jobs.HadoopPipeline with mapreduce.framework.name=local and
#      fs.defaultFS=file:/// under a timeout, writing everything to LOCAL_OUTPUT_ROOT/<run token>/.
#   5. Lists the counters and pipeline reports of the run.
#   Makes no AWS call and writes nothing inside the repository.
#
# USAGE
#   bash scripts/run-local-pipeline.sh --config <file> [--dry-run] [--run-id run:v1:<hex>]
#        [--classpath-file <file>]
#   --dry-run          Print the manifest, run ID (from HADOOP_JAR when it has RunIdTool), and the
#                      exact java command; run neither sbt nor the pipeline. Works on any host.
#   --run-id           Resume a run: HadoopPipeline reuses finished jobs of the same run ID.
#   --classpath-file   A file whose last line is the classpath; skips the sbt export.
#
# CONFIGURATION: infra/runs/hadoop-smoke.example.conf (shared keys plus LOCAL_*). LOCAL_OUTPUT_ROOT
# must be an absolute Linux path outside the repository.
# Step markers: '==> [run-local-pipeline] <STEP>'.
# Exit codes: 0 success; 2 usage error or refusal; 124 timeout; other values from java or sbt.
set -euo pipefail

SC_TAG='[run-local-pipeline]'
# shellcheck source=lib/pipeline-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/pipeline-common.sh"

readonly RUN_STAGE='hadoop.local-bounded-pipeline'
readonly PIPELINE_CLASS='scholarchain.hadoop.jobs.HadoopPipeline'

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

config=''
dry_run=0
run_id_arg=''
cp_file=''
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) need_value "$@"; config="$2"; shift 2 ;;
    --dry-run) dry_run=1; shift ;;
    --run-id) need_value "$@"; run_id_arg="$2"; shift 2 ;;
    --classpath-file) need_value "$@"; cp_file="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$config" ] || sc_die "--config <file> is required (see infra/runs/hadoop-smoke.example.conf)"

for tool in sha256sum awk sed git timeout; do
  command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"
done

sc_step "CONFIG mode=$([ "$dry_run" = 1 ] && echo dry-run || echo run) file=$config"
# WO-15-EA-I-R2: no key is deferred here, whatever the caller's environment holds.
# shellcheck disable=SC2034 # read by sc_load_config (lib/pipeline-common.sh)
SC_CFG_DEFER_ENV=''
sc_load_config "$config"
sc_validate_shared_config
scope="$SC_SCOPE"
conf_xml="$(sc_repo_path HADOOP_CONF_XML "$(sc_cfg HADOOP_CONF_XML)")"
[ -f "$conf_xml" ] || sc_die "HADOOP_CONF_XML not found: $conf_xml"
jar="$(sc_repo_path HADOOP_JAR "$(sc_cfg HADOOP_JAR)")"
input_root="$(sc_repo_path LOCAL_INPUT_ROOT "$(sc_cfg LOCAL_INPUT_ROOT)")"
out_root="$(sc_cfg LOCAL_OUTPUT_ROOT)"
case "$out_root" in /*) ;; *) sc_die "LOCAL_OUTPUT_ROOT must be an absolute Linux path, got '$out_root'" ;; esac
[ "$out_root" != / ] || sc_die "LOCAL_OUTPUT_ROOT must not be /"
! sc_is_inside_repo "$out_root" || sc_die "LOCAL_OUTPUT_ROOT must be outside the repository"
xmx="$(sc_cfg LOCAL_JAVA_XMX)"
sc_match LOCAL_JAVA_XMX "$xmx" '^[1-9][0-9]*[mg]$' "a JVM heap size such as 2g"
run_minutes="$(sc_cfg LOCAL_TIMEOUT_MINUTES)"
sc_uint LOCAL_TIMEOUT_MINUTES "$run_minutes" 1 240
sbt_minutes="$(sc_cfg_or LOCAL_SBT_TIMEOUT_MINUTES 20)"
sc_uint LOCAL_SBT_TIMEOUT_MINUTES "$sbt_minutes" 1 60
java_home="$(sc_cfg_or LOCAL_JAVA_HOME '')"

sc_step "GIT"
sc_git_state
code_version="$(sc_code_version)"
sc_note "HEAD: $SC_GIT_SHA dirty=$SC_GIT_DIRTY code-version=$code_version"

sc_step "INPUTS root=$input_root"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
sc_collect_inputs "$scope" "$input_root" "$(sc_cfg MAX_INPUT_BYTES)"
sc_write_manifest "$work/input-manifest.txt"
for i in "${!SC_IN_KIND[@]}"; do
  sc_note "$(printf '%-16s %10s B  %s' "${SC_IN_KIND[$i]}" "${SC_IN_BYTES[$i]}" "${SC_IN_REL[$i]}")"
done
input_digest="sha256:$(sc_sha256 "$work/input-manifest.txt")"
config_digest="sha256:$(sc_sha256 "$conf_xml")"
sc_note "total: $SC_IN_TOTAL_BYTES bytes in ${#SC_IN_KIND[@]} files (bound $(sc_cfg MAX_INPUT_BYTES))"
sc_note "input digest:  $input_digest"
sc_note "config digest: $config_digest"

# Host checks only for a real run: the Hadoop runtime does not run on Windows (decision 5).
if [ "$dry_run" = 0 ]; then
  [ "$(uname -s)" = Linux ] || sc_die "a real run needs Linux (WSL Ubuntu); use --dry-run elsewhere"
  if [ -n "$java_home" ]; then
    [ -x "$java_home/bin/java" ] || sc_die "LOCAL_JAVA_HOME has no bin/java: $java_home"
    export JAVA_HOME="$java_home"
    export PATH="$JAVA_HOME/bin:$PATH"
  fi
  command -v java >/dev/null 2>&1 || sc_die "java is not on PATH (set LOCAL_JAVA_HOME)"
fi

sc_step "CLASSPATH"
cp=''
if [ -n "$cp_file" ]; then
  [ -f "$cp_file" ] || sc_die "--classpath-file not found: $cp_file"
  cp="$(tail -n 1 "$cp_file" | tr -d '\r')"
  sc_note "from $cp_file"
elif [ "$dry_run" = 0 ]; then
  command -v sbt >/dev/null 2>&1 || sc_die "sbt is not on PATH (or pass --classpath-file)"
  sc_note "sbt export hadoop/Compile/fullClasspath (compiles current sources; timeout ${sbt_minutes}m)"
  cp="$(cd "$SC_REPO_ROOT" && timeout "$((sbt_minutes * 60))" sbt -batch -error "export hadoop/Compile/fullClasspath" | tail -n 1 | tr -d '\r')"
else
  sc_note "dry run: sbt export skipped"
fi
[ "$dry_run" = 1 ] || [ -n "$cp" ] || sc_die "empty classpath"

sc_step "RUN-ID"
nonce=''
if [ -n "$run_id_arg" ]; then
  sc_match --run-id "$run_id_arg" "$SC_RUN_ID_RE" "run:v1:<64 hex>"
  run_id="$run_id_arg"
else
  nonce="$(sc_nonce)"
  id_cp="$cp"
  [ -n "$id_cp" ] || id_cp="$jar"
  if sc_compute_run_id "$id_cp" "$RUN_STAGE" "$code_version" "$input_digest" "$config_digest" "$nonce"; then
    run_id="$SC_RUN_ID"
    sc_note "fingerprint: $SC_RUN_FINGERPRINT"
  else
    [ "$dry_run" = 1 ] || sc_die "RunIdTool failed with the exported classpath"
    sc_warn "RunIdTool unavailable from $id_cp (java missing or the JAR predates RunIdTool); placeholder run ID"
    run_id="run:v1:$(printf '0%.0s' {1..64})"
  fi
fi
token="$(sc_run_token "$run_id")"
out="$out_root/$token"
sc_note "run ID: $run_id"
sc_note "nonce:  ${nonce:-<resumed>}"
sc_note "output: $out"

file_uri() { printf 'file://%s' "${SC_IN_ABS[$1]}"; }
sc_pipeline_defines "$scope" "$run_id" "file://$out/output" file_uri
java_cmd=(
  java "-Xmx$xmx" -cp "<classpath>" "$PIPELINE_CLASS" -conf "$conf_xml"
  -D mapreduce.framework.name=local -D fs.defaultFS=file:/// -D "hadoop.tmp.dir=$out/hadoop-tmp"
  "${SC_DEFINES[@]}"
)

sc_step "PLAN timeout=${run_minutes}m"
sc_note "${java_cmd[*]:0:7}"
for ((i = 7; i < ${#java_cmd[@]}; i += 2)); do sc_note "  ${java_cmd[$i]} ${java_cmd[$((i + 1))]}"; done

if [ "$dry_run" = 1 ]; then
  sc_step "DONE mode=dry-run (no sbt, no pipeline run)"
  exit 0
fi

mkdir -p -- "$out"
{
  printf 'schema=scholarchain-local-run-v1\nrunId=%s\nstage=%s\nnonce=%s\n' "$run_id" "$RUN_STAGE" "${nonce:-resumed}"
  printf 'snapshot=%s\nscope=%s\nsample=%s\n' "$(sc_cfg SNAPSHOT)" "$scope" "$(sc_cfg SAMPLE_LABEL)"
  printf 'gitSha=%s\ncodeVersion=%s\ninputDigest=%s\nconfigDigest=%s\n' "$SC_GIT_SHA" "$code_version" "$input_digest" "$config_digest"
  cat "$work/input-manifest.txt"
} > "$out/run-manifest-$(date -u +%Y%m%dT%H%M%SZ).txt"
java_cmd[3]="$cp"

sc_step "PIPELINE start log=$out/pipeline.log"
set +e
timeout --kill-after=30s "$((run_minutes * 60))s" "${java_cmd[@]}" > "$out/pipeline.log" 2>&1
rc=$?
set -e
grep -E 'completed|reused|counters report|^pipeline:' "$out/pipeline.log" | sed 's/^/    /' || true

sc_step "REPORTS"
if [ -d "$out/output" ]; then
  find "$out/output" -path "*run_id=$token/_reports/*" -type f | sort | sed 's/^/    /'
fi
if [ "$rc" -eq 0 ]; then sc_step "DONE rc=0 output=$out"; else printf '==> %s FAILED rc=%s (see %s/pipeline.log)\n' "$SC_TAG" "$rc" "$out" >&2; fi
exit "$rc"
