# Committed dataset samples: SYNTHETIC

Owner: `dataset-engineer`. Every file under `datasets/samples/` is a **SYNTHETIC SAMPLE**. They are
hand-written, fictitious records that mirror the format of each source as `dataset-engineer`
understands it (UNVERIFIED until the human downloads real files). They are **not**
real records from DBLP, OpenAlex, ORCID, or Crossref, and nothing was downloaded to make them.

| File | Format | Records |
|---|---|---|
| `dblp/synthetic-dblp-sample.xml` | DBLP XML (`<dblp>` root, DOCTYPE `dblp.dtd`) | 12 (9 publications, 3 `www` person records) |
| `openalex/synthetic-openalex-works.jsonl` | OpenAlex works, JSON Lines | 7 |
| `openalex/synthetic-openalex-authors.jsonl` | OpenAlex authors, JSON Lines | 7 |
| `orcid/synthetic-summaries/*.xml` | ORCID record XML, one file per record | 5 |
| `crossref/synthetic-crossref-works.jsonl` | Crossref works, JSON Lines | 7 |

## Fictitious identifiers

- People: Alex Example (two different people, the homonyms `Alex Example 0001` and
  `Alex Example 0002` in dblp), Brook Sample, Casey Placeholder, Dana Fictitious, Eli Testcase.
- DOIs use the prefix `10.5555`, which Crossref documentation uses as an example prefix, and the
  suffix `synthetic.sc.NNNN`. Do not resolve them.
- ORCID iDs come from the block `0000-0000-0000-xxxx`. ORCID documents that iDs are typically
  assigned between `0000-0001-5000-0007` and `0000-0003-5000-0001`, or between
  `0009-0000-0000-0000` and `0009-0010-0000-0000`. These ranges are VERIFIED by the human from two
  ORCID pages fetched on 2026-10-31:
  [Structure of the ORCID Identifier](https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier)
  and [ORCID's identifier range expanded](https://community.orcid.org/t/orcids-identifier-range-expanded/3399).
  The block `0000-0000-0000` is outside both documented ranges. **The synthetic iDs do pass the ISO 7064 MOD 11-2 check digit**, so format
  validation alone (pattern plus check digit) will not reject them. Only the block itself marks them
  as synthetic.
- dblp record and person keys are obviously fake (`synthetic/work1` to `synthetic/work9`
  without `work6`, plus `synthetic/proceedings1`, `synthetic/person1` to `synthetic/person3`). They deliberately do not
  follow the real dblp key scheme (for example the `homepages/` prefix of person records, which is
  itself UNVERIFIED), so parsers must not learn key-prefix rules from these samples. The validator
  rejects any sample key that does not start with `synthetic/`.
- OpenAlex IDs are a letter followed by zeros (for example `W0000000001`).
- Email addresses use the domain `example.org`, reserved for examples by RFC 2606, and the country
  code `XX`, a user-assigned ISO 3166 code (both statements are from memory and UNVERIFIED).

`bash datasets/scripts/validate-manifest.sh` rejects any DOI, ORCID iD, or OpenAlex ID outside these
synthetic ranges, so a real identifier cannot be committed here by accident.

## Scenario covered

The samples link to one another so that parsers and entity resolution have something realistic to do:

- The same DOIs appear in DBLP `ee` links, Crossref `DOI`, OpenAlex `doi`, and ORCID work external IDs.
- Homonyms: two different people named Alex Example, with separate ORCID iDs and dblp suffixes.
- Name variants: `A. Example`, `B. Sample`, `E. Testcase`.
- A DBLP record without a DOI (work four), and title variants between sources (work eight).
- A six-person team (work five), a proceedings record with editors, a PhD thesis, and an informal
  preprint (`publtype="informal"`).
- Works absent from DBLP: Crossref work ten (`10.5555/synthetic.sc.0010`, present only in
  Crossref) and work eleven (`10.5555/synthetic.sc.0011`, present in OpenAlex and in the works list
  of the ORCID record `0000-0000-0000-3034`, but absent from DBLP and Crossref).
- An OpenAlex split author (`A0000000007`, no ORCID) for one Alex Example authorship.
- One ORCID record (`0000-0000-0000-5056`) with email, biography, other names, address, keywords,
  researcher URLs, department, and role, which the privacy minimizer must drop.

## Limits of representativeness

Element and field names follow the formats as known to `dataset-engineer`. They
are UNVERIFIED against the current snapshots until the human downloads them. See
`datasets/schemas/*.md` for the specific open points. Character entities such as `&uuml;` (whether the
real DBLP file uses them is UNVERIFIED) are deliberately absent so the sample parses without
`dblp.dtd`.

## Rules

- Keep every sample file under 256 KiB and all samples under 1 MiB in total, with at most 500 records.
- List every file in `SHA256SUMS`. Regenerate it with
  `cd datasets/samples && find . -type f ! -name SHA256SUMS ! -name README.md | sed 's|^\./||' | LC_ALL=C sort | xargs sha256sum | sed 's/ \*/  /' > SHA256SUMS`
  (the `sed` removes the binary-mode `*` that some Windows builds of `sha256sum` print).
- `datasets/scripts/make-samples.sh` writes real extracts to the ignored `datasets/downloads/`
  directory and refuses to write here. Promoting a real extract into this directory needs a license
  and privacy review recorded by the human.
- `.gitattributes` marks `datasets/**` as `-text`, so these bytes are committed exactly as written (LF).
