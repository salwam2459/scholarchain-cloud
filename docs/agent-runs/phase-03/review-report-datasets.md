# Phase 3 (dataset half): code-reviewer reports

## Review 1

I recommend **REQUEST_CHANGES**. I found no critical defects. Four major findings fail the human's check 1 or would corrupt or break a download in normal use, and there are fourteen minor ones. I read all 25 in-scope files plus `.gitignore`, `.gitattributes` and `docs/course/spec.md` lines 440-499. I edited nothing and ran nothing.

## Results per required check

**Check 1: facts beyond the verified list.** Everything the human verified is recorded correctly: DBLP files, ~1.0 GB, 13 KB, monthly, CC0; OpenAlex bucket, anonymous access, folders, 1.5 TB; ORCID DOI, XML, CC0; Crossref DOI, JSON Lines, 197 GB, 24 MB / 100 files. The OpenAlex and Crossref licenses are correctly UNVERIFIED. Download-only values are null with PENDING_DOWNLOAD. S3 prefixes are `${SCHOLARCHAIN_*}` placeholders. The rest of the check fails:
- Three unverified claims sit inside blocks marked VERIFIED (finding M2).
- Many other facts are unmarked (finding M3).

**Check 2: download gates and script safety.**
- No script can start a full download without `--full --confirm-full`. The gate is in `lib.sh:96-104` and is repeated at `lib.sh:181`.
- No script runs `aws s3 ls`, a sync, or any listing. `fetch-openalex.sh:70-73` only prints the listing commands for the human to run.
- There is no `eval`.
- Untrusted inputs are handled safely:
  - md5 file contents are regex-checked (`fetch-dblp.sh:74-75`).
  - OpenAlex keys are checked against `^[A-Za-z0-9][A-Za-z0-9._=/-]*$` and may not contain `..` (`fetch-openalex.sh:55`).
  - ORCID `--name` and `--url` are regex-checked (`fetch-orcid.sh:53-58`).
  - The Last-Modified header is only written to a key=value file that is never sourced.
  - Tar member names are never extracted to disk (`sample_tools.py:363-370`).
- Writes stay under `$OUT` (default `datasets/downloads/`, which is in `.gitignore:46`) or an explicit `--out` / `--inventory` directory. Two exceptions: `validate-manifest.sh` writes a temporary directory that a trap removes, and aria2c writes its own state files (finding m10).
- Defects found: M1, M4, m3-m9.

**Check 3: no real people, DOIs or ORCID iDs.**
- I hand-computed the ISO 7064 MOD 11-2 check digit for all five ORCID iDs (0000-0000-0000-1012, -2023, -3034, -4045, -5056). **All five have valid check digits.** Any downstream check-digit validator will accept them as real-format iDs.
- That the 0000-0000-0000 block is outside ORCID's issued ranges matches my recollection of ORCID's documentation, but no source is cited in any file and the files state it as fact (finding m1).
- 10.5555 is, as far as I know, Crossref's test prefix, and real DOIs are registered under it (for example 10.5555/12345678). So the sample DOIs use a live prefix. Collision with the `synthetic.sc.NNNN` suffixes is unlikely but unchecked. The human should resolve one or two of them.
- The people and organisations ("Alex Example", "Fictitious University", and so on) are plainly fictitious. The emails use example.org and the country code is XX.
- The validator does not check dblp record and person keys. `homepages/00/0003` (`synthetic-dblp-sample.xml:132`) could match a real dblp person key. I could not check this read-only, so it is listed under RISKS.

**Check 4: items written from memory, and whether they are marked.**

| Item | Where | Marked UNVERIFIED? |
|---|---|---|
| DBLP element and attribute names, XML declaration, DOCTYPE, entities | `dblp.md:8-10`, `:17`, `:21`; sample comment `synthetic-dblp-sample.xml:12-13` | Yes, but `dblp.md:12` contradicts `:8-10` and `:18` is half-marked |
| Same DBLP names hard-coded | `sample_tools.py:35-38` (`DBLP_RECORD_TAGS`, including `person`, `data`), `:170-173` (exact declaration and DOCTYPE) | No (code) |
| ORCID message 3.0 layout and namespaces | `orcid.md:12-29`; every ORCID sample header | Yes |
| Same ORCID names | `sample_tools.py:304-351` | No (code), covered by `orcid.md` |
| "Previous ORCID files were tar.gz, split summaries/activities" | `orcid.md:16-17` | Yes (under UNVERIFIED heading) |
| OpenAlex field names | `openalex.md:26-35` | Yes |
| OpenAlex layout, 400k records per part, manifest.json, quarterly | `openalex.md:14-24`; manifest `:252` | Yes (agent observation) |
| Crossref field names and earlier `{"items":[...]}` shape | `crossref.md:18-34` | Yes |
| aria2c `--show-files` output format | `fetch-crossref.sh:100-102` | **No** (it does fail closed) |
| aria2c `--select-file` writes only the selected files | `fetch-crossref.sh:12-15`, `:123` | **No**, and likely wrong (M4) |
| BitTorrent SHA-1 piece hashes | `fetch-crossref.sh:6-8`, `crossref.md:38` | No |
| Single-part S3 ETag equals MD5 | `fetch-openalex.sh:115`, manifest `:209` | No (general AWS behaviour) |
| dblp `.md5` file is "hash name" | manifest `:132` | No (fail-closed regex in the script) |
| ORCID iD issue ranges; 10.5555 is an example prefix | `README.md:19-21`, sample comments | **No** (m1) |
| Annual ORCID/Crossref replacement, abstracts as inverted indexes, other limitations | see M3 | **No** |

**Check 5: consistency and ownership.**
- No upload automation exists, and every `upload_owner` says infra-engineer.
- Bucket names come from the configuration contract (domain-engineer), consistent with docs/agents.md L04 and L15.
- No script writes outside `datasets/**` except as noted in check 2.
- One entity-match-policy statement leaked into the manifest (m11).
- Manifest-to-schema inconsistencies: M2, m4, m5, m13.

## Findings

### Major

**M1. OpenAlex: a sample prefix and the full object share one path, so `--full` keeps the truncated prefix.**
- **Where:** `datasets/scripts/fetch-openalex.sh:89` and `:94`.
- **Code:** `dest="$OUT/openalex/$key"` is the same path in sample and full mode. The skip test is `ds_provenance_matches "$dest" && grep -qx "etag=$etag" "$dest.provenance"`, which ignores `kind=`.
- **Failing input:** run `--sample --key data/jsonl/works/<p>/part_000.gz` on an object larger than 8 MiB, then `--full --confirm-full --key <same key>`.
- **Impact:** the second run logs "already present and verified" and keeps the 8 MiB prefix under the canonical part-file name. `TolerantGzipReader` (`sample_tools.py:116-119`) hides the truncation. Downstream jobs read a silently truncated part as complete: data loss with false provenance.
- **Owner:** dataset-engineer.

**M2. Unverified facts are labelled VERIFIED.**
- **Where:** `datasets/dataset-manifest.yaml:166`, `:49`, `:63`; `datasets/schemas/openalex.md:10`.
- **Evidence:**
  - Line 166, `entities: "works, authors, institutions, sources, and more"`, sits in a `status: VERIFIED / verified_by: human` block. The human verified only the bucket, access mode, folders and size.
  - `openalex.md:10` lists the same entities under "Verified by the human".
  - Line 49 claims the DTD is "required to resolve character entities" inside the VERIFIED `source` block. `dblp.md:19` calls this same claim UNVERIFIED.
  - Line 63 `evidence:` says the human verification is "recorded in the Phase 3 work order". That is fine, but noted.
- **Impact:** fails the human's check 1. The validator certifies these claims as human-verified.
- **Owner:** dataset-engineer.

**M3. Unmarked facts written from memory, beyond the verified list.**
- **Where:** `datasets/dataset-manifest.yaml`, lines listed below.
- **Evidence (no status and no verify_step on any of these):**
  - DBLP: `:34` purpose (ee-link DOIs, ORCID attributes); `:110` record-type list and `homepages/` person-record rule; `:122` privacy field list; `:125-129` limitations ("DOIs appear only as ee links", "ORCID attributes … sparse", "DTD-defined character entities", "computer science").
  - OpenAlex: `:156` purpose; `:219` "Incremental by updated_date partition"; `:230` privacy fields; `:234` "Fields and layout changed in the 2026 snapshot layout"; `:235` "Abstracts are stored as inverted indexes".
  - ORCID: `:320` "Annual full replacement" and the deactivation semantics; `:334-336` limitations.
  - Crossref: `:413` "Annual full replacement"; `:427-429` limitations.
  - Schema notes: `orcid.md:44` "Each annual file replaces the previous one"; `dblp.md:12` says "human-verified … unless marked", which contradicts the blanket UNVERIFIED statement at `:8-10`; `dblp.md:18` is unmarked.
- **Impact:** fails the human's check 1 ("anything else must be marked UNVERIFIED"). Downstream agents may treat these as confirmed.
- **Owner:** dataset-engineer.

**M4. Crossref `--sample` with aria2c `--select-file` will likely abort in the inventory step and exceed the byte bound.**
- **Where:** `datasets/scripts/fetch-crossref.sh:123-124` and `:130`, together with `:84`.
- **Evidence:** the inventory runs `gzip -t` on every `*.jsonl.gz` under the destination directory and dies on the first failure. The aria2 manual says `--select-file` may also download adjacent files, because a piece can span file boundaries. I cite that manual note from memory; it is not verified in this session.
- **Failing input:** `--sample --torrent <sample.torrent> --select 1`. The sample averages about 240 KB per file (24 MB / 100), which is likely smaller than one piece, so the neighbouring `2.jsonl.gz` is written partially.
- **Impact:** `gzip -t failed`, the script exits, and `RETRIEVAL.provenance` is never written. The `--max-bytes` bound is also exceeded by up to one piece on each side. `selected_bytes` (`:103-112`) counts only the selected files.
- **Owner:** dataset-engineer.

### Minor

**m1. Assumptions about the synthetic identifiers are stated as fact.**
- **Where:** `datasets/samples/README.md:19-21`; `synthetic-dblp-sample.xml:9-10`; all five ORCID sample headers (lines 2-3); `orcid.md:48`.
- **Evidence:** "outside the ranges ORCID issues" and "Crossref documentation uses as an example prefix" are written with no citation and no UNVERIFIED marker. The dataset-engineer itself listed both as assumptions. The check digits are valid (computed above).
- **Impact:** unsupported claims sit in committed files.
- **Owner:** dataset-engineer.

**m2. The README overclaims what the validator catches.**
- **Where:** `datasets/samples/README.md:27-28`.
- **Evidence:** "a real identifier cannot be committed here by accident" is not true. `DOI_RE` (`sample_tools.py:40`) misses `10.1145%2F…`. `ORCID_RE` (`:39`) misses unhyphenated `0000000218250097`. dblp keys and real personal names are not checked at all.
- **Impact:** false assurance.
- **Owner:** dataset-engineer.

**m3. Crossref `--full` has no size ceiling.**
- **Where:** `datasets/scripts/fetch-crossref.sh:125-128`.
- **Evidence:** the script can read the torrent's total size offline, but in full mode it does not. `--full --confirm-full --torrent <main 197 GB torrent>` downloads everything.
- **Impact:** conflicts with "Bounded by default" in CLAUDE.md. The explicit flags do still satisfy the human's check 2.
- **Owner:** dataset-engineer.

**m4. A Crossref verify_step asks for sizes that the inventory does not record.**
- **Where:** `datasets/dataset-manifest.yaml:396` versus `datasets/scripts/fetch-crossref.sh:82`.
- **Evidence:** the verify_step says "Sum the sizes listed in INVENTORY.sha256". The inventory writes only `sha256  path`.
- **Impact:** the human cannot fill `observed_bytes` this way.
- **Owner:** dataset-engineer.

**m5. Validation commands assume formats that are marked UNVERIFIED.**
- **Where:** `datasets/dataset-manifest.yaml:338` and `:431`.
- **Evidence:** `gzip -t <file>.tar.gz` assumes a packaging that `:296` marks UNVERIFIED. `<file>.jsonl.gz` assumes a compression that `:385` marks UNVERIFIED. `fetch-crossref.sh:84` likewise only inventories `*.jsonl.gz`. With any other extension it reports "inventoried 0 files" and succeeds.
- **Impact:** a silent empty inventory.
- **Owner:** dataset-engineer.

**m6. The make-samples guard against writing into `datasets/samples/` can be bypassed, and runs too late.**
- **Where:** `datasets/scripts/make-samples.sh:62-66`.
- **Evidence:** `mkdir -p` runs before the refusal check. The `case` match is case-sensitive.
- **Failing input:** on this Windows/NTFS checkout, `--out datasets/Samples/dblp/x.xml` passes the check and writes into `datasets/samples`. With `--out datasets/samples/new/x.xml`, the script creates the directory before it refuses.
- **Impact:** a real extract can land in the committed samples tree.
- **Owner:** dataset-engineer.

**m7. One hostile ORCID record aborts the whole minimizer run.**
- **Where:** `datasets/scripts/sample_tools.py:301`.
- **Evidence:** `int(value) if value and value.isdigit()`. With `<common:year>²</common:year>`, `isdigit()` is True and `int()` raises `ValueError`. Only `SampleError` is caught (`:387`).
- **Impact:** the run aborts with partial output and no provenance file.
- **Owner:** dataset-engineer.

**m8. Corrupted gzip input is silently treated as truncation.**
- **Where:** `datasets/scripts/sample_tools.py:116-119`.
- **Evidence:** a `zlib.error` (corruption) is handled as a cut-off download. The `truncated` flag is never reported, and `make-samples.sh:73-74` provenance does not record it.
- **Impact:** extracts from corrupt input look clean.
- **Owner:** dataset-engineer.

**m9. Three script-robustness issues.**
- **Where:** `datasets/scripts/lib.sh:140-143`; `datasets/scripts/fetch-openalex.sh:94`; `fetch-openalex.sh:57` and `fetch-crossref.sh:56`.
- **Evidence:**
  - `ds_net_get_small` relies on curl `--max-filesize`. To my knowledge, curl before 8.4.0 ignores it when the size is unknown, so the cap is only enforced after the download.
  - `grep -qx "etag=$etag"` uses a remote ETag as a regex instead of a fixed string (`-F`).
  - `"${KEYS[@]}"` and `"${SELECT[@]}"` with an empty array under `set -u` fail on bash 4.3 and earlier (for example the macOS default 3.2). There, the plan mode with no keys errors out (it fails closed).
- **Impact:** small bound and robustness gaps.
- **Owner:** dataset-engineer.

**m10. aria2c writes outside `datasets/`.**
- **Where:** `datasets/scripts/fetch-crossref.sh:123` and `:127`.
- **Evidence:** DHT is not disabled and no `--dht-file-path` is set. To my knowledge, aria2c then saves DHT state under `$HOME/.aria2` or the XDG cache directory.
- **Impact:** a write outside `datasets/` and outside the user-supplied directory (check 2).
- **Owner:** dataset-engineer.

**m11. Entity-match policy appears in the manifest.**
- **Where:** `datasets/dataset-manifest.yaml:336`.
- **Evidence:** "An ORCID iD is strong identity evidence only when it is linked to a work by an authoritative source." This is a match-evidence rule.
- **Impact:** docs/agents.md says dataset-engineer must not set entity-match policy (L07 belongs to entity-resolution-engineer). It should be restated as a data limitation.
- **Owner:** dataset-engineer.

**m12. Required documentation links and staleness are missing.**
- **Where:** `datasets/dataset-manifest.yaml:267-274` (ORCID source) and `:358-365` (Crossref source).
- **Evidence:** neither block has `documentation`. `docs/course/spec.md:474` requires documentation links, and `:444` and `:446` list official pages that could be recorded as UNVERIFIED. `spec.md:453` also asks for known staleness, and no field records it.
- **Impact:** the manifest is incomplete against the spec.
- **Owner:** dataset-engineer.

**m13. A README scenario statement does not match the samples.**
- **Where:** `datasets/samples/README.md:40`.
- **Evidence:** it says OpenAlex work eleven exists "in only one source". `0000-0000-0000-3034.xml:66` also cites `10.5555/synthetic.sc.0011`.
- **Impact:** tests built from the README will expect the wrong answer.
- **Owner:** dataset-engineer.

**m14. Validator tests miss real failure modes.**
- **Where:** `datasets/scripts/validate-manifest.sh:234-298`.
- **Evidence:** no test covers the sample-then-full sequence (M1) or the Crossref inventory with adjacent partial files (M4). The network shims only intercept tools found on PATH.
- **Impact:** the validator would pass on the defective code above.
- **Owner:** dataset-engineer.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 review of dataset-engineer output under datasets/ (25 files)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] datasets/scripts/fetch-openalex.sh:89,94 - --sample then --full --confirm-full on same key - truncated prefix kept as the full object - owner: dataset-engineer
  - [major] datasets/dataset-manifest.yaml:166,49; datasets/schemas/openalex.md:10 - unverified claims (entity list, DTD role) labelled VERIFIED - fails human check 1 - owner: dataset-engineer
  - [major] datasets/dataset-manifest.yaml:34,110,122,125-129,156,219,230,234-235,320,334-336,413,427-429; orcid.md:44; dblp.md:12,18 - unmarked facts from memory - fails human check 1 - owner: dataset-engineer
  - [major] datasets/scripts/fetch-crossref.sh:123,130,84 - --sample --select 1 on 24 MB sample torrent - adjacent partial files fail gzip -t, run aborts, byte bound exceeded (aria2 manual note, cited from memory) - owner: dataset-engineer
  - [minor] datasets/samples/README.md:19-21 and sample headers - ORCID range and 10.5555 assumptions stated as fact - owner: dataset-engineer
  - [minor] datasets/samples/README.md:27-28 - URL-encoded DOI or unhyphenated ORCID passes - overclaimed protection - owner: dataset-engineer
  - [minor] datasets/scripts/fetch-crossref.sh:125-128 - --full on main torrent - 197 GB with no ceiling - owner: dataset-engineer
  - [minor] datasets/dataset-manifest.yaml:396 - INVENTORY.sha256 has no sizes - verify_step impossible - owner: dataset-engineer
  - [minor] datasets/dataset-manifest.yaml:338,431; fetch-crossref.sh:84 - assumes unverified packaging - silent empty inventory - owner: dataset-engineer
  - [minor] datasets/scripts/make-samples.sh:62-66 - --out datasets/Samples/... on NTFS - guard bypassed; mkdir before refusal - owner: dataset-engineer
  - [minor] datasets/scripts/sample_tools.py:301 - <common:year>²</common:year> - uncaught ValueError aborts run - owner: dataset-engineer
  - [minor] datasets/scripts/sample_tools.py:116-119 - corrupt gzip - silently treated as truncation, not recorded - owner: dataset-engineer
  - [minor] datasets/scripts/lib.sh:140-143; fetch-openalex.sh:94,57; fetch-crossref.sh:56 - old curl ignores cap on unknown size; ETag used as regex; empty arrays fail on bash <=4.3 - owner: dataset-engineer
  - [minor] datasets/scripts/fetch-crossref.sh:123,127 - DHT not disabled - aria2c state written outside datasets/ - owner: dataset-engineer
  - [minor] datasets/dataset-manifest.yaml:336 - ORCID evidence-strength rule - entity-match policy outside owner - owner: dataset-engineer (policy belongs to entity-resolution-engineer)
  - [minor] datasets/dataset-manifest.yaml:267-274,358-365 - no documentation links or staleness - spec.md:453,474 unmet - owner: dataset-engineer
  - [minor] datasets/samples/README.md:40 - work eleven also in ORCID 3034 - wrong scenario statement - owner: dataset-engineer
  - [minor] datasets/scripts/validate-manifest.sh:234-298 - no tests for M1 or M4 - validator passes defective code - owner: dataset-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: ORCID check digits hand-computed: 1012, 2023, 3034, 4045, 5056 all valid (ISO 7064 MOD 11-2). No eval. No listing or sync commands executed by any script. Full downloads gated by --full --confirm-full (lib.sh:96-104,181). S3 prefixes are placeholders only. datasets/downloads/ is ignored (.gitignore:46). The 100,000-works claim matches docs/course/spec.md:461.
ASSUMPTIONS: The aria2 --select-file adjacent-file behaviour, the aria2c DHT file location, curl --max-filesize behaviour before 8.4.0, ORCID issue ranges, and 10.5555 being Crossref's test prefix come from reviewer knowledge, not from files read in this session.
RISKS: 10.5555 is a live, registered prefix. dblp key homepages/00/0003 (synthetic-dblp-sample.xml:132) may match a real dblp person key and is not validated. Synthetic ORCID iDs pass check-digit validation, so samples mixed with real data could link.
MANUAL ACTION REQUIRED: Human resolves https://doi.org/10.5555/synthetic.sc.0001 and confirms ORCID's issued ranges from an official ORCID page. Human decides whether M4 needs a fix before the first Crossref sample run.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: dataset-engineer repair loop for M1-M4 (and minors), then re-review; human manifest review.
```

## Review 2

## Phase 3 dataset re-review (round 2, repair 1)

**Verdict: REQUEST_CHANGES.** All four majors from round 1 are fixed for the scope they were raised on (OpenAlex, DBLP and ORCID reuse, VERIFIED labels, memory claims, and the Crossref torrent client), with one exception: the ORCID license is still VERIFIED, and the human has now ruled it must be UNVERIFIED. The rewritten `fetch-crossref.sh` also brings back the same M1 failure (a smaller file reused as the full file) through a shared output path. The minors I checked are fixed. Four new minor issues are below.

I read every file under `datasets/**` (25 files) plus `.gitignore`. Nothing was edited or run.

### Findings (ranked)

**[major] `datasets/scripts/fetch-crossref.sh:142-143, 148, 162-166`** — Owner: dataset-engineer
- **Defect:** the output path depends only on the last segment of the URL, and the skip checks never compare `source_url` or `target`.
  - Sample prefixes: `crossref/samples/$FILE_NAME.prefix-$MAX_BYTES` (line 148).
  - Complete files: `crossref/full/$FILE_NAME` (line 162), for both `--target sample-file` and `--target full-file`.
  - The full skip at 163 checks only `kind=full` plus the SHA-256.
- **Failing input:** a manifest with `sample_file_url: https://h/sample/0.jsonl.gz` and `full_file_url: https://h/full/0.jsonl.gz`, both VERIFIED. Names like `0.jsonl.gz` are what the agent observed at manifest :585.
  1. Run `--full --confirm-full`. The default target is sample-file, so the 24 MB sample file is written as `crossref/full/0.jsonl.gz` with `kind=full`.
  2. Run `--full --confirm-full --target full-file --max-full-bytes <big>`. Line 163 matches, and the script logs "already present and verified" and exits 0.
  - `--sample` with each target collides the same way at line 149.
- **Impact:** the sample-file is accepted as the 197 GB full file. This is the M1 failure again: wrong data with a valid provenance file, and the header claim at :32-34 is false.
- **Fix direction:** put the target in the path (`crossref/<target>/{samples,full}/...`) and require `source_url=$URL` in both skip checks.
- **Related, lower risk:** `fetch-orcid.sh:90` and `:103` also skip without comparing `source_url`. Running with `--url A --name f` and then `--url B --name f` reuses file A. The name is user-chosen, but the same `source_url` check would close it.

**[major] `datasets/dataset-manifest.yaml:355-361` (and :29; `datasets/schemas/orcid.md:9-10, 54`)** — Owner: dataset-engineer
- **Defect:** the ORCID license is `id: "CC0-1.0"`, `status: VERIFIED`, `verified_by: human`. The verified facts for ORCID are only the DOI and XML.
- **Impact:** a VERIFIED label sits outside the list of human-verified facts, which is the M2 class of error. It also contradicts the human's decision in this round. The exact line changes are listed under check 4.

**[minor] `datasets/scripts/lib.sh:93-99` (used by `make-samples.sh:65-74`)** — Owner: dataset-engineer
- **Defect 1:** `ds_resolve_path` only tests `-d`, so an existing symlink to a file, or a dangling symlink, as the last component is treated as "does not exist yet". It is then appended without being resolved.
  - **Failing input:** `ln -s <repo>/datasets/samples/dblp/synthetic-dblp-sample.xml /tmp/x.xml`, then `make-samples.sh --dataset dblp --in ... --out /tmp/x.xml`.
  - The guard resolves to `/tmp/x.xml` and passes. `sample_tools.py` `open(args.out, "w")` follows the link and overwrites a committed sample.
  - The comment at :82-83 ("Components that do not exist yet cannot be symlinks") is wrong for these two cases.
- **Defect 2:** line 99 uses a logical `cd`, so `..` after a symlinked component is resolved lexically before `pwd -P`.
  - **Failing input:** `--out <link-to-samples>/../samples/x.xml`. In most cases this fails closed; it resolves to the wrong place only if a sibling `samples` directory exists.
  - Use `cd -P`, and resolve `-L` and `-e` on the final component.
- **Test gap:** the validator's symlink case (:380-384) is skipped on systems that cannot create symlinks, and it covers only a directory symlink.

**[minor] `datasets/scripts/lib.sh:193`** — Owner: dataset-engineer
- **Defect:** `df -Pk "$probe" | awk 'NR == 2 { print $4 }'` assumes the Filesystem column has no spaces.
- **Failing input (from memory of Git Bash output, not checked here):** in Git for Windows, the root mount appears as `C:/Program Files/Git`, so `--out /data/...` (nearest existing ancestor on `/`) makes `$4` the **Used** column. macOS `map auto_home` is similar.
- **Impact:** the free-space check is meant to fail closed, but here it reads the wrong number. It can pass with low free space. Use `$(NF-2)`, or parse from the right.

**[minor] `datasets/scripts/validate-manifest.sh:510-571`** — Owner: dataset-engineer
- **Defect:** the stubbed sample-then-full regression covers OpenAlex, ORCID and Crossref, but not DBLP.
- **Failing input:** remove `ds_provenance_field_is "$DUMP" kind full` from `fetch-dblp.sh:109`, or move the prefix back to `$DIR/dblp.xml.gz`. The validator still passes, because DBLP is only exercised by refusal cases (:329-331).
- **Impact:** the DBLP M1 fix has no test that fails when the defect is put back.

**[minor] `datasets/schemas/crossref.md:6-9` vs `datasets/dataset-manifest.yaml:509-513`** — Owner: dataset-engineer (human decides)
- **Defect:** `crossref.md` lists "JSON Lines format" under "Verified by the human", while the manifest `format` block is UNVERIFIED. `human_verified_facts` (:30) records it only as "stated in the original work order".
- **Impact:** the two documents disagree about whether this fact is verified. The human should pick one label and both files should use it.

**[minor] `datasets/dataset-manifest.yaml:349-354`** — Owner: dataset-engineer
- **Defect:** the ORCID identifier ranges are still UNVERIFIED with "page not fetched", which contradicts the human's new decision. This is conservative rather than wrong. The fix is in check 4.

### Check 1: the four majors

| Item | Status | Evidence |
|---|---|---|
| **M1(a) OpenAlex:** a sample can never be reused as a full object | Fixed | `fetch-openalex.sh:106` samples go to `samples/<key>.sample-prefix-<cap>`, `:110` full objects to `full/<key>`, `:101` small files to `small/`. The skip at `:115-116` needs a matching SHA, the expected kind (exact awk match at `lib.sh:230-235`) and the ETag. The key regex at `:61` rejects `..`. Downloads go through `.part` and an atomic `mv` (`:124-126`, `:132-142`). |
| **M1(a) DBLP** | Fixed (no regression test, see minor) | `fetch-dblp.sh:93` writes the prefix to `md5=<md5>/samples/`. The full skip at `:109` needs `kind=full`, a SHA match and the published MD5. The full download resumes into `$DUMP.part` (`lib.sh:290`), never the sample path. `:109` is the joined line: functionally correct, cosmetic only. |
| **M1(a) ORCID** | Fixed | `fetch-orcid.sh:89` uses `samples/`, `:102` uses `full/`. Kind checks are at `:90` and `:103`; `--name` containing `.prefix-` is refused at `:63`. |
| **M1(a) Crossref** (not in round 1) | **New defect** | See the first major finding: the sample-file and full-file targets share paths. |
| **M2(b)** VERIFIED only for the listed facts | Partially fixed | DBLP (:58, 77, 85, 113), OpenAlex (:209, 248), ORCID source and XML (:338, 381) and Crossref (:470, 517) are within the list, with `verified_scope`. The `file_roles` claims are UNVERIFIED (:67-73). OpenAlex entities are UNVERIFIED (:213). `openalex.md:7-16` and `dblp.md:12-18` are corrected. **The ORCID license at :358 is VERIFIED** (second major finding). |
| **M3(c)** every memory claim is UNVERIFIED | Fixed | Purpose, subset_rule, update_strategy, linkage_fields, privacy, limitations and staleness are mappings with status UNVERIFIED and a verify_step for all four datasets (for example :42-45, 135-168, 269-300, 407-438, 539-570). The samples README (:5, 33-38, 62-66), sample headers and schema notes carry UNVERIFIED. The only remaining issue is the `crossref.md` labelling minor. |
| **M4(d)** no torrent client; only a VERIFIED direct URL is used | Fixed | `fetch-crossref.sh:82-84` reads the manifest offline. `:125-140` requires a non-null URL with exact status `VERIFIED`, otherwise prints MANUAL and exits 3 before any network call. `:141` requires https, and `:144` restricts the file name. No peer-to-peer tool names appear in any script. Manifest :481-484 has both URLs null/UNVERIFIED. |

### Check 2: minor fixes

| Item | Status | Evidence |
|---|---|---|
| m3 | Fixed (df parsing minor) | `fetch-crossref.sh:42-44, 69-72, 167-172` set the default 64 MiB, the 200 GiB ceiling and the max(60 GiB, limit) requirement. `lib.sh:185-199` fails closed. `lib.sh:297-320`: the size check runs before the rc check, `.part` is removed on both failures, and nothing is renamed to the final name on failure. |
| m6 | Fixed for the tested cases (symlink minor) | `make-samples.sh:65-73` runs the guard before `mkdir`. `lib.sh:85-116` handles backslashes, drive letters, `..`, `pwd -P` and `cygpath -am`; `ds_lower` compares case-insensitively. |
| m7 | Fixed | `sample_tools.py:36, 308-312` accept ASCII years only. `:399-404` skip and count a bad record. |
| m10 | Fixed | `validate-manifest.sh:37-45` creates the temp dir with `mktemp` under `datasets/downloads`, checks it is git-ignored, sets TMPDIR and removes it on exit. `.gitignore:46` covers `datasets/downloads/`. |
| m11 | Fixed | The identity-evidence rule is gone. Neutral limitation at :436; handoff to entity-resolution-engineer at :439-443. |
| m12 | Fixed | `source.documentation` and `staleness` exist for all four datasets, with links UNVERIFIED. Validator requires them at :80 and :122-123. |
| m13 | Fixed | README :53-55. `0011` appears only in `openalex/...works.jsonl` and `orcid/.../0000-0000-0000-3034.xml`. |
| m14 | Fixed, with one gap | Each check would fail if its original defect were put back: static scan :180-193; null-URL exit 3 :347-356; OpenAlex M1 :512-527 (complete GET plus `full_files_ok`); ORCID M1 :530-536; Crossref sample, low df, broken df, over-limit and full :539-571; m6 :359-384; m7 :273-290. Gap: no DBLP M1 test (minor), and the symlink case is conditional. I could not verify the agent's "100/100, 8 failures" figures because I ran nothing. |
| DBLP synthetic keys | Fixed | The sample uses `synthetic/work1-5,7-9`, `synthetic/proceedings1` and `synthetic/person1-3`. `sample_tools.py:190-191` rejects other keys. |
| ORCID range citation | Fixed (as UNVERIFIED) | Manifest :346, 349-354; `orcid.md:18-21`; README :22-27; all five ORCID XML headers :3-5; DBLP sample :11-15. The validator exempts only that URL (:51-58). |

### Check 4: line changes for the human's two decisions

**(a) ORCID CC0 becomes UNVERIFIED**
1. **`dataset-manifest.yaml:29`:** drop "The human also reported a CC0 badge on that page." or reword it to say the license is UNVERIFIED by human decision on 2026-10-31.
2. **`dataset-manifest.yaml:356-361`:**
   - Set `status: UNVERIFIED`. Keep `id`/`name` as "candidate", or set `id: UNVERIFIED`.
   - Delete `verified_by` (:359) and `verified_on` (:360).
   - Rewrite `evidence` (:361) as an unconfirmed observation.
   - **Add a `verify_step`.** Validator rule `validate-manifest.sh:133` rejects an UNVERIFIED block without one.
3. **`dataset-manifest.yaml:453-456`:** add an open question on the ORCID reuse terms (optional).
4. **`schemas/orcid.md:9-10`:** move the license out of "Verified by the human" and mark it UNVERIFIED.
5. **`schemas/orcid.md:54`:** "Even public CC0 data" should become "Even public data (license UNVERIFIED)".
6. No CC0 mention exists in `samples/README.md`, the sample headers or `dataset-manifest.md`.

**(b) ORCID ranges become VERIFIED, source "two ORCID pages, fetched 2026-10-31"**
1. **`dataset-manifest.yaml:26-30`:** add a `human_verified_facts` entry with both ranges and that source. `dataset-manifest.md:55` says nothing else may be VERIFIED.
2. **`dataset-manifest.yaml:351-354`:**
   - `:353` becomes `status: VERIFIED`, and `verified_by: human` plus `verified_on: "2026-10-31"` are added. **Validator `:131` rejects VERIFIED without both in the same block.**
   - `:352` `source_of_claim` becomes "two ORCID pages, fetched 2026-10-31 (human)".
   - `:351` `citation` should list both pages.
   - `:354` verify_step may be removed (not required for VERIFIED).
3. **Second page URL:** the human must supply it. If it is a support.orcid.org article with a 12-digit ID, **validator `validate-manifest.sh:51-58` (the single-URL `ORCID_ARTICLE` exemption) rejects it**. The exemption, and `dataset-manifest.md:85-87`, must be widened.
4. **`dataset-manifest.yaml:344-348`:** add the second page to `documentation`. The verify_step at :348 ("neither was fetched") becomes false; split the statuses per link or reword it.
5. **`dataset-manifest.yaml:341`:** `verified_scope` covers only the source block. No change is needed, because `identifier_structure` has its own status.
6. **`schemas/orcid.md:6-12`:** add the ranges to "Verified by the human". **`:14-21`:** remove "(provided by the human...; not fetched). Per that citation" and add the second page.
7. **`samples/README.md:22-27`:** replace "cited from the human's Phase 3 repair 1 work order ... UNVERIFIED by this agent" with "VERIFIED by the human from two ORCID pages, fetched 2026-10-31".
8. **Sample headers:**
   - `samples/orcid/synthetic-summaries/0000-0000-0000-{1012,2023,3034,4045,5056}.xml:5` ("cited from the human's ... work order, not fetched").
   - `samples/dblp/synthetic-dblp-sample.xml:14`.
   - Keep the `SYNTHETIC SAMPLE` marker, and no `--` inside XML comments.
9. **`samples/SHA256SUMS`:** lines 2 and 5-9 must be regenerated after step 8. Validator `:229-234` fails otherwise.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 re-review (round 2) of datasets/** after dataset-engineer repair 1
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] datasets/scripts/fetch-crossref.sh:142-143,148,162-166 - sample_file_url https://h/sample/0.jsonl.gz and full_file_url https://h/full/0.jsonl.gz (both VERIFIED); run --full --confirm-full, then --full --confirm-full --target full-file - line 163 skips and keeps the 24 MB sample file as the full file (M1 class; header :32-34 false). Same skip without source_url in fetch-orcid.sh:90,103 - owner: dataset-engineer
  - [major] datasets/dataset-manifest.yaml:355-361 (also :29, schemas/orcid.md:9-10,54) - ORCID license CC0 status VERIFIED with verified_by human; not in the verified fact list and against the human decision of this round - owner: dataset-engineer
  - [minor] datasets/scripts/lib.sh:93-99 (make-samples.sh:65-74) - --out pointing to an existing or dangling symlink into datasets/samples passes the guard and open("w") writes through it; logical cd before pwd -P - owner: dataset-engineer
  - [minor] datasets/scripts/lib.sh:193 - df Filesystem column containing spaces (Git Bash root mount "C:/Program Files/Git", macOS "map auto_home") makes $4 the Used figure; the free-space check can fail open - owner: dataset-engineer
  - [minor] datasets/scripts/validate-manifest.sh:510-571 - no stubbed DBLP sample-then-full test; putting the DBLP M1 defect back (fetch-dblp.sh:93/109) still passes the validator - owner: dataset-engineer
  - [minor] datasets/schemas/crossref.md:6-9 vs dataset-manifest.yaml:509-513 - JSON Lines listed as human-verified in the schema note but UNVERIFIED in the manifest - owner: dataset-engineer (human decides the label)
  - [minor] datasets/dataset-manifest.yaml:349-354 - ORCID ranges still UNVERIFIED and "not fetched", against the human decision - owner: dataset-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Majors M1 (OpenAlex/DBLP/ORCID), M3 and M4 confirmed fixed by reading; M2 partly fixed (ORCID license). m3, m6, m7, m10, m11, m12, m13, m14, the DBLP synthetic keys and the ORCID citation confirmed, with the gaps above. The agent's 100/100 and 8-failure figures were not reproduced.
ASSUMPTIONS: Items m1, m2, m4, m5, m8, m9 are accepted and not re-reported (m9 covers the ETag-as-regex grep at fetch-openalex.sh:116 and empty arrays under set -u). The Git Bash df column layout is from memory of its standard output, not observed here.
RISKS: --manifest lets any caller supply a stub manifest with a VERIFIED URL (documented as validator-only; human-run scripts). Unchecked: Windows 8.3 short names such as SCHOLA~1 may not be normalized by cygpath -am / pwd -P, which could bypass the m6 guard. fetch-orcid.sh --full has no size cap or free-space check.
MANUAL ACTION REQUIRED: The human supplies the URL of the second ORCID page used to verify the ranges, and decides whether Crossref "JSON Lines" is a VERIFIED fact.
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE: dataset-engineer repair 2 for the findings and check 4 changes, then validator re-run and a final review.
```

## Review 3

**Verdict: APPROVE.** I found no critical or major defects in the repair 2 dataset changes. There are three minor findings, none blocking, worded below so they can go into the manifest `known_limits`. Everything here comes from reading the files. I ran nothing, so the 155/155 pass and the mutation counts are the agent's and the orchestrator's observations, not mine. I did not re-run any mutation. I traced each one through the test logic, and the counts you were given agree with that trace.

### Findings

**Critical:** none.
**Major:** none.

**Minor** (do not block):

1. **Backslashes in the URL can break the exact URL match.**
   - Where: `C:\Users\majee\scholarchain-cloud\datasets\scripts\lib.sh:255-257`. The comment at :251-252 says "exact string comparison".
   - Evidence: the code is `awk -v k="$2" -v v="$3"`. POSIX awk treats backslashes in `-v` values as escape sequences, but the provenance line holds the URL written literally.
   - Failing input: a URL containing `\` (for example `...\t...`) never matches its own provenance, so it downloads again every time. In theory a URL B whose escaped form equals a stored URL A would be wrongly skipped.
   - Impact: low. URLs come from the human-recorded manifest or `--url`, and a backslash is not valid in a URL. Regex metacharacters (`. ? + [ ( |`) are handled exactly, because the code uses `index`/`substr` and `==`.
   - Owner: dataset-engineer.

2. **No test proves the URL match is exact rather than a substring or regex match.**
   - Where: `C:\Users\majee\scholarchain-cloud\datasets\scripts\validate-manifest.sh:619-621, 682`.
   - Evidence: in every test URL pair, neither URL is a substring or prefix of the other (`/sample/0.jsonl.gz` vs `/sample-v2/0.jsonl.gz`, `/orcid-a/f.xml` vs `/orcid-b/f.xml`). If the check fell back to `grep "source_url=$URL"` without `-x`/`-F`, or to a prefix match, every test would still pass.
   - Impact: the code is correct today, but nothing would catch that regression. The Major 1 tests do catch a check that is removed entirely.
   - Owner: dataset-engineer.

3. **A failed ORCID gzip test leaves the bad file at the final path.**
   - Where: `C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-orcid.sh:145`.
   - Evidence: `gzip -t "$DEST" || ds_die ...` leaves the corrupt file in place. Crossref moves it aside instead (`fetch-crossref.sh:180`, `mv -f "$DEST" "$DEST.gzip-failed"`).
   - Failing input: `--full --confirm-full --name x.tar.gz` where the server returns a truncated gzip stream.
   - Impact: a later re-run does not skip it, because the provenance is missing or its SHA-256 no longer matches. But a human could pass `<out>/orcid/full/x.tar.gz` to make-samples.sh.
   - Owner: dataset-engineer.

### Per-check confirmation

| Check | Result | Line evidence |
|---|---|---|
| 1a. Crossref target is in the save path | Confirmed | `fetch-crossref.sh:150` `$OUT/crossref/$TARGET/samples/...` and `:165` `$OUT/crossref/$TARGET/full/...`. `TARGET` can only be `sample-file` or `full-file` (:76-80). No old-layout path remains in `datasets/` (grep for `crossref/(samples\|full)/`: 0 hits). |
| 1b. Both Crossref skip checks need exact target and URL | Confirmed | :151-152 and :166-167 check kind, `target`, `source_url "$URL"`, and `ds_provenance_matches`. `ds_provenance_field_is` (lib.sh:253-258) splits each line at the first `=` and compares key and value with `==`. That is a full exact match, not a substring or regex, so regex metacharacters are safe. Backslash caveat: minor 1. |
| 1c. Same URL check in ORCID | Confirmed | `fetch-orcid.sh:109-110` (sample) and :124-126 (full, plus the optional MD5). |
| 1d. New path or collision problems | None found | The two targets now live in separate directories. A file name cannot contain `/` and cannot contain `.prefix-` (:146). Samples and full files are in separate subdirectories. A changed URL overwrites through `.part` and `mv`, and the old provenance then fails the SHA-256 check, so nothing stale is skipped. |
| 2a. ORCID license UNVERIFIED everywhere | Confirmed | Manifest :29, :373-380 (`id: UNVERIFIED`, `candidate_id`, `status: UNVERIFIED`, decision line, `verify_step`, no `verified_by`/`verified_on`) and :477. `schemas/orcid.md:19-21`, :60-62, :83. A grep for `CC0`, `Creative Commons` and `public domain` across `datasets/` finds no other ORCID license claim. Samples README and sample headers do not mention a license. |
| 2b. ORCID ranges VERIFIED, both pages cited | Confirmed | Manifest :30, :350-361, :363-372. `orcid.md:9-15`. `samples/README.md:22-30`. ORCID sample headers :3-7 (all 5 files). DBLP sample header :11-16. |
| 2c. Crossref JSON Lines and DOI order VERIFIED | Confirmed | Manifest :32 and :531-542. The plain `status: UNVERIFIED` covers only compression and line_shape (:542). `crossref.md:10-13`. |
| 2d. Nothing else upgraded to VERIFIED | Confirmed | Every VERIFIED block matches an allowed fact (see the list after this table). The schema "Verified by the human" sections match too: `dblp.md:12-18`, `openalex.md:7-13`, `orcid.md:6-15`, `crossref.md:6-11`. |
| 3a. `ds_df_avail_kb` reads Available correctly | Confirmed | lib.sh:192-204. It skips the header (`NR>1`) and joins the data lines, which handles wrapped output. It anchors on a `<digits>%` token preceded by three numeric tokens, so a Filesystem name with spaces (Git Bash `C:/Program Files/Git`) or a mount point with spaces does not shift the figure. It prints a value only when exactly one anchor is found. With `df -Pk`, GNU and BSD/macOS print the same columns. A negative Available, `-` or `n/a` fields, a missing header, or a df failure (pipefail plus `\|\| avail_kb=""`, :216) all print nothing, and :217 then refuses. |
| 3b. ORCID full: size cap, free-space check before network, fails closed | Confirmed | Cap set and checked at `fetch-orcid.sh:45-46, 53, 63, 71-74` (env default, flag wins, ceiling 200 GiB). Free-space check at :130-132 with max(60 GiB, limit), then mkdir at :133, then `ds_net_get_capped` at :135. `ds_net_get_capped` (lib.sh:320-343) reads at most limit+1 bytes with `head -c`, then deletes any result above the limit and any failed transfer. Manifest :395 matches. |
| 4a. SHA256SUMS lists every sample file | Confirmed (listing only) | 9 entries (SHA256SUMS:1-9). They match exactly the 9 files under `datasets/samples/`, leaving out README.md and SHA256SUMS. No extra or missing paths. **The hash values cannot be verified by reading.** They rest on the validator's `sha256sum --check` (validate-manifest.sh:230) and the orchestrator's observed 155/155 run. |
| 4b. Tests would fail if each fixed defect came back | Confirmed for all seven; none vacuous | See the trace list after this table. Exactness of the match is not tested (minor 2). |

**VERIFIED inventory (check 2d).** Each VERIFIED block in the manifest and the allowed fact it matches:

- **DBLP:** source :60 (the three files), license :79 (CC0 1.0), cadence :87 (monthly), size :115 (1.0 GB, 13 KB).
- **OpenAlex:** source :211 (bucket, anonymous access, folders), size :250 (1.5 TB).
- **ORCID:** source :340 (DOI and XML), documentation links :352 and :358 (the two pages the human read), identifier_structure :369 (ranges), format :401 (XML).
- **Crossref:** source :492 (DOI, 197 GB, 24 MB sample of 100 files), format :533 and :535 (JSON Lines, sorted by DOI), size :545 (197 GB, 24 MB sample).

**Test trace (check 4b).** What each test does, and how many checks fail if the defect comes back:

- **Crossref target:** :639-652. Two targets with the same file name. `has_file` checks the bytes against the URL that should have served them. With the target dropped from the path, 2 checks fail.
- **Crossref URL:** :662-675. A changed URL for the same target. Without the `source_url` check, 3 checks fail.
- **ORCID URL:** :688-701. Same `--name`, different `--url`, in both modes. Each mode fails both the fetched-URL check and `has_file`, so 4 checks fail.
- **df parsing:** :739-746. Reading field 4 of line 2 instead would accept `spaces-low`, refuse `spaces-large`, and refuse `wrapped-large`. With the ORCID `spaces-low` checks at :718-723, 5 checks fail.
- **DBLP kind=full:** :775-793. The prefix fixture is a whole object whose MD5 matches the published one. Without the kind=full check, the full run skips it as already present, so 2 checks fail.
- **DBLP prefix path:** :763 and :779-785. If the sample lands at the full-dump path, 2 checks fail.
- **ORCID cap:** :708-717. With no cap, 3 checks fail.
- **ORCID free space:** :718-724. Four df modes, each with a refusal check and a no-curl check, so 8 checks fail.

The stub curl gives each URL its own object (:445-452, :487), so the tests can tell which URL the bytes came from.

### Proposed known_limits entries (minor findings)

- `r3-awk-escape`: ds_provenance_field_is (lib.sh:255) passes values with awk -v, which treats backslashes as escapes, so a source_url containing a backslash is not compared literally (it is fetched again each run, and a contrived URL could be skipped wrongly).
- `r3-exact-url-test`: validate-manifest.sh has no test where one URL is a prefix, substring, or regex match of another, so a looser source_url match could come back without any test failing.
- `r3-orcid-gzip-keep`: fetch-orcid.sh:145 leaves a file that fails gzip -t at <out>/orcid/full/<name> (Crossref moves it aside as .gzip-failed), so a human could pass the corrupt file to make-samples.sh.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: Phase 3 final review (dataset half), dataset-engineer repair 2, datasets/** only
VERDICT: APPROVE
FINDINGS:
  - [minor] datasets/scripts/lib.sh:255 - a source_url containing a backslash (for example "\t") - awk -v treats backslashes as escapes, so the match is not literal: the file is fetched again each run, and a contrived URL could be skipped wrongly - owner: dataset-engineer
  - [minor] datasets/scripts/validate-manifest.sh:619-621,682 - no URL pair where one is a prefix or substring of the other - a regression to substring, prefix, or regex matching would not be caught - owner: dataset-engineer
  - [minor] datasets/scripts/fetch-orcid.sh:145 - --full with a truncated .gz served - the corrupt file stays at <out>/orcid/full/<name> without a matching provenance and could be passed to make-samples.sh - owner: dataset-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer). Relied on the orchestrator's observed 155 checks, 0 failed.
VALIDATION RESULTS: Checks 1-4 confirmed by reading (table above). Every VERIFIED status in the manifest and schema notes matches the human-allowed list. The ORCID license is UNVERIFIED in every place it appears.
ASSUMPTIONS: SHA256SUMS hash values are correct as shown by the validator's sha256sum --check run that the orchestrator observed; they cannot be checked by reading. Bash exports variables set before a function call (STUB_DF_MODE=..., SCHOLARCHAIN_ORCID_MAX_FULL_BYTES=... run_stub) to its child processes; the 155/155 pass agrees with that.
RISKS: Outside the repair 2 scope: fetch-dblp.sh --full (ds_net_get_full) still has no byte cap and no free-space check. That is acceptable for the human-verified ~1.0 GB dump, but it is not the same as Crossref and ORCID.
MANUAL ACTION REQUIRED: Human decides whether to add r3-awk-escape, r3-exact-url-test, and r3-orcid-gzip-keep to datasets/dataset-manifest.yaml known_limits (dataset-engineer writes them).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for Phase 3 (dataset half), together with the other half's review.
```
