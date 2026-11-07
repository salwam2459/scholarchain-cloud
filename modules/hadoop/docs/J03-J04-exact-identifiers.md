# J03 ExactIdentifierIndexJob and J04 ExactIdentifierJoinJob: contracts

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk B, step 2).
Code: `src/main/scala/scholarchain/hadoop/jobs/IdentifierJobs.scala`, identifier normalization in
core's `scholarchain.core.normalization.Identifiers` (`hadoop-identifiers-v1`, moved unchanged from
this module in Phase 5), and
records in `src/main/scala/scholarchain/hadoop/matching/MatchingRecords.scala`.

Purpose: extract and normalize exact identifiers, then join records that share one, before any
fuzzy blocking.

- J03 builds one index entry per normalized identifier and counts duplicates and conflicts.
- J04 turns the index into exact matches and exact conflicts. It passes the records with no exact
  link to J05.

Exact matches are evidence for entity resolution, not decisions.

Shared plumbing (input routing, rejects, driver, partitioner, codecs, idempotency) is described in
`J02-source-normalize.md` and `J01-dblp-extract.md`.

## Identifier normalization (core `Identifiers`, pure, unit-tested in core `IdentifiersSpec`)

| Scheme | Normalized form | Level |
|---|---|---|
| `doi` | core `Doi.normalize`: lower case, resolver and `doi:` prefixes stripped | work |
| `arxiv` | prefix, URL, and version suffix stripped (`arXiv:2101.00001v2` -> `2101.00001`); malformed IDs refused | work |
| `openalex-work` | prefix stripped, upper case, `W` letter checked | work |
| `dblp-key` | the dblp key (core work-ID normalization, trimmed) | work |
| `orcid` | core `Orcid.normalize`, check digit validated | person |
| `openalex-author` | `A` ID, prefix stripped, upper case | person |

The index key is `<scheme>|<normalized value>` (`Identifiers.key`). An identifier that does not
normalize is not posted, and is counted as `INVALID_IDENTIFIER_<SCHEME>`.

Semantic Scholar is not a selected Phase 4 source, so it has no scheme. PubMed and MAG IDs are kept
in `source-extras` (`externalIds`) but are not indexed. A new scheme is a change to `Identifiers`
and its tests.

## Configuration keys (all required; no defaults in code)

| Key | J03 | J04 | Meaning |
|---|---|---|---|
| `scholarchain.run-id`, `scholarchain.snapshot`, `scholarchain.hadoop.output-root`, `scholarchain.hadoop.snapshot.{openalex,crossref,orcid}` | yes | yes | as for J02. An input record whose snapshot is in none of the four labels is rejected. |
| `scholarchain.hadoop.j03.works.input` | yes | - | WorkRecord directories: J01 `works/` and J02 `works/` |
| `scholarchain.hadoop.j03.orcid-profiles.input` | yes | - | J02 `orcid-profiles/` |
| `scholarchain.hadoop.j03.doi-requests.input` | yes | - | J02 `doi-requests/` |
| `scholarchain.hadoop.j04.index.input` | - | yes | J03 `index/` |
| `scholarchain.hadoop.j04.works.input` | - | yes | the same WorkRecord directories as J03 |
| `scholarchain.hadoop.j03.reducers` / `scholarchain.hadoop.j04.reducers` | J03 | J04 | reducer count |
| `scholarchain.hadoop.identifier.max-postings` | yes (>= 2) | yes | J03: a larger identifier group is not indexed |
| `scholarchain.hadoop.reject.excerpt-chars`, `scholarchain.hadoop.team.oversize-threshold`, codecs | yes | yes | as for J01 |

`HadoopPipeline` (scope `full`) wires these inputs from the upstream job roots when they are not
set. Locally the values are 4 reducers each and `max-postings` 1000.

## J03 ExactIdentifierIndexJob

- **Input format, key, and value:** `TextInputFormat`, `LongWritable` and `Text` (one JSON line).
  The input kinds are `works`, `orcid-profiles`, and `doi-requests`.
- **Mapper (`ExactIdentifierIndexMapper`):** decodes the line. A WorkRecord goes through
  `Wire.decode` (parse and validate), and so does an OrcidProfile (core
  `scholarchain.core.resolution.OrcidProfile`; a missing `orcid` is `MISSING_KEY`, any other
  validator error `SCHEMA_FAILURE`). The hadoop-local DoiRequest goes through uPickle. The mapper then
  checks the snapshot and emits one posting per identifier:

  | Source record | Postings (`IdentifierPosting.kind`) |
  |---|---|
  | WorkRecord (DBLP, OpenAlex, Crossref) | `work`: `doi`, `arxiv`, and its own `dblp-key` or `openalex-work` ID |
  | each AuthorMention of the work | `mention`: `orcid`, and `openalex-author` for OpenAlex mentions |
  | OrcidProfile | `profile`: `orcid` |
  | DoiRequest | `request`: `doi` (source `DOI_REQUEST`, entity = the DBLP work ID) |

  | Map output key (`Text`) | Map output value (`Text`, JSON) |
  |---|---|
  | `K|<scheme>|<value>` | `IdentifierPosting(scheme, value, kind, entityId, source, sourceRecordId, workId)` |
  | `X|<input kind>|<file>@<offset>` | `StageReject` |

- **Combiner:** none. The reducer needs every posting to detect duplicates and conflicts.
- **Partitioner:** `TaggedKeyPartitioner`. All postings of one identifier meet in one reducer.
- **Reducer (`ExactIdentifierIndexReducer`):** handles one identifier.
  - Postings are deduplicated and sorted by (kind, source, entity). Removed copies count as
    `DUPLICATE_POSTINGS`.
  - **Oversize:** more distinct postings than `max-postings` gives `OVERSIZE_IDENTIFIER_GROUP` and
    one `OversizeIdentifier` record (`oversize-identifier-v1`) in `oversize-identifiers/`. The
    identifier is not indexed, so J04 links nothing through it.
  - **Conflict:** a work-level identifier (`doi`, `arxiv`, `openalex-work`, `dblp-key`) that one
    source gives to more than one work. J03 writes one `IdentifierConflict`
    (`identifier-conflict-v1`) per source
    to `conflicts/`, counts `CONFLICT_IDENTIFIERS`, and sets `conflict = true` on the index entry.
  - Otherwise J03 writes one `IdentifierIndexEntry` (`identifier-index-v1`: postings, non-request
    sources, conflict flag, provenance) to `index/scheme=<scheme>/`.
  - **DOI groups that hold a request** update the requested-DOI match counters:
    - `REQUESTED_DOIS`
    - `REQUESTED_WITH_{OPENALEX,CROSSREF,DBLP_WORK}`
    - `REQUESTED_MISSING_{OPENALEX,CROSSREF,BOTH}`
    - `REQUESTED_BY_SEVERAL_DBLP_KEYS`
  - Cleanup writes one `stats/` line with the reducer's largest identifier group.
- **Provenance:**
  - `sourceDataset = SCHOLARCHAIN` and `sourceRecordId = <scheme>|<value>`
  - `snapshot` and `runId` come from the run
  - `producer = hadoop.j03-exact-identifier-index` and `policyVersion = hadoop-identifiers-v1`
  - `derivedFrom` = the posting entity IDs, at most `max-postings`
- **Counters (group `scholarchain.j03`):**
  - input: `INPUT_RECORDS`, `INPUT_<KIND>`, `BLANK_LINES`
  - accepted: `MAP_ACCEPTED`, `POSTINGS_EMITTED`, `POSTINGS_<SCHEME>`, `IDENTIFIERS`,
    `INDEX_ENTRIES`, `INDEX_ENTRIES_<SCHEME>`, `CROSS_SOURCE_IDENTIFIERS`,
    `PROFILES_WITH_MENTIONS`
  - rejected: `MAP_REJECTED`, `REJECTED_RECORDS`, `REJECT_<code>` (including `REJECT_MISSING_KEY`
    and `REJECT_SCHEMA_FAILURE`), `INVALID_IDENTIFIER_<SCHEME>`
  - duplicate, conflict, and oversize: `DUPLICATE_POSTINGS`, `CONFLICT_IDENTIFIERS`,
    `OVERSIZE_IDENTIFIER_GROUP`
  - the requested-DOI counters above

  The counters report adds `requestedDoiMatchRates` and `largestIdentifierGroup`.
- **Reject conditions** (`rejects/schema=hadoop-stage-reject-v1/input=<kind>/`):

  | Code | Condition |
  |---|---|
  | `MISSING_KEY` | a WorkRecord line with no `workId` |
  | `SCHEMA_FAILURE` | not JSON, or not a valid record of its kind |
  | `SNAPSHOT_MISMATCH` | the record's snapshot is not one of the run's snapshot labels |

- **Expected number of reducers:** `scholarchain.hadoop.j03.reducers`. Locally 4. Output scales
  with distinct identifiers, about 2 to 4 per work.
- **Prefixes:** the output is `<root>/j03-exact-identifier-index/snapshot=<s>/run_id=<t>/`. It
  contains `index/scheme=<scheme>/`, `conflicts/`, `oversize-identifiers/`,
  `rejects/schema=hadoop-stage-reject-v1/`, `stats/`, `_SUCCESS`, and `_reports/counters.json`.

## J04 ExactIdentifierJoinJob

A reduce-side join keyed by entity ID.

- **Input:** the input kinds are `index` (J03 index entries) and `works` (WorkRecord lines). The
  input key and value are `LongWritable` and `Text`.
- **Mapper (`ExactIdentifierJoinMapper`):**
  - For each index entry, take the postings other than requests. For every posting pair (i < j)
    whose `kindOf` is defined, the mapper emits one link half under each endpoint. `kindOf` gives:
    - `WORK_WORK` for works from **different** sources. Works of one source are never linked.
    - `MENTION_MENTION` for two mentions.
    - `MENTION_PROFILE` for a mention and a profile.
  - If the entry has `conflict = true`, `WORK_WORK` pairs are skipped and counted
    (`LINKS_SKIPPED_CONFLICT`). Mention links through it still count.
  - For each WorkRecord, the mapper emits one stub for the work and one `MentionContext` stub per
    author mention.

  | Map output key (`Text`) | Map output value (`Text`) |
  |---|---|
  | `E|<entity ID>` | `LinkHalf(self, selfKind, selfSource, other, otherKind, otherSource, identifier)` JSON |
  | `E|<work ID>` | `W` + WorkRecord JSON (the stub) |
  | `E|<mention ID>` | `M` + `MentionContext` JSON (`mention-context-v1`: name, ORCID, OpenAlex author key, title, year, venue, sorted coauthor names, team size) |
  | `X|<input kind>|<file>@<offset>` | `StageReject` |

- **Combiner:** none.
- **Partitioner:** `TaggedKeyPartitioner`. Each entity's stub and all of its link halves meet in
  one reducer.
- **Reducer (`ExactIdentifierJoinReducer`):** handles one entity.
  - Link halves are grouped by the other entity. Each match is written once, from the endpoint
    whose ID sorts first. It becomes one `ExactMatch` (`exact-match-v1`, with `entityA < entityB`)
    in `exact-matches/kind=<kind>/`. Its `identifiers` are the **distinct**, sorted identifiers
    shared by the pair. When the same index entry arrives twice (duplicate input), or two
    identifiers link one pair, the result is still one match.
  - **Exact conflict:** a work linked to more than one distinct work of one other source (through
    different, non-conflicting identifiers). It writes one `ExactConflict` (`exact-conflict-v1`:
    the entity, the other source, the sorted other works, the sorted identifiers, and provenance)
    to `exact-conflicts/`, and counts `EXACT_CONFLICT`. The matches are still emitted, and entity
    resolution decides between them.
  - **Stubs:**
    - A work stub with no work link is written unchanged to `unmatched/works/`.
    - A mention stub with no link is written to `unmatched/mentions/`.
    - `MATCHED_*` and `UNMATCHED_*` count each per source.
- **Provenance** of matches and conflicts:
  - `sourceDataset = SCHOLARCHAIN` and `sourceRecordId = <a>|<b>` (or the entity)
  - `producer = hadoop.j04-exact-identifier-join` and `policyVersion = hadoop-identifiers-v1`
  - `derivedFrom` = the entity IDs

  A `MentionContext` keeps its work's source dataset and source record ID.
- **Counters (group `scholarchain.j04`):**
  - input: `INPUT_RECORDS`, `INPUT_<KIND>`, `BLANK_LINES`
  - accepted: `MAP_ACCEPTED`, `LINK_HALVES`, `ENTITY_STUBS`, `ENTITIES`, `EXACT_MATCHES`,
    `EXACT_MATCHES_{WORK_WORK,MENTION_MENTION,MENTION_PROFILE}`
  - rejected: `MAP_REJECTED`, `REJECTED_RECORDS`, `REJECT_<code>`
  - conflict: `LINKS_SKIPPED_CONFLICT` (J03 conflicts) and `EXACT_CONFLICT` (J04 conflicts)
  - `{MATCHED,UNMATCHED}_{WORKS,MENTIONS}_{DBLP,OPENALEX,CROSSREF}`

  The counters report adds `exactMatchRates` per source.
- **Reject conditions** (`rejects/schema=hadoop-stage-reject-v1/input=<kind>/`):
  - `SCHEMA_FAILURE`: an index line that is not an `IdentifierIndexEntry`
  - `MISSING_KEY`, `SCHEMA_FAILURE`, `SNAPSHOT_MISMATCH`: WorkRecord lines, as in J03
- **Expected number of reducers:** `scholarchain.hadoop.j04.reducers`. Locally 4. Keys are works
  plus mentions, about 4 to 5 times the number of works.
- **Prefixes:** the output is `<root>/j04-exact-identifier-join/snapshot=<s>/run_id=<t>/`. It
  contains `exact-matches/kind=<kind>/`, `exact-conflicts/`, `unmatched/works/`,
  `unmatched/mentions/`, `rejects/schema=hadoop-stage-reject-v1/`, `_SUCCESS`, and
  `_reports/counters.json`.

## Codec and idempotency (both jobs)

As for J01 and J02. Map output uses the intermediate codec (locally `DefaultCodec`), and final
output uses the output codec (locally `GzipCodec`). The root is a function of output root, job,
snapshot, and run ID. A finished root is reused, and a partial root is refused. Reducers sort their
values, so the logical output does not depend on the reducer count. This is tested with 2 and 3
reducers for J03.

## Test fixtures

- `MatchingUnitSpec`: DOI, arXiv, OpenAlex, ORCID, and dblp normalization.
- `ChainSpec` "J03" (full pipeline on the synthetic DBLP and enrichment files):
  - `SYNTH.Alpha` and `synth.alpha` meet on one DOI with sources CROSSREF, DBLP, and OPENALEX.
  - An ORCID entry holds both mention and profile postings.
  - Requested DOIs: 3 requested, 2 with OpenAlex, 1 with Crossref, 1 with a DBLP work, and 1
    missing from both.
  - OpenAlex gives arXiv `0000.00001` to W100 and W200, which is 1 `CONFLICT_IDENTIFIERS`.
- `ChainSpec` "J04 exact matches" (same pipeline):
  - W100 links to DBLP Alpha by DOI only.
  - `LINKS_SKIPPED_CONFLICT = 2` (Beta-W100 and Beta-W200).
  - No match uses an `arxiv|` identifier.
  - Alpha is matched, and W200 is unmatched.
- `ChainSpec` "J04 conflict and duplicates" runs J04 alone on hand-built index entries:
  - DOI X-W1 is listed twice, arXiv links X-W2, a J03-flagged arXiv covers Y/W3/W4, and an ORCID
    links 2 mentions and 1 profile. One line is malformed.
  - Expected counters: `EXACT_CONFLICT = 1`, `EXACT_MATCHES = 5` (2 work-work, 1 mention-mention,
    2 mention-profile), `LINK_HALVES = 12`, `LINKS_SKIPPED_CONFLICT = 2`, and 1
    `SCHEMA_FAILURE` reject under `input=index/`.
  - Expected records: one `ExactConflict` (X, OPENALEX, [W1, W2], [arxiv, doi]), and one X-W1
    match with a single identifier, despite the duplicated entry.
  - The test fails if the J04 conflict detection or the identifier deduplication is removed. Both
    mutations were checked.
