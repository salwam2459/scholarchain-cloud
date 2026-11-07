# Phase 4 review report

- Reviewer: code-reviewer, read-only
- Scope: `modules/hadoop`, the core mention records, `datasets/`, `scripts/`, `tests/contracts/.../hadoop`
- Verdict: REQUEST_CHANGES. One major finding, no critical findings.

## Gate checks

All seven gate items held:

1. Real MapReduce jobs J01 to J09
2. DBLP record boundaries, including split layouts and unclosed records
3. Pair generation for 0, 1, 2, 3 and larger teams
4. Counters and reject outputs are visible
5. Repeated runs give equivalent output
6. Provenance on every record
7. Adversarial suites are present

## Finding (major, owner hadoop-engineer)

`modules/hadoop/src/main/scala/scholarchain/hadoop/sources/SourceNormalizers.scala:121,151`

- J02 builds its name, title and institution keys with `hadoop-normalization-v2`, but its provenance said only `hadoop-source-normalization-v1`.
- Example: an ORCID organization named "Uni­versity of X" gets a different institution ID under v1 and v2, but both carry the same version label.

## Resolution

Fixed by the single Phase 4 repair. See `repair-01.md`.
