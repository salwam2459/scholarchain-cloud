#!/usr/bin/env bash
# check.sh - AWS-free static checks of the infrastructure and scripts.
#
# Owner: infra-engineer (scripts/**). Executors: infra-engineer, deploy-engineer, test-engineer,
#   documentation-engineer (docs/agents.md section 6, permission allow).
#
# CHECKS (each tool that is not installed is reported as SKIPPED, never as passed)
#   terraform fmt -check -recursive infra/terraform
#   terraform init -backend=false + validate for every environment root and the bootstrap root
#     (no backend, no credentials, no plan). Every module is validated through modules/stack,
#     which each environment composes, so child modules get no lock file of their own.
#   bash -n on every *.sh under scripts/ and infra/
#   ShellCheck on the same files, when installed
#   tfsec on infra/terraform, when installed (findings are printed; --strict makes them fatal)
#   --with-sbt also runs 'sbt -batch check' (the repository definition of done)
# NEVER: contact AWS, read a backend, plan, apply, or modify a tracked file. 'terraform init'
#   writes only the ignored .terraform/ directories; the committed lock files are read-only
#   (-lockfile=readonly).
#
# USAGE: bash scripts/check.sh [--with-sbt] [--strict] [--skip-terraform-init]
# Exit codes: 0 every executed check passed; 1 a check failed; 2 usage error.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[check]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

with_sbt=0
strict=0
skip_init=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --with-sbt) with_sbt=1; shift ;;
    --strict) strict=1; shift ;;
    --skip-terraform-init) skip_init=1; shift ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done

failed=()
skipped=()
have() { command -v "$1" >/dev/null 2>&1; }

mapfile -t shell_files < <(cd "$SC_REPO_ROOT" && find scripts infra -type f -name '*.sh' | LC_ALL=C sort)

dc_step BASH-SYNTAX
for f in "${shell_files[@]}"; do
  if bash -n "$SC_REPO_ROOT/$f"; then sc_note "ok   $f"; else failed+=("bash -n $f"); fi
done
dc_ok "BASH-SYNTAX files=${#shell_files[@]}"

dc_step SHELLCHECK
if have shellcheck; then
  if (cd "$SC_REPO_ROOT" && shellcheck -x -S warning "${shell_files[@]}"); then dc_ok SHELLCHECK; else failed+=(shellcheck); fi
else
  skipped+=(shellcheck)
  sc_note "SKIPPED: shellcheck is not installed"
fi

if have terraform; then
  dc_step TERRAFORM-FMT
  if terraform -chdir="$DC_TF_ROOT" fmt -check -recursive -no-color; then dc_ok TERRAFORM-FMT; else failed+=("terraform fmt"); fi

  dc_step TERRAFORM-VALIDATE
  roots=()
  while IFS= read -r d; do roots+=("$d"); done < <(cd "$DC_TF_ROOT" && find environments bootstrap -mindepth 1 -maxdepth 1 -type d | LC_ALL=C sort)
  for d in "${roots[@]}"; do
    if [ "$skip_init" = 0 ]; then
      if ! TF_IN_AUTOMATION=1 timeout 900 terraform -chdir="$DC_TF_ROOT/$d" init -backend=false -input=false -no-color -lockfile=readonly > /dev/null; then
        failed+=("terraform init $d")
        continue
      fi
    fi
    if TF_IN_AUTOMATION=1 timeout 300 terraform -chdir="$DC_TF_ROOT/$d" validate -no-color; then sc_note "ok   $d"; else failed+=("terraform validate $d"); fi
  done
  dc_ok "TERRAFORM-VALIDATE roots=${#roots[@]}"
else
  skipped+=(terraform)
  sc_note "SKIPPED: terraform is not installed"
fi

dc_step SECURITY-SCAN
if have tfsec; then
  # tfsec 1.28 cannot parse 'import' blocks, so environments/course (imports.tf) is scanned through
  # the modules it composes; prod composes the same stack module.
  scan_ok=1
  for d in modules environments/prod bootstrap/state-backend; do
    tfsec "$DC_TF_ROOT/$d" --no-color --concise-output --exclude-downloaded-modules || scan_ok=0
  done
  if [ "$scan_ok" = 1 ]; then
    dc_ok SECURITY-SCAN
  elif [ "$strict" = 1 ]; then
    failed+=(tfsec)
  else
    sc_warn "tfsec reported findings (see above); review each against the README justifications (--strict makes them fatal)"
  fi
else
  skipped+=(tfsec)
  sc_note "SKIPPED: tfsec is not installed"
fi

if [ "$with_sbt" = 1 ]; then
  dc_step SBT-CHECK
  if have sbt && (cd "$SC_REPO_ROOT" && sbt -batch check); then dc_ok SBT-CHECK; else failed+=("sbt check"); fi
fi

status=PASSED
[ "${#failed[@]}" = 0 ] || status=FAILED
for f in "${failed[@]}"; do printf '::fail:: %s %s\n' "$SC_TAG" "$f"; done
printf 'DONE status=%s failed=%s skipped=%s\n' "$status" "${#failed[@]}" "${skipped[*]:-none}"
[ "${#failed[@]}" = 0 ]
