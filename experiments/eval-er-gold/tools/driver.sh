#!/usr/bin/env bash
# driver.sh - group 1 (entity resolution) driver, run by experiments/_eval/run.sh. Owner: experiment-engineer.
# Evaluates the Phase 5 gold labels against er-v1 (decisions er-a3-20261107T224327Z, adjudication
# er-repair-20261108T212608Z) and er-v2 (er-exp-a-20261121T223026Z), writes the metrics, the per-pair
# tables, the outcome changes from er-v1 to er-v2, and the reproduction check against the Phase 5
# reference metrics. The er-v1 reference must be reproduced exactly, or the run fails (its outputs
# are still written). No AWS, no model call. Writes only $EVAL_RESULTS.
set -euo pipefail
: "${EVAL_REPO:?}" "${EVAL_RESULTS:?}" "${EVAL_FAILURES:?}" "${SCHOLARCHAIN_LOCAL_RUNS_ROOT:?}"
readonly SEED=20261123
readonly RESAMPLES=2000
readonly LABELS=docs/agent-runs/phase-05/gold/gold-review-labels.csv
readonly SYSTEM=docs/agent-runs/phase-05/gold-system/gold-review-system-decisions.csv
readonly REFERENCE=docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json
readonly V1_DECISIONS=er-a3-20261107T224327Z/decisions-run
readonly V1_ADJUDICATION=er-repair-20261108T212608Z/decisions-run
readonly V2_DECISIONS=er-exp-a-20261121T223026Z/decisions-run
readonly OPTIMISTIC='Optimistic: the er-v2 given-name guard was derived from these same gold labels (docs/agent-runs/phase-05/human-gate.md:35; accepted with this known limitation in docs/agent-runs/phase-11/human-gate.md:23), so they are not an independent test set for er-v2. er-v1 predates the labels.'
tool="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/evaluate.py"
runs="$SCHOLARCHAIN_LOCAL_RUNS_ROOT"
out="$EVAL_RESULTS"
fail() { printf '%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" "$2" >> "$EVAL_FAILURES"; }
cd "$EVAL_REPO"
status=0

echo "== er-v1"
rc=0
python3 "$tool" metrics --labels "$LABELS" --system-decisions "$SYSTEM" \
  --decisions-run "$runs/$V1_DECISIONS" --adjudication-run "$runs/$V1_ADJUDICATION" --policy-label er-v1 \
  --out-json "$out/er-v1-metrics.json" --out-pairs "$out/er-v1-pairs.tsv" \
  --reference "$REFERENCE" --out-reference-check "$out/er-v1-reference-check.json" \
  --seed "$SEED" --bootstrap "$RESAMPLES" --note 'er-v1 decisions and adjudication are the Phase 5 runs the gold sample was drawn from.' || rc=$?
case "$rc" in
  0) ;;
  3) fail REFERENCE "er-v1 does not reproduce $REFERENCE exactly (see er-v1-reference-check.json)"; status=1 ;;
  *) fail ER-V1 "evaluate.py metrics for er-v1 exited $rc"; status=1 ;;
esac

echo "== er-v2"
rc=0
python3 "$tool" metrics --labels "$LABELS" --system-decisions "$SYSTEM" \
  --decisions-run "$runs/$V2_DECISIONS" --adjudication-run "$runs/$V2_DECISIONS" --policy-label er-v2 \
  --out-json "$out/er-v2-metrics.json" --out-pairs "$out/er-v2-pairs.tsv" \
  --seed "$SEED" --bootstrap "$RESAMPLES" --note "$OPTIMISTIC" || rc=$?
[ "$rc" = 0 ] || { fail ER-V2 "evaluate.py metrics for er-v2 exited $rc"; status=1; }

echo "== outcome changes er-v1 -> er-v2"
if [ -f "$out/er-v1-pairs.tsv" ] && [ -f "$out/er-v2-pairs.tsv" ]; then
  python3 "$tool" compare --a "$out/er-v1-pairs.tsv" --b "$out/er-v2-pairs.tsv" --out "$out/gold-changes-er-v1-to-er-v2.tsv" ||
    { fail COMPARE "evaluate.py compare exited non-zero"; status=1; }
fi
exit "$status"
