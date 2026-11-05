# Phase 3 (domain half): repair 02, domain-engineer reports

## Report after the revised order (BLOCKED-ON)

Source: session `326a176c-252c-4547-8adf-383953baa496`, tool use `toolu_01F6B6CK9QaUAXeEgnnhzC6h`, 2026-11-05.

I'm stopping here. Another edit was denied, and this one was an in-scope revert of my own m4 code in StableIds.scala. The revised order says not to work around a block, so I haven't retried it any other way and I'm returning BLOCKED-ON. The tree is half-finished and the tests don't compile; details below.

**Cause of the three denied edits:** all three returned only the generic permission message ("Permission for this tool use was denied…"), with no hook output. That looks like a permission prompt being rejected rather than `guard-ownership.sh` blocking. I didn't read `guard-ownership.sh`, so I can't rule it out completely. The denied edits were:
1. Fixtures.scala: rewriting `communityEvidence` and `pathEvidence` and adding the two SOURCE_RECORD fixtures.
2. Fixtures.scala: the same `communityEvidence` change on its own.
3. StableIds.scala: removing `graphNodeNamespaces` and `pathError` (the m4 revert).

**Reverted (out of scope, my own edits):**
- m3: deleted my new `IsoInstant.scala`. Restored the `java.time` imports and the `Instant.parse` block in `Validation.scala`. Renamed `YearText` back to `Year` in `Graph.scala`. Restored the `IdNamespace` header comment in `StableIds.scala`.
- m2: removed `AsciiCase`. `WorkId.normalize` and `Doi.isNormalized` use `toLowerCase(Locale.ROOT)` again, and the docs no longer mention ASCII-only lowercasing.

**Not reverted, because edit 3 was denied (m4):**
- `StableIds.scala:616-639`: `graphNodeNamespaces` and `pathError` are still there, and `shapeError` still calls `pathError`. So the m4 path rules (no adjacent or repeated nodes, graph-node namespaces only) are still active.
- `Evidence.scala`: the GRAPH_PATH doc bullet still describes those rules.

**M1, main code done, tests not done:**
- `StableIds.scala`: new `EvidenceId.of(...)` and `EvidenceId.ofItem(e)` from about line 577. The old `simple`, `metric`, `community` and `graphPath` helpers are removed.
- `Evidence.scala`: the validator's ID check now uses `EvidenceId.ofItem(e)`, and the doc comment is updated.
- Planned formula, not yet checked by tests: `evidence:v1:` + lowercase hex SHA-256 of the UTF-8 parts joined by U+001F, after the domain parts `evidence` and `v1`. The parts, in order:
  1. type token, targetId, workId (or ""), sourceUri, chunkId (or "")
  2. path node count ("0" if absent), then each node
  3. metric (or ""), window start, window end (or "", ""), communityId (or ""), textHash (or "")
  4. provenance sourceDataset, sourceRecordId, snapshot, runId, producer, policyVersion (or ""), derivedFrom count, then each derivedFrom entry
- The same parts are used for every evidence type. Left out: both schemaVersions, `evidenceId`, `score`, and `text` (it is covered by `textHash`).
- Fixtures: `textEvidence` and `metricEvidence` use a new `withEvidenceId` helper. `communityEvidence` and `pathEvidence` still call the removed helpers, so test compilation is broken.
- `StableIdSpec` and `ValidationSpec` still call the removed helpers. The tests for cases (a) and (b) are not written, the frozen hashes are not updated, and I have not run the independent hash script.

**m1, main code done, tests not done:**
- `StableIds.scala` `WorkId`: `stripAll` repeats strip-prefix-then-trim until nothing changes. `WorkId.of` now runs `parse` on its own result and returns `Left` with a clear message if it fails.
- The test with many messy inputs is not written.

```text
STATUS: BLOCKED-ON
OWNER: domain-engineer
WORK ORDER: Phase 3, domain half, repair 02 (revised: M1 and m1 only; revert m2, m3, m4 edits)
FILES CREATED: none remain (C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\IsoInstant.scala was created, then deleted as an m3 revert)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\StableIds.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\Evidence.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\Fixtures.scala (partial); Validation.scala and Graph.scala edited and then restored to their original content
COMMANDS RUN: read-only git status, ls, file, wc, grep, sed; one sed/head/tail splice of StableIds.scala; rm of my own IsoInstant.scala. No sbt run.
TEST RESULTS: not run; test sources do not compile (Fixtures, StableIdSpec, ValidationSpec call the removed EvidenceId.simple, metric, community, and graphPath helpers)
VALIDATION RESULTS: sbt check NOT run; gate not met
ASSUMPTIONS: the denials are permission-prompt rejections, not hook blocks (no hook stderr was shown)
RISKS: tree is half-finished and does not compile tests; m4 code (pathError, graphNodeNamespaces, StableIds.scala:616-639) and the m4 doc bullet in Evidence.scala are still present; frozen evidence and bundle hashes in StableIdSpec and WireContractSpec are now stale; the format-scala.sh PostToolUse hook may have reformatted the edited files; core sources are untracked, so there is no git baseline to diff against
MANUAL ACTION REQUIRED: human to say whether the denials were intentional and to allow edits under modules/core/** (StableIds.scala, Evidence.scala, Fixtures.scala, StableIdSpec.scala, ValidationSpec.scala, WireContractSpec.scala); then re-delegate to finish: m4 revert, M1 fixtures and tests (cases a and b), independent sha256sum oracle and frozen-hash updates, m1 messy-input test, sbt check
BLOCKED-ON OWNER: human (permission denial); factory-engineer if it turns out to be guard-ownership.sh
BLOCKED-ON EVIDENCE: three Edit calls returned "Permission for this tool use was denied. The tool use was rejected (eg. if it was a file edit, the new_string was NOT written to the file)." with no hook output: two on modules/core/src/test/scala/scholarchain/core/Fixtures.scala and one on modules/core/src/main/scala/scholarchain/core/StableIds.scala (m4 revert). All are in domain-engineer's owned path modules/core/**.
NEXT GATE: after the permission is resolved, finish the work and run sbt check
```

## Final report after resume (COMPLETE)

Source: session `326a176c-252c-4547-8adf-383953baa496`, tool use `toolu_01WNtAMawF2g296tjSvAJwyn`, 2026-11-05.

Repair 02 is finished for M1 and m1, and `sbt check` passes on both Scala builds. It exited 0 with 377 tests per build: 377 succeeded, 0 failed, 0 canceled, 0 ignored, 0 pending. That is 754 in total across Scala 3.3.6 and 2.12.18. `markTestRun` updated the test marker. All schema versions stay at v1 and there is no compatibility code.

## M1: evidence ID collisions

- **Main code.** `EvidenceId` in `modules/core/src/main/scala/scholarchain/core/StableIds.scala:615`. The new `of` (line 687) takes every distinguishing field, and `ofItem(e)` (line 728) recomputes the ID from an item. The helpers `optionalId` (650) and `provenanceParts` (663) do the field checks. The old `simple`, `metric`, `community` and `graphPath` helpers are removed; nothing outside core used them.
- **Validator.** `Evidence.scala:110` now compares the stored ID with `EvidenceId.ofItem(e)`. The doc comment (line 8) is updated.
- **Fixtures.** `Fixtures.scala:287` adds `withEvidenceId`. All four existing evidence fixtures use it (290, 310, 394, 403). There are two new fixtures, `dblpSourceEvidence` (415) and `openAlexSourceEvidence` (436).
- **Tests in `StableIdSpec`:**
  - "evidence IDs match the oracles for text, metric, community, path, and source evidence"
  - "evidence IDs (M1a): DBLP and OpenAlex SOURCE_RECORD items for one work, no text, differ" (441)
  - "evidence IDs (M1b): TEXT_CHUNK items for chunks c1 and c2 of one work, no text hash, differ" (466)
  - "evidence IDs: every identity field changes the ID; score does not"
  - "evidence IDs: optional values must be absent or well-formed (no empty-string aliasing)"
  - The window, path and community distinctness tests and the type-shape test were rewritten to use `of`/`ofItem`.
- **Tests elsewhere:**
  - `ValidationSpec:405`, "evidence (M1): the stored ID must cover source URI, work, chunk, and provenance source".
  - The answers test now builds its foreign ID with `ofItem`.
  - `WireContractSpec:183` adds a frozen SOURCE_RECORD wire example (`frozenSourceEvidence`) and updates the frozen `EvText`, `EvMetric` and `Bundle` values.

**Final evidence ID formula.** The ID is `evidence:v1:` followed by the 64-character lowercase hex SHA-256 of a UTF-8 string. That string is the following parts joined by U+001F, with no percent-encoding; a part containing U+001F is rejected:

```
"evidence", "v1",
evidenceType wire token, targetId, workId|"", sourceUri, chunkId|"",
graphPath node count ("0" if absent), node1..nodeN,
metric wire|"", window startYear|"", window endYear|"", communityId|"", textHash|"",
provenance.sourceDataset wire, provenance.sourceRecordId, provenance.snapshot, provenance.runId,
provenance.producer, provenance.policyVersion|"", provenance.derivedFrom count, derivedFrom1..M (stored order)
```

- **Same fields for every type.** SOURCE_RECORD, COAUTHOR_EDGE, GRAPH_PATH, METRIC, COMMUNITY, MATCH_DECISION and TEXT_CHUNK all use the same parts. Fields a type doesn't use are empty strings (`""`), and the existing shape rules still say which fields each type requires or refuses.
- **Left out:** `schemaVersion`, `provenance.schemaVersion`, `evidenceId`, `score` (a retrieval ranking), and `text` (covered by `textHash`).
- **Why the parts can't be confused.** A present optional value must be well-formed: `workId` a `work:` ID, `chunkId` a `chunk:` ID, and policy version and community ID non-blank. So an empty string always means "absent", and each list carries its count.

**Independent oracle.** The script is `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\326a176c-252c-4547-8adf-383953baa496\scratchpad\evidence-oracle.sh`. It uses only bash `printf` and `sha256sum`. Its core:

```bash
US=$'\x1f'
hashed() { local ns="$1"; shift; local joined="$ns${US}v1"; local p
  for p in "$@"; do joined="$joined$US$p"; done
  printf '%s:v1:%s\n' "$ns" "$(printf '%s' "$joined" | sha256sum | cut -d' ' -f1)"; }
# e.g. TEXT=$(hashed evidence TEXT_CHUNK "$CHUNK" "$WORK" urn:scholarchain:synthetic:chunk:1 "$CHUNK" 0 \
#        "" "" "" "" "$TEXTHASH" DBLP "$DBLPKEY" "$SNAP" "$RUN" rag.semantic-context "" 0)
# BUNDLE=$(hashed evidence-bundle qry-synthetic-1 &lt;evidence IDs sorted with LC_ALL=C&gt;)
```

As a self-check it reproduces the old frozen `cd257d70…` and `55cc3534…` from the old formula, and `sha256:6778ec8c…` as the text hash. Its output for the new formula:

| Frozen example | ID |
|---|---|
| textEvidence | `evidence:v1:4020f92b315ebadc4f5e5d2ffa017c66cbb8a23d4f6383c4855b6f3083400873` |
| metricEvidence | `evidence:v1:ef167d8e320c89ffd6e310493c4ed3c83c03a29c2d0c35553882369488c9c7d5` |
| metric, window 2015-2020 | `evidence:v1:071fa31151c2ddfcbf35d7eacaef5029f082316a386cda85950bd71fbafcf631` |
| communityEvidence | `evidence:v1:b980d2aaaa660a878fa791280b3af4a0103383e27e7ce95ed6c7383aaf210e6a` |
| pathEvidence | `evidence:v1:a2b245209d4f459b9c3a0eb9998869a8a8f110a864611829d57d8ab2bb71271d` |
| dblpSourceEvidence | `evidence:v1:08cffea8b38ef74070af884f47acce56999df2ecf62751449d1416b3a741e1a5` |
| openAlexSourceEvidence | `evidence:v1:94ab194cd8a64bb4d4367d4fc0d167ac595db10917f5ee7d381a8fa657860bac` |
| bundle | `evidence-bundle:v1:cbde7a10c4e717148a2bb2f20394b7fde3224ed7dfbce75a9cfbc1c21fd0a54b` |

No resources under `modules/core` held evidence hashes. I searched the whole repository for the old values.

## m1: WorkId.of never returns an ID its validator rejects

- **Main code** in `StableIds.scala`:
  - `stripAll` (line 293) repeats "strip a known prefix, then trim" until nothing changes.
  - `normalize` (303) uses it. Error messages now name the namespace and the raw input.
  - `of` (317) re-parses its own result and returns `Left` (line 325) instead of a non-canonical ID. Encoding errors are now prefixed with "work source ID:".
  - The doc comment explains the strip-until-stable rule.
- **Tests in `StableIdSpec`:**
  - "work ID (m1): repeated prefixes and spaces after a prefix are stripped" (line 120). It covers `arXiv: arXiv:`, `https://openalex.org/ W…`, a doubled OpenAlex prefix, and `doi:` plus a resolver prefix.
  - "work ID (m1): every messy input gives a validator-accepted ID or a clear error" (line 150). It tries about 4,200 decorated inputs on each of the four namespaces. Each must either pass `WorkRecord.validator` and map back to the same ID, or fail with a message that mentions "work" or "DOI". At least 1,000 must be accepted and 1,000 rejected.

## Reverts (m2, m3, m4)

All three are fully reverted. A search for `AsciiCase`, `IsoInstant`, `YearText`, `pathError` and `graphNodeNamespaces` under `modules/core/src` finds nothing.
- **m2:** `AsciiCase` is removed. `WorkId.normalize` and `Doi.isNormalized` use `toLowerCase(Locale.ROOT)` again.
- **m3:** `IsoInstant.scala` is deleted. `Validation.scala` and `Graph.scala` are restored to their original content, as is the `IdNamespace` header comment.
- **m4:** `graphNodeNamespaces` and `pathError` are removed. The original graph-path checks in `shapeError` and the original GRAPH_PATH doc bullet in `Evidence.scala` are restored.

## Things that happened along the way

- **First `sbt check` failed.** `NoHardcodedValuesSpec` flagged a URL I had put in the WorkId doc comment. I reworded the comment, ran `sbt fmt` again, and the second `sbt check` passed.
- **One guard block, caused by me.** `guard-dangerous.sh` blocked a command because my grep pattern contained the test-marker filename. I wasn't trying to write the marker, and I re-ran plain `sbt fmt` and `sbt check` instead.
- **Earlier denials.** The three earlier denials showed only the generic permission message and no hook output.

```text
STATUS: COMPLETE
OWNER: domain-engineer
WORK ORDER: Phase 3, domain half, repair 02 (revised): M1 and m1 only; revert m2, m3, m4
FILES CREATED: none (IsoInstant.scala was created in the earlier run and has been deleted)
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\StableIds.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\main\scala\scholarchain\core\Evidence.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\Fixtures.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\StableIdSpec.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\ValidationSpec.scala, C:\Users\majee\scholarchain-cloud\modules\core\src\test\scala\scholarchain\core\WireContractSpec.scala (Validation.scala and Graph.scala were edited and then restored to their original content)
COMMANDS RUN: bash evidence-oracle.sh (scratchpad), observed output above; sbt fmt (success); sbt check (1st run: 1 failure in NoHardcodedValuesSpec on both builds; fixed); sbt fmt (success); sbt check (exit 0)
TEST RESULTS: core3 377 run: 377 succeeded, 0 failed, 0 canceled, 0 ignored, 0 pending; core2_12 the same; total 754 succeeded, 0 failed, 0 ignored
VALIDATION RESULTS: sbt check passed: build policy OK, scalafmt check OK, compile OK on 3.3.6 and 2.12.18, "all check steps passed", test marker updated by markTestRun
ASSUMPTIONS: provenance snapshot, producer, policyVersion, and derivedFrom are part of the evidence ID along with sourceDataset and sourceRecordId (this follows "every field that distinguishes two items"); score and text are not
RISKS: evidence IDs are now tied to one run and one producer, so the same chunk cited by two producers gets two IDs; DOI lowercasing is still Locale.ROOT (m2 deferred); core sources are untracked, so there is no git diff baseline for review
MANUAL ACTION REQUIRED: none
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer (to be requested by the orchestrator)
```

## Independent hash script (evidence-oracle.sh)

Copied from the session scratchpad file `evidence-oracle.sh`.

```bash
#!/usr/bin/env bash
# Independent oracle for ScholarChain hashed stable IDs (formula v1).
# id = <namespace>:v1:<hex sha256 of UTF-8 bytes of namespace US "v1" US part1 US ... US partN>
# US = U+001F. Uses only bash printf and sha256sum; never calls the Scala code under test.
set -euo pipefail

US=$'\x1f'

# hashed <namespace> <part>...   prints the stable ID
hashed() {
  local ns="$1"; shift
  local joined="$ns${US}v1"
  local p
  for p in "$@"; do joined="$joined$US$p"; done
  local hex
  hex=$(printf '%s' "$joined" | sha256sum | cut -d' ' -f1)
  printf '%s:v1:%s\n' "$ns" "$hex"
}

RUN=run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c
WORK=work:v1:doi:10.0000/synthetic.work.1
CHUNK=chunk:v1:088ab55f86ba338f6cc7c17242471703f938bc60bd59944665f238d5317b3b51
A=researcher:v1:orcid:0000-0000-0000-001X
B=researcher:v1:orcid:0000-0000-0000-0028
TEXTHASH=sha256:6778ec8c1d707ebe19e49d2dd60c679293691ba6358387044dd1409dce91d0be
SNAP=2026-10-31
DBLPKEY=synthetic/conf/Example1

echo "== self-check: old formula reproduces the old frozen values"
echo "old text   (expect evidence:v1:cd257d70...): $(hashed evidence TEXT_CHUNK "$CHUNK" "$RUN" "$TEXTHASH" "" "" "" "" 0)"
echo "old metric (expect evidence:v1:55cc3534...): $(hashed evidence METRIC "$A" "$RUN" "" DISTINCT_COAUTHOR_COUNT 2015 2026 "" 0)"
echo "text hash  (expect sha256:6778ec8c...):      sha256:$(printf '%s' 'A bounded supporting excerpt.' | sha256sum | cut -d' ' -f1)"

# New evidence formula parts, in order:
# type, target, workId|"", sourceUri, chunkId|"", pathCount, path..., metric|"", wStart|"", wEnd|"",
# communityId|"", textHash|"", prov.sourceDataset, prov.sourceRecordId, prov.snapshot, prov.runId,
# prov.producer, prov.policyVersion|"", derivedFromCount, derivedFrom...
DERIVED=(SCHOLARCHAIN "$WORK" "$SNAP" "$RUN" rag.collaboration-metrics coauthor-policy-1 1 "$WORK")

echo "== new formula"
TEXT=$(hashed evidence TEXT_CHUNK "$CHUNK" "$WORK" urn:scholarchain:synthetic:chunk:1 "$CHUNK" 0 \
  "" "" "" "" "$TEXTHASH" DBLP "$DBLPKEY" "$SNAP" "$RUN" rag.semantic-context "" 0)
METRIC=$(hashed evidence METRIC "$A" "" urn:scholarchain:synthetic:metrics:1 "" 0 \
  DISTINCT_COAUTHOR_COUNT 2015 2026 "" "" "${DERIVED[@]}")
METRIC2020=$(hashed evidence METRIC "$A" "" urn:scholarchain:synthetic:metrics:1 "" 0 \
  DISTINCT_COAUTHOR_COUNT 2015 2020 "" "" "${DERIVED[@]}")
COMMUNITY=$(hashed evidence COMMUNITY "$A" "" urn:scholarchain:synthetic:community:1 "" 0 \
  "" 2015 2026 community-1 "" "${DERIVED[@]}")
PATHEV=$(hashed evidence GRAPH_PATH "$B" "" urn:scholarchain:synthetic:path:1 "" 2 "$A" "$B" \
  "" "" "" "" "" "${DERIVED[@]}")
DBLPSRC=$(hashed evidence SOURCE_RECORD "$WORK" "$WORK" urn:scholarchain:synthetic:dblp:1 "" 0 \
  "" "" "" "" "" DBLP "$DBLPKEY" "$SNAP" "$RUN" rag.source-records "" 0)
OASRC=$(hashed evidence SOURCE_RECORD "$WORK" "$WORK" urn:scholarchain:synthetic:openalex:1 "" 0 \
  "" "" "" "" "" OPENALEX W0000000001 "$SNAP" "$RUN" rag.source-records "" 0)
SORTED=$(printf '%s\n%s\n' "$TEXT" "$METRIC" | LC_ALL=C sort | tr '\n' ' ')
# shellcheck disable=SC2086
BUNDLE=$(hashed evidence-bundle qry-synthetic-1 $SORTED)

echo "textEvidence           $TEXT"
echo "metricEvidence         $METRIC"
echo "metric window 2015-2020 $METRIC2020"
echo "communityEvidence      $COMMUNITY"
echo "pathEvidence           $PATHEV"
echo "dblpSourceEvidence     $DBLPSRC"
echo "openAlexSourceEvidence $OASRC"
echo "bundle                 $BUNDLE"
```
