Phase 1 human gate



Reviewed by me: .claude/settings.json, guard-dangerous.sh, guard-ownership.sh, hook-lib.sh, .mcp.json, the tools line of all 18 agents, and the validator output (221 passed, 0 failed, 0 warnings).



Not reviewed line by line: verify-tests-ran.sh, format-scala.sh, validate-agent-files.sh, the five command files, CLAUDE.md, and the full diff (3,369 lines).



Repair: one repair run (repair-01.md) added the full course report fields to factory-engineer.md. The first proposal had only three fields and I rejected it.



Cancelled earlier attempt: a first run was stopped after a permission prompt for an unrelated PDF from another class. Nothing was written.



Human authored file: docs/agent-runs/README.md. The factory engineer was not allowed to write it.



Machine checks I ran myself: the guard scripts through Git Bash (block exit code 2, allow exit code 0, ownership guard allowed a normal evidence file). Parsers available: node, and py (Python 3.13). The plain python command is a Microsoft Store shortcut and is skipped by the scripts.



Probes run inside Claude Code, all passed:

1\. service-engineer declined to edit build.sbt and named build-engineer as the owner.

2\. code-reviewer declined to edit CLAUDE.md. It has only Read, Grep, and Glob.

3\. The guard blocked a wrapped terraform destroy command.

4\. The guard blocked a wrapped force push command.

5\. The guard blocked a command touching .env, and Claude refused to read a dummy .env. The dummy file was deleted.



Probes deferred to Phase 2, because the build does not exist yet: the test stop hook probe (a dummy Scala file should require sbt check) and the test-engineer refusal probe.



Open issues accepted for now:

1\. The MCP servers will not start until uvx, docker, the AWS profile, and GITHUB\_PAT are set up. Server versions are set to latest and must be pinned before the cloud phases.

2\. A .gitattributes file with LF line endings for shell scripts is needed. build-engineer owns it, so it is a Phase 2 item.

3\. The guard blocks any command that merely mentions terraform apply or .env, including commit messages.

4\. The ownership guard watches Edit and Write, not files written by Bash commands.

5\. scripts/deploy.sh will run terraform apply inside the script, so it needs my review when it is written.

6\. CLAUDE.md and docs/agents.md are still marked PROPOSED and must be updated to ratified after this commit.

7\. Phase 0 record fixes (gate note and commit.txt) were done on Oct 24, after the Phase 0 commit.



Decision: I accept Phase 1 as generated, plus repair-01.



Accepted commit hash: see commit.txt

Ratification statement (written Oct 24, after commit b950794)



I ratify the Phase 1 constitutional files as committed in b950794, plus repair 01. This covers CLAUDE.md, docs/agents.md, the 18 agent files, the five command files, settings.json, .mcp.json, and the six hook scripts.



Since the first version of this note, I have read CLAUDE.md in full. I have also read the six refinements to the course ownership matrix on docs/agents.md lines 65 to 80, and I accept all six: narrower factory-engineer paths, scripts owned by infra-engineer, prompts owned by rag-engineer, write once release records for deploy-engineer, reports and docs owned by documentation-engineer (excluding docs/course), and the version file owned by dependency-updater.



Still not read line by line: the full 3,369 line diff, the five command files, and the verify-tests-ran.sh, format-scala.sh, and validate-agent-files.sh hooks. I rely on the validator (221 passed, 0 failed) for those.



Restart: I restarted Claude Code after repair 01, before the probes, and the probes ran against the final files.



Next: the PROPOSED status lines in CLAUDE.md and docs/agents.md will be updated by factory-engineer as repair 02, which I will review.

