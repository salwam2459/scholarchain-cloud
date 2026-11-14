#!/usr/bin/env bash
# archive-evidence.sh - seal one evidence directory as a checksummed archive, optionally upload it.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer and experiment-engineer
#   (docs/agents.md section 6, permission ask).
#
# WHAT IT DOES
#   1. writes SHA256SUMS over every file of the evidence directory (sorted, relative paths)
#   2. creates <dir>.tar.gz next to it and <dir>.tar.gz.sha256; refuses if either exists
#   3. --upload-uri s3://<bucket>/<prefix> --execute: create-only upload of the archive and its
#      checksum (refuses when the key already exists); SSE comes from the bucket default (KMS)
# NEVER: modify or delete the evidence directory or any file in it, overwrite an archive or an
#   S3 object, include anything outside the directory, or read secrets.
#
# USAGE: bash scripts/archive-evidence.sh --dir <evidence dir> [--upload-uri s3://bucket/prefix --execute]
# Environment for upload: AWS_PROFILE, SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, AWS_REGION.
# Exit codes: 0 archived (and uploaded); 1 failure; 2 refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[archive-evidence]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

dir=''
upload=''
execute=0
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dir) need_value "$@"; dir="$2"; shift 2 ;;
    --upload-uri) need_value "$@"; upload="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$dir" ] || sc_die "--dir <evidence dir> is required"
dc_require_tools tar sha256sum find sort timeout
case "$dir" in /*) ;; *) sc_die "--dir must be an absolute path" ;; esac
dir="${dir%/}"
[ -d "$dir" ] || sc_die "not a directory: $dir"
! sc_is_inside_repo "$dir" || sc_die "evidence directories live outside the repository"
archive="$dir.tar.gz"
[ ! -e "$archive" ] && [ ! -e "$archive.sha256" ] || sc_die "archive already exists: $archive"
[ ! -e "$dir/SHA256SUMS" ] || sc_die "$dir/SHA256SUMS already exists (already sealed?)"

dc_step SEAL
(cd "$dir" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$dir/SHA256SUMS"
files="$(wc -l < "$dir/SHA256SUMS" | tr -d ' ')"
dc_ok "SEAL files=$files"

dc_step ARCHIVE
tar -C "$(dirname "$dir")" -czf "$archive" "$(basename "$dir")"
sha="$(sc_sha256 "$archive")"
printf '%s  %s\n' "$sha" "$(basename "$archive")" > "$archive.sha256"
dc_ok "ARCHIVE $archive sha256=$sha"

if [ -n "$upload" ]; then
  sc_match --upload-uri "$upload" "$SC_S3_URI_RE" "an s3://bucket/prefix URI without a trailing slash"
  bucket="${upload#s3://}"; prefix="${bucket#*/}"; bucket="${bucket%%/*}"
  [ "$prefix" != "$bucket" ] || prefix=''
  key="${prefix:+$prefix/}$(basename "$archive")"
  if [ "$execute" = 0 ]; then
    sc_note "dry run: would upload s3://$bucket/$key and s3://$bucket/$key.sha256 (create-only)"
  else
    dc_require_tools aws
    dc_only_profile_credentials
    account="$(dc_expected_account)"
    region="${AWS_REGION:-}"
    [[ "$region" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || sc_die "AWS_REGION must be set for the upload"
    a() { timeout --kill-after=10s 600 aws --profile "$AWS_PROFILE" --region "$region" --cli-connect-timeout 15 "$@"; }
    dc_step UPLOAD
    for k in "$key" "$key.sha256"; do
      if a s3api head-object --bucket "$bucket" --key "$k" --expected-bucket-owner "$account" > /dev/null 2>&1; then
        sc_die "s3://$bucket/$k already exists; archives are create-only"
      fi
    done
    a s3api put-object --bucket "$bucket" --key "$key" --body "$archive" --expected-bucket-owner "$account" \
      --checksum-algorithm SHA256 --if-none-match '*' > /dev/null || dc_fail "UPLOAD put-object $key failed"
    a s3api put-object --bucket "$bucket" --key "$key.sha256" --body "$archive.sha256" --expected-bucket-owner "$account" \
      --if-none-match '*' > /dev/null || dc_fail "UPLOAD put-object $key.sha256 failed"
    dc_ok "UPLOAD s3://$bucket/$key"
  fi
fi

printf 'DONE status=ARCHIVED archive=%s sha256=%s files=%s uploaded=%s\n' "$archive" "$sha" "$files" \
  "$([ -n "$upload" ] && [ "$execute" = 1 ] && echo yes || echo no)"
