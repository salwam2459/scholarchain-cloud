#!/usr/bin/env bash
# Shared helpers for datasets/scripts/*.sh. Owner: dataset-engineer. Sourced, never executed.
#
# Network contract: only the functions named ds_net_* touch the network. Every fetch script calls
# them only after ds_require_network_mode, which allows only --sample (bounded) or --full with
# --confirm-full. The default mode of every script is --plan, which makes no network calls.
# No script in datasets/scripts uses a peer-to-peer client; downloads are plain HTTPS (curl) or
# anonymous S3 (aws CLI) only.
#
# Local output goes under ${SCHOLARCHAIN_DATASETS_DIR:-<repo>/datasets/downloads}, which
# .gitignore excludes, or under an explicit --out directory. Nothing here uploads to S3 (S3 upload
# automation belongs to infra-engineer).
#
# Sample/full separation: every fetch script writes bounded samples under <out>/<dataset>/samples/
# and complete files under <out>/<dataset>/full/ (Crossref: <out>/crossref/<target>/{samples,full}/;
# DBLP: <out>/dblp/md5=<md5>/samples/ and <out>/dblp/md5=<md5>/). A skip requires the expected kind
# in the provenance, and for Crossref and ORCID also the exact source_url (and Crossref target), so
# neither a sample nor a file from another URL is ever reused.

# Bounds. Bounded sample downloads fetch at most DS_SAMPLE_MAX_BYTES; small metadata files at most
# DS_SMALL_FILE_MAX_BYTES. Anything larger requires --full --confirm-full.
DS_SAMPLE_DEFAULT_BYTES=$((8 * 1024 * 1024))
DS_SAMPLE_MAX_BYTES=$((256 * 1024 * 1024))
DS_SMALL_FILE_MAX_BYTES=$((1024 * 1024))
DS_CURL_CONNECT_TIMEOUT=30
DS_CURL_RETRIES=3

DS_LIB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DS_REPO_ROOT="$(cd "$DS_LIB_DIR/../.." && pwd)"
DS_MODE="plan"
DS_CONFIRM_FULL=0

ds_log() { printf '[%s] %s\n' "${DS_NAME:-datasets}" "$*" >&2; }

ds_die() {
  printf '[%s] ERROR: %s\n' "${DS_NAME:-datasets}" "$*" >&2
  exit 1
}

ds_require_cmd() {
  command -v "$1" >/dev/null 2>&1 || ds_die "required command not found: $1"
}

ds_today_utc() { date -u +%Y-%m-%d; }
ds_now_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }

ds_downloads_dir() { printf '%s' "${SCHOLARCHAIN_DATASETS_DIR:-$DS_REPO_ROOT/datasets/downloads}"; }

ds_is_uint() { [[ "${1:-}" =~ ^[0-9]+$ ]]; }

ds_check_sample_bytes() {
  ds_is_uint "$1" || ds_die "--max-bytes must be a positive integer, got '$1'"
  [ "$1" -ge 1 ] || ds_die "--max-bytes must be at least 1"
  [ "$1" -le "$DS_SAMPLE_MAX_BYTES" ] \
    || ds_die "--max-bytes $1 exceeds the sample ceiling $DS_SAMPLE_MAX_BYTES; use --full --confirm-full for a full download"
}

ds_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    ds_die "neither sha256sum nor shasum is available"
  fi
}

ds_md5() {
  if command -v md5sum >/dev/null 2>&1; then
    md5sum "$1" | awk '{print $1}'
  elif command -v md5 >/dev/null 2>&1; then
    md5 -q "$1"
  else
    ds_die "neither md5sum nor md5 is available"
  fi
}

ds_size() { wc -c < "$1" | tr -d '[:space:]'; }

# ds_resolve_path <path>: print an absolute, normalized form of <path> without creating anything.
# Backslashes become slashes, Windows drive paths are converted with cygpath when available, the
# longest existing ancestor is resolved with 'cd -P' and 'pwd -P' (which resolve symlinks), and the remaining
# components are normalized lexically ('.' dropped, '..' pops). Components that do not exist yet
# cannot be symlinks, so lexical handling of them is exact. With cygpath, the result is the
# absolute Windows form with forward slashes (for example C:/Users/...), which removes mount aliases.
ds_resolve_path() {
  local p="${1//\\//}" head tail="" comp out parent
  local -a parts=()
  if [[ "$p" =~ ^[A-Za-z]:/ ]] && command -v cygpath >/dev/null 2>&1; then
    p="$(cygpath -u "$p")"
  fi
  case "$p" in /*) ;; *) p="$PWD/$p" ;; esac
  head="$p"
  while [ ! -d "$head" ]; do
    parent="$(dirname "$head")"
    [ "$parent" != "$head" ] || return 1
    tail="$(basename "$head")${tail:+/$tail}"
    head="$parent"
  done
  # cd -P: resolve symlinks (and, on Windows, junctions and 8.3 short names) physically, so that
  # 'link/..' means the parent of the link target, as the kernel sees it.
  head="$(cd -P "$head" && pwd -P)" || return 1
  out="$head"
  [ -z "$tail" ] || IFS='/' read -r -a parts <<< "$tail"
  for comp in ${parts[@]+"${parts[@]}"}; do
    case "$comp" in
      '' | .) ;;
      ..) out="$(dirname "$out")" ;;
      *) out="${out%/}/$comp" ;;
    esac
  done
  # On Windows (MSYS/Cygwin) one directory can have several POSIX spellings through mounts (for
  # example /tmp and /c/Users/<user>/AppData/Local/Temp). Canonicalize to the absolute Windows form
  # with forward slashes so that two spellings of the same place compare equal.
  if command -v cygpath >/dev/null 2>&1; then
    out="$(cygpath -am "$out")" || return 1
  fi
  printf '%s' "$out"
}

# ds_lower <text>: ASCII lower case, for case-insensitive path comparison.
ds_lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }

# ds_find_python: sets the array DS_PY to a working Python 3.8+ command (python3, python, or py -3).
# Windows store aliases that only print an install hint are rejected by running the interpreter.
# Callers run "${DS_PY[@]}" -I <script> ... (isolated mode: no user site, no cwd on sys.path).
DS_PY=()
ds_find_python() {
  local probe='import sys; sys.exit(0 if sys.version_info >= (3, 8) else 1)'
  if python3 -I -c "$probe" >/dev/null 2>&1; then DS_PY=(python3)
  elif python -I -c "$probe" >/dev/null 2>&1; then DS_PY=(python)
  elif py -3 -I -c "$probe" >/dev/null 2>&1; then DS_PY=(py -3)
  else return 1
  fi
}

# ds_parse_mode_flag <flag>: returns 0 if the flag is a shared mode flag and applies it.
ds_parse_mode_flag() {
  case "$1" in
    --plan) DS_MODE="plan" ;;
    --sample) DS_MODE="sample" ;;
    --full) DS_MODE="full" ;;
    --confirm-full) DS_CONFIRM_FULL=1 ;;
    *) return 1 ;;
  esac
  return 0
}

ds_require_network_mode() {
  case "$DS_MODE" in
    sample) ;;
    full)
      [ "$DS_CONFIRM_FULL" = 1 ] || ds_die "--full also requires --confirm-full (full downloads are large and never a default)"
      ;;
    *) ds_die "internal error: network requested in mode '$DS_MODE'" ;;
  esac
}

# ds_manifest_get <manifest> <dotted.path>: print the scalar value at a dotted key path of the
# restricted block-style manifest (unquoted). Prints nothing and returns 1 when the key is absent.
# The literal value null prints as an empty string. List items are not addressable. Offline.
ds_manifest_get() {
  local file="$1" want="$2" val
  [ -f "$file" ] || return 1
  val="$(awk -v want="$want" '
    /^[ ]*#/ || /^[ ]*$/ { next }
    {
      match($0, /^ */); ind = RLENGTH; rest = substr($0, ind + 1)
      if (rest ~ /^- /) { inlist = ind; next }
      if (!match(rest, /^[A-Za-z0-9_]+:( |$)/)) next
      key = substr(rest, 1, RLENGTH); sub(/:[ ]*$/, "", key)
      val = substr(rest, RLENGTH + 1)
      lvl = int(ind / 2); name[lvl] = key
      p = name[0]; for (i = 1; i <= lvl; i++) p = p "." name[i]
      if (p == want) {
        sub(/^[ ]+/, "", val); sub(/[ ]+$/, "", val)
        if (val ~ /^".*"$/) val = substr(val, 2, length(val) - 2)
        print val; found = 1; exit
      }
    }
    END { exit !found }' "$file")" || return 1
  [ "$val" = null ] && val=""
  printf '%s' "$val"
}

# ds_df_avail_kb: reads POSIX 'df -Pk' output on stdin and prints the Available figure (KiB), or
# nothing when it cannot be found unambiguously. The Filesystem name (for example Git Bash's
# "C:/Program Files/Git") and the mount point may both contain spaces, and a long Filesystem name
# may wrap the data onto a second line, so the data lines after the header are joined and the
# Capacity field is used as the anchor: the first token of the form <digits>% that is preceded by
# three numeric tokens (1024-blocks, Used, Available). Available is the token just before it, which
# is $(NF-2) whenever the mount point has no spaces. More than one anchor (several file systems)
# prints nothing, so the caller fails closed.
ds_df_avail_kb() {
  awk '
    NR > 1 { all = all " " $0 }
    END {
      n = split(all, f, /[ \t]+/); hits = 0
      for (i = 4; i <= n; i++) {
        if (f[i] ~ /^[0-9]+%$/ && f[i - 1] ~ /^[0-9]+$/ && f[i - 2] ~ /^[0-9]+$/ && f[i - 3] ~ /^[0-9]+$/) {
          hits++; avail = f[i - 1]
        }
      }
      if (hits == 1) print avail
    }'
}

# ds_require_free_space <destination-path> <min-bytes>: offline check (df) of the free space on the
# file system that will hold <destination-path>. Fails closed when free space cannot be determined.
ds_require_free_space() {
  local probe="$1" need="$2" parent avail_kb=""
  ds_is_uint "$need" || ds_die "internal error: free-space requirement is not a number"
  while [ ! -d "$probe" ]; do
    parent="$(dirname "$probe")"
    [ "$parent" != "$probe" ] || ds_die "cannot determine free disk space for $1 (no existing ancestor directory); refusing"
    probe="$parent"
  done
  avail_kb="$(df -Pk "$probe" 2>/dev/null | ds_df_avail_kb)" || avail_kb=""
  ds_is_uint "$avail_kb" || ds_die "cannot determine free disk space at $probe (df gave no usable figure); refusing (fail closed)"
  if [ $((avail_kb * 1024)) -lt "$need" ]; then
    ds_die "free disk space at $probe is $((avail_kb * 1024)) bytes, below the required $need bytes; refusing"
  fi
  ds_log "free disk space at $probe: $((avail_kb * 1024)) bytes (required $need)"
}

# ds_write_provenance <data-file> KEY=VALUE...: writes <data-file>.provenance with the integrity and
# retrieval facts the manifest needs (the human copies them into datasets/dataset-manifest.yaml).
ds_write_provenance() {
  local f="$1"
  shift
  {
    printf 'file=%s\n' "$(basename "$f")"
    printf 'size_bytes=%s\n' "$(ds_size "$f")"
    printf 'sha256=%s\n' "$(ds_sha256 "$f")"
    printf 'retrieved_at_utc=%s\n' "$(ds_now_utc)"
    printf 'written_by=%s\n' "datasets/scripts/${DS_NAME:-unknown}.sh"
    local kv
    for kv in "$@"; do printf '%s\n' "$kv"; done
  } > "$f.provenance.tmp"
  mv -f "$f.provenance.tmp" "$f.provenance"
  ds_log "provenance written: $f.provenance"
}

# ds_provenance_matches <data-file>: true when the file and its provenance exist and the recorded
# SHA-256 matches the bytes on disk. Used to make re-runs skip completed downloads.
ds_provenance_matches() {
  local f="$1" recorded
  [ -f "$f" ] && [ -f "$f.provenance" ] || return 1
  recorded="$(sed -n 's/^sha256=//p' "$f.provenance" | head -n1)"
  [ -n "$recorded" ] && [ "$recorded" = "$(ds_sha256 "$f")" ]
}

# ds_provenance_field_is <data-file> <key> <value>: true when <data-file>.provenance has the line
# <key>=<value> (exact string comparison, no regular expressions).
ds_provenance_field_is() {
  [ -f "$1.provenance" ] || return 1
  awk -v k="$2" -v v="$3" '
    { i = index($0, "="); if (i > 0 && substr($0, 1, i - 1) == k && substr($0, i + 1) == v) f = 1 }
    END { exit !f }' "$1.provenance"
}

# ---------------------------------------------------------------- network (guarded)

# ds_net_get_small <url> <dest> <max-bytes>: fetch a small file completely, refusing anything larger.
ds_net_get_small() {
  local url="$1" dest="$2" max="$3"
  ds_require_network_mode
  ds_require_cmd curl
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --retry "$DS_CURL_RETRIES" \
    --max-filesize "$max" --output "$dest.part" "$url"
  [ "$(ds_size "$dest.part")" -le "$max" ] || { rm -f "$dest.part"; ds_die "$url is larger than $max bytes"; }
  mv -f "$dest.part" "$dest"
}

# ds_net_get_prefix <url> <dest> <max-bytes>: fetch at most max-bytes from the start of a file. Uses
# an HTTP Range request and also truncates locally, so the bound holds even if a server ignores Range.
ds_net_get_prefix() {
  local url="$1" dest="$2" max="$3" rc
  ds_require_network_mode
  ds_require_cmd curl
  set +o pipefail
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --range "0-$((max - 1))" "$url" \
    | head -c "$max" > "$dest.part"
  rc=("${PIPESTATUS[@]}")
  set -o pipefail
  # curl exit 23 (write error) is expected when head stops reading at the byte bound.
  if [ "${rc[0]}" != 0 ] && [ "${rc[0]}" != 23 ]; then
    rm -f "$dest.part"
    ds_die "bounded fetch of $url failed (curl exit ${rc[0]})"
  fi
  [ -s "$dest.part" ] || { rm -f "$dest.part"; ds_die "bounded fetch of $url returned no bytes"; }
  mv -f "$dest.part" "$dest"
}

# ds_net_last_modified <url>: print the Last-Modified response header (empty if absent). HEAD only.
ds_net_last_modified() {
  local url="$1"
  ds_require_network_mode
  ds_require_cmd curl
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --head "$url" \
    | tr -d '\r' | sed -n 's/^[Ll]ast-[Mm]odified:[[:space:]]*//p' | tail -n1
}

# ds_net_get_full <url> <dest>: full download with resume into <dest>.part. Only in --full mode.
ds_net_get_full() {
  local url="$1" dest="$2"
  [ "$DS_MODE" = full ] || ds_die "internal error: full download outside --full mode"
  ds_require_network_mode
  ds_require_cmd curl
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --retry "$DS_CURL_RETRIES" \
    --continue-at - --output "$dest.part" "$url"
  mv -f "$dest.part" "$dest"
}

# ds_net_api_get <url> <dest> <max-bytes> <accept> <user-agent>: one HTTPS GET of a small API
# response. HTTPS only (also after redirects, at most 3), a 60 s total time limit, and a hard byte
# limit that holds whatever curl does (the body passes through 'head -c max+1'). No curl-level
# retries: retry and backoff are bounded by the caller (subset_lib.sh). Sets DS_HTTP_STATUS (000
# when no HTTP response arrived) and DS_RETRY_AFTER (the Retry-After header in seconds, or empty).
# Returns 0 when a response arrived (any status), 1 on a transport error, 2 when the body exceeded
# max-bytes (the partial body is deleted). The URL may carry a contact parameter; it is never logged.
DS_API_MAX_TIME=60
ds_net_api_get() {
  local url="$1" dest="$2" max="$3" accept="$4" ua="$5" rc size
  ds_require_network_mode
  ds_require_cmd curl
  DS_HTTP_STATUS=000
  DS_RETRY_AFTER=""
  rm -f "$dest.part" "$dest.hdr"
  set +o pipefail
  curl --silent --location --max-redirs 3 --proto '=https' --proto-redir '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --max-time "$DS_API_MAX_TIME" \
    --user-agent "$ua" --header "Accept: $accept" --dump-header "$dest.hdr" "$url" 2> /dev/null \
    | head -c "$((max + 1))" > "$dest.part"
  rc=("${PIPESTATUS[@]}")
  set -o pipefail
  size="$(ds_size "$dest.part")"
  if [ "$size" -gt "$max" ]; then
    rm -f "$dest.part" "$dest.hdr"
    return 2
  fi
  if [ -f "$dest.hdr" ]; then
    DS_HTTP_STATUS="$(tr -d '\r' < "$dest.hdr" | awk '/^HTTP\// { s = $2 } END { print (s == "" ? "000" : s) }')"
    DS_RETRY_AFTER="$(tr -d '\r' < "$dest.hdr" | sed -n 's/^[Rr]etry-[Aa]fter:[[:space:]]*\([0-9][0-9]*\)[[:space:]]*$/\1/p' | tail -n1)"
    rm -f "$dest.hdr"
  fi
  if [ "${rc[0]}" != 0 ]; then
    rm -f "$dest.part"
    DS_HTTP_STATUS=000
    return 1
  fi
  mv -f "$dest.part" "$dest"
}

# ds_api_contact: prints the optional polite-pool contact from SCHOLARCHAIN_API_CONTACT, which is
# unset by default and has no default value anywhere in this repository. When unset, nothing is
# printed and no contact parameter is sent. The value is never logged or written to disk.
ds_api_contact() {
  local c="${SCHOLARCHAIN_API_CONTACT:-}"
  [ -n "$c" ] || return 0
  case "$c" in
    *@*) ;;
    *) ds_die "SCHOLARCHAIN_API_CONTACT is set but is not an address (value not shown)" ;;
  esac
  if [[ "$c" =~ [^A-Za-z0-9@._+-] ]]; then
    ds_die "SCHOLARCHAIN_API_CONTACT contains characters that are not allowed (value not shown)"
  fi
  printf '%s' "$c"
}

# ds_net_get_capped <url> <dest> <limit-bytes>: complete download with a hard byte limit that holds
# whatever curl does with --max-filesize: the stream passes through 'head -c limit+1', and a result
# above the limit is deleted. No resume. Only in --full mode.
ds_net_get_capped() {
  local url="$1" dest="$2" limit="$3" rc size
  [ "$DS_MODE" = full ] || ds_die "internal error: capped full download outside --full mode"
  ds_require_network_mode
  ds_require_cmd curl
  ds_is_uint "$limit" && [ "$limit" -ge 1 ] || ds_die "internal error: invalid byte limit '$limit'"
  set +o pipefail
  curl --fail --silent --show-error --location --proto '=https' --tlsv1.2 \
    --connect-timeout "$DS_CURL_CONNECT_TIMEOUT" --max-filesize "$limit" "$url" \
    | head -c "$((limit + 1))" > "$dest.part"
  rc=("${PIPESTATUS[@]}")
  set -o pipefail
  size="$(ds_size "$dest.part")"
  if [ "$size" -gt "$limit" ]; then
    rm -f "$dest.part"
    ds_die "$url is larger than the full-download limit of $limit bytes; partial data deleted"
  fi
  if [ "${rc[0]}" != 0 ]; then
    rm -f "$dest.part"
    ds_die "download of $url failed (curl exit ${rc[0]}; exit 63 means the server announced a size above $limit bytes)"
  fi
  [ -s "$dest.part" ] || { rm -f "$dest.part"; ds_die "download of $url returned no bytes"; }
  mv -f "$dest.part" "$dest"
}
