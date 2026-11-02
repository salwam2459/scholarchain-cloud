#!/usr/bin/env bash
# Fetch the Crossref 2025 public data file over plain HTTPS from a direct URL recorded in the
# manifest, or inventory files the human already has. Owner: dataset-engineer. Manifest entry:
# datasets.crossref (field source.direct_download).
#
# The DOI https://doi.org/10.13003/87bfgcee6g (human-verified 2026-10-31: 197 GB, with a 24 MB sample
# of 100 files) leads to a peer-to-peer distribution page. This script never starts a peer-to-peer
# client. It downloads only from a direct HTTPS URL that the human recorded in the manifest with
# status VERIFIED. No such URL is recorded yet, so every network mode currently prints manual
# instructions and exits with status 3 without any network call.
#
# Modes (default --plan, which makes no network calls):
#   --plan                       Print the plan and the manifest URL status, then exit.
#   --sample [--max-bytes N]     Fetch the first N bytes (default 8 MiB, ceiling 256 MiB) of the
#            [--target T]        target file.
#   --full --confirm-full        Fetch the target file completely, with a hard size limit
#            [--target T]        (--max-full-bytes, default 64 MiB, fixed ceiling 200 GiB) and only
#            [--max-full-bytes N] if the destination file system has at least max(60 GiB, limit)
#                                free (checked offline with df before any network call; fails
#                                closed if df gives no usable figure).
#   --inventory DIR              Offline: gzip -t and SHA-256 every *.jsonl.gz under DIR and write
#                                DIR/INVENTORY.sha256. No network.
# Options:
#   --target sample-file|full-file  Which manifest URL to use (default sample-file, the 24 MB
#                                sample; full-file is the 197 GB file).
#   --out DIR                    Output root (default ${SCHOLARCHAIN_DATASETS_DIR:-datasets/downloads}).
#   --manifest FILE              Manifest to read the URL from (default datasets/dataset-manifest.yaml;
#                                used by the offline validator with a stub manifest).
#   -h, --help                   Show this help.
# The limit can also be set with SCHOLARCHAIN_CROSSREF_MAX_FULL_BYTES; the flag wins.
#
# Output (samples, complete files, and the two targets never share a path):
#   --sample   <out>/crossref/<target>/samples/<file>.prefix-<N>   kind=byte-range-prefix
#   --full     <out>/crossref/<target>/full/<file>                 kind=full
# A re-run skips only when the provenance has the expected kind, target=<target>, and exactly the
# manifest URL as source_url, and the SHA-256 matches the bytes on disk.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-crossref"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

DOI_URL="https://doi.org/10.13003/87bfgcee6g"
FULL_DEFAULT_BYTES=$((64 * 1024 * 1024))
FULL_CEILING_BYTES=$((200 * 1024 * 1024 * 1024))
MIN_FREE_BYTES=$((60 * 1024 * 1024 * 1024))
EXIT_MANUAL=3

usage() { sed -n '2,36p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

OUT=""
MAX_BYTES="$DS_SAMPLE_DEFAULT_BYTES"
MAX_FULL_BYTES="${SCHOLARCHAIN_CROSSREF_MAX_FULL_BYTES:-$FULL_DEFAULT_BYTES}"
TARGET="sample-file"
INVENTORY_DIR=""
MANIFEST="$DS_REPO_ROOT/datasets/dataset-manifest.yaml"
while [ $# -gt 0 ]; do
  if ds_parse_mode_flag "$1"; then shift; continue; fi
  case "$1" in
    --target) TARGET="${2:?--target needs sample-file or full-file}"; shift 2 ;;
    --max-full-bytes) MAX_FULL_BYTES="${2:?--max-full-bytes needs a number}"; shift 2 ;;
    --inventory) INVENTORY_DIR="${2:?--inventory needs a directory}"; DS_MODE="inventory"; shift 2 ;;
    --manifest) MANIFEST="${2:?--manifest needs a file}"; shift 2 ;;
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
case "$TARGET" in
  sample-file) URL_FIELD="sample_file_url" ;;
  full-file) URL_FIELD="full_file_url" ;;
  *) ds_die "--target must be sample-file or full-file, got '$TARGET'" ;;
esac
[ -f "$MANIFEST" ] || ds_die "manifest not found: $MANIFEST"

# Offline manifest read. A URL is usable only when it is non-null and its status is VERIFIED.
MPATH="datasets.crossref.source.direct_download"
URL="$(ds_manifest_get "$MANIFEST" "$MPATH.$URL_FIELD" || true)"
URL_STATUS="$(ds_manifest_get "$MANIFEST" "$MPATH.${URL_FIELD}_status" || true)"

if [ "$DS_MODE" = plan ]; then
  cat <<EOF
Crossref fetch plan (no network calls were made)
  DOI              : $DOI_URL
  target           : $TARGET (manifest field $MPATH.$URL_FIELD)
  direct URL       : ${URL:-<null: not recorded>} (status ${URL_STATUS:-<missing>})
  sample output    : $OUT/crossref/$TARGET/samples/<file>.prefix-$MAX_BYTES
  full output      : $OUT/crossref/$TARGET/full/<file>
  --sample         : first $MAX_BYTES bytes of the direct URL
  --full --confirm-full : complete file, hard limit $MAX_FULL_BYTES bytes (ceiling $FULL_CEILING_BYTES),
                     needs at least max($MIN_FREE_BYTES, limit) bytes free on the destination
  --inventory DIR  : offline gzip -t and SHA-256 inventory of files already on disk
Peer-to-peer clients are never used. Without a VERIFIED direct URL, network modes print manual
instructions and exit $EXIT_MANUAL.
EOF
  exit 0
fi

inventory() {
  local dir="$1" n=0 f
  [ -d "$dir" ] || ds_die "not a directory: $dir"
  ds_require_cmd gzip
  : > "$dir/INVENTORY.sha256.tmp"
  while IFS= read -r -d '' f; do
    gzip -t "$f" || ds_die "gzip -t failed: $f"
    printf '%s  %s\n' "$(ds_sha256 "$f")" "${f#"$dir"/}" >> "$dir/INVENTORY.sha256.tmp"
    n=$((n + 1))
  done < <(find "$dir" -type f -name '*.jsonl.gz' -print0 | sort -z)
  mv -f "$dir/INVENTORY.sha256.tmp" "$dir/INVENTORY.sha256"
  ds_log "inventoried $n files into $dir/INVENTORY.sha256 (generated $(ds_now_utc))"
}

if [ "$DS_MODE" = inventory ]; then
  inventory "$INVENTORY_DIR"
  exit 0
fi

ds_require_network_mode

if [ -z "$URL" ] || [ "$URL_STATUS" != VERIFIED ]; then
  cat >&2 <<EOF
[fetch-crossref] MANUAL ACTION REQUIRED: no usable direct download URL for the Crossref $TARGET.
  Manifest field : $MPATH.$URL_FIELD = ${URL:-null} (status ${URL_STATUS:-missing})
  Why            : the DOI $DOI_URL leads to a peer-to-peer distribution page, and
                   these scripts never start a peer-to-peer client.
  The human can:
    1. Find an official direct HTTPS URL for the file on a Crossref page (see
       datasets.crossref.source.documentation in the manifest), record it in the field above,
       set ${URL_FIELD}_status: VERIFIED with verified_by: human and verified_on, then re-run.
    2. Or obtain the files by their own means, outside this repository's scripts, and run:
       bash datasets/scripts/fetch-crossref.sh --inventory <directory of .jsonl.gz files>
  No network call was made.
EOF
  exit "$EXIT_MANUAL"
fi
[[ "$URL" =~ ^https://[A-Za-z0-9.-]+/ ]] || ds_die "manifest URL must be an https URL: $URL"
FILE_NAME="${URL%%[?#]*}"
FILE_NAME="${FILE_NAME##*/}"
[[ "$FILE_NAME" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] && [[ "$FILE_NAME" != *.prefix-* ]] \
  || ds_die "cannot derive a plain file name from the manifest URL: $URL"

if [ "$DS_MODE" = sample ]; then
  DEST="$OUT/crossref/$TARGET/samples/$FILE_NAME.prefix-$MAX_BYTES"
  if ds_provenance_field_is "$DEST" kind byte-range-prefix && ds_provenance_field_is "$DEST" target "$TARGET" \
    && ds_provenance_field_is "$DEST" source_url "$URL" && ds_provenance_matches "$DEST"; then
    ds_log "sample prefix already present and verified: $DEST"
    exit 0
  fi
  mkdir -p "$(dirname "$DEST")"
  ds_net_get_prefix "$URL" "$DEST" "$MAX_BYTES"
  ds_write_provenance "$DEST" "source_url=$URL" "doi=$DOI_URL" "target=$TARGET" \
    "kind=byte-range-prefix" "prefix_bytes_requested=$MAX_BYTES"
  ds_log "done. Next: bash datasets/scripts/make-samples.sh --dataset crossref --in '$DEST'"
  exit 0
fi

# --full --confirm-full
DEST="$OUT/crossref/$TARGET/full/$FILE_NAME"
if ds_provenance_field_is "$DEST" kind full && ds_provenance_field_is "$DEST" target "$TARGET" \
  && ds_provenance_field_is "$DEST" source_url "$URL" && ds_provenance_matches "$DEST"; then
  ds_log "already present and verified: $DEST"
  exit 0
fi
NEED_FREE="$MIN_FREE_BYTES"
[ "$MAX_FULL_BYTES" -le "$NEED_FREE" ] || NEED_FREE="$MAX_FULL_BYTES"
ds_require_free_space "$DEST" "$NEED_FREE"
mkdir -p "$(dirname "$DEST")"
ds_log "downloading $URL (hard limit $MAX_FULL_BYTES bytes) to $DEST"
ds_net_get_capped "$URL" "$DEST" "$MAX_FULL_BYTES"
GZ_NOTE="gzip_test=not-applicable"
if [[ "$FILE_NAME" == *.gz ]]; then
  ds_require_cmd gzip
  gzip -t "$DEST" || { mv -f "$DEST" "$DEST.gzip-failed"; ds_die "gzip -t failed for $DEST (kept as $DEST.gzip-failed)"; }
  GZ_NOTE="gzip_test=passed"
fi
ds_write_provenance "$DEST" "source_url=$URL" "doi=$DOI_URL" "target=$TARGET" "kind=full" \
  "max_full_bytes=$MAX_FULL_BYTES" "$GZ_NOTE"
ds_log "done. Record size_bytes, sha256, and retrieved_at_utc from $DEST.provenance in the manifest."
