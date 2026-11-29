# Phase 16 repair 02: G6 eval-factory-metrics failed on a local absolute path in raw output

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

G6 run eval-factory-metrics.20261124T151724Z.72f7b877c4f2: `DONE status=FAILED ... exit=1`, reason "raw output holds
a local absolute path (left as written, never edited): results/factory-items.tsv:434". count.py had copied an excerpt
of docs/agent-runs/phase-13/repair-04.md:605 that holds the repository's local path. Frozen as a negative result at
bf2501b (`human-gate.md`, "Run notes and decisions (2026-11-24)").

## Owner and fix

experiment-engineer, WO-16-E4 (`agent-report.md` item 17): count.py masks local root paths in excerpts, with a test
that fails without the fix. Commit 9565ab2c030bb07705f2f0eda67682c4d20a6225. test-tools.sh gave passed=22 failed=4
before the fix and passed=26 failed=0 after it. experiments/_eval/tests/test-run.sh: passed=45 failed=0. Re-pin:
WO-16-E4b (item 18), with a new approval line in the gate.

## Rerun evidence

G6 rerun eval-factory-metrics.20261124T154049Z.a14188feecfa: `DONE status=PASSED`, frozen at 28a451e (item 19). One
count differs from the failed run: R8 went from 4 to 5.
