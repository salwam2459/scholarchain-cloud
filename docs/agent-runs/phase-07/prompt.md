\# Phase 7 prompt



Spec lines 1349 to 1432, storage adapters and loading.



\## Work order 1, start of phase



Step 1: have the owning agent for modules/core promote the load manifest and reproduction manifest structures from Phase 6 into core contracts, matching the ownership map in docs/agents.md.



Step 2: use the storage-engineer agent to implement ports, adapters, loaders and contract tests for the ScholarChain storage layer. Required adapters: ordinary S3, DynamoDB, Neptune, S3 Vectors. Required vector indexes: researcher-profile-v1, collaboration-community-v1, paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1. Required tests: serialization and deserialization, idempotent reload, missing and malformed metadata, duplicate vector keys, Neptune coauthor edge endpoint and evidence validation, DynamoDB conditional write behavior, using local fakes or test containers.



Scope decisions:

1\. OpenSearch is not implemented. The spec marks it optional, only needed for hybrid lexical and vector retrieval or a measured hot tier, which is not being built.

2\. The optional ResearcherMetricCache DynamoDB table is not implemented.

3\. Bounded AWS integration tests are deferred to Phase 12 onward, once Terraform provisions real infrastructure. Phase 7 testing uses local fakes or test containers only.



\## Work order 2, fixes before review



Four real defects found while building storage, fixed before the review, not new scope:

1\. Spark's ExportJob.scala had non unique row keys for path-queries, path-evidence and researcher-temporal-changes. Fixed so every row has a unique key.

2\. Spark's PUBLISHED\_IN relationship rows were missing the policy version column needed by Neptune. Added it.

3\. Spark now also writes a JSON Lines copy of the export rows alongside Parquet, so storage can read them without a Parquet reader. Core accepts the new format.

4\. Core's storage.vector-index configuration key only supported one index. Fixed to support all five required indexes.



Accepted without change: the LoadManifest and ReproductionManifest provenance exemption (they are run level metadata, not data rows, so the generic provenance shape does not apply). The missing AFFILIATED\_WITH, HAS\_TOPIC, RESOLVES\_TO, DERIVED\_FROM and SUPPORTED\_BY relationships stay a known limit, matching the Phase 6 decision that the inputs do not link topics to works.



\## Review



code-reviewer, read only, scope: everything changed in Phase 7 across modules/core, modules/spark, modules/storage, tests/contracts, build.sbt, project/Versions.scala. Verdict: APPROVE, no critical or major findings.

