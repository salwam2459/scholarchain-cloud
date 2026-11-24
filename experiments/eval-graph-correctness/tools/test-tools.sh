#!/usr/bin/env bash
# test-tools.sh - tests of GraphAudit.java, known-graph.py and driver.sh (group 2). Owner: experiment-engineer.
# A synthetic graph with known defects (a missing endpoint, a duplicate pair, an orphan support row,
# a support row for an unknown work, edges without support, a count mismatch, a non-canonical edge,
# an orphan researcher, an untraceable edge) is written as Parquet in the run layout under
# mktemp -d, and every figure is checked against the hand count. Spark runs in local mode on the
# classpath of the Phase 6 run, read from SCHOLARCHAIN_LOCAL_RUNS_ROOT/spark-c-20261109T024139Z/
# classpath.txt; without it the Spark cases FAIL (never skip). No real run output is read.
# USAGE: bash experiments/eval-graph-correctness/tools/test-tools.sh
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
t="$(mktemp -d)"
trap 'rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

# ------------------------------------------------------------------ known-graph.py (no Spark)
KG="$here/known-graph.py"
rep="$t/reports"
mkdir -p "$rep"
suite() { # suite <name> <passing> <failing>
  { printf '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="scholarchain.spark.%s" tests="%d">\n' "$1" "$(($2 + $3))"
    for i in $(seq 1 "$2"); do printf '<testcase classname="scholarchain.spark.%s" name="case %d" time="0.1"/>\n' "$1" "$i"; done
    for i in $(seq 1 "$3"); do printf '<testcase classname="scholarchain.spark.%s" name="bad %d"><failure message="x">x</failure></testcase>\n' "$1" "$i"; done
    printf '</testsuite>\n'; } > "$rep/TEST-scholarchain.spark.$1.xml"
}
for s in KnownGraphSpec ComponentsSpec ConnectedLabelsSpec PathsSpec CommunitiesSpec CorenessSpec TemporalSpec; do suite "$s" 3 0; done
rc=0; python3 "$KG" --reports "$rep" --out "$t/kg1.json" > /dev/null || rc=$?
check "known-graph: seven passing suites, 21 tests, allPassed" '[ "$rc" = 0 ] && jq -e ".allPassed and .tests == 21 and (.suites | length) == 7" "$t/kg1.json" > /dev/null'
suite CorenessSpec 2 1
rc=0; python3 "$KG" --reports "$rep" --out "$t/kg2.json" > /dev/null || rc=$?
check "known-graph: a failing k-core test fails the check and is named" \
  '[ "$rc" = 1 ] && jq -e "(.allPassed | not) and any(.suites[]; .suite == \"scholarchain.spark.CorenessSpec\" and .status == \"FAILED\" and .failure == 1)" "$t/kg2.json" > /dev/null'
rm "$rep/TEST-scholarchain.spark.PathsSpec.xml"; suite CorenessSpec 3 0
rc=0; python3 "$KG" --reports "$rep" --out "$t/kg3.json" > /dev/null || rc=$?
check "known-graph: a missing suite report fails the check" '[ "$rc" = 1 ] && jq -e "any(.suites[]; .status == \"MISSING\")" "$t/kg3.json" > /dev/null'
suite PathsSpec 3 0

# ------------------------------------------------------------------ driver.sh: the group 7 source (java stubbed)
fr="$t/fake-repo"
mkdir -p "$fr/experiments/eval-reproducibility/runs" "$t/stub" "$t/fake-runs/spark-c-20261109T024139Z" "$t/scr"
printf 'x\n' > "$t/fake-runs/spark-c-20261109T024139Z/classpath.txt"
printf '#!/usr/bin/env bash\nexit 0\n' > "$t/stub/java"; chmod +x "$t/stub/java"
mkg7() { # mkg7 <run id> <with reports 0|1>
  local raw="$fr/experiments/eval-reproducibility/runs/$1/raw"
  mkdir -p "$raw/results"
  printf '{}\n' > "$raw/run-record.json"
  if [ "$2" = 1 ]; then mkdir -p "$raw/results/sbt-test-reports/modules/spark"; cp "$rep"/*.xml "$raw/results/sbt-test-reports/modules/spark/"; fi
  (cd "$raw" && find . -type f ! -name SHA256SUMS -printf '%P\n' | LC_ALL=C sort | xargs -d '\n' sha256sum > SHA256SUMS)
}
git -C "$fr" init -q
gg() { git -C "$fr" -c user.name=t -c user.email=t@t.invalid -c commit.gpgsign=false "$@"; }
drv() { PATH="$t/stub:$PATH" EVAL_REPO="$fr" EVAL_RESULTS="$1" EVAL_FAILURES="$1/driver-failures.tsv" EVAL_SCRATCH="$t/scr" \
  SCHOLARCHAIN_LOCAL_RUNS_ROOT="$t/fake-runs" bash "$here/driver.sh"; }
mkdir -p "$t/d0"; rc=0; drv "$t/d0" > /dev/null 2>&1 || rc=$?
check "driver: no group 7 run yet fails the known-graph part, with the reason" '[ "$rc" = 1 ] && grep -q "run group 7 first" "$t/d0/driver-failures.tsv"'
mkg7 eval-reproducibility.20261124T010000Z.aaaaaaaaaaaa 1
mkdir -p "$t/d1"; rc=0; drv "$t/d1" > /dev/null 2>&1 || rc=$?
check "driver: an uncommitted group 7 run is not used" '[ "$rc" = 1 ] && grep -q "run group 7 first" "$t/d1/driver-failures.tsv"'
gg add -A && gg commit -q -m g7
mkg7 eval-reproducibility.20261124T020000Z.bbbbbbbbbbbb 0
gg add -A && gg commit -q -m "later g7 run without reports"
mkdir -p "$t/d2"; rc=0; drv "$t/d2" > /dev/null 2>&1 || rc=$?
check "driver: uses the latest committed group 7 run that has Spark reports, and records it" \
  '[ "$rc" = 0 ] && grep -qP "^run\teval-reproducibility.20261124T010000Z.aaaaaaaaaaaa$" "$t/d2/known-graph-source.tsv" && jq -e .allPassed "$t/d2/known-graph.json" > /dev/null'
printf 'tamper\n' >> "$fr/experiments/eval-reproducibility/runs/eval-reproducibility.20261124T010000Z.aaaaaaaaaaaa/raw/results/sbt-test-reports/modules/spark/TEST-scholarchain.spark.PathsSpec.xml"
mkdir -p "$t/d3"; rc=0; drv "$t/d3" > /dev/null 2>&1 || rc=$?
check "driver: a group 7 raw tree that fails SHA256SUMS is refused" '[ "$rc" = 1 ] && grep -q "does not verify" "$t/d3/driver-failures.tsv"'

# ------------------------------------------------------------------ GraphAudit.java on a synthetic Parquet run
cpf="${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}/spark-c-20261109T024139Z/classpath.txt"
if [ -z "${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}" ] || [ ! -f "$cpf" ]; then
  flunk "GraphAudit on a synthetic Parquet run" "the Spark classpath file is not available (set SCHOLARCHAIN_LOCAL_RUNS_ROOT); this case never skips"
else
  CP="$(tail -n 1 "$cpf")"
  OPENS="--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/jdk.internal.ref=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/sun.nio.cs=ALL-UNNAMED --add-opens=java.base/sun.security.action=ALL-UNNAMED --add-opens=java.base/sun.util.calendar=ALL-UNNAMED -Djdk.reflect.useDirectMethodHandle=false"
  W=1964-2026
  j="$t/json"; mkdir -p "$j/ok" "$j/bad"
  python3 - "$j" "$W" << 'EOF'
import gzip, json, os, sys
j, W = sys.argv[1], sys.argv[2]
def wr(path, rows):
    with open(path, "w") as f:
        for r in rows: f.write(json.dumps(r) + "\n")
def prov(src): return {"schemaVersion": "provenance-v1", "sourceDataset": "DBLP", "sourceRecordId": src, "snapshot": "s", "runId": "run:v1:x"}
V = "2000-2009"
# Tables are per window, as in a real run: r1 and r5 exist only in W; V holds r2, r3, r4, w3, w4.
R = [(W, r) for r in ["r1", "r2", "r3", "r4", "r5"]] + [(V, r) for r in ["r2", "r3", "r4"]]
works = [(W, w) for w in ["w1", "w2", "w3", "w4"]] + [(V, w) for w in ["w3", "w4"]]
authored = [(W, r, w, m) for r, w, m in [("r1", "w1", "m1"), ("r2", "w1", "m2"), ("r1", "w2", "m3"), ("r2", "w2", "m4"), ("r2", "w3", "m5"),
            ("r3", "w3", "m6"), ("r1", "w4", "m7"), ("r3", "w4", "m8"), ("r4", "w4", "m9")]] + \
           [(V, r, w, m) for r, w, m in [("r2", "w3", "m5"), ("r3", "w3", "m6"), ("r3", "w4", "m8"), ("r4", "w4", "m9")]]
def edge(e, win, a, b, n, y0, y1): return {"window": win, "edgeId": e, "researcherA": a, "researcherB": b, "jointPublicationCount": n,
                                         "firstCollaborationYear": y0, "lastCollaborationYear": y1, "policyVersion": "coauthor-v1"}
edges = [edge("e1", W, "r1", "r2", 2, 1990, 1995), edge("e2", W, "r2", "r3", 1, 2001, 2001), edge("e3", W, "r1", "r3", 2, 2002, 2002),
         edge("e4", W, "r4", "r9", 1, 2002, 2002), edge("e5", W, "r1", "r2", 1, 1990, 1990), edge("e6", "2000-2009", "r2", "r3", 1, 2005, 2005),
         edge("e7", "2000-2009", "r3", "r4", 1, 2003, 2003), edge("e8", "2000-2009", "r4", "r3", 1, 2003, 2003),
         edge("e9", "2000-2009", "r1", "r2", 1, 2004, 2004)]
def sup(e, win, a, b, w, y): return {"window": win, "edgeId": e, "researcherA": a, "researcherB": b, "workId": w, "year": y, "provenance": prov(w + "s")}
support = [sup("e1", W, "r1", "r2", "w1", 1990), sup("e1", W, "r1", "r2", "w2", 1995), sup("e2", W, "r2", "r3", "w3", 2001),
           sup("e3", W, "r1", "r3", "w4", 2002), sup("e4", W, "r4", "r9", "w4", 2002), sup("e5", W, "r1", "r2", "w1", 1990),
           sup("e6", "2000-2009", "r2", "r3", "w9", 2005), sup("ex", W, "r1", "r2", "w1", 1990), sup("e9", V, "r1", "r2", "w3", 2004)]
for v in ("ok", "bad"):
    d = os.path.join(j, v)
    wr(os.path.join(d, "researchers.jsonl"), [{"window": win, "researcherId": r} for win, r in R])
    wr(os.path.join(d, "works.jsonl"), [{"window": win, "workId": w, "year": 2000} for win, w in works])
    wr(os.path.join(d, "authored.jsonl"), [{"window": win, "researcherId": r, "workId": w, "mentionId": m} for win, r, w, m in authored])
    wr(os.path.join(d, "coauthor-edges.jsonl"), edges if v == "ok" else [{k: x for k, x in e.items() if k != "jointPublicationCount"} for e in edges])
    wr(os.path.join(d, "coauthor-edge-support.jsonl"), support)
    wr(os.path.join(d, "integrity-violations.jsonl"), [{"job": "j2-pairs", "code": "PAIR_MENTION_A_UNMAPPED", "subjectId": "m" + str(i)} for i in range(2)])
ex = os.path.join(j, "export", "export")
pc = [("m1", "m2", "w1", 1990), ("m3", "m4", "w2", 1995), ("m5", "m6", "w3", 2001), ("m7", "m8", "w4", 2002), ("m9", "m-unknown", "w4", 2002)]
os.makedirs(os.path.join(ex, "pair-candidates", "year=1990"))
with gzip.open(os.path.join(ex, "pair-candidates", "year=1990", "part-r-00000.gz"), "wt") as f:
    for a, b, w, y in pc:
        f.write(json.dumps({"schemaVersion": "mention-pair-candidate-v1", "mentionA": a, "mentionB": b, "workId": w, "source": "DBLP", "sourceRecordId": w + "s", "year": y}) + "\n")
open(os.path.join(ex, "pair-candidates", "_SUCCESS"), "w").close()
os.makedirs(os.path.join(ex, "works", "source=dblp"))
with gzip.open(os.path.join(ex, "works", "source=dblp", "part-r-00000.gz"), "wt") as f:
    for w in sorted({w for _, w in works}): f.write(json.dumps({"workId": w, "source": "DBLP", "sourceRecordId": w + "s", "year": 2000}) + "\n")
EOF
  rc=0
  (cd "$t" && java -Xmx1g $OPENS -cp "$CP" "$here/test-fixtures/WriteFixture.java" "$j/ok" "$t/run-ok" "$j/bad" "$t/run-bad" > "$t/fixture.log" 2>&1) || rc=$?
  check "fixture: synthetic tables written as Parquet in the run layout" '[ "$rc" = 0 ] && [ -d "$t/run-ok/coauthor-edge-support/window=1964-2026" ]'
  ga() { local out="$1"; shift; mkdir -p "$out"; (cd "$t" && java -Xmx1g $OPENS -cp "$CP" "$here/GraphAudit.java" --spark-output "$1" --j09-export "$j/export" --out "$out" --seed 7 --audit-window "$W" "${@:2}"); }
  rc=0; ga "$t/a1" "$t/run-ok" --sample 10 > "$t/a1.log" 2>&1 || rc=$?
  A="$t/a1/graph-audit.json"
  chk() { jq -r "$1" "$A"; }
  check "GraphAudit: exit 0, both outputs written" '[ "$rc" = 0 ] && [ -f "$A" ] && [ -f "$t/a1/provenance-audit.tsv" ]'
  check "row counts: 8 researcher rows and 6 work rows over two windows, 13 authored, 9 edges, 9 support rows, 5 J09 pairs" \
    '[ "$(chk ".tables | [.researchers, .works, .authored, .[\"coauthor-edges\"], .[\"coauthor-edge-support\"], .j09PairCandidates] | @csv")" = "8,6,13,9,9,5" ]'
  ic() { chk ".integrity[] | select(.check == \"$1\") | [.violations, .of] | @csv"; }
  check "integrity: 2 of 18 endpoints are not researchers of the edge's window (r9; r1 exists only in 1964-2026)" \
    '[ "$(ic "edge endpoint not a researcher of the edge'"'"'s window")" = "2,18" ]'
  check "integrity: 1 of 9 support rows names no edge (ex)" '[ "$(ic "support edgeId not an edge")" = "1,9" ]'
  check "integrity: 1 of 9 support rows names no work of its window (w9)" '[ "$(ic "support workId not a work of the support row'"'"'s window")" = "1,9" ]'
  check "integrity: 1 of 9 edges not canonical (r4 > r3)" '[ "$(ic "edge not in canonical order or a self edge")" = "1,9" ]'
  check "integrity: authored rows all resolve within their window" \
    '[ "$(ic "authored researcherId not a researcher of the window")" = "0,13" ] && [ "$(ic "authored workId not a work of the window")" = "0,13" ]'
  dc() { chk ".duplicates[] | select(.check == \"$1\") | [.violations, .of] | @csv"; }
  check "duplicates: one duplicate (window, researcherA, researcherB) pair (e1 and e5); the same researcher in two windows is not a duplicate" \
    '[ "$(dc "duplicate (window, researcherA, researcherB)")" = "1,9" ] && [ "$(dc "duplicate edgeId")" = "0,9" ] && [ "$(dc "duplicate (edgeId, workId) support row")" = "0,9" ] && [ "$(dc "duplicate (window, researcherId)")" = "0,8" ] && [ "$(dc "duplicate (window, workId)")" = "0,6" ]'
  oc() { chk ".orphans[] | select(.check == \"$1\") | [.violations, .of] | @csv"; }
  check "orphans: 2 of 9 edges without support (e7, e8); 1 of 8 researcher rows without authored rows (r5)" \
    '[ "$(oc "edge without a support row")" = "2,9" ] && [ "$(oc "researcher without an authored row in its window")" = "1,8" ] && [ "$(oc "work without an authored row in its window")" = "0,6" ]'
  check "isolated researchers reported apart: 1 (r5)" '[ "$(chk .isolatedResearchers.count)" = 1 ]'
  check "edge support: 6 of 9 supported (e1, e2, e4, e5, e6, e9), 1 count mismatch (e3), 2 without support" \
    '[ "$(chk ".edgeSupport | [.supported, .of, .countMismatch, .withoutSupport] | @csv")" = "6,9,1,2" ]'
  check "provenance audit of window 1964-2026: 5 sampled, 3 pass (e1, e2, e5), 2 fail" \
    '[ "$(chk ".provenanceAudit | [.sampled, .passed, .failed] | @csv")" = "5,3,2" ]'
  check "audit reasons: e3 count mismatch, e4 has no matching J09 pair candidate" \
    'grep -qP "^e3\t.*\tFAIL\t.*support works 1 != jointPublicationCount 2" "$t/a1/provenance-audit.tsv" && grep -qP "^e4\t.*\tFAIL\t.*without a matching J09 pair candidate" "$t/a1/provenance-audit.tsv"'
  check "audit Wilson 95% interval of 3/5 is [0.2307, 0.8824]" \
    'python3 -c "import json,sys; w=json.load(open(sys.argv[1]))[\"provenanceAudit\"][\"wilson95\"]; assert abs(w[0]-0.2307)<1e-3 and abs(w[1]-0.8824)<1e-3, w" "$A"'
  check "recorded integrity violations of the run are summarized" '[ "$(chk ".recordedIntegrityViolations[\"j2-pairs/PAIR_MENTION_A_UNMAPPED\"]")" = 2 ]'
  first2="$(python3 -c "import hashlib; e=sorted(['e1','e2','e3','e4','e5'], key=lambda x: (hashlib.sha256(('7:'+x).encode()).hexdigest(), x)); print(','.join(e[:2]))")"
  rc=0; ga "$t/a2" "$t/run-ok" --sample 2 > /dev/null 2>&1 || rc=$?
  check "seeded sampling: --sample 2 takes the first two edges by sha256(\"7:<edgeId>\") ($first2)" \
    '[ "$rc" = 0 ] && [ "$(tail -n +2 "$t/a2/provenance-audit.tsv" | cut -f1 | paste -sd,)" = "$first2" ]'
  rc=0; ga "$t/a3" "$t/run-bad" --sample 10 > "$t/a3.log" 2>&1 || rc=$?
  check "a run without a required column (jointPublicationCount) is refused" '[ "$rc" = 1 ] && grep -q "missing column(s) \[jointPublicationCount\]" "$t/a3.log"'
  rc=0; ga "$t/a1" "$t/run-ok" --sample 10 > "$t/a4.log" 2>&1 || rc=$?
  check "outputs are write-once: an existing graph-audit.json is refused" '[ "$rc" = 1 ] && grep -q "write-once" "$t/a4.log"'
  # A run that recorded no integrity violation writes integrity-violations/ with only _SUCCESS (and its
  # .crc); the Phase 6 run did. That is zero recorded violations, not an unreadable table.
  cp -r "$t/run-ok" "$t/run-noviol"
  rm -rf "$t/run-noviol/integrity-violations" && mkdir "$t/run-noviol/integrity-violations"
  : > "$t/run-noviol/integrity-violations/_SUCCESS"
  printf 'crc\n' > "$t/run-noviol/integrity-violations/._SUCCESS.crc"
  rc=0; ga "$t/a5" "$t/run-noviol" --sample 10 > "$t/a5.log" 2>&1 || rc=$?
  grep -m 1 -o 'AnalysisException: \[UNABLE_TO_INFER_SCHEMA\][^.]*' "$t/a5.log" | sed 's/^/INFO GraphAudit log: /' || true
  check "integrity-violations holding only _SUCCESS: exit 0, graph-audit.json written, 0 recorded violations" \
    '[ "$rc" = 0 ] && [ -f "$t/a5/graph-audit.json" ] && ! grep -q UNABLE_TO_INFER_SCHEMA "$t/a5.log" && [ "$(jq -r "[.recordedIntegrityViolations[]] | add // 0" "$t/a5/graph-audit.json")" = 0 ] && [ "$(jq -r ".recordedIntegrityViolations | length" "$t/a5/graph-audit.json")" = 0 ]'
  check "integrity-violations holding only _SUCCESS: every other figure equals the full run" \
    '[ -f "$t/a5/graph-audit.json" ] && [ "$(jq -c "del(.recordedIntegrityViolations)" "$t/a5/graph-audit.json")" = "$(jq -c "del(.recordedIntegrityViolations)" "$A")" ]'
  # A data file that cannot be read is still an error, never zero.
  cp -r "$t/run-noviol" "$t/run-badviol"
  printf 'not parquet\n' > "$t/run-badviol/integrity-violations/part-00000.snappy.parquet"
  rc=0; ga "$t/a6" "$t/run-badviol" --sample 10 > "$t/a6.log" 2>&1 || rc=$?
  check "integrity-violations with an unreadable data file still fails, with no graph-audit.json" '[ "$rc" != 0 ] && [ ! -f "$t/a6/graph-audit.json" ]'
fi

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
