# OpenAlex snapshot: schema notes

Owner: `dataset-engineer`. Manifest entry: `datasets.openalex`. Samples:
`datasets/samples/openalex/synthetic-openalex-works.jsonl` (7) and
`synthetic-openalex-authors.jsonl` (7), both synthetic.

## Verified by the human (2026-10-31)

Only these facts:

- Bucket `s3://openalex`, anonymous access with `--no-sign-request`.
- Folders `data/jsonl` and `data/parquet`.
- About 1.5 TB in total. Only a small slice is used.

**Not verified:** the entity list (works, authors, institutions, sources, and others), the
license, and every layout detail below.

## Documentation links (UNVERIFIED)

- https://help.openalex.org/download-all-data/openalex-snapshot (reached by dataset-engineer on
  2026-10-31 by following a redirect from docs.openalex.org).
- https://help.openalex.org/tutorials/download-the-snapshot/ (named in `docs/course/spec.md`; not
  fetched).

## Seen by dataset-engineer on the official help page, 2026-10-31 (UNVERIFIED)

Source: https://help.openalex.org/download-all-data/openalex-snapshot

- Entity folders under each format folder (works, authors, institutions, sources, and others).
- Layout `data/<format>/<entity>/updated_date=<YYYY-MM-DD>/part_NNNN.(gz|parquet)`.
- JSON Lines parts are gzip-compressed, one JSON object per line. Parquet parts are snappy-compressed.
- Up to 400,000 records per part file.
- A `manifest.json` per format and per entity, written last. If it exists, the data for that format
  is complete.
- A deleted-IDs file for works. A `legacy-data/` prefix holds the frozen pre-2026 layout.
- The free snapshot is quarterly.
- A `LICENSE.txt` at the bucket root (license terms not stated on the page).

## Record fields used for linkage (UNVERIFIED, from memory)

Works: `id` (`https://openalex.org/W...`), `doi` (`https://doi.org/...` or null), `title` /
`display_name`, `publication_year`, `publication_date`, `type`, `ids`, `authorships[]`
(`author_position`, `author.id`, `author.display_name`, `author.orcid`, `institutions[]` with `id`,
`display_name`, `ror`, `country_code`, plus `raw_author_name` and `raw_affiliation_strings`),
`primary_location.source`, `primary_topic`, `referenced_works`, `cited_by_count`, `updated_date`.

Authors: `id`, `orcid`, `display_name`, `display_name_alternatives`, `ids`, `works_count`,
`last_known_institutions[]`, `updated_date`.

The synthetic samples use exactly these fields. The real records may have more, and the field list
can change between snapshots. Pin the schema by recording the snapshot's `manifest.json` and checking
a real part file.

## Bounded access pattern

`fetch-openalex.sh` never lists, syncs, or wildcards. The human chooses keys from a manual listing,
and the script reads `head-object` (size and ETag) and fetches at most `--max-bytes` from the start
of each key into `<out>/openalex/samples/<key>.sample-prefix-<N>`. Complete objects go to
`<out>/openalex/full/<key>` only in `--full --confirm-full` mode, and a full run never reuses a
sample. A byte-range prefix of a gzip part decodes up to the cut. `make-samples.sh` keeps only
complete lines.

## Open points

License text; the entity list; exact keys of `LICENSE.txt` and of each `manifest.json`; JSON Lines
or Parquet for the Hadoop stage; how to apply deleted and merged IDs.
