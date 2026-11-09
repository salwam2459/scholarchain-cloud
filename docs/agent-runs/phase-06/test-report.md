# Phase 6: test report

Assembled by the orchestrator from command output that the owning agents reported observing. The orchestrator ran no tests itself. The `test-engineer` final report is reproduced verbatim at the end.

## Where the real evidence is

The Spark runtime tests (module and fixture suites) cancel on Windows through an explicit `assume(!isWindows, ...)` guard with a message that points to the WSL run. `sbt check` on Windows therefore does not exercise Spark behavior. The WSL runs (Ubuntu, OpenJDK 17.0.21, Linux mirror synced with `scripts/wsl-sync.sh`) are the real evidence for Spark.

## Results

| Check | Where | Result | Reported by |
|---|---|---|---|
| `sbt -batch check` after the last source change | Windows | rc=0, "all check steps passed; updated .claude/.last-test-run". 1573 reported, 1443 succeeded, 0 failed, 0 errors, 130 canceled. The canceled tests are the Spark and Hadoop runtime tests, by design: 34 in sparkFixtureTests, and the module's Spark runtime tests. The first attempt failed before any test ran (JVM could not reserve memory, "The paging file is too small", errno 1455); the retry passed. | test-engineer |
| Spark module tests (`sparkAnalytics`) | WSL | 91 of 91 passed, 0 failed, run in three groups for memory: PipelineSpec 13/13; PathsSpec, TemporalSpec, SparkJobSettingsSpec, IdentityRulesSpec, ConnectedLabelsSpec 38/38; KnownGraphSpec, IdentityResolutionSpec, ComponentsSpec, CommunitiesSpec, CorenessSpec 40/40 | spark-engineer (chunk C) |
| Gate fixture tests (`sparkFixtureTests`, `tests/spark-fixtures`) | WSL | 34 of 34 passed, 0 failed, 0 canceled, 0 ignored in the final full `sbt -batch sparkFixtureTests/test`. Six suites: CollaborationFixtureSpec 9, CommunitiesFixtureSpec 7, ComponentsFixtureSpec 4, CorenessFixtureSpec 5, PathsFixtureSpec 5, AdversarialFixtureSpec 4 | test-engineer |
| Full local Spark run, all 11 jobs | WSL | One pipeline invocation (`CollaborationPipeline` runs jobs 1 to 11 in a single Spark application, so there is one exit code, not one per job): rc=0, run `run:v1:be631441f80783ab74dee398fd111ee712cb7e64d7b9762dd81758852a1843ad`, about 12 minutes, 0 ERROR lines in the log. This was attempt 3. Attempts 1 and 2 failed with driver out-of-memory errors that were fixed in code before attempt 3; their logs are kept in the run directory. | spark-engineer (chunk C) |
| Integrity of the final run | WSL | 0 integrity violations, 0 identity violations, 27 of 27 post-write dangling checks at 0, 0 invalid rows against the core contracts, 0 duplicate keys in 24 tables, 2,575,889 summary evidence pointers with 0 unresolved and 0 mismatches, 423 of 423 file checksums re-verified independently | spark-engineer (chunk C) |
| `bash -n scripts/lib/pipeline-common.sh`, `bash -n scripts/run-local-pipeline.sh` | Windows (Git Bash) | Both OK | infra-engineer |
| `bash -n scripts/run-bounded-pipeline.sh` | human | Passed: exit 0, no syntax errors. No agent could run it: `guard-dangerous.sh` [SCRIPT-EXECUTOR] blocks every agent except deploy-engineer | human |
| Spark dry run: `bash scripts/run-bounded-pipeline.sh --pipeline spark --config infra/runs/spark-collaboration.example.conf` | human | `DONE mode=dry-run pipeline=spark aws_calls=0` | human |
| Hadoop dry run: `bash scripts/run-bounded-pipeline.sh --config infra/runs/hadoop-smoke.example.conf` | human | `DONE mode=dry-run aws_calls=0` | human |

The human ran the three `run-bounded-pipeline.sh` commands above, as in Phase 4, and reported these results to the orchestrator.

## test-engineer final report (verbatim)

All 34 Phase 6 gate fixture tests pass in WSL (6 suites, 0 failed, 0 canceled), and `sbt check` passed on Windows, where these suites cancel by design. No production defect was found, so nothing goes to spark-engineer. My first `sbt check` attempt crashed the JVM for lack of Windows memory and left three crash logs in the repo root; they need a manual cleanup (see below).

STATUS: COMPLETE
OWNER: test-engineer
WORK ORDER: Phase 6, gate fixture tests (docs/agent-runs/phase-06/prompt.md). The gate items covered are "Distinct coauthor counts and pair weights pass small known-graph tests" and "Connected components, community assignment behavior, path queries, and k-core or equivalent tests are demonstrated on hand-checkable fixtures."

FILES CREATED (all in C:\Users\majee\scholarchain-cloud\tests\spark-fixtures\src\test\scala\scholarchain\sparkfixtures\):
- FixtureSpark.scala: the one SparkSession per forked JVM (local[2], 2 shuffle partitions, UI off, checkpoint directory set), the `assume(!isWindows, ...)` cancel guard with a clear message, cache release after each suite, and a fixture SparkJobSettings.
- FixtureGraph.scala: builders for the researchers and coauthor-edges table shapes used by jobs 4 to 8, written independently of the module's GraphFixtures.
- FixtureCollab.scala: builds the inputs of jobs 1 to 3 (works, mentions, author-paper rows, all-slot pair candidates, decisions), runs identity, then jobs 1, 2 and 3 as the pipeline wires them.
- CollaborationFixtureSpec.scala, ComponentsFixtureSpec.scala, CommunitiesFixtureSpec.scala, PathsFixtureSpec.scala, CorenessFixtureSpec.scala, AdversarialFixtureSpec.scala.
- Each suite's header comment gives the edge list and the hand derivation of every expected number.
- Nothing was placed under tests/spark-fixtures/src/test/resources: all data is inline and synthetic.

FILES MODIFIED: none. `git status -- ':!tests'` shows only the pre-existing uncommitted changes of other agents.

COMMANDS RUN:
- `sbt -batch sparkFixtureTests/Test/scalafmt sparkFixtureTests/Test/compile` (Windows): compiles under Scala 2.12 with `-Xsource:3` and the unused-warning flags, with no warnings.
- `sbt -batch check` (Windows), first attempt: rc=1. The JVM could not reserve memory ("The paging file is too small", errno 1455). No test ran.
- `sbt -batch check` (Windows), retry: rc=0, ending with "all check steps passed; updated .claude/.last-test-run". Totals: 1573 reported, 1443 succeeded, 0 failed, 0 errors, 130 canceled. sparkFixtureTests on Windows: 0 succeeded, 0 failed, 34 canceled (by design).
- `bash scripts/wsl-sync.sh`: rc=0, run twice (before the per-suite runs and before the final run).
- WSL (`~/src/scholarchain-cloud`, OpenJDK 17.0.21): `sbt -batch "sparkFixtureTests/testOnly ..."` in two groups for memory (2 suites: 9/9 passed; 4 suites: 25/25 passed).
- WSL: final full run `sbt -batch sparkFixtureTests/test`: 34 run, 34 succeeded, 0 failed, 0 canceled, 0 ignored. "All tests passed."

TEST RESULTS (final WSL run, passed/failed/canceled):
- CollaborationFixtureSpec 9/0/0:
  - identity: only ACCEPTED links merge; REJECTED, UNRESOLVED, CONFLICT never do
  - job 2: pair weights, first and last years per window, outside years excluded
  - job 2: one canonical edge per pair (reversed pair merged), core edge IDs
  - job 2: support rows and representative works for A-B; no support from w5 or w6
  - job 2: the self pair from the a3-a4 merge is dropped; duplicates within w3 collapse
  - job 3: P, C, T, A, M, M works, W per researcher and window, by hand
  - job 3: W_r equals T_r on consistent data, so no stats violation is emitted
  - job 1: researchers per window are those with AUTHORED works in the window
  - job 9: presence, deltas, and component overlap for W1 > W2, by hand
- CommunitiesFixtureSpec 7/0/0:
  - two dense groups joined by one bridge edge are two communities
  - community table: sizes, internal and cross-community edge counts, component
  - cross-community edges: exactly the bridge d-e with both communities and its weight
  - communities never span components; the integrity check is empty
  - bridge measures by hand: bridge endpoints, inner members, isolated researcher
  - tie: m joins exactly one triangle community, and the measures follow by hand
  - determinism: the same seed gives the same assignment; IDs depend only on members
- ComponentsFixtureSpec 4/0/0:
  - every researcher gets its component; isolated researchers are singletons
  - windows are independent graphs: shared IDs do not join components across windows
  - component table: one row per component with its size; no integrity violation
  - summary: largest-component fraction and singleton count per window
- CorenessFixtureSpec 5/0/0:
  - path: coreness 1 everywhere (weights ignored)
  - triangle plus pendant: triangle 2, pendant 1
  - 5-clique: coreness 4
  - two 4-cliques joined by a bridge: coreness 3, including the degree-4 endpoints
  - star and isolated researcher: centre and leaves 1, isolated 0
- PathsFixtureSpec 5/0/0:
  - shortest distance, path count, and the deterministic lexicographic tie-break
  - depth bound: exactly max-depth hops is found, one hop more is not
  - unreachable pairs and endpoints that are not researchers of the window
  - hop evidence: one row per hop with the coauthor edge, its weight, and its works
  - path-length estimate equals the exact answer on fully sampled components
- AdversarialFixtureSpec 4/0/0:
  - a window graph with researchers but no edges: everything is a singleton
  - a completely empty graph: every job runs and every output is empty
  - an edge to a researcher missing from the window is an integrity violation
  - hostile Unicode names are data: kept exactly, never merged by name, never parsed

Failing tests: none, so no owning agent to name.

VALIDATION RESULTS (coverage by work-order item):
1. Pair weights and distinct counts:
   - Duplicate A-B pair across works w1, w2, w3, and the same pair reversed (B,A) on w2.
   - Self pair from the ACCEPTED merge of a3 and a4: 2 dropped rows, one each for 2003-2004 and 2001-2004.
   - The 5 mapped pairs on w3 collapse to 3, giving 4 collapsed rows.
   - REJECTED g1-h1, UNRESOLVED u1-u2 and CONFLICT k1-k2 do not merge, and their reason codes are checked.
   - Checked per researcher and window: P_r, C_r, T_r, A_r, M_r, the M_r work IDs (bounded list plus complete count, including a truncated case), W_r, jointPublicationCount, first and last year.
   - Three windows: 2001-2002, 2003-2004, 2001-2004. Every boundary year from 2001 to 2004 is included; works in 2000 and 2005 are excluded.
   - Edge IDs equal core `CoauthorEdgeId.of`; every pair is in canonical order.
2. Components:
   - 5 components, including 2 singletons.
   - Run summary (`Reports.graphAnalytics`): largest fraction 4/11 and singleton count 2; a second window gives 2/3 and 1.
   - Windows that reuse the same IDs stay independent graphs.
3. Communities:
   - Two weighted K4 groups joined by one bridge give two communities, plus a separate triangle component and an isolated researcher.
   - Checked: sizes, internal edges 6/6/3/0, the single cross-community edge, and that no community spans components.
   - Bridge measures by hand: cross degree, participation coefficient 0.375 / 0 / 0.5 / 4/9 and null for no coauthors, distinct communities connected.
   - Tie vertex m joins exactly one community.
   - The same seed reruns identically; a different seed gives the same community IDs on the clear structure.
4. Paths:
   - Distance 2 with 2 shortest paths and the lexicographic tie-break [s,a,t].
   - Depth bound 4: a 4-hop path is FOUND, a 5-hop path is DEPTH_BOUND_REACHED.
   - UNREACHABLE across components and for a singleton; ENDPOINT_NOT_IN_WINDOW for a vertex absent from one window and for an unknown ID.
   - Hop evidence: edge ID, weight 5, works, support pointer, hop IDs.
   - Path-length estimate exact on a 6-vertex path (mean 7/3, effective diameter 4, max 5, 30 pairs), on a 4-cycle (4/3, 2, 2) and on a 3-vertex star (4/3, 2, 2).
5. K-core: path, triangle plus pendant, K5, two K4 joined by a bridge, star, isolated vertex. Every window reuses the same IDs.
6. Adversarial:
   - Empty graph, as a window with vertices but no edges and as fully empty inputs, for jobs 1 to 8.
   - An edge to a researcher who has no AUTHORED work in the window is reported by job 3 (EDGE_ENDPOINT_WITHOUT_AUTHORED_WORK), job 4 (COMPONENT_VERTEX_NOT_RESEARCHER), job 8 (CORENESS_VERTEX_NOT_RESEARCHER) and job 7 (BRIDGE_DEGREE_NE_DISTINCT_COAUTHORS).
   - Hostile names (bidi override, combining mark plus emoji plus zero-width joiner, SQL, a prompt-injection sentence, a `${jndi:...}` template) are kept exactly; two mentions with the same name and no ACCEPTED link are not merged.

ASSUMPTIONS:
- The graph-only jobs (4 to 8) do not check the researcher ID format, so their fixtures use readable vertex IDs like "a" and "s" for hand-checkability. Jobs 1 to 3 use real core identity IDs.
- Hostile bidi and emoji characters are built from code points: Scala 2.12 rejects literal bidi characters in source.

RISKS:
- Two jobs pass an edge to a non-researcher endpoint through without a violation of their own. Job 6 silently leaves it out of cross-community and internal edge counts. Job 5's search can route a path through the non-researcher vertex. The pipeline still reports the edge through jobs 3, 4, 7 and 8, so this is not a gate failure. No test asserts a job 6 or job 5 violation because none is documented. spark-engineer may want to decide whether those jobs should report it too.
- The community tests assert the documented invariants plus a derivation that holds for any seed; they do not assert which side the tie breaks to.
- Not covered: job 10 (semantic summaries) and job 11 (export), which the work order did not list.

MANUAL ACTION REQUIRED:
- The failed first `sbt check` left three JVM crash logs in the repo root: C:\Users\majee\scholarchain-cloud\hs_err_pid1908.log, hs_err_pid28876.log and hs_err_pid40196.log (all 22:19:33-34; .gitignore excludes them). I may not delete files outside tests/**, so please delete them by hand.
- Windows ran out of memory while the WSL VM was holding memory; the retry worked a minute later.

BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of tests/spark-fixtures/** together with spark-engineer's Phase 6 work, then the human gate.
