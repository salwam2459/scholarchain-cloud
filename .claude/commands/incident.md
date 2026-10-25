---
description: Open a ScholarChain incident and route read-only diagnosis to incident-responder.
argument-hint: <environment> <symptom, alarm name, trace ID, or run ID>
---

# /incident

Responsible agent: `incident-responder` (lifecycle stage L19).

Arguments: `$ARGUMENTS`, in order: environment, then the observed symptom and any trace or run IDs.

## Gates

1. Diagnosis is read-only. No recovery action runs unless the human approves it in this session,
   and the action is one of those allowed for `/rollback`.
2. Incidents involving data integrity, security or secret exposure, IAM, or destructive recovery
   escalate to the human immediately (`BLOCKED-ON human`).
3. A suspected secret exposure starts with the human rotating the secret. The agent never prints
   or handles the value.

## Work order to send to incident-responder

```text
Use the incident-responder agent to diagnose: <symptom> in environment <env>.
Collect read-only evidence (logs, metrics, traces, DLQ depth, release records), state root-cause
hypotheses with supporting data, and write docs/incidents/INC-<yyyymmdd>-<nn>.md with: incident ID,
start/end time, detection source, user-visible impact, trace and run IDs, timeline, root cause,
recovery action (none unless approved), data-integrity assessment, follow-up owner, preventive
test or control. Route fixes to the owning agent; do not fix. Return the standard report contract.
```

## After the agent returns

The orchestrator routes each follow-up to its owner from `docs/agents.md`. Production fixes then go
through the normal phase gates (tests, `code-reviewer`, human).
