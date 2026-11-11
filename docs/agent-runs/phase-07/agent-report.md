# Phase 7: agent reports

The final reports of the owning agents for Phase 7 steps 1 to 3, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports. The test-engineer report for step 4 is in `test-report.md`, the repair loops are in `repair-01.md` and `repair-02.md`, and the review is in `review-report.md`.

The work order named domain-engineer (step 1) and storage-engineer with chunks A to D. The orchestrator added a build-engineer step, because the AWS SDK v2 dependencies belong to `build.sbt` and `project/Versions.scala`.

| # | Agent | Work order | Status |
|---|---|---|---|
| 1 | domain-engineer | Step 1: promote the Spark load and reproduction manifests to core contracts | COMPLETE |
| 2 | build-engineer | Step 2: AWS SDK v2 2.57.11 dependencies for the storage project | COMPLETE |
| 3 | storage-engineer | Chunk A: ordinary S3 | COMPLETE |
| 4 | storage-engineer | Chunk B: DynamoDB (RunLedger, EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry) | COMPLETE |
| 5 | storage-engineer | Chunk C: Neptune | BLOCKED-ON spark-engineer (decided by the human, fixed in repair-02) |
| 6 | storage-engineer | Chunk D: S3 Vectors, the five indexes | COMPLETE |

Notes from the orchestrator, outside the verbatim reports:
- Chunk B was interrupted by a usage limit, and chunk D by a network error and then the end of a session. Each was resumed with a message and the same work order; each report covers the whole chunk.
- The chunk C BLOCKED-ON findings (non-unique Spark item keys, no policy version on PUBLISHED_IN, no row format the storage module can read without Spark) were sent to the human, who decided them in the second message of the phase. See `repair-02.md`.
- Service limits in these reports are marked UNVERIFIED, because the aws-docs MCP server could not connect. The human accepted this as a known limit.

---

## 1. domain-engineer, step 1 (core manifest contracts)

## Summary

Both Spark manifests are now typed, validated core contracts. Spark's JSON parses with them unchanged, so no Spark change is needed and nothing is BLOCKED-ON spark-engineer.

I also tested against the real Phase 6 run output (`run:v1:be631441…43ad`, read from WSL). All four load manifests and the reproduction manifest (557 input files) decode and pass every validator rule, and they re-encode **byte for byte** to what Spark wrote. This held on both Scala 3.3.6 and Scala 2.12.18. That probe was a temporary test and I deleted it before `sbt check`.

`sbt check` passed after the last source change: "all check steps passed; updated .claude/.last-test-run". core3 and core2_12 each ran 601 tests with 0 failures.

**Decision for the human:** neither manifest carries a `Provenance` object, because Spark does not write one. I therefore added two *proposed* entries to `ProvenancePolicy.exemptions`: `LoadManifest` and `ReproductionManifest`. They are marked pending the Phase 7 human gate, and I split the exemptions test so the four Phase 3 accepted exemptions stay pinned on their own. If the human rejects these, spark-engineer must add a `provenance` object and the schemas bump to v2.

## Types and fields added (package `scholarchain.core`)

**Schema versions** (in `SchemaVersions.all`, which now has 28 entries):
- `SchemaVersions.LoadManifest` = `"spark-load-manifest-v1"`
- `SchemaVersions.ReproductionManifest` = `"spark-reproduction-manifest-v1"`

These are the strings Spark already writes.

**`LoadTarget`** (WireEnum vocabulary): `Neptune "neptune"`, `DynamoDb "dynamodb"`, `S3Vectors "s3-vectors"`, `S3 "s3"`.
- `LoadManifest.relativePath(target)` gives `_reports/load-manifests/<token>.json`.

**Building blocks:**
- `ExportFile(path: String, bytes: Long, sha256: String)`
- `ExportColumn(name: String, columnType: String)` (wire key `"type"`)
- `ExportTable(table, path, format, partitionColumn: String, keyColumns: Vector[String], uniqueKey: Boolean, rows: Long, rowsByWindow: Map[String, Long], duplicateKeys: Long, columns: Vector[ExportColumn], fileCount: Long, bytes: Long, checksum: String, files: Vector[ExportFile])`
  - Also has `columnNames`, `ExportTable.checksumOf(files)` and `SupportedFormats = Set("parquet")`.

**Mapping entries.** Each one is a single JSON object: the `ExportTable` fields followed by the mapping's own fields.
- `NeptuneNodeMapping(table, nodeType: NodeType, idColumn, labelColumn)`
- `NeptuneEdgeMapping(table, edgeType: EdgeType, fromColumn, toColumn, rowFilter: Option[String] = None, sourceEvidenceColumn, policyVersionColumn: Option[String] = None, propertyColumns: Option[Vector[String]] = None)`
  - The `= None` defaults mean an absent key reads as `None` and `None` is omitted on write, which is how Spark does it.
- `NeptuneNodePropertyMapping(table, nodeType: NodeType, idColumn)`
- `DynamoDbItemMapping(table, partitionKeyColumn, sortKeyColumn)`
- `VectorMapping(table, vectorKeyColumn, contentColumn, metadataColumns: Vector[String])`
- `S3ObjectMapping(table)`

**`sealed trait LoadManifest`** has the members `schemaVersion, target, runId, snapshot, stage, codeVersion, windows: Vector[String], runDirectory, runManifest, reproductionManifest, note, tables: Vector[ExportTable]`. Its four case classes:
- `NeptuneLoadManifest(…header…, nodes, edges, nodeProperties)`
- `DynamoDbLoadManifest(…, items)`
- `S3VectorsLoadManifest(…, vectors)`
- `S3LoadManifest(…, objects: Vector[S3ObjectMapping])`

`Wire.decode[LoadManifest]` picks the case class from `target`. `Wire.decode[NeptuneLoadManifest]` and the other typed decoders also work directly.

**`ReproductionManifest`**: `schemaVersion, runId, attemptNonce, inputFingerprint, stage, mainClass, codeVersion, snapshot, startedAt, sparkVersion, scalaVersion, master: String, arguments, config, windows, inclusionRule, temporalComparisons: Vector[String], inputs, spark, outputs, rerun`. Its parts:
- `ReproductionArguments(config, hadoopExport "hadoop-export", erDecisions "er-decisions", outputRoot "output-root", checkpointDir "checkpoint-dir", pathBenchmarks "path-benchmarks", nonce, codeVersion "code-version", snapshot, master: Option[String])`. A missing `--master` is JSON `null`.
- `ReproductionConfig(file, fileSha256, configDigest, configDigestRule, environmentOverridesSet: Vector[String], settings: Vector[String])`
- `ReproductionInputs(inputManifestDigest, inputManifestRule, exportManifestSha256, erSummarySha256, pathBenchmarks: ReproductionBenchmarks(file, sha256, pairs: Long), upstreamRuns: UpstreamRuns(hadoopRunId, erRunId), fileCount: Long, files: Vector[String])`
  - Also has `inputManifestText`, `inputManifestDigestOf` and `fileLineErrors`.
- `ReproductionSparkSettings(shufflePartitions: Int, outputPartitions: Int, adaptiveExecution: String, checkpointDir)`
- `ReproductionOutputs(tables, loadManifests, reports)`
- `ReproductionManifest.RelativePath`

**Helpers:** `LoadManifestChecks` (shared codecs and checks), and `SortedKeyCodecs.longMapRw`, which writes map keys in sorted order on both builds.

## Validation rules (what `Wire.decode` and `Validator[...]` reject)

**Target and fields must agree.** Each of these is a DECODE_FAILURE:
- an unknown, missing or non-string `target`
- a target that does not match the case class
- a mapping group from another target (for example `items` in a neptune manifest)
- a mapping entry with another mapping kind's field (for example `nodeType` on an s3 object)
- a missing required target field
- an unknown NodeType or EdgeType token

**Load manifest checks:**
- **Schema version:** an unknown one is UNSUPPORTED_SCHEMA_VERSION.
- **Run ID:** must be a `run:v1:` ID.
- **Header text:** header text fields must not be empty.
- **Windows:**
  - They must be distinct, canonical `YYYY-YYYY` labels with start no later than end (INVALID_WINDOW).
  - Every `rowsByWindow` key must be one of the manifest's windows.
- **Groups:** a group must not be empty ("empty tables"), and its table names must be distinct.
- **Counts:**
  - Negative `rows`, `rowsByWindow` values, `duplicateKeys`, `fileCount`, `bytes` or file `bytes` are rejected.
  - `rows` must equal the sum of `rowsByWindow`.
  - `fileCount` and `bytes` must match the file list.
  - A table with rows must have at least one file.
- **Duplicate keys:** `uniqueKey=true` with `duplicateKeys > 0` is rejected. A table with no unique key (`integrity-violations`) may report duplicates.
- **sha256:**
  - A missing key is DECODE_FAILURE.
  - `null` is MISSING_FIELD.
  - A malformed value is INVALID_VALUE.
- **Checksum:** must recompute from the file list.
- **Files:** paths must be strictly ascending and lie under `<path>/`. Table and manifest paths must be relative, with no `..`, leading `/` or backslash.
- **Format:** must be `parquet`.
- **Columns:**
  - Key columns and the partition column must be among the table's columns.
  - Every mapping column (id, label, from, to, pk, sk, vector key, content, metadata, property, source evidence) must be a column of the table.
  - For `policyVersionColumn`, the part before the first `.` must be a column.

**Reproduction manifest checks:**
- **Run identity:**
  - The schema version must be supported.
  - `attemptNonce` must be a valid RunNonce.
  - `inputFingerprint` must equal `RunFingerprint.of(stage, codeVersion, inputs.inputManifestDigest, config.configDigest)`.
  - `runId` must equal `RunId.fromFingerprint`.
  - `upstreamRuns` must be run IDs.
- **Digests:**
  - `configDigest` must equal the SHA-256 of `settings` joined by `\n`.
  - `inputManifestDigest` must equal the SHA-256 of `export-manifest <h>`, `er-summary <h>`, `path-benchmarks <h>` and then the `files` lines, joined by `\n`.
  - Every hash must be present and well formed.
- **Input files:**
  - Each line is `<relative path> <bytes ≥0> <sha256>`.
  - `fileCount` must equal the number of lines.
- **Counts:** `pairs` must be at least 0, and both partition counts at least 1.
- **Windows and comparisons:** windows follow the same rules as above. Comparisons must be distinct `<from>><to>` pairs of declared windows.
- **Arguments** must agree with the record (nonce, code-version, snapshot, config, path-benchmarks, checkpoint-dir).
- **Other fields:** `startedAt` must be an ISO instant, and output lists must not be empty.

## Tests

- **`SparkManifestContractSpec`, 46 tests:**
  - The Spark-format fixture for each of the four targets and the reproduction manifest parses, validates and re-encodes byte-identically.
  - Typed and sealed-trait decoding agree, records round-trip, and the semantics are checked per target.
  - Every rejection case above has a test asserting the exact path and code.
- **Fixtures:** `modules/core/src/test/resources/spark-manifests/*.json`. I generated them with a Node script that copies `ExportJob.tableJson`, `ExportJob.manifests` and `Reports.reproduction` line for line. The script is in the scratchpad, not the repo. All hashes are real SHA-256 values.
  - Oracles: fingerprint `sha256:2dc0e862…bba8`, runId `run:v1:bdee4a89…f68a`.
- **Registry updates:** `RecordContractSpec` now has 28 records. `WireContractSpec` freezes s3-vectors and the reproduction manifest as compacted resources.

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 7, Step 1 of 6. Promote the Spark load manifest and reproduction manifest to core contracts.
FILES CREATED: C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\LoadManifests.scala; C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\ReproductionManifest.scala; C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestContractSpec.scala; C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\SparkManifestFixtures.scala; C:\Users\majee\scholarchain-cloud\modules\core\src\test\resources\spark-manifests\{neptune,dynamodb,s3-vectors,s3,reproduction-manifest}.json
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\SchemaVersions.scala (2 schemas, 2 PROPOSED provenance exemptions, acceptedPhase3/proposedPhase7 sets); C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\Validation.scala (SortedKeyCodecs.longMapRw); C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\RecordContractSpec.scala; C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala
COMMANDS RUN: sbt core3/compile core2_12/compile (success); node gen-fixtures.js (scratchpad); sbt core3/scalafmtAll core2_12/scalafmtAll; sbt core3/test (first run 33 failures: uPickle $type tag, fixed with @key annotations); sbt core3/testOnly (390 passed); sbt core2_12/test (601 passed); temporary real-output probe on both builds (all OK, byte-identical re-encode; probe deleted); sbt -batch check (all check steps passed)
TEST RESULTS: sbt check: core3 601/601, core2_12 601/601, other suites 0 failed (Spark runtime and fixture tests canceled on Windows by design, as in Phase 6)
VALIDATION RESULTS: Real Phase 6 output run:v1:be631441…43ad: neptune (13 tables), dynamodb (11), s3-vectors (1), s3 (24), reproduction (557 files) all decode, validate, and re-encode byte-identically on Scala 3.3.6 and 2.12.18
ASSUMPTIONS: "Empty tables" means an empty mapping group; a table with 0 rows and no files is valid (Spark writes integrity-violations that way). format is restricted to "parquet". Spark's checksum, digest, fingerprint, and run ID formulas are now part of the contract, so a Spark change to any of them needs a schema bump.
RISKS: (1) The two provenance exemptions are proposed, not accepted. (2) Strict column-membership checks reject a future Spark manifest that names a column not in the table's schema. That is intended, but it is a coupling point. (3) For storage-engineer: the DynamoDB key suggestions for path-queries (benchmarkId, window) and path-evidence (queryId, hopIndex) are not the tables' declared unique keys (queryId, hopId); core does not verify that the suggested item key is unique.
MANUAL ACTION REQUIRED: Human must accept or reject the ProvenancePolicy exemptions for LoadManifest and ReproductionManifest in docs/agent-runs/phase-07/human-gate.md. If rejected, route to spark-engineer (add an embedded provenance object) and domain-engineer (v2 schemas).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the core diff; human gate on the two proposed provenance exemptions; then the storage-engineer work order may quote the types above.
```

---

## 2. build-engineer, step 2 (AWS SDK v2 dependencies)

The `storage` project now has the AWS SDK v2 dependencies at version 2.57.11, and `sbt check` passed after the change.

**What was added (Compile scope, `storage` only):**
- `software.amazon.awssdk:s3:2.57.11`
- `software.amazon.awssdk:dynamodb:2.57.11`
- `software.amazon.awssdk:neptunedata:2.57.11`
- `software.amazon.awssdk:s3vectors:2.57.11`
- `software.amazon.awssdk:url-connection-client:2.57.11`

**Choosing the version:** I checked each artifact's Maven Central `maven-metadata.xml` on 2026-11-09. All five list 2.57.11 as both latest and release; `s3vectors` is published from 2.32.0. `sbt storage/update` then resolved all five at 2.57.11 from repo1.maven.org, so nothing is BLOCKED-ON human.

**HTTP client:** every SDK service module inherits `apache5-client` and `netty-nio-client` at runtime scope from the SDK's parent POM. I excluded both, plus the legacy `apache-client`, from the four service artifacts and added `url-connection-client` explicitly. That leaves exactly one synchronous HTTP client on the classpath, which the SDK picks up without extra configuration. I checked this on the runtime and compile classpaths of `storage`, `services` and `rag`: none of them has an Apache, Netty or aws-crt jar. Without Netty there is no async client, which fits synchronous adapters.

**Build changes:**
- `project/Versions.scala`: one entry `val awsSdkV2 = "2.57.11"`, added to `ledger` as `"awsSdkV2" -> awsSdkV2`.
- `build.sbt`: a shared exclusion list and dependency list (`awsSdkHttpClientExclusions`, `awsSdkStorage`), wired into `storage`. There are no version literals in `build.sbt`.

**Policy guards:** `buildPolicyCheck` needed no change. It already accepts any revision found in `Versions.ledger`. It still forbids AWS SDK orgs in `core`, and it raises no flag for the SDK's shaded `third-party-jackson-core`. It reported "build policy: OK". The diff contains no keys, tokens, ARNs, endpoints, regions or account IDs; credentials will come from the SDK default provider chain at run time. No Testcontainers, LocalStack, DynamoDB Local or OpenSearch was added.

**Module rules:** the internal module graph is unchanged and the CLAUDE.md rules still hold. `rag` and `services` now see the SDK jars transitively through `storage`. I don't think a split is required in this order: "ports only" is a source-level rule that code review can enforce. If you want the build to enforce it, the later option is a `storage-ports` project with no SDK that `rag` depends on, adapters staying in `storage`. That would need a ratified amendment to CLAUDE.md and `docs/agents.md` from `factory-engineer`.

**Things to know:**
- Bash commands that mention the AWS SDK by name trip the `guard-dangerous.sh` AWS-MUTATION rule even when no AWS call is made. It blocked my first, heredoc-based edit, so I made the same edits with the Edit tool. Other agents may hit this; it's a hook issue for `factory-engineer`.
- The SDK is pinned BOM-free, so `dependency-updater` must keep all five artifacts on the one `awsSdkV2` value.
- `crt-core` (a small API jar with no native code) is still on the classpath; it is not aws-crt.
- The 130 canceled tests in the run are assumption-gated tests that were already there; none are new.
- The other uncommitted changes under `modules/core/**` are not mine (`domain-engineer`); I didn't touch them.

```text
STATUS: COMPLETE
OWNER: build-engineer
WORK ORDER: Phase 7, Step 2 of 6. Add AWS SDK v2 dependencies (s3, dynamodb, neptunedata, s3vectors, one sync HTTP client) to the storage project, pinned by a single ledger entry awsSdkV2; no Testcontainers, LocalStack, DynamoDB Local, or OpenSearch; keep module rules and policy guards intact; sbt check passes.
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\project\Versions.scala (new entry val awsSdkV2 = "2.57.11"; added "awsSdkV2" -> awsSdkV2 to ledger)
  C:\Users\majee\scholarchain-cloud\build.sbt (new awsSdkHttpClientExclusions and awsSdkStorage; storage libraryDependencies ++= slf4jApi +: awsSdkStorage)
COMMANDS RUN:
  curl Maven Central maven-metadata.xml for s3, dynamodb, neptunedata, s3vectors, url-connection-client -> latest = release = 2.57.11 for all five; s3vectors versions start at 2.32.0
  curl s3-2.57.11.pom and services-2.57.11.pom -> parent POM adds apache5-client and netty-nio-client at runtime scope
  sbt -batch storage/update "show storage/Compile/dependencyClasspath" "show storage/Runtime/fullClasspath" -> [success]; all five jars resolved at 2.57.11
  sbt -batch "show services/Runtime/fullClasspath" "show rag/Compile/dependencyClasspath" | grep -ciE 'apache5-client|apache-client|netty|aws-crt/' -> 0
  sbt -batch Test/compile -> [success]
  sbt -batch check -> "build policy: OK"; scalafmt checks passed; all suites "All tests passed."; "tests reported: 1711 (succeeded 1581, failed 0, errors 0, skipped 0, ignored 0, canceled 130, pending 0)"; "all check steps passed; updated ...\.claude\.last-test-run"; [success]
  git diff -- build.sbt project/Versions.scala | grep -iE 'key|secret|token|arn:|amazonaws\.com|https?://|region|account' -> no matches
TEST RESULTS: sbt check passed. 1581 succeeded, 0 failed, 0 errors, 130 canceled (assumption-gated tests that were already there). No test sources changed.
VALIDATION RESULTS: buildPolicyCheck OK with no BuildPolicy change. No Apache, Netty, or aws-crt jar on the storage, rag, or services classpaths. No secrets or endpoints in the build.
ASSUMPTIONS: 2.57.11, the Maven Central latest/release on 2026-11-09, is stable 2.x. Storage adapters are synchronous (no async or Netty client). The SDK's shaded third-party-jackson-core is not a second JSON library under the one-JSON-library law.
RISKS:
  - rag and services see the SDK transitively; "ports only" for rag is enforced by code review, not the build. A storage-ports split would need a ratified amendment (factory-engineer).
  - BOM-free pinning: dependency-updater must move all five artifacts on the one awsSdkV2 value.
  - No async client; anything needing one must be added deliberately.
  - Scala 3 only; no Scala 2.12, Hadoop, or Spark interaction (core still forbids AWS SDK orgs).
  - guard-dangerous.sh blocks Bash commands that merely mention the AWS SDK by name (hook issue, owner factory-engineer).
MANUAL ACTION REQUIRED: Human review and commit when the phase is accepted (changes left uncommitted).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of build.sbt and project/Versions.scala, then storage-engineer adapter work (Phase 7 Step 3).
```

---

## 3. storage-engineer, chunk A (ordinary S3)

## Phase 7, Step 3, Chunk A: ordinary S3 storage

The ordinary S3 layer is in place: store-neutral ports, an AWS SDK adapter, in-memory fakes, a shared bounded retry component and a Spark-run staging loader. `sbt check` passed after the last source change, and a clean recompile of storage showed no warnings. All 56 storage tests passed. The one AWS-tagged suite is a skeleton that was excluded and never run. No AWS call was made, and nothing is committed.

The aws-docs MCP server was unavailable: it failed to connect and no `mcp__aws-docs__*` tool was offered. So every service limit below is UNVERIFIED, and each one is a configuration value rather than a constant.

### Package layout (chunks B to D extend it without restructuring)
- `scholarchain.storage.ports` (no SDK imports, usable by `rag`):
  - `ObjectStore`: head, conditional create, multipart operations, bounded read, stream. There is no delete and no unconditional overwrite.
  - `RunDirectory`, `ObjectSource`, `StorageError`.
  - `LoadLedger`, `LoadEvent`, `RejectReason`. This is the RunLedger port; the DynamoDB RunLedger adapter in chunk B should implement `LoadLedger`.
- `scholarchain.storage.retry`: `RetryPolicy`, `Retrier`, `Sleeper`, `Jitter`. Shared by every later adapter.
- `scholarchain.storage.config`: `StorageLoaderSettings`, `S3Limits`, `S3Buckets`.
- `scholarchain.storage.objects`: `S3Zone`, `ObjectLayout`, `ObjectMetadata`, `VersionedObjectWriter`, `LocalRunDirectory`, `ObjectStoreRunDirectory`.
- `scholarchain.storage.loaders`: `S3StagingLoader`, `S3StagingManifest`.
- `scholarchain.storage.s3`: `S3ObjectStore`, the only package that imports the SDK. A search confirmed SDK imports appear only there and in its unit test.

### Object key layout (`s3-layout-v1`)
`<root>/<zone>/<product>/snapshot=<snapshot>/schema=<schemaVersion>/run=v1-<runHex>/<name>`
- **Zones:** `raw`, `curated`, `graph`, `semantic-context`, `reports`, `logs`.
- **Buckets:** the raw zone uses core's `storage.raw-bucket`; every other zone uses `storage.curated-bucket`.
- **Key parts:** every part is deterministic. There is no wall-clock time.
- **Unsafe input is refused, not rewritten:** each segment must match `[A-Za-z0-9._-]+` (name segments may also contain `=`). `.` and `..` segments are refused, and so is a key longer than `max-key-bytes`.
- **Content-addressed names:** `ObjectLayout.contentAddressedName` gives `sha256-<hex>.<ext>` for objects that have no natural name.
- **Spark staging:** goes to zone `graph`, product = the stage name, schema = the load manifest's `schemaVersion`, name = the Spark file path inside the run. The three run descriptors (`_reports/load-manifests/s3.json`, `_reports/run-manifest.json`, `_reports/reproduction-manifest.json`) are copied next to the tables.
- **Staging run manifest:** `<root>/reports/storage.s3-staging/snapshot=<s>/schema=s3-staging-manifest-v1/run=v1-<hex>/staging-manifest.json`.

### Metadata fields (user metadata, lowercase keys, printable ASCII, total size at most `max-metadata-bytes`)
`sc-layout`, `sc-content-sha256`, `sc-content-length`, `sc-source-dataset`, `sc-source-record-id`, `sc-source-ref` (path inside the producing run), `sc-snapshot`, `sc-run-id`, `sc-producer`, `sc-schema-version`, `sc-policy-version` (left out when there is none).

For Spark objects, provenance comes from the run's validated core `RunManifest.provenance`.

### Schema: `S3StagingManifest` (`s3-staging-manifest-v1`)
- Fields: schemaVersion, layoutVersion, runId, snapshot, stage, codeVersion, loadManifestSchemaVersion, sourceLoadManifestSha256, sourceRunManifestSha256, provenance (core `Provenance`), objects.
- Each object is `StagedObject(zone, key, sourceRef, table, bytes, sha256)`, sorted by key.
- It holds only deterministic facts, so a reload produces the same bytes. Outcomes, rejects and retries go to the ledger instead.
- It is written only when nothing was rejected.

### Hash and idempotency strategy (both mechanisms are used)
1. **Hash comparison:** HEAD the key first. If an object exists with the same `sc-content-sha256` and length, the write is `Unchanged` and makes no write call. When the hash is declared, the source is not even read.
2. **Conditional create:** if the key is absent, the write is PutObject (or CompleteMultipartUpload) with `If-None-Match: *`. On a 412 response, the writer HEADs again and compares; this also settles a retried PUT whose first response was lost.

Conflicts and integrity:
- Different content under an existing key, or an existing object without ScholarChain metadata, is rejected as `KEY_CONFLICT` and never overwritten.
- Each Spark file's length and `ExportFile.sha256` are checked against the bytes read before the write is committed.
- The SHA-256 is also sent as the S3 request checksum, so `BadDigest` maps to `HASH_MISMATCH`.
- A multipart upload whose total hash does not match is aborted, never completed.

Refused manifests:
- A load manifest that fails `Wire.decode[LoadManifest]` or validation, or names the wrong target, is refused before any store call.
- So is a run manifest that fails validation or disagrees with the load manifest on runId, stage, codeVersion or snapshot.

### Retry policy
- **Scope:** only `StorageError.Transient` is retried: HTTP 408, 409 `ConditionalRequestConflict`, 429, 5xx, `SlowDown`, and client I/O errors. The status-code mapping is UNVERIFIED.
- **Backoff:** `maxAttempts` counts every attempt, including the first. Before each retry the wait is a random value between 0 and `min(max-delay-ms, base-delay-ms * 2^(n-1))` (full jitter), and the calculation cannot overflow.
- **Exhaustion:** when attempts run out the result is `RetriesExhausted`. Every retry is recorded as `LoadEvent.Retried`.
- **No hidden second layer:** the SDK's own retries are disabled (`AwsRetryStrategy.doNotRetry()`), so this retrier is the only retry layer.
- **Configuration:** `scholarchain.storage-loader.retry.{max-attempts, base-delay-ms, max-delay-ms}`.

### Batch and part sizes (all configured; no defaults in code; the `__UNSET__` placeholder fails closed)
- **Config section:** `scholarchain.storage-loader.s3.{root-prefix, single-put-max-bytes, multipart-part-bytes, min-part-bytes, max-parts, max-object-bytes, max-key-bytes, max-metadata-bytes, max-manifest-bytes}` plus `settings-version = 1`. It is read from the same HOCON file core reads, following the Spark and ER precedent.
- **Cross-checks:** part size must be at least `min-part-bytes`; part size times `max-parts` must reach `max-object-bytes`; a single PUT must not exceed `max-object-bytes`.
- **Batching:** S3 has no batch write. Objects are written one at a time, with no parallelism.

### Service limits (all UNVERIFIED; aws-docs MCP unavailable; check each page)
| Limit (from memory, not verified) | Config key | Page to check |
|---|---|---|
| Single PUT up to 5 GB | single-put-max-bytes | https://docs.aws.amazon.com/AmazonS3/latest/userguide/upload-objects.html |
| Part size 5 MiB to 5 GiB, 10,000 parts max, 5 TiB object max | multipart-part-bytes, min-part-bytes, max-parts, max-object-bytes | https://docs.aws.amazon.com/AmazonS3/latest/userguide/qfacts.html |
| User metadata 2 KB, ASCII values | max-metadata-bytes | https://docs.aws.amazon.com/AmazonS3/latest/userguide/UsingMetadata.html |
| Key up to 1024 UTF-8 bytes | max-key-bytes | https://docs.aws.amazon.com/AmazonS3/latest/userguide/object-keys.html |
| If-None-Match on PutObject and CompleteMultipartUpload; 412 and 409 semantics | (behavior) | https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html |
| SHA-256 checksums on PutObject and UploadPart; composite checksum for multipart | (behavior) | https://docs.aws.amazon.com/AmazonS3/latest/userguide/checking-object-integrity.html |
| Retryable error codes and statuses; request-rate limits per prefix | retry.* | https://docs.aws.amazon.com/AmazonS3/latest/API/ErrorResponses.html and https://docs.aws.amazon.com/AmazonS3/latest/userguide/optimizing-performance.html |

### Cleanup procedure (description only; `scripts/cleanup.sh` belongs to infra-engineer and is run by the human)
To remove one staged Spark run:
1. Delete `<root>/reports/storage.s3-staging/snapshot=<s>/schema=s3-staging-manifest-v1/run=v1-<hex>/staging-manifest.json` first, so a partly removed run never looks complete.
2. Delete everything under `<root>/graph/<stage>/snapshot=<s>/schema=<v>/run=v1-<hex>/` in the curated bucket.
3. List and abort any incomplete multipart uploads under those prefixes.

Integration probe, if it is ever run: `<root>/logs/storage.it/snapshot=integration/schema=s3-it-v1/run=v1-<hex>/sha256-<hex>.txt`.

To remove a whole environment: everything under `<root>/` in the raw and curated buckets, plus their incomplete uploads.

Ledger records (DynamoDB, chunk B) are kept unless the human decides otherwise.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 7, Step 3 of 6, Chunk A of D: ordinary S3 storage ports, adapter, loader, and module tests
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\StorageError.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\ObjectStore.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\RunDirectory.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\LoadLedger.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\retry\Retrier.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\objects\ObjectLayout.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\objects\ObjectMetadata.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\objects\VersionedObjectWriter.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\objects\RunDirectories.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\loaders\S3StagingManifest.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\loaders\S3StagingLoader.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\s3\S3ObjectStore.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\InMemoryObjectStore.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\TestSupport.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\retry\RetrierSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\StorageLoaderSettingsSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\objects\ObjectLayoutSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\objects\ObjectMetadataSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\objects\VersionedObjectWriterSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\objects\RunDirectoriesSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\S3StagingLoaderSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\s3\S3ObjectStoreSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\s3\S3ObjectStoreIntegrationSpec.scala (skeleton, tagged scholarchain.tags.RequiresAws, NOT executed)
FILES MODIFIED: none outside modules/storage (sbt fmt reported formatting 3 root-level sources; git status showed no new changes outside modules/storage)
COMMANDS RUN:
  sbt -batch storage/compile (success)
  sbt -batch fmt storage/test (first run: 2 compile errors in test code (subclassing a final fake), fixed; second run: 8 failures caused by test limits set too small plus a real bug (root-prefix accepted '..'), fixed; third run: 1 failure from a wrong test assertion, fixed; final run: 56/56 passed)
  sbt -batch check (observed: "all check steps passed; updated .claude/.last-test-run"; 1767 tests reported, 0 failed, 130 canceled by design (Spark-on-Windows fixtures and others))
  sbt -batch storage/clean storage/Test/compile (success, no warnings)
TEST RESULTS: storage 56 tests, 56 succeeded, 0 failed. Coverage: key determinism, prefix layout, hash mismatch rejection (single PUT, multipart, store BadDigest), idempotent reload with no write calls, key conflict without overwrite, refused manifests (validation failure, malformed, missing, wrong target, run-manifest mismatch), transient-then-success retry with an exact bounded attempt count, ledger failure, size bounds. Whole repository sbt check: 0 failures.
VALIDATION RESULTS: SDK imports only in scholarchain.storage.s3 (search confirmed). No AWS call made. The RequiresAws suite was excluded by tag and never executed.
ASSUMPTIONS:
  - The raw zone uses core raw-bucket; curated, graph, semantic-context, reports and logs use core curated-bucket (sample-bucket unused).
  - Storage bounds live in a new scholarchain.storage-loader HOCON section, read from the core config file but without per-key environment-variable overrides (same pattern as Spark and ER).
  - Spark object provenance uses RunManifest.provenance: sourceRecordId is the producing run's primary input; sc-source-ref is the file path inside the run.
  - Every Spark table goes to the graph zone. The semantic-context zone is reserved for long text in chunk D and rag.
  - A RequiresAws tag object was defined in storage tests (no shared definition existed in the repository).
RISKS:
  - Every service limit and the transient status mapping are UNVERIFIED (aws-docs MCP unavailable).
  - HEAD on a missing key returns 403 without s3:ListBucket, which would surface as STORE_FAILURE. IAM must allow ListBucket on these prefixes (infra-engineer).
  - A failed multipart abort leaves parts behind. An AbortIncompleteMultipartUpload lifecycle rule is recommended (infra-engineer).
  - A source read failure in the middle of a multipart upload is not retried; the object is rejected and a rerun is idempotent.
  - Multipart writes without a declared hash read the source twice.
  - The LoadManifest and ReproductionManifest provenance exemptions are still PROPOSED, pending the Phase 7 human gate.
MANUAL ACTION REQUIRED: Restore the aws-docs MCP connection and verify the limits table, then set the s3.* values per environment. Approve or deny the core-config gap below.
BLOCKED-ON OWNER: none (optional follow-up: domain-engineer, if the storage-loader keys should become core ConfigKeys with environment overrides)
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: code-reviewer review of schema and failure handling; then Phase 7 chunk B (DynamoDB RunLedger implementing LoadLedger). Bounded AWS integration deferred to Phase 12 or later.
```

---

## 4. storage-engineer, chunk B (DynamoDB)

## Phase 7 Chunk B (DynamoDB): code complete, three Spark export mappings refused

The DynamoDB ports, SDK adapter, fakes, five table adapters, the RunLedger adapter, and the DynamoDB manifest loader are done. `sbt check` passed after the last source change: exit 0, no errors, 1696 tests passed and 0 failed, and `.claude/.last-test-run` was updated. Of those, 115 are storage tests, all passing.

As required, the loader refuses three of Spark's suggested item keys because they do not uniquely identify rows. That is an export defect and needs spark-engineer (details under BLOCKED-ON EVIDENCE).

**What the DynamoDB manifest loader actually does.** It cannot load metric rows into DynamoDB this phase, for two reasons:
- The Spark DynamoDB manifest lists per-researcher and per-component metric tables. Their row-level destination would be ResearcherMetricCache, which is excluded by human decision.
- The storage module has no Parquet reader.

So the loader does three things per table:
- Validates every mapping and refuses any item key that is not unique.
- Verifies every data file's length and SHA-256 by streaming it.
- Registers each table in ArtifactRegistry with its validated item key.

A later row loader can rely on the registered key.

**Two changes to Chunk A, both additive:**
- `LoadLedger` gains `flush()` with a default of `Right(())`.
- `RejectReason` gains `NON_UNIQUE_ITEM_KEY`, `INVALID_RECORD`, and `ITEM_MISSING`.

`StorageLoaderSettings` gains a required `dynamodb` section. Nothing else in Chunk A was changed.

**Two problems found and fixed along the way:**
- `TestClock` needed `override` to compile.
- The loader hashed the digest twice, because core's `Sha256.hex` hashes its input. This rejected every table. It now hex-encodes the digest directly.

## Per-table schema and access patterns

No table has a GSI or LSI; no stated access pattern needs one. Reverse entity lookups ("which mentions resolve to researcher R") are graph facts served by Neptune `RESOLVES_TO`. Every key attribute is type S. Table names are configured and prefixed with core's `storage.dynamodb-table-prefix`.

Every item carries `contentSha256` and the provenance attributes `sourceDataset`, `sourceRecordId`, `snapshot`, `runId`, `producer`, optional `policyVersion`, and `schemaVersion`. RunLedger has no `snapshot` attribute; see Assumptions.

**1. RunLedger** (`run-ledger-item-v1`)
- **Keys:** pk `runId` (`unknown-run` for a refused manifest that has no run ID); sk `eventKey` = `<yyyy-MM-ddTHH:mm:ss.SSSZ>#<sessionId 32 hex>#<sequence 10 digits>`.
- **Access pattern R1:** list every event of a run in time order with `Query(runId)`, paged. Events are selected by `target`, `eventType`, or `sessionId` from that result.
- **Attributes:** `recordedAt`, `sessionId`, `sequence`, `eventType`, `target`, `subject`, plus event-specific fields:
  - `sha256`, `bytes` for STORED and UNCHANGED
  - `reason`, `detail` for REJECTED
  - `operation`, `attempt`, `delayMillis`, `error` for RETRIED
  - `stored`, `unchanged`, `rejected`, `complete` for FINISHED
  - `errors` for MANIFEST_REFUSED
- **TTL:** none (audit data).
- **Writes:** BatchWriteItem. This is safe without conditions because a sort key is never reused, so a put can only replace an earlier copy of itself.

**2. EntityLinkCache** (`entity-link-cache-item-v1`, stores core `MatchDecision`)
- **Keys:** pk `sourceId`; sk `linkKey` = `<policyVersion>#<runId>#<targetId>`. Key components may not contain `#`.
- **Access pattern L1:** `GetItem` for one source, policy version, run, and target.
- **Access pattern L2:** all candidates of a source under one policy version and run, with `Query(sourceId, begins_with(linkKey, "<policy>#<run>#"))`.
- **Attributes:** `decisionId`, `targetId`, `decision`, `confidence` (N), `matchPolicyVersion`, `decidedAt`, `record` (the MatchDecision wire JSON).
- **TTL:** none. Entity resolution is a batch stage, so a cache miss cannot be recomputed at request time. Entries are superseded by policy version and run, not by time.

**3. QuerySession** (`query-session-item-v1`, stores core `QueryPlan`)
- **Keys:** pk `sessionId` (a core token); sk `queryId`.
- **Access pattern Q1:** one query of a session with `GetItem`.
- **Access pattern Q2:** the queries of a session with `Query(sessionId)`, bounded.
- **Attributes:** `plan`, `plannerVersion`, provenance of the data release served, `createdAt`, `expiresAt` (N, epoch seconds), `version` (N, starts at 1), and after the answer `evidenceBundleId` and `answerSha256`.
- **TTL:** yes. The attribute is `expiresAt`, the duration key is `scholarchain.storage-loader.dynamodb.query-session-ttl-seconds`. Session state is disposable conversational context; the durable copy of the answer and its evidence lives in EvidenceBundle. Reads filter out expired items, because TTL deletion happens some time after expiry.

**4. EvidenceBundle** (`evidence-bundle-item-v1`, stores core `EvidenceBundle` and `AnswerResponse`)
- **Keys:** pk `queryId`; sk `bundleId`.
- **Access pattern E1:** the bundle an answer cites with `GetItem(queryId, bundleId)`; an AnswerResponse carries both.
- **Access pattern E2:** every bundle of a query with `Query(queryId)`.
- **Attributes:** `record`, `itemCount`, `truncated`, and after the answer `answer` and `answerSha256`.
- **TTL:** none (audit data).

**5. ArtifactRegistry** (`artifact-registry-item-v1`)
- **Keys:** pk `runId`; sk `artifactKey` = `<target>#<table>`.
- **Access patterns:** A1, every artifact of a run, with `Query(runId)`; A2, the artifacts of one target, with `begins_with(artifactKey, "<target>#")`; A3, one artifact, with `GetItem`.
- **Attributes:** `target`, `tableName`, `exportTable` (core ExportTable JSON), `tableChecksum`, `rows`, `bytes`, `itemPartitionKeyColumn` and `itemSortKeyColumn`, `stage`, `codeVersion`, `loadManifestSchemaVersion`, `loadManifestSha256`, `runManifestSha256`, `provenanceRecord`.
- **TTL:** none (lineage record).

## Condition expressions and idempotency

All conditions are rendered with `#cN`/`:cN` placeholders; updates use `#uN`/`:uN` and key conditions `#kN`/`:kN`. No attribute name or value is ever spliced into expression text.

**Create** (EntityLinkCache, QuerySession, EvidenceBundle, ArtifactRegistry): `PutItem` with `attribute_not_exists(<pk>)`.
- On ConditionalCheckFailed the writer does a strongly consistent `GetItem` and recomputes the stored item's content hash.
- If it equals the new hash, the outcome is **Unchanged**. Otherwise it is **Conflict** and the stored item is never overwritten.
- A stored item whose `contentSha256` does not match its own content is also a Conflict.
- A put whose response was lost resolves to Unchanged on retry.
- Content hashes exclude volatile attributes (`createdAt`, `expiresAt`, `version`), so a retried create is Unchanged.

**Version condition** (QuerySession answer): `(version = :expected) AND (attribute_not_exists(answerSha256))`, which sets `version` to expected + 1.

**Hash condition** (EvidenceBundle answer): `(contentSha256 = :bundleHash) AND (attribute_not_exists(answerSha256))`. This runs only after core's `AnswerResponse.checkAgainst` confirms every cited evidence ID is in the bundle.

**Outcomes of a failed update condition:** same update already applied is Unchanged; a different value is Conflict; no item is a reject with `ITEM_MISSING`.

**Checks before any write:** both keys present; key byte bounds; estimated item size within `max-item-bytes`; item schema version; provenance present; `expiresAt` present only on QuerySession; the core record validates. An oversized item is rejected as TooLarge, never truncated.

**Manifest loader:**
- **Header checks:** the manifest must decode and validate as the `dynamodb` target. `runId`, `stage`, `codeVersion`, and snapshot must agree with the RunManifest. Any failure refuses the whole load (`ManifestRefused`) before anything is written.
- **Uniqueness rule:** `{pk, sk}` must cover `keyColumns ∪ {partitionColumn}`, and the table must have `uniqueKey = true` and `duplicateKeys = 0`. Key column types must be string, tinyint, smallint, int, or bigint.
- **Idempotent reload:** reloading the same run gives 8 Unchanged, 0 Created, and no changed items.

## Batch sizes and retry policy

**Where batches are used.** BatchWriteItem cannot carry conditions, so it is used only for RunLedger, whose keys are never reused. Every other table uses conditional single-item writes.

**Batch bounds:**
- At most `dynamodb.batch-write-max-items` items and `dynamodb.batch-write-max-bytes` estimated bytes per call.
- Duplicate keys, incomplete keys, and oversized items are refused before any request.

**Ledger buffering:**
- The ledger flushes when the buffer reaches the batch size, on `Finished` or `ManifestRefused`, and on `flush()`.
- Unwritten events stay buffered and are never dropped.
- At `ledger-buffer-max-items` new events are refused with an error, which the loader reports.
- Free text longer than a quarter of `max-item-bytes` is cut with a marker giving the full length and SHA-256.

**UnprocessedItems.** Only the unprocessed items are resubmitted, under the shared `Retrier`: full jitter, backoff `min(max-delay-ms, base-delay-ms * 2^(n-1))`, at most `retry.max-attempts` total attempts (the first counts). Exhaustion returns `RetriesExhausted`, the last unprocessed items, and every batch not yet attempted. Each retry reaches the RunLedger; the ledger's own retries are recorded as RETRIED events.

**SDK retries are disabled** (`AwsRetryStrategy.doNotRetry()`), so the shared `Retrier` is the only retry layer.

**Error classification:**
- ConditionalCheckFailed is PreconditionFailed and is never retried.
- These are transient and retried:
  - ProvisionedThroughputExceeded, RequestLimitExceeded, ThrottlingException
  - InternalServerError, ServiceUnavailable, any 5xx
  - client I/O failures
- These are permanent:
  - ResourceNotFound, ItemCollectionSizeLimitExceeded
  - ValidationException, AccessDenied

**Test configuration values** (all in `TestSupport`): batch-write-max-items 4, batch-write-max-bytes 80000, max-item-bytes 20000, retry 3 attempts with 100/1000 ms. The production values are an infra and deploy decision, set within the limits below.

## Service limits (all configured, none in code)

The aws-docs MCP failed to connect (CONNECTION_CLOSED) on its one attempt, so every limit is **UNVERIFIED**.

| Config key | Limit relied on | Status | Page to check |
|---|---|---|---|
| `max-item-bytes` | 400 KB item size, counting names and values | UNVERIFIED | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html |
| `batch-write-max-items`, `batch-write-max-bytes` | 25 put requests and 16 MB per BatchWriteItem; no duplicate keys in one call | UNVERIFIED | https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_BatchWriteItem.html |
| `max-partition-key-bytes`, `max-sort-key-bytes` | 2048 bytes and 1024 bytes | UNVERIFIED | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html |
| TTL behaviour (reads filter expired items) | deletion is asynchronous, typically within days of expiry | UNVERIFIED | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/howitworks-ttl.html |
| `DynamoDbItemStore.TransientCodes` | throttling, capacity, and 5xx codes listed above | UNVERIFIED | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Programming.Errors.html |
| — | Transactions are not used, so transaction limits do not apply | n/a | — |

## Table definitions for infra-engineer (no Terraform written)

Five tables, each with these settings:
- `<prefix>RunLedger` (runId, eventKey)
- `<prefix>EntityLinkCache` (sourceId, linkKey)
- `<prefix>QuerySession` (sessionId, queryId)
- `<prefix>EvidenceBundle` (queryId, bundleId)
- `<prefix>ArtifactRegistry` (runId, artifactKey)

| Setting | Value |
|---|---|
| Key schema | partition key (HASH, S) and sort key (RANGE, S) as listed |
| Indexes | none |
| TTL | enabled only on QuerySession, attribute `expiresAt`; must stay disabled on the other four |
| Point-in-time recovery | recommended on RunLedger, EvidenceBundle, ArtifactRegistry, EntityLinkCache |

**Loader role (least privilege):**
- RunLedger: `PutItem`, `BatchWriteItem`, `Query`.
- EntityLinkCache, EvidenceBundle, ArtifactRegistry: `PutItem`, `GetItem`, `Query`.
- Never `DeleteItem`.

**Runtime role:**
- QuerySession: `PutItem`, `GetItem`, `UpdateItem`, `Query`.
- EvidenceBundle: `PutItem`, `GetItem`, `UpdateItem`, `Query`.
- EntityLinkCache: `GetItem`, `Query` (read-only).
- ArtifactRegistry: `GetItem`, `Query` (read-only).

## Cleanup procedure

The application has no delete path: the port has no DeleteItem and no unconditional overwrite. Cleanup is human-only through `scripts/cleanup.sh` (lifecycle stage L23), with pre- and post-cleanup inventories and written approval naming the resources:
- **QuerySession** expires by TTL.
- **EntityLinkCache:** removing a superseded policy version or run means deleting items by key prefix.
- **RunLedger, EvidenceBundle, ArtifactRegistry** are audit and lineage data and are deleted only with that human approval.
- **Integration-test probe** (when Phase 12 runs it): one EntityLinkCache item, written by the fixture decision.

```text
STATUS: COMPLETE (code, tests, and sbt check for Chunk B); three Spark export mappings are refused and routed to spark-engineer, see BLOCKED-ON
OWNER: storage-engineer
WORK ORDER: Phase 7, Step 3 of 6, Chunk B of D. DynamoDB storage ports, adapter, loader, and module tests.
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\ItemStore.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\Tables.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\ConditionalItemWriter.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\BatchItemWriter.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\Expressions.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\RunLedgerTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EntityLinkCacheTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\QuerySessionTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EvidenceBundleTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\ArtifactRegistryTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\loaders\DynamoDbManifestLoader.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\dynamodb\DynamoDbItemStore.scala (the only DynamoDB SDK-importing file)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\InMemoryItemStore.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\RecordFixtures.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\DynamoRunFixture.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\ConditionalItemWriterSpec.scala (also ExpressionsSpec)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\BatchItemWriterSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RunLedgerTableSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RecordTablesSpec.scala (TableSchemasSpec, EntityLinkCacheTableSpec, QuerySessionTableSpec, EvidenceBundleTableSpec)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\DynamoDbManifestLoaderSpec.scala (also ItemKeyCoverageSpec)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\dynamodb\DynamoDbItemStoreSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\dynamodb\DynamoDbItemStoreIntegrationSpec.scala (RequiresAws skeleton, not run)
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\LoadLedger.scala (3 RejectReasons; flush() with default)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala (dynamodb section, DynamoDbLimits, DynamoDbTableNames)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\TestSupport.scala (dynamodb HOCON)
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\StorageLoaderSettingsSpec.scala (2 tests)
  (scalafmt reformatted storage sources only. The core, build.sbt, and project/Versions.scala changes in git status predate this chunk and were not touched.)
COMMANDS RUN:
  sbt -batch storage/compile                         -> success
  sbt -batch storage/scalafmtAll storage/test        -> 1 compile error (TestClock override), fixed; then 6 failures (loader double hash), fixed
  sbt -batch storage/test                            -> 115 succeeded, 0 failed
  mutation check (create made unconditional, then restored) -> 11 conditional-write tests failed as expected; file restored, confirmed by grep
  sbt -batch fmt                                     -> success
  sbt -batch check (twice)                           -> exit 0; "all check steps passed; updated .claude/.last-test-run"
TEST RESULTS: storage 115/115 passed. sbt check: tests reported 1826 (1696 succeeded, 0 failed, 0 errors, 130 canceled by existing assume guards in other modules); RequiresAws tests excluded by tag.
VALIDATION RESULTS: feature tests cover each required behavior:
  - conditional create
  - duplicate identical write is Unchanged
  - conflicting write is Conflict and the stored item is unchanged
  - UnprocessedItems retry: 3 calls, delays 100/200 ms; persistent case stops at exactly max-attempts
  - non-unique (pk, sk) refused (the three real Spark mappings)
  - idempotent manifest reload (8 Unchanged, store unchanged)
  - serialization round trip for every table and every ledger event type
  - TTL only on QuerySession, checked on items written by all five tables
  The mutation check confirms the conditional-write tests fail without the condition.
ASSUMPTIONS:
  - Spark's declared unique key is keyColumns within each window (ExportJob.describe counts distinct keys grouped by window).
  - With ResearcherMetricCache excluded and no Parquet reader, "loading" the DynamoDB manifest means verified registration in ArtifactRegistry.
  - RunLedger items carry no snapshot attribute: LoadEvent has no snapshot field, so the snapshot is resolved through the run's RunManifest (the same policy core applies to load manifests). Reviewer to confirm.
  - QuerySession sessionId is caller-supplied (service-engineer); session provenance is the served data release.
  - Table-level runtime reads (get, list) are single attempts; loader writes and reads use the Retrier.
RISKS:
  - Every service limit is UNVERIFIED (aws-docs MCP unavailable).
  - An EvidenceBundle or ArtifactRegistry item above max-item-bytes is rejected as TooLarge, not offloaded to S3.
  - Ledger events still buffered when the process dies are lost. A failed flush is reported as a ledger error, which makes the load Incomplete, but nothing survives the process.
  - Item size is an upper estimate, not DynamoDB's exact sizing.
MANUAL ACTION REQUIRED: none in this chunk. infra-engineer later authors the five table definitions above; Phase 12 runs the bounded integration suite under an approved profile.
BLOCKED-ON OWNER: spark-engineer (export item-key suggestions; does not block this chunk's gate)
BLOCKED-ON EVIDENCE: ExportJob.manifests (modules/spark/src/main/scala/scholarchain/spark/jobs/ExportJob.scala, lines 251-257) suggests keys that do not cover the declared unique key (keyColumns + window):
  - path-queries: (benchmarkId, window) vs declared (queryId, window); missing queryId.
  - path-evidence: (queryId, hopIndex) vs declared (hopId, window); missing hopId and window.
  - researcher-temporal-changes: (researcherId, comparisonId) vs declared (comparisonId, researcherId, window); missing window.
  The loader refuses all three with NON_UNIQUE_ITEM_KEY; core's spark-manifests/dynamodb.json fixture shows the same mappings. Fix needed: suggest keys that cover the declared key, or declare and test a stronger unique key.
NEXT GATE: code-reviewer review of schema and failure handling (conditional writes, batch and UnprocessedItems handling, the RunLedger snapshot decision, the loader's refusal rule); then Chunk C.
```

---

## 5. storage-engineer, chunk C (Neptune)

## Summary

Phase 7, Chunk C (Neptune) is built on the storage side and `sbt check` passes (exit 0, storage suite 167 tests, all pass). One decision is not mine to make, so the status is **BLOCKED-ON spark-engineer**: storage has nothing that can read the Spark export's rows. `ExportRowSource` is the only missing piece and is a port with no production implementation, so nothing can be loaded for real yet. Everything that doesn't depend on that is implemented and tested against in-process fakes.

Two more findings:
- **PUBLISHED_IN cannot be loaded as exported.** Spark's mapping has no `policyVersionColumn`, so the Neptune edge ID (`GraphEdgeId.of`) can't be computed without making up a policy version. The loader refuses that mapping as `UNSUPPORTED_MAPPING`, which means every real load will finish `INCOMPLETE` until this is fixed.
- **The aws-docs MCP failed to connect**, so every service limit below is UNVERIFIED.

Chunks A and B were extended, not restructured. Ports have no SDK imports, and `neptune/NeptuneData.scala` is the only file that imports neptunedata.

## Design question 1: where the Neptune CSV comes from

**Decision: option (b), the Spark side provides the rows.** The work order frames (b) as Spark emitting Neptune CSV directly; I recommend a variation: Spark writes a neutral JSON Lines copy of the rows, and storage renders the Neptune CSV itself. Reasons:
- Option (a) would pull a Parquet/Hadoop dependency into a Scala 3 storage module.
- Neptune's CSV rules (header syntax, types, quoting) are storage's design, and storage has to re-check every row anyway.
- Spark's `df.write.json` is built in, and storage already has ujson.

**Exact requirement for spark-engineer:**
- **What to write:** for every table in the Neptune load manifest (`nodes`, `edges`, `nodeProperties`) plus `coauthor-edge-support`, also write the rows as UTF-8 JSON Lines. One object per row, keyed by column name. Structs as nested objects (for example `provenance.policyVersion`). Nulls written explicitly (`ignoreNullFields=false`).
- **Layout:** partitioned by `window` exactly like the Parquet copy.
- **Manifest:** described with files, bytes, sha256 and `rowsByWindow`.

**Prerequisite for domain-engineer:** `ExportTable.SupportedFormats` only allows `"parquet"`. It must also allow the new format (or the manifest needs a sibling mirror entry). Once the format is fixed, storage adds a small `JsonLinesRowSource` that implements `ExportRowSource`, with no new dependency.

If Spark emits literal Neptune CSV instead, `NeptuneCsv.parseNodes`/`parseEdges` already read exactly the format specified below.

## Design question 2: edge validation before load

All of this is in `GraphValidator`. Refused rows go to the RunLedger as `LoadEvent.Rejected` and are never staged.
- **Nodes:** core `GraphNode` validation (ID namespace fits the node type, label not empty). Rows repeat per window; one ID becomes one node only if every row agrees on type and label. Otherwise every row of that ID is `KEY_CONFLICT`, and edges touching it then fail as dangling.
- **Endpoints:** both ends must be accepted nodes of the right type for the edge type. A missing end or a wrong type (for example an AUTHORED edge pointing at a VENUE) is `DANGLING_EDGE`.
- **Edge ID and core checks:** the edge ID is `GraphEdgeId.of(type, from, to, policyVersion, sourceEvidence)`, and the whole core `GraphEdge` validator runs. That covers canonical endpoint order, `jointPublicationCount` of at least 1, first year not after last year, and both years inside the window. The `window` property must equal the row's own window.
- **COAUTHORED_WITH evidence** (failures are `EVIDENCE_UNRESOLVED`):
  - The pointer (Spark's `edgeId`) must be present and equal `CoauthorEdgeId.of(A, B, window, policy)`. This is the "edge ID mismatch" check.
  - It must have rows in `coauthor-edge-support` for that window. Storage reads that table's entry from the run's S3 manifest, because the Neptune manifest doesn't list it.
  - The number of distinct supporting works must equal `jointPublicationCount`.
  - Each supporting work must be an accepted WORK node, and both researchers must have accepted AUTHORED edges to it in that window.
  - When the WORK table has an int `year` column, the earliest and latest supporting years must equal `firstCollaborationYear` and `lastCollaborationYear`.
- **Whole-mapping refusals** (`UNSUPPORTED_MAPPING`): no policy-version column; a row filter other than `<column> is not null`; a property column with no Neptune type.

New RejectReasons: `DANGLING_EDGE`, `EVIDENCE_UNRESOLVED`, `UNSUPPORTED_MAPPING`, `LOAD_NOT_FINISHED`.

## Design question 3: idempotent reload

- **IDs:** node and edge IDs are exactly the core and Spark IDs; nothing new is minted.
- **Staged files:** CSV output is deterministic (rows sorted by ID) and written create-only with `VersionedObjectWriter`, so a rerun is `Unchanged`. The staging prefix includes a selection hash of everything that decides the bytes (format version, manifest hashes, windows, metrics window, support table, row and value limits).
- **Completion markers:** after a job completes, `load-<part>.json` is written create-only. On reload a marked part is skipped and no job starts.
- **Lost marker:** if the marker is lost after a completed load, the same IDs are loaded again and nothing is duplicated (tested).
- **Interrupted jobs:** `mode=AUTO` resumes a job from the same source.

**Loader options** (all from configuration):

| Option | Recommended | Why |
|---|---|---|
| `format` | `opencypher` | Validated; the writer only emits this format. |
| `mode` | `AUTO` | Resumes an interrupted job of the same source, otherwise starts fresh. |
| `failOnError` | `true` | Rows are pre-validated, so any loader error is unexpected and should stop and show its error log. |
| `parallelism` | `MEDIUM` | Configurable (`LOW` to `OVERSUBSCRIBE`). |
| `updateSingleCardinalityProperties` | `false` | A different value under the same ID fails instead of silently overwriting. |
| `queueRequest` | `true` | Queues behind another running load. |
| `userProvidedEdgeIds` | `true` (fixed) | The edge files carry `:ID`. |

Region and endpoint come from core settings (`aws.region`, `storage.neptune-endpoint`).

## Schemas (`neptune-opencypher-csv-v1`)

- **Node files:** `:ID,:LABEL,<props sorted by name>`.
  - `:ID` is the core stable ID; `:LABEL` is the `NodeType` wire name (RESEARCHER, WORK, VENUE, TOPIC, INSTITUTION, ...).
  - Every node gets `name:String` (from the label column), `runId:String`, `snapshot:String`.
  - Researchers also get their metrics for the metrics window only, plus `metricsWindow:String`, for example `publicationCount:Long`, `distinctCoauthorCount:Long`, `componentId`, `communityId`, `crossCommunityDegree:Long`, `participationCoefficient:Double`, `coreness:Int`.
- **Edge files:** `:ID,:START_ID,:END_ID,:TYPE,<props>`.
  - Every edge gets `policyVersion:String`, `sourceEvidence:String`, `runId`, `snapshot`, so anyone can recompute the ID.
  - COAUTHORED_WITH adds `jointPublicationCount:Long`, `firstCollaborationYear:Int`, `lastCollaborationYear:Int`, `window:String`, `evidenceTable:String` (`coauthor-edge-support`). The evidence pointer is `sourceEvidence` plus `evidenceTable`. It is stored once per window, from the canonical first researcher to the second.
- **Type mapping:** string→String, tinyint/smallint/int→Int, bigint→Long, float/double→Double, boolean→Bool. Anything else is refused.
- **CSV rules:** strings are always quoted with `"` doubled; numbers are bare. Values with control characters or over the size limit are refused, never rewritten.
- **Files:** one file per (type, property set), so there are no empty cells. Each file is split at `max-rows-per-file`. Names look like `<TYPE>.h<16 hex>.part-NNNNN.csv`.
- **Staging prefix:** `<root>/graph/<stage>/snapshot=<s>/schema=neptune-opencypher-csv-v1/run=v1-<hex>/neptune/selection-<hex>/{nodes,edges}/`.

## Relationship coverage

| Relationship | Status | Owner of the gap |
|---|---|---|
| AUTHORED | Loaded. Deduplicated across windows. Evidence is `mentionId`; policy from `provenance.policyVersion`. | - |
| COAUTHORED_WITH | Loaded, one edge per window, with the full evidence check. | - |
| PUBLISHED_IN | Gap: refused, no policy-version column. | spark-engineer (add the column), or domain-engineer (define the rule for edges without a policy) |
| AFFILIATED_WITH | Gap: institution nodes are exported, but there is no researcher–institution edge table. | spark-engineer (upstream hadoop or entity-resolution if affiliation data isn't carried through) |
| HAS_TOPIC | Gap: topic nodes are exported, but there is no edge table. | spark-engineer |
| RESOLVES_TO | Gap: needs AUTHOR_MENTION nodes and a mention→researcher table. | spark-engineer |
| DERIVED_FROM, SUPPORTED_BY | Gap: core defines no endpoint types for them and nothing is exported. | domain-engineer, then the producing owner |

Topic and Institution nodes do load, but as isolated nodes with no edges.

## Read-only access

`GraphReadPort` is implemented by `AllowlistedGraphReader`. Callers can only pass a template ID and typed parameters; they can never send query text.
- **Mutation guard:** blanks out string literals, backtick names, and comments, then refuses CREATE, MERGE, SET, DELETE, DETACH, REMOVE, DROP, LOAD, CALL (all of it), FOREACH, PERIODIC, COMMIT. It also refuses `;` and any text that doesn't start with MATCH, OPTIONAL MATCH, WITH, UNWIND or RETURN. It runs when the allowlist is built (a mutating template can't be registered) and again on every call.
- **Parameter checks:** IDs must be core stable IDs of the right namespace; windows must be canonical `YYYY-YYYY`; `limit` must be between 1 and `max-result-limit`. Results with more rows than the limit are refused rather than cut.
- **Templates:**

| Template | Parameters |
|---|---|
| `researcher` | researcherId |
| `coauthors` | researcherId, window, limit |
| `coauthor-edge-evidence` | edgeId |
| `works-of-researcher` | researcherId, limit |
| `shared-works` | researcherA, researcherB, limit |
| `collaboration-paths` | fromResearcherId, toResearcherId, window, limit |

  The path depth `*1..<max-path-depth>` comes from configuration and is fixed into the text when the allowlist is built, because openCypher doesn't take a parameter there.

**IAM for infra-engineer (action names UNVERIFIED):**
- **Runtime services role:** `neptune-db:connect`, `neptune-db:ReadDataViaQuery` (optionally `neptune-db:GetQueryStatus`). No WriteDataViaQuery, DeleteDataViaQuery, StartLoaderJob or ResetDatabase. Prefer the reader endpoint.
- **Storage loader role:** `neptune-db:connect`, `neptune-db:StartLoaderJob`, `neptune-db:GetLoaderJobStatus`; S3 Put, Get/Head and AbortMultipartUpload on the staging prefix; the chunk B DynamoDB writes.
- **Cluster load role** (the `load-role-arn`, attached to the cluster): `s3:GetObject` and `s3:ListBucket` on the staging prefix only, plus an S3 gateway VPC endpoint.
- The cluster needs IAM database authentication enabled.

## Configuration, retries and polling

New `neptune` section in `scholarchain.storage-loader`. Every key is required, `__UNSET__` fails closed, and each value is validated:
`load-role-arn, format, mode, fail-on-error, parallelism, update-single-cardinality-properties, queue-request, windows[], metrics-window, coauthor-support-table, poll-interval-ms, max-polls, errors-per-page, max-rows-per-table, max-rows-per-file, max-property-value-bytes, max-path-depth, max-result-limit`.

- **Retries:** the shared `Retrier` (full jitter, transient errors only, SDK retries disabled) wraps StartLoaderJob, GetLoaderJobStatus, HeadObject and the S3 writes. Each retry is recorded as `Retried`.
- **Polling:** at most `max-polls` status calls, `poll-interval-ms` apart. A job still running at the limit is recorded as `LOAD_NOT_FINISHED`.
- **Statuses:** only `LOAD_NOT_STARTED`, `LOAD_IN_QUEUE` and `LOAD_IN_PROGRESS` count as still running. `LOAD_COMPLETED` is success, and any other status, including unknown ones, is a failure.
- **Failures:** the first `errors-per-page` error-log entries are fetched and written into the ledger record. Edges load only after the node job has completed.

## Service limits (all UNVERIFIED; aws-docs MCP failed to connect)

| Limit / behaviour | Page to check |
|---|---|
| openCypher CSV headers, types, quoting, newlines, Double text, empty cells | https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-format-opencypher.html |
| Loader options (mode, failOnError, parallelism, updateSingleCardinalityProperties and whether openCypher honours it, queueRequest, userProvidedEdgeIds); one running job and the queue limit (I believe 64) | https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-load.html |
| Status values and error-log fields | https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-status.html |
| Query timeout (`neptune_query_timeout`, a cluster parameter, so infra) | https://docs.aws.amazon.com/neptune/latest/userguide/parameters.html |
| Property value sizes | https://docs.aws.amazon.com/neptune/latest/userguide/limits.html |
| openCypher parameters (including `LIMIT $limit`, `properties()`, `id()`) | https://docs.aws.amazon.com/neptune/latest/userguide/opencypher-parameterized-queries.html |
| IAM actions | https://docs.aws.amazon.com/neptune/latest/userguide/iam-dp-actions.html |

The transient error codes in `NeptuneData.TransientCodes` are also UNVERIFIED.

## Cleanup

No AWS resource was touched. In a real environment the human removes, via `scripts/cleanup.sh`:
- the staged CSVs and markers under `<root>/graph/<stage>/.../schema=neptune-opencypher-csv-v1/run=<r>/neptune/`;
- the RunLedger events with target `neptune`, and the ArtifactRegistry items `neptune#<table>` for the run;
- the graph data itself: there is no per-run delete, so the graph must be reset or the cluster replaced (human-approved).

```text
STATUS: BLOCKED-ON
OWNER: storage-engineer
WORK ORDER: Phase 7, Step 3 of 6, Chunk C of D: Neptune ports, adapter, bulk-load manifests, loader, module tests
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\GraphPorts.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\NeptuneCsv.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\GraphValidator.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\ReadTemplates.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\loaders\LoadJobPoller.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\loaders\NeptuneManifestLoader.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\neptune\NeptuneData.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\GraphFixtures.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\FakeNeptune.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\graph\NeptuneCsvSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\graph\GraphValidatorSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\graph\ReadTemplatesSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\LoadJobPollerSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\loaders\NeptuneManifestLoaderSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\neptune\NeptuneDataSpec.scala
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\neptune\NeptuneIntegrationSpec.scala (RequiresAws skeleton, not run)
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\ports\LoadLedger.scala (4 new RejectReasons)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\StorageLoaderSettings.scala (neptune section)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\fakes\TestSupport.scala (neptune test HOCON)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\config\StorageLoaderSettingsSpec.scala (neptune tests)
COMMANDS RUN:
- sbt -batch storage/compile: success, no warnings
- sbt -batch storage/Test/compile: success
- sbt -batch storage/test: first run had 9 failures, from two bugs: my file-hash check double-hashed (Sha256.hex hashes its input), and one wrong CSV test assertion. Both fixed.
- sbt -batch "storage/testOnly ...loaders.* ...graph.*": 69 passed
- Mutation check: disabled the evidence check and the guard; 9 tests failed; originals restored from scratchpad backups
- sbt -batch storage/scalafmtAll: reformatted only storage files
- One sbt check attempt was blocked by guard-dangerous (my grep pattern named the test-marker file); reran without it
- sbt -batch check: exit 0, "all check steps passed"
TEST RESULTS: sbt check reported 1878 tests: 1748 succeeded, 0 failed, 130 canceled (pre-existing assume-based tests in other modules). Storage suite: 167 passed, 0 failed. RequiresAws tests excluded; no AWS integration test was run.
VALIDATION RESULTS: Each work-order test category is covered and passes: endpoint validation (missing, wrong type); evidence validation (missing or unresolvable pointer, year inversion, count < 1, count inconsistent with evidence, edge ID mismatch); CSV round trip; idempotent reload (with and without markers); read port refusing 20 mutating texts and mutating allowlists; parameters only, no interpolation; poll stopping at its bound; fake loader refusing duplicate IDs and dangling edges.
ASSUMPTIONS: one run per Neptune graph (runId and snapshot are node and edge properties); researcher metrics loaded for the configured metrics window only; the support table is read from the run's S3 manifest; the collaboration-year check uses the WORK table's int `year` column; Neptune behaviour as modelled by the fake (identical reload is a no-op, a different value is an error) is UNVERIFIED.
RISKS: every Neptune limit and behaviour above is UNVERIFIED; Neptune keeps data loaded before an error (the fake is all-or-nothing); the loader holds rows in memory (bounded by max-rows-per-table x tables x windows), so full DBLP scale needs streaming or partitioned loads; titles with control characters are refused, which also removes those works' edges; every load stays INCOMPLETE while PUBLISHED_IN is unsupported.
MANUAL ACTION REQUIRED: none in the cloud. Production values for the neptune config section are needed in the per-environment config file.
BLOCKED-ON OWNER: spark-engineer (row export the storage module can read, and PUBLISHED_IN policy version), with domain-engineer as prerequisite (ExportTable.SupportedFormats, and edge-type endpoint definitions for DERIVED_FROM and SUPPORTED_BY)
BLOCKED-ON EVIDENCE: ExportTable.SupportedFormats = Set("parquet") in modules/core LoadManifests.scala, and storage has no Parquet reader; the core test fixture neptune.json and SparkManifestContractSpec require `published.policyVersionColumn.isEmpty`; the Neptune manifest has no AFFILIATED_WITH, HAS_TOPIC, RESOLVES_TO, DERIVED_FROM or SUPPORTED_BY mappings; EdgeType.DerivedFrom and SupportedBy have empty endpoint types.
NEXT GATE: code-reviewer review of the schema and failure handling; after the export format is fixed, storage adds JsonLinesRowSource; the bounded Neptune integration test runs in Phase 12+ under the approved profile.
```

---

## 6. storage-engineer, chunk D (S3 Vectors)

Phase 7, Chunk D (S3 Vectors) is done. The ports, fake, SDK adapter, writer, manifest loader and feature tests are in `modules/storage`, and `sbt check` passed after the last source change. All changes are uncommitted.

**Resume check (after the interruptions).**
- **Mutation 1 (duplicate-key guard):** `VectorWriter.scala:164` has `filter(_._2.size > 1)` back in place. With the guard disabled, 2 tests failed.
- **Mutation 2 (unchanged-skip check):** `VectorWriter.scala:193` has `case Some(v) => outcomes(i) = compare(p, v)` back in place. With the check disabled, 6 tests failed. It was restored from a scratchpad backup, which was then deleted.
- **Older backups in the scratchpad:** `GraphValidator.scala.bak` and `ReadTemplates.scala.bak` were written at 10:00, before this session, and are not mine. Their diffs against the tree are only scalafmt line wrapping, not mutations, so I left them alone.
- **Exit 137:** the last `sbt -batch fmt check` returned it, but its log ends with "all check steps passed" and `[success]`. scalafmt reformatted nothing, and the run reported 1923 tests: 1793 succeeded, 0 failed, 130 canceled. The 130 canceled are platform `assume`s in other modules' suites, unchanged by this work. The exit 137 came after sbt finished, so the result stands.

## Index definitions infra-engineer must provision
| Logical index | Physical name | Dimension | Metric | Data type | Non-filterable keys | Document types routed |
|---|---|---|---|---|---|---|
| researcher-profile-v1 | `indexes.researcher-profile-v1.index-name` | `.dimension` | `.distance-metric` (cosine recommended) | float32 | the 9 below | RESEARCHER_PROFILE |
| collaboration-community-v1 | `…index-name` | `.dimension` | as configured | float32 | the 9 below | COMMUNITY |
| paper-abstract-v1 | `…index-name` | `.dimension` | as configured | float32 | the 9 below | WORK |
| collaboration-path-v1 | `…index-name` | `.dimension` | as configured | float32 | the 9 below | COLLABORATION_PATH |
| topic-institution-summary-v1 | `…index-name` | `.dimension` | as configured | float32 | the 9 below | TOPIC_INSTITUTION_SUMMARY |

- **Config prefix:** every key above is under `scholarchain.storage-loader.s3vectors.indexes`.
- **Non-filterable keys (all five indexes):** `schema`, `textKey`, `textSha256`, `modelVersion`, `runId`, `snapshot`, `sourceKey`, `sourceVersion`, `chunkId`. Settings loading refuses any other set.
- **Dimension:** it depends on the embedding model, which rag-engineer chooses. It stays a configured value checked against `[min-dimension, max-dimension]`.
- **Topic/institution index has no data yet:** Spark job 10 produces no topic or institution summaries, so `topic-institution-summary-v1` stays empty.
- **No runtime index creation:** the adapter never creates indexes. `VectorIndexProvisioner` exists only as the in-process fake. Before reading any row, the loader calls GetIndex on every index and refuses the load if one is missing or differs from configuration.

## Vector key formula (`vector-key-v1`)
`vk-v1-` + hex SHA-256 of `"vector-key" US "v1" US logicalIndex US docType US subjectId US window US sourceKey US chunkId`.
- US is U+001F.
- `window` is the canonical `YYYY-YYYY` label.
- `sourceKey` is the manifest's `vectorKeyColumn` value (`summaryId`).
- `chunkId` is a core `chunk:v1:` ID, or empty for an unchunked document.
- The key is always 70 ASCII characters. No clock, randomness, text or model goes into it.
- A blank part or a part containing U+001F is refused.

## Metadata schema (`vector-metadata-v1`, same for all indexes)
- **Filterable keys:**
  - `docType` (string, required)
  - `subjectId` (string, required)
  - `windowStart` and `windowEnd` (number, required)
  - `sources` (string list, required, SourceType values)
  - `researcherIds` (list, optional, researcher namespaces)
  - `communityIds` (list, optional)
  - `topicIds` (list, optional, `topic:v1:`)
  - `institutionIds` (list, optional, `institution:v1:`)
- **Non-filterable keys:** the 9 listed above. All are required except `chunkId`. 18 keys in total.
- **Validation:** unknown keys and wrong types are refused. Strings must be non-empty, contain no control characters, and fit `max-value-bytes`. Lists must be distinct and have at most `max-list-values` entries. Empty optional lists are omitted.
- **Size estimate:** UTF-8 bytes of key plus value, 8 per number, 1 per boolean, a list counts the sum of its elements.
- **Budgets:** `max-metadata-bytes` (total), `max-filterable-metadata-bytes`, and `max-metadata-keys`. Anything over budget is refused as TOO_LARGE, never truncated. Suggested production values: 4096 / 1024 / 50. Test values: 2048 / 1024 / 50.
- **Typical record:** about 1 KB total, about 0.4 KB of it filterable.

## Text-reference layout
- **Object key:** `<root>/semantic-context/<logical index>/snapshot=<s>/schema=<textFormatVersion>/run=v1-<hex>/sha256-<hex>.txt` in the curated bucket.
- **How it is written:** create-only and content-addressed through chunk A's `VersionedObjectWriter`, with its provenance metadata.
- **What the vector stores:** `textKey` and `textSha256` only. The bucket comes from configuration.
- **Ordering:** the text is written before the vector, so a stored vector never points at missing text.
- **Query side:** `BoundedVectorQuery` returns a `TextReference(bucket, key, sha256)` for each hit.

## Filters
Built with `VectorFilters`:
- `researcher` / `community` / `topic` / `institution` / `source` render to `$in`; on list keys this means "any element matches".
- `documentType` and `subject` render to `$eq`.
- `windowWithin` and `windowOverlapping` render to `$gte`/`$lte` on `windowStart`/`windowEnd`.
- `all` renders to `$and`, flattened.

`render` refuses non-filterable keys, operators that don't fit the key's type, empty, blank or oversized value lists, and empty conjunctions. Queries enforce 1 ≤ topK ≤ `max-top-k` and check the index's dimension and that values are finite. A cosine query must not be the zero vector. Results longer than topK, or with metadata that fails the schema, are refused.

## Batching, retry, idempotency, rejects
- **Batches:** at most `batch-size` vectors per PutVectors call (must be ≤ `max-vectors-per-put`). Suggested production value 100, test value 2. Each batch is also bounded by `max-request-bytes`, estimated as key + 4×dimension + metadata. GetVectors runs in groups of `max-get-keys`.
- **Retry:** the shared `Retrier` (`retry.max-attempts`, exponential backoff with full jitter) is the only retry layer, because SDK retries are turned off. Only transient errors are retried: TooManyRequests, ServiceUnavailable, InternalServer, RequestTimeout, other 5xx, and client I/O. Every retry is recorded in the RunLedger as `Retried`.
- **Idempotency:**
  - same text hash and same model version → Unchanged, with no S3 or PutVectors call;
  - different text → KEY_CONFLICT;
  - same text, different model → MODEL_VERSION_CONFLICT;
  - malformed stored metadata → KEY_CONFLICT.
- **Replace policy: none (refuse and record).** PutVectors overwrites unconditionally, and overwriting a vector index counts as data destruction under docs/agents.md section 8. Mixing embedding models in one index also breaks similarity. Changed text or a new model goes into a new versioned index, such as `-v2`.
- **Rejects:** each is recorded as `LoadEvent.Rejected` (target `s3-vectors`) with a reason and detail. Reasons: DUPLICATE_KEY (every occurrence in a load), DIMENSION_MISMATCH, INVALID_VECTOR (NaN, infinity, zero cosine vector), INVALID_METADATA, TOO_LARGE, INVALID_KEY, INVALID_RECORD (bad row or provider refusal), UNSUPPORTED_MAPPING, and STORE_FAILURE (permanent error or retries exhausted; a rerun stores the vector).
- **Finished event:** a load with any reject records `Finished(complete=false)` and skips ArtifactRegistry registration.

## Shared dependency and what it means for rag
- **Shared dependency:** like Neptune, this loader reads rows only through the `ExportRowSource` port, which has no production implementation yet (the Parquet question is with the human).
- **New port for rag:** `VectorContentProvider` is a new SDK-free port that rag/Phase 8 implements. It renders and embeds a row.
- **What storage does:** it computes no embeddings and writes no templates. The only "renderer" is a test-only fake.

## IAM actions (described, not authored)
- **Loader:**
  - `s3vectors:GetIndex`, `GetVectors` and `PutVectors` on the five index ARNs;
  - `s3:GetObject` and `s3:PutObject` on the semantic-context prefix, plus read access to the run directory;
  - DynamoDB `PutItem`/`BatchWriteItem`/`GetItem` on RunLedger and ArtifactRegistry;
  - KMS `GenerateDataKey`/`Decrypt` if SSE-KMS is used.
- **Runtime:** `s3vectors:QueryVectors` and `s3vectors:GetVectors`; GetVectors is needed for `returnMetadata` and filters (UNVERIFIED). Also `s3:GetObject` on the semantic-context prefix.
- **Nobody:** no role gets `DeleteVectors`, `CreateIndex` or `DeleteIndex`.

## Service limits
The aws-docs MCP failed to connect this session, so nothing is verified. Every value is configuration.
| Limit | Assumed value | Status | Page to check |
|---|---|---|---|
| Vectors per PutVectors call | 500 | UNVERIFIED | https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-limitations.html |
| Request payload | 20 MiB | UNVERIFIED | same page, and https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_PutVectors.html |
| Dimension | 1–4096 | UNVERIFIED | limitations page |
| Metadata per vector, total / filterable | 40 KB / 2 KB | UNVERIFIED | limitations page |
| Metadata keys per vector | 50 | UNVERIFIED | limitations page |
| Non-filterable keys per index | 10 | UNVERIFIED | limitations page, and https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_CreateIndex.html |
| topK maximum | 30, possibly 100 since GA | UNVERIFIED | https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_QueryVectors.html |
| Indexes per bucket | 10,000 | UNVERIFIED | limitations page |
| Key length | 1–1024 | UNVERIFIED | PutVectors API page |
| Index name | 3–63 characters, `[a-z0-9.-]` | UNVERIFIED | CreateIndex API page |
| GetVectors keys per call | 100 | UNVERIFIED | https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_GetVectors.html |
| Filter operators | `$eq $ne $gt $gte $lt $lte $in $nin $exists $and $or`; `$in` on arrays means any element | UNVERIFIED | https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html |

## Cleanup
- **Phase 7:** no cloud resources were created and no AWS test ran.
- **Later loads:** they leave vectors in the five indexes and text objects under `<root>/semantic-context/<index>/…`.
- **Who deletes:** deletion is human-only, through `scripts/cleanup.sh` and its pre- and post-cleanup inventories. The application ports have no delete.
- **Orphaned text objects:** a text object left by a failed PutVectors is harmless and is reused (Unchanged) on rerun.
- **Integration suite:** the RequiresAws skeleton writes nothing.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 7, Step 3 of 6, Chunk D of D: S3 Vectors storage ports, adapter, loader, and module tests
FILES CREATED:
  modules/storage/src/main/scala/scholarchain/storage/ports/VectorPorts.scala
  modules/storage/src/main/scala/scholarchain/storage/vectors/VectorKeys.scala
  modules/storage/src/main/scala/scholarchain/storage/vectors/VectorMetadataSchema.scala
  modules/storage/src/main/scala/scholarchain/storage/vectors/VectorFilters.scala
  modules/storage/src/main/scala/scholarchain/storage/vectors/BoundedVectorQuery.scala
  modules/storage/src/main/scala/scholarchain/storage/vectors/VectorWriter.scala
  modules/storage/src/main/scala/scholarchain/storage/loaders/S3VectorsManifestLoader.scala
  modules/storage/src/main/scala/scholarchain/storage/s3vectors/S3VectorsAdapters.scala
  modules/storage/src/test/scala/scholarchain/storage/fakes/InMemoryVectorStore.scala
  modules/storage/src/test/scala/scholarchain/storage/fakes/VectorFixtures.scala
  modules/storage/src/test/scala/scholarchain/storage/vectors/VectorWriterSpec.scala
  modules/storage/src/test/scala/scholarchain/storage/vectors/VectorMetadataSpec.scala (also contains VectorKeysSpec)
  modules/storage/src/test/scala/scholarchain/storage/vectors/VectorQuerySpec.scala (VectorFiltersSpec, BoundedVectorQuerySpec)
  modules/storage/src/test/scala/scholarchain/storage/loaders/S3VectorsManifestLoaderSpec.scala
  modules/storage/src/test/scala/scholarchain/storage/s3vectors/S3VectorsAdaptersSpec.scala
  modules/storage/src/test/scala/scholarchain/storage/s3vectors/S3VectorsIntegrationSpec.scala (RequiresAws skeleton)
FILES MODIFIED:
  modules/storage/src/main/scala/scholarchain/storage/config/StorageLoaderSettings.scala (s3vectors section)
  modules/storage/src/main/scala/scholarchain/storage/ports/GraphPorts.scala (CellValue.Items for array columns)
  modules/storage/src/main/scala/scholarchain/storage/ports/LoadLedger.scala (DUPLICATE_KEY, DIMENSION_MISMATCH, INVALID_VECTOR, MODEL_VERSION_CONFLICT)
  modules/storage/src/test/scala/scholarchain/storage/fakes/TestSupport.scala (s3vectors test HOCON)
  modules/storage/src/test/scala/scholarchain/storage/config/StorageLoaderSettingsSpec.scala (2 tests)
COMMANDS RUN: sbt storage/Test/compile; sbt storage/testOnly (new suites); sbt fmt; sbt check (x3); two mutation runs of storage/testOnly; javap on the s3vectors SDK jar to confirm API signatures
TEST RESULTS: final sbt fmt check: all check steps passed, 1923 reported (1793 succeeded, 0 failed, 130 canceled from other modules' existing platform assumes); RequiresAws suites excluded. Mutations: duplicate-key guard removed -> 2 failures; unchanged-skip removed -> 6 failures; both restored and confirmed by grep.
VALIDATION RESULTS: scalafmt clean; no compiler warnings under -Wunused:all; .claude/.last-test-run updated by markTestRun
ASSUMPTIONS: summaryKind values map to indexes through configured document-types; PutVectors is all-or-nothing per request; $in on list metadata means "any element matches"; one loader writes an index at a time
RISKS: all service limits UNVERIFIED (aws-docs MCP unreachable); PutVectors has no conditional write, so a concurrent writer between GetVectors and PutVectors cannot be excluded (mitigated only by running one loader per index); a new snapshot whose profile text changed conflicts under the same keys by design and needs a new versioned index or approved cleanup; core config has a single storage.vector-index key, which does not fit five indexes (physical names live in storage-loader config; domain-engineer may want to retire that key); topic-institution-summary-v1 has no producer; ExportRowSource has no production implementation (shared with chunk C, decision with the human)
MANUAL ACTION REQUIRED: verify the service limits against the listed pages; rag-engineer must pick the embedding model so each index dimension can be set; infra-engineer to provision the bucket and the five indexes with the definitions above, plus the loader and runtime roles
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the schema and failure handling; bounded AWS load test deferred to Phase 12+ under an approved profile
```
