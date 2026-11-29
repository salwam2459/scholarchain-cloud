# ScholarChain data lineage

Owner: `documentation-engineer` (work order WO-17-DOC-B, phase 17). Written on 2026-11-28. This
document traces one record from a dataset snapshot to an answer claim, names the provenance field
at every hop, and uses the real Experiment A runs as the worked example.

Related: [architecture](architecture.md), [threat model](threat-model.md),
[evaluation](evaluation.md), and `experiments/phase-15-results.md`.

Labels used below:

- **Observed** means the value was read from a committed file, cited next to it.
- **By construction** means the value is what the code writes, cited by source file. No committed
  file holds that row for the worked example (the experiment raw directories keep job reports, not
  data rows).

## 1. The provenance record

Every data record carries `Provenance` (`modules/core/src/main/scala/scholarchain/core/Provenance.scala`):

| Field | Meaning | Required provenance item |
|---|---|---|
| `schemaVersion` | `provenance-v1` (`SchemaVersions.Provenance`) | schema version |
| `sourceDataset` | `DBLP`, `OPENALEX`, `CROSSREF`, `ORCID`, or `SCHOLARCHAIN` for records derived only from other ScholarChain records | source dataset |
| `sourceRecordId` | the input record's ID in that dataset (a dblp key, a DOI, an ORCID iD) or, for derived records, the upstream ScholarChain ID | source record ID |
| `snapshot` | the dataset snapshot label, for example `dblp-2026-11-05` | snapshot |
| `runId` | the `run:v1:` ID of the run that produced the record | run ID |
| `producer` | the stage, for example `hadoop.j01-dblp-extract` | (stage) |
| `policyVersion` | the policy or rule version the producer applied | policy version |
| `derivedFrom` | further upstream record IDs | (lineage edges) |

The record also has its own wire schema version (`SchemaVersions`, for example `work-record-v1`,
`mention-pair-candidate-v1`, `coauthor-edge-v1`, `evidence-item-v2`). Only six record types are
exempt from carrying `Provenance`, each with a recorded reason (`ProvenancePolicy.exemptions` in
`modules/core/src/main/scala/scholarchain/core/SchemaVersions.scala`): `Provenance` itself,
`QueryPlan`, `AnswerClaim`, `AnswerResponse`, `LoadManifest`, and `ReproductionManifest`.

**Run IDs.** A run ID is `run:v1:` plus a hash of the run fingerprint (stage, code version, input
manifest digest, config digest) and a 32-hex attempt nonce (`modules/core/src/main/scala/scholarchain/core/Runs.scala`
lines 8-11; `RunIdTool` in `modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/HadoopPipeline.scala`
lines 224-229). Every attempt therefore has its own run ID. Experiment run IDs such as
`exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4` are a different thing: they name an
imported evidence directory under `experiments/`, not a pipeline run.

## 2. The worked example: runs and IDs

| Hop | ID | Source |
|---|---|---|
| Dataset snapshot | `dblp-2026-11-05` (DBLP `snapshot_date: "2026-11-05"`) | `datasets/dataset-manifest.yaml` line 90 |
| Experiment A Hadoop arm (A1) | experiment run `exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4`, cluster `j-0691913U7LESAC3WADU`, 2026-11-21 | `experiments/phase-15-results.md` section 1 |
| Hadoop pipeline run | `run:v1:e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9` | A1 `raw/hadoop/reports/j01-dblp-extract/snapshot=dblp-2026-11-05/run_id=run-v1-e7ca4a95…/_reports/counters.json`, field `runId` |
| Entity-resolution run | `run:v1:c777d56ab2b83bfb0c6b6ab1e884fd749ade4ffdeac5f73c112aa003a928370f`, policy `er-v2`, code `667a074` | `docs/agent-runs/phase-15/agent-report.md` lines 2901, 2968 |
| Experiment A Spark attempt four (A4) | experiment run `exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee`, cluster `j-06793071YRG91EJ0CVGA`, 2026-11-28 | `experiments/phase-15-results.md` section 2.1 |
| Spark pipeline run | `run:v1:feb722e715385cbb4f0b1902e42e56f2aae89a991a71171a734c344b64880aba` | A4 `raw/spark/reports/run-manifest.json`, field `runId` |

All paths in this section are under `experiments/exp-a-pipeline-baseline/runs/<experiment run>/`.
Bucket names are redacted in the committed copies as `<redacted:bucket-N>`
(`raw/redaction-record.json`).

## 3. Source datasets to S3 raw

`datasets/dataset-manifest.yaml` defines four datasets:

| Dataset | Snapshot | Subset used | Raw prefix (manifest) |
|---|---|---|---|
| DBLP XML dump | `snapshot_date: "2026-11-05"` (line 90) | two record slices | `s3://${SCHOLARCHAIN_RAW_BUCKET}/dblp/snapshot_date=<YYYY-MM-DD>/` (line 127) |
| OpenAlex | `snapshot_date: null` (line 347) | one API request per DOI of a DBLP slice (line 392) | `.../openalex/snapshot_date=<YYYY-MM-DD>/<entity>/` |
| ORCID Public Data File 2025 | `snapshot_date: null` (line 535) | iDs from the slices and fetched works | `.../orcid/snapshot_date=<YYYY-MM-DD>/` |
| Crossref Public Data File 2025 | `snapshot_date: null` (line 715) | one request per DOI | `.../crossref/snapshot_date=<YYYY-MM-DD>/` |

The DOI subset rule is a fixed 100/100 split per source (manifest line 221).

The ORCID row names the dataset the manifest pins. The ORCID records actually used came from the
ORCID public API, not from that Public Data File, and the Crossref records include abstracts that
stay under copyright. Both are known limitations recorded by human decision (section 3.1).

### 3.1 Dataset licenses (verified 2026-11-28, phase 17 stage 3)

By the human's stage 2 decision, documentation-engineer read the OpenAlex, ORCID and Crossref
licenses from the providers' own pages on 2026-11-28. The findings below were **confirmed by the
human on 2026-11-28** ("License findings confirmed by salwa on 2026-11-28"), and the per-dataset
`license` blocks of `datasets/dataset-manifest.yaml` were **updated to VERIFIED by
`dataset-engineer`** in stage 3. Before that update the manifest recorded the three licenses as
UNVERIFIED, under its own rule that agent observations stay UNVERIFIED until the human confirms
them.

The pages were fetched with `curl -sS -L` on 2026-11-28 (local time, UTC-6; 2026-11-29T03:2xZ to
03:36Z). The quotes are copied exactly from the fetched text, with HTML tags removed.

| Dataset | Page fetched (HTTP 200 unless noted) | Exact statement quoted | Finding |
|---|---|---|---|
| OpenAlex | `https://openalex.s3.amazonaws.com/LICENSE.txt` (sha256 `6d489af6292662d9e36d34ce49423784984a5f6e41d7b58f49b01264df59fa03`, 7047 bytes) | The file opens "Creative Commons Legal Code" / "CC0 1.0 Universal" and is the full CC0 1.0 legal code | CC0-1.0 for the snapshot bucket |
| OpenAlex | `https://openalex.org/about` | "Our data is CC0, our code is open source, and our governance is transparent." (page description) | CC0 for OpenAlex data in general, which covers the REST API records the subset used (manifest line 392) |
| ORCID | `https://info.orcid.org/public-data-file-use-policy/` | "The Public Data File is available under a Creative Commons CC0 1.0 Universal public domain dedication." and "(ii) the underlying data elements remain subject to any rights of the individuals featured, including rights of privacy and publicity." | CC0-1.0 for the Public Data File, with the privacy caveat |
| ORCID | `https://api.figshare.com/v2/articles/30375589` (figshare record behind DOI `10.23640/07243.30375589`) | `"license": {"value": 2, "name": "CC0", "url": "https://creativecommons.org/publicdomain/zero/1.0/"}` and "ORCID publishes this file once per year under a Creative Commons CC0 1.0 Universal public domain dedication." | Same license. **Ambiguity:** the record now lists only version 2 (DOI `10.23640/07243.30375589.v2`). The manifest pins `.v1`, and `https://doi.org/10.23640/07243.30375589.v1` redirected to the figshare page, which returned HTTP 202 with an empty body, so the v1 landing page itself was not read |
| ORCID | `https://info.orcid.org/public-client-terms-of-service/` ("Last updated 23 October 2024") | "We grant you a limited royalty-free license to make non-commercial use of the Public APIs ..." and "In addition, we grant you a limited license to use any Registry data marked “public” subject to these Terms of Service." | The project did **not** use the Public Data File. Its ORCID records came from the public API `https://pub.orcid.org/v3.0/{orcid}/record` (manifest line 585). Those records fall under these Public APIs Terms of Service (a limited, non-commercial license), not under CC0 |
| Crossref | `https://doi.org/10.13003/87bfgcee6g` (redirects to `https://academictorrents.com/details/e0eda0104902d61c025e27e4846b66491d4c9f98`) | The page's license field: "No license specified, the work may be protected by copyright." | The distribution page states no license |
| Crossref | `https://www.crossref.org/documentation/retrieve-metadata/`, section "Licensing" | "Almost all of the metadata we hold is reusable without restriction, with the exception of abstracts which are subject to publisher or author copyright. The majority of metadata is considered to be ‘facts’ which are not copyrightable and are thus in the public domain (CC0)." and "We release any Crossref-generated data, including aggregations, as public domain material." | No single license and no SPDX id. The terms are: bibliographic metadata, including references, are facts not subject to copyright; Crossref-generated data is CC0; abstracts stay under publisher or author copyright. This covers both the public data file and the REST API `/works/{doi}` records the subset used (manifest line 772) |

Consequences that the documents keep:

- **Crossref abstracts stay under copyright (known limitation).** The Hadoop normalizer keeps the
  Crossref `abstract` field
  (`modules/hadoop/src/main/scala/scholarchain/hadoop/sources/SourceNormalizers.scala` line 603),
  and J02 writes them to the `abstracts` output (194 records in the A1 J09 export, section 4). Per
  Crossref's own statement, those abstracts remain under the publisher's or author's copyright. By
  the human's decision of 2026-11-28, they are **retained only for research and course evaluation,
  and are not redistributed**. This is a known limitation and a threat-model item
  ([threat model](threat-model.md) T8). No code change and no rerun were made for it.
- **ORCID records came from the public API, not the pinned Public Data File.** The manifest pins
  the ORCID Public Data File 2025 (DOI `10.23640/07243.30375589.v1`), which is CC0-1.0. That pin
  was **not the source actually used**: the pipeline fetched its ORCID records from the public API
  `https://pub.orcid.org/v3.0/{orcid}/record` (the ORCID `endpoint` field of the manifest), under the ORCID Public APIs
  Terms of Service, a limited license for non-commercial use. By the human's decision of
  2026-11-28, the records were used under those non-commercial terms for a non-commercial course
  project. No rerun was made. The committed ORCID sample is synthetic
  ([`datasets/samples/README.md`](../datasets/samples/README.md)).
- **Who changed what.** documentation-engineer did not edit `datasets/**`. The manifest's license
  fields, and its statement of the ORCID source, are written by `dataset-engineer`.

Observed in A1: J01 read two content-addressed DBLP slices,
`scholarchain/dev/raw/dblp-xml/sha256=196a0b13…f3c4/dblp.xml` (10,000 input records, 9,934
accepted) and `…/sha256=ba0b1d79…4d4744/dblp.xml` (5,000 records, 5,000 accepted) (J01
`counters.json`, `inputs`). The A1 input manifest `raw/hadoop/input-manifest.txt` pins every input
file by sha256; its digest `ca8a34e8…12be` is quoted in the phase 15 gate, line 131.

## 4. Hadoop J01 to J09

Job roots are `s3://<curated>/scholarchain/dev/curated/<job>/snapshot=<snapshot>/run_id=<run id with ':' as '-'>/`
(observed in J01 `counters.json`, field `jobRoot`). Each job writes `_reports/counters.json`
(schema `hadoop-counters-report-v1`) with its `runId` and `snapshot`; the pipeline summary is at
`pipeline/snapshot=…/run_id=…/_reports/pipeline.json`. All nine reports for A1 are under
`raw/hadoop/reports/`.

| Job | Class (`modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/`) | Reads | Writes | `producer` | `policyVersion` |
|---|---|---|---|---|---|
| J01 dblp-extract | `DblpExtractJob` | DBLP XML | `works`, `author-mentions`, `venues`, `work-links`, `rejects/`, `stats` | `hadoop.j01-dblp-extract` | `hadoop-normalization-v2` (`TextNormalization.Version`) |
| J02 source-normalize | `SourceNormalizeJob` | OpenAlex, Crossref, ORCID JSON | `works`, `author-mentions`, `source-extras`, `abstracts`, `orcid-profiles`, `doi-requests`, `fetch-gaps`, `venues`, `institutions`, `topics` | `hadoop.j02-source-normalize` | `hadoop-source-normalization-v2` (`SourceNormalizers.scala` line 122) |
| J03 exact-identifier-index | `ExactIdentifierIndexJob` | J01 and J02 works, J02 profiles and requests | `index`, `conflicts`, `oversize-identifiers` | `hadoop.j03-exact-identifier-index` | identifier policy (`Identifiers.Version` = `hadoop-identifiers-v1`) |
| J04 exact-identifier-join | `ExactIdentifierJoinJob` | J03 index, works | `exact-matches`, `exact-conflicts`, `unmatched/works`, `unmatched/mentions` | `hadoop.j04-exact-identifier-join` | as J03 |
| J05 blocking-key | `BlockingKeyJob` | J04 unmatched | `blocks`, `oversize-blocks` | `hadoop.j05-blocking-key` | `hadoop-blocking-v1` (`Blocking.scala` line 24) |
| J06 candidate-join | `CandidateJoinJob` | J05 blocks | `candidates` | `hadoop.j06-candidate-join` | `hadoop-candidate-features-v1` (`Blocking.scala` line 83) |
| J07 publication-team | `PublicationTeamJob` | J01 works | `teams`, `author-paper` | `hadoop.j07-publication-team` | `hadoop-team-v1` (`TeamPolicy`, `teams/PairExpansion.scala` line 84) |
| J08 coauthor-pair-expansion | `CoauthorPairExpansionJob` | J07 teams | `pair-candidates`, `oversize-teams` | `hadoop.j08-coauthor-pair-expansion` | `hadoop-team-v1` |
| J09 graph-candidate-export | `GraphCandidateExportJob` | the outputs above | `export/<table>/` (15 tables) | `hadoop.j09-graph-candidate-export` | (export only) |

Records of J01, J02, J07 and J08 keep the source dataset (`DBLP`, `OPENALEX`, `CROSSREF`, `ORCID`)
and source record ID of their input (`DblpNormalizer.scala` lines 129-136;
`CoauthorPairExpansionJob.scala` lines 97-106, which sets `derivedFrom = Vector(team.workId)`).
J03 to J06 write `sourceDataset = SCHOLARCHAIN` with the upstream record in `sourceRecordId` and
`derivedFrom` (`IdentifierJobs.scala` lines 20-30).

Observed A1 J09 export (`derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/hadoop-outputs.tsv`),
every table equal to its exported counter:

| Table | Records | Schema | Table | Records | Schema |
|---|---|---|---|---|---|
| works | 15,328 | `work-record-v1` | match-candidates | 384,514 | `hadoop-match-candidate-v1` |
| author-mentions | 54,787 | `author-mention-v1` | exact-matches | 23,230 | `exact-match-v1` |
| teams | 14,923 | `mention-publication-team-v1` | orcid-profiles | 199 | `orcid-profile-v1` |
| author-paper | 53,391 | `author-paper-v1` | author-affiliations | 892 | `author-affiliation-v1` |
| pair-candidates | 109,129 | `mention-pair-candidate-v1` | institutions | 405 | `institution-v1` |
| work-links | 14,934 | `dblp-work-links-v1` | source-extras | 394 | `source-work-extras-v1` |
| abstracts | 194 | `source-abstract-v1` | topics | 160 | `topic-v1` |
| venues | 49 | `venue-v1` | **total** | **672,529** | |

### One record through J01, J07 and J08

Observed (J01 `counters.json`, `teamStats`): the largest team in this run is DBLP record
`journals/te/AsfawBBCCCCDDEE22`, work ID `work:v1:dblp:journals/te/AsfawBBCCCCDDEE22`, with 37
authors and the run's largest pair expansion, 666 pairs (37 × 36 / 2), below the oversize threshold
of 100 authors.

By construction, its records carry:

| Hop | Record | `sourceDataset` | `sourceRecordId` | `snapshot` | `runId` | `producer` | `policyVersion` | `derivedFrom` |
|---|---|---|---|---|---|---|---|---|
| J01 | `WorkRecord` and 37 `AuthorMention`s | `DBLP` | `journals/te/AsfawBBCCCCDDEE22` | `dblp-2026-11-05` | `run:v1:e7ca4a95…` | `hadoop.j01-dblp-extract` | `hadoop-normalization-v2` | empty |
| J07 | one `MentionPublicationTeam` | `DBLP` | same | same | same | `hadoop.j07-publication-team` | `hadoop-team-v1` | the work ID |
| J08 | 666 `MentionPairCandidate`s | `DBLP` | same | same | same | `hadoop.j08-coauthor-pair-expansion` | `hadoop-team-v1` | `work:v1:dblp:journals/te/AsfawBBCCCCDDEE22` |
| J09 | copied into `export/works`, `export/teams`, `export/pair-candidates` | unchanged | | | | | | |

## 5. Entity resolution

`scholarchain.er.run.ResolveCandidates` (`modules/entity-resolution/src/main/scala/scholarchain/er/run/ResolveCandidates.scala`)
reads J06 `candidates`, J01 and J02 `works`, and J02 `orcid-profiles`. It applies policy `er-v2`
(`modules/entity-resolution/src/main/resources/scholarchain/er/er-policy-v1.conf` line 24): accept
at score ≥ 0.93, reject at ≤ 0.35, LLM band 0.65 to 0.93. Decisions are `MatchDecision` records
(`match-decision-v2`) that bind the decision stage into the decision ID
(`SchemaVersions.MatchDecision`).

Observed for Experiment A (`docs/agent-runs/phase-15/agent-report.md` lines 2896-2912): run
`run:v1:c777d56a…370f`, 88 s, rc=0; inputs 384,514 candidates, 15,328 works, 54,787 mentions, 199
ORCID profiles; mention outcomes 44,509 ACCEPTED, 142,832 REJECTED, 176,716 UNRESOLVED. The LLM
client was `fake-abstain-all` (same report, line 3111), so no real model adjudicated any pair. The
decisions were staged to S3 under `raw/spark/er-decisions/tree-sha256=31f0e6a1…3aac` (A4
`raw/spark/reports/reproduction-manifest.json`, `arguments.er-decisions`).

## 6. Spark collaboration pipeline

Inputs (observed, A4 `raw/spark/input-manifest.txt`, 568 pinned files): 561 files tagged
`hadoop-export` (the J09 export of `run:v1:e7ca4a95…`), 6 tagged `er-decisions`, and 1 tagged
`path-benchmarks`. The three input trees are pinned by digest in the phase 15 gate (lines
103-105): hadoop-export `23647dde…667f`, er-decisions `31f0e6a1…3aac`, path-benchmarks
`50c1703e…6f97`. A4's checks `spark.input-pairing` and `spark.input-trees` passed
(`derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/checks.tsv`).

Run identity (observed, A4 `raw/spark/reports/run-manifest.json` and `reproduction-manifest.json`):

| Field | Value |
|---|---|
| `runId` | `run:v1:feb722e715385cbb4f0b1902e42e56f2aae89a991a71171a734c344b64880aba` |
| `stage` | `spark.collaboration-pipeline` |
| `codeVersion` | `git-7ea517a52215` |
| `inputManifestDigest` | `sha256:8eff5bab…dafe6` |
| `configDigest` | `sha256:4a226b64…9f40f` |
| `attemptNonce` | `0b8969ca6ccc9fc4533bbb901b8c79e1` |
| `sparkVersion` | `3.5.0-amzn-0` |
| `provenance.sourceDataset` | `SCHOLARCHAIN` |
| `provenance.sourceRecordId` | `run:v1:e7ca4a95…` (the Hadoop run) |
| `provenance.snapshot` | `dblp-2026-11-05` |
| `provenance.policyVersion` | `er-v2+spark-identity-cluster-v2` |
| `provenance.derivedFrom` | `run:v1:e7ca4a95…` (Hadoop) and `run:v1:c777d56a…` (entity resolution) |

The run's windows are `1964-1999`, `2000-2009`, `2010-2019`, `2020-2026`, and the spanning window
`1964-2026` (A4 `raw/spark/reports/summary.json`). Each Spark job tags its rows with a producer
`spark.j1-canonical-authorship` to `spark.j11-export` (`modules/spark/src/main/scala/scholarchain/spark/jobs/`).
Researcher identities follow rule `spark-identity-cluster-v2`
(`modules/spark/src/main/scala/scholarchain/spark/identity/IdentityResolution.scala` line 15).
Coauthor edge IDs are `coauthor-edge:v1:` plus a hash of both researcher IDs in canonical order, the
window years and the coauthor policy version
(`modules/core/src/main/scala/scholarchain/core/StableIds.scala` lines 636-637), so an edge is
bound to its window and policy.

By construction, the 666 J08 pair candidates of `journals/te/AsfawBBCCCCDDEE22` become, after the
mention-to-researcher mapping from the ER decisions, `coauthor-edge-support` rows (edge ID, work ID)
for each window that contains the work's year, and the coauthor edges they support.

Output root (observed, A4 `raw/spark/serving-load.input.json`):
`s3://<curated>/scholarchain/dev/graph/spark-collaboration/snapshot=dblp-2026-11-05/run_id=run-v1-feb722e7…0aba/`.

## 7. Load manifests

j11 writes four load manifests, schema `spark-load-manifest-v2`, each naming the run by `runId`,
`snapshot`, `stage` and `codeVersion` and pointing at `_reports/run-manifest.json` (which carries the
Provenance) and `_reports/reproduction-manifest.json`. Observed row counts for A4
(`raw/spark/reports/load-manifests/`):

| Manifest | Contents (rows) |
|---|---|
| `dynamodb.json` | five `-flat` researcher metric tables (93,467 each), components 21,196, communities 25,172, cross-community-edges 20,743, coauthor-edge-support 218,258, researcher-metric-rankings 450, path-queries 40, path-evidence 35, path-length-estimates 17,315, researcher-temporal-changes 68,325 |
| `neptune.json` | nodes: researchers 93,467, works 30,656, venues 120, topics 800, institutions 2,025; edges: `AUTHORED` (authored) 106,782, `COAUTHORED_WITH` (coauthor-edges) 211,227, `PUBLISHED_IN` (works) 30,656 |
| `s3-vectors.json` | semantic-summaries 141,208 (one vector per summary row, key `summaryId`; 0 duplicate keys) |
| `s3.json` | every table of the run as Parquet plus a JSON Lines copy (31 tables) |

The `dynamodb.json` note states that item keys are unique over the whole table
(`duplicateItemKeys = 0`). Semantic summaries carry `facts`, each with `untrustedText` and an
`evidence` list of `{table, window, key, column, value}` pointers, plus a full `provenance` struct
(`s3-vectors.json`, `vectors[0].columns`). Facts flagged `untrustedText = true` are source text and
are treated as data.

## 8. Stores

| Store | Loader | What is stored | State for the A4 run |
|---|---|---|---|
| DynamoDB serving tables | `DynamoDbManifestLoader` (targets `dynamodb` and `serving-rows`) | metric, community, ranking, edge-support and catalog items keyed by run and window | not loaded |
| Neptune | `NeptuneManifestLoader` (bulk load) | researcher, work, venue, topic and institution vertices; `AUTHORED`, `COAUTHORED_WITH` and `PUBLISHED_IN` edges (per window) | not loaded; Neptune is off in course |
| S3 objects | already in the graph zone | Parquet and JSON Lines tables | written by the Spark run |
| S3 Vectors | `S3VectorsManifestLoader` and the ingestion task | rendered summaries embedded with `amazon.titan-embed-text-v2:0` | not ingested for A4 |
| DynamoDB RunLedger | storage loaders and ingestion | one ledger record per load or ingestion event | n/a |

The A4 run wrote the loader input (`raw/spark/serving-load.input.json`: targets `dynamodb`,
`serving-rows`, `neptune` for `run:v1:feb722e7…`), but no `--pipeline load` execution is recorded
in `docs/agent-runs/` or the evidence root. The serving path was never live (see
[architecture](architecture.md) section 1).

## 9. Evidence IDs and the answer claim

By construction (no runtime query was executed against a loaded run):

1. The planner turns the question into a `QueryPlan` (`query-plan-v2`) of allowlisted steps only
   (`modules/rag/src/main/scala/scholarchain/rag/planner/PlanAllowlist.scala`).
2. Graph, metric and semantic agents read the stores. The `EvidenceBuilderAgent` turns each result
   into an `EvidenceItem` (`evidence-item-v2`, `modules/core/src/main/scala/scholarchain/core/Evidence.scala`
   lines 74-121). A METRIC item carries the exact stored `value` in canonical form; GRAPH_PATH
   carries the ordered path; TEXT_CHUNK carries a `chunk:v1:` ID and `textHash`.
3. The evidence ID is `evidence:v1:` plus a hash of every distinguishing field, including the
   item's provenance source dataset, source record ID, snapshot, run ID, producer, policy version
   and `derivedFrom` (`StableIds.scala` lines 722-745). Changing any provenance field changes the
   ID.
4. An `AnswerClaim` (`answer-claim-v1`) holds `text`, `evidenceIds`, a `verificationStatus`, and an
   `uncertainty` that is required for every status except VERIFIED
   (`modules/core/src/main/scala/scholarchain/core/Query.scala` lines 135-149).
   `ClaimVerificationAgent` checks numbers in the claim against METRIC `value`s and reports cited
   IDs that are not in the bundle and numbers that no evidence covers
   (`modules/rag/src/main/scala/scholarchain/rag/answer/ClaimVerificationAgent.scala`).
5. The `QueryAudit` record (`query-audit-v1`) carries Provenance and lists the evidence IDs,
   metric versions, `graphRunIds` and `semanticRunIds` used
   (`modules/core/src/main/scala/scholarchain/core/QueryAudit.scala` lines 154-191).

So a claim about a researcher's collaboration breadth in `2010-2019` would cite a METRIC evidence
ID whose provenance names `run:v1:feb722e7…` and snapshot `dblp-2026-11-05`. That run's
`run-manifest.json` names `run:v1:e7ca4a95…` (Hadoop) and `run:v1:c777d56a…` (ER). Their counters
and input manifests pin the DBLP slices by sha256. This chain is complete in the committed files up
to the load manifests. The store and runtime hops are complete in code and tests only.
