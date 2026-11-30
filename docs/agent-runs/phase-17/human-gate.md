Phase 17 human gate

Written by the orchestrator on the human's explicit instruction. Each decision below is the human's, quoted or restated from the human's messages of 2026-11-28 and 2026-11-29. Later stages append here.

Stage 2 decisions (recorded 2026-11-28)

Evidence gaps were filled from transcripts and git log only, marked RECONSTRUCTED, commit 063eb5b88e23f3e569d484d88f05c25e25d794e4. The documentation set was written by documentation-engineer, commit e6f66a105e38a4d510234f0f4b24c66753188868.

Human checks before stage 3, reported by the human on 2026-11-28:
- Two corrupt git objects (blobs 1df923b4 and 28d4ad33, for IdentityResolution.scala and BridgeJob.scala) were repaired. git fsck is clean, and main is pushed.
- chkdsk C: is clean, with zero bad sectors.
- The WSL Corretto 17 JDK was reinstalled.
- No EMR cluster is running.
- The evidence root and local runs were backed up to S3 under evidence-backup/ and local-runs-backup/.
- The WSL disk is not to be compacted or toggled again.

Commit 374a534 was ratified retroactively in docs/agent-runs/phase-14/human-gate.md.

Final infrastructure state: course.tfvars keeps emr.cluster_enabled = true and nat_mode = "single". These are documented as the final state, with the NAT cost stated. Cleanup is planned after grading.

Stage 3 decisions (recorded 2026-11-28)

Decisions 1 to 5 are numbered as the human numbered them.

Decision 1, accepted cosmetic ShellCheck findings. Option A: per-file accepted findings in scripts/check.sh. None of the seven files is edited, because each is bound by a frozen experiment approval. The bindings are BIND-TOOLS in experiments/_eval/run.sh and code.loadGeneratorPaths for the evaluation tools, plus toolVersions.importScriptSha256 recorded in both frozen exp-b runs for the importer. Accepted, by file and code:
- experiments/_eval/tests/test-run.sh: SC2034
- experiments/eval-er-gold/tools/test-tools.sh: SC2115, SC2034
- experiments/eval-factory-metrics/tools/test-tools.sh: SC2034
- experiments/eval-graph-correctness/tools/test-tools.sh: SC2034
- experiments/eval-perf-elasticity/tools/test-tools.sh: SC2034
- experiments/eval-reproducibility/tools/test-tools.sh: SC2100, SC2034. The four SC2100 hits, at lines 17 to 20, are false positives on run-ID strings such as A1=exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4. ShellCheck's suggested $((..)) rewrite would break them.
- experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh: SC2034

Decision 2. Evaluation replays happen at each manifest's pinned commit, or the last compatible commit after it, not at HEAD. The manifests stay unpinned. G7 (eval-reproducibility) input drift is recorded: the live evidence tree deploy/course has grown since the pin (sha256 2b950d9a… against pinned 418396df…), so a G7 dry run is refused at VERIFY-INPUTS. Its frozen raw results still verify.

Dataset licenses, confirmed by salwa on 2026-11-28 from the provider pages fetched that day (docs/data-lineage.md section 3.1):
- OpenAlex: CC0 1.0.
- ORCID (decision 3): the records came from the public API under its non-commercial terms, used for a non-commercial course project. The manifest's Public Data File pin was not the source actually used. No rerun.
- Crossref (decision 4): metadata facts and Crossref-generated data are CC0. Abstracts remain under publisher or author copyright, are retained only for research and course evaluation, and are not redistributed. This is a known limitation and a threat-model item. No code change and no rerun.
Decision 5: the license findings are confirmed, and dataset-engineer updates the manifest license fields accordingly.

Smoke-test gap: no smoke-test.sh run after 2026-11-19. It is covered by the API fixture suites replayed in stage 3. The deployed endpoint is not enabled. rollback.sh stays documented as never executed.

Demonstration is video only, recorded by the human from docs/demo-script.md after stage 4. Instructor and TA access is granted.

Stage 3 local replays observed by the orchestrator (WSL clean clone ~/scholarchain-final at e6f66a1, 2026-11-28):
- sbt -batch clean check: rc=0, 3662 tests succeeded, 0 failed, 1 canceled, no [error] lines.
- API fixture suites (HttpIdempotencySmokeContractSpec, ContractExamplesSpec, QueryApiSpec, EvidenceApiSpec, ExplainApiSpec, UnsupportedClaimSpec): 6 suites, 66 tests, 66 passed, 0 failed.
- scripts/check.sh --skip-sbt, provider cache cleared: every gate passed except SHELLCHECK (the seven findings accepted above). TERRAFORM-VALIDATE passed for 3 roots.
- Evaluation dry runs at the compatible commits: G1, G2 and G6 at fc441b4 PASSED. G5 at e3f7337 PASSED. G7 REFUSED on the deploy/course input drift only.

Stage 3 commit 91137e73910c0198342221d1232398e620539238 (2026-11-28).

Storage incident during the final gate (observed by the orchestrator 2026-11-28/29, read-only checks):
- The full bash scripts/check.sh at 91137e7 in ~/scholarchain-final failed 11 gates. The cause is silent on-disk corruption, not code.
- 5 of 2001 clone files no longer matched their git blobs, with timestamps unchanged: experiments/README.md, experiments/_contract/lib/manifest-rules.jq, experiments/_contract/lib/run-record-rules.jq, experiments/_contract/lib/schema-subset.jq, and experiments/_contract/examples/query-load.pending.json. The same files had passed in the --skip-sbt run about 30 minutes after the clone.
- The sbt launcher failed with NoClassDefFoundError sbt/internal/util/Terminal$, after an earlier passing sbt clean check.
- On the Windows disk, git object 9749e5b8 (a commit) became corrupt after the clone had copied it intact. The human repaired it: the corrupt objects were moved aside to ../corrupt-objects, and the orchestrator observed git fsck rc=0 on the Windows repository on 2026-11-29.
- The evidence archives (5 digests) and the 6 local SHA256SUMS files verified.
- A hardware fault (RAM or SSD) is suspected and is being tested by the human. The full check.sh result is recorded as not obtained.

Human decision, 2026-11-29: the final gate gets a second, independent path. A GitHub Actions workflow, .github/workflows/final-gate.yml (owner infra-engineer under docs/agents.md section 2; the human named build-engineer, and the orchestrator routed the work to the owner), runs on push to main and on manual dispatch, on ubuntu-latest with Java 17 Corretto and sbt. It runs sbt clean check, scripts/check.sh, and terraform fmt -check and validate for each root with no backend. It uses no secrets, makes no AWS calls, and adds no new scripts. The human pushes it after the repository is confirmed safe on origin.
- The run URL and job log are recorded here and in the release manifest as final gate evidence, next to any local result.
- The local rerun happens after the hardware tests pass. It uses a fresh clone, cleared sbt and coursier caches, and a file-by-file blob hash check before and after each gate.

README prerequisite (human decision, 2026-11-29): a Windows clone needs git config --global core.longpaths true before checkout.

Final gate CI result (reported by the human, 2026-11-29):
- Run: https://github.com/salwam2459/scholarchain-cloud/actions/runs/46311464410, workflow final-gate, job "final gate (sbt check, check.sh, terraform validate)".
- Commit: 5f29c6d788af0ef79926e693a8bcb23e474bf0f3 (origin/main at the time of the run, confirmed by the orchestrator with git fetch).
- Result: passed on the first attempt, every step green.
- Step durations: sbt clean check 22m55s; scripts/check.sh --require-all-tools 16m52s; terraform fmt check passed; terraform init (no backend) and validate passed for each of the three roots.
- The repository is private, so the orchestrator could not read the run through the unauthenticated GitHub API (HTTP 404), and the github MCP server did not connect in this session. The run facts above are the human's report. The job log is not yet archived in the repository.
- This CI run is the clean-checkout result of the final gate. No local full check.sh result is claimed.

Hardware question (reported by the human, 2026-11-29): unresolved.
- Memory test: two scheduled runs. Neither logged a result, and the second ended in a shutdown.
- chkdsk C: is clean, and the SSD reports healthy.
- Protections in place: the repository is verified on origin, git fsck runs before every push, and the final gate runs in CI on a GitHub-hosted runner.

Stage 4 started 2026-11-29 on the human's instruction.

Stage 4 results (2026-11-29):
- test-engineer final run: it cites CI run 46311464410 at 5f29c6d as the clean-checkout result, on the human's report, and gives a static inventory of tests/**: contractTests 54 suites and 613 tests, sparkFixtureTests 13 suites and 63 tests, 676 in all. Both projects run inside sbt clean check. No supplementary local run was made, because only JDK 21 is installed on Windows and WSL is read-only.
- code-reviewer final read-only review: the first verdict was REQUEST_CHANGES with six minor findings. Four went to documentation-engineer (stale ShellCheck and clone-repair wording, the deliverables evidence status, manifest line citations), one to infra-engineer (the check.sh header comment) and one to dataset-engineer (the Crossref verify_step text). All six were repaired, and the re-review verdict is APPROVE with no findings.
- Stage 4 repair commit: 794b5bef25cb6773f16e38b88e8df3d2c644a0b8.
- Risks the reviewer carried forward, not defects: tfsec is advisory in check.sh (no --strict); shellcheck comes unpinned from apt; SC_ACCEPTED codes apply to the whole of each frozen file; the CI job log is not archived; the hardware fault is unresolved.

Second final gate CI run, at 794b5be (2026-11-30):
- Run https://github.com/salwam2459/scholarchain-cloud/actions/runs/46341403859, reported by the human as all steps green.
- Job log archive downloaded by the human to C:\Users\majee\ci-logs-794b5be.zip, sha256 3c78c32a45ec95d142d5b76db216e1309bc6cea99e030ecd4666d7f0a0dd601a. The orchestrator recomputed the hash, unpacked the archive read-only and observed:
  - checkout of 794b5bef25cb6773f16e38b88e8df3d2c644a0b8
  - sbt clean check: 10 test projects, 3662 succeeded, 0 failed, 1 canceled, no [error] lines; contractTests 613/613, sparkFixtureTests 63/63
  - scripts/check.sh --require-all-tools: DONE status=PASSED failed=0 skipped=none
  - terraform validate: "Success! The configuration is valid." for environments/course, environments/prod and bootstrap/state-backend
  - no occurrence of the AWS account ID anywhere in the log
- The archive stays outside the repository; this record holds its hash. The first run's (46311464410) log archive was not captured.
- The earlier line "the CI job log is not archived" now applies to the first run only.

Stage 3 AWS and tooling replays, run by the human on 2026-11-30 in setup A: WSL disk read-write, clean clone at 794b5bef25cb6773f16e38b88e8df3d2c644a0b8, evidence root $HOME/scholarchain-evidence. As reported by the human:
1. plan.sh course at image tag 661cccc: DONE add=2 change=2 destroy=0 replace=1, plan_sha256 dc7dcf810da6d1a25c2754cd2d156d0f725b7036a1f6df4ff021accdd1e3b2a6, evidence plan/course/20261130T023715Z-794b5bef25cb. The human states the differences are the transient EMR cluster, the Spot group, the scaling policy and their dashboard and alarm references. This is the documented final state with no cluster alive, and nothing else differs from the deployed stack. The plan is recorded for evidence only and is not approved for apply.
2. package.sh course --artifacts jobs: DONE status=BUILT jars=3, sha256 84027dff…dc52, eae035b0…3833, 5598b1cb…9c2e. These are identical to the 2026-11-28 build. Evidence package/course/20261130T025210Z-794b5bef25cb. The WSL sbt launcher cache was corrupt and was replaced first.
3. run-bounded-pipeline.sh dry run against the last cluster id: DONE mode=dry-run aws_calls=0. Gap found: a fresh clone has no datasets/downloads, so the README bounded-run section must give the dataset retrieval command to run first. This is not yet fixed and is owned by documentation-engineer.
4. run-experiment.sh (exp-a manifest, phase 16): refused as expected, validator code 30, DONE status=REFUSED exit=2.
5. cleanup.sh --terraform-env course dry run: DONE mode=dry-run status=NOT_READY resources=252 deletes=206 refusals=18 preserved record holders 23, destroy_plan_sha256 d3215e362e49498f9f779296face1a76c68684ded7804122f939e62394b4244b, aws_mutations=0. Evidence cleanup-terraform/course/20261130T024258Z-dry-run. This is the D20 pre-cleanup inventory; the real cleanup runs after grading.
6. claude mcp list:
   - Claude Docs and Google Drive connected.
   - github pending approval and missing GITHUB_PAT; it is not used.
   - aws-api and aws-docs need uv, already recorded.
   - terraform (docker) pending approval.
   - /agents is removed in this Claude Code version. The 18 agent files and 6 hook files are listed in C:\Users\majee\claude-agents-hooks.txt (sha256 49059e2fc9dbb2eaa5719845f0ca6dafd810b8ce8e737a84fd000f1c0500f9d7).
   - /hooks shows 7 hooks on 4 events, screenshot C:\Users\majee\claude-hooks.png (sha256 c2150d5e5327f773f83590efe78aead8b3f49d8e79afa57b9fa46da3ea2459cb).

Correction to the storage incident list above: deploy-engineer identified 5 local SHA256SUMS files under the evidence root, one per evidence archive. Five are identified and verified. The earlier count of 6 is not supported by an identified file.

Release manifest decisions (orchestrator defaults, which the human did not change when instructing the manifest to be written): account ID redacted in committed records; release ID course-final-794b5bef25cb; archive-evidence.sh not run for this release.
