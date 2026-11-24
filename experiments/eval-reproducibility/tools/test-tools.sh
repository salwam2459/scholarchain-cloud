#!/usr/bin/env bash
# test-tools.sh - tests of the group 7 tools (driver.sh, reports.py, compare-hadoop.py, compare-er.py,
# deploy-check.py). Owner: experiment-engineer. Everything runs under mktemp -d: a throwaway
# repository with fake derive scripts, a fake run-local-pipeline.sh, fake deploy records, and stub
# sbt and java on PATH. Nothing real is built, replayed or read; this checkout is never written.
# USAGE: bash experiments/eval-reproducibility/tools/test-tools.sh
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
t="$(mktemp -d)"
trap 'chmod -R u+w "$t" 2>/dev/null || true; rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

A1=exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4
A2=exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde
B1=exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47
B2=exp-b-hadoop-burst.20261123T144255Z.019d29e6c024
HR=run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9

# ------------------------------------------------------------------ fake repository
r="$t/repo"
mkdir -p "$r/infra/runs" "$r/scripts" "$r/docs/agent-runs/phase-15" "$r/releases" "$r/datasets/downloads/a" "$r/datasets/downloads/b"
printf 'datasets/downloads/\ntarget/\n' > "$r/.gitignore"
: > "$r/releases/.gitkeep"
for exp in exp-a-pipeline-baseline exp-b-hadoop-burst; do
  mkdir -p "$r/experiments/$exp/tools"
  cat > "$r/experiments/$exp/tools/derive.py" << 'EOF'
import os, shutil, sys
run_dir = sys.argv[sys.argv.index("--run-dir") + 1]
exp_root = os.path.dirname(os.path.dirname(run_dir))
rid = os.path.basename(run_dir)
dest = os.path.join(exp_root, "derived", rid)
shutil.rmtree(dest, ignore_errors=True)
os.makedirs(dest)
raw = os.path.join(run_dir, "raw")
for n in sorted(os.listdir(raw)):
    data = open(os.path.join(raw, n)).read()
    if os.environ.get("DERIVE_MODE") == "drift":
        data += "drift\n"
    open(os.path.join(dest, n), "w").write(data)
print("derived=%s" % dest)
EOF
done
jobs_tsv="$(printf 'job\tMAP_INPUT_RECORDS\tMAP_OUTPUT_RECORDS\tREDUCE_INPUT_RECORDS\tREDUCE_OUTPUT_RECORDS\tSPILLED_RECORDS\tREDUCE_SHUFFLE_BYTES\nj01-dblp-extract\t15000\t29868\t14946\t0\t29892\t6671393\nj09-graph-candidate-export\t100\t50\t50\t0\t100\t999\n')"
outs_tsv="$(printf 'table\trecords\nworks\t15328\nteams\t14923\n(total)\t30251\n')"
for rid in "$A1" "$A2" "$B1" "$B2"; do
  exp="${rid%%.*}"
  mkdir -p "$r/experiments/$exp/runs/$rid/raw"
  printf '%s\n' "$jobs_tsv" > "$r/experiments/$exp/runs/$rid/raw/hadoop-jobs.tsv"
  printf '%s\n' "$outs_tsv" > "$r/experiments/$exp/runs/$rid/raw/hadoop-outputs.tsv"
  (cd "$r" && python3 "experiments/$exp/tools/derive.py" --run-dir "experiments/$exp/runs/$rid" > /dev/null)
done
cat > "$r/infra/runs/exp-a-hadoop.course.conf" << 'EOF'
PIPELINE_SCOPE=full
SNAPSHOT=dblp-2026-11-05
LOCAL_INPUT_ROOT=datasets/downloads
INPUT_DBLP_XML=a/x.xml
INPUT_ORCID=b/y.jsonl
AWS_PROFILE=env:AWS_PROFILE
EXPECTED_ACCOUNT_ID=env:SCHOLARCHAIN_EXPECTED_ACCOUNT_ID
EOF
cat > "$r/scripts/run-local-pipeline.sh" << 'EOF'
#!/usr/bin/env bash
set -euo pipefail
conf="$2"
grep -q '^AWS_PROFILE=' "$conf" && { echo "EMR key in a local configuration" >&2; exit 2; }
out_root="$(sed -n 's/^LOCAL_OUTPUT_ROOT=//p' "$conf")"
for k in INPUT_DBLP_XML INPUT_ORCID; do f="datasets/downloads/$(sed -n "s/^$k=//p" "$conf")"; [ -f "$f" ] || { echo "missing $f" >&2; exit 2; }; done
o="$out_root/run-v1-tok/output"
mkdir -p "$o/j01-dblp-extract/_reports" "$o/j09-graph-candidate-export/_reports"
n=15000; [ "${HADOOP_MODE:-}" = diff ] && n=14999
printf '{"job":"j01-dblp-extract","runId":"run:v1:tok","counters":{"org.apache.hadoop.mapreduce.TaskCounter":{"MAP_INPUT_RECORDS":%s,"MAP_OUTPUT_RECORDS":29868,"REDUCE_INPUT_RECORDS":14946,"REDUCE_OUTPUT_RECORDS":0,"SPILLED_RECORDS":1,"REDUCE_SHUFFLE_BYTES":2}}}\n' "$n" > "$o/j01-dblp-extract/_reports/counters.json"
printf '{"job":"j09-graph-candidate-export","runId":"run:v1:tok","counters":{"org.apache.hadoop.mapreduce.TaskCounter":{"MAP_INPUT_RECORDS":100,"MAP_OUTPUT_RECORDS":50,"REDUCE_INPUT_RECORDS":50,"REDUCE_OUTPUT_RECORDS":0}}}\n' > "$o/j09-graph-candidate-export/_reports/counters.json"
printf '{"tables":[{"table":"works","records":15328},{"table":"teams","records":14923}]}\n' > "$o/j09-graph-candidate-export/_reports/export-manifest.json"
echo "local pipeline done in $out_root"
EOF
printf 'xml slice\n' > "$r/datasets/downloads/a/x.xml"
printf 'orcid\n' > "$r/datasets/downloads/b/y.jsonl"
ev="$t/evidence"
mkdir -p "$ev/deploy/course/20261123T143603Z-efd9cb6d036f" "$ev/deploy/course/20261117T023727Z-db74100a779d" "$ev/deploy/course/20261123T030849Z-575932ccb16a"
printf 'plan bytes one\n' > "$ev/deploy/course/20261123T143603Z-efd9cb6d036f/plan.tfplan"
p1="$(sha256sum "$ev/deploy/course/20261123T143603Z-efd9cb6d036f/plan.tfplan" | cut -c1-64)"
G1=e243ec634326655eef3d1eb3043776af8d65d9a9
printf '::ok:: [deploy] IDENTITY account=123456789012 region=xx-test-1\n::ok:: [deploy] OUTPUTS cluster=c api_service=none image=x\nDONE status=DEPLOYED environment=course git_sha=%s plan_sha256=%s evidence=%s\n' "$G1" "$p1" "$ev" \
  > "$ev/deploy/course/20261123T143603Z-efd9cb6d036f/run.log"
printf 'plan bytes two\n' > "$ev/deploy/course/20261117T023727Z-db74100a779d/plan.tfplan"
p2="$(sha256sum "$ev/deploy/course/20261117T023727Z-db74100a779d/plan.tfplan" | cut -c1-64)"
printf 'DONE status=FAILED rc=1 environment=course applied=1 plan_sha256=%s\n' "$p2" > "$ev/deploy/course/20261117T023727Z-db74100a779d/run.log"
printf 'plan bytes three\n' > "$ev/deploy/course/20261123T030849Z-575932ccb16a/plan.tfplan"
printf '==> [deploy] REFUSED: no PLAN-APPROVED record for plan_sha256=%s\nDONE status=REFUSED rc=2 environment=course applied=0\n' "$(printf 'c%.0s' $(seq 1 64))" > "$ev/deploy/course/20261123T030849Z-575932ccb16a/run.log"
printf '# gate (TEST FIXTURE)\n\nPLAN-APPROVED environment=course plan_sha256=%s git_sha=%s approver=salwa approved_on=2026-11-23\n' "$p1" "$G1" > "$r/docs/agent-runs/phase-15/human-gate.md"
git -C "$r" init -q
g() { git -C "$r" -c user.name=t -c user.email=t@t.invalid -c commit.gpgsign=false "$@"; }
g add -A && g commit -q -m fake
commit="$(g rev-parse HEAD)"

# stubs: sbt and java
mkdir -p "$t/stub"
cat > "$t/stub/sbt" << 'EOF'
#!/usr/bin/env bash
if [ "$*" = "-batch -error export entityResolution/Runtime/fullClasspath" ]; then echo "/fake/classpath"; exit 0; fi
mkdir -p modules/spark/target/test-reports modules/core/target/test-reports
cat > modules/spark/target/test-reports/TEST-scholarchain.spark.CorenessSpec.xml << XML
<?xml version="1.0" encoding="UTF-8"?>
<testsuite hostname="fake-host" name="scholarchain.spark.CorenessSpec" tests="2" failures="0" errors="0">
<properties><property name="user.name" value="$(id -un)"/><property name="java.class.path" value="$HOME/.cache/x.jar"/></properties>
<testcase classname="scholarchain.spark.CorenessSpec" name="5-clique: coreness 4" time="0.1"/>
<testcase classname="scholarchain.spark.CorenessSpec" name="path: coreness 1 everywhere" time="0.1"/>
</testsuite>
XML
printf '<testsuite name="scholarchain.core.X"><testcase name="a"/></testsuite>\n' > modules/core/target/test-reports/TEST-scholarchain.core.X.xml
echo "sbt check ran in $PWD"
[ "${SBT_MODE:-}" = fail ] && exit 1
exit 0
EOF
cat > "$t/stub/java" << 'EOF'
#!/usr/bin/env bash
out=''; prev=''
for a in "$@"; do [ "$prev" = --output ] && out="$a"; prev="$a"; done
mkdir -p "$out/_reports"
jq --arg m "${JAVA_MODE:-}" '.runId = "run:v1:replay" | if $m == "diff" then .byKind.mention.byOutcome.ACCEPTED = 1 else . end' "$FAKE_ER_REF" > "$out/_reports/summary.json"
EOF
chmod +x "$t/stub/sbt" "$t/stub/java"
runs="$t/runs"
mkdir -p "$runs/er-exp-a-20261121T223026Z/decisions-run/_reports" "$runs/$HR/output"
O="/rec/runs/$HR/output" SN="snapshot=dblp-2026-11-05/run_id=$HR"
invocation() { printf 'codeCommit=x\ncmd=env -u SCHOLARCHAIN_CONFIG_FILE SCHOLARCHAIN_ENVIRONMENT=local SCHOLARCHAIN_AWS_REGION=xx-test-1 java -cp er.jar scholarchain.er.run.ResolveCandidates --candidates %s --works %s --works %s --orcid-profiles %s --output /y --attempt-nonce c5bed3adffec3cb58391773701cf3cda --decided-at 2026-11-21T22:30:27Z --llm-client fake-abstain-all\n' \
  "$O/j06-candidate-join/$SN/candidates" "$O/j01-dblp-extract/$SN/works" "$O/j02-source-normalize/$SN/works" "$O/j02-source-normalize/$SN/$1" > "$runs/er-exp-a-20261121T223026Z/invocation.txt"; }
invocation orcid-profiles
printf '{"runId":"run:v1:recorded","policyVersion":"er-v2","byKind":{"mention":{"total":3,"byOutcome":{"ACCEPTED":2,"REJECTED":1}}}}\n' > "$runs/er-exp-a-20261121T223026Z/decisions-run/_reports/summary.json"
export FAKE_ER_REF="$runs/er-exp-a-20261121T223026Z/decisions-run/_reports/summary.json"

drive() { # drive <name> [VAR=value...]
  local d="$t/res-$1"; shift
  mkdir -p "$d/results" "$d/scratch"
  rc=0
  env "$@" PATH="$t/stub:$PATH" EVAL_REPO="$r" EVAL_RESULTS="$d/results" EVAL_FAILURES="$d/results/driver-failures.tsv" \
    EVAL_SCRATCH="$d/scratch" EVAL_COMMIT="$commit" EVAL_LIB="$src/experiments/_eval/lib" \
    SCHOLARCHAIN_LOCAL_RUNS_ROOT="$runs" SCHOLARCHAIN_EVIDENCE_ROOT="$ev" bash "$here/driver.sh" > "$d/out.txt" 2>&1 || rc=$?
  D="$d/results"
}
step_is() { awk -F'\t' -v s="$1" -v want="$2" '$1==s {found=1; if ($2!=want) bad=1} END {exit !(found && !bad)}' "$D/steps.tsv"; }

drive ok
check "driver: every step passes on a reproducible fake repository (exit 0)" '[ "$rc" = 0 ] && [ "$(tail -n +2 "$D/steps.tsv" | cut -f2 | sort -u)" = pass ] && [ "$(tail -n +2 "$D/steps.tsv" | wc -l)" = 9 ]'
check "CLONE: a fresh clone at the commit with a clean tree" 'step_is CLONE pass && grep -q "fresh clone at $commit" "$D/steps.tsv"'
check "REDERIVE: four runs byte-identical" '[ "$(grep -c identical "$D/rederive.tsv")" = 4 ]'
check "BUILD: test reports copied per module, summary written" '[ -f "$D/sbt-test-reports/modules/spark/TEST-scholarchain.spark.CorenessSpec.xml" ] && jq -e ".passed and .total.tests == 3" "$D/build.json" > /dev/null'
check "BUILD: copied reports hold no properties, host name, user name or home path" \
  '! grep -qE "<properties|hostname=|$(id -un)|$HOME" -r "$D/sbt-test-reports"'
check "BUILD: the sbt log names the clone by token, not by path" 'grep -q "sbt check ran in <scratch>/clone" "$D/sbt-clean-check.log" && ! grep -qF "$t" "$D/sbt-clean-check.log"'
check "ER-REPLAY: equal apart from runId, with the recorded nonce and decidedAt" 'step_is ER-REPLAY pass && jq -e ".result == \"equal apart from runId\" and .masked.runId.replay == \"run:v1:replay\"" "$D/er-replay.json" > /dev/null'
check "HADOOP-REPLAY: the EMR keys are dropped, inputs copied, counts equal; information counters not compared" \
  'step_is HADOOP-REPLAY pass && jq -e ".result == \"equal record counts\" and .countsCompared == 10" "$D/hadoop-replay.json" > /dev/null && grep -qP "^job\tj01-dblp-extract\tSPILLED_RECORDS\t29892\t1\tinformation\t$" "$D/hadoop-replay.tsv"'
check "DEPLOY: 3 records; the DEPLOYED one is from its approved plan; FAILED and REFUSED stay listed" \
  'jq -e ".summary.records == 3 and .summary.deployed == 1 and .summary.deployedFromApprovedPlan == 1 and .summary.byStatus.FAILED == 1 and .summary.byStatus.REFUSED == 1 and .summary.apiServiceValues == [\"none\"] and .summary.releasesAtCommit == [\"releases/.gitkeep\"]" "$D/deploy-check.json" > /dev/null'
check "DEPLOY: no account ID, region or evidence path is copied" '! grep -qE "123456789012|xx-test-1|$ev" "$D/deploy-check.json"'
check "nothing in results holds a local absolute path" '! grep -rqF "$t" "$D"'
check "the repository under test was not changed" '[ -z "$(git -C "$r" status --porcelain)" ]'

drive drift DERIVE_MODE=drift
check "REDERIVE: drifted derived output fails, names the changed files, other steps still pass" \
  '[ "$rc" = 1 ] && step_is "REDERIVE $A1" fail && grep -q "hadoop-jobs.tsv" "$D/rederive.tsv" && step_is BUILD pass && step_is HADOOP-REPLAY pass'
drive sbtfail SBT_MODE=fail
check "BUILD: sbt clean check failing is a failure, recorded with its exit code" '[ "$rc" = 1 ] && step_is BUILD fail && grep -qP "\tBUILD\t.*exit 1" "$D/driver-failures.tsv" && jq -e ".sbtCleanCheckExit == 1" "$D/build.json" > /dev/null'
drive erdiff JAVA_MODE=diff
check "ER-REPLAY: a different summary fails and lists the path" '[ "$rc" = 1 ] && step_is ER-REPLAY fail && jq -e "any(.differences[]; .path == \"$.byKind.mention.byOutcome.ACCEPTED\")" "$D/er-replay.json" > /dev/null'
invocation orcid-profile-other
drive erinputs
check "ER-REPLAY: inputs that differ from the recorded invocation are refused before ResolveCandidates runs" \
  '[ "$rc" = 1 ] && step_is ER-REPLAY fail && grep -q "replay inputs differ from the recorded invocation" "$D/steps.tsv" && [ ! -e "$D/er-replay.json" ]'
invocation orcid-profiles
drive hdiff HADOOP_MODE=diff
check "HADOOP-REPLAY: a record count that differs fails and is listed" '[ "$rc" = 1 ] && step_is HADOOP-REPLAY fail && jq -e "any(.differences[]; test(\"j01-dblp-extract MAP_INPUT_RECORDS: A1 15000, replay 14999\"))" "$D/hadoop-replay.json" > /dev/null'

# ------------------------------------------------------------------ deploy-check.py rules
DC="$here/deploy-check.py"
dc() { rc=0; python3 "$DC" --deploy-root "$ev/deploy/course" --repo "$r" --commit "$1" --out "$t/$2.json" > /dev/null 2>&1 || rc=$?; }
printf 'tampered plan\n' > "$ev/deploy/course/20261123T143603Z-efd9cb6d036f/plan.tfplan"
dc "$commit" dc1
check "deploy-check: a plan file that no longer hashes to the logged plan_sha256 is not from an approved plan" \
  '[ "$rc" = 1 ] && jq -e ".summary.tfplanMismatches == 1 and .summary.deployedFromApprovedPlan == 0" "$t/dc1.json" > /dev/null'
printf 'plan bytes one\n' > "$ev/deploy/course/20261123T143603Z-efd9cb6d036f/plan.tfplan"
printf -- '- PLAN-REVOKED plan_sha256=%s (test)\n' "$p1" >> "$r/docs/agent-runs/phase-15/human-gate.md"; g commit -qam revoke
dc "$(g rev-parse HEAD)" dc2
check "deploy-check: a revoked approval does not count" '[ "$rc" = 1 ] && jq -e "any(.records[]; .revoked) and .summary.deployedFromApprovedPlan == 0" "$t/dc2.json" > /dev/null'
printf '# gate\n\nPLAN-APPROVED environment=course plan_sha256=%s git_sha=%s approver=salwa approved_on=2026-11-23\n' "$p1" "$(printf 'd%.0s' $(seq 1 40))" > "$r/docs/agent-runs/phase-15/human-gate.md"; g commit -qam "other git sha"
dc "$(g rev-parse HEAD)" dc3
check "deploy-check: an approval for another git_sha does not count" '[ "$rc" = 1 ] && jq -e "any(.records[]; .status == \"DEPLOYED\" and (.approvedGitShaMatches | not))" "$t/dc3.json" > /dev/null'
printf '# gate\n\n- REJECTED: PLAN-APPROVED environment=course plan_sha256=%s git_sha=%s approver=salwa approved_on=2026-11-23\n' "$p1" "$G1" > "$r/docs/agent-runs/phase-15/human-gate.md"; g commit -qam quoted
dc "$(g rev-parse HEAD)" dc4
check "deploy-check: a quoted or decorated approval line is not a record" '[ "$rc" = 1 ] && jq -e "any(.records[]; .status == \"DEPLOYED\" and .gate == null)" "$t/dc4.json" > /dev/null'
dc "$commit" dc5
check "deploy-check: the gate is read at the given commit, not the working tree" '[ "$rc" = 0 ] && jq -e ".summary.deployedFromApprovedPlan == 1" "$t/dc5.json" > /dev/null'

# ------------------------------------------------------------------ compare tools: refusals
rc=0; python3 "$here/compare-er.py" --replay "$t/none.json" --reference "$FAKE_ER_REF" --out "$t/ce.json" > /dev/null 2>&1 || rc=$?
check "compare-er: an unreadable replay summary is an error" '[ "$rc" = 1 ] && [ ! -e "$t/ce.json" ]'
mkdir -p "$t/empty-out"
rc=0; python3 "$here/compare-hadoop.py" --local-output "$t/empty-out" --a-derived "$r/experiments/exp-a-pipeline-baseline/derived/$A1" --out-json "$t/ch.json" --out-tsv "$t/ch.tsv" > /dev/null 2>&1 || rc=$?
check "compare-hadoop: a replay without reports lists every missing job and the missing manifest" \
  '[ "$rc" = 1 ] && jq -e "(.differences | map(select(test(\"no counters report\"))) | length) == 2 and any(.differences[]; test(\"no J09 export manifest\"))" "$t/ch.json" > /dev/null'
rc=0; python3 "$here/reports.py" summary --reports "$t/empty-out" --sbt-exit 0 --out "$t/rs.json" > /dev/null 2>&1 || rc=$?
check "reports: no report at all is a failure" '[ "$rc" = 1 ]'

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
