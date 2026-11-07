# Phase 4 local bounded pipeline run (post-repair, v2 normalization)

- Run ID: `run:v1:7db6dae6b9d699cde880fdee3830fbfa5574abbe6ad26bbb06cbb3a54e4d9213`
- Where: WSL Ubuntu, JDK 17, `scripts/run-local-pipeline.sh`, RC=0, 4 reducers per job
- Inputs: 17 files: DBLP journals+conf slice (n=10000) and journals slice (n=5000), `dblp.dtd`, OpenAlex, Crossref and ORCID subsets for 200 DOIs
- Snapshot: `dblp-2026-11-05`
- Per-job counters: `counters/<job>.counters.json` (copied from each job's `_reports/`)
- v1 vs v2 comparison: `compare_v1v2.py`. 216 of 255 directories identical raw; 255 of 255 identical once version labels are mapped. Counters unchanged.

## Counters summary (non-zero)

| Job | Counters |
|---|---|
| J01 | INPUT_RECORDS 15000, ACCEPTED_WORKS 14934, AUTHOR_MENTIONS_EMITTED 53391, SKIPPED_ELEMENT 66, NO_AUTHORS 11, MULTIPLE_DOIS 179, PAIR_EXPANSION_POTENTIAL 109129, VENUES_EMITTED 7, WORK_LINKS_EMITTED 14934 |
| J02 | INPUT_RECORDS 1395, ACCEPTED_RECORDS 800, INSTITUTIONS_EMITTED 405, TOPICS_EMITTED 160, VENUES_EMITTED 42, ABSTRACTS_EMITTED 194, FETCH_OK 593 |
| J07 | ACCEPTED_TEAMS 14923, AUTHOR_PAPER_EMITTED 53391, WORKS_WITHOUT_AUTHORS 11 |
| J08 | EMITTED_PAIR 109129, TEAMS_EXPANDED 14923, TEAMS_WITHOUT_PAIRS 1994 |
| J03 | IDENTIFIERS 38014, CROSS_SOURCE_IDENTIFIERS 509, POSTINGS_EMITTED 43366, REQUESTED_DOIS 200 |
| J04 | EXACT_MATCHES 23230, ENTITIES 70314, UNMATCHED_WORKS_DBLP 14737 |
| J05 | BLOCKS_EMITTED 38626, SINGLETON_BLOCKS 190864, MEMBERS_WITHOUT_KEY 63 |
| J06 | PAIRS_FROM_BLOCKS 863181, DUPLICATE_PAIRS 478667, CANDIDATES 384514 |
| J09 | INPUT_RECORDS = EXPORTED_RECORDS = 671637 |

## Results

- Rejected records: 0 in every job
- Max team size: 37 (`journals/te/AsfawBBCCCCDDEE22`)
- Largest pair expansion: 666
- Largest blocking group: `M0|wang|y`, 175 members (bound 200)
- Provenance: J01 `hadoop-normalization-v2`; J02 `hadoop-source-normalization-v2+hadoop-normalization-v2`
