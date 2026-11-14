# Phase 11 repair 03: the eight minor findings of the first re-review

- **Findings:** code-reviewer, re-review in `repair-02.md`. All minor.
  - infra-engineer: N1 (`cleanup.sh` does not check tags on vector resources, although its header says it does), N2 (multipart-upload keys split from jq `@tsv` output; VERIFY never re-checks uploads).
  - entity-resolution-engineer: N3 (R8 partial: "pairwise precision is an upper bound on cluster-level precision" is false), N4 (the evaluation document no longer matches its generator), N8 (the adjudicator does not check that a base decision is from its own run).
  - storage-engineer: N6 (registry retentions unbounded in storage; expiry overflows at run time), N7 (EntityLinkCache item layout changed without a version bump).
  - service-engineer: N5 (the API silently falls back to an in-process registry).
- **Decision:** the orchestrator routed all eight for repair rather than deferring them, because the work order asked to repeat until APPROVE and each was cheap to fix.
- **Owners and order:** infra-engineer and entity-resolution-engineer in parallel (only one ran sbt). Then storage-engineer, then service-engineer, then the test-engineer rerun.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (end of repair 02) | `sbt check` exit 0; adversarial 202/0 |
| N1, N2 in `scripts/cleanup.sh` and `infra/runs/cleanup.example.conf` | infra-engineer | Not machine-checked: `bash -n` and `git diff` on `cleanup.sh` blocked by the hook; jq not installed. The S3 Vectors tagging command is UNVERIFIED and fails closed |
| N3, N4, N8 | entity-resolution-engineer | entityResolution 189/0. The run-ID guard's two tests failed with the guard removed (33 passed, 2 failed). Adversarial 202/0. `sbt check` exit 0. N4 only partly reproducible: the er-v1 run inputs are not on this machine, and the generator now refuses er-v1 gold pairs |
| N6 (retentions bounded at 2592000 at load; overflow-safe expiry), N7 (`entity-link-cache-item-v2`; v1 read only as policy-stage) | storage-engineer | storage 476/0 on three runs. Adversarial 202/0. `sbt check` exit 0 |
| N5: required `scholarchain.api.jobs.registry-mode` (durable or in-process-local), fail closed; `/readyz` reports the mode | service-engineer | services 164/0, twice. Adversarial 146 passed, 56 failed: the contract harness loads `api-example.conf`, which ships the key as `__UNSET__` (routed to test-engineer) |
| Rerun: harness opt-ins, new `RegistryModeSpec` and `RegistryExpirySpec`, N6/N7/N8 adversarial checks, final WSL runs | test-engineer | Harness failures 56 to 0. Adversarial 224 passed, 1 failed; contractTests 541 passed, 1 failed; `sbt check` exit 1 twice on that test. WSL sparkFixtureTests 63/0, sparkAnalytics 148/0, hadoop 137/0. The failure exposed a new defect, D-R3-1 (storage-engineer), handled in `repair-04.md` |

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Part 1: infra-engineer, N1 and N2 (verbatim)

Both findings (N1 and N2) are fixed in `scripts/cleanup.sh` and `infra/runs/cleanup.example.conf`, but I could not check the script's syntax or test the new jq filters. The `guard-dangerous.sh` hook blocks `bash -n` on `cleanup.sh`, as expected. It also blocked `git diff` on that path, so the line ranges below come from Grep and Read, not from a diff. jq is not installed in this Git Bash environment, so the attempt to test the filters on sample JSON exited 127 (`jq: command not found`). No terraform, shellcheck or security scan was run, and nothing touched AWS. The aws-docs MCP server failed to connect, so the S3 Vectors tagging API is marked UNVERIFIED.

**N1: vector bucket and index ownership.** The vector bucket and every vector index named for deletion now get the same Terraform-marker and tag refusals as the S3 bucket and the RunLedger table.
- **Tag read:** a new `read_vector_tags` helper calls `aws s3vectors list-tags-for-resource --resource-arn <ARN>`. It accepts `.tags` as a key/value map or a list of Key/Value pairs (UNVERIFIED shape) and fails closed. A failed call, a missing CLI command, AccessDenied, a missing `.tags` field, an unknown type or a non-string tag all count as "not readable".
- **Any vector deletion checks the bucket:** deleting an index or the vector bucket requires the vector bucket's own tags to be readable and to pass. Each index named for deletion must also pass on its own tags. Otherwise the run is refused.
- **New required config key `VECTOR_TAG_POLICY`:** `run-embedding-ingestion.sh` creates the S3 Vectors resources without tags, so a hard "expected tags" rule would refuse the Phase 8 resources every time. The key takes one of two values. Marker tags are refused under both:
  - `untagged-only` (the example default) refuses any tag at all, so a Terraform-managed bucket with default tags is refused even if its marker key is missed.
  - `expected` requires project and environment to equal `EXPECTED_TAG_*`.
- **Header and docs:** the header scope, REFUSALS list, minimum IAM list (`s3vectors:ListTagsForResource` added) and UNVERIFIED note now state this dependency. Inventory lines for the vector bucket and indexes now include `tags=`.

**N2: multipart upload keys.**
- **Exact keys:** the `@tsv` split is gone. Each upload is written by `jq -c` as one compact JSON object (Key and UploadId) to its own request file, `keys/abort-<i>-<n>.json`. The AWS CLI reads it with `--cli-input-json file://...`, so the exact key reaches the abort call. The lines are loaded with mapfile before any AWS call, so no call reads the jq pipe as input.
- **NoSuchUpload:** it now counts as a mismatch, not success, and the run warns.
- **VERIFY:** for each named prefix, if the post-cleanup upload listing is not ok, is truncated, or shows any remaining upload, the run reports it as still present and exits 1. The DONE line adds `abortedUploads=` and `abortNoSuchUpload=`.
- **Rest of the script:** I found no other `@tsv` or word-splitting of S3 keys. Object delete batches were already built as JSON. The one other case was the index-name listing, which split untrusted API names into a shell array by line. Those names are now compared inside jq and kept only as JSON-quoted strings.

**Existing configs need the new key.** Configs without `VECTOR_TAG_POLICY` are refused at load ("configuration key VECTOR_TAG_POLICY is required"). Phase 8 configs copied from the old example must add it before the dry run.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: Phase 11 repair loop, round 3: fix code-reviewer findings N1 (vector bucket/index Terraform-marker and tag refusal) and N2 (multipart-upload key handling and VERIFY) in scripts/cleanup.sh and infra/runs/cleanup.example.conf
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\scripts\cleanup.sh (changed line ranges, post-edit numbering):
    17-22    header SCOPE: tag and marker checks cover all four resource kinds; VECTOR_TAG_POLICY; fail closed; any vector deletion also checks the vector bucket's tags (N1)
    57-59    REFUSALS: vector tags unreadable, marker tag, or policy violation (N1)
    72-73    minimum IAM: s3vectors:ListTagsForResource (N1)
    79-84    UNVERIFIED note: s3vectors list-tags-for-resource, response shape, index tag support, fail closed (N1)
    123      SC_CLEANUP_KEYS: VECTOR_TAG_POLICY (N1)
    286-290  read and check VECTOR_TAG_POLICY (untagged-only | expected) (N1)
    416      evidence note prints the vector tag policy (N1)
    ~499-534 new read_vector_tags and vector_tag_reasons helpers (N1)
    647-651  discover_vectors: vb_tags, vb_tags_state, idx_tags, idx_tags_state initialised (N1)
    672-674  read the vector bucket's tags (N1)
    683-703  index names compared in jq, unknown names kept as JSON strings, tags read for each named index, found note shows tags (N1 and N2 sweep)
    783-789  inventory vector-bucket and vector-index lines gain tags= (N1)
    883-898  deletion plan: vector bucket tag and marker refusal for any vector deletion (N1)
    908-913  deletion plan: per-index tag and marker refusal (N1)
    1012-1013 aborted_uploads and abort_mismatch counters (N2)
    1038-1062 multipart abort uses JSON request files with --cli-input-json; NoSuchUpload is a mismatch, not success (N2)
    1130-1141 VERIFY: remaining multipart uploads per named prefix, listing state and truncation; mismatch note (N2)
    1156     DONE line adds abortedUploads= and abortNoSuchUpload= (N2)
  C:\Users\majee\scholarchain-cloud\infra\runs\cleanup.example.conf: lines 54-60 added (VECTOR_TAG_POLICY=untagged-only and its documentation)
COMMANDS RUN:
  jq filter test on sample JSON in the scratchpad: exited 127 (jq: command not found); not run
  bash -n scripts/cleanup.sh: BLOCKED by guard-dangerous [SCRIPT-HUMAN-ONLY]; not run, not retried
  git diff -U0 on the two files: BLOCKED by the same hook (path match); line ranges taken with Grep and Read instead
TEST RESULTS: none run (no test harness for this script; jq not installed in this environment)
VALIDATION RESULTS: fmt n/a (no Terraform changed) / validate n/a / plan n/a (no plan authorised or needed) / bash -n NOT RUN (hook-blocked for cleanup.sh) / security scan NOT RUN (shellcheck and scanners not available)
ASSUMPTIONS:
  - S3 Vectors offers ListTagsForResource for vector bucket and index ARNs via 'aws s3vectors list-tags-for-resource --resource-arn', returning .tags. UNVERIFIED (aws-docs MCP failed to connect). Any other behaviour fails closed and refuses vector deletion.
  - Phase 8 vector resources are untagged (embedding-ingestion.example.conf line 75 says so), hence the default VECTOR_TAG_POLICY=untagged-only.
  - The AWS CLI accepts Key and UploadId from --cli-input-json together with explicit --bucket and --expected-bucket-owner (documented CLI behaviour; not tested here).
RISKS:
  - If the S3 Vectors tagging API is missing, or indexes do not accept tags, every vector deletion is refused. That is the intended fail-closed result, but the human would then need a reviewed manual path or a script change.
  - Script syntax and jq filters are not machine-checked (bash -n blocked, jq missing). A human or code-reviewer must run bash -n and shellcheck outside agent tool calls.
  - Existing cleanup configs must add VECTOR_TAG_POLICY or they are refused at load.
  - Tag values are printed into the inventory unescaped; a value containing a tab could misalign that inventory line (display only, no deletion effect).
MANUAL ACTION REQUIRED:
  - Human: run 'bash -n scripts/cleanup.sh' and 'shellcheck scripts/cleanup.sh' in WSL outside agent sessions, and record the output.
  - Human: confirm the s3vectors list-tags-for-resource command and response shape in the AWS docs or with 'aws s3vectors list-tags-for-resource help'; the first dry run's aws/*-list-tags-*.json and .err files show the actual shape.
  - Human: add VECTOR_TAG_POLICY to any existing cleanup config.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none (the bash -n and git diff blocks are expected policy, not a blocker for authoring)
NEXT GATE: code-reviewer re-review of N1 and N2; human syntax check and shellcheck of scripts/cleanup.sh; human gate
```

---

## Part 2: entity-resolution-engineer, N3, N4 and N8 (verbatim)

N3 and N8 are fixed. N4 is only partly fixed: the treatment section of the committed report now matches the generator text exactly, but the full document cannot be made byte-identical by rerunning `EvaluateGoldSet`. All three gate commands passed, with the counts given below.

**N3 (the "upper bound" claim).** The wrong sentence is gone from both the generator and `docs/er-v1-evaluation.md`.
- The limitation paragraph is now a constant, `EvaluationReport.PairwiseLimitationText`. It says cluster-level precision and recall are not measured, and that the pairwise figures do not bound them in either direction (cluster-level precision can be higher or lower).
- I also corrected the old claim "only a non-ACCEPTED decision splits a cluster". The Spark identity stage (`IdentityResolution.scala` step 3) dissolves the whole cluster when it is contradicted: by a non-ACCEPTED decision, more than one ORCID, or the v2 same-source-work rule. So an ACCEPTED pair can end up not merged. The new text states only this and adds no other claim.

**N4 (generator versus committed document).**
- The whole "Treatment of outcomes" section now comes from a new function, `EvaluationReport.treatmentSection(unsure)`, which `markdown` calls.
- In the committed doc, lines 47-48 (the old paragraph and the hand-written "Correction" bullet) are replaced by the generator's line. The doc's treatment section now equals `treatmentSection(8)` exactly.
- The correction history and the er-v2 note moved into the hand-written "Analyst notes" section below the `---` line.
- Why a full rerun was not possible: the run inputs are in `/home/salwamajeed4/scholarchain-runs/local/er-d-eval-20261108T040256Z`, which is not on this machine. Also, the current generator is policy `er-v2` and refuses gold pairs decided under `er-v1` (`EvaluateGoldSet.scala:282-284`).
- The analyst note now says the content hash `sha256:d5b873ef...` belongs to the original run output, not to the current file. It also says the treatment section is the current generator's text, and that no number changed.
- Two new tests in `EvaluateGoldSetSpec`:
  - "the generator emits the pairwise limitation and claims no bound on cluster precision": runs `EvaluateGoldSet` on the fixture and checks the section equals `treatmentSection(1)` and that the old wording is absent.
  - "the committed er-v1 report carries the generator's treatment section, unedited": reads the committed doc (above `---`), checks the section equals `treatmentSection(8)`, and checks neither "upper bound on cluster-level precision" nor "Correction (" appears.

**N8 (run ID check).** `Adjudicator.run` now calls a new `Adjudicator.sameRun(items, stamp)` after the config checks and before band selection or any model call.
- If any base decision has `runId != stamp.runId`, it returns `Left` with one entry per mismatched base, and no decision is emitted.
- Each entry starts with the code `BASE_DECISION_RUN_ID_MISMATCH:` and names the decision ID, the candidate key, the base run ID and the stamp's run ID.
- The error is a coded string, not a new type, because the existing error channel is `Vector[String]`.
- The production caller (`ResolveCandidates`) and the adversarial `ErKit` use one stamp for both deciding and adjudicating, so nothing breaks.
- Two new tests in `AdjudicatorSpec`: all bases from another run are refused with zero client calls; and one foreign base among three refuses the whole run, while matching runs pass.
- I checked that these tests fail without the guard: with the `sameRun` step replaced by `Right(())`, AdjudicatorSpec gave 33 passed, 2 failed (exactly the two new tests). I then restored the guard and checked the line was back.
- I did not mutation-run the two N3/N4 tests. They assert text that is absent from the old generator and the old doc ("Correction (" and the "upper bound" sentence), so they would fail against them.

STATUS: COMPLETE
OWNER: entity-resolution-engineer
WORK ORDER: Phase 11 repair loop, round 3: findings N3, N4, N8 (`modules/entity-resolution/**` only)
FILES CREATED: none
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\evaluation\EvaluationReport.scala (`PairwiseLimitationText`, `treatmentSection`; `markdown` uses them)
- C:\Users\majee\scholarchain-cloud\modules\entity-resolution\docs\er-v1-evaluation.md (treatment section replaced with generator text; Correction bullet removed; analyst note updated)
- C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\main\scala\scholarchain\er\adjudication\Adjudicator.scala (`BaseRunIdMismatch`, `sameRun`, guard in `run`, doc comment)
- C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\test\scala\scholarchain\er\adjudication\AdjudicatorSpec.scala (2 tests)
- C:\Users\majee\scholarchain-cloud\modules\entity-resolution\src\test\scala\scholarchain\er\evaluation\EvaluateGoldSetSpec.scala (2 tests plus a `treatmentOf` helper)
COMMANDS RUN:
- `sbt "entityResolution/scalafmt; entityResolution/Test/scalafmt; entityResolution/test"`: success
- mutation check `sbt "entityResolution/testOnly scholarchain.er.adjudication.AdjudicatorSpec"` with the guard removed: 33 passed, 2 failed (expected); guard restored
- `sbt "contractTests/testOnly scholarchain.tests.adversarial.*"`: success
- `sbt check`: success, "Total time: 66 s", finished 2026-11-13 23:17:51; `.claude/.last-test-run` timestamp 23:17:51
TEST RESULTS:
- entityResolution/test: 13 suites, 189 succeeded, 0 failed, 0 canceled
- adversarial: 21 suites, 202 succeeded, 0 failed
- sbt check, per suite block as printed: 189/0 failed; 774/0; 156/0; 258/0 (1 canceled); 774/0; 40/0 (108 canceled); 110/0 (27 canceled); 469/0; 0/0 (63 canceled); 519/0. All blocks report "All tests passed" except the 63-canceled block, which ran no tests. The canceled tests are environment-gated suites outside this module; none were changed in this round.
VALIDATION RESULTS: the committed report's treatment section equals the generator's `treatmentSection(8)`, enforced by a test. No metric was changed or invented. No gold labels were read or changed beyond the existing evaluation tests.
ASSUMPTIONS: "typed error" is met by the coded `Left` entry `BASE_DECISION_RUN_ID_MISMATCH:` in the existing `Vector[String]` error channel. The run ID check applies to every offered item, not only the selected ones.
RISKS:
- The committed `er-v1-evaluation.md` is not byte-identical to a fresh generator run. Only the treatment section is checked against the generator. The rest is the original er-v1 run output, and the current er-v2 generator would print `er-rules-v2` in the features line and refuses er-v1 gold pairs.
- Making the whole document reproducible needs either the er-v1 run inputs plus the er-v1 code, or a fresh er-v2 evaluation, which in turn needs new L08 labels.
MANUAL ACTION REQUIRED: none. Optionally the human can decide whether the partial N4 result is enough, or whether a fresh er-v2 review queue, labels and evaluation should replace the er-v1 report.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of N3, N4 and N8; then the human gate

---

## Part 3: storage-engineer, N6 and N7 (verbatim)

Both findings are fixed, only inside `modules/storage/**`, and all three gates passed.

- **N6 (retention bounds):** storage now refuses either retention above 2592000 s (30 days) when the settings load, and the error names the key. An expiry that would overflow is now a typed `InvalidRequest` before any store call, never a runtime `StoreFailure`.
- **N7 (item schema version):** items are now written as `entity-link-cache-item-v2`. Existing v1 items are accepted read-only and treated as policy-stage records.

**N6 detail.** I set the storage maximum equal to the services cap (2592000), not larger, for two reasons:
- The services check only runs after storage accepts the settings. A larger storage bound would refuse `Long.MaxValue` with a different message.
- `ApiSettingsSpec` and `ConfigOmissionSpec` expect the text "`<key>: must be <= 2592000 (30 days)`". Storage now emits "`<root>.<key>: must be <= 2592000 (30 days), got N`", which both tests accept. The services check is now redundant but harmless.

The expiry uses `Math.addExact` inside `Try` around `Instant.ofEpochSecond`. `claim`, `createJob` and `transition` compute it before any store call. This catches settings built without the loader and a `now` near `Instant.MAX`.

**N7 detail.** `Tables.EntityLinkCache.itemSchemaVersion` is now `entity-link-cache-item-v2`, and `EntityLinkCacheTable.LegacyV1` holds the old literal. Rules for reading and writing:
- **Reads:** any version other than v1 or v2, including a missing one, is refused as unreadable. A v1 item is read only if it holds a policy-stage decision and has no `supersedesDecisionId`. A v1 item that holds an adjudication is refused, because v1 had no supersedes rule and it may be an order-dependent winner.
- **Writes:** a v1 item is never rewritten in place. The same policy-stage decision again is `Unchanged`. An adjudication of the same pair replaces it with a v2 item using the same hash-conditioned replace as for v2 items. Anything else is a `Conflict` and the v1 item is kept.

**Literal check.** No other module, test suite, config or Terraform file uses `entity-link-cache-item-v1`. Two places matter outside my area:
- The only other occurrence is the historical record `docs/agent-runs/phase-07/agent-report.md` (human-owned). I did not edit it.
- `tests/contracts/.../storage/StorageSerializationSpec.scala:94,109` calls `decisionOf` on items built by `itemOf`. Those are v2 and still pass; nothing is needed from test-engineer.

**Tests added (each fails without its fix):**
- `JobRegistrySpec`, in both the in-memory fake and the item-store adapter: "an expiry outside the time range is InvalidRequest, never a StoreFailure". Before the fix, `Long.MaxValue` wrapped to a negative `Instant` and `claim` returned `Created`.
- `JobRegistrySettingsSpec`: "both retentions are bounded at 2592000 s (30 days) at load, naming the key". It covers 2592001 and `Long.MaxValue` for each key, and accepts exactly 2592000.
- `EntityLinkCacheTableSpec`, four tests:
  - writes are v2;
  - a v1 policy-stage item is read, and a replay is `Unchanged` and leaves it v1;
  - an adjudication replaces v1 with v2 and sets `supersedesDecisionId`;
  - a v1 item holding an adjudication, or one with `supersedesDecisionId`, an unknown version or no version, is unreadable, and a write over it is a `Conflict`.

**Batch sizes, retry policy and limits:** unchanged. No service limit was newly cited (the aws-docs MCP server did not connect this session), and no cleanup is needed.

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 11 repair loop, round 3 (N6 retention bounds and overflow-safe expiry; N7 EntityLinkCache item schema v2 with v1 read rule)
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\config\JobRegistrySettings.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\jobs\ItemStoreJobRegistry.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EntityLinkCacheTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\Tables.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\jobs\JobRegistrySpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RecordTablesSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\docs\job-registry.md (bounds column only)
COMMANDS RUN:
  sbt -batch "storage/scalafmt; storage/Test/scalafmt; storage/test"  -> success
  sbt -batch "storage/test" (run 2)  -> success
  sbt -batch "storage/test" (run 3)  -> success
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*"  -> success
  sbt -batch check  -> [success] Total time: 71 s; .claude/.last-test-run updated by markTestRun at 2026-11-13 23:27:38
TEST RESULTS:
  storage/test: 476 run, 476 succeeded, 0 failed, 66 suites, 0 aborted (identical on all three runs)
  contractTests adversarial.*: 202 run, 202 succeeded, 0 failed, 21 suites, 0 aborted
  sbt check, per project in output order: 189/189; 774/774; 774/774; 258 succeeded, 1 canceled; 476/476 (storage); 156/156; 110 succeeded, 27 canceled; 40 succeeded, 108 canceled; 0 run, 63 canceled; 519/519. 0 failed anywhere. Canceled tests are the profile-gated AWS integration tests (no profile named).
VALIDATION RESULTS: scalafmt applied before the runs; sbt check format check passed. No AWS integration suite was run (the work order names no profile).
ASSUMPTIONS: The storage retention maximum equals the services cap (2592000 s), so the existing services and adversarial assertions keep their exact message prefix. v1 EntityLinkCache items exist only as policy-stage records; v1 items holding an adjudication are refused, not migrated.
RISKS: Deployed v1 items that hold an adjudication (possible only if loaded before the supersedes rule) now read as unreadable (fail closed) until a new run reloads them. The ApiSettings 30-day check is now redundant with storage's and could be simplified by service-engineer (optional). The docs edit came after the final sbt check; it is markdown only and sbt check does not cover it.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of N6 and N7 (schema versioning and failure handling)
```

---

## Part 4: service-engineer, N5 (verbatim)

I fixed N5 inside `modules/services/**`, but the adversarial contract harness now fails, so this is BLOCKED-ON test-engineer. `services/test` passed twice (164/164). The adversarial run and `sbt check` both fail with 56 failures, all from the change below. The harness loads `api-example.conf`, which now ships the new required key as `__UNSET__`. Turning that into the opt-in would also opt in every deployment that includes the file, so the harness has to change.

**What changed**
- **New required key `scholarchain.api.jobs.registry-mode`, no default.** Values are `durable` or `in-process-local`. Read in `ApiSettings.scala` into a new `JobSettings.registryMode`, a sealed `JobRegistryMode` with an exact-token `fromWire` and `JobRegistryMode.Key`.
  - Missing: refused with the Typesafe message, prefixed with the key.
  - `__UNSET__`: refused with `scholarchain.api.jobs.registry-mode: still __UNSET__`.
  - Unknown value: refused with `scholarchain.api.jobs.registry-mode: not one of durable, in-process-local`. The value is not echoed.
- **`ApiApplication.build` fails closed** through the new `ApiApplication.registryProblems(mode, registryGiven)`:
  - `durable` without a registry: `Left("scholarchain.api.jobs.registry-mode: durable requires the shared durable job registry (ApiPorts.registry, see ApiApplication.durableRegistry); set in-process-local only for a single local process")`.
  - `in-process-local` with a registry: `Left`, because readiness would report a mode the process is not running.
  - Only `durable` with a registry, or `in-process-local` without one, starts. The second still logs a WARN that now names the key.
- **`/readyz`** now carries `jobRegistry` (`durable` or `in-process-local`). This is an additive field on `readiness-v1`; the version is not bumped, and the reference example `readiness.json` is updated.
- **`api-example.conf`** has `jobs.registry-mode = "__UNSET__"` with comments, so an unedited deployment does not start.
- **Optional retention item:** I kept the 30-day check unchanged, so the `<key>: must be <= 2592000` message contract holds.
- **Module tests:** `ApiTestSupport.configText` opts in with `in-process-local`, and `TestApi` adds `durable` ahead of the overrides when a registry is passed. The `ApiSettingsSpec` expectation now includes the mode. The new `Repair03RegistryModeSpec` has 8 tests covering every case above, including the startup refusals and the `/readyz` mode for both modes.

**What test-engineer must change**
1. `tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala`, `configText`: add a line right after the `include`:
   `scholarchain.api.jobs.registry-mode = "in-process-local"`
   This also fixes `ConfigOmissionSpec`, whose `apiBase` is `ApiKit.configText("")`.
2. Same file, class `Api`: change `load(overrides, env)` to
   `load((if (registry.isDefined) "scholarchain.api.jobs.registry-mode = \"durable\"\n" else "") + overrides, env)`
   Without this, every `new Api(registry = Some(...))` in `CrossTaskRegistrySpec` and `IdempotencyReplaySpec` is refused for passing a registry under `in-process-local`.
3. Optionally, add an adversarial case: `durable` with `registry = None` must fail to build, naming the key.

I did not edit `tests/**`, so these two edits are not verified by a run. After them, `ConfigOmissionSpec`'s `scholarchain.api` sweep will also remove, blank, and unset `jobs.registry-mode`; my code refuses all three, naming the key.

`R-ADV21-API-REGISTRY` currently passes only because the base config is already refused, so its result means nothing until the harness is fixed.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: Phase 11 repair loop, round 3, finding N5 (fail closed when no durable job registry is passed)
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\Repair03RegistryModeSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiSettings.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ApiApplication.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\resources\scholarchain\services\api-example.conf
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\readiness.json
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiTestSupport.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ApiSettingsSpec.scala
  (Files that were already modified or untracked in modules/services from earlier rounds were not touched this round.)
COMMANDS RUN:
  sbt -batch "services/scalafmtAll" "services/test"  -> success
  sbt -batch "services/test"  -> success (second run)
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*"  -> FAILED (run 3 times, same result)
  sbt -batch check  -> FAILED at contractTests / Test / test
TEST RESULTS:
  services/test run 1: 164 run, 164 succeeded, 0 failed; 20 suites completed, 0 aborted
  services/test run 2: 164 run, 164 succeeded, 0 failed (Repair03RegistryModeSpec: 8/8)
  contractTests adversarial.*: 202 run, 146 succeeded, 56 failed; 21 suites. 54 failures are "AssertionError: scholarchain.api.jobs.registry-mode: still __UNSET__" at ApiKit.load. The other 2 (R-ADV21-API base isRight, R-ADV21-API-RANGE loaded.isRight) have the same cause, through ApiKit.configText.
  sbt check: format check and compile passed. Suites before contractTests all had 0 failures (189, 164, 774, 774, 258 [1 canceled], 476, 110 [27 canceled], 40 [108 canceled], 0 [63 canceled]). contractTests: 519 run, 463 succeeded, 56 failed (the same 56). markTestRun did not run.
VALIDATION RESULTS: scalafmt check inside sbt check passed. No other validation run.
ASSUMPTIONS: Adding the field jobRegistry to readiness-v1 is additive and needs no version bump. A test-supplied InMemoryJobRegistry over a shared Store counts as "durable" for the mode check (the API cannot tell the adapter type).
RISKS: Every deployment config must now set jobs.registry-mode (intended, fail closed). Phase 12 composition must pass ApiApplication.durableRegistry with mode durable.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: test-engineer
BLOCKED-ON EVIDENCE: The fail-closed mode key is set to __UNSET__ in api-example.conf, which ApiKit includes. ApiKit.load throws "scholarchain.api.jobs.registry-mode: still __UNSET__" (54 of the 56 failures; the other 2 have the same cause). Required edits in tests/contracts/src/test/scala/scholarchain/tests/adversarial/api/ApiKit.scala: (1) in configText, add `scholarchain.api.jobs.registry-mode = "in-process-local"` after the include line; (2) in class Api, call load((if (registry.isDefined) "scholarchain.api.jobs.registry-mode = \"durable\"\n" else "") + overrides, env).
NEXT GATE: test-engineer applies the two ApiKit edits; then rerun sbt "contractTests/testOnly scholarchain.tests.adversarial.*" and sbt check; then code-reviewer re-reviews N5.
```

---

## Part 5: test-engineer rerun (verbatim)

## Summary

Phase 11 repair round 3 rerun is finished, with one result to know first: a new hostile test found a real defect in storage, and that test stays failing. Because of it, both Windows `sbt check` runs and the full `contractTests/test` run failed (exit 1), each with exactly 1 failure. `.claude/.last-test-run` was not updated. Everything else passed.

1. **N5 harness fix.** I checked both suggested `ApiKit` changes and applied them. The adversarial suites went from 56 failures to 0 failures.
2. **N5 adversarial cases.** Added in a new suite, `RegistryModeSpec`.
3. **N6, N7 and N8 checks.** Added only where the module tests did not already cover the case.
4. **Reruns.** All requested runs were done, with the counts below.

### Defect (the test stays failing)

- **D1.** Owner: `storage-engineer`. Test: `R-ADV16-V1-IDEMPOTENT: an identical adjudication that loses the supersede race is Unchanged` in `ConditionalConflictSpec`.
  - **Where:** `modules/storage/src/main/scala/scholarchain/storage/items/EntityLinkCacheTable.scala:92-105`, the `supersede` match. When the stored item is an adjudicated decision equal to the incoming one, no case matches, so it falls through to line 105, `case _ => conflict`.
  - **Input:**
    1. The key holds the pair's policy-stage decision. This fails for a legacy v1 item and for a v2 item.
    2. Writer W puts adjudication A. W's conditional create fails, and its read-back still sees the policy-stage item, so W goes into the supersede path.
    3. Before W's supersede read, another writer lands the same A (Updated).
  - **Expected:** `Unchanged`. The stored content is exactly W's content, which is what the same write returns when the writes are sequential.
  - **Actual:** `Conflict(... "stored content sha256:e80b5793... differs from new content sha256:af648f81...")`, for both the v1 base and the v2 base.
  - **Impact:** the outcome depends on timing. A concurrent or retried identical adjudicated load is reported as a conflict, which a loader records as a failed load. The stored item stays correct, and nothing is overwritten.
  - **How it was found:** it first showed up intermittently in a concurrent race test (failed once in 2 full runs). It is now reproduced deterministically by a store hook that injects the winner's item between W's two reads.
  - **Note on the race tests:** I restructured my own two new race tests so they assert only what must hold under every interleaving. The identical-loser expectation has not been dropped; the deterministic `R-ADV16-V1-IDEMPOTENT` test asserts it.

### Changes
- **ApiKit:** `configText` now sets `scholarchain.api.jobs.registry-mode = "in-process-local"` right after the include. `Api` puts `registry-mode = "durable"` in front of the overrides when a registry is given, so an explicit override in a test still wins.
- **R-ADV21-API-REGISTRY** now really tests each job-registry key:
  - It first asserts the base config loads. Without that, the sweep passed vacuously.
  - A new test requires every edit to be refused only with errors that start with `scholarchain.storage-loader.job-registry.`.
- **N5 (`RegistryModeSpec`, new, 8 tests):**
  - `durable` with no registry refuses to build, naming the key. `in-process-local` with a registry also refuses.
  - Exactly the two matching combinations start and serve.
  - 20 bad values are refused naming the key, and none is echoed back: missing, blank, whitespace, tab, `__UNSET__` (bare and padded), case variants, near misses, Unicode lookalikes, a zero-width character, a canary string, and number, boolean, list and object values.
  - The shipped example on its own (with `__UNSET__`) never loads.
  - `/readyz` reports `in-process-local` for local runs, `durable` on both of two tasks sharing one registry, and still reports the mode when NOT_READY.
- **N6 (`RegistryExpirySpec`, new, 6 tests):**
  - Storage's loader, run on the section the services example ships, refuses 12 bad retention values for each key, naming the key. These include Long.MaxValue, values past the Long range, negatives, decimals and hex. The exact bound loads, and its expiry is now plus 30 days.
  - With overflowing settings, a transition of a job that another task created returns InvalidRequest, and the store is unchanged.
  - Near `Instant.MAX`, claim and createJob return InvalidRequest even with in-bounds settings.
  - Through a durable API, keyed SYNC, unkeyed SYNC and unkeyed ASYNC requests each get a typed 500 INTERNAL with a trace ID and no leaked detail, and the workflow runs 0 times.
- **N8 (`LlmMalformedOutputSpec`, +3 tests):**
  - A base decision made under another run by the production `DecisionEngine` is refused, even when the cache already holds a valid accept. There are 0 model calls and 0 cache reads or writes.
  - A foreign-run decision outside the band still refuses the whole run.
  - Run IDs that differ only in case, whitespace or a zero-width character count as another run.
- **N7 (`ConditionalConflictSpec`, +5 tests):** races over a v1 item, a tampered v1 item that is never superseded, `candidates` failing closed on an unreadable v1 item, and D1.

## COVERAGE (final, by adversarial category)
| Cat | Requirement | Suites (tests passed / failed) |
|---|---|---|
| 1 | Truncated or malformed DBLP XML | TruncatedDblpXmlSpec (9/0) |
| 2 | Unicode normalization and lookalike characters | ErUnicodeConfusableSpec (11/0) |
| 3 | Duplicate or conflicting DOIs | DuplicateConflictingDoiSpec (10/0) |
| 4 | Common names, reordered authors | CommonNameReorderedAuthorSpec (10/0) |
| 5 | Large blocking groups | BoundedBlockingSpec (5/0) |
| 6 | Unresolved or conflicting edge endpoints | UnresolvedConflictingEndpointSpec (12/0); ConflictEndpointGraphSpec (5/0, WSL) |
| 7 | Empty or disconnected graphs | EmptyDisconnectedGraphSpec (3/0), EmptyPairInputPipelineSpec (4/0), both WSL |
| 8 | Known graphs: bridge, degree, k-core, paths | BridgeMeasureKnownGraphSpec 4/0, DegreeHostilePairsSpec 3/0, KCoreKnownGraphSpec 4/0, PathTiesEvidenceSpec 4/0 (all WSL) |
| 9 | Large-team pair expansion | LargeTeamPairExpansionSpec (5/0); CommonNameReorderedAuthorSpec |
| 10 | Missing metadata | MissingMetadataSpec (16/0) |
| 11 | Duplicate vector keys | VectorFailureSpec (shared with 17) |
| 12 | Prompt injection in chunks | ChunkInjectionSpec (5/0) |
| 13 | Malformed LLM output, fabricated IDs, N8 run mismatch | LlmMalformedOutputSpec (13/0) |
| 14 | Unsupported answer claims | UnsupportedClaimSpec (13/0) |
| 15 | Neptune timeout | NeptuneTimeoutSpec (9/0) |
| 16 | DynamoDB conditional conflicts, N7 | ConditionalConflictSpec (10/1, D1) |
| 17 | S3 Vectors failures | VectorFailureSpec (6/0) |
| 18 | Replayed workflow and idempotency | IdempotencyReplaySpec 13/0, WorkflowReplaySpec 4/0, CrossTaskRegistrySpec (shared with 19) |
| 19 | Auth, downstream timeouts, registry failures, N6 | AuthAndMalformedSpec 17/0, DownstreamTimeoutSpec 9/0, CrossTaskRegistrySpec 9/0, RegistryExpirySpec 6/0 |
| 20 | Log redaction | LogRedactionSpec (7/0) |
| 21 | Config omissions, N5 | ConfigOmissionSpec 17/0, RegistryModeSpec 8/0 |

## RESIDUAL RISKS
- D1 is open until `storage-engineer` fixes it, and `sbt check` stays red until then.
- The race tests cover the interleavings that actually occurred; the deterministic hook covers only the one interleaving behind D1.
- `/readyz` passes `QueryWorkflow.ready()` reason strings through unchanged. My test used a fixed code, so a free-text reason from a workflow is not tested.
- In the Windows `sbt check` output, the module test totals are interleaved, so I could not tie 189, 164, 258 and 476 to specific modules. Hadoop (27+110), Spark (108+40) and spark-fixtures (63) are cancelled on Windows and were run for real in WSL.
- N1 and N2 (`scripts/cleanup.sh`) are not testable here.

```text
STATUS: BLOCKED-ON
OWNER: test-engineer
WORK ORDER: Phase 11 repair loop, round 3, test-engineer rerun
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\config\RegistryModeSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\RegistryExpirySpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\api\ApiKit.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\config\ConfigOmissionSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\llm\LlmMalformedOutputSpec.scala
  C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\dynamodb\ConditionalConflictSpec.scala
COMMANDS RUN:
  sbt -batch "contractTests/Test/scalafmt" "contractTests/testOnly scholarchain.tests.adversarial.*" (three runs; last one is final)
  sbt -batch "contractTests/test" (two runs)
  bash scripts/wsl-sync.sh (rc=0, 33 files transferred)
  WSL: sbt -batch "sparkFixtureTests/test"; sbt -batch "sparkAnalytics/test"; sbt -batch "hadoop/test"
  Windows: sbt -batch check (twice)
TEST RESULTS (passed/failed/skipped-or-cancelled):
  adversarial testOnly, final run: 224/1/0 across 23 suites; only failure ConditionalConflictSpec R-ADV16-V1-IDEMPOTENT (storage-engineer).
    First run (before the deterministic D1 test existed): 224/0/0. ConditionalConflictSpec is 10/1 in the final run; every other suite as in the coverage table.
  contractTests/test: run 1 540/1/0 (49 suites; the R-ADV16-V1 race test failed intermittently, which is D1, before the restructure); run 2 541/1/0 (R-ADV16-V1-IDEMPOTENT, D1)
  WSL sparkFixtureTests/test: 63/0/0, 13 suites, [success] 316 s
  WSL sparkAnalytics/test: 148/0/0, 15 suites, [success] 527 s
  WSL hadoop/test: 137/0/0, 15 suites, [success] 75 s
  Windows sbt check run 1: exit 1. Format check passed. Module summaries 189/0/0, 774/0/0, 164/0/0, 774/0/0, 258/0/1, 476/0/0, 110/0/27 (hadoop), 40/0/108 (spark), 0/0/63 (spark-fixtures), contractTests 541/1/0
  Windows sbt check run 2: exit 1, identical counts; same single failure (D1, storage-engineer)
VALIDATION RESULTS: I wrote files only under tests/**. git status -- ':!tests' shows 100 entries, which are other agents' pending round-3 changes; I made no production edits. markTestRun was not reached.
ASSUMPTIONS: An identical adjudicated write must be Unchanged whatever the interleaving, consistent with sequential replay and the R-ADV16-RACE identical-writer contract. Typed 500 INTERNAL is the services' documented mapping of a registry InvalidRequest (RegistryJobs.internal).
RISKS: D1 is open; sbt check stays red until it is fixed. Other risks are listed in Residual risks.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: storage-engineer
BLOCKED-ON EVIDENCE: EntityLinkCacheTable.scala:92-105. Test R-ADV16-V1-IDEMPOTENT fails for the v1 base and the v2 base with Conflict(... "stored content sha256:e80b5793... differs from new content sha256:af648f81..."), expected Unchanged; reproduced in 2 of 2 sbt check runs.
NEXT GATE: storage-engineer fixes D1 with a module feature test; then test-engineer reruns the adversarial suites, contractTests, and sbt check.
```
