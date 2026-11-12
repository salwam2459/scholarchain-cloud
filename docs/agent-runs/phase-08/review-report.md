# Phase 8: review report

The `code-reviewer` final report for the one independent Phase 8 review, verbatim. Verdict REQUEST_CHANGES with one major finding and no critical ones. The finding was repaired and re-reviewed with verdict APPROVE; the repair reports and the re-review are in `repair-01.md`.

Review scope given by the human:
- Everything changed in Phase 8 across `modules/core`, `modules/spark`, `modules/rag`, `modules/storage`, `modules/services`, `build.sbt`, `scripts/run-embedding-ingestion.sh`, `infra/runs/embedding-ingestion.example.conf` and `tests/contracts`.
- Checked against the Phase 8 gate (spec lines 1475 to 1483).

The orchestrator also listed `project/Versions.scala` (comment-only change) and the new `prompts/semantic-context-v1.md` and `prompts/schemas/semantic-context-v1.schema.json`. The human told the reviewer to report only critical and major findings, and to leave out the accepted known limits and low risks.

The reviewer could not tell which agent made the `project/Versions.scala` comment change. It was build-engineer, in step 2 (see `agent-report.md`), which owns the structure of that file.

---

## code-reviewer final report (verbatim)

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
