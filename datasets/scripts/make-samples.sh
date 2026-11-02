#!/usr/bin/env bash
# Generate a small local sample from a file that a fetch-*.sh script already downloaded.
# Owner: dataset-engineer. This script never uses the network.
#
# Usage:
#   bash datasets/scripts/make-samples.sh --dataset dblp|openalex|crossref|orcid --in FILE
#        [--n N] [--out FILE] [--keep-fields a,b,c]
#
#   --dataset      Which extractor to use.
#                    dblp      first N complete records of dblp.xml(.gz) or a byte-range prefix
#                    openalex  first N complete JSON lines of a .gz part file or prefix
#                    crossref  first N complete JSON lines of a .jsonl.gz file
#                    orcid     first N records of a directory, .tar, or .tar.gz (or prefix),
#                              reduced to the privacy allowlist in datasets/schemas/orcid.md
#   --in           Local input file or directory.
#   --n            Records to keep (default 200, hard ceiling 500).
#   --out          Output file (default <downloads>/samples-local/<dataset>/sample-<n>.<ext>).
#                  Writing into datasets/samples/ is refused: the committed samples are synthetic,
#                  and promoting real records needs a license and privacy review by the human.
#   --keep-fields  JSON datasets only: comma-separated top-level fields to keep (field allowlist).
#   -h, --help     Show this help.
#
# Re-running with the same arguments rewrites the same output file (idempotent).
set -euo pipefail
IFS=$'\n\t'
DS_NAME="make-samples"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

usage() { sed -n '2,25p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

DATASET=""
IN=""
N=200
OUTFILE=""
KEEP=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dataset) DATASET="${2:?--dataset needs a value}"; shift 2 ;;
    --in) IN="${2:?--in needs a path}"; shift 2 ;;
    --n) N="${2:?--n needs a number}"; shift 2 ;;
    --out) OUTFILE="${2:?--out needs a file}"; shift 2 ;;
    --keep-fields) KEEP="${2:?--keep-fields needs a list}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$DATASET" ] || ds_die "--dataset is required"
[ -n "$IN" ] || ds_die "--in is required"
[ -e "$IN" ] || ds_die "input not found: $IN"
ds_is_uint "$N" && [ "$N" -ge 1 ] && [ "$N" -le 500 ] || ds_die "--n must be between 1 and 500"

case "$DATASET" in
  dblp) SUB=dblp-extract; EXT=xml ;;
  openalex | crossref) SUB=jsonl-extract; EXT=jsonl ;;
  orcid) SUB=orcid-minimize; EXT=minimized.jsonl ;;
  *) ds_die "unknown --dataset '$DATASET' (dblp, openalex, crossref, orcid)" ;;
esac
[ -z "$KEEP" ] || [ "$SUB" = jsonl-extract ] || ds_die "--keep-fields applies to openalex and crossref only"

OUTFILE="${OUTFILE:-$(ds_downloads_dir)/samples-local/$DATASET/sample-$N.$EXT}"
# Guard first, before anything is created: resolve the output path (relative paths, '.', '..',
# backslashes, drive letters, and symlinks of existing ancestors) and compare it case-insensitively
# with the resolved datasets/samples directory. Fails closed if either path cannot be resolved.
OUT_ABS="$(ds_resolve_path "$OUTFILE")" || ds_die "cannot resolve output path: $OUTFILE"
SAMPLES_ABS="$(ds_resolve_path "$DS_REPO_ROOT/datasets/samples")" || ds_die "cannot resolve datasets/samples"
OUT_CMP="$(ds_lower "$OUT_ABS")"
SAMPLES_CMP="$(ds_lower "$SAMPLES_ABS")"
case "$OUT_CMP" in
  "$SAMPLES_CMP" | "$SAMPLES_CMP"/*)
    ds_die "refusing to write into datasets/samples/ (committed synthetic samples); write elsewhere and ask the human to review" ;;
esac
mkdir -p "$(dirname "$OUT_ABS")"
OUTFILE="$OUT_ABS"

ds_find_python || ds_die "Python 3.8+ is required (python3, python, or py -3)"
ARGS=("$SUB" --in "$IN" --out "$OUTFILE" --n "$N")
[ -z "$KEEP" ] || ARGS+=(--keep-fields "$KEEP")
"${DS_PY[@]}" -I "$DS_LIB_DIR/sample_tools.py" "${ARGS[@]}"
ds_write_provenance "$OUTFILE" "derived_from=$(basename "$IN")" "generator=sample_tools.py $SUB" \
  "records_requested=$N" "field_allowlist=${KEEP:-all}" "commit_status=local-only-not-reviewed"
