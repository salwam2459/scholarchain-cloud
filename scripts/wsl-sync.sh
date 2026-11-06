#!/usr/bin/env bash
# wsl-sync.sh - mirror the Windows checkout into a Linux folder in WSL for Hadoop runtime tests.
#
# Owner: infra-engineer (scripts/**). Phase 4, chunk A blocker 3.
# Context: Hadoop runtime tests run in WSL Ubuntu (JDK 17) against a Linux mirror of the Windows
# checkout (Project scope decision 5 in docs/agent-runs/phase-04/prompt.md). The rsync command,
# its include and exclude list, and its --delete semantics were designed by build-engineer and
# approved by the human. This script runs exactly that rsync and adds only path resolution,
# safety refusals, a dry-run switch, a timeout, and --stats (counts only, no file names).
#
# CALLERS (detected automatically):
#   1. Git Bash on Windows: the script resolves the Windows checkout, converts the paths with
#      wslpath inside the distro, and re-runs itself inside WSL with
#      'wsl.exe [-d <distro>] --exec bash <script> --in-wsl ...'. --exec runs bash directly
#      (no Linux login shell reparses the arguments). MSYS path conversion is disabled for that
#      call so Linux paths reach WSL unchanged.
#   2. Directly inside WSL (WSL_DISTRO_NAME set, or "microsoft" in the kernel release): the rsync
#      runs in place. --distro is ignored there; the current distro is reported.
#   Any other host (plain Linux, macOS) is refused: the mirror exists only for the WSL setup.
#
# USAGE: see usage() below, or run 'bash scripts/wsl-sync.sh --help'.
#
# CONFIGURATION (arguments win over environment variables; nothing user-specific is hardcoded):
#   --src PATH     | SCHOLARCHAIN_WSL_SRC    Source checkout. Default: the repository that contains
#                                           this script. Windows (C:/..., C:\...), MSYS (/c/...),
#                                           and WSL (/mnt/c/...) forms are accepted.
#   --dest PATH    | SCHOLARCHAIN_WSL_DEST   Linux mirror (absolute WSL path).
#                                           Default: $HOME/src/scholarchain-cloud inside WSL.
#   --distro NAME  | SCHOLARCHAIN_WSL_DISTRO WSL distro (Git Bash caller only).
#                                           Default: the WSL default distro.
#   SCHOLARCHAIN_WSL_SYNC_TIMEOUT            Seconds before rsync (and the wsl.exe hop) is killed.
#                                           Default: 1800.
#   --dry-run                                rsync -n: report what would change, write nothing.
#
# SAFETY (--delete must only ever touch the mirror folder):
#   - set -euo pipefail, no prompts, bounded by timeout.
#   - Refuses a destination that is empty, relative, "/", $HOME itself, outside $HOME, inside the
#     source checkout, or an ancestor of the source checkout.
#   - Refuses an existing, non-empty destination that does not look like an earlier mirror
#     (no build.sbt), so a mistyped --dest never deletes an unrelated folder.
#   - Refuses a source that does not look like this repository (build.sbt, modules/, project/).
#   - Never reads, prints, or copies .env files (the approved excludes; output is --stats counts
#     only). Makes no AWS call. Creates nothing in --dry-run mode.
#
# KNOWN LIMIT (recorded by human decision on 2026-11-05):
#   .claude/hooks/guard-dangerous.sh flags any inline command whose text contains
#   --exclude='.env' as [SECRET-READ]. That is a false positive: the patterns EXCLUDE env files
#   and read nothing. The approved sync therefore runs only through this script
#   ('bash scripts/wsl-sync.sh'); the guard is unchanged by human decision on 2026-11-05.
#
# EXECUTORS: this script is not listed in docs/agents.md section 6. guard-dangerous.sh enforces
#   executors only for scripts listed there, so it does not block any agent from running this
#   script; .claude/settings.json has no rule for it, so the normal permission prompt applies.
#   Listing it in section 6 is a factory-engineer amendment with human ratification.
#
# Step markers: every step prints '==> [wsl-sync] <STEP>' for grep.
# Exit codes: 0 success, 2 usage error or safety refusal, other values come from rsync, wsl.exe,
# or timeout (124).
set -euo pipefail

readonly TAG='[wsl-sync]'
readonly DEFAULT_DEST_REL='src/scholarchain-cloud'

step() { printf '==> %s %s\n' "$TAG" "$*"; }
die() { printf '==> %s REFUSED: %s\n' "$TAG" "$*" >&2; exit 2; }

usage() {
  cat <<'EOF'
Usage: bash scripts/wsl-sync.sh [--dry-run] [--src PATH] [--dest PATH] [--distro NAME]
       bash scripts/wsl-sync.sh --help

Mirror the Windows checkout into a Linux folder inside WSL with the approved rsync
(rsync -rt --delete --chmod=D755,F644 plus the approved include/exclude list).
Works from Git Bash on Windows (re-runs itself through wsl.exe) and directly inside WSL.

Options:
  --dry-run       Run rsync -n: print what would change, write nothing.
  --src PATH      Source checkout (env SCHOLARCHAIN_WSL_SRC).
                  Default: the repository containing this script.
  --dest PATH     Absolute WSL path of the mirror (env SCHOLARCHAIN_WSL_DEST).
                  Default: $HOME/src/scholarchain-cloud inside WSL. Must be inside $HOME.
  --distro NAME   WSL distro, Git Bash caller only (env SCHOLARCHAIN_WSL_DISTRO).
                  Default: the WSL default distro.
  -h, --help      Print this text.

Environment:
  SCHOLARCHAIN_WSL_SYNC_TIMEOUT   Timeout in seconds (default 1800).

Refuses: empty, relative, "/", $HOME, outside-$HOME, or source-overlapping destinations;
an existing non-empty destination without build.sbt; a source without build.sbt, modules/,
and project/. Never copies .env files and makes no AWS call.
EOF
}

# ------------------------------------------------------------------ arguments
src="${SCHOLARCHAIN_WSL_SRC:-}"
dest="${SCHOLARCHAIN_WSL_DEST:-}"
distro="${SCHOLARCHAIN_WSL_DISTRO:-}"
timeout_s="${SCHOLARCHAIN_WSL_SYNC_TIMEOUT:-1800}"
dry_run=0
in_wsl_flag=0

need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || die "option $1 needs a non-empty value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) dry_run=1; shift ;;
    --src) need_value "$@"; src="$2"; shift 2 ;;
    --dest) need_value "$@"; dest="$2"; shift 2 ;;
    --distro) need_value "$@"; distro="$2"; shift 2 ;;
    --in-wsl) in_wsl_flag=1; shift ;;   # internal: set by the Git Bash hop
    -h|--help) usage; exit 0 ;;
    *) usage >&2; die "unknown argument: $1" ;;
  esac
done
[[ "$timeout_s" =~ ^[1-9][0-9]*$ ]] || die "SCHOLARCHAIN_WSL_SYNC_TIMEOUT must be a positive integer of seconds"

script_path="${BASH_SOURCE[0]}"
script_dir="$(cd "$(dirname "$script_path")" && pwd)"

# ------------------------------------------------------------------ caller detection
detect_caller() {
  if [ -n "${WSL_DISTRO_NAME:-}" ]; then echo wsl; return; fi
  if [ -r /proc/sys/kernel/osrelease ] && grep -qi microsoft /proc/sys/kernel/osrelease; then echo wsl; return; fi
  case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) echo gitbash ;;
    *) echo other ;;
  esac
}
caller="$(detect_caller)"
if [ "$in_wsl_flag" = 1 ] && [ "$caller" != wsl ]; then die "--in-wsl given but this shell is not inside WSL"; fi

looks_like_repo() { [ -f "$1/build.sbt" ] && [ -d "$1/modules" ] && [ -d "$1/project" ]; }

# ------------------------------------------------------------------ Git Bash on Windows: hop into WSL
if [ "$caller" = gitbash ]; then
  step "CALLER git-bash"
  command -v wsl.exe >/dev/null 2>&1 || die "wsl.exe not found on PATH"
  command -v cygpath >/dev/null 2>&1 || die "cygpath not found (expected in Git Bash)"
  command -v timeout >/dev/null 2>&1 || die "timeout not found (expected in Git Bash coreutils)"

  [ -n "$src" ] || src="$(cd "$script_dir/.." && pwd)"
  src_win="$(cygpath -m "$src")"
  looks_like_repo "$src_win" || die "source '$src_win' does not look like this repository (needs build.sbt, modules/, project/)"
  self_win="$(cygpath -m "$script_dir/$(basename "$script_path")")"

  distro_args=()
  [ -n "$distro" ] && distro_args=(-d "$distro")
  # Linux paths must reach wsl.exe unchanged: disable MSYS argument conversion for these calls.
  wsl_run() { MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*' timeout "$timeout_s" wsl.exe "${distro_args[@]}" --exec "$@"; }

  step "RESOLVE windows-paths"
  printf '    source (windows): %s\n' "$src_win"
  printf '    distro:           %s\n' "${distro:-<WSL default distro>}"
  printf '    destination:      %s\n' "${dest:-<default, resolved inside WSL>}"

  # wsl.exe writes its own errors in UTF-16, so strip NUL bytes as well as carriage returns.
  src_wsl="$(wsl_run wslpath -a -u "$src_win" | tr -d '\r\000')" || die "wslpath could not convert '$src_win' (is the distro name right?)"
  self_wsl="$(wsl_run wslpath -a -u "$self_win" | tr -d '\r\000')" || die "wslpath could not convert '$self_win'"
  [ -n "$src_wsl" ] && [ -n "$self_wsl" ] || die "wslpath returned an empty path"

  hop_args=(--in-wsl --src "$src_wsl")
  [ -n "$dest" ] && hop_args+=(--dest "$dest")
  [ "$dry_run" = 1 ] && hop_args+=(--dry-run)
  step "HOP wsl.exe ${distro_args[*]:-} --exec bash $self_wsl ${hop_args[*]}"
  set +e
  SCHOLARCHAIN_WSL_SYNC_TIMEOUT="$timeout_s" wsl_run bash "$self_wsl" "${hop_args[@]}"
  rc=$?
  set -e
  if [ "$rc" -eq 0 ]; then step "DONE rc=0"; else printf '==> %s FAILED rc=%s\n' "$TAG" "$rc" >&2; fi
  exit "$rc"
fi

if [ "$caller" != wsl ]; then
  die "unsupported host '$(uname -s)': run from Git Bash on Windows or inside WSL"
fi

# ------------------------------------------------------------------ inside WSL: resolve and check
step "CALLER wsl distro=${WSL_DISTRO_NAME:-unknown}"
[ -n "$distro" ] && [ "$in_wsl_flag" = 0 ] && step "NOTE --distro '$distro' ignored inside WSL"
for tool in rsync realpath timeout; do
  command -v "$tool" >/dev/null 2>&1 || die "'$tool' is not installed in this distro"
done

[ -n "${HOME:-}" ] || die "HOME is not set"
home_res="$(realpath -e -- "$HOME")" || die "HOME '$HOME' does not exist"
[ "$home_res" != "/" ] || die "HOME resolves to '/'"

# Source: default is the repository containing this script; Windows forms go through wslpath.
[ -n "$src" ] || src="$script_dir/.."
if [[ "$src" =~ ^[A-Za-z]:[\\/] ]]; then
  command -v wslpath >/dev/null 2>&1 || die "wslpath not available to convert '$src'"
  src="$(wslpath -a -u "$src")"
fi
src_res="$(realpath -e -- "$src")" || die "source '$src' does not exist"
[ -d "$src_res" ] || die "source '$src_res' is not a directory"
looks_like_repo "$src_res" || die "source '$src_res' does not look like this repository (needs build.sbt, modules/, project/)"

# Destination: absolute, strictly inside HOME, no overlap with the source in either direction.
[ -n "$dest" ] || dest="$home_res/$DEFAULT_DEST_REL"
case "$dest" in
  /*) ;;
  *) die "destination '$dest' must be an absolute WSL path (a '~' is not expanded here)" ;;
esac
dest_res="$(realpath -m -- "$dest")"
[ -n "$dest_res" ] || die "destination resolved to an empty path"
[ "$dest_res" != "/" ] || die "destination is '/'"
[ "$dest_res" != "$home_res" ] || die "destination is HOME itself ($home_res)"
case "$dest_res/" in
  "$home_res/"*) ;;
  *) die "destination '$dest_res' is outside HOME ($home_res)" ;;
esac
case "$dest_res/" in
  "$src_res/"*) die "destination '$dest_res' is inside the source checkout '$src_res'" ;;
esac
case "$src_res/" in
  "$dest_res/"*) die "destination '$dest_res' contains the source checkout '$src_res'" ;;
esac
if [ -e "$dest_res" ]; then
  [ -d "$dest_res" ] || die "destination '$dest_res' exists and is not a directory"
  if [ -n "$(ls -A -- "$dest_res")" ] && [ ! -f "$dest_res/build.sbt" ]; then
    die "destination '$dest_res' is non-empty and has no build.sbt; it does not look like an earlier mirror"
  fi
fi

step "RESOLVE"
printf '    caller:      %s\n' "$([ "$in_wsl_flag" = 1 ] && echo 'git-bash via wsl.exe' || echo 'wsl')"
printf '    distro:      %s\n' "${WSL_DISTRO_NAME:-unknown}"
printf '    source:      %s/\n' "$src_res"
printf '    destination: %s/\n' "$dest_res"
printf '    mode:        %s\n' "$([ "$dry_run" = 1 ] && echo 'dry-run (rsync -n, nothing written)' || echo 'sync')"
printf '    timeout:     %ss\n' "$timeout_s"

# ------------------------------------------------------------------ rsync (approved flags and filters)
# The include must stay before the .env excludes: rsync applies the first matching rule.
rsync_args=(
  -rt --delete --chmod=D755,F644
  --include='.env.example' --exclude='.env' --exclude='.env.*' --exclude='.envrc'
  --exclude='.git/' --exclude='target/' --exclude='.sbt/' --exclude='.bsp/' --exclude='.bloop/'
  --exclude='.metals/' --exclude='.idea/' --exclude='.vscode/'
  --exclude='.claude/.last-test-run' --exclude='.claude/settings.local.json'
  --exclude='datasets/raw/' --exclude='datasets/downloads/' --exclude='datasets/cache/'
  --exclude='.terraform/' --exclude='*.tfstate*'
  --stats
)
if [ "$dry_run" = 1 ]; then
  rsync_args=(-n "${rsync_args[@]}")
else
  mkdir -p -- "$(dirname -- "$dest_res")"
fi

step "RSYNC start"
set +e
timeout "$timeout_s" rsync "${rsync_args[@]}" "$src_res/" "$dest_res/"
rc=$?
set -e
if [ "$rc" -ne 0 ]; then
  printf '==> %s FAILED rsync rc=%s\n' "$TAG" "$rc" >&2
  exit "$rc"
fi
step "RSYNC done rc=0 dry_run=$dry_run"
