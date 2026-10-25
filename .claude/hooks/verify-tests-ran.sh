#!/usr/bin/env bash
# verify-tests-ran.sh - Stop and SubagentStop hook.
#
# Refuses to let a session or subagent finish while uncommitted source changes are newer than the
# repository test marker .claude/.last-test-run (written only by 'sbt check' -> markTestRun after
# tests pass). Floor invariant: a session cannot end as "done" with untested source changes.
#
# "Source" means uncommitted (modified, added, untracked, or deleted) files matching
#   *.scala *.sbt *.sc *.java, project/build.properties, .scalafmt.conf
# outside target/, .bsp/, .metals/, .bloop/ directories. Committed, clean trees never block.
# Deleted sources count as changed when their parent directory is newer than the marker.
#
# Honest non-completion is allowed to stop: when the final message reports
# "STATUS: FAILED" or "STATUS: BLOCKED-ON", the agent is not claiming done, so the hook does not
# trap it in a loop. The orchestrator and human see the failure in the report.
set -u
# shellcheck source=hook-lib.sh
. "$(dirname "$0")/hook-lib.sh"

input=$(cat)
last=$(printf '%s' "$input" | hl_json_get last_assistant_message 2>/dev/null)
if printf '%s' "$last" | grep -Eq '^[[:space:]*_`]*STATUS:[[:space:]*_`]*(FAILED|BLOCKED-ON)'; then
  exit 0
fi
root=$(hl_project_dir)
cd "$root" 2>/dev/null || exit 0
git rev-parse --is-inside-work-tree >/dev/null 2>&1 || exit 0
marker=".claude/.last-test-run"

is_source() {
  case "$1" in
    */target/*|target/*|*/.bsp/*|.bsp/*|*/.metals/*|.metals/*|*/.bloop/*|.bloop/*) return 1 ;;
    *.scala|*.sbt|*.sc|*.java|project/build.properties|.scalafmt.conf) return 0 ;;
  esac
  return 1
}

stale=()
while IFS= read -r line; do
  [ -n "$line" ] || continue
  st="${line:0:2}"; f="${line:3}"
  case "$f" in *" -> "*) f="${f##* -> }" ;; esac
  f="${f%\"}"; f="${f#\"}"
  is_source "$f" || continue
  if [ -e "$f" ]; then
    if [ ! -f "$marker" ] || [ "$f" -nt "$marker" ]; then stale+=("$f"); fi
  else
    d=$(dirname "$f")
    while [ ! -d "$d" ] && [ "$d" != "." ]; do d=$(dirname "$d"); done
    if [ ! -f "$marker" ] || [ "$d" -nt "$marker" ]; then stale+=("$f (deleted, status $st)"); fi
  fi
done < <(git status --porcelain=v1 --untracked-files=all 2>/dev/null)

[ "${#stale[@]}" -eq 0 ] && exit 0

{
  echo "BLOCKED by verify-tests-ran [TESTS-STALE]"
  if [ -f "$marker" ]; then
    echo "These source changes are newer than the last passing test run ($marker):"
  else
    echo "There are uncommitted source changes and no passing test run recorded ($marker is missing):"
  fi
  printf '  %s\n' "${stale[@]:0:25}"
  [ "${#stale[@]}" -gt 25 ] && echo "  ... and $(( ${#stale[@]} - 25 )) more"
  echo "Required action: run 'sbt check' from the repository root and observe it pass (it updates the marker)."
  echo "If tests fail and you cannot fix them in your own files, end with a report whose first line is"
  echo "'STATUS: FAILED' or 'STATUS: BLOCKED-ON' and include the failing output. Never claim COMPLETE."
  echo "Never create or touch the marker by hand; that is blocked and is an integrity violation."
} >&2
exit 2
