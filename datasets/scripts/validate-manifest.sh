#!/usr/bin/env bash
# Offline validation of datasets/dataset-manifest.yaml, the committed samples, and the dataset
# scripts. Owner: dataset-engineer. Makes no network calls: during the script checks, curl, wget,
# aws, and peer-to-peer clients are replaced on PATH by shims that record any call and fail, or by
# stubs that serve a local fake object (regression tests for sample/full separation and the
# Crossref limits). Nothing is written outside a temporary directory under datasets/downloads/
# (git-ignored), which is removed on exit.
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
    -h | --help) sed -n '2,11p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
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
cleanup() { rm -rf -- "$TMP"; }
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
  if [ "$(basename "$s")" != lib.sh ]; then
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
for f in fetch-dblp fetch-openalex fetch-orcid fetch-crossref; do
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

printf '\n%s checks, %s failed\n' "$CHECKS" "$FAILS"
[ "$FAILS" = 0 ]
