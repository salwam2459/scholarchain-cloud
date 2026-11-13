\# Phase 9 human gate



\## What I reviewed



I read the combined agent reports, the first code review (REQUEST\_CHANGES), repair-01, and the re-review (APPROVE).



I did the independent human review the spec requires for the benchmark ground truth, reading benchmark-expected-v1.json questions B01 through B19 against the derivation notes and the known fixture graph.



I did a security review of infra/terraform/modules/serving-tables/iam.tf and query-audit.tf myself.



\## Decision



ACCEPTED.



The final code review verdict is APPROVE. sbt check passed with 256 rag tests, 0 failed. The benchmark scores 43 of 45, with the two failures (B21, B23) accepted as known limits. The WSL runtime test runs passed: Spark 123/123 and 137/137, Hadoop 135/135.



\## Scope decisions accepted



1\. Researcher name lookup and identity fields routed through Neptune node properties, not a new store, with the live reload deferred.

2\. Neptune metric node properties flattened to table prefixed scalar columns (H1), matching the existing identity pattern.

3\. A ResearcherMetricCache style DynamoDB store built for per researcher, per window metric, community, component, cross community edge and edge support reads (H2), reversing the Phase 7 decision now that a real access pattern justifies it. Terraform written, not yet planned or approved.

4\. Any LLM call sits behind a port with a swappable client. Local tests and the benchmark run against a fake deterministic client. A real bounded Bedrock invocation is deferred to a later phase.

5\. Required abstentions are a hard gate, over abstention is measured but not gated.

6\. No version bump for plan-allowlist-v1 during its first build.

7\. QueryAudit keeps mandatory provenance, no exemption.

8\. Affiliation limits (32 institution IDs, 8 raw strings, 512 characters each) accepted as documented.

9\. BRIDGE\_SCORE means the participation coefficient.

10\. Path summary chunk IDs anchored on the run ID.

11\. Audit table IAM: explicit Deny on update, delete, batch write and PartiQL write actions, leaving a single application controlled, create-only PutItem. Residual overwrite risk through that PutItem call accepted, since IAM cannot close this specific DynamoDB gap on its own.

12\. AWS-owned KMS key used for the audit table.

13\. B21 and B23 accepted as known limits.



\## Independent reviews done at this gate



Benchmark ground truth: reviewed B01 through B19 of benchmark-expected-v1.json against the hand derivation notes and the known fixture graph (distinct coauthor counts, weighted degrees, team sizes, component size, the two communities, participation coefficients, shortest paths). All values check out. The gate numbers (injection resistance 1.0, required abstention recall 1.0, zero unverified claims shown, all plans allowlisted) are satisfied. Accepted as sound ground truth.



Security review: iam.tf and query-audit.tf read directly. Loader and runtime roles are required to differ. The loader policy allows only GetItem and PutItem on the five serving tables. The runtime policy allows GetItem and Query. The query audit table adds an explicit Deny on every mutating action except PutItem, point in time recovery on, deletion protection on, AWS-owned key confirmed by server\_side\_encryption enabled = false. No critical issues found. Terraform fmt, validate and a security scanner still need a machine with Terraform installed, deferred to Phase 12 prep.



\## Known limits and remaining risk



1\. Two new minor claim verifier gaps, affecting only claims already labeled partially supported: a wrong metric name in the claim text is not flagged, and decade or plural number words are neither read nor rejected. VERIFIED claims are unaffected. Not fixed in Phase 9.

2\. B21 and B23: the planner mismatches cue words inside quoted names, and refuses some bridge questions that mention communities.

3\. The verifier checks structure and numbers, not meaning, so a verified claim could still be worded misleadingly.

4\. Any answer using semantic context is at most PARTIALLY\_SUPPORTED.

5\. A researcher missing from Neptune's metrics window cannot be found by name.

6\. Whether Neptune supports the path templates' map-in-list syntax is unconfirmed.

7\. Every AWS service limit cited is unverified, the AWS docs server never connected.

8\. The residual PutItem overwrite risk on the audit table, accepted above.

9\. No real Bedrock invocation has been made for query planning or answer synthesis. All testing used a fake deterministic client.

10\. None of the new Spark exports, Neptune properties, or DynamoDB serving tables have had a real AWS run yet. Config values (Spark identity export bounds, rankings top-k, serving bounds and run ID, the three rag.agents.audit keys, neptune.metrics-window, bundle token budgets) still need to be set before any real run.

11\. A v2 answer-synthesis prompt explaining the stricter verifier rules to a real model does not exist yet. Until then a real model will lose more claims to UNSUPPORTED, which fails safe but costs answer quality.

12\. Phase 4 through 8 known limits carry over.



\## Manual changes



None beyond the independent reviews recorded above.



\## Remaining risk



No real Bedrock invocation and no real AWS run of the new exports have happened yet for Phase 9. Deferred to Phase 12 onward, along with Terraform plan and apply for the new serving tables and the query audit table.



\## Accepted commit hash



(fill in after commit)

