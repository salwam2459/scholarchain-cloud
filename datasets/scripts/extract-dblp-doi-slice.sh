#!/usr/bin/env bash
# Extract a bounded, deterministic DOI slice from the local DBLP dump. Owner: dataset-engineer.
# This script never uses the network. It streams dblp.xml.gz through a gzip decoder; the dump is
# never unpacked to disk. Manifest entry: datasets.dblp.subset_rule.
#
# Rule (documented in datasets/schemas/doi-subsets.md): walk the records in document order and
# keep a record when its element is one of --types, its key starts with --key-prefix, it has at
# least --min-authors <author> elements, and one of its <ee> links is a doi.org URL. The record's
# first such DOI (lower case) is taken; a DOI already taken is skipped. Stop after --n DOIs or
# after --max-scan-records records, whichever comes first.
#
# Modes (default --plan):
#   --plan                    Print the rule and the output location, and exit.
#   --run                     Extract the slice.
# Options:
#   --input FILE              dblp.xml.gz (or a byte-range prefix). Default: the single verified
#                             <downloads>/dblp/md5=*/dblp.xml.gz whose provenance says kind=full.
#   --n N                     DOIs to keep (default 50, hard ceiling 10000).
#   --min-authors A           Minimum <author> count (default 2, range 0 to 100).
#   --key-prefix P            Record key prefix, for example journals/ or conf/ (default: any).
#   --types a,b               Record elements (default article,inproceedings,incollection,book,
#                             proceedings,phdthesis,mastersthesis).
#   --max-scan-records M      Records scanned at most (default 2000000, ceiling 20000000).
#   --out DIR                 Output root (default <downloads>/subsets).
#   -h, --help                Show this help.
#
# Output (git-ignored): <out>/dblp-sha256=<first 16 hex of the input SHA-256>/n=<N>_rule=<id>/slice/
#   dois.tsv          doi, dblp_key, record_type, year, n_authors (no names)
#   dblp-orcids.tsv   doi, dblp_key, orcid (from <author orcid="...">, check digit verified)
#   slice.provenance  input SHA-256, the rule as JSON, counters, and output SHA-256 values
# A re-run with the same input and rule detects the verified output and rewrites nothing.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="extract-dblp-doi-slice"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

N_DEFAULT=50
N_CEILING=10000
SCAN_DEFAULT=2000000
SCAN_CEILING=20000000

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"; }

MODE=plan
INPUT=""
N="$N_DEFAULT"
MIN_AUTHORS=2
KEY_PREFIX=""
TYPES=""
SCAN="$SCAN_DEFAULT"
OUT=""
while [ $# -gt 0 ]; do
  case "$1" in
    --plan) MODE=plan; shift ;;
    --run) MODE=run; shift ;;
    --input) INPUT="${2:?--input needs a file}"; shift 2 ;;
    --n) N="${2:?--n needs a number}"; shift 2 ;;
    --min-authors) MIN_AUTHORS="${2:?--min-authors needs a number}"; shift 2 ;;
    --key-prefix) KEY_PREFIX="${2?--key-prefix needs a value}"; shift 2 ;;
    --types) TYPES="${2:?--types needs a list}"; shift 2 ;;
    --max-scan-records) SCAN="${2:?--max-scan-records needs a number}"; shift 2 ;;
    --out) OUT="${2:?--out needs a directory}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_is_uint "$N" && [ "$N" -ge 1 ] && [ "$N" -le "$N_CEILING" ] || ds_die "--n must be between 1 and $N_CEILING, got '$N'"
ds_is_uint "$MIN_AUTHORS" && [ "$MIN_AUTHORS" -le 100 ] || ds_die "--min-authors must be between 0 and 100, got '$MIN_AUTHORS'"
ds_is_uint "$SCAN" && [ "$SCAN" -ge 1 ] && [ "$SCAN" -le "$SCAN_CEILING" ] \
  || ds_die "--max-scan-records must be between 1 and $SCAN_CEILING, got '$SCAN'"
[[ "$KEY_PREFIX" =~ ^[A-Za-z0-9/_-]*$ ]] || ds_die "--key-prefix may contain only letters, digits, '/', '_', and '-'"
[[ "$TYPES" =~ ^[a-z,]*$ ]] || ds_die "--types must be a comma-separated list of element names"
OUT="${OUT:-$(ds_downloads_dir)/subsets}"

find_default_input() {
  local f found=""
  for f in "$(ds_downloads_dir)"/dblp/md5=*/dblp.xml.gz; do
    [ -f "$f" ] && ds_provenance_field_is "$f" kind full || continue
    [ -z "$found" ] || ds_die "more than one verified dblp.xml.gz under $(ds_downloads_dir)/dblp; pass --input"
    found="$f"
  done
  printf '%s' "$found"
}

if [ "$MODE" = plan ]; then
  cat <<EOF
DBLP DOI slice plan (this script never makes network calls)
  input            : ${INPUT:-$(find_default_input || true)}
  rule             : first $N distinct DOIs in document order; types ${TYPES:-default}; key prefix '${KEY_PREFIX}';
                     at least $MIN_AUTHORS authors; scan at most $SCAN records
  output root      : $OUT/dblp-sha256=<input>/n=${N}_rule=<id>/slice/
Run with --run to extract.
EOF
  exit 0
fi

[ -n "$INPUT" ] || INPUT="$(find_default_input)"
[ -n "$INPUT" ] || ds_die "no verified dblp.xml.gz found; run fetch-dblp.sh --full --confirm-full or pass --input"
[ -f "$INPUT" ] || ds_die "input not found: $INPUT"
ds_find_python || ds_die "Python 3.8+ is required (python3, python, or py -3)"
ARGS=(dblp-doi-slice --in "$INPUT" --out-root "$OUT" --n "$N" --min-authors "$MIN_AUTHORS"
  --key-prefix "$KEY_PREFIX" --max-scan-records "$SCAN")
[ -z "$TYPES" ] || ARGS+=(--types "$TYPES")
"${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" "${ARGS[@]}"
