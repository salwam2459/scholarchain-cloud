#!/usr/bin/env bash
# test-tools.sh - tests of count.py and driver.sh (group 6). Owner: experiment-engineer.
# A throwaway git repository under mktemp -d holds synthetic phase evidence with known counts for
# each of the eight rules in ../counting-rules.json; then count.py runs on this checkout at HEAD
# (read-only, through git) as a smoke test.
# USAGE: bash experiments/eval-factory-metrics/tools/test-tools.sh
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
src="$(cd "$here/../../.." && pwd)"
C="$here/count.py"
RULES="$here/../counting-rules.json"
t="$(mktemp -d)"
trap 'rm -rf -- "$t"' EXIT
passed=0 failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
check() { if eval "$2"; then pass "$1"; else flunk "$1" "condition failed: $2"; fi; }

r="$t/repo"
mkdir -p "$r/docs/agent-runs/phase-01" "$r/docs/agent-runs/phase-02" "$r/docs/agent-runs/phase-03/repair-03-evidence"
A="$r/docs/agent-runs"
cat > "$A/phase-01/prompt.md" << 'EOF'
Report contract quoted by the work order:
STATUS: BLOCKED-ON
OWNER: alpha-engineer
guard-ownership.sh blocked the write (quoted, must not count)
EOF
cat > "$A/phase-01/agent-report.md" << 'EOF'
STATUS: COMPLETE
OWNER: alpha-engineer
The guard-ownership.sh hook blocked my write to docs/agents.md.
STATUS: BLOCKED-ON
BLOCKED-ON OWNER: infra-engineer
OWNER: beta-engineer
EOF
cat > "$A/phase-01/repair-01.md" << 'EOF'
STATUS: COMPLETE
OWNER: beta-engineer
Account 123456789012 appears here.
EOF
cat > "$A/phase-01/review-report.md" << 'EOF'
VERDICT: REQUEST_CHANGES
1. **[major]** first finding, numbered form
- [major] a.scala:1 - first finding - owner: alpha-engineer
- [minor] b.scala:2 - second finding - owner: beta-engineer
* **[CRITICAL]** c.scala:3 - third finding
EOF
cat > "$A/phase-01/human-gate.md" << 'EOF'
The human edited the README by hand.
Accepted. The human rewrote the threat model section.
EOF
cat > "$A/phase-02/agent-report.md" << 'EOF'
OWNER: alpha-engineer
STATUS: BLOCKED-ON
nothing routed here
EOF
cat > "$A/phase-02/review-report.md" << 'EOF'
1. **[minor]** only the numbered form in this file
2. **[minor]** second numbered finding
EOF
cat > "$A/phase-02/review-report-extra.md" << 'EOF'
This review mentions a major concern only in prose.
EOF
cat > "$A/phase-03/human-gate.md" << 'EOF'
- Manual intervention: restarted the session.
EOF
printf 'x\n' > "$A/phase-03/repair-01.md"
printf 'y\n' > "$A/phase-03/repair-02-domain.md"
printf 'z\n' > "$A/phase-03/repair-03-evidence/notes.md"
cat > "$A/README.md" << 'EOF'
Human authored note: the human saved it.
EOF
git -C "$r" init -q
g() { git -C "$r" -c user.name=t -c user.email=t@t.invalid -c commit.gpgsign=false "$@"; }
g add -A && g commit -q -m evidence
sha="$(g rev-parse HEAD)"
# Working-tree changes after the commit must not be counted.
printf 'STATUS: BLOCKED-ON\n' >> "$A/phase-02/agent-report.md"
printf 'STATUS: BLOCKED-ON\n' > "$A/phase-02/untracked.md"

rc=0; python3 "$C" --repo "$r" --commit "$sha" --rules "$RULES" --out-json "$t/o.json" --out-items "$t/o.tsv" > /dev/null 2>&1 || rc=$?
check "synthetic: count exits 0, every rule R1 to R8 present" '[ "$rc" = 0 ] && [ "$(jq -r ".results | keys | join(\",\")" "$t/o.json")" = "R1,R2,R3,R4,R5,R6,R7,R8" ]'
q() { jq -r "$1" "$t/o.json"; }
check "R1: alpha passes phase 1 and 2 (2/2); beta was repaired in phase 1 (0/1); overall 2/3" \
  '[ "$(q ".results.R1 | [.perAgent[\"alpha-engineer\"].units, .perAgent[\"alpha-engineer\"].accepted, .perAgent[\"beta-engineer\"].units, .perAgent[\"beta-engineer\"].accepted, .units, .accepted] | @csv")" = "2,2,1,0,3,2" ]'
check "R1: phase 3 has no agent report and is listed, not counted" '[ "$(q ".results.R1.phasesWithoutAgentReport | join(\",\")")" = "03" ]'
check "R2: 2 BLOCKED-ON events from the commit (prompt.md and working-tree edits excluded), one routed to infra-engineer" \
  '[ "$(q ".results.R2 | [.count, .perPhase[\"01\"], .perPhase[\"02\"], .byRoutedOwner[\"infra-engineer\"], .byRoutedOwner[\"<none found>\"]] | @csv")" = "2,1,1,1,1" ]'
check "R3: one ownership-guard line (the quoted one in prompt.md is excluded), marked for human confirmation" \
  '[ "$(q ".results.R3 | [.count, .needsHumanConfirmation] | @csv")" = "1,true" ]'
check "R4: bullet form counted, numbered duplicate ignored in phase 1 (1 critical, 1 major, 1 minor); phase 2 numbered form (2 minor)" \
  '[ "$(q ".results.R4 | [.bySeverity.critical, .bySeverity.major, .bySeverity.minor, .perPhase[\"01\"].major, .perPhase[\"02\"].minor, .count] | @csv")" = "1,1,3,1,2,5" ]'
check "R4: a review file with severity words but no finding line is listed for confirmation" \
  '[ "$(q ".results.R4.reviewFilesWithoutFindingLines[0].file")" = "docs/agent-runs/phase-02/review-report-extra.md" ]'
check "R5: repair files per phase 1/0/2; the repair-03-evidence directory is not an iteration" \
  '[ "$(q ".results.R5 | [.perPhase[\"01\"], .perPhase[\"02\"], .perPhase[\"03\"], .count, .phasesWithRepairs] | @csv")" = "1,0,2,3,2" ]'
check "R6: manual interventions in human gates: 2 (by hand, Manual), needs confirmation" '[ "$(q ".results.R6 | [.count, .needsHumanConfirmation] | @csv")" = "2,true" ]'
check "R7: the hook that blocked a write is a candidate item" '[ "$(q ".results.R7.count")" = 1 ]'
check "R8: rewrite in a gate plus the human-authored README note: 2" '[ "$(q ".results.R8.count")" = 2 ]'
check "every item cites a file and a line (or '-' for a whole-file rule)" \
  'awk -F"\t" "NR>1 && (\$3 !~ /^docs\/agent-runs\// || \$4 == \"\") {bad=1} END {exit bad}" "$t/o.tsv"'
check "excerpts never carry a 12-digit number" '! grep -qE "(^|[^0-9])[0-9]{12}([^0-9]|$)" "$t/o.tsv"'
check "the rules file digest and the commit are recorded" '[ "$(q .commit)" = "$sha" ] && [ "$(q .rulesSha256)" = "$(sha256sum "$RULES" | cut -c1-64)" ]'
check "the confirmation list names R3, R6, R7, R8" '[ "$(q ".humanConfirmationRequired | join(\",\")")" = "R3,R6,R7,R8" ]'
rc=0; python3 "$C" --repo "$r" --commit "$sha" --rules "$RULES" --out-json "$t/o.json" --out-items "$t/o2.tsv" > /dev/null 2>&1 || rc=$?
check "outputs are write-once" '[ "$rc" = 1 ]'
rc=0; python3 "$C" --repo "$r" --commit 0000000000000000000000000000000000000000 --rules "$RULES" --out-json "$t/x.json" --out-items "$t/x.tsv" > /dev/null 2>&1 || rc=$?
check "an unknown commit is refused" '[ "$rc" = 1 ] && [ ! -e "$t/x.json" ]'
jq '.rules[0].type = "guess"' "$RULES" > "$t/bad-rules.json"
rc=0; python3 "$C" --repo "$r" --commit "$sha" --rules "$t/bad-rules.json" --out-json "$t/y.json" --out-items "$t/y.tsv" > /dev/null 2>&1 || rc=$?
check "an unknown rule type is refused" '[ "$rc" = 1 ]'
mkdir -p "$t/res"
rc=0; EVAL_REPO="$r" EVAL_RESULTS="$t/res" EVAL_FAILURES="$t/res/driver-failures.tsv" EVAL_COMMIT="$sha" bash "$here/driver.sh" > /dev/null 2>&1 || rc=$?
check "driver: counts at EVAL_COMMIT with the committed rules" '[ "$rc" = 0 ] && [ "$(jq -r .results.R2.count "$t/res/factory-metrics.json")" = 2 ]'

# ------------------------------------------------------------------ this checkout at HEAD (read through git)
head="$(git -C "$src" rev-parse HEAD)"
rc=0; python3 "$C" --repo "$src" --commit "$head" --rules "$RULES" --out-json "$t/real.json" --out-items "$t/real.tsv" > /dev/null 2>&1 || rc=$?
want_r5="$(git -C "$src" ls-tree -r --name-only "$head" -- docs/agent-runs | grep -cE '^docs/agent-runs/phase-[0-9]{2}/repair-[0-9]+[^/]*\.md$' || true)"
check "this checkout at HEAD: exit 0, eight rules, R5 equals the repair files listed by git ($want_r5)" \
  '[ "$rc" = 0 ] && [ "$(jq -r ".results | length" "$t/real.json")" = 8 ] && [ "$(jq -r .results.R5.count "$t/real.json")" = "$want_r5" ]'

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
