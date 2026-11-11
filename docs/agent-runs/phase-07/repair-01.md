# Phase 7 repair 01: Cypher guard comment gap and RunLedger byte cap

- **Findings:** test-engineer, step 4 (see `test-report.md`).
  - D1 (low): `CypherGuard.readOnly` ended a `//` comment only at a line feed, so `MATCH (n) RETURN n // trailing note\rCREATE (m:RESEARCHER {name: 'x'})` was accepted. Reachable only by a template author.
  - D2 (medium): `RunLedgerTable` capped fields by UTF-16 characters, not bytes, and wrote the subject twice. 4,500 CJK characters produced an item above `max-item-bytes`; the item stayed buffered forever and the ledger never wrote Finished.
- **Owner:** storage-engineer

## Rerun evidence

| Check | Result |
|---|---|
| `sbt check` before the fix | exit 1: 148 storage contract tests run, 146 passed, 2 failed |
| `sbt check` after the fix | exit 0: 2088 reported, 1958 succeeded, 0 failed, 130 canceled; the 148 storage contract tests pass unchanged |

The storage-engineer report follows, verbatim.

---

## storage-engineer, repair-01 (verbatim)

Both defects are fixed and `sbt check` passes. All 148 storage contract tests pass unchanged, including the two that were failing.

About your resume message: I had not actually stopped before the ledger tests. When your message arrived, the D2 tests were already written and `sbt fmt` and `sbt check` had already run, after the last source change. I checked the current state: no source changed after that run, and nothing under `tests/**` was edited.

## D1: `CypherGuard.readOnly` (`ReadTemplates.scala`)

**Root cause.** `blankLiterals` ended a `//` comment only at `\n` (`text.indexOf('\n', i)`). The openCypher grammar ends it at CR or LF. So any code after a bare `\r` was blanked out as comment and never scanned for write keywords.

**Fix.** A `//` comment now ends at the first `\r` or `\n`. I rewrote the lexer to follow the grammar and to refuse text wherever two lexers could disagree on where a token ends.

**Related gaps found and closed:**
1. **Other line terminators** (U+2028, U+2029, U+0085) and every control character except tab, LF and CR (NUL, VT, FF, ESC, DEL and the rest) are now refused anywhere in the text. Treating them either way is unsafe. Ending a comment there lets a later quote open a literal the database never sees. Not ending it hides code. New public helper: `CypherGuard.ambiguousChar`.
2. **Block comments.** Unterminated ones were already refused. One that contains `/*` is now also refused, because a lexer that nests comments would end it somewhere else.
3. **String escapes.** The old code skipped any `\x` pair. Now only the grammar's escapes are accepted: `\\ \' \" \b \f \n \r \t` (either case), `\u` plus 4 ASCII hex digits, and `\U` plus 8. Anything else is refused, including a trailing backslash and full-width digits.
4. **Doubled quotes.** The old code treated `''` inside a literal as an escaped quote, which the openCypher grammar does not define. A quote right after a closing quote is now refused. The empty literal `''` is still accepted.
5. **Backtick names.** Unchanged in behaviour (a doubled backtick escapes, a backslash is an ordinary character), now in its own function.
6. **Non-ASCII outside literals and comments** is refused. For example, U+017F upper-cases to `S`, so it could spell `SET` under Unicode case folding, and exotic whitespace or a BOM is also caught. Inside literals, backtick names and comments, non-ASCII is still just data.

All allowlisted templates still pass. A false refusal of a read is the accepted cost.

**New tests.** `CypherGuardLexingSpec` has 10 tests:
- a bare CR and CRLF end the comment, so a write after them is seen
- a CR-ended comment followed by a quote
- each ambiguous character placed in a comment, a literal and code
- U+2028 used to hide a literal
- unterminated, nested and plain block comments
- valid and invalid escapes
- doubled quotes, and the empty literal
- backtick names
- non-ASCII inside versus outside literals
- all templates still accepted

## D2: `RunLedgerTable` (`RunLedgerTable.scala`)

**Root cause.** `capped` measured and cut by UTF-16 character count, but the cap and `max-item-bytes` are UTF-8 bytes, and CJK text is 3 bytes per character. The subject was also written twice (`subject` and `sourceRecordId`), each capped at a quarter of the item. Nothing checked the finished item's size, so an oversized item stayed in the buffer for good and `Finished` was never written.

**Fix:**
- **`capped(text, maxBytes)`** now cuts by UTF-8 bytes, ending on a code-point boundary so surrogate pairs stay whole (new helpers `utf8Bytes` and `utf8Prefix`). The marker keeps the full length in characters and the SHA-256, and adds the byte count: `...[truncated N chars, sha256:..., M utf-8 bytes]`.
- **Budgets.** `detail`, `error` and `errors` are each capped at `max-item-bytes/4`. The subject, written twice, is capped at `/8`. The minimum cap is 160 bytes (`MinCapBytes`).
- **`errors`.** A cut used to leave invalid JSON that `eventOf` could not read back. It is now capped by `cappedJsonArray`: leading errors are kept while they fit, followed by a marker with the error count, JSON length and hash. It always stays a valid JSON array.
- **Fallback when an item still does not fit** (for example a long target, producer, operation or hash value). The ledger writes a deterministic hash-reference item instead. Every value over 128 bytes (`ReferenceKeepBytes`) is replaced by `[omitted N chars, M utf-8 bytes, sha256:...]`, and a new `fitError` attribute says why. It reads back as the same event type.
- **When even the fallback does not fit** (`max-item-bytes` of a few hundred bytes), `record` returns `Permanent(RecordLoadEvent, ...)` and does not buffer the event. Retry events the ledger generates during `flush` follow the same rule and surface as the flush error. So no item can stick in the buffer.
- **Docs.** The item-layout scaladoc now has a "Item size" section and the `fitError` row.

**Other free-text caps checked (chars versus bytes):**
- Neptune property values (`NeptuneCsv.textProblem`): already refused by UTF-8 bytes.
- Vector metadata (`VectorMetadataSchema`): already measured in bytes and refused, never cut.
- S3 metadata (`ObjectMetadata.check`): already byte-sized, and refuses non-ASCII.
- Vector text (`VectorWriter`): already byte arrays.
- Other DynamoDB tables: refuse oversized items through `ConditionalItemWriter` and `ItemContent.estimatedBytes`, which uses UTF-8.

The RunLedger was the only place that cut text. Its `errors` JSON-validity bug was the one extra defect, fixed above.

**New tests.** 7 added to `RunLedgerTableSpec`:
- CJK text capped by bytes, not characters
- surrogate pairs and mixed 1-, 2-, 3- and 4-byte code points across budgets 300 to 311: never split, always within budget
- a CJK subject (written twice) plus a CJK detail fits one item
- an astral-plane subject and retry error fit and read back
- 400 long errors stay a valid, readable JSON array within the cap
- a 40000-byte target falls back to a hash-reference item, the buffer does not block, and `Finished` is written
- `max-item-bytes = 300`: the event is refused, not buffered, and `flush` returns `Right`

```text
STATUS: COMPLETE
OWNER: storage-engineer
WORK ORDER: Phase 7 repair-01: fix D1 (CypherGuard line-comment CR gap) and D2 (RunLedger byte-versus-char cap) in modules/storage
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\graph\CypherGuardLexingSpec.scala
FILES MODIFIED:
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\graph\ReadTemplates.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\main\scala\scholarchain\storage\items\RunLedgerTable.scala
  C:\Users\majee\scholarchain-cloud\modules\storage\src\test\scala\scholarchain\storage\items\RunLedgerTableSpec.scala (7 tests added; existing tests unchanged)
  (All of modules/storage is still untracked from Phase 7 Chunks A to D. Nothing under tests/** was touched.)
COMMANDS RUN:
  sbt -batch fmt  -> [success]; reformatted 3 storage sources
  sbt -batch check  -> exit 0; "All tests passed."; "tests reported: 2088 (succeeded 1958, failed 0, errors 0, canceled 130)"; "all check steps passed; updated .claude/.last-test-run"
TEST RESULTS:
  All 148 storage contract tests in contractTests pass, 0 failures and 0 skipped (from the test-report XML): BrokenFakeSelfCheck 8, ConditionalWrite 22, DuplicateVectorKey 9, IdempotentReload 8, MalformedMetadata 26, NeptuneEdgeValidation 20, ReadOnlyGraphPort 15, StorageSerialization 24, StoreFailure 16.
  The two target tests now pass: "R-RO-GUARD: a line comment ended by a bare carriage return does not hide a write" and "R-FAIL-LEDGER: an event with a long multi-byte subject still fits one ledger item".
  New module tests pass: CypherGuardLexingSpec 10 of 10, and the 7 new RunLedgerTableSpec tests.
  The 130 canceled tests are Hadoop and Spark suites that cancel in this local environment. None are storage tests, and none were touched by this repair.
VALIDATION RESULTS: The format check, compile, tests and contract tests in sbt check all passed after the last source change.
ASSUMPTIONS:
  - The openCypher lexical grammar (line comment ~[\r\n]*, non-nesting block comments, the defined string escapes, EscapedSymbolicName) is the reference. Where Neptune could differ, the guard refuses rather than guesses.
  - DynamoDB item size is counted as UTF-8 bytes of attribute names plus values, as ItemContent.estimatedBytes already assumes. No new AWS service limit was cited in this repair. The aws-docs MCP server failed to connect this session, so nothing was re-verified there.
RISKS:
  - The stricter guard refuses reads with doubled-quote literals, non-grammar escapes, non-ASCII outside literals, or nested-looking block comments. The allowlisted templates are not affected.
  - In a fallback ledger item, long target, producer, operation or hash values are replaced by hash references, so the full value is recoverable only by matching the hash.
  - If max-item-bytes is configured below a few hundred bytes, every ledger event is refused with an error rather than recorded.
MANUAL ACTION REQUIRED: None. Changes are left uncommitted.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the guard's lexing rules and the ledger size and fallback behaviour; test-engineer rerun of contractTests.
```
