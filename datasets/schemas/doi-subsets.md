# DOI-driven subsets (Phase 4)

Owner: `dataset-engineer`. Manifest entries: `subset_rule` of `datasets.dblp`, `datasets.openalex`,
`datasets.crossref`, and `datasets.orcid`. Checked offline by
`bash datasets/scripts/validate-manifest.sh` (section 9).

The human's Phase 4 scope decision 1 says that OpenAlex, Crossref, and ORCID are used only as
bounded subsets driven by the DOIs of a bounded DBLP slice. No enrichment dataset is downloaded in
full, listed, or paged through.

## Pipeline

```text
dblp.xml.gz (local, verified) --extract-dblp-doi-slice.sh--> slice/dois.tsv, slice/dblp-orcids.tsv
slice/dois.tsv --fetch-openalex-subset.sh--> openalex/works.jsonl
slice/dois.tsv --fetch-crossref-subset.sh--> crossref/works.jsonl
dblp-orcids.tsv + openalex + crossref --fetch-orcid-subset.sh--> orcid/orcid-minimized.jsonl
```

Run them in this order (ORCID last, because it reads the other two outputs):

```bash
bash datasets/scripts/extract-dblp-doi-slice.sh --run --n 50          # offline; prints slice_dir=...
bash datasets/scripts/fetch-openalex-subset.sh --fetch --slice <slice_dir>
bash datasets/scripts/fetch-crossref-subset.sh --fetch --slice <slice_dir>
bash datasets/scripts/fetch-orcid-subset.sh --fetch --slice <slice_dir>
```

Without `--run` or `--fetch`, every script only prints its plan and makes no network call.

## Slice rule (DBLP)

The dump is streamed through gzip and never unpacked. Records are found by their element
boundaries in the byte stream, not by line (in the real dump a closing tag and the next opening tag
often share a line). In document order, a record is kept when all of these hold:

1. its element is one of `--types` (default `article,inproceedings,incollection,book,proceedings,phdthesis,mastersthesis`),
2. its `key` starts with `--key-prefix` (default: any key),
3. it has at least `--min-authors` `<author>` elements (default 2, because the project studies
   coauthorship), and
4. one of its `<ee>` links is an `http(s)://doi.org/` or `http(s)://dx.doi.org/` URL.

The DOI is the first such link of the record. It is XML-unescaped (the five XML entities only),
percent-decoded, and lower-cased. A DOI with any other character entity is skipped and counted. A
DOI already taken is skipped and counted. Extraction stops after `--n` DOIs (default 50, hard
ceiling 10000) or `--max-scan-records` records (default 2,000,000, ceiling 20,000,000).

The output directory is `subsets/dblp-sha256=<16 hex>/n=<n>_rule=<10 hex>/`, derived from the input
SHA-256 and the rule (as JSON), so different slices never overwrite each other. Use several `--n`
values (and, for example, `--key-prefix journals/` or `conf/`) for experiments at several sizes.
The first records of the 2026-11-05 dump are encyclopedia entries (`reference/vision/...`), so the
default slice is not representative of DBLP.

| File | Columns |
|---|---|
| `slice/dois.tsv` | `doi`, `dblp_key`, `record_type`, `year`, `n_authors` (no names) |
| `slice/dblp-orcids.tsv` | `doi`, `dblp_key`, `orcid` (from `<author orcid="...">`, check digit verified) |
| `slice/slice.provenance` | input SHA-256, rule JSON, counters, stop reason, output SHA-256 values |

## Request rules (OpenAlex, Crossref, ORCID)

| | OpenAlex | Crossref | ORCID |
|---|---|---|---|
| Request | `GET https://api.openalex.org/works/doi:{doi}` | `GET https://api.crossref.org/works/{doi}` | `GET https://pub.orcid.org/v3.0/{orcid}/record` (XML) |
| Items per run | `--max-dois` 50 (ceiling 2000) | `--max-dois` 50 (ceiling 2000) | `--max-orcids` 25 (ceiling 500) |
| Contact parameter | `mailto`, only if `SCHOLARCHAIN_API_CONTACT` is set | same | never |

Common bounds, in `datasets/scripts/subset_lib.sh`:

- One request per item. No listing, search, filter query, cursor, or dump.
- Rate limit: `--min-interval-ms` between any two requests (default 1000, floor 250, ceiling
  60000). These defaults are conservative choices, not published limits (see the manifest).
- Retries: `--max-attempts` (default 3, ceiling 5) on HTTP 429, 5xx, or no response. The backoff is
  2 s, then 4 s, doubling up to 60 s; a numeric `Retry-After` is honoured up to 120 s. HTTP 404 is a
  miss and is not retried. Other 4xx codes, invalid bodies, and bodies above 4 MiB are errors and are
  not retried in that run.
- The run stops after 5 consecutive failed items (exit 4).
- HTTPS only, also across redirects (at most 3), with a 60 s limit per request.

Resume and idempotency: `<source>/status.tsv` records `item, state, http, attempts, retrieved_at_utc`.
A re-run skips items whose latest state is `ok` or `miss`, retries `error-*` items, and requests at
most the per-run bound of new items. A finished slice makes no request, and the JSON Lines output
is rewritten byte-identical.

## Output envelopes

`openalex/works.jsonl` and `crossref/works.jsonl` have one JSON object per fetched DOI, in slice
order: `source`, `requested_doi`, `doi_match` (whether the record's DOI equals the requested one),
`endpoint` (without any contact parameter), `http_status`, `retrieved_at_utc`, and `record` (the
OpenAlex work, or the Crossref `message` object). `orcid/orcid-minimized.jsonl` has `source`
(`orcid-public-api`), `requested_orcid`, `endpoint`, `http_status`, `retrieved_at_utc`, `privacy`,
and `record` (minimized). Each file has a `.provenance` file with the counts (`planned`, `ok`,
`miss`, `error`, `pending`, `requests_this_run`, `attempts_this_run`, `stop_reason`) and SHA-256.

## How ORCID iDs are reached from the DOIs

Offline, before any ORCID request (`subset_tools.py orcid-collect`):

1. `slice/dblp-orcids.tsv` (DBLP author `orcid` attributes of the slice records),
2. `authorships[].author.orcid` of each record in `openalex/works.jsonl`,
3. `author[].ORCID` of each record in `crossref/works.jsonl`.

iDs with an invalid check digit are dropped and counted. The rest are deduplicated and ordered by
the slice position of their first DOI (ties by iD). At most 2000 candidates are planned
(`orcid/plan.tsv`), and `orcid/orcids.tsv` records `orcid, first_doi, sources`. A source that has
not been fetched yet contributes nothing.

## Privacy

- ORCID responses are personal data. Each response is written to `orcid/tmp/`, reduced at once by
  `sample_tools.minimize_orcid_root` to the allowlist in `orcid.md`, and deleted. Responses with a
  DOCTYPE or entity declaration are refused. `orcid/tmp/` is also cleared at the start of every run,
  so raw XML from a killed run survives at most until the next run.
- OpenAlex and Crossref records contain author names, ORCID iDs, and affiliations. They stay in the
  git-ignored downloads directory or the private raw bucket, like the dumps.
- `SCHOLARCHAIN_API_CONTACT` is unset by default and has no default value anywhere in the
  repository. When a human sets it, it is sent as `mailto` to OpenAlex and Crossref only. It is never
  logged and never written to `plan.tsv`, `status.tsv`, outputs, or provenance (`contact_param=`
  records only `none` or `sent-not-recorded`). No script contains a contact address, API key,
  token, or credential header, and the User-Agent is `ScholarChain-datasets/1 (bounded DOI subset
  fetch)`. The validator checks all of this.

## Unverified points

API terms, limits, and data licenses for anonymous use of the three APIs are UNVERIFIED. See the
`agent_observations` and `open_questions` of each manifest entry.
