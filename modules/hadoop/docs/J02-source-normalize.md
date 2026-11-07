# J02 SourceNormalizeJob: contract

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk B, step 2).
Code: `src/main/scala/scholarchain/hadoop/jobs/SourceNormalizeJob.scala` (driver
`scholarchain.hadoop.jobs.SourceNormalizeJob`) and the normalizers in
`src/main/scala/scholarchain/hadoop/sources/SourceNormalizers.scala`
(`hadoop-source-normalization-v2`). Normalized names, titles, and name-keyed institution IDs come
from core's `scholarchain.core.normalization.TextNormalization` (`hadoop-normalization-v2`, moved
unchanged from this module in Phase 5, which removes default-ignorable characters such
as zero width space and soft hyphen from keys; see `J01-dblp-extract.md`).

Purpose: normalize the bounded DOI-driven enrichment subsets (Phase 4 scope decisions 1 and 8) into
core records without losing source-specific IDs. There is one normalizer per selected dataset
(OpenAlex, Crossref, ORCID), plus parsers for the DBLP DOI-request rows and the fetchers' status
rows. Every line is either accepted, skipped and counted (header row, `ok` status row, blank line),
or written to a versioned reject output. Nothing is dropped silently.

Shared with J03 to J06 and J09 (`jobs/ChainCommon.scala`, `common/ChainSettings.scala`):
- `ChainJob.configure`: `TextInputFormat`, recursive input listing, one mapper and one reducer
  class, no combiner
- `RoutedLineMapper`: input-kind routing, the line-size bound, and reject emission
- `ChainReducer`: values sorted before use, `MultipleOutputs`, reject and stats writing
- the driver, partitioner, codecs, and idempotency rule of J01 (`common.JobDriver`,
  `TaggedKeyPartitioner`; see `J01-dblp-extract.md`)

## Configuration keys (all required; no defaults in code)

| Key | Meaning |
|---|---|
| `scholarchain.run-id`, `scholarchain.snapshot`, `scholarchain.hadoop.output-root` | as for J01. The run snapshot (the DBLP anchor snapshot) names the output path. |
| `scholarchain.hadoop.snapshot.{openalex,crossref,orcid}` | per-source snapshot labels, written into record provenance |
| `scholarchain.hadoop.j02.openalex.input` | OpenAlex subset `works.jsonl` files (comma-separated) |
| `scholarchain.hadoop.j02.crossref.input` | Crossref subset `works.jsonl` files |
| `scholarchain.hadoop.j02.orcid.input` | ORCID subset `orcid-minimized.jsonl` files |
| `scholarchain.hadoop.j02.doi-requests.input` | slice `dois.tsv` files (DBLP requests) |
| `scholarchain.hadoop.j02.fetch-status.{openalex,crossref,orcid}.input` | the fetchers' `status.tsv` files |
| `scholarchain.hadoop.j02.reducers` | reducer count |
| `scholarchain.hadoop.source.max-line-bytes` | a longer line is rejected as `OVERSIZE_RECORD` |
| `scholarchain.hadoop.reject.excerpt-chars`, `scholarchain.hadoop.team.oversize-threshold`, `scholarchain.hadoop.intermediate-codec`, `scholarchain.hadoop.output-codec` | as for J01 |

A path listed under two input kinds is refused, because each split must map to exactly one kind.

## Input format, key, and value

- `TextInputFormat` over all seven input kinds. A `.gz` file is one split. Plain files split on
  line boundaries, and every input is line-oriented (JSON lines or TSV), so no record spans a split.
- Input: `LongWritable` (byte offset) and `Text` (one line).
- The mapper resolves its split's input kind once at setup (`InputRouting`: the configured path
  that equals the file or is the longest directory prefix of it). A file that matches no kind fails
  the task.

## Mapper (`SourceNormalizeMapper`)

The normalizer for the line's input kind returns `Accepted(bundle)`, `Rejected(code, key,
reasons)`, or `Skipped(code)`:

| Input kind | Normalizer | Accepted record key |
|---|---|---|
| `openalex` | `SourceNormalizers.openAlex`: envelope (`requested_doi`, `http_status`, `record`), then the work object | `OPENALEX|<W id>` |
| `crossref` | `SourceNormalizers.crossref`: same envelope, then the work object | `CROSSREF|<normalized DOI>` |
| `orcid` | `SourceNormalizers.orcid`: envelope (`requested_orcid`, `http_status`, `record`), then the minimized record | `ORCID|<ORCID iD>` |
| `doi-requests` | `SourceNormalizers.doiRequest`: 5 TSV columns (`doi, dblp_key, record type, year, author count`). The header row is skipped. | `DOI_REQUEST|<doi>|<dblp key>` |
| `status-*` | `SourceNormalizers.fetchStatus`: `item, state, http, attempts, retrieved_at_utc`. `ok` rows are only counted. | `FETCH_GAP|<source>|<item>` |

| Map output key (`Text`) | Map output value (`Text`, JSON) |
|---|---|
| `R|<record key>` | `SourceCandidate(bundle, input file, offset)`: the work, extras, abstract, profile, request, or gap |
| `V|<venue ID>` | core `Venue` |
| `I|<institution ID>` | core `Institution` |
| `T|<topic ID>` | core `Topic` |
| `X|<partition>|<file>@<offset>` | `StageReject`. The partition is `openalex`, `crossref`, `orcid`, `doi-requests`, or `fetch-status`. An `OVERSIZE_RECORD` reject uses the input kind instead (for example `status-orcid`). |

What each normalizer preserves (each is unit-tested in `SourceNormalizersSpec`):
- OpenAlex:
  - the `W` ID (the core `WorkId` namespace `openalex`), DOI, and arXiv ID
  - authors in order, with OpenAlex author IDs (`sourcePersonKey`) and ORCIDs
  - institutions (ROR when present) and topics with scores, in `source-extras`
  - the venue, and the abstract (rebuilt from the inverted index, in `abstracts/`)
  - every external ID
- Crossref:
  - its own normalized DOI as the record key
  - authors with ORCID and raw affiliations, and consortium names used as author names
  - the venue (container title)
  - the abstract (JATS tags stripped, in `abstracts/`)
- ORCID:
  - the iD, names, and employments, with ROR IDs or name-keyed institutions
  - the `self` work DOIs
- Join rule: OpenAlex and Crossref works join DBLP on the **requested** DOI (`WorkRecord.doi`).
  When the source returns a different DOI, `DOI_MISMATCH_REQUESTED_USED` is counted, and the
  returned DOI is kept in `source-extras` (`returnedDoi`, `doiMatch = false`).
- Every produced core record is checked by core's validator. Any error rejects the line as
  `SCHEMA_FAILURE`. Field-level problems that do not invalidate the record are counted as issues
  (`<SOURCE>_<ISSUE>`) and do not cause a reject.

## Combiner

None. Values are compared whole for duplicate and conflict detection.

## Partitioner

`TaggedKeyPartitioner` (a stable 31-polynomial hash of the key bytes, modulo the reducer count).
All copies of one source record, venue, institution, or topic meet in one reducer.

## Reducer (`SourceNormalizeReducer`)

The input is `Text` and `Iterable[Text]`. The values are sorted first, so the output never depends
on shuffle order. The output is `NullWritable` and `Text` (JSON lines) through `MultipleOutputs`.

- **`R|` keys**
  - Copies are grouped by a content signature, with the request-specific fields blanked
    (`doi`, `requestedDois`, `doiMatch`, `retrievedAtUtc`, `derivedFrom`).
  - **One signature:** the record is accepted once, and extra copies count as
    `DUPLICATE_RECORDS`. One work fetched for several requested DOIs is one record. Its requested
    DOIs are merged (`MERGED_REQUESTED_DOIS`) and sorted. `WorkRecord.doi` is the returned DOI when
    it is one of the requested ones, and otherwise the smallest requested DOI.
  - **Several signatures:** `CONFLICT_KEYS` += 1, and every copy is rejected as
    `DUPLICATE_KEY_CONFLICT`.
  - **Write through the core validators:** the merged `WorkRecord` and its `AuthorMention`s
    (`SourceNormalizeJob.encodeWork`) and the merged `OrcidProfile`
    (`SourceNormalizeJob.encodeProfile`) are written only through `Wire.encodeValid`. A record that
    fails is not written: it is rejected as `SCHEMA_FAILURE` (one reject at the first copy's
    location, `REJECT_SCHEMA_FAILURE` += 1), and `ACCEPTED_RECORDS` counts only written records.
    The mapper already validates every produced core record (the ORCID profile included), so on
    valid inputs this reject is a guard and stays 0.
- **`V|`, `I|`, `T|` keys:** the most frequent JSON wins, with ties going to the smallest.
  `ENTITY_NAME_VARIANTS` counts the losing variants.
- **`X|` keys:** sorted and written to rejects.

| Output directory | Record (schema) |
|---|---|
| `works/source=<openalex or crossref>/` | core `WorkRecord` |
| `author-mentions/source=<s>/` | core `AuthorMention` |
| `source-extras/source=<s>/` | `SourceWorkExtras` (`source-work-extras-v1`) |
| `abstracts/source=<s>/` | `SourceAbstract` (`source-abstract-v1`); untrusted text, kept as data |
| `orcid-profiles/` | core `OrcidProfile` (`scholarchain.core.resolution`, `orcid-profile-v1`; same wire shape as the Phase 4 stand-in) |
| `doi-requests/` | `DoiRequest` (`doi-request-v1`) |
| `fetch-gaps/source=<s>/` | `FetchGap` (`fetch-gap-v1`): requested but not fetched (a miss, or `error-too-large`) |
| `venues/`, `institutions/`, `topics/` | core `Venue`, `Institution`, `Topic` |
| `rejects/schema=hadoop-stage-reject-v1/source=<partition>/` | `StageReject` |

## Provenance on each output record

- `sourceDataset`: `OPENALEX`, `CROSSREF`, `ORCID`, or `DBLP` (for DOI requests)
- `sourceRecordId`: the W ID, DOI, ORCID iD, dblp key, or status item
- `snapshot`: the per-source snapshot label, or the run snapshot for DOI requests
- `runId`: the run ID
- `producer`: `hadoop.j02-source-normalize`
- `policyVersion`: `hadoop-source-normalization-v2+hadoop-normalization-v2`, which names both the
  source normalizer version and the text-normalization version that derived the keys and IDs
  (`SourceNormalizers.PolicyVersion`). v1 records said only `hadoop-source-normalization-v1`;
  their normalized names, titles, and name-keyed institution IDs came from
  `hadoop-normalization-v1`, so they can differ from v2 for text with invisible characters.
- `derivedFrom`: `doi:<requested DOI>`, one per requested DOI

## Counters (group `scholarchain.j02`; every name is registered at setup, so zeros are reported)

- **Input:**
  - `INPUT_RECORDS` and `INPUT_<KIND>`
  - `BLANK_LINES`, `HEADER_ROW`, and `FETCH_OK` (skips, counted only)
- **Accepted:**
  - `MAP_ACCEPTED` and `ACCEPTED_RECORDS`
  - `ACCEPTED_{OPENALEX,CROSSREF,ORCID,DOI_REQUEST,FETCH_GAP}`
  - `MENTIONS_{OPENALEX,CROSSREF}`
  - `VENUES_EMITTED`, `INSTITUTIONS_EMITTED`, `TOPICS_EMITTED`, `ABSTRACTS_EMITTED`
- **Rejected:**
  - `MAP_REJECTED` and `REJECTED_RECORDS`
  - `REJECT_<code>` for each code below. `REJECT_MISSING_KEY` and `REJECT_SCHEMA_FAILURE` are the
    missing-key and schema-failure counters.
- **Duplicate and conflict:** `DUPLICATE_RECORDS`, `MERGED_REQUESTED_DOIS`, `CONFLICT_KEYS`,
  `ENTITY_NAME_VARIANTS`
- **Field issues:** `<OPENALEX|CROSSREF|ORCID>_<ISSUE>`, where the issue is one of:
  - `DOI_MISMATCH_REQUESTED_USED`, `RETURNED_DOI_MISSING`, `YEAR_MISSING`
  - `ORCID_INVALID_DROPPED`, `OPENALEX_AUTHOR_ID_INVALID_DROPPED`
  - `INSTITUTION_DROPPED`, `TOPIC_DROPPED`, `VENUE_MISSING`, `NO_AUTHORS`
  - `ABSTRACT_KEPT`, `PROFILE_WORK_DOI_INVALID_DROPPED`
- **Fetch gaps:** `FETCH_GAP_OPENALEX_MISS`, `FETCH_GAP_CROSSREF_MISS`,
  `FETCH_GAP_ORCID_ERROR_TOO_LARGE` (a state the fetcher writes)

The counters report also holds `snapshots` and `joinHazards`. `joinHazards` lists the returned DOIs
that differ from the requested one, the requested DOIs that were not fetched, and the discarded
ORCID records, each with its handling.

## Reject conditions

All rejects go to `rejects/schema=hadoop-stage-reject-v1/source=<partition>/`. The directory name is
the partition in lower case, with every character other than a letter or digit replaced by `_`
(for example `source=doi_requests`, `source=fetch_status`).

| Code | Condition |
|---|---|
| `MALFORMED_JSON` | the line is not a JSON object |
| `UNSUPPORTED_ENVELOPE` | `http_status` is not 200, or `record` is missing |
| `MISSING_KEY` | no usable `requested_doi` or `requested_orcid`, no valid OpenAlex W ID or Crossref DOI, or a DOI-request row whose DOI or dblp key is invalid |
| `MISSING_TITLE` | the work has no title |
| `MISSING_AUTHOR_NAME` | an author entry has no usable name |
| `ORCID_MISMATCH` | the returned record is for another iD than the one requested |
| `SCHEMA_FAILURE` | a produced core record (WorkRecord, AuthorMention, Venue, Institution, Topic, OrcidProfile) fails core validation, in the mapper or, after the merge, in the reducer |
| `OVERSIZE_RECORD` | the line is longer than `source.max-line-bytes` |
| `MALFORMED_ROW` | a TSV row with the wrong column count |
| `DUPLICATE_KEY_CONFLICT` | several different records share one record key (every copy) |

Each reject holds the job, code, reasons, source, source record ID (when known), input file,
offset, a bounded excerpt of the line (untrusted data), and provenance.

## Expected number of reducers

`scholarchain.hadoop.j02.reducers`. Locally 4. The subsets are bounded at about 200 records per
source, so one reducer would also do. With full OpenAlex or Crossref snapshots (not in scope), size
by works.

## Input and output prefixes (local path or `s3://`)

- Input: the `datasets/downloads/subsets/dblp-sha256=<h>/n=<n>_rule=<r>/` subset files (dataset-engineer).
- Output: `<root>/j02-source-normalize/snapshot=<s>/run_id=<t>/`. It contains the directories
  above, `_SUCCESS`, and `_reports/counters.json`.

## Compression codec

Map output uses `scholarchain.hadoop.intermediate-codec` (locally `DefaultCodec`). Final output
uses `scholarchain.hadoop.output-codec` (locally `GzipCodec`).

## Idempotency rule

- The same as J01 (`JobDriver`). The root is a function of output root, job name, snapshot, and
  run ID.
- A finished root is reused. A partial root is refused and never deleted.
- Given the same input lines, the logical output (the sorted lines of every directory) is the same
  for any reducer count. This is tested with 1 and 2 reducers.

## Test fixture

- `SourceNormalizersSpec` covers the pure normalizers (`sources/SourceFixtures.scala`, synthetic
  envelopes): every reject code, partial records, abstract rebuilding, and determinism.
- `ChainSpec` "J02" runs the full pipeline on synthetic files. They hold:
  - 2 OpenAlex files that share one work (a duplicate) and include `{not json`
  - 1 Crossref work
  - 2 ORCID lines, one of them a mismatch
  - 3 DOI requests and their status rows

  Expected results:
  - accepted: OpenAlex 2, Crossref 1, ORCID 1, DOI requests 3
  - 1 duplicate and 1 header row
  - rejects `MALFORMED_JSON` and `ORCID_MISMATCH`, written under `source=openalex/` and
    `source=orcid/`
  - 1 `OPENALEX_DOI_MISMATCH_REQUESTED_USED`, where W200 joins on its requested DOI
  - fetch gaps: OpenAlex miss 1, Crossref miss 2, ORCID `error-too-large` 1
