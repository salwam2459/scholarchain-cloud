#!/usr/bin/env bash
# test-tools.sh - tests of collect.py and driver.sh (group 5). Owner: experiment-engineer.
# Synthetic runs under mktemp -d check every computed figure and refusal; then collect.py runs on
# the committed A and B evidence of this checkout (read-only, output under mktemp -d) and must give
# the recorded scaling delays and the A4 Spark figures. The archive case needs SCHOLARCHAIN_EVIDENCE_ROOT and FAILS, never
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

# ------------------------------------------------------------------ synthetic Spark arm (WO-16-G5-RERUN)
mkspark() { # mkspark <run> <wall> <state> <startUtc>: a Spark-only run like A3 and A4
  local d="$r/experiments/exp-s/derived/$1" raw="$r/experiments/exp-s/runs/$1/raw" sp
  mkdir -p "$d" "$raw"
  printf 'arm\tstepId\tname\tstate\tstartUtc\tendUtc\tdurationSeconds\tfailure\n' > "$d/steps.tsv"
  printf 'spark\ts-f\tx 1/3 fetch-jar\tCOMPLETED\t%s\t%s\t3\t\n' "$4" "$4" >> "$d/steps.tsv"
  printf 'spark\ts-%s\tx 3/3 spark-collaboration\t%s\t%s\t%s\t%s\t%s\n' "$1" "$3" "$4" "$4" "$2" "$([ "$3" = COMPLETED ] || echo absent)" >> "$d/steps.tsv"
  printf 'job\tNUM_FAILED_MAPS\tNUM_KILLED_MAPS\tNUM_FAILED_REDUCES\tNUM_KILLED_REDUCES\n' > "$d/hadoop-jobs.tsv"
  printf 'at\tstep\tmessage\n2026-01-01T00:00:00Z\tCOPY\tno Hadoop attempt was imported\n' > "$d/failures.tsv"
  if [ "$3" = COMPLETED ]; then
    sp='{"stepState": "COMPLETED", "jobs": 20, "stages": 22, "tasks": 90, "inputRecords": 1000, "outputRecords": 500, "shuffleReadBytes": 7, "shuffleReadRecords": 3, "shuffleWriteBytes": 8, "shuffleWriteRecords": 4, "instances": "3", "costEstimateUsd": "1.45", "runId": "run:v1:s", "clusterId": "j-s", "stepWallSecondsSum": 255}'
  else
    sp='{"stepState": "FAILED", "jobs": null, "stages": null, "tasks": null, "inputRecords": null, "outputRecords": null, "shuffleReadBytes": null, "shuffleReadRecords": null, "shuffleWriteBytes": null, "shuffleWriteRecords": null, "instances": "3", "costEstimateUsd": "1.45", "runId": "unknown", "clusterId": "j-f", "stepWallSecondsSum": 60}'
  fi
  jq -n --argjson sp "$sp" '{outcome: "partial", clusterIds: [$sp.clusterId], failures: 1, checksFailed: 0, checksPassed: 19,
    estimatedCostUsdSum: "1.45", costBoundUsd: "5.00", hadoop: {jobs: 0}, spark: $sp}' > "$d/summary.json"
  printf 's\n' > "$raw/s.txt"; (cd "$raw" && sha256sum s.txt > SHA256SUMS)
}
mkspark run-s4 250 COMPLETED 2026-02-02T00:00:00Z
mkspark run-s3 60 FAILED 2026-02-01T00:00:00Z
rc=0; python3 "$C" --repo "$r" --run S4=exp-s/run-s4 --run H=exp-x/run-a --run S3=exp-s/run-s3 --out-json "$t/s.json" --out-tsv "$t/s.tsv" > /dev/null 2>&1 || rc=$?
check "spark synthetic: collect exits 0" '[ "$rc" = 0 ]'
check "spark throughput: 1000 input and 500 output records over the 250 s spark-collaboration step" \
  '[ "$(jq -r ".runs[0].spark.throughput | [.inputRecordsPerSecond, .outputRecordsPerSecond, .wallSeconds] | @csv" "$t/s.json")" = "4,2,250" ]'
check "spark figures copied from summary.json: jobs 20, stages 22, tasks 90, shuffle read 7 B, write 8 B, cost 1.45" \
  '[ "$(jq -r ".runs[0].spark | [.jobs, .stages, .tasks, .shuffleReadBytes, .shuffleWriteBytes, .costEstimateUsd, .stepState] | @csv" "$t/s.json")" = "20,22,90,7,8,\"1.45\",\"COMPLETED\"" ]'
check "a failed Spark attempt has no throughput and null figures (not zeros), and counts as not completed" \
  '[ "$(jq -r ".runs[2] | [(.spark.throughput == null), (.spark.jobs == null), (.spark.outputRecords == null), .spark.stepState, .errors.stepsNotCompleted] | @csv" "$t/s.json")" = "true,true,true,\"FAILED\",1" ]'
check "a Hadoop-only run has no Spark section and no Spark cost" '[ "$(jq -r ".runs[1] | [(.spark == null), (.cost.sparkArmEstimateUsd == null)] | @csv" "$t/s.json")" = "true,true" ]'
check "sparkAttempts: ordered by step start, not by argument order (S3 then S4), Hadoop-only runs left out" \
  '[ "$(jq -r "[.sparkAttempts.attempts[] | \"\(.ordinal):\(.label):\(.stepState)\"] | join(\",\")" "$t/s.json")" = "1:S3:FAILED,2:S4:COMPLETED" ]'
check "sparkAttempts keeps the failed step's recorded failure cell" '[ "$(jq -r ".sparkAttempts.attempts[0].failure" "$t/s.json")" = absent ]'
check "variability: one completed Spark run of two, stated as a single observation" \
  'jq -e ".variability.sparkPipelineWallSeconds == {\"S4\": 250} and (.variability.sparkNote | test(\"^1 of the 2 \") and test(\"single observation\"))" "$t/s.json" > /dev/null'
check "the flat table: Spark output rate for S4, and an empty value marked not produced for S3" \
  'grep -qP "^S4\trun-s4\tpartial\tspark.outputRecordsPerSecond\t2.0\trecords-per-second\t$" "$t/s.tsv" && grep -qP "^S3\trun-s3\tpartial\tspark.jobs\t\tcount\tnot produced \(spark step FAILED\)$" "$t/s.tsv"'

# ------------------------------------------------------------------ the committed A and B evidence
rc=0
python3 "$C" --repo "$src" \
  --run A1=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4 \
  --run A2=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde \
  --run B1=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47 \
  --run B2=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024 \
  --run A3=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7 \
  --run A4=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee \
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
run_sel() { printf '.runs[] | select(.label == "%s")' "$1"; }
check "A4 Spark (attempt 4, completed): 952 s step, 2411 jobs, 2425 stages, 13117 tasks, 4140676 output records, 3 instances, 1.45 USD" \
  '[ "$(jq -r "$(run_sel A4).spark | [.stepState, .wallSeconds, .jobs, .stages, .tasks, .outputRecords, .instances, .costEstimateUsd] | @csv" "$t/real.json")" = "\"COMPLETED\",952,2411,2425,13117,4140676,\"3\",\"1.45\"" ]'
check "A4 Spark throughput: 4140676 output and 29352400 input records over 952 s" \
  'python3 -c "import json,sys; r=[x for x in json.load(open(sys.argv[1]))[\"runs\"] if x[\"label\"]==\"A4\"][0][\"spark\"][\"throughput\"]; assert r[\"wallSeconds\"]==952 and abs(r[\"outputRecordsPerSecond\"]-4140676/952)<1e-9 and abs(r[\"inputRecordsPerSecond\"]-29352400/952)<1e-9" "$t/real.json"'
check "A4 Spark shuffle: read 12518797186 B, write 12205335245 B" \
  '[ "$(jq -r "$(run_sel A4).spark | [.shuffleReadBytes, .shuffleWriteBytes] | @csv" "$t/real.json")" = "12518797186,12205335245" ]'
check "A3 (Spark attempt 3) is a failed attempt: step FAILED after 258 s, no throughput, no figures" \
  '[ "$(jq -r "$(run_sel A3) | [.spark.stepState, .spark.wallSeconds, (.spark.throughput == null), (.spark.jobs == null), .errors.stepsNotCompleted] | @csv" "$t/real.json")" = "\"FAILED\",258,true,true,1" ]'
check "the four Spark attempts in start order: A2, A1, A3 failed, A4 completed" \
  '[ "$(jq -r "[.sparkAttempts.attempts[] | \"\(.ordinal):\(.label):\(.stepState)\"] | join(\",\")" "$t/real.json")" = "1:A2:FAILED,2:A1:FAILED,3:A3:FAILED,4:A4:COMPLETED" ]'
check "B runs have no Spark section" 'jq -e "all(.runs[] | select(.label | startswith(\"B\")); .spark == null)" "$t/real.json" > /dev/null'
ev="${SCHOLARCHAIN_EVIDENCE_ROOT:-}"
if [ -z "$ev" ] || [ ! -d "$ev/archive/course" ]; then
  flunk "the five evidence archives match their sidecars" "SCHOLARCHAIN_EVIDENCE_ROOT is not set or has no archive/course; this case never skips"
else
  mkdir -p "$t/res"
  rc=0; EVAL_REPO="$src" EVAL_RESULTS="$t/res" EVAL_FAILURES="$t/res/driver-failures.tsv" bash "$here/driver.sh" > /dev/null 2>&1 || rc=$?
  check "driver on the real evidence: 6 runs (A1 to A4, B1, B2), 5 archives whose digests equal their sidecars, content not read" \
    '[ "$rc" = 0 ] && jq -e "([.runs[].label] == [\"A1\",\"A2\",\"A3\",\"A4\",\"B1\",\"B2\"]) and (.archives | length) == 5 and all(.archives[]; .sidecarAgrees and (.contentRead == false))" "$t/res/perf-elasticity.json" > /dev/null'
fi

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
