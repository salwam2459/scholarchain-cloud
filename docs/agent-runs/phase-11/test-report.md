# Phase 11: test report

Assembled by the orchestrator from command output that the owning agents reported observing. The orchestrator ran no tests itself. The step 1 test-engineer reports are verbatim in `agent-report.md`. The test-engineer reruns are verbatim in `repair-01.md`, `repair-03.md` and `repair-05.md`.

## Step 1: first run of the new adversarial suites

Every failure below was a test exposing a production defect. Each was left failing and routed to the owning agent, as the work order requires.

| Chunk | Categories | New tests | Passed / failed | Defects exposed |
|---|---|---|---|---|
| A | 1-6, 9 | 61 (7 suites) | 55 / 6 | D1, D2 (major), D3, D4, D5 |
| B | 7, 8 | 25 (7 suites) | 24 / 1 (WSL; full sparkFixtureTests 58 / 1 of 59) | D-B1 |
| C | 10-17 | 65 (7 suites) | 64 / 1 | D-C1 |
| D | 18-21 | 63 (6 suites) | 56 / 7 | D-D1 (major), D-D2, D-D3, D-D4 (major), D-D5 |

At the end of step 1: contractTests 506 run, 492 passed, 14 failed; WSL sparkFixtureTests 59 run, 58 passed, 1 failed; `sbt check` exit 1 on those 14.

Defects found later by the reruns: D-SURR-1 (major, service-engineer, `repair-02.md`) and D-R3-1 (minor, storage-engineer, `repair-04.md`). The repairs also showed that two of the flaky storage timing tests were production races (the timeout label, and a timed-out read holding the only queue slot); both were fixed in `repair-01.md`.

## Final results (after the last source change, repair round 6)

| Check | Where | Passed | Failed | Canceled |
|---|---|---|---|---|
| `sbt check` | Windows | exit 0, marker updated by markTestRun | 0 | see below |
| contractTests (49 suites) | Windows | 543 | 0 | 0 |
| Adversarial subset `scholarchain.tests.adversarial.*` (23 suites) | Windows | 226 | 0 | 0 |
| services | Windows | 165 | 0 | 0 |
| storage | Windows | 480 | 0 | 0 |
| entity-resolution | Windows | 189 | 0 | 0 |
| rag | Windows | 258 | 0 | 1 (opt-in real-run test) |
| core, Scala 3.3.6 and Scala 2.12.18 | Windows | 774 each | 0 | 0 |
| hadoop | Windows | 110 | 0 | 27 (runtime, Windows by design) |
| sparkAnalytics | Windows | 40 | 0 | 108 (runtime, Windows by design) |
| sparkFixtureTests | Windows | 0 | 0 | 63 (runtime, Windows by design) |
| sparkFixtureTests | WSL | 63 | 0 | 0 |
| sparkAnalytics | WSL | 148 | 0 | 0 |
| hadoop | WSL | 137 | 0 | 0 |

The WSL runs are from the repair round 3 rerun (`repair-03.md`). No Spark or Hadoop source and no spark-fixtures test changed after them.

Not run, recorded as a known limit by human decision and deferred to Phase 12 onward: the five RequiresAws suites (`TitanEmbeddingIntegrationSpec`, `DynamoDbItemStoreIntegrationSpec`, `NeptuneIntegrationSpec`, `S3ObjectStoreIntegrationSpec`, `S3VectorsIntegrationSpec`). No approved AWS profile was recorded for the phase. They are excluded by tag and not counted above.

Not testable by any agent: `scripts/cleanup.sh` has no harness, and hooks block agents from running it or `bash -n` on it. The Terraform under `infra/terraform/modules/serving-tables` was not formatted, validated, planned or scanned: terraform and the scanners are not installed and the terraform MCP server did not connect.

## Coverage by requirement (final)

| # | Category | Suites | Result |
|---|---|---|---|
| 1 | Malformed and truncated DBLP XML | TruncatedDblpXmlSpec, AdversarialXmlSpec | pass |
| 2 | Unicode normalization and confusable characters | ErUnicodeConfusableSpec, AdversarialUnicodeSpec | pass |
| 3 | Duplicate and conflicting DOI records | DuplicateConflictingDoiSpec, AdversarialDuplicateIdSpec | pass |
| 4 | Common author names and reordered author lists | CommonNameReorderedAuthorSpec, AdversarialCommonNameSpec | pass |
| 5 | Very large blocking groups | BoundedBlockingSpec | pass |
| 6 | Coauthor edges with unresolved or conflicting endpoints | UnresolvedConflictingEndpointSpec; ConflictEndpointGraphSpec and CollaborationFixtureSpec R1 (WSL) | pass |
| 7 | Empty and disconnected graphs | EmptyDisconnectedGraphSpec, EmptyPairInputPipelineSpec (WSL) | pass |
| 8 | Degree, component, shortest-path, bridge and k-core known graphs | BridgeMeasureKnownGraphSpec, DegreeHostilePairsSpec, KCoreKnownGraphSpec, PathTiesEvidenceSpec, plus the Components, Paths, Coreness and Communities fixture specs (WSL) | pass |
| 9 | Large-team pair expansion and common-name resolution | LargeTeamPairExpansionSpec, AdversarialGiantTeamSpec, CommonNameReorderedAuthorSpec | pass |
| 10 | Missing topic, institution, abstract or profile metadata | MissingMetadataSpec, AdversarialMissingFieldSpec | pass |
| 11 | Duplicate vector keys and stale model versions | VectorFailureSpec, DuplicateVectorKeySpec | pass |
| 12 | Prompt injection in title, abstract and chunks | ChunkInjectionSpec, HostileTextSpec | pass |
| 13 | LLM malformed JSON and fabricated identifiers | LlmMalformedOutputSpec | pass |
| 14 | Unsupported answer claims | UnsupportedClaimSpec | pass |
| 15 | Neptune timeout | NeptuneTimeoutSpec | pass |
| 16 | DynamoDB conditional-write conflict | ConditionalConflictSpec (12 tests), ConditionalWriteSpec | pass |
| 17 | S3 Vectors throttling or transient failure | VectorFailureSpec | pass |
| 18 | Replayed workflow and idempotency | IdempotencyReplaySpec, WorkflowReplaySpec, CrossTaskRegistrySpec | pass |
| 19 | API authentication, authorization, malformed bodies, timeouts | AuthAndMalformedSpec, DownstreamTimeoutSpec, CrossTaskRegistrySpec, RegistryExpirySpec | pass |
| 20 | Logging redaction | LogRedactionSpec | pass |
| 21 | Configuration omissions | ConfigOmissionSpec, RegistryModeSpec | pass |

Bounded AWS integration tests under an approved profile: not run (see above).

## Residual risks reported by the agents

- No real AWS behavior was tested. DynamoDB conditional semantics, S3 Vectors throttling classification and the live LLM client were exercised only against in-repository fakes.
- `scripts/cleanup.sh` and the serving-tables Terraform are not machine-checked. The S3 Vectors CLI response shapes, the IAM action names and the DynamoDB limits they rely on are UNVERIFIED; the script fails closed on unexpected shapes.
- er-v2 has no unbiased gold-set evaluation (human decision: recorded as a known limitation). Cluster-level ER precision is not measured.
- Hadoop runtime paths (J05 to J09 reducers, counters, oversize outputs) are covered only by the module's own WSL runtime tests, not by the cross-module contract suite, because the Hadoop runtime is Provided scope.
- Only community-relative bridge measures exist; there is no graph-theoretic bridge-edge or articulation-point output.
- Race and timeout tests depend on thread scheduling. They were stable in every observed run, which does not prove they cannot flake.
- No API main composition exists yet; a deployment must pass the durable registry and set `scholarchain.api.jobs.registry-mode = durable`.
