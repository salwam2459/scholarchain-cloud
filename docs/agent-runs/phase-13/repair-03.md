# Phase 13: repair 03 (post-review repair loop)

The orchestrator assembled this file on the human's explicit instruction ("Follow the standing evidence process"). Agent reports are verbatim.

## Context

- Review: `review-report.md` (WO-13-12, VERDICT: APPROVE, no critical or major findings, 14 minor findings).
- Human decisions, quoted from the orchestrator's questions:
  - Minor findings: "Fix the safety four (Recommended)". The four, as put to the human:
    - (a) the PLAN-APPROVED / EXPERIMENT-APPROVED match is not line-anchored;
    - (b) the drift check runs git diff with rename detection on;
    - (c) an experiment manifest can name SCHOLARCHAIN_API_KEY as its profile variable, and the key value is then echoed;
    - (d) raw/counters.json is rewritten during the run, and a malformed counters.json passes the budget check.
  - Region source (review finding 10): "Accept tfvars Region (Recommended)".
- Work orders: WO-13-13 (infra-engineer, `scripts/**`) and WO-13-14 (experiment-engineer, `experiments/**`), run in parallel on disjoint paths, with shell and jq tests only and no sbt.

### Orchestrator scope note

WO-13-14 item (c), "the approval must also bind the validator" (review finding at `validate-experiment-manifest.sh:55`), was **not** one of the four the human chose. The orchestrator put it in the work order by mistake: that finding was only in the "Fix all 14 minors" option, which the human did not pick. The human decides at the gate whether to keep it or revert it.

### Human decisions after WO-13-14 (quoted)

- Out-of-scope validator binding: "Keep it (Recommended)". It is kept as accepted out-of-scope work and is not widened further. The residual gap remains: a commit that also removes the check is not caught.
- Revocation grammar: "Loose revocation (Recommended)". Approvals keep the strict whole-line rule. Any line containing EXPERIMENT-REVOKED or PLAN-REVOKED with the manifest's or plan's sha revokes it, wherever it appears, so mistakes fail closed. Routed to both experiment-engineer and infra-engineer.

---

## WO-13-14: experiment-engineer report (verbatim)

I've made all four repairs, and the whole `experiments/_contract` suite passes: 116 passed, 0 failed (the baseline before the changes was 87 passed, 0 failed). I also confirmed that the new tests fail when each fix is undone. Everything stayed under `experiments/**` and is uncommitted. Nothing touched AWS, sbt or `run-experiment.sh`.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-13-14 (Phase 13, L20, repair loop): review findings (a) anchored approval lines, (b) --no-renames in the drift check, (c) approval binds the validator, (d) secret-named profile variables

APPROVAL-LINE GRAMMAR AS IMPLEMENTED (bash [[ =~ ]] POSIX ERE, validate-experiment-manifest.sh, HUMAN-GATE stage):
  Lines are read with `read -r` and the CR is NOT stripped beforehand. \r below is one literal CR byte, added to the regex with $'\r'.
  APPROVED: ^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$
    where REC = EXPERIMENT-APPROVED experiment_id=([a-z][a-z0-9-]{2,63}) manifest_sha256=([0-9a-f]{64}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2}) cost_bound_usd=((0|[1-9][0-9]{0,5})\.[0-9]{2})
  REVOKED:  ^[[:blank:]]*([-*] )?(`EXPERIMENT-REVOKED manifest_sha256=<this manifest's sha>`|EXPERIMENT-REVOKED manifest_sha256=<this manifest's sha>)[[:blank:]]*\r?$
  Points to compare with infra-engineer:
    - leading and trailing whitespace is [[:blank:]], which means space or tab only;
    - the list marker is exactly "- " or "* " with one space, and at most one marker;
    - the backticks are exactly one balanced pair or none;
    - any revocation line anywhere in the file overrides any approval, whatever the order (exit 22 "the human revoked").

FILES CREATED (all under C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\fixtures\):
  - f12-env-var-secret-key.json, f12-env-var-secret-session.json, f12-env-var-secret-password.json, f12-env-var-secret-mixed-case.json
  - gate-not-record-rejected.md, gate-not-record-negated.md, gate-not-record-blockquote.md, gate-not-record-trailing.md, gate-not-record-unbalanced.md, gate-not-record-double-backtick.md, gate-not-record-double-marker.md, gate-not-record-plus-marker.md
  - gate-ok-bare.md, gate-ok-indented.md, gate-ok-beside-rejected.md
  - gate-revoked-first.md, gate-revoked-quoted.md

FILES MODIFIED (the experiments/ tree is untracked, so git shows it as ??):
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\validate-experiment-manifest.sh
    - (a) the old unanchored grep and regex are replaced by line-anchored APPROVED and REVOKED regexes in one read loop. The revocation is checked after the loop and still wins.
    - (b) the drift check now runs `git diff --no-renames --name-only`.
    - (c) new CONTRACT_DRIFT_RE='^experiments/_contract/'. Any changed path under it gives exit 30 with "HEAD <sha> changes the experiment contract experiments/_contract/** after $.code.commitSha <sha>; the approval binds the validator at that commit, so record a new code.commitSha and a new approval:" followed by the paths. I added no new exit code. The header's exit-code table is updated.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\schema\experiment-manifest.v1.schema.json
    - (d) envVar pattern is now ^(?!.*(KEY|SECRET|TOKEN|PASSWORD|CREDENTIAL|SESSION))(AWS_REGION|AWS_PROFILE|SCHOLARCHAIN_[A-Z0-9_]{1,64})$, plus a $comment.
    - Matching the words in upper case is effectively case-insensitive here, because the allowed characters are upper case only.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\lib\manifest-rules.jq
    - (d) new stage-13 rule sc_secret_named_env_vars as a second check: any string field whose key ends in "From" must not contain those words. It uses test(...; "i"), so it is case-insensitive.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\make-fixtures.sh: generates the 17 new fixtures.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\cases.tsv: 17 new cases.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\run-tests.sh
    - 5 CRLF cases, using copies derived under mktemp -d;
    - 3 direct tests of the stage-13 rule;
    - 4 throwaway-repo cases: rename into docs/agent-runs gives 30; derived table plus a second manifest under experiments/ gives 0; a change to experiments/_contract gives 30; the message names the file.
  - C:\Users\majee\scholarchain-cloud\experiments\README.md
    - documents the record-line grammar and its ERE, and the revocation rule;
    - documents the secret-name refusal on target fields;
    - updates the exit-30 row, the commit rule (--no-renames, the contract binding) and the tests list.

COMMANDS RUN (all in WSL with bash and jq-1.6, git 2.34.1; no sbt, no AWS, no run-experiment.sh):
  - bash experiments/_contract/tests/run-tests.sh (baseline): DONE status=PASSED passed=87 failed=0
  - bash experiments/_contract/tests/make-fixtures.sh experiments/_contract/tests/fixtures
  - bash -n on the validator, make-fixtures.sh and run-tests.sh: all OK
  - validator --checksum on ok-approved.json and on examples/query-load.pending.json: both print 0f95cd0e233d184053af2eb0dbece0a0717f31517958fe7d7e66a1ae74e61360
  - validator --gate-file gate-not-record-rejected.md ok-approved.json: rc=22, "no EXPERIMENT-APPROVED record"
  - bash experiments/_contract/tests/run-tests.sh (final): suite-rc=0, DONE status=PASSED passed=116 failed=0
  - mutation check: scratchpad mutate.sh copies the contract to the scratchpad, undoes one fix per copy, runs the suite, then deletes the copy

TEST RESULTS:
  - Final: 116 passed, 0 failed (87 existing plus 29 new).
  - With each fix undone:
    - (a) unanchored regex restored: 105 passed, 11 failed (all 8 gate-not-record cases, gate-ok-beside-rejected, gate-revoked-quoted, crlf gate-not-record-trailing).
    - (b) --no-renames removed: 115 passed, 1 failed ("code file renamed into docs/agent-runs/ -> 30" exits 0).
    - (c) contract rule disabled: 114 passed, 2 failed (both contract-drift repo cases exit 0).
    - (d) schema lookahead removed: 113 passed, 3 failed (the key, session and password cases exit 13, not 12, so the stage-13 rule still refuses them).
    - (d) stage-13 rule removed: 114 passed, 2 failed (the direct rule tests).

VALIDATION RESULTS:
  - Manifest: no approved experiment manifest exists (experiments/*/manifest.json matches nothing). The only example is examples/query-load.pending.json, and its canonical sha256 is unchanged at 0f95cd0e233d184053af2eb0dbece0a0717f31517958fe7d7e66a1ae74e61360. The ok-approved.json fixture sha is the same, and every gate fixture still references it.
  - Run IDs, commit SHA, raw result paths, checksums: none. No experiment was run.

ASSUMPTIONS:
  - "Whitespace" means space or tab ([[:blank:]]), and the list marker takes exactly one space.
  - The schema is not the only enforcement point, so I added the case-insensitive stage-13 rule as a second check.
  - Contract drift keeps exit 30 rather than a new code, so the exit-code table and infra's runner mapping stay as they are.

RISKS:
  1. Validator binding (c) is enforced by the validator at HEAD itself. A commit that weakens experiments/_contract and also removes this check would not refuse itself. A complete binding needs the runner (scripts/run-experiment.sh) to check `git diff --no-renames --name-only <commitSha> HEAD -- experiments/_contract/` on its own, or to run the validator taken from code.commitSha. Suggested route: infra-engineer.
  2. Under the shared grammar a revocation line with extra text, such as a trailing reason, is not a record and revokes nothing. gate-revoked-quoted.md (exit 0) pins this behaviour, and the README warns about it. If the human prefers revocations to fail closed, both rule sets must change together.
  3. CRLF gate files cannot be committed as fixtures, because .gitattributes (owned by build-engineer) normalizes *.md to LF. run-tests.sh derives CRLF copies at test time instead.
  4. Whether this grammar matches infra-engineer's PLAN-APPROVED grammar (WO-13-13) is not verified here. The orchestrator should compare the two regexes above.

MANUAL ACTION REQUIRED:
  - Orchestrator: compare the grammar above with infra-engineer's deploy-common.sh regex.
  - Human: decide on risks 1 and 2.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the experiments/** diff together with WO-13-13; test-engineer reruns scripts/check.sh, which calls experiments/_contract/tests/run-tests.sh
```

---

## WO-13-13: infra-engineer report (verbatim)

Orchestrator note: this report was written before the orchestrator's addendum (grammar alignment and the human's "Loose revocation" decision) reached infra-engineer. Its fail-closed rule for a malformed PLAN-REVOKED already matches that decision. The addendum asks for the word-boundary and different-sha cases to be confirmed and for the regexes to be reported.

## WO-13-13 repair: findings (a) to (d) are fixed in scripts/** and pass AWS-free checks; sbt not run

All four findings are fixed, edits are in `scripts/**` only and nothing is committed. Every changed script passes `bash -n` and ShellCheck. I did not run sbt or touch AWS. Most of `scripts/**` was already uncommitted Phase 13 work, so the pre-repair functions came from that working tree, not from HEAD.

`scripts/**` had no test harness. I wrote one in my scratch space. It copies `scripts/lib/{deploy,pipeline}-common.sh` into throwaway git repos and sources them; it runs no `scripts/*.sh` entry point. Its "old" mode restores the pre-repair functions word for word from `old-functions.sh`.
- Harness: `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\wo1313-harness.sh`
- Pre-repair copies: `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\old-functions.sh`
- Command: `wsl.exe -e bash -c "cd /tmp && bash <scratch>/wo1313-harness.sh /mnt/c/Users/majee/scholarchain-cloud old|new"`
- Old: `RESULT mode=old pass=10 fail=15`, exit 1. New: `RESULT mode=new pass=39 fail=0`, exit 0.

### Approval-line grammar as implemented (for the comparison with experiment-engineer)
This is in `scripts/lib/deploy-common.sh:180-195` (`DC_RECORD_PRE`, `DC_RECORD_POST`, `dc_record_line`). It is the same pre/post text that experiment-engineer's in-progress validator has at `:204-207`:
```
^[[:blank:]]*([-*] )?(`RECORD`|RECORD)[[:blank:]]*\r?$
```
The `RECORD` patterns:
```
PLAN-APPROVED environment=([a-z][a-z0-9]{1,15}) plan_sha256=([0-9a-f]{64}) git_sha=([0-9a-f]{40}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2})
PLAN-REVOKED plan_sha256=<the 64-hex plan sha>
```
I also rebuilt the runner's read of `cost_bound_usd` in `run-experiment.sh:290-299`. It now uses the same grammar with the validator's `EXPERIMENT-APPROVED` pattern, with the experiment ID and manifest checksum fixed. Before, it was an unanchored sed with `head -n 1`, so a quoted copy listed first could set the cost bound.

**Decision for you: one rule goes beyond experiment-engineer's.** In `dc_plan_approval` (`:219-220`, `:227`), a line that contains `PLAN-REVOKED` and the plan sha but is not a valid revocation record still refuses the deploy. Under the new strict grammar, a line like `PLAN-REVOKED plan_sha256=<sha> (superseded)` would otherwise be ignored and the approval would go through. The old prefix grammar honored that line. The validator has no matching rule for `EXPERIMENT-REVOKED`, so the two now differ there. Either ask experiment-engineer to mirror it, or tell me to remove it.

### (a) Approval lines anchored to the whole line
- **Fix:** `dc_plan_approval` (`deploy-common.sh:197-235`) parses both PLAN-APPROVED and PLAN-REVOKED with `dc_record_line`, and a revocation still wins. It also checks that the plan sha is 64 hex characters before using it in a pattern.
- **Docs:**
  - `plan.sh` still prints the same bare line to `approval.txt`, which matches the grammar.
  - `plan.sh` gains one note telling the human to paste it on a line of its own.
  - The `plan.sh` and `deploy.sh` header comments are updated.
  - `scripts/README.md` has a new "Gate record lines" section with the regex.
- **Before:**
  - The review's input ``- REJECTED, superseded: `PLAN-APPROVED ...` `` was accepted as `APPROVED human-architect`.
  - So were `not <record>`, `<record> (pending)`, a record with an unbalanced backtick, one in two pairs of backticks, and `- - <record>`.
- **After:**
  - All of those refuse with "has no PLAN-APPROVED record".
  - A bare record, ``- `rec` ``, ``* `rec` `` with trailing blanks and CRLF, and an indented record with a trailing tab still approve.
  - Anchored revocations refuse, whether they come before or after the approval.
  - Malformed and quoted revocations refuse (fails closed).

### (b) Drift check sees renames
- **Fix:** `deploy-common.sh:165` is now `git diff --no-renames --name-only`. A grep of `scripts/**` finds no other code that computes changed paths for a drift or docs-only decision. The `status --porcelain` uses (`deploy-common.sh:59`, `pipeline-common.sh:158`, `plan.sh:89`) only test whether the tree is dirty, and any output counts.
- **Evidence:** commit A has `x/tool.sh`; commit B runs `git mv` to move it to `docs/agent-runs/phase-14/tool.sh`.
  - Default `git diff --name-only` lists only the docs path.
  - `--no-renames` lists both paths.
  - Before: `dc_code_equivalent A` returned 0 (counted as docs-only).
  - After: it returns 1 and prints `changed since the planned commit: x/tool.sh`.
  - A commit that only adds a gate file is still accepted, before and after.

### (c) No secret echo in run-experiment.sh
- **New helper:** `dc_sensitive_name` (`deploy-common.sh:275`) does a case-insensitive substring match on KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL and SESSION, the same words as `DeploymentConfig.SensitiveWords`.
- **Name check:** `run-experiment.sh:333-339` reads the `target.awsProfileFrom` name and refuses with exit 2 before the value is read and before any AWS call. Messages name the variable, never the value.
- **sts call:** `:358-366` sends stderr to `$work/sts.err` and shows at most 5 lines with the profile value replaced by `<value of VAR>`. The refusal reads "failed for the profile named by VAR".
- **Before:** the name check did not exist, and the refusal printed `for profile $profile`.
- **After:**
  - These names are refused: `SCHOLARCHAIN_API_KEY`, `_SECRET_X`, `_GH_TOKEN`, `_DB_PASSWORD`, `_CREDENTIALS`, `_SESSION_NAME`, and lowercase `scholarchain_api_key`.
  - `SCHOLARCHAIN_AWS_PROFILE` and `SCHOLARCHAIN_EXPERIMENT_PROFILE` are accepted.
  - `SCHOLARCHAIN_MONKEY` is also refused, because it contains KEY. That matches `visible`'s substring rule.
- **Limit of the evidence:** the masking line itself was only checked by reading the code and by ShellCheck. Running the script is blocked for me.

### (d) Raw counters immutability and the counters check
- **Live file moved:**
  - The driver now gets `SC_EXP_COUNTERS_FILE=$work/counters.live.json` (`:503`, `:512`).
  - After `wait`, that file is copied once to `raw/counters.json` with noclobber `cat >` (not `cp`), then made read-only (`:536-556`).
  - If `raw/counters.json` already exists (the driver wrote one), the copy fails and the run fails.
- **New helpers in `deploy-common.sh`:**
  - `dc_counters_problem` (`:285`) requires exactly one JSON object with numeric `requests`, `modelCalls` and `tokens`, each >= 0. It reports jq's parse error in the reason instead of hiding it.
  - `dc_counters_breach` (`:304`) returns nonzero on a jq error and no longer reads missing counters as 0.
- **Outcome:** during the run, an unusable live file is skipped. After the driver exits, a problem marks the run failed with exit 1 and `::fail:: [run-experiment] EXECUTE code=1 counters unreadable or incomplete: <reason>`. The failure is recorded even when another failure decided the outcome.
- **Abort path:** a run that ends before the copy adds a failure entry saying the counters were not copied (`:212-215`).
- **Header and README:** the driver interface is updated.
- **Before:** truncated `{"requests": 5`, `{}`, an empty file, missing `tokens`, two JSON values, an array, and a negative count all gave no breach. The file existed, so the run was recorded as `succeeded`.
- **After:** each is refused with a reason, for example "not valid JSON (parse error: Unfinished JSON term at EOF at line 1, column 14)" or "missing, non-numeric, or negative counters: requests, modelCalls, tokens". A good file is accepted, `requests 11 > requestBudget 10` is reported, and a jq error returns nonzero.
- **Limit of the evidence:** the EXECUTE wiring is checked by reading the code and by ShellCheck only.

**INT/TERM result: the driver can still write into raw/, so I could not confirm the opposite.** The counters file is now outside raw/. But the driver interface still passes `--raw-dir "$RAW"` (`:519`) and tells the driver to write its results there. On INT or TERM, `on_signal` sends TERM and exits 4, and `on_exit` writes the record and seals raw/ straight away without waiting for the driver. For up to the `--kill-after=60s` window the driver can still write result files into raw/, so SHA256SUMS can disagree with what is on disk. Per the work order I did not fix this.

### Effect on AutomationStaticContractSpec
I expect no breakage, by reading the spec; I did not run it.
- `deploy.sh` changed only in header comments, so the gate-order line positions are the same, including the `dc_plan_approval` call.
- No `set +e`, no apply, and no literal `aws ` call was added.
- The new `plan.sh` note does not contain "apply".
- The top-level scripts still start with `set -euo pipefail`.

STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-13-13 (Phase 13, L15, repair loop for review findings a-d)
FILES CREATED: none in the repository (scratch only: the harness and old-functions.sh above)
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\scripts\lib\deploy-common.sh
- C:\Users\majee\scholarchain-cloud\scripts\run-experiment.sh
- C:\Users\majee\scholarchain-cloud\scripts\plan.sh
- C:\Users\majee\scholarchain-cloud\scripts\deploy.sh (comments only)
- C:\Users\majee\scholarchain-cloud\scripts\README.md
COMMANDS RUN:
- `wsl.exe -e bash -c "bash <scratch>/wo1313-harness.sh <repo> old"`: exit 1, pass=10 fail=15 (old behavior reproduced)
- the same with `new`: exit 0, pass=39 fail=0
- `wsl.exe -e bash -c "bash scripts/check.sh --skip-sbt --skip-terraform-init"`, run twice: `DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check`, EXIT=0
- read-only `git diff`, `git status` and greps
- Blocked by guard-dangerous SCRIPT-EXECUTOR, not retried: a sed read of run-experiment.sh and a sed read of deploy.sh. I used Read and Grep instead.
TEST RESULTS:
- Harness: new pass=39 fail=0; old fail=15.
- EXPERIMENT-CONTRACT inside check.sh: `DONE status=PASSED passed=116 failed=0`. This ran against experiment-engineer's in-progress tree.
- sbt was not run, per the work order.
VALIDATION RESULTS:
- fmt: TERRAFORM-FMT ok (Terraform unchanged)
- validate: TERRAFORM-VALIDATE ok, roots=3 (no init)
- plan: not run (not authorized; scripts-only change)
- bash -n: BASH-SYNTAX ok, files=21. Every scripts/ file is ok, including lib/deploy-common.sh, run-experiment.sh, plan.sh and deploy.sh.
- ShellCheck: SHELLCHECK ok, files=21. All four changed files pass with no accepted exclusions.
- security scan: tfsec reported findings (warning only, without --strict). It scans Terraform, which this work order did not change.
ASSUMPTIONS:
- The "before" baseline is the uncommitted Phase 13 working tree, restored word for word in old-functions.sh, because HEAD has no Phase 13 helpers.
- A malformed revocation should fail closed.
- All three counters are required, because the budget check reads all three.
RISKS:
- The run-experiment.sh wiring for (c) and (d) is checked by code reading and ShellCheck only; I am not allowed to run the script.
- The INT/TERM seal race on driver result files in raw/ remains (described above).
- The other `dc_awsj` calls in VERIFY-ENVIRONMENT and RESOLVE-OUTPUTS still pass AWS stderr to the terminal. They only run after sts has succeeded.
- The fail-closed revocation rule differs from the experiment validator.
MANUAL ACTION REQUIRED:
- The orchestrator compares the grammar with WO-13-14 and decides on the fail-closed revocation rule.
- test-engineer re-runs the full scripts/check.sh with sbt.
- If wanted, test-engineer turns the scratch harness cases into a tests/** suite.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer diff review of scripts/**, then test-engineer's full `scripts/check.sh` (sbt check) in WSL, then the Phase 13 human gate.

### Orchestrator grammar comparison

- The approval-line wrapper is the same in both: `^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$`.
- infra-engineer's fail-closed revocation already matches the human's "Loose revocation" decision.
- experiment-engineer's mirror is in progress (WO-13-14b).

---

## WO-13-11: test-engineer `scripts/check.sh` run in WSL (verbatim)

Orchestrator note: this run started at 10:29:54 CST, before the WO-13-13 and WO-13-14 script edits, so its EXPERIMENT-CONTRACT count (87) predates the repair. Its two sbt failures were routed to test-engineer under WO-13-15.

## WO-13-11 result: `scripts/check.sh` FAILED in WSL (exit 1)

`bash scripts/check.sh` ran in WSL from /mnt/c/Users/majee/scholarchain-cloud, 10:29:54 to 11:17:32 CST. It exited 1 and printed `DONE status=FAILED failed=1 skipped=none`. The one failing gate is SBT-CHECK. Every other gate passed.

Two contract tests failed in the full run, and both failed again when I reran each suite once with testOnly. R-ADV19-TO-GRAPH, the test that failed in the earlier run, passed both times.

Before starting, no sbt or java process was running in WSL (`ps aux`) or on Windows (`tasklist`). I edited no files.

### Gate results (all observed)
| `::step::` | Result | Printed detail |
|---|---|---|
| AGENT-CONSTITUTION | `::ok::` | Validator: `RESULT: PASS - 267 passed, 0 failed, 0 warnings` |
| JSON-CONFIG | `::ok::` | files=9 |
| HOOK-SYNTAX | `::ok::` | files=6 |
| BASH-SYNTAX (shell syntax) | `::ok::` | files=21 |
| SHELLCHECK | `::ok::` | files=21 |
| EXPERIMENT-CONTRACT (contract validation) | `::ok::` | `DONE status=PASSED passed=87 failed=0` |
| EXPERIMENT-MANIFESTS (schema validation) | `::ok::` | manifests=0, so nothing was validated |
| TERRAFORM-FMT | `::ok::` | |
| TERRAFORM-VALIDATE | `::ok::` | roots=3; "Success! The configuration is valid." for bootstrap/state-backend, environments/course and environments/prod |
| SECURITY-SCAN (tfsec) | no `::ok::` or `::fail::` line | Warning only: "548 passed, 119 potential problem(s)", "308 passed, 75 potential problem(s)", "10 passed, 1 potential problem(s)", then `WARN: tfsec reported findings ... (--strict makes them fatal)` |
| SBT-CHECK | **`::fail:: [check] sbt check`** | |

Terraform is installed in WSL (/usr/bin/terraform), so the gates ran and were not skipped. jq, sbt and java are also installed. sbt is 1.11.7 on Corretto Java 17.0.21.

### Inside sbt check
- **Build policy:** OK.
- **scalafmt check:** `[success]`.
- **Test/compile:** completed. Nothing was recompiled.
- **Test runs:** 10 runs, 3646 tests: 3643 passed, 2 failed, 1 canceled, 0 ignored. The log does not name the project for each summary; contractTests and sparkFixtureTests are identified by their failure and run order.
  - Eight module runs, all passing: 774, 258 (1 canceled), 189, 204, 774, 490, 137, 148.
  - contractTests: 607 passed, 2 failed (609 run, 54 suites).
  - sparkFixtureTests: 63 passed.
- **Canceled test:** RealRunRenderSpec "every semantic-summary row of a real run renders" (`SCHOLARCHAIN_RAG_REAL_RUN_DIR not set`).
- **Final sbt error:** `[error] (contractTests / Test / test) sbt.TestsFailedException: Tests unsuccessful`, `Total time: 2564 s (0:42:44.0)`.
- **`tests reported:` line:** not printed. `markTestRun` did not run because tests failed.

### Failures
**1. DownstreamTimeoutSpec, "R-ADV19-TO-SYNC: a hung workflow makes a SYNC query 504 with its job ID; the job agrees"**
- Full run: `*** FAILED *** (3 seconds, 439 milliseconds)` with `2461 was not less than 1500 2461 ms (DownstreamTimeoutSpec.scala:99)`.
- testOnly rerun, no other sbt running: `*** FAILED *** (2 seconds, 285 milliseconds)` with `1983 was not less than 1500 1983 ms (DownstreamTimeoutSpec.scala:99)`. The suite was 8 passed, 1 failed.
- Setup: `sync-timeout-millis = 200`, workflow sleeps 2500 ms, and the assertion is under 1500 ms.
- Same suite: R-ADV19-TO-GRAPH passed both times (6.3 s and 17.7 s per test, within bounds), so the earlier failure did not recur.

**2. NeptuneTimeoutSpec, "R-ADV15-NOPARTIAL: a hang at depth 2 is a Timeout, never 'no path within the depth'"**
- Full run: `*** FAILED *** (1 second, 554 milliseconds)`.
- testOnly rerun: `*** FAILED *** (5 seconds, 331 milliseconds)`. The suite was 8 passed, 1 failed.
- Both times: `Left(Timeout("shortestPaths/shortest-paths-d1", 150)) did not equal Left(Timeout("shortestPaths/shortest-paths-d2", 150)) (NeptuneTimeoutSpec.scala:120)`.

### Who should fix what
- **NeptuneTimeoutSpec belongs to me (test-engineer), and the fault looks like the test, not storage.** The depth-1 scripted read answers immediately but still hits the 150 ms deadline. The test is the first in the suite and does not use the `warmedUp` pre-load that WO-13-06 added to the sibling cases for exactly this cold-JVM race on WSL `/mnt/c`. The adapter answering Timeout for d1 is the behaviour WO-13-06 calls correct. The fix is a test-engineer work order: warm up, or let d1 answer before the 150 ms clock matters. I made no change, as this work order forbids edits.
- **DownstreamTimeoutSpec belongs to me; the code under test belongs to service-engineer (`modules/services/**`).** I cannot tell yet whether this is a production defect or the timer catching first-use class loading. It is the suite's first SYNC POST, and the time includes cold loading of the query and job path. `JobRunner.await` does bound its wait at `deadlineAt`. But the measured 1983 to 2461 ms is close to the 2500 ms workflow sleep. There are also uncommitted service-engineer changes in this path: `JdkHttpTransport.scala` (+185 lines), new `RequestDeadlines.scala`, `ApiSettings.scala`, `ResilientGuard.scala`. Next step: rerun with a warm-up request, or on the pre-change commit, to separate the two before assigning a fix.

### Note
A read-only `ls` on `.claude/.last-test-run` was blocked by guard-dangerous `[TEST-MARKER-FORGERY]`. I did not retry it and never wrote that file.

Files are in C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad:
- check.log (full output, 6343 lines)
- rerun.log
- rerun2.log

```text
STATUS: FAILED
OWNER: test-engineer
WORK ORDER: WO-13-11 (Phase 13, L13) - run bash scripts/check.sh in WSL and report
FILES CREATED: none in the repository (logs only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\check.log, rerun.log, rerun2.log)
FILES MODIFIED: none
COMMANDS RUN:
  - wsl ps aux | grep sbt|java ; tasklist | grep java|sbt -> no processes
  - wsl: bash scripts/check.sh (repo root) -> EXIT=1, DONE status=FAILED failed=1 skipped=none
  - wsl: sbt -batch 'contractTests/testOnly ...DownstreamTimeoutSpec' 'contractTests/testOnly ...NeptuneTimeoutSpec' -> exit 1 after the first command (Downstream failed, so Neptune did not run)
  - wsl: sbt -batch 'contractTests/testOnly scholarchain.tests.adversarial.neptune.NeptuneTimeoutSpec' -> exit 1
  - read-only git status/diff/log and source reads
TEST RESULTS (full run, observed):
  - module runs: 774/0/0, 258/0/1 canceled (RealRunRenderSpec, env var not set), 189/0/0, 204/0/0, 774/0/0, 490/0/0, 137/0/0, 148/0/0
  - contractTests: 607 passed / 2 failed / 0 canceled (609 run, 54 suites)
      FAILED DownstreamTimeoutSpec "R-ADV19-TO-SYNC ..." : 2461 was not less than 1500
      FAILED NeptuneTimeoutSpec "R-ADV15-NOPARTIAL: a hang at depth 2 ..." : Timeout(d1,150) != Timeout(d2,150)
  - sparkFixtureTests: 63/0/0
  - total: 3643 passed / 2 failed / 1 canceled of 3646
  Reruns (testOnly, once each):
  - DownstreamTimeoutSpec: 8 passed / 1 failed; R-ADV19-TO-SYNC FAILED again, 1983 was not less than 1500; R-ADV19-TO-GRAPH passed
  - NeptuneTimeoutSpec: 8 passed / 1 failed; same test FAILED again with the same Timeout(d1) vs Timeout(d2) mismatch
VALIDATION RESULTS: AGENT-CONSTITUTION ok (267/0/0); JSON-CONFIG ok (9); HOOK-SYNTAX ok (6); BASH-SYNTAX ok (21); SHELLCHECK ok (21); EXPERIMENT-CONTRACT ok (87 passed, 0 failed); EXPERIMENT-MANIFESTS ok (0 manifests); TERRAFORM-FMT ok; TERRAFORM-VALIDATE ok (3 roots); SECURITY-SCAN warning only (tfsec 119 + 75 + 1 potential problems, not fatal without --strict); SBT-CHECK fail (scalafmt check success, Test/compile success, contractTests/Test/test failed); "tests reported:" line not printed (markTestRun not reached).
ASSUMPTIONS: The failing tests are deterministic in this WSL setup, since each failed in the full run and the isolated rerun. The 50 uncommitted non-test changes were already in the tree at session start and are not mine.
RISKS: R-ADV19-TO-SYNC may be a real SYNC-deadline regression from the uncommitted service-engineer transport and deadline changes, or the timer may be catching cold class loading; not yet separated. The NeptuneTimeoutSpec defect is in the test and will fail on any cold or slow JVM until fixed. tfsec findings stay warnings unless --strict is used. EXPERIMENT-MANIFESTS validated zero manifests.
MANUAL ACTION REQUIRED: Orchestrator to route the two findings below. The timing failures stay in place, unfixed by this work order.
BLOCKED-ON OWNER: test-engineer (follow-up work order to fix the NeptuneTimeoutSpec warm-up race); service-engineer (look into R-ADV19-TO-SYNC SYNC 504 latency of 1983 to 2461 ms against a 200 ms sync timeout, or confirm it is cold-start, with uncommitted JdkHttpTransport/RequestDeadlines changes in scope)
BLOCKED-ON EVIDENCE: check.log lines 5734-5735 and 5782-5786; rerun.log (TO-SYNC 1983 ms); rerun2.log (NeptuneTimeoutSpec d1 timeout); NeptuneTimeoutSpec.scala:120 and DownstreamTimeoutSpec.scala:99
NEXT GATE: Rerun bash scripts/check.sh in WSL after both findings are resolved; done needs EXIT=0 and a printed "tests reported:" line.
```

---

## WO-13-13 addendum: infra-engineer report (verbatim)

## WO-13-13 addendum: approval grammar aligned, revocation is now the loose fail-closed rule, all scratch cases pass

My first WO-13-13 report still stands for findings (b), (c) and (d), which are unchanged. This addendum changes only the (a) revocation handling. My earlier extra rule (a revocation line that is malformed refuses) is gone; the loose rule you specified replaces it. Changes are in `scripts/**` only and uncommitted. I did not run sbt, call AWS, or edit `tests/**`.

### 1. Approval grammar (strict, matches experiment-engineer's)
`scripts/lib/deploy-common.sh`, `DC_RECORD_PRE`, `DC_RECORD_POST` and `dc_record_line`:
```
^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$
```
- In the code, `pre='^[[:blank:]]*([-*] )?'` and `post='[[:blank:]]*'$'\r''?$'`. This is the same text as `experiments/_contract/validate-experiment-manifest.sh:204-205`.
- Lines are read with `IFS= read -r`, so the CR is kept and matched as a literal `$'\r'`.
- REC for plans:
  ```
  PLAN-APPROVED environment=([a-z][a-z0-9]{1,15}) plan_sha256=([0-9a-f]{64}) git_sha=([0-9a-f]{40}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2})
  ```
- `run-experiment.sh` reads `cost_bound_usd` from the gate with the same grammar. Its REC is the validator's EXPERIMENT-APPROVED pattern with `experiment_id` and `manifest_sha256` fixed to this run's values.

### 2. Revocation (loose, fails closed)
New `dc_revocation_line` in `deploy-common.sh`, called by `dc_plan_approval`. A line revokes when it matches both of these, in either order and anywhere on the line:
```
token: (^|[^A-Za-z0-9_-])PLAN-REVOKED([^A-Za-z0-9_-]|$)
field: (^|[^A-Za-z0-9_])plan_sha256=<sha>([^0-9A-Fa-f]|$)
```
- `<sha>` is first checked to be exactly 64 lowercase hex.
- A revocation is checked on every line and always overrides an approval.
- `run-experiment.sh` does not parse EXPERIMENT-REVOKED. The validator still checks revocations at VALIDATE-MANIFEST, before the runner reads the cost bound. So no runner change was needed for revocations.

**Possible mismatch for the WO-13-14 comparison:** the field check accepts uppercase hex as "longer hex" (`[^0-9A-Fa-f]`). If experiment-engineer uses `[^0-9a-f]` for EXPERIMENT-REVOKED, the two differ by uppercase hex only.

`scripts/README.md` "Gate record lines" now documents both rules. The `deploy.sh` header comment is updated; it is comments only.

### Regression cases
Harness: `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\wo1313-harness.sh`, run in WSL. It sources copies of `scripts/lib` in throwaway git repos. "Old" mode restores the pre-repair functions word for word from `old-functions.sh` in the same folder.
- **Old:** `RESULT mode=old pass=18 fail=21`.
- **New:** `RESULT mode=new pass=53 fail=0`.

Approval cases added in this round. Each refuses in new mode; all but the first were wrongly approved in old mode:
- `-REC` (marker with no space), which old mode also refused
- `-  REC` (marker with two spaces)
- `REC\r x` (CR not at the end of the line)
- `+ REC` (wrong marker)
- `` `REC `` (backtick on one side only)

Cases from the first report still pass:
- Approved: a bare line, ``- `REC` ``, ``* `REC` `` with CRLF, and an indented line with a trailing tab.
- Refused: ``- REJECTED, superseded: `REC` ``, a prose prefix, a trailing comment, an unbalanced backtick, two pairs of backticks, and `- - REC`.

Revocation cases that now refuse as revoked:
- a record line
- a revocation before the approval
- `- REVOCATION (superseded)`
- ``- see: `REVOCATION` ``
- the fields in reverse order with prose and CRLF (old mode approved this)
- ``- REJECTED: `REVOCATION` ``
- `PLAN-REVOKED: plan_sha256=<sha>` with the sha at the end of the line (old mode approved this)

Revocation cases that do not revoke, so the plan stays approved:
- a revocation naming another sha
- `XPLAN-REVOKED`
- `PLAN-REVOKED-X`
- the sha followed by one more hex character
- `xplan_sha256=`
- the token with no sha

STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-13-13 addendum (approval grammar alignment, loose revocation)
FILES CREATED: none in the repository (scratch harness only)
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\scripts\lib\deploy-common.sh
- C:\Users\majee\scholarchain-cloud\scripts\README.md
- C:\Users\majee\scholarchain-cloud\scripts\deploy.sh (header comment only)
- From the first report, unchanged in this round: scripts\run-experiment.sh, scripts\plan.sh
COMMANDS RUN:
- Harness old and new (results above).
- `wsl.exe -e bash -c "bash scripts/check.sh --skip-sbt --skip-terraform-init"`: EXIT=0, `DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check`.
TEST RESULTS:
- Harness new: pass=53 fail=0.
- EXPERIMENT-CONTRACT (run inside check.sh): `DONE status=PASSED passed=128 failed=0`.
- sbt: not run, per the work order.
VALIDATION RESULTS:
- fmt: TERRAFORM-FMT ok. Terraform is unchanged.
- validate: TERRAFORM-VALIDATE ok, roots=3.
- plan: not run (not authorized).
- bash -n: BASH-SYNTAX ok, files=21, including deploy-common.sh, deploy.sh, plan.sh and run-experiment.sh.
- ShellCheck: SHELLCHECK ok, files=21.
- security scan: tfsec findings reported as a warning only. Terraform is unchanged.
ASSUMPTIONS:
- The token boundary treats `-` and `_` as word characters, so `PLAN-REVOKED-X` does not match.
- The field boundary excludes letters, digits and `_` before `plan_sha256`.
RISKS:
- Any line holding both the token and the sha revokes, including prose such as "PLAN-REVOKED was not applied to plan_sha256=<sha>". This is the fail-closed behavior chosen by the human.
- The uppercase-hex boundary may differ from experiment-engineer's (see above).
- The INT/TERM race on driver result files in raw/ remains, as in the first report.
MANUAL ACTION REQUIRED:
- The orchestrator compares the regexes with WO-13-14.
- test-engineer runs the full `scripts/check.sh` with sbt.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer diff review of scripts/**, then the full `scripts/check.sh` in WSL, then the Phase 13 human gate.

---

## WO-13-14b: experiment-engineer report (verbatim)

I've switched revocation to the loose, fail-closed rule; approvals keep the strict whole-line grammar. The full `experiments/_contract` suite passes, 128 passed and 0 failed (116 before this follow-up). The mutation check shows the new tests catch each part of the rule.

My first two attempts at the strict-revocation mutation (r1) were invalid: shell quoting broke the injected code. The first made every line count as a revocation; the second ran the backticks as a command and failed with exit 127. I don't count those results; the third attempt was valid and is the one reported.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-13-14b (follow-up to WO-13-14): loose, fail-closed revocation rule; risk 1 (validator binding) left unchanged as decided

REVOCATION RULE AS IMPLEMENTED (bash [[ =~ ]] POSIX ERE, validate-experiment-manifest.sh, HUMAN-GATE stage):
  Lines are read with `read -r`, and the CR is not stripped. A line revokes only if it matches BOTH of these:
    rev_tok_re='(^|[^A-Za-z0-9_-])EXPERIMENT-REVOKED([^A-Za-z0-9_-]|$)'
    rev_sha_re="(^|[^A-Za-z0-9_])manifest_sha256=$sha([^0-9A-Fa-f]|\$)"   ($sha = this manifest's canonical sha256)
  - The token and the sha can be in either order, anywhere on the line, with any text, backticks, quotes or list markers around them.
  - A revocation anywhere in the file overrides any approval. The check runs after the read loop and exits 22 with "the human revoked manifest_sha256=<sha>".
  - A CR is not a hex character, so CRLF lines work.
  - Boundary choices for comparison with infra-engineer's PLAN-REVOKED rule:
    - the token boundary excludes [A-Za-z0-9_-] on both sides;
    - the key boundary excludes [A-Za-z0-9_] before "manifest_sha256";
    - the sha boundary excludes upper- and lower-case hex after it.
  Approval grammar is unchanged from WO-13-14: ^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$

FILES CREATED (C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\fixtures\):
  - gate-revoked-reason.md (exit 22)
  - gate-revoked-prose.md (exit 22)
  - gate-revoked-sha-first.md (exit 22)
  - gate-revoked-other-sha.md (exit 0, does not revoke)
  - gate-revoked-longer-hex.md (exit 0)
  - gate-revoked-prefixed-token.md (exit 0)
  - gate-revoked-prefixed-key.md (exit 0)
  - gate-revoked-token-only.md (exit 0: token and sha are present but not as manifest_sha256=<sha>)

FILES MODIFIED:
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\validate-experiment-manifest.sh: the strict rev_re is replaced by rev_tok_re plus rev_sha_re; the comment is updated.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\make-fixtures.sh: the 8 new gate fixtures.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\cases.tsv: gate-revoked-quoted.md now expects 22 "the human revoked"; 8 new cases; the section comment is corrected.
  - C:\Users\majee\scholarchain-cloud\experiments\_contract\tests\run-tests.sh: 4 new CRLF cases (gate-revoked-quoted, -reason and -prose expect 22; gate-revoked-other-sha expects 0).
  - C:\Users\majee\scholarchain-cloud\experiments\README.md: the approval grammar is now stated as approvals only; step 4 documents the loose revocation rule and its two EREs.
  - Regenerated fixture: gate-revoked-quoted.md, contents unchanged; only its expected exit changed.

COMMANDS RUN (WSL: bash 5.1.16, jq-1.6, git 2.34.1; no sbt, no AWS, no run-experiment.sh):
  - bash -n on the validator, make-fixtures.sh and run-tests.sh: syntax-ok
  - bash experiments/_contract/tests/make-fixtures.sh experiments/_contract/tests/fixtures: 90 fixtures
  - bash experiments/_contract/tests/run-tests.sh: suite-rc=0, DONE status=PASSED passed=128 failed=0
  - mutation check (scratchpad mutate2.sh and mutate3.sh): copies the contract, undoes one part, runs the suite, deletes the copy

TEST RESULTS:
  - Full suite: 128 passed, 0 failed. That is 116 from WO-13-14 plus 12 new: 8 table cases and 4 CRLF cases.
  - Mutation check:
    - r1, strict whole-line revocation restored (valid third attempt): 121 passed, 7 failed. The failures are gate-revoked-quoted, -reason, -prose and -sha-first, plus the CRLF quoted, reason and prose cases.
    - r2, token boundary removed: 127 passed, 1 failed (gate-revoked-prefixed-token).
    - r3, sha trailing boundary removed: 127 passed, 1 failed (gate-revoked-longer-hex).
    - r4, key leading boundary removed: 127 passed, 1 failed (gate-revoked-prefixed-key).
    - r5, token check dropped: 89 passed, 39 failed, because every approval line then counts as a revocation.

VALIDATION RESULTS:
  - Canonical sha256 of examples/query-load.pending.json and of the ok-approved.json fixture is unchanged at 0f95cd0e233d184053af2eb0dbece0a0717f31517958fe7d7e66a1ae74e61360 (gate-ok case passes against it).
  - No approved experiment manifest exists.
  - Run IDs, commit SHA, raw result paths, checksums: none. No experiment was run.

ASSUMPTIONS:
  - "Not hex" covers upper- and lower-case hex.
  - The word boundary on the token excludes [A-Za-z0-9_-], the same character set as the earlier rule.
  - The key "manifest_sha256" must not follow [A-Za-z0-9_], so "old_manifest_sha256=" does not revoke.
  - The token is case-sensitive.

RISKS:
  - Fail-closed by design: a line that mentions the token and this sha in any context, even a negation such as "not EXPERIMENT-REVOKED manifest_sha256=<sha>", revokes. This is the behaviour the human chose.
  - The boundary details must match infra-engineer's PLAN-REVOKED rule. I have not verified that.
  - Risk 1 (validator binding) remains as accepted.

MANUAL ACTION REQUIRED: Orchestrator compares the two EREs above with infra-engineer's PLAN-REVOKED regex in scripts/lib/deploy-common.sh.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the experiments/** diff together with WO-13-13; test-engineer reruns scripts/check.sh
```

### Orchestrator regex comparison (final)

- **Approval wrapper:** the same in both: `^[[:blank:]]*([-*] )?(`REC`|REC)[[:blank:]]*\r?$`.
- **Revocation token:** the same boundary in both, `(^|[^A-Za-z0-9_-])<TOKEN>([^A-Za-z0-9_-]|$)`.
- **Revocation field:** the same boundary in both, `(^|[^A-Za-z0-9_])<key>=<sha>([^0-9A-Fa-f]|$)`. Upper- and lower-case hex are excluded on both sides, so the possible mismatch infra-engineer flagged does not exist.

---

## WO-13-15: test-engineer report (verbatim)

## WO-13-15: both contractTests failures were cold start, and both are now fixed in tests/** only

Both failures came from class loading on a cold JVM, not from a production regression. With a one-time warm-up outside every measured deadline, both suites pass in WSL and on Windows. On the warm path the SYNC 504 comes back in about 210 ms, every time, on both platforms. That is far under the 1500 ms bound and nowhere near the 2500 ms workflow sleep, so the SYNC deadline does cut the wait. No BLOCKED-ON for service-engineer.

### 1. NeptuneTimeoutSpec (R-ADV15-NOPARTIAL, hang at depth 2)
- **Diagnosis confirmed.** This is the suite's first test and it did not use `warmedUp`. Before the fix it failed in the isolated WSL rerun (rerun2.log) with `Timeout(shortestPaths/shortest-paths-d1,150)`: the immediate depth-1 answer missed the 150 ms deadline. Even with the fix, this test's first case still takes 3.5 to 4.2 s in WSL and 0.5 s on Windows. That time is the warm-up's class loading, now spent outside the deadline.
- **Fix.** I added `assert(warmedUp)` before the `ReadDeadline(Deadline, 2, 2)` is built, with a comment. The assertions are unchanged:
  - the result must be exactly `Left(Timeout("shortestPaths/shortest-paths-d2", 150))`;
  - `ms < Deadline + Slack`;
  - d2 is sent once, with no retry;
  - d3 is never sent.

### 2. DownstreamTimeoutSpec (R-ADV19-TO-SYNC)
- **First attempt.** I first warmed up with an instant workflow under the test's own `sync-timeout-millis = 200` config. That warm-up itself failed cold in WSL: an instant workflow came back as 504 TIMEOUT after 1255 ms. This is direct evidence that a cold first query costs over a second before any workflow time.
- **Final warm-up (`syncRouteWarmedUp`, a lazy val).** It runs on its own stack with the kit's default 5000 ms SYNC timeout, in two steps:
  1. An instant workflow: POST 200, then GET job (SUCCEEDED), then GET result 200.
  2. A workflow held on `workflow.block()` (a gate, never a sleep) with `constraints.timeoutMillis = 50`: POST 504 TIMEOUT with a jobId, then GET job FAILED, then GET result 409 JOB_FAILED. The gate is released straight away in a `finally`.
- **Measured request.** It is unchanged: 200 ms SYNC timeout and a 2500 ms workflow sleep. The `ms < 1500` assertion is unchanged too. It now runs first, and its message gives the measured time, the response status and the body. The 504, jobId, FAILED job and 409 assertions are kept.
- **What the test itself measured** (Router log, POST /v1/query): 216 ms in WSL, 234 ms on Windows.
- **Five warm measurements in one JVM.** These came from a temporary probe suite: one warm-up, then 5 hung SYNC requests, each on a fresh stack. A thread dump was set to fire if a request was still pending after 700 ms. It never fired, because no request got that far, so I took no jstack.
  - WSL (Corretto 17.0.21): **219, 208, 213, 209, 211 ms**, all 504 TIMEOUT with a jobId.
  - Windows (Oracle 21.0.8): **221, 215, 206, 207, 219 ms**, all 504 TIMEOUT with a jobId.
  - Warm-up cost in the probe JVM:
    - WSL: instant SYNC 200 in **2173 ms** cold, gated SYNC 504 in 370 ms.
    - Windows: instant SYNC 200 in 190 ms, gated SYNC 504 in 136 ms.
  - So a cold first query costs about 2 s on WSL `/mnt/c`, which matches the 1983 and 2461 ms failures.
- I deleted the probe file after measuring, and I recompiled the tests after deleting it.

### Test results (exact, observed)

| Platform / run | NeptuneTimeoutSpec | DownstreamTimeoutSpec | SyncTimeoutProbeSpec (temporary) |
|---|---|---|---|
| WSL, run 1 (log wo1315-wsl1.log) | 9/0/0 | 8/1/0: R-ADV19-TO-SYNC failed in my first warm-up (cold 504); I replaced that warm-up | not reached |
| WSL, run 2 (log wo1315-wsl2.log) | 9/0/0 | 9/0/0 | 1/0/0 |
| Windows (log wo1315-win1.log) | 9/0/0 | 9/0/0 | 1/0/0 |

Counts are passed/failed/skipped. In every run the R-ADV19-TO-SYNC failure was in my own warm-up, not a production failure.

### Residual items
- The Neptune fix and the measurements depend on the warm-up running before the timed calls. A future first-in-suite test with a deadline needs the same pattern.
- Compiling the tests shows a warning that existed before this work order and is not mine: an unused import at `tests/contracts/src/test/scala/scholarchain/tests/storage/BrokenFakeSelfCheckSpec.scala:5`. It is test-engineer owned and only a warning, but it could matter if warnings are fatal.
- Running sbt on Windows and then in WSL forced a full recompile in WSL (751 s). Allow for that before the final run.

```text
STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-13-15 (Phase 13, L13)
FILES CREATED: none kept. The temporary probe C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\SyncTimeoutProbeSpec.scala was created, run, and deleted.
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\neptune\NeptuneTimeoutSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\DownstreamTimeoutSpec.scala
COMMANDS RUN:
  - Before every sbt run: tasklist | grep java|sbt and wsl ps aux | grep sbt|java. No processes were found any time.
  - WSL: sbt -batch 'contractTests/testOnly ...NeptuneTimeoutSpec' 'contractTests/testOnly ...DownstreamTimeoutSpec' 'contractTests/testOnly ...SyncTimeoutProbeSpec'. EXIT=1: Downstream 8/1 (my first warm-up), so the probe did not run.
  - WSL: sbt -batch 'contractTests/Test/scalafmt' 'contractTests/testOnly ...DownstreamTimeoutSpec' 'contractTests/testOnly ...SyncTimeoutProbeSpec' 'contractTests/testOnly ...NeptuneTimeoutSpec'. EXIT=0. scalafmt reformatted 1 file (the probe).
  - Windows (Git Bash, sbt 1.11.7, Java 21.0.8): sbt -batch with the same three testOnly commands. EXIT=0.
  - WSL, after deleting the probe: sbt -batch 'contractTests/Test/scalafmtCheck' 'contractTests/Test/compile'. EXIT=0 ([success], 751 s, full recompile).
  - Not run, per the work order: full sbt check and scripts/check.sh.
TEST RESULTS:
  WSL final: NeptuneTimeoutSpec 9/0/0; DownstreamTimeoutSpec 9/0/0; probe 1/0/0
  Windows: NeptuneTimeoutSpec 9/0/0; DownstreamTimeoutSpec 9/0/0; probe 1/0/0
  WSL first iteration: DownstreamTimeoutSpec 8/1/0. R-ADV19-TO-SYNC failed in my first warm-up (instant workflow, 504 after 1255 ms under the 200 ms deadline). Owner: test-engineer, fixed.
  Warm SYNC 504 latencies: WSL 219, 208, 213, 209, 211 ms; Windows 221, 215, 206, 207, 219 ms. Measured request inside the test itself: WSL 216 ms, Windows 234 ms. Cold first query in the probe JVM: WSL 2173 ms, Windows 190 ms.
VALIDATION RESULTS: contractTests/Test/scalafmtCheck passed in WSL; contractTests/Test/compile passed in WSL after the probe was deleted. I made no edits outside tests/**: the non-test entries in git status are the ones already modified at session start.
ASSUMPTIONS: The 700 ms dump trigger was enough to catch a deadline that does not cut the wait; it never fired. Using a gate, not a sleep, to warm the timeout path fits the order's rule "must not sleep the hung workflow".
RISKS: Cold class loading on WSL /mnt/c costs about 2 s per first query, and other first-in-suite deadline tests may need the same warm-up. There is an unused-import warning, not mine, in tests/storage/BrokenFakeSelfCheckSpec.scala:5. The next WSL run will recompile fully because Windows compiled last.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none. Every warm SYNC 504 was under 225 ms on both platforms, so the deadline path (JobRunner.await, then completion.get(remaining), then atDeadline) does cut the wait.
NEXT GATE: The orchestrator's final full sbt check (scripts/check.sh) in WSL. Logs are under C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\ as wo1315-wsl1.log, wo1315-wsl2.log, wo1315-win1.log and wo1315-wsl3.log.
```

---

## WO-13-16 follow-up: human decisions (quoted)

- WO-13-16 re-check F1 (major, no committed scripts/** tests) is routed to infra-engineer as WO-13-17, as the critical/major rule requires.
- F2 and F3 (both caused by the counters repair): "Fix both (Recommended)". They are added to WO-13-17.
- F4 (revocation needs the field form `plan_sha256=<sha>` / `manifest_sha256=<sha>`): "Keep field form (Recommended)". No grammar change.

---

## WO-13-17: infra-engineer report (verbatim)

## WO-13-17: F1, F2 and F3 are fixed, and the new scripts/** suite fails when any fix is undone

All three findings are fixed in `scripts/**` only, and nothing is committed. The new suite passes on the current code: **137 passed, 0 failed**. I made 21 scratch copies, each with one fix undone, and the suite failed on every one; the unmutated control copy passed. `bash scripts/check.sh --skip-sbt --skip-terraform-init` in WSL exited 0. I did not change the revocation grammar (F4): tests now pin the field form. I ran no sbt, no AWS and no Terraform plan, apply or destroy.

### F1: committed suite, wired into check.sh
- **Suite:** `scripts/tests/run-tests.sh`. Test inputs are written inline, so there are no fixture files to normalize.
  - It copies `scripts/lib/{pipeline,deploy,experiment}-common.sh` into throwaway git repos under `mktemp -d` and sources the copies in subshells.
  - It reads `run-experiment.sh` as text only and runs no script under `scripts/`.
  - It ignores the user's git config (`GIT_CONFIG_NOSYSTEM`, `GIT_CONFIG_GLOBAL=/dev/null`, a temporary `HOME`, and `core.autocrlf false` in each repo).
  - It needs only bash, git, jq and coreutils, and it removes its temp dirs: 0 `/tmp/tmp.*` were left after the runs.
- **What it covers:**
  - **A, approval grammar:** 6 accepted lines and 15 refused lines, including the review's `- REJECTED, superseded:` input. Also ambiguity, environment mismatch, git_sha mismatch, a bad gate path, an untracked gate, and reading HEAD only.
  - **R, revocation:** 7 lines that revoke, and 11 that must not: a different sha, longer hex (lower and upper case), the prefixed token `XPLAN-REVOKED`, `PLAN-REVOKED-X`, the prefixed keys `xplan_sha256=` and `old_plan_sha256=`, the token with no sha, and three field-form pins (a bare sha, blanks around `=`, an upper-case sha).
  - **C, CRLF:** 6 cases, including a check that the committed blob really holds the CR.
  - **D, drift:** 8 cases in repos with `diff.renames true` set explicitly. One sanity case proves the default diff hides the old path.
  - **S, secret names:** 13 `dc_sensitive_name` cases, plus `er_profile_var_problem` (the value is never printed) and `er_masked_lines`.
  - **K, counters:** `dc_counters_problem` and `dc_counters_breach`: truncated, `{}`, empty, missing field, string, two values, array, negative, no file, valid, breach, a budget of 0, and jq error returns nonzero.
  - **X, runner helpers:** cost bound, driver directory (F2), counters copy, abort note (F3), and EXECUTE outcome.
  - **W, runner wiring:** 11 static checks of `run-experiment.sh`. They cover the name check coming before the value read and before any AWS call, no message printing the profile value, the driver-directory counters, one copy only after `wait`, and the abort note keyed on the attempted flag.
- **Refactor that made the runner testable:** the runner's decisions moved, with the same behaviour apart from F2 and F3, into the new `scripts/lib/experiment-common.sh`: `er_gate_cost_bound`, `er_profile_var_problem`, `er_masked_lines`, `er_driver_dir`, `er_finish_counters`, `er_uncopied_counters_note` and `er_execute_outcome`. The only visible change is cosmetic: the masked sts stderr lines are indented 4 spaces instead of 8.
- **Gate:** `check.sh` has a new `SCRIPTS-TESTS` gate after SHELLCHECK and before EXPERIMENT-CONTRACT, in the same style: `::step::`, then `::ok::`, or an entry in `failed+=` that prints `::fail:: [check] scripts-tests` and makes the exit nonzero. A missing suite file also counts as a failure. The failure path was confirmed by reading the code only, not by a failing check.sh run.

### Mutation proof
Scratch script: `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\wo1317-mutate.sh`. It undoes one fix per copy as a text edit. The old `dc_plan_approval` was taken word for word from `old-functions.sh` and was not committed.

| ID | Fix undone | Result |
|---|---|---|
| M0 | none (control) | 137 passed, 0 failed |
| M1 | pre-repair `dc_plan_approval` | 16 failed |
| M2 | strict whole-line revocation | 6 failed |
| M3 | revocation token boundary removed | 2 failed |
| M4 | sha trailing boundary removed | 2 failed |
| M5 | key leading boundary removed | 2 failed |
| M6 | CR no longer allowed at the end of a record line | 4 failed |
| M7 | `--no-renames` removed | 2 failed |
| M8 | `dc_sensitive_name` never refuses | 10 failed |
| M9 | runner has no name check | 2 failed |
| M10 | name check moved after the sts call | 2 failed |
| M11 | refusal prints `$profile` | 1 failed |
| M12 | no masking | 2 failed |
| M13 | `dc_counters_problem` prints nothing | 12 failed |
| M14 | old `dc_counters_breach` | 1 failed |
| M15 | live counters under `raw/` | 1 failed |
| M16 | copy without noclobber | 2 failed |
| M17 | unanchored cost-bound read | 3 failed |
| M18 | F2 undone in the runner | 1 failed |
| M19 | F2 undone in the library | 3 failed |
| M20 | F3 undone in the runner | 1 failed |
| M21 | F3 undone in the library | 1 failed |

Total: 22 runs, and the suite failed on all 21 mutations.

### F2: dedicated driver directory
- `er_driver_dir` creates `<work>/driver/` with mode 700, and `SC_EXP_COUNTERS_FILE` is now `<work>/driver/counters.live.json`.
- The driver-interface header and the README now say the directory belongs to the driver alone.
- Test: a hostile driver that runs `rm -f dir/*.jsonl` and writes `failures.jsonl` there leaves `<work>/failures.jsonl` byte-identical. A control test shows the same driver overwrites that file under the old layout.

### F3: no false abort note
- `on_exit` now keys the note on `counters_attempted` (from `ER_COUNTERS_ATTEMPTED`), not on whether the copy succeeded.
- Test: when the driver has already written `raw/counters.json`, the result is attempted=1, copied=0, the "could not copy" problem, the driver's file unchanged, and no note. The note still appears for attempted=0 when a live file exists.

### Item 4: AutomationStaticContractSpec
I checked this by reading the spec; I did not run sbt. The spec does not read check.sh at all. The deploy.sh gate lines are unchanged:
- `dc_require_clean_tree` at 114
- checksum at 122
- `dc_plan_approval` at 167
- sts at 176
- all before apply at 201, and `plan_file=` is assigned once, at 119

The new library contains no aws, terraform or `-auto-approve` code, and its only `set +` line is `set +o noclobber`, which the spec's regex does not match. `scripts/tests/` is outside the spec's TopLevel and Libraries scans.

### One guard block
guard-dangerous blocked my `cp` of run-experiment.sh to the scratchpad, and a compound grep that named it. I did not retry either. I used Read, Grep and Edit for the runner from then on. The mutation script copies the whole `scripts/` directory and edits that copy as text; it never executes the runner.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-13-17 (Phase 13, L15, repair loop): F1 committed scripts/** regression suite + check.sh gate; F2 driver subdirectory; F3 no false abort note; F4 grammar unchanged (field form kept)
FILES CREATED:
- C:\Users\majee\scholarchain-cloud\scripts\tests\run-tests.sh
- C:\Users\majee\scholarchain-cloud\scripts\lib\experiment-common.sh
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\scripts\run-experiment.sh (sources experiment-common.sh; cost bound, name check, masking, counters copy and outcome now through the helpers; F2 driver dir; F3 attempted flag; header driver interface)
- C:\Users\majee\scholarchain-cloud\scripts\check.sh (SCRIPTS-TESTS gate and header)
- C:\Users\majee\scholarchain-cloud\scripts\README.md (check.sh row, Experiments paragraph, new "Regression tests" section)
COMMANDS RUN (all WSL; bash, jq-1.6, git, shellcheck 0.8.0):
- bash -n on experiment-common.sh and run-tests.sh: OK
- shellcheck -x -S warning on experiment-common.sh, run-tests.sh, check.sh: OK (after an SC2034 directive in the library)
- bash scripts/tests/run-tests.sh: rc=0, DONE status=PASSED passed=137 failed=0; 0 temp dirs left
- bash <scratch>/wo1317-mutate.sh <repo>: M0 passed 137/0; M1-M21 each rc=1 (counts above)
- bash scripts/check.sh --skip-sbt --skip-terraform-init: CHECK_RC=0
- Blocked by guard-dangerous SCRIPT-EXECUTOR, not retried: a cp of run-experiment.sh to the scratchpad, and a compound grep naming it
TEST RESULTS: scripts suite 137 passed / 0 failed; mutation check 21 of 21 caught; EXPERIMENT-CONTRACT 128 passed / 0 failed; sbt not run (work order)
VALIDATION RESULTS: fmt: TERRAFORM-FMT ok / validate: TERRAFORM-VALIDATE ok roots=3 (no init) / plan: not run (not authorized, scripts-only change) / bash -n: BASH-SYNTAX ok files=23 / security scan: tfsec warning only (Terraform unchanged)
  Every gate line observed:
  ::ok:: AGENT-CONSTITUTION; ::ok:: JSON-CONFIG files=9; ::ok:: HOOK-SYNTAX files=6; ::ok:: BASH-SYNTAX files=23; ::ok:: SHELLCHECK files=23;
  ::ok:: SCRIPTS-TESTS (DONE status=PASSED passed=137 failed=0); ::ok:: EXPERIMENT-CONTRACT (DONE status=PASSED passed=128 failed=0);
  ::ok:: EXPERIMENT-MANIFESTS manifests=0; ::ok:: TERRAFORM-FMT; ::ok:: TERRAFORM-VALIDATE roots=3;
  SECURITY-SCAN: no ok/fail line, "WARN: tfsec reported findings ... (--strict makes them fatal)";
  SBT-CHECK: SKIPPED (--skip-sbt); final: DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check
ASSUMPTIONS:
- Moving the runner's decision logic into lib/experiment-common.sh is within "running functions in isolation"; behaviour is unchanged apart from F2 and F3.
- The suite runs from mktemp -d on a Linux filesystem (/tmp). The mode-700 and read-only checks assume POSIX permissions.
RISKS:
- Not testable without AWS or without executing run-experiment.sh (experiment-engineer only): the sts, ECS, EMR, S3 and CloudWatch calls; masking of the real AWS CLI stderr text (only synthetic stderr is tested); the mid-run breach poll and kill loop; the live trap sequence (on_signal, on_exit, write_final_record, seal_run) end to end.
- The W checks match the runner's text, so a harmless reformat of those lines fails them. That fails closed and needs a test update.
- Still open, unchanged: the INT/TERM seal race on driver result files in raw/, and the validator self-binding gap.
MANUAL ACTION REQUIRED: test-engineer runs the full scripts/check.sh (with sbt) in WSL; human gate.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-check of the scripts/** diff (the suite, experiment-common.sh, run-experiment.sh, check.sh, README), then test-engineer's full scripts/check.sh in WSL, then the Phase 13 human gate
```

The full logs are in WSL `/tmp` and are not durable: `/tmp/wo1317-run.log` (suite), `/tmp/wo1317-mut.log` (mutations) and `/tmp/wo1317-check.log` (check.sh).

---
