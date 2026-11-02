# Crossref Public Data File 2025: schema notes

Owner: `dataset-engineer`. Manifest entry: `datasets.crossref`. Sample:
`datasets/samples/crossref/synthetic-crossref-works.jsonl` (7 synthetic works).

## Verified by the human (2026-10-31)

- DOI https://doi.org/10.13003/87bfgcee6g. 197 GB, with a 24 MB sample of 100 files for
  prototyping.
- JSON Lines format, and records are sorted by DOI. Source: the Crossref 2025 public data file page
  (DOI https://doi.org/10.13003/87bfgcee6g), read by the human on 2026-10-31.
- **Compression and line shape are UNVERIFIED** (see below), and so is the scope of the DOI order
  (within each file or across files).
- **The license of the data itself is UNVERIFIED.**

## Documentation links (UNVERIFIED)

- https://www.crossref.org/services/metadata-retrieval/public-data-file/ (named in
  `docs/course/spec.md`; not fetched).

## Staleness (UNVERIFIED)

The public data file is a point-in-time export, so deposits and updates after its cut-off date are
missing. The cut-off date (the agent observation below suggests March 2025) and the release cadence
are UNVERIFIED.

## Seen by dataset-engineer, 2026-10-31 (UNVERIFIED)

The DOI redirected to an Academic Torrents page titled "March 2025 Public Data File from Crossref"
(196.94GB, 33402 files named like `0.jsonl.gz`), offered only for peer-to-peer download, with an
empty license field. A related "[Sample Dataset]" entry of 24.33MB is listed. Its page was not opened.

## Retrieval

No script in this repository starts a peer-to-peer client. `fetch-crossref.sh` downloads only from a
direct HTTPS URL recorded in `datasets.crossref.source.direct_download` with status VERIFIED. No such
URL is recorded now (both fields are null and UNVERIFIED), so `--sample` and `--full` print manual
instructions and exit with status 3 before any network call. Full downloads have a hard byte limit
(`--max-full-bytes`, default 64 MiB, fixed ceiling 200 GiB) and require at least
max(60 GiB, limit) free on the destination file system, checked offline with `df` first.
Downloads land under `<out>/crossref/<target>/{samples,full}/` (target `sample-file` or
`full-file`), and a re-run skips a file only when its provenance names the same target and exactly
the manifest URL, so the two targets never share a file even though their names can be equal.

## Line shape (UNVERIFIED)

The sample assumes one Crossref REST API work object per line. Earlier public data files may have
used `{"items": [...]}` JSON files instead, so check a real line first:
`gzip -dc <file>.jsonl.gz | head -c 2000`.

Fields used for linkage (from memory, UNVERIFIED):

| Field | Notes |
|---|---|
| `DOI` | Lower-case comparison. Linkage field `doi`. |
| `title[]` | Array, usually one element. |
| `container-title[]` | Journal or proceedings name. |
| `type`, `subtype` | For example `journal-article`, `proceedings-article`, `posted-content` / `preprint`. |
| `issued.date-parts`, `published.date-parts` | `[[year, month?, day?]]`. Linkage field `issued_year`. |
| `author[]` | `given`, `family`, `sequence` (`first` or `additional`), `affiliation[].name`, optional `ORCID` (URL form) and `authenticated-orcid`. |
| `publisher`, `member`, `prefix`, `indexed`, `reference-count`, `is-referenced-by-count` | Provenance and quality signals. |

## Integrity

No published checksum for the file is known (UNVERIFIED whether Crossref publishes one). A direct
download records `size_bytes` and SHA-256 in `<file>.provenance` and runs `gzip -t` on `.gz` files.
`fetch-crossref.sh --inventory DIR` writes `INVENTORY.sha256` (SHA-256 per `.jsonl.gz` after
`gzip -t`) for files the human obtained by other means; it records no sizes.

## Open points

Official reuse terms; an official direct download URL for the sample and full files; release date
and cadence; line shape.
