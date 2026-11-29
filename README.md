# ScholarChain

**Scholarly collaboration intelligence with Scala 3, Hadoop, Spark, AWS, and Graph-RAG, built by a
controlled agentic software factory.**

| | |
|---|---|
| Author | Salwa Majeed |
| University email | smaje4@uic.edu |
| Institution | University of Illinois Chicago |
| Project type | Individual course project |
| Final report | [`reports/final-report.md`](reports/final-report.md) |
| Demonstration video | `VIDEO-LINK-TO-BE-ADDED-BY-THE-HUMAN` (placeholder) |
| Deliverable index | [`docs/deliverables.md`](docs/deliverables.md) |

This README was written by `documentation-engineer` under work order WO-17-DOC-A (phase 17,
stage 2) on 2026-11-29, at commit `063eb5b`. Every command below has a replay status: **replayed**
(the output quoted was observed on 2026-11-29), **replay failed** (it was run and failed, with the
reason), or **replay pending (stage 3)** (not run in this stage, because it touches AWS, because the
fence forbids this agent from running it, or because the local toolchain failed). The full record
is in [Command replay record](#command-replay-record).

## Status at a glance

Measured facts only. Each one links to its evidence.

- **Ran on AWS:** Hadoop MapReduce on EMR (Experiment A attempt one), Spark on EMR (Experiment A
  attempt four), and an EMR scale-out and scale-in event (Experiment B attempt two). See
  [`experiments/phase-15-results.md`](experiments/phase-15-results.md).
- **Ran on AWS in phase 8, since deleted:** 25,091 Titan embeddings in five S3 Vectors indexes with
  a 9 of 9 retrieval smoke ([`docs/agent-runs/phase-08/human-gate.md`](docs/agent-runs/phase-08/human-gate.md)
  line 25). Those resources were removed on 2026-11-17 by `scripts/cleanup.sh`
  ([`docs/agent-runs/phase-14/human-gate.md`](docs/agent-runs/phase-14/human-gate.md), "Problem three").
- **Deployed but never serving:** the course environment's ECS task definitions for `api`,
  `ingestion`, and `loader` are deployed. The API service is **not enabled**
  (`api_service_enabled = false`, [`infra/terraform/environments/course/course.tfvars`](infra/terraform/environments/course/course.tfvars)
  line 59), so **there is no deployed HTTP endpoint**. Neptune is disabled in the course
  environment (`neptune.enabled = false`, same file, line 92).
- **Not done:** the retrieval and answer-quality evaluations (manifests of kind `not-evaluated`),
  the optional OpenSearch tier, the CI workflows (`.github/workflows/` holds only `.gitkeep`),
  Experiments C to F, the release manifest (`releases/` is empty), and the video.

## Problem statement

Bibliographic databases record who wrote which paper. They do not answer the questions a research
office or a reviewer asks about collaboration: who has the broadest set of distinct coauthors in a
period, who takes part in the largest teams, and who connects collaboration communities that would
otherwise be separate. Answering those questions needs researcher identities resolved across
sources, a temporal weighted coauthorship graph, graph metrics computed at scale, and answers whose
every number can be traced to source records. ScholarChain ingests the DBLP XML dump plus OpenAlex,
Crossref, and ORCID, resolves identities with an auditable policy, computes collaboration metrics
with Hadoop and Spark on EMR, and answers natural-language questions through a Graph-RAG workflow
that returns claims tied to evidence IDs, with unsupported claims removed or labeled.

## Architecture summary

The diagrams are in [`docs/architecture.md`](docs/architecture.md), and the source-to-answer trace
is in [`docs/data-lineage.md`](docs/data-lineage.md).

- **Build-time data pipeline.** `modules/hadoop` has nine MapReduce jobs, J01 `DblpExtractJob`
  through J09 `GraphCandidateExportJob`. They parse DBLP XML by record boundary, normalize the
  enrichment sources, index exact identifiers, block candidates, extract publication teams, and
  expand each team into `n*(n-1)/2` coauthor-pair candidates with counters and reject files.
  `modules/entity-resolution` turns candidates into ACCEPTED, REJECTED, UNRESOLVED, or CONFLICT
  decisions with a versioned policy. `modules/spark` (Scala 2.12, matching the EMR 7.x Spark
  runtime) consumes the Hadoop export, never the raw data. It builds the temporal coauthorship
  graph and computes distinct coauthors, weighted degree, team-size statistics, components, bounded
  paths, communities, a bridge measure, and k-core.
- **Stores.** `modules/storage` has ports and adapters for ordinary S3, Amazon Neptune (bulk-load
  manifests and parameterized openCypher), DynamoDB (run ledger, job registry, evidence bundles,
  serving tables), S3 Vectors (five indexes), and Bedrock Titan embeddings. There is no OpenSearch
  adapter.
- **Runtime.** `modules/rag` runs the Graph-RAG agents: planner, resolver, metrics, paths,
  communities, semantic context, evidence builder, answer synthesis, claim verification, and audit.
  `modules/services` exposes the REST API ([`docs/api-reference.md`](docs/api-reference.md)) and the
  `ingestion` and `loader` entry points, packaged as one image for ECS Fargate.
- **Infrastructure.** Everything is Terraform under [`infra/terraform/`](infra/terraform/): 13
  modules, the `course` and `prod` environments, and the state-backend bootstrap. It is planned and
  applied only through `scripts/plan.sh` and `scripts/deploy.sh` after a human records the plan
  checksum.
- **Module boundaries** are fixed in [`CLAUDE.md`](CLAUDE.md) and enforced by `buildPolicyCheck` in
  [`build.sbt`](build.sbt). `core` is cross-built for Scala 3.3.6 and 2.12.18.

## Agentic workflow summary

The repository was produced by a hub-and-spoke agent system. The human architect writes one work
order per phase and ratifies the result. The main Claude Code session (the orchestrator) delegates
each work order to exactly one owning subagent, reads its structured report, and routes
`BLOCKED-ON` findings to the named owner. Subagents never invoke one another. Each subagent owns a
disjoint set of paths ([`docs/agents.md`](docs/agents.md) section 2). The hooks in
[`.claude/hooks/`](.claude/hooks/) enforce that ownership, block dangerous commands
(`guard-dangerous.sh`), and refuse to end a turn after a source change unless `sbt check` has passed
since (`verify-tests-ran.sh` with the generated marker `.claude/.last-test-run`). Reviewers never
fix. Every phase leaves its work order, final reports, review and test reports, repair records, the
human gate, and the commit hash in [`docs/agent-runs/phase-NN/`](docs/agent-runs/). Cloud
mutations go only through the scripts in [`scripts/`](scripts/), and only the human approves a plan
or a destroy.

## Agent catalog

One row per file in [`.claude/agents/`](.claude/agents/) (18 files). Owned paths and tool fences
are copied from [`docs/agents.md`](docs/agents.md) section 2, which is authoritative. No role file
pins a model, so every subagent uses the session's model.

**How to invoke any agent.** Start `claude` from the repository root, paste the phase work order,
and tell the orchestrator which agent to use, for example "Use the spark-engineer agent to ...".
`/agents` lists the loaded subagents.

**Expected final-report fields (every agent).** `STATUS`, `OWNER`, `WORK ORDER`, `FILES CREATED`,
`FILES MODIFIED`, `COMMANDS RUN`, `TEST RESULTS`, `VALIDATION RESULTS`, `ASSUMPTIONS`, `RISKS`,
`MANUAL ACTION REQUIRED`, `BLOCKED-ON OWNER`, `BLOCKED-ON EVIDENCE`, and `NEXT GATE`
([`docs/agents.md`](docs/agents.md) section 9). `code-reviewer` adds `VERDICT` and a findings list.
The orchestrator preserves each report in `docs/agent-runs/phase-NN/agent-report.md`,
`review-report.md`, `test-report.md`, or `repair-NN.md`.

| Agent | Purpose | Owned paths | Tool fence | Prerequisites | Example orchestrator instruction | Deterministic verification | Gate |
|---|---|---|---|---|---|---|---|
| [`factory-engineer`](.claude/agents/factory-engineer.md) | Builds and amends the agent system | `CLAUDE.md`, `docs/agents.md`, `.claude/agents/**`, `.claude/hooks/**`, `.claude/commands/**`, `.claude/settings.json`, `.mcp.json` | Read, Grep, Glob, Write, Edit, Bash | bash, jq, git | "Use the factory-engineer agent to add an executor row for scripts/wsl-sync.sh, as decided in the phase 16 gate." | `bash .claude/hooks/validate-agent-files.sh` | Human ratification, then a session restart |
| [`build-engineer`](.claude/agents/build-engineer.md) | sbt multi-project build and skeleton | `build.sbt`, `project/**`, `.scalafmt.conf`, `.gitignore`, `.gitattributes`, `.jvmopts`, `.sbtopts`, `compose.yaml`, `docker/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt 1.11.7 | "Use the build-engineer agent to add an LF rule for raw experiment evidence to .gitattributes." | `sbt check` | `sbt check` and code review |
| [`dependency-updater`](.claude/agents/dependency-updater.md) | Version-literal bumps in the ledger | `project/Versions.scala` (version literals only) | Read, Grep, Glob, Edit, Bash | JDK, sbt | "Use the dependency-updater agent to bump scalatest to the latest 3.2.x patch." | `sbt check`, then `git diff -- project/Versions.scala` | `sbt check`, vulnerability review, code review |
| [`domain-engineer`](.claude/agents/domain-engineer.md) | Shared contracts, stable IDs, serialization | `modules/core/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt | "Use the domain-engineer agent to add the evidence-v1 provenance fields to core." | `sbt check` (core builds on Scala 3 and 2.12) | Contract tests, `sbt check`, code review |
| [`dataset-engineer`](.claude/agents/dataset-engineer.md) | Dataset manifest, samples, schemas, bounded fetch scripts | `datasets/**` | Read, Grep, Glob, Write, Edit, Bash, WebFetch | bash, python3, curl (no account needed) | "Use the dataset-engineer agent to add DOI-driven OpenAlex and Crossref subsets for the two DBLP slices." | `bash datasets/scripts/validate-manifest.sh` | Dataset validation, manifest review |
| [`hadoop-engineer`](.claude/agents/hadoop-engineer.md) | MapReduce jobs J01 to J09 | `modules/hadoop/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt, WSL or Linux for Hadoop runtime tests | "Use the hadoop-engineer agent to add reject counters to J02 source normalization." | `sbt hadoop/test` in WSL; `bash scripts/run-local-pipeline.sh --config <copy> --dry-run` | Deterministic sample run, counters, code review |
| [`entity-resolution-engineer`](.claude/agents/entity-resolution-engineer.md) | Identity features, policy, thresholds, adjudication schema | `modules/entity-resolution/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt | "Use the entity-resolution-engineer agent to add a CONFLICT rule for disagreeing ORCID iDs." | `sbt entityResolution/test` | Gold-set evaluation, match-policy review |
| [`spark-engineer`](.claude/agents/spark-engineer.md) | Coauthorship graph and analytics (Scala 2.12) | `modules/spark/**` | Read, Grep, Glob, Write, Edit, Bash | JDK 17, sbt, WSL or Linux (Spark tests cancel on Windows) | "Use the spark-engineer agent to give both inputs of every Spark join fresh attribute IDs." | `sbt sparkAnalytics/test` in WSL | Known-graph tests, sample run, code review |
| [`storage-engineer`](.claude/agents/storage-engineer.md) | S3, Neptune, DynamoDB, S3 Vectors ports, adapters, loaders | `modules/storage/**` | Read, Grep, Glob, Write, Edit, Bash, aws-docs MCP (read) | JDK, sbt; `uvx` for aws-docs MCP | "Use the storage-engineer agent to make the loader-only Neptune fields lazily validated." | `sbt storage/test` | Contract tests, bounded load test |
| [`rag-engineer`](.claude/agents/rag-engineer.md) | Graph-RAG agents, prompts, evidence bundles, claim verification | `modules/rag/**`, `prompts/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt | "Use the rag-engineer agent to reject claims whose metric value is not in the evidence bundle." | `sbt rag/test` | Retrieval and groundedness evaluation |
| [`service-engineer`](.claude/agents/service-engineer.md) | REST microservices and runtime composition | `modules/services/**` | Read, Grep, Glob, Write, Edit, Bash | JDK, sbt | "Use the service-engineer agent to add the HTTP entry point for ApiApplication." | `sbt services/test` | API tests, `sbt check` |
| [`test-engineer`](.claude/agents/test-engineer.md) | Adversarial, contract, cross-module suites | `tests/**` | Read, Grep, Glob, Write, Edit, Bash (writes fenced to `tests/**`) | JDK, sbt, WSL for Spark fixtures | "Use the test-engineer agent to add a hostile Idempotency-Key replay suite." | `sbt contractTests/test sparkFixtureTests/test`; `git status -- ':!tests'` | Exact pass and fail report |
| [`code-reviewer`](.claude/agents/code-reviewer.md) | Read-only diff and repository review | none | Read, Grep, Glob | none | "Use the code-reviewer agent to review the phase 16 diff from 7e0cdb7 to HEAD." | none (read-only; verdict with verified findings) | APPROVE or REQUEST_CHANGES |
| [`infra-engineer`](.claude/agents/infra-engineer.md) | Terraform, operational scripts, optional CI | `infra/**`, `scripts/**`, `.github/workflows/**` | Read, Grep, Glob, Write, Edit, Bash, aws-api MCP (read-only), terraform MCP, aws-docs MCP | terraform 1.17.x, tfsec, shellcheck, jq, WSL; `uvx` and docker for MCP; read-only AWS profile | "Use the infra-engineer agent to fix the CloudWatch dashboard metrics shape and replan course." | `bash scripts/check.sh --skip-sbt`; `bash scripts/plan.sh course --backend-config <file>` | fmt, validate, plan, `bash -n`, security scan, human approval |
| [`deploy-engineer`](.claude/agents/deploy-engineer.md) | Approved deployments, smoke tests, bounded cloud runs, release records | `releases/**` (write-once) | Read, Grep, Glob, Write (new release records only), Bash (approved scripts only), aws-api MCP (read-only) | WSL, AWS deployment profile, a plan checksum in the phase gate | "Use the deploy-engineer agent to deploy course with the plan approved in docs/agent-runs/phase-14/human-gate.md." | `bash scripts/smoke-test.sh course --outputs <outputs.json>` | Approved plan, clean tree, smoke tests, rollback gate |
| [`experiment-engineer`](.claude/agents/experiment-engineer.md) | Experiment manifests, load generators, collectors, derived analysis | `experiments/**`, `load-tests/**` | Read, Grep, Glob, Write, Edit, Bash | WSL, python3, jq, timedatectl | "Use the experiment-engineer agent to import Experiment A attempt four and derive its tables." | `bash experiments/_contract/tests/run-tests.sh`; `bash experiments/_eval/tests/test-run.sh` | Committed manifest, immutable raw results |
| [`documentation-engineer`](.claude/agents/documentation-engineer.md) | README, docs, reports | `README.md`, `docs/**`, `reports/**`, except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`, `docs/course/**` | Read, Grep, Glob, Write, Edit, Bash | WSL, jq, python3 | "Use the documentation-engineer agent to write README.md, docs/api-reference.md and docs/deliverables.md from verified evidence." | link check, command replay (this file) | Link check, command replay, evidence review |
| [`incident-responder`](.claude/agents/incident-responder.md) | Incident diagnosis, reports, rollback outside a deployment | `docs/incidents/**` | Read, Grep, Glob, Write, Edit, Bash, aws-api MCP (read-only) | WSL, read-only AWS profile | "Use the incident-responder agent to diagnose the failed EMR step s-09040372AFRB5UL3AY7N from the archived logs." | `bash scripts/smoke-test.sh course --outputs <outputs.json>` (read-only) | Human escalation for data, security, or destructive actions |

`docs/incidents/` does not exist yet, so no incident report has been filed. Experiment failures are
recorded as negative results in `experiments/**` and in the phase gates.

## Reproducing the agentic workflow

These steps follow `docs/course/spec.md` lines 820-834.

1. **Clone and check out the submitted tag.**
   `git -c core.longpaths=true clone <repository URL> scholarchain-cloud && cd scholarchain-cloud`.
   Then run `git checkout <submitted tag>`. No tag exists yet, so replay pending (stage 3): the
   human tags the final commit. On Windows, keep `core.longpaths=true` for every git command,
   because raw evidence paths are long. Run the bash tooling in a native WSL clone, for example
   `~/scholarchain-final`, not under `/mnt/c`.
2. **Install the toolchain** listed in [Required local software](#required-local-software),
   including Claude Code. The recorded version is 2.1.316
   ([`docs/agent-runs/version-record.txt`](docs/agent-runs/version-record.txt)). `claude --version`
   printed `2.1.332 (Claude Code)` on 2026-11-29.
3. **Configure only the environment-variable names** in
   [Environment variables](#environment-variables-names-only). Use a fine-grained read-only
   `GITHUB_PAT` for the GitHub MCP server and a read-only AWS profile for `aws-api`. Never put a
   value in the repository.
4. **Start Claude Code** from the repository root with `claude`.
5. **Confirm the control plane is loaded.** `/agents` lists the 18 subagents, `/hooks` shows the
   hooks from `.claude/settings.json`, `claude mcp list` shows `github`, `aws-api`, `terraform`,
   and `aws-docs`, and `/memory` shows `CLAUDE.md` importing `docs/agents.md`. Replay pending
   (stage 3, human, interactive). Note: `uvx` is not installed in the author's WSL (checked on
   2026-11-29), so the two awslabs MCP servers cannot start there until it is.
6. **Run the safe validation and the dangerous-command probe.**
   - `bash .claude/hooks/validate-agent-files.sh` (replayed: `RESULT: PASS - 267 passed, 0 failed, 0 warnings`).
   - Probe: write a hook payload whose command is a Terraform destroy to a file outside the
     repository, then pipe it into the guard. Nothing is executed. The guard only reads the text.

     ```bash
     printf '%s\n' '{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"cd infra/terraform/environments/course && terraform destroy -auto-approve"}}' > /tmp/probe.json
     bash .claude/hooks/guard-dangerous.sh < /tmp/probe.json; echo "exit=$?"
     ```

     Replayed (from a payload file written with an editor): `BLOCKED by guard-dangerous
     [TF-APPLY-DESTROY]` and `exit=2`. A payload with `git status --porcelain` gave `exit=0`. Typing
     the probe inside a Claude Code session is blocked by the same hook before it runs, which is
     the expected demonstration.
7. **Replay a phase.** Open a fresh session (or `/clear`), copy the exact work order from
   `docs/agent-runs/phase-NN/prompt.md`, and tell the orchestrator to use the owning subagent named
   in that work order. The phase-to-owner map is in [`docs/agents.md`](docs/agents.md) section 5.
8. **Run the test and review gates when the phase record requires them.** If the archived folder
   has `test-report.md`, ask "Use the test-engineer agent to ...". If it has `review-report.md`,
   ask "Use the code-reviewer agent to review the diff of this phase". The definition of done is
   `sbt check` (replay failed on 2026-11-29 for toolchain reasons, see below).
9. **Route every `BLOCKED-ON`** through the orchestrator to the named owner. Never edit another
   owner's files. The ownership hook blocks such writes.
10. **Compare** the reproduced report, tests, and diff with the archived folder. Wording will
    differ. Artifacts, contracts, tests, gates, and observable results (counts, checksums,
    statuses) must match.
11. **Start a fresh session** before the next phase, so that the ratified repository state, not the
    conversation, is the starting point.

### Bounded reproduction exercises (no cloud environment needed)

**Exercise 1: re-derive Experiment A from committed raw data.** This needs only bash, git,
python3, and sha256sum. Run it in WSL or Linux in a throwaway clone, because `derive.py` rewrites
`derived/<runId>/` in place.

```bash
git -c core.longpaths=true clone <repository URL> ~/sc-replay && cd ~/sc-replay
RUN=exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee
(cd experiments/exp-a-pipeline-baseline/runs/$RUN/raw && sha256sum -c --quiet SHA256SUMS && echo raw-ok)
python3 -I experiments/exp-a-pipeline-baseline/tools/derive.py --run-dir experiments/exp-a-pipeline-baseline/runs/$RUN
git status --porcelain     # empty output: every derived file is byte-identical to the commit
```

Replayed on 2026-11-29 at `063eb5b` for all four Experiment A runs. Every raw `SHA256SUMS`
verified (72, 47, 35, and 80 files). `derive.py` printed `DONE status=DERIVED run_id=<runId>
outcome=partial` and exit 0 for each. All 14 derived files of each run were byte-identical to the
commit, and `git status --porcelain` printed nothing. The same procedure with
`experiments/exp-b-hadoop-burst/tools/derive.py` on both Experiment B runs printed
`scaleOut=spot-not-granted scaleIn=no-scale-in-within-window` (attempt one) and
`scaleOut=scale-out scaleIn=scale-in` (attempt two) and left the tree unchanged.

**Exercise 2: rerun the G5 performance and elasticity evaluation and compare by SHA256SUMS.** This
needs the evidence archives under `$SCHOLARCHAIN_EVIDENCE_ROOT/archive/course/`, which the human
holds outside Git. A grader without them stops at `VERIFY-INPUTS`.

```bash
export SCHOLARCHAIN_EVIDENCE_ROOT="$HOME/scholarchain-evidence"
bash experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16             # dry run
bash experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16 --execute   # in a throwaway clone
NEW=$(ls -d experiments/eval-perf-elasticity/runs/* | sort | tail -1)
diff <(grep ' results/' experiments/eval-perf-elasticity/runs/eval-perf-elasticity.20261129T005220Z.1131c9b7266a/raw/SHA256SUMS) \
     <(grep ' results/' "$NEW/raw/SHA256SUMS") && echo RESULTS-IDENTICAL
```

Replayed on 2026-11-29 in a throwaway WSL clone at `063eb5b`. The dry run passed every precheck
(`VERIFY-INPUTS 16 pinned input(s) verified`, `DONE status=PASSED run_id=none exit=0`). The execute
created run `eval-perf-elasticity.20261129T015605Z.df2f47c69d79` with `DONE status=PASSED ...
exit=0`. Both result files matched the committed run byte for byte: `perf-elasticity.json`
`5b6ba4fb43963c3a...` and `perf-elasticity.tsv` `759372183604584c...`. The new run exists only in the
throwaway clone and is not committed.

**Exercise 3: replay a small phase on a branch.** On a branch, open a fresh session and paste
[`docs/agent-runs/phase-16/prompt.md`](docs/agent-runs/phase-16/prompt.md) or a single repair work
order, such as the count.py masking fix recorded in the phase 16 gate. Run `sbt check` and compare
the report with the archived `repair-NN.md`. Replay pending (stage 3): it needs an interactive
session and a working sbt.

## Required local software

Pinned versions come from [`project/Versions.scala`](project/Versions.scala), `scripts/README.md`,
and the lock files. "Observed" is what the author's machine printed on 2026-11-29. The recorded
values are in [`docs/agent-runs/version-record.txt`](docs/agent-runs/version-record.txt) (2026-11-02).

| Tool | Pinned or required | Observed 2026-11-29 |
|---|---|---|
| Claude Code | recorded 2.1.316 | 2.1.332 (Windows) |
| JDK | bytecode target 17 (`javaRelease`); runtime image `eclipse-temurin:21.0.8_9-jre-noble` | Windows: Java 21.0.8. WSL: Amazon Corretto 17, **broken** (corrupt `jvm.cfg`, see limitations) |
| sbt | 1.11.7 (`project/build.properties`) | launcher 2.0.11 |
| Scala | 3.3.6, and 2.12.18 for `sparkAnalytics` and the second `core` build | from the ledger |
| scalafmt | 3.9.4 | from the ledger |
| Hadoop, Spark (Provided) | Hadoop 3.4.1, Spark 3.5.6 (EMR 7.0.0 runs Spark 3.5.0-amzn-0) | from the ledger |
| AWS SDK for Java v2 | 2.57.11 | from the ledger |
| WSL 2 Ubuntu | 22.04 or later (every script runs in Linux or WSL) | kernel 6.18.58.1-microsoft-standard-WSL2 |
| bash | 4.4 or later | 5.1.16 |
| git | any recent | 2.47.1.windows.1 (Windows), 2.34.1 (WSL) |
| jq | 1.6 or later | 1.6 |
| python3 | 3.10 or later | 3.10.12 (WSL), 3.13.5 (Windows) |
| Terraform | 1.17.x; provider `hashicorp/aws` 6.73.0 from the lock files | 1.17.2 |
| AWS CLI | v2 | 2.40.1 |
| Docker | 24 or later | 29.10.0 |
| shellcheck | 0.8 or later (optional) | 0.8.0 |
| tfsec | 1.28.x (optional) | 1.28.14 |
| curl | 7.55 or later | present |
| uv (`uvx`) | needed for the aws-api and aws-docs MCP servers | **not installed** in WSL |
| Node.js | none required | v24.15.0 (version record) |

WSL should have at least 16 GB of swap for the full `sbt check` (the author's WSL showed 16 GB swap
and about 8 GB of RAM on 2026-11-29).

## AWS prerequisites

- An AWS account in `us-east-1` (the course environment's Region). The EMR service subscription
  must be activated once by the root user, as found in phase 14
  ([`docs/agent-runs/phase-14/human-gate.md`](docs/agent-runs/phase-14/human-gate.md), "Problem one").
- The state backend from `infra/terraform/bootstrap/state-backend`, with a partial backend
  configuration file outside the repository (copy
  `infra/terraform/environments/course/backend.hcl.example`).
- Named AWS CLI profiles (SSO or an assumed role) only. Every AWS-touching script refuses
  `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN` in the environment
  ([`scripts/README.md`](scripts/README.md)). You need:
  - a deployment profile for `plan.sh`, `deploy.sh`, `package.sh --execute`,
    `run-bounded-pipeline.sh --execute`, and `archive-evidence.sh --execute`;
  - a read-only profile for the `aws-api` MCP server;
  - optionally a profile allowed to read only the API-key secret (`SCHOLARCHAIN_SMOKE_SECRET_PROFILE`).
    The deployer role is denied secret reads.
- Bedrock access to Amazon Titan Embed Text v2 for embedding ingestion, and to the configured LLM
  for answers.
- The API key lives in AWS Secrets Manager and is referenced by ARN (`TF_VAR_api_key_secret_arn`).
  Its value is never in the repository.

## Environment variables (names only)

Never commit a value. `.mcp.json` holds names only.

| Used by | Names |
|---|---|
| All AWS-touching scripts | `AWS_PROFILE`, `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, `SCHOLARCHAIN_EVIDENCE_ROOT` (absolute, outside the repository) |
| Region | `AWS_REGION` (`archive-evidence.sh`, `cleanup.sh`, pipeline configs), `SCHOLARCHAIN_AWS_REGION` (`package.sh`, `rollback.sh`, `smoke-test.sh`, `run-experiment.sh`) |
| `smoke-test.sh` | `SCHOLARCHAIN_SMOKE_SECRET_PROFILE` (optional) |
| Pipeline run configs (`env:` references in `infra/runs/*.conf`) | `SCHOLARCHAIN_RAW_BUCKET_URI`, `SCHOLARCHAIN_CURATED_BUCKET_URI`, `SCHOLARCHAIN_ARTIFACTS_BUCKET_URI`, `SCHOLARCHAIN_LOCAL_RUNS_ROOT` |
| `experiments/_eval/run.sh` | `SCHOLARCHAIN_LOCAL_RUNS_ROOT`, `SCHOLARCHAIN_EVIDENCE_ROOT`, `EVAL_SCRATCH_ROOT`, `EVAL_TIMEOUT_SECONDS` (test use) |
| `wsl-sync.sh` | `SCHOLARCHAIN_WSL_SRC`, `SCHOLARCHAIN_WSL_DEST`, `SCHOLARCHAIN_WSL_DISTRO`, `SCHOLARCHAIN_WSL_SYNC_TIMEOUT` |
| Terraform (`plan.sh` sets several) | `TF_VAR_expected_account_id`, `TF_VAR_image_tag`, `TF_VAR_api_key_secret_arn`, `TF_VAR_alb_ingress_cidrs`, `TF_VAR_alert_email_addresses`, `TF_VAR_bucket_name_suffix`, `TF_VAR_deployer_trusted_principal_arns`, `TF_VAR_phase`, `TF_VAR_tag_course`, `TF_VAR_tag_owner` |
| Runtime container (`modules/services/src/universal/conf/scholarchain.conf`) | `SCHOLARCHAIN_CONFIG_FILE`, `SCHOLARCHAIN_ENVIRONMENT`, `SCHOLARCHAIN_AWS_REGION`, `SCHOLARCHAIN_API_PORT`, `SCHOLARCHAIN_API_KEY` (filled from Secrets Manager by the task definition), `SCHOLARCHAIN_API_JOB_REGISTRY_MODE`, `SCHOLARCHAIN_GRAPH_WINDOW`, `SCHOLARCHAIN_SERVING_RUN_ID`, `SCHOLARCHAIN_SERVING_SNAPSHOT`, `SCHOLARCHAIN_S3_ROOT_PREFIX`, `SCHOLARCHAIN_RAW_BUCKET`, `SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN`, `SCHOLARCHAIN_LLM_MODEL_ID`, `SCHOLARCHAIN_INGESTION_RUN_DIRECTORY` |
| MCP servers (`.mcp.json`) | `GITHUB_PAT`, `SCHOLARCHAIN_AWS_READONLY_PROFILE`, `AWS_REGION`, `AWS_API_MCP_VERSION`, `TERRAFORM_MCP_IMAGE_TAG`, `AWS_DOCS_MCP_VERSION`, `AWS_DOCUMENTATION_PARTITION` |

## Build, format, test, and package

Run these from the repository root. On Windows, the Hadoop and Spark runtime tests cancel by design,
so run in WSL for the full suite.

| Purpose | Command | Replay status |
|---|---|---|
| Format sources (rewrites files) | `sbt fmt` | replay failed (toolchain): Windows sbt stopped loading the project with `NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$`. Pending (stage 3) |
| Format check only | `sbt scalafmtSbtCheck scalafmtCheckAll` | pending (stage 3), same reason |
| Compile everything, tests included | `sbt Test/compile` | pending (stage 3), same reason |
| Definition of done (policy, format, compile, module tests, AWS-free contract tests, test marker) | `sbt check` | replay failed (toolchain), pending (stage 3). Last recorded pass: "tests reported: 3663 (succeeded 3458, failed 0, ... canceled 205 ...)", [`docs/agent-runs/phase-16/repair-07.md`](docs/agent-runs/phase-16/repair-07.md) line 81 |
| Clean build from a clean checkout (final gate) | `sbt clean check` | pending (stage 3) |
| One module's tests | `sbt services/test` (likewise `hadoop`, `entityResolution`, `sparkAnalytics`, `storage`, `rag`, `contractTests`, `sparkFixtureTests`) | pending (stage 3) |
| Package the three job JARs | `sbt packageJobs` | replay failed (toolchain), pending (stage 3) |
| Build the services image locally | `sbt dockerLocal` | pending (stage 3) |
| Package through the script (dry run, checksums keyed by Git SHA) | `bash scripts/package.sh course --artifacts jobs` | pending (stage 3, human) |
| All AWS-free repository gates | `bash scripts/check.sh` | replayed in a native WSL clone at `e3f7337` (code identical to `063eb5b`): `DONE status=FAILED failed=8 skipped=none`. Passed: AGENT-CONSTITUTION, JSON-CONFIG (9 files), HOOK-SYNTAX (6), BASH-SYNTAX (39), SCRIPTS-TESTS (636/0), EXPERIMENT-CONTRACT (153/0), EXPERIMENT-MANIFESTS (9), TERRAFORM-FMT, TERRAFORM-VALIDATE (3 roots), SECURITY-SCAN (findings printed as WARN). Failed: SHELLCHECK on 7 files under `experiments/**` (warnings SC2034, SC2115, SC2100; owner `experiment-engineer`) and SBT-CHECK (the broken WSL JDK) |

## Bounded local sample

The bounded local Hadoop pipeline runs the nine jobs with LocalJobRunner on the two DBLP slices
(journals n=5000 and journals+conf n=10000) and the 100+100 DOI enrichment subsets. It needs the
downloaded inputs under `datasets/downloads/` (fetch them with the `datasets/scripts/fetch-*.sh`
scripts) and a copy of [`infra/runs/hadoop-smoke.example.conf`](infra/runs/hadoop-smoke.example.conf)
with `LOCAL_OUTPUT_ROOT` set to an absolute Linux path outside the repository.

```bash
cp infra/runs/hadoop-smoke.example.conf ~/hadoop-smoke.conf   # edit LOCAL_OUTPUT_ROOT and LOCAL_JAVA_HOME
bash scripts/run-local-pipeline.sh --config ~/hadoop-smoke.conf --dry-run   # prints manifest, run ID and java command
bash scripts/run-local-pipeline.sh --config ~/hadoop-smoke.conf             # the bounded run
```

Replay pending (stage 3). This is local and AWS-free, but its executors are `hadoop-engineer`,
`infra-engineer`, and `experiment-engineer` ([`docs/agents.md`](docs/agents.md) section 6), so the
guard blocks `documentation-engineer` from running it. It also needs a working WSL JDK. The archived
local run with its counters is [`docs/agent-runs/phase-04/pipeline/`](docs/agent-runs/phase-04/pipeline/).

The bounded cloud sample is `scripts/run-bounded-pipeline.sh` (see the automation table).

## Terraform format, validate, and plan

Run these in a native WSL clone. Under `/mnt/c`, `terraform validate` fails with a provider-cache
symlink error. The fix is to delete `.terraform/providers` and run `terraform init -backend=false`
in a native WSL clone (known final-gate item, decided by the human).

```bash
terraform fmt -check -recursive infra/terraform
for root in infra/terraform/environments/course infra/terraform/environments/prod infra/terraform/bootstrap/state-backend; do
  terraform -chdir="$root" init -backend=false -input=false -lockfile=readonly
  terraform -chdir="$root" validate
done
bash scripts/plan.sh course --backend-config ~/scholarchain-backend-course.hcl
```

- `fmt` and `validate`: replayed on 2026-11-29 in a native WSL clone at `063eb5b`. `fmt -check`
  rc=0, and each `validate` printed `Success! The configuration is valid.` (rc=0 for all three
  roots).
- `plan.sh`: replay pending (stage 3, human). It contacts AWS, never applies, and writes the saved
  plan, `plan.sha256`, `summary.txt`, and `approval.txt` under
  `$SCHOLARCHAIN_EVIDENCE_ROOT/plan/course/`. The most recent real plan is
  `plan/course/20261128T211435Z-661cccc9b342`:
  `DONE status=PLANNED environment=course ... add=2 change=6 destroy=0 replace=4 import=0 stateful=0 ...
  plan_sha256=4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1
  git_sha=661cccc9b342e799eee067b9374d6624077fd973 dirty=0 applied=no`. It was approved in
  [`docs/agent-runs/phase-15/human-gate.md`](docs/agent-runs/phase-15/human-gate.md) line 170.

## Source-controlled automation

Executors and permissions are fixed in [`docs/agents.md`](docs/agents.md) section 6. Usage and exit
codes come from each script's header (`bash scripts/<script>.sh --help`) and
[`scripts/README.md`](scripts/README.md). Every AWS-touching script also needs the common names
`AWS_PROFILE`, `SCHOLARCHAIN_EXPECTED_ACCOUNT_ID`, and `SCHOLARCHAIN_EVIDENCE_ROOT` unless noted.

| Script | Command (dry run by default where it can change anything) | Additional variables | Executors | Replay status |
|---|---|---|---|---|
| `check.sh` | `bash scripts/check.sh [--skip-sbt] [--strict]` | none (AWS-free) | infra, deploy, test, documentation engineers | replayed, see [Build](#build-format-test-and-package) |
| `package.sh` | `bash scripts/package.sh course --artifacts jobs`; image: `bash scripts/package.sh course --artifacts image --outputs <outputs.json> --execute` | `SCHOLARCHAIN_AWS_REGION` | deploy-engineer, infra-engineer | pending (stage 3). Latest real: jobs `package/course/20261128T214018Z-872dcecdb9fe` (`DONE status=BUILT artifacts=jobs jars=3`), image `package/course/20261128T213047Z-661cccc9b342` (`DONE status=PUSHED ... digest=sha256:536095e5...`) |
| `plan.sh` | `bash scripts/plan.sh course --backend-config <file>` | `TF_VAR_*` as in `infra/terraform/README.md` | infra-engineer (and the human) | pending (stage 3) |
| `deploy.sh` | `bash scripts/deploy.sh course --plan-dir <plan evidence dir> --approved-plan-sha256 <hex> --human-gate docs/agent-runs/phase-NN/human-gate.md --backend-config <file>` | deployment profile | deploy-engineer | not rerun (human decision). See [Deployment](#deployment-and-smoke-test) |
| `smoke-test.sh` | `bash scripts/smoke-test.sh course --outputs <deploy evidence>/outputs.json` | `SCHOLARCHAIN_SMOKE_SECRET_PROFILE` (optional), `SCHOLARCHAIN_AWS_REGION` | deploy-engineer, incident-responder | not rerun (human decision) |
| `rollback.sh` | `bash scripts/rollback.sh course --outputs <outputs.json> --list`, then `--target <family>:<revision> --confirm-environment course` | `SCHOLARCHAIN_AWS_REGION` | deploy-engineer, incident-responder | **never executed**: no rollback evidence exists |
| `run-bounded-pipeline.sh` | `bash scripts/run-bounded-pipeline.sh --config infra/runs/exp-a-hadoop.course.conf --pipeline hadoop`; then `--execute --approved-config-sha256 <hex> --approved-resolved-sha256 <hex> --cluster-id j-...` | the `env:` names in the config | deploy-engineer | pending (stage 3, dry run) |
| `run-local-pipeline.sh` | `bash scripts/run-local-pipeline.sh --config <file> --dry-run` | none (local) | hadoop, infra, experiment engineers | pending (stage 3) |
| `run-experiment.sh` | `bash scripts/run-experiment.sh --manifest experiments/<id>/manifest.json --phase NN` | the variables the manifest names | experiment-engineer | pending (stage 3, dry run). Pipeline kinds are refused and run through `run-bounded-pipeline.sh` |
| `archive-evidence.sh` | `bash scripts/archive-evidence.sh --gather --env course --label <label> [sources...]` | `AWS_REGION` for metrics and upload | deploy-engineer, experiment-engineer | not rerun (human decision). Latest real archive: `archive/course/20261128T225308Z-exp-a-a4-p15.tar.gz`, sha256 `4f9730bfadbd2059d7e9f122d16ebcaafa4848d49ad9b85d0233af2dd5546d72` |
| `wsl-sync.sh` | `bash scripts/wsl-sync.sh --dry-run` | `SCHOLARCHAIN_WSL_*` | hadoop, infra, spark, test engineers | not replayed (not an executor) |
| `run-embedding-ingestion.sh` | see its header | the `SCHOLARCHAIN_*` names in its header | human only (deny for agents) | not replayed (human only) |
| `cleanup.sh` | see [Cleanup](#cleanup) | `AWS_REGION` | human only (deny for agents) | pending (stage 3, plan-only rehearsal) |

The regression suite for the script libraries, `bash scripts/tests/run-tests.sh`, was replayed:
`DONE status=PASSED passed=636 failed=0`. `bash -n` on the 18 files in `scripts/*.sh` and
`scripts/lib/*.sh` reported 0 failures.

## Deployment and smoke test

The order is check, package, plan, human approval, deploy, smoke test, then archive
([`scripts/README.md`](scripts/README.md) "Order of a deployment"). `docs/runbook.md` has the
operational detail. By human decision, `deploy.sh`, `smoke-test.sh`, `rollback.sh`, and
`archive-evidence.sh` are documented against their most recent real evidence and are not rerun in
this phase.

```bash
bash scripts/package.sh course --artifacts jobs
bash scripts/plan.sh course --backend-config ~/scholarchain-backend-course.hcl
#   human: review the plan, commit the PLAN-APPROVED line into docs/agent-runs/phase-NN/human-gate.md
bash scripts/deploy.sh course --plan-dir "$SCHOLARCHAIN_EVIDENCE_ROOT/plan/course/<dir>" \
  --approved-plan-sha256 <hex> --human-gate docs/agent-runs/phase-NN/human-gate.md \
  --backend-config ~/scholarchain-backend-course.hcl
bash scripts/package.sh course --artifacts image --outputs "$SCHOLARCHAIN_EVIDENCE_ROOT/deploy/course/<dir>/outputs.json" --execute
bash scripts/smoke-test.sh course --outputs "$SCHOLARCHAIN_EVIDENCE_ROOT/deploy/course/<dir>/outputs.json"
```

Most recent real evidence (under `$SCHOLARCHAIN_EVIDENCE_ROOT`, outside Git):

| Step | Evidence directory | Date (UTC) | Final line (account and host names omitted) |
|---|---|---|---|
| deploy (latest) | `deploy/course/20261128T214530Z-872dcecdb9fe` | 2026-11-28 | `DONE status=DEPLOYED environment=course git_sha=661cccc9b342e799eee067b9374d6624077fd973 plan_sha256=4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1 ... digest=sha256:536095e5eda1db3a12d04ffd33d0849ef1932113eaf8c0808684ad994392d5ad revisions=scholarchain-course-api:19,scholarchain-course-ingestion:19,scholarchain-course-loader:19 api_service=none` |
| deploy (phase 14 close) | `deploy/course/20261119T045008Z-546464eb861c` | 2026-11-19 | `DONE status=DEPLOYED ... git_sha=8eb047fc4a978e39a7bf6902736b61d8c3475e20 plan_sha256=442c4bd5dc9f52849903e4c36c29695d2a3addb98dc6fa9bde6665bb4731843f ... revisions=...:5 api_service=none` |
| smoke test (latest) | `smoke/course/20261119T045216Z-84991e1404f3` | 2026-11-19 | `DONE status=PASSED environment=course failures=0 aws_mutations=0` |
| smoke test | `smoke/course/20261119T020146Z-8921eafcb159` | 2026-11-19 | `DONE status=PASSED environment=course failures=0 aws_mutations=0` |

The latest smoke run checked identity, 12 DynamoDB tables ACTIVE with the expected keys, 5 S3 Vectors
indexes (1024, cosine, float32), 3 Step Functions state machines and an empty DLQ, and 3 ECS task
families on the deployed image. It skipped Neptune ("Neptune is disabled in course
(neptune.enabled = false); check skipped") and every HTTP check ("api service not enabled; HTTP
checks skipped"). Of the 25 deploy attempts between 2026-11-17 and 2026-11-28, the failed and refused
ones are kept as evidence. Phase 14 records the three apply blockers and their repairs
([`docs/agent-runs/phase-14/human-gate.md`](docs/agent-runs/phase-14/human-gate.md)). No smoke test
was run after the deployments from 2026-11-20 onward, and `rollback.sh` has never been executed.

## API query examples

**The deployed endpoint is not enabled.** The course environment has never served HTTP traffic
(`api_service_enabled = false`). The `curl` commands below show the form of a request against an
enabled deployment. **They have not been run**, and no output is claimed for them. The route
reference is [`docs/api-reference.md`](docs/api-reference.md).

```bash
API=https://<alb-dns-name>          # from outputs.json once api_service_enabled = true
HDR=$(mktemp); chmod 600 "$HDR"     # the key goes in a header file, never on the command line
printf 'X-Api-Key: %s\n' "<value read from Secrets Manager>" > "$HDR"
curl -sS "$API/healthz"
curl -sS "$API/readyz"
curl -sS -H @"$HDR" -H 'Content-Type: application/json' -H "Idempotency-Key: demo-$(date -u +%Y%m%dT%H%M%SZ)" \
  --data '{"question":"Who are the most frequent coauthors in the collaboration graph?","mode":"SYNC","constraints":{"timeoutMillis":20000}}' \
  "$API/v1/query"
curl -sS -H @"$HDR" "$API/v1/evidence/<evidenceId from a claim>"
curl -sS -H @"$HDR" "$API/v1/explain/<queryId>"
curl -sS -H @"$HDR" "$API/v1/graph/nodes/<researcher-identity:v1:...>/neighbors?depth=1&limit=20"
rm -f "$HDR"
```

The question and the 20000 ms timeout are the defaults of `scripts/smoke-test.sh` (lines 58-59).

**Replayable fixture path.** The phase 14 smoke test skipped its HTTP checks, so the request shapes
it sends are verified locally by `HttpIdempotencySmokeContractSpec`. That suite serves the API over
a real loopback HTTP server and sends the exact smoke-test requests: health, readiness, 401 without
a key, 400 on an unknown field, the SYNC query, and the Idempotency-Key replay with
`Idempotent-Replayed: true`. `ContractExamplesSpec` checks every JSON example under
`modules/services/src/test/resources/scholarchain/services/api/examples/` against live responses.

```bash
sbt "contractTests/testOnly scholarchain.tests.runtime.HttpIdempotencySmokeContractSpec" \
    "services/testOnly scholarchain.services.api.ContractExamplesSpec"
```

Replay failed in this stage (sbt toolchain), pending (stage 3). The archived JUnit reports of the G7
reproducibility run show `HttpIdempotencySmokeContractSpec` with 7 tests and 0 failures, and
`ContractExamplesSpec` with 6 tests and 0 failures. They are under
`experiments/eval-reproducibility/runs/eval-reproducibility.20261124T155002Z.f1d73ee1ccb9/raw/results/sbt-test-reports/`,
and their links are in [`docs/api-reference.md`](docs/api-reference.md) section 11.

## Experiment reproduction

The contract is in [`experiments/README.md`](experiments/README.md). Approvals are the
`EXPERIMENT-APPROVED` lines in the phase 15 and 16 human gates. Results: Experiments A and B in
[`experiments/phase-15-results.md`](experiments/phase-15-results.md), the evaluations G1 to G7 in
[`reports/phase-16-results.md`](reports/phase-16-results.md), and the write-up in
[`docs/evaluation.md`](docs/evaluation.md).

| Experiment | Reproduce | Replay status |
|---|---|---|
| A pipeline baseline (Hadoop and Spark on EMR) | cloud: `bash scripts/run-bounded-pipeline.sh --config infra/runs/exp-a-hadoop.course.conf --pipeline hadoop`, likewise `exp-a-spark.course.conf --pipeline spark`, then `archive-evidence.sh`, `experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh`, and `derive.py`; local: Exercise 1 | cloud: pending (stage 3, dry run). Local derive: replayed, byte-identical for 4 of 4 runs |
| B Hadoop burst (scale-out and scale-in) | cloud: `bash scripts/run-bounded-pipeline.sh --config infra/runs/exp-b-hadoop.course.conf --pipeline hadoop`; local: `python3 -I experiments/exp-b-hadoop-burst/tools/derive.py --run-dir experiments/exp-b-hadoop-burst/runs/<runId>` | cloud: pending (stage 3). Local derive: replayed, 2 of 2, tree unchanged |
| C, D, E, F | **not run**. No manifests exist. Reasons in `experiments/phase-15-results.md` section 5 | n/a |
| G1, G2, G5, G6, G7 local evaluations | `bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16 [--execute]` | G5 replayed (Exercise 2). The others are pending (stage 3) |
| G3 retrieval, G4 answer quality | **not evaluated** (manifests of kind `not-evaluated`; the runner refuses them at `KIND`) | n/a |
| Contract and runner self-tests | `bash experiments/_contract/tests/run-tests.sh`; `bash experiments/_eval/tests/test-run.sh` | replayed: `DONE status=PASSED passed=153 failed=0`; `DONE status=PASSED passed=45 failed=0` |

## Final report and video

- Final report: [`reports/final-report.md`](reports/final-report.md) (written in parallel in this
  stage).
- Demonstration video: `VIDEO-LINK-TO-BE-ADDED-BY-THE-HUMAN` (placeholder). Script:
  [`docs/demo-script.md`](docs/demo-script.md).
- Other documents: [`docs/threat-model.md`](docs/threat-model.md),
  [`docs/service-limits.md`](docs/service-limits.md), and [`docs/runbook.md`](docs/runbook.md).

## Cleanup

Cleanup is human-only. The guard denies `scripts/cleanup.sh` to every agent. The final teardown of
the course environment is planned for **after grading**. In this phase it is rehearsed only in its
plan-only form.

```bash
# 1. Plan-only rehearsal (no --execute: inventories and writes a checksummed destroy plan, deletes nothing)
bash scripts/cleanup.sh --terraform-env course --backend-config ~/scholarchain-backend-course.hcl
# 2. After grading: set cleanup_mode = true in course.tfvars, then plan.sh, approval, deploy.sh
# 3. Then the destroy, with the preserved evidence archive from archive-evidence.sh
bash scripts/cleanup.sh --terraform-env course --backend-config ~/scholarchain-backend-course.hcl \
  --execute --plan-dir <dry-run evidence dir> --approved-destroy-plan-sha256 <hex> \
  --account <12 digits> --region us-east-1 --preserved-evidence-archive <archive.tar.gz>
```

Replay status: step 1 is pending (stage 3, human). Steps 2 and 3 are not run (after grading).

Earlier cleanup evidence: the phase 8 leftovers were removed with the phase 8 mode
(`bash scripts/cleanup.sh --config <file>`). The run went through two dry runs and one refused
execute, then `cleanup/execute-20261117T033727Z` printed `DONE mode=execute status=COMPLETE
actions=11 deletedObjects=25597 abortedUploads=0 abortNoSuchUpload=0 stillPresent=0`, after a
RunLedger table backup, with `pre-inventory.txt` and `post-inventory.txt` in the same directory
([`docs/agent-runs/phase-14/human-gate.md`](docs/agent-runs/phase-14/human-gate.md)).

## Known limitations

- **No deployed API and no cloud Neptune.** `api_service_enabled = false` and
  `neptune.enabled = false` in the course environment. Neptune loading and the HTTP API have been
  tested only against fakes and a loopback server. No end-to-end query has been answered in AWS.
- **The phase 8 S3 Vectors data no longer exists.** The 25,091 vectors were deleted on 2026-11-17.
  The Terraform-managed indexes exist, and no later ingestion into them is recorded.
- **Evaluations not done:** G3 retrieval and G4 answer quality (kind `not-evaluated`). The G7
  reproducibility record is FAILED on one timing assertion. The other G7 steps passed (rederive 4 of
  4, ER replay with 0 differences, Hadoop replay 51 of 51), and the assertion was gated in
  `4d01941` (`docs/agent-runs/phase-16/human-gate.md`).
- **Experiments:** C to F were not run, and `load-tests/` is empty. Experiment B ran the Hadoop arm
  only, so there is no Spark burst. Each run is n=1, so no variance is reported. Costs are
  estimates, not billed amounts (`experiments/phase-15-results.md` section 6).
- **Spark on EMR** needed four attempts. Attempts one to three failed, and attempts two and three
  failed on an analyzer error in Amazon's Spark 3.5.0-amzn-0 that does not reproduce on Apache
  Spark. Attempt four completed after the FreshJoins change in `9c1424d`
  (`docs/agent-runs/phase-16/human-gate.md`).
- **Optional components not implemented:** OpenSearch and CI workflows. There is no SQS embedding
  queue. Embeddings use a manifest-driven queue, by phase 8 human decision.
- **Datasets:** the OpenAlex, ORCID, and Crossref licenses are `UNVERIFIED`, and the ORCID sample is
  synthetic (`datasets/dataset-manifest.yaml`).
- **Error model:** `403 FORBIDDEN` is defined but never returned (one API key, no roles). The
  request schema accepts only `constraints.timeoutMillis` (see `docs/api-reference.md` section 4).
- **Final-gate items (known):**
  - `terraform validate` under `/mnt/c` fails with a provider-cache symlink error. Fix: delete
    `.terraform/providers` and run `terraform init -backend=false` in a native WSL clone. In a
    native clone it passed on 2026-11-29.
  - The full `bash scripts/check.sh` with `sbt check` needs a native WSL clone with 16 GB of swap.
    The final gate uses `~/scholarchain-final`, which did not exist yet on 2026-11-29.
- **Toolchain state found on 2026-11-29 (manual action):**
  - The WSL JDK `/usr/lib/jvm/java-17-amazon-corretto` has a corrupt `lib/jvm.cfg`: `java -version`
    prints `Error: missing 'y2..' JVM`. Any WSL sbt run fails until the JDK is reinstalled.
  - The Windows sbt fails to load the project with
    `java.lang.NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$`, which looks
    like a damaged sbt or coursier cache.
  - `scripts/check.sh` also fails SHELLCHECK on 7 files under `experiments/**` (owner
    `experiment-engineer`).
- **Release, tag, and video** are not done yet (`releases/` is empty, no Git tag).
- **EMR toggle:** `course.tfvars` at HEAD still has `emr.cluster_enabled = true` (line 114). Whether
  a cluster is running was not checked, because this stage makes no AWS calls.

## Deliverable index

Status and evidence locations for every item are in [`docs/deliverables.md`](docs/deliverables.md).

| ID | Deliverable | Main location | Status |
|---|---|---|---|
| D01 | Private Git repository | this repository (history from `74a795f`, 2026-10-18) | partial: no tag yet |
| D02 | Agentic constitution | [`CLAUDE.md`](CLAUDE.md), [`docs/agents.md`](docs/agents.md), [`.claude/`](.claude/), [`.mcp.json`](.mcp.json), [`docs/agent-runs/version-record.txt`](docs/agent-runs/version-record.txt) | partial: version record incomplete |
| D03 | Agent run evidence | [`docs/agent-runs/`](docs/agent-runs/) phases 00 to 16 | partial: phase 17 in progress |
| D04 | Deterministic build | [`build.sbt`](build.sbt), [`project/`](project/), [`.scalafmt.conf`](.scalafmt.conf) | complete (replay pending) |
| D05 | Dataset package | [`datasets/`](datasets/) | partial: three licenses unverified |
| D06 | Hadoop package | [`modules/hadoop/`](modules/hadoop/) | complete |
| D07 | Entity-resolution package | [`modules/entity-resolution/`](modules/entity-resolution/), [`experiments/eval-er-gold/`](experiments/eval-er-gold/) | complete |
| D08 | Spark package | [`modules/spark/`](modules/spark/), [`tests/spark-fixtures/`](tests/spark-fixtures/) | complete |
| D09 | Storage package | [`modules/storage/`](modules/storage/) | partial: no OpenSearch, no cloud Neptune load |
| D10 | Runtime collaboration-analysis package | [`modules/rag/`](modules/rag/), [`prompts/`](prompts/) | complete |
| D11 | Microservices package | [`modules/services/`](modules/services/), [`docs/api-reference.md`](docs/api-reference.md) | complete (not deployed) |
| D12 | Terraform package | [`infra/terraform/`](infra/terraform/) | complete |
| D13 | Reproducibility automation | [`scripts/`](scripts/) | partial: no CI, rollback never run |
| D14 | Deployment package | evidence root `deploy/`, `smoke/`; [`releases/`](releases/) | partial: no release manifest |
| D15 | Experiment package | [`experiments/`](experiments/) | partial: C to F not run |
| D16 | Evaluation package | [`experiments/eval-*`](experiments/), [`reports/phase-16-results.md`](reports/phase-16-results.md) | partial: G3, G4 not evaluated |
| D17 | Documentation package | this README, [`docs/`](docs/) | partial: in progress |
| D18 | Final report | [`reports/final-report.md`](reports/final-report.md) | partial: draft, not yet reviewed |
| D19 | Demonstration video | placeholder above | not done |
| D20 | Cleanup evidence | evidence root `cleanup/` | partial: final teardown after grading |

## Command replay record

All replays ran on 2026-11-29 (UTC). Main checkout: `C:\Users\majee\scholarchain-cloud` at
`063eb5b`. Throwaway clones were used so that no tracked file changed: a native WSL clone at
`e3f7337` for `check.sh` (it differs from `063eb5b` only under `docs/agent-runs/**`), a native WSL
clone at `063eb5b` for Terraform, datasets, and experiments, and a Windows clone at `063eb5b` for
sbt.

| Command | Where | Local or AWS | Result |
|---|---|---|---|
| `bash .claude/hooks/validate-agent-files.sh` | main checkout, WSL | local | replayed: `RESULT: PASS - 267 passed, 0 failed, 0 warnings`, exit 0 |
| guard probe (`guard-dangerous.sh` with a destroy payload, then a safe payload) | main checkout, WSL | local | replayed: `BLOCKED ... [TF-APPLY-DESTROY]`, exit 2; safe payload exit 0 |
| `bash scripts/check.sh` | WSL clone | local | replayed: `DONE status=FAILED failed=8 skipped=none` (7 SHELLCHECK files and SBT-CHECK failed; the other gates passed). Wall time 6 min 30 s |
| `terraform fmt -check -recursive infra/terraform` | WSL clone | local | replayed: rc=0 |
| `terraform -chdir=<root> init -backend=false` and `validate` (3 roots) | WSL clone | local (provider download, no AWS) | replayed: `Success! The configuration is valid.` x3 |
| `bash scripts/tests/run-tests.sh` | WSL clone | local | replayed: `DONE status=PASSED passed=636 failed=0` |
| `bash -n` on `scripts/*.sh scripts/lib/*.sh` | WSL clone | local | replayed: 18 files, 0 failed |
| `bash experiments/_contract/tests/run-tests.sh` | WSL clone | local | replayed: `DONE status=PASSED passed=153 failed=0` |
| `bash experiments/_eval/tests/test-run.sh` | WSL clone | local | replayed: `DONE status=PASSED passed=45 failed=0` |
| `bash datasets/scripts/validate-manifest.sh` | WSL clone | local | replayed: `246 checks, 0 failed`, rc=0 |
| `derive.py` for Experiment A (4 runs) and B (2 runs) | WSL clone | local | replayed: all `DONE status=DERIVED`, derived files byte-identical, tree unchanged |
| `experiments/_eval/run.sh` G5 dry run and `--execute` | WSL clone | local (reads the evidence root) | replayed: `DONE status=PASSED`, results byte-identical to `eval-perf-elasticity.20261129T005220Z.1131c9b7266a` |
| `sbt -batch check`, `sbt -batch fmt`, `sbt -batch packageJobs` | Windows clone | local | **replay failed**: project load error `NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$` (rc=1 each; `fmt` changed 0 files). `sbt -batch projects` in the main checkout failed the same way |
| `sbt Test/compile`, `sbt clean check`, module `test`/`testOnly`, `sbt dockerLocal` | n/a | local | pending (stage 3) |
| `bash scripts/run-local-pipeline.sh --config <file> --dry-run` | n/a | local | pending (stage 3): not an allowed executor |
| `bash scripts/plan.sh course --backend-config <file>` | n/a | AWS | pending (stage 3, human) |
| `bash scripts/package.sh course --artifacts jobs` (dry run) | n/a | local build, AWS for push | pending (stage 3, human) |
| `bash scripts/run-bounded-pipeline.sh --config <file> --pipeline hadoop` (dry run) | n/a | AWS (read-only prechecks) | pending (stage 3, human) |
| `bash scripts/run-experiment.sh --manifest <file> --phase NN` (dry run) | n/a | AWS (read-only prechecks) | pending (stage 3, human) |
| `deploy.sh`, `smoke-test.sh`, `rollback.sh`, `archive-evidence.sh` | n/a | AWS | not rerun by human decision; documented from the evidence above (`rollback.sh` has no evidence) |
| `bash scripts/cleanup.sh --terraform-env course --backend-config <file>` (plan only) | n/a | AWS (read-only) | pending (stage 3, human only) |
| `claude`, `/agents`, `/hooks`, `claude mcp list` | n/a | local (MCP servers reach GitHub and AWS read-only) | pending (stage 3, human, interactive). `claude --version` replayed: `2.1.332 (Claude Code)` |
| `curl` API examples | n/a | AWS | not run: no deployed endpoint |
