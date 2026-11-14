# Phase 11 repair 02: lone UTF-16 surrogates and the Idempotency-Key fingerprint, then the full re-review

- **Finding:** D-SURR-1 [major], exposed by the test-engineer rerun at the end of `repair-01.md` (two R-ADV19-SURROGATE tests). The query parser accepted a question containing a lone UTF-16 surrogate. The fingerprint hashed its UTF-8 encoding, where each lone surrogate becomes '?', so two different questions under one Idempotency-Key replayed the same job (`QueryRequestParser.scala:110-118`, `:38-46`). Owner: service-engineer.
- **Owners and order:** service-engineer, then code-reviewer reread the complete uncommitted diff (step 5 of the repair loop).

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (end of repair 01) | contractTests 517 passed, 2 failed (both R-ADV19-SURROGATE) |
| D-SURR-1: strict and lossless UTF-16 handling for request fields, the fingerprint, the API key hash and the graph cursor | service-engineer | services 156/0, twice. The new spec failed 8 of 9 with the main-source change reverted. Adversarial 202/0. `sbt check` exit 0, marker updated by markTestRun |
| Re-review of the complete diff | code-reviewer | VERDICT: REQUEST_CHANGES with no critical or major finding. Every round-0 finding CLOSED except R8 (PARTIAL); R6 accepted residual. Eight new minor findings, N1 to N8, handled in `repair-03.md` |

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Repair: service-engineer, D-SURR-1 (verbatim)

D-SURR-1 is fixed. A string field with a lone surrogate now gets 400 INVALID_REQUEST naming the field, and the Idempotency-Key fingerprint no longer turns surrogates into '?'. Both R-ADV19-SURROGATE contract tests pass, and `sbt check` passed (exit 0) and updated `.claude/.last-test-run`. I touched only `modules/services/**`; nothing under `tests/**` changed.

**What changed**
- **Shared helper.** New `scholarchain.services.api.Utf16` with `unpairedSurrogateAt`, `isWellFormed`, `printable` (lone surrogate becomes U+FFFD, used only when echoing field names), `strictUtf8` and `strictDecode` (both fail instead of substituting) and `losslessBytes` (lone surrogates kept as their 3-byte form, which no strict UTF-8 decoder accepts).
- **`QueryRequestParser`.**
  - `$.question`, `$.sessionId` and `$.mode` each get 400 INVALID_REQUEST with the issue "must be well-formed Unicode (no unpaired UTF-16 surrogate)".
  - Unknown field and constraint names are echoed through `printable`.
  - `fingerprint` is now SHA-256 over the strict UTF-8 bytes, and throws `IllegalStateException` rather than substitute. A parsed command can never reach that branch.
  - For valid text the fingerprint bytes are unchanged, so existing key bindings still match.
  - The UTF-8 body decode now goes through `Utf16.strictDecode` and behaves as before.
- **`ApiRequest.apply(String body)`** in `Messages.scala`. This is the in-process constructor the module and contract tests use. It now uses `losslessBytes` instead of `getBytes(UTF_8)`. A raw lone surrogate in a body string now gives 400 INVALID_JSON instead of becoming '?'. That '?' collapse was what produced the q-1 replay in the finding's input 2.

**Sweep for the same lossy pattern** (`getBytes(UTF_8)` or lossy decode on untrusted text used for hashing, keys or comparison)
- **API key** (`ApiSettings.scala`): `ApiKey.sha256` now hashes `losslessBytes`, so `k\ud800`, `k\udbff` and `k?` no longer share a digest. A configured key that is not valid Unicode is a startup settings error; the value is not shown.
- **Graph cursor** (`GraphService.scala`): `NeighborCursor.decode` now decodes strictly, so invalid UTF-8 is no longer accepted as U+FFFD. A storage position containing a lone surrogate is refused.
- **Graph node ID** (`GraphService.scala`): a node ID that is not valid Unicode is 404, like any other malformed ID. This keeps the cursor binding hash lossless.
- **Idempotency-Key header**: already limited to `[A-Za-z0-9][A-Za-z0-9._:-]*`, so no change was needed.

**Not changed (in RISKS below):** query-string decoding with `URLDecoder` still swaps invalid percent-encoded UTF-8 for U+FFFD. Lone surrogates can't get in that way and nothing hashes those values. Response encoding also still uses `getBytes`, but that is server-built output.

**Feature test:** `Repair02SurrogateSpec`, 9 tests. With only my main-source changes reverted (the new `Utf16` helper kept), 8 of 9 failed. The one that passed is the unit test of `Utf16` itself, which is new code. After restoring the changes, all 9 pass.

```text
STATUS: COMPLETE
OWNER: service-engineer
WORK ORDER: Phase 11 repair loop, round 2, finding D-SURR-1 [major] (lone UTF-16 surrogates in request text; lossy Idempotency-Key fingerprint encoding)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\Utf16.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\Repair02SurrogateSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\query\QueryRequestParser.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\http\Messages.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\graph\GraphService.scala
COMMANDS RUN:
  sbt -batch fmt "services/test"  (first run: 153/156, 3 failures were mistakes in my new spec's string literals, fixed)
  sbt -batch fmt "services/test"  (156/156)
  sbt -batch "services/testOnly scholarchain.services.api.Repair02SurrogateSpec"  with my main-source changes temporarily reverted: 8 of 9 FAILED (the Utf16 unit test passed); changes then restored from a scratchpad backup
  sbt -batch "services/test"  (gate run 1)
  sbt -batch "services/test"  (gate run 2)
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*"
  sbt -batch check  (exit 0)
TEST RESULTS:
  services/test run 1: Total 156; succeeded 156, failed 0, canceled 0, ignored 0, pending 0
  services/test run 2: Total 156; succeeded 156, failed 0, canceled 0, ignored 0, pending 0
  contractTests adversarial.*: Total 202; Suites completed 21, aborted 0; succeeded 202, failed 0, canceled 0. Both R-ADV19-SURROGATE cases pass.
  sbt check: every test summary shows failed 0. The per-task summaries as printed:
    774 (+0 canceled), 185, 258 (1 canceled), 156, 774, 110 (27 canceled), 40 (108 canceled), 469, 0 (63 canceled), 519
  Several lines carry the same totals (774 twice, and 156 matches services/test), so they appear to be tasks reporting the same tests again, but the log does not say so.
  The canceled counts were all present before this change; I did not investigate them.
VALIDATION RESULTS:
  sbt check exit 0 with "[success] Total time: 69 s ... 11:01:09 PM".
  markTestRun updated .claude/.last-test-run: before 2026-11-13 16:01:26 (96 bytes), after 2026-11-13 23:01:09 (99 bytes).
  scalafmt (sbt fmt) applied; the check's format check passed.
ASSUMPTIONS:
  The query request is the only request body the services parse (one POST route; all other inputs are path, query string and headers).
  Fingerprints for valid input are unchanged ("sha256:" + hex of the same UTF-8 bytes as before), so existing registry bindings keep matching.
  An unpaired surrogate in mode or sessionId is reported with the surrogate-specific issue text (still 400 INVALID_REQUEST naming the field).
RISKS:
  QueryParams still uses URLDecoder, which replaces invalid percent-encoded UTF-8 with U+FFFD, so two different raw query strings can decode to the same value. Lone surrogates cannot enter this way and these values are not used as hash or idempotency keys. Not changed, to stay within scope.
  If a Repair02SurrogateSpec assertion ever fails, its message contains a lone surrogate, which made sbt's JUnit XML writer throw MalformedInputException during the reverted run. Passing runs are unaffected.
  scalafmt rewrites valid \uXXXX escapes in source into literal characters, so the spec builds JSON escapes from a runtime backslash to avoid this.
MANUAL ACTION REQUIRED: none (changes left uncommitted for the human).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the listed diff, then test-engineer rerun of R-ADV19-SURROGATE and the full adversarial suite, then the human gate.
```

---

## Re-review: code-reviewer (verbatim)

## Phase 11 repair loop, step 5: re-review of the full current diff

**Verdict: REQUEST_CHANGES.** No finding is critical or major. Every round-0 correctness, ID-versioning, CAS and IAM finding is closed. R8 is only partly closed: its fix replaced one unsupported claim with another. The destructive `cleanup.sh` also promises a Terraform-marker check that it does not perform on vector resources. Both are cheap to fix. The other minor findings can be accepted or deferred by the human.

Method: I read the files listed under VALIDATION RESULTS in full or in the changed sections. I had no git, so I could not diff against HEAD a3c4e62. Where a finding depends on "before vs after", I say so.

### Status of the round-0 findings

| Finding | Status | Evidence |
|---|---|---|
| R1 | CLOSED | `IdentityResolution.scala:245-253,302-306` adds `sameWorkConflicts` and `CLUSTER_SAME_SOURCE_WORK_MENTIONS`. The rule is versioned (`SparkJobSettings.scala:187` `spark-identity-cluster-v2`). No main code anywhere hardcodes the `-v1` identity string. The rag resolver fails closed on the new code (`ResearcherResolverAgent.scala:131-140`). |
| R2 | CLOSED | `MatchDecisionId.adjudicated` and `ofDecision` (`StableIds.scala:1160-1220`). The validator rejects a v1 adjudicated record (`Matching.scala:73-84`). The adjudicator emits v2 with the adjudicated ID (`Adjudicator.scala:360-388`). The EntityLinkCache supersedes rule keys on the policy-stage ID (`EntityLinkCacheTable.scala:61-92,201-203`). Spark ranks adjudicated first (`IdentityResolution.scala:172-185`). |
| R3 | CLOSED for the code | CAS claim, create and transition, lost-response handling and bounded rounds are correct (`ItemStoreJobRegistry.scala:83-122,173-299`). Services transitions are compare-and-set (`Jobs.scala:351-379`), cross-task polling is in `JobRunner.scala:202-219`, and orphan-binding adoption in `QueryService.scala:198-215`. The table and policy are in `job-registry.tf`. Residual risk: see N5. |
| R4 | CLOSED, with minor findings N1 and N2 | `cleanup.sh` is human-only, dry-run by default, and needs a SHA-bound config, account and Region, explicit names and a typed `/dev/tty` confirmation. It hardcodes no buckets or accounts. Mutations go through an allowlist (`cleanup.sh:426-438`), and the bucket is deleted only when nothing lies outside the named prefixes (`cleanup.sh:785-811`). |
| R5 | CLOSED | `iam.tf:46-59` adds an explicit Deny on the five ARNs. No serving path needs UpdateItem, DeleteItem or BatchWriteItem: ServingRowLoader uses conditional PutItem and GetItem, and the BatchWriteItem users (RunLedger) are on other tables. |
| R6 | Accepted residual (human decision) | Not re-reviewed. |
| R7 | CLOSED | Checked the retargeted assertions in `IdempotencyReplaySpec.scala:176-255`, `CrossTaskRegistrySpec.scala` and `ConfigOmissionSpec.scala:146-176`. They assert status, code, trace ID, absence of leaks, store contents and run counts. None is a non-null-only check. I could not re-derive the pre-repair assertion text without the diff. |
| R8 | **PARTIAL** | See N3. |
| D1 / D2 | CLOSED | Given-name guard (`DecisionEngine.scala:156-172,191,321-342`). Without context it fails closed on `firstTokenEqual = 0`. Band selection excludes these pairs (`Adjudicator.scala:75-95`). Policy `er-v2` / `er-rules-v2` is in `er-policy-v1.conf:24,39-40`. |
| D3 | CLOSED | Versioned as `er-normalization-v2`. |
| D4 | CLOSED | `IdentifierText` (`StableIds.scala:243-331`). dblp keys are only trimmed (`StableIds.scala:407-408,552-556`). It compiles on 2.12: no Scala 3-only constructs. |
| D5 | CLOSED | `DblpRecordScanner.scala:268-288` implements `</name S? >` correctly. |
| D-B1 | CLOSED | `CollaborationPipeline.scala:294-315,472-485`: an empty Hadoop export fails closed and zero ER decisions are allowed, per the human decision. |
| D-C1 | CLOSED | `BoundedVectorQuery.scala:107-123`: duplicate keys give MalformedResult. |
| D-D1 | CLOSED | `ApiSettings.scala:238,344-354`. |
| D-D2 | CLOSED | Key and env-var values are not echoed (`ApiSettings.scala:297,306-311`). Numeric range errors still echo numbers, which is harmless. |
| D-D3..D-D5 | CLOSED | Read the versioned config only. |
| D-SURR-1 | CLOSED | `Utf16.scala`: strict encode and decode. `losslessBytes` is injective because lone surrogates are never adjacent pairs. Used for the API key hash (`ApiSettings.scala:94`) and the cursor decode (`GraphService.scala:80-84`). |

### New findings (all verified in the files, all minor)

- **N1 – `cleanup.sh` does not check tags on vector resources, although its header says it does.**
  - Where: `scripts/cleanup.sh:13-16` (claim) against `cleanup.sh:586-638` (`discover_vectors`) and `cleanup.sh:815-850`.
  - The header says "a resource that carries any tag key listed in TERRAFORM_MARKER_TAG_KEYS is refused". Only the S3 bucket and the RunLedger table get the tag and marker checks.
  - Failing input: after the Phase 12 import (a recorded human decision), VECTOR_BUCKET names a Terraform-managed vector bucket. `--delete-vector-index <name> --delete-vector-bucket <name>` passes with no ownership or marker refusal and deletes the indexes and the bucket outside Terraform.
  - Impact: destroys Terraform-managed state, and the header misleads the human operator.
  - Fix: add a tag/marker check for the vector bucket, or state the gap plainly in the header and REFUSALS list.
  - Owner: infra-engineer.
- **N2 – multipart uploads with escaped keys can be skipped silently.**
  - Where: `scripts/cleanup.sh:946-952`, plus `cleanup.sh:1020-1022`.
  - Upload keys are split from jq `@tsv` output, which escapes `\`, tab, CR and LF.
  - Failing input: an incomplete upload under a named prefix whose key contains a backslash. The abort is sent for the escaped key and returns NoSuchUpload. Line 952 treats that as done.
  - Post-cleanup VERIFY never re-checks remaining uploads, so a billed upload can survive while the run reports COMPLETE.
  - Fix: use `@json` per element (or NUL-separated output), and add the remaining multipart-upload count to the VERIFY step.
  - Owner: infra-engineer.
- **N3 (R8 PARTIAL) – the corrected evaluation text makes a new false claim.**
  - Where: `modules/entity-resolution/src/main/scala/scholarchain/er/evaluation/EvaluationReport.scala:358-359` and `modules/entity-resolution/docs/er-v1-evaluation.md:47`.
  - Both say "pairwise precision is an upper bound on cluster-level precision".
  - Counter-example: ACCEPTED pairs A-B (true), B-C (true), X-Y (false) give pairwise precision 2/3. Transitive closure adds A-C (true), so cluster-level precision is 3/4, which is higher. The v2 contradiction split also moves the figure either way.
  - Impact: a second unsupported claim in the evaluation write-up that R8 was meant to correct.
  - Fix: say the relationship is not bounded either way, or measure it.
  - Owner: entity-resolution-engineer.
- **N4 – the evaluation doc no longer matches its generator.**
  - Where: `er-v1-evaluation.md:3` against `er-v1-evaluation.md:48`.
  - Line 3 says the doc is "Generated by EvaluateGoldSet". The "Correction (Phase 11 repair 01, review finding R8)" paragraph at line 48 is not emitted by `EvaluationReport.scala`: a Grep finds no "Correction" there.
  - Failing input: re-running EvaluateGoldSet regenerates the doc and drops the paragraph.
  - Impact: the doc's claim that it is generated, and its reproducibility, no longer hold.
  - Owner: entity-resolution-engineer.
- **N5 – the API silently runs on an in-process job registry when none is passed.**
  - Where: `modules/services/src/main/scala/scholarchain/services/api/ApiApplication.scala:212-217`.
  - `build` with `ports.registry = None` logs a WARN and uses `InMemoryJobRegistry`.
  - Failing input: a Phase 12 multi-task ECS composition that forgets to pass `durableRegistry`. It starts normally, and Idempotency-Key replay and `GET /v1/jobs/{id}` silently break across tasks. That is exactly the R3 requirement.
  - No API main exists yet, so this is latent.
  - Fix: fail closed. Require an explicit registry, or an explicit `local` setting to allow the in-process one.
  - Owner: service-engineer.
- **N6 – storage does not bound the registry retentions.**
  - Where: `modules/storage/src/main/scala/scholarchain/storage/config/JobRegistrySettings.scala:112-113,123-125` and `ItemStoreJobRegistry.scala:341-342`.
  - Failing input: a non-services caller sets `job-retention-seconds = 9223372036854775807`. Settings load fine. `now.getEpochSecond + seconds` then overflows, or goes past `Instant.MAX`, so `Instant.ofEpochSecond` throws.
  - `RegistryDeadline.scala:61-65` turns the exception into StoreFailure, so every createJob, claim and transition fails at runtime rather than at startup.
  - It fails closed but late. The services layer bounds the value; storage does not.
  - Owner: storage-engineer.
- **N7 – EntityLinkCache item layout changed without a version bump.**
  - Where: `modules/storage/src/main/scala/scholarchain/storage/items/EntityLinkCacheTable.scala:13-19,180-194` and `Tables.scala:115`.
  - The layout gained `supersedesDecisionId` and a hash-conditioned replace (supersedes) semantics, but the item version is still `entity-link-cache-item-v1`.
  - Impact: a reader cannot tell pre-v2 items from v2 items. Pre-v2 items have the same key and no supersedes marker. No current reader depends on the attribute, so this is minor contract drift.
  - Owner: storage-engineer.
- **N8 – the adjudicator does not check that it runs in the base decision's run.**
  - Where: `modules/entity-resolution/src/main/scala/scholarchain/er/adjudication/Adjudicator.scala:360-388`.
  - The adjudicated decision takes `stamp.runId`, and nothing checks `base.runId == stamp.runId`. The supersedes rule in EntityLinkCache and core's "within one run" ID contract (`StableIds.scala:1153-1158`) depend on that equality.
  - Failing input: a caller that adjudicates base decisions from another run. The record is written under a different link key, and its `supersedesDecisionId` points to a decision that does not exist, so the base decision stays authoritative.
  - The only production caller (`ResolveCandidates.scala:318,420`) uses one stamp, so this is latent.
  - Owner: entity-resolution-engineer.

### Specific checks you asked for

- **Weakened tests:** none found in the files read. The KnownGraph and CollaborationFixtureSpec fixture changes are documented. Self-pair drop coverage is kept through a direct mapping (`KnownGraph.scala:27-31`), and the R1 split is tested on the original data.
- **ID and schema versioning:** consistent across modules. `match-decision-v2` is current, and v1 is accepted only for policy-stage decisions. No main code outside core hardcodes `match-decision-v1`, `er-v1` or `spark-identity-cluster-v1`. The rag resolver passes the identity policy version through and gates only the identity schema. The serving and Neptune rows carry the string unchecked, which is fine.
- **IAM:** `job-registry.tf` allows GetItem, PutItem and UpdateItem on the one table ARN, with an explicit Deny on batch, delete, scan, query and PartiQL, and no wildcard. The registry code uses exactly GetItem, PutItem and UpdateItem, and the `/readyz` probe is a GetItem (`Readiness.scala:116`). Attaching the policy to the loader role is blocked (`job-registry.tf:160-165`). All action names are still UNVERIFIED against AWS docs, as the files themselves state.
- **cleanup.sh quoting:** apart from N2, every expansion is quoted, and delete batches are built as JSON by jq. Nothing outside the configured names plus the delete flags can be targeted.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 11 repair loop, step 5: re-review of the complete uncommitted diff against HEAD a3c4e62 (read-only)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] scripts/cleanup.sh:13-16 vs 586-638,815-850 - VECTOR_BUCKET names a Terraform-managed (Phase 12 imported) vector bucket with --delete-vector-index/--delete-vector-bucket - no tag or marker check on vector resources despite the header claim; Terraform-managed vectors deleted outside Terraform - owner: infra-engineer
  - [minor] scripts/cleanup.sh:946-952,1020-1022 - incomplete multipart upload whose key contains a backslash under a named prefix - @tsv escaping makes the abort target the wrong key, NoSuchUpload counted as done, VERIFY never re-checks uploads; billed leftover reported COMPLETE - owner: infra-engineer
  - [minor] modules/entity-resolution/src/main/scala/scholarchain/er/evaluation/EvaluationReport.scala:358-359 and modules/entity-resolution/docs/er-v1-evaluation.md:47 - ACCEPTED A-B (true), B-C (true), X-Y (false): pairwise precision 2/3, cluster-level 3/4 - "pairwise precision is an upper bound on cluster-level precision" is false; R8 replaced one unsupported claim with another - owner: entity-resolution-engineer
  - [minor] modules/entity-resolution/docs/er-v1-evaluation.md:3,48 - re-running EvaluateGoldSet - the hand-written Correction paragraph is not emitted by EvaluationReport.scala; the doc's "generated" claim and reproducibility break - owner: entity-resolution-engineer
  - [minor] modules/services/src/main/scala/scholarchain/services/api/ApiApplication.scala:212-217 - a multi-task composition built with ApiPorts.registry = None - silently uses the in-process registry (WARN only); cross-task replay and job reads break; fail-open default for the R3 requirement - owner: service-engineer
  - [minor] modules/storage/src/main/scala/scholarchain/storage/config/JobRegistrySettings.scala:112-113 with ItemStoreJobRegistry.scala:341-342 - job-retention-seconds = 9223372036854775807 through storage alone - accepted at load; Instant overflow makes every registry write fail as StoreFailure at runtime - owner: storage-engineer
  - [minor] modules/storage/src/main/scala/scholarchain/storage/items/EntityLinkCacheTable.scala:13-19,180-194; Tables.scala:115 - supersedesDecisionId and replace semantics added under unchanged entity-link-cache-item-v1 - v1 and v2 items cannot be told apart - owner: storage-engineer
  - [minor] modules/entity-resolution/src/main/scala/scholarchain/er/adjudication/Adjudicator.scala:360-388 - base decisions from run X adjudicated with a RunStamp of run Y - supersedesDecisionId names a nonexistent decision and the supersedes rule silently does not apply; the invariant is unenforced (latent: the one production caller uses one stamp) - owner: entity-resolution-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). The orchestrator's observed results (sbt check exit 0; WSL Spark, spark-fixture and Hadoop suites green) were taken as reported, not re-observed.
VALIDATION RESULTS: Round-0 R1, R2, R3 (code), R4, R5, R7, D1-D5, D-B1, D-C1, D-D1..D-D5, D-SURR-1 CLOSED; R6 accepted residual; R8 PARTIAL (N3). Files read: scripts/cleanup.sh (full), infra/runs/cleanup.example.conf, infra/terraform/modules/serving-tables/{iam.tf,job-registry.tf,main.tf,variables.tf} plus Grep of outputs.tf and query-audit.tf; storage ItemStoreJobRegistry, InMemoryJobRegistry/DynamoDbJobRegistry, RegistryDeadline, JobRegistrySettings, EntityLinkCacheTable, BoundedVectorQuery (changed section); services Jobs.scala, JobRunner.scala, QueryService.scala, ApiApplication.scala, ApiSettings.scala (changed section), Utf16.scala; core SchemaVersions, Matching, StableIds (IdentifierText, WorkId, Orcid, ResearcherId, MatchDecisionId); ER Adjudicator, DecisionEngine (changed sections), er-policy-v1.conf, er-v1-evaluation.md (head); spark IdentityResolution (full), CollaborationPipeline (upstream check); hadoop DblpRecordScanner (readRecord); rag ResearcherResolverAgent (doc block); tests CrossTaskRegistrySpec (full), IdempotencyReplaySpec and ConfigOmissionSpec (changed cases), KnownGraph and CollaborationFixtureSpec headers. No ownership violation found: every changed path lies under its owner's map row, and no file under docs/**, constitutional paths or project/** was found changed by a non-owner (checked by Grep; the git status list was truncated, so this is not exhaustive).
ASSUMPTIONS: Without git I could not diff against HEAD; findings are against the current file contents. R7's original assertion text and the D-D3..D-D5 code paths were not re-derived beyond the versioned configuration and the files listed.
RISKS: All AWS action names, s3vectors response fields and the DynamoDB limits in the HCL and the script remain UNVERIFIED (no aws-docs MCP, no fmt/validate/scan, no bash -n), as the files state. No API main composition exists yet (N5). er-v2 has no gold-set evaluation.
MANUAL ACTION REQUIRED: Human: terraform fmt/validate/security scan of serving-tables and shellcheck/bash -n of scripts/cleanup.sh before any plan or first dry run; decide whether N5-N8 are fixed now or deferred to Phase 12.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Route N1, N2 to infra-engineer; N3, N4 (and optionally N8) to entity-resolution-engineer; then re-review of those diffs only. N5 (service-engineer) and N6, N7 (storage-engineer) may be accepted as residual or deferred by human decision.
```
