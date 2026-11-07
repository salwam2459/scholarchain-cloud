# Phase 4: work order

Copied verbatim from `docs/course/spec.md` lines 1107 to 1198 (the Phase 4 section; line 1200 is the Phase 5 heading).

## Phase 4: implement raw ingestion and Hadoop MapReduce

Purpose:

Create the first required big-data processing stage and prepare the records from which the collaboration graph will be built.

Why:

DBLP XML and external scholarly snapshots contain large numbers of mostly independent records. MapReduce is appropriate for parsing, canonicalization, key-based grouping, blocking, joins, deduplication, author-mention extraction, and expansion of each publication into candidate coauthor pairs.

Use this work order:

```text
Use the hadoop-engineer agent to implement the ScholarChain Hadoop MapReduce pipeline.

Required jobs:

1. DBLP record extraction
- Read complete DBLP publication records without splitting an XML record across mappers.
- Support the selected DBLP record types present in the chosen snapshot.
- Extract DBLP key, title, author sequence, year, venue fields, ee links, URLs, and record type.
- Emit valid normalized WorkRecord and AuthorMention records.

2. External source normalization
- Implement one normalizer per selected dataset.
- Map source fields into shared contracts without losing source-specific IDs.
- Preserve author identifiers, affiliations, topic identifiers, abstracts, and work identifiers when available.
- Write malformed and unsupported records to versioned reject outputs.

3. Exact identifier extraction and join preparation
- Normalize DOI, arXiv, ORCID, OpenAlex, Semantic Scholar, and other selected identifiers.
- Emit exact-identifier keys and duplicate or conflict counters.

4. Researcher and work blocking
- Emit bounded candidate blocks using normalized names, initials, coauthor context, title, year, venue, affiliation, and source.
- Prevent pathological common-name or title blocks from overwhelming reducers.

5. Candidate feature construction
- Join records within blocks.
- Compute deterministic match features.
- Emit MatchCandidate records rather than final guesses hidden inside logs.

6. Publication team extraction
- Emit one publication-team record containing the ordered author mentions for every retained work.
- Emit author-paper records keyed by author mention and work ID.
- Emit candidate unordered coauthor pairs for every paper with at least two authors.
- A paper with n authors generates n * (n - 1) / 2 candidate pairs before duplicates are consolidated.
- Preserve work ID, year, author position, and source provenance on every pair record.
- Count and report unusually large author teams because they can create quadratic pair expansion.

7. Graph export preparation
- Emit partitioned work, author-mention, team, pair-candidate, topic, institution, and other selected enrichment files for Spark.

Required operational behavior:
- Hadoop counters for input, accepted, rejected, duplicate, conflict, oversize block, oversize author team, emitted pair, missing key, and schema failure records.
- Explicit partition strategy.
- Idempotent output paths containing run ID and dataset snapshot.
- No mutable shared state across map or reduce tasks.
- Compression for intermediate outputs.
- Deterministic outputs for deterministic inputs.
- Unit tests for parsers, pair generation, normalization, and key functions.
- Mini-cluster or local integration tests for representative jobs.
- A bounded EMR smoke-run script owned by the infrastructure workflow, not by this agent.

Run sbt check and the local bounded pipeline.
Report job graph, mapper and reducer key-value contracts, partition counts, counters, rejected records, output paths, maximum observed team size, largest pair expansion, and the largest observed blocking group.
```

Required Hadoop data flow:

```text
DBLP XML --------------------> DBLP parser --------------------------+
                                                                    |
OpenAlex/ORCID/etc. ---------> source normalizers ------------------+--> identity-link inputs
                                                                    |
publication teams -----------> author-paper and pair expansion -----+--> coauthor pair candidates
                                                                    |
all normalized records ------> blocking-key mappers ----------------+--> candidate identity groups
                                                                    |
all prepared records -----------------------------------------------+--> S3 curated MapReduce output
```

Gate:

- At least two real MapReduce jobs execute, not local collection operations disguised as MapReduce.
- DBLP parser handles record boundaries correctly.
- Pair generation passes hand-checkable papers with 1, 2, 3, and larger author lists.
- Counters and reject outputs are visible.
- Repeated runs with the same input produce equivalent logical output.
- Sample results contain provenance.
- Test engineer adds adversarial XML, Unicode, missing-field, duplicate-ID, common-name, and giant-team cases.
- Code reviewer returns APPROVE.

## Project scope decisions

1. Enrichment datasets (OpenAlex, Crossref, ORCID) are built as bounded DOI driven subsets taken from a bounded DBLP slice. No full dataset downloads. DBLP may be used as a smaller subset, with actual counts reported and experiments run at several sizes.
2. AWS spend is kept under $25 as a recommended maximum for the whole project, not an enforced cap.
3. Only critical and major review findings are fixed. Minor findings go to known limits. One review and one repair per phase.
4. Evidence files for the phase are written once, at the end, in one pass.
5. Local Hadoop tests run on Linux in WSL Ubuntu with JDK 17. Tests that need the Hadoop runtime cancel with a clear message on Windows so sbt check stays green there.
6. Anonymous API use of OpenAlex and ORCID stays bounded and rate limited, with no account and no contact address. Terms stay recorded as unverified limits.
7. Crossref reuse wording is recorded as terms, not as a license.
8. The Phase 4 local pipeline uses the journals/ and conf/ DBLP key prefixes with 200 DOIs per enrichment source.
9. No Test scope logging backend. Tests and the pipeline read counters with Job.getCounters() and write a counters report file.
10. The YARN and MapReduce mini clusters are not needed.
11. AWS work runs in the human's own AWS account. Bedrock pricing and credit eligibility are checked before Bedrock is enabled.
12. Dataset subsets are documented with their selection criteria, actual sizes and limitations, and the experiments must show performance at more than one dataset size.
