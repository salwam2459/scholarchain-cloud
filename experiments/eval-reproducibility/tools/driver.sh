#!/usr/bin/env bash
# driver.sh - group 7 (reproducibility) driver, run by experiments/_eval/run.sh. Owner: experiment-engineer.
# Every check runs in a fresh clone under $EVAL_SCRATCH, never in this checkout; each step records
# its result in results/steps.tsv and a failed step does not stop the others.
#   CLONE       git clone --no-local of the repository, detached checkout of code.commitSha, clean tree
#   REDERIVE    each committed Experiment A and B run re-derived in the clone with its derive.py; the
#               derived/<runId>/ tree must be byte-identical to the commit (git status shows no change)
#   DEPLOY      deploy-check.py on the existing deploy records (no new deployment)
#   BUILD       sbt -batch clean check in the clone; the JUnit reports are copied (sanitized) and summarized
#   ER-REPLAY   ResolveCandidates from the clone with the recorded invocation of er-exp-a-20261121T223026Z
#               on its pinned inputs; summary.json compared with the recorded one
#   HADOOP-REPLAY scripts/run-local-pipeline.sh (the clone's copy) on Experiment A's pinned inputs;
#               record counts compared with A1's hadoop-jobs.tsv and hadoop-outputs.tsv. Running this
#               script needs the docs/agents.md executor row for experiment-engineer (decision D3).
# No Spark replay (decision D4). No AWS: the runner disables it. Outputs only to $EVAL_RESULTS.
set -uo pipefail
: "${EVAL_REPO:?}" "${EVAL_RESULTS:?}" "${EVAL_FAILURES:?}" "${EVAL_SCRATCH:?}" "${EVAL_COMMIT:?}" "${EVAL_LIB:?}"
: "${SCHOLARCHAIN_LOCAL_RUNS_ROOT:?}" "${SCHOLARCHAIN_EVIDENCE_ROOT:?}"
readonly A1=exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4
readonly DERIVE_RUNS=(
  "exp-a-pipeline-baseline $A1"
  "exp-a-pipeline-baseline exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde"
  "exp-b-hadoop-burst exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47"
  "exp-b-hadoop-burst exp-b-hadoop-burst.20261123T144255Z.019d29e6c024"
)
readonly ER_RUN=er-exp-a-20261121T223026Z
readonly HADOOP_RUN=run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9
readonly HADOOP_CONF=infra/runs/exp-a-hadoop.course.conf
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
R="$EVAL_RESULTS"
S="$EVAL_SCRATCH"
runs="$SCHOLARCHAIN_LOCAL_RUNS_ROOT"
clone="$S/clone"
status=0
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
printf 'step\tresult\tdetail\n' > "$R/steps.tsv"
result() { printf '%s\t%s\t%s\n' "$1" "$2" "$3" >> "$R/steps.tsv"; if [ "$2" != pass ]; then printf '%s\t%s\t%s\n' "$(now)" "$1" "$3" >> "$EVAL_FAILURES"; status=1; fi; }
clean_out() { python3 "$EVAL_LIB/sanitize.py" filter "scratch=$S" "repo=$EVAL_REPO" "repo-parent=${EVAL_REPO%/*}" "home=$HOME" \
  "runs-root=$runs" "evidence-root=$SCHOLARCHAIN_EVIDENCE_ROOT"; }
SUBS=("scratch=$S" "repo=$EVAL_REPO" "repo-parent=${EVAL_REPO%/*}" "home=$HOME" "runs-root=$runs" "evidence-root=$SCHOLARCHAIN_EVIDENCE_ROOT" "user=$(id -un)")

# ------------------------------------------------------------------ CLONE
echo "== CLONE"
if git clone --no-local --quiet "$EVAL_REPO" "$clone" 2>&1 | clean_out && git -C "$clone" checkout --quiet --detach "$EVAL_COMMIT"; then
  got="$(git -C "$clone" rev-parse HEAD)"
  dirty="$(git -C "$clone" status --porcelain | head -n 5)"
  if [ "$got" = "$EVAL_COMMIT" ] && [ -z "$dirty" ]; then result CLONE pass "fresh clone at $got, tree clean"
  else result CLONE fail "clone HEAD $got, expected $EVAL_COMMIT; dirty: $(printf '%s' "$dirty" | tr '\n' ' ')"; fi
else
  result CLONE fail "git clone --no-local or checkout of $EVAL_COMMIT failed"
  printf 'DONE status=%s\n' "$status"
  exit 1
fi

# ------------------------------------------------------------------ REDERIVE
echo "== REDERIVE"
printf 'experiment\trunId\tderiveExit\tfilesAtCommit\tchanged\tresult\n' > "$R/rederive.tsv"
for pair in "${DERIVE_RUNS[@]}"; do
  read -r exp rid <<< "$pair"
  (cd "$clone" && python3 -I "experiments/$exp/tools/derive.py" --run-dir "experiments/$exp/runs/$rid") 2>&1 | clean_out >> "$R/rederive.log"
  rc="${PIPESTATUS[0]}"
  n="$(git -C "$clone" ls-files -- "experiments/$exp/derived/$rid" | wc -l)"
  changed="$(git -C "$clone" status --porcelain --untracked-files=all -- "experiments/$exp/derived/$rid" | sed 's/^...//' | tr '\n' ' ')"
  if [ "$rc" = 0 ] && [ -z "$changed" ] && [ "$n" -gt 0 ]; then r=identical; else r=DIFFERENT; fi
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$exp" "$rid" "$rc" "$n" "${changed:-none}" "$r" >> "$R/rederive.tsv"
  [ "$r" = identical ] && result "REDERIVE $rid" pass "$n derived files byte-identical" ||
    result "REDERIVE $rid" fail "derive exit $rc; changed: ${changed:-none}; files at commit $n"
done

# ------------------------------------------------------------------ DEPLOY (existing records only)
echo "== DEPLOY"
python3 "$here/deploy-check.py" --deploy-root "$SCHOLARCHAIN_EVIDENCE_ROOT/deploy/course" --repo "$EVAL_REPO" \
  --commit "$EVAL_COMMIT" --out "$R/deploy-check.json" 2>&1 | clean_out
[ "${PIPESTATUS[0]}" = 0 ] && result DEPLOY pass "every DEPLOYED record is from an approved plan (deploy-check.json)" ||
  result DEPLOY fail "deploy-check.py: not every deployment verifies (deploy-check.json)"

# ------------------------------------------------------------------ BUILD: sbt clean check
echo "== BUILD"
(cd "$clone" && sbt -batch clean check) 2>&1 | clean_out > "$R/sbt-clean-check.log"
build_rc="${PIPESTATUS[0]}"
python3 "$here/reports.py" copy --clone "$clone" --to "$R/sbt-test-reports" --replace "${SUBS[@]}" | clean_out
python3 "$here/reports.py" summary --reports "$R/sbt-test-reports" --sbt-exit "$build_rc" --out "$R/build.json" | clean_out
[ "$build_rc" = 0 ] && [ -f "$R/build.json" ] && result BUILD pass "sbt -batch clean check exit 0 in the fresh clone" ||
  result BUILD fail "sbt -batch clean check exit $build_rc in the fresh clone (sbt-clean-check.log)"

# ------------------------------------------------------------------ ER-REPLAY
echo "== ER-REPLAY"
inv="$runs/$ER_RUN/invocation.txt"
cmd="$(grep -m1 '^cmd=' "$inv" 2> /dev/null || true)"
arg() { printf '%s\n' "$cmd" | tr ' ' '\n' | grep -A1 -x -- "$1" | tail -n 1; }
envv() { printf '%s\n' "$cmd" | tr ' ' '\n' | sed -n "s/^$1=//p" | head -n 1; }
nonce="$(arg --attempt-nonce)" decided="$(arg --decided-at)" llm="$(arg --llm-client)"
er_env="$(envv SCHOLARCHAIN_ENVIRONMENT)" er_region="$(envv SCHOLARCHAIN_AWS_REGION)"
H="$runs/$HADOOP_RUN/output"
snap="snapshot=dblp-2026-11-05/run_id=$HADOOP_RUN"
er_inputs=("--candidates" "j06-candidate-join/$snap/candidates" "--works" "j01-dblp-extract/$snap/works"
  "--works" "j02-source-normalize/$snap/works" "--orcid-profiles" "j02-source-normalize/$snap/orcid-profiles")
# The replay's input paths must be the recorded ones (same relative path under the Hadoop run output).
recorded_inputs="$(printf '%s\n' "$cmd" | tr ' ' '\n' | grep -A1 -xE -- '--candidates|--works|--orcid-profiles' | grep -v -- '^--$' |
  paste - - | sed -E 's#\t.*/output/#\t#' | tr '\t' ' ')"
replay_inputs="$(for ((i = 0; i < ${#er_inputs[@]}; i += 2)); do printf '%s %s\n' "${er_inputs[i]}" "${er_inputs[i + 1]}"; done)"
if [ -z "$nonce" ] || [ -z "$decided" ] || [ -z "$llm" ]; then
  result ER-REPLAY fail "the recorded invocation of $ER_RUN could not be read"
elif [ "$recorded_inputs" != "$replay_inputs" ]; then
  result ER-REPLAY fail "the replay inputs differ from the recorded invocation of $ER_RUN: recorded [$(printf '%s' "$recorded_inputs" | tr '\n' ';')]"
else
  cp_line="$(cd "$clone" && sbt -batch -error "export entityResolution/Runtime/fullClasspath" 2> /dev/null | tail -n 1 | tr -d '\r')"
  mkdir -p "$S/er-replay"
  (cd "$S/er-replay" && env -u SCHOLARCHAIN_CONFIG_FILE SCHOLARCHAIN_ENVIRONMENT="$er_env" SCHOLARCHAIN_AWS_REGION="$er_region" \
    java -cp "$cp_line" scholarchain.er.run.ResolveCandidates \
      "${er_inputs[0]}" "$H/${er_inputs[1]}" "${er_inputs[2]}" "$H/${er_inputs[3]}" \
      "${er_inputs[4]}" "$H/${er_inputs[5]}" "${er_inputs[6]}" "$H/${er_inputs[7]}" \
      --output "$S/er-replay/decisions-run" --attempt-nonce "$nonce" --decided-at "$decided" --llm-client "$llm") 2>&1 |
    clean_out > "$R/er-replay.log"
  er_rc="${PIPESTATUS[0]}"
  if [ "$er_rc" != 0 ]; then
    result ER-REPLAY fail "ResolveCandidates exited $er_rc (er-replay.log)"
  else
    python3 "$here/compare-er.py" --replay "$S/er-replay/decisions-run/_reports/summary.json" \
      --reference "$runs/$ER_RUN/decisions-run/_reports/summary.json" --out "$R/er-replay.json" | clean_out
    [ "${PIPESTATUS[0]}" = 0 ] && result ER-REPLAY pass "summary.json equal to $ER_RUN apart from runId" ||
      result ER-REPLAY fail "summary.json differs from $ER_RUN (er-replay.json)"
  fi
fi

# ------------------------------------------------------------------ HADOOP-REPLAY
echo "== HADOOP-REPLAY"
conf="$S/hadoop-replay.conf"
keys='PIPELINE_SCOPE|SAMPLE_LABEL|MAX_INPUT_BYTES|HADOOP_JAR|HADOOP_CONF_XML|SNAPSHOT|SNAPSHOT_OPENALEX|SNAPSHOT_CROSSREF|SNAPSHOT_ORCID|LOCAL_INPUT_ROOT|INPUT_[A-Z_]+'
{
  printf '# Generated by experiments/eval-reproducibility/tools/driver.sh from %s at %s (shared keys only)\n' "$HADOOP_CONF" "$EVAL_COMMIT"
  grep -E "^($keys)=" "$clone/$HADOOP_CONF"
  printf 'LOCAL_OUTPUT_ROOT=%s\nLOCAL_JAVA_XMX=4g\nLOCAL_TIMEOUT_MINUTES=150\nLOCAL_SBT_TIMEOUT_MINUTES=30\n' "$S/hadoop-out"
} > "$conf"
# A's pinned inputs (verified by the runner against expected-inputs.tsv) are copied into the clone's
# ignored datasets/downloads/, at the relative paths the configuration names.
copy_rc=0
mkdir -p "$clone/datasets/downloads"
while IFS= read -r rel; do
  [ -n "$rel" ] || continue
  mkdir -p "$clone/datasets/downloads/$(dirname "$rel")" && cp -- "$EVAL_REPO/datasets/downloads/$rel" "$clone/datasets/downloads/$rel" || copy_rc=1
done < <(grep -E '^INPUT_[A-Z_]+=' "$conf" | cut -d= -f2- | tr ',' '\n')
if [ "$copy_rc" != 0 ]; then
  result HADOOP-REPLAY fail "an input named by $HADOOP_CONF is missing under datasets/downloads"
else
  (cd "$clone" && bash scripts/run-local-pipeline.sh --config "$conf") 2>&1 | clean_out > "$R/hadoop-replay.log"
  h_rc="${PIPESTATUS[0]}"
  out_dir="$(find "$S/hadoop-out" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | LC_ALL=C sort | head -n 1)"
  if [ "$h_rc" != 0 ] || [ -z "$out_dir" ]; then
    result HADOOP-REPLAY fail "run-local-pipeline.sh exited $h_rc (hadoop-replay.log)"
  else
    python3 "$here/compare-hadoop.py" --local-output "$out_dir/output" \
      --a-derived "$EVAL_REPO/experiments/exp-a-pipeline-baseline/derived/$A1" \
      --out-json "$R/hadoop-replay.json" --out-tsv "$R/hadoop-replay.tsv" | clean_out
    [ "${PIPESTATUS[0]}" = 0 ] && result HADOOP-REPLAY pass "record counts equal to A1 for every job and export table" ||
      result HADOOP-REPLAY fail "record counts differ from A1 (hadoop-replay.json)"
  fi
fi
printf 'DONE status=%s\n' "$status"
exit "$status"
