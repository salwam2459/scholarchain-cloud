\# Phase 7 human gate



\## What I reviewed



I read the combined agent report (steps 1 to 3, domain-engineer, build-engineer, storage-engineer chunks A to D), the test report, repair-01, repair-02, and the independent code review.



\## Decision



ACCEPTED.



The code review verdict is APPROVE with no critical or major findings. The final sbt check passed clean: 2089 passed, 0 failed, 136 canceled by design (Hadoop and Spark tests that cancel on Windows). The real v2 run probe verified 1,503,519 rows across 24 tables and 420 JSON Lines files with 0 failures, all DynamoDB keys distinct, PUBLISHED\_IN complete at 30,654 rows, and a Neptune load against the fake that completed and stayed unchanged on reload.



\## Scope decisions accepted



1\. OpenSearch is not implemented.

2\. ResearcherMetricCache is not implemented.

3\. Bounded AWS integration tests are deferred to Phase 12 onward.

4\. Spark's non unique row keys for path-queries, path-evidence and researcher-temporal-changes were fixed.

5\. Spark's missing policy version column on PUBLISHED\_IN was fixed.

6\. Spark now also writes a JSON Lines copy of export rows, and core accepts the new format.

7\. Core's vector index configuration was fixed to support all five required indexes.

8\. The LoadManifest and ReproductionManifest provenance exemption is accepted. They are run level metadata, not data rows.

9\. The missing AFFILIATED\_WITH, HAS\_TOPIC, RESOLVES\_TO, DERIVED\_FROM and SUPPORTED\_BY relationships stay a known limit, matching the Phase 6 decision that the inputs do not link topics to works.



\## Known limits



1\. The Neptune loader treats a load completed status as success without checking parse and insert error counts. Deferred to Phase 12 onward, when a real load can be checked against real service behavior.

2\. Retrying a Neptune load request after a lost response could start a duplicate job. Harmless, only costs load time, since IDs are stable.

3\. The S3 staging loader reads JSON Lines copies from the Spark output location rather than staging them separately, so that location has to be kept in place.

4\. A table with too many files could be refused during staging. Did not occur in the real run, matters only at larger scale.

5\. Some Neptune node properties hold nested values and are refused by the loader. This has to be resolved before the real Phase 12 to 15 Neptune load. Which properties and how to resolve them is also deferred to then.

6\. Three new storage config keys have no defaults and fail startup if unset. Intentional, noted for whoever wires up the services in Phase 14.

7\. The JSON Lines copy adds about 2.4 GB on top of the Parquet output.

8\. The cross module contract tests do not yet exercise the JSON Lines reader, the DynamoDB key recheck, or the new policy version rules. storage-engineer's own 272 module tests cover all three and pass.

9\. Service limits for S3, DynamoDB, Neptune and S3 Vectors are UNVERIFIED because the aws-docs MCP server could not connect. Every limit is configuration, not a hardcoded constant.

10\. The guard hook has false positives on text mentioning the AWS SDK or the cleanup script.

11\. rag gets the AWS SDK transitively through storage. Enforced by review, not by the build, for now.

12\. topic-institution-summary-v1 has no producer yet.

13\. Phase 4, 5 and 6 known limits carry over.



\## Manual changes



Deleted the 2.2 GB checkpoints folder left in the WSL run directory after the Phase 6 rerun. The run completed successfully and its outputs were already verified, so the checkpoints were no longer needed.



\## Remaining risk



No real AWS call has been made against any of these adapters. The real Neptune, DynamoDB, S3 and S3 Vectors behavior, including the partial load and nested property issues above, is still unverified. This is deferred to Phase 12 onward.



\## Accepted commit hash



(fill in after commit)

