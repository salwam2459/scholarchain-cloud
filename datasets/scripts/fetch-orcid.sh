#!/usr/bin/env bash
# Fetch a bounded prefix of (or, explicitly, a complete file from) the ORCID 2025 public data file.
# Owner: dataset-engineer. Manifest entry: datasets.orcid in datasets/dataset-manifest.yaml.
#
# The dataset landing page is https://doi.org/10.23640/07243.30375589.v1 (human-verified
# 2026-10-31). The individual file download URLs, names, sizes, and checksums are NOT recorded in
# the manifest yet (UNVERIFIED), so this script never guesses them: you pass the URL you copied
# from the landing page.
#
# Modes (default --plan, which makes no network calls):
#   --plan                                   Print the plan and exit.
#   --sample --url URL --name NAME           Fetch the first N bytes (--max-bytes, default 8 MiB,
#            [--max-bytes N]                 ceiling 256 MiB) of the file at URL.
#   --full --confirm-full --url URL --name NAME [--expected-md5 HEX] [--max-full-bytes N]
#                                            Fetch the complete file with a hard size limit
#                                            (--max-full-bytes, default 64 MiB, fixed ceiling
#                                            200 GiB). The file sizes are UNVERIFIED, so the human
#                                            raises the limit once the size is known. Needs at least
#                                            max(60 GiB, limit) free on the destination file system
#                                            (checked offline with df before any network call; fails
#                                            closed if df gives no usable figure). If the landing
#                                            page shows an MD5, pass it to have it verified.
# Options:
#   --out DIR                                Output root (default ${SCHOLARCHAIN_DATASETS_DIR:-datasets/downloads}).
#   -h, --help                               Show this help.
# The limit can also be set with SCHOLARCHAIN_ORCID_MAX_FULL_BYTES; the flag wins.
#
# Output (samples and complete files never share a path):
#   --sample   <out>/orcid/samples/<name>.prefix-<N>   kind=byte-range-prefix
#   --full     <out>/orcid/full/<name>                 kind=full
# A re-run skips only when the provenance has the expected kind and exactly the given --url as
# source_url, and the SHA-256 matches the bytes on disk. The same --name with another --url is
# downloaded again (and replaces the earlier file).
#
# PRIVACY: ORCID records are personal data. Downloads stay local or in the private raw bucket and
# are never committed. Derived samples must go through make-samples.sh --dataset orcid, which keeps
# only the allowlist documented in datasets/schemas/orcid.md.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-orcid"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

LANDING_PAGE="https://doi.org/10.23640/07243.30375589.v1"
FULL_DEFAULT_BYTES=$((64 * 1024 * 1024))
FULL_CEILING_BYTES=$((200 * 1024 * 1024 * 1024))
MIN_FREE_BYTES=$((60 * 1024 * 1024 * 1024))

usage() { sed -n '2,37p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

OUT=""
MAX_BYTES="$DS_SAMPLE_DEFAULT_BYTES"
MAX_FULL_BYTES="${SCHOLARCHAIN_ORCID_MAX_FULL_BYTES:-$FULL_DEFAULT_BYTES}"
URL=""
NAME=""
EXPECTED_MD5=""
while [ $# -gt 0 ]; do
  if ds_parse_mode_flag "$1"; then shift; continue; fi
  case "$1" in
    --url) URL="${2:?--url needs a URL}"; shift 2 ;;
    --name) NAME="${2:?--name needs a file name}"; shift 2 ;;
    --expected-md5) EXPECTED_MD5="$(printf '%s' "${2:?--expected-md5 needs a digest}" | tr 'A-F' 'a-f')"; shift 2 ;;
    --max-full-bytes) MAX_FULL_BYTES="${2:?--max-full-bytes needs a number}"; shift 2 ;;
    --out) OUT="${2:?--out needs a directory}"; shift 2 ;;
    --max-bytes) MAX_BYTES="${2:?--max-bytes needs a number}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_check_sample_bytes "$MAX_BYTES"
ds_is_uint "$MAX_FULL_BYTES" && [ "$MAX_FULL_BYTES" -ge 1 ] \
  || ds_die "--max-full-bytes must be a positive integer, got '$MAX_FULL_BYTES'"
[ "$MAX_FULL_BYTES" -le "$FULL_CEILING_BYTES" ] \
  || ds_die "--max-full-bytes $MAX_FULL_BYTES exceeds the fixed ceiling $FULL_CEILING_BYTES"
OUT="${OUT:-$(ds_downloads_dir)}"
if [ -n "$URL" ]; then
  [[ "$URL" =~ ^https://[A-Za-z0-9.-]+/ ]] || ds_die "--url must be an https URL"
fi
if [ -n "$NAME" ]; then
  [[ "$NAME" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] || ds_die "--name must be a plain file name"
  [[ "$NAME" != *.prefix-* ]] || ds_die "--name must not contain '.prefix-' (reserved for sample files)"
fi
if [ -n "$EXPECTED_MD5" ]; then
  [[ "$EXPECTED_MD5" =~ ^[0-9a-f]{32}$ ]] || ds_die "--expected-md5 must be 32 hex characters"
fi

if [ "$DS_MODE" = plan ]; then
  cat <<EOF
ORCID fetch plan (no network calls were made)
  landing page     : $LANDING_PAGE
  file URL         : ${URL:-<none; copy a file URL from the landing page and pass --url>}
  local name       : ${NAME:-<none; pass --name>}
  sample output    : $OUT/orcid/samples/<name>.prefix-$MAX_BYTES plus .provenance
  full output      : $OUT/orcid/full/<name> plus .provenance
  --sample         : first $MAX_BYTES bytes only (byte-range prefix; whole-file checksums cannot be verified)
  --full --confirm-full : complete file, hard limit $MAX_FULL_BYTES bytes (ceiling $FULL_CEILING_BYTES),
                     needs at least max($MIN_FREE_BYTES, limit) bytes free on the destination;
                     MD5 verified when --expected-md5 is given; gzip -t for .gz
Then run: bash datasets/scripts/make-samples.sh --dataset orcid --in <downloaded file>
EOF
  exit 0
fi

ds_require_network_mode
[ -n "$URL" ] || ds_die "--url is required outside --plan"
[ -n "$NAME" ] || ds_die "--name is required outside --plan"
if [ "$DS_MODE" = sample ]; then
  DEST="$OUT/orcid/samples/$NAME.prefix-$MAX_BYTES"
  if ds_provenance_field_is "$DEST" kind byte-range-prefix && ds_provenance_field_is "$DEST" source_url "$URL" \
    && ds_provenance_matches "$DEST"; then
    ds_log "sample prefix already present and verified: $DEST"
    exit 0
  fi
  mkdir -p "$OUT/orcid/samples"
  ds_net_get_prefix "$URL" "$DEST" "$MAX_BYTES"
  ds_write_provenance "$DEST" "source_url=$URL" "landing_page=$LANDING_PAGE" \
    "kind=byte-range-prefix" "prefix_bytes_requested=$MAX_BYTES"
  ds_log "done. Next: bash datasets/scripts/make-samples.sh --dataset orcid --in '$DEST'"
  exit 0
fi

# --full --confirm-full
DEST="$OUT/orcid/full/$NAME"
if ds_provenance_field_is "$DEST" kind full && ds_provenance_field_is "$DEST" source_url "$URL" \
  && ds_provenance_matches "$DEST" \
  && { [ -z "$EXPECTED_MD5" ] || [ "$(ds_md5 "$DEST")" = "$EXPECTED_MD5" ]; }; then
  ds_log "already present and verified: $DEST"
  exit 0
fi
NEED_FREE="$MIN_FREE_BYTES"
[ "$MAX_FULL_BYTES" -le "$NEED_FREE" ] || NEED_FREE="$MAX_FULL_BYTES"
ds_require_free_space "$DEST" "$NEED_FREE"
mkdir -p "$OUT/orcid/full"
ds_log "downloading $URL (hard limit $MAX_FULL_BYTES bytes) to $DEST"
ds_net_get_capped "$URL" "$DEST" "$MAX_FULL_BYTES"
MD5_NOTE="md5_verified=not-provided"
if [ -n "$EXPECTED_MD5" ]; then
  ACTUAL="$(ds_md5 "$DEST")"
  [ "$ACTUAL" = "$EXPECTED_MD5" ] || { mv -f "$DEST" "$DEST.md5-mismatch"; ds_die "MD5 mismatch: expected $EXPECTED_MD5, got $ACTUAL"; }
  MD5_NOTE="md5_verified=true"
fi
GZ_NOTE="gzip_test=not-applicable"
if [[ "$NAME" == *.gz ]]; then
  ds_require_cmd gzip
  gzip -t "$DEST" || ds_die "gzip -t failed for $DEST"
  GZ_NOTE="gzip_test=passed"
fi
ds_write_provenance "$DEST" "source_url=$URL" "landing_page=$LANDING_PAGE" "kind=full" \
  "max_full_bytes=$MAX_FULL_BYTES" "expected_md5=${EXPECTED_MD5:-none}" "$MD5_NOTE" "$GZ_NOTE"
ds_log "done. Record size_bytes, sha256, and retrieved_at_utc from $DEST.provenance in the manifest."
