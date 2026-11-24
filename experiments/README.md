# ScholarChain experiments

Owner: `experiment-engineer` (`experiments/**`, `load-tests/**`). Lifecycle stage L20.

This directory defines how a ScholarChain experiment is written down, approved, run, and recorded.
It covers the manifest format, the approval mechanism, the run-record contract, and the interface
that `scripts/run-experiment.sh` must implement. `infra-engineer` writes that script, under
`docs/agents.md` sections 2 and 6. Nothing in this directory calls AWS.

## 1. Layout

```text
experiments/
  README.md                                    this contract
  _contract/                                   reserved; never an experiment ID (IDs start with a-z)
    validate-experiment-manifest.sh            AWS-free validator (bash + jq)
    schema/experiment-manifest.v1.schema.json  normative manifest structure (JSON Schema 2020-12 subset)
    schema/experiment-run-record.v1.schema.json normative run-record structure
    lib/schema-subset.jq                       strict interpreter for that schema subset
    lib/manifest-rules.jq                      forbidden-literal scan and cross-field manifest rules
    lib/run-record-rules.jq                    cross-field run-record rules
    examples/query-load.pending.json           example manifest that passes static validation
    tests/run-tests.sh                         contract tests (called by scripts/check.sh)
    tests/make-fixtures.sh                     regenerates every fixture from the example
    tests/cases.tsv                            fixture, options, expected exit code, expected message
    tests/fixtures/                            passing and failing manifests, gate files, run records
  _eval/                                       reserved; the local evaluation runner (section 9)
    run.sh                                     runner for kind evaluation (Phase 16, human decision D1)
    lib/inputs.py                              input digests and expected-inputs.tsv verification
    lib/sanitize.py                            local-path tokens for captured output; raw scan
    tests/test-run.sh                          runner tests in throwaway repositories
  <experimentId>/
    manifest.json                              one approved manifest per experiment
    runs/<runId>/raw/                          write-once run output (hook-protected for agents)
    derived/                                   tables and plots, rebuilt by committed scripts from raw/
```

An experiment ID matches `^[a-z][a-z0-9-]{2,63}$`. A manifest whose content changes in any way,
apart from its `approval` block, is a new manifest and needs a new approval.

## 2. Manifest format, version 1

Format: one JSON object in `experiments/<experimentId>/manifest.json`. The spec allows YAML or
JSON. JSON was chosen because `jq` is already required by `scripts/` and no YAML parser is. The
schema is `schema/experiment-manifest.v1.schema.json`. The table below summarizes it; the schema
file is normative. Unknown fields are rejected at every level.

| Field | Meaning and rule |
|---|---|
| `schemaVersion` | Exactly `scholarchain-experiment-manifest-v1`. Any other value or a missing field: exit 11. |
| `experimentId` | Must equal the directory name. |
| `kind` | `elasticity`, `pipeline-baseline`, `pipeline-burst`, `embedding-backlog-drain`, `query-load`, `retrieval-comparison`, `failure-recovery`, `evaluation`, or `not-evaluated`. Selects the `workload` schema. `evaluation`: `suitePath`, `itemCount`, `judge`, optional `labelsPath`, and `answerPromptRef`, which is optional unless the judge is an `llm-judge` (Phase 16 decision D2). `not-evaluated` (Phase 16): a required evaluation recorded with no run; `evaluationGroup`, `reason`, `reasonEvidence[]` (`path`, `line`, `fact`), `missingData[]`, `inventory[]` (`path`, `sha256`, `description`). |
| `title`, `owner` | `owner` is exactly `experiment-engineer`. |
| `hypothesis` | `statement`, `nullHypothesis`, `successCriteria[]` (1 to 20). |
| `metrics[]` | `name` (unique), `unit` (`seconds`, `milliseconds`, `count`, `count-per-second`, `requests-per-second`, `percent`, `ratio`, `bytes`, `usd`, `tasks`, `capacity-units`, `records`, `tokens`), `source` (`cloudwatch`, `runner`, `load-generator`, `evaluator`, `pipeline-counters`), `statistics[]`, `description`. |
| `target` | `environment` (a directory under `infra/terraform/environments/`), and the names of the environment variables that supply the Region, account ID and profile: `regionFrom`, `accountIdFrom`, `awsProfileFrom`. Each must be `AWS_REGION`, `AWS_PROFILE` or `SCHOLARCHAIN_*`, and no such name (here or in any `workload.endpointFrom`) may contain `KEY`, `SECRET`, `TOKEN`, `PASSWORD`, `CREDENTIAL` or `SESSION`, in any case: `SCHOLARCHAIN_API_KEY` is refused (exit 12 from the schema; `lib/manifest-rules.jq` repeats the rule case-insensitively as exit 13). The Region is never written into a manifest. |
| `limits` | `emrMaxCapacityUnits`, `ecsMaxTasks`, `maxConcurrency`, `durationCapMinutes`, `requestBudget`, `modelCallBudget`, `tokenBudget`, `maxRetries` (integers; 0 means not used), `costBoundUsd`, `costEstimateUsd` (strings `"D.CC"`). All required. |
| `dataset` | `snapshot`, `datasetManifestPath`, `inputs[]` (`name`, `source`: `s3://${SCHOLARCHAIN_*_BUCKET}/...` or `repo:<path>`, optional `sha256`). |
| `code` | `commitSha` (40 hex, the code commit to measure), `loadGeneratorPaths[]` (repository paths). |
| `workload` | Kind-specific; see the `workload-*` definitions in the schema. |
| `outputs.rawResults` | `s3PrefixTemplate` and `localPathTemplate`. |
| `outputs.metrics` | `s3PrefixTemplate`, `localPathTemplate`, `cloudwatchNamespaces[]`, `periodSeconds`. |
| `outputs.derivedPath` | Exactly `experiments/<experimentId>/derived/`. |
| `approval` | `{"status": "pending"}` while drafting. Once approved: `status: "approved"`, `approver`, `approvedOn` (`YYYY-MM-DD`), `phase` (`phase-NN`), `manifestSha256`. |

Templates. S3 prefix templates are `s3://${SCHOLARCHAIN_<NAME>_BUCKET}/...` and end in `/`. The
runner substitutes the bucket variable from its environment, plus the runner tokens
`${EXPERIMENT_ID}`, `${RUN_ID}` and `${ENVIRONMENT}`. Each output prefix must contain `${RUN_ID}`,
and the raw and metric prefixes must differ. Local templates must start with
`experiments/<experimentId>/runs/${RUN_ID}/raw/`. Metrics are raw results too, so they live under
`raw/`.

Cross-field rules (exit 13), from `lib/manifest-rules.jq`:

- `costEstimateUsd` must not exceed `costBoundUsd`.
- query-load:
  - levels must be strictly increasing, with at least 4 levels;
  - the highest level must not exceed `maxConcurrency`;
  - levels x (warm-up + level duration) must fit within `durationCapMinutes`;
  - levels x `maxRequestsPerLevel` must not exceed `requestBudget`;
  - that request count x `modelCallsPerRequest` must not exceed `modelCallBudget`;
  - `ecsMaxTasks` must be at least 1.
- elasticity:
  - the load profile must rise above its first and last step, so it shows scale-out and scale-in;
  - profile plus cool-down must fit within the duration cap;
  - concurrency, request and model-call budgets apply as for query-load;
  - the capacity limit of the scale target must be at least 1.
- pipeline kinds:
  - requested EMR capacity must not exceed `emrMaxCapacityUnits`;
  - `maxWallMinutes` must not exceed the duration cap;
  - the number of run configurations must match the pipeline.
- embedding backlog: chunk count must fit `requestBudget`, chunk count x calls per chunk must fit
  `modelCallBudget`, and the drain timeout must fit the duration cap.
- retrieval comparison: the modes must include `graph-only`, `vectors-only` and `fused`, and the
  request and model-call budgets apply.
- failure-recovery: the recovery timeout must fit the duration cap.
- evaluation:
  - an `llm-judge` needs its own `promptRef`, different from `answerPromptRef` (law 3: evaluation
    data is not produced by the prompt under evaluation), and needs `answerPromptRef`;
  - a `deterministic` or `human-labels` judge evaluates no prompt output, so `answerPromptRef` may
    be omitted (Phase 16 decision D2);
  - non-LLM judges make 0 calls;
  - `human-labels` needs `labelsPath`.
- not-evaluated: every budget limit is 0 (`emrMaxCapacityUnits`, `ecsMaxTasks`, `requestBudget`,
  `modelCallBudget`, `tokenBudget`, `maxRetries`), `costBoundUsd` and `costEstimateUsd` are
  `"0.00"`, and inventory paths are unique. No runner executes this kind.
- A pending approval block holds only `status`.

Forbidden literals (exit 14), from `lib/manifest-rules.jq`. Every string value and every key is
scanned. The scan rejects:

- 12-digit numbers (account IDs). Pure 40- and 64-hex digests are exempt.
- ARNs.
- AWS Region codes.
- `s3://` URIs with a literal bucket.
- `http(s)://` and `ws(s)://` endpoints.
- Model IDs (`amazon.`, `anthropic.`, `gpt-`, `claude-` and similar).
- AWS access key IDs and private key headers.
- Credential assignments (`password=`, `secret:`, `api_key=` and similar).
- High-entropy mixed-case alphanumeric tokens of 32 or more characters.
- Email addresses.
- Any character outside printable ASCII.

## 3. Canonical form and checksum

- **Canonical file form.** The committed file must be byte-identical to `jq -S . manifest.json`:
  sorted keys, 2-space indent, LF line endings, and a final newline. Every number must be a plain
  non-negative integer literal (no `.`, exponent, sign or leading zero). Money is a `"D.CC"`
  string. A file in any other form is refused with exit 10. Print the canonical form with
  `validate-experiment-manifest.sh --canonical <file>`.
- **Canonical checksum.** This is the lowercase hex sha256 of the exact bytes printed by
  `jq -S -c 'del(.approval)' manifest.json`: one line, terminated by a single LF. The `approval`
  block is excluded so that it can carry the checksum.
  - With the canonical-form, integer-only and ASCII-only rules, jq 1.6 and jq 1.7 print identical
    bytes. Only jq 1.6 was exercised here.
  - Print the checksum with `validate-experiment-manifest.sh --checksum <file>`. It refuses to
    print one for a manifest that fails static validation.

## 4. Approval mechanism (recommended option: the phase human gate)

Option chosen: the human records the approval in the current phase's
`docs/agent-runs/phase-NN/human-gate.md`. That path is human-owned (`docs/agents.md` section 3) and
hook-protected against agent writes. A separate approvals file under `experiments/**` was rejected,
because `experiment-engineer` owns that path and could therefore write its own approval.

Flow:

1. `experiment-engineer` writes `experiments/<id>/manifest.json` with `"approval": {"status": "pending"}`.
   It passes `validate-experiment-manifest.sh` with exit 0.
2. The human reviews the manifest, runs `--checksum`, and adds exactly this line, on one line, to
   `docs/agent-runs/phase-NN/human-gate.md`.

   ```text
   EXPERIMENT-APPROVED experiment_id=<id> manifest_sha256=<64 hex> approver=<handle> approved_on=<YYYY-MM-DD> cost_bound_usd=<D.CC>
   ```

   The fields come in this order, separated by single spaces. `<handle>` matches
   `^[a-z][a-z0-9-]{1,31}$`. Use a role handle such as `human-architect`, not a personal name.

   Approval lines are anchored to the whole line. This grammar is shared with `PLAN-APPROVED` in
   `scripts/lib/deploy-common.sh`. It does not apply to revocations (see step 4). A gate line
   counts as an approval only if all of the following hold:

   - it starts with optional blanks (spaces or tabs) and at most one list marker, `- ` or `* `;
   - the rest of the line is the record, either bare or wrapped in exactly one pair of backticks;
   - only optional trailing blanks follow, plus a CR in a CRLF file;
   - nothing else is on the line.

   As a POSIX ERE, where `RECORD` is the record regex:
   ``^[[:blank:]]*([-*] )?(`RECORD`|RECORD)[[:blank:]]*\r?$``.
   These lines are therefore not approvals: ``- REJECTED, superseded: `EXPERIMENT-APPROVED ...` ``,
   `- not approved: EXPERIMENT-APPROVED ...`, ``> `EXPERIMENT-APPROVED ...` ``,
   ``- `EXPERIMENT-APPROVED ...` (draft)``, a line with one backtick or two pairs of backticks,
   `- - ...`, and `+ ...`.
3. The human, or the orchestrator on the human's explicit instruction, fills in the manifest's
   approval block:
   `{"status": "approved", "approver": <handle>, "approvedOn": <date>, "phase": "phase-NN", "manifestSha256": <checksum>}`.
   The human commits both files.
4. To withdraw an approval, the human adds `EXPERIMENT-REVOKED manifest_sha256=<64 hex>` to the
   gate. Revocation fails closed, and the rule is shared with `PLAN-REVOKED` in
   `scripts/lib/deploy-common.sh`.
   - Any line that contains the token `EXPERIMENT-REVOKED` and also contains
     `manifest_sha256=<this checksum>` revokes. The two may be in either order, inside backticks,
     quotes, prose or a list item, with any reason before or after them.
   - Both are word-bounded. The token must not be part of a longer `[A-Za-z0-9_-]` word.
     `manifest_sha256` must not follow a character in `[A-Za-z0-9_]`. The checksum must be
     followed by a non-hex character or the end of the line.
   - As POSIX EREs, both of which must match the same line:
     `(^|[^A-Za-z0-9_-])EXPERIMENT-REVOKED([^A-Za-z0-9_-]|$)` and
     `(^|[^A-Za-z0-9_])manifest_sha256=<sha>([^0-9A-Fa-f]|$)`.
   - A revocation wins over any approval for that checksum, wherever it appears in the file
     (exit 22). A line that names a different checksum, or a longer hex string, revokes nothing.

The runner must enforce all of the following by calling the validator with `--phase NN --check-repo`.
Each refusal has its own exit code:

| Refusal case | Validator exit |
|---|---|
| Manifest unreadable, not canonical, or not one JSON object | 10 |
| Unknown or missing `schemaVersion` | 11 |
| Hardcoded account ID, ARN, Region, bucket, endpoint, model ID, or secret-looking value | 14 |
| Structure violation | 12 |
| Over-limit workload, estimate above bound, path or prompt rule | 13 |
| Missing approval (`status` not `approved`, or the block is incomplete) | 20 |
| Checksum mismatch (`approval.manifestSha256` is not the canonical checksum) | 21 |
| No matching gate line; a revoked, ambiguous (two different lines for one checksum) or stale line; `approval.phase` not the current phase; approver or date not matching the gate | 22 |
| Limits above the approved bound (`limits.costBoundUsd` above the gate's `cost_bound_usd`) | 23 |
| `code.commitSha` differs from HEAD, as defined below, including any change under `experiments/_contract/**` after `code.commitSha` | 30 |
| Dirty tree (any tracked change or untracked file) | 31 |
| Manifest not at `experiments/<id>/manifest.json`, manifest or gate file not tracked, a referenced path missing at HEAD, or (kind `not-evaluated`) an inventory `sha256` that differs from the file's blob at HEAD | 32 |
| Usage error, missing tool, or internal error | 2 |

The commit rule. A manifest cannot name the commit that contains it, so "commit SHA equals HEAD" is
defined as follows. HEAD equals `code.commitSha`. Or HEAD is a descendant of `code.commitSha`, and
`git diff --no-renames --name-only <commitSha> HEAD` lists only paths under `experiments/`,
`docs/agent-runs/` or `releases/`, and none under `experiments/_contract/`. Any change to
production modules, `load-tests/`, `scripts/`, `infra/`, `prompts/` or build files between the
two commits is a refusal.

- `--no-renames` makes a code file renamed into an allowed path show up as a deletion of the
  code path, so it is refused.
- The approval binds the validator as well as the manifest. A change to `experiments/_contract/**`
  (validator, schemas, rules, tests) after `code.commitSha` is refused with exit 30 and the message
  "changes the experiment contract". New manifests, derived tables and other `experiments/**`
  content stay allowed. To run after a contract change, record a new `code.commitSha`, which
  changes the checksum and so needs a new approval.

## 5. Run record contract

The runner writes two records per run. Both are write-once and validated by
`validate-experiment-manifest.sh --run-record`. The schema is
`schema/experiment-run-record.v1.schema.json`.

- `raw/run-start.json` (`recordType: "start"`). The runner writes it after every precheck has
  passed, before any load or cloud action. It has no `endedAt`, `durationSeconds` or `exitStatus`.
  A run that dies without a final record therefore stays visible.
- `raw/run-record.json` (`recordType: "final"`). The runner writes it exactly once from an EXIT
  trap, whatever the outcome.

Required content:

- `runId`, `experimentId`, `kind`.
- `manifest.path`, `manifest.sha256` (the canonical checksum).
- `approval`: `phase`, `approver`, `approvedOn`, `gateFile`, `gateFileBlobSha` (the git blob SHA of
  the gate at HEAD), `approvedCostBoundUsd`.
- `code.commitSha`, `code.headSha`, `code.treeClean` (always `true`).
- `environment`, `region` (resolved from `target.regionFrom`), `account.id` (12 digits; allowed in
  the record, never in source), `account.alias` (from `iam list-account-aliases`, or `none`).
- `limitsApplied`: exactly the manifest's `limits`.
- `datasetSnapshot`.
- `startedAt`, `endedAt`: UTC ISO-8601 `YYYY-MM-DDTHH:MM:SSZ`. `durationSeconds` equals `endedAt`
  minus `startedAt`.
- `exitStatus`: `{code, outcome, reason}`, with `succeeded`=0, `failed`=1, `timed-out`=3,
  `aborted`=4.
- `outputs.rawResults` and `outputs.metrics`: the resolved `s3Prefix` and `localPath`. Both contain
  the run ID.
- `toolVersions`: `bash`, `jq`, `git`, `awsCli`, optional `terraform` and `loadGenerator`, and the
  sha256 of `scripts/run-experiment.sh` and of the validator.
- `clock`: `method` and `synchronized`, which must be `true` (law 1), plus optional `offsetMillis`.
- `failures[]`: `{at, step, message}`. Every run that does not succeed lists at least one failure.
  Failures are never removed.

Run ID. The ID is `<experimentId>.<startedAt as YYYYMMDDTHHMMSSZ>.<h12>`. `<h12>` is the first 12
hex characters of the sha256 of
`"scholarchain-experiment-run-v1\n<manifestSha256>\n<headSha>\n<startedAt>\n"`. The validator
recomputes it.

Immutability. Nothing under `runs/<runId>/raw/` is edited or deleted after it is written.

- For agents, `.claude/hooks/guard-ownership.sh` blocks writes to existing `experiments/*/raw/*`
  files.
- For the runner, the contract is:
  - create the run directory only when it does not exist;
  - write each file with `set -o noclobber`, then `chmod a-w`;
  - finish with `raw/SHA256SUMS` over every file in `raw/`;
  - upload to S3 create-only: refuse if any key exists under the run prefix, as
    `scripts/archive-evidence.sh` does.
- A rerun is a new run ID. Derived outputs go to `derived/`. The human commits each run's `raw/`
  before the next run, because the next run requires a clean tree.

## 6. Interface required from `scripts/run-experiment.sh` (for `infra-engineer`)

```text
bash scripts/run-experiment.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]
```

- The default is a dry run. It runs every precheck, prints the resolved run plan (limits, Region,
  account alias, resolved output prefixes, and the planned run ID format), creates nothing, and
  exits 0 when all prechecks pass.
- `--execute` performs the run.
- There are no options that raise or override a limit. The limits applied are exactly
  `manifest.limits`.
- Environment, by name only:
  - the variables named in `target.regionFrom`, `target.accountIdFrom` and
    `target.awsProfileFrom`;
  - every `SCHOLARCHAIN_*_BUCKET` named in an output or input template;
  - every `*From` variable in `workload`.
- Static credentials (`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`) are
  refused, as in `dc_only_profile_credentials`.

Steps, in order. Each step prints `::step:: [run-experiment] NAME`, then `::ok:: [run-experiment] NAME ...`
or `::fail:: [run-experiment] NAME code=<n> <reason>`:

1. `PRECHECK-TOOLS`: bash 4+, jq 1.6+, git, sha256sum, timeout, aws.
2. `VALIDATE-MANIFEST`: run
   `bash experiments/_contract/validate-experiment-manifest.sh --phase NN --check-repo experiments/<id>/manifest.json`.
   Any non-zero exit is a refusal. Print the validator's code in the `::fail::` line and pass the
   `ERROR` lines through.
3. `VERIFY-ENVIRONMENT` (read-only AWS calls with timeouts):
   - the `sts get-caller-identity` account equals `accountIdFrom`;
   - the resolved Region equals the environment's deployed Region (the Terraform output
     `core_environment.SCHOLARCHAIN_AWS_REGION`);
   - the clock is synchronized;
   - the deployed maxima do not exceed the manifest limits (ECS service autoscaling maximum versus
     `ecsMaxTasks`, EMR managed-scaling maximum versus `emrMaxCapacityUnits`). A deployed maximum
     above the limit is a refusal ("limits above the approved bound" at run time).
4. `RESOLVE-OUTPUTS`:
   - substitute the templates;
   - refuse if `experiments/<id>/runs/<runId>/` exists, or if any object exists under either
     resolved S3 prefix.
5. `RUN-START`: create the run directory and write `raw/run-start.json` and a byte copy of the
   manifest to `raw/manifest.json`. Validate the start record with `--run-record`. Print
   `run_id=<runId>`.
6. `EXECUTE`: the kind-specific driver, under `timeout` equal to `durationCapMinutes`. Enforce the
   request and model-call budgets. A breached budget stops the driver and is a failure.
7. `COLLECT-METRICS`: CloudWatch exports for `outputs.metrics.cloudwatchNamespaces`, from
   `startedAt` minus one period to `endedAt` plus one period, at `periodSeconds`. Write them under
   the metrics local path.
8. `RUN-RECORD`: write `raw/run-record.json` from the EXIT trap and validate it with `--run-record`.
9. `SEAL`: write `raw/SHA256SUMS`, make `raw/` read-only, and upload create-only to the S3
   prefixes.

The last line is always
`DONE status=PASSED|FAILED|REFUSED|TIMED-OUT|ABORTED run_id=<runId or none> exit=<n>`.

Exit codes:

| Exit | Meaning | Run directory and record |
|---|---|---|
| 0 | Dry run passed, or the run succeeded | Final record, outcome `succeeded` (execute only) |
| 1 | The run started and failed | Final record, outcome `failed` |
| 2 | Refused before `RUN-START`: any validator failure, environment mismatch, existing output, or usage error | None created; nothing to drop |
| 3 | Duration cap reached | Final record, outcome `timed-out` |
| 4 | Aborted by a signal (INT or TERM) | Final record, outcome `aborted` |

The runner never edits the manifest, the gate, or an existing raw file. It never retries a
non-idempotent action, and it never prints secrets.

`scripts/check.sh` should call these two commands (AWS-free):

```text
bash experiments/_contract/tests/run-tests.sh
for each experiments/*/manifest.json: bash experiments/_contract/validate-experiment-manifest.sh <file>
```

## 7. Tests

`bash experiments/_contract/tests/run-tests.sh` needs bash 4+, jq 1.6+, git, sha256sum, cmp, diff
and mktemp. It checks the following:

- the fixtures are reproducible from `make-fixtures.sh`;
- every case in `tests/cases.tsv` returns its exact exit code and message, and CRLF copies of
  the gate fixtures (derived at test time, because `.gitattributes` stores `*.md` as LF) behave
  like the LF originals;
- the manifest and run-record schemas share identical `limits` and `kind` definitions;
- every example validates;
- stages 30 to 32 and `--phase`, in throwaway git repositories under `mktemp -d`, including the
  not-evaluated inventory pins;
- the validator wrote nothing.

`bash experiments/_eval/tests/test-run.sh` tests the local evaluation runner (section 9), and each
evaluation experiment has `experiments/<id>/tools/test-tools.sh`.

## 8. Known limits of this contract

- The schema interpreter supports only the keywords listed in `lib/schema-subset.jq`. It fails
  closed (internal error, exit 2) on any other keyword.
- The forbidden-literal scan is pattern-based. It can reject legitimate prose that contains, for
  example, `secret:`. That is intended (fail closed). It cannot prove that no secret is present.
- Kind drivers (the load generators under `load-tests/**`) and the pipeline kinds' use of
  `scripts/run-bounded-pipeline.sh` are not defined here. Under `docs/agents.md` section 6, only
  `deploy-engineer` may run that script. The runner must invoke the pipeline itself, or the
  executor table must be amended.
- The `not-evaluated` kind is shared with the run-record schema's `kind` enum (the two enums must
  stay identical), but a run record of that kind is refused (exit 13): such a manifest has no run.

## 9. Local evaluation runner (`experiments/_eval/run.sh`, Phase 16)

Human decision D1: evaluations run through an experiment-owned runner that runs the manifest
validator first and writes raw output write-once with `SHA256SUMS` and UTC times, with no change to
`scripts/run-experiment.sh`. It runs only kind `evaluation`, is AWS-free, and runs from WSL Ubuntu
(Git for Windows reports long raw paths as deleted without `core.longpaths`, which the clean-tree
check refuses).

```text
bash experiments/_eval/run.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]
```

- The default is a dry run. Every precheck runs, the plan is printed, and nothing is created.
- Steps, in order, each printing `::step::` and `::ok::` or `::fail:: ... code=<n>`:
  - `PRECHECK-TOOLS`.
  - `KIND`: `not-evaluated` is refused.
  - `VALIDATE-MANIFEST`: `--phase NN --check-repo`. Any non-zero exit is a refusal, with the
    validator's code.
  - `LIMITS`: every budget 0 and cost `0.00`; the timeout is `durationCapMinutes`.
  - `BIND-TOOLS`: nothing under `experiments/_eval/**` or `experiments/<id>/**` may differ from
    `code.commitSha`, except `manifest.json`, `runs/**` and `derived/**`. The validator's commit
    rule allows `experiments/**` drift, so the runner binds the tools itself, and
    `experiments/<id>/tools/driver.sh` must be listed in `code.loadGeneratorPaths`.
  - `CLOCK`: `timedatectl` NTPSynchronized=yes (law 1).
  - `VERIFY-INPUTS`: every `repo:` dataset input with a `sha256` equals its blob at HEAD, and every
    row of `experiments/<id>/expected-inputs.tsv` equals its pin.
  - `RESOLVE-OUTPUTS`: the run ID follows section 5. An existing run directory is refused.
  - `RUN-START`, `EXECUTE`, `RUN-RECORD` and `SEAL`, as in section 6.
- Exit codes are those of section 6: 0, 1, 2 (refused, nothing created), 3 and 4.
- `expected-inputs.tsv` has the columns `name root path type sha256 note`.
  - `root` is `runs` (`SCHOLARCHAIN_LOCAL_RUNS_ROOT`), `evidence` (`SCHOLARCHAIN_EVIDENCE_ROOT`),
    `repo`, or `datasets` (`<repo>/datasets/downloads`).
  - `type` is `file`, `tree` (the `sc_collect_tree` digest of `scripts/lib/pipeline-common.sh`), or
    `tree-sha256sum` (the sha256 of `find . -type f | LC_ALL=C sort | xargs sha256sum`).
  - `raw/inputs.tsv` records each verified input by root token and relative path, never an absolute
    path.
- The driver contract. `bash experiments/<id>/tools/driver.sh` runs from the repository root with:
  - `EVAL_REPO`, `EVAL_RAW`, `EVAL_RESULTS` (`raw/results/`, the only writable place), and
    `EVAL_SCRATCH` (outside the repository, removed at the end);
  - `EVAL_RUN_ID`, `EVAL_EXPERIMENT_ID`, `EVAL_MANIFEST`, `EVAL_COMMIT` (`code.commitSha`),
    `EVAL_HEAD`, `EVAL_STARTED_AT`, `EVAL_INPUTS`, `EVAL_LIB`;
  - `EVAL_FAILURES` (`raw/results/driver-failures.tsv`, lines `at<TAB>step<TAB>message`, merged into
    the final record).
  - AWS is disabled: the AWS profile and key variables are unset, `AWS_CONFIG_FILE` and
    `AWS_SHARED_CREDENTIALS_FILE` are `/dev/null`, and an `aws` shim fails and is recorded as a
    failure.
- Raw output.
  - `raw/run-start.json` and `raw/run-record.json` (`schemaVersion`
    `scholarchain-eval-run-record-v1`) hold the run ID, manifest path and checksum, the approval with
    the gate blob SHA, `code.commitSha` and HEAD, `limitsApplied`, the dataset snapshot, the UTC
    `startedAt` and `endedAt`, `durationSeconds`, `exitStatus`, the inputs digest, tool versions
    (including the sha256 of the runner, validator and driver), the clock, `failures[]`, and
    `seal.readOnlyEnforced`.
  - These records are not the cloud run record of section 5: they have no Region, account, or S3
    output.
  - Also written: `raw/manifest.json`, `raw/inputs.tsv`, `raw/driver-stdout.txt` and
    `raw/driver-stderr.txt` (local roots replaced by tokens), `raw/results/**`, and
    `raw/SHA256SUMS`.
  - A raw file that holds a local absolute path fails the run. It is kept as written.
  - On WSL `/mnt/c` without the drvfs `metadata` option, `chmod` is ignored, so the record says
    whether read-only was enforced. Immutability then rests on the hooks and the commit.
- Commit order for a run (stages 30 to 32 and contract drift):
  1. Commit the tools, the contract change and `expected-inputs.tsv` (C1).
  2. Commit the manifests with `code.commitSha` = C1 (C2, `experiments/**` only).
  3. The human records the gate lines and approval blocks (C3: `docs/agent-runs/**` and
     `experiments/**`).
  4. Run with a clean tree, and commit each run's `raw/` before the next run.
  5. Any later change to `experiments/_contract/**`, `experiments/_eval/**` or an experiment's tools
     needs a new `code.commitSha` and a new approval.
