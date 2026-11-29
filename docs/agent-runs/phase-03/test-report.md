# Phase 3 test results (index)

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction: "For 02, 03, 05, 09, 10 and 12, add a test-report.md only if the transcripts record a test run with counts, pointing at that record and marked reconstructed." No test-engineer report was required for this phase. This file is an index only. Each row points at a committed record, assembled from the session transcripts, that reports a test run with counts. The counts are as the agent reported them; nothing was rerun or invented.

| # | Location | Agent | Work order | TEST RESULTS as reported |
|---|---|---|---|---|
| 1 | `agent-report-datasets.md:89` | dataset-engineer | Phase 3 (dataset-engineer part): dataset manifest, bounded scripts, synthetic samples, schema notes for DBLP, OpenAlex, ORCID, Crossref | validate-manifest.sh 60/60 PASS |
| 2 | `agent-report-domain.md:90` | domain-engineer | Phase 3, domain half (docs/course/spec.md Phase 3; human decisions 1-8) | core3 (Scala 3.3.6): 293 run, 293 succeeded. core2_12 (Scala 2.12.18): 293 run, 293 succeeded. sbt check: "tests reported: 586 (succeeded 586, failed 0, errors 0, skipped 0, ignored 0, canceled 0, pending 0)"; "all check steps passed". No compiler warnings on either build. |
| 3 | `repair-01-datasets.md:106` |  |  | validate-manifest.sh 100/100 PASS. The m6 symlink case was skipped (INFO): this |
| 4 | `repair-01-domain.md:172` | domain-engineer | Phase 3 domain half, repair 01 (human decisions 1-4; reviewer findings Major 1, 4, 5 and Minor 7, 8, 10, 11, 12, 13) | sbt check: core Scala 3 build 368/368 passed, core Scala 2.12 build 368/368 passed; tally "tests reported: 736 (succeeded 736, failed 0, errors 0, ...)". 8 suites per build. |
| 5 | `repair-02-domain.md:151` | domain-engineer | Phase 3, domain half, repair 02 (revised): M1 and m1 only; revert m2, m3, m4 | core3 377 run: 377 succeeded, 0 failed, 0 canceled, 0 ignored, 0 pending; core2_12 the same; total 754 succeeded, 0 failed, 0 ignored |
