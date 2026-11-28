#!/usr/bin/env bash
# import-pipeline-evidence.sh - turn the evidence of ONE Experiment A attempt into a write-once
# experiment run: experiments/exp-a-pipeline-baseline/runs/<runId>/raw/.
#
# Owner: experiment-engineer (experiments/**). AWS-FREE: reads local directories and git only.
# Why it exists: scripts/run-experiment.sh refuses pipeline kinds (Phase 13 human decision).
#   deploy-engineer runs scripts/run-bounded-pipeline.sh (/run-pipeline); experiment-engineer then
#   collects that run's evidence. This script is that collection step.
#
# USAGE
#   bash experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh --phase NN \
#     [--hadoop-attempt <dir>] [--spark-attempt <dir>] [--metrics-dir <dir>] [--note <text>]...
#   <dir> is an attempt directory <EVIDENCE_ROOT>/<token>/attempt-<UTC>/ written by
#   run-bounded-pipeline.sh. --metrics-dir is the metrics/ directory of an archive-evidence.sh
#   --gather run (read-only CloudWatch export; for EMR metrics it must be gathered with
#   --metrics-cluster-id <cluster ID>, which exports AWS/ElasticMapReduce by JobFlowId). The Spark
#   arm reads the J09 export of the Hadoop arm's EMR run e7ca4a95 (downloaded) with entity-resolution
#   decisions computed locally from it; the arms may run on separate clusters with the same pinned
#   profile (human decision WO-15-EA-M4-R1). --note records a failure that left no evidence
#   (for example "spark run refused before EVIDENCE: <reason>"). At least one attempt or note.
#   A missing attempt is a recorded failure, never a silent omission.
#   TEST ONLY: --repo <dir> --no-approval-check skips the gate check and records
#   approval.verified=false. It is refused unless <dir> is a full (not shallow) git repository
#   whose root commits do not include the ScholarChain root commit, so it can never be used on a
#   checkout or clone of this repository (a shallow clone hides its root, so it is refused).
#
# MESSAGES never show a local path, a file name taken from the evidence, or a found value: a
#   refusal names the arm, a fixed file category (run-summary.txt, step-log, counters-report, ...),
#   the file's ordinal among that arm's files in byte order, the line, and the finding kind.
#
# WHAT IT DOES
#   1 approval: experiments/_contract/validate-experiment-manifest.sh --phase NN --check-repo
#     (approved, checksum matches the gate line, commit rule, clean tree).
#   2 run ID: exp-a-pipeline-baseline.<first attempt stamp>.<h12>, h12 = first 12 hex of
#     sha256("scholarchain-experiment-pipeline-import-v1\n<manifestSha>\n<hadoop stamp|none>\n
#     <spark stamp|none>\n"). Deterministic: the same evidence gives the same ID, and an existing
#     run directory is refused, so evidence is never imported twice. h12 may be all decimal
#     digits; no redaction rule treats a run ID as an account ID (see the contexts below).
#   3 copies each attempt byte for byte (cp -R; symbolic links refused) into a PRIVATE STAGING
#     directory (mktemp -d) as hadoop/, spark/, metrics/, plus manifest.json and expected-inputs.tsv.
#     Nothing is written under runs/ until step 6.
#   3a REDACTION (WO-15-EA-M2, human decision: the evidence carries the real account ID and bucket
#     names). The values are read from the evidence itself, never from AWS:
#       account ID: EXPECTED_ACCOUNT_ID in run-config.env.txt and run-config.resolved.txt, account=
#         in run-summary.txt;
#       buckets: every bucket of a resolved s3:// value (run-config.env.txt, run-config.resolved.txt,
#         run-summary.txt), then every bucket named in any copied file (gzip members included) by
#         one of the BUCKET REFERENCE forms: s3://, s3a://, s3n://<bucket>; arn:aws:s3:::<bucket>;
#         path style <s3 host>.amazonaws.com/<bucket> (s3., s3-<region>., s3.<region>., dualstack);
#         virtual host <bucket>.s3[.-]...amazonaws.com, dotted bucket names included;
#       local paths: the local runs root (the SCHOLARCHAIN_LOCAL_RUNS_ROOT value: the resolved
#         SPARK_LOCAL_* values minus the suffix written in run-config.conf), the evidence root
#         (EVIDENCE_ROOT, evidenceRootUsed, evidenceRoot), and any other local absolute path value;
#       home user names: the <name> of every /Users/<name> or /home/<name> in those paths and in
#         any copied file (any slash form; except EMR service users and shared folders: hadoop,
#         yarn, hdfs, mapred, spark, hive, livy, zeppelin, emr-notebook, ec2-user, ssm-user, root,
#         Shared, Public, Default), and the importing account (USERNAME, USER, HOME);
#       AWS profile: a literal AWS_PROFILE in run-config.conf or run-config.resolved.txt, and
#         AWS_PROFILE or AWS_DEFAULT_PROFILE in the importer's environment, except 'default'.
#     REFUSED BEFORE REDACTION (fail closed, clear message, no value shown): a bucket name shorter
#     than 3 or longer than 63 characters, or one equal to a lowercase word of the VOCABULARY (the
#     manifest, experiments/_contract/schema/*.json, and this script, words split at '.' and '-'
#     too), because such a name cannot be told apart from ordinary text.
#     Every staged file, gzip members decompressed (step logs) and recompressed deterministically
#     (mtime 0, no name), is rewritten, longest value first, ONLY in these contexts:
#       account ID     -> <redacted:account-id>   as a whole number (not inside a longer digit run,
#                         not the fraction of a decimal), anywhere EXCEPT a bare JSON number
#                         (after ':', '[' or ',' and before ',', ']' or '}'): such a value is left
#                         alone, so the check below refuses instead of writing broken JSON
#       bucket name    -> <redacted:bucket-N>     at a bucket reference (the forms above), as a
#                         "Bucket"/"BucketName" JSON value, or after bucket=, --bucket; never inside
#                         a longer word (a bucket 'data' never rewrites 'metadata'; a name left
#                         inside a longer word refuses, see the check below); N numbers
#                         resolved buckets first, in resolved-list order, then others in byte order
#       local runs root -> <redacted:local-runs-root>; evidence root -> <redacted:local-evidence-root>;
#       other local absolute path value -> <redacted:local-path-N>; each path in all of its forms:
#                         /c/x, /mnt/c/x (WSL), C:/x, c:/x, C:\x, and the JSON-escaped C:\\x and
#                         \/c\/x, \/mnt\/c\/x, C:\/x
#       home user name -> <redacted:local-home>   only as a home path: [/mnt/<d> or <d>:]/Users/<name>
#                         or /home/<name>, any slash form; a user named 'course', 'hadoop', or
#                         'scholarchain' never rewrites those words elsewhere
#       profile name   -> <redacted:aws-profile>  only after AWS_PROFILE=, AWS_DEFAULT_PROFILE=,
#                         --profile, profile=, "profile": or [profile ...]; a profile named
#                         'course' never rewrites "environment": "course"
#     raw/redaction-record.json lists, per changed file, the sha256 of the ORIGINAL bytes in the
#     evidence root, the sha256 of the redacted bytes in raw/, and the placeholder kinds used; never
#     a value. The unredacted originals stay only in the evidence root, outside the repository.
#     FAIL CLOSED (chosen rule: abort before raw/ is written). After redaction, and again over the
#     whole staged raw/ just before sealing (import-record.json and redaction-record.json
#     included), every file content and file name is checked for:
#       - the discovered account ID's digits ANYWHERE (inside a longer number or a decimal too);
#       - a discovered bucket name ANYWHERE (inside a longer word or file name too, so such a name
#         is never rewritten and never kept), and the same name with the account ID already
#         replaced (a bucket named after the account);
#       - any local path form, a home path naming a found user, a profile in a profile context;
#       - any bucket reference whose bucket is not a placeholder (bucket-reference);
#       - an ACCOUNT-ID CONTEXT: a 12-digit number (exactly 12 decimal digits not touching a letter
#         or another digit)
#           arn          inside an ARN token (arn:aws...);
#           key          after an ACCOUNT, OWNER, or ACCOUNT-ID KEY: the word account or owner in
#                        any case, then up to 40 key characters (letters, digits, '_', '.', '-', or
#                        one space or tab before a letter), so spaces, underscores, hyphens, and
#                        camel case all count: account=, Account ID:, account-id, account_id,
#                        AccountId, OwnerId, EXPECTED_ACCOUNT_ID, --account-id,
#                        --expected-bucket-owner, and an XML attribute accountId="<12>"; then
#                        optional quotes (JSON-escaped too), spaces, '=', ':', '=>', '[', '(';
#           xml-element  as the content of an XML element named for an account or owner
#                        (<Account>, <OwnerId>, <ns:AccountId attr="x">), one nested element
#                        allowed (<Owner><ID><12>);
#           xml-attribute anywhere inside the start tag of such an element (<Owner id="<12>"/>);
#           name-value, value-name  as the Value of a Name/Value or Key/Value pair whose Name is
#                        an account or owner key, in either order: the CloudWatch dimension
#                        {"Name":"AccountId","Value":"<12>"}, its JSON-escaped form, and the CLI
#                        shorthand Name=AccountId,Value=<12>;
#           principal    as an IAM principal ("AWS": "<12>");
#           ecr-host, aws-host  in an AWS host name (<12>.dkr.ecr..., any <12>...amazonaws.com);
#           s3-uri, path-style  in the bucket part of an s3:// URI or of a path-style URL.
#         raw/redaction-record.json records the rule (failClosed.accountContextRule) and every
#         pattern (failClosed.accountContextPatterns).
#     A 12-digit number in no such context is data and is kept: EMR counters such as
#     COMMITTED_HEAP_BYTES, PHYSICAL_MEMORY_BYTES, and VIRTUAL_MEMORY_BYTES hold 12-digit values. A
#     12-digit number that equals the discovered account ID still refuses, wherever it is.
#     Any hit, or a gzip file that cannot be decompressed, refuses with exit 2 and no run directory.
#     REFUSAL RECORD (WO-15-EA-M4): ANY non-zero exit after the evidence has been read (from the
#     start of step 3 on) leaves a durable, value-free record, written create-only and read-only as
#     experiments/exp-a-pipeline-baseline/refused/<run ID>.refused-<UTC>[-n].json:
#       full form (recordForm "full"): a fail-closed redaction refusal or a redactor error writes the
#         reason, the stage, the attempt stamps, the manifest sha256, HEAD, the script sha256, and
#         each finding as {kind, arm, category, fileOrdinal, line, gzip, where};
#       minimal form (recordForm "minimal"): written by the EXIT trap when the full record could not
#         be written, and for every other stop after the evidence was read (a refusal in a later
#         step, or a set -e abort such as a jq or date failure in step 4): the reason kind
#         (redaction-fail-closed, redaction-error, refused-after-evidence-read,
#         aborted-after-evidence-read, raw-copy-unverified), the stage (copy, redact, checks,
#         record, scan, seal, write-run), the exit code, the script line of the last failed command
#         when known, the attempt stamps, the manifest sha256, and HEAD. It is written by bash
#         builtins only (printf, its %()T clock in UTC) plus mkdir and chmod, so a broken jq,
#         date, or sha256sum cannot prevent it; every field is checked against a fixed pattern.
#     Neither form holds a value, a path, or an evidence file name. The file is untracked, so the
#     next import's clean-tree check (validator stage 31) refuses until it is committed with the
#     phase evidence: the refusal is the durable record of that attempt, and the attempt is
#     imported again (a new run) once the cause is fixed (for redaction, an experiment-tool change).
#     If NEITHER form can be written (refused/ not writable, disk full), the import exits 4 and
#     prints one fixed, value-free message telling the operator to record the attempt with --note.
#     Usage, approval, run-ID, and attempt-directory refusals happen before any evidence is read and
#     write nothing.
#   4 checks (each recorded with its result; a failed check is a failure, never a refusal, so the
#     data is kept). Byte and digest checks read the ORIGINAL files in the evidence root, because
#     raw/ holds redacted copies: run-config.conf equals the committed runConfigPaths file at HEAD
#     and its sha256 equals configFileSha256 and the manifest's dataset.inputs pin; the original
#     run-config.resolved.txt hashes to resolvedConfigSha256 and to run-config.env.txt's
#     resolvedSha256 (the --approved-resolved-sha256 value; the redacted copy in raw/ no longer
#     does, which redaction-record.json records) and its EMR_CLUSTER_ID equals clusterId; Spark
#     only: job-config.conf matches its pin and jobConfigSha256 (original file). Read from the
#     redacted raw/ copies (structure is kept): the resolved Spark inputs are the e7ca4a95 export,
#     the er-exp-a decisions, and the remapped benchmarks (path suffixes), and the three tree
#     digests equal the gate-recorded pins; a COMPLETED Spark attempt has exactly one new run directory
#     (runs-new.txt: one run_id=run-v1-<64 hex> line) and a readable reports/summary.json
#     (spark.run-directory); Hadoop only: pinned inputs (expected-inputs.tsv) match
#     input-manifest.txt; each cluster matches its own arm's pinned profile (release, max instances)
#     and both arms pin the same release and instance types (EMR_MAX_INSTANCES may differ per arm,
#     WO-16-E3), separate clusters are a limitation; instances <= limits.emrMaxCapacityUnits;
#     step states; timeouts; step durations <= workload.maxWallMinutes; summed cost estimate <=
#     limits.costBoundUsd.
#   5 import-record.json (noclobber), the final leak scan (3a), SHA256SUMS over every file.
#   6 only then: creates runs/<runId>/, copies the staged raw/ there, verifies SHA256SUMS, and
#     chmod -R a-w raw/.
#   Outcome: succeeded (both attempts present, every check passed), partial (evidence present but
#   a check failed or one attempt missing), failed (no step completed).
# NEVER: contact AWS, edit or delete an existing raw file, overwrite a run directory, drop a failed
#   attempt, read credentials, print a redacted value, or write an unredacted copy into the
#   repository.
# EXIT: 0 imported (whatever the outcome; read import-record.json), 2 refused (no run directory;
#   a refusal after the evidence was read also leaves its refusal record), 1 the copy into runs/
#   did not verify against SHA256SUMS (left read-only for inspection; should not happen; a refusal
#   record is left too), 3 stopped by an unexpected error after the evidence was read (a refusal
#   record names the stage), 4 stopped after the evidence was read and NO refusal record could be
#   written (the operator records the attempt with --note).
# Needs bash 4+, jq, git, sha256sum, python3 (standard library; runs the embedded redactor).
set -euo pipefail

readonly EXP_ID='exp-a-pipeline-baseline'
readonly RECORD_SCHEMA='scholarchain-experiment-pipeline-import-v1'
readonly REFUSAL_SCHEMA='scholarchain-experiment-pipeline-refusal-v1'
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script_path="$here/$(basename "${BASH_SOURCE[0]}")"
repo="$(cd "$here/../../.." && pwd)"

# Refusal-record state (header, REFUSAL RECORD): evidence_read is set when step 3 starts; the EXIT
# trap installed there writes the minimal record for any non-zero exit that left no full record.
evidence_read=0 died=0 refusal_written=0 stage=none reason_kind='' err_line=''
readonly UNRECORDED_EXIT=4
readonly UNRECORDED_MSG='UNRECORDED: the import stopped after the evidence was read and no refusal record could be written under experiments/exp-a-pipeline-baseline/refused/ (exit 4). Record this attempt now: run a note-only import (--phase NN --note "<arm> import stopped after the evidence was read; no refusal record could be written"), or add that note to the phase evidence, then fix the cause.'
die() { died=1; printf 'REFUSED: %s\n' "$*" >&2; exit 2; }
note() { printf '  %s\n' "$*"; }

phase='' hadoop='' spark='' metrics='' no_approval=0
notes=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    --phase) phase="${2:-}"; shift 2 ;;
    --hadoop-attempt) hadoop="${2:-}"; shift 2 ;;
    --spark-attempt) spark="${2:-}"; shift 2 ;;
    --metrics-dir) metrics="${2:-}"; shift 2 ;;
    --note) notes+=("${2:-}"); shift 2 ;;
    --repo) repo="$(cd "${2:-.}" 2> /dev/null && pwd)" || die "--repo is not a directory (path not shown)"; shift 2 ;;
    --no-approval-check) no_approval=1; shift ;;
    -h | --help) sed -n '2,/^set -euo pipefail$/p' "$script_path" | sed '$d' | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) if [[ "$1" =~ ^--[a-z][a-z-]{0,39}$ ]]; then die "unknown option: $1"; fi
       die "unknown argument (value not shown)" ;;
  esac
done
for t in jq git sha256sum date find sort cmp python3; do command -v "$t" > /dev/null 2>&1 || die "'$t' is not installed"; done
[ "${BASH_VERSINFO[0]}" -ge 4 ] || die "bash 4 or later is required"
python3 -I -c 'import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)' > /dev/null 2>&1 ||
  die "python3 3.8 or later is required (the redactor)"
[[ "$phase" =~ ^[0-9]{2}$ ]] || die "--phase NN is required (two digits)"
[ -n "$hadoop$spark" ] || [ "${#notes[@]}" -gt 0 ] || die "give --hadoop-attempt, --spark-attempt, or --note"
# The ScholarChain repository is identified by its root commit; a throwaway test repository has
# another root. A shallow repository reports its shallow boundary as a root, so its real root
# cannot be verified: the bypass is refused there, and wherever git cannot answer.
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
[ -z "$spark" ] || { attempt_ok "$spark" spark; spark="$(cd "$spark" && pwd)"; }
[ -z "$metrics" ] || { attempt_ok "$metrics" metrics; metrics="$(cd "$metrics" && pwd)"; }

# ------------------------------------------------------------------ redactor (embedded Python)
# Embedded so importScriptSha256 covers it. Modes (see 3a in the header):
#   redact --raw <staged raw> --run-id <id> [--arm hadoop|spark|metrics <original dir>]...
#          [--vocab <file>]... [--findings <file>] --record <file>
#     rewrites <staged raw>/<arm>/** in place, then writes the record (create-only)
#   scan   --raw <staged raw> [--arm ...]... [--vocab <file>]... [--findings <file>]
#     checks every file and file name under <staged raw>
# Values are discovered from the ORIGINAL directories in both modes and are never printed or
# written; --findings receives one JSON object per finding (kinds, categories, ordinals, lines).
# Exit 0 clean; 3 leak, refused value, or unverifiable file (fail closed); 2 usage or internal error.
write_redactor() {
  cat > "$1" <<'PY'
import gzip, hashlib, json, os, re, sys, zlib

SCHEMA = "scholarchain-experiment-redaction-v1"
FINDINGS = None
# A bucket name candidate: lowercase letters, digits, '.', '-'; captured loosely (1 to 63
# characters) so that a too-short name is seen and refused rather than silently missed.
NAME = rb"[a-z0-9][a-z0-9.-]{0,62}"
BUCKET_REFS = (
    ("s3-uri", re.compile(rb"s3[an]?://(" + NAME + rb")")),
    ("s3-arn", re.compile(rb"arn:aws[a-z-]*:s3:::(" + NAME + rb")")),
    ("path-style", re.compile(rb"(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/(" + NAME + rb")")),
    ("virtual-host", re.compile(rb"(?<![A-Za-z0-9.-])(" + NAME + rb")\.s3[.-](?:[a-z0-9-]+\.)*amazonaws\.com")),
)
S3_VALUE = re.compile(r"^s3[an]?://([a-z0-9][a-z0-9.-]{0,62})(?:/|$)")
# A 12-digit number: exactly 12 decimal digits not touching a letter or another digit.
D12 = rb"(?<![0-9A-Za-z])[0-9]{12}(?![0-9A-Za-z])"
# An account, owner, or account-ID key (WO-15-EA-M4): the word account or owner (any case, so camel
# case AccountId and OwnerId too), then up to 40 key characters: letters, digits, '_', '.', '-', or a
# single space or tab before a letter ("Account ID", "owner account id").
ACCT_WORD = rb"(?i:account|owner)"
ACCT_KEY = ACCT_WORD + rb"(?:[A-Za-z0-9_.-]|[ \t](?=[A-Za-z])){0,40}"
QUOTE = rb"(?:\\?[\"'])"  # a quote, JSON-escaped or not
XML_ATTRS = rb"(?:[ \t\r\n][^<>]{0,200}?)?"
XML_OPEN = rb"<[A-Za-z0-9_.:-]{0,40}?" + ACCT_WORD + rb"[A-Za-z0-9_.-]{0,40}"  # <Account, <ns:OwnerId, ...
NV_TEXT = rb"[^\"'\\,{}\[\]<>\r\n]{0,40}?"
# A Name/Value pair whose Name (or Key) is an account or owner key: {"Name":"AccountId","Value":...},
# the JSON-escaped form, and the CLI shorthand Name=AccountId,Value=...
NV_NAME = (rb"(?<![A-Za-z0-9_])" + QUOTE + rb"?(?i:name|key)" + QUOTE + rb"?[ \t]*[:=][ \t]*" + QUOTE + rb"?"
           + NV_TEXT + ACCT_WORD + NV_TEXT + QUOTE + rb"?")
NV_VALUE = rb"(?<![A-Za-z0-9_])" + QUOTE + rb"?(?i:value|values)" + QUOTE + rb"?[ \t]*[:=][ \t]*\[?[ \t]*" + QUOTE + rb"?"
NV_SEP = rb"[ \t\r\n]*,[ \t\r\n]*"
ACCOUNT_CONTEXTS = (
    ("arn", re.compile(rb"arn:aws[a-z-]*:[^\s\"'<>,;()\[\]{}|\\]*?" + D12)),
    # key=, key: , "key": "...", "key": [..., key <12>, --key <12>, key => <12>, attribute key="<12>"
    ("key", re.compile(ACCT_KEY + rb"[\"'\\ \t]*(?:=>|[=:])?[\"'\\ \t\[(]*" + D12)),
    # <Account>12</Account>, <OwnerId>12, <ns:AccountId attr="x">12, <Owner><ID>12 (one nested element)
    ("xml-element", re.compile(XML_OPEN + XML_ATTRS + rb">[ \t\r\n]*(?:<[A-Za-z0-9_.:-]{1,60}" + XML_ATTRS + rb">[ \t\r\n]*)?" + D12)),
    # any 12-digit number inside the start tag of an account or owner element: <Owner id="12"/>
    ("xml-attribute", re.compile(XML_OPEN + rb"[ \t\r\n][^<>]{0,200}?" + D12)),
    ("name-value", re.compile(NV_NAME + NV_SEP + NV_VALUE + D12)),
    ("value-name", re.compile(NV_VALUE + D12 + QUOTE + rb"?" + NV_SEP + NV_NAME)),
    ("principal", re.compile(rb"\"AWS\"[ \t]*:[ \t]*\[?[ \t]*\"" + D12)),
    ("ecr-host", re.compile(D12 + rb"\.dkr\.ecr")),
    ("aws-host", re.compile(D12 + rb"[a-z0-9.-]*\.amazonaws\.com")),
    ("s3-uri", re.compile(rb"s3[an]?://[a-z0-9.-]*?" + D12)),
    ("path-style", re.compile(rb"\.amazonaws\.com(?:\.cn)?/[a-z0-9.-]*?" + D12)),
)
LOCAL_VALUE = re.compile(r"^(?:/|[A-Za-z]:[/\\])")
HOME_USER = re.compile(r"(?:^|[/\\])(?:Users|home)[/\\]+([^/\\]+)", re.I)
# A home path anywhere in the evidence (any slash form, JSON-escaped included) names a user too,
# except the service users of EMR nodes and the shared system folders, which are not personal.
EVIDENCE_HOME = re.compile(rb"(?<![A-Za-z0-9])(?:Users|home)[/\\]+([A-Za-z0-9._-]{2,64})", re.I)
NOT_PERSONAL_USERS = {"hadoop", "yarn", "hdfs", "mapred", "spark", "hive", "livy", "zeppelin", "emr-notebook",
                      "ec2-user", "ssm-user", "root", "shared", "public", "default", "default user", "all users"}
ENV_SOURCE = re.compile(r"^(?:argument|SCHOLARCHAIN_[A-Z0-9_]+|AWS_PROFILE)$")
NAME_OK = re.compile(r"^[^/\\:*?\"<>|\x00-\x1f]{2,64}$")
PROFILE_CTX = rb"(?i:(?<![A-Za-z0-9_])(?:aws_(?:default_)?profile|--profile|profile)(?:[\"']?[ \t]*[=:][ \t]*[\"']?|[ \t]+)|\[profile[ \t]+)"
LOCAL_RANK = {"local-runs-root": 0, "local-evidence-root": 1, "local-path": 2}
ARMS = ("hadoop", "spark", "metrics")
FIXED_NAMES = {"run-summary.txt", "run-config.conf", "run-config.env.txt", "run-config.resolved.txt",
               "job-config.conf", "input-manifest.txt", "steps.json", "step-ids.txt", "runs-new.txt",
               "runs-before.txt", "runs-after.txt", "serving-load.input.json", "manifest.json",
               "expected-inputs.tsv", "import-record.json", "redaction-record.json", "SHA256SUMS"}


def finding(kind, arm=None, cat=None, ordinal=None, line=None, gz=False, where="content"):
    return {"kind": kind, "arm": arm, "category": cat, "fileOrdinal": ordinal, "line": line, "gzip": gz, "where": where}


def message(f):
    loc = "%s/%s (file %d)" % (f["arm"], f["category"], f["fileOrdinal"]) if f["arm"] else (f["category"] or "redactor")
    k = f["kind"]
    if f["where"] == "file-name":
        return "LEAK %s: the file name holds a %s" % (loc, k)
    if k == "bucket-name-too-short":
        return "REFUSED %s: a bucket name shorter than 3 characters cannot be redacted safely" % loc
    if k == "bucket-name-too-long":
        return "REFUSED %s: a bucket reference longer than 63 characters is not a bucket name" % loc
    if k == "bucket-name-in-vocabulary":
        return ("REFUSED %s: a bucket name equals a word of the manifest, schema, or tool vocabulary, so it "
                "cannot be told apart from ordinary text" % loc)
    if k == "unverifiable-gzip":
        return "LEAK-UNVERIFIABLE %s: gzip content cannot be decompressed, so it cannot be redacted or scanned" % loc
    if k == "staged-copy-differs":
        return "ERROR %s: the staged copy differs from the evidence-root file" % loc
    if k == "gzip-roundtrip":
        return "ERROR %s: recompressed gzip does not round-trip" % loc
    if k.startswith("internal-error") or k.startswith("usage"):
        return "redactor: %s" % k
    extra = ""
    if k == "account-id":
        extra = " (anywhere, including a bare JSON number or a decimal, which are never rewritten)"
    elif k.startswith("account-context-"):
        extra = " (a 12-digit number where an account ID can appear)"
    return "LEAK %s: %s remains at line %s%s%s" % (loc, k, f["line"], " (gzip content)" if f["gzip"] else "", extra)


def fail(code, found):
    if FINDINGS:
        with open(FINDINGS, "a", encoding="utf-8", newline="\n") as fh:
            for f in found:
                fh.write(json.dumps(f, sort_keys=True) + "\n")
    lines = [message(f) for f in found]
    for line in lines[:50]:
        sys.stderr.write(line + "\n")
    if len(lines) > 50:
        sys.stderr.write("... and %d more\n" % (len(lines) - 50))
    sys.exit(code)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def read(p):
    with open(p, "rb") as f:
        return f.read()


def walk(root):
    out = []
    for r, ds, fs in os.walk(root):
        ds.sort()
        for n in fs:
            p = os.path.join(r, n)
            out.append((os.path.relpath(p, root).replace(os.sep, "/"), p))
    return sorted(out)


def category(arm, rel):
    """A fixed, non-identifying name for a file: never a name taken from the evidence."""
    parts = rel.split("/")
    if len(parts) == 1 and parts[0] in FIXED_NAMES:
        return parts[0]
    if arm == "metrics":
        return "metrics-data" if ".data-" in parts[-1] and parts[-1].endswith(".json") else "metrics-file"
    if arm == "record":
        return "top-level-file"
    if parts[0] == "steps" and len(parts) == 2 and parts[1].endswith(".json"):
        return "step-record"
    if parts[0] == "step-logs":
        return "step-log"
    if parts[0] == "reports":
        return {"counters.json": "counters-report", "summary.json": "summary-report"}.get(parts[-1], "report")
    return "other-file"


def decoded(b):
    """(bytes to redact and scan, encoding); (None, 'gzip') for a gzip file that cannot be read."""
    if b[:2] == b"\x1f\x8b":
        try:
            return gzip.decompress(b), "gzip"
        except (OSError, EOFError, zlib.error):
            return None, "gzip"
    return b, "bytes"


def lines_of(p):
    return read(p).decode("utf-8", "replace").splitlines() if os.path.isfile(p) else []


def path_forms(p):
    """One local path as it can appear in evidence: /c/x, /mnt/c/x, C:/x, c:/x, C:\\x, and the
    JSON-escaped forms C:\\\\x, \\/c\\/x, \\/mnt\\/c\\/x, C:\\/x."""
    base = {p}
    m = (re.match(r"^/mnt/([A-Za-z])(/.*)?$", p) or re.match(r"^/([A-Za-z])(/.*)?$", p)
         or re.match(r"^([A-Za-z]):([/\\].*)?$", p))
    if m:
        rest = (m.group(2) or "").replace("\\", "/")
        for d in {m.group(1).lower(), m.group(1).upper()}:
            base |= {"/" + d + rest, "/mnt/" + d + rest, d + ":" + rest, d + ":" + rest.replace("/", "\\")}
    forms = set(base)
    for f in base:
        forms.add(f.replace("\\", "\\\\"))
        forms.add(f.replace("/", "\\/"))
    return {f for f in forms if len(f) >= 4}


def bucket_names(data):
    for _name, rx in BUCKET_REFS:
        for m in rx.finditer(data or b""):
            n = m.group(1).rstrip(b".-")
            if n:
                yield n.decode("ascii")


def discover(arms):
    accounts, resolved, local, users, profiles = [], [], {}, set(), set()

    def add(lst, v):
        if v and v not in lst:
            lst.append(v)

    def add_local(v, kind):
        v = v.rstrip("/\\")
        if len(v) >= 4 and (v not in local or LOCAL_RANK[kind] < LOCAL_RANK[local[v]]):
            local[v] = kind

    def classify(key, source, value, refs):
        if not value or value.startswith("<"):  # <not recorded>, <not read: ...>
            return
        if key in ("EXPECTED_ACCOUNT_ID", "account"):
            add(accounts, value)
            return
        m = S3_VALUE.match(value)
        if m:
            add(resolved, m.group(1).rstrip(".-"))
            return
        if LOCAL_VALUE.match(value):
            name, suffix = refs.get(key, (source, ""))
            root = value[: len(value) - len(suffix)] if suffix and value.endswith(suffix) and len(value) > len(suffix) else value
            if name == "SCHOLARCHAIN_LOCAL_RUNS_ROOT":
                kind = "local-runs-root"
            elif key in ("EVIDENCE_ROOT", "evidenceRootUsed", "evidenceRoot") or name == "SCHOLARCHAIN_EVIDENCE_ROOT":
                kind = "local-evidence-root"
            else:
                kind = "local-path"
            add_local(root, kind)

    for arm in ("hadoop", "spark"):
        d = arms.get(arm)
        if not d:
            continue
        refs = {}  # KEY -> (variable NAME, '/suffix') from KEY=env:NAME/suffix in run-config.conf
        for line in lines_of(os.path.join(d, "run-config.conf")):
            if line.lstrip().startswith("#") or "=" not in line:
                continue
            k, v = (x.strip() for x in line.split("=", 1))
            if v.startswith("env:"):
                name, slash, suffix = v[4:].partition("/")
                refs[k] = (name, slash + suffix)
            elif k in ("AWS_PROFILE", "AWS_DEFAULT_PROFILE") and v:
                profiles.add(v)
        for line in lines_of(os.path.join(d, "run-config.env.txt")):
            if line.startswith("#") or "=" not in line:
                continue
            parts = line.split("=", 2)
            if len(parts) == 3 and ENV_SOURCE.match(parts[1]):
                key, source, value = parts
            else:
                (key, value), source = line.split("=", 1), ""
            if key not in ("AWS_PROFILE", "resolvedSha256"):
                classify(key, source, value, refs)
        for line in lines_of(os.path.join(d, "run-config.resolved.txt")):
            if "=" in line:
                key, value = line.split("=", 1)
                if key == "AWS_PROFILE":
                    profiles.add(value)
                else:
                    classify(key, "", value, refs)
        for line in lines_of(os.path.join(d, "run-summary.txt")):
            if "=" in line:
                key, value = line.split("=", 1)
                if key in ("account", "evidenceRoot") or S3_VALUE.match(value):
                    classify(key, "", value, refs)
    found = set()
    for arm in sorted(arms):
        for _rel, p in walk(arms[arm]):
            data, _enc = decoded(read(p))
            found.update(bucket_names(data))
            for m in EVIDENCE_HOME.finditer(data or b""):
                u = m.group(1).decode("ascii")
                if u.lower() not in NOT_PERSONAL_USERS:
                    users.add(u)
    buckets = resolved + sorted(found - set(resolved))
    for v in local:
        users.update(m.group(1) for m in HOME_USER.finditer(v))
    home = os.path.expanduser("~").rstrip("/\\")
    for v in (os.environ.get("USERNAME"), os.environ.get("USER"), os.path.basename(home) if home != "~" else ""):
        if v:
            users.add(v)
    for k in ("AWS_PROFILE", "AWS_DEFAULT_PROFILE"):
        if os.environ.get(k):
            profiles.add(os.environ[k])
    return {"accounts": accounts, "buckets": buckets, "nResolved": len(resolved), "local": local,
            "users": sorted(u for u in users if NAME_OK.match(u)),
            "profiles": sorted(p for p in profiles if p != "default" and not p.startswith("env:") and NAME_OK.match(p))}


def vocabulary(paths):
    """Lowercase words of the manifest, the schemas, and this tool, whole and split at '.' and '-'."""
    words = set()
    for p in paths:
        if not os.path.isfile(p):
            continue
        for t in re.findall(rb"[A-Za-z0-9.-]+", read(p)):
            for w in [t.strip(b".-")] + re.split(rb"[.-]+", t):
                if w and w == w.lower():
                    words.add(w.decode("ascii"))
    return words


def refused_values(v, vocab):
    out = []
    for i, b in enumerate(v["buckets"], 1):
        kind = None
        if len(b) < 3:
            kind = "bucket-name-too-short"
        elif len(b) > 63:
            kind = "bucket-name-too-long"
        elif b in vocab:
            kind = "bucket-name-in-vocabulary"
        if kind:
            out.append(finding(kind, cat="discovery of bucket-%d" % i))
    return out


def bare_json_number(s, a, b):
    i = a - 1
    while i >= 0 and s[i:i + 1] in (b" ", b"\t", b"\r", b"\n"):
        i -= 1
    j = b
    while j < len(s) and s[j:j + 1] in (b" ", b"\t", b"\r", b"\n"):
        j += 1
    return i >= 0 and s[i:i + 1] in (b":", b"[", b",") and (j >= len(s) or s[j:j + 1] in (b",", b"]", b"}"))


def bucket_rx(e):
    """A bucket name only where it names a bucket; group v is the name."""
    end = rb"(?![a-z0-9-])(?!\.[a-z0-9])"
    return [
        re.compile(rb"(?:s3[an]?://|arn:aws[a-z-]*:s3:::|(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/)(?P<v>" + e + rb")" + end),
        re.compile(rb"(?<![A-Za-z0-9.-])(?P<v>" + e + rb")(?=\.s3[.-](?:[a-z0-9-]+\.)*amazonaws\.com)"),
        re.compile(rb"(?i:\"bucket(?:[_-]?name)?\"[ \t]*:[ \t]*\")(?P<v>" + e + rb")(?=\")"),
        re.compile(rb"(?i:(?<![A-Za-z0-9_-])(?:--)?bucket(?:[_-]?name)?(?:=|[ \t]+))(?P<v>" + e + rb")" + end),
    ]


def build_rules(v):
    """[(regex, kind, mode)] in application order, and the checks [(regex, kind)].
    mode: 'all' replaces the match, 'group' replaces group v only, 'account' skips bare JSON numbers."""
    lit, checks = [], []
    for a in v["accounts"]:
        e = re.escape(a.encode("utf-8"))
        lit.append((len(a), re.compile(rb"(?<![0-9])(?<![0-9]\.)" + e + rb"(?![0-9])"), "account-id", "account"))
        checks.append((re.compile(e), "account-id"))
    for i, b in enumerate(v["buckets"], 1):
        e = re.escape(b.encode("ascii"))
        for rx in bucket_rx(e):
            lit.append((len(b), rx, "bucket-%d" % i, "group"))
        # Replaced only at bucket boundaries, CHECKED anywhere: a name inside a longer word is never
        # rewritten (no 'metadata' corruption) and never kept; it fails closed.
        checks.append((re.compile(e), "bucket-%d" % i))
        for a in v["accounts"]:
            if a in b:  # the same name once its account digits are placeholders
                checks.append((re.compile(re.escape(b.replace(a, "<redacted:account-id>").encode("utf-8"))), "bucket-%d" % i))
    n = 0
    for p, kind in sorted(v["local"].items()):
        if kind == "local-path":
            n += 1
            kind = "local-path-%d" % n
        for f in path_forms(p):
            rx = re.compile(re.escape(f.encode("utf-8")))
            lit.append((len(f), rx, kind, "all"))
            checks.append((rx, kind))
    lit.sort(key=lambda r: (-r[0], r[2], r[1].pattern))
    rules = [(rx, kind, mode) for _n, rx, kind, mode in lit]
    for u in v["users"]:
        e = re.escape(u.encode("utf-8"))
        rules.append((re.compile(rb"(?:[/\\]+mnt)?(?:[/\\]+[A-Za-z]|[A-Za-z]:)?[/\\]+(?:Users|home)[/\\]+" + e + rb"(?![A-Za-z0-9._-])", re.I), "local-home", "all"))
        checks.append((re.compile(rb"(?:Users|home)[/\\]+" + e + rb"(?![A-Za-z0-9._-])", re.I), "local-home"))
    for p in v["profiles"]:
        rx = re.compile(PROFILE_CTX + rb"(?P<v>" + re.escape(p.encode("utf-8")) + rb")(?![A-Za-z0-9._-])")
        rules.append((rx, "aws-profile", "group"))
        checks.append((rx, "aws-profile"))
    for name, rx in BUCKET_REFS:
        checks.append((rx, "bucket-reference"))
    for name, rx in ACCOUNT_CONTEXTS:
        checks.append((rx, "account-context-" + name))
    return rules, checks


def redact_bytes(data, rules):
    # Each value becomes a private token first, so a later value can never match inside an earlier
    # placeholder; tokens become <redacted:kind> at the end.
    toks, counts = {}, {}
    for rx, kind, mode in rules:
        t = toks.setdefault(kind, b"\x00\x01RDCT%d\x01\x00" % len(toks))
        hits = [0]

        def repl(m, t=t, mode=mode, hits=hits):
            if mode == "account" and bare_json_number(m.string, m.start(), m.end()):
                return m.group(0)
            hits[0] += 1
            if mode == "group":
                s, e, o = m.start("v"), m.end("v"), m.start()
                return m.group(0)[: s - o] + t + m.group(0)[e - o:]
            return t
        data = rx.sub(repl, data)
        if hits[0]:
            counts[kind] = counts.get(kind, 0) + hits[0]
    for kind, t in toks.items():
        data = data.replace(t, b"<redacted:" + kind.encode("ascii") + b">")
    return data, counts


def leaks(data, checks, arm, cat, ordinal, enc):
    out = []
    for rx, kind in checks:
        m = rx.search(data)
        if m:
            out.append(finding(kind, arm, cat, ordinal, data.count(b"\n", 0, m.start()) + 1, enc == "gzip"))
    return out


def name_leaks(rel, checks, arm, cat, ordinal):
    return [finding(kind, arm, cat, ordinal, where="file-name") for rx, kind in checks if rx.search(rel.encode("utf-8"))]


def kv(p):
    out = {}
    for line in lines_of(p):
        if "=" in line:
            k, v = line.split("=", 1)
            out.setdefault(k, v)
    return out


def prepared(arms, vocab):
    v = discover(arms)
    bad = refused_values(v, vocabulary(vocab))
    if bad:
        fail(3, bad)
    return v, build_rules(v)


def cmd_redact(raw, arms, record, run_id, vocab):
    v, (rules, checks) = prepared(arms, vocab)
    files, problems, scanned, kinds = [], [], 0, set()
    for arm in ARMS:
        if arm not in arms:
            continue
        for ordinal, (rel, p) in enumerate(walk(os.path.join(raw, arm)), 1):
            scanned += 1
            cat = category(arm, rel)
            op = os.path.join(arms[arm], *rel.split("/"))
            staged = read(p)
            if not os.path.isfile(op) or read(op) != staged:
                problems.append(finding("staged-copy-differs", arm, cat, ordinal))
                continue
            data, enc = decoded(staged)
            if data is None:
                problems.append(finding("unverifiable-gzip", arm, cat, ordinal, gz=True))
                continue
            new, counts = redact_bytes(data, rules)
            problems += leaks(new, checks, arm, cat, ordinal, enc) + name_leaks(arm + "/" + rel, checks, arm, cat, ordinal)
            if new == data:
                continue
            out = gzip.compress(new, compresslevel=9, mtime=0) if enc == "gzip" else new
            if enc == "gzip" and gzip.decompress(out) != new:
                problems.append(finding("gzip-roundtrip", arm, cat, ordinal, gz=True))
                continue
            with open(p, "wb") as f:
                f.write(out)
            kinds.update(counts)
            files.append({"path": arm + "/" + rel, "encoding": enc, "originalSha256": sha(staged),
                          "redactedSha256": sha(out), "placeholderKinds": sorted(counts),
                          "replacements": sum(counts.values())})
    if problems:
        fail(3, problems)
    resolved = []
    for arm in ("hadoop", "spark"):
        op, rp = (os.path.join(d, "run-config.resolved.txt") for d in (arms.get(arm, ""), os.path.join(raw, arm)))
        if arm in arms and os.path.isfile(op) and os.path.isfile(rp):
            want = kv(os.path.join(arms[arm], "run-summary.txt")).get("resolvedConfigSha256") or None
            o, r = sha(read(op)), sha(read(rp))
            resolved.append({"arm": arm, "path": arm + "/run-config.resolved.txt", "resolvedConfigSha256": want,
                             "originalSha256": o, "redactedSha256": r,
                             "originalMatchesResolvedConfigSha256": o == want,
                             "redactedMatchesResolvedConfigSha256": r == want})
    rec = {
        "schemaVersion": SCHEMA, "runId": run_id,
        "decision": "WO-15-EA-M2 (human decision): the account ID, bucket names, local paths, home user name, "
                    "and AWS profile name are redacted from every copied evidence file before raw/ is written",
        "placeholderKinds": sorted(kinds),
        "placeholders": {
            "account-id": "the AWS account ID (EXPECTED_ACCOUNT_ID, account=)",
            "bucket-N": "an S3 bucket name; N numbers resolved-value buckets first, then other referenced buckets",
            "local-runs-root": "the local runs root (SCHOLARCHAIN_LOCAL_RUNS_ROOT)",
            "local-evidence-root": "the local evidence root (EVIDENCE_ROOT, evidenceRootUsed, evidenceRoot)",
            "local-path-N": "another local absolute path value",
            "local-home": "a remaining home directory path naming the user",
            "aws-profile": "the AWS CLI profile name",
        },
        "valuesFound": {"accountIds": len(v["accounts"]), "buckets": len(v["buckets"]),
                        "bucketsFromResolvedValues": v["nResolved"], "localPaths": len(v["local"]),
                        "homeUserNames": len(v["users"]), "awsProfileNames": len(v["profiles"])},
        "files": sorted(files, key=lambda f: f["path"]),
        "filesScanned": scanned,
        "resolvedConfig": resolved,
        "failClosed": {"rule": "abort before raw/ is written: the discovered account ID anywhere, a discovered bucket "
                               "name as a token, a local path, home path, or profile left after redaction, an "
                               "unredacted bucket reference, a 12-digit number in an account-ID context, or an "
                               "unreadable gzip file, in this pass or in the final scan of the whole raw/ before "
                               "sealing, refuses the import (exit 2, no run directory, a refusal record under "
                               "refused/); a 12-digit number in no account-ID context (an EMR memory counter) is kept",
                       "accountContextRule": "a 12-digit number in an ARN; after an account, owner, or account-ID key "
                                             "written with spaces, underscores, hyphens, dots, or camel case (key=, key:, "
                                             "quoted, bracketed, flag, or XML attribute); as the content of an XML element "
                                             "named for an account or owner (one nested element allowed) or inside its start "
                                             "tag; as the Value of a Name/Value (or Key/Value) pair whose Name is an account "
                                             "or owner key, in either order, JSON, JSON-escaped, or CLI shorthand; as an IAM "
                                             "principal; in an AWS host name; or in the bucket part of an S3 URI or path-style URL",
                       "accountContextPatterns": {n: rx.pattern.decode("ascii") for n, rx in ACCOUNT_CONTEXTS},
                       "bucketReferencePatterns": {n: rx.pattern.decode("ascii") for n, rx in BUCKET_REFS}},
        "originals": "originalSha256 is of the unredacted bytes of the same path in the evidence root (gzip: of the "
                     "compressed file); those originals stay only in the evidence root, outside the repository. "
                     "Digests recorded inside the evidence (resolvedConfigSha256, configFileSha256, and so on) are "
                     "left as they are and refer to the originals.",
    }
    with open(record, "x", encoding="utf-8", newline="\n") as f:
        json.dump(rec, f, indent=2, sort_keys=True)
        f.write("\n")


def cmd_scan(raw, arms, vocab):
    _v, (_rules, checks) = prepared(arms, vocab)
    problems, ordinals = [], {}
    for rel, p in walk(raw):
        seg = rel.split("/", 1)
        arm, sub = (seg[0], seg[1]) if len(seg) == 2 and seg[0] in ARMS else ("record", rel)
        ordinals[arm] = ordinals.get(arm, 0) + 1
        cat = category(arm, sub)
        data, enc = decoded(read(p))
        if data is None:
            problems.append(finding("unverifiable-gzip", arm, cat, ordinals[arm], gz=True))
            continue
        problems += leaks(data, checks, arm, cat, ordinals[arm], enc) + name_leaks(rel, checks, arm, cat, ordinals[arm])
    if problems:
        fail(3, problems)


def main(argv):
    global FINDINGS
    if len(argv) < 2 or argv[1] not in ("redact", "scan"):
        fail(2, [finding("usage")])
    mode, raw, run_id, record, arms, vocab, i = argv[1], None, None, None, {}, [], 2
    while i < len(argv):
        a = argv[i]
        if a == "--arm" and i + 2 < len(argv) and argv[i + 1] in ARMS:
            arms[argv[i + 1]] = argv[i + 2]
            i += 3
        elif a in ("--raw", "--run-id", "--record", "--vocab", "--findings") and i + 1 < len(argv):
            if a == "--raw":
                raw = argv[i + 1]
            elif a == "--run-id":
                run_id = argv[i + 1]
            elif a == "--vocab":
                vocab.append(argv[i + 1])
            elif a == "--findings":
                FINDINGS = argv[i + 1]
            else:
                record = argv[i + 1]
            i += 2
        else:
            fail(2, [finding("usage-bad-argument")])
    if not raw or not os.path.isdir(raw) or any(not os.path.isdir(d) for d in arms.values()):
        fail(2, [finding("usage-missing-directory")])
    if mode == "redact":
        if not record or not run_id:
            fail(2, [finding("usage-redact-needs-record-and-run-id")])
        cmd_redact(raw, arms, record, run_id, vocab)
    else:
        cmd_scan(raw, arms, vocab)


if __name__ == "__main__":
    try:
        main(sys.argv)
    except SystemExit:
        raise
    except Exception as e:  # never echo file content; the type is enough to locate the defect
        sys.stderr.write("redactor: internal error %s\n" % type(e).__name__)
        fail(2, [finding("internal-error")])
PY
}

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
h_stamp=none s_stamp=none
[ -z "$hadoop" ] || h_stamp="$(stamp_of "$hadoop" hadoop)"
[ -z "$spark" ] || s_stamp="$(stamp_of "$spark" spark)"
first="$(printf '%s\n%s\n' "$h_stamp" "$s_stamp" | grep -v '^none$' | LC_ALL=C sort | head -n 1 || true)"
[ -n "$first" ] || first="$(date -u +%Y%m%dT%H%M%SZ)"
h12="$(printf '%s\n%s\n%s\n%s\n' "$RECORD_SCHEMA" "$manifest_sha" "$h_stamp" "$s_stamp" | sha256sum | cut -c1-12)"
run_id="$EXP_ID.$first.$h12"
run_dir="$repo/experiments/$EXP_ID/runs/$run_id"
[ ! -e "$run_dir" ] || die "run directory already exists: experiments/$EXP_ID/runs/$run_id (evidence already imported)"

# ------------------------------------------------------------------ 3 copy into private staging
# raw/ is assembled, redacted, checked, recorded, scanned, and summed under $work; the repository
# gets it only in step 6, so a refusal leaves no run directory and no unredacted byte in experiments/.
work="$(mktemp -d)"
# write_minimal_refusal <exit code>: the minimal refusal record (header, REFUSAL RECORD). Bash
# builtins only (printf and its %()T clock), plus mkdir and chmod, so that a broken jq, date, or
# sha256sum cannot prevent it. Every field is a fixed token or is checked against a fixed pattern.
write_minimal_refusal() {
  local TZ=UTC0 dir="$repo/experiments/$EXP_ID/refused" stamp at f n=0 rid hs ss ms hd st rk line
  printf -v stamp '%(%Y%m%dT%H%M%SZ)T' -1 2> /dev/null || return 1
  printf -v at '%(%Y-%m-%dT%H:%M:%SZ)T' -1 2> /dev/null || return 1
  [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || return 1
  rid="$EXP_ID.unknown"; [[ "$run_id" =~ ^exp-a-pipeline-baseline\.[0-9]{8}T[0-9]{6}Z\.[0-9a-f]{12}$ ]] && rid="$run_id"
  hs=invalid; [[ "$h_stamp" =~ ^([0-9]{8}T[0-9]{6}Z|none)$ ]] && hs="$h_stamp"
  ss=invalid; [[ "$s_stamp" =~ ^([0-9]{8}T[0-9]{6}Z|none)$ ]] && ss="$s_stamp"
  ms=invalid; [[ "$manifest_sha" =~ ^[0-9a-f]{64}$ ]] && ms="$manifest_sha"
  hd=invalid; [[ "$head_sha" =~ ^[0-9a-f]{40,64}$ ]] && hd="$head_sha"
  st=invalid; [[ "$stage" =~ ^(copy|redact|checks|record|scan|seal|write-run)$ ]] && st="$stage"
  rk=invalid
  [[ "$reason_kind" =~ ^(redaction-fail-closed|redaction-error|refused-after-evidence-read|aborted-after-evidence-read|raw-copy-unverified)$ ]] && rk="$reason_kind"
  line=null; [[ "$err_line" =~ ^[0-9]{1,6}$ ]] && line="$err_line"
  [[ "$1" =~ ^[0-9]{1,3}$ ]] || return 1
  [ -d "$dir" ] || mkdir -p -- "$dir" 2> /dev/null || return 1
  f="$dir/$rid.refused-$stamp.json"
  while [ -e "$f" ]; do n=$((n + 1)); f="$dir/$rid.refused-$stamp-$n.json"; done
  if ! (set -o noclobber; {
    printf '{\n  "approvalVerified": %s,\n  "attempts": {\n    "hadoop": "%s",\n    "spark": "%s"\n  },\n' \
      "$([ "$approval_verified" = true ] && echo true || echo false)" "$hs" "$ss"
    printf '  "experimentId": "%s",\n  "exitCode": %s,\n  "headShaAtImport": "%s",\n' "$EXP_ID" "$1" "$hd"
    printf '  "manifest": {\n    "path": "%s",\n    "sha256": "%s"\n  },\n' "$M_REL" "$ms"
    printf '  "metricsDirGiven": %s,\n  "note": "%s",\n  "notesGiven": %s,\n  "phase": "phase-%s",\n' \
      "$([ -n "$metrics" ] && echo true || echo false)" \
      "No run directory was created unless stage is write-run. This minimal record holds no value, path, evidence file name, or finding detail; it was written because the import stopped after the evidence was read and no full refusal record was written. Fix the cause, import the attempt again, and commit this file with the phase evidence." \
      "${#notes[@]}" "$phase"
    printf '  "reasonKind": "%s",\n  "recordForm": "minimal",\n  "refusedAt": "%s",\n  "runIdCandidate": "%s",\n' "$rk" "$at" "$rid"
    printf '  "schemaVersion": "%s",\n  "scriptLine": %s,\n  "stage": "%s"\n}\n' "$REFUSAL_SCHEMA" "$line" "$st"
  } > "$f") 2> /dev/null; then
    return 1 # nothing is deleted: a partial file, if any, stays for the operator to see
  fi
  chmod a-w -- "$f" 2> /dev/null || true
  printf 'refusal record (minimal): experiments/%s/refused/%s\n' "$EXP_ID" "${f##*/}" >&2
}
# on_exit: from step 3 on, every non-zero exit leaves a refusal record or exits 4 (header).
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
write_redactor "$work/redactor.py"
redactor_args=(--raw "$RAW" --run-id "$run_id" --findings "$work/findings.jsonl")
[ -z "$hadoop" ] || redactor_args+=(--arm hadoop "$hadoop")
[ -z "$spark" ] || redactor_args+=(--arm spark "$spark")
[ -z "$metrics" ] || redactor_args+=(--arm metrics "$metrics")
for v in "$M" "$repo"/experiments/_contract/schema/*.json "$script_path"; do [ ! -f "$v" ] || redactor_args+=(--vocab "$v"); done
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
# write_refusal <stage> <redactor exit code>: the full, value-free record of a fail-closed
# refusal (header, REFUSAL RECORD). Every finding field is re-validated against a fixed pattern
# here, so nothing but kinds, categories, ordinals, and line numbers can reach the file. The record
# is built in the private staging directory first and then copied create-only, so a jq failure
# never leaves a half-written file under refused/. Called only as a condition (errexit is off
# inside): returns 1 on any failure, and the EXIT trap then writes the minimal record.
write_refusal() {
  local dir="$repo/experiments/$EXP_ID/refused" stamp at selfsha f n=0 reason=redaction-fail-closed
  [ "$2" = 3 ] || reason=redaction-error
  stamp="$(date -u +%Y%m%dT%H%M%SZ)" && [[ "$stamp" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || return 1
  at="$(now)" && [[ "$at" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || return 1
  selfsha="$(sha256sum "$script_path" | cut -c1-64)" && [[ "$selfsha" =~ ^[0-9a-f]{64}$ ]] || return 1
  [ -f "$work/findings.jsonl" ] || : >| "$work/findings.jsonl" || return 1
  rm -f -- "$work/refusal.json" # staging only
  jq -S -n --arg schema "$REFUSAL_SCHEMA" --arg eid "$EXP_ID" --arg rid "$run_id" \
    --arg at "$at" --arg reason "$reason" --arg stage "$1" --argjson rc "$2" \
    --arg hstamp "$h_stamp" --arg sstamp "$s_stamp" --argjson metrics "$([ -n "$metrics" ] && echo true || echo false)" \
    --argjson nnotes "${#notes[@]}" --arg mpath "$M_REL" --arg msha "$manifest_sha" --arg head "$head_sha" \
    --argjson verified "$approval_verified" --arg phase "phase-$phase" \
    --arg selfsha "$selfsha" --slurpfile f "$work/findings.jsonl" '
      def tok($re): if type == "string" and test($re) then . else "invalid" end;
      def int: if type == "number" then floor else null end;
      ($f | map(select(type == "object") | {
          kind: (.kind | tok("^[a-z0-9-]{1,48}$")),
          arm: (if .arm == null then null else (.arm | tok("^(hadoop|spark|metrics|record)$")) end),
          category: (if .category == null then null else (.category | tok("^[A-Za-z0-9 ._-]{1,48}$")) end),
          fileOrdinal: (.fileOrdinal | int), line: (.line | int), gzip: (.gzip == true),
          where: (.where | tok("^(content|file-name)$"))})) as $all |
      {schemaVersion: $schema, recordForm: "full", experimentId: $eid, runIdCandidate: $rid, refusedAt: $at, reasonKind: $reason,
       stage: $stage, redactorExitCode: $rc, attempts: {hadoop: $hstamp, spark: $sstamp},
       metricsDirGiven: $metrics, notesGiven: $nnotes, phase: $phase,
       manifest: {path: $mpath, sha256: $msha}, headShaAtImport: $head, approvalVerified: $verified,
       importScriptSha256: $selfsha, findingsTotal: ($all | length), findings: ($all | .[:200]),
       note: "No run directory was created. Values, local paths, and evidence file names are never recorded; categories and file ordinals (byte order within the arm) locate each finding. The evidence stays in the evidence root; import the attempt again once the redaction rule covers it. Commit this file with the phase evidence."}' > "$work/refusal.json" 2> /dev/null || return 1
  jq -e '.schemaVersion and .findings' "$work/refusal.json" > /dev/null 2>&1 || return 1
  { [ -d "$dir" ] || mkdir -p -- "$dir"; } 2> /dev/null || return 1
  f="$dir/$run_id.refused-$stamp.json"
  while [ -e "$f" ]; do n=$((n + 1)); f="$dir/$run_id.refused-$stamp-$n.json"; done
  (set -o noclobber; cat -- "$work/refusal.json" > "$f") 2> /dev/null || return 1
  cmp -s -- "$work/refusal.json" "$f" || return 1 # a short write leaves the file; the minimal record follows
  chmod a-w -- "$f" 2> /dev/null || true
  printf 'refusal record: experiments/%s/refused/%s\n' "$EXP_ID" "${f##*/}" >&2
}
run_redactor() { # <mode> [--record <file>]; refuses (exit 2) on a leak or an internal error
  local err rc=0
  stage="$1"
  : >| "$work/findings.jsonl"
  err="$(python3 -I "$work/redactor.py" "$1" "${redactor_args[@]}" "${@:2}" 2>&1 > /dev/null)" || rc=$?
  [ "$rc" = 0 ] && return 0
  reason_kind=redaction-fail-closed; [ "$rc" = 3 ] || reason_kind=redaction-error
  printf '%s\n' "$err" | sed 's/^/    /' >&2 || true
  if write_refusal "$1" "$rc"; then refusal_written=1; else printf 'WARNING: the full refusal record could not be written; writing the minimal record\n' >&2; fi
  die "redaction $1 failed closed (exit $rc; see above; values, paths, and evidence file names are never shown); no run directory was created. The evidence stays in the evidence root; extend the redaction rule and import again."
}
: > "$work/checks.jsonl"
: > "$work/failures.jsonl"
failure() { jq -nc --arg at "$(now)" --arg s "$1" --arg m "${2:0:2000}" '{at: $at, step: $s, message: $m}' >> "$work/failures.jsonl"; }
check() { # <name> <passed true|false> <detail>
  jq -nc --arg n "$1" --argjson p "$2" --arg d "${3:0:2000}" '{name: $n, passed: $p, detail: $d}' >> "$work/checks.jsonl"
  [ "$2" = true ] || failure "CHECK" "$1: $3"
}
for n in "${notes[@]}"; do failure "NOTE" "$n"; done
[ -n "$hadoop" ] && cp -R -- "$hadoop" "$RAW/hadoop" 2> /dev/null || failure "COPY" "no Hadoop attempt was imported"
[ -n "$spark" ] && cp -R -- "$spark" "$RAW/spark" 2> /dev/null || failure "COPY" "no Spark attempt was imported"
: > "$work/limitations.jsonl"
# CloudWatch is secondary evidence (the measurements come from the pipeline counters and step
# records), so its absence is a recorded limitation, not a failure.
[ -n "$metrics" ] && cp -R -- "$metrics" "$RAW/metrics" 2> /dev/null ||
  jq -nc '"no CloudWatch metrics export was imported (archive-evidence.sh --gather --metrics-cluster-id <cluster ID> with a metric window, then --metrics-dir); emrClusterMetrics is absent for this run"' >> "$work/limitations.jsonl"
if [ -n "$metrics" ] && [ -z "$(find "$metrics" -type f -name 'AWS_ElasticMapReduce.JobFlowId-j-*.data-*.json' -print -quit 2> /dev/null)" ]; then
  jq -nc '"the metrics export holds no AWS/ElasticMapReduce JobFlowId data file; it was not gathered with --metrics-cluster-id, or CloudWatch listed no metric for the cluster"' >> "$work/limitations.jsonl"
fi
cp -- "$M" "$RAW/manifest.json"
cp -- "$repo/experiments/$EXP_ID/expected-inputs.tsv" "$RAW/expected-inputs.tsv"

# ------------------------------------------------------------------ 3a redaction (fail closed)
run_redactor redact --record "$RAW/redaction-record.json"
check "redaction" true "$(jq -r '"\(.files | length) staged files redacted, \(.filesScanned) scanned; placeholder kinds: \(.placeholderKinds | join(", ") | if . == "" then "none" else . end); record raw/redaction-record.json"' "$RAW/redaction-record.json")"

# ------------------------------------------------------------------ 4 checks
stage=checks
kv() { [ -f "$1" ] || return 0; sed -n "s/^$2=//p" "$1" | head -n 1; } # <run-summary.txt> <key>; empty when absent
lim() { jq -r --arg k "$1" '.limits[$k]' "$M"; }
pin_of() { jq -r --arg s "$1" '[.dataset.inputs[] | select(.source == $s) | .sha256 // empty] | .[0] // ""' "$M"; } # <repo:path>
readonly SPARK_JOB_CONF_REL='modules/spark/src/main/resources/config/spark-emr-exp-a.conf'
readonly SPARK_EXPORT_RUN='run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9'
readonly SPARK_ER_DECISIONS='er-exp-a-20261121T223026Z/decisions-run'
readonly SPARK_BENCHMARKS='benchmarks-exp-a-20261121T231441Z/benchmarks.jsonl'
# Spark input tree digests (sc_collect_tree in scripts/lib/pipeline-common.sh), recorded at the
# human gate for the lineage above. The manifest's success criterion names the same values (the
# schema has no field for local trees); test-tools.sh checks that the two agree (WO-15-EA-M4-R1).
readonly SPARK_TREE_HADOOP_EXPORT='23647dde871e78a40e05f62b8c5207cccc9227b3fb4d503aa9ca641d5761667f'
readonly SPARK_TREE_ER_DECISIONS='31f0e6a1355016cd03e2889730f4271b8025dfdec5dcc99321e81a1a1b963aac'
readonly SPARK_TREE_BENCHMARKS='50c1703e961d47bcf944c694e2cf775be4a4290686b0bb05e07d007be60e6f97'
max_wall="$(jq -r .workload.maxWallMinutes "$M")"
mapfile -t cfg_paths < <(jq -r '.workload.runConfigPaths[]' "$M")
cluster_ids=() cluster_profiles=() cluster_by_arm=() arm_max=() cost_sum=0 step_rows='[]'
for arm in hadoop spark; do
  d="$RAW/$arm" # redacted staged copy (what raw/ will hold)
  idx=0; o="$hadoop"; [ "$arm" = hadoop ] || { idx=1; o="$spark"; } # o: the ORIGINAL attempt directory
  [ -d "$d" ] || continue
  s="$d/run-summary.txt"
  if [ ! -f "$s" ]; then check "$arm.summary-present" false "run-summary.txt missing (the attempt ended before SUMMARY)"; continue; fi
  check "$arm.summary-present" true "run-summary.txt present"
  want_schema=scholarchain-emr-smoke-run-v1; [ "$arm" = hadoop ] || want_schema=scholarchain-emr-spark-run-v1
  [ "$(kv "$s" schema)" = "$want_schema" ] && check "$arm.summary-schema" true "$want_schema" ||
    check "$arm.summary-schema" false "schema is '$(kv "$s" schema)', expected $want_schema"
  # run configuration: committed bytes and recorded checksum (of the original file in the evidence root)
  cfg_rel="${cfg_paths[$idx]:-}"
  if [ -n "$cfg_rel" ] && [ -f "$o/run-config.conf" ] && git -C "$repo" show "HEAD:$cfg_rel" > "$work/$arm.conf" 2>/dev/null; then
    cmp -s "$work/$arm.conf" "$o/run-config.conf" && check "$arm.config-committed" true "run-config.conf equals HEAD:$cfg_rel" ||
      check "$arm.config-committed" false "run-config.conf differs from HEAD:$cfg_rel"
  else
    check "$arm.config-committed" false "run-config.conf or HEAD:$cfg_rel missing"
  fi
  got=''; [ ! -f "$o/run-config.conf" ] || got="$(sha256sum "$o/run-config.conf" | cut -c1-64)"
  [ -n "$got" ] && [ "$got" = "$(kv "$s" configFileSha256)" ] && check "$arm.config-sha256" true "$got" ||
    check "$arm.config-sha256" false "sha256 of run-config.conf '$got' vs configFileSha256 '$(kv "$s" configFileSha256)'"
  pin="$(pin_of "repo:$cfg_rel")"
  [ -n "$got" ] && [ "$got" = "$pin" ] && check "$arm.config-pinned" true "sha256 equals the manifest pin for $cfg_rel" ||
    check "$arm.config-pinned" false "sha256 of run-config.conf '$got' vs manifest pin '$pin' for $cfg_rel"
  # resolved values (second approval): the ORIGINAL run-config.resolved.txt in the evidence root
  # hashes to resolvedConfigSha256 and to the resolvedSha256 line of run-config.env.txt (the redacted
  # copy in raw/ cannot; redaction-record.json records both digests); its EMR_CLUSTER_ID is the
  # summary's clusterId (cluster IDs are not redacted).
  rsum="$(kv "$s" resolvedConfigSha256)"
  if [ -f "$o/run-config.resolved.txt" ] && [ -f "$o/run-config.env.txt" ]; then
    rgot="$(sha256sum "$o/run-config.resolved.txt" | cut -c1-64)"; renv="$(kv "$o/run-config.env.txt" resolvedSha256)"
    [ "$rgot" = "$rsum" ] && [ "$rgot" = "$renv" ] && check "$arm.resolved-sha256" true "$rgot (original run-config.resolved.txt in the evidence root; raw/ holds the redacted copy)" ||
      check "$arm.resolved-sha256" false "sha256 of the original run-config.resolved.txt '$rgot' vs resolvedConfigSha256 '$rsum' vs run-config.env.txt resolvedSha256 '$renv'"
    rcl="$(kv "$d/run-config.resolved.txt" EMR_CLUSTER_ID)"
    [ -n "$rcl" ] && [ "$rcl" = "$(kv "$s" clusterId)" ] && check "$arm.resolved-cluster" true "EMR_CLUSTER_ID=$rcl equals clusterId" ||
      check "$arm.resolved-cluster" false "run-config.resolved.txt EMR_CLUSTER_ID '$rcl' vs clusterId '$(kv "$s" clusterId)' (the cluster must be passed with --cluster-id)"
  else
    check "$arm.resolved-sha256" false "run-config.resolved.txt or run-config.env.txt missing"
  fi
  if [ "$arm" = spark ]; then
    jpin="$(pin_of "repo:$SPARK_JOB_CONF_REL")"; jgot=''
    [ ! -f "$o/job-config.conf" ] || jgot="$(sha256sum "$o/job-config.conf" | cut -c1-64)"
    [ -n "$jgot" ] && [ "$jgot" = "$jpin" ] && [ "$jgot" = "$(kv "$s" jobConfigSha256)" ] && check "spark.job-config-pinned" true "$jgot" ||
      check "spark.job-config-pinned" false "sha256 of job-config.conf '$jgot' vs manifest pin '$jpin' vs jobConfigSha256 '$(kv "$s" jobConfigSha256)'"
    # One lineage (human decision, WO-15-EA-L1/M4): the J09 export of the Hadoop arm's EMR run
    # e7ca4a95 (downloaded), the er-v2 decisions computed locally from that run, and the benchmarks
    # remapped to them (WO-15-EA-S4). Values from the resolved list (the redacted copy: only the
    # local runs root is replaced, so the path suffixes compared here are unchanged). An attempt on
    # the earlier pairing (77cece8b export, er-repair decisions, chunk C benchmarks) fails this check.
    rv() { kv "$d/run-config.resolved.txt" "$1"; }
    pair_ok=true
    case "$(rv SPARK_LOCAL_HADOOP_EXPORT)" in */"$SPARK_EXPORT_RUN"/output/j09-graph-candidate-export/*) ;; *) pair_ok=false ;; esac
    case "$(rv SPARK_LOCAL_ER_DECISIONS)" in */"$SPARK_ER_DECISIONS") ;; *) pair_ok=false ;; esac
    case "$(rv SPARK_PATH_BENCHMARKS)" in */"$SPARK_BENCHMARKS") ;; *) pair_ok=false ;; esac
    check "spark.input-pairing" "$pair_ok" "export $SPARK_EXPORT_RUN, decisions $SPARK_ER_DECISIONS, benchmarks $SPARK_BENCHMARKS (resolved list)"
    # The recorded tree digests must equal the gate-recorded pins exactly (WO-15-EA-M4-R1).
    trees_ok=true trees_detail=''
    for kp in "hadoopExportTree:$SPARK_TREE_HADOOP_EXPORT" "erDecisionsTree:$SPARK_TREE_ER_DECISIONS" \
              "pathBenchmarksTree:$SPARK_TREE_BENCHMARKS"; do
      k="${kp%%:*}" want_tree="${kp#*:}" got_tree="$(kv "$s" "${kp%%:*}")"
      if [ "$got_tree" = "$want_tree" ]; then trees_detail+="$k=$got_tree (pinned) "
      else trees_ok=false; trees_detail+="$k='$got_tree' != pin $want_tree "; fi
    done
    check "spark.input-trees" "$trees_ok" "${trees_detail% }"
  fi
  # state, timeout, interruption
  st="$(kv "$s" pipelineStepState)"
  [ "$st" = COMPLETED ] && check "$arm.step-state" true "$st" || check "$arm.step-state" false "pipelineStepState=$st"
  [ "$(kv "$s" timedOut)" = 0 ] && check "$arm.not-timed-out" true "timedOut=0" || check "$arm.not-timed-out" false "timedOut=$(kv "$s" timedOut)"
  [ "$(kv "$s" interrupted)" = 0 ] && check "$arm.not-interrupted" true "interrupted=0" || check "$arm.not-interrupted" false "interrupted=$(kv "$s" interrupted)"
  # A COMPLETED Spark attempt names exactly one new run directory (runs-new.txt, written by
  # run-bounded-pipeline.sh COLLECT) and has its reports/summary.json; with 0 or 2+ new directories
  # the run script copies no report (manifest success criterion 2).
  if [ "$arm" = spark ] && [ "$st" = COMPLETED ]; then
    n_new=0 n_bad=0 sj=no
    if [ -f "$d/runs-new.txt" ]; then
      n_new="$(sed '/^$/d' "$d/runs-new.txt" | wc -l | tr -d ' ')"
      n_bad="$(sed '/^$/d' "$d/runs-new.txt" | grep -cvE '^run_id=run-v1-[0-9a-f]{64}$' || true)"
    fi
    jq -e 'type == "object"' "$d/reports/summary.json" > /dev/null 2>&1 && sj=yes
    [ "$n_new" = 1 ] && [ "$n_bad" = 0 ] && [ "$sj" = yes ] &&
      check "spark.run-directory" true "one new run directory (runs-new.txt) and reports/summary.json" ||
      check "spark.run-directory" false "new Spark run directories in runs-new.txt: $n_new (expected 1; malformed lines: $n_bad); reports/summary.json readable: $sj"
  fi
  # capacity
  inst="$(kv "$s" instances)"
  [[ "$inst" =~ ^[0-9]+$ ]] && [ "$inst" -le "$(lim emrMaxCapacityUnits)" ] && check "$arm.capacity" true "instances=$inst" ||
    check "$arm.capacity" false "instances='$inst' vs emrMaxCapacityUnits=$(lim emrMaxCapacityUnits)"
  # cluster profile (human decision WO-15-EA-M4-R1, "Two clusters"): the arms may run on different
  # clusters, but each cluster must match the profile pinned in the arm's run configuration (the
  # ORIGINAL run-config.conf, byte-checked against HEAD and its manifest pin above): the recorded
  # release equals EMR_RELEASE_LABEL and the recorded instance count is at most EMR_MAX_INSTANCES.
  # run-summary.txt records no instance type; run-bounded-pipeline.sh CLUSTER-VERIFY refuses any type
  # outside EMR_ALLOWED_INSTANCE_TYPES before submission, so the type here is the pinned value.
  p_rel="$(kv "$o/run-config.conf" EMR_RELEASE_LABEL)"; p_types="$(kv "$o/run-config.conf" EMR_ALLOWED_INSTANCE_TYPES)"
  p_max="$(kv "$o/run-config.conf" EMR_MAX_INSTANCES)"; c_rel="$(kv "$s" release)"; c_id="$(kv "$s" clusterId)"
  if [ -n "$p_rel" ] && [ -n "$p_types" ] && [[ "$p_max" =~ ^[0-9]+$ ]] && [ "$c_rel" = "$p_rel" ] &&
     [[ "$inst" =~ ^[0-9]+$ ]] && [ "$inst" -le "$p_max" ]; then
    check "$arm.cluster-profile" true "cluster $c_id: release $c_rel, instances $inst <= EMR_MAX_INSTANCES $p_max, allowed types $p_types (pinned; enforced by CLUSTER-VERIFY, not recorded)"
  else
    check "$arm.cluster-profile" false "cluster '$c_id': release '$c_rel' vs EMR_RELEASE_LABEL '$p_rel', instances '$inst' vs EMR_MAX_INSTANCES '$p_max', EMR_ALLOWED_INSTANCE_TYPES '$p_types'"
  fi
  # Cross-arm consistency covers release and instance types only. EMR_MAX_INSTANCES is a per-arm
  # bound, checked above against that arm's own pinned configuration (human decision WO-16-E3: the
  # Spark arm may pin a higher maximum for the course cluster's Spot task group).
  cluster_profiles+=("$p_rel|$p_types")
  arm_max+=("$arm=$p_max")
  cluster_by_arm+=("$arm=$c_id")
  cluster_ids+=("$c_id")
  c="$(kv "$s" costEstimateUsd)"
  [[ "$c" =~ ^[0-9]+(\.[0-9]+)?$ ]] && cost_sum="$(awk -v a="$cost_sum" -v b="$c" 'BEGIN { printf "%.2f", a + b }')" ||
    failure "COST" "$arm costEstimateUsd unreadable: '$c'"
  # code: the run's HEAD must satisfy the commit rule against code.commitSha.
  # gitSha comes from the evidence (untrusted), so it reaches git only after it is 40 lowercase hex
  # AND resolves to a commit; code.commitSha gets the same treatment (WO-15-EA-M4-R4). Every git
  # call ends option parsing (--end-of-options) and diff ends revisions with '--', so neither value
  # can become an option (--output=...) or a pathspec. The failed detail records WHY, computed with
  # git at import time (WO-15-EA-M4-R2): whether gitSha descends from code.commitSha, and every path
  # that differs outside the allowed prefixes (plus any experiments/_contract/ path); derive.py
  # quotes this list.
  run_git="$(kv "$s" gitSha)"; want="$(jq -r .code.commitSha "$M")"
  commit_failed() { # <descends> <drifted paths>
    check "$arm.commit" false "gitSha '${run_git:0:64}' does not satisfy the commit rule against code.commitSha ${want:0:64}; descends: $1; drifted paths: $2"
  }
  if ! [[ "$run_git" =~ ^[0-9a-f]{40}$ ]]; then
    commit_failed no 'unavailable (gitSha is not a 40-hex commit)'
  elif ! [[ "$want" =~ ^[0-9a-f]{40}$ ]]; then
    commit_failed no 'unavailable (code.commitSha is not a 40-hex commit)'
  elif [ "$run_git" = "$want" ]; then
    check "$arm.commit" true "gitSha equals code.commitSha"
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
        check "$arm.commit" true "gitSha $run_git descends from code.commitSha with only experiment or evidence changes"
      else
        commit_failed "$desc" "${drift:-none}"
      fi
    else
      commit_failed "$desc" 'unavailable (git diff failed)'
    fi
  fi
  # step records: timeline durations
  for f in "$d"/steps/*.json; do
    [ -f "$f" ] || { check "$arm.step-records" false "no steps/*.json"; break; }
    row="$(jq -c --arg arm "$arm" '.Step | {arm: $arm, id: .Id, name: .Name, state: .Status.State,
      start: (.Status.Timeline.StartDateTime // null), end: (.Status.Timeline.EndDateTime // null),
      failure: (.Status.FailureDetails // null)}' "$f" 2>/dev/null)" || { failure "STEPS" "unreadable step record $(basename "$f")"; continue; }
    st0="$(jq -r .start <<< "$row")"; en0="$(jq -r .end <<< "$row")"; dur=null
    if [ "$st0" != null ] && [ "$en0" != null ]; then
      # Plain assignments, so a date failure stops the import under set -e (and the EXIT trap records
      # it); inside $(( )) it would be an arithmetic syntax error, which skips the arm's remaining
      # checks without stopping (WO-15-EA-M4).
      t_end="$(date -u -d "$en0" +%s)"; t_start="$(date -u -d "$st0" +%s)"
      [[ "$t_end" =~ ^-?[0-9]+$ && "$t_start" =~ ^-?[0-9]+$ ]] || { err_line=$LINENO; false; }
      dur=$((t_end - t_start))
      [ "$dur" -le $((max_wall * 60)) ] || failure "DURATION" "$arm step $(jq -r .id <<< "$row") took ${dur}s, above maxWallMinutes=$max_wall"
      st0="$(date -u -d "$st0" +%Y-%m-%dT%H:%M:%SZ)"; en0="$(date -u -d "$en0" +%Y-%m-%dT%H:%M:%SZ)"
    fi
    [ "$(jq -r .state <<< "$row")" = COMPLETED ] || failure "STEPS" "$arm step $(jq -r .id <<< "$row") ended $(jq -r .state <<< "$row")"
    step_rows="$(jq -c --argjson r "$row" --arg s "$st0" --arg e "$en0" --argjson dur "$dur" \
      '. + [$r + {startUtc: (if $s == "null" then null else $s end), endUtc: (if $e == "null" then null else $e end), durationSeconds: $dur}]' <<< "$step_rows")"
  done
done
# pinned inputs (Hadoop arm only)
if [ -f "$RAW/hadoop/input-manifest.txt" ]; then
  while IFS=$'\t' read -r p sha bytes _ref; do
    case "$p" in '#'* | path | '') continue ;; esac
    line="$(awk -v p="$p" '$4 == p { print $1 " " $2 }' "$RAW/hadoop/input-manifest.txt")"
    if [ -z "$line" ]; then check "input:$p" false "not in input-manifest.txt"; continue; fi
    gsha="${line%% *}"; gbytes="${line##* }"
    if [ "$gsha" = "$sha" ] && { [ "$bytes" = - ] || [ "$bytes" = "$gbytes" ]; }; then check "input:$p" true "sha256 and bytes match"
    else check "input:$p" false "got sha256 $gsha bytes $gbytes, expected $sha bytes $bytes"; fi
  done < "$RAW/expected-inputs.tsv"
fi
# Clusters (human decision WO-15-EA-M4-R1, "Two clusters"): no one-cluster requirement. When both
# arms are present their pinned release and instance types must agree (check
# cluster-profile-consistent); EMR_MAX_INSTANCES is per arm and is not compared across arms
# (WO-16-E3). Separate clusters are recorded as a limitation, never as a failure. Cluster IDs are
# kept in clusterIds.
uniq_clusters="$(printf '%s\n' "${cluster_ids[@]:-}" | sed '/^$/d' | LC_ALL=C sort -u)"
if [ "${#cluster_profiles[@]}" -ge 2 ]; then
  n_prof="$(printf '%s\n' "${cluster_profiles[@]}" | LC_ALL=C sort -u | wc -l | tr -d ' ')"
  [ "$n_prof" = 1 ] && check "cluster-profile-consistent" true "both arms pin release|types ${cluster_profiles[0]}; max instances per arm, each checked against its own pin: ${arm_max[*]}" ||
    check "cluster-profile-consistent" false "pinned release|types differ between the arms: $(printf '%s; ' "${cluster_profiles[@]}")"
fi
n_clusters="$(printf '%s\n' "$uniq_clusters" | sed '/^$/d' | wc -l | tr -d ' ')"
if [ "$n_clusters" -gt 1 ]; then
  jq -nc --arg c "$(printf '%s ' "${cluster_by_arm[@]}")" \
    '"the arms ran on separate EMR clusters (\($c | rtrimstr(" "))), each checked against its pinned profile (checks <arm>.cluster-profile and cluster-profile-consistent); cluster-level metrics and idle time are per cluster"' \
    >> "$work/limitations.jsonl"
fi
# A JobFlowId metrics export that has no data file for a recorded cluster covers only the others.
if [ -d "$RAW/metrics" ] && [ -n "$(find "$RAW/metrics" -type f -name 'AWS_ElasticMapReduce.JobFlowId-j-*.data-*.json' -print -quit 2> /dev/null)" ]; then
  while IFS= read -r cid; do
    [ -n "$cid" ] || continue
    [ -n "$(find "$RAW/metrics" -type f -name "AWS_ElasticMapReduce.JobFlowId-$cid.data-*.json" -print -quit 2> /dev/null)" ] ||
      jq -nc --arg c "$cid" '"the metrics export holds no AWS/ElasticMapReduce JobFlowId data file for cluster \($c); emrClusterMetrics does not cover the arm that ran on it"' >> "$work/limitations.jsonl"
  done <<< "$uniq_clusters"
fi
awk -v a="$cost_sum" -v b="$(lim costBoundUsd)" 'BEGIN { exit !(a + 0 <= b + 0) }' && check "cost-bound" true "estimate sum $cost_sum <= $(lim costBoundUsd)" ||
  check "cost-bound" false "estimate sum $cost_sum > costBoundUsd $(lim costBoundUsd)"

# ------------------------------------------------------------------ 5 record and seal
stage=record
completed="$(jq '[.[] | select(.state == "COMPLETED")] | length' <<< "$step_rows")"
if [ ! -s "$work/failures.jsonl" ]; then outcome=succeeded
elif [ "$completed" -gt 0 ]; then outcome=partial
else outcome=failed; fi
started="$(jq -r '[.[] | .startUtc | select(. != null)] | sort | .[0] // "unknown"' <<< "$step_rows")"
ended="$(jq -r '[.[] | .endUtc | select(. != null)] | sort | .[-1] // "unknown"' <<< "$step_rows")"
region="$(kv "$RAW/hadoop/run-summary.txt" region)"; [ -n "$region" ] || region="$(kv "$RAW/spark/run-summary.txt" region)"
set -o noclobber
jq -S -n --arg schema "$RECORD_SCHEMA" --arg rid "$run_id" --arg eid "$EXP_ID" --slurpfile m "$M" \
  --arg mpath "$M_REL" --arg msha "$manifest_sha" --arg phase "phase-$phase" --arg gate "$gate_rel" --arg blob "$gate_blob" \
  --argjson verified "$approval_verified" --arg head "$head_sha" --arg region "${region:-unknown}" \
  --arg clusters "$uniq_clusters" --arg started "$started" --arg ended "$ended" --arg outcome "$outcome" \
  --arg hstamp "$h_stamp" --arg sstamp "$s_stamp" --arg cost "$cost_sum" --arg imported "$(now)" \
  --argjson steps "$step_rows" --slurpfile checks "$work/checks.jsonl" --slurpfile failures "$work/failures.jsonl" \
  --slurpfile limitations "$work/limitations.jsonl" \
  --arg vbash "${BASH_VERSINFO[0]}.${BASH_VERSINFO[1]}" --arg vjq "$(jq --version)" \
  --arg vpy "$(python3 -I -c 'import platform; print(platform.python_version())' | tr -d '\r')" \
  --arg selfsha "$(sha256sum "$script_path" | cut -c1-64)" \
  --arg redsha "$(sha256sum "$RAW/redaction-record.json" | cut -c1-64)" --slurpfile red "$RAW/redaction-record.json" \
  '{schemaVersion: $schema, runId: $rid, experimentId: $eid, kind: $m[0].kind,
    manifest: {path: $mpath, sha256: $msha},
    approval: ($m[0].approval + {phase: $phase, gateFile: $gate, gateFileBlobSha: $blob, verified: $verified}),
    code: {commitSha: $m[0].code.commitSha, headShaAtImport: $head},
    environment: $m[0].target.environment, region: $region,
    clusterIds: ($clusters | split("\n") | map(select(. != ""))),
    datasetSnapshot: $m[0].dataset.snapshot, limitsApplied: $m[0].limits, workload: $m[0].workload,
    startedAt: $started, endedAt: $ended,
    timeSource: "EMR step timeline (AWS service clock, UTC); import time from the local clock",
    attempts: {hadoop: $hstamp, spark: $sstamp},
    steps: $steps, estimatedCostUsdSum: $cost,
    checks: $checks, failures: $failures, limitations: $limitations, outcome: $outcome, importedAt: $imported,
    redaction: {record: "redaction-record.json", sha256: $redsha, filesRedacted: ($red[0].files | length),
      placeholderKinds: $red[0].placeholderKinds,
      note: "raw/ holds redacted copies; digest checks ran against the original files in the evidence root, which stay outside the repository"},
    toolVersions: {bash: $vbash, jq: $vjq, python: $vpy, importScriptSha256: $selfsha}}' > "$RAW/import-record.json"
# Final fail-closed scan of everything raw/ will hold (records included), then the seal.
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
printf 'outcome=%s failures=%s checks=%s\n' "$outcome" "$(wc -l < "$work/failures.jsonl" | tr -d ' ')" "$(wc -l < "$work/checks.jsonl" | tr -d ' ')"
printf 'DONE status=IMPORTED run_id=%s outcome=%s\n' "$run_id" "$outcome"
