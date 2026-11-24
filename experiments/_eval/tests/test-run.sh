#!/usr/bin/env bash
# test-run.sh - AWS-free tests of experiments/_eval/run.sh and its lib/ helpers, in throwaway git
# repositories under mktemp -d (never this checkout). Owner: experiment-engineer.
# Needs bash 4+, jq 1.6+, git, python3, sha256sum, timeout, GNU coreutils and find.
# USAGE: bash experiments/_eval/tests/test-run.sh   (exit 0 = every case passed)
# Output: 'PASS <name>' or 'FAIL <name>: <detail>', then 'DONE status=PASSED|FAILED passed=N failed=M'.
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
t="$(mktemp -d)"
trap 'chmod -R u+w "$t" 2>/dev/null || true; rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

# ------------------------------------------------------------------ lib/inputs.py digests
d="$t/tree"
mkdir -p "$d/b/c" "$d/a"
printf 'one\n' > "$d/a/x.txt"; printf 'two\n' > "$d/b/c/y.bin"; printf 'crc\n' > "$d/b/.y.bin.crc"; printf 'z\n' > "$d/Z"
expect_tree="$(cd "$d" && find . -type f ! -name '.*' -printf '%P\n' | LC_ALL=C sort |
  while IFS= read -r f; do printf '%s %s %s\n' "$(sha256sum "$f" | cut -c1-64)" "$(stat -c %s "$f")" "$f"; done | sha256sum | cut -c1-64)"
got="$(python3 "$src/experiments/_eval/lib/inputs.py" digest "$d" | awk '{print $2}')"
check "inputs.py tree digest equals the sc_collect_tree formula (dot files skipped, byte order)" '[ "$got" = "$expect_tree" ]'
expect_list="$(cd "$d" && find . -type f | LC_ALL=C sort | xargs -d '\n' sha256sum | sha256sum | cut -c1-64)"
got="$(python3 "$src/experiments/_eval/lib/inputs.py" digest "$d" --as tree-sha256sum | awk '{print $2}')"
check "inputs.py tree-sha256sum equals find|sort|sha256sum (dot files included)" '[ "$got" = "$expect_list" ]'
printf 'changed\n' > "$d/a/x.txt"
got="$(python3 "$src/experiments/_eval/lib/inputs.py" digest "$d" | awk '{print $2}')"
check "inputs.py tree digest changes when one file changes" '[ "$got" != "$expect_tree" ]'
out="$(printf 'a /h/u/scratch/x and /h/u/y\n' | python3 "$src/experiments/_eval/lib/sanitize.py" filter home=/h/u scratch=/h/u/scratch)"
check "sanitize.py filter replaces the longest value first" '[ "$out" = "a <scratch>/x and <home>/y" ]'

# ------------------------------------------------------------------ throwaway repository
r="$t/repo"
runs_root="$t/runs-root"
mkdir -p "$r/experiments" "$r/datasets" "$r/docs/agent-runs/phase-16" "$runs_root/tree-a/sub" "$t/stub" "$t/scratch"
cp -R "$src/experiments/_contract" "$src/experiments/_eval" "$r/experiments/"
rm -rf "$r/experiments/_eval/tests"
printf 'manifest_version: 1\n' > "$r/datasets/dataset-manifest.yaml"
printf 'alpha\n' > "$runs_root/tree-a/sub/part-00000"
printf 'beta\n' > "$runs_root/tree-a/part-00001"
export SCHOLARCHAIN_LOCAL_RUNS_ROOT="$runs_root"
export EVAL_SCRATCH_ROOT="$t/scratch"
tree_sha="$(python3 "$src/experiments/_eval/lib/inputs.py" digest "$runs_root/tree-a" | awk '{print $2}')"

# Stubs first on PATH: timedatectl (DEMO_CLOCK) and date (DEMO_FIXED_TIME for the start time only).
cat > "$t/stub/timedatectl" << 'EOF'
#!/usr/bin/env bash
echo "${DEMO_CLOCK:-yes}"
EOF
cat > "$t/stub/date" << 'EOF'
#!/usr/bin/env bash
if [ -n "${DEMO_FIXED_TIME:-}" ] && [ "$*" = "-u +%Y-%m-%dT%H:%M:%SZ" ]; then echo "$DEMO_FIXED_TIME"; exit 0; fi
exec /bin/date "$@"
EOF
chmod +x "$t/stub/timedatectl" "$t/stub/date"
export PATH="$t/stub:$PATH"

# demo experiment: the driver's behaviour is chosen by DEMO_MODE.
mk_experiment() {
  local id="$1"
  mkdir -p "$r/experiments/$id/tools"
  cat > "$r/experiments/$id/tools/driver.sh" << 'EOF'
#!/usr/bin/env bash
set -euo pipefail
case "${DEMO_MODE:-ok}" in
  ok) printf 'result from %s\n' "$EVAL_RUN_ID" > "$EVAL_RESULTS/out.txt"; echo "driver ran in $EVAL_REPO" ;;
  fail) printf '%s\tDEMO\tthe demo driver failed on purpose\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >> "$EVAL_FAILURES"; exit 3 ;;
  sleep) sleep 30 ;;
  aws) aws sts get-caller-identity || true ;;
  leak) printf 'path %s\n' "$EVAL_REPO" > "$EVAL_RESULTS/leak.txt" ;;
  overwrite) printf 'forged\n' > "$EVAL_RAW/run-start.json" ;;
  replace) rm -f "$EVAL_RAW/run-start.json" ;;
  env) env | grep -E '^AWS_' | sort > "$EVAL_RESULTS/aws-env.txt" ;;
esac
EOF
  printf 'name\troot\tpath\ttype\tsha256\tnote\ntree-a\truns\ttree-a\ttree\t%s\tdemo tree\n' "$tree_sha" > "$r/experiments/$id/expected-inputs.tsv"
}
mk_experiment eval-demo
mk_experiment eval-pending
mk_experiment eval-costly
git -C "$r" init -q
g() { git -C "$r" -c user.name=t -c user.email=t@t.invalid -c commit.gpgsign=false "$@"; }
g add -A && g commit -q -m tools
tools_sha="$(g rev-parse HEAD)"
V="$r/experiments/_contract/validate-experiment-manifest.sh"
base_manifest() {
  jq -S --arg id "$1" --arg c "$tools_sha" '
    .experimentId = $id | .kind = "evaluation" | .title = "demo evaluation"
    | .limits = {emrMaxCapacityUnits: 0, ecsMaxTasks: 0, maxConcurrency: 1, durationCapMinutes: 5,
                 requestBudget: 0, modelCallBudget: 0, tokenBudget: 0, maxRetries: 0, costBoundUsd: "0.00", costEstimateUsd: "0.00"}
    | .metrics = [{name: "demo", unit: "count", source: "evaluator", statistics: ["value"], description: "demo"}]
    | .code = {commitSha: $c, loadGeneratorPaths: ["experiments/\($id)/tools/driver.sh"]}
    | .dataset.inputs = [{name: "expected-inputs", source: "repo:experiments/\($id)/expected-inputs.tsv"}]
    | .workload = {suitePath: "experiments/\($id)/expected-inputs.tsv", itemCount: 1, judge: {kind: "deterministic", callsPerItem: 0}}
    | .outputs.metrics.cloudwatchNamespaces = []
    | .outputs.rawResults.localPathTemplate = "experiments/\($id)/runs/${RUN_ID}/raw/"
    | .outputs.metrics.localPathTemplate = "experiments/\($id)/runs/${RUN_ID}/raw/metrics/"
    | .outputs.derivedPath = "experiments/\($id)/derived/" | .approval = {status: "pending"}' \
    "$src/experiments/_contract/examples/query-load.pending.json"
}
gate_lines=''
approve() { # approve <id> <manifest file> <cost>
  local sha
  sha="$(bash "$V" --checksum "$2")"
  jq -S --arg s "$sha" '.approval = {status: "approved", approver: "salwa", approvedOn: "2026-11-23", phase: "phase-16", manifestSha256: $s}' "$2" > "$2.tmp"
  mv "$2.tmp" "$2"
  gate_lines="$gate_lines- \`EXPERIMENT-APPROVED experiment_id=$1 manifest_sha256=$sha approver=salwa approved_on=2026-11-23 cost_bound_usd=$3\`
"
}
base_manifest eval-demo > "$r/experiments/eval-demo/manifest.json"
approve eval-demo "$r/experiments/eval-demo/manifest.json" 0.00
base_manifest eval-pending > "$r/experiments/eval-pending/manifest.json"
base_manifest eval-costly | jq -S '.limits.costBoundUsd = "1.00"' > "$r/experiments/eval-costly/manifest.json"
approve eval-costly "$r/experiments/eval-costly/manifest.json" 1.00
mkdir -p "$r/experiments/eval-skipped"
jq -S --arg c "$tools_sha" '.experimentId = "eval-skipped" | .code.commitSha = $c
  | .outputs.rawResults.localPathTemplate = "experiments/eval-skipped/runs/${RUN_ID}/raw/"
  | .outputs.metrics.localPathTemplate = "experiments/eval-skipped/runs/${RUN_ID}/raw/metrics/"
  | .outputs.derivedPath = "experiments/eval-skipped/derived/" | .workload.inventory = []' \
  "$src/experiments/_contract/tests/fixtures/ok-not-evaluated.json" > "$r/experiments/eval-skipped/manifest.json"
printf '# Phase 16 human gate (TEST FIXTURE)\n\n%s' "$gate_lines" > "$r/docs/agent-runs/phase-16/human-gate.md"
g add -A && g commit -q -m "manifests and approvals"

# run_case <name> <expected exit> <expected substring> <manifest id> [--execute]
run_case() {
  local name="$1" want="$2" sub="$3" id="$4" rc=0
  shift 4
  out="$(cd "$r" && bash experiments/_eval/run.sh --manifest "experiments/$id/manifest.json" --phase 16 "$@" 2>&1)" || rc=$?
  if [ "$rc" != "$want" ]; then flunk "$name" "exit $rc, expected $want; $(printf '%s' "$out" | grep -E 'fail|DONE|ERROR' | head -n 4 | tr '\n' ' ')"
  elif ! printf '%s' "$out" | grep -qF -- "$sub"; then flunk "$name" "exit $rc but output lacks '$sub'; $(printf '%s' "$out" | tail -n 3 | tr '\n' ' ')"
  else pass "$name"; fi
}
last_run() { ls -1 "$r/experiments/$1/runs" 2> /dev/null | LC_ALL=C sort | tail -n 1; }
# The human commits each run's raw/ before the next run (the next run needs a clean tree).
commit_raw() { g add -A && g commit -q -m "raw $1"; }

# ------------------------------------------------------------------ refusals before RUN-START (exit 2, nothing created)
run_case "dry run passes every precheck and creates nothing" 0 "DONE status=PASSED run_id=none exit=0" eval-demo
check "dry run created no run directory" '[ ! -e "$r/experiments/eval-demo/runs" ]'
run_case "pending manifest is refused with the validator code 20" 2 "exited 20" eval-pending --execute
run_case "not-evaluated manifest has no run" 2 "nothing to execute" eval-skipped --execute
run_case "non-zero cost bound is refused by the local runner" 2 "limits.costBoundUsd=1.00" eval-costly --execute
printf 'x\n' > "$r/untracked.txt"
run_case "untracked file: dirty tree refused (validator 31)" 2 "exited 31" eval-demo --execute
rm -f "$r/untracked.txt"
DEMO_CLOCK=no run_case "unsynchronized clock is refused (law 1)" 2 "not NTP-synchronized" eval-demo --execute
printf 'tampered\n' > "$runs_root/tree-a/part-00001"
run_case "pinned input tree changed: refused" 2 "pinned inputs do not verify" eval-demo --execute
printf 'beta\n' > "$runs_root/tree-a/part-00001"
mv "$runs_root/tree-a" "$runs_root/tree-moved"
run_case "pinned input tree missing: refused" 2 "unavailable" eval-demo --execute
mv "$runs_root/tree-moved" "$runs_root/tree-a"
( unset SCHOLARCHAIN_LOCAL_RUNS_ROOT; run_case "runs root not set: refused" 2 "SCHOLARCHAIN_LOCAL_RUNS_ROOT is not set" eval-demo --execute; printf '%s %s\n' "$passed" "$failed" > "$t/sub.counts" )
read -r passed failed < "$t/sub.counts"
printf '# changed after approval\n' >> "$r/experiments/eval-demo/tools/driver.sh"
g add -A && g commit -q -m "driver changed after approval"
run_case "driver changed after code.commitSha: refused (the approval binds the tools)" 2 "changed after code.commitSha" eval-demo --execute
g revert --no-edit HEAD > /dev/null
run_case "driver restored to the approved content: dry run passes" 0 "DONE status=PASSED" eval-demo
check "no refusal created a run directory" '[ ! -e "$r/experiments/eval-demo/runs" ]'

# ------------------------------------------------------------------ a successful run
run_case "execute: the run succeeds" 0 "DONE status=PASSED run_id=eval-demo." eval-demo --execute
rid="$(last_run eval-demo)"
raw="$r/experiments/eval-demo/runs/$rid/raw"
check "raw holds the start and final records, the manifest copy, inputs, driver output, SHA256SUMS" \
  '[ -f "$raw/run-start.json" ] && [ -f "$raw/run-record.json" ] && [ -f "$raw/manifest.json" ] && [ -f "$raw/inputs.tsv" ] && [ -f "$raw/driver-stdout.txt" ] && [ -f "$raw/results/out.txt" ] && [ -f "$raw/SHA256SUMS" ]'
check "SHA256SUMS verifies every other raw file" '(cd "$raw" && sha256sum -c --quiet SHA256SUMS) && [ "$(wc -l < "$raw/SHA256SUMS")" = "$(cd "$raw" && find . -type f ! -name SHA256SUMS | wc -l)" ]'
check "raw/ is read-only after the seal, and the record says so" '[ -z "$(find "$raw" -perm -u+w -print -quit)" ] && jq -e ".seal.readOnlyEnforced == true" "$raw/run-record.json" > /dev/null'
check "the manifest copy is byte-identical" 'cmp -s "$raw/manifest.json" "$r/experiments/eval-demo/manifest.json"'
msha="$(bash "$V" --checksum "$r/experiments/eval-demo/manifest.json")"
t0="$(jq -r .startedAt "$raw/run-record.json")"
hd="$(jq -r .code.headSha "$raw/run-record.json")"
want_rid="eval-demo.$(printf '%s' "$t0" | tr -d ':-').$(printf 'scholarchain-experiment-run-v1\n%s\n%s\n%s\n' "$msha" "$hd" "$t0" | sha256sum | cut -c1-12)"
check "run ID follows the contract formula" '[ "$rid" = "$want_rid" ]'
check "the final record: succeeded, UTC times, duration, commit, limits, no failures" \
  'jq -e --arg c "$tools_sha" ".exitStatus.outcome == \"succeeded\" and .exitStatus.code == 0 and (.startedAt|test(\"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$\")) and (.endedAt|test(\"Z$\")) and .durationSeconds >= 0 and .code.commitSha == \$c and .limitsApplied.costBoundUsd == \"0.00\" and .failures == [] and .clock.synchronized == true and .inputs.count == 1" "$raw/run-record.json" > /dev/null'
check "the start record has no end fields" 'jq -e ".recordType == \"start\" and (has(\"endedAt\")|not) and (has(\"exitStatus\")|not)" "$raw/run-start.json" > /dev/null'
check "inputs.tsv records the verified pin with root token and relative path only" \
  'grep -qP "^tree-a\truns\ttree-a\ttree\t$tree_sha\t$tree_sha\t2\t11\tok$" "$raw/inputs.tsv" && ! grep -qF "$runs_root" "$raw/inputs.tsv"'
check "driver stdout has the repository path replaced by a token" 'grep -qF "driver ran in <repo>" "$raw/driver-stdout.txt" && ! grep -qF "$r" "$raw/driver-stdout.txt"'
check "the scratch directory was removed" '[ -z "$(ls -A "$t/scratch")" ]'
commit_raw ok

# ------------------------------------------------------------------ failing runs stay recorded and sealed
DEMO_MODE=fail run_case "driver exits 3: the run fails (exit 1) and is sealed" 1 "DONE status=FAILED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "failed run: outcome failed, driver failure and exit failure both listed" \
  'jq -e ".exitStatus.outcome == \"failed\" and .exitStatus.driverExitCode == 3 and (.failures|length) == 2 and any(.failures[]; .step == \"DEMO\")" "$raw/run-record.json" > /dev/null && (cd "$raw" && sha256sum -c --quiet SHA256SUMS)'
commit_raw fail
DEMO_MODE=sleep EVAL_TIMEOUT_SECONDS=2 run_case "driver exceeds the timeout: timed-out (exit 3)" 3 "DONE status=TIMED-OUT" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "timed-out run records the lowered timeout and outcome" 'jq -e ".exitStatus.outcome == \"timed-out\" and .exitStatus.code == 3 and .timeoutSecondsApplied == 2" "$raw/run-record.json" > /dev/null'
commit_raw timeout
DEMO_MODE=aws run_case "driver calls the aws CLI: the run fails" 1 "DONE status=FAILED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "aws invocation is recorded as a failure" 'jq -e "any(.failures[]; .message|test(\"invoked the aws CLI\"))" "$raw/run-record.json" > /dev/null'
commit_raw aws
AWS_PROFILE=fake-profile AWS_ACCESS_KEY_ID=AKIAFAKEFAKEFAKEFAKE DEMO_MODE=env run_case "driver environment: run succeeds" 0 "DONE status=PASSED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "the driver sees no AWS profile or key, and AWS config files are /dev/null" \
  '! grep -qE "^AWS_(PROFILE|ACCESS_KEY_ID)=" "$raw/results/aws-env.txt" && grep -qx "AWS_CONFIG_FILE=/dev/null" "$raw/results/aws-env.txt" && grep -qx "AWS_EC2_METADATA_DISABLED=true" "$raw/results/aws-env.txt"'
commit_raw env
DEMO_MODE=leak run_case "driver writes a local absolute path into raw: the run fails" 1 "DONE status=FAILED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "the leak is recorded, and the raw file is kept as written" 'jq -e "any(.failures[]; .message|test(\"local absolute path\"))" "$raw/run-record.json" > /dev/null && grep -qF "$r" "$raw/results/leak.txt"'
commit_raw leak
DEMO_MODE=overwrite run_case "driver tries to overwrite run-start.json: the run fails" 1 "DONE status=FAILED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "run-start.json is unchanged after an overwrite attempt" 'jq -e ".recordType == \"start\"" "$raw/run-start.json" > /dev/null'
commit_raw overwrite
DEMO_MODE=replace run_case "driver tries to delete run-start.json: the run fails" 1 "DONE status=FAILED" eval-demo --execute
raw="$r/experiments/eval-demo/runs/$(last_run eval-demo)/raw"
check "run-start.json survives a delete attempt" '[ -f "$raw/run-start.json" ]'
commit_raw replace

# ------------------------------------------------------------------ an existing run directory is never reused
fixed='2026-11-23T12:00:00Z'
head_now="$(g rev-parse HEAD)"
coll="eval-demo.20261123T120000Z.$(printf 'scholarchain-experiment-run-v1\n%s\n%s\n%s\n' "$msha" "$head_now" "$fixed" | sha256sum | cut -c1-12)"
mkdir "$r/experiments/eval-demo/runs/$coll"
DEMO_FIXED_TIME="$fixed" run_case "existing run directory: refused, a rerun is a new run ID" 2 "a rerun is a new run ID" eval-demo --execute
check "the existing directory was left untouched (still empty)" '[ -z "$(ls -A "$r/experiments/eval-demo/runs/$coll")" ]'
rmdir "$r/experiments/eval-demo/runs/$coll"
n_runs="$(ls -1 "$r/experiments/eval-demo/runs" | wc -l)"
check "every executed run is kept: 8 run directories" '[ "$n_runs" = 8 ]'

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
