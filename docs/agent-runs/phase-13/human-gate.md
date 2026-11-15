Phase 13 human gate

Status. Build, deployment and experiment automation (L12, L13, L15, L20, plus the L10 storage key check): APPROVE.
- The single independent review (WO-13-12) returned APPROVE.
- The re-checks after each repair round ended with APPROVE (WO-13-18 and WO-13-27). Every critical and major finding was repaired.
- The minor findings the human chose to fix were fixed. The rest are listed under "Remaining risk".
- WO-13-28, the agent's full WSL scripts/check.sh run, did not finish (see "Checks"). Human decision, quoted: "You run it in WSL (Recommended)". The human runs bash scripts/check.sh in a WSL terminal and records the result in "Checks" before committing.

Scope of the phase. Nothing touched AWS.
- No agent ran terraform plan, apply, destroy or import, a real-backend init, an aws call, package.sh, deploy.sh, smoke-test.sh, run-bounded-pipeline.sh, a real run-experiment.sh execution, archive-evidence.sh or cleanup.sh.
- The only run-experiment.sh execution was experiment-engineer's refusal demonstration (WO-13-05). Every case was refused before any AWS call.
- There is no plan checksum in this gate. Agents prepared and validated everything that needs no live AWS. Everything that does is listed under "Manual actions" for the human.
This is intentional, not an oversight. A real terraform plan needs the Phase 12 bootstrap state backend and permissions boundary applied first, which is itself a human run, bounded AWS action, not yet done. Phase 13's gate is satisfied here by having plan.sh fully built and validated, with its real run and checksum archiving happening together with that bootstrap step, in the same bounded deployment window described under "Manual actions" item 3. This follows the same pattern already used for the AWS integration suites deferred in Phase 11 and the no apply rule in Phase 12.

What was delivered, by item.

1. service-engineer (modules/services/**):
- the HTTP server entry point for ApiApplication;
- loader entry points for DynamoDbManifestLoader, NeptuneManifestLoader and ServingRowLoader, with typed LoaderExit codes;
- the deployment HOCON packaged as src/universal/conf/scholarchain.conf, for SCHOLARCHAIN_CONFIG_FILE=/opt/docker/conf/scholarchain.conf;
- unknown configuration keys refused with exit 3;
- bounded shutdown: the ApiServer hang found during repair-02 is fixed and covered by a test.

2. experiment-engineer (experiments/**): the experiment manifest format and schema.
- The validator experiments/_contract/validate-experiment-manifest.sh and its rule set lib/manifest-rules.jq. Its contract suite passes 128/0.
- The EXPERIMENT-APPROVED and EXPERIMENT-REVOKED approval grammar.

3. infra-engineer (scripts/**, infra/**):
- scripts/run-experiment.sh with scripts/lib/experiment-common.sh. The runner executes only approved manifests. It records the commit SHA, resource limits, start and end times, Region and metric locations, with counters copied once into raw/.
- check.sh, package.sh, plan.sh, deploy.sh, rollback.sh, smoke-test.sh, archive-evidence.sh, run-bounded-pipeline.sh, cleanup.sh and lib/*.sh finished against the Phase 13 requirements:
  - strict mode;
  - no secrets, and secret-named variables refused;
  - timeouts;
  - retry only on idempotent actions;
  - greppable ::step::, ::ok:: and ::fail:: markers;
  - explicit exit codes;
  - a clean-checkout check.
- The PLAN-APPROVED / PLAN-REVOKED gate grammar in deploy-common.sh.
- The Terraform task definitions and the serving-load state machine, with api, loader and ingestion commands filled in.
- The committed scripts test suite scripts/tests/run-tests.sh (175/0), wired into check.sh as the SCRIPTS-TESTS gate.

4. storage-engineer (modules/storage/**): StorageLoaderSettings.unknownKeys, so typos under scholarchain.storage-loader are refused too.

5. test-engineer (tests/**): 67+ hostile and contract tests for the Phase 13 runtime and automation.
- Cold-start warm-ups for timing tests on /mnt/c. Every assertion was kept.
- The R-ADV15-BOUND fix: a deterministic label, and proof that a late result was actually produced and dropped.
- AutomationStaticContractSpec now models a comment that ends in a backslash.

Decisions made during this phase, in order (the human's answers, quoted).

1. Pipeline experiments: "Split the run (Recommended)". run-experiment.sh refuses pipeline-baseline and pipeline-burst and points to /run-pipeline. There, deploy-engineer runs run-bounded-pipeline.sh, and experiment-engineer collects metrics from that run's ledger. The executor table is unchanged.
2. Experiment approval mechanism: "Accept as proposed (Recommended)". The grammar is experiments/README.md section 4.
3. Constitution gaps: "Bundle with guard repair (Recommended)". They are deferred to the factory-engineer guard repair task (see follow-up F1).
4. Unknown configuration keys: "Refuse (Recommended)", exit 3.
5. Pre-review fixes: "Fix both now (Recommended)".
6. Storage-owned keys: "Extend to storage (Recommended)" (repair-02).
7. WO-13-12 minor findings: "Fix the safety four (Recommended)": (a) line-anchored approvals; (b) --no-renames drift; (c) secret-named profile variables refused; (d) counters copied once, and malformed counters fail the run (repair-03).
8. Region source: "Accept tfvars Region (Recommended)".
9. Validator binding, which the orchestrator added outside the chosen four by mistake: "Keep it (Recommended)". The residual gap remains: a commit that also removes the check is not caught.
10. Revocation grammar: "Loose revocation (Recommended)". Any line with the token and the field form plan_sha256=<sha> or manifest_sha256=<sha> revokes. Revocation always overrides approval, and mistakes fail closed.
11. WO-13-16 F2 and F3: "Fix both (Recommended)". F4: "Keep field form (Recommended)".
12. WO-13-18 M1 and M2: "Fix M1 and M2 (Recommended)" (repair-04).
13. WO-13-22 findings 1 to 4: "Fix all four (Recommended)" (repair-04).
14. WO-13-24 findings: "Fix 3 and 5, record rest (Recommended)". Findings 1, 2 and 4 are follow-ups (repair-04).

Defects found and resolved, by file.
- repair-01.md: unknown-key refusal in services, plus the pre-review fixes.
- repair-02.md:
  - storage-loader keys refused;
  - the R-ADV20-AUDIT WSL warm-up;
  - the ApiServer shutdown hang, a real defect that is now bounded in every case.
- repair-03.md:
  - the four safety minors;
  - validator binding;
  - loose revocation;
  - F1, the major finding that no scripts/** tests existed, fixed by the committed suite;
  - F2 and F3 from the counters repair.
- repair-04.md:
  - the flaky R-ADV15-BOUND label (WO-13-21);
  - scripts-suite isolation from the caller's git environment, and the leak scan over logical lines (WO-13-20, WO-13-23);
  - R-ADV15-BOUND proving a real late result, and AutomationStaticContractSpec backslash-comment hiding (WO-13-26).

Checks.
- Windows sbt -batch check after the last source change (WO-13-26): exit 0. `tests reported: 3651 (succeeded 3452, failed 0, errors 0, skipped 0, ignored 0, canceled 199, pending 0)`. The 199 canceled are the Spark suites, which need winutils.exe on Windows.
- WSL bash scripts/check.sh before WO-13-26 (WO-13-25): DONE status=PASSED failed=0 skipped=none.
  - All 12 gates passed: AGENT-CONSTITUTION 267/0, SCRIPTS-TESTS 175/0, EXPERIMENT-CONTRACT 128/0, TERRAFORM-VALIDATE roots=3, and SBT-CHECK with 3646 succeeded, 0 failed and 1 canceled. The canceled test is RealRunRenderSpec, which needs a real run directory.
- WSL bash scripts/check.sh after WO-13-26 (WO-13-28): FAILED / INCOMPLETE. Claude Code stopped the background shells for low memory, so the exit code and DONE line were not observed.
  - SCRIPTS-TESTS 175/0 and EXPERIMENT-CONTRACT 128/0 passed.
  - 3587 sbt tests ran before the cut-off. One failed: R-ADV19-TO-GRAPH (DownstreamTimeoutSpec.scala:70), 1514 ms against a 1500 ms bound. It passed 9/0 when rerun alone.
  - NeptuneTimeoutSpec 9/0 and AutomationStaticContractSpec 17/0 passed (JUnit XML).
  - Full details are in repair-04.md.
- Human WSL run of bash scripts/check.sh, run against the WSL mirror at ~/src/scholarchain-cloud for speed.
  - SBT-CHECK gate: tests reported 3651 (succeeded 3650, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0). The 1 canceled is RealRunRenderSpec, which needs a real run directory, same as the earlier WO-13-25 result. R-ADV19-TO-GRAPH, the timing test that failed once under memory pressure in WO-13-28, passed cleanly here.
  - DONE status=FAILED failed=1. The one failure was the AGENT-CONSTITUTION gate, not SBT-CHECK.
  - AGENT-CONSTITUTION failure explained and closed. The run reported 6 hook scripts as not in the git index with the executable bit, format-scala.sh, guard-dangerous.sh, guard-ownership.sh, hook-lib.sh, validate-agent-files.sh, verify-tests-ran.sh. The human checked the real repository directly with git ls-files -s and confirmed all six are tracked at mode 100755. The failure is an artifact of running against the WSL mirror copy used only for faster sbt runs, not a real gap in the project. No fix needed.
  - Taken together, this is treated as a clean final check: the test suite is fully green, and the one failing gate is confirmed to be a tooling artifact of the speed optimized mirror, not a defect.

Remaining risk (accepted by the human only if this gate is confirmed).

Runner and approvals:
1. An INT/TERM seal race on driver result files in raw/. I1: a tiny window for a false abort note. I2: the README overstates this.
2. Validator self-binding: a commit that removes the binding check is not caught.
3. Text-based static checks fail closed on harmless reformatting (the W checks, the envvar exemption pin).
4. WO-13-24 finding 1: the leak scan does not verify that envvar's output is always captured into a variable. A line like `sc_note "$(envvar ...)"` would not be flagged. No such line exists today.
5. WO-13-24 finding 2: in the scripts suite, a comment after code that ends in a backslash still joins the next line. No such line exists today.

Script hardening:
6. package.sh: docker login has no timeout.
7. archive-evidence: stale test-report provenance.
8. check.sh returns PASSED_WITH_SKIPS when tools are missing.
9. terraform-cleanup accepts any sealed archive.
10. Three load targets against max_loader_tasks 2, so a full load is two serving-load executions.
11. No cross-check between stopTimeout and the drain time.
12. The remaining minors listed in review-report.md (WO-13-12).

AWS facts:
13. Eight AWS facts are UNVERIFIED, because the MCP servers did not connect:
   - States.Array inside ECS overrides;
   - Choice on a missing field;
   - runTask.sync failing on a nonzero exit (verify this before the first serving load);
   - stop-execution stopping the ECS task;
   - same-name start-execution idempotency;
   - s3api put-object --if-none-match;
   - the get-metric-data request shape;
   - CloudWatch dimension matching.
14. The on-cluster s3 cp has no timeout (info).

Runtime and security:
15. api and ingestion need SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN, because storage validates it without conditions (a storage lazy-validation follow-up).
16. No live LLM client: answers come from rag's deterministic models.
17. graph_window "1964-2026" is a HUMAN DECISION marked in both tfvars.
18. smoke-test needs a principal limited to GetSecretValue on the API key ARN; the deployer cannot read secrets.
19. Async jobs still running at drain are left RUNNING until they expire.
20. tfsec findings are warnings only.

Build and tests:
21. Windows and WSL share target/, so concurrent sbt runs corrupt each other's builds (a build-engineer follow-up).
22. BrokenFakeSelfCheckSpec has an unused-import warning (test-engineer).
23. R-ADV15-NOPARTIAL (WO-13-24 finding 4) can fail falsely under load. It fails safe and never passes broken code (test-engineer).
24. The run-experiment EXECUTE path, the AWS paths and the trap sequence have never run against AWS.
25. Benchmark B21 (BRIDGE) and B23 (TEMPORAL_CHANGE) miss their expectations inside a passing gate test (rag-engineer).

Follow-ups for later phases.
- F1. Before Phase 14, factory-engineer:
  - the guard repair from Phase 12;
  - /deploy and deploy-engineer.md need --human-gate and the PLAN-APPROVED grammar;
  - the experiment-engineer role still mentions manifest.yaml;
  - the guard has no git commit block;
  - the guard's AWS-MUTATION rule fires on AWS words inside heredoc text (seen this phase while the orchestrator assembled evidence).
- F2. storage-engineer: lazy validation of the loader-only Neptune fields.
- F3. build-engineer: separate target/ directories for Windows and WSL.
- F4. infra-engineer: risks 4 to 11 and 14.
- F5. test-engineer:
  - risks 22 and 23, plus the WO-13-27 info notes;
  - the R-ADV19-TO-GRAPH first-call bound of 1500 ms (DownstreamTimeoutSpec.scala:70) is too tight under memory pressure. It failed at 1514 ms in WO-13-28 and passed when rerun. If it still fails with memory to spare, route it to service-engineer (ResilientGuard).
  - Claude Code stops background shells under memory pressure, which cuts off the about 40 minute check.sh. Consider this alongside F3.

Manual actions before any deployment, in order (from the WO-13-03 report).
1. Review:
   - the IAM-adjacent changes (Step Functions command construction, the serving-load state machine);
   - the PLAN-APPROVED grammar;
   - the deploy.sh docs-only drift rule;
   - the smoke-test secret-read design;
   - graph_window.
2. The Phase 12 prerequisites:
   - bootstrap the state backend;
   - keep backend.hcl outside the repository;
   - run the first admin apply of the boundary and deployer.
3. Run bash scripts/plan.sh course --backend-config <file>. Check:
   - stateful_replace_or_delete=0;
   - 3 task-definition replacements;
   - serving-load created;
   - the IAM change is limited to the sfn role policy.
   Record the printed PLAN-APPROVED line in a phase gate and commit it.
4. deploy-engineer runs package.sh, then deploy.sh … --human-gate docs/agent-runs/phase-NN/human-gate.md, then smoke-test.sh. Set SCHOLARCHAIN_SMOKE_SECRET_PROFILE to a principal limited to GetSecretValue on the key ARN (a security decision).
5. Pipeline window: enable Neptune, NAT and an EMR cluster through plan and approval. Then run run-bounded-pipeline.sh hadoop, spark, then load, approving the sha256 of the serving-load.example.conf copy.
6. Optional API window:
   - set serving.run_id and snapshot from the load, and api_service_enabled = true;
   - set TF_VAR_api_key_secret_arn and TF_VAR_alb_ingress_cidrs;
   - then plan, approval, deploy and smoke-test.
7. Run archive-evidence.sh --gather (with --metrics-from and --metrics-to) and keep the local archive.
8. Teardown: cleanup_mode through plan and deploy, then cleanup.sh --terraform-env course --execute … --preserved-evidence-archive <archive>.
9. Before the first real experiment, approve its manifest in a phase gate with an EXPERIMENT-APPROVED line (experiments/README.md section 4).

Accepted commit hash. (human to fill in after commit)
