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
| Demonstration video | recorded after stage 4 by the human from [`docs/demo-script.md`](docs/demo-script.md); no link yet (`https://drive.google.com/file/d/1woxgkQ72SD4xJYJAuYv9pUytaJb659MZ/view?usp=sharing`) |
| Deliverable index | [`docs/deliverables.md`](docs/deliverables.md) |

This README was written by `documentation-engineer` under work order WO-17-DOC-A (phase 17,
stage 2) on 2026-11-29, at commit `063eb5b`. Every command below has a replay status: **replayed**
(the output quoted was observed on 2026-11-29), **replay failed** (it was run and failed, with the
reason), or **replay pending (stage 3)** (not run in this stage, because it touches AWS, because the
fence forbids this agent from running it, or because the local toolchain failed). The full record
is in [Command replay record](#command-replay-record).

Updated in phase 17 stage 3 (2026-11-28, from HEAD `e6f66a1`) with the human's stage 2 decisions:
the dataset license findings, the smoke-test gap coverage, the final infrastructure state with the
NAT cost, the video-only demonstration, repository access, and the version record addendum. The
replay record dates its runs in UTC (2026-11-29). The stage 3 dates are local time (UTC-6), so
2026-11-28 local overlaps 2026-11-29 UTC.

Updated again in phase 17 stage 3 (2026-11-28) with the human's follow-up decisions 2 to 5:
evaluations are replayed at each manifest's pinned commit, not at HEAD; the ORCID records came from
the public API under its non-commercial terms; Crossref abstracts are a known limitation; and the
three dataset licenses were confirmed by the human. The same update adds the orchestrator's stage 3
replays, run in the WSL clean clone `~/scholarchain-final` at `e6f66a1`. They are listed in
[Stage 3 replays](#stage-3-replays-orchestrator-2026-11-28).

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
  the optional OpenSearch tier, Experiments C to F, the release manifest (`releases/` is empty),
  and the video.
- **CI final gate passed (human-reported):** the workflow `.github/workflows/final-gate.yml`
  passed on the first attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run
  <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>. The source is the
  human's report of the CI run (`docs/agent-runs/phase-17/human-gate.md`, "Final gate CI result").
  The repository is private, so the orchestrator did not read the run independently, and the job
  log is not archived in the repository. This is the clean-checkout result of the final gate. See
  [Build](#build-format-test-and-package).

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

1. **Clone and check out the submitted tag.** On Windows, first run
   `git config --global core.longpaths true` (a prerequisite, see
   [Required local software](#required-local-software)). Then
   `git -c core.longpaths=true clone <repository URL> scholarchain-cloud && cd scholarchain-cloud`.
   Then run `git checkout <submitted tag>`. No tag exists yet, so replay pending (stage 3): the
   human tags the final commit. Raw evidence paths under `experiments/*/runs/*/raw/hadoop/reports/...`
   exceed the Windows 260-character path limit; without long paths the checkout fails and
   `git status` then shows false ` D` (deleted) lines for those files. Run the bash tooling in a
   native WSL clone, for example `~/scholarchain-final`, not under `/mnt/c`.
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
   (stage 3, human, interactive). MCP prerequisites as observed in stage 3 (2026-11-28): `uv` and
   `uvx` are not installed, so the two awslabs MCP servers (`aws-api`, `aws-docs`) cannot start
   until `uv` is installed. The `terraform` MCP server also failed to connect in the stage 3
   session. A grader who needs the MCP servers installs `uv` and Docker first.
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
   `sbt check`. Its replay failed on 2026-11-29 for toolchain reasons; `sbt -batch clean check`
   then passed in the stage 3 clean clone on 2026-11-28 (see [Build](#build-format-test-and-package)).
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

**Replay each evaluation at its manifest's pinned commit, not at HEAD** (human decision,
2026-11-28). The runner calls `experiments/_contract/validate-experiment-manifest.sh --check-repo`,
whose stage 30 refuses when HEAD differs from the manifest's `code.commitSha` outside
`experiments/**`, `docs/agent-runs/**` and `releases/**`, or changes `experiments/_contract/**`
at all (validator header, lines 34-36). The phase 17 documentation commit `e6f66a1` changes
`README.md`, `docs/**` and `reports/**`, so at HEAD every phase 16 evaluation dry run is refused with
code 30 (observed in stage 3). The manifests stay pinned where they are (they are not re-pinned).
Instead, check out the **last compatible commit**: the latest commit `C` after the pin for which
`git diff --no-renames --name-only <pin> C` lists nothing outside those three trees and nothing
under `experiments/_contract/`. In a throwaway clone:

```bash
ID=eval-perf-elasticity
PIN=$(jq -r .code.commitSha experiments/$ID/manifest.json)
LAST=$PIN
for C in $(git rev-list --reverse --ancestry-path "$PIN"..HEAD); do
  D=$(git diff --no-renames --name-only "$PIN" "$C")
  if [ -z "$(printf '%s\n' "$D" | grep -v '^$' | grep -Ev '^(experiments|docs/agent-runs|releases)/')" ] &&
     [ -z "$(printf '%s\n' "$D" | grep '^experiments/_contract/')" ]; then LAST=$C; fi
done
git -c core.longpaths=true checkout --detach "$LAST"
```

Replayed by documentation-engineer on 2026-11-28 (git only, in the main checkout at `e6f66a1`):

| Manifest | Pin (`code.commitSha`) | Last compatible commit |
|---|---|---|
| `eval-er-gold` | `11874a9` | `fc441b4` |
| `eval-factory-metrics` | `9565ab2` | `fc441b4` |
| `eval-graph-correctness` | `90b4771` | `fc441b4` |
| `eval-reproducibility` | `11874a9` | `fc441b4` |
| `eval-perf-elasticity` | `5d6c099` | `063eb5b` (the stage 3 replay used `e3f7337`, which is also compatible) |
| `eval-retrieval`, `eval-answer-quality` | `aab4832` | `d0b570f` (irrelevant: kind `not-evaluated`) |

The stage 3 results at those commits are in [Experiment reproduction](#experiment-reproduction).
Then run the evaluation:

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
throwaway clone and is not committed. `063eb5b` differs from the G5 pin `5d6c099` only under
`experiments/**` and `docs/agent-runs/**`, so stage 30 accepted it. In stage 3 the orchestrator
reran the dry run at `e3f7337` with `SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence` and
`SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local`: `DONE status=PASSED`.

**Exercise 3: replay a small phase on a branch.** On a branch, open a fresh session and paste
[`docs/agent-runs/phase-16/prompt.md`](docs/agent-runs/phase-16/prompt.md) or a single repair work
order, such as the count.py masking fix recorded in the phase 16 gate. Run `sbt check` and compare
the report with the archived `repair-NN.md`. Replay pending (stage 3): it needs an interactive
session and a working sbt.

## Required local software

Pinned versions come from [`project/Versions.scala`](project/Versions.scala), `scripts/README.md`,
and the lock files. "Observed" is what the author's machine printed on 2026-11-29. The recorded
values are in [`docs/agent-runs/version-record.txt`](docs/agent-runs/version-record.txt): the
2026-11-02 record, plus a 2026-11-28 addendum with the Terraform, AWS CLI, Docker, uv, and WSL JDK
lines. The Terraform, AWS CLI, and Docker values below match that addendum.

| Tool | Pinned or required | Observed 2026-11-29 |
|---|---|---|
| Claude Code | recorded 2.1.316 | 2.1.332 (Windows) |
| JDK | bytecode target 17 (`javaRelease`); runtime image `eclipse-temurin:21.0.8_9-jre-noble` | Windows: Java 21.0.8. WSL: Amazon Corretto 17, **broken** on 2026-11-29 (corrupt `jvm.cfg`, see limitations); the version record addendum lists Corretto 17.0.21.1, "reinstalled by the human 2026-11-28" |
| sbt | 1.11.7 (`project/build.properties`) | launcher 2.0.11 |
| Scala | 3.3.6, and 2.12.18 for `sparkAnalytics` and the second `core` build | from the ledger |
| scalafmt | 3.9.4 | from the ledger |
| Hadoop, Spark (Provided) | Hadoop 3.4.1, Spark 3.5.6 (EMR 7.0.0 runs Spark 3.5.0-amzn-0) | from the ledger |
| AWS SDK for Java v2 | 2.57.11 | from the ledger |
| WSL 2 Ubuntu | 22.04 or later (every script runs in Linux or WSL) | kernel 6.18.58.1-microsoft-standard-WSL2 |
| bash | 4.4 or later | 5.1.16 |
| git | any recent; on Windows, `git config --global core.longpaths true` before `git clone` (see below) | 2.47.1.windows.1 (Windows), 2.34.1 (WSL) |
| jq | 1.6 or later | 1.6 |
| python3 | 3.10 or later | 3.10.12 (WSL), 3.13.5 (Windows) |
| Terraform | 1.17.x; provider `hashicorp/aws` 6.73.0 from the lock files | 1.17.2 |
| AWS CLI | v2 | 2.40.1 |
| Docker | 24 or later | 29.10.0 |
| shellcheck | 0.8 or later (optional) | 0.8.0 |
| tfsec | 1.28.x (optional) | 1.28.14 |
| curl | 7.55 or later | present |
| uv (`uvx`) | needed for the aws-api and aws-docs MCP servers | **not installed** in WSL or Windows (version record addendum; still not installed in stage 3, 2026-11-28) |
| Node.js | none required | v24.15.0 (version record) |

WSL should have at least 16 GB of swap for the full `sbt check` (the author's WSL showed 16 GB swap
and about 8 GB of RAM on 2026-11-29).

**Windows prerequisite: long paths (human decision, 2026-11-29).** Before cloning on Windows, run:

```bash
git config --global core.longpaths true
```

The raw evidence paths under `experiments/*/runs/*/raw/hadoop/reports/...` exceed the Windows
260-character path limit. Without this setting a Windows clone fails checkout on those run
directories, and `git status` then lists them as false ` D` (deleted) lines although nothing was
deleted in the repository. A WSL or Linux clone does not need the setting.

MCP server prerequisites (from [`docs/agents.md`](docs/agents.md) section 7): `uvx` for `aws-api`
and `aws-docs`, Docker for `terraform`, and network access to GitHub for `github`. In the stage 3
session (2026-11-28) `uv` was not installed, so `aws-api` and `aws-docs` could not start, and the
`terraform` MCP server failed to connect.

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
| Format check only | `sbt scalafmtSbtCheck scalafmtCheckAll` | not run on its own; both run inside the stage 3 `sbt -batch clean check`, which passed (the `check` alias, `build.sbt` line 374) |
| Compile everything, tests included | `sbt Test/compile` | not run on its own; runs inside the stage 3 `sbt -batch clean check`, which passed |
| Definition of done (policy, format, compile, module tests, AWS-free contract tests, test marker) | `sbt check` | Windows replay failed on 2026-11-29 (toolchain). Passed as `sbt -batch clean check` in stage 3 (next row). Earlier recorded pass, on Windows: "tests reported: 3663 (succeeded 3458, failed 0, ... canceled 205 ...)", [`docs/agent-runs/phase-16/repair-07.md`](docs/agent-runs/phase-16/repair-07.md) line 81; the 205 cancellations were Hadoop and Spark runtime tests that cancel on Windows |
| Clean build from a clean checkout (final gate) | `sbt -batch clean check` | **passed in stage 3** (orchestrator, 2026-11-28, WSL clean clone `~/scholarchain-final` at `e6f66a1`): rc=0, `[success]` with total time 1164 s, 10 test blocks, 3662 succeeded, 0 failed, 1 canceled, no `[error]` lines, wall time 27 min 18 s |
| One module's tests | `sbt services/test` (likewise `hadoop`, `entityResolution`, `sparkAnalytics`, `storage`, `rag`, `contractTests`, `sparkFixtureTests`) | not run on their own; every module's tests run inside the stage 3 `sbt -batch clean check`. The six API fixture suites were run on their own in stage 3 (see [Deployment and smoke test](#deployment-and-smoke-test)) |
| Package the three job JARs | `sbt packageJobs` | replay failed (toolchain), pending (stage 3) |
| Build the services image locally | `sbt dockerLocal` | pending (stage 3) |
| Package through the script (dry run, checksums keyed by Git SHA) | `bash scripts/package.sh course --artifacts jobs` | pending (stage 3, human) |
| All AWS-free repository gates | `bash scripts/check.sh` | **Full `check.sh` result: not obtained** (this is the one place that records it; it is not claimed as passed). The clean-checkout result is the CI final gate (next row), which passed at `5f29c6d`. (3) On 2026-11-28/29 the full `bash scripts/check.sh` at `91137e7` in the WSL clean clone failed 11 gates because of silent on-disk corruption, not code: 5 of the 2001 clone files (`experiments/README.md`, `experiments/_contract/lib/manifest-rules.jq`, `run-record-rules.jq`, `schema-subset.jq`, and `experiments/_contract/examples/query-load.pending.json`) no longer matched their git blobs, although they had passed at the earlier `--skip-sbt` run; the sbt launcher's cached jars failed with `NoClassDefFoundError: sbt/internal/util/Terminal$` after an earlier passing `sbt clean check`; and on the Windows disk one git object (commit `9749e5b8`) became corrupt after a clean clone had copied it intact. The 5 evidence-archive digests and the 6 local `SHA256SUMS` files verified. The hardware question is unresolved (human-reported, 2026-11-29): two scheduled memory-test runs logged no result, and the second ended in a shutdown; chkdsk C: is clean; the SSD reports healthy. Protections in place: the repository is verified on origin, `git fsck` runs before every push, and the final gate runs in CI on a GitHub-hosted runner. These facts were observed by the orchestrator on 2026-11-28/29 with read-only commands (`git hash-object` over every tracked file against the index in `~/scholarchain-final`, `git fsck` on the Windows repository, `sha256sum -c` on the archives and `SHA256SUMS` files); logs not archived in the repository. Earlier history: (1) replayed in a native WSL clone at `e3f7337` (code identical to `063eb5b`) on 2026-11-29: `DONE status=FAILED failed=8 skipped=none`. Passed: AGENT-CONSTITUTION, JSON-CONFIG (9 files), HOOK-SYNTAX (6), BASH-SYNTAX (39), SCRIPTS-TESTS (636/0), EXPERIMENT-CONTRACT (153/0), EXPERIMENT-MANIFESTS (9), TERRAFORM-FMT, TERRAFORM-VALIDATE (3 roots), SECURITY-SCAN (findings printed as WARN). Failed: SHELLCHECK on 7 files under `experiments/**` (warnings SC2034, SC2115, SC2100; owner `experiment-engineer`) and SBT-CHECK (the broken WSL JDK). (2) Stage 3, orchestrator, 2026-11-28, `bash scripts/check.sh --skip-sbt` in the clean clone at `e6f66a1` with the Terraform provider cache cleared: AGENT-CONSTITUTION, JSON-CONFIG (9), HOOK-SYNTAX (6), BASH-SYNTAX (39), SCRIPTS-TESTS 636/0, EXPERIMENT-CONTRACT 153/0, EXPERIMENT-MANIFESTS (9), TERRAFORM-FMT and TERRAFORM-VALIDATE (3 roots) all ok; SHELLCHECK failed on the same seven experiment files. The human accepted those findings as cosmetic (phase 17 stage 3 decision 1, `docs/agent-runs/phase-17/human-gate.md`), and `scripts/check.sh` now lists all seven files with their accepted codes in `SC_ACCEPTED` (lines 100 to 106); the four SC2100 hits in `experiments/eval-reproducibility/tools/test-tools.sh` are false positives on run-ID strings, which ShellCheck's suggested `$((..))` rewrite would break. `check.sh --require-all-tools` then passed in the CI final gate at `5f29c6d` (next row). The sbt part was run separately, as the `sbt -batch clean check` above |
| Independent final gate (CI) | GitHub Actions workflow `.github/workflows/final-gate.yml` (authored by `infra-engineer`): on push to `main` and `workflow_dispatch`, `ubuntu-latest` with Java 17 Corretto and sbt, runs `sbt clean check`, `bash scripts/check.sh`, and `terraform fmt -check` plus `init -backend=false` and `validate` for each root. No secrets, no AWS calls, no new scripts | **passed** on the first attempt, every step green, job "final gate (sbt check, check.sh, terraform validate)". Run: <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>. Commit: `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`. Step durations: `sbt clean check` 22m55s; `scripts/check.sh --require-all-tools` 16m52s; `terraform fmt` check passed; `terraform init` (no backend) and `validate` passed for each root (course, prod, state-backend). Source: the human's report of the CI run, recorded in `docs/agent-runs/phase-17/human-gate.md` ("Final gate CI result"). The repository is private, so the run was not read independently by the orchestrator, and the job log is not archived in the repository (no release manifest exists under `releases/`). This is the clean-checkout result of the final gate; no local full `check.sh` result is claimed |

## Bounded local sample

The bounded local Hadoop pipeline runs the nine jobs with LocalJobRunner on the two DBLP slices
(journals n=5000 and journals+conf n=10000) and the 100+100 DOI enrichment subsets. It needs the
downloaded inputs under `datasets/downloads/` (see
[Dataset inputs for a fresh clone](#dataset-inputs-for-a-fresh-clone)) and a copy of
[`infra/runs/hadoop-smoke.example.conf`](infra/runs/hadoop-smoke.example.conf) with `LOCAL_OUTPUT_ROOT` set to an absolute Linux path outside the repository.

```bash
cp infra/runs/hadoop-smoke.example.conf ~/hadoop-smoke.conf   # edit LOCAL_OUTPUT_ROOT and LOCAL_JAVA_HOME
bash scripts/run-local-pipeline.sh --config ~/hadoop-smoke.conf --dry-run   # prints manifest, run ID and java command
bash scripts/run-local-pipeline.sh --config ~/hadoop-smoke.conf             # the bounded run
```

Replay pending (stage 3). This is local and AWS-free, but its executors are `hadoop-engineer`,
`infra-engineer`, and `experiment-engineer` ([`docs/agents.md`](docs/agents.md) section 6), so the
guard blocks `documentation-engineer` from running it. It also needs a working WSL JDK. The archived
local run with its counters is [`docs/agent-runs/phase-04/pipeline/`](docs/agent-runs/phase-04/pipeline/).

The bounded cloud sample is `scripts/run-bounded-pipeline.sh` (see the automation table). Its
Hadoop configurations ([`infra/runs/exp-a-hadoop.course.conf`](infra/runs/exp-a-hadoop.course.conf),
`exp-b-hadoop.course.conf`) read the same `datasets/downloads/` inputs, so a fresh clone must fetch
them first (next section). The Spark configuration `exp-a-spark.course.conf` does not read
`datasets/downloads/`.

### Dataset inputs for a fresh clone

`datasets/downloads/` is git-ignored, so a fresh clone does not have it. The human found this gap
when replaying the `run-bounded-pipeline.sh` dry run from a clean clone on 2026-11-30
([`docs/agent-runs/phase-17/human-gate.md`](docs/agent-runs/phase-17/human-gate.md), "Stage 3 AWS
and tooling replays", item 3). `LOCAL_INPUT_ROOT=datasets/downloads` and the `INPUT_*` keys of the
Hadoop configurations name 17 files: the two DBLP XML slices, one `dblp.dtd`, and, for each of the
two DOI halves, `slice/dois.tsv`, `openalex/works.jsonl`, `crossref/works.jsonl`,
`orcid/orcid-minimized.jsonl`, and the three `status.tsv` files. The SHA-256 values and sizes of 11
of them (all but the six `status.tsv` files) are pinned in
[`experiments/exp-a-pipeline-baseline/expected-inputs.tsv`](experiments/exp-a-pipeline-baseline/expected-inputs.tsv).
The run caps its staged input at `MAX_INPUT_BYTES=67108864` (64 MiB).

Run these from the repository root. They need the following tools:

- bash and curl.
- gzip, for the `gzip -t` check of the dump.
- git. `make-samples.sh --n 10000` is above the 500-record cap, so it must confirm with
  `git check-ignore` that the output is git-ignored.
- `md5sum` or `md5`, and `sha256sum` or `shasum`.
- Python 3.8 or newer (`python3`, `python`, or `py -3`).

No account or credential is needed. Leave `SCHOLARCHAIN_DATASETS_DIR` unset. If it is set,
`fetch-dblp.sh` writes under that directory instead of `datasets/downloads/`, but steps 2 to 4 and
the run configurations expect `datasets/downloads/`. `SCHOLARCHAIN_API_CONTACT` is optional and
unset by default. If it is set, the OpenAlex and Crossref scripts send it as the `mailto`
parameter.

The commands, times, and sizes below come from the `retrieval` and `subset_rule` entries of
[`datasets/dataset-manifest.yaml`](datasets/dataset-manifest.yaml) (dataset-engineer runs of
2026-11-05 and 2026-11-06). The human has verified some manifest entries, such as the monthly
replacement cadence and the expected dump size. Most recorded run values, including the hashes,
are still marked `UNVERIFIED`.

```bash
# 1. Full DBLP dump (network). About 1.0 GB; the 2026-11-05 file was 1116572505 bytes.
#    The script verifies the published MD5, runs gzip -t, and records the SHA-256.
#    Output: datasets/downloads/dblp/md5=<published-md5>/{dblp.xml.gz,dblp.dtd,dblp.xml.gz.md5,*.provenance}
bash datasets/scripts/fetch-dblp.sh --full --confirm-full

# 2. The two XML record slices (offline; about 15 s and about 1 min). dblp.dtd is copied beside each.
bash datasets/scripts/make-samples.sh --dataset dblp --in datasets/downloads/dblp/md5=d60b639854632d9839a840226b705e51/dblp.xml.gz --n 10000 --key-prefix journals/,conf/ --out datasets/downloads/dblp-xml-slices/dblp-sha256=8868153cf225c407/prefixes=journals+conf_n=10000/dblp.xml
bash datasets/scripts/make-samples.sh --dataset dblp --in datasets/downloads/dblp/md5=d60b639854632d9839a840226b705e51/dblp.xml.gz --n 5000 --key-prefix journals/ --out datasets/downloads/dblp-xml-slices/dblp-sha256=8868153cf225c407/prefixes=journals_n=5000/dblp.xml

# 3. The two 100-DOI slices, one from each XML slice (offline).
bash datasets/scripts/extract-dblp-doi-slice.sh --run --input datasets/downloads/dblp-xml-slices/dblp-sha256=8868153cf225c407/prefixes=journals_n=5000/dblp.xml --n 100 --key-prefix journals/
bash datasets/scripts/extract-dblp-doi-slice.sh --run --input datasets/downloads/dblp-xml-slices/dblp-sha256=8868153cf225c407/prefixes=journals+conf_n=10000/dblp.xml --n 100 --key-prefix conf/

# 4. OpenAlex, Crossref, then ORCID for each half (network, one request per second).
#    ORCID goes last because it reads the OpenAlex and Crossref works.jsonl files.
#    On 2026-11-06 each source took 209 to 227 s per half, about 1294 s of requests in total.
for half in datasets/downloads/subsets/dblp-sha256=ba0b1d7989b7f26c/n=100_rule=c4c6598ef8 \
            datasets/downloads/subsets/dblp-sha256=196a0b139dbc9af7/n=100_rule=9d2f24e6cc; do
  bash datasets/scripts/fetch-openalex-subset.sh --fetch --slice "$half" --max-dois 100
  bash datasets/scripts/fetch-crossref-subset.sh --fetch --slice "$half" --max-dois 100
  bash datasets/scripts/fetch-orcid-subset.sh --fetch --slice "$half" --max-orcids 100
done
```

Five of the scripts have a `--plan` mode, which is their default and makes no network call:
`fetch-dblp.sh`, `extract-dblp-doi-slice.sh`, `fetch-openalex-subset.sh`,
`fetch-crossref-subset.sh`, and `fetch-orcid-subset.sh`. `make-samples.sh` has no `--plan`, and its
parser rejects one as an unknown argument. It never uses the network. All six scripts have
`--help`. The pinned outputs are small. The slices are 5099337 and 2813224 bytes, and each
`works.jsonl` and `orcid-minimized.jsonl` is about 0.2 to 2.0 MB (see the manifest's
`xml_slice_doi_runs`).

To check the result:

- Dump: in `datasets/downloads/dblp/md5=<published-md5>/`, run `md5sum -c dblp.xml.gz.md5` and
  `sha256sum dblp.xml.gz dblp.dtd`. Compare the output with `integrity.sha256` and `dtd_sha256` in
  the manifest.
- XML slices: run `python3 -I datasets/scripts/sample_tools.py dblp-check-xml --path <slice dir>/dblp.xml --records 10000 --key-prefixes journals/,conf/`
  (`--records 5000 --key-prefixes journals/` for the journals slice). Then compare `sha256sum`
  with the manifest. A repeated `extract-dblp-doi-slice.sh --run` prints `slice already present and
  verified`.
- Subsets: rerunning an OpenAlex or Crossref fetch must make 0 requests and leave `works.jsonl`
  byte-identical. Do not rerun ORCID only to check it, because it would fetch up to 100 more pending
  iDs.
- The 11 pinned files: compare `sha256sum` under `datasets/downloads/` with
  `experiments/exp-a-pipeline-baseline/expected-inputs.tsv`. That file is read by the experiment's
  `tools/import-pipeline-evidence.sh`.

**These downloads are not guaranteed to reproduce the pinned inputs.** The paths above, the `INPUT_*` paths, and
the pinned hashes all come from the dump of 2026-11-05 (published MD5
`d60b639854632d9839a840226b705e51`, SHA-256 prefix `8868153cf225c407`). The manifest records that
dblp replaces the dump monthly (`VERIFIED`). Each download is stored in a directory named after
the published MD5, `md5=<published-md5>`. The manifest marks as `UNVERIFIED` whether that MD5
changes at each replacement. A later `--full` fetch will normally land in a new `md5=` directory
with a new dump SHA-256, and so a new `dblp-xml-slices/dblp-sha256=...` directory. A slice is the
header plus the first N matching records, copied byte for byte. So a slice can still come out
byte-identical, but it can also differ, and then its `subsets/dblp-sha256=...` directory differs
too. The `rule=` id is a hash of the rule arguments only, so it stays the same for the step 3
arguments above. When the new download differs, replace only the `md5=` and `dblp-sha256=` path
parts in steps 2 to 4. The manifest's `output` entries give the pattern. One cause of change is
certain: OpenAlex, Crossref, and ORCID are live APIs, so their responses can change between
fetches. This leaves two options. To reproduce Experiment A, use the pinned `datasets/downloads/` from a copy
that holds it, as was done for the G7 dry run (see [Experiment reproduction](#experiment-reproduction)),
and check it against `expected-inputs.tsv`. To make a new run on fresh downloads, write a copy of
the configuration whose `INPUT_*` keys point at the new directories. That copy has a new checksum
that the human must approve, and its results are new results, not a replay of Experiment A.

Replay of this section: on 2026-11-30 (UTC), Git Bash on Windows, main checkout at `22b35a7`.
Syntax, help, and offline plan only. `bash -n` passed (rc=0) on `fetch-dblp.sh`, `make-samples.sh`,
`extract-dblp-doi-slice.sh`, `fetch-openalex-subset.sh`, `fetch-crossref-subset.sh`,
`fetch-orcid-subset.sh`, `lib.sh`, and `subset_lib.sh`. `--help` returned rc=0 for all six scripts.
The default `--plan` of `fetch-dblp.sh` and of the three subset scripts printed `no network calls
were made`, and that of `extract-dblp-doi-slice.sh` printed `this script never makes network calls`,
all with rc=0. Nothing was downloaded. The fetch, slice, and check commands above were **not
replayed** in this phase. They are copied from the manifest's recorded runs.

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
| `check.sh` | `bash scripts/check.sh [--skip-sbt] [--strict]` | none (AWS-free) | infra, deploy, test, documentation engineers | `--skip-sbt` replayed in stage 3; full local run **not obtained** (on-disk corruption; hardware question unresolved); `--require-all-tools` passed in the CI final gate at `5f29c6d`, see [Build](#build-format-test-and-package) |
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
was run after the deployments from 2026-11-20 onward (13 deploys), and `rollback.sh` has never been
executed.

**How the smoke-test gap is covered.** By the human's phase 17 stage 2 decision, the smoke-test gap
is covered by the API fixture suites in stage 3, and it is stated as such. The suites are
`HttpIdempotencySmokeContractSpec`, `ContractExamplesSpec`, `QueryApiSpec`, `EvidenceApiSpec`, and
`ExplainApiSpec`. They run the API in process or over loopback, with no AWS call. They cover the
HTTP contract that `smoke-test.sh` would check, not the deployed resources. **The deployed endpoint
is not enabled.** Stage 3 pass counts (orchestrator, 2026-11-28, WSL clean clone
`~/scholarchain-final` at `e6f66a1`), from
`sbt -batch "testOnly *HttpIdempotencySmokeContractSpec *ContractExamplesSpec *QueryApiSpec *EvidenceApiSpec *ExplainApiSpec *UnsupportedClaimSpec"`:
rc=0, 6 suites, 66 tests, 66 succeeded, 0 failed. The per-suite counts are recorded only here; the
other documents point here.

| Suite | Tests | Succeeded | Failed |
|---|---|---|---|
| `HttpIdempotencySmokeContractSpec` | 7 | 7 | 0 |
| `ContractExamplesSpec` | 6 | 6 | 0 |
| `QueryApiSpec` | 25 | 25 | 0 |
| `EvidenceApiSpec` | 6 | 6 | 0 |
| `ExplainApiSpec` | 9 | 9 | 0 |
| `UnsupportedClaimSpec` (claim verification, added to the five smoke-gap suites) | 13 | 13 | 0 |
| **Total** | **66** | **66** | **0** |

The output of this run is not archived in the repository; the counts are the orchestrator's stage 3
observation.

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

The Windows replay of 2026-11-29 failed (sbt toolchain). The stage 3 replay in WSL passed both
suites (7 and 6 tests, 0 failures; see [Deployment and smoke test](#deployment-and-smoke-test)).
The archived JUnit reports of the G7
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
| G1, G2, G5, G6, G7 local evaluations | at each manifest's **last compatible commit**, not HEAD (Exercise 2): `SCHOLARCHAIN_EVIDENCE_ROOT=$HOME/scholarchain-evidence SCHOLARCHAIN_LOCAL_RUNS_ROOT=$HOME/scholarchain-runs/local bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase 16 [--execute]` | At HEAD `e6f66a1`: every dry run REFUSED, code 30 (by design). Stage 3 dry runs at the compatible commit (orchestrator, 2026-11-28): G1 `eval-er-gold`, G6 `eval-factory-metrics`, G2 `eval-graph-correctness` at `fc441b4`: `DONE status=PASSED run_id=none exit=0`. G5 at `e3f7337`: `DONE status=PASSED`; its `--execute` was replayed on 2026-11-29 (Exercise 2). G7 `eval-reproducibility` at `fc441b4`: **REFUSED at VERIFY-INPUTS, code 2** (input drift, below) |
| G3 retrieval, G4 answer quality | **not evaluated** (manifests of kind `not-evaluated`; the runner refuses them at `KIND`) | stage 3: REFUSED at `KIND`, code 2, by design |
| Contract and runner self-tests | `bash experiments/_contract/tests/run-tests.sh`; `bash experiments/_eval/tests/test-run.sh` | replayed: `DONE status=PASSED passed=153 failed=0`; `DONE status=PASSED passed=45 failed=0` |

**G7 input drift (recorded by human decision, 2026-11-28).** The G7 dry run at `fc441b4` was given
`datasets/downloads/` linked in from the working repository, because that directory is git-ignored
and absent from a fresh clone. It then failed at `VERIFY-INPUTS` with one error only:
`deploy-records: tree evidence:deploy/course has sha256 2b950d9a9c73cfc994caed348c1d939a0681f57d7e636b2d26b7e75c845ff689, pinned 418396dfb250c7895ec0960831d3db81f4d6a11b5ff2160d3dceaf78ecf141d4`.
The live `deploy/course` tree under the evidence root has grown to 25 deploy records since the
manifest was pinned (G7 checked 23, `deploy-check.json`), so G7 cannot be re-executed against the
current evidence root. This is input drift, not a changed result: the frozen G7 record's
`raw/SHA256SUMS` still verifies (stage 2 replay, [Command replay record](#command-replay-record)),
and by the same decision the manifests are not re-pinned. A G7 replay also needs `datasets/downloads/` present;
without it the dataset inputs are unavailable as well.

## Final report and video

- Final report: [`reports/final-report.md`](reports/final-report.md) (written in phase 17 stage 2,
  updated in stage 3).
- Demonstration: **video only**. The human records it from
  [`docs/demo-script.md`](docs/demo-script.md) after stage 4. There is no link yet; the placeholder
  `https://drive.google.com/file/d/1woxgkQ72SD4xJYJAuYv9pUytaJb659MZ/view?usp=sharing` stays until the recording exists.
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
- **Optional components not implemented:** OpenSearch. There is no SQS embedding queue.
  Embeddings use a manifest-driven queue, by phase 8 human decision.
- **CI: passed (human-reported).** The final-gate workflow, `.github/workflows/final-gate.yml`,
  passed on the first attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run
  <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>. The source is the
  human's report; the run was not read independently and its job log is not archived in the
  repository (see [Build](#build-format-test-and-package)).
- **Datasets:** the OpenAlex, ORCID, and Crossref license findings were read from the providers'
  pages by documentation-engineer on 2026-11-28, **confirmed by the human on 2026-11-28**, and the
  manifest license fields were updated to VERIFIED by `dataset-engineer` in stage 3
  (`datasets/dataset-manifest.yaml`). Findings, with the exact URLs and quotes, are in
  [`docs/data-lineage.md`](docs/data-lineage.md) section 3.1:
  - OpenAlex: CC0-1.0 (`https://openalex.s3.amazonaws.com/LICENSE.txt`; `https://openalex.org/about`).
  - ORCID: the Public Data File is CC0-1.0 (`https://info.orcid.org/public-data-file-use-policy/`),
    but **the Public Data File pinned in the manifest is not the source this project used**. The
    ORCID records came from the public API, under the ORCID Public APIs Terms of Service, a limited
    non-commercial license (`https://info.orcid.org/public-client-terms-of-service/`), and were used
    for a non-commercial course project (human decision, 2026-11-28; no rerun).
  - Crossref: no single license. Metadata facts are not subject to copyright, Crossref-generated
    data is CC0, and abstracts stay under publisher or author copyright
    (`https://www.crossref.org/documentation/retrieve-metadata/`). **Known limitation** (human
    decision, 2026-11-28; no code change, no rerun): the pipeline keeps Crossref abstracts; they
    remain under publisher or author copyright, are retained only for research and course
    evaluation, and are not redistributed. It is also a threat-model item
    ([`docs/threat-model.md`](docs/threat-model.md) T8).
  - The committed ORCID sample is synthetic.
- **Error model:** `403 FORBIDDEN` is defined but never returned (one API key, no roles). The
  request schema accepts only `constraints.timeoutMillis` (see `docs/api-reference.md` section 4).
- **Final-gate items (known):**
  - `terraform validate` under `/mnt/c` fails with a provider-cache symlink error. Fix: delete
    `.terraform/providers` and run `terraform init -backend=false` in a native WSL clone. In a
    native clone it passed on 2026-11-29.
  - The full `bash scripts/check.sh` with `sbt check` needs a native WSL clone with 16 GB of swap.
    The final gate uses `~/scholarchain-final`, which did not exist yet on 2026-11-29. It was
    created in stage 3 (clean clone at `e6f66a1`, 2026-11-28); `sbt -batch clean check` passed there.
    The full `check.sh` at `91137e7` (2026-11-28/29) failed 11 gates because of silent on-disk
    corruption, not code, and the full local result is **not obtained**. The hardware question is
    unresolved (two scheduled memory-test runs logged no result, and the second ended in a
    shutdown; chkdsk C: is clean; the SSD reports healthy). The CI final gate at `5f29c6d`, which
    passed, is the clean-checkout result (see [Build](#build-format-test-and-package)).
- **Toolchain state found on 2026-11-29 (manual action):**
  - The WSL JDK `/usr/lib/jvm/java-17-amazon-corretto` has a corrupt `lib/jvm.cfg`: `java -version`
    prints `Error: missing 'y2..' JVM`. Any WSL sbt run fails until the JDK is reinstalled. The
    2026-11-28 addendum of `docs/agent-runs/version-record.txt` records Corretto 17.0.21.1,
    "reinstalled by the human 2026-11-28". The stage 3 WSL `sbt -batch clean check` (2026-11-28)
    ran on the reinstalled JDK and passed.
  - The Windows sbt fails to load the project with
    `java.lang.NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$`, which looks
    like a damaged sbt or coursier cache.
  - SHELLCHECK reported findings on 7 files under `experiments/**` (owner `experiment-engineer`),
    including in the stage 3 `--skip-sbt` run. The human accepted them as cosmetic on 2026-11-28
    (phase 17 stage 3 decision 1, `docs/agent-runs/phase-17/human-gate.md`); the files are not
    edited because frozen experiment approvals bind them. `scripts/check.sh` lists all seven with
    their accepted codes in `SC_ACCEPTED` (lines 100 to 106), and `check.sh --require-all-tools`
    passed in the CI final gate at `5f29c6d`. The four SC2100 hits in
    `experiments/eval-reproducibility/tools/test-tools.sh` (lines 17 to 20) are false positives on
    run-ID strings; ShellCheck's suggested `$((..))` rewrite would break them.
  - `uv` is not installed and the `terraform` MCP server failed to connect in stage 3, so the
    `aws-api`, `aws-docs`, and `terraform` MCP servers were unavailable (see
    [Required local software](#required-local-software)).
  - Evaluation replays at HEAD are refused with code 30 after the phase 17 documentation commit.
    They are replayed at each manifest's last compatible commit instead (Exercise 2), and G7 shows
    input drift in the deploy records ([Experiment reproduction](#experiment-reproduction)).
- **Release, tag, and video** are not done yet (`releases/` is empty, no Git tag). The video is
  recorded by the human after stage 4.
- **Final infrastructure state (human decision, phase 17 stage 2):** `course.tfvars` keeps
  `emr.cluster_enabled = true` (line 114) and `nat_mode = "single"` (line 46) as the final state.
  The human confirmed on 2026-11-28 that no EMR cluster is running. The single NAT gateway accrues
  hourly and per-GB charges until cleanup, about 0.045 USD per hour plus data, or about 33 USD per
  month, by the repository's UNVERIFIED list-price estimate (`infra/terraform/README.md` line 93),
  not billed cost. Cleanup is planned after grading
  ([`docs/service-limits.md`](docs/service-limits.md) section 9).

## Deliverable index

Status and evidence locations for every item are in [`docs/deliverables.md`](docs/deliverables.md).

| ID | Deliverable | Main location | Status |
|---|---|---|---|
| D01 | Private Git repository | this repository (history from `74a795f`, 2026-10-18) | partial: no tag yet; instructor and TA access granted (human statement, 2026-11-28) |
| D02 | Agentic constitution | [`CLAUDE.md`](CLAUDE.md), [`docs/agents.md`](docs/agents.md), [`.claude/`](.claude/), [`.mcp.json`](.mcp.json), [`docs/agent-runs/version-record.txt`](docs/agent-runs/version-record.txt) | complete: version record has the 2026-11-28 addendum (uv recorded as not installed) |
| D03 | Agent run evidence | [`docs/agent-runs/`](docs/agent-runs/) phases 00 to 16 | partial: phase 17 in progress |
| D04 | Deterministic build | [`build.sbt`](build.sbt), [`project/`](project/), [`.scalafmt.conf`](.scalafmt.conf) | complete: `sbt -batch clean check` passed in the stage 3 clean clone (2026-11-28) |
| D05 | Dataset package | [`datasets/`](datasets/) | complete, with two known limitations: three licenses confirmed by the human 2026-11-28, manifest updated by dataset-engineer ([lineage](docs/data-lineage.md) section 3.1); ORCID records came from the public API, not the pinned Public Data File; Crossref abstracts stay under copyright |
| D06 | Hadoop package | [`modules/hadoop/`](modules/hadoop/) | complete |
| D07 | Entity-resolution package | [`modules/entity-resolution/`](modules/entity-resolution/), [`experiments/eval-er-gold/`](experiments/eval-er-gold/) | complete |
| D08 | Spark package | [`modules/spark/`](modules/spark/), [`tests/spark-fixtures/`](tests/spark-fixtures/) | complete |
| D09 | Storage package | [`modules/storage/`](modules/storage/) | partial: no OpenSearch, no cloud Neptune load |
| D10 | Runtime collaboration-analysis package | [`modules/rag/`](modules/rag/), [`prompts/`](prompts/) | complete |
| D11 | Microservices package | [`modules/services/`](modules/services/), [`docs/api-reference.md`](docs/api-reference.md) | complete (not deployed) |
| D12 | Terraform package | [`infra/terraform/`](infra/terraform/) | complete |
| D13 | Reproducibility automation | [`scripts/`](scripts/) | partial: CI final gate passed at `5f29c6d` ([run 46311464410](https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410), human-reported); rollback never run |
| D14 | Deployment package | evidence root `deploy/`, `smoke/`; [`releases/`](releases/) | partial: no release manifest; no smoke test after 2026-11-19, covered by the API fixture suites (see Deployment and smoke test) |
| D15 | Experiment package | [`experiments/`](experiments/) | partial: C to F not run |
| D16 | Evaluation package | [`experiments/eval-*`](experiments/), [`reports/phase-16-results.md`](reports/phase-16-results.md) | partial: G3, G4 not evaluated |
| D17 | Documentation package | this README, [`docs/`](docs/) | partial: in progress |
| D18 | Final report | [`reports/final-report.md`](reports/final-report.md) | partial: draft, not yet reviewed |
| D19 | Demonstration video | video only, from [`docs/demo-script.md`](docs/demo-script.md) | done |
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
| `sbt Test/compile`, `sbt clean check`, module `test`/`testOnly` | WSL clean clone (stage 3) | local | replayed in stage 3, see the next table |
| `sbt dockerLocal` | n/a | local | pending (stage 3) |
| `bash scripts/run-local-pipeline.sh --config <file> --dry-run` | n/a | local | pending (stage 3): not an allowed executor |
| `bash scripts/plan.sh course --backend-config <file>` | n/a | AWS | pending (stage 3, human) |
| `bash scripts/package.sh course --artifacts jobs` (dry run) | n/a | local build, AWS for push | pending (stage 3, human) |
| `bash scripts/run-bounded-pipeline.sh --config <file> --pipeline hadoop` (dry run) | n/a | AWS (read-only prechecks) | pending (stage 3, human) |
| `bash scripts/run-experiment.sh --manifest <file> --phase NN` (dry run) | n/a | AWS (read-only prechecks) | pending (stage 3, human) |
| `deploy.sh`, `smoke-test.sh`, `rollback.sh`, `archive-evidence.sh` | n/a | AWS | not rerun by human decision; documented from the evidence above (`rollback.sh` has no evidence) |
| `bash scripts/cleanup.sh --terraform-env course --backend-config <file>` (plan only) | n/a | AWS (read-only) | pending (stage 3, human only) |
| `claude`, `/agents`, `/hooks`, `claude mcp list` | n/a | local (MCP servers reach GitHub and AWS read-only) | pending (stage 3, human, interactive). `claude --version` replayed: `2.1.332 (Claude Code)` |
| `curl` API examples | n/a | AWS | not run: no deployed endpoint |

### Stage 3 replays (orchestrator, 2026-11-28)

Run by the orchestrator in the WSL clean clone `~/scholarchain-final`, cloned from the local
repository at `e6f66a1`, on 2026-11-28 (local time). documentation-engineer did not run these; it
records them as the orchestrator reported them. Their console output is not archived in the
repository.

| Command | Checkout | Result |
|---|---|---|
| `sbt -batch clean check` | `e6f66a1` | rc=0, `[success]` with total time 1164 s, 10 test blocks, 3662 succeeded, 0 failed, 1 canceled, no `[error]` lines; wall time 27 min 18 s |
| `sbt -batch "testOnly *HttpIdempotencySmokeContractSpec *ContractExamplesSpec *QueryApiSpec *EvidenceApiSpec *ExplainApiSpec *UnsupportedClaimSpec"` | `e6f66a1` | rc=0, 6 suites, 66 tests, 66 succeeded, 0 failed (per suite in [Deployment and smoke test](#deployment-and-smoke-test)) |
| `bash scripts/check.sh --skip-sbt` (provider cache cleared) | `e6f66a1` | every gate ok (AGENT-CONSTITUTION, JSON-CONFIG 9, HOOK-SYNTAX 6, BASH-SYNTAX 39, SCRIPTS-TESTS 636/0, EXPERIMENT-CONTRACT 153/0, EXPERIMENT-MANIFESTS 9, TERRAFORM-FMT, TERRAFORM-VALIDATE 3 roots) except SHELLCHECK on the seven experiment files (accepted as cosmetic by the human). Full `check.sh`: not obtained (see [Build](#build-format-test-and-package)) |
| `bash scripts/check.sh` (full, with sbt), 2026-11-28/29 | `91137e7` | **result not obtained**: 11 gates failed because of silent on-disk corruption, not code (5 of 2001 clone files no longer matched their git blobs; the sbt launcher's cached jars failed with `NoClassDefFoundError: sbt/internal/util/Terminal$`; one Windows git object, commit `9749e5b8`, became corrupt). The 5 evidence-archive digests and the 6 local `SHA256SUMS` files verified. Hardware question unresolved (memory test logged no result, chkdsk C: clean, SSD healthy). The clean-checkout result is the CI final gate, which passed at `5f29c6d` ([run 46311464410](https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410), human-reported). Details in [Build](#build-format-test-and-package) |
| `experiments/_eval/run.sh --manifest <each phase 16 manifest> --phase 16` (dry run) | `e6f66a1` (HEAD) | every evaluation REFUSED, code 30 (stage 30 of the validator, HEAD drift outside the allowed paths) |
| the same dry run for `eval-er-gold`, `eval-factory-metrics`, `eval-graph-correctness` | `fc441b4` | `DONE status=PASSED run_id=none exit=0` for each |
| the same dry run for `eval-perf-elasticity` | `e3f7337` | `DONE status=PASSED` |
| the same dry run for `eval-reproducibility`, with `datasets/downloads` linked in | `fc441b4` | REFUSED at VERIFY-INPUTS, code 2: the `deploy-records` tree digest differs from the pin (G7 input drift, see [Experiment reproduction](#experiment-reproduction)) |
| the same dry run for `eval-answer-quality`, `eval-retrieval` | n/a | REFUSED at KIND, code 2, by design (kind `not-evaluated`) |
| `claude mcp list` prerequisites | n/a | `uv`/`uvx` not installed (so `aws-api`, `aws-docs` cannot start); the `terraform` MCP server failed to connect in the stage 3 session |

The last-compatible-commit computation (Exercise 2) was replayed by documentation-engineer with git
only, in the main checkout at `e6f66a1`, on 2026-11-28; its output is the table in Exercise 2.
