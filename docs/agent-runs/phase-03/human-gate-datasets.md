\# Human gate: Phase 3, dataset half



Date: 2026-11-01

Decided by: Salwa



Reviewed: three code reviews (REQUEST\_CHANGES, REQUEST\_CHANGES, APPROVE) and two repairs. Validator: 155 checks passed, 0 failed. 25 files under datasets/, none ignored by git, nothing downloaded.



Accepted: the dataset manifest, scripts, schemas, and synthetic samples. All sample data is made up. On 2026-10-31 I checked that DOI 10.5555/synthetic.sc.0001 does not resolve (DOI not found). The ORCID identifier ranges were confirmed from two ORCID pages. Crossref JSON Lines and DOI order were confirmed from the Crossref 2025 public data file page.



Still open: 68 UNVERIFIED fields and 8 PENDING\_DOWNLOAD blocks. I resolve them after the real downloads. The ORCID license is UNVERIFIED.



Known limits accepted: m1, m2, m4, m5, m8, m9, r2 symlink, r2 short names, r2 test manifest, r3 awk escape, r3 exact url test, r3 orcid gzip keep, an --out path outside datasets/ chosen by the human, and the DBLP full download having no size cap or free space check (acceptable for a dump of about 1 GB).



Process notes: during repair 1 the dataset engineer wrote one temporary file outside the repository (AppData\\Local\\v.out) and deleted it. In repair 2 scratch files stayed in the session scratchpad. The keyword guard falsely blocked one edit that contained the words AWS account ID, and the agent used the Edit tool instead. Repair rounds used: 2 of 2. The third review covered only the repair 2 changes.



Disk: about 12 GB free on 2026-11-01. I need about 30 GB free before Phase 4.



Next: the domain engineer half of Phase 3. The next commit is a checkpoint for the dataset half, not the Phase 3 commit.

