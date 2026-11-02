#!/usr/bin/env bash
# Fetch DBLP XML metadata, a bounded sample prefix, or (explicitly) the full dump.
# Owner: dataset-engineer. Manifest entry: datasets.dblp in datasets/dataset-manifest.yaml.
#
# Modes (default --plan, which makes no network calls):
#   --plan                    Print what each mode would fetch and exit.
#   --sample [--max-bytes N]  Fetch dblp.xml.gz.md5 and dblp.dtd (small, capped) plus the first N
#                             bytes of dblp.xml.gz (default 8 MiB, ceiling 256 MiB).
#   --full --confirm-full     Fetch the complete dblp.xml.gz (about 1.0 GB), verify it against the
#                             published MD5, test the gzip stream, and record SHA-256.
# Options:
#   --out DIR                 Output root (default ${SCHOLARCHAIN_DATASETS_DIR:-datasets/downloads}).
#   -h, --help                Show this help.
#
# Output layout (content addressed, so re-runs are idempotent and a monthly replacement of the dump
# lands in a new directory instead of overwriting the previous snapshot):
#   <out>/dblp/md5=<published-md5>/dblp.xml.gz[.provenance]                    kind=full
#   <out>/dblp/md5=<published-md5>/samples/dblp.xml.gz.prefix-<N>[.provenance]  kind=byte-range-prefix
#   <out>/dblp/md5=<published-md5>/dblp.dtd, dblp.xml.gz.md5
# Samples live in samples/ under a different name; the full-dump skip also requires kind=full in
# the provenance, so a sample prefix is never taken for the complete dump.
# Copy the values in the .provenance files into the manifest (integrity and snapshot fields).
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-dblp"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

BASE_URL="https://dblp.org/xml"
DUMP_URL="$BASE_URL/dblp.xml.gz"
MD5_URL="$BASE_URL/dblp.xml.gz.md5"
DTD_URL="$BASE_URL/dblp.dtd"
MD5_FILE_MAX_BYTES=4096

usage() { sed -n '2,22p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

OUT=""
MAX_BYTES="$DS_SAMPLE_DEFAULT_BYTES"
while [ $# -gt 0 ]; do
  if ds_parse_mode_flag "$1"; then shift; continue; fi
  case "$1" in
    --out) OUT="${2:?--out needs a directory}"; shift 2 ;;
    --max-bytes) MAX_BYTES="${2:?--max-bytes needs a number}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_check_sample_bytes "$MAX_BYTES"
OUT="${OUT:-$(ds_downloads_dir)}"

plan() {
  cat <<EOF
DBLP fetch plan (no network calls were made)
  output root      : $OUT/dblp/md5=<published-md5>/
  --sample fetches : $MD5_URL (cap $MD5_FILE_MAX_BYTES bytes)
                     $DTD_URL (cap $DS_SMALL_FILE_MAX_BYTES bytes)
                     first $MAX_BYTES bytes of $DUMP_URL (byte-range prefix, not MD5-verifiable)
  --full --confirm-full fetches the complete $DUMP_URL (about 1.0 GB per the human check on
                     2026-10-31), verifies the published MD5, runs gzip -t, and records SHA-256.
  Then run: bash datasets/scripts/make-samples.sh --dataset dblp --in <downloaded file>
EOF
}

if [ "$DS_MODE" = plan ]; then
  plan
  exit 0
fi

ds_require_network_mode
mkdir -p "$OUT/dblp"
STAGE="$OUT/dblp/.staging"
mkdir -p "$STAGE"

ds_log "fetching published MD5 (capped at $MD5_FILE_MAX_BYTES bytes)"
ds_net_get_small "$MD5_URL" "$STAGE/dblp.xml.gz.md5" "$MD5_FILE_MAX_BYTES"
PUBLISHED_MD5="$(awk 'NR==1{print tolower($1)}' "$STAGE/dblp.xml.gz.md5")"
[[ "$PUBLISHED_MD5" =~ ^[0-9a-f]{32}$ ]] || ds_die "unexpected content in dblp.xml.gz.md5 (no 32-hex digest on line 1)"

DIR="$OUT/dblp/md5=$PUBLISHED_MD5"
mkdir -p "$DIR"
mv -f "$STAGE/dblp.xml.gz.md5" "$DIR/dblp.xml.gz.md5"
LAST_MODIFIED="$(ds_net_last_modified "$DUMP_URL" || true)"

if ds_provenance_matches "$DIR/dblp.dtd"; then
  ds_log "dblp.dtd already present and verified; skipping"
else
  ds_net_get_small "$DTD_URL" "$DIR/dblp.dtd" "$DS_SMALL_FILE_MAX_BYTES"
  ds_write_provenance "$DIR/dblp.dtd" "source_url=$DTD_URL"
fi

if [ "$DS_MODE" = sample ]; then
  mkdir -p "$DIR/samples"
  PREFIX="$DIR/samples/dblp.xml.gz.prefix-$MAX_BYTES"
  if ds_provenance_matches "$PREFIX" && ds_provenance_field_is "$PREFIX" kind byte-range-prefix; then
    ds_log "sample prefix already present and verified: $PREFIX"
  else
    ds_log "fetching the first $MAX_BYTES bytes of $DUMP_URL"
    ds_net_get_prefix "$DUMP_URL" "$PREFIX" "$MAX_BYTES"
    ds_write_provenance "$PREFIX" "source_url=$DUMP_URL" "kind=byte-range-prefix" \
      "prefix_bytes_requested=$MAX_BYTES" "full_file_published_md5=$PUBLISHED_MD5" \
      "upstream_last_modified=$LAST_MODIFIED"
  fi
  ds_log "done. Next: bash datasets/scripts/make-samples.sh --dataset dblp --in '$PREFIX'"
  exit 0
fi

# --full --confirm-full
DUMP="$DIR/dblp.xml.gz"
if [ -f "$DUMP" ] && ds_provenance_field_is "$DUMP" kind full && ds_provenance_matches "$DUMP" \
  && [ "$(ds_md5 "$DUMP")" = "$PUBLISHED_MD5" ]; then
  ds_log "full dump already present and matches the published MD5; nothing to do"
  exit 0
fi
ds_log "downloading the full DBLP dump (about 1.0 GB) to $DUMP"
ds_net_get_full "$DUMP_URL" "$DUMP"
ACTUAL_MD5="$(ds_md5 "$DUMP")"
if [ "$ACTUAL_MD5" != "$PUBLISHED_MD5" ]; then
  mv -f "$DUMP" "$DUMP.md5-mismatch"
  ds_die "MD5 mismatch: published $PUBLISHED_MD5, downloaded $ACTUAL_MD5 (the dump may have been replaced during download; file kept as $DUMP.md5-mismatch for inspection)"
fi
ds_require_cmd gzip
gzip -t "$DUMP" || ds_die "gzip -t failed for $DUMP"
ds_write_provenance "$DUMP" "source_url=$DUMP_URL" "kind=full" "published_md5=$PUBLISHED_MD5" \
  "md5_verified=true" "gzip_test=passed" "upstream_last_modified=$LAST_MODIFIED"
ds_log "full dump verified. Record sha256, published_md5, retrieved_at_utc, and upstream_last_modified from $DUMP.provenance in the manifest."
