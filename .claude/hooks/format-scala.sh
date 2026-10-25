#!/usr/bin/env bash
# format-scala.sh - PostToolUse formatter for Scala writes (Edit, Write, MultiEdit).
#
# Behavior (floor invariant: keeps running on every edit with the same scope):
#   * Exits 0 silently when the written file is not *.scala, *.sbt, or *.sc, or no longer exists.
#   * Exits 0 with a note when .scalafmt.conf does not exist yet (before Phase 2).
#   * Formats the single written file with the scalafmt CLI (or coursier-launched scalafmt), using the
#     repository .scalafmt.conf, so formatting is identical to 'sbt fmt' / 'sbt check'.
#   * Exits 2 (message shown to the agent) when scalafmt rejects the file, for example a parse error.
#   * Exits 0 with a warning when no scalafmt launcher is installed; 'sbt check' still enforces the
#     format check, so unformatted code cannot pass the definition of done.
set -u
# shellcheck source=hook-lib.sh
. "$(dirname "$0")/hook-lib.sh"

input=$(cat)
path=$(printf '%s' "$input" | hl_json_get tool_input.file_path) || exit 0
case "$path" in
  *.scala|*.sbt|*.sc) ;;
  *) exit 0 ;;
esac
[ -f "$path" ] || exit 0
root=$(hl_project_dir)
conf="$root/.scalafmt.conf"
if [ ! -f "$conf" ]; then
  echo "format-scala: $conf not found yet (created by build-engineer in Phase 2); formatting skipped." >&2
  exit 0
fi

if command -v scalafmt >/dev/null 2>&1; then
  fmt=(scalafmt)
elif command -v cs >/dev/null 2>&1; then
  fmt=(cs launch scalafmt --)
elif command -v coursier >/dev/null 2>&1; then
  fmt=(coursier launch scalafmt --)
else
  echo "format-scala: no scalafmt launcher (scalafmt or coursier) on PATH; $path was not formatted." >&2
  echo "format-scala: install with 'cs install scalafmt'. 'sbt check' will still reject unformatted code." >&2
  exit 0
fi

if ! out=$("${fmt[@]}" --config "$conf" --non-interactive --quiet "$path" 2>&1); then
  {
    echo "format-scala: scalafmt failed on $path"
    printf '%s\n' "$out" | tail -n 20
    echo "Fix the syntax error in your own file, then re-run 'sbt check'."
  } >&2
  exit 2
fi
exit 0
