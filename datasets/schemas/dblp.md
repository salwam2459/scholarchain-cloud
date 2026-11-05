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

## Derived linkage fields (definitions owned by domain-engineer and hadoop-engineer)

`doi` (from `ee`), `dblp_record_key`, `dblp_person_key`, `orcid`, `normalized_title`,
`normalized_author_sequence`, `year`, and `venue`. The normalization rules belong to the domain
contracts, not to this note.

## Open points

- Confirm the element list, the `orcid` attribute, and `publtype` values against the current DTD.
- Confirm the entity set, the encoding, and whether entity resolution needs the DTD.
- Confirm the person-record key prefix.
