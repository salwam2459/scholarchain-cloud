# shellcheck shell=bash
# serving-load.sh - the load mode of scripts/run-bounded-pipeline.sh (Phase 13): run the loader
# tasks (LoaderMain: DynamoDB registration, serving rows, Neptune bulk load) for a Spark
# collaboration run that already finished, through the Terraform-managed Step Functions state
# machine scholarchain-<env>-serving-load (modules/workflow).
#
# Owner: infra-engineer (scripts/**). Sourced by scripts/run-bounded-pipeline.sh only for
#   '--pipeline load'; never executed directly. Executor: deploy-engineer (docs/agents.md section 6,
#   lifecycle L18), after the human approves the load configuration checksum.
#
# WHY A STATE MACHINE: the loader task's network, roles, and timeouts are Terraform's; the state
#   machine builds the container command itself from the fixed ["-main", "...LoaderMain"] prefix
#   and the validated input {target, manifest, runId}, so this script can choose only those three
#   values, never a main class, a flag, or a task definition.
#
# MODES
#   dry run (default)  validates the configuration and prints the execution input, the state
#                      machine name, and every AWS call --execute would make. No AWS call.
#   --execute          requires --approved-config-sha256 equal to the configuration's sha256 and
#                      a clean tree. Read-only checks (caller account, state machine ACTIVE, each
#                      load manifest present), then states start-execution, then a bounded wait.
# OUTPUT: <EVIDENCE_ROOT>/load-<run token>/attempt-<UTC time>/ with run-config.conf, input.json,
#   execution.json, history.json, and run-summary.txt (run ID, snapshot, targets, manifests,
#   execution ARN, status, timing).
# BOUNDS: MAX_WALL_MINUTES (the client stops the execution at the deadline; the state machine's own
#   timeout is max_loader_tasks x task_timeout + 300 s), POLL_SECONDS, AWS_CLI_TIMEOUT_SECONDS on
#   every call. start-execution is retried once with the SAME execution name and input, which Step
#   Functions treats as idempotent (it returns the existing execution); nothing else is retried.
# Exit codes: 0 execution SUCCEEDED (or dry run); 1 FAILED, TIMED_OUT, or ABORTED; 2 usage error
#   or refusal; 124 the wall-clock bound was reached and the execution was stopped; 130 interrupted.

# shellcheck disable=SC2034 # read by sc_load_config through a nameref
SC_LOAD_RUN_KEYS=(
  ENVIRONMENT AWS_REGION AWS_PROFILE EXPECTED_ACCOUNT_ID
  SPARK_RUN_DIR RUN_ID SNAPSHOT LOAD_TARGETS
  MAX_WALL_MINUTES POLL_SECONDS AWS_CLI_TIMEOUT_SECONDS EVIDENCE_ROOT
)
readonly SL_CEIL_WALL_MINUTES=480
readonly SL_TARGETS_RE='^(dynamodb|serving-rows|neptune)(,(dynamodb|serving-rows|neptune)){0,2}$'

# sl_main <config> <execute 0|1> <approved sha> <evidence root override>
sl_main() {
  local config="$1" execute="$2" approved="$3" evidence_root="$4"
  local mode env region profile account run_dir run_id snapshot targets wall poll cli cfg_sha t
  mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)
  sc_step "CONFIG pipeline=load mode=$mode file=$config"
  # WO-15-EA-I-R2: no key is deferred here (the evidence-root override is handled below).
  # shellcheck disable=SC2034 # read by sc_load_config (lib/pipeline-common.sh)
  SC_CFG_DEFER_ENV=''
  sc_load_config "$config" SC_LOAD_RUN_KEYS
  cfg_sha="$(sc_sha256 "$config")"
  sc_note "config sha256: $cfg_sha"
  env="$(sc_cfg ENVIRONMENT)"
  sc_match ENVIRONMENT "$env" '^[a-z][a-z0-9]{1,15}$' "an environment name (infra/terraform/environments/<env>)"
  [ -d "$SC_REPO_ROOT/infra/terraform/environments/$env" ] || sc_die "no environment directory infra/terraform/environments/$env"
  region="$(sc_cfg AWS_REGION)"
  sc_match AWS_REGION "$region" '^[a-z]{2}(-[a-z]+)+-[0-9]$' "a Region code"
  profile="$(sc_cfg_or AWS_PROFILE '')"
  [ -z "$profile" ] || sc_match AWS_PROFILE "$profile" '^[A-Za-z0-9._-]+$' "a profile name"
  account="$(sc_cfg EXPECTED_ACCOUNT_ID)"
  sc_match EXPECTED_ACCOUNT_ID "$account" '^[0-9]{12}$' "a 12-digit account ID"
  run_dir="$(sc_cfg SPARK_RUN_DIR)"
  sc_match SPARK_RUN_DIR "$run_dir" "$SC_S3_URI_RE" "an s3://bucket/prefix URI without a trailing slash"
  [[ "$run_dir" =~ /spark-collaboration/snapshot=[A-Za-z0-9][A-Za-z0-9._-]*/run_id=run-v1-[0-9a-f]{64}$ ]] ||
    sc_die "SPARK_RUN_DIR must be <OUTPUT_S3_URI>/spark-collaboration/snapshot=<snapshot>/run_id=run-v1-<64 hex> (the run directory a Spark run reports)"
  run_id="$(sc_cfg RUN_ID)"
  sc_match RUN_ID "$run_id" "$SC_RUN_ID_RE" "run:v1:<64 hex>"
  [ "run_id=$(sc_run_token "$run_id")" = "${run_dir##*/}" ] || sc_die "RUN_ID $run_id is not the run of SPARK_RUN_DIR (${run_dir##*/})"
  snapshot="$(sc_cfg SNAPSHOT)"
  sc_match SNAPSHOT "$snapshot" "$SC_SNAPSHOT_RE" "a snapshot label"
  [[ "$run_dir" == */snapshot="$snapshot"/* ]] || sc_die "SNAPSHOT $snapshot is not the snapshot of SPARK_RUN_DIR"
  targets="$(sc_cfg LOAD_TARGETS)"
  sc_match LOAD_TARGETS "$targets" "$SL_TARGETS_RE" "a comma list of dynamodb, serving-rows, neptune"
  [ "$(tr ',' '\n' <<< "$targets" | sort | uniq -d)" = '' ] || sc_die "LOAD_TARGETS lists a target twice"
  wall="$(sc_cfg MAX_WALL_MINUTES)"
  sc_uint MAX_WALL_MINUTES "$wall" 5 "$SL_CEIL_WALL_MINUTES"
  poll="$(sc_cfg POLL_SECONDS)"
  sc_uint POLL_SECONDS "$poll" 15 300
  cli="$(sc_cfg AWS_CLI_TIMEOUT_SECONDS)"
  sc_uint AWS_CLI_TIMEOUT_SECONDS "$cli" 10 600
  evidence_root="${evidence_root:-$(sc_cfg EVIDENCE_ROOT)}"
  case "$evidence_root" in /*) ;; *) sc_die "EVIDENCE_ROOT must be an absolute path, got '$evidence_root'" ;; esac
  ! sc_is_inside_repo "$evidence_root" || [[ "$evidence_root/" == "$SC_REPO_ROOT/releases/"* ]] ||
    sc_die "EVIDENCE_ROOT must be outside the repository or under releases/"

  local sm_name="scholarchain-$env-serving-load" work input manifest
  local -a tlist=()
  work="$(mktemp -d)"
  # shellcheck disable=SC2064 # expand now: the path is fixed for this run
  trap "rm -rf -- '$work'" EXIT
  input="$work/input.json"
  printf '{"loaderRuns":[]}' > "$input"
  IFS=',' read -r -a tlist <<< "$targets"
  for t in "${tlist[@]}"; do
    # serving-rows reads the same dynamodb.json manifest (WO-13-01); neptune reads neptune.json.
    manifest="$run_dir/_reports/load-manifests/$([ "$t" = neptune ] && echo neptune || echo dynamodb).json"
    jq -c --arg t "$t" --arg m "$manifest" --arg r "$run_id" '.loaderRuns += [{target: $t, manifest: $m, runId: $r}]' "$input" > "$input.tmp"
    mv -- "$input.tmp" "$input"
  done
  sc_note "environment:     $env  region: $region  profile: ${profile:-<default credential chain>}  account: $account"
  sc_note "spark run:       $run_dir"
  sc_note "run ID:          $run_id  snapshot: $snapshot"
  sc_note "targets:         $targets (one task at a time; the state machine refuses more than max_loader_tasks)"
  sc_note "state machine:   $sm_name"
  sc_note "bounds:          wall<=${wall}m poll=${poll}s cli-timeout=${cli}s"

  sc_step "GIT"
  sc_git_state
  sc_note "HEAD: $SC_GIT_SHA dirty=$SC_GIT_DIRTY"
  if [ "$SC_GIT_DIRTY" = 1 ]; then
    [ "$execute" = 0 ] || sc_die "the working tree is dirty; commit or stash before a load"
    sc_warn "working tree is dirty; --execute would refuse"
  fi

  if [ "$execute" = 0 ]; then
    sc_step "DRY-RUN AWS calls that --execute would make, in order (none was made):"
    sc_note "sts get-caller-identity                         (read; must equal $account)"
    sc_note "stepfunctions describe-state-machine $sm_name   (read; must be ACTIVE)"
    for t in "${tlist[@]}"; do sc_note "s3api head-object $(jq -r --arg t "$t" '.loaderRuns[] | select(.target == $t) | .manifest' "$input") (read)"; done
    sc_note "stepfunctions start-execution --name load-<run hex 12>-<UTC time> --input input.json (write)"
    sc_note "stepfunctions describe-execution every ${poll}s until terminal or ${wall} min (read)"
    sc_note "stepfunctions stop-execution at the deadline or on interrupt (write)"
    sc_note "stepfunctions get-execution-history (read) into the evidence directory"
    sc_step "DRY-RUN input.json"
    jq . "$input" | sed 's/^/    /'
    sc_step "DONE mode=dry-run pipeline=load aws_calls=0"
    exit 0
  fi

  [ -n "$approved" ] || sc_die "--execute needs --approved-config-sha256 (the human-approved sha256 of $config)"
  [ "$approved" = "$cfg_sha" ] || sc_die "config sha256 $cfg_sha does not match --approved-config-sha256 $approved"
  command -v aws > /dev/null 2>&1 || sc_die "the AWS CLI is not installed"
  export AWS_PAGER=''
  local -a pargs=()
  [ -z "$profile" ] || pargs=(--profile "$profile")
  awsl() {
    timeout --kill-after=10s "$cli" aws --region "$region" "${pargs[@]}" --output json \
      --cli-connect-timeout 15 --cli-read-timeout "$cli" "$@" | tr -d '\r'
  }

  local stamp evidence ident partition sm_arn name exec_arn status deadline interrupted=0 timed_out=0 errs=0
  stamp="$(date -u +%Y%m%dT%H%M%SZ)"
  evidence="$evidence_root/load-$(sc_run_token "$run_id")/attempt-$stamp"
  [ ! -e "$evidence" ] || sc_die "evidence directory already exists: $evidence"
  mkdir -p -- "$evidence"
  cp -- "$config" "$evidence/run-config.conf"
  cp -- "$input" "$evidence/input.json"
  sc_step "EVIDENCE $evidence"

  sc_step "AWS-IDENTITY"
  ident="$(awsl sts get-caller-identity)" || sc_die "sts get-caller-identity failed"
  [ "$(jq -r '.Account' <<< "$ident")" = "$account" ] || sc_die "caller account $(jq -r '.Account' <<< "$ident") is not EXPECTED_ACCOUNT_ID $account"
  partition="$(jq -r '.Arn | split(":")[1]' <<< "$ident")"
  [[ "$partition" =~ ^aws(-[a-z-]+)?$ ]] || sc_die "cannot read the partition from the caller ARN"
  sm_arn="arn:$partition:states:$region:$account:stateMachine:$sm_name"
  sc_note "account $account partition $partition"

  sc_step "PRECHECK"
  [ "$(awsl stepfunctions describe-state-machine --state-machine-arn "$sm_arn" | jq -r '.status')" = ACTIVE ] ||
    sc_die "state machine $sm_name is not ACTIVE (deploy the Phase 13 Terraform first)"
  local bucket key
  while IFS= read -r manifest; do
    bucket="${manifest#s3://}"; key="${bucket#*/}"; bucket="${bucket%%/*}"
    awsl s3api head-object --bucket "$bucket" --key "$key" --expected-bucket-owner "$account" > /dev/null ||
      sc_die "load manifest $manifest is not readable; the Spark run did not export it"
    sc_note "present  $manifest"
  done < <(jq -r '[.loaderRuns[].manifest] | unique[]' "$input")

  sc_step "SUBMIT"
  name="load-${run_id:7:12}-$stamp"
  if ! exec_arn="$(awsl stepfunctions start-execution --state-machine-arn "$sm_arn" --name "$name" --input "file://$input" | jq -r '.executionArn')"; then
    sc_warn "start-execution failed; retrying once with the same name and input (idempotent)"
    sleep 5
    exec_arn="$(awsl stepfunctions start-execution --state-machine-arn "$sm_arn" --name "$name" --input "file://$input" | jq -r '.executionArn')" ||
      sc_die "start-execution failed twice"
  fi
  [[ "$exec_arn" == arn:*:states:*:execution:"$sm_name":"$name" ]] || sc_die "unexpected execution ARN '$exec_arn'"
  printf '%s\n' "$exec_arn" > "$evidence/execution-arn.txt"
  sc_note "execution $exec_arn"

  stop_execution() {
    sc_step "STOP execution ($1)"
    awsl stepfunctions stop-execution --execution-arn "$exec_arn" --error ScholarChainClientStop --cause "$1" > /dev/null ||
      sc_warn "stop-execution failed; the state machine timeout still bounds the run"
  }
  trap 'interrupted=1' INT TERM
  sc_step "WAIT deadline=${wall}m poll=${poll}s"
  deadline=$(($(date +%s) + wall * 60))
  local last=''
  while :; do
    if status="$(awsl stepfunctions describe-execution --execution-arn "$exec_arn" | jq -r '.status')"; then errs=0; else status=POLL-ERROR; errs=$((errs + 1)); fi
    [ "$status" = "$last" ] || { sc_step "EXECUTION $status"; last="$status"; }
    case "$status" in SUCCEEDED | FAILED | TIMED_OUT | ABORTED) break ;; esac
    if [ "$interrupted" = 1 ]; then stop_execution "interrupted by the operator"; break; fi
    if [ "$errs" -ge 5 ] || [ "$(date +%s)" -ge "$deadline" ]; then timed_out=1; stop_execution "client wall-clock bound ${wall} min"; break; fi
    sleep "$poll"
  done
  trap - INT TERM

  sc_step "COLLECT"
  awsl stepfunctions describe-execution --execution-arn "$exec_arn" > "$evidence/execution.json" || sc_warn "describe-execution failed"
  awsl stepfunctions get-execution-history --execution-arn "$exec_arn" --max-items 1000 > "$evidence/history.json" || sc_warn "get-execution-history failed"
  status="$(jq -r '.status // "UNKNOWN"' "$evidence/execution.json" 2> /dev/null || echo UNKNOWN)"
  {
    printf 'schema=scholarchain-serving-load-run-v1\n'
    printf 'runId=%s\nsnapshot=%s\nsparkRunDir=%s\ntargets=%s\n' "$run_id" "$snapshot" "$run_dir" "$targets"
    printf 'manifests=%s\n' "$(jq -r '[.loaderRuns[].manifest] | unique | join(",")' "$input")"
    printf 'gitSha=%s\nconfigFileSha256=%s\nregion=%s\naccount=%s\nenvironment=%s\n' "$SC_GIT_SHA" "$cfg_sha" "$region" "$account" "$env"
    printf 'stateMachine=%s\nexecutionArn=%s\nstatus=%s\nstartDate=%s\nstopDate=%s\n' "$sm_arn" "$exec_arn" "$status" \
      "$(jq -r '.startDate // ""' "$evidence/execution.json" 2> /dev/null)" "$(jq -r '.stopDate // ""' "$evidence/execution.json" 2> /dev/null)"
    printf 'timedOut=%s\ninterrupted=%s\n' "$timed_out" "$interrupted"
  } > "$evidence/run-summary.txt"
  sc_step "SUMMARY"
  sed 's/^/    /' "$evidence/run-summary.txt"
  if [ "$interrupted" = 1 ]; then sc_step "DONE rc=130 (interrupted)"; exit 130; fi
  if [ "$timed_out" = 1 ]; then sc_step "DONE rc=124 (wall-clock bound reached)"; exit 124; fi
  if [ "$status" = SUCCEEDED ]; then sc_step "DONE rc=0 status=SUCCEEDED"; exit 0; fi
  sc_step "DONE rc=1 status=$status"
  exit 1
}
