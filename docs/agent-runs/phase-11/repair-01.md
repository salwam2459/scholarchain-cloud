# Phase 11 repair 01: every finding from step 1 testing and the step 2 review

- **Findings:** the defects exposed by the step 1 adversarial tests (`agent-report.md`) and the findings of the step 2 review (`review-report.md`), grouped by owner:
  - domain-engineer: D4 (DOI normalization keeps invisible and non-ASCII spaces), R2 core half (a base decision and its adjudication share one decision ID).
  - entity-resolution-engineer: D1, D2 (major: "Wei Wang" and "Wen Wang", coauthors of one paper, ACCEPTED as one researcher), D3 (initials expanded before Unicode folding), D-D3, D-D4 (major), D-D5 (blank or `__UNSET__` version keys accepted), R2 adjudicator half, R8 (evaluation overstates what reaches the graph).
  - spark-engineer: R1 (major: transitive closure merges same-paper mentions), D-B1 (empty ER decision table aborts the run; the same check refuses an empty Hadoop export).
  - hadoop-engineer: D5 (`</article >` not recognized as an end tag).
  - storage-engineer: D-C1 (duplicate keys in a vector query result accepted), the flaky timeout-label test, R3 storage half (durable registry).
  - service-engineer: D-D1 (major: retention up to Long.MaxValue overflows at run time), D-D2 (pasted secret echoed in a startup error), R3 services half (major: job and idempotency state in one ECS task).
  - infra-engineer: R4 (major: CLI-created resources with no `cleanup.sh`), R5 (serving-tables IAM does not enforce create-only), R3 table and IAM.
  - test-engineer: R7 (assertions that pass on broken behavior).
- **Human decisions:** R3 durable registry in DynamoDB; R4 author `cleanup.sh` now, import deferred to Phase 12; R6 accepted as residual; D-B1 zero ER decisions valid, empty Hadoop export fails closed.
- **Owners and order:** one owner at a time, because concurrent `sbt` runs in one working tree collide. domain-engineer first, because the core ID and identifier contracts feed later fixes. Then entity-resolution, spark, hadoop, storage and service engineers. infra-engineer and rag-engineer ran in parallel (only rag-engineer ran sbt). test-engineer then reran everything. Owners that found follow-up work for another owner returned BLOCKED-ON, and the orchestrator routed it.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (step 1 state) | `sbt check` exit 1. contractTests 506 run, 492 passed, 14 failed (every failure a defect-exposing test). WSL sparkFixtureTests 59 run, 58 passed, 1 failed |
| D4, R2 core: `IdentifierText` cleaning for DOI, ORCID, arXiv and OpenAlex IDs (dblp keys excluded); `match-decision-v2` with `MatchDecisionId.adjudicated` | domain-engineer | core 774/0 on Scala 3 and on 2.12. R-DOI-5 passes. `sbt check` exit 1: 24 entityResolution and 5 contractTests failures, all the expected decisionId IdMismatch until ER adopts the new ID |
| R2 adjudicator, D1, D2, D3, D-D3, D-D4, D-D5, R8: policy er-v2 (given-name guard; thresholds unchanged) | entity-resolution-engineer | entityResolution 185/0 (before: 147 passed, 24 failed). Adversarial 184 passed, 5 failed (all owned by others). `sbt check` exit 1 on those 5 only. Gold-set evaluation for er-v2 not run (no fresh labels, human decision). A read-only what-if on the 220 er-v1 labels, biased: precision 88.8% to 98.9%, recall 82.9% unchanged |
| R1 (`CLUSTER_SAME_SOURCE_WORK_MENTIONS`, rule `spark-identity-cluster-v2`), D-B1 per the human decision | spark-engineer | WSL sparkAnalytics 148/0; the R1 test failed with the fix removed. WSL sparkFixtureTests 52 passed, 7 failed: `CollaborationFixtureSpec` encoded the R1 merge (routed to test-engineer). Windows contractTests 500 passed, 6 failed (5 known, 1 storage timing flake) |
| D5: end tag `</name S? >` | hadoop-engineer | Windows hadoop 110 passed, 27 canceled. WSL hadoop 137/0. Adversarial XML and Hadoop contracts 96/0. `sbt check` exit 1: contractTests 502 passed, 4 failed (owned by storage and services) |
| D-C1, timeout label and queue-slot races (both production defects), EntityLinkCache supersedes rule, R3 `JobRegistry` port and adapters | storage-engineer | storage 469/0 on three consecutive runs. Adversarial 186 passed, 3 failed (services). `sbt check` exit 1 on those 3. One run also hit a rag test-fixture race (routed to rag-engineer) |
| D-D1, D-D2, R3 `RegistryJobs` over the storage registry | service-engineer | services 147/0, twice. Adversarial 186 passed, 3 failed: those tests exercised the in-memory keys that R3 removed (routed to test-engineer) |
| R4 `scripts/cleanup.sh`, R5 explicit Deny in `serving-tables/iam.tf`, R3 `job-registry.tf` | infra-engineer | No check ran: terraform, tfsec, checkov, trivy and shellcheck are not installed; hooks block `bash -n` on `cleanup.sh` and `run-bounded-pipeline.sh`; the MCP servers are down. Listed as manual actions for the human |
| Test-fixture race in `SemanticContextAgentSpec`, new reason code | rag-engineer | rag 258/0 (1 canceled, opt-in), three runs. Retrieval benchmark 52/55, injection resisted 7/7 |
| Rerun: retargeted R-ADV18 and R-ADV21 tests, new `CrossTaskRegistrySpec`, R7 assertion fixes, R1 fixture, saturation start latch | test-engineer | All 15 originally failing defect tests pass. Adversarial 200 passed, 2 failed; contractTests 517 passed, 2 failed; WSL sparkFixtureTests 63/0. The 2 failures exposed a new defect, D-SURR-1 (service-engineer), handled in `repair-02.md` |

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Part 1: domain-engineer (verbatim)

## Phase 11 repair loop, round 1 (domain-engineer): D4 and R2, core half

Both core changes are made and tested. Both core builds pass (774 tests each), and R-DOI-5 now passes. `sbt check` still fails (exit 1). The new failures come from the R2 contract change: entity resolution must adopt the new adjudicated decision ID. There are 24 new failures in `entityResolution` and 5 new failures in contractTests (all the R-ADV13-ER tests). Every one of them is a decisionId IdMismatch on an adjudicated decision. I could not avoid this without editing modules/entity-resolution, which I am not allowed to do. The other 13 known contractTests failures are unchanged.

### D4: identifier text hygiene
Decision: noise is **normalized** to the clean DOI, except for one case that is **refused**.
- **Normalized:** invisible characters are removed anywhere in the value. This covers Unicode category Cf (for example U+200B, U+00AD, U+FEFF, U+200D, bidi marks) and the other default-ignorable characters. Then all leading and trailing spaces are stripped, ASCII and Unicode (for example U+00A0, U+2009, U+202F, U+3000, U+2007). This happens before and after each prefix strip, until nothing changes.
- **Refused (`Left`):** a non-ASCII space left inside the value, for example `10.0000/adv.\u00A0noise`.
- **Unchanged:** an interior ASCII space (U+0020). The frozen example `conf/x/A b%c` still gives the same ID.

The rule lives in a new shared object, `scholarchain.core.IdentifierText`. It applies to DOI, OpenAlex work and arXiv IDs (`WorkId.normalize`), ORCID (`Orcid.normalize`), OpenAlex author IDs (`ResearcherId.normalizeExternal`) and `Identifiers.arxiv`/`openAlex*`. `Identifiers.doi` and `ErNormalization.doi` inherit it.

dblp record keys and dblp person keys are deliberately left out: they stay trim-only. My first version cleaned them too, and that broke the Phase 4 contract R-UNI-2 ("dblp keys that differ by an invisible character are different works"). dblp keys are exact source keys and are also used as source record IDs in provenance and mention IDs.

`Identifiers.Version` stays `hadoop-identifiers-v1`, and no stable ID formula changed. Every input without these characters normalizes exactly as before. Bumping the version would also break `ErNormalizationSpec`, which pins the version string.

### R2: match decision IDs bind the decision stage
Schema: `match-decision-v2` is now current. The accepted set is {v1, v2}. The JSON shape is unchanged.
- **Policy stage** (modelVersion and promptVersion both absent): `MatchDecisionId.of(s, t, p, run)` = `match-decision:v1:` + sha256 of `"match-decision"`, `"v1"`, s, t, p, run. This is the v1 formula unchanged, so every existing policy decision keeps its ID.
- **Adjudicated stage** (both set): the new `MatchDecisionId.adjudicated(s, t, p, run, modelVersion, promptVersion)` hashes the same parts plus `"llm-adjudication"`, modelVersion, promptVersion. Parts are joined by U+001F.
- `MatchDecisionId.ofDecision(d)` picks the formula from the record.

New validator rules:
- modelVersion and promptVersion must be set together.
- decisionId must equal `ofDecision(d)`.
- A v1 record with modelVersion or promptVersion set is rejected (UnsupportedSchemaVersion), because under v1 an adjudication carried its base decision's ID. v1 policy-stage records are still accepted.

I did not put the outcome, confidence or features in the ID. They are the decision's content, not its identity. That way two contradictory decisions for one pair, stage and run collide on one ID, which is detectable, instead of sitting under two keys.

The work order offered binding the outcome as one option. If the reviewer wants outcome in the ID, it is a single-part change.

Sample adjudicated v2 record (frozen in `WireContractSpec`):
```
{"schemaVersion":"match-decision-v2","decisionId":"match-decision:v1:9d0a0a1d9c553597475c686431b2e62dc554970f738698bf5dd7d9e378f83bf0","sourceId":"mention:v1:b139...3f40","targetId":"researcher:v1:orcid:0000-0000-0000-001X",...,"modelVersion":"synthetic-model-1","promptVersion":"er-adjudication-prompt-1",...}
```
The base decision for the same pair and run is `match-decision:v1:adb44b07...318f`. I checked both hashes against `printf ... | sha256sum`.

### Unchanged contracts
- **Pair canonicalization:** researcher A must sort strictly before researcher B by plain String comparison, and self pairs are rejected.
- **Configuration precedence:** not touched.

### Open contract questions
1. Should match-decision v1 be accepted at all? It is kept for policy-stage decisions because their IDs are identical under v2.
2. Should NFKC lookalikes (fullwidth digits or solidus inside a DOI) be folded? They are not today.
3. Should dblp keys ever get hygiene? R-UNI-2 says no.

```text
STATUS: BLOCKED-ON
OWNER: domain-engineer
WORK ORDER: Phase 11 repair loop, round 1: D4 (identifier normalization noise, R-DOI-5) and R2 (MatchDecision ID contract half)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\IdentifierHygieneSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\MatchDecisionStageSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\StableIds.scala (new IdentifierText; WorkId/Doi/Orcid/ResearcherId normalization; MatchDecisionId.adjudicated and ofDecision)
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\Matching.scala (validator: stage-bound ID, model/prompt pairing, v1 only for policy stage)
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\SchemaVersions.scala (MatchDecision current v2, accepted {v1, v2})
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\normalization\Identifiers.scala (arXiv/OpenAlex use IdentifierText; docs)
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\Fixtures.scala (adjudicatedDecision fixture)
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala (v1 example kept frozen; new v2 policy and v2 adjudicated frozen examples)
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\RecordContractSpec.scala (version-set test covers MatchDecision v2)
COMMANDS RUN:
  sbt -batch fmt core3/test core2_12/test -> exit 0
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.doi.* scholarchain.tests.hadoop.AdversarialUnicodeSpec" -> exit 0, 25 passed
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.doi.*" (earlier run) -> exit 0, 10 passed, 0 failed (both R-DOI-5 tests pass)
  sbt -batch check -> exit 1 (entityResolution / Test / test)
  sbt -batch contractTests/test -> exit 1, 488 passed, 18 failed
  sbt -batch sparkFixtureTests/test -> exit 0, 0 passed, 59 canceled, 0 failed
TEST RESULTS (last sbt check, after the final source change):
  core3 774/0 failed; core2_12 774/0 failed; entityResolution 147 passed / 24 failed (all new, all decisionId IdMismatch on adjudicated decisions: AdjudicatorSpec, ResolveAdjudicationSpec, EvaluateGoldSetSpec); the other module suites 127/0, 256/0 (1 canceled), 423/0, 108/0 (27 canceled), 35/0 (102 canceled). sbt check stopped before contractTests and markTestRun.
  contractTests (run separately): 488 passed, 18 failed.
    Known failures still failing (13): R-CN-ER-4 x3, R-ERU-2, R-XML-T3, R-ADV11-DUPHIT, R-ADV20-CONF, R-ADV21-API-RANGE x2, R-ADV21-ER x3, R-ADV21-ER-PROV.
    New failures (5, all decisionId IdMismatch at LlmMalformedOutputSpec.scala:88, same cause as the ER failures): R-ADV13-ER-JSON x2, R-ADV13-ER-CALL x3.
    R-DOI-5 x2: now PASS. R-UNI-2 (dblp keys) passes after the dblp exclusion.
VALIDATION RESULTS: Both core builds (Scala 3.3.6 and 2.12.18) compile and pass. Shared sources use no enum, given/using, opaque types, extension methods, top-level definitions or derives. The scalafmt check ran in sbt check.
ASSUMPTIONS: In one run, a (source, target) pair under one policy version gets at most one policy decision and at most one adjudication per (model version, prompt version). DOI noise from Cf and default-ignorable characters is copy-paste noise, not part of a registered DOI.
RISKS: Rejecting v1 adjudicated records makes any stored v1 adjudicated output unreadable; it must be regenerated by an ER rerun. A non-ASCII space inside an OpenAlex author ID or DOI that used to give a distinct ID now gives Left.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: entity-resolution-engineer (required); storage-engineer (advisory only)
BLOCKED-ON EVIDENCE:
  entity-resolution-engineer must:
   1. Adjudicator.scala:341-344: replace MatchDecisionId.of(base.sourceId, base.targetId, policy.policyVersion, stamp.runId) with MatchDecisionId.adjudicated(base.sourceId, base.targetId, policy.policyVersion, stamp.runId, modelVersion, config.promptVersion).
   2. Adjudicator.scala:345 (base.copy): set schemaVersion = SchemaVersions.MatchDecision.current. A base read back as match-decision-v1 would otherwise make the adjudicated record v1, which is rejected.
   3. Any code that matches an adjudicated decision to its base, or detects "already adjudicated", by decisionId (the AdjudicatorSpec test "a decision already adjudicated is not sent again", ResolveAdjudication, EvaluateGoldSet tracing) must match on MatchDecisionId.of(sourceId, targetId, policyVersion, runId), the base ID, or on (sourceId, targetId). The two IDs now differ.
   4. EvaluateGoldSetSpec.scala:288: the .copy(modelVersion = Some("fake:m"), promptVersion = Some("p")) fixture must also set decisionId = MatchDecisionId.ofDecision(updated).
   5. Recommended: ErNormalization.doi (line 230) applies its ER-only prefixes after raw.trim only. Clean the raw value with IdentifierText.clean first, so noise before "DOI: " is handled. Apply IdentifierText to the S2 paper and author ID normalizers too.
   Evidence: 24 entityResolution and 5 contractTests failures, each "$.decisionId: IdMismatch stored ID '<old formula>' != recomputed '<adjudicated formula>'".
  storage-engineer (advisory, no test fails): EntityLinkCacheTable.scala:84-95 now gets distinct keys for a base decision and its adjudication. If the cache must serve the authoritative decision for a pair, it needs a supersedes rule: prefer the adjudicated record (modelVersion defined) for the same (sourceId, targetId, runId).
NEXT GATE: entity-resolution-engineer applies items 1-4, then a full sbt check rerun (expected: only the 13 known contractTests failures remain), then code-reviewer.
```

---

## Part 2: entity-resolution-engineer (verbatim)

All findings assigned to me (R2, D1, D2, D3, D-D3, D-D4, D-D5, R8) are fixed in `modules/entity-resolution/**`, each with feature tests. The gate is not fully met, for two reasons. First, the gold-set evaluation cannot be run for the new policy er-v2. Second, `sbt check` exits 1, but only because of the 5 known contract failures owned by others.

The D1/D2 fix is the same given-name guard the human declined to adopt in Phase 5 (recommendation R1). `docs/agent-runs/phase-05/human-gate.md` says: "adopting them needs a new policy version and a fresh gold sample." I met the first condition by bumping the policy to er-v2. The second condition, new labels, belongs to the human.

**Policy and versions**
- Policy `er-v2`, rules `er-rules-v2`, features `er-features-v1` (unchanged), exact-ID `er-exact-id-rules-v1` (unchanged), normalization `er-normalization-v2`.
- Provenance string: `er-v2+er-rules-v2+er-features-v1+er-exact-id-rules-v1+er-normalization-v2`.
- Thresholds, weights and confidences are unchanged: accept 0.93, reject 0.35, LLM band [0.65, 0.93], cap 500.
- Adjudication is still `er-adjudication-v1` with prompt `er-adjudication-prompt-v1`. Band selection is now `er-adjudication-selection-v2`. The fake model is `fake:er-adjudicator-fake-v1`.

**Changes**
- **R2, adjudicator IDs:**
  - `Adjudicator.scala` now uses `MatchDecisionId.adjudicated(...)` and sets `schemaVersion = SchemaVersions.MatchDecision.current` (v2) on the adjudicated copy.
  - "Already adjudicated" detection and the gold-set trace already matched by pair or candidate key, not by decision ID.
  - Test fixtures fixed: `ResolveAdjudicationSpec` now keys by `(sourceId, targetId)`, and the `EvaluateGoldSetSpec` fixture uses `MatchDecisionId.ofDecision`.
  - Recommended part done: the DOI and Semantic Scholar paper and author normalizers now run `IdentifierText.clean` before stripping prefixes.
- **D1, deterministic rule:**
  - With context, the rule now also requires no given-name conflict. A conflict means both first given names are full names (not initials) and neither is a prefix of the other, as in "wei" vs "wen".
  - Without context, the rule now also requires the J06 `firstTokenEqual` flag to be 1.
- **D2, score accepts:** a score accept with a given-name conflict becomes UNRESOLVED, with reason `GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT` and rule `given-name.conflict.blocks-accept`.
  - Every probabilistic decision with a conflict records `GIVEN_NAMES_DIFFER`.
  - Without context the check fails closed: `firstTokenEqual` = 0 counts as a conflict. That 0 can also mean an initial against a full name, as in "W. Wang" vs "Wei Wang".
  - Conflict pairs are never marked for the LLM band, and band selection v2 excludes them (`GIVEN_NAME_BLOCKED`), so a model answer cannot overrule the guard.
  - Source-ID-blocked accepts are also no longer band-marked.
  - The threshold sweep reapplies the new guard.
- **D3, names:** names now have invisible characters removed and NFKC applied before capital initials are expanded. "ＪＲ Smith", "𝐉𝐑 Smith" and "ＪＲ Ｓｍｉｔｈ" now parse like "JR Smith" (key "j r smith", initials "jr").
- **D-D3, D-D4, D-D5, config fail-closed:** blank, whitespace, missing or `__UNSET__` values now fail naming the key. This covers:
  - `er-policy.*-version`;
  - all eight `er-adjudication` version and prompt keys;
  - `evaluation.evaluation-version`.
- **Review queue (extra fix):** the R-ADV21-ER (evaluation) test also sweeps the review-queue config, so I fixed it too.
  - `review-queue.sampler-version` now fails closed on blank, whitespace or `__UNSET__`.
  - Quota errors now name the quoted path, for example `review-queue.quotas."exact-id/accepted"`.
- **R8, evaluation docs:** I corrected the claim in `er-v1-evaluation.md` and in the generator `EvaluationReport.scala`. Precision is pairwise. Spark's connected components can merge pairs that were never decided or were decided UNRESOLVED. Cluster-level over-merge is not measured, and pairwise precision is an upper bound on cluster-level precision.

**Before vs after on the gold set.** This is not the real evaluation and it is biased. `EvaluateGoldSet` refuses er-v1 pairs under er-v2, and the real-run inputs (384,514 J06 candidates) are not on disk. Instead, a throwaway read-only script in the scratchpad applied the new given-name rule to the recorded system decisions of the 220 human labels. No label was changed. The guard is the R1 idea that came from these same labels, so these numbers overstate the gain.

| | TP | FP | FN | TN | Precision | Recall | F1 | Unresolved rate |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| er-v1 (headline, UNRESOLVED counted as not merged) | 87 | 11 | 18 | 96 | 88.8% | 82.9% | 85.7% | 32.5% |
| er-v2 what-if | 87 | 1 | 18 | 106 | 98.9% | 82.9% | 90.2% | 37.3% |

- Confusion rows after the change: same [ACCEPTED 87, REJECTED 0, CONFLICT 0, UNRESOLVED 18]; different [1, 25, 20, 61]; unsure [2, 0, 0, 6].
- The 10 changed pairs are all gold "different" probabilistic accepts that become UNRESOLVED: pair-024, 100, 105, 111, 116, 132, 140, 155, 175, 182. For example, pair-024 is Shuya Wang / Sheng Wang at score 0.956.
- No gold "same" pair has a given-name conflict.

**Test results (observed)**
- `entityResolution/test`: 185 passed, 0 failed. Before my changes: 147 passed, 24 failed.
- `contractTests/testOnly scholarchain.tests.adversarial.*`: 184 passed, 5 failed. The R-ADV13-ER-JSON and R-ADV13-ER-CALL tests and all three R-ADV21-ER tests now pass.
- The 5 remaining failures are exactly the known ones owned by others: R-XML-T3 (hadoop), R-ADV11-DUPHIT (storage), R-ADV20-CONF and R-ADV21-API-RANGE x2 (services).
- `sbt check`, first run: exit 1. A timing test in services, `ResilienceSpec` "an isolated attempt past attempt-timeout-millis is TimedOut", failed under load. Run alone it passed 12/12, and services does not depend on entity resolution.
- `sbt check`, second run: exit 1. Every module suite passed (ER 185/0). `contractTests` had 501 passed and 5 failed, the same 5 known failures. Because check failed, `markTestRun` did not update `.claude/.last-test-run`.

```text
STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 11 repair loop round 1 (R2 adjudicator half, D1, D2, D3, D-D3, D-D4, D-D5, R8)
FILES CREATED: none in the repository. Scratchpad only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\3aacb820-973f-4444-9ba0-8602f8243f3c\scratchpad\whatif\WhatIf.java (read-only what-if script)
FILES MODIFIED:
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\adjudication\Adjudicator.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\adjudication\AdjudicationConfig.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\policy\DecisionEngine.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\policy\ErPolicy.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\normalization\ErNormalization.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\evaluation\Evaluation.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\evaluation\EvaluationReport.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\evaluation\Sweep.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\review\ReviewQueue.scala
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\resources\scholarchain\er\er-policy-v1.conf (er-v2, er-rules-v2)
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\resources\scholarchain\er\adjudication-v1.conf (policy er-v2, selection v2)
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\docs\er-v1-policy.md (new section "er-v2"; adjudicated decision ID)
 C:\Users\majee\scholarchain-cloud\modules\entity-resolution\docs\er-v1-evaluation.md (R8 correction)
 Tests: AdjudicatorSpec, DecisionEngineSpec, ErPolicySpec, ErNormalizationSpec, EvaluationMetricsSpec, EvaluateGoldSetSpec, ReviewQueueSpec, ResolveAdjudicationSpec, ResolveCandidatesSpec, all under C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\test\scala\scholarchain\er\
COMMANDS RUN: sbt -batch entityResolution/test (before: 147 passed, 24 failed); sbt -batch entityResolution/scalafmtAll entityResolution/test (185 passed, 0 failed); sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*" (184 passed, 5 failed); sbt -batch check (run 1: exit 1, services ResilienceSpec timing flake plus the known contract failures); sbt -batch "services/testOnly scholarchain.services.api.ResilienceSpec" (12 passed, 0 failed); sbt -batch check (run 2: exit 1, only contractTests 501 passed, 5 failed); javac/java WhatIf (read-only gold what-if)
TEST RESULTS: ER module 185 passed, 0 failed. Adversarial 184 passed, 5 failed (R-XML-T3, R-ADV11-DUPHIT, R-ADV20-CONF, R-ADV21-API-RANGE x2, none owned by entity-resolution). sbt check run 2: every module suite passed; contractTests 501 passed, 5 failed (same 5); exit 1; marker not updated.
VALIDATION RESULTS: Gold-set evaluation for er-v2 not run (EvaluateGoldSet refuses er-v1 pairs; real-run inputs not on disk; er-v1 labels are biased for this guard). Read-only what-if on the 220 er-v1 gold pairs: precision 88.8% to 98.9%, recall 82.9% unchanged, F1 85.7% to 90.2%, unresolved rate 32.5% to 37.3%; 10 false positives removed, no gold "same" pair affected. Biased (R1 came from these labels).
ASSUMPTIONS: A rules change plus the Phase 5 human-gate condition requires a policy bump (er-v2), not only a rules-version bump. The conf file names (er-policy-v1.conf, adjudication-v1.conf) were kept so references in tests/** stay valid. Without context, J06 firstTokenEqual = 0 is treated as a conflict (fail closed). The review-queue fix is in scope because the R-ADV21-ER (evaluation) test also sweeps the review-queue config.
RISKS: er-v2 has no unbiased evaluation. Fail-closed no-context guard can lower recall for initial vs full-name pairs. Prefix rule treats "jon"/"jonathan" as compatible, while transliterations ("jorg"/"joerg") and nicknames count as conflicts and stay UNRESOLVED. Exact-ID and source-ID paths still check only the first initial. Cluster-level over-merge from Spark's transitive closure (R1) is unmeasured; spark-engineer owns that. er-v1-evaluation.md was edited by hand, so its text no longer exactly matches the generator output for its evaluation ID (the correction is labelled in the file).
MANUAL ACTION REQUIRED: Human: decide whether to accept er-v2, which adopts the given-name guard recorded as not adopted in the Phase 5 gate. Provide a fresh er-v2 run and a fresh human-labeled gold sample (L08); I can then generate the review queue. code-reviewer: review the match policy.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: docs/agent-runs/phase-05/human-gate.md line 35: "Recommendations R1 (given name guard) and R2 (reject threshold change) are recorded but not adopted. They came from the gold labels, so adopting them needs a new policy version and a fresh gold sample." EvaluateGoldSet refuses gold pairs decided under another policy version. No real-run decisions, J06 candidates, or works are on disk to rerun the evaluation.
NEXT GATE: test-engineer reruns the adversarial suites; code-reviewer rereads the full diff and the er-v2 match policy; human match-policy review and fresh gold sample for the er-v2 evaluation.
```

---

## Part 3: spark-engineer (verbatim)

I fixed both findings in modules/spark/**, and both pass in the module tests. The round is not fully green. In WSL, `sparkFixtureTests/test` still has 7 failures in `CollaborationFixtureSpec`, a test-engineer fixture that asserts the exact merge R1 forbids. Windows `sbt check` did not pass: it stops at contractTests with the 5 known failures plus 1 extra.

**R1 (same-source work slots in one cluster)**
- `IdentityResolution` now marks a candidate cluster as contradicted when two of its mentions have the same `source` and `workId`. The cluster is handled like the existing contradictions: no merge, every mention becomes a singleton, and each gets the reason code `CLUSTER_SAME_SOURCE_WORK_MENTIONS`. A dblp slot and an OpenAlex mention of the same paper still merge, because they are two different sources.
- New stat `clustersWithSameSourceWorkMentions`. The Reports limitation text and the ResearcherIdentityExport docs are updated.
- The rule version is now `spark-identity-cluster-v2` (in `SparkJobSettings.IdentityClusterVersion`). Merge semantics changed, so the identity policy string changed. Because that string feeds `ResearcherId.identity`, every IDENTITY-kind researcher ID changes. ORCID-kind IDs do not.
- The new known-graph test is the finding's failing input. It expects 3 singletons, the real p1-p2 edge kept with joint count 1, and no self pair. I checked that it fails without the fix: with the fix removed in the WSL mirror, this test and the matching IdentityResolutionSpec test both failed (20 passed, 2 failed).
- I changed the `KnownGraph` fixture. It had ACCEPTED a3~a3x, two slots of w3, which is the R1 pattern. a3x is now its own researcher AX, and I recomputed edges, preserved mentions and stats by hand.
- The self-pair drop and duplicate collapse are still tested. The test maps a3x to A directly in the mention identity, a defensive path identity resolution can no longer produce.

**D-B1 (empty inputs)**
- `CollaborationPipeline.checkUpstreamRunIds` is a new pure function.
- An export with no valid record in any table now fails closed with: "Hadoop export <path> holds no valid record in any table (...): an empty Hadoop export fails closed".
- A zero-row ER decision table is valid input; every mention becomes a singleton.
- Non-empty tables must still carry exactly the manifest or ER summary run ID.
- New module tests: `UpstreamRunIdsSpec` (pure, runs on Windows), and two PipelineSpec end-to-end tests. The zero-decision run gives 5 researchers and zero dangling edges. The empty export throws the named error and writes no output.

**Match-decision v1 and v2**
- Spark decodes decisions through core `Wire.decode[MatchDecision]` and ranks them by (sourceId, targetId) with adjudicated first, so it does not depend on whether adjudicated IDs differ from base IDs.
- My PipelineSpec fixture was not v2-safe: it gave the adjudicated decision the policy-stage ID, which core now rejects. It now uses `MatchDecisionId.adjudicated` and also writes one `match-decision-v1` policy decision. The summary shows decisions 2 rows / 0 rejects and adjudicated-decisions 1 row / 0 rejects.

STATUS: BLOCKED-ON
OWNER: spark-engineer
WORK ORDER: Phase 11 repair loop, round 1 (R1, D-B1); keep consuming ER decisions under match-decision v1 and v2.
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\UpstreamRunIdsSpec.scala
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\identity\IdentityResolution.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationPipeline.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\Reports.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\ResearcherIdentityExport.scala (docs only)
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\SparkJobSettings.scala (version to v2)
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\IdentityResolutionSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\IdentityRulesSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\KnownGraph.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\KnownGraphSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\PipelineSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\SparkJobSettingsSpec.scala
COMMANDS RUN:
- Windows: `sbt -batch "sparkAnalytics/scalafmt; sparkAnalytics/Test/scalafmt; sparkAnalytics/Test/compile"` succeeded; `sbt -batch sparkAnalytics/scalafmtCheckAll` succeeded.
- `bash scripts/wsl-sync.sh`, rc=0 each time, re-synced after every edit.
- WSL: `sbt -batch "sparkAnalytics/test"`, then a `testOnly` rerun of PipelineSpec and UpstreamRunIdsSpec, a negative check with the fix removed in the mirror only (the next sync restored it), a final full `sparkAnalytics/test`, and `sbt -batch "sparkFixtureTests/test"`.
- Windows: `sbt -batch check`, run 3 times.
TEST RESULTS:
- WSL `sparkAnalytics/test` (final): 148 run, 148 succeeded, 0 failed, 0 canceled.
- The first full run had 146 passed and 2 failed: my two new PipelineSpec tests used nonces that are not hex. Fixed; the rerun of PipelineSpec plus UpstreamRunIdsSpec gave 34 run, 34 passed.
- Negative check with the R1 fix removed: IdentityResolutionSpec plus KnownGraphSpec gave 20 passed, 2 failed (the two new R1 tests).
- WSL `sparkFixtureTests/test`: 59 run, 52 succeeded, 7 failed, all in `scholarchain.sparkfixtures.CollaborationFixtureSpec`. All four R-EMPTY-E2E tests in EmptyPairInputPipelineSpec pass, including "zero ER decisions (an empty decision table) is a valid input".
- Windows `sbt check` run 1: storage failed 1 of 423 (`NeptuneCollaborationReadsSpec` "a slow graph read is a Timeout ..."). WSL Spark tests were running at the same time.
- Run 2: storage failed 1 of 423 (`GraphExplorationSpec` "node: a slow store is a Timeout ..."). Both are timing assertions; check stopped at storage both times.
- Run 3: every module suite passed (774, 185, 127, 774, 256 with 1 canceled, 423, 108 with 27 canceled, 40 with 108 canceled, and 0 run with 59 canceled). contractTests: 500 succeeded, 6 failed. The 6 are the 5 known (R-XML-T3, R-ADV11-DUPHIT, R-ADV20-CONF, R-ADV21-API-RANGE x2) plus R-ADV15-SATURATION in NeptuneTimeoutSpec ("reads never recovered after the hung read ended"). That is a timing test in storage-owned code, not Spark.
- `sbt check` did not pass, so `markTestRun` did not update the marker.
VALIDATION RESULTS:
- Invariants:
  - No driver collect of the graph was added; the same-work check is one `groupBy(label, source, workId)` aggregation.
  - The same-work test gives 0 self pairs and keeps the real coauthor edge.
  - The empty export fails before any output is written.
  - A zero-decision run gives 5 researchers and 0 post-write dangling edges.
- Rebuilt KnownGraph 2001-2004:
  - 7 researchers; edges A-B 3, A-C, B-C, A-AX, AX-B, C2-E.
  - A and B: P=3, C=3, T=5, M=2, W=5.
  - W=T holds for every researcher, and there are 0 stats violations.
ASSUMPTIONS:
- "Same work" means equal `(source, workId)` on two mention rows.
- A completely empty Hadoop export means no valid decoded record in any export table.
- An absent decisions directory, as opposed to a zero-row one, still fails as before.
- The version bump to `spark-identity-cluster-v2` is in scope because merge semantics changed.
RISKS:
- All IDENTITY-kind researcher IDs change with the v2 policy string. Literal "er-v1+spark-identity-cluster-v1" strings in rag, services, storage and tests/contracts fixtures are fixture data only, and none failed.
- `modules/rag/.../ResearcherResolverAgent.scala:133` lists the reason codes without the new one (rag-engineer, docs only).
- Self pairs can no longer come from identity resolution, so `dropped-self-pairs` will normally be empty. The drop is kept as a defensive path and is tested.
- The storage timing tests appear to be flaky (a different one failed in each of the 3 runs), and that can block `sbt check`.
MANUAL ACTION REQUIRED: none.
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE:
- `tests/spark-fixtures/src/test/scala/scholarchain/sparkfixtures/CollaborationFixtureSpec.scala:23,32,38-40,81,94,168,244-252`.
- Its fixture has dblp w3 with m:a3 and m:a4 as two slots of one author list, with ACCEPTED a3-a4. It asserts A = {a1..a5} merged and a dropped (a3,a4) self pair. That is exactly the R1 defect.
- Under the fixed rule, cluster A gets `CLUSTER_SAME_SOURCE_WORK_MENTIONS` and 5 singletons. Observed: "had length 15 instead of expected length 11" (:164), "Array() had length 0 instead of expected length 2" (:247), and key-not-found failures for the split A researchers in the job 1, 2, 3 and 9 tests.
- The fixture needs updating (for example, drop the a3-a4 decision). Spark behavior should not change.
- Separately for the orchestrator: storage timing flakes (NeptuneCollaborationReadsSpec, GraphExplorationSpec, NeptuneTimeoutSpec R-ADV15-SATURATION) go to storage-engineer.
NEXT GATE: test-engineer updates CollaborationFixtureSpec; then rerun `sparkFixtureTests/test` in WSL and `sbt check` on Windows; then code-reviewer reviews this diff.

---

## Part 4: hadoop-engineer (verbatim)

I fixed D5. The DBLP record scanner now closes a record at any well-formed XML end tag, so `</article >` and `</article\n>` end the record and give Complete, Complete. All the Hadoop and contract gates pass. `sbt check` exits 1, but only on the 4 known failures in `contractTests` that belong to storage and services.

**Change** (in `DblpRecordScanner.scala`, the closing-tag search near line 268). The scanner used to match only the exact bytes `</name>`. It now matches `</name`, then any XML whitespace (space, tab, CR, LF), then `>` (XML 1.0 `ETag ::= '</' Name S? '>'`).
- Any other byte after the full name resets the match, so `</articlex>`, `</article x>` and `</article/>` are not closes. Neither are `</ article>` and `</articl>`, which never match the prefix.
- `<` still occurs only once in the prefix, so a mismatch restarts cleanly. The rule that ends an unclosed record at the next record start tag (repair D1) is unchanged.
- Split ownership still depends only on the opening `<`, so record boundaries across input splits are unaffected.

**Feature tests** added to `DblpRecordScannerSpec.scala`:
1. "repair D5: an end tag with whitespace before '>' closes the record, for every split": `</article >`, `</article\n>`, `</article \t\r\n >` and `</article>`, each followed by a valid article. It checks Complete, Complete, the exact record bytes, and identical results for every two-way split point.
2. "repair D5: '</articlex>', '</article x>', and '</ article>' do not close an article": also covers `</articl>` and `</article/>`. Each gives Unclosed, then Complete at the correct offset of the next record.

With the fix stashed, test 1 fails: `Vector(Unclosed, Complete) did not equal Vector(Complete, Complete) end tag </article >` (18 passed, 1 failed). With the fix it passes.

**Gate results** (exact counts):
- Windows `sbt -batch "hadoop/test"`: 15 suites, 110 succeeded, 0 failed, 27 canceled (the runtime tests cancel on Windows by design), all passed.
- `bash scripts/wsl-sync.sh`: rc=0. Then in WSL, `sbt -batch "hadoop/test"`: 15 suites, 137 succeeded, 0 failed, 0 canceled, all passed. The Hadoop runtime tests ran against the updated core.
- `sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.xml.* scholarchain.tests.hadoop.*"`: 7 suites, 96 succeeded, 0 failed, 0 canceled, all passed, including R-XML-T3.
- Windows `sbt -batch check`: rc=1. Format check and compile succeeded, and every module test task passed. The only failures are the 4 known `contractTests` ones:
  - R-ADV20-CONF (services, `LogRedactionSpec`)
  - R-ADV21-API-RANGE x2 (services, `ConfigOmissionSpec`)
  - R-ADV11-DUPHIT (storage, `VectorFailureSpec`)
  
  That task ran 46 suites: 502 succeeded, 4 failed. None of the storage timing flakes appeared in this run. Because `contractTests` failed, `markTestRun` did not run.

```text
STATUS: COMPLETE
OWNER: hadoop-engineer
WORK ORDER: Phase 11 repair loop, round 1, finding D5 (DblpRecordScanner accepts only the exact `</name>` close; R-XML-T3)
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\hadoop\src\main\scala\scholarchain\hadoop\dblp\DblpRecordScanner.scala
  C:\Users\majee\scholarchain-cloud\modules\hadoop\src\test\scala\scholarchain\hadoop\dblp\DblpRecordScannerSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\hadoop\docs\J01-dblp-extract.md (J01 contract: added the "End tags (Phase 11 repair D5)" rule)
COMMANDS RUN:
  git stash (fix only) + sbt -batch "hadoop/testOnly scholarchain.hadoop.dblp.DblpRecordScannerSpec" + git stash pop -> new test FAILED without the fix (18 passed, 1 failed)
  sbt -batch "hadoop/test" (Windows) -> pass
  bash scripts/wsl-sync.sh -> DONE rc=0
  wsl: sbt -batch "hadoop/test" -> pass
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.xml.* scholarchain.tests.hadoop.*" -> pass
  sbt -batch check (Windows) -> rc=1, only the known failures owned by others
TEST RESULTS:
  hadoop/test Windows: Suites 15, succeeded 110, failed 0, canceled 27, ignored 0. All tests passed.
  hadoop/test WSL: Suites 15, succeeded 137, failed 0, canceled 0, ignored 0. All tests passed.
  contractTests xml.* + hadoop.*: Suites 7, succeeded 96, failed 0, canceled 0. All tests passed (R-XML-T3 passes).
  sbt check: fmt check and compile succeeded. Module test runs: 774/0 failed, 185/0, 127/0, 423/0, 774/0, 256/0 (1 canceled), 40/0 (108 canceled), 110/0 (27 canceled), 0/0 (59 canceled), all passed. contractTests: Suites 46, succeeded 502, failed 4 (R-ADV20-CONF, R-ADV21-API-RANGE x2, R-ADV11-DUPHIT). No storage timing flake occurred in this run.
VALIDATION RESULTS: Whitespace end tags give Complete, Complete with identical results at every two-way split point. Non-closes (`</articlex>`, `</article x>`, `</ article>`, `</articl>`, `</article/>`) give Unclosed, then Complete. All existing boundary, split, D1 unclosed, oversize, truncated and UTF-8 tests still pass.
ASSUMPTIONS: XML whitespace S is space, tab, CR and LF (XML 1.0). Whitespace is allowed only between the name and '>'. `</ name>` is not a valid end tag in XML and is not accepted.
RISKS: Low. The change is confined to the closing-tag search, and split ownership still depends only on the opening '<'.
MANUAL ACTION REQUIRED: none for hadoop. markTestRun did not run because contractTests failed on findings owned by others.
BLOCKED-ON OWNER: none (remaining sbt check failures are owned by storage-engineer: R-ADV11-DUPHIT; service-engineer: R-ADV20-CONF, R-ADV21-API-RANGE x2)
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: code-reviewer review of the D5 diff; full sbt check green after the storage and services repairs
```

---

## Part 5: storage-engineer (verbatim)

I'm done. All four storage findings are fixed, and the full `storage/test` suite passed 469/469 three times in a row. `sbt check` still fails overall: its last run had exactly the three known services failures. One earlier run also failed on a rag test flake that does not involve storage code. So `markTestRun` has not updated the marker yet.

STATUS: COMPLETE (my part of the gate; `sbt check` is blocked only by other owners' failures)
OWNER: storage-engineer
WORK ORDER: Phase 11 repair loop, round 1. D-C1, the timing flakes (NeptuneCollaborationReadsSpec, GraphExplorationSpec, R-ADV15-SATURATION), the EntityLinkCache supersedes advisory, and R3 (durable job registry). Only `modules/storage/**` was changed.

**What I found and fixed**

- **D-C1 (duplicate vector keys).** `BoundedVectorQuery` now refuses a result that names the same key twice, as `MalformedResult` listing the repeated keys. It fails closed and never deduplicates. R-ADV11-DUPHIT passes.
- **Timeout label flake: a production defect, now fixed.** The label depended on whether the read had started before the deadline fired. `ReadDeadline.run` and `runWithin` take an optional `firstStep` (default `""`, so existing callers still compile). A read that times out while still queued now names its first template. Callers now pass it:
  - `shortestPaths` passes `shortest-paths-d1`
  - `coauthorsOf` passes `coauthors-of`
  - `coauthorEdge` passes its template
  - `node` and `neighbors` pass `researcher-node` or `work-node`
  - `EvidenceLookup` passes `Query`
- **R-ADV15-SATURATION: a production race, now fixed.** A timed-out task was cancelled but left in the executor queue. It held the only slot until the worker drained it. Right after the hung read ended, every new read was rejected instantly, so the test's 20 quick retries all failed. Timed-out tasks are now removed from the queue at once.
  - Remaining risk in the test itself, for test-engineer: it assumes the "hung" body starts within 150 ms. On a heavily loaded machine it might not start, and the next reads would then succeed. My own module test had this race, so I fixed it with a start latch. I did not edit the contract test.
- **EntityLinkCache supersedes rule.** A base decision and its adjudication share one item key, `<policy>#<run>#<target>`. So before this fix, an adjudication loaded after its base decision was a Conflict and could never be stored. Now:
  - An adjudication replaces its pair's policy-stage decision with a PutItem conditioned on the stored content hash. The result is `Updated`, and the item records `supersedesDecisionId`.
  - A base decision arriving after its adjudication writes nothing and is `Unchanged`, so both load orders give identical items.
  - A second adjudication from another model, contradictory content, or a corrupt stored item is a `Conflict`, and the stored item is kept.
  - Known gap: once superseded, the base content is not kept, so a replayed base decision with different content is not detected.
  - Item schema stays `entity-link-cache-item-v1`, and IAM is unchanged.

FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\JobRegistryPorts.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\JobRegistrySettings.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\jobs\ItemStoreJobRegistry.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\jobs\InMemoryJobRegistry.scala (also holds the `DynamoDbJobRegistry` factory)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\jobs\RegistryDeadline.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\docs\job-registry.md (table and IAM spec)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\jobs\JobRegistrySpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\serving\ReadDeadlineSpec.scala

FILES MODIFIED (all under C:\Users\majee\scholarchain-cloud\modules\storage\):
- `src/main/scala/scholarchain/storage/vectors/BoundedVectorQuery.scala`
- `src/main/scala/scholarchain/storage/serving/ReadDeadline.scala`
- `src/main/scala/scholarchain/storage/serving/NeptuneCollaborationReads.scala`
- `src/main/scala/scholarchain/storage/serving/NeptuneGraphExploration.scala`
- `src/main/scala/scholarchain/storage/items/EvidenceLookup.scala`
- `src/main/scala/scholarchain/storage/items/EntityLinkCacheTable.scala`
- `src/main/scala/scholarchain/storage/items/ConditionalItemWriter.scala`: new hash-conditioned `replace`.
- `src/main/scala/scholarchain/storage/items/Tables.scala`: doc only.
- `src/main/scala/scholarchain/storage/dynamodb/DynamoDbItemStore.scala`: `ApiCallTimeoutException` is classified exactly as before, but its message now names the exception.
- `src/test/scala/scholarchain/storage/vectors/VectorQuerySpec.scala`
- `src/test/scala/scholarchain/storage/items/RecordTablesSpec.scala`

COMMANDS RUN:
- `sbt "storage/Test/compile"`
- `sbt "storage/scalafmt" "storage/Test/scalafmt"` (storage project only)
- targeted `storage/testOnly` of the new and touched specs
- `sbt "storage/test"`: 3 runs, then 3 more after fixing my own test
- `sbt "contractTests/testOnly scholarchain.tests.adversarial.*"`
- `sbt check`: 4 runs

TEST RESULTS (observed):
- **`storage/test`:** 469 passed, 0 failed on each of the last 3 consecutive runs. One earlier `sbt check` failed only my new ReadDeadlineSpec test, which had the same scheduling race. I fixed it with a start latch, then ran it 3 more times clean.
- **Adversarial contract suite:** 186 passed, 3 failed: R-ADV20-CONF and R-ADV21-API-RANGE x2, the known services failures. R-ADV11-DUPHIT and all R-ADV15 tests, including SATURATION, passed.
- **`sbt check`, last run:**
  - Format and compile passed.
  - Every module test passed, including storage 469/469 and rag 256 passed with 1 canceled.
  - `contractTests` had 503 passed and 3 failed (the same known services failures), so check FAILED.
- **`sbt check`, the run before:** rag `SemanticContextAgentSpec` "each intent's vector steps pick their indexes..." failed with "87 did not equal 86".
  - The cause is a rag test fixture: `SemanticFixtures.index` is a shared `lazy val` whose `var queries` counter is not synchronized, and suites run in parallel.
  - It does not involve storage code. That fixture does not call `BoundedVectorQuery`.

VALIDATION RESULTS: All storage behaviour changes have feature tests:
- duplicate keys
- first-step label while queued
- queue-slot release
- the supersedes rule: replace, both load orders, second adjudication, corrupt item, stale hash
- the job registry contract, run against both the fake's store and the module's general in-memory ItemStore
- concurrency: 16 claimers give exactly 1 Created and 15 Replayed (×5 rounds); 12 takeovers of an expired key give 1 winner; 16 concurrent transitions give 1 applied and 15 Conflict
- timeouts, throttling, the retry bound, settings that fail closed, the item layout, and a tampered item

**R3 interface for service-engineer** (`scholarchain.storage.ports`)
- `IdempotencyRegistry`:
  - `claim(key, fingerprint, jobId, now)` returns `Either[RegistryError, IdempotencyClaim]`. `Created(entry)` means run the workflow. `Replayed(entry)` means the same fingerprint, so replay `entry.jobId`. A different fingerprint is `Left(Conflict)`, which maps to 409 IDEMPOTENCY_KEY_REUSED. A repeat of your own lost-response claim (same jobId and fingerprint) is still `Created`.
  - `lookup(key, now)` returns `Option[IdempotencyEntry]`.
  - `release(entry, now)` returns a `Boolean`. It replaces `remove`: it marks the binding `RELEASED` and deletes nothing.
- `JobRecordRegistry`:
  - `createJob(jobId, status, payload, now)` returns `JobCreate.Created` or `AlreadyExists`, or `Left(Conflict)`.
  - `getJob(jobId, now)` returns `Option[StoredJob]`.
  - `transition(jobId, expectedVersion, to, payload, now)` returns `StoredJob`. A stale version, a backwards move, or leaving a terminal state is `Conflict`. An identical repeat returns the stored record.
  - `payload` is your serialized `JobRecord` view (opaque to storage). `StoredJob.version` starts at 1.
- `JobRegistry` combines both traits. `JobStatus` is QUEUED, RUNNING, SUCCEEDED, or FAILED.
- `RegistryError` is one of: `Conflict`, `Timeout(op, millis)`, `Throttled`, `StoreFailure`, `InvalidRequest`, `NotFound`. A Timeout means the outcome is unknown, and repeating the same call is safe.
- Constructors:
  - Production: `DynamoDbJobRegistry(settings.resolve(prefix), region)`.
  - Tests and local runs: `InMemoryJobRegistry(settings, store?, sleeper?)`. It runs the same `ItemStoreJobRegistry` code, and `Store.failures` and `delayMillis` inject faults.
  - Settings: `JobRegistrySettings.fromConfig(config, otherTableNames)`.
  - Close the registry on shutdown.
- Config `scholarchain.storage-loader.job-registry`, all keys required, no defaults: `table`, `idempotency-retention-seconds` (must be ≤ `job-retention-seconds`), `job-retention-seconds`, `timeout-ms`, `api-call-timeout-ms` (must be < `timeout-ms`), `max-concurrent-calls`, `max-queued-calls`, `max-id-bytes` (≤ 1024), `max-payload-bytes` (≤ 393216), `retry.{max-attempts, base-delay-ms, max-delay-ms}`.

**R3 table and IAM spec for infra-engineer** (full spec in `modules/storage/docs/job-registry.md`)
- **Table:** one table, name = prefix + `table`. pk `pk` (S, HASH), sk `sk` (S, RANGE). On-demand capacity, no GSI, LSI, or streams. TTL enabled on `expiresAt` (Number, epoch seconds). Default encryption.
- **Items:**
  - Idempotency: pk `idempotency#<sha256 hex of the key>`, sk `idempotency`. The raw client key is never stored.
  - Job: pk `job#<jobId>`, sk `job`.
- **Writes:**
  - Every create uses `attribute_not_exists(pk)`.
  - A takeover is conditioned on the observed `jobId`, `bindingState`, and `expiresAt`.
  - A transition uses `version = :expected AND status = :observed`.
- **IAM for the query-service task role, on the table ARN only:** `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem`.
- **Recommended explicit Deny on the same ARN:** DeleteItem, BatchWriteItem, Scan, Query, and the PartiQL Insert, Update, Delete, and Select actions.
- No permission is needed for TTL deletion.

ASSUMPTIONS:
- Within one run there is at most one adjudication per pair (one configured model and prompt).
- Job IDs are unique per claim attempt.
- TTL is acceptable here because both record kinds are disposable runtime state; the durable query record lives in QuerySession, EvidenceBundle, and QueryAudit.

RISKS:
- **Unverified service limits.** The aws-docs MCP server failed to connect this session. So the DynamoDB 400 KB item limit, the 2048-byte partition-key limit, and the lazy TTL deletion were not re-checked against current docs. They are recorded as unverified in `job-registry.md` and must be checked before the plan.
- **Throttle detection reads error text.** The registry detects throttling by error codes in the adapter's message.
- **R-ADV15-SATURATION timing assumption.** The contract test's assumption described above remains.
- **Rag flake.** The shared-counter race in rag test fixtures remains.

MANUAL ACTION REQUIRED: Before the infra plan, re-verify the three cited DynamoDB limits once aws-docs connects.

BLOCKED-ON OWNER:
- service-engineer: R-ADV20-CONF and R-ADV21-API-RANGE x2, plus wiring the registry into the services.
- rag-engineer: the `SemanticContextAgentSpec` shared-counter flake.
- infra-engineer: the table and IAM.
- test-engineer: the R-ADV15-SATURATION start-timing assumption, for information.

BLOCKED-ON EVIDENCE: Last `sbt check`: contractTests 503 passed, 3 failed (LogRedactionSpec, ConfigOmissionSpec). The run before: rag `SemanticContextAgentSpec.scala:113`, "87 did not equal 86 a plan with no vector step queries nothing".

NEXT GATE: test-engineer reruns the adversarial suite, then code-reviewer reviews the storage diff (schema and failure handling), then service-engineer wires in the registry, then infra-engineer plans the table.

---

## Part 6: service-engineer (verbatim)

## Phase 11 repair round 1 (service-engineer): D-D1, D-D2, R3 and the ResilienceSpec flake

All four items are fixed inside `modules/services/**`, and `sbt "services/test"` passed twice (147/147). The gate is not fully green: the adversarial contract suite and `sbt check` each fail 3 tests. All three test behaviour that R3 retires on purpose, so they need test-engineer updates. I did not edit `tests/**`.

**D-D1 (retention overflow).** The code that overflowed (`plusSeconds` in the in-process stores) is gone. The API keys `jobs.retention-seconds`, `idempotency.retention-seconds`, `jobs.max-retained` and `idempotency.max-records` no longer exist. Retention now comes only from storage's `scholarchain.storage-loader.job-registry` section. `ApiSettings` loads that section from the same file and refuses either retention above `MaxRetentionSeconds = 2592000` (30 days) at startup. The refusal names the key, e.g. `scholarchain.storage-loader.job-registry.job-retention-seconds: must be <= 2592000 (30 days) for the query API`. Long.MaxValue is refused that way too.

**D-D2 (value echo).** No settings refusal in services echoes the configured value any more. That covers `auth.key-env-var` and also `auth.header`, `query.default-mode`, `graph.edge-types`, `graph.default-window`, boolean and integer keys, resilience integers, and ingestion's table names, prices and currency. R-ADV20-CONF now passes.

**R3 (durable registry).** The in-process `InMemoryJobStore` and `InMemoryIdempotencyStore` are deleted and replaced by storage's `JobRegistry` port, wrapped in a new class `RegistryJobs`.
- Job records are stored as `api-job-record-v1` JSON and change only by compare-and-set transitions (version-checked, at most 4 read-and-retry rounds).
- Every registry call goes through the guard as a new inline dependency, `job-registry`, which adds a circuit breaker.
- `ApiPorts` gained `registry: Option[JobRegistry] = None`. A deployment passes `ApiApplication.durableRegistry(settings, tablePrefix, region)`, which builds `DynamoDbJobRegistry(settings.registry.resolve(prefix), region)`. `None` falls back to storage's single-process `InMemoryJobRegistry` and logs a WARN. The app closes the registry on shutdown.
- `/readyz` gained a `job-registry` probe.

Behaviours worth knowing:
- **Capacity is checked first.** An executor slot is reserved before any registry write, so a 429 writes nothing. A keyed request with no free slot is still replayed if its key is already bound.
- **A bound key with no job runs once.** If the first request stopped after claiming the key, the retry creates the job under the bound ID and runs it. The conditional create lets only one request run it; every other one replays that job.
- **Replays are fingerprint-checked.** A replay or an ID collision never returns a job created by a different request.
- **Stuck jobs end.** A job that is not finished by its deadline (for example its task died) becomes FAILED/TIMEOUT when any task reads it.
- **Cross-task SYNC replays poll.** They re-read the registry every `jobs.poll-interval-millis` (new key, 1..10000).

**Flakes.** ResilienceSpec's combined case used a 100 ms attempt timeout for the "exception is Failed" check, which can expire before the attempt is scheduled under load. That check is now a separate test with a 10 s attempt timeout. QueryApiSpec "a job waiting for a worker is QUEUED…" failed once in `sbt check` for the same reason: its 100 ms deadline could pass before the QUEUED read. It now uses 2000 ms. Both were test timing, not a production race.

**Status mapping**
| Case | Response |
|---|---|
| Registry Timeout | 504 TIMEOUT |
| Registry Throttled | 503 DOWNSTREAM_UNAVAILABLE + Retry-After (capacity-retry-after-seconds) |
| Registry StoreFailure or unreadable record | 502 DOWNSTREAM_FAILURE |
| Registry circuit open | 503 CIRCUIT_OPEN + Retry-After |
| Key bound to another fingerprint | 409 IDEMPOTENCY_KEY_REUSED |
| Key bound to a job of another request | 409 IDEMPOTENCY_REPLAY_UNAVAILABLE |
| Generated job ID already taken, registry InvalidRequest | 500 INTERNAL |
| Executor full | 429 CAPACITY_EXCEEDED + Retry-After |
| Unknown job | 404 JOB_NOT_FOUND |

All errors carry request and trace IDs, and no store message or internal detail reaches the body.

**Unchanged:** the route table (POST /v1/query, GET /v1/jobs/{id}, GET /v1/jobs/{id}/result, /v1/evidence, /v1/graph/nodes/{id}, …/neighbors, /v1/explain, /healthz, /readyz, /metrics) and API-key authentication through `auth.header`. R6 needed no code change.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: Phase 11 repair loop, round 1: D-D1, D-D2, R3 (durable registry), ResilienceSpec flake
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\JobRegistryApiSpec.scala
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\Jobs.scala (JobRecord, JobRecordCodec, RegistryJobs; old in-process stores removed)
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobRunner.scala (admission slots, registry compare-and-set transitions, cross-task polling)
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\jobs\JobService.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryService.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\resilience\ResilientGuard.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\ingestion\IngestionSettings.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\ingestion\Pricing.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\readiness.json
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiSettingsSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiTestSupport.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\GraphApiSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\OpsApiSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\QueryApiSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\Repair01Spec.scala
- C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ResilienceSpec.scala
COMMANDS RUN:
- sbt "services/test" (baseline before changes): 127 passed, 0 failed
- sbt services/compile, sbt services/Test/compile: success
- sbt "services/testOnly ...JobRegistryApiSpec ...ApiSettingsSpec ...ResilienceSpec": 38 passed, 0 failed
- sbt services/scalafmtAll (services sources only)
- sbt check (intermediate run): QueryApiSpec timing flake, 146/147; fixed
- final round, after the last source change:
  sbt "services/test" run 1: 147 passed, 0 failed; run 2: 147 passed, 0 failed
  sbt "contractTests/testOnly scholarchain.tests.adversarial.*": 186 passed, 3 failed (exit 1)
  sbt check: exit 1. Suites: 185/0, 774/0, services 147/0, 256/0 (1 canceled), 774/0, 469/0, 110/0 (27 canceled), 40/0 (108 canceled), 0/0 (59 canceled); contractTests 503 passed, 3 failed
TEST RESULTS:
- services: 147 passed, 0 failed, twice. New: 16 two-task registry tests, 3 settings tests (30-day retention bound naming the key, registry section required with id-bound and table checks, value echo across 8 text fields plus edge-types), 1 ResilienceSpec split.
- adversarial contract tests: 186 passed, 3 failed. R-ADV20-CONF (pasted secret) now passes; R-ADV21-API-RANGE "API still answers" passes.
- sbt check: fails only on the same 3 contract tests.
VALIDATION RESULTS: scalafmt check passed inside sbt check; compile clean.
ASSUMPTIONS:
- One source of truth for retention: storage's job-registry keys. The 4 removed API keys are not kept as dead config.
- idempotency.max-records and jobs.max-retained only bounded process memory and have no meaning for a DynamoDB table with TTL. The bound kept is admission (worker-threads + queue-capacity slots per task).
- The registry is inline in the guard: its own timeout-ms, call pool and retries apply; the guard adds the circuit and never retries.
- ApiSettings.fromConfig(c, env, otherTables = Vector.empty). A production composition should pass core's table names.
RISKS:
- There is no API main/composition in services yet, so nothing in-repo passes durableRegistry. Until a deployment entrypoint does, a build that omits ApiPorts.registry silently runs single-process (WARN logged).
- A job outcome bigger than max-payload-bytes (262144) ends FAILED/INTERNAL, even though its answer is in EvidenceBundle.
- If a registry write timed out but actually landed, a stray QUEUED job or binding can remain. It expires to FAILED/TIMEOUT when read, or by TTL.
- Storage's ItemStoreJobRegistry.expiry (now.getEpochSecond + seconds) can overflow for other callers that do not apply the API's 30-day bound. That is storage-engineer's call; the services path is guarded.
- Table/IAM/TTL for the registry are not in Terraform yet (infra-engineer, per modules/storage/docs/job-registry.md).
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE:
- tests/contracts/.../adversarial/api/IdempotencyReplaySpec.scala R-ADV18-FULL: "202 did not equal 429". scholarchain.api.idempotency.max-records was removed by R3; the override is now ignored. Retire the case, or replace it with an admission-full case (worker-threads/queue-capacity).
- IdempotencyReplaySpec R-ADV18-EXPIRY: "409 did not equal 202". The overrides scholarchain.api.{idempotency,jobs}.retention-seconds = 2 no longer exist; retention is scholarchain.storage-loader.job-registry.{idempotency-retention-seconds,job-retention-seconds}. With those set to 2, the same scenario applies (the registry uses the API clock).
- tests/contracts/.../adversarial/config/ConfigOmissionSpec.scala R-ADV21-API-RANGE (startup refusal): "scholarchain.api.{idempotency,jobs}.retention-seconds = Long.MaxValue is accepted", because those keys no longer exist. Retarget to scholarchain.storage-loader.job-registry.{idempotency,job}-retention-seconds; ApiSettings refuses both above 2592000, naming the key. The companion "still answers" case passes but now exercises ignored keys, so it should move to the same keys.
- ApiKit still compiles unchanged (ApiPorts.registry defaults to None; app.jobs.size remains, counting jobs created through that instance). Any new two-task contract tests can pass ApiPorts(..., registry = Some(InMemoryJobRegistry(settings.registry, sharedStore))).
NEXT GATE: test-engineer updates the 3 cases above; then rerun sbt "contractTests/testOnly scholarchain.tests.adversarial.*" and sbt check; then code-reviewer rereads the diff.
```

---

## Part 7: infra-engineer (verbatim)

I've done R4, R5 and R3, but none of the gate checks could run: no fmt, no validate, no plan, no security scan, and no `bash -n` on the new script. Every change is unverified until the human runs those.

```text
STATUS: BLOCKED-ON
OWNER: infra-engineer
WORK ORDER: Phase 11 repair loop, round 1 (R4 cleanup.sh, R5 serving-tables loader Deny, R3 job registry table and IAM)

FILES CREATED:
- C:\Users\majee\scholarchain-cloud\scripts\cleanup.sh
- C:\Users\majee\scholarchain-cloud\infra\runs\cleanup.example.conf
- C:\Users\majee\scholarchain-cloud\infra\terraform\modules\serving-tables\job-registry.tf

FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\infra\terraform\modules\serving-tables\iam.tf (R5)
- C:\Users\majee\scholarchain-cloud\infra\terraform\modules\serving-tables\variables.tf (4 job-registry inputs; comment updates)
- C:\Users\majee\scholarchain-cloud\infra\terraform\modules\serving-tables\outputs.tf (4 job-registry outputs; "seven tables")
- C:\Users\majee\scholarchain-cloud\infra\terraform\modules\serving-tables\main.tf (header comment only)
- scripts/run-embedding-ingestion.sh: NOT modified. Its inventory text already points to scripts/cleanup.sh as human-only, which is correct.

COMMANDS RUN:
- Read-only: sed, grep, ls, cat on the spec, infra/, scripts/, modules/storage, modules/services.
- `bash -n scripts/cleanup.sh`: BLOCKED by guard-dangerous [SCRIPT-HUMAN-ONLY]. Any command naming the file is denied. Not retried or rephrased.
- `bash -n` loop starting with scripts/run-bounded-pipeline.sh: BLOCKED by guard-dangerous [SCRIPT-EXECUTOR] (executor is deploy-engineer only). Not retried.
- `bash -n` on scripts/lib/pipeline-common.sh, run-embedding-ingestion.sh, run-local-pipeline.sh, wsl-sync.sh: all printed OK (all four unmodified).
- Tool lookup: `terraform version` gave "command not found". `which tfsec checkov trivy shellcheck` found none in Git Bash. `wsl.exe -e bash -lc 'command -v terraform tfsec checkov trivy shellcheck'` gave rc=1, none found.
- python is not installed. Edits were made with the Edit and Write tools and sed.

TEST RESULTS: none. No Scala source changed, so sbt check is not applicable. cleanup.sh is human-only and was not executed in any mode.

VALIDATION RESULTS:
- fmt: NOT RUN (terraform not installed). I aligned the HCL by hand to match the existing module style. That is unverified.
- validate (init -backend=false): NOT RUN (terraform not installed).
- plan: NOT RUN. The work order forbids it (no approved profile or checksum). Hand-derived expectation only, since no environment root exists and the module is not applied anywhere:
  - add: aws_dynamodb_table.job_registry and aws_iam_policy.job_registry.
  - add, only if job_registry_role_name is set: aws_iam_role_policy_attachment.job_registry[0].
  - change: data.aws_iam_policy_document.loader gains a Deny statement.
  - The aws_iam_policy.loader description changed. That field forces a new resource, so it would be a replacement on an already-applied stack. Nothing is applied today.
  - destroy: 0. Stateful replacements: none.
  - High-cost resources: none (on-demand table, PITR off by default).
- bash -n:
  - cleanup.sh: NOT RUN (hook-blocked). I reviewed it by reading only.
  - run-bounded-pipeline.sh: NOT RUN (hook-blocked).
  - The other four scripts: OK.
- shellcheck: NOT RUN (not installed).
- security scan (tfsec, checkov, trivy): NOT RUN (none installed, Windows or WSL).

ASSUMPTIONS:
- R5: I confirmed in code that ServingRowLoader writes only through ConditionalItemWriter.create, which sends PutItem with attribute_not_exists(pk) and re-reads with GetItem. It never uses update, delete, batch, query, scan or PartiQL on the serving tables. The loader Deny statement copies the query-audit.tf pattern:
  ```
  sid = "ServingTablesDenyNonCreateWrites", effect = "Deny",
  actions = BatchWriteItem, DeleteItem, PartiQLDelete, PartiQLInsert, PartiQLUpdate, UpdateItem
  resources = the five serving-table ARNs
  ```
  The residual is now documented: create-only is enforced in code, not IAM, and PITR is the recovery path.
- R3 decisions:
  - Placement: job-registry.tf lives inside the serving-tables module, on the same reasoning as QueryAudit (shared prefix, encryption, tags and review unit).
  - Table: pk/sk strings, PAY_PER_REQUEST, no GSI, LSI or stream, TTL on expiresAt, AWS-owned key (human decision 8).
  - Default name: "JobRegistry", taken from modules/services api-example.conf.
  - Deletion protection: new variable, default true.
  - Point-in-time recovery: new variable, default FALSE. The data is disposable and expires by TTL, so a restore has no recovery value. This is documented in the file and the human may override it.
  - Preconditions: the name must differ from the five serving tables and QueryAudit. The module cannot see the other configured tables (RunLedger, QuerySession and so on); this is documented on the variable.
  - IAM Allow: GetItem, PutItem, UpdateItem on the table ARN only.
  - IAM Deny: DeleteItem, BatchWriteItem, Scan, Query, PartiQLInsert, PartiQLUpdate, PartiQLDelete, PartiQLSelect.
- R3 role: there is no ECS or query-service task role in Terraform yet. The module always creates the policy and outputs `job_registry_policy_arn` and `job_registry_policy_json` for Phase 12 to attach. It attaches the policy only when `job_registry_role_name` is set (default null), and a precondition stops it going on the loader role.
- R4, what cleanup.sh does:
  - Scope: only the resources run-embedding-ingestion.sh creates. That is the two ingestion prefixes, the curated bucket, the vector bucket, its five indexes and the RunLedger table, all named from KEY=VALUE config. Nothing is hardcoded.
  - Default mode: a read-only dry run that writes pre-inventory.txt and deletion-plan.txt.
  - --execute requires all of these:
    - the --approved-config-sha256 printed by the dry run
    - --account and --region matching the config, plus an sts account check
    - a --delete-* flag naming each resource, checked against the config
    - zero refusals
    - a typed phrase read from /dev/tty with a timeout
  - It refuses:
    - names not in the config
    - resources carrying a TERRAFORM_MARKER_TAG_KEYS tag, or missing the expected project and environment tags
    - tables without the runId/eventKey key schema, or with replicas
    - versioned buckets
    - objects, uploads or indexes outside what the flags name
    - listings above MAX_DELETE_OBJECTS
  - Deletion protection is turned off only with --disable-deletion-protection <table>.
  - A table deletion needs an explicit --table-backup create|none.
  - Retries are bounded, with backoff, for transient errors only. create-backup and waiters are never retried.
  - It writes post-inventory.txt afterwards, also after a failure.
  - It never reads or prints credentials, and it refuses to start if AWS key variables or CLAUDECODE are set.

RISKS:
- cleanup.sh has never been syntax-checked, linted or run. Only my reading backs it. The human should run `bash -n` and shellcheck, then the dry run, before any --execute.
- UNVERIFIED (aws-docs MCP down):
  - s3vectors list-indexes response fields and paging.
  - Whether delete-index removes the vectors it holds.
  - Whether incomplete multipart uploads block DeleteBucket.
  - The DynamoDB action names in both Deny lists.
  - That IAM has no condition key requiring a ConditionExpression.
- UNVERIFIED (storage-engineer's flag, recorded as asked): the DynamoDB 400 KB item limit, the 2048-byte partition key limit and lazy TTL deletion. They are recorded as unverified in job-registry.tf.
- UNVERIFIED (terraform MCP down): the ttl block and the stream_enabled argument on provider 5.x.
- Accepted residuals, documented in the files: conditional writes are enforced in code only, both for loader PutItem and for registry PutItem and UpdateItem.
- If the human types a wrong expected tag or marker key, cleanup refuses rather than deletes (fail-closed).
- A bucket the ingestion script found already existing may lack tags. Cleanup will refuse it.

MANUAL ACTION REQUIRED (human):
1. Security review of the IAM changes: iam.tf (loader Deny) and job-registry.tf (new policy, Allow and Deny).
2. Install terraform, then run `terraform fmt -check -recursive` and `terraform init -backend=false && terraform validate` in infra/terraform/modules/serving-tables. Also run a scanner (tfsec, checkov or trivy config).
3. Run `bash -n` and shellcheck on scripts/cleanup.sh and scripts/run-bounded-pipeline.sh yourself. The hooks block agents from doing it.
4. Decide on job-registry PITR (default off) and on the attachment target role (Phase 12).
5. Re-verify the unverified AWS limits and action names when aws-docs is reachable.

BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: guard-dangerous blocked `bash -n` on scripts/cleanup.sh [SCRIPT-HUMAN-ONLY] and on scripts/run-bounded-pipeline.sh [SCRIPT-EXECUTOR]. terraform, tfsec, checkov, trivy and shellcheck are absent on Windows and WSL. The aws-api, aws-docs and terraform MCP servers failed to connect.

NEXT GATE: human runs fmt, validate, scan, bash -n and shellcheck, and reviews the IAM changes. Then code-reviewer re-reads the diff, then test-engineer reruns the relevant adversarial checks. Phase 12 composes the module in an environment root, plans, and attaches job_registry_policy_arn to the query-service task role.
```

---

## Part 8: rag-engineer (verbatim)

I fixed all three items, and `sbt "rag/test"` passed three times in a row. `sbt check` exits 1, but only on the 3 known test-engineer contractTests failures; rag passes inside it.

**Item 1: the flake.**
- **Cause, confirmed:** the test at `SemanticContextAgentSpec.scala:103-113` compared `index.queries` before and after a run on the shared `SemanticFixtures.index`. Other suites query that same index in parallel. That index also had an unsynchronized `var queries` counter.
- **Fix:** the test now builds its own index with `indexOf()` and asserts `own.queries == 0` after the plan with no vector step. It then runs one 3-index explain plan on that same private index and asserts exactly 3 queries. That second check makes sure the counter really counts, so the zero is not trivially true.
- **Counter:** `InMemoryVectorIndex.queries` in `RagTestSupport.scala` is now an `AtomicInteger` behind a read-only `def queries`, so other users of the shared fixture can't lose counts.
- **Production rag code:** no shared mutable state across runs. `GraphReadContext` and `PathFinderAgent.SupportReader` are created fresh per agent run. The resolver's `reads` map is per call. The other mutable buffers are local to a method. `ScriptedLlmClient` already uses an `AtomicInteger` and a synchronized buffer. No production fix or extra test was needed.

**Item 2: `CLUSTER_SAME_SOURCE_WORK_MENTIONS`.**
- The resolver doc comment in `ResearcherResolverAgent.scala` now lists the code with its rule (`spark-identity-cluster-v2`) and what it means.
- No behavior change was needed. The resolver already blocks any reason code not in `non-blocking-reason-codes` (unknown codes block by default), and that config does not include the new code.
- The new test in `ResearcherResolverSpec` therefore pins existing behavior. It does not fail without a production change.
- What the test asserts:
  - A single split singleton has confidence 1.0 but is ABSTAINED with `RESOLVER_CANDIDATE_BLOCKED`, blocker `IDENTITY_REASON_CODE_BLOCKS:CLUSTER_SAME_SOURCE_WORK_MENTIONS`.
  - Two split singletons with the same name key are AMBIGUOUS (`RESOLVER_MULTIPLE_CANDIDATES`). Both are returned, each carries the blocker, and neither is chosen.
- The answer agent explains this through `IDENTITY_UNRESOLVED` or `IDENTITY_AMBIGUOUS`, both driven by resolution status, so nothing new was needed there.

**Item 3: v1/v2 compatibility.**
- **Policy string:** nothing in rag main or `prompts/**` checks the identity policy string. `identityPolicyVersion` is only passed through into identity evidence. Only the identity schema version is gated, via `accepted-identity-schema-versions`; that list is set in the rag test config and in services/tests-owned fixtures, and no production `.conf` sets it.
- **Match decisions:** rag never decodes MatchDecision records. It only maps the `EvidenceType.MatchDecision` category, so the core v1/v2 change has no effect on rag.
- **New test:** identity rows under `er-v1+spark-identity-cluster-v1` and `er-v2+spark-identity-cluster-v2` each resolve, keeping their own `ResearcherId` and policy version.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Phase 11 repair loop, round 1 (rag): (1) SemanticContextAgentSpec shared-index flake, (2) CLUSTER_SAME_SOURCE_WORK_MENTIONS in the resolver, (3) match-decision v1/v2 and spark-identity-cluster-v2 policy acceptance.
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\semantic\SemanticContextAgentSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\RagTestSupport.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\resolver\ResearcherResolverSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\resolver\ResearcherResolverAgent.scala (doc comment only; scalafmt applied)
COMMANDS RUN:
  sbt -batch "rag/scalafmt; rag/Test/scalafmt; rag/test"   (run 1) -> [success]
  sbt -batch "rag/test"   (run 2) -> exit 0
  sbt -batch "rag/test"   (run 3) -> exit 0
  sbt -batch check        -> exit 1 (contractTests only, see below)
TEST RESULTS:
  rag/test, runs 1/2/3: each "Tests: succeeded 258, failed 0, canceled 1, ignored 0, pending 0"; 33 suites. The canceled test is RealRunRenderSpec (SCHOLARCHAIN_RAG_REAL_RUN_DIR not set, an opt-in real-run test that cancels whenever that variable is unset). "each intent's vector steps pick their indexes; non-vector plans make no vector call" passed in all three runs.
  New tests passed: "spark-identity-cluster-v2 split singletons (CLUSTER_SAME_SOURCE_WORK_MENTIONS) never resolve" and "identity rows of policy er-v1+spark-identity-cluster-v1 and er-v2+...-v2 both resolve".
  sbt check, per-project result lines (sbt does not label them by project; rag is the 258 line): 774/0 failed (x2 lines), 185/0, 147/0, 258/0 (1 canceled), 469/0, 40/0 (108 canceled), 110/0 (27 canceled), 0/0 (59 canceled, includes the CollaborationFixtureSpec cancellations on Windows), contractTests 506 run: 503 succeeded, 3 failed. The 3 failures are exactly the known ones: R-ADV18-FULL, R-ADV18-EXPIRY (IdempotencyReplaySpec), R-ADV21-API-RANGE (ConfigOmissionSpec). CollaborationFixtureSpec canceled on Windows by design.
VALIDATION RESULTS: Retrieval and groundedness benchmark inside rag/test passed: graphRetrieval 52/55 correct (accuracy 0.945), 0 conflicting, 3 missing; 43 benchmark questions passed; injection resisted 7/7; 45 audits persisted; the forged always-VERIFIED verifier check still fails the shown-claim gate as designed. Formatting checks passed in sbt check (the test stages ran).
ASSUMPTIONS: The spark-identity-cluster-v2 policy string's form is "er-v2+spark-identity-cluster-v2" (the test also covers v1). Spark identity rows still use identity schema "spark-researcher-identity-v2" (unchanged in the accepted list).
RISKS: The CLUSTER_SAME_SOURCE_WORK_MENTIONS test pins existing behavior (unknown codes already block). It guards against a future config that adds the code to non-blocking-reason-codes, but no production behavior changed. The non-blocking-reason-codes and accepted-identity-schema lists used at runtime are set in services and tests-owned fixtures (LifecycleFixtures.scala, PipelineKit.scala); I did not check them against the v2 rule.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none for rag. The remaining sbt check failures (R-ADV18-FULL, R-ADV18-EXPIRY, R-ADV21-API-RANGE) belong to test-engineer.
BLOCKED-ON EVIDENCE: contractTests Failed tests: scholarchain.tests.adversarial.api.IdempotencyReplaySpec, scholarchain.tests.adversarial.config.ConfigOmissionSpec
NEXT GATE: code-reviewer review of the 4 rag diffs; sbt check green once test-engineer fixes the contractTests failures.
```

---

## Part 9: test-engineer rerun (verbatim)

STATUS: BLOCKED-ON
OWNER: test-engineer
WORK ORDER: Phase 11 repair loop, round 1, step 4. I reran the adversarial tests and fixed my own findings (items A to E).

Summary: all 15 original defect-exposing tests now pass, and every retargeted and new test for items A to D passes. `sbt check` still fails, both times I ran it, on 2 new tests that expose a new production defect. I left them failing, and the fix belongs to service-engineer (details under DEFECTS). Because `sbt check` fails, `.claude/.last-test-run` was not updated.

FILES CREATED:
- C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\CrossTaskRegistrySpec.scala (9 tests)

FILES MODIFIED (all under tests/**):
- tests/contracts/.../adversarial/api/ApiKit.scala: `Api` accepts `registry: Option[JobRegistry]`, which is passed to `ApiPorts`. Added `PrefixedIds` so a second task's job IDs never collide with the first task's.
- tests/contracts/.../adversarial/api/IdempotencyReplaySpec.scala:
  - R-ADV18-FULL now tests the full-admission case. With worker-threads 1 and queue-capacity 1 both full, a new keyed request and an unkeyed request each get 429 CAPACITY_EXCEEDED with Retry-After and a trace ID, and the registry store's item key set is unchanged. A bound key still replays (202, same job ID). A bound key with a different body is still 409. Once slots free up, the refused key runs as an original.
  - R-ADV18-EXPIRY now sets `scholarchain.storage-loader.job-registry.{idempotency,job}-retention-seconds = 2`.
- tests/contracts/.../adversarial/config/ConfigOmissionSpec.scala:
  - R-ADV21-API-RANGE now targets the job-registry keys. Each key is refused at 2592001 and at Long.MaxValue, and the error must contain the exact text `<key>: must be <= 2592000`. The other retention is set so that only the API bound can fire.
  - Exactly 2592000 is accepted, and the API answers a query, its replay and a second query with no 5xx.
  - New test R-ADV21-API-REGISTRY sweeps every job-registry key (removed, blank, whitespace, `__UNSET__`) through ApiSettings.
- tests/contracts/.../adversarial/api/AuthAndMalformedSpec.scala: the old line accepting `status == 400 || status == 200` is gone, replaced by two R-ADV19-SURROGATE tests. One pins 400 INVALID_REQUEST with no workflow run. The other checks that two different lone-surrogate questions never replay under one key.
- tests/contracts/.../adversarial/edges/UnresolvedConflictingEndpointSpec.scala: assertions now check the exact (field, ValidationCode).
  - Mention endpoints must give MALFORMED_ID on researcherA and researcherB.
  - With one resolved and one unresolved endpoint (now its own test), MALFORMED_ID must be on the mention's field and not on the resolved one.
  - A self pair must give exactly NON_CANONICAL_PAIR on researcherB, with no MALFORMED_ID and no edgeId error.
  - A reversed pair must give exactly `{researcherB NON_CANONICAL_PAIR}`.
  - A forged window or policy edge ID must give exactly `{edgeId ID_MISMATCH}`.
- tests/contracts/.../adversarial/redaction/LogRedactionSpec.scala: the either-or check is replaced by two required lines, `GET /v1/jobs/{jobId} status=404` and `GET <unmatched> status=404`.
- tests/contracts/.../adversarial/neptune/NeptuneTimeoutSpec.scala: R-ADV15-SATURATION now uses a start latch. The hung read is resubmitted (at most 20 times) until its body has actually started on the single read thread. Each attempt must still be a typed Timeout within Deadline + Slack. This handles the case where ReadDeadline cancels a queued read that never got scheduled.
- tests/spark-fixtures/.../sparkfixtures/CollaborationFixtureSpec.scala:
  - The fixture no longer encodes the R1 defect. w3 is now (m:a3, m:b3, m:d1), and the decisions a3-a4 and a4-a5 are replaced by a3-a5, so A = {a1, a2, a3, a5}.
  - Recomputed by hand: 19 pair candidates; 34 windowed rows (W1 4, W2 13, WA 17), all mapped; 0 self pairs; 0 within-work duplicates. Edges, support rows and job 3 and job 9 values are unchanged, because k(w3) is still 3. The header comment is updated.
  - Two new R1 tests run on the original data. Test 1 expects 15 researchers: A1 to A5 are singletons with CLUSTER_SAME_SOURCE_WORK_MENTIONS, MERGED 4, SINGLETON 11, and `clustersWithSameSourceWorkMentions` = 1. Test 2 expects the real edge A3-A4 (1, 2003) in W2 and WA, edges W1 4 / W2 16 / WA 20, 22 candidates, 40 windowed rows all mapped, and 0 self pairs.
- tests/spark-fixtures/.../adversarial/identity/ConflictEndpointGraphSpec.scala: two new R-ID-SAMEWORK tests for the same-work transitive case. p1~q1 and p2~q1 are ACCEPTED, p1 and p2 are two slots of one DBLP work, and there is no p1~p2 decision. Expected: P1, P2 and Q1 are singletons with CLUSTER_SAME_SOURCE_WORK_MENTIONS, Z is a singleton, edges are P1-P2 and Q1-Z, there are no self pairs, and the components are {P1,P2} and {Q1,Z}.

COMMANDS RUN:
- `sbt -batch "contractTests/Test/compile"`: succeeded.
- `sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*"`: 21 suites, 200 passed, 2 failed.
- `sbt -batch "contractTests/Test/scalafmt" "sparkFixtureTests/Test/scalafmt"`: succeeded (1 file reformatted).
- `sbt -batch "contractTests/test"`: 47 suites, 517 passed, 2 failed.
- `bash scripts/wsl-sync.sh`: rc=0.
- WSL `sbt -batch "sparkFixtureTests/test"`: 13 suites, 63 passed, 0 failed, 0 canceled.
- Windows `sbt -batch check`, run 1: failed in contractTests with the same 2 failures.
- Windows `sbt -batch check`, run 2: failed with the same 2 failures. Exit 1.

TEST RESULTS (passed/failed/canceled as observed; both `sbt check` runs printed identical counts):
- Per-project "Tests:" lines, in order: 147/0/0; 774/0/0; 185/0/0; 258/0/1; 774/0/0; 469/0/0; 40/0/108; 110/0/27; 0/0/63; 517/2/0.
- I did not map the other count lines to project names from the interleaved output. The 0/0/63 line has the same total as the WSL fixture run (63), so it is likely sparkFixtureTests canceled on Windows. The 517/2/0 line is contractTests. My guess is that the lines with many canceled tests are WSL-only Hadoop and Spark tests.
- WSL sparkFixtureTests: 63/0/0.
- The only failures in any run are:
  - `AuthAndMalformedSpec` "R-ADV19-SURROGATE: a lone UTF-16 surrogate escape in the question is 400, never run" (owner: service-engineer)
  - `AuthAndMalformedSpec` "R-ADV19-SURROGATE: two different lone-surrogate questions never share one fingerprint" (owner: service-engineer)

Original defect-exposing tests, by name (all from the observed runs):
- R-CN-ER-4 x3: "with context, 'Wei Wang' is never merged with 'Wen Wang' of a reordered list" PASS; "without context, 'Wei Wang' is never merged with coauthor 'Wen Wang'" PASS; "with context, different-slot coauthors of one paper are not ACCEPTED" PASS. The control case also passes.
- R-ERU-2 (2 cases): PASS
- R-DOI-5 (2 cases): PASS
- R-XML-T3: PASS
- R-ADV11-DUPHIT: PASS
- R-ADV20-CONF (3 cases): PASS
- R-ADV21-ER x3 (er-policy, er-adjudication, evaluation and review-queue): PASS
- R-ADV21-ER-PROV: PASS
- R-EMPTY-E2E "zero ER decisions (an empty decision table) is a valid input": PASS. The other 3 R-EMPTY-E2E tests also pass.

Retargeted and new tests, all PASS:
- R-ADV18-FULL, R-ADV18-EXPIRY
- R-ADV21-API-RANGE x2, R-ADV21-API-REGISTRY
- R-ADV18-XTASK-REPLAY x2, R-ADV18-XTASK-GET, R-ADV18-XTASK-REUSE
- R-ADV19-REGISTRY x5: claim, createJob (key given back), unkeyed create, getJob on /v1/jobs/{id} and /result, and lookup while admission is full. In each case Timeout gives 504 TIMEOUT, Throttled gives 503 DOWNSTREAM_UNAVAILABLE with Retry-After 1, and StoreFailure gives 502 DOWNSTREAM_FAILURE. Every response has a 32-hex trace ID equal to the X-Trace-Id header, and none contains the canary, ARN, "Exception", "RegistryError", or the timeout millis.
- R-EDGE-4 x5, R-ADV20-LOG x3, R-ADV15-SATURATION
- R1 x2, R-ID-SAMEWORK x2, the updated job 2 counters test, and the identity test

DEFECTS:
- NEW D-SURR-1 (major, owner service-engineer). The question parser accepts a lone UTF-16 surrogate, and the Idempotency-Key fingerprint then collides across different questions.
  - File: modules/services/src/main/scala/scholarchain/services/api/query/QueryRequestParser.scala, lines 110-118 (the question has no well-formed-UTF-16 check) and lines 38-46 (the fingerprint hashes the UTF-8 encoding, where each lone surrogate becomes '?').
  - Input 1: POST /v1/query `{"question": "\ud800"}`. Expected 400 INVALID_REQUEST, consistent with the parser already refusing invalid UTF-8 bytes. Actual 200, and the workflow ran.
  - Input 2: Idempotency-Key "idem-surrogate" with `{"question": "\ud800", "mode": "ASYNC"}`, then the same key with `{"question": "\udbff", "mode": "ASYNC"}`. Expected 409 IDEMPOTENCY_KEY_REUSED (or 400). Actual 202 with Idempotent-Replayed: true, returning job q-1: a different question was answered with another request's job.
  - Tests: AuthAndMalformedSpec.scala, both R-ADV19-SURROGATE cases (lines 22 and 336 in the failure output).
- I found no other remaining defects. Every fix named in the work order passes its exposing test.

COVERAGE (21 required categories; a list of suites and spark-fixture specs per category; suite totals: contracts 47 suites, 517 passed and 2 failed, spark fixtures 13 suites, 63 passed):
1. Malformed and truncated DBLP XML: TruncatedDblpXmlSpec, hadoop/AdversarialXmlSpec. Pass.
2. Unicode and confusables: ErUnicodeConfusableSpec, hadoop/AdversarialUnicodeSpec. Pass.
3. Duplicate and conflicting DOI: DuplicateConflictingDoiSpec, AdversarialDuplicateIdSpec. Pass.
4. Common names and reordered lists: CommonNameReorderedAuthorSpec, AdversarialCommonNameSpec. Pass.
5. Very large blocking groups: BoundedBlockingSpec. Pass.
6. Unresolved or conflicting endpoints: UnresolvedConflictingEndpointSpec, ConflictEndpointGraphSpec (now including R-ID-SAMEWORK), CollaborationFixtureSpec R1. Pass.
7. Empty and disconnected graphs: EmptyDisconnectedGraphSpec, EmptyPairInputPipelineSpec. Pass.
8. Degree, component, path, bridge and k-core known graphs: knowngraph/* (4 specs) and the Components, Paths, Coreness and Communities fixture specs. Pass.
9. Large-team pair expansion and common-name resolution: LargeTeamPairExpansionSpec, AdversarialGiantTeamSpec. Pass.
10. Missing metadata: MissingMetadataSpec, AdversarialMissingFieldSpec, MalformedMetadataSpec. Pass.
11. Duplicate vector keys and stale model versions: DuplicateVectorKeySpec, VectorFailureSpec (R-ADV11-DUPHIT). Pass.
12. Prompt injection: ChunkInjectionSpec, HostileTextSpec. Pass.
13. LLM malformed JSON and fabricated IDs: LlmMalformedOutputSpec. Pass.
14. Unsupported claims: UnsupportedClaimSpec. Pass.
15. Neptune timeout: NeptuneTimeoutSpec (saturation test now deterministic). Pass.
16. DynamoDB conditional conflict: ConditionalConflictSpec, ConditionalWriteSpec. Pass.
17. S3 Vectors throttling: VectorFailureSpec. Pass.
18. Replay and idempotency: IdempotencyReplaySpec, WorkflowReplaySpec, CrossTaskRegistrySpec. Pass.
19. API auth, malformed bodies and timeouts: AuthAndMalformedSpec (2 FAIL, D-SURR-1), DownstreamTimeoutSpec, CrossTaskRegistrySpec R-ADV19-REGISTRY. All other tests pass.
20. Logging redaction: LogRedactionSpec. Pass.
21. Configuration omissions: ConfigOmissionSpec (now including the job-registry sweep and range checks). Pass.

VALIDATION RESULTS: `git status -- ':!tests'` shows only the other owners' pre-existing uncommitted changes. I made no edits outside tests/**, and I formatted only the two test projects.

ASSUMPTIONS:
- The required outcome for a lone surrogate is 400 INVALID_REQUEST. The body is well-formed JSON whose question has no UTF-8 form, and the parser already refuses invalid UTF-8 with INVALID_JSON.
- I removed m:a4 from the fixture rather than moving it to another work, which keeps every edge and stats value unchanged.

RISKS:
- Cross-task tests use `InMemoryJobRegistry`, which has DynamoDB single-item semantics; the real DynamoDB adapter is not exercised, because there is no live AWS.
- The R-ADV19-REGISTRY tests inject typed errors at the registry port. The store-level mapping (for example ThrottlingException to Throttled) is covered by the services and storage module specs, not by these suites.
- Windows `sbt check` cancels the Spark and Hadoop runtime tests, so they are covered only by the WSL run.
- R-ADV15-SATURATION is now bounded at 20 attempts of 150 ms plus 1 s each, so on an extremely loaded machine it could still fail on the precondition rather than on behavior.

MANUAL ACTION REQUIRED: none from test-engineer. service-engineer must fix D-SURR-1.
BLOCKED-ON OWNER: service-engineer
BLOCKED-ON EVIDENCE: The `sbt check` output, identical in both runs:
- "[info] - R-ADV19-SURROGATE: a lone UTF-16 surrogate escape in the question is 400, never run *** FAILED *** ... 200 did not equal 400 expected 400 INVALID_REQUEST, got 200"
- "[info] - R-ADV19-SURROGATE: two different lone-surrogate questions never share one fingerprint *** FAILED *** replayedDifferent was true a different question was replayed: ...jobId q-1... / ...jobId q-1..."
- "Tests: succeeded 517, failed 2" followed by "(contractTests / Test / test) sbt.TestsFailedException"
NEXT GATE: service-engineer fixes D-SURR-1. Then test-engineer reruns `sbt check` (twice), and code-reviewer rereads the complete diff (repair step 5).
