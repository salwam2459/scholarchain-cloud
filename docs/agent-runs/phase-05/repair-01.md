# Phase 5 repair 01: source ID rule on the LLM path

- **Finding:** code-reviewer, major. The LLM path could accept a pair whose source IDs disagree. See `review-report.md`.
- **Owner:** entity-resolution-engineer

## Fix

- `Adjudicator.scala`, `BandSelection.eligibility`: a pair with `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` or any `SOURCE_ID_DISAGREES_*` reason code is never sent to the model (exclusion `SOURCE_ID_BLOCKED`). It stays UNRESOLVED with its existing reason codes.
- `docs/er-v1-policy.md` now says the source ID rule also applies to the LLM path.
- No weight, threshold or other rule changed. `DecisionEngine` is unchanged.

## Test added

`AdjudicatorSpec`: "an in-band pair whose source IDs disagree never becomes ACCEPTED through the LLM path". It uses dblp "Wei Wang 0001" and "Wei Wang 0002" (base score 0.7595, UNRESOLVED) and a fake model that answers accept at confidence 0.95.

## Failing without the fix

| Code under test | Result | Failing assertion |
|---|---|---|
| Pre-fix `Adjudicator` | 0 passed, 1 failed | the pair was ACCEPTED at 0.95 with `SOURCE_ID_DISAGREES_DBLP_PERSON` and `LLM_ACCEPT` |
| Fixed `Adjudicator` | `AdjudicatorSpec` 30 passed, 0 failed | none |

## `sbt -batch check` after the fix

| Environment | Exit code | Reported | Passed | Failed | Canceled |
|---|---|---|---|---|---|
| Windows | 0 | 1448 | 1423 | 0 | 25 (by design) |

The first run failed the format check on `Adjudicator.scala`. After formatting (line wrapping only), it passed.

## Rerun: batch and gold evaluation, once each

- Batch run ID `run:v1:dd1cd66d...`, the same as the Phase 5 run.
- Base decisions are byte-identical (all 7 files).
- All three gold evaluation output files are byte-identical, so every metric is unchanged.

| Figure | Phase 5 | Repair |
|---|---:|---:|
| Pairs eligible for the LLM band | 93,186 | 90,151 |
| Pairs excluded as `SOURCE_ID_BLOCKED` | 343 | 8,452 |
| Pairs sent to the model with disagreeing source IDs | 14 | 0 |
| Gold pairs eligible in the LLM band | 40 | 37 |

The 3 gold pairs removed (pair-096, pair-166, pair-168) are all labeled different and are UNRESOLVED before and after.
