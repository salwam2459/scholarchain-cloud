#!/usr/bin/env bash
# Fetch minimized public ORCID records for the ORCID iDs reachable from a bounded DBLP DOI slice.
# Owner: dataset-engineer. Manifest entry: datasets.orcid.subset_rule. Never a search, a listing,
# or the public data file: only GET /v3.0/{orcid}/record for iDs derived from the slice.
#
# How iDs are reached from the DOIs (offline, before any request; see datasets/schemas/doi-subsets.md):
#   1. orcid attributes on <author> elements of the slice records (DIR/slice/dblp-orcids.tsv),
#   2. authorships[].author.orcid in DIR/openalex/works.jsonl (fetch-openalex-subset.sh), and
#   3. author[].ORCID in DIR/crossref/works.jsonl (fetch-crossref-subset.sh).
# Only iDs with a valid ISO 7064 MOD 11-2 check digit are kept, deduplicated, and ordered by the
# position of their first DOI in the slice. Sources that were not fetched are simply absent.
#
# Modes (default --plan, which makes no network calls):
#   --plan                        Print the plan and exit.
#   --fetch --slice DIR           Request at most --max-orcids records not yet ok or miss.
# Options:
#   --slice DIR                   Slice directory written by extract-dblp-doi-slice.sh.
#   --max-orcids N                Records requested this run (default 25, hard ceiling 500).
#   --min-interval-ms MS          Spacing between requests (default 1000, floor 250).
#   --max-attempts N              Attempts per record (default 3, ceiling 5) with backoff.
#   -h, --help                    Show this help.
# No contact parameter, token, or credential is sent to ORCID (anonymous public API).
#
# PRIVACY: each response lands in DIR/orcid/tmp/, is reduced to the allowlist in
# datasets/schemas/orcid.md (sample_tools.minimize_orcid_root), and the raw response is deleted at
# once (tmp/ is also cleared at the start of every run, in case a run was killed). Only
# DIR/orcid/records/<orcid>.json (minimized) and DIR/orcid/orcid-minimized.jsonl remain.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="fetch-orcid-subset"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"
# shellcheck source=datasets/scripts/subset_lib.sh
. "$DS_LIB_DIR/subset_lib.sh"

SOURCE=orcid
ENDPOINT_DOC="https://pub.orcid.org/v3.0/{orcid}/record"
MAX_ORCIDS_DEFAULT=25
MAX_ORCIDS_CEILING=500

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"; }

SLICE=""
MAX_ORCIDS="$MAX_ORCIDS_DEFAULT"
INTERVAL="$DS_SUBSET_INTERVAL_MS_DEFAULT"
ATTEMPTS="$DS_SUBSET_ATTEMPTS_DEFAULT"
while [ $# -gt 0 ]; do
  case "$1" in
    --plan) DS_MODE=plan; shift ;;
    --fetch) DS_MODE=sample; shift ;;
    --full | --sample | --confirm-full) ds_die "$1 is not supported: subset fetches are always bounded (use --fetch)" ;;
    --slice) SLICE="${2:?--slice needs a directory}"; shift 2 ;;
    --max-orcids) MAX_ORCIDS="${2:?--max-orcids needs a number}"; shift 2 ;;
    --min-interval-ms) INTERVAL="${2:?--min-interval-ms needs a number}"; shift 2 ;;
    --max-attempts) ATTEMPTS="${2:?--max-attempts needs a number}"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) ds_die "unknown argument: $1 (see --help)" ;;
  esac
done
ds_subset_check_bounds "$MAX_ORCIDS" "$MAX_ORCIDS_CEILING" --max-orcids "$INTERVAL" "$ATTEMPTS"

if [ "$DS_MODE" = plan ]; then
  cat <<EOF
ORCID subset plan (no network calls were made)
  slice            : ${SLICE:-<none; pass --slice DIR from extract-dblp-doi-slice.sh>}
  iD sources       : <slice>/slice/dblp-orcids.tsv, <slice>/openalex/works.jsonl, <slice>/crossref/works.jsonl
  endpoint         : GET $ENDPOINT_DOC (anonymous, XML), one iD per request
  bound            : at most $MAX_ORCIDS records this run (ceiling $MAX_ORCIDS_CEILING), $INTERVAL ms apart,
                     $ATTEMPTS attempts each with backoff, 4 MiB per response
  privacy          : responses minimized to the datasets/schemas/orcid.md allowlist; raw responses deleted
  output           : <slice>/orcid/orcid-minimized.jsonl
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
COLLECT="$("${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" orcid-collect --slice-dir "$SLICE" --max-candidates 2000)" \
  || ds_die "orcid-collect failed"
ds_log "iD derivation: $COLLECT"

orcid_hook() {
  "${DS_PY[@]}" -I "$DS_LIB_DIR/subset_tools.py" orcid-api-minimize --orcid "$1" --in "$3" --out "$4"
}
ds_subset_run "$DIR/plan.tsv" "$DIR" "$MAX_ORCIDS" "$INTERVAL" "$ATTEMPTS" "application/vnd.orcid+xml" "" orcid_hook
IFS=' ' read -r -a COLLECT_KV <<< "$COLLECT"
ds_subset_finish "$SOURCE" "$DIR/plan.tsv" "$DIR" "$DIR/orcid-minimized.jsonl" "endpoint_template=$ENDPOINT_DOC" \
  "privacy=minimized-allowlist-raw-deleted" "${COLLECT_KV[@]}"
