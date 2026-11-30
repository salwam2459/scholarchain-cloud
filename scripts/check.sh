#!/usr/bin/env bash
# check.sh - AWS-free repository gates: constitution, configuration, hooks, scripts, experiment
# contract, Terraform, security scan, and the sbt definition of done.
#
# Owner: infra-engineer (scripts/**). Executors: infra-engineer, deploy-engineer, test-engineer,
#   documentation-engineer (docs/agents.md section 6, permission allow).
#
# GATES (in this order; every gate runs even after an earlier one failed, then the exit code is
# nonzero if ANY gate failed). A gate whose optional tool is not installed is reported SKIPPED,
# never passed; --require-all-tools turns every SKIPPED gate into a failure.
#   AGENT-CONSTITUTION   bash .claude/hooks/validate-agent-files.sh
#   JSON-CONFIG          jq parses .claude/settings.json, .mcp.json, and every JSON schema
#                        (*.schema.json and */schema/*.json, tracked or new)
#   HOOK-SYNTAX          bash -n on .claude/hooks/*.sh and .claude/hooks/tests/*.sh (never executed)
#   BASH-SYNTAX          bash -n on every *.sh under scripts/, infra/, experiments/
#   SHELLCHECK           shellcheck -x -S warning per file (optional tool). The findings accepted
#                        as cosmetic in the Phase 11 and 12 gates (scripts/) and the Phase 17
#                        stage 3 gate (experiments/) are excluded per file and code only
#                        (SC_ACCEPTED below); any other finding fails.
#   SCRIPTS-TESTS        bash scripts/tests/run-tests.sh: regression tests of the gate-record
#                        grammar, drift check, secret-name refusal, counters checks, and
#                        experiment-runner helpers (sources library copies in throwaway git
#                        repositories; executes no script under scripts/)
#   EXPERIMENT-CONTRACT  bash experiments/_contract/tests/run-tests.sh (contract and schema tests)
#   EXPERIMENT-MANIFESTS the static validator on every experiments/<id>/manifest.json
#   TERRAFORM-FMT        terraform fmt -check -recursive infra/terraform (optional tool)
#   TERRAFORM-VALIDATE   init -backend=false + validate for every environment and bootstrap root
#                        (no backend, no credentials, no plan; the committed lock files are
#                        read-only). Child modules are validated through modules/stack.
#   SECURITY-SCAN        tfsec (optional tool). Findings are printed; --strict makes them fatal
#                        (the accepted classes are justified in infra/terraform/README.md)
#   SBT-CHECK            sbt -batch check: scalafmt check, Test/compile, every module test, the
#                        AWS-free contract tests, then the test marker (the repository definition
#                        of done). Skipped only with --skip-sbt (reported SKIPPED).
# NEVER: contact AWS, read a backend or credentials, plan, apply, execute a hook, or modify a
#   tracked file. 'terraform init' writes only the ignored .terraform/ directories, and sbt writes
#   only target/ and the generated marker .claude/.last-test-run.
#
# PREREQUISITES: Linux or WSL (Git Bash has no jq), bash 4+, git, jq 1.6+, sha256sum, timeout;
#   optional terraform 1.17.x, shellcheck 0.8+, tfsec 1.28.x, sbt with a JDK (see scripts/README.md).
# USAGE: bash scripts/check.sh [--skip-sbt] [--strict] [--skip-terraform-init] [--require-all-tools]
#   (--with-sbt is accepted for compatibility; sbt now runs by default)
# Step markers: '::step:: [check] GATE', '::ok:: [check] GATE', '::fail:: [check] <gate detail>'.
# Final line: 'DONE status=PASSED|PASSED_WITH_SKIPS|FAILED failed=<n> skipped=<gates>'.
# Exit codes: 0 every executed gate passed; 1 a gate failed; 2 usage error or a required tool is
#   missing.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[check]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

with_sbt=1
strict=0
skip_init=0
require_all=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --with-sbt) with_sbt=1; shift ;;
    --skip-sbt) with_sbt=0; shift ;;
    --strict) strict=1; shift ;;
    --skip-terraform-init) skip_init=1; shift ;;
    --require-all-tools) require_all=1; shift ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done

[ "${BASH_VERSINFO[0]}" -ge 4 ] || sc_die "bash 4 or later is required"
dc_require_tools git jq sha256sum timeout find sort
jqv="$(jq --version 2>/dev/null || true)"
[[ "$jqv" =~ ^jq-1\.([0-9]+) ]] && [ "${BASH_REMATCH[1]}" -ge 6 ] || sc_die "jq 1.6 or later is required, found '$jqv'"

failed=()
skipped=()
have() { command -v "$1" >/dev/null 2>&1; }
skip() {
  skipped+=("$1")
  sc_note "SKIPPED: $2"
}
cd "$SC_REPO_ROOT"

# Findings accepted as cosmetic: file -> codes. The scripts/ entries come from the Phase 11 human
# gate (restated in the Phase 12 gate). The experiments/ entries come from the Phase 17 stage 3 gate
# (docs/agent-runs/phase-17/human-gate.md). Those seven files are bound by frozen experiment
# approvals (experiments/_eval/run.sh BIND-TOOLS; exp-b importScriptSha256), so they are not edited
# and their findings are accepted here instead. The four SC2100 hits in eval-reproducibility are
# false positives on run-ID strings.
# Only these codes are excluded, only in these files. Removing an entry is always safe.
# (The comma lists are shellcheck -e arguments, not array elements.)
# shellcheck disable=SC2054
declare -A SC_ACCEPTED=(
  [scripts/run-bounded-pipeline.sh]=SC2034
  [scripts/lib/pipeline-common.sh]=SC2034
  [scripts/run-embedding-ingestion.sh]=SC2128,SC2178
  [scripts/wsl-sync.sh]=SC2054
  [experiments/_eval/tests/test-run.sh]=SC2034
  [experiments/eval-er-gold/tools/test-tools.sh]=SC2115,SC2034
  [experiments/eval-factory-metrics/tools/test-tools.sh]=SC2034
  [experiments/eval-graph-correctness/tools/test-tools.sh]=SC2034
  [experiments/eval-perf-elasticity/tools/test-tools.sh]=SC2034
  [experiments/eval-reproducibility/tools/test-tools.sh]=SC2100,SC2034
  [experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh]=SC2034
)

# ------------------------------------------------------------------ constitution and configuration
dc_step AGENT-CONSTITUTION
if bash .claude/hooks/validate-agent-files.sh; then dc_ok AGENT-CONSTITUTION; else failed+=(agent-constitution); fi

dc_step JSON-CONFIG
json_files=(.claude/settings.json .mcp.json)
while IFS= read -r f; do json_files+=("$f"); done < <(
  git ls-files --cached --others --exclude-standard -- '*.schema.json' '*/schema/*.json' | LC_ALL=C sort -u
)
json_bad=0
for f in "${json_files[@]}"; do
  if [ ! -f "$f" ]; then
    sc_note "FAIL $f (missing)"
    json_bad=1
  elif jq -e 'type == "object"' "$f" > /dev/null 2>&1; then
    sc_note "ok   $f"
  else
    sc_note "FAIL $f (not one JSON object)"
    json_bad=1
  fi
done
if [ "$json_bad" = 0 ]; then dc_ok "JSON-CONFIG files=${#json_files[@]}"; else failed+=(json-config); fi

dc_step HOOK-SYNTAX
hook_bad=0
mapfile -t hook_files < <(find .claude/hooks -maxdepth 2 -type f -name '*.sh' | LC_ALL=C sort)
for f in "${hook_files[@]}"; do
  if bash -n "$f"; then sc_note "ok   $f"; else hook_bad=1; failed+=("bash -n $f"); fi
done
[ "$hook_bad" = 1 ] || dc_ok "HOOK-SYNTAX files=${#hook_files[@]}"

# ------------------------------------------------------------------ scripts
mapfile -t shell_files < <(find scripts infra experiments -type f -name '*.sh' 2>/dev/null | LC_ALL=C sort)

dc_step BASH-SYNTAX
syntax_bad=0
for f in "${shell_files[@]}"; do
  if bash -n "$f"; then sc_note "ok   $f"; else syntax_bad=1; failed+=("bash -n $f"); fi
done
[ "$syntax_bad" = 1 ] || dc_ok "BASH-SYNTAX files=${#shell_files[@]}"

dc_step SHELLCHECK
if have shellcheck; then
  sc_bad=0
  for f in "${shell_files[@]}"; do
    ex=()
    [ -z "${SC_ACCEPTED[$f]:-}" ] || ex=(-e "${SC_ACCEPTED[$f]}")
    if out="$(shellcheck -x -S warning -f gcc "${ex[@]}" "$f" 2>&1)"; then
      sc_note "ok   $f${SC_ACCEPTED[$f]:+ (accepted: ${SC_ACCEPTED[$f]})}"
    else
      sc_bad=1
      sc_note "FAIL $f"
      printf '%s\n' "$out" | sed 's/^/      /'
      failed+=("shellcheck $f")
    fi
  done
  [ "$sc_bad" = 1 ] || dc_ok "SHELLCHECK files=${#shell_files[@]}"
else
  skip shellcheck "shellcheck is not installed"
fi

dc_step SCRIPTS-TESTS
if [ -f scripts/tests/run-tests.sh ]; then
  if timeout 900 bash scripts/tests/run-tests.sh; then dc_ok SCRIPTS-TESTS; else failed+=(scripts-tests); fi
else
  failed+=("scripts-tests (scripts/tests/run-tests.sh missing)")
fi

# ------------------------------------------------------------------ experiment contract
dc_step EXPERIMENT-CONTRACT
if [ -f experiments/_contract/tests/run-tests.sh ]; then
  if timeout 1800 bash experiments/_contract/tests/run-tests.sh; then dc_ok EXPERIMENT-CONTRACT; else failed+=(experiment-contract); fi
else
  failed+=("experiment-contract (experiments/_contract/tests/run-tests.sh missing)")
fi

dc_step EXPERIMENT-MANIFESTS
manifests=()
while IFS= read -r f; do manifests+=("$f"); done < <(find experiments -mindepth 2 -maxdepth 2 -type f -name manifest.json ! -path 'experiments/_contract/*' | LC_ALL=C sort)
man_bad=0
for f in "${manifests[@]}"; do
  if bash experiments/_contract/validate-experiment-manifest.sh "$f"; then :; else man_bad=1; failed+=("manifest $f"); fi
done
[ "$man_bad" = 1 ] || dc_ok "EXPERIMENT-MANIFESTS manifests=${#manifests[@]}"

# ------------------------------------------------------------------ Terraform
if have terraform; then
  dc_step TERRAFORM-FMT
  if terraform -chdir="$DC_TF_ROOT" fmt -check -recursive -no-color; then dc_ok TERRAFORM-FMT; else failed+=("terraform fmt"); fi

  dc_step TERRAFORM-VALIDATE
  roots=()
  while IFS= read -r d; do roots+=("$d"); done < <(cd "$DC_TF_ROOT" && find environments bootstrap -mindepth 1 -maxdepth 1 -type d | LC_ALL=C sort)
  tf_bad=0
  for d in "${roots[@]}"; do
    if [ "$skip_init" = 0 ]; then
      if ! TF_IN_AUTOMATION=1 timeout 900 terraform -chdir="$DC_TF_ROOT/$d" init -backend=false -input=false -no-color -lockfile=readonly > /dev/null; then
        tf_bad=1
        failed+=("terraform init $d")
        continue
      fi
    fi
    if TF_IN_AUTOMATION=1 timeout 300 terraform -chdir="$DC_TF_ROOT/$d" validate -no-color; then sc_note "ok   $d"; else tf_bad=1; failed+=("terraform validate $d"); fi
  done
  [ "$tf_bad" = 1 ] || dc_ok "TERRAFORM-VALIDATE roots=${#roots[@]}"
else
  skip terraform "terraform is not installed (fmt and validate not run)"
fi

dc_step SECURITY-SCAN
if have tfsec; then
  # tfsec 1.28 cannot parse 'import' blocks, so environments/course (imports.tf) is scanned through
  # the modules it composes; prod composes the same stack module.
  scan_ok=1
  for d in modules environments/prod bootstrap/state-backend; do
    timeout 900 tfsec "$DC_TF_ROOT/$d" --no-color --concise-output --exclude-downloaded-modules || scan_ok=0
  done
  if [ "$scan_ok" = 1 ]; then
    dc_ok SECURITY-SCAN
  elif [ "$strict" = 1 ]; then
    failed+=(tfsec)
  else
    sc_warn "tfsec reported findings (see above); review each against the README justifications (--strict makes them fatal)"
  fi
else
  skip tfsec "tfsec is not installed"
fi

# ------------------------------------------------------------------ definition of done
dc_step SBT-CHECK
if [ "$with_sbt" = 0 ]; then
  skip sbt-check "--skip-sbt given: scalafmt check, Test/compile, sbt test, and contract tests NOT run"
elif have sbt; then
  if timeout --kill-after=60s 7200 sbt -batch check; then dc_ok SBT-CHECK; else failed+=("sbt check"); fi
else
  skip sbt-check "sbt is not installed"
fi

# ------------------------------------------------------------------ result
if [ "$require_all" = 1 ] && [ "${#skipped[@]}" -gt 0 ]; then
  for s in "${skipped[@]}"; do failed+=("skipped $s (--require-all-tools)"); done
fi
status=PASSED
[ "${#skipped[@]}" = 0 ] || status=PASSED_WITH_SKIPS
[ "${#failed[@]}" = 0 ] || status=FAILED
for f in "${failed[@]}"; do printf '::fail:: %s %s\n' "$SC_TAG" "$f"; done
printf 'DONE status=%s failed=%s skipped=%s\n' "$status" "${#failed[@]}" "${skipped[*]:-none}"
[ "${#failed[@]}" = 0 ]
