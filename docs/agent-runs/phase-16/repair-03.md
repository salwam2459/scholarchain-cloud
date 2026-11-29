# Phase 16 repair 03: G2 eval-graph-correctness failed on an empty integrity-violations directory

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

G2 run eval-graph-correctness.20261124T165139Z.b33b85284b5a: `DONE status=FAILED ... exit=1`, frozen at ed47aea as a
negative result. GraphAudit.java:279 could not infer a Parquet schema from the pinned Phase 6 integrity-violations
directory, which holds only _SUCCESS (`human-gate.md`, "G2 failure, GraphAudit fix and re-pin").

## Owner and fix

experiment-engineer, WO-16-E7 (`agent-report.md` item 23): an empty integrity-violations table counts as zero, with a
test that fails without the fix. Commit 90b4771cdb4d138938e45e43736424b7bac4e053. test-tools.sh gave passed=27
failed=2 before the fix and passed=29 failed=0 after it. test-run.sh: passed=45 failed=0. sbt check: 3655 succeeded,
0 failed, 1 canceled. Re-pin: WO-16-E7b (item 24), with a new approval line in the gate.

## Rerun evidence

G2 rerun eval-graph-correctness.20261124T183734Z.497fefdafd2d: outcome succeeded (item 25; its raw/run-record.json).
Left open by human decision: a missing integrity-violations directory reads the same as zero (RV2 finding 7).
