# Phase 8 repair 01: rag imports storage internals instead of storage ports

- **Finding:** code-reviewer, the Phase 8 independent review. Verdict REQUEST_CHANGES with one major finding and no critical ones.
  - [major] rag main sources imported storage internals, which breaks the CLAUDE.md module boundary "`rag` | `core`, `storage` (ports only)":
    - `SemanticRetriever.scala:7`, `SemanticContext.scala:16` and `FilterIds.scala:8` imported `scholarchain.storage.vectors.VectorMetadataSchema`.
    - `RagSettings.scala:12` imported `scholarchain.storage.config.{BedrockLimits, S3VectorsSettings}`.
  - `build.sbt:208` gives rag the whole storage project, so `sbt check` could not catch this.
  - Failure input: a storage-internal rename or retype of a metadata key such as `WindowStart` silently breaks rag's window filter and its context window check.
- **Human decision:** option (a).
  - storage-engineer exposes the metadata key names and limits through `scholarchain.storage.ports`, and rag-engineer switches the four imports.
  - Run `sbt check`, then the reviewer re-checks only the fix.
  - Rag test sources were out of scope.
- **Owners and order:** storage-engineer (part 1, the port surface), then rag-engineer (part 2, the imports), then code-reviewer (re-review of the fix only).

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (Phase 8 state) | `sbt check` exit 0: 2417 reported, 2277 succeeded, 0 failed, 140 canceled |
| Part 1: port surface (`ports/VectorMetadataKeys.scala`, `ports/StorageLimits.scala`, `StoragePortSurfaceSpec` with 7 tests) | storage-engineer | `sbt check` exit 0: 2424 reported, 2284 succeeded, 0 failed, 140 canceled |
| Part 2: the four rag main imports switched to ports | rag-engineer | grep of `modules/rag/src/main` finds no storage import outside `scholarchain.storage.ports`. `sbt check` exit 0 after the last source change: 2424 reported, 2284 succeeded, 0 failed, 140 canceled |
| Re-review of the fix only | code-reviewer | VERDICT: APPROVE, no critical or major findings. Rag test sources that still use storage internals are judged test-only coupling, not a finding. |

The 140 canceled tests are the Spark fixture tests, which cancel on Windows by design.

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Finding: code-reviewer, Phase 8 review (verbatim)

## Phase 8 code review: REQUEST_CHANGES on one major finding

I found one major constitutional finding and nothing critical. The Phase 8 gate is met as far as I can verify by reading the code. The finding is a module-boundary violation: `rag` uses storage internals, but CLAUDE.md lets `rag` depend on `storage` through ports only.

**modules/core.** I can't run git, so this rests on the session-start git status snapshot. It lists no modified or untracked path under `modules/core`, and the untracked list is alphabetical, so `modules/core` would appear before `modules/rag` if it had new files. I report core as unchanged.

### The finding
`rag` imports storage packages outside `scholarchain.storage.ports`:
- `modules/rag/src/main/scala/scholarchain/rag/RagSettings.scala:12` imports `scholarchain.storage.config.{BedrockLimits, S3VectorsSettings}`.
- `modules/rag/src/main/scala/scholarchain/rag/retrieval/SemanticRetriever.scala:7` imports `scholarchain.storage.vectors.VectorMetadataSchema`.
- `modules/rag/src/main/scala/scholarchain/rag/context/SemanticContext.scala:16` imports the same `VectorMetadataSchema`.
- `modules/rag/src/main/scala/scholarchain/rag/render/FilterIds.scala:8` imports the same `VectorMetadataSchema`.

The rule is the module boundary table in CLAUDE.md: "`rag` | `core`, `storage` (ports only)". The build cannot enforce it, because `build.sbt:208` gives `rag` the whole `storage` project, so `sbt check` passes anyway.

**Concrete failure:** say storage-engineer renames or retypes a storage-internal symbol, such as `VectorMetadataSchema.WindowStart`. That change stays inside storage's own files, but it breaks rag's window filter (`SemanticRetriever.scala:47-59`). It also breaks rag's window check in the context builder (`SemanticContext.scala:252-259`). Every hit would then be dropped as `IDENTITY_MISMATCH`, or the window filter would be wrong.

**Fix options:**
- storage-engineer exposes the metadata key names and the cross-check limits through `scholarchain.storage.ports`, and rag-engineer switches the imports. The owner of record is rag-engineer.
- Or the human decides the current use is acceptable, and factory-engineer amends the boundary rule.

### Gate (spec lines 1475 to 1483)
- **Same key cannot silently refer to different text: met.** Vector keys are derived only from the document identity, not the text (`VectorKeys.scala:31-56`). Before any write or model call, `VectorWriter.compare` (`VectorWriter.scala:376-397`) returns KEY_CONFLICT for changed text and MODEL_VERSION_CONFLICT for a new model, and the stored vector is kept. The embedding input is a pure function of the text (`DocumentRenderer.scala:337-339`, `EmbeddingInput.scala:24-25`). `KeyTextIntegritySpec` checks all of this, including crash-and-rerun cases.
- **Model version stored: met.** It goes into the vector metadata (`VectorWriter.scala:511`). Startup refuses to run if the version is missing or too long (`EmbeddingQueue.scala:129-139`). The version string names the model ID, dimensions, normalization and input rule (`EmbeddingModelVersion.scala`, `TitanModelBinding.problems`).
- **Text fetchable through its ordinary S3 pointer: met.** The text object is written before PutVectors (`VectorWriter.scala:287-305`). Query hits resolve the text key against the curated bucket (`BoundedVectorQuery.scala:129`). The context builder and the live smoke both check the SHA-256 of the fetched text (`SemanticContext.scala:224-236`, `EmbeddingIngestion.scala:534-548`).
- **Retrieval smoke tests: present and not trivially passing.** Local runs require an exact top-1 win with no ties; live runs require the hit within top k (`RetrievalSmoke.scala:198-223`). Your relayed result of 9/9 passed and 45/45 texts verified is consistent with this; I did not see that run myself.
- **Counts, paths, components and bridge metrics come from the stores: met.** Metric values are kept out of the embedding input (`EmbeddingInput.scala:14-17`). Every fact must cite a table with a known origin (`RenderedDocument.scala:34-55`). The context marks store facts "cite only after store verification" and distances "ranking only", and the prompt fragment `prompts/semantic-context-v1.md` states the same rules. `MetricsNotFromSimilaritySpec` covers it.
- **Cost and object counts reported: met.** Request, byte and object counts and the cost estimate are emitted in `EmbeddingIngestion.scala:468-497` and `689-810` and in the script's DONE line. Cost is UNPRICED when no prices are set.

### Constitution
Apart from the finding, I found no major problems with:
- **Ownership:** each changed path sits under its owner's directory.
- **Configuration:** values are external, and the only account IDs are the `000000000000` dummies in the example files.
- **Secrets:** none. Credentials come only from the named profile, and the script refuses to run if key environment variables are set.
- **Untrusted text:** handled by `UntrustedText`, the JSON-escaped document format, and `HostileTextSpec`.
- **Bounds:** queue, time budget, per-run items, top-k and context sizes are all bounded.
- **Provenance:** recorded on text objects, vector metadata and ledger items.

The `project/Versions.scala` change is comment-only, as stated.

### Limits of this review
- I could not diff against 29bc2bc, so I reviewed the changed files as they now stand.
- I could not tell which agent made the `project/Versions.scala` comment change. If it was dependency-updater, the section 4 rule rejects it, because only version literals may change.
- About 140 tests were reported as canceled in `sbt check`. The Spark and Hadoop runtime specs skip themselves on Windows, so the Phase 8 Spark change (`PipelineSpec` INSTITUTION summaries) was not exercised there. The rag fixture shows the real run 9f597a61 does contain INSTITUTION summaries.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 8 independent read-only code review (uncommitted tree vs 29bc2bc): core, spark, rag, storage, services, build.sbt, project/Versions.scala, scripts/run-embedding-ingestion.sh, infra/runs/embedding-ingestion.example.conf, tests/contracts (embedding/**, storage/StorageKit.scala), prompts/semantic-context-v1.md, prompts/schemas/semantic-context-v1.schema.json; checked against docs/course/spec.md lines 1475-1483 and the constitution.
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] modules/rag/src/main/scala/scholarchain/rag/retrieval/SemanticRetriever.scala:7, modules/rag/src/main/scala/scholarchain/rag/context/SemanticContext.scala:16, modules/rag/src/main/scala/scholarchain/rag/render/FilterIds.scala:8, modules/rag/src/main/scala/scholarchain/rag/RagSettings.scala:12 - rag imports storage internals (scholarchain.storage.vectors.VectorMetadataSchema, scholarchain.storage.config.{BedrockLimits, S3VectorsSettings}) although CLAUDE.md allows rag to depend on storage through ports only; failing input: storage-engineer renames or retypes VectorMetadataSchema.WindowStart or WindowEnd (a change inside storage's own files) - impact: the module-boundary invariant is broken without any build or test catching it (build.sbt:208 gives rag the whole storage project); a storage-internal change silently breaks rag's window filter (SemanticRetriever.scala:47-59) and context window check (SemanticContext.scala:252-259), so every hit is dropped as IDENTITY_MISMATCH or the window filter is wrong - owner: rag-engineer (remove the internal imports; storage-engineer exposes the metadata key names and cross-check limits through scholarchain.storage.ports; if the human accepts the current use, factory-engineer amends the boundary rule instead)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Gate items checked by reading the code: key/text integrity (VectorKeys.scala:31-56, VectorWriter.scala:376-397), model version stored (VectorWriter.scala:511, EmbeddingQueue.scala:129-139), S3 pointer fetch with SHA-256 check (VectorWriter.scala:287-305, BoundedVectorQuery.scala:129, SemanticContext.scala:224-236, EmbeddingIngestion.scala:534-548), retrieval smoke assertions (RetrievalSmoke.scala:198-223), metrics kept out of similarity (EmbeddingInput.scala:14-17, RenderedDocument.scala:34-55, prompts/semantic-context-v1.md), cost and object counts (EmbeddingIngestion.scala:468-497, 689-810). modules/core is unchanged per the session-start git status. project/Versions.scala change is comment-only. No secrets or real account IDs found.
ASSUMPTIONS: No diff was available, so I reviewed the current contents of every changed file in the work order and checked findings against those contents. The AWS-run evidence relayed by the orchestrator is context only and was not verified. The core-unchanged conclusion rests on the session-start git status, not on a command I ran.
RISKS: The Spark runtime tests skip themselves on Windows, so the Phase 8 Spark change (PipelineSpec INSTITUTION summaries) was not exercised by the reported sbt check. The author of the Versions.scala comment change is unknown; if it was dependency-updater, the section 4 rule rejects it.
MANUAL ACTION REQUIRED: Human decides whether to route the major finding to rag-engineer (with storage-engineer exposing port-level constants) or to ask factory-engineer for a boundary amendment.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator routes the major finding; the owner's fix needs `sbt check` and a re-review.
```

---

## Part 1: storage-engineer (verbatim)

The boundary repair is done inside `modules/storage`. Rag now has a ports-only surface to use instead of the storage internals. `sbt check` exited 0 after my last change: 2424 tests reported, 2284 succeeded, 0 failed, 0 errors, 140 canceled. That is the previous result (2417 / 2277 / 0 / 140) plus the 7 new tests. The 140 canceled are the Spark fixture tests, which are skipped by design on Windows.

**What changed**
- **One definition of the schema names.** The new object `scholarchain.storage.ports.VectorMetadataKeys` now holds the schema version, all 18 metadata key names, the six key sets, and the size estimate (`valueBytes`, `sizes`, `utf8Bytes`). It is SDK-free. `VectorMetadataSchema` keeps its public names but each one now just points at the port object, and its size functions call the port's. No key value, schema version, encode/decode rule or budget rule changed.
- **Read-only views of the limits.** New traits in `StorageLimits.scala`:
  - `VectorStoreLimits`: `maxMetadataBytes`, `maxFilterableMetadataBytes`, `maxMetadataKeys`, `maxListValues`, `maxValueBytes`, `maxTextBytes`, `maxTopK`, `indexes: Vector[VectorIndexView]`.
  - `VectorIndexView`: `logicalName`, `documentTypes`, `dimension`.
  - `EmbeddingLimits`: `maxInputChars`, `allowedDimensions`.
- **The config classes implement those views.** `S3VectorsSettings`, `VectorIndexSettings` (which gains `def dimension = spec.dimension`) and `BedrockLimits` implement them. Fields, config keys and parsing are unchanged. So `services/ingestion/Startup.scala:95-96` keeps compiling with no edit once rag changes its parameter types.

**Port symbols rag-engineer should use (part 2)**
- `SemanticRetriever.scala:7`, `SemanticContext.scala:16`, `FilterIds.scala:8`: replace `import scholarchain.storage.vectors.VectorMetadataSchema` with `import scholarchain.storage.ports.VectorMetadataKeys`. The member names are the same:
  - `WindowStart`, `WindowEnd`, `DocType`, `SubjectId`, `Sources`, `ResearcherIds`, `CommunityIds`, `TopicIds`, `InstitutionIds`.
  - `VectorMetadataSchema.sizes(m, Set.empty)` becomes `VectorMetadataKeys.sizes(m, Set.empty)`.
  - If needed, there is also `Version`, the other key names, `NonFilterableKeys`, `FilterableKeys` and `AllKeys`.
- `RagSettings.scala:12`: replace `import scholarchain.storage.config.{BedrockLimits, S3VectorsSettings}` with `import scholarchain.storage.ports.{EmbeddingLimits, VectorStoreLimits}`.
  - `crossCheck(rag, vectors: S3VectorsSettings)` becomes `crossCheck(rag, vectors: VectorStoreLimits)`.
  - `i.spec.dimension` becomes `i.dimension`. `i.logicalName`, `i.documentTypes` and the `vectors.max*` fields stay as they are.
  - `crossCheckEmbedding(rag, bedrock: BedrockLimits)` becomes `crossCheckEmbedding(rag, bedrock: EmbeddingLimits)`.
- **Rag tests** (`RagTestSupport`, `EmbeddingPolicySpec`, `DocumentTemplatesSpec`, `FilterIdsSpec`, `RetrievalSmokeSpec`) still use storage internals: `VectorMetadataSchema.encode`/`decode`/`budgetProblems`, `VectorMetadata`, `VectorKeys`, `S3VectorsSettings(...)`, `S3VectorsSettings.RequiredIndexes`, `BedrockLimits(...)`, `RetryPolicy`. I added no port for these because they are behaviour, not constants. Whether test code is held to the ports-only rule is for the orchestrator or code-reviewer to decide. Where tests only use keys, they can switch to `VectorMetadataKeys`.

**The feature test.** `StoragePortSurfaceSpec` has 7 tests:
- The port keys and version equal their literal wire strings, and the key sets are checked exactly.
- Every `VectorMetadataSchema` name and set equals the port's.
- `encode` emits exactly `AllKeys`, with the value types the port's key sets say; decode round-trips the encoded sample back to the original.
- A window read on the port keys gives "2001-2002".
- The port's size estimate equals the schema's, plus a hand-computed UTF-8 case.
- The `VectorStoreLimits` and `EmbeddingLimits` views equal the loaded config values, index by index.

Because the schema now delegates, the schema-versus-port check would pass on its own even after a rename. The literal wire-value test is the one that actually catches a rename or retype.

No AWS calls or integration profile were used; this is a code-only boundary change, so no service limits needed checking and nothing needs cleanup. Other uncommitted storage changes already in the working tree (RunLedgerTable, S3VectorsManifestLoader, VectorWriter and others) are not mine and were left alone.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 8 repair-01, part 1 of 2 (human decision option (a)): expose the vector metadata keys and the limits rag cross-checks through scholarchain.storage.ports, one source of truth, add a test that pins them, no behavior change.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\VectorMetadataKeys.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\StorageLimits.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\ports\StoragePortSurfaceSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\vectors\VectorMetadataSchema.scala (names point at VectorMetadataKeys; valueBytes/sizes/bytes call the port; StandardCharsets import removed)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala (VectorIndexSettings extends VectorIndexView with def dimension = spec.dimension; S3VectorsSettings extends VectorStoreLimits; import)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\EmbeddingQueueSettings.scala (BedrockLimits extends EmbeddingLimits; import)
COMMANDS RUN:
  sbt -batch "fmt" "storage/testOnly scholarchain.storage.ports.* scholarchain.storage.vectors.* scholarchain.storage.config.*" -> success, 60 tests, 60 succeeded, 0 failed
  sbt -batch check -> exit 0, "all check steps passed; updated .claude/.last-test-run", 0 [error] lines
TEST RESULTS: sbt check: 2424 reported, 2284 succeeded, 0 failed, 0 errors, 140 canceled (Spark fixtures canceled on Windows by design). Previous: 2417/2277/0/140; the difference is the 7 new StoragePortSurfaceSpec tests.
VALIDATION RESULTS: scalafmt check passed inside sbt check; rag and services compile unchanged against the new code.
ASSUMPTIONS: The ports-only rule applies to rag main sources; rag test use of storage internals is for the orchestrator or code-reviewer to rule on. Each limits view exposes only the bounds rag reads plus maxMetadataBytes and maxMetadataKeys (budget values from the same config section).
RISKS: The schema-versus-port equality test passes by construction because the schema delegates; the literal wire-value test is the real drift guard. Until part 2 lands, rag still imports the internals, so the review finding stays open.
MANUAL ACTION REQUIRED: None. Changes are uncommitted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Part 2 by rag-engineer (switch the imports as listed above), then sbt check, then code-reviewer re-review of the boundary finding.
```

---

## Part 2: rag-engineer (verbatim)

I switched the four rag main imports to the storage ports surface, and `sbt check` passed after the last change. Counts match the previous run exactly: exit 0, 2424 reported, 2284 succeeded, 0 failed, 140 canceled.

**Imports in modules/rag/src/main, before and after**

Before, four imports reached storage internals:
- `rag/retrieval/SemanticRetriever.scala:7`: `import scholarchain.storage.vectors.VectorMetadataSchema`
- `rag/context/SemanticContext.scala:16`: `import scholarchain.storage.vectors.VectorMetadataSchema`
- `rag/render/FilterIds.scala:8`: `import scholarchain.storage.vectors.VectorMetadataSchema`
- `rag/RagSettings.scala:12`: `import scholarchain.storage.config.{BedrockLimits, S3VectorsSettings}`

All other storage imports were already under `scholarchain.storage.ports`: `SummaryContentProvider`, `EmbeddingCheck`, `FilterIds:7`, `RetrievalSmoke`, `SemanticContext:9`, `LocalHashingEmbedder`, `SemanticRetriever:6`, `SummaryFacts`, `DocumentRenderer` and `LabelIndex`.

After, these three searches return nothing:
- `grep -rn "import scholarchain\.storage\." modules/rag/src/main | grep -v "scholarchain\.storage\.ports"`
- `grep -rn "VectorMetadataSchema\|BedrockLimits\|S3VectorsSettings\|spec\.dimension" modules/rag/src/main`
- `grep -rn "scholarchain.storage.config\|scholarchain.storage.vectors" modules/rag/src/main`

No symbol was missing from the ports, so nothing is blocked on storage-engineer.

**Changes (all under modules/rag/src/main/scala/scholarchain/rag/)**
- In `SemanticRetriever.scala`, `SemanticContext.scala` and `FilterIds.scala`, the import is now `scholarchain.storage.ports.VectorMetadataKeys`, and every `VectorMetadataSchema.X` reference is `VectorMetadataKeys.X`. That includes `VectorMetadataKeys.sizes(m, Set.empty)._2` in `FilterIds`.
- In `RagSettings.scala`, the import is now `scholarchain.storage.ports.{EmbeddingLimits, VectorStoreLimits}`.
  - `crossCheck(rag, vectors: VectorStoreLimits)` now uses `i.dimension` (two places, the check and its message).
  - `crossCheckEmbedding(rag, bedrock: EmbeddingLimits)` changed only its parameter type.

The new import is on its own line, next to the existing `ports.{...}` import, in each file. scalafmt accepted this. Behavior, templates, versions and formatting are unchanged. Nothing outside modules/rag was edited, and services' `Startup.scala` compiled unchanged.

**Test files that still import storage internals (allowed by the work order)**
- `modules/rag/src/test/scala/scholarchain/rag/embedding/EmbeddingPolicySpec.scala:8`: `import scholarchain.storage.config.BedrockLimits`
- `modules/rag/src/test/scala/scholarchain/rag/RagTestSupport.scala:14`: `import scholarchain.storage.config.{S3VectorsSettings, VectorColumns, VectorIndexSettings}`
- `modules/rag/src/test/scala/scholarchain/rag/RagTestSupport.scala:16`: `import scholarchain.storage.vectors.{VectorKeys, VectorMetadata, VectorMetadataSchema}`
- `modules/rag/src/test/scala/scholarchain/rag/render/DocumentTemplatesSpec.scala:8`: `import scholarchain.storage.vectors.{VectorKeys, VectorMetadata, VectorMetadataSchema}`
- `modules/rag/src/test/scala/scholarchain/rag/render/FilterIdsSpec.scala:8`: `import scholarchain.storage.vectors.{VectorMetadata, VectorMetadataSchema}`

```text
STATUS: COMPLETE
OWNER: rag-engineer
WORK ORDER: Phase 8 repair-01, part 2 of 2 (human decision option (a)): switch rag main-source imports of storage internals to the storage ports surface (VectorMetadataKeys, VectorStoreLimits, EmbeddingLimits).
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\retrieval\SemanticRetriever.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\context\SemanticContext.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\render\FilterIds.scala
  C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\RagSettings.scala
COMMANDS RUN:
  grep of modules/rag/src/main for storage imports before the change (results above)
  sed import and identifier substitutions in the four files
  grep of modules/rag/src/main after the change (no non-ports storage imports, no remaining VectorMetadataSchema, BedrockLimits, S3VectorsSettings or spec.dimension)
  sbt -batch check (one sbt process, run once after the last source change), log at C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\13ea8dd0-01ec-4117-a01f-e38f96a7f8e7\scratchpad\check.log
TEST RESULTS: sbt check exit 0 ("[success] Total time: 40 s"). Ten "Tests:" summary lines, which sum to 2284 succeeded, 0 failed, 140 canceled, 0 ignored, 0 pending, 2424 reported. Identical to the previous result.
VALIDATION RESULTS: scalafmt check passed, including "Checking 4 Scala sources (...\modules\rag)". The log shows "all check steps passed; updated ...\.claude\.last-test-run". services compiled without changes.
ASSUMPTIONS: The ports views (VectorStoreLimits.indexes: Vector[VectorIndexView] with logicalName, documentTypes and dimension; EmbeddingLimits.maxInputChars and allowedDimensions; VectorMetadataKeys members) hold the same values as the internals they replace, as storage-engineer stated in part 1. Because the counts are unchanged, behavior is unchanged.
RISKS: Low. The rag test sources still depend on storage internals (five imports listed above), as the work order allows. If test sources must also be ports-only, that needs a later work order.
MANUAL ACTION REQUIRED: None. Changes are left uncommitted for the human to commit.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of repair-01 (parts 1 and 2), then the Phase 8 human gate.
```

---

## Re-review: code-reviewer (verbatim)

Phase 8 repair-01 re-review. I checked only the fix and found no critical or major findings. Verdict: APPROVE.

1. **No storage internals left in rag main.** A grep of `modules/rag/src/main` for `scholarchain.storage.(config|vectors|bedrock|embedding|loaders|items|rows|retry|...)`, `VectorMetadataSchema`, `BedrockLimits`, `S3VectorsSettings`, and wildcard `scholarchain.storage._`/`.*` imports found nothing. Every storage import in main is now from `scholarchain.storage.ports`:
   - `SemanticRetriever.scala:7`, `SemanticContext.scala:16` and `FilterIds.scala:8` import `ports.VectorMetadataKeys`.
   - `RagSettings.scala:12` imports `ports.{EmbeddingLimits, VectorStoreLimits}`.
   - The `crossCheck` signature (RagSettings.scala:270) and the `crossCheckEmbedding` signature (RagSettings.scala:309) use the traits and only read members that the traits declare.

2. **The port is SDK-free, the single source of truth, and nothing changed.**
   - `ports/VectorMetadataKeys.scala` imports only `java.nio.charset.StandardCharsets` and the same-package `MetadataValue`.
   - `ports/StorageLimits.scala` has no imports.
   - `vectors/VectorMetadataSchema.scala:73-100` now only aliases the port: every key, the version, and all six key sets. `valueBytes`, `sizes` and `bytes` (lines 230, 233-234, 260) delegate to `K.valueBytes`, `K.sizes` and `K.utf8Bytes`.
   - The port keeps the same size rule: key plus value UTF-8 bytes, 8 per number, 1 per boolean, list elements summed.
   - `decode` and `budgetProblems` still take `S3VectorsSettings` and read the same configured fields, so the enforcement logic is unchanged.
   - The 18 key literals and the version in the port match the field table in the `VectorMetadataSchema` scaladoc (lines 37-61).
   - No limit values moved. The traits are abstract members only, implemented by the existing case-class fields:
     - `S3VectorsSettings ... extends VectorStoreLimits` (StorageLoaderSettings.scala:278-298).
     - `VectorIndexSettings ... extends VectorIndexView` with `def dimension: Int = spec.dimension` (lines 220-228).
     - `BedrockLimits ... extends EmbeddingLimits` (EmbeddingQueueSettings.scala:76-82).
   - I could not see a git diff of the pre-fix literals. Unchanged values rest on the scaladoc table plus the literal-pinning test below.

3. **The spec does catch a rename or retype.** In `modules/storage/src/test/scala/scholarchain/storage/ports/StoragePortSurfaceSpec.scala`:
   - **Rename:** test "the port keys are exactly the vector-metadata-v1 wire names" (lines 40-71) compares each port key to a hard-coded wire literal, plus the version and the String, Number and List key sets. Renaming any key or the version fails it. Because the schema aliases the port, the same test also covers a rename made through the internals.
   - **Retype:** test "what the encoder writes is described by the port keys, with the port's value types" (lines 103-114) asserts that the encoded key set equals `AllKeys`, and that each String, Number or List key encodes to `MetadataValue.Str`, `Num` or `StrList`. It also checks the decode round trip.
   - Other coverage:
     - Line 73 checks that schema and port agree.
     - Line 126 checks the size estimate against hand-computed byte counts.
     - Lines 147 and 164 check that the limits views report the configured values.

4. **Ownership is correct and there is no cycle.**
   - All new and changed files are under `modules/storage/**` (storage-engineer) or `modules/rag/**` (rag-engineer).
   - The `ports` package imports only `scholarchain.core` and the JDK. It does not import `storage.config` or `storage.vectors`.
   - Only config and vectors depend on ports, so the dependency points one way.
   - No new module dependency was added: rag already depended on storage.

5. **Rag test sources still use storage internals.** The files are RagTestSupport.scala:14,16, EmbeddingPolicySpec.scala:8, DocumentTemplatesSpec.scala:8 and FilterIdsSpec.scala:8. I judge this neither critical nor major, so it is not a finding:
   - The "ports only" rule protects rag's production dependency boundary, and test code ships in no artifact.
   - These tests build real storage values (`S3VectorsSettings`, `BedrockLimits`) to pass into the new traits, and they encode fixtures with the real `VectorMetadataSchema`. That ties rag's tests to storage's actual wire format and enforced bounds, which is the drift protection you want.
   - The cost is compile-time coupling: a refactor of storage internals could break rag tests, but never rag main. If you want stricter enforcement later, a build-level or ArchUnit-style check on main only would do it. That is optional.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 8 repair-01 re-review, fix only (rag main imports of storage internals switched to storage ports)
VERDICT: APPROVE
FINDINGS:
  - none (no critical or major findings)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer); sbt check exit 0 (2424 reported, 2284 succeeded, 0 failed, 140 canceled) is relayed by the orchestrator, not verified by me
VALIDATION RESULTS: grep of modules/rag/src/main shows only scholarchain.storage.ports imports; ports package imports only core and the JDK; VectorMetadataSchema aliases every key, key set, the version and the size helpers to VectorMetadataKeys; the settings case classes implement the new traits with their existing fields; StoragePortSurfaceSpec pins the wire literals and value types
ASSUMPTIONS: The pre-fix key literals equal the current ones. I could not view a git diff; this rests on the unchanged VectorMetadataSchema scaladoc field table and the literal-pinning test.
RISKS: The rag test sources still compile against storage internals (config.S3VectorsSettings, config.BedrockLimits, vectors.VectorMetadataSchema/VectorKeys/VectorMetadata, config.VectorColumns/VectorIndexSettings). This is test-only coupling, not a production boundary breach.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 8 repair-01

Files reviewed:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\VectorMetadataKeys.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\StorageLimits.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\vectors\VectorMetadataSchema.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\EmbeddingQueueSettings.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\ports\StoragePortSurfaceSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\rag\src\main\scala\scholarchain\rag\RagSettings.scala
