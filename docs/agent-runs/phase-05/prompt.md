# Phase 5: work order

Copied verbatim from `docs/course/spec.md` lines 1200 to 1247 (the Phase 5 section; line 1249 is the Phase 6 heading).

## Phase 5: implement entity resolution

Purpose:

Resolve records across datasets while preserving uncertainty and auditability.

Why:

A title or author-name match is not identity. Incorrectly merging two researchers or splitting one researcher into several identities corrupts coauthor counts, shortest paths, components, communities, bridge scores, team-size attribution, and every LLM answer downstream. Entity resolution must be treated as an evaluated model, not as a convenient string comparison.

Use this work order:

```text
Use the entity-resolution-engineer agent to implement the ScholarChain entity-resolution subsystem against the Phase 3 contracts and Phase 4 MatchCandidate records.

Required behavior:
- Exact identifier rules for DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, and repository URL.
- Normalization for Unicode, punctuation, whitespace, title markup, initials, name order, and DOI prefixes.
- Feature functions for researcher-name similarity, initials, author order, coauthor overlap, affiliation compatibility, ORCID or external IDs, title similarity, year distance, venue compatibility, citation-neighborhood evidence when available, and source reliability.
- A versioned scoring policy.
- Separate thresholds for accepted, rejected, and unresolved results.
- Conflict detection when authoritative identifiers disagree.
- LLM adjudication only for a bounded unresolved band.
- Strict JSON schema for LLM adjudication with accept, reject, and abstain outcomes.
- No LLM call may alter source records or create an identifier not present in the candidates.
- Cache LLM adjudications by input hash, prompt version, model version, and policy version.
- Produce accepted, rejected, unresolved, and conflict outputs.
- Generate a review queue for human-labeled evaluation examples.

Evaluation requirements:
- At least 200 manually reviewed candidate pairs.
- Precision, recall, F1, confusion matrix, and coverage, reported separately for researcher-identity resolution and work resolution when both are implemented.
- Metrics by match path: exact ID, deterministic bibliographic, probabilistic, and LLM-adjudicated.
- Error analysis with at least ten false positives and ten false negatives when available.
- Threshold sensitivity analysis.

Run sbt check and the gold-set evaluation.
Report the policy version, feature definitions, thresholds, model and prompt versions, confusion matrix, unresolved rate, and representative errors.
```

Gate:

- Exact ID conflicts do not silently merge.
- The LLM can abstain.
- Evaluation examples are traceable to source records.
- Gold labels are human-reviewed.
- Precision and recall are reported separately, not hidden behind one aggregate score.
- The reviewer verifies there is no data leakage from evaluation labels into matching logic.

## Project scope decisions

1. Researcher identity resolution is the evaluated model. Work resolution stays exact identifier matching from J04 and is described in the report, it is not a separate model.
2. The gold set is at least 200 candidate pairs taken from the real J06 candidates, sampled across the match paths. I label them myself. The review queue is a CSV file I can fill in with a spreadsheet. Gold labels never enter matching code or thresholds.
3. LLM adjudication goes through a client interface. Tests and the first evaluation use a fake client. No live Bedrock call is made until I have checked pricing and credit eligibility and told you to enable it. The size of the unresolved band is bounded in config.
4. The MatchCandidate and OrcidProfile stand ins in the hadoop module move into core as versioned contracts with schema tests, and hadoop uses them.
5. Only critical and major findings are fixed, with one review and one repair, and evidence is written once at the end.
6. No AWS calls in Phase 5 except the Bedrock adjudication run after my go ahead.
7. Pairs with different ORCIDs or different DOIs stay CONFLICT, with their reason codes. In the evaluation a CONFLICT pair counts as not merged.
8. The rule SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT stays. It is documented in the policy file with its reason, and the documentation says it was added after looking at unlabeled outputs, with no gold labels used. The reviewer checks it at the end.
9. The cap of 500 adjudications per run stays. A value of 0 is not allowed.
10. The ORCID profile and affiliation features are built and tested, but no hadoop change is made, so no affiliation or profile data reaches candidate pairs (known limit).
11. The first evaluation uses the all-abstain fake client. The LLM adjudicated path is measured later by one real model run on the labeled gold pairs that are eligible for the model, after I check Bedrock pricing and credit eligibility.
12. Recommendations R1 and R2 from the evaluation are recorded but not adopted, because adopting them needs a new policy version and a fresh gold sample.
