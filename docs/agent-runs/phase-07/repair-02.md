# Phase 7 repair 02: Spark v2 export, JSON Lines copy, five vector indexes

- **Findings:** storage-engineer, chunks B to D (see `agent-report.md`). Decided by the human in the second message of the phase as real defects, not new scope:
  1. Unique DynamoDB row keys for path-queries, path-evidence and researcher-temporal-changes (spark-engineer).
  2. A policy version column on PUBLISHED_IN rows (spark-engineer).
  3. A JSON Lines copy written alongside Parquet, after domain-engineer allows the format in core.
  4. Core `storage.vector-index` must support all five indexes (domain-engineer and storage-engineer).
- **Accepted by the human, not repaired:** LoadManifest and ReproductionManifest do not carry the generic provenance shape. AFFILIATED_WITH, HAS_TOPIC, RESOLVES_TO, DERIVED_FROM and SUPPORTED_BY stay a known limit.
- **Owners and order:** domain-engineer (core contract) → storage-engineer (config) → test-engineer (contract-test kit) → spark-engineer (export, then a full WSL rerun) → domain-engineer (fixture resync) → storage-engineer (v2 loaders, JSON Lines reader, Neptune load check).

## Rerun evidence

| Part | Owner | Result |
|---|---|---|
| 1 | domain-engineer | Core v2 contract done; core3 and core2_12 629/629; `sbt check` failed at storage test compile (`StorageLoaderSettingsSpec.scala:162`), routed to storage-engineer |
| 2 | storage-engineer | Five-index config adopted; storage 234/234; `sbt check` failed at contract-test compile (`StorageKit.scala:135`), routed to test-engineer |
| 3 | test-engineer | `sbt check` exit 0: 2159 reported, 2029 succeeded, 0 failed, 130 canceled |
| 4 | spark-engineer | v2 export; WSL sparkAnalytics 97/97, sparkFixtureTests 34/34; Windows `sbt check` rc=0. The orchestrator sent it back to run the full real-data rerun, which it had skipped |
| 4, rerun | spark-engineer | Full WSL rerun rc=0 on the first attempt, 0 integrity violations, duplicateItemKeys 0, 0 PUBLISHED_IN rows without a policy version |
| 5 | domain-engineer | Real v2 manifests decode in core unchanged; fixtures resynced; `sbt check` exit 0 |
| 6 | storage-engineer | v2 loaders and JsonLinesRowSource; Neptune load check against fixed PUBLISHED_IN rows; `sbt check` exit 0 after the last source change, 0 failed |

The reports follow, verbatim and in the order they were delivered.

---

## Part 1: domain-engineer (verbatim)

## Summary

The three core contract fixes are done. Core passes on both Scala builds: core3 (3.3.6) and core2_12 (2.12.18) each ran 629 tests, all passed. **The full `sbt check` failed**, and core cannot fix it. The failure is a single compile error in a test file that storage-engineer owns. It comes directly from the config change you asked for, and the marker file was not updated.

```
[error] modules/storage/src/test/scala/scholarchain/storage/config/StorageLoaderSettingsSpec.scala:162:86
  StorageSettings("raw-b", "sample-b", "curated-b", "neptune", "prefix", "vec-b", "vec-i")
  Found: ("vec-i" : String)  Required: scholarchain.core.config.VectorIndexNames
[error] (storage / Test / compileIncremental) Compilation failed
```

The one-line fix for storage-engineer: replace `"vec-i"` with `VectorIndexNames("i1","i2","i3","i4","i5")` and import `scholarchain.core.config.VectorIndexNames`. I did not keep a compatibility overload for the old single string, because it would keep the one-index contract alive.

To check that nothing else broke, I ran `storage/compile`, `contractTests/Test/compile`, and the tests of hadoop, entityResolution, sparkAnalytics, rag, services and sparkFixtureTests. All succeeded with 0 failures. The canceled tests were AWS/environment-gated.

## Task 1: JSON Lines copy in the load manifest

**Choice: a mirror object attached to the Parquet table (`ExportTable.jsonLines`), not a second `jsonl` table entry.**
- A separate entry would duplicate every mapping field and column schema.
- It would break the rule that table names are distinct within a group.
- Loaders would need pairing logic, and the copy could drift from its sibling.
- As a mirror, the copy inherits `columns`, `keyColumns`, `partitionColumn` and the mapping fields. It can be checked against its sibling inside one object. Every mapped table and every S3 object (including `coauthor-edge-support`) gets one, since `ExportTable` is embedded in every mapping kind.
- `ExportTable.SupportedFormats` stays `{"parquet"}`.

**Schema version: bumped to `spark-load-manifest-v2`, and v1 is still accepted.** Adding a field is a wire change under law 3. `SchemaVersions.LoadManifest` is now current v2, accepted {v1, v2}.
- **v1 (Phase 6):** must not carry v2 fields. The Phase 6 fixtures decode, validate and re-encode byte for byte, because `None` is omitted.
- **v2:** every table in every group must have `jsonLines`.

**Exact wire spec.** `jsonLines` is the last table field, after `files` and before the mapping's own fields. Its fields, in order:
```
"jsonLines": {"format":"jsonl","path":"<rel path>","rows":N,"rowsByWindow":{...},"fileCount":N,"bytes":N,"checksum":"sha256:...","files":[{"path","bytes","sha256"}...]}
```
- **File format:** UTF-8, no BOM, one object per row, each line ends with `\n`, no compression.
- **Row content:** one member per column in `columns`, including the partition column (`window`). Nulls are explicit `null`, structs are nested objects, arrays are JSON arrays.

**Validation against the Parquet sibling** (`LoadManifestChecks.jsonLinesCopy`):
- `format` is `jsonl`.
- `path` is relative and does not overlap the Parquet path, or any other table's Parquet or copy path in the same manifest.
- `rows` and `rowsByWindow` equal the sibling's.
- The copy has its own `fileCount`, `bytes`, `checksum` (= `ExportTable.checksumOf(files)`), ascending valid files, and at least one file when it has rows.
- Each file is exactly `<path>/<partitionColumn>=<w>/<name>`, where `<w>` is a `rowsByWindow` key. Every window with rows has at least one file.

**One new rule for both versions:** entries that name the same table (for example `works` under nodes and edges) must describe it identically.

## Task 2: Vector index configuration

The old `storage.vector-index` / `SCHOLARCHAIN_VECTOR_INDEX` is replaced by five keys plus the existing `storage.vector-bucket` / `SCHOLARCHAIN_VECTOR_BUCKET`:

| Key | Environment variable |
|---|---|
| `storage.vector-indexes.researcher-profile-v1` | `SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1` |
| `storage.vector-indexes.collaboration-community-v1` | `SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1` |
| `storage.vector-indexes.paper-abstract-v1` | `SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1` |
| `storage.vector-indexes.collaboration-path-v1` | `SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1` |
| `storage.vector-indexes.topic-institution-summary-v1` | `SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1` |

- **Typed result:** `StorageSettings.vectorIndexes: VectorIndexNames` (fields `researcherProfile`, `collaborationCommunity`, `paperAbstract`, `collaborationPath`, `topicInstitutionSummary`). It offers `byLogicalName`, `physicalName(logical)` and `VectorIndexNames.LogicalNames`.
- **Kept loader rules:** each key is a scalar key with its own environment override, a `__UNSET__` default, and failure on placeholder or empty. Origins are audited. The keys are read only when the Storage group is required.
- **New rules, all fail closed:**
  - `storage.vector-indexes` must be an object.
  - An unknown logical name is an error at its path, so exactly the five are allowed.
  - The five physical names must be distinct.
  - The removed key in a file, or the removed environment variable, is an error.
- **Updated:** `ScholarChainConfig.scala`, `ConfigLoader.scala`, `scholarchain-defaults.conf`, and the test config. The storage group now has 11 keys.

**Other readers outside core:**
- No code reads `storage.vector-index` or `.vectorIndex`.
- `StorageLoaderSettingsSpec.scala:162` is the positional constructor above (storage-engineer).
- `docs/agent-runs/phase-03/repair-01-domain.md:114` mentions the old key. It is a human-owned historical record and needs no change.
- Open question for storage-engineer: its own `scholarchain.storage-loader.s3vectors.indexes.<logical>` section also carries a physical index name. Core now owns the physical names, so storage should take them from `VectorIndexNames` and keep only the index specs.

## Task 3: What spark-engineer must emit so core accepts it

1. **Version and copies.** Set `schemaVersion` to `spark-load-manifest-v2` (today it comes from `ExportJob.ManifestVersion`). Add `jsonLines` to every table entry in all four manifests, as specified above. Recommended layout: `jsonl/<table>/window=<w>/part-*.json`. One way to write it is per window, with explicit nulls, so the window column stays in each row (for example `df.where(window===w).write.option("ignoreNullFields","false").json(...)`). Only list `part-` files. The same table must get the identical `jsonLines` object in every group and manifest entry.
2. **DynamoDB item keys.** Every item gets the new field `"duplicateItemKeys": <count>`, written after `sortKeyColumn`. It is rows minus distinct (partitionKeyColumn, sortKeyColumn) pairs over the whole table, across all windows, and it must be 0.
   - This is required because `duplicateKeys` counts `keyColumns` within each window, which does not prove item-key uniqueness.
   - Today `path-queries` (benchmarkId, window), `path-evidence` (queryId, hopIndex, with no window) and `researcher-temporal-changes` (researcherId, comparisonId, with no window) do not guarantee it.
   - Any key columns are accepted if they exist in `columns`. A new composite column must be added to the table's columns, for example `queryId` + `window` for path-queries.
3. **PUBLISHED_IN policy column.** In v2, every edge needs `policyVersionColumn`. It must be a top-level column of the edge table or a dotted path whose head is a column. For `works` (which has no policy column today), add a column such as `provenance struct<...policyVersion...>` and set `"provenance.policyVersion"`. The `works` node entry must carry the same columns.
4. **Spark's own test:** `PipelineSpec.scala:632` asserts `spark-load-manifest-v1`. That file is owned by spark-engineer.

**Core assertions that pin the old Spark output.** None of these blocks the Spark change, because Spark tests do not read core fixtures. All of them change when I resync the fixtures in part 3:
- `SparkManifestContractSpec`: `published.policyVersionColumn.isEmpty`, `keys("path-evidence") == ("queryId","hopIndex")`, `keys("researcher-temporal-changes") == ("researcherId","comparisonId")`, `schemaVersion == "spark-load-manifest-v1"`, `m.tables.size == 13`, `m.objects.size == 24`.
- `JsonLinesManifestSpec`: the v1 compatibility test that says PUBLISHED_IN has no policy column (it pins v1 only). Its `upgradeToV2` helper assumes v1 inputs and will be reworked in part 3.
- `SparkManifestFixtures.vectorsManifest` is now pinned to `SchemaVersions.LoadManifestV1`. Its content is unchanged; it previously used `.current`.

## Provenance exemptions

The `LoadManifest` and `ReproductionManifest` exemptions are now recorded as accepted: `ProvenancePolicy.proposedPhase7` was replaced by `acceptedPhase7`, a new `accepted` set was added, and the reason texts now say "accepted, Phase 7". The tests pin the exact set and assert that no reason says "proposed".

```text
STATUS: BLOCKED-ON
OWNER: domain-engineer
WORK ORDER: Phase 7, repair-02 part 1 of 4 (core): JSON Lines copy in the load manifest contract, five-index vector configuration, accepted provenance exemptions
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\JsonLinesManifestSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\v2\s3-vectors.json (new frozen v2 wire example, hand-written from the contract; the Phase 6 JSON fixtures are untouched)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\LoadManifests.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\SchemaVersions.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\config\ScholarChainConfig.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\config\ConfigLoader.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\resources\scholarchain-defaults.conf
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\config\scholarchain-test-v1.conf
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestContractSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\RecordContractSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\config\ConfigLoaderSpec.scala
COMMANDS RUN:
  sbt -batch projects
  sbt -batch core3/scalafmtAll core2_12/scalafmtAll core3/test core2_12/test -> success
  sbt -batch check -> FAILED at storage/Test/compileIncremental (StorageLoaderSettingsSpec.scala:162)
  sbt -batch storage/compile hadoop/test entityResolution/test sparkAnalytics/test rag/test services/test contractTests/Test/compile sparkFixtureTests/test -> all success
TEST RESULTS:
  core3 (Scala 3.3.6): 629 succeeded, 0 failed
  core2_12 (Scala 2.12.18): 629 succeeded, 0 failed
  hadoop 101 succeeded/25 canceled; entityResolution 171 succeeded; sparkAnalytics 20 succeeded/71 canceled; sparkFixtureTests 0 succeeded/34 canceled; 0 failures anywhere (canceled = environment/AWS-gated)
  sbt check: NOT passed (one storage test compile error); .claude/.last-test-run not updated
VALIDATION RESULTS: Phase 6 v1 manifests decode, validate and re-encode byte for byte; frozen v2 example round trips byte for byte; all four v1 fixtures upgraded to v2 validate
ASSUMPTIONS: v2 requires a copy on every table (not only mapped ones); rows carry the partition column; recommended copy root jsonl/<table>; duplicateItemKeys is counted by Spark across all windows
RISKS: the v2 fixture is hand-written, not Spark output (resync in part 3); the new same-table-identical rule also applies to v1 (the current fixtures pass it); setting SCHOLARCHAIN_VECTOR_INDEX now fails storage-group loads
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: storage-engineer
BLOCKED-ON EVIDENCE: modules/storage/src/test/scala/scholarchain/storage/config/StorageLoaderSettingsSpec.scala:162:86 Type Mismatch: Found ("vec-i": String), Required: scholarchain.core.config.VectorIndexNames; fix is to pass VectorIndexNames(...) as the 7th argument
NEXT GATE: storage-engineer fixes line 162 (and adopts VectorIndexNames), then a green sbt check, then spark-engineer v2 emission, then domain-engineer part 3 fixture resync, then code-reviewer
```

---

## Part 2: storage-engineer (verbatim)

The storage module now takes all five physical vector index names from core's `VectorIndexNames`. The original compile error is fixed and the storage module's own suite passes. But `sbt check` still does not pass. It stops at `contractTests / Test / compileIncremental` because test-engineer's `tests/contracts/.../StorageKit.scala` still calls the old one-argument `fromConfig`. I did not edit `tests/**`, as the work order said.

Observed failure from `sbt -batch check` (exit 1):
```
[error] -- [E171] Type Error: C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\StorageKit.scala:135:17
[error] 135 |      .fromConfig(ConfigFactory.parseString(hocon(overrides)).resolve())
[error]     |missing argument for parameter indexNames of method fromConfig in object StorageLoaderSettings: (c: com.typesafe.config.Config, indexNames:
[error]     |  scholarchain.core.config.VectorIndexNames):
[error]     |  Either[Vector[String], scholarchain.storage.config.StorageLoaderSettings]
[error] (contractTests / Test / compileIncremental) Compilation failed
```
Because compilation fails, `check` ran no tests and did not write `.claude/.last-test-run`. Fixing the call alone will not be enough: `StorageKit.hocon` also writes `index-name = "adv-..."` in every index spec, and the loader now rejects that key on purpose. test-engineer needs to do two things:
- Pass a `VectorIndexNames` built from its `IndexNames` map as the second argument.
- Drop `index-name` from its generated HOCON.

**What changed in the storage-loader settings**
- **New signature:** `StorageLoaderSettings.fromConfig(c: Config, indexNames: VectorIndexNames)`. Callers pass `StorageSettings.vectorIndexes`. Each index's `spec.name` is `indexNames.physicalName(logical)`, so core is the only source of physical names.
- **What storage-loader config now holds:** `s3vectors.indexes.<logical>` holds only the spec keys: `dimension`, `distance-metric`, `data-type`, `non-filterable-keys` and `document-types` (`S3VectorsSettings.IndexSpecKeys`).
- **Logical names:** `S3VectorsSettings.RequiredIndexes` is now an alias of `VectorIndexNames.LogicalNames`, so it cannot drift from core.
- **Bucket:** the storage-loader section never held a bucket copy, so the vector bucket was already read from core's `storage.vector-bucket`. Nothing changed there.

**Loading now fails closed when:**
- `s3vectors.indexes` is missing or not an object.
- A spec key is not one of core's five logical names. The error says "unknown vector index ...".
- One of the five specs is missing. The errors name its required keys, such as `.dimension` and `.document-types`.
- A spec has `index-name`. The error says it was removed and names `scholarchain.storage.vector-indexes.<logical>`.
- A spec has any other unknown key, which catches typos.
- A physical name from core is empty or `__UNSET__`, does not match the 3–63 character `[a-z0-9.-]` pattern, or is not distinct. These errors name core's key.

**Tests (all in the storage module)**
- I removed `index-name` from the test HOCON, added `TestSupport.indexNames`, and gave `TestSupport.settings` an optional `names` parameter.
- I fixed the `"vec-i"` compile error at `StorageLoaderSettingsSpec.scala:162`, replaced the two old `index-name` assertions and updated the "missing" assertions.
- Five new tests cover:
  - names resolved per logical index;
  - an end-to-end load through core's `ConfigLoader.resolve`, where an environment override of the paper-abstract index reaches the spec;
  - spec-set mismatches (extra, missing, not an object);
  - `index-name` and unknown-key rejection;
  - empty, placeholder, malformed and duplicate names from core.
- The four AWS integration specs now pass `loaded.config.storage.get.vectorIndexes`. They stay tagged `RequiresAws` and I did not run them.

Assumption: rejecting a leftover `index-name` (rather than ignoring it) matches how core treats its removed `storage.vector-index` key. Any deployed storage-loader HOCON that still has `index-name` will fail to load until the key is removed, and the physical names must be set under core's `storage.vector-indexes.*`. Batch sizes, retry policy, idempotency and cited service limits did not change; no AWS limits needed checking for this config-only change (the aws-docs MCP was also not connected). No cloud resources were touched, so there is nothing to clean up. Changes are uncommitted; the whole `modules/storage/src/**/scholarchain` tree is still untracked from earlier Phase 7 chunks.

```text
STATUS: BLOCKED-ON
OWNER: storage-engineer
WORK ORDER: Phase 7, repair-02 part 2 (storage, configuration only): adopt core's five-index VectorIndexNames as the single source of physical index names and restore a passing sbt check.
FILES CREATED:
- none
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\VectorPorts.scala (doc comment only)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\TestSupport.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\StorageLoaderSettingsSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\dynamodb\DynamoDbItemStoreIntegrationSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\neptune\NeptuneIntegrationSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\s3\S3ObjectStoreIntegrationSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\s3vectors\S3VectorsIntegrationSpec.scala
COMMANDS RUN:
- sbt -batch fmt "storage/testOnly scholarchain.storage.config.*" -> success, 16/16 passed
- sbt -batch check -> FAILED (exit 1) at contractTests / Test / compileIncremental (StorageKit.scala:135)
- sbt -batch scalafmtCheckAll scalafmtSbtCheck storage/test -> success
TEST RESULTS:
- storage/test: Suites 37 completed, 0 aborted; Tests 234 succeeded, 0 failed (RequiresAws integration tests compiled, not run)
- StorageLoaderSettingsSpec: 16/16, including 5 new feature tests
- sbt check: did not reach the test step (contract-suite compile error); marker not written
VALIDATION RESULTS:
- Format check: passed. Build policy step of check: OK. Storage main and test compile: passed.
ASSUMPTIONS:
- The vector bucket was never duplicated in storage-loader config; it is already read from core's storage.vector-bucket, so no change was needed.
- A leftover index-name in storage-loader config is an error (fail closed), matching core's treatment of the removed storage.vector-index key.
RISKS:
- Any deployed storage-loader HOCON that still has index-name will fail to load until the key is removed and the names are set under core's storage.vector-indexes.*.
- sbt check stays red until test-engineer updates StorageKit.
MANUAL ACTION REQUIRED:
- Orchestrator: route the StorageKit update to test-engineer, then rerun sbt check.
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE:
- tests/contracts/src/test/scala/scholarchain/tests/storage/StorageKit.scala:135:17 [E171] missing argument for parameter indexNames of StorageLoaderSettings.fromConfig(c: Config, indexNames: VectorIndexNames).
- StorageKit.hocon (around line 48) also writes index-name = "<physical>" in each index spec, which the loader now rejects ("...indexes.<logical>.index-name: removed; the physical index name is core's scholarchain.storage.vector-indexes.<logical>").
- Needed: pass a VectorIndexNames built from StorageKit.IndexNames and remove index-name from the generated HOCON.
NEXT GATE: after the test-engineer fix, a full sbt check pass observed from the repository root, then code-reviewer review of the storage-loader schema and failure handling.
```

---

## Part 3: test-engineer (verbatim)

The storage contract-test kit now uses the five-index configuration, and `sbt check` passes again (exit 0, observed). I added a new suite of 10 adversarial cases for the new configuration. No test failed and no production defect was found.

**Changes to `StorageKit`**
- I added `vectorIndexNames(names = IndexNames)`, which builds core's `VectorIndexNames` from the existing `IndexNames` map. `settings()` passes it as the second argument to `StorageLoaderSettings.fromConfig`.
- I removed `index-name` from the generated HOCON. The spec block is now built by `indexSpec(logical, extra)`.
- I added a `hocon(overrides, specBlocks)` overload and a non-throwing `loadSettings(overrides, specBlocks, names)`, which the new cases use.
- `Settings`, `IndexNames` and `DocTypes` keep the same values, so the physical index names the other suites use (`adv-*-v1`) are unchanged.
- No existing test was changed or weakened. Only `StorageKit` referred to the removed key, so nothing needed re-wiring.

**New suite: `VectorIndexConfigSpec`** (10 tests, all pass)
- **R-VIDX-BASE:** the five indexes load in core's logical order with core's physical names. If core gives one index a different name, the loader uses that name.
- **R-VIDX-LEFTOVER:**
  - A leftover `index-name` is refused, both when it matches core's name and when it differs.
  - An unknown spec key (`physical-name`) is also refused.
- **R-VIDX-MISSING:**
  - Leaving out any one of the five logical specs is refused (all five checked).
  - An empty spec set is refused.
- **R-VIDX-EXTRA:**
  - A sixth logical spec is refused.
  - Five specs with one misspelled name (`paper-abstract-v2`) are refused.
- **R-VIDX-DUP:**
  - Two pairs of duplicate physical names from core are refused, and so is a config where all five names are the same.
  - Names that differ only by surrounding whitespace count as duplicates.
- **R-VIDX-CORE-EMPTY:** empty, blank, uppercase, too-short, underscore and leading-hyphen physical names from core are refused at `scholarchain.storage.vector-indexes.<logical>`.

Each refusal case checks that an error message names the offending path, not just that loading failed.

The duplicate-name cases test the storage loader when it is handed a `VectorIndexNames` with duplicates. Core's own `ConfigLoader` duplicate check is domain-engineer's and covered by core's own tests, not by these. The whitespace case passes because the loader trims names; whether core itself trims or rejects padded values is not tested here.

**Counts from `sbt check`**
- Total: 2159 reported, 2029 succeeded, 0 failed, 0 errors, 130 canceled, 0 ignored.
- The 130 canceled are Hadoop and Spark local-runtime tests that skip themselves on Windows (the message cites the missing `winutils.exe` and Phase 4 decision 5). None are in `tests/contracts`.
- RequiresAws-tagged tests are excluded and not counted.
- `tests/contracts`: 245 run, 245 succeeded, 0 failed.

| Storage contract suite | Passed / failed / canceled |
|---|---|
| BrokenFakeSelfCheckSpec | 8 / 0 / 0 |
| ConditionalWriteSpec | 22 / 0 / 0 |
| DuplicateVectorKeySpec | 9 / 0 / 0 |
| IdempotentReloadSpec | 8 / 0 / 0 |
| MalformedMetadataSpec | 26 / 0 / 0 |
| NeptuneEdgeValidationSpec | 20 / 0 / 0 |
| ReadOnlyGraphPortSpec | 15 / 0 / 0 |
| StorageSerializationSpec | 24 / 0 / 0 |
| StoreFailureSpec | 16 / 0 / 0 |
| VectorIndexConfigSpec (new) | 10 / 0 / 0 |
| **Storage subtotal** | **158 / 0 / 0** |

Per-suite numbers come from counting the test lines in the saved check log. The 245 and 2159 totals are sbt's own summary lines.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 7, repair-02 part 3 (tests): update the storage contract-test kit to the five-index vector configuration and restore a passing sbt check.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\VectorIndexConfigSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\storage\StorageKit.scala
COMMANDS RUN:
  sbt -batch "contractTests/Test/scalafmt" "contractTests/Test/compile"  -> [success] (2 sources reformatted, compiled)
  sbt -batch check  -> exit 0; "[info] all check steps passed; updated ...\.claude\.last-test-run"
  git status --short -- ':!tests'  -> same entries as the session-start snapshot (no production edits by test-engineer)
TEST RESULTS:
  Total (sbt check): 2159 reported; succeeded 2029, failed 0, errors 0, skipped 0, ignored 0, canceled 130, pending 0. RequiresAws-tagged tests excluded and not counted.
  tests/contracts: 245 run, 245 succeeded, 0 failed, 0 canceled.
  Storage contract suites (passed/failed/canceled): BrokenFakeSelfCheckSpec 8/0/0; ConditionalWriteSpec 22/0/0; DuplicateVectorKeySpec 9/0/0; IdempotentReloadSpec 8/0/0; MalformedMetadataSpec 26/0/0; NeptuneEdgeValidationSpec 20/0/0; ReadOnlyGraphPortSpec 15/0/0; StorageSerializationSpec 24/0/0; StoreFailureSpec 16/0/0; VectorIndexConfigSpec (new) 10/0/0. Storage subtotal 158/0/0.
  Failing tests: none.
VALIDATION RESULTS: Format check, compile, all module tests and AWS-free contract tests passed inside sbt check. The test marker was updated only by markTestRun.
ASSUMPTIONS:
  - Duplicate physical names from core are tested at the storage-loader boundary (a VectorIndexNames with duplicates passed to fromConfig). Core ConfigLoader's own duplicate check belongs to core's tests.
  - The 130 canceled tests are the existing Windows self-skips of Hadoop and Spark local-runtime tests (they run on Linux/WSL per Phase 4 decision 5). They are outside tests/contracts and this work order.
RISKS:
  - The whitespace-duplicate case depends on the loader trimming names. Whether core trims or rejects padded physical names is not tested here.
  - The Hadoop and Spark runtime tests were not exercised on this Windows host.
MANUAL ACTION REQUIRED: None. Changes are left uncommitted for the human.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the repair-02 diffs (core, storage, tests), then the Phase 7 human gate.
```

---

## Part 4: spark-engineer, export fixes (verbatim)

STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 7, repair-02 part 4 (Spark). Three export fixes: (1) unique DynamoDB item keys, (2) a policy version for the PUBLISHED_IN edge, (3) a JSON Lines copy of every exported table, all in the spark-load-manifest-v2 shape.

All three fixes are in and tested. Every Spark module test (97) and every `tests/spark-fixtures` test (34) passed in WSL, and `sbt check` passed on Windows. I skipped the real-data export rerun because fix 2 needs job 1 run again, which means the full pipeline (details under VALIDATION RESULTS).

FILES CREATED: none

FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\ExportJob.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CollaborationPipeline.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\Reports.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\TemporalJob.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\jobs\CanonicalAuthorshipJob.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\main\scala\scholarchain\spark\io\Inputs.scala
- C:\Users\majee\scholarchain-cloud\modules\spark\src\test\scala\scholarchain\spark\PipelineSpec.scala

What changed:

1. Manifest version. `ExportJob.ManifestVersion` is now `spark-load-manifest-v2`.
   - Before any manifest is written, the pipeline decodes and validates each one through core `Wire.decode[LoadManifest]` (`ExportJob.validateManifests`). If any core error is found, the run fails.
   - Every table checksum now uses core `ExportTable.checksumOf`.

2. DynamoDB item keys. Each (partitionKeyColumn, sortKeyColumn) pair is unique over the whole table, across all windows:
   - the five researcher metric tables: (researcherId, window)
   - components: (componentId, window)
   - communities: (communityId, window)
   - path-queries: (queryId, window). This was (benchmarkId, window).
   - path-evidence: (hopId, window). This was (queryId, hopIndex).
   - path-length-estimates: (componentId, window)
   - researcher-temporal-changes: (researcherId, comparisonWindowKey). This was (researcherId, comparisonId).
   - New real column on researcher-temporal-changes: `comparisonWindowKey` (string, right after `researcherId`).
     - Formula: `concat(comparisonId, "#", window)`, for example `2001-2002>2003-2004#2003-2004`.
     - It is deterministic and documented in `TemporalJob.ItemSortKey`. Comparison IDs and window labels never contain `#`, so the encoding is injective.
     - The table's `keyColumns` are unchanged: (comparisonId, researcherId).
   - The `duplicateItemKeys` field comes after `sortKeyColumn`.
     - It equals rows minus distinct (pk, sk) pairs over the whole table, from one global aggregation (`ExportJob.itemKeyDuplicates`).
     - It is also written to summary.json under `export.dynamoDbItemKeys`.

3. PUBLISHED_IN policy version. No upstream owner was needed: the upstream works carry the policy version.
   - Evidence: I decoded every Phase 6 input WorkRecord in WSL.
     - DBLP: 14,934 works with policyVersion `hadoop-normalization-v2`.
     - CROSSREF: 197 and OPENALEX: 197, with `hadoop-source-normalization-v2+hadoop-normalization-v2`.
     - None were null.
   - `WorkRow` has a new last field, `policyVersion: Option[String] = None`. It is taken from `WorkRecord.provenance.policyVersion`. The default keeps the test-engineer fixture constructors compiling.
   - In the `works` table, `provenance.policyVersion` used to be a literal null. It is now the upstream value, copied unchanged.
   - The PUBLISHED_IN mapping now has `"policyVersionColumn": "provenance.policyVersion"` after `sourceEvidenceColumn`. The `works` node entry has the same columns.
   - summary.json `export.publishedInEdgesWithoutPolicyVersion` counts PUBLISHED_IN rows with a null policy version. It must be 0 for a load.

4. JSON Lines copy.
   - Layout: `jsonl/<table>/window=<w>/part-*.json`, relative to the run directory. The Parquet output is unchanged.
   - How it is written: each window that has rows is written separately with `df.where(window===w).repartition(output-partitions, keys).sortWithinPartitions(keys).write.option("ignoreNullFields","false").option("compression","none").option("lineSep","\n").json(...)`.
   - What each row holds: UTF-8 with no BOM, one object per row in schema order, and the `window` column is kept. Nulls are written explicitly, including inside structs and arrays.
   - Check: after each window is written, its line count is compared with the Parquet row count, and the job fails if they differ.
   - The `jsonLines` object is the last table field, after `files`, in the order format, path, rows, rowsByWindow, fileCount, bytes, checksum, files. Only `part-` files are listed, sorted.
   - The same table gets an identical description in every group and manifest where it appears; a test checks this.
   - Shuffle boundaries in `CollaborationPipeline.ShuffleBoundaries` were updated for the new export work.

COMMANDS RUN:
- `sbt -batch sparkAnalytics/scalafmtAll sparkAnalytics/Test/compile` (Windows), twice: success.
- `bash scripts/wsl-sync.sh`, twice: rc=0.
- WSL `sbt -batch "sparkAnalytics/testOnly scholarchain.spark.PipelineSpec"`: 18 passed, 1 failed.
  - The failure was my new unit test: it parsed the empty line from an empty part file. I fixed the test to skip empty lines; zero lines is valid JSON Lines.
- WSL `sbt -batch sparkAnalytics/test sparkFixtureTests/test`: both passed (results below).
  - Claude Code stopped the Windows `wsl.exe` wrapper for low memory, but the sbt process inside WSL kept running. I did not start it again; I waited for that same process to finish and read its log.
- `sbt -batch check` (Windows, repository root): rc=0, "all check steps passed; updated .claude/.last-test-run".

TEST RESULTS:
- WSL `sparkAnalytics/test`: 97 succeeded, 0 failed, 0 canceled. "All tests passed."
- WSL `sparkFixtureTests/test`: 34 succeeded, 0 failed. `tests/spark-fixtures` was not edited and nothing there broke.
- Windows `sbt check`: 2165 reported, 2029 succeeded, 0 failed, 0 errors, 136 canceled (the Spark tests cancel on Windows by design).
- New and updated feature tests in PipelineSpec:
  - The schemaVersion pin is now v2.
  - "every load manifest decodes and validates as a core v2 LoadManifest". This includes a round trip through the core writer that must give back exactly what Spark wrote, identical table descriptions across groups and manifests, and `jsonLines` right after `files`.
  - "DynamoDB item keys are unique over the whole table, across all windows". It checks the exact key pairs, independent distinct counts, that item keys keep all of the declared key plus window, that there are no null keys, that `duplicateItemKeys` is 0, and that comparisonWindowKey equals comparisonId#window.
  - "item-key duplicates are counted over all windows, not per window": (researcherId, window) gives 0 and (researcherId, comparisonId) gives 1.
  - "a JSON Lines copy writes nulls explicitly, also inside structs and arrays", including the failure when a window's line count does not match.
  - "PUBLISHED_IN names the works policy version column, and it is never null": the value is "p", and the node and edge entries have the same columns.
  - "JSON Lines copies hold the Parquet rows per window, with nulls and structs". For every table and window, the parsed lines equal the Parquet rows (via `Row.json`). Members equal the columns, the window value is right, there is no BOM, no CR, a final `\n`, the layout matches the regex, and each file's sha256 and byte count and the copy checksum match the files on disk.

VALIDATION RESULTS:
- Bounded sample run: the PipelineSpec fixture pipeline ran end to end in WSL with core manifest validation on. All four v2 manifests validated and every listed file hash matched the file on disk.
- Real-data export rerun: not done. Fix 2 changes the `works` table that job 1 produces; the Phase 6 `works` Parquet has a null provenance.policyVersion. A correct output therefore needs jobs 1 to 11 run again, not just the export step, and the work order says to skip in that case. Patching the Phase 6 tables after the fact would give an output that its run manifest cannot reproduce.
- The Phase 6 output was not touched.

ASSUMPTIONS:
- The PUBLISHED_IN policy version is the upstream Hadoop normalization policy of the WorkRecord. Job 1 copies the work and its venue link unchanged.
- For tables whose key is one column per window, item key (K, window) is unique because duplicateKeys is 0 per window. The pipeline measures this rather than assuming it.
- An empty part file inside a JSON Lines window directory (zero lines) is acceptable. Its hash is listed like any other file.

RISKS:
- Spark's JSON writer would write NaN or Infinity doubles as quoted strings. None appear in the fixture tables, and the real data was not rechecked.
- The JSON Lines copy roughly doubles export storage, and the semantic summaries copy will be larger than its 119 MB of Parquet. It adds one write job per table and window.
- If upstream works ever arrive without a policy version, the manifest stays valid but those PUBLISHED_IN rows cannot be loaded. summary.json `publishedInEdgesWithoutPolicyVersion` reports that count.

MANUAL ACTION REQUIRED:
- To give storage-engineer real-data output, someone has to approve a full rerun into a new run directory. In WSL, run `bash scripts/wsl-sync.sh`, then `cd /home/salwamajeed4/scholarchain-runs/local/spark-c-20261109T024139Z && CODE_VERSION=<sha>-dirty bash run.sh <new 32-hex nonce>`.
  - The new nonce gives a new run_id, and the run never overwrites an existing output.
  - Phase 6 reference: about 12 minutes at -Xmx1g on local[2], with WSL memory kills seen in earlier attempts. Expect it to take somewhat longer now.
- Changes are left uncommitted.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the modules/spark diff, then storage-engineer's Neptune and DynamoDB load check against a v2 run output (from the approved full rerun or the fixture output).

---

## Part 4: spark-engineer, full WSL rerun (verbatim)

STATUS: COMPLETE
OWNER: spark-engineer
WORK ORDER: Phase 7 repair-02 part 4, full local pipeline rerun in WSL (jobs 1 to 11) to produce real v2 output for the Neptune load check. No code changes in this step.

The rerun finished on the first attempt, with no retry, no memory kill and no defect found. All four manifests are v2, every `duplicateItemKeys` value is 0, and `publishedInEdgesWithoutPolicyVersion` is 0. The one thing to plan for: the JSON Lines copy is about 6.5 times the Parquet size.

Run
- Run directory: `/home/salwamajeed4/scholarchain-runs/local/spark-c-20261109T024139Z/output/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-f223cc7d27370bfc02482a165fb7808936c87c6d31790d0eadc671b6317a37e0/`
- Run ID: `run:v1:f223cc7d27370bfc02482a165fb7808936c87c6d31790d0eadc671b6317a37e0`
- Code version: `66e39f4ee17aa15bc7b6cbd69dfa0835b173eea2-dirty`
- Nonce: `c90dcc248ab16887cca61fb734779625`
- Settings were the Phase 6 bounds, unchanged: `local[2]`, `-Xmx1g`, the same `run.sh` and `spark-c.conf`.
- Duration: about 16 minutes (17:20:20 to 17:36:24).
- Memory: peak WSL used was 2,463 MB and available never fell below 3,162 MB.
- Logs: 0 ERROR lines in stderr and no OutOfMemory errors.
- Stdout ends with "spark collaboration run complete: …run_id=run-v1-f223cc7d…37e0".

Jobs
- All 11 jobs completed. `summary.json` → `stageMetrics` has every job group from `spark.j1-canonical-identity` and `spark.j1-canonical-authorship` through `spark.j11-export`, plus decode, inputs, output and checks.
- Integrity:
  - `integrityViolations` = [] (0).
  - All post-write dangling checks are 0.
  - Contract checks found 0 invalid rows (authored, coauthor-edges, researchers).
  - Semantic verification: 0 unresolved pointers, 0 fact mismatches, 0 facts without evidence.
- Row counts are identical to the Phase 6 run (`run-v1-be631441…43ad`) for all 24 tables. For example, semantic-summaries has 112,007 rows, researcher-temporal-changes 69,961 and works 30,656.

Manifests (all `schemaVersion = spark-load-manifest-v2`)
- `neptune.json`: 5 node tables, 3 edge mappings, 5 node-property tables. Every edge has a `policyVersionColumn`:
  - AUTHORED: `provenance.policyVersion`
  - COAUTHORED_WITH: `policyVersion`
  - PUBLISHED_IN: `provenance.policyVersion`, with row filter `venueId is not null`
- `dynamodb.json`: 11 item tables. `duplicateItemKeys` is 0 for every one:

| Table | Partition key | Sort key |
|---|---|---|
| researcher-collaboration-stats | researcherId | window |
| researcher-components | researcherId | window |
| researcher-communities | researcherId | window |
| researcher-bridge-metrics | researcherId | window |
| researcher-coreness | researcherId | window |
| components | componentId | window |
| communities | communityId | window |
| path-queries | queryId | window |
| path-evidence | hopId | window |
| path-length-estimates | componentId | window |
| researcher-temporal-changes | researcherId | comparisonWindowKey |

- `s3-vectors.json`: 1 vector table (semantic-summaries).
- `s3.json`: 24 tables.
- A table that appears in several manifests is described identically every time.

Hash checks
- I re-hashed all 843 listed files (Parquet and JSON Lines) independently in Python.
- 0 SHA-256, byte or table-checksum mismatches.
- The listed files match the `part-` files on disk for both formats in all 24 tables.
- JSON Lines line counts equal the Parquet `rowsByWindow` for every table and window.
- No JSON Lines file has a byte order mark or a carriage return, and none lacks a final newline.

PUBLISHED_IN
- 30,654 rows (works with a venue) across all windows; 2 of the 30,656 works rows have no venue.

| Window | Rows |
|---|---|
| 1964-1999 | 4,043 |
| 2000-2009 | 3,437 |
| 2010-2019 | 3,808 |
| 2020-2026 | 4,039 |
| 1964-2026 | 15,327 |

- 0 rows have a null policyVersion, so all 30,654 are non-null.
  - `hadoop-normalization-v2`: 29,868 rows
  - `hadoop-source-normalization-v2+hadoop-normalization-v2`: 786 rows
- This was counted from the JSON Lines copy of works.

Size
- Parquet: 367,290,802 bytes.
- JSON Lines: 2,378,639,682 bytes, about 6.48 times the Parquet size.
- The whole run directory is 2.6 GB.

Phase 6 output: not modified. Its `summary.json` mtime is still 2026-11-08 21:28, and it has no `jsonl/` folder.

FILES CREATED: none in the repository.
- Outside it, in the run directory: `p7r02-attempt1-nonce.txt`, `p7r02-attempt1-stdout.txt`, `p7r02-attempt1-stderr.txt`, `p7r02-attempt1-mem.log`, plus the new run_id output.
- `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\13ea8dd0-01ec-4117-a01f-e38f96a7f8e7\scratchpad\verify_run.py` (the verification script, which only reads files).
FILES MODIFIED: none in this step.
COMMANDS RUN:
- `git rev-parse HEAD` → 66e39f4e…
- `bash scripts/wsl-sync.sh` → rc=0
- In WSL: `CODE_VERSION=66e39f4ee17aa15bc7b6cbd69dfa0835b173eea2-dirty bash run.sh c90dcc248ab16887cca61fb734779625`, started once, detached with logs → completed.
- `python3 -I verify_run.py <run dir>` → results above.
- A Python row-count comparison against the Phase 6 summary → no differences.
- `du` and `stat` checks.
TEST RESULTS: no tests were run in this step, because there were no code changes. The earlier results still stand: WSL sparkAnalytics 97/97 passed, sparkFixtureTests 34/34 passed, and Windows `sbt check` passed.
VALIDATION RESULTS: all the output invariants listed above hold on real data.
ASSUMPTIONS: none new.
RISKS:
- JSON Lines storage is 6.5 times Parquet, about 2.4 GB for this snapshot. Plan for that in S3 storage and load-test costs.
- The run left a 2.2 GB `checkpoints/` folder in the run directory. I did not delete it, because deleting data needs your approval.
MANUAL ACTION REQUIRED: if you want the space back, approve deleting `/home/salwamajeed4/scholarchain-runs/local/spark-c-20261109T024139Z/checkpoints/` (2.2 GB). Changes are left uncommitted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: storage-engineer Neptune load check against run `run-v1-f223cc7d…37e0`, and code-reviewer review of the modules/spark diff.

---

## Part 5: domain-engineer, fixture resync (verbatim)

The core fixtures and contract tests now match the real v2 Spark writer, and `sbt check` passed (exit 0). The production contract did not need to change: core already reads the real v2 output from that run and validates it.

**Checking the real output against core.** I copied the four real manifests read-only via `wsl.exe -e cat` into the scratchpad and decoded them with core using a throwaway test, which I then deleted. All four decoded as `spark-load-manifest-v2`: neptune 13 tables, dynamodb 11, s3-vectors 1, s3 24. All four re-encoded byte for byte against their compact form. In the real run, every table's Parquet windows, JSON Lines windows and windows with rows are identical.

**Fixture layout**
- **New v2 fixtures** in `spark-manifests/v2/` (`neptune.json`, `dynamodb.json`, `s3-vectors.json`, `s3.json`) are the real run's manifests trimmed to the first Parquet file and first JSON Lines file of each window. `fileCount`, `bytes` and `checksum` were recomputed with the core checksum rule. Everything else is exactly as written: header, notes, columns, keys, rows, mapping fields, file paths, sizes and hashes. Pretty-printing matches Spark's (two-space indent, no trailing newline). They contain no home paths or personal data, only the run ID, snapshot `dblp-2026-11-05`, git SHA, schema column names and part UUIDs.
- **The hand-written synthetic `v2/s3-vectors.json` is replaced** by the real-derived one.
- **The Phase 6 v1 fixtures stay unchanged at the top level.** test-engineer's `tests/contracts/.../StorageSerializationSpec.scala` reads them by path, so it keeps working.
- **Size:** the v2 fixtures total about 245 KB (neptune 66 KB, dynamodb 58 KB, s3 115 KB, s3-vectors 6 KB), against about 85 KB for v1. Trimming further would mean dropping windows or tables, which would no longer match the real run.

**Test changes**
- **`SparkManifestFixtures.scala`:** `LoadTargets` now points at the v2 files, and `LoadTargetsV1` holds the v1 files. The v2 s3-vectors record (`vectorsManifestV2`) is now built from the real values. I added `windowOf`.
- **`upgradeToV2` is replaced by `withJsonLinesCopies`.** It only adds copies and does not touch the version or the v2 fields. It is now used only to build the v1-with-copies case that must be rejected. Positive v2 cases use the real fixtures, because a mechanical upgrade of v1 can't reproduce the writer's columns (`comparisonWindowKey`, `provenance` on `works`).
- **`SparkManifestContractSpec.scala`:**
  - v2 is pinned as current, and v1 has its own acceptance tests.
  - The stale pins are updated: PUBLISHED_IN is now `provenance.policyVersion` with its row filter kept, COAUTHORED_WITH `policyVersion`, path-evidence `(hopId, window)`, temporal `(researcherId, comparisonWindowKey)`, all 11 item keys exactly as listed in the work order, and table counts 13/11/1/24.
  - The edit-and-reject tests now use the v2 fixtures and its windows.
- **`WireContractSpec.scala`:** the frozen v1 and v2 examples point at the renamed fixture values.

**Feature tests for the four required cases**
- **v2 round-trips:** each target decodes, validates, re-encodes byte for byte and round-trips to an equal record. The s3-vectors file decodes to exactly the expected record.
- **`duplicateItemKeys` above 0 is rejected, not just flagged.** Every item mapping is tested with `InvalidValue`, and the error message names the item key. A missing value is `MissingField`, a negative one is rejected, and any v2 field in a v1 manifest is rejected.
- **Every edge mapping carries `policyVersionColumn`.** Removing it or setting it to null is `MissingField` for each edge, and it is still optional in v1.
- **The JSON Lines copy covers the same tables and windows as Parquet.** For every table in all four manifests: the copy path is `jsonl/<table>`, rows and `rowsByWindow` are equal, and the copy's windows equal the Parquet windows equal the windows with rows. Existing negative tests still cover a missing window and an undeclared window.

**Open contract question.** For a dotted `policyVersionColumn` such as `provenance.policyVersion`, core checks only that the top-level column (`provenance`) exists, not the struct field. So `provenance.nope` would be accepted. I left this alone because the work order bars contract changes unless the real output is misread. Tightening it means parsing the struct type string; it's your call whether to schedule that.

STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 7 repair-02 part 5. Resync the modules/core Spark manifest fixtures and contract tests to the spark-load-manifest-v2 writer output.
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\v2\neptune.json
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\v2\dynamodb.json
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\v2\s3.json
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\v2\s3-vectors.json (replaced with the real-derived file)
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestFixtures.scala
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestContractSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\JsonLinesManifestSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala (fixture value names only)
- No production source changed. Top-level v1 fixtures and the reproduction manifest are unchanged.
COMMANDS RUN:
- `wsl.exe -e ls` and `wsl.exe -e cat` on the run's `_reports/load-manifests/*.json` (read-only, copied to the scratchpad)
- node scripts in the scratchpad to summarize, check windows, and trim (including checksum-rule verification on the untrimmed files)
- `sbt -batch "core3/testOnly scholarchain.core.tmp.TmpRealSpec"`: a temporary decode of the full real manifests, all 4 OK, re-encode equal. The temporary test was then deleted.
- `sbt -batch "core3/scalafmt; core3/Test/scalafmt; core3/testOnly ...SparkManifestContractSpec ...JsonLinesManifestSpec ...WireContractSpec ...RecordContractSpec"`: 421 succeeded, 0 failed
- `sbt -batch check`: exit 0, "all check steps passed"
TEST RESULTS: `sbt check` passed. Both core builds (core3 and core2_12) ran 640 tests each, 0 failed. Other suites: 171, 234, 245 and 101 succeeded, all with 0 failed. The canceled tests are the documented Windows cancellations of the Hadoop runtime tests ("Hadoop runtime test canceled on Windows ... Phase 4 decision 5"); none are in core. `.claude/.last-test-run` was updated only by the `markTestRun` task.
VALIDATION RESULTS: All four full real v2 manifests decode and validate in core, and re-encode byte for byte. The trimmed fixtures also validate. In the real data, the Parquet windows, JSON Lines windows and windows with rows match for every table.
ASSUMPTIONS:
- Keeping one Parquet file and one JSON Lines file per window counts as "the shape the real v2 writer emits".
- The run ID, snapshot, git SHA and part UUIDs in the fixtures are not personal data.
- Replacing `upgradeToV2` with `withJsonLinesCopies` satisfies "update upgradeToV2", because the real v2 fixtures now cover the positive v2 cases.
RISKS:
- The v2 fixtures are about 245 KB of test resources.
- For a dotted `policyVersionColumn`, core checks only the top-level column, so a wrong struct field would be accepted. The contract is unchanged per task 4, and this is an open question.
- The v2 fixtures are frozen to a run with a `-dirty` code version. If a later writer change alters the output, the fixtures must be regenerated and the schema version bumped.
- test-engineer's StorageSerializationSpec still covers only the v1 fixtures. It may want to add `v2/` (no block).
MANUAL ACTION REQUIRED: None. The changes are uncommitted for the human to review.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the modules/core diff, then the human gate.

---

## Part 6: storage-engineer, v2 loaders and Neptune load check (verbatim)

STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 7 repair-02 part 6. Adapt the storage loaders to spark-load-manifest-v2, add a production JSON Lines row source, and prove the Neptune load works on the fixed PUBLISHED_IN rows. All changes are inside modules/storage/** and uncommitted.

SUMMARY
- The new production row source is `JsonLinesRowSource`. It reads a table's v2 JSON Lines copy through the RunDirectory port; in a deployment that is `ObjectStoreRunDirectory` over the ObjectStore port. It uses no Spark or Parquet library. It checks each file's length, hash, framing and format, and each window's line count, before it returns any row.
- PUBLISHED_IN now loads from v2 manifests. Its row filter is applied, and every edge row must carry a non-null, non-blank policy version.
- Domain-engineer's open point is closed at the loader. A policy column such as `provenance.nope`, which core lets through, now refuses the whole mapping with UNSUPPORTED_MAPPING.
- In v2, DynamoDB accepts Spark's item keys only when `duplicateItemKeys` is 0. It also re-reads every row and refuses the mapping on the first duplicate or invalid key, so the count is checked, not trusted.
- v1 manifests are handled exactly as before, and every existing constructor signature still compiles.
- The real-run probe gave 0 failures and 0 rejects. Counts are under VALIDATION RESULTS.

FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\rows\JsonLinesRowSource.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\rows\SparkType.scala (parses Spark simpleString types and resolves dotted paths)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\RowSourceSettings.scala (JsonLinesSettings, ItemKeyScanSettings)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\rows\JsonLinesRowSourceSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\NeptuneV2LoadSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\DynamoDbV2LoaderSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\RowSourceSettingsSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\JsonLinesFixtures.scala

FILES MODIFIED:
- ports/StorageError.scala: new `StorageError.Malformed`, for content that breaks its documented format. It is final and never retried.
- ports/GraphPorts.scala: new `ExportRow.lookup(path): Option[CellValue]`. It tells a missing column or struct field apart from a null value. `at` keeps its old semantics. The ExportRowSource documentation is updated; the trait signature is unchanged.
- graph/GraphValidator.scala: the policyVersionColumn must resolve, against the declared column types, to a string, otherwise UNSUPPORTED_MAPPING. The row-filter column must be a declared column. A row whose policy path is absent, null or blank is INVALID_RECORD.
- loaders/NeptuneManifestLoader.scala:
  - New `ExportFileCheck.rowSourceReason`: a missing file maps to SOURCE_MISSING, every other failure to SOURCE_UNREADABLE.
  - The S3 manifest must have the same `schemaVersion` as the Neptune manifest.
  - Documentation updated.
- loaders/DynamoDbManifestLoader.scala:
  - `ItemKeyCoverage` has a v2 rule: when `duplicateItemKeys` is present it must be 0, and the old coverage requirement is dropped, so derived keys such as `comparisonWindowKey` are accepted. The v1 rule is unchanged.
  - New `ItemKeyScan(rowSource, settings)`.
  - The constructor gains an optional `keyScan: Option[ItemKeyScan] = None`. If a v2 manifest arrives without it, each mapping is refused as UNSUPPORTED_MAPPING.
- loaders/S3VectorsManifestLoader.scala: uses rowSourceReason; documentation updated.
- test fakes/GraphFixtures.scala:
  - Works rows and columns gain a `provenance struct<policyVersion:string>`.
  - New `buildV2`, which renders real jsonl copies, sets schemaVersion v2 and adds Spark's v2 PUBLISHED_IN mapping.

COMMANDS RUN:
- `sbt storage/compile`: succeeded.
- `sbt storage/scalafmtAll` plus a focused storage `testOnly`: 143 tests passed.
- Mutation check. I temporarily disabled three behaviours: the duplicate-key detection, the policy-path resolution, and the jsonl hash check. 6 tests failed as expected, and the code was restored; a grep confirmed no mutation remained. The carriage-return mutation's sed did not match, so the CR test was not mutation-checked. Its message assertion would still fail without the CR check, because a CR would then be reported as a generic control byte.
- Temporary read-only probe through `//wsl.localhost/Ubuntu/...`. It ran as an env-gated test and has been deleted. No real data was copied or committed.
- `sbt check` from the repository root on Windows, run after the last source change: exit 0, ending with `[success] Total time: 32 s, completed Nov 10, 2026, 7:40:47 PM`.
- I did not touch `.claude/.last-test-run`. A read-only `ls` that mentioned it was blocked by guard-dangerous, and I did not retry.

TEST RESULTS (from the `sbt check` output):
- Suites that ran: 171, 640, 640, 272, 101 (25 canceled), 20 (77 canceled) and 245 tests. All succeeded, 0 failed.
- One suite ran 0 tests with 34 canceled.
- The canceled tests are pre-existing `assume`-gated suites, not caused by this work.
- New storage feature tests:
  - JsonLinesRowSourceSpec, 18 tests:
    - happy path: exact 64-bit integers, nested structs, the dotted `provenance.policyVersion`, manifest file order, ignoring `_SUCCESS`, empty windows
    - a 1-byte read buffer gives the same rows
    - fail-closed cases: malformed JSON or trailing text, a non-object line, an empty line, a byte order mark (with or without a newline), CR, a raw control byte, a missing final newline, invalid UTF-8
    - fail-closed cases: duplicate, missing or undeclared members, a missing struct field, a wrong type, an out-of-range int or bigint, a line over max-line-bytes
    - fail-closed cases: line count ≠ rowsByWindow, hash mismatch, length mismatch, a hash failure reported ahead of a format failure, a stream longer than declared (not read past), a missing file (NotFound), a partition value ≠ window, the maxRows bound (before and during the read)
    - retry: a whole-file re-read after a transient failure, and RetriesExhausted at the configured attempt limit
  - NeptuneV2LoadSpec, 9 tests. All run through ObjectStoreRunDirectory, JsonLinesRowSource and FakeNeptune:
    - the PUBLISHED_IN CSV header has `policyVersion:String`, every row has it set, and the work and venue IDs equal the exported IDs
    - a row with a null venue is filtered out, not rejected
    - a null policy is rejected as INVALID_RECORD
    - `provenance.nope` refuses the mapping as UNSUPPORTED_MAPPING
    - a missing struct field is caught by the reader (Malformed) and by the validator (INVALID_RECORD)
    - a reload is idempotent
    - every COAUTHORED_WITH edge traces to works in the jsonl support copy that both endpoints AUTHORED
    - a support copy that fails its hash leaves the coauthor edges EVIDENCE_UNRESOLVED
    - a v1 manifest read through the jsonl source is refused
    - a mixed-version S3 manifest refuses the load
  - DynamoDbV2LoaderSpec, 9 tests:
    - v2 keys are registered, including comparisonWindowKey, and a reload is Unchanged
    - duplicates within a window and across windows are detected even though the manifest says 0
    - a null key is refused
    - no key scan means UNSUPPORTED_MAPPING
    - a table over max-rows-per-table is TOO_LARGE before any read
    - a tampered copy is refused
    - the v1 rule is unchanged
    - direct ItemKeyCoverage checks
  - RowSourceSettingsSpec, 2 tests.

VALIDATION RESULTS (probe on the real run spark-c-20261109T024139Z, fake only, read-only):
- All 4 manifests decode as spark-load-manifest-v2 and pass core validation.
- JSON Lines: 24 tables, 420 files, 2,378,639,682 bytes and 1,503,519 rows fully verified (hash, length, format, counts). 0 failures and 0 retries.
- DynamoDB key scan: all 11 v2 mappings have distinct keys, including researcher-temporal-changes (researcherId, comparisonWindowKey) over 69,961 rows.
- PUBLISHED_IN:

| Measure | Count |
|---|---|
| works rows, all windows | 30,656 |
| kept by `venueId is not null` | 30,654 |
| filtered out | 2 |
| null policy among kept rows | 0 |
| validated nodes (works / venues) | 15,377 (15,328 / 49) |
| PUBLISHED_IN edges (distinct work-venue pairs) | 15,327 |
| rejects | 0 |

  - The edges equal exactly the distinct (work, venue) pairs. Every from-ID is in works and every to-ID is in venues.
  - Two policy values occur: `hadoop-normalization-v2` and `hadoop-source-normalization-v2+hadoop-normalization-v2`.
  - Staged CSV: 2 node files and 1 edge file with 15,327 data lines. Header: `:ID,:START_ID,:END_ID,:TYPE,policyVersion:String,runId:String,snapshot:String,sourceEvidence:String`.
  - FakeNeptune: nodes and edges both LOAD_COMPLETED. Every edge ID recomputes and every edge has a policy version.
  - Reload: LOAD_COMPLETED, graph unchanged.
- Probe settings: windows = all 5 manifest windows, metrics-window 1964-2026, max-property-value-bytes 4096 (the test default of 512 was not tried on real titles).

RETRY AND IDEMPOTENCY (new reader):
- Only an IOException or UncheckedIOException while opening or streaming a file counts as transient. The whole file is then re-read from byte 0, and its partial rows are discarded.
- Retries use the shared `Retrier` from `scholarchain.storage-loader.retry`, which is bounded with full-jitter backoff.
- Each retry goes to the constructor callback `onRetry`. Following the ObjectStoreRunDirectory precedent, the composition root must wire it to RunLedger `Retried`.
- Every other error is final: Malformed, Integrity, NotFound and Permanent.
- Reading has no side effects, so reruns return identical rows.
- The reader never reads past a file's declared length.
- Loader idempotency is unchanged: deterministic create-only staging, completion markers, and conditional ArtifactRegistry writes. The DynamoDB key scan is read-only.

CONFIG KEYS ADDED (separate sections, loaded explicitly, all required, `__UNSET__` refused, no defaults):
- `scholarchain.storage-loader.jsonl.read-buffer-bytes`: bytes requested per stream read.
- `scholarchain.storage-loader.jsonl.max-line-bytes`: longest accepted line. Bounded by the JVM array limit.
- `scholarchain.storage-loader.item-key-scan.max-rows-per-table`: the most rows of one table, all windows, held in memory by the DynamoDB key scan.
- These were kept out of `StorageLoaderSettings.fromConfig` on purpose. Adding required keys there would break the HOCON in tests/contracts `StorageKit` at runtime.

ASSUMPTIONS:
- Spark writes every struct field explicitly, using null where there is no value, and writes no whitespace or raw control bytes. The reader enforces this strictly, and the real run conforms: 1.5M rows, 0 failures.
- In v2, the Parquet stand-in files are still hash-verified by the loaders, as in v1. The JSON Lines copies are verified separately by the reader, so both are read.

RISKS:
- Verification reads both the Parquet files and the jsonl copies, which costs extra I/O.
- Retries can nest: the HEAD and GET retries in ObjectStoreRunDirectory sit inside the reader's whole-file retry, so the worst case is the product of the two attempt budgets.
- Node-property mappings on the real run include `provenance` struct and array columns. The existing validator refuses those as UNSUPPORTED_MAPPING. This is pre-existing and out of scope here, but a full real Neptune load will still be Incomplete until it is decided.
- The probe used 4096 for max-property-value-bytes. A deployment value of 512 may reject long titles.

MANUAL ACTION REQUIRED:
- Deployment config must set the three new keys.
- The composition root must pass `Some(ItemKeyScan(jsonLinesRowSource, settings))` to DynamoDbManifestLoader and wire the reader's `onRetry` to the RunLedger.
- The tests/contracts harness constructs `DynamoDbManifestLoader` with 4 arguments and uses v1 fixtures. It still compiles and passes (default `keyScan = None`), but it does not cover v2. That is test-engineer's area if v2 contract coverage is wanted.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the reader's fail-closed behaviour and the v2 Neptune and DynamoDB rules. The bounded AWS load test is deferred to Phase 12 or later, as the work order states.
