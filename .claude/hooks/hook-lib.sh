#!/usr/bin/env bash
# hook-lib.sh - shared helpers sourced by the ScholarChain hooks. Not registered as a hook itself;
# it is referenced by every hook that sources it. Pure inspection: it never writes files.
#
# Requires bash 4+ plus one JSON parser among: jq, python3/python/py -3, node.
# Hot paths use bash builtins and a single awk process because process creation is slow on
# Git Bash for Windows.

# Cached JSON parser selection: HL_PARSER is one of jq | python | node | none.
hl_select_parser() {
  [ -n "${HL_PARSER:-}" ] && return 0
  local c p
  if command -v jq >/dev/null 2>&1; then HL_PARSER=jq; export HL_PARSER; return 0; fi
  for c in python3 python py; do
    p=$(command -v "$c" 2>/dev/null) || continue
    case "$p" in *WindowsApps*) continue ;; esac   # Microsoft Store stubs are not interpreters
    if [ "$c" = py ]; then HL_PY="py -3"; else HL_PY="$c"; fi
    # shellcheck disable=SC2086
    if $HL_PY -c 'import sys' >/dev/null 2>&1; then HL_PARSER=python; export HL_PARSER HL_PY; return 0; fi
  done
  if command -v node >/dev/null 2>&1; then HL_PARSER=node; export HL_PARSER; return 0; fi
  HL_PARSER=none; export HL_PARSER
}

hl_find_python() {
  hl_select_parser
  [ "$HL_PARSER" = python ] && { printf '%s' "$HL_PY"; return 0; }
  local c p
  for c in python3 python py; do
    p=$(command -v "$c" 2>/dev/null) || continue
    case "$p" in *WindowsApps*) continue ;; esac
    [ "$c" = py ] && c="py -3"
    # shellcheck disable=SC2086
    $c -c 'import sys' >/dev/null 2>&1 && { printf '%s' "$c"; return 0; }
  done
  return 1
}

# hl_json_fields <key>... (JSON on stdin) -> each value NUL-terminated (strings raw, others as JSON,
# missing keys empty). Returns 3 when no parser is available, 4 when the JSON cannot be parsed.
hl_json_fields() {
  hl_select_parser
  case "$HL_PARSER" in
    jq)
      local input k; input=$(cat)
      printf '%s' "$input" | jq -e . >/dev/null 2>&1 || return 4
      for k in "$@"; do
        printf '%s' "$input" | jq -j --arg k "$k" \
          '(getpath($k | split(".")) // "") | if type == "string" then . else tojson end'
        printf '\0'
      done ;;
    python)
      # shellcheck disable=SC2086
      $HL_PY -c '
import json, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
except Exception:
    sys.exit(4)
out = []
for key in sys.argv[1:]:
    v = d
    for p in key.split("."):
        v = v.get(p) if isinstance(v, dict) else None
        if v is None:
            break
    out.append("" if v is None else (v if isinstance(v, str) else json.dumps(v)))
sys.stdout.buffer.write(("\0".join(out) + "\0").encode("utf-8"))
' "$@" ;;
    node)
      node -e '
let s = "";
process.stdin.on("data", c => s += c).on("end", () => {
  let d;
  try { d = JSON.parse(s); } catch (e) { process.exit(4); }
  const out = process.argv.slice(1).map(k => {
    let v = d;
    for (const p of k.split(".")) v = (v && typeof v === "object") ? v[p] : undefined;
    return (v === undefined || v === null) ? "" : (typeof v === "string" ? v : JSON.stringify(v));
  });
  process.stdout.write(out.join("\0") + "\0");
});' "$@" ;;
    *) cat >/dev/null; return 3 ;;
  esac
}

# hl_json_get <dotted.key> (JSON on stdin) -> value on stdout (empty when missing or unparsable).
# Returns 3 when no parser is available. Callers that must distinguish parse failure use
# 'mapfile -d "" -t F < <(hl_json_fields k1 k2 ...)' and check that ${#F[@]} equals the key count.
hl_json_get() {
  local v=""
  hl_select_parser
  if [ "$HL_PARSER" = none ]; then cat >/dev/null; return 3; fi
  IFS= read -r -d '' v < <(hl_json_fields "$1")
  printf '%s' "$v"
}

# hl_json_valid <file> -> exit 0 when the file parses as JSON with a real parser.
hl_json_valid() {
  local f="$1"
  hl_select_parser
  case "$HL_PARSER" in
    jq) jq -e . "$f" >/dev/null ;;
    # shellcheck disable=SC2086
    python) $HL_PY -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$f" ;;
    node) node -e 'JSON.parse(require("fs").readFileSync(process.argv[1], "utf8"))' "$f" ;;
    *) echo "no JSON parser available (install jq, python3, or node)" >&2; return 3 ;;
  esac
}

# Repository root as a forward-slash path, computed once per process into HL_ROOT.
_hl_root_init() {
  [ -n "${HL_ROOT:-}" ] && return 0
  local d="${CLAUDE_PROJECT_DIR:-}"
  if [ -z "$d" ]; then d=$(git rev-parse --show-toplevel 2>/dev/null || pwd); fi
  HL_ROOT="${d//\\//}"
}
hl_project_dir() { _hl_root_init; printf '%s' "$HL_ROOT"; }

# Lower-cased, drive-normalized form used only for prefix comparison (c:/x and /c/x compare equal).
# Sets HL_CANON (no subshell).
_hl_canon() {
  local p="${1//\\//}"
  p="${p,,}"
  [[ "$p" =~ ^/([a-z])/(.*)$ ]] && p="${BASH_REMATCH[1]}:/${BASH_REMATCH[2]}"
  HL_CANON="$p"
}

# hl_relpath <path> -> repository-relative path (forward slashes), or the normalized absolute path
# when it lies outside the repository.
hl_relpath() {
  local p="${1//\\//}" croot lp
  # Case-preserving drive normalization (/c/x -> c:/x) so prefix lengths line up with _hl_canon.
  [[ "$p" =~ ^/([A-Za-z])/(.*)$ ]] && p="${BASH_REMATCH[1]}:/${BASH_REMATCH[2]}"
  _hl_root_init; _hl_canon "$HL_ROOT"; croot="${HL_CANON%/}"
  lp="${p,,}"
  if [ "${lp#"$croot"/}" != "$lp" ]; then p="${p:$(( ${#croot} + 1 ))}"; fi
  while [ "${p#./}" != "$p" ]; do p="${p#./}"; done
  printf '%s' "$p"
}

hl_agents_md() { _hl_root_init; printf '%s/docs/agents.md' "$HL_ROOT"; }

# hl_md_rows <marker> -> data rows of the table between <!-- marker:begin --> and <!-- marker:end -->,
# cells separated by TAB, header and separator rows removed.
hl_md_rows() {
  local marker="$1" file
  _hl_root_init; file="$HL_ROOT/docs/agents.md"
  [ -f "$file" ] || return 1
  awk -v b="<!-- ${marker}:begin -->" -v e="<!-- ${marker}:end -->" '
    { sub(/\r$/, "") }
    index($0, b) { on = 1; n = 0; next }
    index($0, e) { on = 0 }
    on && /^\|/ {
      n++
      if (n <= 2) next
      line = $0
      sub(/^\|[ ]*/, "", line); sub(/[ ]*\|[ ]*$/, "", line)
      gsub(/[ ]*\|[ ]*/, "\t", line)
      print line
    }' "$file"
}

# hl_ticks_arr <text> -> sets array HL_TICKS to the `backticked` tokens (builtins only).
hl_ticks_arr() {
  local s="$1"
  HL_TICKS=()
  while [[ "$s" =~ \`([^\`]*)\` ]]; do
    HL_TICKS+=("${BASH_REMATCH[1]}")
    s="${s#*"${BASH_REMATCH[0]}"}"
  done
}

# hl_ticks <text> -> each `backticked` token on its own line.
hl_ticks() { local t; hl_ticks_arr "$1"; for t in "${HL_TICKS[@]}"; do printf '%s\n' "$t"; done; }

# hl_owner_of <relpath> -> one of: <agent-name> | shared:<a>,<b> | human | generated | UNOWNED
# Single awk process: shared artifacts win, otherwise the longest non-excluded matching glob.
hl_owner_of() {
  local file; _hl_root_init; file="$HL_ROOT/docs/agents.md"
  [ -f "$file" ] || { printf 'UNOWNED'; return 0; }
  awk -v rel="$1" '
    function g2re(g,   r) { r = g; gsub(/\./, "\\.", r); gsub(/\*+/, ".*", r); return "^" r "$" }
    function ticks(s, arr,   n) { n = 0
      while (match(s, /`[^`]*`/)) { arr[++n] = substr(s, RSTART + 1, RLENGTH - 2); s = substr(s, RSTART + RLENGTH) }
      return n }
    { sub(/\r$/, "") }
    /<!-- ownership:begin -->/ { t = "own"; n = 0; next }
    /<!-- nonagent:begin -->/  { t = "non"; n = 0; next }
    /<!-- shared:begin -->/    { t = "shared"; n = 0; next }
    /<!-- [a-z]+:end -->/      { t = ""; next }
    t != "" && /^\|/ {
      n++; if (n <= 2) next
      line = $0; sub(/^\|/, "", line); split(line, c, "|")
      if (t == "shared") {
        np = ticks(c[1], P)
        for (i = 1; i <= np; i++) if (rel ~ g2re(P[i])) {
          nw = ticks(c[2], W); w = ""
          for (j = 1; j <= nw; j++) w = w (j > 1 ? "," : "") W[j]
          shared = "shared:" w
        }
        next
      }
      ticks(c[1], A); owner = A[1]; np = ticks(c[2], P); excl = 0
      for (i = 1; i <= np; i++) if (substr(P[i], 1, 1) == "!" && rel ~ g2re(substr(P[i], 2))) excl = 1
      if (excl) next
      for (i = 1; i <= np; i++) {
        if (substr(P[i], 1, 1) == "!") continue
        if (rel ~ g2re(P[i]) && length(P[i]) > bestlen) { best = owner; bestlen = length(P[i]) }
      }
    }
    END { if (shared != "") printf "%s", shared; else if (best != "") printf "%s", best; else printf "UNOWNED" }
  ' "$file"
}

# hl_block <hook> <rule> <message...> -> actionable message on stderr, exit 2 (blocks the tool call).
hl_block() {
  local hook="$1" rule="$2"; shift 2
  {
    printf 'BLOCKED by %s [%s]\n' "$hook" "$rule"
    printf '%s\n' "$@"
    printf 'This is a deterministic ScholarChain policy (docs/agents.md). Do not retry with a rephrased command.\n'
    printf 'If the action is genuinely required, return STATUS: BLOCKED-ON with the owner named above.\n'
  } >&2
  exit 2
}
