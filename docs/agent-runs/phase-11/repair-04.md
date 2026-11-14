# Phase 11 repair 04: the EntityLinkCache supersede race, then the second re-review

- **Finding:** D-R3-1 [minor], exposed by the test-engineer rerun at the end of `repair-03.md` (R-ADV16-V1-IDEMPOTENT). In `EntityLinkCacheTable.supersede`, an identical adjudication that loses the supersede race fell through to `case _ => conflict` and was reported as a Conflict instead of Unchanged (`EntityLinkCacheTable.scala:92-105`). The stored item stayed correct. Owner: storage-engineer.
- **Owners and order:** storage-engineer, then code-reviewer reread the complete diff with a focus on rounds 3 and 4.

## Rerun evidence

| Step | Owner | Result |
|---|---|---|
| Before the repair | (end of repair 03) | contractTests 541 passed, 1 failed (R-ADV16-V1-IDEMPOTENT, v1 and v2 bases) |
| D-R3-1: `supersede` rewritten as a bounded loop that re-reads each round (bound = retry max-attempts) | storage-engineer | storage 480/0 on three runs. Two new tests failed with the old `supersede` body restored (15 passed, 2 failed). Adversarial 225/0; contractTests 542/0. `sbt check` exit 0, marker updated by markTestRun |
| Re-review after rounds 3 and 4 | code-reviewer | VERDICT: REQUEST_CHANGES with no critical or major finding. R8, N1 to N8 and the race fix CLOSED. New minor F1 (infra-engineer) and F2 (test-engineer), handled in `repair-05.md`. F3 (additive `jobRegistry` field in readiness-v1) left to the human, handled in `repair-06.md` |

The reports follow, verbatim and in the order they were delivered. The orchestrator assembled this file and changed nothing inside the reports.

---

## Repair: storage-engineer, D-R3-1 (verbatim)

I fixed the false Conflict in the EntityLinkCache supersede path. Every gate command passed, and R-ADV16-V1-IDEMPOTENT now passes for both the v1 and v2 base items.

**What was wrong.** In `EntityLinkCacheTable.supersede`, the item it read was only checked against a list of special cases. If the key already held an intact adjudication identical to the incoming one, no case matched. It fell through to `case _ => conflict` and returned the stale Conflict from the create step.

**The fix** (`EntityLinkCacheTable.scala`, `supersede`) is now a bounded tail-recursive loop. Each round does a fresh strongly consistent read and decides against that read:
- **Stored content identical to the new item** (hash intact, recomputed hash equals the new hash, item decodes): Unchanged. This is the reported case.
- **Same policy-stage decision held as an intact v1 item**: Unchanged, as before.
- **Intact policy-stage item and the new decision is an adjudication**: replace, conditioned on the hash just read. If that condition fails, the next round re-reads and decides again. A matching adjudication is then Unchanged, a different one is a Conflict, and an item that is still policy-stage gets another conditioned replace.
- **Intact adjudication that supersedes the incoming policy-stage decision**: Unchanged, as before.
- **Anything else**: a Conflict built from the item just read, not the stale one. It says whether the item is corrupt (hash mismatch), unreadable, or holds different content. The stored item is kept.

**Bound.** The number of rounds is capped at the configured retry `max-attempts` (3 in the test settings). To expose it I added one getter, `ConditionalItemWriter.maxAttempts`. Running out of rounds returns a Conflict whose detail says the stored item changed in each of the N rounds. Nothing is ever overwritten without the hash condition.

**Rest of put/supersede checked for the same kind of gap:**
- `replace` already re-reads and compares when its condition fails, so an identical item there is Unchanged.
- An item that vanishes between reads still returns the create's Conflict. This only happens if the item is deleted, which the table never does (no TTL, no deletes).
- I found no other read-then-act steps in `put`.

**New module tests** (`EntityLinkCacheTableSpec`, using a local `HookedStore` wrapper that injects items at fixed points; each covers both v1 and v2 bases where relevant):
1. The same adjudication lands between the two reads: Unchanged, the winner is kept, no replace attempted. **Fails without the fix.**
2. A different adjudication lands between the two reads: Conflict, the other item is kept, no replace attempted.
3. An adjudication lands just before the replace: Unchanged if it is the same, Conflict if it differs.
4. The policy-stage item changes before every replace: exactly `max-attempts` replaces, then a Conflict, and the last writer's item is kept. **Fails without the fix**, because the old code made one attempt.

I confirmed the two "fails without the fix" results by temporarily putting the old `supersede` body back and running the spec (15 passed, 2 failed), then restoring the fix byte for byte (`cmp` matched).

**Possible concern for review:** two of the new tests (2 and 3) already passed on the old code. They guard against regressions and are not proof of this fix. The proof is tests 1 and 4.

STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 11 repair loop, round 4. Fix the false Conflict for an identical adjudication that loses the supersede race (EntityLinkCacheTable.scala:92-105; contract test R-ADV16-V1-IDEMPOTENT). Only modules/storage/** changed; tests/** not edited.
FILES CREATED: none
FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\EntityLinkCacheTable.scala (supersede rewritten as a bounded loop that re-reads each round; class doc updated)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\ConditionalItemWriter.scala (added `def maxAttempts: Int = retrier.policy.maxAttempts`)
- C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RecordTablesSpec.scala (HookedStore, Hooked, winnerItem helpers and 4 "supersede race" tests in EntityLinkCacheTableSpec)
COMMANDS RUN:
- sbt fmt "storage/testOnly scholarchain.storage.items.EntityLinkCacheTableSpec": 17/17 passed
- Same spec with the old supersede body temporarily restored: succeeded 15, failed 2 (both "fails without the fix" tests); fix restored and verified with cmp
- sbt "storage/test" x3: each run 480 tests, 66 suites, succeeded 480, failed 0, canceled 0
- sbt "contractTests/testOnly scholarchain.tests.adversarial.*": 225 tests, 23 suites, succeeded 225, failed 0
- sbt "contractTests/test": 542 tests, 49 suites, succeeded 542, failed 0
- sbt "contractTests/testOnly *ConditionalConflictSpec": 11/11 passed, including R-ADV16-V1-IDEMPOTENT
- sbt check: [success] (Total time 68 s). Per-suite counts observed: 774/774, 189/189, 164/164, 258 succeeded (1 canceled), 480/480, 110 succeeded (27 canceled), 40 succeeded (108 canceled), 0 run (63 canceled), 542/542. 0 failed anywhere. .claude/.last-test-run updated at 2026-11-14 00:21:39 by markTestRun.
TEST RESULTS: all passed. No failures in any gate command.
VALIDATION RESULTS: scalafmt check passed inside sbt check. R-ADV16-V1-IDEMPOTENT passes for v1 and v2 bases.
ASSUMPTIONS:
- The canceled tests in sbt check are the existing ones that run only behind a profile or environment flag. This change did not alter them.
- The configured retry max-attempts is the right bound for supersede rounds (no new configuration key added).
- Items under this table are never deleted (no TTL, no delete path), so a vanished item keeps returning the create's Conflict.
RISKS:
- Low. A Conflict from the supersede path now describes the item just read, not the item seen by the create step.
- When the condition keeps failing, there are up to max-attempts extra GetItem and PutItem calls per put. This only happens under contention.
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the supersede failure handling and round bound; test-engineer re-run of the R-ADV16 suite.

---

## Re-review: code-reviewer (verbatim)

Phase 11 repair loop, step 5 re-review (after repair rounds 3 and 4)

No critical or major finding remains, and every claimed repair checks out. Two minor findings can still be fixed by their owners, so by the work order's rule the verdict is REQUEST_CHANGES. A third minor finding is for the human to decide.

Limit: I have no shell, so I could not run `git diff` against a3c4e62. I reread every file the claimed repairs name, in full or in the relevant ranges, against the current tree. I did not re-read the serving-tables Terraform files listed in git status, because no round-3/4 repair touches them.

Finding status:
- **R8: CLOSED.** The generated section no longer claims any bound or any "graph merges only ACCEPTED" rule (EvaluationReport.scala:599-627; er-v1-evaluation.md:41-48). What is left is that cluster-level evaluation is out of scope, which is a human scope decision and not a defect.
- **N1/N2: CLOSED** as far as reading can check, with one new minor finding (F1). The vector bucket and every vector index named for deletion are refused when their tags cannot be read, when they carry a marker tag, or when they break VECTOR_TAG_POLICY. Refusals are cleanup.sh:503-534 and 883-923, and the policy key is validated at 286-290. The jq filters are correct: `as $t` keeps `.` as the tags array, so `length` in the untagged-only rule counts tags, and `add // {}` handles no tags. Multipart aborts use one JSON request file per upload with `--cli-input-json` (1043-1062). NoSuchUpload is recorded as a mismatch. VERIFY re-lists uploads under each named prefix, adds anything left, and exits 1 (1129-1157). Not machine-checked; `bash -n` and shellcheck were not run.
- **N3/N4: CLOSED.** The committed treatment section equals `treatmentSection(8)`, and EvaluateGoldSetSpec.scala:412-424 enforces it. The correction history now sits below `---` (er-v1-evaluation.md:353-378). N4 is only partly reproducible, as the work order says: the er-v1 run inputs are not on disk.
- **N5: CLOSED.** `registry-mode` is required, with no fallback when it is missing (ApiSettings.scala:367-378; the `getOrElse` only applies after an error is already recorded). `registryProblems` refuses both mismatched combinations (ApiApplication.scala:236-247). api-example.conf:57 ships `__UNSET__`. R-ADV21-API-REGISTRY now asserts the base config loads (ConfigOmissionSpec.scala:182-183), so its sweep no longer passes vacuously.
- **N6: CLOSED.** Both retentions are capped at 2592000 at load (JobRegistrySettings.scala:121-128). All three expiry sites go through the `Math.addExact` guard, which returns InvalidRequest instead of throwing (ItemStoreJobRegistry.scala:79, 182, 237, 351-358). No `plusSeconds` remains.
- **N7: CLOSED.** Only v2 items are written (Tables.scala:117). A v1 item is decoded only when it holds a policy-stage decision with no `supersedesDecisionId` (EntityLinkCacheTable.scala:308-316). A v1 item is never rewritten in place (line 141), and an adjudication replaces it only through the hash-conditioned replace.
- **N8: CLOSED.** `sameRun` runs before band selection, any model call, and any cache access (Adjudicator.scala:193-202, 221). It is covered by AdjudicatorSpec.scala:808-852 and LlmMalformedOutputSpec.scala:233-343.
- **Round-4 race fix: CLOSED.** Each round re-reads the item and compares it with the new content first (EntityLinkCacheTable.scala:107-164). Rounds are bounded by `ConditionalItemWriter.maxAttempts` (line 102; ConditionalItemWriter.scala:243). A conflict is built from the item just read (lines 104-105). A failed replace condition leads to a re-read. A lost-response retry resolves to Unchanged through `replace`'s compare. Reading the code, an identical adjudication that loses the race now ends Unchanged under every interleaving.
- **R6:** still an accepted residual, unchanged.

The `/readyz` `jobRegistry` field (F3) is additive drift. uPickle `macroRW` readers ignore unknown keys, and no script or Terraform parses `/readyz` (grep). The only new behavior is that a reader built with the new `ReadinessView` fails on an old body; only tests do that.

Test check: the restructured race tests (F2) are weaker than they need to be. They are not invalid, and R-ADV16-V1-IDEMPOTENT deterministically covers the main interleaving.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 11 repair loop, step 5 re-review (after repair rounds 3 and 4)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [minor] F1 C:\Users\majee\scholarchain-cloud\scripts\cleanup.sh:681-693 - failing input: an s3vectors list-indexes response that lacks the (UNVERIFIED) .indexes field, for example a CLI or API version that names it differently, while the bucket still holds indexes. `.nextToken // empty` is empty, so vb_list_state=complete. `.indexes[]?` gives n_listed=0 and no unconfigured indexes, and every idx_state becomes absent. The plan then shows --delete-vector-bucket as ok=1, each named index is skipped as "absent", and the post-inventory VERIFY reports the indexes absent and the run COMPLETE. - impact: fails open, unlike the header's "fails closed" claim and unlike read_vector_tags, which errors on a missing .tags. The script tries to delete a bucket that still holds indexes. AWS probably rejects deleting a non-empty vector bucket (UNVERIFIED), so data loss is unlikely, but the dry run and VERIFY misreport. Fix: treat a response without an array `.indexes` (and any entry without a string indexName) as vb_list_state=error. - owner: infra-engineer
  - [minor] F2 C:\Users\majee\scholarchain-cloud\tests\contracts\src\test\scala\scholarchain\tests\adversarial\dynamodb\ConditionalConflictSpec.scala:217-221 and 240-244 - failing input: a regression where an identical losing adjudication returns Conflict or Rejected-free non-Unchanged in the interleaving where the winner lands between W's supersede read and W's conditional replace (the path through ConditionalItemWriter.replace's compare). Neither race test asserts the outcome of the winner's identical twins, and R-ADV16-V1-IDEMPOTENT pins only the interleaving where the winner lands between the create read-back and the supersede read. - impact: a test that would pass on broken code for that interleaving. The comment "(under a race it depends on the interleaving)" no longer holds after round 4: reading EntityLinkCacheTable.scala:107-164 with ConditionalItemWriter.scala:203-237, every identical loser is Unchanged deterministically. Restore `forall Unchanged` for the twins in both race tests, or add a second deterministic interleaving. - owner: test-engineer
  - [minor] F3 C:\Users\majee\scholarchain-cloud\modules\services\src\main\scala\scholarchain\services\api\ops\Readiness.scala:146-152 - failing input: a client that decodes `/readyz` with the readiness-v1 shape it had before Phase 11 and requires an exact field set, or the new ReadinessView decoding an older body without jobRegistry. - impact: an additive field inside readiness-v1 with no schema-version bump. No repository consumer breaks (grep: no script, Terraform, or smoke test parses /readyz; uPickle ignores unknown keys). Human decision: accept the additive drift or require readiness-v2. - owner: service-engineer (human decides)
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). Relied on the orchestrator's reported `sbt check` [success] at 2026-11-14 00:21:39 and the WSL round-3 runs; I did not observe them.
VALIDATION RESULTS: R8 CLOSED; N1 CLOSED (with new minor F1); N2 CLOSED; N3 CLOSED; N4 CLOSED (partly reproducible, inputs absent, disclosed in the analyst notes); N5 CLOSED (F3 is for the human); N6 CLOSED; N7 CLOSED; N8 CLOSED; round-4 supersede race fix CLOSED; R6 accepted residual unchanged. No ownership violation seen: each repaired path is in its claimed owner's section 2 globs. No contract drift beyond F3.
ASSUMPTIONS: Could not reconstruct the diff (no shell or git). I reviewed the current contents of the files the claimed repairs name and did not re-review unchanged items from earlier rounds. S3 Vectors CLI response shapes are UNVERIFIED, as the script header says. I could not see the pre-round-4 supersede code, so I make no claim about whether R-ADV16-V1-IDEMPOTENT fails on it.
RISKS: cleanup.sh is still not machine-checked (bash -n blocked by the hook; jq and shellcheck absent). Its s3vectors calls (list-tags-for-resource, list-indexes fields) are UNVERIFIED until a human dry run with the evidence aws/*.err files reviewed.
MANUAL ACTION REQUIRED: Human: decide F3 (accept additive jobRegistry in readiness-v1, or require a version bump). Human: run `bash -n scripts/cleanup.sh` and shellcheck in WSL, then a dry run, before any --execute.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Route F1 to infra-engineer and F2 to test-engineer (both minor), then `sbt check`. Re-review can be limited to cleanup.sh:675-704 and ConditionalConflictSpec.scala:208-290. After that, the Phase 11 human gate with the F3 decision recorded.
```
