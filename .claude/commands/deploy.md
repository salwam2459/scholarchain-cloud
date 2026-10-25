---
description: Deploy an approved ScholarChain commit and Terraform plan to an approved environment through deploy-engineer.
argument-hint: <environment> <commit-sha> <plan-sha256> <path-to-human-gate.md>
---

# /deploy

Responsible agent: `deploy-engineer` (lifecycle stage L17). The orchestrator delegates. It does not
run the deployment itself.

Arguments: `$ARGUMENTS`, in order: environment, commit SHA, plan SHA-256, path to the human gate
record that approves this plan.

## Gates (the orchestrator checks all of them before delegating, and refuses if any fails)

1. All four arguments are present. The environment exists under `infra/terraform/environments/`.
2. The cited `human-gate.md` exists and contains this exact plan SHA-256, the target account,
   Region, cost bound, and an explicit approval statement written by the human.
3. `git status --porcelain` is empty and `git rev-parse HEAD` equals the commit SHA.
4. `.claude/.last-test-run` is newer than the last source change (`sbt check` passed on this commit).
5. `code-reviewer` returned APPROVE for the infrastructure and scripts at this commit.
6. No unexplained destroy or stateful replacement appears in the plan summary from `infra-engineer`.

## Work order to send to deploy-engineer

```text
Use the deploy-engineer agent to deploy commit <sha> with plan checksum <plan-sha256> to environment <env>.
Approval evidence: <path-to-human-gate.md> (quote the approval lines).
Run only: scripts/package.sh (if images are missing), scripts/deploy.sh <env> --plan-sha256 <plan-sha256>,
scripts/smoke-test.sh <env>, and scripts/archive-evidence.sh if required.
On smoke failure: collect evidence; run scripts/rollback.sh <env> <previous-release-id> only if the
approved rollback policy in the human gate allows it; otherwise stop with BLOCKED-ON human.
Do not edit any file except a new releases/<release-id>/ record. Return the standard report contract.
```

## After the agent returns

Present the report to the human verbatim. The human records the outcome under
`docs/agent-runs/phase-NN/`. Nothing is committed automatically.

Forbidden in this command: direct `terraform apply`, editing scripts or Terraform, deploying an
environment or commit other than the approved one, and `scripts/cleanup.sh`.
