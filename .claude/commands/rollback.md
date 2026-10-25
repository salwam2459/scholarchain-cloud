---
description: Roll a ScholarChain environment back to the previous recorded release, outside an active deployment, through incident-responder.
argument-hint: <environment> <reason-or-incident-id>
---

# /rollback

Responsible agent: `incident-responder` (lifecycle stage L19). A rollback that happens inside an
active `/deploy` run belongs to `deploy-engineer` and is not started with this command.

Arguments: `$ARGUMENTS`, in order: environment, then the reason or an existing incident ID.

## Gates

1. The environment is an approved environment with at least two release records under `releases/**`.
2. The target is the **immediately previous** recorded release. Any other target requires a new
   human approval.
3. The human confirms the rollback in this session. The script invocation is also
   permission-prompted.

## Autonomous actions allowed (nothing else)

- Read-only diagnosis: logs, metrics, traces, `git log`, release records, read-only AWS inspection.
- `bash scripts/rollback.sh <env> <previous-release-id>`.
- `bash scripts/smoke-test.sh <env>` to verify.
- Writing `docs/incidents/INC-<yyyymmdd>-<nn>.md`.

## Never autonomous (return BLOCKED-ON human)

Data rollback or deletion, schema or index changes, Terraform changes or applies, IAM or security
changes, capacity increases, rollback further than one release, and anything touching
`scripts/cleanup.sh`.

## Work order to send to incident-responder

```text
Use the incident-responder agent to roll environment <env> back to the previous recorded release
because <reason>. Diagnose read-only first, confirm the previous release ID from releases/**,
run scripts/rollback.sh <env> <previous-release-id>, verify with scripts/smoke-test.sh <env>,
and write the incident report. Escalate anything outside the allowed actions. Return the standard report contract.
```
