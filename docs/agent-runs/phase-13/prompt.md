# Phase 13: prompts

The human's prompts to the orchestrator for Phase 13, verbatim and in order. The orchestrator assembled this file on the human's explicit instruction ("Follow the standing evidence process") and changed nothing inside the prompts.

---

## Prompt 1: start Phase 13 (verbatim, as received)

Start Phase 13 of ScholarChain under the standing gated process. This phase finalizes the reproducible build, deployment, and experiment automation under scripts/.

Two blocked items from the Phase 12 gate need to be resolved first.

1. Use the service-engineer agent to add the HTTP server entry point for ApiApplication, the loader entry points for DynamoDbManifestLoader, NeptuneManifestLoader and ServingRowLoader, and package the deployment HOCON named by SCHOLARCHAIN_CONFIG_FILE into the image. Once these exist, api_service_enabled can be turned on and the api and loader commands in the Terraform task definitions can be filled in.

2. Use the experiment-engineer agent to define an experiment manifest format under experiments/**, then write scripts/run-experiment.sh or an equivalent manifest driven command, that executes only approved experiment manifests and records commit SHA, resource limits, start and end times, Region, and metric locations.

Then use the infra-engineer agent to finalize and validate the rest of the required automation.

check.sh, package.sh, plan.sh, deploy.sh, rollback.sh, smoke-test.sh, and archive-evidence.sh already exist from Phase 12. Review and finish them against these requirements rather than rewriting from scratch.

- scripts/check.sh validates agent constitution files and JSON configuration, runs hook syntax checks, scalafmt check, sbt Test/compile, sbt test, contract validation, schema validation, shell syntax checks, terraform fmt and validate, and exits nonzero on any failed gate.
- scripts/package.sh builds the Hadoop and Spark artifacts and the required service images, and records checksums and image tags derived from the Git commit SHA.
- scripts/plan.sh runs terraform plan for the selected environment, records the plan file, plan checksum, commit SHA, target account and Region, and a summary of add, change, destroy, IAM, and stateful resource actions. It never applies automatically.
- scripts/deploy.sh refuses a dirty tree, requires an explicitly approved plan checksum or the documented human approval mechanism, applies or invokes the approved deployment path exactly as documented, and records deployed image digests and revisions.
- scripts/smoke-test.sh checks health and readiness, runs a bounded researcher query, fetches evidence for at least one returned claim, and verifies idempotency and one expected error path.
- scripts/run-bounded-pipeline.sh runs or submits the approved bounded Hadoop and Spark pipeline, and records dataset snapshot, run IDs, configuration, and output locations. This one already exists unchanged since before Phase 12, confirm it still fits.
- scripts/archive-evidence.sh gathers test reports, plan checksum, image digests, run manifests, selected CloudWatch metric exports, experiment outputs, and release metadata into a versioned evidence directory or approved S3 prefix.
- scripts/cleanup.sh lists resources targeted for removal, requires the documented human confirmation for destructive actions, and preserves required state, logs, or final reports per the cleanup policy. This also already exists from Phase 11 and 12, confirm it still fits.

Automation requirements for all of them: bash strict mode, no secrets in source control or command output, timeouts on cloud operations, retry only safe idempotent actions, greppable step markers, explicit exit codes, and the commands must work from a clean checkout after documented prerequisites are installed. Optional GitHub Actions may call these scripts, but the scripts remain the authoritative interface.

Do not run anything that touches AWS for real. Agents should prepare and validate everything that does not require live AWS access, and stop at anything that does, for the human to run.

Follow the standing evidence process: docs/agent-runs/phase-13/ with prompt.md, agent-report.md, test-report.md, review-report.md, repair-NN.md as needed, human-gate.md, commit.txt. One independent code reviewer pass, read only, then a repair loop for critical and major findings only. Stop and ask the human whenever a decision is needed.
