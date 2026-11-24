# ScholarChain operational scripts

Owner: `infra-engineer` (`scripts/**`). The scripts are the authoritative interface for build,
plan, deployment, bounded pipeline runs, experiments, evidence archiving, and cleanup. Who may run
each one is fixed in `docs/agents.md` section 6 and enforced by `.claude/hooks/guard-dangerous.sh`
and `.claude/settings.json`. No executor edits a script; a broken script goes back to
`infra-engineer`.

## Prerequisites (from a clean checkout)

Run every script in **Linux or WSL 2 (Ubuntu 22.04 or later)**. Git Bash on Windows is not
supported: it has no `jq`, and its path handling differs.

| Tool | Version | Needed by |
|---|---|---|
| bash | 4.4 or later (5.1 tested) | all |
| git, GNU coreutils (`sha256sum`, `timeout`, `date -d`), `find`, `tar` | distribution packages | all |
| jq | 1.6 or later (1.6 tested) | all |
| terraform | 1.17.x (1.17.2 tested); provider hashicorp/aws pinned to 6.73.0 by the lock files | check, plan, deploy, cleanup |
| AWS CLI | v2 (`aws --version` is recorded in run records) | everything that touches AWS |
| sbt and a JDK | as pinned by `project/build.properties` and `build.sbt` | check (definition of done), package |
| docker | 24 or later | package (image) |
| curl | 7.55 or later (`-H @file`) | smoke-test |
| shellcheck | 0.8 or later (0.8.0 tested), optional | check |
| tfsec | 1.28.x (1.28.14 tested), optional | check |
| chronyc or systemd-timesyncd (`timedatectl`) | a synchronized clock | run-experiment |

Credentials: only a named `AWS_PROFILE` (SSO or an assumed role). Every script that touches AWS
refuses `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, and `AWS_SESSION_TOKEN` in the environment.
`SCHOLARCHAIN_EXPECTED_ACCOUNT_ID` names the 12-digit account (never committed), and
`SCHOLARCHAIN_EVIDENCE_ROOT` is an absolute directory outside the repository.

## Conventions (every script)

- `set -euo pipefail`, no interactive prompt (except the typed confirmation of the human-only
  `cleanup.sh`), every AWS and Terraform call under `timeout`.
- Greppable markers: `::step:: [<script>] NAME`, `::ok:: [<script>] NAME`, `::fail:: [<script>] ...`
  (and `==> [<script>] STEP` in the pipeline runners). The last line is `DONE status=...`.
- Exit codes: 0 success; 1 a step failed; 2 refusal or usage error (nothing changed); script
  specific codes are listed in each header (`bash scripts/<script>.sh --help` prints it).
- Dry run by default wherever a script can change something; `--execute` plus a human-approved
  checksum performs it.
- Retries only for idempotent actions: `start-execution` with the same name and input, and the
  read-only polls. Nothing that creates or deletes is retried blindly.
- No secret in source, arguments, output, or evidence. The API key is read only by
  `smoke-test.sh`, at run time, into a mode-600 temporary header file.

## Scripts

| Script | Purpose | Executors |
|---|---|---|
| `check.sh` | AWS-free gates: constitution, JSON config and schemas, hook syntax, shell syntax and ShellCheck, the `scripts/tests` regression suite, experiment contract and manifests, Terraform fmt and validate, tfsec, `sbt check` | infra, deploy, test, documentation engineers |
| `package.sh` | Hadoop, entity-resolution, and Spark JARs (`sbt packageJobs`) with sha256 and Git-SHA keys; the services image tagged by the full SHA; create-only ECR push | deploy-engineer, infra-engineer |
| `plan.sh` | Saved Terraform plan, checksum, summary (add, change, destroy, IAM, stateful), caller account and Region, the `PLAN-APPROVED` line for the gate. Never applies. | infra-engineer (and the human) |
| `deploy.sh` | Applies exactly the approved saved plan after the gate checks, verifies images and revisions, writes `deployed.json` | deploy-engineer |
| `smoke-test.sh` | Read-only checks of every tier; API health, readiness, auth error, bad request, bounded query, evidence fetch, idempotent replay | deploy-engineer, incident-responder |
| `rollback.sh` | Rolls the api service back to an earlier registered task definition | deploy-engineer (in a deployment), incident-responder |
| `run-bounded-pipeline.sh` | Bounded Hadoop or Spark run on an existing EMR cluster; `--pipeline load` runs the loaders through the `serving-load` state machine | deploy-engineer |
| `run-local-pipeline.sh` | Earlier-phase local bounded Hadoop pipeline run (LocalJobRunner) in WSL Ubuntu, documented in its header | hadoop-engineer, infra-engineer, experiment-engineer |
| `wsl-sync.sh` | Mirrors the Windows checkout into a Linux folder in WSL for Hadoop runtime tests, documented in its header | hadoop-engineer, infra-engineer, spark-engineer, test-engineer |
| `run-experiment.sh` | Runs one approved experiment manifest (contract: `experiments/README.md` sections 4 to 6) | experiment-engineer |
| `archive-evidence.sh` | Gathers plan, package, deployment, smoke, pipeline, experiment, test, release, and CloudWatch evidence into one versioned directory; seals and optionally uploads it create-only | deploy-engineer, experiment-engineer |
| `run-embedding-ingestion.sh` | Phase 8 bounded Titan embedding ingestion and live retrieval smoke (creates the S3 Vectors and RunLedger resources when absent), documented in its header | the human only |
| `cleanup.sh` | Phase 8 resource cleanup, and (`--terraform-env`) destroy of an ephemeral environment through a checksummed destroy plan | the human only |

## Order of a deployment (course)

1. `bash scripts/check.sh` (all gates pass; `sbt check` passed on this commit).
2. `bash scripts/package.sh course --artifacts jobs` (JAR checksums), and after the first apply
   `bash scripts/package.sh course --outputs <outputs.json> --execute` (image push).
3. `bash scripts/plan.sh course --backend-config <file outside the repo>`; the human reviews the
   full plan text and summary, then commits the `PLAN-APPROVED ...` line from `approval.txt` into
   `docs/agent-runs/phase-NN/human-gate.md`.
4. `bash scripts/deploy.sh course --plan-dir <plan evidence> --approved-plan-sha256 <hex>
   --human-gate docs/agent-runs/phase-NN/human-gate.md --backend-config <file>`.
   HEAD may be the planned commit or a descendant that changes only `docs/agent-runs/` or
   `releases/` (the gate commit itself). A rename counts as both its old and its new path, so a
   code file moved into `docs/agent-runs/` is still drift.
5. `bash scripts/smoke-test.sh course --outputs <deploy evidence>/outputs.json`
   (set `SCHOLARCHAIN_SMOKE_SECRET_PROFILE` to a profile allowed to read the API key; the
   deployer role is denied secret reads).
6. Pipeline: `run-bounded-pipeline.sh --pipeline hadoop`, then `--pipeline spark`, then
   `--pipeline load` with the Spark run's `serving-load.input.json` values
   (`infra/runs/*.example.conf`).
7. `bash scripts/archive-evidence.sh --gather --env course --label <release-id> --plan-dir ...
   --package-dir ... --deploy-dir ... --smoke-dir ... --pipeline-evidence ... --test-reports
   --release-dir releases/<release-id> [--metrics-from ... --metrics-to ...]`.
8. Teardown (human only): `cleanup_mode = true` through plan and deploy, then
   `cleanup.sh --terraform-env course` (dry run, then `--execute` with
   `--preserved-evidence-archive <archive from step 7>`).

## Gate record lines

`deploy.sh` (through `dc_plan_approval` in `lib/deploy-common.sh`) and the experiment validator
read approvals and revocations from the phase `human-gate.md` committed at HEAD.

**Approvals are strict.** A line is an approval only if the whole line is optional blanks (space
or tab), at most one list marker (`- ` or `* `), the record either bare or wrapped in exactly one
pair of backticks, optional trailing blanks, and an optional CR. As an extended regular
expression (lines read with `read -r`, so the CR is kept and matched literally):

```text
^[[:blank:]]*([-*] )?(`RECORD`|RECORD)[[:blank:]]*\r?$
```

`RECORD` is one of:

```text
PLAN-APPROVED environment=<env> plan_sha256=<64 hex> git_sha=<40 hex> approver=<handle> approved_on=<YYYY-MM-DD>
EXPERIMENT-APPROVED experiment_id=<id> manifest_sha256=<64 hex> approver=<handle> approved_on=<YYYY-MM-DD> cost_bound_usd=<D.CC>
```

A line with anything else on it, such as ``- REJECTED: `PLAN-APPROVED ...` `` or a trailing
comment, approves nothing. Paste the line from `approval.txt` on its own line, for example
``- `PLAN-APPROVED environment=course ...` ``.

**Revocations are loose (they fail closed).** Any line that contains the token `PLAN-REVOKED`
and the field `plan_sha256=<that sha>` revokes that plan, whatever else is on the line
(backticks, markers, prose). Both are matched as whole words: a longer token or a longer hex
string does not match, and a revocation naming another checksum does not revoke. A revocation
always overrides an approval. `EXPERIMENT-REVOKED` with `manifest_sha256=<sha>` works the same
way in the experiment validator.

```text
token: (^|[^A-Za-z0-9_-])PLAN-REVOKED([^A-Za-z0-9_-]|$)
field: (^|[^A-Za-z0-9_])plan_sha256=<sha>([^0-9A-Fa-f]|$)
```

## Experiments

`bash scripts/run-experiment.sh --manifest experiments/<id>/manifest.json --phase NN [--execute]`.
Pipeline kinds (`pipeline-baseline`, `pipeline-burst`) are refused by human decision (Phase 13):
they run through `/run-pipeline` and `run-bounded-pipeline.sh`, and `experiment-engineer` collects
the metrics from that run's ledger. Every other kind dispatches to
`load-tests/drivers/<kind>.sh` (interface in the script header), which `experiment-engineer` owns;
until a driver exists at HEAD, its kind is refused before anything is created. The driver's live
counters file (`SC_EXP_COUNTERS_FILE`) is outside `raw/`, in a directory that belongs to the
driver alone (`<runner work dir>/driver/`, mode 700). The driver may create, replace, and delete
its own temporaries there; the runner's state, such as `failures.jsonl`, is one level up and out
of reach. The runner copies the counters to `raw/counters.json` once, after the driver exits, and
a missing, malformed, or incomplete counters file fails the run. If the copy was tried and failed
(for example because the driver wrote `raw/counters.json` itself), the run record says so once;
the "ended before the post-driver copy" failure is recorded only for a run that really ended
before the copy (an abort). A `target.awsProfileFrom` variable whose name contains KEY, SECRET,
TOKEN, PASSWORD, CREDENTIAL, or SESSION is refused before its value is read, and the profile value
is never printed. These runner decisions live in `lib/experiment-common.sh`.

### EMR capacity timeline (Experiment B, WO-15-EB-3)

A run configuration with `CAPACITY_TIMELINE=1` makes `run-bounded-pipeline.sh` write read-only
EMR capacity records into `<attempt>/capacity/` (keys, bounds, and file names: "EMR capacity
timeline" in `lib/pipeline-common.sh`). Without the key nothing changes. **Sensitive content:**
`capacity/list-instances.*.json` is raw `emr list-instances` output and holds each instance's
`PrivateIpAddress`, `PrivateDnsName`, `PublicIpAddress`, and `PublicDnsName`, as well as
`Ec2InstanceId`, EBS `VolumeId`s, and `Status.StateChangeReason.Message`. Any import of `capacity/`
into the repository must redact the addresses and names. `capacity/errors.txt` is redacted when
written (account IDs, role and session names, IPv4 addresses, and host names). The instance-group
snapshots and the managed scaling policy hold no address. The instance bound counts the primary
node: the requested instances and `MaximumCapacityUnits + 1` must both be `<= EMR_MAX_INSTANCES`.

## Regression tests

`bash scripts/tests/run-tests.sh` (also the `SCRIPTS-TESTS` gate of `check.sh`) tests the
`scripts/**` helpers without AWS: the approval grammar and the revocation rule of
`dc_plan_approval` (including CRLF), the `--no-renames` drift check in a throwaway repository with
`diff.renames=true`, `dc_sensitive_name`, the counters checks, and the experiment-runner helpers in
`lib/experiment-common.sh`. It also checks, by reading `run-experiment.sh` as text, that the
runner calls those helpers in the order that matters. It copies the libraries into throwaway git
repositories under `mktemp -d`, ignores the user's git configuration, executes no script under
`scripts/`, and removes its temporary directories. It needs only bash 4+, git, jq 1.6+, and GNU
coreutils. What it cannot cover without AWS, or without running `run-experiment.sh` (only
`experiment-engineer` may): the AWS calls themselves, the real AWS CLI stderr text, and the trap
sequence of a live run end to end.
