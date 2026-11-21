#!/usr/bin/env bash
# cleanup.sh - human-only cleanup of the Phase 8 resources that scripts/run-embedding-ingestion.sh
# creates with the AWS CLI: the two ingestion prefixes of the curated S3 bucket and the bucket
# itself, the S3 Vectors bucket and its five indexes, and the DynamoDB RunLedger table.
#
# Owner: infra-engineer (scripts/**). Executor: the HUMAN only (docs/agents.md section 6: executor
#   human, permission deny; lifecycle L23 with pre-cleanup and post-cleanup inventories). No agent
#   runs this script, not even the dry run. As defense in depth it refuses to start when CLAUDECODE
#   is set (an agent shell); that check is not the fence, the permission deny and the hooks are.
#
# SCOPE: only the resources named in --config, which uses the same names and keys as the
#   run-embedding-ingestion configuration (copy the values from it). Terraform-managed resources
#   (the Phase 9 serving tables, QueryAudit, the job registry, and anything Phase 12 imports) are
#   destroyed only through Terraform by the human, never here: a resource that carries any tag key
#   listed in TERRAFORM_MARKER_TAG_KEYS is refused, a table whose key schema is not the RunLedger
#   schema (runId/eventKey) is refused, and a name that is not in the configuration is refused.
#   The marker and tag checks cover all four resource kinds: the S3 bucket (GetBucketTagging), the
#   RunLedger table (ListTagsOfResource), and the vector bucket and every vector index named for
#   deletion (s3vectors ListTagsForResource). VECTOR_TAG_POLICY decides what vector tags must be:
#   'untagged-only' (the Phase 8 CLI-created vector resources carry no tags, so any tag at all is
#   refused) or 'expected' (project and environment must equal EXPECTED_TAG_*). Vector deletion
#   fails closed: if the vector tags cannot be read and parsed, no vector resource is deleted. Any
#   vector deletion (index or bucket) also requires the vector bucket's own tags to pass.
#
# MODES
#   default (dry run)  Read-only AWS calls only. Writes and prints the PRE-CLEANUP INVENTORY, then
#                      the deletion plan for the --delete-* flags given, with every refusal reason.
#                      Ends 'DONE mode=dry-run ... aws_mutations=0'.
#   --execute          Requires --approved-config-sha256 (the configSha256 printed by the dry run),
#                      --account and --region equal to the configuration, at least one --delete-*
#                      flag, no refusal, and an interactive typed confirmation read from the
#                      terminal (/dev/tty, bounded by CONFIRM_TIMEOUT_SECONDS). Then deletes, in
#                      this order: S3 prefixes, S3 bucket, vector indexes, vector bucket, RunLedger
#                      table. Writes the POST-CLEANUP INVENTORY afterwards, also after a failure.
#
# DELETE FLAGS (each names one resource exactly; a name not in the configuration is refused)
#   --delete-s3-prefix s3://<CURATED_BUCKET>/<S3_ROOT_PREFIX>/semantic-context/            (repeat)
#   --delete-s3-prefix s3://<CURATED_BUCKET>/<S3_ROOT_PREFIX>/reports/storage.embedding-queue/
#   --delete-s3-bucket <CURATED_BUCKET>      only when every object and multipart upload in the
#                                            bucket lies under a --delete-s3-prefix of this run
#   --delete-vector-index <index name>       (repeat) one of the INDEX_* names
#   --delete-vector-bucket <VECTOR_BUCKET>   only when every index left in it is named by
#                                            --delete-vector-index in this run
#   --delete-dynamodb-table <DYNAMODB_TABLE_PREFIX><RUN_LEDGER_TABLE>
#   --table-backup create|none               required with --delete-dynamodb-table: 'create' takes
#                                            an on-demand backup first (it outlives the table and
#                                            is billed until a human deletes it); 'none' accepts
#                                            that the RunLedger data is lost
#   --disable-deletion-protection <table>    required when the table has deletion protection on;
#                                            without it the script never turns protection off
#
# REFUSALS (any one stops --execute before the confirmation prompt; nothing is deleted)
#   the profile's account differs from EXPECTED_ACCOUNT_ID; --account or --region differs from the
#   configuration; a placeholder is left; the bucket is in another Region, not owned by the
#   account, versioned (now or before), lacks the expected project and environment tags, or carries
#   a Terraform marker tag; a listing exceeds MAX_DELETE_OBJECTS; the bucket holds objects or
#   uploads outside the named prefixes; the vector bucket or a named index has tags that cannot be
#   read or parsed (s3vectors list-tags-for-resource), carries a Terraform marker tag, or violates
#   VECTOR_TAG_POLICY; the vector bucket holds an index that is not configured or not named; the
#   index listing is incomplete or not readable; any AWS response the plan depends on is not
#   readable in its expected shape (see STRICT PARSING); the table is not ACTIVE, has another key
#   schema, has replicas, lacks the expected tags, carries a marker tag, or has deletion
#   protection on without --disable-deletion-protection; --inventory disagrees with the
#   configuration.
#
# WHAT IT NEVER DOES: touch a resource that is not both in the configuration and named by a flag;
#   delete RAW_BUCKET data or any prefix other than the two ingestion prefixes; disable deletion
#   protection without the named flag; change IAM, KMS, bucket policies, or Terraform state; read
#   credential files or print credentials; delete without the typed terminal confirmation.
#
# MINIMUM IAM FOR THE PROFILE (document only; this script creates no IAM)
#   dry run: sts:GetCallerIdentity; s3:ListBucket, s3:GetBucketLocation, s3:GetBucketTagging,
#     s3:GetBucketVersioning, s3:ListBucketMultipartUploads; s3vectors:GetVectorBucket,
#     s3vectors:ListIndexes, s3vectors:ListTagsForResource; dynamodb:DescribeTable,
#     dynamodb:ListTagsOfResource
#   --execute adds: s3:DeleteObject, s3:AbortMultipartUpload, s3:DeleteBucket;
#     s3vectors:DeleteIndex, s3vectors:DeleteVectorBucket; dynamodb:CreateBackup,
#     dynamodb:DescribeBackup, dynamodb:UpdateTable, dynamodb:DeleteTable
#   UNVERIFIED in Phase 11 (aws-docs MCP not connected): the s3vectors list-indexes response fields
#   (.indexes[].indexName, .indexes[].indexArn, .nextToken), whether delete-index removes the
#   vectors it holds, and whether incomplete multipart uploads block DeleteBucket.
#   UNVERIFIED: 'aws s3vectors list-tags-for-resource --resource-arn <bucket or index ARN>', its
#   response shape (read as .tags, a {key: value} map, or a [{Key,Value}] / [{key,value}] list),
#   and whether indexes accept tags. Any other result (CLI without the command, AccessDenied, an
#   unparsable response) refuses every vector deletion; nothing falls back to "no tags". Run the
#   dry run first and read aws/*.err in the evidence directory.
#
# STRICT PARSING (fail closed): every AWS response is untrusted data and is parsed by aws_jq,
#   which requires exactly one JSON object (a zero-byte response is the CLI's empty object {})
#   and type-checks every field it reads. A missing or wrongly typed expected field is an error
#   state, never an empty list or a default: list-objects-v2 (.Contents[] objects with a string
#   Key; an absent Contents is empty only when the response has no other array field),
#   list-multipart-uploads (.Uploads[] with string Key and UploadId, same absence rule),
#   get-bucket-location (LocationConstraint present, null or string), get-bucket-tagging (TagSet
#   of string Key/Value), get-bucket-versioning (Status a string, or absent in an otherwise empty
#   response), s3vectors get-vector-bucket (string .vectorBucket.vectorBucketArn), s3vectors
#   list-indexes (an array .indexes whose every entry has a string indexName, nextToken absent,
#   null, or a string), dynamodb describe-table (string TableArn and TableStatus, KeySchema of
#   strings, boolean DeletionProtectionEnabled), list-tags-of-resource (Tags of string Key/Value),
#   sts (string Account), and, during --execute, delete-objects (Errors absent or an array),
#   create-backup (string BackupArn), and describe-backup (string BackupStatus, else UNKNOWN until
#   the wait times out). An error state refuses the deletion in the plan and, in the post-cleanup
#   inventory, leaves the resource 'unknown' or 'error' so VERIFY reports INCOMPLETE.
#
# BOUNDS: MAX_DELETE_OBJECTS (script ceiling 500000) per listing and in total; S3 deletes in
#   batches of 1000 keys; MAX_ATTEMPTS bounded retries with exponential backoff and jitter
#   (RETRY_BASE_SECONDS up to RETRY_MAX_SECONDS) for throttling, 5xx, and client timeouts only;
#   create-backup is never retried (it is not idempotent); every AWS CLI call has a timeout; every
#   wait is bounded by WAIT_TIMEOUT_SECONDS.
#
# EVIDENCE: <EVIDENCE_ROOT>/cleanup/<mode>-<UTC time>/ holds run.log (all output), run-config.conf,
#   pre-inventory.txt, deletion-plan.txt, post-inventory.txt (execute only), aws/ (every AWS CLI
#   command, response, and error), keys/ (object key lists and delete batches), and done.txt.
#
# USAGE: bash scripts/cleanup.sh --config <file> [--inventory <inventory.txt>] [--delete-* ...]
#        [--execute --approved-config-sha256 <hex> --account <12 digits> --region <code>]
#    or: bash scripts/cleanup.sh --terraform-env <env> --backend-config <file>
#        [--execute --plan-dir <dry-run evidence dir> --approved-destroy-plan-sha256 <hex>
#         --account <12 digits> --region <code> --preserved-evidence-archive <archive.tar.gz>]
#        (Phase 12 Terraform mode, human-only, ephemeral environments only; documented in
#        scripts/lib/terraform-cleanup.sh. Once the Phase 8 resources are imported into Terraform
#        they carry the managed-by marker tag and this Phase 8 mode refuses them.)
#   --inventory  an inventory.txt written by run-embedding-ingestion.sh; its account, Region, and
#                the resources named by the delete flags must agree with it.
# Configuration: infra/runs/cleanup.example.conf documents every key.
# Step markers: '==> [cleanup] <STEP>' for grep.
# Exit codes: 0 success (dry run: no refusal); 1 a deletion failed or a resource is still present
#   afterwards; 2 usage error or refusal (nothing deleted); 124 a wait timed out; 130 interrupted.
set -euo pipefail

SC_TAG='[cleanup]'
# shellcheck source=lib/pipeline-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/pipeline-common.sh"

# Phase 12: Terraform mode. 'bash scripts/cleanup.sh --terraform-env <env> ...' destroys one
# EPHEMERAL Terraform environment through a reviewed, checksummed destroy plan with pre- and
# post-cleanup inventories (scripts/lib/terraform-cleanup.sh documents it). It is dispatched here,
# before the Phase 8 argument parser, so every Phase 8 flag and behaviour below is unchanged.
if [ "${1:-}" = --terraform-env ]; then
  # shellcheck source=lib/terraform-cleanup.sh
  . "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/terraform-cleanup.sh"
  # Called as a plain command (not under '||' or 'if') so errexit stays in force inside tc_main:
  # any failing step ends the run with its status (2 for a refusal), never a silent READY.
  tc_main "$@"
  exit 0
fi

readonly CEIL_MAX_DELETE_OBJECTS=500000
readonly S3_DELETE_BATCH=1000
readonly MAX_UPLOADS_LISTED=1000

readonly LOGICAL_INDEXES=(researcher-profile-v1 collaboration-community-v1 paper-abstract-v1 collaboration-path-v1 topic-institution-summary-v1)
readonly INDEX_KEYS=(INDEX_RESEARCHER_PROFILE_V1 INDEX_COLLABORATION_COMMUNITY_V1 INDEX_PAPER_ABSTRACT_V1 INDEX_COLLABORATION_PATH_V1 INDEX_TOPIC_INSTITUTION_SUMMARY_V1)

# shellcheck disable=SC2034 # read by sc_load_config through a nameref
SC_CLEANUP_KEYS=(
  AWS_PROFILE AWS_REGION EXPECTED_ACCOUNT_ID
  AWS_CLI_TIMEOUT_SECONDS LIST_TIMEOUT_SECONDS WAIT_TIMEOUT_SECONDS CONFIRM_TIMEOUT_SECONDS
  CURATED_BUCKET S3_ROOT_PREFIX VECTOR_BUCKET "${INDEX_KEYS[@]}"
  DYNAMODB_TABLE_PREFIX RUN_LEDGER_TABLE
  EXPECTED_TAG_PROJECT EXPECTED_TAG_ENVIRONMENT TERRAFORM_MARKER_TAG_KEYS VECTOR_TAG_POLICY
  MAX_DELETE_OBJECTS MAX_ATTEMPTS RETRY_BASE_SECONDS RETRY_MAX_SECONDS
  EVIDENCE_ROOT
)

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

# ------------------------------------------------------------------ arguments
config=''
inventory_in=''
execute=0
approved_sha=''
arg_account=''
arg_region=''
req_prefixes=()
req_s3_bucket=''
req_indexes=()
req_vbucket=''
req_table=''
req_disable_dp=''
req_backup=''
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
set_once() {
  local -n so_ref="$1"
  [ -z "$so_ref" ] || sc_die "option $2 may be given only once"
  so_ref="$3"
}
while [ "$#" -gt 0 ]; do
  case "$1" in
    --config) need_value "$@"; set_once config "$1" "$2"; shift 2 ;;
    --inventory) need_value "$@"; set_once inventory_in "$1" "$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --dry-run) execute=0; shift ;;
    --approved-config-sha256) need_value "$@"; set_once approved_sha "$1" "$2"; shift 2 ;;
    --account) need_value "$@"; set_once arg_account "$1" "$2"; shift 2 ;;
    --region) need_value "$@"; set_once arg_region "$1" "$2"; shift 2 ;;
    --delete-s3-prefix) need_value "$@"; req_prefixes+=("$2"); shift 2 ;;
    --delete-s3-bucket) need_value "$@"; set_once req_s3_bucket "$1" "$2"; shift 2 ;;
    --delete-vector-index) need_value "$@"; req_indexes+=("$2"); shift 2 ;;
    --delete-vector-bucket) need_value "$@"; set_once req_vbucket "$1" "$2"; shift 2 ;;
    --delete-dynamodb-table) need_value "$@"; set_once req_table "$1" "$2"; shift 2 ;;
    --disable-deletion-protection) need_value "$@"; set_once req_disable_dp "$1" "$2"; shift 2 ;;
    --table-backup) need_value "$@"; set_once req_backup "$1" "$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$config" ] || sc_die "--config <file> is required (see infra/runs/cleanup.example.conf)"
mode=$([ "$execute" = 1 ] && echo execute || echo dry-run)

# ------------------------------------------------------------------ DONE line and exit handling
evidence=''
mutations=0
DONE_PRINTED=0
tee_pid=''
executing=0
post_written=0
emit_done() {
  local line="DONE mode=$mode $*"
  printf '%s\n' "$line"
  if [ -n "$evidence" ] && [ -d "$evidence" ]; then printf '%s\n' "$line" >> "$evidence/done.txt"; fi
  DONE_PRINTED=1
}
on_exit() {
  local rc=$?
  trap - EXIT INT TERM
  if [ "$executing" = 1 ] && [ "$post_written" = 0 ]; then
    sc_warn "the run stopped after deletions started; writing the post-cleanup inventory (read-only)"
    post_written=1
    discover post "$evidence/post-inventory.txt" || sc_warn "post-cleanup inventory incomplete"
  fi
  if [ "$DONE_PRINTED" = 0 ]; then
    local st=FAILED
    case "$rc" in 0) st=COMPLETE ;; 2) st=REFUSED ;; 124) st=TIMED_OUT ;; 130) st=INTERRUPTED ;; esac
    emit_done "status=$st rc=$rc aws_mutations=$mutations evidence=${evidence:-none}"
  fi
  restore_fds
  exit "$rc"
}
restore_fds() {
  if [ -n "$tee_pid" ]; then
    exec 1>&3 2>&4
    wait "$tee_pid" 2>/dev/null || true
    tee_pid=''
  fi
}
trap on_exit EXIT
on_interrupt() {
  sc_warn "interrupted"
  exit 130
}
trap on_interrupt INT TERM

# ------------------------------------------------------------------ human-only, host, and tools
[ -z "${CLAUDECODE:-}" ] ||
  sc_die "scripts/cleanup.sh is human-only (docs/agents.md section 6); run it from your own terminal, not from an agent session"
case "$(uname -s)" in
  Linux | Darwin) ;;
  MINGW* | MSYS* | CYGWIN*) sc_die "run this script in WSL Ubuntu (the same shell and AWS profile as run-embedding-ingestion.sh), not Git Bash" ;;
  *) sc_die "unsupported host $(uname -s)" ;;
esac
[ "${BASH_VERSINFO[0]}" -gt 4 ] || { [ "${BASH_VERSINFO[0]}" -eq 4 ] && [ "${BASH_VERSINFO[1]}" -ge 4 ]; } ||
  sc_die "bash 4.4 or newer is required"
for tool in aws jq sha256sum timeout tee awk sed sort cut date; do
  command -v "$tool" >/dev/null 2>&1 || sc_die "'$tool' is not installed"
done
# Only the named profile may supply credentials. Names are checked, values are never read.
for v in AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN; do
  [ -z "${!v:-}" ] || sc_die "environment variable $v is set; unset it so that only the named profile is used"
done

# ------------------------------------------------------------------ configuration
sc_step "CONFIG mode=$mode file=$config"
# WO-15-EA-I-R2: no key is deferred here, whatever the caller's environment holds.
# shellcheck disable=SC2034 # read by sc_load_config (lib/pipeline-common.sh)
SC_CFG_DEFER_ENV=''
sc_load_config "$config" SC_CLEANUP_KEYS
config_sha="$(sc_sha256 "$config")"
sc_note "config sha256: $config_sha"

REFUSALS=()
refuse() { REFUSALS+=("$*"); printf '==> %s REFUSAL: %s\n' "$SC_TAG" "$*" >&2; }

profile="$(sc_cfg AWS_PROFILE)"
sc_match AWS_PROFILE "$profile" '^[A-Za-z0-9._-]+$' "a profile name"
region="$(sc_cfg AWS_REGION)"
sc_match AWS_REGION "$region" '^[a-z]{2}(-[a-z]+)+-[0-9]$' "a Region code"
account="$(sc_cfg EXPECTED_ACCOUNT_ID)"
sc_match EXPECTED_ACCOUNT_ID "$account" '^[0-9]{12}$' "a 12-digit account ID"
cli_timeout="$(sc_cfg AWS_CLI_TIMEOUT_SECONDS)"
sc_uint AWS_CLI_TIMEOUT_SECONDS "$cli_timeout" 10 600
list_t="$(sc_cfg LIST_TIMEOUT_SECONDS)"
sc_uint LIST_TIMEOUT_SECONDS "$list_t" 10 3600
wait_t="$(sc_cfg WAIT_TIMEOUT_SECONDS)"
sc_uint WAIT_TIMEOUT_SECONDS "$wait_t" 30 1800
confirm_t="$(sc_cfg CONFIRM_TIMEOUT_SECONDS)"
sc_uint CONFIRM_TIMEOUT_SECONDS "$confirm_t" 10 600

curated="$(sc_cfg CURATED_BUCKET)"
sc_match CURATED_BUCKET "$curated" '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$' "an S3 bucket name"
root_prefix="$(sc_cfg S3_ROOT_PREFIX)"
sc_match S3_ROOT_PREFIX "$root_prefix" '^[A-Za-z0-9._=+-]+(/[A-Za-z0-9._=+-]+)*$' "a key prefix without leading or trailing '/'"
[[ "/$root_prefix/" != */../* ]] || sc_die "S3_ROOT_PREFIX must not contain '..'"
vbucket="$(sc_cfg VECTOR_BUCKET)"
sc_match VECTOR_BUCKET "$vbucket" '^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$' "a vector bucket name (3-63 of a-z 0-9 -)"
index_names=()
declare -A seen_index=()
for i in "${!INDEX_KEYS[@]}"; do
  n="$(sc_cfg "${INDEX_KEYS[$i]}")"
  sc_match "${INDEX_KEYS[$i]}" "$n" '^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$' "an index name (3-63 of a-z 0-9 . -)"
  [ -z "${seen_index[$n]:-}" ] || sc_die "${INDEX_KEYS[$i]}: physical index name '$n' is already used by ${seen_index[$n]}"
  seen_index[$n]="${INDEX_KEYS[$i]}"
  index_names+=("$n")
done
table_prefix="$(sc_cfg DYNAMODB_TABLE_PREFIX)"
ledger_suffix="$(sc_cfg RUN_LEDGER_TABLE)"
sc_match RUN_LEDGER_TABLE "$ledger_suffix" '^[A-Za-z0-9_.-]+$' "a table name"
table="$table_prefix$ledger_suffix"
sc_match "RunLedger table name" "$table" '^[A-Za-z0-9_.-]{3,255}$' "a DynamoDB table name (3-255 of A-Z a-z 0-9 _ . -)"
expected_project="$(sc_cfg EXPECTED_TAG_PROJECT)"
sc_match EXPECTED_TAG_PROJECT "$expected_project" '^[A-Za-z0-9._:/=+@-]{1,128}$' "a tag value"
expected_env="$(sc_cfg EXPECTED_TAG_ENVIRONMENT)"
sc_match EXPECTED_TAG_ENVIRONMENT "$expected_env" '^[A-Za-z0-9._:/=+@-]{1,128}$' "a tag value"
markers_csv="$(sc_cfg TERRAFORM_MARKER_TAG_KEYS)"
sc_match TERRAFORM_MARKER_TAG_KEYS "$markers_csv" '^[A-Za-z0-9._:/=+@-]+(,[A-Za-z0-9._:/=+@-]+)*$' "a comma list of tag keys"
marker_json="$(printf '%s' "$markers_csv" | jq -R -c 'split(",")')"
vector_tag_policy="$(sc_cfg VECTOR_TAG_POLICY)"
case "$vector_tag_policy" in
  untagged-only | expected) ;;
  *) sc_die "VECTOR_TAG_POLICY must be untagged-only or expected, got '$vector_tag_policy'" ;;
esac
max_objects="$(sc_cfg MAX_DELETE_OBJECTS)"
sc_uint MAX_DELETE_OBJECTS "$max_objects" 1 "$CEIL_MAX_DELETE_OBJECTS"
max_attempts="$(sc_cfg MAX_ATTEMPTS)"
sc_uint MAX_ATTEMPTS "$max_attempts" 1 8
retry_base="$(sc_cfg RETRY_BASE_SECONDS)"
sc_uint RETRY_BASE_SECONDS "$retry_base" 1 30
retry_max="$(sc_cfg RETRY_MAX_SECONDS)"
sc_uint RETRY_MAX_SECONDS "$retry_max" "$retry_base" 300
evidence_root="$(sc_cfg EVIDENCE_ROOT)"
case "$evidence_root" in /*) ;; *) sc_die "EVIDENCE_ROOT must be an absolute path, got '$evidence_root'" ;; esac
[[ "$evidence_root/" != */../* ]] || sc_die "EVIDENCE_ROOT must not contain '..'"
! sc_is_inside_repo "$evidence_root" || sc_die "EVIDENCE_ROOT must be outside the repository"

for k in "${SC_CLEANUP_KEYS[@]}"; do
  case "${SC_CFG[$k]:-}" in *CHANGE_ME* | *change-me*) refuse "$k still holds a placeholder (CHANGE_ME / change-me)" ;; esac
done
[ "$account" != 000000000000 ] || refuse "EXPECTED_ACCOUNT_ID is the dummy 000000000000"

# ------------------------------------------------------------------ delete flags against the configuration
prefix_keys=("$root_prefix/semantic-context/" "$root_prefix/reports/storage.embedding-queue/")
prefix_uris=("s3://$curated/${prefix_keys[0]}" "s3://$curated/${prefix_keys[1]}")
prefix_req=(0 0)
for p in "${req_prefixes[@]}"; do
  hit=''
  for i in 0 1; do
    if [ "$p" = "${prefix_uris[$i]}" ]; then hit="$i"; fi
  done
  [ -n "$hit" ] || sc_die "--delete-s3-prefix '$p' is not an ingestion prefix of the configuration (${prefix_uris[*]})"
  [ "${prefix_req[$hit]}" = 0 ] || sc_die "--delete-s3-prefix '$p' is given twice"
  prefix_req[hit]=1
done
if [ -n "$req_s3_bucket" ] && [ "$req_s3_bucket" != "$curated" ]; then
  sc_die "--delete-s3-bucket '$req_s3_bucket' is not CURATED_BUCKET of the configuration"
fi
index_req=(0 0 0 0 0)
for n in "${req_indexes[@]}"; do
  hit=''
  for i in "${!index_names[@]}"; do
    if [ "$n" = "${index_names[$i]}" ]; then hit="$i"; fi
  done
  [ -n "$hit" ] || sc_die "--delete-vector-index '$n' is not an INDEX_* name of the configuration"
  [ "${index_req[$hit]}" = 0 ] || sc_die "--delete-vector-index '$n' is given twice"
  index_req[hit]=1
done
if [ -n "$req_vbucket" ] && [ "$req_vbucket" != "$vbucket" ]; then
  sc_die "--delete-vector-bucket '$req_vbucket' is not VECTOR_BUCKET of the configuration"
fi
if [ -n "$req_table" ] && [ "$req_table" != "$table" ]; then
  sc_die "--delete-dynamodb-table '$req_table' is not DYNAMODB_TABLE_PREFIX + RUN_LEDGER_TABLE of the configuration ($table)"
fi
if [ -n "$req_disable_dp" ]; then
  [ -n "$req_table" ] || sc_die "--disable-deletion-protection needs --delete-dynamodb-table naming the same table"
  [ "$req_disable_dp" = "$table" ] || sc_die "--disable-deletion-protection '$req_disable_dp' is not the table named by --delete-dynamodb-table"
fi
if [ -n "$req_table" ]; then
  case "$req_backup" in
    create | none) ;;
    '') sc_die "--delete-dynamodb-table needs an explicit --table-backup create|none" ;;
    *) sc_die "--table-backup must be create or none, got '$req_backup'" ;;
  esac
elif [ -n "$req_backup" ]; then
  sc_die "--table-backup needs --delete-dynamodb-table"
fi
n_flags=$((${#req_prefixes[@]} + ${#req_indexes[@]}))
for v in "$req_s3_bucket" "$req_vbucket" "$req_table"; do
  if [ -n "$v" ]; then n_flags=$((n_flags + 1)); fi
done

if [ "$execute" = 1 ]; then
  [ -n "$approved_sha" ] || sc_die "--execute needs --approved-config-sha256 (run the dry run first; it prints configSha256)"
  [ "$approved_sha" = "$config_sha" ] || sc_die "config sha256 $config_sha does not match --approved-config-sha256 $approved_sha"
  [ "$arg_account" = "$account" ] || sc_die "--execute needs --account equal to EXPECTED_ACCOUNT_ID of the configuration"
  [ "$arg_region" = "$region" ] || sc_die "--execute needs --region equal to AWS_REGION of the configuration"
  [ "$n_flags" -gt 0 ] || sc_die "--execute needs at least one --delete-* flag naming a resource"
else
  if [ -n "$arg_account" ] && [ "$arg_account" != "$account" ]; then sc_die "--account differs from EXPECTED_ACCOUNT_ID"; fi
  if [ -n "$arg_region" ] && [ "$arg_region" != "$region" ]; then sc_die "--region differs from AWS_REGION"; fi
fi

# ------------------------------------------------------------------ optional inventory cross-check
if [ -n "$inventory_in" ]; then
  [ -f "$inventory_in" ] || sc_die "--inventory file '$inventory_in' not found"
  inv_account="$(sed -n 's/^account=//p' "$inventory_in" | head -n 1 | tr -d '\r')"
  inv_region="$(sed -n 's/^region=//p' "$inventory_in" | head -n 1 | tr -d '\r')"
  [ "$inv_account" = "$account" ] || sc_die "--inventory account '$inv_account' differs from EXPECTED_ACCOUNT_ID"
  [ "$inv_region" = "$region" ] || sc_die "--inventory region '$inv_region' differs from AWS_REGION"
  # inv_has <type> <suffix of the identifier column>
  inv_has() {
    tr -d '\r' < "$inventory_in" | awk -F'\t' -v t="$1" -v s="$2" '
      $1 == t && length($2) >= length(s) && substr($2, length($2) - length(s) + 1) == s { f = 1 }
      END { exit !f }'
  }
  for i in 0 1; do
    if [ "${prefix_req[$i]}" = 1 ]; then
      inv_has s3-prefix "${prefix_uris[$i]}" || sc_die "--inventory does not list ${prefix_uris[$i]}"
    fi
  done
  if [ -n "$req_s3_bucket" ]; then inv_has s3-bucket "arn:aws:s3:::$curated" || sc_die "--inventory does not list bucket $curated"; fi
  for i in "${!index_names[@]}"; do
    if [ "${index_req[$i]}" = 1 ]; then
      inv_has vector-index ":bucket/$vbucket/index/${index_names[$i]}" || sc_die "--inventory does not list index ${index_names[$i]} of $vbucket"
    fi
  done
  if [ -n "$req_vbucket" ]; then inv_has vector-bucket ":bucket/$vbucket" || sc_die "--inventory does not list vector bucket $vbucket"; fi
  if [ -n "$req_table" ]; then inv_has dynamodb-table ":table/$table" || sc_die "--inventory does not list table $table"; fi
fi

# ------------------------------------------------------------------ evidence directory and log
stamp="$(date -u +%Y%m%dT%H%M%SZ)"
evidence="$evidence_root/cleanup/$mode-$stamp"
[ ! -e "$evidence" ] || sc_die "evidence directory already exists: $evidence"
keys_dir="$evidence/keys"
mkdir -p -- "$evidence/aws" "$keys_dir"
exec 3>&1 4>&2
exec > >(tee -a "$evidence/run.log") 2>&1
tee_pid=$!
cp -- "$config" "$evidence/run-config.conf"
if [ -n "$inventory_in" ]; then cp -- "$inventory_in" "$evidence/ingestion-inventory.txt"; fi
sc_step "EVIDENCE $evidence"
sc_note "mode:          $mode (aws mutations allowed: $([ "$execute" = 1 ] && echo 'yes, after confirmation' || echo no))"
sc_note "region/profile: $region / $profile  expected account: $account"
sc_note "s3:            s3://$curated/  prefixes: ${prefix_uris[*]}"
sc_note "vectors:       $vbucket"
for i in "${!index_names[@]}"; do sc_note "               ${LOGICAL_INDEXES[$i]} -> ${index_names[$i]}"; done
sc_note "RunLedger:     $table"
sc_note "tags expected: project=$expected_project environment=$expected_env; Terraform marker keys: $markers_csv; vector tag policy: $vector_tag_policy"
sc_note "bounds:        maxDeleteObjects=$max_objects attempts=$max_attempts backoff=${retry_base}s..${retry_max}s cli=${cli_timeout}s list=${list_t}s wait=${wait_t}s"

# ------------------------------------------------------------------ AWS CLI wrapper with bounded retries
# aws_call <ro|rw|rw1> <label> <timeout seconds> <service> <operation> [args...]
#   ro   read-only (get-/describe-/head-/list-/wait), retried
#   rw   an allowed delete or update, only after the confirmation, retried (idempotent: callers treat
#        "not found" on a retry as done)
#   rw1  an allowed non-idempotent mutation (create-backup), never retried
# Sets AWS_RC, AWS_JSON (response file), AWS_ERRF (stderr file).
aws_n=0
AWS_RC=0
AWS_JSON=''
AWS_ERRF=''
confirmed=0
aws_retryable() {
  [ "$AWS_RC" = 124 ] || [ "$AWS_RC" = 137 ] ||
    grep -Eq 'Throttl|SlowDown|RequestLimitExceeded|TooManyRequests|ServiceUnavailable|InternalError|InternalServerError|InternalFailure|RequestTimeout|ResourceInUseException|Could not connect|Connection was closed|Read timeout' "$AWS_ERRF"
}
aws_call() {
  local kind="$1" label="$2" secs="$3" base attempt=1 tries="$max_attempts" delay
  shift 3
  local svc="$1" op="$2"
  case "$kind" in
    ro)
      case "$op" in get-* | describe-* | head-* | list-* | wait) ;; *) sc_die "internal: aws $svc $op is not a read-only call" ;; esac
      # A waiter already polls; retrying it would multiply WAIT_TIMEOUT_SECONDS.
      [ "$op" != wait ] || tries=1
      ;;
    rw | rw1)
      [ "$execute" = 1 ] && [ "$confirmed" = 1 ] || sc_die "internal: aws $svc $op attempted before the confirmed --execute"
      case "$svc $op" in
        's3api delete-objects' | 's3api delete-bucket' | 's3api abort-multipart-upload' | \
          's3vectors delete-index' | 's3vectors delete-vector-bucket' | \
          'dynamodb delete-table' | 'dynamodb create-backup') ;;
        'dynamodb update-table')
          [ "$#" -eq 5 ] && [ "$5" = --no-deletion-protection-enabled ] || sc_die "internal: update-table may only disable deletion protection"
          ;;
        *) sc_die "internal: aws $svc $op is not an allowed cleanup mutation" ;;
      esac
      [ "$kind" != rw1 ] || tries=1
      ;;
    *) sc_die "internal: aws_call kind $kind" ;;
  esac
  while :; do
    aws_n=$((aws_n + 1))
    base="$(printf '%s/aws/%04d-%s' "$evidence" "$aws_n" "$label")"
    AWS_JSON="$base.json"
    AWS_ERRF="$base.err"
    printf 'aws --profile %s --region %s %s\n' "$profile" "$region" "$*" > "$base.cmd"
    sc_note "aws $([ "$kind" = ro ] && echo read || echo DELETE): $svc $op [$label] attempt $attempt/$tries"
    set +e
    timeout --kill-after=10s "$secs" aws --profile "$profile" --region "$region" --output json \
      --cli-connect-timeout 15 --cli-read-timeout "$secs" "$@" > "$AWS_JSON" 2> "$AWS_ERRF"
    AWS_RC=$?
    set -e
    if [ "$AWS_RC" = 0 ]; then
      if [ "$kind" != ro ]; then mutations=$((mutations + 1)); fi
      return 0
    fi
    if [ "$attempt" -ge "$tries" ] || ! aws_retryable; then return 0; fi
    delay=$((retry_base << (attempt - 1)))
    [ "$delay" -le "$retry_max" ] || delay="$retry_max"
    delay=$((delay + RANDOM % retry_base))
    sc_warn "aws $svc $op [$label] failed transiently (rc=$AWS_RC); retry in ${delay}s"
    sleep "$delay"
    attempt=$((attempt + 1))
  done
}
aws_err() { tr -d '\r' < "$AWS_ERRF" | sed '/^[[:space:]]*$/d' | head -n 3 | tr '\n' ' '; }
aws_err_has() { grep -Eq "$1" "$AWS_ERRF"; }
fail() { printf '==> %s FAILED: %s\n' "$SC_TAG" "$*" >&2; exit 1; }
# aws_jq [jq options...] <filter>: strict parse of the last AWS response ($AWS_JSON). The response
# must be exactly one JSON object; a zero-byte response is read as {} (the AWS CLI prints nothing
# for an empty response object). Every filter checks the type of each field it reads and calls
# error() when a field is missing or wrongly typed. Returns non-zero (and prints nothing useful) on
# any parse or shape error; every caller turns that into an error state, a refusal, or a failure,
# never into an empty list or a default value. AWS responses are untrusted data.
aws_jq() {
  local filter="${*: -1}"
  set -- "${@:1:$#-1}"
  { if [ -s "$AWS_JSON" ]; then cat "$AWS_JSON"; else printf '{}'; fi; } |
    jq -s "$@" 'if length == 1 and (.[0] | type) == "object" then .[0] else error("response is not one JSON object") end
      | '"$filter" 2>/dev/null
}
# jq helper for [{Key,Value}] tag lists with string keys and values (S3 TagSet, DynamoDB Tags).
readonly JQ_TAGLIST='def taglist: if type == "array" and all(.[]; type == "object" and (.Key | type) == "string" and (.Value | type) == "string") then map({Key, Value}) else error("not a [{Key,Value}] list of strings") end;'

# ------------------------------------------------------------------ discovery (read-only)
# tag_reasons <tags JSON [{Key,Value}]>: one line per reason the tags refuse a deletion.
tag_reasons() {
  jq -r --arg p "$expected_project" --arg e "$expected_env" --argjson m "$marker_json" '
    (map({(.Key): .Value}) | add // {}) as $t | [
      (if ($t.project // "") != $p then "tag project is \"\($t.project // "<none>")\", expected \"\($p)\"" else empty end),
      (if ($t.environment // "") != $e then "tag environment is \"\($t.environment // "<none>")\", expected \"\($e)\"" else empty end),
      ($m[] as $k | if ($t | has($k)) then "carries Terraform marker tag \"\($k)\" (destroy it through Terraform, not this script)" else empty end)
    ] | .[]' <<< "$1"
}
tags_text() { jq -r 'map("\(.Key)=\(.Value)") | join(",") | if . == "" then "<none>" else . end' <<< "$1"; }
# read_vector_tags <label> <ARN>: UNVERIFIED s3vectors list-tags-for-resource (see the header).
# Sets VT_STATE (ok or error) and VT_TAGS ([{Key,Value}]). Fails closed: a failed call, a missing
# or unrecognised .tags field, or a non-string key or value all give VT_STATE=error.
read_vector_tags() {
  VT_STATE=error
  VT_TAGS='[]'
  aws_call ro "$1" "$cli_timeout" s3vectors list-tags-for-resource --resource-arn "$2"
  [ "$AWS_RC" = 0 ] || { sc_note "list-tags-for-resource $2 failed: $(aws_err)"; return 0; }
  local t
  if t="$(jq -c '
      if (type == "object") and has("tags") then .tags else error("no .tags field") end
      | if type == "object" then to_entries | map({Key: .key, Value: .value})
        elif type == "array" then map({Key: (.Key // .key), Value: (.Value // .value)})
        else error("unrecognised .tags type") end
      | if all(.[]; (.Key | type) == "string" and (.Value | type) == "string") then . else error("non-string tag") end
    ' "$AWS_JSON" 2>/dev/null)" && [ -n "$t" ]; then
    VT_TAGS="$t"
    VT_STATE=ok
  else
    sc_note "list-tags-for-resource $2: response not readable as tags (UNVERIFIED shape); vector deletion is refused"
  fi
  return 0
}
# vector_tag_reasons <tags JSON>: one line per reason VECTOR_TAG_POLICY refuses a vector deletion.
vector_tag_reasons() {
  if [ "$vector_tag_policy" = expected ]; then
    tag_reasons "$1"
  else
    jq -r --argjson m "$marker_json" '
      (map({(.Key): .Value}) | add // {}) as $t | [
        ($m[] as $k | if ($t | has($k)) then "carries Terraform marker tag \"\($k)\" (destroy it through Terraform, not this script)" else empty end),
        (if length > 0 then "carries \(length) tags; VECTOR_TAG_POLICY=untagged-only accepts only the untagged Phase 8 resources" else empty end)
      ] | .[]' <<< "$1"
  fi
}
fmt_count() { if [ "$2" = 1 ]; then printf '>%s' "$max_objects"; else printf '%s' "$1"; fi; }

# list_keys <label> <key prefix or ''> <out JSON file>: bounded key listing; sets LIST_COUNT
# (a number, or 'error') and LIST_TRUNC (1 when more than MAX_DELETE_OBJECTS keys exist).
list_keys() {
  local args=(s3api list-objects-v2 --bucket "$curated" --expected-bucket-owner "$account"
    --max-items "$((max_objects + 1))" --page-size 1000)
  if [ -n "$2" ]; then args+=(--prefix "$2"); fi
  aws_call ro "$1" "$list_t" "${args[@]}"
  LIST_TRUNC=0
  if [ "$AWS_RC" != 0 ]; then
    LIST_COUNT=error
    printf '[]\n' > "$3"
    return 0
  fi
  # Strict shape: .Contents is an array of objects with a string Key. S3 omits Contents for an
  # empty listing, so a response without Contents counts as empty only when it carries no other
  # array field (no Delimiter is sent, so CommonPrefixes never appears); anything else is an error.
  if ! aws_jq -c '
      if has("Contents") and .Contents != null then
        .Contents
        | if type == "array" and all(.[]; type == "object" and (.Key | type) == "string") then map(.Key)
          else error("Contents is not an array of objects with a string Key") end
      elif any(.[]; type == "array") then error("no Contents field, but another array field")
      else [] end' > "$3"; then
    LIST_COUNT=error
    printf '[]\n' > "$3"
    sc_note "list-objects-v2 [$1]: response not readable as a key listing; treated as a failed listing"
    return 0
  fi
  LIST_COUNT="$(jq 'length' "$3")"
  if [ "$LIST_COUNT" -gt "$max_objects" ]; then LIST_TRUNC=1; fi
  return 0
}

discover_s3() {
  local phase="$1" i v
  s3_state=error
  s3_loc=''
  s3_tags='[]'
  s3_tags_state=unknown
  s3_versioning=unknown
  s3_total=error
  s3_total_trunc=0
  mpu_state=unknown
  mpu_total=0
  mpu_trunc=0
  pfx_count=(error error)
  pfx_trunc=(0 0)
  mpu_pfx=(0 0)
  sc_step "INVENTORY $phase s3 bucket $curated"
  aws_call ro "$phase-head-bucket" "$cli_timeout" s3api head-bucket --bucket "$curated" --expected-bucket-owner "$account"
  if [ "$AWS_RC" = 0 ]; then
    s3_state=found
  elif aws_err_has '(Not Found|404|NoSuchBucket)'; then
    s3_state=absent
    pfx_count=(0 0)
    sc_note "absent"
    return 0
  elif aws_err_has '(Forbidden|403)'; then
    s3_state=forbidden
    sc_note "exists but is not accessible as account $account (another owner, or missing s3:ListBucket)"
    return 0
  else
    sc_note "head-bucket failed: $(aws_err)"
    return 0
  fi
  aws_call ro "$phase-get-bucket-location" "$cli_timeout" s3api get-bucket-location --bucket "$curated" --expected-bucket-owner "$account"
  # LocationConstraint must be present: null or "" means us-east-1, a string is the Region, and a
  # missing or wrongly typed field is an error (which refuses every S3 deletion).
  if [ "$AWS_RC" = 0 ] && s3_loc="$(aws_jq -r '
      if has("LocationConstraint") | not then error("no LocationConstraint field")
      elif .LocationConstraint == null or .LocationConstraint == "" then "us-east-1"
      elif (.LocationConstraint | type) == "string" then .LocationConstraint
      else error("LocationConstraint is not a string") end')"; then
    [ "$s3_loc" != EU ] || s3_loc=eu-west-1
  else
    s3_loc=error
  fi
  aws_call ro "$phase-get-bucket-tagging" "$cli_timeout" s3api get-bucket-tagging --bucket "$curated" --expected-bucket-owner "$account"
  if [ "$AWS_RC" = 0 ]; then
    # A missing or wrongly typed TagSet is an error, never "no tags" (NoSuchTagSet is the only
    # untagged case, and it arrives as an error response below).
    if s3_tags="$(aws_jq -c "$JQ_TAGLIST"' if has("TagSet") then .TagSet | taglist else error("no TagSet field") end')"; then
      s3_tags_state=ok
    else
      s3_tags='[]'
      s3_tags_state=error
      sc_note "get-bucket-tagging: response not readable as a TagSet"
    fi
  elif aws_err_has 'NoSuchTagSet'; then
    s3_tags='[]'
    s3_tags_state=ok
  else
    s3_tags_state=error
  fi
  aws_call ro "$phase-get-bucket-versioning" "$cli_timeout" s3api get-bucket-versioning --bucket "$curated" --expected-bucket-owner "$account"
  # Status is absent only for a never-versioned bucket (an empty response, or MFADelete alone); a
  # response with any other field but no Status, or a non-string Status, is an error.
  if [ "$AWS_RC" = 0 ] && v="$(aws_jq -r '
      if has("Status") and .Status != null then
        (if (.Status | type) == "string" and .Status != "" then .Status else error("Status is not a string") end)
      elif (keys - ["MFADelete", "Status"]) == [] then "Never"
      else error("no Status field, but other fields") end')"; then
    s3_versioning="$v"
  else
    s3_versioning=error
  fi
  list_keys "$phase-list-bucket" '' "$keys_dir/$phase-bucket.json"
  s3_total="$LIST_COUNT"
  s3_total_trunc="$LIST_TRUNC"
  for i in 0 1; do
    list_keys "$phase-list-prefix-$i" "${prefix_keys[$i]}" "$keys_dir/$phase-prefix-$i.json"
    pfx_count[i]="$LIST_COUNT"
    pfx_trunc[i]="$LIST_TRUNC"
  done
  aws_call ro "$phase-list-multipart-uploads" "$list_t" s3api list-multipart-uploads --bucket "$curated" \
    --expected-bucket-owner "$account" --max-items "$((MAX_UPLOADS_LISTED + 1))"
  # Strict shape: .Uploads is an array of objects with a string Key and UploadId. A response without
  # Uploads counts as empty only when it carries no other array field; anything else is an error.
  if [ "$AWS_RC" = 0 ] && aws_jq -c '
      if has("Uploads") and .Uploads != null then
        .Uploads
        | if type == "array" and all(.[]; type == "object" and (.Key | type) == "string" and (.UploadId | type) == "string")
          then map({Key, UploadId}) else error("Uploads is not an array of {Key, UploadId} strings") end
      elif any(.[]; type == "array") then error("no Uploads field, but another array field")
      else [] end' > "$keys_dir/$phase-uploads.json"; then
    mpu_state=ok
    mpu_total="$(jq 'length' "$keys_dir/$phase-uploads.json")"
    if [ "$mpu_total" -gt "$MAX_UPLOADS_LISTED" ]; then mpu_trunc=1; fi
    for i in 0 1; do
      mpu_pfx[i]="$(jq --arg p "${prefix_keys[$i]}" '[.[] | select(.Key | startswith($p))] | length' "$keys_dir/$phase-uploads.json")"
    done
  else
    mpu_state=error
    printf '[]\n' > "$keys_dir/$phase-uploads.json"
    sc_note "list-multipart-uploads failed or its response is not readable as an upload listing"
  fi
  sc_note "found: region=$s3_loc versioning=$s3_versioning objects=$(fmt_count "$s3_total" "$s3_total_trunc") multipartUploads=$mpu_total tags=$(tags_text "$s3_tags")"
}

discover_vectors() {
  local phase="$1" i a nt
  vb_state=error
  vb_arn="arn:aws:s3vectors:$region:$account:bucket/$vbucket"
  vb_list_state=unknown
  vb_unknown=()
  vb_tags='[]'
  vb_tags_state=unknown
  idx_state=(unknown unknown unknown unknown unknown)
  idx_tags=('[]' '[]' '[]' '[]' '[]')
  idx_tags_state=(unknown unknown unknown unknown unknown)
  idx_arn=()
  for i in "${!index_names[@]}"; do idx_arn[i]="$vb_arn/index/${index_names[$i]}"; done
  sc_step "INVENTORY $phase vector bucket $vbucket"
  aws_call ro "$phase-get-vector-bucket" "$cli_timeout" s3vectors get-vector-bucket --vector-bucket-name "$vbucket"
  if [ "$AWS_RC" = 0 ]; then
    # Strict shape (UNVERIFIED field names): .vectorBucket.vectorBucketArn must be a non-empty
    # string; otherwise the bucket state is 'error', which refuses every vector deletion.
    if ! a="$(aws_jq -r '.vectorBucket
        | if type == "object" and (.vectorBucketArn | type) == "string" and .vectorBucketArn != "" then .vectorBucketArn
          else error("no string .vectorBucket.vectorBucketArn") end')"; then
      sc_note "get-vector-bucket: response not readable (no string .vectorBucket.vectorBucketArn, UNVERIFIED shape); vector deletion is refused"
      return 0
    fi
    vb_state=found
    vb_arn="$a"
    for i in "${!index_names[@]}"; do idx_arn[i]="$vb_arn/index/${index_names[$i]}"; done
  elif aws_err_has 'NotFoundException'; then
    vb_state=absent
    vb_list_state=complete
    idx_state=(absent absent absent absent absent)
    sc_note "absent"
    return 0
  else
    sc_note "get-vector-bucket failed: $(aws_err)"
    return 0
  fi
  read_vector_tags "$phase-list-tags-vector-bucket" "$vb_arn"
  vb_tags_state="$VT_STATE"
  vb_tags="$VT_TAGS"
  aws_call ro "$phase-list-indexes" "$list_t" s3vectors list-indexes --vector-bucket-name "$vbucket"
  if [ "$AWS_RC" != 0 ]; then
    vb_list_state=error
    sc_note "list-indexes failed: $(aws_err)"
    return 0
  fi
  # Strict shape (UNVERIFIED field names, see the header): the response must have an array
  # .indexes whose every entry is an object with a non-empty string indexName (and a string
  # indexArn when present), and nextToken must be absent, null, or a string. Anything else sets
  # vb_list_state=error and leaves every idx_state 'unknown', so the plan refuses every index and
  # bucket deletion and VERIFY never reads an unparsed listing as "all indexes absent".
  local idx_json="$keys_dir/$phase-indexes.json"
  if ! aws_jq -c '
      if has("indexes") and (.indexes | type) == "array" then . else error("no array .indexes field") end
      | if (.nextToken == null) or ((.nextToken | type) == "string") then . else error("nextToken is not a string") end
      | if all(.indexes[]; type == "object" and (.indexName | type) == "string" and .indexName != ""
              and ((.indexArn == null) or ((.indexArn | type) == "string")))
        then {next: (.nextToken // ""), indexes: [.indexes[] | {indexName, indexArn}]}
        else error("an index entry has no string indexName") end' > "$idx_json"; then
    vb_list_state=error
    printf '{"next":"","indexes":[]}\n' > "$idx_json"
    sc_note "list-indexes: response not readable as an index listing (no array .indexes, or an entry without a string indexName; UNVERIFIED shape); vector deletion is refused"
    return 0
  fi
  nt="$(jq -r '.next' "$idx_json")"
  if [ -z "$nt" ]; then vb_list_state=complete; else vb_list_state=partial; fi
  # Index names from the API are untrusted: they are compared inside jq and only ever printed as
  # JSON strings, never split on whitespace or newlines by the shell.
  local known_json n_listed
  known_json="$(printf '%s\n' "${index_names[@]}" | jq -R -s -c 'split("\n") | map(select(length > 0))')"
  n_listed="$(jq '.indexes | length' "$idx_json")"
  mapfile -t vb_unknown < <(jq -r --argjson k "$known_json" \
    '.indexes[] | .indexName as $n | select(($k | any(. == $n)) | not) | $n | @json' "$idx_json")
  # A listed index is found by its name alone; its ARN is the listed indexArn, or the ARN derived
  # from the bucket ARN when the entry carries none.
  for i in "${!index_names[@]}"; do
    idx_state[i]=absent
    a="$(jq -r --arg n "${index_names[$i]}" --arg d "${idx_arn[$i]}" \
      '[.indexes[] | select(.indexName == $n)] | if length == 0 then empty else (.[0].indexArn // $d) end' "$idx_json")"
    if [ -n "$a" ]; then idx_state[i]=found; idx_arn[i]="$a"; fi
  done
  # Tags of every index named for deletion that exists (fail closed, see read_vector_tags).
  for i in "${!index_names[@]}"; do
    if [ "${index_req[$i]}" = 1 ] && [ "${idx_state[$i]}" = found ]; then
      read_vector_tags "$phase-list-tags-index-$i" "${idx_arn[$i]}"
      idx_tags_state[i]="$VT_STATE"
      idx_tags[i]="$VT_TAGS"
    fi
  done
  sc_note "found: $vb_arn indexes=$n_listed listing=$vb_list_state unconfigured=${vb_unknown[*]:-none} tags=$([ "$vb_tags_state" = ok ] && tags_text "$vb_tags" || echo "$vb_tags_state")"
}

discover_table() {
  local phase="$1"
  tb_state=error
  tb_arn="arn:aws:dynamodb:$region:$account:table/$table"
  tb_reasons=''
  tb_dp=unknown
  tb_items=unknown
  tb_status=unknown
  tb_tags='[]'
  tb_tags_state=unknown
  sc_step "INVENTORY $phase RunLedger table $table"
  aws_call ro "$phase-describe-table" "$cli_timeout" dynamodb describe-table --table-name "$table"
  if [ "$AWS_RC" = 0 ]; then
    # Strict shape: .Table is an object with a string TableArn and TableStatus, a KeySchema array
    # of {AttributeName, KeyType} strings, a boolean DeletionProtectionEnabled (an AWS CLI too old
    # to report it is refused rather than read as "off"), Replicas absent or an array, and
    # ItemCount absent or a number. Anything else sets tb_state=error (refused; never "absent").
    local tj
    if ! tj="$(aws_jq -c '.Table
        | if type == "object" and (.TableArn | type) == "string" and .TableArn != ""
             and (.TableStatus | type) == "string"
             and (.KeySchema | type) == "array"
             and all(.KeySchema[]; type == "object" and (.AttributeName | type) == "string" and (.KeyType | type) == "string")
             and (.DeletionProtectionEnabled | type) == "boolean"
             and ((.Replicas == null) or ((.Replicas | type) == "array"))
             and ((.ItemCount == null) or ((.ItemCount | type) == "number"))
          then {Table: .} else error("describe-table response does not have the expected shape") end')"; then
      sc_note "describe-table: response not readable (missing or wrongly typed Table fields); table deletion is refused"
      return 0
    fi
    tb_state=found
    tb_arn="$(jq -r '.Table.TableArn' <<< "$tj")"
    tb_status="$(jq -r '.Table.TableStatus' <<< "$tj")"
    tb_dp="$(jq -r '.Table.DeletionProtectionEnabled' <<< "$tj")"
    tb_items="$(jq -r '.Table.ItemCount // "unknown"' <<< "$tj")"
    tb_reasons="$(jq -r '.Table as $t | [
        (if ([$t.KeySchema[] | select(.KeyType == "HASH") | .AttributeName] != ["runId"]) then "partition key is not runId (not the RunLedger schema)" else empty end),
        (if ([$t.KeySchema[] | select(.KeyType == "RANGE") | .AttributeName] != ["eventKey"]) then "sort key is not eventKey (not the RunLedger schema)" else empty end),
        (if (($t.Replicas // []) | length) > 0 then "has global-table replicas" else empty end),
        (if $t.TableStatus != "ACTIVE" then "status \($t.TableStatus), not ACTIVE" else empty end)
      ] | .[]' <<< "$tj")" || tb_reasons="describe-table response not readable"
  elif aws_err_has 'ResourceNotFoundException'; then
    tb_state=absent
    sc_note "absent"
    return 0
  else
    sc_note "describe-table failed: $(aws_err)"
    return 0
  fi
  aws_call ro "$phase-list-tags-of-resource" "$cli_timeout" dynamodb list-tags-of-resource --resource-arn "$tb_arn"
  # A missing or wrongly typed Tags field is an error (tags not readable, refused), never "no tags".
  if [ "$AWS_RC" = 0 ] && tb_tags="$(aws_jq -c "$JQ_TAGLIST"' if has("Tags") then .Tags | taglist else error("no Tags field") end')"; then
    tb_tags_state=ok
  else
    tb_tags='[]'
    tb_tags_state=error
    sc_note "list-tags-of-resource $tb_arn failed or its response is not readable as Tags"
  fi
  sc_note "found: $tb_arn status=$tb_status deletionProtection=$tb_dp itemCountApprox=$tb_items tags=$(tags_text "$tb_tags")"
}

# discover <pre|post> <inventory file>: read-only inventory of every configured resource.
discover() {
  local phase="$1" out="$2" i
  id_ok=0
  actual_account=unknown
  sc_step "INVENTORY $phase identity"
  aws_call ro "$phase-sts" "$cli_timeout" sts get-caller-identity
  if [ "$AWS_RC" = 0 ]; then
    actual_account="$(aws_jq -r '.Account | if type == "string" and . != "" then . else error("no string Account") end')" ||
      actual_account=unreadable
    if [ "$actual_account" = "$account" ]; then id_ok=1; fi
    sc_note "account $actual_account"
  else
    sc_note "sts get-caller-identity failed for profile $profile: $(aws_err)"
  fi
  if [ "$id_ok" = 1 ]; then
    discover_s3 "$phase"
    discover_vectors "$phase"
    discover_table "$phase"
  fi
  {
    printf 'schema=scholarchain-cleanup-inventory-v1\n'
    printf 'phase=%s\ntakenAt=%s\n' "$phase" "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf 'account=%s\nregion=%s\n' "$account" "$region"
    if [ "$id_ok" != 1 ]; then
      printf 'identity=MISMATCH profile resolves to %s; no resource was inspected\n' "$actual_account"
    else
      printf 'identity=verified\n'
      printf 's3-bucket\tarn:aws:s3:::%s\t%s\tregion=%s;versioning=%s;objects=%s;multipartUploads=%s;tags=%s\n' \
        "$curated" "$s3_state" "${s3_loc:-n/a}" "$s3_versioning" "$(fmt_count "$s3_total" "$s3_total_trunc")" \
        "$mpu_total" "$(tags_text "$s3_tags")"
      for i in 0 1; do
        printf 's3-prefix\t%s\t%s\tobjects=%s;multipartUploads=%s\n' "${prefix_uris[$i]}" \
          "$([ "$s3_state" = found ] && echo present || echo "$s3_state")" \
          "$(fmt_count "${pfx_count[$i]}" "${pfx_trunc[$i]}")" "${mpu_pfx[$i]}"
      done
      printf 'vector-bucket\t%s\t%s\tindexListing=%s;unconfiguredIndexes=%s;tags=%s\n' "$vb_arn" "$vb_state" \
        "$vb_list_state" "$(IFS=,; printf '%s' "${vb_unknown[*]:-none}")" \
        "$([ "$vb_tags_state" = ok ] && tags_text "$vb_tags" || echo "$vb_tags_state")"
      for i in "${!index_names[@]}"; do
        printf 'vector-index\t%s\t%s\ttags=%s\n' "${idx_arn[$i]}" "${idx_state[$i]}" \
          "$([ "${idx_tags_state[$i]}" = ok ] && tags_text "${idx_tags[$i]}" || echo "${idx_tags_state[$i]}")"
      done
      printf 'dynamodb-table\t%s\t%s\tstatus=%s;deletionProtection=%s;itemCountApprox=%s;tags=%s\n' \
        "$tb_arn" "$tb_state" "$tb_status" "$tb_dp" "$tb_items" "$(tags_text "$tb_tags")"
    fi
  } > "$out"
  sc_step "INVENTORY $phase written: $out"
  sed 's/^/    /' "$out"
  return 0
}

# ------------------------------------------------------------------ pre-cleanup inventory
export AWS_PAGER=''
sc_note "aws cli: $(aws --version 2>&1 | tr -d '\r' | head -n 1)"
discover pre "$evidence/pre-inventory.txt"

# ------------------------------------------------------------------ deletion plan
sc_step "DELETION-PLAN"
ACTIONS=()
will() { ACTIONS+=("$1"); sc_note "WILL DELETE: $1"; }
skip() { sc_note "NOTHING TO DO: $1"; }
delete_objects_total=0
s3_requested=0
if [ "$n_flags" = 0 ]; then
  sc_note "no --delete-* flag given: inventory only"
fi
if [ "$id_ok" != 1 ]; then
  refuse "profile $profile resolves to account $actual_account, not EXPECTED_ACCOUNT_ID $account; no resource was inspected"
else
  # Reasons the bucket itself may not be touched by any S3 deletion.
  s3_block=()
  if [ "$s3_state" = found ]; then
    [ "$s3_loc" = "$region" ] || s3_block+=("bucket $curated is in Region '$s3_loc', not $region")
    if [ "$s3_tags_state" = ok ]; then
      while IFS= read -r r; do
        if [ -n "$r" ]; then s3_block+=("bucket $curated $r"); fi
      done < <(tag_reasons "$s3_tags")
    else
      s3_block+=("bucket $curated tags not readable")
    fi
    [ "$s3_versioning" = Never ] ||
      s3_block+=("bucket $curated versioning is '$s3_versioning'; object versions would survive the deletion (handle it manually as a reviewed human step)")
  fi
  for i in 0 1; do
    if [ "${prefix_req[$i]}" = 1 ]; then s3_requested=1; fi
  done
  if [ -n "$req_s3_bucket" ]; then s3_requested=1; fi
  if [ "$s3_requested" = 1 ]; then
    case "$s3_state" in
      found) for r in "${s3_block[@]}"; do refuse "$r"; done ;;
      absent) ;;
      *) refuse "bucket $curated state is '$s3_state'" ;;
    esac
  fi
  for i in 0 1; do
    [ "${prefix_req[$i]}" = 1 ] || continue
    if [ "$s3_state" = absent ]; then skip "${prefix_uris[$i]} (bucket absent)"; continue; fi
    [ "$s3_state" = found ] || continue
    if [ "${pfx_count[$i]}" = error ]; then refuse "${prefix_uris[$i]}: listing failed"; continue; fi
    if [ "${pfx_trunc[$i]}" = 1 ]; then refuse "${prefix_uris[$i]} holds more than MAX_DELETE_OBJECTS=$max_objects objects"; continue; fi
    if [ "$mpu_state" != ok ] || [ "$mpu_trunc" = 1 ]; then refuse "multipart-upload listing of $curated failed or exceeds $MAX_UPLOADS_LISTED"; continue; fi
    if [ "${pfx_count[$i]}" = 0 ] && [ "${mpu_pfx[$i]}" = 0 ]; then skip "${prefix_uris[$i]} (empty)"; continue; fi
    will "s3-prefix ${prefix_uris[$i]}: ${pfx_count[$i]} objects, ${mpu_pfx[$i]} incomplete multipart uploads"
    delete_objects_total=$((delete_objects_total + pfx_count[i]))
  done
  if [ -n "$req_s3_bucket" ]; then
    if [ "$s3_state" = absent ]; then
      skip "s3 bucket $curated (absent)"
    elif [ "$s3_state" = found ]; then
      if [ "$s3_total" = error ] || [ "$s3_total_trunc" = 1 ]; then
        refuse "bucket $curated listing failed or holds more than MAX_DELETE_OBJECTS=$max_objects objects"
      else
        named_objects=0
        named_uploads=0
        for i in 0 1; do
          if [ "${prefix_req[$i]}" = 1 ] && [ "${pfx_count[$i]}" != error ]; then
            named_objects=$((named_objects + pfx_count[i]))
            named_uploads=$((named_uploads + mpu_pfx[i]))
          fi
        done
        outside=$((s3_total - named_objects))
        [ "$outside" -le 0 ] ||
          refuse "bucket $curated holds $outside objects outside the --delete-s3-prefix prefixes of this run (unknown data is never deleted)"
        if [ "$mpu_state" != ok ] || [ "$mpu_trunc" = 1 ]; then
          refuse "multipart-upload listing of $curated failed or exceeds $MAX_UPLOADS_LISTED"
        elif [ $((mpu_total - named_uploads)) -gt 0 ]; then
          refuse "bucket $curated has $((mpu_total - named_uploads)) incomplete multipart uploads outside the named prefixes"
        fi
        will "s3-bucket $curated (after its named prefixes are emptied)"
      fi
    fi
  fi
  [ "$delete_objects_total" -le "$max_objects" ] ||
    refuse "$delete_objects_total objects to delete exceed MAX_DELETE_OBJECTS=$max_objects"

  # Reasons the vector bucket and its indexes may not be touched by any vector deletion
  # (ownership and Terraform-marker checks, fail closed on unreadable tags).
  vector_requested=0
  for i in "${!index_names[@]}"; do
    if [ "${index_req[$i]}" = 1 ]; then vector_requested=1; fi
  done
  if [ -n "$req_vbucket" ]; then vector_requested=1; fi
  if [ "$vector_requested" = 1 ] && [ "$vb_state" = found ]; then
    if [ "$vb_tags_state" = ok ]; then
      while IFS= read -r r; do
        if [ -n "$r" ]; then refuse "vector bucket $vbucket $r"; fi
      done < <(vector_tag_reasons "$vb_tags")
    else
      refuse "vector bucket $vbucket tags not readable (s3vectors list-tags-for-resource, UNVERIFIED); no vector resource is deleted unless its tags are verified"
    fi
  fi
  for i in "${!index_names[@]}"; do
    [ "${index_req[$i]}" = 1 ] || continue
    case "$vb_state" in
      absent) skip "vector index ${index_names[$i]} (vector bucket absent)" ;;
      found)
        if [ "$vb_list_state" = error ]; then
          refuse "index listing of $vbucket failed"
        elif [ "${idx_state[$i]}" = found ]; then
          if [ "${idx_tags_state[$i]}" = ok ]; then
            while IFS= read -r r; do
              if [ -n "$r" ]; then refuse "vector index ${index_names[$i]} $r"; fi
            done < <(vector_tag_reasons "${idx_tags[$i]}")
          else
            refuse "vector index ${index_names[$i]} tags not readable (s3vectors list-tags-for-resource, UNVERIFIED); it is not deleted unless its tags are verified"
          fi
          will "vector-index ${idx_arn[$i]}"
        elif [ "$vb_list_state" = complete ]; then
          skip "vector index ${index_names[$i]} (absent)"
        else
          refuse "vector index ${index_names[$i]} not in a partial index listing"
        fi
        ;;
      *) refuse "vector bucket $vbucket state is '$vb_state'" ;;
    esac
  done
  if [ -n "$req_vbucket" ]; then
    case "$vb_state" in
      absent) skip "vector bucket $vbucket (absent)" ;;
      found)
        ok=1
        if [ "$vb_list_state" != complete ]; then refuse "index listing of $vbucket is $vb_list_state; the bucket is deleted only when every index is known"; ok=0; fi
        if [ "${#vb_unknown[@]}" -gt 0 ]; then refuse "vector bucket $vbucket holds indexes that are not configured: ${vb_unknown[*]}"; ok=0; fi
        for i in "${!index_names[@]}"; do
          if [ "${idx_state[$i]}" = found ] && [ "${index_req[$i]}" = 0 ]; then
            refuse "vector bucket $vbucket still holds index ${index_names[$i]}, which is not named by --delete-vector-index"
            ok=0
          fi
        done
        if [ "$ok" = 1 ]; then will "vector-bucket $vb_arn (after its named indexes)"; fi
        ;;
      *) refuse "vector bucket $vbucket state is '$vb_state'" ;;
    esac
  fi

  if [ -n "$req_table" ]; then
    case "$tb_state" in
      absent) skip "table $table (absent)" ;;
      found)
        while IFS= read -r r; do
          if [ -n "$r" ]; then refuse "table $table: $r"; fi
        done <<< "$tb_reasons"
        if [ "$tb_tags_state" = ok ]; then
          while IFS= read -r r; do
            if [ -n "$r" ]; then refuse "table $table $r"; fi
          done < <(tag_reasons "$tb_tags")
        else
          refuse "table $table tags not readable"
        fi
        if [ "$tb_dp" = true ] && [ -z "$req_disable_dp" ]; then
          refuse "table $table has deletion protection on; name it with --disable-deletion-protection $table to turn it off as part of this cleanup"
        fi
        if [ "$req_backup" = create ]; then will "dynamodb-table $table: on-demand backup first (kept and billed until a human deletes it)"; fi
        if [ "$tb_dp" = true ] && [ -n "$req_disable_dp" ]; then will "dynamodb-table $table: turn deletion protection OFF (named by --disable-deletion-protection)"; fi
        if [ "$tb_dp" != true ] && [ -n "$req_disable_dp" ]; then sc_note "deletion protection of $table is already off; --disable-deletion-protection has no effect"; fi
        if [ "$req_backup" = none ]; then sc_warn "--table-backup none: about $tb_items RunLedger items are deleted permanently"; fi
        will "dynamodb-table $tb_arn (~$tb_items items)"
        ;;
      *) refuse "table $table state is '$tb_state'" ;;
    esac
  fi
fi

{
  printf 'schema=scholarchain-cleanup-plan-v1\nmode=%s\nconfigSha256=%s\naccount=%s\nregion=%s\n' "$mode" "$config_sha" "$account" "$region"
  for a in "${ACTIONS[@]}"; do printf 'action\t%s\n' "$a"; done
  for r in "${REFUSALS[@]}"; do printf 'refusal\t%s\n' "$r"; done
} > "$evidence/deletion-plan.txt"

if [ "$execute" = 0 ] || [ "${#REFUSALS[@]}" -gt 0 ]; then
  sc_step "REFUSALS ${#REFUSALS[@]}"
  for r in "${REFUSALS[@]}"; do sc_note "- $r"; done
  status=READY
  [ "${#REFUSALS[@]}" = 0 ] || status=NOT_READY
  if [ "$execute" = 1 ]; then
    status=REFUSED
    sc_step "REFUSED: --execute deletes nothing while a refusal remains"
  elif [ "${#ACTIONS[@]}" -gt 0 ]; then
    sc_note "next (human, after reviewing pre-inventory.txt and deletion-plan.txt): add --execute --approved-config-sha256 $config_sha --account $account --region $region to the same command"
  fi
  emit_done "status=$status refusals=${#REFUSALS[@]} actions=${#ACTIONS[@]} objectsToDelete=$delete_objects_total configSha256=$config_sha aws_mutations=$mutations evidence=$evidence"
  [ "$status" = READY ] && exit 0
  exit 2
fi
if [ "${#ACTIONS[@]}" = 0 ]; then
  emit_done "status=NOTHING_TO_DO actions=0 configSha256=$config_sha aws_mutations=0 evidence=$evidence"
  exit 0
fi

# ================================================================== execute: typed confirmation
sc_step "CONFIRM ${#ACTIONS[@]} actions"
{ : < /dev/tty; } 2>/dev/null || sc_die "no terminal: the confirmation is read from /dev/tty; run this script from an interactive terminal"
phrase="DELETE ${#ACTIONS[@]} IN $account $region"
for a in "${ACTIONS[@]}"; do printf '  - %s\n' "$a" > /dev/tty; done
printf 'This cannot be undone. Type exactly "%s" within %ss, or anything else to abort:\n> ' "$phrase" "$confirm_t" > /dev/tty
answer=''
IFS= read -r -t "$confirm_t" answer < /dev/tty || sc_die "no confirmation within ${confirm_t}s; nothing was deleted"
[ "$answer" = "$phrase" ] || sc_die "the confirmation did not match; nothing was deleted"
sc_note "confirmed by the operator at $(date -u +%Y-%m-%dT%H:%M:%SZ)"
confirmed=1
executing=1

# ------------------------------------------------------------------ S3 prefixes
deleted_objects=0
aborted_uploads=0
abort_mismatch=0
for i in 0 1; do
  [ "${prefix_req[$i]}" = 1 ] && [ "$s3_state" = found ] || continue
  src="$keys_dir/pre-prefix-$i.json"
  if [ "${pfx_count[$i]}" -gt 0 ]; then
    sc_step "DELETE s3 prefix ${prefix_uris[$i]} (${pfx_count[$i]} objects)"
    batches=()
    b=0
    while IFS= read -r line; do
      b=$((b + 1))
      f="$(printf '%s/delete-%d-%06d.json' "$keys_dir" "$i" "$b")"
      printf '%s\n' "$line" > "$f"
      batches+=("$f")
    done < <(jq -c --argjson n "$S3_DELETE_BATCH" '. as $k | range(0; length; $n) as $o | {Objects: ($k[$o:$o + $n] | map({Key: .})), Quiet: true}' "$src")
    for f in "${batches[@]}"; do
      aws_call rw "delete-objects-$i-$(basename "$f" .json)" "$cli_timeout" s3api delete-objects --bucket "$curated" \
        --expected-bucket-owner "$account" --delete "file://$f"
      [ "$AWS_RC" = 0 ] || fail "delete-objects batch $f: $(aws_err)"
      # Errors absent or null (Quiet mode with no failures) is 0; a non-array Errors or an
      # unparsable response stops the run instead of counting as success.
      errs="$(aws_jq -r 'if .Errors == null then 0 elif (.Errors | type) == "array" then (.Errors | length) else error("Errors is not an array") end')" ||
        fail "delete-objects batch $f: response not readable as a delete result; stopping (VERIFY did not run; re-run the dry run)"
      [ "$errs" = 0 ] || fail "delete-objects batch $f: $errs keys not deleted (first: $(aws_jq -r '(.Errors[0] | objects | .Code | strings) // "unknown"' || echo unknown))"
      deleted_objects=$((deleted_objects + $(jq '.Objects | length' "$f")))
    done
    sc_note "deleted $deleted_objects objects so far"
  fi
  # The key and upload ID never pass through shell word splitting or jq @tsv escaping: jq writes
  # each upload as one compact JSON object per line (newlines, tabs, and backslashes inside the
  # key stay JSON-escaped), each object is stored as its own request file, and the AWS CLI reads
  # the exact Key and UploadId from it with --cli-input-json.
  # mapfile first, so no AWS CLI call inherits the jq pipe as its standard input.
  uploads=()
  mapfile -t uploads < <(jq -c --arg p "${prefix_keys[$i]}" '.[] | select(.Key | startswith($p)) | {Key, UploadId}' "$keys_dir/pre-uploads.json")
  u_n=0
  for u in "${uploads[@]}"; do
    u_n=$((u_n + 1))
    f="$(printf '%s/abort-%d-%06d.json' "$keys_dir" "$i" "$u_n")"
    printf '%s\n' "$u" > "$f"
    aws_call rw "abort-multipart-upload-$i-$u_n" "$cli_timeout" s3api abort-multipart-upload --bucket "$curated" \
      --expected-bucket-owner "$account" --cli-input-json "file://$f"
    if [ "$AWS_RC" = 0 ]; then
      aborted_uploads=$((aborted_uploads + 1))
    elif aws_err_has 'NoSuchUpload'; then
      # Not counted as done: the upload may have completed into an object, or the request named the
      # wrong key. VERIFY re-lists the uploads and objects under the prefix and fails if any remain.
      abort_mismatch=$((abort_mismatch + 1))
      sc_warn "abort-multipart-upload $f returned NoSuchUpload; recorded as a mismatch for VERIFY"
    else
      fail "abort-multipart-upload $f under ${prefix_uris[$i]}: $(aws_err)"
    fi
  done
done

# ------------------------------------------------------------------ S3 bucket
if [ -n "$req_s3_bucket" ] && [ "$s3_state" = found ]; then
  sc_step "DELETE s3 bucket $curated"
  aws_call rw delete-bucket "$cli_timeout" s3api delete-bucket --bucket "$curated" --expected-bucket-owner "$account"
  [ "$AWS_RC" = 0 ] || aws_err_has 'NoSuchBucket' || fail "delete-bucket $curated: $(aws_err)"
  aws_call ro wait-bucket-not-exists "$wait_t" s3api wait bucket-not-exists --bucket "$curated" --expected-bucket-owner "$account"
  [ "$AWS_RC" = 0 ] || { printf '==> %s TIMED OUT: bucket %s still visible: %s\n' "$SC_TAG" "$curated" "$(aws_err)" >&2; exit 124; }
fi

# ------------------------------------------------------------------ vector indexes and bucket
for i in "${!index_names[@]}"; do
  [ "${index_req[$i]}" = 1 ] && [ "${idx_state[$i]}" = found ] || continue
  n="${index_names[$i]}"
  sc_step "DELETE vector index $n"
  aws_call rw "delete-index-$n" "$cli_timeout" s3vectors delete-index --vector-bucket-name "$vbucket" --index-name "$n"
  [ "$AWS_RC" = 0 ] || aws_err_has 'NotFoundException' || fail "delete-index $n: $(aws_err)"
done
if [ -n "$req_vbucket" ] && [ "$vb_state" = found ]; then
  sc_step "DELETE vector bucket $vbucket"
  aws_call rw delete-vector-bucket "$cli_timeout" s3vectors delete-vector-bucket --vector-bucket-name "$vbucket"
  [ "$AWS_RC" = 0 ] || aws_err_has 'NotFoundException' || fail "delete-vector-bucket $vbucket: $(aws_err)"
fi

# ------------------------------------------------------------------ RunLedger table
backup_arn=none
if [ -n "$req_table" ] && [ "$tb_state" = found ]; then
  if [ "$req_backup" = create ]; then
    backup_name="$(printf '%s' "$table" | cut -c1-200)-cleanup-$stamp"
    sc_step "BACKUP table $table -> $backup_name"
    aws_call rw1 create-backup "$cli_timeout" dynamodb create-backup --table-name "$table" --backup-name "$backup_name"
    [ "$AWS_RC" = 0 ] || fail "create-backup $table: $(aws_err) (the table was not deleted)"
    backup_arn="$(aws_jq -r '.BackupDetails.BackupArn | if type == "string" and . != "" then . else error("no string BackupArn") end')" ||
      fail "create-backup $table: response has no string BackupDetails.BackupArn (the table was not deleted; a backup may exist, see $AWS_JSON)"
    deadline=$(($(date +%s) + wait_t))
    while :; do
      aws_call ro describe-backup "$cli_timeout" dynamodb describe-backup --backup-arn "$backup_arn"
      bstat=UNKNOWN
      if [ "$AWS_RC" = 0 ]; then
        bstat="$(aws_jq -r '.BackupDescription.BackupDetails.BackupStatus | if type == "string" then . else error("no string BackupStatus") end')" ||
          bstat=UNKNOWN
      fi
      sc_note "backup status: $bstat"
      [ "$bstat" != AVAILABLE ] || break
      [ "$bstat" != DELETED ] || fail "backup $backup_arn was deleted before it became AVAILABLE (the table was not deleted)"
      [ "$(date +%s)" -lt "$deadline" ] || { printf '==> %s TIMED OUT: backup not AVAILABLE within %ss; the table was not deleted\n' "$SC_TAG" "$wait_t" >&2; exit 124; }
      sleep 10
    done
  fi
  if [ "$tb_dp" = true ]; then
    sc_step "DISABLE deletion protection of $table (named by --disable-deletion-protection)"
    aws_call rw update-table "$cli_timeout" dynamodb update-table --table-name "$table" --no-deletion-protection-enabled
    [ "$AWS_RC" = 0 ] || fail "update-table $table (deletion protection off): $(aws_err)"
    aws_call ro wait-table-active "$wait_t" dynamodb wait table-exists --table-name "$table"
    [ "$AWS_RC" = 0 ] || { printf '==> %s TIMED OUT: table %s not ACTIVE after the update\n' "$SC_TAG" "$table" >&2; exit 124; }
  fi
  sc_step "DELETE table $table"
  aws_call rw delete-table "$cli_timeout" dynamodb delete-table --table-name "$table"
  [ "$AWS_RC" = 0 ] || aws_err_has 'ResourceNotFoundException' || fail "delete-table $table: $(aws_err)"
  aws_call ro wait-table-not-exists "$wait_t" dynamodb wait table-not-exists --table-name "$table"
  [ "$AWS_RC" = 0 ] || { printf '==> %s TIMED OUT: table %s still exists\n' "$SC_TAG" "$table" >&2; exit 124; }
fi

# ------------------------------------------------------------------ post-cleanup inventory and verification
post_written=1
discover post "$evidence/post-inventory.txt"
sc_step "VERIFY"
left=()
if [ "$id_ok" != 1 ]; then left+=("post-cleanup identity check failed"); fi
for i in 0 1; do
  [ "${prefix_req[$i]}" = 1 ] && [ "$s3_state" != absent ] || continue
  if [ "${pfx_count[$i]}" != 0 ]; then left+=("${prefix_uris[$i]} objects=${pfx_count[$i]}"); fi
  # Remaining incomplete multipart uploads under the named prefix (re-listed by the post inventory).
  if [ "$mpu_state" != ok ] || [ "$mpu_trunc" = 1 ]; then
    left+=("${prefix_uris[$i]} multipart-upload listing state=$mpu_state truncated=$mpu_trunc")
  elif [ "${mpu_pfx[$i]}" != 0 ]; then
    left+=("${prefix_uris[$i]} multipartUploads=${mpu_pfx[$i]}")
  fi
done
if [ "$abort_mismatch" -gt 0 ]; then
  sc_note "$abort_mismatch abort-multipart-upload calls returned NoSuchUpload; re-verified above against the post-cleanup listing"
fi
if [ -n "$req_s3_bucket" ] && [ "$s3_state" != absent ]; then left+=("s3 bucket $curated state=$s3_state"); fi
for i in "${!index_names[@]}"; do
  if [ "${index_req[$i]}" = 1 ] && [ "${idx_state[$i]}" != absent ]; then left+=("vector index ${index_names[$i]} state=${idx_state[$i]}"); fi
done
if [ -n "$req_vbucket" ] && [ "$vb_state" != absent ]; then left+=("vector bucket $vbucket state=$vb_state"); fi
if [ -n "$req_table" ] && [ "$tb_state" != absent ]; then left+=("table $table state=$tb_state"); fi
final=COMPLETE
rc=0
if [ "${#left[@]}" -gt 0 ]; then
  final=INCOMPLETE
  rc=1
  for l in "${left[@]}"; do sc_warn "still present: $l"; done
fi
executing=0
emit_done "status=$final actions=${#ACTIONS[@]} deletedObjects=$deleted_objects abortedUploads=$aborted_uploads abortNoSuchUpload=$abort_mismatch stillPresent=${#left[@]} tableBackup=$backup_arn configSha256=$config_sha aws_mutations=$mutations evidence=$evidence"
exit "$rc"
