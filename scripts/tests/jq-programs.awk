# jq-programs.awk - list the jq programs of a bash script, read as text (never executed).
#
# Owner: infra-engineer (scripts/**). Used by scripts/tests/run-tests.sh (test Q, WO-15-AE-JQ).
# Run with LC_ALL=C: awk -f jq-programs.awk <script>
#
# A small shell lexer: single quotes, $'...', double quotes with $(...) nesting, (...), comments,
# backslash-newline continuations, and here-documents. A word 'jq' or 'aws_jq' in command position
# (after a newline, ( | ; & { or a reserved word such as if, then, do, !) starts a jq command; a jq
# command inside $(...) of another one's argument is found too. Options are skipped (--arg,
# --argjson, --slurpfile, --rawfile take a name and a value; --indent a value; any other -x word is
# a flag). The first other word is the program. Output, one record per program, each ending in
# the byte 0x1e:
#   @@JQ <line> <jq|aws_jq> <kind:name ... or ->\n<program text>   a literal program (quotes removed)
#   @@DYN <line> <jq|aws_jq>                                        a program built from expansions
BEGIN { t = "" }
{ t = t $0 "\n" }
function push(s) { st = st s }
function pop() { if (length(st) > 1) st = substr(st, 1, length(st) - 1) }
function lineof(p,   x) { x = substr(t, 1, p); return gsub(/\n/, "", x) + 1 }
function save() { F_sd[fr] = sd; F_cmd[fr] = cmd; F_args[fr] = args; F_tok[fr] = tok; F_in[fr] = intok; F_dyn[fr] = dyn; F_want[fr] = want; F_kind[fr] = kind; F_pos[fr] = tpos }
function restore() { sd = F_sd[fr]; cmd = F_cmd[fr]; args = F_args[fr]; tok = F_tok[fr]; intok = F_in[fr]; dyn = F_dyn[fr]; want = F_want[fr]; kind = F_kind[fr]; tpos = F_pos[fr] }
function mark(p) { if (!intok) { intok = 1; tpos = p } }
function clear() { tok = ""; intok = 0; dyn = 0 }
function endseek() { clear(); if (fr > 0) { fr--; if (fr > 0) restore() } }
function inseek() { return fr > 0 && length(st) == sd }
# endtok: one shell word of a jq command ended; the first word that is not an option or an option
# value is the program (literal: @@JQ; built from expansions: @@DYN), and ends the command scan.
function endtok() {
  if (!intok) return
  if (want == "name") { args = args (args == "" ? "" : " ") kind ":" tok; want = "value" }
  else if (want == "value") want = ""
  else if (!dyn && tok ~ /^--(arg|argjson|slurpfile|rawfile)$/) { want = "name"; kind = substr(tok, 3) }
  else if (!dyn && tok == "--indent") want = "value"
  else if (!dyn && tok ~ /^-/) { }
  else {
    if (dyn) printf "@@DYN %d %s\036", lineof(tpos), cmd
    else printf "@@JQ %d %s %s\n%s\036", lineof(tpos), cmd, (args == "" ? "-" : args), tok
    endseek(); return
  }
  clear()
}
# cmdpos: the word at i starts a simple command (after a newline, ( | ; & { or a reserved word).
function cmdpos(i,   j, c, w) {
  j = i - 1
  while (j >= 1 && substr(t, j, 1) ~ /[ \t]/) j--
  if (j < 1) return 1
  c = substr(t, j, 1)
  if (c ~ /[\n(|;&{]/) return 1
  w = ""
  while (j >= 1 && substr(t, j, 1) ~ /[A-Za-z!]/) { w = substr(t, j, 1) w; j-- }
  if (j >= 1 && substr(t, j, 1) !~ /[ \t\n(|;&{]/) return 0
  return w ~ /^(!|if|then|do|else|elif|while|until)$/
}
END {
  n = length(t); i = 1; st = "C"; fr = 0
  while (i <= n) {
    c = substr(t, i, 1); s = substr(st, length(st), 1)
    if (s == "D") {
      if (c == "\\") { i += 2; continue }
      if (c == "\"") { pop(); i++; continue }
      if (c == "$" && substr(t, i + 1, 1) == "(") { push("C"); i += 2; continue }
      i++; continue
    }
    base = inseek()
    if (c == "\\") {
      if (base) { if (substr(t, i + 1, 1) == "\n") endtok(); else { mark(i); tok = tok substr(t, i + 1, 1) } }
      i += 2; continue
    }
    if (c == "$" && substr(t, i + 1, 1) == "'") {
      j = i + 2
      while (j <= n && substr(t, j, 1) != "'") { if (substr(t, j, 1) == "\\") j++; j++ }
      if (base) { mark(i); dyn = 1 }
      i = j + 1; continue
    }
    if (c == "'") {
      j = index(substr(t, i + 1), "'"); if (j == 0) j = n - i
      if (base) { mark(i); tok = tok substr(t, i + 1, j - 1) }
      i += j + 1; continue
    }
    if (c == "\"") { if (base) { mark(i); dyn = 1 }; push("D"); i++; continue }
    if (c == "$" && substr(t, i + 1, 1) == "(") { if (base) { mark(i); dyn = 1 }; push("C"); i += 2; continue }
    if (c == "$" && base) { mark(i); dyn = 1; tok = tok c; i++; continue }
    if (c == "(") { push("C"); i++; continue }
    if (c == ")") {
      if (base) { endtok(); if (inseek()) endseek() }
      pop(); i++; continue
    }
    p = (i == 1) ? "\n" : substr(t, i - 1, 1)
    if (c == "#" && p ~ /[ \t\n;(]/) {
      j = index(substr(t, i), "\n"); if (base) { endtok(); if (inseek()) endseek() }
      i += (j ? j - 1 : n); continue
    }
    if (c == "<" && substr(t, i, 2) == "<<" && substr(t, i + 2, 1) != "<" && !base) {
      rest = substr(t, i + 2)
      if (match(rest, /^-?[ \t]*['"]?[A-Za-z_]+['"]?/)) {
        d = substr(rest, 1, RLENGTH); gsub(/[-'" \t]/, "", d)
        k = index(substr(t, i), "\n" d "\n"); if (k) { i += k + length(d); continue }
      }
    }
    if (base) {
      if (c == " " || c == "\t") { endtok(); i++; continue }
      if (c ~ /[<>]/ && !dyn && tok ~ /^[0-9]*$/) clear()
      if (c ~ /[\n|;&<>]/) { endtok(); if (inseek()) endseek(); i++; continue }
      mark(i); tok = tok c; i++; continue
    }
    if (p ~ /[ \t\n(|;&{]/) {
      w = ""
      if (substr(t, i, 3) ~ /^jq[ \t]$/) w = "jq"; else if (substr(t, i, 7) ~ /^aws_jq[ \t]$/) w = "aws_jq"
      if (w != "" && cmdpos(i)) {
        if (fr > 0) save()
        fr++; sd = length(st); cmd = w; args = ""; clear(); want = ""; kind = ""
        i += length(w); continue
      }
    }
    i++
  }
}
