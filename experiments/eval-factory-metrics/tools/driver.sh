#!/usr/bin/env bash
# driver.sh - group 6 (agentic software factory) driver, run by experiments/_eval/run.sh.
# Owner: experiment-engineer. Counts from docs/agent-runs/ at code.commitSha ($EVAL_COMMIT) with
# the committed rules in experiments/eval-factory-metrics/counting-rules.json. No AWS, no model.
set -euo pipefail
: "${EVAL_REPO:?}" "${EVAL_RESULTS:?}" "${EVAL_FAILURES:?}" "${EVAL_COMMIT:?}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
rc=0
# Excerpts mask the roots that the runner's local-path scan looks for, with the runner's tokens
# (run.sh: scratch is the parent of EVAL_SCRATCH; empty values are ignored).
python3 "$here/count.py" --repo "$EVAL_REPO" --commit "$EVAL_COMMIT" --rules "$here/../counting-rules.json" \
  --out-json "$EVAL_RESULTS/factory-metrics.json" --out-items "$EVAL_RESULTS/factory-items.tsv" \
  --mask "scratch=${EVAL_SCRATCH:+${EVAL_SCRATCH%/*}}" --mask "repo=$EVAL_REPO" --mask "repo-parent=${EVAL_REPO%/*}" \
  --mask "home=${HOME:-}" --mask "runs-root=${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}" \
  --mask "evidence-root=${SCHOLARCHAIN_EVIDENCE_ROOT:-}" || rc=$?
[ "$rc" = 0 ] || printf '%s\tCOUNT\tcount.py exited %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$rc" >> "$EVAL_FAILURES"
exit "$rc"
