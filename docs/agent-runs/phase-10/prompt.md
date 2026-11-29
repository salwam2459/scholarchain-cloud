# Phase 10: prompts

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator on the human's explicit instruction ("fill phase 10 and 11 prompt.md ... from transcripts and git log only, each marked reconstructed"). The original file was never written. Source: Claude Code session transcript `0a1a4c29-800d-4812-a510-7499795614a9.jsonl`. Every human message in that session is reproduced verbatim and in order, with its transcript timestamp and line. Paste wrappers, command echoes, agent hand-backs and hook feedback are omitted. Nothing inside a message was changed.

---

## Prompt 1 (2026-11-13T03:01:06.811Z, transcript line 9)

Start Phase 10: expose the runtime through RESTful microservices, spec lines 1576 to 1659.

Use the service-engineer agent. Plan the work in these chunks and run them one after another without stopping, unless something is BLOCKED-ON or needs a decision only I can make:

Chunk A: Query API and Jobs API. POST /v1/query validates the request, creates a query ID and idempotency record, starts the synchronous or asynchronous Graph-RAG workflow, returns an answer or a job reference. GET /v1/jobs/{jobId} and GET /v1/jobs/{jobId}/result report state, timestamps, stage, errors and a result link.

Chunk B: Evidence API and Graph exploration API. GET /v1/evidence/{evidenceId} returns provenance, source record, source URI, graph path or text pointer, and compact supporting content. GET /v1/graph/nodes/{nodeId} and GET /v1/graph/nodes/{nodeId}/neighbors, bounded by depth, edge types, result count and timeout.

Chunk C: Explain and audit API, and the operations endpoints. GET /v1/explain/{queryId} returns QueryPlan, stages executed, prompt versions, model versions, evidence IDs, score components, counters and verification status, never hidden chain of thought. GET /healthz, GET /readyz, GET /metrics behind a config flag, since whether it's exposed depends on the Phase 14 deployment model, not decided yet.

Chunk D: the required HTTP behavior applied across every route: JSON request and response contracts, path based API versioning, request IDs and trace IDs, Idempotency-Key support for POST operations, pagination or cursoring for graph neighborhoods, timeouts, bounded retries and circuit breakers, a typed error model, no secrets or raw credentials in responses or logs, thin routes with application logic in services and ports.

Scope decisions:
1. Authentication and authorization: a simple API key checked against a configured value in a request header. This fits a course deployment at this scale, not OAuth or a managed identity service.
2. No new AWS infrastructure for this phase. Use the QuerySession, EvidenceBundle and RunLedger tables and the query audit table already built in Phases 7 and 9. A bounded live run against real AWS is deferred to Phase 12 onward, the same as earlier phases.
3. The async job path can reuse the existing QuerySession and EvidenceBundle tables for state, no new store needed.

Required tests: successful synchronous query, asynchronous query path, invalid JSON, unsupported query constraint, missing evidence, idempotent repeated request, timeout and downstream failure, unauthorized request, health and readiness distinction, full query to evidence lifecycle with fakes.

Add nothing beyond the spec. Run the chunks and the tests one after another without stopping, unless something is BLOCKED-ON or needs a decision only I can make. Do not start the review. Return one combined report with the route table, status code mapping, timeout policy, dependency graph, authentication method, and exact test counts, and tell me exactly what I must do next.

---

## Prompt 2 (2026-11-13T18:11:23.606Z, transcript line 117)

continue

---

## Prompt 3 (2026-11-13T20:48:34.654Z, transcript line 444)

Decisions on the six risks: risk 1 accepted as known limit, single instance deployment, revisit only if a later phase runs more than one copy. Risk 2 deferred to Phase 12, infra-engineer writes it there with everything else. Risk 3 accepted as known limit. Risk 4 accepted as known limits. Risk 5 accepted, correct by design. Risk 6 accepted as known limit for now.

Start the review. Send the whole Phase 10 diff to code-reviewer.

Also assemble agent-report.md the same way as the last few phases.

---

## Prompt 4 (2026-11-13T21:46:35.999Z, transcript line 505)

Decision: fix all three findings now, not as known limits. Two go to service-engineer (missing Retry-After on the CIRCUIT_OPEN path, hardcoded Retry-After for 429), one goes to storage-engineer (the cursor byte limit needs a startup time floor so a value like 256 can't silently break paging). Each needs a test and a passing sbt check. Record it as repair-01.md.

---

## Prompt 5 (2026-11-13T22:53:47.365Z, transcript line 589)

Decision: run the re-review. code-reviewer re-checks only the three fixes in repair-01.md.

---

## Prompt 6 (2026-11-13T23:08:23.656Z, transcript line 647)

what were the “unkeyed cursor” and “per-item explain scores” decisions
