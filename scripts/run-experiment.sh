#!/usr/bin/env bash
# run-experiment.sh - run ONE human-approved experiment manifest, with write-once run records.
#
# Owner: infra-engineer (scripts/**). Executor: experiment-engineer only (docs/agents.md section 6,
#   lifecycle L20, permission ask). Contract: experiments/README.md sections 4 to 6 (WO-13-02).
#
# USAGE: bash scripts/run-experiment.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]
#   default   dry run: every precheck below runs (VERIFY-ENVIRONMENT and RESOLVE-OUTPUTS make
#             read-only AWS calls), the resolved run plan is printed, nothing is created; exit 0
#             when every precheck passes.
#   --execute performs the run. There is no option that raises or overrides a limit: the limits
#             applied are exactly manifest.limits.
# ENVIRONMENT (names only): the variables named by target.regionFrom, target.accountIdFrom, and
#   target.awsProfileFrom; every SCHOLARCHAIN_*_BUCKET named in an input or output template; every
#   workload '*From' variable. AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, and AWS_SESSION_TOKEN are
#   refused (profile credentials only). A target.awsProfileFrom name containing KEY, SECRET, TOKEN,
#   PASSWORD, CREDENTIAL, or SESSION (any case) is refused before any AWS call. The profile value
#   is never printed: messages name the variable, and the sts call's stderr is shown with the
#   value masked.
#
# STEPS, in order; each prints '::step:: [run-experiment] NAME', then '::ok:: [run-experiment]
# NAME ...' or '::fail:: [run-experiment] NAME code=<n> <reason>':
#   1 PRECHECK-TOOLS      bash 4+, jq 1.6+, git, sha256sum, timeout, aws; static credentials refused
#   2 VALIDATE-MANIFEST   experiments/_contract/validate-experiment-manifest.sh --phase NN
#                         --check-repo <manifest>; any non-zero exit is a refusal, its code is the
#                         ::fail:: code, and its ERROR lines are passed through. Then the KIND
#                         DISPATCH (below) refuses a kind without a driver.
#   3 VERIFY-ENVIRONMENT  read-only, with timeouts: sts account == accountIdFrom; the Region ==
#                         the environment's deployed Region (aws_region of <env>.tfvars at HEAD,
#                         which Terraform outputs as core_environment.SCHOLARCHAIN_AWS_REGION, and
#                         the ECS cluster scholarchain-<env>-cluster is ACTIVE there); the clock is
#                         synchronized (chronyc or timedatectl; fails closed); deployed maxima <=
#                         manifest limits: the api service autoscaling maximum <= ecsMaxTasks, the
#                         EMR managed-scaling maximum (an active scholarchain-<env>-emr cluster,
#                         else emr.max_capacity_units of <env>.tfvars at HEAD, which every
#                         transient cluster gets) <= emrMaxCapacityUnits. A limit of 0 means the
#                         experiment does not use that service, and its check is skipped.
#   4 RESOLVE-OUTPUTS     substitutes ${SCHOLARCHAIN_*_BUCKET}, ${EXPERIMENT_ID}, ${RUN_ID},
#                         ${ENVIRONMENT}; refuses if experiments/<id>/runs/<runId>/ exists or any
#                         object exists under either resolved S3 prefix
#   5 RUN-START           (execute) creates the run directory, writes raw/run-start.json and a byte
#                         copy raw/manifest.json, validates the start record with --run-record,
#                         prints run_id=<runId>
#   6 EXECUTE             the kind driver under 'timeout durationCapMinutes'; the request,
#                         model-call, and token budgets are enforced from the driver's counters
#                         file (a breach stops the driver and is a failure). The live counters file
#                         is in the driver's own directory <work>/driver/ (never under raw/, and
#                         never next to the runner's state such as <work>/failures.jsonl); after
#                         the driver exits it is copied ONCE to raw/counters.json (noclobber) and
#                         the final budget check reads that copy. A missing, malformed, or
#                         incomplete counters file fails the run ('counters unreadable or
#                         incomplete').
#   7 COLLECT-METRICS     CloudWatch (read-only) for outputs.metrics.cloudwatchNamespaces, from
#                         startedAt minus one period to endedAt plus one period, at periodSeconds
#   8 RUN-RECORD          raw/run-record.json, written once from the EXIT trap whatever the
#                         outcome, validated with --run-record
#   9 SEAL                raw/SHA256SUMS, raw/ made read-only, create-only upload to the prefixes
# The last line is always: DONE status=PASSED|FAILED|REFUSED|TIMED-OUT|ABORTED run_id=<id|none> exit=<n>
#
# KIND DISPATCH (the one place a kind is bound to a driver)
#   pipeline-baseline, pipeline-burst  REFUSED (Phase 13 human decision): the pipeline runs through
#       /run-pipeline, where deploy-engineer executes scripts/run-bounded-pipeline.sh; experiment-
#       engineer later collects the metrics from that run's ledger. This script never invokes it.
#   every other kind  the driver load-tests/drivers/<kind>.sh, which must exist at HEAD (the
#       validator's commit rule then guarantees it is the reviewed version). None exists yet
#       (load-tests/** is experiment-engineer's), so these kinds are refused until one does.
#   DRIVER INTERFACE: bash <driver> --manifest <path> --run-id <id> --raw-dir <dir>; environment
#       SC_EXP_REQUEST_BUDGET, SC_EXP_MODEL_CALL_BUDGET, SC_EXP_TOKEN_BUDGET, SC_EXP_MAX_CONCURRENCY,
#       SC_EXP_MAX_RETRIES, SC_EXP_COUNTERS_FILE. The driver keeps SC_EXP_COUNTERS_FILE current as
#       exactly one JSON object {"requests": n, "modelCalls": n, "tokens": n}, each a number >= 0
#       (replace it atomically, for example a temporary file in the same directory and mv), writes
#       results only under --raw-dir, never writes <raw-dir>/counters.json itself, exits 0 on
#       success, and stops on SIGTERM. SC_EXP_COUNTERS_FILE is outside --raw-dir, in a directory
#       that belongs to the driver alone (<work>/driver/, mode 700): the driver may create, replace,
#       and delete its own temporaries there, and nothing of the runner's state is in it. No
#       counters file, or one that is not valid JSON or lacks a numeric counter, is a failure.
#   The runner's decisions (cost bound, profile-name refusal, masking, the counters copy, the
#       EXECUTE outcome) are in lib/experiment-common.sh, tested by scripts/tests/run-tests.sh.
#
# RUN ID: <experimentId>.<startedAt as YYYYMMDDTHHMMSSZ>.<first 12 hex of
#   sha256("scholarchain-experiment-run-v1\n<manifestSha256>\n<headSha>\n<startedAt>\n")>
# EXIT CODES: 0 dry run passed or run succeeded; 1 started and failed; 2 refused before RUN-START
#   (no run directory); 3 duration cap reached; 4 aborted by INT or TERM.
# NEVER: edit the manifest, the gate, or an existing raw file; retry a non-idempotent action;
#   print a secret; call scripts/run-bounded-pipeline.sh.
# PREREQUISITES: Linux or WSL with bash 4+, jq 1.6+, git, GNU coreutils, aws CLI v2, and a
#   working chronyc or systemd-timesyncd (scripts/README.md).
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[run-experiment]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"
# shellcheck source=lib/experiment-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/experiment-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

readonly VALIDATOR_REL='experiments/_contract/validate-experiment-manifest.sh'
readonly RUN_ID_DOMAIN='scholarchain-experiment-run-v1'
readonly RECORD_VERSION='scholarchain-experiment-run-record-v1'
readonly MAX_UPLOAD_FILES=5000

# ------------------------------------------------------------------ state and exit handling
CUR_STEP=ARGS
run_id=none
run_started=0
record_written=0
aborted=0
driver_pid=''
work=''
counters_live=''
counters_attempted=0
FINAL_RC=''
outcome_reason=''

fail_line() { printf '::fail:: %s %s code=%s %s\n' "$SC_TAG" "$CUR_STEP" "$1" "$2" >&2; }
step() { CUR_STEP="$1"; dc_step "$1"; }
# refuse <code> <reason>: a refusal; before RUN-START the runner exits 2.
refuse() { fail_line "$1" "$2"; exit 2; }
# add_failure <message>: appended to the run record's failures[] (never removed).
add_failure() {
  [ -n "$work" ] || return 0
  jq -nc --arg at "$(dc_utc_now)" --arg s "$CUR_STEP" --arg m "${1:0:2000}" '{at: $at, step: $s, message: $m}' >> "$work/failures.jsonl"
}

# ------------------------------------------------------------------ 8 RUN-RECORD (from the EXIT trap)
# write_final_record <exit code>: raw/run-record.json, exactly once (noclobber), canonical form.
write_final_record() {
  local rc="$1" outcome reason end_e ended dur
  CUR_STEP=RUN-RECORD
  dc_step RUN-RECORD
  [ -f "$RAW/run-start.json" ] || { fail_line 1 "no start record; cannot write the final record"; return 1; }
  case "$rc" in 0) outcome=succeeded ;; 3) outcome=timed-out ;; 4) outcome=aborted ;; *) outcome=failed ;; esac
  reason="${outcome_reason:-$outcome}"
  [ "$rc" != 0 ] || reason="run completed"
  if [ "$rc" = 4 ]; then reason="aborted by a signal"; add_failure "aborted by INT or TERM"; fi
  [ "$rc" = 0 ] || [ -s "$work/failures.jsonl" ] || add_failure "the run ended with exit $rc"
  end_e="$(date -u +%s)"
  ended="$(date -u -d "@$end_e" +%Y-%m-%dT%H:%M:%SZ)"
  dur=$((end_e - start_epoch))
  set -o noclobber
  # ('$end' would be a jq keyword, hence '$ended'.)
  if ! jq -S --arg ended "$ended" --argjson dur "$dur" --argjson code "$rc" --arg o "$outcome" --arg r "$reason" \
    --slurpfile f "$work/failures.jsonl" \
    '.recordType = "final" | .endedAt = $ended | .durationSeconds = $dur
     | .exitStatus = {code: $code, outcome: $o, reason: $r} | .failures = $f' \
    "$RAW/run-start.json" > "$RAW/run-record.json"; then
    set +o noclobber
    fail_line 1 "could not write raw/run-record.json (it may already exist; records are write-once)"
    return 1
  fi
  set +o noclobber
  record_written=1
  chmod a-w "$RAW/run-record.json"
  if (cd "$SC_REPO_ROOT" && bash "$VALIDATOR_REL" --run-record "${raw_local%/}/run-record.json") > "$work/final-validate.out" 2>&1; then
    dc_ok "RUN-RECORD outcome=$outcome code=$rc"
    return 0
  fi
  sed 's/^/    /' "$work/final-validate.out"
  fail_line 1 "raw/run-record.json failed --run-record validation (kept as written)"
  return 1
}

# ------------------------------------------------------------------ 9 SEAL (from the EXIT trap)
# seal_run: raw/SHA256SUMS, raw/ read-only, then a create-only upload: files under the metrics
# local path go to the metrics prefix, every other file to the raw prefix.
seal_run() {
  local f rel key b k n ok=1 met_sub
  CUR_STEP=SEAL
  dc_step SEAL
  [ -d "$RAW" ] || { fail_line 1 "no raw directory"; return 1; }
  set -o noclobber
  if ! (cd "$RAW" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$RAW/SHA256SUMS"; then
    set +o noclobber
    fail_line 1 "could not write raw/SHA256SUMS"
    return 1
  fi
  set +o noclobber
  chmod -R a-w "$RAW"
  n="$(find "$RAW" -type f | wc -l | tr -d ' ')"
  [ "$n" -le "$MAX_UPLOAD_FILES" ] || { fail_line 1 "raw/ holds $n files, above the upload bound $MAX_UPLOAD_FILES; not uploaded"; return 1; }
  met_sub="${met_local#"$raw_local"}"
  # shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
  DC_AWS_TIMEOUT=600
  while IFS= read -r f; do
    rel="${f#./}"
    if [ -n "$met_sub" ] && [[ "$rel" == "$met_sub"* ]]; then key="${met_s3}${rel#"$met_sub"}"; else key="${raw_s3}${rel}"; fi
    b="${key#s3://}"; k="${b#*/}"; b="${b%%/*}"
    if ! dc_awsj s3api put-object --bucket "$b" --key "$k" --body "$RAW/$rel" --expected-bucket-owner "$caller" \
      --checksum-algorithm SHA256 --if-none-match '*' > /dev/null 2> "$work/put.err"; then
      ok=0
      sc_note "upload failed: $key ($(head -c 200 "$work/put.err"))"
    fi
  done < <(cd "$RAW" && LC_ALL=C find . -type f | LC_ALL=C sort)
  if [ "$ok" = 1 ]; then dc_ok "SEAL files=$n uploaded create-only to $raw_s3 and $met_s3"; return 0; fi
  fail_line 1 "one or more create-only uploads failed (the local raw/ is sealed; upload the rest by hand, create-only)"
  return 1
}

on_signal() {
  aborted=1
  trap - INT TERM
  if [ -n "$driver_pid" ]; then kill -TERM "$driver_pid" 2>/dev/null || true; fi
  exit 4
}
trap on_signal INT TERM

on_exit() {
  local rc=$?
  trap - EXIT INT TERM
  [ -z "$FINAL_RC" ] || rc="$FINAL_RC"
  if [ -n "$driver_pid" ]; then kill -TERM "$driver_pid" 2>/dev/null || true; fi
  if [ "$run_started" = 0 ]; then
    [ "$rc" = 0 ] || rc=2
  else
    case "$rc" in 0 | 1 | 3 | 4) ;; *) rc=1 ;; esac
    [ "$aborted" = 0 ] || rc=4
    # The live counters reach raw/ only after the driver has exited (EXECUTE); a run that ends
    # before that copy was tried (an abort while the driver may still run) records why they are
    # absent. A copy that was tried and failed is already recorded by EXECUTE, so no note here.
    local uncopied_note
    uncopied_note="$(er_uncopied_counters_note "$counters_attempted" "$counters_live")"
    [ -z "$uncopied_note" ] || add_failure "$uncopied_note"
    if [ "$record_written" = 0 ]; then
      write_final_record "$rc" || rc=1
      seal_run || { [ "$rc" != 0 ] || rc=1; }
    fi
  fi
  local st=FAILED
  case "$rc" in 0) st=PASSED ;; 2) st=REFUSED ;; 3) st=TIMED-OUT ;; 4) st=ABORTED ;; esac
  [ -z "$work" ] || rm -rf -- "$work"
  printf 'DONE status=%s run_id=%s exit=%s\n' "$st" "$run_id" "$rc"
  exit "$rc"
}
trap on_exit EXIT

# ------------------------------------------------------------------ arguments
manifest=''
phase=''
execute=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --manifest) [ "$#" -ge 2 ] && [ -n "$2" ] || refuse 2 "--manifest needs a value"; manifest="$2"; shift 2 ;;
    --phase) [ "$#" -ge 2 ] && [ -n "$2" ] || refuse 2 "--phase needs a value"; phase="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    -h | --help) usage; trap - EXIT; exit 0 ;;
    *) refuse 2 "unknown argument: $1 (no option may raise or override a limit; see --help)" ;;
  esac
done
[ -n "$manifest" ] && [ -n "$phase" ] || refuse 2 "usage: bash scripts/run-experiment.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]"
[[ "$phase" =~ ^[0-9]{2}$ ]] || refuse 2 "--phase must be two digits, for example 14"
manifest="${manifest#./}"
case "$manifest" in "$SC_REPO_ROOT"/*) manifest="${manifest#"$SC_REPO_ROOT"/}" ;; esac
[[ "$manifest" =~ ^experiments/[a-z][a-z0-9-]{2,63}/manifest\.json$ ]] ||
  refuse 2 "--manifest must be experiments/<id>/manifest.json relative to the repository root, got '$manifest'"
mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)

# ------------------------------------------------------------------ 1 PRECHECK-TOOLS
step PRECHECK-TOOLS
[ "${BASH_VERSINFO[0]}" -ge 4 ] || refuse 2 "bash 4 or later is required"
for t in jq git sha256sum timeout aws mktemp date awk; do
  command -v "$t" > /dev/null 2>&1 || refuse 2 "'$t' is not installed"
done
jqv="$(jq --version 2>/dev/null || true)"
[[ "$jqv" =~ ^jq-1\.([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge 6 ] || refuse 2 "jq 1.6 or later is required, found '$jqv'"
for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN; do
  [ -z "${!v:-}" ] || refuse 2 "environment variable $v is set; unset it so that only the named profile is used"
done
work="$(mktemp -d)"
: > "$work/failures.jsonl"
v_bash="${BASH_VERSINFO[0]}.${BASH_VERSINFO[1]}.${BASH_VERSINFO[2]}"
v_jq="${jqv#jq-}"
v_git="$(git --version | awk '{print $3}')"
v_aws="$(aws --version 2>&1 | sed -n 's#^aws-cli/\([0-9][0-9.]*\).*#\1#p' | head -n 1)"
[ -n "$v_aws" ] || refuse 2 "cannot read the AWS CLI version (aws --version)"
dc_ok "PRECHECK-TOOLS mode=$mode bash=$v_bash jq=$v_jq git=$v_git aws=$v_aws"

# ------------------------------------------------------------------ 2 VALIDATE-MANIFEST
step VALIDATE-MANIFEST
set +e
(cd "$SC_REPO_ROOT" && bash "$VALIDATOR_REL" --phase "$phase" --check-repo "$manifest") > "$work/validator.out" 2>&1
vrc=$?
set -e
grep -E '^(ERROR|WARN|OK) ' "$work/validator.out" | sed 's/^/    /' || true
[ "$vrc" = 0 ] || refuse "$vrc" "the validator refused the manifest (exit $vrc; see the ERROR lines above)"
M="$SC_REPO_ROOT/$manifest"
manifest_sha="$(cd "$SC_REPO_ROOT" && bash "$VALIDATOR_REL" --checksum "$manifest")"
exp_id="$(jq -r .experimentId "$M")"
kind="$(jq -r .kind "$M")"
environment="$(jq -r .target.environment "$M")"
snapshot="$(jq -r .dataset.snapshot "$M")"
head_sha="$(git -C "$SC_REPO_ROOT" rev-parse HEAD)"
commit_sha="$(jq -r .code.commitSha "$M")"
gate_rel="docs/agent-runs/phase-$phase/human-gate.md"
gate_blob="$(git -C "$SC_REPO_ROOT" rev-parse "HEAD:$gate_rel")"
approver="$(jq -r .approval.approver "$M")"
approved_on="$(jq -r .approval.approvedOn "$M")"
# The cost bound comes from the anchored record line (dc_record_line, the grammar the validator
# uses), never from a quoted or rejected copy of the line; the validator already refused a gate
# with no record or with two different records for this checksum.
[[ "$exp_id" =~ ^[a-z][a-z0-9-]{2,63}$ ]] && [[ "$manifest_sha" =~ ^[0-9a-f]{64}$ ]] || refuse 22 "unexpected experimentId or manifest checksum"
gate_text="$(git -C "$SC_REPO_ROOT" show "HEAD:$gate_rel")" || refuse 22 "cannot read $gate_rel at HEAD"
approved_cost="$(er_gate_cost_bound "$gate_text" "$exp_id" "$manifest_sha")"
[[ "$approved_cost" =~ ^[0-9]+\.[0-9]{2}$ ]] || refuse 22 "cannot read cost_bound_usd of the approval at HEAD"
lim() { jq -r --arg k "$1" '.limits[$k]' "$M"; }
cap_minutes="$(lim durationCapMinutes)"

# Kind dispatch: the one place a kind is bound to a driver.
driver=''
case "$kind" in
  pipeline-baseline | pipeline-burst)
    refuse 2 "kind $kind is not run by this script (Phase 13 human decision): use /run-pipeline, where deploy-engineer runs scripts/run-bounded-pipeline.sh; experiment-engineer then collects the metrics from that run's ledger" ;;
  elasticity | embedding-backlog-drain | query-load | retrieval-comparison | failure-recovery | evaluation)
    driver="load-tests/drivers/$kind.sh"
    git -C "$SC_REPO_ROOT" cat-file -e "HEAD:$driver" 2>/dev/null ||
      refuse 2 "no driver for kind $kind: $driver does not exist at HEAD (drivers are authored by experiment-engineer under load-tests/**; none exists yet)" ;;
  *) refuse 2 "unknown kind '$kind'" ;;
esac
dc_ok "VALIDATE-MANIFEST experiment=$exp_id kind=$kind sha256=$manifest_sha phase=phase-$phase approver=$approver cost_bound=$approved_cost driver=$driver"

# ------------------------------------------------------------------ 3 VERIFY-ENVIRONMENT
step VERIFY-ENVIRONMENT
envvar() { # <manifest jq path>: the named variable's value, refusing when unset or malformed
  local name val
  name="$(jq -r "$1" "$M")"
  [[ "$name" =~ ^(AWS_[A-Z_]+|SCHOLARCHAIN_[A-Z0-9_]+)$ ]] || refuse 2 "$1 names '$name', not an AWS_* or SCHOLARCHAIN_* variable"
  val="${!name:-}"
  [ -n "$val" ] || refuse 2 "environment variable $name (named by $1) is not set"
  printf '%s' "$val"
}
region="$(envvar .target.regionFrom)"
[[ "$region" =~ ^[a-z]{2}(-gov|-iso[a-z]?)?-[a-z]+-[0-9]{1,2}$ ]] || refuse 2 "the Region variable does not hold a Region code"
expected_account="$(envvar .target.accountIdFrom)"
[[ "$expected_account" =~ ^[0-9]{12}$ ]] && [ "$expected_account" != 000000000000 ] || refuse 2 "the account variable does not hold a real 12-digit account ID"
# The profile variable's NAME is checked before its value is read: a name that marks a secret is
# refused (mirrors DeploymentConfig.visible). The value is never printed; messages name the variable.
profile_var="$(jq -r .target.awsProfileFrom "$M")"
profile_problem="$(er_profile_var_problem "$profile_var")"
[ -z "$profile_problem" ] || refuse 2 "$profile_problem"
profile="$(envvar .target.awsProfileFrom)"
[[ "$profile" =~ ^[A-Za-z0-9._-]+$ ]] || refuse 2 "the profile variable $profile_var has unexpected characters"
while IFS= read -r wv; do
  [ -n "$wv" ] || continue
  [[ "$wv" =~ ^(AWS_[A-Z_]+|SCHOLARCHAIN_[A-Z0-9_]+)$ ]] || refuse 2 "workload variable name '$wv' is not allowed"
  [ -n "${!wv:-}" ] || refuse 2 "workload variable $wv is not set"
done < <(jq -r '[.workload | .. | objects | to_entries[] | select(.key | endswith("From")) | .value | strings] | unique[]' "$M")
env_dir="infra/terraform/environments/$environment"
tfvars="$(git -C "$SC_REPO_ROOT" show "HEAD:$env_dir/$environment.tfvars" 2>/dev/null)" || refuse 2 "no $env_dir/$environment.tfvars at HEAD"
deployed_region="$(sed -n 's/^aws_region *= *"\([a-z0-9-]*\)".*/\1/p' <<< "$tfvars" | head -n 1)"
[ "$region" = "$deployed_region" ] || refuse 2 "Region $region is not the deployed Region $deployed_region of $environment"
if dc_clock_check; then
  sc_note "clock synchronized (method $DC_CLOCK_METHOD${DC_CLOCK_OFFSET_MS:+, offset ${DC_CLOCK_OFFSET_MS} ms})"
else
  refuse 2 "the clock is not known to be synchronized (no chronyc 'Leap status: Normal' within 1000 ms, no timedatectl NTPSynchronized=yes); fails closed"
fi
# shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
DC_AWS_PROFILE="$profile"
# shellcheck disable=SC2034
DC_AWS_REGION="$region"
# shellcheck disable=SC2034
DC_AWS_TIMEOUT=90
# stderr goes to a private file and is shown with the profile value masked, so neither the refusal
# nor the CLI's own message (for example "config profile (<name>) could not be found") prints it.
if ! caller="$(dc_awsj sts get-caller-identity 2> "$work/sts.err" | jq -r '.Account | strings')"; then
  er_masked_lines "$work/sts.err" "$profile" "$profile_var" 5
  refuse 2 "sts get-caller-identity failed for the profile named by $profile_var"
fi
[ "$caller" = "$expected_account" ] || refuse 2 "credentials resolve to account $caller, not the expected account"
alias_name="$(dc_awsj iam list-account-aliases 2>/dev/null | jq -r '.AccountAliases[0] // empty' || true)"
[[ "$alias_name" =~ ^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$ ]] || alias_name=none
cluster="scholarchain-$environment-cluster"
c_status="$(dc_awsj ecs describe-clusters --clusters "$cluster" | jq -r '.clusters[0].status // "MISSING"')" || refuse 2 "ecs describe-clusters failed"
[ "$c_status" = ACTIVE ] || refuse 2 "ECS cluster $cluster is $c_status in $region; the environment is not deployed there"
lim_ecs="$(lim ecsMaxTasks)"
if [ "$lim_ecs" -gt 0 ]; then
  ecs_max="$(dc_awsj application-autoscaling describe-scalable-targets --service-namespace ecs \
    --resource-ids "service/$cluster/api" | jq -r '[.ScalableTargets[].MaxCapacity] | max // 0')" || refuse 2 "describe-scalable-targets failed"
  [ "$ecs_max" -le "$lim_ecs" ] || refuse 23 "the deployed api autoscaling maximum $ecs_max exceeds ecsMaxTasks $lim_ecs (limits above the approved bound)"
  sc_note "ecs: deployed api maximum $ecs_max <= ecsMaxTasks $lim_ecs"
fi
lim_emr="$(lim emrMaxCapacityUnits)"
if [ "$lim_emr" -gt 0 ]; then
  emr_id="$(dc_awsj emr list-clusters --active | jq -r --arg n "scholarchain-$environment-emr" '[.Clusters[] | select(.Name == $n) | .Id][0] // empty')" || refuse 2 "emr list-clusters failed"
  if [ -n "$emr_id" ]; then
    emr_max="$(dc_awsj emr get-managed-scaling-policy --cluster-id "$emr_id" | jq -r '.ManagedScalingPolicy.ComputeLimits.MaximumCapacityUnits // empty')" || refuse 2 "get-managed-scaling-policy failed"
  else
    emr_max="$(sed -n 's/^ *max_capacity_units *= *\([0-9]*\).*/\1/p' <<< "$tfvars" | head -n 1)"
  fi
  [[ "$emr_max" =~ ^[0-9]+$ ]] || refuse 2 "cannot determine the EMR managed-scaling maximum"
  [ "$emr_max" -le "$lim_emr" ] || refuse 23 "the EMR managed-scaling maximum $emr_max exceeds emrMaxCapacityUnits $lim_emr (limits above the approved bound)"
  sc_note "emr: maximum $emr_max <= emrMaxCapacityUnits $lim_emr"
fi
dc_ok "VERIFY-ENVIRONMENT account=$caller alias=$alias_name region=$region clock=$DC_CLOCK_METHOD"

# ------------------------------------------------------------------ 4 RESOLVE-OUTPUTS
step RESOLVE-OUTPUTS
start_epoch="$(date -u +%s)"
started_at="$(date -u -d "@$start_epoch" +%Y-%m-%dT%H:%M:%SZ)"
h12="$(printf '%s\n%s\n%s\n%s\n' "$RUN_ID_DOMAIN" "$manifest_sha" "$head_sha" "$started_at" | sha256sum | cut -c1-12)"
run_id_planned="$exp_id.$(date -u -d "@$start_epoch" +%Y%m%dT%H%M%SZ).$h12"
# resolve <template>: substitutes the allowed tokens; refuses any other.
resolve() {
  local s="$1" tok name val
  while IFS= read -r tok; do
    [ -n "$tok" ] || continue
    name="${tok#\$\{}"; name="${name%\}}"
    case "$name" in
      EXPERIMENT_ID) val="$exp_id" ;;
      RUN_ID) val="$run_id_planned" ;;
      ENVIRONMENT) val="$environment" ;;
      SCHOLARCHAIN_*_BUCKET)
        val="${!name:-}"
        [[ "$val" =~ ^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$ ]] || refuse 2 "bucket variable $name is unset or not a bucket name" ;;
      *) refuse 2 "template token \${$name} is not allowed" ;;
    esac
    s="${s//"$tok"/$val}"
  done < <(grep -oE '\$\{[A-Za-z0-9_]+\}' <<< "$1" | sort -u)
  printf '%s' "$s"
}
while IFS= read -r src; do resolve "$src" > /dev/null; done < <(jq -r '.dataset.inputs[].source | select(startswith("s3://"))' "$M")
raw_s3="$(resolve "$(jq -r .outputs.rawResults.s3PrefixTemplate "$M")")"
raw_local="$(resolve "$(jq -r .outputs.rawResults.localPathTemplate "$M")")"
met_s3="$(resolve "$(jq -r .outputs.metrics.s3PrefixTemplate "$M")")"
met_local="$(resolve "$(jq -r .outputs.metrics.localPathTemplate "$M")")"
period="$(jq -r .outputs.metrics.periodSeconds "$M")"
run_dir_rel="experiments/$exp_id/runs/$run_id_planned"
[ "${raw_local%/}" = "$run_dir_rel/raw" ] || refuse 13 "rawResults.localPathTemplate does not resolve to $run_dir_rel/raw/"
[[ "$met_local" == "$run_dir_rel/raw/"* ]] || refuse 13 "metrics.localPathTemplate is not under $run_dir_rel/raw/"
[ ! -e "$SC_REPO_ROOT/$run_dir_rel" ] || refuse 2 "the run directory $run_dir_rel already exists"
for p in "$raw_s3" "$met_s3"; do
  b="${p#s3://}"; k="${b#*/}"; b="${b%%/*}"
  n="$(dc_awsj s3api list-objects-v2 --bucket "$b" --prefix "$k" --max-keys 1 --expected-bucket-owner "$expected_account" | jq -r '.KeyCount // 0')" ||
    refuse 2 "list-objects-v2 of $p failed"
  [ "$n" = 0 ] || refuse 2 "objects already exist under $p (outputs are create-only)"
done
sc_note "run ID (planned): $run_id_planned (format <experimentId>.<YYYYMMDDTHHMMSSZ>.<h12>; recomputed at RUN-START)"
sc_note "limits applied:   $(jq -c .limits "$M")"
sc_note "account alias:    $alias_name  region: $region  environment: $environment"
sc_note "raw:              $raw_local -> $raw_s3"
sc_note "metrics:          $met_local -> $met_s3 ($(jq -r '.outputs.metrics.cloudwatchNamespaces | join(",")' "$M"), period ${period}s)"
sc_note "driver:           $driver under timeout ${cap_minutes}m"
dc_ok "RESOLVE-OUTPUTS"

if [ "$execute" = 0 ]; then
  sc_note "dry run: nothing was created; rerun with --execute to perform the run"
  exit 0
fi

# ------------------------------------------------------------------ 5 RUN-START
step RUN-START
# Fresh start time and run ID: the run starts now, after every precheck passed.
start_epoch="$(date -u +%s)"
started_at="$(date -u -d "@$start_epoch" +%Y-%m-%dT%H:%M:%SZ)"
h12="$(printf '%s\n%s\n%s\n%s\n' "$RUN_ID_DOMAIN" "$manifest_sha" "$head_sha" "$started_at" | sha256sum | cut -c1-12)"
new_id="$exp_id.$(date -u -d "@$start_epoch" +%Y%m%dT%H%M%SZ).$h12"
raw_s3="${raw_s3//$run_id_planned/$new_id}"
met_s3="${met_s3//$run_id_planned/$new_id}"
raw_local="${raw_local//$run_id_planned/$new_id}"
met_local="${met_local//$run_id_planned/$new_id}"
run_dir_rel="experiments/$exp_id/runs/$new_id"
mkdir -p -- "$SC_REPO_ROOT/experiments/$exp_id/runs"
mkdir -- "$SC_REPO_ROOT/$run_dir_rel" || refuse 2 "the run directory $run_dir_rel already exists"
run_id="$new_id"
run_started=1
RAW="$SC_REPO_ROOT/${raw_local%/}"
mkdir -- "$RAW"
set -o noclobber
# Canonical form (jq -S): the validator refuses a record that is not byte-identical to jq -S.
jq -S -n --arg rid "$run_id" --arg eid "$exp_id" --arg kind "$kind" --arg mpath "$manifest" --arg msha "$manifest_sha" \
  --arg phase "phase-$phase" --arg approver "$approver" --arg on "$approved_on" --arg gate "$gate_rel" --arg blob "$gate_blob" \
  --arg cost "$approved_cost" --arg commit "$commit_sha" --arg head "$head_sha" --arg env "$environment" --arg region "$region" \
  --arg acct "$caller" --arg alias "$alias_name" --slurpfile m "$M" --arg snap "$snapshot" --arg start "$started_at" \
  --arg rs3 "$raw_s3" --arg rl "$raw_local" --arg ms3 "$met_s3" --arg ml "$met_local" \
  --arg vb "$v_bash" --arg vj "$v_jq" --arg vg "$v_git" --arg va "$v_aws" \
  --arg rsha "$(sc_sha256 "${BASH_SOURCE[0]}")" --arg vsha "$(sc_sha256 "$SC_REPO_ROOT/$VALIDATOR_REL")" \
  --arg cm "$DC_CLOCK_METHOD" --arg off "$DC_CLOCK_OFFSET_MS" --arg schema "$RECORD_VERSION" \
  '{schemaVersion: $schema, recordType: "start", runId: $rid, experimentId: $eid, kind: $kind,
    manifest: {path: $mpath, sha256: $msha},
    approval: {phase: $phase, approver: $approver, approvedOn: $on, gateFile: $gate, gateFileBlobSha: $blob, approvedCostBoundUsd: $cost},
    code: {commitSha: $commit, headSha: $head, treeClean: true},
    environment: $env, region: $region, account: {id: $acct, alias: $alias},
    limitsApplied: $m[0].limits, datasetSnapshot: $snap, startedAt: $start,
    outputs: {rawResults: {s3Prefix: $rs3, localPath: $rl}, metrics: {s3Prefix: $ms3, localPath: $ml}},
    toolVersions: {bash: $vb, jq: $vj, git: $vg, awsCli: $va, runExperimentSha256: $rsha, validatorSha256: $vsha},
    clock: ({method: $cm, synchronized: true} + (if $off == "" then {} else {offsetMillis: ($off | tonumber)} end)),
    failures: []}' > "$RAW/run-start.json"
cp -- "$M" "$RAW/manifest.json"
set +o noclobber
chmod a-w "$RAW/run-start.json" "$RAW/manifest.json"
cmp -s "$M" "$RAW/manifest.json" || { add_failure "manifest copy differs from the manifest"; FINAL_RC=1; exit 1; }
(cd "$SC_REPO_ROOT" && bash "$VALIDATOR_REL" --run-record "${raw_local%/}/run-start.json") > "$work/start-validate.out" 2>&1 || {
  sed 's/^/    /' "$work/start-validate.out"
  add_failure "the start record failed --run-record validation"
  FINAL_RC=1
  exit 1
}
printf 'run_id=%s\n' "$run_id"
dc_ok "RUN-START run_id=$run_id"

# ------------------------------------------------------------------ 6 EXECUTE
step EXECUTE
# The driver updates a LIVE counters file in its own directory <work>/driver/ (never under raw/,
# never beside the runner's failures.jsonl); it is copied to raw/counters.json exactly once, after
# the driver has exited (below).
driver_dir="$(er_driver_dir "$work")"
counters_live="$driver_dir/counters.live.json"
counters="$RAW/counters.json"
mkdir -p -- "$SC_REPO_ROOT/${met_local%/}"
export SC_EXP_REQUEST_BUDGET SC_EXP_MODEL_CALL_BUDGET SC_EXP_TOKEN_BUDGET SC_EXP_MAX_CONCURRENCY SC_EXP_MAX_RETRIES SC_EXP_COUNTERS_FILE
SC_EXP_REQUEST_BUDGET="$(lim requestBudget)"
SC_EXP_MODEL_CALL_BUDGET="$(lim modelCallBudget)"
SC_EXP_TOKEN_BUDGET="$(lim tokenBudget)"
SC_EXP_MAX_CONCURRENCY="$(lim maxConcurrency)"
SC_EXP_MAX_RETRIES="$(lim maxRetries)"
SC_EXP_COUNTERS_FILE="$counters_live"
# over_budget <counters file>: prints the breached budget, if any (0 means not used, so any use is
# a breach). Only for a file dc_counters_problem accepted; a jq error is returned, not hidden.
over_budget() {
  dc_counters_breach "$1" "$SC_EXP_REQUEST_BUDGET" "$SC_EXP_MODEL_CALL_BUDGET" "$SC_EXP_TOKEN_BUDGET"
}
timeout --signal=TERM --kill-after=60s "${cap_minutes}m" \
  bash "$SC_REPO_ROOT/$driver" --manifest "$manifest" --run-id "$run_id" --raw-dir "$RAW" &
driver_pid=$!
breach=''
while kill -0 "$driver_pid" 2>/dev/null; do
  # Mid-run the live file may not exist yet, so an unusable one is only skipped here; after the
  # driver exits the same check is final and fails the run.
  if [ -z "$(dc_counters_problem "$counters_live")" ]; then
    breach="$(over_budget "$counters_live")" || breach=''
    if [ -n "$breach" ]; then kill -TERM "$driver_pid" 2>/dev/null || true; break; fi
  fi
  sleep 5
done
set +e
wait "$driver_pid"
drc=$?
set -e
driver_pid=''
# The driver has exited: copy the live counters into raw/ exactly once, write-once (noclobber, so
# an existing raw/counters.json, for example one the driver wrote itself, is never overwritten).
live_existed=0
[ ! -f "$counters_live" ] || live_existed=1
er_finish_counters "$counters_live" "$counters" "$SC_EXP_REQUEST_BUDGET" "$SC_EXP_MODEL_CALL_BUDGET" "$SC_EXP_TOKEN_BUDGET"
counters_attempted="$ER_COUNTERS_ATTEMPTED"
c_problem="$ER_COUNTERS_PROBLEM"
[ -n "$breach" ] || breach="$ER_COUNTERS_BREACH"
IFS="$ER_US" read -r exec_rc outcome_reason exec_failure < <(er_execute_outcome "$drc" "$breach" "$live_existed" "$c_problem" "$cap_minutes")
[ -z "$exec_failure" ] || add_failure "$exec_failure"
# A counters defect is recorded even when another failure decided the outcome.
[ -z "$c_problem" ] || add_failure "counters unreadable or incomplete: $c_problem; budget compliance cannot be shown"
if [ "$exec_rc" = 0 ]; then
  dc_ok "EXECUTE driver_rc=0"
elif [ "$outcome_reason" = "counters unreadable or incomplete" ]; then
  fail_line "$exec_rc" "$outcome_reason: $c_problem"
else
  fail_line "$exec_rc" "$outcome_reason"
fi

# ------------------------------------------------------------------ 7 COLLECT-METRICS
step COLLECT-METRICS
end_epoch="$(date -u +%s)"
m_from="$(date -u -d "@$((start_epoch - period))" +%Y-%m-%dT%H:%M:%SZ)"
m_to="$(date -u -d "@$((end_epoch + period))" +%Y-%m-%dT%H:%M:%SZ)"
metrics_ok=1
while IFS= read -r ns; do
  dc_cw_export "$SC_REPO_ROOT/${met_local%/}" "$ns" "scholarchain-$environment" "$m_from" "$m_to" "$period" || {
    metrics_ok=0
    add_failure "CloudWatch export of $ns failed"
  }
done < <(jq -r '.outputs.metrics.cloudwatchNamespaces[]' "$M")
if [ "$metrics_ok" = 1 ]; then
  dc_ok "COLLECT-METRICS $m_from..$m_to period=${period}s"
else
  fail_line 1 "a CloudWatch export failed"
  [ "$exec_rc" != 0 ] || { exec_rc=1; outcome_reason="metric collection failed"; }
fi
FINAL_RC="$exec_rc"
exit "$exec_rc"
