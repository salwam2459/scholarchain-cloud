#!/usr/bin/env bash
# run-tests.sh - AWS-free regression tests of the scripts/** gate and experiment-runner helpers.
#
# Owner: infra-engineer (scripts/**). Called by scripts/check.sh (gate SCRIPTS-TESTS); any agent
#   allowed to run check.sh may run it directly. It EXECUTES NO script under scripts/: it copies
#   scripts/lib/{pipeline,deploy,experiment}-common.sh into throwaway git repositories under
#   mktemp -d and sources those copies in subshells, and it reads scripts/run-experiment.sh,
#   scripts/run-bounded-pipeline.sh, and scripts/archive-evidence.sh as text only (static wiring
#   checks). No AWS, no credentials, no network, no sbt, no Terraform.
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
#      (envvar's return of the value to a command substitution) is pinned. The same leak scan
#      covers scripts/run-bounded-pipeline.sh and scripts/archive-evidence.sh (read as text only).
#   E  Phase 15: env:NAME[/suffix] references in run configurations (sc_load_config,
#      sc_cfg_env_note, sc_write_cfg_env: resolution, refusals of malformed env: values and of
#      secret-looking names, deferral, no value printed), the resolved-values digest and its
#      approval check (canonical form, AWS_PROFILE excluded, missing, malformed, mismatched, and
#      changed-environment refusals, the empty list), sc_evidence_root, sc_mask_value, and the
#      committed Experiment A run configurations (no literal account, bucket, profile, home path,
#      or user name in values or comments; decided bounds; Hadoop inputs equal to
#      hadoop-smoke.example.conf; Spark inputs of the human decision, WO-15-EA-I5: export
#      e7ca4a95 with the er-v2 decisions er-exp-a-20261121T223026Z and the remapped benchmarks;
#      no value names a superseded run). WO-15-EA-I-R2: an inherited or stray SC_CFG_DEFER_ENV never defers a
#      key (and every runner resets it before sc_load_config); sc_cfg_arg validation (newline,
#      space, env:, per-key form) and --cluster-id and --run-id in the digest (a changed value
#      refuses); env:AWS_PROFILE and the profile's variable only for the AWS_PROFILE key;
#      dc_awsj stderr masking against a stub aws (and archive-evidence.sh turns it on); and the
#      strict static check of the Spark job file that exp-a-spark.course.conf names, with
#      mutation controls
#   G  Phase 15: dc_cw_export_dimension against a stub dc_awsj (exact JobFlowId selection, bound,
#      refusal before any call, read-only calls), a control showing the scholarchain-<env> filter
#      misses EMR metrics, dc_emr_cluster_ids (CRLF run summaries, de-duplication, the 8-ID
#      refusal, no AWS), and the order of archive-evidence.sh (bound before any CloudWatch call)
#   P  Phase 15: static wiring of scripts/run-bounded-pipeline.sh (read as text, never executed):
#      the digest gate, sc_cfg_env_note, profile masking in awsc (the only AWS CLI call),
#      sc_write_cfg_env and the resolved list in the evidence, and sc_evidence_root; each check
#      has a mutation control (the check fails on a copy with the wiring removed)
#   V  WO-15-EA-R4: sc_emr_instance_count, sc_aws_out, and sc_s3_ls against a stub aws that
#      rejects 'emr list-instance-groups' like aws-cli/2.39.6 (invalid choice, rc 252) and answers
#      describe-cluster with Cluster.InstanceGroups rows: counting, the 2..max bound, the type
#      allowlist, explicit refusal of empty or missing instance groups and of malformed rows, a
#      failing call refused with the CLI's own error text (never 0), the empty-prefix rule of
#      s3 ls; a control running the pre-repair loop shows the stub reproduces "0 instances"; and
#      static checks that the runner has no list-instance-groups call and no process substitution
#   J  WO-15-EA-R5: the steps.json of both arms built by sc_emr_steps_json in the flattened form
#      that 'aws emr add-steps --steps' accepts (aws-cli/2.39.6 rejected the nested HadoopJarStep
#      API shape): exactly the accepted keys, Type CUSTOM_JAR, Jar command-runner.jar, Name and
#      Args equal to an independent jq -R expectation; controls run the pre-repair builder (refused,
#      same Args) and one mutation per rule; static checks of the runner's two call sites.
#      WO-15-EA-I5: steps 1 and 2 (the on-cluster aws s3 cp fetches) run under
#      'timeout --kill-after=10s <AWS_CLI_TIMEOUT_SECONDS>s' (R-P13-SH-AWS-TIMEOUT); step 3 is
#      byte-identical to an independently built golden line; a fetch timeout that is not a
#      positive whole number is refused; the runner passes its validated cli_timeout
#   T  WO-15-EA-R6: the Spark arm's hadoop-export staging spec (SC_SPARK_HADOOP_EXPORT_SPECS)
#      equals the tables CollaborationPipeline reads, derived from modules/spark (read as text
#      only): the manifest, seven required tables, and author-affiliations as dir: (required, a
#      human decision); a fixture export collected with sc_collect_tree stages
#      export/author-affiliations and includes it in the tree digest, an export without it is
#      refused in both strict modes; controls run the pre-repair spec and an optdir: spec
#   B  WO-15-EB-3: the EMR capacity timeline (sc_capacity_*) against a stub aws (CRLF rows, a Spot
#      task group, list-instances in three pages, failures that name a profile the awsc-like
#      wrapper masks) and a fake clock: off without CAPACITY_TIMELINE=1 (exp-a's committed file;
#      every function inert, no call, no file); key validation, defaults, ceilings, and the window
#      ending 300 s before the idle termination; exp-a's file checksum and resolved digest equal
#      their pre-change values, and exp-b resolves to the same digest and differs from exp-a only
#      in HADOOP_CONF_XML and the CAPACITY_* keys; the wait-loop snapshots and the post-run window
#      are bounded (count, end time, stop flag); list-instances pagination is complete (every
#      NextToken followed, every page saved, repeated or endless tokens refused); a CLI failure
#      refuses with the masked error and writes no row, and after submission is recorded, not
#      fatal, and makes the record incomplete; static wiring of the runner with mutation controls
#   M  isolation from the caller's git environment: GIT_DIR, GIT_INDEX_FILE, the object-store
#      variables, GIT_CONFIG_COUNT and the other GIT_* variables, and XDG_CONFIG_HOME, never reach
#      the throwaway repositories (decoy repositories, object stores included, stay byte-identical;
#      the throwaway history and objects are its own; controls show each hazard is real)
#   Q  WO-15-AE-JQ: jq 1.6 compatibility of every literal jq program in scripts/*.sh and
#      scripts/lib/*.sh, listed by scripts/tests/jq-programs.awk (read as text): no jq variable or
#      --arg/--argjson/--slurpfile/--rawfile binding named after a jq 1.6 keyword (the reported
#      '$label' failure), no bare or shorthand keyword object key, every object key of
#      archive-evidence.sh quoted; every literal program compiled by the installed jq; controls
#      run the rules on a mutated pre-repair copy, and on jq-1.6 the pre-repair INDEX.json program
#      is refused with the reported error
# Not covered here (needs AWS, or executing run-experiment.sh, which only experiment-engineer may
#   do): the sts, ECS, EMR, S3, and CloudWatch calls; the real AWS CLI stderr text; the trap
#   sequence of a live run (on_signal, on_exit, write_final_record, seal_run) end to end.
#
# Requires: bash 4+, git, jq 1.6+, awk, GNU coreutils (mktemp, sha256sum, stat, cmp, head, seq,
#   timeout). The user's git configuration is not read (GIT_CONFIG_NOSYSTEM, GIT_CONFIG_GLOBAL, HOME), so the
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
PIPE_RUNNER="$SCRIPTS/run-bounded-pipeline.sh"
ARCHIVER="$SCRIPTS/archive-evidence.sh"

[ "${BASH_VERSINFO[0]}" -ge 4 ] || { printf 'REFUSED [scripts-tests] bash 4 or later is required\n' >&2; exit 2; }
for t in git jq mktemp sha256sum stat cmp head seq awk timeout; do
  command -v "$t" > /dev/null 2>&1 || { printf 'REFUSED [scripts-tests] %s is not installed\n' "$t" >&2; exit 2; }
done
for f in "$LIB/pipeline-common.sh" "$LIB/deploy-common.sh" "$LIB/experiment-common.sh" "$RUNNER" "$PIPE_RUNNER" "$ARCHIVER"; do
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
# Phase 15 (WO-15-EA-I-R1): the same scan over run-bounded-pipeline.sh, with the reporters it
# defines itself added to the derivation. Its profile variables are profile (the value) and the
# mask copy profile_mask, which only the masker receives.
declare -A P_REP=()
while IFS= read -r f; do P_REP[$f]=1; done < <(derive_reporters "$PIPE_RUNNER" "$LIB/pipeline-common.sh")
P_REP_RE="(^|[^A-Za-z0-9_])($(alt "${!P_REP[@]}" "${!W_REP[@]}"))[[:blank:]](.*)$"
# shellcheck disable=SC2016 # an ERE, not an expansion
P_PROFILE_RE='\$(\{!?)?(profile|profile_mask|DC_AWS_PROFILE|AWS_PROFILE)([^A-Za-z0-9_]|$)'
p_leak_scan() { # <file>: like leak_scan, with the pipeline runner's reporter set
  local num line
  while IFS=$'\t' read -r num line; do
    [[ ! "$line" =~ ^[[:blank:]]*# ]] || continue
    if [[ "$line" =~ $P_REP_RE ]] && [[ "${BASH_REMATCH[3]}" =~ $P_PROFILE_RE ]]; then printf '%s:%s: %s\n' "${1##*/}" "$num" "$line"; fi
  done < <(logical_lines "$1")
}
leaks="$(p_leak_scan "$PIPE_RUNNER")"
if [ -z "$leaks" ]; then pass "W run-bounded-pipeline.sh: no message prints the profile value"; else flunk "W run-bounded-pipeline.sh: no message prints the profile value" "$(one_line "$leaks")"; fi
if [ -z "${P_REP[sc_mask_value]:-}" ]; then pass "W sc_mask_value is not a reporter of its value argument"; else flunk "W sc_mask_value is not a reporter of its value argument" "it passes an argument to a reporter"; fi
# Control: the scan flags the refusal the runner had before this repair (sc_match prints its value).
printf '%s\n' '[ -z "$profile" ] || sc_match AWS_PROFILE "$profile" '"'"'^[A-Za-z0-9._-]+$'"'"' "a profile name"' > "$W_FIX/p-leak.sh"
if [ -n "$(p_leak_scan "$W_FIX/p-leak.sh")" ]; then pass "W control: the pipeline scan flags sc_match of the profile value"; else flunk "W control: the pipeline scan flags sc_match of the profile value" "not flagged"; fi
# WO-15-EA-I-R2 finding 4: the same scan over archive-evidence.sh (read as text only) and the
# library it sources, with the reporters archive-evidence.sh defines added. Its profile variables
# are AWS_PROFILE (the value), DC_AWS_PROFILE, and the mask copy DC_AWS_MASK_VALUE, which only
# the masker (sc_mask_value inside dc_awsj) receives.
declare -A A_REP=()
while IFS= read -r f; do A_REP[$f]=1; done < <(derive_reporters "$ARCHIVER" "$LIB/pipeline-common.sh" "$LIB/deploy-common.sh")
A_REP_RE="(^|[^A-Za-z0-9_])($(alt "${!A_REP[@]}" "${!W_REP[@]}"))[[:blank:]](.*)$"
# shellcheck disable=SC2016 # an ERE, not an expansion
A_PROFILE_RE='\$(\{!?)?(profile|DC_AWS_PROFILE|DC_AWS_MASK_VALUE|AWS_PROFILE)([^A-Za-z0-9_]|$)'
a_leak_scan() { # <file>: like leak_scan, with the archiver's reporter set and profile variables
  local num line
  while IFS=$'\t' read -r num line; do
    [[ ! "$line" =~ ^[[:blank:]]*# ]] || continue
    if [[ "$line" =~ $A_REP_RE ]] && [[ "${BASH_REMATCH[3]}" =~ $A_PROFILE_RE ]]; then printf '%s:%s: %s\n' "${1##*/}" "$num" "$line"; fi
  done < <(logical_lines "$1")
}
leaks="$(a_leak_scan "$ARCHIVER"; a_leak_scan "$LIB/deploy-common.sh")"
if [ -z "$leaks" ]; then pass "W archive-evidence.sh: no message prints the profile value"; else flunk "W archive-evidence.sh: no message prints the profile value" "$(one_line "$leaks")"; fi
missing_rep=()
for f in check_src add_index copy_dir sc_die dc_fail; do [ -n "${A_REP[$f]:-}" ] || missing_rep+=("$f"); done
if [ "${#missing_rep[@]}" = 0 ]; then pass "W the archiver's derived reporter set holds its own reporters"; else flunk "W the archiver's derived reporter set holds its own reporters" "missing: ${missing_rep[*]}"; fi
if [ -z "${A_REP[dc_awsj]:-}" ]; then pass "W dc_awsj is not a reporter of its arguments"; else flunk "W dc_awsj is not a reporter of its arguments" "it passes an argument to a reporter"; fi
# Controls: the scan flags a message with the mask copy and one with the profile in the archiver's own helper.
printf '%s\n' 'sc_note "masking $DC_AWS_MASK_VALUE"' 'check_src "$AWS_PROFILE" 1' > "$W_FIX/a-leak.sh"
expect_eq "W control: the archiver scan flags the mask copy and \$AWS_PROFILE in check_src" "$(a_leak_scan "$W_FIX/a-leak.sh" | grep -c .)" 2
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

# ------------------------------------------------------------------ E: env: references in run configurations
# sc_load_config resolves 'env:NAME[/suffix]' (Phase 15, WO-15-EA-I). Each case loads a small
# configuration in a subshell and prints 'rc=<n> <stdout or stderr>'.
E="$work/e"
mkdir -p "$E"
# load_cfg <file> <printed expression> [VAR=value...]: loads <file> with the given environment.
load_cfg() {
  local f="$1" expr="$2"
  shift 2
  load_cfg_pre "$f" true "$expr" "$@"
}
# load_cfg_pre <file> <expression run after sourcing, before sc_load_config> <printed expression>
# [VAR=value...]: as load_cfg; the first expression stands in for the runner's argument handling
# (sc_cfg_arg) between sourcing the library and reading the configuration.
load_cfg_pre() {
  local f="$1" pre="$2" expr="$3"
  shift 3
  local out rc=0
  out="$(env -i PATH="$PATH" HOME="$HOME" "$@" bash -c '
    set -euo pipefail
    SC_TAG="[t]"
    . "$1/scripts/lib/pipeline-common.sh"
    eval "$4"
    sc_load_config "$2"
    eval "$3"' _ "$BASE" "$f" "$expr" "$pre" 2>&1)" || rc=$?
  # One line, not truncated (one_line cuts at 300 characters; some records here are longer).
  printf 'rc=%s %s' "$rc" "$(printf '%s' "$out" | tr '\r\n' '  ')"
}
printf 'AWS_REGION=us-east-1\nEXPECTED_ACCOUNT_ID=env:SCHOLARCHAIN_EXPECTED_ACCOUNT_ID\nRAW_S3_URI=env:SCHOLARCHAIN_RAW_BUCKET_URI/scholarchain/dev/raw\nAWS_PROFILE=env:AWS_PROFILE\n' > "$E/good.conf"
expect_eq "E a literal value is unchanged" "$(load_cfg "$E/good.conf" 'printf %s "${SC_CFG[AWS_REGION]}"' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "rc=0 us-east-1"
expect_eq "E env:NAME is replaced by the variable's value" "$(load_cfg "$E/good.conf" 'printf %s "${SC_CFG[EXPECTED_ACCOUNT_ID]}"' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "rc=0 123456789012"
expect_eq "E env:NAME/suffix appends the literal suffix" "$(load_cfg "$E/good.conf" 'printf %s "${SC_CFG[RAW_S3_URI]}"' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "rc=0 s3://raw-b/scholarchain/dev/raw"
expect_eq "E the source variable of every env: key is recorded" "$(load_cfg "$E/good.conf" 'for k in $(printf "%s\n" "${!SC_CFG_ENV[@]}" | LC_ALL=C sort); do printf "%s<-%s;" "$k" "${SC_CFG_ENV[$k]}"; done' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "rc=0 AWS_PROFILE<-AWS_PROFILE;EXPECTED_ACCOUNT_ID<-SCHOLARCHAIN_EXPECTED_ACCOUNT_ID;RAW_S3_URI<-SCHOLARCHAIN_RAW_BUCKET_URI;"
got="$(load_cfg "$E/good.conf" 'sc_cfg_env_note' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=secret-profile-x)"
expect_has "E sc_cfg_env_note names the variable" "$got" "config EXPECTED_ACCOUNT_ID <- environment variable SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
if [[ "$got" == *123456789012* || "$got" == *secret-profile-x* ]]; then flunk "E sc_cfg_env_note prints names only, never values" "$got"; else pass "E sc_cfg_env_note prints names only, never values"; fi
got="$(load_cfg "$E/good.conf" 'sc_write_cfg_env "${2%/*}/env.txt" /tmp/ev; cat "${2%/*}/env.txt"; rm -f "${2%/*}/env.txt"' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=secret-profile-x)"
expect_has "E sc_write_cfg_env records the resolved value for the evidence" "$got" "EXPECTED_ACCOUNT_ID=SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012"
expect_has "E sc_write_cfg_env records AWS_PROFILE by name only" "$got" "AWS_PROFILE=AWS_PROFILE=<not recorded>"
if [[ "$got" == *secret-profile-x* ]]; then flunk "E sc_write_cfg_env never writes the profile value" "$got"; else pass "E sc_write_cfg_env never writes the profile value"; fi
expect_has "E an unset variable refuses" "$(load_cfg "$E/good.conf" 'true' SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "rc=2 ==> [t] REFUSED: $E/good.conf:2: EXPECTED_ACCOUNT_ID refers to environment variable SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, which is not set or empty"
expect_has "E an empty variable refuses" "$(load_cfg "$E/good.conf" 'true' SCHOLARCHAIN_EXPECTED_ACCOUNT_ID= SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b AWS_PROFILE=p1)" "which is not set or empty"
printf 'AWS_REGION=env:HOME\n' > "$E/other.conf"
expect_has "E a variable outside SCHOLARCHAIN_* and AWS_PROFILE refuses" "$(load_cfg "$E/other.conf" 'true')" "rc=2 ==> [t] REFUSED: $E/other.conf:1: AWS_REGION refers to env:HOME; only SCHOLARCHAIN_* variables and AWS_PROFILE may be referenced"
printf 'AWS_REGION=env:SCHOLARCHAIN_API_TOKEN\n' > "$E/secret.conf"
got="$(load_cfg "$E/secret.conf" 'true' SCHOLARCHAIN_API_TOKEN=tok-do-not-print)"
expect_has "E a secret-looking variable name refuses" "$got" "whose name looks secret"
if [[ "$got" == *tok-do-not-print* ]]; then flunk "E the secret-looking refusal never prints the value" "$got"; else pass "E the secret-looking refusal never prints the value"; fi
printf 'AWS_REGION=env:SCHOLARCHAIN_REGION\n' > "$E/bad.conf"
got="$(load_cfg "$E/bad.conf" 'true' 'SCHOLARCHAIN_REGION=us-east-1;rm -rf x')"
expect_has "E a resolved value with unsafe characters refuses" "$got" "rc=2 ==> [t] REFUSED: $E/bad.conf:1: AWS_REGION resolved from environment variable SCHOLARCHAIN_REGION has characters outside"
if [[ "$got" == *"rm -rf"* ]]; then flunk "E the unsafe-value refusal never prints the value" "$got"; else pass "E the unsafe-value refusal never prints the value"; fi
expect_has "E a nested env: reference refuses" "$(load_cfg "$E/bad.conf" 'true' SCHOLARCHAIN_REGION=env:SCHOLARCHAIN_OTHER)" "holds another env: reference (no nesting)"
printf 'AWS_REGION=xenv:SCHOLARCHAIN_REGION\n' > "$E/lit.conf"
expect_eq "E only a value starting with env: is a reference" "$(load_cfg "$E/lit.conf" 'printf %s "${SC_CFG[AWS_REGION]}"' SCHOLARCHAIN_REGION=zz)" "rc=0 xenv:SCHOLARCHAIN_REGION"
# A value that starts with env: but is not a well-formed reference is refused, never kept literally.
n_case=0
for v in 'env:' 'env:scholarchain_region' 'env:1SCHOLARCHAIN' 'env:SCHOLARCHAIN_REGION:x' 'env:SCHOLARCHAIN-REGION' 'env:/x'; do
  n_case=$((n_case + 1))
  printf 'AWS_REGION=%s\n' "$v" > "$E/malformed-$n_case.conf"
  expect_has "E malformed reference '$v' refuses" "$(load_cfg "$E/malformed-$n_case.conf" 'printf "kept=%s" "${SC_CFG[AWS_REGION]}"' SCHOLARCHAIN_REGION=zz)" "rc=2 ==> [t] REFUSED: $E/malformed-$n_case.conf:1: value of AWS_REGION starts with 'env:' but is not 'env:NAME' or 'env:NAME/suffix'"
done
# Secret-looking variable names (sc_env_name_secret): the R1 additions, and a superset of dc_sensitive_name.
for n in SCHOLARCHAIN_DB_PASS SCHOLARCHAIN_PASSPHRASE SCHOLARCHAIN_GH_PAT SCHOLARCHAIN_PAT SCHOLARCHAIN_PAT_X \
  SCHOLARCHAIN_PRIVATE_X SCHOLARCHAIN_TLS_CERT SCHOLARCHAIN_DB_PWD SCHOLARCHAIN_API_KEY SCHOLARCHAIN_SECRET_X \
  SCHOLARCHAIN_GH_TOKEN SCHOLARCHAIN_DB_PASSWORD SCHOLARCHAIN_CREDENTIALS SCHOLARCHAIN_SESSION_NAME SCHOLARCHAIN_MONKEY; do
  printf 'AWS_REGION=env:%s\n' "$n" > "$E/secret-name.conf"
  got="$(load_cfg "$E/secret-name.conf" 'true' "$n=value-do-not-print")"
  if [[ "$got" == *"whose name looks secret"* && "$got" != *value-do-not-print* ]]; then pass "E secret-looking name $n refuses without printing the value"; else flunk "E secret-looking name $n refuses without printing the value" "$got"; fi
done
# Superset: every (upper-case) name dc_sensitive_name refuses in group S is refused here too.
not_superset=()
for n in SCHOLARCHAIN_API_KEY SCHOLARCHAIN_SECRET_X SCHOLARCHAIN_GH_TOKEN SCHOLARCHAIN_DB_PASSWORD \
  SCHOLARCHAIN_CREDENTIALS SCHOLARCHAIN_SESSION_NAME SCHOLARCHAIN_MONKEY; do
  lib dc_sensitive_name "$n" || not_superset+=("$n(not refused by dc_sensitive_name)")
  lib sc_env_name_secret "$n" || not_superset+=("$n")
done
expect_eq "E sc_env_name_secret refuses every name dc_sensitive_name refuses" "${not_superset[*]:-}" ""
for n in SCHOLARCHAIN_LOCAL_PATH SCHOLARCHAIN_PATTERN_ROOT SCHOLARCHAIN_LOCAL_RUNS_ROOT SCHOLARCHAIN_EVIDENCE_ROOT; do
  printf 'AWS_REGION=env:%s\n' "$n" > "$E/ok-name.conf"
  expect_eq "E $n is not refused as secret (PAT only as a whole word)" "$(load_cfg "$E/ok-name.conf" 'printf %s "${SC_CFG[AWS_REGION]}"' "$n=ok")" "rc=0 ok"
done

# The resolved-values digest (CANONICAL FORM in pipeline-common.sh) and its approval check.
printf 'AWS_REGION=us-east-1\nAWS_PROFILE=env:AWS_PROFILE\nEXPECTED_ACCOUNT_ID=env:SCHOLARCHAIN_EXPECTED_ACCOUNT_ID\nRAW_S3_URI=env:SCHOLARCHAIN_RAW_BUCKET_URI/scholarchain/dev/raw\nEVIDENCE_ROOT=env:SCHOLARCHAIN_EVIDENCE_ROOT\nOUTPUT_S3_URI=s3://literal-b/x\n' > "$E/dig.conf"
DIG_ENV=(AWS_PROFILE=prof-a SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/ev)
want_lines='EVIDENCE_ROOT=/tmp/ev;EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=s3://raw-b/scholarchain/dev/raw;'
expect_eq "E the canonical list: env keys except AWS_PROFILE, KEY=value, byte order of KEY, literals excluded" \
  "$(load_cfg "$E/dig.conf" 'sc_resolved_lines | tr "\n" ";"' "${DIG_ENV[@]}")" "rc=0 $want_lines"
want_sha="$(printf 'EVIDENCE_ROOT=/tmp/ev\nEXPECTED_ACCOUNT_ID=123456789012\nRAW_S3_URI=s3://raw-b/scholarchain/dev/raw\n' | sha256sum | cut -c1-64)"
expect_eq "E the digest is the sha256 of the canonical list bytes (LF-terminated lines)" "$(load_cfg "$E/dig.conf" 'sc_resolved_sha256' "${DIG_ENV[@]}")" "rc=0 $want_sha"
expect_eq "E the digest leaves AWS_PROFILE out (another profile, same digest)" \
  "$(load_cfg "$E/dig.conf" 'sc_resolved_sha256' AWS_PROFILE=prof-b SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/ev)" "rc=0 $want_sha"
got="$(load_cfg "$E/dig.conf" 'sc_resolved_lines; sc_resolved_sha256' AWS_PROFILE=prof-secret-x SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/ev)"
if [[ "$got" == *prof-secret-x* ]]; then flunk "E the canonical list never holds the profile value" "$got"; else pass "E the canonical list never holds the profile value"; fi
expect_eq "E approval: the matching digest is accepted" "$(load_cfg "$E/dig.conf" "sc_check_resolved_approval $want_sha \"\$(sc_resolved_sha256)\" && echo accepted" "${DIG_ENV[@]}")" "rc=0 accepted"
expect_has "E approval: a missing digest refuses" "$(load_cfg "$E/dig.conf" 'sc_check_resolved_approval "" "$(sc_resolved_sha256)"; echo reached' "${DIG_ENV[@]}")" "rc=2 ==> [t] REFUSED: --execute needs --approved-resolved-sha256"
expect_has "E approval: a mismatched digest refuses" "$(load_cfg "$E/dig.conf" "sc_check_resolved_approval $OTHER \"\$(sc_resolved_sha256)\"; echo reached" "${DIG_ENV[@]}")" "rc=2 ==> [t] REFUSED: resolved-values sha256 $want_sha does not match --approved-resolved-sha256 $OTHER"
expect_has "E approval: a malformed digest refuses" "$(load_cfg "$E/dig.conf" "sc_check_resolved_approval $UPPER \"\$(sc_resolved_sha256)\"; echo reached" "${DIG_ENV[@]}")" "rc=2 ==> [t] REFUSED: --approved-resolved-sha256 must be 64 lowercase hex characters"
for changed in SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=210987654321 SCHOLARCHAIN_RAW_BUCKET_URI=s3://other-raw-b SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/ev2; do
  expect_has "E approval: a changed environment value ($changed) refuses the approved digest" \
    "$(load_cfg "$E/dig.conf" "sc_check_resolved_approval $want_sha \"\$(sc_resolved_sha256)\"; echo reached" "${DIG_ENV[@]}" "$changed")" "rc=2 ==> [t] REFUSED: resolved-values sha256 "
done
printf 'AWS_REGION=us-east-1\nAWS_PROFILE=env:AWS_PROFILE\n' > "$E/none.conf"
expect_eq "E no key resolved (AWS_PROFILE only): the empty list, digest of zero bytes" "$(load_cfg "$E/none.conf" 'printf "[%s] " "$(sc_resolved_lines)"; sc_resolved_sha256' AWS_PROFILE=p)" "rc=0 [] e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
# shellcheck disable=SC2016 # expanded inside the library subshell
expect_eq "E the empty-list digest constant equals sha256 of zero bytes" "$(lib eval 'printf %s "$SC_RESOLVED_EMPTY_SHA256"' 2>&1)" "$(printf '' | sha256sum | cut -c1-64)"
expect_has "E the empty-list digest is still required" "$(load_cfg "$E/none.conf" 'sc_check_resolved_approval "" "$(sc_resolved_sha256)"; echo reached' AWS_PROFILE=p)" "rc=2 ==> [t] REFUSED: --execute needs --approved-resolved-sha256"
# --evidence-root precedence: the deferred reference is not read (its variable may be unset), the
# argument joins the digest, and the evidence record names the root used. The deferral comes from
# sc_cfg_arg (as in run-bounded-pipeline.sh), never from the environment.
DEF_ENV=(AWS_PROFILE=prof-a SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b)
# shellcheck disable=SC2016 # evaluated inside the library subshell
ER_ARG='sc_cfg_arg --evidence-root EVIDENCE_ROOT /tmp/arg-root "^(/|[A-Za-z]:/)" "an absolute path"'
expect_eq "E a deferred reference loads with its variable unset and is not resolved" \
  "$(load_cfg_pre "$E/dig.conf" "$ER_ARG" 'printf "%s|%s|%s" "${SC_CFG_DEFERRED[EVIDENCE_ROOT]}" "${SC_CFG_ENV[EVIDENCE_ROOT]:-none}" "${SC_CFG[EVIDENCE_ROOT]}"' "${DEF_ENV[@]}")" \
  "rc=0 SCHOLARCHAIN_EVIDENCE_ROOT|none|env:SCHOLARCHAIN_EVIDENCE_ROOT"
expect_eq "E a deferred reference is not read even when its variable is set (the argument is listed)" \
  "$(load_cfg_pre "$E/dig.conf" "$ER_ARG" 'sc_resolved_lines | tr "\n" ";"' "${DEF_ENV[@]}" SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/env-root)" \
  "rc=0 EVIDENCE_ROOT=/tmp/arg-root;EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=s3://raw-b/scholarchain/dev/raw;"
expect_eq "E an argument value joins the canonical list in key order" \
  "$(load_cfg_pre "$E/dig.conf" "$ER_ARG" 'sc_resolved_lines | tr "\n" ";"' "${DEF_ENV[@]}")" \
  "rc=0 EVIDENCE_ROOT=/tmp/arg-root;EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=s3://raw-b/scholarchain/dev/raw;"
expect_has "E a deferred reference is still checked for an allowed name" "$(printf 'EVIDENCE_ROOT=env:HOME\n' > "$E/defbad.conf"; load_cfg_pre "$E/defbad.conf" "$ER_ARG" 'true')" "rc=2 ==> [t] REFUSED: $E/defbad.conf:1: EVIDENCE_ROOT refers to env:HOME; only SCHOLARCHAIN_* variables and AWS_PROFILE may be referenced"
expect_has "E without deferral the same unset variable refuses" "$(load_cfg "$E/dig.conf" 'true' AWS_PROFILE=prof-a SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012 SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b)" "EVIDENCE_ROOT refers to environment variable SCHOLARCHAIN_EVIDENCE_ROOT, which is not set or empty"
# WO-15-EA-I-R2 finding 1: an SC_CFG_DEFER_ENV inherited from the environment defers nothing.
expect_has "E an inherited SC_CFG_DEFER_ENV does not defer: the unset variable still refuses" \
  "$(load_cfg "$E/dig.conf" 'true' SC_CFG_DEFER_ENV=EVIDENCE_ROOT "${DEF_ENV[@]}")" \
  "rc=2 ==> [t] REFUSED: $E/dig.conf:5: EVIDENCE_ROOT refers to environment variable SCHOLARCHAIN_EVIDENCE_ROOT, which is not set or empty"
expect_eq "E an inherited SC_CFG_DEFER_ENV does not defer: the reference is resolved and digested" \
  "$(load_cfg "$E/dig.conf" 'printf "deferred=%s root=%s " "${#SC_CFG_DEFERRED[@]}" "${SC_CFG[EVIDENCE_ROOT]}"; sc_resolved_sha256' SC_CFG_DEFER_ENV=EVIDENCE_ROOT "${DIG_ENV[@]}")" \
  "rc=0 deferred=0 root=/tmp/ev $want_sha"
expect_has "E a stray SC_CFG_DEFER_ENV set after sourcing, without sc_cfg_arg, refuses before reading" \
  "$(load_cfg_pre "$E/dig.conf" 'SC_CFG_DEFER_ENV=EVIDENCE_ROOT' 'echo loaded' "${DIG_ENV[@]}")" \
  "rc=2 ==> [t] REFUSED: internal: SC_CFG_DEFER_ENV names 'EVIDENCE_ROOT' without a command-line value (only sc_cfg_arg may defer a key)"
got="$(load_cfg_pre "$E/dig.conf" "$ER_ARG" 'sc_cfg_env_note' "${DEF_ENV[@]}")"
expect_has "E sc_cfg_env_note names a deferred variable as not read" "$got" "config EVIDENCE_ROOT: environment variable SCHOLARCHAIN_EVIDENCE_ROOT not read (a command-line argument takes precedence)"
expect_has "E sc_cfg_env_note names an argument key" "$got" "config EVIDENCE_ROOT <- command-line argument"
got="$(load_cfg_pre "$E/dig.conf" "$ER_ARG" 'sc_write_cfg_env "${2%/*}/env.txt" /tmp/arg-root; tr "\n" ";" < "${2%/*}/env.txt"; rm -f "${2%/*}/env.txt"' "${DEF_ENV[@]}")"
dsha="$(printf 'EVIDENCE_ROOT=/tmp/arg-root\nEXPECTED_ACCOUNT_ID=123456789012\nRAW_S3_URI=s3://raw-b/scholarchain/dev/raw\n' | sha256sum | cut -c1-64)"
expect_eq "E sc_write_cfg_env v2: env, deferred, argument lines, the evidence root used, and the digest" "$got" \
  "rc=0 # scholarchain-run-config-env-v2 (values not pinned by the run configuration checksum);AWS_PROFILE=AWS_PROFILE=<not recorded>;EXPECTED_ACCOUNT_ID=SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b/scholarchain/dev/raw;EVIDENCE_ROOT=SCHOLARCHAIN_EVIDENCE_ROOT=<not read: a command-line argument takes precedence>;EVIDENCE_ROOT=argument=/tmp/arg-root;evidenceRootUsed=/tmp/arg-root;resolvedSha256=$dsha;"
# sc_evidence_root: absolute, no '..', outside the repository (the throwaway repo stands in for it).
expect_eq "E sc_evidence_root accepts an absolute root outside the repository" "$(lib sc_evidence_root /tmp/evidence-root 2>&1)" /tmp/evidence-root
for r in '/tmp/a/../b' '/tmp/..' '../x' 'relative/x'; do
  rc=0
  out="$(lib sc_evidence_root "$r" 2>&1)" || rc=$?
  expect_has "E sc_evidence_root refuses '$r'" "rc=$rc $out" "rc=2 ==> [t] REFUSED: EVIDENCE_ROOT must"
done
rc=0
out="$(lib sc_evidence_root "$BASE/inside" 2>&1)" || rc=$?
expect_has "E sc_evidence_root refuses a root inside the repository" "rc=$rc $out" "rc=2 ==> [t] REFUSED: EVIDENCE_ROOT must be outside the repository or under releases/"
expect_eq "E sc_evidence_root accepts releases/ inside the repository" "$(lib sc_evidence_root "$BASE/releases/r1" 2>&1)" "$BASE/releases/r1"
# sc_mask_value: every occurrence masked, CR removed, AWS CLI text kept for the callers' matching.
got="$(printf 'The config profile (course-deploy-x) could not be found\r\nAn error occurred (404) when calling HeadObject: Not Found course-deploy-x\n' | lib sc_mask_value course-deploy-x AWS_PROFILE)"
expect_eq "E sc_mask_value masks every occurrence and keeps the rest of each line" "$(printf '%s' "$got" | tr '\n' ';')" \
  "The config profile (<value of AWS_PROFILE>) could not be found;An error occurred (404) when calling HeadObject: Not Found <value of AWS_PROFILE>"
expect_eq "E sc_mask_value with an empty value passes lines through" "$(printf 'a b\n' | lib sc_mask_value '' AWS_PROFILE)" "a b"

# WO-15-EA-I-R2 (human decision): --cluster-id and --run-id join the digest as EMR_CLUSTER_ID and
# RUN_ID, through sc_cfg_arg exactly as run-bounded-pipeline.sh calls it. ARG_CLUSTER and ARG_RUN
# carry the values into the library subshell (empty: the option is not given).
RID1="run:v1:$SHA"
RID2="run:v1:$OTHER"
# shellcheck disable=SC2016 # evaluated inside the library subshell
ARGS_PRE='[ -z "${ARG_ROOT:-}" ] || sc_cfg_arg --evidence-root EVIDENCE_ROOT "$ARG_ROOT" "^(/|[A-Za-z]:/)" "an absolute path"
  [ -z "${ARG_CLUSTER:-}" ] || sc_cfg_arg --cluster-id EMR_CLUSTER_ID "$ARG_CLUSTER" "^j-[A-Z0-9]{8,20}$" "an EMR cluster ID (j-...)"
  [ -z "${ARG_RUN:-}" ] || sc_cfg_arg --run-id RUN_ID "$ARG_RUN" "$SC_RUN_ID_RE" "run:v1:<64 hex>"'
expect_eq "E --cluster-id and --run-id join the canonical list in key order" \
  "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'sc_resolved_lines | tr "\n" ";"' "${DIG_ENV[@]}" ARG_CLUSTER=j-AAAAAAAA0001 ARG_RUN="$RID1")" \
  "rc=0 EMR_CLUSTER_ID=j-AAAAAAAA0001;EVIDENCE_ROOT=/tmp/ev;EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=s3://raw-b/scholarchain/dev/raw;RUN_ID=$RID1;"
arg_sha="$(printf 'EMR_CLUSTER_ID=j-AAAAAAAA0001\nEVIDENCE_ROOT=/tmp/ev\nEXPECTED_ACCOUNT_ID=123456789012\nRAW_S3_URI=s3://raw-b/scholarchain/dev/raw\nRUN_ID=%s\n' "$RID1" | sha256sum | cut -c1-64)"
# shellcheck disable=SC2016 # evaluated inside the library subshell
APPROVE_ARG="sc_check_resolved_approval $arg_sha \"\$(sc_resolved_sha256)\" && echo accepted"
expect_eq "E approval: the dry run's cluster ID and run ID are accepted" \
  "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" "$APPROVE_ARG" "${DIG_ENV[@]}" ARG_CLUSTER=j-AAAAAAAA0001 ARG_RUN="$RID1")" "rc=0 accepted"
for changed in "ARG_CLUSTER=j-BBBBBBBB0002 ARG_RUN=$RID1" "ARG_CLUSTER=j-AAAAAAAA0001 ARG_RUN=$RID2" \
  "ARG_CLUSTER= ARG_RUN=$RID1" "ARG_CLUSTER=j-AAAAAAAA0001 ARG_RUN=" "ARG_CLUSTER=j-AAAAAAAA0001 ARG_RUN=$RID1 ARG_ROOT=/tmp/ev-arg"; do
  read -r -a chg <<< "$changed"
  expect_has "E approval: a changed argument ($changed) refuses the approved digest" \
    "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" "$APPROVE_ARG; echo reached" "${DIG_ENV[@]}" "${chg[@]}")" \
    "rc=2 ==> [t] REFUSED: resolved-values sha256 "
done
expect_has "E the mismatch refusal names --cluster-id and --run-id" \
  "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" "$APPROVE_ARG" "${DIG_ENV[@]}" ARG_CLUSTER=j-BBBBBBBB0002 ARG_RUN="$RID1")" \
  "(an environment variable, --evidence-root, --cluster-id, or --run-id differs from the approved dry run)"
# --cluster-id defers a configured EMR_CLUSTER_ID reference (its variable may be unset).
printf 'AWS_REGION=us-east-1\nEMR_CLUSTER_ID=env:SCHOLARCHAIN_EMR_CLUSTER_ID\n' > "$E/cluster.conf"
expect_eq "E --cluster-id defers the EMR_CLUSTER_ID reference and replaces it in the list" \
  "$(load_cfg_pre "$E/cluster.conf" "$ARGS_PRE" 'printf "%s " "${SC_CFG_DEFERRED[EMR_CLUSTER_ID]}"; sc_resolved_lines | tr "\n" ";"' ARG_CLUSTER=j-AAAAAAAA0001)" \
  "rc=0 SCHOLARCHAIN_EMR_CLUSTER_ID EMR_CLUSTER_ID=j-AAAAAAAA0001;"
expect_eq "E without --cluster-id the EMR_CLUSTER_ID reference is resolved and listed" \
  "$(load_cfg_pre "$E/cluster.conf" "$ARGS_PRE" 'sc_resolved_lines | tr "\n" ";"' SCHOLARCHAIN_EMR_CLUSTER_ID=j-CCCCCCCC0003)" \
  "rc=0 EMR_CLUSTER_ID=j-CCCCCCCC0003;"
# WO-15-EA-I-R2 finding 2: every argument value is checked before it is recorded. A newline or a
# space refuses, and the refusal never echoes the value (an injected line never reaches the output).
NL_INJ=$'j-AAAAAAAA0001\nRAW_S3_URI=s3://forged'
for c in "ARG_CLUSTER|$NL_INJ|--cluster-id" "ARG_CLUSTER|j-AAAA AAAA0001|--cluster-id" \
  "ARG_ROOT|/tmp/ev"$'\n'"EXPECTED_ACCOUNT_ID=999999999999|--evidence-root" "ARG_ROOT|/tmp/a b|--evidence-root" \
  "ARG_RUN|$RID1"$'\n'"X=y|--run-id" "ARG_RUN|run:v1: $SHA|--run-id" "ARG_ROOT|/tmp/a;rm|--evidence-root"; do
  IFS='|' read -r -d '' cvar cval copt <<< "$c" || true
  copt="${copt%$'\n'}"
  got="$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'echo recorded' "${DIG_ENV[@]}" "$cvar=$cval")"
  name="E $copt with whitespace or a metacharacter refuses ($(printf '%s' "$cval" | tr '\n' '~'))"
  if [[ "$got" == "rc=2 ==> [t] REFUSED: $copt has characters outside [A-Za-z0-9._:/=+,@%~-] (no whitespace or newline; the value is not shown)"* &&
    "$got" != *forged* && "$got" != *999999999999* && "$got" != *recorded* && "$got" != *X=y* ]]; then
    pass "$name"
  else
    flunk "$name" "$got"
  fi
done
expect_has "E --cluster-id of the wrong form refuses" "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'echo recorded' "${DIG_ENV[@]}" ARG_CLUSTER=j-1)" \
  "rc=2 ==> [t] REFUSED: --cluster-id must be an EMR cluster ID (j-...), got 'j-1'"
expect_has "E --run-id of the wrong form refuses" "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'echo recorded' "${DIG_ENV[@]}" ARG_RUN=run:v1:abc)" \
  "rc=2 ==> [t] REFUSED: --run-id must be run:v1:<64 hex>, got 'run:v1:abc'"
expect_has "E a relative --evidence-root refuses" "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'echo recorded' "${DIG_ENV[@]}" ARG_ROOT=rel/x)" \
  "rc=2 ==> [t] REFUSED: --evidence-root must be an absolute path, got 'rel/x'"
expect_has "E an env: reference as an argument value refuses" "$(load_cfg_pre "$E/dig.conf" "$ARGS_PRE" 'echo recorded' "${DIG_ENV[@]}" ARG_ROOT=env:SCHOLARCHAIN_EVIDENCE_ROOT)" \
  "rc=2 ==> [t] REFUSED: --evidence-root must be a literal value, not an env: reference"
expect_has "E AWS_PROFILE is never an argument key" "$(load_cfg_pre "$E/dig.conf" 'sc_cfg_arg --profile AWS_PROFILE p "^p$" p' 'echo recorded' "${DIG_ENV[@]}")" \
  "rc=2 ==> [t] REFUSED: internal: 'AWS_PROFILE' may not be a command-line digest key"
# WO-15-EA-I-R2 finding 3: env:AWS_PROFILE only for the AWS_PROFILE key, resolved or deferred, and
# the profile's own variable under no other key; the profile value is never printed.
printf 'AWS_REGION=us-east-1\nRAW_S3_URI=env:AWS_PROFILE/x\n' > "$E/prof-other.conf"
got="$(load_cfg "$E/prof-other.conf" 'sc_resolved_lines' AWS_PROFILE=prof-leak-x)"
expect_has "E env:AWS_PROFILE for another key refuses" "$got" "rc=2 ==> [t] REFUSED: $E/prof-other.conf:2: RAW_S3_URI refers to env:AWS_PROFILE; only the AWS_PROFILE key may"
if [[ "$got" == *prof-leak-x* ]]; then flunk "E the env:AWS_PROFILE refusal never prints the profile value" "$got"; else pass "E the env:AWS_PROFILE refusal never prints the profile value"; fi
printf 'EVIDENCE_ROOT=env:AWS_PROFILE\n' > "$E/prof-defer.conf"
expect_has "E env:AWS_PROFILE for another key refuses when deferred too" "$(load_cfg_pre "$E/prof-defer.conf" "$ER_ARG" 'true' AWS_PROFILE=prof-leak-x)" \
  "rc=2 ==> [t] REFUSED: $E/prof-defer.conf:1: EVIDENCE_ROOT refers to env:AWS_PROFILE; only the AWS_PROFILE key may"
printf 'RAW_S3_URI=env:SCHOLARCHAIN_PROFILE_NAME/x\nAWS_PROFILE=env:SCHOLARCHAIN_PROFILE_NAME\n' > "$E/prof-var.conf"
got="$(load_cfg "$E/prof-var.conf" 'sc_resolved_lines' SCHOLARCHAIN_PROFILE_NAME=prof-leak-y)"
expect_has "E the variable AWS_PROFILE reads may not feed another key (any line order)" "$got" \
  "rc=2 ==> [t] REFUSED: $E/prof-var.conf: RAW_S3_URI refers to env:SCHOLARCHAIN_PROFILE_NAME, the variable AWS_PROFILE is read from"
if [[ "$got" == *prof-leak-y* ]]; then flunk "E the profile-variable refusal never prints the profile value" "$got"; else pass "E the profile-variable refusal never prints the profile value"; fi
expect_eq "E AWS_PROFILE=env:AWS_PROFILE is still accepted and stays out of the list" \
  "$(load_cfg "$E/none.conf" 'printf "[%s]" "$(sc_resolved_lines)"' AWS_PROFILE=prof-ok)" "rc=0 []"

# WO-15-EA-I-R2 finding 4: dc_awsj masks the profile in AWS CLI stderr when DC_AWS_MASK_VALUE is
# set (archive-evidence.sh sets it). A stub 'aws' on PATH prints JSON on stdout and the CLI's
# profile error, naming the profile it was given, on stderr, then exits 3. No AWS call.
AW="$work/awsj"
mkdir -p "$AW/bin" "$AW/tmp"
cat > "$AW/bin/aws" << 'STUB'
#!/usr/bin/env bash
printf '{"Account":"123456789012"}\n'
printf 'The config profile (%s) could not be found\nargs: %s\n' "$2" "$*" >&2
exit 3
STUB
chmod +x "$AW/bin/aws"
awsj_case() { # <profile> <mask value> <out stem>: prints rc; stdout and stderr go to <stem>.out/.err
  # shellcheck disable=SC2034 # read by dc_awsj
  DC_AWS_PROFILE="$1" DC_AWS_REGION=us-east-1 DC_AWS_MASK_VALUE="$2" DC_AWS_MASK_NAME=AWS_PROFILE
  local rc=0
  dc_awsj sts get-caller-identity > "$3.out" 2> "$3.err" || rc=$?
  printf 'rc=%s' "$rc"
}
expect_eq "E dc_awsj with a mask keeps the exit status" "$(export PATH="$AW/bin:$PATH" TMPDIR="$AW/tmp"; lib awsj_case prof-mask-x prof-mask-x "$AW/m")" "rc=3"
expect_eq "E dc_awsj with a mask keeps stdout" "$(cat "$AW/m.out")" '{"Account":"123456789012"}'
got="$(cat "$AW/m.err")"
expect_has "E dc_awsj masks the profile in the CLI's stderr" "$got" "The config profile (<value of AWS_PROFILE>) could not be found"
if [[ "$got" == *prof-mask-x* ]]; then flunk "E dc_awsj stderr never holds the masked profile" "$got"; else pass "E dc_awsj stderr never holds the masked profile"; fi
expect_eq "E dc_awsj removes its private stderr file" "$(find "$AW/tmp" -type f | wc -l | tr -d ' ')" 0
expect_eq "E control: dc_awsj without a mask keeps the exit status" "$(export PATH="$AW/bin:$PATH" TMPDIR="$AW/tmp"; lib awsj_case prof-mask-x '' "$AW/u")" "rc=3"
expect_has "E control: dc_awsj without a mask passes stderr through (the stub really prints the profile)" "$(cat "$AW/u.err")" "The config profile (prof-mask-x) could not be found"

# The Experiment A run configurations (committed files, read only): no literal account ID, bucket,
# profile, or evidence root; every env: reference resolves; the human-decided bounds hold.
EXP_ENV=(AWS_PROFILE=exp-a-profile SCHOLARCHAIN_EXPECTED_ACCOUNT_ID=123456789012
  SCHOLARCHAIN_RAW_BUCKET_URI=s3://raw-b SCHOLARCHAIN_ARTIFACTS_BUCKET_URI=s3://art-b SCHOLARCHAIN_CURATED_BUCKET_URI=s3://cur-b
  SCHOLARCHAIN_EVIDENCE_ROOT=/tmp/ev SCHOLARCHAIN_LOCAL_RUNS_ROOT=/home/u/scholarchain-runs/local)
RUNS="$SCRIPTS/../infra/runs"
for arm in hadoop spark; do
  f="$RUNS/exp-a-$arm.course.conf"
  if [ ! -f "$f" ]; then flunk "E exp-a-$arm.course.conf exists" "missing $f"; continue; fi
  if grep -vE '^[[:space:]]*#' "$f" | grep -qE '[0-9]{12}|s3://|/home/|CHANGE_ME|scholarchain-dev-deploy'; then
    flunk "E exp-a-$arm: no literal account ID, bucket, home path, or profile in a value" "$(grep -vE '^[[:space:]]*#' "$f" | grep -E '[0-9]{12}|s3://|/home/|CHANGE_ME|scholarchain-dev-deploy' | head -3)"
  else
    pass "E exp-a-$arm: no literal account ID, bucket, home path, or profile in a value"
  fi
  # Comments too: no machine path (a home directory, a WSL share, a Windows user directory), no
  # 12-digit number (an account ID), no profile name. The user name is not listed here on purpose
  # (it would then be in this file); a home path is what would carry it.
  if grep -qiE '/home/|wsl\.localhost|[A-Za-z]:[/\\]Users|/Users/|[0-9]{12}|scholarchain-dev-deploy' "$f"; then
    flunk "E exp-a-$arm: no machine path, account ID, or profile anywhere, comments included" "$(grep -niE '/home/|wsl\.localhost|[A-Za-z]:[/\\]Users|/Users/|[0-9]{12}|scholarchain-dev-deploy' "$f" | head -3)"
  else
    pass "E exp-a-$arm: no machine path, account ID, or profile anywhere, comments included"
  fi
  if grep -qE '^EMR_CLUSTER_(ID|NAME)=' "$f"; then flunk "E exp-a-$arm: the cluster comes from --cluster-id only" "EMR_CLUSTER_ID or EMR_CLUSTER_NAME is set"; else pass "E exp-a-$arm: the cluster comes from --cluster-id only"; fi
  if [ "$arm" = hadoop ]; then keys=SC_CONFIG_KEYS; else keys=SC_SPARK_RUN_KEYS; fi
  got="$(env -i PATH="$PATH" HOME="$HOME" "${EXP_ENV[@]}" bash -c '
    set -euo pipefail
    SC_TAG="[t]"
    . "$1/scripts/lib/pipeline-common.sh"
    sc_load_config "$2" "$3"
    for k in EMR_RELEASE_LABEL EMR_MAX_INSTANCES EMR_ALLOWED_INSTANCE_TYPES EMR_EXPECTED_IDLE_TIMEOUT_SECONDS MAX_WALL_MINUTES COST_BOUND_USD AWS_REGION EXPECTED_ACCOUNT_ID RAW_S3_URI ARTIFACTS_S3_URI OUTPUT_S3_URI EVIDENCE_ROOT; do
      printf "%s=%s;" "$k" "${SC_CFG[$k]}"
    done
    printf "step=%s" "${SC_CFG[STEP_TIMEOUT_MINUTES]}"' _ "$BASE" "$f" "$keys" 2>&1)" || got="rc=$? $got"
  out_prefix=curated
  [ "$arm" = hadoop ] || out_prefix=graph
  # Hadoop arm 3 (closed, not rerun). Spark arm 4, human decision of 2026-11-27 (WO-16-I3): the
  # course cluster carries a Spot task group (1 primary + 2 core + 1 Spot task = 4 instances).
  max_inst=3
  [ "$arm" = hadoop ] || max_inst=4
  expect_eq "E exp-a-$arm: loads and resolves to the decided bounds and the course prefixes" "${got%step=*}" \
    "EMR_RELEASE_LABEL=emr-7.0.0;EMR_MAX_INSTANCES=$max_inst;EMR_ALLOWED_INSTANCE_TYPES=m5.xlarge;EMR_EXPECTED_IDLE_TIMEOUT_SECONDS=1800;MAX_WALL_MINUTES=60;COST_BOUND_USD=2.50;AWS_REGION=us-east-1;EXPECTED_ACCOUNT_ID=123456789012;RAW_S3_URI=s3://raw-b/scholarchain/dev/raw;ARTIFACTS_S3_URI=s3://art-b/jobs;OUTPUT_S3_URI=s3://cur-b/scholarchain/dev/$out_prefix;EVIDENCE_ROOT=/tmp/ev;"
  step="${got##*step=}"
  if [[ "$step" =~ ^[0-9]+$ ]] && [ "$step" -le 50 ] && [ "$step" -ge 5 ]; then pass "E exp-a-$arm: STEP_TIMEOUT_MINUTES <= 50"; else flunk "E exp-a-$arm: STEP_TIMEOUT_MINUTES <= 50" "got '$step'"; fi
done
# WO-16-RV4: the exp-a Spark arm's hourly estimate (0.97, human decision of 2026-11-27, WO-16-I3)
# and the cost estimate the runner prints. No library function computes it, so COST_AWK and
# BOUND_AWK copy the runner's cost_estimate() and its bound test; the two static checks below
# fail if the runner's formula or comparison drifts from these copies.
COST_AWK='BEGIN { printf "%.2f", h * (m + s / 60) / 60 }'
BOUND_AWK='BEGIN { exit !(e + 0 <= b + 0) }'
expect_eq "E exp-a-spark cost: the runner's cost_estimate and bound test equal the copies used here" \
  "$(grep -cF "'$COST_AWK'" "$PIPE_RUNNER") $(grep -cF "'$BOUND_AWK'" "$PIPE_RUNNER")" "1 1"
spark_cost() {
  env -i PATH="$PATH" HOME="$HOME" "${EXP_ENV[@]}" bash -c '
    set -euo pipefail
    SC_TAG="[t]"
    . "$1/scripts/lib/pipeline-common.sh"
    sc_load_config "$2" SC_SPARK_RUN_KEYS
    h="${SC_CFG[EMR_CLUSTER_HOURLY_USD_ESTIMATE]}"; b="${SC_CFG[COST_BOUND_USD]}"
    e="$(awk -v h="$h" -v m="${SC_CFG[MAX_WALL_MINUTES]}" -v s="${SC_CFG[EMR_EXPECTED_IDLE_TIMEOUT_SECONDS]}" "$3")"
    w=0; if awk -v e="$e" -v b="$b" "$4"; then w=1; fi
    printf "hourly=%s estimate=%s bound=%s within=%s" "$h" "$e" "$b" "$w"' _ "$BASE" "$1" "$COST_AWK" "$BOUND_AWK" 2>&1 || printf ' rc=%s' "$?"
}
SPARK_COST_WANT="hourly=0.97 estimate=1.45 bound=2.50 within=1"
expect_eq "E exp-a-spark cost: hourly 0.97, printed estimate 1.45 USD <= COST_BOUND_USD 2.50" \
  "$(spark_cost "$RUNS/exp-a-spark.course.conf")" "$SPARK_COST_WANT"
# Controls on scratch copies (only the hourly line differs). 1.67 x 1.5 = 2.505 prints as 2.50
# under %.2f, so the runner's bound alone would accept it; the pinned expectation above rejects it.
# 1.68 (2.52) is the smallest hundredth the runner's bound itself refuses.
mkdir -p "$work/exp-a-cost"
for h in 1.67 1.68; do
  sed "s/^EMR_CLUSTER_HOURLY_USD_ESTIMATE=.*/EMR_CLUSTER_HOURLY_USD_ESTIMATE=$h/" "$RUNS/exp-a-spark.course.conf" > "$work/exp-a-cost/$h.conf"
done
got="$(spark_cost "$work/exp-a-cost/1.67.conf")"
expect_eq "E control: hourly 1.67 prints 2.50 and passes the runner's bound (the reason for the pin)" "$got" "hourly=1.67 estimate=2.50 bound=2.50 within=1"
if [ "$got" = "$SPARK_COST_WANT" ]; then flunk "E control: the exp-a-spark cost pin rejects hourly 1.67" "got '$got'"; else pass "E control: the exp-a-spark cost pin rejects hourly 1.67"; fi
expect_eq "E control: hourly 1.68 prints 2.52 and fails the runner's bound" \
  "$(spark_cost "$work/exp-a-cost/1.68.conf")" "hourly=1.68 estimate=2.52 bound=2.50 within=0"
# The Hadoop arm uses the same inputs and snapshots as hadoop-smoke.example.conf, line for line.
in_keys='^(PIPELINE_SCOPE|SAMPLE_LABEL|MAX_INPUT_BYTES|HADOOP_JAR|HADOOP_CONF_XML|SNAPSHOT[A-Z_]*|LOCAL_INPUT_ROOT|INPUT_[A-Z_]+)='
expect_eq "E exp-a-hadoop: inputs, snapshots, jar, and job settings equal hadoop-smoke.example.conf" \
  "$(grep -E "$in_keys" "$RUNS/exp-a-hadoop.course.conf" 2>&1 | sha256sum | cut -c1-64)" "$(grep -E "$in_keys" "$RUNS/hadoop-smoke.example.conf" | sha256sum | cut -c1-64)"
# The Spark arm lineage (human decision, WO-15-EA-I5): the J09 export of the EMR Hadoop run
# e7ca4a95 (Experiment A Hadoop arm), the fresh er-v2 decisions er-exp-a-20261121T223026Z made
# from that run, and the chunk C benchmarks remapped to that lineage. Exact values, so any other
# export, decisions run, or benchmark file fails.
XE7='run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9'
expect_eq "E exp-a-spark: inputs are the J09 export of run e7ca4a95, the er-exp-a decisions, and the remapped benchmarks" \
  "$(grep -E '^SPARK_(LOCAL_HADOOP_EXPORT|LOCAL_ER_DECISIONS|PATH_BENCHMARKS)=' "$RUNS/exp-a-spark.course.conf" | tr '\n' ';')" \
  "SPARK_LOCAL_HADOOP_EXPORT=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/$XE7/output/j09-graph-candidate-export/snapshot=dblp-2026-11-05/run_id=$XE7;SPARK_LOCAL_ER_DECISIONS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/er-exp-a-20261121T223026Z/decisions-run;SPARK_PATH_BENCHMARKS=env:SCHOLARCHAIN_LOCAL_RUNS_ROOT/benchmarks-exp-a-20261121T231441Z/benchmarks.jsonl;"
expect_eq "E exp-a-spark: the export snapshot is the run's SNAPSHOT" "$(grep -E '^SNAPSHOT=' "$RUNS/exp-a-spark.course.conf")" "SNAPSHOT=dblp-2026-11-05"
for old_run in 7db6dae6 77cece8b er-repair-20261108T212608Z spark-c-20261109T024139Z; do
  if grep -vE '^[[:space:]]*#' "$RUNS/exp-a-spark.course.conf" | grep -q "$old_run"; then
    flunk "E exp-a-spark: no value names the superseded or unpaired run $old_run" "found"
  else
    pass "E exp-a-spark: no value names the superseded or unpaired run $old_run"
  fi
done
expect_eq "E exp-a-spark: the sample label names export run e7ca4a95 and the er-exp-a decisions" \
  "$(grep -E '^SAMPLE_LABEL=' "$RUNS/exp-a-spark.course.conf")" "SAMPLE_LABEL=j09-export-run-v1-e7ca4a95_er-exp-a-20261121T223026Z"
# WO-15-EA-I-R2 finding 5: the Spark job file that exp-a-spark.course.conf names (written by
# spark-engineer under WO-15-EA-S3; read here, never edited) passes the strict static check that
# --execute runs (sc_check_spark_job_config <file> 1), so a broken edit to that file or to
# SC_SPARK_JOB_REQUIRED_KEYS fails this suite. Mutation controls run on copies under $work.
job_rel="$(sed -n 's/^SPARK_JOB_CONFIG=//p' "$RUNS/exp-a-spark.course.conf" | tr -d '\r')"
expect_eq "E exp-a-spark: SPARK_JOB_CONFIG is the WO-15-EA-S3 job file" "$job_rel" modules/spark/src/main/resources/config/spark-emr-exp-a.conf
JOB_FILE="$SCRIPTS/../$job_rel"
if [ ! -f "$JOB_FILE" ]; then
  flunk "E exp-a-spark: the job file exists" "missing $JOB_FILE"
else
  rc=0
  got="$(lib sc_check_spark_job_config "$JOB_FILE" 1 2>&1)" || rc=$?
  expect_eq "E exp-a-spark: the job file passes the strict static check (--execute mode)" "rc=$rc" "rc=0"
  # shellcheck disable=SC2016 # expanded inside the library subshell
  n_req="$(lib eval 'printf %s "${#SC_SPARK_JOB_REQUIRED_KEYS[@]}"')"
  expect_has "E exp-a-spark: every required key is set" "$got" "all $n_req required keys set, environment=course"
  expect_has "E exp-a-spark: checkpoint-interval is 1 and the windows are read" "$got" "windows: 1964-1999,2000-2009,2010-2019,2020-2026,1964-2026  bridge: cross-community-degree+participation-coefficient  checkpoint-interval: 1"
  JM="$work/job-mut"
  mkdir -p "$JM"
  sed 's/^\([[:blank:]]*checkpoint-interval = \)1$/\15/' "$JOB_FILE" > "$JM/ckpt.conf"
  rc=0
  got="$(lib sc_check_spark_job_config "$JM/ckpt.conf" 1 2>&1)" || rc=$?
  expect_has "E control: checkpoint-interval 5 refuses in strict mode" "rc=$rc $got" "rc=2 ==> [t] REFUSED: scholarchain.spark.checkpoint-interval is 5; an EMR run requires 1"
  grep -v 'rankings.top-k' "$JOB_FILE" > "$JM/nokey.conf"
  rc=0
  got="$(lib sc_check_spark_job_config "$JM/nokey.conf" 1 2>&1)" || rc=$?
  expect_has "E control: a job file without a required key refuses" "rc=$rc $got" "SPARK_JOB_CONFIG scholarchain.spark.rankings.top-k: missing or empty"
  rc=0
  got="$(lib eval "SC_SPARK_JOB_REQUIRED_KEYS+=(scholarchain.spark.not-in-the-job-file); sc_check_spark_job_config $(printf '%q' "$JOB_FILE") 1" 2>&1)" || rc=$?
  expect_has "E control: a required key the job file lacks (a ledger edit) refuses" "rc=$rc $got" "SPARK_JOB_CONFIG scholarchain.spark.not-in-the-job-file: missing or empty"
fi

# ------------------------------------------------------------------ G: CloudWatch export by exact dimension
# dc_cw_export_dimension with a stub dc_awsj (no AWS): it logs each call and answers list-metrics
# with two EMR metrics of the cluster, one of another cluster (a server-side filter slip), and one
# environment-named metric; get-metric-data echoes the query count.
G="$work/g"
mkdir -p "$G"
cat > "$G/list.json" << 'JSON'
{"Metrics": [
  {"Namespace": "AWS/ElasticMapReduce", "MetricName": "YARNMemoryAvailablePercentage", "Dimensions": [{"Name": "JobFlowId", "Value": "j-ABCDEFGH1234"}]},
  {"Namespace": "AWS/ElasticMapReduce", "MetricName": "ContainerPending", "Dimensions": [{"Name": "JobFlowId", "Value": "j-ABCDEFGH1234"}]},
  {"Namespace": "AWS/ElasticMapReduce", "MetricName": "AppsRunning", "Dimensions": [{"Name": "JobFlowId", "Value": "j-ABCDEFGH12345"}]},
  {"Namespace": "AWS/ElasticMapReduce", "MetricName": "Other", "Dimensions": [{"Name": "ClusterName", "Value": "scholarchain-course-emr"}]}
]}
JSON
cw_case() { # <out dir> <function> <args...>: runs the export with the stub; prints rc and the call log.
  local out="$1"
  shift
  dc_awsj() {
    printf '%s\n' "$*" >> "$out.calls"
    case "$2" in
      list-metrics) cat "$G/list.json" ;;
      get-metric-data)
        local a q=''
        for a in "$@"; do case "$a" in file://*) q="${a#file://}" ;; esac; done
        jq -c '{MetricDataResults: [.[] | {Id, Label, Values: []}]}' "$q"
        ;;
      *) return 9 ;;
    esac
  }
  local rc=0
  # A subshell, so a refusal (sc_die: exit 2) ends only the call under test.
  ("$@") > "$out.stdout" 2>&1 || rc=$?
  printf 'rc=%s' "$rc"
}
gout="$G/emr"
expect_eq "G the dimension export succeeds against the stub" "$(lib cw_case "$gout" dc_cw_export_dimension "$gout" AWS/ElasticMapReduce JobFlowId j-ABCDEFGH1234 2026-11-20T00:00:00Z 2026-11-20T02:00:00Z 300)" "rc=0"
expect_has "G list-metrics is filtered server-side by the exact dimension" "$(cat "$gout.calls" 2>&1)" "cloudwatch list-metrics --namespace AWS/ElasticMapReduce --dimensions Name=JobFlowId,Value=j-ABCDEFGH1234 --max-items 500"
stem="$gout/AWS_ElasticMapReduce.JobFlowId-j-ABCDEFGH1234"
expect_eq "G only metrics with JobFlowId equal to the cluster ID are selected (not a longer ID)" "$(jq -r '[.[].MetricName] | join(",")' "$stem.selected.json" 2>&1)" "YARNMemoryAvailablePercentage,ContainerPending"
expect_eq "G five statistics are queried per selected metric" "$(jq 'length' "$stem.queries-1.json" 2>&1)" 10
expect_eq "G get-metric-data is called once for the selection, read-only calls only" "$(grep -c . "$gout.calls") $(cut -d' ' -f2 "$gout.calls" | sort -u | tr '\n' ' ')" "2 get-metric-data list-metrics "
expect_has "G the data file is written" "$(jq -c '.MetricDataResults | length' "$stem.data-1.json" 2>&1)" 10
gb="$G/bound"
lib cw_case "$gb" dc_cw_export_dimension "$gb" AWS/ElasticMapReduce JobFlowId j-ABCDEFGH1234 2026-11-20T00:00:00Z 2026-11-20T02:00:00Z 300 1 > /dev/null
expect_eq "G the metric bound caps the selection" "$(jq 'length' "$gb/AWS_ElasticMapReduce.JobFlowId-j-ABCDEFGH1234.selected.json" 2>&1)" 1
expect_eq "G a bad dimension value refuses before any AWS call" "$(lib cw_case "$G/badv" dc_cw_export_dimension "$G/badv" AWS/ElasticMapReduce JobFlowId 'j-1;x' a b 300) $([ -e "$G/badv.calls" ] && echo called || echo no-calls)" "rc=2 no-calls"
# Control: the environment-name substring filter alone selects none of the cluster's metrics (the gap).
gc="$G/control"
lib cw_case "$gc" dc_cw_export "$gc" AWS/ElasticMapReduce scholarchain-course 2026-11-20T00:00:00Z 2026-11-20T02:00:00Z 300 > /dev/null
expect_eq "G control: the scholarchain-<env> filter misses every JobFlowId metric" "$(jq -r '[.[] | select(any(.Dimensions[]; .Name == "JobFlowId"))] | length' "$gc/AWS_ElasticMapReduce.selected.json" 2>&1)" 0
# dc_emr_cluster_ids (functional, no AWS): a gathered directory with a CRLF run summary, the same
# cluster in a second summary and as an explicit ID, an experiment summary, and lines that are not
# cluster IDs.
GD="$G/gathered"
mkdir -p "$GD/pipeline/1" "$GD/pipeline/2" "$GD/experiments/exp-run/raw" "$GD/plan"
printf 'schema=scholarchain-emr-spark-run-v1\r\nclusterId=j-AAAAAAAA0001\r\nregion=us-east-1\r\n' > "$GD/pipeline/1/run-summary.txt"
printf 'clusterId=j-AAAAAAAA0001\nclusterId=j-lowercase1\nclusterId=j-SHORT\n' > "$GD/pipeline/2/run-summary.txt"
printf 'clusterId=j-BBBBBBBB0002\n' > "$GD/experiments/exp-run/raw/run-summary.txt"
printf 'clusterId=j-CCCCCCCC0003\n' > "$GD/plan/run-summary.txt"
printf 'clusterId=j-DDDDDDDD0004\n' > "$GD/pipeline/1/other.txt"
expect_eq "G cluster IDs: CRLF accepted, de-duplicated with joined sources, explicit first, sorted by ID" \
  "$(lib dc_emr_cluster_ids "$GD" 8 j-AAAAAAAA0001 j-EEEEEEEE0005 2>&1 | tr '\n' ';')" \
  "j-AAAAAAAA0001 argument,pipeline/1/run-summary.txt,pipeline/2/run-summary.txt;j-BBBBBBBB0002 experiments/exp-run/raw/run-summary.txt;j-EEEEEEEE0005 argument;"
expect_eq "G cluster IDs: a repeated explicit ID is one entry with one 'argument' source" \
  "$(lib dc_emr_cluster_ids /dev/null 8 j-EEEEEEEE0005 j-EEEEEEEE0005 2>&1)" "j-EEEEEEEE0005 argument"
expect_eq "G cluster IDs: no source gives no ID" "$(lib dc_emr_cluster_ids "$G/none" 8 2>&1)" ""
GN="$G/nine"
for i in 1 2 3 4 5 6 7 8 9; do mkdir -p "$GN/pipeline/$i"; printf 'clusterId=j-NINE0000000%s\r\n' "$i" > "$GN/pipeline/$i/run-summary.txt"; done
expect_eq "G cluster IDs: the bound is inclusive (9 distinct IDs, bound 9)" "$(lib dc_emr_cluster_ids "$GN" 9 2>&1 | grep -c .)" 9
rm -r -- "$GN/pipeline/9"
expect_eq "G cluster IDs: 8 distinct IDs are accepted with the archive bound 8" "$(lib dc_emr_cluster_ids "$GN" 8 2>&1 | grep -c .)" 8
mkdir -p "$GN/pipeline/9"
printf 'clusterId=j-NINE00000009\r\n' > "$GN/pipeline/9/run-summary.txt"
rc=0
out="$(lib dc_emr_cluster_ids "$GN" 8 2> "$G/nine.err")" || rc=$?
expect_eq "G cluster IDs: 9 distinct IDs refuse with the bound 8 and print no ID" "rc=$rc out=[$out] $(cat "$G/nine.err")" \
  "rc=2 out=[] ==> [t] REFUSED: 9 distinct EMR cluster IDs found, above the bound of 8"
rc=0
out="$(lib dc_emr_cluster_ids "$G/none" 8 j-1 2>&1)" || rc=$?
expect_has "G cluster IDs: a malformed explicit ID refuses" "rc=$rc $out" "rc=2 ==> [t] REFUSED: an EMR cluster ID must be j-[A-Z0-9]{8,20}, got 'j-1'"
# archive-evidence.sh (read as text, never executed): the bound is 8, the IDs come from
# dc_emr_cluster_ids, and every CloudWatch export comes after it.
# a_line <file> <ERE>: the first non-comment line number matching, or 0.
a_line() { local n; n="$(grep -nE -- "$2" "$1" | grep -vE '^[0-9]+:[[:blank:]]*#' | head -n 1 | cut -d: -f1)"; printf '%s' "${n:-0}"; }
# order_ok <file> <ERE>...: 0 when every ERE matches a code line, in increasing line order.
order_ok() {
  local f="$1" prev=0 n re
  shift
  for re in "$@"; do
    n="$(a_line "$f" "$re")"
    [ "$n" != 0 ] && [ "$n" -gt "$prev" ] || return 1
    prev="$n"
  done
}
# check_order <id> <file> <ERE>...: pass when order_ok holds, and (mutation control) order_ok
# fails on every copy of <file> that lacks the matched line of one of the EREs.
check_order() {
  local id="$1" f="$2" mut="$work/mutant.sh" n re survived=''
  shift 2
  if order_ok "$f" "$@"; then pass "$id"; else flunk "$id" "lines missing or out of order in ${f##*/}"; return 0; fi
  for re in "$@"; do
    n="$(a_line "$f" "$re")"
    sed "${n}d" "$f" > "$mut"
    if order_ok "$mut" "$@"; then survived+=" $n"; fi
  done
  if [ -z "$survived" ]; then pass "$id (mutation control: fails without any one of its $# lines)"; else flunk "$id (mutation control)" "still passes with line(s)$survived removed"; fi
}
expect_eq "G archive-evidence.sh: MAX_METRIC_CLUSTERS is 8" "$(grep -E '^readonly MAX_METRIC_CLUSTERS=' "$ARCHIVER")" "readonly MAX_METRIC_CLUSTERS=8"
check_order "G archive-evidence.sh: explicit IDs bounded before the sts call" "$ARCHIVER" \
  '^\s*--metrics-cluster-id\) need_value "\$@"; metric_clusters\+=\("\$2"\)' \
  'dc_emr_cluster_ids /dev/null "\$MAX_METRIC_CLUSTERS" "\$\{metric_clusters\[@\]\}"' \
  '^\s*\[ -z "\$metrics_from" \] \|\| aws_ready$'
check_order "G archive-evidence.sh: cluster IDs are gathered and bounded before any CloudWatch export" "$ARCHIVER" \
  '^\s*dc_step METRICS$' \
  '^\s*cluster_lines="\$\(dc_emr_cluster_ids "\$dir" "\$MAX_METRIC_CLUSTERS" "\$\{metric_clusters\[@\]\}"\)" \|\| exit 2$' \
  '^\s*dc_cw_export "\$dir/metrics" ' \
  '^\s*dc_cw_export_dimension "\$dir/metrics" AWS/ElasticMapReduce JobFlowId "\$c" "\$metrics_from" "\$metrics_to" "\$metrics_period"'
expect_eq "G archive-evidence.sh: no CloudWatch call before the bound (first export line after dc_emr_cluster_ids)" \
  "$([ "$(a_line "$ARCHIVER" 'dc_cw_export(_dimension)? ')" -gt "$(a_line "$ARCHIVER" 'cluster_lines="\$\(dc_emr_cluster_ids ')" ] && echo after || echo before)" after
# WO-15-EA-I-R2 finding 4: aws_ready turns on dc_awsj's masking with the profile before its first
# AWS call; every later dc_awsj (CloudWatch export, upload) runs after aws_ready.
check_order "G archive-evidence.sh: the profile is the dc_awsj mask value before the sts call" "$ARCHIVER" \
  '^aws_ready\(\) \{$' '^  dc_only_profile_credentials$' '^  DC_AWS_MASK_VALUE="\$AWS_PROFILE"$' '^  DC_AWS_MASK_NAME=AWS_PROFILE$' \
  '^  caller="\$\(dc_awsj sts get-caller-identity '
expect_eq "G archive-evidence.sh: the first dc_awsj line is the sts call inside aws_ready" \
  "$(a_line "$ARCHIVER" 'dc_awsj ')" "$(a_line "$ARCHIVER" '^  caller="\$\(dc_awsj sts get-caller-identity ')"
expect_eq "G archive-evidence.sh: no direct AWS CLI command line (dc_awsj only)" \
  "$(grep -vE '^[[:blank:]]*#' "$ARCHIVER" | grep -cE '(^|[;&|][[:blank:]]*|^[[:blank:]]*)(timeout [^ ]+ )?aws [a-z]')" 0
check_order "G deploy-common.sh: with a mask value dc_awsj sends stderr through sc_mask_value" "$LIB/deploy-common.sh" \
  '^dc_awsj\(\) \{$' '^  if \[ -z "\$\{DC_AWS_MASK_VALUE:-\}" \]; then$' '"\$@" 2> "\$errf" \|\| rc=\$\?$' \
  '^  sc_mask_value "\$DC_AWS_MASK_VALUE" "\$\{DC_AWS_MASK_NAME:-AWS_PROFILE\}" < "\$errf" >&2$' '^  return "\$rc"$'

# ------------------------------------------------------------------ P: run-bounded-pipeline.sh wiring
# Read as text only (only deploy-engineer may execute it). Each check_order also proves, on a
# mutated copy, that removing the wiring makes the check fail.
expect_eq "P --approved-resolved-sha256 is parsed" \
  "$(grep -cE '^    --approved-resolved-sha256\) need_value "\$@"; approved_resolved_sha="\$2"; shift 2 ;;$' "$PIPE_RUNNER")" 1
# WO-15-EA-I-R2: SC_CFG_DEFER_ENV is reset, then --evidence-root, --cluster-id, and --run-id go
# through sc_cfg_arg (validated, deferred, and in the digest), all before the configuration is read.
check_order "P SC_CFG_DEFER_ENV is reset and every argument value goes through sc_cfg_arg before the configuration is read" "$PIPE_RUNNER" \
  "^SC_CFG_DEFER_ENV=''$" \
  '^  sc_cfg_arg --evidence-root EVIDENCE_ROOT "\$evidence_root_arg" ' \
  '^  sc_cfg_arg --cluster-id EMR_CLUSTER_ID "\$cluster_id_arg" '"'"'\^j-\[A-Z0-9\]\{8,20\}\$'"'"' ' \
  '^  sc_cfg_arg --run-id RUN_ID "\$run_id_arg" "\$SC_RUN_ID_RE" ' \
  '^  sc_load_config "\$config"$' '^  sc_load_config "\$config" SC_SPARK_RUN_KEYS$'
expect_eq "P the runner never writes SC_CFG_ARG or SC_CFG_DEFER_ENV other than through sc_cfg_arg and the reset" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -cE 'SC_CFG_ARG\[[A-Z_]+\]=|SC_CFG_DEFER_ENV=')" 1
expect_eq "P the --cluster-id value checked for the digest is the one the run uses" \
  "$(grep -cE '^cluster_id="\$\{cluster_id_arg:-\$\(sc_cfg_or EMR_CLUSTER_ID '"''"'\)\}"$' "$PIPE_RUNNER")" 1
# Every other caller of sc_load_config resets SC_CFG_DEFER_ENV right before it (read as text only).
for caller in run-local-pipeline.sh cleanup.sh run-embedding-ingestion.sh lib/serving-load.sh; do
  check_order "P $caller resets SC_CFG_DEFER_ENV before sc_load_config" "$SCRIPTS/$caller" \
    "^[[:blank:]]*SC_CFG_DEFER_ENV=''$" '^[[:blank:]]*sc_load_config "\$config"'
done
expect_eq "P every sc_load_config caller is covered (no other script calls it)" \
  "$(cd "$SCRIPTS" && grep -lE '^[[:blank:]]*sc_load_config ' -- *.sh lib/*.sh | LC_ALL=C sort | tr '\n' ' ')" \
  "cleanup.sh lib/serving-load.sh run-bounded-pipeline.sh run-embedding-ingestion.sh run-local-pipeline.sh "
check_order "P sc_cfg_env_note runs after the configuration is read and before validation" "$PIPE_RUNNER" \
  '^  sc_load_config "\$config" SC_SPARK_RUN_KEYS$' '^sc_cfg_env_note$' '^region="\$\(sc_cfg AWS_REGION\)"$'
check_order "P the evidence root comes from sc_evidence_root (argument first, then EVIDENCE_ROOT)" "$PIPE_RUNNER" \
  '^  evidence_root="\$\(sc_evidence_root "\$evidence_root_arg"\)" \|\| exit 2$' "^  evidence_root_src='--evidence-root'$" \
  '^  evidence_root="\$\(sc_evidence_root "\$\(sc_cfg EVIDENCE_ROOT\)"\)" \|\| exit 2$'
check_order "P the resolved digest is computed and printed before either dry run ends" "$PIPE_RUNNER" \
  '^  evidence_root="\$\(sc_evidence_root "\$\(sc_cfg EVIDENCE_ROOT\)"\)"' '^resolved_sha="\$\(sc_resolved_sha256\)"$' \
  '^sc_step "RESOLVED sha256=\$resolved_sha"$' '^    sc_step "DONE mode=dry-run aws_calls=0"$' '^    sc_step "DONE mode=dry-run pipeline=spark aws_calls=0"$'
check_order "P --execute checks both approvals before any AWS call" "$PIPE_RUNNER" \
  '^\[ "\$approved_sha" = "\$config_sha" \] \|\| sc_die' '^sc_check_resolved_approval "\$approved_resolved_sha" "\$resolved_sha"$' \
  '^command -v aws ' '^sc_aws_out actual_account "sts get-caller-identity" awsc sts get-caller-identity '
check_order "P an environment-sourced profile is the mask value" "$PIPE_RUNNER" \
  '^if \[ -n "\$\{SC_CFG_ENV\[AWS_PROFILE\]:-\}" \]; then$' '^  profile_mask="\$profile"$' '^  profile_mask_name="\$\{SC_CFG_ENV\[AWS_PROFILE\]\}"$'
check_order "P awsc sends AWS CLI stderr through sc_mask_value" "$PIPE_RUNNER" \
  '^awsc\(\) \{$' '"\$@" 2> "\$errf" \| tr -d '"'"'\\r'"'"' \|\| rc=\$\?$' \
  '^  sc_mask_value "\$profile_mask" "\$profile_mask_name" < "\$errf" >&2$' '^  return "\$rc"$'
expect_eq "P awsc is the only AWS CLI invocation (no direct 'aws' command line)" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -cE '^[[:blank:]]*(timeout [^ ]+ )?aws ')" 1
check_order "P the evidence gets run-config.env.txt and the resolved list before any AWS call" "$PIPE_RUNNER" \
  '^mkdir -p -- "\$evidence/steps" ' '^sc_write_cfg_env "\$evidence/run-config.env.txt" "\$evidence_root"$' \
  '^sc_resolved_lines > "\$evidence/run-config.resolved.txt"$' '^sc_step "AWS-IDENTITY"$'
expect_eq "P run-config.env.txt is written unconditionally (not only when an env: key exists)" \
  "$(grep -cE 'SC_CFG_ENV\[@\]\}" -eq 0 \] \|\| sc_write_cfg_env' "$PIPE_RUNNER")" 0
expect_eq "P both run summaries record the resolved digest and the evidence root" \
  "$(grep -cF "printf 'resolvedConfigSha256=%s\\nevidenceRoot=%s\\n' \"\$resolved_sha\" \"\$evidence_root\"" "$PIPE_RUNNER")" 2

# ------------------------------------------------------------------ V: EMR cluster verification (WO-15-EA-R4)
# Incident: --execute refused a 3-node cluster with "cluster requests 0 instances; bound is 2..3".
# The AWS CLI v2 (aws-cli/2.39.6) has no 'emr list-instance-groups' subcommand: it exits 252 with
# "Found invalid choice", and the runner read that call through a process substitution, which
# drops the exit status, so the loop saw no rows. The stub 'aws' below answers like that CLI: an
# unknown subcommand (list-instance-groups included) gets the observed invalid-choice error and
# rc 252; describe-cluster answers Cluster.InstanceGroups rows (STUB_GROUPS, printf %b) for the
# exact query, or fails with rc 254 (STUB_MODE=fail); s3 ls answers per STUB_MODE. Every call is
# logged. The helpers under test are sourced from the library copy; no script is executed.
EV="$work/emrv"
mkdir -p "$EV/bin" "$EV/tmp"
cat > "$EV/bin/aws" << 'STUB'
#!/usr/bin/env bash
while [ "$#" -gt 0 ]; do
  case "$1" in --region | --profile | --cli-connect-timeout | --cli-read-timeout) shift 2 ;; *) break ;; esac
done
printf '%s\n' "$*" >> "$STUB_LOG"
case "$1 ${2:-}" in
  'emr describe-cluster')
    if [ "${STUB_MODE:-ok}" = fail ]; then
      printf '\nAn error occurred (AccessDeniedException) when calling the ListInstanceGroups operation: stub-denied-detail\n' >&2
      exit 254
    fi
    case " $* " in
      *" --query Cluster.InstanceGroups[].[InstanceGroupType,InstanceType,RequestedInstanceCount,RunningInstanceCount] --output text "*) ;;
      *) printf 'stub: unexpected describe-cluster arguments: %s\n' "$*" >&2; exit 99 ;;
    esac
    printf '%b' "${STUB_GROUPS:-}"
    exit 0
    ;;
  's3 ls')
    case "${STUB_MODE:-ok}" in
      empty) exit 1 ;;
      denied) printf 'An error occurred (AccessDenied) when calling the ListObjectsV2 operation: Access Denied\n' >&2; exit 1 ;;
      nobucket) printf 'An error occurred (NoSuchBucket) when calling the ListObjectsV2 operation: The specified bucket does not exist\n' >&2; exit 254 ;;
      *) printf '%b' "${STUB_LS:-}"; exit 0 ;;
    esac
    ;;
esac
# aws-cli/2.39.6 for a subcommand it does not have (observed for 'emr list-instance-groups', rc 252).
printf "\naws: [ERROR]: An error occurred (ParamValidation): argument operation: Found invalid choice '%s'\n\nusage: aws [options] <command> <subcommand> [<subcommand> ...] [parameters]\n" "${2:-}" >&2
exit 252
STUB
chmod +x "$EV/bin/aws"
# ev_count <max> [raw]: sc_emr_instance_count through an awsc-like wrapper (Region option, CR
# removed, pipefail); 'raw' passes the stub's bytes through unchanged (CRLF rows).
ev_count() {
  tawsc() { aws --region us-east-1 --cli-connect-timeout 15 --cli-read-timeout 10 "$@" | tr -d '\r'; }
  rawaws() { aws --region us-east-1 "$@"; }
  local fn=tawsc
  [ "${2:-}" != raw ] || fn=rawaws
  sc_emr_instance_count "$fn" j-ABCDEFGH1234 m5.xlarge,m5.large "$1"
  printf 'instances=%s running=%s groups=%s' "$SC_EMR_INSTANCES" "$SC_EMR_RUNNING" "$SC_EMR_GROUPS"
}
# ev_old_count: the CLUSTER-VERIFY instance loop as it was before this repair (awsc -> tawsc), so
# the control below shows the stub reproduces the incident.
ev_old_count() {
  tawsc() { aws --region us-east-1 "$@" | tr -d '\r'; }
  local allowed_types=m5.xlarge max_instances=3 cluster_id=j-ABCDEFGH1234 instances=0 itype icount
  while read -r itype icount; do
    [ -n "${itype:-}" ] || continue
    [[ ",$allowed_types," == *",$itype,"* ]] || sc_die "instance type $itype is not in EMR_ALLOWED_INSTANCE_TYPES"
    instances=$((instances + icount))
  done < <(tawsc emr list-instance-groups --cluster-id "$cluster_id" \
    --query 'InstanceGroups[].[InstanceType,RequestedInstanceCount]' --output text)
  [ "$instances" -ge 2 ] && [ "$instances" -le "$max_instances" ] || sc_die "cluster requests $instances instances; bound is 2..$max_instances"
}
# ev <mode> <groups> <function> [args...]: runs the function against the stub; prints rc and its
# stdout and stderr on one line (the call log is reset first).
ev() {
  local mode="$1" groups="$2" rc=0 out
  shift 2
  : > "$EV/calls"
  out="$(export PATH="$EV/bin:$PATH" TMPDIR="$EV/tmp" STUB_LOG="$EV/calls" STUB_MODE="$mode" STUB_GROUPS="$groups"
    lib "$@" 2>&1)" || rc=$?
  printf 'rc=%s %s' "$rc" "$(printf '%s' "$out" | tr '\r\n' '  ')"
}
G3='MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t2\t2\n'
got="$(ev ok "$G3" ev_old_count)"
expect_has "V control: the pre-repair list-instance-groups loop reads the CLI's rc 252 as 0 instances (the incident)" "${got:0:5}|$got" \
  "rc=2 |"
expect_has "V control: the pre-repair refusal is the incident's message" "$got" "==> [t] REFUSED: cluster requests 0 instances; bound is 2..3"
expect_has "V control: the stub rejects list-instance-groups like aws-cli/2.39.6" "$got" "Found invalid choice 'list-instance-groups'"
expect_eq "V a 3-node cluster (1 MASTER + 2 CORE) counts 3 requested instances" "$(ev ok "$G3" ev_count 3)" \
  "rc=0 instances=3 running=3 groups=MASTER:m5.xlarge:1/1 CORE:m5.xlarge:2/2"
expect_eq "V describe-cluster is the only call (never list-instance-groups), with the instance-group query" "$(cat "$EV/calls")" \
  "emr describe-cluster --cluster-id j-ABCDEFGH1234 --query Cluster.InstanceGroups[].[InstanceGroupType,InstanceType,RequestedInstanceCount,RunningInstanceCount] --output text"
expect_eq "V the lower bound is inclusive (2 instances)" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.large\t1\t0\n' ev_count 3)" \
  "rc=0 instances=2 running=1 groups=MASTER:m5.xlarge:1/1 CORE:m5.large:1/0"
expect_eq "V CRLF rows from the Windows CLI are counted" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\r\nCORE\tm5.xlarge\t2\t2\r\n' ev_count 3 raw)" \
  "rc=0 instances=3 running=3 groups=MASTER:m5.xlarge:1/1 CORE:m5.xlarge:2/2"
expect_eq "V 4 requested instances refuse with bound 2..3" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t3\t3\n' ev_count 3)" \
  "rc=2 ==> [t] REFUSED: cluster requests 4 instances; bound is 2..3"
expect_eq "V 1 requested instance refuses with bound 2..3" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\n' ev_count 3)" \
  "rc=2 ==> [t] REFUSED: cluster requests 1 instances; bound is 2..3"
expect_eq "V a TASK group counts toward the bound" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t2\t2\nTASK\tm5.xlarge\t1\t0\n' ev_count 3)" \
  "rc=2 ==> [t] REFUSED: cluster requests 4 instances; bound is 2..3"
expect_eq "V an instance type outside EMR_ALLOWED_INSTANCE_TYPES refuses" "$(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.4xlarge\t1\t1\n' ev_count 3)" \
  "rc=2 ==> [t] REFUSED: instance type m5.4xlarge is not in EMR_ALLOWED_INSTANCE_TYPES"
for c in "empty||" "missing (None)|None\n|" "blank lines only|\n\n|"; do
  IFS='|' read -r cname cgroups _ <<< "$c"
  got="$(ev ok "$cgroups" ev_count 3)"
  if [[ "$got" == "rc=2 ==> [t] REFUSED: emr describe-cluster returned no Cluster.InstanceGroups for j-ABCDEFGH1234 (empty or missing; an instance-fleet cluster is not supported)"* &&
    "$got" != *"0 instances"* ]]; then
    pass "V no instance groups ($cname) refuses explicitly, never as 0 instances"
  else
    flunk "V no instance groups ($cname) refuses explicitly, never as 0 instances" "$got"
  fi
done
for c in "3 fields|MASTER\tm5.xlarge\t1\n" "count None|MASTER\tm5.xlarge\tNone\t1\n" "5 fields|MASTER\tm5.xlarge\t1\t1\tx\n" "lower-case group|master\tm5.xlarge\t1\t1\n"; do
  IFS='|' read -r cname cgroups <<< "$c"
  expect_has "V a malformed instance-group row ($cname) refuses" "$(ev ok "$cgroups" ev_count 3)" \
    "rc=2 ==> [t] REFUSED: emr describe-cluster returned a malformed instance-group row for j-ABCDEFGH1234:"
done
got="$(ev fail "$G3" ev_count 3)"
expect_has "V a failing describe-cluster refuses with the exit code and the CLI's own error text" "$got" \
  "rc=2 ==> [t] REFUSED: emr describe-cluster --cluster-id j-ABCDEFGH1234 (instance groups) failed (AWS CLI exit 254): An error occurred (AccessDeniedException) when calling the ListInstanceGroups operation: stub-denied-detail"
if [[ "$got" == *"0 instances"* || "$got" == *"instances="* ]]; then flunk "V a failing describe-cluster is never counted" "$got"; else pass "V a failing describe-cluster is never counted"; fi
expect_eq "V the helpers leave no temporary file" "$(find "$EV/tmp" -type f | wc -l | tr -d ' ')" 0
# sc_aws_out: output into the variable, CLI warnings passed on; a failure refuses with the real error.
# shellcheck disable=SC2016 # expanded inside the library subshell
EV_OUT='sc_aws_out v "emr describe-cluster" aws emr describe-cluster --cluster-id j-ABCDEFGH1234 --query Cluster.InstanceGroups[].[InstanceGroupType,InstanceType,RequestedInstanceCount,RunningInstanceCount] --output text; printf "v=[%s]" "$v"'
expect_eq "V sc_aws_out captures stdout into the variable (CR removed)" "$(ev ok 'CORE\tm5.xlarge\t2\t2\r\n' eval "$EV_OUT")" "rc=0 v=[CORE"$'\t'"m5.xlarge"$'\t'"2"$'\t'"2]"
# shellcheck disable=SC2016 # expanded inside the library subshell
got="$(ev ok '' eval 'sc_aws_out v "emr list-instance-groups" aws emr list-instance-groups --cluster-id j-ABCDEFGH1234; echo "reached v=[$v]"')"
expect_has "V sc_aws_out refuses the CLI's rc 252 with its error text" "$got" \
  "rc=2 ==> [t] REFUSED: emr list-instance-groups failed (AWS CLI exit 252): aws: [ERROR]: An error occurred (ParamValidation): argument operation: Found invalid choice 'list-instance-groups' | usage: aws"
if [[ "$got" == *reached* ]]; then flunk "V sc_aws_out stops the caller on failure" "$got"; else pass "V sc_aws_out stops the caller on failure"; fi
# shellcheck disable=SC2016 # expanded inside the library subshell
expect_eq "V sc_aws_out names a failure without error text" "$(ev ok '' eval 'sc_aws_out v "x" false')" "rc=2 ==> [t] REFUSED: x failed (AWS CLI exit 1): no error output"
# sc_s3_ls: exit 1 without error text is an empty listing; any other failure refuses.
# shellcheck disable=SC2016 # expanded inside the library subshell
# (The explicit '|| exit' stands in for the runner's set -e, which a caller's '||' context disables.)
EV_LS='l="$(sc_s3_ls "s3 ls s3://b/p/" aws s3 ls s3://b/p/)" || exit $?; printf "listed=[%s]" "$l"'
expect_eq "V sc_s3_ls: an empty prefix (exit 1, no error text) is an empty listing" "$(ev empty '' eval "$EV_LS")" "rc=0 listed=[]"
expect_eq "V sc_s3_ls: a listing is printed" "$(export STUB_LS='                           PRE run_id=x/\n'; ev ok '' eval "$EV_LS")" "rc=0 listed=[                           PRE run_id=x/]"
expect_has "V sc_s3_ls: exit 1 with error text (AccessDenied) refuses" "$(ev denied '' eval "$EV_LS")" \
  "rc=2 ==> [t] REFUSED: s3 ls s3://b/p/ failed (AWS CLI exit 1): An error occurred (AccessDenied) when calling the ListObjectsV2 operation: Access Denied"
expect_has "V sc_s3_ls: another exit code refuses" "$(ev nobucket '' eval "$EV_LS")" "rc=2 ==> [t] REFUSED: s3 ls s3://b/p/ failed (AWS CLI exit 254): An error occurred (NoSuchBucket)"
if [[ "$(ev denied '' eval "$EV_LS")" == *listed=* ]]; then flunk "V sc_s3_ls: a failed listing is never read as empty" "listed"; else pass "V sc_s3_ls: a failed listing is never read as empty"; fi
# The runner (read as text only): no list-instance-groups call, no process substitution, and every
# other parsed AWS read goes through sc_aws_out or sc_s3_ls.
expect_eq "V run-bounded-pipeline.sh never calls emr list-instance-groups" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -c 'list-instance-groups' || true)" 0
expect_eq "V run-bounded-pipeline.sh has no process substitution (it drops the exit status)" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -cF '< <(' || true)" 0
expect_eq "V every remaining \$(awsc ...) is a guarded poll, head-object, or final-state read" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -F '$(awsc' | grep -cvE '^[[:blank:]]*if (remote|s)="\$\(awsc |\|\| echo UNKNOWN\)"$' || true)" 0
check_order "V CLUSTER-VERIFY counts instances through sc_emr_instance_count after the state checks" "$PIPE_RUNNER" \
  '^sc_step "CLUSTER-VERIFY"$' \
  '^sc_aws_out c_desc "emr describe-cluster --cluster-id \$cluster_id \(state\)" awsc emr describe-cluster ' \
  '^read -r c_state c_release c_protected c_log_uri <<< "\$c_desc"' \
  '^\[ "\$c_state" = WAITING \] \|\| sc_die' \
  '^sc_emr_instance_count awsc "\$cluster_id" "\$allowed_types" "\$max_instances"$' \
  '^instances="\$SC_EMR_INSTANCES"$' \
  '^sc_step "STAGE"$'
for v in 'actual_account "sts get-caller-identity" awsc sts get-caller-identity ' 'ids "emr list-clusters --active" awsc emr list-clusters ' \
  'c_idle "emr get-auto-termination-policy --cluster-id $cluster_id" awsc emr get-auto-termination-policy ' \
  'c_max "emr get-managed-scaling-policy --cluster-id $cluster_id" awsc emr get-managed-scaling-policy ' \
  'busy "emr list-steps --cluster-id $cluster_id" awsc emr list-steps '; do
  expect_eq "V ${v%% *} is read through sc_aws_out" "$(grep -cF "sc_aws_out $v" "$PIPE_RUNNER")" 1
done
expect_eq "V staging uploads and add-steps go through sc_aws_out" \
  "$(grep -cE '^[[:blank:]]*sc_aws_out (cp_out "s3 cp to \$dst" awsc s3 cp |ids "emr add-steps --cluster-id \$cluster_id" awsc_in_work emr add-steps )' "$PIPE_RUNNER")" 2
expect_eq "V both s3 ls reads go through sc_s3_ls" "$(grep -cE '"\$\(sc_s3_ls "s3 ls \$(snap_prefix/|summary_uri)" awsc s3 ls ' "$PIPE_RUNNER")" 2

# ------------------------------------------------------------------ J: emr add-steps payload (WO-15-EA-R5)
# Incident: --execute on a WAITING cluster failed at 'emr add-steps --steps file://steps.json' with
# 'Unknown parameter in [0]: "HadoopJarStep", must be one of: Type, Name, ActionOnFailure, Jar,
# Args, MainClass, Properties, LogUri, EncryptionKeyArn' (aws-cli/2.39.6). --steps is an AWS CLI
# customization that takes FLAT step objects and builds HadoopJarStep itself; the runner had sent
# the API's nested StepConfig shape. The steps.json of both arms is generated here through the
# library builder (sc_emr_steps_json, sourced from the library copy) with the runner's argument
# layout, then checked: exactly three steps, only keys the CLI accepts (J_CLI_STEP_KEYS, pinned
# from the CLI's own message above), Type CUSTOM_JAR, Jar command-runner.jar, ActionOnFailure
# CANCEL_AND_WAIT, no HadoopJarStep anywhere, and Name and Args equal to an expectation built
# independently with jq -R (j_list). A control runs the pre-repair builder on the same inputs: the
# check refuses it, and its Args are the same (the repair changes the shape, not the arguments).
J_CLI_STEP_KEYS='Type Name ActionOnFailure Jar Args MainClass Properties LogUri EncryptionKeyArn'
JD="$work/emr-steps"
mkdir -p "$JD"
# j_problems <steps.json>: one line per problem; nothing when the file is a valid --steps payload.
j_problems() {
  jq -r --arg allowed "$J_CLI_STEP_KEYS" '
    ($allowed | split(" ")) as $ok
    | if type != "array" then "steps.json is not a JSON array"
      else
        (if length != 3 then "steps.json has \(length) steps, want 3" else empty end),
        ([.. | objects | select(has("HadoopJarStep"))] | if length > 0 then "HadoopJarStep (the API shape) is present; aws emr add-steps --steps rejects it" else empty end),
        (to_entries[] | .key as $i | .value
          | if type != "object" then "step \($i) is not an object"
            else
              ((keys_unsorted - $ok)[] as $k | "step \($i): key \($k) is not accepted by --steps (allowed: \($allowed))"),
              (if .Type != "CUSTOM_JAR" then "step \($i): Type is \(.Type | tojson), want \"CUSTOM_JAR\"" else empty end),
              (if .Jar != "command-runner.jar" then "step \($i): Jar is \(.Jar | tojson), want \"command-runner.jar\"" else empty end),
              (if .ActionOnFailure != "CANCEL_AND_WAIT" then "step \($i): ActionOnFailure is \(.ActionOnFailure | tojson)" else empty end),
              (if (.Name | type) != "string" then "step \($i): Name is not a string" else empty end),
              (if (.Args | type) != "array" or ((.Args // []) | any(.[]; type != "string")) then "step \($i): Args is not a list of strings" else empty end)
            end)
      end' "$1" 2>&1 || printf 'steps.json is not valid JSON\n'
}
# j_list <arg...>: the arguments as a JSON array of strings, encoded by jq -R (one argument per
# line; the test arguments have no newline), not by the builder's own escaping.
j_list() { printf '%s\n' "$@" | jq -R . | jq -s -c .; }
# j_expect <name 1> <name 2> <name 3> <jar s3> <remote jar> <conf s3> <remote conf> <fetch s>
#          <pipeline arg...>: the expected [{Name, ActionOnFailure, Args}], built with j_list.
j_expect() {
  local n1="$1" n2="$2" n3="$3" js="$4" rj="$5" cs="$6" rc="$7" fs="$8" a1 a2 a3
  shift 8
  a1="$(j_list timeout --kill-after=10s "${fs}s" aws s3 cp --only-show-errors "$js" "$rj")"
  a2="$(j_list timeout --kill-after=10s "${fs}s" aws s3 cp --only-show-errors "$cs" "$rc")"
  a3="$(j_list "$@")"
  jq -n -c --arg n1 "$n1" --arg n2 "$n2" --arg n3 "$n3" --argjson a1 "$a1" --argjson a2 "$a2" --argjson a3 "$a3" \
    '[{Name: $n1, ActionOnFailure: "CANCEL_AND_WAIT", Args: $a1}, {Name: $n2, ActionOnFailure: "CANCEL_AND_WAIT", Args: $a2},
      {Name: $n3, ActionOnFailure: "CANCEL_AND_WAIT", Args: $a3}]'
}
# The pre-repair builder (run-bounded-pipeline.sh at 620d488, step_json and its helpers, verbatim
# apart from the names), for the control only.
j_old_str() { local s="${1//\\/\\\\}"; s="${s//\"/\\\"}"; printf '"%s"' "$s"; }
j_old_args() {
  local first=1 a
  printf '['
  for a in "$@"; do
    [ "$first" = 1 ] || printf ','
    first=0
    j_old_str "$a"
  done
  printf ']'
}
j_old_step_json() {
  local name="$1"
  shift
  printf '{"Name":%s,"ActionOnFailure":"CANCEL_AND_WAIT","HadoopJarStep":{"Jar":"command-runner.jar","Args":%s}}' \
    "$(j_old_str "$name")" "$(j_old_args "$@")"
}
j_old_steps_json() {
  local js="$1" rj="$2" cs="$3" rc="$4" n1="$5" n2="$6" n3="$7"
  shift 7
  printf '[\n'
  j_old_step_json "$n1" aws s3 cp --only-show-errors "$js" "$rj"
  printf ',\n'
  j_old_step_json "$n2" aws s3 cp --only-show-errors "$cs" "$rc"
  printf ',\n'
  j_old_step_json "$n3" "$@"
  printf '\n]\n'
}
# The two arms, laid out as the runner's PLAN blocks build them (placeholder bucket and digests).
# One -D value carries a double quote and a backslash, so the JSON escaping is exercised.
JH_TOKEN="run-v1-$(printf 'ab%.0s' $(seq 32))"
JH_SHORT="${JH_TOKEN:7:12}"
JH_JAR_S3="s3://example-bucket/artifacts/hadoop/git=0123456789ab/jar-sha256=$(printf 'c%.0s' $(seq 64))/scholarchain-hadoop.jar"
JH_CONF_S3="s3://example-bucket/artifacts/hadoop/conf-sha256=$(printf 'd%.0s' $(seq 64))/hadoop-emr.xml"
JH_RJAR="/home/hadoop/scholarchain/$JH_TOKEN/scholarchain-hadoop.jar"
JH_RCONF="/home/hadoop/scholarchain/$JH_TOKEN/hadoop-emr.xml"
JH_NAMES=("scholarchain $JH_SHORT 1/3 fetch-jar" "scholarchain $JH_SHORT 2/3 fetch-conf" "scholarchain $JH_SHORT 3/3 hadoop-pipeline-full")
JH_ARGS=(timeout --kill-after=60s 7200s hadoop jar "$JH_RJAR" scholarchain.hadoop.jobs.HadoopPipeline -conf "$JH_RCONF"
  -D "scholarchain.run.id=run:v1:$(printf 'ab%.0s' $(seq 32))" -D 'scholarchain.input.dblp=s3://example-bucket/raw/dblp/sha256=ee/dblp.xml.gz,s3://example-bucket/raw/x'
  -D 'scholarchain.sample="quoted" back\slash' -D scholarchain.output.root=s3://example-bucket/out)
JS_NONCE="$(printf 'f%.0s' $(seq 64))"
JS_TOKEN="spark-$JS_NONCE"
JS_SHORT="${JS_NONCE:0:12}"
JS_JAR_S3="s3://example-bucket/artifacts/spark/git=0123456789ab/jar-sha256=$(printf 'c%.0s' $(seq 64))/scholarchain-spark.jar"
JS_CONF_S3="s3://example-bucket/artifacts/spark/conf-sha256=$(printf 'd%.0s' $(seq 64))/spark-emr-exp-a.conf"
JS_RJAR="/home/hadoop/scholarchain/$JS_TOKEN/scholarchain-spark.jar"
JS_RCONF="/home/hadoop/scholarchain/$JS_TOKEN/spark-emr-exp-a.conf"
JS_NAMES=("scholarchain $JS_SHORT 1/3 fetch-jar" "scholarchain $JS_SHORT 2/3 fetch-job-config" "scholarchain $JS_SHORT 3/3 spark-collaboration")
JS_ARGS=(timeout --kill-after=60s 7200s
  spark-submit --deploy-mode client --class scholarchain.spark.jobs.CollaborationPipeline --name "scholarchain-$JS_TOKEN"
  --driver-memory 4g --executor-memory 8g --executor-cores 4
  --conf spark.dynamicAllocation.enabled=true --conf spark.dynamicAllocation.maxExecutors=6
  --conf spark.yarn.maxAppAttempts=1 --conf spark.cleaner.referenceTracking.cleanCheckpoints=true
  "$JS_RJAR" --config "$JS_RCONF" --hadoop-export s3://example-bucket/raw/spark/hadoop-export/tree-sha256=aa
  --er-decisions s3://example-bucket/raw/spark/er-decisions/tree-sha256=bb --output-root s3://example-bucket/out
  --checkpoint-dir "hdfs:///scholarchain/checkpoints/$JS_TOKEN" --path-benchmarks s3://example-bucket/raw/spark/path-benchmarks/tree-sha256=cc/b.tsv
  --nonce "$JS_NONCE" --code-version git-0123456789ab --snapshot dblp-2025-01)
# The fetch timeout the runner passes (its validated AWS_CLI_TIMEOUT_SECONDS; 60 in every
# infra/runs configuration).
J_FETCH=60
lib sc_emr_steps_json "$JH_JAR_S3" "$JH_RJAR" "$JH_CONF_S3" "$JH_RCONF" "$J_FETCH" "${JH_NAMES[@]}" "${JH_ARGS[@]}" > "$JD/hadoop.json"
lib sc_emr_steps_json "$JS_JAR_S3" "$JS_RJAR" "$JS_CONF_S3" "$JS_RCONF" "$J_FETCH" "${JS_NAMES[@]}" "${JS_ARGS[@]}" > "$JD/spark.json"
j_old_steps_json "$JH_JAR_S3" "$JH_RJAR" "$JH_CONF_S3" "$JH_RCONF" "${JH_NAMES[@]}" "${JH_ARGS[@]}" > "$JD/hadoop.old.json"
j_old_steps_json "$JS_JAR_S3" "$JS_RJAR" "$JS_CONF_S3" "$JS_RCONF" "${JS_NAMES[@]}" "${JS_ARGS[@]}" > "$JD/spark.old.json"
JH_WANT="$(j_expect "${JH_NAMES[@]}" "$JH_JAR_S3" "$JH_RJAR" "$JH_CONF_S3" "$JH_RCONF" "$J_FETCH" "${JH_ARGS[@]}")"
JS_WANT="$(j_expect "${JS_NAMES[@]}" "$JS_JAR_S3" "$JS_RJAR" "$JS_CONF_S3" "$JS_RCONF" "$J_FETCH" "${JS_ARGS[@]}")"
expect_eq "J the library's SC_EMR_STEP_KEYS is the key list aws-cli/2.39.6 accepts for --steps" \
  "$(lib eval 'printf "%s" "$SC_EMR_STEP_KEYS"')" "$J_CLI_STEP_KEYS"
for arm in hadoop spark; do
  expect_eq "J $arm: steps.json is a valid flattened --steps payload (3 steps, allowed keys, CUSTOM_JAR, command-runner.jar)" \
    "$(j_problems "$JD/$arm.json")" ""
  expect_eq "J $arm: every step has exactly Type, Name, ActionOnFailure, Jar, Args, in that order" \
    "$(jq -c '[.[] | keys_unsorted] | unique' "$JD/$arm.json")" '[["Type","Name","ActionOnFailure","Jar","Args"]]'
done
expect_eq "J hadoop: Name, ActionOnFailure, and Args equal the expectation (order included)" \
  "$(jq -c '[.[] | {Name, ActionOnFailure, Args}]' "$JD/hadoop.json")" "$JH_WANT"
expect_eq "J spark: Name, ActionOnFailure, and Args equal the expectation (order included)" \
  "$(jq -c '[.[] | {Name, ActionOnFailure, Args}]' "$JD/spark.json")" "$JS_WANT"
expect_eq "J hadoop step 1 is byte-identical to the golden line" "$(sed -n 2p "$JD/hadoop.json")" \
  "{\"Type\":\"CUSTOM_JAR\",\"Name\":\"scholarchain $JH_SHORT 1/3 fetch-jar\",\"ActionOnFailure\":\"CANCEL_AND_WAIT\",\"Jar\":\"command-runner.jar\",\"Args\":[\"timeout\",\"--kill-after=10s\",\"${J_FETCH}s\",\"aws\",\"s3\",\"cp\",\"--only-show-errors\",\"$JH_JAR_S3\",\"$JH_RJAR\"]},"
expect_eq "J spark step 2 is byte-identical to the golden line" "$(sed -n 3p "$JD/spark.json")" \
  "{\"Type\":\"CUSTOM_JAR\",\"Name\":\"scholarchain $JS_SHORT 2/3 fetch-job-config\",\"ActionOnFailure\":\"CANCEL_AND_WAIT\",\"Jar\":\"command-runner.jar\",\"Args\":[\"timeout\",\"--kill-after=10s\",\"${J_FETCH}s\",\"aws\",\"s3\",\"cp\",\"--only-show-errors\",\"$JS_CONF_S3\",\"$JS_RCONF\"]},"
# WO-15-EA-I5: the two fetch steps are bounded (R-P13-SH-AWS-TIMEOUT) and the pipeline step is
# unchanged: step 3 is byte-identical to the line the pre-I5 builder printed, rebuilt here from
# its format with the name and Args encoded by jq (j_list).
for arm in hadoop spark; do
  expect_eq "J $arm: steps 1 and 2 start with timeout --kill-after=10s ${J_FETCH}s, then aws s3 cp" \
    "$(jq -c '[.[0:2][] | .Args[0:6]] | unique' "$JD/$arm.json")" \
    "[[\"timeout\",\"--kill-after=10s\",\"${J_FETCH}s\",\"aws\",\"s3\",\"cp\"]]"
done
JH_STEP3="$(printf '{"Type":"CUSTOM_JAR","Name":%s,"ActionOnFailure":"CANCEL_AND_WAIT","Jar":"command-runner.jar","Args":%s}' \
  "$(printf '%s' "${JH_NAMES[2]}" | jq -R -c .)" "$(j_list "${JH_ARGS[@]}")")"
JS_STEP3="$(printf '{"Type":"CUSTOM_JAR","Name":%s,"ActionOnFailure":"CANCEL_AND_WAIT","Jar":"command-runner.jar","Args":%s}' \
  "$(printf '%s' "${JS_NAMES[2]}" | jq -R -c .)" "$(j_list "${JS_ARGS[@]}")")"
expect_eq "J hadoop step 3 (the pipeline) is byte-identical to the golden line" "$(sed -n 4p "$JD/hadoop.json")" "$JH_STEP3"
expect_eq "J spark step 3 (the pipeline) is byte-identical to the golden line" "$(sed -n 4p "$JD/spark.json")" "$JS_STEP3"
for bad in 0 '' 60s -1 '6 0'; do
  j_out="$(lib sc_emr_steps_json "$JS_JAR_S3" "$JS_RJAR" "$JS_CONF_S3" "$JS_RCONF" "$bad" "${JS_NAMES[@]}" "${JS_ARGS[@]}" 2>&1)" && j_rc=0 || j_rc=$?
  expect_eq "J a fetch timeout of '$bad' is refused (nonzero rc, the bound's message)" \
    "$([ "$j_rc" -ne 0 ] && printf 'rc!=0 ')$(printf '%s\n' "$j_out" | grep -c 'is not a positive whole number of seconds' || true)" 'rc!=0 1'
done
expect_has "J the quote and backslash of an argument are JSON-escaped" "$(sed -n 4p "$JD/hadoop.json")" '"scholarchain.sample=\"quoted\" back\\slash"'
# Controls: the pre-repair builder on the same inputs is refused, and only its shape differs.
for arm in hadoop spark; do
  expect_has "J control: the pre-repair $arm steps.json is refused for HadoopJarStep" "$(j_problems "$JD/$arm.old.json")" \
    "HadoopJarStep (the API shape) is present"
  expect_has "J control: the pre-repair $arm steps.json is refused for the key the CLI named" "$(j_problems "$JD/$arm.old.json")" \
    "step 0: key HadoopJarStep is not accepted by --steps"
  # WO-15-EA-I5 added the three-word timeout prefix to steps 1 and 2; with it removed, every Name,
  # ActionOnFailure, and Args is still the pre-repair builder's.
  expect_eq "J the repair keeps every $arm Name, ActionOnFailure, and Args (old .HadoopJarStep.Args vs new .Args, I5 fetch timeout prefix removed)" \
    "$(jq -c '[.[] | {Name, ActionOnFailure, Args}] | .[0].Args |= .[3:] | .[1].Args |= .[3:]' "$JD/$arm.json")" \
    "$(jq -c '[.[] | {Name, ActionOnFailure, Args: .HadoopJarStep.Args}]' "$JD/$arm.old.json")"
done
# Mutation controls: each rule of j_problems refuses a payload that breaks only that rule.
# Each case is '<jq mutation>#<expected problem text>'.
for c in 'del(.[0].Type)#step 0: Type is null' '.[1].Type = "SPARK"#step 1: Type is "SPARK"' '.[2].Jar = "s3://b/x.jar"#step 2: Jar is "s3://b/x.jar"' \
  '.[0].StepMonitoringConfiguration = {}#step 0: key StepMonitoringConfiguration is not accepted' '.[0].Args = "aws s3 cp"#step 0: Args is not a list of strings' \
  '.[1].Args += [1]#step 1: Args is not a list of strings' '.[2].ActionOnFailure = "CONTINUE"#step 2: ActionOnFailure is "CONTINUE"' \
  '.[:2]#has 2 steps, want 3' '.[0] |= (.HadoopJarStep = {Jar, Args} | del(.Jar, .Args))#HadoopJarStep (the API shape) is present'; do
  jq "${c%%#*}" "$JD/hadoop.json" > "$JD/mutant.json"
  expect_has "J mutation control: ${c%%#*} is refused" "$(j_problems "$JD/mutant.json")" "${c#*#}"
done
printf '[\n{"Type":"CUSTOM_JAR",\n' > "$JD/broken.json"
expect_has "J mutation control: invalid JSON is refused" "$(j_problems "$JD/broken.json")" "not valid JSON"
# The runner (read as text only) builds both arms' steps.json with sc_emr_steps_json and the
# runner's own names, and no longer has the nested builder.
expect_eq "J run-bounded-pipeline.sh builds steps.json only through sc_emr_steps_json (both arms)" \
  "$(grep -cE '^  sc_emr_steps_json "\$jar_s3" "\$remote_jar" "\$conf_s3" "\$remote_conf" \\$' "$PIPE_RUNNER")" 2
expect_eq "J hadoop arm: the runner's step names and pipeline arguments go to steps.json" \
  "$(grep -cF '    "scholarchain $short 3/3 hadoop-pipeline-$scope" "${pipeline_args[@]}" > "$work/steps.json"' "$PIPE_RUNNER")" 1
expect_eq "J spark arm: the runner's step names and pipeline arguments go to steps.json" \
  "$(grep -cF '    "scholarchain $short 3/3 spark-collaboration" "${pipeline_args[@]}" > "$work/steps.json"' "$PIPE_RUNNER")" 1
expect_eq "J hadoop arm: steps 1 and 2 are named fetch-jar and fetch-conf" \
  "$(grep -cF '    "$cli_timeout" "scholarchain $short 1/3 fetch-jar" "scholarchain $short 2/3 fetch-conf" \' "$PIPE_RUNNER")" 1
expect_eq "J spark arm: steps 1 and 2 are named fetch-jar and fetch-job-config" \
  "$(grep -cF '    "$cli_timeout" "scholarchain $short 1/3 fetch-jar" "scholarchain $short 2/3 fetch-job-config" \' "$PIPE_RUNNER")" 1
expect_eq "J the fetch timeout the runner passes is AWS_CLI_TIMEOUT_SECONDS, validated 10..600" \
  "$(grep -cxF -e 'cli_timeout="$(sc_cfg AWS_CLI_TIMEOUT_SECONDS)"' -e 'sc_uint AWS_CLI_TIMEOUT_SECONDS "$cli_timeout" 10 600' "$PIPE_RUNNER")" 2
expect_eq "J pipeline-common.sh: both aws s3 cp step definitions run under timeout (all, bounded)" \
  "$(grep -vE '^[[:blank:]]*#' "$LIB/pipeline-common.sh" | grep -cE 'sc_emr_step_json .*aws s3 cp' || true) $(grep -cE '^  sc_emr_step_json "\$n[12]" timeout --kill-after=10s "\$\{fetch_s\}s" aws s3 cp ' "$LIB/pipeline-common.sh" || true)" '2 2'
expect_eq "J run-bounded-pipeline.sh has no HadoopJarStep and no step_json outside comments" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -cE 'HadoopJarStep|step_json' || true)" 0
expect_eq "J pipeline-common.sh writes HadoopJarStep only in comments" \
  "$(grep -vE '^[[:blank:]]*#' "$LIB/pipeline-common.sh" | grep -c 'HadoopJarStep' || true)" 0
# Where the installed AWS CLI ships its add-steps examples (awscli/examples/emr/add-steps.rst), the
# keys of its CUSTOM_JAR example must be within the pinned list (a NOTE, so the count is the same
# on hosts without the CLI; a disagreement is a failure).
j_rst=''
if j_aws="$(command -v aws 2> /dev/null)"; then
  j_aws="$(readlink -f "$j_aws" 2> /dev/null || printf '%s' "$j_aws")"
  for j_c in "$(dirname "$j_aws")/awscli/examples/emr/add-steps.rst" "$(dirname "$j_aws")/../dist/awscli/examples/emr/add-steps.rst"; do
    [ -f "$j_c" ] && { j_rst="$j_c"; break; }
  done
fi
if [ -n "$j_rst" ]; then
  j_keys="$(grep -oE 'Type=CUSTOM_JAR[^ ]*' "$j_rst" | tr ',' '\n' | sed -n 's/^\([A-Z][A-Za-z]*\)=.*/\1/p' | LC_ALL=C sort -u | tr '\n' ' ')"
  j_bad=''
  # shellcheck disable=SC2086 # word splitting of the space-separated key list is intended
  for j_k in $j_keys; do [[ " $J_CLI_STEP_KEYS " == *" $j_k "* ]] || j_bad+=" $j_k"; done
  if [ -n "$j_keys" ] && [ -z "$j_bad" ]; then
    printf 'NOTE J installed CLI example %s: CUSTOM_JAR keys %sare within the pinned list\n' "$j_rst" "$j_keys"
  else
    flunk "J the installed CLI's CUSTOM_JAR example keys are within the pinned list" "keys '$j_keys' outside:${j_bad:- none found}"
  fi
else
  printf 'NOTE J no installed AWS CLI add-steps example found; the pinned key list alone applies\n'
fi

# ------------------------------------------------------------------ T: Spark arm export staging (WO-15-EA-R6)
# The tables the Spark collaboration job reads from --hadoop-export are derived from the Spark
# source (read as text only) and pinned; SC_SPARK_HADOOP_EXPORT_SPECS must stage exactly those,
# with author-affiliations as 'dir:' (required: a human decision of WO-15-EA-R6, although the job
# itself would accept it absent as 0 records). A fixture export is
# then collected with sc_collect_tree (library copy): author-affiliations is staged under
# export/author-affiliations (the same layout as the other tables) and is in the tree digest. The
# pre-repair spec (run-bounded-pipeline.sh at 2fc031a, verbatim) is the control.
REPO_ROOT="$(cd "$SCRIPTS/.." && pwd)"
T_SPARK="$REPO_ROOT/modules/spark/src/main"
T_CP="$T_SPARK/scala/scholarchain/spark/jobs/CollaborationPipeline.scala"
T_RIE="$T_SPARK/scala/scholarchain/spark/jobs/ResearcherIdentityExport.scala"
T_OLD_SPEC=(file:_reports/export-manifest.json
  dir:export/works dir:export/author-mentions dir:export/author-paper dir:export/pair-candidates
  dir:export/venues dir:export/topics dir:export/institutions)
T_TABLES_PIN="works author-mentions author-paper pair-candidates venues topics institutions "
if [ -f "$T_CP" ] && [ -f "$T_RIE" ]; then
  # The always-read tables: the 'val tables = Vector(' block of CollaborationPipeline.run.
  t_tables="$(tr -d '\r' < "$T_CP" | awk '!d && /^[[:blank:]]*val tables = Vector\($/ { f = 1; next } f && /^[[:blank:]]*\)$/ { f = 0; d = 1 } f' |
    grep -oE '"[a-z][a-z-]*"' | tr -d '"' | tr '\n' ' ')"
  t_aff="$(tr -d '\r' < "$T_RIE" | sed -n 's/^[[:blank:]]*val AffiliationInputTable = "\([a-z][a-z-]*\)"$/\1/p')"
  expect_eq "T the always-read tables of CollaborationPipeline.run are the pinned seven" "$t_tables" "$T_TABLES_PIN"
  expect_eq "T the affiliation table is author-affiliations" "$t_aff" author-affiliations
  # Every path the Spark job builds from --hadoop-export (any main source): the manifest and the export root.
  expect_eq "T the Spark job reads from --hadoop-export only the export manifest and the export root" \
    "$(grep -rhoE '\$\{a\.hadoopExport\}[^"]*' "$T_SPARK" | LC_ALL=C sort -u | tr '\n' ' ')" \
    '${a.hadoopExport}/_reports/export-manifest.json ${a.hadoopExport}/export '
  # shellcheck disable=SC2086 # the table list is space separated on purpose
  expect_eq "T every literal table path under the export root is one of the seven" \
    "$(tr -d '\r' < "$T_CP" | grep -oE '\$exportRoot/[a-z][a-z-]*' | sed 's|^\$exportRoot/||' | LC_ALL=C sort -u | tr '\n' ' ')" \
    "$(printf '%s\n' $T_TABLES_PIN | LC_ALL=C sort | tr '\n' ' ')"
  expect_eq "T author-affiliations is read at <export root>/author-affiliations (the layout of the other tables)" \
    "$(tr -d '\r' < "$T_CP" | grep -cE '^[[:blank:]]*val (exportRoot = s"\$\{a\.hadoopExport\}/export"|affiliationDir = s"\$exportRoot/\$affiliationTable")$')" 2
  expect_eq "T the job reads author-affiliations when the directory exists and refuses a missing one with records" \
    "$(tr -d '\r' < "$T_CP" | grep -cE '^[[:blank:]]*val hasAffiliations = Outputs\.exists\(spark, affiliationDir\)$|^[[:blank:]]*if \(!hasAffiliations && affiliationManifestRecords > 0\)$')" 2
  # The spec: manifest file, dir:export/<table> for the seven and (human decision) for affiliations.
  T_WANT_SPEC="$({ echo file:_reports/export-manifest.json; for t in $t_tables; do echo "dir:export/$t"; done
    echo "dir:export/$t_aff"; } | LC_ALL=C sort | tr '\n' ' ')"
else
  flunk "T the Spark sources are present" "missing $T_CP or $T_RIE"
  T_WANT_SPEC=''
fi
t_spec_sorted() { printf '%s\n' "$@" | LC_ALL=C sort | tr '\n' ' '; }
T_LIB_SPEC="$(lib eval 't_spec_sorted "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}"')"
expect_eq "T SC_SPARK_HADOOP_EXPORT_SPECS stages exactly the tables the Spark job reads" "$T_LIB_SPEC" "$T_WANT_SPEC"
expect_eq "T SC_SPARK_HADOOP_EXPORT_SPECS has no duplicate entry" \
  "$(lib eval 'printf "%s\n" "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}" | LC_ALL=C sort | uniq -d')" ''
expect_eq "T SC_SPARK_HADOOP_EXPORT_SPECS is read-only" "$(lib eval 'declare -p SC_SPARK_HADOOP_EXPORT_SPECS' | cut -d' ' -f2)" -ar
# WO-15-EA-R6 human decision: author-affiliations is required. This check fails if the entry is
# optional (optdir:) again, or missing.
expect_eq "T author-affiliations is REQUIRED: the spec holds dir:export/author-affiliations, not optdir:" \
  "$(lib eval 'printf "%s\n" "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}"' | grep -E '^(opt)?dir:export/author-affiliations$' | tr '\n' ' ')" \
  'dir:export/author-affiliations '
# Controls: the pre-repair spec, an optional (optdir:) affiliation table, and an extra table all fail.
for t_c in old optional extra; do
  case "$t_c" in
    old) t_got="$(t_spec_sorted "${T_OLD_SPEC[@]}")" ;;
    optional) t_got="$(t_spec_sorted "${T_OLD_SPEC[@]}" optdir:export/author-affiliations)" ;;
    extra) t_got="$(t_spec_sorted "${T_OLD_SPEC[@]}" dir:export/author-affiliations dir:export/coauthor-pairs)" ;;
  esac
  if [ -n "$T_WANT_SPEC" ] && [ "$t_got" != "$T_WANT_SPEC" ]; then
    pass "T control: the $t_c spec is refused by the spec check"
  else
    flunk "T control: the $t_c spec is refused by the spec check" "it matched '$T_WANT_SPEC'"
  fi
done
# The runner (read as text only) stages the export through the library spec, and the other two
# trees keep their specs.
expect_eq "T run-bounded-pipeline.sh stages the hadoop export with SC_SPARK_HADOOP_EXPORT_SPECS" \
  "$(grep -cxF '  sc_collect_tree hadoop-export "$export_root" "$execute" "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}"' "$PIPE_RUNNER")" 1
expect_eq "T run-bounded-pipeline.sh has no other hadoop-export collection and no literal export/ spec" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -cE 'sc_collect_tree hadoop-export|(dir|file):export/')" 1
expect_eq "T the er-decisions spec is unchanged" \
  "$(grep -cxF '    dir:decisions/kind=mention optdir:adjudicated-decisions/kind=mention' "$PIPE_RUNNER")" 1
expect_eq "T the path-benchmarks spec is unchanged" \
  "$(grep -cxF '  sc_collect_tree path-benchmarks "$(dirname "$bench_file")" "$execute" "file:$bench_name"' "$PIPE_RUNNER")" 1

# Functional: a fixture export (part file, _SUCCESS marker, and a '.crc' sidecar per table).
TX="$work/export-fixture"
t_fixture() { # <root> <table...>
  local root="$1" t
  shift
  mkdir -p "$root/_reports"
  printf '{"snapshot":"dblp-test","tables":[]}\n' > "$root/_reports/export-manifest.json"
  for t in "$@"; do
    mkdir -p "$root/export/$t"
    printf '{"table":"%s","runId":"run:v1:test"}\n' "$t" > "$root/export/$t/part-00000"
    : > "$root/export/$t/_SUCCESS"
    printf 'crc\n' > "$root/export/$t/.part-00000.crc"
  done
}
# t_collect <root> <strict> <spec...>: the staged kind and relative path per file, then the digest.
t_collect() {
  local root="$1" strict="$2" i
  shift 2
  sc_collect_tree hadoop-export "$root" "$strict" "$@" > /dev/null
  for i in "${!SC_IN_REL[@]}"; do printf 'REL %s %s\n' "${SC_IN_KIND[$i]}" "${SC_IN_REL[$i]}"; done
  printf 'DIGEST %s\n' "${SC_TREE_DIGEST[hadoop-export]}"
}
# t_collect_spec <root> <strict>: t_collect with the library's SC_SPARK_HADOOP_EXPORT_SPECS.
t_collect_spec() { t_collect "$1" "$2" "${SC_SPARK_HADOOP_EXPORT_SPECS[@]}"; }
# t_digest <root> <rel...>: the tree digest computed independently over the given files, in order.
t_digest() {
  local root="$1" f
  shift
  for f in "$@"; do printf '%s %s %s\n' "$(sha256sum < "$root/$f" | cut -d' ' -f1)" "$(wc -c < "$root/$f" | tr -d '[:space:]')" "$f"; done |
    sha256sum | cut -d' ' -f1
}
# shellcheck disable=SC2086 # the table list is space separated on purpose
t_fixture "$TX/with" $T_TABLES_PIN author-affiliations
# shellcheck disable=SC2086
t_fixture "$TX/without" $T_TABLES_PIN
t_rels() { # <table...>: the expected relative paths in sc_collect_tree order
  local t
  echo _reports/export-manifest.json
  for t in "$@"; do printf 'export/%s/_SUCCESS\nexport/%s/part-00000\n' "$t" "$t"; done
}
# shellcheck disable=SC2086
mapfile -t T_REL_WITH < <(t_rels $T_TABLES_PIN author-affiliations)
# shellcheck disable=SC2086
mapfile -t T_REL_WITHOUT < <(t_rels $T_TABLES_PIN)
T_D_WITH="$(t_digest "$TX/with" "${T_REL_WITH[@]}")"
T_D_WITHOUT="$(t_digest "$TX/without" "${T_REL_WITHOUT[@]}")"
for strict in 0 1; do
  rc=0
  t_out="$(lib t_collect_spec "$TX/with" "$strict" 2>&1)" || rc=$?
  expect_eq "T strict=$strict: an export with author-affiliations is collected" "rc=$rc" rc=0
  expect_eq "T strict=$strict: every file is staged under its export-relative path, author-affiliations included" \
    "$(printf '%s\n' "$t_out" | sed -n 's/^REL hadoop-export //p' | tr '\n' ' ')" "$(printf '%s ' "${T_REL_WITH[@]}")"
  expect_eq "T strict=$strict: the hadoop-export digest covers the author-affiliations files" \
    "$(printf '%s\n' "$t_out" | sed -n 's/^DIGEST //p')" "$T_D_WITH"
  rc=0
  t_out="$(lib t_collect_spec "$TX/without" "$strict" 2>&1)" || rc=$?
  # Human decision: a download without the folder is an error, refused at staging in both modes.
  expect_eq "T strict=$strict: an export without export/author-affiliations is REFUSED at staging (rc 2)" "rc=$rc" rc=2
  expect_has "T strict=$strict: the refusal names the missing author-affiliations directory" "$(one_line "$t_out")" \
    "REFUSED: hadoop-export: required directory not found: $TX/without/export/author-affiliations"
  expect_eq "T strict=$strict: the refused export produces no tree digest" \
    "$(printf '%s\n' "$t_out" | grep -c '^DIGEST ' || true)" 0
done
expect_eq "T the two fixture digests differ (the new table changes the hadoop-export digest)" \
  "$([ "$T_D_WITH" != "$T_D_WITHOUT" ] && echo differ)" differ
# The S3 key of a staged file is <tree uri>/<rel> (input_s3 in the runner), so author-affiliations
# lands next to works under the same staged root.
expect_eq "T run-bounded-pipeline.sh keys every staged file as <tree uri>/<relative path>" \
  "$(grep -cxF '  input_s3() { printf '"'"'%s/%s'"'"' "$(tree_uri "${SC_IN_KIND[$1]}")" "${SC_IN_REL[$1]}"; }' "$PIPE_RUNNER")" 1
# Controls: the pre-repair spec and an optdir: entry both accept an export without the folder, with
# the expected files and digest (so the refusal above comes from the dir: entry).
for t_c in pre-repair optdir; do
  rc=0
  if [ "$t_c" = optdir ]; then
    t_out="$(lib t_collect "$TX/without" 1 "${T_OLD_SPEC[@]}" optdir:export/author-affiliations 2>&1)" || rc=$?
  else
    t_out="$(lib t_collect "$TX/without" 1 "${T_OLD_SPEC[@]}" 2>&1)" || rc=$?
  fi
  expect_eq "T control: the $t_c spec accepts an export without the folder (files and digest as expected)" \
    "rc=$rc $(printf '%s\n' "$t_out" | sed -n 's/^REL hadoop-export //p' | tr '\n' ' ')|$(printf '%s\n' "$t_out" | sed -n 's/^DIGEST //p')" \
    "rc=0 $(printf '%s ' "${T_REL_WITHOUT[@]}")|$T_D_WITHOUT"
done
# Control: the pre-repair spec on the same fixture drops author-affiliations from staging and digest.
rc=0
t_out="$(lib t_collect "$TX/with" 1 "${T_OLD_SPEC[@]}" 2>&1)" || rc=$?
expect_eq "T control: the pre-repair spec stages no author-affiliations file" \
  "rc=$rc $(printf '%s\n' "$t_out" | grep -c 'export/author-affiliations/' || true)" "rc=0 0"
expect_eq "T control: the pre-repair spec's digest is not the full export's digest" \
  "$([ "$(printf '%s\n' "$t_out" | sed -n 's/^DIGEST //p')" != "$T_D_WITH" ] && echo differ)" differ
# A present but empty author-affiliations directory is refused (Hadoop always writes _SUCCESS).
mkdir -p "$TX/empty"
cp -R -- "$TX/without/." "$TX/empty/"
mkdir -p "$TX/empty/export/author-affiliations"
rc=0
t_out="$(lib t_collect_spec "$TX/empty" 1 2>&1)" || rc=$?
expect_has "T an empty author-affiliations directory is refused" "rc=$rc $(one_line "$t_out")" "directory has no files: $TX/empty/export/author-affiliations"

# ------------------------------------------------------------------ B: EMR capacity timeline (WO-15-EB-3)
# sc_capacity_* (lib/pipeline-common.sh) against a stub aws and a fake clock (sc_cap_now and
# sc_cap_sleep replaced, so nothing sleeps). The stub answers the three read-only EMR calls the
# timeline makes: get-managed-scaling-policy, describe-cluster with the capacity query (three
# groups, one of them a Spot task group), and list-instances in three pages joined by NextToken.
# STUB_MODE selects a failure: fail-describe, empty-describe, fail-policy, fail-list-2 (page 2
# fails), loop (the same NextToken again), endless (a NextToken on every page); R1 adds
# fail-sensitive (an error naming account IDs, roles, IPs, and hosts), slow (a read that takes 500 s
# of the fake clock), hang (a read that never returns in time), and fail-step (describe-step fails;
# describe-step otherwise answers EndDateTime per step: s-AAA1, s-BBB2, s-CCC3 = None). Each failure text
# names the profile 'prof-cap-x', which the awsc-like wrapper below must mask. No script runs.
CAP="$work/cap"
mkdir -p "$CAP/bin" "$CAP/tmp"
cat > "$CAP/bin/aws" << 'STUB'
#!/usr/bin/env bash
while [ "$#" -gt 0 ]; do
  case "$1" in --region | --profile | --cli-connect-timeout | --cli-read-timeout) shift 2 ;; *) break ;; esac
done
printf '%s\n' "$*" >> "$STUB_LOG"
mode="${STUB_MODE:-ok}"
case "$1 ${2:-}" in
  'emr describe-cluster')
    if [ "$mode" = fail-describe ]; then
      printf '\nAn error occurred (ThrottlingException) when calling the DescribeCluster operation: Rate exceeded (profile prof-cap-x)\n' >&2
      exit 254
    fi
    if [ "$mode" = fail-sensitive ]; then
      printf 'An error occurred (AccessDeniedException) when calling the DescribeCluster operation: User: arn:aws:sts::123456789012:assumed-role/sc-deploy-role/botocore-session-x is not authorized (role arn:aws:iam::210987654321:role/scholarchain-course-emr-instance, from 10.42.1.23 via ip-10-42-1-23.ec2.internal and ec2-3-4-5-6.compute-1.amazonaws.com; profile prof-cap-x)\n' >&2
      exit 254
    fi
    # slow: the read takes 500 s of the fake clock; hang: it takes real time (killed by timeout).
    [ "$mode" != slow ] || printf '%s' "$(($(cat "$CAPCLK") + 500))" > "$CAPCLK"
    [ "$mode" != hang ] || exec sleep 5
    case " $* " in
      *" --query Cluster.InstanceGroups[].[Id,InstanceGroupType,Market,InstanceType,RequestedInstanceCount,RunningInstanceCount,Status.State] --output text "*) ;;
      *) printf 'stub: unexpected describe-cluster arguments: %s\n' "$*" >&2; exit 99 ;;
    esac
    [ "$mode" != empty-describe ] || exit 0
    printf 'ig-AAA1\tMASTER\tON_DEMAND\tm5.xlarge\t1\t1\tRUNNING\r\nig-BBB2\tCORE\tON_DEMAND\tm5.xlarge\t2\t2\tRUNNING\r\nig-CCC3\tTASK\tSPOT\tm5.xlarge\t1\t0\tRESIZING\r\n'
    exit 0
    ;;
  'emr get-managed-scaling-policy')
    if [ "$mode" = fail-policy ]; then
      printf 'An error occurred (AccessDeniedException) when calling the GetManagedScalingPolicy operation: denied for prof-cap-x\n' >&2
      exit 254
    fi
    printf '{\n    "ManagedScalingPolicy": {\n        "ComputeLimits": {\n            "UnitType": "Instances",\n            "MinimumCapacityUnits": 2,\n            "MaximumCapacityUnits": 3,\n            "MaximumOnDemandCapacityUnits": 2,\n            "MaximumCoreCapacityUnits": 2\n        }\n    }\n}\n'
    exit 0
    ;;
  'emr describe-step')
    case " $* " in
      *" --query Step.Status.Timeline.EndDateTime --output text "*) ;;
      *) printf 'stub: unexpected describe-step arguments: %s\n' "$*" >&2; exit 99 ;;
    esac
    if [ "$mode" = fail-step ]; then
      printf 'An error occurred (ThrottlingException) when calling the DescribeStep operation: Rate exceeded for arn:aws:sts::123456789012:assumed-role/r1/s1 (prof-cap-x)\n' >&2
      exit 254
    fi
    case " $* " in
      *" --step-id s-AAA1 "*) printf '2026-11-22T10:30:00.000000+00:00\r\n' ;;
      *" --step-id s-BBB2 "*) printf '2026-11-22T10:45:30.500000-06:00\r\n' ;;
      *" --step-id s-CCC3 "*) printf 'None\r\n' ;;
      *) printf 'stub: unknown step\n' >&2; exit 99 ;;
    esac
    exit 0
    ;;
  'emr list-instances')
    case " $* " in
      *" --cluster-id j-ABCDEFGH1234 --max-items 50 --output json"*) ;;
      *) printf 'stub: unexpected list-instances arguments: %s\n' "$*" >&2; exit 99 ;;
    esac
    tok='' prev=''
    for a in "$@"; do [ "$prev" != --starting-token ] || tok="$a"; prev="$a"; done
    inst() { printf '        {\n            "Id": "ci-%s",\n            "Ec2InstanceId": "i-%s",\n            "Market": "%s",\n            "Status": {\n                "State": "%s",\n                "Timeline": {\n                    "CreationDateTime": "2026-11-22T10:00:00+00:00",\n                    "ReadyDateTime": "2026-11-22T10:05:00+00:00"%s\n                }\n            }\n        }' "$1" "$1" "$2" "$3" "$4"; }
    case "$mode:$tok" in
      fail-list-2:tok2)
        printf 'An error occurred (ThrottlingException) when calling the ListInstances operation: Rate exceeded (prof-cap-x)\n' >&2
        exit 254
        ;;
      loop:*) printf '{\n    "Instances": [\n%s\n    ],\n    "NextToken": "same1"\n}\n' "$(inst L1 ON_DEMAND RUNNING '')" ;;
      endless:*) printf '{\n    "Instances": [\n%s\n    ],\n    "NextToken": "%s"\n}\n' "$(inst E1 ON_DEMAND RUNNING '')" "${tok:-t}x" ;;
      *:) printf '{\n    "Instances": [\n%s,\n%s\n    ],\n    "NextToken": "tok2"\n}\n' "$(inst P1 ON_DEMAND RUNNING '')" "$(inst P2 ON_DEMAND RUNNING '')" ;;
      *:tok2) printf '{\n    "Instances": [\n%s,\n%s\n    ],\n    "NextToken": "tok3"\n}\n' "$(inst P3 ON_DEMAND RUNNING '')" "$(inst S4 SPOT TERMINATED ',\n                    "EndDateTime": "2026-11-22T10:40:00+00:00"')" ;;
      *:tok3) printf '{\n    "Instances": [\n%s\n    ]\n}\n' "$(inst S5 SPOT TERMINATED ',\n                    "EndDateTime": "2026-11-22T10:41:00+00:00"')" ;;
      *) printf 'stub: unknown token %s\n' "$tok" >&2; exit 99 ;;
    esac
    exit 0
    ;;
esac
printf "\naws: [ERROR]: An error occurred (ParamValidation): argument operation: Found invalid choice '%s'\n" "${2:-}" >&2
exit 252
STUB
chmod +x "$CAP/bin/aws"
# Fixture configurations: only the CAPACITY_* keys (sc_capacity_config reads nothing else).
cap_conf() { printf '%s\n' "$@" > "$CAP/c.conf"; printf '%s' "$CAP/c.conf"; }
# cap_lib <mode> <conf file> <code>: in the library subshell, with the stub on PATH, the fake clock
# (starting at 1000 s), the conf loaded, and capawsc (an awsc-like wrapper: CR removed, stderr
# masked for the profile 'prof-cap-x'); evaluates <code>. Prints 'rc=<n> <stdout+stderr>'.
cap_lib() {
  local mode="$1" conf="$2" code="$3" rc=0 out
  : > "$CAP/calls"
  printf '1000' > "$CAP/clock"
  out="$(export PATH="$CAP/bin:$PATH" TMPDIR="$CAP/tmp" STUB_LOG="$CAP/calls" STUB_MODE="$mode" CAPCLK="$CAP/clock"
    # shellcheck disable=SC2016 # expanded inside the library subshell
    lib eval 'sc_cap_now() { cat "$CAPCLK"; }
      sc_cap_sleep() { printf "%s" "$(($(cat "$CAPCLK") + $1))" > "$CAPCLK"; }
      capawsc() { local errf rc=0; errf="$(mktemp)"; aws --region us-east-1 "$@" 2> "$errf" | tr -d "\r" || rc=$?; sc_mask_value prof-cap-x AWS_PROFILE < "$errf" >&2; rm -f -- "$errf"; return "$rc"; }
      sc_load_config "'"$conf"'"
      '"$code" 2>&1)" || rc=$?
  printf 'rc=%s %s' "$rc" "$(printf '%s' "$out" | tr '\r\n' '  ')"
}
CAPON="$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_SNAPSHOT_SECONDS=60 CAPACITY_POST_RUN_MINUTES=10 CAPACITY_MAX_SNAPSHOTS=5)"
cp -- "$CAPON" "$CAP/on5.conf"
CAPON="$CAP/on5.conf"
CD="$CAP/ev"

# B1 off without the key: exp-a's committed configuration (and a configuration without CAPACITY_*)
# leaves the feature off; every capacity function is then inert (no call, no file, no summary line).
CAP_INERT='sc_capacity_config 60 1800 60; printf "on=%s " "$SC_CAP_ON"; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/off"'"; sc_capacity_tick capawsc j-ABCDEFGH1234 wait; sc_capacity_take capawsc j-ABCDEFGH1234 steps-end; sc_capacity_record_instances capawsc j-ABCDEFGH1234 steps-end; sc_capacity_post_window capawsc j-ABCDEFGH1234 99999; sc_capacity_finish; printf "summary=[%s]" "$(sc_capacity_summary_lines)"'
got="$(export "${EXP_ENV[@]}"; cap_lib ok "$RUNS/exp-a-hadoop.course.conf" "$CAP_INERT")"
expect_eq "B exp-a-hadoop.course.conf leaves the capacity timeline off and every capacity function inert" "$got" "rc=0 on=0 summary=[]"
expect_eq "B off: no AWS call and no capacity directory" "$(grep -c . "$CAP/calls" || true) $([ -e "$CD/off" ] && echo dir || echo no-dir)" "0 no-dir"
expect_eq "B off: exp-a-hadoop.course.conf has no CAPACITY_ key" "$(grep -c '^CAPACITY_' "$RUNS/exp-a-hadoop.course.conf" || true)" 0
expect_eq "B off: CAPACITY_TIMELINE=0 is off" "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=0)" "$CAP_INERT")" "rc=0 on=0 summary=[]"
expect_has "B off: another CAPACITY_ key without CAPACITY_TIMELINE=1 refuses" "$(cap_lib ok "$(cap_conf CAPACITY_SNAPSHOT_SECONDS=60)" 'sc_capacity_config 60 1800 60')" \
  "rc=2 ==> [t] REFUSED: CAPACITY_SNAPSHOT_SECONDS is set but CAPACITY_TIMELINE is not 1 (the capacity timeline is off)"
expect_has "B CAPACITY_TIMELINE must be 0 or 1" "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=yes)" 'sc_capacity_config 60 1800 60')" "rc=2 ==> [t] REFUSED: CAPACITY_TIMELINE must be 0 or 1, got 'yes'"
expect_has "B a CAPACITY_ key from an env: reference refuses (it would join the resolved digest)" \
  "$(export SCHOLARCHAIN_CAP_X=1; cap_lib ok "$(cap_conf CAPACITY_TIMELINE=env:SCHOLARCHAIN_CAP_X)" 'sc_capacity_config 60 1800 60')" \
  "rc=2 ==> [t] REFUSED: CAPACITY_TIMELINE must be a literal value (pinned by the configuration checksum), not an env: reference"
# Defaults and bounds.
expect_eq "B on with defaults: 60 s, 20 min window, (3600 + 1200) / 60 + 3 = 83 snapshots" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1)" 'sc_capacity_config 60 1800 60; printf "%s %s %s %s" "$SC_CAP_ON" "$SC_CAP_INTERVAL" "$SC_CAP_POST_S" "$SC_CAP_MAX"')" "rc=0 1 60 1200 83"
expect_eq "B the default snapshot bound is capped at the ceiling (15 s for 180 min)" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_SNAPSHOT_SECONDS=15)" 'sc_capacity_config 180 1800 60; printf "%s" "$SC_CAP_MAX"')" "rc=0 400"
# R1 margin: window + (SC_CAP_MAX_PAGES + 1) x CLI timeout + 300 s <= idle timeout.
expect_eq "B the course window fits exactly: 1200 + (4 + 1) x 60 + 300 = 1800" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_POST_RUN_MINUTES=20)" 'sc_capacity_config 60 1800 60; printf "%s" "$SC_CAP_POST_S"')" "rc=0 1200"
expect_has "B one more minute of window refuses (21 min: 1260 + 300 + 300 > 1800)" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_POST_RUN_MINUTES=21)" 'sc_capacity_config 60 1800 60')" \
  "rc=2 ==> [t] REFUSED: CAPACITY_POST_RUN_MINUTES (21 min) + worst-case final reads (5 x 60s = 300s) must end at least 300s before the 1800s idle auto-termination"
expect_has "B a longer CLI timeout counts against the window (20 min, 61 s: 1200 + 305 + 300 > 1800)" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1)" 'sc_capacity_config 60 1800 61')" \
  "rc=2 ==> [t] REFUSED: CAPACITY_POST_RUN_MINUTES (20 min) + worst-case final reads (5 x 61s = 305s) must end at least 300s before the 1800s idle"
expect_eq "B a 25 min window refuses even with a 10 s CLI timeout (1500 + 5 x 10 + 300 = 1850 > 1800)" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_POST_RUN_MINUTES=25)" 'sc_capacity_config 60 1800 10' | cut -c1-8)" "rc=2 ==>"
expect_has "B a window that would reach the idle termination refuses (25 min, idle 1700 s)" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 CAPACITY_POST_RUN_MINUTES=25)" 'sc_capacity_config 60 1700 60')" \
  "rc=2 ==> [t] REFUSED: CAPACITY_POST_RUN_MINUTES (25 min) + worst-case final reads (5 x 60s = 300s) must end at least 300s before the 1700s idle auto-termination"
expect_has "B a shorter cluster idle timeout at --execute refuses too" \
  "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1)" 'sc_capacity_config 60 1800 60; sc_capacity_check_idle 1200')" "rc=2 ==> [t] REFUSED: CAPACITY_POST_RUN_MINUTES (20 min) + worst-case final reads (5 x 60s = 300s) must end at least 300s before the 1200s idle"
expect_has "B the CLI timeout argument is required" "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1)" 'sc_capacity_config 60 1800')" \
  "rc=2 ==> [t] REFUSED: internal: sc_capacity_config needs the AWS CLI timeout in seconds"
for c in "CAPACITY_POST_RUN_MINUTES=26|CAPACITY_POST_RUN_MINUTES must be between 0 and 25, got 26" \
  "CAPACITY_SNAPSHOT_SECONDS=10|CAPACITY_SNAPSHOT_SECONDS must be between 15 and 600, got 10" \
  "CAPACITY_MAX_SNAPSHOTS=401|CAPACITY_MAX_SNAPSHOTS must be between 3 and 400, got 401"; do
  IFS='|' read -r ckv cmsg <<< "$c"
  expect_has "B $ckv refuses" "$(cap_lib ok "$(cap_conf CAPACITY_TIMELINE=1 "$ckv")" 'sc_capacity_config 60 1800 60')" "rc=2 ==> [t] REFUSED: $cmsg"
done

# B2 exp-a's resolved digest is the pre-change value (computed with the WO-15-EB-3 baseline library
# and the suite's EXP_ENV plus --cluster-id j-ABCDEFGH1234), and its file checksum is A's approved
# one. exp-b differs from exp-a only in HADOOP_CONF_XML and the literal CAPACITY_* keys, so it
# resolves to the same digest: the new keys never enter the resolved list.
resolved_of() {
  env -i PATH="$PATH" HOME="$HOME" "${EXP_ENV[@]}" bash -c '
    set -euo pipefail
    SC_TAG="[t]"
    . "$1/scripts/lib/pipeline-common.sh"
    SC_CFG_DEFER_ENV=""
    sc_cfg_arg --cluster-id EMR_CLUSTER_ID j-ABCDEFGH1234 "^j-[A-Z0-9]{8,20}\$" "an EMR cluster ID"
    sc_load_config "$2"
    sc_capacity_config "${SC_CFG[MAX_WALL_MINUTES]}" "${SC_CFG[EMR_EXPECTED_IDLE_TIMEOUT_SECONDS]}" "${SC_CFG[AWS_CLI_TIMEOUT_SECONDS]}"
    printf "%s on=%s keys=%s" "$(sc_resolved_sha256)" "$SC_CAP_ON" "$(sc_resolved_lines | cut -d= -f1 | tr "\n" ",")"' _ "$BASE" "$1" 2>&1
}
expect_eq "B exp-a-hadoop.course.conf is A's approved file (sha256 d82c3823...)" "$(sha256sum < "$RUNS/exp-a-hadoop.course.conf" | cut -c1-64)" \
  d82c3823c7be22180fdaecf253f424a213a1778ccd5ff0bea336628b9967cd9c
B_KEYS='ARTIFACTS_S3_URI,EMR_CLUSTER_ID,EVIDENCE_ROOT,EXPECTED_ACCOUNT_ID,OUTPUT_S3_URI,RAW_S3_URI,'
expect_eq "B exp-a resolves to the same digest as before WO-15-EB-3 (feature off)" "$(resolved_of "$RUNS/exp-a-hadoop.course.conf")" \
  "5ecb481d9e373b3cfd4999064b32d33d225c2045084be482cf4c44df35bf22b4 on=0 keys=$B_KEYS"
expect_eq "B exp-b resolves to exp-a's digest (feature on; no CAPACITY_ key in the resolved list)" "$(resolved_of "$RUNS/exp-b-hadoop.course.conf")" \
  "5ecb481d9e373b3cfd4999064b32d33d225c2045084be482cf4c44df35bf22b4 on=1 keys=$B_KEYS"
expect_eq "B exp-b differs from exp-a only in HADOOP_CONF_XML, the approved EMR_MAX_INSTANCES=4 and 0.97 USD/h, and the CAPACITY_ keys (non-comment lines)" \
  "$(diff <(grep -vE '^[[:space:]]*(#|$)' "$RUNS/exp-a-hadoop.course.conf") <(grep -vE '^[[:space:]]*(#|$)' "$RUNS/exp-b-hadoop.course.conf") | grep -E '^[<>]' | tr '\n' ';')" \
  "< HADOOP_CONF_XML=modules/hadoop/conf/local-bounded.xml;> HADOOP_CONF_XML=modules/hadoop/conf/exp-b-burst.xml;< EMR_MAX_INSTANCES=3;> EMR_MAX_INSTANCES=4;< EMR_CLUSTER_HOURLY_USD_ESTIMATE=0.72;> EMR_CLUSTER_HOURLY_USD_ESTIMATE=0.97;> CAPACITY_TIMELINE=1;> CAPACITY_SNAPSHOT_SECONDS=60;> CAPACITY_POST_RUN_MINUTES=20;> CAPACITY_MAX_SNAPSHOTS=90;"
if grep -qiE '/home/|wsl\.localhost|[A-Za-z]:[/\\]Users|/Users/|[0-9]{12}|scholarchain-dev-deploy|s3://[a-z0-9]' "$RUNS/exp-b-hadoop.course.conf"; then
  flunk "B exp-b: no machine path, account ID, bucket, or profile anywhere" "$(grep -niE '/home/|wsl\.localhost|[A-Za-z]:[/\\]Users|/Users/|[0-9]{12}|scholarchain-dev-deploy|s3://[a-z0-9]' "$RUNS/exp-b-hadoop.course.conf" | head -3)"
else
  pass "B exp-b: no machine path, account ID, bucket, or profile anywhere"
fi

# B3 the snapshot loop is bounded: 200 step polls 30 s apart (100 min) with CAPACITY_MAX_SNAPSHOTS=5
# make exactly 5 describe-cluster reads (submission + 4), spaced by the 60 s interval.
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/b3"'"; for i in $(seq 200); do sc_capacity_tick capawsc j-ABCDEFGH1234 wait; sc_cap_sleep 30; done; printf "count=%s" "$SC_CAP_COUNT"')"
expect_eq "B the wait-loop snapshots stop at CAPACITY_MAX_SNAPSHOTS" "$got" "rc=0 count=5"
expect_eq "B 200 polls make exactly 5 describe-cluster reads and 1 policy read" \
  "$(grep -c '^emr describe-cluster ' "$CAP/calls") $(grep -c '^emr get-managed-scaling-policy --cluster-id j-ABCDEFGH1234 --output json$' "$CAP/calls")" "5 1"
expect_eq "B the snapshots are 60 s apart (fake clock), labelled, one row per group, CR removed" \
  "$(cut -f1,2 "$CD/b3/instance-groups.tsv" | sort -u | tr '\t\n' ' ;')" \
  "1970-01-01T00:16:40Z submission;1970-01-01T00:17:40Z wait;1970-01-01T00:18:40Z wait;1970-01-01T00:19:40Z wait;1970-01-01T00:20:40Z wait;utc label;"
expect_eq "B a snapshot row holds group, type, market, type, requested, running, state" \
  "$(sed -n '4p' "$CD/b3/instance-groups.tsv" | cut -f3-)" "ig-CCC3"$'\t'"TASK"$'\t'"SPOT"$'\t'"m5.xlarge"$'\t'"1"$'\t'"0"$'\t'"RESIZING"
expect_has "B the managed scaling policy at submission is saved" "$(cat "$CD/b3/managed-scaling-policy.submission.json")" '"MaximumOnDemandCapacityUnits": 2'
got="$(cap_lib ok "$CAPON" 'SC_CFG[CAPACITY_MAX_SNAPSHOTS]=400; sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/b3b"'"; for i in $(seq 20); do sc_capacity_tick capawsc j-ABCDEFGH1234 wait; sc_cap_sleep 30; done; printf "count=%s" "$SC_CAP_COUNT"')"
expect_eq "B below the bound one snapshot is taken per interval (polls at 1000..1570 s: submission + 9 due)" "$got" "rc=0 count=10"
# The post-run window ends exactly at its end time, snapshots every interval, and stops on request.
CAP_POST='SC_CFG[CAPACITY_MAX_SNAPSHOTS]=400; sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/post"'"; sc_capacity_post_window capawsc j-ABCDEFGH1234 1600; printf "count=%s clock=%s" "$SC_CAP_COUNT" "$(cat "$CAPCLK")"'
expect_eq "B the post-run window snapshots every 60 s and never runs past its end" "$(cap_lib ok "$CAPON" "$CAP_POST")" "rc=0 count=10 clock=1600"
expect_eq "B post-run snapshots are labelled post-run" "$(cut -f2 "$CD/post/instance-groups.tsv" | sort | uniq -c | tr -s ' ' | tr '\n' ';')" " 1 label; 27 post-run; 3 submission;"
expect_eq "B the post-run window honours CAPACITY_MAX_SNAPSHOTS and still waits to its end" \
  "$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/post5"'"; sc_capacity_post_window capawsc j-ABCDEFGH1234 1600; printf "count=%s clock=%s" "$SC_CAP_COUNT" "$(cat "$CAPCLK")"')" "rc=0 count=5 clock=1600"
expect_eq "B SC_CAP_STOP (the INT/TERM trap) ends the window at once" \
  "$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/stop"'"; SC_CAP_STOP=1; sc_capacity_post_window capawsc j-ABCDEFGH1234 1600; printf "count=%s clock=%s" "$SC_CAP_COUNT" "$(cat "$CAPCLK")"')" "rc=0 count=1 clock=1000"

# B4 list-instances pagination is complete: three pages joined by NextToken, each saved, the
# instance count over all pages, complete=1 only after the last page.
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/pages"'"; sc_capacity_list_instances capawsc j-ABCDEFGH1234 steps-end; cat "$SC_CAP_DIR/list-instances.steps-end.pages.txt"')"
expect_eq "B list-instances follows every NextToken (3 pages, 5 instances)" "$got" "rc=0 pages=3 instances=5 complete=1"
expect_eq "B list-instances calls: no token, then tok2, then tok3" "$(grep '^emr list-instances' "$CAP/calls" | tr '\n' ';')" \
  "emr list-instances --cluster-id j-ABCDEFGH1234 --max-items 50 --output json;emr list-instances --cluster-id j-ABCDEFGH1234 --max-items 50 --output json --starting-token tok2;emr list-instances --cluster-id j-ABCDEFGH1234 --max-items 50 --output json --starting-token tok3;"
expect_eq "B every page is saved under a fixed name, with every instance and its Timeline" \
  "$(cd "$CD/pages" && LC_ALL=C ls list-instances.steps-end.* | tr '\n' ' '; cat list-instances.steps-end.page-00[123].json | grep -oE '"Id": "ci-[A-Z0-9]+"|"EndDateTime"' | tr '\n' ' ')" \
  'list-instances.steps-end.page-001.json list-instances.steps-end.page-002.json list-instances.steps-end.page-003.json list-instances.steps-end.pages.txt "Id": "ci-P1" "Id": "ci-P2" "Id": "ci-P3" "Id": "ci-S4" "EndDateTime" "Id": "ci-S5" "EndDateTime" '
expect_has "B a repeated NextToken refuses" "$(cap_lib loop "$CAPON" 'SC_CAP_DIR="'"$CD/loop"'"; mkdir -p "$SC_CAP_DIR"; sc_capacity_list_instances capawsc j-ABCDEFGH1234 steps-end')" \
  "rc=2 ==> [t] REFUSED: emr list-instances (capacity steps-end, page 2) for j-ABCDEFGH1234 returned the same NextToken again"
got="$(cap_lib endless "$CAPON" 'SC_CAP_DIR="'"$CD/endless"'"; mkdir -p "$SC_CAP_DIR"; sc_capacity_list_instances capawsc j-ABCDEFGH1234 steps-end')"
expect_has "B more than 4 pages refuses as incomplete (never a truncated list)" "$got" \
  "rc=2 ==> [t] REFUSED: emr list-instances for j-ABCDEFGH1234 has more than 4 pages of 50; the instance list is incomplete"
expect_eq "B the endless listing read exactly 4 pages and wrote no pages.txt" \
  "$(grep -c '^emr list-instances' "$CAP/calls") $([ -e "$CD/endless/list-instances.steps-end.pages.txt" ] && echo pages || echo no-pages)" "4 no-pages"

# B5 a CLI failure refuses with the CLI's (masked) error and is never parsed as empty or 0.
got="$(cap_lib fail-describe "$CAPON" 'SC_CAP_DIR="'"$CD/fd"'"; mkdir -p "$SC_CAP_DIR"; : > "$SC_CAP_DIR/instance-groups.tsv"; sc_capacity_snapshot capawsc j-ABCDEFGH1234 wait; echo reached')"
expect_has "B a failing describe-cluster snapshot refuses with the CLI's masked error" "$got" \
  "rc=2 ==> [t] REFUSED: emr describe-cluster --cluster-id j-ABCDEFGH1234 (capacity wait) failed (AWS CLI exit 254): An error occurred (ThrottlingException) when calling the DescribeCluster operation: Rate exceeded (profile <value of AWS_PROFILE>)"
if [[ "$got" == *reached* || "$got" == *prof-cap-x* ]]; then flunk "B the failed snapshot stops and never shows the profile" "$got"; else pass "B the failed snapshot stops and never shows the profile"; fi
expect_eq "B the failed snapshot wrote no row" "$(wc -c < "$CD/fd/instance-groups.tsv" | tr -d ' ')" 0
expect_has "B an empty describe-cluster answer refuses, never 0" \
  "$(cap_lib empty-describe "$CAPON" 'SC_CAP_DIR="'"$CD/fe"'"; mkdir -p "$SC_CAP_DIR"; sc_capacity_snapshot capawsc j-ABCDEFGH1234 wait')" \
  "rc=2 ==> [t] REFUSED: emr describe-cluster (capacity wait) returned no Cluster.InstanceGroups for j-ABCDEFGH1234; capacity is not recorded as 0"
got="$(cap_lib fail-policy "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/fp"'"; echo reached')"
expect_has "B a failing get-managed-scaling-policy refuses the run before add-steps" "$got" \
  "rc=2 ==> [t] REFUSED: emr get-managed-scaling-policy --cluster-id j-ABCDEFGH1234 (capacity submission) failed (AWS CLI exit 254): An error occurred (AccessDeniedException) when calling the GetManagedScalingPolicy operation: denied for <value of AWS_PROFILE>"
expect_eq "B the refused start saved no policy and made no snapshot" \
  "$([ -e "$CD/fp/managed-scaling-policy.submission.json" ] && echo policy || echo no-policy) $(grep -c '^emr describe-cluster' "$CAP/calls" || true)" "no-policy 0"
got="$(cap_lib fail-list-2 "$CAPON" 'SC_CAP_DIR="'"$CD/fl"'"; mkdir -p "$SC_CAP_DIR"; sc_capacity_list_instances capawsc j-ABCDEFGH1234 post-run')"
expect_has "B a failing list-instances page refuses with the CLI's masked error" "$got" \
  "rc=2 ==> [t] REFUSED: emr list-instances --cluster-id j-ABCDEFGH1234 (capacity post-run, page 2) failed (AWS CLI exit 254): An error occurred (ThrottlingException) when calling the ListInstances operation: Rate exceeded (<value of AWS_PROFILE>)"
expect_eq "B after a failed page there is no pages.txt (the list is not complete)" \
  "$(cd "$CD/fl" && LC_ALL=C ls | tr '\n' ' ')" "list-instances.post-run.page-001.json "
# After submission the runner must not exit (running steps would stay uncancelled): the failure is
# recorded in errors.txt with the masked error, no data row is written, the caller continues, and
# the record is incomplete (the runner then ends with rc 2).
CAP_AFTER='sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/rec"'"; export STUB_MODE=fail-describe; sc_capacity_take capawsc j-ABCDEFGH1234 wait; export STUB_MODE=fail-list-2; sc_capacity_record_instances capawsc j-ABCDEFGH1234 steps-end; export STUB_MODE=ok; sc_capacity_record_instances capawsc j-ABCDEFGH1234 post-run; sc_capacity_finish; echo "continued errors=$SC_CAP_ERRORS lists=$SC_CAP_LISTS"; sc_capacity_summary_lines'
got="$(cap_lib ok "$CAPON" "$CAP_AFTER")"
expect_has "B a failed read after submission is recorded and the caller continues" "$got" \
  "continued errors=2 lists=1 capacityRecord=capacity capacityComplete=0 capacitySnapshots=2 capacityErrors=2 capacityInstanceLists=1 capacityWindowInterrupted=0"
expect_has "B the WARN names the failure and says it is not 0" "$got" "WARN: capacity read (snapshot wait) failed; recorded in capacity/errors.txt as missing, never as 0:"
expect_eq "B errors.txt holds both failures with the masked CLI error" \
  "$(cut -f2,3 "$CD/rec/errors.txt" | tr '\t\n' ' ;') $(grep -c '<value of AWS_PROFILE>' "$CD/rec/errors.txt") $(grep -c prof-cap-x "$CD/rec/errors.txt" || true)" \
  "snapshot wait rc=2;list-instances steps-end rc=2; 2 0"
expect_eq "B the failed snapshot added no row (only the submission rows)" "$(cut -f2 "$CD/rec/instance-groups.tsv" | sort | uniq -c | tr -s ' ' | tr '\n' ';')" " 1 label; 3 submission;"
expect_has "B capacity-config.txt records complete=0" "$(cat "$CD/rec/capacity-config.txt")" "errors=2"$'\n'"instanceLists=1"$'\n'"complete=0"
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/full"'"; sc_capacity_record_instances capawsc j-ABCDEFGH1234 steps-end; sc_capacity_record_instances capawsc j-ABCDEFGH1234 post-run; sc_capacity_finish; sc_capacity_summary_lines')"
expect_eq "B a record with both lists and no failure is complete" "$got" \
  "rc=0 capacityRecord=capacity capacityComplete=1 capacitySnapshots=1 capacityErrors=0 capacityInstanceLists=2 capacityWindowInterrupted=0"
expect_eq "B the capacity helpers leave no temporary file" "$(find "$CAP/tmp" -type f | wc -l | tr -d ' ')" 0

# B6 the runner's wiring (read as text only), each with a mutation control: the configuration is
# read before the digest, the record starts before add-steps, the wait loop ticks before it sleeps,
# the steps-end list follows the loop, the post-run window and the final list come after COLLECT and
# before the summary, both summaries carry the capacity lines, and an incomplete record ends rc 2.
check_order "B runner: sc_capacity_config runs with the validated bounds before the resolved digest" "$PIPE_RUNNER" \
  '^  sc_die "cost estimate \$estimate USD exceeds COST_BOUND_USD=\$cost_bound"$' '^sc_capacity_config "\$wall_minutes" "\$idle_expected" "\$cli_timeout"$' '^resolved_sha="\$\(sc_resolved_sha256\)"$'
check_order "B runner: the cluster's own idle timeout is checked against the window during CLUSTER-VERIFY" "$PIPE_RUNNER" \
  '^\[ "\$c_idle" -le "\$idle_expected" \] \|\| sc_die' '^\[ "\$SC_CAP_ON" = 0 \] \|\| sc_capacity_check_idle "\$c_idle"$' '^sc_step "STAGE"$'
check_order "B runner: the capacity record starts after SUBMIT and before add-steps" "$PIPE_RUNNER" \
  '^  sc_step "SUBMIT"$' '^    sc_capacity_start awsc "\$cluster_id" "\$evidence/capacity"$' '^  sc_aws_out ids "emr add-steps --cluster-id \$cluster_id" awsc_in_work emr add-steps '
check_order "B runner: the wait loop takes due snapshots, then the steps-end snapshot and list follow it" "$PIPE_RUNNER" \
  '^  while \[ "\$interrupted" = 0 \]; do$' '^    \[ "\$SC_CAP_ON" = 0 \] \|\| sc_capacity_tick awsc "\$cluster_id" wait$' '^    sleep "\$poll_seconds"$' \
  '^  trap - INT TERM$' '^    cap_steps_end="\$\(sc_cap_now\)"$' \
  '^    sc_capacity_window_start awsc "\$cluster_id" "\$cap_steps_end" "\$\{step_ids\[@\]\}"$' \
  '^    sc_capacity_take awsc "\$cluster_id" steps-end$' '^    sc_capacity_record_instances awsc "\$cluster_id" steps-end$' '^sc_step "COLLECT"$'
check_order "B runner: the post-run window (from EMR's step end) and the final list run after COLLECT and before the summary" "$PIPE_RUNNER" \
  '^sc_step "COLLECT"$' '^if \[ -n "\$SC_CAP_DIR" \]; then$' "^    trap 'SC_CAP_STOP=1' INT TERM$" \
  '^    sc_capacity_post_window awsc "\$cluster_id" "\$\(\(SC_CAP_WINDOW_START \+ SC_CAP_POST_S\)\)"$' \
  '^    \[ "\$SC_CAP_STOP" = 1 \] \|\| sc_capacity_record_instances awsc "\$cluster_id" post-run$' '^  sc_capacity_finish$' '^sc_step "SUMMARY"$'
expect_eq "B runner: the window's trap never sets interrupted (the steps had ended; the step outcome decides)" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -F "SC_CAP_STOP=1" | grep -c 'interrupted' || true)" 0
expect_eq "B runner: both run summaries end with the capacity lines" "$(grep -cE '^    sc_capacity_summary_lines$' "$PIPE_RUNNER")" 2
check_order "B runner: the exit code comes from sc_exit_decision after the summary, and is the last command" "$PIPE_RUNNER" \
  '^sc_step "SUMMARY"$' \
  '^done_line="\$\(sc_exit_decision "\$interrupted" "\$timed_out" "\$final_state" "\$\(\[ -n "\$SC_CAP_DIR" \] && echo 1 \|\| echo 0\)" "\$SC_CAP_COMPLETE"\)"$' \
  '^sc_step "DONE rc=\$done_rc \$\{done_line#\* \}"$' '^exit "\$done_rc"$'
expect_eq "B runner: no other DONE or exit after the summary" \
  "$(sed -n '/^sc_step "SUMMARY"$/,$p' "$PIPE_RUNNER" | grep -vE '^[[:blank:]]*#' | grep -cE '(^|[^_])exit |DONE rc=' || true)" 2
expect_eq "B runner: every capacity read goes through awsc (no other wrapper is passed)" \
  "$(grep -vE '^[[:blank:]]*#' "$PIPE_RUNNER" | grep -E 'sc_capacity_(start|take|tick|record_instances|post_window|window_start) ' | grep -cv ' awsc "\$cluster_id"' || true)" 0
expect_eq "B lib: the capacity code names only the four read-only EMR subcommands" \
  "$(sed -n '/^# ------------------------------------------------------------------ EMR capacity timeline/,$p' "$LIB/pipeline-common.sh" | grep -vE '^[[:blank:]]*#' | grep -oE '(^|[^a-z-])emr [a-z-]+' | sed 's/.*emr /emr /' | LC_ALL=C sort -u | tr '\n' ';')" \
  "emr describe-cluster;emr describe-step;emr get-managed-scaling-policy;emr list-instances;"

# ------------------------------------------------------------------ B (R1): review fixes
# R1-1 the instance bound counts the primary on both sides (requested, MASTER included; and the
# managed-scaling maximum + 1). exp-a-hadoop's committed EMR_MAX_INSTANCES=3 against a cluster with
# MaximumCapacityUnits 3 is REFUSED: that cluster could reach 4 instances. The Hadoop arm is closed
# and is not rerun. The Spark arm is rerun as attempt three with EMR_MAX_INSTANCES=4 by human
# decision of 2026-11-27 (WO-16-I3), because the course cluster carries a Spot task group
# (1 primary + 2 core + 1 Spot task); it now passes the scaling bound.
sb() { local rc=0 out; out="$(lib sc_emr_scaling_bound "$1" "$2" 2>&1)" || rc=$?; printf 'rc=%s %s' "$rc" "$out"; }
expect_eq "B R1 scaling bound: 3 units + 1 primary = 4 fits EMR_MAX_INSTANCES=4 (exp-b)" "$(sb 3 4)" "rc=0 "
expect_eq "B R1 scaling bound: 3 units + 1 primary = 4 exceeds EMR_MAX_INSTANCES=3" "$(sb 3 3)" \
  "rc=2 ==> [t] REFUSED: managed scaling maximum 3 core/task units + 1 primary = 4 instances exceeds EMR_MAX_INSTANCES=3"
expect_eq "B R1 scaling bound: 2 units fit EMR_MAX_INSTANCES=3" "$(sb 2 3)" "rc=0 "
expect_has "B R1 scaling bound: 4 units refuse at the ceiling of 4 instances" "$(sb 4 4)" "rc=2 ==> [t] REFUSED: managed scaling maximum 4 core/task units + 1 primary = 5 instances exceeds EMR_MAX_INSTANCES=4"
expect_has "B R1 scaling bound: a non-number refuses" "$(sb None 4)" "rc=2 ==> [t] REFUSED: managed scaling maximum 'None' is not a whole number"
a_max="$(sed -n 's/^EMR_MAX_INSTANCES=//p' "$RUNS/exp-a-hadoop.course.conf" | tr -d '\r')"
expect_has "B R1 exp-a-hadoop.course.conf (EMR_MAX_INSTANCES=$a_max) is refused against a 3-unit cluster (new, correct behaviour)" \
  "$(sb 3 "$a_max")" "rc=2 ==> [t] REFUSED: managed scaling maximum 3 core/task units + 1 primary = 4 instances exceeds EMR_MAX_INSTANCES=3"
a_max="$(sed -n 's/^EMR_MAX_INSTANCES=//p' "$RUNS/exp-a-spark.course.conf" | tr -d '\r')"
expect_eq "B R1 exp-a-spark.course.conf (EMR_MAX_INSTANCES=$a_max) passes the scaling bound of a 3-unit cluster (human decision 2026-11-27)" \
  "$(sb 3 "$a_max")" "rc=0 "
b_max="$(sed -n 's/^EMR_MAX_INSTANCES=//p' "$RUNS/exp-b-hadoop.course.conf" | tr -d '\r')"
expect_eq "B R1 exp-b-hadoop.course.conf passes both bounds against the course cluster (3 units; 1 + 2 core requested)" \
  "$(sb 3 "$b_max") $(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t2\t2\nTASK\tm5.xlarge\t0\t0\n' ev_count "$b_max")" \
  "rc=0  rc=0 instances=3 running=3 groups=MASTER:m5.xlarge:1/1 CORE:m5.xlarge:2/2 TASK:m5.xlarge:0/0"
expect_eq "B R1 the requested count includes MASTER: 1 + 2 core + 1 Spot task = 4 fits exp-b, refuses 3" \
  "$(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t2\t2\nTASK\tm5.xlarge\t1\t1\n' ev_count 4) | $(ev ok 'MASTER\tm5.xlarge\t1\t1\nCORE\tm5.xlarge\t2\t2\nTASK\tm5.xlarge\t1\t1\n' ev_count 3)" \
  "rc=0 instances=4 running=4 groups=MASTER:m5.xlarge:1/1 CORE:m5.xlarge:2/2 TASK:m5.xlarge:1/1 | rc=2 ==> [t] REFUSED: cluster requests 4 instances; bound is 2..3"
check_order "B R1 runner: the scaling bound uses sc_emr_scaling_bound after the policy read" "$PIPE_RUNNER" \
  '^sc_aws_out c_max "emr get-managed-scaling-policy --cluster-id \$cluster_id" awsc ' '^\[\[ "\$c_max" =~ \^\[0-9\]\+\$ \]\] \|\| sc_die' \
  '^sc_emr_scaling_bound "\$c_max" "\$max_instances"$' '^sc_aws_out busy '
expect_eq "B R1 runner: the old units-only comparison is gone" "$(grep -cF '[ "$c_max" -le "$max_instances" ]' "$PIPE_RUNNER" || true)" 0
expect_eq "B R1 runner: CEIL_INSTANCES stays 4 total instances (EMR_MAX_INSTANCES <= it)" \
  "$(grep -cE '^readonly CEIL_INSTANCES=4$' "$PIPE_RUNNER") $(grep -cF 'sc_uint EMR_MAX_INSTANCES "$max_instances" 2 "$CEIL_INSTANCES"' "$PIPE_RUNNER")" "1 1"

# R1-2 redaction of capacity/errors.txt: account IDs, role and session names, IPs, host names.
RED_IN='User: arn:aws:sts::123456789012:assumed-role/sc-deploy/sess-1 and arn:aws:iam::210987654321:role/scholarchain-course-emr-instance on 10.42.1.23 (ip-10-42-1-23.ec2.internal, ec2-3-4-5-6.compute-1.amazonaws.com) at elasticmapreduce.us-east-1.amazonaws.com; ip-10-0-0-9 count 5 at 2026-11-22T10:00:00Z'
expect_eq "B R1 sc_redact_text masks account IDs, role and session names, IPv4, dashed IPs, and host names" \
  "$(printf '%s\n' "$RED_IN" | lib sc_redact_text)" \
  'User: arn:aws:sts::<account-id>:assumed-role/<role>/<session> and arn:aws:iam::<account-id>:role/<name> on <ip> (<host>, <host>) at <host>; ip-<ip> count 5 at 2026-11-22T10:00:00Z'
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/red"'"; export STUB_MODE=fail-sensitive; sc_capacity_take capawsc j-ABCDEFGH1234 wait; echo "errors=$SC_CAP_ERRORS"')"
expect_has "B R1 a sensitive CLI error is recorded" "$got" "errors=1"
red_file="$(cat "$CD/red/errors.txt" 2>&1 || true)"
if [[ "$got$red_file" =~ 123456789012|210987654321|sc-deploy-role|botocore-session-x|scholarchain-course-emr-instance|10\.42\.1\.23|10-42-1-23|compute-1\.amazonaws|prof-cap-x ]]; then
  flunk "B R1 errors.txt and the WARN hold no account ID, role, session, IP, host, or profile" "$(one_line "$red_file")"
else
  pass "B R1 errors.txt and the WARN hold no account ID, role, session, IP, host, or profile"
fi
expect_has "B R1 errors.txt keeps the redacted error text" "$red_file" \
  "User: arn:aws:sts::<account-id>:assumed-role/<role>/<session> is not authorized (role arn:aws:iam::<account-id>:role/<name>, from <ip> via <host> and <host>; profile <value of AWS_PROFILE>)"

# R1-3 the window starts at EMR's step EndDateTime (the latest of the steps), not client detection.
W_EPOCH="$(date -u -d '2026-11-22T16:45:30Z' +%s)"
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/ws"'"; sc_capacity_window_start capawsc j-ABCDEFGH1234 1000 s-AAA1 s-BBB2; echo "start=$SC_CAP_WINDOW_START src=$SC_CAP_WINDOW_SRC errors=$SC_CAP_ERRORS"')"
expect_eq "B R1 the window starts at the latest step EndDateTime (time zones honoured, CR removed)" "$got" "rc=0 start=$W_EPOCH src=emr-step-end errors=0"
expect_eq "B R1 one read-only describe-step per step" "$(grep -c '^emr describe-step --cluster-id j-ABCDEFGH1234 --step-id s-[A-Z0-9]* --query Step.Status.Timeline.EndDateTime --output text$' "$CAP/calls")" 2
got="$(cap_lib ok "$CAPON" 'sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/ws2"'"; sc_capacity_window_start capawsc j-ABCDEFGH1234 1000 s-AAA1 s-CCC3; echo "start=$SC_CAP_WINDOW_START src=$SC_CAP_WINDOW_SRC errors=$SC_CAP_ERRORS"')"
expect_has "B R1 a step without EndDateTime falls back to client detection and is recorded" "$got" "start=1000 src=client-detection errors=1"
expect_has "B R1 the missing EndDateTime is in errors.txt" "$(cat "$CD/ws2/errors.txt")" "window-start s-CCC3"
got="$(cap_lib fail-step "$CAPON" 'SC_CAP_DIR="'"$CD/ws3"'"; mkdir -p "$SC_CAP_DIR"; sc_capacity_window_start capawsc j-ABCDEFGH1234 1000 s-AAA1; echo "start=$SC_CAP_WINDOW_START src=$SC_CAP_WINDOW_SRC errors=$SC_CAP_ERRORS"')"
expect_has "B R1 a failed describe-step falls back, is recorded, and is not fatal" "$got" "start=1000 src=client-detection errors=1"
expect_has "B R1 the failed describe-step is recorded masked and redacted" "$(cat "$CD/ws3/errors.txt")" \
  "failed (AWS CLI exit 254): An error occurred (ThrottlingException) when calling the DescribeStep operation: Rate exceeded for arn:aws:sts::<account-id>:assumed-role/<role>/<session> (<value of AWS_PROFILE>)"

# R1-4 exit-code decision (sc_exit_decision <interrupted> <timed out> <state> <record> <complete>).
for c in "0 0 COMPLETED 1 1|0 state=COMPLETED" "0 0 COMPLETED 1 0|2 state=COMPLETED (capacity record incomplete; see capacity/errors.txt and capacity-config.txt)" \
  "0 0 COMPLETED 0 0|0 state=COMPLETED" "0 0 FAILED 1 0|1 state=FAILED" "0 0 CANCELLED 1 0|1 state=CANCELLED" \
  "0 0 INTERRUPTED 1 0|1 state=INTERRUPTED" "0 0 UNKNOWN 1 1|1 state=UNKNOWN" "0 1 CANCELLED 1 0|124 (wall-clock bound reached)" \
  "0 1 COMPLETED 1 0|124 (wall-clock bound reached)" "1 0 CANCELLED 1 0|130 (interrupted)" "1 1 COMPLETED 1 0|130 (interrupted)" \
  "0 0 SKIPPED-ALREADY-COMPLETE 0 0|0 state=SKIPPED-ALREADY-COMPLETE"; do
  IFS='|' read -r cin cwant <<< "$c"
  read -r -a cargs <<< "$cin"
  expect_eq "B R1 exit decision: interrupted=${cargs[0]} timedOut=${cargs[1]} ${cargs[2]} record=${cargs[3]} complete=${cargs[4]}" "$(lib sc_exit_decision "${cargs[@]}")" "$cwant"
done
# An interrupt of the post-run window (after a terminal step state): recorded, never 130.
CAP_WINT='sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/wint"'"; SC_CAP_LISTS=1; SC_CAP_STOP=1; sc_capacity_post_window capawsc j-ABCDEFGH1234 1600; sc_capacity_finish; printf "%s|%s|%s|%s" "$(sc_capacity_summary_lines | tr "\n" " ")" "$(sc_exit_decision 0 0 FAILED 1 "$SC_CAP_COMPLETE")" "$(sc_exit_decision 0 0 COMPLETED 1 "$SC_CAP_COMPLETE")" "$(sc_exit_decision 0 0 CANCELLED 1 "$SC_CAP_COMPLETE")"'
expect_eq "B R1 an interrupted window is recorded and the step outcome decides (FAILED 1, COMPLETED 2, CANCELLED 1)" "$(cap_lib ok "$CAPON" "$CAP_WINT")" \
  "rc=0 capacityRecord=capacity capacityComplete=0 capacitySnapshots=1 capacityErrors=0 capacityInstanceLists=1 capacityWindowInterrupted=1 |1 state=FAILED|2 state=COMPLETED (capacity record incomplete; see capacity/errors.txt and capacity-config.txt)|1 state=CANCELLED"
expect_has "B R1 capacity-config.txt records the window" "$(cat "$CD/wint/capacity-config.txt")" "windowStart=0"$'\n'"windowStartSource=none"$'\n'"windowInterrupted=1"

# R1-5 a slow capacity read delays the loop by at most one call: one tick makes at most one read,
# the next read is due an interval after the slow one RETURNS (no catch-up burst), and a hung read
# is cut off by the client timeout. The runner calls sc_capacity_tick once per step poll, between
# the deadline check and the sleep (checked above), so step detection and the wall-clock cancel
# wait for at most that one bounded call.
CAP_SLOW='sc_capacity_config 60 1800 60; SC_CFG[CAPACITY_MAX_SNAPSHOTS]=400; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/slow"'"; export STUB_MODE=slow
  sc_cap_sleep 60; t0=$(cat "$CAPCLK"); sc_capacity_tick capawsc j-ABCDEFGH1234 wait; t1=$(cat "$CAPCLK")
  sc_capacity_tick capawsc j-ABCDEFGH1234 wait; t2=$(cat "$CAPCLK")
  sc_cap_sleep 30; sc_capacity_tick capawsc j-ABCDEFGH1234 wait; t3=$(cat "$CAPCLK")
  sc_cap_sleep 30; sc_capacity_tick capawsc j-ABCDEFGH1234 wait; t4=$(cat "$CAPCLK")
  printf "tick1=%s tick2=%s tick3=%s tick4=%s count=%s" "$((t1 - t0))" "$((t2 - t1))" "$((t3 - t2 - 30))" "$((t4 - t3 - 30))" "$SC_CAP_COUNT"'
expect_eq "B R1 a 500 s read: one call per tick, then none until 60 s after it returned" "$(cap_lib ok "$CAPON" "$CAP_SLOW")" "rc=0 tick1=500 tick2=0 tick3=0 tick4=500 count=3"
expect_eq "B R1 the slow run made exactly 3 describe-cluster reads (submission + 2)" "$(grep -c '^emr describe-cluster' "$CAP/calls")" 3
CAP_HANG='sc_capacity_config 60 1800 60; sc_capacity_start capawsc j-ABCDEFGH1234 "'"$CD/hang"'"; export STUB_MODE=hang
  tawsc1() { local rc=0; timeout 1 aws --region us-east-1 "$@" | tr -d "\r" || rc=$?; return "$rc"; }
  sc_cap_sleep 60; s=$(date +%s); sc_capacity_tick tawsc1 j-ABCDEFGH1234 wait; e=$(date +%s)
  printf "elapsed_ok=%s errors=%s" "$([ $((e - s)) -le 3 ] && echo yes || echo "no:$((e - s))")" "$SC_CAP_ERRORS"'
got="$(cap_lib ok "$CAPON" "$CAP_HANG")"
expect_has "B R1 a hung read is cut off by the client timeout (1 s; the 5 s read never completes) and recorded" "$got" "elapsed_ok=yes errors=1"
expect_has "B R1 the cut-off read is recorded as the timeout's exit code, not as 0" "$(cat "$CD/hang/errors.txt")" "failed (AWS CLI exit 124)"
expect_eq "B lib: the capacity code has no direct aws command (the caller's wrapper only)" \
  "$(sed -n '/^# ------------------------------------------------------------------ EMR capacity timeline/,$p' "$LIB/pipeline-common.sh" | grep -vE '^[[:blank:]]*#' | grep -cE '(^|[;&|(][[:blank:]]*|^[[:blank:]]*)(timeout [^ ]+ )?aws ' || true)" 0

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

# ------------------------------------------------------------------ Q
# WO-15-AE-JQ: jq 1.6 compatibility of every literal jq program in scripts/*.sh and scripts/lib/*.sh
# (read as text, never executed; jq-programs.awk lists them). The archive-evidence.sh INDEX.json
# program failed on jq-1.6 with "syntax error, unexpected label, expecting IDENT or __loc__":
# jq 1.6 lexes a keyword as a keyword even after '$', so '$label' (from '--arg label') does not
# parse; jq 1.7 accepts it. The static rules below hold for any jq version: no jq variable or
# binding is named after a jq 1.6 keyword, and no object key is a bare keyword (bare or shorthand);
# every object key of archive-evidence.sh is a quoted string. Then every literal program is
# compiled by the installed jq (exit code 3 is a jq compile error); on jq-1.6 a control shows the
# pre-repair INDEX.json program is refused exactly as reported.
JQ_AWK="$HERE/jq-programs.awk"
JQ_KW='def|as|if|then|elif|else|end|reduce|foreach|try|catch|label|import|include|and|or|not|__loc__'
JQ_FILES=("$SCRIPTS"/*.sh "$LIB"/*.sh)
jq_records() { LC_ALL=C awk -f "$JQ_AWK" "$1"; }
# jq_summary <file>: one line per record: L<line> <cmd> <bindings> <program, newlines as \n> or L<line> <cmd> DYN
jq_summary() {
  local rec hdr prog kind line cmd spec
  while IFS= read -r -d $'\x1e' rec; do
    hdr="${rec%%$'\n'*}"
    read -r kind line cmd spec <<< "$hdr"
    if [ "$kind" = @@DYN ]; then printf 'L%s %s DYN\n' "$line" "$cmd"; continue; fi
    prog="${rec#*$'\n'}"
    printf 'L%s %s %s %s\n' "$line" "$cmd" "$spec" "${prog//$'\n'/\\n}"
  done < <(jq_records "$1")
}
# jq_findings <file> <label> [strict]: one line per rule violation, '<label>:<line>: <rule>: <text>'.
# strict: every object key is a quoted string (no bare identifier key, no shorthand {name}).
jq_findings() {
  local f="$1" name="$2" strict="${3:-0}" rec hdr prog line cmd spec b m
  while IFS= read -r -d $'\x1e' rec; do
    hdr="${rec%%$'\n'*}"
    case "$hdr" in "@@JQ "*) ;; *) continue ;; esac
    prog="${rec#*$'\n'}"
    read -r _ line cmd spec <<< "$hdr"
    for b in $spec; do
      [ "$b" = - ] || ! [[ "${b#*:}" =~ ^($JQ_KW)$ ]] || printf '%s:%s: keyword binding: --%s %s\n' "$name" "$line" "${b%%:*}" "${b#*:}"
    done
    while IFS= read -r m; do printf '%s:%s: keyword variable: %s\n' "$name" "$line" "$m"; done < <(grep -oE "\\\$($JQ_KW)\\b" <<< "$prog" || true)
    while IFS= read -r m; do printf '%s:%s: bare keyword key: %s\n' "$name" "$line" "$m"; done < <(grep -oE "(^|[{,])[[:space:]]*($JQ_KW)[[:space:]]*:" <<< "$prog" || true)
    while IFS= read -r m; do printf '%s:%s: shorthand keyword key: %s\n' "$name" "$line" "$m"; done < <(grep -oE "[{,][[:space:]]*\\\$?($JQ_KW)[[:space:]]*[,}]" <<< "$prog" || true)
    [ "$strict" = 1 ] || continue
    while IFS= read -r m; do printf '%s:%s: unquoted key: %s\n' "$name" "$line" "$m"; done < <(grep -oE '(^|[{,])[[:space:]]*[A-Za-z_][A-Za-z0-9_]*[[:space:]]*:' <<< "$prog" || true)
    while IFS= read -r m; do printf '%s:%s: shorthand key: %s\n' "$name" "$line" "$m"; done < <(grep -oE '[{,][[:space:]]*\$?[A-Za-z_][A-Za-z0-9_]*[[:space:]]*[,}]' <<< "$prog" || true)
  done < <(jq_records "$f")
}
# jq_compile <file> <label>: '<label>:<line>: <first error line>' for each literal program that the
# installed jq refuses to compile (exit 3). Every $name the program reads is bound to a dummy
# string ($__loc__ and $ENV excepted); -n and an empty standard input, so nothing is read.
jq_compile() {
  local f="$1" name="$2" rec hdr prog line v rc err a
  while IFS= read -r -d $'\x1e' rec; do
    hdr="${rec%%$'\n'*}"
    case "$hdr" in "@@JQ "*) ;; *) continue ;; esac
    prog="${rec#*$'\n'}"
    read -r _ line _ <<< "$hdr"
    a=()
    while IFS= read -r v; do
      v="${v#\$}"
      case "$v" in '' | __loc__ | E''NV) ;; *) a+=(--arg "$v" x) ;; esac
    done < <(grep -oE '\$[A-Za-z_][A-Za-z0-9_]*' <<< "$prog" | LC_ALL=C sort -u || true)
    rc=0
    err="$(timeout 10 jq -n "${a[@]}" "$prog" < /dev/null 2>&1 > /dev/null)" || rc=$?
    [ "$rc" != 3 ] || printf '%s:%s: %s\n' "$name" "$line" "$(printf '%s\n' "$err" | head -n 1)"
    [ "$rc" != 124 ] || printf '%s:%s: timed out\n' "$name" "$line"
  done < <(jq_records "$f")
}

# The extractor on a fixture with every construct it must handle.
JQF="$work/jq-fixture.sh"
{
  printf '%s\n' '#!/usr/bin/env bash' 'dc_require_tools tar jq cp' "# jq -r '.comment' is a comment"
  printf '%s\n' 'x="$(jq -c --arg k "$1" --argjson n "$(jq length <<< "$y")" '"'"'{"a": $k}'"'"' f)"'
  printf '%s\n' "aws_jq -r '.A" "  | .B'" 'jq -r ".dyn.$1" f' "cat <<'EOF'" "jq -r '.heredoc'" 'EOF'
  printf '%s\n' "if jq -e 'type' f > /dev/null; then :; fi" 'v="$(jq --version 2>/dev/null || true)"'
  printf '%s\n' "jq -n \\" "  --arg a b \\" "  '[\$a]'" "printf 'jq is text' | jq -R . ; echo jq"
}  > "$JQF"
expect_eq "Q extractor: options, nested jq, aws_jq, comments, here-documents, continuations, dynamic programs" \
  "$(jq_summary "$JQF" | tr '\n' '|')" \
  'L4 jq - length|L4 jq arg:k argjson:n {"a": $k}|L5 aws_jq - .A\n  | .B|L7 jq DYN|L11 jq - type|L15 jq arg:a [$a]|L16 jq - .|'

JQ_ALL="$(for f in "${JQ_FILES[@]}"; do jq_summary "$f" | sed "s#^#$(basename "$f") #"; done)"
JQ_N="$(grep -cv ' DYN$' <<< "$JQ_ALL" || true)"
expect_eq "Q archive-evidence.sh: 5 literal jq programs, none dynamic" \
  "$(grep -c '^archive-evidence.sh ' <<< "$JQ_ALL") $(grep -c '^archive-evidence.sh .* DYN$' <<< "$JQ_ALL")" "5 0"
expect_has "Q archive-evidence.sh: the INDEX.json program is found, with its bindings" "$(grep '^archive-evidence.sh ' <<< "$JQ_ALL")" \
  'jq arg:env arg:lbl arg:git arg:at arg:plan argjson:deployed argjson:sources argjson:bytes {"schema": "scholarchain-evidence-index-v1", "environment": $env, "label": $lbl,'
if [ "$JQ_N" -ge 200 ]; then pass "Q at least 200 literal jq programs found in scripts/ ($JQ_N)"; else flunk "Q at least 200 literal jq programs found in scripts/" "found $JQ_N"; fi
printf 'NOTE Q dynamic jq programs (built from expansions, not checked): %s\n' "$(grep ' DYN$' <<< "$JQ_ALL" | cut -d' ' -f1,2 | tr '\n' ' ')"

jq_static="$(for f in "${JQ_FILES[@]}"; do jq_findings "$f" "$(basename "$f")"; done)"
expect_eq "Q no jq program binds or reads a jq 1.6 keyword variable or uses a bare keyword key (any jq version)" "$jq_static" ""
expect_eq "Q archive-evidence.sh: every jq object key is a quoted string" "$(jq_findings "$ARCHIVER" archive-evidence.sh 1)" ""
JQ_VERSION="$(jq --version 2>&1 || true)"
printf 'NOTE Q installed jq: %s\n' "$JQ_VERSION"
expect_eq "Q every literal jq program in scripts/ compiles under the installed jq ($JQ_VERSION)" \
  "$(for f in "${JQ_FILES[@]}"; do jq_compile "$f" "$(basename "$f")"; done)" ""

# Controls: the pre-repair INDEX.json bindings and keys (a mutated copy) are found by each rule.
JQM="$work/archive-evidence.pre-repair.sh"
sed -e 's/--arg lbl "\$label"/--arg label "$label"/' -e 's/"label": \$lbl/label: $label/' -e 's/"kind": \$k/kind: $k/' \
  -e 's/"family": \.family/family/' "$ARCHIVER" > "$JQM"
expect_eq "Q control: the mutation reintroduced the pre-repair text" \
  "$(grep -c -e '--arg label "\$label"' -e 'label: \$label' -e 'kind: \$k' -e '{family,' "$JQM")" 4
jq_m="$(jq_findings "$JQM" pre-repair)"
expect_has "Q control: --arg label is a keyword binding" "$jq_m" 'keyword binding: --arg label'
expect_has "Q control: \$label is a keyword variable" "$jq_m" 'keyword variable: $label'
expect_has "Q control: label: is a bare keyword key" "$jq_m" 'bare keyword key: , label:'
jq_m="$(jq_findings "$JQM" pre-repair 1)"
expect_has "Q control (strict): kind: is an unquoted key" "$jq_m" 'unquoted key: {kind:'
expect_has "Q control (strict): {family} is a shorthand key" "$jq_m" 'shorthand key: {family,'
jq_m="$(jq_findings "$JQF" fixture)$(printf '%s\n' "jq -n '{if: 1, \$x}'" "jq -n '{(\"a\"): 1} | .a as \$end | \$end'" > "$work/jq-kw.sh"; jq_findings "$work/jq-kw.sh" kw)"
expect_has "Q control: a bare 'if:' key is found" "$jq_m" 'kw:1: bare keyword key: {if:'
expect_has "Q control: 'as \$end' is a keyword variable" "$jq_m" 'kw:2: keyword variable: $end'
if [[ "$JQ_VERSION" == jq-1.6 ]]; then
  expect_has "Q control (jq-1.6): the pre-repair INDEX.json program is refused as reported" "$(jq_compile "$JQM" pre-repair)" \
    'syntax error, unexpected label, expecting IDENT or __loc__'
else
  printf 'NOTE Q control skipped: the installed jq is %s, not jq-1.6 (the static rules above still apply)\n' "$JQ_VERSION"
fi

printf 'DONE status=%s passed=%s failed=%s\n' "$([ "$failed" = 0 ] && echo PASSED || echo FAILED)" "$passed" "$failed"
[ "$failed" = 0 ]
