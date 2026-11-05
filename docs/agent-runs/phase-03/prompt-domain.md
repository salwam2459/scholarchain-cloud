# Phase 3 (domain half): orchestrator work orders to domain-engineer

## domain-engineer: main run

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_01NZGKmubkjpMBMcXUnBTqfw`, 2026-11-03T02:14:05Z.

WORK ORDER (from the human, via the orchestrator): the domain half of Phase 3.

Read the Phase 3 work order in `docs/agent-runs/README.md` and carry out the domain-engineer part of it, with the human's decisions below. Those decisions override the README where they conflict. If the README conflicts with CLAUDE.md, CLAUDE.md wins; report the conflict.

Context: in this session, build-engineer added `com.typesafe:config` 1.4.3 (`Versions.typesafeConfig`) as a compile dependency of `core` for both the Scala 3.3.6 and Scala 2.12.18 builds (projects `core3` and `core2_12`). Those changes to `build.sbt` and `project/Versions.scala` are uncommitted. Don't edit either file. If you need a build change, return BLOCKED-ON build-engineer.

Human decisions:
1. Core must compile on Scala 3.3.6 and Scala 2.12.18. The enums in the spec become sealed traits with case objects. Use uPickle `macroRW` in companion objects. Don't use `enum`, `given`/`using`, opaque types, extension methods, top-level definitions, or `derives`.
2. Create all 20 records listed in the work order. Every record carries provenance unless it is a pure request or response type. List each exception and its reason in your report.
3. Stable IDs use SHA-256 in hex with a namespace and version prefix. Document each formula in a Scaladoc comment and in the report. Pair rule: researcher A must sort before researcher B by plain string comparison, and equal IDs are rejected.
4. Build the configuration loader on com.typesafe:config 1.4.3. Precedence: environment variables override a versioned HOCON file, which overrides defaults. Never hardcode bucket names, endpoints, thresholds, model IDs, AWS account IDs, graph windows, or bridge parameters. Config files hold placeholders only.
5. Validation must reject: missing provenance, confidence outside 0 to 1, unsupported schema versions, malformed stable IDs, wrong pair order, and a time window whose start year is after its end year.
6. Tests: serialization round trips, schema version tests, frozen JSON wire examples for representative records, and hand-checkable ID and pair cases. Put tests only where docs/agents.md ownership allows (module tests belong under `modules/core/src/test/**`). If a test location belongs to another agent, return BLOCKED-ON that agent instead of writing there.
7. Read `datasets/dataset-manifest.yaml` and `datasets/schemas` for field meanings, but never edit `datasets/**`. Treat UNVERIFIED facts as unknown and list the open dataset questions in your report.
8. Run `sbt check` after your last change and show that it passes, with the actual test count from the output. If you can, also show the test count for each core build (Scala 3 and 2.12).

Write only under `modules/core/**`. Leave all changes uncommitted.

Your report must include:
- sample serialized JSON for representative records
- every stable ID formula
- the pair canonicalization rule
- the configuration precedence
- the schema versions
- unresolved dataset questions
- provenance exceptions and their reasons
- every field of the report contract in docs/agents.md section 9 (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE)

Don't start or request a code review. Report success only for commands whose successful output you saw.

## domain-engineer: repair 01

Source: session `c7c41615-b1a8-4443-945a-c997879c26f3`, tool use `toolu_01F6uafgm42abmwWGsQgtw98`, 2026-11-03T03:15:15Z.

REPAIR WORK ORDER (from the human, via the orchestrator): Phase 3 domain half, repair 01.

Context: earlier in this session you (domain-engineer) built the Phase 3 domain contracts under `modules/core/`. The governing work order is `docs/course/spec.md` lines 1051–1105, which the human confirmed. `sbt check` passed with 586 tests (293 per core build). code-reviewer returned REQUEST_CHANGES. The human has now made the decisions below and ordered these repairs. Everything is uncommitted.

Constraints:
- Write only under `modules/core/`. Do NOT touch `build.sbt`, `project/Versions.scala`, or `datasets/**`. If a fix needs a build change, return BLOCKED-ON build-engineer.
- No data exists yet, so keep every schema version at v1 (including `run:v1`, `work:v1`, `researcher:v1`) and add no compatibility or migration code.
- Every behavior change gets a feature test that would fail without the change.

Human decisions:
1. **Readable work and researcher IDs.** Work IDs and researcher IDs become readable, not hashed:
   - `work:v1:<source>:<normalized source id>`, where source is one of doi, dblp, openalex, arxiv.
   - `researcher:v1:orcid:<ORCID iD with hyphens>`.

   Percent-encode every character outside letters, digits and `. _ ~ - / :` so IDs are plain ASCII. Choose and document how `%` itself and non-ASCII characters are encoded (UTF-8 bytes, uppercase hex), and test it, including that the encoding can be reversed. Everything else stays hashed: researcher-identity, mention, coauthor-edge, graph-edge, evidence, evidence-bundle, chunk, run, venue, institution, topic, dataset-snapshot, match-decision. Update the ID validators (malformed-ID rejection) for the new readable forms. Re-check the pair rule (A < B by plain string comparison, equal IDs rejected) against the new forms, and document how readable `researcher:` IDs sort against `researcher-identity:` IDs.
2. **Only ORCID is a validated researcher scheme**, with the check digit verified. OpenAlex author IDs and DBLP person keys are still stored as external IDs but never become the researcher ID. Update validation and tests. A record whose ID basis is OpenAlex or DBLP must use a `researcher-identity` ID, not a `researcher:` ID.
3. **Run IDs identify each attempt.** Add a random part supplied by the caller (not derived from time) to the run ID formula. Validate its format, for example require 128 bits as 32 lowercase hex characters, and document the choice. Keep the input fingerprint (stage, code version, input manifest digest, config digest) as a separate field of the run manifest record. Update the match decision ID tests: two attempts with identical inputs and different random parts must get different run IDs and different match decision IDs, but the same fingerprint.
4. **Accept the four provenance exceptions:** Provenance, QueryPlan, AnswerClaim, AnswerResponse.

Reviewer findings to fix:
- **Major 1: evidence IDs collide** (`StableIds.scala` ~369-393, `Evidence.scala` ~62-72, `Collaboration.scala` ~238-256). Metric evidence for one researcher in two windows of one run got the same ID. Two graph paths with the same target collided. COMMUNITY evidence could not target a community because `communityId` is free text while `targetId` must be a stable ID. Include the metric name, window, community ID and the full graph path in the evidence ID inputs where they apply. Add tests where two windows, two paths, and two communities each get distinct evidence IDs.
- **Major 4: only 10 of 20 records have frozen JSON** (`WireContractSpec.scala` ~136-145). Add frozen JSON wire examples for the 10 records that have none: CanonicalResearcher, AuthorshipRecord, PublicationTeam, EvidenceBundle, AnswerResponse, GraphNode, Venue, Institution, Topic, and AuthorMention on its own. Renaming any field in any of the 20 records must then fail a test. Because the ID formulas change, regenerate every existing frozen example and expected hash from the new formulas, and recompute the hashes independently (e.g. `printf … | sha256sum`), not with the code under test.
- **Major 5: the timestamp-independence test cannot fail** (`StableIdSpec.scala` ~61-69). Replace it with one that can fail, for example a source scan asserting that `StableIds` and the run/ID code never reference time APIs (`System.currentTimeMillis`, `nanoTime`, `java.time`, `Instant`, `LocalDate`, `Clock`, `new Date`, `UUID.randomUUID`, `Random`, etc.). The random part of the run ID is supplied by the caller, so ID code must not generate it.
- **Minor 7: map key order** (`Validation.scala` ~217; `GraphEdge.properties`, `MatchDecision.features`). Write JSON object keys in sorted order so both Scala builds produce identical text. Add a frozen example with at least 5 map entries that runs on both builds.
- **Minor 8: conflicting ORCIDs** (`Researchers.scala` ~101). Reject a researcher record that holds two different ORCID iDs. Also require that a record's ORCID `idBasis` appears in its `externalIds`.
- **Minor 10: all 25 config keys required** (`ConfigLoader.scala` ~120-163). Group the config keys by purpose (for example core, storage, llm, graph) and let a job require only the groups it needs, so a Hadoop job doesn't need an LLM model ID. Unset keys in the required groups still fail. Keep the precedence (environment > versioned HOCON file > placeholder defaults) and the existing protections: no system properties, no process-environment leak through substitutions, the config-version check, and per-key source auditing.
- **Minor 11: missing uncertainty** (`Query.scala` ~127-136). Require uncertainty text for PARTIALLY_SUPPORTED and unsupported claims, i.e. every verification status other than fully verified/supported. Document exactly which statuses.
- **Minor 12: COAUTHORED_WITH properties** (`Graph.scala` ~70-76). Type-check COAUTHORED_WITH edge properties (e.g. `jointPublicationCount` must be a positive integer) and require a window property.
- **Minor 13: a test that can't fail** (`RecordContractSpec.scala` ~112-117). That test compares two constants defined in the test file. Replace it with one that exercises production code, for example running each provenance-exempt and non-exempt record type through the production validator or a production registry of exempt types.

Not in scope: the Typesafe Config shading finding (build-engineer) is NOT part of this work order.

Validation: run `sbt check` after your last change and show it passes, with the actual test count lines from the output (overall and, if you can, per core build). Run scalafmt and confirm there is no Scala 3-only syntax in shared sources.

Report:
- what changed for each finding and decision (file and line, and the test that would fail without the change)
- the complete new stable ID formulas, every ID kind
- the percent-encoding rule
- the run ID random-part format and the fingerprint field
- the config groups and which keys belong to each
- updated sample JSON for at least WorkRecord, CanonicalResearcher, CoauthorEdge, EvidenceItem, and the run manifest record
- every field of the report contract in docs/agents.md section 9

Don't start or request a review. Report success only for commands whose successful output you saw.

## domain-engineer: repair 02 (revised order, M1 and m1 only)

Source: session `326a176c-252c-4547-8adf-383953baa496`, tool use `toolu_01F6B6CK9QaUAXeEgnnhzC6h`, 2026-11-05T01:36:44Z.

REVISED WORK ORDER from the human. This replaces your previous one. Phase 3, domain half, repair 02 (domain-engineer).

Fix ONLY these two findings, writing only under modules/core/. Do not touch build.sbt or project/Versions.scala. Keep all schema versions at v1, add no compatibility code, and keep core compiling on Scala 3.3.6 and 2.12.18.

M1 (major): evidence IDs still collide for SOURCE_RECORD and TEXT_CHUNK evidence because sourceUri, chunkId, workId, and the provenance source are not part of the ID. Make every field that distinguishes two evidence items part of the evidence ID, for all evidence types, including sourceUri, chunkId, workId, provenance sourceDataset, and provenance sourceRecordId. Add tests for two cases: (a) two SOURCE_RECORD items for one work in one run, from DBLP and OpenAlex, with no text; (b) two TEXT_CHUNK items for one work, with chunks c1 and c2 and no text hash. Each pair must get different IDs. Update every frozen example and hash, recomputing hashes with an independent sha256sum script, not with the code under test.

m1: WorkId.of must never return an ID that its own validator rejects. Strip known prefixes first, then trim, and handle repeated prefixes such as "arXiv: arXiv:" and "https://openalex.org/ " with a space. Add a test that feeds many messy inputs to WorkId.of and checks that every result either passes the validator or fails with a clear error.

Do not fix anything else. The old m2 (DOI ASCII lowercasing), m3 (IdDeterminismSpec scan), and m4 (degenerate graph paths) are OUT OF SCOPE now. You were stopped partway through, so the working tree holds your partial edits. Revert every edit YOU made in the earlier run that belongs to m2, m3, or m4, or is otherwise outside M1 and m1. Revert only edits you know for certain are yours. Do not revert pre-existing uncommitted work you did not write. If you cannot tell, leave it and list it under RISKS.

Hooks: two of your edits were denied earlier. Do not work around any hook or guard. If a hook blocks a legitimate in-scope edit, stop and return STATUS: BLOCKED-ON with the exact hook output and the owner (factory-engineer for hooks).

GATE: after your last source change, run `sbt check` and report the passing output with the total test count (passed, failed, ignored). If it fails, report the exact failure.

Do not start or request a review. Leave changes uncommitted.

REPORT: return the full report contract (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). Also include:
- What changed for M1 and for m1, with file:line references and the test names that cover each.
- The exact updated evidence ID formula: field order, separators, encoding, hash, and prefix, plus which fields each evidence type includes.
- The independent hash script and its output for each frozen example.
- The out-of-scope edits you reverted, and the cause of the two denied edits if you found it.

## domain-engineer: repair 02, resume after the permission denials

Source: session `326a176c-252c-4547-8adf-383953baa496`, tool use `toolu_01WNtAMawF2g296tjSvAJwyn`, 2026-11-05T02:00:25Z.

The human says the three denials were NOT intentional and will approve your edits under modules/core/**. Finish repair 02 with ONLY M1 and m1. Same constraints as before: write only under modules/core/, do not touch build.sbt or project/Versions.scala, keep schema versions at v1, add no compatibility code, and keep core compiling on Scala 3.3.6 and 2.12.18.

Remaining steps:
1. Remove your m4 code: graphNodeNamespaces and pathError in StableIds.scala (around lines 616-639), and the shapeError call to pathError. Also remove the matching m4 GRAPH_PATH doc bullet in Evidence.scala. Change only those, nothing else.
2. Update Fixtures (communityEvidence, pathEvidence), StableIdSpec, ValidationSpec, and every other caller of the removed EvidenceId helpers to use EvidenceId.of / EvidenceId.ofItem.
3. Add the two M1 collision tests: (a) two SOURCE_RECORD items for one work in one run, one from DBLP and one from OpenAlex, with no text; (b) two TEXT_CHUNK items for one work with chunks c1 and c2 and no text hash. Each pair must get different IDs.
4. Add the m1 test: feed many messy inputs to WorkId.of, including repeated prefixes like "arXiv: arXiv:" and "https://openalex.org/ " with a space. Every result must either pass the validator or fail with a clear error.
5. Recompute every frozen evidence and bundle hash (StableIdSpec, WireContractSpec, and any resources under modules/core) with an independent script using bash printf and sha256sum (or similar) in the scratchpad, NOT the code under test. Update the frozen values. Show the script and its output.
6. Run `sbt fmt`, then `sbt check`, and observe it pass. Report the total test count (passed, failed, ignored).

If an edit is denied again, do not work around it. Return BLOCKED-ON with the exact message.

Do not start a review. Leave changes uncommitted.

REPORT: the full report contract, plus:
- What changed for M1 and m1, with file:line references and test names.
- The exact final evidence ID formula, and which fields each evidence type includes.
- The independent hash script and its output for each frozen example.
- Confirmation that the m2, m3 and m4 edits are fully reverted.
