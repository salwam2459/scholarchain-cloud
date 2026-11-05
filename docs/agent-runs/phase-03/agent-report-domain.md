# Phase 3 (domain half): domain-engineer final report

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_01NZGKmubkjpMBMcXUnBTqfw`, 2026-11-03.

I've finished the domain half of Phase 3. `sbt check` passed after my last change, with 586 tests passing: 293 on the Scala 3 build of `core` and 293 on the Scala 2.12 build. No code review was started, and nothing is committed.

**Where the work order came from.** `docs/agent-runs/README.md` has no Phase 3 work order; it only describes the evidence folder format. I used the Phase 3 work order in `docs/course/spec.md` (lines 1051–1105) together with your decisions. Conflicts I found:
- The spec says "define enums". CLAUDE.md (and your decision 1) win, so they are sealed classes with case objects.
- The spec's gate says "every record has provenance". Your decision 2 allows exceptions for request and response types, listed below.
- The spec's examples use readable IDs like `doi:10.1234/example` and `openalex:A123`. Your decision 3 (SHA-256) wins. The readable source IDs are kept as record fields (`workIdNamespace`, `workIdSource`, `idBasis`) so every ID can be recomputed and audited.

**Defect found and fixed.** A config test caught a crash: a config file containing an optional substitution like `${?X}` made the loader throw instead of returning errors. It is fixed. Substitutions still resolve against the merged layers, so a file reference sees an environment override; a second test covers that case.

### Stable ID formulas
Every ID has the form `&lt;namespace&gt;:v1:&lt;hex&gt;`. The hex is the SHA-256 of `namespace␟v1␟part1␟…␟partN`, where ␟ is the character U+001F. A part that contains U+001F is rejected. You can check any ID by hand, for example `printf 'work\x1fv1\x1fdoi\x1f10.0000/synthetic.work.1' | sha256sum`.

| ID | Inputs, in order |
|---|---|
| `work` | id source (`doi`, `dblp`, `openalex`, `arxiv`), normalized source ID. A DOI loses its resolver or `doi:` prefix, is lowercased, and must start with `10.` and contain `/`. |
| `researcher` (validated external ID) | scheme (`orcid`, `openalex-author`, `dblp-person`), normalized value. ORCID iDs must pass the MOD 11-2 check digit. |
| `researcher-identity` (ScholarChain identity) | identity policy version, anchor key |
| `mention` | source type, the work's source record ID, 1-based author position |
| `coauthor-edge` | researcher A, researcher B (A before B), window start year, window end year, policy version |
| `graph-edge` | edge type, endpoint 1, endpoint 2 (canonical order if undirected), policy version, source evidence |
| `evidence` | evidence type, target ID, run ID, content hash (or empty) |
| `evidence-bundle` | query ID, then the distinct evidence IDs sorted |
| `chunk` | entity ID, source version, document type, ordinal, text hash |
| `run` | stage, code version, input manifest digest, config digest. No timestamp, so the same inputs give the same run ID. |
| `venue`, `institution`, `topic` | source namespace token, source key |
| `dataset-snapshot` | source type, snapshot |
| `match-decision` | source ID, target ID, policy version, run ID |

Text hashes have the form `sha256:&lt;hex&gt;` of the UTF-8 text. All IDs are pure ASCII, so plain string order, Spark's byte order and Hadoop's order agree.

### Pair rule
Researcher A must sort strictly before researcher B (`a.compareTo(b) &lt; 0`). Equal IDs are rejected. Validation rejects a stored pair in the wrong order rather than reordering it; `CoauthorPair.canonical` and `CoauthorPairCandidate.canonical` order a pair and keep each author's position with its researcher. Note that `researcher-identity:…` sorts before `researcher:…`, because `-` comes before `:`.

### Configuration precedence
Environment variables override the HOCON file named by `SCHOLARCHAIN_CONFIG_FILE`, which overrides `scholarchain-defaults.conf`.
- **Placeholders only:** every default is `__UNSET__`, and loading fails until all 25 keys get real values. There is one `SCHOLARCHAIN_*` variable per key.
- **No other sources:** JVM system properties are not a layer, and HOCON substitutions never read the process environment.
- **Versioned file:** the file must declare `scholarchain.config-version = 1`.
- **Audit:** the loader reports which layer supplied each key.

### Schema versions
Each record has its own version, all at v1: `provenance-v1`, `work-record-v1`, `author-mention-v1`, `canonical-researcher-v1`, `authorship-v1`, `publication-team-v1`, `coauthor-pair-candidate-v1`, `coauthor-edge-v1`, `researcher-metrics-v1`, `venue-v1`, `institution-v1`, `topic-v1`, `match-decision-v1`, `graph-node-v1`, `graph-edge-v1`, `evidence-item-v1`, `evidence-bundle-v1`, `query-plan-v1`, `answer-claim-v1`, `answer-response-v1`. Any other version is rejected.

### Sample JSON (frozen in `WireContractSpec`; all data is synthetic)
```json
{"schemaVersion":"provenance-v1","sourceDataset":"DBLP","sourceRecordId":"synthetic/conf/Example1","snapshot":"2026-10-31","runId":"run:v1:2bf78c2f8c9063c21fd8f49fc6507d9950b3eaaba42d48936210988d399c64ef","producer":"hadoop.parse-dblp","policyVersion":null,"derivedFrom":[]}
```
```json
{"schemaVersion":"coauthor-edge-v1","edgeId":"coauthor-edge:v1:087a3f05d0ec26c603bc61f32f97cb3f48e8f4c8843349ba039f2986e60711dd","researcherA":"researcher:v1:7a93639c7acfa3e5cadcfdb069f9d29bd7d40ffd35b2f0b80f3572fb668ad698","researcherB":"researcher:v1:971204ab21553d969a6569a3720233e74a62137f1c78cea119e177091f5ba2b7","window":{"startYear":2015,"endYear":2026},"policyVersion":"coauthor-policy-1","jointPublicationCount":1,"firstCollaborationYear":2020,"lastCollaborationYear":2020,"representativeWorkIds":["work:v1:69dd382f731a21a664c62cf16f3b6cb319fc8b193c00fae0d77c38eae2b7be58"],"provenance":{"schemaVersion":"provenance-v1","sourceDataset":"SCHOLARCHAIN","sourceRecordId":"work:v1:69dd…be58","snapshot":"2026-10-31","runId":"run:v1:2bf7…64ef","producer":"spark.coauthor-graph","policyVersion":"coauthor-policy-1","derivedFrom":["work:v1:69dd…be58"]}}
```
```json
{"schemaVersion":"answer-claim-v1","claimId":"claim-1","text":"The researcher has 3 distinct coauthors in the 2015 to 2026 window.","evidenceIds":["evidence:v1:b74318a1029e2f316780c9397cd9acc4b2ed4fcbdc1c60930bb9f84724fe2e41"],"verificationStatus":"VERIFIED","uncertainty":"Depends on the identity-resolution policy and dataset snapshots."}
```
In the edge example I shortened the hashes inside `provenance` with `…`; the frozen test has them in full. Seven more records are frozen the same way: WorkRecord (with its author mentions), CoauthorPairCandidate, ResearcherMetrics, MatchDecision, GraphEdge, EvidenceItem and QueryPlan.

### Provenance exceptions
- **Provenance:** it is the provenance record itself.
- **QueryPlan:** a request type built from untrusted user input; it carries `plannerVersion` instead.
- **AnswerClaim:** a response type; it is grounded through `evidenceIds`, which point at evidence items that carry provenance.
- **AnswerResponse:** a response type; it points at its evidence bundle and records prompt and model versions.
- **Components:** `TimeWindow`, `ExternalId` and `QueryLimits` are parts of other records, not records, and are covered by the enclosing record's provenance.

### Open dataset questions (all UNVERIFIED in the manifest, so treated as unknown)
- **DBLP keys:** the record-key and `homepages/` person-key formats are unknown, so dblp keys are only trimmed.
- **OpenAlex IDs:** the `W…`/`A…` formats are unknown, so only the `https://openalex.org/` prefix is removed.
- **Snapshot label:** its format depends on the open DBLP server time zone and release-folder questions.
- **Other open items:** the ORCID XML schema version; the OpenAlex, Crossref and ORCID licenses; DOI coverage through dblp `ee` links; JSONL vs Parquet for OpenAlex.
- **Questions for other owners:**
  - Hadoop and entity resolution: which ID is authoritative for a work, and the name-normalization rule.
  - Entity resolution: how the identity anchor key is chosen, which external schemes count as validated, and what the accept/reject threshold slots mean.
  - Spark: the bound on representative works per edge.

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 3, domain half (docs/course/spec.md Phase 3; human decisions 1-8)
FILES CREATED: under C:\Users\majee\scholarchain-cloud\modules\core\
  src/main/scala/scholarchain/core/{WireEnum,Vocabularies,StableIds,SchemaVersions,Validation,Provenance,Works,Researchers,Collaboration,Matching,Graph,Evidence,Query}.scala
  src/main/scala/scholarchain/core/config/{ScholarChainConfig,ConfigLoader}.scala
  src/main/resources/scholarchain-defaults.conf
  src/test/scala/scholarchain/core/{Fixtures,StableIdSpec,WireContractSpec,RecordContractSpec,ValidationSpec,VocabularySpec,NoHardcodedValuesSpec}.scala
  src/test/scala/scholarchain/core/config/ConfigLoaderSpec.scala
  src/test/resources/config/scholarchain-test-v1.conf
FILES MODIFIED: none (build.sbt and project/Versions.scala untouched; their diff is unchanged)
COMMANDS RUN: sbt core3/testOnly + core2_12/testOnly (throwaway uPickle probe, since deleted); sbt core3/compile core2_12/compile; printf|sha256sum and awk MOD 11-2 to compute the test oracles; sbt core3/scalafmtAll core3/test core2_12/test (twice: 1 failure, then fixed); sbt core3/testOnly ConfigLoaderSpec; sbt check; git status
TEST RESULTS: core3 (Scala 3.3.6): 293 run, 293 succeeded. core2_12 (Scala 2.12.18): 293 run, 293 succeeded. sbt check: "tests reported: 586 (succeeded 586, failed 0, errors 0, skipped 0, ignored 0, canceled 0, pending 0)"; "all check steps passed". No compiler warnings on either build.
VALIDATION RESULTS: rejects missing or null provenance, confidence outside [0,1] or NaN, unknown, missing or null schema versions, malformed IDs and IDs that do not match their inputs, non-canonical or self pairs, start year after end year (records, collaboration years, query plans, config windows), JSON nulls, non-finite numbers. Each rule has feature tests, several on the wire. buildPolicyCheck OK; scalafmt checks OK; scan for Scala 3-only syntax in shared sources found nothing.
ASSUMPTIONS: package scholarchain.core. Vocabulary codecs use explicit string tokens (readwriter bimap) instead of macroRW, so JSON never depends on class names; all case classes use macroRW. Writers always emit every key (None is written as null); readers ignore unknown keys. Pair candidates require a year. Run IDs are content-addressed, so a re-run with identical inputs reuses its ID. Test data is synthetic (DOI prefix 10.0000, ORCID iDs in the 0000-0000-0000 block).
RISKS: key order inside JSON maps is not guaranteed between the Scala 2.12 and Scala 3 builds (frozen examples use at most 4 entries; no ID hashes a map), so consumers must parse JSON rather than compare bytes. Reading records with upickle directly instead of Wire.decode skips the null and validation checks. Whole-valued doubles are written as integers (6.0 becomes 6). Longs above 2^53 are written as JSON strings. One test briefly sets a JVM system property inside sbt and restores it. NoHardcodedValuesSpec expects to run from the repository root.
MANUAL ACTION REQUIRED: review and commit when accepted. Decide whether each run attempt should get its own run ID; that would add an input to the run ID formula and bump run:v1.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review (routed by the orchestrator), then the human gate for Phase 3
```
