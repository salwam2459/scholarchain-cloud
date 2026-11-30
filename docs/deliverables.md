# ScholarChain deliverable index (D01 to D20)

Owner: `documentation-engineer` (work order WO-17-DOC-A, phase 17 stage 2). Written on 2026-11-29
at commit `063eb5b`. The deliverable list and minimum contents come from `docs/course/spec.md`
lines 2759-2784. Updated in phase 17 stage 3 (2026-11-28, from HEAD `e6f66a1`) with the human's
stage 2 decisions: D01 access, D02 version record, D05 licenses, D14 smoke-test coverage, and D19.
Updated again in stage 3 (2026-11-28) with the human's follow-up decisions (D05 licenses confirmed,
ORCID and Crossref limitations, evaluation replays at the pinned commit) and the orchestrator's
stage 3 replays (D02, D04, D14, D16).

Status values:

- **complete**: every minimum content item exists in the repository or in the named archive.
- **partial**: some items exist and the missing ones are named.
- **not done**: the deliverable does not exist yet.

Evidence outside Git lives under the WSL evidence root `$SCHOLARCHAIN_EVIDENCE_ROOT` (on the
author's machine `$HOME/scholarchain-evidence/`). It holds `plan/`, `package/`, `deploy/`, `smoke/`,
`cleanup/`, `archive/`, and the pipeline run directories. That root is not in the repository, so
those paths are given as text, not links. Phase records are in
[`docs/agent-runs/`](agent-runs/) (human-owned).

Documents marked "(parallel)" are being written in this same stage by other documentation-engineer
runs: `docs/architecture.md`, `docs/data-lineage.md`, `docs/threat-model.md`,
`docs/service-limits.md`, `docs/runbook.md`, `docs/evaluation.md`, `docs/demo-script.md`, and
`reports/final-report.md`. All eight files existed (uncommitted) when the link check ran on
2026-11-29. This run did not review their content.

## Summary

| ID | Deliverable | Status |
|---|---|---|
| D01 | Private Git repository | partial |
| D02 | Agentic constitution | complete |
| D03 | Agent run evidence | partial |
| D04 | Deterministic build | complete (`sbt -batch clean check` passed in stage 3) |
| D05 | Dataset package | complete, with two known limitations (see D05) |
| D06 | Hadoop package | complete |
| D07 | Entity-resolution package | complete |
| D08 | Spark package | complete |
| D09 | Storage package | partial |
| D10 | Runtime collaboration-analysis package | complete |
| D11 | Microservices package | complete (not deployed) |
| D12 | Terraform package | complete |
| D13 | Reproducibility automation package | partial |
| D14 | Deployment package | partial |
| D15 | Experiment package | partial |
| D16 | Evaluation package | partial |
| D17 | Documentation package | partial (in progress) |
| D18 | Final report | partial (draft, parallel, uncommitted) |
| D19 | Demonstration video | not done (video only, recorded after stage 4) |
| D20 | Cleanup evidence | partial |

## D01 Private Git repository: partial

- Repository: the remote `origin` is a GitHub repository. The history starts at `74a795f`
  (2026-10-18, "Phase 0: seed factory engineer agent"), and HEAD was `063eb5b` when this file was
  written.
- Missing: no Git tag exists (`git tag -l` printed nothing on 2026-11-29). The submitted commit has
  not been tagged yet.
- Access: instructor and TA repository access is granted (human statement in the phase 17 stage 2
  decisions, 2026-11-28). It is a GitHub setting and cannot be checked from the repository.
- Phase commit hashes: `docs/agent-runs/phase-NN/commit.txt` for phases 00 to 16.

## D02 Agentic constitution: complete

- [`CLAUDE.md`](../CLAUDE.md), [`docs/agents.md`](agents.md) (owned by `factory-engineer`,
  referenced and not edited), 18 role files in [`.claude/agents/`](../.claude/agents/),
  [`.claude/settings.json`](../.claude/settings.json), 6 hooks in [`.claude/hooks/`](../.claude/hooks/),
  5 commands in [`.claude/commands/`](../.claude/commands/), and [`.mcp.json`](../.mcp.json), which
  holds environment-variable names only.
- Validation: `bash .claude/hooks/validate-agent-files.sh` printed
  `RESULT: PASS - 267 passed, 0 failed, 0 warnings` (replayed on 2026-11-29, README replay record).
- Invocation instructions: the README agent catalog and "Reproducing the agentic workflow".
- Tool-version record: [`docs/agent-runs/version-record.txt`](agent-runs/version-record.txt). The
  2026-11-02 record said the Terraform, AWS CLI, Docker and uv versions were not recorded yet. Its
  2026-11-28 addendum, written by the orchestrator on the human's instruction, adds Terraform
  v1.17.2, AWS CLI 2.40.1 (WSL) and 2.39.6 (Windows), Docker 29.10.0, and the reinstalled WSL
  Corretto 17.0.21.1, and records uv and uvx as not installed. So the two awslabs MCP servers
  cannot start until uv is installed (README "Reproducing the agentic workflow", step 5). In stage 3
  (2026-11-28) uv was still not installed, and the `terraform` MCP server also failed to connect in
  that session.

## D03 Agent run evidence: partial

- Phases 00 to 16: every phase folder has `prompt.md`, `agent-report.md`, `human-gate.md`, and
  `commit.txt`. Phases 02 to 15 also have `review-report.md` and `test-report.md`. Phase 16 has
  `review-report.md` and no `test-report.md`. Repair records: 0 to 7 per phase (phase 16 has 7).
- Some records were reconstructed after the fact and say so. For example,
  `docs/agent-runs/phase-16/commit.txt` is "RECONSTRUCTED in Phase 17 (2026-11-29) by the
  orchestrator on the human's explicit instruction, from git log only", and commit `063eb5b` filled
  evidence gaps from transcripts and git log.
- Phase 17 is in progress: `docs/agent-runs/phase-17/human-gate.md` exists and records the stage 2
  and stage 3 decisions and the final gate CI result. The other phase 17 records (`prompt.md`,
  `agent-report.md`, `commit.txt`) are not present yet.

## D04 Deterministic build: complete

- [`build.sbt`](../build.sbt) (aliases `fmt`, `check`, `packageJobs`, `dockerLocal`),
  [`project/Versions.scala`](../project/Versions.scala) (single version ledger),
  [`project/build.properties`](../project/build.properties) (sbt 1.11.7),
  [`.scalafmt.conf`](../.scalafmt.conf), and [`.gitignore`](../.gitignore).
- Last recorded passing `sbt check` after the last source change: "RC=0, tests reported: 3663
  (succeeded 3458, failed 0, errors 0, skipped 0, ignored 0, canceled 205, pending 0)"
  ([`docs/agent-runs/phase-16/repair-07.md:81`](agent-runs/phase-16/repair-07.md)). The 205
  cancellations are Hadoop and Spark runtime tests that cancel on Windows by design
  ([`docs/agent-runs/phase-16/repair-05.md:360`](agent-runs/phase-16/repair-05.md)).
- Earlier local replay in this phase: **failed for environment reasons, not repository reasons.** The Windows
  sbt failed while loading the project with
  `java.lang.NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$`, both in a
  fresh clone and in the main checkout. Inside `scripts/check.sh` in WSL, sbt failed because the
  WSL JDK's `jvm.cfg` is corrupt
  (`Error: missing 'y2..' JVM at /usr/lib/jvm/java-17-amazon-corretto/lib/...`). These toolchain
  failures no longer block the final gate: the human reinstalled the WSL JDK (stage 2 checks in
  `docs/agent-runs/phase-17/human-gate.md`), the stage 3 WSL `sbt -batch clean check` passed (next
  item), and the independent CI final gate passed `sbt clean check` and
  `scripts/check.sh --require-all-tools` at `5f29c6d` ("Final gate CI result" in the same file).
  The Windows sbt cache error is a local limitation only (README "Known limitations").
- Stage 3 replay (orchestrator, 2026-11-28, WSL clean clone `~/scholarchain-final` at `e6f66a1`,
  on the reinstalled WSL JDK): `sbt -batch clean check` rc=0, 10 test blocks, 3662 succeeded,
  0 failed, 1 canceled, no `[error]` lines, total time 1164 s (README "Stage 3 replays"). Compared
  with the Windows run of `repair-07.md:81` (3663 reported, 3458 succeeded, 205 canceled), the
  total is the same 3663 (3662 + 1), and the cancellations fell from 205 to 1. That is consistent
  with the Hadoop and Spark runtime tests, which cancel on Windows by design, running in WSL. The
  Windows sbt toolchain was not retested.
- CI final gate (human-reported, 2026-11-29): the `sbt clean check` step of
  `.github/workflows/final-gate.yml` passed in 22m55s at commit
  `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run
  <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410> (D13 below). Test
  counts from that run are not recorded, because the job log is not archived in the repository.

## D05 Dataset package: complete, with two known limitations

- Manifest [`datasets/dataset-manifest.yaml`](../datasets/dataset-manifest.yaml) with DBLP,
  OpenAlex, ORCID, and Crossref. Schemas are in [`datasets/schemas/`](../datasets/schemas/),
  samples in [`datasets/samples/`](../datasets/samples/), and bounded retrieval scripts in
  [`datasets/scripts/`](../datasets/scripts/).
- Validation: `bash datasets/scripts/validate-manifest.sh` printed "246 checks, 0 failed" (replayed
  on 2026-11-29 in a WSL clone).
- Licenses: DBLP is recorded as `CC0-1.0`, VERIFIED by the human on 2026-10-31, and its
  evidence-page step is still open (manifest DBLP `license` block). By the human's stage 2
  decision, documentation-engineer read the OpenAlex, ORCID, and Crossref licenses from the
  providers' pages on 2026-11-28 (URLs and quotes in [`docs/data-lineage.md`](data-lineage.md)
  section 3.1). Those findings were **confirmed by the human on 2026-11-28, and the manifest was
  updated by dataset-engineer** (license fields set to VERIFIED in stage 3; before that they were
  `UNVERIFIED`). In short: OpenAlex is CC0-1.0 (`https://openalex.s3.amazonaws.com/LICENSE.txt`).
  The ORCID Public Data File is CC0-1.0 (`https://info.orcid.org/public-data-file-use-policy/`).
  Crossref has no single license: metadata facts are not subject to copyright, Crossref-generated
  data is CC0, and abstracts stay under publisher or author copyright
  (`https://www.crossref.org/documentation/retrieve-metadata/`).
- Known limitations (human decisions of 2026-11-28; no code change, no rerun):
  - ORCID: the records came from the public API under its non-commercial terms
    (`https://info.orcid.org/public-client-terms-of-service/`), used for a non-commercial course
    project. The manifest's Public Data File pin was not the source actually used.
  - Crossref abstracts: kept by the Hadoop normalizer; they remain under publisher or author
    copyright, are retained only for research and course evaluation, and are not redistributed
    ([`docs/threat-model.md`](threat-model.md) T8).
- The ORCID sample is synthetic
  ([`datasets/samples/orcid/synthetic-summaries/`](../datasets/samples/orcid/synthetic-summaries/)).
  Full downloads are kept out of Git under `datasets/downloads/`.

## D06 Hadoop package: complete

- Jobs J01 to J09 in [`modules/hadoop/src/main/scala/scholarchain/hadoop/`](../modules/hadoop/src/main/scala/scholarchain/hadoop/),
  tests in [`modules/hadoop/src/test/`](../modules/hadoop/src/test/), job notes in
  [`modules/hadoop/docs/`](../modules/hadoop/docs/), and local configuration in
  [`modules/hadoop/conf/`](../modules/hadoop/conf/).
- Counters and rejects: phase 4 local run
  [`docs/agent-runs/phase-04/pipeline/counters/`](agent-runs/phase-04/pipeline/counters/), and the
  EMR run of Experiment A attempt one
  [`experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/`](../experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/)
  with derived tables in
  [`experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/).
- Run scripts: `scripts/run-local-pipeline.sh` (local) and `scripts/run-bounded-pipeline.sh`
  (EMR).

## D07 Entity-resolution package: complete

- Features, policy, thresholds, and the LLM adjudication schema are in
  [`modules/entity-resolution/`](../modules/entity-resolution/), with policy resources in
  `modules/entity-resolution/src/main/resources/scholarchain/er/` and notes in
  [`modules/entity-resolution/docs/`](../modules/entity-resolution/docs/).
- Gold set: [`docs/agent-runs/phase-05/gold/gold-review-labels.csv`](agent-runs/phase-05/gold/gold-review-labels.csv)
  (human-labeled, phase 5).
- Evaluation: G1 run `eval-er-gold.20261124T151054Z.491b3ec2584a` (PASSED)
  [`experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/`](../experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/raw/),
  reported in [`reports/phase-16-results.md`](../reports/phase-16-results.md) section 2.

## D08 Spark package: complete

- Graph builder and analytics: [`modules/spark/`](../modules/spark/), with known-graph fixture tests
  in [`tests/spark-fixtures/`](../tests/spark-fixtures/).
- Bounded run results: Experiment A attempt four, the Spark arm, completed on EMR
  (`exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee`, 19 of 19 checks passed according to
  `docs/agent-runs/phase-16/human-gate.md`):
  [`experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/).
  Attempts one to three failed and are kept as negative results (see
  [`experiments/phase-15-results.md`](../experiments/phase-15-results.md) section 2).
- Graph correctness: G2 run `eval-graph-correctness.20261124T183734Z.497fefdafd2d` (PASSED) after
  the failed `eval-graph-correctness.20261124T165139Z.b33b85284b5a`
  ([`reports/phase-16-results.md`](../reports/phase-16-results.md) section 3).

## D09 Storage package: partial

- Ports, adapters, and loaders for S3, Neptune, DynamoDB, S3 Vectors, and Bedrock embeddings:
  [`modules/storage/`](../modules/storage/) (notes in [`modules/storage/docs/`](../modules/storage/docs/)).
- Real S3 Vectors use: phase 8 embedded 25,091 vectors across the five indexes with a 9 of 9
  retrieval smoke ([`docs/agent-runs/phase-08/human-gate.md:25`](agent-runs/phase-08/human-gate.md)).
  Those phase 8 resources were deleted on 2026-11-17 by `scripts/cleanup.sh` (11 actions, 25,597
  objects) because their names collided with the Terraform course environment
  ([`docs/agent-runs/phase-14/human-gate.md`](agent-runs/phase-14/human-gate.md), "Problem three").
- Missing: the optional OpenSearch tier is **not implemented**
  (`experiments/phase-15-results.md` section 5, citing `infra/terraform/README.md:202-207`). No cloud
  Neptune load is recorded: the course environment keeps `neptune.enabled = false`
  (`infra/terraform/environments/course/course.tfvars:92`), and the smoke tests logged "Neptune is
  disabled in course (neptune.enabled = false); check skipped". Neptune loading is tested only
  against fakes ([`docs/agent-runs/phase-07/human-gate.md:93`](agent-runs/phase-07/human-gate.md)).

## D10 Runtime collaboration-analysis package: complete

- Query planning, graph and vector retrieval, fusion, synthesis, claim verification, and audit:
  [`modules/rag/`](../modules/rag/). Prompts and schemas: [`prompts/`](../prompts/). Golden and
  benchmark test resources: `modules/rag/src/test/resources/scholarchain/rag/`.
- The retrieval and answer-quality evaluations are D16 items and were not run (see D16).

## D11 Microservices package: complete (not deployed)

- REST services: [`modules/services/`](../modules/services/), with route reference
  [`docs/api-reference.md`](api-reference.md), health checks (`/healthz`, `/readyz`), API-key
  authentication, and tests in `modules/services/src/test/` and
  [`tests/contracts/src/test/scala/scholarchain/tests/runtime/`](../tests/contracts/src/test/scala/scholarchain/tests/runtime/).
- Three independently deployable task families are defined: `api`, `ingestion`, and `loader`
  (smoke `ECS` step, README "Deployment and smoke test").
- Not deployed: `api_service_enabled = false`
  (`infra/terraform/environments/course/course.tfvars:59`). No HTTP request has reached a deployed
  API.

## D12 Terraform package: complete

- IaC: [`infra/terraform/`](../infra/terraform/) (13 modules under `modules/`, environments
  `course` and `prod`, the `bootstrap/state-backend` root, and [`infra/terraform/README.md`](../infra/terraform/README.md)).
- Validation (replayed on 2026-11-29 in a native WSL clone): `terraform fmt -check -recursive
  infra/terraform` rc=0, and `terraform validate` printed "Success! The configuration is valid." for
  `course`, `prod`, and `bootstrap/state-backend`.
- Plans: plan evidence is under `$SCHOLARCHAIN_EVIDENCE_ROOT/plan/course/` (22 plan directories,
  2026-11-15 to 2026-11-28). The approvals are the `PLAN-APPROVED` lines in
  [`docs/agent-runs/phase-14/human-gate.md`](agent-runs/phase-14/human-gate.md) and
  [`docs/agent-runs/phase-15/human-gate.md`](agent-runs/phase-15/human-gate.md).
- Security scan: `tfsec` runs inside `scripts/check.sh`. On 2026-11-29 it printed WARN with
  "549 passed, 118 potential problem(s)", "309 passed, 74 potential problem(s)", and "10 passed,
  1 potential problem(s)" for the three scans. Those findings are not fatal without `--strict`, and
  the accepted classes are justified in `infra/terraform/README.md`.

## D13 Reproducibility automation package: partial

- Scripts: [`scripts/`](../scripts/) (`check`, `package`, `plan`, `deploy`, `smoke-test`,
  `rollback`, `run-bounded-pipeline`, `run-local-pipeline`, `run-experiment`, `archive-evidence`,
  `cleanup`, `run-embedding-ingestion`, `wsl-sync`), shared libraries in `scripts/lib/`, regression
  tests in `scripts/tests/`, and [`scripts/README.md`](../scripts/README.md).
- Regression tests: `bash scripts/tests/run-tests.sh` printed `DONE status=PASSED passed=636
  failed=0` (replayed on 2026-11-29).
- CI: **passed** (human-reported, 2026-11-29). One final-gate workflow,
  `.github/workflows/final-gate.yml` (authored by `infra-engineer`), runs `sbt clean check`,
  `scripts/check.sh --require-all-tools`, and the Terraform fmt, init and validate checks with no
  secrets and no AWS calls. Run
  <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410> passed on the first
  attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, every step green (`sbt clean check`
  22m55s, `scripts/check.sh --require-all-tools` 16m52s, Terraform checks passed for course, prod
  and state-backend). The source is the human's report, recorded in
  `docs/agent-runs/phase-17/human-gate.md` ("Final gate CI result"); the repository is private, the
  run was not read independently, and the job log is not archived in the repository. This is the
  clean-checkout result; the full local `check.sh` result was not obtained because of on-disk
  corruption (README "Build, format, test, and package").
- Missing: `scripts/rollback.sh` has never been executed: no rollback evidence directory exists under the
  evidence root, and the failed deploys printed only a pointer to it.

## D14 Deployment package: partial

- Deployed revisions and image digests: `$SCHOLARCHAIN_EVIDENCE_ROOT/deploy/course/` (25 attempts
  between 2026-11-17 and 2026-11-28). The latest is `20261128T214530Z-872dcecdb9fe`:
  `DONE status=DEPLOYED ... git_sha=661cccc9b342e799eee067b9374d6624077fd973
  plan_sha256=4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1
  digest=sha256:536095e5eda1db3a12d04ffd33d0849ef1932113eaf8c0808684ad994392d5ad
  revisions=scholarchain-course-api:19,scholarchain-course-ingestion:19,scholarchain-course-loader:19
  api_service=none`.
- Smoke tests: `$SCHOLARCHAIN_EVIDENCE_ROOT/smoke/course/20261119T020146Z-8921eafcb159` and
  `20261119T045216Z-84991e1404f3`, both `DONE status=PASSED environment=course failures=0
  aws_mutations=0`, with "api service not enabled; HTTP checks skipped". No smoke test was run after
  the deployments from 2026-11-20 onward (13 deploys).
- Smoke-test gap coverage (human decision, phase 17 stage 2): the gap is covered by the API fixture
  suites in stage 3, and it is stated as such. The suites are `HttpIdempotencySmokeContractSpec`,
  `ContractExamplesSpec`, `QueryApiSpec`, `EvidenceApiSpec`, and `ExplainApiSpec`. They passed in
  stage 3, with 0 failures; the pass counts are recorded in the README section "Deployment and
  smoke test". They test the HTTP
  contract without AWS. The deployed endpoint is not enabled.
- Missing: `releases/` holds only `.gitkeep`. The release manifest (commit SHA, image digests, plan
  checksum, snapshots, run IDs, prompt and model versions, test counts, and checksums) is not
  written yet (owner `deploy-engineer`). Rollback evidence does not exist (D13).

## D15 Experiment package: partial

- Contract and runner: [`experiments/README.md`](../experiments/README.md),
  [`experiments/_contract/`](../experiments/_contract/), and [`experiments/_eval/`](../experiments/_eval/).
- Experiment A (pipeline baseline): four runs under
  [`experiments/exp-a-pipeline-baseline/runs/`](../experiments/exp-a-pipeline-baseline/runs/) with
  derived tables and plots under
  [`experiments/exp-a-pipeline-baseline/derived/`](../experiments/exp-a-pipeline-baseline/derived/).
- Experiment B (Hadoop burst, the elasticity evidence): attempt one did not scale (Spot not
  granted), and attempt two `exp-b-hadoop-burst.20261123T144255Z.019d29e6c024` observed scale-out
  and scale-in (derive output `scaleOut=scale-out scaleIn=scale-in`, replayed on 2026-11-29):
  [`experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/`](../experiments/exp-b-hadoop-burst/derived/exp-b-hadoop-burst.20261123T144255Z.019d29e6c024/).
- Failure runs: A attempts one to three and B attempt one are kept as negative results.
- Write-up: [`experiments/phase-15-results.md`](../experiments/phase-15-results.md).
- Missing: Experiments C (embedding backlog), D (query load), E (retrieval modes), and F (failure
  and recovery) were **not run**. The reasons are in `experiments/phase-15-results.md` section 5.
  [`load-tests/`](../load-tests/) holds only `.gitkeep`, so no load generator exists. Experiment B
  ran the Hadoop arm only, so there is no Spark burst.

## D16 Evaluation package: partial

| Group | Evaluation | Status | Run of record |
|---|---|---|---|
| G1 | Entity resolution | PASSED | `experiments/eval-er-gold/runs/eval-er-gold.20261124T151054Z.491b3ec2584a/` |
| G2 | Graph correctness | PASSED (after one FAILED run kept) | `experiments/eval-graph-correctness/runs/eval-graph-correctness.20261124T183734Z.497fefdafd2d/` |
| G3 | Retrieval | **not evaluated** (manifest kind `not-evaluated`) | [`experiments/eval-retrieval/manifest.json`](../experiments/eval-retrieval/manifest.json) |
| G4 | Answer quality | **not evaluated** (manifest kind `not-evaluated`) | [`experiments/eval-answer-quality/manifest.json`](../experiments/eval-answer-quality/manifest.json) |
| G5 | Performance and elasticity | PASSED (rerun with Experiment A attempts three and four) | `experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261129T005220Z.1131c9b7266a/` |
| G6 | Agentic factory | PASSED (after one FAILED run kept) | `experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/` |
| G7 | Reproducibility | **FAILED** (the record, by human decision) | `experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/` |

Sources: [`reports/phase-16-results.md`](../reports/phase-16-results.md) section 1 and the phase 16
human gate. The G5 run of 2026-11-29 is newer than that report. Its run record shows
`"outcome": "succeeded"` and manifest
`efea95a343275158fe3ededcfdee2e9f00f00f773e8ef19530e821f98123962f`. The G7 record failed on one
timing assertion in `DownstreamTimeoutSpec`. Every reproduction step in it passed, and the timing
spec was gated afterwards in `4d01941`. The method write-up is `docs/evaluation.md` (parallel).

Replays (human decision, 2026-11-28): evaluations are replayed at each manifest's pinned commit,
not at HEAD, and the manifests are not re-pinned. At HEAD `e6f66a1` every dry run is refused with
code 30. In stage 3 the orchestrator's dry runs at the last compatible commit passed for G1, G2 and
G6 (`fc441b4`) and G5 (`e3f7337`). G7 at `fc441b4` was refused at VERIFY-INPUTS because its pinned
deploy-records input has drifted (25 deploy records now, 23 at the pin); its frozen
`raw/SHA256SUMS` still verifies. Procedure and results: README, Exercise 2 and "Experiment
reproduction"; [`docs/evaluation.md`](evaluation.md) section 13.1.

## D17 Documentation package: partial (in progress)

- This stage: [`README.md`](../README.md), [`docs/api-reference.md`](api-reference.md), and this
  file.
- Parallel in this stage: [`docs/architecture.md`](architecture.md),
  [`docs/data-lineage.md`](data-lineage.md), [`docs/threat-model.md`](threat-model.md),
  [`docs/service-limits.md`](service-limits.md), [`docs/runbook.md`](runbook.md),
  [`docs/evaluation.md`](evaluation.md), and [`docs/demo-script.md`](demo-script.md).
- Earlier: [`reports/phase-16-results.md`](../reports/phase-16-results.md) and module notes under
  `modules/*/docs/`.

## D18 Final report: partial (draft)

- [`reports/final-report.md`](../reports/final-report.md) was written by a parallel
  documentation-engineer run in this stage. It existed, uncommitted, when the link check ran on
  2026-11-29. It has not been reviewed by `code-reviewer` or accepted in a human gate, and this run
  did not review its content. It was committed in `e6f66a1` and updated in stage 3 (2026-11-28) with
  the human's stage 2 decisions.

## D19 Demonstration video: not done (recorded after stage 4)

- Form: **video only** (human decision, phase 17 stage 2). The human records it from
  [`docs/demo-script.md`](demo-script.md) after stage 4.
- Link: none yet. The placeholder `VIDEO-LINK-TO-BE-ADDED-BY-THE-HUMAN` stays until the recording
  exists. No URL is given here.

## D20 Cleanup evidence: partial

- Phase 8 leftovers: `$SCHOLARCHAIN_EVIDENCE_ROOT/cleanup/`. It holds two dry runs (2026-11-17,
  the second with `actions=11 objectsToDelete=25597`), one refused execute (`status=REFUSED rc=2
  aws_mutations=0`), and the completed execute `execute-20261117T033727Z` with `pre-inventory.txt`,
  `post-inventory.txt`, and `DONE mode=execute status=COMPLETE actions=11 deletedObjects=25597
  ... stillPresent=0`, after a RunLedger table backup. The human record is in
  [`docs/agent-runs/phase-14/human-gate.md`](agent-runs/phase-14/human-gate.md).
- Missing: the final teardown of the course environment is planned for after grading. Its
  plan-only rehearsal (`scripts/cleanup.sh --terraform-env course --backend-config <file>` without
  `--execute`) is replay pending (stage 3, human only). Before and after inventories of the final
  teardown do not exist yet.
- Final state until the teardown (human decision, phase 17 stage 2): `emr.cluster_enabled = true`
  and `nat_mode = "single"` stay in `course.tfvars`. The human confirmed on 2026-11-28 that no EMR
  cluster is running. The NAT gateway accrues hourly and per-GB charges until cleanup, about 33 USD
  per month at the repository's UNVERIFIED list-price estimate
  ([`docs/service-limits.md`](service-limits.md) section 9).
