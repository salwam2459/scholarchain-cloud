# J07 PublicationTeamJob and J08 CoauthorPairExpansionJob: contracts (BLOCKED)

Owner: hadoop-engineer. Status: **BLOCKED-ON domain-engineer** (core contract gap). The
contract-independent algorithm is done and tested. The MapReduce jobs are not written yet, because
their output records cannot be expressed with the current core contracts.

## The core gap

J07 and J08 run before entity resolution (spec: "J07 normalized DBLP works -> author-paper records
and publication-team records"; "J08 publication teams -> unordered coauthor pair candidates"; and
Spark job 2 "Map Hadoop pair candidates onto canonical researcher IDs"). At this stage the only
person-level identifiers are author **mention** IDs (`mention:v1:...`).

The core records that J07 and J08 would use require **resolved researcher** IDs:

| Core record | Field | Validator requirement | Problem before entity resolution |
|---|---|---|---|
| `PublicationTeam` (Collaboration.scala:39) | `memberResearcherIds` | `researcher` or `researcher-identity` namespace | no researcher IDs exist yet; documented as "the resolved author team" |
| `CoauthorPairCandidate` (Collaboration.scala:79) | `researcherA`, `researcherB` | `researcher` or `researcher-identity` namespace | a mention-level pair cannot be validated |
| `AuthorshipRecord` (Researchers.scala:158) | `researcherId`, `matchConfidence` | resolved identity plus match confidence | it is a link record, made after resolution |

Hadoop must not mint researcher IDs. Choosing the identity anchor key belongs to
entity-resolution-engineer (core's `ResearcherId.identity` documentation), and only some DBLP authors
carry an ORCID. Redefining these records in `modules/hadoop` would split the cross-stage contract, so
the gap goes to domain-engineer.

What is needed, as one option for domain-engineer to decide (names illustrative):

1. A mention-level team record: work ID, year (Option), the ordered mention IDs with positions,
   authorCount, provenance.
2. A mention-level pair candidate: mention A, mention B (canonical order by core's
   `CoauthorPair` rule), work ID, year, position A, position B, team size, provenance. Its year must
   be Option, or the contract must say how works without a year are handled. The current
   `CoauthorPairCandidate.year` is a required `Int`, and 1 of 7 fixture works has no valid year.
3. Alternatively, widen `PublicationTeam` and `CoauthorPairCandidate` to accept the `mention`
   namespace and document the two stages.

The "author-paper records keyed by author mention and work ID" output can already use core's
`AuthorMention`, which J01 emits. J07 would re-key the same records.

## Done now (contract-independent, tested)

- `scholarchain.hadoop.teams.PairExpansion`:
  - n slots yield n(n-1)/2 unordered pairs, canonicalized with core's `CoauthorPair.canonical`
  - positions move with their members, and output order is deterministic
  - equal member IDs are counted as self pairs and dropped
  - `expectedPairCount` uses Long arithmetic
- `scholarchain.hadoop.teams.TeamSizePolicy`: an oversize threshold that counts and reports, and a
  maximum expansion size above which a team is not expanded but written to a side output.
- J01 already counts `OVERSIZE_AUTHOR_TEAM`, the team-size histogram, and
  `PAIR_EXPANSION_POTENTIAL`. It also reports the largest team and its pair expansion.
- Tests are in `PairExpansionSpec`: hand-checked teams of 1, 2, and 3, a team of 57 with 1596 pairs
  checked against every position combination, duplicate members, order independence, and the
  policy bounds.

## Planned J07 contract (to implement once the core records exist)

- Input format: `TextInputFormat` over J01 `works/` (WorkRecord JSON lines). The input key is
  `LongWritable` and the value is `Text`.
- Mapper: decodes with `Wire.decode[WorkRecord]` (an invalid line is a `SCHEMA_FAILURE` reject) and
  emits (`Text` work ID, `Text` WorkRecord JSON).
- Combiner: none, because values per work ID are few and must be compared whole.
- Partitioner: `TaggedKeyPartitioner` (stable byte hash) on the work ID.
- Reducer:
  - Gets one work ID. Duplicates are counted and conflicts rejected, as in J01.
  - Emits one team record (ordered mentions) and author-paper records keyed by (mention ID, work
    ID).
  - Counts `OVERSIZE_AUTHOR_TEAM` above `scholarchain.hadoop.team.oversize-threshold` and writes the
    teams above `scholarchain.hadoop.team.max-expansion-size` to `oversize-teams/`.
- Counters (group `scholarchain.j07`): `INPUT_RECORDS`, `ACCEPTED_TEAMS`, `REJECTED_RECORDS`,
  `DUPLICATE_RECORDS`, `CONFLICT_KEYS`, `OVERSIZE_AUTHOR_TEAM`, `REJECT_MISSING_KEY`,
  `REJECT_SCHEMA_FAILURE`, `AUTHOR_PAPER_EMITTED`, and the team-size histogram.
- Reducers: `scholarchain.hadoop.j07.reducers`.
- Output: `<root>/j07-publication-team/snapshot=<s>/run_id=<t>/`, containing `teams/`,
  `author-paper/`, `oversize-teams/`, `rejects/schema=<v>/`, and `_reports/counters.json`.
- Codecs, idempotency, and the counters report follow J01.
- Fixture: the J01 output of the J01 main fixture.

## Planned J08 contract

- Input format: `TextInputFormat` over J07 `teams/`.
- Mapper: decodes a team and emits (`Text` work ID, team JSON). Keying by work keeps every pair of a
  work in one reducer, so the output never depends on the split layout.
- Partitioner: `TaggedKeyPartitioner` on the work ID.
- Reducer:
  - Expands with `PairExpansion.expand` when `TeamSizePolicy.mayExpand`, and emits one pair
    candidate per slot pair.
  - A team above the cap goes to `oversize-teams/` with its would-be pair count.
  - Pairs are not consolidated here (spec: "before duplicates are consolidated"). Spark consolidates
    them after mapping onto researcher IDs.
- Counters (group `scholarchain.j08`): `INPUT_TEAMS`, `EMITTED_PAIR`, `SELF_PAIRS_DROPPED`,
  `OVERSIZE_AUTHOR_TEAM`, `OVERSIZE_TEAM_NOT_EXPANDED`, `PAIRS_NOT_EXPANDED`,
  `REJECT_SCHEMA_FAILURE`, `REJECTED_RECORDS`. The invariant checked in tests is
  `EMITTED_PAIR + PAIRS_NOT_EXPANDED = sum of n(n-1)/2`.
- Output: `<root>/j08-coauthor-pair-expansion/snapshot=<s>/run_id=<t>/`, containing
  `pair-candidates/`, `oversize-teams/`, `rejects/schema=<v>/`, and `_reports/counters.json`.
- Fixture: J07 output of the main fixture. Expected: 23 pairs with threshold 5 and cap >= 6, or 8
  pairs plus 1 not-expanded team (15 pairs) with cap 5.
