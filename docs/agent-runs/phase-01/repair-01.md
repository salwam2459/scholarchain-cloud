Phase 1 repair 01



Reason: the Phase 1 validator warned that factory-engineer.md lacked the course report fields STATUS and BLOCKED-ON.



Work order given to the orchestrator:

Use the factory-engineer agent to amend .claude/agents/factory-engineer.md only. Add the course's report fields STATUS and BLOCKED-ON to its report contract, following the field definitions in docs/course/spec.md. Do not change any other file. Present the diff and stop for human ratification.



First result: the agent proposed adding only three fields (STATUS, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE). I rejected it because the course specification requires thirteen report fields.



Correction given: revise the amendment so the report contract ends with the complete field list from docs/course/spec.md, in the same order, plus the rule that a command is never reported as successful unless the successful output was observed. Keep the existing eight section report order. Change no other file.



Second result: I approved this version. I checked the end of the file on disk. It has all thirteen fields in spec order, the observed output rule, and the final statement that no constitutional change takes effect until a human ratifies it and the session restarts.



Human note: this record was written by me on Oct 24.

