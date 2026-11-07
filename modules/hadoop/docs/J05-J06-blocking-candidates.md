# J05 BlockingKeyJob and J06 CandidateJoinJob: contracts

Owner: hadoop-engineer. Status: implemented and tested (Phase 4, chunk B, step 2).
Code:
- `src/main/scala/scholarchain/hadoop/jobs/BlockingJobs.scala`
- `src/main/scala/scholarchain/hadoop/matching/Blocking.scala`, which holds the keys
  (`hadoop-blocking-v1`) and features (`hadoop-candidate-features-v1`)
- `src/main/scala/scholarchain/hadoop/matching/MatchingRecords.scala`, which holds the records

Purpose:
- J05 groups the records that J04 could not link exactly into **bounded** candidate blocks.
- J06 joins records within each block and computes deterministic match features. Each distinct
  pair becomes one `MatchCandidate`.

No job here makes a match decision, applies a threshold, or scores confidence. Those belong to
entity resolution (`entity-resolution-engineer`). `MatchCandidate` (`hadoop-match-candidate-v1`)
is the core contract `scholarchain.core.resolution.MatchCandidate` (Phase 5). Its wire shape is the
one the Phase 4 hadoop stand-in wrote.

Shared plumbing (input routing, rejects, driver, partitioner, codecs, idempotency) is described in
`J02-source-normalize.md` and `J01-dblp-extract.md`.

## Blocking keys (`Blocking`, pure, unit-tested in `MatchingUnitSpec`)

Names and titles are already normalized (`hadoop-normalization-v2`: NFKC, lower case, accents
removed, default-ignorable characters such as zero width space and soft hyphen removed so they
never split a word, dblp homonym number dropped from names, punctuation collapsed).

| Family | Level | Key | Source fields |
|---|---|---|---|
| mention (researcher) | 0 | `M0|<last name>|<first initial>` | normalized name; a one-token name uses initial `_`; an empty name gets no key |
| mention | 1 | `M1|<last>|<fi>|y<year rounded down to 5>` | year |
| mention | 1 | `M1|<last>|<fi>|v<venue ID>` | venue |
| mention | 1 | `M1|<last>|<fi>|c<coauthor last name>` | coauthor context: at most `block.max-coauthor-keys` coauthors (sorted, distinct, excluding the member's own last name); none when the team has more than `team.oversize-threshold` authors |
| work | 0 | `W0|<t1>|<t2>` | the first two significant title tokens (at least 4 characters); a title with fewer has no key |
| work | 1 | `W1|<t1>|<t2>|y<year>` | year |
| work | 1 | `W1|<t1>|<t2>|a<first author last name>` | first author |

The source is not part of the key. Both same-source and cross-source pairs reach J06, and
`sameSource` is a feature. Affiliations are not keyed in Phase 4: J04 mention contexts carry none,
and they stay in J02 `source-extras`.

## Oversize policy (the maximum block size, with fallback keys)

- Every member is emitted under its level-0 key **and** all its level-1 keys.
- A key with more distinct members than `scholarchain.hadoop.block.max-size` is an **oversize
  block**:
  - It is not expanded.
  - It counts toward `OVERSIZE_BLOCK` and `OVERSIZE_BLOCK_<FAMILY>`.
  - One `OversizeBlock` record (`oversize-block-v1`: key, family, level, size, bound, provenance)
    goes to `oversize-blocks/`.
- The members of an oversize key are compared only through their narrower level-1 keys (fallback
  keys). A common name such as `M0|wang|y` is therefore split by year, venue, and coauthor.
- A member whose every key is oversize gets no candidate. That loss is visible in
  `oversize-blocks/`.
- No reducer ever holds more than `max-size + 1` members of one key, and J06 expands at most
  `max-size * (max-size - 1) / 2` pairs per block.
- A larger reducer is not used as a strategy.

## Configuration keys (all required; no defaults in code)

| Key | J05 | J06 | Meaning |
|---|---|---|---|
| `scholarchain.run-id`, `scholarchain.snapshot`, `scholarchain.hadoop.output-root`, `scholarchain.hadoop.snapshot.{openalex,crossref,orcid}` | yes | yes | as for J02 |
| `scholarchain.hadoop.j05.works.input` | yes | - | J04 `unmatched/works/` |
| `scholarchain.hadoop.j05.mentions.input` | yes | - | J04 `unmatched/mentions/` |
| `scholarchain.hadoop.j06.blocks.input` | - | yes | J05 `blocks/` |
| `scholarchain.hadoop.j05.reducers` / `scholarchain.hadoop.j06.reducers` | J05 | J06 | reducer count |
| `scholarchain.hadoop.block.max-size` | yes (>= 2) | yes | maximum block size |
| `scholarchain.hadoop.block.max-coauthor-keys` | yes | - | coauthor fallback keys per mention |
| `scholarchain.hadoop.team.oversize-threshold` | yes | yes | J05: no coauthor keys above it |
| `scholarchain.hadoop.reject.excerpt-chars`, codecs | yes | yes | as for J01 |

Local values (`conf/local-bounded.xml`): 4 reducers each, `max-size` 200 (at most 19,900 pairs per
block), 5 coauthor keys, and an oversize threshold of 100.

## J05 BlockingKeyJob

- **Input format, key, and value:** `TextInputFormat`, `LongWritable` and `Text`. The input kinds
  are `works` (WorkRecord) and `mentions` (`MentionContext`).
- **Mapper (`BlockingKeyMapper`):** turns each record into one `BlockMember` with these fields:
  - entity ID, family, source, work ID, name, title, year, venue
  - people (sorted coauthor names for a mention; the author names in order for a work)
  - ORCID, DOI, team size

  It then emits the member under each of its keys.

  | Map output key (`Text`) | Map output value (`Text`, JSON) |
  |---|---|
  | `B|<level>|<block key>` | `BlockMember` |
  | `X|<input kind>|<file>@<offset>` | `StageReject` |

- **Combiner:** none. A combiner cannot bound a block. The reducer bounds it while streaming.
- **Partitioner:** `TaggedKeyPartitioner` on the whole key. All members of one block key meet in
  one reducer, and level-0 and level-1 keys spread independently.
- **Reducer (`BlockingKeyReducer`):** streams the values of one key.
  - It keeps members in a `TreeMap` by entity ID, so it holds at most `max-size + 1` of them.
    Repeated entity IDs count as `DUPLICATE_MEMBERS`. Once the bound is crossed, it stops parsing
    and only counts.
  - **Size above `max-size`:** an oversize block (see the policy above). The recorded size is the
    number of values seen minus the duplicates found before the bound was crossed. That is an
    upper bound on the number of distinct members.
  - **Size 1:** `SINGLETON_BLOCKS`. Nothing is emitted.
  - **Otherwise:** one `BlockRecord` (`block-v1`) goes to `blocks/family=<mention or work>/`. It
    holds the key, family, level, size, members sorted by entity ID, and provenance.
  - Cleanup writes one `BlockStatsLine` (`block-stats-v1`) per reducer to `stats/`, with the
    number of blocks, the number of oversize keys, and the largest group seen (emitted or
    oversize).
- **Provenance:**
  - `sourceDataset = SCHOLARCHAIN` and `sourceRecordId = <block key>`
  - `producer = hadoop.j05-blocking-key` and `policyVersion = hadoop-blocking-v1`
  - `derivedFrom` = the member entity IDs

  Each member keeps its own source and work ID.
- **Counters (group `scholarchain.j05`):**
  - input: `INPUT_RECORDS`, `INPUT_<KIND>`, `BLANK_LINES`
  - accepted: `MAP_ACCEPTED`, `BLOCK_KEYS_EMITTED`, `LEVEL0_KEYS`, `LEVEL1_KEYS`, `BLOCK_KEYS`,
    `BLOCKS_EMITTED`, `BLOCKS_{MENTION,WORK}`, `BLOCK_MEMBERS_EMITTED`, `SINGLETON_BLOCKS`
  - missing key: `MEMBERS_WITHOUT_KEY` (an empty name, or fewer than two significant title tokens)
  - rejected: `MAP_REJECTED`, `REJECTED_RECORDS`, `REJECT_<code>`
  - duplicate: `DUPLICATE_MEMBERS`
  - oversize block: `OVERSIZE_BLOCK`, `OVERSIZE_BLOCK_{MENTION,WORK}`, `OVERSIZE_BLOCK_MEMBERS`

  The counters report adds `largestBlockingGroup` (key, size, oversize), `maxBlockSize`,
  `maxCoauthorKeys`, and `oversizePolicy`.
- **Reject conditions** (`rejects/schema=hadoop-stage-reject-v1/input=<kind>/`):
  - `MISSING_KEY`, `SCHEMA_FAILURE`, or `SNAPSHOT_MISMATCH` for WorkRecord lines
  - `SCHEMA_FAILURE` for `MentionContext` lines
- **Expected number of reducers:** `scholarchain.hadoop.j05.reducers`. Locally 4. Keys are
  members times about 5. The largest group is bounded by `max-size`, not by the reducer count.
- **Prefixes:** the output is `<root>/j05-blocking-key/snapshot=<s>/run_id=<t>/`. It contains
  `blocks/family=<f>/`, `oversize-blocks/`, `stats/`, `rejects/schema=hadoop-stage-reject-v1/`,
  `_SUCCESS`, and `_reports/counters.json`.

## J06 CandidateJoinJob

- **Input:** the input kind is `blocks` (J05 `BlockRecord` lines). The input key and value are
  `LongWritable` and `Text`.
- **Mapper (`CandidateJoinMapper`):** sorts the members by entity ID and emits every member pair
  (a < b) with its block key.
  - Mentions of one work are never a candidate (`SAME_WORK_PAIRS_SKIPPED`), because two authors of
    one paper are different people.
  - A block with more than `max-size` members is rejected as `OVERSIZE_BLOCK`. This is a guard:
    J05 never emits one.

  | Map output key (`Text`) | Map output value (`Text`, JSON) |
  |---|---|
  | `P|<entity a>|<entity b>` | `PairEvidence(blockKey, a, b)` |
  | `X|blocks|<file>@<offset>` | `StageReject` |

- **Combiner:** none. The evidence of every block is needed for `blockKeys` and `blockCount`.
- **Partitioner:** `TaggedKeyPartitioner`. All blocks that produced one pair meet in one reducer.
- **Reducer (`CandidateJoinReducer`):** handles one pair. Extra blocks count as
  `DUPLICATE_PAIRS`.
  - The features come from the evidence with the smallest block key (the member fields are equal
    in every block). `blockKeys` lists the distinct block keys, sorted.
  - The output is one core `MatchCandidate` in `candidates/kind=<mention or work>/` with these
    fields:
    - candidate key `MatchCandidate.keyOf(a, b)` = `a|b`, kind (`MatchCandidateKind`, wire
      `mention` or `work`), both entities, both sources (core `SourceType`), both work IDs
    - block keys, `features` (name to finite Double, sorted by name), feature version
    - provenance
  - The candidate is written only through `Wire.encodeValid` (`CandidateJoinJob.encode`). A member
    `family` or `source` that is not a core token, or any core validator error (for example
    entityA not before entityB, a self pair, two mentions of one work, an empty or unsorted block
    key list, unsorted or non-finite features), rejects the pair as `SCHEMA_FAILURE` under
    `input=blocks` (`sourceRecordId` = the pair key, `inputFile` = `block:<smallest block key>`,
    `byteOffset` = -1, excerpt = that block's evidence) and nothing is written.
  - **Mention features:**
    - name: `nameExact`, `lastNameEqual`, `firstInitialEqual`, `firstTokenEqual`,
      `nameTokenJaccard`, `nameJaroWinkler`
    - context: `coauthorOverlap`, `coauthorJaccard`, `titleTokenJaccard`
    - ORCID: `orcidBothKnown`, `orcidEqual`
  - **Work features:**
    - title: `titleExact`, `titleTokenJaccard`, `titleJaroWinkler`
    - authors: `authorCountGap`, `authorLastNameJaccard`
    - DOI: `doiBothKnown`, `doiEqual`
  - **Both kinds:** `blockCount`, `sameSource`, `yearKnown`, `yearGap`, `venueKnown`,
    `sameVenue`. A missing input gives -1 for a gap and 0 for a flag. Values are rounded to 1e-6.
- **Provenance:**
  - `sourceDataset = SCHOLARCHAIN` and `sourceRecordId = a|b`
  - `producer = hadoop.j06-candidate-join` and
    `policyVersion = hadoop-candidate-features-v1`
  - `derivedFrom = [a, b]`
- **Counters (group `scholarchain.j06`):**
  - input: `INPUT_RECORDS`, `INPUT_BLOCKS`, `BLANK_LINES`
  - accepted: `MAP_ACCEPTED`, `PAIRS_FROM_BLOCKS`, `CANDIDATES`, `CANDIDATES_{MENTION,WORK}`,
    `CROSS_SOURCE_CANDIDATES`
  - skipped: `SAME_WORK_PAIRS_SKIPPED`
  - rejected: `MAP_REJECTED`, `REJECTED_RECORDS`, `REJECT_<code>`, `REJECT_OVERSIZE_BLOCK`
  - duplicate: `DUPLICATE_PAIRS`

  The counters report adds `featureVersion` and `decisions: none`.
- **Reject conditions** (`rejects/schema=hadoop-stage-reject-v1/input=blocks/`):
  - `SCHEMA_FAILURE`: not a `BlockRecord` (mapper), or a pair that is not a valid core
    `MatchCandidate` (reducer)
  - `OVERSIZE_BLOCK`: more members than the bound
- **Expected number of reducers:** `scholarchain.hadoop.j06.reducers`. Locally 4. Size by
  `PAIRS_FROM_BLOCKS`.
- **Prefixes:** the output is `<root>/j06-candidate-join/snapshot=<s>/run_id=<t>/`. It contains
  `candidates/kind=<k>/`, `rejects/schema=hadoop-stage-reject-v1/`, `_SUCCESS`, and
  `_reports/counters.json`.

## Codec and idempotency (both jobs)

As for J01 and J02. Locally the intermediate codec is `DefaultCodec` and the output codec is
`GzipCodec`. A finished root is reused, and a partial root is refused. Members and pairs are sorted
before use, so the logical output does not depend on the reducer count. This is tested with 1
versus 2 reducers for J05.

## Test fixtures

- `MatchingUnitSpec`:
  - mention keys: level 0 and level 1, with coauthor keys bounded, sorted, and skipped for oversize
    teams
  - single-token and empty names; work keys that need two significant tokens
  - hand-checked Jaro-Winkler values
  - mention and work features, which are sorted and finite
- `ChainSpec` "J05 and J06" (full pipeline on synthetic data):
  - Every block has 2 to 50 members, sorted by entity ID.
  - `M0|example|b` exists.
  - DBLP Beta's "Ana Synth" and OpenAlex W200's "Ana Synth" become a cross-source mention
    candidate in `M0|synth|a`.
  - Candidate keys are unique, and no candidate holds a decision field.
- `ChainSpec` "J05 oversize policy" (`max-size` 2):
  - `M0|example|b` (3 members) is recorded as oversize, with size 3 and bound 2.
  - DBLP Bo and OpenAlex Bo still meet in the fallback `M1|example|b|y2020`.
  - The report's largest group is marked oversize.
