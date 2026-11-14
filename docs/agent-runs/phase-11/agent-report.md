# Phase 11: agent reports

The final reports of the owning agent for Phase 11, step 1 (adversarial testing), verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports. The test results summary is in `test-report.md`, the first full review is in `review-report.md`, and each repair round is in `repair-01.md` to `repair-06.md`.

The work order (spec lines 1660 to 1747) named test-engineer for step 1, code-reviewer for step 2, and a repair loop for step 3. The orchestrator split the 21 required test categories into four test-engineer work orders, run one after another:
- Chunk A: categories 1 to 6 and 9 (DBLP XML, Unicode, DOIs, common names, blocking, unresolved endpoints, large teams). Suite project `contractTests` (Scala 3).
- Chunk B: categories 7 and 8 (empty and disconnected graphs, known-graph cases), plus the Spark side of category 6. Suite project `sparkFixtureTests` (Scala 2.12), run in the WSL mirror because Spark runtime tests cancel on Windows by design.
- Chunk C: categories 10 to 17 (metadata, vector keys, prompt injection, LLM output, claims, Neptune timeout, DynamoDB conflict, S3 Vectors failure).
- Chunk D: categories 18 to 21 (replay and idempotency, API auth and bodies and timeouts, log redaction, configuration omissions).

No build change was needed: new suites went under the existing `tests/contracts` and `tests/spark-fixtures` projects.

Every step of the phase, in order:

| # | Agent | Work order | Status | Recorded in |
|---|---|---|---|---|
| 1 | test-engineer | Step 1, chunk A: categories 1-6, 9 | COMPLETE (6 tests left failing on 5 defects) | this file |
| 2 | test-engineer | Step 1, chunk B: categories 7, 8 | COMPLETE (1 test left failing on 1 defect) | this file |
| 3 | test-engineer | Step 1, chunk C: categories 10-17 | BLOCKED-ON storage-engineer (1 test left failing on 1 defect) | this file |
| 4 | test-engineer | Step 1, chunk D: categories 18-21 | COMPLETE (7 tests left failing on 5 defects) | this file |
| 5 | code-reviewer | Step 2: full adversarial read-only review | REQUEST_CHANGES | `review-report.md` |
| 6 | domain-engineer | Repair round 1: D4, R2 (core half) | BLOCKED-ON entity-resolution-engineer | `repair-01.md` |
| 7 | entity-resolution-engineer | Repair round 1: R2 (adjudicator half), D1, D2, D3, D-D3, D-D4, D-D5, R8 | BLOCKED-ON human (er-v2 gold sample) | `repair-01.md` |
| 8 | spark-engineer | Repair round 1: R1, D-B1 | BLOCKED-ON test-engineer | `repair-01.md` |
| 9 | hadoop-engineer | Repair round 1: D5 | COMPLETE | `repair-01.md` |
| 10 | storage-engineer | Repair round 1: D-C1, timing races, EntityLinkCache supersedes rule, R3 registry | COMPLETE | `repair-01.md` |
| 11 | service-engineer | Repair round 1: D-D1, D-D2, R3 wiring | BLOCKED-ON test-engineer | `repair-01.md` |
| 12 | infra-engineer | Repair round 1: R4, R5, R3 table and IAM | BLOCKED-ON human (checks no tool could run) | `repair-01.md` |
| 13 | rag-engineer | Repair round 1: test fixture race, reason code | COMPLETE | `repair-01.md` |
| 14 | test-engineer | Repair round 1 rerun, R7, retargeted tests | BLOCKED-ON service-engineer (D-SURR-1) | `repair-01.md` |
| 15 | service-engineer | Repair round 2: D-SURR-1 | COMPLETE | `repair-02.md` |
| 16 | code-reviewer | Re-review after rounds 1-2 | REQUEST_CHANGES (minor N1-N8) | `repair-02.md` |
| 17 | infra-engineer | Repair round 3: N1, N2 | COMPLETE | `repair-03.md` |
| 18 | entity-resolution-engineer | Repair round 3: N3, N4, N8 | COMPLETE | `repair-03.md` |
| 19 | storage-engineer | Repair round 3: N6, N7 | COMPLETE | `repair-03.md` |
| 20 | service-engineer | Repair round 3: N5 | BLOCKED-ON test-engineer | `repair-03.md` |
| 21 | test-engineer | Repair round 3 rerun, harness, final WSL runs | BLOCKED-ON storage-engineer (D-R3-1) | `repair-03.md` |
| 22 | storage-engineer | Repair round 4: D-R3-1 | COMPLETE | `repair-04.md` |
| 23 | code-reviewer | Re-review after rounds 3-4 | REQUEST_CHANGES (minor F1, F2; F3 for the human) | `repair-04.md` |
| 24 | infra-engineer | Repair round 5: F1 | COMPLETE | `repair-05.md` |
| 25 | test-engineer | Repair round 5: F2 | COMPLETE | `repair-05.md` |
| 26 | code-reviewer | Re-review after round 5 | APPROVE (F3 for the human) | `repair-05.md` |
| 27 | service-engineer | Repair round 6: F3, readiness-v2 | BLOCKED-ON human (only for the historical Phase 10 record, left unchanged) | `repair-06.md` |
| 28 | code-reviewer | Re-review after round 6 | APPROVE | `repair-06.md` |

Notes from the orchestrator, outside the verbatim reports:
- Human decisions during the phase, in the order they were made:
  1. R3 (in-process job and idempotency state): resolve with a durable registry in DynamoDB.
  2. R4 (no `scripts/cleanup.sh`): infra-engineer authors it now; the Terraform import of the Phase 8 CLI-created resources is deferred to Phase 12.
  3. R6 (one shared API key, no caller binding): accepted as residual risk, to be recorded in the threat model.
  4. D-B1 (empty inputs to Spark): a zero-row ER decision table is valid input; a completely empty Hadoop export fails closed with a clear error.
  5. F3 (the additive `jobRegistry` field in `/readyz`): require `readiness-v2`.
  6. er-v2: accept the given-name guard into the policy. No fresh L08 gold sample now. The evaluation bias (the precision gain comes from replaying the same labels the guard was derived from) is recorded by the human as a known limitation.
  7. Point-in-time recovery on the job registry table stays off (its default).
  8. The five AWS integration suites are recorded as not run for Phase 11 and deferred to Phase 12 onward.
- Spark and Hadoop runtime tests cancel on Windows by design. They were run in the WSL mirror created by `scripts/wsl-sync.sh`, as in Phase 9.
- No approved AWS profile was recorded for the phase, so no test tagged RequiresAws ran: `TitanEmbeddingIntegrationSpec`, `DynamoDbItemStoreIntegrationSpec`, `NeptuneIntegrationSpec`, `S3ObjectStoreIntegrationSpec`, `S3VectorsIntegrationSpec`.
- The aws-api, aws-docs, terraform and github MCP servers did not connect this session. No agent relied on a newly verified AWS service limit; every such limit is marked UNVERIFIED where it is cited.
- Hooks blocked three commands, and each block was respected, not worked around:
  - `bash -n` on `scripts/cleanup.sh` (human-only script) and on `scripts/run-bounded-pipeline.sh` (deploy-engineer only), so neither script was syntax-checked by an agent.
  - an orchestrator ledger note in the scratchpad whose text contained the words "aws semantics", matched as an AWS mutation. Nothing ran against AWS. The note was written with the file tools instead.
  - an orchestrator `cat` of the test marker, matched as marker forgery. Nothing was written.
- No reviewer wrote any file. code-reviewer has no write or shell tools.

---

## 1. test-engineer, step 1, chunk A (categories 1-6, 9)

## Phase 11 chunk A (data plane): adversarial test report

I added 61 adversarial tests in 7 new suites. 55 pass and 6 fail. All 6 failures are production defects, and I left them failing. `sbt check` therefore fails, as the work order expected. I changed no production code: `git status --short -- ':!tests'` printed nothing, and the only untracked path is `tests/contracts/src/test/scala/scholarchain/tests/adversarial/`. Because `sbt check` failed, `markTestRun` did not run and `.claude/.last-test-run` was not updated.

The two most serious findings are both in entity resolution:
- **D1:** two different coauthors who share a family name and first initial ("Wei Wang" and "Wen Wang") are ACCEPTED as one researcher by the deterministic same-work rule.
- **D2:** the same pair is also ACCEPTED by the probabilistic score.

I first read the six existing Hadoop adversarial suites. They already cover split layouts, entities, Hadoop Unicode keys, Hadoop DOI and ORCID join keys, level-0 common-name blocks and giant-team counts. The new suites extend those gaps rather than repeating them.

```text
STATUS: COMPLETE (tests delivered; 6 tests fail and expose production defects, reported below)
OWNER: test-engineer
WORK ORDER: Phase 11, step 1, chunk A of 4 (adversarial testing, data plane; categories 1, 2, 3, 4, 5, 6, 9)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\ErKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\xml\TruncatedDblpXmlSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\unicode\ErUnicodeConfusableSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\doi\DuplicateConflictingDoiSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\names\CommonNameReorderedAuthorSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\blocking\BoundedBlockingSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\edges\UnresolvedConflictingEndpointSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\teams\LargeTeamPairExpansionSpec.scala
FILES MODIFIED: none
COMMANDS RUN:
  sbt "contractTests/Test/compile" (success)
  sbt "contractTests/testOnly scholarchain.tests.adversarial.*" (first run: 54 passed / 7 failed. One failure was my own bug: it fed a raw ORCID spelling into AuthorMention, which the core contract does not allow. I fixed the test.)
  sbt "contractTests/Test/scalafmt" "contractTests/Test/scalafmtCheck" "contractTests/testOnly scholarchain.tests.adversarial.*" (format success; 55/6)
  sbt "contractTests/test" (378 run: 372 passed / 6 failed)
  sbt check (exit 1; log at C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\3aacb820-973f-4444-9ba0-8602f8243f3c\scratchpad\check.log)
  git status --short -- ':!tests' (empty)
TEST RESULTS:
  New adversarial suites (contractTests testOnly scholarchain.tests.adversarial.*): 7 suites, 61 tests, 55 passed, 6 failed, 0 canceled, 0 ignored, 0 pending.
    TruncatedDblpXmlSpec 9 tests: 8 passed, 1 failed (R-XML-T3) -> hadoop-engineer
    ErUnicodeConfusableSpec 11 tests: 10 passed, 1 failed (R-ERU-2) -> entity-resolution-engineer
    DuplicateConflictingDoiSpec 10 tests: 9 passed, 1 failed (R-DOI-5) -> domain-engineer
    CommonNameReorderedAuthorSpec 10 tests: 7 passed, 3 failed (R-CN-ER-4 x3) -> entity-resolution-engineer
    BoundedBlockingSpec 5/5 passed; UnresolvedConflictingEndpointSpec 11/11 passed; LargeTeamPairExpansionSpec 5/5 passed
  contractTests/test (whole suite): 33 suites, 378 run, 372 passed, 6 failed, 0 canceled, 0 ignored, 0 pending.
  sbt check summary lines as printed. Module output was interleaved, so I can only name the owner of the last two:
    256 passed/0 failed/1 canceled; 753/0/0; 171/0/0; 127/0/0; 753/0/0; 423/0/0;
    108/0/27 canceled; 35/0/102 canceled (Hadoop runtime tests are canceled on Windows, for example PipelineSpec J07/J08);
    0 run/34 canceled across 6 suites (this matches tests/spark-fixtures, canceled on Windows);
    contractTests 372 passed/6 failed. "build policy: OK". scalafmt checks passed.
  Failing tests (all expose production defects):
    R-XML-T3 '</article >' and '</article\n>' (well-formed end tags) close the record -> hadoop-engineer
    R-ERU-2 a capital-initial run is expanded the same way in fullwidth or math letters -> entity-resolution-engineer
    R-DOI-5 invisible or non-ASCII space noise never yields a third, distinct DOI -> domain-engineer
    R-CN-ER-4 with context, 'Wei Wang' is never merged with 'Wen Wang' of a reordered list -> entity-resolution-engineer
    R-CN-ER-4 without context, 'Wei Wang' is never merged with coauthor 'Wen Wang' -> entity-resolution-engineer
    R-CN-ER-4 with context, different-slot coauthors of one paper are not ACCEPTED -> entity-resolution-engineer
VALIDATION RESULTS: scalafmtCheck passed for contractTests. No production edit (git status clean outside tests/). No test is skipped, pending or ignored. No live AWS: no test under tests/ is tagged RequiresAws, and the build excludes that tag anyway.
ASSUMPTIONS:
  - J08 expand and the J05/J06 reducers need Hadoop StageSettings (a Hadoop Path). The contractTests classpath does not include them. I reproduced those steps from their documented pure parts instead: PairExpansion, MentionPairCandidate.canonical with Wire.validate, and Blocking keys with the configured bound.
  - J06 features come from the production hadoop Features.mention and Features.work. Block members are built the way IdentifierJobs.mentionContexts and BlockingKeyJob.member build them.
  - Bounds and thresholds are read from modules/hadoop/conf/local-bounded.xml and the shipped er-policy-v1, never restated in the tests.
RISKS: see RESIDUAL RISKS below
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none for this work order. The defects are routed below.
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: owners fix D1 to D5, then test-engineer reruns contractTests/testOnly scholarchain.tests.adversarial.* and sbt check; code-reviewer reviews.
```

### COVERAGE (new suites are under `tests/contracts/.../tests/adversarial/`, pre-existing ones under `tests/hadoop/` and `tests/storage/`)

| Cat | New tests | Pre-existing tests |
|---|---|---|
| 1 Malformed/truncated DBLP XML | TruncatedDblpXmlSpec: R-XML-T1 (every byte prefix of a record is rejected; cut inside a 4-byte UTF-8 character; mismatched end tag; stray end tag and garbage; nested record and duplicate fields), R-XML-T2 (dump cut at every byte; two-way splits of a truncated dump), R-XML-T3 (well-formed `</article >`; **fails**), R-XML-T4 (CDATA or comment containing `</article>` never gives a partial accept) | AdversarialXmlSpec R-XML-1/2/3 (split layouts, entities, unclosed and oversize records, malformed list, CDATA in the parser) |
| 2 Unicode/confusables | ErUnicodeConfusableSpec: R-ERU-1 (NFC vs NFD names and titles, idempotence), R-ERU-2 (fullwidth and math letters; capital-initial run **fails**), R-ERU-3 (Cyrillic and Greek look-alikes in names, titles, markup and entities, DOIs), R-ERU-4 (invisible and bidi characters), R-ERU-5 (ER keys equal core Hadoop keys); BoundedBlockingSpec R-BLK-5 | AdversarialUnicodeSpec R-UNI-1/2/3 (Hadoop normalizers) |
| 3 Duplicate/conflicting DOI | DuplicateConflictingDoiSpec: R-DOI-1 (spellings in core, Hadoop and ER; cross-source ACCEPTED), R-DOI-2 (different DOIs give CONFLICT with or without context; same DOI with different arXiv gives CONFLICT), R-DOI-3 (context and J06 flags contradict; inconsistent flags), R-DOI-4 (invalid DOI is audited and is no evidence), R-DOI-5 (invisible-character noise **fails**; dblp `<ee>` links), R-DOI-6 (duplicate copies of one work ID never union their DOIs) | AdversarialDuplicateIdSpec R-DUP-1/2/3 |
| 4 Common names / reordered lists | CommonNameReorderedAuthorSpec: R-CN-ER-1 (name order and suffix variants), R-CN-ER-4 (reordered list with context **fails**; no context **fails**; control case passes), R-CN-ER-5 (J01 positions follow the source; name pairs do not depend on author order) | AdversarialCommonNameSpec R-CN-1/2/3 |
| 5 Very large blocks | BoundedBlockingSpec: R-BLK-1 (keys per member are bounded), R-BLK-2 (oversize set is exact; expandable pairs bounded; no member lost), R-BLK-3 (every work key oversize is a visible loss), R-BLK-4 (no separator forging), R-BLK-5 | AdversarialCommonNameSpec R-CN-1/2/3 |
| 6 Unresolved/conflicting endpoints | UnresolvedConflictingEndpointSpec: R-EDGE-1 (ORCID conflict beats the same-slot rule; conflict from J06 flags only), R-EDGE-2 (ORCID spellings agree; invalid ORCID is audited), R-EDGE-3 (endpoints missing from context, name-only), R-EDGE-4 (mention-ID endpoints, self pair, reversed pair, forged edge ID refused), R-EDGE-5 (pair IDs vs positions and work), R-EDGE-6 (tampered decision record) | storage/NeptuneEdgeValidationSpec R-NEP-END/EV/ID; spark-fixtures CollaborationFixtureSpec "identity: only ACCEPTED links merge..." and AdversarialFixtureSpec (both canceled on Windows) |
| 9 Large teams + common-name resolution | LargeTeamPairExpansionSpec R-LT-1..5 (all n(n-1)/2 pairs valid up to the 500 cap, about 124,750 pairs; degree n-1; reordered, gapped or repeated team refused; duplicate positions refused; bounds); CommonNameReorderedAuthorSpec R-CN-ER-2 (name-only never ACCEPTED), R-CN-ER-3 (homonym split), R-CN-ER-4 (different-slot coauthors **fails**), R-CN-ER-6 (two "Wei Wang" on one paper are never an ER candidate) | AdversarialGiantTeamSpec R-GT-1/2/3 |

### DEFECTS

**D1. Deterministic rule merges different same-family coauthors.**
- Owner: entity-resolution-engineer. Severity: major.
- Location: `modules/entity-resolution/src/main/scala/scholarchain/er/policy/DecisionEngine.scala:133-154`. Line 141 only checks first-initial compatibility. The no-context branch (149-152) never checks position.
- Input with context: DBLP `conf/adv/Twins21` authors [Wei Wang, Wen Wang, Li Chen], 2021. OpenAlex `W7000000003` has the same title and year, reordered as [Wen Wang, Wei Wang, Li Chen]. The candidate is DBLP position 1 against OpenAlex position 1.
- Input without context: the same paper in the same order, DBLP Wei (position 1) against OpenAlex Wen (position 2). The J06 features are coauthorJaccard 1.0, firstInitialEqual 1, nameJaroWinkler 0.933.
- Expected: not ACCEPTED, because the given names "wei" and "wen" are both full and differ.
- Actual: `ACCEPTED path=deterministic-bibliographic conf=0.97 rules=...deterministic.same-work-same-author`, both with context and without.

**D2. Probabilistic score accepts different-slot coauthors of one paper.**
- Owner: entity-resolution-engineer. Severity: major.
- Location: `DecisionEngine.scala:271` (threshold mapping) and the weights in `er-policy-v1.conf`.
- Input: DBLP Wei (position 1) against OpenAlex Wen (position 2), same paper, same order, with context.
- Expected: not ACCEPTED.
- Actual: `ACCEPTED path=probabilistic conf=0.9648 rules=...threshold.accept`.
- Expected downstream impact (inferred from the docs, not run, because Spark tests are canceled on Windows): with D1 and D2, the Wei and Wen mentions form one ACCEPTED cluster with no non-ACCEPTED decision inside it. J06 skips same-work pairs and core refuses same-work candidates, so Spark's documented contradiction check cannot fire. The two people would be merged and their coauthor edge would disappear.

**D3. Capital-initial expansion runs before Unicode compatibility folding.**
- Owner: entity-resolution-engineer. Severity: minor.
- Location: `modules/entity-resolution/src/main/scala/scholarchain/er/normalization/ErNormalization.scala:164,170-174`, applied at 195 on cleaned text (185). The `[A-Z]{2,3}` match happens before the core NFKC key folding.
- Input: "ＪＲ Smith", "𝐉𝐑 Smith", "ＪＲ Ｓｍｉｔｈ".
- Expected: key "j r smith", initials "jr" (what "JR Smith" gives).
- Actual: key "jr smith", initials "j".

**D4. DOI normalization accepts invisible and non-ASCII spaces.**
- Owner: domain-engineer. Severity: minor-major. It breaks "two spellings of one identifier meet in one reducer".
- Location: `modules/core/src/main/scala/scholarchain/core/StableIds.scala:295-316`. `WorkId.normalize` uses `String.trim`, which only strips characters up to U+0020, and `noControlChars` (line 238) only checks ISO control characters. `Identifiers.doi` and `ErNormalization.doi` inherit this.
- Input: "10.0000/adv.no\u200Bise", "10.0000/adv.noi\u00ADse", "10.0000/adv.noise\u00A0", the same with \u2009 and \u3000.
- Expected: Left (refused) or "10.0000/adv.noise".
- Actual: Right with the U+200B, U+00AD, U+00A0, U+2009 or U+3000 kept, which makes a distinct DOI. (The leading-BOM case did not fail.)

**D5. Well-formed end tag with whitespace is not recognized.**
- Owner: hadoop-engineer. Severity: minor (the dblp dump never emits this form).
- Location: `modules/hadoop/src/main/scala/scholarchain/hadoop/dblp/DblpRecordScanner.scala:270`. Only the exact `</name>` closes a record.
- Input: an article ending `</article >` or `</article\n>`, followed by a valid article.
- Expected: Complete, Complete. The StAX parser itself accepts the record.
- Actual: `(80,Unclosed),(191,Complete)`, so J01 rejects a well-formed record as UNCLOSED_RECORD.

### RESIDUAL RISKS
- **Hadoop runtime paths are not exercised.** The J05 reducer cap and its `oversize-blocks/` output, J06's refusal of oversize blocks, the J08 counters and `oversize-teams/`, J01 strict decoding of invalid UTF-8, and J09 conflict rejects all need the Hadoop runtime. It is not on the contractTests classpath, and the module's own runtime tests are canceled on Windows. Wiring Hadoop runtime into tests would need build-engineer.
- **Spark identity resolution is not exercised.** The final "only ACCEPTED merges" step is Scala 2.12 and is covered only by tests/spark-fixtures, which canceled all 34 tests on Windows. No Spark run backs the D2 impact statement.
- **A decision's outcome is not protected by the record.** Flipping a MatchDecision from CONFLICT to ACCEPTED keeps the record valid, because the decision ID binds source, target, policy and run but not the outcome. Integrity depends on provenance and storage controls.
- **Duplicate work IDs depend on input order.** `EntityContext.build` keeps the first copy of a work ID, so the result depends on input order (ResolveCandidates sorts its files). R-DOI-6 only checks that DOIs are never unioned.
- **Some well-formed records are silently lost.** A record whose CDATA or comment contains its own closing tag is rejected, not accepted in part (R-XML-T4 only checks safety). The documented known limit covers CDATA and comments between records only, not inside them.

---

## 2. test-engineer, step 1, chunk B (categories 7, 8)

## Phase 11, chunk B (Spark graph analytics): test-engineer report

I added 25 adversarial tests in 7 new suites under `tests/spark-fixtures/src/test/scala/scholarchain/tests/adversarial/`. I changed no production code, no `build.sbt`, and none of chunk A's files. In the WSL mirror, `sparkFixtureTests/test` gives **58 passed, 1 failed, 0 canceled (59 total)**. The 1 failure is a new production defect, described under DEFECTS below. On Windows, `sbt check` fails, and only because of chunk A's 6 defect-exposing tests, as you expected. No other failure appeared.

### DEFECTS
**D-B1 (owner: spark-engineer, severity minor/major, human to decide):**
- **Where:** `modules/spark/src/main/scala/scholarchain/spark/jobs/CollaborationPipeline.scala:454-457`.
- **Cause:** the check `if (erRunIds != Vector(erSummaryRunId)) throw ...` treats a decision table with zero rows as a mismatch.
- **Failing input:**
  - a valid ER `_reports/summary.json` (runId and policyVersion);
  - `decisions/kind=mention/outcome=ACCEPTED/part-00000.jsonl` present but empty (an ER run in which no block held two mentions);
  - an otherwise valid J09 export.
- **Expected:** the run proceeds and every mention becomes a singleton researcher (3 researchers), as it does for an empty pair table.
- **Actual:** `java.lang.IllegalStateException: decisions carry run IDs , ER summary says run:v1:dfe44be4…`, so the whole Spark stage aborts on legitimately empty ER output.
- **Test:** `EmptyPairInputPipelineSpec` "R-EMPTY-E2E: zero ER decisions (an empty decision table) is a valid input". I left it failing.
- **Note:** the same pattern at lines 450-453 (`hadoopRunIds`) would also reject a completely empty Hadoop export. I did not test that case, because refusing an empty export may be intended. If spark-engineer decides "zero ER decisions must fail closed", the human should record that decision, and the test changes only through a new work order.

### COVERAGE (all of these ran in WSL; on Windows all 59 cancel by design)

| Cat | Requirement | Suite / test | New/pre-existing | WSL result |
|---|---|---|---|---|
| 7 | many components, isolated researchers, empty configured window, summary (null fraction, valid JSON) | EmptyDisconnectedGraphSpec "R-EMPTY: 30 components with 10 isolated researchers, and an empty window" | new | pass |
| 7 | empty pair table with single-author works: zero-valued stats (P, C, T, A, M, M works, W), singletons, UNREACHABLE | EmptyDisconnectedGraphSpec "...single-author works gives zero-valued stats" | new | pass |
| 7 | empty pair table under multi-author works: WEIGHTED_DEGREE_NE_TOTAL violation is reported, no invented edge | EmptyDisconnectedGraphSpec "...is reported, not invented" | new | pass |
| 7 | empty pair input end to end through jobs 1 to 11: summary, dangling counts 0, empty window | EmptyPairInputPipelineSpec "...runs jobs 1 to 11 and reports zero edges" | new | pass |
| 7 | all 4 load manifests decode as core LoadManifest; empty tables have 0 rows, no files, schema kept; listed files exist; RunManifest valid | EmptyPairInputPipelineSpec "every load manifest is a valid core LoadManifest..." | new | pass |
| 7 | zero-valued stats rows exist on disk; no phantom edge partition | EmptyPairInputPipelineSpec "stats rows ... zero-valued, not missing" | new | pass |
| 7 | zero ER decisions | EmptyPairInputPipelineSpec "zero ER decisions..." | new | **FAIL (D-B1)** |
| 7 | edge-free window; fully empty graph; edge to a non-researcher | AdversarialFixtureSpec (3 tests) | pre-existing | pass |
| 8 degree | replayed, reversed, and literal self pairs; unmapped mention; missing work; year mismatch; no year; C_r vs W_r; exact counters | DegreeHostilePairsSpec (3 tests) | new | pass |
| 8 degree | merge-induced self pair, duplicates across works, P/C/T/A/M/W | CollaborationFixtureSpec (job 2 and job 3 tests) | pre-existing | pass |
| 8 components | 30 components, singletons, windows independent | EmptyDisconnectedGraphSpec test 1; ComponentsFixtureSpec (4 tests) | new + pre-existing | pass |
| 8 paths | 6-way grid ties with exact count and lexicographic minimum; depth bound 4 vs 3; UNREACHABLE; exact grid estimate (mean 2.0, effective diameter 3, max 4) | PathTiesEvidenceSpec (3 tests) | new | pass |
| 8 paths | hop evidence = real job 2 core CoauthorEdgeId, weights, representative works | PathTiesEvidenceSpec "hop evidence names the job 2 edges..." | new | pass |
| 8 paths | diamond tie, depth bound, unreachable, endpoint not in window, hops | PathsFixtureSpec (5 tests) | pre-existing | pass |
| 8 bridges | cycle has no cross edges; star across 4 communities (P=0.75); articulation vertex between two triangles (P=0.5); isolated researcher P null; duplicate edge row flagged | BridgeMeasureKnownGraphSpec (4 tests, communities assigned by hand) | new | pass |
| 8 bridges | bridge edge between two K4 communities; tie case | CommunitiesFixtureSpec (7 tests) | pre-existing | pass |
| 8 k-core | K4 plus path tail (3/3/3/3, 1/1/1); vertex of degree 3 with coreness 2; C6 = 2-core; K3,3 = 3-core; duplicate, reversed, self-loop and weighted rows ignored | KCoreKnownGraphSpec (4 tests) | new | pass |
| 8 k-core | path, triangle plus pendant, K5, two K4 plus bridge, star | CorenessFixtureSpec (5 tests) | pre-existing | pass |
| 6 (Spark side) | transitive CONFLICT (a1~a2~a3, a1/a3 CONFLICT), CONFLICT in the opposite direction, ACCEPTED decision naming an unknown mention: no merge, edges/C/W, components, A1->D UNREACHABLE | ConflictEndpointGraphSpec (3 tests) | new | pass |
| 6 | single REJECTED/UNRESOLVED/CONFLICT pairs do not merge | CollaborationFixtureSpec identity test | pre-existing | pass |

### RESIDUAL RISKS
- **"Bridges" means something different here.** The system computes only community-relative bridge measures (job 7). There is no graph-theoretic bridge-edge or articulation-point output. My bridge tests pin how job 7 behaves on those structures, so coverage of the spec's "bridge" depends on that reading. That is a spec-interpretation question for the human or spark-engineer.
- **Job 7 counts edge rows, not distinct neighbours.** A duplicate edge row inflates k_i. This is caught only by `BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS`, which my test confirms.
- **Job 3 does the same.** `distinctCoauthorCount` is also a row count, so it relies on job 2 keeping edges unique (covered).
- **Some cases are untested:**
  - a completely empty Hadoop export (lines 450-453 would throw);
  - a component whose diameter is beyond the iteration bound (the module covers this);
  - path-count saturation at 2^50;
  - communities on a single cycle (label propagation does not give a value I could derive by hand).
- **Spark runtime tests run only in WSL.** On Windows, `sbt check` cancels all 59 fixture tests, so `.claude/.last-test-run` never reflects them.

### Report contract
```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 11, step 1, chunk B of 4 (adversarial testing, Spark graph analytics; spec lines 1660-1747; categories 7 and 8 plus the Spark side of category 6)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\AdversarialChain.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\empty\EmptyDisconnectedGraphSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\empty\EmptyPairInputPipelineSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\identity\ConflictEndpointGraphSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\knowngraph\BridgeMeasureKnownGraphSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\knowngraph\DegreeHostilePairsSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\knowngraph\KCoreKnownGraphSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\tests\adversarial\knowngraph\PathTiesEvidenceSpec.scala
FILES MODIFIED: none (chunk A files untouched; git status -- ':!tests' is empty)
COMMANDS RUN:
  bash scripts/wsl-sync.sh (3 times, each ended "==> [wsl-sync] DONE rc=0")
  WSL: sbt -batch "sparkFixtureTests/test" (baseline: 34 passed / 0 failed)
  Windows: sbt -batch "sparkFixtureTests/Test/scalafmt" "sparkFixtureTests/Test/compile" (success; only my 7 new files reformatted)
  WSL: sbt -batch "sparkFixtureTests/testOnly scholarchain.tests.adversarial.*" (25 run: 24 passed, 1 failed)
  WSL: sbt -batch "sparkFixtureTests/test" (final)
  Windows: sbt -batch check (exit 1)
TEST RESULTS:
  WSL sparkFixtureTests (final): 59 run, 13 suites, 58 passed / 1 failed / 0 canceled.
    Failing: EmptyPairInputPipelineSpec "R-EMPTY-E2E: zero ER decisions (an empty decision table) is a valid input" -> spark-engineer (D-B1)
  Windows sbt check: build policy OK, scalafmt check success, Test/compile success. Module test runs as observed: 127/0/0, 171/0/0, 753/0/0, 256/0/1 canceled, 753/0/0, 423/0/0, 108/0/27 canceled, 35/0/102 canceled (all 0 failed).
    sparkFixtureTests: 0 passed / 0 failed / 59 canceled (Windows by design).
    contractTests: 378 run, 372 passed / 6 failed / 0 canceled. The 6 failures are chunk A's only:
      R-ERU-2 (ErUnicodeConfusableSpec), R-CN-ER-4 x3 (CommonNameReorderedAuthorSpec), R-XML-T3 (TruncatedDblpXmlSpec), R-DOI-5 (DuplicateConflictingDoiSpec).
    No other failure. markTestRun did not run because the tests failed.
VALIDATION RESULTS: no production edits; only new Scala 2.12 files under tests/spark-fixtures; build.sbt unchanged; no AWS calls; no RequiresAws tests run.
ASSUMPTIONS:
  - The bridge category is read as job 7's community-relative measures. Job 7 is fed communities assigned by hand so the values can be derived by hand.
  - An ER run with zero decisions is a legitimate input (basis of D-B1).
  - All fixture data is synthetic and contains no secrets.
RISKS: see RESIDUAL RISKS above.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none for this work order. Defect D-B1 is to be routed to spark-engineer.
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: the orchestrator routes D-B1 to spark-engineer; after a fix, test-engineer reruns sparkFixtureTests in WSL; code-reviewer reviews the chunk B diff.
```

---

## 3. test-engineer, step 1, chunk C (categories 10-17)

STATUS: BLOCKED-ON

I added 7 adversarial suites for categories 10-17 (65 tests): 64 pass and 1 fails because it exposes a real storage defect. `sbt check` failed, exit 1, on that test plus the 6 known chunk A failures and nothing else. So the gate is not green, the marker `.claude/.last-test-run` was not updated, and the fix belongs to storage-engineer. Nothing outside `tests/**` changed.

```text
STATUS: BLOCKED-ON
OWNER: test-engineer
WORK ORDER: Phase 11, step 1, chunk C of 4: adversarial testing, storage and RAG, categories 10-17 (spec docs/course/spec.md lines 1660-1747)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\RagAdversarialKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\metadata\MissingMetadataSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\injection\ChunkInjectionSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\llm\LlmMalformedOutputSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\claims\UnsupportedClaimSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\neptune\NeptuneTimeoutSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\dynamodb\ConditionalConflictSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\vectors\VectorFailureSpec.scala
FILES MODIFIED: none. No chunk A or chunk B file was touched: scalafmtCheck flagged only my 8 new files, and contractTests/Test/scalafmt reformatted exactly those 8.
COMMANDS RUN:
  sbt "contractTests/Test/compile"   (success)
  sbt "contractTests/testOnly scholarchain.tests.adversarial.*"   (exit 1)
  sbt "contractTests/Test/scalafmt" "contractTests/Test/scalafmtCheck"   (success after formatting)
  sbt "contractTests/test"   (exit 1)
  sbt check   (exit 1)
  git status --short -- ':!tests'   (empty)
TEST RESULTS:
  - contractTests/testOnly scholarchain.tests.adversarial.*: 14 suites, 119 passed, 7 failed, 0 canceled.
    New suites (passed/failed):
      MissingMetadataSpec 16/0
      ChunkInjectionSpec 5/0
      LlmMalformedOutputSpec 10/0
      UnsupportedClaimSpec 13/0
      NeptuneTimeoutSpec 9/0
      ConditionalConflictSpec 6/0
      VectorFailureSpec 5/1
    Failing tests:
      R-ADV11-DUPHIT (new; storage-engineer)
      the 6 known chunk A tests: R-CN-ER-4 (3 tests), R-DOI-5, R-ERU-2, R-XML-T3
  - contractTests/test: 40 suites, 436 passed, 7 failed (the same 7), 0 canceled.
  - sbt check: format check, compile, and every module suite passed with 0 failures:
      127 passed; 753 passed (twice); 171; 256 + 1 canceled; 423; 108 + 27 canceled; 35 + 102 canceled.
    contractTests: 436 passed, 7 failed (the same 7).
    sparkFixtureTests: 0 passed, 0 failed, 59 canceled. They cancel by design on Windows (no winutils), so chunk B's known failure does not run here.
    Exit 1; the marker was not updated.
  - RequiresAws suites were not run (no approved profile this phase): TitanEmbeddingIntegrationSpec, DynamoDbItemStoreIntegrationSpec, NeptuneIntegrationSpec, S3ObjectStoreIntegrationSpec, S3VectorsIntegrationSpec (all in modules/storage).
VALIDATION RESULTS: scalafmtCheck passes on tests/contracts. git status shows only the two untracked test directories.
ASSUMPTIONS:
  - S3 Vectors never returns one vector key twice in a single query result, so a repeated key is a malformed result. The contract lists only size and metadata checks; I read it as fail-closed.
  - A display name made only of invisible characters may either be refused or rendered with no name line. The test accepts both; both are non-inventing.
RISKS: see RESIDUAL RISKS below.
MANUAL ACTION REQUIRED: run `sbt -batch sparkFixtureTests/test` on WSL/Linux to execute the Spark fixtures (chunk B).
BLOCKED-ON OWNER: storage-engineer (R-ADV11-DUPHIT). The 6 chunk A defects stay with the owners named in the chunk A report.
BLOCKED-ON EVIDENCE: see DEFECTS.
NEXT GATE: storage-engineer fixes the defect and runs its gate; test-engineer reruns the adversarial suites and sbt check; then code-reviewer.
```

**COVERAGE**

| Cat | New tests (this chunk) | Pre-existing |
|---|---|---|
| 10 Missing metadata | MissingMetadataSpec, 16 tests:<br>• R-ADV10-PROFILE ×3: no name refused; untitled works get no invented title; invisible name gives no name line<br>• R-ADV10-WORK ×6: no venue; abstract with no source, a disallowed source, or blank text is not chunked; a control case that chunks; no title refused<br>• R-ADV10-INST ×2: no name refused; no source dataset or topics invented<br>• R-ADV10-COMM ×1: members without labels get no invented names<br>• R-ADV10-ANS ×4: INSUFFICIENT_*_EVIDENCE abstention; candidates without identity evidence never become claims; withoutBundle wording; missing text sent as JSON null | rag DocumentTemplatesSpec (work without abstract), ChunkingSpec, EvidenceBuilderAgentSpec (gaps), CollaborationMetricsAgentSpec (absent value is not zero) |
| 11 Duplicate keys, stale models | VectorFailureSpec:<br>• R-ADV11-STALE: an older-model vector is never overwritten during a faulty reload<br>• R-ADV11-DUPHIT: **FAILS** | DuplicateVectorKeySpec, KeyTextIntegritySpec R-P8-KEY-3, PointerIntegritySpec R-P8-MV-1, SemanticContextAgentSpec |
| 12 Prompt injection | ChunkInjectionSpec, 5 tests:<br>• R-ADV12-CHUNK ×3: injected abstract chunks are canonical and inert; an ID in an abstract never becomes a filter or fact; rendering is deterministic<br>• R-ADV12-PROMPT: a hostile title cannot close or reopen the synthesis data section<br>• R-ADV12-RETRY: hostile model text is never echoed into the retry prompt | HostileTextSpec R-P8-HOS-1, rag PromptInjectionSpec, PlannerInjectionSpec, EvidenceInjectionSpec, PipelineInjectionSpec, AdjudicatorSpec (injection) |
| 13 Malformed JSON, fabricated IDs | LlmMalformedOutputSpec, 10 tests:<br>• R-ADV13-ER-JSON ×2: 17 hostile shapes, e.g. escaped duplicate key, nulls, 1e999, BOM, case-variant ID<br>• R-ADV13-ER-CALL ×3: throwing client, null text, poisoned cache, cache entry from another model version<br>• R-ADV13-DRAFT ×2: 24 hostile drafts<br>• R-ADV13-CALL ×2: retries stop at the bound<br>• R-ADV13-FAB: fabricated evidence ID gives CITATION_NOT_IN_BUNDLE | AdjudicatorSpec strict schema, PlannerModelOutputSpec, AnswerSynthesisSpec |
| 14 Unsupported claims | UnsupportedClaimSpec, 13 tests:<br>• R-ADV14-SRC ×2: TEXT_CHUNK refused as deterministic evidence; text-only metric never verifies<br>• R-ADV14-CITE ×4: NO_CITATION, SUPPORT_NOT_CITED / NOT_IN_EVIDENCE, CONFLICTING, wrong window or researcher<br>• R-ADV14-TEXT ×5: uncovered numbers, superlatives, unbound IDs, descriptive claims at most partial, unsafe text<br>• R-ADV14-COMPOSE ×2: removed claim text hidden and NO_GROUNDED_CLAIM; verified claims shown from assertions only | ClaimVerificationSpec, ClaimTextBindingSpec, AnswerComposerSpec, MetricsNotFromSimilaritySpec |
| 15 Neptune timeout | NeptuneTimeoutSpec, 9 tests:<br>• R-ADV15-NOPARTIAL ×4: a depth-2 hang or store error is never "no path"; control case; the answer shows the timeout gap<br>• R-ADV15-BOUND ×2: interrupt-ignoring hang is bounded; late result dropped<br>• R-ADV15-SATURATION: typed and fast while saturated, then recovers<br>• R-ADV15-TYPED ×2: exceptions are typed errors; caller's interrupt flag kept<br>• R-ADV15-NORETRY is asserted inside the depth-2 hang test | NeptuneCollaborationReadsSpec / DynamoDbCollaborationReadsSpec / GraphExplorationSpec timeouts, PathFinderAgentSpec, CollaborationMetricsAgentSpec |
| 16 DynamoDB conditional conflict | ConditionalConflictSpec, 6 tests:<br>• R-ADV16-RACE ×2: 8 concurrent writers per key give 1 Created + 7 Conflict, or 1 Created + 7 Unchanged<br>• R-ADV16-ANSWER: concurrent answer attach gives 1 Updated + 1 Conflict<br>• R-ADV16-READBACK ×2: vanished or unreadable item gives a StoreFailure reject, never an overwrite<br>• R-ADV16-LEDGER: two sessions at the same instant keep all events | ConditionalWriteSpec, IdempotentReloadSpec, BrokenFakeSelfCheckSpec, AuditStageSpec, QueryAuditTableSpec |
| 17 S3 Vectors throttling / transient | VectorFailureSpec, 4 tests:<br>• R-ADV17-LOST: lost PutVectors response replays with no duplicate and no loss<br>• R-ADV17-RETRY: bounded exponential backoff<br>• R-ADV17-GET: throttled GetVectors means no blind write and no text written<br>• R-ADV17-TEXT: throttled text PUT means no vector without its text, then the rerun heals | StoreFailureSpec R-FAIL-PARTIAL / R-FAIL-EXHAUST, EmbeddingLedgerSpec R-P8-LED-2/3, KeyTextIntegritySpec R-P8-KEY-5 |

**DEFECTS**

1. **R-ADV11-DUPHIT** (owner: storage-engineer, minor)
   - **Where:** `modules/storage/src/main/scala/scholarchain/storage/vectors/BoundedVectorQuery.scala:104-131`. It checks `raw.size <= topK` and the metadata, but never checks key uniqueness.
   - **Input:** a search result with hits `[k0, k0, k1]` for topK 5, all with valid metadata (test at `VectorFailureSpec.scala:198`).
   - **Expected:** `MalformedResult`, or distinct keys.
   - **Actual:** `Right` with 3 hits, and `vk-v1-1983f0ab…` returned twice.
   - **Impact:** the hits pass straight through `SemanticContextBuilder.build` (`modules/rag/.../context/SemanticContext.scala:201`). One vector then becomes two context items: it uses up `context.max-items` and is counted twice.

2. **Chunk A's 6 known failures** are unchanged and untouched: R-CN-ER-4 (3 tests), R-DOI-5, R-ERU-2, R-XML-T3.

**RESIDUAL RISKS**

- **Spark fixtures:** they cannot run on Windows (59 canceled), so chunk B's results here are unverified.
- **AWS integration:** no live S3 Vectors, Neptune, or DynamoDB behaviour was tested. Throttling classification and real conditional-check semantics are only checked against my fakes; the AWS-tagged integration specs were not run.
- **RunLedgerTable:** its no-overwrite guarantee depends on a random session ID. Two instances given the same session ID at the same instant would silently overwrite each other's events. Production always uses `newSessionId()`, so this is not filed as a defect.
- **Trust flags from Spark:** the renderer trusts Spark's `untrustedText` flag. An `abstract` fact mis-flagged as trusted would become a store fact, with its text JSON-escaped and never embedded. There is no name-based guard.
- **Descriptive claims:** claims without assertions are shown with the model's wording, labelled "Partially supported". The verifier cannot judge their meaning; this is by design and should be reviewed.
- **Live LLM client:** only the deterministic fakes were exercised.
- **Threads in timeout tests:** `ReadDeadline` saturation leaves the hung thread busy until it is released; my tests release it in `finally` blocks.

---

## 4. test-engineer, step 1, chunk D (categories 18-21)

## Phase 11, chunk D (categories 18 to 21): test-engineer report

I added 63 adversarial tests in 6 new suites (plus 3 helper files) under `tests/contracts/.../adversarial/{api,redaction,config}/`. 56 pass and 7 fail. Each of the 7 exposes a production defect and is left failing. No production file changed: `git status --short -- ':!tests'` is empty.

`sbt check` did not pass. Its first run stopped in the storage module tests on a timing-sensitive test that passes when run alone. The second run reached the contract stage and failed on exactly 14 tests: the 7 known ones plus my 7 new ones.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 11, step 1, chunk D of 4 (categories 18 to 21; spec docs/course/spec.md lines 1660-1747)
FILES CREATED (all under C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\):
  api\ApiKit.scala                    (harness: real ApiApplication and ResilientGuard over scripted ports, log capture)
  api\PipelineKit.scala               (real rag CollaborationAnswerPipeline over synthetic fixtures, main-scope classes only)
  api\IdempotencyReplaySpec.scala     (13 tests)
  api\WorkflowReplaySpec.scala        (4 tests)
  api\AuthAndMalformedSpec.scala      (15 tests)
  api\DownstreamTimeoutSpec.scala     (9 tests)
  redaction\LogRedactionSpec.scala    (7 tests)
  config\ConfigSweep.scala            (helper: tries each key removed, blank, whitespace, and __UNSET__)
  config\ConfigOmissionSpec.scala     (15 tests)
FILES MODIFIED: none (chunk A to C suites untouched; scalafmt was run only on the 9 new files)
COMMANDS RUN:
  sbt "contractTests/Test/compile"                                          success
  sbt "contractTests/Test/scalafmtOnly <9 new files>"; contractTests/Test/scalafmtCheck   success
  sbt "contractTests/testOnly scholarchain.tests.adversarial.*"             exit 1 (3 runs after the harness fix, same result each time)
  sbt "contractTests/test"                                                  exit 1
  sbt check (run 1)                                                         exit 1, stopped at storage module tests
  sbt "storage/testOnly scholarchain.storage.serving.NeptuneCollaborationReadsSpec" x3   10/0 each time
  sbt check (run 2)                                                         exit 1, contract stage, the 14 expected failures
  No RequiresAws test was run. None exist in tests/contracts; the storage module's are excluded by tag.
TEST RESULTS (observed):
  adversarial.* filter: 189 run, 175 passed, 14 failed, 0 canceled; 20 suites
  contractTests/test: 506 run, 492 passed, 14 failed, 0 canceled/ignored; 46 suites
  New suites (passed/failed/skipped):
    IdempotencyReplaySpec 13/0/0
    WorkflowReplaySpec 4/0/0
    AuthAndMalformedSpec 15/0/0
    DownstreamTimeoutSpec 9/0/0
    LogRedactionSpec 6/1/0
    ConfigOmissionSpec 9/6/0
  The 14 contract failures are the 7 known ones (R-CN-ER-4 x3, R-DOI-5, R-ERU-2, R-XML-T3, R-ADV11-DUPHIT) plus the 7 new ones:
    R-ADV20-CONF: a secret pasted into auth.key-env-var is not echoed      service-engineer
    R-ADV21-API-RANGE x2                                                   service-engineer
    R-ADV21-ER (er-policy)                                                 entity-resolution-engineer
    R-ADV21-ER (er-adjudication)                                           entity-resolution-engineer
    R-ADV21-ER-PROV                                                        entity-resolution-engineer
    R-ADV21-ER (evaluation)                                                entity-resolution-engineer
  sbt check run 2, observed module stages: 753/0, 171/0, 127/0, 753/0, 256/0 (1 canceled), storage 423/0, 108/0 (27 canceled), 35/0 (102 canceled).
  sbtFixtureTests in run 2: 0 passed, 59 canceled. They cancel on Windows by design (winutils), so the known Spark fixture failure cannot appear here.
  sbt check run 1 (other unexpected failure): storage NeptuneCollaborationReadsSpec "a slow graph read is a Timeout naming the template in flight" failed with
    Left(Timeout("shortestPaths",50)) instead of Left(Timeout("shortestPaths/shortest-paths-d1",50))
    (modules/storage/src/test/.../NeptuneCollaborationReadsSpec.scala:291). It passed 3 of 3 times alone.
    It is timing-sensitive under full-build load: the 50 ms deadline can fire before the in-flight template is recorded,
    so the production Timeout label depends on scheduling. Owner: storage-engineer.
VALIDATION RESULTS: git status --short -- ':!tests' is empty. Formatting check passes for the new files.
ASSUMPTIONS:
  - The course deployment has one API key with no per-route scopes. ErrorCode.Forbidden exists but nothing uses it.
    "Wrong scope" is pinned as: every /v1 route needs the key and only /healthz and /readyz are open. "Expired" is tested as a rotated key.
  - QueryAudit storing the raw question (via QueryPlan) is by design: no redaction policy exists in docs or code.
    Category 20 audit checks therefore cover headers, keys, Idempotency-Key, prompt template text, and reasoning fields, not the question.
  - Documented optional keys are excluded from the sweep: every ingestion pricing key, and run-directory blank or __UNSET__
    (removing run-directory is still checked).
  - Hadoop JobSettings could not be loaded from contractTests: hadoop-common is Provided scope and is not on its classpath.
RISKS: see the residual risks list below.
MANUAL ACTION REQUIRED: route the defects below to their owners. Decide whether the storage timing test needs hardening (storage-engineer).
BLOCKED-ON OWNER: none for this work order. Fixes go to service-engineer and entity-resolution-engineer.
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: owners fix; test-engineer reruns contractTests/testOnly scholarchain.tests.adversarial.*; code-reviewer
```

### Coverage, categories 18 to 21

| Category | New tests (this chunk) | Already covering it (not duplicated) |
|---|---|---|
| **18 Replay and idempotency** | **IdempotencyReplaySpec:**<br>- SYNC replay returns an identical body, marked replayed, with one workflow run<br>- whitespace and key order do not change the fingerprint<br>- same key with any of 6 changed fields is 409 IDEMPOTENCY_KEY_REUSED, no job left behind<br>- 16 concurrent identical requests: one job, one run<br>- 12 concurrent different bodies: one 202 and 11 409s<br>- concurrent SYNC replays wait for the one run<br>- a key refused with 429 keeps no record and the retry runs as an original<br>- a full idempotency registry gives 429 with no job<br>- replaying a failed job returns its error and never reruns<br>- the key is free again after retention<br>- a colliding query ID never overwrites a job<br>- repeated Jobs API reads are byte-identical<br>- Idempotency-Key on GET is ignored<br>**WorkflowReplaySpec** (real pipeline):<br>- replaying a run with the same session and query ID writes no new bundle, session, or audit<br>- a replay with another question never overwrites the first audit<br>- an API keyed replay writes nothing durable | services QueryApiSpec (async replay, 409 reuse, malformed key), RequiredBehaviorSpec "idempotent repeated request"; storage IdempotentReloadSpec (R-IDEM-*); EmbeddingLedgerSpec; ConditionalConflictSpec (R-ADV16) |
| **19 Auth, malformed bodies, timeouts** | **AuthAndMalformedSpec:**<br>- 12 hostile credentials on all 7 routes, with no downstream call<br>- key in the query string or body never authenticates<br>- rotated key refused<br>- path tricks (`..`, `//`, `%2e`, trailing slash)<br>- route and scope model pinned<br>- health and readiness bodies leak no config or store detail<br>- 29 hostile bodies, including a nesting bomb, `__proto__`, CRLF in sessionId, and timeoutMillis 1e300<br>- every problem field listed at once<br>- invalid UTF-8<br>- 9 Content-Type variants<br>- exact body bound (bytes, checked before parsing, after auth)<br>- question length counted in code points<br>- hostile Idempotency-Key headers<br>- 21 unbounded or overflowing graph parameters refused without a port call<br>- unknown parameters and malformed IDs refused without a lookup<br>**DownstreamTimeoutSpec** (each with a bounded latency):<br>- hung graph, hung evidence store, hung SYNC workflow (504 with job ID), request timeoutMillis shortens the wait<br>- every port throwing a canary message gives a typed 502 without it<br>- 4 store error classes with no message leakage<br>- circuit opens with Retry-After and no call<br>- concurrent calls into a hung store stay bounded and typed | services HttpBehaviorSpec, QueryApiSpec, GraphApiSpec, ResilienceSpec, OpsApiSpec, EvidenceApiSpec, ExplainApiSpec |
| **20 Logging redaction** | **LogRedactionSpec:**<br>- 14 canaries in headers, bodies, paths, and query strings never logged or echoed<br>- secret ARN, access-key-shaped ID, and password in downstream failure messages never logged<br>- no stack frames in logs<br>- settings and key objects never render the key<br>- startup errors never echo the key value<br>- **FAIL:** a key pasted into auth.key-env-var is echoed<br>- audits, bundles, sessions, and the explain body hold no headers, keys, prompt text, or reasoning fields | HttpBehaviorSpec "no secrets ... in the logs"; ApiSettingsSpec; IngestSmokeSpec; EmbeddingLedgerSpec R-P8-LED-4 |
| **21 Configuration omissions** | **ConfigOmissionSpec:**<br>- core: every key blank, whitespace, or __UNSET__ in the environment fails at that key<br>- core: typed keys refuse bad values<br>- scholarchain.api: full sweep<br>- API key environment variable missing or blank<br>- **FAIL:** API retention range (x2)<br>- ingestion startup file (storage-loader, rag, ingestion sections)<br>- storage-loader: full sweep<br>- rag: full sweep<br>- rag.agents: full sweep<br>- **FAIL:** er-policy sweep<br>- **FAIL:** er-adjudication sweep (config plus prompt load, as at startup)<br>- **FAIL:** ER-PROV<br>- **FAIL:** evaluation (review-queue passes) | core ConfigLoaderSpec (missing keys, placeholders); ApiSettingsSpec; ConfigurationSpec; Repair01Spec; OpsApiSpec; ResilienceSpec |

### Defects (each failing test stays in place)

1. **Retention values that overflow at run time** (service-engineer, Major, though it needs an extreme operator value)
   - **Where:** `modules/services/src/main/scala/scholarchain/services/api/ApiSettings.scala:313` and `:320` accept `jobs.retention-seconds` and `idempotency.retention-seconds` up to Long.MaxValue. `modules/services/.../api/jobs/Jobs.scala:147` and `:102` then call `plusSeconds(retentionSeconds)`, which overflows.
   - **Input:** retention-seconds = 9223372036854775807.
   - **Expected:** refused at startup with the key named.
   - **Actual:** it loads. Every keyed replay then returns 500 INTERNAL (request 2). With the job registry full, the next admission also returns 500 (request 4).
   - **Tests:** both R-ADV21-API-RANGE tests.
2. **Pasted secret echoed in a startup error** (service-engineer, Minor)
   - **Where:** `ApiSettings.scala:273` puts the `auth.key-env-var` value into the error text.
   - **Input:** the key itself pasted into that field, e.g. `sk-live-adv-canary-0123...`.
   - **Expected:** an error that names the key without echoing the value.
   - **Actual:** "'sk-live-adv-canary-...' is not an environment variable name", so the secret lands in the startup log.
   - **Test:** R-ADV20-CONF.
3. **ER policy version checks skip blank values** (entity-resolution-engineer, Minor)
   - **Where:** `modules/entity-resolution/.../policy/ErPolicy.scala:156-158`. `expect` only checks when the value is non-empty.
   - **Input:** `er-policy.{policy,rules,feature}-version = ""`.
   - **Actual:** accepted, so the file-to-code version guard is silently off.
4. **Blank adjudication versions are carried into the loaded config** (entity-resolution-engineer, Major, provenance invariant)
   - **Where:** `.../adjudication/AdjudicationConfig.scala:60-64`. Same skip-if-blank, and the blank value is returned and kept.
   - **Input:** `adjudication-version = ""` or `policy-version = ""`.
   - **Actual:** loads with `adjudicationVersion=''` or `policyVersion=''`, so adjudication records would have no version.
   - The four schema, selection, and cache-key version keys also accept blank.
   - **Tests:** R-ADV21-ER (er-adjudication) and R-ADV21-ER-PROV.
5. **Evaluation version accepts unset values** (entity-resolution-engineer, Minor)
   - **Where:** `.../evaluation/Evaluation.scala:38`.
   - **Input:** `evaluation.evaluation-version` blank, whitespace, or `__UNSET__`.
   - **Actual:** accepted, so evaluation reports can carry `__UNSET__` as their version.

**Not a confirmed defect:** the storage timing test above (load-dependent Timeout label, storage-engineer).

### Residual risks
- **No authorization model:** there is no per-route scope and no tenant isolation. Anyone with the key can read any evidence, explanation, or job (spec threat "cross-tenant or unauthorized evidence access").
- **Caller input echoed in errors:** an unknown `edgeTypes` token is echoed back in the 422 details (`GraphService` edge-type check). It is the caller's own input and JSON-encoded, but it is reflected.
- **Duplicate JSON keys:** a body like `{"question":"a","question":"b"}` is accepted and the last value wins. This is not tested as a defect because no policy exists.
- **Core string values are not validated:** buckets, region, endpoint, and model IDs accept any non-blank text, such as `arn:...` or `not-a-region`.
- **Untested surfaces:** Hadoop JobSettings omissions are not reachable from contractTests (Provided scope). Spark settings are Scala 2.12, so they are outside this suite.
- **Replay state is per task:** idempotency and job registries live in process memory, so a replay that lands on a different ECS task, or arrives after a restart, starts a new run. These tests cover one process only.
- **Possible flakiness:** the timeout tests use 100 to 300 ms deadlines with 1.2 to 1.8 s latency bounds. They passed in 4 parallel runs but could flake on a much slower host.
- **Log-capture side effect:** while capturing, the redaction suite raises the `scholarchain` logger to DEBUG, which makes parallel suites noisier on stderr. Results are not affected.
