# DBLP XML: schema notes

Owner: `dataset-engineer`. Manifest entry: `datasets.dblp`. Sample:
`datasets/samples/dblp/synthetic-dblp-sample.xml` (synthetic, 12 records, keys `synthetic/...`).

The authority is the `dblp.dtd` that ships with the snapshot. Its SHA-256 is recorded in the manifest
(`integrity.dtd_sha256`) and pins the schema version (`schema_version: dblp-xml/dtd-of-snapshot`).
Everything in this note that is not in the "Verified by the human" list comes from
dataset-engineer's memory of the published format and is **UNVERIFIED** until the human downloads
the files. Check each point when the DTD is available.

## Verified by the human (2026-10-31)

Only these facts:

- The directory https://dblp.org/xml/ holds `dblp.xml.gz` (about 1.0 GB, replaced monthly),
  `dblp.xml.gz.md5`, and `dblp.dtd` (13 KB).
- License: CC0 1.0.

## File roles and encoding (UNVERIFIED)

- `dblp.xml.gz` is the complete dump as gzip-compressed XML.
- `dblp.xml.gz.md5` holds the MD5 digest of `dblp.xml.gz` (`fetch-dblp.sh` requires 32 hex digits
  on line 1 and fails closed otherwise).
- The dump starts with an XML declaration with `encoding="ISO-8859-1"` and
  `<!DOCTYPE dblp SYSTEM "dblp.dtd">`.
- Non-ASCII characters appear as character entities that `dblp.dtd` defines (for example `&uuml;`),
  so a parser that does not load the DTD or an equivalent entity table would fail on them.
- How to confirm: `gzip -dc dblp.xml.gz | head -n 3` for the declaration and DOCTYPE, and
  `grep -c '<!ENTITY' dblp.dtd` for the entity definitions.

## Record elements (UNVERIFIED)

Children of the root `<dblp>`: `article`, `inproceedings`, `proceedings`, `book`, `incollection`,
`phdthesis`, `mastersthesis`, `www`, and possibly `data`. Records do **not** start on their own
line: in the 2026-11-05 dump (observed by dataset-engineer) a closing tag and the next opening tag
often share a line, for example `</incollection><incollection mdate="..." key="...">`. Record
boundaries must be found in the byte stream (as `sample_tools.iter_dblp_records` does), never by
line. Until Phase 4 the `make-samples.sh --dataset dblp` extractor split by line and wrote 34 records
for `--n 3` on the real dump; it now uses the stream scanner, and `validate-manifest.sh` has a
regression check.

| Attribute | Meaning |
|---|---|
| `key` | Stable dblp record key, such as `journals/<stream>/<id>` or `homepages/<x>/<y>`. Linkage field `dblp_record_key`. The synthetic sample uses `synthetic/...` keys instead and does not exercise this scheme. |
| `mdate` | Last modification date (YYYY-MM-DD). |
| `publtype` | Optional subtype, such as `informal` for preprints. |

| Child element | Notes |
|---|---|
| `author`, `editor` | Repeated, in order. Order gives `normalized_author_sequence`. Homonyms carry a 4-digit suffix (`Name 0001`). May carry an `orcid` attribute. |
| `title` | May contain inline markup (`<i>`, `<sub>`, `<sup>`). Usually ends with a period. |
| `year` | Publication year. |
| `journal` / `booktitle` | Venue. Linkage field `venue`. |
| `volume`, `number`, `pages`, `publisher`, `school`, `series`, `isbn` | Bibliographic details. |
| `ee` | Electronic edition link, repeated. DOIs appear as `https://doi.org/<doi>`. Optional `type` attribute (for example `oa`). |
| `url` | dblp-internal table of contents path. |
| `crossref` | Key of the parent proceedings record. |
| `note` | Free text. In `www` person records, `type="affiliation"` and similar. |

## Person records (UNVERIFIED)

`www` records whose key starts with `homepages/` describe people. The first `author` is the
canonical name; further `author` elements are aliases. `url` children may hold ORCID or homepage
URLs. They link dblp person keys (`dblp_person_key`) to ORCID iDs. In the synthetic sample the
person records are the three `www` records with title `Home Page` and keys `synthetic/person1` to
`synthetic/person3`.

## XML record slices (`make-samples.sh --dataset dblp`)

The local Hadoop pipeline (Phase 4 scope decision 8) reads a slice of real records, not the DOI
lists of `extract-dblp-doi-slice.sh`. `make-samples.sh --dataset dblp` writes that slice:

- **Rule.** Stream the input (`dblp.xml.gz` through a gzip decoder, never unpacked) with the byte
  stream scanner, walk records in document order, and keep a record when its `key` attribute starts
  with any `--key-prefix`. All record element types count. Stop after `--n` kept records or at the
  end of the input. Each kept record is copied byte for byte. A key that matches several prefixes
  counts for the first prefix given.
- **Prefixes.** `--key-prefix` is repeatable, and each value may be a comma-separated list, so
  `--key-prefix journals/,conf/` equals `--key-prefix journals/ --key-prefix conf/`. Each prefix is
  1 to 64 of `A-Z a-z 0-9 / _ . -`, with at most 16 and no duplicates. Prefix matching is a plain
  string comparison, so `journals/` does not match `journalsx/...`.
- **Caps.** 500 records everywhere, and for every non-DBLP dataset. For DBLP only, the ceiling is
  **20000** when the output resolves under this repository's git-ignored `datasets/downloads/`.
  Resolution covers `..`, symlinks and Windows junctions, 8.3 short names, and MSYS mount spellings
  such as `/tmp`, and `git check-ignore` must also report the output as ignored.
  `SCHOLARCHAIN_DATASETS_DIR`, `datasets/raw/`, and `datasets/cache/` do not qualify. The shell
  checks first. `sample_tools.py` checks again with `os.path.realpath`, using a data folder derived
  from its own location. An output path that is a symlink is refused, and the file is written to a
  temporary file and renamed into place.
- **Output.** The dump's XML declaration (`ISO-8859-1`), `<!DOCTYPE dblp SYSTEM "dblp.dtd">`, a
  marker comment, `<dblp>`, the records, and `</dblp>`. When `dblp.dtd` lies beside the input, it is
  copied beside the output if absent there. An existing one that differs is refused. The
  `.provenance` file records `source_sha256`, `key_prefixes`, `records_requested`,
  `record_cap_applied`, `dtd_sha256`, the rule text, and the counters `records_scanned`,
  `records_kept`, `stop_reason`, `kept_by_prefix.<p>`, `kept_by_type.<element>`,
  `records_with_authors.{0,1,2,3,4plus}`, `max_authors_per_record`, and `records_with_doi_ee` (a
  doi.org or dx.doi.org `ee`). Authors are counted as `<author>` elements only; editors are not.
- **Well-formedness check.** `py -3 -I datasets/scripts/sample_tools.py dblp-check-xml --path FILE
  [--records N] [--key-prefixes a,b]` parses with expat. It loads only the `dblp.dtd` beside the
  file as the external subset, refuses any other external entity and any internal subset, and fails
  on an entity that the DTD does not define. ElementTree alone cannot read the real records,
  because it rejects the DTD-defined entities such as `&uuml;`.

## Derived linkage fields (definitions owned by domain-engineer and hadoop-engineer)

`doi` (from `ee`), `dblp_record_key`, `dblp_person_key`, `orcid`, `normalized_title`,
`normalized_author_sequence`, `year`, and `venue`. The normalization rules belong to the domain
contracts, not to this note.

## Open points

- Confirm the element list, the `orcid` attribute, and `publtype` values against the current DTD.
- Confirm the entity set, the encoding, and whether entity resolution needs the DTD.
- Confirm the person-record key prefix.
