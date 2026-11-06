#!/usr/bin/env bash
# Generate a local sample from a file that a fetch-*.sh script already downloaded.
# Owner: dataset-engineer. This script never uses the network.
#
# Usage:
#   bash datasets/scripts/make-samples.sh --dataset dblp|openalex|crossref|orcid --in FILE
#        [--n N] [--out FILE] [--keep-fields a,b,c] [--key-prefix P[,P...]]...
#
#   --dataset      Which extractor to use.
#                    dblp      first N complete records of dblp.xml(.gz) or a byte-range prefix,
#                              optionally only records whose key starts with a --key-prefix
#                    openalex  first N complete JSON lines of a .gz part file or prefix
#                    crossref  first N complete JSON lines of a .jsonl.gz file
#                    orcid     first N records of a directory, .tar, or .tar.gz (or prefix),
#                              reduced to the privacy allowlist in datasets/schemas/orcid.md
#   --in           Local input file or directory.
#   --n            Records to keep (default 200). Ceiling 500, with one exception: for
#                  --dataset dblp the ceiling is 20000 when the output resolves (symlinks,
#                  junctions, '..', short names, and mount spellings resolved) under the git-ignored
#                  datasets/downloads/ directory of this repository and git confirms that it is
#                  ignored. SCHOLARCHAIN_DATASETS_DIR does not widen this: an output anywhere else,
#                  including datasets/raw/ and datasets/cache/, stays at 500.
#   --out          Output file (default <downloads>/samples-local/<dataset>/sample-<n>[-<prefixes>].<ext>).
#                  Writing into datasets/samples/ is refused: the committed samples are synthetic,
#                  and promoting real records needs a license and privacy review by the human.
#                  An output path that is a symbolic link is refused.
#   --keep-fields  JSON datasets only: comma-separated top-level fields to keep (field allowlist).
#   --key-prefix   DBLP only. Keep a record when its dblp key starts with any given prefix. The
#                  option is repeatable, and each value may also be a comma-separated list, so
#                  '--key-prefix journals/,conf/' equals '--key-prefix journals/ --key-prefix conf/'.
#                  Prefixes are 1 to 64 of A-Z a-z 0-9 / _ . - (at most 16, no duplicates). Without
#                  it every record counts. A key matching several prefixes counts for the first given.
#   -h, --help     Show this help.
#
# DBLP output is a well-formed DBLP document: the dump's XML declaration (ISO-8859-1), the line
# <!DOCTYPE dblp SYSTEM "dblp.dtd">, a root <dblp>, and the selected records copied byte for byte
# in document order. When dblp.dtd lies beside --in, it is copied beside the output (if absent
# there) so that a reader can resolve the character entities. The .provenance file records the
# source SHA-256, the prefixes, N, the rule, and the scan counters.
#
# Re-running with the same arguments rewrites the same output file (idempotent).
set -euo pipefail
IFS=$'\n\t'
DS_NAME="make-samples"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

SAMPLE_CAP=500
DBLP_DATA_DIR_CAP=20000
MAX_KEY_PREFIXES=16

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"; }

DATASET=""
IN=""
N=200
OUTFILE=""
KEEP=""
PREFIX_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --dataset) DATASET="${2:?--dataset needs a value}"; shift 2 ;;
    --in) IN="${2:?--in needs a path}"; shift 2 ;;
    --n) N="${2:?--n needs a number}"; shift 2 ;;
    --out) OUTFILE="${2:?--out needs a file}"; shift 2 ;;
    --keep-fields) KEEP="${2:?--keep-fields needs a list}"; shift 2 ;;
    --key-prefix) PREFIX_ARGS+=("${2:?--key-prefix needs a value}"); shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
[ -n "$DATASET" ] || ds_die "--dataset is required"
[ -n "$IN" ] || ds_die "--in is required"
[ -e "$IN" ] || ds_die "input not found: $IN"
ds_is_uint "$N" && [ "${#N}" -le 6 ] || ds_die "--n must be a whole number between 1 and $SAMPLE_CAP"
N=$((10#$N))

case "$DATASET" in
  dblp) SUB=dblp-extract; EXT=xml ;;
  openalex | crossref) SUB=jsonl-extract; EXT=jsonl ;;
  orcid) SUB=orcid-minimize; EXT=minimized.jsonl ;;
  *) ds_die "unknown --dataset '$DATASET' (dblp, openalex, crossref, orcid)" ;;
esac
[ -z "$KEEP" ] || [ "$SUB" = jsonl-extract ] || ds_die "--keep-fields applies to openalex and crossref only"
[ "${#PREFIX_ARGS[@]}" = 0 ] || [ "$DATASET" = dblp ] || ds_die "--key-prefix applies to --dataset dblp only"
if [ "$DATASET" = dblp ]; then
  [ "$N" -ge 1 ] && [ "$N" -le "$DBLP_DATA_DIR_CAP" ] \
    || ds_die "--n must be between 1 and $SAMPLE_CAP (up to $DBLP_DATA_DIR_CAP for --dataset dblp inside datasets/downloads/)"
else
  [ "$N" -ge 1 ] && [ "$N" -le "$SAMPLE_CAP" ] || ds_die "--n must be between 1 and $SAMPLE_CAP for --dataset $DATASET"
fi

# Key prefixes: every value is one prefix or a comma-separated list; all values accumulate.
KEY_PREFIXES=()
for v in ${PREFIX_ARGS[@]+"${PREFIX_ARGS[@]}"}; do
  [[ "$v" =~ ^[A-Za-z0-9/_.-]{1,64}(,[A-Za-z0-9/_.-]{1,64})*$ ]] \
    || ds_die "--key-prefix '$v': each prefix is 1 to 64 of A-Z a-z 0-9 / _ . - (comma-separated, none empty)"
  IFS=',' read -r -a parts <<< "$v"
  for p in "${parts[@]}"; do
    for q in ${KEY_PREFIXES[@]+"${KEY_PREFIXES[@]}"}; do
      [ "$q" != "$p" ] || ds_die "duplicate --key-prefix '$p'"
    done
    KEY_PREFIXES+=("$p")
  done
done
[ "${#KEY_PREFIXES[@]}" -le "$MAX_KEY_PREFIXES" ] || ds_die "at most $MAX_KEY_PREFIXES key prefixes"
PREFIX_CSV=""
[ "${#KEY_PREFIXES[@]}" = 0 ] || PREFIX_CSV="$(IFS=','; printf '%s' "${KEY_PREFIXES[*]}")"
PREFIX_TAG=""
[ -z "$PREFIX_CSV" ] || PREFIX_TAG="-$(printf '%s' "$PREFIX_CSV" | tr -c 'A-Za-z0-9,_.-' '_' | tr ',' '+')"

OUTFILE="${OUTFILE:-$(ds_downloads_dir)/samples-local/$DATASET/sample-$N$PREFIX_TAG.$EXT}"
# Guard first, before anything is created: resolve the output path (relative paths, '.', '..',
# backslashes, drive letters, short names, and symlinks or junctions of existing ancestors) and
# compare it case-insensitively with the resolved datasets/samples directory. Fails closed if
# either path cannot be resolved.
OUT_ABS="$(ds_resolve_path "$OUTFILE")" || ds_die "cannot resolve output path: $OUTFILE"
SAMPLES_ABS="$(ds_resolve_path "$DS_REPO_ROOT/datasets/samples")" || ds_die "cannot resolve datasets/samples"
OUT_CMP="$(ds_lower "$OUT_ABS")"
SAMPLES_CMP="$(ds_lower "$SAMPLES_ABS")"
case "$OUT_CMP" in
  "$SAMPLES_CMP" | "$SAMPLES_CMP"/*)
    ds_die "refusing to write into datasets/samples/ (committed synthetic samples); write elsewhere and ask the human to review" ;;
esac
[ ! -L "$OUT_ABS" ] || ds_die "output path is a symbolic link; refusing to write through it: $OUT_ABS"

# Above SAMPLE_CAP (DBLP only): the resolved output must lie strictly under the resolved
# <repo>/datasets/downloads/, and git must confirm that it is ignored. Case is folded only on
# Windows (cygpath present), where the file system is case-insensitive; elsewhere the comparison is
# exact, so a differently cased directory on a case-sensitive file system does not count.
IN_DATA_DIR=0
if [ "$N" -gt "$SAMPLE_CAP" ]; then
  DATA_ABS="$(ds_resolve_path "$DS_REPO_ROOT/datasets/downloads")" || ds_die "cannot resolve datasets/downloads"
  if command -v cygpath >/dev/null 2>&1; then
    OUT_DCMP="$OUT_CMP"; DATA_DCMP="$(ds_lower "$DATA_ABS")"
  else
    OUT_DCMP="$OUT_ABS"; DATA_DCMP="$DATA_ABS"
  fi
  case "$OUT_DCMP" in "$DATA_DCMP"/?*) IN_DATA_DIR=1 ;; esac
  [ "$IN_DATA_DIR" = 1 ] \
    || ds_die "--n $N above $SAMPLE_CAP requires the output inside $DATA_ABS/ (git-ignored); the output resolves to $OUT_ABS"
  command -v git >/dev/null 2>&1 || ds_die "--n above $SAMPLE_CAP needs git to confirm the output is ignored; git not found (fail closed)"
  git -C "$DS_REPO_ROOT" check-ignore -q --no-index -- "$OUT_ABS" 2>/dev/null \
    || ds_die "--n above $SAMPLE_CAP: git does not report $OUT_ABS as ignored; refusing"
fi
mkdir -p "$(dirname "$OUT_ABS")"
OUTFILE="$OUT_ABS"

ds_find_python || ds_die "Python 3.8+ is required (python3, python, or py -3)"
ARGS=("$SUB" --in "$IN" --out "$OUTFILE" --n "$N")
[ -z "$KEEP" ] || ARGS+=(--keep-fields "$KEEP")
[ -z "$PREFIX_CSV" ] || ARGS+=(--key-prefixes "$PREFIX_CSV")
PYOUT="$("${DS_PY[@]}" -I "$DS_LIB_DIR/sample_tools.py" "${ARGS[@]}")" || { printf '%s\n' "${PYOUT:-}"; exit 1; }
printf '%s\n' "$PYOUT"

PROV=("derived_from=$(basename "$IN")" "generator=sample_tools.py $SUB" "records_requested=$N"
  "field_allowlist=${KEEP:-all}" "commit_status=local-only-not-reviewed")
if [ "$DATASET" = dblp ]; then
  CAP="$SAMPLE_CAP"; [ "$IN_DATA_DIR" = 0 ] || CAP="$DBLP_DATA_DIR_CAP"
  DTD_SRC="$(dirname "$IN")/dblp.dtd" DTD_DST="$(dirname "$OUTFILE")/dblp.dtd" DTD_SHA=absent
  if [ -f "$IN" ] && [ -f "$DTD_SRC" ]; then
    DTD_SHA="$(ds_sha256 "$DTD_SRC")"
    if [ ! -e "$DTD_DST" ]; then
      cp "$DTD_SRC" "$DTD_DST.tmp" && mv -f "$DTD_DST.tmp" "$DTD_DST"
    elif [ "$(ds_sha256 "$DTD_DST")" != "$DTD_SHA" ]; then
      ds_die "$DTD_DST exists and differs from $DTD_SRC; remove it or choose another --out directory"
    fi
  else
    ds_log "no dblp.dtd beside the input; the output's DOCTYPE needs one beside it to resolve entities"
  fi
  PROV+=("source_sha256=$( [ -f "$IN" ] && ds_sha256 "$IN" || printf 'not-a-file')"
    "key_prefixes=${PREFIX_CSV:-any}" "record_cap_applied=$CAP" "dtd_sha256=$DTD_SHA"
    "rule=first records_requested records in document order whose dblp key starts with any of key_prefixes (any: every record); all record element types; each record copied byte for byte; a key matching several prefixes counts for the first given")
  while IFS= read -r line; do
    case "$line" in "STAT "*) PROV+=("${line#STAT }") ;; esac
  done <<< "$PYOUT"
fi
ds_write_provenance "$OUTFILE" "${PROV[@]}"
