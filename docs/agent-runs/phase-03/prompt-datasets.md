# Phase 3 (dataset half): work orders given to the orchestrator

## Work order: dataset-engineer

Start Phase 3 (Contracts and manifests). Follow the Phase 3 work order in docs/agent-runs/README.md exactly. Run only dataset-engineer now. Do not run domain-engineer until I say so.

Facts I verified on 2026-10-31. Put them in the manifest with the verification date:
DBLP: https://dblp.org/xml/ has dblp.xml.gz (about 1.0 GB, replaced monthly), dblp.xml.gz.md5, and dblp.dtd (13 KB). License CC0 1.0. The manifest must store the md5 and the download date.
OpenAlex: s3://openalex, anonymous access with --no-sign-request, folders data/jsonl and data/parquet (works, authors, institutions, sources, and more). Full size is about 1.5 TB, so only a small slice is ever used. License: read LICENSE.txt in the snapshot. Not confirmed yet.
ORCID: 2025 public data file at https://doi.org/10.23640/07243.30375589.v1, XML, CC0 badge on the page, size not confirmed.
Crossref: 2025 public data file at https://doi.org/10.13003/87bfgcee6g, JSON Lines, 197 GB, with a 24 MB sample of 100 files for prototyping. License of the data itself not separately confirmed.

Rules:
1. Do not download any dataset and do not run any download command. Write the manifest, schemas, and scripts only. I will run the downloads myself.
2. Samples that go into git must be small, a few hundred records at most, and must not be hidden by .gitignore. If a sample name would be ignored, tell me instead of editing .gitignore.
3. Mark anything not confirmed above as UNVERIFIED in the manifest. Do not invent file names, sizes, or licenses.
4. When dataset-engineer finishes, stop and give me all the report fields. Do not start the code review yet.

## Repair 1 prompt

Run dataset-engineer to repair the Phase 3 datasets output. This is repair 1 of at most 2. Fix only these, and only inside datasets/**:

Major findings, all four:
1. OpenAlex: a sample run must not save a cut off file under its real name. Save samples under a clearly different name or folder, so a later full download can never reuse them.
2. Remove the VERIFIED label from every claim I did not verify. I verified only: DBLP files and license; OpenAlex bucket, anonymous access, folders, and size; ORCID DOI and XML; Crossref DOI, size, and the 24 MB sample. Fix the contradiction between dblp.md and the manifest about the DTD claim.
3. Mark every fact written from memory as UNVERIFIED, including purpose, record type, update method, privacy, and limitation fields for all four datasets.
4. Crossref: the script must never start a torrent client. Download only through a direct URL that is recorded in the manifest. If none is recorded, print manual instructions for me and stop.

Minor findings to fix: m3 (Crossref full download needs a hard size limit and a refusal when free disk space is under 60 GB), m6, m7, m10 (nothing written outside datasets/), m11 (remove the ORCID identity evidence rule; it belongs to entity-resolution-engineer, leave a note for them), m12 (add documentation links and a staleness note for ORCID and Crossref, as docs/course/spec.md requires), m13, m14 (add validator checks that would fail on majors 1 and 4).

Also: replace the DBLP sample key homepages/00/0003 and any other key with an obviously fake key such as synthetic/person1. Cite the ORCID ranges from https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier: iDs are typically assigned between 0000-0001-5000-0007 and 0000-0003-5000-0001, or between 0009-0000-0000-0000 and 0009-0010-0000-0000. The fake block 0000-0000-0000 is outside both documented ranges.

Do not fix m1, m2, m4, m5, m8, m9. List them in the manifest as known limits instead. Do not download anything. When done, give me all the report fields and stop. Do not start the code review.

## Repair 2 prompt

The second ORCID page is the announcement at https://community.orcid.org/t/orcids-identifier-range-expanded/3399. It quotes the old range and the new range word for word. The first page is the support article “Structure of the ORCID Identifier”.
Crossref JSON Lines is VERIFIED. The Crossref 2025 public data file page states it, and I read that page on Oct 31, 2026. It also says records are sorted by DOI.
Fix these minors: the free space check (it can read the wrong column when a drive name has a space, and your disk has little room), the missing validator test for DBLP, and the Crossref label. Also add a size cap and free space check to the ORCID full download, since that is a risk the reviewer raised. Skip the symlink guard (your Windows setup can’t create native symlinks), the short folder name idea, and the test manifest option. Those become known limits.
