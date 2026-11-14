# Phase 11 repair 06: readiness-v2, then the final re-review

- **Finding:** F3 [minor], code-reviewer re-review in `repair-04.md`, left to the human in `repair-05.md`. The `jobRegistry` field added to the `/readyz` body in repair round 3 (N5) went into `readiness-v1` with no version bump. Owner: service-engineer.
- **Human decision:** require `readiness-v2`. The `jobRegistry` field is a real shape change to an already-shipped, already-reviewed contract, so it gets a version bump like every other shipped contract change in this phase.
- **Other human decisions made at the same time** (no agent work needed): accept er-v2 with its evaluation bias recorded as a known limitation; keep point-in-time recovery off on the job registry table; record the five AWS integration suites as not run for Phase 11.
- **Owners and order:** service-engineer, then code-reviewer reread the change. The reviewer has no shell, so the orchestrator then checked which files changed after the round 5 re-review.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (end of repair 05) | `sbt check` exit 0; adversarial 226/0; contractTests 543/0 |
| F3: `ReadinessService.Schema = "readiness-v2"`, `RetiredSchemas = Vector("readiness-v1")`, example and doc comments updated, new contract-example test | service-engineer | services 165/0, twice. Adversarial 226/0. First `sbt check` failed only on the format check of `Readiness.scala` (a doc-comment wrap), fixed with scalafmt. Final `sbt check` exit 0, marker updated by markTestRun: services 165, core 774 (twice), entity-resolution 189, rag 258 (1 canceled), storage 480, hadoop 110 (27 canceled), spark 40 (108 canceled), spark-fixtures 0 (63 canceled), contractTests 543; 0 failed in every suite |
| Re-review of the F3 change | code-reviewer | VERDICT: APPROVE, no findings. The bump is complete: no `readiness-v1` literal is emitted or asserted outside the retired marker, negative assertions and the historical Phase 10 record. The new test fails if `Schema` is still v1 |
| Diff check the reviewer could not run | orchestrator | Files under `modules`, `tests`, `infra`, `scripts`, `prompts`, `project`, `build.sbt`, `docs` and `README.md` modified after the round 5 re-review: exactly `Readiness.scala`, `Routes.scala`, `examples/readiness.json`, `ContractExamplesSpec.scala` and `OpsApiSpec.scala`, all in `modules/services`. `git status` lists 105 changed or untracked paths, excluding build output |

One `readiness-v1` reference remains, in `docs/agent-runs/phase-10/agent-report.md:653`. It is the human-owned record of what shipped in Phase 10 and was left unchanged.

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Repair: service-engineer, F3 (verbatim)

The `/readyz` schema is now `readiness-v2` and the full gate passed (`sbt check` exit 0). Only one `readiness-v1` reference remains outside `modules/services`, in a human-owned file I did not edit. I listed it under BLOCKED-ON below.

**What changed**
- `ReadinessService.Schema` is now `"readiness-v2"`. The v2 body shape is unchanged: `schemaVersion`, `status`, `checks[]`, `executor`, and `jobRegistry` (`durable` or `in-process-local`).
- I added `ReadinessService.RetiredSchemas = Vector("readiness-v1")` to record that v1 is retired.
- The doc comments on `ReadinessView`, `ReadinessService` and `OpsRoutes` now name v2 and say v1 is retired.
- The reference example `readiness.json` now carries `"schemaVersion": "readiness-v2"`.
- `OpsApiSpec` (line 62) now expects `readiness-v2`.

**How v1 is handled**
- The server only ever emits v2.
- Nothing in `modules/services` decodes `/readyz` bodies; only tests do.
- The `ReadinessView` codec (upickle `macroRW`) does not check `schemaVersion`. A v1 body would only fail to decode because `jobRegistry` is missing, not because of its version. So no services reader accepts v1, and any reader must compare `schemaVersion` with `ReadinessService.Schema` itself. This is written in the `ReadinessService` doc comment.

**New test** (in `ContractExamplesSpec`): "readyz emits readiness-v2 (with jobRegistry) and the v2 example decodes and round-trips". It checks:
- `Schema == "readiness-v2"` and the retired list is `["readiness-v1"]`.
- The example decodes with `schemaVersion` v2 and `jobRegistry` `durable`.
- Writing and re-reading the example gives back the same model and the same JSON.
- The live `/readyz` returns v2, a `jobRegistry` value from the closed set, and no `readiness-v1` text.

It fails without the bump because it compares against the exact literal. The existing "every JSON response type has a reference example" test also pins the example to `ReadinessService.Schema`.

**Gate order:** I ran `services/test` twice and the adversarial suite, all passing. The first `sbt check` then failed `scalafmtCheck` on `Readiness.scala`. I ran `services/scalafmt`, which only rewrapped the new doc comment, then reran `sbt check`, which passed and ran the 165 services tests again after that change.

```text
STATUS: BLOCKED-ON
OWNER: service-engineer
WORK ORDER: Phase 11 repair loop, round 6 (finding F3, human decision: require readiness-v2)
FILES CREATED: none
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\routes\Routes.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\resources\scholarchain\services\api\examples\readiness.json
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\OpsApiSpec.scala
  C:\Users\majee\scholarchain-cloud\modules\services\src\test\scala\scholarchain\services\api\ContractExamplesSpec.scala
COMMANDS RUN:
  Repo-wide grep for "readiness-v\d"
  sbt -batch "services/test"  (run 1) -> success
  sbt -batch "services/test"  (run 2) -> success
  sbt -batch "contractTests/testOnly scholarchain.tests.adversarial.*" -> success
  sbt -batch check -> failed: scalafmtCheck, Readiness.scala not formatted
  sbt -batch "services/scalafmt" "services/Test/scalafmt" -> reformatted 1 file (comment wrap only)
  sbt -batch check -> exit 0, "all check steps passed; updated .claude/.last-test-run"
TEST RESULTS:
  services/test run 1: 165 run, 165 succeeded, 0 failed, 0 canceled, 20 suites
  services/test run 2: 165 run, 165 succeeded, 0 failed, 0 canceled, 20 suites
  adversarial: 226 run, 226 succeeded, 0 failed, 23 suites
  sbt check (final), per suite in log order (succeeded / failed / canceled):
    165/0/0, 774/0/0, 189/0/0, 774/0/0, 258/0/1, 480/0/0, 110/0/27, 40/0/108, 0/0/63, 543/0/0
    RequiresAws-tagged tests excluded and not counted (6 source files reference the tag)
VALIDATION RESULTS: scalafmt check passes after reformat; sbt check exit 0; marker updated by markTestRun only.
ASSUMPTIONS: v1 is retired outright, with no dual emission or negotiation, as the human decision requires. The v2 shape is exactly the round-3 shape.
RISKS: External readers of /readyz (probes, smoke scripts) that compare schemaVersion with "readiness-v1" would now fail. The grep found none in scripts/**, infra/** or tests/**. ECS and ALB health checks normally use the status code only.
MANUAL ACTION REQUIRED: The human decides whether to annotate the historical Phase 10 report line below. It records what shipped in Phase 10, so leaving it unchanged is likely correct.
BLOCKED-ON OWNER: human (docs/agent-runs/** is human-owned per docs/agents.md section 3)
BLOCKED-ON EVIDENCE: C:\Users\majee\scholarchain-cloud\docs\agent-runs\phase-10\agent-report.md:653 ("| GET | `/readyz` | none | Readiness. 200 READY or 503 NOT_READY with a `readiness-v1` body. |"). No other hits outside modules/services (none in tests/**, scripts/**, infra/** or other docs/**).
NEXT GATE: code-reviewer re-review of F3 (APPROVE or REQUEST_CHANGES)
```

---

## Re-review: code-reviewer (verbatim)

I'm approving the readiness-v2 bump. The one check I couldn't do is confirm that nothing else in the uncommitted diff changed since my round-5 APPROVE. I have no shell, so I can't run `git diff`, and Glob can't list recently changed files. That check is still open and needs you (details under ASSUMPTIONS).

**Is the bump complete?** Yes. A repo-wide grep for `readiness-v[0-9]` finds the literal only in these places:
- `modules/services/src/main/scala/scholarchain/services/api/ops/Readiness.scala:141,242,247-248`: `val Schema = "readiness-v2"` and `RetiredSchemas = Vector("readiness-v1")`, plus doc comments that call v1 retired.
- `modules/services/src/main/scala/scholarchain/services/api/routes/Routes.scala:120-121`: the OpsRoutes doc names readiness-v2 and says v1 is never emitted.
- `modules/services/src/test/resources/scholarchain/services/api/examples/readiness.json:2`: readiness-v2, with `jobRegistry` set to "durable".
- `OpsApiSpec.scala:62` expects readiness-v2.
- `ContractExamplesSpec.scala:118-132`, the new test. Its only "readiness-v1" uses check that v1 is retired and is not in the live body.
- `docs/agent-runs/phase-10/agent-report.md:653`, the human-owned historical record, correctly left alone.

There are no v1 or v2 literals in `scripts/**`, `infra/**` or `releases/**`, and no readiness or readyz smoke checks there at all. The `tests/**` suites that call `/readyz` (`RegistryModeSpec`, `AuthAndMalformedSpec`, `DownstreamTimeoutSpec`, `LogRedactionSpec`) don't assert a schema literal, so nothing in them is stale.

**Does the new test fail without the bump?** Yes. If `Schema` were still readiness-v1, these checks would fail:
- line 119 checks `Schema == "readiness-v2"`;
- line 130 checks the live `/readyz` body's `schemaVersion` is readiness-v2;
- line 132 checks the live body doesn't contain "readiness-v1".

If only the example file went back to v1, line 123 would fail, and the existing "every JSON response type has a reference example" test (lines 136-154) would also fail, because it compares each example's `schemaVersion` with `ops.ReadinessService.Schema`. The round-trip check at lines 125-127 also confirms the example's field structure matches the v2 codec exactly.

**Any behavior change beyond the literal?** No. `ReadinessService.readiness()` (lines 195-234) still builds the view from `ReadinessService.Schema`, and the probe, circuit, executor and `registryMode` logic is unchanged. `ReadinessView` keeps the same five fields. The only other code addition is the inert `RetiredSchemas` constant.

**Any weakened test?** No. The existing shape test (lines 96-116) is intact. `OpsApiSpec:62` still asserts status READY together with the new schema. The new test only adds assertions.

**Accepted risk (documented, not a finding):** the `ReadinessView` codec doesn't check `schemaVersion`, so it would decode a v1 body that has a `jobRegistry` field. The comment at `Readiness.scala:242-245` documents this, and nothing in services decodes `/readyz`.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 11 repair loop, step 5 re-review after repair round 6 (F3 -> readiness-v2, human decision)
VERDICT: APPROVE
FINDINGS:
  - none
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer); the reported results (services 165/0 twice, adversarial 226/0, sbt check exit 0) are not independently observed
VALIDATION RESULTS: repo-wide grep shows readiness-v2 emitted and asserted consistently; readiness-v1 appears only as the retired marker in Readiness.scala:248, the negative assertions in ContractExamplesSpec.scala:120,132, doc comments, and the historical docs/agent-runs/phase-10/agent-report.md:653. No /readyz literals in scripts/**, infra/** or releases/**. The new test would fail if Schema were readiness-v1 (lines 119, 130, 132); the existing example test (lines 146-153) ties the example to Schema.
ASSUMPTIONS: I could not verify that nothing else changed since round 5. I have no shell for git diff, and Glob sorts by modification time but is capped at 100 results from the oldest, so it can't show the newest files. The service-engineer's claim that only modules/services files changed is unverified here.
RISKS: The ReadinessView codec does not check schemaVersion, so a v1 body that carries jobRegistry would decode silently. This is documented at Readiness.scala:242-245 and no in-repo reader exists. Accepted as designed.
MANUAL ACTION REQUIRED: Orchestrator or human: compare `git diff --stat` against the round-5 snapshot and confirm the only new changes are Readiness.scala, Routes.scala, examples/readiness.json, OpsApiSpec.scala and ContractExamplesSpec.scala. If anything else changed, send it back to me for review.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human gate for Phase 11 (after the diff-stat confirmation above)
```
