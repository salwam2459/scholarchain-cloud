# J07 PublicationTeamJob and J08 CoauthorPairExpansionJob: contracts

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk A, step 4).

Both jobs run before entity resolution, so the only person-level IDs are author-mention IDs
(`mention:v1:...`). They emit core's mention-level records from
`modules/core/src/main/scala/scholarchain/core/MentionCollaboration.scala`:

| Record | Schema | Producer |
|---|---|---|
| `MentionPublicationTeam` | `mention-publication-team-v1` | J07 |
| `AuthorPaperRecord` | `author-paper-v1` | J07 |
| `MentionPairCandidate` | `mention-pair-candidate-v1` | J08 |

Spark later maps these records onto researcher IDs and consolidates the pairs (spec, Spark job 2).

Shared with J01 (see `J01-dblp-extract.md`):
- the partitioner (`TaggedKeyPartitioner`)
- the driver and idempotency rule (`common.JobDriver`)
- compression keys and the counters-report format (`hadoop-counters-report-v1`)
- the team-stats lines (`hadoop-team-stats-v1`)

Run them in a chain with `scholarchain.hadoop.jobs.HadoopPipeline`, which uses one run ID and
snapshot for J01, J07, and J08. Set `scholarchain.hadoop.pipeline.scope` to `teams` to run only
these three jobs, or to `full` to run J01 to J09. It wires J07's input to `<J01 root>/works` and J08's input to
`<J07 root>/teams`, unless `scholarchain.hadoop.j07.input` or `scholarchain.hadoop.j08.input` is
set.

## Configuration keys (all required; no defaults in code)

| Key | J07 | J08 | Meaning |
|---|---|---|---|
| `scholarchain.run-id` | yes | yes | `run:v1:` ID of the attempt |
| `scholarchain.snapshot` | yes | yes | dataset snapshot label; input records with another snapshot are rejected |
| `scholarchain.hadoop.output-root` | yes | yes | local directory or `s3://` prefix |
| `scholarchain.hadoop.j07.input` / `scholarchain.hadoop.j08.input` | J07 | J08 | comma-separated files or directories |
| `scholarchain.hadoop.j07.reducers` / `scholarchain.hadoop.j08.reducers` | J07 | J08 | reducer count |
| `scholarchain.hadoop.team.oversize-threshold` | yes | yes | teams with more authors are counted as `OVERSIZE_AUTHOR_TEAM` |
| `scholarchain.hadoop.team.max-expansion-size` | - | yes | teams with more authors are not expanded (must be >= the threshold) |
| `scholarchain.hadoop.reject.excerpt-chars` | yes | yes | bound on reject excerpts |
| `scholarchain.hadoop.intermediate-codec` | yes | yes | map-output codec (`none` refused) |
| `scholarchain.hadoop.output-codec` | yes | yes | final-output codec or `none` |

Local values are in `conf/local-bounded.xml`: 4 reducers each, threshold 100, cap 500.

## J07 PublicationTeamJob

- **Input format:** `TextInputFormat` over J01 `works/` (WorkRecord JSON lines, gzip). A `.gz`
  file is one split.
- **Input key and value:** `LongWritable` (byte offset in the decompressed file) and `Text` (one
  WorkRecord JSON line).
- **Mapper (`PublicationTeamMapper`):** decodes the line with `Wire.decode[WorkRecord]`, which
  parses and then validates with core. A record whose `provenance.snapshot` differs from the run
  snapshot is rejected.

  | Map output key (`Text`) | Map output value (`Text`, JSON) |
  |---|---|
  | `W|<work ID>` | `LineCandidate(payload = the line as read, input file, offset)` |
  | `R|<work ID or empty>|<file>@<offset>` | `StageReject` |

- **Combiner:** none. The values per work ID are few, and they must be compared whole for
  duplicate and conflict detection.
- **Partitioner:** `TaggedKeyPartitioner`. It is a stable 31-polynomial hash of the key's UTF-8
  bytes, modulo the reducer count, so all copies of one work ID meet in one reducer.
- **Reducer (`PublicationTeamReducer`):** the input is `Text` and `Iterable[Text]`. The output is
  `NullWritable` and `Text` (JSON lines) through `MultipleOutputs`.
  - Values for one `W|` key are grouped by payload. If there is one distinct payload, it is
    processed once, and extra copies count toward `DUPLICATE_RECORDS`. If there are several, it
    counts one `CONFLICT_KEYS`, and every copy is rejected as `DUPLICATE_KEY_CONFLICT`.
  - If an author mention's `source` or `sourceRecordId` differs from the work's, the work is
    rejected as `MIXED_SOURCE_TEAM`: a work whose authors come from more than one source cannot be
    one team.
  - A work with no authors produces no team (core requires at least one member). It counts toward
    `WORKS_WITHOUT_AUTHORS` and `TEAM_SIZE_0`, and is not a reject.
  - Otherwise J07 emits one `MentionPublicationTeam` to `teams/` and one `AuthorPaperRecord` per
    author slot to `author-paper/`.
    - The team lists every author slot in author order: element i is the mention at position
      i + 1.
    - `AuthorPaperRecord` is keyed by (mention ID, work ID) and carries `authorPosition`, the real
      1-based slot.
    - `year` is the work's year (None when J01 had no usable year). Teams without a year are
      counted.
    - Every record is checked by core's validator, which recomputes each mention ID with
      `MentionId.of(source, sourceRecordId, position)`. Any error rejects the work as
      `SCHEMA_FAILURE`.
  - `R|` values are sorted and written to rejects.
  - Cleanup writes one `stats/` line (teams handled and the largest team).
- **Provenance on each output record:**
  - `sourceDataset` and `sourceRecordId` are the work's source (DBLP) and dblp key
  - `snapshot` and `runId` come from the run
  - `producer = hadoop.j07-publication-team`
  - `policyVersion = hadoop-team-v1`
  - `derivedFrom = [work ID]`
- **Counters (group `scholarchain.j07`):**
  - map side: `INPUT_RECORDS`, `MAP_ACCEPTED`, `MAP_REJECTED`
  - reduce side: `ACCEPTED_TEAMS`, `AUTHOR_PAPER_EMITTED`, `WORKS_WITHOUT_AUTHORS`,
    `TEAMS_WITHOUT_YEAR`, `PAIR_EXPANSION_POTENTIAL` (sum of n(n-1)/2), `REJECTED_RECORDS`,
    `DUPLICATE_RECORDS`, `CONFLICT_KEYS`, `OVERSIZE_AUTHOR_TEAM`, `TEAM_SIZE_*`
  - `REJECT_<reason>` for each reason below
- **Reject conditions** (`rejects/schema=hadoop-stage-reject-v1/`, `StageReject`):

  | Code | Condition |
  |---|---|
  | `MISSING_KEY` | the line has no `workId` (absent or null) |
  | `SCHEMA_FAILURE` | not JSON, not a valid WorkRecord, or a produced team or author-paper record fails core validation |
  | `SNAPSHOT_MISMATCH` | the record's snapshot is not the run snapshot |
  | `DUPLICATE_KEY_CONFLICT` | different lines share one work ID (every copy) |
  | `MIXED_SOURCE_TEAM` | the authors come from a source record other than the work's |

  Each reject holds the job, reason code, reasons, work ID, source record ID, input file, offset, a
  bounded excerpt of the line (untrusted data), and provenance. A line that could not be decoded
  uses `SCHOLARCHAIN` and `<file>@<offset>` in its provenance.
- **Expected number of reducers:** `scholarchain.hadoop.j07.reducers`. Locally 4. For the full dump
  (about 7 to 8 million works), use about 16 to 32.
- **Prefixes:** the input is `<root>/j01-dblp-extract/snapshot=<s>/run_id=<t>/works`. The output is
  `<root>/j07-publication-team/snapshot=<s>/run_id=<t>/`, containing `teams/`, `author-paper/`,
  `rejects/schema=hadoop-stage-reject-v1/`, `stats/`, `_SUCCESS`, and `_reports/counters.json`.
- **Codec:** intermediates use `scholarchain.hadoop.intermediate-codec` (locally `DefaultCodec`).
  Final outputs use `scholarchain.hadoop.output-codec` (locally `GzipCodec`).
- **Idempotency rule:** the same as J01 (`JobDriver`). A finished root is reused, and a partial
  root is refused and never deleted. Given the same input lines and reducer count, the output is
  byte-identical.
- **Test fixture:** J01 output of the J01 main fixture (`TestSupport.mainRecords`). Expected
  results:
  - 6 teams (sizes 1, 2, 2, 3, 3, 6), 17 author-paper records, and 1 work without authors
  - 1 team without a year, 1 oversize team (threshold 5), and a pair potential of 23
  - In `PipelineSpec`, a hand-made input exercises each reject code (6 rejects) plus one
    duplicate.

## J08 CoauthorPairExpansionJob

- **Input format:** `TextInputFormat` over J07 `teams/`.
- **Input key and value:** `LongWritable` and `Text` (one MentionPublicationTeam JSON line).
- **Mapper (`PairExpansionMapper`):** decodes with `Wire.decode[MentionPublicationTeam]` and checks
  the snapshot. It emits `W|<work ID>` -> `LineCandidate`, or a reject. Keying by work ID keeps all
  pairs of one work in one reducer, so the output never depends on the split layout.
- **Combiner:** none.
- **Partitioner:** `TaggedKeyPartitioner` on the work ID.
- **Reducer (`PairExpansionReducer`):** applies the same duplicate and conflict rule as J07. For a
  team of n authors:
  - `PAIR_EXPANSION_POTENTIAL` += n(n-1)/2, and the team-size histogram is updated.
  - `TeamSizePolicy(oversize-threshold, max-expansion-size)`:
    - n > threshold: count `OVERSIZE_AUTHOR_TEAM`.
    - n > cap: the team is not expanded. One `OversizeTeam` record (`oversize-team-v1`: work ID,
      source record ID, team size, cap, pairs not expanded, provenance) goes to `oversize-teams/`.
      `OVERSIZE_TEAM_NOT_EXPANDED` += 1 and `PAIRS_NOT_EXPANDED` += n(n-1)/2.
    - Otherwise `PairExpansion.expand` runs over slots (mention ID, real 1-based position). Each
      slot pair becomes `MentionPairCandidate.canonical(...)`, which applies core's pair rule
      (`mentionA < mentionB`, and positions move with their mentions), and is validated by core.
      The result is n(n-1)/2 pair candidates before consolidation, written to `pair-candidates/`
      in a fixed order. Each candidate carries the work ID, source, source record ID, year
      (Option), both positions, team size, and provenance. A validation error rejects the team as
      `SCHEMA_FAILURE`.
  - Equal mention IDs would be dropped as self pairs (`SELF_PAIRS_DROPPED`). This never happens,
    because team members are distinct.
  - Invariant (tested): `EMITTED_PAIR + PAIRS_NOT_EXPANDED = PAIR_EXPANSION_POTENTIAL`.
- **Provenance:** like J07, with `producer = hadoop.j08-coauthor-pair-expansion`.
- **Counters (group `scholarchain.j08`):**
  - `INPUT_RECORDS`, `MAP_ACCEPTED`, `MAP_REJECTED`
  - `TEAMS_EXPANDED`, `TEAMS_WITHOUT_PAIRS` (single-author teams), `EMITTED_PAIR`,
    `SELF_PAIRS_DROPPED`, `PAIRS_WITHOUT_YEAR`
  - `OVERSIZE_AUTHOR_TEAM`, `OVERSIZE_TEAM_NOT_EXPANDED`, `PAIRS_NOT_EXPANDED`,
    `PAIR_EXPANSION_POTENTIAL`
  - `REJECTED_RECORDS`, `DUPLICATE_RECORDS`, `CONFLICT_KEYS`, `TEAM_SIZE_*`, `REJECT_<reason>`
- **Reject conditions:** `MISSING_KEY`, `SCHEMA_FAILURE`, `SNAPSHOT_MISMATCH`, and
  `DUPLICATE_KEY_CONFLICT`, as in J07.
- **Expected number of reducers:** `scholarchain.hadoop.j08.reducers`. Locally 4. Output volume is
  the sum of n(n-1)/2, which is about 7.3 times the number of teams on the real slices. Size the
  reducer count by pair volume, not team count.
- **Prefixes:** the input is `<root>/j07-publication-team/snapshot=<s>/run_id=<t>/teams`. The
  output is `<root>/j08-coauthor-pair-expansion/snapshot=<s>/run_id=<t>/`, containing
  `pair-candidates/`, `oversize-teams/`, `rejects/schema=hadoop-stage-reject-v1/`, `stats/`,
  `_SUCCESS`, and `_reports/counters.json`. The report's `teamStats` describes the largest
  expanded team and its emitted pairs.
- **Codec and idempotency:** as for J07.
- **Test fixture:** J07 output of the main fixture.
  - With threshold 5 and cap 6: 23 pairs (Alpha 3, Beta 1, Delta 1, Repeat22 3, Big23 15, Gamma
    0) and 1 team without pairs.
  - With cap 5: 8 pairs, plus 1 team that is not expanded (15 pairs) in `oversize-teams/`.
  - `TeamAndPairSpec` checks teams of 1, 2, 3, 6, and 40 authors by hand or by combinatorics, with
    no Hadoop runtime needed.

## Pipeline summary

`HadoopPipeline` writes `<root>/pipeline/snapshot=<s>/run_id=<t>/_reports/pipeline.json`
(`hadoop-pipeline-summary-v1`), listing each job's root, its counters-report path, and whether the
job was reused. `RunIdTool` prints a run ID from core's `RunId.of` (stage, code version, input
digest, config digest, and a caller-supplied nonce).
