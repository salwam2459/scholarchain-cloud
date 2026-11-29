# Phase 16 repair 06: WO-16-RV4 findings on the Experiment A attempt three capacity and cost changes

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator, on the human's explicit instruction ("fill ... phase 16 repair records and commit.txt, from transcripts and git log only, each marked reconstructed"). No repair file was written during Phase 16. Sources: the Claude Code session transcripts, git log, and the phase 16 records already committed. Nothing is new. Agent reports quoted here are verbatim from the transcript, with the harness's two-space indent removed.

## Finding

code-reviewer WO-16-RV4 (2026-11-28): VERDICT REQUEST_CHANGES on the attempt three changes:
- EMR_MAX_INSTANCES=4 on the Spark arm
- the 0.97 hourly estimate
- the per-arm consistency rule in import-pipeline-evidence.sh and test-tools.sh
- the run-tests.sh expectations

The findings:
- Major: test-tools.sh case 7C2 did not protect the per-arm EMR_MAX_INSTANCES bound.
- Minor: no test tied the exp-a-spark hourly estimate and printed cost to the cost bound.
- Pre-existing, left open: infra/terraform/modules/stack/outputs.tf:134.

## Owner and fix

- Minor: infra-engineer. scripts/tests/run-tests.sh gained a cost-pin check (`hourly=0.97 estimate=1.45 bound=2.50
  within=1`, plus controls at 1.67 and 1.68). WSL run-tests.sh: 636 passed, 0 failed.
- Major: experiment-engineer. Case 7C2(d): a Hadoop arm at 4 instances against its own pin of 3. test-tools.sh: 184
  passed, 0 failed; the mutant gives 183/1.
- The config fix was committed at 467df244109df22a0546707bd8c122a6b39b651d. The attempt three manifest was re-pinned
  and approved (checksum 423f2fe7..., commit 73fd7275).

## Rerun evidence

There was one review, as the human ordered, and no re-review was run. The fixes were checked by the test counts
above.

## Agent reports

### code-reviewer, WO-16-RV4

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1467, 2026-11-28T05:14:59.762Z. Verbatim:

````text
WO-16-RV4 review: Experiment A attempt three (Spark arm EMR_MAX_INSTANCES 4, hourly 0.97, per-arm consistency rule)

Verdict: REQUEST_CHANGES. Each change does what the work order says, the cost arithmetic and capacity checks hold, and the import tool is correct. One finding blocks approval: the new tests do not protect the per-arm bound that the 3→4 change leaves guarded by a single comparison. Everything else is minor or a note.

I had no diff and no shell. I compared the current files against the work order, and against the pre-phase-16 manifest copy in `runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/raw/manifest.json`. I could not compute sha256 values, so the config digest 24693488… is not verified.

**What I verified**

- **Spark run config** (`C:\Users\majee\scholarchain-cloud\infra\runs\exp-a-spark.course.conf`):
  - Line 88 is `EMR_MAX_INSTANCES=4` and line 91 is `EMR_CLUSTER_HOURLY_USD_ESTIMATE=0.97`.
  - The comment at lines 53-57 matches the human decision.
  - The release, instance types, idle 1800, `COST_BOUND_USD=2.50`, wall 60 and step 50 are as the tests expect.
- **Cost arithmetic.** The runner (`scripts/run-bounded-pipeline.sh:268`) computes `printf "%.2f", h * (m + s / 60) / 60`.
  - Spark: 0.97 × 90 = 87.29999999999999716 as a double, and /60 rounds to 1.4549999999999998, which prints 1.45. Experiment B's real runs printed 1.45 with the same inputs (`experiments/phase-15-results.md:261`).
  - 1.45 ≤ 2.50 passes the check at :270.
  - Hadoop: 0.72 → 1.08. The sum is 2.53 ≤ 5.00, which the import's cost-bound check at :1241 enforces.
  - The manifest's `costEstimateUsd` 2.53, criterion :49 and the metric description at :180 all match.
- **Capacity.** The hourly estimate is per cluster, so `emrMaxCapacityUnits=4` cannot move the cost estimate.
  - The runner refuses unless requested instances ≤ `EMR_MAX_INSTANCES` and managed-scaling maximum + 1 ≤ `EMR_MAX_INSTANCES` (`pipeline-common.sh:915-919`). `CEIL_INSTANCES=4` (:114) still caps it.
  - The course cluster (`course.tfvars:105-110`, `modules/emr/main.tf:385-388,486`) has 1 primary, a managed-scaling minimum of 2 core, a maximum of 3 units, and a Spot task group starting at 0. That is 3 + 1 = 4 ≤ 4, so it passes, and the "1 primary + 2 core + 1 Spot" comment is correct.
  - `run-tests.sh:1145-1146` expects Hadoop 3 and Spark 4. `:2266-2271` still refuses Hadoop (3) against a 3-unit cluster and passes Spark with `sb 3 4`.
- **Import tool** (`import-pipeline-evidence.sh`):
  - :1131-1132 requires `inst -le p_max`, using that arm's own staged config, which is byte-checked against HEAD and its pin.
  - :1137-1141 and :1222-1225 compare only release and instance types across arms.
  - :1121 also checks instances ≤ `emrMaxCapacityUnits`.
  - An arm above its own pin cannot pass `<arm>.cluster-profile`.
- **Tests against the old logic.** 7C2 (a) and (b) both fail under the old rule, because the maxima differ and the old cross-arm check failed. (c) passes under both. This matches the reported 181/2.
- **Manifest, field by field against the old copy.**
  - Changed: statement, criterion 7 (:45), capacity criterion (:48), cost criterion (:49), estimate metric (:180), `costEstimateUsd`, both capacity fields 3→4, note 8, and the stale Spark pin, which is deferred.
  - Unchanged: `nullHypothesis`, `costBoundUsd` 5.00, duration cap 150, the other limits, metrics names and units, outputs, target, title, `maxWallMinutes`, partitions, `runConfigPaths`, the Hadoop pin `d82c3823…` (equal to `configFileSha256` in the Hadoop run summary), and the job-config pin `8fb78026…`.
  - The statement also dropped " with that profile" and limitation (3)'s " at er-exp-a-20261121T222946Z". Both fit the per-arm rule but are not in the work order list. I can't tell whether they changed in this diff or before HEAD.
- **Contract** (`experiments/_contract/**`):
  - By hand count the statement is about 1999 characters against the 2000 limit (`schema:108`). Note 8 is about 1560, and there are 14 criteria (limit 20).
  - The stage 13 rule holds: requested 4 ≤ max 4, and estimate ≤ bound.
  - Stage 14: no 12-digit run, region, ARN, s3:// literal, email or high-entropy token in the new text.
  - The approval block holds only status.
- **Case 7M.** All six tool pins (`import-pipeline-evidence.sh:1023-1031`) appear only in criterion :47. Note 8 contains none of them.

**Findings**

1. **[major]** `C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\tools\test-tools.sh:743-752`
   - Failing input: change `import-pipeline-evidence.sh:1132` to `[ "$inst" -le "$(lim emrMaxCapacityUnits)" ]`, or compare against the largest pin across arms. Case 7C2 (b) still passes, because 5 instances is above 4 under every one of those rules.
   - No case runs a Hadoop arm at 4 instances against its own pin of 3. Since this diff raised `emrMaxCapacityUnits` to 4, `hadoop.capacity` (:1121) no longer catches that, so the only guard is the untested per-arm comparison.
   - Impact: a regression could import a Hadoop arm above its approved bound as passing. The work order's claim that (b) covers "an arm above its own bound" is overstated.
   - Fix: add a case where the Hadoop arm has `INSTANCES=4` with pin 3 and the Spark arm has pin 4. `hadoop.cluster-profile` must fail while `hadoop.capacity` passes.
   - Owner: experiment-engineer.
2. **[minor]** `C:\Users\majee\scholarchain-cloud\scripts\tests\run-tests.sh:1137-1148`
   - Failing input: the hourly estimate rises to 1.67 (1.67 × 1.5 = 2.505, printed 2.51 > 2.50). The suite still passes, because no test checks `EMR_CLUSTER_HOURLY_USD_ESTIMATE` or the printed 1.45 for `exp-a-spark` (no match for 0.97 or 1.45 in the exp-a block).
   - Impact: the manifest's 1.45 and 2.53 figures are not tied to the config by any test. Only the runner's dry run would catch a mismatch.
   - Owner: infra-engineer.
3. **[minor, existed before this diff]** `C:\Users\majee\scholarchain-cloud\infra\terraform\modules\stack\outputs.tf:134`
   - `run_configuration_values.EMR_MAX_INSTANCES = var.emr.max_capacity_units` outputs 3 for the course cluster. Its description (:129) says run configs "must equal Terraform", but the runner refuses 3 against that cluster and needs 4 (`variables.tf:74`).
   - Impact: an operator who copies the output into a run config gets a config that is refused. It now contradicts both exp-a-spark and exp-b.
   - Owner: infra-engineer.
4. **[minor, note only]** Older records now contradict the change. They should stay as they are; at most a forward note is needed.
   - `experiments/exp-b-hadoop-burst/manifest.json:62` (limitation 8) says the exp-a configs are refused and "A cannot be rerun from its pinned configs". That is no longer true for the Spark arm.
   - `experiments/phase-15-results.md:267` and `:272` give A as `emrMaxCapacityUnits` 3, estimate 2.16, max instances 3. These are Phase 15 records.
   - No other documentation outside `docs/agent-runs` mentions the exp-a bound.
   - Owner: experiment-engineer.

**Risks and manual actions**

- **Hadoop evidence shows as deleted in git.** The session-start git status lists ` D` for files under `runs/...f697f3dcc4d4/raw/hadoop/reports/...`, yet those files exist on disk.
  - The paths are about 291 characters, over the 260-character Windows path limit, and `.git/config` does not set `core.longpaths`. Git on Windows is probably mis-reading them rather than the files being deleted.
  - Before committing, run `git -c core.longpaths=true status`, and do not use `git add -A` or `git commit -a`. Otherwise the closed Hadoop evidence could be deleted from the repository.
- **The 4-instance bound is checked, not measured.** The recorded instance count is taken at cluster verification, before the run, while the Spot task group is at 0. With the capacity timeline off for exp-a-spark, nothing records peak capacity. Note 8 discloses this.
- **The statement is at the length limit.** It is about 1999 of 2000 characters by hand count, so any further edit will break the validator.
- **Unverified.** I did not check the config digest 24693488…, the WO's 631/0 and 183/0 test results, or a validator run. I ran nothing.

**Next gate.** experiment-engineer adds the Hadoop-at-4-against-pin-3 case and reruns `test-tools.sh`. In the final step, re-pin `spark-run-config` to the observed digest and set `code.commitSha`, then run `validate-experiment-manifest.sh --check-repo`. Then a re-review and the human approval of the manifest digest. The minor findings can go to their owners at the orchestrator's discretion.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-16-RV4 (phase 16, L14)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] experiments/exp-a-pipeline-baseline/tools/test-tools.sh:743-752 - mutating import-pipeline-evidence.sh:1132 to compare against emrMaxCapacityUnits or the largest pin still passes 7C2(b) (5 > 4 under every rule); no case runs hadoop at 4 instances against its pin of 3, and hadoop.capacity (:1121) no longer catches it after the 3->4 change - a regression could pass a Hadoop arm above its approved bound - owner: experiment-engineer
  - [minor] scripts/tests/run-tests.sh:1137-1148 - an hourly estimate of 1.67 in exp-a-spark.course.conf (printed 2.51 > 2.50) is not caught; no test checks the exp-a-spark hourly value or the printed 1.45 - the manifest's 1.45 and 2.53 are not tied to the config by any test - owner: infra-engineer
  - [minor] infra/terraform/modules/stack/outputs.tf:134 - run_configuration_values.EMR_MAX_INSTANCES = max_capacity_units (3) while the runner needs 1 + units (4) against the course cluster - a config copied from that output is refused; contradicts exp-a-spark and exp-b (existed before this diff) - owner: infra-engineer
  - [minor] experiments/exp-b-hadoop-burst/manifest.json:62 and experiments/phase-15-results.md:267,272 - say A cannot be rerun, and give A as emrMaxCapacityUnits 3 and estimate 2.16 - Phase 15 records now contradict attempt three; keep them, add a forward note at most - owner: experiment-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: by reading only: cost formula and %.2f rounding give Spark 1.45 and Hadoop 1.08, sum 2.53 <= 5.00; scaling bound 3+1 <= 4 against course.tfvars; manifest stage 13 and 14 rules and case 7M hold; statement about 1999/2000 characters by hand count; config sha256 24693488... not verified (no shell)
ASSUMPTIONS: the old-manifest copy in runs/...f697f3dcc4d4/raw/manifest.json stands in for the pre-change manifest; the two statement edits not in the WO list may come from before HEAD
RISKS: closed Hadoop evidence shows as ' D' in git status while present on disk (paths of about 291 characters, core.longpaths not set) and could be deleted from the repository by git add -A; peak Spot capacity is not measured (capacity timeline off); the statement is at its 2000-character limit
MANUAL ACTION REQUIRED: human checks git -c core.longpaths=true status before committing and does not use git add -A or git commit -a; re-pin spark-run-config and code.commitSha in the final step, then approve the manifest
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: experiment-engineer adds the hadoop-at-4-against-pin-3 case and reruns test-tools.sh; final re-pin and validate-experiment-manifest.sh --check-repo; re-review; human manifest approval
```
````

### infra-engineer, WO-16-RV4 minor finding

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1511, 2026-11-28T05:18:47.095Z. Verbatim:

````text
I added the exp-a Spark cost check to `scripts/tests/run-tests.sh` (right after the exp-a loop, around :1152), and the suite passes in WSL: 636 passed, 0 failed. One correction to the finding: an hourly value of 1.67 does not print 2.51. The runner prints 2.50 and accepts it. The new check still catches 1.67, because it pins the hourly value and the estimate exactly.

**Why 1.67 prints 2.50:** 1.67 x (60 + 1800/60) / 60 = 2.505. In floating point that is a little under 2.505, so `%.2f` prints 2.50, and the runner's test `e + 0 <= b + 0` against 2.50 passes. The smallest hundredth the runner's own bound refuses is 1.68, which prints 2.52. I observed both results in WSL.

**What the new code does** (test code only; the config was not touched)
- No library function computes the estimate. The cost lives only in the runner at `scripts/run-bounded-pipeline.sh:268-271`, which I read with the Read tool only. So the test keeps two copies, `COST_AWK` and `BOUND_AWK`: the runner's `cost_estimate()` awk program and its bound test.
- A static check requires each copy to appear exactly once in the runner text ("1 1"), so the test fails if the runner's formula or comparison changes.
- `spark_cost <conf>` loads the config through `scripts/lib/pipeline-common.sh` with `sc_load_config <conf> SC_SPARK_RUN_KEYS`, in a subshell with dummy env and no AWS. It then applies the copied formula with `EMR_EXPECTED_IDLE_TIMEOUT_SECONDS`, `MAX_WALL_MINUTES` and `COST_BOUND_USD` and prints `hourly= estimate= bound= within=`.
- The main check requires `hourly=0.97 estimate=1.45 bound=2.50 within=1` for `infra/runs/exp-a-spark.course.conf`.
- Three controls run on scratch copies in the suite's `mktemp -d`, where only the hourly line differs:
  - 1.67 gives `hourly=1.67 estimate=2.50 bound=2.50 within=1` (the runner's bound alone accepts it).
  - The pinned 0.97/1.45 expectation rejects that 1.67 result. This is the demonstration you asked for.
  - 1.68 gives `hourly=1.68 estimate=2.52 bound=2.50 within=0` (the runner's bound refuses it).

**Results**
- My first version expected the reviewer's "estimate=2.51 within=0" for 1.67. It ran with RC=1, `DONE status=FAILED passed=633 failed=1`, and printed: `FAIL E control: exp-a-spark cost check catches 1.67 ... got 'hourly=1.67 estimate=2.50 bound=2.50 within=1', want 'hourly=1.67 estimate=2.51 bound=2.50 within=0'`. I replaced that control with the three above.
- The final run had RC=0, `DONE status=PASSED passed=636 failed=0`, and no FAIL lines. The five new checks:
  - `PASS E exp-a-spark cost: the runner's cost_estimate and bound test equal the copies used here`
  - `PASS E exp-a-spark cost: hourly 0.97, printed estimate 1.45 USD <= COST_BOUND_USD 2.50`
  - `PASS E control: hourly 1.67 prints 2.50 and passes the runner's bound (the reason for the pin)`
  - `PASS E control: the exp-a-spark cost pin rejects hourly 1.67`
  - `PASS E control: hourly 1.68 prints 2.52 and fails the runner's bound`

**Files**
- `C:\Users\majee\scholarchain-cloud\scripts\tests\run-tests.sh`: sha256 `90cdb1c7873a0b858431025b09f3cb96378a3e495e384418774cb2730c489e13`, 0 CR.
- `C:\Users\majee\scholarchain-cloud\infra\runs\exp-a-spark.course.conf`: unchanged this round, sha256 still `24693488375f4d0718ceedb223615856bcc8d9c247aabd6010b8e6ea81493baa`.
- Both are uncommitted.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-16-RV4 minor finding: tie exp-a-spark's EMR_CLUSTER_HOURLY_USD_ESTIMATE (0.97) and printed cost estimate (1.45 <= COST_BOUND_USD) to the config in scripts/tests/run-tests.sh
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\scripts\tests\run-tests.sh (new block after the exp-a loop, around :1152; the earlier :1144 and :2248-2264 edits stand)
COMMANDS RUN: Read of scripts/run-bounded-pipeline.sh:255-279 (read only); Grep of scripts/lib and run-tests.sh; Edit (2); bash -n scripts/tests/run-tests.sh (BASHN-OK, twice); grep -c CR (0); wsl.exe bash scripts/tests/run-tests.sh (twice); git status; sha256sum; git diff
TEST RESULTS: first version: RC=1, DONE status=FAILED passed=633 failed=1 (control expected the reviewer's 2.51; actual 2.50). Final: RC=0, DONE status=PASSED passed=636 failed=0; the 5 new checks pass
VALIDATION RESULTS: fmt / validate / plan: not applicable (no Terraform change) / bash -n: run-tests.sh OK / security scan: not applicable / run-tests.sh LF, 0 CR, sha256 90cdb1c7873a0b858431025b09f3cb96378a3e495e384418774cb2730c489e13; config unchanged, sha256 24693488375f4d0718ceedb223615856bcc8d9c247aabd6010b8e6ea81493baa
ASSUMPTIONS: The cost formula lives only in the runner (no lib function), so the test keeps a copy, guarded by the exact-text static check.
RISKS: The finding's example is wrong: 1.67 prints 2.50 and the runner accepts it; 1.68 is the first hundredth refused. The pinned 0.97/1.45 check covers both. check.sh has still not been observed passing after the phase 16 changes (memory limit).
MANUAL ACTION REQUIRED: Human or orchestrator: note the corrected arithmetic in the RV4 record; run bash scripts/check.sh when memory allows.
BLOCKED-ON OWNER: none. Follow-up: experiment-engineer (manifest.json:23 re-pin, :37 and :45), unchanged from the previous report.
BLOCKED-ON EVIDENCE: none new
NEXT GATE: code-reviewer re-reviews scripts/tests/run-tests.sh; human approves the config pin 24693488...93baa; deploy-engineer does a fresh dry run of the Spark arm
```
````

### experiment-engineer, WO-16-RV4 major finding

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1551, 2026-11-28T05:21:23.077Z. Verbatim:

````text
The RV4 finding is fixed: a new case 7C2(d) in `test-tools.sh` now pins the instance bound to each arm's own pin. The full suite passes with the real import tool (`RESULT pass=184 fail=0`, rc=0). With line 1132 mutated to compare against `emrMaxCapacityUnits`, the new case fails (`RESULT pass=183 fail=1`, rc=1). Both runs were in WSL.

**New case 7C2(d):**
- **Setup:** the Hadoop arm records 4 instances against its pin of 3. The Spark arm pins 4 and records 4; it reuses the 7C2(a) Spark attempt.
- **Assertions:**
  - `hadoop.cluster-profile` fails, and its detail matches "instances '4' vs EMR_MAX_INSTANCES '3'".
  - `hadoop.capacity` passes: 4 is within `emrMaxCapacityUnits` of 4.
  - `spark.cluster-profile` passes.
- **Why it catches both wrong rules:** 4 is within `limits.emrMaxCapacityUnits` (4) and within the largest pin across the arms (4). So a check against either of those passes the Hadoop arm, and only the per-arm rule fails it.

**7C2(b) wording:** the comment now says that 5 instances exceeds 4 under every candidate rule (own pin, `emrMaxCapacityUnits` 4, largest pin). So (b) only shows that an arm over its bound fails, and (d) is the case that shows the bound is the arm's own pin. Its message no longer claims "its own": it reads "a spark arm above its pin (5 > 4) fails spark.cluster-profile; hadoop and cross-arm consistency still pass". Its assertions are unchanged.

**Mutation run:** `rv4-mutant.sh` copies the inputs into a temporary directory, changes line 1132 from `[ "$inst" -le "$p_max" ]` to `[ "$inst" -le "$(lim emrMaxCapacityUnits)" ]`, and runs `test-tools.sh` there. The diff confirmed that line was the only change. The real checkout was not written. The one failing test was the new case: `FAIL a hadoop arm above its own pin but within emrMaxCapacityUnits and the largest pin fails hadoop.cluster-profile`. My first attempt at this run applied no mutation because of a sed escaping error, so I discarded it and reran with the script above.

I did not run a separate "largest pin across arms" mutant. Case (d) covers it by construction, since 4 is within the largest pin, but that is argued, not run.

Nothing else changed. `manifest.json`, `import-pipeline-evidence.sh`, `code.commitSha` (eacece2c) and the config pin (46692983...) are as before. The manifest interim checksum is still `da0aa4d9badef831b5dda22c590b021b09eaf74406b21aa7380feb37df492ead`.

```text
STATUS: COMPLETE
OWNER: experiment-engineer
WORK ORDER: WO-16-RV4 major finding (case 7C2 does not protect the per-arm EMR_MAX_INSTANCES bound)
FILES CREATED: C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\8556cccb-b630-425c-af82-451e9a878bf3\scratchpad\rv4-mutant.sh (scratch, outside the repository)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\tools\test-tools.sh (sha256 now 27a6c16479d5ff5fa041e14ede77bd586e085ab4147abde3caf09d66be98aeb0)
COMMANDS RUN: bash -n test-tools.sh (OK); WSL test-tools.sh with the real tool (rc=0, 184/0); first mutant attempt (sed mutation not applied, run path wrong, rc=126; discarded); WSL rv4-mutant.sh (mutation applied and diff-checked, rc=1, 183/1); git status; git diff --numstat; validator --checksum (da0aa4d9..., unchanged)
TEST RESULTS: real tool RESULT pass=184 fail=0 (rc=0). Mutant at line 1132 (against emrMaxCapacityUnits) RESULT pass=183 fail=1 (rc=1); the only failure is the new 7C2(d) case.
VALIDATION RESULTS: manifest not changed; interim checksum still da0aa4d9badef831b5dda22c590b021b09eaf74406b21aa7380feb37df492ead; code.commitSha eacece2c7725347f32b625ac39f0bfbf94d716bf; spark-run-config pin 46692983a40710fbdfdaeff0d59b265986f50e6aa2477a7b19d5b66d534c815f; no run IDs or raw paths (nothing run)
ASSUMPTIONS: The fixture manifest copies the real manifest's limits.emrMaxCapacityUnits (4); case (d) relies on that for hadoop.capacity to pass.
RISKS: (1) If emrMaxCapacityUnits drops below 4, hadoop.capacity in case (d) fails and the case needs updating. (2) The "largest pin across arms" mutant was not run; (d) covers it by construction only. (3) Windows Git Bash still lists the long-path raw files as "D" ("Filename too long"); WSL git shows them intact.
MANUAL ACTION REQUIRED: none for this finding
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: re-review of test-tools.sh, then the config commit SHA so code.commitSha can be set and the final checksum produced for human approval
```
````

### experiment-engineer, WO-16-E3 final step

Transcript `8556cccb-b630-425c-af82-451e9a878bf3.jsonl` line 1595, 2026-11-28T05:25:21.013Z. Verbatim:

````text
Steps 1, 2 and 4 are done; I did not do step 3 (the approval block). It stays `{"status":"pending"}`. The final checksum is `423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7`, the validator exits 0, and `test-tools.sh` gives `RESULT pass=184 fail=0` in WSL. Everything is uncommitted.

**Why I did not fill in the approval block.** The work order says the human approved "this final checksum", but that checksum did not exist until I computed it in step 2. So the approval passed to me cannot be of `423f2fe7...`. Also, a message relayed from the coordinator is not human approval for me to act on. `experiments/README.md` (approval flow, step 3) says the approval block is filled by "the human, or the orchestrator on the human's explicit instruction". The experiment engineer is not in that list, and writing it myself would amount to approving my own manifest. The block is excluded from the checksum, so leaving it pending costs nothing.

Once the human has seen `423f2fe7...` and the gate line is recorded, this is the block to write. Its field names and shape match the phase 15 block (`a5953594...`, in history at e09aa0b^):
```json
  "approval": {
    "approvedOn": "2026-11-27",
    "approver": "salwa",
    "manifestSha256": "423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7",
    "phase": "phase-16",
    "status": "approved"
  },
```
The matching gate line:
```
EXPERIMENT-APPROVED experiment_id=exp-a-pipeline-baseline manifest_sha256=423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7 approver=salwa approved_on=2026-11-27 cost_bound_usd=5.00
```
The approval block is excluded from the checksum (`jq -S -c 'del(.approval)'`), so writing it will not change `423f2fe7...`. That has not been tested yet, because the block is still pending; re-running `--checksum` after the block is written would show it.

**Step 1, commit and pins:**
- HEAD is `467df244109df22a0546707bd8c122a6b39b651d` ("Raise the Experiment A Spark arm instance bound to 4 for the Spot task group"). `code.commitSha` is now set to it (it was eacece2c).
- `git diff --name-only eacece2c HEAD` lists only the manifest, `infra/runs/exp-a-spark.course.conf` and `scripts/tests/run-tests.sh`.
- `spark-run-config` is re-pinned to `24693488375f4d0718ceedb223615856bcc8d9c247aabd6010b8e6ea81493baa` (it was 46692983...). The HEAD blob, hashed with `git cat-file blob HEAD:... | sha256sum`, matches, and so does the working file. The config differs from 46692983... only in the cost comment, which now says 0.97 and 1.455, printed as 1.45. The two values are still 4 and 0.97.
- The other pins also match their HEAD blobs: `hadoop-run-config` `d82c3823...` and `spark-emr-job-config` `8fb78026...`.

**Step 2, validator** (static mode, WSL):
```
OK manifest=experiments/exp-a-pipeline-baseline/manifest.json experiment=exp-a-pipeline-baseline kind=pipeline-baseline sha256=423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7 stages=10,11,14,12,13
validator rc=0
```
`jq -S -c 'del(.approval)' | sha256sum` gives the same `423f2fe7...`.

**For the `--phase 16 --check-repo` run:**
- The tree must be clean. It currently holds my uncommitted `manifest.json`, `import-pipeline-evidence.sh` and `test-tools.sh`, so they need committing first.
- Once they are committed, HEAD moves past `467df244`. Stage 30 still accepts that, as long as the later commits touch only `experiments/**` outside `_contract`, `docs/agent-runs/**` or `releases/**`.
- On Windows Git Bash, the long-path raw files show as deleted. Run the check from WSL, where the tree shows them intact.

**Proposed commit:**
```
Pin Experiment A attempt three to the Spark config commit

Set code.commitSha to 467df244109df22a0546707bd8c122a6b39b651d and
re-pin spark-run-config to its committed exp-a-spark.course.conf
(24693488..., EMR_MAX_INSTANCES=4, hourly estimate 0.97). Capacity
bounds are 4 and the cost estimate is 2.53 USD (1.08 + 1.45) within the
5.00 bound. The import tool checks EMR_MAX_INSTANCES per arm, and
test-tools.sh case 7C2 covers per-arm bounds, including a Hadoop arm
over its own pin but within emrMaxCapacityUnits.
Final manifest checksum 423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7.

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>
Claude-Session: https://claude.ai/code/session_01MnnNFcdo5KvTXo6C9TmLhZ
```

```text
STATUS: BLOCKED-ON
OWNER: experiment-engineer
WORK ORDER: WO-16-E3 final step (commitSha 467df244, spark-run-config re-pin, final checksum, approval block)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\manifest.json (code.commitSha, spark-run-config sha256); still uncommitted from earlier steps: C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\tools\import-pipeline-evidence.sh, C:\Users\majee\scholarchain-cloud\experiments\exp-a-pipeline-baseline\tools\test-tools.sh
COMMANDS RUN: git log, rev-parse, show --stat 467df244; git cat-file blob HEAD:<config> | sha256sum for all three pinned configs (all PIN-OK); git diff e09aa0b HEAD on the Spark config; git diff --name-only eacece2c HEAD; validator (rc=0); jq checksum; test-tools.sh in WSL (rc=0, 184/0)
TEST RESULTS: test-tools.sh RESULT pass=184 fail=0 (rc=0)
VALIDATION RESULTS: validator rc=0, stages 10,11,14,12,13; FINAL checksum 423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7; code.commitSha 467df244109df22a0546707bd8c122a6b39b651d (current HEAD); pins checked against HEAD blobs: spark-run-config 24693488..., hadoop-run-config d82c3823..., spark-emr-job-config 8fb78026...; approval {"status":"pending"}; no run IDs or raw paths (nothing run)
ASSUMPTIONS: The approval block is written in the same field shape as the phase 15 block, with phase "phase-16".
RISKS: (1) The --phase 16 --check-repo validation needs a clean tree, so the three changed experiment files must be committed first; stage 30 then checks the commits after 467df244. (2) Windows Git Bash shows the long-path raw files as deleted, so run repository checks from WSL.
MANUAL ACTION REQUIRED: The human reviews checksum 423f2fe758fa33af932d1770f334fe5895fc47050b6a851de0cc83f668ffd5e7 and records the EXPERIMENT-APPROVED line (and EXPERIMENT-REVOKED for a5953594...) in docs/agent-runs/phase-16/human-gate.md. The human, or the orchestrator on the human's explicit instruction, writes the approval block above, then commits and runs the validator with --phase 16 --check-repo.
BLOCKED-ON OWNER: human (approval of the final checksum and the approval block)
BLOCKED-ON EVIDENCE: experiments/README.md approval flow step 3 (approval block written by the human or the orchestrator on the human's explicit instruction); the final checksum did not exist before this step, so no earlier approval can refer to it
NEXT GATE: human gate line, then the approval block is filled, then commit, then validator --phase 16 --check-repo rc=0, then the run of Experiment A attempt three
```
````
