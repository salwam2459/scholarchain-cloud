# Phase 14 test results (index)

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction: "For phases 14 and 15, add review-report.md and test-report.md that index where the verdicts and test counts already live in the agent reports and repair records, nothing new invented." This file is an index only. Each row was extracted by script from the named file and line. The full report is at that location, verbatim.

No test-engineer work order ran in this phase. This index lists the TEST RESULTS field of every report-contract block in this phase's agent reports and repair records that reports a test run, in file order. Counts are as the agent reported them. Cells longer than the limit are cut, and the full text is at the location.

| # | Location | Agent | Work order | TEST RESULTS as reported |
|---|---|---|---|---|
| 1 | `repair-08.md:112` | infra-engineer | WO-14-R08 (Phase 14 repair 08, L15) | The old expressions reproduce the defect (index 2 is flat when api=false). The new expressions render a list of rows for two keys, omit the widget for empty inputs, and produce 10 valid widgets with everything enabled. |
