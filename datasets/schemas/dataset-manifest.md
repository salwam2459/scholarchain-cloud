# Dataset manifest schema (`scholarchain-dataset-manifest/1`)

Owner: `dataset-engineer`. Describes `datasets/dataset-manifest.yaml`. Checked offline by
`bash datasets/scripts/validate-manifest.sh`.

## Syntax restrictions

The validator has no YAML library, so the manifest stays inside a simple subset of YAML:
block style only, 2-space indentation, no tabs, LF line endings, no anchors or aliases, no
multi-line scalars, and one `key: value` per line. Values containing `: ` or `#` are quoted.

## Required fields per dataset

Each entry under `datasets:` must contain the following fields. They map to the course
specification's "Dataset manifest" list.

| Field | Course requirement |
|---|---|
| `name`, `purpose`, `required` | Name and purpose |
| `owning_agent` (must be `dataset-engineer`), `consumers` | Owning agent |
| `source` | Official source and documentation links (`source.documentation` is required; Crossref also has `source.direct_download`) |
| `license` | License or reuse terms |
| `snapshot` | Snapshot or retrieval date |
| `staleness` | Known staleness (`text`, `status`, `verify_step`) |
| `retrieval` | Retrieval command or script (`script`, `plan_command`, `sample_command`, `full_command`, `sample_generation`, `run_by`) |
| `format` | File format and compression |
| `size` | Expected (`expected`) and observed (`observed_bytes`) size |
| `s3` | S3 raw prefix (`raw_prefix`, `sample_prefix`) as `${SCHOLARCHAIN_*}` placeholders |
| `integrity` | SHA-256, ETag policy, or equivalent (`method`, `etag_policy`, digests) |
| `schema` | Schema version (`schema_version`) and notes path (`notes`) |
| `subset_rule` | Selected subset rule |
| `update_strategy` | Incremental update strategy |
| `linkage_fields` | Linkage fields |
| `privacy` | Personal data and privacy considerations |
| `limitations` | Known omissions or quality limitations |
| `validation` | Validation commands |
| `samples` | Committed sample files (`path`, `format`, `records`) |
| `open_questions` | Unresolved availability or format questions |

Fields that carry prose (`purpose`, `subset_rule`, `update_strategy`, `staleness`) are mappings
with `text`, `status`, and `verify_step`. `limitations` has `items`, `linkage_fields` has `fields`,
and `privacy` has `personal_data` and `handling`; each also has `status` and `verify_step`. A
statement dataset-engineer wrote from memory is always `UNVERIFIED`.

Optional per dataset:

- `agent_observations`: facts an agent read on an official page. Each item has `observed_by`,
  `observed_on`, `url`, `note`, `status: UNVERIFIED`, and `verify_step`.
- `handoffs`: questions that belong to another agent (for example entity-match policy for
  `entity-resolution-engineer`). Each item has `to`, `topic`, `note`, and `owner_of_decision`.
- `identifier_structure`: cited identifier rules (ORCID), with `citations`, `source_of_claim`, and
  a status.

`source.documentation` is a list of URL strings, or a list of mappings (`url`, optional `title`,
and a per-link `status` with its required siblings) when the links have different statuses (ORCID).

Top level:

- `human_verified_facts`: the exact list of facts the human verified. Nothing else may be `VERIFIED`.
- `known_limits`: reviewer findings the human chose not to fix yet. Each item has `id` (the review
  finding ID), `finding` (one line), and `state`.

## Crossref direct download

`datasets.crossref.source.direct_download` holds `sample_file_url`, `full_file_url`, and a
`*_status` for each. `fetch-crossref.sh` reads them offline and uses a URL only when it is non-null
and its status is `VERIFIED`. Otherwise it prints manual instructions and exits 3 without a network
call. No script uses a peer-to-peer client; the validator checks this.

## Status vocabulary

Any key named `status` or ending in `_status` takes one of these values. A key `<field>_status`
applies to `<field>` only; a plain `status` applies to every other fact in its block:

| Value | Meaning | Required siblings |
|---|---|---|
| `VERIFIED` | The human confirmed it. | `verified_by: human`, `verified_on: YYYY-MM-DD` |
| `UNVERIFIED` | Not confirmed. Nothing is guessed. | `verify_step` |
| `PENDING_DOWNLOAD` | Exists only after the human downloads; values stay `null`. | `verify_step` naming the `.provenance` field to copy |

Any field whose value is the literal `UNVERIFIED` also needs a `verify_step` in the same block.
Agents never set `verified_by`; what they observe goes into `agent_observations`.

## Configuration placeholders

`${SCHOLARCHAIN_RAW_BUCKET}`, `${SCHOLARCHAIN_SAMPLE_BUCKET}`, and `${SCHOLARCHAIN_DATASETS_DIR}` are
placeholders. Bucket names come from infra-engineer Terraform outputs through the configuration
contract owned by domain-engineer. The validator rejects any `s3://` URI that is neither a placeholder
nor the public source `s3://openalex`, and any 12-digit number (a possible AWS account ID). The
only exemption is the ORCID support article URL
(`https://support.orcid.org/hc/en-us/articles/360006897674-...`), whose article number has 12 digits.

## Filling in values after a download

Every fetch script writes `<file>.provenance` (key=value lines: `size_bytes`, `sha256`,
`retrieved_at_utc`, source URL or key, and source-specific digests such as `published_md5` or `etag`).
The human copies those values into the matching `PENDING_DOWNLOAD` block, changes its status to
`VERIFIED` with `verified_by: human` and `verified_on`, and re-runs the validator.
