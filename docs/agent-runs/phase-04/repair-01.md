# Phase 4 repair 01: J02 provenance version

- **Finding:** code-reviewer, major. J02 provenance did not name the text normalization version (v2) behind its keys and IDs. See `review-report.md`.
- **Owner:** hadoop-engineer

## Fix

- `SourceNormalizers.scala`: `Version` is now `hadoop-source-normalization-v2`.
- Every J02 record now has `policyVersion = hadoop-source-normalization-v2+hadoop-normalization-v2`.
- `docs/J02-source-normalize.md` is updated to match.

## Tests added

Two new tests in `SourceNormalizersSpec`:

- Every J02 record carries the composite version.
- Invisible characters do not change J02 names or name-keyed institution IDs.

## Failing without the fix

| Code under test | Result | Failing assertion |
|---|---|---|
| Pre-fix `SourceNormalizers` | 15 passed, 1 failed | `Some("hadoop-source-normalization-v1") did not contain "hadoop-source-normalization-v2+hadoop-normalization-v2"` |
| Pre-fix `SourceNormalizers` and pre-D2 `TextNormalization` | 14 passed, 2 failed | the second failure: `"ana syn th"` did not equal `"ana synth"` |

## `sbt -batch check` after the fix

| Environment | Exit code | Reported | Passed | Failed | Canceled |
|---|---|---|---|---|---|
| Windows | 0 | 1115 | 1090 | 0 | 25 (by design) |
| WSL | 0 | 1115 | 1115 | 0 | 0 |

## Pipeline rerun

- One run, RC=0.
- Counters are identical to the v1 runs. Outputs differ only in their version labels.
- See `pipeline/run.md`.
