# ORCID Public Data File 2025: schema and privacy notes

Owner: `dataset-engineer`. Manifest entry: `datasets.orcid`. Sample:
`datasets/samples/orcid/synthetic-summaries/` (5 synthetic records, one XML file each).

## Verified by the human (2026-10-31)

- Landing page https://doi.org/10.23640/07243.30375589.v1, XML format.
- Identifier ranges: ORCID iDs are typically assigned between `0000-0001-5000-0007` and
  `0000-0003-5000-0001`, or between `0009-0000-0000-0000` and `0009-0010-0000-0000`. Source: two
  ORCID pages fetched by the human on 2026-10-31:
  - [Structure of the ORCID Identifier](https://support.orcid.org/hc/en-us/articles/360006897674-Structure-of-the-ORCID-Identifier)
    (ORCID support article)
  - [ORCID's identifier range expanded](https://community.orcid.org/t/orcids-identifier-range-expanded/3399)
    (ORCID announcement, which quotes the old and new ranges word for word)

## UNVERIFIED

- **License: UNVERIFIED by human decision on 2026-10-31.** An earlier report of a CC0 badge on the
  landing page is an unconfirmed observation, not verification. The manifest keeps `CC0-1.0` only as
  a labelled candidate until the human records ORCID's own statement of the reuse terms.
- **Size, file names, packaging, and publication date are UNVERIFIED.** dataset-engineer got HTTP
  403 from the figshare page on 2026-10-31 and could not read it. Because the size is unknown,
  `fetch-orcid.sh --full` has a conservative default limit (`--max-full-bytes`, 64 MiB) that the
  human raises once the size is known.
- Documentation link https://info.orcid.org/documentation/integration-guide/working-with-bulk-data/
  (named in `docs/course/spec.md`; not fetched).

## Staleness (UNVERIFIED)

The public data file is a point-in-time export, so it misses changes made after its cut-off date.
Whether ORCID publishes it annually, and the cut-off date of the 2025 file, are UNVERIFIED. Record
both from the landing page.

## Record structure (UNVERIFIED for the 2025 file, from memory)

The samples follow the ORCID message 3.0 record layout: root `record:record` with namespaces such as
`http://www.orcid.org/ns/record`, `.../common`, `.../person`, `.../activities`, `.../employment`, and
`.../work`. Previous public data files may have been tar.gz archives with one XML file per record,
split into summaries and activities files. Confirm this for 2025 from the landing page and from the
first members of a byte-range prefix (`tar -tzf <prefix> | head`, which may report an unexpected end
of file).

Paths used by the minimizer, matched by local element name so that a namespace version change does
not silently drop data:

| Output field | XML path (local names) |
|---|---|
| `orcid` | `record/orcid-identifier/path` (check digit verified, ISO 7064 MOD 11-2) |
| `given_names`, `family_name`, `credit_name` | `record/person/name/{given-names,family-name,credit-name}` |
| `last_modified` | `record/history/last-modified-date` |
| `employments[]` | each `employment-summary`: `organization/name`, `organization/disambiguated-organization/{disambiguated-organization-identifier,disambiguation-source}`, `start-date/year`, `end-date/year` (ASCII digits only; anything else becomes null) |
| `works[]` | each `work-summary`: `title/title`, `type`, `publication-date/year`, `external-ids/external-id/{external-id-type,external-id-value,external-id-relationship}` |

A record that cannot be minimized (bad iD, malformed XML, unexpected structure) is skipped and
counted (`orcid-minimize wrote N records and skipped M`); it does not abort the run.

## Privacy handling (personal data)

ORCID records describe living, identifiable people. The license of the public data file is
UNVERIFIED (human decision, 2026-10-31), and whatever it turns out to be, public personal data still
needs minimization for this project's purpose (collaboration analytics).

1. **Allowlist, not blocklist.** `sample_tools.py orcid-minimize`, called by
   `make-samples.sh --dataset orcid`, emits only the fields in the table above. Emails, biographies,
   other names, addresses, keywords, researcher URLs, person external identifiers, educations,
   departments, role titles, organization addresses, fundings, peer reviews, and all other sections
   are dropped. The validator checks this on the synthetic record `0000-0000-0000-5056`.
2. **Raw stays raw.** Raw files stay in the ignored local downloads directory or the private raw bucket
   (`${SCHOLARCHAIN_RAW_BUCKET}`). They are never committed, never embedded, and never sent to an LLM.
3. **Subset.** Only records linked to selected works (see the manifest `subset_rule`) leave the raw zone.
4. **Removal propagates.** When a newer public data file replaces the one in use (the release cadence
   is UNVERIFIED), a record that is absent from it or no longer public is removed from derived data
   at the next run.
5. **Changes need approval.** Adding a field to the allowlist (for example other names for entity
   resolution) needs a request from the owning agent and human approval recorded in the phase gate.
6. **Committed samples are synthetic** and use the iD block `0000-0000-0000-xxxx`, which is outside
   both documented assignment ranges above (VERIFIED by the human). Their check digits are valid, so format validation
   alone does not reject them.

## Open points

License (official reuse terms), file list, sizes, MD5 values, packaging, schema version, publication
date, and release cadence of the 2025 file.
