# Phase 9: review report

The `code-reviewer` final report for the one independent Phase 9 review, verbatim. Verdict REQUEST_CHANGES with three major findings and one minor one, all owned by rag-engineer. The findings were repaired and re-reviewed with verdict APPROVE; the repair report and the re-review are in `repair-01.md`.

Review scope given by the orchestrator:
- The whole uncommitted working tree against HEAD `7daafc3`: about 105 changed or untracked paths, without `target/` build output. They span `modules/core` (16), `modules/hadoop` (6), `modules/spark` (15), `modules/storage` (31), `modules/rag` (26), `prompts` (6), `tests/contracts` (1), `infra/terraform/modules/serving-tables` and `infra/runs` (3), and `scripts/lib/pipeline-common.sh` (1).
- `docs/agent-runs/phase-08/human-gate.md` was excluded (the human's own edit).
- Checked against the Phase 9 gate (spec lines 1484 to 1575), the benchmark requirement (spec line 465) and the evaluation gate (spec lines 2130 to 2140).
- The human decisions H1, H2 and 1 to 9 were listed as accepted and not to be raised as findings. Decision 7 was given as options A plus C, the residual PutItem overwrite risk accepted.

The reviewer could not run git, so it reviewed the current file contents, not a diff.

Orchestrator note on finding 3 (formatting), outside the verbatim report: before routing, the orchestrator checked file times. `PlanProposal.scala` was last modified at 00:19 on 2026-11-12, before the passing `sbt check` at 16:16 the same day, whose scalafmt check passed. The finding was routed as disputed. In repair-01, rag-engineer showed `sbt fmt` and a forced single-file `scalafmtOnly` left the file byte-identical, so scalafmt 3.9.4 accepts it and there is no build gap.

---

## code-reviewer final report (verbatim)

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
