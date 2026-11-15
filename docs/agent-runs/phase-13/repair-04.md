# Phase 13 repair 04: final verification run and flaky timeout test

Assembled by the orchestrator. Agent reports are verbatim.

## Context

WO-13-19 (test-engineer) was the final run-and-report verification after repair-03: the Windows
`sbt -batch check`, then the full WSL `bash scripts/check.sh`. No edits were allowed.

The result: WSL passed every gate. On Windows, one test failed once under full-run load
(NeptuneTimeoutSpec R-ADV15-BOUND). It passed when rerun and in WSL. test-engineer traced it to a
timing race in the test itself, not to a production defect. The orchestrator is routing the
one-line test fix to test-engineer as WO-13-21.

## WO-13-19 report (test-engineer), verbatim

```text
STATUS: FAILED
OWNER: test-engineer
WORK ORDER: WO-13-19 (Phase 13, L13): final full verification run, Windows `sbt -batch check` and then WSL `bash scripts/check.sh`. Run and report only.

The WSL run passed and the Windows run did not. On Windows, `sbt -batch check` exited 1 because one test in NeptuneTimeoutSpec failed. It passed when I reran it once and it passed in the WSL run. The cause is a timing race in that test, not a production defect. The test is mine to fix (test-engineer), but this work order forbids edits, so it is unfixed.

## Platform 1: Windows (Git Bash), `sbt -batch check`
- Pre-check: `tasklist` showed no java or sbt process, and WSL `ps` showed none either.
- Exit code: 1.
- Observed `[success]` lines (before tests): "Total time: 0 s", "12 s", "32 s", and "316 s (0:05:16.0), completed Nov 15, 2026, 12:08:33 PM" (compile).
- Final lines: `[error] (contractTests / Test / test) sbt.TestsFailedException: Tests unsuccessful` and `[error] Total time: 136 s (0:02:16.0), completed Nov 15, 2026, 12:10:50 PM`.
- `tests reported:` line: none. The build stopped before the summary, so `markTestRun` did not run on Windows.
- Per-project counts (log order, succeeded/failed/canceled; project names inferred by matching the WSL log):

| Block | Suites | Succeeded | Failed | Canceled |
|---|---|---|---|---|
| 1 | 13 | 189 | 0 | 0 |
| 2 | 33 | 258 | 0 | 1 |
| 3 | 26 | 204 | 0 | 0 |
| 4 | 67 | 490 | 0 | 0 |
| 5 | 19 | 774 | 0 | 0 |
| 6 | 19 | 774 | 0 | 0 |
| 7 [Spark, Scala 2.12] | 15 | 110 | 0 | 27 |
| 8 [Spark, Scala 2.12] | 15 | 40 | 0 | 108 |
| 9 [spark-fixtures] | 13 | 0 | 0 | 63 |
| 10 [contractTests] | 54 | 608 | 1 | 0 |

The cancellations in blocks 7 to 9 are expected on Windows: the Spark runtime tests cancel there because Spark needs winutils.exe.

- The failure:
    NeptuneTimeoutSpec:
    - R-ADV15-BOUND: a late result after a timeout is dropped and never reaches a later caller *** FAILED *** (455 milliseconds)
      Left(Timeout("graphRead", 150)) did not equal Left(Timeout("graphRead/slow-template", 150)) Left(Timeout(graphRead,150)) (NeptuneTimeoutSpec.scala:198)
      Analysis:
      Left(value: CollaborationReadError$Timeout(operation: "graphRead[]" -> "graphRead[/slow-template]"))
- Rerun, once: `sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.neptune.NeptuneTimeoutSpec scholarchain.tests.adversarial.api.DownstreamTimeoutSpec"` exited 0 with "Tests: succeeded 18, failed 0, canceled 0" and `[success] Total time: 9 s`. NeptuneTimeoutSpec passed 9 of 9, including R-ADV15-BOUND at 158 ms.
- Root cause (test defect, owner test-engineer): the test sets its step with `step("slow-template")` inside the body on the worker thread. Under full-run load, the worker had not run that line before the 150 ms deadline fired, so the label was just "graphRead". That is the documented production behaviour. The ReadDeadline.scala doc says a deterministic label needs the caller to pass `firstStep`, and `run(operation, firstStep)` supports it. The fix is to call `d.run[String]("graphRead", "slow-template")`. I did not apply it because this work order forbids edits.
- DownstreamTimeoutSpec: passed 9 of 9 in the full Windows run and in the rerun.

## Platform 2: WSL, `bash scripts/check.sh`
- Pre-check: no sbt or java process on either platform.
- Exit code: 0. The run ended with `DONE status=PASSED failed=0 skipped=none`.
- Gates:

| Gate | Result |
|---|---|
| AGENT-CONSTITUTION | ok ("RESULT: PASS - 267 passed, 0 failed, 0 warnings") |
| JSON-CONFIG | ok, files=9 |
| HOOK-SYNTAX | ok, files=6 |
| BASH-SYNTAX | ok, files=23 |
| SHELLCHECK | ok, files=23 |
| SCRIPTS-TESTS | ok, `DONE status=PASSED passed=137 failed=0` (expected 137/0, matches) |
| EXPERIMENT-CONTRACT | ok, `DONE status=PASSED passed=128 failed=0` (expected 128/0, matches) |
| EXPERIMENT-MANIFESTS | ok, manifests=0 |
| TERRAFORM-FMT | ok |
| TERRAFORM-VALIDATE | ok, roots=3 |
| SECURITY-SCAN | ok, with a warning (below) |
| SBT-CHECK | ok |

- SECURITY-SCAN warning: "WARN: tfsec reported findings (see above); review each against the README justifications (--strict makes them fatal)". The counts were "548 passed, 119 potential problem(s)", "308 passed, 75 potential problem(s)" and "10 passed, 1 potential problem(s)". These are not fatal without `--strict`.
- `tests reported:` line: `[info] tests reported: 3647 (succeeded 3646, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0)`.
- Per-project counts (log order, unlabeled by sbt):

| Block | Suites | Succeeded | Failed | Canceled |
|---|---|---|---|---|
| 1 | 13 | 189 | 0 | 0 |
| 2 | 19 | 774 | 0 | 0 |
| 3 | 19 | 774 | 0 | 0 |
| 4 | 26 | 204 | 0 | 0 |
| 5 | 33 | 258 | 0 | 1 |
| 6 | 67 | 490 | 0 | 0 |
| 7 | 15 | 148 | 0 | 0 |
| 8 | 15 | 137 | 0 | 0 |
| 9 [contractTests] | 54 | 609 | 0 | 0 |
| 10 [spark-fixtures] | 13 | 63 | 0 | 0 |

The blocks sum to 3646 succeeded and 1 canceled, which matches the `tests reported:` line.

- Observed `[success]` lines: "Total time: 0 s", "17 s", "88 s (0:01:28.0)", "1024 s (0:17:04.0), completed ... 12:36:22 PM" (compile), and the final "2362 s (0:39:22.0), completed Nov 15, 2026, 1:15:44 PM".
- Marker: sbt printed "all check steps passed; updated /mnt/c/Users/majee/scholarchain-cloud/.claude/.last-test-run". Only `markTestRun` wrote it; I never touched it.
- NeptuneTimeoutSpec: 9 of 9 passed in WSL, including R-ADV15-BOUND at 154 ms. DownstreamTimeoutSpec: 9 of 9 passed.
- Benchmark FAIL lines: the log contains benchmark detail lines "B21 BRIDGE FAIL" and "B23 TEMPORAL_CHANGE FAIL". They are items inside the benchmark gate test ("the benchmark runs end to end and meets the gate"), which passed. The same B21 line appears in the Windows log. They are not test failures.

## The WO-13-15 timeout specs
- DownstreamTimeoutSpec: passed in every run (Windows full run, Windows rerun, WSL).
- NeptuneTimeoutSpec: passed in the Windows rerun and in WSL. It failed once in the loaded Windows full run, from the timing race described above. It is a flaky test of mine that still needs the one-line fix.

## BrokenFakeSelfCheckSpec unused-import warning
`[warn] -- [E198] Unused Symbol Warning: .../tests/contracts/src/test/scala/scholarchain/tests/storage/BrokenFakeSelfCheckSpec.scala:5:25` flags `import scholarchain.core.*` and appears on both platforms ("one warning found"). It does not affect anything: compilation succeeded, warnings are not fatal, the format check passed, and the suite ran and passed on both platforms. It is cosmetic, and it is mine to clean up later (test-engineer).

FILES CREATED: none in the repository. Scratch logs: win-check.log, win-rerun.log, wsl-check.log (session scratchpad).
FILES MODIFIED: none.
COMMANDS RUN: `tasklist` and WSL `ps aux` (twice, before each run); `sbt -batch check` (Windows, exit 1); `sbt -batch "contractTests/testOnly ...NeptuneTimeoutSpec ...DownstreamTimeoutSpec"` (Windows, exit 0); `wsl bash -lc "cd /mnt/c/Users/majee/scholarchain-cloud && bash scripts/check.sh"` (exit 0); read-only grep, sed and tail on the logs and sources.
TEST RESULTS:
- Windows full run: 3141 succeeded, 1 failed, 199 canceled. The failure is NeptuneTimeoutSpec "R-ADV15-BOUND: a late result after a timeout is dropped and never reaches a later caller", owner test-engineer (flaky test, not a production defect).
- Windows rerun of the two timeout suites: 18/0/0.
- WSL: 3646 succeeded, 0 failed, 1 canceled.
- SCRIPTS-TESTS 137/0; EXPERIMENT-CONTRACT 128/0; AGENT-CONSTITUTION 267/0.
VALIDATION RESULTS: all twelve check.sh gates were ok in WSL. TERRAFORM-VALIDATE passed with roots=3. SECURITY-SCAN passed with the non-strict tfsec warning.
ASSUMPTIONS: the project names next to the count blocks are inferred from matching the logs, because sbt does not label them. The Windows Spark cancellations (27, 108 and 63) are the expected winutils guard.
RISKS: R-ADV15-BOUND stays flaky under load until it passes `firstStep`. Further Windows `sbt check` runs may fail on it intermittently. tfsec reports 195 non-strict findings in total, which need checking against the README justifications.
MANUAL ACTION REQUIRED: none from me. A follow-up work order is needed to fix the flaky test.
BLOCKED-ON OWNER: test-engineer. The fix is in my own file, but this work order forbids edits. Next step: a new work order to change NeptuneTimeoutSpec.scala line 192 to `d.run[String]("graphRead", "slow-template")`, and optionally drop the unused import in BrokenFakeSelfCheckSpec.scala line 5.
BLOCKED-ON EVIDENCE: win-check.log, lines 3958 to 3961 and 5053 to 5060; win-rerun.log (18/0); wsl-check.log, lines 6222 to 6231 and 6474 to 6478.
NEXT GATE: after the fix, a passing Windows `sbt -batch check` and a passing WSL `bash scripts/check.sh`; then code-reviewer.
```

## WO-13-20 report (infra-engineer), verbatim

WO-13-20 fixed the WO-13-18 suite minors M1 and M2 (the human chose "Fix M1 and M2"). The edit was
limited to `scripts/tests/**`.

```text
M1 and M2 are fixed in `scripts/tests/run-tests.sh`, and nothing else was edited. In WSL the suite passes 162/0 (it was 137/0). `check.sh --skip-sbt --skip-terraform-init` exits 0 with `DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check`.

Timing gate: my first check in WSL showed nothing running. The second check, just before my first edit, found test-engineer's `bash scripts/check.sh` running (pids 447959 and 447963). I waited with bounded loops (a 60 s interval at first, later 10 s polls, all inside the 90-minute cap; I never stopped it). It finished at about 55 minutes of check.sh elapsed time. Until then I drafted only in the scratchpad (run-tests.draft.sh). I re-checked that WSL was idle, then copied the draft in.

M1: isolation from the caller's git environment
- At the top of the suite, before any git call, every exported `GIT_*` variable is unset (through `compgen -e`), and so is `XDG_CONFIG_HOME`. This covers all the variables you listed plus `GIT_CONFIG_*`, `GIT_EXTERNAL_DIFF` and the rest. The suite then sets its own `HOME`, `GIT_CONFIG_NOSYSTEM`, `GIT_CONFIG_GLOBAL`, `GIT_CEILING_DIRECTORIES="$work"` and the author/committer values.
- I added a documented internal mode, `--mkrepo-only <new dir>`, which runs only the prologue and `mkrepo`. Any other argument exits 2.
- New test group M (12 tests). It runs the suite itself as a child process under `GIT_DIR` and `GIT_INDEX_FILE` of a decoy repository under `mktemp -d`, never the real one.
  - The decoy's config, index, HEAD, packed-refs and every ref file stay byte-identical (sha256 by path).
  - The throwaway repo gets the 3 libraries and one commit of its own.
  - A second case sets all the location variables at once, plus `GIT_CONFIG_COUNT` (`core.autocrlf=true`) and an `XDG_CONFIG_HOME` whose `git/ignore` holds `*.sh`.
  - Two controls show the hazard is real: without the isolation, `GIT_DIR` changes the decoy and the XDG ignore file hides the libraries.

M2: the "no message prints the profile value" check
- It now reads logical lines: backslash continuations are joined and a trailing CR is dropped, the same as `AutomationStaticContractSpec.logicalLines`.
- The reporter set is derived rather than hand-listed. It starts from `printf`, `echo` and `add_failure`, then adds, up to a fixed point, every function in the runner and the three sourced libraries that passes one of its own arguments (or a local copied from one) to a reporter. The result is 34 functions, including `sc_note`, `sc_warn`, `sc_die`, `sc_step`, `dc_step`, `dc_ok`, `dc_fail`, `fail_line`, `step`, `refuse`, `sc_match`, `sc_uint`, `sc_decimal`, `envvar` and `er_profile_var_problem`. A test asserts those are present and that the masker `er_masked_lines` is not.
- Profile-holding variables found by grep and flagged:
  - in the runner: `$profile`, `${profile}`, `$DC_AWS_PROFILE`, `${DC_AWS_PROFILE}`, `$AWS_PROFILE` and the indirect `${!profile_var}`;
  - in `lib/experiment-common.sh`, also `$val`, the masker's value argument.
- The scan covers the runner and all three libraries. 12 built-in scanner cases (7 that must be flagged, 5 that must pass) check the scanner itself.

Mutation proofs (scratch copies only)

| Mutation | Result |
|---|---|
| Current code | 162/0, exit 0 |
| `sc_note "using $DC_AWS_PROFILE"` after `DC_AWS_PROFILE="$profile"` | exit 1, 161/1, flagged at `run-experiment.sh:359` |
| `refuse 2 \` with `"... $profile"` on the continuation line | exit 1, 161/1, flagged at `run-experiment.sh:367` |
| Suite with the `GIT_*` unset disabled | exit 1, 155/7 (M tests fail) |
| Suite with the `XDG_CONFIG_HOME` unset disabled | exit 1, 160/2 |

Gate lines from `check.sh --skip-sbt --skip-terraform-init` (exit 0)
- `::ok::` AGENT-CONSTITUTION
- `::ok::` JSON-CONFIG files=9
- `::ok::` HOOK-SYNTAX files=6
- `::ok::` BASH-SYNTAX files=23
- `::ok::` SHELLCHECK files=23
- `::ok::` SCRIPTS-TESTS (suite: `DONE status=PASSED passed=162 failed=0`)
- `::ok::` EXPERIMENT-CONTRACT (`passed=128 failed=0`)
- `::ok::` EXPERIMENT-MANIFESTS manifests=0
- `::ok::` TERRAFORM-FMT
- `::ok::` TERRAFORM-VALIDATE roots=3
- SECURITY-SCAN: `WARN: tfsec reported findings` (non-fatal; the LOW findings on default KMS keys and public access blocks were there before; no Terraform changed)
- SBT-CHECK: `SKIPPED: --skip-sbt given`

bash -n and shellcheck on run-tests.sh: `bash -n` exits 0. `shellcheck -x -S warning`, the check.sh gate level, exits 0. At full severity there are info findings only: 2 SC1091 (it cannot follow the dynamic `source` path) and 16 SC2016 on single-quoted EREs, most of them in lines that were already there.

Stop hook: it reported TESTS-STALE twice, for `tests/contracts/.../DownstreamTimeoutSpec.scala` and `NeptuneTimeoutSpec.scala`. Those are test-engineer's files, and this work order forbids me from running sbt, so I left them. I did not touch `.claude/.last-test-run`.

STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-13-20 (Phase 13, L15, repair loop): fix review findings M1 and M2 from WO-13-18 in scripts/tests/run-tests.sh
FILES CREATED: none (scripts/tests/run-tests.sh is still untracked, as before)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\scripts\tests\run-tests.sh
COMMANDS RUN (all in WSL unless noted):
  - ps -eo pid,args | grep -E '[c]heck.sh|[r]un-tests.sh' (first: none; second: check.sh running; bounded waits until idle; re-confirmed idle, rc=1, before copying the draft in)
  - bash scripts/tests/run-tests.sh on scratch copies (draft, 4 mutations, 1 debug copy)
  - bash scripts/tests/run-tests.sh (repository)
  - bash -n scripts/tests/run-tests.sh
  - shellcheck -x -S warning scripts/tests/run-tests.sh; shellcheck -x scripts/tests/run-tests.sh
  - bash scripts/check.sh --skip-sbt --skip-terraform-init
TEST RESULTS: run-tests.sh DONE status=PASSED passed=162 failed=0 (exit 0). Mutations: DC_AWS_PROFILE note -> 161/1, exit 1; $profile on a continuation line -> 161/1, exit 1; GIT_* isolation removed -> 155/7, exit 1; XDG unset removed -> 160/2, exit 1.
VALIDATION RESULTS: fmt n/a (no Terraform change; TERRAFORM-FMT ok) / validate ok roots=3 / plan not run (not authorized) / bash -n 0 / shellcheck -S warning 0 (info only: SC1091 x2, SC2016 x16) / security scan: tfsec WARN, non-fatal, LOW findings already present before this change. check.sh DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check, exit 0.
ASSUMPTIONS: The leak scan's "message" means an argument of a derived reporter function; heredocs and redirections into files that are not reporter calls are out of scope. The SC2016 info findings are acceptable because check.sh gates at -S warning.
RISKS: The leak and wiring checks are text-based and may fail on harmless reformatting (already accepted for the W checks). The derived reporter set is broad (34 functions), so a future harmless line that passes the profile value to one of them will be flagged. Review items I1 and I2 were not in scope and are not addressed.
MANUAL ACTION REQUIRED: The verify-tests-ran stop hook reports TESTS-STALE for tests/contracts/.../DownstreamTimeoutSpec.scala and NeptuneTimeoutSpec.scala (test-engineer files); a full sbt check by the authorized agent is still needed.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-check of the scripts/tests/run-tests.sh diff, then the full scripts/check.sh with sbt, then the Phase 13 human gate
```

Orchestrator note: the SCRIPTS-TESTS count is now 162/0, not the 137/0 seen in WO-13-19. The
TESTS-STALE hook note refers to WO-13-21, which is now in progress.

## WO-13-21 (test-engineer): fix the flaky R-ADV15-BOUND test

Dispatched by the orchestrator after WO-13-19. Report verbatim:

```text
I fixed the flaky R-ADV15-BOUND test, and both Windows runs passed: the targeted run (exit 0, 18 passed, 0 failed) and the full `sbt -batch check` (exit 0, 0 failed). One Neptune test has a remaining risk that a test-only change cannot remove (see RISKS).

The fix. In NeptuneTimeoutSpec, R-ADV15-BOUND now passes the label to `run` before the read is submitted, instead of setting it inside the body on the worker thread. Every assertion is unchanged, including `Left(Timeout("graphRead/slow-template", 150))` and `ms < Deadline + Slack`. No deadline or tolerance changed. Change (my hunk only):
-      val (first, ms) = timed(d.run[String]("graphRead") { step =>
-        step("slow-template")
+      // Phase 13 (WO-13-21): the label is passed as `firstStep`, so it is fixed before submission.
+      // Setting it in the body raced the deadline on a loaded machine (WO-13-19 observed
+      // Timeout(graphRead) when the 150 ms deadline fired before the worker thread ran the body).
+      val (first, ms) = timed(d.run[String]("graphRead", "slow-template") { _ =>
         hangUninterruptibly(release)
`git diff` on this file also shows earlier uncommitted Phase 13 work (WO-13-06 `NoRaceDeadline`, WO-13-15 `warmedUp`). I did not touch those in this work order.

Other tests checked for the same race (label set in the body, then asserted after a timeout):
- NeptuneTimeoutSpec: no other test sets a label in the body itself.
  - SATURATION ("hung") and TYPED ("interrupted") assert only the bare operation name.
  - The hung coauthor test uses `op.startsWith("coauthorsOf")`.
  - The others go through the adapter, so the label is set by production code.
- DownstreamTimeoutSpec: it has no `ReadDeadline`, `run[`, or `step(` usage, so it has no instance of this pattern and I left it unchanged.
- I did not touch the BrokenFakeSelfCheckSpec import.

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-13-21 (Phase 13, L13): make the R-ADV15-BOUND timeout label deterministic in NeptuneTimeoutSpec; check that file and DownstreamTimeoutSpec for the same race.
FILES CREATED: none
FILES MODIFIED: tests/contracts/src/test/scala/scholarchain/tests/adversarial/neptune/NeptuneTimeoutSpec.scala (R-ADV15-BOUND late-result test only)
COMMANDS RUN:
- Pre-check: `tasklist | grep -i -E "java|sbt"` showed no Windows java or sbt. `wsl ps -eo pid,args` showed only `538785 bash scripts/check.sh --skip-sbt --skip-terraform-init`, which is allowed (no sbt or java). Re-checked before the full check: none at all.
- `sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.neptune.NeptuneTimeoutSpec scholarchain.tests.adversarial.api.DownstreamTimeoutSpec"` gave EXIT=0, `Tests: succeeded 18, failed 0, canceled 0, ignored 0, pending 0`, `All tests passed.`, `[success] Total time: 205 s (0:03:25.0), completed Nov 15, 2026, 1:22:56 PM`.
- `sbt -batch check` gave EXIT=0. Observed lines:
  - `[success] Total time: 0 s, completed Nov 15, 2026, 1:23:39 PM`
  - `[success] Total time: 9 s, completed Nov 15, 2026, 1:23:48 PM`
  - `[success] Total time: 33 s, completed Nov 15, 2026, 1:24:21 PM`
  - `[success] Total time: 188 s (0:03:08.0), completed Nov 15, 2026, 1:27:28 PM`
  - `[info] tests reported: 3647 (succeeded 3448, failed 0, errors 0, skipped 0, ignored 0, canceled 199, pending 0)`
  - `[success] Total time: 103 s (0:01:43.0), completed Nov 15, 2026, 1:29:12 PM`
  - No `[error]` lines and no failures.
- I did not run scripts/check.sh in WSL, as instructed.
TEST RESULTS:
- Targeted run (NeptuneTimeoutSpec plus DownstreamTimeoutSpec): 18 passed, 0 failed, 0 skipped.
- Full check: 3448 passed, 0 failed, 0 errors, 0 skipped, 199 canceled.
  - Per-suite lines observed: 189/0/0, 774/0/0, 258/0/1 canceled, 774/0/0, 204/0/0, 490/0/0, 40/0/108 canceled, 110/0/27 canceled, 0/0/63 canceled, 609/0/0.
  - The canceled tests were already canceled before this change; I did not investigate them in this work order.
- No failing tests, so no owning agent to name.
VALIDATION RESULTS:
- The scalafmt check passed as part of `sbt check`.
- Before and after my edit, `git status -- ':!tests'` shows 52 entries, all of them changes by other agents that were already there when the work order started. I made no edits outside tests/**.
- I did not touch .claude/.last-test-run myself. The sbt `markTestRun` task may have updated it as part of the passing check, which is its intended job.
ASSUMPTIONS: `ReadDeadline.run(operation, firstStep)` reports `operation/firstStep` until the body sets another step, as ReadDeadline.scala lines 24-25 and 56-69 document. The passing run is consistent with that.
RISKS: R-ADV15-NOPARTIAL "a hang at depth 2 is a Timeout" still has a similar, smaller race.
- It asserts `shortestPaths/shortest-paths-d2`. Production (NeptuneCollaborationReads.scala line 104) passes `firstStep = shortest-paths-d1` and only moves to d2 in the body after the d1 read finishes. So if the read is still queued when the 150 ms deadline fires, the label is `shortestPaths/shortest-paths-d1`.
- The WO-13-15 warm-up reduces this but cannot rule it out, and passing `firstStep` from the test is not possible because production code sets the label.
- It did not happen in either run here. If it shows up, the remedy is to retry until the body has started, as SATURATION does (test-engineer), and the label behavior itself is not a defect.
- Both runs passing once does not prove the flake is gone under every load. It does remove the cause I identified.
MANUAL ACTION REQUIRED: none. Changes are uncommitted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: The orchestrator schedules `scripts/check.sh` in WSL after the scripts-suite repair, then code review of this test-only diff.
```

Orchestrator note: the Windows `sbt -batch check` now passes after the last source change, with 0
failed. The R-ADV15-NOPARTIAL residual race goes into human-gate.md as a known risk.

## WO-13-23 (infra-engineer): fix WO-13-22 minor findings 1-4 and info 6

The human chose "Fix all four (Recommended)". Report verbatim:

```text
I fixed all four WO-13-22 findings. All edits are in scripts/tests/run-tests.sh and nothing else in the repository was touched. Each new or fixed test fails on its matching mutation (run on scratch copies only) and passes on the current code. The suite ends `DONE status=PASSED passed=175 failed=0` (it was 162).

Concurrency check: before editing, WSL `ps -eo pid,args | grep -E '[c]heck.sh|[r]un-tests.sh'` matched nothing (rc=1), so I edited directly.

Finding 1 (GIT_CONFIG_COUNT):
- The injected key is now `init.defaultBranch=decoyb`.
- The suite reads git's own default branch from an isolated throwaway repo (m0, `master` here), asserts it is not `decoyb`, and asserts m2's branch equals that default.
- New control: mkrepo without isolation and with `GIT_CONFIG_COUNT` set gets branch `decoyb`.
- The old `core.autocrlf` assertion is gone.

Finding 2 (object store):
- `fingerprint` now also hashes every file under `objects/`.
- decoy2 also commits a copy of `deploy-common.sh`, so its store already holds a blob that m2 writes.
- New assertions on m2: `rev-list --count HEAD` = 1, and `fsck --no-dangling` exits 0.
- Two new controls: an unisolated `GIT_OBJECT_DIRECTORY` changes the decoy's fingerprint, and an unisolated `GIT_ALTERNATE_OBJECT_DIRECTORIES` makes the throwaway repo's fsck fail.

Finding 3 (envvar leak):
- The runner is now scanned with `VAL_RE`, and `PROFILE_RE` treats `${!name` like `${!profile_var`.
- The exemption is narrow. It skips only the exact logical line `  printf '%s' "$val"`, and only in the runner. Two tests pin it: the line occurs exactly once in the runner, and it is inside `envvar`.
- New scanner self-tests flag `'$val'` in a refusal, `'${!name}'` in a refusal, and the exempt line when it appears in a file other than the runner.

Finding 4 (comment ending in a backslash):
- `logical_lines` no longer joins a whole-line comment that starts a logical line with the next line.
- To check that the reporter derivation gets the same fix, I moved it into `derive_reporters <file>...`. It still produces the same reporter set.
- New self-tests: code after a `# ... \` comment is flagged, and a reporter defined right after such a comment is still derived.

Exact counts per group (info 6): A 27, C 6, D 8, K 15, M 17 (was 11), R 18, S 20, W 32 (was 25), X 32. Total 175.

Mutation proofs (driver: scratchpad mutate.sh; each mutation edits a fresh copy of `scripts/` under the scratchpad, and each one's site count was confirmed as applied):

| Mutation | New suite | Old suite (scratchpad orig/run-tests.sh) |
|---|---|---|
| F1: the unset loop keeps `GIT_CONFIG_*` | 174/1. The branch test fails: got 'decoyb', want 'master' | The autocrlf assertion passed, which confirms the finding. 161/1 only because a CRLF warning broke the mkrepo-output check |
| F2: only `GIT_OBJECT_DIRECTORY` and `GIT_ALTERNATE_OBJECT_DIRECTORIES` survive | 170/5: fingerprint (objects), lib_files, rev-list, fsck, branch | 160/2, caught only through side effects |
| F2b: only `GIT_ALTERNATE_OBJECT_DIRECTORIES` survives | 174/1. fsck rc=2, "missing blob aeeaa7f8…" | not run |
| F3: envvar refusal prints `'$val'` | 174/1. "W no message prints the profile value" flags run-experiment.sh:329 | 162/0 passed (finding confirmed) |
| F3: envvar refusal prints `'${!name}'` | 174/1, same test fails | 162/0 passed |
| F3c: a second exempt-looking line in another runner function | 174/1: exemption count got 2, want 1 | not run |
| F3d: drop `name` from `PROFILE_RE` and stop limiting the exemption to the runner | 173/2: the two matching self-tests fail | not run |
| F4: `# see sts \` then `sc_note "using $profile"` inserted in the runner | 174/1: flags run-experiment.sh:343 | 162/0 passed (finding confirmed) |
| F4b: revert the `logical_lines` fix | 173/2: the scanner self-test and the derivation self-test fail | not run |
| Unmutated copy | 175/0 | — |

Validation (WSL):
- `bash scripts/tests/run-tests.sh`: `DONE status=PASSED passed=175 failed=0`.
- `bash -n`: OK. `shellcheck -x -S warning` (0.8.0): OK.
- `bash scripts/check.sh --skip-sbt --skip-terraform-init` exited 0. Gate lines, in order:
  - `::ok:: [check] AGENT-CONSTITUTION`
  - `::ok:: [check] JSON-CONFIG files=9`
  - `::ok:: [check] HOOK-SYNTAX files=6`
  - `::ok:: [check] BASH-SYNTAX files=23`
  - `::ok:: [check] SHELLCHECK files=23`
  - `::ok:: [check] SCRIPTS-TESTS` (inner DONE passed=175)
  - `::ok:: [check] EXPERIMENT-CONTRACT` (inner DONE passed=128)
  - `::ok:: [check] EXPERIMENT-MANIFESTS manifests=0`
  - `::ok:: [check] TERRAFORM-FMT`
  - `::ok:: [check] TERRAFORM-VALIDATE roots=3`
  - SECURITY-SCAN: `==> [check] WARN: tfsec reported findings (see above); review each against the README justifications (--strict makes them fatal)`
  - SBT-CHECK: `SKIPPED: --skip-sbt given`
  - `DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check`

Guard note: a read-only `sed -n` of `scripts/run-experiment.sh` was blocked by guard-dangerous [SCRIPT-EXECUTOR]. I did not retry it in any form. I read the file with the Read tool, and the mutation driver finds its copy of the runner by content (`grep -l '^envvar() {'`), not by name.

STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-13-23 (Phase 13, L15, repair loop for the WO-13-22 minor findings 1-4 and info 6 against scripts/tests/run-tests.sh)
FILES CREATED: none in the repository (scratch only: mutate.sh, count.sh, wait-check.sh, orig/run-tests.sh, check.out)
FILES MODIFIED: scripts/tests/run-tests.sh (the scripts/tests/ directory is untracked as a whole, so git shows it as ??)
COMMANDS RUN: WSL ps concurrency check (no match); bash scripts/tests/run-tests.sh via count.sh (before: 162 passed; after: 175 passed); scratchpad mutate.sh (all mutations above); bash -n scripts/tests/run-tests.sh; shellcheck -x -S warning scripts/tests/run-tests.sh; bash scripts/check.sh --skip-sbt --skip-terraform-init (run twice, exit 0 both times; the second run was captured to scratchpad check.out). Blocked and not retried: sed -n on scripts/run-experiment.sh (guard-dangerous SCRIPT-EXECUTOR). No sbt, no AWS, no commits.
TEST RESULTS: DONE status=PASSED passed=175 failed=0. Per group: A 27, C 6, D 8, K 15, M 17, R 18, S 20, W 32, X 32. Every new or fixed test fails on its matching mutation (F1, F2, F2b, F3 x2, F3c, F3d, F4, F4b); the unmutated copy passes 175/0.
VALIDATION RESULTS: fmt: TERRAFORM-FMT ok / validate: TERRAFORM-VALIDATE ok roots=3 / plan: not run (not authorized, and nothing Terraform changed) / bash -n: OK (BASH-SYNTAX ok files=23) / shellcheck: OK (SHELLCHECK ok files=23) / security scan: tfsec WARN, findings unchanged by this work order (no Terraform touched); check.sh DONE status=PASSED_WITH_SKIPS failed=0 skipped=sbt-check
ASSUMPTIONS: git 2.34.1's built-in default branch is "master". The test computes it at runtime and does not hardcode it. Git skips writing an object that an alternate already holds; the F2b control and mutation confirm this on this host.
RISKS: The comment rule now differs from the "exactly as AutomationStaticContractSpec.logicalLines does" wording that used to be in run-tests.sh. If that test-engineer spec joins comment lines the same way, it may have the same blind spot (not checked or edited; that file belongs to test-engineer). The envvar exemption depends on the exact line text. If that line is reformatted, the pin test fails loudly rather than passing silently.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of scripts/tests/run-tests.sh (WO-13-22 findings 1-4 and info 6), then the human gate
```

## WO-13-24 (code-reviewer) and WO-13-25 (test-engineer)

Dispatched in parallel. WO-13-24 is a read-only re-check of the WO-13-23 and WO-13-21 diffs.
WO-13-25 is the final full WSL `bash scripts/check.sh`. The reports are appended below when they
arrive.

WO-13-24 returned REQUEST_CHANGES with five minor findings (verbatim in review-report.md). The
human chose "Fix 3 and 5, record rest (Recommended)". test-engineer received findings 3 and 5 as
WO-13-26. Findings 1, 2 and 4 are follow-ups for human-gate.md. WO-13-26 waits for the WO-13-25 WSL
run to finish before any edit or sbt command, so the two runs never share target/. A WSL
`scripts/check.sh` must run again after WO-13-26.

### WO-13-25 report (test-engineer), verbatim

This run validated the code from before WO-13-26. A later WSL run will supersede it as the final sbt
evidence.

```text
WO-13-25: the full WSL `scripts/check.sh` run passed every gate. Exit code 0, final line `DONE status=PASSED failed=0 skipped=none`, sbt reported 0 failures. I made no edits, so no rerun was needed.

Pre-check (step 1). `tasklist` showed no java or sbt process on Windows. `wsl ps -eo pid,args` showed no java, sbt, check.sh or run-tests.sh in WSL. No waiting was needed.

Run (step 2). Full log: scratchpad wo-13-25-check.log (6522 lines). The last two lines are `DONE status=PASSED failed=0 skipped=none` and `EXIT=0`.

::step:: gates (all ::ok::):
- AGENT-CONSTITUTION: `RESULT: PASS - 267 passed, 0 failed, 0 warnings`
- JSON-CONFIG: files=9
- HOOK-SYNTAX: files=6
- BASH-SYNTAX: files=23
- SHELLCHECK: files=23
- SCRIPTS-TESTS: `DONE status=PASSED passed=175 failed=0`. This matches the expected 175/0.
- EXPERIMENT-CONTRACT: `DONE status=PASSED passed=128 failed=0`. This matches the expected 128/0.
- EXPERIMENT-MANIFESTS: manifests=0
- TERRAFORM-FMT: ok
- TERRAFORM-VALIDATE: roots=3 (bootstrap/state-backend, environments/course, environments/prod)
- SECURITY-SCAN: passed, with a warning that does not stop the run: `==> [check] WARN: tfsec reported findings (see above); review each against the README justifications (--strict makes them fatal)`. The tfsec summaries were 548 passed / 119 potential problems, 308 passed / 75, and 10 passed / 1.
- SBT-CHECK: ok

sbt results:
- `[success]` lines: 0 s (build policy: OK); 10 s; 65 s (scalafmt check); 785 s (compile); 2240 s (0:37:20.0, whole check, completed Nov 15, 2026, 2:45:26 PM)
- `[info] tests reported: 3647 (succeeded 3646, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0)`
- `[info] excluded by tag scholarchain.tags.RequiresAws: not counted (ScalaTest drops them before running); 6 test source file(s) reference RequiresAws`
- `[info] all check steps passed; updated .../.claude/.last-test-run`. markTestRun wrote this, not me.

Per-run ScalaTest counts, in log order (project inferred where possible):

| Order | Succeeded | Failed | Canceled | Suites | Project (inferred) |
|---|---|---|---|---|---|
| 1 | 774 | 0 | 0 | 19 | core (one Scala version) |
| 2 | 774 | 0 | 0 | 19 | core (other Scala version) |
| 3 | 258 | 0 | 1 | 33 | rag; the canceled test is here |
| 4 | 189 | 0 | 0 | 13 | unattributed |
| 5 | 204 | 0 | 0 | 26 | unattributed |
| 6 | 490 | 0 | 0 | 67 | unattributed |
| 7 | 137 | 0 | 0 | 15 | probably spark or spark-fixtures (ran about 22 min) |
| 8 | 148 | 0 | 0 | 15 | probably spark or spark-fixtures (ran about 22 min) |
| 9 | 609 | 0 | 0 | 54 | tests/contracts; contains NeptuneTimeoutSpec |
| 10 | 63 | 0 | 0 | 13 | unattributed |

The succeeded counts add up to 3646, which matches the `tests reported:` line.

The one canceled test is expected. `RealRunRenderSpec: every semantic-summary row of a real run renders !!! CANCELED !!!`, because `SCHOLARCHAIN_RAG_REAL_RUN_DIR not set (RealRunRenderSpec.scala:77)`. It is skipped on purpose when no real run directory is set; it is not a failure.

NeptuneTimeoutSpec: all nine tests passed (log lines 5585-5593).
- R-ADV15-BOUND: a hung coauthor read is a typed Timeout naming the operation (195 ms)
- R-ADV15-BOUND: a late result after a timeout is dropped and never reaches a later caller (158 ms)
- R-ADV15-NOPARTIAL: a hang at depth 2 is a Timeout, never 'no path within the depth' (7 s 640 ms)
- R-ADV15-NOPARTIAL: a store failure at depth 2 is that failure, never an empty result (7 ms)
- R-ADV15-NOPARTIAL: the control case: all depths empty is distance None, not an error (156 ms)
- R-ADV15-NOPARTIAL: an answer built while a path read timed out says so, never complete (3 s 904 ms)
- R-ADV15-SATURATION (630 ms) and both R-ADV15-TYPED tests (88 ms and 7 ms)

Lines that say FAIL but are not test failures. In the 45-question benchmark, questions B21 (BRIDGE) and B23 (TEMPORAL_CHANGE) are marked FAIL. Their graph expectations are MISSING and their answer facts are not verified. The benchmark summary shows passed=43, failed=[B21, B23], graph accuracy 52/55 and answer-fact recall 32/35. The ScalaTest test that checks it, "the benchmark runs end to end and meets the gate", passed (668 ms). Owner if anyone acts on it: rag-engineer.

Other warning: sbt reported one unused-import warning (E198) at `tests/contracts/src/test/scala/scholarchain/tests/storage/BrokenFakeSelfCheckSpec.scala:5:25` (`import scholarchain.core.*`). This file is mine; I left it alone because this work order allows no edits.

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-13-25 (Phase 13, L13) final full verification in WSL, run and report only
FILES CREATED: scratchpad wo-13-25-check.log (scratchpad only; no repository file)
FILES MODIFIED: none by this agent (.claude/.last-test-run was updated only by sbt markTestRun, as designed)
COMMANDS RUN: tasklist | grep -iE "java|sbt" (no match); wsl ps -eo pid,args (no java/sbt/check.sh/run-tests.sh); wsl bash -lc "cd /mnt/c/Users/majee/scholarchain-cloud && bash scripts/check.sh" > scratchpad log (exit 0); grep/sed on the log
TEST RESULTS: check.sh DONE status=PASSED failed=0 skipped=none, EXIT=0. AGENT-CONSTITUTION 267/0/0w. SCRIPTS-TESTS 175/0. EXPERIMENT-CONTRACT 128/0. sbt: tests reported 3647 (succeeded 3646, failed 0, errors 0, skipped 0, ignored 0, canceled 1, pending 0). Per run: 774/0, 774/0, 258/0 (+1 canceled RealRunRenderSpec, env var not set), 189/0, 204/0, 490/0, 137/0, 148/0, 609/0, 63/0. NeptuneTimeoutSpec 9/9 passed, including R-ADV15-BOUND (195 ms, 158 ms) and R-ADV15-NOPARTIAL (7 s 640 ms, 7 ms, 156 ms, 3 s 904 ms). No failing tests, so no testOnly rerun.
VALIDATION RESULTS: all 12 ::step:: gates ::ok:: (AGENT-CONSTITUTION, JSON-CONFIG, HOOK-SYNTAX, BASH-SYNTAX, SHELLCHECK, SCRIPTS-TESTS, EXPERIMENT-CONTRACT, EXPERIMENT-MANIFESTS, TERRAFORM-FMT, TERRAFORM-VALIDATE, SECURITY-SCAN, SBT-CHECK). sbt [success] total 2240 s (0:37:20.0).
ASSUMPTIONS: Which project each ScalaTest count belongs to is inferred, because the log does not label the summary blocks; only the counts are observed. The benchmark FAIL lines for B21 and B23 are reported results inside a passing gate test, not test failures.
RISKS: tfsec warnings do not fail the run (119, 75 and 1 potential problems); infra-engineer must justify them against the README, and --strict would make them fatal. Benchmark B21 and B23 miss graph expectations and answer facts (owner rag-engineer). One unused-import warning in tests/contracts BrokenFakeSelfCheckSpec.scala:5 (test-engineer, not fixed under this run-only order). Tests tagged RequiresAws are excluded and not counted.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: orchestrator records this report as Phase 13 test evidence; human gate for Phase 13
```

## WO-13-26 report (test-engineer): WO-13-24 findings 3 and 5, verbatim

```text
WO-13-26 is done: I fixed findings 3 and 5 in the two named files only, and I showed that each new test fails against the old behaviour. Both requested sbt runs passed (exit 0). Nothing touched AWS. No production code was edited, `.claude/.last-test-run` was written only by sbt's `markTestRun`, and nothing is committed.

Concurrency: WO-13-25 was still running when I started (WSL `bash scripts/check.sh`, `sbt -batch check`, java pid 726730). A background poller checked WSL `ps` and `tasklist` every 60 s and reported "CLEAR after 51 polls at Sun Nov 15 14:45:34 CST 2026". I checked again by hand, and confirmed with `cmp` that both files were unchanged since my backup, before any edit or sbt command. I did not run `scripts/check.sh`.

Finding 3 (NeptuneTimeoutSpec, R-ADV15-BOUND late-result test):
- The test now resubmits the hung read up to 20 times until its body has actually started. This uses the same pattern as R-ADV15-SATURATION. Each attempt must still be `Left(Timeout("graphRead/slow-template", Deadline))` within `Deadline + Slack`.
- It then asserts: the body started; exactly one body ran; the late result did not exist before its caller timed out; after release, the body produced `Right("late")` within Slack; the next caller still gets `Right("fresh")`.
- The `firstStep` label and every earlier assertion are kept. No deadline or tolerance changed.

Finding 5 (AutomationStaticContractSpec):
- A new `endsInComment` scanner tracks quotes and escapes. A `#` starts a comment only when it is unquoted and at the start of a word, so `"a # b"`, `'#'`, `\#`, `$#` and `${#arr[@]}` are not comments.
- The line joiner no longer joins a physical line whose trailing backslash sits inside a comment. That covers whole-line comments, indented comments, CRLF, and `x=1 # see \`.
- The APPLY, AWS-TIMEOUT and STRICT rules are now functions over in-memory `(name, text)` files and a line splitter. The tests over the real scripts call them exactly as before.
- I kept the old joiner as `legacyLogicalLines` / `LegacyCode`. Only the self-tests use it, as a built-in mutation control.
- Four new self-tests:
  - APPLY flags `terraform apply -auto-approve tfplan` at line 4 in all four hiding fixtures.
  - AWS-TIMEOUT flags `aws s3 ls s3://fixture-bucket` at line 4 in all four. The same call under `timeout 30` is not flagged.
  - STRICT flags `set +e` in all four. A `set +e` followed by `set -e` is not flagged.
  - Continuations: `foo \` + `  --bar` joins into `foo --bar` (LF and CRLF). The quoted and `$#`-style hashes above all still join. A comment on a continued line ends that statement. `terraform \` + `  apply -auto-approve tfplan` is still flagged at line 3.

Mutation proof (one scratch run, then reverted):
- The run was `contractTests/testOnly` on both specs with temporary changes: two MUTANT-3 tests added to NeptuneTimeoutSpec, and `logicalLines` switched back to the old joiner. Result: "Tests: succeeded 23, failed 5".
- Finding 3: in the mutant, the single read thread is held by another hung read, so the hung body can never start. The old test logic PASSED anyway ("MUTANT-3 old logic, body never starts (317 milliseconds)"), which is the trivial pass the reviewer described. The new logic FAILED: "None did not contain true the hung read never started, so no late result could exist (NeptuneTimeoutSpec.scala:264)". The mutant tests were then removed; `grep MUTANT` returns nothing.
- Finding 5, with the old joiner all four self-tests FAILED:
  - APPLY: `Vector(("fixture/trailing-comment.sh", 3, "x=1 # see  terraform apply -auto-approve tfplan")) did not equal Vector(("fixture/whole-line-comment.sh", 4, ...), ...)`
  - AWS-TIMEOUT: `Vector("fixture/trailing-comment.sh:3 x=1 # see  aws s3 ls s3://fixture-bucket") did not equal Vector("fixture/whole-line-comment.sh:4 aws s3 ls ...", ...)`
  - STRICT: `Vector() did not equal Vector("fixture/whole-line-comment.sh", "fixture/indented-comment.sh", "fixture/crlf-comment.sh", "fixture/trailing-comment.sh")`
  - Continuations: `Vector((1, "a=1 b=2 # note c=3")) did not equal Vector((1, "a=1 b=2 # note \"), (3, "c=3"))`
  - The control assertions inside the APPLY, AWS-TIMEOUT and STRICT self-tests repeat this check on every run. They require the old joiner to miss the hidden whole-line cases while the new joiner flags them.
- After restoring the final file, all four pass (steps 1 and 2 below).

Diff hunks (against my pre-edit backups; both files already carried earlier uncommitted Phase 13 changes):
--- NeptuneTimeoutSpec.scala
@@ -1,6 +1,7 @@
 import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
+import java.util.concurrent.atomic.AtomicInteger
@@ -188,18 +189,45 @@
     val release = new CountDownLatch(1)
+    val started = new CountDownLatch(1)
+    val produced = new CountDownLatch(1)
+    val bodies = new AtomicInteger(0)
     val d = new ReadDeadline(Deadline, 1, 4)
     try {
       // (WO-13-21 comment kept)
-      val (first, ms) = timed(d.run[String]("graphRead", "slow-template") { _ =>
-        hangUninterruptibly(release)
-        Right("late")
-      })
-      assert(first == Left(Timeout("graphRead/slow-template", Deadline)), first)
-      assert(ms < Deadline + Slack, s"took $ms ms")
+      // Phase 13 (WO-13-26, code-reviewer WO-13-24 finding 3): ... resubmitted (bounded) until its body has started ...
+      val attempts = Iterator
+        .continually(
+          timed(d.run[String]("graphRead", "slow-template") { _ =>
+            bodies.incrementAndGet()
+            started.countDown()
+            hangUninterruptibly(release)
+            produced.countDown()
+            Right("late")
+          })
+        )
+        .take(20)
+        .map { case (first, ms) =>
+          assert(first == Left(Timeout("graphRead/slow-template", Deadline)), first)
+          assert(ms < Deadline + Slack, s"took $ms ms")
+          started.await(1, TimeUnit.SECONDS)
+        }
+        .find(identity)
+      assert(attempts.contains(true), "the hung read never started, so no late result could exist")
+      assert(bodies.get == 1, s"exactly one hung body runs on the single thread, got ${bodies.get}")
+      assert(produced.getCount == 1, "the late result must not exist before its caller timed out")
       release.countDown()
+      assert(produced.await(Slack, TimeUnit.MILLISECONDS), "the hung body never produced its late result")
       // The next read on the (now free) single thread returns its own result only.
       val second = d.runWithin[String]("graphRead", Deadline + Slack)(_ => Right("fresh"))

--- AutomationStaticContractSpec.scala (key hunks; full 293-line diff in the scratchpad)
+  private def endsInComment(text: String): Boolean = { ...quote/escape-aware scan; '#' is a comment
+    only if unquoted and at i == 0 or after one of " \t;&|()<>" ... }
+  private def logicalLines(text: String) = joined(text, honourComments = true)
+  private def legacyLogicalLines(text: String) = joined(text, honourComments = false) // control only
+  private def joined(text: String, honourComments: Boolean) = { ...
-      if (l.endsWith("\\")) buf ++= l.dropRight(1) + " "
+      val continues =
+        l.endsWith("\\") && !(honourComments && endsInComment(buf.toString + l))
+      if (continues) buf ++= l.dropRight(1) + " "
+  private def commentFree(...); code = commentFree(logicalLines(_)); LegacyCode; named(paths)
+  private def strictOffProblems(files: Vector[(String, String)], codeOf: Lines): Vector[String]
-  private def tfVerbLines(verb: String): Vector[(Path, Int, String)] =
+  private def tfVerbLines(verb: String, files = named(AllShell), codeOf: Lines = code): Vector[(String, Int, String)]
+  private def awsOffenders(files, codeOf): (Vector[String], Vector[String])
   (the existing real-script tests now call these; their assertions are unchanged, only rel(p) became the file name)
+  // scanner self-tests: hidden(forbidden) fixtures (whole-line, indented, CRLF, trailing `x=1 # see \`)
+  test("R-P13-SH-APPLY (scanner self-test): an apply hidden after a comment ending in \\ is flagged")
+  test("R-P13-SH-AWS-TIMEOUT (scanner self-test): an aws call hidden after a comment ending in \\")
+  test("R-P13-SH-STRICT (scanner self-test): a set +e hidden after a comment ending in \\")
+  test("R-P13-SH (scanner self-test): real continuations stay joined; quoted hashes are code")

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: WO-13-26 (Phase 13, L13, repair loop for code-reviewer WO-13-24 findings 3 and 5)
FILES CREATED: none
FILES MODIFIED:
  tests/contracts/src/test/scala/scholarchain/tests/adversarial/neptune/NeptuneTimeoutSpec.scala
  tests/contracts/src/test/scala/scholarchain/tests/automation/AutomationStaticContractSpec.scala
COMMANDS RUN:
  - concurrency poll: wsl ps -eo pid,args / tasklist, every 60 s -> "CLEAR after 51 polls at Sun Nov 15 14:45:34 CST 2026"; checked again before each sbt command
  - sbt -batch "contractTests/Test/scalafmtOnly <2 files>" -> first try with repo-root paths: exit 1 (paths are project-relative); retried with project-relative paths: exit 0, "[success] Total time: 7 s" (reformatted 1 source)
  - mutation run (temporary MUTANT-3 tests plus old joiner): contractTests/testOnly on both specs -> exit 1 (expected), "Tests: succeeded 23, failed 5"; then reverted
  - Step 1: sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.neptune.NeptuneTimeoutSpec scholarchain.tests.automation.AutomationStaticContractSpec" -> exit 0; "Tests: succeeded 26, failed 0, canceled 0, ignored 0, pending 0"; "All tests passed."; "[success] Total time: 30 s, completed Nov 15, 2026, 2:53:16 PM"
  - Step 2: sbt -batch check -> exit 0
TEST RESULTS:
  Step 1: AutomationStaticContractSpec 17 passed / 0 failed / 0 skipped (13 existing + 4 new self-tests); NeptuneTimeoutSpec 9 / 0 / 0.
  Step 2 (sbt -batch check), verbatim:
    [success] Total time: 0 s, completed Nov 15, 2026, 2:53:43 PM
    [success] Total time: 14 s, completed Nov 15, 2026, 2:53:58 PM
    [success] Total time: 48 s, completed Nov 15, 2026, 2:54:46 PM
    [success] Total time: 222 s (0:03:42.0), completed Nov 15, 2026, 2:58:28 PM
    [info] tests reported: 3651 (succeeded 3452, failed 0, errors 0, skipped 0, ignored 0, canceled 199, pending 0)
    [info] excluded by tag scholarchain.tags.RequiresAws: not counted (ScalaTest drops them before running); 6 test source file(s) reference RequiresAws
    [info] all check steps passed; updated C:\Users\majee\scholarchain-cloud\.claude\.last-test-run
    [success] Total time: 129 s (0:02:09.0), completed Nov 15, 2026, 3:00:37 PM
  Failures: none. No failing test and no owning agent to route.
VALIDATION RESULTS: R-ADV15-BOUND now proves a late result was produced after the timeout and was not delivered to the next caller. The mutant in which the body never starts fails it; the old test passed that mutant. R-P13-SH-APPLY, -AWS-TIMEOUT and -STRICT now catch lines hidden after a comment ending in a backslash; the old joiner fails all 4 new self-tests. The spec still passes on the current scripts/**. The production tree is unchanged by me: git status -- ':!tests' lists 52 entries, all already present at session start.
ASSUMPTIONS: The comment scanner works one logical line at a time. It does not model heredocs or quoted strings that span several lines without a backslash, and neither did the old joiner. A backslash inside single quotes is still treated as a continuation, which keeps the statement in one piece for the scan.
RISKS: The 20-attempt bound in R-ADV15-BOUND can fail only if the read thread never gets scheduled in 20 deadlines plus 1 s waits each. That is the same bound R-ADV15-SATURATION uses and accepts. Code-reviewer findings 1, 2 and 4 remain open as recorded follow-ups (out of scope).
MANUAL ACTION REQUIRED: none. Orchestrator: schedule the WSL scripts/check.sh run.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: orchestrator-scheduled WSL `bash scripts/check.sh`, then code-reviewer re-review of findings 3 and 5
```
(Scratchpad artifacts: neptune.diff, automation.diff, mutant-run.log, step1.log, check.log, orig/.)

## WO-13-27 (code-reviewer) and WO-13-28 (test-engineer)

Dispatched in parallel. WO-13-27 is a read-only re-check of the WO-13-26 diff. WO-13-28 is the final
full WSL `bash scripts/check.sh`.

WO-13-27 returned APPROVE (recorded verbatim in review-report.md).

### WO-13-28 final report (test-engineer, verbatim)

Summary: the full run was cut off when Claude Code stopped the background shells for low memory. The
exit code, the SBT-CHECK result and the DONE line were not observed. One timing failure was seen
(R-ADV19-TO-GRAPH, 1514 ms against a 1500 ms bound) and passed when rerun alone.

```text
STATUS: FAILED
OWNER: test-engineer
WORK ORDER: WO-13-28 (Phase 13, L13): final full WSL verification after WO-13-26; run and report only, no edits
FILES CREATED: none in the repository. Scratch logs only: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\wo-13-28-check.log (partial, 6453 lines) and C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\b2cb6e0b-eb59-4b93-9008-0cea5111bc44\scratchpad\wo-13-28-rerun.log
FILES MODIFIED: none (sbt rewrote target/ build output only)
COMMANDS RUN:
  1. tasklist | grep -iE "java|sbt"; wsl ps -eo pid,args (no java, sbt, check.sh or run-tests.sh found)
  2. wsl bash -lc "cd /mnt/c/Users/majee/scholarchain-cloud && bash scripts/check.sh" > scratch log (Windows wrapper stopped by Claude Code for low memory about 15:46; sbt in WSL kept running unobserved and exited about 16:00; exit code not observed)
  3. Read-only: wsl ps, wsl free -m, JUnit XML under tests/contracts/target/test-reports/
  4. wsl bash -lc "... timeout 1500 sbt -batch 'contractTests/testOnly scholarchain.tests.adversarial.api.DownstreamTimeoutSpec'" (EXIT=0, 9/0)
TEST RESULTS:
  - check.sh exit code: NOT OBSERVED. DONE line: NOT OBSERVED. tests reported: line: NOT OBSERVED.
  - SCRIPTS-TESTS 175/0 PASSED. EXPERIMENT-CONTRACT 128/0 PASSED. AGENT-CONSTITUTION ran (V16 PASS was the last line seen).
  - sbt runs seen (passed/failed/canceled): 774/0/0, 774/0/0, 189/0/0, 258/0/1, 204/0/0, 490/0/0, 137/0/0, 148/0/0, 612/1/0. That is 3587 run before the cut-off; the rest is unobserved.
  - Failure: contractTests DownstreamTimeoutSpec "R-ADV19-TO-GRAPH: a hung graph store is 504 TIMEOUT within the attempt deadline" (1514 was not less than 1500, DownstreamTimeoutSpec.scala:70). Owner: test-engineer (timing margin); service-engineer if it fails again with enough memory.
  - Rerun with testOnly: DownstreamTimeoutSpec 9/0/0 passed.
  - NeptuneTimeoutSpec 9/0/0 passed (JUnit XML, this run). R-ADV15-BOUND 0.161 s and 0.164 s; R-ADV15-NOPARTIAL 0.541 s, 0.006 s, 0.203 s and 1.878 s.
  - AutomationStaticContractSpec 17/0/0 passed (JUnit XML, this run).
VALIDATION RESULTS: No edits by this agent. .claude/.last-test-run untouched (still dated 15:00:36). BenchmarkSuiteSpec B21/B23 FAIL rows are per-question rows inside a passing gate test.
ASSUMPTIONS: The JUnit XML files dated 15:46 come from this run; the run started about 15:05 and the log shows the matching suites at 21:46Z.
RISKS: The full sbt check result after log line 6453 is unknown (later suites, including spark-fixtures, are unobserved). R-ADV19-TO-GRAPH's 1500 ms first-call bound is fragile under memory pressure. WSL is at about 4.2 of 5.8 GB used, so another full run may be stopped again.
MANUAL ACTION REQUIRED: Re-run the full check.sh when memory is free (close other heavy processes, or start Claude Code with CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP=1), or run it directly in a WSL terminal and capture the log.
BLOCKED-ON OWNER: human (to approve a fresh full run under better memory conditions); test-engineer (R-ADV19-TO-GRAPH latency margin, separate work order)
BLOCKED-ON EVIDENCE: Claude Code stopped the background shells: "stopped because the system is running low on memory". The log ends at line 6453 without a DONE line. wsl free -m: used 4240 of 5813 MB.
NEXT GATE: A full WSL check.sh run with an observed DONE line, exit code 0, and a tests reported: line of about 3651.
```

Supporting detail from the report: the failure line verbatim was
`1514 was not less than 1500 bounded latency: 1514 ms, 409 ms (DownstreamTimeoutSpec.scala:70)`.
The rerun took 40 s in total, and R-ADV19-TO-GRAPH took 12 s 699 ms.
