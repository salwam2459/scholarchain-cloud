#!/usr/bin/env bash
# test-tools.sh - AWS-free self-test of import-pipeline-evidence.sh and derive.py on SYNTHETIC
# evidence, inside a throwaway git repository under mktemp -d. Nothing in this checkout is written.
# Owner: experiment-engineer. Needs bash 4+, git, jq 1.6+, sha256sum, gzip, python3.
# Every account ID, bucket name, user name, path, and profile name below is FAKE (123456789012 is
# the AWS documentation example account); no real value is used or read. The EMR-format counters
# reports follow the shape of docs/agent-runs/phase-04/pipeline/counters/*.counters.json with
# synthetic values (the 12-digit memory counters are of the size EMR reports).
# USAGE: bash experiments/exp-a-pipeline-baseline/tools/test-tools.sh   (exit 0 = all cases pass)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
t="$(mktemp -d)"
trap 'chmod -R u+w "$t" 2>/dev/null || true; rm -rf -- "$t"' EXIT
pass=0 fail=0
ok() { printf 'PASS %s\n' "$1"; pass=$((pass + 1)); }
ko() { printf 'FAIL %s\n' "$1"; fail=$((fail + 1)); }

# ---- fake values (WO-15-EA-M2 and WO-15-EA-M3 redaction cases)
FAKE_ACCT=123456789012
FAKE_LEFTOVER=210987654321
B_RAW="fake-sc-raw-$FAKE_ACCT" # a bucket name that contains the account ID
B_ART=fake-sc-artifacts-zz
B_CUR=fake-sc-curated-zz
B_LOG=fake-sc-logs-zz # named only inside a gzip step log (found by scanning, not by the resolved list)
B_PATH=fake-sc-path-zz B_DOT=fake.dotted-zz B_S3A=fake-sc-s3a-zz B_ARN=fake-sc-arn-zz B_VH=fake-sc-vh-zz
WSL_ROOT_NAME=fake-ev-root-zz
FAKE_USER=fakeuser-zz
FAKE_HOME="/c/Users/$FAKE_USER"
RUNS_ROOT="$FAKE_HOME/fake-runs"
EV_ROOT="$FAKE_HOME/fake-evidence"
FAKE_PROFILE=fake-profile-zz
EXPORT_RUN='run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9'
OLD_EXPORT_RUN='run-v1-77cece8b27f457cc792c5a6e6e3ced897dd791ff66defa1144910bb737fba5af'
# The Spark lineage pins, read from the import tool itself (one place; WO-15-EA-M4-R1).
pin_of_tool() { sed -n "s/^readonly $1='\\(.*\\)'\$/\\1/p" "$here/import-pipeline-evidence.sh"; }
PIN_ER="$(pin_of_tool SPARK_ER_DECISIONS)" PIN_BENCH="$(pin_of_tool SPARK_BENCHMARKS)"
PIN_TREE_H="$(pin_of_tool SPARK_TREE_HADOOP_EXPORT)" PIN_TREE_E="$(pin_of_tool SPARK_TREE_ER_DECISIONS)"
PIN_TREE_B="$(pin_of_tool SPARK_TREE_BENCHMARKS)"
# 12-digit EMR memory counter values (data, not account IDs)
HEAP12=104087945216 PHYS12=287454020608 VIRT12=981906157568

# ---- throwaway repository with the contract, this experiment, and committed run configs
r="$t/repo"
mkdir -p "$r/experiments" "$r/infra/runs" "$r/docs/agent-runs/phase-04/pipeline" "$r/docs/agent-runs/phase-15" "$r/datasets"
cp -R "$src/experiments/_contract" "$r/experiments/"
cp -R "$src/experiments/exp-a-pipeline-baseline" "$r/experiments/"
rm -rf "$r/experiments/exp-a-pipeline-baseline/runs" "$r/experiments/exp-a-pipeline-baseline/derived" "$r/experiments/exp-a-pipeline-baseline/refused"
cp -R "$src/docs/agent-runs/phase-04/pipeline/counters" "$r/docs/agent-runs/phase-04/pipeline/"
cp "$src/datasets/dataset-manifest.yaml" "$r/datasets/"
printf 'synthetic gate\n' > "$r/docs/agent-runs/phase-15/human-gate.md"
# Synthetic run configs in the committed form: values come only through env: references, as in
# infra/runs/exp-a-*.course.conf.
common_conf() {
  printf 'AWS_PROFILE=env:AWS_PROFILE\nEXPECTED_ACCOUNT_ID=env:SCHOLARCHAIN_EXPECTED_ACCOUNT_ID\n'
  printf 'RAW_S3_URI=env:SCHOLARCHAIN_RAW_BUCKET_URI/scholarchain/dev/raw\nARTIFACTS_S3_URI=env:SCHOLARCHAIN_ARTIFACTS_BUCKET_URI/jobs\n'
  printf 'OUTPUT_S3_URI=env:SCHOLARCHAIN_CURATED_BUCKET_URI/scholarchain/dev/%s\nEVIDENCE_ROOT=env:SCHOLARCHAIN_EVIDENCE_ROOT\n' "$1"
  printf 'EMR_RELEASE_LABEL=emr-7.0.0\nEMR_MAX_INSTANCES=3\nEMR_ALLOWED_INSTANCE_TYPES=m5.xlarge\n'
}
{ printf 'SYNTHETIC=hadoop\n'; common_conf curated; } > "$r/infra/runs/exp-a-hadoop.course.conf"
{
  printf 'SYNTHETIC=spark\n'
  printf 'SPARK_LOCAL_HADOOP_EXPORT=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/%s/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=%s\n' "$EXPORT_RUN" "$EXPORT_RUN"
  printf 'SPARK_LOCAL_ER_DECISIONS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/er-exp-a-20261121T223026Z/decisions-run\n'
  printf 'SPARK_PATH_BENCHMARKS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/benchmarks-exp-a-20261121T231441Z/benchmarks.jsonl\n'
  common_conf graph
} > "$r/infra/runs/exp-a-spark.course.conf"
git -C "$r" init -q
git -C "$r" -c user.name=t -c user.email=t@t.invalid add -A
git -C "$r" -c user.name=t -c user.email=t@t.invalid commit -qm base
base="$(git -C "$r" rev-parse HEAD)"
m="$r/experiments/exp-a-pipeline-baseline/manifest.json"
printf 'SYNTHETIC=job\n' > "$t/job.conf"
sha_of() { sha256sum "$1" | cut -c1-64; }
# The throwaway manifest names the base commit and pins the synthetic configuration files.
jq -S --arg c "$base" --arg h "$(sha_of "$r/infra/runs/exp-a-hadoop.course.conf")" \
  --arg s "$(sha_of "$r/infra/runs/exp-a-spark.course.conf")" --arg j "$(sha_of "$t/job.conf")" \
  '.code.commitSha = $c | .dataset.inputs |= map(
     if .name == "hadoop-run-config" then .sha256 = $h elif .name == "spark-run-config" then .sha256 = $s
     elif .name == "spark-emr-job-config" then .sha256 = $j else . end)' "$m" > "$t/m.json" && mv "$t/m.json" "$m"
git -C "$r" -c user.name=t -c user.email=t@t.invalid commit -qam "manifest names base"
imp="$r/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh"
der="$r/experiments/exp-a-pipeline-baseline/tools/derive.py"
runs="$r/experiments/exp-a-pipeline-baseline/runs"
refused="$r/experiments/exp-a-pipeline-baseline/refused"
# Every import runs with a fake profile in the environment, as an operator shell would have.
import() { AWS_PROFILE="$FAKE_PROFILE" bash "$imp" --phase 15 --repo "$r" --no-approval-check "$@"; }
# The two DBLP slices, keyed by sha256 in expected-inputs.tsv (the EMR staged path names the sha256).
SHA10K="$(awk -F'\t' '$1 ~ /prefixes=journals\+conf_n=10000\/dblp\.xml$/ { print $2 }' "$r/experiments/exp-a-pipeline-baseline/expected-inputs.tsv")"
SHA5K="$(awk -F'\t' '$1 ~ /prefixes=journals_n=5000\/dblp\.xml$/ { print $2 }' "$r/experiments/exp-a-pipeline-baseline/expected-inputs.tsv")"

# ---- synthetic attempts (outside the repository), in the formats run-bounded-pipeline.sh writes
T64a=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
# mk_attempt <arm> <dir> <state> [export run dir name] [resolvedConfigSha256 override]
# Environment knobs: J01_10K / J01_5K (J01 inputRecords), NEW_RUNS (Spark runs-new.txt line count;
# summary.json is copied only when it is 1, as run-bounded-pipeline.sh does), and the fake globals.
# WO-15-EA-M4-R1 knobs: CLUSTER (cluster ID), RELEASE (recorded release), INSTANCES, GIT_SHA (summary
# gitSha), SP_ER and SP_BENCH (Spark decisions and benchmark path suffixes under the runs root), and
# TREE_H / TREE_E / TREE_B (recorded Spark tree digests); each defaults to the pinned, passing value.
mk_attempt() {
  local arm="$1" d="$2" st="$3" exp_run="${4:-$EXPORT_RUN}" schema=scholarchain-emr-smoke-run-v1 sub=curated
  local cl="${CLUSTER:-j-SYNTHETIC0001}" rel="${RELEASE:-emr-7.0.0}" inst="${INSTANCES:-3}" gsha="${GIT_SHA:-$base}"
  local sp_er="${SP_ER:-$PIN_ER}" sp_bench="${SP_BENCH:-$PIN_BENCH}"
  local tr_h="${TREE_H:-$PIN_TREE_H}" tr_e="${TREE_E:-$PIN_TREE_E}" tr_b="${TREE_B:-$PIN_TREE_B}"
  [ "$arm" = hadoop ] || { schema=scholarchain-emr-spark-run-v1; sub=graph; }
  local out_uri="s3://$B_CUR/scholarchain/dev/$sub" raw_uri="s3://$B_RAW/scholarchain/dev/raw" art_uri="s3://$B_ART/jobs"
  mkdir -p "$d/steps" "$d/reports" "$d/step-logs/s-${arm}1"
  cp "$r/infra/runs/exp-a-$arm.course.conf" "$d/run-config.conf"
  # CONF_MATCH=1: the attempt's run-config.conf names its own Spark input suffixes (as the real
  # earlier attempt's configuration does), so it differs from the committed file.
  if [ "$arm" = spark ] && [ "${CONF_MATCH:-0}" = 1 ]; then
    sed -i -e "s#^SPARK_LOCAL_HADOOP_EXPORT=.*#SPARK_LOCAL_HADOOP_EXPORT=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/$exp_run/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=$exp_run#" \
      -e "s#^SPARK_LOCAL_ER_DECISIONS=.*#SPARK_LOCAL_ER_DECISIONS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/$sp_er#" \
      -e "s#^SPARK_PATH_BENCHMARKS=.*#SPARK_PATH_BENCHMARKS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/$sp_bench#" "$d/run-config.conf"
  fi
  {
    printf 'ARTIFACTS_S3_URI=%s\nEMR_CLUSTER_ID=%s\nEVIDENCE_ROOT=%s\nEXPECTED_ACCOUNT_ID=%s\n' "$art_uri" "$cl" "$EV_ROOT" "$FAKE_ACCT"
    printf 'OUTPUT_S3_URI=%s\nRAW_S3_URI=%s\n' "$out_uri" "$raw_uri"
    if [ "$arm" = spark ]; then
      printf 'SPARK_LOCAL_ER_DECISIONS=%s/%s\n' "$RUNS_ROOT" "$sp_er"
      printf 'SPARK_LOCAL_HADOOP_EXPORT=%s/%s/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=%s\n' "$RUNS_ROOT" "$exp_run" "$exp_run"
      printf 'SPARK_PATH_BENCHMARKS=%s/%s\n' "$RUNS_ROOT" "$sp_bench"
    fi
  } | LC_ALL=C sort > "$d/run-config.resolved.txt"
  local rsha; rsha="$(sha_of "$d/run-config.resolved.txt")"
  {
    printf '# scholarchain-run-config-env-v2 (values not pinned by the run configuration checksum)\n'
    printf 'ARTIFACTS_S3_URI=SCHOLARCHAIN_ARTIFACTS_BUCKET_URI=%s\nAWS_PROFILE=AWS_PROFILE=<not recorded>\n' "$art_uri"
    printf 'EVIDENCE_ROOT=SCHOLARCHAIN_EVIDENCE_ROOT=%s\nEXPECTED_ACCOUNT_ID=SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=%s\n' "$EV_ROOT" "$FAKE_ACCT"
    printf 'OUTPUT_S3_URI=SCHOLARCHAIN_CURATED_BUCKET_URI=%s\nRAW_S3_URI=SCHOLARCHAIN_RAW_BUCKET_URI=%s\n' "$out_uri" "$raw_uri"
    if [ "$arm" = spark ]; then
      grep '^SPARK_' "$d/run-config.resolved.txt" | sed 's/=/=SCHOLARCHAIN_LOCAL_RUNS_ROOT=/'
    fi
    printf 'EMR_CLUSTER_ID=argument=%s\nevidenceRootUsed=%s\nresolvedSha256=%s\n' "$cl" "$EV_ROOT" "$rsha"
  } > "$d/run-config.env.txt"
  printf '[{"Name":"%s main","Args":["spark-submit","%s/scholarchain-%s.jar","--input","%s/dblp-xml/sha256=%s/dblp.xml","--output","%s"]}]\n' \
    "$arm" "$art_uri" "$arm" "$raw_uri" "$SHA10K" "$out_uri" > "$d/steps.json"
  # FAIL_DETAILS (WO-15-EA-CLOSE-2): a JSON object written as the step's Status.FailureDetails.
  printf '{"Step":{"Id":"s-%s1","Name":"%s main","Config":{"Jar":"command-runner.jar","Args":["%s/scholarchain-%s.jar","%s"]},"Status":{"State":"%s"%s,"Timeline":{"StartDateTime":"2026-11-20T10:00:00.000000+00:00","EndDateTime":"2026-11-20T10:20:30.500000+00:00"}}}}\n' \
    "$arm" "$arm" "$art_uri" "$arm" "$out_uri" "$st" "${FAIL_DETAILS:+,\"FailureDetails\":$FAIL_DETAILS}" > "$d/steps/s-${arm}1.json"
  # A gzip step log naming a bucket outside the resolved list, an IAM ARN with the account, home
  # paths in three slash forms, and the profile name.
  printf 'INFO log uri s3://%s/logs/j-SYNTHETIC0001/steps/s-%s1/\nINFO role arn:aws:iam::%s:role/fake-emr-role\nINFO --profile %s\nINFO cwd %s/fake-work /home/%s/x C:\\\\Users\\\\%s\\\\AppData\\\\fake\n' \
    "$B_LOG" "$arm" "$FAKE_ACCT" "$FAKE_PROFILE" "$FAKE_HOME" "$FAKE_USER" "$FAKE_USER" | gzip -n > "$d/step-logs/s-${arm}1/controller.gz"
  # STDERR_TEXT (WO-15-EA-CLOSE-5): the step's stderr, gzipped as EMR stores it.
  [ -z "${STDERR_TEXT:-}" ] || printf '%s' "$STDERR_TEXT" | gzip -n > "$d/step-logs/s-${arm}1/stderr.gz"
  cat > "$d/run-summary.txt" <<EOF
schema=$schema
runId=run:v1:synthetic
gitSha=$gsha
configFileSha256=$(sha_of "$d/run-config.conf")
resolvedConfigSha256=${5:-$rsha}
evidenceRoot=$EV_ROOT
region=test-region
account=$FAKE_ACCT
clusterId=$cl
release=$rel
instances=$inst
pipelineStepState=$st
timedOut=0
interrupted=0
costEstimateUsd=1.08
outputRoot=$out_uri
EOF
  if [ "$arm" = spark ]; then
    cp "$t/job.conf" "$d/job-config.conf"
    printf 'jobConfigSha256=%s\nhadoopExportTree=%s\nerDecisionsTree=%s\npathBenchmarksTree=%s\nrunDir=%s/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-%s\n' \
      "$(sha_of "$t/job.conf")" "$tr_h" "$tr_e" "$tr_b" "$out_uri" "$T64a" >> "$d/run-summary.txt"
  else
    printf 'summary=%s/pipeline/snapshot=dblp-2026-11-05/run_id=run-v1-%s/_reports/pipeline.json\n' "$out_uri" "$T64a" >> "$d/run-summary.txt"
  fi
  if [ "$arm" = hadoop ]; then
    printf '# scholarchain-input-manifest-v1\n' > "$d/input-manifest.txt"
    grep -v -e '^#' -e '^path' "$r/experiments/exp-a-pipeline-baseline/expected-inputs.tsv" |
      awk -F'\t' '{ b = ($3 == "-") ? 1 : $3; print $2, b, "kind", $1 }' >> "$d/input-manifest.txt"
    mkdir -p "$d/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports"
    # EMR form: J01 records the STAGED input path <raw uri>/dblp-xml/sha256=<sha>/dblp.xml
    # (run-bounded-pipeline.sh input_s3; DblpExtractJob "path" -> qualified(conf, p)).
    cat > "$d/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json" <<EOF
{
  "schemaVersion": "hadoop-counters-report-v1",
  "job": "j01-dblp-extract",
  "runId": "run:v1:$T64a",
  "snapshot": "dblp-2026-11-05",
  "hadoopJobId": "job_1763632800000_0001",
  "jobRoot": "$out_uri/j01-dblp-extract/snapshot=s/run_id=t",
  "reducers": 4,
  "inputs": [
    {"index": 0, "path": "$raw_uri/dblp-xml/sha256=$SHA10K/dblp.xml", "inputRecords": ${J01_10K:-10000}, "mapAccepted": 9934},
    {"index": 1, "path": "$raw_uri/dblp-xml/sha256=$SHA5K/dblp.xml", "inputRecords": ${J01_5K:-5000}, "mapAccepted": 5000}
  ],
  "counters": {
    "org.apache.hadoop.mapreduce.JobCounter": {"TOTAL_LAUNCHED_MAPS": 2, "TOTAL_LAUNCHED_REDUCES": 4, "NUM_FAILED_MAPS": 0},
    "org.apache.hadoop.mapreduce.TaskCounter": {"MAP_INPUT_RECORDS": 15000, "REDUCE_SHUFFLE_BYTES": 6667737},
    "scholarchain.j01": {"SYNTHETIC": 1}
  }
}
EOF
  else
    local nr="${NEW_RUNS:-1}" i
    : > "$d/runs-new.txt"
    for ((i = 1; i <= nr; i++)); do printf 'run_id=run-v1-%064d\n' "$i" >> "$d/runs-new.txt"; done
    if [ "$nr" = 1 ]; then
      printf '{"stageMetrics":{"job-01":{"jobs":1,"stages":2,"tasks":8,"shuffleWriteBytes":1234,"shuffleReadBytes":1200,"inputRecords":10,"outputRecords":9}}}\n' > "$d/reports/summary.json"
    fi
  fi
}
# emr_j09 <attempt dir> [extra TaskCounter members]: an EMR-format J09 counters report (Phase 4
# j09-graph-candidate-export.counters.json shape) with 12-digit memory and S3 byte counters.
emr_j09() {
  local d="$1/reports/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=run-v1-$T64a/_reports"
  mkdir -p "$d"
  cat > "$d/counters.json" <<EOF
{
  "schemaVersion": "hadoop-counters-report-v1",
  "job": "j09-graph-candidate-export",
  "runId": "run:v1:$T64a",
  "snapshot": "dblp-2026-11-05",
  "hadoopJobId": "job_1763632800000_0009",
  "jobRoot": "s3://$B_CUR/scholarchain/dev/curated/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=run-v1-$T64a",
  "reducers": 4,
  "counters": {
    "org.apache.hadoop.mapreduce.FileSystemCounter": {
      "HDFS_BYTES_READ": 32219,
      "S3_BYTES_READ": 68693491322,
      "S3_BYTES_WRITTEN": 72710725821
    },
    "org.apache.hadoop.mapreduce.JobCounter": {"MILLIS_MAPS": 1234567, "TOTAL_LAUNCHED_MAPS": 364, "TOTAL_LAUNCHED_REDUCES": 4},
    "org.apache.hadoop.mapreduce.TaskCounter": {
      "COMMITTED_HEAP_BYTES": $HEAP12,${2:-}
      "MAP_INPUT_RECORDS": 671637,
      "PHYSICAL_MEMORY_BYTES": $PHYS12,
      "REDUCE_SHUFFLE_BYTES": 75811799,
      "SPILLED_RECORDS": 1711769,
      "VIRTUAL_MEMORY_BYTES": $VIRT12
    }
  }
}
EOF
}
# acct_ctx_oracle <file>: an INDEPENDENT account-context check (WO-15-EA-M4). It shares no pattern
# with the redactor: the text is lowercased and split into alphanumeric tokens, so camel case, '_',
# '-', spaces, XML tags, JSON quotes and escapes, and Name/Value pairs all reduce to plain word
# sequences. A token of exactly 12 digits is flagged when a token containing 'account' or 'owner'
# is among the 4 tokens before it or the 3 after it, when 'arn' is among the 4 before it, or when
# 'dkr' or 'amazonaws' is among the 3 after it. Prints the number of flagged tokens.
acct_ctx_oracle() {
  python3 -I -c '
import re, sys
with open(sys.argv[1], "rb") as fh:
    toks = re.findall(rb"[a-z0-9]+", fh.read().lower())
hits = 0
for i, tok in enumerate(toks):
    if len(tok) != 12 or not tok.isdigit():
        continue
    before, after = toks[max(0, i - 4):i], toks[i + 1:i + 4]
    if (any(b"account" in w or b"owner" in w for w in before + after) or b"arn" in before
            or b"dkr" in after or b"amazonaws" in after):
        hits += 1
print(hits)' "$1"
}
# leak_scan <dir>: prints every fake value (and 'account-context-12-digit') found in the file
# contents, the decompressed gzip contents, or the relative file names under <dir>; empty = clean.
leak_scan() {
  local dir="$1" v
  { (cd "$dir" && find . -type f ! -name '*.gz' -exec cat {} + && find . -type f -name '*.gz' -exec gzip -dc {} + && find . -type f); } > "$t/scan.txt" 2> /dev/null || true
  for v in "$FAKE_ACCT" "$FAKE_LEFTOVER" "$B_RAW" "$B_ART" "$B_CUR" "$B_LOG" "$B_PATH" "$B_DOT" "$B_S3A" "$B_ARN" "$B_VH" \
    "$WSL_ROOT_NAME" "$FAKE_USER" "$FAKE_PROFILE"; do
    ! grep -qaF -- "$v" "$t/scan.txt" || printf '%s ' "$v"
  done
  [ "$(acct_ctx_oracle "$t/scan.txt")" = 0 ] || printf 'account-context-12-digit '
}
run_count() { { find "$runs" -mindepth 1 -maxdepth 1 -type d 2> /dev/null || true; } | wc -l | tr -d ' '; }
refused_count() { { find "$refused" -mindepth 1 -maxdepth 1 -type f -name '*.json' 2> /dev/null || true; } | wc -l | tr -d ' '; }
newest_refusal() { { ls -1t "$refused"/*.json 2> /dev/null || true; } | head -n 1; }
# refuse_case <label> <expected stderr pattern> <import args>...: exit 2, no run directory, a new
# refusal record, and no fake value in stderr.
refuse_case() {
  local label="$1" pat="$2" before rbefore err rc; shift 2
  before="$(run_count)"; rbefore="$(refused_count)"
  set +e; err="$(import "$@" 2>&1 > /dev/null < /dev/null)"; rc=$?; set -e
  if [ "$rc" = 2 ] && [ "$(run_count)" = "$before" ] && [ "$(refused_count)" -gt "$rbefore" ] && grep -qE -- "$pat" <<< "$err" &&
    ! grep -qF -e "$FAKE_ACCT" -e "$FAKE_LEFTOVER" -e "$B_RAW" -e "$B_LOG" -e "$FAKE_PROFILE" -e "$FAKE_USER" -e "$t" <<< "$err"; then
    ok "$label"
  else
    ko "$label (rc=$rc)"; printf '%s\n' "$err"
  fi
}
mk_attempt hadoop "$t/ev/h/attempt-20261120T095900Z" COMPLETED
mk_attempt spark "$t/ev/s/attempt-20261120T102500Z" COMPLETED

# ---- case 1: full import succeeds and seals raw/
out="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" --note-free 2>&1)" && ko "unknown option refused" || ok "unknown option refused"
mkdir -p "$t/ev/metrics"
# The second series has a 12-digit FRACTION (a decimal, not a 12-digit number): it must not fail closed.
printf '{"MetricDataResults":[{"Id":"m0_average","Label":"YARNMemoryAvailablePercentage Average JobFlowId=j-SYNTHETIC0001","Values":[40,60]},{"Id":"m1","Label":"SyntheticDecimal JobFlowId=j-SYNTHETIC0001","Values":[0.987654321098]}]}\n' > "$t/ev/metrics/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.data-1.json"
out="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" --metrics-dir "$t/ev/metrics" 2>&1)" || true
rid="$(sed -n 's/^run_id=//p' <<< "$out")"
raw="$runs/$rid/raw"
grep -q 'outcome=succeeded' <<< "$out" && ok "full import outcome succeeded" || { ko "full import outcome succeeded"; printf '%s\n' "$out"; jq -c '.failures' "$raw/import-record.json" 2>/dev/null || true; }
[ -f "$raw/SHA256SUMS" ] && (cd "$raw" && sha256sum -c --quiet SHA256SUMS) && ok "SHA256SUMS verifies" || ko "SHA256SUMS verifies"
[ ! -w "$raw/import-record.json" ] && ok "raw is read-only" || ko "raw is read-only"
[ "$(jq -r .approval.verified "$raw/import-record.json")" = false ] && ok "test import records approval.verified=false" || ko "approval.verified=false recorded"
# ---- case 1R (WO-15-EA-M2): redaction before sealing
leaked="$(leak_scan "$raw")"
[ -d "$raw" ] && [ -z "$leaked" ] && ok "no fake account, bucket, home user, profile, or account-context number in raw/ (gzip included)" ||
  ko "no fake value in raw/ (found: ${leaked:-raw missing})"
grep -qx 'account=<redacted:account-id>' "$raw/hadoop/run-summary.txt" &&
  grep -qx 'RAW_S3_URI=s3://<redacted:bucket-[0-9]*>/scholarchain/dev/raw' "$raw/hadoop/run-config.resolved.txt" &&
  grep -qx 'EVIDENCE_ROOT=SCHOLARCHAIN_EVIDENCE_ROOT=<redacted:local-evidence-root>' "$raw/hadoop/run-config.env.txt" &&
  grep -qx 'SPARK_LOCAL_ER_DECISIONS=<redacted:local-runs-root>/er-exp-a-20261121T223026Z/decisions-run' "$raw/spark/run-config.resolved.txt" &&
  ok "placeholders keep the structure (s3:// prefix, object paths, path suffixes)" || ko "placeholders keep the structure"
gz="$(gzip -dc "$raw/hadoop/step-logs/s-hadoop1/controller.gz" 2>/dev/null || true)"
grep -q 's3://<redacted:bucket-[0-9]*>/logs/' <<< "$gz" && grep -q 'arn:aws:iam::<redacted:account-id>:role' <<< "$gz" &&
  grep -q -- '--profile <redacted:aws-profile>' <<< "$gz" && [ "$(grep -o '<redacted:local-home>' <<< "$gz" | wc -l | tr -d ' ')" -ge 2 ] &&
  ok "gzip step log redacted (scanned bucket, ARN account, profile, home paths)" || { ko "gzip step log redacted"; printf '%s\n' "$gz"; }
cmp -s "$raw/hadoop/run-config.conf" "$t/ev/h/attempt-20261120T095900Z/run-config.conf" && ok "run-config.conf (env: references only) is copied unchanged" || ko "run-config.conf copied unchanged"
red="$raw/redaction-record.json"
jq -e --arg rid "$rid" '.schemaVersion == "scholarchain-experiment-redaction-v1" and .runId == $rid
  and (.files | type == "array" and length > 0)
  and all(.files[]; (.path | type == "string") and (.originalSha256 | test("^[0-9a-f]{64}$")) and (.redactedSha256 | test("^[0-9a-f]{64}$"))
        and .originalSha256 != .redactedSha256 and (.placeholderKinds | length > 0)
        and all(.placeholderKinds[]; test("^(account-id|bucket-[0-9]+|local-runs-root|local-evidence-root|local-path-[0-9]+|local-home|aws-profile)$")))
  and ([.files[].path] as $p | ["hadoop/run-config.env.txt", "hadoop/run-config.resolved.txt", "hadoop/run-summary.txt",
       "spark/run-config.env.txt", "spark/run-config.resolved.txt", "spark/run-summary.txt", "hadoop/steps.json",
       "hadoop/step-logs/s-hadoop1/controller.gz", "hadoop/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json"] | all(. as $n | $p | index($n)))
  and (.resolvedConfig | length == 2 and all(.[]; .originalMatchesResolvedConfigSha256 == true and .redactedMatchesResolvedConfigSha256 == false))
  and (.valuesFound.accountIds == 1) and (.valuesFound.bucketsFromResolvedValues == 3) and (.valuesFound.buckets == 4)
  and (.failClosed.accountContextPatterns | type == "object" and (keys | index("arn") != null and index("key") != null))' "$red" > /dev/null &&
  ok "redaction-record.json has the required shape" || { ko "redaction-record.json has the required shape"; { jq -c . "$red" 2>/dev/null | head -c 3000; echo; } || true; }
digests_ok=1
while IFS=$'\t' read -r p o rd; do
  [ "$(sha_of "$raw/$p")" = "$rd" ] || digests_ok=0
  case "$p" in hadoop/*) ev="$t/ev/h/attempt-20261120T095900Z/${p#hadoop/}" ;; spark/*) ev="$t/ev/s/attempt-20261120T102500Z/${p#spark/}" ;; *) ev="$t/ev/metrics/${p#metrics/}" ;; esac
  [ "$(sha_of "$ev")" = "$o" ] || digests_ok=0
done < <(jq -r '.files[] | [.path, .originalSha256, .redactedSha256] | @tsv' "$red")
[ "$digests_ok" = 1 ] && ok "record digests: original = evidence-root file, redacted = raw/ file" || ko "record digests: original = evidence-root file, redacted = raw/ file"
[ "$(jq -r '.redaction.filesRedacted' "$raw/import-record.json")" = "$(jq '.files | length' "$red")" ] &&
  [ "$(jq -r '.redaction.sha256' "$raw/import-record.json")" = "$(sha_of "$red")" ] &&
  ok "import-record.json points at the redaction record" || ko "import-record.json points at the redaction record"
rsum_h="$(sed -n 's/^resolvedConfigSha256=//p' "$raw/hadoop/run-summary.txt" 2>/dev/null || true)"
jq -e '[.checks[] | select(.passed == true) | .name] | index("hadoop.resolved-sha256") != null and index("spark.resolved-sha256") != null and index("redaction") != null' "$raw/import-record.json" > /dev/null &&
  [ "$(sha_of "$raw/hadoop/run-config.resolved.txt")" != "$rsum_h" ] &&
  [ "$(sha_of "$t/ev/h/attempt-20261120T095900Z/run-config.resolved.txt")" = "$rsum_h" ] &&
  ok "resolved-sha256 passes against the original while the raw copy no longer hashes to it" || ko "resolved-sha256 passes against the original"
# ---- case 2: re-import of the same evidence is refused (deterministic run ID)
set +e; import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s/attempt-20261120T102500Z" > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && ok "re-import refused (exit 2)" || ko "re-import refused (got $rc)"
# ---- case 3: --no-approval-check against this checkout is refused
# The checkout's own runs/ and refused/ (committed imported runs exist since Phase 15) must not change.
src_state() { ls -A "$src/experiments/exp-a-pipeline-baseline/runs" "$src/experiments/exp-a-pipeline-baseline/refused" 2>&1 || true; }
src_before="$(src_state)"
set +e; bash "$src/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh" --phase 15 --no-approval-check --note x > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && ok "approval bypass refused on the real checkout" || ko "approval bypass refused on the real checkout (got $rc)"
[ "$(src_state)" = "$src_before" ] && ok "real checkout untouched" || ko "real checkout untouched"
# ---- case 4: failed spark attempt is kept and the run is partial
mk_attempt spark "$t/ev/s2/attempt-20261120T110000Z" FAILED
out2="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s2/attempt-20261120T110000Z" 2>&1)" || true
grep -q 'outcome=partial' <<< "$out2" && ok "failed spark attempt -> outcome partial" || { ko "failed spark attempt -> outcome partial"; printf '%s\n' "$out2"; }
rid2="$(sed -n 's/^run_id=//p' <<< "$out2")"
rec2="$runs/$rid2/raw/import-record.json"
jq -e '[.failures[].message] | any(test("spark step .* ended FAILED"))' "$rec2" > /dev/null && ok "failed step recorded in failures[]" || ko "failed step recorded in failures[]"
jq -e '.limitations | length == 1' "$rec2" > /dev/null && ok "missing metrics recorded as a limitation" || ko "missing metrics recorded as a limitation"
# ---- case 5: note-only import (no evidence) is recorded as failed
out3="$(import --note "hadoop run refused before EVIDENCE" 2>&1)" || true
grep -q 'outcome=failed' <<< "$out3" && ok "note-only import -> outcome failed" || { ko "note-only import -> outcome failed"; printf '%s\n' "$out3"; }
# ---- case 6: derive is deterministic and refuses tampered raw data
run="$runs/$rid"
python3 -I "$der" --run-dir "$run" > /dev/null && cp -R "$r/experiments/exp-a-pipeline-baseline/derived/$rid" "$t/d1" &&
  python3 -I "$der" --run-dir "$run" > /dev/null && diff -r "$t/d1" "$r/experiments/exp-a-pipeline-baseline/derived/$rid" > /dev/null &&
  ok "derive is byte-identical on rerun" || ko "derive is byte-identical on rerun"
[ "$(jq -r '.hadoop.MAP_INPUT_RECORDS' "$t/d1/summary.json")" = 15000 ] && ok "derived Hadoop input records" || ko "derived Hadoop input records"
[ "$(jq -r '.spark.tasks' "$t/d1/summary.json")" = 8 ] && ok "derived Spark tasks" || ko "derived Spark tasks"
grep -q $'YARNMemoryAvailablePercentage.*\t2\t50' "$t/d1/cloudwatch.tsv" && grep -q $'SyntheticDecimal.*\t1\t0.9877\t0.987654321098' "$t/d1/cloudwatch.tsv" &&
  ok "derived CloudWatch summary (a 12-digit decimal fraction is kept intact)" || { ko "derived CloudWatch summary"; cat "$t/d1/cloudwatch.tsv" 2>/dev/null || true; }
[ "$(jq -r '.hadoop.stepWallSecondsSum' "$t/d1/summary.json")" = 1230 ] && ok "derived step duration 1230 s" || ko "derived step duration"
plots=1; for p in step-durations hadoop-records spark-shuffle; do [ -s "$t/d1/plots/$p.svg" ] || plots=0; done
[ "$plots" = 1 ] && ok "plots written" || ko "plots written"
cp -R "$run" "$runs/tampered"; chmod -R u+w "$runs/tampered"
printf 'x' >> "$runs/tampered/raw/hadoop/run-summary.txt"
set +e; err="$(python3 -I "$der" --run-dir "$runs/tampered" 2>&1 > /dev/null)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'checksum mismatch' <<< "$err" && ok "derive refuses tampered raw (exit 2, checksum mismatch)" || ko "derive refuses tampered raw (got $rc: $err)"
rm -rf "$runs/tampered"
# ---- case 6R (WO-15-EA-M2): derive works on redacted raw, leaks nothing, and needs the record
jq -e '.redaction.filesRedacted > 0 and (.redaction.resolvedConfigRedactedDiffers == ["hadoop", "spark"])
  and (.redaction.resolvedConfigOriginalMatches == ["hadoop", "spark"]) and (.redaction.placeholderKinds | index("account-id") != null)' "$t/d1/summary.json" > /dev/null &&
  ok "derived summary reports the redaction" || { ko "derived summary reports the redaction"; jq -c '.redaction' "$t/d1/summary.json" 2>/dev/null || true; }
leaked="$(leak_scan "$t/d1")"
[ -z "$leaked" ] && ok "derived outputs hold no fake value" || ko "derived outputs hold no fake value (found: $leaked)"
# The same run ID under a second throwaway experiments tree (derive requires runs/<runId>), resealed
# without the record, so only the missing record can cause the refusal.
alt="$t/alt/experiments/exp-a-pipeline-baseline/runs/$rid"
mkdir -p "$(dirname "$alt")" && cp -R "$run" "$alt" && chmod -R u+w "$alt"
rm -f "$alt/raw/redaction-record.json"
(cd "$alt/raw" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$alt/raw/SHA256SUMS"
set +e; err="$(python3 -I "$der" --run-dir "$alt" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" 2>&1 > /dev/null)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'redaction-record.json missing' <<< "$err" && [ ! -e "$t/alt/experiments/exp-a-pipeline-baseline/derived/$rid" ] &&
  ok "derive refuses a sealed raw/ without redaction-record.json" || ko "derive refuses raw/ without the redaction record (got $rc: $err)"
# ---- case 6F (WO-15-EA-CLOSE-2): a failed step's recorded EMR cause reaches steps.tsv and results.md
der_dir="$r/experiments/exp-a-pipeline-baseline/derived"
# col <tsv> <arm> <column number>: that column of the arm's single row
col() { awk -F'\t' -v a="$2" -v c="$3" 'NR > 1 && $1 == a { print $c }' "$1"; }
# A completed run: the failure column exists, is empty for every step, and no arm-failed limitation.
[ "$(head -n 1 "$t/d1/steps.tsv")" = $'arm\tstepId\tname\tstate\tstartUtc\tendUtc\tdurationSeconds\tfailure' ] &&
  [ "$(awk -F'\t' 'NR > 1 && (NF != 8 || $8 != "")' "$t/d1/steps.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  [ "$(awk 'NR > 1' "$t/d1/steps.tsv" | wc -l | tr -d ' ')" = 2 ] && ! grep -q 'arm failed: EMR step' "$t/d1/results.md" &&
  ok "CLOSE-2 completed steps: steps.tsv failure column present and empty; no arm-failed limitation" ||
  { ko "CLOSE-2 completed steps: empty failure column"; cat "$t/d1/steps.tsv" 2> /dev/null || true; }
# A FAILED Spark step with FailureDetails (Reason, a Message with a tab and newlines, a LogFile URI
# naming a bucket that the importer redacts).
FAIL_DETAILS='{"Reason":"Unknown Error.","Message":"Exception in thread \"main\" java.lang.IllegalStateException: no author-affiliations table\n\tat Main.run(Main.scala:42)\n","LogFile":"s3://'"$B_LOG"'/logs/j-SYNTHETIC0001/steps/s-spark1/stderr.gz"}' \
  mk_attempt spark "$t/ev/sF/attempt-20261120T111500Z" FAILED
outF="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/sF/attempt-20261120T111500Z" 2>&1)" || true
ridF="$(sed -n 's/^run_id=//p' <<< "$outF")"
recF="$runs/$ridF/raw/import-record.json"
# The import stores .Status.FailureDetails unchanged as steps[].failure, from the redacted copy.
logF="$(jq -r '.steps[] | select(.arm == "spark") | .failure.LogFile' "$recF" 2> /dev/null || true)"
grep -q 'outcome=partial' <<< "$outF" &&
  jq -e '[.steps[] | select(.arm == "spark") | .failure | keys] == [["LogFile", "Message", "Reason"]]
    and ([.steps[] | select(.arm == "hadoop") | .failure] == [null])' "$recF" > /dev/null &&
  [[ "$logF" =~ ^s3://\<redacted:bucket-[0-9]+\>/logs/j-SYNTHETIC0001/steps/s-spark1/stderr\.gz$ ]] &&
  ok "CLOSE-2 import stores steps[].failure as the redacted FailureDetails (Reason, Message, LogFile); null for a completed step" ||
  { ko "CLOSE-2 import stores steps[].failure"; printf '%s\n' "$outF"; jq -c '.steps' "$recF" 2> /dev/null || true; }
causeF="Reason: Unknown Error.; Message: Exception in thread \"main\" java.lang.IllegalStateException: no author-affiliations table\\n\\tat Main.run(Main.scala:42)\\n; LogFile: $logF"
python3 -I "$der" --run-dir "$runs/$ridF" > /dev/null && cp -R "$der_dir/$ridF" "$t/dF" &&
  python3 -I "$der" --run-dir "$runs/$ridF" > /dev/null && diff -r "$t/dF" "$der_dir/$ridF" > /dev/null &&
  ok "CLOSE-2 derive on a run with a failure cause is byte-identical on rerun" || ko "CLOSE-2 derive on a run with a failure cause is byte-identical on rerun"
[ "$(col "$t/dF/steps.tsv" spark 8)" = "$causeF" ] && [ "$(col "$t/dF/steps.tsv" spark 4)" = FAILED ] &&
  [ "$(col "$t/dF/steps.tsv" hadoop 8)" = "" ] && [ "$(awk -F'\t' 'NF != 8' "$t/dF/steps.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  [ "$(wc -l < "$t/dF/steps.tsv" | tr -d ' ')" = 3 ] &&
  ok "CLOSE-2 steps.tsv: the failed Spark step carries the escaped cause (tab and newlines escaped, one line); the completed Hadoop step is empty" ||
  { ko "CLOSE-2 steps.tsv failure column"; cat -A "$t/dF/steps.tsv" 2> /dev/null || true; printf 'want: %s\n' "$causeF"; }
grep -qF -- "STEPS: spark step s-spark1 ended FAILED (recorded cause: $causeF)" "$t/dF/results.md" &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; recorded cause: $causeF." "$t/dF/results.md" &&
  [ "$(grep -c 'arm failed: EMR step' "$t/dF/results.md")" = 1 ] &&
  ok "CLOSE-2 results.md: the cause next to 'spark step s-spark1 ended FAILED' and in one arm-failed limitation" ||
  { ko "CLOSE-2 results.md failure cause"; sed -n '/## Failures/,$p' "$t/dF/results.md" 2> /dev/null || true; }
leaked="$(leak_scan "$t/dF")"
[ -z "$leaked" ] && ok "CLOSE-2 derived outputs with a quoted failure cause hold no fake value" || ko "CLOSE-2 derived outputs hold no fake value (found: $leaked)"
# A FAILED Spark step without FailureDetails (case 4's run): no cause is invented.
python3 -I "$der" --run-dir "$runs/$rid2" > /dev/null || true
d2="$der_dir/$rid2"
[ "$(jq -c '[.steps[] | select(.arm == "spark") | .failure]' "$rec2")" = '[null]' ] &&
  [ "$(col "$d2/steps.tsv" spark 8)" = absent ] && [ "$(col "$d2/steps.tsv" hadoop 8)" = "" ] &&
  grep -qF -- "STEPS: spark step s-spark1 ended FAILED (no failure cause was recorded by EMR)" "$d2/results.md" &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; no failure cause was recorded by EMR." "$d2/results.md" &&
  ! grep -q 'recorded cause' "$d2/results.md" &&
  ok "CLOSE-2 a failed step without FailureDetails: 'absent' in steps.tsv and 'no failure cause was recorded by EMR' in results.md" ||
  { ko "CLOSE-2 a failed step without FailureDetails"; cat "$d2/steps.tsv" 2> /dev/null || true; sed -n '/## Failures/,$p' "$d2/results.md" 2> /dev/null || true; }
# derive never emits an unredacted value from a failure field: a forged, resealed record whose
# LogFile names a raw bucket or whose Message holds a home path is refused, the value not printed.
# The last case puts a line break between the key and the number (jq "\n"): the decoded value has a
# barrier there, the escaped value written to steps.tsv and results.md does not.
n=0
for forged in ".LogFile = \"s3://$B_LOG/x\"|unredacted bucket reference" ".Message = \"cwd $FAKE_HOME/w\"|unredacted home path" \
  ".LogFile = \"arn:aws:s3:::$B_ARN/x\"|unredacted bucket ARN" ".Message = \"caller account $FAKE_LEFTOVER\"|unredacted account-context number" \
  ".LogFile = \"https://$B_VH.s3.us-east-1.amazonaws.com/x\"|unredacted virtual-host bucket" \
  ".LogFile = \"https://s3.us-east-1.amazonaws.com/$B_PATH/x\"|unredacted path-style bucket" \
  ".Message = \"owner:\\n$FAKE_LEFTOVER\"|unredacted account-context number"; do
  n=$((n + 1)); alt="$t/altF$n/experiments/exp-a-pipeline-baseline/runs/$ridF"
  mkdir -p "$(dirname "$alt")" && cp -R "$runs/$ridF" "$alt" && chmod -R u+w "$alt"
  jq "(.steps[] | select(.arm == \"spark\") | .failure) |= (${forged%%|*})" "$alt/raw/import-record.json" > "$t/forged.json" && mv "$t/forged.json" "$alt/raw/import-record.json"
  (cd "$alt/raw" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$alt/raw/SHA256SUMS"
  set +e; err="$(python3 -I "$der" --run-dir "$alt" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" 2>&1 > /dev/null)"; rc=$?; set -e
  [ "$rc" = 2 ] && grep -qF "holds an ${forged#*|}" <<< "$err" &&
    ! grep -qF -e "$B_LOG" -e "$FAKE_USER" -e "$B_ARN" -e "$B_VH" -e "$B_PATH" -e "$FAKE_LEFTOVER" <<< "$err" &&
    [ ! -e "$t/altF$n/experiments/exp-a-pipeline-baseline/derived" ] &&
    ok "CLOSE-2 derive refuses a failure field with an ${forged#*|} (case $n; exit 2, value not printed, nothing written)" ||
    ko "CLOSE-2 derive refuses a failure field with an ${forged#*|} ($n; got $rc: $err)"
done
# Recorded text with a tab, a line break, NEL (U+0085), and U+2028 in steps.tsv name, checks.tsv
# detail, and failures.tsv message is escaped: every row keeps the header's column count, and no
# derived table or results.md line is split by str.splitlines().
alt="$t/altE/experiments/exp-a-pipeline-baseline/runs/$ridF"
mkdir -p "$(dirname "$alt")" && cp -R "$runs/$ridF" "$alt" && chmod -R u+w "$alt"
# NEL is code point 133 and the separators 8232 and 8233 (built with implode, so this file holds
# only ASCII); BS is one backslash, TAB one tab.
BS='\' TAB=$'\t'
jq '([133] | implode) as $nel | ([8232] | implode) as $ls | ([8233] | implode) as $ps
  | (.steps[] | select(.arm == "hadoop") | .name) = "hadoop\tmain\nx" + $nel + "y" + $ls + "z"
  | .checks += [{name: "synthetic.escape", passed: false, detail: "d1\td2\nd3\\d4"}]
  | .failures += [{at: "2026-11-20T00:00:00Z", step: "NOTE", message: ("m1\tm2\r\nm3" + $ps + "m4")}]' "$alt/raw/import-record.json" > "$t/forged.json" &&
  mv "$t/forged.json" "$alt/raw/import-record.json"
(cd "$alt/raw" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$alt/raw/SHA256SUMS"
dE="$t/altE/experiments/exp-a-pipeline-baseline/derived/$ridF"
set +e; python3 -I "$der" --run-dir "$alt" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" > /dev/null 2>&1; rc=$?; set -e
split_lines() { python3 -I -c 'import sys; t = open(sys.argv[1], encoding="utf-8").read(); print(len(t.splitlines()) - t.count("\n"))' "$1"; }
msgE="m1${BS}tm2${BS}r${BS}nm3${BS}u2029m4"
[ "$rc" = 0 ] &&
  [ "$(awk -F'\t' 'NF != 8' "$dE/steps.tsv" | wc -l | tr -d ' ')" = 0 ] && [ "$(wc -l < "$dE/steps.tsv" | tr -d ' ')" = 3 ] &&
  [ "$(awk -F'\t' 'NF != 3' "$dE/checks.tsv" | wc -l | tr -d ' ')" = 0 ] && [ "$(awk -F'\t' 'NF != 3' "$dE/failures.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  [ "$(col "$dE/steps.tsv" hadoop 3)" = "hadoop${BS}tmain${BS}nx${BS}x85y${BS}u2028z" ] &&
  grep -qxF -- "synthetic.escape${TAB}False${TAB}d1${BS}td2${BS}nd3${BS}${BS}d4" "$dE/checks.tsv" &&
  grep -qxF -- "2026-11-20T00:00:00Z${TAB}NOTE${TAB}$msgE" "$dE/failures.tsv" &&
  grep -qxF -- "- 2026-11-20T00:00:00Z NOTE: $msgE" "$dE/results.md" &&
  [ "$(for f in steps.tsv checks.tsv failures.tsv results.md; do split_lines "$dE/$f"; done | sort -u)" = 0 ] &&
  ok "CLOSE-2 tab, line breaks, NEL, and U+2028/U+2029 in step name, check detail, and failure message are escaped; column counts kept" ||
  { ko "CLOSE-2 escaping of step name, check detail, failure message (rc=$rc)"; cat -A "$dE/steps.tsv" "$dE/checks.tsv" "$dE/failures.tsv" 2> /dev/null | head -40 || true; }
# ---- case 6S (WO-15-EA-CLOSE-5): a FAILED step without FailureDetails takes its cause from the
# first exception header of its own sealed stderr.gz (log4j prefix stripped, never "Caused by:"),
# labelled as such; FailureDetails still wins; no header gives the no-cause text with a note.
S_LINE='java.lang.IllegalStateException: synthetic outer failure'
STDERR_TEXT=$'26/11/20 10:20:01 INFO SparkContext: Running Spark version 3.5.0-amzn-0\n26/11/20 10:20:02 INFO Synthetic: retries on Exception and Error\n26/11/20 10:20:29 ERROR ApplicationMaster: '"$S_LINE"$'\n\tat scholarchain.Main.run(Main.scala:42)\nCaused by: java.io.IOException: synthetic inner cause\n\tat scholarchain.Inner.call(Inner.scala:7)\nException in thread "main" java.lang.RuntimeException: synthetic later failure\n' \
  mk_attempt spark "$t/ev/s5/attempt-20261120T113000Z" FAILED
outS="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s5/attempt-20261120T113000Z" 2>&1)" || true
ridS="$(sed -n 's/^run_id=//p' <<< "$outS")"
dS="$der_dir/$ridS"
causeS="stderr (first exception message): $S_LINE"
grep -q 'outcome=partial' <<< "$outS" && [ -f "$runs/$ridS/raw/spark/step-logs/s-spark1/stderr.gz" ] &&
  [ "$(jq -c '[.steps[] | select(.arm == "spark") | .failure]' "$runs/$ridS/raw/import-record.json")" = '[null]' ] &&
  python3 -I "$der" --run-dir "$runs/$ridS" > /dev/null && cp -R "$dS" "$t/dS" &&
  python3 -I "$der" --run-dir "$runs/$ridS" > /dev/null && diff -r "$t/dS" "$dS" > /dev/null &&
  [ "$(col "$dS/steps.tsv" spark 8)" = "$causeS" ] && [ "$(awk -F'\t' 'NF != 8' "$dS/steps.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  grep -qF -- "STEPS: spark step s-spark1 ended FAILED (EMR recorded no FailureDetails; $causeS)" "$dS/results.md" &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; EMR recorded no FailureDetails; $causeS." "$dS/results.md" &&
  ! grep -qE 'synthetic (inner cause|later failure)|ERROR ApplicationMaster|recorded cause' "$dS/steps.tsv" "$dS/results.md" &&
  [ -z "$(leak_scan "$t/dS")" ] &&
  ok "CLOSE-5 null FailureDetails: the first log4j-prefixed exception line of stderr.gz is the labelled cause in steps.tsv and results.md (byte-identical rerun)" ||
  { ko "CLOSE-5 stderr fallback cause"; printf '%s\n' "$outS"; cat -A "$dS/steps.tsv" 2> /dev/null || true; grep -n 'FAILED' "$dS/results.md" 2> /dev/null || true; }
# FailureDetails present: it is quoted, the stderr exception line is not.
STDERR_TEXT="Exception in thread \"main\" $S_LINE"$'\n' FAIL_DETAILS='{"Reason":"Synthetic reason.","Message":"synthetic message"}' \
  mk_attempt spark "$t/ev/s6/attempt-20261120T114000Z" FAILED
outW="$(import --hadoop-attempt "$t/ev/h/attempt-20261120T095900Z" --spark-attempt "$t/ev/s6/attempt-20261120T114000Z" 2>&1)" || true
ridW="$(sed -n 's/^run_id=//p' <<< "$outW")"
dW="$der_dir/$ridW"
[ -f "$runs/$ridW/raw/spark/step-logs/s-spark1/stderr.gz" ] && python3 -I "$der" --run-dir "$runs/$ridW" > /dev/null &&
  [ "$(col "$dW/steps.tsv" spark 8)" = "Reason: Synthetic reason.; Message: synthetic message" ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; recorded cause: Reason: Synthetic reason.; Message: synthetic message." "$dW/results.md" &&
  ! grep -qF -e 'stderr (first exception message)' -e 'synthetic outer failure' "$dW/steps.tsv" "$dW/results.md" &&
  ok "CLOSE-5 FailureDetails present still wins over stderr.gz" ||
  { ko "CLOSE-5 FailureDetails wins"; printf '%s\n' "$outW"; cat -A "$dW/steps.tsv" 2> /dev/null || true; }
# stderr_case <n> <gz file>: case 4's run (FAILED Spark step, null FailureDetails) with its stderr.gz
# replaced by <gz file> and raw/ resealed; sets dS2 (derived dir), rcS (derive exit), errS (stderr).
stderr_case() {
  local alt="$t/altS$1/experiments/exp-a-pipeline-baseline/runs/$rid2"
  mkdir -p "$(dirname "$alt")" && cp -R "$runs/$rid2" "$alt" && chmod -R u+w "$alt"
  mkdir -p "$alt/raw/spark/step-logs/s-spark1" && cp "$2" "$alt/raw/spark/step-logs/s-spark1/stderr.gz"
  (cd "$alt/raw" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$alt/raw/SHA256SUMS"
  dS2="$t/altS$1/experiments/exp-a-pipeline-baseline/derived/$rid2"
  set +e; errS="$(python3 -I "$der" --run-dir "$alt" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" 2>&1 > /dev/null)"; rcS=$?; set -e
}
# No exception header (a "Caused by:" line and an INFO line naming Exception do not count).
printf '26/11/20 10:20:01 INFO SparkContext: retries on Exception\nCaused by: java.io.IOException: synthetic inner cause\n\tat x.y(z)\n' | gzip -n > "$t/s-none.gz"
stderr_case 1 "$t/s-none.gz"
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = absent ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; no failure cause was recorded by EMR; stderr.gz holds no exception line." "$dS2/results.md" &&
  grep -qF -- "STEPS: spark step s-spark1 ended FAILED (no failure cause was recorded by EMR; stderr.gz holds no exception line)" "$dS2/results.md" &&
  ! grep -qF 'stderr (first exception message)' "$dS2/results.md" &&
  ok "CLOSE-5 stderr.gz without an exception header gives the no-cause text, noting stderr.gz was read" ||
  { ko "CLOSE-5 stderr.gz without an exception header (rc=$rcS: $errS)"; grep -n 'FAILED' "$dS2/results.md" 2> /dev/null || true; }
# A forged unredacted bucket in the exception line (header, and a continuation line at the cut) is refused.
n=1
for forged in "Exception in thread \"main\" java.io.IOException: cannot read s3://$B_LOG/x|unredacted bucket reference" \
  "java.lang.IllegalStateException: $(printf 'y%.0s' $(seq 1 250))"$'\n'"see https://$B_VH.s3.us-east-1.amazonaws.com/x|unredacted virtual-host bucket"; do
  n=$((n + 1))
  printf '%s\n' "${forged%%|*}" | gzip -n > "$t/s-forged.gz"
  stderr_case "$n" "$t/s-forged.gz"
  [ "$rcS" = 2 ] && grep -qF "raw/spark/step-logs/s-spark1/stderr.gz exception line holds an ${forged##*|}" <<< "$errS" &&
    ! grep -qF -e "$B_LOG" -e "$B_VH" <<< "$errS" && [ ! -e "$t/altS$n/experiments/exp-a-pipeline-baseline/derived" ] &&
    ok "CLOSE-5 derive refuses a stderr exception line with an ${forged##*|} (exit 2, value not printed, nothing written)" ||
    ko "CLOSE-5 derive refuses a stderr exception line with an ${forged##*|} (got $rcS: $errS)"
done
# Truncation at 300 characters with the marker; a continuation line is kept, joined by an escaped LF.
long="$(printf 'x%.0s' $(seq 1 400))"
printf '26/11/20 10:20:29 ERROR ApplicationMaster: org.apache.spark.SparkException: [INTERNAL_ERROR] \nFailure when resolving:\n%s\n\tat a.b(c)\n' "$long" | gzip -n > "$t/s-long.gz"
stderr_case 4 "$t/s-long.gz"
wantT="org.apache.spark.SparkException: [INTERNAL_ERROR] \\nFailure when resolving:\\n$(printf 'x%.0s' $(seq 1 225)) [truncated at 300 characters]"
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = "stderr (first exception message): $wantT" ] &&
  [ "$(awk -F'\t' 'NF != 8' "$dS2/steps.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; EMR recorded no FailureDetails; stderr (first exception message): $wantT." "$dS2/results.md" &&
  ok "CLOSE-5 a long exception message is cut at 300 characters with the marker, continuation joined by an escaped LF" ||
  { ko "CLOSE-5 truncation (rc=$rcS: $errS)"; cat -A "$dS2/steps.tsv" 2> /dev/null || true; }
# A stderr.gz that cannot be decompressed gives the no-cause text with that note (not a crash).
printf 'not gzip' > "$t/s-bad.gz"
stderr_case 5 "$t/s-bad.gz"
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = absent ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; no failure cause was recorded by EMR; stderr.gz could not be decompressed." "$dS2/results.md" &&
  ok "CLOSE-5 an undecompressable stderr.gz gives the no-cause text with a note" || ko "CLOSE-5 undecompressable stderr.gz (rc=$rcS: $errS)"
# The 64 MiB scan cap: a header only after 64 MiB of decompressed bytes is not read; the note says so.
{ head -c 67108864 /dev/zero | tr '\0' 'a'; printf '\nException in thread "main" java.lang.IllegalStateException: past the cap\n'; } | gzip -n > "$t/s-cap.gz"
stderr_case 6 "$t/s-cap.gz"
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = absent ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; no failure cause was recorded by EMR; stderr.gz holds no exception line in its first 64 MiB (scan cap reached)." "$dS2/results.md" &&
  ! grep -qF 'past the cap' "$dS2/results.md" &&
  ok "CLOSE-5 a header beyond the 64 MiB scan cap is not read; the no-cause text notes the cap" || ko "CLOSE-5 scan cap (rc=$rcS: $errS)"
# Stop conditions (review R1): the exception line followed DIRECTLY by each terminator, then a line
# that a missing terminator rule would keep; only the exception line itself may be quoted.
S_HEAD='java.lang.IllegalStateException: synthetic stop test'
n=10
for stop in 'Caused by: java.io.IOException: synthetic inner|Caused by:' $'\tSuppressed: java.lang.Exception: synthetic suppressed|Suppressed:' \
  $'\t... 12 more|... N more' '|an empty line' '26/11/20 10:20:30 INFO Synthetic: next log line|a log4j-prefixed line' \
  $'\tat scholarchain.Main.run(Main.scala:42)|a stack frame'; do
  n=$((n + 1))
  printf '%s\n%s\nsynthetic kept only without the stop rule\n' "$S_HEAD" "${stop%%|*}" | gzip -n > "$t/s-stop.gz"
  stderr_case "$n" "$t/s-stop.gz"
  [ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = "stderr (first exception message): $S_HEAD" ] &&
    ! grep -qF 'synthetic kept only' "$dS2/results.md" &&
    ok "CLOSE-5 the message stops before ${stop##*|}" ||
    { ko "CLOSE-5 the message stops before ${stop##*|} (rc=$rcS: $errS)"; cat -A "$dS2/steps.tsv" 2> /dev/null | tail -n 1 || true; }
done
# CRLF line ends: the CR is removed from the exception line and from its continuation line.
printf 'Exception in thread "main" %s\r\ncontinued detail\r\n\tat a.b(c)\r\n' "$S_HEAD" | gzip -n > "$t/s-crlf.gz"
stderr_case 20 "$t/s-crlf.gz"
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = "stderr (first exception message): Exception in thread \"main\" $S_HEAD\\ncontinued detail" ] &&
  ok "CLOSE-5 a CRLF stderr.gz: CR removed from every line, continuation kept" ||
  { ko "CLOSE-5 CRLF stderr.gz (rc=$rcS: $errS)"; cat -A "$dS2/steps.tsv" 2> /dev/null | tail -n 1 || true; }
# A truncated gzip stream (EOFError while decompressing): no cause, with the note; nothing quoted.
printf 'Exception in thread "main" %s\n' "$S_HEAD" | gzip -n > "$t/s-full.gz"
head -c $(( $(wc -c < "$t/s-full.gz") - 12 )) "$t/s-full.gz" > "$t/s-trunc.gz"
python3 -I -c 'import gzip, sys
try:
    gzip.open(sys.argv[1]).read()
except EOFError:
    print("EOFError")' "$t/s-trunc.gz" > "$t/eof.txt" 2>&1 || true
stderr_case 21 "$t/s-trunc.gz"
[ "$(cat "$t/eof.txt")" = EOFError ] && [ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = absent ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1 (spark main) ended FAILED; no failure cause was recorded by EMR; stderr.gz could not be decompressed." "$dS2/results.md" &&
  ! grep -qF 'synthetic stop test' "$dS2/results.md" &&
  ok "CLOSE-5 a truncated gzip (EOFError) gives the no-cause text with a note" || ko "CLOSE-5 truncated gzip (eof=$(cat "$t/eof.txt"), rc=$rcS: $errS)"
# An invalid step ID in the record: "s-spark1/../s-evil" would resolve to step-logs/s-evil/stderr.gz,
# which holds an exception line; it is not read.
alt="$t/altS22/experiments/exp-a-pipeline-baseline/runs/$rid2"
mkdir -p "$(dirname "$alt")" && cp -R "$runs/$rid2" "$alt" && chmod -R u+w "$alt"
jq '(.steps[] | select(.arm == "spark") | .id) = "s-spark1/../s-evil"' "$alt/raw/import-record.json" > "$t/forged.json" && mv "$t/forged.json" "$alt/raw/import-record.json"
mkdir -p "$alt/raw/spark/step-logs/s-evil" && cp "$t/s-full.gz" "$alt/raw/spark/step-logs/s-evil/stderr.gz"
(cd "$alt/raw" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$alt/raw/SHA256SUMS"
dS2="$t/altS22/experiments/exp-a-pipeline-baseline/derived/$rid2"
set +e; errS="$(python3 -I "$der" --run-dir "$alt" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" 2>&1 > /dev/null)"; rcS=$?; set -e
[ "$rcS" = 0 ] && [ "$(col "$dS2/steps.tsv" spark 8)" = absent ] &&
  grep -qxF -- "- The Spark arm failed: EMR step s-spark1/../s-evil (spark main) ended FAILED; no failure cause was recorded by EMR." "$dS2/results.md" &&
  ! grep -qF 'synthetic stop test' "$dS2/steps.tsv" "$dS2/results.md" &&
  ok "CLOSE-5 an invalid step ID (path traversal) reads no stderr.gz" || { ko "CLOSE-5 invalid step ID (rc=$rcS: $errS)"; cat "$dS2/steps.tsv" 2> /dev/null || true; }
# The step ID must match fully: "s-ABC" plus a trailing newline is refused even when a directory of
# that exact name exists (unit check on stderr_exception; the valid "s-ABC" is the control).
u="$t/unit/raw/spark/step-logs"
mkdir -p "$u/s-ABC" "$u/s-ABC"$'\n'
cp "$t/s-full.gz" "$u/s-ABC/stderr.gz" && cp "$t/s-full.gz" "$u/s-ABC"$'\n'"/stderr.gz"
unitS="$(python3 -I -c 'import importlib.util, sys
spec = importlib.util.spec_from_file_location("derive_under_test", sys.argv[1])
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
print(repr(m.stderr_exception(sys.argv[2], {"arm": "spark", "id": "s-ABC\n"})))
print(m.stderr_exception(sys.argv[2], {"arm": "spark", "id": "s-ABC"})[0])' "$der" "$t/unit/raw" 2>&1)" || true
[ "$unitS" = "(None, None)"$'\n'"Exception in thread \"main\" $S_HEAD" ] &&
  ok "CLOSE-5 a step ID with a trailing newline is refused (fullmatch); the valid ID is read" || { ko "CLOSE-5 step ID fullmatch"; printf '%s\n' "$unitS"; }
rm -rf "$t"/altS* "$t/unit"
# ---- case 7 (WO-15-EA-M): resolved-values digest, pins, Spark pairing, CloudWatch by JobFlowId
rec1="$raw/import-record.json"
jq -e '[.checks[] | select(.passed == true) | .name] as $p | ["hadoop.resolved-sha256", "spark.resolved-sha256", "hadoop.resolved-cluster",
  "spark.resolved-cluster", "hadoop.config-pinned", "spark.config-pinned", "spark.job-config-pinned", "spark.input-pairing", "spark.input-trees",
  "spark.run-directory"]
  | all(. as $n | $p | index($n))' "$rec1" > /dev/null && ok "resolved, pin, pairing, tree, and run-directory checks pass on good evidence" || { ko "resolved, pin, pairing, tree, and run-directory checks pass on good evidence"; jq -c '.checks' "$rec1" 2>/dev/null || true; }
[ "$(jq -r '.spark.hadoopExportTree' "$t/d1/summary.json")" = "$PIN_TREE_H" ] && [ -n "$(jq -r '.hadoop.resolvedConfigSha256 // empty' "$t/d1/summary.json")" ] &&
  ok "derived summary records the resolved digest and Spark input trees" || ko "derived summary records the resolved digest and Spark input trees"
mk_attempt hadoop "$t/ev/h3/attempt-20261120T120000Z" COMPLETED "" "$T64a"
mk_attempt spark "$t/ev/s3/attempt-20261120T121000Z" COMPLETED run-v1-7db6dae6synthetic
out4="$(import --hadoop-attempt "$t/ev/h3/attempt-20261120T120000Z" --spark-attempt "$t/ev/s3/attempt-20261120T121000Z" 2>&1)" || true
rec4="$runs/$(sed -n 's/^run_id=//p' <<< "$out4")/raw/import-record.json"
grep -q 'outcome=partial' <<< "$out4" && ok "wrong resolved digest or Spark pairing -> outcome partial" || { ko "wrong resolved digest or Spark pairing -> outcome partial"; printf '%s\n' "$out4"; }
jq -e '[.checks[] | select(.passed == false) | .name] | (index("hadoop.resolved-sha256") != null) and (index("spark.input-pairing") != null)' "$rec4" > /dev/null &&
  ok "resolved-digest mismatch and wrong Spark export are failed checks" || { ko "resolved-digest mismatch and wrong Spark export are failed checks"; jq -c '.checks' "$rec4" 2>/dev/null || true; }
# ---- case 7P (WO-15-EA-M4-R1): single-input controls. Each control is a COMPLETED Spark-only attempt
# that differs from a passing Spark-only baseline in ONE input; its failed checks must be exactly the
# baseline's plus the one named check, and its outcome partial (completed steps, recorded failures).
failed_names() { jq -c '[.checks[] | select(.passed != true) | .name] | sort' "$1" 2> /dev/null || printf 'unreadable'; }
spark_only() { # <label> <UTC stamp> [export run]: prints the import record path of a Spark-only import
  local d="$t/ev/sp-$1/attempt-$2" o
  mk_attempt spark "$d" COMPLETED "${3:-}"
  o="$(import --spark-attempt "$d" 2>&1)" || true
  printf '%s\n' "$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw/import-record.json"
}
# control_case <label> <record> <check expected to fail in addition to the baseline's>
control_case() {
  local want; want="$(jq -c --argjson b "$base_failed" --arg n "$3" -n '($b + [$n]) | sort')"
  [ "$(failed_names "$2")" = "$want" ] && [ "$(jq -r .outcome "$2" 2> /dev/null)" = partial ] &&
    ok "$1: only $3 is added to the baseline's failed checks; outcome partial" ||
    { ko "$1: only $3 is added to the baseline's failed checks; outcome partial"; printf 'got %s outcome %s, want %s\n' "$(failed_names "$2")" "$(jq -r .outcome "$2" 2> /dev/null)" "$want"; }
}
recb="$(spark_only base 20261120T122000Z)"
base_failed="$(failed_names "$recb")"
jq -e '[.checks[] | select(.name == "spark.input-pairing" or .name == "spark.input-trees" or .name == "spark.cluster-profile") | .passed] == [true, true, true]' "$recb" > /dev/null &&
  ! grep -q 'spark\.' <<< "$base_failed" &&
  ok "Spark-only baseline: pairing, exact trees, and cluster profile pass; no spark.* check fails" || { ko "Spark-only baseline passes its spark.* checks"; printf '%s\n' "$base_failed"; }
control_case "export alone is the earlier 77cece8b export" "$(spark_only exp 20261120T122100Z "$OLD_EXPORT_RUN")" spark.input-pairing
control_case "decisions alone are the earlier er-repair decisions" "$(SP_ER=er-repair-20261108T212608Z/decisions-run spark_only er 20261120T122200Z)" spark.input-pairing
control_case "benchmarks alone are the earlier chunk C benchmarks" "$(SP_BENCH=spark-c-20261109T024139Z/benchmarks.jsonl spark_only bench 20261120T122300Z)" spark.input-pairing
control_case "hadoopExportTree alone differs from its pin" "$(TREE_H="$T64a" spark_only th 20261120T122400Z)" spark.input-trees
control_case "erDecisionsTree alone differs from its pin" "$(TREE_E="$T64a" spark_only te 20261120T122500Z)" spark.input-trees
control_case "pathBenchmarksTree alone differs from its pin" "$(TREE_B="$T64a" spark_only tb 20261120T122600Z)" spark.input-trees
control_case "recorded release alone differs from EMR_RELEASE_LABEL" "$(RELEASE=emr-6.15.0 spark_only rel 20261120T122700Z)" spark.cluster-profile
# The earlier pairing in full, with its own run configuration (the failed first attempt's shape):
# pairing fails, and so do the committed-config and pin checks, because that configuration is not
# the committed one.
rec_old="$(CONF_MATCH=1 SP_ER=er-repair-20261108T212608Z/decisions-run SP_BENCH=spark-c-20261109T024139Z/benchmarks.jsonl spark_only old 20261120T122800Z "$OLD_EXPORT_RUN")"
want_old="$(jq -c --argjson b "$base_failed" -n '($b + ["spark.input-pairing", "spark.config-committed", "spark.config-pinned"]) | sort')"
[ "$(failed_names "$rec_old")" = "$want_old" ] && [ "$(jq -r .outcome "$rec_old")" = partial ] &&
  ok "the earlier pairing in full with its own configuration: pairing, config-committed, config-pinned fail; outcome partial" ||
  { ko "the earlier pairing in full with its own configuration"; printf 'got %s want %s\n' "$(failed_names "$rec_old")" "$want_old"; }
# derive: lineage text only for the lineage the run used (finding 3)
python3 -I "$der" --run-dir "$(dirname "$(dirname "$rec_old")")" > /dev/null 2>&1 || true
md_old="$r/experiments/exp-a-pipeline-baseline/derived/$(jq -r .runId "$rec_old")/results.md"
[ -f "$md_old" ] && ! grep -q 'One lineage (human decision' "$md_old" && ! grep -q 'Adjudication used the in-process fake-abstain-all' "$md_old" &&
  grep -q "did not use the pinned lineage (check spark.input-pairing failed)" "$md_old" &&
  grep -q "pre-Phase 9 J09 export of Hadoop run 77cece8b" "$md_old" && grep -q "er-repair-20261108T212608Z/decisions-run" "$md_old" &&
  ok "derive on the earlier-pairing attempt states its own inputs and no new-lineage claim" || { ko "derive on the earlier-pairing attempt states its own inputs and no new-lineage claim"; sed -n '/## Limitations/,$p' "$md_old" 2> /dev/null || true; }
grep -q 'One lineage (human decision' "$t/d1/results.md" &&
  grep -q 'kept in the local runs root at er-exp-a-20261121T222946Z, not in imported evidence' "$t/d1/results.md" &&
  ! grep -q 'did not use the pinned lineage' "$t/d1/results.md" &&
  ok "derive on the pinned-lineage run states the new-lineage limitations" || { ko "derive on the pinned-lineage run states the new-lineage limitations"; sed -n '/## Limitations/,$p' "$t/d1/results.md" 2> /dev/null || true; }
# ---- case 7C (WO-15-EA-M4-R1, "Two clusters"): separate clusters with the same pinned profile pass,
# with a recorded limitation; a profile mismatch between the arms is a failed check.
CLUSTER=j-SYNTHETICH001 mk_attempt hadoop "$t/ev/hc/attempt-20261120T130000Z" COMPLETED
CLUSTER=j-SYNTHETICS002 mk_attempt spark "$t/ev/sc/attempt-20261120T131000Z" COMPLETED
outc="$(import --hadoop-attempt "$t/ev/hc/attempt-20261120T130000Z" --spark-attempt "$t/ev/sc/attempt-20261120T131000Z" 2>&1)" || true
recc="$runs/$(sed -n 's/^run_id=//p' <<< "$outc")/raw/import-record.json"
grep -q 'outcome=succeeded' <<< "$outc" && jq -e '(.clusterIds == ["j-SYNTHETICH001", "j-SYNTHETICS002"])
  and ([.checks[] | select(.name == "one-cluster")] | length == 0)
  and ([.checks[] | select(.name == "hadoop.cluster-profile" or .name == "spark.cluster-profile" or .name == "cluster-profile-consistent") | .passed] == [true, true, true])
  and (.limitations | any(test("separate EMR clusters \\(hadoop=j-SYNTHETICH001 spark=j-SYNTHETICS002\\)")))' "$recc" > /dev/null &&
  ok "two clusters with one pinned profile: succeeded, both IDs kept, separate clusters recorded as a limitation" || { ko "two clusters with one pinned profile: succeeded, both IDs kept, separate clusters recorded as a limitation"; printf '%s\n' "$outc"; jq -c '{c: .clusterIds, l: .limitations, f: .failures}' "$recc" 2> /dev/null || true; }
jq -e '.limitations | any(test("separate EMR clusters|no AWS/ElasticMapReduce JobFlowId data file for cluster")) | not' "$rec1" > /dev/null &&
  ok "one cluster with its metrics: no separate-cluster or per-cluster metrics limitation" || ko "one cluster with its metrics: no separate-cluster or per-cluster metrics limitation"
CLUSTER=j-SYNTHETICS002 mk_attempt spark "$t/ev/sc2/attempt-20261120T131500Z" COMPLETED
mkdir -p "$t/ev/metrics-h"
printf '{"MetricDataResults":[{"Id":"m0","Label":"AppsRunning JobFlowId=j-SYNTHETICH001","Values":[1]}]}\n' > "$t/ev/metrics-h/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETICH001.data-1.json"
outm="$(import --hadoop-attempt "$t/ev/hc/attempt-20261120T130000Z" --spark-attempt "$t/ev/sc2/attempt-20261120T131500Z" --metrics-dir "$t/ev/metrics-h" 2>&1)" || true
recm="$runs/$(sed -n 's/^run_id=//p' <<< "$outm")/raw/import-record.json"
grep -q 'outcome=succeeded' <<< "$outm" &&
  jq -e '(.limitations | any(test("no AWS/ElasticMapReduce JobFlowId data file for cluster j-SYNTHETICS002")))
    and (.limitations | any(test("for cluster j-SYNTHETICH001")) | not)' "$recm" > /dev/null &&
  ok "two clusters, metrics for one: the uncovered cluster is a recorded limitation, not a failure" || { ko "two clusters, metrics for one: the uncovered cluster is a recorded limitation"; printf '%s\n' "$outm"; jq -c '.limitations' "$recm" 2> /dev/null || true; }
# ---- case 7C2 (WO-16-E3): EMR_MAX_INSTANCES is a per-arm bound. Each arm is checked against its
# own pinned maximum; only release and instance types must agree across the arms.
# (a) different maxima (hadoop 3, spark 4), each arm within its own bound: profile checks pass.
INSTANCES=4 mk_attempt spark "$t/ev/sp-max4/attempt-20261120T132000Z" COMPLETED
sed -i 's/^EMR_MAX_INSTANCES=3$/EMR_MAX_INSTANCES=4/' "$t/ev/sp-max4/attempt-20261120T132000Z/run-config.conf"
outq="$(import --hadoop-attempt "$t/ev/hc/attempt-20261120T130000Z" --spark-attempt "$t/ev/sp-max4/attempt-20261120T132000Z" 2>&1)" || true
recq="$runs/$(sed -n 's/^run_id=//p' <<< "$outq")/raw/import-record.json"
jq -e '([.checks[] | select(.name == "hadoop.cluster-profile" or .name == "spark.cluster-profile" or .name == "cluster-profile-consistent") | .passed] == [true, true, true])
  and ([.checks[] | select(.name == "spark.cluster-profile") | .detail] | any(test("instances 4 <= EMR_MAX_INSTANCES 4")))
  and ([.checks[] | select(.name == "cluster-profile-consistent") | .detail] | any(test("hadoop=3 spark=4")))' "$recq" > /dev/null &&
  ok "arms with different EMR_MAX_INSTANCES (3, 4), each within its own bound, pass both cluster-profile checks and cluster-profile-consistent" || { ko "arms with different EMR_MAX_INSTANCES, each within its own bound, pass the profile checks"; printf '%s\n' "$outq"; jq -c '.checks' "$recq" 2> /dev/null || true; }
# (b) the spark arm records 5 instances against its pin 4: spark.cluster-profile fails, and
# hadoop.cluster-profile and cluster-profile-consistent pass. 5 exceeds 4 under every candidate rule
# (own pin, limits.emrMaxCapacityUnits 4, largest pin across arms), so (b) shows only that an
# over-bound arm fails; it does not show that the bound is the arm's own pin. Case (d) does.
INSTANCES=5 mk_attempt spark "$t/ev/sp-over/attempt-20261120T132100Z" COMPLETED
sed -i 's/^EMR_MAX_INSTANCES=3$/EMR_MAX_INSTANCES=4/' "$t/ev/sp-over/attempt-20261120T132100Z/run-config.conf"
outo="$(import --hadoop-attempt "$t/ev/hc/attempt-20261120T130000Z" --spark-attempt "$t/ev/sp-over/attempt-20261120T132100Z" 2>&1)" || true
reco="$runs/$(sed -n 's/^run_id=//p' <<< "$outo")/raw/import-record.json"
jq -e '([.checks[] | select(.name == "spark.cluster-profile") | .passed] == [false])
  and ([.checks[] | select(.name == "hadoop.cluster-profile") | .passed] == [true])
  and ([.checks[] | select(.name == "cluster-profile-consistent") | .passed] == [true])' "$reco" > /dev/null &&
  ok "a spark arm above its pin (5 > 4) fails spark.cluster-profile; hadoop and cross-arm consistency still pass" || { ko "an arm above its own EMR_MAX_INSTANCES fails its cluster-profile check"; printf '%s\n' "$outo"; jq -c '.checks' "$reco" 2> /dev/null || true; }
# (c) a cross-arm difference that is still compared, the instance types, fails
# cluster-profile-consistent while each arm's own profile check passes.
mk_attempt spark "$t/ev/sp-prof/attempt-20261120T132200Z" COMPLETED
sed -i 's/^EMR_ALLOWED_INSTANCE_TYPES=m5.xlarge$/EMR_ALLOWED_INSTANCE_TYPES=m5.2xlarge/' "$t/ev/sp-prof/attempt-20261120T132200Z/run-config.conf"
outp="$(import --hadoop-attempt "$t/ev/hc/attempt-20261120T130000Z" --spark-attempt "$t/ev/sp-prof/attempt-20261120T132200Z" 2>&1)" || true
recp="$runs/$(sed -n 's/^run_id=//p' <<< "$outp")/raw/import-record.json"
jq -e '([.checks[] | select(.name == "cluster-profile-consistent") | .passed] == [false])
  and ([.checks[] | select(.name == "spark.cluster-profile") | .passed] == [true])' "$recp" > /dev/null &&
  ok "pinned instance types that differ between the arms fail cluster-profile-consistent (each arm's own profile check passes)" || { ko "pinned instance-type mismatch between the arms is a failed check"; jq -c '.checks' "$recp" 2> /dev/null || true; }
# (d) WO-16-RV4: the bound is the arm's OWN pin. The hadoop arm records 4 instances against its pin
# EMR_MAX_INSTANCES 3, and the spark arm pins 4 and records 4. 4 is within
# limits.emrMaxCapacityUnits (4) and within the largest pin across the arms (4), so only the per-arm
# rule fails hadoop.cluster-profile; hadoop.capacity (against emrMaxCapacityUnits) passes.
CLUSTER=j-SYNTHETICH001 INSTANCES=4 mk_attempt hadoop "$t/ev/hc-over/attempt-20261120T132300Z" COMPLETED
outd="$(import --hadoop-attempt "$t/ev/hc-over/attempt-20261120T132300Z" --spark-attempt "$t/ev/sp-max4/attempt-20261120T132000Z" 2>&1)" || true
recd="$runs/$(sed -n 's/^run_id=//p' <<< "$outd")/raw/import-record.json"
jq -e '([.checks[] | select(.name == "hadoop.cluster-profile") | .passed] == [false])
  and ([.checks[] | select(.name == "hadoop.cluster-profile") | .detail] | any(test("instances .4. vs EMR_MAX_INSTANCES .3.")))
  and ([.checks[] | select(.name == "hadoop.capacity") | .passed] == [true])
  and ([.checks[] | select(.name == "spark.cluster-profile") | .passed] == [true])' "$recd" > /dev/null &&
  ok "a hadoop arm at 4 instances against its own pin 3 fails hadoop.cluster-profile while hadoop.capacity (emrMaxCapacityUnits 4) and spark.cluster-profile (pin 4) pass" || { ko "a hadoop arm above its own pin but within emrMaxCapacityUnits and the largest pin fails hadoop.cluster-profile"; printf '%s\n' "$outd"; jq -c '.checks' "$recd" 2> /dev/null || true; }
# ---- case 7H (WO-15-EA-M4-R1, R2): a Hadoop gitSha outside the commit rule is a failed check whose
# detail lists the drifted paths (git at import time), its data is kept, and derive quotes that list.
# The drift commit is made with commit-tree on a separate index, so the fixture's work tree and
# branch are unchanged: it descends from code.commitSha and adds two paths outside the allowed
# prefixes and one inside them (experiments/), which must not be listed.
st_before="$(git -C "$r" status --porcelain; git -C "$r" rev-parse HEAD)"
export GIT_INDEX_FILE="$t/drift.index"
git -C "$r" read-tree HEAD
for p in modules/drift/y.txt scripts/drift.sh experiments/drift-note.txt; do
  git -C "$r" update-index --add --cacheinfo "100644,$(printf 'drift %s\n' "$p" | git -C "$r" hash-object -w --stdin),$p"
done
drift_sha="$(git -C "$r" -c user.name=t -c user.email=t@t.invalid commit-tree "$(git -C "$r" write-tree)" -p HEAD -m drift)"
unset GIT_INDEX_FILE
[ "$(git -C "$r" status --porcelain; git -C "$r" rev-parse HEAD)" = "$st_before" ] && [ "$(git -C "$r" rev-parse "$drift_sha^")" = "$(git -C "$r" rev-parse HEAD)" ] &&
  ok "drift commit made without touching the fixture work tree, index, or HEAD" || ko "drift commit made without touching the fixture work tree, index, or HEAD"
GIT_SHA="$drift_sha" mk_attempt hadoop "$t/ev/hg/attempt-20261120T133000Z" COMPLETED
outg="$(import --hadoop-attempt "$t/ev/hg/attempt-20261120T133000Z" --note "spark arm not run (test)" 2>&1)" || true
recg="$runs/$(sed -n 's/^run_id=//p' <<< "$outg")/raw/import-record.json"
python3 -I "$der" --run-dir "$(dirname "$(dirname "$recg")")" > /dev/null 2>&1 || true
md_g="$r/experiments/exp-a-pipeline-baseline/derived/$(jq -r .runId "$recg" 2> /dev/null)/results.md"
jq -e --arg s "$drift_sha" '[.checks[] | select(.name == "hadoop.commit") | {passed, detail}]
  == [{passed: false, detail: ("gitSha '"'"'" + $s + "'"'"' does not satisfy the commit rule against code.commitSha " + .code.commitSha + "; descends: yes; drifted paths: modules/drift/y.txt, scripts/drift.sh")}]' "$recg" > /dev/null &&
  ok "hadoop.commit detail lists exactly the drifted paths outside the allowed prefixes (git at import time)" || { ko "hadoop.commit detail lists exactly the drifted paths"; jq -c '.checks[] | select(.name == "hadoop.commit")' "$recg" 2> /dev/null || true; }
grep -qF "The Hadoop arm ran at git ${drift_sha:0:12}, which differs from code.commitSha outside the allowed paths (modules/drift/y.txt, scripts/drift.sh); check hadoop.commit is recorded as failed and the data is kept." "$md_g" &&
  ! grep -q 'One lineage (human decision' "$md_g" && ! grep -q 'run-bounded-pipeline.sh' "$md_g" &&
  ok "derive quotes the recorded drift list (no constant file list); no Spark lineage text without a Spark arm" || { ko "derive quotes the recorded drift list"; sed -n '/## Limitations/,$p' "$md_g" 2> /dev/null || true; }
# A gitSha that is not in the repository: the detail says the list is unavailable, and derive says so.
GIT_SHA=0123456789abcdef0123456789abcdef01234567 mk_attempt hadoop "$t/ev/hg2/attempt-20261120T133500Z" COMPLETED
outg2="$(import --hadoop-attempt "$t/ev/hg2/attempt-20261120T133500Z" --note "spark arm not run (test)" 2>&1)" || true
recg2="$runs/$(sed -n 's/^run_id=//p' <<< "$outg2")/raw/import-record.json"
python3 -I "$der" --run-dir "$(dirname "$(dirname "$recg2")")" > /dev/null 2>&1 || true
md_g2="$r/experiments/exp-a-pipeline-baseline/derived/$(jq -r .runId "$recg2" 2> /dev/null)/results.md"
grep -qF "The Hadoop arm ran at git 0123456789ab, which differs from code.commitSha outside the allowed paths (unavailable (a commit is not in the repository))" "$md_g2" &&
  ok "unknown gitSha: the drift list is reported unavailable, not guessed" || { ko "unknown gitSha: the drift list is reported unavailable"; sed -n '/## Limitations/,$p' "$md_g2" 2> /dev/null || true; }
# ---- case 7G (WO-15-EA-M4-R4): gitSha is untrusted evidence. An option-shaped value must not reach
# git (git diff --output=<file> would overwrite <file> in the --repo), and a pathspec-shaped value
# must not be read as a path: both fail hadoop.commit with "gitSha is not a 40-hex commit".
victim="experiments/exp-a-pipeline-baseline/tools/derive.py"
victim_sha="$(sha_of "$r/$victim")"; tracked_before="$(git -C "$r" ls-files -s | sha256sum | cut -c1-64)"
n=0
for bad in "--output=$victim" "scripts"; do
  n=$((n + 1))
  GIT_SHA="$bad" mk_attempt hadoop "$t/ev/hbad$n/attempt-20261120T1340${n}0Z" COMPLETED
  outb="$(import --hadoop-attempt "$t/ev/hbad$n/attempt-20261120T1340${n}0Z" --note "spark arm not run (test)" 2>&1)" || true
  recb2="$runs/$(sed -n 's/^run_id=//p' <<< "$outb")/raw/import-record.json"
  jq -e --arg g "$bad" '[.checks[] | select(.name == "hadoop.commit") | {passed, detail}]
    == [{passed: false, detail: ("gitSha '"'"'" + $g + "'"'"' does not satisfy the commit rule against code.commitSha " + .code.commitSha + "; descends: no; drifted paths: unavailable (gitSha is not a 40-hex commit)")}]' "$recb2" > /dev/null &&
    ok "gitSha '$bad': hadoop.commit failed, detail says it is not a 40-hex commit" || { ko "gitSha '$bad': hadoop.commit failed, detail says it is not a 40-hex commit"; printf '%s\n' "$outb"; jq -c '.checks[] | select(.name == "hadoop.commit")' "$recb2" 2> /dev/null || true; }
done
[ "$(sha_of "$r/$victim")" = "$victim_sha" ] && [ "$(git -C "$r" ls-files -s | sha256sum | cut -c1-64)" = "$tracked_before" ] &&
  git -C "$r" diff --quiet HEAD -- . ':(exclude)experiments/exp-a-pipeline-baseline/runs' ':(exclude)experiments/exp-a-pipeline-baseline/derived' &&
  ok "an option-shaped gitSha writes and modifies no file in the --repo" || ko "an option-shaped gitSha writes and modifies no file in the --repo"
# ---- case 7M (WO-15-EA-M4-R1): one place for the pins. The manifest's success criteria name the
# import tool's lineage and tree pins, and derive.py's lineage token is the tool's export pin.
pins_ok=1
for k in SPARK_EXPORT_RUN SPARK_ER_DECISIONS SPARK_BENCHMARKS SPARK_TREE_HADOOP_EXPORT SPARK_TREE_ER_DECISIONS SPARK_TREE_BENCHMARKS; do
  v="$(pin_of_tool "$k")"
  [ -n "$v" ] && jq -e --arg v "$v" '[.hypothesis.successCriteria[] | select(contains($v))] | length == 1' "$src/experiments/exp-a-pipeline-baseline/manifest.json" > /dev/null || { pins_ok=0; printf 'manifest criterion does not name %s=%s\n' "$k" "$v"; }
done
grep -qx "NEW_LINEAGE_TOKEN = \"$(pin_of_tool SPARK_EXPORT_RUN)\"" "$here/derive.py" || { pins_ok=0; printf 'derive.py NEW_LINEAGE_TOKEN differs from SPARK_EXPORT_RUN\n'; }
[ "$pins_ok" = 1 ] && ok "manifest criterion, import tool, and derive.py name the same lineage and tree pins" || ko "manifest criterion, import tool, and derive.py name the same lineage and tree pins"
mkdir -p "$t/ev/metrics-noemr"
printf '{"MetricDataResults":[]}\n' > "$t/ev/metrics-noemr/AWS_ECS.data-1.json"
out5="$(import --hadoop-attempt "$t/ev/h3/attempt-20261120T120000Z" --metrics-dir "$t/ev/metrics-noemr" --note "spark arm not run (test)" 2>&1)" || true
rec5="$runs/$(sed -n 's/^run_id=//p' <<< "$out5")/raw/import-record.json"
jq -e '.limitations | any(test("no AWS/ElasticMapReduce JobFlowId data file"))' "$rec5" > /dev/null &&
  ok "metrics without JobFlowId data recorded as a limitation" || { ko "metrics without JobFlowId data recorded as a limitation"; printf '%s\n' "$out5"; }
# ---- case 8 (WO-15-EA-M2, rule of WO-15-EA-M3): a leftover 12-digit number in an account-ID
# context fails closed, before raw/ is written
for spec in gzip:20261120T130001Z plain:20261120T130002Z; do
  where="${spec%%:*}"
  a="$t/ev/h-left-$where/attempt-${spec#*:}"
  mk_attempt hadoop "$a" COMPLETED
  if [ "$where" = gzip ]; then
    { gzip -dc "$a/step-logs/s-hadoop1/controller.gz"; printf 'INFO peer role arn:aws:iam::%s:role/other\n' "$FAKE_LEFTOVER"; } | gzip -n > "$t/c.gz" && mv "$t/c.gz" "$a/step-logs/s-hadoop1/controller.gz"
  else
    printf 'unexpected owner %s in a plain log\n' "$FAKE_LEFTOVER" > "$a/step-logs/s-hadoop1/stderr"
  fi
  refuse_case "leftover 12-digit account-context number ($where file) fails closed: exit 2, no run directory, value not printed" \
    'hadoop/step-log \(file [0-9]+\): account-context-(arn|key) remains at line [0-9]+' --hadoop-attempt "$a"
done
mk_attempt hadoop "$t/ev/h-badgz/attempt-20261120T130003Z" COMPLETED
printf '\037\213not-a-gzip-stream' > "$t/ev/h-badgz/attempt-20261120T130003Z/step-logs/s-hadoop1/syslog.gz"
refuse_case "unreadable gzip fails closed (cannot be scanned)" 'LEAK-UNVERIFIABLE hadoop/step-log' --hadoop-attempt "$t/ev/h-badgz/attempt-20261120T130003Z"
# The account digits inside a decimal cannot be replaced without corrupting the value, and must not be
# kept: the import fails closed.
mk_attempt hadoop "$t/ev/h-acctdec/attempt-20261120T130004Z" COMPLETED
mkdir -p "$t/ev/metrics-acctdec"
printf '{"MetricDataResults":[{"Id":"m0","Label":"X JobFlowId=j-SYNTHETIC0001","Values":[0.%s]}]}\n' "$FAKE_ACCT" > "$t/ev/metrics-acctdec/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.data-1.json"
refuse_case "account digits inside a decimal fail closed (never corrupted, never kept)" 'metrics/metrics-data \(file 1\): account-id remains' \
  --hadoop-attempt "$t/ev/h-acctdec/attempt-20261120T130004Z" --metrics-dir "$t/ev/metrics-acctdec"

# ======================================================================= WO-15-EA-M3 cases
# ---- M3-1: EMR-format counters with 12-digit memory counters import; an account ID in an ARN, in a
# counter-like account key, or as a counter value still fails closed.
a="$t/ev/h-emr/attempt-20261120T140000Z"
mk_attempt hadoop "$a" COMPLETED; emr_j09 "$a"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
emr_rid="$(sed -n 's/^run_id=//p' <<< "$o")"
c09="$runs/$emr_rid/raw/hadoop/reports/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=run-v1-$T64a/_reports/counters.json"
[ "$rc" = 0 ] && [ -n "$emr_rid" ] && jq -e --argjson h "$HEAP12" --argjson p "$PHYS12" --argjson v "$VIRT12" \
  '.counters["org.apache.hadoop.mapreduce.TaskCounter"] | .COMMITTED_HEAP_BYTES == $h and .PHYSICAL_MEMORY_BYTES == $p and .VIRTUAL_MEMORY_BYTES == $v' "$c09" > /dev/null &&
  ok "M3-1 EMR-format counters with 12-digit memory counters import, values kept" || { ko "M3-1 EMR-format counters with 12-digit memory counters import (rc=$rc)"; printf '%s\n' "$o"; }
if [ -n "$emr_rid" ] && python3 -I "$der" --run-dir "$runs/$emr_rid" > /dev/null; then
  grep -q $'^j09-graph-candidate-export\t' "$r/experiments/exp-a-pipeline-baseline/derived/$emr_rid/hadoop-jobs.tsv" &&
    ok "M3-1 derive reads the EMR-format J09 report" || ko "M3-1 derive reads the EMR-format J09 report"
else
  ko "M3-1 derive reads the EMR-format J09 report (derive failed)"
fi
a="$t/ev/h-emr-key/attempt-20261120T140001Z"; mk_attempt hadoop "$a" COMPLETED
emr_j09 "$a" "$(printf '\n      "ACCOUNT_ID": %s,' "$FAKE_LEFTOVER")"
refuse_case "M3-1 an undiscovered account ID in a counter-like ACCOUNT key next to 12-digit counters fails closed" \
  'hadoop/counters-report \(file [0-9]+\): account-context-key remains' --hadoop-attempt "$a"
a="$t/ev/h-emr-arn/attempt-20261120T140002Z"; mk_attempt hadoop "$a" COMPLETED
emr_j09 "$a" "$(printf '\n      "ROLE": "arn:aws:iam::%s:role/x",' "$FAKE_LEFTOVER")"
refuse_case "M3-1 an undiscovered account ID in an ARN inside a counters report fails closed" \
  'hadoop/counters-report \(file [0-9]+\): account-context-arn remains' --hadoop-attempt "$a"
a="$t/ev/h-emr-val/attempt-20261120T140003Z"; mk_attempt hadoop "$a" COMPLETED
emr_j09 "$a" "$(printf '\n      "SYNTHETIC_BYTES": %s,' "$FAKE_ACCT")"
refuse_case "M3-1 the discovered account ID as a bare counter value fails closed (never rewritten into broken JSON)" \
  'hadoop/counters-report \(file [0-9]+\): account-id remains' --hadoop-attempt "$a"

# ---- M3-2: J01 parity on the EMR staged path form (bucket redacted), keyed by sha256
j01_raw="$raw/hadoop/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json"
jq -e --arg a "$SHA10K" --arg b "$SHA5K" '[.inputs[].path] | length == 2
  and (.[0] | test("^s3://<redacted:bucket-[0-9]+>/scholarchain/dev/raw/dblp-xml/sha256=" + $a + "/dblp\\.xml$"))
  and (.[1] | test("^s3://<redacted:bucket-[0-9]+>/scholarchain/dev/raw/dblp-xml/sha256=" + $b + "/dblp\\.xml$"))' "$j01_raw" > /dev/null &&
  ok "M3-2 raw J01 inputs are in the EMR staged form with the bucket redacted" || { ko "M3-2 raw J01 inputs are in the EMR staged form"; jq -c '.inputs' "$j01_raw" 2>/dev/null || true; }
[ "$(awk -F'\t' -v a="$SHA10K" '$2 == a && $3 == 10000 && $4 == 10000 && $5 == "pass"' "$t/d1/inputs-j01.tsv" | wc -l | tr -d ' ')" = 1 ] &&
  [ "$(awk -F'\t' -v b="$SHA5K" '$2 == b && $3 == 5000 && $4 == 5000 && $5 == "pass"' "$t/d1/inputs-j01.tsv" | wc -l | tr -d ' ')" = 1 ] &&
  [ "$(jq -c '.j01InputParity' "$t/d1/summary.json")" = '["pass","pass"]' ] &&
  ok "M3-2 J01 parity pass for 10000 and 5000 on EMR staged paths" || { ko "M3-2 J01 parity pass for 10000 and 5000 on EMR staged paths"; cat "$t/d1/inputs-j01.tsv" 2>/dev/null || true; }
a="$t/ev/h-j01bad/attempt-20261120T140100Z"; J01_10K=9999 mk_attempt hadoop "$a" COMPLETED
o="$(import --hadoop-attempt "$a" 2>&1)" || true; bad_rid="$(sed -n 's/^run_id=//p' <<< "$o")"
if [ -n "$bad_rid" ] && python3 -I "$der" --run-dir "$runs/$bad_rid" > /dev/null; then
  tsv="$r/experiments/exp-a-pipeline-baseline/derived/$bad_rid/inputs-j01.tsv"
  [ "$(awk -F'\t' -v a="$SHA10K" '$2 == a && $3 == 9999 && $5 == "FAIL"' "$tsv" | wc -l | tr -d ' ')" = 1 ] &&
    [ "$(awk -F'\t' -v b="$SHA5K" '$2 == b && $5 == "pass"' "$tsv" | wc -l | tr -d ' ')" = 1 ] &&
    ok "M3-2 J01 parity FAIL for a wrong count (9999 for the 10000 slice)" || { ko "M3-2 J01 parity FAIL for a wrong count"; cat "$tsv"; }
else
  ko "M3-2 J01 parity FAIL for a wrong count (import or derive failed)"; printf '%s\n' "$o"
fi

# ---- M3-3: a fail-closed refusal leaves a durable, value-free refusal record
rf="$(newest_refusal)"
if [ -n "$rf" ] && [ -f "$rf" ]; then
  jq -e '.schemaVersion == "scholarchain-experiment-pipeline-refusal-v1" and .reasonKind == "redaction-fail-closed"
    and (.stage == "redact" or .stage == "scan") and .redactorExitCode == 3 and (.attempts.hadoop | test("^[0-9]{8}T[0-9]{6}Z$"))
    and (.runIdCandidate | test("^exp-a-pipeline-baseline\\.[0-9]{8}T[0-9]{6}Z\\.[0-9a-f]{12}$"))
    and (.manifest.sha256 | test("^[0-9a-f]{64}$")) and .findingsTotal >= 1
    and all(.findings[]; (.kind | test("^[a-z0-9-]+$")) and (.arm | test("^(hadoop|spark|metrics|record)$")) and (.where | test("^(content|file-name)$")))
    and (.findings | any(.kind == "account-id" and .category == "counters-report"))' "$rf" > /dev/null &&
    [[ "$(basename "$rf")" =~ ^exp-a-pipeline-baseline\.[0-9]{8}T[0-9]{6}Z\.[0-9a-f]{12}\.refused-[0-9]{8}T[0-9]{6}Z(-[0-9]+)?\.json$ ]] &&
    [ ! -w "$rf" ] && ok "M3-3 refusal record: reason, stage, stamps, finding kinds and categories; read-only" ||
    { ko "M3-3 refusal record shape"; cat "$rf"; }
else
  ko "M3-3 refusal record written (none found)"
fi
leaked="$(leak_scan "$refused")"
[ "$(refused_count)" -ge 7 ] && [ -z "$leaked" ] && ok "M3-3 every refusal so far left a record, and no record holds a fake value" ||
  ko "M3-3 refusal records ($(refused_count); found: $leaked)"

# ---- M3-4: a run ID whose 12 hex characters are all decimal digits imports
msha="$(cd "$r" && bash experiments/_contract/validate-experiment-manifest.sh --checksum experiments/exp-a-pipeline-baseline/manifest.json)"
dstamp="$(python3 -I -c '
import hashlib, sys
for i in range(86400):
    s = "20261121T%02d%02d%02dZ" % (i // 3600, i // 60 % 60, i % 60)
    if hashlib.sha256(("scholarchain-experiment-pipeline-import-v1\n%s\n%s\nnone\n" % (sys.argv[1], s)).encode()).hexdigest()[:12].isdigit():
        print(s); break' "$msha")"
a="$t/ev/h-digits/attempt-$dstamp"; mk_attempt hadoop "$a" COMPLETED
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
[ -n "$dstamp" ] && [ "$rc" = 0 ] && [[ "$(sed -n 's/^run_id=//p' <<< "$o")" =~ ^exp-a-pipeline-baseline\.[0-9]{8}T[0-9]{6}Z\.[0-9]{12}$ ]] &&
  ok "M3-4 a run ID with an all-digit h12 imports (not treated as an account ID)" || { ko "M3-4 all-digit run ID imports (rc=$rc, stamp=$dstamp)"; printf '%s\n' "$o"; }

# ---- M3-5: profile and user names that are common words redact only in their contexts
n=10
for w in course hadoop scholarchain; do
  n=$((n + 1)); a="$t/ev/h-prof-$w/attempt-20261120T1502${n}Z"
  FAKE_PROFILE="$w" mk_attempt hadoop "$a" COMPLETED
  o="$(FAKE_PROFILE="$w" import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
  pr="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw"
  gzl="$(gzip -dc "$pr/hadoop/step-logs/s-hadoop1/controller.gz" 2> /dev/null || true)"
  [ "$rc" = 0 ] && cmp -s "$pr/manifest.json" "$m" && [ "$(jq -r .environment "$pr/import-record.json")" = course ] &&
    grep -q -- '--profile <redacted:aws-profile>' <<< "$gzl" && ! grep -q -- "--profile $w" <<< "$gzl" &&
    grep -q 'org.apache.hadoop.mapreduce.TaskCounter' "$pr/hadoop/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json" &&
    ok "M3-5 profile named '$w' imports; only the profile context is redacted" || { ko "M3-5 profile named '$w' (rc=$rc)"; printf '%s\n' "$o"; }
  n=$((n + 1)); a="$t/ev/h-user-$w/attempt-20261120T1502${n}Z"
  FAKE_USER="$w" FAKE_HOME="/c/Users/$w" mk_attempt hadoop "$a" COMPLETED
  o="$(USER="$w" USERNAME="$w" HOME="/home/$w" import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
  pr="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw"
  gzl="$(gzip -dc "$pr/hadoop/step-logs/s-hadoop1/controller.gz" 2> /dev/null || true)"
  [ "$rc" = 0 ] && cmp -s "$pr/manifest.json" "$m" && [ "$(jq -r .environment "$pr/import-record.json")" = course ] &&
    grep -q '<redacted:local-home>' <<< "$gzl" && ! grep -qiE "(Users|home)[/\\\\]+$w" <<< "$gzl" &&
    grep -q 'org.apache.hadoop.mapreduce.TaskCounter' "$pr/hadoop/reports/j01-dblp-extract/snapshot=s/run_id=t/_reports/counters.json" &&
    ok "M3-5 user named '$w' imports; only home paths are redacted" || { ko "M3-5 user named '$w' (rc=$rc)"; printf '%s\n' "$o"; }
done

# ---- M3-6: refusal output never shows a local path, a user, or a bucket
P="$t/Users/$FAKE_USER/ev-$B_LOG"
chk_quiet() { # <label> <stderr>
  ! grep -qF -e "$FAKE_USER" -e "$B_LOG" -e "$t" -e "$FAKE_ACCT" <<< "$2" && ok "$1" || { ko "$1"; printf '%s\n' "$2"; }
}
set +e; err="$(import --hadoop-attempt "$P/attempt-20261120T160000Z" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && chk_quiet "M3-6 missing attempt directory: refusal shows no path, user, or bucket" "$err" || ko "M3-6 missing attempt refused (rc=$rc)"
mk_attempt hadoop "$P/attempt-20261120T160001Z" COMPLETED; ln -s run-summary.txt "$P/attempt-20261120T160001Z/link-$B_LOG"
set +e; err="$(import --hadoop-attempt "$P/attempt-20261120T160001Z" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && chk_quiet "M3-6 symbolic link: refusal shows no path, user, or bucket" "$err" || ko "M3-6 symbolic link refused (rc=$rc)"
mk_attempt hadoop "$P/notattempt-$B_LOG" COMPLETED
set +e; err="$(import --hadoop-attempt "$P/notattempt-$B_LOG" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && chk_quiet "M3-6 bad attempt name: refusal shows no name" "$err" || ko "M3-6 bad attempt name refused (rc=$rc)"
set +e; err="$(import --hadoop-attempt "$P/attempt-20261120T160001Z" "$P/stray" 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && chk_quiet "M3-6 stray argument: refusal shows no value" "$err" || ko "M3-6 stray argument refused (rc=$rc)"
a="$P/attempt-20261120T160002Z"; mk_attempt hadoop "$a" COMPLETED
printf 'dump of s3://%s/x\n' "$B_LOG" > "$a/step-logs/s-hadoop1/dump-$B_LOG.txt"
refuse_case "M3-6 a file name holding a bucket fails closed; the message names the category, not the file" \
  'LEAK hadoop/step-log \(file [0-9]+\): the file name holds a bucket-[0-9]+' --hadoop-attempt "$a"
jq -e '.findings | any(.where == "file-name" and .category == "step-log")' "$(newest_refusal)" > /dev/null &&
  ok "M3-6 refusal record locates the file-name finding by category" || ko "M3-6 refusal record locates the file-name finding by category"

# ---- M3-7: a COMPLETED Spark attempt needs exactly one new run directory with summary.json
for k in 0 2; do
  a="$t/ev/s-new$k/attempt-20261120T17000${k}Z"; NEW_RUNS="$k" mk_attempt spark "$a" COMPLETED
  o="$(import --spark-attempt "$a" 2>&1)" || true
  rk="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw/import-record.json"
  jq -e --arg k "$k" '[.checks[] | select(.name == "spark.run-directory")] | length == 1 and .[0].passed == false
    and (.[0].detail | test("runs-new.txt: " + $k + " "))' "$rk" > /dev/null &&
    jq -e '[.failures[].message] | any(test("spark.run-directory"))' "$rk" > /dev/null &&
    ok "M3-7 COMPLETED Spark attempt with $k new run directories -> failed spark.run-directory check" ||
    { ko "M3-7 Spark attempt with $k new run directories"; printf '%s\n' "$o"; jq -c '.checks' "$rk" 2>/dev/null || true; }
done

# ---- M3-8: path-style and dotted virtual-host buckets, s3a://, arn:aws:s3:::, virtual host, WSL
# /mnt/<d> local roots with their Windows and JSON-escaped forms
a="$t/ev/h-forms/attempt-20261120T180000Z"
EV_ROOT="/mnt/d/$WSL_ROOT_NAME" mk_attempt hadoop "$a" COMPLETED
{
  printf 'GET https://s3.us-east-1.amazonaws.com/%s/key\n' "$B_PATH"
  printf 'PUT https://%s.s3.us-east-1.amazonaws.com/key\n' "$B_DOT"
  printf 'copy s3a://%s/x\npolicy arn:aws:s3:::%s/*\nhost %s.s3.amazonaws.com\n' "$B_S3A" "$B_ARN" "$B_VH"
  printf 'win D:/%s/z and D:\\%s\\w\n' "$WSL_ROOT_NAME" "$WSL_ROOT_NAME"
} > "$a/step-logs/s-hadoop1/stderr"
printf '%s\n' '{"a":"D:\\'"$WSL_ROOT_NAME"'\\x","b":"\/mnt\/d\/'"$WSL_ROOT_NAME"'\/y","c":"\/d\/'"$WSL_ROOT_NAME"'\/v"}' > "$a/step-logs/s-hadoop1/paths.json"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
fr="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw"
leaked="$( [ "$rc" = 0 ] && leak_scan "$fr" || echo "import-refused")"
[ "$rc" = 0 ] && [ -z "$leaked" ] && ok "M3-8 every new reference form and local path form is redacted (no fake value left)" ||
  { ko "M3-8 new reference and path forms redacted (rc=$rc; found: $leaked)"; printf '%s\n' "$o"; }
se="$fr/hadoop/step-logs/s-hadoop1/stderr"
if grep -q 'https://s3.us-east-1.amazonaws.com/<redacted:bucket-[0-9]*>/key' "$se" 2>/dev/null &&
  grep -q 'https://<redacted:bucket-[0-9]*>.s3.us-east-1.amazonaws.com/key' "$se" &&
  grep -q 's3a://<redacted:bucket-[0-9]*>/x' "$se" && grep -q 'arn:aws:s3:::<redacted:bucket-[0-9]*>/\*' "$se" &&
  grep -q 'host <redacted:bucket-[0-9]*>.s3.amazonaws.com' "$se" &&
  grep -qF 'win <redacted:local-evidence-root>/z and <redacted:local-evidence-root>\w' "$se"; then rc1=0; else rc1=1; fi
pj="$fr/hadoop/step-logs/s-hadoop1/paths.json"
[ "$rc1" = 0 ] && jq -e '.a == "<redacted:local-evidence-root>\\x" and .b == "<redacted:local-evidence-root>/y" and .c == "<redacted:local-evidence-root>/v"' "$pj" > /dev/null &&
  ok "M3-8 placeholders keep the URL structure, and JSON-escaped paths stay valid JSON" || { ko "M3-8 placeholder structure"; cat "$se" "$pj" 2>/dev/null || true; }

# ---- M3-9: the approval bypass is refused in a shallow clone
git clone -q --depth 1 "file://$r" "$t/shallow" 2> /dev/null
[ "$(git -C "$t/shallow" rev-parse --is-shallow-repository)" = true ] || ko "M3-9 setup: the clone is shallow"
set +e; err="$(bash "$t/shallow/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh" --phase 15 --repo "$t/shallow" --no-approval-check --note x 2>&1)"; rc=$?; set -e
[ "$rc" = 2 ] && grep -q 'shallow' <<< "$err" && [ ! -e "$t/shallow/experiments/exp-a-pipeline-baseline/runs" ] &&
  ok "M3-9 --no-approval-check refused in a shallow clone" || { ko "M3-9 --no-approval-check refused in a shallow clone (rc=$rc)"; printf '%s\n' "$err"; }

# ---- M3-10: bucket names replaced only at bucket boundaries; short and vocabulary names refused
a="$t/ev/h-b-short/attempt-20261120T190000Z"; B_CUR=ab mk_attempt hadoop "$a" COMPLETED
refuse_case "M3-10 a bucket name shorter than 3 characters is refused with a clear message" 'shorter than 3 characters' --hadoop-attempt "$a"
a="$t/ev/h-b-vocab/attempt-20261120T190001Z"; B_CUR=metrics mk_attempt hadoop "$a" COMPLETED
refuse_case "M3-10 a bucket name equal to a manifest or schema word is refused with a clear message" 'vocabulary' --hadoop-attempt "$a"
jq -e '.findings | any(.kind == "bucket-name-in-vocabulary")' "$(newest_refusal)" > /dev/null &&
  ok "M3-10 refusal record names the vocabulary collision" || ko "M3-10 refusal record names the vocabulary collision"
# A resolved bucket that is a prefix of another bucket: both are replaced at their own boundaries.
a="$t/ev/h-b-prefix/attempt-20261120T190002Z"; B_CUR=fake-data-zz mk_attempt hadoop "$a" COMPLETED
printf 'INFO copy s3://fake-data-zz-logs/x to s3://fake-data-zz/y\n' > "$a/step-logs/s-hadoop1/stderr"
o="$(import --hadoop-attempt "$a" 2>&1)" && rc=0 || rc=$?
wr="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw"
[ "$rc" = 0 ] && grep -qx 'INFO copy s3://<redacted:bucket-[0-9]*>/x to s3://<redacted:bucket-[0-9]*>/y' "$wr/hadoop/step-logs/s-hadoop1/stderr" &&
  [ "$(grep -o '<redacted:bucket-[0-9]*>' "$wr/hadoop/step-logs/s-hadoop1/stderr" | sort -u | wc -l | tr -d ' ')" = 2 ] &&
  grep -q 'OUTPUT_S3_URI=s3://<redacted:bucket-[0-9]*>/scholarchain/dev/curated' "$wr/hadoop/run-config.resolved.txt" &&
  ! grep -rqF 'fake-data-zz' "$wr" && ok "M3-10 a bucket that prefixes another bucket: each replaced at its own boundary" ||
  { ko "M3-10 bucket prefix boundaries (rc=$rc)"; printf '%s\n' "$o"; cat "$wr/hadoop/step-logs/s-hadoop1/stderr" 2>/dev/null || true; }
# A resolved bucket name inside a longer word is never rewritten (no 'metadata' corruption) and
# never kept: the import fails closed.
a="$t/ev/h-b-word/attempt-20261120T190003Z"; B_CUR=fake-data-zz mk_attempt hadoop "$a" COMPLETED
printf 'INFO field metafake-data-zzx is not the bucket\n' > "$a/step-logs/s-hadoop1/stderr"
refuse_case "M3-10 a resolved bucket name inside a longer word is not rewritten; it fails closed" \
  'hadoop/step-log \(file [0-9]+\): bucket-[0-9]+ remains' --hadoop-attempt "$a"

# ======================================================================= WO-15-EA-M4 cases
# ---- M4-0: the independent oracle itself flags every account-key form and keeps counters
oracle_ok=1
while IFS= read -r form; do
  printf "$form\n" "$FAKE_LEFTOVER" > "$t/oracle.txt"
  [ "$(acct_ctx_oracle "$t/oracle.txt")" -ge 1 ] || { oracle_ok=0; printf 'oracle missed: %s\n' "$form"; }
done <<'FORMS'
Account ID: %s
<OwnerId>%s</OwnerId>
<Account>%s</Account>
{"Name":"AccountId","Value":"%s"}
{"Value":"%s","Name":"OwnerId"}
role arn:aws:iam::%s:role/x
FORMS
printf '"COMMITTED_HEAP_BYTES": %s,\n"PHYSICAL_MEMORY_BYTES": %s,\n{"Name":"SyntheticBytes","Value":"%s"}\n' "$HEAP12" "$PHYS12" "$VIRT12" > "$t/oracle.txt"
[ "$oracle_ok" = 1 ] && [ "$(acct_ctx_oracle "$t/oracle.txt")" = 0 ] &&
  ok "M4-0 the independent account-context oracle flags each key form and keeps bare 12-digit counters" ||
  ko "M4-0 the independent account-context oracle"

# ---- M4-1: an undiscovered second account in an account, owner, or account-ID key of any spelling,
# an XML element or attribute, or a Name/Value dimension pair fails closed, before raw/ is written
n=0
while IFS='|' read -r where label form; do
  n=$((n + 1)); a="$t/ev/h-m4key-$n/attempt-20261122T10$(printf '%02d' "$n")00Z"
  mk_attempt hadoop "$a" COMPLETED
  if [ "$where" = metrics ]; then
    md="$t/ev/metrics-m4key-$n"; mkdir -p "$md"
    printf "$form\n" "$FAKE_LEFTOVER" > "$md/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.data-1.json"
    refuse_case "M4-1 $label fails closed (metrics export)" \
      'metrics/metrics-data \(file 1\): account-context-(key|name-value|value-name) remains' --hadoop-attempt "$a" --metrics-dir "$md"
  else
    printf "INFO $form\n" "$FAKE_LEFTOVER" > "$a/step-logs/s-hadoop1/stderr"
    refuse_case "M4-1 $label fails closed (step log)" \
      'hadoop/step-log \(file [0-9]+\): account-context-(key|xml-element|xml-attribute|name-value|value-name) remains' --hadoop-attempt "$a"
  fi
done <<'FORMS'
log|key with a space (Account ID:)|Account ID: %s
log|key with a space, lowercase (account id)|caller account id %s
log|key with hyphens (Account-Id=)|Account-Id=%s
log|key with underscores (owner_account_id=)|owner_account_id=%s
log|camel-case key (callerAccountId:)|"callerAccountId": "%s"
log|XML element OwnerId|<OwnerId>%s</OwnerId>
log|XML element Account|<Account>%s</Account>
log|XML element with a namespace and an attribute|<ns:AccountId type="aws">\n  %s\n</ns:AccountId>
log|XML element with one nested element (Owner/ID)|<Owner>\n  <ID>%s</ID>\n</Owner>
log|XML attribute of an Owner element|<Owner id="%s"/>
log|XML attribute named for an account|<Grant accountId="%s"/>
metrics|CloudWatch dimension pair Name=AccountId|{"MetricDataResults":[],"Dimensions":[{"Name":"AccountId","Value":"%s"}]}
metrics|pretty-printed dimension pair Name=OwnerId|{\n  "Dimensions": [\n    {\n      "Name": "OwnerId",\n      "Value": "%s"\n    }\n  ]\n}
metrics|dimension pair with Value before Name|{"Dimensions":[{"Value":"%s","Name":"AccountId"}]}
log|JSON-escaped dimension pair|"{\\"Name\\":\\"AccountId\\",\\"Value\\":\\"%s\\"}"
log|CLI shorthand dimension Name=AccountId,Value=|--dimensions Name=AccountId,Value=%s
FORMS
jq -e '.recordForm == "full" and .reasonKind == "redaction-fail-closed"' "$(newest_refusal)" > /dev/null &&
  ok "M4-1 a fail-closed redaction refusal still writes the full record (recordForm full)" || ko "M4-1 full refusal record form"

# ---- M4-2: the fix does not over-match: Phase 4-shaped counters with bare 12-digit memory values
# (the nine committed Phase 4 counters reports, verbatim) and a non-account dimension pair with a
# 12-digit value import, values kept
a="$t/ev/h-m4p4/attempt-20261122T110000Z"; mk_attempt hadoop "$a" COMPLETED; emr_j09 "$a"
for f in "$r/docs/agent-runs/phase-04/pipeline/counters/"*.counters.json; do
  j="$(basename "$f" .counters.json)"; mkdir -p "$a/reports/phase-04-$j/_reports"; cp "$f" "$a/reports/phase-04-$j/_reports/counters.json"
done
md="$t/ev/metrics-m4p4"; mkdir -p "$md"
printf '{"MetricDataResults":[{"Id":"m0","Label":"X JobFlowId=j-SYNTHETIC0001","Values":[1]}],"Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"},{"Name":"SyntheticBytes","Value":"%s"}]}\n' "$VIRT12" \
  > "$md/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.data-1.json"
o="$(import --hadoop-attempt "$a" --metrics-dir "$md" 2>&1)" && rc=0 || rc=$?
pr="$runs/$(sed -n 's/^run_id=//p' <<< "$o")/raw"
same=1
for f in "$r/docs/agent-runs/phase-04/pipeline/counters/"*.counters.json; do
  j="$(basename "$f" .counters.json)"
  [ "$(jq -cS '.counters' "$f")" = "$(jq -cS '.counters' "$pr/hadoop/reports/phase-04-$j/_reports/counters.json" 2> /dev/null)" ] || same=0
done
[ "$rc" = 0 ] && [ "$same" = 1 ] && grep -q '"COMMITTED_HEAP_BYTES": 104087945216' "$pr/hadoop/reports/phase-04-j09-graph-candidate-export/_reports/counters.json" &&
  grep -qF "{\"Name\":\"SyntheticBytes\",\"Value\":\"$VIRT12\"}" "$pr/metrics/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.data-1.json" &&
  ok "M4-2 Phase 4 counters with bare 12-digit memory values and a non-account 12-digit dimension import, values kept" ||
  { ko "M4-2 Phase 4 counters import (rc=$rc, counters kept=$same)"; printf '%s\n' "$o"; }

# ---- M4-3: refused/ not writable: no record can be written, so the import exits 4 with the fixed,
# value-free message that tells the operator to record the attempt with --note
a="$t/ev/h-m4ro/attempt-20261122T120000Z"; mk_attempt hadoop "$a" COMPLETED
printf 'INFO peer role arn:aws:iam::%s:role/other\n' "$FAKE_LEFTOVER" > "$a/step-logs/s-hadoop1/stderr"
mkdir -p "$refused"; before="$(run_count)"; rbefore="$(refused_count)"
chmod a-w "$refused"
if touch "$refused/.probe" 2> /dev/null; then
  rm -f "$refused/.probe"; chmod u+w "$refused"
  ko "M4-3 setup: refused/ stays writable after chmod a-w (running as root?); the case cannot be tested"
else
  set +e; err="$(import --hadoop-attempt "$a" 2>&1 > /dev/null)"; rc=$?; set -e
  chmod u+w "$refused"
  [ "$rc" = 4 ] && [ "$(run_count)" = "$before" ] && [ "$(refused_count)" = "$rbefore" ] &&
    grep -qF 'UNRECORDED: the import stopped after the evidence was read and no refusal record could be written' <<< "$err" &&
    grep -qF -- '--note' <<< "$err" &&
    ! grep -qF -e "$FAKE_ACCT" -e "$FAKE_LEFTOVER" -e "$B_RAW" -e "$B_LOG" -e "$FAKE_PROFILE" -e "$FAKE_USER" -e "$t" <<< "$err" &&
    ok "M4-3 unwritable refused/: exit 4, no run directory, fixed value-free message naming --note" ||
    { ko "M4-3 unwritable refused/ (rc=$rc)"; printf '%s\n' "$err"; }
fi
# A good attempt, and a stub directory whose tool fails only on one call; the real tools stay first
# for everything else.
real_jq="$(command -v jq)" real_date="$(command -v date)"
mkstub() { # <dir> <tool> <real path> <argument glob that makes it fail>
  mkdir -p "$1"
  printf '#!/usr/bin/env bash\nfor a in "$@"; do case "$a" in %s) echo "stub %s: forced failure" >&2; exit 5 ;; esac; done\nexec "%s" "$@"\n' "$4" "$2" "$3" > "$1/$2"
  chmod +x "$1/$2"
}
# minimal_case <label> <stub dir> <expected exit> <reason kind> <stage> <import args>...: the exit
# code, no run directory, exactly one new MINIMAL record with that reason and stage, valid JSON,
# read-only, and no fake value in stderr or in the record.
minimal_case() {
  local label="$1" sd="$2" want="$3" rk="$4" st="$5" before rbefore err rc rf; shift 5
  before="$(run_count)"; rbefore="$(refused_count)"
  set +e; err="$(PATH="$sd:$PATH" import "$@" 2>&1 > /dev/null < /dev/null)"; rc=$?; set -e
  rf="$(newest_refusal)"
  if [ "$rc" = "$want" ] && [ "$(run_count)" = "$before" ] && [ "$(refused_count)" = $((rbefore + 1)) ] && [ -n "$rf" ] && [ ! -w "$rf" ] &&
    jq -e --arg rk "$rk" --arg st "$st" --argjson rc "$want" '.schemaVersion == "scholarchain-experiment-pipeline-refusal-v1"
      and .recordForm == "minimal" and .reasonKind == $rk and .stage == $st and .exitCode == $rc
      and (.scriptLine == null or (.scriptLine | type == "number")) and (.attempts.hadoop | test("^[0-9]{8}T[0-9]{6}Z$"))
      and (.runIdCandidate | test("^exp-a-pipeline-baseline\\.[0-9]{8}T[0-9]{6}Z\\.[0-9a-f]{12}$"))
      and (.manifest.sha256 | test("^[0-9a-f]{64}$")) and (has("findings") | not)' "$rf" > /dev/null &&
    [[ "$(basename "$rf")" =~ ^exp-a-pipeline-baseline\.[0-9]{8}T[0-9]{6}Z\.[0-9a-f]{12}\.refused-[0-9]{8}T[0-9]{6}Z(-[0-9]+)?\.json$ ]] &&
    [ -z "$(leak_scan "$refused")" ] &&
    ! grep -qF -e "$FAKE_ACCT" -e "$FAKE_LEFTOVER" -e "$B_RAW" -e "$B_LOG" -e "$FAKE_PROFILE" -e "$FAKE_USER" -e "$t" <<< "$err"; then
    ok "$label"
  else
    ko "$label (rc=$rc)"; printf '%s\n' "$err"; cat "$rf" 2> /dev/null || true
  fi
}
# ---- M4-4: a set -e abort in step 4 (jq fails reading maxWallMinutes) leaves a minimal record, exit 3
mkstub "$t/stub-jq-step4" jq "$real_jq" '*maxWallMinutes*'
a="$t/ev/h-m4jq/attempt-20261122T130000Z"; mk_attempt hadoop "$a" COMPLETED
minimal_case "M4-4 a jq failure in step 4 (outside the redactor) leaves a minimal refusal record: exit 3, stage checks" \
  "$t/stub-jq-step4" 3 aborted-after-evidence-read checks --hadoop-attempt "$a"
# ---- M4-5: a set -e abort in step 4 (date cannot parse a step timeline) leaves a minimal record
mkstub "$t/stub-date-step4" date "$real_date" '-d'
a="$t/ev/h-m4date/attempt-20261122T130100Z"; mk_attempt hadoop "$a" COMPLETED
minimal_case "M4-5 a date failure in step 4 leaves a minimal refusal record: exit 3, stage checks" \
  "$t/stub-date-step4" 3 aborted-after-evidence-read checks --hadoop-attempt "$a"
# ---- M4-6: the full record cannot be built (jq fails on the refusal filter): the minimal record is
# written instead, the refusal keeps exit 2, and no half-written full record is left
mkstub "$t/stub-jq-refusal" jq "$real_jq" '*"def tok("*'
a="$t/ev/h-m4full/attempt-20261122T130200Z"; mk_attempt hadoop "$a" COMPLETED
printf 'INFO peer role arn:aws:iam::%s:role/other\n' "$FAKE_LEFTOVER" > "$a/step-logs/s-hadoop1/stderr"
minimal_case "M4-6 full refusal record not writable: the minimal record is written (exit 2, redaction-fail-closed, stage redact)" \
  "$t/stub-jq-refusal" 2 redaction-fail-closed redact --hadoop-attempt "$a"
# ---- M4-7: a refusal BEFORE the evidence is read (step 2: the same evidence imported twice) still
# writes no refusal record
rbefore="$(refused_count)"
set +e; import --hadoop-attempt "$t/ev/h-m4p4/attempt-20261122T110000Z" --metrics-dir "$t/ev/metrics-m4p4" > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && [ "$(refused_count)" = "$rbefore" ] && ok "M4-7 a refusal before the evidence is read (re-import) writes no refusal record" ||
  ko "M4-7 refusal before the evidence is read (rc=$rc)"

# ---- CLOSE-7 (WO-15-EA-CLOSE-7): Hadoop output records from the export manifest; CloudWatch metric
# cap, refused-attempt, shared-window, and unused-cluster limitations; determinism. Two sibling runs
# are forged from case 1's import and resealed in their own experiments tree: X keeps only the
# Hadoop arm (cluster j-SYNTHETIC0001, an export manifest, a NOTE with the cap and the window); Y keeps
# only the Spark arm, later, on the same cluster (a "Spark attempt 1" NOTE, three refused-attempt
# NOTEs of the importer's form, no cap or window NOTE). Both hold the same metrics/ export: three
# listed and two selected metrics for j-SYNTHETIC0001, datapoints for j-SYNTHETIC0002 (used by
# neither run), and emr-cluster-ids.txt naming j-SYNTHETIC0001 from two gathered run summaries.
c7="$t/c7/experiments/exp-a-pipeline-baseline"
ridX=exp-a-pipeline-baseline.20261120T095900Z.c70000000001 ridY=exp-a-pipeline-baseline.20261120T102500Z.c70000000002
reseal() { (cd "$1" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$t/sums" && mv "$t/sums" "$1/SHA256SUMS"; }
c7_metrics() { # <raw dir>
  local md="$1/metrics" s=AWS_ElasticMapReduce.JobFlowId
  rm -rf "$md"; mkdir -p "$md"
  printf '{"Metrics":[{"Namespace":"AWS/ElasticMapReduce","MetricName":"AppsRunning","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"}]},{"Namespace":"AWS/ElasticMapReduce","MetricName":"HDFSBytesRead","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"},{"Name":"JobId","Value":"job_1_0001"}]},{"Namespace":"AWS/ElasticMapReduce","MetricName":"HDFSBytesRead","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"},{"Name":"JobId","Value":"job_1_0002"}]}]}\n' > "$md/$s-j-SYNTHETIC0001.list.json"
  printf '[{"Namespace":"AWS/ElasticMapReduce","MetricName":"AppsRunning","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"}]},{"Namespace":"AWS/ElasticMapReduce","MetricName":"HDFSBytesRead","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0001"},{"Name":"JobId","Value":"job_1_0001"}]}]\n' > "$md/$s-j-SYNTHETIC0001.selected.json"
  printf '{"MetricDataResults":[{"Id":"m0","Label":"AppsRunning Average JobFlowId=j-SYNTHETIC0001","Timestamps":["2026-11-20T04:45:00-06:00","2026-11-20T03:55:00-06:00"],"Values":[1,0]}],"Messages":[]}\n' > "$md/$s-j-SYNTHETIC0001.data-1.json"
  printf '{"Metrics":[{"Namespace":"AWS/ElasticMapReduce","MetricName":"AppsRunning","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0002"}]}]}\n' > "$md/$s-j-SYNTHETIC0002.list.json"
  printf '[{"Namespace":"AWS/ElasticMapReduce","MetricName":"AppsRunning","Dimensions":[{"Name":"JobFlowId","Value":"j-SYNTHETIC0002"}]}]\n' > "$md/$s-j-SYNTHETIC0002.selected.json"
  printf '{"MetricDataResults":[{"Id":"m0","Label":"AppsRunning Average JobFlowId=j-SYNTHETIC0002","Timestamps":["2026-11-20T12:00:00+00:00"],"Values":[2]}],"Messages":[]}\n' > "$md/$s-j-SYNTHETIC0002.data-1.json"
  printf 'j-SYNTHETIC0001 argument,pipeline/1/run-summary.txt,pipeline/2/run-summary.txt\nj-SYNTHETIC0002 argument,pipeline/3/run-summary.txt\n' > "$md/emr-cluster-ids.txt"
}
REFUSED_A='refused attempt 20261120T050000Z, arm hadoop, cluster j-SYNTHREFUSED1: refused at the cluster state check (refusal step not recorded in the attempt directory; taken from human-gate.md) before any EMR step was submitted; not imported (human decision); raw evidence preserved in the sealed archive 20261120T120000Z-synthetic (sha256 '"$T64a"')'
REFUSED_B='refused attempt 20261120T051000Z, arm hadoop, cluster j-SYNTHREFUSED2: refused at the cluster state check (refusal step not recorded in the attempt directory; taken from human-gate.md) before any EMR step was submitted; not imported (human decision); raw evidence preserved in the sealed archive 20261120T120000Z-synthetic (sha256 '"$T64a"')'
REFUSED_C='refused attempt 20261120T052000Z, arm hadoop, cluster j-SYNTHREFUSED3: refused at the add-steps payload check, after the create-only S3 staging uploads (refusal step not recorded in the attempt directory; taken from human-gate.md) before any EMR step was submitted; not imported (human decision); raw evidence preserved in the sealed archive 20261120T120000Z-synthetic (sha256 '"$T64a"')'
c7_build() { # <experiments/exp-a tree>: writes runs X and Y
  local root="$1" x="$1/runs/$ridX" y="$1/runs/$ridY" ex
  rm -rf "$root"; mkdir -p "$root/runs"
  cp -R "$runs/$rid" "$x" && cp -R "$runs/$rid" "$y" && chmod -R u+w "$x" "$y"
  # X: the Hadoop arm only, with an export manifest and the J09 counters next to it.
  rm -rf "$x/raw/spark"
  jq --arg id "$ridX" '.runId = $id | .steps |= map(select(.arm == "hadoop"))
    | .failures += [{at: "2026-11-20T12:00:00Z", step: "NOTE", message: "Metrics cap: the CloudWatch metric list for cluster j-SYNTHETIC0001 returned 2 metrics, exactly the per-cluster cap of 2, so that list may be truncated. Window 2026-11-20T09:50:00Z..2026-11-20T11:00:00Z, period 60 s."}]' \
    "$x/raw/import-record.json" > "$t/c7.json" && mv "$t/c7.json" "$x/raw/import-record.json"
  ex="$x/raw/hadoop/reports/j09-graph-candidate-export/snapshot=s/run_id=t/_reports"
  mkdir -p "$ex"
  printf '{"schemaVersion":"hadoop-export-manifest-v1","tables":[{"table":"works","path":"export/works","schemaVersion":"work-record-v1","contract":"core","partitionColumn":"source","records":7},{"table":"pair-candidates","path":"export/pair-candidates","schemaVersion":"mention-pair-candidate-v1","contract":"core","partitionColumn":"year","records":5,"bytes":1234}],"notExported":{"match-decisions":"none yet"}}\n' > "$ex/export-manifest.json"
  printf '{"schemaVersion":"hadoop-counters-report-v1","job":"j09-graph-candidate-export","hadoopJobId":"job_1_0009","reducers":4,"counters":{"org.apache.hadoop.mapreduce.TaskCounter":{"MAP_INPUT_RECORDS":12,"REDUCE_OUTPUT_RECORDS":0},"scholarchain.j09":{"EXPORTED_RECORDS":12,"EXPORTED_WORKS":7,"EXPORTED_PAIR_CANDIDATES":5}}}\n' > "$ex/counters.json"
  # Y: the Spark arm only, 10:30..10:40 on the same cluster, with the attempt NOTE and three refusals.
  rm -rf "$y/raw/hadoop"
  jq --arg id "$ridY" --arg a "$REFUSED_A" --arg b "$REFUSED_B" --arg c "$REFUSED_C" '.runId = $id
    | .steps |= map(select(.arm == "spark") | .startUtc = "2026-11-20T10:30:00Z" | .endUtc = "2026-11-20T10:40:00Z")
    | .failures += [{at: "2026-11-20T12:00:00Z", step: "NOTE", message: "Spark attempt 1 (attempt 20261120T102500Z, cluster j-SYNTHETIC0001, steps 2026-11-20T10:30:00Z..10:40:00Z) synthetic note"},
                    {at: "2026-11-20T12:00:00Z", step: "NOTE", message: $a}, {at: "2026-11-20T12:00:00Z", step: "NOTE", message: $b},
                    {at: "2026-11-20T12:00:00Z", step: "NOTE", message: $c}]' \
    "$y/raw/import-record.json" > "$t/c7.json" && mv "$t/c7.json" "$y/raw/import-record.json"
  for d in "$x" "$y"; do
    jq --arg id "$(basename "$d")" '.runId = $id' "$d/raw/redaction-record.json" > "$t/c7.json" && mv "$t/c7.json" "$d/raw/redaction-record.json"
    c7_metrics "$d/raw"; reseal "$d/raw"
  done
}
c7_derive() { # <tree> <run ID>: derive exit code
  local rc; set +e; python3 -I "$der" --run-dir "$1/runs/$2" --reference-counters "$r/docs/agent-runs/phase-04/pipeline/counters" > /dev/null 2> "$t/c7.err"; rc=$?; set -e; return "$rc"
}
c7_build "$c7"
c7_derive "$c7" "$ridX" && c7_derive "$c7" "$ridY" && ok "CLOSE-7 derive runs on both forged sibling runs" ||
  { ko "CLOSE-7 derive runs on both forged sibling runs"; cat "$t/c7.err"; }
dX="$c7/derived/$ridX" dY="$c7/derived/$ridY"
# 1 Output records per table and in total from the export manifest, with the counter next to each.
[ "$(head -n 1 "$dX/hadoop-outputs.tsv" 2> /dev/null)" = $'table\trecords\tmanifest.bytes\tjob\tschemaVersion\tcontract\tpartitionColumn\tderivedFrom\tpath\texportedCounter\tcounterResult' ] &&
  grep -qxF $'pair-candidates\t5\t1234\tj09-graph-candidate-export\tmention-pair-candidate-v1\tcore\tyear\tabsent\texport/pair-candidates\t5\tequal' "$dX/hadoop-outputs.tsv" &&
  grep -qxF $'works\t7\tabsent\tj09-graph-candidate-export\twork-record-v1\tcore\tsource\tabsent\texport/works\t7\tequal' "$dX/hadoop-outputs.tsv" &&
  [ "$(tail -n 1 "$dX/hadoop-outputs.tsv")" = $'(total)\t12\tabsent\t\t\t\t\t\t\t12\tequal' ] &&
  [ "$(wc -l < "$dX/hadoop-outputs.tsv" | tr -d ' ')" = 4 ] &&
  ok "CLOSE-7 hadoop-outputs.tsv: records per table and in total from the export manifest, bytes column, counter next to each" ||
  { ko "CLOSE-7 hadoop-outputs.tsv from the export manifest"; cat -A "$dX/hadoop-outputs.tsv" 2> /dev/null || true; }
grep -qxF '| hadoop.outputRecords | 12 |' "$dX/results.md" && grep -qxF -- '- works: 7' "$dX/results.md" &&
  grep -qxF -- '- pair-candidates: 5' "$dX/results.md" && grep -qxF -- '- total: 12 (EXPORTED_RECORDS counter: 12, equal)' "$dX/results.md" &&
  grep -qxF 'Not exported, per the manifest: match-decisions (none yet).' "$dX/results.md" &&
  [ "$(jq -r '.hadoop.outputRecords' "$dX/summary.json")" = 12 ] &&
  ok "CLOSE-7 results.md: summary row hadoop.outputRecords 12 and the per-table section" ||
  { ko "CLOSE-7 results.md output records"; sed -n '/## Hadoop output records/,/## Failures/p' "$dX/results.md" 2> /dev/null || true; }
# 2 No manifest: 'absent' and nothing else.
[ "$(sed -n '/^## Hadoop output records$/,/^## Failures$/p' "$dY/results.md")" = $'## Hadoop output records\n\nabsent\n\n## Failures' ] &&
  grep -qxF '| hadoop.outputRecords | absent |' "$dY/results.md" && [ "$(cat "$dY/hadoop-outputs.tsv")" = $'table\trecords' ] &&
  [ "$(jq -r '.hadoop.outputRecords' "$dY/summary.json")" = null ] &&
  ok "CLOSE-7 without an export manifest the section and the summary row say 'absent' and nothing else; no table rows" ||
  { ko "CLOSE-7 absent export manifest"; sed -n '/## Hadoop output records/,/## Failures/p' "$dY/results.md" 2> /dev/null || true; cat "$dY/hadoop-outputs.tsv" 2> /dev/null || true; }
# 3 Metric cap: listed above exported, cap from the NOTE (X) or the documented 100 (Y), named.
capX='- The CloudWatch metric list for j-SYNTHETIC0001 had 3 metrics and 2 were exported (per-cluster cap 2); 1 were not exported (HDFSBytesRead JobId=job_1_0002). Source: raw/metrics/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.list.json and .selected.json; the cap is the one recorded in the import record of run '"$ridX"' (this run). The import record'"'"'s metrics note says the list returned 2 metrics; that is the exported count, the sealed list holds 3.'
capY='- The CloudWatch metric list for j-SYNTHETIC0001 had 3 metrics and 2 were exported (per-cluster cap 2); 1 were not exported (HDFSBytesRead JobId=job_1_0002). Source: raw/metrics/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.list.json and .selected.json; the cap is the one recorded in the import record of run '"$ridX"', whose raw/metrics/ is byte-identical to this run'"'"'s.'
grep -qxF -- "$capX" "$dX/results.md" && grep -qxF -- "$capY" "$dY/results.md" &&
  [ "$(grep -c 'CloudWatch metric list for j-SYNTHETIC0002' "$dX/results.md")" = 0 ] &&
  ok "CLOSE-7 metric-cap limitation: listed 3, exported 2, the unexported metric named; cap from the NOTE or the labelled documented cap" ||
  { ko "CLOSE-7 metric-cap limitation"; grep 'metric list' "$dX/results.md" "$dY/results.md" || true; }
# 4 Refused attempts: one reworded limitation per 'refused attempt' NOTE.
refC='- Attempt 20261120T052000Z (Hadoop arm, cluster j-SYNTHREFUSED3) was refused at the add-steps payload check, after the create-only S3 staging uploads, before any EMR step was submitted, and was not imported (human decision); its raw evidence is preserved in the sealed archive 20261120T120000Z-synthetic (sha256 '"$T64a"'). Source of the refusal point: refusal step not recorded in the attempt directory; taken from human-gate.md. raw/metrics/ holds no metrics for cluster j-SYNTHREFUSED3, and metrics/emr-cluster-ids.txt does not name it.'
[ "$(sed -n '/^## Limitations$/,$p' "$dY/results.md" | grep -c '^- Attempt [0-9]*T[0-9]*Z (Hadoop arm, cluster j-SYNTHREFUSED[123]) was refused at ')" = 3 ] && grep -qxF -- "$refC" "$dY/results.md" &&
  ! sed -n '/^## Limitations$/,$p' "$dY/results.md" | grep -q '^- refused attempt' &&
  ! grep -q 'not part of this run' "$dY/results.md" && [ "$(grep -c 'was refused at' "$dX/results.md")" = 0 ] &&
  ok "CLOSE-7 refused-attempt NOTEs become three reworded limitations (not quoted raw); none in a run without them" ||
  { ko "CLOSE-7 refused-attempt limitations"; sed -n '/## Limitations/,$p' "$dY/results.md" 2> /dev/null || true; }
# 5 Shared window: both runs name both arms (X from Y's sealed raw/ and back), the window source,
# and the unused cluster in Y (which neither run used: no attribution).
mix='The metrics for that cluster mix the Hadoop arm and Spark attempt 1 and cannot be split between them.'
grep -qF -- "- The CloudWatch window for cluster j-SYNTHETIC0001 (archive window 2026-11-20T09:50:00Z..2026-11-20T11:00:00Z, recorded in the import record of run $ridX (this run); datapoints 2026-11-20T09:55:00Z..2026-11-20T10:45:00Z in raw/metrics/) covers more than one arm or attempt: the Hadoop arm (this run, steps " "$dX/results.md" &&
  grep -qF -- "and Spark attempt 1 (run $ridY, from its sealed raw/, steps 2026-11-20T10:30:00Z..2026-11-20T10:40:00Z); metrics/emr-cluster-ids.txt names the cluster from 2 gathered run summaries (pipeline/1/run-summary.txt, pipeline/2/run-summary.txt). $mix" "$dX/results.md" &&
  grep -qF -- "archive window 2026-11-20T09:50:00Z..2026-11-20T11:00:00Z, recorded in the import record of run $ridX, whose raw/metrics/ is byte-identical to this run's" "$dY/results.md" &&
  grep -qF -- "the Hadoop arm (run $ridX, from its sealed raw/, steps " "$dY/results.md" && grep -qF -- "and Spark attempt 1 (this run, steps 2026-11-20T10:30:00Z..2026-11-20T10:40:00Z)" "$dY/results.md" &&
  grep -qF -- "$mix" "$dY/results.md" &&
  grep -qF -- "- cloudwatch.tsv contains rows for j-SYNTHETIC0002, a cluster this run did not use" "$dY/results.md" &&
  grep -qF -- "- cloudwatch.tsv contains rows for j-SYNTHETIC0002, a cluster this run did not use" "$dX/results.md" &&
  grep -qxF "The CloudWatch coverage limitations also read the sealed raw/ of sibling run $ridY of this experiment (each verified against its own SHA256SUMS)." "$dX/results.md" &&
  ok "CLOSE-7 shared-window limitation in both runs (Hadoop arm and Spark attempt 1, window source named) and the unused-cluster line" ||
  { ko "CLOSE-7 shared-window limitation"; grep -h 'CloudWatch window\|cloudwatch.tsv contains\|sibling' "$dX/results.md" "$dY/results.md" || true; }
# Without the sibling's verified raw/ the other attempt is only counted, never named, and the skip is said.
chmod -R u+w "$c7/runs/$ridY"; printf 'x' >> "$c7/runs/$ridY/raw/spark/run-summary.txt"
c7_derive "$c7" "$ridX" &&
  grep -qF -- "the Hadoop arm (this run, steps " "$dX/results.md" &&
  grep -qF -- "and 1 other gathered run summary that no imported run's raw/ identifies; " "$dX/results.md" &&
  grep -qF -- "mix the Hadoop arm and the other run and cannot be split between them." "$dX/results.md" &&
  ! grep -q 'Spark attempt 1' "$dX/results.md" &&
  grep -qxF -- "- Sibling run $ridY was not consulted for the CloudWatch coverage statements: its raw/ does not verify against its SHA256SUMS." "$dX/results.md" &&
  ok "CLOSE-7 a sibling whose raw/ fails its seal is not used: the other attempt is counted, not named, and the skip is a limitation" ||
  { ko "CLOSE-7 tampered sibling"; grep -h 'CloudWatch window\|Sibling' "$dX/results.md" || true; cat "$t/c7.err"; }
# 6 Determinism: a rebuilt tree derives byte-identical outputs, twice in a row.
c7_build "$c7"; c7_derive "$c7" "$ridX" && c7_derive "$c7" "$ridY" && cp -R "$c7/derived" "$t/c7d1" &&
  c7_derive "$c7" "$ridY" && c7_derive "$c7" "$ridX" && diff -r "$t/c7d1" "$c7/derived" > /dev/null &&
  c7_build "$t/c7b/experiments/exp-a-pipeline-baseline" && c7_derive "$t/c7b/experiments/exp-a-pipeline-baseline" "$ridX" &&
  c7_derive "$t/c7b/experiments/exp-a-pipeline-baseline" "$ridY" && diff -r "$t/c7d1" "$t/c7b/experiments/exp-a-pipeline-baseline/derived" > /dev/null &&
  ok "CLOSE-7 derive is byte-identical on rerun, in either order, and in a second tree" || ko "CLOSE-7 derive is byte-identical on rerun"
leaked="$(leak_scan "$c7/derived")"
[ -z "$leaked" ] && ok "CLOSE-7 derived outputs hold no fake value" || ko "CLOSE-7 derived outputs hold no fake value (found: $leaked)"
# ---- CLOSE-7-R1 (review findings). Each variant rebuilds X and Y in its own tree, changes X (or Y),
# reseals, and derives. vX/vY/vE: X's raw, Y's raw, X's export-manifest.json in the current variant.
c7v=0
c7_var() { c7v=$((c7v + 1)); vroot="$t/c7v$c7v/experiments/exp-a-pipeline-baseline"; c7_build "$vroot"
  vX="$vroot/runs/$ridX/raw" vY="$vroot/runs/$ridY/raw" vE="$vroot/runs/$ridX/raw/hadoop/reports/j09-graph-candidate-export/snapshot=s/run_id=t/_reports/export-manifest.json"; }
jq_inplace() { local f="${*: -1}"; jq "${@:1:$#-1}" "$f" > "$t/c7j.json" && mv "$t/c7j.json" "$f"; } # [jq args...] <filter> <file>
# refused_case_c7 <label> <expected stderr text> <value that must not be printed>: X refused, exit 2,
# no traceback, the value not in stderr, nothing written for X.
refused_c7() {
  reseal "$vX"; local rc=0; c7_derive "$vroot" "$ridX" || rc=$?
  if [ "$rc" = 2 ] && grep -qF -- "$2" "$t/c7.err" && ! grep -q Traceback "$t/c7.err" && ! grep -qF -- "$3" "$t/c7.err" &&
    [ ! -e "$vroot/derived/$ridX" ]; then ok "$1"; else ko "$1 (rc=$rc)"; cat "$t/c7.err"; fi
}
# MAJOR: a schemaVersion with a newline and a table string with a tab are escaped to one line; a
# field name with a tab, a field name holding an unredacted bucket, and a value holding one refuse.
c7_var; jq_inplace '.schemaVersion = "v1\nINJECTED" | .tables[0].contract = "co\tre"' "$vE"; reseal "$vX"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  grep -qF 'json (schemaVersion v1\nINJECTED). Records written' "$dV/results.md" && ! grep -qx 'INJECTED.*' "$dV/results.md" &&
  grep -qF $'\tco\\tre\t' "$dV/hadoop-outputs.tsv" && [ "$(awk -F'\t' 'NF != 11' "$dV/hadoop-outputs.tsv" | wc -l | tr -d ' ')" = 0 ] &&
  ok "CLOSE-7-R1 manifest schemaVersion with a newline and a table value with a tab are escaped (one line, column count kept)" ||
  { ko "CLOSE-7-R1 manifest text escaping"; cat "$t/c7.err"; grep -n 'schemaVersion' "$dV/results.md" 2> /dev/null || true; }
c7_var; jq_inplace '.tables[0] += {"by\ttes": 3}' "$vE"
refused_c7 "CLOSE-7-R1 a manifest field name with a tab refuses (exit 2; category and ordinal only)" \
  "export manifest 1 table 1 has a field name that is not a plain identifier" 'by'
c7_var; jq_inplace --arg k "s3://$B_LOG/x" '.tables[0] += {($k): 3}' "$vE"
refused_c7 "CLOSE-7-R1 a manifest field name holding an s3:// bucket refuses, the bucket not printed" \
  "export manifest 1 table 1 has a field name that is not a plain identifier" "$B_LOG"
c7_var; jq_inplace --arg k "s3://$B_LOG/x" '.tables[1].path = $k' "$vE"
refused_c7 "CLOSE-7-R1 a manifest value holding an s3:// bucket refuses, the bucket not printed" \
  "export manifest 1 table 2 field path holds an unredacted bucket reference" "$B_LOG"
c7_var; jq_inplace --arg k "s3://$B_LOG/x" '.schemaVersion = $k' "$vE"
refused_c7 "CLOSE-7-R1 a manifest schemaVersion holding an s3:// bucket refuses, the bucket not printed" \
  "export manifest 1 schemaVersion holds an unredacted bucket reference" "$B_LOG"
c7_var; jq_inplace --arg k "s3://$B_LOG/x" '.notExported[$k] = "x"' "$vE"
refused_c7 "CLOSE-7-R1 a notExported name that is not a plain identifier refuses, the value not printed" \
  "export manifest 1 notExported entry 2 has a name that is not a plain identifier" "$B_LOG"
# MINOR 2: counters that are not an object refuse cleanly.
c7_var; jq_inplace '.counters = [1, 2]' "$(dirname "$vE")/counters.json"
refused_c7 "CLOSE-7-R1 a counters report whose counters are not an object refuses cleanly (exit 2, no traceback)" \
  "Hadoop counters report 2 (sorted path order): its counters are not an object" 'zz-none'
c7_var; jq_inplace '.counters["scholarchain.j09"] = "x"' "$(dirname "$vE")/counters.json"
refused_c7 "CLOSE-7-R1 a scholarchain counter group that is not an object refuses cleanly" \
  "Hadoop counters report 2 (sorted path order): counter group 2 is not an object" 'zz-none'
# MINOR 3: an extra numeric field named like a derived column gets its own prefixed column.
c7_var; jq_inplace '.tables[0] += {"exportedCounter": 99, "counterResult": 1}' "$vE"; reseal "$vX"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  [ "$(head -n 1 "$dV/hadoop-outputs.tsv")" = $'table\trecords\tmanifest.bytes\tmanifest.counterResult\tmanifest.exportedCounter\tjob\tschemaVersion\tcontract\tpartitionColumn\tderivedFrom\tpath\texportedCounter\tcounterResult' ] &&
  grep -qxF $'works\t7\tabsent\t1\t99\tj09-graph-candidate-export\twork-record-v1\tcore\tsource\tabsent\texport/works\t7\tequal' "$dV/hadoop-outputs.tsv" &&
  ok "CLOSE-7-R1 extra manifest fields named like derived columns become manifest.<name> columns; derived columns unchanged" ||
  { ko "CLOSE-7-R1 extra field collision"; cat "$t/c7.err"; cat "$dV/hadoop-outputs.tsv" 2> /dev/null || true; }
# MINOR 4 and 5: a NextToken makes the list a truncated page; a note count that is neither the listed
# nor the exported count is stated neutrally.
c7_var; jq_inplace '.NextToken = "synthetic-token"' "$vX/metrics/AWS_ElasticMapReduce.JobFlowId-j-SYNTHETIC0001.list.json"
jq_inplace '(.failures[] | select(.step == "NOTE" and (.message | startswith("Metrics cap"))) | .message) |= sub("returned 2 metrics"; "returned 7 metrics")' "$vX/import-record.json"
reseal "$vX"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  grep -qF -- "- The CloudWatch metric list for j-SYNTHETIC0001 was truncated at the CLI page bound of 500 (list.json carries a NextToken, so it is not the full list); the saved page had 3 metrics and 2 were exported (per-cluster cap 2); 1 of the saved page were not exported, and metrics beyond the page are unknown (HDFSBytesRead JobId=job_1_0002)." "$dV/results.md" &&
  grep -qF -- "The import record's metrics note says the list returned 7 metrics; the saved list page holds 3 and 2 were exported." "$dV/results.md" &&
  ! grep -q 'that is the exported count' "$dV/results.md" && ! grep -q 'list for j-SYNTHETIC0001 had 3 metrics' "$dV/results.md" &&
  ok "CLOSE-7-R1 a NextToken is reported as a truncated page, and a note count matching neither number is stated neutrally" ||
  { ko "CLOSE-7-R1 NextToken and neutral note count"; cat "$t/c7.err"; grep 'metric list' "$dV/results.md" 2> /dev/null || true; }
# MINOR 7: CRLF in emr-cluster-ids.txt is stripped; a source entry outside the strict form refuses.
c7_var; sed -i 's/$/\r/' "$vX/metrics/emr-cluster-ids.txt"; reseal "$vX"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  grep -qF "names the cluster from 2 gathered run summaries (pipeline/1/run-summary.txt, pipeline/2/run-summary.txt). The metrics" "$dV/results.md" &&
  ! grep -q $'\r' "$dV/results.md" && grep -qF 'metrics/emr-cluster-ids.txt: argument, pipeline/3/run-summary.txt;' "$dV/results.md" &&
  ok "CLOSE-7-R1 CRLF line ends in emr-cluster-ids.txt are stripped" || { ko "CLOSE-7-R1 CRLF in emr-cluster-ids.txt"; cat "$t/c7.err"; }
c7_var; printf 'j-SYNTHETIC0001 argument,../%s/run-summary.txt\n' "$B_LOG" > "$vX/metrics/emr-cluster-ids.txt"
refused_c7 "CLOSE-7-R1 an emr-cluster-ids.txt source entry outside the strict form refuses, the entry not printed" \
  "raw/metrics/emr-cluster-ids.txt line 1 has a source entry not in the expected form" "$B_LOG"
# MINOR 6 and 10: the generic refused fallback (a note not in the importer's form) adds nothing.
c7_var; jq_inplace '.failures += [{at: "2026-11-20T12:00:00Z", step: "NOTE", message: "refused attempt in an unknown form"}]' "$vY/import-record.json"
reseal "$vY"; c7_derive "$vroot" "$ridY" &&
  grep -qxF -- "- An import note records a refused attempt in a form this tool does not parse; the note is listed under Failures." "$vroot/derived/$ridY/results.md" &&
  [ "$(grep -c '^- Attempt .* was refused at ' "$vroot/derived/$ridY/results.md")" = 3 ] &&
  ok "CLOSE-7-R1 a refused-attempt note not in the importer's form gets the generic line, the parsed ones are unchanged" ||
  { ko "CLOSE-7-R1 generic refused fallback"; cat "$t/c7.err"; }
# MINOR 8 and 10: sibling entries that are not used, each with its reason: a name that is not a run ID,
# a run directory without raw/, a symbolic link to Y, and a copy of Y whose record names Y.
c7_var
sib_a=exp-a-pipeline-baseline.20261120T000000Z.c7000000000a sib_b=exp-a-pipeline-baseline.20261120T000000Z.c7000000000b
sib_c=exp-a-pipeline-baseline.20261120T000000Z.c7000000000c
mkdir -p "$vroot/runs/not-a-run" "$vroot/runs/$sib_a"
ln -s "$vroot/runs/$ridY" "$vroot/runs/$sib_b"
cp -R "$vroot/runs/$ridY" "$vroot/runs/$sib_c"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  grep -qxF -- "- A directory under runs/ whose name is not a run ID of this experiment was ignored for the CloudWatch coverage statements." "$dV/results.md" &&
  grep -qxF -- "- Sibling run $sib_a was not consulted for the CloudWatch coverage statements: has no raw/ directory." "$dV/results.md" &&
  grep -qxF -- "- Sibling run $sib_b was not consulted for the CloudWatch coverage statements: its directory or raw/ is, contains, or resolves through a symbolic link outside runs/<runId>/raw." "$dV/results.md" &&
  grep -qxF -- "- Sibling run $sib_c was not consulted for the CloudWatch coverage statements: its import record is unreadable or names another run." "$dV/results.md" &&
  grep -qF -- "and Spark attempt 1 (run $ridY, from its sealed raw/" "$dV/results.md" && ! grep -qF "run $sib_c, from" "$dV/results.md" &&
  [ "$(jq -c '.siblingRunsUsed' "$dV/summary.json")" = "[\"$ridY\"]" ] &&
  ok "CLOSE-7-R1 siblings: a non-run-ID name, no raw/, a symbolic link, and a record naming another run are skipped with their reasons" ||
  { ko "CLOSE-7-R1 sibling skips"; cat "$t/c7.err"; grep -h 'Sibling\|runs/ whose' "$dV/results.md" 2> /dev/null || true; }
# A sibling whose raw/ holds a symbolic link (to a file inside it) is skipped; this run's own raw/ with one refuses.
c7_var; chmod -R u+w "$vY"; ln -s "$vY/import-record.json" "$vY/spark/link.json"
c7_derive "$vroot" "$ridX" &&
  grep -qxF -- "- Sibling run $ridY was not consulted for the CloudWatch coverage statements: its directory or raw/ is, contains, or resolves through a symbolic link outside runs/<runId>/raw." "$vroot/derived/$ridX/results.md" &&
  ok "CLOSE-7-R1 a sibling whose raw/ contains a symbolic link is not used" || { ko "CLOSE-7-R1 sibling with a symbolic link inside raw/"; cat "$t/c7.err"; }
c7_var; ln -s "$vX/import-record.json" "$vX/hadoop/link.json"
rc=0; c7_derive "$vroot" "$ridX" || rc=$?
[ "$rc" = 2 ] && grep -qF 'raw/ is or contains a symbolic link' "$t/c7.err" &&
  ok "CLOSE-7-R1 this run's raw/ with a symbolic link refuses (exit 2)" || { ko "CLOSE-7-R1 own raw/ symbolic link (rc=$rc)"; cat "$t/c7.err"; }

# ---- WO-15-EA-L1: the address limitation line appears only when the read-only scan of raw/ finds a
# private IPv4 address or an internal EC2 host name (gzip step logs included); counts, never values.
ADDR_PREFIX="raw/ holds "
ADDR_TAIL="Experiment A's importer had no address rule, the human accepted them as is (not secrets: private-subnet addresses and internal host names of terminated clusters; no re-import, no history rewrite), and Experiment B's import tooling (experiments/exp-b-hadoop-burst/tools/lib/redactor.py) redacts them, or refuses the import where it cannot."
c7_var
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" && ! grep -qF -- "$ADDR_TAIL" "$dV/results.md" &&
  jq -e '.unredactedAddresses == {privateIpv4: 0, internalEc2HostName: 0, files: 0, byFileGroup: {}} and (.limitations | any(test("importer had no address rule")) | not)' "$dV/summary.json" > /dev/null &&
  ok "L1 a raw/ without addresses: no address limitation line, unredactedAddresses all 0" || { ko "L1 address line absent without addresses"; cat "$t/c7.err"; }
c7_var
L1_IP=10.0.9.9 L1_HOST=ip-10-0-9-9.ec2.internal
mkdir -p "$vX/hadoop/step-logs/s-L1STANDIN0001"
printf 'INFO Connecting to ResourceManager at %s/%s:8032\nINFO node %s:8041 and %s again\nINFO versions 1.8.0.392 v1.2.3.4 3.3.6\n' \
  "$L1_HOST" "$L1_IP" "$L1_HOST" "$L1_IP" | gzip -n > "$vX/hadoop/step-logs/s-L1STANDIN0001/syslog.gz"
printf 'plain %s\n' "$L1_IP" > "$vX/hadoop/step-logs/s-L1STANDIN0001/stdout"
reseal "$vX"
c7_derive "$vroot" "$ridX" && dV="$vroot/derived/$ridX" &&
  grep -qxF -- "- ${ADDR_PREFIX}at least 3 private VPC IPv4 address occurrences (RFC 1918 dotted quads) and at least 2 internal EC2 host name occurrences (*.ec2.internal, *.compute.internal and ip-a-b-c-d host labels) of the terminated cluster, present and unredacted in the committed raw step logs; counted in file contents (by file group: hadoop/step-logs 3 IPv4 and 2 host names in 2 files): $ADDR_TAIL" "$dV/results.md" &&
  jq -e '.unredactedAddresses == {privateIpv4: 3, internalEc2HostName: 2, files: 2, byFileGroup: {"hadoop/step-logs": {privateIpv4: 3, internalEc2HostName: 2, files: 2}}}
    and ([.limitations[] | select(test("importer had no address rule"))] | length == 1)' "$dV/summary.json" > /dev/null &&
  ! grep -rqF -- "$L1_IP" "$vroot/derived" && ! grep -rqF -- "$L1_HOST" "$vroot/derived" && ! grep -qF -- "$L1_IP" "$t/c7.err" &&
  ok "L1 a stand-in raw/ with a private IP and an internal host in a gzip step log and a text log: one limitation line with counts by kind and file group (3 IPv4, 2 hosts, 2 files); no value derived" ||
  { ko "L1 address line present with addresses"; cat "$t/c7.err"; grep -F 'importer had no address rule' "$dV/results.md" 2> /dev/null || true; jq -c '.unredactedAddresses' "$dV/summary.json" 2> /dev/null || true; }

leaked=''; for d in "$runs"/*/raw; do leaked="$leaked$(leak_scan "$d")"; done
[ -z "$leaked" ] && ok "no fake value in any imported raw/ of this test" || ko "no fake value in any imported raw/ (found: $leaked)"

printf 'RESULT pass=%s fail=%s\n' "$pass" "$fail"
[ "$fail" = 0 ]
