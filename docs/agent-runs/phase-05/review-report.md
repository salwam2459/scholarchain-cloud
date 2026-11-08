# Phase 5 review report

- Reviewer: code-reviewer, read only
- Scope: `modules/core` (normalization and resolution contracts), `modules/entity-resolution`, the hadoop move onto the core contracts, the gold folders, and the tests
- Verdict: REQUEST_CHANGES. One major finding, no critical findings.

## Gate checks

All six gate items held:

1. Exact ID conflicts do not silently merge. Different ORCIDs, DOIs or arXiv IDs give CONFLICT, a CONFLICT is never sent to the model, and the evaluation counts it as not merged.
2. The LLM can abstain. Abstain, an invalid response, a model-version mismatch and a failed call all give UNRESOLVED.
3. Evaluation examples are traceable to source records. `Trace.verify` stops with an error unless every pair traces to its decision, its J06 candidate, both works and both mentions. All 220 traced.
4. Gold labels are human reviewed. All 220 rows are labeled, and the labels are their own commit (940deab).
5. Precision and recall are reported separately: overall, per path and per stratum, under two treatments.
6. No leakage from labels into matching logic. Only the evaluation package reads labels, and `ErPolicySpec` enforces this. The weights, thresholds and features read no label. `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` depends only on the two records' source IDs.

Also verified: no LLM call alters source records or creates an identifier outside the candidates; the strict response schema; the cache key (input hash, prompt version, model version, policy version); and validation of every output record.

## Finding (major, owner entity-resolution-engineer)

`modules/entity-resolution/src/main/scala/scholarchain/er/adjudication/Adjudicator.scala:57-75,293-309`, with `DecisionEngine.scala:277`

- The LLM path could accept a pair whose source IDs disagree. The guard was added only when the score reached the accept threshold, and band selection excluded only pairs carrying the guard.
- Example: dblp "Wei Wang 0001" and "Wei Wang 0002" with shared coauthors score about 0.80, inside the band. A model accept at confidence 0.95 gave ACCEPTED.

## Resolution

Fixed by the single Phase 5 repair. See `repair-01.md`.
