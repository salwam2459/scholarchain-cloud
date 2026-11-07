# Entity-resolution policy er-v1

Owner: entity-resolution-engineer. Status: implemented (Phase 5, chunk A3). Not yet evaluated.
There is no gold set yet. These values are a priori and must be evaluated on human-reviewed labels
(stage L08) before anyone relies on them.

Code: `src/main/scala/scholarchain/er/`. Policy values: `src/main/resources/scholarchain/er/er-policy-v1.conf`.

## Versions

| Item | Version | Where |
|---|---|---|
| Policy (thresholds and weights, decision `policyVersion`) | `er-v1` | config `scholarchain.entity-resolution.policy-version` and `er-policy.policy-version`, which must be equal |
| Decision rules | `er-rules-v1` | `ErPolicy.RulesVersion`, checked against `er-policy.rules-version` |
| Features | `er-features-v1` | `ResearcherFeatures.Version`, checked against `er-policy.feature-version` |
| Exact-ID rules | `er-exact-id-rules-v1` | `ExactIds.Version` |
| Normalization additions | `er-normalization-v1` | `ErNormalization.Version`, built on core `hadoop-normalization-v2` and `hadoop-identifiers-v1` |
| LLM model and prompt | none | er-v1 makes no LLM call. `modelVersion` and `promptVersion` are empty. |

Decision provenance records `er-v1+er-rules-v1+er-features-v1+er-exact-id-rules-v1+er-normalization-v1`.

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
   never overrules a source that separated the two people.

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
| `llm-band-min`, `llm-band-max` | 0.65, 0.93 | Example value in the course spec. It covers the upper half of the unresolved range, where one more piece of evidence decides. It only marks candidates (`LLM_BAND_ELIGIBLE`); er-v1 adjudicates nothing. |
| `max-adjudications-per-run` | 500 | A cost bound for the later adjudication chunk. Unused by er-v1. |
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
- `_reports/summary.json`, with counts per kind, outcome, and path, the unresolved rate, LLM-band
  counts, and reason codes;
- `_SUCCESS`.

The run ID is core `RunId.of("entity-resolution.decide", provenance version, input digest, policy
digest, nonce)`. Given the same inputs, nonce, and `--decided-at`, the output is byte-identical.

## Known limits

- Semantic Scholar IDs and repository URLs have rules and tests but no data, because no Phase 4
  contract carries them.
- Affiliation evidence exists only where both mentions have ORCID profiles. Rule 1 or 2 decides
  those pairs first.
- Citation-neighborhood evidence is unavailable.
- Different ORCIDs always give CONFLICT, including the common case of two different people with the
  same name. The `CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE` reason code separates that case for
  review.
