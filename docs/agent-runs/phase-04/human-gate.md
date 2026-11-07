Phase 4 human gate



What I reviewed

1\. The agent reports for J01 to J09 (DBLP extract, source normalize, exact identifier index and join, blocking, candidate join, publication teams, coauthor pairs, graph candidate export).

2\. The local bounded pipeline run in WSL on the real DBLP slices (10,000 and 5,000 records) and the 200 DOI subsets for OpenAlex, Crossref and ORCID, including the counters and the comparison with the earlier runs.

3\. The adversarial test report (87 tests: XML, Unicode, missing fields, duplicate IDs, common names, giant teams).

4\. The independent code review, the single repair, and the final sbt check on Windows and in WSL.

5\. The EMR smoke script. I ran the syntax check and the dry run myself (aws\_calls=0).

6\. The evidence files in docs/agent-runs/phase-04.



What I accepted

1\. Nine real MapReduce jobs, run order J01, J02, J07, J08, J03, J04, J05, J06, J09, four reducers each.

2\. The two defects found by the adversarial tests, D1 (unclosed record swallowed later records) and D2 (invisible characters split names and titles), and their fixes. Normalization is now version hadoop-normalization-v2.

3\. The review's one major finding (J02 provenance did not record the v2 text rules) and the repair.

4\. The pipeline rerun: counters unchanged, 0 rejects, output identical to the earlier runs apart from the version labels.

5\. The final tests: Windows 1090 passed and 25 Hadoop runtime tests canceled by design, WSL 1115 of 1115 passed.



What I rejected or changed

1\. The Terraform draft is not Phase 4 work. I moved it out of the repo and it is set aside for Phase 12.

2\. A separate Hadoop test project for job level adversarial tests: not needed.

3\. A second code review after the repair: not done (one review, one repair).

4\. Bumping the blocking and feature version labels: not done, the run ID and code version already trace them.

5\. D3 (distinct Devanagari names merge): accepted as a known limit, no fix.



Manual changes

1\. I approved the permission prompts for the agents' file edits and network access.

2\. I ran the syntax check and dry run of the EMR smoke script myself, because the guard hook blocks agents from running it.

3\. I set up WSL Ubuntu with JDK 17 so the Hadoop runtime tests run for real.



Remaining risk

1\. D3: distinct Devanagari names can merge in name matching. I will revisit it in Phase 5.

2\. Job level adversarial coverage comes only from the fixture tests written by hadoop-engineer.

3\. The real data contains no rejects and no oversize groups, only the test fixtures do. The slices come from a few venues.

4\. MatchCandidate and OrcidProfile are Hadoop local stand ins until the Phase 5 core contracts.

5\. The DBLP snapshot label comes from an unverified manifest date, and other manifest fields marked unverified are deferred.

6\. scripts/run-local-pipeline.sh needed three workarounds to run.

7\. The guard hook gives false positives on rsync .env excludes, bash -n on run-bounded-pipeline.sh, and AWS budget wording.

8\. The EMR release in the example config is an example only and will be chosen in Phase 12. The JAR rebuild, security scan and plan approval are Phase 12 to 15 work.



Accepted commit hash: 748d14e

