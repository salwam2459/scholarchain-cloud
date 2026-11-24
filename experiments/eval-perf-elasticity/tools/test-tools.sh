#!/usr/bin/env bash
# test-tools.sh - tests of collect.py and driver.sh (group 5). Owner: experiment-engineer.
# Synthetic runs under mktemp -d check every computed figure and refusal; then collect.py runs on
# the committed A and B evidence of this checkout (read-only, output under mktemp -d) and must give
# the recorded scaling delays. The archive case needs SCHOLARCHAIN_EVIDENCE_ROOT and FAILS, never
# skips, without it.
# USAGE: bash experiments/eval-perf-elasticity/tools/test-tools.sh
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
C="$here/collect.py"
t="$(mktemp -d)"
trap 'rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

# ------------------------------------------------------------------ synthetic repository
r="$t/repo"
mkrun() { # mkrun <exp> <run> <wall> <state> <with capacity 0|1>
  local d="$r/experiments/$1/derived/$2" raw="$r/experiments/$1/runs/$2/raw"
  mkdir -p "$d" "$raw/sub"
  printf 'arm\tstepId\tname\tstate\tstartUtc\tendUtc\tdurationSeconds\tfailure\n' > "$d/steps.tsv"
  printf 'hadoop\ts-1\tx 1/3 fetch-jar\tCOMPLETED\t2026-01-01T00:00:00Z\t2026-01-01T00:00:02Z\t2\t\n' >> "$d/steps.tsv"
  printf 'hadoop\ts-3\tx 3/3 hadoop-pipeline-full\t%s\t2026-01-01T00:00:10Z\t2026-01-01T00:10:10Z\t%s\t\n' "$4" "$3" >> "$d/steps.tsv"
  printf 'job\tNUM_FAILED_MAPS\tNUM_KILLED_MAPS\tNUM_FAILED_REDUCES\tNUM_KILLED_REDUCES\nj01\tabsent\t2\tabsent\t1\nj02\t1\tabsent\tabsent\t3\n' > "$d/hadoop-jobs.tsv"
  printf 'at\tstep\tmessage\n2026-01-01T00:00:00Z\tNOTE\tn\n2026-01-01T00:00:00Z\tCHECK\tc1\n2026-01-01T00:00:00Z\tCHECK\tc2\n' > "$d/failures.tsv"
  local cap='null'
  if [ "$5" = 1 ]; then
    cap='{"peakRequested": 4, "peakRunning": 4, "snapshots": 9, "events": {"total": 3},
      "scaleOut": {"outcome": "scale-out", "passed": true, "via": ["TASK"], "requestLatencySeconds": 197, "provisionLatencySeconds": 273, "taskReadyLatencySeconds": 171, "requestRow": "r", "provisionedRow": "p"},
      "scaleIn": {"outcome": "scale-in", "passed": true, "releaseLatencySeconds": 207, "instanceEndLatencySeconds": [163], "releasedRow": "x"}}'
    printf 'criterion\toutcome\tresult\tevidence\nscale-out\tscale-out\tpass\te\n' > "$d/scaling.tsv"
  fi
  jq -n --argjson cap "$cap" '{outcome: "partial", commitSha: "c", manifestSha256: "m", datasetSnapshot: "s", clusterIds: ["j-1"], failures: 3, checksFailed: 1, checksPassed: 9,
    estimatedCostUsdSum: "1.45", costBoundUsd: "2.50", hadoop: {MAP_INPUT_RECORDS: 1200, outputRecords: 600, instances: "3", costEstimateUsd: "1.45", stepWallSecondsSum: 604}}
    | if $cap == null then . else .capacity = $cap end' > "$d/summary.json"
  printf 'a\n' > "$raw/a.txt"; printf 'b\n' > "$raw/sub/b.txt"
  (cd "$raw" && sha256sum a.txt sub/b.txt > SHA256SUMS)
}
mkrun exp-x run-a 600 COMPLETED 0
mkrun exp-y run-b 400 COMPLETED 1
mkrun exp-y run-c 50 FAILED 0
mkdir -p "$t/arch"
printf 'archive bytes\n' > "$t/arch/a1.tar.gz"
printf '%s  a1.tar.gz\n' "$(sha256sum "$t/arch/a1.tar.gz" | cut -c1-64)" > "$t/arch/a1.tar.gz.sha256"
col() { python3 "$C" --repo "$r" --run A=exp-x/run-a --run B=exp-y/run-b --run C=exp-y/run-c "$@"; }
rc=0; col --archive a1="$t/arch/a1.tar.gz" --out-json "$t/o.json" --out-tsv "$t/o.tsv" > /dev/null 2>&1 || rc=$?
check "synthetic: collect exits 0" '[ "$rc" = 0 ]'
check "throughput: 1200 input and 600 exported records over the 600 s pipeline step" \
  '[ "$(jq -r ".runs[0].throughput | [.inputRecordsPerSecond, .exportedRecordsPerSecond, .wallSeconds] | @csv" "$t/o.json")" = "2,1,600" ]'
check "a failed pipeline step yields no throughput and counts as not completed" \
  '[ "$(jq -r ".runs[2] | [(.throughput == null), .errors.stepsNotCompleted] | @csv" "$t/o.json")" = "true,1" ]'
check "task attempts: killed maps 2, killed reduces 4, failed maps 1; 'absent' counters are not counted as zero reports" \
  '[ "$(jq -r ".runs[0].errors.taskAttempts | [.NUM_KILLED_MAPS.sum, .NUM_KILLED_REDUCES.sum, .NUM_FAILED_MAPS.sum, .NUM_FAILED_MAPS.jobsReporting, .NUM_FAILED_REDUCES.jobsReporting] | @csv" "$t/o.json")" = "2,4,1,1,0" ]'
check "recorded failures by step: 2 CHECK, 1 NOTE" '[ "$(jq -r ".runs[0].errors.recordedFailuresByStep | [.CHECK, .NOTE] | @csv" "$t/o.json")" = "2,1" ]'
check "scaling delays come from the recorded capacity: 197, 273, 171; scale-in 207 and 163" \
  '[ "$(jq -r ".runs[1].scaling | [.scaleOut.stepsStartToRequestSeconds, .scaleOut.requestToProvisionedSeconds, .scaleOut.taskInstanceCreatedToReadySeconds, .scaleIn.stepsEndToReleasedSeconds, .scaleIn.stepsEndToInstanceEndSeconds[0]] | @csv" "$t/o.json")" = "197,273,171,207,163" ]'
check "a run without capacity rows has no scaling figures (not zeros)" '[ "$(jq -r ".runs[0].scaling" "$t/o.json")" = null ]'
check "p50, p95, p99 are null and marked not available; recovery time not measured" \
  'jq -e "all(.runs[]; .latencyMillis.p50 == null and .latencyMillis.p95 == null and .latencyMillis.p99 == null and .latencyMillis.status == \"not available\" and .recoveryTimeSeconds.status == \"not measured\")" "$t/o.json" > /dev/null'
check "cost is the recorded estimate, labelled as not billed" '[ "$(jq -r ".runs[1].cost | [.estimatedCostUsdSum, (.kind|test(\"not billed\"))] | @csv" "$t/o.json")" = "\"1.45\",true" ]'
check "archive: digest equals its sidecar, content not read" 'jq -e ".archives[0] | .sidecarAgrees and (.contentRead == false)" "$t/o.json" > /dev/null'
check "the flat table lists latency as not available" 'grep -qP "^A\trun-a\tpartial\tlatency.p95\t\tmilliseconds\tnot available$" "$t/o.tsv"'
printf 'tampered\n' > "$r/experiments/exp-x/runs/run-a/raw/a.txt"
rc=0; col --out-json "$t/o2.json" --out-tsv "$t/o2.tsv" > "$t/e.out" 2>&1 || rc=$?
check "a raw file that fails SHA256SUMS is refused" '[ "$rc" = 1 ] && grep -q "fail SHA256SUMS" "$t/e.out" && [ ! -e "$t/o2.json" ]'
printf 'a\n' > "$r/experiments/exp-x/runs/run-a/raw/a.txt"
printf 'other bytes\n' > "$t/arch/a1.tar.gz"
rc=0; col --archive a1="$t/arch/a1.tar.gz" --out-json "$t/o3.json" --out-tsv "$t/o3.tsv" > "$t/e.out" 2>&1 || rc=$?
check "an archive whose digest differs from its sidecar is refused" '[ "$rc" = 1 ] && grep -q "differs from its sidecar" "$t/e.out"'
rc=0; col --out-json "$t/o.json" --out-tsv "$t/o4.tsv" > /dev/null 2>&1 || rc=$?
check "outputs are write-once" '[ "$rc" = 1 ]'

# ------------------------------------------------------------------ the committed A and B evidence
rc=0
python3 "$C" --repo "$src" \
  --run A1=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4 \
  --run A2=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde \
  --run B1=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47 \
  --run B2=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024 \
  --out-json "$t/real.json" --out-tsv "$t/real.tsv" > "$t/real.out" 2>&1 || rc=$?
check "committed evidence: collect exits 0 and every raw SHA256SUMS verifies" '[ "$rc" = 0 ] && jq -e "all(.runs[]; .rawFilesVerified > 0)" "$t/real.json" > /dev/null'
check "B2 recorded delays: steps start to request 197 s, request to provisioned 273 s, task ready 171 s" \
  '[ "$(jq -r ".runs[3].scaling.scaleOut | [.stepsStartToRequestSeconds, .requestToProvisionedSeconds, .taskInstanceCreatedToReadySeconds] | @csv" "$t/real.json")" = "197,273,171" ]'
check "B2 scale-in: released 207 s and instance ended 163 s after the steps end" \
  '[ "$(jq -r ".runs[3].scaling.scaleIn | [.stepsEndToReleasedSeconds, .stepsEndToInstanceEndSeconds[0]] | @csv" "$t/real.json")" = "207,163" ]'
check "B1 scale-out stays a negative result (spot-not-granted, no provisioning delay)" \
  '[ "$(jq -r ".runs[2].scaling.scaleOut | [.outcome, (.requestToProvisionedSeconds == null)] | @csv" "$t/real.json")" = "\"spot-not-granted\",true" ]'
check "A1 Hadoop throughput: 888611 input records over the 780 s pipeline step" \
  'python3 -c "import json,sys; t=json.load(open(sys.argv[1]))[\"runs\"][0][\"throughput\"]; assert t[\"wallSeconds\"]==780 and t[\"inputRecords\"]==888611 and abs(t[\"inputRecordsPerSecond\"]-888611/780)<1e-9" "$t/real.json"'
check "A2 (Spark attempt 1, failed) has a failed step and no throughput" '[ "$(jq -r ".runs[1] | [(.throughput == null), .errors.stepsNotCompleted] | @csv" "$t/real.json")" = "true,1" ]'
ev="${SCHOLARCHAIN_EVIDENCE_ROOT:-}"
if [ -z "$ev" ] || [ ! -d "$ev/archive/course" ]; then
  flunk "the three evidence archives match their sidecars" "SCHOLARCHAIN_EVIDENCE_ROOT is not set or has no archive/course; this case never skips"
else
  mkdir -p "$t/res"
  rc=0; EVAL_REPO="$src" EVAL_RESULTS="$t/res" EVAL_FAILURES="$t/res/driver-failures.tsv" bash "$here/driver.sh" > /dev/null 2>&1 || rc=$?
  check "driver on the real evidence: 4 runs, 3 archives whose digests equal their sidecars" \
    '[ "$rc" = 0 ] && jq -e "(.runs | length) == 4 and (.archives | length) == 3 and all(.archives[]; .sidecarAgrees)" "$t/res/perf-elasticity.json" > /dev/null'
fi

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
