#!/usr/bin/env bash
# test-tools.sh - AWS-free self-test of import-pipeline-evidence.sh and derive.py on SYNTHETIC
# evidence, inside a throwaway git repository under mktemp -d. Nothing in this checkout is written.
# Owner: experiment-engineer. Needs bash 4+, git, jq 1.6+, sha256sum, python3.
# USAGE: bash experiments/exp-a-pipeline-baseline/tools/test-tools.sh   (exit 0 = all cases pass)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
t="$(mktemp -d)"
trap 'chmod -R u+w "$t" 2>/dev/null || true; rm -rf -- "$t"' EXIT
pass=0 fail=0
ok() { printf 'PASS %s\n' "$1"; pass=$((pass + 1)); }
ko() { printf 'FAIL %s\n' "$1"; fail=$((fail + 1)); }

# ---- throwaway repository with the contract, this experiment, and committed run configs
r="$t/repo"
mkdir -p "$r/experiments" "$r/infra/runs" "$r/docs/agent-runs/phase-04/pipeline" "$r/docs/agent-runs/phase-15" "$r/datasets"
cp -R "$src/experiments/_contract" "$r/experiments/"
cp -R "$src/experiments/exp-a-pipeline-baseline" "$r/experiments/"
rm -rf "$r/experiments/exp-a-pipeline-baseline/runs" "$r/experiments/exp-a-pipeline-baseline/derived"
cp -R "$src/docs/agent-runs/phase-04/pipeline/counters" "$r/docs/agent-runs/phase-04/pipeline/"
cp "$src/datasets/dataset-manifest.yaml" "$r/datasets/"
printf 'synthetic gate\n' > "$r/docs/agent-runs/phase-15/human-gate.md"
printf 'SYNTHETIC=hadoop\n' > "$r/infra/runs/exp-a-hadoop.course.conf"
printf 'SYNTHETIC=spark\n' > "$r/infra/runs/exp-a-spark.course.conf"
git -C "$r" init -q
git -C "$r" -c user.name=t -c user.email=t@t.invalid add -A
git -C "$r" -c user.name=t -c user.email=t@t.invalid commit -qm base
base="$(git -C "$r" rev-parse HEAD)"
m="$r/experiments/exp-a-pipeline-baseline/manifest.json"
jq -S --arg c "$base" '.code.commitSha = $c' "$m" > "$t/m.json" && mv "$t/m.json" "$m"
git -C "$r" -c user.name=t -c user.email=t@t.invalid commit -qam "manifest names base"
imp="$r/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh"
der="$r/experiments/exp-a-pipeline-baseline/tools/derive.py"

# ---- synthetic attempts (outside the repository)
mk_attempt() { # <arm> <dir> <state>
  local arm="$1" d="$2" st="$3" schema=scholarchain-emr-smoke-run-v1
  [ "$arm" = hadoop ] || schema=scholarchain-emr-spark-run-v1
  mkdir -p "$d/steps" "$d/reports"
  cp "$r/infra/runs/exp-a-$arm.course.conf" "$d/run-config.conf"
  printf '{"Step":{"Id":"s-%s1","Name":"%s main","Status":{"State":"%s","Timeline":{"StartDateTime":"2026-11-20T10:00:00.000000+00:00","EndDateTime":"2026-11-20T10:20:30.500000+00:00"}}}}\n' "$arm" "$arm" "$st" > "$d/steps/s-${arm}1.json"
  cat > "$d/run-summary.txt" <<EOF
schema=$schema
runId=run:v1:synthetic
gitSha=$base
configFileSha256=$(sha256sum "$d/run-config.conf" | cut -c1-64)
region=test-region
clusterId=j-SYNTHETIC0001
instances=3
pipelineStepState=$st
timedOut=0
interrupted=0
costEstimateUsd=1.13
EOF
  if [ "$arm" = hadoop ]; then
    printf '# scholarchain-input-manifest-v1\n' > "$d/input-manifest.txt"
    grep -v -e '^#' -e '^path' "$r/experiments/exp-a-pipeline-baseline/expected-inputs.tsv" |
      awk -F'\t' '{ b = ($3 == "-") ? 1 : $3; print $2, b, "kind", $1 }' >> "$d/input-manifest.txt"
    mkdir -p "$d/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports"
    cat > "$d/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json" <<'EOF'
{"job":"j01-dblp-extract","hadoopJobId":"job_1_0001","reducers":4,
 "inputs":[{"path":"s3://b/dblp-xml-slices/x/prefixes=journals+conf_n=10000/dblp.xml","inputRecords":10000},
           {"path":"s3://b/dblp-xml-slices/x/prefixes=journals_n=5000/dblp.xml","inputRecords":5000}],
 "counters":{"org.apache.hadoop.mapreduce.JobCounter":{"TOTAL_LAUNCHED_MAPS":2,"TOTAL_LAUNCHED_REDUCES":4,"NUM_FAILED_MAPS":0},
             "org.apache.hadoop.mapreduce.TaskCounter":{"MAP_INPUT_RECORDS":15000,"REDUCE_SHUFFLE_BYTES":6667737},
             "scholarchain.j01":{"SYNTHETIC":1}}}
EOF
  else
    printf '{"stageMetrics":{"job-01":{"jobs":1,"stages":2,"tasks":8,"shuffleWriteBytes":1234,"shuffleReadBytes":1200,"inputRecords":10,"outputRecords":9}}}\n' > "$d/reports/summary.json"
  fi
}
mk_attempt hadoop "$t/ev/h/attempt-20261120T095900Z" COMPLETED
mk_attempt spark "$t/ev/s/attempt-20261120T102500Z" COMPLETED

# ---- case 1: full import succeeds and seals raw/
out="$(bash "$imp" --phase 15 --repo "$r" --no-approval-check --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" --note-free 2>&1)" && ko "unknown option refused" || ok "unknown option refused"
mkdir -p "$t/ev/metrics"
printf '{"MetricDataResults":[{"Id":"m0_average","Label":"YARNMemoryAvailablePercentage Average JobFlowId=j-SYNTHETIC0001","Values":[40,60]}]}\n' > "$t/ev/metrics/AWS_ElasticMapReduce.data-1.json"
out="$(bash "$imp" --phase 15 --repo "$r" --no-approval-check --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" --metrics-dir "$t/ev/metrics" 2>&1)" || true
rid="$(sed -n 's/^run_id=//p' <<< "$out")"
raw="$r/experiments/exp-a-pipeline-baseline/runs/$rid/raw"
grep -q 'outcome=succeeded' <<< "$out" && ok "full import outcome succeeded" || { ko "full import outcome succeeded"; printf '%s\n' "$out"; jq -c '.failures' "$raw/import-record.json" 2>/dev/null || true; }
[ -f "$raw/SHA256SUMS" ] && (cd "$raw" && sha256sum -c --quiet SHA256SUMS) && ok "SHA256SUMS verifies" || ko "SHA256SUMS verifies"
[ ! -w "$raw/import-record.json" ] && ok "raw is read-only" || ko "raw is read-only"
[ "$(jq -r .approval.verified "$raw/import-record.json")" = false ] && ok "test import records approval.verified=false" || ko "approval.verified=false recorded"
# ---- case 2: re-import of the same evidence is refused (deterministic run ID)
set +e; bash "$imp" --phase 15 --repo "$r" --no-approval-check --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && ok "re-import refused (exit 2)" || ko "re-import refused (got $rc)"
# ---- case 3: --no-approval-check against this checkout is refused
set +e; bash "$src/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh" --phase 15 --no-approval-check --note x > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && ok "approval bypass refused on the real checkout" || ko "approval bypass refused on the real checkout (got $rc)"
[ ! -e "$src/experiments/exp-a-pipeline-baseline/runs" ] && ok "real checkout untouched" || ko "real checkout untouched"
# ---- case 4: failed spark attempt is kept and the run is partial
mk_attempt spark "$t/ev/s2/attempt-20261120T110000Z" FAILED
out2="$(bash "$imp" --phase 15 --repo "$r" --no-approval-check --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s2/attempt-20261120T110000Z" 2>&1)" || true
grep -q 'outcome=partial' <<< "$out2" && ok "failed spark attempt -> outcome partial" || { ko "failed spark attempt -> outcome partial"; printf '%s\n' "$out2"; }
rid2="$(sed -n 's/^run_id=//p' <<< "$out2")"
rec2="$r/experiments/exp-a-pipeline-baseline/runs/$rid2/raw/import-record.json"
jq -e '[.failures[].message] | any(test("spark step .* ended FAILED"))' "$rec2" > /dev/null && ok "failed step recorded in failures[]" || ko "failed step recorded in failures[]"
jq -e '.limitations | length == 1' "$rec2" > /dev/null && ok "missing metrics recorded as a limitation" || ko "missing metrics recorded as a limitation"
# ---- case 5: note-only import (no evidence) is recorded as failed
out3="$(bash "$imp" --phase 15 --repo "$r" --no-approval-check --note "hadoop run refused before EVIDENCE" 2>&1)" || true
grep -q 'outcome=failed' <<< "$out3" && ok "note-only import -> outcome failed" || { ko "note-only import -> outcome failed"; printf '%s\n' "$out3"; }
# ---- case 6: derive is deterministic and refuses tampered raw data
run="$r/experiments/exp-a-pipeline-baseline/runs/$rid"
python3 -I "$der" --run-dir "$run" > /dev/null && cp -R "$r/experiments/exp-a-pipeline-baseline/derived/$rid" "$t/d1" &&
  python3 -I "$der" --run-dir "$run" > /dev/null && diff -r "$t/d1" "$r/experiments/exp-a-pipeline-baseline/derived/$rid" > /dev/null &&
  ok "derive is byte-identical on rerun" || ko "derive is byte-identical on rerun"
[ "$(jq -r '.hadoop.MAP_INPUT_RECORDS' "$t/d1/summary.json")" = 15000 ] && ok "derived Hadoop input records" || ko "derived Hadoop input records"
[ "$(jq -r '.spark.tasks' "$t/d1/summary.json")" = 8 ] && ok "derived Spark tasks" || ko "derived Spark tasks"
grep -q $'YARNMemoryAvailablePercentage.*\t2\t50' "$t/d1/cloudwatch.tsv" && ok "derived CloudWatch summary" || ko "derived CloudWatch summary"
[ "$(jq -r '.hadoop.stepWallSecondsSum' "$t/d1/summary.json")" = 1230 ] && ok "derived step duration 1230 s" || ko "derived step duration"
grep -q 'equal' "$t/d1/inputs-j01.tsv" && ! grep -q DIFFERENT "$t/d1/inputs-j01.tsv" && ok "J01 input parity equal" || ko "J01 input parity equal"
plots=1; for p in step-durations hadoop-records spark-shuffle; do [ -s "$t/d1/plots/$p.svg" ] || plots=0; done
[ "$plots" = 1 ] && ok "plots written" || ko "plots written"
cp -R "$run" "$r/experiments/exp-a-pipeline-baseline/runs/tampered"; chmod -R u+w "$r/experiments/exp-a-pipeline-baseline/runs/tampered"
printf 'x' >> "$r/experiments/exp-a-pipeline-baseline/runs/tampered/raw/hadoop/run-summary.txt"
set +e; err="$(python3 -I "$der" --run-dir "$r/experiments/exp-a-pipeline-baseline/runs/tampered" 2>&1 > /dev/null)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'checksum mismatch' <<< "$err" && ok "derive refuses tampered raw (exit 2, checksum mismatch)" || ko "derive refuses tampered raw (got $rc: $err)"

printf 'RESULT pass=%s fail=%s\n' "$pass" "$fail"
[ "$fail" = 0 ]
