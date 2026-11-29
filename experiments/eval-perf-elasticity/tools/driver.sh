#!/usr/bin/env bash
# driver.sh - group 5 (performance and elasticity) driver, run by experiments/_eval/run.sh.
# Owner: experiment-engineer. Reads the committed A and B derived tables (each run's raw/SHA256SUMS
# is checked), including the Spark attempts three (A3, failed) and four (A4, completed), and verifies
# the five evidence archives by digest only. No AWS. Writes only $EVAL_RESULTS.
set -euo pipefail
: "${EVAL_REPO:?}" "${EVAL_RESULTS:?}" "${EVAL_FAILURES:?}" "${SCHOLARCHAIN_EVIDENCE_ROOT:?}"
tool="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/collect.py"
arch="$SCHOLARCHAIN_EVIDENCE_ROOT/archive/course"
rc=0
python3 "$tool" --repo "$EVAL_REPO" \
  --run A1=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4 \
  --run A2=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde \
  --run A3=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7 \
  --run A4=exp-a-pipeline-baseline/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee \
  --run B1=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47 \
  --run B2=exp-b-hadoop-burst/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024 \
  --archive exp-a-close="$arch/20261122T175956Z-exp-a-close-p15.tar.gz" \
  --archive exp-a-a3="$arch/20261128T225300Z-exp-a-a3-p15.tar.gz" \
  --archive exp-a-a4="$arch/20261128T225308Z-exp-a-a4-p15.tar.gz" \
  --archive exp-b-a1="$arch/20261123T045420Z-exp-b-a1-p15.tar.gz" \
  --archive exp-b-a2="$arch/20261123T183629Z-exp-b-a2-p15.tar.gz" \
  --out-json "$EVAL_RESULTS/perf-elasticity.json" --out-tsv "$EVAL_RESULTS/perf-elasticity.tsv" || rc=$?
if [ "$rc" != 0 ]; then
  printf '%s\tCOLLECT\tcollect.py exited %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$rc" >> "$EVAL_FAILURES"
fi
exit "$rc"
