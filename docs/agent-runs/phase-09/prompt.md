\# Phase 9 prompt



Spec lines 1484 to 1575, the runtime collaboration analysis agents.



\## Work order, start of phase



Use rag-engineer. Chunks A to D:

A. QueryPlannerAgent and ResearcherResolverAgent.

B. CollaborationMetricsAgent, PathFinderAgent, CommunityAnalystAgent.

C. SemanticContextAgent and EvidenceBuilderAgent.

D. AnswerSynthesisAgent, ClaimVerificationAgent, the audit stage.



Required controls: version every prompt and schema, validate every model output, bounded retry only, treat retrieved text as untrusted, apply context and token budgets, abstain when identity or evidence is insufficient, never expose hidden chain of thought. No universal ranking formula, rank by the metric the question asks for.



Scope decision: any LLM call goes behind a port with a swappable client. sbt check and the benchmark query suite run against a fake deterministic client. A real bounded Bedrock invocation is deferred to a later phase.



\## Blocking issues found during Chunk A and B, and decisions made



Chunk A found that core's QueryPlan had no venue, institution or multi window fields, and no runtime store could look researchers up by name.



Decision: route through Neptune properties. domain-engineer extended QueryPlan to v2 with QueryIntent. spark-engineer exported identity fields, nameKey and affiliations as Neptune researcher node properties. storage-engineer added a bounded name key read template. No new Terraform, the live reload against real Neptune stays deferred, same as the Bedrock call.



Chunk B raised two decisions, H1 and H2.



H1: real Neptune loads reject the five researcher metric tables (a provenance struct column, array columns, repeated column names). Decision: option 1, Spark flattens. spark-engineer rewrote the metric node properties as table prefixed scalar columns, provenance flattened, lists as JSON strings, matching the pattern already used for researcher identity.



H2: no queryable store held the per researcher metric, community, component, cross community edge or edge support rows across every window. Decision: option 1, DynamoDB. This reverses the Phase 7 decision not to build ResearcherMetricCache, now that there is a real access pattern for it. Rows keyed by (id, window). spark-engineer added keys for cross-community-edges, edge-support and ranking tables. storage-engineer wrote the loader, the adapter, and a store-agnostic CollaborationReadPort plus fakes so Phase 9's tests run without AWS. infra-engineer wrote the Terraform, planned and approved later, not during this phase.



\## Decisions 1 through 9, made after the first combined report



1\. Abstention gate: required abstentions are a hard gate, over abstention is measured but not gated. Accepted as built.

2\. No version bump needed for plan-allowlist-v1, still its first build.

3\. QueryAudit keeping mandatory provenance instead of an exemption, accepted.

4\. Affiliation limits (32 institution IDs, 8 raw strings, 512 characters each), accepted as documented.

5\. BRIDGE\_SCORE meaning the participation coefficient, confirmed.

6\. Path summary chunk IDs anchored on the run ID, accepted.

7\. Fix required and done: the audit table's IAM policy cannot allow the runtime role to overwrite an existing entry through update, delete, batch write or PartiQL write actions. Option A: an explicit Deny on those actions, leaving a single application controlled PutItem that the application sends with a create-only condition. The residual risk, that an application bug in that PutItem call could still overwrite an entry, is accepted, since IAM alone cannot close this specific gap for DynamoDB PutItem.

8\. AWS-owned KMS key used, not a customer managed key.

9\. B21 and B23 (two benchmark questions the planner gets wrong) accepted as known limits, not fixed now.



\## Review finding and repair



The first review returned REQUEST\_CHANGES on four findings. The real ones: the claim verifier missed numbers written as words or with suffixes, and did not check that names and path hops in a claim's text matched its checked facts, either of which could let an invented detail show as VERIFIED. rag-engineer fixed both, each with a test that failed on the old code. A formatting finding turned out to be no problem. Re-review returned APPROVE.



Two new minor findings from the re-review do not block the phase, recorded as remaining risk in human-gate.md.

