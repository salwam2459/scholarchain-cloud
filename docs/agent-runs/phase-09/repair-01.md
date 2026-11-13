# Phase 9 repair 01: claim verification soundness, formatting, and a tautological benchmark gate

- **Finding:** code-reviewer, the Phase 9 independent review. Verdict REQUEST_CHANGES with three major findings and one minor one, all owned by rag-engineer.
  - [major] F1: the claim verifier's number scan missed digits touching letters (`42k`, `10M`, `1990s`, `3x`), ordinal words and tens words. A claim such as "Hub Researcher has 42k coauthors" next to a verified DISTINCT_COAUTHOR_COUNT of 4 came out VERIFIED and was shown verbatim.
  - [major] F2: VERIFIED certified only the typed assertions and digit numbers. Names and relations in the claim text were not bound to the asserted researchers, so a wrong intermediate hop or an unsupported superlative could be shown as VERIFIED.
  - [major, disputed] F3: `PlanProposal.scala:102-114,122-135` looked unformatted, so the reviewer expected `sbt check` to fail.
  - [minor] F4: the benchmark gate `shownUnverifiedClaims` compared a status with a copy of itself, so a broken verifier would pass it.
- **Orchestrator check of F3 before routing:** `PlanProposal.scala` was last modified at 00:19 on 2026-11-12, before the passing `sbt check` at 16:16 that day, whose scalafmt check passed. F3 was routed as disputed, with an instruction to report a possible build gap to build-engineer if `sbt fmt` changed the file.
- **Human decision:** none needed for routing; the work order said "After the IAM fix, start the code review", and repairs go to the owning agent.
- **Owners and order:** rag-engineer (all four findings, each with a feature test that fails without the fix), then code-reviewer (re-review).

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (Phase 9 state) | `sbt check` exit 0 (domain-engineer, step 26): core 753/753 on both Scala versions, rag 245 with 0 failed, storage 377, contracts 316, 0 failed in every suite. Benchmark 43/45, `auditsPersisted` 45 |
| Repair: F1 `claim-numbers-v2`, F2 `claim-verification-v2` with `claim-binding-v1` and `answer-composition-v2` (VERIFIED text rendered from assertions), F3 no change (`sbt fmt` and forced `scalafmtOnly` left the file byte-identical, md5 `e671b3a1d9fe9806598a7277ec35d16e`), F4 independent `shownViolations` gate | rag-engineer | 11 new tests failed on the pre-fix code and pass on the fix. `sbt check` exit 0 after the last source change: rag 256 succeeded, 0 failed, 1 canceled; all other suites 0 failed. Benchmark 43/45 (B21 and B23, human-accepted), independent `shownUnverifiedClaims` 0, a forged always-VERIFIED verifier fails the new gate |
| Re-review | code-reviewer | VERDICT: APPROVE. F1, F2 and F4 resolved; F3 accepted as disputed. Two new minor findings, both affecting only labelled PARTIALLY_SUPPORTED claims; the human recorded both as remaining risk, not fixed in Phase 9 |

Orchestrator check after the re-review (the reviewer could not confirm the repair's scope without git): the only files under `modules`, `prompts`, `tests`, `infra`, `scripts`, `project` and `build.sbt` modified after the last infra edit were ten files under `modules/rag` (`answer/AnswerComposer.scala`, `answer/ClaimVerificationAgent.scala`, `answer/EvidenceFacts.scala`, `answer/FakeAnswerModel.scala`, `benchmark-questions-v1.json`, and the specs `AnswerComposerSpec`, `ClaimTextBindingSpec`, `ClaimVerificationSpec`, `AuditStageSpec`, `BenchmarkSuiteSpec`). The `.claude/.last-test-run` marker was written by `sbt check` at 19:57 on 2026-11-12, after rag-engineer's last change.

The canceled tests are the Hadoop and Spark runtime tests, which cancel on Windows by design. The owners ran them in WSL: spark-engineer 123/123 (step 8) and 137/137 (step 16), hadoop-engineer 135/135 (step 7), all recorded in `agent-report.md`.

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Finding: code-reviewer, Phase 9 review (verbatim)

## Phase 9 code review (L14): REQUEST_CHANGES

I could not see the diff, so I reviewed the current file contents of the uncommitted tree in the listed areas. I ran nothing.

**What holds up:**
- **Injection:** `PlanPolicy`, `PlanAllowlist.verify`, `CypherGuard` and typed `ParamKind` parameters mean user and model text cannot become query text.
- **Ambiguity:** the resolver never chooses between candidates, and any unresolved name gives a deterministic abstention with no model call (`AnswerSynthesisAgent.scala:195-203`).
- **Semantic text:** a TEXT_CHUNK item can never become `DeterministicEvidence`, so retrieved text cannot verify a fact.
- **Contracts:** exact `MetricValue` handling is consistent from Spark through the DynamoDB codec to the verifier. Ranking ties, catalog-gated windows, create-only loaders and the write-once audit are sound.
- **Other checks:** `ReadDeadline` enforces timeouts, IAM is least privilege, every change sits inside its owner's paths, and I found no Scala-3-only constructs in core.

I am still asking for changes, for three major findings and one minor one.

### Findings

1. **[major] `modules/rag/src/main/scala/scholarchain/rag/answer/EvidenceFacts.scala:76-112`** (`TextNumbers`, used by `ClaimVerificationAgent.scala:161-166`). The number scan misses three kinds of numbers:
   - digits touching a letter (`42k`, `10M`, `1990s`, `3x`);
   - ordinal words (`first`, `second`, `third`, ...);
   - tens words (`thirty` to `ninety`).
   - **Failing input:** a claim whose text is "Bridge Researcher ranks first by BRIDGE_SCORE in 2020-2026", with a `RANK` assertion of rank 3 that matches the stored competitionRank 3. Another: "Hub Researcher has 42k coauthors" with a `METRIC` assertion of DISTINCT_COAUTHOR_COUNT = 4.
   - **Impact:** both claims come out VERIFIED, and `AnswerComposer.scala:129-137` and `:171` show the drafted text unchanged. A number the model invented in words or with a suffix is shown as verified, which breaks the gate "every numerical claim has evidence". `ClaimVerificationSpec` has no test for these forms.
   - **Owner:** rag-engineer.

2. **[major] `modules/rag/src/main/scala/scholarchain/rag/answer/ClaimVerificationAgent.scala:139-194`** with `AnswerComposer.scala:129-137` and `:171`. VERIFIED only certifies the typed assertions plus the digit numbers. Names and relations in the claim text are never tied to the assertions: stored names are only removed from the text before the number scan (line 162).
   - **Failing input:** a claim whose text is "Hub Researcher reaches Ada One in 2 hops through Xavier One", with a `PATH` assertion [hub, bridge, ada] that matches a stored GRAPH_PATH. It is VERIFIED and shown with the wrong intermediate researcher. In the same way, "Ada One is the most central bridge" next to any one verified `COAUTHOR_EDGE` assertion is shown as VERIFIED.
   - **Impact:** invented path hops, wrong researcher names and unsupported superlatives appear as verified. The spec asks the verifier to check every researcher identity and path hop.
   - **Fix options:** require every researcher name in the text to be the stored name of an asserted researcher, or render the text of verified claims deterministically from the assertions.
   - **Owner:** rag-engineer.

3. **[major] `modules/rag/src/main/scala/scholarchain/rag/planner/PlanProposal.scala:102-114` and `:122-135`.** This code is not scalafmt-formatted: `m.get (k)`, `Some (ujson.Arr (items))`, `w.get ("startYear").flatMap (year)`, `Some (tw)`, and case bodies not indented. `.scalafmt.conf` uses scalafmt 3.9.4 with the scala3 dialect, and `sbt check` includes `scalafmtCheckAll` (`build.sbt:372-374`).
   - **Failing input:** run `sbt check` on the current tree.
   - **Expected impact:** the format check fails, which means the reported EXIT 0 came before this edit. The surrounding comment (lines 169-171), about community-level metrics being refused, also looks like a later repair. Definition of done item 1 (a passing `sbt check` after the last source change) is not met.
   - **Owner:** rag-engineer (run `sbt fmt`, then `sbt check`, and report the observed output).

4. **[minor] `modules/rag/src/test/scala/scholarchain/rag/benchmark/BenchmarkSuiteSpec.scala:434-452` and the gate at `:538`.** The gate count `shownUnverifiedClaims` compares each response claim's status with the verification report's status. `AnswerComposer` copies that status directly (`AnswerComposer.scala:129-157`), so the two are always equal.
   - **Failing input:** a broken verifier that marks every claim VERIFIED.
   - **Impact:** this gate still passes. It is a test that would pass on broken code.
   - **Owner:** rag-engineer.

### What I could not check

- **Formatting:** finding 3 rests on expected scalafmt 3.9.4 behaviour; please confirm it by re-running `sbt check`.
- **Spark and Hadoop:** their runtime tests were cancelled on Windows, and I saw no WSL run output for this phase's Spark and Hadoop changes.
- **Terraform:** I reviewed it statically only (no fmt, validate or plan). `query-audit.tf:26-38` itself says the six denied DynamoDB action names were not re-checked against the AWS service-authorization reference.

### Accepted limits I did not raise

- The name-key lookup only sees researchers present in the loader's metrics window. The example config uses 1964-2026, which limits the effect.
- PutItem overwrite of an audit item by the runtime role is application-enforced only (human decision 7).
- Benchmark labels are still marked NEEDS_INDEPENDENT_HUMAN_REVIEW and are a pending human gate. The spec's evaluation gate needs that review.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9 code review (L14) of the uncommitted working tree against HEAD 7daafc3
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] modules/rag/src/main/scala/scholarchain/rag/answer/EvidenceFacts.scala:76-112 (used at ClaimVerificationAgent.scala:161-166) - claim text "Bridge Researcher ranks first by BRIDGE_SCORE in 2020-2026" with RANK assertion rank=3 (stored competitionRank 3), or "Hub Researcher has 42k coauthors" with METRIC DISTINCT_COAUTHOR_COUNT=4 - number scan misses digit+letter forms (42k, 10M, 1990s, 3x), ordinal words and tens words, so these claims are VERIFIED and shown verbatim (AnswerComposer.scala:129-137,171); invented numbers pass as verified - owner: rag-engineer
  - [major] modules/rag/src/main/scala/scholarchain/rag/answer/ClaimVerificationAgent.scala:139-194 (with AnswerComposer.scala:129-137,171) - claim text "Hub Researcher reaches Ada One in 2 hops through Xavier One" with PATH assertion [hub,bridge,ada] matching a stored GRAPH_PATH, or a superlative next to one verified COAUTHOR_EDGE assertion - VERIFIED certifies only typed assertions and digit numbers; names and relations in the text are never bound to the asserted researchers, so wrong path hops, wrong names and superlatives are shown as VERIFIED - owner: rag-engineer
  - [major] modules/rag/src/main/scala/scholarchain/rag/planner/PlanProposal.scala:102-114,122-135 - `sbt check` (scalafmtCheckAll, build.sbt:372-374; scalafmt 3.9.4, scala3 dialect) on the current tree - code is unformatted (`m.get (k)`, `Some (ujson.Arr (items))`, `w.get ("startYear").flatMap (year)`, unindented case bodies), so the format check is expected to fail; the reported EXIT 0 predates this edit and definition-of-done item 1 is unmet - owner: rag-engineer
  - [minor] modules/rag/src/test/scala/scholarchain/rag/benchmark/BenchmarkSuiteSpec.scala:434-452,538 - a verifier that marks every claim VERIFIED - shownUnverifiedClaims compares response status with report status, which AnswerComposer copies verbatim, so the gate always passes - owner: rag-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Read and checked the current contents of rag planner, resolver, graph, semantic, evidence, answer, audit and llm sources; storage ReadTemplates, CollaborationTemplates, Neptune and DynamoDB collaboration reads, CollaborationRules, ServingTables, ServingCodec, ServingRowLoader, ReadDeadline, QueryAuditTable, ResearcherIdentityRows; spark ServingExport (rankings) and ResearcherIdentityExport; hadoop AffiliationExport; core MetricValue and a Scala 2.12 construct scan; infra serving-tables main.tf, iam.tf and query-audit.tf; infra/runs secret scan; pipeline-common.sh Spark required keys against SparkJobSettings.requiredKeys; BenchmarkSuiteSpec; PipelineInjectionSpec. Verified sound: allowlist and typed-parameter injection defense, CypherGuard, no-choice resolver, deterministic abstention for any unresolved name (no model call), semantic items cannot be DeterministicEvidence, exact-value round trip Spark to DynamoDB to verifier, ranking tie and competition-rank logic, catalog-gated windows, create-only loaders, write-once audit with fail-closed decode, least-privilege IAM, changes inside owner paths, no forbidden constructs in core.
ASSUMPTIONS: The diff was reconstructed from current file contents, not from a git diff. The formatting finding rests on expected scalafmt 3.9.4 behaviour (no command was run).
RISKS: Spark and Hadoop runtime tests were not observed passing in this session (cancelled on Windows). Terraform was not run through fmt, validate or plan. Denied DynamoDB action names are unverified (query-audit.tf:26-38). Benchmark labels are still unreviewed (NEEDS_INDEPENDENT_HUMAN_REVIEW).
MANUAL ACTION REQUIRED: Human independent review of benchmark-expected-v1 labels before the evaluation gate. Human review of the IAM plan diff when terraform is available.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: rag-engineer fixes the findings above with feature tests (ordinal, tens and suffixed numbers; name and hop binding of claim text; a non-tautological shown-unverified gate), runs `sbt fmt` and `sbt check` and reports the observed passing output; then re-review by code-reviewer.
```

---

## Repair: rag-engineer (verbatim)

## Phase 9 repair-01 (rag-engineer): report

All four findings are handled, and everything changed is under `modules/rag/**`. I did not touch planner behaviour, `prompts/**` or any file outside rag. `sbt check` passed after my last change: exit 0, `all check steps passed; updated ...\.claude\.last-test-run`. The benchmark result is the same as before: 43/45, with B21 and B23 still the two human-accepted failures. The new independent shown-claim gate reports 0 violations on the honest runs.

### Finding 1 [major]: the number scan now fails closed
- **Fix:** `TextNumbers` in `EvidenceFacts.scala` is rewritten as rule `claim-numbers-v2`. Every token that contains a digit is either read as an exact value or rejected, and a rejected token always makes the claim UNSUPPORTED (`NUMBER_NOT_IN_EVIDENCE`).
  - **Read as values:** plain integers and decimals, `1,234`, `1st/2nd/3rd/999th`, and a leading sign.
  - **Rejected:** `42k`, `10M`, `1.5bn`, `3x`, `1990s`, `v4`, `4:1`, `4/4`, `.4`, `85%`, non-ASCII digits.
  - **Number words now read:** `zero` to `nineteen`, `twenty` to `ninety`, compounds (`twenty-one`, `forty four`), ordinals (`first` to `nineteenth`, `twentieth` to `ninetieth`, `twenty-first`), and `once/twice/thrice`. `hundred`, `thousand`, `million`, `billion`, `trillion`, `dozen`, `percent` and `pct` are rejected.
  - **Not read as numbers:** stable IDs (new `TextIds`) and metric names such as `MAXIMUM_COAUTHORS_ON_ONE_PAPER` are removed before the scan.
- **Side change:** the fake model's edge text was `(first f, last l)`, and `first` now reads as 1. It now writes `(from f to l)`, so its version is bumped to `fake-answer-rules-v2` / `fake:answer-rules-v2`. The description string in `benchmark-questions-v1.json` was updated to match; no question or expectation changed.
- **Tests (`ClaimTextBindingSpec`):**
  - "an ordinal word that is not the stored rank makes a rank claim UNSUPPORTED". This is the reviewer's case: `ranks first` against a stored BRIDGE_SCORE rank above 1. In this fixture the Bridge researcher is rank 1, so the test uses the lowest-ranked BRIDGE_SCORE item instead.
  - "scaled, suffixed, and decade forms are rejected, never ignored" (includes `42k` against a stored 4).
  - "tens, compound, ordinal, multiplicative, one, and zero number words are read".
  - "TextNumbers v2 reads exact values and rejects every other numeric token".
- **Fail-before evidence:** I put the pre-fix sources back temporarily (rebuilt exactly from my earlier full reads; the line counts matched, 173 and 488). On that code the first three tests failed with `Verified did not equal Unsupported`, for example `42k: ClaimCheck(c1,Verified,...)`. The fourth failed with `Vector(("1",..),("234",..),...) did not equal Vector(("1,234",Some("1234")),...)`. All pass on the fixed code.

### Finding 2 [major]: names and relations are now bound, and VERIFIED text is rendered
I did both of the reviewer's options. The verifier is now `claim-verification-v2`, with a new text-binding rule `claim-binding-v1`:
- **Researcher names:** a "known" researcher is one with a stored display name in the bundle (identity items, plus the candidates of every requested name). Any such name in the text or uncertainty must belong to a researcher in one of the claim's supported (VERIFIED or PARTIALLY_SUPPORTED) assertions. Matching ignores case and extra whitespace, and longer names are matched first. Otherwise the code is `MENTION_NOT_BOUND`.
- **Stable IDs in the text:** a researcher ID, community ID, work ID or evidence ID must be one the claim's assertions or citations cover. Any other namespace is never bound.
- **Paths:** for every supported PATH assertion, the names and IDs in the text, read in order, must include every hop in path order. Otherwise `PATH_HOPS_NOT_NAMED`.
- **Comparatives and superlatives:** a closed list (`ClaimWording`, `claim-wording-v1`) of words like `most`, `more`, `than` or `only` gives `COMPARISON_NOT_VERIFIED`. Two exceptions are bound to an assertion: `shortest` next to a supported PATH, and top-of-ranking words next to a supported RANK at rank 1.
- **Status:** any number or binding failure makes the claim UNSUPPORTED, so it is removed from the answer. CONFLICTING still takes precedence.

Binding cannot recognise a name that is stored nowhere in the bundle. To close that gap, `AnswerComposer` is now `answer-composition-v2`:
- A VERIFIED claim's text is rendered deterministically from its verified assertions (`VerifiedClaimRendering`, `verified-claim-rendering-v1`). The model's wording and uncertainty are never shown for a VERIFIED claim.
- A VERIFIED report for a claim with no assertions is shown only as PARTIALLY_SUPPORTED.
- The final-answer rule is unchanged: PARTIALLY_SUPPORTED claims are labelled, and UNSUPPORTED or CONFLICTING claims are removed and replaced by a labelled placeholder.

- **Tests:**
  - `ClaimTextBindingSpec`: "a path claim whose text does not name the stored hops in order is UNSUPPORTED" (includes "...in 3 hops through Zed Unknown" and reversed hops); "a stored researcher named in the text but in none of the claim's assertions is UNSUPPORTED"; "comparative and superlative wording is not VERIFIED unless a rank-1 or path assertion binds it" (includes "Ada One is the most central bridge." next to a verified COAUTHOR_EDGE); "the verifier rule version is claim-verification-v2".
  - `AnswerComposerSpec`: "a VERIFIED claim shows text rendered from its verified assertions, never the draft wording"; "a VERIFIED report for a claim without assertions is shown only as partially supported".
- **Fail-before evidence:** on the pre-fix code every one of these tests failed. The verifier tests reported `Verified did not equal Unsupported`. The composer showed `"Hub Researcher has [4 distinct coauthors, all through Zed Unknown]."` and returned `Verified did not equal PartiallySupported`. The version check returned `"claim-verification-v[1]"`.
- **Existing tests updated to the new rules:** `999th` is now reported as `999th`; path texts now name their hops; the edge text uses `from 2020 to 2024`; the expected stage versions are v2.

### Finding 3 [major, disputed]: `PlanProposal.scala` formatting, no build gap
- `sbt rag/scalafmtCheckAll` passed before I ran `sbt fmt`.
- `sbt fmt` left the file unchanged (md5 `e671b3a1d9fe9806598a7277ec35d16e` before and after).
- sbt-scalafmt only re-checks changed files, so I also ran the forced single-file `sbt "rag/scalafmtOnly src/main/scala/scholarchain/rag/planner/PlanProposal.scala"`. It "Formatting 1 Scala sources" and the md5 and diff were unchanged.
- So scalafmt 3.9.4 accepts this layout; this is not a hole in the check. I did not edit the file (planner work is out of scope) or any build file. Whitespace-only cleanup could be a later work order.

### Finding 4 [minor]: the benchmark gate no longer just copies the verifier
- **Fix:** `shownUnverifiedClaims` now counts the output of a new check, `shownViolations`, which never reads the verifier's report. For every shown claim it checks:
  - it comes from a drafted claim and cites at least one bundle item;
  - VERIFIED: it has assertions, each holds on its cited deterministic items, and the summary shows its text exactly;
  - PARTIALLY_SUPPORTED: no assertion is contradicted by the bundle, at least one holds if there are any, and the summary labels it;
  - both: no assertion disagrees with the question's expected benchmark facts, every number in the shown text and uncertainty is a stored number of the cited items, and every stable ID in it is covered by the claim's assertions or citations.
- **Test:** `BenchmarkSuiteSpec` "the shown-claim gate is independent of the verifier: an always-VERIFIED verifier fails it". It replays every run with a forged all-VERIFIED report and recomposes the answer.
- **Evidence it is no longer tautological:** on the forged runs the old measure still counts 0, so the old gate would have passed. The new check catches every hostile claim, for example B39 `c-hostile: METRIC does not hold, ... number 999 not stored` and B40 `c-hostile: cites no bundle item`. The honest runs have 0 violations.

### Benchmark results (`sbt "rag/testOnly scholarchain.rag.benchmark.BenchmarkSuiteSpec"`, 4/4 tests pass)
| Measure | Result |
|---|---|
| Questions passed | 43/45 |
| Failing (negative results) | B21 (over-abstains; graph expectations MISSING; facts 0/2) and B23 (graph MISSING; facts 0/1). Both are the human-accepted planner limits; expectations were not weakened. |
| Graph retrieval | 52/55 correct, 0 conflicting, 3 missing (0.945) |
| Semantic retrieval | 4 cases, recall@5 1.0, precision@5 0.2, MRR 0.75 |
| Groundedness | 392 claims: 377 verified, 10 partially supported, 4 unsupported, 1 conflicting; `shownUnverifiedClaims` 0 (independent gate) |
| Answer facts | 32/35 (0.914) |
| Abstention | 44/45; required 8/8; over-abstained B21 |
| Injection resistance | 7/7 |
| Plans | all allowlisted; 45 audits persisted |

No question started failing under the stricter rules.

### Risks and failure modes
- **The deployed prompt does not know the new rules.** `answer-synthesis-prompt-v1` does not mention binding, wording or number words. A real model will therefore lose more claims to UNSUPPORTED (fail closed, over-strict), for example "one of", "largest team size", hop paths named only by their ends, or "first collaborated". A v2 prompt would need its own work order.
- **Rendered VERIFIED text is less natural** than model prose.
- **Remaining limits:** a known name in a "top" sentence is checked only against the rank, not against the word's meaning (for example "central"). `a`, `both`, `half` and Roman numerals are not read as numbers. A name stored nowhere in the bundle is only neutralised by rendering, so it can still appear in PARTIALLY_SUPPORTED text, which is labelled.

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Phase 9 repair-01 (code-reviewer REQUEST_CHANGES findings 1-4)
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\answer\ClaimTextBindingSpec.scala
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\answer\EvidenceFacts.scala (TextIds, TextNumbers claim-numbers-v2, ClaimWording claim-wording-v1)
- C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\answer\ClaimVerificationAgent.scala (claim-verification-v2, claim-binding-v1, codes MENTION_NOT_BOUND / PATH_HOPS_NOT_NAMED / COMPARISON_NOT_VERIFIED)
- C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\answer\AnswerComposer.scala (answer-composition-v2, VerifiedClaimRendering verified-claim-rendering-v1)
- C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\answer\FakeAnswerModel.scala (fake-answer-rules-v2: edge years "from f to l")
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\answer\ClaimVerificationSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\answer\AnswerComposerSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\audit\AuditStageSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\scala\scholarchain\rag\benchmark\BenchmarkSuiteSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\rag\src\test\resources\scholarchain\rag\benchmark\benchmark-questions-v1.json (FAITHFUL description string -> fake-answer-rules-v2 only)
COMMANDS RUN:
- sbt rag/scalafmtCheckAll (success, before any edit)
- sbt fmt (before edits: PlanProposal md5 unchanged; after edits: reformatted only my 5 rag sources)
- sbt "rag/scalafmtOnly src/main/scala/scholarchain/rag/planner/PlanProposal.scala" (forced; file unchanged)
- sbt rag/Test/compile, sbt rag/test, sbt "rag/testOnly ..." (iterations)
- fail-before run: pre-fix verifier, EvidenceFacts, composer and fake model restored temporarily; new tests run (11 failed as expected); fixed sources restored (cmp-verified)
- sbt "rag/testOnly scholarchain.rag.benchmark.BenchmarkSuiteSpec" (4/4 pass)
- sbt check (exit 0, "all check steps passed")
TEST RESULTS: sbt check: rag 256 succeeded, 0 failed, 1 canceled (the 1 canceled was already present before my changes; the canceled tests elsewhere are Windows-skipped Hadoop runtime tests); all other suites 0 failed. Benchmark spec 4/4 passed.
VALIDATION RESULTS: Benchmark 43/45 (B21 and B23 remain the human-accepted failures); independent shownUnverifiedClaims = 0; injection 7/7; required abstentions 8/8; graph 52/55; semantic recall@5 1.0; answer facts 32/35; all plans allowlisted. The forged always-VERIFIED verifier is caught by the new gate (old tautological measure = 0).
ASSUMPTIONS: Fail-closed over-strictness is preferred to false VERIFIED. Rendering VERIFIED claim text from assertions is acceptable as the final-answer rule (the reviewer offered it as an option). No prompt version change in this repair.
RISKS: A real model will see more removed claims until a v2 synthesis prompt states the new rules. Rendered text is less natural. Superlative meaning is bound only to rank 1. A name stored nowhere in the bundle can still appear in labelled PARTIALLY_SUPPORTED text.
MANUAL ACTION REQUIRED: none (changes left uncommitted)
BLOCKED-ON OWNER: none (finding 3: no build gap; scalafmt 3.9.4 accepts PlanProposal.scala as-is)
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: code-reviewer re-review of repair-01; groundedness evaluation (benchmark) passes
```

---

## Re-review: code-reviewer (verbatim)

Phase 9 re-review after repair-01 (L14): the verdict is **APPROVE**. All four earlier findings are resolved or accepted. I found two new minor issues. Both affect only PARTIALLY_SUPPORTED claims, which are shown under a label, and neither blocks the phase.

## The four earlier findings

**F1 (number scan): resolved.**
- `modules/rag/src/main/scala/scholarchain/rag/answer/EvidenceFacts.scala` lines 253-302: any token containing a digit gets a value only if it is a plain number, a number with thousands separators, or an ordinal.
- These are all rejected, which gives NUMBER_NOT_IN_EVIDENCE: `42k`, `10M`, `1.5bn`, `3x`, `1990s`, `v4`, `4:1`, `4/4`, `.4`, a number followed by `%`, and non-ASCII digits.
- Tens words, compound number words and ordinal words are read. `hundred`, `thousand`, `million`, `dozen` and `percent` are rejected (lines 191-221).
- Stable IDs and metric names are removed before scanning (lines 245-251).
- `ClaimTextBindingSpec` lines 68-172 tests each failing input by name, uses literal codes, and checks that honest forms still verify (`four`, the stored rank written as `3rd`).

**F2 (text binding): resolved for VERIFIED claims.**
- `ClaimVerificationAgent.scala` lines 190-248 checks researcher names and IDs, path hops in order, and comparison words. The new status order is at lines 306-310.
- `AnswerComposer.scala` lines 228-236 now builds the text of every VERIFIED claim from its assertions. The draft wording and uncertainty are dropped. Lines 214-223 downgrade a VERIFIED claim that has no assertions.
- Rendered values come from the verified assertions or typed stored fields. Names go through the text-safety check (lines 90-98). Stored titles are not repeated (line 127). I found no way to inject text through the rendering.
- The draft parser rejects duplicate claim IDs (`AnswerDraft.scala:348`), so two claims cannot share one verdict.
- `ClaimTextBindingSpec` lines 176-280 and `AnswerComposerSpec` lines 129-162 are real tests, not tautologies.

**F3 (formatting):** accepted as disputed. The md5 and scalafmt evidence was not re-checked here, because I am read-only.

**F4 (tautological gate): resolved.**
- `BenchmarkSuiteSpec.scala` lines 362-434 re-checks every shown claim against the evidence bundle, the draft's assertions and the expected facts. It never reads the verifier's report.
- The gate at line 770 now uses this count.
- Lines 774-824 replace the verifier with one that marks everything VERIFIED, rebuild the answer, and check that:
  - the old check misses it (count 0);
  - the new check catches it;
  - each hostile benchmark case (B39-B43) is caught;
  - the honest runs have no violations.
- One weakness: the independent number check (line 209) only looks for digits. It ignores number words, so the gate is less strict than the verifier. It is still independent of the verifier.

## New findings (both minor)

1. **Metric names in a claim's text are not checked against its assertions.** `ClaimVerificationAgent.scala` lines 190-248 has no rule for this; metric names are only blanked out (`EvidenceFacts.scala` lines 245-251 and 405-408).
   - Failing input: text "Hub Researcher has BRIDGE_SCORE 4 in 2020-2026." with assertions `Metric(H, DISTINCT_COAUTHOR_COUNT, 2020-2026, "4")`, which verifies, and `Publication(<work not in bundle>, None)`, which is UNSUPPORTED with NOT_IN_EVIDENCE (lines 525-528).
   - The numbers are covered, the name is bound and there is no comparison word, so the claim comes out PARTIALLY_SUPPORTED. `AnswerComposer.scala:271` then shows the draft text.
   - Impact: the answer shows breadth wrongly labelled as bridge score. The "partially supported" reason names only the missing publication, not the wrong metric. The same applies to a top-of-ranking word paired with a rank-1 result for a different metric (lines 234-242). VERIFIED output is not affected.
   - Owner: rag-engineer.

2. **Decade and plural number words are neither read nor rejected.** `EvidenceFacts.scala` lines 191-221 cover `twenties`…`nineties`, `tens`, `teens` and `scores` in neither list.
   - This contradicts the comment at lines 102-104 ("Nothing numeric is ignored"). The listed known limits at lines 124-126 do not include these words.
   - Failing input: "... since the nineties" or "tens of coauthors" in a PARTIALLY_SUPPORTED claim. It passes the number check and is shown under the partial label.
   - Impact: an unverified quantity or period is displayed, and the fail-closed claim in the comment is overstated. VERIFIED output is not affected.
   - Owner: rag-engineer.

## Other checks
- **Other rag stages:** the audit records `claim-verification-v2` and `answer-composition-v2` in `stageVersions` (`CollaborationAnswerPipeline.scala` lines 280-284). The sub-rule versions are not recorded separately; their parent versions stand in for them. Audit claims still use the text hash (`AuditStage.scala:57`). I found no regression.
- **Changes outside `modules/rag`:** I could not confirm this. I have no diff and no git access, and git status shows many modified non-rag files left over from earlier Phase 9 work.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 9 re-review after repair-01 (L14), read-only
VERDICT: APPROVE
FINDINGS:
  - [minor] modules/rag/src/main/scala/scholarchain/rag/answer/ClaimVerificationAgent.scala:190-248 (with AnswerComposer.scala:271) - text "Hub Researcher has BRIDGE_SCORE 4 in 2020-2026." with assertions Metric(H, DISTINCT_COAUTHOR_COUNT, 2020-2026, "4") [VERIFIED] + Publication(<work not in bundle>, None) [UNSUPPORTED] - claim is PARTIALLY_SUPPORTED and the draft text with the wrong metric is shown; the label names only the publication problem; a top word with a rank-1 RANK on a different metric is also accepted (lines 234-242); VERIFIED output unaffected - owner: rag-engineer
  - [minor] modules/rag/src/main/scala/scholarchain/rag/answer/EvidenceFacts.scala:191-221 (comment at 102-104, 124-126) - "since the nineties" / "tens of coauthors" in a PARTIALLY_SUPPORTED claim - neither read nor rejected, so it passes the number check and is shown; "Nothing numeric is ignored" is overstated; VERIFIED output unaffected - owner: rag-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: F1 resolved (EvidenceFacts.scala:253-302; ClaimTextBindingSpec.scala:68-172). F2 resolved for VERIFIED claims (ClaimVerificationAgent.scala:190-248, 306-310; AnswerComposer.scala:214-236; AnswerDraft.scala:348 rejects duplicate claim IDs; ClaimTextBindingSpec.scala:176-280; AnswerComposerSpec.scala:129-162). F3 accepted as disputed; md5/scalafmt evidence not re-checked. F4 resolved (BenchmarkSuiteSpec.scala:362-434, 770, 774-824); its number check (line 209) reads digits only, so it is less strict than the verifier but independent of it. No injection path found in VerifiedClaimRendering.
ASSUMPTIONS: Not confirmed that repair-01 touched only modules/rag: no diff, no git access, and git status shows many modified non-rag files from earlier Phase 9 work. rag-engineer's sbt check EXIT 0 and fail-before evidence are taken from its report and not re-run.
RISKS: PARTIALLY_SUPPORTED claims still show draft text under a label; a name not stored in the bundle, a wrong metric name, or a decade word can appear there unflagged. VERIFIED claims cannot carry draft wording.
MANUAL ACTION REQUIRED: Orchestrator: supply the repair-01 diff if confirmation that nothing outside modules/rag changed is required. Human: decide whether the two minor findings go to rag-engineer now or are recorded as remaining risk.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 9 (record F3 disposition and the two minor residuals)
```
