\# Phase 8 prompt



Spec lines 1434 to 1483, create embeddings and populate S3 Vectors.



\## Work order 1, start of phase



Use storage-engineer and rag-engineer in separate delegated work orders.



Storage-engineer: a bounded embedding work queue using a manifest driven batch design, vector write batches through the S3 Vectors API, authoritative source text and generated profiles stored in ordinary S3, compact metadata (vector key, researcher or community ID, time window, topic or institution IDs, document type, source dataset, model version, text hash, run ID), skip unchanged text by content hash and model version, record failures and retries in RunLedger.



Rag-engineer: deterministic rendering templates for researcher profiles, community profiles, collaboration paths and representative paper summaries, chunking policies, embedding model versioning, retrieval smoke tests, a compact semantic context format.



Required indexes: researcher-profile-v1, collaboration-community-v1, paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1.



Scope decisions:

1\. Embedding model is Amazon Titan Embed Text v2 through Bedrock, region us-east-1, given its low cost.

2\. Queue design is a manifest driven batch design, not SQS, since this is a one time bounded ingestion.

3\. The vector bucket and the five indexes for this phase are created directly through the S3 Vectors API, not through Terraform. Terraform formalizes the real infrastructure in Phase 12.

4\. topic-institution-summary-v1 gets institution level summaries only, no topic linkage, matching the Phase 6 decision that the inputs do not link topics to works.



\## Mid phase decisions



1\. Spark export gave 0 documents for topic-institution-summary-v1 and only 25 for paper-abstract-v1. Decision: spark-engineer adds INSTITUTION summary rows (about 2,025) and a WORK summary for every work (about 30,656, title and venue only, no abstract text). The 194 OpenAlex abstracts in Hadoop are not carried through. This needed a WSL rerun of the Spark collaboration pipeline (run 9f597a61).

2\. The ingestion entry point needs both rag's renderer and storage's loaders, but rag may only depend on storage through ports. Decision: service-engineer adds a bounded batch ingestion main in modules/services, storage-engineer supplies an SDK free EmbeddingPort plus the Bedrock adapter, rag adapts its Embedder to that port.

3\. Bounded AWS ingestion size: use the full 2020-2026 window, about 25,091 vectors, so all 9 live smoke test subjects are covered and every index holds its full corpus for the window.

4\. Who runs the AWS creation and ingestion script: a human only, through a bounded dry run first script in scripts/run-embedding-ingestion.sh. Agents never mutate AWS. Marking the script human only in the constitution is deferred to the next constitutional checkpoint.

5\. The ingestion creates a real S3 bucket for source text and a real RunLedger DynamoDB table, with deletion protection off, so the run exercises the real Phase 7 adapters.

6\. Cost prices were left blank. Cost reports as UNPRICED, counts are still reported in full.



\## Review finding and repair



The first review returned REQUEST\_CHANGES on one major finding: rag imported storage code directly instead of through scholarchain.storage.ports. Decision: fix it in code. storage-engineer exposed the needed metadata key names and limits through the ports, rag-engineer switched its four imports. Re-review returned APPROVE.



\## Checkpoint cleanup



Deleted all three leftover Spark checkpoint folders in WSL (spark-a, spark-b, spark-c), since their runs had already completed and been verified. Output folders were left in place.

