#!/usr/bin/env bash
# Fetch OpenAlex work records for the DOIs of a bounded DBLP slice, one DOI per request.
# Owner: dataset-engineer. Manifest entry: datasets.openalex.subset_rule. Never a bulk listing,
# a cursor, a filter query, or a dump: only GET /works/doi:{doi} for DOIs listed in the slice (never the S3 snapshot).
#
# Modes (default --plan, which makes no network calls):
#   --plan                        Print the plan and exit.
#   --fetch --slice DIR           Request at most --max-dois DOIs from DIR/slice/dois.tsv that are
#                                 not yet ok or miss in DIR/openalex/status.tsv.
# Options:
#   --slice DIR                   Slice directory written by extract-dblp-doi-slice.sh.
#   --max-dois N                  DOIs requested this run (default 50, hard ceiling 2000).
#   --min-interval-ms MS          Spacing between requests (default 1000, floor 250).
#   --max-attempts N              Attempts per DOI (default 3, ceiling 5) with backoff.
#   -h, --help                    Show this help.
# Environment:
#   SCHOLARCHAIN_API_CONTACT      Optional, unset by default. If set, sent as the mailto query
#                                 parameter; never logged or written to disk.
#
# Output (git-ignored, under the slice directory):
#   openalex/plan.tsv, openalex/status.tsv, openalex/records/<key>.json,
#   openalex/works.jsonl (one envelope per ok DOI) and works.jsonl.provenance
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-openalex-subset"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"
# shellcheck source=datasets/scripts/subset_lib.sh
. "$DS_LIB_DIR/subset_lib.sh"

SOURCE=openalex
ENDPOINT_DOC="https://api.openalex.org/works/doi:{doi}"
MAX_DOIS_DEFAULT=50
MAX_DOIS_CEILING=2000

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"; }

SLICE=""
MAX_DOIS="$MAX_DOIS_DEFAULT"
INTERVAL="$DS_SUBSET_INTERVAL_MS_DEFAULT"
ATTEMPTS="$DS_SUBSET_ATTEMPTS_DEFAULT"
while [ $# -gt 0 ]; do
  case "$1" in
    --plan) DS_MODE=plan; shift ;;
    --fetch) DS_MODE=sample; shift ;;
    --full | --sample | --confirm-full) ds_die "$1 is not supported: subset fetches are always bounded (use --fetch)" ;;
    --slice) SLICE="${2:?--slice needs a directory}"; shift 2 ;;
    --max-dois) MAX_DOIS="${2:?--max-dois needs a number}"; shift 2 ;;
    --min-interval-ms) INTERVAL="${2:?--min-interval-ms needs a number}"; shift 2 ;;
    --max-attempts) ATTEMPTS="${2:?--max-attempts needs a number}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_subset_check_bounds "$MAX_DOIS" "$MAX_DOIS_CEILING" --max-dois "$INTERVAL" "$ATTEMPTS"

if [ "$DS_MODE" = plan ]; then
  cat <<EOF
OpenAlex DOI subset plan (no network calls were made)
  slice            : ${SLICE:-<none; pass --slice DIR from extract-dblp-doi-slice.sh>}
  endpoint         : GET $ENDPOINT_DOC, one DOI per request (no listing, cursor, or dump)
  bound            : at most $MAX_DOIS DOIs this run (ceiling $MAX_DOIS_CEILING), $INTERVAL ms apart,
                     $ATTEMPTS attempts each with backoff, 4 MiB per response
  contact          : $([ -n "${SCHOLARCHAIN_API_CONTACT:-}" ] && echo "SCHOLARCHAIN_API_CONTACT is set (sent as mailto, value not shown)" || echo "none (SCHOLARCHAIN_API_CONTACT unset)")
  output           : <slice>/openalex/works.jsonl
Run with --fetch to make the requests.
EOF
  exit 0
fi

ds_require_network_mode
[ -n "$SLICE" ] || ds_die "--slice is required with --fetch"
[ -f "$SLICE/slice/dois.tsv" ] || ds_die "no slice DOI list at $SLICE/slice/dois.tsv (run extract-dblp-doi-slice.sh --run)"
ds_find_python || ds_die "Python 3.8+ is required (python3, python, or py -3)"
DIR="$SLICE/$SOURCE"
mkdir -p "$DIR"
"${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" api-plan --source "$SOURCE" --dois "$SLICE/slice/dois.tsv" --out "$DIR/plan.tsv" > /dev/null

json_hook() {
  "${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" check-api-json --source "$SOURCE" --in "$3" --out "$4"
}
ds_subset_run "$DIR/plan.tsv" "$DIR" "$MAX_DOIS" "$INTERVAL" "$ATTEMPTS" "application/json" mailto json_hook
ds_subset_finish "$SOURCE" "$DIR/plan.tsv" "$DIR" "$DIR/works.jsonl" "endpoint_template=$ENDPOINT_DOC" \
  "slice_dois_sha256=$(ds_sha256 "$SLICE/slice/dois.tsv")"
