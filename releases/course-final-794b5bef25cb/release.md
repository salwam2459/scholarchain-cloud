# Release course-final-794b5bef25cb

Recorded by deploy-engineer on 2026-11-30. Write-once. The machine-readable record is
`release.json` in this directory. `SHA256SUMS` covers both files.

## 1. What this release is

This record documents an existing deployment. It is not a new apply. deploy-engineer ran no
deploy.sh, package.sh, smoke-test.sh, rollback.sh or archive-evidence.sh for it. The course
environment runs the image built from `661cccc9b342e799eee067b9374d6624077fd973` and deployed
on 2026-11-28. The release source commit is `794b5bef25cb6773f16e38b88e8df3d2c644a0b8`.
`modules/**`, `infra/**`, `build.sbt`, `project/**`, `docker/**`, `prompts/**`, `compose.yaml` and
the control plane are unchanged between the two commits.

Decisions (docs/agent-runs/phase-17/human-gate.md:116): the account ID is redacted in committed
records, the release ID is `course-final-794b5bef25cb`, and archive-evidence.sh is not run for this
release.

## 2. Commits and diffs

| Role | Commit |
|---|---|
| Release source | 794b5bef25cb6773f16e38b88e8df3d2c644a0b8 |
| Parent, on origin/main | 5f29c6d788af0ef79926e693a8bcb23e474bf0f3 |
| Deployed image and planned commit | 661cccc9b342e799eee067b9374d6624077fd973 |
| HEAD at deploy (records the plan approval) | 872dcecdb9fe7bd6d829109243a48f123f3ee2f3 |

- 5f29c6d..794b5be: 9 files, +166/-89. The files are README.md, datasets/dataset-manifest.yaml (line 904 text),
  docs/agent-runs/phase-17/human-gate.md, docs/architecture.md, docs/data-lineage.md,
  docs/deliverables.md, docs/runbook.md, reports/final-report.md and scripts/check.sh (header comment).
- 661cccc..794b5be also changes these paths:
  - .github/workflows/final-gate.yml (new, CI only)
  - the dataset manifest license fields
  - scripts/check.sh: 7 SC_ACCEPTED entries from 91137e7, per phase 17 stage 3 decision 1. They affect the lint gate only and have no runtime effect.
  - experiments/**, docs/**, README.md and reports/**

## 3. CI

| Commit | Run | Result | Job log |
|---|---|---|---|
| 5f29c6d | https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410 | Passed on the first attempt (human report). sbt clean check took 22m55s, check.sh --require-all-tools took 16m52s, terraform fmt passed, and init/validate passed for 3 roots. | Not captured |
| 794b5be | https://github.com/salwam2459/scholarchain-cloud/actions/runs/46341403859 | All steps green (human report). The orchestrator verified the log, see below. | Archived outside the repo, ci-logs-794b5be.zip, sha256 3c78c32a45ec95d142d5b76db216e1309bc6cea99e030ecd4666d7f0a0dd601a |

What the orchestrator verified in the 794b5be job log (docs/agent-runs/phase-17/human-gate.md:89-98):
- The checkout is 794b5be.
- sbt clean check ran 10 test projects: 3662 succeeded, 0 failed, 1 canceled, and there were no [error] lines. contractTests 613/613, sparkFixtureTests 63/63.
- check.sh printed `DONE status=PASSED failed=0 skipped=none`.
- terraform validate succeeded for environments/course, environments/prod and bootstrap/state-backend.
- The log contains no account ID.

deploy-engineer recomputed the zip hash and it matches.

## 4. Deployment (course)

- Environment `course` (ephemeral), root `infra/terraform/environments/course`, Region us-east-1. Account
  redacted. In the plan metadata, account equals caller_account.
- Plan sha256 `4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1`, recomputed from
  plan.tfplan. Approved at docs/agent-runs/phase-15/human-gate.md:170 (review text at line 169) on 2026-11-28, in commit 872dcec.
- Plan summary: add 2, change 6, destroy 0, replace 4 (the api, ingestion and loader task definitions and the EMR
  scaling policy), stateful replace or delete 0, IAM 1 and security 1 (the sfn role policy), high cost 2
  (the EMR cluster and the Spot task group).
- Deployed 2026-11-28T21:51:19Z with `DONE status=DEPLOYED`. VERIFY-TASK-DEFINITIONS and VERIFY-IMAGE passed.
- Image `scholarchain-course/services:661cccc9b342e799eee067b9374d6624077fd973`, digest
  `sha256:536095e5eda1db3a12d04ffd33d0849ef1932113eaf8c0808684ad994392d5ad`, 140246559 bytes, OCI
  index. Tags are immutable.
- Task definitions: `scholarchain-course-api:19`, `scholarchain-course-ingestion:19`,
  `scholarchain-course-loader:19`. No API service is enabled (`api_service=none`).
- Previous recorded release: deploy/course/20261128T175930Z-3a04249993cb. It was planned at 73fd727, with plan
  cdef897f6152b98763a893eb0b388efe2e366c25618ee342f2e20f0b8d6f4511, digest
  sha256:db84717787b31f40d7eda0fe90babe19fc965df98ffef141d186a5eabde514c1 and revision 18.
- Live AWS state was not re-verified for this record. Stage 2 records that no EMR cluster is running
  (docs/agent-runs/phase-17/human-gate.md:13).
- The source evidence lives in the WSL evidence root. The sha256 of each file is listed in
  `release.json` under `deployment.evidenceFiles`. deployed.json is
  fc522ed2a92a6db5e8dbcdd34fe102b4aa5b9b7d4f503fd241db5fb5683124dc. It is not copied here because it
  contains the account ID.

## 5. Job JARs

Built at 872dcec (package/course/20261128T214018Z-872dcecdb9fe). The 2026-11-30 rebuild at 794b5be
(package/course/20261130T025210Z-794b5bef25cb) produced the same three sha256s.

| JAR | Bytes | sha256 |
|---|---|---|
| scholarchain-hadoop-0.1.0.jar (Scala 3.3.6) | 12038217 | 84027dffb6b352907cd03381ce0ce6a35bbcbae4bd78966e7c00b733e6c6dc52 |
| scholarchain-entity-resolution-0.1.0.jar (Scala 3.3.6) | 12813976 | eae035b0b23a58f9e43d397881270be4d461f4e5074d4cfcf3a0578f7e2d3833 |
| scholarchain-spark-analytics-0.1.0.jar (Scala 2.12) | 3543057 | 5598b1cb6fe9100c33f512d6dc205b9a6e4bd99e5871391412343a4360bf9c2e |

## 6. Evidence archives

There are five SHA256SUMS files, one per archive (docs/agent-runs/phase-17/human-gate.md:114). For every archive, the
.tar.gz.sha256 file matched a fresh sha256sum, and its SHA256SUMS passed `sha256sum -c`.

| Archive | tar.gz sha256 | SHA256SUMS sha256 (lines) |
|---|---|---|
| 20261122T175956Z-exp-a-close-p15 | 6fcd793fc5da9c09e615258d19f828a875d2ce0974457883a3cba8d5a70d188c | ae3af6fda1b4855d7b3f980e38b6f6d2c8e697faa8b4fecfed8cd7948358253e (104) |
| 20261123T045420Z-exp-b-a1-p15 | 8649563a8e79b8c3450f64f72a5fca4825d9b79b13ab67c218aca8d760dc0808 | 89affbf83dc14f74f47890ed06d7adb880dd6cc08f261b3ff6fe3a64f4249692 (53) |
| 20261123T183629Z-exp-b-a2-p15 | 0aebd054b18f9e67598889243fefb9ebdefa7f58edd2e43cb7fe6ba9fdc0f289 | b55dfb3c372d2d6817b830a3894cb25bd79954b312c85ce22f787a7f629ea64e (51) |
| 20261128T225300Z-exp-a-a3-p15 | 3894d874a464891b11898696a538696c2b283c049ef67cfc19c8a0e995429b91 | da22a1b41f8e02a037189acb7ef52e71c355f9e9708aebc8487194bc32a29184 (32) |
| 20261128T225308Z-exp-a-a4-p15 | 4f9730bfadbd2059d7e9f122d16ebcaafa4848d49ad9b85d0233af2dd5546d72 | 7afc273ff5dec915f9c2875a6dfb319e3edb4b622cc87b23a33daa9ab00fc277 (77) |

## 7. Datasets (datasets/dataset-manifest.yaml)

| Source | Snapshot | Checksum | License |
|---|---|---|---|
| dblp | 2026-11-05 (UNVERIFIED) | sha256 8868153cf225c4071fd65035556e10798ee1be67022a7726e14cdff2b1b76878, md5 d60b639854632d9839a840226b705e51, dtd 2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6 (UNVERIFIED) | CC0-1.0, VERIFIED 2026-10-31 |
| openalex | null (full file PENDING_DOWNLOAD) | subset works.jsonl 37729f1a3c72ef632cee09e8a93dc1995712d73d003731e139000f359f589d59 | CC0-1.0, VERIFIED 2026-11-28 |
| orcid | null (full file PENDING_DOWNLOAD) | subset minimized.jsonl 0d7fa48675413d0bc7b60ada1af9636a90a34516cf1f45965342a3b3dbacd10c | LicenseRef-ORCID-Public-APIs-Terms-of-Service, VERIFIED 2026-11-28 |
| crossref | null (full file PENDING_DOWNLOAD) | subset works.jsonl 1d012fab9f983cbc95fbf472d829e31877c0e6dd6dafb7a29b459a8e4cf90dbd | LicenseRef-Crossref-Metadata-Reuse-Terms, VERIFIED 2026-11-28 |

The pipeline snapshot is `dblp-2026-11-05`. The n=50 DOI slice has sha256 8fed3a275e3be1b4708ce4c4eecfe88c90969bb273913ed78e130cfc89017830.

## 8. Frozen runs

There are 15 runs. `release.json` holds the full manifest sha256s, the approval and freeze commits, any revocations and the
raw/SHA256SUMS digest of each run.

| Run | Outcome | Approval line | Freeze commit |
|---|---|---|---|
| exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4 | partial | phase-15 gate:95 (revoked p16:133) | 1cc6208 |
| exp-a-pipeline-baseline.20261121T211814Z.fae3f2d19dde | partial | phase-15 gate:95 (revoked p16:133) | 502ffcf |
| exp-a-pipeline-baseline.20261128T180612Z.a59ba1fdfbd7 | partial | phase-16 gate:144 | 456d156 |
| exp-a-pipeline-baseline.20261128T215155Z.a5c95a68edee | partial | phase-16 gate:144 | 6169813 |
| exp-b-hadoop-burst.20261123T032448Z.bd4b91da4d47 | partial | phase-15 gate:157 | 2d969cc |
| exp-b-hadoop-burst.20261123T144255Z.019d29e6c024 | partial | phase-15 gate:157 | 47489d7 |
| G1 eval-er-gold.20261124T151054Z.491b3ec2584a | succeeded | phase-16 gate:52 | 4cbb555 |
| G2 eval-graph-correctness.20261124T165139Z.b33b85284b5a | failed (kept) | phase-16 gate:53 | ed47aea |
| G2 eval-graph-correctness.20261124T183734Z.497fefdafd2d | succeeded | phase-16 gate:88 | fc441b4 |
| G5 eval-perf-elasticity.20261124T151506Z.6fae8de3090a | succeeded (superseded) | phase-16 gate:54 | 825e7a0 |
| G5 eval-perf-elasticity.20261129T005220Z.1131c9b7266a | succeeded | phase-16 gate:155 | e3f7337 |
| G6 eval-factory-metrics.20261124T151724Z.72f7b877c4f2 | failed (kept) | phase-16 gate:55 | bf2501b |
| G6 eval-factory-metrics.20261124T154049Z.a14188feecfa | succeeded | phase-16 gate:74 | 28a451e |
| G7 eval-reproducibility.20261124T122548Z.c969f345df61 | failed | phase-16 gate:34 | d0b570f |
| G7 eval-reproducibility.20261124T155002Z.f1d73ee1ccb9 | failed (the G7 record) | phase-16 gate:56 | cfddac4 |

G3 (retrieval) and G4 (answer quality) were not evaluated (docs/deliverables.md:325-326). The
attempt-three import record cites manifest 67fc3eda (the attempt-four approval) and code commit
9c1424d. This is recorded as observed.

## 9. Prompts and models

- Prompts:
  - answer-synthesis-prompt-v1 (request schema answer-synthesis-request-v1, output answer-draft-v1)
  - query-planner-prompt-v1 (request schema query-planner-request-v1, output query-plan-proposal-v1)
  - semantic-context-v1 (policy semantic-context-policy-v1)
- Policies: chunking-v1, scholarchain-document-v1, researcher-resolution-v1, metric-glossary-v1,
  embedding-input-v1.
- Embedding model `amazon.titan-embed-text-v2:0`. It is set in course.tfvars:81 and in the deployed task definitions. The version
  string is `embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1`.
- LLM model IDs: none. `llm_model_ids = []`, the core default is `__UNSET__`, and no task definition sets
  SCHOLARCHAIN_LLM_MODEL_ID. The test doubles are fake:scripted-llm-v1 and fake:planner-rules-echo-v1.

## 10. Tests (docs/agent-runs/phase-17/human-gate.md)

- WSL clean clone at e6f66a1, sbt clean check: 3662 succeeded, 0 failed, 1 canceled (line 47).
- API fixture suites: 6 suites, 66/66 (line 48).
- tests/** static inventory: contractTests 54 suites and 613 tests, sparkFixtureTests 13 suites and 63 tests, 676 tests in total (line 84).
- CI at 794b5be: 10 test projects, 3662 succeeded, 0 failed, 1 canceled; contractTests 613/613, sparkFixtureTests 63/63 (line 93).
- Last smoke test: smoke/course/20261119T045216Z-84991e1404f3 finished with `DONE status=PASSED failures=0`.

## 11. Replays of 2026-11-30 (run by the human)

The human ran these in setup A: WSL disk read-write, clean clone at 794b5be (docs/agent-runs/phase-17/human-gate.md:100-112).
`release.json` under `replays2026-11-30` lists the per-file sha256s.

1. plan.sh course at image tag 661cccc gave `DONE status=PLANNED add=2 change=2 destroy=0 replace=1`, with
   plan_sha256 dc7dcf810da6d1a25c2754cd2d156d0f725b7036a1f6df4ff021accdd1e3b2a6. Evidence is
   plan/course/20261130T023715Z-794b5bef25cb. This plan is evidence only and is not approved for apply. The deployed plan
   4f950b08... stays the deployment record.
2. package.sh course --artifacts jobs gave `DONE status=BUILT jars=3`, with the same three JAR sha256s. Evidence is
   package/course/20261130T025210Z-794b5bef25cb.
3. The run-bounded-pipeline.sh dry run gave `DONE mode=dry-run aws_calls=0` (cited by the gate only). It found a gap: the README
   bounded-run section lacks the dataset retrieval step for a fresh clone.
4. run-experiment.sh was refused as expected, with validator code 30 and `DONE status=REFUSED exit=2` (cited by the gate only).
5. The cleanup.sh --terraform-env course dry run gave `DONE mode=dry-run status=NOT_READY resources=252 deletes=206
   refusals=18 aws_mutations=0`, with 23 preserved record holders and destroy_plan_sha256
   d3215e362e49498f9f779296face1a76c68684ded7804122f939e62394b4244b. This is the D20 pre-cleanup inventory. Evidence is
   cleanup-terraform/course/20261130T024258Z-dry-run.
6. claude mcp list:
   - Claude Docs and Google Drive connected.
   - github is pending approval and has no PAT. It is not used.
   - aws-api and aws-docs need uv.
   - terraform (docker) is pending approval.
   Two related files are held by the human outside the repo, and deploy-engineer recomputed both hashes:
   - The agents and hooks listing, claude-agents-hooks.txt, sha256 49059e2fc9dbb2eaa5719845f0ca6dafd810b8ce8e737a84fd000f1c0500f9d7 (18 agent files, 6 hook files).
   - The /hooks screenshot, claude-hooks.png, sha256 c2150d5e5327f773f83590efe78aead8b3f49d8e79afa57b9fa46da3ea2459cb (7 hooks on 4 events).

## 12. Rollback

None. rollback.sh has never been executed.

## 13. Known gaps

- The log of the first CI run (46311464410) was not captured.
- There is no full local scripts/check.sh result (storage incident). The CI run at 794b5be passed check.sh.
- smoke-test.sh has not run since 2026-11-19. The API fixture suites cover the gap, and the deployed endpoint is not enabled.
- rollback.sh has never been executed.
- The hardware question is unresolved.
- The demo video link is pending and will get its own final commit.
- The README bounded-run section lacks the dataset retrieval step for a fresh clone. The owner is documentation-engineer, and it is not fixed in this release.
- Live AWS state was not re-verified for this record.
- G7 input drift is recorded. G3 and G4 were not evaluated.

## 14. How to verify

- `sha256sum -c SHA256SUMS` in this directory.
- Recompute each digest under `deployment.evidenceFiles`, `jobArtifacts`, `evidenceArchives` and
  `replays2026-11-30` from `$SCHOLARCHAIN_EVIDENCE_ROOT` with `sha256sum <path>`.
- Recompute each `runs[].rawSha256sumsSha256` with `git show HEAD:experiments/<id>/runs/<runId>/raw/SHA256SUMS | sha256sum`.
