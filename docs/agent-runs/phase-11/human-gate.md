Phase 11 human gate



Status. APPROVE. Code reviewer's final verdict after repair-06 was APPROVE with no critical or major findings remaining.



Decisions made during this phase, in order.



1\. R3. In process job and idempotency state was not safe across multiple ECS tasks. Decision: resolve with a durable job registry table in DynamoDB.

2\. R4. scripts/cleanup.sh did not exist. Decision: infra engineer writes it now. Importing the Phase 8 CLI created resources into Terraform state is deferred to Phase 12.

3\. R6. The system uses one shared API key with no per caller binding. Decision: accept this as a residual risk for now. Record it in the threat model.

4\. D B1. Behavior on empty inputs to Spark was undefined. Decision: a zero row entity resolution decision table is valid input and should produce a zero row result. A completely empty Hadoop export is not valid input and must fail closed with a clear error message.

5\. F3. The additive jobRegistry field in /readyz. Decision: require readiness v2 as the new readiness contract version.

6\. er v2. The given name guard in the entity resolution policy. Decision: accept it into the policy without running a fresh L08 gold label sample first. Known limitation recorded here: part of the measured precision gain comes from replaying the same labels the guard was derived from. A fresh gold label pass should be done later if time allows.

7\. Point in time recovery on the job registry table. Decision: leave it off, its default setting. This table holds short lived operational state, not a permanent record.

8\. The five AWS integration test suites. Decision: record them as not run for Phase 11. Deferred to Phase 12 and later, once a bounded AWS profile is approved for that work.



Defects found and resolved, by repair file.



repair-01.md. R1 through R8. R1, major, a same paper transitive merge bug in the Spark entity resolution job. Also in this round: a wrongful researcher merge between two different people named Wei Wang and Wen Wang, shared decision IDs between a base decision and its adjudicated replacement, and decisions 1 and 2 above. Test engineer reran the full suite after.



repair-02.md. D SURR 1, security relevant. A UTF 16 surrogate pair in a request could be used to replay another caller's job. Fixed. The re review after this raised N1 through N8.



repair-03.md. N1 through N8 fixed. Test engineer reran the suite.



repair-04.md. A race condition in the decision cache was fixed. The re review after this raised F1, F2, and F3.



repair-05.md. F1 and F2 fixed. Code reviewer's re review returned APPROVE.



repair-06.md. Decision 5 above carried out as readiness v2. Code reviewer confirmed APPROVE again. A changed files check confirmed nothing outside the agreed scope was touched.



Infra and script checks, run by the human outside the agent tools.



shellcheck on scripts/cleanup.sh and scripts/run bounded pipeline.sh. All findings cosmetic or informational. No fix needed.



tfsec on infra/terraform/modules/serving-tables. 28 passed, 15 potential findings, 7 high, 1 medium, 7 low. The high and low findings all share one root cause: DynamoDB always encrypts data at rest by default, so tfsec's generic rule does not fit DynamoDB correctly here. The medium finding restates decision 7 above. No fix needed for any of these.



terraform fmt check recursive, terraform init with no backend, and terraform validate all ran clean, confirmed by the human.



An IAM review of iam.tf was done directly by the human in Phase 9 and still applies, the file has not changed since.



Known limitations.



Phase 10's own record, docs/agent-runs/phase-10/agent-report.md line 653, still says readiness v1. That record describes what shipped in Phase 10, left as is on purpose.



No tool in this session could reach the github, aws api, aws docs, or terraform MCP servers. Every AWS fact in prior phases marked UNVERIFIED stays UNVERIFIED until one of those is reconnected.



The five AWS integration suites are not run, per decision 8.



Breaking changes carried into Phase 12.

The match decision format, version 2.

er v2.

The Spark identity cluster format, version 2.

The entity link cache item format, version 2.

Researcher IDs will need to be regenerated.

A new registry mode setting.

Changes to retention and the vector tag policy.

Readiness v2 as the new readiness contract.



Accepted commit hash. Fill in after commit.

