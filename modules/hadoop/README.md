# modules/hadoop

Owner: hadoop-engineer. This is the Hadoop MapReduce stage of ScholarChain (Scala 3.3.6, Hadoop
3.4.1 client API, `Provided`). It depends only on `core`.

## Job graph (Phase 4, chunk A)

```text
dblp.xml(.gz) + dblp.dtd
      |
      v
J01 DblpExtractJob  -- implemented --> works/, author-mentions/, venues/, rejects/, stats/, _reports/
      |
      v
J07 PublicationTeamJob        -- BLOCKED-ON domain-engineer (no mention-level team record in core)
      |
      v
J08 CoauthorPairExpansionJob  -- BLOCKED-ON domain-engineer (no mention-level pair record in core)
```

The jobs J02 to J06 and J09 are outside this chunk.

| Job | Contract | Status |
|---|---|---|
| J01 | [docs/J01-dblp-extract.md](docs/J01-dblp-extract.md) | implemented, tested |
| J07, J08 | [docs/J07-J08-team-and-pairs.md](docs/J07-J08-team-and-pairs.md) | pair-expansion algorithm and team-size policy tested; jobs blocked on core records |

## Packages

| Package | Contents | Needs the Hadoop runtime |
|---|---|---|
| `scholarchain.hadoop.normalize` | text normalization and key functions (`hadoop-normalization-v1`) | no |
| `scholarchain.hadoop.dblp` | record scanner (split synchronization), DTD entities, StAX record parser, normalizer onto core records, input format | scanner, parser, normalizer: no; input format: yes |
| `scholarchain.hadoop.teams` | pair expansion, team-size policy | no |
| `scholarchain.hadoop.common` | job configuration keys and validation, output layout, partitioner, counters report | layout and partitioner: no |
| `scholarchain.hadoop.jobs` | J01 driver, mapper, combiner, reducer, records | yes |

## Running J01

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

## Tests

- `sbt hadoop/test` runs everything.
- Tests that need the Hadoop runtime (LocalJobRunner on the local file system) cancel on Windows
  with a clear message. They run for real on Linux (WSL Ubuntu, JDK 17), per Phase 4 decision 5.
- No mini cluster is used (decision 10).
- No test-scope logging backend is used. Counters come from `Job.getCounters()` and the counters
  report file (decision 9).
