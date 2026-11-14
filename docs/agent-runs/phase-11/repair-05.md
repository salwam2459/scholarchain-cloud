# Phase 11 repair 05: cleanup.sh strict parsing and the race-test assertions, then the third re-review

- **Findings:** code-reviewer, re-review in `repair-04.md`. Both minor.
  - F1: `scripts/cleanup.sh:681-693`. A list-indexes response without an array `.indexes` field read as "no indexes", so the plan and VERIFY would report the bucket's indexes absent. Fails open. Owner: infra-engineer.
  - F2: `ConditionalConflictSpec.scala:217-221, 240-244`. The restructured race tests no longer asserted the outcome of the winner's identical twins, so a regression in the interleaving where the winner lands before the conditional replace would pass. Owner: test-engineer.
- **Owners and order:** infra-engineer and test-engineer in parallel (only test-engineer ran sbt). Then code-reviewer reread both changes.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (end of repair 04) | `sbt check` exit 0; adversarial 225/0 |
| F1: `aws_jq` helper and strict-shape parsing of every AWS response the script reads | infra-engineer | Not machine-checked: `bash -n` and `git diff` on `cleanup.sh` blocked by the hook; jq and shellcheck not installed |
| F2: identical twins asserted Unchanged in both race tests; new deterministic test for the winner-before-replace interleaving, v1 and v2 bases | test-engineer | Adversarial 226/0, twice. contractTests 543/0. `sbt check` exit 0 (first run failed only on the format check of the edited file, fixed with scalafmt): 3531 reported, 3332 succeeded, 0 failed, 199 canceled |
| Re-review after round 5 | code-reviewer | VERDICT: APPROVE. F1 and F2 CLOSED. No fixable finding remains. F3 left to the human |

The 199 canceled tests are the Hadoop and Spark runtime tests that cancel on Windows by design (run for real in WSL in `repair-03.md`) and the existing opt-in guards. Tests tagged RequiresAws are excluded by tag.

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Part 1: infra-engineer, F1 (verbatim)

F1 is fixed in `scripts/cleanup.sh`: a list-indexes response with no array `.indexes`, or with an entry that lacks a string indexName, is now a refusal instead of "every index absent". I applied the same strict-shape rule to every other parse of AWS output in the script. Nothing has been checked by running anything. `bash -n` was blocked by the guard-dangerous hook (SCRIPT-HUMAN-ONLY), and so was `git diff -U0` on the file; I did not retry either. jq and shellcheck are absent (per the work order; I did not check this myself). The line ranges below come from reading the file, and the jq filters have never been run.

How it works now: a new helper, `aws_jq` (lines 507-519), reads every AWS response. It requires exactly one JSON object, treats an empty response as `{}` (the AWS CLI prints nothing for an empty object), and returns non-zero on any parse error or shape error. A shared jq definition, `JQ_TAGLIST` (line 521), checks tag lists for string Key and Value. Every caller turns a non-zero result into an error state, a refusal or a failure, never an empty list or a default.

What changes for each parser:
- **list-indexes (F1)**: the shape failure sets `vb_list_state=error` and returns before any `idx_state` is set, so they stay `unknown`. The plan refuses every named index and `--delete-vector-bucket`. VERIFY reports INCOMPLETE. A listed index that has no indexArn now counts as found, using the ARN derived from the bucket; before, it silently counted as absent.
- **S3 list-objects-v2 and list-multipart-uploads**: S3 omits `Contents` and `Uploads` when a listing is empty, so a missing field counts as empty only when the response has no other array field. Bad entries mean the listing state is `error`. The old `|| printf '[]'` fallbacks are gone.
- **get-bucket-location**: `LocationConstraint` must be present (null or a string), otherwise the location is `error`.
- **get-bucket-tagging**: `TagSet` must be a list of string Key/Value pairs, otherwise tags are `error`. `NoSuchTagSet` is still the only untagged case.
- **get-bucket-versioning**: `Status` must be a string, or absent only in an otherwise empty response, otherwise `error`.
- **get-vector-bucket**: needs a string `.vectorBucket.vectorBucketArn`. If missing, the bucket state is `error`. Before, it fell back to a built ARN and carried on.
- **describe-table**: needs string TableArn and TableStatus, a KeySchema of strings, a boolean DeletionProtectionEnabled, Replicas absent or an array, and ItemCount absent or a number. Otherwise the table state is `error` (refused, and INCOMPLETE at VERIFY).
- **list-tags-of-resource**: `Tags` must be present as a string list, otherwise `error`.
- **sts**: `Account` must be a string, otherwise it is recorded as `unreadable`, which counts as an identity mismatch.
- **During --execute**:
  - delete-objects: an unreadable response or a non-array `Errors` now stops the run. Before, a jq failure was counted as 0 errors, which also failed open.
  - create-backup: a response without a string BackupArn stops the run before the table is deleted.
  - describe-backup: an unreadable status counts as UNKNOWN until the bounded wait times out.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phase 11 repair loop, round 5, finding F1 [minor] scripts/cleanup.sh:681-693 (list-indexes fails open when the response has no array .indexes); apply the strict-shape rule to every jq parse of AWS output.
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\scripts\cleanup.sh. Line ranges in the edited file:
  59-64     REFUSALS: adds "index listing ... not readable" and "any AWS response the plan depends on is not readable in its expected shape (see STRICT PARSING)"; rewrapped
  87-103    new header section STRICT PARSING listing each parser's required shape
  507-521   new aws_jq helper and JQ_TAGLIST
  584-598   list_keys (list-objects-v2) strict parse
  637-647   get-bucket-location strict parse
  649-658   get-bucket-tagging strict parse
  666-676   get-bucket-versioning strict parse
  687-695, 705  list-multipart-uploads strict parse and note
  726-736   get-vector-bucket strict parse (state error if no ARN)
  756-790   list-indexes strict parse into keys/<phase>-indexes.json (F1 fix); index found by name, ARN falls back to the derived one
  815-842   describe-table strict parse ($tj)
  852-859   list-tags-of-resource strict parse
  871-872   sts Account strict parse
  1147-1151 delete-objects Errors strict parse (no more "echo 0" fallback)
  1214-1215 create-backup BackupArn strict parse
  1220-1223 describe-backup BackupStatus strict parse
COMMANDS RUN: bash -n on the script with command -v jq shellcheck (BLOCKED by guard-dangerous SCRIPT-HUMAN-ONLY, not run); git diff -U0 on the script (BLOCKED by the same rule, not retried). Read and Grep only otherwise.
TEST RESULTS: none run (the human-only script has no test harness agents may run)
VALIDATION RESULTS: fmt n/a / validate n/a / plan n/a (no Terraform change) / bash -n NOT RUN (hook-blocked for this path) / security scan n/a (no IaC change); jq and shellcheck absent (per the work order; not checked by me, since the command -v probe was in the blocked call); edited regions checked by reading only
ASSUMPTIONS: The AWS CLI prints nothing for an empty response object, so an empty response is read as {}. S3 omits Contents and Uploads for an empty listing, and no Delimiter is sent, so CommonPrefixes never appears. A never-versioned bucket returns {} or only MFADelete. get-bucket-location returns LocationConstraint (null for us-east-1). DynamoDB list-tags-of-resource returns a Tags array. describe-table returns DeletionProtectionEnabled on current CLIs. The s3vectors field names (.indexes[].indexName, .indexArn, .nextToken, .vectorBucket.vectorBucketArn) remain UNVERIFIED (aws-docs MCP not connected).
RISKS: (1) Syntax and jq filters are unverified (bash -n blocked, no jq); a jq syntax error would fail closed (error states and refusals), not open, but it would make the dry run refuse everything. (2) Fail-closed costs: an AWS CLI that omits DeletionProtectionEnabled, or that prints an empty response for get-bucket-location, now refuses. (3) Residual: when Contents or Uploads is absent, a renamed non-array scalar field would still read as an empty listing (only a renamed array field is caught). (4) A get-vector-bucket response without the ARN field now refuses instead of using the derived ARN.
MANUAL ACTION REQUIRED: Human runs `bash -n scripts/cleanup.sh` (and shellcheck if available), then a dry run, and reads aws/*.json and the refusal list in the evidence directory to confirm the parsers accept the real response shapes.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none (the bash -n block is the expected hook policy, noted as a validation gap, not a blocker)
NEXT GATE: code-reviewer re-review of scripts/cleanup.sh; human syntax check and dry run.
```

---

## Part 2: test-engineer, F2 (verbatim)

I fixed F2 in ConditionalConflictSpec. The two v1 race tests again require every identical twin of the winner to be Unchanged, and a new hook-based test pins the interleaving where the winner lands before W's conditional replace, for both v1 and v2 bases. Every run passed: the adversarial suite twice with no flakes, then `contractTests/test`, then `sbt check` (exit 0). Nothing failed, so no production defect is reported.

**What changed** (only file touched: `C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\dynamodb\ConditionalConflictSpec.scala`)
- **"racing identical adjudications and replays over a v1 item":** I removed the stale "(under a race it depends on the interleaving)" comment. The test now checks that there are exactly `Writers/2 - 1` losing twins and that all of them are Unchanged. The existing check that every replay is Unchanged is kept.
- **"two different adjudications racing over a v1 item":** the test now checks that there are exactly `Writers/2 - 1` twins of the winner and that each is Unchanged. The check that every writer of the other adjudication is a Conflict is kept.
- **New test, "R-ADV16-V1-IDEMPOTENT: an identical adjudication whose conditional replace loses is Unchanged":**
  - The fake store's `putIf` plants the winner's item, built by production code on a separate store, just before W's second `putIf`. That second call is W's replace conditioned on the hash it read.
  - For each base (v1 and v2) it asserts:
    - at least 2 puts and at least 2 gets, so the replace path really ran;
    - the stored items equal exactly the winner's item;
    - W made no mutations;
    - W's result is Unchanged.
- The class scaladoc now says R-ADV16-V1-IDEMPOTENT covers both interleavings.
- The existing round-4 test (winner lands before the supersede read) is unchanged. Nothing else was weakened, skipped or deleted.

The first `sbt check` failed only on the formatting check for this file. I ran `sbt contractTests/Test/scalafmt`, which reformatted that one file, and the rerun passed.

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 11 repair loop, round 5, finding F2 [minor] (ConditionalConflictSpec.scala:217-221 and 240-244)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\dynamodb\ConditionalConflictSpec.scala
COMMANDS RUN:
- `sbt "contractTests/testOnly scholarchain.tests.adversarial.*"` run 1: 226 tests, 23 suites, 226 succeeded, 0 failed, 0 canceled. "All tests passed."
- `sbt "contractTests/testOnly scholarchain.tests.adversarial.*"` run 2: 226 tests, 226 succeeded, 0 failed. All 12 ConditionalConflictSpec tests passed, including both race tests and both IDEMPOTENT tests.
- `sbt "contractTests/test"`: 543 tests, 49 suites, 543 succeeded, 0 failed, 0 canceled. "All tests passed."
- `sbt check` run 1: FAILED at `contractTests / Test / scalafmtCheck` ("1 files must be formatted", my edited file).
- `sbt "contractTests/Test/scalafmt"`: reformatted 1 source.
- `sbt check` run 2: exit 0. "all check steps passed; updated ...\.claude\.last-test-run". Aggregate: 3531 tests reported, 3332 succeeded, 0 failed, 0 errors, 199 canceled.
- One attempted grep of the check log was blocked by guard-dangerous [TEST-MARKER-FORGERY] because the marker filename was in the grep pattern. Nothing was written. I reran without that pattern.
TEST RESULTS:
- ConditionalConflictSpec: 12 passed, 0 failed, 0 skipped (both adversarial runs).
- Adversarial subset: 226 passed, 0 failed, 0 skipped (twice).
- contractTests: 543 passed, 0 failed, 0 skipped.
- `sbt check` per-project blocks as printed: 774/0/0, 164/0/0, 189/0/0, 774/0/0 (printed twice), 258/0/1 canceled, 480/0/0, 110/0/27 canceled, 40/0/108 canceled, 0/0/63 canceled, 543/0/0.
- The cancellations I inspected are Hadoop runtime tests skipped on Windows by `TestSupport.isWindows` (no winutils.exe; under Phase 4 decision 5 they run on Linux/WSL). I did not attribute every one of the 199 canceled tests individually.
- No failing tests, so no owning agents to name.
VALIDATION RESULTS:
- Requirements covered: R-ADV16-V1 (twins Unchanged under real races, both race tests) and R-ADV16-V1-IDEMPOTENT (both interleavings, v1 and v2 bases).
- `git status --short -- ':!tests'` lists 100 entries. All are modifications that were already in the session's starting git status; I made no edits outside tests/**.
ASSUMPTIONS:
- The second `putIf` W issues in `EntityLinkCacheTable.put` is the replace conditioned on the stored hash (create putIf, then read-back get, then supersede get, then replace putIf). This matches `EntityLinkCacheTable.scala:93-178` and `ConditionalItemWriter.replace`. The test asserts at least 2 puts and at least 2 gets, so it would flag if that path stopped running.
RISKS:
- The new test checks the outcome (Unchanged, winner kept, no mutation) but not which mechanism produces it. It cannot tell whether `ConditionalItemWriter.replace`'s compare path or the next supersede round's re-read returns Unchanged. A regression that breaks only one of the two, while the other still yields Unchanged, would pass. That is behaviorally correct, but it is not a separate unit check of `replace`'s compare.
- The race tests depend on thread scheduling. They were stable in 4 executions (2 adversarial runs, contractTests, sbt check), which does not prove they are flake-free.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-verification of F2, then the Phase 11 human gate.

---

## Re-review: code-reviewer (verbatim)

**Phase 11 repair loop, step 5: re-review after repair round 5**

**Verdict: APPROVE.** F1 and F2 are CLOSED. No critical or major finding remains, and no fixable minor remains. F3 is the only open item, and only the human can decide it.

**F1 (infra-engineer), /C:/Users/majee/scholarchain-cloud/scripts/cleanup.sh: CLOSED**
- **`aws_jq` helper (513-519).** It takes the last argument as the filter and passes the earlier ones to jq. It reads a zero-byte response as `{}`. `jq -s` rejects anything that is not exactly one JSON object, so a whitespace-only or multi-document response fails closed. The filter is joined with a `|`. For the `JQ_TAGLIST` callers (652, 853) this gives `X | def taglist: ...; body`, which jq's grammar accepts. If `cat` gets SIGPIPE, pipefail returns a non-zero status, so that also fails closed. Every caller uses it inside `if`, `&&` or `||`, so `set -e` cannot abort the script or skip the error branch.
- **`list-indexes` (756-790), the original F1.** It requires an array `.indexes` and a `nextToken` that is null or a string. Every entry must be an object with a non-empty string `indexName`, and `indexArn` must be null or a string. Any other response sets `vb_list_state=error`, writes an empty placeholder, and returns with every `idx_state` still `unknown`.
  - In the plan, that refuses every index (1020-1021) and the bucket (1045).
  - In VERIFY, an `unknown` index is reported as still present (1266), so the run is INCOMPLETE. An unreadable listing can no longer be read as "all absent".
- **Other S3, vector and table shapes.** Each one becomes an error state when the shape is wrong, and each error state causes a refusal:

| Response | Lines | Error state | Refused at |
|---|---|---|---|
| `list-objects-v2` | 587-597 | `LIST_COUNT=error` | 962, 973 |
| `get-bucket-location` | 639-647 | `s3_loc=error` | 936 |
| `get-bucket-tagging` | 652-657 | `s3_tags_state=error` | 942 |
| `get-bucket-versioning` | 668-676 | `s3_versioning` is error, or anything other than `Never` | 944 |
| `list-multipart-uploads` | 689-705 | `mpu_state=error` | 964, 987; also INCOMPLETE in VERIFY at 1255 |
| `get-vector-bucket` | 728-733 | `vb_state` stays error | 1037, 1055; also INCOMPLETE at 1268 |
| `describe-table` | 820-831 | `tb_state` stays error, never `absent` | 1082 |
| `list-tags-of-resource` | 853-858 | `tb_tags_state=error` | 1071 |

- **`sts` (871-872).** An unreadable response sets the account to `unreadable`, so `id_ok=0` and the run refuses (931).
- **Execute-time responses.**
  - `delete-objects` (1149-1151): a non-array `Errors` or an unparsable response stops the run, and a non-zero error count also stops it. `Errors` absent or null is the only path that counts as success.
  - `create-backup` (1214-1215): with no string `BackupArn` the run stops before the table is deleted.
  - `describe-backup` (1220-1223): an unreadable status is treated as UNKNOWN, so the loop waits until it times out with exit 124 and the table is never deleted.
- **Header.** The STRICT PARSING (88-103) and REFUSALS (52-64) sections match the code.
- **Nothing deletes more than before.** All mutations still go through the `aws_call` allowlist (466-474) and require `execute=1` and `confirmed=1`. Every repaired path only adds refusals or error states. None removes a check or widens what gets deleted.

**F2 (test-engineer), /C:/Users/majee/scholarchain-cloud/tests/contracts/src/test/scala/scholarchain/tests/adversarial/dynamodb/ConditionalConflictSpec.scala: CLOSED**
- **Race tests.** Both now require exactly `Writers / 2 - 1` identical twins, all `Unchanged` (226-227 and 252-255). There are also no `Rejected` outcomes, and the stored item is the winner's.
- **New deterministic test (311-367).** It plants the winner's item on the second `putIf`, just before W's conditional replace, for both v1 and v2 bases. It asserts:
  - at least 2 puts and at least 2 gets, so the interleaving was actually exercised;
  - the stored item equals the winner's item;
  - W made no mutation;
  - W's outcome is `Unchanged`.
- **The mutation check is sound.** In `StorageFakes.scala`, `plant` (247-248) does not count as a mutation, and `putIf` counts one only on success (265). So a blind or overwriting replace by W would fail the test.

**F3 (human decision, not fixable by an agent)**
The human must decide whether the additive `jobRegistry` field in the `readiness-v1` response is accepted under the same version, or needs a version bump. R6 stays an accepted residual.

**Risks**
- `cleanup.sh` is still not machine-checked: `bash -n` is blocked by a hook, and jq and shellcheck are not available here. The jq filters were checked by hand only.
- The `s3vectors` response shapes are still unverified (header 79-86). The script now fails closed on them, but a real response with a different shape would refuse deletion rather than proceed.
- `aws_jq` sends jq's stderr to `/dev/null` (518). A shape error is only recorded by the `sc_note` message, not jq's own diagnostic. This loses some evidence detail but nothing fails open.
- In the new F2 test, the winner's item is built on a separate store using the production code. If that construction ever changed, the test would catch it as a "winner kept" failure, not silently pass.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 11 repair loop, step 5 re-review after repair round 5 (F1 cleanup.sh strict parsing; F2 ConditionalConflictSpec race and deterministic replace-loss tests; F3 human decision)
VERDICT: APPROVE
FINDINGS:
  - none open that an agent can fix
  - F1 [minor] scripts/cleanup.sh:756-790 - CLOSED
  - F2 [minor] tests/contracts/src/test/scala/scholarchain/tests/adversarial/dynamodb/ConditionalConflictSpec.scala:225-227,251-255,311-367 - CLOSED
  - F3 [minor] additive jobRegistry field in readiness-v1 - human decision: accept as additive under readiness-v1, or require a version bump - owner: human
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer); the orchestrator reported adversarial 226/0 twice, contractTests 543/0, sbt check exit 0 (3531 reported, 3332 succeeded, 0 failed, 199 canceled on Windows by design). The reviewer did not observe these runs.
VALIDATION RESULTS: cleanup.sh 507-1280 and ConditionalConflictSpec.scala 1-427 read in full; FakeItemStore plant and mutation counting checked in StorageFakes.scala 206-309.
ASSUMPTIONS: The FakeItemStore semantics read here are the ones used in the reported test runs. jq is 1.6 or later (accepts def after a pipe, short-circuit and).
RISKS: cleanup.sh not checked by bash -n, shellcheck, or jq; s3vectors response shapes unverified (fails closed); aws_jq discards jq stderr (518); R6 accepted residual.
MANUAL ACTION REQUIRED: Human decides F3 (readiness-v1 jobRegistry). Before any --execute, the human runs the cleanup.sh dry run and reads aws/*.err and deletion-plan.txt in the evidence directory.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 11 (F3 decision, then the human-gate.md record)
```
