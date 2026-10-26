Phase 2 human gate



Reviewed by me: the agent reports and both code reviews (relayed in this folder), the version ledger, and the three extra changes the agent proposed. I ran sbt check myself three times: once on the first build, once after the Scala 2.12 repair, and a clean run (sbt clean check) after repair 02. All passed, with "build policy: OK", and the last run printed "tests reported: 0" and "all check steps passed".



Not reviewed line by line by me: build.sbt, project/BuildPolicy.scala, project/TestTally.scala, project/Versions.scala, the plugin files, .scalafmt.conf, .gitignore, and .gitattributes. I rely on two code reviews (the second returned APPROVE) and the agent's failing input tests.



Repairs: repair 01 (Scala 2.12 for Spark, core built for Scala 3 and 2.12, based on the instructor's answer, see decisions.md) and repair 02 (review findings 1, 4, 6, 7, and test counts for finding 5).



Accepted: the build as it stands at the second review. I accept the three changes beyond my request (the sbt-projectmatrix plugin, contractTests no longer depending on sparkAnalytics, and the same Scala version dependency rule). I accept as known limits: review findings 2 and 3, finding 5 (partial), and the three cosmetic findings from the second review (the failed count always shows 0, the RequiresAws count is a text search, and the checks run twice).



Cancelled or rejected: nothing.



Notes about the evidence files: prompt.md, repair-01.md, repair-02.md, agent-report.md, and review-report.md were assembled by the orchestrator at my request. They are relays, not verbatim agent output. The repair files hold my original work orders, not the longer versions the orchestrator sent to the agent. Headings were shifted and escaped characters were converted back. The empty module folders were not created, because their owners create them with their first files.



Still open, carried forward:

1\. Finding 8: the build engineer agent file and the course text say "Scala 3 everywhere". A constitutional repair by factory-engineer must fix this wording, add the cross version rule for core to CLAUDE.md, and soften three false positives in the dangerous command guard (a harmless echo with "aws", a git check-attr with a script path, and a read only command naming a hooks path).

2\. Deferred probes: the test stop hook probe and the test engineer refusal probe, now that the build exists.

3\. EMR release: choose 7.3.0 or newer (Scala 2.12.18) and check the Spark and Hadoop patch versions against it. The entity resolution job bundles logback, which could clash with EMR.

4\. Docker is not installed, so the image tag is unchecked.

5\. Windows Spark or Hadoop file tests may need winutils.

6\. The .gitignore ignores dblp\*.xml and \*.xml.gz, which could hide Phase 3 sample files.

7\. Files under datasets/ keep exact bytes, including any CRLF an editor adds.

8\. sbt stays on 1.11.7 and warnings are not fatal.



Decision: I accept Phase 2 as generated, plus repair 01 and repair 02.



Accepted commit hash: see commit.txt

