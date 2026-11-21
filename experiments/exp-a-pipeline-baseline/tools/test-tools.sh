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
EXPORT_RUN=run-v1-77cece8b27f457cc792c5a6e6e3ced897dd791ff66defa1144910bb737fba5af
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
}
{ printf 'SYNTHETIC=hadoop\n'; common_conf curated; } > "$r/infra/runs/exp-a-hadoop.course.conf"
{
  printf 'SYNTHETIC=spark\n'
  printf 'SPARK_LOCAL_HADOOP_EXPORT=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/%s/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=%s\n' "$EXPORT_RUN" "$EXPORT_RUN"
  printf 'SPARK_LOCAL_ER_DECISIONS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/er-repair-20261108T212608Z/decisions-run\n'
  printf 'SPARK_PATH_BENCHMARKS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/spark-c-20261109T024139Z/benchmarks.jsonl\n'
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
mk_attempt() {
  local arm="$1" d="$2" st="$3" exp_run="${4:-$EXPORT_RUN}" schema=scholarchain-emr-smoke-run-v1 sub=curated
  [ "$arm" = hadoop ] || { schema=scholarchain-emr-spark-run-v1; sub=graph; }
  local out_uri="s3://$B_CUR/scholarchain/dev/$sub" raw_uri="s3://$B_RAW/scholarchain/dev/raw" art_uri="s3://$B_ART/jobs"
  mkdir -p "$d/steps" "$d/reports" "$d/step-logs/s-${arm}1"
  cp "$r/infra/runs/exp-a-$arm.course.conf" "$d/run-config.conf"
  {
    printf 'ARTIFACTS_S3_URI=%s\nEMR_CLUSTER_ID=j-SYNTHETIC0001\nEVIDENCE_ROOT=%s\nEXPECTED_ACCOUNT_ID=%s\n' "$art_uri" "$EV_ROOT" "$FAKE_ACCT"
    printf 'OUTPUT_S3_URI=%s\nRAW_S3_URI=%s\n' "$out_uri" "$raw_uri"
    if [ "$arm" = spark ]; then
      printf 'SPARK_LOCAL_ER_DECISIONS=%s/er-repair-20261108T212608Z/decisions-run\n' "$RUNS_ROOT"
      printf 'SPARK_LOCAL_HADOOP_EXPORT=%s/%s/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=%s\n' "$RUNS_ROOT" "$exp_run" "$exp_run"
      printf 'SPARK_PATH_BENCHMARKS=%s/spark-c-20261109T024139Z/benchmarks.jsonl\n' "$RUNS_ROOT"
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
    printf 'EMR_CLUSTER_ID=argument=j-SYNTHETIC0001\nevidenceRootUsed=%s\nresolvedSha256=%s\n' "$EV_ROOT" "$rsha"
  } > "$d/run-config.env.txt"
  printf '[{"Name":"%s main","Args":["spark-submit","%s/scholarchain-%s.jar","--input","%s/dblp-xml/sha256=%s/dblp.xml","--output","%s"]}]\n' \
    "$arm" "$art_uri" "$arm" "$raw_uri" "$SHA10K" "$out_uri" > "$d/steps.json"
  printf '{"Step":{"Id":"s-%s1","Name":"%s main","Config":{"Jar":"command-runner.jar","Args":["%s/scholarchain-%s.jar","%s"]},"Status":{"State":"%s","Timeline":{"StartDateTime":"2026-11-20T10:00:00.000000+00:00","EndDateTime":"2026-11-20T10:20:30.500000+00:00"}}}}\n' \
    "$arm" "$arm" "$art_uri" "$arm" "$out_uri" "$st" > "$d/steps/s-${arm}1.json"
  # A gzip step log naming a bucket outside the resolved list, an IAM ARN with the account, home
  # paths in three slash forms, and the profile name.
  printf 'INFO log uri s3://%s/logs/j-SYNTHETIC0001/steps/s-%s1/\nINFO role arn:aws:iam::%s:role/fake-emr-role\nINFO --profile %s\nINFO cwd %s/fake-work /home/%s/x C:\\\\Users\\\\%s\\\\AppData\\\\fake\n' \
    "$B_LOG" "$arm" "$FAKE_ACCT" "$FAKE_PROFILE" "$FAKE_HOME" "$FAKE_USER" "$FAKE_USER" | gzip -n > "$d/step-logs/s-${arm}1/controller.gz"
  cat > "$d/run-summary.txt" <<EOF
schema=$schema
runId=run:v1:synthetic
gitSha=$base
configFileSha256=$(sha_of "$d/run-config.conf")
resolvedConfigSha256=${5:-$rsha}
evidenceRoot=$EV_ROOT
region=test-region
account=$FAKE_ACCT
clusterId=j-SYNTHETIC0001
instances=3
pipelineStepState=$st
timedOut=0
interrupted=0
costEstimateUsd=1.08
outputRoot=$out_uri
EOF
  if [ "$arm" = spark ]; then
    cp "$t/job.conf" "$d/job-config.conf"
    printf 'jobConfigSha256=%s\nhadoopExportTree=%s\nerDecisionsTree=%s\npathBenchmarksTree=%s\nrunDir=%s/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-%s\n' \
      "$(sha_of "$t/job.conf")" "$T64a" "$T64a" "$T64a" "$out_uri" "$T64a" >> "$d/run-summary.txt"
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
  grep -qx 'SPARK_LOCAL_ER_DECISIONS=<redacted:local-runs-root>/er-repair-20261108T212608Z/decisions-run' "$raw/spark/run-config.resolved.txt" &&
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
set +e; bash "$src/experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh" --phase 15 --no-approval-check --note x > /dev/null 2>&1; rc=$?; set -e
[ "$rc" = 2 ] && ok "approval bypass refused on the real checkout" || ko "approval bypass refused on the real checkout (got $rc)"
[ ! -e "$src/experiments/exp-a-pipeline-baseline/runs" ] && [ ! -e "$src/experiments/exp-a-pipeline-baseline/refused" ] && ok "real checkout untouched" || ko "real checkout untouched"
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
# ---- case 7 (WO-15-EA-M): resolved-values digest, pins, Spark pairing, CloudWatch by JobFlowId
rec1="$raw/import-record.json"
jq -e '[.checks[] | select(.passed == true) | .name] as $p | ["hadoop.resolved-sha256", "spark.resolved-sha256", "hadoop.resolved-cluster",
  "spark.resolved-cluster", "hadoop.config-pinned", "spark.config-pinned", "spark.job-config-pinned", "spark.input-pairing", "spark.input-trees",
  "spark.run-directory"]
  | all(. as $n | $p | index($n))' "$rec1" > /dev/null && ok "resolved, pin, pairing, tree, and run-directory checks pass on good evidence" || { ko "resolved, pin, pairing, tree, and run-directory checks pass on good evidence"; jq -c '.checks' "$rec1" 2>/dev/null || true; }
[ "$(jq -r '.spark.hadoopExportTree' "$t/d1/summary.json")" = "$T64a" ] && [ -n "$(jq -r '.hadoop.resolvedConfigSha256 // empty' "$t/d1/summary.json")" ] &&
  ok "derived summary records the resolved digest and Spark input trees" || ko "derived summary records the resolved digest and Spark input trees"
mk_attempt hadoop "$t/ev/h3/attempt-20261120T120000Z" COMPLETED "" "$T64a"
mk_attempt spark "$t/ev/s3/attempt-20261120T121000Z" COMPLETED run-v1-7db6dae6synthetic
out4="$(import --hadoop-attempt "$t/ev/h3/attempt-20261120T120000Z" --spark-attempt "$t/ev/s3/attempt-20261120T121000Z" 2>&1)" || true
rec4="$runs/$(sed -n 's/^run_id=//p' <<< "$out4")/raw/import-record.json"
grep -q 'outcome=partial' <<< "$out4" && ok "wrong resolved digest or Spark pairing -> outcome partial" || { ko "wrong resolved digest or Spark pairing -> outcome partial"; printf '%s\n' "$out4"; }
jq -e '[.checks[] | select(.passed == false) | .name] | (index("hadoop.resolved-sha256") != null) and (index("spark.input-pairing") != null)' "$rec4" > /dev/null &&
  ok "resolved-digest mismatch and wrong Spark export are failed checks" || { ko "resolved-digest mismatch and wrong Spark export are failed checks"; jq -c '.checks' "$rec4" 2>/dev/null || true; }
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

leaked=''; for d in "$runs"/*/raw; do leaked="$leaked$(leak_scan "$d")"; done
[ -z "$leaked" ] && ok "no fake value in any imported raw/ of this test" || ko "no fake value in any imported raw/ (found: $leaked)"

printf 'RESULT pass=%s fail=%s\n' "$pass" "$fail"
[ "$fail" = 0 ]
