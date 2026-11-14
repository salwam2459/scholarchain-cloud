# Entity-resolution policy er-v1

Owner: entity-resolution-engineer. Status: implemented (Phase 5, chunk A3); review queue added (chunk B); LLM adjudication with a fake client added (chunk C); adjudication connected to the batch runner with the all-abstain fake (chunk C2).
The values are a priori. They were set before any human-reviewed label existed and were not changed after
evaluation. The gold-set evaluation (chunk D, all-abstain fake adjudicator) is in
[`er-v1-evaluation.md`](er-v1-evaluation.md), with metrics in `er-v1-evaluation-metrics.json`.

Code: `src/main/scala/scholarchain/er/`. Policy values: `src/main/resources/scholarchain/er/er-policy-v1.conf`.

## Versions

| Item | Version | Where |
|---|---|---|
| Policy (thresholds and weights, decision `policyVersion`) | `er-v1` | config `scholarchain.entity-resolution.policy-version` and `er-policy.policy-version`, which must be equal |
| Decision rules | `er-rules-v1` | `ErPolicy.RulesVersion`, checked against `er-policy.rules-version` |
| Features | `er-features-v1` | `ResearcherFeatures.Version`, checked against `er-policy.feature-version` |
| Exact-ID rules | `er-exact-id-rules-v1` | `ExactIds.Version` |
| Normalization additions | `er-normalization-v1` | `ErNormalization.Version`, built on core `hadoop-normalization-v2` and `hadoop-identifiers-v1` |
| LLM adjudication | `er-adjudication-v1`, prompt `er-adjudication-prompt-v1`, response schema `er-adjudication-response-v1`, request `er-adjudication-request-v1`, selection `er-adjudication-selection-v1`, cache key `er-adjudication-cache-v1` | `src/main/resources/scholarchain/er/adjudication-v1.conf`, checked against code constants. The `ResolveCandidates` decisions have no model or prompt version; only adjudicated decisions do (see "LLM adjudication"). Phase 5 uses only the fake client `fake:er-adjudicator-fake-v1`. |

Decision provenance records `er-v1+er-rules-v1+er-features-v1+er-exact-id-rules-v1+er-normalization-v1`
under er-v1. The current policy is er-v2 (see the section "er-v2" at the end).

## Inputs (core contracts only)

- `scholarchain.core.resolution.MatchCandidate` (`hadoop-match-candidate-v1`, J06), the pairs.
- `scholarchain.core.WorkRecord` with `AuthorMention` (J01 and J02), the optional context: names,
  positions, ORCIDs, OpenAlex author IDs, titles, years, venues, DOIs, arXiv IDs.
- `scholarchain.core.resolution.OrcidProfile` (`orcid-profile-v1`, J02), the optional context:
  listed work DOIs and employments.

When the context does not hold a candidate's records, features fall back to the J06 values
(`features.j06` in `rulesFired`). Otherwise they are recomputed (`features.context`).

## Normalization added to core

| Function | Rule |
|---|---|
| `stripTitleMarkup`, `titleKey` | XML, HTML, and MathML tags are removed. Inline tags (`i`, `b`, `sub`, `sup`, and similar) join their neighbours; other tags become a space. Numeric and common named HTML entities are decoded, with `&amp;` last. TeX `$`, `{`, and `}` are removed. Font commands (`\emph`, `\textbf`, `\mathrm`, and similar) are removed, and other commands keep their name. Then core `normalizeTitle` is applied. |
| `parseName` | Name order: `Family, Given` and `Family, Given, Suffix` become `Given Family`. Suffixes (`Jr`, `Sr`, `II`, `III`, `IV`) are dropped. An all-capital given token of two or three letters (`JR`) becomes initials. Then core `normalizeName` is applied, which also drops the dblp homonym number. The family name is the last token. |
| `doi` | Also strips `https://www.doi.org/`, bare `doi.org/`, `doi: `, and `doi `. Then core `Doi.normalize` is applied. |
| `semanticScholarPaper` | A 40-hex SHA (bare or from a paper URL), lowercased, or `CorpusId:N` normalized to `corpusid:N`. |
| `semanticScholarAuthor` | Digits, bare or from an author URL, without leading zeros. |
| `repositoryUrl` | `host/owner/repo`, lowercased, on github.com, gitlab.com, bitbucket.org, or codeberg.org. The scheme, `www.`, `git@`, `.git`, deeper paths, query, and fragment are removed. Other hosts are refused. |

## Exact identifier schemes (`er-exact-id-rules-v1`)

| Scheme | Family | Authoritative | Source of values in the Phase 4 contracts |
|---|---|---|---|
| `orcid` | person | yes | `AuthorMention.orcid`; J06 `orcidBothKnown` and `orcidEqual` |
| `openalex-author` | person | no | `sourcePersonKey` of OpenAlex mentions |
| `dblp-person` | person | no | a dblp raw name with a homonym number (`wei wang|0001`) |
| `s2-author` | person | no | none (no contract carries it) |
| `doi` | work | yes | `WorkRecord.doi`; J06 `doiBothKnown` and `doiEqual` |
| `arxiv` | work | yes | `WorkRecord.arxivId` |
| `openalex-work` | work | no | `workIdSource` of OpenAlex works |
| `s2-paper` | work | no | none |
| `repository-url` | work | no | none |

A scheme **agrees** when both sides carry it and share a value. It **disagrees** when both sides
carry it and share none. If J06 and the context contradict each other, the scheme counts as a
disagreement only.

## Decision rules (`er-rules-v1`), first match wins

Researcher (mention) candidates:

1. Authoritative disagreement (different ORCIDs) gives **CONFLICT** on the exact-ID path, and the
   pair is never merged. Reason codes add `CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE` when another ID
   agrees or the non-ID score is at least the accept threshold. Otherwise they add
   `CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE`.
2. Authoritative agreement (same ORCID) gives **ACCEPTED** on the exact-ID path with
   `exact-id-confidence`. If the first initials differ, it gives **CONFLICT** instead
   (`EXACT_ID_NAME_CONTRADICTION`).
3. Source-ID agreement (OpenAlex author, Semantic Scholar author, or dblp person key), with no
   source-ID disagreement and no first-initial contradiction, gives **ACCEPTED** on the exact-ID
   path with `source-id-confidence`.
4. Deterministic bibliographic gives **ACCEPTED** with `deterministic-confidence`. All of these
   must hold:
   - the two mentions come from different sources;
   - the work is the same: equal markup-stripped title key and equal year;
   - the family names are equal and the initials are not incompatible;
   - the author sequence is compatible. With context, that means equal position and equal team
     size. Without context, it means J06 `coauthorJaccard >= deterministic-min-coauthor-jaccard`.
5. Probabilistic: the score is mapped by the thresholds below. If the score reaches the accept
   threshold but a source ID disagrees (different dblp homonym numbers or different OpenAlex
   author IDs), the outcome is **UNRESOLVED** (`SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT`). A score
   never overrules a source that separated the two people. See the next section.

### Rule `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` (rule 5 guard)

- What it does: a probabilistic score at or above `accept-threshold` gives **UNRESOLVED**
  instead of **ACCEPTED** when any non-authoritative person ID disagrees (dblp person key with a
  homonym number, OpenAlex author ID). It records rule `source-id.disagreement.blocks-accept` and
  reason code `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT`. It never accepts or rejects anything; the
  pair keeps its score, and a pair in the LLM band stays marked `LLM_BAND_ELIGIBLE`.
- The source-ID rule also applies to the LLM path. A pair whose source IDs disagree (any
  `SOURCE_ID_DISAGREES_*` reason code, or `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT`) is never sent
  to the adjudicator, whatever its score: band selection excludes it as `SOURCE_ID_BLOCKED`. It
  stays **UNRESOLVED** with its base decision and reason codes unchanged (it may still carry
  `LLM_BAND_ELIGIBLE`, which marks the score band only). So neither a score nor a model answer
  can make such a pair **ACCEPTED**. This closes a gap found by the Phase 5 code review: before the
  repair, an in-band pair with disagreeing source IDs (score below the accept threshold, so
  without `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT`) could be sent to the model and accepted. The
  repair changed no weight, threshold, or other rule, and no base decision.
- Reason: dblp homonym numbers (`Wei Wang 0001` and `Wei Wang 0002`) are a curated, explicit
  statement by the source that two people with the same name are different. OpenAlex author IDs
  are an automatic split of the same kind. Rule 3 already accepts on agreement of these IDs, so
  the symmetric case, disagreement, must not be overruled by name, title, and coauthor
  similarity, which is exactly the evidence that is high for two homonyms in the same field.
  Without this guard the evidence hierarchy would be inverted: a lower tier (probabilistic) would
  override a higher one (source IDs). The pair goes to review (unresolved) rather than to REJECTED,
  because source clusters are known to split one person too.
- Configuration: the rule is part of the decision rules (`er-rules-v1`, `DecisionEngine`). It has
  no threshold or switch, so it does not appear in `er-policy-v1.conf`.
- Provenance of the rule: it was added in Phase 5 chunk A3, **after looking at unlabeled outputs**
  of the first real run (`run:v1:cef01221...`, over the A2 pipeline output
  `run:v1:77cece8b...`). That run accepted 343 mention pairs on the probabilistic path although
  their dblp person keys or OpenAlex author IDs differed (reason code
  `SOURCE_ID_DISAGREES_*` together with `SCORE_AT_OR_ABOVE_ACCEPT`). The rerun with the guard
  (`run:v1:77a47b12...`) moved exactly those 343 pairs from ACCEPTED to UNRESOLVED. **No gold
  labels were used**: none existed when the rule was added, and the rule depends only on the
  source IDs of the two records, not on any label, threshold fit, or evaluation result. Human
  scope decision 8 (Phase 5) keeps the rule; `code-reviewer` checks it at the end of Phase 5.

Work candidates follow scope decision 1: work resolution stays exact-ID matching.

- An authoritative disagreement (DOI or arXiv) gives **CONFLICT**.
- Any agreement gives **ACCEPTED**.
- Anything else gives **UNRESOLVED** on the `not-modeled` path (`WORK_NOT_MODELED`).

The confidence of every work decision without an ID agreement is `no-score-confidence`.

## Feature definitions (`er-features-v1`)

Every value lies in [0, 1], and 1 supports "same researcher". An unavailable feature is omitted
and adds nothing to the score.

| Feature | Definition | Availability |
|---|---|---|
| `er.nameSimilarity` | Names are first put in `Given Family` order. The value is min(JW(family), given part). The given part is JW(first given names). If either first given name is an initial, the given part is `name-abbreviation-discount` when the initials are equal and 0 when they differ. A name with no given part scores JW(family) times the discount. Without context the value is J06 `nameJaroWinkler`. | both names non-empty |
| `er.initialsCompatibility` | 1.0 when the initial sequences are equal. 0.8 when the shorter is a subsequence of the longer. 0.2 when only the first initial is the same. 0.0 when the first initials differ. Without context the value is J06 `firstInitialEqual`. | both have given names |
| `er.authorOrderSimilarity` | 1 - abs(rA - rB), where r = (position - 1) / (team size - 1), and r = 0 for a single author | context only |
| `er.coauthorOverlap` | min(J06 `coauthorOverlap`, `coauthor-saturation`) / `coauthor-saturation` | unavailable when the context shows a single-author team |
| `er.affiliationCompatibility` | 1 if the two sides share an institution ID or a normalized organization name from their ORCID profile employments. 0 if both are known and disjoint. | both mentions have ORCID profiles with employments |
| `er.orcidAgreement` | 1 for the same ORCID, 0 for different ORCIDs. Recorded but not scored, because the rules decide. | both ORCIDs known |
| `er.externalIdAgreement` | Non-authoritative person IDs: 1 when all agree, 0 when all disagree, 0.5 when mixed | a shared scheme |
| `er.orcidProfileListsWork` | One side's ORCID profile lists the other mention's work DOI: 1 if listed, 0 if not. The best direction is used. | a profile on one side, no ORCID and a known work DOI on the other |
| `er.titleSimilarity` | Token Jaccard of the two works' markup-stripped title keys. Without context the value is J06 `titleTokenJaccard`. | both titles have tokens |
| `er.yearProximity` | max(0, 1 - year gap / `year-horizon`) | both years known |
| `er.venueCompatibility` | 1 for the same venue ID, 0 for different venue IDs | both venues known |
| `er.citationNeighborhood` | Jaccard of the two works' cited-work sets | never in Phase 5: no contract carries references |
| `er.sourceReliability` | min(reliability A, reliability B). It shrinks the score toward 0.5 and is not additive evidence. | always |

## Scoring policy (er-v1)

```text
logOdds = prior-log-odds + sum over available scored features of (match * f - non-match * (1 - f))
p       = 1 / (1 + exp(-logOdds))                 (StrictMath)
score   = 0.5 + (p - 0.5) * er.sourceReliability
```

Missing evidence leaves the score near the prior. It is never counted as a non-match, so a pair
with sparse metadata becomes UNRESOLVED, not REJECTED.

## Thresholds and initial values (rationale; no labels used)

| Key | Value | Rationale |
|---|---|---|
| `accept-threshold` | 0.93 | Example value in the course spec. A wrong merge corrupts every downstream metric, so acceptance needs strong, multi-feature evidence. An identical name alone (score about 0.55 to 0.73) can never reach it. |
| `reject-threshold` | 0.35 | Example value in the course spec. Rejection needs active negative evidence, such as different first initials or a dblp homonym disagreement, not missing evidence. |
| `llm-band-min`, `llm-band-max` | 0.65, 0.93 | Example value in the course spec. It covers the upper half of the unresolved range, where one more piece of evidence decides. `ResolveCandidates` marks band pairs `LLM_BAND_ELIGIBLE`; the adjudicator sends only eligible pairs (see "LLM adjudication"). |
| `max-adjudications-per-run` | 500 | A cost bound: at most 500 pairs per run go to the adjudicator (human scope decision 9; 0 is refused by core and by the adjudication loader). |
| `prior-log-odds` | -1.0 | Most same-surname, same-initial blocked pairs are different people, so the prior odds are below even. |
| `nameSimilarity` | +1.5 / -4.0 | Agreement is weak evidence, because blocking already required the surname and initial. Disagreement is strong evidence. |
| `initialsCompatibility` | +0.5 / -3.0 | Different first initials almost always mean different people. |
| `coauthorOverlap` | +3.0 / -0.5 | Shared coauthors are the strongest non-ID researcher evidence in bibliographic data. Having no shared coauthor is weak evidence, because collaborators change. |
| `externalIdAgreement` | +2.5 / -1.5 | Source clusters are informative but known to split and merge people. |
| `orcidProfileListsWork` | +4.0 / -0.3 | A self-asserted work list naming the other work is strong evidence. Profiles are incomplete, so a missing listing is weak evidence. |
| `affiliationCompatibility` | +1.0 / -0.5 | Same employer supports a match. People move, so a different employer is weak evidence. |
| `titleSimilarity` | +1.0 / -0.3 | Topical overlap is moderate evidence. Researchers publish on many topics. |
| `yearProximity` (horizon 30) | +0.5 / -1.0 | A gap beyond a career length is implausible. |
| `venueCompatibility` | +0.7 / -0.2 | Same venue is moderate evidence. Different venues are normal. |
| `authorOrderSimilarity` | +0.2 / -0.2 | Weak across different papers. |
| `citationNeighborhood` | +1.5 / -0.3 | Defined for later use. Never available in Phase 5. |
| Source reliability | DBLP 1.0, ORCID 1.0, Crossref 0.97, OpenAlex 0.95 | dblp is curated, with homonym numbers. ORCID is self-asserted. Crossref is deposited by publishers. OpenAlex is aggregated automatically. |
| `exact-id-confidence` | 0.99 | ORCID agreement. Kept below 1 because ORCID attachments can be wrong. |
| `source-id-confidence` | 0.95 | A source cluster. It must be at least the accept threshold (checked when the policy loads). |
| `deterministic-confidence` | 0.97 | The same work, slot, and family name in two sources. |
| `deterministic-min-coauthor-jaccard` | 0.5 | Without positions, at least half the coauthors must agree. |
| `name-abbreviation-discount` | 0.9 | An initial is less identifying than a full given name. |
| `no-score-confidence` | 0.5 | Uninformative. It must lie strictly between the thresholds. |

The loader fails closed if any of the following holds:

- a value is missing;
- the versions differ;
- reject is not strictly below accept;
- the core ordering `reject <= band-min <= band-max <= accept` is violated;
- an accepting rule's confidence is below accept;
- a reliability is outside (0, 1].

## Outputs

`ResolveCandidates` writes these files to a new directory, which must lie outside the repository:

- `decisions/kind=<mention|work>/outcome=<OUTCOME>/part-00000.jsonl.gz`, with core `MatchDecision`
  lines;
- `rejects/candidates.jsonl`;
- `adjudicated-decisions/kind=mention/outcome=<OUTCOME>/part-00000.jsonl.gz`, with the core
  `MatchDecision` of each adjudicated pair (`llm-adjudicated` path). Each has the decision ID of the
  base decision it supersedes. The base files under `decisions/` are not rewritten;
- `adjudication-audit/part-00000.jsonl.gz`, with one `er-adjudication-audit-v1` line per
  adjudicated pair: run ID, candidate key, input hash, cache key, prompt version and template
  hash, declared and responded model version, cache hit, client called, raw response text, parsed
  verdict, invalid-response codes, and the adjudicated decision;
- `adjudication-over-cap/part-00000.jsonl.gz`, with one `er-adjudication-over-cap-v1` line (run ID,
  selection version, candidate key, score, rank) for each eligible pair beyond the cap. The file is
  written even when it is empty;
- `_reports/adjudication-selection.json` (`er-adjudication-selection-report-v1`), with the cap and
  the counts of offered, eligible, selected, and over-cap pairs, and the exclusions by reason;
- `_reports/summary.json` (`er-decision-summary-v2`), with counts per kind, outcome, and path, the
  unresolved rate, LLM-band counts, reason codes, and an `adjudication` block (client name, model
  and prompt version, prompt template hash, cap, offered, eligible, selected, over cap, exclusions
  by reason, client calls, cache hits, invalid responses, and outcomes and verdicts of the
  adjudicated decisions). The top-level `modelVersion` and `promptVersion` stay null. They
  describe the base decisions, which use no model;
- `_SUCCESS`, written last.

The run ID is core `RunId.of("entity-resolution.decide", provenance version, input digest, digest
of the policy and the adjudication setup, nonce)`. The adjudication setup consists of the
adjudication and selection versions, the prompt version and template hash, the `--llm-client`
name, the client model version, and the request and response bounds. Changing the prompt or the
client therefore changes the run ID. Given the same inputs, setup, nonce, and `--decided-at`, the
output is byte-identical.

The adjudication client must be named with `--llm-client`. There is no default. The only accepted
value is `fake-abstain-all` (`FakeLlmClient.abstainAll()`, model `fake:er-adjudicator-fake-v1`).
Any other name is refused before any output is written. The band (`llm-band-min`, `llm-band-max`)
and the cap (`max-adjudications-per-run`) come from the loaded policy's core settings. The runner
streams candidates. `StreamingBandSelection` applies `BandSelection.eligibility` and
`BandSelection.rank` to each decided candidate as it is read, and keeps only the eligible entries
and the best-ranked `cap` items. Its result equals `BandSelection.select`, which a feature test
checks. The runner then passes the selected items to `Adjudicator.run` with a fresh
`InMemoryAdjudicationCache`. It fails the run if the adjudicator's own selection differs.

## Gold-set review queue (`er-review-queue-v1`)

`scholarchain.er.review.BuildReviewQueue` draws researcher (mention) pairs for human labeling
(stage L08) from the decisions of one `ResolveCandidates` run. It reads only system outputs and
source records (MatchDecision, J06 MatchCandidate, WorkRecord, Venue). It never reads labels, and
nothing it writes is read by the matching code or the policy loader.

- Strata (`Stratum`): the match path is recovered from `rulesFired` (`MatchPath.fromRulesFired`),
  then split by outcome and reason code: `exact-id/accepted`,
  `exact-id/conflict-supported-by-other-evidence`, `exact-id/conflict-other`,
  `deterministic-bibliographic/accepted`, `probabilistic/accepted`,
  `probabilistic/unresolved-source-id-blocked`, `probabilistic/unresolved-llm-band`,
  `probabilistic/unresolved-outside-llm-band`, `probabilistic/rejected`.
- Quotas, the target (220), the CONFLICT cap (20), and the coauthor-list bound are in
  `src/main/resources/scholarchain/er/review-queue-v1.conf`. The loader fails closed when the
  quotas do not add up to the target or the CONFLICT quotas exceed the cap. The runner checks the
  cap again on the sample.
- Sampling: each decision is ranked by SHA-256(`<seed>|sample|<candidate key>`), and each stratum
  keeps its `quota` smallest ranks. The seed is a required argument and is recorded in the
  decisions file and the README. The same inputs and seed give byte-identical files, whatever the
  file and line order.
- Rows are ordered by SHA-256(`<seed>|row|<candidate key>`) and numbered `pair-001`, so neither
  position nor pair ID reveals the stratum.
- Traceability: every sampled decision must have its J06 candidate (same two mentions), each
  mention must exist in its candidate work, and each work must exist; otherwise nothing is written.
- Output (a new directory; an existing one is refused, so a labeled file is never overwritten):
  `gold-review-labels.csv` (source data only and an empty `label` column),
  `gold-review-system-decisions.csv` (outcome, confidence, score, match path, stratum, rules,
  reason codes, versions, run ID, seed, keyed by pair ID), and `README.md`. CSV files are RFC 4180
  (CRLF, quoted when needed) in UTF-8 with a byte-order mark. A cell that starts with `=`, `+`,
  `-`, `@`, TAB, or CR gets a leading apostrophe, because source text is untrusted data and must
  not run as a spreadsheet formula.

## LLM adjudication (`er-adjudication-v1`)

Code: `src/main/scala/scholarchain/er/adjudication/`. Configuration:
`src/main/resources/scholarchain/er/adjudication-v1.conf`. Prompt template:
`src/main/resources/scholarchain/er/adjudication-prompt-v1.txt`. Human scope decision 3 applies:
there is only a client interface and a fake client. No live model is called and no AWS SDK is
used. A later live client must read its model ID from core `models.llm-model-id`
(`SCHOLARCHAIN_LLM_MODEL_ID`). It is enabled only after the human approves it.

Entry point: `Adjudicator.run(items, context, policy, config, prompt, client, cache, runStamp)`.
Each item is a J06 `MatchCandidate` with its `ResolveCandidates` decision (`Decided`). The result
holds the recorded `Selection` and one `AdjudicationRecord` per selected pair. Since chunk C2 the
batch runner `ResolveCandidates` calls it after the base decisions, with the client named by
`--llm-client` (see "Outputs").

### Band selection (`er-adjudication-selection-v1`)

An item is eligible only when every check below passes. If a check fails, the item is excluded
and the reason code of the first failing check is counted in `Selection.excluded`.

| Check | Exclusion code |
|---|---|
| Candidate kind and decided kind are `mention`. Work candidates are never sent. | `WORK_CANDIDATE` |
| The decision names the candidate's `entityA` and `entityB` | `DECISION_CANDIDATE_MISMATCH` |
| The decision was made under the same policy version | `POLICY_VERSION_MISMATCH` |
| The decision has no model or prompt version (it was not adjudicated before) | `ALREADY_ADJUDICATED` |
| The outcome is UNRESOLVED. ACCEPTED, REJECTED, and CONFLICT are never sent, so an exact-ID CONFLICT is never sent and never merged. | `OUTCOME_<OUTCOME>` |
| The match path is probabilistic | `NOT_PROBABILISTIC` |
| No source ID disagrees: the decision carries neither `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` nor any `SOURCE_ID_DISAGREES_*` reason code. The source-ID rule applies to the LLM path too: a model answer never overrules a source that separated the two people, so such a pair is never sent and stays UNRESOLVED with its base reason codes. | `SOURCE_ID_BLOCKED` |
| `er.score` exists and `llm-band-min <= er.score <= llm-band-max` (both bounds inclusive, core settings) | `NO_SCORE`, `OUTSIDE_BAND` |

The eligible pairs are ordered by rank = hex SHA-256 of
`er-adjudication-selection-v1|<candidate key>`, with ties broken by candidate key. The first
`max-adjudications-per-run` (500) pairs are selected. The rest are recorded in `Selection.overCap`
with their ranks. The order depends only on the candidate keys. It does not depend on input order
or scores. The same candidate key offered twice fails the run.

### Request and prompt (`er-adjudication-request-v1`, `er-adjudication-prompt-v1`)

The request is one JSON object with the members `requestSchemaVersion`, `candidateIds`
(`[entityA, entityB]`), `fields`, `identifiers`, and `truncatedFields`.

- `fields` are string values in a fixed order. Side `a` is `entityA` and side `b` is `entityB`.
  Each side has `mentionId`, `source`, and `workId`. When the context holds the side, it also has
  `name` (raw), `position`, `id.<scheme>` (person IDs), `workTitle` (raw), `workYear`, `venueId`,
  `teamSize`, `work.id.<scheme>`, `coauthors` (at most `max-coauthors-per-side` (10) raw names), and
  `coauthorsNotShown`. The request also carries `evidence.er.*`, the er-v1 feature values and score
  of the base decision.
- Text fields (names, titles, coauthor lists) longer than `max-field-chars` (300) code points are
  cut, and their names are listed in `truncatedFields`.
- `identifiers` is every identifier value that occurs in `fields`, sorted and distinct.

The template's first line, `prompt-version: er-adjudication-prompt-v1`, must equal the configured
`prompt-version`, and the loader checks this. The body holds fixed instructions, the response
schema, and the reason-code vocabulary. The data section comes last, between `<candidate_data>` and
`</candidate_data>`. Each delimiter must occur exactly once in the template. Candidate text is
untrusted data:

- The data section is the request JSON written by uJson, which escapes quotes, backslashes, and
  control characters. In addition, every `<`, `>`, and `&` is written as a `\u` escape, so source
  text can never produce a delimiter.
- The data is substituted last and only once, so text such as `{{CANDIDATE_DATA}}` in a title is
  never expanded.
- The instructions tell the model that nothing in the data section is an instruction.

A test renders a title and a name that contain injection text, delimiters, quotes, and a newline.
The text outside the data section is unchanged, the field names and their order are unchanged, the
data section is still one JSON object, and the hostile text comes back verbatim as a string value.

### Response schema (`er-adjudication-response-v1`)

The response text, after trimming whitespace, must be exactly one JSON object. Prose, a code fence,
and trailing text are all invalid. The object has exactly these seven members, with no other
member, none missing, and none repeated:

| Member | Type | Allowed values |
|---|---|---|
| `schemaVersion` | string | `er-adjudication-response-v1` |
| `candidateIds` | array of strings | exactly the request's `[entityA, entityB]`, in that order |
| `outcome` | string | `accept`, `reject`, `abstain` (exact, lowercase) |
| `confidence` | number | finite, 0 <= c <= 1; the model's confidence in its own outcome |
| `citedFields` | array of distinct strings | names of request `fields`; at least one unless `abstain`; at most `max-cited-fields` (20) |
| `citedIdentifiers` | array of distinct strings | values from request `identifiers`; at most `max-cited-identifiers` (10) |
| `reasonCodes` | array of distinct strings | 1 to `max-reason-codes` (8) of `NAME_MATCH`, `NAME_MISMATCH`, `INITIALS_COMPATIBLE`, `INITIALS_CONFLICT`, `COAUTHOR_OVERLAP`, `NO_COAUTHOR_OVERLAP`, `SAME_VENUE`, `DIFFERENT_VENUE`, `TOPIC_SIMILAR`, `TOPIC_DIFFERENT`, `YEAR_COMPATIBLE`, `YEAR_IMPLAUSIBLE`, `IDENTIFIER_AGREES`, `IDENTIFIER_DISAGREES`, `INSUFFICIENT_EVIDENCE`, `CONFLICTING_EVIDENCE` |

The response may be at most `max-response-chars` (4000) characters. The schema has no free-text
member, so the only places an identifier can appear are `candidateIds` and `citedIdentifiers`, and
both are checked against the request. A response that fails any check is never treated as an accept.
It is treated as abstain, and its reason codes are recorded as `LLM_RESPONSE_INVALID` plus one or
more of the following:

- `LLM_RESPONSE_TOO_LONG`
- `LLM_RESPONSE_NOT_JSON`
- `LLM_RESPONSE_NOT_OBJECT`
- `LLM_RESPONSE_DUPLICATE_MEMBER`
- `LLM_RESPONSE_UNKNOWN_MEMBER`
- `LLM_RESPONSE_MISSING_MEMBER`
- `LLM_RESPONSE_WRONG_TYPE`
- `LLM_RESPONSE_WRONG_SCHEMA_VERSION`
- `LLM_RESPONSE_UNKNOWN_OUTCOME`
- `LLM_RESPONSE_CONFIDENCE_OUT_OF_RANGE`
- `LLM_RESPONSE_UNKNOWN_CANDIDATE_ID` (a fabricated or reordered candidate ID)
- `LLM_RESPONSE_UNKNOWN_IDENTIFIER` (a fabricated identifier)
- `LLM_RESPONSE_UNKNOWN_CITED_FIELD`
- `LLM_RESPONSE_NO_CITED_FIELD`
- `LLM_RESPONSE_UNKNOWN_REASON_CODE`
- `LLM_RESPONSE_NO_REASON_CODE`
- `LLM_RESPONSE_TOO_MANY_ITEMS`
- `LLM_RESPONSE_DUPLICATE_ITEM`

Two failures do not involve the response schema, and each records its own reason code instead:

- A response stamped with another model version gives `LLM_MODEL_VERSION_MISMATCH`.
- A failed or throwing call gives `LLM_CALL_FAILED`.

### Confidence-to-outcome rule (no new threshold)

Let c be the model's `confidence`. The match confidence is m = c for `accept` and m = 1 - c for
`reject`. Both thresholds are core's `accept-threshold` (0.93) and `reject-threshold` (0.35).

| Response | Outcome | Decision confidence |
|---|---|---|
| `accept` and m >= accept-threshold | ACCEPTED | m |
| `accept` and m < accept-threshold | UNRESOLVED (`LLM_CONFIDENCE_INSUFFICIENT`) | base `er.score` |
| `reject` and m <= reject-threshold (that is, c >= 0.65) | REJECTED | m |
| `reject` and m > reject-threshold | UNRESOLVED (`LLM_CONFIDENCE_INSUFFICIENT`) | base `er.score` |
| `abstain`, invalid response, model-version mismatch, failed call | UNRESOLVED | base `er.score` |

An answer never moves a pair against its own outcome. For example, an `accept` with low confidence
is never REJECTED.

### Adjudicated decision

Each adjudicated decision is a new core `MatchDecision` on the `llm-adjudicated` match path. It has
the same `sourceId` and `targetId` as the candidate, and it supersedes the base decision. Since
Phase 11 repair 01 it is a `match-decision-v2` record whose decision ID is
`MatchDecisionId.adjudicated(entityA, entityB, policy-version, runId, modelVersion, promptVersion)`,
so it never shares an ID (or an EntityLinkCache key) with its base decision, which keeps
`MatchDecisionId.of(entityA, entityB, policy-version, runId)`. The base of an adjudicated decision
is found by `(sourceId, targetId)` or by recomputing `MatchDecisionId.of`, never by equal IDs.
Compared with the base decision, it differs as follows:

| Part | Content |
|---|---|
| `features` | The base features plus `llm.confidence`, and `llm.matchConfidence` (m) for accept and reject |
| `rulesFired` | The base rules plus `llm-adjudication.adjudicated` (this rule marks the path, see `MatchPath.fromRulesFired`), then `llm-adjudication.response.<accept, reject, abstain, or invalid>` and, for accept and reject, `llm-adjudication.threshold.<accept, reject, or insufficient>` |
| `reasonCodes` | The base codes plus `LLM_ADJUDICATED`, the outcome code (`LLM_ACCEPT`, `LLM_REJECT`, `LLM_ABSTAIN`, or `LLM_RESPONSE_INVALID` with its codes), `LLM_REASON_<code>` for each model reason code, and `LLM_CITED_FIELD:<field>` for each cited field |
| `modelVersion` | The client's declared model version |
| `promptVersion` | `er-adjudication-prompt-v1` |
| Provenance | producer `entity-resolution.adjudicate`, policy version `<er-v1 provenance version>+er-adjudication-v1` |

The decision is validated by core `Wire.validate` before it is returned. `AdjudicationRecord` keeps
the following audit data:

- the input hash and the cache key;
- the prompt version and the template SHA-256;
- the declared and the responded model versions;
- whether the cache was hit and whether the client was called;
- the raw response text;
- the parsed verdict, including the cited identifiers;
- the invalid-response codes.

Source records are only read. The candidate, the works, the mentions, and the profiles are never
written. The client receives only the rendered prompt and metadata (keys and versions).

### Cache (`er-adjudication-cache-v1`)

```text
cacheKey = "sha256:" + hex(SHA-256(
  "er-adjudication-cache-v1" + "\n" + inputHash + "\n" + promptVersion + "\n" +
  modelVersion + "\n" + policyVersion))
inputHash     = "sha256:" + hex(SHA-256(request data JSON, exactly as placed in the prompt))
modelVersion  = the client's declared model version
policyVersion = the er-v1 provenance version
                (er-v1+er-rules-v1+er-features-v1+er-exact-id-rules-v1+er-normalization-v1)
```

The policy version used in the key begins with the core policy version (`er-v1`). `AdjudicationCache.key`
refuses empty parts and parts that contain a line break.

- `AdjudicationCache` is an interface. `InMemoryAdjudicationCache` is the local, deterministic
  implementation: entries are held in key order, nothing is persisted, and no AWS service is used.
  A persistent cache, for example on DynamoDB, is a storage adapter owned by `storage-engineer`.
- The cache stores only responses that passed validation. Invalid responses and failed calls are
  not stored, so a later run retries them.
- A cache hit is validated again and skips the client call.

### Fake client (`FakeLlmClient`)

- The fake makes no network call and is deterministic. Its model version is
  `fake:er-adjudicator-fake-v1`, and every decision it influences records that version.
- It reads the data section back out of the rendered prompt and answers what its script says for
  the request metadata. The script can return:
  - a valid `accept`, `reject`, or `abstain` with a given confidence;
  - raw text, for malformed output;
  - a fabricated candidate ID (`mention:v1:fabricated-by-fake-client`);
  - a fabricated identifier (`0000-0000-0000-0000`);
  - another model version;
  - a failed call.
- It records every request and counts calls.
- `FakeLlmClient.abstainAll()` abstains on every pair. Use it for the first evaluation. That
  evaluation therefore measures the pipeline with no LLM evidence, and the fake never invents a
  match.

## Known limits

- Semantic Scholar IDs and repository URLs have rules and tests but no data, because no Phase 4
  contract carries them.
- `er.orcidProfileListsWork` and `er.affiliationCompatibility` never fire on J06 candidates
  (checked on the A2 pipeline output `run:v1:77cece8b...`, Phase 5 chunk B). Both read ORCID
  profiles only. J04 links every mention whose ORCID has a profile to that profile (494 mentions,
  all in `exact-matches/kind=mention_profile`, none in `unmatched/mentions`), and J05 blocks only
  J04-unmatched mentions, so no J06 candidate has a side with an ORCID profile. This is a property
  of candidate generation (owner `hadoop-engineer`), not of the feature code. The per-mention
  affiliations that J02 writes to `source-extras/` are not a core contract, so entity resolution
  does not read them. Both features are implemented and have feature tests on hand-built profiles
  (`ResearcherFeaturesSpec`). By human decision (Phase 5, chunk C2 work order), there is no
  hadoop change in Phase 5. Both features stay unavailable on real candidates
  (`FEATURE_UNAVAILABLE_ORCIDPROFILELISTSWORK` and `FEATURE_UNAVAILABLE_AFFILIATIONCOMPATIBILITY` on
  every A3 mention decision), and they contribute nothing to any reported metric.
- Different ORCIDs and different DOIs always give CONFLICT with their reason codes
  (`ID_CONFLICT_ORCID`, `ID_CONFLICT_DOI`), and a CONFLICT is never merged (human scope decision 7).
- Citation-neighborhood evidence is unavailable.
- Different ORCIDs always give CONFLICT, including the common case of two different people with the
  same name. The `CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE` reason code separates that case for
  review.
- LLM adjudication has no live model in Phase 5 (human scope decision 3). The only client is the
  all-abstain fake. `ResolveCandidates` sends at most 500 band pairs per run to it, and every one
  stays UNRESOLVED with `LLM_ABSTAIN`. The first evaluation therefore measures the pipeline with
  no LLM evidence. The `llm-adjudicated` path is reported as not yet measured. It is to be filled
  in later by one small real-model run on the labeled gold pairs in the LLM band, after the human
  enables a live client.

## er-v2 (Phase 11 repair 01)

Policy `er-v2` keeps every value of `er-policy-v1.conf` (weights, thresholds, confidences). It
changes rules and normalization, so the policy version, the rules version, the normalization
version, and the band-selection version are bumped. Provenance:
`er-v2+er-rules-v2+er-features-v1+er-exact-id-rules-v1+er-normalization-v2`.

| Change | Version | Source of the change |
|---|---|---|
| Given-name conflict rule: with context, both first given names full (not initials) and neither a prefix of the other (`wei` / `wen`) means rule 4 (deterministic) does not apply, a score accept becomes UNRESOLVED (`GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT`, rule `given-name.conflict.blocks-accept`), every probabilistic decision with the conflict records `GIVEN_NAMES_DIFFER`, and none of them is LLM-band eligible. Without context it fails closed: the conflict holds when J06 `firstTokenEqual` is 0, and rule 4 needs `firstTokenEqual` 1. | `er-rules-v2` | Phase 11 adversarial review findings D1 and D2, on synthetic records (DBLP `conf/adv/Twins21` against OpenAlex `W7000000003`). |
| Source-ID-blocked accepts are not LLM-band eligible either (before, a blocked score equal to `llm-band-max` was also marked `LLM_BAND_ELIGIBLE`). | `er-rules-v2` | Consistency with the guard. |
| Band selection excludes `GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT` and `GIVEN_NAMES_DIFFER` (`GIVEN_NAME_BLOCKED`): no model answer overrules the given-name rule. | `er-adjudication-selection-v2` | Same findings. |
| The threshold sweep reapplies the given-name guard (`GIVEN_NAMES_DIFFER`) as it reapplies the source-ID guard. | evaluation code | Same findings. |
| Names: default-ignorables removed and NFKC applied before the capital-initial rule (`ＪＲ Smith` and `𝐉𝐑 Smith` parse as `JR Smith`). DOI and Semantic Scholar IDs: core `IdentifierText.clean` before ER-only prefixes are stripped. | `er-normalization-v2` | Findings D3 and R2 (core `IdentifierText`). |
| Adjudicated decisions are `match-decision-v2` with `MatchDecisionId.adjudicated` IDs. | core `match-decision-v2` | Finding R2 (core contract change by `domain-engineer`). |
| Blank, whitespace, or `__UNSET__` version keys fail closed naming the key (`er-policy.*-version`, every `er-adjudication` version key and the prompt resource, `evaluation.evaluation-version`). | loaders | Findings D-D3, D-D4, D-D5. |

Evaluation status: **er-v2 is not evaluated.** The Phase 5 human gate recorded that a given-name
guard (recommendation R1 of `er-v1-evaluation.md`) came from the er-v1 gold labels, so adopting it
needs a new policy version and a fresh gold sample. This change satisfies the first condition only.
The er-v1 gold labels cannot give an unbiased estimate for er-v2, and `EvaluateGoldSet` refuses
gold pairs decided under another policy version. A fresh er-v2 run, review queue, and
human-labeled sample (lifecycle stage L08) are required before any er-v2 metric is reported.
