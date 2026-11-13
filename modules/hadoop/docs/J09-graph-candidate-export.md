# J09 GraphCandidateExportJob: contract

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk B, step 2).
Code: `src/main/scala/scholarchain/hadoop/jobs/GraphCandidateExportJob.scala` (driver
`scholarchain.hadoop.jobs.GraphCandidateExportJob`).

Purpose: the last Hadoop stage. It collects every prepared record of J01 to J08 into one
partitioned, Spark-ready export: the curated MapReduce output from the Phase 4 data flow. The export
carries one table manifest. Spark reads only `export/` and the manifest, and never reparses raw
data or reaches into upstream job directories.

- Records are copied **unchanged**: the line as read, so each record keeps the provenance of the
  job that produced it.
- J09 only validates, deduplicates, detects conflicts, and partitions. The one exception is the
  derived `author-affiliations` table (Phase 9), which J09 builds from `source-extras`.

Shared plumbing (input routing, rejects, driver, partitioner, codecs, idempotency) is described in
`J02-source-normalize.md` and `J01-dblp-extract.md`.

## Tables

| Table | Upstream directory (wired by `HadoopPipeline`) | Record and schema | Contract | Partition column | Record ID |
|---|---|---|---|---|---|
| `works` | J01 `works/`, J02 `works/` | `WorkRecord` | core | `source` | work ID |
| `author-mentions` | J01 `author-mentions/`, J02 `author-mentions/` | `AuthorMention` | core | `source` | mention ID |
| `venues` | J01 `venues/`, J02 `venues/` | `Venue` | core | `namespace` | venue ID |
| `institutions` | J02 `institutions/` | `Institution` | core | `namespace` | institution ID |
| `topics` | J02 `topics/` | `Topic` | core | `namespace` | topic ID |
| `teams` | J07 `teams/` | `MentionPublicationTeam` | core | `year` | work ID |
| `author-paper` | J07 `author-paper/` | `AuthorPaperRecord` | core | `year` | `mention|work` |
| `pair-candidates` | J08 `pair-candidates/` | `MentionPairCandidate` | core | `year` | `mentionA|mentionB|work` |
| `work-links` | J01 `work-links/` | `DblpWorkLinks` | hadoop-local | `source` | work ID |
| `source-extras` | J02 `source-extras/` | `SourceWorkExtras` | hadoop-local | `source` | work ID |
| `abstracts` | J02 `abstracts/` | `SourceAbstract` | hadoop-local | `source` | work ID |
| `orcid-profiles` | J02 `orcid-profiles/` | `OrcidProfile` | core | `source` | researcher ID |
| `exact-matches` | J04 `exact-matches/` | `ExactMatch` | hadoop-local | `kind` | `entityA|entityB` |
| `match-candidates` | J06 `candidates/` | `MatchCandidate` | core | `kind` | candidate key |
| `author-affiliations` | none: derived by J09 from accepted `source-extras` lines (Phase 9) | `AuthorAffiliation` (`author-affiliation-v1`) | core | `source` | mention ID |

- `year` is `unknown` when the record has no year.
- Each table's schema version is the current core `SchemaVersions` value, or the hadoop-local
  `SchemaVersion` constant. The manifest lists the version for each table. Since Phase 5,
  `orcid-profiles` and `match-candidates` are core contracts (`scholarchain.core.resolution`):
  they are decoded with `Wire.decode` (parse and validate) and the manifest lists their contract
  as `core`. Their schema versions (`orcid-profile-v1`, `hadoop-match-candidate-v1`) and record
  JSON are unchanged.
- `author-affiliations` is the only derived table (see "Derived table `author-affiliations`"
  below). Its manifest entry has `"derivedFrom": "source-extras"`, and it has no input key.
- Not exported: match decisions. Entity resolution has produced none yet; the manifest records
  this under `notExported`.
- Not exported: J03 to J06 diagnostics (index, conflicts, oversize records, blocks) and every
  reject directory. They stay in their job roots.

## Configuration keys (all required; no defaults in code)

| Key | Meaning |
|---|---|
| `scholarchain.run-id`, `scholarchain.snapshot`, `scholarchain.hadoop.output-root`, `scholarchain.hadoop.snapshot.{openalex,crossref,orcid}` | as for J02. An input record whose `provenance.snapshot` is in none of the four labels is rejected. |
| `scholarchain.hadoop.j09.input.<table>` | one key per input table above, so every table except `author-affiliations` (comma-separated directories). In the pipeline, a table with no upstream directory points at an empty placeholder under `<root>/pipeline/.../_empty-input-<n>`. |
| `scholarchain.hadoop.j09.reducers` | reducer count |
| `scholarchain.hadoop.reject.excerpt-chars`, `scholarchain.hadoop.team.oversize-threshold`, codecs | as for J01 |

## Input format, key, and value

`TextInputFormat` over every table directory, with recursive listing, so the J02 `source=<s>/`
and J04 `kind=<k>/` subdirectories are read. Gzip parts are one split each. The input key and value
are `LongWritable` and `Text`, one JSON line. The split's input kind is the table name.

## Mapper (`GraphCandidateExportMapper`)

The mapper parses the line with the table's parser:
- Core records go through `Wire.decode`, which parses and runs core validation.
- Hadoop-local records go through uPickle.

The parser yields the record ID and partition value. The mapper then checks
`provenance.snapshot` against the run's snapshot labels.

| Map output key (`Text`) | Map output value (`Text`) |
|---|---|
| `R|<table>|<partition value>|<record ID>` | the input line, unchanged |
| `X|<table>|<file>@<offset>` | `StageReject` JSON |
| `R|author-affiliations|<source>|<mention ID>` | `AuthorAffiliation` JSON (`Wire.encode`), derived from an accepted `source-extras` line |

## Derived table `author-affiliations` (Phase 9)

- Schema `author-affiliation-v1`, core record `scholarchain.core.AuthorAffiliation`. Path
  `export/author-affiliations/source=<openalex|crossref>/part-r-<n>.gz`. Record ID: mention ID.
- Code: `scholarchain.hadoop.sources.AffiliationExport.derive` (pure, no Hadoop runtime), called
  by the J09 mapper for every `source-extras` line that passed the table parser and the snapshot
  check. It reads the `affiliations` entries (`MentionAffiliation`) that J02 already extracted.
- One record per entry whose canonical lists are not both empty:
  - `institutionIds` = `AuthorAffiliation.canonicalInstitutionIds(entry.institutionIds)`
  - `rawAffiliations` = `AuthorAffiliation.canonicalRawAffiliations(entry.rawAffiliations)`
    (this cleans the Crossref names, and sorts and deduplicates the OpenAlex strings)
  - `mentionId`, `position` from the entry; `workId`, `source`, `sourceRecordId` from the extras
    record. `source` is the extras `source` token decoded with `SourceType.fromWire`.
  - Provenance: `sourceDataset` = `source`, `sourceRecordId` and `snapshot` of the extras record,
    the J09 run ID, producer `hadoop.j09-graph-candidate-export`, the extras record's
    `policyVersion` (the J02 normalization policy that extracted the affiliations), and
    `derivedFrom` = the work ID.
- An entry with no affiliation after canonicalization (for example only blank strings or only
  malformed institution IDs) writes no record and counts `AFFILIATION_MENTIONS_WITHOUT_AFFILIATION`.
- Each built record goes through the core validator before it is emitted. A record that fails is
  rejected as `SCHEMA_FAILURE` under `rejects/schema=hadoop-stage-reject-v1/table=author_affiliations/`,
  with the record JSON as the excerpt and the validation messages as reasons, and counts
  `AFFILIATION_RECORDS_REJECTED`. An extras record whose `source` is not a `SourceType` token gives
  one reject (excerpt: the extras line), also counted there. The extras record itself is still
  exported to `source-extras`.
- The reducer treats derived records like every table: identical copies (for example two identical
  extras lines) are written once, and different records with one mention ID are a
  `DUPLICATE_KEY_CONFLICT`. Because derivation happens in the mapper, two different extras lines
  with one work ID (an extras conflict) still export their affiliation records when those records
  are identical.
- Determinism: canonical lists are sorted, records are emitted in mention-ID order, and the JSON
  is the uPickle encoding of the case class, so the table is independent of input order and
  reducer count (covered by the `ChainSpec` determinism test, which compares all of `export/`).

## Combiner

None. The reducer must compare every copy whole.

## Partitioner

`TaggedKeyPartitioner` on the whole key. All copies of one record of one table meet in one reducer.
Because the table and partition value are in the key, each partition directory receives at most one
part file per reducer.

## Reducer (`GraphCandidateExportReducer`)

The reducer handles one record of one table. Its values are sorted first.

- Identical copies: written once. Extra copies count as `DUPLICATE_RECORDS`.
- Different lines with one record ID: `CONFLICT_KEYS` += 1, and every distinct line is rejected as
  `DUPLICATE_KEY_CONFLICT`. None is exported.
- Otherwise the line goes to `export/<table>/<partition column>=<value>/part-r-<n>` (gzip).
  `EXPORTED_RECORDS` and `EXPORTED_<TABLE>` count it.

After the job, the driver writes `_reports/export-manifest.json` (`hadoop-export-manifest-v1`). It
holds:
- the run ID, the run snapshot, and the record snapshots
- the format
- per table: path, schema version, contract (core or hadoop-local), partition column, and record
  count (from `EXPORTED_<TABLE>`)
- `notExported`

## Provenance

- Exported records keep their producer's provenance:
  - `sourceDataset` and `sourceRecordId` of the source record
  - `snapshot` and `runId`
  - `producer`, `policyVersion`, and `derivedFrom`
- Every exported record has the run's run ID (tested).
- The manifest ties the export to the run ID and the snapshots.

## Counters (group `scholarchain.j09`)

- input: `INPUT_RECORDS`, `INPUT_<TABLE>`, `BLANK_LINES`
- accepted: `MAP_ACCEPTED`, `EXPORTED_RECORDS`, `EXPORTED_<TABLE>`
- rejected: `MAP_REJECTED`, `REJECTED_RECORDS`, `REJECT_SCHEMA_FAILURE`, `REJECT_SNAPSHOT_MISMATCH`
  (`REJECT_OVERSIZE_RECORD` is registered, but J09 sets no line bound, so it stays 0)
- duplicate and conflict: `DUPLICATE_RECORDS`, `CONFLICT_KEYS`, `REJECT_DUPLICATE_KEY_CONFLICT`
- `author-affiliations` (map side; derived records have no `INPUT_` counter):
  - `AFFILIATION_RECORDS_DERIVED`: valid records emitted (before reducer deduplication)
  - `EXPORTED_AUTHOR_AFFILIATIONS` (reduce side): records written
  - `AFFILIATION_RECORDS_REJECTED`: records rejected (each also counts `MAP_REJECTED` and
    `REJECT_SCHEMA_FAILURE`)
  - `AFFILIATION_MENTIONS_WITHOUT_AFFILIATION`: entries that wrote no record
  - `AFFILIATION_INSTITUTION_IDS_TRUNCATED`: distinct well-formed institution IDs dropped by the
    32-entry bound
  - `AFFILIATION_RAW_AFFILIATIONS_TRUNCATED`: distinct canonical raw strings dropped by the
    8-entry bound
  - `AFFILIATION_RAW_AFFILIATIONS_SHORTENED`: raw strings cut to 512 code points

The counters report adds `exportManifest` (its path) and `outputs`.

## Reject conditions

Rejects go to `rejects/schema=hadoop-stage-reject-v1/table=<table>/`. The directory name is the
table in lower case, with `-` replaced by `_`.

| Code | Condition |
|---|---|
| `SCHEMA_FAILURE` | not JSON, not the table's record, or (core tables) core validation fails; a missing key fails here. For `author-affiliations`: a derived record fails core validation, or the extras `source` is unknown |
| `SNAPSHOT_MISMATCH` | `provenance.snapshot` is missing or not a run snapshot label |
| `DUPLICATE_KEY_CONFLICT` | different lines share one record ID within a table (every distinct line) |

## Expected number of reducers

`scholarchain.hadoop.j09.reducers`. Locally 4. The volume is dominated by `pair-candidates`, about
7 times the number of teams on the real slices, so size the count by pair volume.

## Input and output prefixes (local path or `s3://`)

- Inputs: the job roots `<root>/j0N-<name>/snapshot=<s>/run_id=<t>/<dir>` listed in the table
  above.
- Output: `<root>/j09-graph-candidate-export/snapshot=<s>/run_id=<t>/`. It contains:
  - `export/<table>/<column>=<value>/`
  - `rejects/schema=hadoop-stage-reject-v1/`
  - `_SUCCESS`, `_reports/counters.json`, and `_reports/export-manifest.json`

## Compression codec

Map output uses the intermediate codec (locally `DefaultCodec`). Final output uses the output codec
(locally `GzipCodec`).

## Idempotency rule

As for J01 (`JobDriver`). A finished root is reused, and a partial root is refused and never
deleted. Values are sorted and the output is partitioned by record content, so the logical export
(the sorted lines of each table) is the same for any reducer count. This is tested with 2 versus 3
reducers, and checked on the real bounded run.

## Test fixture

`ChainSpec` "J09" (full pipeline on the synthetic DBLP and enrichment fixtures):
- The manifest exists and counts 10 works (7 DBLP, 2 OpenAlex, 1 Crossref), 23 pair candidates,
  and 6 teams, with more than 0 exact matches and match candidates.
- `export/works/source=dblp`, `export/works/source=openalex`, and
  `export/pair-candidates/year=2020` exist.
- Every exported work has the run ID.
- There are 0 rejects.

`ChainSpec` "J09 author-affiliations" (same run): the manifest entry (path, schema, contract,
partition column, `derivedFrom`) and 2 records (OpenAlex W100 with an institution ID and a raw
string; Crossref alpha raw-only), 4 entries without affiliation, 0 rejects, every record decodes
with `Wire.decode` and names an exported mention. A second J09-only run with a crafted extras line
(wrong mention ID) rejects 1 record under `table=author_affiliations` and exports none, while the
extras record is still exported. `AffiliationExportSpec` (no runtime) covers OpenAlex, Crossref
cleaning, no-affiliation entries, truncation counters, invalid and unusable records, and order
independence.

`ChainSpec` "determinism" compares a second full run (new run ID, other reducer counts) after
replacing the run ID.
