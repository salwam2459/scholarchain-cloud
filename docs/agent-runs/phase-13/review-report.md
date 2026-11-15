# Phase 13: code review

The orchestrator assembled this file on the human's explicit instruction ("Follow the standing evidence process"). This is the single independent read-only code-reviewer pass (WO-13-12), verbatim.

---

## WO-13-12 code review (code-reviewer, L14): Phase 13 working tree against HEAD f7f9a33

**Verdict: APPROVE.** I found no critical or major defects, so nothing needs to enter the repair loop. Every finding below is minor or info, and I checked each one against the cited lines. I could not run git, so I reconstructed the diff from the files and from the Phase 13 evidence: prompt.md, agent-report.md, test-report.md, repair-01.md and repair-02.md.

### Human decisions: the code matches all four
- **Pipeline split.** `scripts/run-experiment.sh:282-283` refuses `pipeline-baseline` and `pipeline-burst` and points to `/run-pipeline`. The script never calls `run-bounded-pipeline.sh`.
- **Approval grammar and checksum.**
  - The gate regex is at `experiments/_contract/validate-experiment-manifest.sh:198`.
  - `EXPERIMENT-REVOKED` takes precedence (`:195`).
  - The canonical sha is computed with `jq -S -c 'del(.approval)'` (`:164`).
  - The runner re-reads `cost_bound_usd` from the gate at HEAD (`run-experiment.sh:273-275`).
- **Unknown keys refused with exit 3, storage-loader included.** `DeploymentConfig.scala:100-105` adds `StorageLoaderSettings.unknownKeys`, and `StorageLoaderSettings.fromConfig` refuses unknown keys as well.
- **Constitution gaps.** These are deferred as decided and are listed below as info only.

### Item 1: WO-13-05 runner findings (all in `scripts/run-experiment.sh`)
None of these can trigger yet: no driver exists, so every non-pipeline kind is refused at `:286-287` before RUN-START.

| # | Real? | Severity | Evidence |
|---|---|---|---|
| 1 | Yes. `ARGS` failures (`:87`, `:218-230`) have no `::step::` line before them. | info | |
| 2 | Yes. `:259` passes only `ERROR`, `WARN` and `OK` lines through. The validator's `die` prints `REFUSED ...` (validator `:58`), so `:260` says "see the ERROR lines above" when there are none. | minor | |
| 3 | Yes. `--help` runs `trap - EXIT; exit 0` (`:221`) and prints no DONE line. | info | |
| 4 | Yes. An unexpected `set -e` failure before RUN-START becomes rc=2 at `:194-195` with no `::fail::` reason. | minor | |
| 5 | Yes. INT or TERM before RUN-START: `on_signal` exits 4 (`:185`), then `:195` maps it to 2/REFUSED. That is defensible, because no record exists yet, but the contract does not say so. | info | |
| 6 | Yes. `cp -- "$M" "$RAW/manifest.json"` (`:448`) ignores noclobber. The fresh `mkdir` at `:427` mitigates it. | minor | |
| 7 | Yes. `counters="$RAW/counters.json"` (`:463`) is handed to the driver (`:471`), which rewrites it during the run. That contradicts experiments/README.md:221 ("Nothing under raw/ is edited ... after it is written"). The final value is sealed, so no result is lost, but the contract is broken. | minor | Fix: keep the live file in `$work` and copy it into raw/ once. |
| 8 | Yes. `timeout --kill-after=60s` (`:480`) exits 137 when it has to send KILL. Only 124 counts as timed out (`:496`), so a cap overrun is recorded permanently as `failed` with exit 1, not `timed-out` with exit 3. The failure text does say "driver exited 137". | minor | Fix: treat 137 after the cap as exit 3. |
| 9 | Yes. `:391-396` checks the planned run ID's prefixes, but `:413-420` makes a new ID that is never checked. It is mitigated by create-only puts (`:171`), and the ID includes the timestamp and a hash. | info | |
| 10 | Yes. The Region comes from `aws_region` in tfvars at HEAD (`:313-316`) and is documented in the header. Needs the human to agree. | info | |
| 11 | Yes. `maxConcurrency` and `maxRetries` are only exported (`:469-470`), so enforcing them depends on the driver. | info | |

### Item 2: deploy.sh approval cannot be bypassed
I found no way for an unapproved plan or a dirty tree to get through:
- The clean tree is checked at `deploy.sh:110`.
- The checksum is checked on the copied plan, which is the file that gets applied (`:115-118`).
- The approval is read only from a tracked gate file at HEAD (`deploy-common.sh:177-181`).
- The environment and git_sha must match the record (`:197-198`).
- Every other gate comes from `terraform show -json` of the checksummed copy (`deploy.sh:132-148`), including `source_git_dirty == false` and image tag == planned commit.

The weaknesses are listed as findings below.

### Findings
- **[minor]** `scripts/lib/deploy-common.sh:185`, and the same prefix rule in the validator at `:198`.
  - **Failing input:** a gate line such as ``- REJECTED, superseded: `PLAN-APPROVED environment=course plan_sha256=<x> git_sha=<y> approver=human-architect approved_on=2026-11-20` `` is counted as an approval, because the record only has to follow a character that is not `[A-Za-z0-9_-]`.
  - **Impact:** a negated or quoted copy of the line plan.sh prints authorizes the apply. Only an explicit PLAN-REVOKED line overrides it.
  - **Owner:** infra-engineer (the validator: experiment-engineer).
- **[minor]** `scripts/lib/deploy-common.sh:160` and validator `:274`.
  - **Failing input:** a commit that renames `scripts/lib/x.sh` to `docs/agent-runs/phase-14/x.sh`. `git diff --name-only` with git's default rename detection prints only the new path, so the drift looks like docs only.
  - **Impact:** a code deletion is hidden from the drift rule.
  - **Fix:** add `--no-renames`.
  - **Owner:** infra-engineer (validator: experiment-engineer).
- **[minor]** `experiments/_contract/validate-experiment-manifest.sh:55`.
  - **Failing input:** `ALLOWED_DRIFT_RE` includes `experiments/`, so a commit after `code.commitSha` that weakens `experiments/_contract/**` (the validator itself) still passes stage 30 for an approved manifest.
  - **Impact:** the approval binds the manifest but not the validator that enforces it. The validator sha is recorded (`run-experiment.sh:436`), but the run is not refused.
  - **Owner:** experiment-engineer.
- **[minor]** Schema `experiment-manifest.v1.schema.json:111` (`envVar` accepts any `SCHOLARCHAIN_*` name) together with `run-experiment.sh:306-307` and `:328`.
  - **Failing input:** an approved manifest with `target.awsProfileFrom = "SCHOLARCHAIN_API_KEY"`. A hex or alphanumeric key passes the profile regex.
  - **Impact:** the key value is printed in the refusal "sts get-caller-identity failed for profile $profile". The aws CLI's own "profile (...) could not be found" message also reaches stderr, because `dc_awsj` stderr is not redirected at `:328`.
  - **Fix:** exclude the KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL and SESSION words, mirroring `DeploymentConfig.visible`.
  - **Owner:** experiment-engineer (schema), with infra-engineer for not echoing the value.
- **[minor]** `scripts/run-experiment.sh:181-186` and `:199-201`.
  - **Failing input:** INT during EXECUTE. `on_signal` sends TERM to the `timeout` process and exits 4 at once. `on_exit` then writes the record, computes SHA256SUMS, runs `chmod -R a-w` and uploads, without waiting for the driver. The driver can keep running for up to 60 s more and can still write to files it already has open.
  - **Impact:** the sealed checksums can disagree with the final bytes of an aborted run.
  - **Owner:** infra-engineer.
- **[minor]** `scripts/run-experiment.sh:473-479`, `:485`, `:494`, `:508`.
  - **Failing input:** the driver leaves a truncated `counters.json`, for example `{"requests": 5`. The jq error is suppressed (`2>/dev/null`, `|| true`), so no breach is reported. The file exists, so `:508` passes, and the run is recorded as `succeeded` with no budget proof. `{}` also passes, because missing counters are read as 0.
  - **Owner:** infra-engineer.
- **[minor]** `scripts/package.sh:180`.
  - **Failing input:** a stalled `docker login`. Only the aws side of the pipe is under `timeout`.
  - **Impact:** a cloud-facing step with no bound, against the automation requirement.
  - **Owner:** infra-engineer.
- **[minor]** `scripts/archive-evidence.sh:198-206`.
  - **Failing input:** run `--test-reports` after a checkout change, or after a Windows or WSL run that shares `target/`. Stale JUnit reports are copied and indexed as `sbt target/test-reports @ <HEAD sha>`.
  - **Impact:** the evidence claims a provenance it does not check.
  - **Owner:** infra-engineer.
- **[info]** `scripts/run-bounded-pipeline.sh:370`, `:372`, `:511`, `:513`. The on-cluster `aws s3 cp` steps have no `timeout`. I confirm this is low: the client cancels unfinished steps at MAX_WALL_MINUTES (header `:41`), and the cluster's max-lifetime halt also bounds them. Owner: infra-engineer.
- **[info]** `scripts/check.sh:217-221`, `:227-232`. When sbt, terraform or shellcheck is missing, the run is `PASSED_WITH_SKIPS` with exit 0, so the definition-of-done gate is non-fatal unless `--require-all-tools` is given. It is reported clearly. Owner: infra-engineer.
- **[info]** `scripts/lib/terraform-cleanup.sh:188-197`. Any sealed archive that contains a SHA256SUMS is accepted as the preserved evidence. Nothing checks that it is for this environment or holds the final reports. The script is human-only. Owner: infra-engineer.
- **[info]** `scripts/lib/serving-load.sh:70`. A config may list 3 targets, but course `max_loader_tasks = 2` (`course.tfvars:118`). The execution then starts and fails at `CheckLoaderBound` (`workflow/main.tf:76-81`). It fails closed but wastes a submit. Owner: infra-engineer.
- **[info]** `RuntimeSettings.scala:44` allows a drain of up to 110 s, while `compute/variables.tf:113` allows a stopTimeout of 25 to 120. Nothing checks stopTimeout > drain + `CloseBudgetMillis` (3000) + pool stop. The defaults (20 + 3.4 < 30) are fine. Owners: infra-engineer and service-engineer.
- **[info]** `stack/main.tf:58-63`. Because storage validates `neptune.load-role-arn` unconditionally, ingestion and the API can start only inside a Neptune window, which is a cost issue. Owner: storage-engineer (the optional lazy validation).
- **[info]** `StorageLoaderKeys.scala:40-51` (item 6).
  - I found no missed keys and no false refusals today. Storage readers read leaves with `get*` only.
  - The only `hasPath`/`getValue`/`getObject` uses are the two map sections (`EmbeddingQueueSettings.scala:185-197`, `StorageLoaderSettings.scala:665-697`), and their entries are then read by fixed logical names, so those names are recorded.
  - Residual risk: a future conditional read, a `getConfig` subtree read, or a getter whose first argument is not a String would be refused. That fails closed.
  - Owner: storage-engineer.
- **[info]** `.claude/hooks/guard-dangerous.sh`. A grep for "commit" finds no rule that blocks `git commit`. The PLAN-APPROVED and EXPERIMENT-APPROVED mechanisms therefore rest on "agents leave changes uncommitted" plus the ownership hook, not on a commit-level block. Owner: factory-engineer (deferred constitution task).
- **[info]** Constitution gaps, deferred by the human:
  - `/deploy` and the deploy-engineer role lack `--human-gate`. `deploy.sh:82-83` now refuses without it, which fails closed.
  - The experiment-engineer role mentions `manifest.yaml`.
  - Owner: factory-engineer.
- **[info]** Known low-risk notes, severities confirmed:
  - **No live LLM client:** info (rag-engineer, with a human decision).
  - **8 UNVERIFIED AWS facts:** minor. The one with real consequences is whether `runTask.sync` fails on a nonzero container exit (`workflow/main.tf:105-121`). If it does not, a loader exit of 4 or 5 would show as SUCCEEDED in `serving-load.sh:214`, so verify it before the first load (infra-engineer).
  - **graph_window "1964-2026":** info, human decision.
  - **Smoke-test secret profile** (`smoke-test.sh:201`, `:213`): info, a security decision for the human.
  - **Async jobs left RUNNING after the drain** (`ApiServer.scala:92-95`): info.
  - **Shared target/ between Windows and WSL:** info (build-engineer).
  - **DownstreamTimeoutSpec R-ADV19-TO-GRAPH flake:** info (test-engineer).

### Items 3 to 8: verified with no defects beyond the findings above
- **Item 3, automation requirements.**
  - Every top-level script uses `set -euo pipefail`. Local aws calls go through `timeout` wrappers (`deploy-common.sh:232`, `deploy.sh:166`, `smoke-test.sh:100`, `serving-load.sh:133`).
  - The only retry is the same-name `start-execution` (`serving-load.sh:168-172`).
  - The API key exists only in a mode-600 header file (`smoke-test.sh:210-223`).
  - DONE lines and exit codes are present; package.sh and smoke-test.sh refusals print no DONE line (info).
- **Item 4, Terraform.**
  - `api_service_enabled = false` in course (`course.tfvars:54`) and prod (`prod.tfvars:40`).
  - Commands are exactly `-main <class>`, enforced by `compute/main.tf:177-182`.
  - `States.Array` prefixes are validated to `[A-Za-z0-9._-]` (`workflow/variables.tf:172-185`). Per-run values are separate argv entries, and the Choice requires `s3://` and `run:v1:` prefixes, so no flag can be injected.
  - The serving-load timeout is `max_loader_tasks × task + 300` (`:60`).
  - RunTask is limited to the three families on the cluster (`:303-313`), and PassRole is conditioned on `ecs-tasks` (`:322-332`).
  - `SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN` is set only when Neptune exists (`stack/main.tf:63`). Plaintext HTTP is allowed only for persistent=false with narrow CIDRs (`:97-124`), which is info.
  - Unchanged and out of scope: the EMR step `Args.$` still takes whole command lists from the execution input (`workflow/main.tf:162`).
- **Item 5, runtime.**
  - **RequestDeadlines:** phase changes and interrupts share one lock, and the interrupt flag is cleared per exchange (`RequestDeadlines.scala:69-82`, `:112-130`).
  - **Oversize linger:** bounded by `within` (`JdkHttpTransport.scala:183`) and by the ≤ read-timeout check (`ApiSettings.scala:411-412`).
  - **Shutdown:** the first call always counts down in `finally` (`ApiServer.scala:103-114`), the close runs on a 3 s daemon thread (`:137-159`), and later callers are bounded (`:117-127`).
  - **LoaderMain:** exits 0 to 5 as documented. Location checks run at parse time (`LoaderMain.scala:160-173`, `:204-209`).
  - **Env-substitution filter:** `DeploymentConfig.scala:43-48`, `:121-122` uses `noSystem`, and core also uses `noSystem` (`ConfigLoader.scala:122`, `:130`). No config rendering exists. I found no path by which a secret reaches logs, other than the runner finding above.
- **Item 7, tests.**
  - The warm-ups assert 200 and keep every measured deadline (`ApiTestSupport.scala:468-482`, `OpsApiSpec.scala:105`).
  - NeptuneTimeoutSpec is stronger than before: it adds a no-added-latency assertion and no-resend checks (`:130-150`).
  - AutomationStaticContractSpec checks gate order only, by line position. It cannot prove a gate is unconditional (info).
- **Item 8, ownership.** Every changed path is inside its author's owned paths: modules/services is service-engineer's, modules/storage storage-engineer's, experiments/** experiment-engineer's, scripts/** and infra/** infra-engineer's, and tests/** test-engineer's. load-tests/ and releases/ hold only `.gitkeep`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-12 (Phase 13, L14) single independent read-only review of the Phase 13 working tree against HEAD f7f9a33
VERDICT: APPROVE
FINDINGS:
  - [minor] scripts/run-experiment.sh:259-260 (validator :58) - validator exits 2 via die - REFUSED line dropped; operator told "see the ERROR lines above" when there are none - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:194-195 - unexpected set -e failure before RUN-START - DONE REFUSED exit=2 with no ::fail:: reason - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:448 - existing raw/manifest.json - cp ignores noclobber (mitigated by fresh mkdir :427) - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:463,471 - driver rewrites raw/counters.json during the run - violates the raw/ write-once rule (experiments/README.md:221) - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:480,496 - driver ignores TERM, timeout exits 137 - cap overrun recorded as failed/exit 1 instead of timed-out/exit 3 in the immutable record - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:181-186,199-201 - INT during EXECUTE - record and seal written while the driver may still write for up to 60 s; SHA256SUMS can mismatch - owner: infra-engineer
  - [minor] scripts/run-experiment.sh:473-479,485,494,508 - malformed or empty counters.json - budget check silently passes; run recorded succeeded with no budget proof - owner: infra-engineer
  - [minor] experiments/_contract/schema/experiment-manifest.v1.schema.json:111 + scripts/run-experiment.sh:306-307,328 - awsProfileFrom=SCHOLARCHAIN_API_KEY in an approved manifest - key value echoed in the refusal and in aws CLI stderr - owner: experiment-engineer (runner echo: infra-engineer)
  - [minor] scripts/lib/deploy-common.sh:185 (validator :198) - gate line "REJECTED: `PLAN-APPROVED ...`" - counted as an approval (regex is not line-anchored) - owner: infra-engineer (validator: experiment-engineer)
  - [minor] scripts/lib/deploy-common.sh:160 (validator :274) - a code file renamed into docs/agent-runs/ - git diff --name-only with rename detection hides the deletion from the drift rule - owner: infra-engineer (validator: experiment-engineer)
  - [minor] experiments/_contract/validate-experiment-manifest.sh:55 - validator weakened in a commit after code.commitSha - allowed as experiments/ drift; the approval does not bind the enforcing validator - owner: experiment-engineer
  - [minor] scripts/package.sh:180 - stalled docker login - unbounded cloud step - owner: infra-engineer
  - [minor] scripts/archive-evidence.sh:198-206 - stale target/test-reports - indexed as "@ HEAD" provenance - owner: infra-engineer
  - [minor] infra/terraform/modules/workflow/main.tf:105-121 (UNVERIFIED runTask.sync on nonzero exit) - loader exit 4 or 5 - could be reported SUCCEEDED by serving-load.sh:214 if the fact is false; verify before the first load - owner: infra-engineer
  - [info] scripts/run-experiment.sh:87,221,185/195,391-396,313-316,469-470 - runner findings 1, 3, 5, 9, 10, 11 confirmed real; low or documented - owner: infra-engineer (11: experiment-engineer drivers)
  - [info] scripts/run-bounded-pipeline.sh:370,372,511,513 - on-cluster aws s3 cp has no timeout; bounded by the client cancel at MAX_WALL_MINUTES and the cluster max lifetime - owner: infra-engineer
  - [info] scripts/check.sh:217-232 - missing sbt gives PASSED_WITH_SKIPS exit 0 - owner: infra-engineer
  - [info] scripts/lib/terraform-cleanup.sh:188-197 - any sealed archive accepted as preserved evidence - owner: infra-engineer
  - [info] scripts/lib/serving-load.sh:70 vs course.tfvars:118 - 3 targets in course start an execution that fails at CheckLoaderBound - owner: infra-engineer
  - [info] modules/services/.../runtime/RuntimeSettings.scala:44 vs infra/terraform/modules/compute/variables.tf:113 - no stopTimeout > drain + close budget cross-check - owner: infra-engineer / service-engineer
  - [info] infra/terraform/modules/stack/main.tf:58-63 - api and ingestion need the Neptune load role (cost); lazy validation would fix it - owner: storage-engineer
  - [info] modules/storage/src/main/scala/scholarchain/storage/config/StorageLoaderKeys.scala:40-51 - no current misses or false refusals; future conditional or subtree reads fail closed - owner: storage-engineer
  - [info] .claude/hooks/guard-dangerous.sh - no git commit block found; the approval mechanisms rely on the uncommitted-changes rule - owner: factory-engineer
  - [info] .claude/commands/deploy.md, .claude/agents/deploy-engineer.md, experiment-engineer role - deferred constitution gaps (--human-gate, manifest.yaml) - owner: factory-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: every finding verified against the cited lines with Read and Grep; course and prod api_service_enabled = false confirmed; ownership of every reviewed path confirmed against docs/agents.md section 2
ASSUMPTIONS: the diff was reconstructed from the working-tree files and the Phase 13 evidence (no git access); GNU timeout exits 137 when --kill-after sends KILL, and git diff applies rename detection by default (documented tool behavior, not run here)
RISKS: no execute path of run-experiment.sh, serving-load.sh, deploy.sh or smoke-test.sh has been exercised against AWS; the 8 UNVERIFIED AWS facts remain open; the static contract tests prove gate order, not that gates are unconditional
MANUAL ACTION REQUIRED: human decides whether any minor finding enters the repair loop (none is critical or major); verify the runTask.sync nonzero-exit behavior before the first serving load; record a decision on finding 10 (Region source)
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: an approved executor (test-engineer) runs scripts/check.sh in WSL; then the human gate for Phase 13
```


---

## WO-13-16: code-reviewer re-check of the post-review repair diff (verbatim)

The repair evidence is in `repair-03.md`.

## WO-13-16 re-check of the post-review repair diff (code-reviewer, L14)

**Verdict: REQUEST_CHANGES.** One major finding blocks approval: none of the scripts/** repairs has a committed test, so a regression would pass `sbt check` and `scripts/check.sh`. Each of the four fixes is correct as written, and the two grammars match. The experiments/** repairs are covered by tests that fail when the fix is undone. I could not run git, so I reconstructed the diff from the files and from repair-03.md. I read every file in scope in full where it mattered.

### 1. The four chosen findings are closed, with no bypass found
- **(a) Line-anchored approvals: closed.**
  - In `deploy-common.sh`, `DC_RECORD_PRE`/`DC_RECORD_POST` are at `:181-182`. `dc_record_line` (`:187-196`) re-checks the body against `^REC$` after taking off one pair of backticks.
  - `dc_plan_approval` (`:229-235`) counts only anchored records whose plan sha matches. Distinct records must be exactly one (`:238-239`), and a revocation is checked first (`:236`).
  - The validator does the same at `:207-226`. The backtick group offsets (3 to 7 and 9 to 13) are correct for its regex.
- **(b) `--no-renames`: closed in both places.** It is at `deploy-common.sh:165` and validator `:297`. The repo test in `run-tests.sh:205-211` enables `diff.renames true` explicitly, so that test is meaningful.
- **(c) No echo of a secret-named profile variable: closed.**
  - `run-experiment.sh:333-336` refuses on the name with exit 2. That happens before `envvar` reads the value (`:337`) and before the first AWS call (`:361`).
  - The later messages (`:338`, `:365`) name only the variable. sts stderr goes to `$work/sts.err` and is shown masked (`:361-364`).
  - The schema (`envVar` lookahead) and the stage-13 rule `sc_secret_named_env_vars` (`manifest-rules.jq:50-55`, `:162`) give a second check.
- **(d) Counters outside raw/ and copied once: closed.**
  - The driver's live file is `$work/counters.live.json` (`:503`, `:512`).
  - After `wait`, it is copied once with noclobber `cat >` (`:539-556`). The final check uses `dc_counters_problem`, which requires exactly one object with numeric `requests`, `modelCalls` and `tokens`, each >= 0. A jq parse error is reported as the reason, not hidden (`deploy-common.sh:294-308`).
  - The run fails with exit 1 when the counters file is missing (`:570-573`) or when it is malformed or incomplete (`:574-576`). That failure is recorded even when another failure decided the outcome (`:579`).
  - `dc_counters_breach` (`:313-318`) no longer hides a jq error.

### 2. The grammars match
- **Approval wrapper:** byte-identical in both files: `^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$` (`deploy-common.sh:181-182,188` and validator `:208-210`).
- **Revocation regexes:** identical apart from the token and the field name.
  - Token: `(^|[^A-Za-z0-9_-])TOKEN([^A-Za-z0-9_-]|$)` (`deploy-common.sh:207`, validator `:211`).
  - Field: `(^|[^A-Za-z0-9_])field=<sha>([^0-9A-Fa-f]|$)` (`deploy-common.sh:207`, validator `:212`).
- **Extra text still revokes.** Reason, prose, sha-first, quoted and CRLF revocations all revoke. The validator side is pinned by `cases.tsv:86-87,94-96` and by the CRLF cases in `run-tests.sh:82-86`.
- **A different sha does not revoke.** Neither does a longer hex string. Pinned by `cases.tsv:97-98` and `run-tests.sh:87`. For plans, the different-sha case holds by reading `:207-209`, but no committed test covers it (see F1).

### 3. Contract drift is refused
Validator `:57`, `:299-301`: exit 30 names the changed `experiments/_contract/**` paths. Because the diff uses `--no-renames`, a rename out of `_contract/` is caught as well. Tests are at `run-tests.sh:214-226`. The residual gap, a commit that also removes this check, remains as you accepted.

### 4. The cost-bound read uses the strict grammar
`run-experiment.sh:293-300` uses `dc_record_line` with the experiment ID and manifest sha fixed. Both are validated first (`:293`). `DC_RECORD_FIELDS[2]` is the `cost_bound_usd` group, which is correct.

### 5. No regressions found
- `set -euo pipefail` is unchanged.
- Exit codes keep their meaning: the name refusal is exit 2 before RUN-START, and a counters failure is exit 1 after the run started.
- Step markers are unchanged.
- No new output prints a secret.
- AutomationStaticContractSpec's gate-order lines still hold. In `deploy.sh`, `dc_require_clean_tree` is at `:114`, the checksum at `:122`, `dc_plan_approval` at `:167` and sts at `:176`, all before apply at `:201`.
- `plan.sh:166-172` still prints a bare record, which matches the grammar.

### 6. Tests
- The experiments/** suite is strong: the 29 new cases are in `cases.tsv:74-101` and `run-tests.sh:73-106,203-226`, and repair-03 reports a mutation check that undid each fix.
- The scripts/** side has no committed tests at all (F1).

### Findings
- **[major] F1: no committed tests for the scripts/** behaviour changes.**
  - Location: `scripts/lib/deploy-common.sh:187-244` (`dc_record_line`, `dc_revocation_line`, `dc_plan_approval`), `:165` (`--no-renames`), `:284-318` (`dc_sensitive_name`, `dc_counters_*`), and `scripts/run-experiment.sh:333-366,536-579`.
  - Failing input: put back the unanchored PLAN-APPROVED regex, drop `--no-renames` from `dc_code_equivalent`, or make `dc_counters_problem` print nothing. `scripts/check.sh` (which runs only `experiments/_contract/tests/run-tests.sh` for shell behaviour, `:154-158`) and `sbt check` would both still pass.
  - Why: a Grep of `tests/**` for these helpers finds only the gate-order line `AutomationStaticContractSpec.scala:190`. No test file exists under `scripts/`. The 39-case harness is in the session scratchpad only.
  - Impact: this breaks definition-of-done item 2, and a regression in the deploy approval gate would go undetected.
  - Owner: infra-engineer, to commit a harness under scripts/** and wire it into check.sh. Or test-engineer, if you route it as a tests/** suite.
- **[minor] F2: the live counters file shares the runner's private work directory.**
  - Location: `scripts/run-experiment.sh:503`, `:512`, with `:116`, `:137`.
  - Failing input: a driver follows the interface advice "a temporary file in the same directory and mv" (header `:69`) and cleans its temporaries with `rm -f "$(dirname "$SC_EXP_COUNTERS_FILE")"/*.jsonl`. Or it writes a temporary named `failures.jsonl`.
  - Impact: `$work/failures.jsonl` is deleted or overwritten, and the write-once run record's `failures[]` (slurped at `:137`) loses entries or `write_final_record` fails. Before this repair the driver did not know `$work`.
  - Fix: give the driver a dedicated subdirectory such as `$work/driver/`.
  - Owner: infra-engineer.
- **[info] F3: misleading failure text in the write-once record.**
  - Location: `scripts/run-experiment.sh:213-215` together with `:541`, `:554`.
  - Failing input: the driver writes `raw/counters.json` itself, so the noclobber copy fails.
  - Impact: EXECUTE correctly records "could not copy the counters ... write-once". `on_exit` then also appends "the run ended before the post-driver copy (for example an abort ...)", which is false for this run and is sealed permanently.
  - Owner: infra-engineer.
- **[info] F4: revocation is loose but still needs the field form.**
  - Location: `deploy-common.sh:207` and validator `:212`.
  - Failing input: `PLAN-REVOKED <sha> (superseded)`, `plan_sha256 = <sha>`, or an upper-case hex sha. None of these revokes, so the approval stands.
  - This is documented (`scripts/README.md:117-127`, `experiments/README.md:169-182`) and pinned by `gate-revoked-token-only.md` and `gate-revoked-prefixed-key.md` (exit 0). The human's decision says "with the sha", so please confirm the field requirement is intended.
  - Owner: human decision; then infra-engineer and experiment-engineer.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-16 (Phase 13, L14) read-only re-check of the WO-13-13, addendum, WO-13-14 and WO-13-14b repair diff
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] scripts/lib/deploy-common.sh:165,187-244,284-318 + scripts/run-experiment.sh:333-366,536-579 - put back the unanchored PLAN-APPROVED regex, drop --no-renames, or neuter dc_counters_problem - sbt check and scripts/check.sh still pass (no committed test; the harness is only in the scratchpad; check.sh:154-158 runs only the experiments suite) - owner: infra-engineer (or test-engineer for a tests/** suite)
  - [minor] scripts/run-experiment.sh:503,512 (with :116,:137) - a driver deletes or writes sibling temporaries in dirname($SC_EXP_COUNTERS_FILE) - $work/failures.jsonl lost or overwritten, so the immutable run record's failures[] is corrupted - owner: infra-engineer
  - [info] scripts/run-experiment.sh:213-215 with :541,:554 - the driver writes raw/counters.json itself - the sealed record also carries a false "ended before the post-driver copy (abort)" failure - owner: infra-engineer
  - [info] scripts/lib/deploy-common.sh:207, experiments/_contract/validate-experiment-manifest.sh:212 - "PLAN-REVOKED <sha>" without "plan_sha256=", or an upper-case sha - does not revoke (documented and pinned by tests); confirm it matches the human's "with the sha" decision - owner: human, then infra-engineer and experiment-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: items 1(a)-(d), 2, 3, 4 and 5 verified against the cited lines with Read and Grep; approval wrapper byte-identical in both files; revocation regexes identical apart from token and field; deploy.sh gate lines 114/122/167/176 are all before apply at 201
ASSUMPTIONS: the diff was reconstructed from the working-tree files and repair-03.md (no git access); the reported pass counts (116 experiments, 39 scratch harness) were not rerun by me
RISKS: the validator self-binding gap (a commit that removes the check) remains as accepted; the INT/TERM seal race on driver result files in raw/ remains (already in review-report.md); the EXECUTE wiring in run-experiment.sh has never been executed
MANUAL ACTION REQUIRED: orchestrator routes F1 and F2 (and optionally F3) to infra-engineer; human confirms F4
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: committed scripts/** tests (F1) wired into scripts/check.sh, then a code-reviewer re-check, then test-engineer's full scripts/check.sh in WSL, then the Phase 13 human gate
```

---

## WO-13-18: code-reviewer re-check of the WO-13-17 diff (verbatim)

## WO-13-18: re-check of the WO-13-17 diff (code-reviewer, L14)

**Verdict: APPROVE.** F1, F2 and F3 are closed. The refactor keeps the runner's behaviour apart from F2 and F3. I found no critical or major issue. There are two minor findings and two info notes, none of which blocks approval. I could not run git or the suite, so I rebuilt the diff from the five files in scope, repair-03.md and the WO-13-16 section of review-report.md. The pass counts and the mutation results (137/0, 21 of 21 caught) were reported by infra-engineer; I did not rerun them.

### 1. F1 is closed
**What the suite tests** (`scripts/tests/run-tests.sh`):
- **Approval grammar:** 6 lines that approve (`:130-142`) and 15 that refuse (`:144-172`). The refused set includes the review's `- REJECTED, superseded:` input, `-REC`, `-  REC`, `+ REC`, a blockquote, a CR inside the line, an unbalanced backtick, double backticks and a double marker. It also covers ambiguity, environment and git_sha mismatches, a bad gate path, an untracked gate, and reading HEAD only (`:174-191`).
- **Revocation:** 7 lines that revoke (`:194-213`) and 11 that must not (`:215-248`). The 11 cover another sha, longer lower- and upper-case hex, `XPLAN-REVOKED`, `PLAN-REVOKED-X`, `xplan_`, `old_plan_`, the token with no sha, and the three F4 field-form pins. The assertions are exact (`rc=0 APPROVED human-architect`) or exact substrings (`:124-127`).
- **CRLF:** `:251-266`. Line `:253` first proves that the committed blob really holds the CR. The throwaway repo sets `core.autocrlf false` and has no `.gitattributes` (`:74`).
- **Drift:** `diff.renames true` is set explicitly (`:271`). A sanity case proves that the default diff hides the old path (`:285-286`). The rename into `docs/agent-runs/` must count as drift, and the message must name `x/tool.sh` (`:287-289`). Removing `--no-renames` at `deploy-common.sh:165` fails these cases.
- **Secret names and masking:** `:311-327`. Nine names are refused (lower case, mixed case and MONKEY included) and four are accepted. The masking cases check the line cap and that every occurrence is masked.
- **Counters:** `:330-359`. The cases are truncated, `{}`, empty, missing field, string, two values, array, negative, no file, valid, breach, a budget of 0, and a jq error that must return nonzero. Each is an exact match on the reason.
- **Runner helpers and wiring:** `:362-534`.

**Gate:** `check.sh:157-162`.
- A failing suite (exit 1, or 2 for a missing prerequisite) adds `scripts-tests` to `failed`.
- A missing suite file adds `scripts-tests (scripts/tests/run-tests.sh missing)`.
- Either way, `:241` prints `::fail::` and `:243` returns nonzero under `set -e`, so check.sh exits 1.
- Inside the suite, `set -e` (`:35`) makes any helper that aborts unexpectedly a nonzero exit, and the final `[ "$failed" = 0 ]` (`:537`) decides the result.

**Isolation from the real repo:** `mkrepo` copies the libraries into `mktemp -d`. `SC_REPO_ROOT` is then computed from the copy's location (`pipeline-common.sh:23-24`), so every `git -C "$SC_REPO_ROOT"` in `dc_*` targets the throwaway repo. `HOME`, `GIT_CONFIG_NOSYSTEM` and `GIT_CONFIG_GLOBAL` are isolated (`:52-53`), and the temp dir is removed by the trap (`:51`). The isolation has one gap, minor finding M1 below.

### 2. The refactor keeps the runner's behaviour
- **Name check comes first.** The secret-name check (`run-experiment.sh:338-340`) runs before `envvar` reads the value (`:341`) and before the first AWS call (`:365`). The refusal is exit 2, before RUN-START.
- **No message prints the profile value.** `:342` and `:367` name only `$profile_var`. sts stderr is masked through `er_masked_lines` (`:366`), which uses a quoted, literal pattern (`experiment-common.sh:45`).
- **The cost bound uses the strict grammar.** `er_gate_cost_bound` (`experiment-common.sh:21-28`) uses `dc_record_line` with the experiment ID and sha fixed, and re-checks both first. `DC_RECORD_FIELDS[2]` is the cost group (index 0 is the record's group 1, per `deploy-common.sh:185-195`). The runner checks the result's format (`:305`).
- **The counters are copied once, after `wait`.** `wait` is at `:536`, and `er_finish_counters` (`:544`) is the only writer of `$counters`. The copy uses `set -o noclobber` with `cat >`, restores the caller's noclobber setting (`experiment-common.sh:80-83`), and then runs `chmod a-w`, `dc_counters_problem` and `dc_counters_breach`, in that order.
- **Exit codes keep their meaning.** `er_execute_outcome` returns 3 for the duration cap, then 1 for a breach, a driver failure, no counters, or unusable counters, else 0. It is parsed with a US-separated `read` (`:548`). The counters defect is still recorded separately (`:551`).
- **Step markers are unchanged.**
- **The only visible change** is the 4-space indent of the masked lines, which is cosmetic.

### 3. F2 and F3 are closed
- **F2:** `er_driver_dir` creates `<work>/driver` with mode 700 (`experiment-common.sh:54-58`). The counters file is `$driver_dir/counters.live.json` (`run-experiment.sh:506-507`). The hostile-driver test and its control are at `run-tests.sh:383-406`.
- **F3:** `on_exit` keys the note on `counters_attempted` (`run-experiment.sh:223`), which is set from `ER_COUNTERS_ATTEMPTED` (`:545`). `counters_copied` no longer appears (checked at `run-tests.sh:534`). The clash case, attempted=1 with copied=0 and no note, is tested at `:436-439`.

### 4. Leaks, cloud calls and AutomationStaticContractSpec
- `experiment-common.sh` has no AWS, terraform or `-auto-approve` code.
- Its only `set +` line is `set +o noclobber`. That does not match the spec's `set \+[a-zA-Z]*u.*|set \+o pipefail.*` (`AutomationStaticContractSpec.scala:110`).
- The spec scans only `scripts/*.sh` and `scripts/lib/*.sh` (`:61-62`), so `scripts/tests/` is not scanned.
- The deploy.sh gate lines are unchanged.
- No new AWS call was added, and the suite makes none.

### Findings
- **[minor] M1: the suite leaves git's repository-location variables set.**
  - Location: `scripts/tests/run-tests.sh:53`. It isolates the config, but does not unset `GIT_DIR`, `GIT_WORK_TREE`, `GIT_INDEX_FILE`, `GIT_OBJECT_DIRECTORY` or `GIT_COMMON_DIR`.
  - Failing input: `GIT_DIR=/path/to/real/.git bash scripts/check.sh`, or the suite run from a git hook, where `GIT_INDEX_FILE` and `GIT_DIR` can be exported.
  - What happens: `mkrepo` (`:72-76`) runs `git -C "$d" init`, `config`, `add -A` and `commit` against the real `.git`. That writes `commit.gpgsign` and `core.autocrlf` into the real config, and commits the throwaway tree (only `scripts/lib/*`) onto the real current branch.
  - Impact: the real repository is changed. Recovery is possible through the reflog. The tests themselves then fail rather than pass falsely. This is the "isolated from the real repo" point of item 1.
  - Fix: unset those variables, plus `XDG_CONFIG_HOME` (it can supply global attributes), near `:53`.
  - Owner: infra-engineer.
- **[minor] M2: the static leak check would pass on some leaking code.**
  - Location: `scripts/tests/run-tests.sh:513-522`.
  - Failing input: insert `sc_note "using $DC_AWS_PROFILE"` after `run-experiment.sh:358`, or split a `refuse 2 \` line so that `"... $profile"` sits on the continuation line. The regex `\$\{?profile([^_A-Za-z0-9]|$)` only looks at physical lines whose own text starts a reporter call, so neither leak is flagged.
  - Impact: a regression that prints the profile value passes the suite and check.sh.
  - Fix: also match `DC_AWS_PROFILE`, and join backslash continuations, as `AutomationStaticContractSpec.logicalLines` does.
  - Owner: infra-engineer.
- **[info] I1: a small window can still produce the false abort note.**
  - Location: `scripts/run-experiment.sh:544-545` with `:223`.
  - Failing input: INT or TERM arrives after `er_finish_counters` has set `ER_COUNTERS_ATTEMPTED=1` but before `:545` copies it into `counters_attempted`.
  - Impact: `on_exit` sees 0 and seals the false "ended before the post-driver copy" note. The window is a few microseconds.
  - Fix: let `on_exit` read `ER_COUNTERS_ATTEMPTED` directly.
  - Owner: infra-engineer.
- **[info] I2: the README overstates the separation.**
  - Location: `scripts/README.md:139-140`, which says the runner's state is "one level up and out of reach".
  - Failing input: a driver that writes `"$(dirname "$SC_EXP_COUNTERS_FILE")/../failures.jsonl"`.
  - Impact: the separation protects against careless temporaries, not against a driver that means harm. The header text at `run-experiment.sh:73-75` is accurate.
  - Owner: infra-engineer.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-18 (Phase 13, L14) read-only re-check of the WO-13-17 diff (scripts/tests/run-tests.sh, scripts/lib/experiment-common.sh, scripts/run-experiment.sh, scripts/check.sh, scripts/README.md)
VERDICT: APPROVE
FINDINGS:
  - [minor] scripts/tests/run-tests.sh:53 (with :72-76) - GIT_DIR=<real .git> or GIT_INDEX_FILE exported (for example from a git hook) when check.sh runs - mkrepo's init, config, add and commit hit the real repository (config keys written, a throwaway-tree commit on the current branch) - owner: infra-engineer
  - [minor] scripts/tests/run-tests.sh:513-522 - sc_note "using $DC_AWS_PROFILE" added to run-experiment.sh, or a $profile message on a backslash-continued line - the "no message prints the profile value" check still passes, so a leak regression goes undetected - owner: infra-engineer
  - [info] scripts/run-experiment.sh:544-545 with :223 - INT or TERM between er_finish_counters and the counters_attempted assignment - the false abort note is sealed in the run record (tiny window) - owner: infra-engineer
  - [info] scripts/README.md:139-140 - a driver writing $(dirname $SC_EXP_COUNTERS_FILE)/../failures.jsonl - "out of reach" overstates a separation against accidents, not against a hostile driver - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS:
  - F1 closed: suite cases verified at run-tests.sh:130-534; check.sh:157-162 and :241-243 fail the run on a failing or missing suite.
  - F2 closed: experiment-common.sh:54-58; run-experiment.sh:506-507.
  - F3 closed: run-experiment.sh:223, :545; run-tests.sh:436-439, :534.
  - Refactor equivalent: name check :338-340 before value :341 and sts :365; cost bound via dc_record_line with DC_RECORD_FIELDS[2] the cost group; single noclobber copy after wait :536/:544; exit codes 0/1/2/3/4 unchanged.
  - AutomationStaticContractSpec: no new match for its set+, apply or aws patterns (:61-62, :110, :124-161, :225).
ASSUMPTIONS:
  - The diff was reconstructed from the working-tree files and repair-03.md (no git access).
  - The old EXECUTE outcome ordering was taken from my WO-13-16 reading and the WO-13-17 report.
  - The reported 137/0 pass and the 21/21 mutation results were not rerun by me.
RISKS:
  - The live trap sequence and the real AWS CLI stderr masking are still unexercised, as the suite header states.
  - The W checks are text matches and fail closed on harmless reformatting.
  - The INT/TERM seal race on driver files in raw/ and the validator self-binding gap remain, as already recorded.
MANUAL ACTION REQUIRED: orchestrator may route M1 and M2 (optionally I1 and I2) to infra-engineer; none blocks approval
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: test-engineer's full scripts/check.sh (with sbt) in WSL, then the Phase 13 human gate
```

## WO-13-22: re-check of scripts/tests/run-tests.sh after WO-13-20 (code-reviewer, L14), verbatim

```text
Verdict: REQUEST_CHANGES. The main M1 and M2 fixes hold. I found four minor defects and no critical or major ones: one test passes on broken code, one does not check what its name says, and the leak scan has two false negatives. I also have two info notes.

What I confirmed in the file
- No git before the unset. Lines 50-53 unset every exported GIT_* (via `compgen -e`) and XDG_CONFIG_HOME. They run before any git call. Before line 92 the only git use is `command -v git` (line 61), which does not run git.
- The suite re-sets its own git environment. HOME, GIT_CONFIG_NOSYSTEM, GIT_CONFIG_GLOBAL=/dev/null, GIT_CEILING_DIRECTORIES=$work and the author/committer variables are exported at lines 71-75. Every git call uses `-C` on a directory inside `$work`.
- The decoy test cannot reach the real repository. Decoys and child targets all live under `$work`. The child gets GIT_DIR pointing at a decoy, so even if isolation fails, the damage lands in the decoy. The unisolated control at line 747 also writes only to decoy3. No call references the caller's repository.
- `--mkrepo-only` (line 115). It needs exactly 2 arguments, the exact flag, and a target that does not exist. It runs after the isolation prologue and exits before the full suite, so there is no recursion. It never runs `rm` on a caller path (the trap at line 69 removes only the child's own mktemp dir). `--bogus` is refused with exit 2 (line 751).
- M2 scanner. Lines 544-560 join backslash continuations and drop a trailing CR. Lines 581-611 derive the reporter set by fixed point. The patterns at lines 617-618 cover $profile, ${profile}, $DC_AWS_PROFILE, ${DC_AWS_PROFILE}, $AWS_PROFILE, ${!profile_var}, and $val (in experiment-common.sh only). There are 12 scanner self-test cases (7 leak, 5 clean, lines 651-675).
- Tests check behaviour, not just exit codes. The GIT_DIR (748) and XDG (750) controls prove those hazards are real.
- No secrets and no AWS calls. The only fake secret is the dummy `sk-test-do-not-print` (line 345).

Findings

1. [minor] Line 741: the GIT_CONFIG_COUNT test passes on broken code.
   - Failing input: remove the unset loop (lines 50-52), or narrow it so GIT_CONFIG_COUNT/KEY_0/VALUE_0 survive.
   - Why it still passes: the injected core.autocrlf=true only applies to the child's git processes. The parent's later `git -C "$work/m2" config core.autocrlf` runs without that environment and reads the `false` that mkrepo wrote at line 94. The libraries are LF, so autocrlf=true changes no blob either.
   - Impact: the test named "GIT_CONFIG_COUNT is not applied" cannot fail, and there is no control for it.
   - Suggested fix: inject a key whose effect survives in the repository, for example `init.defaultBranch=decoyb`, then check the branch name in m2, and add a control.
   - Owner: infra-engineer.

2. [minor] Lines 705-711 and 739: the "all repository-location variables" test does not cover the object store.
   - Failing input: GIT_OBJECT_DIRECTORY or GIT_ALTERNATE_OBJECT_DIRECTORIES survives in the child (for example, if the generic loop is replaced by an explicit list missing them).
   - Why it still passes: the child's objects go into decoy2/.git/objects. `fingerprint` hashes only config, index, HEAD, packed-refs and refs, never objects. `lib_files` (line 740) reads only m2's index. Unlike m1 (line 727), there is no `rev-list` check on m2.
   - Impact: lines 738-741 all pass while the decoy's object store was written to.
   - Suggested fix: list `objects` files in the fingerprint, or add `git -C "$work/m2" rev-list --count HEAD` = 1.
   - Owner: infra-engineer.

3. [minor] Lines 617-618 and 677: the leak scan misses the function that actually reads the profile value.
   - Where: `envvar` in scripts/run-experiment.sh lines 324-331 reads it as `val="${!name:-}"`.
   - Failing input: a mutation in envvar such as `refuse 2 "environment variable $name holds '$val'"` or `... '${!name}'`.
   - Why it is missed: VAL_RE ($val) is applied only to experiment-common.sh. PROFILE_RE matches the `${!...}` form only for `profile_var`.
   - Impact: the profile value (and the Region and account values) could be printed while "W no message prints the profile value" still passes. This is the kind of false negative M2 was meant to close.
   - Suggested fix: scan the runner with VAL_RE too, and treat `${!name` like `${!profile_var`. The legitimate `printf '%s' "$val"` return value at line 330 would then need a narrow, test-pinned exemption.
   - Owner: infra-engineer.

4. [minor] Lines 550-552 with 604 and 624: a comment ending in a backslash hides the next code line.
   - Failing input (in the runner):
       # see sts \
       sc_note "using $profile"
   - Why it is missed: bash does not continue a comment past a trailing backslash, so the second line runs and leaks. `logical_lines` joins the two lines into one starting with `#`, and both the derivation and `leak_scan` skip lines starting with `#`.
   - Impact: the leak is not flagged, and a reporter defined that way would not be derived.
   - Suggested fix: do not join when the physical line is a whole-line comment, and add a self-test case for it.
   - Owner: infra-engineer.

5. [info] Line 115: `--mkrepo-only` writes wherever the caller points it. Any non-existent path, inside a real repository's working tree or through a dangling symlink, gets a nested throwaway repository via `mkdir -p` (line 90, no `--`). Nothing outside the target is changed or deleted, and the caller could do this anyway. No change needed.

6. [info] Test count mismatch. Group M has 11 test assertions in the file (lines 724-727, 738-741, 748, 750, 751), not the 12 claimed. The 162/0 total and the 34-function reporter set can only be confirmed by running the suite, which I cannot do.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-22 (Phase 13, L14) re-check of scripts/tests/run-tests.sh after WO-13-20
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] scripts/tests/run-tests.sh:741 - GIT_CONFIG_COUNT/KEY_0/VALUE_0 not unset in the child - test still passes (the parent reads the on-disk core.autocrlf=false; LF files are unaffected); vacuous test, no control - owner: infra-engineer
  - [minor] scripts/tests/run-tests.sh:705-711,739 - GIT_OBJECT_DIRECTORY or GIT_ALTERNATE_OBJECT_DIRECTORIES leaks to the child - objects written into decoy2/.git/objects, fingerprint ignores objects, no rev-list check on m2; lines 738-741 pass on a broken isolation - owner: infra-engineer
  - [minor] scripts/tests/run-tests.sh:617-618,677 - mutation in run-experiment.sh envvar (lines 324-331) such as refuse 2 "... '$val'" or '${!name}' - not flagged (VAL_RE applied to experiment-common.sh only; ${!...} only for profile_var); profile, Region or account value could be printed while the W test passes - owner: infra-engineer
  - [minor] scripts/tests/run-tests.sh:550-552 (with 604, 624) - a whole-line comment ending in a backslash followed by sc_note "using $profile" - joined into one comment line and skipped; real leak not flagged - owner: infra-engineer
  - [info] scripts/tests/run-tests.sh:115,90 - --mkrepo-only with a non-existent or dangling-symlink path in a real working tree - creates a nested throwaway repo there; no deletion, no change outside the target - owner: infra-engineer
  - [info] scripts/tests/run-tests.sh:724-751 - group M has 11 assertions, not the 12 claimed; 162/0 and the 34-function set need a run to confirm - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: M1 verified (unset at lines 50-53 before any git call; all git calls use -C on paths under the mktemp dir; decoy and control writes stay in the mktemp dir; internal mode strict and non-recursive). M2 verified for logical-line joining, CR drop, DC_AWS_PROFILE and ${!profile_var} coverage, fixed-point reporter derivation, and 12 scanner cases; gaps listed above.
ASSUMPTIONS: Only the current content of scripts/tests/run-tests.sh was in scope; the runner and libraries were read only to check scanner coverage.
RISKS: Findings 1 and 2 let partial isolation regressions pass the M group; findings 3 and 4 let some profile-value leak mutations pass the W group. None leaks anything in the current code.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer fixes the minor findings, reruns scripts/check.sh, then code-reviewer re-checks
```

Orchestrator note: all four findings are minor, and none of them leaks anything in the current
code. The standing process limits the repair loop to critical and major findings, so whether to fix
these is the human's decision.

The human chose "Fix all four (Recommended)". infra-engineer fixed them in WO-13-23 (repair-04.md).

## WO-13-24: re-check of WO-13-23 and WO-13-21 (code-reviewer, L14), verbatim

```text
WO-13-24 re-check: verdict REQUEST_CHANGES

All four WO-13-22 findings (F1 to F4) are closed in `scripts/tests/run-tests.sh`, and I found no regression from those fixes. I'm still asking for changes because of five minor findings, three in `run-tests.sh` and two in test-engineer's specs. None of them is a leak or bug in the current production scripts. Each is a check that can pass on broken code, or a test that can fail when nothing is wrong. I ran nothing; everything below comes from reading the files.

(A) scripts/tests/run-tests.sh: the WO-13-22 findings

- F1 (GIT_CONFIG_COUNT) is closed. At line 783, m2 gets `init.defaultBranch=decoyb`. At 793 its branch is compared with `DEFAULT_BRANCH`, read from m0 (created at 766 in the already-cleaned parent). Line 792 rules out `decoyb` being git's real default. The control at 803-804 runs `mkrepo` in-process, without the re-exec that clears the environment, and expects `decoyb`, so the hazard is shown to be real.
- F2 (object store) is closed.
  - The fingerprint at 744 now hashes every file under `objects`.
  - decoy2 commits a copy of `deploy-common.sh` (770-775). That is the exact blob a throwaway repo would write, so a leaked alternate would supply it.
  - m2 is checked with `rev-list --count HEAD` = 1 (788) and `fsck --no-dangling` (790-791).
  - Control m6 (808-809) shows `GIT_OBJECT_DIRECTORY` writing into the decoy.
  - Control m7 (810-811) shows that git skips writing a blob it already finds in an alternate, so fsck fails once the variable is gone. Git may update that file's timestamp, but the fingerprint hashes content only, so this is not a false change.
- F3 (envvar leak) is closed for the leak found in WO-13-22.
  - The runner is scanned with `VAL_RE` (712).
  - `PROFILE_RE` covers `${!name` (628).
  - The exemption at 642 is limited to `$RUNNER` and the exact text of `W_EXEMPT_LINE`.
  - It is pinned twice: the line occurs exactly once (709-710), and that occurrence belongs to `envvar` (711). Moving the line elsewhere in the runner, or duplicating it, fails one of these pins.
  - The fixture at 701 shows the same line is flagged outside the runner.
  - Fixtures 697 and 699 fail on the old code.
  - I confirmed the current runner: the exempt line is at `run-experiment.sh:330`. Refusals at 327/329 and 414 print the variable name, never `$val`. `envvar` is called only inside `$(...)` at 332, 334 and 341. In `experiment-common.sh`, `er_masked_lines` (lines 42-45) uses `val` only to mask.
- F4 (comment ending in a backslash) is closed for whole-line comments. The rule is at 553. Fixture 694-696 and the derivation check at 706-707 both fail on the old code, where the joined line started with `#` and was skipped or not matched.
- Counts: I counted W = 32 and M = 17 by hand, matching the claim. The other groups are unchanged in shape.
- Isolation and secrets: every decoy, throwaway repo and control lives under `$work` (`mktemp -d`). The internal `--mkrepo-only` re-run only writes the throwaway repo under the parent's `$work` and cleans up its own temp directory. There are no AWS calls and no real secrets; `sk-test-do-not-print` is a dummy value.

New findings

1. [minor] scripts/tests/run-tests.sh:630-642, 709-711: the exemption assumes something it never checks.
   - It assumes `envvar`'s output always goes into a `$(...)` capture. Nothing verifies this; 523-526 only require that the one capture line exists.
   - Failing input added to `run-experiment.sh`: `sc_note "profile $(envvar .target.awsProfileFrom)"`, or a bare `envvar .target.awsProfileFrom` (or one ending in `>&2`).
   - Either prints the profile value. The scan doesn't flag it, because the argument contains no name `VAL_RE` knows, and both pins still pass.
   - Impact: a latent false negative. The pins can pass while a leak exists. No current call site leaks.
   - Fix: require every runner line that calls `envvar` to have the form `^[a-z_]+="\$\(envvar \.[A-Za-z.]+\)"$`.
   - Owner: infra-engineer.

2. [minor] scripts/tests/run-tests.sh:553-557: a comment at the end of a code line still joins with the next line.
   - In bash, the backslash in `foo # comment \` is part of the comment, so the next line is separate code. The rule at 553 only handles comments that start the line.
   - Failing input:
       x=1 # see \
       note2() { sc_note "$1"; }
       note2 "$profile"
   - The joined logical line no longer matches the function-definition pattern at 570, which must start the line. So `note2` is never found as a reporter, and line 3 is not flagged. A closing `}` after such a line is also missed (582), so later lines get attributed to the wrong function.
   - A `#` inside a quoted string on a code line does not trigger the comment rule, which is correct. A line inside a multi-line quoted string that starts with `#` is skipped, but that blind spot (multi-line strings are never joined) existed before F4.
   - Impact: a latent false negative; there are no such lines in `scripts/` today (searched).
   - Fix: stop joining when an unquoted `#` precedes the trailing backslash, and add a fixture.
   - Owner: infra-engineer.

3. [minor] tests/contracts/.../adversarial/neptune/NeptuneTimeoutSpec.scala:196-205 (R-ADV15-BOUND, "late result dropped"): the test can now pass without a late result ever existing.
   - `ReadDeadline.runWithin` (modules/storage/.../serving/ReadDeadline.scala:69-89) sets the label from `firstStep` before submission. On timeout it cancels the task and removes it from the queue (77-82).
   - The changed assertions match that, so the label is deterministic and the flake is gone.
   - But on a loaded machine the task can be cancelled before the hung body ever starts. Then no `"late"` result is produced, and `second == Right("fresh")` passes trivially.
   - The old in-body `step(...)` call proved the body had run (it caused the flake but also guarded against this). That proof is now lost.
   - Failing input: a heavily loaded JVM where the pool thread isn't scheduled within 150 ms. Against a broken implementation that hands a late result to the next caller, the test still passes.
   - Impact: weakened intent, but only under load; on an idle machine the body starts at once.
   - Fix: count down a `started` latch in the body and resubmit until it has started (bounded), as R-ADV15-SATURATION does at 213-233.
   - Owner: test-engineer.

4. [minor] NeptuneTimeoutSpec.scala:123-126 (R-ADV15-NOPARTIAL, hang at depth 2): test-engineer's residual-risk claim is real.
   - `shortestPaths` runs all depths in one `deadline.run("shortestPaths", shortestPaths(1))` call (NeptuneCollaborationReads.scala:104) and switches the label to `d2` only inside the body, after the `d1` read returns (112).
   - Failing input: pool thread scheduling plus the immediate `d1` read takes more than the 150 ms deadline (the warm-up at 62-73 removes class loading, not scheduling). The result is then `Timeout("shortestPaths/shortest-paths-d1", 150)`, and the assertion at 126 fails.
   - Impact: a false failure under load. It fails safe: it never passes broken code.
   - Fix: a latch in the `d2` answer plus bounded resubmission, still asserting a typed Timeout and never `Right(None)`.
   - Owner: test-engineer.

5. [minor] tests/contracts/.../automation/AutomationStaticContractSpec.scala:66-82: infra-engineer's suspicion is correct; this is the same blind spot as F4.
   - `logicalLines` joins a whole-line comment ending in `\` with the next line (73), and `code` then drops the whole joined line as a comment (82).
   - Failing input in any `scripts/*.sh`:
       # apply the saved plan \
       terraform apply -auto-approve tfplan
     `tfVerbLines` never sees the apply (124-133), so R-P13-SH-APPLY passes. The same trick hides an `aws` call with no `timeout` from R-P13-SH-AWS-TIMEOUT, and a `set +e` from R-P13-SH-STRICT.
   - Impact: a latent false negative in safety checks. No such comment exists in `scripts/` today (searched).
   - Owner: test-engineer (`tests/**`).

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-24 (Phase 13, L14) re-check of scripts/tests/run-tests.sh F1-F4, NeptuneTimeoutSpec R-ADV15-BOUND change, AutomationStaticContractSpec logicalLines
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] scripts/tests/run-tests.sh:630-642,709-711 - runner line `sc_note "profile $(envvar .target.awsProfileFrom)"` or a bare `envvar .target.awsProfileFrom` - leaks the profile value; the scan and both pins still pass (envvar's captured-output precondition is unchecked) - owner: infra-engineer
  - [minor] scripts/tests/run-tests.sh:553-557 - `x=1 # see \` followed by `note2() { sc_note "$1"; }` and `note2 "$profile"` - the trailing-comment line is joined, so the definition is missed, the reporter is never derived, and the leak is not flagged; the closing-brace match also breaks - owner: infra-engineer
  - [minor] tests/contracts/src/test/scala/scholarchain/tests/adversarial/neptune/NeptuneTimeoutSpec.scala:196-205 - loaded JVM where the hung body is cancelled while still queued - no late result is produced, so the test passes even against an implementation that leaks late results (the old in-body step() proved the body ran); add a started latch with bounded resubmit - owner: test-engineer
  - [minor] tests/contracts/src/test/scala/scholarchain/tests/adversarial/neptune/NeptuneTimeoutSpec.scala:123-126 (with modules/storage/.../NeptuneCollaborationReads.scala:104,112) - pool scheduling plus the d1 read exceeds 150 ms - Timeout labelled shortest-paths-d1 and the assertion fails (residual risk is real; fails safe, not a false pass) - owner: test-engineer
  - [minor] tests/contracts/src/test/scala/scholarchain/tests/automation/AutomationStaticContractSpec.scala:66-82 - `# apply the saved plan \` followed by `terraform apply -auto-approve tfplan` - the joined line is dropped as a comment, so R-P13-SH-APPLY, AWS-TIMEOUT and STRICT pass on a forbidden line (latent; none exist today) - owner: test-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: F1, F2, F3 (the reported leak), and F4 (whole-line comments) verified closed by reading; the new fixtures fail on the old code; all controls stay under the mktemp work dir; no secrets and no AWS calls; W=32 and M=17 counted by hand, matching the claim
ASSUMPTIONS: git >= 2.28 (init.defaultBranch); git skips writing an object it finds in an alternate (relied on by the m7 control); the claimed counts for the other groups were not recounted
RISKS: findings 1, 2 and 5 are latent false negatives in static safety checks; findings 3 and 4 depend on machine load
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: orchestrator routes findings 1-2 to infra-engineer and 3-5 to test-engineer; re-review after the repairs
```

Orchestrator note: all five findings are minor, and none of them is a defect in production code. The
repair loop covers only critical and major findings, so the fix decision goes to the human.

The human chose "Fix 3 and 5, record rest (Recommended)". test-engineer fixed them in WO-13-26 (repair-04.md).
Findings 1, 2 and 4 are follow-ups for human-gate.md.

## WO-13-27: re-check of WO-13-26 (code-reviewer, L14), verbatim

```text
WO-13-27 re-check: verdict APPROVE

Findings 3 and 5 from WO-13-24 are both closed. I found no critical, major or minor defects, only three info notes. I read both files in full, plus `ReadDeadline.scala` and the WO-13-26 report and diff hunks in `docs/agent-runs/phase-13/repair-04.md`. I can't run git, so I could not see the pre-edit file. My check that nothing regressed rests on reading the current file against those hunks, and on searching `scripts/`.

(a) Finding 3 (`NeptuneTimeoutSpec.scala:190-235`) is closed.
- Fails if the body never ran: `attempts.contains(true)` at :222. The test-engineer's mutation run recorded exactly this failure.
- Fails if a late result reaches the next caller: `produced.await(Slack)` at :227-230 makes the hung body produce `Right("late")` before the second call at :232. Because there is only one thread, that body finishes before "fresh" can run. An implementation that hands stale results to the next caller would return `Right("late")` and fail :233.
- Queued bodies running later (bodies > 1): this cannot happen.
  - Attempt 1 is the pool thread's first task (ThreadPoolExecutor gives it to the new thread directly, not through the queue). Later attempts go through the queue, and `abandon()` removes them (`ReadDeadline.scala:77-84`).
  - Any cancelled FutureTask that a thread still picks up does nothing, because `FutureTask.run` checks that the task is still new.
  - So the only body that can run is one that started before it was cancelled. It then holds the single thread until release, and the loop stops at that attempt.
  - After release, every task left over was cancelled, so none runs. `bodies.get == 1` at :223 is sound.
- Queue bound of 4: cancelled tasks are removed right away (:80) or were never queued, so at most about one slot is ever used. `RejectedExecutionException` (:103) cannot fire, and the per-attempt Timeout assertion at :217 cannot fail falsely. A hung body cannot return within 150 ms, so no `Right`, and it never throws, so no `ExecutionException`.
- The `firstStep` label "graphRead/slow-template" is set before submission (:69, :72), as expected.
- `produced.getCount == 1` (:224) does not race. `produced` counts down only after `release` hits 0, which happens at :225. See info 1.

(b) Finding 5 (`AutomationStaticContractSpec.scala:70-124, 332-403`) is closed, and the real-script tests are not weakened.
- Scan set is unchanged:
  - `TopLevel` and `Libraries` are still `scripts/*.sh` and `scripts/lib/*.sh` (:61-63).
  - `tfVerbLines` defaults to `named(AllShell)` and `code` (:188-192).
  - The APPLY real test (:202-229), AWS-TIMEOUT (:319-328) and both STRICT tests (:143-160, :179-183) call the shared functions with `AllShell`/`TopLevel` and `code`.
  - The raw `-auto-approve` check (:226-228), the `calls >= 10` sanity check over raw text (:323-324) and the `TopLevel.size >= 10` check (:144) are still there.
  - The assertions match the reported diff; only `rel(p)` became the name string.
- No real script changes behaviour. The new joiner differs from the old one only on a physical line that ends in `\` and that `endsInComment` calls a comment. I searched `scripts/` for `#.*\\\r?$`. The only match is `scripts/tests/run-tests.sh:694`, which is outside the scan set (and was before). So today `code` and `LegacyCode` produce identical lines for every scanned file.
- Bash forms, checked against `endsInComment` (:70-87):
  - `$#` and `${#x}` are not comments, because `$` and `{` are not in the delimiter set.
  - `#` inside `"…"` or `'…'` is not a comment.
  - `\#` and `\\#` are handled correctly, since the escape skip comes before the double-quote check.
  - `[[ … =~ #… ]]`, `<<<#x`, `;#` and `(#` count as comments. Bash also treats a `#` at the start of a word there as a comment, so the two agree.
  - `$'\t'`, `$'\r'` and `$'\x1f'` (`deploy.sh:218`, `deploy-common.sh:182`, `experiment-common.sh:113`, `pipeline-common.sh:77`) have balanced quotes under the scanner.
  - A comment that starts on a continued line is handled (:395).
  - For hiding, the scanner would have to call a real comment code. A whole-line comment (`#` at i==0 or after a space or tab) is always detected, so that cannot happen.
- Controls are not vacuous.
  - Each self-test first asserts that the new joiner gives the exact expected 4-file result (:354, :367, :377-378).
  - The APPLY and AWS controls require `legacy != expected` and that only the trailing-comment fixture appears.
  - The STRICT control requires the legacy result to be empty while the new joiner flags all four.
  - The fixture line numbers (4, CRLF included via `stripSuffix("\r")` at :115) match what I traced by hand. So did the no-false-positive cases (:371, :381) and the split-continuation case (:397-402).

(c) The new tests do not pass on broken code: the mutation run failed all four self-tests and the new R-ADV15-BOUND guard. They contain no secrets (`s3://fixture-bucket` is an in-memory string), make no AWS calls and run no scripts.

Info notes (none block approval):
1. `NeptuneTimeoutSpec.scala:224`: `produced.getCount == 1` always holds, because `produced` can only fire after `release.countDown()` at :225. No implementation can make it fail. It documents intent but proves nothing. The real proof is :227-233.
2. `AutomationStaticContractSpec.scala:70-87` and :118: quote state starts fresh on each logical line, so a quoted string spanning several lines without a backslash, a heredoc body, or an ANSI-C `$'…\'…'` (which leaves the scanner's quote open) is not modelled. In those cases the joiner falls back to the old behaviour. This existed before the change, and the report states it in ASSUMPTIONS. None of these forms sits on a backslash-ended line in the scanned scripts today.
3. `scripts/tests/run-tests.sh` is not in the scan set because `shellFiles` is not recursive. That is unchanged and probably intended, since it is a harness, not an executable deployment script.

STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-13-27 (Phase 13, L14) re-check of test-engineer WO-13-26 for code-reviewer WO-13-24 findings 3 and 5
VERDICT: APPROVE
FINDINGS:
  - [info] tests/contracts/src/test/scala/scholarchain/tests/adversarial/neptune/NeptuneTimeoutSpec.scala:224 - any implementation - produced.getCount == 1 is always true (produced fires only after release at :225); harmless, it proves nothing; real proof is :227-233 - owner: test-engineer
  - [info] tests/contracts/src/test/scala/scholarchain/tests/automation/AutomationStaticContractSpec.scala:70-87,118 - a quoted string or heredoc spanning lines without a backslash, or $'a\'b' followed by `# x \` - quote state is per logical line, so these fall back to legacy joining (existed before, disclosed; no such line in scripts/*.sh or scripts/lib/*.sh today) - owner: test-engineer
  - [info] tests/contracts/src/test/scala/scholarchain/tests/automation/AutomationStaticContractSpec.scala:52-63 - scripts/tests/run-tests.sh - not scanned (non-recursive listing, unchanged) - owner: test-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Finding 3 closed (started-latch guard at :222, late result produced before the next caller at :227-233; traced against ReadDeadline.scala:69-110: no queued body can run after cancel, queue bound 4 cannot reject, bodies==1 sound). Finding 5 closed (traced all 4 hiding fixtures under the new and legacy joiners by hand; the controls are not vacuous; real-script scan set and assertions unchanged; Grep for `#.*\\$` in scripts finds only scripts/tests/run-tests.sh:694, outside the scan set, so there is no behaviour change on real scripts). No secrets, no AWS calls.
ASSUMPTIONS: The pre-edit file text is taken from the WO-13-26 diff hunks in docs/agent-runs/phase-13/repair-04.md (git not available to this reviewer). Standard JDK ThreadPoolExecutor and FutureTask semantics (the first task goes straight to the new worker; a cancelled FutureTask's run is a no-op).
RISKS: R-ADV15-BOUND can still fail falsely if the read thread is not scheduled within 20 x (150 ms + 1 s); this fails safe and is the same bound R-ADV15-SATURATION accepts.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: orchestrator records the verdict in review-report.md; Phase 13 human gate
```
