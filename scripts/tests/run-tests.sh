#!/usr/bin/env bash
# run-tests.sh - AWS-free regression tests of the scripts/** gate and experiment-runner helpers.
#
# Owner: infra-engineer (scripts/**). Called by scripts/check.sh (gate SCRIPTS-TESTS); any agent
#   allowed to run check.sh may run it directly. It EXECUTES NO script under scripts/: it copies
#   scripts/lib/{pipeline,deploy,experiment}-common.sh into throwaway git repositories under
#   mktemp -d and sources those copies in subshells, and it reads scripts/run-experiment.sh as
#   text only (static wiring checks). No AWS, no credentials, no network, no sbt, no Terraform.
#
# TESTS
#   A  dc_plan_approval: the strict PLAN-APPROVED line grammar (accept and refuse), the gate read
#      at HEAD only, and environment, git_sha, and ambiguity refusals
#   R  dc_plan_approval: the loose PLAN-REVOKED rule (what revokes, what must not revoke:
#      another sha, a longer hex string, a prefixed token, a prefixed key, the token without the
#      field form)
#   C  CRLF gate lines (the blob is checked to really hold the CR)
#   D  dc_code_equivalent: --no-renames drift in a repository with diff.renames=true set
#   S  dc_sensitive_name, er_profile_var_problem, er_masked_lines
#   K  dc_counters_problem and dc_counters_breach
#   X  experiment-runner helpers: er_gate_cost_bound, er_driver_dir (F2), er_finish_counters,
#      er_uncopied_counters_note (F3), er_execute_outcome
#   W  static wiring of scripts/run-experiment.sh (read as text): the helpers above are the ones
#      the runner calls, in the order that matters, and no message (any reporter function of the
#      runner or its libraries, on logical lines with backslash continuations joined, a comment
#      never continued) expands a variable that holds the profile value; the one exempt line
#      (envvar's return of the value to a command substitution) is pinned
#   M  isolation from the caller's git environment: GIT_DIR, GIT_INDEX_FILE, the object-store
#      variables, GIT_CONFIG_COUNT and the other GIT_* variables, and XDG_CONFIG_HOME, never reach
#      the throwaway repositories (decoy repositories, object stores included, stay byte-identical;
#      the throwaway history and objects are its own; controls show each hazard is real)
# Not covered here (needs AWS, or executing run-experiment.sh, which only experiment-engineer may
#   do): the sts, ECS, EMR, S3, and CloudWatch calls; the real AWS CLI stderr text; the trap
#   sequence of a live run (on_signal, on_exit, write_final_record, seal_run) end to end.
#
# Requires: bash 4+, git, jq 1.6+, GNU coreutils (mktemp, sha256sum, stat, cmp, head, seq). The
#   user's git configuration is not read (GIT_CONFIG_NOSYSTEM, GIT_CONFIG_GLOBAL, HOME), so the
#   result does not depend on core.autocrlf, signing, or rename settings outside the test repos.
#   Before any git call every exported GIT_* variable (GIT_DIR, GIT_WORK_TREE, GIT_INDEX_FILE,
#   GIT_OBJECT_DIRECTORY, GIT_ALTERNATE_OBJECT_DIRECTORIES, GIT_COMMON_DIR, GIT_NAMESPACE,
#   GIT_CEILING_DIRECTORIES, GIT_CONFIG_*, ...) and XDG_CONFIG_HOME are unset, so a caller such as
#   a git hook can never redirect the suite's git commands to a real repository.
# USAGE: bash scripts/tests/run-tests.sh
#   (internal, used by test M only: bash scripts/tests/run-tests.sh --mkrepo-only <new dir>)
# Output: 'PASS <id> <name>' or 'FAIL <id> <name>: <detail>' per test, then
#   'DONE status=PASSED|FAILED passed=N failed=M'. Exit codes: 0 all passed; 1 a test failed;
#   2 a prerequisite is missing.
set -euo pipefail

# M1: nothing in the caller's environment may choose the repository, index, object store, or
# configuration that git uses here. Every exported GIT_* variable goes (the ones the suite needs
# are set again below), and so does XDG_CONFIG_HOME (git/config, git/attributes, git/ignore).
while IFS= read -r v; do
  case "$v" in GIT_*) unset "$v" ;; esac
done < <(compgen -e)
unset XDG_CONFIG_HOME

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPTS="$(cd "$HERE/.." && pwd)"
LIB="$SCRIPTS/lib"
RUNNER="$SCRIPTS/run-experiment.sh"

[ "${BASH_VERSINFO[0]}" -ge 4 ] || { printf 'REFUSED [scripts-tests] bash 4 or later is required\n' >&2; exit 2; }
for t in git jq mktemp sha256sum stat cmp head seq; do
  command -v "$t" > /dev/null 2>&1 || { printf 'REFUSED [scripts-tests] %s is not installed\n' "$t" >&2; exit 2; }
done
for f in "$LIB/pipeline-common.sh" "$LIB/deploy-common.sh" "$LIB/experiment-common.sh" "$RUNNER"; do
  [ -f "$f" ] || { printf 'REFUSED [scripts-tests] missing %s\n' "$f" >&2; exit 2; }
done

work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/home"
export HOME="$work/home" GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null
# Repository discovery never climbs out of the suite's own temporary directory.
export GIT_CEILING_DIRECTORIES="$work"
export GIT_AUTHOR_NAME=scripts-tests GIT_AUTHOR_EMAIL=scripts-tests@example.invalid
export GIT_COMMITTER_NAME=scripts-tests GIT_COMMITTER_EMAIL=scripts-tests@example.invalid

passed=0
failed=0
pass() { passed=$((passed + 1)); printf 'PASS %s\n' "$1"; }
flunk() { failed=$((failed + 1)); printf 'FAIL %s: %s\n' "$1" "$2"; }
one_line() { printf '%s' "$1" | tr '\r\n' '  ' | cut -c1-300; }
# expect_eq <name> <got> <want>
expect_eq() { if [ "$2" = "$3" ]; then pass "$1"; else flunk "$1" "got '$(one_line "$2")', want '$(one_line "$3")'"; fi; }
# expect_has <name> <got> <substring>
expect_has() { if [[ "$2" == *"$3"* ]]; then pass "$1"; else flunk "$1" "got '$(one_line "$2")', want it to contain '$3'"; fi; }

# mkrepo <dir>: a throwaway repository holding copies of the libraries under test.
mkrepo() {
  local d="$1"
  mkdir -p "$d/scripts/lib"
  cp -- "$LIB/pipeline-common.sh" "$LIB/deploy-common.sh" "$LIB/experiment-common.sh" "$d/scripts/lib/"
  git -C "$d" init -q
  git -C "$d" config commit.gpgsign false
  git -C "$d" config core.autocrlf false
  git -C "$d" add -A
  git -C "$d" commit -qm libraries
}
# in_lib <repo> <command...>: runs the command in a subshell that sourced the repo's libraries.
in_lib() {
  local d="$1"
  shift
  (
    # shellcheck disable=SC2034 # read by the sourced libraries
    SC_TAG='[t]'
    # shellcheck source=../lib/deploy-common.sh
    . "$d/scripts/lib/deploy-common.sh"
    # shellcheck source=../lib/experiment-common.sh
    . "$d/scripts/lib/experiment-common.sh"
    "$@"
  )
}

# Internal mode for test M: the prologue above (environment isolation included), then mkrepo only.
if [ "$#" -gt 0 ]; then
  if [ "$#" = 2 ] && [ "$1" = --mkrepo-only ] && [ ! -e "$2" ]; then mkrepo "$2"; exit 0; fi
  printf 'REFUSED [scripts-tests] unexpected arguments (usage: bash scripts/tests/run-tests.sh)\n' >&2
  exit 2
fi

BASE="$work/base"
mkrepo "$BASE"
lib() { in_lib "$BASE" "$@"; }

SHA="$(printf 'a%.0s' $(seq 64))"
OTHER="$(printf 'b%.0s' $(seq 64))"
UPPER="$(printf 'A%.0s' $(seq 64))"
G1="$(printf '1%.0s' $(seq 40))"
G2="$(printf '2%.0s' $(seq 40))"
APP="PLAN-APPROVED environment=course plan_sha256=$SHA git_sha=$G1 approver=human-architect approved_on=2026-11-20"
APP2="PLAN-APPROVED environment=course plan_sha256=$SHA git_sha=$G1 approver=other-human approved_on=2026-11-21"
REV="PLAN-REVOKED plan_sha256=$SHA"
CR=$'\r'
GATE_REL=docs/agent-runs/phase-14/human-gate.md

# ------------------------------------------------------------------ A, R, C: dc_plan_approval
GATE="$work/gate"
mkrepo "$GATE"
mkdir -p "$GATE/docs/agent-runs/phase-14"
# approval <gate body> [env] [planned git sha] [gate path]: commits the body as the gate at HEAD,
# then prints 'rc=<n> APPROVED <approver>' or 'rc=<n> <refusal message>'. dc_plan_approval runs
# in a subshell, so its sc_die (exit 2) ends only that subshell.
approval() {
  local body="$1" env="${2:-course}" gsha="${3:-$G1}" rel="${4:-$GATE_REL}" out rc=0
  printf '%s' "$body" > "$GATE/$GATE_REL"
  git -C "$GATE" add -A
  git -C "$GATE" commit -q --allow-empty -m gate
  out="$(in_lib "$GATE" _approve "$rel" "$env" "$SHA" "$gsha" 2>&1)" || rc=$?
  printf 'rc=%s %s' "$rc" "$(printf '%s' "$out" | sed -n 's/^==> \[t\] REFUSED: //p; s/^APPROVED /APPROVED /p' | head -n 1)"
}
_approve() { dc_plan_approval "$1" "$2" "$3" "$4"; printf 'APPROVED %s\n' "$DC_APPROVER"; }
ok_app() { expect_eq "A $1" "$(approval "$2")" "rc=0 APPROVED ${3:-human-architect}"; }
no_rec() { expect_has "A $1" "$(approval "$2")" "rc=2 $GATE_REL (at HEAD) has no PLAN-APPROVED record for plan_sha256=$SHA"; }
revoked() { expect_has "R $1" "$(approval "$2")" "rc=2 $GATE_REL revokes plan_sha256=$SHA"; }
not_revoked() { expect_eq "R $1" "$(approval "$2")" "rc=0 APPROVED human-architect"; }

# A: accepted record lines
ok_app "bare record after a heading" "# gate
$APP
"
ok_app "list marker and one pair of backticks" "- \`$APP\`
"
ok_app "star marker, backticks, trailing blanks" "* \`$APP\`
"
ok_app "indented bare record with a trailing tab" "   $APP"$'\t'"
"
ok_app "last line without a newline" "$APP"
ok_app "two identical records are one distinct record" "- \`$APP\`
$APP
"
# A: lines that are not records (the review's input first)
no_rec "REJECTED quote of the record" "- REJECTED, superseded: \`$APP\`
"
no_rec "prose prefix" "not $APP
"
no_rec "trailing comment" "$APP (pending)
"
no_rec "unbalanced backtick" "- \`$APP
"
no_rec "backtick on the left only" "\`$APP
"
no_rec "two pairs of backticks" "- \`\`$APP\`\`
"
no_rec "double list marker" "- - $APP
"
no_rec "marker without a space" "-$APP
"
no_rec "marker with two spaces" "-  $APP
"
no_rec "plus marker" "+ $APP
"
no_rec "blockquote" "> $APP
"
no_rec "CR inside the line" "$APP${CR} x
"
no_rec "record for another plan sha" "- \`${APP/$SHA/$OTHER}\`
"
no_rec "upper-case plan sha is not the record" "- \`${APP/$SHA/$UPPER}\`
"
no_rec "empty gate" ""
# A: other refusals
expect_has "A two different records are ambiguous" "$(approval "- \`$APP\`
- \`$APP2\`
")" "rc=2 $GATE_REL has 2 different PLAN-APPROVED records for plan_sha256=$SHA (ambiguous)"
expect_has "A environment mismatch" "$(approval "$APP
" prod)" "rc=2 the approval of plan_sha256=$SHA is for environment course, not prod"
expect_has "A git_sha mismatch" "$(approval "$APP
" course "$G2")" "rc=2 the approval names git_sha=$G1, but the plan was made from $G2"
expect_has "A gate path outside docs/agent-runs/phase-NN" "$(approval "$APP
" course "$G1" docs/human-gate.md)" "rc=2 --human-gate must be docs/agent-runs/phase-NN/human-gate.md"
expect_has "A untracked gate file" "$(approval "$APP
" course "$G1" docs/agent-runs/phase-15/human-gate.md)" "rc=2 docs/agent-runs/phase-15/human-gate.md is not tracked by git"
# The working copy is never read: an approval that exists only uncommitted does not count.
printf '' > "$GATE/$GATE_REL"
git -C "$GATE" add -A
git -C "$GATE" commit -q --allow-empty -m empty-gate
printf '%s\n' "$APP" > "$GATE/$GATE_REL"
got="$(in_lib "$GATE" _approve "$GATE_REL" course "$SHA" "$G1" 2>&1 || true)"
expect_has "A an uncommitted approval is not read (HEAD only)" "$got" "has no PLAN-APPROVED record"

# R: lines that revoke (loose rule, fails closed)
revoked "revocation record line" "- \`$APP\`
- \`$REV\`
"
revoked "revocation before the approval" "$REV
$APP
"
revoked "revocation with a trailing reason" "- \`$APP\`
- $REV (superseded)
"
revoked "revocation quoted in prose" "- \`$APP\`
- see: \`$REV\`
"
revoked "revocation inside a REJECTED line" "- \`$APP\`
- REJECTED: \`$REV\`
"
revoked "field before the token" "- \`$APP\`
plan_sha256=$SHA was PLAN-REVOKED by the architect
"
revoked "token with a colon, field at the end of the file" "- \`$APP\`
PLAN-REVOKED: plan_sha256=$SHA"
# R: lines that must NOT revoke (the approval stands)
not_revoked "revocation of a different sha" "- \`$APP\`
- \`PLAN-REVOKED plan_sha256=$OTHER\`
"
not_revoked "longer hex string after the sha" "- \`$APP\`
- PLAN-REVOKED plan_sha256=${SHA}a
"
not_revoked "longer upper-case hex after the sha" "- \`$APP\`
- PLAN-REVOKED plan_sha256=${SHA}A
"
not_revoked "prefixed token XPLAN-REVOKED" "- \`$APP\`
- XPLAN-REVOKED plan_sha256=$SHA
"
not_revoked "suffixed token PLAN-REVOKED-X" "- \`$APP\`
- PLAN-REVOKED-X plan_sha256=$SHA
"
not_revoked "prefixed key xplan_sha256=" "- \`$APP\`
- PLAN-REVOKED xplan_sha256=$SHA
"
not_revoked "prefixed key old_plan_sha256=" "- \`$APP\`
- PLAN-REVOKED old_plan_sha256=$SHA
"
not_revoked "token without any sha" "- \`$APP\`
- PLAN-REVOKED (see the next phase)
"
# The human kept the field form (Phase 13, F4): the sha must appear as plan_sha256=<sha>.
not_revoked "field form required: bare sha after the token" "- \`$APP\`
- PLAN-REVOKED $SHA (superseded)
"
not_revoked "field form required: blanks around '='" "- \`$APP\`
- PLAN-REVOKED plan_sha256 = $SHA
"
not_revoked "field form required: upper-case sha" "- \`$APP\`
- PLAN-REVOKED plan_sha256=$UPPER
"

# C: CRLF (the committed blob must really hold the CR, or these tests would prove nothing)
approval "* \`$APP\`${CR}
" > /dev/null
if git -C "$GATE" show "HEAD:$GATE_REL" | grep -q "$CR"; then pass "C the CRLF gate blob holds a CR"; else flunk "C the CRLF gate blob holds a CR" "git stored the gate without the CR"; fi
expect_eq "C CRLF record with a marker and backticks approves" "$(approval "* \`$APP\`${CR}
")" "rc=0 APPROVED human-architect"
expect_eq "C CRLF bare record with trailing blanks approves" "$(approval "# gate${CR}
$APP  ${CR}
")" "rc=0 APPROVED human-architect"
expect_has "C CRLF does not make a quoted record valid" "$(approval "- REJECTED: \`$APP\`${CR}
")" "rc=2 $GATE_REL (at HEAD) has no PLAN-APPROVED record"
expect_has "C CRLF revocation, field first, revokes" "$(approval "- \`$APP\`${CR}
plan_sha256=$SHA was PLAN-REVOKED${CR}
")" "rc=2 $GATE_REL revokes plan_sha256=$SHA"
expect_eq "C CRLF revocation of another sha does not revoke" "$(approval "- \`$APP\`${CR}
- PLAN-REVOKED plan_sha256=$OTHER${CR}
")" "rc=0 APPROVED human-architect"

# ------------------------------------------------------------------ D: dc_code_equivalent
D="$work/drift"
mkrepo "$D"
git -C "$D" config diff.renames true
mkdir -p "$D/x"
printf 'echo hi\nline2\nline3\nline4\n' > "$D/x/tool.sh"
git -C "$D" add -A
git -C "$D" commit -qm A
A_SHA="$(git -C "$D" rev-parse HEAD)"
# equiv <repo> <planned sha>
equiv() { if in_lib "$1" dc_code_equivalent "$2" > /dev/null 2>&1; then echo equivalent; else echo drift; fi; }
expect_eq "D HEAD equal to the planned commit" "$(equiv "$D" "$A_SHA")" equivalent
expect_eq "D a non-hex planned sha" "$(equiv "$D" not-a-sha)" drift
mkdir -p "$D/docs/agent-runs/phase-14"
git -C "$D" mv x/tool.sh docs/agent-runs/phase-14/tool.sh
git -C "$D" commit -qm B-rename
# Sanity: with diff.renames=true, the default diff hides the old path (this is the hazard).
expect_eq "D sanity: diff.renames=true hides the old path of a rename" \
  "$(git -C "$D" diff --name-only "$A_SHA" HEAD | tr '\n' ' ')" "docs/agent-runs/phase-14/tool.sh "
expect_eq "D a code file renamed into docs/agent-runs/ is drift" "$(equiv "$D" "$A_SHA")" drift
expect_has "D the drift message names the old code path" \
  "$(in_lib "$D" dc_code_equivalent "$A_SHA" 2>&1 || true)" "changed since the planned commit: x/tool.sh"
E="$work/drift2"
mkrepo "$E"
git -C "$E" config diff.renames true
printf 'x\n' > "$E/README"
git -C "$E" add -A
git -C "$E" commit -qm A
E_SHA="$(git -C "$E" rev-parse HEAD)"
mkdir -p "$E/docs/agent-runs/phase-14" "$E/releases/r1"
printf 'gate\n' > "$E/docs/agent-runs/phase-14/human-gate.md"
printf '{}\n' > "$E/releases/r1/release.json"
git -C "$E" add -A
git -C "$E" commit -qm gate-and-release
expect_eq "D gate and release records only: still equivalent" "$(equiv "$E" "$E_SHA")" equivalent
printf 'y\n' >> "$E/README"
git -C "$E" commit -qam code
expect_eq "D a code change after the planned commit is drift" "$(equiv "$E" "$E_SHA")" drift
git -C "$E" checkout -q --orphan other
git -C "$E" commit -qm unrelated
expect_eq "D a planned commit that is not an ancestor of HEAD is drift" "$(equiv "$E" "$E_SHA")" drift

# ------------------------------------------------------------------ S: secret-looking names
for n in SCHOLARCHAIN_API_KEY SCHOLARCHAIN_SECRET_X SCHOLARCHAIN_GH_TOKEN SCHOLARCHAIN_DB_PASSWORD \
  SCHOLARCHAIN_CREDENTIALS SCHOLARCHAIN_SESSION_NAME scholarchain_api_key Scholarchain_Session SCHOLARCHAIN_MONKEY; do
  if lib dc_sensitive_name "$n"; then pass "S dc_sensitive_name refuses $n"; else flunk "S dc_sensitive_name refuses $n" "accepted"; fi
done
for n in SCHOLARCHAIN_AWS_PROFILE SCHOLARCHAIN_EXPERIMENT_PROFILE AWS_PROFILE AWS_REGION; do
  if lib dc_sensitive_name "$n"; then flunk "S dc_sensitive_name accepts $n" "refused"; else pass "S dc_sensitive_name accepts $n"; fi
done
got="$(SCHOLARCHAIN_API_KEY=sk-test-do-not-print lib er_profile_var_problem SCHOLARCHAIN_API_KEY)"
expect_has "S er_profile_var_problem names the variable" "$got" "target.awsProfileFrom names SCHOLARCHAIN_API_KEY, whose name contains KEY"
if [[ "$got" == *sk-test-do-not-print* ]]; then flunk "S er_profile_var_problem never prints the value" "$got"; else pass "S er_profile_var_problem never prints the value"; fi
expect_eq "S er_profile_var_problem accepts SCHOLARCHAIN_AWS_PROFILE" "$(lib er_profile_var_problem SCHOLARCHAIN_AWS_PROFILE)" ""
for _ in 1 2 3 4 5 6 7; do printf 'The config profile (course-ro-%s) could not be found; profile course-ro-%s\n' x x; done > "$work/sts.err"
got="$(lib er_masked_lines "$work/sts.err" course-ro-x SCHOLARCHAIN_AWS_PROFILE 5)"
expect_eq "S er_masked_lines shows at most 5 lines" "$(printf '%s\n' "$got" | wc -l | tr -d ' ')" 5
if [[ "$got" == *course-ro-x* ]]; then flunk "S er_masked_lines masks every occurrence of the value" "$(one_line "$got")"; else pass "S er_masked_lines masks every occurrence of the value"; fi
expect_has "S er_masked_lines names the variable instead" "$got" "profile (<value of SCHOLARCHAIN_AWS_PROFILE>) could not be found; profile <value of SCHOLARCHAIN_AWS_PROFILE>"
expect_eq "S er_masked_lines with no stderr file prints nothing" "$(lib er_masked_lines "$work/none.err" v N)" ""

# ------------------------------------------------------------------ K: counters checks
K="$work/k"
mkdir -p "$K"
printf '{"requests": 5' > "$K/trunc.json"
printf '{}' > "$K/empty-obj.json"
: > "$K/empty.json"
printf '{"requests": 5, "modelCalls": 0}' > "$K/missing.json"
printf '{"requests": "5", "modelCalls": 0, "tokens": 0}' > "$K/string.json"
printf '{"requests": 5, "modelCalls": 0, "tokens": 0}{"requests": 9}' > "$K/two.json"
printf '[1,2]' > "$K/array.json"
printf '{"requests": -1, "modelCalls": 0, "tokens": 0}' > "$K/neg.json"
printf '{"requests": 5, "modelCalls": 0, "tokens": 0, "extra": 1}' > "$K/good.json"
printf '{"requests": 11, "modelCalls": 0, "tokens": 0}' > "$K/over.json"
printf '{"requests": 1, "modelCalls": 1, "tokens": 0}' > "$K/model.json"
problem() { lib dc_counters_problem "$K/$1"; }
expect_has "K truncated JSON" "$(problem trunc.json)" "not valid JSON ("
expect_has "K truncated JSON keeps jq's parse error" "$(problem trunc.json)" "Unfinished JSON term"
expect_eq "K empty object" "$(problem empty-obj.json)" "missing, non-numeric, or negative counters: requests, modelCalls, tokens"
expect_eq "K empty file" "$(problem empty.json)" "the file holds 0 JSON values, not exactly one object"
expect_eq "K missing field" "$(problem missing.json)" "missing, non-numeric, or negative counters: tokens"
expect_eq "K string counter" "$(problem string.json)" "missing, non-numeric, or negative counters: requests"
expect_eq "K two JSON values" "$(problem two.json)" "the file holds 2 JSON values, not exactly one object"
expect_eq "K array" "$(problem array.json)" "the file holds a JSON array, not an object"
expect_eq "K negative counter" "$(problem neg.json)" "missing, non-numeric, or negative counters: requests"
expect_eq "K no file" "$(problem nofile.json)" "no counters file"
expect_eq "K valid object with an extra key" "$(problem good.json)" ""
breach() { lib dc_counters_breach "$K/$1" "$2" "$3" "$4"; }
expect_eq "K valid counters within budget" "$(breach good.json 10 0 0)" ""
expect_eq "K request budget breach" "$(breach over.json 10 0 0)" "requests 11 > requestBudget 10"
expect_eq "K a budget of 0 means any use is a breach" "$(breach model.json 10 0 0)" "modelCalls 1 > modelCallBudget 0"
if breach trunc.json 10 0 0 > /dev/null 2>&1; then flunk "K dc_counters_breach returns nonzero on a jq error" "returned 0"; else pass "K dc_counters_breach returns nonzero on a jq error"; fi

# ------------------------------------------------------------------ X: experiment-runner helpers
MSHA="$(printf 'c%.0s' $(seq 64))"
EXP="EXPERIMENT-APPROVED experiment_id=query-load manifest_sha256=$MSHA approver=human-architect approved_on=2026-11-20"
cost() { lib er_gate_cost_bound "$1" query-load "$MSHA"; }
expect_eq "X cost bound of the anchored record" "$(cost "- \`$EXP cost_bound_usd=12.50\`
")" 12.50
expect_eq "X a REJECTED copy listed first is never read" "$(cost "- REJECTED: \`$EXP cost_bound_usd=999.00\`
- \`$EXP cost_bound_usd=12.50\`
")" 12.50
expect_eq "X an annotated copy listed first is never read" "$(cost "$EXP cost_bound_usd=999.00 (draft)
* \`$EXP cost_bound_usd=3.00\`
")" 3.00
expect_eq "X another experiment's record is never read" "$(cost "- \`${EXP/query-load/other-exp} cost_bound_usd=999.00\`
- \`$EXP cost_bound_usd=4.00\`
")" 4.00
expect_eq "X CRLF record" "$(cost "- \`$EXP cost_bound_usd=5.25\`${CR}
")" 5.25
expect_eq "X no record: no cost bound" "$(cost "not \`$EXP cost_bound_usd=5.25\`
")" ""
expect_eq "X a malformed experiment id reads nothing" "$(lib er_gate_cost_bound "$EXP cost_bound_usd=1.00" 'Bad Id' "$MSHA")" ""

# F2: the driver's directory holds nothing of the runner's state.
xw="$work/x-run"
mkdir -p "$xw"
printf '{"at":"t","step":"RUN-START","message":"kept"}\n' > "$xw/failures.jsonl"
before_f="$(sha256sum < "$xw/failures.jsonl")"
ddir="$(lib er_driver_dir "$xw")"
expect_eq "X er_driver_dir is <work>/driver" "$ddir" "$xw/driver"
expect_eq "X the driver directory is mode 700" "$(stat -c %a "$ddir")" 700
# A driver that follows the interface advice and cleans its temporaries next to its counters file.
hostile_driver() { # <counters file>
  local c="$1" dir
  dir="$(dirname -- "$c")"
  rm -f -- "$dir"/*.jsonl "$dir"/*.tmp
  printf 'driver temp\n' > "$dir/failures.jsonl"
  printf '{"requests": 1, "modelCalls": 0, "tokens": 0}' > "$dir/c.tmp"
  mv -- "$dir/c.tmp" "$c"
}
hostile_driver "$ddir/counters.live.json"
expect_eq "X a driver cleaning its own directory leaves <work>/failures.jsonl intact" "$(sha256sum < "$xw/failures.jsonl")" "$before_f"
# Control: with the counters file directly in <work> (the pre-F2 layout) the same driver destroys it.
cw="$work/x-control"
mkdir -p "$cw"
printf '{"message":"kept"}\n' > "$cw/failures.jsonl"
hostile_driver "$cw/counters.live.json"
expect_eq "X control: the pre-F2 layout lets that driver overwrite failures.jsonl" "$(cat "$cw/failures.jsonl")" "driver temp"

# er_finish_counters <case dir> <live content or -> <existing raw content or -> -> prints the state.
finish() {
  local c="$work/fin.$1"
  mkdir -p "$c/raw"
  [ "$2" = - ] || printf '%s' "$2" > "$c/live.json"
  [ "$3" = - ] || printf '%s' "$3" > "$c/raw/counters.json"
  # stderr (the shell's 'cannot overwrite existing file' in the clash case) is kept in the case dir.
  lib _finish "$c/live.json" "$c/raw/counters.json" 2> "$c/stderr"
}
_finish() {
  er_finish_counters "$1" "$2" 10 0 0
  printf 'attempted=%s copied=%s problem=%s breach=%s noclobber=%s note=%s' "$ER_COUNTERS_ATTEMPTED" "$ER_COUNTERS_COPIED" \
    "$ER_COUNTERS_PROBLEM" "$ER_COUNTERS_BREACH" "$([[ "$-" == *C* ]] && echo on || echo off)" \
    "$(er_uncopied_counters_note "$ER_COUNTERS_ATTEMPTED" "$1")"
}
GOODC='{"requests": 5, "modelCalls": 0, "tokens": 0}'
expect_eq "X counters copy: valid live file" "$(finish good "$GOODC" -)" \
  "attempted=1 copied=1 problem= breach= noclobber=off note="
expect_eq "X counters copy: the raw copy is byte-identical" "$(cat "$work/fin.good/raw/counters.json")" "$GOODC"
expect_eq "X counters copy: the raw copy is read-only" "$(stat -c %A "$work/fin.good/raw/counters.json" | tr -d -c w)" ""
expect_eq "X counters copy: final budget breach" "$(finish over '{"requests": 11, "modelCalls": 0, "tokens": 0}' -)" \
  "attempted=1 copied=1 problem= breach=requests 11 > requestBudget 10 noclobber=off note="
expect_has "X counters copy: malformed live file is copied and refused" "$(finish trunc '{"requests": 5' -)" \
  "attempted=1 copied=1 problem=not valid JSON ("
expect_eq "X counters copy: incomplete live file" "$(finish missing '{"requests": 5}' -)" \
  "attempted=1 copied=1 problem=missing, non-numeric, or negative counters: modelCalls, tokens breach= noclobber=off note="
expect_eq "X counters copy: no live file" "$(finish none - -)" "attempted=0 copied=0 problem= breach= noclobber=off note="
# F3: the driver wrote raw/counters.json itself; the copy is tried, fails, and on_exit adds no note.
expect_eq "X counters copy: an existing raw/counters.json is never overwritten, and no abort note" \
  "$(finish clash "$GOODC" '{"requests": 0, "modelCalls": 0, "tokens": 0}')" \
  "attempted=1 copied=0 problem=could not copy the counters to raw/counters.json (it may already exist; raw files are write-once) breach= noclobber=off note="
expect_eq "X counters copy: the driver's raw/counters.json is unchanged" "$(cat "$work/fin.clash/raw/counters.json")" '{"requests": 0, "modelCalls": 0, "tokens": 0}'
mkdir -p "$work/fin.nc/raw"
printf '%s' "$GOODC" > "$work/fin.nc/live.json"
_finish_nc() {
  set -o noclobber
  er_finish_counters "$1" "$2" 10 0 0
  printf 'copied=%s noclobber=%s' "$ER_COUNTERS_COPIED" "$([[ "$-" == *C* ]] && echo on || echo off)"
}
expect_eq "X counters copy: a caller's noclobber setting is kept" \
  "$(lib _finish_nc "$work/fin.nc/live.json" "$work/fin.nc/raw/counters.json")" "copied=1 noclobber=on"
# F3: only a run that ended before the copy was tried gets the abort note.
printf '%s' "$GOODC" > "$work/live-abort.json"
expect_has "X abort before the copy: the note is recorded" "$(lib er_uncopied_counters_note 0 "$work/live-abort.json")" \
  "the run ended before the post-driver copy"
expect_eq "X abort before the copy with no live file: no note" "$(lib er_uncopied_counters_note 0 "$work/none.json")" ""
expect_eq "X copy tried: no note" "$(lib er_uncopied_counters_note 1 "$work/live-abort.json")" ""
expect_eq "X no live path yet (before EXECUTE): no note" "$(lib er_uncopied_counters_note 0 '')" ""

# er_execute_outcome, parsed exactly as the runner parses it.
outcome() { local rc reason msg; IFS=$'\x1f' read -r rc reason msg < <(lib er_execute_outcome "$@"); printf '%s|%s|%s' "$rc" "$reason" "$msg"; }
expect_eq "X outcome: success" "$(outcome 0 '' 1 '' 30)" "0||"
expect_eq "X outcome: duration cap" "$(outcome 124 '' 1 '' 30)" "3|duration cap reached|duration cap of 30 minutes reached; the driver was stopped"
expect_eq "X outcome: the duration cap wins over a breach" "$(outcome 124 'requests 11 > requestBudget 10' 1 '' 30)" "3|duration cap reached|duration cap of 30 minutes reached; the driver was stopped"
expect_eq "X outcome: budget breach" "$(outcome 0 'requests 11 > requestBudget 10' 1 '' 30)" "1|budget breached|budget breached: requests 11 > requestBudget 10"
expect_eq "X outcome: driver failure" "$(outcome 2 '' 1 '' 30)" "1|driver exited 2|driver exited 2"
expect_eq "X outcome: no counters file" "$(outcome 0 '' 0 '' 30)" "1|no counters|the driver wrote no counters file; budget compliance cannot be shown"
expect_eq "X outcome: unusable counters (recorded separately)" "$(outcome 0 '' 1 'not valid JSON (x)' 30)" "1|counters unreadable or incomplete|"

# ------------------------------------------------------------------ W: static wiring of the runner
mapfile -t R < "$RUNNER"
# line_of <ERE>: the first code line (not a whole-line comment) of the runner matching <ERE>, as
# a 1-based line number, or 0.
line_of() {
  local i
  for i in "${!R[@]}"; do
    [[ "${R[$i]}" =~ ^[[:blank:]]*# ]] && continue
    if [[ "${R[$i]}" =~ $1 ]]; then echo $((i + 1)); return 0; fi
  done
  echo 0
}
in_order() { # <name> <ERE>...: every ERE matches, in increasing line order
  local name="$1" prev=0 n re
  shift
  for re in "$@"; do
    n="$(line_of "$re")"
    if [ "$n" = 0 ]; then flunk "W $name" "no runner line matches: $re"; return 0; fi
    if [ "$n" -le "$prev" ]; then flunk "W $name" "line $n ($re) is not after line $prev"; return 0; fi
    prev="$n"
  done
  pass "W $name"
}
in_order "the runner sources experiment-common.sh after deploy-common.sh" \
  '^\. .*/lib/deploy-common\.sh"$' '^\. .*/lib/experiment-common\.sh"$'
in_order "cost bound from er_gate_cost_bound" \
  '^gate_text="\$\(git -C "\$SC_REPO_ROOT" show "HEAD:\$gate_rel"\)"' '^approved_cost="\$\(er_gate_cost_bound "\$gate_text" "\$exp_id" "\$manifest_sha"\)"$'
in_order "profile NAME refused before its value is read and before any AWS call" \
  '^profile_var="\$\(jq -r \.target\.awsProfileFrom "\$M"\)"$' '^profile_problem="\$\(er_profile_var_problem "\$profile_var"\)"$' \
  '^\[ -z "\$profile_problem" \] \|\| refuse 2 "\$profile_problem"$' '^profile="\$\(envvar \.target\.awsProfileFrom\)"$' \
  'dc_awsj sts get-caller-identity 2> "\$work/sts\.err"' '^  er_masked_lines "\$work/sts\.err" "\$profile" "\$profile_var" 5$'
# Functions defined above the main flow (seal_run) call AWS only from the EXIT trap, after a run
# started; the main flow starts at 'step PRECHECK-TOOLS'.
flow_start="$(line_of '^step PRECHECK-TOOLS$')"
first_aws=0
for i in "${!R[@]}"; do
  [ $((i + 1)) -gt "$flow_start" ] || continue
  [[ "${R[$i]}" =~ ^[[:blank:]]*(#|for[[:blank:]]) ]] && continue # comments; the tool-presence loop
  if [[ "${R[$i]}" =~ dc_awsj[[:blank:]]|(^|[^a-z_])aws[[:blank:]]+[a-z] ]]; then first_aws=$((i + 1)); break; fi
done
name_check="$(line_of 'er_profile_var_problem')"
if [ "$flow_start" -gt 0 ] && [ "$name_check" -gt "$flow_start" ] && [ "$first_aws" -gt "$name_check" ]; then
  pass "W no AWS call in the main flow before the profile name check"
else
  flunk "W no AWS call in the main flow before the profile name check" "flow starts at $flow_start, first AWS call at $first_aws, name check at $name_check"
fi
# --- W: no message prints the profile value (M2)
# logical_lines <file>: '<first physical line><TAB><logical line>' per logical line. Backslash
# continuations are joined with one blank and a trailing CR is dropped. A whole-line comment that
# starts a logical line is never joined with the next line, even when it ends in a backslash:
# bash does not continue comments, so the next line is code (F4 of WO-13-22).
logical_lines() {
  local n=0 start=0 buf='' have=0 l
  while IFS= read -r l || [ -n "$l" ]; do
    n=$((n + 1))
    l="${l%$'\r'}"
    [ "$have" = 1 ] || start="$n"
    if [ "$have" = 0 ] && [[ "$l" =~ ^[[:blank:]]*# ]]; then
      printf '%s\t%s\n' "$start" "$l"
    elif [[ "$l" == *\\ ]]; then
      buf+="${l%\\} "
      have=1
    else
      printf '%s\t%s\n' "$start" "$buf$l"
      buf=''
      have=0
    fi
  done < "$1"
  if [ "$have" = 1 ]; then printf '%s\t%s\n' "$start" "$buf"; fi
}
# fn_bodies <file>: '<function><TAB><logical line>' for every logical line of every function
# defined in <file>: a one-line definition, or the lines up to the closing brace at the indent of
# the opening line.
fn_bodies() {
  local num line name='' indent='' fname tail def='^([[:blank:]]*)([A-Za-z_][A-Za-z0-9_]*)\(\)[[:blank:]]*\{(.*)$'
  while IFS=$'\t' read -r num line; do
    if [ -z "$name" ]; then
      [[ "$line" =~ $def ]] || continue
      indent="${BASH_REMATCH[1]}"
      fname="${BASH_REMATCH[2]}"
      tail="${BASH_REMATCH[3]}"
      printf '%s\t%s\n' "$fname" "$line"
      # A one-line definition ends on its own line; otherwise the body runs to the closing brace.
      if [[ ! "$tail" =~ \}[[:blank:]]*(#.*)?$ ]]; then name="$fname"; fi
    else
      printf '%s\t%s\n' "$name" "$line"
      if [[ "$line" =~ ^"$indent"\}[[:blank:]]*$ ]]; then name=''; fi
    fi
  done < <(logical_lines "$1")
}
# The reporter set is derived, not listed by hand: printf and echo, add_failure (it writes the
# message into the run record), and, to a fixed point, every function of the runner or a library
# it sources that passes one of its own arguments ($1-$9, $*, $@, or a variable copied from one)
# to a reporter. A new message helper is therefore covered without editing this suite.
W_SOURCES=("$RUNNER" "$LIB/pipeline-common.sh" "$LIB/deploy-common.sh" "$LIB/experiment-common.sh")
alt() { local IFS='|'; printf '%s' "$*"; }
copy_re='([A-Za-z_][A-Za-z0-9_]*)="?\$\{?[1-9*@]([^0-9]|$)(.*)$'
# derive_reporters <file>...: the derived reporter names of the files, one per line.
derive_reporters() {
  local bodies f fn line rest before_n call_re args_re _
  local -A args=() rep=([printf]=1 [echo]=1 [add_failure]=1)
  bodies="$(for f in "$@"; do fn_bodies "$f"; done)"
  while IFS=$'\t' read -r fn line; do
    rest="$line"
    while [[ "$rest" =~ $copy_re ]]; do
      args[$fn]+="|${BASH_REMATCH[1]}"
      rest="${BASH_REMATCH[3]}"
    done
  done <<< "$bodies"
  for _ in $(seq 20); do
    before_n="${#rep[@]}"
    call_re="(^|[^A-Za-z0-9_])($(alt "${!rep[@]}"))[[:blank:]](.*)$"
    while IFS=$'\t' read -r fn line; do
      [ -n "$fn" ] || continue
      [ -z "${rep[$fn]:-}" ] || continue
      [[ ! "$line" =~ ^[[:blank:]]*# ]] || continue
      if [[ "$line" =~ $call_re ]]; then
        args_re="\\\$\\{?(!)?([1-9]|\\*|@${args[$fn]:-})([^A-Za-z0-9_]|$)"
        if [[ "${BASH_REMATCH[3]}" =~ $args_re ]]; then rep[$fn]=1; fi
      fi
    done <<< "$bodies"
    [ "${#rep[@]}" != "$before_n" ] || break
  done
  printf '%s\n' "${!rep[@]}"
}
declare -A W_REP=()
while IFS= read -r f; do W_REP[$f]=1; done < <(derive_reporters "${W_SOURCES[@]}")
W_REP_RE="(^|[^A-Za-z0-9_])($(alt "${!W_REP[@]}"))[[:blank:]](.*)$"
# Variables that hold the profile value: in the runner, profile (from envvar), DC_AWS_PROFILE
# (read by dc_awsj), AWS_PROFILE, and the indirect ${!profile_var} and ${!name} (envvar's lookup);
# in the runner and experiment-common.sh also val (envvar's copy, er_masked_lines' value argument).
# shellcheck disable=SC2016 # an ERE, not an expansion
PROFILE_RE='\$(\{!?)?(profile|DC_AWS_PROFILE|AWS_PROFILE)([^A-Za-z0-9_]|$)|\$\{!(profile_var|name)([^A-Za-z0-9_]|$)'
VAL_RE="$PROFILE_RE"'|\$\{?val([^A-Za-z0-9_]|$)'
# The one legitimate use of val by a reporter: envvar returns the value on its stdout to a command
# substitution ('profile="$(envvar ...)"'). It is exempt only as this exact logical line inside
# envvar; the tests below pin that the exemption exists exactly once and where.
# shellcheck disable=SC2016 # shell text, not an expansion
W_EXEMPT_LINE="  printf '%s' \"\$val\""
# leak_scan <file> <value ERE>: prints '<file>:<line>: <logical line>' for every code line that
# calls a reporter with an argument expanding <value ERE>, except the envvar return line of the
# runner.
leak_scan() {
  local num line
  while IFS=$'\t' read -r num line; do
    [[ ! "$line" =~ ^[[:blank:]]*# ]] || continue
    if [ "$1" = "$RUNNER" ] && [ "$line" = "$W_EXEMPT_LINE" ]; then continue; fi
    if [[ "$line" =~ $W_REP_RE ]] && [[ "${BASH_REMATCH[3]}" =~ $2 ]]; then printf '%s:%s: %s\n' "${1##*/}" "$num" "$line"; fi
  done < <(logical_lines "$1")
}
# The derivation finds the reporters the runner uses (and not the masker, which prints only
# masked lines).
missing_rep=()
for f in sc_note sc_warn sc_die sc_step dc_step dc_ok dc_fail fail_line step refuse add_failure sc_match sc_uint sc_decimal envvar er_profile_var_problem; do
  [ -n "${W_REP[$f]:-}" ] || missing_rep+=("$f")
done
if [ "${#missing_rep[@]}" = 0 ]; then pass "W the derived reporter set holds every reporter the runner uses"; else flunk "W the derived reporter set holds every reporter the runner uses" "missing: ${missing_rep[*]}"; fi
if [ -z "${W_REP[er_masked_lines]:-}" ]; then pass "W er_masked_lines is not a reporter of its value argument"; else flunk "W er_masked_lines is not a reporter of its value argument" "it passes an argument to a reporter"; fi
# The scanner itself, on known leaking and known safe lines.
W_FIX="$work/w-fixtures"
mkdir -p "$W_FIX"
leak_case() { # <name> <want: leak|clean> <file text> [value ERE, default PROFILE_RE]
  printf '%s' "$3" > "$W_FIX/case.sh"
  local got
  got="$(leak_scan "$W_FIX/case.sh" "${4:-$PROFILE_RE}")"
  if [ "$2" = leak ]; then
    if [ -n "$got" ]; then pass "W scanner flags: $1"; else flunk "W scanner flags: $1" "not flagged"; fi
  else
    if [ -z "$got" ]; then pass "W scanner allows: $1"; else flunk "W scanner allows: $1" "$(one_line "$got")"; fi
  fi
}
# shellcheck disable=SC2016 # the fixtures are shell text, not expansions
{
  leak_case 'sc_note "using $DC_AWS_PROFILE"' leak 'sc_note "using $DC_AWS_PROFILE"
'
  leak_case '${DC_AWS_PROFILE} in dc_ok' leak 'dc_ok "SEAL as ${DC_AWS_PROFILE}"
'
  leak_case '$profile on a continuation line' leak 'refuse 2 \
  "sts get-caller-identity failed for $profile"
'
  leak_case '${profile} in printf' leak 'printf "%s\n" "${profile}" >&2
'
  leak_case '${!profile_var} (indirect value)' leak 'sc_warn "profile ${!profile_var} rejected"
'
  leak_case 'sc_match prints its value argument' leak '[ -z "$x" ] || sc_match AWS_PROFILE "$profile" "^x$" "a name"
'
  leak_case '$AWS_PROFILE in fail_line' leak 'fail_line 2 "bad $AWS_PROFILE"
'
  leak_case 'the variable name only' clean 'refuse 2 "the profile variable $profile_var has unexpected characters"
'
  leak_case 'a test before the reporter' clean '[[ "$profile" =~ ^[A-Za-z0-9._-]+$ ]] || refuse 2 "named by $profile_var"
'
  leak_case 'an assignment' clean 'DC_AWS_PROFILE="$profile"
'
  leak_case 'the masker call' clean 'er_masked_lines "$work/sts.err" "$profile" "$profile_var" 5
'
  leak_case 'a comment' clean '  # sc_note "using $profile"
'
  leak_case 'code after a comment that ends in a backslash' leak '# see sts \
sc_note "using $profile"
'
  leak_case '$val in a refusal (runner scan)' leak '  [ -n "$val" ] || refuse 2 "variable $name holds '"'"'$val'"'"'"
' "$VAL_RE"
  leak_case '${!name} (envvar lookup) in a refusal' leak '  refuse 2 "variable $name holds '"'"'${!name}'"'"'"
'
  leak_case 'the envvar return line outside the runner' leak "$W_EXEMPT_LINE
" "$VAL_RE"
}
# The reporter derivation reads functions on the same logical lines: a function defined after a
# comment that ends in a backslash is still found.
printf '%s\n' '# a helper \' 'myrep() { printf '"'"'%s\n'"'"' "$1"; }' > "$W_FIX/derive.sh"
if derive_reporters "$W_FIX/derive.sh" | grep -qx myrep; then pass "W derivation finds a reporter defined after a comment that ends in a backslash"; else flunk "W derivation finds a reporter defined after a comment that ends in a backslash" "myrep not derived"; fi
# The exemption is pinned: the exact line occurs once in the runner, and it is in envvar.
n_exempt="$(logical_lines "$RUNNER" | cut -f2- | grep -cxF "$W_EXEMPT_LINE" || true)"
expect_eq "W the envvar return exemption matches exactly one runner line" "$n_exempt" 1
expect_eq "W the exempt line is in envvar" "$(fn_bodies "$RUNNER" | grep -xF "$(printf 'envvar\t%s' "$W_EXEMPT_LINE")" | cut -f1)" envvar
leaks="$(leak_scan "$RUNNER" "$VAL_RE"; leak_scan "$LIB/experiment-common.sh" "$VAL_RE"
  leak_scan "$LIB/deploy-common.sh" "$PROFILE_RE"; leak_scan "$LIB/pipeline-common.sh" "$PROFILE_RE")"
if [ -z "$leaks" ]; then pass "W no message prints the profile value"; else flunk "W no message prints the profile value" "$(one_line "$leaks")"; fi
in_order "the live counters file is in the driver's own directory" \
  '^driver_dir="\$\(er_driver_dir "\$work"\)"$' '^counters_live="\$driver_dir/[A-Za-z0-9._-]+"$' '^SC_EXP_COUNTERS_FILE="\$counters_live"$'
n_live="$(grep -cE '^[[:blank:]]*counters_live=' "$RUNNER" || true)"
expect_eq "W counters_live is assigned once at EXECUTE (plus its empty initial value)" "$n_live" 2
in_order "the counters are copied once, after the driver exited" \
  '^wait "\$driver_pid"$' '^er_finish_counters "\$counters_live" "\$counters" ' '^counters_attempted="\$ER_COUNTERS_ATTEMPTED"$' \
  '^IFS="\$ER_US" read -r exec_rc outcome_reason exec_failure < <\(er_execute_outcome '
n_copy="$(grep -cE '>[[:blank:]]*"\$counters"|cp .*"\$counters"|er_finish_counters ' "$RUNNER" || true)"
expect_eq "W raw/counters.json is written in one place only" "$n_copy" 1
in_order "on_exit adds the abort note only from the attempted flag" \
  '^on_exit\(\) \{$' 'uncopied_note="\$\(er_uncopied_counters_note "\$counters_attempted" "\$counters_live"\)"$' '^trap on_exit EXIT$'
if grep -qE 'counters_copied' "$RUNNER"; then flunk "W the runner no longer keys the abort note on a copy success flag" "counters_copied is still used"; else pass "W the runner no longer keys the abort note on a copy success flag"; fi

# ------------------------------------------------------------------ M: the caller's git environment
# Decoy repositories stand in for "the caller's repository"; the real repository is never used.
# decoy <dir>: a repository with one commit (so it has an index, a branch ref, and HEAD).
decoy() {
  mkdir -p "$1"
  git -C "$1" init -q
  git -C "$1" config commit.gpgsign false
  printf 'decoy\n' > "$1/file"
  git -C "$1" add file
  git -C "$1" commit -qm decoy
}
# fingerprint <dir>: path and sha256 of the decoy's config, index, HEAD, packed-refs, every ref,
# and every file of its object store (loose objects, packs, info/alternates).
fingerprint() {
  (
    cd "$1/.git"
    { printf '%s\n' config index HEAD; [ ! -f packed-refs ] || echo packed-refs; find refs objects -type f; } | LC_ALL=C sort |
      while IFS= read -r f; do printf '%s %s\n' "$f" "$(sha256sum < "$f" | cut -d' ' -f1)"; done
  )
}
# lib_files <repo>: the tracked files of a throwaway repository, one line.
lib_files() { git -C "$1" ls-files | LC_ALL=C sort | tr '\n' ' '; }
WANT_FILES="scripts/lib/deploy-common.sh scripts/lib/experiment-common.sh scripts/lib/pipeline-common.sh "
# An XDG_CONFIG_HOME whose git/ignore would hide every library from 'git add -A'.
mkdir -p "$work/xdg/git"
printf '*.sh\n' > "$work/xdg/git/ignore"

DECOY1="$work/decoy1"
decoy "$DECOY1"
fp1="$(fingerprint "$DECOY1")"
rc=0
m_out="$(GIT_DIR="$DECOY1/.git" GIT_INDEX_FILE="$DECOY1/.git/index" bash "$HERE/run-tests.sh" --mkrepo-only "$work/m1" 2>&1)" || rc=$?
expect_eq "M the suite's mkrepo under GIT_DIR and GIT_INDEX_FILE of a decoy succeeds" "rc=$rc $(one_line "$m_out")" "rc=0 "
expect_eq "M GIT_DIR and GIT_INDEX_FILE: the decoy's config, index, refs and HEAD are byte-identical" "$(fingerprint "$DECOY1")" "$fp1"
expect_eq "M GIT_DIR and GIT_INDEX_FILE: the throwaway repository got the libraries" "$(lib_files "$work/m1")" "$WANT_FILES"
expect_eq "M GIT_DIR and GIT_INDEX_FILE: the throwaway repository has its own single commit" "$(git -C "$work/m1" rev-list --count HEAD)" 1

# The branch an isolated 'git init' chooses here (git's built-in default, as no configuration is read).
mkrepo "$work/m0" > /dev/null 2>&1
DEFAULT_BRANCH="$(git -C "$work/m0" symbolic-ref --short HEAD)"
# decoy_with_lib <dir>: a decoy that also holds a copy of deploy-common.sh, so its object store has
# the very blob a throwaway repository writes (an alternate object store would then supply it).
decoy_with_lib() {
  decoy "$1"
  cp -- "$LIB/deploy-common.sh" "$1/lib-copy"
  git -C "$1" add lib-copy
  git -C "$1" commit -qm lib-copy
}
DECOY2="$work/decoy2"
decoy_with_lib "$DECOY2"
fp2="$(fingerprint "$DECOY2")"
rc=0
m_out="$(GIT_DIR="$DECOY2/.git" GIT_INDEX_FILE="$DECOY2/.git/index" GIT_WORK_TREE="$DECOY2" \
  GIT_OBJECT_DIRECTORY="$DECOY2/.git/objects" GIT_ALTERNATE_OBJECT_DIRECTORIES="$DECOY2/.git/objects" \
  GIT_COMMON_DIR="$DECOY2/.git" GIT_NAMESPACE=decoy GIT_CEILING_DIRECTORIES=/nonexistent \
  GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=init.defaultBranch GIT_CONFIG_VALUE_0=decoyb XDG_CONFIG_HOME="$work/xdg" \
  bash "$HERE/run-tests.sh" --mkrepo-only "$work/m2" 2>&1)" || rc=$?
expect_eq "M all repository-location variables and XDG_CONFIG_HOME set: mkrepo succeeds" "rc=$rc $(one_line "$m_out")" "rc=0 "
expect_eq "M all repository-location variables set: the decoy (object store included) is byte-identical" "$(fingerprint "$DECOY2")" "$fp2"
expect_eq "M XDG_CONFIG_HOME's git/ignore is not applied: every library is tracked" "$(lib_files "$work/m2")" "$WANT_FILES"
expect_eq "M the throwaway repository's history is in its own object store" "$(git -C "$work/m2" rev-list --count HEAD 2>&1)" 1
rc=0
m_out="$(git -C "$work/m2" fsck --no-dangling 2>&1)" || rc=$?
expect_eq "M the throwaway repository's object store is complete without alternates" "rc=$rc $(one_line "$m_out")" "rc=0 "
expect_eq "M the isolated default branch is not the injected one" "$([ "$DEFAULT_BRANCH" != decoyb ] && echo distinct)" distinct
expect_eq "M GIT_CONFIG_COUNT is not applied: the branch is git's default, not init.defaultBranch=decoyb" "$(git -C "$work/m2" symbolic-ref --short HEAD 2>&1)" "$DEFAULT_BRANCH"

# Controls: without the isolation the same environment does reach git (the tests above are not vacuous).
DECOY3="$work/decoy3"
decoy "$DECOY3"
fp3="$(fingerprint "$DECOY3")"
(export GIT_DIR="$DECOY3/.git" GIT_INDEX_FILE="$DECOY3/.git/index"; mkrepo "$work/m3") > /dev/null 2>&1 || true
if [ "$(fingerprint "$DECOY3")" != "$fp3" ]; then pass "M control: an unisolated mkrepo under GIT_DIR changes the decoy"; else flunk "M control: an unisolated mkrepo under GIT_DIR changes the decoy" "the decoy is unchanged"; fi
(export XDG_CONFIG_HOME="$work/xdg"; mkrepo "$work/m4") > /dev/null 2>&1 || true
if [ "$(lib_files "$work/m4" 2> /dev/null || true)" != "$WANT_FILES" ]; then pass "M control: an unisolated XDG_CONFIG_HOME hides the libraries"; else flunk "M control: an unisolated XDG_CONFIG_HOME hides the libraries" "all libraries were tracked"; fi
(export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=init.defaultBranch GIT_CONFIG_VALUE_0=decoyb; mkrepo "$work/m5") > /dev/null 2>&1 || true
expect_eq "M control: an unisolated GIT_CONFIG_COUNT sets the branch" "$(git -C "$work/m5" symbolic-ref --short HEAD 2>&1)" decoyb
DECOY6="$work/decoy6"
decoy_with_lib "$DECOY6"
fp6="$(fingerprint "$DECOY6")"
(export GIT_OBJECT_DIRECTORY="$DECOY6/.git/objects"; mkrepo "$work/m6") > /dev/null 2>&1 || true
if [ "$(fingerprint "$DECOY6")" != "$fp6" ]; then pass "M control: an unisolated GIT_OBJECT_DIRECTORY writes into the decoy's object store"; else flunk "M control: an unisolated GIT_OBJECT_DIRECTORY writes into the decoy's object store" "the decoy is unchanged"; fi
(export GIT_ALTERNATE_OBJECT_DIRECTORIES="$DECOY6/.git/objects"; mkrepo "$work/m7") > /dev/null 2>&1 || true
if git -C "$work/m7" fsck --no-dangling > /dev/null 2>&1; then flunk "M control: an unisolated GIT_ALTERNATE_OBJECT_DIRECTORIES leaves the throwaway store incomplete" "fsck passed"; else pass "M control: an unisolated GIT_ALTERNATE_OBJECT_DIRECTORIES leaves the throwaway store incomplete"; fi
expect_has "M the internal mode refuses other arguments" "$(bash "$HERE/run-tests.sh" --bogus 2>&1 || true)" "unexpected arguments"

printf 'DONE status=%s passed=%s failed=%s\n' "$([ "$failed" = 0 ] && echo PASSED || echo FAILED)" "$passed" "$failed"
[ "$failed" = 0 ]
