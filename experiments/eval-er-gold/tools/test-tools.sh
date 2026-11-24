#!/usr/bin/env bash
# test-tools.sh - tests of evaluate.py and driver.sh (group 1). Owner: experiment-engineer.
# Synthetic cases under mktemp -d check hand-computed metrics and every refusal. The last case
# reproduces the Phase 5 reference docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json
# from the real er-v1 runs (read-only) and FAILS, never skips, when those runs are unavailable:
# set SCHOLARCHAIN_LOCAL_RUNS_ROOT (WSL: $HOME/scholarchain-runs/local).
# USAGE: bash experiments/eval-er-gold/tools/test-tools.sh   (exit 0 = all cases pass)
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
E="$here/evaluate.py"
t="$(mktemp -d)"
trap 'rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

# ------------------------------------------------------------------ synthetic run (generator in Python)
cat > "$t/make.py" << 'EOF'
import csv, gzip, json, os, sys
out, mode = sys.argv[1], sys.argv[2]
RUN = "run:v1:" + "a" * 64
OTHER = "run:v1:" + "b" * 64
def dec(i, outcome, rules, reasons, score, run=RUN):
    a, b = "mention:v1:%064x" % (2 * i), "mention:v1:%064x" % (2 * i + 1)
    return {"decisionId": "match-decision:v1:%064x" % i, "sourceId": a, "targetId": b, "decision": outcome,
            "rulesFired": rules, "reasonCodes": reasons, "features": {"er.score": score} if score is not None else {},
            "policyVersion": "er-v1", "runId": run, "provenance": {"sourceRecordId": a + "|" + b, "runId": run}}
P, X = ["features.context", "probabilistic.score"], ["exact-id.orcid"]
# gold pairs: (label, decision)
gold = [("same", dec(1, "ACCEPTED", X, [], None)),
        ("same", dec(2, "UNRESOLVED", P, ["LLM_BAND_ELIGIBLE"], 0.8)),
        ("different", dec(3, "ACCEPTED", P, [], 0.95)),
        ("different", dec(4, "REJECTED", P, [], 0.1)),
        ("different", dec(5, "CONFLICT", X, ["CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE"], None)),
        ("unsure", dec(6, "ACCEPTED", P, [], 0.97))]
# population: exact-id/accepted 3, llm band 2, probabilistic/accepted 4, rejected 5, conflict-supported 1
extra = [dec(10, "ACCEPTED", X, [], None), dec(11, "ACCEPTED", X, [], None),
         dec(12, "UNRESOLVED", P, ["LLM_BAND_ELIGIBLE"], 0.7), dec(13, "ACCEPTED", P, [], 0.99), dec(14, "ACCEPTED", P, [], 0.94)]
extra += [dec(20 + k, "REJECTED", P, [], 0.2) for k in range(4)]
allds = [d for _, d in gold] + extra
if mode == "summary-off":
    pass
run = os.path.join(out, "run")
for o in ["ACCEPTED", "REJECTED", "CONFLICT", "UNRESOLVED"]:
    os.makedirs(os.path.join(run, "decisions", "kind=mention", "outcome=" + o), exist_ok=True)
    rows = [json.dumps(d) + "\n" for d in allds if d["decision"] == o]
    p = os.path.join(run, "decisions", "kind=mention", "outcome=" + o, "part-00000.jsonl")
    if o == "REJECTED":
        with gzip.open(p + ".gz", "wt", encoding="utf-8") as f: f.writelines(rows)
    else:
        with open(p, "w", encoding="utf-8") as f: f.writelines(rows)
adj = [dict(gold[1][1], decisionId="match-decision:v1:" + "f" * 64, rulesFired=P + ["llm-adjudication.adjudicated"])]
os.makedirs(os.path.join(run, "adjudicated-decisions", "kind=mention"), exist_ok=True)
with open(os.path.join(run, "adjudicated-decisions", "kind=mention", "part-00000.jsonl"), "w") as f:
    f.writelines(json.dumps(d) + "\n" for d in adj)
by = {}
for d in allds: by[d["decision"]] = by.get(d["decision"], 0) + 1
total = len(allds)
summary = {"runId": RUN, "policyVersion": "er-v1", "provenanceVersion": "er-v1+x",
           "thresholds": {"accept": 0.93, "reject": 0.35, "llmBandMin": 0.65, "llmBandMax": 0.93},
           "inputs": {"candidatesRead": 20, "worksRead": 7},
           "byKind": {"mention": {"total": total + (1 if mode == "summary-off" else 0), "byOutcome": by,
                      "byPath": {"exact-id": {"ACCEPTED": 3, "CONFLICT": 1}, "deterministic-bibliographic": {"ACCEPTED": 0},
                                 "probabilistic": {"ACCEPTED": 4, "REJECTED": 5, "UNRESOLVED": 2}},
                      "reasonCodes": {"CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE": 1}, "llmBandEligible": 2,
                      "unresolvedRate": by["UNRESOLVED"] / total}},
           "adjudication": {"llmClient": "fake-abstain-all", "modelVersion": "fake:m", "promptVersion": "p", "promptTemplateHash": "h",
                            "adjudicationVersion": "a", "selected": 1, "cap": 5, "byVerdict": {"abstain": 1}}}
os.makedirs(os.path.join(run, "_reports"), exist_ok=True)
with open(os.path.join(run, "_reports", "summary.json"), "w") as f: json.dump(summary, f)
lab_fields = ["pair_id", "a_mention_id", "b_mention_id", "label"]
sys_fields = ["pair_id", "decision_id", "candidate_key", "source_id", "target_id", "outcome", "score", "match_path",
              "stratum", "rules_fired", "reason_codes", "policy_version", "run_id", "sample_seed", "sampler_version"]
strat = {1: "exact-id/accepted", 2: "probabilistic/unresolved-llm-band", 3: "probabilistic/accepted", 4: "probabilistic/rejected",
         5: "exact-id/conflict-supported-by-other-evidence", 6: "probabilistic/accepted"}
with open(os.path.join(out, "labels.csv"), "w", newline="", encoding="utf-8-sig") as f:
    w = csv.DictWriter(f, lab_fields); w.writeheader()
    for i, (lab, d) in enumerate(gold, 1):
        if mode == "bad-label" and i == 2: lab = "maybe"
        w.writerow({"pair_id": "pair-%03d" % i, "a_mention_id": d["sourceId"], "b_mention_id": d["targetId"], "label": lab})
with open(os.path.join(out, "system.csv"), "w", newline="", encoding="utf-8-sig") as f:
    w = csv.DictWriter(f, sys_fields); w.writeheader()
    for i, (lab, d) in enumerate(gold, 1):
        if mode == "missing-system" and i == 6: continue
        outcome = "REJECTED" if (mode == "outcome-off" and i == 3) else d["decision"]
        w.writerow({"pair_id": "pair-%03d" % i, "decision_id": d["decisionId"], "candidate_key": d["sourceId"] + "|" + d["targetId"],
                    "source_id": d["sourceId"], "target_id": d["targetId"], "outcome": outcome,
                    "score": "" if d["features"].get("er.score") is None else repr(d["features"]["er.score"]),
                    "match_path": "exact-id" if d["rulesFired"] == X else "probabilistic", "stratum": strat[i],
                    "rules_fired": "; ".join(d["rulesFired"]), "reason_codes": "; ".join(d["reasonCodes"]),
                    "policy_version": "er-v1", "run_id": OTHER if mode == "other-run" else RUN,
                    "sample_seed": "1", "sampler_version": "s1"})
EOF
mk() { rm -rf "$t/$1"; mkdir -p "$t/$1"; python3 "$t/make.py" "$t/$1" "$2"; }
metrics() { # metrics <dir> <out-prefix> [extra args]
  local d="$1" o="$2"; shift 2
  python3 "$E" metrics --labels "$t/$d/labels.csv" --system-decisions "$t/$d/system.csv" --decisions-run "$t/$d/run" \
    --adjudication-run "$t/$d/run" --policy-label syn --out-json "$t/$o.json" --out-pairs "$t/$o.tsv" "$@"
}
q() { jq -r "$1" "$t/$2.json"; }

mk ok ok
rc=0; metrics ok m1 --bootstrap 300 --seed 7 > "$t/out.txt" 2>&1 || rc=$?
check "synthetic: metrics exit 0" '[ "$rc" = 0 ]'
check "unweighted headline: tp=1 fp=1 fn=1 tn=2, P=R=F1=0.5 (unsure excluded)" \
  '[ "$(q ".reproduced.overall.unweighted[\"unresolved-as-not-merged\"] | [.tp,.fp,.fn,.tn,.precision,.recall,.f1] | @csv" m1)" = "1,1,1,2,0.5,0.5,0.5" ]'
check "decided-only: the UNRESOLVED gold-same pair leaves the matrix, recall 1, F1 2/3" \
  '[ "$(q ".reproduced.overall.unweighted[\"decided-only\"] | [.fn,.recall,.f1] | @csv" m1)" = "0,1,0.6666666666666666" ]'
check "coverage 4/5 and unresolved rate 1/5 of the labeled pairs; CONFLICT counts as decided, not merged" \
  '[ "$(q ".reproduced.overall.unweighted | [.labeled,.coverage,.unresolvedRate] | @csv" m1)" = "5,0.8,0.2" ]'
check "stratum weights N_h/m_h: exact-id/accepted 3, llm band 2, probabilistic/accepted 4 (unsure not in m_h), rejected 5" \
  '[ "$(q "[.reproduced.strata[] | select(.weight != null) | \"\(.stratum)=\(.weight)\"] | join(\",\")" m1)" = "exact-id/accepted=3,exact-id/conflict-supported-by-other-evidence=1,probabilistic/accepted=4,probabilistic/unresolved-llm-band=2,probabilistic/rejected=5" ]'
check "weighted headline: tp=3 fp=4 fn=2 tn=6, precision 3/7, recall 0.6" \
  'python3 -c "import json,sys; r=json.load(open(sys.argv[1]))[\"reproduced\"][\"overall\"][\"weighted\"][\"unresolved-as-not-merged\"]; assert [r[k] for k in (\"tp\",\"fp\",\"fn\",\"tn\")]==[3,4,2,6]; assert abs(r[\"precision\"]-3/7)<1e-15 and abs(r[\"recall\"]-0.6)<1e-15 and abs(r[\"f1\"]-0.5)<1e-12" "$t/m1.json"'
check "by path: exact-id has 2 pairs (P 1.0, coverage 1.0), probabilistic 4" \
  '[ "$(q ".reproduced.byPath | [.[\"exact-id\"].pairs, .[\"exact-id\"].unweighted[\"unresolved-as-not-merged\"].precision, .[\"exact-id\"].unweighted.coverage, .probabilistic.pairs] | @csv" m1)" = "2,1,1,4" ]'
# Wilson(1, 2), z = 1.96: centre 0.5, half-width 1.96 * sqrt(0.125 + 0.2401) / 2.9208 = 0.4054713.
check "Wilson 95% interval of precision 1/2 is [0.0945287, 0.9054713]" \
  'python3 -c "import json,sys; w=json.load(open(sys.argv[1]))[\"intervals\"][\"overall\"][\"unresolved-as-not-merged\"][\"precision\"]; assert abs(w[0]-0.0945287)<1e-6 and abs(w[1]-0.9054713)<1e-6, w" "$t/m1.json"'
check "LLM band sizing: 1 gold pair (same), 1 adjudicated, outcome UNRESOLVED" \
  '[ "$(q ".reproduced.byPath[\"llm-adjudicated\"] | [.goldPairsInLlmBand, .goldPairsInLlmBandByLabel.same, .goldPairsInLlmBandAdjudicatedInRun, .adjudicatedOutcomes.UNRESOLVED] | @csv" m1)" = "1,1,1,1" ]'
check "errors: 1 false positive, 0 decided false negatives, 1 unresolved false negative; unsure ACCEPTED counted apart" \
  '[ "$(q "[.reproduced.errors.counts[\"false-positive\"], .reproduced.errors.counts[\"false-negative-decided\"], .reproduced.errors.counts[\"false-negative-unresolved\"], .reproduced.labels.unsureByOutcome.ACCEPTED] | @csv" m1)" = "1,0,1,1" ]'
check "population unresolved rate from the decisions: 2/15" '[ "$(q ".unresolvedRate | [.population, .populationDecisions] | @csv" m1)" = "0.13333333333333333,15" ]'
check "same-run system decisions are cross-checked field by field" '[ "$(q .systemDecisionsCheck m1)" = "every field equal (same run)" ]'
check "bootstrap: 300 resamples, seed recorded, F1 interval inside [0,1]" \
  'jq -e ".bootstrap.resamples == 300 and .bootstrap.seed == 7 and (.bootstrap.unweighted.f1.percentile95[0] >= 0) and (.bootstrap.unweighted.f1.percentile95[1] <= 1) and .bootstrap.stratumWeighted.f1.defined > 0" "$t/m1.json" > /dev/null'
metrics ok m2 --bootstrap 300 --seed 7 > /dev/null 2>&1
check "bootstrap is deterministic for a seed" 'cmp -s <(jq -S .bootstrap "$t/m1.json") <(jq -S .bootstrap "$t/m2.json")'
metrics ok m3 --bootstrap 300 --seed 8 > /dev/null 2>&1
check "a different seed gives a different bootstrap" '! cmp -s <(jq -S .bootstrap.unweighted "$t/m1.json") <(jq -S .bootstrap.unweighted "$t/m3.json")'
rc=0; metrics ok m1 > /dev/null 2>&1 || rc=$?
check "outputs are write-once: an existing --out-json is refused" '[ "$rc" = 1 ]'

# ------------------------------------------------------------------ reference check
jq '.reproduced' "$t/m1.json" | jq '. + {schemaVersion: "x", sensitivity: {}}' > "$t/ref-ok.json"
rc=0; metrics ok r1 --reference "$t/ref-ok.json" --out-reference-check "$t/r1-check.json" > /dev/null 2>&1 || rc=$?
check "reference check: identical values are 'reproduced'" '[ "$rc" = 0 ] && [ "$(jq -r .result "$t/r1-check.json")" = reproduced ] && jq -e ".notCompared == [\"schemaVersion\",\"sensitivity\"]" "$t/r1-check.json" > /dev/null'
jq '.overall.unweighted["unresolved-as-not-merged"].precision = 0.5000000000000001' "$t/ref-ok.json" > "$t/ref-off.json"
rc=0; metrics ok r2 --reference "$t/ref-off.json" --out-reference-check "$t/r2-check.json" > "$t/r2.out" 2>&1 || rc=$?
check "reference check: a one-ulp difference fails (exit 3) and names the field" \
  '[ "$rc" = 3 ] && grep -qF "DIFF \$.overall.unweighted.unresolved-as-not-merged.precision" "$t/r2.out" && [ -f "$t/r2.json" ]'
jq 'del(.strata[0].weight)' "$t/ref-ok.json" > "$t/ref-shape.json"
rc=0; metrics ok r3 --reference "$t/ref-shape.json" --out-reference-check "$t/r3-check.json" > /dev/null 2>&1 || rc=$?
check "reference check: an extra computed field is a difference" '[ "$rc" = 3 ] && grep -q "not in the reference" "$t/r3-check.json"'

# ------------------------------------------------------------------ refusals
mk bad bad-label;     rc=0; metrics bad b1 > "$t/b1.out" 2>&1 || rc=$?
check "a label other than same, different, unsure is refused" '[ "$rc" = 1 ] && grep -q "has label" "$t/b1.out"'
mk miss missing-system; rc=0; metrics miss b2 > "$t/b2.out" 2>&1 || rc=$?
check "a labeled pair without a system decision is refused" '[ "$rc" = 1 ] && grep -q "has no system decision" "$t/b2.out"'
mk off outcome-off;   rc=0; metrics off b3 > "$t/b3.out" 2>&1 || rc=$?
check "same run: a system outcome that differs from the run output is refused" '[ "$rc" = 1 ] && grep -q "outcome differs from the run output" "$t/b3.out"'
mk sum summary-off;   rc=0; metrics sum b4 > "$t/b4.out" 2>&1 || rc=$?
check "a run summary that disagrees with the decisions is refused" '[ "$rc" = 1 ] && grep -q "stratum population total" "$t/b4.out"'
mk oth other-run;     rc=0; metrics oth o1 > /dev/null 2>&1 || rc=$?
check "another run (er-v2 case): outcomes come from the decisions run, and the record says so" \
  '[ "$rc" = 0 ] && grep -q "outcome, stratum and path of each gold pair come from run" <(jq -r .systemDecisionsCheck "$t/o1.json")'
cp -R "$t/ok/run" "$t/adjrun"
python3 - "$t/adjrun" << 'EOF'
import json, os, sys
p = os.path.join(sys.argv[1], "decisions", "kind=mention", "outcome=ACCEPTED", "part-00000.jsonl")
rows = [json.loads(l) for l in open(p)]
rows[0]["features"] = {"er.score": 0.5}
open(p, "w").writelines(json.dumps(r) + "\n" for r in rows)
EOF
rc=0; python3 "$E" metrics --labels "$t/ok/labels.csv" --system-decisions "$t/ok/system.csv" --decisions-run "$t/ok/run" \
  --adjudication-run "$t/adjrun" --policy-label syn --out-json "$t/a1.json" --out-pairs "$t/a1.tsv" > "$t/a1.out" 2>&1 || rc=$?
check "an adjudication run whose base decisions differ from the run is refused" '[ "$rc" = 1 ] && grep -q "base decisions of the adjudication run differ" "$t/a1.out"'
python3 "$E" compare --a "$t/m1.tsv" --b "$t/o1.tsv" --out "$t/c0.tsv" > /dev/null
check "compare: identical outcomes list no change" '[ "$(wc -l < "$t/c0.tsv")" = 1 ]'
awk -F'\t' 'BEGIN{OFS="\t"} $1=="pair-003"{$3="REJECTED"} {print}' "$t/m1.tsv" > "$t/m1b.tsv"
python3 "$E" compare --a "$t/m1.tsv" --b "$t/m1b.tsv" --out "$t/c1.tsv" > /dev/null
check "compare: a changed outcome is listed" 'grep -qP "^pair-003\tdifferent\tACCEPTED\tREJECTED\t" "$t/c1.tsv"'

# ------------------------------------------------------------------ driver.sh on a synthetic layout
fr="$t/fake-repo"
mkdir -p "$fr/docs/agent-runs/phase-05/gold" "$fr/docs/agent-runs/phase-05/gold-system" "$fr/docs/agent-runs/phase-05/evaluation" "$t/fake-runs" "$t/res"
cp "$t/ok/labels.csv" "$fr/docs/agent-runs/phase-05/gold/gold-review-labels.csv"
cp "$t/ok/system.csv" "$fr/docs/agent-runs/phase-05/gold-system/gold-review-system-decisions.csv"
for d in er-a3-20261107T224327Z er-repair-20261108T212608Z er-exp-a-20261121T223026Z; do mkdir -p "$t/fake-runs/$d"; cp -R "$t/ok/run" "$t/fake-runs/$d/decisions-run"; done
python3 - "$t/m1.json" "$fr/docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json" << 'EOF'
import json, sys
r = json.load(open(sys.argv[1]))["reproduced"]
r["inputs"]["labelsFile"] = "gold-review-labels.csv"; r["inputs"]["systemDecisionsFile"] = "gold-review-system-decisions.csv"
json.dump(r, open(sys.argv[2], "w"))
EOF
drv() { EVAL_REPO="$fr" EVAL_RESULTS="$1" EVAL_FAILURES="$1/driver-failures.tsv" SCHOLARCHAIN_LOCAL_RUNS_ROOT="$t/fake-runs" bash "$here/driver.sh"; }
rc=0; drv "$t/res" > "$t/drv.out" 2>&1 || rc=$?
check "driver: reproduces the (synthetic) reference, evaluates both policies, writes the change table" \
  '[ "$rc" = 0 ] && [ "$(jq -r .result "$t/res/er-v1-reference-check.json")" = reproduced ] && [ -f "$t/res/er-v2-metrics.json" ] && [ -f "$t/res/gold-changes-er-v1-to-er-v2.tsv" ] && [ ! -s "$t/res/driver-failures.tsv" ]'
check "driver: er-v2 carries the optimism note" 'jq -e ".notes[0] | test(\"^Optimistic\")" "$t/res/er-v2-metrics.json" > /dev/null'
jq '.overall.pairs = 999' "$fr/docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json" > "$t/x.json" && mv "$t/x.json" "$fr/docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json"
mkdir -p "$t/res2"; rc=0; drv "$t/res2" > /dev/null 2>&1 || rc=$?
check "driver: a reference that is not reproduced fails the run, records the failure, still writes er-v2" \
  '[ "$rc" = 1 ] && grep -qP "\tREFERENCE\t" "$t/res2/driver-failures.tsv" && [ -f "$t/res2/er-v2-metrics.json" ]'

# ------------------------------------------------------------------ the real er-v1 reference (required)
runs="${SCHOLARCHAIN_LOCAL_RUNS_ROOT:-}"
if [ -z "$runs" ] || [ ! -d "$runs/er-a3-20261107T224327Z/decisions-run" ] || [ ! -d "$runs/er-repair-20261108T212608Z/decisions-run" ]; then
  flunk "real er-v1 reproduces the Phase 5 reference exactly" "the er-v1 runs are not available (set SCHOLARCHAIN_LOCAL_RUNS_ROOT); this case never skips"
else
  rc=0
  python3 "$E" metrics --labels "$src/docs/agent-runs/phase-05/gold/gold-review-labels.csv" \
    --system-decisions "$src/docs/agent-runs/phase-05/gold-system/gold-review-system-decisions.csv" \
    --decisions-run "$runs/er-a3-20261107T224327Z/decisions-run" --adjudication-run "$runs/er-repair-20261108T212608Z/decisions-run" \
    --policy-label er-v1 --out-json "$t/real.json" --out-pairs "$t/real.tsv" --bootstrap 0 \
    --reference "$src/docs/agent-runs/phase-05/evaluation/er-v1-evaluation-metrics.json" --out-reference-check "$t/real-check.json" > "$t/real.out" 2>&1 || rc=$?
  check "real er-v1 reproduces the Phase 5 reference exactly (10 blocks, 0 differences)" \
    '[ "$rc" = 0 ] && jq -e ".result == \"reproduced\" and (.differences | length) == 0 and (.comparedTopLevelKeys | length) == 10" "$t/real-check.json" > /dev/null'
  check "real er-v1 headline equals the Phase 5 report: P 0.8877551020408163, R 0.8285714285714286, F1 0.8571428571428572" \
    '[ "$(jq -r ".reproduced.overall.unweighted[\"unresolved-as-not-merged\"] | [.precision,.recall,.f1] | @csv" "$t/real.json")" = "0.8877551020408163,0.8285714285714286,0.8571428571428572" ]'
fi

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
