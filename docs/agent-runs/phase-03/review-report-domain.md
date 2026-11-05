# Phase 3 (domain half): code-reviewer reports

## Review 1

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_0129PuUwVAXyx6AtyFCThEhK`, 2026-11-03.

**VERDICT: REQUEST_CHANGES**

The Phase 3 domain half does not pass yet. Five major findings block it, and three of them need a decision from you first (findings 2 and 3, and the third decision listed further down). Everything below comes from reading the files; I ran nothing. Most of the work is solid, but two ID formulas would cause real damage once Phase 4 jobs start writing records.

## Phase 3 gate

- **Provenance on every record: passes, if you accept the exceptions.** Sixteen of the 20 records carry `Provenance`, and the validator rejects a null one as `MISSING_PROVENANCE` (`Validation.scala:192-194`). I accept all four exceptions:
  - Provenance itself.
  - QueryPlan, which is a request built from untrusted input.
  - AnswerClaim, which is grounded through `evidenceIds`.
  - AnswerResponse, which points at its evidence bundle and records prompt and model versions.

  TimeWindow, ExternalId and QueryLimits are parts of other records, not among the 20.
- **Wire contract tests: partial.** Frozen JSON examples exist for only 10 of the 20 records (finding 4).
- **Pair-order and time-window tests: present and meaningful.** They are in `ValidationSpec.scala:101-184` and `StableIdSpec.scala:196-244`, and they include checks on the JSON wire.
- **Nothing invented about datasets: passes.**
  - The four source types match the datasets in `datasets/dataset-manifest.yaml` (DBLP, OpenAlex, ORCID, Crossref).
  - The vocabularies match the spec (lines 531-534 and 1546).
  - The fixtures' claim that the test ORCIDs fall outside the real assignment ranges matches the manifest (lines 364-372).
  - No license is stated anywhere in `modules/core`.
  - One small gap: core hardcodes an OpenAlex ID form that the dataset notes mark as unverified (finding 9).

## Records

All 20 exist, each with its own schema version. Where fields differ from the spec's Core data model, the change adds something and is explained in the Scaladoc:
- **WorkRecord** adds `workIdNamespace` and `workIdSource`.
- **MatchDecision** adds `decisionId`, `rulesFired`, model and prompt versions, `decidedAt` and provenance.
- **GraphEdge** adds `policyVersion` and `sourceEvidence`.
- **CoauthorEdge** adds `edgeId`, `window` and `policyVersion`.
- **ResearcherMetrics** adds `window`, `metricVersion`, `componentSize`, `bridgeMeasure` and provenance.
- **AnswerClaim** turns its verification status into a closed list of values.
- **EvidenceItem** makes `workId` optional, which the Scaladoc doesn't explain. Metric evidence has no work, so the change is reasonable.

## Findings

### Major

1. **Evidence IDs collide** (`StableIds.scala:369-393`, `Evidence.scala:62-72`, `Collaboration.scala:238-256`).
   - The evidence ID is a hash of type, target, run and an optional text hash. ResearcherMetrics has no ID of its own, so metric evidence has to target the researcher.
   - Failing input: one Spark run computes researcher A's metrics for windows 2000-2005 and 2006-2010. Both items get the same `evidence:v1:` ID, the same pattern as `Fixtures.scala:288` with text `None`.
   - The same happens for two different graph paths that share a target, because `graphPath` is not part of the ID.
   - COMMUNITY evidence cannot target a community at all: `communityId` is free text, and `targetId` must be a stable ID.
   - Impact: a bundle holding both items fails its uniqueness check, or a claim about one window is grounded on the other window's metric.
   - Fix: give ResearcherMetrics an ID built from researcher, window and metric version, or add a locator part to the evidence ID.
   - Owner: domain-engineer.

2. **Run IDs repeat across attempts** (`StableIds.scala:433-454`).
   - The run ID is a hash of stage, code version, input manifest digest and config digest only. The spec asks for a "timestamp-independent **unique** identifier stored with an immutable run manifest" (spec.md:1095). Content-addressing meets "timestamp-independent" but not "unique".
   - Failing input: entity resolution runs with LLM adjudication, which can give different answers each time. It is re-run with identical code, input and config, and both attempts get the same run ID.
   - So `MatchDecisionId` (source, target, policy, run) is also the same. Attempt 2's decisions silently overwrite attempt 1's under the same IDs, even though `decidedAt` and outcomes differ.
   - The run ledger then either rejects the second immutable manifest or overwrites it, and provenance cannot tell the attempts apart.
   - This traces to your instruction 3 (hash every ID). **Your decision:** should a run ID identify an attempt or the content of its inputs?
   - My recommendation: keep the `run:v1:&lt;64 hex&gt;` format but add a random 128-bit nonce part supplied by the caller. Keep the content fingerprint (code, input and config digests) as a separate field of the run manifest, and use it for "already done?" checks.
   - Owner: human decision, then domain-engineer.

3. **Work and researcher IDs depart from the spec's wording** (`StableIds.scala:130-175`, `223-266`).
   - The spec says a work ID is "namespace plus authoritative source ID" and a researcher ID is the "canonical external identifier when validated" (spec.md:1090-1091). The code hashes both, so the work ID is no longer the DOI and the researcher ID is no longer the ORCID.
   - The readable value survives only on WorkRecord and CanonicalResearcher. Every other record that references them stores only the hash: CoauthorEdge, ResearcherMetrics, GraphEdge, EvidenceItem and AuthorshipRecord.
   - Failing input: auditing a Neptune COAUTHORED_WITH edge, or a claim's evidence, back to a DOI or ORCID requires a join that the evidence chain cannot express.
   - This is a deviation caused by your instruction 3, not an agent error, and it is recorded nowhere as a deviation.
   - My recommendation: use readable IDs for these two kinds only, for example `work:v1:doi:&lt;normalized doi&gt;` and `researcher:v1:orcid:&lt;iD&gt;`. Percent-encode them to pure ASCII so plain string order still works for pairs, and keep hashing for the composite IDs (edges, chunks, evidence, runs).
   - The alternative is to keep the hashes and record the deviation in `human-gate.md`. Either way, decide now, because Phase 3 freezes the contract.
   - Owner: human decision, then domain-engineer.

4. **Frozen wire examples cover only 10 of 20 records** (`WireContractSpec.scala:136-145`).
   - There are none for CanonicalResearcher, AuthorshipRecord, PublicationTeam, EvidenceBundle, AnswerResponse, GraphNode, Venue, Institution or Topic. AuthorMention appears only inside WorkRecord.
   - Failing input: rename `PublicationTeam.memberResearcherIds` to `members`. Every test still passes, because round-trips use the same codec in both directions and none of the other checks looks at field names.
   - Impact: the hand-off contracts between stages (Hadoop to Spark, entity resolution to Spark, RAG to the API) are not actually frozen.
   - Owner: domain-engineer.

5. **The test the human asked for on timestamp independence cannot fail** (`StableIdSpec.scala:61-69`).
   - `a == b` compares two identical calls to a pure function, and no timestamp is ever an input.
   - The fixed expected hash on line 64 is meaningful. The "timestamp-independent" property is not exercised.
   - Treat this together with finding 2. Owner: domain-engineer.

### Minor

6. **Typesafe Config is bundled unshaded into job jars** (`build.sbt:83-92`, `107-110`).
   - core brings `com.typesafe:config` 1.4.3 at compile scope into the hadoop, entityResolution and sparkAnalytics jars, and there are no shading rules.
   - Whether EMR 7.x already ships a different version of the library on its classpath is **unverified**; I can't inspect EMR.
   - Failing case: if another version loads first, the jobs fail at runtime with `NoSuchMethodError`.
   - Recommendation: build-engineer adds a rename rule in `jobAssemblySettings`:
     `ShadeRule.rename("com.typesafe.config.**" -&gt; "scholarchain.shaded.typesafe.config.@1").inAll`
     plus a check that the built jars contain no `com/typesafe/config/` classes. This is safe because the defaults resource is loaded by name, and `ConfigFactory.load` and `reference.conf` are never used.
   - dependency-updater should confirm whether 1.4.3 has any known security issue; I could not check that.
   - Owner: build-engineer.

7. **JSON key order may differ between the two Scala builds** (`Validation.scala:217`, plus `GraphEdge.properties` and `MatchDecision.features`).
   - Maps are written in whatever order the collection iterates. Scala 2.12 and Scala 3 use different hash map implementations for more than 4 entries.
   - Failing input: a GraphEdge with 5 or more properties, written by the Scala 3 Hadoop job and by the Scala 2.12 Spark job, could produce different bytes.
   - The frozen fixtures use at most 3 keys, so they can't catch this. This is from code reading only; not confirmed by running it.
   - Fix: write maps with sorted keys, and add a 5-key frozen example that runs on both builds.
   - Owner: domain-engineer.

8. **A researcher record can hold conflicting ORCIDs** (`Researchers.scala:101`).
   - Failing input: `idBasis` is ORCID A and `externalIds` is [ORCID A, ORCID B]. This validates, and `idBasis` is not even required to appear in `externalIds`.
   - Impact: an over-merged identity passes validation, against spec.md:1242 ("Exact ID conflicts do not silently merge").
   - Owner: domain-engineer.

9. **OpenAlex and dblp IDs count as validated identifiers without format checks** (`StableIds.scala:159-160`, `243-253`).
   - `openalex-author` and `dblp-person` IDs are accepted as the basis of a `researcher:` ID with no format check or case normalization.
   - Failing input: `A123`, `a123` and `https://openalex.org/authors/A123` produce three different researcher IDs, which splits one person.
   - The `https://openalex.org/` prefix that the code strips comes from `datasets/schemas/openalex.md:41`, which is marked unverified. The Scaladoc doesn't say so.
   - These are both cluster IDs from other systems' own author matching. **Your decision:** which schemes count as "validated" (ORCID only?).
   - Owner: human decision, then domain-engineer and entity-resolution-engineer.

10. **Every job must supply all 25 config keys** (`ConfigLoader.scala:120-163`).
    - Failing input: a Hadoop parse job without `SCHOLARCHAIN_LLM_MODEL_ID` or `SCHOLARCHAIN_NEPTUNE_ENDPOINT` fails to load its config.
    - Impact: operators will feed dummy values to keys a job doesn't use, which defeats the fail-closed design.
    - Fix: per-section loaders, or a list of required keys per component.
    - Owner: domain-engineer.

11. **A partly supported claim can omit its uncertainty** (`Query.scala:127-136`).
    - A `PARTIALLY_SUPPORTED` claim with `uncertainty = None` validates.
    - Impact: hidden uncertainty in answers.
    - Owner: domain-engineer.

12. **COAUTHORED_WITH edge properties are not checked** (`Graph.scala:70-76`).
    - Property values are not type-checked: `"jointPublicationCount" -&gt; "abc"` validates.
    - No window property is required, so the per-window edges for one pair can't be told apart in Neptune without following `sourceEvidence`.
    - Owner: domain-engineer.

13. **A test compares two constants from the same test file** (`RecordContractSpec.scala:112-117`).
    - The provenance-exception test checks one hand-written list against another, so it cannot fail because of production code.
    - The per-record provenance tests at lines 147-166 do give real coverage.
    - Owner: domain-engineer.

## The remaining items you asked about

- **Config loader:** precedence is environment, then file, then defaults, and the tests prove it (`ConfigLoaderSpec.scala:61-93`). System properties and the process environment don't leak in through HOCON substitutions (lines 152-184).
- **No hardcoded values:** all defaults are `__UNSET__`, and the test resource holds only dummy values. I found no bucket, endpoint, account ID, threshold, model ID, window or bridge parameter anywhere in `modules/core/src`.
- **Cross-version safety:** I found no Scala 3-only syntax in the shared sources; the only matches for `using` or `then` are in comments. There are no `scala-3` or `scala-2.12` source folders.
- **Build diff:** it touches only build-engineer's files, and adds a new entry to the version ledger, which is build-engineer's to do. No ownership problems.
- **Test count:** the sources hold exactly 293 tests per Scala build, so 586 in total, which matches the report. That `sbt check` actually passed is unverified, because I ran nothing.

## Decisions for you

1. The ID form for works and researchers (finding 3).
2. Whether a run ID identifies an attempt or the content of its inputs (finding 2).
3. Which external researcher schemes count as validated (finding 9).
4. Whether you accept the four provenance exceptions. I recommend accepting them.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 domain half review (modules/core/** plus build.sbt and project/Versions.scala diff), against docs/course/spec.md lines 1051-1105, Core data model, Required stable ID principles
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] modules/core/src/main/scala/scholarchain/core/StableIds.scala:369-393 (+Evidence.scala:62-72, Collaboration.scala:238-256) - METRIC evidence for one researcher in two windows of one run - identical evidence IDs; bundle rejects or a claim is grounded on the wrong window - owner: domain-engineer
  - [major] modules/core/src/main/scala/scholarchain/core/StableIds.scala:433-454 - re-run of a nondeterministic stage with identical inputs - same run ID and MatchDecision IDs; attempt 1 audit trail overwritten or ledger write refused - owner: human decision, then domain-engineer
  - [major] modules/core/src/main/scala/scholarchain/core/StableIds.scala:130-175,223-266 - work and researcher IDs hashed instead of readable source/ORCID IDs - departs from spec wording; edges and evidence untraceable to DOI or ORCID without a join - owner: human decision, then domain-engineer
  - [major] modules/core/src/test/scala/scholarchain/core/WireContractSpec.scala:136-145 - rename PublicationTeam.memberResearcherIds - all tests still pass; 10 of 20 contracts not frozen - owner: domain-engineer
  - [major] modules/core/src/test/scala/scholarchain/core/StableIdSpec.scala:61-69 - timestamp-independence asserted by comparing two identical calls - property untested (see run ID finding) - owner: domain-engineer
  - [minor] build.sbt:83-92,107-110 - unshaded com.typesafe:config in EMR job jars - possible runtime NoSuchMethodError (EMR classpath unverified) - owner: build-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/Validation.scala:217 - map with 5 or more keys written by the Scala 3 and Scala 2.12 builds - key order may differ (not verified by execution) - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/Researchers.scala:101 - externalIds holding two different ORCIDs - over-merged identity validates - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/StableIds.scala:159-160,243-253 - "A123" vs "a123" vs ".../authors/A123" - one person split into three IDs; OpenAlex ID form taken from unverified dataset notes - owner: human decision, then domain-engineer / entity-resolution-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/config/ConfigLoader.scala:120-163 - Hadoop job without an LLM model ID - config load fails; pushes operators toward dummy values - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/Query.scala:127-136 - PARTIALLY_SUPPORTED claim with uncertainty None - hidden uncertainty validates - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/Graph.scala:70-76 - jointPublicationCount = "abc", or per-window edges with no window property - invalid or ambiguous COAUTHORED_WITH edge validates - owner: domain-engineer
  - [minor] modules/core/src/test/scala/scholarchain/core/RecordContractSpec.scala:112-117 - none - compares two constants from the test file; cannot fail because of production code - owner: domain-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). The sources hold 293 tests per core build (586 total), consistent with the claim; the pass itself is unverified.
VALIDATION RESULTS: the 20 records, 4 provenance exceptions (accepted), vocabularies against spec, no hardcoded cloud or policy values, no Scala 3-only syntax in shared sources, config precedence tests, and build-diff ownership verified by reading.
ASSUMPTIONS: datasets/** approved in the earlier dataset review; Scala 2.12 vs Scala 3 hash map iteration order differs (from library knowledge, not run).
RISKS: changing the ID formulas after Phase 4 forces re-keying every output; whether EMR 7.x ships typesafe-config is unverified.
MANUAL ACTION REQUIRED: human decides (1) the work and researcher ID form, (2) run ID as attempt or content, (3) which external schemes count as validated, (4) acceptance of the 4 provenance exceptions; record in docs/agent-runs/phase-03/human-gate.md.
BLOCKED-ON OWNER: human (for findings 2, 3 and 9), then domain-engineer and build-engineer
BLOCKED-ON EVIDENCE: spec.md:1090-1091 and 1095 against StableIds.scala:130-175, 223-266, 433-454
NEXT GATE: repair by domain-engineer and build-engineer, a passing sbt check, then re-review
```

## Review 2 (re-review after repair 01)

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_01QJ9u1AjVRYkeGSjga4aHW2`, 2026-11-03.

I re-reviewed the repair and recommend REQUEST_CHANGES. All 12 Part A items are fixed. But the rewritten evidence ID formula still lets two different pieces of evidence share one ID, and I'm rating that major.

This was a read-only review: I ran no commands, so the test count and the hashes were not re-run (see "Could not verify" below).

## Part A: confirmation of the 12 items

Paths are relative to `C:\Users\majee\scholarchain-cloud\modules\core\src\`.

| # | Item | Status | Evidence |
|---|---|---|---|
| 1 | Readable IDs and percent encoding | FIXED (one minor gap, finding m1) | Encoding is `main/.../StableIds.scala:100-169`. Unpaired surrogates are rejected (112-113, 123-124). Characters outside the Basic Multilingual Plane encode as 4 UTF-8 bytes (test `StableIdSpec:31-34`). `%` becomes `%25`, so `a%20b` encodes to `a%2520b` and decodes back exactly. Decode rejects a trailing `%` and `%X` (140), non-hex characters (144), lowercase hex (129), raw spaces and raw non-ASCII (148-149), and invalid UTF-8 (154-161). It then re-encodes and requires the same text (163-165). This also rejects unneeded escapes, and overlong forms and stray continuation bytes are rejected either way. The empty string encodes to `""`, but `WorkId` rejects an empty value (291, 315). `WorkId.parse` splits at the first `:` after `work:v1:` (308). No source token contains `:`, so a `:` or `/` in the value cannot cause a wrong split or a collision. DOI normalization runs before encoding (298-301), and parse requires the value to already be normalized (318-320). |
| 2 | ORCID only, check digit verified | FIXED | `StableIds.scala:349-372` (the ISO 7064 MOD 11-2 check is correct), 394, 419-426, 429-434. `Researchers.scala:68-80` rejects any ID basis other than ORCID. |
| 3 | Run IDs include a caller nonce; fingerprint is a separate field | FIXED | Nonce `StableIds.scala:729-732`, fingerprint 740-762, run ID 771-790. `Runs.scala:15-26` stores `attemptNonce` and `inputFingerprint` separately. |
| 4 | Evidence ID collisions for metric windows, communities, graph paths | FIXED for those three cases (a remaining collision class is finding M1) | `StableIds.scala:574-639`. A path-length part comes before the variable path nodes, so the parts cannot be confused. |
| 5 | Frozen JSON for all 21 types, plus a coverage test | FIXED | `WireContractSpec.scala:216-258` fills `covered` while the class is built. Line 261 compares it with the production list `SchemaVersions.all.map(_.recordType)` (`SchemaVersions.scala:39-61`), not with a second list in the test. |
| 6 | Timestamp scan can fail | FIXED (detection gaps, finding m3) | `IdDeterminismSpec.scala:50-74` plants each forbidden call and checks it is caught. Lines 76-89 scan the real files and first check that they contain the ID code (84-86). |
| 7 | Sorted JSON keys on every map-bearing record | FIXED | Only three record fields are maps: `Graph.scala:17` and `:55`, and `Matching.scala:23`. All three files import `SortedKeyCodecs` (`Validation.scala:219-242`). The 40-key test (`WireContractSpec:264-272`) and the any-order read test (274-285) would fail on hash-map order. I could not compile, so I did not confirm which implicit wins over uPickle's default. |
| 8 | Conflicting ORCIDs rejected | FIXED | `Researchers.scala:92-100` (the ID basis must appear in `externalIds`) and 131-144 (no duplicates, at most one ORCID). |
| 9 | Config groups | FIXED | `ConfigLoader.scala:104` always adds core. The non-core sections are built only for requested groups (147-203). An unset key in a required group still fails (243-244). The source of every key is still recorded (133-139). |
| 10 | Uncertainty required | FIXED | `Query.scala:108-109` and 132-141. |
| 11 | COAUTHORED_WITH edge properties | FIXED | `Graph.scala:62-134`, called at 145-147. |
| 12 | Replaced test uses production code | FIXED | `RecordContractSpec.scala:77-86` reads the production `ProvenancePolicy` (`SchemaVersions.scala:70-81`). |

**Part B checks with no new finding:**
- **RunManifest** (`Runs.scala:31-89`): the fingerprint is recomputed from its four parts (44-55). The run ID is recomputed from the fingerprint and the nonce (74-83). `provenance.runId` must equal `runId` (85-87).
- **`ConfigLoader.load` with groups:**
  - A group name that doesn't exist cannot be passed: `ConfigGroup` is a closed set of objects, not a string.
  - Duplicate groups collapse, because the groups are a `Set`.
  - An empty set loads core only.
  - Core is added when the caller leaves it out.
  - An environment key for a group that wasn't requested is merged and recorded as `Environment`, but not validated. This is the intended design.
  - Loading still fails closed on the `__UNSET__` placeholder (243).
- **Scala 3-only syntax:** none in the shared sources (only doc-comment matches), and there are no `scala-3` or `scala-2.12` folders.
- **Hardcoded values:** no bucket names, endpoints, account IDs, model IDs or thresholds were added. Every default in `scholarchain-defaults.conf` is `__UNSET__`.

## New findings

**[major] M1: evidence IDs still collide for SOURCE_RECORD and TEXT_CHUNK evidence**
- **Where:** `main/.../StableIds.scala:625-638` and `main/.../Evidence.scala:28-31`, 64-69 and 100-120.
- **Cause:** the evidence ID hashes the type, target, run, content hash, metric, window, community and path. It leaves out `sourceUri`, `chunkId`, `workId` and the provenance source dataset and record. The doc comment at `Evidence.scala:9-11` allows a work as the target.
- **Failing input 1:** two SOURCE_RECORD items for target `work:v1:doi:10.0000/synthetic.work.1` in the same run, with no text, one from DBLP and one from OpenAlex, with different `sourceUri`. Both validate and get the same evidence ID.
- **Failing input 2:** two TEXT_CHUNK items with the same work as target, `chunkId` c1 and c2, and `textHash = None` (or identical text). They also share one ID. Nothing requires `targetId == chunkId`.
- **Impact:**
  - An idempotent write keyed by evidence ID overwrites one source's evidence with another's (data loss).
  - A claim's citation becomes ambiguous.
  - A bundle holding both items is rejected as a duplicate (`Evidence.scala:169`).
- **Note:** this is not a regression. The collision was already there, but the repair was meant to close evidence collisions and doesn't cover these two types.
- **Owner:** domain-engineer.

**[minor] m1: `WorkId.of` can produce an ID that `WorkId.parse` rejects**
- **Where:** `StableIds.scala:282-290` (normalization), 317-320 (parse).
- **Cause:** the value is trimmed before the prefix is stripped, not after, so normalizing twice can change it.
- **Failing input:** `WorkId.of(Arxiv, "arXiv: 2101.00001")` returns `work:v1:arxiv:%202101.00001`, but `isWellFormed` is false. The same happens with `"arXiv:arXiv:2101.00001"` and `OpenAlexWork` with `"https://openalex.org/ W1"`.
- **Impact:** a producer emits IDs that every downstream validator rejects, so those records are dropped. It fails closed; nothing is merged wrongly.
- **Owner:** domain-engineer.

**[minor] m2: DOI lowercasing is full Unicode, but the doc says ASCII only**
- **Where:** `StableIds.scala:285` and 339, against the comment at 257-258.
- **Failing input:** `"10.1000/\u212A"` (the Kelvin sign) lowercases to `"10.1000/k"`, the same ID as `"10.1000/K"`.
- **Impact:** in theory, two distinct works could merge. This is very unlikely in practice.
- **Owner:** domain-engineer.

**[minor] m3: the timestamp scan misses aliased imports and uncovered types**
- **Where:** `test/.../IdDeterminismSpec.scala:17` and 20-37.
- **Failing inputs:**
  - `import java.util.{Date =&gt; D}; new D()`
  - `import java.lang.System.{currentTimeMillis =&gt; now}`
  - `import java.{time =&gt; jt}; jt.LocalTime.now()`. `LocalTime`, `Year` and `Duration` are not in the pattern list.
  - `Date.from(...)` after `import java.util._`.

  None of these is detected.
- **Impact:** the scan gives weaker assurance than its doc claims. It also scans only two files, while ID code calls `TimeWindow` and the vocabulary types in other files. There are no current violations.
- **Owner:** domain-engineer.

**[minor] m4: GRAPH_PATH accepts degenerate paths**
- **Where:** `StableIds.scala:599-603`.
- **Failing input:** `graphPath = [A, A]` with target A, or a path through `run:` or `evidence:` IDs. Both validate.
- **Impact:** an LLM-free path citation can point at a self-loop or at nodes that aren't graph nodes.
- **Owner:** domain-engineer.

## Could not verify

- That `sbt check` passes with 368 tests per build.
- That the frozen SHA-256 hashes match the independent `sha256sum` recomputation (I have no shell).
- Which implicit codec wins at compile time for item 7. That rests on the tests.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 domain half, re-review of repair 01 (modules/core)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] modules/core/src/main/scala/scholarchain/core/StableIds.scala:625-638 (with Evidence.scala:28-31,64-69,100-120) - two SOURCE_RECORD items for one work in one run from DBLP and OpenAlex (different sourceUri, no text), or two TEXT_CHUNK items with target=work and chunkId c1/c2, get identical evidence IDs and both validate - idempotent storage overwrites one item's evidence (data loss), citations become ambiguous, a bundle with both is rejected as duplicates - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/StableIds.scala:282-290,317-320 - WorkId.of(Arxiv, "arXiv: 2101.00001") returns work:v1:arxiv:%202101.00001, which WorkId.parse/isWellFormed reject (same for "arXiv:arXiv:..." and "https://openalex.org/ W1") - producer emits IDs downstream validators reject; records dropped (fails closed) - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/StableIds.scala:285,339 vs 257-258 - DOI "10.1000/\u212A" (Kelvin sign) lowercases to "10.1000/k" despite the documented ASCII-only rule - theoretical merge of distinct works - owner: domain-engineer
  - [minor] modules/core/src/test/scala/scholarchain/core/IdDeterminismSpec.scala:17,20-37 - `import java.util.{Date =&gt; D}; new D()`, `import java.lang.System.{currentTimeMillis =&gt; now}`, `import java.{time =&gt; jt}; jt.LocalTime.now()` are not detected; only two files are scanned - weaker determinism guarantee than documented - owner: domain-engineer
  - [minor] modules/core/src/main/scala/scholarchain/core/StableIds.scala:599-603 - graphPath [A, A] with target A, or a path through run:/evidence: IDs, validates - degenerate or non-graph path citations accepted - owner: domain-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Part A items 1-12 FIXED, verified by reading the source lines cited in the table. Shared core sources contain no Scala 3-only syntax. No hardcoded buckets, endpoints, account IDs, thresholds, model IDs, windows or bridge parameters were added (all defaults are __UNSET__).
ASSUMPTIONS: The JDK UTF-8 decoder rejects overlong and surrogate sequences; even if it did not, the re-encode check at StableIds.scala:163-165 would. uPickle resolves the SortedKeyCodecs implicits ahead of its defaults; this rests on WireContractSpec 264-285, not compilation.
RISKS: Not verified by me: the 368-tests-per-build claim, the sha256sum oracle values, and Scala 2.12 compilation. Finding M1 may predate the repair but sits in the formula the repair rewrote.
MANUAL ACTION REQUIRED: Human decides whether M1 (evidence identity for SOURCE_RECORD and TEXT_CHUNK) must be fixed in Phase 3 or deferred.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: domain-engineer repair 02 for M1 (and optionally m1-m4), then sbt check and code-reviewer re-review
```

## Review 3 (final review after repair 02)

Source: session `326a176c-252c-4547-8adf-383953baa496`, tool use `toolu_01AfiPuT4h5BY3oe3GQ2BoGY`, 2026-11-05.

I'm approving the Phase 3 domain half (`modules/core/**`), with one caveat. I found no critical or major defects, and repair 02 fixed both M1 and m1. The caveat is gate item 5: I couldn't check the domain-engineer's earlier reports, because none of them are in `docs/agent-runs/phase-03/`. That folder only has the datasets-half files.

**Repair 02, M1 (evidence IDs no longer collide): fixed.**
- **Formula matches the report.** The part list in `EvidenceId.of` (`StableIds.scala:687-725`) is exactly the one in the repair summary, in the same order. The bash oracle builds the parts in that order too (`evidence-oracle.sh:41-54`).
- **Every distinguishing field is in the ID.** Every field of `EvidenceItem` and `Provenance` is a part, except `schemaVersion`, `evidenceId`, `score` and `text`. `text` is tied in through `textHash`: the validator rejects text that is present without a matching hash (`Evidence.scala:86-103`).
- **No empty-string or absent aliasing.**
  - Present work and chunk IDs must be well-formed (`optionalId`, `StableIds.scala:650-661`).
  - Community IDs and policy versions must not be blank (`StableIds.scala:638`, `667`).
  - `textHash` must be a real content hash (`StableIds.scala:700`).
  - The path count comes first and a path needs at least 2 nodes, so `None` and `Some(Vector.empty)` cannot alias.
  - The `derivedFrom` count comes first and the list is last.
  - Any part containing U+001F is rejected (`StableIds.scala:198`).

  So two different items cannot produce the same part list.
- **Validator.** `Evidence.scala:104-110` recomputes the ID with `ofItem` and compares it to the stored one.
- **Tests would fail on the old collision.**
  - `StableIdSpec:441` covers DBLP vs OpenAlex SOURCE_RECORD items for one work.
  - `StableIdSpec:466` covers TEXT_CHUNK items for chunks c1 vs c2.
  - `StableIdSpec:478` and `ValidationSpec:405` change one field at a time, including an item that copies its twin's ID.
  - `StableIdSpec:505` rejects `Some("")` and the reserved separator.
  - `WireContractSpec:183` freezes the SOURCE_RECORD wire form.

**Repair 02, m1 (`WorkId.of` never returns an ID its own validator rejects): fixed.**
- `stripAll` (`StableIds.scala:293-301`) trims and strips prefixes until the value stops changing, and it always ends because every strip shortens the string.
- `of` (`StableIds.scala:317-327`) runs `parse` on its own result and returns `Left` if `parse` fails.
- `StableIdSpec:150` tries over 1,000 messy inputs in every namespace. Each one either gets an ID that `WorkId.isWellFormed`, `StableId.isWellFormed` and `WorkRecord.validator` all accept, and that comes back unchanged through parse then `of`, or it gets a clear error.

**Gate items:**
1. **Provenance on every record: yes.** Every record type carries provenance except the four in `ProvenancePolicy.exemptions` (`SchemaVersions.scala:70-81`), which were accepted in repair 01. `RecordContractSpec:77-96` checks that list against each record's JSON. Lines 126-146 check that a missing or null provenance, a bad run ID, or an empty source record ID is rejected.
2. **Wire-format contract tests: yes, and they would catch broken behaviour.** `WireContractSpec` freezes byte-exact JSON for every schema (coverage enforced at line 270). IDs in it are written out literally, never computed. Every example must encode to the frozen string and decode back to an equal record. Any renamed field, reordered field or changed ID formula fails.
3. **Pair-ordering and time-window tests: yes.**
   - Pair ordering: `StableIdSpec:622-673`, `ValidationSpec:117-158`.
   - Time windows: `ValidationSpec:169-200`, `StableIdSpec:675`.
4. **Validation rejects every case in the spec: yes.**

   | Case | Tests |
   |---|---|
   | Missing provenance | `ValidationSpec:310`, `RecordContractSpec:132` |
   | Confidence out of range | `ValidationSpec:21-38` |
   | Unsupported schema version | `RecordContractSpec:111` |
   | Malformed IDs | `ValidationSpec:42-70` |
   | Wrong undirected pair order | `ValidationSpec:117-158` |
   | Start year after end year | `ValidationSpec:169-200` |
5. **Domain-engineer report: only partly checked.** Your pasted repair 02 summary covers the evidence ID formula only. In the code itself, the doc comments do cover all four required topics: ID formulas (`StableIds.scala`), the pair rule (`StableIds.scala:489-514`), config precedence (`ConfigLoader.scala:21-39`) and schema versions (`SchemaVersions.scala:3-9`). Please archive the full domain-engineer reports before the human gate.

**Non-blocking (minor, no fix requested):**
- `StableIdSpec.scala:8-10` says the oracle is "described in the Phase 3 repair 01 report". The repair 02 evidence hashes were actually produced by a script in the session's temp folder (`C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\326a176c-252c-4547-8adf-383953baa496\scratchpad\evidence-oracle.sh`), which isn't committed. A future session couldn't re-run that independent check. Archiving the script with the repair 02 evidence would fix this.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Final review of the Phase 3 domain half (modules/core/**) against docs/course/spec.md lines 1051-1105, plus confirmation of repair 02 fixes M1 and m1. Read only.
VERDICT: APPROVE
FINDINGS:
  - (no critical or major findings)
  - Non-blocking minor: [minor] modules/core/src/test/scala/scholarchain/core/StableIdSpec.scala:8-10 - header says the hash oracle is described in the repair 01 report, but the repair 02 evidence hashes came from an uncommitted script in the temp folder - the independent recheck can't be repeated from the repository - owner: domain-engineer (wording); orchestrator (archive the script with the repair 02 evidence)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). Reported sbt check results (core3 377/377, core2_12 377/377) were not observed by me.
VALIDATION RESULTS:
  - M1 fixed: StableIds.scala:687-725 includes every distinguishing EvidenceItem and Provenance field; empty-string aliasing is ruled out by StableIds.scala:198, 638, 650-661, 667, 700; the validator recomputes the ID at Evidence.scala:104-110; covered by StableIdSpec:441, 466, 478, 505, ValidationSpec:405, WireContractSpec:183.
  - m1 fixed: StableIds.scala:293-301 (fixed-point strip) and 317-327 (self-check through parse); covered by StableIdSpec:120, 150.
  - Gate 1 provenance: PASS (SchemaVersions.scala:70-81; RecordContractSpec:77-146).
  - Gate 2 wire contracts: PASS; byte-exact, literal IDs, full schema coverage (WireContractSpec:227-272).
  - Gate 3 pair order and windows: PASS (StableIdSpec:622-681; ValidationSpec:117-200).
  - Gate 4 rejection cases: PASS (ValidationSpec, RecordContractSpec:111-146).
  - Gate 5 report coverage: only partly checked; the domain-engineer reports are not in docs/agent-runs/phase-03/; the code documents formulas, pair rule, precedence, and schema versions.
ASSUMPTIONS: The four provenance exemptions were accepted by the human in repair 01, as ProvenancePolicy states. The frozen hash literals match the oracle script's output; I read the script but could not run it.
RISKS: The phase evidence folder has no domain-half reports, so item 5 rests on a pasted summary.
MANUAL ACTION REQUIRED: Orchestrator or human: archive the domain-engineer agent report, repairs 01 and 02, and the evidence oracle script under docs/agent-runs/phase-03/ before the human gate.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for the Phase 3 domain half, after the domain reports are archived.
```

VERDICT: APPROVE
