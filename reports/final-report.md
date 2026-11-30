# ScholarChain final report

Owner: `documentation-engineer` (work order WO-17-DOC-C, phase 17 stage 2). Written 2026-11-29 at
HEAD `063eb5b`. Links are relative to this file. Updated in phase 17 stage 3 (2026-11-28, HEAD
`e6f66a1`) with the human's stage 2 decisions: dataset licenses (section 3), the smoke-test gap
(section 13), the NAT cost (section 20), the `374a534` factory process gap (sections 6.1 and 21),
and the final infrastructure state (section 25). Updated again in stage 3 (2026-11-28) with the
human's follow-up decisions: the license findings confirmed and the ORCID and Crossref limitations
(sections 3 and 23), evaluation replays at the pinned commit with the G7 input drift (sections 15
and 26), and the orchestrator's stage 3 `sbt -batch clean check` (section 15).

This report describes what exists in the repository and what was measured. Every number names the
committed file or run ID it comes from. A row marked "derived here" shows its arithmetic. Where the
records do not settle a question, the report says so and does not guess. The detailed evidence is
in [`docs/evaluation.md`](../docs/evaluation.md),
[`experiments/phase-15-results.md`](../experiments/phase-15-results.md),
[`reports/phase-16-results.md`](phase-16-results.md) and the phase records under
[`docs/agent-runs/`](../docs/agent-runs/).

Companion documents, written in parallel in phase 17: [README](../README.md),
[architecture](../docs/architecture.md), [data lineage](../docs/data-lineage.md),
[threat model](../docs/threat-model.md), [service limits](../docs/service-limits.md),
[runbook](../docs/runbook.md), [API reference](../docs/api-reference.md),
[deliverables](../docs/deliverables.md) and the [demo script](../docs/demo-script.md).

## Summary

ScholarChain is a Scala 3 and Scala 2.12 system for scholarly collaboration analysis. Hadoop
MapReduce processes DBLP plus OpenAlex, ORCID and Crossref subsets. Entity resolution produces
auditable researcher decisions. Spark builds a temporal coauthorship graph and computes its metrics.
The results are prepared for Neptune, DynamoDB, S3 and S3 Vectors, and a REST service layer answers
questions with evidence bundles. All infrastructure is Terraform. A controlled agentic workflow of
18 role-scoped subagents produced the repository, with a human ratifying each phase.

What was demonstrated:

- On EMR, the Hadoop pipeline completed (A1). The Spark pipeline completed once, in attempt four
  (A4, n=1), after three recorded failures.
- One EMR scale-out and one scale-in were measured (B2).
- Entity resolution was evaluated against 220 human gold labels (G1).
- Graph integrity was audited on the local Spark output (G2).
- Real embeddings were stored in S3 Vectors in Phase 8.

What was not demonstrated:

- The API service was never enabled in the cloud.
- Neptune was never loaded in the cloud.
- No LLM answer was produced in the cloud.
- Retrieval and answer quality were not evaluated.
- Experiments C to F were not run.

Sections 10 to 13 and 23 give the details.

## 1. Problem and motivation

The course specification ([`docs/course/spec.md`](../docs/course/spec.md) lines 23-26) states the
central question: which researchers collaborate with the largest and most diverse sets of coauthors,
how strongly researchers are connected through direct and indirect coauthorship, and which
researchers bridge otherwise separate communities. Two things make it hard. Publication count is
not collaboration breadth. And author names are ambiguous, so identity has to be resolved before any
graph metric means anything. The motivation is an answer that a reader can audit: every number in it
traces to source records, graph edges or metric rows, and is not made up by a language model.

## 2. The three research questions and their metrics

| Question (spec lines 30-42) | Required measures | Where they are computed |
|---|---|---|
| Broadest networks and largest teams | distinct coauthor count, repeated collaboration, publication count, average and maximum team size, the papers with the largest teams | Spark job group `spark.j3-collaboration-stats` (A4 [`spark-groups.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee/spark-groups.tsv)); table `researcher-collaboration-stats`, 46268 rows in window 1964-2026 (A4 `raw/spark/reports/summary.json`) |
| Connectivity through coauthors | direct collaborators, shortest paths, components and their sizes, hop counts | `spark.j4-components`, `spark.j5-paths`; tables `components` (10261 rows), `path-length-estimates` (8323), `path-queries` (8) (same file) |
| Bridges between communities | communities, a bridge measure, cross-community edges, k-core | `spark.j6-communities`, `spark.j7-bridges`, `spark.j8-kcore`; tables `communities` (12436), `cross-community-edges` (11194), `researcher-bridge-metrics` (46268), `researcher-coreness` (46268) (same file) |

Temporal windows are 1964-1999, 2000-2009, 2010-2019, 2020-2026 and the spanning 1964-2026 (the keys
of A4 `summary.json` `tables`). These are the rows the EMR run reported for itself. The independent
audit G2 covered the Phase 6 local Spark output, not A4
([`docs/evaluation.md`](../docs/evaluation.md) section 4).

## 3. Datasets and licenses

The manifest is [`datasets/dataset-manifest.yaml`](../datasets/dataset-manifest.yaml), and its field
rules are in [`datasets/schemas/dataset-manifest.md`](../datasets/schemas/dataset-manifest.md).

| Source | License status in the manifest | Read from the provider's page on 2026-11-28 |
|---|---|---|
| DBLP XML dump | CC0-1.0, VERIFIED by the human on 2026-10-31 (manifest lines 80-88) | not re-read |
| OpenAlex snapshot | VERIFIED: confirmed by the human 2026-11-28, manifest updated by dataset-engineer (UNVERIFIED before stage 3) | CC0-1.0: `https://openalex.s3.amazonaws.com/LICENSE.txt` is the CC0 1.0 Universal legal code, and `https://openalex.org/about` says "Our data is CC0" |
| ORCID Public Data File 2025 | VERIFIED: confirmed by the human 2026-11-28, manifest updated by dataset-engineer (UNVERIFIED by human decision before stage 3) | CC0-1.0 for the Public Data File (`https://info.orcid.org/public-data-file-use-policy/`). That pinned file was **not the source actually used**: the records this project fetched came from the ORCID public API, which is under the Public APIs Terms of Service, a "limited royalty-free license to make non-commercial use of the Public APIs" (`https://info.orcid.org/public-client-terms-of-service/`) |
| Crossref Public Data File 2025 | VERIFIED: confirmed by the human 2026-11-28, manifest updated by dataset-engineer (UNVERIFIED before stage 3) | No single license. Per `https://www.crossref.org/documentation/retrieve-metadata/`, bibliographic metadata are facts not subject to copyright, Crossref-generated data is CC0, and abstracts stay under publisher or author copyright. The DOI's distribution page says "No license specified" |

The third column was read by documentation-engineer from the URLs shown on 2026-11-28. The human
**confirmed these findings on 2026-11-28**, and dataset-engineer updated the manifest license fields
to VERIFIED in stage 3. The exact quotes, the fetched URLs, the sha256 of the OpenAlex
`LICENSE.txt`, and one ambiguity (the ORCID figshare record now lists only version 2, while the
manifest pins `.v1`) are in [`docs/data-lineage.md`](../docs/data-lineage.md) section 3.1. Two
consequences follow from the providers' own wording, and the human decided both on 2026-11-28 with
no code change and no rerun:

- **ORCID.** The ORCID records came from the public API under its non-commercial terms, and were
  used for a non-commercial course project. The manifest's Public Data File pin was not the source
  actually used.
- **Crossref abstracts.** The abstracts that the Hadoop normalizer keeps remain under publisher or
  author copyright. They are retained only for research and course evaluation and are not
  redistributed. This is a known limitation and a threat-model item
  ([`docs/threat-model.md`](../docs/threat-model.md) T8).

The committed samples under [`datasets/samples/`](../datasets/samples/) are
**synthetic**: hand-written, fictitious records
([`datasets/samples/README.md`](../datasets/samples/README.md)). The real bounded slices are on the
local disk under `datasets/downloads/`, which git ignores (`.gitignore` line 46). They are pinned by
sha256, and Experiment A checked its inputs against them: J01 input parity "pass, pass" (A1
`summary.json` `j01InputParity`). The snapshot is `dblp-2026-11-05` in every pipeline run.

## 4. Agentic software factory architecture

- **Topology.** The main Claude Code session is the orchestrator. It delegates one work order to one
  owning subagent and routes `BLOCKED-ON` findings. Subagents never invoke one another
  ([`docs/agents.md`](../docs/agents.md) section 1).
- **Agents.** There are 18 role files under [`.claude/agents/`](../.claude/agents/), one per agent
  row in `docs/agents.md` section 2.
- **Hooks.** There are six hook scripts in [`.claude/hooks/`](../.claude/hooks/):
  `guard-dangerous.sh`, `guard-ownership.sh`, `hook-lib.sh`, `verify-tests-ran.sh`,
  `format-scala.sh` and `validate-agent-files.sh`, plus a `tests/` directory. Five command files are
  under [`.claude/commands/`](../.claude/commands/).
- **Constitution check.** `bash .claude/hooks/validate-agent-files.sh` printed `RESULT: PASS - 267
  passed, 0 failed, 0 warnings` when replayed for this report (section 26).
- **Definition of done.** `sbt check` runs the format check, compile, tests and the AWS-free
  contract tests, then writes the test marker `.claude/.last-test-run` ([`CLAUDE.md`](../CLAUDE.md),
  "Commands").

## 5. Authority and ownership design

Each artifact class has exactly one writer. The ownership map is
[`docs/agents.md`](../docs/agents.md) section 2, and section 3 lists the human-owned and generated
paths. `guard-ownership.sh` enforces the map. Script execution is limited to named executors
(section 6 of the same file), and `guard-dangerous.sh` enforces that. Destructive and cloud-mutating
actions are reserved for the human: `terraform apply` only through `scripts/deploy.sh` after a
`PLAN-APPROVED` line, and `scripts/cleanup.sh` and `scripts/run-embedding-ingestion.sh` are
human-only. The ownership map changed twice after Phase 1, both times by ratified diffs in phase 16
(gate lines 20-24 and 38-44).

## 6. Human gates and repair loops

Each phase directory holds a `prompt.md`, the agent reports, any review, test and repair records, a
human-owned `human-gate.md`, and `commit.txt`. Repair files at HEAD, counted with `ls` per phase
directory: 00 0, 01 2, 02 2, 03 5, 04 1, 05 1, 06 0, 07 2, 08 1, 09 1, 10 1, 11 6, 12 2, 13 4, 14 4,
15 3, 16 7. The seven phase 16 files are marked "RECONSTRUCTED in Phase 17" (commit `063eb5b`). The
G6 evaluation counted 35 repair iterations over 17 phases at commit `9565ab2`, before those seven
were added (section 19).

Examples of the loop:

- Phase 11. Six repair rounds took code-reviewer's verdict to APPROVE. The rounds fixed a same-paper
  transitive merge bug, a wrongful researcher merge, and a UTF-16 surrogate replay vulnerability
  (`docs/agent-runs/phase-11/human-gate.md`, "Defects found and resolved").
- Phase 12. factory-engineer's guard rewrite got REQUEST_CHANGES with 1 critical and 7 major
  findings. The human reverted it instead of repairing it in place (phase 12 gate lines 83-105).

### 6.1 Provenance of artifacts: the four required categories

The specification asks the final report to separate four categories (spec lines 2808-2813). The
classification below uses only the phase records. Git authorship cannot settle it. All 162 commits
were made by the human under two git author identities with the same email address
(`git shortlog -sne HEAD`). Agents leave their changes uncommitted ([`CLAUDE.md`](../CLAUDE.md),
"Orchestration rules"). Ten commits carry a `Co-Authored-By` trailer naming a Claude model (`aab4832`
to `bf2501b`, 2026-11-24), and no other commit does. So git shows who committed, not who wrote.

**(a) Agent-generated and accepted without code change.**

| Artifact or unit | Evidence |
|---|---|
| `.claude/agents/factory-engineer.md` (Phase 0) | "Manual changes: none to the generated file." (`docs/agent-runs/phase-00/human-gate.md` line 17), accepted at `74a795f` |
| 16 (phase, agent) units with no repair file: phase 06 build, infra, spark and test-engineer; 07 build-engineer; 08 build, infra, service and spark-engineer; 09 domain, hadoop, infra, spark, storage and test-engineer; 10 test-engineer | G6 rule R1, [`factory-items.tsv`](../experiments/eval-factory-metrics/runs/eval-factory-metrics.20261124T154049Z.a14188feecfa/raw/results/factory-items.tsv) lines 2-34, "first pass accepted" |
| Phases 06, 09 and 10 as a whole: no manual change | "None." (phase 06 gate line 71); "None beyond the independent reviews recorded above." (phase 09 gate line 111); "None beyond the decisions recorded above." (phase 10 gate line 109) |

R1 also counts the Phase 0 orchestrator and the phase 12 factory-engineer as accepted on the first
pass. The orchestrator is not a subagent. The phase 12 factory-engineer guard change was
**rejected and reverted** (phase 12 gate line 5, lines 83-105), so it is moved to (e) below. R1 is
a repair-file proxy. A REQUEST_CHANGES that was fixed without a repair file would also count as
"accepted" ([`phase-16-results.md`](phase-16-results.md) section 13).

**(b) Agent-generated and repaired by another agent.** The single-writer rule means that no agent
edits another agent's artifact, and no record shows that happening. In this repository, category (b)
therefore means that a different agent (usually code-reviewer, sometimes test-engineer) or a failing
automated gate found the defect, and the owning agent fixed it in a recorded repair loop.

| Phase | Owning agents repaired | Found by | Records |
|---|---|---|---|
| 02 | build-engineer | code-reviewer (review findings 1, 4, 6, 7) and the instructor's Scala 2.12 answer | `phase-02/repair-01.md`, `repair-02.md`, `review-report.md`; gate "Repairs" |
| 03 | dataset-engineer, domain-engineer | code-reviewer | `phase-03/repair-0{1,2}-{datasets,domain}.md`, `review-report-{datasets,domain}.md` |
| 07 | domain, spark, storage and test-engineer | code-reviewer | `phase-07/repair-01.md`, `repair-02.md` |
| 08 | rag-engineer, storage-engineer | code-reviewer (REQUEST_CHANGES, then APPROVE) | `phase-08/repair-01.md`; phase 08 gate "What I reviewed" |
| 09 | rag-engineer | code-reviewer | `phase-09/repair-01.md` |
| 10 | service-engineer, storage-engineer | code-reviewer | `phase-10/repair-01.md` |
| 11 | nine agents across six rounds | code-reviewer and test-engineer | `phase-11/repair-01.md` to `repair-06.md`; phase 11 gate |
| 12 | infra-engineer (Terraform and scripts; boundary comment fixed outside a repair round) | code-reviewer | `phase-12/repair-01.md`, `repair-02.md`; `phase-12/agent-report.md` line 150 |
| 13 | service, storage, test, experiment and infra-engineer | code-reviewer and test-engineer | `phase-13/repair-01.md` to `repair-04.md` |
| 14 | infra-engineer | the human's plan and apply errors; code-reviewer APPROVE on each fix | `phase-14/repair-05.md` to `repair-08.md` |
| 15 | infra-engineer | code-reviewer | `phase-15/repair-01.md` to `repair-03.md` |
| 16 | documentation-engineer (RV2 findings), experiment-engineer (count.py, GraphAudit), test-engineer (DownstreamTimeoutSpec), spark-engineer (join fixes `eacece2c`, `9c1424d`), infra and experiment-engineer (RV4) | code-reviewer WO-16-RV2, RV4 and RV5; the eval runner; EMR step failures | `phase-16/repair-01.md` to `repair-07.md` (reconstructed); phase 16 gate lines 66, 72, 84-86, 126-145 |

Phase 1 is a special case. factory-engineer revised its own constitution in `repair-01.md` after the
**human** rejected the first proposal (phase 01 gate, "Repair"). That fits neither (a) nor (b)
exactly.

**(c) Agent-generated and manually edited.**

| Artifact | What the record says | Settled? |
|---|---|---|
| `docs/agent-runs/phase-14/agent-report.md` | The human classed it as the one confirmed "substantial human rewrite": its plan-approval lines carried commit hashes that `human-gate.md` did not support, and they "were rewritten on human instruction" (phase 16 gate line 67) | Yes, by human decision. The record does not say whether the human or the orchestrator typed the rewrite |
| `docs/agent-runs/README.md` | "the factory engineer drafted this text and was not allowed to write this file, so the human saved it" (README line 25); "Human authored file" (phase 01 gate line 21) | **Not settled.** The two records label it differently, and neither says whether the text changed when it was saved |
| Phase 2 evidence relays (`prompt.md`, `repair-01.md`, `repair-02.md`, `agent-report.md`, `review-report.md`) | "assembled by the orchestrator at my request. They are relays, not verbatim agent output... Headings were shifted and escaped characters were converted back." (phase 02 gate, "Notes about the evidence files") | Formatting edits are disclosed. Who made them is **not stated** |
| `.claude/hooks/guard-dangerous.sh`, 2 lines added in commit `374a534` (2026-11-19, a block rule for DynamoDB delete and batch-write operations) | No phase record named this change when it was made. The commit message is "Add phase 14 prompt and agent report files". On 2026-11-28 the human recorded that it was made "on the human's instruction" and "only tightens the hook", and ratified it retroactively ([`docs/agent-runs/phase-14/human-gate.md`](../docs/agent-runs/phase-14/human-gate.md) line 57) | **Settled retroactively** on 2026-11-28, ratified by salwa. The missing record at the time is a factory process gap (section 21) |

**(d) Human-authored prompts, labels, decisions and explanations.**

| Artifact | Evidence |
|---|---|
| Gold labels, `docs/agent-runs/phase-05/gold/gold-review-labels.csv` (220 pairs) | "I labeled the 220 pairs myself... Every label is my own decision." (phase 05 gate, manual change 1) |
| Every `human-gate.md` (decisions, approvals, ratifications) | Human-owned (`docs/agents.md` section 3). The phase 12 gate was "drafted" by the orchestrator "on the human's explicit instruction" (line 3), and the phase 16 gate holds "Human decisions recorded by the orchestrator" (line 3). The decisions are the human's, and some of the wording is the orchestrator's |
| Work orders, `prompt.md` | Phase 3 to 6 work orders are copied verbatim from the instructor's spec (each file's line 3). Phases 12 to 15 hold "The human's prompts... verbatim". Phase 2 is an orchestrator relay. Phases 10 and 11 were reconstructed from transcripts in `063eb5b` |
| Phase 3 notes | "Human authored: prompts, decisions, and this note." (phase 03 gate line 23) |
| Phase 0 gate note and `commit.txt` | Written or rewritten by the human on Oct 24 (phase 00 gate line 25) |
| `docs/course/**`, `LICENSE` | Instructor and human owned (`docs/agents.md` section 3) |

Recorded human actions that are not artifacts:

- Phase 4: the EMR smoke dry run.
- Phase 8: the bounded embedding ingestion.
- Phases 14 and 15: every plan, apply, deploy, smoke test and cleanup.
- Phase 14: the EMR account subscription, activated as the root user.
- Phases 7 and 8: checkpoint folders deleted in WSL.
- Phase 16: the disk cleanup.

These are in the respective gates.

**(e) Agent-generated and rejected.** This is not one of the spec's four categories. It is listed
so that no artifact is hidden. The phase 12 guard rewrite was reverted to its Phase 11 version (phase
12 gate lines 83-105), and its patch is kept as
[`docs/agent-runs/phase-12/guard-dangerous-L01.patch`](../docs/agent-runs/phase-12/guard-dangerous-L01.patch).

## 7. Hadoop pipeline

There are nine MapReduce jobs: `j01-dblp-extract`, `j02-source-normalize`,
`j03-exact-identifier-index`, `j04-exact-identifier-join`, `j05-blocking-key`,
`j06-candidate-join`, `j07-publication-team`, `j08-coauthor-pair-expansion` and
`j09-graph-candidate-export` (A1
[`hadoop-jobs.tsv`](../experiments/exp-a-pipeline-baseline/derived/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/hadoop-jobs.tsv)).
The code is in [`modules/hadoop/`](../modules/hadoop/). On EMR (A1), the jobs read 888611 input
records and exported 672529 records in 15 tables. The step took 780 s on 3 m5.xlarge instances. The
G7 replay ran locally on LocalJobRunner and reproduced 51 of 51 record counts, 42 of them non-trivial
([`docs/evaluation.md`](../docs/evaluation.md) sections 5.1 and 9). The per-job mapper and reducer
contracts are documented in [`docs/data-lineage.md`](../docs/data-lineage.md) and
[`docs/architecture.md`](../docs/architecture.md).

## 8. Entity resolution: method and evaluation

The code is in [`modules/entity-resolution/`](../modules/entity-resolution/). Matching uses three
paths: exact identifiers, deterministic bibliographic matching, and probabilistic scoring with an
LLM adjudication band. There are two policy versions. er-v2 adds a given-name guard (phase 11 gate,
decision 6). On the 212 decided gold pairs, er-v2 reaches precision 0.9886 [Wilson 0.9384, 0.9980]
and recall 0.8286 [0.7452, 0.8887] under `unresolved-as-not-merged`. er-v1 reaches precision 0.8878
and the same recall. The er-v2 figures are optimistic, because the guard was derived from the same
labels. The LLM adjudication path was not measured: the run used an all-abstain fake client. See
[`docs/evaluation.md`](../docs/evaluation.md) section 3 and
[`phase-16-results.md`](phase-16-results.md) section 2.

## 9. Spark graph and analytics

The code is in [`modules/spark/`](../modules/spark/). It is Scala 2.12 to match EMR 7.x, and it reads
only the Hadoop J09 export. There are 16 job groups, from canonical identity to export (A4
`spark-groups.tsv`). On EMR, attempts one to three failed and attempt four completed in 952 s
([`docs/evaluation.md`](../docs/evaluation.md) section 5.2). The local Phase 6 output passed every
referential-integrity and duplicate check in G2. It has 810 orphan work rows of 30656, and no cause
is recorded for them. The known small-graph suites passed: 55 tests across components, paths,
communities, bridges, k-core and temporal changes (evaluation section 4).

## 10. Storage architecture

The code is in [`modules/storage/`](../modules/storage/). The Spark run writes load manifests for
each store: `load-manifests/neptune.json`, `dynamodb.json`, `s3.json` and `s3-vectors.json` (A4
`raw/spark/reports/load-manifests/`). Phase 9 added five DynamoDB serving tables and a bounded
`CollaborationReadPort`. It reads DynamoDB for metrics and Neptune for edges and paths
(`docs/agent-runs/phase-09/agent-report.md` line 1477). The loaders have contract tests. **No cloud
load of the A4 run into Neptune or DynamoDB is recorded.** The course environment keeps
`neptune.enabled = false` and `serving = { run_id = null, snapshot = null }`
([`course.tfvars`](../infra/terraform/environments/course/course.tfvars) lines 71 and 92).

## 11. S3 Vectors and the optional OpenSearch tier

In Phase 8 the human ran the bounded ingestion. It embedded 25,091 vectors across five indexes, with
0 rejected and 0 duplicates. The retrieval smoke test passed 9 of 9 cases, on the first run and on
the idempotency rerun (`docs/agent-runs/phase-08/human-gate.md`, "Decision"). Those resources were
later deleted with `cleanup.sh` during Phase 14 (phase 14 gate line 19; agent report line 37: 11
actions, 25597 objects deleted). Re-ingestion into the Terraform-managed vector bucket is not
recorded. **OpenSearch is not implemented** (`infra/terraform/README.md` lines 202-207, cited in
[phase-15-results.md](../experiments/phase-15-results.md) section 5).

## 12. Runtime collaboration-analysis agents

The code is in [`modules/rag/`](../modules/rag/), with versioned prompts under
[`prompts/`](../prompts/). Query plans, evidence bundles and claim verification are implemented.
Retrieved text can never become deterministic evidence. Uncited, contradicted or unsupported claims
are never shown as verified. If no claim survives, the answer abstains. These rules are in
[`UnsupportedClaimSpec.scala`](../tests/contracts/src/test/scala/scholarchain/tests/adversarial/claims/UnsupportedClaimSpec.scala),
requirements R-ADV14-SRC, -CITE, -TEXT and -COMPOSE. The course configuration sets no LLM model ID
(`llm_model_ids = []`, `course.tfvars` line 82), so **no model-generated answer exists in the cloud**.

## 13. Microservice architecture and API

The code is in [`modules/services/`](../modules/services/). Three deployable workloads share one
image: `api`, `ingestion` and `loader` (`course.tfvars` lines 76-80). The routes include `/healthz`,
`/readyz`, `/v1/query`, `/v1/evidence/{id}`, `/v1/jobs/{id}` (the `smoke-test.sh` header, lines
18-33) and the explain route (`ExplainApiSpec.scala`). See
[`docs/api-reference.md`](../docs/api-reference.md). The `api` service was never enabled in the
course environment (`api_service_enabled = false`, line 59). The comment at lines 51-54 says the
reason is cost. Every deployed record shows `api_service=none` (G7 `deploy-check.json`
`apiServiceValues`).

**Smoke-test gap.** The last `smoke-test.sh` runs were on 2026-11-19: two PASSED runs, both logging
"api service not enabled; HTTP checks skipped". No smoke test was run after the 13 deploys that
followed. By the human's stage 2 decision, this gap is covered by the API fixture suites replayed in
stage 3, and it is stated as such here. The suites are `HttpIdempotencySmokeContractSpec`,
`ContractExamplesSpec`, `QueryApiSpec`, `EvidenceApiSpec` and `ExplainApiSpec`. They passed in
stage 3 with 0 failures. Their pass counts are recorded in one place only, the [README](../README.md) section "Deployment and smoke
test". The fixture suites run the API in process or over loopback. They do not exercise a deployed
endpoint, and **the deployed endpoint is not enabled**.

## 14. Terraform architecture

The tree is under [`infra/terraform/`](../infra/terraform/), with `course` and `prod` environments
(see [`docs/architecture.md`](../docs/architecture.md)). The first course plan had 190 resources to
add (phase 14 gate). Plans were applied only through `deploy.sh` against `PLAN-APPROVED` lines. G7
checked 23 deploy records: 13 DEPLOYED, 4 FAILED and 6 REFUSED. All 13 DEPLOYED records come from an
approved plan, with 0 tfplan mismatches ([`docs/evaluation.md`](../docs/evaluation.md) section 9).

## 15. Build, deployment, experiment and reproduction automation

`sbt check` is the definition of done. The phase 16 gate records "3656 reported, 3655 succeeded,
0 failed, 1 canceled" (gate line 97). In stage 3 (2026-11-28) the orchestrator ran
`sbt -batch clean check` in the WSL clean clone `~/scholarchain-final` at `e6f66a1`: rc=0, 10 test
blocks, 3662 succeeded, 0 failed, 1 canceled, no `[error]` lines, total time 1164 s (wall time
27 min 18 s). The output is not archived in the repository; the record is the
[README](../README.md) section "Stage 3 replays". This build is outside G7, so the G7 record stays
FAILED as frozen. The stage 3 `--skip-sbt` run of `scripts/check.sh` failed only SHELLCHECK on
seven experiment files, which the human accepted as cosmetic. The full `scripts/check.sh` result is
**not obtained**: its run at `91137e7` failed 11 gates because of silent on-disk corruption, not
code (section 23). An independent CI final gate, the GitHub Actions workflow
`.github/workflows/final-gate.yml` (push to `main` and `workflow_dispatch`; `ubuntu-latest`, Java 17
Corretto, sbt; `sbt clean check`, `scripts/check.sh --require-all-tools`, and Terraform
`fmt -check`, `init -backend=false` and `validate` per root; no secrets, no AWS calls), **passed**
on the first attempt at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3`, run
<https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>, every step green:
`sbt clean check` 22m55s, `scripts/check.sh --require-all-tools` 16m52s, and the Terraform fmt,
init and validate checks for course, prod and state-backend. The source is the human's report of
the CI run (`docs/agent-runs/phase-17/human-gate.md`, "Final gate CI result"); the repository is
private, the run was not read independently, and the job log is not archived in the repository.
This CI run is the clean-checkout result of the final gate.

**Evaluation replays run at the manifest's pinned commit, not at HEAD** (human decision,
2026-11-28). The validator's stage 30 refuses a HEAD that differs from `code.commitSha` outside
`experiments/**`, `docs/agent-runs/**` and `releases/**`, so after the phase 17 documentation commit
every phase 16 dry run at HEAD is refused with code 30. At each manifest's last compatible commit,
the stage 3 dry runs of G1, G2 and G6 (`fc441b4`) and G5 (`e3f7337`) printed `DONE status=PASSED`.
G7 at `fc441b4` was refused at VERIFY-INPUTS: the live `deploy/course` evidence tree has grown to
25 records since the pin, so its digest no longer matches. That is input drift; the frozen G7
`raw/SHA256SUMS` still verifies, and the manifests are not re-pinned. The procedure is in the
README, Exercise 2. The operational scripts are in [`scripts/`](../scripts/), and the executor rules are in
`docs/agents.md` section 6. The evaluation runner is
[`experiments/_eval/run.sh`](../experiments/_eval/run.sh). Every derived table of A1 to A4, B1 and
B2 was rebuilt byte-identically in a fresh clone for this report (section 26).

## 16. Security and threat model

See [`docs/threat-model.md`](../docs/threat-model.md). The recorded controls are:

- secrets only by Secrets Manager ARN;
- agents denied `.env` and credential reads by `guard-dangerous.sh`;
- the deployer role denied secret reads (the `smoke-test.sh` header, lines 39-43);
- a permissions boundary.

The accepted residual risks include:

- one shared API key with no per-caller binding (phase 11 gate, decision 3);
- PowerUserAccess reach through existing resources (phase 12 gate, decision 1a);
- private VPC addresses kept in the Experiment A raw logs ([phase-15-results.md](../experiments/phase-15-results.md)
  section 4.3).

## 17. Elasticity experiments

Experiment B2 shows one EMR TASK scale-out and one scale-in:

- the request row came 197 s after the first step started;
- provisioning took 273 s after the request;
- the release came 207 s after the steps ended.

B1 failed to scale because the Spot service-linked role was missing. `hadoop.reducers-16` fails in
both B runs, by human decision a kept failure. No ECS, embedding-worker or query-load scaling was
measured (Experiments C and D not run). See [`docs/evaluation.md`](../docs/evaluation.md) sections 6
and 7.

## 18. Retrieval and answer evaluation

**Not evaluated.** `eval-retrieval` and `eval-answer-quality` are manifests of kind `not-evaluated`,
approval pending (phase 16 gate lines 13 and 36). The reason is that the serving path was never
enabled, so no retrieval results and no answers exist. There are no graded relevance labels. The
benchmark answers are marked `NEEDS_INDEPENDENT_HUMAN_REVIEW`
([`phase-16-results.md`](phase-16-results.md) sections 4 and 5).

## 19. Agentic factory evaluation

G6 counted the following over `docs/agent-runs/` at `9565ab2`, with no model involved:

- first-pass acceptance 18 of 33 units (17 of 32 without the orchestrator);
- 44 BLOCKED-ON events;
- 151 reviewer findings (1 critical, 41 major, 109 minor);
- 35 repair iterations.

R3 (21), R6 (14) and R7 (133) are unconfirmed pattern counts, not metrics. R8 has one confirmed
human rewrite. Section 6.1 above corrects two points that the counts cannot see: the phase 12
rejection, and the seven reconstructed phase 16 repair records. See
[`docs/evaluation.md`](../docs/evaluation.md) section 8.

## 20. Cost analysis

There are no billed figures in the repository. Every number below is an estimate or a bound.

| Item | Estimate (USD) | Bound (USD) | Source |
|---|---|---|---|
| A1 (Hadoop and Spark attempt two) | 2.16 | 5.00 | A1 `summary.json`; phase 15 gate line 95 |
| A2 (Spark attempt one) | 1.08 | 5.00 | A2 `summary.json` |
| A3 (Spark attempt three) | 1.45 | 5.00 | A3 `summary.json`; phase 16 gate line 132 |
| A4 (Spark attempt four) | 1.45 | 5.00 | A4 `summary.json`; phase 16 gate line 144 |
| B1 | 1.45 | 2.50 | B1 `summary.json`; phase 15 gate line 157 |
| B2 | 1.45 | 2.50 | B2 `summary.json` |
| Sum of the six run estimates | 9.04 (derived here: 2.16 + 1.08 + 4 x 1.45) | none | |
| Phase 16 evaluations G1 to G7 | 0.00 (local) | 0.00 | phase 16 gate line 14 |
| Phase 8 embedding ingestion | UNPRICED; "well under the 25 dollar budget" by published Titan pricing | 25 | phase 08 gate lines 63 and 89 |

The formula is hourly estimate x (MAX_WALL_MINUTES + idle timeout / 60) / 60. For example, A is 0.72
x 90 / 60 = 1.08 per arm, and B is 0.97 x 90 / 60 = 1.455
([phase-15-results.md](../experiments/phase-15-results.md) section 4.4).

These costs are not estimated in any committed file:

- the idle-out cluster recreations (phase 15 gate, about five clusters);
- the Phase 14 apply windows;
- NAT time (the gate quotes "about 33 dollars a month while it runs", phase 15 gate line 3);
- the standing course environment.

**NAT gateway, final state.** By the human's stage 2 decision, `nat_mode = "single"` stays in the
committed `course.tfvars` (line 46) as the final state. One NAT gateway accrues an hourly charge plus
a per-GB data-processing charge for as long as it exists, until cleanup. The repository's own
estimate is "about 0.045 USD per hour plus data" and "about 33 USD per month"
([`infra/terraform/README.md`](../infra/terraform/README.md) line 93). That file labels its prices
as "UNVERIFIED us-east-1 list-price estimates" (line 87). It is a list-price estimate, not billed
cost. The phase 15 agent report says "The NAT has been on since 2026-11-19" (line 266). Derived
here, as an illustration and not a measurement: at 0.045 USD per hour, the hourly part alone is
about 1.08 USD per day (0.045 x 24), before data processing. See
[`docs/service-limits.md`](../docs/service-limits.md) section 9.

The course budget is 25 USD (phase 12 gate line 31). The committed `course.tfvars` comments estimate
that a running API with ALB, Fargate, Neptune and NAT would "exceed the 25 USD course budget several
times over" (lines 51-54), which is why the API stayed off. Whether actual spending stayed within
budget cannot be determined from the repository.

## 21. Failures and incident analysis

Every failure below is kept as its own record. None was edited away.

- **Experiment A Spark attempts one to three.**
  - Attempt one (A2) failed after 20 s, because its Hadoop export predated the Phase 9
    author-affiliations table.
  - Attempt two (A1) failed after 248 s with an EMR-only analyzer conflict on a LeftOuter join. It
    did not reproduce on Apache Spark 3.5.0. The EMR log shows a planner rule from Amazon's fork
    (phase 16 gate line 18; `docs/agent-runs/phase-16/agent-report.md`, WO-16-S1).
  - Attempt three (A3) failed with the same analyzer error on the next join. Its sealed stderr ends
    before the failure, so the cause rests on the gate record (line 137).
  - Attempt four, with FreshJoins applied to all 132 joins, completed. That is one EMR observation.
- **Experiment B attempt one, the Spot role.** The account lacked AWSServiceRoleForEC2Spot, so the
  Spot TASK node was never granted (B1 `scaling.tsv` line 2). The fix is commit `5d8bbdbf`, and B2
  scaled. Account-level prerequisites like this one, and the EMR service subscription that had to be
  activated as root in Phase 14 (phase 14 gate, "Problem one"), are outside Terraform.
- **Disk floors and workstation limits.**
  - The Phase 3 Crossref full-download path refuses when free disk space is under 60 GB, and it fails
    closed when free space cannot be read (`prompt-orchestrator-datasets.md` line 82;
    `datasets/scripts/lib.sh` lines 215-223).
  - No such floor guards the local Spark reproduction runs: `grep` finds no free-space check in
    `scripts/*.sh`. In WO-16-S1 those runs filled C: to 190 MB free, and WSL could no longer start
    bash (phase 16 agent report line 101). The Apache 3.5.6 comparison "did not complete, because
    the disk filled". The 3.5.0 reproduction directory was removed in the human's disk cleanup, so no
    local artifact of it remains (gate line 18).
  - Separately, the first G7 attempt ended when WSL was killed for low memory (`d0b570f`; gate line
    58).
  - Earlier, the human deleted 2.2 GB of Spark checkpoints (phase 07 gate) and three more checkpoint
    folders (phase 08 gate).
- **Hook false positives.** `guard-dangerous.sh` matches command text, so harmless text was blocked
  repeatedly:
  - an `echo` containing "AWS tag exclusion" (phase 02 agent report line 101);
  - "AWS account ID" in an edit (phase 03 `repair-01-datasets.md` line 9);
  - rsync `.env` excludes and AWS budget wording (phase 04 gate item 7);
  - an AWS word in a heredoc writing `.tf` files (phase 09 agent report line 1676);
  - "aws spend" and "apply" in prose (phase 12 `repair-01.md` line 180);
  - any command text naming `run-embedding-ingestion.sh` (phase 16 gate line 45);
  - a read-only `sed -n` of `scripts/smoke-test.sh`, blocked as SCRIPT-EXECUTOR while this report
    was written.

  The workaround each time was the Write or Edit tool. The Phase 12 attempt to fix precision with a
  shell lexer opened real bypasses (1 critical, 7 major findings) and was reverted (section 6). The
  false positives remain a known limit (phase 06 gate line 57; phase 07 gate line 71; phase 13 gate line 149).
- **Factory process gap: an unrecorded constitutional change.** Commit `374a534` (2026-11-19)
  added a DynamoDB delete and batch-write block rule to `.claude/hooks/guard-dangerous.sh`, a
  `factory-engineer` path, without a phase gate record. Its commit message ("Add phase 14 prompt
  and agent report files") does not mention the change. It was made on the human's instruction and
  only tightens the hook. It was ratified retroactively by salwa on 2026-11-28
  ([`docs/agent-runs/phase-14/human-gate.md`](../docs/agent-runs/phase-14/human-gate.md) line 57).
  The lesson: the rule that constitutional changes need a recorded human ratification
  ([`CLAUDE.md`](../CLAUDE.md), "Orchestration rules") was upheld by review after the fact. No check
  in the repository flags a hook diff that has no gate record.
- **Other recorded failures.**
  - Phase 14: the three apply blockers (EMR subscription, the SSE-KMS bucket policy, a leftover
    DynamoDB table name), the dashboard `flatten()` error, and an EMR bootstrap timeout (phase 14
    gate).
  - Phase 15: five idle-out cluster recreations and two run-script bugs (phase 15 gate).
  - Phase 16: the G2 and G6 tool failures, and the G7 timing assertion ([`docs/evaluation.md`](../docs/evaluation.md)
    sections 4, 8 and 9).

## 22. Threats to validity

See [`docs/evaluation.md`](../docs/evaluation.md) section 12. In short:

- n=1 for every cloud measurement;
- confounded A and B configurations;
- one bounded corpus and one instance type;
- er-v2 measured on the labels its guard came from;
- G2 audits the local Spark output, not A4;
- the G6 metrics are regex proxies.

## 23. Limitations

- Not deployed or not exercised in the cloud: the API service, a Neptune load and query, a DynamoDB
  serving load of a Spark run, an LLM answer, and retrieval over the current vector bucket. The
  minimum acceptance items "graph loaded into Neptune", "runtime services execute a graph plus vector
  RAG workflow" and "LLM returns evidence-backed claims" (spec lines 2849, 2852 and 2853) are shown only
  through tests and fixtures, not in a deployed environment.
- Not implemented: OpenSearch. There is no SQS embedding queue. The Phase 8 design is a
  manifest-driven queue ([phase-15-results.md](../experiments/phase-15-results.md) section 5).
- Not run: Experiments C, D, E and F, and a Spark burst.
- Not evaluated: retrieval (G3), answer quality (G4) and LLM adjudication quality (G1).
- Known data limitations (human decisions of 2026-11-28, no code change, no rerun; section 3 and
  [`docs/threat-model.md`](../docs/threat-model.md) T8):
  - **Crossref abstracts** remain under publisher or author copyright. The pipeline keeps them;
    they are retained only for research and course evaluation and are not redistributed.
  - **ORCID records** came from the ORCID public API, under its non-commercial terms, and were used
    for a non-commercial course project. The manifest's Public Data File pin was not the source
    actually used.
- Open:
  - the G7 record stays FAILED as frozen. A clean-checkout `sbt -batch clean check` passed in
    stage 3 outside G7 (section 15), and G7 cannot be re-executed against the current evidence root
    because its pinned deploy-records input has drifted (23 records at the pin, 25 now);
  - evaluation replays must check out each manifest's last compatible commit; at HEAD they are
    refused with code 30 (section 15);
  - the full `scripts/check.sh` result is **not obtained**. On 2026-11-28/29 the full
    `bash scripts/check.sh` at `91137e7` in the WSL clean clone failed 11 gates because of silent
    on-disk corruption, not code: 5 of the 2001 clone files (`experiments/README.md`,
    `experiments/_contract/lib/manifest-rules.jq`, `run-record-rules.jq`, `schema-subset.jq` and
    `experiments/_contract/examples/query-load.pending.json`) no longer matched their git blobs,
    although they had passed at the earlier `--skip-sbt` run; the sbt launcher's cached jars failed
    with `NoClassDefFoundError: sbt/internal/util/Terminal$` after an earlier passing
    `sbt clean check`; and on the Windows disk one git object (commit `9749e5b8`) became corrupt
    after a clean clone had copied it intact. The 5 evidence-archive digests and the 6 local
    `SHA256SUMS` files verified. The hardware question is unresolved (human-reported,
    2026-11-29): two scheduled memory-test runs logged no result, and the second ended in a
    shutdown; chkdsk C: is clean; the SSD reports healthy. Protections in place: the repository is
    verified on origin, `git fsck` runs before every push, and the final gate runs in CI;
  - the CI final gate passed at commit `5f29c6d788af0ef79926e693a8bcb23e474bf0f3` (run
    <https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410>), but only as the
    human reported it: the repository is private, the run was not read independently, and the
    job log is not archived in the repository (section 15);
  - `uv` is not installed and the `terraform` MCP server failed to connect in stage 3, so the
    `aws-api`, `aws-docs` and `terraform` MCP servers were unavailable;
  - two wall-clock-bound tests in `DownstreamTimeoutSpec`;
  - no smoke test after 2026-11-19, a gap covered by the API fixture suites (section 13);
  - `rollback.sh` has never been executed;
  - the `374a534` guard change, now ratified retroactively (sections 6.1 and 21).

## 24. Lessons learned

Each lesson below is tied to a record.

1. **A local engine is not the cloud engine.** The Spark failure did not reproduce on Apache Spark
   3.5.0 or 3.5.6, and it took two EMR attempts to fix (sections 9 and 21). One bounded cloud
   diagnostic early on would have cost less than the local reproductions that filled the disk.
2. **Idle timeouts and human approval latency interact.** Five clusters idled out while plans,
   scripts or lineage were being fixed (phase 15 gate). A dry run plus an approval took longer than
   the 30-minute idle timer.
3. **Account prerequisites need their own checklist.** The EMR subscription and the Spot
   service-linked role were not in Terraform, and each one cost an attempt.
4. **Text-matching guards trade precision for safety, and loosening them is risky.** The false
   positives were tolerable. The lexer rewrite that tried to remove them weakened true positives and
   was reverted.
5. **Keeping failed runs makes the record trustworthy.** Every failed run (A1 to A3, B1, the G2, G6
   and G7 attempts) is sealed and committed, and the derived tables rebuild byte-identically.
6. **Pattern metrics need a human in the loop.** R1's proxy missed a rejected phase. R3, R6 and R7
   could not be reported as metrics without confirmation.

## 25. Reproduction and cleanup

The reproduction commands are in the [README](../README.md) and the [runbook](../docs/runbook.md).
The local, AWS-free replays used for this report are in section 26. Cleanup is human-only through
`scripts/cleanup.sh` (`docs/agents.md` section 6, permission deny). Two committed records relate to
it:

- the Phase 14 cleanup of the Phase 8 resources: dry runs first, then 11 actions and 25597 objects
  deleted (phase 14 agent report line 37);
- the Terraform-mode usage (`cleanup.sh --terraform-env`, script header lines 117-122).

**Final infrastructure state.** By the human's stage 2 decision, the committed `course.tfvars`
keeps `emr.cluster_enabled = true` (line 114) and `nat_mode = "single"` (line 46), and they are
documented as the final state:

- `emr.cluster_enabled = true` makes Terraform create the long-running, idle auto-terminating EMR
  cluster that `scripts/run-bounded-pipeline.sh` uses
  (`infra/terraform/modules/emr/variables.tf` line 138). The cluster terminates itself after 1,800 s
  idle, with a 180-minute lifetime bound (`course.tfvars` lines 111-112). A later course plan
  re-adds a cluster that has terminated, as the phase 15 recreations show (phase 15 gate line 40).
  The human confirmed on 2026-11-28 that no EMR cluster is running. No AWS call was made for this
  report.
- `nat_mode = "single"` keeps one NAT gateway with one elastic IP in the first public subnet
  (`course.tfvars` lines 39-41). It accrues hourly and per-GB charges until cleanup, about 33 USD per
  month at the repository's UNVERIFIED list-price estimate (section 20).

Cleanup is planned after grading. Until then the NAT gateway keeps accruing charges.

Contributions: the project is a solo project ([phase-15-results.md](../experiments/phase-15-results.md)
section 5, the human's statement). The human architect wrote the prompts, labels, decisions and
ratifications, and ran every cloud action. The agents' roles are in section 6.1.

## 26. Commands replayed for this report

Run on 2026-11-29 by documentation-engineer, locally, with no AWS call.

| Command | Result |
|---|---|
| `bash .claude/hooks/validate-agent-files.sh` (WSL) | `RESULT: PASS - 267 passed, 0 failed, 0 warnings` |
| `sha256sum -c --quiet SHA256SUMS` in all 15 run `raw/` directories (WSL) | all OK |
| `collect.py` with the six A and B runs, written to the scratchpad (WSL) | tsv byte-identical to the G5 rerun; JSON identical apart from `archives` |
| `derive.py --run-dir` for A1, A2, A3, A4, B1 and B2 in a fresh clone of HEAD (WSL) | exit 0 each; 94 derived files byte-identical |
| `experiments/_eval/run.sh --manifest experiments/eval-perf-elasticity/manifest.json --phase 16` (dry run, WSL) | refused at VERIFY-INPUTS, code 2: `SCHOLARCHAIN_EVIDENCE_ROOT` not set (the archives are outside the repository) |
| `git shortlog -sne HEAD`; `git log --grep=Co-Authored-By`; `git show 374a534` | as cited in section 6.1 |
| `sbt -batch "contractTests/testOnly ...UnsupportedClaimSpec" "services/testOnly ...QueryApiSpec ...EvidenceApiSpec ...ExplainApiSpec"` (Windows) | **failed before any test ran**: sbt project loading stopped with `NoClassDefFoundError: scala/collection/compat/MapViewExtensionMethods$` during dependency resolution of `project/project`. Superseded by the stage 3 replay below |

Stage 3 replays (2026-11-28), run by the orchestrator in the WSL clean clone `~/scholarchain-final`
at `e6f66a1` unless a commit is named, and recorded in the [README](../README.md) section "Stage 3
replays". documentation-engineer did not run these itself.

| Command | Result |
|---|---|
| `sbt -batch clean check` | rc=0, 3662 succeeded, 0 failed, 1 canceled, 10 test blocks, no `[error]` lines |
| `sbt -batch "testOnly *HttpIdempotencySmokeContractSpec *ContractExamplesSpec *QueryApiSpec *EvidenceApiSpec *ExplainApiSpec *UnsupportedClaimSpec"` | rc=0, 6 suites, 66 tests, 66 succeeded, 0 failed |
| `bash scripts/check.sh --skip-sbt` | all gates ok except SHELLCHECK on seven experiment files (accepted as cosmetic by the human); the full local `check.sh` result is not obtained (section 23); the CI final gate passed at `5f29c6d` (human-reported, section 15) |
| `experiments/_eval/run.sh ... --phase 16` dry runs at HEAD | every evaluation REFUSED, code 30 |
| the same dry runs at the last compatible commit | G1, G2, G6 at `fc441b4` and G5 at `e3f7337`: `DONE status=PASSED`. G7 at `fc441b4`: REFUSED at VERIFY-INPUTS, code 2 (deploy-records drift). G3 and G4: REFUSED at KIND, code 2, by design |

documentation-engineer replayed the last-compatible-commit computation with git only on 2026-11-28
(README, Exercise 2).
