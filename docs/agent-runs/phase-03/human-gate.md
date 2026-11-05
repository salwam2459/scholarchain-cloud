Phase 3 human gate (datasets half and domain half)



What was reviewed

Datasets half: dataset manifest, fetch and sample scripts, schema notes, synthetic samples. code-reviewer verdict APPROVE after two repairs (files with suffix datasets). Committed earlier in 844067d.

Domain half: core domain records, stable ID functions, enums, configuration loader, serialization and schema version tests, frozen wire examples, validation. code-reviewer gave REQUEST\_CHANGES twice, then APPROVE after repair 02 (files with suffix domain).

sbt check passes: 377 tests on Scala 3.3.6 and 377 on Scala 2.12.18, 754 total, 0 failed.



Accepted and rejected

Both halves accepted as approved by the final reviews. Nothing was rejected outright. Repair 02 of the domain half was limited to the evidence ID collision (M1) and WorkId.of (m1).



Manual changes

None to source files. Human authored: prompts, decisions, and this note.



Decisions made at this gate

1\. A researcher with an identity anchored ID may list an ORCID in externalIds. Allowed for now, to be settled in Phase 5.

2\. COMMUNITY evidence may target a member. Accepted.

3\. Path direction is part of the evidence ID. Accepted.

4\. Evidence IDs include run ID and provenance fields, so the same item cited in different runs or by different producers gets different IDs. Accepted.



Known limits accepted, not fixed

DOI lowercasing covers all Unicode though a comment says ASCII. The timestamp scan misses aliased imports. Degenerate graph paths are accepted. Four record types are exempt from provenance, as accepted in repair 01 (listed in repair-01-domain.md).

Guard hook false positives, no action: wording about account IDs, a Scala environment read call, a search pattern containing the test marker file name.



Remaining risks

1\. Typesafe Config may need shading in job JARs for EMR. Phase 4, build-engineer.

2\. Readable work and researcher IDs may need escaping in S3 keys, Neptune IDs, and URLs. Phase 7.

3\. The dataset manifest still has UNVERIFIED fields and PENDING\_DOWNLOAD blocks, including the ORCID license. They are resolved after the real downloads. The newer ORCID (October 2026) and Crossref (March 2026) files are to be cited then.

4\. The domain sources were untracked until this commit, so the repair rounds have no git diff baseline.



Accepted commit hash: recorded in commit.txt.

