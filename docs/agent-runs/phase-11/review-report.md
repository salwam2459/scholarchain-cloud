# Phase 11: review report

The verdict and findings of code-reviewer for the step 2 adversarial read-only review of the whole repository (HEAD a3c4e62) and the full uncommitted Phase 11 test diff, verbatim. The orchestrator assembled this file and changed nothing inside the report. The three re-reviews of the repair loop are in `repair-02.md`, `repair-04.md`, `repair-05.md` and `repair-06.md`.

Scope sent to the reviewer: the complete repository, reviewed in the 12-step order of the spec, and the uncommitted diff, which at that point contained only the new adversarial test suites under `tests/contracts/**` and `tests/spark-fixtures/**`. The work order listed the defects that the step 1 tests had already exposed (D1 to D5, D-B1, D-C1, D-D1 to D-D5, and a flaky storage timing test) and asked the reviewer not to report them again unless it found a broader root cause or more impact. It also listed four residual risks from the test reports and asked the reviewer to judge whether each was a finding.

Outcome, outside the verbatim report:
- VERDICT: REQUEST_CHANGES, with four major new findings (R1, R2, R3, R4) and four minor ones (R5 to R8), plus an extension of D-B1.
- Human decisions on the findings that needed one: R3 durable registry; R4 author `cleanup.sh` now, import deferred to Phase 12; R6 accepted as residual risk; D-B1 empty ER decisions valid and empty Hadoop export fails closed.
- The repair loop that followed is in `repair-01.md` to `repair-06.md`.

---

## code-reviewer final report (verbatim)

## Phase 11 step 2: read-only adversarial review (HEAD a3c4e62 plus the uncommitted Phase 11 test diff)

**Verdict: REQUEST_CHANGES.** The known major defects (D1/D2, D-D1) are still in the code. I also verified three new major findings (R1, R2, R3) and one major cost and cleanup risk (R4). Phase 11 cannot pass its gate ("No critical or major verified finding remains") until these are fixed.

### Diff scope and ownership
- Every new file is under `tests/contracts/src/test/scala/scholarchain/tests/adversarial/**` or `tests/spark-fixtures/src/test/scala/scholarchain/tests/adversarial/**`. That is `test-engineer`'s territory, and no production path changed. The only other new files are compiled build output under `tests/*/target/**`, and git does not list them.
- The Scala 2.12 suite `tests/spark-fixtures` imports `scholarchain.spark.*`. The Scala 3 suite `tests/contracts` imports only Scala 3 modules. Both follow the CLAUDE.md test-suite rule.
- I found no ownership violation.

### Known findings: confirmed, with extra root cause where I found one
- **D1/D2 confirmed.** `DecisionEngine.scala:133-155` (rule 4 compares positions only inside `sameWorkSameAuthor`) and `:271`. The Spark identity stage adds nothing to stop these merges. See R1, which also over-merges even after D1 is fixed.
- **D-D1 confirmed** at `ApiSettings.scala:313,320` and `Jobs.scala:102,147`. I checked `QueryService.scala:100` (`plusMillis` with up to `Long.MaxValue` milliseconds). It does not overflow `Instant`, so there is no extra crash path there.
- **D-D2 confirmed** at `ApiSettings.scala:273`.
- **D-B1 confirmed, with a broader root cause.** `CollaborationPipeline.scala:450-453` has the same "no rows means mismatch" logic for Hadoop run IDs. If every Hadoop export table is empty, `hadoopRunIds` is empty and the run throws in the same way as the empty ER decision table at `:454-457`.
- **D3, D4, D5, D-C1, D-D3/D4/D5 and the flaky timeout label:** I did not re-check these against the code. I have no dispute with them.

### New findings

**R1 [major] Spark identity over-merges through transitive closure.** `modules/spark/src/main/scala/scholarchain/spark/identity/IdentityResolution.scala:205-287`, owner `spark-engineer`.
- A candidate cluster is the connected components of ACCEPTED decisions (`:206-218`).
- It is marked contradicted only by an explicit non-ACCEPTED decision inside the cluster (`:222-229`) or by more than one ORCID (`:230-235`).
- Nothing checks that two mentions of the same work, in different author slots, cannot be one person.
- **Failing input:** DBLP work w has m:p1 "Wei Wang" (slot 1) and m:p2 "Wen Wang" (slot 2). An OpenAlex mention m:q1 is on the same work. The decisions are p1~q1 ACCEPTED (correct, same slot) and p2~q1 ACCEPTED (the D1 output). No p1~p2 decision exists, because candidates are cross-source.
- **Result:** {p1, p2, q1} becomes one MERGED researcher with no reason code. The real p1–p2 coauthor edge becomes a self-pair at `CoauthorGraphJob.scala:133-152` and leaves the graph; it appears only in `dropped-self-pairs`.
- This path survives a fix to D1 whenever any two ACCEPTED links share an endpoint. `tests/.../identity/ConflictEndpointGraphSpec.scala` does not cover it.
- **Fix:** treat two mentions of the same (source, workId) in one cluster as a contradiction.

**R2 [major] One decision ID for two different decisions.** Owners: `domain-engineer` for the ID contract, `entity-resolution-engineer` for the adjudicator.
- `modules/core/src/main/scala/scholarchain/core/Matching.scala:10,57-64` defines `decisionId = MatchDecisionId.of(sourceId, targetId, policyVersion, runId)`. The outcome is not part of it.
- `modules/entity-resolution/.../adjudication/Adjudicator.scala:341-355` builds the adjudicated decision with the base decision's source, target and policy and the same `stamp.runId`.
- `CollaborationPipeline.scala:447-457` requires one ER run ID across base and adjudicated decisions. So in any valid run, a base REJECTED or UNRESOLVED decision and its superseding adjudicated decision with a different outcome share one ID.
- **Failing input:** base (m:a, m:b) UNRESOLVED, adjudicated (m:a, m:b) ACCEPTED in the same run. Both get one `decisionId`.
- **Impact:** both also get the same EntityLinkCache key (`EntityLinkCacheTable.scala:84-95`). Writes are create-only, so whichever decision is written first wins and the superseding one becomes a conflict. Any evidence or provenance that cites a `decisionId` cannot tell the two apart.
- This is latent today: `EntityLinkCacheTable.put` has no production caller. I am confirming the reported residual ("MatchDecision ID does not bind the outcome") as a real finding.

**R3 [major] Job and idempotency state live in one ECS task.** `modules/services/.../jobs/Jobs.scala:76-80,137-141` and `JobService.scala:28-30`, owner `service-engineer`.
- **Failing input:** two Fargate tasks behind a load balancer. A POST with `Idempotency-Key: k` lands on task A, and the client's retry lands on task B.
- **Result on task B:** the workflow runs a second time, with a duplicate LLM spend and duplicate QuerySession and QueryAudit items. The response is not marked replayed and has a new jobId.
- **Also:** `GET /v1/jobs/{id}` routed to the other task returns 404 for a job that is running. After a task restart, answers already stored in EvidenceBundle cannot be reached through the Jobs API.
- This breaks the spec requirement "Idempotency-Key support" as soon as the ECS maximum is above 1. I am confirming the reported residual as major.

**R4 [major, cost and cleanup] AWS resources created outside Terraform, with no cleanup path.** `scripts/run-embedding-ingestion.sh:35-37, 856-866, 917-980`, owner `infra-engineer` (human decision required).
- The script creates the curated S3 bucket, the S3 Vectors bucket and its 5 indexes, and the DynamoDB RunLedger table (deletion protection configurable) with the AWS CLI, not Terraform. This was sanctioned by the Phase 8 human decision.
- Its inventory says cleanup goes through `scripts/cleanup.sh` (`:877`). **That script does not exist:** `scripts/` holds only `wsl-sync.sh`, `run-local-pipeline.sh`, `run-bounded-pipeline.sh`, `run-embedding-ingestion.sh` and `lib/`. Lifecycle stage L23 in `docs/agents.md` cannot be carried out.
- **Impact:** recurring cost for orphaned resources. Phase 12 Terraform will hit "already exists" on the same names unless an import plan is written.

**R5 [minor] Serving-tables IAM does not enforce create-only.** `infra/terraform/modules/serving-tables/iam.tf:4-6,21-27`, owner `infra-engineer`.
- The comment calls the loader's PutItem a "conditional create", but IAM cannot enforce a condition expression.
- Unlike `query-audit.tf:32-45`, this residual is not documented, and there is no explicit Deny for UpdateItem, DeleteItem or PartiQL.
- **Failing input:** an unconditional PutItem by the loader role overwrites a serving row of an earlier run.

**R6 [minor] No caller binding on sessions, jobs, evidence or explain.**
- `QueryRequestParser.scala:132-135` accepts any client-supplied `sessionId` (used at `QueryService.scala:93`). The Jobs, Evidence and Explain routes (`Routes.scala:58-113,161-180`) look records up by ID only.
- **Failing input:** caller X sends `{"sessionId":"<Y's session>"}` and its queries are appended to Y's session.
- This is mitigated by the single shared key (`AuthAndMalformedSpec` R-ADV19-SCOPE pins it) and by random UUID IDs (`Messages.scala:149-150`). It is acceptable for the course deployment only if the threat model records it (spec line 2719). Owners: `service-engineer`, and `documentation-engineer` for the threat model.

**R7 [minor] Weak or tautological assertions in the new Phase 11 tests.** Owner `test-engineer`.
- `AuthAndMalformedSpec.scala:311-312` accepts `status == 400 || status == 200`, so it cannot fail.
- `UnresolvedConflictingEndpointSpec.scala:199,205` asserts only `errors(...).nonEmpty` while also passing a forged edge ID. The error could come from the edge-ID check, so a broken endpoint check would still pass.
- `LogRedactionSpec.scala:121` passes if either `{jobId}` or `<unmatched>` appears.
- `ConflictEndpointGraphSpec` has no same-work transitive case (see R1).

**R8 [minor] ER evaluation overstates what reaches the graph.** `modules/entity-resolution/docs/er-v1-evaluation.md:46`, owner `entity-resolution-engineer`.
- The document says "Downstream stages merge only ACCEPTED pairs ... UNRESOLVED never adds a merge".
- Its precision is measured pair by pair. Transitive closure at `IdentityResolution.scala:210-218` merges pairs that were never decided, so cluster-level over-merging is neither measured nor reported.

### Residuals I judged not to be findings
- **"Bridges" as community-relative measures only.** CLAUDE.md says "bridge measures". BridgeJob computes participation coefficient and cross-community degree, and `BridgeMeasureKnownGraphSpec.scala:18-21` states that graph-theoretic bridges and articulation points are not an output. This is not a defect. Documentation must not claim graph bridges or articulation points.
- **No README, architecture, threat model or report yet.** `docs/` holds only `agents.md` and `reports/` only `.gitkeep`, so there are no unsupported top-level claims to check. Those documents are due in later phases.

### Areas checked with no defect found
- API key check (`ApiKeyAuth.scala`): constant-time compare; repeated headers refused.
- Router: authentication applied before route existence and before the body bound; exception messages never logged.
- Neptune reads are fixed, parameterized openCypher templates (`ReadTemplates.scala`).
- Claim verifier (`ClaimVerificationAgent.scala`): only deterministic evidence can verify a claim; a path claim needs at least 2 researchers (`AnswerDraft.scala:262`).
- Hadoop partitioner and pair expansion are deterministic and team size is bounded.
- `run-bounded-pipeline.sh` checks bounds, cost and clean tree, and its CLI query inputs are regex-checked.
- `wsl-sync.sh` restricts where `--delete` can act.

### Owners
- `spark-engineer`: R1; D-B1 together with the `:450-453` extension.
- `domain-engineer`: R2 (ID contract); D4.
- `entity-resolution-engineer`: R2 (adjudicator), R8; D1, D2, D3, D-D3, D-D4, D-D5.
- `service-engineer`: R3, R6; D-D1, D-D2.
- `infra-engineer`: R4 (also needs a human decision), R5.
- `test-engineer`: R7.
- `documentation-engineer`: threat-model entry for R6.
- `hadoop-engineer`: D5. `storage-engineer`: D-C1 and the flaky timeout-label test.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 11 step 2 - adversarial read-only review of the full repository (HEAD a3c4e62) and the uncommitted Phase 11 adversarial test diff
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] modules/spark/src/main/scala/scholarchain/spark/identity/IdentityResolution.scala:205-287 - decisions p1~q1 ACCEPTED, p2~q1 ACCEPTED, p1/p2 on the same DBLP work in different slots, no p1~p2 decision - Wei Wang and Wen Wang merged with no reason code; their real coauthor edge becomes a self-pair dropped at CoauthorGraphJob.scala:133-152 - owner: spark-engineer
  - [major] modules/core/src/main/scala/scholarchain/core/Matching.scala:10,57-64 plus modules/entity-resolution/src/main/scala/scholarchain/er/adjudication/Adjudicator.scala:341-355 - base UNRESOLVED and adjudicated ACCEPTED decision for (m:a, m:b) in one ER run (required by CollaborationPipeline.scala:447-457) - identical decisionId and identical EntityLinkCache key (EntityLinkCacheTable.scala:84-95); the superseding decision becomes a create conflict; citations by decisionId are ambiguous (latent: no production put caller yet) - owner: domain-engineer (ID contract), entity-resolution-engineer (adjudicator)
  - [major] modules/services/src/main/scala/scholarchain/services/api/jobs/Jobs.scala:76-80,137-141 and JobService.scala:28-30 - same Idempotency-Key retried on a second ECS task - workflow runs twice (duplicate LLM cost and audit items), job lookups 404 on the other task, stored answers unreachable after a restart; breaks spec idempotency once the ECS maximum is above 1 - owner: service-engineer
  - [major] scripts/run-embedding-ingestion.sh:35-37,856-866,877,917-980 - live S3, S3 Vectors, and DynamoDB resources created by CLI outside Terraform; inventory points to scripts/cleanup.sh, which does not exist - orphaned cost, L23 cleanup cannot be carried out, Phase 12 Terraform name collisions unless imported - owner: infra-engineer (human decision)
  - [minor] infra/terraform/modules/serving-tables/iam.tf:4-6,21-27 - unconditional PutItem by the loader role - overwrites a serving row of an earlier run; create-only residual not documented, unlike query-audit.tf:32-45 - owner: infra-engineer
  - [minor] modules/services/src/main/scala/scholarchain/services/api/query/QueryRequestParser.scala:132-135; QueryService.scala:93; Routes.scala:58-113,161-180 - caller supplies another session's ID - queries appended to that session; no caller binding on jobs, evidence, or explain (mitigated by one shared key and UUID IDs; must be in the threat model) - owner: service-engineer, documentation-engineer
  - [minor] tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/AuthAndMalformedSpec.scala:311-312; edges/UnresolvedConflictingEndpointSpec.scala:199,205; redaction/LogRedactionSpec.scala:121 - assertions that accept either outcome, or are satisfied by the forged edge ID instead of the endpoint check - tests pass on broken behavior; R1 case not covered by identity/ConflictEndpointGraphSpec - owner: test-engineer
  - [minor] modules/entity-resolution/docs/er-v1-evaluation.md:46 - transitive merges of pairs that were never decided (R1) - pairwise precision reported as what the graph receives; cluster-level over-merge uncertainty not reported - owner: entity-resolution-engineer
  - [confirm/extend D-B1] modules/spark/src/main/scala/scholarchain/spark/jobs/CollaborationPipeline.scala:450-453 - every Hadoop export table empty - hadoopRunIds is empty, so the run throws, the same root cause as :454-457 - owner: spark-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Every new finding was verified by reading the cited lines. D1/D2, D-D1, D-D2, and D-B1 locations confirmed; D3, D4, D5, D-C1, D-D3/D4/D5, and the flaky timeout label were not re-checked. Phase 11 diff confined to tests/**.
ASSUMPTIONS: The ECS deployment may run more than one task (Phase 12 not yet authored). Whether ER scoring accepts both p1~q1 and p2~q1 depends on the data; R1 is stated for the decision table given, which D1 shows can occur.
RISKS: R2 becomes active as soon as a loader calls EntityLinkCacheTable.put. R3 becomes active at ECS desired count above 1. R4 costs money until cleanup exists. README, architecture, threat model, and final report do not exist yet.
MANUAL ACTION REQUIRED: Human decision on R4 (Terraform import vs. recreate; cleanup.sh authoring) and on accepting the single-key no-tenant model (R6).
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: Repair loop - orchestrator routes findings by owner; test-engineer reruns the adversarial suites; code-reviewer rereads the complete diff.
```
