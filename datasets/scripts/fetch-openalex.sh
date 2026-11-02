#!/usr/bin/env bash
# Fetch a bounded slice of the OpenAlex snapshot from the public s3://openalex bucket.
# Owner: dataset-engineer. Manifest entry: datasets.openalex in datasets/dataset-manifest.yaml.
#
# The full snapshot is about 1.5 TB. This script never lists or syncs a prefix and never fetches
# the whole corpus. It fetches only the object keys you name explicitly. Access is anonymous
# (--no-sign-request), so no AWS credentials are read or needed.
#
# Modes (default --plan, which makes no network calls):
#   --plan                          Print the plan and the manual listing commands, then exit.
#   --sample --key KEY [--key ...]  For each key: read size and ETag (head-object), then fetch at
#            [--max-bytes N]        most N bytes from the start of the object (default 8 MiB,
#                                   ceiling 256 MiB). Objects no larger than N are fetched whole.
#   --full --confirm-full --key KEY Fetch the named objects completely (at most 20 keys per run).
#   --license-key KEY               Also fetch this small object (for example the snapshot license
#                                   file), refusing anything over 1 MiB. Works with --sample/--full.
# Options:
#   --out DIR                       Output root (default ${SCHOLARCHAIN_DATASETS_DIR:-datasets/downloads}).
#   -h, --help                      Show this help.
#
# Output (samples and complete objects never share a path):
#   --sample        <out>/openalex/samples/<key>.sample-prefix-<N>   kind=byte-range-prefix or
#                                                                   kind=sample-complete-object
#   --full          <out>/openalex/full/<key>                        kind=full
#   --license-key   <out>/openalex/small/<key>                       kind=small-complete-object
# Each data file has a .provenance file (size, ETag, SHA-256, kind, retrieval time). A re-run skips
# a file only when its provenance has the expected kind, matches the bytes on disk, and carries the
# current remote ETag. A full run never reuses a sample.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-openalex"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

BUCKET="openalex"
MAX_KEYS=20

usage() { sed -n '2,28p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

OUT=""
MAX_BYTES="$DS_SAMPLE_DEFAULT_BYTES"
KEYS=()
LICENSE_KEY=""
while [ $# -gt 0 ]; do
  if ds_parse_mode_flag "$1"; then shift; continue; fi
  case "$1" in
    --key) KEYS+=("${2:?--key needs an object key}"); shift 2 ;;
    --license-key) LICENSE_KEY="${2:?--license-key needs an object key}"; shift 2 ;;
    --out) OUT="${2:?--out needs a directory}"; shift 2 ;;
    --max-bytes) MAX_BYTES="${2:?--max-bytes needs a number}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_check_sample_bytes "$MAX_BYTES"
OUT="${OUT:-$(ds_downloads_dir)}"
[ "${#KEYS[@]}" -le "$MAX_KEYS" ] || ds_die "at most $MAX_KEYS keys per run (got ${#KEYS[@]})"

valid_key() {
  # Object keys only: no bucket URI, no traversal, no wildcard, no leading slash.
  [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9._=/-]*$ ]] && [[ "$1" != *..* ]]
}
for k in "${KEYS[@]}" ${LICENSE_KEY:+"$LICENSE_KEY"}; do
  valid_key "$k" || ds_die "invalid object key '$k' (give a key such as data/jsonl/works/<partition>/<file>, not an s3:// URI)"
done

if [ "$DS_MODE" = plan ]; then
  cat <<EOF
OpenAlex fetch plan (no network calls were made)
  bucket           : s3://$BUCKET (anonymous, --no-sign-request; human-verified 2026-10-31)
  sample output    : $OUT/openalex/samples/<key>.sample-prefix-$MAX_BYTES
  full output      : $OUT/openalex/full/<key>
  keys requested   : $( [ "${#KEYS[@]}" -gt 0 ] && printf '%s ' "${KEYS[@]}" || printf '%s' '<none; pass --key>')
  license key      : ${LICENSE_KEY:-<none; pass --license-key>}
  --sample         : head-object, then a byte-range GET of at most $MAX_BYTES bytes per key
  --full --confirm-full : complete GET of each named key (at most $MAX_KEYS keys); samples are never reused
Choose keys manually first (read-only listing, run by the human, not by this script):
  aws s3 ls --no-sign-request s3://$BUCKET/
  aws s3 ls --no-sign-request s3://$BUCKET/data/jsonl/
Then run: bash datasets/scripts/make-samples.sh --dataset openalex --in <downloaded file>
EOF
  exit 0
fi

ds_require_network_mode
[ "${#KEYS[@]}" -gt 0 ] || [ -n "$LICENSE_KEY" ] || ds_die "no --key or --license-key given"
ds_require_cmd aws

head_field() {
  aws s3api head-object --no-sign-request --bucket "$BUCKET" --key "$1" --query "$2" --output text
}

# fetch_object <key> <cap> <small|sample|full>
fetch_object() {
  local key="$1" cap="$2" role="$3" dest size etag want_kind md5_note=""
  size="$(head_field "$key" ContentLength)"
  etag="$(head_field "$key" ETag | tr -d '"')"
  ds_is_uint "$size" || ds_die "could not read the size of s3://$BUCKET/$key"
  case "$role" in
    small)
      dest="$OUT/openalex/small/$key"
      want_kind="small-complete-object"
      [ "$size" -le "$cap" ] || ds_die "s3://$BUCKET/$key is $size bytes, above the $cap byte cap for small files"
      ;;
    sample)
      dest="$OUT/openalex/samples/$key.sample-prefix-$cap"
      if [ "$size" -gt "$cap" ]; then want_kind="byte-range-prefix"; else want_kind="sample-complete-object"; fi
      ;;
    full)
      dest="$OUT/openalex/full/$key"
      want_kind="full"
      ;;
    *) ds_die "internal error: unknown role $role" ;;
  esac
  if ds_provenance_matches "$dest" && ds_provenance_field_is "$dest" kind "$want_kind" \
    && grep -qx "etag=$etag" "$dest.provenance"; then
    ds_log "already present and verified ($want_kind): $dest"
    return 0
  fi
  mkdir -p "$(dirname "$dest")"
  if [ "$want_kind" = byte-range-prefix ]; then
    ds_log "fetching bytes 0-$((cap - 1)) of s3://$BUCKET/$key ($size bytes in total) as a sample"
    aws s3api get-object --no-sign-request --bucket "$BUCKET" --key "$key" \
      --range "bytes=0-$((cap - 1))" "$dest.part" > /dev/null
    [ "$(ds_size "$dest.part")" -le "$cap" ] || { rm -f "$dest.part"; ds_die "range GET returned more than $cap bytes"; }
    mv -f "$dest.part" "$dest"
    ds_write_provenance "$dest" "source=s3://$BUCKET/$key" "kind=byte-range-prefix" \
      "object_size_bytes=$size" "etag=$etag"
    return 0
  fi
  ds_log "fetching all $size bytes of s3://$BUCKET/$key ($want_kind)"
  aws s3api get-object --no-sign-request --bucket "$BUCKET" --key "$key" "$dest.part" > /dev/null
  [ "$(ds_size "$dest.part")" = "$size" ] || { rm -f "$dest.part"; ds_die "size mismatch for $key"; }
  # A single-part S3 ETag is usually the MD5 of the object (UNVERIFIED for this bucket's
  # encryption settings); a multipart ETag contains '-' and is not. A mismatch fails closed.
  if [[ "$etag" =~ ^[0-9a-f]{32}$ ]]; then
    [ "$(ds_md5 "$dest.part")" = "$etag" ] || { mv -f "$dest.part" "$dest.etag-mismatch"; ds_die "ETag/MD5 mismatch for $key"; }
    md5_note="etag_md5_verified=true"
  else
    md5_note="etag_md5_verified=not-applicable-multipart"
  fi
  mv -f "$dest.part" "$dest"
  ds_write_provenance "$dest" "source=s3://$BUCKET/$key" "kind=$want_kind" \
    "object_size_bytes=$size" "etag=$etag" "$md5_note"
}

if [ -n "$LICENSE_KEY" ]; then
  fetch_object "$LICENSE_KEY" "$DS_SMALL_FILE_MAX_BYTES" small
fi
for k in "${KEYS[@]}"; do
  if [ "$DS_MODE" = sample ]; then
    fetch_object "$k" "$MAX_BYTES" sample
  else
    fetch_object "$k" 0 full
  fi
done
ds_log "done. Next: bash datasets/scripts/make-samples.sh --dataset openalex --in <file under $OUT/openalex>"
