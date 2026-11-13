\# Phase 10 human gate



\## What I reviewed



I read the combined agent report, the first code review (APPROVE with three minor findings), repair-01, and the re-review (APPROVE, all three resolved, no new findings).



\## Decision



ACCEPTED.



The final code review verdict is APPROVE with no outstanding findings. sbt check passed clean after the last source change: 3,107 reported, 2,943 succeeded, 0 failed, 164 canceled by design. All five spec gate items pass, and all 10 required tests have a named test in RequiredBehaviorSpec. The end to end LifecycleSpec runs the real pipeline with fakes from query to a verified answer to every cited evidence item to explain.



\## Scope decisions accepted



1\. Authentication: a single API key in the X-Api-Key header on every /v1 route, stored only as a hash, compared in constant time, filled from Secrets Manager in deployment.

2\. No new AWS infrastructure for this phase. Existing QuerySession, EvidenceBundle, RunLedger and query audit tables reused.

3\. The async job path reuses QuerySession and EvidenceBundle for state.

4\. Neighbor cursor: an unkeyed hash of the request parameters, with bounds re-checked on every page.

5\. Explain score components: each evidence item's stored score, no breakdown.

6\. In-memory state across multiple copies accepted as known limit for a single instance deployment.

7\. Terraform and IAM for the EvidenceBundle table deferred to Phase 12.

8\. Pre-Phase-10 records returning 404 on evidence and explain accepted as known limit.

9\. Community node views, non-coauthorship neighbor edges, and the real AWS and LLM startup wiring, not built, accepted as known limits.

10\. A timed out call's background work continuing until storage's own deadline accepted as correct by design.

11\. Overload silently dropping the connection accepted as known limit for now.

12\. Repair: F1 (missing Retry-After on a CIRCUIT\_OPEN path), F2 (too-small cursor byte limit could break paging), F3 (hardcoded 429 Retry-After), all three fixed and re-reviewed APPROVE.



\## Known limits and remaining risk



1\. In-memory job state, idempotency records, circuit breakers and metrics do not survive across multiple running copies. Needs sticky routing or a durable store before any multi instance deployment.

2\. No Terraform or IAM yet for the EvidenceBundle table. Must be fixed in Phase 12 before deployment.

3\. Evidence and audit records written before Phase 10 have no pointer records and return 404 on the evidence and explain routes.

4\. Community node views and non-coauthorship neighbor edges are not built.

5\. No startup program wires real AWS clients or a production LLM client yet. Deferred to Phase 12 onward.

6\. Overload (handler pool and queue both full) drops the connection with no response and no trace ID. Needs a load shedding layer in front of the HTTP server if this ever matters at this project's scale.

7\. /readyz runs its downstream checks on every call without authentication, bounded only by a pool limit.

8\. The services test fake ignores paging when reading evidence pointers, tested only in storage's own tests.

9\. A stuck half-open trial on the workflow circuit keeps it half-open until the run returns.

10\. NeptuneGraphExploration relies on ServingSettings to validate that a run ID is well formed, rather than checking it itself.

11\. The in-memory graph port test fake only has the encode-time cursor check, not the startup floor.

12\. The 502-byte cursor floor only takes effect once a deployment actually builds the Neptune adapter, which nothing wires up yet.

13\. Phase 4 through 9 known limits carry over.



\## Settings a deployment must provide



\- server.host and server.port

\- graph.default-window

\- SCHOLARCHAIN\_API\_KEY, from Secrets Manager

\- graph-exploration.max-cursor-bytes, at least 502, higher for a larger max-depth or longer windows

\- query.capacity-retry-after-seconds

\- resilience.<dependency>.half-open-retry-after-millis, for each of the five dependencies



\## Manual changes



None beyond the decisions recorded above.



\## Remaining risk



No real AWS run and no real startup wiring exist yet for Phase 10. Deferred to Phase 12 onward, along with the EvidenceBundle Terraform and IAM.



\## Accepted commit hash



\## Accepted commit hash



52d4c52

