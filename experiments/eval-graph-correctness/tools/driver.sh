#!/usr/bin/env bash
# driver.sh - group 2 (graph correctness) driver, run by experiments/_eval/run.sh. Owner: experiment-engineer.
#  1. GraphAudit.java (read-only, local Spark 3.5.6 classpath of the Phase 6 run) on the Phase 6
#     local Spark output run:v1:be631441 and its upstream J09 export run:v1:77cece8b.
#  2. known-graph.py on the Spark suites' JUnit XML of the latest committed eval-reproducibility
#     (group 7) run, whose raw/SHA256SUMS must verify; group 7 therefore runs first.
# No AWS. Spark temporary files go to $EVAL_SCRATCH; outputs only to $EVAL_RESULTS.
set -euo pipefail
: "${EVAL_REPO:?}" "${EVAL_RESULTS:?}" "${EVAL_FAILURES:?}" "${EVAL_SCRATCH:?}" "${SCHOLARCHAIN_LOCAL_RUNS_ROOT:?}"
readonly SEED=20261123
readonly SAMPLE=100
readonly WINDOW=1964-2026
readonly SPARK_RUN=spark-c-20261109T024139Z
readonly SPARK_OUT="$SPARK_RUN/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-be631441f80783ab74dee398fd111ee712cb7e64d7b9762dd81758852a1843ad"
readonly J09="run-v1-77cece8b27f457cc792c5a6e6e3ced897dd791ff66defa1144910bb737fba5af/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=run-v1-77cece8b27f457cc792c5a6e6e3ced897dd791ff66defa1144910bb737fba5af"
readonly G7=eval-reproducibility
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
runs="$SCHOLARCHAIN_LOCAL_RUNS_ROOT"
fail() { printf '%s\t%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$1" "$2" >> "$EVAL_FAILURES"; }
status=0

OPENS=(--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED
  --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED
  --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED
  --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/sun.nio.cs=ALL-UNNAMED
  --add-opens=java.base/sun.security.action=ALL-UNNAMED --add-opens=java.base/sun.util.calendar=ALL-UNNAMED
  -Djdk.reflect.useDirectMethodHandle=false)

echo "== graph audit"
mkdir -p "$EVAL_SCRATCH/spark-local" "$EVAL_SCRATCH/warehouse" "$EVAL_SCRATCH/tmp"
rc=0
(
  cd "$EVAL_SCRATCH" &&
    java -Xmx2g -XX:+UseSerialGC "${OPENS[@]}" -Djava.io.tmpdir="$EVAL_SCRATCH/tmp" \
      -Dspark.local.dir="$EVAL_SCRATCH/spark-local" -Dspark.sql.warehouse.dir="$EVAL_SCRATCH/warehouse" \
      -cp "$(tail -n 1 "$runs/$SPARK_RUN/classpath.txt")" "$here/GraphAudit.java" \
      --spark-output "$runs/$SPARK_OUT" --j09-export "$runs/$J09" --out "$EVAL_RESULTS" \
      --seed "$SEED" --sample "$SAMPLE" --audit-window "$WINDOW"
) || rc=$?
[ "$rc" = 0 ] || { fail GRAPH-AUDIT "GraphAudit.java exited $rc"; status=1; }

echo "== known small graphs (group 7 test reports)"
g7runs="$EVAL_REPO/experiments/$G7/runs"
chosen=''
if [ -d "$g7runs" ]; then
  while IFS= read -r rid; do
    raw="$g7runs/$rid/raw"
    [ -f "$raw/SHA256SUMS" ] || continue
    git -C "$EVAL_REPO" ls-files --error-unmatch -- "experiments/$G7/runs/$rid/raw/SHA256SUMS" > /dev/null 2>&1 || continue
    [ -d "$raw/results/sbt-test-reports/modules/spark" ] || continue
    chosen="$rid"
  done < <(ls -1 "$g7runs" | LC_ALL=C sort)
fi
if [ -z "$chosen" ]; then
  fail KNOWN-GRAPH "no committed $G7 run with Spark test reports; run group 7 first and commit its raw/"
  status=1
else
  raw="$g7runs/$chosen/raw"
  if ! (cd "$raw" && sha256sum -c --quiet SHA256SUMS); then
    fail KNOWN-GRAPH "$G7 run $chosen: raw/SHA256SUMS does not verify"
    status=1
  else
    printf 'run\t%s\nsha256sums\t%s\n' "$chosen" "$(sha256sum "$raw/SHA256SUMS" | cut -c1-64)" > "$EVAL_RESULTS/known-graph-source.tsv"
    rc=0
    python3 "$here/known-graph.py" --reports "$raw/results/sbt-test-reports/modules/spark" --out "$EVAL_RESULTS/known-graph.json" || rc=$?
    [ "$rc" = 0 ] || { fail KNOWN-GRAPH "known-graph.py exited $rc (a suite is missing or did not pass)"; status=1; }
  fi
fi
exit "$status"
