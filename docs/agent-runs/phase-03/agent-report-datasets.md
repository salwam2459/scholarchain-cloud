# Phase 3 (dataset half): dataset-engineer final report

I built the Phase 3 dataset work under `datasets/` and the offline validator passes (60 checks, 0 failed). Nothing was downloaded, no fetch script was run in a network mode, and no cloud command was run.

**What's there**
- **Manifest** (`datasets/dataset-manifest.yaml`): entries for DBLP, OpenAlex, ORCID and Crossref with every field the spec lists. The human-verified facts carry `verified_by: human` and `verified_on: "2026-10-31"`. Every unconfirmed value is `UNVERIFIED` with a note on how to confirm it. Values that only exist after a download (DBLP MD5, SHA-256, download date, observed sizes) are `null`, marked `PENDING_DOWNLOAD`. S3 prefixes are placeholders like `${SCHOLARCHAIN_RAW_BUCKET}`; no bucket name or account ID appears.
- **Scripts** (`datasets/scripts/`): one fetch script per source plus `make-samples.sh`, which cuts a small local sample from a downloaded file. By default every fetch script only prints a plan and makes no network calls. `--sample` is capped (8 MiB default, 256 MiB ceiling). A full download needs both `--full` and `--confirm-full`. Re-runs skip files already downloaded and verified. OpenAlex fetches only object keys you name (never a listing or sync of the bucket), and Crossref downloads only selected files from the torrent.
- **Privacy**: the ORCID sample tool keeps only an allowlist (iD, names, last-modified date, employer and years, work titles, types, years and external IDs). The validator confirms it drops the fake email, biography and other personal fields in one test record.
- **Validator** (`validate-manifest.sh`): during its script checks, `curl`, `wget`, `aws` and `aria2c` are replaced with stubs that record any call, so it confirms that default runs and refused runs never reach the network. I also fed it six broken copies of the manifest (missing field, `verified_by` set to an agent, a real bucket name, a missing note, a wrong record count, only two enrichment sources); each one failed, as it should. Samples containing a real-looking DOI, ORCID iD or OpenAlex ID are rejected too.

**Samples** (all synthetic, hand-written, labelled in each file and in `datasets/samples/README.md`):

| File | Records |
|---|---|
| `datasets/samples/dblp/synthetic-dblp-sample.xml` | 12 |
| `datasets/samples/openalex/synthetic-openalex-works.jsonl` | 7 |
| `datasets/samples/openalex/synthetic-openalex-authors.jsonl` | 7 |
| `datasets/samples/orcid/synthetic-summaries/` (5 files) | 5 |
| `datasets/samples/crossref/synthetic-crossref-works.jsonl` | 7 |

They total 47,126 bytes. They use fictitious names, DOIs under the `10.5555` prefix, ORCID iDs in the `0000-0000-0000-xxxx` block (outside issued ranges) and zero-padded OpenAlex IDs. `git check-ignore -v --no-index` returned exit 1 (not ignored) for all 26 files under `datasets/`. The `dblp*.xml` and `*.xml.gz` rules mentioned in the work order are not in the current `.gitignore`, and the DBLP sample name avoids them anyway.

**Things I found that you should know**
- The DBLP directory listing (fetched 2026-10-31) shows `dblp.xml.gz` modified 2026-11-01 00:05 server time, so your download will get the November dump, not the one you checked.
- That page shows no license text; the manifest asks which dblp page states CC0 1.0.
- The Crossref DOI leads to an Academic Torrents page, so the download is torrent-only and needs `aria2c`. The page lists "March 2025", 196.94 GB in 33,402 files, and a blank license field.
- The ORCID figshare page returned HTTP 403, so I couldn't read file names or sizes.
- These page readings went through a summarizing fetch tool, so they are recorded under `agent_observations` as UNVERIFIED hints, not facts.

**Still UNVERIFIED** (30 fields):
- **DBLP:** whether `README.txt` documents the dump, which page states CC0, and the file encoding and DOCTYPE line.
- **OpenAlex:** license, how often snapshots are released, compression, schema version, and the documentation link.
- **ORCID:** file list, packaging, size, publication date and schema version.
- **Crossref:** license, release date, compression, what each JSON line contains, schema version, and the torrent distribution.

**Open questions**
- **DBLP:** which page states CC0, whether `https://dblp.org/xml/release/` offers dated snapshots that are better to pin, and the server time zone (which sets `snapshot_date`).
- **OpenAlex:** what `LICENSE.txt` says, the exact keys of the license and `manifest.json` files, and JSON Lines vs Parquet for the Hadoop stage.
- **ORCID:** file names, sizes and MD5s, the split between summaries and activities, and the schema version.
- **Crossref:** official reuse terms, the sample torrent's URL and hash, the release date, and the line shape.

**Limits and risks**
- **Validator is not a full YAML parser.** PyYAML isn't installed, so it checks a restricted YAML subset with awk.
- **Validator needs Python.** It requires Python 3.8 or later (found here as `py -3`).
- **Download paths are untested.** The fetch scripts' network code is syntax-checked only, as the rules required.
- **Unchecked assumptions in the scripts:** I assumed dblp.org honours byte-range requests (the byte cap holds locally either way) and assumed the format of `aria2c --show-files`. If that output doesn't parse, the script stops.
- **Formats from memory:** the ORCID XML layout and the DBLP element list are written from my knowledge of the formats, not checked against the 2025 file or the current DTD.
- **Unverified identifier claims:** that `10.5555` is Crossref's example prefix and that the `0000-0000-0000` block is outside ORCID's issued ranges are my assumptions, not checked by you.

I didn't run `sbt check`: every change is under `datasets/`, which the sbt build doesn't reference.

```text
STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 3 (dataset-engineer part): dataset manifest, bounded scripts, synthetic samples, schema notes for DBLP, OpenAlex, ORCID, Crossref
FILES CREATED:
  C:\Users\majee\scholarchain-cloud\datasets\dataset-manifest.yaml
  C:\Users\majee\scholarchain-cloud\datasets\scripts\lib.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-dblp.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-openalex.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-orcid.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-crossref.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\make-samples.sh
  C:\Users\majee\scholarchain-cloud\datasets\scripts\sample_tools.py
  C:\Users\majee\scholarchain-cloud\datasets\scripts\validate-manifest.sh
  C:\Users\majee\scholarchain-cloud\datasets\schemas\dataset-manifest.md
  C:\Users\majee\scholarchain-cloud\datasets\schemas\dblp.md
  C:\Users\majee\scholarchain-cloud\datasets\schemas\openalex.md
  C:\Users\majee\scholarchain-cloud\datasets\schemas\orcid.md
  C:\Users\majee\scholarchain-cloud\datasets\schemas\crossref.md
  C:\Users\majee\scholarchain-cloud\datasets\samples\README.md
  C:\Users\majee\scholarchain-cloud\datasets\samples\SHA256SUMS
  C:\Users\majee\scholarchain-cloud\datasets\samples\dblp\synthetic-dblp-sample.xml (12 records)
  C:\Users\majee\scholarchain-cloud\datasets\samples\openalex\synthetic-openalex-works.jsonl (7 records)
  C:\Users\majee\scholarchain-cloud\datasets\samples\openalex\synthetic-openalex-authors.jsonl (7 records)
  C:\Users\majee\scholarchain-cloud\datasets\samples\orcid\synthetic-summaries\0000-0000-0000-{1012,2023,3034,4045,5056}.xml (5 records)
  C:\Users\majee\scholarchain-cloud\datasets\samples\crossref\synthetic-crossref-works.jsonl (7 records)
FILES MODIFIED: none outside the new datasets/** files. Nothing committed.
COMMANDS RUN:
  bash -n on all 7 datasets/scripts/*.sh: all OK
  bash datasets/scripts/validate-manifest.sh: first run 61 checks, 3 failed (UNVERIFIED schema_version without verify_step; fixed); final run 60 checks, 0 failed, exit 0
  Validator against 6 mutated manifests (temp copies): all exit 1 with the expected FAIL
  sample_tools.py check-sample with a real-looking DOI, ORCID iD, and OpenAlex ID (temp copies): all rejected, exit 1
  sample_tools.py on truncated gzip and tar.gz inputs in the scratchpad: complete records only; 500-record ceiling enforced
  git check-ignore -v --no-index on every datasets/ path: exit 1 (not ignored) for all 26 files
  git status --porcelain: only untracked datasets/** files
  grep for "datasets" in build.sbt and project/**/*.sbt|*.scala: no references
  WebFetch (official pages only, no dataset files): dblp.org/xml/; help.openalex.org snapshot page; academictorrents.com Crossref page (DOI redirect target); figshare ORCID page (HTTP 403)
TEST RESULTS: validate-manifest.sh 60/60 PASS
VALIDATION RESULTS: manifest structure and status rules PASS; placeholders-only S3 URIs PASS; no 12-digit account IDs PASS; 5 sample entries match declared counts PASS; SHA256SUMS PASS; samples 47,126 bytes, none git-ignored PASS; ORCID minimizer privacy check PASS; default runs and refused runs make no network calls PASS
ASSUMPTIONS: 10.5555 is Crossref's example DOI prefix; ORCID block 0000-0000-0000 is outside issued ranges; ORCID samples follow the message 3.0 layout; DBLP element and attribute names come from knowledge of dblp.dtd; Crossref lines are one work object each; format of aria2c --show-files output. All recorded as UNVERIFIED where they affect the manifest.
RISKS: validator checks a YAML subset with awk (no YAML library available); fetch-script network paths are unexercised by rule; dblp.xml.gz was replaced around 2026-11-01, so the human's download will differ from the dump checked on 2026-10-31; agent_observations come from a summarizing fetch tool; validator requires Python 3.8+.
MANUAL ACTION REQUIRED: human runs the downloads (see retrieval.* in the manifest), copies .provenance values into PENDING_DOWNLOAD blocks, and resolves the UNVERIFIED fields and open_questions; manifest review by code-reviewer and the human.
BLOCKED-ON OWNER: none for this work order. Follow-ups for the orchestrator: S3 upload path and bucket outputs (infra-engineer); final configuration variable names behind the ${SCHOLARCHAIN_*} placeholders (domain-engineer).
BLOCKED-ON EVIDENCE: n/a
NEXT GATE: code-reviewer manifest review (verify no invented license, identifier, or source), then human review and download
```
