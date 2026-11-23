#!/usr/bin/env bash
# import-pipeline-evidence.sh - turn the evidence of ONE Experiment B Hadoop attempt into a write-once
# experiment run: experiments/exp-b-hadoop-burst/runs/<runId>/raw/.
#
# Owner: experiment-engineer (experiments/**). Work order WO-15-EB-5. AWS-FREE: reads local
# directories and git only. A copy of experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh
# (same design and code paths; A's tool is not edited), changed for B: one Hadoop arm, no Spark arm,
# the capacity/ record of the EMR capacity timeline (WO-15-EB-3), IP and DNS redaction, and the B
# success criteria of experiments/exp-b-hadoop-burst/manifest.json.
#
# USAGE
#   bash experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh --phase NN \
#     [--hadoop-attempt <dir>] [--metrics-dir <dir>] [--note <text>]...
#   <dir> is an attempt directory <EVIDENCE_ROOT>/<token>/attempt-<UTC>/ written by
#   run-bounded-pipeline.sh with CAPACITY_TIMELINE=1 (so it holds capacity/). --metrics-dir is the
#   metrics/ directory of an archive-evidence.sh --gather run (--metrics-namespace AWS/ElasticMapReduce,
#   --metrics-period 60, --metrics-cluster-id <cluster ID>). --note records a failure that left no
#   evidence (for example "hadoop run refused before EVIDENCE: <reason>"). At least one attempt or note.
#   Every attempt (failed, timed out, interrupted, spot-not-granted) is imported as its own run.
#   TEST ONLY: --repo <dir> --no-approval-check skips the gate check and records
#   approval.verified=false. It is refused unless <dir> is a full (not shallow) git repository
#   whose root commits do not include the ScholarChain root commit.
#
# MESSAGES never show a local path, a file name taken from the evidence, or a found value: a
#   refusal names the arm, a fixed file category (run-summary.txt, step-log, capacity-page, ...),
#   the file's ordinal among that arm's files in byte order, the line, and the finding kind.
#
# WHAT IT DOES
#   1 approval: experiments/_contract/validate-experiment-manifest.sh --phase NN --check-repo
#     (approved, checksum matches the gate line, commit rule, clean tree).
#   2 run ID: exp-b-hadoop-burst.<attempt stamp>.<h12>, h12 = first 12 hex of
#     sha256("scholarchain-experiment-pipeline-burst-import-v1\n<manifestSha>\n<hadoop stamp|none>\n").
#     Deterministic; an existing run directory is refused, so evidence is never imported twice.
#   3 copies the attempt byte for byte (cp -R; symbolic links refused) into a PRIVATE STAGING
#     directory (mktemp -d) as hadoop/ (capacity/ included), metrics/, manifest.json and
#     expected-inputs.tsv. Nothing is written under runs/ until step 6.
#   3L CAPACITY LAYOUT (fail closed, before anything is redacted): capacity/ may hold only the files
#     the runner writes (scripts/lib/pipeline-common.sh, "EMR capacity timeline"):
#       capacity-config.txt, managed-scaling-policy.submission.json, instance-groups.tsv, errors.txt,
#       list-instances.<steps-end|post-run>.page-NNN.json, list-instances.<steps-end|post-run>.pages.txt
#     An unknown file name, a subdirectory, a page sequence that is not exactly 001..N of its
#     pages.txt (or, without pages.txt, not contiguous from 001), more than 4 pages, or a malformed
#     pages.txt refuses (exit 2, a refusal record, no run directory). A missing pages.txt is NOT a
#     refusal: the runner writes it only for a complete list, so it marks an incomplete record (4).
#   3a REDACTION (lib/redactor.py, copied into staging; its sha256 is recorded). A's rules (account
#     ID, bucket names, local runs and evidence roots and other local paths, home user names, AWS
#     profile), unchanged, plus WO-15-EB-5: the PublicIpAddress, PrivateIpAddress, PublicDnsName and
#     PrivateDnsName of every list-instances page, every strict IPv4 dotted quad, every EC2 host name
#     (*.ec2.internal, *.compute.internal, *.compute[-n].amazonaws.com) and every ip-a-b-c-d /
#     ec2-a-b-c-d host label in any copied file (gzip members included) become <redacted:ip-N> and
#     <redacted:dns-N>, N by first appearance in sorted file order, the same value the same
#     placeholder. Ec2InstanceId, Id, InstanceGroupId, Market, InstanceType, Status and EbsVolumes
#     are kept. See the header of lib/redactor.py for the exact rules.
#     FAIL CLOSED: after redaction, and again over the whole staged raw/ just before sealing
#     (import-record.json and redaction-record.json included), every file content and name is
#     checked for A's leak forms and for any IPv4 address, EC2 host name, ip-/ec2- host label, or
#     discovered address; a list-instances page that is not JSON or that has an address field
#     other than the four refuses too. WO-15-EB-6: addresses are found right after any URL escape
#     %XX (double encoding included) or JSON escape (\t \n \r \b \f \uXXXX); a relaxed RFC 1918 scan
#     (10/8, 172.16/12, 192.168/16 touching anything but a digit), every address pattern on the text
#     and names URL-decoded once and twice, and every directory name (empty ones included) are
#     checked fail closed. Any hit refuses with exit 2 and no run directory, and leaves
#     a value-free refusal record under experiments/exp-b-hadoop-burst/refused/ (as in A).
#   4 checks (each recorded with its result; a failed check is a failure, never a refusal, so the
#     data is kept). Byte and digest checks read the ORIGINAL files in the evidence root:
#     run-config.conf equals HEAD:infra/runs/exp-b-hadoop.course.conf, its sha256 equals
#     configFileSha256, the manifest pin, and 1f852055...52f7; resolved values as in A; confSha256 and
#     configDigest equal 62a52f2a...12fd (exp-b-burst.xml), the manifest pin, and HEAD's file; the
#     original input-manifest.txt hashes to ca8a34e8...12be, the pinned a-hadoop-input-manifest and
#     inputDigest; the pinned inputs match; snapshot dblp-2026-11-05; 16 reducers per job J01..J09
#     (TOTAL_LAUNCHED_REDUCES - NUM_KILLED_REDUCES - NUM_FAILED_REDUCES = 16, absent = 0); J01
#     inputRecords 10000 and 5000; every J09 export table record count and the total equal A's pinned
#     hadoop-outputs table (its sha256 checked against the pin) and every EXPORTED_<TABLE> counter
#     equals the table count; the cluster is not one of A's and appears in no other B run; release
#     emr-7.0.0 and instances <= EMR_MAX_INSTANCES and limits.emrMaxCapacityUnits; step states,
#     timeouts, durations <= maxWallMinutes; costEstimateUsd <= limits.costEstimateUsd, COST_BOUND_USD
#     and limits.costBoundUsd and within 0.01 of the configured formula; the commit rule as in A.
#     CAPACITY (read from the redacted copy, structure kept): capacity/ present; capacity-config.txt
#     schema, settings and clusterId; the managed scaling policy 2,3,2,2; instance-groups.tsv header,
#     rows, and snapshot count; the instance bound (4); m5.xlarge everywhere, MASTER and CORE
#     ON_DEMAND, TASK SPOT; list-instances pages readable with instance counts equal to pages.txt;
#     address fields are placeholders; and capacity.record-complete: complete=1, no errors.txt line,
#     both lists with pages.txt, window not interrupted, run-summary capacityComplete=1 and
#     capacityWindowInterrupted=0, and not the runner's rc 2 (pipelineStepState=COMPLETED with an
#     incomplete record). The import record keeps capacity.complete and capacity.incompleteReasons.
#   5 import-record.json (noclobber), the final leak scan (3a), SHA256SUMS over every file.
#   6 only then: creates runs/<runId>/, copies the staged raw/ there, verifies SHA256SUMS, and
#     chmod -R a-w raw/.
#   Outcome: succeeded (the attempt present, every check passed), partial (evidence present but a
#   check failed), failed (no step completed).
# NEVER: contact AWS, edit or delete an existing raw file, overwrite a run directory, drop a failed
#   attempt, read credentials, print a redacted value, or write an unredacted copy into the
#   repository. Scale-out and scale-in are derived from the recorded rows by tools/derive.py, never
#   from configuration.
# EXIT: 0 imported (whatever the outcome; read import-record.json), 2 refused, 1 the copy into runs/
#   did not verify against SHA256SUMS, 3 stopped by an unexpected error after the evidence was read
#   (a refusal record names the stage), 4 stopped after the evidence was read and NO refusal record
#   could be written (the operator records the attempt with --note).
# Needs bash 4+, jq, git, sha256sum, python3 3.8+ (standard library; runs lib/redactor.py).
set -euo pipefail

readonly EXP_ID='exp-b-hadoop-burst'
readonly RECORD_SCHEMA='scholarchain-experiment-pipeline-burst-import-v1'
readonly REFUSAL_SCHEMA='scholarchain-experiment-pipeline-refusal-v1'
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script_path="$here/$(basename "${BASH_SOURCE[0]}")"
redactor_src="$here/lib/redactor.py"
repo="$(cd "$here/../../.." && pwd)"

# B pins (manifest success criteria; test-tools.sh checks that the manifest names the same values).
readonly B_CONFIG_SHA='1f852055388baf38e831cd0261632ccae198adaf0bbb41ee8642b7f19ec152f7'
readonly B_CONF_XML_SHA='62a52f2ae2d38167940489b2570810c1ee2d49838f10d50be02e73769b9912fd'
readonly B_INPUT_DIGEST='ca8a34e80907b72da189816c0ac9a2043687286154800084ec904435fdfd12be'
readonly B_CONF_XML_REL='modules/hadoop/conf/exp-b-burst.xml'
readonly B_REDUCERS=16
readonly B_RELEASE='emr-7.0.0'
readonly B_POLICY='2,3,2,2' # MinimumCapacityUnits, MaximumCapacityUnits, MaximumOnDemandCapacityUnits, MaximumCoreCapacityUnits
readonly A_HADOOP_CLUSTER='j-0691913U7LESAC3WADU'
readonly A_EXP_ID='exp-a-pipeline-baseline'

evidence_read=0 died=0 refusal_written=0 stage=none reason_kind='' err_line=''
readonly UNRECORDED_EXIT=4
readonly UNRECORDED_MSG='UNRECORDED: the import stopped after the evidence was read and no refusal record could be written under experiments/exp-b-hadoop-burst/refused/ (exit 4). Record this attempt now: run a note-only import (--phase NN --note "hadoop import stopped after the evidence was read; no refusal record could be written"), or add that note to the phase evidence, then fix the cause.'
die() { died=1; printf 'REFUSED: %s\n' "$*" >&2; exit 2; }

phase='' hadoop='' metrics='' no_approval=0
notes=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    --phase) phase="${2:-}"; shift 2 ;;
    --hadoop-attempt) hadoop="${2:-}"; shift 2 ;;
    --metrics-dir) metrics="${2:-}"; shift 2 ;;
    --note) notes+=("${2:-}"); shift 2 ;;
    --repo) repo="$(cd "${2:-.}" 2> /dev/null && pwd)" || die "--repo is not a directory (path not shown)"; shift 2 ;;
    --no-approval-check) no_approval=1; shift ;;
    -h | --help) sed -n '2,/^set -euo pipefail$/p' "$script_path" | sed '$d' | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) if [[ "$1" =~ ^--[a-z][a-z-]{0,39}$ ]]; then die "unknown option: $1"; fi
       die "unknown argument (value not shown)" ;;
  esac
done
for t in jq git sha256sum date find sort cmp python3 awk; do command -v "$t" > /dev/null 2>&1 || die "'$t' is not installed"; done
[ "${BASH_VERSINFO[0]}" -ge 4 ] || die "bash 4 or later is required"
python3 -I -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' > /dev/null 2>&1 ||
  die "python3 3.8 or later is required (the redactor)"
[ -f "$redactor_src" ] || die "lib/redactor.py is missing next to this script"
[[ "$phase" =~ ^[0-9]{2}$ ]] || die "--phase NN is required (two digits)"
[ -n "$hadoop" ] || [ "${#notes[@]}" -gt 0 ] || die "give --hadoop-attempt or --note"
readonly PROJECT_ROOT_COMMIT='74a795febcb9a1515ee31e56e787c64d37416c7a'
if [ "$no_approval" = 1 ]; then
  shallow="$(git -C "$repo" rev-parse --is-shallow-repository 2> /dev/null || true)"
  [ "$shallow" = false ] ||
    die "--no-approval-check is refused in a shallow or unreadable repository (its root commit cannot be verified)"
  roots="$(git -C "$repo" rev-list --max-parents=0 HEAD 2> /dev/null || true)"
  if [ -z "$roots" ] || grep -qx "$PROJECT_ROOT_COMMIT" <<< "$roots"; then
    die "--no-approval-check is for tests only and needs --repo pointing at a throwaway repository"
  fi
fi

M_REL="experiments/$EXP_ID/manifest.json"
M="$repo/$M_REL"
VALIDATOR="$repo/experiments/_contract/validate-experiment-manifest.sh"
[ -f "$M" ] || die "no manifest at $M_REL"
attempt_ok() { # <dir> <label>; messages never show the path
  [ -d "$1" ] || die "$2 attempt directory not found (path not shown)"
  [ -z "$(find "$1" -type l -print -quit 2> /dev/null)" ] || die "$2 attempt contains a symbolic link (path not shown); refused"
  case "$(cd "$1" 2> /dev/null && pwd)/" in "$repo"/experiments/*) die "$2 attempt is inside experiments/; give the original evidence directory" ;; esac
}
[ -z "$hadoop" ] || { attempt_ok "$hadoop" hadoop; hadoop="$(cd "$hadoop" && pwd)"; }
[ -z "$metrics" ] || { attempt_ok "$metrics" metrics; metrics="$(cd "$metrics" && pwd)"; }

# ------------------------------------------------------------------ 1 approval
gate_rel="docs/agent-runs/phase-$phase/human-gate.md"
if [ "$no_approval" = 0 ]; then
  out="$(cd "$repo" && bash "$VALIDATOR" --phase "$phase" --check-repo "$M_REL" 2>&1)" || {
    printf '%s\n' "${out//"$repo"/<repo>}" | sed 's/^/    /' >&2
    die "the validator refused the manifest (see above); no run directory was created"
  }
  approval_verified=true
else
  approval_verified=false
fi
manifest_sha="$(cd "$repo" && bash "$VALIDATOR" --checksum "$M_REL")"
head_sha="$(git -C "$repo" rev-parse HEAD)"
gate_blob="$(git -C "$repo" rev-parse "HEAD:$gate_rel" 2>/dev/null || echo none)"

# ------------------------------------------------------------------ 2 run ID
stamp_of() { # <dir> <label>
  local b; b="$(basename "$1")"
  [[ "$b" =~ ^attempt-([0-9]{8}T[0-9]{6}Z)$ ]] || die "the $2 attempt directory name is not attempt-<YYYYMMDDTHHMMSSZ> (name not shown)"
  printf '%s' "${BASH_REMATCH[1]}"
}
h_stamp=none
[ -z "$hadoop" ] || h_stamp="$(stamp_of "$hadoop" hadoop)"
first="$h_stamp"; [ "$first" != none ] || first="$(date -u +%Y%m%dT%H%M%SZ)"
h12="$(printf '%s\n%s\n%s\n' "$RECORD_SCHEMA" "$manifest_sha" "$h_stamp" | sha256sum | cut -c1-12)"
run_id="$EXP_ID.$first.$h12"
run_dir="$repo/experiments/$EXP_ID/runs/$run_id"
[ ! -e "$run_dir" ] || die "run directory already exists: experiments/$EXP_ID/runs/$run_id (evidence already imported)"

# ------------------------------------------------------------------ 3 copy into private staging
work="$(mktemp -d)"
redactor_sha=none
write_minimal_refusal() {
  local TZ=UTC0 dir="$repo/experiments/$EXP_ID/refused" stamp at f n=0 rid hs ms hd st rk line
  printf -v stamp '%(%Y%m%dT%H%M%SZ)T' -1 2> /dev/null || return 1
  printf -v at '%(%Y-%m-%dT%H:%M:%SZ)T' -1 2> /dev/null || return 1
  [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || return 1
  rid="$EXP_ID.unknown"; [[ "$run_id" =~ ^exp-b-hadoop-burst\.[0-9]{8}T[0-9]{6}Z\.[0-9a-f]{12}$ ]] && rid="$run_id"
  hs=invalid; [[ "$h_stamp" =~ ^([0-9]{8}T[0-9]{6}Z|none)$ ]] && hs="$h_stamp"
  ms=invalid; [[ "$manifest_sha" =~ ^[0-9a-f]{64}$ ]] && ms="$manifest_sha"
  hd=invalid; [[ "$head_sha" =~ ^[0-9a-f]{40,64}$ ]] && hd="$head_sha"
  st=invalid; [[ "$stage" =~ ^(copy|layout|redact|checks|record|scan|seal|write-run)$ ]] && st="$stage"
  rk=invalid
  [[ "$reason_kind" =~ ^(redaction-fail-closed|redaction-error|capacity-layout-refused|refused-after-evidence-read|aborted-after-evidence-read|raw-copy-unverified)$ ]] && rk="$reason_kind"
  line=null; [[ "$err_line" =~ ^[0-9]{1,6}$ ]] && line="$err_line"
  [[ "$1" =~ ^[0-9]{1,3}$ ]] || return 1
  [ -d "$dir" ] || mkdir -p -- "$dir" 2> /dev/null || return 1
  f="$dir/$rid.refused-$stamp.json"
  while [ -e "$f" ]; do n=$((n + 1)); f="$dir/$rid.refused-$stamp-$n.json"; done
  if ! (set -o noclobber; {
    printf '{\n  "approvalVerified": %s,\n  "attempts": {\n    "hadoop": "%s"\n  },\n' \
      "$([ "$approval_verified" = true ] && echo true || echo false)" "$hs"
    printf '  "experimentId": "%s",\n  "exitCode": %s,\n  "headShaAtImport": "%s",\n' "$EXP_ID" "$1" "$hd"
    printf '  "manifest": {\n    "path": "%s",\n    "sha256": "%s"\n  },\n' "$M_REL" "$ms"
    printf '  "metricsDirGiven": %s,\n  "note": "%s",\n  "notesGiven": %s,\n  "phase": "phase-%s",\n' \
      "$([ -n "$metrics" ] && echo true || echo false)" \
      "No run directory was created unless stage is write-run. This minimal record holds no value, path, evidence file name, or finding detail; it was written because the import stopped after the evidence was read and no full refusal record was written. Fix the cause, import the attempt again, and commit this file with the phase evidence." \
      "${#notes[@]}" "$phase"
    printf '  "reasonKind": "%s",\n  "recordForm": "minimal",\n  "refusedAt": "%s",\n  "runIdCandidate": "%s",\n' "$rk" "$at" "$rid"
    printf '  "schemaVersion": "%s",\n  "scriptLine": %s,\n  "stage": "%s"\n}\n' "$REFUSAL_SCHEMA" "$line" "$st"
  } > "$f") 2> /dev/null; then
    return 1
  fi
  chmod a-w -- "$f" 2> /dev/null || true
  printf 'refusal record (minimal): experiments/%s/refused/%s\n' "$EXP_ID" "${f##*/}" >&2
}
on_exit() {
  local rc=$?
  set +e
  trap - EXIT
  if [ "$evidence_read" = 1 ] && [ "$rc" != 0 ]; then
    if [ "$died" = 1 ]; then
      [ -n "$reason_kind" ] || reason_kind=refused-after-evidence-read
    elif [ "$reason_kind" != raw-copy-unverified ]; then
      reason_kind=aborted-after-evidence-read; rc=3
    fi
    if [ "$refusal_written" != 1 ]; then
      if write_minimal_refusal "$rc"; then refusal_written=1; else printf '%s\n' "$UNRECORDED_MSG" >&2; rc=$UNRECORDED_EXIT; fi
    fi
  fi
  rm -rf -- "$work"
  exit "$rc"
}
trap on_exit EXIT
trap 'err_line=$LINENO' ERR
evidence_read=1 stage=copy
RAW="$work/raw"
mkdir -- "$RAW"
cp -- "$redactor_src" "$work/redactor.py"
redactor_sha="$(sha256sum "$work/redactor.py" | cut -c1-64)"
redactor_args=(--raw "$RAW" --run-id "$run_id" --findings "$work/findings.jsonl")
[ -z "$hadoop" ] || redactor_args+=(--arm hadoop "$hadoop")
[ -z "$metrics" ] || redactor_args+=(--arm metrics "$metrics")
for v in "$M" "$repo"/experiments/_contract/schema/*.json "$script_path" "$redactor_src"; do [ ! -f "$v" ] || redactor_args+=(--vocab "$v"); done
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
write_refusal() { # <stage> <redactor exit code> [reason kind]
  local dir="$repo/experiments/$EXP_ID/refused" stamp at selfsha f n=0 reason="${3:-redaction-fail-closed}"
  [ -n "${3:-}" ] || [ "$2" = 3 ] || reason=redaction-error
  stamp="$(date -u +%Y%m%dT%H%M%SZ)" && [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || return 1
  at="$(now)" && [[ "$at" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || return 1
  selfsha="$(sha256sum "$script_path" | cut -c1-64)" && [[ "$selfsha" =~ ^[0-9a-f]{64}$ ]] || return 1
  [ -f "$work/findings.jsonl" ] || : >| "$work/findings.jsonl" || return 1
  rm -f -- "$work/refusal.json"
  jq -S -n --arg schema "$REFUSAL_SCHEMA" --arg eid "$EXP_ID" --arg rid "$run_id" \
    --arg at "$at" --arg reason "$reason" --arg stage "$1" --argjson rc "$2" \
    --arg hstamp "$h_stamp" --argjson metrics "$([ -n "$metrics" ] && echo true || echo false)" \
    --argjson nnotes "${#notes[@]}" --arg mpath "$M_REL" --arg msha "$manifest_sha" --arg head "$head_sha" \
    --argjson verified "$approval_verified" --arg phase "phase-$phase" \
    --arg selfsha "$selfsha" --arg redsha "$redactor_sha" --slurpfile f "$work/findings.jsonl" '
      def tok($re): if type == "string" and test($re) then . else "invalid" end;
      def int: if type == "number" then floor else null end;
      ($f | map(select(type == "object") | {
          kind: (.kind | tok("^[a-z0-9-]{1,48}$")),
          arm: (if .arm == null then null else (.arm | tok("^(hadoop|metrics|record)$")) end),
          category: (if .category == null then null else (.category | tok("^[A-Za-z0-9 ._-]{1,48}$")) end),
          fileOrdinal: (.fileOrdinal | int), line: (.line | int), gzip: (.gzip == true),
          where: (.where | tok("^(content|file-name)$"))})) as $all |
      {schemaVersion: $schema, recordForm: "full", experimentId: $eid, runIdCandidate: $rid, refusedAt: $at, reasonKind: $reason,
       stage: $stage, redactorExitCode: $rc, attempts: {hadoop: $hstamp},
       metricsDirGiven: $metrics, notesGiven: $nnotes, phase: $phase,
       manifest: {path: $mpath, sha256: $msha}, headShaAtImport: $head, approvalVerified: $verified,
       importScriptSha256: $selfsha, redactorSha256: $redsha, findingsTotal: ($all | length), findings: ($all | .[:200]),
       note: "No run directory was created. Values, local paths, and evidence file names are never recorded; categories and file ordinals (byte order within the arm) locate each finding. The evidence stays in the evidence root; import the attempt again once the cause is fixed. Commit this file with the phase evidence."}' > "$work/refusal.json" 2> /dev/null || return 1
  jq -e '.schemaVersion and .findings' "$work/refusal.json" > /dev/null 2>&1 || return 1
  { [ -d "$dir" ] || mkdir -p -- "$dir"; } 2> /dev/null || return 1
  f="$dir/$run_id.refused-$stamp.json"
  while [ -e "$f" ]; do n=$((n + 1)); f="$dir/$run_id.refused-$stamp-$n.json"; done
  (set -o noclobber; cat -- "$work/refusal.json" > "$f") 2> /dev/null || return 1
  cmp -s -- "$work/refusal.json" "$f" || return 1
  chmod a-w -- "$f" 2> /dev/null || true
  printf 'refusal record: experiments/%s/refused/%s\n' "$EXP_ID" "${f##*/}" >&2
}
run_redactor() { # <mode> [args]; refuses (exit 2) on a leak, a refused layout, or an internal error
  local err rc=0 mode="$1" st="$1"
  [ "$mode" != layout ] || st=layout
  stage="$st"
  : >| "$work/findings.jsonl"
  if [ "$mode" = layout ]; then
    err="$(python3 -I "$work/redactor.py" layout --findings "$work/findings.jsonl" "${@:2}" 2>&1 > /dev/null)" || rc=$?
  else
    err="$(python3 -I "$work/redactor.py" "$mode" "${redactor_args[@]}" "${@:2}" 2>&1 > /dev/null)" || rc=$?
  fi
  [ "$rc" = 0 ] && return 0
  if [ "$mode" = layout ] && [ "$rc" = 3 ]; then reason_kind=capacity-layout-refused
  else reason_kind=redaction-fail-closed; [ "$rc" = 3 ] || reason_kind=redaction-error; fi
  printf '%s\n' "$err" | sed 's/^/    /' >&2 || true
  if write_refusal "$st" "$rc" "$([ "$reason_kind" = capacity-layout-refused ] && echo capacity-layout-refused)"; then refusal_written=1
  else printf 'WARNING: the full refusal record could not be written; writing the minimal record\n' >&2; fi
  if [ "$mode" = layout ]; then
    die "the capacity record layout was refused (exit $rc; see above; file names are never shown); no run directory was created. The evidence stays in the evidence root."
  fi
  die "redaction $mode failed closed (exit $rc; see above; values, paths, and evidence file names are never shown); no run directory was created. The evidence stays in the evidence root; extend the redaction rule and import again."
}
: > "$work/checks.jsonl"
: > "$work/failures.jsonl"
failure() { jq -nc --arg at "$(now)" --arg s "$1" --arg m "${2:0:2000}" '{at: $at, step: $s, message: $m}' >> "$work/failures.jsonl"; }
check() { # <name> <passed true|false> <detail>
  jq -nc --arg n "$1" --argjson p "$2" --arg d "${3:0:2000}" '{name: $n, passed: $p, detail: $d}' >> "$work/checks.jsonl"
  [ "$2" = true ] || failure "CHECK" "$1: $3"
}
for n in "${notes[@]}"; do failure "NOTE" "$n"; done
# 3L: the capacity layout of the ORIGINAL attempt, before anything is copied or redacted.
if [ -n "$hadoop" ] && [ -d "$hadoop/capacity" ]; then run_redactor layout --capacity "$hadoop/capacity"; fi
stage=copy
[ -n "$hadoop" ] && cp -R -- "$hadoop" "$RAW/hadoop" 2> /dev/null || failure "COPY" "no Hadoop attempt was imported"
: > "$work/limitations.jsonl"
[ -n "$metrics" ] && cp -R -- "$metrics" "$RAW/metrics" 2> /dev/null ||
  jq -nc '"no CloudWatch metrics export was imported (archive-evidence.sh --gather --metrics-namespace AWS/ElasticMapReduce --metrics-period 60 --metrics-cluster-id <cluster ID>, then --metrics-dir); emrContainerPending and emrClusterMetrics are absent for this run"' >> "$work/limitations.jsonl"
if [ -n "$metrics" ] && [ -z "$(find "$metrics" -type f -name 'AWS_ElasticMapReduce.JobFlowId-j-*.data-*.json' -print -quit 2> /dev/null)" ]; then
  jq -nc '"the metrics export holds no AWS/ElasticMapReduce JobFlowId data file; it was not gathered with --metrics-cluster-id, or CloudWatch listed no metric for the cluster"' >> "$work/limitations.jsonl"
fi
cp -- "$M" "$RAW/manifest.json"
cp -- "$repo/experiments/$EXP_ID/expected-inputs.tsv" "$RAW/expected-inputs.tsv"

# ------------------------------------------------------------------ 3a redaction (fail closed)
run_redactor redact --record "$RAW/redaction-record.json"
check "redaction" true "$(jq -r '"\(.files | length) staged files redacted, \(.filesScanned) scanned; placeholder families: \(.placeholderFamilies | join(", ") | if . == "" then "none" else . end); \(.valuesFound.ipAddresses) IP addresses and \(.valuesFound.dnsNames) DNS names; record raw/redaction-record.json"' "$RAW/redaction-record.json")"

# ------------------------------------------------------------------ 4 checks
stage=checks
kv() { [ -f "$1" ] || return 0; sed -n "s/^$2=//p" "$1" | head -n 1; }
lim() { jq -r --arg k "$1" '.limits[$k]' "$M"; }
pin_of() { jq -r --arg s "$1" '[.dataset.inputs[] | select(.source == $s) | .sha256 // empty] | .[0] // ""' "$M"; }
pin_named() { jq -r --arg n "$1" '[.dataset.inputs[] | select(.name == $n) | .sha256 // empty] | .[0] // ""' "$M"; }
src_named() { jq -r --arg n "$1" '[.dataset.inputs[] | select(.name == $n) | .source // empty] | .[0] // "" | sub("^repo:"; "")' "$M"; }
le() { awk -v a="$1" -v b="$2" 'BEGIN { exit !(a + 0 <= b + 0) }'; }
max_wall="$(jq -r .workload.maxWallMinutes "$M")"
cfg_rel="$(jq -r '.workload.runConfigPaths[0] // ""' "$M")"
cluster_ids=() cost_sum=0 step_rows='[]' capacity_facts='null'
arm=hadoop d="$RAW/hadoop" o="$hadoop"
if [ -d "$d" ]; then
  s="$d/run-summary.txt"
  if [ ! -f "$s" ]; then
    check "hadoop.summary-present" false "run-summary.txt missing (the attempt ended before SUMMARY)"
  else
    check "hadoop.summary-present" true "run-summary.txt present"
    [ "$(kv "$s" schema)" = scholarchain-emr-smoke-run-v1 ] && check "hadoop.summary-schema" true "scholarchain-emr-smoke-run-v1" ||
      check "hadoop.summary-schema" false "schema is '$(kv "$s" schema)', expected scholarchain-emr-smoke-run-v1"
  fi
  # run configuration: committed bytes and recorded checksum (of the original file in the evidence root)
  if [ -n "$cfg_rel" ] && [ -f "$o/run-config.conf" ] && git -C "$repo" show "HEAD:$cfg_rel" > "$work/hadoop.conf" 2>/dev/null; then
    cmp -s "$work/hadoop.conf" "$o/run-config.conf" && check "hadoop.config-committed" true "run-config.conf equals HEAD:$cfg_rel" ||
      check "hadoop.config-committed" false "run-config.conf differs from HEAD:$cfg_rel"
  else
    check "hadoop.config-committed" false "run-config.conf or HEAD:$cfg_rel missing"
  fi
  got=''; [ ! -f "$o/run-config.conf" ] || got="$(sha256sum "$o/run-config.conf" | cut -c1-64)"
  [ -n "$got" ] && [ "$got" = "$(kv "$s" configFileSha256)" ] && check "hadoop.config-sha256" true "$got" ||
    check "hadoop.config-sha256" false "sha256 of run-config.conf '$got' vs configFileSha256 '$(kv "$s" configFileSha256)'"
  pin="$(pin_of "repo:$cfg_rel")"
  [ -n "$got" ] && [ "$got" = "$pin" ] && [ "$pin" = "$B_CONFIG_SHA" ] && check "hadoop.config-pinned" true "sha256 equals the manifest pin for $cfg_rel and $B_CONFIG_SHA" ||
    check "hadoop.config-pinned" false "sha256 of run-config.conf '$got' vs manifest pin '$pin' for $cfg_rel vs $B_CONFIG_SHA"
  # resolved values: the ORIGINAL run-config.resolved.txt (raw/ holds the redacted copy)
  rsum="$(kv "$s" resolvedConfigSha256)"
  if [ -f "$o/run-config.resolved.txt" ] && [ -f "$o/run-config.env.txt" ]; then
    rgot="$(sha256sum "$o/run-config.resolved.txt" | cut -c1-64)"; renv="$(kv "$o/run-config.env.txt" resolvedSha256)"
    [ "$rgot" = "$rsum" ] && [ "$rgot" = "$renv" ] && check "hadoop.resolved-sha256" true "$rgot (original run-config.resolved.txt in the evidence root; raw/ holds the redacted copy)" ||
      check "hadoop.resolved-sha256" false "sha256 of the original run-config.resolved.txt '$rgot' vs resolvedConfigSha256 '$rsum' vs run-config.env.txt resolvedSha256 '$renv'"
    rcl="$(kv "$d/run-config.resolved.txt" EMR_CLUSTER_ID)"
    [ -n "$rcl" ] && [ "$rcl" = "$(kv "$s" clusterId)" ] && check "hadoop.resolved-cluster" true "EMR_CLUSTER_ID=$rcl equals clusterId" ||
      check "hadoop.resolved-cluster" false "run-config.resolved.txt EMR_CLUSTER_ID '$rcl' vs clusterId '$(kv "$s" clusterId)' (the cluster must be passed with --cluster-id)"
  else
    check "hadoop.resolved-sha256" false "run-config.resolved.txt or run-config.env.txt missing"
  fi
  # B: the Hadoop conf XML (exp-b-burst.xml, 16 partitions)
  xpin="$(pin_of "repo:$B_CONF_XML_REL")" xhead=''
  xhead="$(git -C "$repo" show "HEAD:$B_CONF_XML_REL" 2> /dev/null | sha256sum | cut -c1-64)" || xhead=''
  csum="$(kv "$s" confSha256)" cdig="$(kv "$s" configDigest)"; cdig="${cdig#sha256:}"
  [ "$csum" = "$B_CONF_XML_SHA" ] && [ "$cdig" = "$B_CONF_XML_SHA" ] && [ "$xpin" = "$B_CONF_XML_SHA" ] && [ "$xhead" = "$B_CONF_XML_SHA" ] &&
    check "hadoop.conf-xml" true "confSha256 and configDigest equal $B_CONF_XML_SHA (HEAD:$B_CONF_XML_REL, the manifest pin)" ||
    check "hadoop.conf-xml" false "confSha256 '$csum', configDigest '$cdig', manifest pin '$xpin', HEAD:$B_CONF_XML_REL '$xhead', expected $B_CONF_XML_SHA"
  # B: the same inputs as A (ORIGINAL input-manifest.txt)
  igot=''; [ ! -f "$o/input-manifest.txt" ] || igot="$(sha256sum "$o/input-manifest.txt" | cut -c1-64)"
  idig="$(kv "$s" inputDigest)"; idig="${idig#sha256:}"; ipin="$(pin_named a-hadoop-input-manifest)"
  [ -n "$igot" ] && [ "$igot" = "$B_INPUT_DIGEST" ] && [ "$idig" = "$igot" ] && [ "$ipin" = "$igot" ] &&
    check "hadoop.input-digest" true "input-manifest.txt sha256 $igot equals inputDigest and A's pinned input manifest" ||
    check "hadoop.input-digest" false "input-manifest.txt sha256 '$igot', inputDigest '$idig', pinned a-hadoop-input-manifest '$ipin', expected $B_INPUT_DIGEST"
  snap_want="$(jq -r .dataset.snapshot "$M")"
  [ "$(kv "$s" snapshot)" = "$snap_want" ] && check "hadoop.snapshot" true "snapshot=$snap_want" ||
    check "hadoop.snapshot" false "snapshot '$(kv "$s" snapshot)', expected $snap_want"
  # state, timeout, interruption
  st="$(kv "$s" pipelineStepState)"
  [ "$st" = COMPLETED ] && check "hadoop.step-state" true "$st" || check "hadoop.step-state" false "pipelineStepState=$st"
  [ "$(kv "$s" timedOut)" = 0 ] && check "hadoop.not-timed-out" true "timedOut=0" || check "hadoop.not-timed-out" false "timedOut=$(kv "$s" timedOut)"
  [ "$(kv "$s" interrupted)" = 0 ] && check "hadoop.not-interrupted" true "interrupted=0" || check "hadoop.not-interrupted" false "interrupted=$(kv "$s" interrupted)"
  # capacity bound and cluster profile (ORIGINAL run-config.conf, byte-checked above)
  inst="$(kv "$s" instances)"
  [[ "$inst" =~ ^[0-9]+$ ]] && [ "$inst" -le "$(lim emrMaxCapacityUnits)" ] && check "hadoop.capacity" true "instances=$inst <= emrMaxCapacityUnits $(lim emrMaxCapacityUnits)" ||
    check "hadoop.capacity" false "instances='$inst' vs emrMaxCapacityUnits=$(lim emrMaxCapacityUnits)"
  p_rel="$(kv "$o/run-config.conf" EMR_RELEASE_LABEL)"; p_types="$(kv "$o/run-config.conf" EMR_ALLOWED_INSTANCE_TYPES)"
  p_max="$(kv "$o/run-config.conf" EMR_MAX_INSTANCES)"; c_rel="$(kv "$s" release)"; c_id="$(kv "$s" clusterId)"
  if [ "$p_rel" = "$B_RELEASE" ] && [ -n "$p_types" ] && [[ "$p_max" =~ ^[0-9]+$ ]] && [ "$c_rel" = "$p_rel" ] &&
     [[ "$inst" =~ ^[0-9]+$ ]] && [ "$inst" -le "$p_max" ]; then
    check "hadoop.cluster-profile" true "cluster $c_id: release $c_rel, instances $inst <= EMR_MAX_INSTANCES $p_max, allowed types $p_types"
  else
    check "hadoop.cluster-profile" false "cluster '$c_id': release '$c_rel' vs EMR_RELEASE_LABEL '$p_rel' (expected $B_RELEASE), instances '$inst' vs EMR_MAX_INSTANCES '$p_max', EMR_ALLOWED_INSTANCE_TYPES '$p_types'"
  fi
  # one cluster per run: not one of A's clusters, and in no other B run
  a_clusters="$( { printf '%s\n' "$A_HADOOP_CLUSTER"; for f in "$repo/experiments/$A_EXP_ID/runs"/*/raw/import-record.json; do [ -f "$f" ] && jq -r '.clusterIds[]? // empty' "$f" 2> /dev/null; done; } | grep -E '^j-[A-Za-z0-9]{1,64}$' | LC_ALL=C sort -u || true)"
  b_other="$( { for f in "$repo/experiments/$EXP_ID/runs"/*/raw/import-record.json; do [ -f "$f" ] && jq -r '.clusterIds[]? // empty' "$f" 2> /dev/null; done; } | grep -E '^j-[A-Za-z0-9]{1,64}$' | LC_ALL=C sort -u || true)"
  if ! [[ "$c_id" =~ ^j-[A-Za-z0-9]{1,64}$ ]]; then
    check "hadoop.cluster-not-a" false "clusterId '$c_id' is not an EMR cluster ID"
  elif grep -qxF -- "$c_id" <<< "$a_clusters"; then
    check "hadoop.cluster-not-a" false "cluster $c_id is one of Experiment A's clusters"
  else
    check "hadoop.cluster-not-a" true "cluster $c_id is none of Experiment A's clusters ($(paste -sd' ' <<< "$a_clusters"))"
  fi
  if [[ "$c_id" =~ ^j-[A-Za-z0-9]{1,64}$ ]] && grep -qxF -- "$c_id" <<< "$b_other"; then
    check "hadoop.cluster-one-run" false "cluster $c_id already appears in another imported B run (one cluster per run)"
  else
    check "hadoop.cluster-one-run" true "cluster '$c_id' appears in no other imported B run"
  fi
  cluster_ids+=("$c_id")
  # cost: the runner's estimate, the configured formula, and every bound
  c="$(kv "$s" costEstimateUsd)" hr="$(kv "$o/run-config.conf" EMR_CLUSTER_HOURLY_USD_ESTIMATE)" cb="$(kv "$o/run-config.conf" COST_BOUND_USD)"
  mw="$(kv "$o/run-config.conf" MAX_WALL_MINUTES)" idl="$(kv "$o/run-config.conf" EMR_EXPECTED_IDLE_TIMEOUT_SECONDS)"
  if [[ "$c" =~ ^[0-9]+(\.[0-9]+)?$ ]]; then
    cost_sum="$c"
    want_c="$(awk -v h="${hr:-0}" -v w="${mw:-0}" -v i="${idl:-0}" 'BEGIN { printf "%.4f", h * (w + i / 60) / 60 }')"
    if le "$c" "$(lim costEstimateUsd)" && [ -n "$cb" ] && le "$c" "$cb" && le "$c" "$(lim costBoundUsd)" &&
       awk -v a="$c" -v b="$want_c" 'BEGIN { d = a - b; if (d < 0) d = -d; exit !(d <= 0.01) }'; then
      check "hadoop.cost-estimate" true "costEstimateUsd $c (formula $hr x ($mw + $idl / 60) / 60 = $want_c) <= limits.costEstimateUsd $(lim costEstimateUsd), COST_BOUND_USD $cb, limits.costBoundUsd $(lim costBoundUsd)"
    else
      check "hadoop.cost-estimate" false "costEstimateUsd $c vs formula $want_c, limits.costEstimateUsd $(lim costEstimateUsd), COST_BOUND_USD '$cb', limits.costBoundUsd $(lim costBoundUsd)"
    fi
  else
    failure "COST" "hadoop costEstimateUsd unreadable: '$c'"
  fi
  # code: the commit rule against code.commitSha (A's rule, gitSha untrusted)
  run_git="$(kv "$s" gitSha)"; want="$(jq -r .code.commitSha "$M")"
  commit_failed() { check "hadoop.commit" false "gitSha '${run_git:0:64}' does not satisfy the commit rule against code.commitSha ${want:0:64}; descends: $1; drifted paths: $2"; }
  if ! [[ "$run_git" =~ ^[0-9a-f]{40}$ ]]; then
    commit_failed no 'unavailable (gitSha is not a 40-hex commit)'
  elif ! [[ "$want" =~ ^[0-9a-f]{40}$ ]]; then
    commit_failed no 'unavailable (code.commitSha is not a 40-hex commit)'
  elif [ "$run_git" = "$want" ]; then
    check "hadoop.commit" true "gitSha equals code.commitSha"
  elif ! v_run="$(git -C "$repo" rev-parse --verify --quiet --end-of-options "$run_git^{commit}" 2>/dev/null)" ||
       ! v_want="$(git -C "$repo" rev-parse --verify --quiet --end-of-options "$want^{commit}" 2>/dev/null)"; then
    commit_failed no 'unavailable (a commit is not in the repository)'
  else
    if git -C "$repo" merge-base --is-ancestor --end-of-options "$v_want" "$v_run" 2>/dev/null; then desc=yes; else desc=no; fi
    if drift="$(git -C "$repo" diff --no-renames --name-only --end-of-options "$v_want" "$v_run" -- 2>/dev/null)"; then
      outside="$(grep -vE '^(experiments/|docs/agent-runs/|releases/)' <<< "$drift" || true)"
      contract="$(grep -E '^experiments/_contract/' <<< "$drift" || true)"
      drift="$(printf '%s\n%s\n' "$outside" "$contract" | sed '/^$/d' | LC_ALL=C sort -u | paste -sd, - | sed 's/,/, /g')"
      if [ "$desc" = yes ] && [ -z "$drift" ]; then
        check "hadoop.commit" true "gitSha $run_git descends from code.commitSha with only experiment or evidence changes"
      else
        commit_failed "$desc" "${drift:-none}"
      fi
    else
      commit_failed "$desc" 'unavailable (git diff failed)'
    fi
  fi
  # step records: timeline durations
  for f in "$d"/steps/*.json; do
    [ -f "$f" ] || { check "hadoop.step-records" false "no steps/*.json"; break; }
    row="$(jq -c '.Step | {arm: "hadoop", id: .Id, name: .Name, state: .Status.State,
      start: (.Status.Timeline.StartDateTime // null), end: (.Status.Timeline.EndDateTime // null),
      failure: (.Status.FailureDetails // null)}' "$f" 2>/dev/null)" || { failure "STEPS" "unreadable step record $(basename "$f")"; continue; }
    st0="$(jq -r .start <<< "$row")"; en0="$(jq -r .end <<< "$row")"; dur=null
    if [ "$st0" != null ] && [ "$en0" != null ]; then
      t_end="$(date -u -d "$en0" +%s)"; t_start="$(date -u -d "$st0" +%s)"
      [[ "$t_end" =~ ^-?[0-9]+$ && "$t_start" =~ ^-?[0-9]+$ ]] || { err_line=$LINENO; false; }
      dur=$((t_end - t_start))
      [ "$dur" -le $((max_wall * 60)) ] || failure "DURATION" "hadoop step $(jq -r .id <<< "$row") took ${dur}s, above maxWallMinutes=$max_wall"
      st0="$(date -u -d "$st0" +%Y-%m-%dT%H:%M:%SZ)"; en0="$(date -u -d "$en0" +%Y-%m-%dT%H:%M:%SZ)"
    fi
    [ "$(jq -r .state <<< "$row")" = COMPLETED ] || failure "STEPS" "hadoop step $(jq -r .id <<< "$row") ended $(jq -r .state <<< "$row")"
    step_rows="$(jq -c --argjson r "$row" --arg s "$st0" --arg e "$en0" --argjson dur "$dur" \
      '. + [$r + {startUtc: (if $s == "null" then null else $s end), endUtc: (if $e == "null" then null else $e end), durationSeconds: $dur}]' <<< "$step_rows")"
  done
  # pinned inputs
  if [ -f "$d/input-manifest.txt" ]; then
    while IFS=$'\t' read -r p sha bytes _ref; do
      case "$p" in '#'* | path | '') continue ;; esac
      line="$(awk -v p="$p" '$4 == p { print $1 " " $2 }' "$d/input-manifest.txt")"
      if [ -z "$line" ]; then check "input:$p" false "not in input-manifest.txt"; continue; fi
      gsha="${line%% *}"; gbytes="${line##* }"
      if [ "$gsha" = "$sha" ] && { [ "$bytes" = - ] || [ "$bytes" = "$gbytes" ]; }; then check "input:$p" true "sha256 and bytes match"
      else check "input:$p" false "got sha256 $gsha bytes $gbytes, expected $sha bytes $bytes"; fi
    done < "$RAW/expected-inputs.tsv"
  else
    check "hadoop.input-manifest" false "input-manifest.txt missing"
  fi
  # B structural checks (lib/redactor.py checks): reducers, J01 records, output parity with A's pinned
  # table (fetched from HEAD and checked against its pin), exported counters, and the capacity record.
  a_rel="$(src_named a-hadoop-outputs)" a_pin="$(pin_named a-hadoop-outputs)" a_file=''
  if [ -n "$a_rel" ] && git -C "$repo" show "HEAD:$a_rel" > "$work/a-outputs.tsv" 2> /dev/null &&
     [ "$(sha256sum "$work/a-outputs.tsv" | cut -c1-64)" = "$a_pin" ]; then a_file="$work/a-outputs.tsv"; fi
  ck_args=(--raw "$RAW" --out "$work/b-checks.jsonl" --a-outputs "$a_file" --reducers "$B_REDUCERS"
    --max-instances "$(lim emrMaxCapacityUnits)" --instance-type "${p_types:-m5.xlarge}" --policy "$B_POLICY")
  for kp in CAPACITY_SNAPSHOT_SECONDS:--snapshot-seconds CAPACITY_MAX_SNAPSHOTS:--max-snapshots; do
    v="$(kv "$o/run-config.conf" "${kp%%:*}")"; [[ "$v" =~ ^[0-9]{1,5}$ ]] && ck_args+=("${kp#*:}" "$v")
  done
  v="$(kv "$o/run-config.conf" CAPACITY_POST_RUN_MINUTES)"; [[ "$v" =~ ^[0-9]{1,3}$ ]] && ck_args+=(--post-run-seconds "$((10#$v * 60))")
  python3 -I "$work/redactor.py" checks "${ck_args[@]}"
  while IFS= read -r c_line; do
    if jq -e 'has("capacity")' <<< "$c_line" > /dev/null; then capacity_facts="$(jq -c .capacity <<< "$c_line")"; continue; fi
    check "$(jq -r .name <<< "$c_line")" "$(jq -r .passed <<< "$c_line")" "$(jq -r .detail <<< "$c_line")"
  done < "$work/b-checks.jsonl"
fi
uniq_clusters="$(printf '%s\n' "${cluster_ids[@]:-}" | sed '/^$/d' | LC_ALL=C sort -u)"
if [ -d "$RAW/metrics" ] && [ -n "$(find "$RAW/metrics" -type f -name 'AWS_ElasticMapReduce.JobFlowId-j-*.data-*.json' -print -quit 2> /dev/null)" ]; then
  while IFS= read -r cid; do
    [ -n "$cid" ] || continue
    [ -n "$(find "$RAW/metrics" -type f -name "AWS_ElasticMapReduce.JobFlowId-$cid.data-*.json" -print -quit 2> /dev/null)" ] ||
      jq -nc --arg c "$cid" '"the metrics export holds no AWS/ElasticMapReduce JobFlowId data file for cluster \($c); the CloudWatch corroboration does not cover this run"' >> "$work/limitations.jsonl"
  done <<< "$uniq_clusters"
fi
le "$cost_sum" "$(lim costBoundUsd)" && check "cost-bound" true "estimate $cost_sum <= $(lim costBoundUsd)" ||
  check "cost-bound" false "estimate $cost_sum > costBoundUsd $(lim costBoundUsd)"

# ------------------------------------------------------------------ 5 record and seal
stage=record
completed="$(jq '[.[] | select(.state == "COMPLETED")] | length' <<< "$step_rows")"
if [ ! -s "$work/failures.jsonl" ]; then outcome=succeeded
elif [ "$completed" -gt 0 ]; then outcome=partial
else outcome=failed; fi
started="$(jq -r '[.[] | .startUtc | select(. != null)] | sort | .[0] // "unknown"' <<< "$step_rows")"
ended="$(jq -r '[.[] | .endUtc | select(. != null)] | sort | .[-1] // "unknown"' <<< "$step_rows")"
region="$(kv "$RAW/hadoop/run-summary.txt" region)"
set -o noclobber
jq -S -n --arg schema "$RECORD_SCHEMA" --arg rid "$run_id" --arg eid "$EXP_ID" --slurpfile m "$M" \
  --arg mpath "$M_REL" --arg msha "$manifest_sha" --arg phase "phase-$phase" --arg gate "$gate_rel" --arg blob "$gate_blob" \
  --argjson verified "$approval_verified" --arg head "$head_sha" --arg region "${region:-unknown}" \
  --arg clusters "$uniq_clusters" --arg started "$started" --arg ended "$ended" --arg outcome "$outcome" \
  --arg hstamp "$h_stamp" --arg cost "$cost_sum" --arg imported "$(now)" \
  --argjson steps "$step_rows" --slurpfile checks "$work/checks.jsonl" --slurpfile failures "$work/failures.jsonl" \
  --slurpfile limitations "$work/limitations.jsonl" --argjson capacity "$capacity_facts" \
  --arg vbash "${BASH_VERSINFO[0]}.${BASH_VERSINFO[1]}" --arg vjq "$(jq --version)" \
  --arg vpy "$(python3 -I -c 'import platform; print(platform.python_version())' | tr -d '\r')" \
  --arg selfsha "$(sha256sum "$script_path" | cut -c1-64)" --arg redsha "$redactor_sha" \
  --arg redrecsha "$(sha256sum "$RAW/redaction-record.json" | cut -c1-64)" --slurpfile red "$RAW/redaction-record.json" \
  '{schemaVersion: $schema, runId: $rid, experimentId: $eid, kind: $m[0].kind,
    manifest: {path: $mpath, sha256: $msha},
    approval: ($m[0].approval + {phase: $phase, gateFile: $gate, gateFileBlobSha: $blob, verified: $verified}),
    code: {commitSha: $m[0].code.commitSha, headShaAtImport: $head},
    environment: $m[0].target.environment, region: $region,
    clusterIds: ($clusters | split("\n") | map(select(. != ""))),
    datasetSnapshot: $m[0].dataset.snapshot, limitsApplied: $m[0].limits, workload: $m[0].workload,
    startedAt: $started, endedAt: $ended,
    timeSource: "EMR step timeline and capacity snapshot times (AWS service clock and the runner clock, UTC); import time from the local clock",
    attempts: {hadoop: $hstamp},
    steps: $steps, estimatedCostUsdSum: $cost,
    capacity: $capacity,
    checks: $checks, failures: $failures, limitations: $limitations, outcome: $outcome, importedAt: $imported,
    redaction: {record: "redaction-record.json", sha256: $redrecsha, filesRedacted: ($red[0].files | length),
      placeholderKinds: $red[0].placeholderKinds, placeholderFamilies: $red[0].placeholderFamilies,
      note: "raw/ holds redacted copies (account ID, buckets, local paths, home user names, profile, IP addresses, EC2 DNS names); digest checks ran against the original files in the evidence root, which stay outside the repository"},
    toolVersions: {bash: $vbash, jq: $vjq, python: $vpy, importScriptSha256: $selfsha, redactorSha256: $redsha}}' > "$RAW/import-record.json"
run_redactor scan
stage=seal
(cd "$RAW" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$RAW/SHA256SUMS"
set +o noclobber

# ------------------------------------------------------------------ 6 write-once into the repository
stage=write-run
[ ! -e "$run_dir" ] || die "run directory appeared during the import: experiments/$EXP_ID/runs/$run_id; nothing copied"
mkdir -p -- "$repo/experiments/$EXP_ID/runs"
mkdir -- "$run_dir"
cp -R -- "$RAW" "$run_dir/raw"
(cd "$run_dir/raw" && sha256sum -c --quiet SHA256SUMS) ||
  { printf 'ERROR: the copied raw/ does not verify against SHA256SUMS: experiments/%s/runs/%s/raw/ (left in place for inspection, never edited)\n' "$EXP_ID" "$run_id" >&2; reason_kind=raw-copy-unverified; chmod -R a-w "$run_dir/raw" || true; exit 1; }
chmod -R a-w "$run_dir/raw"
printf 'run_id=%s\n' "$run_id"
printf 'raw=experiments/%s/runs/%s/raw/\n' "$EXP_ID" "$run_id"
printf 'outcome=%s failures=%s checks=%s capacityComplete=%s\n' "$outcome" "$(wc -l < "$work/failures.jsonl" | tr -d ' ')" \
  "$(wc -l < "$work/checks.jsonl" | tr -d ' ')" "$(jq -r 'if . == null then "absent" else (.complete | tostring) end' <<< "$capacity_facts")"
printf 'DONE status=IMPORTED run_id=%s outcome=%s\n' "$run_id" "$outcome"
