# modules/hadoop

Owner: hadoop-engineer. This is the Hadoop MapReduce stage of ScholarChain (Scala 3.3.6, Hadoop
3.4.1 client API, `Provided`). It depends only on `core`.

## Job graph (Phase 4, chunk A)

```text
dblp.xml(.gz) + dblp.dtd
      |
      v
J01 DblpExtractJob  -- implemented --> works/, author-mentions/, venues/, work-links/, rejects/, stats/, _reports/
      |
      v
J07 PublicationTeamJob        -- implemented --> teams/, author-paper/, rejects/, stats/, _reports/
      |
      v
J08 CoauthorPairExpansionJob  -- implemented --> pair-candidates/, oversize-teams/, rejects/, stats/, _reports/
```

The jobs J02 to J06 and J09 are outside this chunk.

| Job | Contract | Status |
|---|---|---|
| J01 | [docs/J01-dblp-extract.md](docs/J01-dblp-extract.md) | implemented, tested |
| J07, J08 | [docs/J07-J08-team-and-pairs.md](docs/J07-J08-team-and-pairs.md) | implemented, tested |

## Packages

| Package | Contents | Needs the Hadoop runtime |
|---|---|---|
| `scholarchain.hadoop.normalize` | text normalization and key functions (`hadoop-normalization-v1`) | no |
| `scholarchain.hadoop.dblp` | record scanner (split synchronization), DTD entities, StAX record parser, normalizer onto core records, input format | scanner, parser, normalizer: no; input format: yes |
| `scholarchain.hadoop.teams` | pair expansion, team-size policy | no |
| `scholarchain.hadoop.common` | job configuration keys and validation, output layout, partitioner, counters report | layout and partitioner: no |
| `scholarchain.hadoop.jobs` | J01, J07, J08 drivers, mappers, reducers, records; `HadoopPipeline` (J01 -> J07 -> J08); `RunIdTool` | yes (record builders `PublicationTeamJob.build` and `CoauthorPairExpansionJob.expand`: no) |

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

`scholarchain.hadoop.jobs.HadoopPipeline` takes the same options and runs J01, J07, and J08 under
one run ID. Locally (WSL), the classpath comes from `sbt "export hadoop/Compile/fullClasspath"`
(Hadoop is Provided, so it is on the compile classpath) with `-D mapreduce.framework.name=local`
and `-D fs.defaultFS=file:///`. Write outputs outside the repository.

## Tests

- `sbt hadoop/test` runs everything.
- Tests that need the Hadoop runtime (LocalJobRunner on the local file system) cancel on Windows
  with a clear message. They run for real on Linux (WSL Ubuntu, JDK 17), per Phase 4 decision 5.
- No mini cluster is used (decision 10).
- No test-scope logging backend is used. Counters come from `Job.getCounters()` and the counters
  report file (decision 9).
