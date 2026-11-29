# Phase 11: prompts

RECONSTRUCTED in Phase 17 (2026-11-29) by the orchestrator on the human's explicit instruction ("fill phase 10 and 11 prompt.md ... from transcripts and git log only, each marked reconstructed"). The original file was never written. Source: Claude Code session transcript `3aacb820-973f-4444-9ba0-8602f8243f3c.jsonl`. Every human message in that session is reproduced verbatim and in order, with its transcript timestamp and line. Paste wrappers, command echoes, agent hand-backs and hook feedback are omitted. Nothing inside a message was changed.

---

## Prompt 1 (2026-11-13T23:18:32.277Z, transcript line 7)

Start Phase 11: adversarial testing and full repository review, spec lines 1660 to 1747.

Step 1, testing. Use test-engineer on the complete repository produced through Phase 10. Add adversarial tests without modifying production code.

Required categories:
- Malformed and truncated DBLP XML.
- Unicode normalization and confusable characters.
- Duplicate and conflicting DOI records.
- Common author names and reordered author lists.
- Very large blocking groups.
- Coauthor edges with unresolved or conflicting researcher endpoints.
- Empty and disconnected graphs.
- Distinct degree, component, shortest path, bridge, and k-core known graph cases.
- Large team pair expansion and common name researcher resolution cases.
- Missing topic, institution, abstract, or researcher profile metadata.
- Duplicate vector keys and stale model versions.
- Prompt injection in title, abstract, and full text chunks.
- LLM malformed JSON and fabricated identifiers.
- Unsupported answer claims.
- Neptune timeout.
- DynamoDB conditional write conflict.
- S3 Vectors throttling or transient failure.
- Replayed workflow and idempotency.
- API authentication, authorization, malformed bodies, and timeouts.
- Logging redaction.
- Configuration omissions.

Run all tests that do not require live AWS. Run bounded AWS integration tests only under the approved profile. Leave any production defect exposed by a failing test. Report it to the owning agent instead of changing production code. Report exact test counts, failures, coverage by requirement, and residual risks.

Step 2, review. Use code-reviewer to perform an adversarial read only review of the complete repository and the full current diff, in this order:
1. Correctness and data loss.
2. Contract and schema drift.
3. Artifact ownership violations.
4. Security, secrets, IAM assumptions, and injection risks.
5. Hadoop and Spark distribution mistakes.
6. Entity resolution over-merging and unreported uncertainty.
7. Storage idempotency and provenance.
8. RAG grounding and unsupported claims.
9. API behavior and failure handling.
10. Tests that would pass even if the behavior were broken.
11. Documentation claims not supported by implementation.
12. Cost and cleanup risks.

Verify every candidate finding against the actual files before reporting it. For each finding provide severity, file and line, concrete failure input, expected impact, and owning agent. Return APPROVE or REQUEST_CHANGES. Do not edit any file.

Step 3, repair loop, only if there are findings: group findings by owner, each owning agent gets only its findings plus necessary context, the agent fixes its owned artifacts and runs its gate, test engineer reruns the relevant adversarial tests, code reviewer rereads the complete diff, repeat until APPROVE or a decision only I can make.

Plan your own chunking of the 20 test categories across however many steps make sense, and run them one after another without stopping, unless something is BLOCKED-ON or needs a decision only I can make. Add nothing beyond the spec. Return one combined report with exact test counts, failures, coverage by requirement, residual risks, and the review verdict, and tell me exactly what I must do next.

---

## Prompt 2 (2026-11-14T06:44:16.230Z, transcript line 1010)

Decisions:
1. F3: require readiness-v2. The jobRegistry field is a real shape change to an already-shipped, already-reviewed contract, so it gets a version bump like every other shipped contract change this phase.
2. er-v2: accept the given-name guard into the policy. Do not label a fresh L08 gold sample right now, that costs more time than the project has left. Document the evaluation bias (the precision jump comes from replaying the same labels the guard was derived from) as a known limitation in human-gate.md, to revisit only if time remains at the end.
3. Point-in-time recovery on the job registry table stays off, its default. It holds transient operational and idempotency state capped at 30 days, not a permanent audit record.
4. The five AWS integration suites are recorded as not run for Phase 11, known limit, deferred to Phase 12 onward.

Assemble agent-report.md, test-report.md, review-report.md and the repair-NN.md files from this session, the same way as the last few phases. I'll write prompt.md and human-gate.md myself.
