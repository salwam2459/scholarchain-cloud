\# Human gate addendum: late evidence records and skeleton folders



Date: 2026-11-02

Decided by: Salwa



Why: an audit of Phases 0 to 2 against docs/course/spec.md on 2026-11-02 found missing evidence. The Phase 1 agent-report.md had been committed empty in b950794, and Phase 1 had no prompt.md and no saved probe results.



Done:

1\. Phase 1 agent-report.md, prompt.md, and probes.md were written as late records by the orchestrator, copied by script from the saved Claude Code transcripts. Each file says so in its heading. Probe 6 was run on 2026-11-02.

2\. I created the empty top level folders and the empty module source roots by hand, each with an empty .gitkeep file, to meet the Phase 2 work order (spec lines 1035 to 1036). Owners fill them later. This is a manual change by the human.

3\. I created docs/agent-runs/version-record.txt. Terraform, AWS CLI, Docker, and uv are not installed yet and will be added when they are.

4\. I added a short record of the instructor's approval of Scala 2.12 to phase-02/decisions.md. The exact wording was not saved.

5\. For probe 5, I created ProbeDummy.scala myself in a second Command Prompt window, then deleted it after the test.



Disclosures that stay as they are: the Phase 2 prompt.md is the orchestrator's relay, not verbatim; the Phase 0 prompt has escaped characters; the Phase 0 human gate note was written late.



Known open items: .mcp.json falls back to latest for MCP server versions; the Docker image has never been built because Docker is not installed; the README agent catalog and the Reproducing the agentic workflow section are due in Phase 17.

