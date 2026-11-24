#!/usr/bin/env bash
# run.sh - shared runner for local, AWS-free evaluation experiments (Phase 16, human decision D1).
# Owner: experiment-engineer (experiments/**). Contract: experiments/README.md section 9.
#
# USAGE
#   bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]
#   Default is a dry run: every precheck runs, the plan is printed, nothing is created.
#   Run it from WSL Ubuntu (the Windows checkout's Git for Windows reports long raw paths as
#   deleted, which the clean-tree check would refuse).
#
# STEPS (each prints '::step:: [eval-run] NAME', then '::ok::' or '::fail:: ... code=<n> <reason>')
#   PRECHECK-TOOLS     bash 4+, jq 1.6+, git, python3, sha256sum, timeout, timedatectl
#   KIND               only kind "evaluation" runs; "not-evaluated" has no run (refused)
#   VALIDATE-MANIFEST  validate-experiment-manifest.sh --phase NN --check-repo <manifest>; any
#                      non-zero exit refuses, with the validator's code and ERROR lines
#   LIMITS             local runner: every budget limit 0 except durationCapMinutes and
#                      maxConcurrency, costBoundUsd and costEstimateUsd "0.00"
#   BIND-TOOLS         the approval binds the tools: nothing under experiments/_eval/** or
#                      experiments/<id>/** may differ from code.commitSha except manifest.json,
#                      runs/** and derived/**; experiments/<id>/tools/driver.sh must be listed in
#                      code.loadGeneratorPaths
#   CLOCK              timedatectl NTPSynchronized=yes (law 1)
#   VERIFY-INPUTS      every repo: dataset input with a sha256 equals its blob at HEAD; every row of
#                      experiments/<id>/expected-inputs.tsv (when present) equals its pin
#                      (lib/inputs.py; roots from SCHOLARCHAIN_LOCAL_RUNS_ROOT, SCHOLARCHAIN_EVIDENCE_ROOT)
#   RESOLVE-OUTPUTS    run ID <id>.<startedAt compact>.<h12>, h12 = first 12 hex of sha256 of
#                      "scholarchain-experiment-run-v1\n<manifest sha256>\n<HEAD>\n<startedAt>\n";
#                      the run directory must not exist, and the raw template must resolve to
#                      experiments/<id>/runs/<runId>/raw/
#   RUN-START          creates the run directory (mkdir, never -p on it), writes raw/run-start.json,
#                      raw/manifest.json (byte copy) and raw/inputs.tsv, each write-once (noclobber)
#   EXECUTE            bash experiments/<id>/tools/driver.sh under timeout durationCapMinutes, with
#                      AWS disabled (credentials unset, config files /dev/null, an 'aws' shim that
#                      fails and is recorded); stdout and stderr are kept, local roots replaced by
#                      tokens; the driver writes only raw/results/
#   RUN-RECORD         raw/run-record.json from the EXIT trap, whatever the outcome; a raw file that
#                      holds a local absolute path is a failure (never edited)
#   SEAL               raw/SHA256SUMS over every other file in raw/, then raw/ is made read-only;
#                      the scratch directory is removed
#   The last line is always 'DONE status=PASSED|FAILED|REFUSED|TIMED-OUT|ABORTED run_id=<id or none> exit=<n>'.
#
# EXIT CODES: 0 dry run passed or run succeeded; 1 run failed; 2 refused before RUN-START (nothing
#   created); 3 duration cap reached; 4 aborted by INT or TERM.
#
# ENVIRONMENT (names only)
#   SCHOLARCHAIN_LOCAL_RUNS_ROOT, SCHOLARCHAIN_EVIDENCE_ROOT  input roots (when expected-inputs.tsv uses them)
#   EVAL_SCRATCH_ROOT     parent of the per-run scratch directory, outside the repository
#                         (default $HOME/scholarchain-runs/eval-scratch)
#   EVAL_TIMEOUT_SECONDS  TEST USE: lowers the timeout below the cap (never raises it); recorded
# There is no option that raises a limit. The runner never edits the manifest, the gate or a raw file.
set -euo pipefail

TAG='[eval-run]'
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
VALIDATOR="$REPO/experiments/_contract/validate-experiment-manifest.sh"
LIBDIR="$HERE/lib"
RUN_ID_DOMAIN='scholarchain-experiment-run-v1'
RECORD_VERSION='scholarchain-eval-run-record-v1'

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }
step() { STEP="$1"; printf '::step:: %s %s\n' "$TAG" "$1"; }
okay() { printf '::ok:: %s %s %s\n' "$TAG" "$STEP" "${1:-}"; }
refuse() {
  printf '::fail:: %s %s code=%s %s\n' "$TAG" "$STEP" "$1" "$2" >&2
  printf 'DONE status=REFUSED run_id=none exit=2\n'
  exit 2
}

manifest_arg=''
phase=''
execute=0
STEP=ARGS
while [ "$#" -gt 0 ]; do
  case "$1" in
    --manifest) [ "$#" -ge 2 ] || refuse 2 "--manifest needs a value"; manifest_arg="$2"; shift 2 ;;
    --phase) [ "$#" -ge 2 ] || refuse 2 "--phase needs a value"; phase="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    -h | --help) usage; exit 0 ;;
    *) refuse 2 "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$manifest_arg" ] || refuse 2 "--manifest experiments/<id>/manifest.json is required"
[[ "$phase" =~ ^[0-9]{2}$ ]] || refuse 2 "--phase NN (two digits) is required"
manifest_rel="${manifest_arg#./}"
[[ "$manifest_rel" =~ ^experiments/([a-z][a-z0-9-]{2,63})/manifest\.json$ ]] ||
  refuse 2 "the manifest must be given as experiments/<id>/manifest.json relative to the repository root"
exp_id="${BASH_REMATCH[1]}"
manifest="$REPO/$manifest_rel"
[ -f "$manifest" ] || refuse 2 "manifest not found: $manifest_rel"

# ------------------------------------------------------------------ PRECHECK-TOOLS
step PRECHECK-TOOLS
[ "${BASH_VERSINFO[0]}" -ge 4 ] || refuse 2 "bash 4 or later is required"
for t in jq git python3 sha256sum timeout timedatectl find sort date; do
  command -v "$t" > /dev/null 2>&1 || refuse 2 "'$t' is not installed"
done
jqv="$(jq --version 2> /dev/null || true)"
[[ "$jqv" =~ ^jq-1\.([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge 6 ] || refuse 2 "jq 1.6 or later is required, found '$jqv'"
okay "bash=${BASH_VERSION%%(*} $jqv"

# ------------------------------------------------------------------ KIND
step KIND
kind="$(jq -r '.kind // empty' "$manifest" 2> /dev/null || true)"
case "$kind" in
  evaluation) okay "kind=evaluation" ;;
  not-evaluated) refuse 2 "kind not-evaluated records an evaluation that is not run; there is nothing to execute" ;;
  *) refuse 2 "this runner executes only kind evaluation, got '${kind:-<none>}' (use scripts/run-experiment.sh for cloud kinds)" ;;
esac

# ------------------------------------------------------------------ VALIDATE-MANIFEST
step VALIDATE-MANIFEST
vrc=0
vout="$(cd "$REPO" && bash "$VALIDATOR" --phase "$phase" --check-repo "$manifest_rel" 2>&1)" || vrc=$?
if [ "$vrc" != 0 ]; then
  printf '%s\n' "$vout" | grep -E '^ERROR ' >&2 || true
  refuse "$vrc" "validate-experiment-manifest.sh --phase $phase --check-repo exited $vrc"
fi
msha="$(bash "$VALIDATOR" --checksum "$manifest")"
okay "$(printf '%s' "$vout" | tail -n 1)"

# ------------------------------------------------------------------ LIMITS
step LIMITS
lim_errs="$(jq -r '.limits as $l
  | (["emrMaxCapacityUnits", "ecsMaxTasks", "requestBudget", "modelCallBudget", "tokenBudget", "maxRetries"][]
     | select($l[.] != 0) | "limits.\(.)=\($l[.]) (must be 0)"),
    (["costBoundUsd", "costEstimateUsd"][] | select($l[.] != "0.00") | "limits.\(.)=\($l[.]) (must be 0.00)"),
    (if .workload.judge.callsPerItem != 0 then "workload.judge.callsPerItem must be 0 (no model calls)" else empty end)' "$manifest")"
[ -z "$lim_errs" ] || refuse 13 "the local runner makes no cloud or model call, so: $(printf '%s' "$lim_errs" | tr '\n' ';')"
cap_min="$(jq -r .limits.durationCapMinutes "$manifest")"
timeout_s=$((cap_min * 60))
if [ -n "${EVAL_TIMEOUT_SECONDS:-}" ]; then
  [[ "$EVAL_TIMEOUT_SECONDS" =~ ^[1-9][0-9]*$ ]] || refuse 2 "EVAL_TIMEOUT_SECONDS must be a positive integer"
  [ "$EVAL_TIMEOUT_SECONDS" -lt "$timeout_s" ] && timeout_s="$EVAL_TIMEOUT_SECONDS"
fi
okay "durationCapMinutes=$cap_min timeoutSeconds=$timeout_s cost=0.00 modelCalls=0"

# ------------------------------------------------------------------ BIND-TOOLS
step BIND-TOOLS
commit="$(jq -r .code.commitSha "$manifest")"
head_sha="$(git -C "$REPO" rev-parse HEAD)"
changed="$(git -C "$REPO" diff --no-renames --name-only "$commit" "$head_sha" -- experiments/_eval "experiments/$exp_id")"
drift="$(printf '%s\n' "$changed" | grep -v '^$' |
  grep -vE "^experiments/$exp_id/(manifest\.json|runs/.*|derived/.*)$" | head -n 20 || true)"
[ -z "$drift" ] || refuse 30 "tools or pinned inputs changed after code.commitSha $commit (the approval binds them): $(printf '%s' "$drift" | tr '\n' ' ')"
driver_rel="experiments/$exp_id/tools/driver.sh"
jq -e --arg d "$driver_rel" '.code.loadGeneratorPaths | index([$d])' "$manifest" > /dev/null ||
  refuse 13 "code.loadGeneratorPaths must list $driver_rel"
[ -f "$REPO/$driver_rel" ] || refuse 32 "$driver_rel not found"
okay "commitSha=$commit head=$head_sha"

# ------------------------------------------------------------------ CLOCK
step CLOCK
sync="$(timedatectl show -p NTPSynchronized --value 2> /dev/null || true)"
[ "$sync" = yes ] || refuse 2 "the clock is not NTP-synchronized (timedatectl NTPSynchronized=${sync:-unknown}); law 1 requires synchronized UTC times"
okay "timedatectl NTPSynchronized=yes"

# ------------------------------------------------------------------ VERIFY-INPUTS
step VERIFY-INPUTS
inerr=''
while IFS=$'\t' read -r iname ipath isha; do
  [ -n "$ipath" ] || continue
  got="$(git -C "$REPO" cat-file blob "HEAD:$ipath" 2> /dev/null | sha256sum | cut -c1-64)"
  [ "$got" = "$isha" ] || inerr="$inerr dataset.inputs $iname: $ipath has sha256 $got at HEAD, pinned $isha;"
done < <(jq -r '.dataset.inputs[] | select(.sha256 and (.source | startswith("repo:"))) | [.name, (.source | ltrimstr("repo:")), .sha256] | @tsv' "$manifest")
[ -z "$inerr" ] || refuse 2 "$inerr"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
expected="$REPO/experiments/$exp_id/expected-inputs.tsv"
if [ -f "$expected" ]; then
  irc=0
  ierr="$(python3 "$LIBDIR/inputs.py" verify --tsv "$expected" --repo "$REPO" --out "$work/inputs.tsv" 2>&1)" || irc=$?
  [ "$irc" = 0 ] || refuse 2 "pinned inputs do not verify: $(printf '%s' "$ierr" | tr '\n' ' ')"
  n_inputs="$(($(wc -l < "$work/inputs.tsv") - 1))"
else
  printf 'name\troot\tpath\ttype\texpectedSha256\tactualSha256\tfiles\tbytes\tstatus\n' > "$work/inputs.tsv"
  n_inputs=0
fi
okay "$n_inputs pinned input(s) verified"

# ------------------------------------------------------------------ RESOLVE-OUTPUTS
step RESOLVE-OUTPUTS
started="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
[[ "$started" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || refuse 2 "date printed '$started'"
compact="$(printf '%s' "$started" | tr -d ':-')"
h12="$(printf '%s\n%s\n%s\n%s\n' "$RUN_ID_DOMAIN" "$msha" "$head_sha" "$started" | sha256sum | cut -c1-12)"
run_id="$exp_id.$compact.$h12"
raw_rel="$(jq -r .outputs.rawResults.localPathTemplate "$manifest")"
raw_rel="${raw_rel//\$\{RUN_ID\}/$run_id}"
[ "$raw_rel" = "experiments/$exp_id/runs/$run_id/raw/" ] ||
  refuse 13 "outputs.rawResults.localPathTemplate must resolve to experiments/$exp_id/runs/$run_id/raw/, got $raw_rel"
run_dir="$REPO/experiments/$exp_id/runs/$run_id"
[ ! -e "$run_dir" ] || refuse 2 "run directory experiments/$exp_id/runs/$run_id exists; a rerun is a new run ID"
okay "run_id=$run_id"

if [ "$execute" = 0 ]; then
  printf 'PLAN experiment=%s kind=%s manifestSha256=%s commitSha=%s head=%s\n' "$exp_id" "$kind" "$msha" "$commit" "$head_sha"
  printf 'PLAN driver=%s timeoutSeconds=%s inputs=%s raw=%s (run ID fixed at --execute time)\n' "$driver_rel" "$timeout_s" "$n_inputs" "$raw_rel"
  printf 'DONE status=PASSED run_id=none exit=0\n'
  exit 0
fi

# ------------------------------------------------------------------ RUN-START
step RUN-START
mkdir -p -- "$REPO/experiments/$exp_id/runs"
mkdir -- "$run_dir" || refuse 2 "could not create $run_dir (it appeared concurrently?)"
raw="$run_dir/raw"
mkdir -- "$raw" "$raw/results"
scratch_root="${EVAL_SCRATCH_ROOT:-$HOME/scholarchain-runs/eval-scratch}"
case "$scratch_root" in /*) ;; *) scratch_root="$HOME/scholarchain-runs/eval-scratch" ;; esac
mkdir -p -- "$scratch_root"
scratch="$(mktemp -d "$scratch_root/$run_id.XXXXXX")"
case "$scratch/" in "$REPO"/*) rm -rf -- "$scratch"; refuse 2 "EVAL_SCRATCH_ROOT must be outside the repository" ;; esac

gate_rel="docs/agent-runs/phase-$phase/human-gate.md"
gate_blob="$(git -C "$REPO" rev-parse "HEAD:$gate_rel")"
approval="$(jq -c --arg g "$gate_rel" --arg b "$gate_blob" '{phase: .approval.phase, approver: .approval.approver,
  approvedOn: .approval.approvedOn, gateFile: $g, gateFileBlobSha: $b, approvedCostBoundUsd: .limits.costBoundUsd}' "$manifest")"
tool_versions="$(jq -n -c --arg bash "${BASH_VERSION%%(*}" --arg jq "${jqv#jq-}" \
  --arg git "$(git --version | awk '{print $3}')" --arg py "$(python3 -c 'import platform; print(platform.python_version())')" \
  --arg java "$( (java -version 2>&1 || true) | head -n 1 | sed -n 's/.*version "\([^"]*\)".*/\1/p')" \
  --arg runner "$(sha256sum "$HERE/run.sh" | cut -c1-64)" --arg validator "$(sha256sum "$VALIDATOR" | cut -c1-64)" \
  --arg driver "$(sha256sum "$REPO/$driver_rel" | cut -c1-64)" \
  '{bash: $bash, jq: $jq, git: $git, python3: $py, java: (if $java == "" then "none" else $java end),
    runnerSha256: $runner, validatorSha256: $validator, driverSha256: $driver}')"
inputs_sha="$(sha256sum "$work/inputs.tsv" | cut -c1-64)"
base_record() {
  jq -n -S --arg v "$RECORD_VERSION" --arg rt "$1" --arg rid "$run_id" --arg id "$exp_id" --arg kind "$kind" \
    --arg mpath "$manifest_rel" --arg msha "$msha" --argjson approval "$approval" --arg commit "$commit" \
    --arg head "$head_sha" --argjson limits "$(jq -c .limits "$manifest")" --arg snap "$(jq -r .dataset.snapshot "$manifest")" \
    --arg t0 "$started" --arg raw "$raw_rel" --arg isha "$inputs_sha" --argjson n "$n_inputs" --argjson tv "$tool_versions" \
    --arg host "$(uname -sr)" --argjson to "$timeout_s" '{
      schemaVersion: $v, recordType: $rt, runId: $rid, experimentId: $id, kind: $kind,
      manifest: {path: $mpath, sha256: $msha}, approval: $approval,
      code: {commitSha: $commit, headSha: $head, treeClean: true},
      environment: "local", region: "none (local run, no AWS call)", host: $host,
      limitsApplied: $limits, timeoutSecondsApplied: $to, datasetSnapshot: $snap, startedAt: $t0,
      outputs: {rawResults: {localPath: $raw}},
      inputs: {file: "inputs.tsv", sha256: $isha, count: $n},
      toolVersions: $tv, clock: {method: "timedatectl-ntp-synchronized", synchronized: true},
      failures: []}'
}
# wonce <file>: write stdin to a new file; refuses to overwrite (noclobber).
wonce() { (set -o noclobber; cat > "$1"); }
base_record start | wonce "$raw/run-start.json"
wonce "$raw/manifest.json" < "$manifest"
wonce "$raw/inputs.tsv" < "$work/inputs.tsv"
# The driver writes only raw/results/: the start files and raw/ itself are read-only until finalize.
chmod a-w "$raw/run-start.json" "$raw/manifest.json" "$raw/inputs.tsv" "$raw"
# Some file systems ignore chmod (WSL /mnt/c without the drvfs 'metadata' option); the final record
# says whether read-only was enforced, and immutability then rests on the hooks and the commit.
if [ -w "$raw/run-start.json" ]; then ro_enforced=false; else ro_enforced=true; fi
printf 'run_id=%s\n' "$run_id"
okay "raw=$raw_rel"
# Local roots become tokens in the captured driver output (longest value first).
filter=(python3 "$LIBDIR/sanitize.py" filter "scratch=$scratch" "repo=$REPO" "repo-parent=${REPO%/*}" "home=$HOME"
  "runs-root=${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}" "evidence-root=${SCHOLARCHAIN_EVIDENCE_ROOT:-}")

# ------------------------------------------------------------------ EXECUTE (and the EXIT trap)
outcome=failed
reason='the run ended before the driver finished'
code=1
aborted=0
rc=0
failures_json='[]'
add_failure() {
  failures_json="$(jq -c --arg at "$(date -u +%Y-%m-%dT%H:%M:%SZ)" --arg s "$1" --arg m "$2" '. + [{at: $at, step: $s, message: $m}]' <<< "$failures_json")"
}
finalize() {
  local ended dur files hits roots
  trap - EXIT INT TERM
  set +e
  step RUN-RECORD
  chmod u+w "$raw"
  for s in stdout stderr; do
    [ -f "$work/driver-$s.txt" ] || : > "$work/driver-$s.txt"
    "${filter[@]}" < "$work/driver-$s.txt" | wonce "$raw/driver-$s.txt"
  done
  if [ -f "$raw/results/driver-failures.tsv" ]; then
    while IFS=$'\t' read -r fat fstep fmsg; do
      [ -n "$fmsg" ] || continue
      failures_json="$(jq -c --arg at "$fat" --arg s "$fstep" --arg m "$fmsg" '. + [{at: $at, step: $s, message: $m}]' <<< "$failures_json")"
    done < "$raw/results/driver-failures.tsv"
  fi
  if [ -f "$scratch/aws-shim-invoked" ]; then
    add_failure EXECUTE "the driver invoked the aws CLI (disabled in evaluation runs): $(head -c 300 "$scratch/aws-shim-invoked" | tr '\n' ' ')"
    [ "$outcome" = succeeded ] && { outcome=failed; code=1; reason='the driver invoked the aws CLI'; }
  fi
  roots=("$REPO" "${REPO%/*}" "$HOME" "$scratch")
  [ -n "${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}" ] && roots+=("$SCHOLARCHAIN_LOCAL_RUNS_ROOT")
  [ -n "${SCHOLARCHAIN_EVIDENCE_ROOT:-}" ] && roots+=("$SCHOLARCHAIN_EVIDENCE_ROOT")
  hits="$(python3 "$LIBDIR/sanitize.py" scan "$raw" "${roots[@]}")"
  if [ -n "$hits" ]; then
    add_failure RUN-RECORD "raw output holds a local absolute path (left as written, never edited): $(printf '%s' "$hits" | head -n 10 | tr '\n' ' ')"
    [ "$outcome" = succeeded ] && { outcome=failed; code=1; reason='raw output holds a local absolute path'; }
  fi
  if [ "$outcome" != succeeded ] && [ "$(jq length <<< "$failures_json")" = 0 ]; then
    add_failure EXECUTE "$reason"
  fi
  ended="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  dur=$(($(date -u -d "$ended" +%s) - $(date -u -d "$started" +%s)))
  base_record final | jq -S --arg t1 "$ended" --argjson d "$dur" --argjson c "$code" --arg o "$outcome" \
    --arg r "$reason" --argjson f "$failures_json" --argjson drc "$rc" --argjson ro "$ro_enforced" \
    '.endedAt = $t1 | .durationSeconds = $d | .exitStatus = {code: $c, outcome: $o, reason: $r, driverExitCode: $drc}
     | .failures = $f | .seal = {sha256sumsFile: "SHA256SUMS", readOnlyEnforced: $ro}' |
    wonce "$raw/run-record.json"
  okay "outcome=$outcome"
  step SEAL
  (cd "$raw" && find . -type f ! -name SHA256SUMS -printf '%P\n' | LC_ALL=C sort | xargs -d '\n' sha256sum) | wonce "$raw/SHA256SUMS"
  files="$(wc -l < "$raw/SHA256SUMS")"
  chmod -R a-w "$raw"
  rm -rf -- "$scratch" "$work"
  okay "files=$files raw/ read-only, scratch removed"
  case "$outcome" in
    succeeded) printf 'DONE status=PASSED run_id=%s exit=0\n' "$run_id" ;;
    timed-out) printf 'DONE status=TIMED-OUT run_id=%s exit=3\n' "$run_id" ;;
    aborted) printf 'DONE status=ABORTED run_id=%s exit=4\n' "$run_id" ;;
    *) printf 'DONE status=FAILED run_id=%s exit=1\n' "$run_id" ;;
  esac
  exit "$code"
}
on_signal() { aborted=1; outcome=aborted; code=4; reason="aborted by signal $1"; add_failure EXECUTE "$reason"; finalize; }
trap finalize EXIT
trap 'on_signal INT' INT
trap 'on_signal TERM' TERM

step EXECUTE
shim="$scratch/shim"
mkdir -- "$shim" "$scratch/work"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "aws $*" >> %q\necho "aws is disabled in evaluation runs" >&2\nexit 97\n' \
  "$scratch/aws-shim-invoked" > "$shim/aws"
chmod +x "$shim/aws"
set +e
# Output goes to files outside raw/ first; finalize writes the sanitized copies into raw/.
(
  cd "$REPO" &&
    exec env -u AWS_PROFILE -u AWS_DEFAULT_PROFILE -u AWS_ACCESS_KEY_ID -u AWS_SECRET_ACCESS_KEY -u AWS_SESSION_TOKEN \
      AWS_CONFIG_FILE=/dev/null AWS_SHARED_CREDENTIALS_FILE=/dev/null AWS_EC2_METADATA_DISABLED=true \
      PATH="$shim:$PATH" EVAL_REPO="$REPO" EVAL_RAW="$raw" EVAL_RESULTS="$raw/results" EVAL_SCRATCH="$scratch/work" \
      EVAL_RUN_ID="$run_id" EVAL_EXPERIMENT_ID="$exp_id" EVAL_MANIFEST="$manifest" EVAL_COMMIT="$commit" \
      EVAL_HEAD="$head_sha" EVAL_STARTED_AT="$started" EVAL_INPUTS="$raw/inputs.tsv" \
      EVAL_FAILURES="$raw/results/driver-failures.tsv" EVAL_LIB="$LIBDIR" \
      timeout --signal=TERM --kill-after=30 "$timeout_s" bash "$REPO/$driver_rel"
) > "$work/driver-stdout.txt" 2> "$work/driver-stderr.txt"
rc=$?
set -e
if [ "$aborted" = 1 ]; then :
elif [ "$rc" = 0 ]; then outcome=succeeded; code=0; reason='the driver exited 0'
elif [ "$rc" = 124 ] || [ "$rc" = 137 ]; then outcome=timed-out; code=3; reason="the driver reached the timeout of $timeout_s s"; add_failure EXECUTE "$reason"
else outcome=failed; code=1; reason="the driver exited $rc"; add_failure EXECUTE "$reason (see driver-stderr.txt)"
fi
okay "driver exit=$rc outcome=$outcome"
exit "$code"
