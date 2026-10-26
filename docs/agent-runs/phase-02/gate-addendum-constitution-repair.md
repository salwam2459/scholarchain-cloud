\# Human gate addendum: constitutional repair (Scala wording and guard)



Date: 2026-10-26

Decided by: Salwa



Reviewed: the code reviewer returned APPROVE on the repaired guard, the 46 new validator checks, and the tests row in CLAUDE.md. Validator result: 267 passed, 0 failed. Guard test inputs: 157, all as expected.



Ratified:

1\. Scala 3 and Scala 2.12 wording, and the core cross build rule, in CLAUDE.md and the build, domain, and spark agent files.

2\. The tests row in CLAUDE.md (a suite may depend on any module built for its own Scala version).

3\. The guard changes for review findings 1, 2, 3, 4, 8, and 9.

4\. The new block category GIT-EXEC-CONFIG. It only blocks more, so I accept it.

5\. The small loosening that lets simple read commands use \&>/dev/null on the test marker. Writes with >\&, <>, >, >|, and <<< stay blocked, so I accept it.



Accepted false positives: git diff, show, or blame naming a scripts file for non executors; git ls-files -o next to protected paths; git config --get diff.external; echo text containing words like source or command loses the AWS exemption.



Known limits, not fixed in this change: escaped words (finding 5), variable indirection (finding 6), rm after a newline, \\rm, env rm (finding 7), the wildcard touch on the test marker, persistent git settings (core.pager, core.fsmonitor, aliases, filter drivers, gpg.program, core.hooksPath, editing .git/config), and GIT\_PAGER set in front of a git command.



The guard is a text filter and a speed bump, not a sandbox. The real protection is the deny rules in settings.json, the permission prompts in manual mode, the code reviewer, and me.



Plan: one separate ratified change for the known limits after Phase 3 and before the Hadoop phase.



Evidence: docs/agent-runs/phase-02/repair-03-evidence/ (two diffs and the probe list).

