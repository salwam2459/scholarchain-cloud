# Phase 4 agent report index

Summaries of the final agent reports. Full reports are in the session transcript.

## hadoop-engineer (STATUS: COMPLETE)

- Built Hadoop MapReduce jobs J01 to J09 in `modules/hadoop`, with counters, versioned reject outputs, an explicit partitioner, compressed intermediate outputs and run-ID and snapshot output paths.
- Wrote the job contract docs in `modules/hadoop/docs/` (J01, J02, J03-J04, J05-J06, J07-J08, J09) and the job graph in `modules/hadoop/README.md`.
- Added module feature tests, including the J04 conflict test.
- Fixed defects D1 and D2 (see `test-report.md`) and the review finding (see `repair-01.md`).
- Ran the local bounded pipeline in WSL: two runs were equivalent before the fixes, and one rerun after the repair (see `pipeline/run.md`).

## infra-engineer (STATUS: BLOCKED-ON, resolved by human decision)

- `scripts/run-bounded-pipeline.sh`: EMR smoke-run script. Dry-run is the default, and it never creates or terminates resources.
- `scripts/run-local-pipeline.sh` and `scripts/lib/pipeline-common.sh`: tracked local WSL runner.
- `infra/runs/hadoop-smoke.example.conf`: example run config.
- The human ran `bash -n` and the dry run of `run-bounded-pipeline.sh` (aws_calls=0). The Terraform draft is set aside for Phase 12.

## test-engineer (STATUS: COMPLETE after D3 decision)

- Six adversarial suites (87 tests) in `tests/contracts/src/test/scala/scholarchain/tests/hadoop/`. See `test-report.md`.

## Jobs (run order J01, J02, J07, J08, J03, J04, J05, J06, J09)

| Job | Purpose |
|---|---|
| J01 | DBLP XML record extraction: works, author mentions, venues, work links |
| J02 | Source normalization: OpenAlex, Crossref, ORCID |
| J07 | Publication teams and author-paper records |
| J08 | Coauthor pair expansion, n(n-1)/2 |
| J03 | Exact identifier index |
| J04 | Exact identifier join, with conflicts and duplicates |
| J05 | Researcher and work blocking |
| J06 | Match candidate features |
| J09 | Partitioned graph candidate export for Spark |

## Final test results (`sbt -batch check`, after the repair)

| Environment | Reported | Passed | Failed | Canceled |
|---|---|---|---|---|
| Windows | 1115 | 1090 | 0 | 25 (Hadoop runtime tests, by design) |
| WSL Ubuntu, JDK 17 | 1115 | 1115 | 0 | 0 |

## Known limits

1. D3: distinct Devanagari names merge, because vowel signs are stripped as combining marks.
2. Job-level adversarial coverage comes only from hadoop-engineer's fixture tests.
3. Guard false positives: rsync `.env` excludes, `bash -n` on `run-bounded-pipeline.sh`, and AWS budget wording.
4. The real data has no rejects or oversize groups. They occur only in fixtures.
5. The data slices come from a few venues.
6. MatchCandidate and OrcidProfile are Hadoop-local stand-ins until Phase 5.
7. The DBLP snapshot label comes from an unverified manifest date.
8. `scripts/run-local-pipeline.sh` needed three workarounds to run.
9. The `make-samples.sh` bug fix changed a Phase 3 file.
10. The Terraform draft is set aside for Phase 12.
11. Manifest fields marked unverified are deferred.
12. The EMR release in the example config is an example only.
13. The JAR rebuild, security scan and plan approval are Phase 12 to 15 work.
