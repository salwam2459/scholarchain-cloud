# Phase 6: work order

Copied verbatim from `docs/course/spec.md` lines 1249 to 1348 (the Phase 6 section; line 1350 is the Phase 7 heading).

## Phase 6: build the temporal coauthorship graph and run Spark analytics

Purpose:

Convert resolved publication and researcher records into a temporal weighted collaboration graph and compute the measures required by the three research questions.

Why:

MapReduce prepares records and pair candidates. The main research problem, however, requires iterative graph algorithms, repeated aggregations, community computation, path analysis, and temporal comparison. Those operations are better suited to Spark's distributed execution model.

Use this work order:

```text
Use the spark-engineer agent to implement the ScholarChain Spark collaboration-analysis pipeline.

Required jobs:

1. Canonical researcher and authorship builder
- Read accepted researcher and work entity links plus Hadoop author-paper outputs.
- Construct canonical Researcher, Work, AUTHORED, Topic, Institution, and Venue tables.
- Preserve unresolved author mentions without forcing a merge.
- Validate that every canonical authorship edge points to existing nodes.

2. Temporal weighted coauthorship graph builder
- Map Hadoop pair candidates onto canonical researcher IDs.
- Drop self-pairs created by identity resolution.
- Canonicalize pair order so each logical undirected pair has one identity.
- Aggregate duplicate pairs.
- Store jointPublicationCount, firstCollaborationYear, lastCollaborationYear, and supporting work IDs or a stable pointer to them.
- Support configurable year windows.

3. Researcher collaboration breadth and team-size statistics
For each researcher and time window compute:
- publicationCount P_r
- distinctCoauthorCount C_r
- totalCoauthorOccurrences T_r
- averageCoauthorsPerPaper A_r
- maximumCoauthorsOnOnePaper M_r
- weightedDegree W_r
- the work IDs responsible for M_r
Keep every component visible. Do not replace these measures with one opaque collaboration score.

4. Connected components
- Compute connected components of the researcher coauthorship graph.
- Store component ID and component size.
- Report the fraction of researchers in the largest component and the number of singleton researchers when applicable.

5. Researcher connectivity and path support
- Provide a scalable method for shortest paths between selected researcher pairs.
- Materialize or cache bounded path evidence for benchmark queries.
- Where feasible, estimate component-level average path length or effective diameter using sampling or another documented scalable method.
- Never compute all-pairs shortest paths by collecting the graph on the driver.

6. Collaboration communities
- Compute a documented community method appropriate to the selected Spark stack, such as label propagation or another justified algorithm.
- Store community membership, community size, and cross-community edges.

7. Bridge analysis
- Compute at least one documented bridge measure such as exact or approximate betweenness centrality, cross-community degree, or participation coefficient.
- Record algorithm parameters and approximation strategy when exact computation is impractical.
- Report the number of distinct communities directly connected by each selected researcher when derivable.

8. K-core or equivalent dense-subgraph measure
- Compute coreness or a justified alternative that captures whether a researcher is embedded in a dense collaboration structure.
- Test against small hand-checkable graphs.

9. Temporal collaboration analysis
- Recompute selected metrics over configured time windows or yearly snapshots.
- Measure changes in distinct coauthors, team sizes, component membership, community membership, and bridge behavior.
- Do not compare windows with incompatible inclusion rules without stating the limitation.

10. Semantic-context preparation
- Produce researcher-profile summaries, community summaries, collaboration-path summaries, and selected paper or topic summaries for later embedding.
- Summaries must be generated from computed data and source records, not invented metrics.

11. Export
- Write partitioned Parquet node, edge, metric, community, component, path-evidence, and semantic-summary tables.
- Produce load manifests for Neptune, DynamoDB, S3 Vectors, and ordinary S3.

Operational requirements:
- Explain partitioning and shuffle boundaries.
- Avoid collecting the full graph on the driver.
- Configure checkpointing where iterative algorithms require it.
- Emit counts and invariant failures.
- Make every run reproducible from a run manifest.

Run sbt check, a local or small-cluster Spark integration test, and a bounded EMR Spark run.
Report stage DAGs, partition counts, shuffle metrics, graph counts, component counts, community counts, metric distributions, path-test results, temporal windows, rejected integrity violations, and output paths.
```

Gate:

- Spark performs real distributed transformations and graph analytics.
- No complete graph is collected to the driver.
- Distinct coauthor counts and pair weights pass small known-graph tests.
- Connected components, community assignment behavior, path queries, and k-core or equivalent tests are demonstrated on hand-checkable fixtures.
- Every bridge measure is defined and its limitations are stated.
- Time windows are explicit in outputs.
- Partition and shuffle behavior are documented.
- Code review returns APPROVE.

## Project scope decisions

1. Spark runs locally in WSL for the integration tests. The bounded EMR Spark run is prepared as a dry run script only, like Phase 4. The real EMR run happens with deployment (Phases 14 and 15), after my AWS account exists.
2. Inputs are the real bounded outputs of Phase 4 and Phase 5: the J09 export, the Hadoop author paper outputs, and the final entity resolution decisions (only ACCEPTED pairs merge, unresolved mentions are preserved).
3. Year windows are configured in config and are written explicitly into every output path and table.
4. Bridge measures are cross community degree and participation coefficient, with their limitations stated. Betweenness is not required.
5. The community method is chosen by the spark-engineer from what the Spark 3.5.6 stack offers, documented with its limits. Any new dependency goes through the dependency ledger.
6. Only critical and major findings are fixed, with one review and one repair, and evidence is written once at the end.
7. No AWS calls in Phase 6.

## Orchestration instructions given with the work order

Verbatim from the human's Phase 6 start message (step 1 is this file):

> 2. Follow the ownership map. Plan the work in three chunks for the spark-engineer and the other owning agents:
>    A: jobs 1 to 3 (canonical tables, temporal weighted coauthorship graph, breadth and team size statistics).
>    B: jobs 4, 6, 7 and 8 (connected components, communities, bridge measures, k-core).
>    C: jobs 5, 9, 10 and 11 (paths, temporal windows, semantic summaries, Parquet export, load manifests, the run manifest, the EMR dry run script).
>    Then the test-engineer adds hand checkable fixture tests for the gate (known graph pair weights and distinct counts, components, communities, paths, k-core).
>
> 3. Run chunks A to C and the fixture tests one after another without stopping, unless something is BLOCKED-ON or needs a decision only I can make. Do not start the review. Return one combined report with everything the spec's report list asks for that can be produced locally, and tell me exactly what I must do next.
>
> Add nothing beyond the spec.

## Scope decisions and known limits recorded at the end of Phase 6

The human made these decisions after the implementation and the code review, and gave them in the evidence-pass instruction. They were not part of the work order at the start of the phase. Items 3 to 11 match the known limits the human told code-reviewer not to report. Item 5 is a minor risk the reviewer raised that the human accepted as a known limit.

1. The load manifest and reproduction manifest are not promoted to core contracts in Phase 6. That promotion is the first step of Phase 7.
2. The EMR config with checkpoint interval 1 is not added in Phase 6. It is needed for the real EMR run and belongs to Phases 12 to 15.
3. Jobs 5 and 6 do not report the missing endpoint violation. Jobs 3, 4, 7 and 8 already catch it, and adding it to 5 and 6 is out of scope.
4. No topic summaries. The inputs do not link topics to works.
5. The wrong "by construction" sentence at Reports.scala line 49 (W_r equals T_r by construction) is a minor inaccuracy. It is documented as a known limit and not fixed in Phase 6.
6. The 1,015 unmerged identity groups (6,375 researchers share an ORCID iD with another researcher) are a known limit of the cautious merge rule. The graph is more split as a result. Revisit if time permits.
7. Merge errors from the Phase 5 probabilistic path (71.8% precision) carry into the graph as a known limit.
8. The guard hook false positives and the out of date .claude/commands/run-pipeline.md are known limits. The doc is fixed in Phase 17.
9. The EMR run is a dry run only. The real run comes in Phases 12 to 15.
10. WSL memory kills during development are a known operational limit.
11. Phase 4 and Phase 5 known limits carry over.
