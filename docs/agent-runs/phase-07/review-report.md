# Phase 7: review report

The `code-reviewer` final report for the one independent Phase 7 review, verbatim. Read only, with no repair loop: there were no critical or major findings.

Review scope given by the human: everything changed in Phase 7 across `modules/core`, `modules/spark`, `modules/storage`, `build.sbt`, and any config files touched, checked against the Phase 7 gate (spec lines 1424 to 1432). The orchestrator also listed `tests/contracts/.../storage/` and `project/Versions.scala`, which changed in the phase. The human told the reviewer to report only critical and major findings and to leave out the accepted known limits listed in the work order.

---

## code-reviewer final report (verbatim)

## Phase 7 independent code review

**Verdict: APPROVE.** I found no critical or major defect that I could confirm in the file contents. I read and ran nothing beyond the files.

### Gate check (spec lines 1424–1432)

1. **Long text is not stuffed into vector metadata.**
   - `VectorWriter` (`modules/storage/src/main/scala/scholarchain/storage/vectors/VectorWriter.scala`, lines 346–385) writes the text to the S3 semantic-context zone first. The text object is create-only and named by its hash.
   - The vector metadata carries only `textKey` and `textSha256`.
   - `VectorMetadataSchema.decode` and `budgetProblems` refuse values over `max-value-bytes` and maps over the metadata-key and metadata-byte budgets. Nothing is truncated.
2. **Neptune graph identifiers match Spark output identifiers.**
   - `GraphValidator` (lines 106–116) uses the exported core IDs unchanged.
   - Edge IDs are `GraphEdgeId.of(type, from, to, policyVersion, sourceEvidence)`. Spark's own coauthor `edgeId` is kept as `sourceEvidence`, so `GraphRecords.edgeIdProblem` can recompute every edge ID.
3. **COAUTHORED_WITH edges trace to supporting work evidence.**
   - `evidenceProblem` (`GraphValidator.scala` lines 436–493) checks, for each coauthor edge:
     - the pointer equals `CoauthorEdgeId.of(A, B, window, policy)`;
     - the support table has rows for it;
     - the number of distinct supporting works equals `jointPublicationCount`;
     - every supporting work is an accepted WORK node that both endpoints authored in that window;
     - the first and last collaboration years match the works' years.
   - The edge carries `evidenceTable`, and the `coauthor-edge-evidence` read template returns it.
4. **DynamoDB keys support the stated access patterns.**
   - `Tables.scala` (lines 29–75) lists the access patterns for all five tables, and every one is a GetItem on the full key or a Query on the partition key.
   - Conditional create uses `attribute_not_exists` (`ConditionalItemWriter`).
   - Only QuerySession has a TTL.
   - Key components are checked for the `#` separator (`EntityLinkCacheTable` line 108, `ArtifactRegistryTable` line 111).
   - `ItemKeyScan` re-checks `duplicateItemKeys = 0` in v2 manifests rather than trusting it.
5. **Loaders are idempotent.**
   - S3 objects are written after a HEAD, then with `If-None-Match`, and the hash is compared on conflict.
   - Neptune staged files are create-only, and each completed part gets a create-only completion marker.
   - ArtifactRegistry writes are conditional creates.
   - Vector writes compare the stored text hash and model version first; anything else is a KeyConflict and the stored vector is kept.
   - `tests/contracts/.../IdempotentReloadSpec.scala` checks for zero extra writes, compares store snapshots, and counts bulk-load requests, so it would fail if reloads wrote again.
6. **AWS integration tests are bounded and separately enabled.**
   - All four `*IntegrationSpec` files carry the `RequiresAws` tag, which `build.sbt` line 47 excludes from test runs.
   - They also need `SCHOLARCHAIN_STORAGE_IT_PROFILE`, and each is bounded (for example, one allowlisted read of at most one row).
   - Running them is deferred to Phase 12, as already accepted.

### Repository invariants

- **core on Scala 3 and 2.12:** no `enum`, `given`/`using`, opaque types, extension methods or `derives` in `modules/core/src/main`. Codecs use `macroRW` and `@upickle.implicits.key`.
- **AWS SDK confinement:**
  - SDK imports appear only in the `s3`, `dynamodb`, `neptune` and `s3vectors` adapter files of the storage module and their specs.
  - `build.sbt` adds the SDK only to `storage`, with the async and Apache HTTP clients excluded.
  - No module depends on a forbidden module.
- **No hardcoding:** every bound, table name, window, index spec and role ARN comes from config. Loading refuses the `__UNSET__` placeholder (fails closed).
- **No secrets:** the only ARNs are the dummy account `000000000000` in test fixtures. Clients use the default credential chain.
- **Untrusted text and the Cypher guard:**
  - The six read templates are fixed text and every value is passed as a checked parameter.
  - `CypherGuard` refuses mutating keywords, non-ASCII outside literals, unsupported escapes, nested comments and U+2028/U+2029 (I confirmed these are the real characters at line 60).
  - DynamoDB expressions use only placeholders.
  - Vector filters are built only through `VectorFilters.render`.
- **Provenance:** `ItemProvenance` goes on every item, `ObjectProvenance` on every object, and the run manifest's provenance on every registration. Ledger events record subject, target and run.
- **Ownership:** all changes are inside `modules/core` (domain-engineer), `modules/spark` (spark-engineer), `modules/storage` (storage-engineer), `tests/**` (test-engineer), and `build.sbt` plus `project/Versions.scala` (build-engineer).

### Risks (not findings: each depends on service behaviour I could not verify, or is not a gate defect)

- **Neptune `LOAD_COMPLETED` error counts are not checked.** `LoadJobPoller.scala` line 55 and `NeptuneManifestLoader.scala` line 271 treat `LOAD_COMPLETED` as success without looking at `parsingErrors`, `insertErrors` or `datatypeMismatchErrors`. If Neptune can report `LOAD_COMPLETED` with errors when `fail-on-error = false`, a partial load would be marked as done and registered. Suggestion for storage-engineer: require zero error counts, or require `fail-on-error = true`.
- **A retried `StartLoaderJob` could start a second job** after a timeout where the first request did arrive. Stable IDs make that harmless, but it costs load time.
- **The S3 staging loader copies only the Parquet files and the three descriptors, not the JSON Lines copies.** The row loaders read from the Spark output root (`ObjectStoreRunDirectory`), so this is fine as long as that root is kept.
- **A table with many files could exceed `max-item-bytes` in ArtifactRegistry**, because the full table description JSON goes in one item. Over the limit, the registration is rejected and the load reports Incomplete; nothing is lost.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 7 independent code review (storage adapters and loading; core v2 manifest contracts; Spark v2 export; build and AWS SDK v2 2.57.11)
VERDICT: APPROVE
FINDINGS:
  - none at critical or major severity
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: All six Phase 7 gate items confirmed in source: vector metadata holds references only (VectorWriter.scala 346-385, VectorMetadataSchema); Neptune IDs are the Spark IDs and edge IDs can be recomputed (GraphValidator.scala 106-116, 344; NeptuneCsv GraphRecords.edgeIdProblem); coauthor evidence is resolved against the support table, AUTHORED edges and years (GraphValidator.scala 436-493); DynamoDB keys and access patterns are documented and conditional (Tables.scala, ConditionalItemWriter.scala); loaders are create-only, marker-skipped or hash-compared (VersionedObjectWriter, NeptuneManifestLoader, ArtifactRegistryTable, VectorWriter); integration specs are tagged RequiresAws, excluded at build.sbt:47 and gated on SCHOLARCHAIN_STORAGE_IT_PROFILE. Invariants checked: no forbidden Scala 3 constructs in core; AWS SDK imports only in the storage adapter files; no hardcoded buckets, endpoints, ARNs or bounds; no secrets; Cypher guard, DynamoDB placeholders and vector filter builder treat values as data; changes stay inside owned paths.
ASSUMPTIONS: The work order's statements about the real-run probe (0 rejects), duplicateItemKeys 0, PUBLISHED_IN policyVersion non-null, and the passing sbt check are taken as given and were not rechecked.
RISKS: (1) NeptuneManifestLoader.scala:271 and LoadJobPoller.scala:55 accept LOAD_COMPLETED without checking parsingErrors, insertErrors or datatypeMismatchErrors; if Neptune reports LOAD_COMPLETED with errors when fail-on-error=false, a partial load is marked and registered (service behaviour UNVERIFIED; owner storage-engineer). (2) A StartLoaderJob retried after a lost response may start a duplicate job; stable IDs make it harmless but it costs time. (3) S3StagingLoader stages Parquet files and descriptors but not the JSON Lines copies; row loaders depend on the Spark output root staying in place. (4) An ArtifactRegistry item holds the full ExportTable JSON; a table with many files may exceed max-item-bytes, which fails closed as Incomplete.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 7 (docs/agent-runs/phase-07/human-gate.md)
```
