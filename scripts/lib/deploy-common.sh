# shellcheck shell=bash
# deploy-common.sh - shared helpers for plan.sh, deploy.sh, rollback.sh, smoke-test.sh,
# package.sh, archive-evidence.sh, check.sh, and the Terraform mode of cleanup.sh.
#
# Owner: infra-engineer (scripts/**). Sourced, never executed. Reuses pipeline-common.sh (step
# markers, sc_die, sc_sha256, sc_git_state, sc_is_inside_repo) and adds:
#   - greppable markers: '::step:: [tag] NAME', '::ok:: [tag] NAME', '::fail:: [tag] NAME reason'
#     (in addition to the '==> [tag]' lines of pipeline-common.sh)
#   - environment-name and Git-SHA validation, the clean-tree gate, the evidence directory
#   - Terraform invocation helpers that never prompt and never truncate output
#   - plan summary extraction from 'terraform show -json' (jq)
#   - Phase 13: code equivalence of HEAD and a planned commit, the PLAN-APPROVED gate record, the
#     clock-sync check, a bounded AWS CLI wrapper, and a read-only CloudWatch metric export
#   - Phase 13 repair (WO-13-13): the anchored gate record-line grammar (dc_record_line), the
#     secret-looking variable-name test (dc_sensitive_name), and the experiment counters checks
#     (dc_counters_problem, dc_counters_breach)
# Nothing here calls AWS or Terraform on its own; callers decide.

# pipeline-common.sh declares readonly variables, so it is sourced only once (cleanup.sh has
# already sourced it when it dispatches to the Terraform mode).
if ! declare -F sc_git_state > /dev/null; then
  # shellcheck source=pipeline-common.sh
  . "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/pipeline-common.sh"
fi

dc_step() { printf '::step:: %s %s\n' "$SC_TAG" "$*"; }
dc_ok() { printf '::ok:: %s %s\n' "$SC_TAG" "$*"; }
dc_fail() { printf '::fail:: %s %s\n' "$SC_TAG" "$*" >&2; exit 1; }

DC_TF_ROOT="$SC_REPO_ROOT/infra/terraform"
readonly DC_TF_ROOT
# shellcheck disable=SC2034 # used by plan.sh and deploy.sh
readonly DC_PLAN_SCHEMA='scholarchain-plan-v1'

# Resource types whose replacement or deletion loses data. A plan that replaces or deletes one is
# flagged and deploy.sh refuses it unless the human approved that exact count.
DC_STATEFUL_TYPES='["aws_s3_bucket","aws_s3vectors_vector_bucket","aws_s3vectors_index","aws_dynamodb_table","aws_neptune_cluster","aws_neptune_cluster_instance","aws_kms_key","aws_ecr_repository","aws_sqs_queue","aws_cloudwatch_log_group"]'
# Resource types that change permissions; listed separately in the summary for the security review.
DC_IAM_TYPES='["aws_iam_role","aws_iam_policy","aws_iam_role_policy","aws_iam_role_policy_attachment","aws_iam_instance_profile","aws_kms_key","aws_s3_bucket_policy","aws_s3vectors_vector_bucket_policy","aws_sqs_queue_policy","aws_sns_topic_policy","aws_security_group","aws_vpc_security_group_ingress_rule","aws_vpc_security_group_egress_rule","aws_s3_bucket_public_access_block"]'
# Resource types with a material hourly or capacity cost.
DC_COST_TYPES='["aws_nat_gateway","aws_neptune_cluster_instance","aws_emr_cluster","aws_lb","aws_vpc_endpoint","aws_ecs_service","aws_emr_instance_group"]'

# dc_require_tools <tool>...
dc_require_tools() {
  local t
  for t in "$@"; do command -v "$t" >/dev/null 2>&1 || sc_die "'$t' is not installed"; done
}

# dc_env_dir <env>: validates the name and prints the environment directory.
dc_env_dir() {
  [[ "$1" =~ ^[a-z][a-z0-9]{1,15}$ ]] || sc_die "environment name '$1' must be 2-16 of a-z 0-9 starting with a letter, no '-' (matches modules/stack)"
  local d="$DC_TF_ROOT/environments/$1"
  [ -d "$d" ] || sc_die "no environment directory $d"
  [ -f "$d/$1.tfvars" ] || sc_die "missing variable file $d/$1.tfvars"
  printf '%s' "$d"
}

# dc_require_clean_tree: refuses a dirty working tree (tracked or untracked changes).
dc_require_clean_tree() {
  sc_git_state
  [ "$SC_GIT_DIRTY" = 0 ] || {
    git -C "$SC_REPO_ROOT" status --porcelain >&2
    sc_die "the working tree is dirty; commit or remove the changes above first"
  }
}

# dc_only_profile_credentials: refuses static credentials in the environment (names checked only).
dc_only_profile_credentials() {
  local v
  for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN; do
    [ -z "${!v:-}" ] || sc_die "environment variable $v is set; unset it so that only the named AWS_PROFILE is used"
  done
  [ -n "${AWS_PROFILE:-}" ] || sc_die "AWS_PROFILE must name the profile to use"
  [[ "$AWS_PROFILE" =~ ^[A-Za-z0-9._-]+$ ]] || sc_die "AWS_PROFILE has unexpected characters"
}

# dc_expected_account: prints SCHOLARCHAIN_EXPECTED_ACCOUNT_ID after validation.
dc_expected_account() {
  local a="${SCHOLARCHAIN_EXPECTED_ACCOUNT_ID:-}"
  [[ "$a" =~ ^[0-9]{12}$ ]] && [ "$a" != 000000000000 ] || sc_die "SCHOLARCHAIN_EXPECTED_ACCOUNT_ID must be the real 12-digit account ID"
  printf '%s' "$a"
}

# dc_evidence_dir <kind> <env> <label>: creates and prints a new evidence directory outside the
# repository under SCHOLARCHAIN_EVIDENCE_ROOT (absolute). Never reuses a directory.
dc_evidence_dir() {
  local root="${SCHOLARCHAIN_EVIDENCE_ROOT:-}" d
  case "$root" in /*) ;; *) sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must be an absolute path outside the repository" ;; esac
  [[ "$root/" != */../* ]] || sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must not contain '..'"
  ! sc_is_inside_repo "$root" || sc_die "SCHOLARCHAIN_EVIDENCE_ROOT must be outside the repository"
  d="$root/$1/$2/$(date -u +%Y%m%dT%H%M%SZ)-$3"
  [ ! -e "$d" ] || sc_die "evidence directory already exists: $d"
  mkdir -p -- "$d"
  printf '%s' "$d"
}

# dc_tf <dir> <timeout seconds> <args...>: terraform with no prompts and no color. Output is
# passed through untouched (never truncated); the caller tees it into the evidence directory.
dc_tf() {
  local dir="$1" secs="$2"
  shift 2
  TF_IN_AUTOMATION=1 TF_INPUT=0 timeout --kill-after=30s "$secs" terraform -chdir="$dir" "$@"
}

# dc_plan_summary <plan.json>: one 'key=value' line per count, then the itemised lists.
# Counts: add, change, destroy, replace, import; stateful replacements and deletions (the deploy
# gate); every create/update/delete of a stateful resource; IAM changes (aws_iam_*); all
# security-relevant changes; high-cost resources created.
dc_plan_summary() {
  jq -r --argjson st "$DC_STATEFUL_TYPES" --argjson iam "$DC_IAM_TYPES" --argjson cost "$DC_COST_TYPES" '
    def acts: .change.actions;
    def is_replace: (acts | index("delete") != null and index("create") != null);
    (.resource_changes // []) as $rc
    | [$rc[] | select(acts == ["create"])] as $add
    | [$rc[] | select(acts == ["update"])] as $chg
    | [$rc[] | select(acts == ["delete"])] as $del
    | [$rc[] | select(is_replace)] as $rep
    | [$rc[] | select(.change.importing != null)] as $imp
    | [$rc[] | select((is_replace or acts == ["delete"]) and (.type as $t | $st | index($t) != null))] as $stateful
    | [$rc[] | select((acts != ["no-op"] and acts != ["read"]) and (.type as $t | $iam | index($t) != null))] as $sec
    | [$rc[] | select((acts != ["no-op"] and acts != ["read"]) and (.type | startswith("aws_iam_")))] as $iamc
    | [$rc[] | select((acts != ["no-op"] and acts != ["read"]) and (.type as $t | $st | index($t) != null))] as $stall
    | [$rc[] | select((acts | index("create") != null) and (.type as $t | $cost | index($t) != null))] as $hc
    | "add=\($add | length)",
      "change=\($chg | length)",
      "destroy=\($del | length)",
      "replace=\($rep | length)",
      "import=\($imp | length)",
      "stateful_replace_or_delete=\($stateful | length)",
      "stateful_changes=\($stall | length)",
      "iam_changes=\($iamc | length)",
      "security_changes=\($sec | length)",
      "high_cost_creates=\($hc | length)",
      ($stateful[] | "STATEFUL\t\(.change.actions | join("+"))\t\(.address)"),
      ($stall[] | "STATEFUL-ACTION\t\(.change.actions | join("+"))\t\(.address)"),
      ($iamc[] | "IAM\t\(.change.actions | join("+"))\t\(.address)"),
      ($rep[] | "REPLACE\t\(.address)"),
      ($del[] | "DESTROY\t\(.address)"),
      ($imp[] | "IMPORT\t\(.address)"),
      ($sec[] | "SECURITY\t\(.change.actions | join("+"))\t\(.address)"),
      ($hc[] | "COST\t\(.address)")
  ' "$1"
}

# dc_summary_value <summary file> <key>
dc_summary_value() { sed -n "s/^$2=//p" "$1" | head -n 1; }

# ------------------------------------------------------------------ Phase 13 helpers

# dc_code_equivalent <40-hex sha>: 0 when HEAD is <sha>, or HEAD descends from <sha> and every path
# changed since then is under docs/agent-runs/ or releases/ (the human records the plan approval
# and release records in commits made after planning, so HEAD moves without any code change).
# Anything else (a change to code, scripts, infra, build, prompts, datasets) returns 1.
DC_ALLOWED_DRIFT_RE='^(docs/agent-runs|releases)/'
readonly DC_ALLOWED_DRIFT_RE
dc_code_equivalent() {
  local want="$1" head drift
  [[ "$want" =~ ^[0-9a-f]{40}$ ]] || return 1
  head="$(git -C "$SC_REPO_ROOT" rev-parse HEAD)" || return 1
  [ "$head" = "$want" ] && return 0
  git -C "$SC_REPO_ROOT" cat-file -e "$want^{commit}" 2>/dev/null || return 1
  git -C "$SC_REPO_ROOT" merge-base --is-ancestor "$want" "$head" || return 1
  # --no-renames: a rename is reported as its deleted old path and its added new path, so a code
  # file moved into docs/agent-runs/ still shows the code path and counts as drift.
  drift="$(git -C "$SC_REPO_ROOT" diff --no-renames --name-only "$want" "$head" | grep -vE "$DC_ALLOWED_DRIFT_RE" || true)"
  if [ -n "$drift" ]; then
    printf '%s\n' "$drift" | head -n 20 | sed 's/^/    changed since the planned commit: /' >&2
    return 1
  fi
  return 0
}

# Gate APPROVAL record-line grammar, shared byte for byte with EXPERIMENT-APPROVED in
# experiments/_contract/validate-experiment-manifest.sh (revocations use the loose rule of
# dc_revocation_line below, not this grammar). A gate line is an approval record only if the WHOLE
# line is: optional blanks, one optional list marker ("- " or "* "), the record either bare or
# wrapped in exactly one pair of backticks, optional trailing blanks, and an optional CR:
#   ^[[:blank:]]*([-*] )?(`<record>`|<record>)[[:blank:]]*\r?$
# Anything else on the line (a quote, "REJECTED:", "not", prose, a trailing comment) means the line
# is not a record.
DC_RECORD_PRE='^[[:blank:]]*([-*] )?'
DC_RECORD_POST='[[:blank:]]*'$'\r''?$'
readonly DC_RECORD_PRE DC_RECORD_POST
# dc_record_line <line> <record ERE, unanchored>: 0 when <line> is exactly one record under the
# grammar above. Then DC_RECORD_FIELDS holds the record ERE's own capture groups, in order (index 0
# is the record's group 1).
dc_record_line() {
  local re="$DC_RECORD_PRE(\`$2\`|$2)$DC_RECORD_POST" body
  DC_RECORD_FIELDS=()
  [[ "$1" =~ $re ]] || return 1
  body="${BASH_REMATCH[2]}"
  if [[ "$body" == \`*\` ]]; then body="${body#\`}"; body="${body%\`}"; fi
  re="^$2\$"
  [[ "$body" =~ $re ]] || return 1
  DC_RECORD_FIELDS=("${BASH_REMATCH[@]:1}")
}

# dc_revocation_line <line> <token> <field> <64-hex sha>: the LOOSE revocation rule (Phase 13 human
# decision; it fails closed). 0 when the line contains <token> as a whole token AND
# '<field>=<sha>' as a whole field, anywhere and in any surrounding text, backticks, or markers:
#   token: (^|[^A-Za-z0-9_-])<token>([^A-Za-z0-9_-]|$)
#   field: (^|[^A-Za-z0-9_])<field>=<sha>([^0-9A-Fa-f]|$)
# A longer token (XPLAN-REVOKED, PLAN-REVOKED-X) or a longer hex string does not match, and a
# revocation naming another sha does not revoke. Used for PLAN-REVOKED (here) and
# EXPERIMENT-REVOKED (run-experiment.sh does not parse revocations; the validator does).
dc_revocation_line() {
  local tok_re="(^|[^A-Za-z0-9_-])$2([^A-Za-z0-9_-]|\$)" sha_re="(^|[^A-Za-z0-9_])$3=$4([^0-9A-Fa-f]|\$)"
  [[ "$4" =~ ^[0-9a-f]{64}$ ]] || return 1
  [[ "$1" =~ $tok_re ]] && [[ "$1" =~ $sha_re ]]
}

# dc_plan_approval <gate path> <env> <plan sha256> <planned git sha>: refuses (exit 2) unless the
# human-owned gate file, as committed at HEAD (never the working copy), holds exactly one distinct
#   PLAN-APPROVED environment=<env> plan_sha256=<64 hex> git_sha=<40 hex> approver=<handle> approved_on=<YYYY-MM-DD>
# record for <plan sha256> (strict whole-line grammar above, dc_record_line), and no line that
# revokes it (loose rule, dc_revocation_line: any line containing the token PLAN-REVOKED and
# plan_sha256=<plan sha256>, whatever surrounds them). A revocation always overrides an approval.
# The environment and git_sha of the record must equal <env> and <planned git sha>. Sets
# DC_APPROVER, DC_APPROVED_ON.
dc_plan_approval() {
  local rel="$1" env="$2" sha="$3" gsha="$4" text line app_rec g_env g_sha revoked=0
  local -a recs=() uniq=()
  [[ "$rel" =~ ^docs/agent-runs/phase-[0-9]{2}/human-gate\.md$ ]] ||
    sc_die "--human-gate must be docs/agent-runs/phase-NN/human-gate.md (repository-relative), got '$rel'"
  [[ "$sha" =~ ^[0-9a-f]{64}$ ]] || sc_die "the plan sha256 must be 64 lowercase hex characters"
  git -C "$SC_REPO_ROOT" ls-files --error-unmatch -- "$rel" > /dev/null 2>&1 ||
    sc_die "$rel is not tracked by git; the human commits the approval before the deploy"
  text="$(git -C "$SC_REPO_ROOT" show "HEAD:$rel")" || sc_die "cannot read $rel at HEAD"
  app_rec='PLAN-APPROVED environment=([a-z][a-z0-9]{1,15}) plan_sha256=([0-9a-f]{64}) git_sha=([0-9a-f]{40}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2})'
  while IFS= read -r line || [ -n "$line" ]; do
    if dc_revocation_line "$line" PLAN-REVOKED plan_sha256 "$sha"; then revoked=1; fi
    if dc_record_line "$line" "$app_rec" && [ "${DC_RECORD_FIELDS[1]}" = "$sha" ]; then
      recs+=("${DC_RECORD_FIELDS[0]} ${DC_RECORD_FIELDS[2]} ${DC_RECORD_FIELDS[3]} ${DC_RECORD_FIELDS[4]}")
    fi
  done <<< "$text"
  [ "$revoked" = 0 ] || sc_die "$rel revokes plan_sha256=$sha (a line contains PLAN-REVOKED and plan_sha256=$sha)"
  [ "${#recs[@]}" -gt 0 ] || sc_die "$rel (at HEAD) has no PLAN-APPROVED record for plan_sha256=$sha"
  mapfile -t uniq < <(printf '%s\n' "${recs[@]}" | LC_ALL=C sort -u)
  [ "${#uniq[@]}" = 1 ] || sc_die "$rel has ${#uniq[@]} different PLAN-APPROVED records for plan_sha256=$sha (ambiguous)"
  # shellcheck disable=SC2034 # DC_APPROVER and DC_APPROVED_ON are read by the callers
  read -r g_env g_sha DC_APPROVER DC_APPROVED_ON <<< "${uniq[0]}"
  [ "$g_env" = "$env" ] || sc_die "the approval of plan_sha256=$sha is for environment $g_env, not $env"
  [ "$g_sha" = "$gsha" ] || sc_die "the approval names git_sha=$g_sha, but the plan was made from $gsha"
}

# dc_clock_check: 0 when a local time source reports the clock synchronized; sets DC_CLOCK_METHOD
# (chronyc-tracking | timedatectl-ntp | none) and DC_CLOCK_OFFSET_MS (integer, or empty when the
# source gives none). Fails closed: no usable source, or an offset above 1000 ms, returns 1.
# WSL note: WSL 2 without systemd has neither source working; the check then refuses.
# shellcheck disable=SC2034 # DC_CLOCK_METHOD is read by the callers
dc_clock_check() {
  DC_CLOCK_METHOD=none
  DC_CLOCK_OFFSET_MS=''
  local out off v
  if command -v chronyc > /dev/null 2>&1 && out="$(timeout 10 chronyc -n tracking 2> /dev/null)"; then
    if grep -qE '^Leap status +: Normal' <<< "$out"; then
      off="$(sed -n 's/^System time *: \([0-9][0-9.]*\) seconds \(fast\|slow\).*/\1/p' <<< "$out" | head -n 1)"
      [ -z "$off" ] || DC_CLOCK_OFFSET_MS="$(awk -v s="$off" 'BEGIN { printf "%d", s * 1000 + 0.5 }')"
      if [ -n "$DC_CLOCK_OFFSET_MS" ] && [ "$DC_CLOCK_OFFSET_MS" -le 1000 ]; then
        DC_CLOCK_METHOD=chronyc-tracking
        return 0
      fi
      DC_CLOCK_OFFSET_MS=''
    fi
  fi
  if command -v timedatectl > /dev/null 2>&1 && v="$(timeout 10 timedatectl show -p NTPSynchronized --value 2> /dev/null)" && [ "$v" = yes ]; then
    DC_CLOCK_METHOD=timedatectl-ntp
    return 0
  fi
  return 1
}

# dc_awsj <args...>: read-or-write AWS CLI call with JSON output and hard timeouts, using
# DC_AWS_PROFILE and DC_AWS_REGION (callers set both after validating them). Never prints secrets:
# callers pass no secret on the command line.
dc_awsj() {
  timeout --kill-after=10s "${DC_AWS_TIMEOUT:-120}" aws --profile "$DC_AWS_PROFILE" --region "$DC_AWS_REGION" \
    --output json --cli-connect-timeout 15 --cli-read-timeout 90 "$@"
}

# dc_sensitive_name <variable name>: 0 when the name contains KEY, SECRET, TOKEN, PASSWORD,
# CREDENTIAL, or SESSION in any letter case (the words of DeploymentConfig.SensitiveWords, so it
# mirrors DeploymentConfig.visible). Such a variable is never read as a profile, Region, or account.
dc_sensitive_name() {
  local u="${1^^}"
  [[ "$u" == *KEY* || "$u" == *SECRET* || "$u" == *TOKEN* || "$u" == *PASSWORD* || "$u" == *CREDENTIAL* || "$u" == *SESSION* ]]
}

# dc_counters_problem <file>: prints why an experiment counters file cannot prove budget
# compliance, or nothing when it can. It can when the file holds exactly one JSON object whose
# requests, modelCalls, and tokens are each a number >= 0 (other keys are allowed). Otherwise the
# reason names the defect: no file, not valid JSON (with jq's parse error, never discarded), not
# exactly one value, not an object, or the missing, non-numeric, or negative counters. Always 0.
dc_counters_problem() {
  local f="$1" out
  if [ ! -f "$f" ]; then printf 'no counters file'; return 0; fi
  if ! out="$(jq -r -s '
      if length != 1 then "the file holds \(length) JSON values, not exactly one object"
      elif (.[0] | type) != "object" then "the file holds a JSON \(.[0] | type), not an object"
      else .[0] as $c
        | [("requests", "modelCalls", "tokens") | select((($c[.] | type) != "number") or ($c[.] < 0))]
        | if length > 0 then "missing, non-numeric, or negative counters: \(join(", "))" else "" end
      end' "$f" 2>&1)"; then
    printf 'not valid JSON (%s)' "$(printf '%s' "$out" | tr '\r\n' '  ' | cut -c1-200)"
    return 0
  fi
  printf '%s' "$out"
}

# dc_counters_breach <file> <request budget> <model-call budget> <token budget>: prints the first
# breached budget (a budget of 0 means not used, so any use is a breach), or nothing. Call it only
# after dc_counters_problem printed nothing; a jq error is returned (nonzero), never hidden.
dc_counters_breach() {
  jq -r --argjson r "$2" --argjson m "$3" --argjson t "$4" '
    [(if .requests > $r then "requests \(.requests) > requestBudget \($r)" else empty end),
     (if .modelCalls > $m then "modelCalls \(.modelCalls) > modelCallBudget \($m)" else empty end),
     (if .tokens > $t then "tokens \(.tokens) > tokenBudget \($t)" else empty end)] | first // empty' "$1"
}

# dc_cw_export <out dir> <namespace> <dimension value substring> <start UTC> <end UTC> <period s>
#              [max metrics, default 100]
# READ-ONLY CloudWatch export: list-metrics of the namespace (at most 2000 listed), keeps the
# metrics with a dimension value containing the substring (for example 'scholarchain-course'), at
# most <max metrics>, and writes get-metric-data for Average, Sum, Minimum, Maximum, SampleCount
# over [start, end] at <period> into <out dir>/<namespace>.*.json. Returns 1 on any AWS error.
dc_cw_export() {
  local out="$1" ns="$2" filter="$3" start="$4" end="$5" period="$6" max="${7:-100}"
  local safe="${ns//\//_}" n chunk=0 i
  mkdir -p -- "$out"
  dc_awsj cloudwatch list-metrics --namespace "$ns" --max-items 2000 > "$out/$safe.list.json" || return 1
  jq --arg f "$filter" --argjson max "$max" '[.Metrics[]? | select(any(.Dimensions[]?; (.Value | tostring | contains($f))))] | .[:$max]' \
    "$out/$safe.list.json" > "$out/$safe.selected.json" || return 1
  n="$(jq 'length' "$out/$safe.selected.json")"
  sc_note "cloudwatch $ns: $n metrics match '$filter' (bound $max)"
  # 20 metrics x 5 statistics = 100 queries per get-metric-data call (API limit 500).
  for ((i = 0; i < n; i += 20)); do
    chunk=$((chunk + 1))
    jq --argjson from "$i" --argjson p "$period" '
      [.[$from:$from + 20] | to_entries[] | .key as $k | .value as $m
       | ("Average", "Sum", "Minimum", "Maximum", "SampleCount") as $s
       | {Id: ("m\($k + $from)_\($s | ascii_downcase)"), Label: "\($m.MetricName) \($s) \([$m.Dimensions[]? | "\(.Name)=\(.Value)"] | join(","))",
          MetricStat: {Metric: $m, Period: $p, Stat: $s}, ReturnData: true}]' \
      "$out/$safe.selected.json" > "$out/$safe.queries-$chunk.json" || return 1
    dc_awsj cloudwatch get-metric-data --start-time "$start" --end-time "$end" \
      --metric-data-queries "file://$out/$safe.queries-$chunk.json" > "$out/$safe.data-$chunk.json" || return 1
  done
  return 0
}

# dc_utc_now: YYYY-MM-DDTHH:MM:SSZ
dc_utc_now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
