# Phase 3 (dataset half): orchestrator work orders to subagents

## dataset-engineer: first build

PHASE 3 WORK ORDER (dataset-engineer part only). Source: docs/course/spec.md, "Phase 3: define contracts, configuration, and dataset manifests". The domain-engineer part is a separate work order that will NOT run now. Do not touch modules/core.

Dataset-engineer work (verbatim from the spec):
- Create datasets/dataset-manifest.yaml for DBLP and every selected enrichment dataset.
- Include source, license, snapshot, format, size estimate, S3 prefixes, checksums, subset rule, schema, linkage keys, update method, limitations, privacy notes, and validation commands.
- Create bounded download and sample-generation scripts under datasets/scripts.
- Create representative legal sample files under datasets/samples, small enough for the repository.
- Create schema notes under datasets/schemas.
- Scripts must be idempotent and must not download a full corpus by default.

Gate items relevant to you: dataset manifest validation passes; sample scripts do not silently fetch large files; the reviewer will check that no dataset license, identifier, or source is invented.

Selected datasets: DBLP plus OpenAlex, ORCID, Crossref (three enrichment sources).

FACTS VERIFIED BY THE HUMAN ON 2026-10-31. Record these in the manifest with verification date 2026-10-31 and verified_by: human:
- DBLP: https://dblp.org/xml/ has dblp.xml.gz (about 1.0 GB, replaced monthly), dblp.xml.gz.md5, and dblp.dtd (13 KB). License CC0 1.0. The manifest must have fields for the md5 and the download date (leave the values empty or null, marked to be filled in at download time; the human will run the download).
- OpenAlex: s3://openalex, anonymous access with --no-sign-request, folders data/jsonl and data/parquet (works, authors, institutions, sources, and more). Full size about 1.5 TB, so only a small slice is ever used. License: to be read from LICENSE.txt in the snapshot. NOT confirmed. Mark it UNVERIFIED.
- ORCID: 2025 public data file at https://doi.org/10.23640/07243.30375589.v1, XML, CC0 badge on the page. Size NOT confirmed, so mark it UNVERIFIED.
- Crossref: 2025 public data file at https://doi.org/10.13003/87bfgcee6g, JSON Lines, 197 GB, with a 24 MB sample of 100 files for prototyping. The license of the data itself is NOT separately confirmed, so mark it UNVERIFIED.

HARD RULES FROM THE HUMAN:
1. Do NOT download any dataset and do NOT run any download command (no curl/wget/aws s3 cp/sync/ls against the sources, no executing your download scripts, no WebFetch of dataset files). Write the manifest, schemas, and scripts only. The human runs the downloads. Scripts may be syntax-checked only (for example `bash -n`), and you may run a script in a dry-run or help mode only if that mode makes no network calls.
2. Samples committed to git must be small (a few hundred records at most) and must NOT be hidden by .gitignore. Known issue from the Phase 2 gate: .gitignore ignores `dblp*.xml` and `*.xml.gz`. Check every sample path with `git check-ignore -v <path>`. If a sample name would be ignored, do NOT edit .gitignore (it belongs to build-engineer). Pick a name that is not ignored, or report the conflict. Because you may not download, samples must be hand-written, synthetic, and representative of the documented format. Label them clearly as synthetic in the file or an adjacent note. Do not present them as real records, and do not use real people's names, ORCIDs, or DOIs as if they were real data. Use obviously fictitious values or reserved example identifiers.
3. Mark anything not confirmed above as UNVERIFIED in the manifest. Do not invent file names, sizes, licenses, snapshot dates, checksums, or URLs. If a field is unknown, write UNVERIFIED with a note on how the human can confirm it.
4. Do not run cloud commands. S3 prefixes for our own data lake must be configuration placeholders, not hardcoded bucket names or account IDs.
5. Write only under datasets/**. Leave changes uncommitted. Run `sbt check` at the end only if your changes could affect it. If you add a manifest validation command, run it locally (offline) and report the output.

Finish with the full agent report contract from docs/agents.md section 9. Include the exact list of sample files, their record counts, the `git check-ignore` results, the remaining UNVERIFIED fields, and the known unresolved dataset questions.

## code-reviewer: review 1

PHASE 3 REVIEW WORK ORDER. Review the dataset-engineer Phase 3 output: everything under datasets/ (all files are new and uncommitted). You are read-only: read files only, edit nothing, run nothing.

Files in scope (25): datasets/dataset-manifest.yaml; datasets/scripts/{lib.sh,fetch-dblp.sh,fetch-openalex.sh,fetch-orcid.sh,fetch-crossref.sh,make-samples.sh,sample_tools.py,validate-manifest.sh}; datasets/schemas/{dataset-manifest.md,dblp.md,openalex.md,orcid.md,crossref.md}; datasets/samples/{README.md,SHA256SUMS}; datasets/samples/dblp/synthetic-dblp-sample.xml; datasets/samples/openalex/synthetic-openalex-works.jsonl and synthetic-openalex-authors.jsonl; datasets/samples/orcid/synthetic-summaries/0000-0000-0000-{1012,2023,3034,4045,5056}.xml; datasets/samples/crossref/synthetic-crossref-works.jsonl.

Background (from the dataset-engineer report): the agent was told not to download anything. It used WebFetch on four official pages (dblp.org/xml/, the help.openalex.org snapshot page, the academictorrents.com page the Crossref DOI redirects to, and the ORCID figshare page, which returned HTTP 403). It recorded what it saw on those pages as UNVERIFIED `agent_observations`. It claims: values that only exist after a download are null and marked PENDING_DOWNLOAD; S3 prefixes are `${SCHOLARCHAIN_*}` placeholders; fetch scripts only print a plan by default, `--sample` is capped at 8 MiB (256 MiB ceiling), and a full download needs `--full --confirm-full`. Its own assumptions are that 10.5555 is Crossref's example DOI prefix and that the ORCID block 0000-0000-0000 is outside issued ranges. Treat every claim as unverified and check it against the files.

THE HUMAN'S VERIFIED FACTS (2026-10-31). Nothing beyond these counts as verified:
- DBLP: files at https://dblp.org/xml/ are dblp.xml.gz (about 1.0 GB, replaced monthly), dblp.xml.gz.md5, and dblp.dtd (13 KB). License CC0 1.0.
- OpenAlex: s3://openalex, anonymous access (--no-sign-request), folders data/jsonl and data/parquet, about 1.5 TB in full. License not confirmed.
- ORCID: 2025 public data file at https://doi.org/10.23640/07243.30375589.v1, XML, CC0 badge on the page. Size not confirmed.
- Crossref: 2025 public data file at https://doi.org/10.13003/87bfgcee6g, JSON Lines, 197 GB, with a 24 MB sample of 100 files. Data license not confirmed.

CHECKS THE HUMAN REQUIRES:
1. No invented license, identifier, URL, file name, or size. Compare every fact in datasets/dataset-manifest.yaml (and the schema notes) against the verified facts above. Anything else must be marked UNVERIFIED (PENDING_DOWNLOAD placeholders with null values are acceptable for values that only exist after a download). List every unmarked fact that goes beyond the verified list.
2. The fetch scripts cannot start a full download, a bucket listing (for example `aws s3 ls`), or a bucket sync without the explicit flags. Also look for unquoted variables, eval, command substitution on untrusted input (file contents, manifest values, remote listings, md5 file contents, torrent file lists), path traversal, and any path written outside datasets/ (or outside an explicit user-supplied output directory). Check sample_tools.py and validate-manifest.sh too.
3. The synthetic samples contain no real person, real DOI, or real ORCID iD. Name any value that could plausibly be real, including the 10.5555 prefix and the 0000-0000-0000-xxxx iDs (check whether those iDs have valid ORCID mod 11-2 check digits, and report the result either way).
4. List every item written from memory rather than from a cited source, for example DBLP element and attribute names, the ORCID message 3.0 layout, the OpenAlex and Crossref field names, and the aria2c output format. Say whether each one is marked UNVERIFIED.
5. The manifest and schema notes are consistent with each other and with docs/agents.md ownership. Nothing outside datasets/** is written by these scripts, cloud upload is not automated here (that belongs to infra-engineer), and entity-match policy is not defined here.

Output: the docs/agents.md section 9 report contract plus `VERDICT: APPROVE | REQUEST_CHANGES` and a findings list ranked critical, major, minor. For each finding give the severity, the file and line, the concrete failing input or evidence, the expected impact, and the owning agent. Verify each finding against the file before reporting it. Do not fix anything.

## dataset-engineer: repair 1

PHASE 3 REPAIR 1 (of at most 2). Owner: dataset-engineer. Scope: datasets/** only. Nothing is committed. All your Phase 3 files are still uncommitted under datasets/.

code-reviewer reviewed your Phase 3 output and returned REQUEST_CHANGES. The human chose which findings to fix. Fix ONLY the items below.

HARD RULES: Do not download anything. Do not run any download command or fetch script in a network mode. Do not use WebFetch. Do not run a torrent client. Write only under datasets/**. Do not edit .gitignore or any file outside datasets/. Leave changes uncommitted.

FACTS THE HUMAN VERIFIED (2026-10-31). Only these may carry status VERIFIED / verified_by: human:
- DBLP: files at https://dblp.org/xml/ are dblp.xml.gz (about 1.0 GB, replaced monthly), dblp.xml.gz.md5, and dblp.dtd (13 KB). License CC0 1.0.
- OpenAlex: bucket s3://openalex, anonymous access (--no-sign-request), folders data/jsonl and data/parquet, about 1.5 TB in full. NOT verified: the entity list, the license, the layout details.
- ORCID: DOI https://doi.org/10.23640/07243.30375589.v1, XML. (The human earlier also reported a CC0 badge on that page; keep it with its current status, and do not raise it to VERIFIED beyond what the human stated.)
- Crossref: DOI https://doi.org/10.13003/87bfgcee6g, 197 GB, 24 MB sample of 100 files. (JSON Lines format was also stated by the human in the original work order. Keep it as recorded.) NOT verified: the data license.

MAJOR FINDINGS TO FIX (all four):

M1. OpenAlex sample/full collision (fetch-openalex.sh:89,94). A sample run currently saves the first 8 MiB of an object under its real key path, and a later `--full --confirm-full` run of the same key skips it as "already present and verified". Fix: save samples under a clearly different name or folder (for example a separate samples/ subtree or a `.sample-prefix` suffix) so a later full download can never reuse them. The full-mode skip check must also require kind=full in the provenance. Apply the same separation to any other fetch script that has the same pattern (check fetch-dblp.sh and fetch-orcid.sh).

M2. Remove the VERIFIED label from every claim the human did not verify (list above). Known cases: dataset-manifest.yaml:166 (the OpenAlex entity list "works, authors, institutions, sources, and more"); schemas/openalex.md:10 (the same list under "Verified by the human"); dataset-manifest.yaml:49 (the claim that the DTD is "required to resolve character entities" inside a VERIFIED block). Fix the contradiction between dblp.md (:8-10, :12, :18, :19) and the manifest about the DTD claim: both must say UNVERIFIED consistently. Search the whole manifest and every schema note for other claims under VERIFIED that go beyond the list above.

M3. Mark every fact written from memory as UNVERIFIED (with a short note or verify_step saying how to confirm it), including the purpose, record type, update method, privacy, and limitation fields for all four datasets. Reviewer-cited lines: manifest :34, :110, :122, :125-129, :156, :219, :230, :234-235, :320, :334-336, :413, :427-429; orcid.md:44; dblp.md:12, :18. Treat this list as a starting point, not the whole set.

M4. Crossref: the script must NEVER start a torrent client. Remove all aria2c and torrent usage from fetch-crossref.sh (and lib.sh, validate-manifest.sh, the manifest, and crossref.md as needed). Download only through a direct URL recorded in the manifest. No direct URL is verified now (the DOI leads to a torrent page), so do not invent one. Add a manifest field for a direct URL with value null and status UNVERIFIED. When that field is null, the script must print manual instructions for the human and exit without any network call. When a URL is recorded, the same sample/full flags, byte caps, and the M1 sample/full separation apply.

MINOR FINDINGS TO FIX:
- m3: Crossref full download needs a hard size limit (configurable via a flag or variable, with a fixed ceiling) and must refuse when free disk space on the destination is under 60 GB. Check free space offline (for example with `df`) before any network call, and fail closed if it cannot be determined.
- m6: make-samples.sh:62-66: the guard against writing into datasets/samples/ must run BEFORE any mkdir, must compare case-insensitively, and must resolve the path (relative paths, `..`, and symlinks where possible) before comparing.
- m7: sample_tools.py:301: `int(value) if value and value.isdigit()` crashes on Unicode digits such as `²`. Use an ASCII-only check, and make one bad ORCID record get skipped and counted instead of aborting the run.
- m10: nothing may be written outside datasets/. With aria2c removed this mostly goes away. Also check validate-manifest.sh: it currently makes a temporary directory (probably under the system temp directory). Move it to a git-ignored path under datasets/ (datasets/downloads/ is ignored by .gitignore:46; confirm with git check-ignore), with cleanup on exit. Check every script for other writes outside datasets/ or an explicit --out directory.
- m11: remove the rule at dataset-manifest.yaml:336 ("An ORCID iD is strong identity evidence only when it is linked to a work by an authoritative source"). It is entity-match policy, owned by entity-resolution-engineer. Replace it with a neutral data limitation if useful, and add a note addressed to entity-resolution-engineer (for example in an open_questions or handoff field) saying the policy question is theirs. Do not write anything in modules/entity-resolution.
- m12: add documentation links and a staleness note for ORCID and Crossref, as docs/course/spec.md (around lines 444-474) requires. Read spec.md for the links it names. Any link not verified by the human is marked UNVERIFIED. Do not fetch them.
- m13: datasets/samples/README.md:40 says OpenAlex work eleven exists "in only one source", but 0000-0000-0000-3034.xml:66 also cites 10.5555/synthetic.sc.0011. Make the README and the samples agree. If you change any sample, update SHA256SUMS and the declared counts.
- m14: add validator checks that would FAIL on the original M1 and M4 defects. M1: a sample-then-full sequence on the same key, with network tools stubbed and serving a fake object, must not leave or reuse a truncated file under the full path. M4: no script under datasets/scripts may invoke aria2c or any torrent client. Also check that the Crossref script with a null direct URL makes no network call and exits with the manual-instructions message. Run the validator and report the results.

ALSO:
- Replace the DBLP sample key homepages/00/0003, and every other dblp record key and person key in the samples, with obviously fake keys such as synthetic/person1 and synthetic/work1. Keep the samples internally consistent and update SHA256SUMS.
- Cite the ORCID ranges from https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier (provided by the human; do not fetch it). ORCID iDs are typically assigned between 0000-0001-5000-0007 and 0000-0003-5000-0001, or between 0009-0000-0000-0000 and 0009-0010-0000-0000. The fake block 0000-0000-0000 is outside both documented ranges. Put this citation wherever the samples README, sample headers, or orcid.md make the range claim. Note in the README that the synthetic iDs do pass the ISO 7064 MOD 11-2 check digit, so format validation alone will not reject them.

DO NOT FIX m1 (the 10.5555 prefix claim, apart from the ORCID citation above), m2, m4, m5, m8, m9. List each of them in the manifest as a known limit, in a known_limits (or similar) section, with the reviewer's finding ID and a one-line description:
- m1: the 10.5555 "example prefix" claim is unverified, and 10.5555 is a live prefix with real registered DOIs.
- m2: the samples README overclaims what the identifier check catches (it misses URL-encoded DOIs, unhyphenated ORCID iDs, and real names).
- m4: a Crossref verify_step asks for sizes the inventory does not record. (Re-check whether this still applies after M4; if it no longer applies, say so.)
- m5: validation commands assume unverified packaging, which can produce a silent empty inventory.
- m8: corrupt gzip input is treated as truncation and not recorded.
- m9: older curl ignores --max-filesize when the size is unknown; an ETag is used as a regex in grep; empty arrays fail under set -u on bash 4.3 and earlier.
Where a required fix touches the same code as one of these, do not fix the limit itself in passing; mention it in the report.

FINISH: run `bash -n` on every script and run validate-manifest.sh (offline). Run `git check-ignore -v --no-index` on every file under datasets/ and `git status --porcelain --untracked-files=all`. Return the full report contract from docs/agents.md section 9. In it, map each finding ID (M1-M4, m3, m6, m7, m10-m14, the key replacement, the ORCID citation) to the files and lines changed. List the known_limits entries you added and any remaining UNVERIFIED fields.

## code-reviewer: review 2

PHASE 3 RE-REVIEW (second and final review round for the dataset half of Phase 3). Read only: edit nothing, write nothing, run nothing.

Scope: everything under datasets/** (25 untracked files): dataset-manifest.yaml; scripts/{lib.sh,fetch-dblp.sh,fetch-openalex.sh,fetch-orcid.sh,fetch-crossref.sh,make-samples.sh,sample_tools.py,validate-manifest.sh}; schemas/{dataset-manifest,dblp,openalex,orcid,crossref}.md; samples/{README.md,SHA256SUMS}; samples/dblp/synthetic-dblp-sample.xml; samples/openalex/*.jsonl; samples/orcid/synthetic-summaries/*.xml; samples/crossref/synthetic-crossref-works.jsonl. You may read .gitignore, docs/agents.md, and docs/course/spec.md for context.

BACKGROUND. The first review found 4 major and 14 minor findings. dataset-engineer then ran repair 1. Its claimed change map (treat every claim as unverified and check it against the files):
- M1: OpenAlex samples go to <out>/openalex/samples/<key>.sample-prefix-<N>, full objects to <out>/openalex/full/<key> with kind=full, small files to <out>/openalex/small/. The skip at fetch-openalex.sh:~115 requires the expected kind. fetch-dblp.sh: samples go under md5=<md5>/samples/, and the full skip requires kind=full. fetch-orcid.sh has samples/ and full/ trees, kind checks on both skips, and refuses a --name containing ".prefix-". lib.sh:~230 ds_provenance_field_is does an exact match.
- M2: the manifest has human_verified_facts (:26-30) and verified_scope fields. The DBLP DTD/entity claim moved to file_roles (UNVERIFIED). The OpenAlex entities list is UNVERIFIED. schemas/openalex.md and schemas/dblp.md were corrected.
- M3: all purpose, subset_rule, update_strategy, linkage_fields, privacy, and limitations fields are mappings with status UNVERIFIED and a verify_step. Memory claims in the samples README, sample headers, and schema notes are marked UNVERIFIED.
- M4: fetch-crossref.sh was rewritten with no torrent client. It reads source.direct_download.{sample,full}_file_url plus their statuses offline, and uses a URL only when it is non-null and VERIFIED. Otherwise it prints MANUAL ACTION REQUIRED and exits 3 with no network call. Both URLs are null/UNVERIFIED.
- m3: --max-full-bytes / SCHOLARCHAIN_CROSSREF_MAX_FULL_BYTES (default 64 MiB, ceiling 200 GiB). lib.sh ds_require_free_space does an offline df check for max(60 GiB, limit) free and fails closed. lib.sh ds_net_get_capped enforces a hard limit with head -c limit+1.
- m6: make-samples.sh resolves the path and compares case-insensitively before mkdir. lib.sh ds_resolve_path handles relative paths, '..', backslashes, drive letters, pwd -P, and cygpath -am.
- m7: ASCII-only year check. A bad ORCID record is skipped and counted.
- m10: validator temp dir is datasets/downloads/.validate.XXXXXX (must be git-ignored), TMPDIR is set to it, and it is removed on exit.
- m11: the ORCID identity-evidence rule was removed, a neutral limitation added, and a handoffs entry added for entity-resolution-engineer.
- m12: documentation links and staleness blocks for all datasets (links UNVERIFIED). The validator requires them.
- m13: the README scenario now says work eleven is in OpenAlex and ORCID 0000-0000-0000-3034, not in DBLP or Crossref.
- m14: validator checks: static torrent-client scan, null-URL Crossref runs, an M1 sample-then-full check for OpenAlex and ORCID with stubbed tools, Crossref stub-manifest cases (sample, low df, broken df, over-limit, full), m6 cases, and an m7 case. The agent reports 100/100 pass, and 8 failures when the original defects are put back in a scratch copy.
- DBLP keys were replaced with synthetic/work*, synthetic/proceedings1, and synthetic/person1-3. sample_tools.py rejects non-synthetic/ keys.
- ORCID ranges are cited from https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier (0000-0001-5000-0007 to 0000-0003-5000-0001, and 0009-0000-0000-0000 to 0009-0010-0000-0000) in the README, sample headers, orcid.md, and manifest identifier_structure (currently UNVERIFIED, source: human work order). The validator exempts that URL's 12-digit article number from the account-ID check.
- Unfixed limits m1, m2, m4, m5, m8, m9 are listed in the manifest known_limits (~:593-611).
- The agent noted that fetch-dblp.sh:109 had a line continuation joined into one long line.

HUMAN-VERIFIED FACTS (2026-10-31), the only facts that may be VERIFIED:
- DBLP: files at https://dblp.org/xml/ are dblp.xml.gz (~1.0 GB, replaced monthly), dblp.xml.gz.md5, dblp.dtd (13 KB). License CC0 1.0.
- OpenAlex: s3://openalex, anonymous access (--no-sign-request), folders data/jsonl and data/parquet, ~1.5 TB in full.
- ORCID: DOI https://doi.org/10.23640/07243.30375589.v1, XML.
- Crossref: DOI https://doi.org/10.13003/87bfgcee6g, 197 GB, 24 MB sample of 100 files. (JSON Lines format was stated in the original work order.)
- NEW human decision in this round: the ORCID identifier ranges above count as VERIFIED, source: two ORCID pages, fetched 2026-10-31. The ORCID CC0 license must become UNVERIFIED.

CHECKS:
1. Confirm the four majors are fixed. (a) OpenAlex, DBLP, and ORCID samples can never be reused as full files: trace every skip and reuse path, including the kind=full check, file naming, and provenance matching. (b) VERIFIED labels hold only the facts listed above. (c) Every fact from memory is UNVERIFIED. (d) fetch-crossref.sh never starts a torrent client and downloads only from a recorded direct URL whose status is VERIFIED.
2. Confirm fixes m3, m6, m7, m10, m11, m12, m13, m14, the DBLP synthetic/ key replacement, and the ORCID range citation. For m14, check by reading that each new validator check would actually fail on the original defect, and is not vacuous.
3. Look for NEW problems introduced by the rewrite, especially in:
   - fetch-crossref.sh: parsing the manifest offline (YAML subset parsing, quoting, injection through manifest values, how status is matched).
   - the sample-versus-full folder logic in all fetch scripts: path construction from keys and names, traversal, collisions, partial-file handling, and atomic rename.
   - ds_resolve_path: correctness, symlinks, cygpath absent on Linux/macOS, and the case-insensitive compare.
   - ds_net_get_capped: exit-status handling with pipes and set -o pipefail, head -c limit+1, cleanup on failure, and partial files left under the final name.
   - the free-space check: df output parsing, units, portability, and which directory is checked.
   Also look for quoting, eval, command substitution on untrusted input, and writes outside datasets/ or an explicit --out.
4. The human's two decisions: confirm whether the files are consistent with them, and list every file and line that must change so that (a) the ORCID CC0 license is UNVERIFIED and (b) the ORCID identifier ranges are VERIFIED with source "two ORCID pages, fetched 2026-10-31". Include the manifest, orcid.md, the samples README, sample headers, any human_verified_facts or verified_scope lists, and any validator rule that would reject the change.

DO NOT REPORT these known and accepted items again: m1, m2, m4, m5, m8, m9; an --out (or SCHOLARCHAIN_DATASETS_DIR) path outside datasets/ chosen by the human; the one temporary file the agent wrote outside the repo and deleted; the keyword guard's false block on "AWS account ID".

OUTPUT: the docs/agents.md section 9 report contract plus `VERDICT: APPROVE | REQUEST_CHANGES` and findings ranked critical, major, minor. Each finding has the severity, the file and line, the concrete failing input or evidence, the expected impact, and the owning agent. Give a per-item confirmation table for checks 1 and 2 (fixed / not fixed / partially fixed, with evidence lines), and a separate list of the line changes for check 4. Verify each finding against the file before reporting it.

## dataset-engineer: repair 2

PHASE 3 REPAIR 2 (the final repair; there is no repair 3). Owner: dataset-engineer. Scope: datasets/** only. All Phase 3 dataset files are still uncommitted under datasets/.

HARD RULES: Do not download anything. Do not run any download command or fetch script in a network mode. Do not use WebFetch. Write only under datasets/** (a git-ignored datasets/downloads/ scratch path is fine). Do not write anywhere else, including the system temp directory or your home directory. If you need scratch space outside the repo, use only C:\Users\majee\AppData\Local\Temp\claude\C--Users-majee-scholarchain-cloud\cf5fe10c-c64a-4aaa-bafe-ab6760665f04\scratchpad. Do not edit .gitignore. Leave changes uncommitted. Fix only what is listed below.

code-reviewer's round-2 re-review returned REQUEST_CHANGES. The human made these decisions.

MAJOR 1. Crossref sample-reused-as-full defect (fetch-crossref.sh:142-166).
- The output path depends only on the last segment of the URL ($FILE_NAME), and the skip checks never compare source_url or target.
- Failing input: a manifest with sample_file_url https://h/sample/0.jsonl.gz and full_file_url https://h/full/0.jsonl.gz, both VERIFIED. Run `--full --confirm-full` (default target sample-file), which writes crossref/full/0.jsonl.gz with kind=full. Then run `--full --confirm-full --target full-file --max-full-bytes <big>`: line 163 skips with "already present and verified". The `--sample` path collides the same way at :149.
- Fix: put the target in the path (for example crossref/<target>/{samples,full}/...), and require an exact match of source_url (and target) in the provenance in BOTH skip checks.
- Apply the same exact source_url check to fetch-orcid.sh:90 and :103, where running `--url A --name f` and then `--url B --name f` reuses file A.
- Add validator regression checks with stubbed network tools for both cases. They must fail if the defect is put back.

MAJOR 2 plus HUMAN DECISION (a): the ORCID CC0 license becomes UNVERIFIED.
- dataset-manifest.yaml:29: reword the "CC0 badge" sentence so it does not claim verification. Say the license is UNVERIFIED by human decision on 2026-10-31.
- dataset-manifest.yaml:356-361:
  - Set status: UNVERIFIED.
  - Remove verified_by and verified_on.
  - Rewrite evidence as an unconfirmed observation.
  - Add a verify_step; the validator at :133 requires one.
  - You may keep CC0-1.0 only as a labelled candidate.
- Optionally add an open question on the ORCID reuse terms.
- schemas/orcid.md:9-10: move the license out of "Verified by the human" and mark it UNVERIFIED.
- schemas/orcid.md:54: "Even public CC0 data" must say the license is UNVERIFIED.

HUMAN DECISION (b): the ORCID identifier ranges become VERIFIED.
- Ranges: ORCID iDs are typically assigned between 0000-0001-5000-0007 and 0000-0003-5000-0001, or between 0009-0000-0000-0000 and 0009-0010-0000-0000.
- verified_by: human, verified_on: "2026-10-31".
- Source: two ORCID pages, fetched by the human 2026-10-31:
  1. https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier (support article "Structure of the ORCID Identifier")
  2. https://community.orcid.org/t/orcids-identifier-range-expanded/3399 (announcement "ORCID's identifier range expanded", which quotes the old and new ranges word for word)
- Line changes:
  - dataset-manifest.yaml:26-30: add the ranges to human_verified_facts with that source.
  - dataset-manifest.yaml:349-354 (identifier_structure):
    - status VERIFIED, plus verified_by and verified_on (the validator at :131 requires both).
    - source_of_claim: "two ORCID pages, fetched 2026-10-31 (human)".
    - Cite both URLs.
    - Remove or reword the "not fetched" verify_step.
  - dataset-manifest.yaml:344-348: add the community page to documentation, and fix the "neither was fetched" text. The two ORCID pages are verified by the human; any other documentation links stay UNVERIFIED.
  - schemas/orcid.md:6-21: add the ranges to "Verified by the human" and cite both pages.
  - samples/README.md:22-27: say VERIFIED by the human from two ORCID pages fetched 2026-10-31. Keep the note that the synthetic iDs pass the MOD 11-2 check digit, and that the 0000-0000-0000 block is outside both documented ranges.
  - Sample headers: samples/orcid/synthetic-summaries/0000-0000-0000-{1012,2023,3034,4045,5056}.xml (line ~5) and samples/dblp/synthetic-dblp-sample.xml (line ~14). Keep the SYNTHETIC SAMPLE marker, and no `--` inside XML comments.
  - Regenerate samples/SHA256SUMS.
  - If the validator's ORCID_ARTICLE exemption (validate-manifest.sh:51-58, dataset-manifest.md:85-87) or any other rule rejects the new URL or text, adjust it narrowly and say what you changed.

HUMAN DECISION (c): Crossref JSON Lines is VERIFIED.
- Source: the Crossref 2025 public data file page (DOI https://doi.org/10.13003/87bfgcee6g), read by the human on 2026-10-31.
- The human also read on that page that records are sorted by DOI. Record that as VERIFIED with the same source.
- Update human_verified_facts (:30), the manifest format block (~:509-513), and schemas/crossref.md:6-9 so all three agree.
- Compression and line shape stay UNVERIFIED unless covered by these two facts.

MINOR FIXES:
- Free-space check, lib.sh:193.
  - Problem: `df -Pk "$probe" | awk 'NR == 2 { print $4 }'` reads the wrong column when the Filesystem name contains spaces. For example, Git Bash shows its root mount as "C:/Program Files/Git". The human's disk is low on space, so this matters.
  - Fix: parse from the right (Available is $(NF-2) in POSIX df -P output), and still fail closed on non-numeric output. Also make sure a line-wrapped df output cannot shift the fields.
  - Add a validator case with a stubbed df whose Filesystem column contains spaces. It must fail on the old parsing.
- DBLP validator regression (validate-manifest.sh:510-571).
  - Problem: there is no stubbed DBLP sample-then-full test, so removing `ds_provenance_field_is "$DUMP" kind full` from fetch-dblp.sh:109, or moving the prefix back to $DIR/dblp.xml.gz, still passes the validator.
  - Fix: add a stubbed test that fails in both of those cases.
  - You may also re-split the joined long line at fetch-dblp.sh:109 (cosmetic) without changing its logic.
- Crossref label: covered by decision (c).
- NEW: the ORCID full download needs a size cap and a free-space check, like Crossref m3.
  - Add a --max-full-bytes flag and an env variable, with a fixed ceiling, using ds_net_get_capped.
  - Add ds_require_free_space with the same 60 GiB-or-limit minimum, checked offline before any network call and failing closed.
  - The ORCID size is UNVERIFIED, so pick a conservative default and say in the manifest that it must be raised by the human once the size is known.
  - Add validator cases: over-limit, low df, broken df.

ADD TO known_limits in the manifest (reviewer round 2; do NOT fix):
- r2-symlink: ds_resolve_path (lib.sh:93-99) does not resolve a final-component symlink to a file or a dangling one, and uses a logical cd before pwd -P. So a --out symlink pointing into datasets/samples can pass the make-samples guard. Not tested, because this Windows setup cannot create native symlinks.
- r2-shortname: Windows 8.3 short names (for example SCHOLA~1) may not be normalised by cygpath -am / pwd -P, which could bypass the samples guard. Unverified.
- r2-test-manifest: --manifest lets a caller supply a stub manifest with a VERIFIED URL. It is intended for the validator only. Human-run commands must use the default manifest.

FINISH:
- Run `bash -n` on every script.
- Run validate-manifest.sh (offline) and report the exact counts.
- For each new regression check, put the original defect back in a scratch copy (scratchpad only) and confirm the check fails. Report the counts.
- Run `git check-ignore -v --no-index` on every file under datasets/, and `git status --porcelain --untracked-files=all`.
- Return the full docs/agents.md section 9 report contract with a finding-to-change map (file:line) for: Major 1, Major 2/(a), (b), (c), df parsing, DBLP regression, ORCID cap and free space, and the three new known limits. Also list the remaining VERIFIED facts (the complete list) and confirm each is in human_verified_facts.

## code-reviewer: review 3

PHASE 3 FINAL REVIEW (dataset half): read only. Edit nothing, write nothing, run nothing.

SCOPE: only what dataset-engineer repair 2 changed under datasets/**. Files changed by repair 2:
- datasets/dataset-manifest.yaml
- datasets/scripts/{lib.sh,fetch-crossref.sh,fetch-orcid.sh,fetch-dblp.sh (line split only),validate-manifest.sh}
- datasets/schemas/{orcid.md,crossref.md,dataset-manifest.md}
- datasets/samples/{README.md,SHA256SUMS}
- datasets/samples/dblp/synthetic-dblp-sample.xml (header comment)
- datasets/samples/orcid/synthetic-summaries/0000-0000-0000-{1012,2023,3034,4045,5056}.xml (header comments)
You may read other datasets/ files only when you need context.

THE AGENT'S CLAIMED CHANGE MAP (treat every claim as unverified):
- Crossref:
  - The target is in the save path, `<out>/crossref/<target>/{samples,full}/` (fetch-crossref.sh:150, :165).
  - Both skip checks require target=<TARGET> and an exact source_url=<URL> (:151-152, :166-167).
- ORCID: both skip checks require an exact source_url (fetch-orcid.sh:109-110, :124-126).
- Major 1 tests: validate-manifest.sh:591-701. The curl stub serves a different object per URL (:445-452, :487).
- ORCID license:
  - Manifest :29 reworded.
  - Manifest :373-380: id UNVERIFIED, candidate_id "CC0-1.0", status UNVERIFIED, a decision line, and a verify_step. verified_by and verified_on removed.
  - Open question at :477.
  - schemas/orcid.md:21-24 and :63-65.
- ORCID ranges:
  - human_verified_facts :30.
  - Per-link documentation statuses :346-362. The two ORCID pages are VERIFIED; the spec.md link stays UNVERIFIED.
  - identifier_structure :363-372 is VERIFIED with verified_by and verified_on.
  - Also changed: orcid.md:6-15, samples/README.md:22-30, the ORCID sample headers (lines 4-6), and the DBLP sample header (lines 13-15).
- Crossref:
  - human_verified_facts :31-32.
  - The format block :532-542 has container_status VERIFIED and record_order "Records are sorted by DOI." with record_order_status VERIFIED.
  - crossref.md:6-14.
- df parsing: ds_df_avail_kb at lib.sh:184-207, used at :216. Df stub modes at validate-manifest.sh:458-472; df_case checks at :726-746.
- DBLP regression: validate-manifest.sh:748-793.
- ORCID cap: --max-full-bytes and SCHOLARCHAIN_ORCID_MAX_FULL_BYTES (default 64 MiB, ceiling 200 GiB) at fetch-orcid.sh:44-74. ds_require_free_space with max(60 GiB, limit) before the network call (:130-132), then ds_net_get_capped (:135). Manifest full_size_cap :395. Tests at validate-manifest.sh:703-724.
- Known limits r2-symlink, r2-shortname and r2-test-manifest at manifest :640-648.
- The agent reports that the validator passes 155/155 (the orchestrator re-ran it and observed 155 checks, 0 failed). It also reports mutation results: Crossref original 7 FAIL, without source_url 3, without target in path 2; ORCID without source_url 4; old df parsing 5; DBLP without kind=full 2, DBLP prefix at the full path 2; ORCID uncapped 3; ORCID without free-space check 8.

THE COMPLETE LIST OF FACTS THE HUMAN ALLOWS AS VERIFIED (verified_by: human, 2026-10-31):
- DBLP: files at https://dblp.org/xml/ (dblp.xml.gz ~1.0 GB, replaced monthly; dblp.xml.gz.md5; dblp.dtd 13 KB); license CC0 1.0.
- OpenAlex: s3://openalex, anonymous access (--no-sign-request), folders data/jsonl and data/parquet, ~1.5 TB.
- ORCID: DOI https://doi.org/10.23640/07243.30375589.v1, XML. Identifier ranges 0000-0001-5000-0007 to 0000-0003-5000-0001 and 0009-0000-0000-0000 to 0009-0010-0000-0000, from https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier and https://community.orcid.org/t/orcids-identifier-range-expanded/3399 (both read by the human 2026-10-31).
- Crossref: DOI https://doi.org/10.13003/87bfgcee6g, 197 GB, 24 MB sample of 100 files, JSON Lines, records sorted by DOI (from the Crossref 2025 public data file page, read by the human 2026-10-31).
- The ORCID license (CC0) must be UNVERIFIED.

CHECKS:
1. Crossref:
   - The target is part of the save path.
   - Both skip checks require the exact target and source URL (fetch-crossref.sh ~150-167). Confirm the match is exact, not a substring or regex match, and works for URLs containing regex metacharacters.
   - The same URL check is in fetch-orcid.sh ~109-126.
   - Look for new path or collision problems this introduces.
2. Labels:
   - The ORCID license is UNVERIFIED everywhere: manifest, schemas/orcid.md, samples/README.md, sample headers, and any other datasets/ file that mentions CC0 for ORCID.
   - The ORCID ranges are VERIFIED, with both ORCID pages cited.
   - Crossref JSON Lines and DOI order are VERIFIED.
   - Nothing else was upgraded to VERIFIED: list every status VERIFIED / verified_by: human in the manifest and schema notes and match each one to the allowed list above.
3. Free space and caps:
   - lib.sh ds_df_avail_kb reads the Available figure correctly (POSIX df -P, Git Bash Filesystem names with spaces, wrapped output, GNU and BSD/macOS formats), and returns nothing (so the caller refuses) on any doubt.
   - The ORCID full download has a size cap and a free-space check before any network call, and fails closed.
4. Samples and tests:
   - SHA256SUMS matches the sample files. You cannot run sha256sum, so check that every sample file is listed, that the paths are correct, and that nothing listed is missing. Say plainly that the hashes themselves cannot be verified by reading.
   - By reading, the validator tests would fail if each fixed defect came back: the Crossref target and URL, the ORCID URL, the df parsing, DBLP kind=full and prefix path, the ORCID cap, and the ORCID free-space check. Flag any test that is vacuous.

DO NOT REPORT these known limits again: m1, m2, m4, m5, m8, m9, r2-symlink, r2-shortname, r2-test-manifest, and an --out path (or SCHOLARCHAIN_DATASETS_DIR) outside datasets/.

VERDICT RULE: end with APPROVE or REQUEST_CHANGES. Only a critical or major finding may block approval. Minor findings do not block. Put them in a separate list worded so they can be added to the manifest known_limits (an ID such as r3-<name> and a one-line description each).

OUTPUT: the docs/agents.md section 9 report contract with VERDICT, findings ranked critical, major, minor (each with the severity, the file and line, the concrete failing input or evidence, the impact, and the owner), a per-check confirmation table for checks 1-4 with line evidence, and the known_limits list for the minor findings. Verify each finding against the file before reporting it.
