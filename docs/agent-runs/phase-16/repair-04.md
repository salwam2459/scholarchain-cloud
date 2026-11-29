# Phase 16 repair 04: G7 eval-reproducibility BUILD step failed on the DownstreamTimeoutSpec timing assertion

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

G7 rerun eval-reproducibility.20261124T155002Z.f1d73ee1ccb9: `DONE status=FAILED ... exit=1`, frozen at cfddac4.
These steps passed: CLONE, REDERIVE (4 of 4 byte-identical), DEPLOY, ER-REPLAY (0 differences) and HADOOP-REPLAY.
BUILD failed on tests/contracts DownstreamTimeoutSpec R-ADV19-TO-SYNC ("1983 was not less than ..."). Human decision:
G7 is not rerun, and this run is the G7 record (`human-gate.md`, "G6 rerun and G7 rerun (2026-11-24)").

## Owner and fix

- Diagnosis: test-engineer, WO-16-T1, read-only (`agent-report.md` item 22). Verdict (a): the timing bound is too
  tight under full build load; there is no services defect.
- Fix: test-engineer, WO-16-T2 (item 26), a gate-based rewrite of the assertion and its siblings. Commit 4d01941,
  tests/contracts only.
- Review: code-reviewer WO-16-RV1, VERDICT APPROVE with one minor finding (`review-report.md`, "WO-16-RV1").

## Rerun evidence

DownstreamTimeoutSpec runs: 9/0, 9/0 and 8/1 before the fix, then 9/0, 9/0 and 9/0 after it. The scratch mutation
spec gave 6/0. sbt check: 3656 reported, 3655 succeeded, 0 failed, 1 canceled (`human-gate.md`, "Work orders after
G2"). G7 itself was not rerun, by human decision, so its committed record stays FAILED.
