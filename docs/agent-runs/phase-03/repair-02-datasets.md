# Phase 3 (dataset half): repair 02, dataset-engineer final report

All four Major 1 and minor fixes are in, the human's decisions (a), (b) and (c) are applied, and the offline validator passes: 155 checks, 0 failed. For every new regression check, putting the original defect back in a scratch copy made the validator fail. Nothing was downloaded, WebFetch was not used, and nothing outside `datasets/**` and the scratchpad was written.

**Finding-to-change map**

| Finding | Change (file:line) |
|---|---|
| Major 1, Crossref | The target is now part of the path: `<out>/crossref/<target>/{samples,full}/` (`fetch-crossref.sh:150, :165`, plan text `:94-95`, help `:32-36`). Both skip checks now also require `target=<TARGET>` and an exact `source_url=<URL>` (`:151-152` sample, `:166-167` full). |
| Major 1, ORCID | Both skip checks now require an exact `source_url` (`fetch-orcid.sh:109-110` sample, `:124-126` full). |
| Major 1 tests | `validate-manifest.sh:591-701`. The curl stub now serves a different object per URL (`:445-452`, `:487`). Covers: sample-file then full-file with the same name (`--full` and `--sample`), a changed sample-file URL for the same target, the idempotent re-run, and ORCID `--url A` then `--url B` with the same `--name` (both modes). The `crossref/sample-file/...` path checks are updated at `:568-570` and `:584`. |
| Major 2 / (a), ORCID license UNVERIFIED | Manifest line 29 is reworded with no verification claim. The license block (`dataset-manifest.yaml:373-380`) now has `id: UNVERIFIED`, `candidate_id: "CC0-1.0"` labelled as a candidate only, `status: UNVERIFIED`, a `decision` line, the evidence rewritten as an unconfirmed observation, and a `verify_step`. `verified_by` and `verified_on` are removed. There is a new open question at `:477`. In `schemas/orcid.md`, the license moved out of "Verified by the human" into a new UNVERIFIED section (`:21-24`), and the privacy text (`:63-65`) now says the license is UNVERIFIED. |
| (b), ORCID ID ranges VERIFIED | New `human_verified_facts` entry at manifest `:30`. Documentation (`:346-362`) is now per-link: the spec.md link stays UNVERIFIED, and the support article and the community page are each VERIFIED (human, 2026-10-31). The "neither was fetched" text is gone. `identifier_structure` (`:363-372`) is VERIFIED with `verified_by` and `verified_on`, `source_of_claim: "two ORCID pages, fetched 2026-10-31 (human)"`, both URLs cited, and the "not fetched" `verify_step` removed. Also updated: `schemas/orcid.md:6-15`, `samples/README.md:22-30` (keeps the check-digit and outside-the-ranges notes), and the comment headers of the 5 ORCID samples (lines 4-6) and of `synthetic-dblp-sample.xml` (lines 13-15). The SYNTHETIC SAMPLE marker is kept, and there is no `--` inside any comment. `samples/SHA256SUMS` is regenerated and passes `sha256sum --check`. The validator's ORCID_ARTICLE exemption did not need to change, because the community URL has no 12-digit number. |
| (c), Crossref JSON Lines and DOI order VERIFIED | `human_verified_facts` `:31-32`. The format block (`:532-542`) now has `container_status: VERIFIED` and `record_order: "Records are sorted by DOI."` with `record_order_status: VERIFIED`, plus `verified_by`, `verified_on` and `source_of_claim`. Compression and line shape stay UNVERIFIED. `schemas/crossref.md:6-14` matches the manifest. |
| df parsing | New `ds_df_avail_kb` in `lib.sh:184-207`, used at `:216`. It joins all data lines, which handles wrapped output. It then anchors on the Capacity field (`N%`, preceded by three numbers) and reads the field before it, which is `$(NF-2)` when the mount point has no spaces. Zero or several matches, or non-numeric output, print nothing, so the caller fails closed. Tests: the df stub modes `spaces-*`, `wrapped-*` and `garbage` (`validate-manifest.sh:458-472`) and 8 `df_case` checks (`:726-746`). |
| DBLP regression | `validate-manifest.sh:748-793` runs a stubbed sample, then a full download. It also plants a prefix file whose provenance says `kind=byte-range-prefix` at the full-dump path, with bytes equal to the published MD5. `fetch-dblp.sh:109-110` is re-split onto two lines with the logic unchanged. |
| ORCID cap and free space | `--max-full-bytes` and `SCHOLARCHAIN_ORCID_MAX_FULL_BYTES`: default 64 MiB, fixed ceiling 200 GiB (`fetch-orcid.sh:44-46, :53, :63, :71-74`). The script calls `ds_require_free_space` with max(60 GiB, limit) before any network call (`:130-132`), then `ds_net_get_capped` (`:135`). Manifest `full_size_cap` (`:395`) says the human must raise the default once the size is known. Tests at `validate-manifest.sh:703-724`: ceiling, over-limit (with the env variable too), and low, broken, garbage and spaces-low df. |
| Three new known limits | `r2-symlink`, `r2-shortname` and `r2-test-manifest` at manifest `:640-648`. None of them are fixed. |

**Defect put back → result** (runs used the 154-check validator; the later edit only adds one check, which passes outside the DBLP path case)

| Defect put back | Result |
|---|---|
| Full original Crossref defect | 7 FAIL |
| Crossref, `source_url` check only | 3 FAIL |
| Crossref, target removed from the path only | 2 FAIL |
| ORCID, `source_url` check removed | 4 FAIL |
| Old `NR == 2 { print $4 }` df parsing | 5 FAIL |
| DBLP, `kind full` removed from the full-dump skip | 2 FAIL |
| DBLP, sample prefix moved back to `$DIR/dblp.xml.gz` | 2 FAIL (155-check run). The first run aborted at a `cp`; the validator was then fixed to fail cleanly instead of aborting, and the case was re-run. |
| ORCID, uncapped `ds_net_get_full` | 3 FAIL |
| ORCID, free-space check removed | 8 FAIL |

**Complete list of VERIFIED facts** (each status is VERIFIED with `verified_by: human`, 2026-10-31). Every one is in `human_verified_facts` at `:27-32`.
1. DBLP files at https://dblp.org/xml/ (`:60`), license CC0 1.0 (`:79`), monthly cadence (`:87`), size about 1.0 GB and the DTD 13 KB (`:115`). All four are in fact `:27`.
2. OpenAlex bucket, anonymous access and folders (`:211`), size about 1.5 TB (`:250`). Both are in fact `:28`.
3. ORCID landing page DOI (`:340`) and XML container (`:401`). Both are in fact `:29`.
4. ORCID support article and community page (`:352`, `:358`) and the identifier ranges (`:369`). All are in fact `:30`.
5. Crossref DOI, 197 GB and the 24 MB sample (`:492`, `:545`), in fact `:31`. JSON Lines (`:533`) and sorted by DOI (`:535`), in fact `:32`.

```text
STATUS: COMPLETE
OWNER: dataset-engineer
WORK ORDER: Phase 3 repair 2 (final): Major 1, Major 2/(a), (b), (c), df parsing, DBLP regression, ORCID cap and free space, three new known_limits
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\datasets\dataset-manifest.yaml; C:\Users\majee\scholarchain-cloud\datasets\scripts\lib.sh; C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-crossref.sh; C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-orcid.sh; C:\Users\majee\scholarchain-cloud\datasets\scripts\fetch-dblp.sh (line split only); C:\Users\majee\scholarchain-cloud\datasets\scripts\validate-manifest.sh; C:\Users\majee\scholarchain-cloud\datasets\schemas\orcid.md; C:\Users\majee\scholarchain-cloud\datasets\schemas\crossref.md; C:\Users\majee\scholarchain-cloud\datasets\schemas\dataset-manifest.md; C:\Users\majee\scholarchain-cloud\datasets\samples\README.md; C:\Users\majee\scholarchain-cloud\datasets\samples\SHA256SUMS; C:\Users\majee\scholarchain-cloud\datasets\samples\dblp\synthetic-dblp-sample.xml; C:\Users\majee\scholarchain-cloud\datasets\samples\orcid\synthetic-summaries\0000-0000-0000-{1012,2023,3034,4045,5056}.xml (comment headers only)
COMMANDS RUN: bash -n on all 7 datasets/scripts/*.sh (all OK); bash datasets/scripts/validate-manifest.sh (offline, stubbed curl/aws/df; peer-to-peer tools are failing shims); sha256sum --check SHA256SUMS (OK); mutation driver C:\Users\majee\AppData\Local\Temp\claude\C--Users-majee-scholarchain-cloud\cf5fe10c-c64a-4aaa-bafe-ab6760665f04\scratchpad\mutate.sh (scratch copies under scratchpad\mut); git check-ignore -v --no-index on each of the 25 datasets files; git status --porcelain --untracked-files=all
TEST RESULTS: validate-manifest.sh exit 0, "155 checks, 0 failed" (INFO: 68 UNVERIFIED fields, 8 PENDING_DOWNLOAD blocks; m6 symlink case skipped because this system cannot create symlinks). Defects put back: Crossref original 7 FAIL; Crossref without source_url 3 FAIL; Crossref without target in path 2 FAIL; ORCID without source_url 4 FAIL; old df parsing 5 FAIL; DBLP without kind=full 2 FAIL; DBLP prefix at the full-dump path 2 FAIL; ORCID uncapped 3 FAIL; ORCID without free-space check 8 FAIL.
VALIDATION RESULTS: All 25 files under datasets/ are not git-ignored. datasets/downloads/ is ignored by .gitignore:46 and holds no files (the validator removes its temp directory). git status shows only the 25 untracked "?? datasets/..." files; nothing else changed.
ASSUMPTIONS: The ORCID default limit is 64 MiB, the same as Crossref, as a conservative placeholder. The DOI-order fact is recorded as stated; whether it holds within each file or across files is left as a verify_step. The ORCID documentation list was changed to per-link mappings so that link statuses can differ, and dataset-manifest.md documents the new form.
RISKS: The df parser picks the wrong figure only if the mount point contains a token like "N%" preceded by three numbers. Mutation runs other than the DBLP path case ran before the last validator edit, which only added one check. r2-symlink, r2-shortname and r2-test-manifest are recorded as open, not fixed. The human's disk shows 12,611,380 KiB (about 12 GiB) free, so any --full run will be refused by the 60 GiB minimum until space is freed.
MANUAL ACTION REQUIRED: Human reviews the manifest (the ORCID license is now UNVERIFIED with a CC0-1.0 candidate only); raises --max-full-bytes for ORCID once file sizes are known; records ORCID and Crossref reuse terms when found; commits the phase.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of datasets/** and the human manifest review and gate
```
