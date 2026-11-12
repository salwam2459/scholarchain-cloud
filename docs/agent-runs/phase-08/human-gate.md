\# Phase 8 human gate



\## What I reviewed



I read the combined agent report, the test report, repair-01, and the independent code review (first REQUEST\_CHANGES, then APPROVE after the fix).



I ran the bounded AWS ingestion myself in three steps: a dry run, the real execute, and a rerun with --no-build to confirm idempotency.



\## Decision



ACCEPTED.



The final code review verdict is APPROVE with no critical or major findings. The final sbt check passed clean: 2,284 passed, 0 failed, 140 canceled by design. The real bounded AWS run embedded 25,091 vectors across all five required indexes, 0 rejected, 0 duplicates, 0 ledger errors, and the retrieval smoke test passed 9 out of 9 cases on both the real run and the rerun. The rerun confirmed idempotency: 0 created, all 25,091 resumed, 0 new tokens, 0 AWS writes.



\## Scope decisions accepted



1\. Embedding model is Amazon Titan Embed Text v2 through Bedrock.

2\. Manifest driven batch queue design instead of SQS.

3\. Vector bucket and indexes created directly through the S3 Vectors API for this phase. Terraform formalizes real infrastructure in Phase 12.

4\. topic-institution-summary-v1 is institution level only, no topic linkage.

5\. Spark export extended to add INSTITUTION summaries and a WORK summary for every work, title and venue only, no abstract text.

6\. Ingestion entry point lives in modules/services, storage exposes an EmbeddingPort, rag adapts to it.

7\. Full 2020-2026 window used for the bounded ingestion, about 25,091 vectors.

8\. The AWS creation and ingestion script is run by a human only for now. Making this a constitutional rule is deferred to the next checkpoint.

9\. Real S3 bucket and RunLedger table created for this run, deletion protection off.

10\. rag's four main code imports of storage were moved behind scholarchain.storage.ports after the review finding.



\## Known limits



1\. paper-abstract-v1 holds title and venue text only, no real abstract text.

2\. topic-institution-summary-v1 holds institution level summaries only, no topics.

3\. Cost is UNPRICED because no PRICE\_\* values were set in the run config. All quantities (tokens, requests, bytes) are reported in full.

4\. Service limits for S3, DynamoDB, Neptune and S3 Vectors remain UNVERIFIED, same as Phase 7.

5\. rag's test files still import storage code outside the ports. The reviewer judged this acceptable since it only affects test code, not rag's main code.

6\. The script restriction making the ingestion script human only is not yet written into the constitution. Deferred to the next checkpoint.

7\. The unchanged text skip path (matching hash and model version) was not exercised live, since the rerun resumed everything through checkpoints instead. Its evidence is the local contract tests.

8\. Phase 4, 5, 6 and 7 known limits carry over.



\## Manual changes



Ran the bounded AWS ingestion script myself: one dry run, one real execute creating 8 AWS resources and embedding 25,091 vectors, and one rerun confirming idempotency. Deleted three leftover Spark checkpoint folders in WSL (spark-a, spark-b, spark-c) after confirming their runs had already completed and been verified.



\## Remaining risk



The AWS resources created by this run are still live: the vector bucket and its five indexes, the curated S3 bucket, and the RunLedger table. They need to be removed later with scripts/cleanup.sh using this run's inventory.txt, or kept if they will be reused in a later phase. Cost has not been confirmed against actual AWS billing, only estimated as well under the 25 dollar budget based on published Titan pricing.



\## Accepted commit hash



(fill in after commit)

