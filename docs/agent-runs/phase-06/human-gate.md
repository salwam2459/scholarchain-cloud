\# Phase 6 human gate



\## What I reviewed



I read the combined agent report (docs/agent-runs/phase-06/agent-report.md), the independent code review (docs/agent-runs/phase-06/review-report.md), and the test report (docs/agent-runs/phase-06/test-report.md).



I ran the three dry run commands myself:

\- bash -n scripts/run-bounded-pipeline.sh: exit 0, no syntax errors

\- Spark dry run: DONE mode=dry-run pipeline=spark aws\_calls=0

\- Hadoop dry run: DONE mode=dry-run aws\_calls=0



I checked the WEIGHTED\_DEGREE\_NE\_TOTAL\_COAUTHOR\_OCCURRENCES integrity violation count in the final run summary.json. The grep returned nothing, meaning 0 violations. This confirms the oversize team risk raised by the reviewer does not apply to this run (largest team in Phase 4 was 37, well under the cap of 500).



\## Decision



ACCEPTED.



The code review verdict is APPROVE with no critical or major findings. All 11 jobs ran to completion in WSL with 0 integrity violations. The 91 module tests and 34 fixture tests all pass in WSL. The sbt check on Windows passes with Spark tests canceled by design.



\## Scope decisions accepted



1\. Load and reproduction manifests are not promoted to core contracts in Phase 6. That is the first step of Phase 7.

2\. EMR config with checkpoint interval 1 is deferred to Phases 12 to 15.

3\. Jobs 5 and 6 do not report the missing endpoint violation. Jobs 3, 4, 7 and 8 already catch it.

4\. No topic summaries. The inputs do not link topics to works.

5\. The wrong "by construction" sentence at Reports.scala line 49 is a known limit, not fixed in Phase 6.

6\. 1,015 unmerged identity groups (6,375 researchers share an ORCID iD with another) are a known limit of the cautious merge rule.

7\. Merge errors from the Phase 5 probabilistic path (71.8% precision) carry into the graph as a known limit.

8\. Guard hook false positives and the out of date .claude/commands/run-pipeline.md are known limits. The doc is fixed in Phase 17.

9\. The EMR run is a dry run only. The real run is in Phases 12 to 15.

10\. WSL memory kills during development are a known operational limit.

11\. Phase 4 and Phase 5 known limits carry over.



\## Manual changes



None.



\## Remaining risk



The EMR run has not been executed. The real run and its validation come in Phases 12 to 15.



\## Accepted commit hash



6d7ba58

