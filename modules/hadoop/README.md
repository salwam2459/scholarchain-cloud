# modules/hadoop

Owner: hadoop-engineer. This is the Hadoop MapReduce stage of ScholarChain (Scala 3.3.6, Hadoop
3.4.1 client API, `Provided`). It depends only on `core`.

## Job graph (Phase 4)

```text
dblp.xml slices + dblp.dtd             OpenAlex / Crossref / ORCID subsets, dois.tsv, status.tsv
      |                                       |
      v                                       v
J01 DblpExtractJob                      J02 SourceNormalizeJob
  works/ author-mentions/ venues/         works/ author-mentions/ source-extras/ abstracts/
  work-links/                             orcid-profiles/ doi-requests/ fetch-gaps/ venues/
      |                                   institutions/ topics/
      +----------------+----------------------+
      |                |
      v                v
J07 PublicationTeamJob J03 ExactIdentifierIndexJob (J01 + J02 works, profiles, requests)
  teams/ author-paper/   index/ conflicts/ oversize-identifiers/
      |                |
      v                v
J08 CoauthorPair-      J04 ExactIdentifierJoinJob (index + works)
    ExpansionJob         exact-matches/ exact-conflicts/ unmatched/{works,mentions}/
  pair-candidates/     |
  oversize-teams/      v
      |                J05 BlockingKeyJob (unmatched records)
      |                  blocks/ oversize-blocks/
      |                |
      |                v
      |                J06 CandidateJoinJob
      |                  candidates/ (MatchCandidate, features only)
      |                |
      +-------+--------+
              v
J09 GraphCandidateExportJob (every prepared record) -> export/<table>/<column>=<value>/,
    _reports/export-manifest.json
```

Every job also writes `rejects/schema=<version>/...`, `_SUCCESS`, and `_reports/counters.json`.
`HadoopPipeline` runs the chain in the order J01, J02, J07, J08, J03, J04, J05, J06, J09.

| Job | Contract | Status |
|---|---|---|
| J01 | [docs/J01-dblp-extract.md](docs/J01-dblp-extract.md) | implemented, tested |
| J02 | [docs/J02-source-normalize.md](docs/J02-source-normalize.md) | implemented, tested |
| J03, J04 | [docs/J03-J04-exact-identifiers.md](docs/J03-J04-exact-identifiers.md) | implemented, tested |
| J05, J06 | [docs/J05-J06-blocking-candidates.md](docs/J05-J06-blocking-candidates.md) | implemented, tested |
| J07, J08 | [docs/J07-J08-team-and-pairs.md](docs/J07-J08-team-and-pairs.md) | implemented, tested |
| J09 | [docs/J09-graph-candidate-export.md](docs/J09-graph-candidate-export.md) | implemented, tested |

## Packages

| Package | Contents | Needs the Hadoop runtime |
|---|---|---|
| `scholarchain.hadoop.normalize` | no code: two compatibility aliases of core's `scholarchain.core.normalization.TextNormalization` (`hadoop-normalization-v2`) and `Identifiers` (`hadoop-identifiers-v1`), kept only until the `tests/contracts` suites import core directly. Hadoop code uses core's objects. | no |
| `scholarchain.hadoop.dblp` | record scanner (split synchronization), DTD entities, StAX record parser, normalizer onto core records, input format | scanner, parser, normalizer: no; input format: yes |
| `scholarchain.hadoop.teams` | pair expansion, team-size policy | no |
| `scholarchain.hadoop.common` | job configuration keys and validation (`JobSettings`, `ChainSettings`), input routing, output layout, partitioner, counters report | layout and partitioner: no |
| `scholarchain.hadoop.sources` | one normalizer per enrichment dataset (OpenAlex, Crossref, ORCID), DOI-request and fetch-status parsers, hadoop-local side records (ORCID profiles are core's `scholarchain.core.resolution.OrcidProfile`) | no |
| `scholarchain.hadoop.matching` | blocking keys, candidate features, J03 to J05 records (J06 writes core's `scholarchain.core.resolution.MatchCandidate`) | no |
| `scholarchain.hadoop.jobs` | J01 to J09 drivers, mappers, reducers, records; `HadoopPipeline` (scope `teams`: J01 -> J07 -> J08; scope `full`: J01 to J09); `RunIdTool` | yes (record builders `PublicationTeamJob.build` and `CoauthorPairExpansionJob.expand`: no) |

## Running J01 alone

The assembly (`sbt hadoop/assembly`) excludes Hadoop, which the cluster supplies.

```text
hadoop jar scholarchain-hadoop-0.1.0.jar scholarchain.hadoop.jobs.DblpExtractJob \
  -conf modules/hadoop/conf/local-bounded.xml \
  -D scholarchain.run-id=run:v1:<hex> -D scholarchain.snapshot=<label> \
  -D scholarchain.hadoop.output-root=<dir or s3:// prefix> \
  -D scholarchain.hadoop.dblp.input=<xml files> -D scholarchain.hadoop.dblp.dtd=<dblp.dtd>
```

Every setting is required, and none has a default in code. A missing or invalid setting stops the
driver before submission, and the driver lists every problem. EMR submission and smoke-run scripts
belong to infra-engineer (`scripts/**`).

## Running the local bounded pipeline

`scholarchain.hadoop.jobs.HadoopPipeline` takes the same options plus
`-D scholarchain.hadoop.pipeline.scope=teams` (J01, J07, J08) or `full` (J01 to J09, which also
needs the J02 inputs and per-source snapshot labels listed in `conf/local-bounded.xml`). It runs
every job under one run ID and wires each downstream input from the upstream job roots. Locally (WSL), the classpath comes from `sbt "export hadoop/Compile/fullClasspath"`
(Hadoop is Provided, so it is on the compile classpath) with `-D mapreduce.framework.name=local`
and `-D fs.defaultFS=file:///`. Write outputs outside the repository.

## Tests

- `sbt hadoop/test` runs everything.
- Tests that need the Hadoop runtime (LocalJobRunner on the local file system) cancel on Windows
  with a clear message. They run for real on Linux (WSL Ubuntu, JDK 17), per Phase 4 decision 5.
- No mini cluster is used (decision 10).
- No test-scope logging backend is used. Counters come from `Job.getCounters()` and the counters
  report file (decision 9).
