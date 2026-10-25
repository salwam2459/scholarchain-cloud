#!/usr/bin/env bash
# guard-ownership.sh - PreToolUse guard for Edit, Write, MultiEdit, and NotebookEdit.
#
# Enforces the one-writer map in docs/agents.md (parsed at run time, so there is no second copy):
#   * Inside a subagent (hook input carries agent_id), a write is allowed only when the subagent is
#     the owner of the path, or a listed writer of a controlled shared artifact.
#   * For every caller, including the orchestrator: no writes to the generated test marker, secret
#     files, Claude user settings, the course specification, human gate records (subagents), or
#     existing raw experiment results.
#   * The orchestrator remains subject to the permission rules in .claude/settings.json (constitutional
#     paths are "ask").
#
# CLI mode for validation and probes:  guard-ownership.sh --owner-of <path>
set -u
HOOK=guard-ownership
# shellcheck source=hook-lib.sh
. "$(dirname "$0")/hook-lib.sh"

if [ "${1:-}" = "--owner-of" ]; then
  hl_owner_of "$(hl_relpath "${2:?path required}")"; echo; exit 0
fi

input=$(cat)
mapfile -d '' -t F < <(printf '%s' "$input" | hl_json_fields tool_input.file_path tool_input.notebook_path agent_id agent_type)
if [ "${#F[@]}" -ne 4 ]; then
  hl_block "$HOOK" NO-PARSER "Cannot parse the hook input (no jq, python, or node available, or malformed JSON)." \
    "Install one JSON parser so ownership can be enforced; writes are blocked until then."
fi
path="${F[0]:-${F[1]}}"
[ -n "$path" ] || exit 0
agent_id="${F[2]}"; agent_type="${F[3]}"
rel=$(hl_relpath "$path")
lrel="${rel,,}"
base="${lrel##*/}"

# ---- Hard blocks for every caller.
case "$lrel" in
  .claude/.last-test-run)
    hl_block "$HOOK" TEST-MARKER-FORGERY "The test marker is written only by 'sbt check' (markTestRun) after tests pass." "Run 'sbt check'." ;;
  */.claude/settings.json|*/.claude/settings.local.json|*/.claude.json|*/.claude/agents/*|*/.claude/hooks/*|*/.claude/commands/*)
    hl_block "$HOOK" USER-CONFIG "Writing Claude Code configuration outside this repository is denied: $rel" \
      "Constitutional changes are made only to this repository's control plane by factory-engineer." ;;
  docs/course/*)
    hl_block "$HOOK" COURSE-SPEC "docs/course/** is the instructor-supplied specification and is read-only (owner: human)." ;;
esac
case "$base" in
  .env.example|.env.sample|.env.template) ;;
  .env|.env.*|.envrc|*.pem|*.key|*.p12|*.pfx|*.jks|id_rsa*|id_ed25519*|id_ecdsa*|credentials|credentials.json|*.tfstate|*.tfstate.*|.git-credentials|.netrc)
    hl_block "$HOOK" SECRET-FILE "Agents never create or modify secret, key, credential, or Terraform state files: $rel" \
      "Use .env.example with dummy values; real secrets live in AWS Secrets Manager." ;;
esac
case "$lrel" in
  experiments/*/raw/*)
    if [ -e "$(hl_project_dir)/$rel" ]; then
      hl_block "$HOOK" RAW-IMMUTABLE "Raw experiment results are immutable after collection: $rel" \
        "Write a new run directory instead; derived tables and plots go outside raw/."
    fi ;;
esac

# ---- Main thread (orchestrator): permission rules in settings.json apply from here on.
[ -n "$agent_id" ] || exit 0

case "$rel" in
  /*|[A-Za-z]:/*)
    # Outside the repository (for example a scratch directory). Secret and config paths were blocked above.
    exit 0 ;;
esac

owner=$(hl_owner_of "$rel")
case "$owner" in
  "$agent_type") exit 0 ;;
  shared:*)
    case ",${owner#shared:}," in *",$agent_type,"*) exit 0 ;; esac
    hl_block "$HOOK" NOT-A-SHARED-WRITER "$rel is a controlled shared artifact; writers: ${owner#shared:}. You are $agent_type." \
      "Return STATUS: BLOCKED-ON naming the correct writer." ;;
  human|generated)
    hl_block "$HOOK" NON-AGENT-PATH "$rel is $owner-owned (docs/agents.md section 3). Subagents never write it." \
      "Put the content in your final report; the orchestrator or human records it." ;;
  UNOWNED)
    hl_block "$HOOK" UNOWNED-PATH "$rel matches no ownership row in docs/agents.md." \
      "Return STATUS: BLOCKED-ON factory-engineer (ownership gap) and let the human decide the owner." ;;
  *)
    hl_block "$HOOK" FOREIGN-OWNER "$rel is owned by $owner. You are ${agent_type:-unknown}." \
      "Decline the edit and return STATUS: BLOCKED-ON with BLOCKED-ON OWNER: $owner." ;;
esac
