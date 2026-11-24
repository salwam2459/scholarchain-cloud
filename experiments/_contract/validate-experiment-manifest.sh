#!/usr/bin/env bash
# validate-experiment-manifest.sh - AWS-free validator for ScholarChain experiment manifests and
# experiment run records. Owner: experiment-engineer (experiments/**). Contract: experiments/README.md.
#
# USAGE
#   validate-experiment-manifest.sh [options] <manifest.json>
#   validate-experiment-manifest.sh --run-record <run-start.json | run-record.json>
#   validate-experiment-manifest.sh --checksum <manifest.json>    print the canonical sha256 only
#   validate-experiment-manifest.sh --canonical <file.json>       print the canonical form (jq -S .)
#
# OPTIONS (manifest mode)
#   --require-approval   also run stages 20-21: approval block complete, checksum matches
#   --phase NN           also run stages 22-23 against docs/agent-runs/phase-NN/human-gate.md of
#                        the repository (implies --require-approval). This is the run mode.
#   --gate-file <file>   stages 22-23 against an arbitrary file. TEST USE ONLY: a run must use --phase.
#   --check-repo         also run stages 30-32: tracked files, clean tree, commit SHA against HEAD
#   --repo <dir>         repository root for --phase and --check-repo (default: this checkout)
#
# STAGES AND EXIT CODES (stages run in this order; the first failing stage sets the exit code and
# every error of that stage is printed as 'ERROR [code] <path>: <message>' on stderr)
#   0   valid
#   2   usage error, missing tool, unreadable file, or internal error
#   10  not exactly one JSON object, not in canonical form, or a non-canonical number literal
#   11  missing or unknown schemaVersion
#   14  forbidden literal: account ID, ARN, Region, literal bucket, endpoint URL, model ID, secret,
#       email address, or non-ASCII text
#   12  structure: violates the JSON Schema (unknown field, wrong type, enum, pattern, range)
#   13  cross-field rule: over-limit workload, estimate above bound, path or prompt rule, or a
#       not-evaluated manifest with a non-zero budget
#   20  approval missing: status is not approved, or the approved block is incomplete
#   21  checksum mismatch: approval.manifestSha256 is not the canonical sha256
#   22  human-gate record missing, revoked, ambiguous, for another phase, or not matching the block
#   23  limits above the approved bound: limits.costBoundUsd exceeds the gate's cost_bound_usd
#   30  code.commitSha is not HEAD, and HEAD is not a descendant that changes only
#       experiments/**, docs/agent-runs/** or releases/** (computed with git diff --no-renames);
#       any change under experiments/_contract/** (this validator) after code.commitSha refuses
#   31  dirty working tree (tracked or untracked changes)
#   32  manifest or gate file not at its required path or not tracked, a referenced path missing at
#       HEAD, or (kind not-evaluated) an inventory sha256 that differs from the file at HEAD
#
# CANONICAL CHECKSUM: sha256 of the exact bytes printed by  jq -S -c 'del(.approval)' <manifest>
# (one line, terminated by a single LF). Stages 10 and 14 guarantee only printable-ASCII strings
# and plain integer literals, so jq 1.6 and 1.7 print identical bytes.
#
# NEVER: contact AWS, read credentials, write any file, or modify the repository.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIB="$HERE/lib"
MANIFEST_SCHEMA="$HERE/schema/experiment-manifest.v1.schema.json"
RECORD_SCHEMA="$HERE/schema/experiment-run-record.v1.schema.json"
MANIFEST_VERSION='scholarchain-experiment-manifest-v1'
RECORD_VERSION='scholarchain-experiment-run-record-v1'
RUN_ID_DOMAIN='scholarchain-experiment-run-v1'
MAX_BYTES=1048576
TAG='[validate-experiment-manifest]'
STAGE=ARGS
ALLOWED_DRIFT_RE='^(experiments|docs/agent-runs|releases)/'
CONTRACT_DRIFT_RE='^experiments/_contract/'

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }
die() { printf 'REFUSED %s %s\n' "$TAG" "$*" >&2; exit 2; }

# fail <code> <newline-separated messages>
fail() {
  local code="$1" line
  shift
  while IFS= read -r line; do
    [ -n "$line" ] && printf 'ERROR [%s] %s\n' "$code" "$line" >&2
  done <<< "$*"
  printf '::fail:: %s %s code=%s file=%s\n' "$TAG" "$STAGE" "$code" "$FILE" >&2
  exit "$code"
}

mode=manifest
require_approval=0
phase=''
gate=''
check_repo=0
repo=''
FILE=''
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --run-record) mode=record; shift ;;
    --checksum) mode=checksum; shift ;;
    --canonical) mode=canonical; shift ;;
    --require-approval) require_approval=1; shift ;;
    --phase) need_value "$@"; phase="$2"; require_approval=1; shift 2 ;;
    --gate-file) need_value "$@"; gate="$2"; require_approval=1; shift 2 ;;
    --check-repo) check_repo=1; shift ;;
    --repo) need_value "$@"; repo="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) die "unknown option: $1 (see --help)" ;;
    *) [ -z "$FILE" ] || die "only one file may be given"; FILE="$1"; shift ;;
  esac
done
[ -n "$FILE" ] || die "a file argument is required (see --help)"
[ -z "$phase" ] || [[ "$phase" =~ ^[0-9]{2}$ ]] || die "--phase must be two digits, for example 15"
[ -z "$phase" ] || [ -z "$gate" ] || die "--phase and --gate-file are mutually exclusive"
if [ "$mode" != manifest ] && { [ "$require_approval" = 1 ] || [ "$check_repo" = 1 ]; }; then
  die "approval and repository options apply only to manifest mode"
fi

command -v jq > /dev/null 2>&1 || die "'jq' is not installed (jq 1.6 or later is required)"
for t in sha256sum cmp grep sed; do command -v "$t" > /dev/null 2>&1 || die "'$t' is not installed"; done
jqv="$(jq --version 2> /dev/null || true)"
[[ "$jqv" =~ ^jq-1\.([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge 6 ] || die "jq 1.6 or later is required, found '$jqv'"

[ -f "$FILE" ] && [ -r "$FILE" ] || die "not a readable file: $FILE"
size="$(wc -c < "$FILE" | tr -d ' ')"
[ "$size" -le "$MAX_BYTES" ] || die "file is larger than $MAX_BYTES bytes: $FILE"

if [ "$mode" = canonical ]; then
  jq -S . "$FILE" || die "not valid JSON: $FILE"
  exit 0
fi

# ------------------------------------------------------------------ stage 10: parse and canonical form
STAGE=PARSE
n="$(jq -s 'length' "$FILE" 2> /dev/null)" || fail 10 "$FILE: not valid JSON"
[ "$n" = 1 ] || fail 10 "$FILE: holds $n JSON documents, expected exactly 1"
jq -e 'type == "object"' "$FILE" > /dev/null || fail 10 "$FILE: top level is not a JSON object"
if ! jq -S . "$FILE" | cmp -s - "$FILE"; then
  fail 10 "$FILE: not in canonical form (sorted keys, 2-space indent, LF, final newline); print it with --canonical"
fi
bad_numbers="$(grep -nE '^ *("[^"\\]*": )?-?[0-9]' "$FILE" | grep -vE '^[0-9]+: *("[^"\\]*": )?(0|[1-9][0-9]*),?$' || true)"
[ -z "$bad_numbers" ] || fail 10 "$(printf '%s\n' "$bad_numbers" | sed 's/^\([0-9]*\):.*/line \1: number literal is not a plain non-negative integer (money is a "0.00" string)/')"

# ------------------------------------------------------------------ stage 11: schema version
STAGE=SCHEMA-VERSION
want="$MANIFEST_VERSION"; schema="$MANIFEST_SCHEMA"; rules='manifest-rules'; rules_def='sc_manifest_rules'; lit_mode=manifest
if [ "$mode" = record ]; then
  want="$RECORD_VERSION"; schema="$RECORD_SCHEMA"; rules='run-record-rules'; rules_def='sc_run_record_rules'; lit_mode=run-record
fi
got="$(jq -r 'if has("schemaVersion") then (.schemaVersion | tostring) else "<missing>" end' "$FILE")"
[ "$got" = "$want" ] || fail 11 "\$.schemaVersion: '$got' is not a known schema version (expected '$want')"

# ------------------------------------------------------------------ stage 14: forbidden literals
STAGE=FORBIDDEN-LITERALS
errs="$(jq -r -L "$LIB" --arg mode "$lit_mode" 'include "manifest-rules"; [sc_literal_errors($mode)] | unique[]' "$FILE")" ||
  die "internal error in the literal scan"
[ -z "$errs" ] || fail 14 "$errs"

# ------------------------------------------------------------------ stage 12: JSON Schema
STAGE=SCHEMA
errs="$(jq -r -L "$LIB" --slurpfile s "$schema" 'include "schema-subset"; $s[0] as $root | sc_errors($root; $root; [])' "$FILE")" ||
  die "internal error in the schema interpreter (schema file $schema)"
[ -z "$errs" ] || fail 12 "$errs"

# ------------------------------------------------------------------ stage 13: cross-field rules
STAGE=RULES
errs="$(jq -r -L "$LIB" "include \"$rules\"; $rules_def" "$FILE")" || die "internal error in the $rules rules"
if [ "$mode" = record ]; then
  rid="$(jq -r .runId "$FILE")"
  expect="$(printf '%s\n%s\n%s\n%s\n' "$RUN_ID_DOMAIN" "$(jq -r .manifest.sha256 "$FILE")" \
    "$(jq -r .code.headSha "$FILE")" "$(jq -r .startedAt "$FILE")" | sha256sum | cut -c1-12)"
  [ "${rid##*.}" = "$expect" ] || errs="${errs:+$errs
}\$.runId: hash segment ${rid##*.} is not the first 12 hex of sha256(run-ID preimage) = $expect"
fi
[ -z "$errs" ] || fail 13 "$errs"

if [ "$mode" = record ]; then
  printf 'OK run-record=%s runId=%s recordType=%s\n' "$FILE" "$rid" "$(jq -r .recordType "$FILE")"
  exit 0
fi

sha="$(jq -S -c 'del(.approval)' "$FILE" | sha256sum | cut -c1-64)"
if [ "$mode" = checksum ]; then
  printf '%s\n' "$sha"
  exit 0
fi
exp_id="$(jq -r .experimentId "$FILE")"
stages='10,11,14,12,13'

# ------------------------------------------------------------------ stages 20-23: approval
if [ "$require_approval" = 1 ]; then
  STAGE=APPROVAL
  errs="$(jq -r -L "$LIB" 'include "manifest-rules"; sc_approval_missing' "$FILE")" || die "internal error in the approval check"
  [ -z "$errs" ] || fail 20 "$errs"
  stages="$stages,20"

  STAGE=CHECKSUM
  recorded="$(jq -r .approval.manifestSha256 "$FILE")"
  [ "$recorded" = "$sha" ] || fail 21 "\$.approval.manifestSha256: $recorded is not the canonical sha256 $sha of this manifest"
  stages="$stages,21"

  if [ -n "$phase" ] || [ -n "$gate" ]; then
    STAGE=HUMAN-GATE
    if [ -n "$phase" ]; then
      [ -n "$repo" ] || repo="$(cd "$HERE/../.." && pwd)"
      gate="$repo/docs/agent-runs/phase-$phase/human-gate.md"
      ap="$(jq -r .approval.phase "$FILE")"
      [ "$ap" = "phase-$phase" ] || fail 22 "\$.approval.phase: $ap is not the current phase phase-$phase"
    else
      printf 'WARN %s --gate-file is for tests only; a run must use --phase\n' "$TAG" >&2
    fi
    [ -f "$gate" ] || fail 22 "human gate file not found: $gate"
    # Record-line grammar, shared with PLAN-APPROVED in scripts/lib/deploy-common.sh. A gate line is
    # a record only if the whole line is: optional blanks, one optional list marker ("- " or "* "),
    # the record either bare or wrapped in exactly one pair of backticks, optional trailing blanks,
    # and an optional CR. Anything else on the line (a quote, "REJECTED:", "not", prose) means the
    # line is not a record.
    # Revocation fails closed instead, and is shared with PLAN-REVOKED. Any line that contains the
    # token EXPERIMENT-REVOKED and also contains manifest_sha256=<this sha> revokes, whatever else is
    # on the line and in whichever order. Both are word-bounded: the token is not part of a longer
    # [A-Za-z0-9_-] word, "manifest_sha256" is not preceded by [A-Za-z0-9_], and the sha is followed
    # by a non-hex character or the end of the line.
    app_rec='EXPERIMENT-APPROVED experiment_id=([a-z][a-z0-9-]{2,63}) manifest_sha256=([0-9a-f]{64}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2}) cost_bound_usd=((0|[1-9][0-9]{0,5})\.[0-9]{2})'
    pre='^[[:blank:]]*([-*] )?'
    post='[[:blank:]]*'$'\r''?$'
    re="$pre(\`$app_rec\`|$app_rec)$post"
    rev_tok_re='(^|[^A-Za-z0-9_-])EXPERIMENT-REVOKED([^A-Za-z0-9_-]|$)'
    rev_sha_re="(^|[^A-Za-z0-9_])manifest_sha256=$sha([^0-9A-Fa-f]|\$)"
    revoked=0
    matches=()
    others=()
    while IFS= read -r line || [ -n "$line" ]; do
      if [[ "$line" =~ $rev_tok_re ]] && [[ "$line" =~ $rev_sha_re ]]; then revoked=1; fi
      if [[ "$line" =~ $re ]]; then
        # Groups 3-7 are the backticked alternative, 9-13 the bare one; exactly one set is filled.
        if [ -n "${BASH_REMATCH[3]}" ]; then o=3; else o=9; fi
        r_id="${BASH_REMATCH[o]}"
        r_sha="${BASH_REMATCH[o + 1]}"
        rec="$r_id $r_sha ${BASH_REMATCH[o + 2]} ${BASH_REMATCH[o + 3]} ${BASH_REMATCH[o + 4]}"
        if [ "$r_sha" = "$sha" ]; then matches+=("$rec"); elif [ "$r_id" = "$exp_id" ]; then others+=("$r_sha"); fi
      fi
    done < "$gate"
    # A revocation overrides any approval for the same checksum.
    [ "$revoked" = 0 ] || fail 22 "$gate: the human revoked manifest_sha256=$sha"
    if [ "${#matches[@]}" = 0 ]; then
      msg="$gate: no EXPERIMENT-APPROVED record for manifest_sha256=$sha"
      [ "${#others[@]}" = 0 ] || msg="$msg (the gate approves other checksums for $exp_id: ${others[*]}; the manifest changed after approval)"
      fail 22 "$msg"
    fi
    mapfile -t uniq < <(printf '%s\n' "${matches[@]}" | LC_ALL=C sort -u)
    [ "${#uniq[@]}" = 1 ] || fail 22 "$gate: ${#uniq[@]} different EXPERIMENT-APPROVED records for manifest_sha256=$sha (ambiguous)"
    read -r g_id _ g_approver g_date g_cost <<< "${uniq[0]}"
    errs=''
    [ "$g_id" = "$exp_id" ] || errs="$errs
gate experiment_id=$g_id is not \$.experimentId $exp_id"
    [ "$g_approver" = "$(jq -r .approval.approver "$FILE")" ] || errs="$errs
gate approver=$g_approver is not \$.approval.approver $(jq -r .approval.approver "$FILE")"
    [ "$g_date" = "$(jq -r .approval.approvedOn "$FILE")" ] || errs="$errs
gate approved_on=$g_date is not \$.approval.approvedOn $(jq -r .approval.approvedOn "$FILE")"
    [ -z "$errs" ] || fail 22 "$errs"
    stages="$stages,22"

    STAGE=APPROVED-BOUND
    m_cost="$(jq -r .limits.costBoundUsd "$FILE")"
    cents() { local w="${1%.*}" f="${1#*.}"; printf '%d' "$((10#$w * 100 + 10#$f))"; }
    [ "$(cents "$m_cost")" -le "$(cents "$g_cost")" ] ||
      fail 23 "\$.limits.costBoundUsd $m_cost exceeds the human-approved cost_bound_usd=$g_cost"
    stages="$stages,23"
  fi
fi

# ------------------------------------------------------------------ stages 30-32: repository state
if [ "$check_repo" = 1 ]; then
  command -v git > /dev/null 2>&1 || die "'git' is not installed"
  [ -n "$repo" ] || repo="$(cd "$HERE/../.." && pwd)"
  top="$(git -C "$repo" rev-parse --show-toplevel 2> /dev/null)" || die "not a git repository: $repo"
  STAGE=REPO-PATHS
  rel="${FILE#"$top"/}"
  rel="${rel#./}"
  errs=''
  [ "$rel" = "experiments/$exp_id/manifest.json" ] || errs="$errs
manifest must be given as experiments/$exp_id/manifest.json relative to the repository root, got $rel"
  if [ -z "$errs" ] && ! git -C "$top" ls-files --error-unmatch -- "$rel" > /dev/null 2>&1; then
    errs="$errs
$rel is not tracked by git (commit the manifest before running)"
  fi
  if [ -n "$phase" ]; then
    grel="docs/agent-runs/phase-$phase/human-gate.md"
    git -C "$top" ls-files --error-unmatch -- "$grel" > /dev/null 2>&1 || errs="$errs
$grel is not tracked by git (the human commits the approval)"
  fi
  while IFS= read -r p; do
    [ -n "$p" ] || continue
    git -C "$top" cat-file -e "HEAD:$p" 2> /dev/null || errs="$errs
referenced path $p does not exist at HEAD"
  done < <(jq -r -L "$LIB" 'include "manifest-rules"; sc_referenced_paths' "$FILE")
  # not-evaluated inventory: each pinned sha256 must be the sha256 of the file's blob at HEAD.
  while read -r pin_sha pin_path; do
    [ -n "$pin_path" ] || continue
    git -C "$top" cat-file -e "HEAD:$pin_path" 2> /dev/null || continue # already reported as missing
    got_sha="$(git -C "$top" cat-file blob "HEAD:$pin_path" | sha256sum | cut -c1-64)"
    [ "$got_sha" = "$pin_sha" ] || errs="$errs
inventory path $pin_path has sha256 $got_sha at HEAD, the manifest pins $pin_sha"
  done < <(jq -r -L "$LIB" 'include "manifest-rules"; sc_inventory_pins' "$FILE")
  [ -z "$errs" ] || fail 32 "$errs"

  STAGE=REPO-CLEAN
  dirty="$(git -C "$top" status --porcelain=v1 --untracked-files=all | head -n 20)"
  [ -z "$dirty" ] || fail 31 "working tree is dirty:
$dirty"

  STAGE=REPO-COMMIT
  head_sha="$(git -C "$top" rev-parse HEAD)"
  want_sha="$(jq -r .code.commitSha "$FILE")"
  if [ "$head_sha" != "$want_sha" ]; then
    git -C "$top" cat-file -e "$want_sha^{commit}" 2> /dev/null || fail 30 "\$.code.commitSha $want_sha is not a commit in this repository (HEAD is $head_sha)"
    git -C "$top" merge-base --is-ancestor "$want_sha" "$head_sha" ||
      fail 30 "\$.code.commitSha $want_sha is not an ancestor of HEAD $head_sha"
    # --no-renames: a file renamed from code into an allowed path must show as a deletion of the
    # code path, not only as the new allowed path.
    changed="$(git -C "$top" diff --no-renames --name-only "$want_sha" "$head_sha")" ||
      die "git diff $want_sha $head_sha failed"
    contract="$(printf '%s\n' "$changed" | grep -E "$CONTRACT_DRIFT_RE" | head -n 20 || true)"
    [ -z "$contract" ] || fail 30 "HEAD $head_sha changes the experiment contract experiments/_contract/** after \$.code.commitSha $want_sha; the approval binds the validator at that commit, so record a new code.commitSha and a new approval:
$contract"
    drift="$(printf '%s\n' "$changed" | grep -vE "$ALLOWED_DRIFT_RE" | grep -v '^$' | head -n 20 || true)"
    [ -z "$drift" ] || fail 30 "HEAD $head_sha differs from \$.code.commitSha $want_sha outside experiments/** (except experiments/_contract/**), docs/agent-runs/**, releases/**:
$drift"
  fi
  stages="$stages,32,31,30"
fi

printf 'OK manifest=%s experiment=%s kind=%s sha256=%s stages=%s\n' "$FILE" "$exp_id" "$(jq -r .kind "$FILE")" "$sha" "$stages"
