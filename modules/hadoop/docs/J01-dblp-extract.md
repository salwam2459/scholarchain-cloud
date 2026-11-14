# J01 DblpExtractJob: contract

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk A).
Code: `src/main/scala/scholarchain/hadoop/jobs/DblpExtractJob.scala` (driver `scholarchain.hadoop.jobs.DblpExtractJob`).

Purpose: read complete DBLP publication records from dblp.xml without splitting a record across
mappers, and emit normalized core `WorkRecord`, `AuthorMention`, and `Venue` records plus versioned
rejects.

## Input format

`scholarchain.hadoop.dblp.DblpXmlInputFormat` (a `FileInputFormat`).

- Uncompressed files are split by Hadoop's byte ranges. Each split is synchronized on complete
  top-level records by `DblpRecordScanner`. A record belongs to the split that contains the `<` of
  its opening tag. A split skips the tail of a record that began before its start, and reads past
  its own end to finish its last record. Every record therefore reaches exactly one mapper, for any
  split points. This holds for the real dump's layout, where a closing tag and the next opening tag
  share a line (`</incollection><incollection ...>`).
- Record elements are the ten top-level elements of the dblp DTD (`article`, `inproceedings`,
  `proceedings`, `book`, `incollection`, `phdthesis`, `mastersthesis`, `www`, `person`, `data`). The
  scanner synchronizes on all ten, so a record that is not selected is skipped whole. A `<` followed
  by a name must be followed by whitespace, `>`, or `/`, so `<booktitle>` is never taken for
  `<book>`.
- Compressed files (for example `dblp.xml.gz`) are not splittable. One mapper reads each one whole,
  through the codec that matches its extension. Offsets are offsets in the decompressed stream.
- A record longer than `scholarchain.hadoop.dblp.max-record-bytes` keeps only a bounded prefix and
  is rejected as `OVERSIZE_RECORD`. A record cut off by the end of the input is rejected as
  `TRUNCATED_RECORD`.
- **Unclosed records (Phase 4 repair D1).** A record start tag (one of the ten record names
  followed by whitespace, `>`, or `/`) is recognized inside a record exactly as between records.
  Records never nest, so when a start tag appears before the open record's closing tag, the open
  record ends just before that `<` with status `Unclosed` and is rejected as `UNCLOSED_RECORD`. The
  new record starts at that `<` and is read normally. Without this rule an unclosed record
  swallowed the records after it, up to the next matching closing tag, and the result depended on
  the split layout. Now every valid record after an unclosed one is read exactly once, and the
  records read are the same for a whole-file scan, an unsplit gzip file, and any split points. An
  unclosed **last** record (no later start tag) still runs to the end of the input and is
  `TRUNCATED_RECORD`.
- **End tags (Phase 11 repair D5).** A record closes at a well-formed XML end tag
  (`ETag ::= '</' Name S? '>'`): `</name`, then optional XML whitespace (space, tab, CR, LF), then
  `>`. So `</article >` and `</article\n>` close an `article`; `</articlex>` and `</article x>` do
  not. The split rule is unchanged, because ownership depends only on the opening `<`.
- Known limit: the scanner does not understand XML comments or CDATA between records. The dump has
  none, and a test pins this behavior.

## Input key and value

| | Type | Meaning |
|---|---|---|
| key | `LongWritable` | absolute byte offset of the record's `<` in its file |
| value | `RawRecordWritable` | element name, status (`Complete`, `Oversize`, `Truncated`, `Unclosed`), full length, record bytes |

## Mapper (`DblpExtractMapper`)

Per record:
1. Count `INPUT_RECORDS`. If the element is not in `record-types`, count `SKIPPED_ELEMENT` and stop.
2. Reject oversize, truncated, and unclosed records.
3. Decode the bytes strictly with `scholarchain.hadoop.dblp.encoding`. Invalid bytes are rejected as
   `MALFORMED_XML`.
4. Substitute dblp.dtd entities (`DblpEntities`). Every non-built-in `&name;` becomes numeric
   character references, and an undeclared entity is rejected as `UNDECLARED_ENTITY`. Then parse
   with the JDK StAX parser (`XMLInputFactory.newDefaultFactory`) with DTD support and external
   entities off. A DOCTYPE inside a record is rejected.
5. Normalize (`DblpNormalizer`). If the key does not match `key-prefixes`, count
   `SKIPPED_KEY_PREFIX`. A missing key or title is rejected. Core validation of every produced record
   must pass, or the record is rejected as `SCHEMA_FAILURE`. Field-level issues are counted but do
   not reject the record.

Output:

| Map output key (`Text`) | Map output value (`Text`, JSON) | When |
|---|---|---|
| `W|<dblp key>` | `WorkCandidate` (WorkRecord, DblpWorkLinks with empty `inputFiles`, element, input file, offset, record bytes) | accepted record |
| `V|<venue ID>` | `VenueTally` (Venue, count = 1) | accepted record with a venue |
| `R|<dblp key or empty>|<input file>@<offset>` | `DblpReject` | rejected record |

Mapping onto core contracts (normalization version `hadoop-normalization-v2`):

- `workId = WorkId.of(dblp, key)`; `workIdNamespace = dblp`; `sourceRecordId = key`. Which ID is
  authoritative across sources is decided later.
- `title` is the first `<title>` in NFC with whitespace collapsed. Inline markup is flattened, and
  the text is lossless. `normalizedTitle` is NFKC, with default-ignorable characters removed
  (zero width space, joiners, word joiner, soft hyphen, BOM, bidi controls; they never split a
  word), marks stripped, lowercased, and non alphanumerics turned into spaces. Author
  `normalizedName` follows the same rule after the homonym number is dropped. Version
  `hadoop-normalization-v2` (repair D2); v1 turned those characters into spaces.
- `year` is the first `<year>` when it has exactly four digits and is at least 1 (core's
  `MentionYear.Minimum`). Otherwise it is None, with `YEAR_MISSING`, `YEAR_MALFORMED`, or
  `YEAR_OUT_OF_RANGE` (for example `0000`). Chosen rule: the work is kept without a year instead of
  being rejected, so its team and pairs still reach J07 and J08, which require a present year to
  be >= 1.
- `doi` comes from the first doi.org `<ee>` link, normalized by core. `arxivId` comes from the first
  arxiv.org/abs `<ee>` link.
- `authors` are the `<author>` elements in order, with positions 1..n and
  `mentionId = MentionId.of(DBLP, key, position)`.
  - `rawName` is the NFC text, which keeps the dblp homonym number (`0001`).
  - `normalizedName` folds the name and drops the homonym number.
  - `orcid` comes from the `orcid` attribute after core normalization. An invalid ORCID is dropped,
    never guessed.
  - `sourcePersonKey` is None, because publication records do not carry the dblp person key.
- `venueId = EntityKeyId.of(venue, dblp-venue, <first two key segments>)`. A venue is created only
  when the record has a `<journal>` or `<booktitle>` name.
- `provenance`:
  - `sourceDataset = DBLP`
  - `sourceRecordId` is the dblp key (the venue key for venues, or `<file>@<offset>` for rejects
    without a key)
  - `snapshot` and `runId` come from the configuration
  - `producer = hadoop.j01-dblp-extract`
  - `policyVersion = hadoop-normalization-v2`

Side record `DblpWorkLinks` (schema `dblp-work-links-v1`, output `work-links/`, one line per
accepted work, keyed by `workId`) carries what `WorkRecord` has no field for:

- `dblpKey`, `recordType` (the record element), `publtype` and `mdate` (attributes, when present)
- `ees` and `urls`: every `<ee>` and `<url>` value in document order, NFC with whitespace collapsed
- `inputFiles`: the input files that carried the record, sorted and distinct
- `provenance`: the same Provenance as the WorkRecord

### Several inputs in one run

`scholarchain.hadoop.dblp.input` takes up to 16 comma-separated files or directories. A path
listed twice is refused. The local pipeline passes both slices (conf/ and journals/) in one run.

- One run has exactly one snapshot (`scholarchain.snapshot`). Every input must come from that
  snapshot. The two Phase 4 slices are cut from the same verified dump (source SHA-256
  `8868153c...`) and have byte-identical `dblp.dtd` files, so one DTD and one snapshot apply.
  Inputs from different snapshots belong in separate runs.
- Provenance identifies a record by (DBLP, dblp key, snapshot, run ID), which does not depend on
  the file. A dblp key is unique within a snapshot, so the file is not needed to identify a record.
  The file is recorded in three places: `DblpWorkLinks.inputFiles`, `DblpReject.inputFile` (with
  the byte offset), and the counters report.
- Counters: group `scholarchain.j01.inputs` has `INPUT_<ii>_RECORDS` and `INPUT_<ii>_MAP_ACCEPTED`
  for the input at 0-based index `ii` of the configured list. The report's `inputs` array maps
  each index to its qualified path with both values. A file inside a configured directory counts
  toward that directory's index.
- The same record read from two inputs is a duplicate (`DUPLICATE_RECORDS`, both files listed in
  `inputFiles`). Two different records with one key are a conflict.

## Combiner (`DblpExtractCombiner`)

For `V|` keys, the combiner sums the tallies of identical venue values. `W|` and `R|` values pass
through unchanged. The reducer result is the same whether the combiner runs zero, one, or many
times.

## Partitioner (`TaggedKeyPartitioner`)

`partition = (h & Int.MaxValue) mod R`, where `h` is the 31-polynomial over the UTF-8 bytes of the
whole key (`h = 31*h + byte`, starting at 1). The partition depends only on the key and R, never on
the JVM or the input order. All values for one dblp key (duplicates included) meet in one reducer.

## Reducer (`DblpExtractReducer`)

Input is `Text` key and `Iterable[Text]`. Output is `NullWritable` and `Text` (JSON lines) through
`MultipleOutputs`, with `LazyOutputFormat` over `TextOutputFormat`.

- `W|key`: values are grouped by their (WorkRecord, DblpWorkLinks) JSON. One distinct payload is
  accepted (`works/`, `work-links/`, and one `author-mentions/` line per author), and its extra copies count toward `DUPLICATE_RECORDS`.
  More than one distinct work counts `CONFLICT_KEYS`, and every copy is written to rejects as
  `DUPLICATE_KEY_CONFLICT`, ordered by (file, offset). Each accepted work also updates the team-size
  counters (histogram, `OVERSIZE_AUTHOR_TEAM`, `PAIR_EXPANSION_POTENTIAL` += n(n-1)/2) and the
  reducer's largest team.
- `V|venueId`: the most frequent name wins, and a tie goes to the smallest name. Extra names count
  toward `VENUE_NAME_VARIANTS`. One line is written to `venues/`.
- `R|...`: values are sorted and written to `rejects/schema=dblp-reject-v1/`.
- Cleanup writes one `stats/` line per reducer that accepted a work (`hadoop-team-stats-v1`: works
  accepted, largest team). The driver merges these lines into the counters report: largest team
  first, and on equal size the smallest dblp key.

Keys arrive sorted and values are sorted before use, so each part file is byte-identical across
runs for the same input and reducer count, whatever the split layout. Tests check this.

## Counters (group `scholarchain.j01`; every name is registered at task setup, so zeros are reported)

- Map side:
  - `INPUT_RECORDS`, `MAP_ACCEPTED`, `MAP_REJECTED`, `SKIPPED_ELEMENT`, `SKIPPED_KEY_PREFIX`
  - `REJECT_<reason>` for `MISSING_KEY`, `MISSING_TITLE`, `SCHEMA_FAILURE`, `MALFORMED_XML`,
    `UNDECLARED_ENTITY`, `OVERSIZE_RECORD`, `TRUNCATED_RECORD`, `UNCLOSED_RECORD`,
    `DUPLICATE_KEY_CONFLICT`
  - field issues: `YEAR_MISSING`, `YEAR_MALFORMED`, `YEAR_OUT_OF_RANGE`, `DOI_INVALID_DROPPED`, `MULTIPLE_DOIS`,
    `ORCID_INVALID_DROPPED`, `NO_AUTHORS`, `DUPLICATE_AUTHOR_NAME`, `VENUE_MISSING`,
    `MULTIPLE_TITLES`
- Reduce side:
  - `ACCEPTED_WORKS`, `AUTHOR_MENTIONS_EMITTED`, `VENUES_EMITTED`, `WORK_LINKS_EMITTED`,
    `VENUE_NAME_VARIANTS`
  - `REJECTED_RECORDS`, `DUPLICATE_RECORDS`, `CONFLICT_KEYS`, `OVERSIZE_AUTHOR_TEAM`,
    `PAIR_EXPANSION_POTENTIAL`
  - `TEAM_SIZE_0`, `_1`, `_2`, `_3`, `_4_5`, `_6_10`, `_11_20`, `_21_50`, `_51_100`, `_101_500`,
    `_501_1000`, `_GT_1000`
- Per input (group `scholarchain.j01.inputs`): `INPUT_<ii>_RECORDS`, `INPUT_<ii>_MAP_ACCEPTED`

Required operational counters map as follows:

| Required counter | J01 counter |
|---|---|
| input | `INPUT_RECORDS` |
| accepted | `ACCEPTED_WORKS` |
| rejected | `REJECTED_RECORDS` |
| duplicate | `DUPLICATE_RECORDS` |
| conflict | `CONFLICT_KEYS` |
| oversize author team | `OVERSIZE_AUTHOR_TEAM` |
| missing key | `REJECT_MISSING_KEY` |
| schema failure | `REJECT_SCHEMA_FAILURE` |
| oversize block | not applicable (J05). The report says so under `notApplicable`. |
| emitted pair | not applicable (J08). The report says so under `notApplicable`. |

The driver reads `Job.getCounters()` after the job and writes
`<job root>/_reports/counters.json` (schema `hadoop-counters-report-v1`). The report holds every
counter group sorted by name, the team statistics (`teams`, `maxTeamSize`,
`maxTeamSourceRecordId`, `maxTeamWorkId`, `largestPairExpansion`), the per-input `inputs` array,
the codecs, the reducer count, and the partitioner.

## Reject conditions

Rejects are written to `rejects/schema=dblp-reject-v1/` (`DblpReject`). Each reject holds the
reason code, reasons, dblp key, element, input file, byte offset, record bytes, a bounded excerpt,
and provenance.

| Reason code | Condition |
|---|---|
| `MISSING_KEY` | selected element without a `key` attribute |
| `MISSING_TITLE` | no non-blank `<title>` |
| `SCHEMA_FAILURE` | a core validator error on WorkRecord, AuthorMention, or Venue (for example a blank author name), or no valid work or mention ID |
| `MALFORMED_XML` | not well-formed, bytes invalid in the configured encoding, or a DOCTYPE inside a record |
| `UNDECLARED_ENTITY` | `&name;` not declared in dblp.dtd |
| `OVERSIZE_RECORD` | more bytes than `max-record-bytes` |
| `TRUNCATED_RECORD` | the input ended before the closing tag |
| `UNCLOSED_RECORD` | another record's start tag appeared before the closing tag; the record ends there and the next record is read normally |
| `DUPLICATE_KEY_CONFLICT` | two different records share one dblp key (all copies are rejected) |

The excerpt is untrusted source text, stored as data only.

## Expected number of reducers

`scholarchain.hadoop.j01.reducers` is required, and there is no default in code. Guidance: about one
reducer per 1 to 2 GB of map output. The bounded local slice uses 4 (`conf/local-bounded.xml`). The
full dump (about 7 to 8 million records) would use about 16 to 32. The reducer count is part of the
determinism contract, because part-file contents depend on it, while the logical record sets do
not.

## Input and output prefixes (local path or `s3://`)

- Input: `scholarchain.hadoop.dblp.input` (files or directories, comma-separated) and
  `scholarchain.hadoop.dblp.dtd`. On EMR, the expected location is the raw bucket prefix
  `s3://<raw-bucket>/dblp/md5=<md5>/` holding `dblp.xml.gz` and `dblp.dtd`. The bucket comes from
  configuration.
- Output root: `scholarchain.hadoop.output-root`, for example `s3://<curated-bucket>/hadoop`. The job
  writes to `<output-root>/j01-dblp-extract/snapshot=<snapshot>/run_id=<run token>/`, with:

  ```text
  works/part-r-NNNNN[.gz]                         WorkRecord JSON lines (work-record-v1)
  author-mentions/part-r-NNNNN[.gz]               AuthorMention JSON lines (author-mention-v1)
  venues/part-r-NNNNN[.gz]                        Venue JSON lines (venue-v1)
  rejects/schema=dblp-reject-v1/part-r-NNNNN[.gz] DblpReject JSON lines
  work-links/part-r-NNNNN[.gz]                    DblpWorkLinks JSON lines (dblp-work-links-v1)
  stats/part-r-NNNNN[.gz]                         hadoop-team-stats-v1, one line per reducer
  _SUCCESS
  _reports/counters.json                          hadoop-counters-report-v1
  ```

  The run token is the run ID with `:` replaced by `-` (`run-v1-<hex>`). Hadoop paths cannot hold
  `:`, and run IDs contain no `-`, so the mapping is one to one.

## Compression codec

- Intermediate (map output / shuffle): `mapreduce.map.output.compress=true` with
  `scholarchain.hadoop.intermediate-codec`. This setting is required, and `none` is refused. The
  local value is `DefaultCodec` (zlib, no native library needed). On EMR, `SnappyCodec` is a
  configuration change, not a code change.
- Final outputs: `scholarchain.hadoop.output-codec` (`GzipCodec` locally, or `none`).

## Idempotency rule

The output path is a pure function of (output root, snapshot, run ID). The rule is implemented
once in `scholarchain.hadoop.common.JobDriver` and shared by J01, J07, and J08.

- If the path holds `_SUCCESS` and a counters report, the driver does not run again. It returns the
  existing report (`reused`).
- If the path exists without `_SUCCESS`, a previous attempt failed or is still running. The driver
  refuses and deletes nothing, because deleting data is a human decision. A new attempt uses a new
  run ID (one run ID per attempt, from the run manifest).
- The counters report is written to a temporary file and then renamed, and an existing report is
  never overwritten.
- Tasks share no mutable state. There are no static caches. Each task builds its own parser and
  settings in `setup`.

## Test fixture

- `src/test/scala/scholarchain/hadoop/TestSupport.scala` builds a synthetic 13-record document in
  the dump's layout. All keys, names, and DOIs are invented. It covers:
  - entities, multiline titles with inline markup, an ORCID attribute, an arXiv link, and venue name
    variants
  - a `www` record, a missing key, a missing title, an undeclared entity, and repeated authors with a
    malformed year
  - a `phd/` key, editors-only proceedings, a six-author team, and malformed XML
- `src/test/resources/dblp/test-dblp.dtd` is a synthetic DTD with decimal and hex entities, a
  parameter entity, and comments.
- Expected results on the main fixture (LocalJobRunner, 3 reducers, oversize threshold 5):
  - 13 input records, 7 accepted works, 17 author mentions, 2 venues, 4 rejects (one each of
    `MISSING_KEY`, `MISSING_TITLE`, `UNDECLARED_ENTITY`, `MALFORMED_XML`)
  - 1 skipped element, 1 skipped key prefix
  - 1 oversize team; the largest team is `journals/synth/Big23` with 6 authors and 15 potential
    pairs; `PAIR_EXPANSION_POTENTIAL` is 23
- Tests:
  - `DblpRecordScannerSpec`: every two-way split point, sampled three-way splits, shared-line tags,
    the `<booktitle>` and `<book>` prefix, oversize, truncation, UTF-8
  - `DblpParserSpec`: entities, Unicode, missing fields, repeated authors, malformed XML, hostile
    DOCTYPE
  - `DblpNormalizerSpec` (including links and year `0000`); the text normalization rules are
    tested in core (`scholarchain.core.normalization.TextNormalizationSpec`)
  - `DblpExtractJobSpec`: end to end, split determinism, idempotency, duplicates and conflicts,
    gzip input, oversize, UTF-8, the `work-links/` side record, and several inputs in one run
    (per-input counters, `inputFiles`, one snapshot)
  - Hadoop-runtime tests cancel on Windows and run on Linux.
