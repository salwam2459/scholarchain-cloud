Phase 17 human gate

Written by the orchestrator on the human's explicit instruction. Each decision below is the human's, quoted or restated from the human's messages of 2026-11-28. Later stages append here.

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

Accepted cosmetic ShellCheck findings. Option A: per-file accepted findings in scripts/check.sh. None of the seven files is edited, because each is bound by a frozen experiment approval. The bindings are BIND-TOOLS in experiments/_eval/run.sh and code.loadGeneratorPaths for the evaluation tools, plus toolVersions.importScriptSha256 recorded in both frozen exp-b runs for the importer. Accepted, by file and code:
- experiments/_eval/tests/test-run.sh: SC2034
- experiments/eval-er-gold/tools/test-tools.sh: SC2115, SC2034
- experiments/eval-factory-metrics/tools/test-tools.sh: SC2034
- experiments/eval-graph-correctness/tools/test-tools.sh: SC2034
- experiments/eval-perf-elasticity/tools/test-tools.sh: SC2034
- experiments/eval-reproducibility/tools/test-tools.sh: SC2100, SC2034. The four SC2100 hits, at lines 17 to 20, are false positives on run-ID strings such as A1=exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4. ShellCheck's suggested $((..)) rewrite would break them.
- experiments/exp-b-hadoop-burst/tools/import-pipeline-evidence.sh: SC2034

Evaluation replays happen at each manifest's pinned commit, or the last compatible commit after it, not at HEAD. The manifests stay unpinned. G7 (eval-reproducibility) input drift is recorded: the live evidence tree deploy/course has grown since the pin (sha256 2b950d9a… against pinned 418396df…), so a G7 dry run is refused at VERIFY-INPUTS. Its frozen raw results still verify.

Dataset licenses, confirmed by salwa on 2026-11-28 from the provider pages fetched that day (docs/data-lineage.md section 3.1):
- OpenAlex: CC0 1.0.
- ORCID: the records came from the public API under its non-commercial terms, used for a non-commercial course project. The manifest's Public Data File pin was not the source actually used. No rerun.
- Crossref: metadata facts and Crossref-generated data are CC0. Abstracts remain under publisher or author copyright, are retained only for research and course evaluation, and are not redistributed. This is a known limitation and a threat-model item. No code change and no rerun.
dataset-engineer updates the manifest license fields accordingly.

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
- On the Windows disk, git object 9749e5b8 (a commit) became corrupt after the clone had copied it intact.
- The evidence archives (5 digests) and the 6 local SHA256SUMS files verified.
- A hardware fault (RAM or SSD) is suspected and is being tested by the human. The full check.sh result is recorded as not obtained.

Human decision, 2026-11-29: the final gate gets a second, independent path. A GitHub Actions workflow, .github/workflows/final-gate.yml (owner infra-engineer under docs/agents.md section 2; the human named build-engineer, and the orchestrator routed the work to the owner), runs on push to main and on manual dispatch, on ubuntu-latest with Java 17 Corretto and sbt. It runs sbt clean check, scripts/check.sh, and terraform fmt -check and validate for each root with no backend. It uses no secrets, makes no AWS calls, and adds no new scripts. The human pushes it after the repository is confirmed safe on origin.
- The run URL and job log are recorded here and in the release manifest as final gate evidence, next to any local result.
- The local rerun happens after the hardware tests pass. It uses a fresh clone, cleared sbt and coursier caches, and a file-by-file blob hash check before and after each gate.

README prerequisite (human decision, 2026-11-29): a Windows clone needs git config --global core.longpaths true before checkout.
