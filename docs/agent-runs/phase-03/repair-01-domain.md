# Phase 3 (domain half): repair 01, domain-engineer final report

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_01F6uafgm42abmwWGsQgtw98`, 2026-11-03.

I finished all the ordered repairs and `sbt check` passes. I made one addition the work order assumed but which did not exist: a `RunManifest` record, now the 21st record type. Everything is uncommitted, I wrote only under `modules/core/`, and every schema version is still v1.

## Validation (output I saw)

- **`sbt check`:** exit 0. Both core builds report `Total number of tests run: 368`, `Suites: completed 8, aborted 0` and `Tests: succeeded 368, failed 0, canceled 0, ignored 0, pending 0`. The tally line is `tests reported: 736 (succeeded 736, failed 0, ...)`, followed by `all check steps passed; updated ...\.claude\.last-test-run`.
- **Per build:** a separate `sbt core3/test core2_12/test` run reported 368 passing for Scala 3.3.6, then 368 for Scala 2.12.18. That is up from 293 per build.
- **Format:** `sbt fmt` reformatted my files, and the `scalafmtCheckAll` step inside `check` passed.
- **Scala 3-only syntax:** a grep of the shared main and test sources for `enum`, `given`, `using`, opaque types, extension methods, `derives` and top-level definitions found only the English word "using" in two doc comments. Both builds compile with no warnings.

## What changed, finding by finding

Paths are relative to `modules/core/src/`. Each item names the test that would fail without the change.

**Decision 1: readable work and researcher IDs** (`main/.../StableIds.scala`)
- Encoding is `IdEncoding` (line 100). Work IDs are `WorkId` (265): `of`, `parse` and `isWellFormed`. Researcher IDs are `ResearcherId` (388): `orcid` and `orcidOf`.
- `StableId.namespaceOf` now handles both forms, so every existing ID check uses it. `StableId.derive` now refuses the two readable namespaces.
- Tests in `StableIdSpec`: the four percent-encoding tests (lines 30–69), "work ID: malformed readable forms are rejected" (120), "researcher ID: malformed readable forms are rejected" (165), and "pair canonicalization: identity IDs sort before ORCID-based IDs" (434). `ValidationSpec` "malformed IDs are rejected" has new readable-form cases.

**Decision 2: ORCID is the only validated scheme**
- `ResearcherId.external` rejects `openalex-author` and `dblp-person`. Both are still accepted as stored external IDs.
- In `Researchers.scala` (~76), a researcher record whose `idBasis` is not ORCID gets INVALID_VALUE at `$.idBasis.scheme`.
- Tests: `StableIdSpec` "only ORCID is a validated researcher ID scheme" (156) and `ValidationSpec` "an OpenAlex or dblp idBasis is rejected" (319).

**Decision 3: run IDs identify each attempt**
- New: `RunNonce` (729), `RunFingerprint` (740) and `RunId` (771) in `StableIds.scala`, plus `main/.../Runs.scala` with the `RunManifest` record and its validator.
- Tests: `StableIdSpec` "two attempts with identical inputs: same fingerprint, different run and decision IDs" (212) and "run ID: the attempt nonce must be 32 lowercase hex characters" (239); `ValidationSpec` "run manifest: ..." (476).

**Decision 4: the four provenance exceptions** are now a production registry, `ProvenancePolicy` (`SchemaVersions.scala:70`). Test: `RecordContractSpec` (88).

**Major 1: colliding evidence IDs**
- `EvidenceItem` gains three fields: `metric`, `window` and `communityId`. `EvidenceId.of` and `shapeError` (`StableIds.scala:571`) put the metric, window, community ID and full graph path into the hash. `Evidence.scala` validates which fields each evidence type needs.
- Tests in `StableIdSpec` (336, 347, 355): two windows, two paths to the same target, and two communities each get distinct IDs. `ValidationSpec` (380, 399) covers the stored ID and the field rules.

**Major 4: frozen JSON for every record**
- `WireContractSpec` now has 23 frozen examples covering all 21 record types, including the 10 that had none and AuthorMention on its own.
- A coverage test (260) fails if any type in `SchemaVersions` lacks a frozen example. Because each test compares the exact JSON text, renaming any field fails a test.
- I regenerated every hash with a separate `printf … | sha256sum` script that does not use the Scala code. The mention, venue, identity and dataset-snapshot hashes came out identical to the old values, which cross-checks the script.

**Major 5: the timestamp test that could not fail** is replaced by `test/.../IdDeterminismSpec.scala`. It scans `StableIds.scala` and `Runs.scala` for 16 clock, date, UUID and random APIs. A companion test plants each one in sample code to prove the scanner catches it.

**Minor 7: map key order**
- `SortedKeyCodecs` (`Validation.scala:219`) writes map keys in ascending order. `Graph.scala` and `Matching.scala` import it.
- The frozen MatchDecision example has 5 features. Tests at `WireContractSpec` 264 (a 40-key map) and 274 (unsorted input re-encodes sorted) pass on both builds.

**Minor 8: conflicting ORCIDs** (`Researchers.scala` ~98 and ~141)
- A record holding two different ORCID iDs is rejected. An ORCID `idBasis` must also appear in `externalIds`, and `externalIds` must be distinct.
- Tests: `ValidationSpec` 336 and 346.

**Minor 10: config groups**
- New `ConfigGroup` (`ScholarChainConfig.scala:74`). `ConfigKey` gains a `group` field. `ScholarChainConfig` sections other than core are now `Option`.
- New `ConfigLoader.load(env, groups)` (65), and `build` (147) only reads the groups a job asked for.
- Tests: `ConfigLoaderSpec` 206–280.

**Minor 11: uncertainty** — `AnswerClaim.statusesRequiringUncertainty` (`Query.scala:108`) is every status except VERIFIED, i.e. PARTIALLY_SUPPORTED, UNSUPPORTED and CONFLICTING. Test: `ValidationSpec` 456.

**Minor 12: COAUTHORED_WITH properties**
- `coauthoredWithProperties` (`Graph.scala:70`) now type-checks the four required properties:
  - `jointPublicationCount`: a positive integer with no leading zero.
  - `firstCollaborationYear` and `lastCollaborationYear`: non-negative integer years, first ≤ last.
  - `window`: required, written strictly as `YYYY-YYYY`, and it must contain both years.
- Test: `ValidationSpec` 422.

**Minor 13: the test that could not fail** is replaced by `RecordContractSpec` "the production provenance registry matches what each record encodes" (77). It checks each record's encoded JSON against `ProvenancePolicy`.

## Stable ID formulas (v1)

Hashed IDs are `&lt;ns&gt;:v1:` + lowercase hex SHA-256 of the UTF-8 bytes of `ns US v1 US part1 US … partN`, where US is U+001F.

| ID | Formula |
|---|---|
| work | `work:v1:&lt;doi\|dblp\|openalex\|arxiv&gt;:&lt;encode(normalized source ID)&gt;` |
| researcher | `researcher:v1:orcid:&lt;ORCID iD, hyphenated, uppercase X, check digit verified&gt;` |
| researcher-identity | hash(identity policy version, anchor key) |
| mention | hash(source type, work source record ID, position) |
| coauthor-edge | hash(A, B, window start, window end, policy version), with A &lt; B |
| graph-edge | hash(edge type, from, to, policy version, source evidence) |
| evidence | hash(type, target, run ID, content hash or "", metric or "", window start or "", window end or "", community ID or "", path length, path nodes…) |
| evidence-bundle | hash(query ID, distinct evidence IDs sorted) |
| chunk | hash(entity ID, source version, document type, ordinal, text hash) |
| run | hash(input fingerprint, attempt nonce) |
| venue, institution, topic | hash(source namespace token, trimmed source key) |
| dataset-snapshot | hash(source type, snapshot) |
| match-decision | hash(source ID, target ID, policy version, run ID) |

- **Input fingerprint:** `sha256:` + hex of `run-fingerprint US v1 US stage US code version US input manifest digest US config digest`.
- **Evidence rules:** METRIC needs a metric and a window. COMMUNITY needs a community ID and a window. GRAPH_PATH needs at least two nodes, and the last node must be the target. These fields are refused on any other evidence type.

**Pair rule:** A must sort strictly before B by plain `String.compareTo`, and equal IDs are rejected. `researcher-identity:…` always sorts before `researcher:v1:orcid:…`, because the first difference is at offset 10, where `-` (0x2D) &lt; `:` (0x3A). ORCID-based IDs sort by their iD. All IDs are ASCII and each researcher has only one spelling, so String order, UTF-8 byte order, Spark and Hadoop `Text` order all agree.

## Percent-encoding rule

- **Kept as is:** after converting the text to UTF-8, the bytes for ASCII letters, digits and `. _ ~ - / :` are written unchanged.
- **Escaped:** every other byte becomes `%` plus two **uppercase** hex digits. That includes `%` itself (`%25`), space (`%20`), and each byte of a non-ASCII character (`ü` becomes `%C3%BC`).
- **Rejected on encode:** text that is not well-formed UTF-16 (an unpaired surrogate).
- **Decoding:** only the canonical form is accepted. Lowercase hex, an escaped byte that did not need escaping (`%41`), a truncated escape, a raw space or non-ASCII character, and invalid UTF-8 are all rejected.
- **Reversible:** `decode(encode(s)) == s` is tested.

## Run ID random part and fingerprint

- **Attempt nonce:** 128 bits as exactly 32 lowercase hex characters (`[0-9a-f]{32}`). The caller supplies it; ID code never generates it.
- **Fingerprint:** stored in the separate `RunManifest.inputFingerprint` field, alongside `stage`, `codeVersion`, `inputManifestDigest` and `configDigest`. Both digests must be `sha256:&lt;64 hex&gt;`.

## Config groups

`core` is always loaded.

| Group | Keys |
|---|---|
| core | environment, aws.region |
| storage | raw-bucket, sample-bucket, curated-bucket, neptune-endpoint, dynamodb-table-prefix, vector-bucket, vector-index |
| graph | windows, coauthor-policy-version, bridge.measure, bridge.sample-size, bridge.seed |
| entity-resolution | policy-version, accept-threshold, reject-threshold |
| models | llm-model-id, embedding-model-id |
| bounds | max-path-depth, graph-result-limit, vector-result-limit, max-evidence-items, max-retries, token-budget |

Precedence is unchanged: environment over the versioned HOCON file over placeholder defaults. System properties are still not a layer, substitutions still do not read the process environment, and the config-version check still applies. Origins are recorded for all 25 keys on every load.

## Sample JSON (exact frozen text)

`P` stands for this provenance object:
`{"schemaVersion":"provenance-v1","sourceDataset":"DBLP","sourceRecordId":"synthetic/conf/Example1","snapshot":"2026-10-31","runId":"run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c","producer":"hadoop.parse-dblp","policyVersion":null,"derivedFrom":[]}`

`D(x)` is the same shape with `"sourceDataset":"SCHOLARCHAIN"`, `"sourceRecordId":"work:v1:doi:10.0000/synthetic.work.1"`, `"producer":"x"`, `"policyVersion":"coauthor-policy-1"` and `"derivedFrom":["work:v1:doi:10.0000/synthetic.work.1"]`.

WorkRecord (the second author has the same shape as the first):
```json
{"schemaVersion":"work-record-v1","workId":"work:v1:doi:10.0000/synthetic.work.1","workIdNamespace":"doi","workIdSource":"10.0000/synthetic.work.1","source":"DBLP","sourceRecordId":"synthetic/conf/Example1","title":"A Synthetic Study of Coauthorship","normalizedTitle":"a synthetic study of coauthorship","year":2020,"venueId":"venue:v1:9f2d7f76aeff876c9f20615f7a5df79b3bc73561fb14d9a95942b68185189dad","doi":"10.0000/synthetic.work.1","arxivId":null,"authors":[{"schemaVersion":"author-mention-v1","mentionId":"mention:v1:b13905a5eee298ecd519b1a69fd0d379f02c2ff160351f5e013b5183db383f40","workId":"work:v1:doi:10.0000/synthetic.work.1","source":"DBLP","sourceRecordId":"synthetic/conf/Example1","position":1,"rawName":"Ada Example","normalizedName":"ada example","orcid":"0000-0000-0000-001X","sourcePersonKey":null,"provenance":P}, {…position 2, "Bo Sample", "orcid":null, "sourcePersonKey":"synthetic/person2"…}],"abstractTextRef":null,"provenance":P}
```
CanonicalResearcher (`P` here has `"producer":"entity-resolution.resolve","policyVersion":"er-policy-1"`):
```json
{"schemaVersion":"canonical-researcher-v1","researcherId":"researcher:v1:orcid:0000-0000-0000-001X","idBasis":{"scheme":"orcid","value":"0000-0000-0000-001X"},"identityAnchor":null,"identityPolicyVersion":"er-policy-1","displayName":"Ada Example","externalIds":[{"scheme":"orcid","value":"0000-0000-0000-001X"}],"mentionIds":["mention:v1:b13905a5eee298ecd519b1a69fd0d379f02c2ff160351f5e013b5183db383f40"],"confidence":0.97,"provenance":P}
```
CoauthorEdge:
```json
{"schemaVersion":"coauthor-edge-v1","edgeId":"coauthor-edge:v1:e8f9caafeffa202ab45c4e46d71aefb7ca2f4c34b8c77bfdf585a0d846518ec4","researcherA":"researcher:v1:orcid:0000-0000-0000-001X","researcherB":"researcher:v1:orcid:0000-0000-0000-0028","window":{"startYear":2015,"endYear":2026},"policyVersion":"coauthor-policy-1","jointPublicationCount":1,"firstCollaborationYear":2020,"lastCollaborationYear":2020,"representativeWorkIds":["work:v1:doi:10.0000/synthetic.work.1"],"provenance":D("spark.coauthor-graph")}
```
EvidenceItem (METRIC):
```json
{"schemaVersion":"evidence-item-v1","evidenceId":"evidence:v1:55cc35346113b860398ab9f11be1065fc67c9c6cda36036113c6974cc0729e27","evidenceType":"METRIC","targetId":"researcher:v1:orcid:0000-0000-0000-001X","workId":null,"sourceUri":"urn:scholarchain:synthetic:metrics:1","chunkId":null,"graphPath":null,"metric":"DISTINCT_COAUTHOR_COUNT","window":{"startYear":2015,"endYear":2026},"communityId":null,"score":1,"text":null,"textHash":null,"provenance":D("rag.collaboration-metrics")}
```
RunManifest:
```json
{"schemaVersion":"run-manifest-v1","runId":"run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c","attemptNonce":"6f1c2a9e4b7d3c5a8e0f1b2d3c4a5e6f","inputFingerprint":"sha256:e9c64e461c5422d950fed0d627bc1ea7d175d384bcd3ffebfcc6a83f8d1f989c","stage":"hadoop.parse-dblp","codeVersion":"code-0.1.0","inputManifestDigest":"sha256:a40299a37ab73d8bcc5ef0a74cbc1543781934becf82f8498abe4fe8a10734cf","configDigest":"sha256:c4469f28d3595855356f45e46aafff83e9326e257c94d5aab758cf25d8c40469","startedAt":"2026-10-31T11:00:00Z","provenance":{"schemaVersion":"provenance-v1","sourceDataset":"SCHOLARCHAIN","sourceRecordId":"sha256:a40299a37ab73d8bcc5ef0a74cbc1543781934becf82f8498abe4fe8a10734cf","snapshot":"2026-10-31","runId":"run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c","producer":"hadoop.parse-dblp","policyVersion":null,"derivedFrom":[]}}
```

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 3 domain half, repair 01 (human decisions 1-4; reviewer findings Major 1, 4, 5 and Minor 7, 8, 10, 11, 12, 13)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\Runs.scala
  C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\IdDeterminismSpec.scala
FILES MODIFIED (all under C:\Users\majee\scholarchain-cloud\modules\core\src\; untracked since Phase 3 start):
  main/scala/scholarchain/core/{StableIds,Evidence,Graph,Matching,Researchers,Query,SchemaVersions,Validation,Vocabularies}.scala
  main/scala/scholarchain/core/config/{ConfigLoader,ScholarChainConfig}.scala
  main/resources/scholarchain-defaults.conf (comments only)
  test/scala/scholarchain/core/{Fixtures,StableIdSpec,WireContractSpec,RecordContractSpec,ValidationSpec}.scala
  test/scala/scholarchain/core/config/ConfigLoaderSpec.scala
COMMANDS RUN:
  sbt core3/compile core2_12/compile -&gt; success (both)
  sbt core3/Test/compile core2_12/Test/compile -&gt; success (both, no warnings)
  sbt core3/test core2_12/test -&gt; 368 passed, 368 passed
  sbt fmt -&gt; success
  sbt check -&gt; exit 0, "all check steps passed"
  bash scratchpad/oracles.sh (printf | sha256sum ID oracle) -&gt; values used in frozen tests
  printf | od -tx1 -&gt; confirmed UTF-8 bytes for the encoding test
  grep scan for Scala 3-only constructs -&gt; none (only "using" in comments)
TEST RESULTS: sbt check: core Scala 3 build 368/368 passed, core Scala 2.12 build 368/368 passed; tally "tests reported: 736 (succeeded 736, failed 0, errors 0, ...)". 8 suites per build.
VALIDATION RESULTS: buildPolicyCheck OK; scalafmtSbtCheck and scalafmtCheckAll passed; Test/compile passed; markTestRun updated .claude/.last-test-run.
ASSUMPTIONS:
  - No run manifest record existed, so I added RunManifest (run-manifest-v1) as the 21st record type. It carries Provenance with provenance.runId == runId, so it needs no new exception.
  - Both run digests must be sha256 content hashes (stricter than before).
  - COMMUNITY evidence targets the member researcher; the community itself is identified by the free-text communityId plus window, which are part of the evidence ID.
  - GRAPH_PATH evidence needs at least 2 nodes and the target must be the last node. Path direction is part of the ID, so reverse traversals get different IDs.
  - Config sections other than core are now Option; a group the job did not ask for is not read at all.
  - The COAUTHORED_WITH window property is the string "YYYY-YYYY".
RISKS:
  - '%' and ':' or '/' inside readable work IDs may need further escaping in S3 keys, Neptune IDs or URLs (storage-engineer, service-engineer).
  - API breaks for future consumers: RunId.of now takes a nonce; EvidenceId.of takes 8 inputs (simple, metric, community and graphPath helpers exist); config sections are Option.
  - .claude/hooks/guard-dangerous.sh blocked one perl edit command as SECRET-READ because the substitution text contained the Scala process-environment reference. No environment was read. I made the same edits with the Edit tool and did not retry the command. This is a likely false positive for factory-engineer to look at.
MANUAL ACTION REQUIRED: Human review of the RunManifest addition and the open questions: should an identity-anchored researcher be allowed to list an ORCID in externalIds (it is allowed now); is member-targeted COMMUNITY evidence acceptable; is path direction in evidence IDs intended. The Typesafe Config shading finding (build-engineer) is still open and was not in scope.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of modules/core (not requested by me), then the human gate.
```
