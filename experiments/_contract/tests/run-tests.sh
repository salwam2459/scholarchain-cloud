#!/usr/bin/env bash
# run-tests.sh - AWS-free tests of the experiment manifest and run-record contract.
# Owner: experiment-engineer (experiments/**). Intended to be called by scripts/check.sh.
#
# TESTS
#   1. fixtures are reproducible: make-fixtures.sh output is byte-identical to tests/fixtures/
#   2. every case in tests/cases.tsv: exact exit code and an expected message substring; CRLF copies
#      of gate fixtures (derived under mktemp -d); the stage-13 secret-named-variable rule alone
#   3. the limits definition is identical in the manifest and run-record schemas
#   4. every example under examples/ and every experiments/<id>/manifest.json passes static validation
#   5. repository stages 30-32 and the --phase gate lookup, in throwaway git repositories under
#      mktemp -d (never this checkout), including the not-evaluated inventory sha256 pins
#   6. the validator wrote nothing: fixtures and examples are unchanged afterwards
# Requires: bash 4+, jq 1.6+, git, sha256sum, cmp, diff, mktemp. No AWS, no credentials, no network.
#
# USAGE: bash experiments/_contract/tests/run-tests.sh
# Output: 'PASS <name>' or 'FAIL <name>: <detail>' per test, then 'DONE status=PASSED|FAILED
#   passed=N failed=M'. Exit codes: 0 all passed; 1 a test failed; 2 a prerequisite is missing.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONTRACT="$(cd "$HERE/.." && pwd)"
REPO="$(cd "$CONTRACT/../.." && pwd)"
V="$CONTRACT/validate-experiment-manifest.sh"
FIX="$HERE/fixtures"

for t in jq git sha256sum cmp diff mktemp; do
  command -v "$t" > /dev/null 2>&1 || { printf 'REFUSED [run-tests] %s is not installed\n' "$t" >&2; exit 2; }
done

passed=0
failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }

work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

snapshot() { (cd "$CONTRACT" && find examples tests/fixtures -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum); }
before="$(snapshot)"

# ------------------------------------------------------------------ 1. reproducible fixtures
bash "$HERE/make-fixtures.sh" "$work/regen" > /dev/null
if d="$(diff -r "$work/regen" "$FIX" 2>&1)"; then pass "fixtures-reproducible"; else flunk "fixtures-reproducible" "$(printf '%s' "$d" | head -n 5)"; fi

# ------------------------------------------------------------------ 2. case table
# run_case <name> <expected exit> <expected substring or -> <validator args...>
run_case() {
  local name="$1" want="$2" sub="$3" rc=0 outp
  shift 3
  outp="$(bash "$V" "$@" 2>&1)" || rc=$?
  if [ "$rc" != "$want" ]; then
    flunk "$name" "exit $rc, expected $want; output: $(printf '%s' "$outp" | head -n 3 | tr '\n' ' ')"
  elif [ "$sub" != - ] && ! printf '%s' "$outp" | grep -qF -- "$sub"; then
    flunk "$name" "exit $rc as expected but output lacks '$sub'; output: $(printf '%s' "$outp" | head -n 3 | tr '\n' ' ')"
  else
    pass "$name"
  fi
}

n=0
while IFS=$'\t' read -r want opts fixture sub || [ -n "$want" ]; do
  case "$want" in '#'* | '') continue ;; esac
  n=$((n + 1))
  args=()
  if [ "$opts" != - ]; then
    read -r -a raw <<< "$opts"
    for a in "${raw[@]}"; do args+=("${a/#@/$FIX/}"); done
  fi
  run_case "case-$(printf '%02d' "$n") $fixture [$opts] -> $want" "$want" "$sub" "${args[@]}" "$FIX/$fixture"
done < "$HERE/cases.tsv"

# CRLF gate files. Committed fixtures are LF (.gitattributes normalizes *.md), so CRLF copies are
# derived here, under the temporary directory, from the committed LF fixtures.
mkdir -p "$work/crlf"
for gname in gate-ok gate-ok-bare gate-ok-indented gate-revoked-first gate-not-record-trailing gate-revoked-quoted gate-revoked-reason gate-revoked-prose gate-revoked-other-sha; do
  sed 's/$/\r/' "$FIX/$gname.md" > "$work/crlf/$gname.md"
done
run_case "crlf: gate-ok.md -> 0" 0 "stages=10,11,14,12,13,20,21,22,23" --gate-file "$work/crlf/gate-ok.md" "$FIX/ok-approved.json"
run_case "crlf: gate-ok-bare.md -> 0" 0 "stages=10,11,14,12,13,20,21,22,23" --gate-file "$work/crlf/gate-ok-bare.md" "$FIX/ok-approved.json"
run_case "crlf: gate-ok-indented.md -> 0" 0 "stages=10,11,14,12,13,20,21,22,23" --gate-file "$work/crlf/gate-ok-indented.md" "$FIX/ok-approved.json"
run_case "crlf: gate-revoked-first.md -> 22" 22 "the human revoked" --gate-file "$work/crlf/gate-revoked-first.md" "$FIX/ok-approved.json"
run_case "crlf: gate-not-record-trailing.md -> 22" 22 "no EXPERIMENT-APPROVED record" --gate-file "$work/crlf/gate-not-record-trailing.md" "$FIX/ok-approved.json"
run_case "crlf: gate-revoked-quoted.md -> 22" 22 "the human revoked" --gate-file "$work/crlf/gate-revoked-quoted.md" "$FIX/ok-approved.json"
run_case "crlf: gate-revoked-reason.md -> 22" 22 "the human revoked" --gate-file "$work/crlf/gate-revoked-reason.md" "$FIX/ok-approved.json"
run_case "crlf: gate-revoked-prose.md -> 22" 22 "the human revoked" --gate-file "$work/crlf/gate-revoked-prose.md" "$FIX/ok-approved.json"
run_case "crlf: gate-revoked-other-sha.md -> 0" 0 "stages=10,11,14,12,13,20,21,22,23" --gate-file "$work/crlf/gate-revoked-other-sha.md" "$FIX/ok-approved.json"

# Stage-13 defense in depth for secret-named variables: the rule must fire case-insensitively on
# its own, independent of the schema pattern (which already refuses these names at stage 12).
for fx in f12-env-var-secret-key f12-env-var-secret-mixed-case; do
  name="rules: sc_secret_named_env_vars flags $fx"
  if out="$(jq -r -L "$CONTRACT/lib" 'include "manifest-rules"; sc_manifest_rules' "$FIX/$fx.json" 2>&1)" &&
     printf '%s' "$out" | grep -qF "names a secret-bearing variable"; then
    pass "$name"
  else
    flunk "$name" "rule output: $(printf '%s' "$out" | head -n 3 | tr '\n' ' ')"
  fi
done
name="rules: sc_secret_named_env_vars is silent on ok-pending.json"
if out="$(jq -r -L "$CONTRACT/lib" 'include "manifest-rules"; sc_manifest_rules' "$FIX/ok-pending.json" 2>&1)" &&
   ! printf '%s' "$out" | grep -qF "secret-bearing"; then
  pass "$name"
else
  flunk "$name" "rule output: $(printf '%s' "$out" | head -n 3 | tr '\n' ' ')"
fi

# ------------------------------------------------------------------ 3. schema consistency
if cmp -s <(jq -S '.["$defs"].limits' "$CONTRACT/schema/experiment-manifest.v1.schema.json") \
          <(jq -S '.["$defs"].limits' "$CONTRACT/schema/experiment-run-record.v1.schema.json"); then
  pass "limits-definition-identical-in-both-schemas"
else
  flunk "limits-definition-identical-in-both-schemas" "the two schemas define limits differently"
fi
if cmp -s <(jq -S '.properties.kind' "$CONTRACT/schema/experiment-manifest.v1.schema.json") \
          <(jq -S '.properties.kind' "$CONTRACT/schema/experiment-run-record.v1.schema.json"); then
  pass "kind-enum-identical-in-both-schemas"
else
  flunk "kind-enum-identical-in-both-schemas" "the two schemas list different kinds"
fi

# ------------------------------------------------------------------ 4. examples and real manifests
for f in "$CONTRACT"/examples/*.json "$REPO"/experiments/*/manifest.json; do
  [ -e "$f" ] || continue
  run_case "static-valid ${f#"$REPO"/}" 0 "OK manifest=" "$f"
done

# ------------------------------------------------------------------ 5. repository stages in throwaway repos
g() { git -C "$tr" -c user.name=fixture -c user.email=fixture@localhost -c commit.gpgsign=false "$@"; }
# approve_in_repo <commitSha>: writes the approved manifest and the phase-15 gate for that commit.
approve_in_repo() {
  local sha
  mkdir -p "$tr/experiments/example-query-load" "$tr/docs/agent-runs/phase-15"
  jq -S --arg c "$1" '.code.commitSha = $c' "$CONTRACT/examples/query-load.pending.json" > "$tr/experiments/example-query-load/manifest.json"
  sha="$(bash "$V" --checksum "$tr/experiments/example-query-load/manifest.json")"
  jq -S --arg s "$sha" '.approval = {status: "approved", approver: "human-architect", approvedOn: "2026-11-14", phase: "phase-15", manifestSha256: $s}' \
    "$tr/experiments/example-query-load/manifest.json" > "$tr/m.tmp"
  mv "$tr/m.tmp" "$tr/experiments/example-query-load/manifest.json"
  printf '# gate (throwaway test repository)\n\n- `EXPERIMENT-APPROVED experiment_id=example-query-load manifest_sha256=%s approver=human-architect approved_on=2026-11-14 cost_bound_usd=2.00`\n' \
    "$sha" > "$tr/docs/agent-runs/phase-15/human-gate.md"
}
repo_case() {
  local name="$1" want="$2" sub="$3"
  shift 3
  (cd "$tr" && run_case "$name" "$want" "$sub" "$@" --repo "$tr" experiments/example-query-load/manifest.json)
}
new_repo() {
  tr="$work/repo-$1"
  mkdir -p "$tr/datasets" "$tr/load-tests/query-sets" "$tr/modules/core"
  git init -q "$tr"
  printf 'manifest_version: 1\n' > "$tr/datasets/dataset-manifest.yaml"
  printf '#!/usr/bin/env bash\n' > "$tr/load-tests/query-load"
  printf '{"q":"example"}\n' > "$tr/load-tests/query-sets/researcher-queries-v1.jsonl"
  printf 'object Core\n' > "$tr/modules/core/Core.scala"
  g add -A && g commit -q -m code
  code_sha="$(g rev-parse HEAD)"
}

# Results of run_case inside a subshell must reach the counters, so repo cases print and we count.
count_from() { local out; out="$("$@")"; printf '%s\n' "$out"; passed=$((passed + $(grep -c '^PASS ' <<< "$out" || true))); failed=$((failed + $(grep -c '^FAIL ' <<< "$out" || true))); }

new_repo a
approve_in_repo "$code_sha"
count_from repo_case "repo: manifest not yet committed -> 32" 32 "is not tracked by git" --phase 15 --check-repo
g add -A && g commit -q -m "experiment manifest and approval"
count_from repo_case "repo: approved, HEAD descends from commitSha via experiments/docs only -> 0" 0 "stages=10,11,14,12,13,20,21,22,23,32,31,30" --phase 15 --check-repo
count_from repo_case "repo: wrong current phase -> 22" 22 "is not the current phase phase-16" --phase 16 --check-repo
printf 'scratch\n' > "$tr/untracked.txt"
count_from repo_case "repo: untracked file -> 31" 31 "working tree is dirty" --phase 15 --check-repo
rm -f "$tr/untracked.txt"
printf '// edit\n' >> "$tr/modules/core/Core.scala"
count_from repo_case "repo: modified tracked file -> 31" 31 "working tree is dirty" --phase 15 --check-repo
g add -A && g commit -q -m "code change after approval"
count_from repo_case "repo: code changed after commitSha -> 30" 30 "modules/core/Core.scala" --phase 15 --check-repo

new_repo b
approve_in_repo "$(printf 'a%.0s' $(seq 1 40))"
g add -A && g commit -q -m "manifest naming an unknown commit"
count_from repo_case "repo: commitSha not in repository -> 30" 30 "is not a commit in this repository" --phase 15 --check-repo

new_repo c
g checkout -q -b side
printf '// side branch\n' >> "$tr/modules/core/Core.scala"
g add -A && g commit -q -m "code on a side branch"
side_sha="$(g rev-parse HEAD)"
g checkout -q -
approve_in_repo "$side_sha"
g add -A && g commit -q -m "manifest naming a commit that HEAD does not contain"
count_from repo_case "repo: commitSha on another branch, not an ancestor of HEAD -> 30" 30 "is not an ancestor of HEAD" --phase 15 --check-repo

new_repo d
approve_in_repo "$code_sha"
g rm -q load-tests/query-sets/researcher-queries-v1.jsonl
g add -A && g commit -q -m "manifest, query set removed"
count_from repo_case "repo: referenced path missing at HEAD -> 32" 32 "load-tests/query-sets/researcher-queries-v1.jsonl does not exist at HEAD" --phase 15 --check-repo

new_repo e
approve_in_repo "$code_sha"
g add experiments && g commit -q -m "manifest without gate"
rm -rf "$tr/docs"
count_from repo_case "repo: gate file absent -> 22" 22 "human gate file not found" --phase 15 --check-repo

# WO-13-14 (b): a code file renamed into an allowed path is a deletion of the code path. The repo
# enables rename detection explicitly, so the case does not depend on the caller's git config.
new_repo f
approve_in_repo "$code_sha"
g add -A && g commit -q -m "experiment manifest and approval"
g config diff.renames true
g mv modules/core/Core.scala docs/agent-runs/phase-15/Core.scala
g commit -q -m "move code into the phase evidence folder"
count_from repo_case "repo: code file renamed into docs/agent-runs/ -> 30" 30 "modules/core/Core.scala" --phase 15 --check-repo

# WO-13-14 (c): the approval binds the validator. Other experiments/** content stays allowed.
new_repo g
approve_in_repo "$code_sha"
g add -A && g commit -q -m "experiment manifest and approval"
mkdir -p "$tr/experiments/example-query-load/derived" "$tr/experiments/other-experiment"
printf 'level,p50\n' > "$tr/experiments/example-query-load/derived/latency.csv"
printf '{}\n' > "$tr/experiments/other-experiment/manifest.json"
g add -A && g commit -q -m "derived table and a second manifest"
count_from repo_case "repo: other experiments/** content after commitSha -> 0" 0 "stages=10,11,14,12,13,20,21,22,23,32,31,30" --phase 15 --check-repo
mkdir -p "$tr/experiments/_contract"
printf '#!/usr/bin/env bash\nexit 0\n' > "$tr/experiments/_contract/validate-experiment-manifest.sh"
g add -A && g commit -q -m "weaken the validator after approval"
count_from repo_case "repo: experiments/_contract/** changed after commitSha -> 30" 30 "changes the experiment contract experiments/_contract/**" --phase 15 --check-repo
count_from repo_case "repo: contract drift message names the file" 30 "experiments/_contract/validate-experiment-manifest.sh" --phase 15 --check-repo

# Phase 16: a not-evaluated manifest pins its inventory; --check-repo compares each sha256 with the
# file at HEAD (exit 32 on a difference). No approval is involved: this kind is never run.
ne_case() {
  local name="$1" want="$2" sub="$3"
  (cd "$tr" && run_case "$name" "$want" "$sub" --check-repo --repo "$tr" experiments/example-not-evaluated/manifest.json)
}
new_repo h
mkdir -p "$tr/experiments/example-not-evaluated"
inv_sha="$(sha256sum "$tr/load-tests/query-sets/researcher-queries-v1.jsonl" | cut -c1-64)"
jq -S --arg c "$code_sha" --arg s "$inv_sha" '.code.commitSha = $c | .workload.inventory[0].sha256 = $s' \
  "$FIX/ok-not-evaluated.json" > "$tr/experiments/example-not-evaluated/manifest.json"
g add -A && g commit -q -m "not-evaluated manifest"
count_from ne_case "repo: not-evaluated inventory sha256 equals the file at HEAD -> 0" 0 "stages=10,11,14,12,13,32,31,30"
printf '{"q":"changed"}\n' > "$tr/load-tests/query-sets/researcher-queries-v1.jsonl"
g add -A && g commit -q -m "query set changed after the inventory was pinned"
count_from ne_case "repo: not-evaluated inventory changed at HEAD -> 32" 32 "inventory path load-tests/query-sets/researcher-queries-v1.jsonl has sha256"
g rm -q load-tests/query-sets/researcher-queries-v1.jsonl && g commit -q -m "query set removed"
count_from ne_case "repo: not-evaluated inventory path missing at HEAD -> 32" 32 "load-tests/query-sets/researcher-queries-v1.jsonl does not exist at HEAD"

# ------------------------------------------------------------------ 6. validator wrote nothing
if [ "$(snapshot)" = "$before" ]; then pass "validator-wrote-nothing"; else flunk "validator-wrote-nothing" "examples or fixtures changed during the tests"; fi

status=PASSED
[ "$failed" = 0 ] || status=FAILED
printf 'DONE status=%s passed=%s failed=%s\n' "$status" "$passed" "$failed"
[ "$failed" = 0 ]
