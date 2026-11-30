# ScholarChain architecture

Owner: `documentation-engineer` (work order WO-17-DOC-B, phase 17). Written on 2026-11-28 from the
code under `modules/**`, `infra/terraform/**`, `scripts/**`, and `.claude/**`, and from the phase
records under `docs/agent-runs/`. Each component below names the file it comes from.

Related documents: [data lineage](data-lineage.md), [threat model](threat-model.md),
[service limits](service-limits.md), [runbook](runbook.md), [API reference](api-reference.md),
[evaluation](evaluation.md), [deliverables](deliverables.md), the [README](../README.md), and the
ownership map [docs/agents.md](agents.md).

## 1. What was built and what ran live

| Component | Implemented in | Ran live on AWS | Evidence |
|---|---|---|---|
| Hadoop MapReduce J01 to J09 on EMR | `modules/hadoop` | yes: Experiment A Hadoop arm (A1), Experiment B (B1, B2) | `experiments/phase-15-results.md` sections 1 to 3 |
| Entity resolution (`ResolveCandidates`) | `modules/entity-resolution` | no: it ran as a local JVM job in WSL for Experiment A (run `run:v1:c777d56a…370f`) | `docs/agent-runs/phase-15/agent-report.md` lines 2896-2903 |
| Spark collaboration pipeline on EMR | `modules/spark` | yes: Experiment A Spark attempt four (A4) completed on `j-06793071YRG91EJ0CVGA` | `experiments/phase-15-results.md` section 2.1 |
| DynamoDB tables, S3 Vectors indexes, ECR, ECS task definitions, Step Functions | `infra/terraform/modules/*` | deployed; smoke-tested on 2026-11-19 | smoke evidence `20261119T045216Z-84991e1404f3` ([runbook](runbook.md) section 3) |
| Neptune Serverless | `infra/terraform/modules/neptune`, `modules/storage` | no: `neptune.enabled = false` in `infra/terraform/environments/course/course.tfvars` | smoke log: "Neptune is disabled in course" |
| Storage loaders (DynamoDB, Neptune, S3 Vectors) | `modules/storage/src/main/scala/scholarchain/storage/loaders` | no load of the A4 run was executed; A4 wrote `serving-load.input.json` only | A4 `raw/spark/serving-load.input.json` |
| Embedding ingestion (Titan Embed Text v2) | `modules/services/src/main/scala/scholarchain/services/ingestion`, `modules/rag/src/main/scala/scholarchain/rag/embedding` | yes, once, in Phase 8 (25,091 vectors); those resources were deleted on 2026-11-17 | `docs/agent-runs/phase-08/human-gate.md` line 25; `docs/agent-runs/phase-14/human-gate.md` line 19 |
| Graph-RAG runtime agents | `modules/rag` | no: exercised by local tests with fake deterministic model clients; `models.llm-model-id = "deterministic-rules"` | `modules/services/src/universal/conf/scholarchain.conf` line 34 |
| REST API on ECS Fargate | `modules/services` | no: `api_service_enabled = false` in every deploy (`api_service=none` in each deploy.sh DONE line) | `course.tfvars` line 59 |
| OpenSearch tier (optional) | **not implemented** | no | `infra/terraform/README.md` "OpenSearch decision" (Phase 7 human decision 1) |
| CI final-gate workflow (optional) | one workflow, `.github/workflows/final-gate.yml` (human decision, 2026-11-29) | not on AWS (GitHub-hosted runner, no AWS calls). **Passed** on the first attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410> (human-reported; job log not archived in the repository) | README "Build, format, test, and package"; `docs/agent-runs/phase-17/human-gate.md` "Final gate CI result" |

## 2. Build-time diagram: the agent factory, modules, Terraform, scripts, evidence

```mermaid
flowchart TB
  human["Human architect<br/>ratifies, approves plans and manifests,<br/>commits, runs cleanup"]
  orch["Main session = orchestrator<br/>one work order to one owner"]
  subgraph factory[".claude control plane (factory-engineer)"]
    agents[".claude/agents/*.md<br/>18 role files"]
    hooks[".claude/hooks<br/>guard-dangerous.sh, guard-ownership.sh,<br/>validate-agent-files.sh, verify-tests-ran.sh, format-scala.sh"]
    settings[".claude/settings.json<br/>allow, ask, deny rules"]
    cmds[".claude/commands<br/>deploy, rollback, incident, run-pipeline, experiment"]
  end
  subgraph build["sbt build (build-engineer): build.sbt, project/Versions.scala"]
    core["core<br/>Scala 3.3.6 and 2.12.18"]
    hadoop["hadoop (Scala 3)"]
    er["entityResolution (Scala 3)"]
    spark["sparkAnalytics (Scala 2.12)"]
    storage["storage (Scala 3)"]
    rag["rag (Scala 3)"]
    services["services (Scala 3)<br/>Docker image scholarchain-services"]
    tests["tests/contracts (Scala 3)<br/>tests/spark-fixtures (Scala 2.12)"]
  end
  tf["infra/terraform (infra-engineer)<br/>bootstrap, environments course and prod,<br/>modules/stack and 12 child modules"]
  scripts["scripts/*.sh (infra-engineer)<br/>check, package, plan, deploy, smoke-test,<br/>rollback, run-bounded-pipeline, archive-evidence, cleanup"]
  evidence["Evidence<br/>docs/agent-runs/phase-NN (human)<br/>experiments/*/runs raw + SHA256SUMS<br/>$SCHOLARCHAIN_EVIDENCE_ROOT outside the repo"]

  human --> orch --> agents
  hooks -. "PreToolUse and PostToolUse" .-> agents
  settings -. permissions .-> agents
  hadoop --> core
  er --> core
  spark --> core
  storage --> core
  rag --> core
  rag --> storage
  services --> core
  services --> rag
  services --> storage
  tests --> hadoop
  tests --> er
  tests --> services
  tests --> spark
  build -- "sbt check, sbt packageJobs, Docker image" --> scripts
  tf -- "plan.sh saves plan + sha256" --> scripts
  scripts -- "run logs, plans, deployed.json, archives" --> evidence
  evidence -- "PLAN-APPROVED and EXPERIMENT-APPROVED lines" --> human
```

How each piece is defined:

- **Agent factory.** The orchestrator delegates one work order to one owning subagent; subagents
  never call each other (`CLAUDE.md`, "Orchestration rules"; [docs/agents.md](agents.md) section 1).
  Ownership is one writer per path (agents.md section 2), enforced on every Edit or Write by
  `.claude/hooks/guard-ownership.sh`. Bash and aws-api MCP calls pass `.claude/hooks/guard-dangerous.sh`
  (`.claude/settings.json`, `hooks.PreToolUse`). Script executors are fixed in agents.md section 6.
- **Module boundaries.** `build.sbt` declares the edges drawn above: `hadoop`, `entityResolution`,
  `sparkAnalytics` and `storage` depend only on `core`; `rag` on `core` and `storage`; `services` on
  `core`, `rag` and `storage`. `buildPolicyCheck` (`project/BuildPolicy.scala`, first step of
  `sbt check`) fails the build on a forbidden edge or scope. `core` is cross-built with
  sbt-projectmatrix for Scala 3.3.6 and 2.12.18; `sparkAnalytics` uses the 2.12 build because EMR
  7.x runs Spark on Scala 2.12. Hadoop and Spark libraries are `Provided`.
- **Packaging.** `sbt packageJobs` builds the three job JARs (`hadoop/assembly`,
  `entityResolution/assembly`, `sparkAnalytics/assembly`) with Typesafe Config relocated to
  `scholarchain.shaded.typesafe.config`. `services` builds one Docker image
  (`Docker / packageName := "scholarchain-services"`, non-root uid 10001).
- **Terraform.** Every environment calls only `infra/terraform/modules/stack`, which composes `foundation`,
  `network`, `data-lake`, `operational-tables`, `serving-tables`, `vectors`, `neptune`, `emr`,
  `identity`, `compute`, `workflow`, and `observability` (`infra/terraform/README.md`, "Layout").
  Provider `hashicorp/aws = 6.73.0`; remote state in S3 with native lock files.
- **Evidence flow.** `scripts/plan.sh` writes the saved plan and its checksum; the human pastes the
  `PLAN-APPROVED` line into the phase `human-gate.md`; `scripts/deploy.sh` applies only that plan
  (see the [runbook](runbook.md)). Experiment runs are imported into
  `experiments/<id>/runs/<run>/raw/` with `SHA256SUMS` and derived into `experiments/<id>/derived/`.

## 3. Runtime diagram: data path and serving path

```mermaid
flowchart LR
  subgraph sources["Datasets (datasets/dataset-manifest.yaml)"]
    dblp["DBLP XML<br/>snapshot dblp-2026-11-05"]
    oa["OpenAlex works<br/>(DOI subset)"]
    cr["Crossref works<br/>(DOI subset)"]
    orcid["ORCID records<br/>(iD subset)"]
  end
  raw["S3 raw zone<br/>scholarchain/dev/raw/..."]
  subgraph emrh["EMR 7.0.0, Hadoop MapReduce"]
    j01["J01 dblp-extract"] --> j07["J07 publication-team"] --> j08["J08 coauthor-pair-expansion"]
    j02["J02 source-normalize"] --> j03["J03 exact-identifier-index"] --> j04["J04 exact-identifier-join"] --> j05["J05 blocking-key"] --> j06["J06 candidate-join"]
    j08 --> j09["J09 graph-candidate-export"]
    j06 --> j09
    j01 --> j03
  end
  curated["S3 curated zone<br/>J01..J09 job roots, J09 export"]
  erjob["Entity resolution<br/>ResolveCandidates, policy er-v2"]
  subgraph emrs["EMR 7.0.0, Spark 3.5.0-amzn-0"]
    s1["j1 canonical authorship and identity"] --> s2["j2 coauthor graph"] --> s3["j3 stats"]
    s2 --> s4["j4 components"]
    s2 --> s6["j6 communities"] --> s7["j7 bridges"]
    s2 --> s8["j8 k-core"]
    s2 --> s5["j5 paths"]
    s3 --> s9["j9 temporal"]
    s9 --> s10["j10 semantic summaries"] --> s11["j11 export + load manifests"]
  end
  graphz["S3 graph zone<br/>spark-collaboration/snapshot=/run_id=/<br/>_reports/load-manifests"]
  subgraph stores["Serving stores"]
    nep["Amazon Neptune<br/>(off in course)"]
    ddb["DynamoDB<br/>serving + operational tables"]
    s3o["S3 objects<br/>Parquet + JSON Lines"]
    vec["S3 Vectors<br/>5 indexes, 1024-d cosine"]
    os["OpenSearch<br/>NOT IMPLEMENTED"]
  end
  subgraph rag["Graph-RAG agents (modules/rag)"]
    plan["QueryPlannerAgent"] --> res["ResearcherResolverAgent"]
    res --> met["CollaborationMetricsAgent"]
    res --> com["CommunityAnalystAgent"]
    res --> path["PathFinderAgent"]
    res --> sem["SemanticContextAgent"]
    met --> evb["EvidenceBuilderAgent"]
    com --> evb
    path --> evb
    sem --> evb
    evb --> syn["AnswerSynthesisAgent"] --> ver["ClaimVerificationAgent"] --> aud["AuditStage"]
  end
  subgraph ecs["ECS Fargate (modules/services), one image"]
    api["api service<br/>ApiServerMain, /v1, /healthz, /readyz<br/>(off in course)"]
    loader["loader task<br/>LoaderMain"]
    ingest["ingestion task<br/>EmbeddingIngestionMain"]
  end
  sfn["Step Functions<br/>bounded-pipeline, serving-load,<br/>embedding-ingestion"]

  dblp --> raw
  oa --> raw
  cr --> raw
  orcid --> raw
  raw --> j01
  raw --> j02
  j09 --> curated
  curated --> erjob
  curated --> s1
  erjob --> s1
  s11 --> graphz
  graphz --> loader
  sfn --> loader
  sfn --> ingest
  loader --> nep
  loader --> ddb
  graphz --> s3o
  ingest --> vec
  api --> plan
  met --> ddb
  com --> ddb
  path --> nep
  sem --> vec
  aud --> ddb
```

The diagram follows the code:

- **Hadoop order.** `HadoopPipeline.runFull` (`modules/hadoop/src/main/scala/scholarchain/hadoop/jobs/HadoopPipeline.scala`
  lines 61-139) runs J01 and J02, then J07 and J08, then J03 to J06, then J09. J09 reads the
  outputs of J01, J02, J04, J06, J07 and J08 and writes one `export/` tree with 15 tables (A1
  `derived/.../hadoop-outputs.tsv`).
- **Entity resolution** reads J06 `candidates`, J01 and J02 `works`, and J02 `orcid-profiles`
  (`docs/agent-runs/phase-15/agent-report.md` lines 2887-2903) and writes `decisions/` partitioned by
  kind and outcome (A4 `raw/spark/input-manifest.txt`, tag `er-decisions`).
- **Spark order.** `CollaborationPipeline` (`modules/spark/src/main/scala/scholarchain/spark/jobs/CollaborationPipeline.scala`
  lines 503-657) runs `CanonicalAuthorshipJob` (j1), `CoauthorGraphJob` (j2),
  `CollaborationStatsJob` (j3), `ComponentsJob` (j4), `CommunitiesJob` (j6), `BridgeJob` (j7),
  `CorenessJob` (j8), `PathsJob` (j5), `TemporalJob` (j9) and `SemanticSummaryJob` (j10), then the
  export (j11). The 16 job groups of the completed A4 run are in A4 `derived/.../spark-groups.tsv`.
  Spark consumes the J09 export and never reparses raw data (`CLAUDE.md`).
- **Load manifests.** j11 writes `_reports/load-manifests/{dynamodb,neptune,s3,s3-vectors}.json`
  (schema `spark-load-manifest-v2`, `modules/core/src/main/scala/scholarchain/core/LoadManifests.scala`).
- **Stores.** Loaders are `DynamoDbManifestLoader`, `NeptuneManifestLoader`,
  `S3VectorsManifestLoader` and `S3StagingLoader` (`modules/storage/src/main/scala/scholarchain/storage/loaders/`).
  The `serving-load` state machine runs `LoaderMain` per target (`infra/terraform/README.md`,
  "Services and messaging"). DynamoDB tables are the five serving tables plus QueryAudit and
  JobRegistry (`infra/terraform/modules/serving-tables`) and RunLedger, EntityLinkCache,
  QuerySession, EvidenceBundle, ArtifactRegistry (`infra/terraform/modules/operational-tables`). S3
  Vectors has five indexes, 1024 dimensions, cosine, float32 (`infra/terraform/modules/vectors/main.tf`
  lines 8, 80-103).
- **Graph-RAG agents** are the classes named in `modules/rag/src/main/scala/scholarchain/rag/`
  (`planner/QueryPlannerAgent.scala`, `resolver/ResearcherResolverAgent.scala`,
  `graph/{CollaborationMetricsAgent,CommunityAnalystAgent,PathFinderAgent}.scala`,
  `semantic/SemanticContextAgent.scala`, `evidence/EvidenceBuilderAgent.scala`,
  `answer/{AnswerSynthesisAgent,ClaimVerificationAgent}.scala`, `audit/AuditStage.scala`), composed
  by `pipeline/CollaborationAnswerPipeline.scala`. Deterministic graph facts come from Neptune,
  DynamoDB or Spark outputs; vector similarity contributes only semantic context (`CLAUDE.md`,
  "Provenance everywhere"). The edges drawn from agents to stores show the intended reads; the exact
  ports are in `modules/storage/src/main/scala/scholarchain/storage/ports/`.
- **Services.** One container image runs three entry points: `ApiServerMain` (the only ECS
  service, `infra/terraform/modules/compute/main.tf` line 300), and the on-demand `LoaderMain` and
  `EmbeddingIngestionMain` tasks started by Step Functions (`infra/terraform/README.md` lines
  211-244). Routes are documented in the [API reference](api-reference.md).

## 4. How the EMR clusters were actually used

The Terraform design runs transient clusters through the `bounded-pipeline` state machine
(`infra/terraform/modules/workflow`). The Phase 15 and 16 experiments instead used a
Terraform-managed cluster (`emr.cluster_enabled = true` in `course.tfvars`) and submitted steps to
it with `scripts/run-bounded-pipeline.sh`. Each cluster recreation was a new plan, approval and
deploy (`docs/agent-runs/phase-15/human-gate.md`, the PLAN-APPROVED lines from 2026-11-19 to
2026-11-28). Cluster shape: all `m5.xlarge`, 1 primary on demand, `core_count = 1` with managed
scaling holding at least `1 + core_count` = 2 core nodes, a ceiling of 3 core or task units, and a
Spot task group at a 0.20 USD bid (`infra/terraform/modules/emr/main.tf` lines
374-509; [service limits](service-limits.md)).

## 5. Not implemented

- **OpenSearch.** No module under `modules/` has an OpenSearch client and there is no Terraform
  module for it (`infra/terraform/README.md` lines 202-207). Vector retrieval is S3 Vectors only.
- **CI: implemented and passed (human-reported).** One GitHub Actions workflow,
  `.github/workflows/final-gate.yml`, is the independent final gate (push to `main` and
  `workflow_dispatch`; `ubuntu-latest`, Java 17 Corretto, sbt; `sbt clean check`,
  `scripts/check.sh --require-all-tools`, and Terraform `fmt -check`, `init -backend=false`, and
  `validate` per root; no secrets and no AWS calls). It passed on the first attempt at commit
  `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run
  <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>, as reported by the
  human (`docs/agent-runs/phase-17/human-gate.md`, "Final gate CI result"); the job log is not
  archived in the repository. This is the clean-checkout result of the final gate. The definition
  of done remains the local `sbt check` and `scripts/check.sh`; the full local `check.sh` result
  was not obtained because of on-disk corruption.
- **SQS-driven embedding workers.** The embedding queue is manifest driven, with no SQS consumer
  (`modules/storage/src/main/scala/scholarchain/storage/embedding/EmbeddingQueue.scala` line 44;
  Phase 8 human decision 2). The `pipeline-events` SQS queue and its DLQ carry EventBridge workflow
  events only.
