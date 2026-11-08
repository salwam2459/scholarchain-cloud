# Phase 5 agent report index

Summaries of the final agent reports. Full reports are in the session transcript.

## domain-engineer, chunk A (STATUS: COMPLETE)

- Moved `MatchCandidate` (`hadoop-match-candidate-v1`) and `OrcidProfile` (`orcid-profile-v1`) into `modules/core/.../core/resolution/` as versioned contracts, with schema tests.
- Moved text normalization and identifier normalization into `modules/core/.../core/normalization/`.
- Added the entity-resolution configuration keys and validation (`ConfigLoader`, `ScholarChainConfig`, `scholarchain-defaults.conf`).
- Tests: `EntityResolutionInputsSpec`, `TextNormalizationSpec`, `IdentifiersSpec`, plus additions to the config, wire and record contract specs.

## hadoop-engineer, chunk A (STATUS: COMPLETE)

- J01, J02, J06 and J09 now use the core contracts and core normalization. The Hadoop-local stand-ins are removed (`CoreAliases.scala` in chunk B).
- J06 writes candidates only through `Wire.encodeValid`.
- Job docs J01, J02, J03-J04, J05-J06 and J09 and the module README are updated.

## entity-resolution-engineer, chunks A to D (STATUS: COMPLETE)

| Chunk | Built |
|---|---|
| A | Exact-ID rules, ER normalization, researcher features, the context index, the decision engine, the `ResolveCandidates` batch runner, policy file `er-policy-v1.conf`, `docs/er-v1-policy.md` |
| B | Review queue: stratified gold sampler (`er-review-queue-v1`, seed 20261107), the label sheet and the separate system-decisions sheet |
| C | LLM adjudication: client interface, strict response schema (accept, reject, abstain), cache, band selection, fake clients, prompt `er-adjudication-prompt-v1`. C2 connected the adjudicator to the batch runner with the all-abstain fake |
| D | Gold-set evaluation (`EvaluateGoldSet`, `er-evaluation-v1`): trace check, metrics, error analysis, threshold sensitivity, `docs/er-v1-evaluation.md` and the metrics JSON (copied to `evaluation/`) |
| Repair | See `repair-01.md` |

## test-engineer, chunk C (STATUS: COMPLETE)

- Updated three adversarial suites in `tests/contracts/.../tests/hadoop/` (common names, duplicate IDs, Unicode) to the core contracts. One line each.

## human

- 220 gold labels, human reviewed (commit 940deab): 105 same, 107 different, 8 unsure.

## Policy er-v1

- Provenance: `er-v1+er-rules-v1+er-features-v1+er-exact-id-rules-v1+er-normalization-v1`.
- Thresholds: accept 0.93 (ACCEPTED when score >= 0.93), reject 0.35, LLM band [0.65, 0.93] with both bounds inclusive (`llm-band-min <= er.score <= llm-band-max`; only UNRESOLVED scores are marked `LLM_BAND_ELIGIBLE`), max 500 adjudications per run.
- Adjudication: `er-adjudication-v1`, prompt `er-adjudication-prompt-v1`, selection `er-adjudication-selection-v1`, fake model `fake:er-adjudicator-fake-v1`.

## Headline evaluation (all-abstain fake, UNRESOLVED counted as not merged)

| Precision | Recall | F1 | TP | FP | FN | TN | Coverage | Unresolved |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 88.8% | 82.9% | 85.7% | 87 | 11 | 18 | 96 | 67.5% | 32.5% |

Full tables are in `evaluation/er-v1-evaluation.md`.

## Final test results (`sbt -batch check`, after the repair)

| Environment | Exit code | Reported | Passed | Failed | Canceled |
|---|---|---|---|---|---|
| Windows | 0 | 1448 | 1423 | 0 | 25 (Hadoop runtime tests, by design) |

## Known limits

1. The probabilistic path has precision 71.8% on the gold set: 11 false merges, all with the same surname and first initial, different given names and shared coauthors. Recommendations R1 and R2 are not adopted (scope decision 12).
2. The weighted evaluation figures are fragile.
3. The affiliation, ORCID profile and citation neighborhood features never fire on real pairs (scope decision 10).
4. The LLM adjudicated path is not yet measured. It first needs the human's AWS account, a billing alarm, and the Bedrock pricing and credit check. Then a work order sends exactly the 37 eligible gold band pairs, and the selection version label `er-adjudication-selection-v1` is bumped at that time.
5. The evaluation line "40 gold pairs in the LLM band" means the score band. 37 are eligible for the model.
6. The adjudication cache is in memory only.
7. The entity resolution JAR has no Main-Class.
8. Work resolution is exact identifier matching, not a separate model.
9. The cap of 500 adjudications leaves most of the band unresolved, and 45% of pairs are unresolved.
10. The 8 unsure pairs are excluded from the metrics.
11. Guard hook false positives.
12. The Phase 4 known limits carry over.
