#!/usr/bin/env bash
# Offline validation of datasets/dataset-manifest.yaml, the committed samples, and the dataset
# scripts. Owner: dataset-engineer. Makes no network calls: during the script checks, curl, wget,
# aws, and peer-to-peer clients are replaced on PATH by shims that record any call and fail, or by
# stubs that serve a local fake object (regression tests for sample/full separation and the
# Crossref limits). Nothing is written outside a temporary directory under datasets/downloads/
# (git-ignored), which is removed on exit. Section 9 covers the Phase 4 DOI-driven subset scripts:
# offline default, bounds and ceilings, rate limiting, bounded retries, idempotent resume, no
# hardcoded contact or secret, ORCID minimization; each property is also run against a copy of the
# scripts with one planted defect and must report it. Section 10 covers DBLP XML record slices
# (make-samples.sh --dataset dblp --key-prefix): several prefixes, the 500-record cap outside the
# data folder (path tricks: '..', sibling prefixes, symlinks or junctions, mount spellings, short
# names), the higher DBLP cap inside datasets/downloads/ only, and well-formed output, each with
# planted defects. Junction targets for those tests live in a temporary directory under the
# git-ignored datasets/cache/, removed on exit together with the links (links are removed first).
#
# Usage: bash datasets/scripts/validate-manifest.sh [--manifest FILE]
# Exit status: 0 when every check passes, 1 otherwise. Prints one PASS or FAIL line per check.
set -euo pipefail
IFS=$'\n\t'
DS_NAME="validate-manifest"
# shellcheck source=datasets/scripts/lib.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib.sh"

MANIFEST="$DS_REPO_ROOT/datasets/dataset-manifest.yaml"
SAMPLES_DIR="$DS_REPO_ROOT/datasets/samples"
SCRIPTS_DIR="$DS_REPO_ROOT/datasets/scripts"
SAMPLE_FILE_MAX_BYTES=$((256 * 1024))
SAMPLES_TOTAL_MAX_BYTES=$((1024 * 1024))
while [ $# -gt 0 ]; do
  case "$1" in
    --manifest) MANIFEST="${2:?--manifest needs a file}"; shift 2 ;;
    -h | --help) sed -n '2,16p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) ds_die "unknown argument: $1" ;;
  esac
done
cd "$DS_REPO_ROOT"

FAILS=0
CHECKS=0
pass() { CHECKS=$((CHECKS + 1)); printf 'PASS %s\n' "$*"; }
fail() { CHECKS=$((CHECKS + 1)); FAILS=$((FAILS + 1)); printf 'FAIL %s\n' "$*"; }

# Temporary files live under the git-ignored datasets/downloads/ (never the system temp directory).
mkdir -p "$DS_REPO_ROOT/datasets/downloads"
TMP="$(mktemp -d "$DS_REPO_ROOT/datasets/downloads/.validate.XXXXXX")"
CLEAN_LINKS=()
CLEAN_DIRS=()
cleanup() {
  local x
  # Links first (rm -f removes a symlink or junction itself, never its target), then directories.
  for x in ${CLEAN_LINKS[@]+"${CLEAN_LINKS[@]}"}; do rm -f -- "$x"; done
  for x in ${CLEAN_DIRS[@]+"${CLEAN_DIRS[@]}"}; do rm -rf -- "$x"; done
  rm -rf -- "$TMP"
}
trap cleanup EXIT
if command -v git >/dev/null 2>&1 && git -C "$DS_REPO_ROOT" rev-parse --git-dir >/dev/null 2>&1; then
  git -C "$DS_REPO_ROOT" check-ignore -q --no-index "${TMP#"$DS_REPO_ROOT"/}/probe" \
    || ds_die "temporary directory ${TMP#"$DS_REPO_ROOT"/} is not git-ignored; refusing to continue"
fi
export TMPDIR="$TMP"

# ------------------------------------------------------------------ 1. manifest text hygiene
[ -f "$MANIFEST" ] || ds_die "manifest not found: $MANIFEST"
if grep -q $'\t' "$MANIFEST"; then fail "manifest contains tab characters"; else pass "manifest has no tabs"; fi
if grep -q $'\r' "$MANIFEST"; then fail "manifest contains CR characters"; else pass "manifest uses LF line endings"; fi
# The ORCID support article number has 12 digits; that one URL is exempt from the account-ID check.
ORCID_ARTICLE='https://support.orcid.org/hc/en-us/articles/360006897674-'
if awk -v ex="$ORCID_ARTICLE" '{ while ((i = index($0, ex)) > 0) $0 = substr($0, 1, i - 1) substr($0, i + length(ex)); print }' "$MANIFEST" \
  | grep -nE '(^|[^0-9])[0-9]{12}([^0-9]|$)' > "$TMP/acct"; then
  fail "manifest contains a 12-digit number (possible AWS account ID): $(head -n1 "$TMP/acct")"
else
  pass "manifest contains no 12-digit account-like numbers (ORCID article URL exempt)"
fi
grep -oE 's3://[^" ]+' "$MANIFEST" | sort -u > "$TMP/s3uris" || true
BAD_S3="$(grep -vE '^s3://(openalex(/|$)|\$\{SCHOLARCHAIN_[A-Z_]+\}/)' "$TMP/s3uris" || true)"
if [ -n "$BAD_S3" ]; then
  fail "S3 URIs must be the public source s3://openalex or a \${SCHOLARCHAIN_*} placeholder: $BAD_S3"
else
  pass "S3 URIs are placeholders or the public OpenAlex source ($(wc -l < "$TMP/s3uris" | tr -d ' ') distinct)"
fi
if grep -nEi '(^|[^a-z])(todo|tbd|fixme)([^a-z]|$)' "$MANIFEST" > "$TMP/todo"; then
  fail "manifest uses TODO/TBD/FIXME; use UNVERIFIED with verify_step instead: $(head -n1 "$TMP/todo")"
else
  pass "manifest has no TODO/TBD/FIXME placeholders"
fi

# ------------------------------------------------------------------ 2. manifest structure (awk)
# The manifest is restricted block-style YAML (2-space indentation, no flow mappings spanning
# lines, no anchors). The awk pass builds parent links from indentation and emits records:
#   ERROR<TAB>message | DATASET<TAB>name | SAMPLE<TAB>path<TAB>format<TAB>records | SCRIPT<TAB>path
awk '
function unq(v) { sub(/^[ ]+/, "", v); sub(/[ ]+$/, "", v); if (v ~ /^".*"$/) v = substr(v, 2, length(v) - 2); return v }
BEGIN {
  OFS = "\t"
  nreq = split("name purpose required owning_agent source license snapshot staleness retrieval format size s3 integrity schema subset_rule update_strategy linkage_fields privacy limitations validation samples open_questions", REQ, " ")
  sp = 0; ndatasets = 0; nblocks = 0
}
/^[ ]*#/ || /^[ ]*$/ { next }
{
  line = $0
  match(line, /^ */); ind = RLENGTH; rest = substr(line, ind + 1)
  if (ind % 2 != 0) { print "ERROR", "line " NR ": indentation is not a multiple of 2" }
  if (rest ~ /^- /) {
    dash = ind; rest = substr(rest, 3)
    while (sp > 0 && st_ind[sp] >= dash) sp--
    pd = (sp > 0 ? st_nr[sp] : 0)
    path[NR] = path[pd] "[]"
    parent = NR
    sp++; st_ind[sp] = dash; st_nr[sp] = NR
  } else {
    while (sp > 0 && st_ind[sp] >= ind) sp--
    parent = (sp > 0 ? st_nr[sp] : 0)
    sp++; st_ind[sp] = ind; st_nr[sp] = NR
  }
  if (match(rest, /^[A-Za-z0-9_]+:( |$)/)) {
    key = substr(rest, 1, RLENGTH); sub(/:[ ]*$/, "", key)
    val = unq(substr(rest, RLENGTH + 1))
    if (!(parent in seen)) { seen[parent] = 1; blocks[++nblocks] = parent }
    if ((parent SUBSEP key) in kv) print "ERROR", "line " NR ": duplicate key " key
    kv[parent, key] = val; keyline[parent, key] = NR
    keys[parent] = keys[parent] " " key
    if (!(NR in path)) path[NR] = path[parent] "." key
    if (ind == 0 && key == "datasets") dsline = NR
    if (ind == 2 && parent == dsline && dsline > 0) { dsname[++ndatasets] = key; dsnr[ndatasets] = NR }
  }
}
END {
  if (kv[0, "manifest_version"] == "") print "ERROR", "missing top-level manifest_version"
  if (kv[0, "owning_agent"] != "dataset-engineer") print "ERROR", "top-level owning_agent must be dataset-engineer"
  if (!((0 SUBSEP "known_limits") in kv)) print "ERROR", "missing top-level known_limits"
  if (!((0 SUBSEP "human_verified_facts") in kv)) print "ERROR", "missing top-level human_verified_facts"
  if (dsline == 0) print "ERROR", "missing top-level datasets mapping"
  for (i = 1; i <= ndatasets; i++) {
    d = dsnr[i]; print "DATASET", dsname[i]
    for (r = 1; r <= nreq; r++) if (!((d SUBSEP REQ[r]) in kv)) print "ERROR", "dataset " dsname[i] ": missing required field " REQ[r]
    if (kv[d, "owning_agent"] != "dataset-engineer") print "ERROR", "dataset " dsname[i] ": owning_agent must be dataset-engineer"
    s = keyline[d, "source"]
    if (s != "" && !((s SUBSEP "documentation") in kv)) print "ERROR", "dataset " dsname[i] ": source.documentation is required"
  }
  for (b = 1; b <= nblocks; b++) {
    blk = blocks[b]; n = split(keys[blk], K, " ")
    for (j = 1; j <= n; j++) {
      k = K[j]; v = kv[blk, k]; where = "line " keyline[blk, k] " (" path[blk] "." k ")"
      if (k ~ /(^|_)status$/) {
        if (v != "VERIFIED" && v != "UNVERIFIED" && v != "PENDING_DOWNLOAD") print "ERROR", where ": status must be VERIFIED, UNVERIFIED, or PENDING_DOWNLOAD, got [" v "]"
        if (v == "VERIFIED" && (kv[blk, "verified_by"] == "" || kv[blk, "verified_on"] == "")) print "ERROR", where ": VERIFIED needs verified_by and verified_on in the same block"
      }
      if ((v == "UNVERIFIED" || v == "PENDING_DOWNLOAD") && kv[blk, "verify_step"] == "") print "ERROR", where ": " v " needs a verify_step in the same block"
      if (k == "verified_on" && v !~ /^[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]$/) print "ERROR", where ": verified_on must be YYYY-MM-DD"
      if (k == "verified_by" && v != "human") print "ERROR", where ": verified_by must be human (agents record agent_observations instead)"
      if (k == "observed_by" && v != "dataset-engineer") print "ERROR", where ": observed_by must name the observing agent"
      if (k == "observed_by" && kv[blk, "status"] != "UNVERIFIED") print "ERROR", where ": agent observations must stay UNVERIFIED"
      if (k == "script") print "SCRIPT", v
    }
    if ((blk SUBSEP "path") in kv && (blk SUBSEP "records") in kv) print "SAMPLE", kv[blk, "path"], kv[blk, "format"], kv[blk, "records"]
  }
}' "$MANIFEST" > "$TMP/struct"

STRUCT_ERRORS="$(grep -c '^ERROR' "$TMP/struct" || true)"
if [ "$STRUCT_ERRORS" = 0 ]; then
  pass "manifest structure, required fields (including staleness and source.documentation), and status rules"
else
  while IFS=$'\t' read -r _ msg; do fail "manifest: $msg"; done < <(grep '^ERROR' "$TMP/struct")
fi
DATASETS="$(awk -F'\t' '$1=="DATASET"{print $2}' "$TMP/struct" | tr '\n' ' ')"
NDS="$(awk -F'\t' '$1=="DATASET"' "$TMP/struct" | wc -l | tr -d ' ')"
if grep -qx $'DATASET\tdblp' "$TMP/struct" && [ "$NDS" -ge 4 ]; then
  pass "datasets present: $DATASETS(DBLP plus $((NDS - 1)) enrichment sources)"
else
  fail "need dblp plus at least three enrichment datasets, found: $DATASETS"
fi
DD="datasets.crossref.source.direct_download"
if ds_manifest_get "$MANIFEST" "$DD.sample_file_url" > /dev/null && ds_manifest_get "$MANIFEST" "$DD.full_file_url" > /dev/null \
  && ds_manifest_get "$MANIFEST" "$DD.sample_file_url_status" > /dev/null && ds_manifest_get "$MANIFEST" "$DD.full_file_url_status" > /dev/null; then
  pass "crossref source.direct_download has sample_file_url, full_file_url, and their statuses"
else
  fail "crossref source.direct_download must define sample_file_url, full_file_url, and *_status"
fi
UNVERIFIED_COUNT="$(grep -cE ':[ ]*UNVERIFIED[ ]*$' "$MANIFEST" || true)"
PENDING_COUNT="$(grep -cE 'status:[ ]*PENDING_DOWNLOAD' "$MANIFEST" || true)"
printf 'INFO manifest has %s UNVERIFIED fields and %s PENDING_DOWNLOAD blocks (expected until the human downloads and confirms)\n' "$UNVERIFIED_COUNT" "$PENDING_COUNT"

# ------------------------------------------------------------------ 3. referenced scripts
while IFS=$'\t' read -r _ s; do
  if [ -f "$DS_REPO_ROOT/$s" ]; then pass "referenced script exists: $s"; else fail "referenced script missing: $s"; fi
done < <(grep '^SCRIPT' "$TMP/struct")
for s in "$SCRIPTS_DIR"/*.sh; do
  if bash -n "$s" 2> "$TMP/bashn"; then pass "bash -n ${s#"$DS_REPO_ROOT"/}"; else fail "bash -n ${s#"$DS_REPO_ROOT"/}: $(cat "$TMP/bashn")"; fi
  # lib.sh and subset_lib.sh are sourced libraries; strict mode comes from the sourcing script.
  if [ "$(basename "$s")" != lib.sh ] && [ "$(basename "$s")" != subset_lib.sh ]; then
    if grep -q '^set -euo pipefail$' "$s"; then pass "strict mode in ${s#"$DS_REPO_ROOT"/}"; else fail "missing 'set -euo pipefail' in ${s#"$DS_REPO_ROOT"/}"; fi
  fi
done
# M4 regression: no dataset script may invoke a peer-to-peer client. This validator is excluded
# from the scan only because it holds the pattern list; it runs those tools only as failing shims.
P2P_RE='aria2c|transmission-(cli|remote|daemon|create)|qbittorrent|deluge|rtorrent|webtorrent|ctorrent|btdownload|magnet:\?|\.torrent([^A-Za-z0-9]|$)'
P2P_HITS=""
for s in "$SCRIPTS_DIR"/*; do
  [ -f "$s" ] || continue
  [ "$(basename "$s")" = validate-manifest.sh ] && continue
  if grep -nEi -e "$P2P_RE" "$s" > "$TMP/p2p" 2>/dev/null; then
    P2P_HITS="$P2P_HITS ${s#"$DS_REPO_ROOT"/}:$(head -n1 "$TMP/p2p")"
  fi
done
if [ -z "$P2P_HITS" ]; then
  pass "no script under datasets/scripts references a peer-to-peer client (aria2c, transmission, qbittorrent, deluge, rtorrent, webtorrent, .torrent files, magnet links)"
else
  fail "peer-to-peer client usage found:$P2P_HITS"
fi

# ------------------------------------------------------------------ 4. samples
if ds_find_python; then
  pass "python found: $(printf '%s ' "${DS_PY[@]}")"
  if "${DS_PY[@]}" -I -c 'import ast, sys; ast.parse(open(sys.argv[1], encoding="utf-8").read())' "$SCRIPTS_DIR/sample_tools.py"; then
    pass "sample_tools.py parses"
  else
    fail "sample_tools.py does not parse"
  fi
else
  fail "Python 3.8+ (python3, python, or py -3) is required for sample validation"
fi

NSAMPLES=0
while IFS=$'\t' read -r _ spath sformat srecords; do
  NSAMPLES=$((NSAMPLES + 1))
  full="$DS_REPO_ROOT/$spath"
  case "$spath" in datasets/samples/*) ;; *) fail "sample path outside datasets/samples: $spath"; continue ;; esac
  [ -e "$full" ] || { fail "sample missing: $spath"; continue; }
  if [ "${#DS_PY[@]}" -gt 0 ]; then
    if out="$("${DS_PY[@]}" -I "$SCRIPTS_DIR/sample_tools.py" check-sample --format "$sformat" --path "$full" --records "$srecords" 2>&1)"; then
      pass "sample $spath ($sformat, $srecords records, synthetic identifiers and keys only)"
    else
      fail "sample $spath: $out"
    fi
  fi
done < <(grep '^SAMPLE' "$TMP/struct")
[ "$NSAMPLES" -ge 4 ] && pass "manifest lists $NSAMPLES sample entries" || fail "manifest lists only $NSAMPLES sample entries"

if [ -f "$SAMPLES_DIR/README.md" ] && grep -q 'SYNTHETIC' "$SAMPLES_DIR/README.md"; then
  pass "datasets/samples/README.md labels the samples as synthetic"
else
  fail "datasets/samples/README.md must exist and label the samples SYNTHETIC"
fi

if [ -f "$SAMPLES_DIR/SHA256SUMS" ]; then
  if (cd "$SAMPLES_DIR" && sha256sum --check --quiet SHA256SUMS) > "$TMP/sums" 2>&1; then
    pass "sample checksums match datasets/samples/SHA256SUMS"
  else
    fail "sample checksum mismatch: $(tr '\n' ' ' < "$TMP/sums")"
  fi
else
  fail "datasets/samples/SHA256SUMS is missing"
fi

TOTAL=0
while IFS= read -r -d '' f; do
  rel="${f#"$SAMPLES_DIR"/}"
  case "$rel" in README.md | SHA256SUMS) continue ;; esac
  size="$(ds_size "$f")"
  TOTAL=$((TOTAL + size))
  [ "$size" -le "$SAMPLE_FILE_MAX_BYTES" ] || fail "sample file too large for the repository: $rel ($size bytes)"
  if [ -f "$SAMPLES_DIR/SHA256SUMS" ] && ! awk -v p="$rel" '{ sub(/^[0-9a-f]+[ *]+/, ""); if ($0 == p) found = 1 } END { exit !found }' "$SAMPLES_DIR/SHA256SUMS"; then
    fail "sample file not listed in SHA256SUMS: $rel"
  fi
  if command -v git >/dev/null 2>&1 && git -C "$DS_REPO_ROOT" rev-parse --git-dir >/dev/null 2>&1; then
    if git -C "$DS_REPO_ROOT" check-ignore -q --no-index "datasets/samples/$rel"; then
      fail "sample is hidden by .gitignore: datasets/samples/$rel ($(git -C "$DS_REPO_ROOT" check-ignore -v --no-index "datasets/samples/$rel"))"
    fi
  fi
done < <(find "$SAMPLES_DIR" -type f -print0 | sort -z)
if [ "$TOTAL" -le "$SAMPLES_TOTAL_MAX_BYTES" ]; then
  pass "sample files total $TOTAL bytes (limit $SAMPLES_TOTAL_MAX_BYTES), each within $SAMPLE_FILE_MAX_BYTES bytes, listed in SHA256SUMS, not git-ignored"
else
  fail "sample files total $TOTAL bytes, above $SAMPLES_TOTAL_MAX_BYTES"
fi

# ------------------------------------------------------------------ 5. ORCID minimization (privacy, m7)
if [ "${#DS_PY[@]}" -gt 0 ]; then
  "${DS_PY[@]}" -I "$SCRIPTS_DIR/sample_tools.py" orcid-minimize --in "$SAMPLES_DIR/orcid/synthetic-summaries" \
    --out "$TMP/orcid-min.jsonl" --n 50 > /dev/null
  LEAKS="$(grep -oE 'example\.org|biography|Fictitious biography|Placeholder City|Department of Placeholders|Fictitious Researcher|synthetic fixtures|E\. Testcase|"XX"' "$TMP/orcid-min.jsonl" | sort -u | tr '\n' ' ' || true)"
  KEPT="$(grep -c '"orcid"' "$TMP/orcid-min.jsonl" || true)"
  if [ -z "$LEAKS" ] && [ "$KEPT" = 5 ]; then
    pass "ORCID minimizer keeps 5 records and drops email, biography, other names, address, keywords, URLs, department, and role"
  else
    fail "ORCID minimizer output: kept=$KEPT leaked=[$LEAKS]"
  fi

  # m7 regression: a non-ASCII digit year (U+00B2) must not abort the run, and a bad record is
  # skipped and counted. The original isdigit()/int() code crashed with ValueError here.
  M7="$TMP/m7-orcid"
  mkdir -p "$M7"
  SUP="$(printf '\302\262')"
  sed "s#<common:year>[0-9][0-9]*</common:year>#<common:year>${SUP}</common:year>#g" \
    "$SAMPLES_DIR/orcid/synthetic-summaries/0000-0000-0000-1012.xml" > "$M7/a-superscript-year.xml"
  sed 's#<common:path>0000-0000-0000-2023</common:path>#<common:path>0000-0000-0000-2024</common:path>#' \
    "$SAMPLES_DIR/orcid/synthetic-summaries/0000-0000-0000-2023.xml" > "$M7/b-bad-check-digit.xml"
  M7RC=0
  "${DS_PY[@]}" -I "$SCRIPTS_DIR/sample_tools.py" orcid-minimize --in "$M7" --out "$TMP/m7.jsonl" --n 10 \
    > "$TMP/m7.out" 2> "$TMP/m7.err" || M7RC=$?
  if [ "$M7RC" = 0 ] && grep -q 'wrote 1 records and skipped 1' "$TMP/m7.out" \
    && grep -q '"publication_year": null' "$TMP/m7.jsonl" && ! grep -q "${SUP}" "$TMP/m7.jsonl"; then
    pass "m7: a U+00B2 year becomes null, a bad record is skipped and counted, the run completes"
  else
    fail "m7: orcid-minimize exit $M7RC: $(tr '\n' ' ' < "$TMP/m7.out") $(tail -n 2 "$TMP/m7.err" | tr '\n' ' ')"
  fi
fi

# ------------------------------------------------------------------ 6. scripts make no network calls by default
P2P_TOOLS=(aria2c transmission-cli transmission-remote transmission-daemon qbittorrent qbittorrent-nox deluge deluge-console rtorrent webtorrent ctorrent btdownloadcurses)
mkdir -p "$TMP/bin"
for tool in curl wget aws "${P2P_TOOLS[@]}"; do
  printf '#!/usr/bin/env bash\nprintf "%%s %%s\\n" "%s" "$*" >> "%s"\nexit 97\n' "$tool" "$TMP/network-calls" > "$TMP/bin/$tool"
  chmod +x "$TMP/bin/$tool"
done
LAST_RC=0
run_offline() {
  # run_offline ok <description> <script> [args...]
  # run_offline refused <description> <expected error regex> <script> [args...]
  local expect="$1" desc="$2" rc=0 want=""
  shift 2
  if [ "$expect" = refused ]; then want="$1"; shift; fi
  : > "$TMP/network-calls"
  PATH="$TMP/bin:$PATH" SCHOLARCHAIN_DATASETS_DIR="$TMP/downloads" bash "$@" > "$TMP/run.out" 2>&1 || rc=$?
  LAST_RC="$rc"
  if [ -s "$TMP/network-calls" ]; then
    fail "$desc: attempted a network tool call: $(tr '\n' ' ' < "$TMP/network-calls")"
  elif [ "$expect" = ok ] && [ "$rc" != 0 ]; then
    fail "$desc: expected success, exit $rc: $(tail -n 2 "$TMP/run.out" | tr '\n' ' ')"
  elif [ "$expect" = refused ] && [ "$rc" = 0 ]; then
    fail "$desc: expected a refusal, but it exited 0"
  elif [ "$expect" = refused ] && ! grep -qE -e "$want" "$TMP/run.out"; then
    fail "$desc: refused for an unexpected reason: $(tail -n 2 "$TMP/run.out" | tr '\n' ' ')"
  else
    pass "$desc (exit $rc, no network tool called)"
  fi
}
S="$SCRIPTS_DIR"
for f in fetch-dblp fetch-openalex fetch-orcid fetch-crossref extract-dblp-doi-slice fetch-openalex-subset \
  fetch-crossref-subset fetch-orcid-subset; do
  run_offline ok "$f.sh default mode is a plan" "$S/$f.sh"
  run_offline ok "$f.sh --help" "$S/$f.sh" --help
done
run_offline ok "make-samples.sh --help" "$S/make-samples.sh" --help
CONFIRM='requires --confirm-full'
run_offline refused "fetch-dblp.sh --full without --confirm-full" "$CONFIRM" "$S/fetch-dblp.sh" --full
run_offline refused "fetch-dblp.sh --sample above the byte ceiling" 'exceeds the sample ceiling' \
  "$S/fetch-dblp.sh" --sample --max-bytes 1099511627776
run_offline refused "fetch-openalex.sh --full without --confirm-full" "$CONFIRM" \
  "$S/fetch-openalex.sh" --full --key data/jsonl/works/part_0000.gz
run_offline refused "fetch-openalex.sh rejects an s3:// URI as a key" 'invalid object key' \
  "$S/fetch-openalex.sh" --sample --key s3://openalex/data
run_offline refused "fetch-openalex.sh --sample without keys" 'no --key or --license-key' "$S/fetch-openalex.sh" --sample
run_offline refused "fetch-orcid.sh --sample without --url" '--url is required' "$S/fetch-orcid.sh" --sample --name x.tar.gz
run_offline refused "fetch-orcid.sh --full without --confirm-full" "$CONFIRM" \
  "$S/fetch-orcid.sh" --full --url https://example.org/f --name f
run_offline refused "fetch-orcid.sh rejects a --name that collides with sample naming" "reserved for sample files" \
  "$S/fetch-orcid.sh" --full --confirm-full --url https://example.org/f --name f.prefix-1024
run_offline refused "fetch-crossref.sh --full without --confirm-full" "$CONFIRM" "$S/fetch-crossref.sh" --full
run_offline refused "fetch-crossref.sh --max-full-bytes above the fixed ceiling" 'exceeds the fixed ceiling' \
  "$S/fetch-crossref.sh" --full --confirm-full --max-full-bytes 1099511627776
# M4 regression: with the manifest's null direct URL, network modes print manual instructions,
# exit 3, and call no network tool (the shims would record curl, aws, or any peer-to-peer client).
for args in "--sample" "--full --confirm-full" "--full --confirm-full --target full-file"; do
  IFS=' ' read -r -a A <<< "$args"
  run_offline refused "fetch-crossref.sh $args with a null direct URL prints manual instructions" \
    'MANUAL ACTION REQUIRED.*' "$S/fetch-crossref.sh" "${A[@]}"
  if [ "$LAST_RC" = 3 ] && grep -q 'No network call was made' "$TMP/run.out"; then
    pass "fetch-crossref.sh $args exits 3 and states that no network call was made"
  else
    fail "fetch-crossref.sh $args: expected exit 3 and the no-network statement, got exit $LAST_RC"
  fi
done

# make-samples.sh guard (m6): resolved, case-insensitive, and checked before any directory is made.
run_offline refused "make-samples.sh refuses to write into datasets/samples" 'refusing to write into datasets/samples' \
  "$S/make-samples.sh" --dataset dblp \
  --in "$SAMPLES_DIR/dblp/synthetic-dblp-sample.xml" --out "$SAMPLES_DIR/dblp/should-not-exist.xml"
[ ! -e "$SAMPLES_DIR/dblp/should-not-exist.xml" ] || fail "make-samples.sh wrote into datasets/samples"
m6_case() {
  # m6_case <description> <new directory that must not appear> <--out value>
  run_offline refused "m6: make-samples.sh refuses $1" 'refusing to write into datasets/samples' \
    "$S/make-samples.sh" --dataset dblp --in "$SAMPLES_DIR/dblp/synthetic-dblp-sample.xml" --out "$3"
  if [ -e "$2" ]; then
    fail "m6: make-samples.sh created $2 before refusing"
    rm -rf -- "$2"
  else
    pass "m6: no directory created for $1"
  fi
}
m6_case "a '..' path into datasets/samples" "$SAMPLES_DIR/dblp/m6-dotdot" "$TMP/../../samples/dblp/m6-dotdot/x.xml"
m6_case "an upper-case path into datasets/samples" "$SAMPLES_DIR/dblp/m6-case" "$DS_REPO_ROOT/DATASETS/SAMPLES/dblp/m6-case/x.xml"
m6_case "a relative path into datasets/samples" "$SAMPLES_DIR/dblp/m6-rel" "datasets/samples/dblp/m6-rel/x.xml"
if command -v cygpath >/dev/null 2>&1; then
  m6_case "a Windows backslash path into datasets/samples" "$SAMPLES_DIR/dblp/m6-win" "$(cygpath -w "$SAMPLES_DIR")\\dblp\\m6-win\\x.xml"
fi
if MSYS=winsymlinks:nativestrict ln -s "$SAMPLES_DIR" "$TMP/link-to-samples" 2>/dev/null && [ -L "$TMP/link-to-samples" ]; then
  m6_case "a symlinked path into datasets/samples" "$SAMPLES_DIR/dblp/m6-link" "$TMP/link-to-samples/dblp/m6-link/x.xml"
else
  printf 'INFO m6 symlink case skipped: this system cannot create a symlink here\n'
fi
run_offline ok "make-samples.sh extracts a bounded local DBLP sample offline" "$S/make-samples.sh" --dataset dblp \
  --in "$SAMPLES_DIR/dblp/synthetic-dblp-sample.xml" --n 3 --out "$TMP/local/dblp-3.xml"
run_offline ok "make-samples.sh is idempotent on re-run" "$S/make-samples.sh" --dataset dblp \
  --in "$SAMPLES_DIR/dblp/synthetic-dblp-sample.xml" --n 3 --out "$TMP/local/dblp-3.xml"
if [ -f "$TMP/local/dblp-3.xml" ] && [ "$(grep -cE '^<(article|inproceedings)[ >]' "$TMP/local/dblp-3.xml")" = 3 ]; then
  pass "local DBLP extract has exactly 3 records"
else
  fail "local DBLP extract does not have 3 records"
fi
run_offline refused "make-samples.sh enforces the 500-record ceiling" 'between 1 and 500' "$S/make-samples.sh" --dataset crossref \
  --in "$SAMPLES_DIR/crossref/synthetic-crossref-works.jsonl" --n 501 --out "$TMP/local/c.jsonl"

# ------------------------------------------------------------------ 7. stubbed transfers (M1, M4, m3)
# curl and aws are replaced by stubs that serve a local fake object; df is stubbed so that the
# free-space rule can be tested in both directions. Peer-to-peer tools stay failing shims.
SB="$TMP/stubbin"
mkdir -p "$SB"
for tool in wget "${P2P_TOOLS[@]}"; do cp "$TMP/bin/$tool" "$SB/$tool"; done
cat > "$SB/aws" <<'STUB'
#!/usr/bin/env bash
printf 'aws %s\n' "$*" >> "$STUB_LOG"
op="${2:-}"; query=""; range=""; out=""
shift 2
while [ $# -gt 0 ]; do
  case "$1" in
    --query) query="$2"; shift 2 ;;
    --range) range="$2"; shift 2 ;;
    --bucket | --key | --output) shift 2 ;;
    --*) shift ;;
    *) out="$1"; shift ;;
  esac
done
case "$op" in
  head-object)
    case "$query" in
      ContentLength) wc -c < "$STUB_OBJECT" | tr -d ' ' ;;
      ETag) printf '"%s"\n' "$STUB_ETAG" ;;
    esac ;;
  get-object)
    if [ -n "$range" ]; then end="${range#bytes=0-}"; head -c $((end + 1)) "$STUB_OBJECT" > "$out"
    else cat "$STUB_OBJECT" > "$out"; fi
    printf '{}\n' ;;
  *) exit 2 ;;
esac
STUB
cat > "$SB/curl" <<'STUB'
#!/usr/bin/env bash
printf 'curl %s\n' "$*" >> "$STUB_LOG"
out=""; range=""; head=0; url=""
while [ $# -gt 0 ]; do
  case "$1" in
    --output | -o) out="$2"; shift 2 ;;
    --range) range="$2"; shift 2 ;;
    --head | -I) head=1; shift ;;
    --connect-timeout | --retry | --max-filesize | --proto | --continue-at | -C) shift 2 ;;
    --*) shift ;;
    *) url="$1"; shift ;;
  esac
done
if [ "$head" = 1 ]; then printf 'HTTP/1.1 200 OK\r\nLast-Modified: Sat, 31 Oct 2026 00:00:00 GMT\r\n\r\n'; exit 0; fi
# STUB_URL_MAP (optional): lines "<url><TAB><local file>"; a listed URL serves its own object, so
# tests can tell which URL a file came from. Any other URL serves STUB_OBJECT.
obj="$STUB_OBJECT"
if [ -n "${STUB_URL_MAP:-}" ] && [ -f "$STUB_URL_MAP" ]; then
  m="$(awk -F'\t' -v u="$url" '$1 == u { print $2; exit }' "$STUB_URL_MAP")"
  [ -z "$m" ] || obj="$m"
fi
emit() { if [ -n "$range" ]; then head -c $((${range#0-} + 1)) "$obj"; else cat "$obj"; fi; }
if [ -n "$out" ]; then emit > "$out"; else emit; fi
STUB
# df modes. The spaces-* and wrapped-* modes mimic Git Bash, whose root mount is shown as the
# Filesystem "C:/Program Files/Git", and df output where a long Filesystem name wraps the figures
# onto the next line. Reading field 4 of line 2 gives Used (spaces-*) or nothing (wrapped-*).
cat > "$SB/df" <<'STUB'
#!/usr/bin/env bash
printf 'df %s\n' "$*" >> "$STUB_LOG"
H='Filesystem 1024-blocks Used Available Capacity Mounted on\n'
case "${STUB_DF_MODE:-large}" in
  large) printf "${H}stub 209715200 0 104857600 0%% /\n" ;;
  low) printf "${H}stub 2097152 0 1048576 50%% /\n" ;;
  spaces-low) printf "${H}C:/Program Files/Git 209715200 104857600 1048576 50%% /\n" ;;
  spaces-large) printf "${H}C:/Program Files/Git 209715200 0 104857600 0%% /c/Program Files\n" ;;
  wrapped-large) printf "${H}//very-long-file-server-name/share with spaces\n     209715200 0 104857600 0%% /mnt/share\n" ;;
  wrapped-low) printf "${H}//very-long-file-server-name/share with spaces\n     209715200 104857600 1048576 50%% /mnt/share\n" ;;
  garbage) printf "${H}stub n/a n/a n/a n/a /\n" ;;
  *) exit 1 ;;
esac
STUB
chmod +x "$SB"/*
STUB_OBJ="$TMP/stub-object.bin"
awk 'BEGIN { for (i = 0; i < 100; i++) printf "synthetic stub object line %04d for offline tests\n", i }' > "$STUB_OBJ"
STUB_SIZE="$(ds_size "$STUB_OBJ")"
STUB_SHA="$(ds_sha256 "$STUB_OBJ")"
STUB_MD5="$(ds_md5 "$STUB_OBJ")"
SD="$TMP/stub-downloads"

run_stub() {
  # run_stub ok|refused <description> <expected output regex or ''> <script> [args...]
  local expect="$1" desc="$2" want="$3" rc=0
  shift 3
  : > "$TMP/network-calls"
  PATH="$SB:$PATH" STUB_LOG="$TMP/stub-calls" STUB_OBJECT="$STUB_OBJ" STUB_ETAG="$STUB_MD5" \
    STUB_URL_MAP="$TMP/url-map" STUB_DF_MODE="${STUB_DF_MODE:-large}" SCHOLARCHAIN_DATASETS_DIR="$SD" \
    bash "$@" > "$TMP/stub.out" 2>&1 || rc=$?
  if [ -s "$TMP/network-calls" ]; then
    fail "$desc: called a forbidden tool: $(tr '\n' ' ' < "$TMP/network-calls")"
  elif [ "$expect" = ok ] && [ "$rc" != 0 ]; then
    fail "$desc: expected success, exit $rc: $(tail -n 2 "$TMP/stub.out" | tr '\n' ' ')"
  elif [ "$expect" = refused ] && [ "$rc" = 0 ]; then
    fail "$desc: expected a refusal, but it exited 0"
  elif [ -n "$want" ] && ! grep -qE -e "$want" "$TMP/stub.out"; then
    fail "$desc: output lacks /$want/: $(tail -n 2 "$TMP/stub.out" | tr '\n' ' ')"
  else
    pass "$desc (exit $rc)"
  fi
}
# full_files_ok <root> <label>: every file whose provenance says kind=full must be the complete
# stub object; at least one must exist.
full_files_ok() {
  local root="$1" label="$2" n=0 bad="" prov data
  while IFS= read -r prov; do
    [ -n "$prov" ] || continue
    data="${prov%.provenance}"
    n=$((n + 1))
    if [ ! -f "$data" ] || [ "$(ds_size "$data")" != "$STUB_SIZE" ] || [ "$(ds_sha256 "$data")" != "$STUB_SHA" ]; then
      bad="$bad ${data#"$SD"/}"
    fi
  done < <(grep -rlx 'kind=full' --include='*.provenance' "$root" 2>/dev/null || true)
  if [ "$n" -ge 1 ] && [ -z "$bad" ]; then
    pass "$label: $n kind=full file(s), each the complete $STUB_SIZE-byte object (SHA-256 matches)"
  else
    fail "$label: kind=full files=$n, truncated or wrong:${bad:- none}"
  fi
}
no_full_files() {
  if grep -rlx 'kind=full' --include='*.provenance' "$1" > /dev/null 2>&1; then
    fail "$2: a sample run left a kind=full file"
  else
    pass "$2: a sample run leaves no kind=full file"
  fi
}

# M1 regression (OpenAlex): sample then full on the same key. The original script saved the sample
# under the full path and the full run skipped it as "already present and verified".
OA_KEY="data/jsonl/works/updated_date=2026-01-01/part_000.gz"
: > "$TMP/stub-calls"
run_stub ok "M1 openalex: --sample of a key (1024-byte cap)" '' "$S/fetch-openalex.sh" --sample --key "$OA_KEY" --max-bytes 1024
no_full_files "$SD/openalex" "M1 openalex"
: > "$TMP/stub-calls"
run_stub ok "M1 openalex: --full --confirm-full of the same key" '' "$S/fetch-openalex.sh" --full --confirm-full --key "$OA_KEY"
if grep '^aws s3api get-object' "$TMP/stub-calls" | grep -qv -- '--range'; then
  pass "M1 openalex: the full run performed a complete GET instead of reusing the sample"
else
  fail "M1 openalex: the full run made no complete GET (it reused or skipped the sample)"
fi
full_files_ok "$SD/openalex" "M1 openalex"
: > "$TMP/stub-calls"
run_stub ok "M1 openalex: full re-run is idempotent" 'already present and verified \(full\)' \
  "$S/fetch-openalex.sh" --full --confirm-full --key "$OA_KEY"
if grep -q '^aws s3api get-object' "$TMP/stub-calls"; then fail "M1 openalex: idempotent re-run downloaded again"; else pass "M1 openalex: idempotent re-run made no GET"; fi

# Same sequence for ORCID (HTTPS).
OR_URL="https://example.invalid/orcid-stub.xml"
: > "$TMP/stub-calls"
run_stub ok "M1 orcid: --sample (1024-byte cap)" '' "$S/fetch-orcid.sh" --sample --url "$OR_URL" --name orcid-stub.xml --max-bytes 1024
no_full_files "$SD/orcid" "M1 orcid"
: > "$TMP/stub-calls"
run_stub ok "M1 orcid: --full --confirm-full of the same file" '' "$S/fetch-orcid.sh" --full --confirm-full --url "$OR_URL" --name orcid-stub.xml
full_files_ok "$SD/orcid" "M1 orcid"

# Crossref with a recorded direct URL (stub manifest copy; the real manifest keeps null).
CM="$TMP/manifest-with-url.yaml"
sed -e 's#^        sample_file_url: null$#        sample_file_url: "https://example.invalid/crossref-stub.jsonl"#' \
  -e 's#^        sample_file_url_status: UNVERIFIED$#        sample_file_url_status: VERIFIED#' "$MANIFEST" > "$CM"
if [ "$(ds_manifest_get "$CM" "$DD.sample_file_url")" = "https://example.invalid/crossref-stub.jsonl" ]; then
  pass "stub manifest records a Crossref sample_file_url"
else
  fail "could not build the stub manifest with a Crossref URL"
fi
: > "$TMP/stub-calls"
run_stub ok "crossref: --sample with a recorded URL (1024-byte cap)" '' "$S/fetch-crossref.sh" --manifest "$CM" --sample --max-bytes 1024
if [ -f "$SD/crossref/sample-file/samples/crossref-stub.jsonl.prefix-1024" ] \
  && [ "$(ds_size "$SD/crossref/sample-file/samples/crossref-stub.jsonl.prefix-1024")" -le 1024 ]; then
  pass "crossref: the sample lands under crossref/sample-file/samples/ within the byte cap"
else
  fail "crossref: sample file missing or above the byte cap"
fi
no_full_files "$SD/crossref" "crossref"
for mode in low broken; do
  : > "$TMP/stub-calls"
  STUB_DF_MODE="$mode" run_stub refused "m3 crossref: --full refused when df reports $mode free space" \
    'below the required|cannot determine free disk space' "$S/fetch-crossref.sh" --manifest "$CM" --full --confirm-full
  if grep -q '^curl ' "$TMP/stub-calls"; then fail "m3 crossref ($mode df): curl was called before the free-space check"; else pass "m3 crossref ($mode df): no network call before the refusal"; fi
done
: > "$TMP/stub-calls"
run_stub refused "m3 crossref: --full refused when the object exceeds --max-full-bytes" 'larger than the full-download limit' \
  "$S/fetch-crossref.sh" --manifest "$CM" --full --confirm-full --max-full-bytes 1000
if [ -e "$SD/crossref/sample-file/full/crossref-stub.jsonl" ] || [ -e "$SD/crossref/sample-file/full/crossref-stub.jsonl.part" ]; then
  fail "m3 crossref: data above the limit was left on disk"
else
  pass "m3 crossref: nothing above the limit was left on disk"
fi
: > "$TMP/stub-calls"
run_stub ok "crossref: --full --confirm-full with a recorded URL after a sample" '' "$S/fetch-crossref.sh" --manifest "$CM" --full --confirm-full
full_files_ok "$SD/crossref" "crossref"

# ------------------------------------------------------------------ 8. round-2 regressions (repair 2)
# Distinct gzip objects per URL (served through STUB_URL_MAP), so a test can tell which URL the
# bytes on disk came from. gzip -n keeps them deterministic.
: > "$TMP/url-map"
mkobj() {
  # mkobj <file> <label>: a gzip object of about 2 KB whose first bytes depend on <label>.
  awk -v l="$2" 'BEGIN { for (i = 0; i < 60; i++) printf "%s synthetic stub line %04d %d\n", l, i, (i * 7919) % 104729 }' \
    | gzip -n -c > "$1"
}
map_url() { printf '%s\t%s\n' "$1" "$2" >> "$TMP/url-map"; }
# has_file <root> <kind> <source_url> <expected bytes file>: true when some file under <root> has a
# provenance with kind=<kind> and source_url=<source_url> and its bytes equal <expected bytes file>.
has_file() {
  local prov data want
  want="$(ds_sha256 "$4")"
  while IFS= read -r prov; do
    [ -n "$prov" ] || continue
    data="${prov%.provenance}"
    if grep -qxF "kind=$2" "$prov" && [ -f "$data" ] && [ "$(ds_sha256 "$data")" = "$want" ]; then return 0; fi
  done < <(grep -rlxF "source_url=$3" --include='*.provenance' "$1" 2>/dev/null || true)
  return 1
}
check() { if "$@"; then pass "$CHECK_DESC"; else fail "$CHECK_DESC"; fi; }

# --- Major 1 (Crossref): sample-file and full-file URLs with the same last segment must never share
# a download, and a changed URL for the same target must be fetched again.
XA="$TMP/xr-sample-0.jsonl.gz"; XB="$TMP/xr-full-0.jsonl.gz"; XA2="$TMP/xr-sample2-0.jsonl.gz"
mkobj "$XA" sample-file-object; mkobj "$XB" full-file-object; mkobj "$XA2" sample-file-object-v2
XU_A="https://example.invalid/sample/0.jsonl.gz"
XU_B="https://example.invalid/full/0.jsonl.gz"
XU_A2="https://example.invalid/sample-v2/0.jsonl.gz"
map_url "$XU_A" "$XA"; map_url "$XU_B" "$XB"; map_url "$XU_A2" "$XA2"
CM2="$TMP/manifest-two-urls.yaml"
sed -e "s#^        sample_file_url: null\$#        sample_file_url: \"$XU_A\"#" \
  -e "s#^        full_file_url: null\$#        full_file_url: \"$XU_B\"#" \
  -e 's#^        sample_file_url_status: UNVERIFIED$#        sample_file_url_status: VERIFIED#' \
  -e 's#^        full_file_url_status: UNVERIFIED$#        full_file_url_status: VERIFIED#' "$MANIFEST" > "$CM2"
CM3="$TMP/manifest-changed-url.yaml"
sed -e "s#$XU_A#$XU_A2#" "$CM2" > "$CM3"
if [ "$(ds_manifest_get "$CM2" "$DD.full_file_url")" = "$XU_B" ] && [ "$(ds_manifest_get "$CM3" "$DD.sample_file_url")" = "$XU_A2" ]; then
  pass "r2 crossref: stub manifests with two same-named URLs and with a changed URL"
else
  fail "r2 crossref: could not build the stub manifests"
fi
XO="$TMP/xr-out"
xhead() { head -c "$2" "$1" > "$1.head-$2"; }
xhead "$XA" 64; xhead "$XB" 64; xhead "$XA2" 64
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --full of the sample-file target" '' \
  "$S/fetch-crossref.sh" --manifest "$CM2" --out "$XO" --full --confirm-full
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --full of the full-file target with the same file name" '' \
  "$S/fetch-crossref.sh" --manifest "$CM2" --out "$XO" --full --confirm-full --target full-file --max-full-bytes 1048576
if grep -q 'already present' "$TMP/stub.out" || ! grep -q -- " $XU_B\$" "$TMP/stub-calls"; then
  fail "r2 crossref (Major 1): the full-file run reused the sample-file download instead of fetching $XU_B"
else
  pass "r2 crossref (Major 1): the full-file run fetched its own URL"
fi
CHECK_DESC="r2 crossref (Major 1): a kind=full file with source_url=full-file URL holds the full-file object"
check has_file "$XO" full "$XU_B" "$XB"
CHECK_DESC="r2 crossref (Major 1): the sample-file full download is still the sample-file object"
check has_file "$XO" full "$XU_A" "$XA"
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --sample of the sample-file target" '' \
  "$S/fetch-crossref.sh" --manifest "$CM2" --out "$XO" --sample --max-bytes 64
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --sample of the full-file target with the same file name" '' \
  "$S/fetch-crossref.sh" --manifest "$CM2" --out "$XO" --sample --max-bytes 64 --target full-file
CHECK_DESC="r2 crossref (Major 1): the full-file sample prefix comes from the full-file URL, not the sample-file prefix"
check has_file "$XO" byte-range-prefix "$XU_B" "$XB.head-64"
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --full after the manifest URL of the same target changed" '' \
  "$S/fetch-crossref.sh" --manifest "$CM3" --out "$XO" --full --confirm-full
if grep -q 'already present' "$TMP/stub.out"; then
  fail "r2 crossref (Major 1): a changed sample_file_url reused the file from the old URL (--full)"
else
  pass "r2 crossref (Major 1): a changed sample_file_url is fetched again (--full)"
fi
CHECK_DESC="r2 crossref (Major 1): after the URL change the kind=full file holds the new object"
check has_file "$XO" full "$XU_A2" "$XA2"
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: --sample after the manifest URL of the same target changed" '' \
  "$S/fetch-crossref.sh" --manifest "$CM3" --out "$XO" --sample --max-bytes 64
CHECK_DESC="r2 crossref (Major 1): after the URL change the sample prefix comes from the new URL"
check has_file "$XO" byte-range-prefix "$XU_A2" "$XA2.head-64"
: > "$TMP/stub-calls"
run_stub ok "r2 crossref: an unchanged re-run is still idempotent" 'already present and verified' \
  "$S/fetch-crossref.sh" --manifest "$CM3" --out "$XO" --full --confirm-full
if grep -q '^curl ' "$TMP/stub-calls"; then fail "r2 crossref: idempotent re-run called curl"; else pass "r2 crossref: idempotent re-run made no curl call"; fi

# --- Major 1 (ORCID): the same --name with another --url must be fetched again.
OU_A="https://example.invalid/orcid-a/f.xml"; OU_B="https://example.invalid/orcid-b/f.xml"
OA="$TMP/orcid-a.bin"; OB="$TMP/orcid-b.bin"
mkobj "$OA" orcid-object-a; mkobj "$OB" orcid-object-b
map_url "$OU_A" "$OA"; map_url "$OU_B" "$OB"
xhead "$OA" 64; xhead "$OB" 64
OO="$TMP/orcid-out"
for mode in sample full; do
  if [ "$mode" = sample ]; then MARGS=(--sample --max-bytes 64); KIND=byte-range-prefix; WANT="$OB.head-64"
  else MARGS=(--full --confirm-full); KIND=full; WANT="$OB"; fi
  run_stub ok "r2 orcid: --$mode --url A --name f" '' "$S/fetch-orcid.sh" --out "$OO" "${MARGS[@]}" --url "$OU_A" --name f.xml
  : > "$TMP/stub-calls"
  run_stub ok "r2 orcid: --$mode --url B --name f" '' "$S/fetch-orcid.sh" --out "$OO" "${MARGS[@]}" --url "$OU_B" --name f.xml
  if grep -q 'already present' "$TMP/stub.out" || ! grep -q -- " $OU_B\$" "$TMP/stub-calls"; then
    fail "r2 orcid (Major 1, --$mode): --url B reused the file downloaded from --url A"
  else
    pass "r2 orcid (Major 1, --$mode): --url B was fetched"
  fi
  CHECK_DESC="r2 orcid (Major 1, --$mode): the $KIND file for name f now holds the object from --url B"
  check has_file "$OO" "$KIND" "$OU_B" "$WANT"
done

# --- ORCID full download: hard size cap and offline free-space check (same rules as Crossref m3).
: > "$TMP/stub-calls"
run_offline refused "r2 orcid: --max-full-bytes above the fixed ceiling" 'exceeds the fixed ceiling' \
  "$S/fetch-orcid.sh" --full --confirm-full --url "$OU_B" --name f.xml --max-full-bytes 1099511627776
: > "$TMP/stub-calls"
run_stub refused "r2 orcid: --full refused when the file exceeds --max-full-bytes" 'larger than the full-download limit' \
  "$S/fetch-orcid.sh" --out "$OO" --full --confirm-full --url "$OU_B" --name over.xml --max-full-bytes 100
if [ -e "$OO/orcid/full/over.xml" ] || [ -e "$OO/orcid/full/over.xml.part" ]; then
  fail "r2 orcid: data above the limit was left on disk"
else
  pass "r2 orcid: nothing above the limit was left on disk"
fi
: > "$TMP/stub-calls"
SCHOLARCHAIN_ORCID_MAX_FULL_BYTES=100 run_stub refused "r2 orcid: SCHOLARCHAIN_ORCID_MAX_FULL_BYTES is enforced" \
  'larger than the full-download limit' "$S/fetch-orcid.sh" --out "$OO" --full --confirm-full --url "$OU_B" --name env.xml
for mode in low broken garbage spaces-low; do
  : > "$TMP/stub-calls"
  STUB_DF_MODE="$mode" run_stub refused "r2 orcid: --full refused when df reports $mode free space" \
    'below the required|cannot determine free disk space' \
    "$S/fetch-orcid.sh" --out "$OO" --full --confirm-full --url "$OU_B" --name "df-$mode.xml"
  if grep -q '^curl ' "$TMP/stub-calls"; then fail "r2 orcid ($mode df): curl was called before the free-space check"; else pass "r2 orcid ($mode df): no network call before the refusal"; fi
done

# --- df parsing (lib.sh ds_require_free_space). Requirement 60 GiB. Reading field 4 of line 2
# accepts spaces-low (it reads Used, 100 GiB) and refuses spaces-large and wrapped-large.
df_case() {
  # df_case <df mode> ok|refused
  local rc=0
  PATH="$SB:$PATH" STUB_LOG="$TMP/stub-calls" STUB_DF_MODE="$1" \
    bash -c '. "$1"; ds_require_free_space "$2" "$3"' _ "$SCRIPTS_DIR/lib.sh" "$TMP" $((60 * 1024 * 1024 * 1024)) \
    > "$TMP/df.out" 2>&1 || rc=$?
  if [ "$2" = ok ] && [ "$rc" = 0 ]; then pass "df parsing: $1 output is accepted (100 GiB free)"
  elif [ "$2" = refused ] && [ "$rc" != 0 ] && grep -qE 'below the required|cannot determine free disk space' "$TMP/df.out"; then
    pass "df parsing: $1 output is refused (exit $rc)"
  else fail "df parsing: $1 output: expected $2, got exit $rc: $(tail -n 1 "$TMP/df.out")"; fi
}
df_case large ok
df_case low refused
df_case spaces-low refused
df_case spaces-large ok
df_case wrapped-large ok
df_case wrapped-low refused
df_case garbage refused
df_case broken refused

# --- DBLP: stubbed sample then full. The sample must not land at the full-dump path, and a file at
# the full-dump path whose provenance is not kind=full must not be taken for the dump even when its
# bytes match the published MD5 (a sample saved there by the earlier layout).
DBLP_OBJ="$TMP/dblp-stub.xml.gz"; mkobj "$DBLP_OBJ" dblp-dump-object
DBLP_MD5="$(ds_md5 "$DBLP_OBJ")"
printf '%s  dblp.xml.gz\n' "$DBLP_MD5" > "$TMP/dblp-stub.md5"
printf '<!-- synthetic stub dtd -->\n' > "$TMP/dblp-stub.dtd"
map_url "https://dblp.org/xml/dblp.xml.gz" "$DBLP_OBJ"
map_url "https://dblp.org/xml/dblp.xml.gz.md5" "$TMP/dblp-stub.md5"
map_url "https://dblp.org/xml/dblp.dtd" "$TMP/dblp-stub.dtd"
DU="https://dblp.org/xml/dblp.xml.gz"
dblp_full_get() { grep -E -- " https://dblp\.org/xml/dblp\.xml\.gz\$" "$TMP/stub-calls" | grep -v -e '--range' -e '--head' | grep -q .; }
DO="$TMP/dblp-out"; DDIR="$DO/dblp/md5=$DBLP_MD5"
: > "$TMP/stub-calls"
run_stub ok "r2 dblp: --sample (64-byte cap)" '' "$S/fetch-dblp.sh" --out "$DO" --sample --max-bytes 64
if [ -f "$DDIR/samples/dblp.xml.gz.prefix-64" ] && [ "$(ds_size "$DDIR/samples/dblp.xml.gz.prefix-64")" -le 64 ] && [ ! -e "$DDIR/dblp.xml.gz" ]; then
  pass "r2 dblp: the sample lands under md5=<md5>/samples/ and nothing is written at the full-dump path"
else
  fail "r2 dblp: the sample is missing from md5=<md5>/samples/ or a file exists at the full-dump path $DDIR/dblp.xml.gz"
fi
no_full_files "$DO" "r2 dblp"
: > "$TMP/stub-calls"
run_stub ok "r2 dblp: --full --confirm-full after the sample" '' "$S/fetch-dblp.sh" --out "$DO" --full --confirm-full
CHECK_DESC="r2 dblp: the full run made a complete GET of dblp.xml.gz"
check dblp_full_get
CHECK_DESC="r2 dblp: the kind=full dump is the complete object"
check has_file "$DO" full "$DU" "$DBLP_OBJ"
DL="$TMP/dblp-legacy"; DLDIR="$DL/dblp/md5=$DBLP_MD5"
run_stub ok "r2 dblp: --sample with a cap above the object size" '' "$S/fetch-dblp.sh" --out "$DL" --sample --max-bytes 1048576
# Simulate the earlier layout: a complete-size prefix plus its kind=byte-range-prefix provenance at
# the full-dump path. If the sample did not land in samples/ (prefix-path defect), fail, not abort.
if [ -f "$DLDIR/samples/dblp.xml.gz.prefix-1048576" ] && [ -f "$DLDIR/samples/dblp.xml.gz.prefix-1048576.provenance" ]; then
  cp "$DLDIR/samples/dblp.xml.gz.prefix-1048576" "$DLDIR/dblp.xml.gz"
  cp "$DLDIR/samples/dblp.xml.gz.prefix-1048576.provenance" "$DLDIR/dblp.xml.gz.provenance"
  pass "r2 dblp: the large-cap sample lands under md5=<md5>/samples/"
else
  fail "r2 dblp: the large-cap sample is not under md5=<md5>/samples/ (sample written to another path)"
fi
: > "$TMP/stub-calls"
run_stub ok "r2 dblp: --full with a byte-range-prefix file at the full-dump path" '' "$S/fetch-dblp.sh" --out "$DL" --full --confirm-full
if grep -q 'full dump already present' "$TMP/stub.out" || ! dblp_full_get; then
  fail "r2 dblp: a kind=byte-range-prefix file at the full-dump path was taken for the full dump"
else
  pass "r2 dblp: a kind=byte-range-prefix file at the full-dump path is not taken for the full dump"
fi
if ds_provenance_field_is "$DLDIR/dblp.xml.gz" kind full; then pass "r2 dblp: the dump provenance now says kind=full"; else fail "r2 dblp: the dump provenance does not say kind=full"; fi

# ------------------------------------------------------------------ 9. DOI-driven subsets (Phase 4)
# Every property below is a function that returns 0 when the property holds. Each is checked
# against the real scripts (must hold) and, where marked "planted", against a copy of the scripts
# with one deliberate defect (must NOT hold, so the check is shown to catch that defect).
# Network: curl is a stub that serves local fixtures by URL, sleep is a stub that only records its
# argument, and wget, aws, and peer-to-peer tools stay failing shims.
expect_prop() {
  # expect_prop holds|violated <description> <property function> [args...]
  local want="$1" desc="$2"
  shift 2
  PROP_MSG=""
  # A planted defect only counts if the mutant really differs from the real scripts (the sed or
  # append applied); otherwise a mutant that fails for another reason would look like a detection.
  if [ "$want" = violated ] && diff -rq "$SCRIPTS_DIR" "$2" > /dev/null 2>&1; then
    fail "planted defect was not applied (mutant identical to datasets/scripts): $desc"
    return
  fi
  if "$@"; then
    if [ "$want" = holds ]; then pass "$desc"; else fail "planted defect NOT detected: $desc ${PROP_MSG}"; fi
  else
    if [ "$want" = holds ]; then fail "$desc: ${PROP_MSG}"; else pass "planted defect detected: $desc (check reported: ${PROP_MSG})"; fi
  fi
}
mutant() {
  # mutant <name>: a fresh copy of datasets/scripts (shell and Python) for one planted defect.
  local d="$TMP/mutants/$1/datasets/scripts"
  rm -rf -- "$TMP/mutants/$1"
  mkdir -p "$d"
  cp "$SCRIPTS_DIR"/*.sh "$SCRIPTS_DIR"/*.py "$d"/
  printf '%s' "$d"
}

ASB="$TMP/api-stubbin"
mkdir -p "$ASB" "$TMP/api-state"
for tool in wget aws "${P2P_TOOLS[@]}"; do cp "$TMP/bin/$tool" "$ASB/$tool"; done
cat > "$ASB/curl" <<'STUB'
#!/usr/bin/env bash
# API stub: STUB_API_MAP lines "<url without query><TAB><status:file,status:file,...>"; the n-th
# request for a URL gets the n-th step (the last step repeats). Unknown URLs get 404.
printf 'curl %s\n' "$*" >> "$STUB_LOG"
hdr=""; url=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dump-header | -D) hdr="$2"; shift 2 ;;
    --user-agent | -A | --header | -H | --connect-timeout | --max-time | --max-redirs | --proto | --proto-redir | --output | -o | --range | --retry | --max-filesize | --continue-at) shift 2 ;;
    --*) shift ;;
    *) url="$1"; shift ;;
  esac
done
base="${url%%\?*}"
printf '%s\n' "$url" >> "$STUB_LOG.urls"
spec="$(awk -F'\t' -v u="$base" '$1 == u { print $2; exit }' "$STUB_API_MAP")"
[ -n "$spec" ] || spec="404:"
cf="$STUB_STATE/$(printf '%s' "$base" | md5sum | cut -c1-32)"
n=0; [ -f "$cf" ] && n="$(cat "$cf")"; printf '%s\n' "$((n + 1))" > "$cf"
IFS=',' read -r -a steps <<< "$spec"
i="$n"; [ "$i" -lt "${#steps[@]}" ] || i=$((${#steps[@]} - 1))
st="${steps[$i]%%:*}"; body="${steps[$i]#*:}"
[ -z "$hdr" ] || printf 'HTTP/1.1 %s Stub\r\nContent-Type: application/json\r\n\r\n' "$st" > "$hdr"
[ -z "$body" ] || cat "$body"
exit 0
STUB
cat > "$ASB/sleep" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$1" >> "$STUB_SLEEP_LOG"
STUB
chmod +x "$ASB"/*

# Fixtures: a synthetic DBLP dump (records glued on one line, as in the real dump), API bodies, and
# slice directories. All identifiers are synthetic (10.5555/syn.*, 0000-0000-0000-xxxx).
FX="$TMP/subset-fixtures"
mkdir -p "$FX"
{
  printf '<?xml version="1.0" encoding="ISO-8859-1"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n<dblp>\n'
  printf '<article mdate="2020-01-01" key="synthetic/a1"><author>A One</author><title>T1.</title><year>2020</year><ee>https://doi.org/10.5555/syn.0001</ee></article>'
  printf '<www mdate="2020-01-01" key="synthetic/p1"><author>A One</author><author>B Two</author><title>Home Page</title><url>https://doi.org/10.5555/syn.www</url></www>'
  printf '<article mdate="2020-01-01" key="synthetic/a2"><author>A One</author><author orcid="0000-0000-0000-1012">B Two</author><title>T2.</title><year>2021</year><ee>https://example.invalid/x</ee><ee type="oa">https://dx.doi.org/10.5555/SYN.0002</ee></article>\n'
  printf '<inproceedings mdate="2020-01-01" key="synthetic/a3"><author>C</author><author>D</author><title>T3.</title><year>2021</year><ee>https://doi.org/10.5555/syn.0002</ee></inproceedings>\n'
  printf '<inproceedings mdate="2020-01-01" key="synthetic/a4"><author>C</author><author>D</author><title>T4.</title><year>2022</year><ee>https://doi.org/10.5555/syn.0004&amp;x</ee></inproceedings>\n'
  printf '<article mdate="2020-01-01" key="synthetic/a5"><author>C</author><author>D</author><author>E</author><title>T5.</title><year>2022</year><ee>https://doi.org/10.5555/syn.&auml;</ee></article>\n'
  printf '<article mdate="2020-01-01" key="synthetic/a6"><author>C</author><author>E</author><title>T6.</title><year>2023</year><ee>https://doi.org/10.5555/syn.0006</ee></article>\n'
  printf '</dblp>\n'
} | gzip -n -c > "$FX/dblp.xml.gz"
cr_body() { printf '{"status":"ok","message":{"DOI":"%s","author":[{"family":"Synthetic","ORCID":"https://orcid.org/%s"}]}}' "$1" "$2" > "$3"; }
cr_body 10.5555/syn.ok1 0000-0000-0000-2023 "$FX/cr-ok1.json"
cr_body 10.5555/syn.flaky 0000-0000-0000-2024 "$FX/cr-flaky.json"
printf '{"id":"https://openalex.org/W0000000001","doi":"https://doi.org/10.5555/syn.ok1","authorships":[{"author":{"orcid":"https://orcid.org/0000-0000-0000-5056"}}]}' > "$FX/oa-ok1.json"
head -c $((4 * 1024 * 1024 + 10)) /dev/zero | tr '\0' ' ' > "$FX/too-large.json"
{
  printf 'https://api.crossref.org/works/10.5555/syn.ok1\t200:%s\n' "$FX/cr-ok1.json"
  printf 'https://api.crossref.org/works/10.5555/syn.miss\t404:\n'
  printf 'https://api.crossref.org/works/10.5555/syn.flaky\t503:,503:,200:%s\n' "$FX/cr-flaky.json"
  printf 'https://api.crossref.org/works/10.5555/syn.down\t500:\n'
  printf 'https://api.crossref.org/works/10.5555/syn.big\t200:%s\n' "$FX/too-large.json"
  printf 'https://api.openalex.org/works/doi:10.5555/syn.ok1\t200:%s\n' "$FX/oa-ok1.json"
  printf 'https://pub.orcid.org/v3.0/0000-0000-0000-5056/record\t200:%s\n' "$SAMPLES_DIR/orcid/synthetic-summaries/0000-0000-0000-5056.xml"
  printf 'https://pub.orcid.org/v3.0/0000-0000-0000-2023/record\t200:%s\n' "$SAMPLES_DIR/orcid/synthetic-summaries/0000-0000-0000-2023.xml"
  printf 'https://pub.orcid.org/v3.0/0000-0000-0000-1012/record\t404:\n'
} > "$FX/api-map"
mk_slice() {
  # mk_slice <dir> <doi>...: a slice directory as written by extract-dblp-doi-slice.sh.
  local d="$1" x
  shift
  rm -rf -- "$d"
  mkdir -p "$d/slice"
  { printf 'doi\tdblp_key\trecord_type\tyear\tn_authors\n'; for x in "$@"; do printf '%s\tsynthetic/k\tarticle\t2020\t2\n' "$x"; done; } > "$d/slice/dois.tsv"
  printf 'doi\tdblp_key\torcid\n10.5555/syn.ok1\tsynthetic/k\t0000-0000-0000-1012\n' > "$d/slice/dblp-orcids.tsv"
}
api_run() {
  # api_run <scripts dir> <script> [args...]: runs with the API stubs; the request log is reset.
  local sd="$1" sc="$2" rc=0
  shift 2
  : > "$TMP/api-calls"; : > "$TMP/api-calls.urls"; : > "$TMP/api-sleeps"; : > "$TMP/network-calls"
  PATH="$ASB:$PATH" STUB_LOG="$TMP/api-calls" STUB_API_MAP="$FX/api-map" STUB_STATE="$TMP/api-state" \
    STUB_SLEEP_LOG="$TMP/api-sleeps" SCHOLARCHAIN_DATASETS_DIR="$TMP/api-downloads" \
    bash "$sd/$sc" "$@" > "$TMP/api.out" 2>&1 || rc=$?
  API_RC="$rc"
}
reset_api_state() { rm -rf -- "$TMP/api-state"; mkdir -p "$TMP/api-state"; }
url_calls() { grep -cF -- "$1" "$TMP/api-calls.urls" || true; }

# --- properties
mkdir -p "$TMP/nosleep"
printf '#!/usr/bin/env bash\nexit 0\n' > "$TMP/nosleep/sleep"
chmod +x "$TMP/nosleep/sleep"
prop_default_plan_offline() {
  # <scripts dir> <script> [args...]: with no mode flag no network tool is called (sleep is a no-op
  # so that a defective script that retries does not slow the validator down).
  local sd="$1" sc="$2" rc=0
  shift 2
  : > "$TMP/network-calls"
  PATH="$TMP/bin:$TMP/nosleep:$PATH" SCHOLARCHAIN_DATASETS_DIR="$TMP/downloads" bash "$sd/$sc" "$@" > "$TMP/run.out" 2>&1 || rc=$?
  if [ -s "$TMP/network-calls" ]; then PROP_MSG="network tool called: $(head -n1 "$TMP/network-calls")"; return 1; fi
  [ "$rc" = 0 ] || { PROP_MSG="exit $rc"; return 1; }
}
prop_refused_offline() {
  # <scripts dir> <script> <args...>: the arguments are refused, with no network tool call.
  local sd="$1" sc="$2" rc=0
  shift 2
  : > "$TMP/network-calls"
  PATH="$TMP/bin:$PATH" SCHOLARCHAIN_DATASETS_DIR="$TMP/downloads" bash "$sd/$sc" "$@" > "$TMP/run.out" 2>&1 || rc=$?
  if [ -s "$TMP/network-calls" ]; then PROP_MSG="network tool called"; return 1; fi
  [ "$rc" != 0 ] || { PROP_MSG="accepted: $*"; return 1; }
}
prop_retry_bounded() {
  # <scripts dir>: a DOI that always answers 500 is requested exactly --max-attempts (3) times,
  # a 503,503,200 DOI succeeds on the third attempt, 404 is a miss without retry.
  reset_api_state; mk_slice "$TMP/sl-retry" 10.5555/syn.ok1 10.5555/syn.miss 10.5555/syn.flaky 10.5555/syn.down
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-retry" --min-interval-ms 250 --max-attempts 3
  local down flaky miss
  down="$(url_calls /syn.down)"; flaky="$(url_calls /syn.flaky)"; miss="$(url_calls /syn.miss)"
  grep -q 'ok=2 miss=1 error=1' "$TMP/api.out" && [ "$down" = 3 ] && [ "$flaky" = 3 ] && [ "$miss" = 1 ] \
    || { PROP_MSG="calls down=$down flaky=$flaky miss=$miss; $(grep RESULT "$TMP/api.out" || tail -n1 "$TMP/api.out")"; return 1; }
}
prop_rate_limited() {
  # <scripts dir>: every request after the first waits --min-interval-ms (0.250 s), and the
  # backoff after each retryable failure is 2 s then 4 s.
  prop_retry_bounded "$1" || return 1
  local calls interval b2 b4
  calls="$(wc -l < "$TMP/api-calls.urls" | tr -d ' ')"
  interval="$(grep -cx '0.250' "$TMP/api-sleeps" || true)"
  b2="$(grep -cx '2.000' "$TMP/api-sleeps" || true)"; b4="$(grep -cx '4.000' "$TMP/api-sleeps" || true)"
  [ "$interval" = "$((calls - 1))" ] && [ "$b2" = 2 ] && [ "$b4" = 2 ] \
    || { PROP_MSG="calls=$calls interval-sleeps=$interval backoff-2s=$b2 backoff-4s=$b4"; return 1; }
}
prop_idempotent_resumable() {
  # <scripts dir>: --max-dois 2 requests exactly 2 DOIs; the next run resumes with the other two
  # only; a run after ok/miss for every DOI makes no request and leaves works.jsonl unchanged.
  reset_api_state; mk_slice "$TMP/sl-idem" 10.5555/syn.ok1 10.5555/syn.miss 10.5555/syn.flaky 10.5555/syn.ok1x
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-idem" --min-interval-ms 250 --max-dois 2
  [ "$(sort -u "$TMP/api-calls.urls" | wc -l | tr -d ' ')" = 2 ] && grep -q 'stop_reason=max-items' "$TMP/api.out" \
    || { PROP_MSG="first run: $(grep RESULT "$TMP/api.out" || tail -n1 "$TMP/api.out")"; return 1; }
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-idem" --min-interval-ms 250 --max-dois 2
  if grep -qE '/syn\.(ok1|miss)$' "$TMP/api-calls.urls"; then PROP_MSG="resume re-requested a finished DOI"; return 1; fi
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-idem" --min-interval-ms 250 --max-dois 2
  local before after
  before="$(ds_sha256 "$TMP/sl-idem/crossref/works.jsonl")"
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-idem" --min-interval-ms 250 --max-dois 2
  after="$(ds_sha256 "$TMP/sl-idem/crossref/works.jsonl")"
  [ ! -s "$TMP/api-calls.urls" ] && [ "$before" = "$after" ] && grep -q 'skipped_already_done=4' "$TMP/api.out" \
    || { PROP_MSG="final re-run: $(wc -l < "$TMP/api-calls.urls" | tr -d ' ') requests; $(grep RESULT "$TMP/api.out" || tail -n1 "$TMP/api.out")"; return 1; }
}
prop_no_contact_by_default() {
  # <scripts dir>: with SCHOLARCHAIN_API_CONTACT unset, no request carries a mailto parameter.
  reset_api_state; mk_slice "$TMP/sl-c0" 10.5555/syn.ok1
  ( unset SCHOLARCHAIN_API_CONTACT; api_run "$1" fetch-openalex-subset.sh --fetch --slice "$TMP/sl-c0" --min-interval-ms 250 )
  [ -s "$TMP/api-calls.urls" ] || { PROP_MSG="no request was made"; return 1; }
  if grep -q '[?&]mailto=' "$TMP/api-calls.urls"; then PROP_MSG="mailto sent while SCHOLARCHAIN_API_CONTACT is unset"; return 1; fi
}
TEST_CONTACT="validator-check""@""example.invalid"
prop_contact_never_on_disk() {
  # <scripts dir>: with SCHOLARCHAIN_API_CONTACT set, the request carries it, but no output file
  # and no log line contains it.
  reset_api_state; mk_slice "$TMP/sl-c1" 10.5555/syn.ok1 10.5555/syn.miss
  SCHOLARCHAIN_API_CONTACT="$TEST_CONTACT" api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-c1" --min-interval-ms 250
  grep -qF "mailto=$TEST_CONTACT" "$TMP/api-calls.urls" || { PROP_MSG="the contact was not sent when set"; return 1; }
  if grep -rlF "$TEST_CONTACT" "$TMP/sl-c1" "$TMP/api.out" > "$TMP/leak" 2>/dev/null; then
    PROP_MSG="contact written to: $(tr '\n' ' ' < "$TMP/leak")"; return 1
  fi
}
EMAIL_RE='[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}'
SECRET_RE='authorization:|bearer [a-z0-9]|api[_-]?key=|apikey|access_token=|client_secret|x-api-key'
prop_no_hardcoded_contact_or_secret() {
  # <scripts dir>: no email-like literal in any script (the validator builds its test address at
  # run time), no default value for SCHOLARCHAIN_API_CONTACT, and no credential header or key.
  local hits=""
  hits="$(grep -nE -e "$EMAIL_RE" "$1"/*.sh "$1"/*.py 2>/dev/null | head -n 3 || true)"
  [ -z "$hits" ] || { PROP_MSG="email-like literal: $hits"; return 1; }
  hits="$(grep -nE 'SCHOLARCHAIN_API_CONTACT:?[-=][^}]|(^|[^{A-Za-z_"])SCHOLARCHAIN_API_CONTACT=' "$1"/*.sh "$1"/*.py 2>/dev/null \
    | grep -v '/validate-manifest\.sh:' | head -n 3 || true)"
  [ -z "$hits" ] || { PROP_MSG="SCHOLARCHAIN_API_CONTACT given a value: $hits"; return 1; }
  hits="$(grep -niE -e "$SECRET_RE" "$1"/*.sh "$1"/*.py 2>/dev/null | grep -v '/validate-manifest\.sh:' | head -n 3 || true)"
  [ -z "$hits" ] || { PROP_MSG="credential-like text: $hits"; return 1; }
}
prop_python_offline() {
  # <scripts dir>: the Python helpers import no network module (all requests go through curl).
  local hits
  hits="$(grep -nE '^[[:space:]]*(import|from)[[:space:]]+(socket|ssl|http\.client|urllib\.request|requests|urllib3|ftplib)\b|from urllib import request' \
    "$1"/subset_tools.py "$1"/sample_tools.py || true)"
  [ -z "$hits" ] || { PROP_MSG="network import: $hits"; return 1; }
}
prop_slice_rule() {
  # <scripts dir>: on the synthetic dump, n=3 gives exactly syn.0002, syn.0004&x, syn.0006 (lower
  # case, first DOI per record, duplicate and entity DOIs skipped, records below 2 authors skipped,
  # www records ignored, records glued on one line split correctly), and a re-run is a verified skip.
  local d out rc=0
  out="$TMP/slice-out-$RANDOM"
  : > "$TMP/network-calls"
  PATH="$TMP/bin:$PATH" bash "$1/extract-dblp-doi-slice.sh" --run --input "$FX/dblp.xml.gz" --n 3 --out "$out" > "$TMP/slice.out" 2>&1 || rc=$?
  [ "$rc" = 0 ] && [ ! -s "$TMP/network-calls" ] || { PROP_MSG="exit $rc: $(tail -n1 "$TMP/slice.out")"; return 1; }
  d="$(find "$out" -name dois.tsv | head -n1)"
  [ "$(tail -n +2 "$d" | cut -f1 | tr '\n' ' ')" = "10.5555/syn.0002 10.5555/syn.0004&x 10.5555/syn.0006 " ] \
    || { PROP_MSG="DOIs: $(tail -n +2 "$d" | cut -f1 | tr '\n' ' ')"; return 1; }
  grep -q 'duplicate_doi_skipped=1' "$TMP/slice.out" && grep -q 'doi_entity_skipped=1' "$TMP/slice.out" \
    && grep -q 'records_below_min_authors=1' "$TMP/slice.out" && grep -qx $'10.5555/syn.0002\tsynthetic/a2\t0000-0000-0000-1012' "$(dirname "$d")/dblp-orcids.tsv" \
    || { PROP_MSG="counters or ORCID links: $(head -n1 "$TMP/slice.out")"; return 1; }
  local before; before="$(ds_sha256 "$d")"
  PATH="$TMP/bin:$PATH" bash "$1/extract-dblp-doi-slice.sh" --run --input "$FX/dblp.xml.gz" --n 3 --out "$out" > "$TMP/slice.out" 2>&1 || rc=$?
  [ "$rc" = 0 ] && grep -q 'already present and verified' "$TMP/slice.out" && [ "$(ds_sha256 "$d")" = "$before" ] \
    || { PROP_MSG="re-run was not a verified skip: $(tail -n1 "$TMP/slice.out")"; return 1; }
}
ORCID_LEAK_RE='example\.org|biography|Fictitious biography|Placeholder City|Department of Placeholders|Fictitious Researcher|synthetic fixtures|E\. Testcase|"XX"'
prop_orcid_derived_and_minimized() {
  # <scripts dir>: iDs come from the DBLP slice, OpenAlex, and Crossref outputs (checksum-invalid
  # 0000-0000-0000-2024 dropped); responses are reduced to the allowlist and no raw XML remains.
  reset_api_state; mk_slice "$TMP/sl-orcid" 10.5555/syn.ok1 10.5555/syn.flaky
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-orcid" --min-interval-ms 250
  api_run "$1" fetch-openalex-subset.sh --fetch --slice "$TMP/sl-orcid" --min-interval-ms 250
  api_run "$1" fetch-orcid-subset.sh --fetch --slice "$TMP/sl-orcid" --min-interval-ms 250 --max-orcids 3
  local o="$TMP/sl-orcid/orcid"
  [ "$API_RC" = 0 ] || { PROP_MSG="orcid run exit $API_RC: $(tail -n1 "$TMP/api.out")"; return 1; }
  [ "$(tail -n +2 "$o/orcids.tsv" | cut -f1 | tr '\n' ' ')" = "0000-0000-0000-1012 0000-0000-0000-2023 0000-0000-0000-5056 " ] \
    && grep -q 'orcid_invalid_checksum=1' "$TMP/api.out" \
    || { PROP_MSG="derived iDs: $(tail -n +2 "$o/orcids.tsv" | cut -f1 | tr '\n' ' ')"; return 1; }
  grep -q 'ok=2 miss=1' "$TMP/api.out" || { PROP_MSG="$(grep RESULT "$TMP/api.out" || tail -n1 "$TMP/api.out")"; return 1; }
  if grep -rlE -e "$ORCID_LEAK_RE" "$o" > "$TMP/leak" 2>/dev/null; then PROP_MSG="non-allowlisted ORCID data in: $(tr '\n' ' ' < "$TMP/leak")"; return 1; fi
  if [ -e "$o/tmp" ] || find "$o" -name '*.raw' | grep -q .; then PROP_MSG="raw ORCID responses left on disk"; return 1; fi
  if grep -q 'mailto' "$TMP/api-calls.urls"; then PROP_MSG="a contact parameter was sent to ORCID"; return 1; fi
}
prop_too_large_not_retried() {
  # <scripts dir>: a response above 4 MiB is discarded and not retried.
  reset_api_state; mk_slice "$TMP/sl-big" 10.5555/syn.big
  api_run "$1" fetch-crossref-subset.sh --fetch --slice "$TMP/sl-big" --min-interval-ms 250
  [ "$(url_calls /syn.big)" = 1 ] && grep -q $'\terror-too-large\t' "$TMP/sl-big/crossref/status.tsv" \
    && [ ! -s "$TMP/sl-big/crossref/works.jsonl" ] || { PROP_MSG="calls=$(url_calls /syn.big) $(cat "$TMP/sl-big/crossref/status.tsv" 2>/dev/null)"; return 1; }
}

mk_slice "$FX/slice-plan" 10.5555/syn.ok1
# Real scripts: every property holds.
expect_prop holds "subset: extract-dblp-doi-slice.sh with no mode flag makes no network call" \
  prop_default_plan_offline "$SCRIPTS_DIR" extract-dblp-doi-slice.sh --input "$FX/dblp.xml.gz" --n 3
for sc in fetch-openalex-subset.sh fetch-crossref-subset.sh fetch-orcid-subset.sh; do
  expect_prop holds "subset: $sc --slice with no mode flag makes no network call" prop_default_plan_offline "$SCRIPTS_DIR" "$sc" --slice "$FX/slice-plan"
done
for sc in extract-dblp-doi-slice.sh fetch-openalex-subset.sh fetch-crossref-subset.sh fetch-orcid-subset.sh; do
  expect_prop holds "subset: $sc refuses --full" prop_refused_offline "$SCRIPTS_DIR" "$sc" --full --confirm-full
done
expect_prop holds "subset: extract --n above the ceiling 10000 is refused" prop_refused_offline "$SCRIPTS_DIR" extract-dblp-doi-slice.sh --n 10001
expect_prop holds "subset: extract --n 0 is refused" prop_refused_offline "$SCRIPTS_DIR" extract-dblp-doi-slice.sh --n 0
expect_prop holds "subset: extract --max-scan-records above the ceiling is refused" prop_refused_offline "$SCRIPTS_DIR" extract-dblp-doi-slice.sh --max-scan-records 20000001
if [ "${#DS_PY[@]}" -gt 0 ]; then
  PYRC=0
  "${DS_PY[@]}" -I "$SCRIPTS_DIR/subset_tools.py" dblp-doi-slice --in "$FX/dblp.xml.gz" --out-root "$TMP/py-ceiling" \
    --n 10001 --min-authors 2 --max-scan-records 10 > "$TMP/py.out" 2>&1 || PYRC=$?
  if [ "$PYRC" != 0 ] && grep -q 'between 1 and 10000' "$TMP/py.out" && [ ! -e "$TMP/py-ceiling" ]; then
    pass "subset: subset_tools.py enforces the 10000-DOI ceiling itself"
  else
    fail "subset: subset_tools.py accepted --n 10001 (exit $PYRC)"
  fi
fi
expect_prop holds "subset: fetch-crossref-subset --max-dois above the ceiling 2000 is refused" prop_refused_offline "$SCRIPTS_DIR" fetch-crossref-subset.sh --max-dois 2001
expect_prop holds "subset: fetch-openalex-subset --max-dois above the ceiling 2000 is refused" prop_refused_offline "$SCRIPTS_DIR" fetch-openalex-subset.sh --max-dois 2001
expect_prop holds "subset: fetch-orcid-subset --max-orcids above the ceiling 500 is refused" prop_refused_offline "$SCRIPTS_DIR" fetch-orcid-subset.sh --max-orcids 501
expect_prop holds "subset: --min-interval-ms below the 250 ms floor is refused" prop_refused_offline "$SCRIPTS_DIR" fetch-crossref-subset.sh --min-interval-ms 1
expect_prop holds "subset: --max-attempts above the ceiling 5 is refused" prop_refused_offline "$SCRIPTS_DIR" fetch-openalex-subset.sh --max-attempts 6
expect_prop holds "subset: the slice rule on a synthetic dump (dedupe, entities, min authors, glued records, ORCID links, verified re-run)" prop_slice_rule "$SCRIPTS_DIR"
prop_make_samples_glued_records() {
  # <scripts dir>: make-samples.sh --dataset dblp splits records that share a line (as in the real
  # dump). The line-based extractor used before Phase 4 wrote 34 records for --n 3 on the real dump.
  local rc=0 out="$TMP/glued-$RANDOM.xml" n
  PATH="$TMP/bin:$PATH" bash "$1/make-samples.sh" --dataset dblp --in "$FX/dblp.xml.gz" --n 3 --out "$out" > "$TMP/ms.out" 2>&1 || rc=$?
  [ "$rc" = 0 ] || { PROP_MSG="exit $rc: $(tail -n1 "$TMP/ms.out")"; return 1; }
  n="$(grep -oE '<(article|inproceedings|www) ' "$out" | wc -l | tr -d ' ')"
  [ "$n" = 3 ] && grep -q 'key="synthetic/a2"' "$out" && ! grep -q 'key="synthetic/a3"' "$out" \
    || { PROP_MSG="expected records a1, p1, a2 only; found $n record start tags"; return 1; }
}
expect_prop holds "make-samples.sh --dataset dblp splits records glued on one line (regression, Phase 4)" prop_make_samples_glued_records "$SCRIPTS_DIR"
expect_prop holds "subset: retries are bounded (500 x3, 503,503,200 ok on attempt 3, 404 a miss without retry)" prop_retry_bounded "$SCRIPTS_DIR"
expect_prop holds "subset: requests are rate limited and backoff doubles (2 s, 4 s)" prop_rate_limited "$SCRIPTS_DIR"
expect_prop holds "subset: --max-dois bounds a run, a re-run resumes, and a finished slice makes no request (idempotent)" prop_idempotent_resumable "$SCRIPTS_DIR"
expect_prop holds "subset: no contact parameter is sent by default" prop_no_contact_by_default "$SCRIPTS_DIR"
expect_prop holds "subset: a contact from SCHOLARCHAIN_API_CONTACT is sent but never written to disk or logs" prop_contact_never_on_disk "$SCRIPTS_DIR"
expect_prop holds "subset: no hardcoded contact address, contact default, or credential in datasets/scripts" prop_no_hardcoded_contact_or_secret "$SCRIPTS_DIR"
expect_prop holds "subset: the Python helpers import no network module" prop_python_offline "$SCRIPTS_DIR"
expect_prop holds "subset: ORCID iDs are derived from the DOI subset and minimized to the allowlist, raw deleted" prop_orcid_derived_and_minimized "$SCRIPTS_DIR"
expect_prop holds "subset: a response above 4 MiB is discarded and not retried" prop_too_large_not_retried "$SCRIPTS_DIR"

# Planted defects: each mutant breaks one property, and the check must report it.
M="$(mutant default-network)"
sed -i 's#^\. "\$DS_LIB_DIR/subset_lib.sh"$#&\nDS_MODE=sample#' "$M/fetch-crossref-subset.sh"
expect_prop violated "default mode switched to network (fetch-crossref-subset.sh)" prop_default_plan_offline "$M" fetch-crossref-subset.sh --slice "$FX/slice-plan"
M="$(mutant dois-ceiling)"
sed -i 's/^MAX_DOIS_CEILING=2000$/MAX_DOIS_CEILING=999999/' "$M/fetch-crossref-subset.sh"
expect_prop violated "--max-dois ceiling raised to 999999" prop_refused_offline "$M" fetch-crossref-subset.sh --max-dois 2001
M="$(mutant slice-ceiling)"
sed -i 's/^N_CEILING=10000$/N_CEILING=99999999/' "$M/extract-dblp-doi-slice.sh"
expect_prop violated "extract --n ceiling raised" prop_refused_offline "$M" extract-dblp-doi-slice.sh --n 10001
M="$(mutant interval-floor)"
sed -i 's/^DS_SUBSET_INTERVAL_MS_FLOOR=250$/DS_SUBSET_INTERVAL_MS_FLOOR=0/' "$M/subset_lib.sh"
expect_prop violated "rate-limit floor lowered to 0 ms" prop_refused_offline "$M" fetch-crossref-subset.sh --min-interval-ms 1
M="$(mutant retry-unbounded)"
sed -i 's/-lt "\$max_attempts"/-le "$max_attempts"/g' "$M/subset_lib.sh"
expect_prop violated "one extra attempt per item (off-by-one retry bound)" prop_retry_bounded "$M"
M="$(mutant no-rate-limit)"
sed -i 's/ds_subset_sleep_ms "\$interval"/:/' "$M/subset_lib.sh"
expect_prop violated "rate-limit sleep removed" prop_rate_limited "$M"
M="$(mutant not-idempotent)"
sed -i '/ok | miss) DS_SUBSET_SKIPPED=/d' "$M/subset_lib.sh"
expect_prop violated "finished items no longer skipped on re-run" prop_idempotent_resumable "$M"
M="$(mutant contact-default)"
sed -i 's/contact="\$(ds_api_contact)"/contact="planted-default-contact"/' "$M/subset_lib.sh"
expect_prop violated "a contact sent although SCHOLARCHAIN_API_CONTACT is unset" prop_no_contact_by_default "$M"
M="$(mutant contact-on-disk)"
sed -i 's#"\$attempt" "\$(ds_now_utc)"#"$attempt $req_url" "$(ds_now_utc)"#' "$M/subset_lib.sh"
expect_prop violated "request URL with the contact written to status.tsv" prop_contact_never_on_disk "$M"
M="$(mutant email-literal)"
printf '# polite pool contact: %s\n' "someone""@""example.org" >> "$M/fetch-openalex-subset.sh"
expect_prop violated "hardcoded contact address in a script" prop_no_hardcoded_contact_or_secret "$M"
M="$(mutant contact-env-default)"
printf 'X="${SCHOLARCHAIN_API_CONTACT:-%s}"\n' "planted" >> "$M/subset_lib.sh"
expect_prop violated "default value for SCHOLARCHAIN_API_CONTACT" prop_no_hardcoded_contact_or_secret "$M"
M="$(mutant secret)"
printf '# --header "Authori''zation: Bear''er planted"\n' >> "$M/fetch-crossref-subset.sh"
expect_prop violated "credential header in a script" prop_no_hardcoded_contact_or_secret "$M"
M="$(mutant python-network)"
printf 'import urllib.request\n' >> "$M/subset_tools.py"
expect_prop violated "network import in subset_tools.py" prop_python_offline "$M"
M="$(mutant slice-no-dedupe)"
sed -i 's/^        if doi in seen:$/        if False:/' "$M/subset_tools.py"
expect_prop violated "duplicate DOIs no longer skipped in the slice" prop_slice_rule "$M"
M="$(mutant line-based-dblp-extract)"
sed -i 's/^            for tag, attrs, rec in iter_dblp_records(args.input, counters):$/            for tag, attrs, rec in (("article", b"", ln.rstrip(b"\\n")) for ln in iter_lines_tolerant(args.input)):/' "$M/sample_tools.py"
expect_prop violated "make-samples DBLP extraction reverted to one record per line" prop_make_samples_glued_records "$M"
M="$(mutant orcid-raw)"
sed -i 's/^    record = sample_tools.minimize_orcid_root(root)$/    record = {"orcid": args.orcid, "raw": raw.decode("utf-8")}/' "$M/subset_tools.py"
expect_prop violated "raw ORCID response stored instead of the allowlist" prop_orcid_derived_and_minimized "$M"
M="$(mutant too-large-retried)"
sed -i 's/if \[ "\$rc" = 2 \]; then state=error-too-large; break; fi/if [ "$rc" = 2 ]; then state=error-retryable; fi/' "$M/subset_lib.sh"
expect_prop violated "oversized responses retried" prop_too_large_not_retried "$M"

# ------------------------------------------------------------------ 10. DBLP XML record slices (Phase 4, chunk A)
# make-samples.sh --dataset dblp --key-prefix: several prefixes, record caps by resolved output
# location, and well-formed output. Each property takes a scripts directory; for a mutant the data
# folder is the mutant tree's own datasets/downloads/ (sample_tools.py derives it from its location).
# Fixture: 1300 synthetic records in 6-record cycles, some glued on one line:
#   i%6=0 article journals/syn/r<i> (doi.org ee)   1 inproceedings conf/syn/r<i>   2 book books/syn/r<i>
#   (title text 'key="journals/fake"')   3 article journalsx/syn/r<i>   4 www homepages/syn/r<i>
#   5 proceedings conf/syn/r<i> (editor only, dx.doi.org ee). Records of cycle k carry k%6 authors,
#   each with the DTD entity &auml;; the first author has an orcid attribute (synthetic iD).
FX10="$TMP/xml-slice-fixtures"
mkdir -p "$FX10/in"
awk 'BEGIN {
  printf "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<!DOCTYPE dblp SYSTEM \"dblp.dtd\">\n<dblp>\n"
  for (i = 0; i < 1300; i++) {
    c = i % 6; na = int(i / 6) % 6; a = ""
    for (j = 0; j < na; j++) a = a (j == 0 ? "<author orcid=\"0000-0000-0000-1012\">" : "<author>") "S" j " M&auml;ller</author>"
    if (c == 0) printf "<article mdate=\"2020-01-01\" key=\"journals/syn/r%d\">%s<title>T%d.</title><year>2020</year><ee>https://doi.org/10.5555/syn.j%d</ee></article>", i, a, i, i
    else if (c == 1) printf "<inproceedings mdate=\"2020-01-01\" key=\"conf/syn/r%d\">%s<title>T%d.</title><year>2021</year></inproceedings>\n", i, a, i
    else if (c == 2) printf "<book mdate=\"2020-01-01\" key=\"books/syn/r%d\">%s<title>key=\"journals/fake\"</title></book>\n", i, a
    else if (c == 3) printf "<article mdate=\"2020-01-01\" key=\"journalsx/syn/r%d\">%s<title>T%d.</title></article>", i, a, i
    else if (c == 4) printf "<www mdate=\"2020-01-01\" key=\"homepages/syn/r%d\">%s<title>Home Page</title></www>\n", i, a
    else printf "<proceedings mdate=\"2020-01-01\" key=\"conf/syn/r%d\"><editor>E</editor><title>P%d.</title><ee type=\"oa\">https://dx.doi.org/10.5555/syn.p%d</ee></proceedings>\n", i, i, i
  }
  printf "</dblp>\n"
}' | gzip -n -c > "$FX10/in/dblp.xml.gz"
printf '<!-- synthetic stub of dblp.dtd for offline tests -->\n<!ENTITY auml "&#228;">\n' > "$FX10/in/dblp.dtd"
FX10_IN="$FX10/in/dblp.xml.gz"

# Junction or symlink targets: a directory outside every data folder, under git-ignored datasets/cache/.
if [ ! -d "$DS_REPO_ROOT/datasets/cache" ]; then
  mkdir -p "$DS_REPO_ROOT/datasets/cache"
  CLEAN_DIRS+=("$DS_REPO_ROOT/datasets/cache")
fi
JT10="$(mktemp -d "$DS_REPO_ROOT/datasets/cache/.validate-ms10.XXXXXX")"
CLEAN_DIRS+=("$JT10")
mk_dirlink() {
  # mk_dirlink <link> <existing directory>: a symlink, or on Windows a junction; 1 if impossible.
  if MSYS=winsymlinks:nativestrict ln -s "$2" "$1" 2>/dev/null && [ -L "$1" ]; then CLEAN_LINKS+=("$1"); return 0; fi
  if command -v cmd >/dev/null 2>&1 && command -v cygpath >/dev/null 2>&1; then
    if cmd //c "mklink /J $(cygpath -w "$1") $(cygpath -w "$2")" > /dev/null 2>&1 && [ -L "$1" ]; then
      CLEAN_LINKS+=("$1"); return 0
    fi
  fi
  return 1
}
short_of() {
  # short_of <existing directory>: its Windows 8.3 spelling (forward slashes) when it differs, else nothing.
  command -v cmd >/dev/null 2>&1 && command -v cygpath >/dev/null 2>&1 || return 0
  local w s
  w="$(cygpath -w "$1")"
  s="$(cmd //c "for %I in ($w) do @echo %~sI" 2>/dev/null | tr -d '\r' | head -n1)"
  if [ -n "$s" ] && [ "$(ds_lower "$s")" != "$(ds_lower "$w")" ]; then cygpath -m "$s"; fi
}
LINK_OK=0
if mk_dirlink "$TMP/link-probe" "$JT10"; then LINK_OK=1; else printf 'INFO section 10 symlink/junction cases skipped: this system cannot create one\n'; fi
WIN=0
command -v cygpath >/dev/null 2>&1 && WIN=1

tree_root() { (cd "$1/../.." && pwd); }
ms_data_dir() {
  # ms_data_dir <scripts dir>: a fresh directory inside the data folder served by <scripts dir>.
  local base
  if [ "$1" = "$SCRIPTS_DIR" ]; then base="$TMP/ms10"; else base="$(tree_root "$1")/datasets/downloads/ms10"; fi
  mkdir -p "$base"
  mktemp -d "$base/r.XXXXXX"
}
ms_run() {
  # ms_run <scripts dir> [make-samples.sh args...]: offline run; sets MS_RC (99 = network tool called).
  local sd="$1"
  shift
  MS_RC=0
  : > "$TMP/network-calls"
  PATH="$TMP/bin:$PATH" SCHOLARCHAIN_DATASETS_DIR="$TMP/downloads" bash "$sd/make-samples.sh" "$@" > "$TMP/ms.out" 2>&1 || MS_RC=$?
  [ ! -s "$TMP/network-calls" ] || MS_RC=99
}
xml_ok() {
  # xml_ok <file> <records> <prefix csv>: strict parse with the real checker (not the mutant's).
  "${DS_PY[@]}" -I "$SCRIPTS_DIR/sample_tools.py" dblp-check-xml --path "$1" --records "$2" --key-prefixes "$3" > "$TMP/chk.out" 2>&1
}
keys_of() { grep -oE '<(article|inproceedings|proceedings|book|www) [^>]*key="[^"]*"' "$1" | sed 's/.*key="//; s/"$//' | tr '\n' ' '; }
prov_has() { grep -qxF -- "$2" "$1.provenance"; }

prop_prefix_filter() {
  # <scripts dir>: '--key-prefix journals/,conf/' keeps exactly the journals/ and conf/ records in
  # document order (journalsx/, books/ with key-like title text, and homepages/ are not kept), the
  # repeatable form writes identical bytes, and the provenance counts records per prefix.
  local d want got
  d="$(ms_data_dir "$1")"
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 7 --key-prefix journals/,conf/ --out "$d/comma/s.xml"
  [ "$MS_RC" = 0 ] || { PROP_MSG="comma form exit $MS_RC: $(tail -n1 "$TMP/ms.out")"; return 1; }
  want="journals/syn/r0 conf/syn/r1 conf/syn/r5 journals/syn/r6 conf/syn/r7 conf/syn/r11 journals/syn/r12 "
  got="$(keys_of "$d/comma/s.xml")"
  [ "$got" = "$want" ] || { PROP_MSG="comma form kept: $got"; return 1; }
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 7 --key-prefix journals/ --key-prefix conf/ --out "$d/repeat/s.xml"
  [ "$MS_RC" = 0 ] && cmp -s "$d/comma/s.xml" "$d/repeat/s.xml" \
    || { PROP_MSG="repeatable form (exit $MS_RC) differs from the comma form: $(keys_of "$d/repeat/s.xml" 2>/dev/null)"; return 1; }
  prov_has "$d/comma/s.xml" 'key_prefixes=journals/,conf/' && prov_has "$d/comma/s.xml" 'kept_by_prefix.journals/=3' \
    && prov_has "$d/comma/s.xml" 'kept_by_prefix.conf/=4' && prov_has "$d/comma/s.xml" 'records_scanned=13' \
    || { PROP_MSG="provenance counters: $(grep -E '^(key_prefixes|kept_by_prefix|records_scanned)' "$d/comma/s.xml.provenance" | tr '\n' ' ')"; return 1; }
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 3 --key-prefix journals/ --out "$d/one/s.xml"
  got="$(keys_of "$d/one/s.xml")"
  [ "$MS_RC" = 0 ] && [ "$got" = "journals/syn/r0 journals/syn/r6 journals/syn/r12 " ] \
    || { PROP_MSG="single prefix journals/ kept: $got"; return 1; }
}
prop_prefix_refusals() {
  # <scripts dir>: malformed, empty, duplicate, and non-DBLP prefix options are refused offline,
  # with no output written.
  local d bad
  d="$(ms_data_dir "$1")"
  for bad in 'journals/,,conf/' ',journals/' 'journals/,' 'a b/' 'journals/"' "$(printf 'x%.0s' {1..65})"; do
    ms_run "$1" --dataset dblp --in "$FX10_IN" --n 3 --key-prefix "$bad" --out "$d/bad.xml"
    [ "$MS_RC" != 0 ] && [ "$MS_RC" != 99 ] && [ ! -e "$d/bad.xml" ] || { PROP_MSG="accepted --key-prefix '$bad'"; return 1; }
  done
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 3 --key-prefix conf/ --key-prefix journals/,conf/ --out "$d/bad.xml"
  [ "$MS_RC" != 0 ] && grep -q 'duplicate' "$TMP/ms.out" && [ ! -e "$d/bad.xml" ] || { PROP_MSG="accepted a duplicate prefix"; return 1; }
  ms_run "$1" --dataset crossref --in "$SAMPLES_DIR/crossref/synthetic-crossref-works.jsonl" --n 3 --key-prefix conf/ --out "$d/bad.jsonl"
  [ "$MS_RC" != 0 ] && [ ! -e "$d/bad.jsonl" ] || { PROP_MSG="accepted --key-prefix for crossref"; return 1; }
}
cap_refused_case() {
  # cap_refused_case <scripts dir> <description> <--out> <path that must not appear> [n]: make-samples.sh
  # must refuse in the shell guard (its own message) before creating anything.
  local n="${5:-501}"
  rm -rf -- "$4"
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n "$n" --key-prefix journals/,conf/ --out "$3"
  if [ -e "$4" ]; then rm -rf -- "$4"; PROP_MSG="$2: created $4"; return 1; fi
  [ "$MS_RC" != 0 ] && [ "$MS_RC" != 99 ] && grep -qE 'requires the output inside|refusing to write into datasets/samples' "$TMP/ms.out" \
    || { PROP_MSG="$2: exit $MS_RC, not refused by the shell guard: $(tail -n1 "$TMP/ms.out")"; return 1; }
}
prop_cap_shell() {
  # <scripts dir>: --n 501 is refused by the shell guard for every output outside the data folder.
  local R d s
  R="$(tree_root "$1")"
  d="$(ms_data_dir "$1")"
  cap_refused_case "$1" "datasets/cache (ignored, not the data folder)" "$R/datasets/cache/ms10-cache/s.xml" "$R/datasets/cache/ms10-cache" || return 1
  cap_refused_case "$1" "'..' out of the data folder" "$R/datasets/downloads/../ms10-dotdot/s.xml" "$R/datasets/ms10-dotdot" || return 1
  cap_refused_case "$1" "deep '..' from inside the data folder" "$R/datasets/downloads/a/b/../../../ms10-deep/s.xml" "$R/datasets/ms10-deep" || return 1
  cap_refused_case "$1" "a sibling with the same name prefix" "$R/datasets/downloads-ms10/s.xml" "$R/datasets/downloads-ms10" || return 1
  cap_refused_case "$1" "the repository root" "$R/ms10-root/s.xml" "$R/ms10-root" || return 1
  cap_refused_case "$1" "datasets/samples" "$R/datasets/samples/dblp/ms10-samples/s.xml" "$R/datasets/samples/dblp/ms10-samples" 3 || return 1
  if [ "$LINK_OK" = 1 ]; then
    mk_dirlink "$d/jn" "$JT10" || { PROP_MSG="could not create a link"; return 1; }
    cap_refused_case "$1" "a link inside the data folder to a directory outside it" "$d/jn/ms10-link/s.xml" "$JT10/ms10-link" || return 1
  fi
  if [ "$WIN" = 1 ]; then
    local tdir="/tmp/ms10-$$-$RANDOM"
    cap_refused_case "$1" "the /tmp mount spelling (outside the repository)" "$tdir/s.xml" "$tdir" || return 1
    s="$(short_of "$R")"
    if [ -n "$s" ]; then
      cap_refused_case "$1" "an 8.3 short-name spelling of datasets/cache" "$s/datasets/cache/ms10-short/s.xml" "$R/datasets/cache/ms10-short" || return 1
      cap_refused_case "$1" "an 8.3 short-name spelling of datasets/samples" "$s/datasets/samples/dblp/ms10-short/s.xml" "$R/datasets/samples/dblp/ms10-short" 3 || return 1
    fi
  fi
}
py_refused_case() {
  # py_refused_case <scripts dir> <description> <--out> <expected message> [n]: sample_tools.py on its
  # own (no shell guard) refuses with its own message.
  # On Windows, MSYS converts a /c/... argument for a native program with symlinks and junctions
  # already resolved (so does cygpath), which would hide a lexical-path defect in Python. The
  # drive form C:/... is built by hand and passed through unchanged.
  local rc=0 out="$3"
  if [ "$WIN" = 1 ] && [[ "$out" =~ ^/([A-Za-z])/(.*)$ ]]; then
    out="$(printf '%s' "${BASH_REMATCH[1]}" | tr '[:lower:]' '[:upper:]'):/${BASH_REMATCH[2]}"
  fi
  "${DS_PY[@]}" -I "$1/sample_tools.py" dblp-extract --in "$FX10_IN" --n "${5:-501}" --out "$out" > "$TMP/py10.out" 2>&1 || rc=$?
  [ "$rc" != 0 ] && grep -qF -- "$4" "$TMP/py10.out" || { PROP_MSG="$2: exit $rc: $(tail -n1 "$TMP/py10.out")"; return 1; }
}
prop_cap_python() {
  # <scripts dir>: the Python guard follows the real path (realpath), independently of the shell.
  local R d
  R="$(tree_root "$1")"
  d="$(ms_data_dir "$1")"
  py_refused_case "$1" "py: datasets/cache" "$R/datasets/cache/ms10-py/s.xml" "allowed only when the output resolves" || return 1
  py_refused_case "$1" "py: '..' out of the data folder" "$R/datasets/downloads/a/../../ms10-py/s.xml" "allowed only when the output resolves" || return 1
  py_refused_case "$1" "py: datasets/samples (n=3)" "$R/datasets/samples/dblp/ms10-py/s.xml" "resolves into datasets/samples" 3 || return 1
  if [ "$LINK_OK" = 1 ]; then
    mk_dirlink "$d/jn" "$JT10" || { PROP_MSG="could not create a link"; return 1; }
    py_refused_case "$1" "py: a link inside the data folder to a directory outside it" "$d/jn/s.xml" "allowed only when the output resolves" || return 1
    mk_dirlink "$d/jns" "$R/datasets/samples" || { PROP_MSG="could not create a link"; return 1; }
    py_refused_case "$1" "py: a link inside the data folder to datasets/samples (n=3)" "$d/jns/ms10-py-absent/x.xml" "resolves into datasets/samples" 3 || return 1
  fi
  if [ "$WIN" = 1 ]; then
    py_refused_case "$1" "py: the /tmp mount spelling" "$(cygpath -am /tmp)/ms10-py-$$.xml" "allowed only when the output resolves" || return 1
  fi
}
prop_cap_inside() {
  # <scripts dir>: inside the data folder --n 600 writes 600 records with record_cap_applied=20000,
  # also when spelled with backslashes, upper case, or an 8.3 short name (Windows); --n 20001 is
  # refused there; non-DBLP datasets stay at 500 there.
  local d R s rel
  d="$(ms_data_dir "$1")"
  R="$(tree_root "$1")"
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 600 --key-prefix journals/,conf/ --out "$d/in/s.xml"
  [ "$MS_RC" = 0 ] && xml_ok "$d/in/s.xml" 600 "journals/,conf/" && prov_has "$d/in/s.xml" 'record_cap_applied=20000' \
    || { PROP_MSG="--n 600 inside: exit $MS_RC $(tail -n1 "$TMP/ms.out") $(tail -n1 "$TMP/chk.out")"; return 1; }
  if [ "$WIN" = 1 ]; then
    ms_run "$1" --dataset dblp --in "$FX10_IN" --n 600 --out "$(cygpath -w "$d" | tr '[:lower:]' '[:upper:]')\\WIN\\s.xml"
    [ "$MS_RC" = 0 ] && [ -f "$d/WIN/s.xml" ] || { PROP_MSG="backslash upper-case spelling inside refused: $(tail -n1 "$TMP/ms.out")"; return 1; }
    s="$(short_of "$R")"
    rel="${d#"$R"/}"
    if [ -n "$s" ]; then
      ms_run "$1" --dataset dblp --in "$FX10_IN" --n 600 --out "$s/$rel/short/s.xml"
      [ "$MS_RC" = 0 ] && [ -f "$d/short/s.xml" ] || { PROP_MSG="short-name spelling inside refused: $(tail -n1 "$TMP/ms.out")"; return 1; }
    fi
  fi
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 20001 --out "$d/big/s.xml"
  [ "$MS_RC" != 0 ] && [ ! -e "$d/big" ] || { PROP_MSG="--n 20001 inside the data folder was accepted"; return 1; }
  "${DS_PY[@]}" -I "$1/sample_tools.py" dblp-extract --in "$FX10_IN" --n 20001 --out "$d/big.xml" > "$TMP/py10.out" 2>&1 \
    && { PROP_MSG="sample_tools.py accepted --n 20001"; return 1; }
  ms_run "$1" --dataset crossref --in "$SAMPLES_DIR/crossref/synthetic-crossref-works.jsonl" --n 600 --out "$d/c.jsonl"
  [ "$MS_RC" != 0 ] && grep -q 'between 1 and 500 for --dataset crossref' "$TMP/ms.out" || { PROP_MSG="crossref --n 600 inside accepted"; return 1; }
}
prop_well_formed() {
  # <scripts dir>: the slice is a DBLP document that a strict parser reads with the DTD copied
  # beside it; the provenance carries source SHA-256 and the author, DOI, and type counters; the
  # whole fixture without prefixes ends at end-of-input with 1300 records.
  local d
  d="$(ms_data_dir "$1")"
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 600 --key-prefix journals/,conf/ --out "$d/wf/dblp.xml"
  [ "$MS_RC" = 0 ] || { PROP_MSG="exit $MS_RC: $(tail -n1 "$TMP/ms.out")"; return 1; }
  [ "$(sed -n 2p "$d/wf/dblp.xml")" = '<!DOCTYPE dblp SYSTEM "dblp.dtd">' ] || { PROP_MSG="line 2 is not the DBLP DOCTYPE"; return 1; }
  cmp -s "$d/wf/dblp.dtd" "$FX10/in/dblp.dtd" || { PROP_MSG="dblp.dtd was not copied beside the output"; return 1; }
  xml_ok "$d/wf/dblp.xml" 600 "journals/,conf/" || { PROP_MSG="strict parse: $(tail -n1 "$TMP/chk.out")"; return 1; }
  local p
  for p in "source_sha256=$(ds_sha256 "$FX10_IN")" "dtd_sha256=$(ds_sha256 "$FX10/in/dblp.dtd")" records_kept=600 \
    records_scanned=1200 stop_reason=n-reached kept_by_type.article=200 kept_by_type.inproceedings=200 \
    kept_by_type.proceedings=200 records_with_doi_ee=400 max_authors_per_record=5 records_with_authors.0=268 \
    records_with_authors.1=68 records_with_authors.2=66 records_with_authors.3=66 records_with_authors.4plus=132; do
    prov_has "$d/wf/dblp.xml" "$p" || { PROP_MSG="provenance lacks $p"; return 1; }
  done
  ms_run "$1" --dataset dblp --in "$FX10_IN" --n 2000 --out "$d/all/dblp.xml"
  [ "$MS_RC" = 0 ] && xml_ok "$d/all/dblp.xml" 1300 "" && prov_has "$d/all/dblp.xml" stop_reason=end-of-input \
    && prov_has "$d/all/dblp.xml" key_prefixes=any || { PROP_MSG="whole fixture: exit $MS_RC $(tail -n1 "$TMP/chk.out")"; return 1; }
}
prop_check_xml_rejects() {
  # <scripts dir>: dblp-check-xml accepts a good document and rejects each planted malformation.
  local c="$TMP/chk10" ok rc hdr='<?xml version="1.0" encoding="ISO-8859-1"?>' dt='<!DOCTYPE dblp SYSTEM "dblp.dtd">'
  mkdir -p "$c"
  cp "$FX10/in/dblp.dtd" "$c/dblp.dtd"
  # Literal strings only: bash 5.2 ${var/pat/rep} inserts the match for '&' in rep.
  local rec='<article mdate="2020-01-01" key="journals/syn/a"><author>M&auml;ller</author><title>T.</title></article>'
  local rec_undef='<article mdate="2020-01-01" key="journals/syn/a"><author>M&bogus;ller</author><title>T.</title></article>'
  local rec_books='<article mdate="2020-01-01" key="books/syn/a"><author>M&auml;ller</author><title>T.</title></article>'
  printf '%s\n%s\n<dblp>\n%s\n</dblp>\n' "$hdr" "$dt" "$rec" > "$c/good.xml"
  printf '%s\n%s\n<dblp>\n%s\n' "$hdr" "$dt" "$rec" > "$c/unclosed.xml"
  printf '%s\n%s\n<dblp>\n%s\n</dblp>\n' "$hdr" "$dt" "$rec_undef" > "$c/undefined-entity.xml"
  grep -qF 'M&bogus;ller' "$c/undefined-entity.xml" || { PROP_MSG="fixture undefined-entity.xml was not built"; return 1; }
  printf '%s\n<!DOCTYPE dblpx SYSTEM "dblp.dtd">\n<dblpx>\n%s\n</dblpx>\n' "$hdr" "$rec" > "$c/wrong-root.xml"
  printf '%s\n%s\n<dblp>\n%s\n</dblp>\n' "$hdr" "$dt" "$rec_books" > "$c/wrong-prefix.xml"
  printf '%s\n%s\n<dblp>\n%s\n%s\n</dblp>\n' "$hdr" "$dt" "$rec" "$rec" > "$c/duplicate-key.xml"
  printf '%s\n<!DOCTYPE dblp SYSTEM "dblp.dtd" [<!ENTITY x "y">]>\n<dblp>\n%s\n</dblp>\n' "$hdr" "$rec" > "$c/internal-subset.xml"
  printf '%s\n<dblp>\n%s\n</dblp>\n' "$hdr" "$rec" > "$c/no-doctype.xml"
  printf '%s\n<!DOCTYPE dblp SYSTEM "other.dtd">\n<dblp>\n%s\n</dblp>\n' "$hdr" "$rec" > "$c/other-dtd.xml"
  printf '<?xml version="1.0" encoding="UTF-8"?>\n%s\n<dblp>\n%s\n</dblp>\n' "$dt" "$rec" > "$c/wrong-encoding.xml"
  "${DS_PY[@]}" -I "$1/sample_tools.py" dblp-check-xml --path "$c/good.xml" --records 1 --key-prefixes journals/ > "$TMP/chk.out" 2>&1 \
    || { PROP_MSG="good document rejected: $(tail -n1 "$TMP/chk.out")"; return 1; }
  "${DS_PY[@]}" -I "$1/sample_tools.py" dblp-check-xml --path "$c/good.xml" --records 2 > /dev/null 2>&1 \
    && { PROP_MSG="record count mismatch accepted"; return 1; }
  for ok in unclosed undefined-entity wrong-root wrong-prefix duplicate-key internal-subset no-doctype other-dtd wrong-encoding; do
    rc=0
    "${DS_PY[@]}" -I "$1/sample_tools.py" dblp-check-xml --path "$c/$ok.xml" --key-prefixes journals/ > "$TMP/chk.out" 2>&1 || rc=$?
    [ "$rc" = 1 ] && grep -q '^FAIL' "$TMP/chk.out" || { PROP_MSG="$ok.xml: exit $rc (expected FAIL): $(tail -n1 "$TMP/chk.out")"; return 1; }
  done
}

expect_prop holds "slice: several key prefixes (comma and repeatable forms) filter exactly, in document order" prop_prefix_filter "$SCRIPTS_DIR"
expect_prop holds "slice: malformed, empty, duplicate, and non-DBLP key prefixes are refused" prop_prefix_refusals "$SCRIPTS_DIR"
expect_prop holds "slice: --n above 500 refused by the shell guard outside the data folder (cache, '..', sibling, repo root, samples, link, /tmp, short name)" prop_cap_shell "$SCRIPTS_DIR"
expect_prop holds "slice: sample_tools.py refuses --n above 500 outside the data folder by real path (independent of the shell)" prop_cap_python "$SCRIPTS_DIR"
expect_prop holds "slice: the 20000 cap applies inside datasets/downloads/ only (and to any spelling of it); 20001 and non-DBLP above 500 refused" prop_cap_inside "$SCRIPTS_DIR"
expect_prop holds "slice: output is well-formed DBLP XML (strict parse with the copied DTD) with complete provenance counters" prop_well_formed "$SCRIPTS_DIR"
expect_prop holds "slice: dblp-check-xml rejects unclosed, undefined-entity, wrong-root, wrong-prefix, duplicate, internal-subset, no-DOCTYPE, other-DTD, wrong-encoding documents" prop_check_xml_rejects "$SCRIPTS_DIR"
if [ "$(gzip -dc "$FX10_IN" | grep -c '</article><inproceedings\|</article><article')" -ge 1 ]; then
  pass "slice fixture glues records on one line (as in the real dump)"
else
  fail "slice fixture does not glue records on one line"
fi

# Planted defects for section 10.
M="$(mutant prefix-first-only)"
sed -i 's/hit = next((p for p in prefixes if key.startswith(p)), None)/hit = next((p for p in prefixes[:1] if key.startswith(p)), None)/' "$M/sample_tools.py"
expect_prop violated "only the first key prefix is used" prop_prefix_filter "$M"
M="$(mutant prefix-repeat-overwrites)"
sed -i 's/--key-prefix) PREFIX_ARGS+=(/--key-prefix) PREFIX_ARGS=(/' "$M/make-samples.sh"
expect_prop violated "a repeated --key-prefix replaces the earlier one" prop_prefix_filter "$M"
M="$(mutant prefix-boundary)"
sed -i 's/hit = next((p for p in prefixes if key.startswith(p)), None)/hit = next((p for p in prefixes if key.startswith(p.rstrip("\/"))), None)/' "$M/sample_tools.py"
expect_prop violated "prefix compared without its trailing slash (journalsx/ kept)" prop_prefix_filter "$M"
M="$(mutant prefix-unvalidated)"
sed -i 's/^  \[\[ "\$v" =~ .*$/  true \\/' "$M/make-samples.sh"
sed -i 's/^    for p in prefixes:$/    for p in []:/; s/^    if len(set(prefixes)) != len(prefixes):$/    if False:/' "$M/sample_tools.py"
sed -i 's/^      \[ "\$q" != "\$p" \] || ds_die "duplicate --key-prefix .*$/      :/' "$M/make-samples.sh"
expect_prop violated "prefix validation and duplicate check removed (shell and Python)" prop_prefix_refusals "$M"
M="$(mutant shell-cap-anywhere)"
sed -i 's/^IN_DATA_DIR=0$/IN_DATA_DIR=1/' "$M/make-samples.sh"
expect_prop violated "shell guard: high cap granted outside the data folder" prop_cap_shell "$M"
if [ "$LINK_OK" = 1 ]; then
  M="$(mutant shell-lexical-path)"
  sed -i 's/head="\$(cd -P "\$head" .. pwd -P)"/head="$(cd "$head" \&\& pwd -L)"/' "$M/lib.sh"
  expect_prop violated "shell guard: links not resolved (logical path)" prop_cap_shell "$M"
  M="$(mutant python-lexical-path)"
  sed -i 's/return os.path.normcase(os.path.realpath(path))/return os.path.normcase(os.path.abspath(path))/' "$M/sample_tools.py"
  expect_prop violated "Python guard: links not resolved (abspath instead of realpath)" prop_cap_python "$M"
fi
M="$(mutant python-cap-anywhere)"
sed -i 's/^    if n > MAX_SAMPLE_RECORDS and not path_is_under(out, DATA_DIR):$/    if False:/' "$M/sample_tools.py"
expect_prop violated "Python guard: high cap granted outside the data folder" prop_cap_python "$M"
M="$(mutant python-samples-unguarded)"
sed -i 's/^    if path_is_under(out, SAMPLES_DIR) or _real(out) == _real(SAMPLES_DIR):$/    if False:/' "$M/sample_tools.py"
expect_prop violated "Python guard: datasets/samples no longer refused" prop_cap_python "$M"
M="$(mutant ceiling-raised)"
sed -i 's/^DBLP_DATA_DIR_CAP=20000$/DBLP_DATA_DIR_CAP=999999/' "$M/make-samples.sh"
sed -i 's/^DBLP_DATA_DIR_MAX_RECORDS = 20000$/DBLP_DATA_DIR_MAX_RECORDS = 999999/' "$M/sample_tools.py"
expect_prop violated "data-folder ceiling raised to 999999 (shell and Python)" prop_cap_inside "$M"
M="$(mutant high-cap-never)"
sed -i 's/^DBLP_DATA_DIR_CAP=20000$/DBLP_DATA_DIR_CAP=500/' "$M/make-samples.sh"
expect_prop violated "high cap never applies inside the data folder" prop_cap_inside "$M"
M="$(mutant no-footer)"
sed -i 's/^            out.write(DBLP_XML_FOOTER)$/            pass/' "$M/sample_tools.py"
expect_prop violated "closing </dblp> not written" prop_well_formed "$M"
M="$(mutant no-doctype)"
sed -i '/^    b.<?xml version/ s#<!DOCTYPE dblp SYSTEM "dblp.dtd">\\n##' "$M/sample_tools.py"
expect_prop violated "DOCTYPE line not written" prop_well_formed "$M"
M="$(mutant no-dtd-copy)"
sed -i 's/^      cp "\$DTD_SRC" "\$DTD_DST.tmp" && mv -f "\$DTD_DST.tmp" "\$DTD_DST"$/      :/' "$M/make-samples.sh"
expect_prop violated "dblp.dtd not copied beside the output" prop_well_formed "$M"
M="$(mutant author-count)"
sed -i 's/^DBLP_AUTHOR_RE = re.compile(rb"<author\[\\s>\]")$/DBLP_AUTHOR_RE = re.compile(rb"<author>")/' "$M/sample_tools.py"
expect_prop violated "author counter misses <author orcid=...> elements" prop_well_formed "$M"
M="$(mutant check-skips-entities)"
sed -i 's/^    parser.SkippedEntityHandler = skipped$/    pass/' "$M/sample_tools.py"
expect_prop violated "checker accepts entities the DTD does not define" prop_check_xml_rejects "$M"

printf '\n%s checks, %s failed\n' "$CHECKS" "$FAILS"
[ "$FAILS" = 0 ]
