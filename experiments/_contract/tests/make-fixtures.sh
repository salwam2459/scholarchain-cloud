#!/usr/bin/env bash
# make-fixtures.sh - regenerate every validator test fixture from the committed example manifest.
# Owner: experiment-engineer (experiments/**). AWS-free, deterministic.
#
# USAGE: bash experiments/_contract/tests/make-fixtures.sh <output dir>
# run-tests.sh calls this into a temporary directory and requires the result to be byte-identical
# to experiments/_contract/tests/fixtures/, so the committed fixtures are reproducible.
# Every value here is synthetic: account 000000000000, bucket example-artifacts-bucket, approver
# human-architect. The secret-looking strings are fake test inputs for the forbidden-literal scan.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONTRACT="$(cd "$HERE/.." && pwd)"
BASE="$CONTRACT/examples/query-load.pending.json"
out="${1:?usage: make-fixtures.sh <output dir>}"
mkdir -p -- "$out"

# put <name> <jq filter>: canonical fixture derived from the base example.
put() { jq -S "$2" "$BASE" > "$out/$1"; }
# approve <in> <out> <approver> <date> <phase>: fills the approval block with the canonical checksum.
approve() {
  local sha
  sha="$(jq -S -c 'del(.approval)' "$out/$1" | sha256sum | cut -c1-64)"
  jq -S --arg s "$sha" --arg a "$3" --arg d "$4" --arg p "$5" \
    '.approval = {status: "approved", approver: $a, approvedOn: $d, phase: $p, manifestSha256: $s}' "$out/$1" > "$out/$2"
}
sha_of() { jq -S -c 'del(.approval)' "$out/$1" | sha256sum | cut -c1-64; }

# ------------------------------------------------------------------ passing manifests
put ok-pending.json '.'
approve ok-pending.json ok-approved.json human-architect 2026-11-14 phase-15
put ok-retrieval-comparison.json '
  .experimentId = "example-retrieval-modes" | .kind = "retrieval-comparison"
  | .title = "Example: graph-only, vectors-only and fused retrieval on one query set"
  | .limits.modelCallBudget = 600 | .limits.tokenBudget = 600000 | .limits.requestBudget = 600
  | .workload = {endpointFrom: "SCHOLARCHAIN_API_BASE_URL", querySetPath: "load-tests/query-sets/retrieval-v1.jsonl",
                 querySetSize: 200, modes: ["graph-only", "vectors-only", "fused"], topK: 10, modelCallsPerQuery: 1}
  | .outputs.rawResults.localPathTemplate = "experiments/example-retrieval-modes/runs/${RUN_ID}/raw/"
  | .outputs.metrics.localPathTemplate = "experiments/example-retrieval-modes/runs/${RUN_ID}/raw/metrics/"
  | .outputs.derivedPath = "experiments/example-retrieval-modes/derived/"'
put ok-evaluation.json '
  .experimentId = "example-groundedness" | .kind = "evaluation"
  | .title = "Example: groundedness of synthesized answers, judged by a separate prompt"
  | .limits.modelCallBudget = 500 | .limits.tokenBudget = 1000000
  | .workload = {suitePath: "load-tests/eval/groundedness-v1.jsonl", itemCount: 250,
                 answerPromptRef: "prompts/answer-synthesis-prompt-v1.txt",
                 judge: {kind: "llm-judge", promptRef: "prompts/groundedness-judge-prompt-v1.txt", callsPerItem: 2}}
  | .outputs.rawResults.localPathTemplate = "experiments/example-groundedness/runs/${RUN_ID}/raw/"
  | .outputs.metrics.localPathTemplate = "experiments/example-groundedness/runs/${RUN_ID}/raw/metrics/"
  | .outputs.derivedPath = "experiments/example-groundedness/derived/"'
# Phase 16 decision D2: a deterministic judge evaluates no prompt output, so answerPromptRef is omitted.
put ok-evaluation-deterministic.json '
  .experimentId = "example-gold-metrics" | .kind = "evaluation"
  | .title = "Example: deterministic metrics against human labels, no prompt under evaluation"
  | .limits.modelCallBudget = 0 | .limits.tokenBudget = 0
  | .workload = {suitePath: "load-tests/eval/gold-labels-v1.csv", itemCount: 220,
                 labelsPath: "load-tests/eval/gold-labels-v1.csv",
                 judge: {kind: "human-labels", callsPerItem: 0}}
  | .outputs.rawResults.localPathTemplate = "experiments/example-gold-metrics/runs/${RUN_ID}/raw/"
  | .outputs.metrics.localPathTemplate = "experiments/example-gold-metrics/runs/${RUN_ID}/raw/metrics/"
  | .outputs.derivedPath = "experiments/example-gold-metrics/derived/"'
# Phase 16: a required evaluation recorded as not evaluated, with no run and every budget 0.
put ok-not-evaluated.json '
  .experimentId = "example-not-evaluated" | .kind = "not-evaluated"
  | .title = "Example: an evaluation group recorded as not evaluated, with the reason and the inventory"
  | .limits = (.limits | .ecsMaxTasks = 0 | .emrMaxCapacityUnits = 0 | .requestBudget = 0 | .modelCallBudget = 0
               | .tokenBudget = 0 | .maxRetries = 0 | .costBoundUsd = "0.00" | .costEstimateUsd = "0.00")
  | .metrics = [{name: "recallAtK", unit: "ratio", source: "evaluator", statistics: ["value"],
                 description: "Would be recall at K per retrieval mode; not measured."}]
  | .code.loadGeneratorPaths = []
  | .outputs.metrics.cloudwatchNamespaces = []
  | .workload = {evaluationGroup: "example group",
                 reason: "The serving path was never enabled, so no answer exists to evaluate.",
                 reasonEvidence: [{path: "datasets/dataset-manifest.yaml", line: 1, fact: "example fact at that line"}],
                 missingData: ["no retrieved results", "no relevance labels for graph-only results"],
                 inventory: [{path: "load-tests/query-sets/researcher-queries-v1.jsonl",
                              sha256: "93c7d1e4f2d5ac33c1a7c0e2a9a3a2c0f8b7b2ad8e3f3ad06f2c3e2c5c1e1f00",
                              description: "versioned query set (example)"}]}
  | .outputs.rawResults.localPathTemplate = "experiments/example-not-evaluated/runs/${RUN_ID}/raw/"
  | .outputs.metrics.localPathTemplate = "experiments/example-not-evaluated/runs/${RUN_ID}/raw/metrics/"
  | .outputs.derivedPath = "experiments/example-not-evaluated/derived/"'

# ------------------------------------------------------------------ stage 10: parse and canonical form
jq --indent 4 . "$BASE" > "$out/f10-not-canonical.json"
sed 's/"durationPerLevelSeconds": 300,/"durationPerLevelSeconds": 300.0,/' "$BASE" > "$out/f10-float-literal.json"
{ cat "$BASE"; cat "$BASE"; } > "$out/f10-two-documents.json"

# ------------------------------------------------------------------ stage 11: schema version
put f11-bad-schema-version.json '.schemaVersion = "scholarchain-experiment-manifest-v2"'
put f11-missing-schema-version.json 'del(.schemaVersion)'

# ------------------------------------------------------------------ stage 14: forbidden literals
put f14-account-id.json '.title = "Query load in account 123456789012"'
put f14-arn.json '.hypothesis.statement = "Scale the service arn:aws:ecs:region:acct:service/x"'
put f14-access-key-id.json '.hypothesis.statement = "use key AKIAEXAMPLEFAKE00000 for the run"'
put f14-credential-assignment.json '.hypothesis.nullHypothesis = "connect with password=not-a-real-one"'
put f14-high-entropy-token.json '.title = "token Zx9Qw3Er5Ty7Ui1Op2As4Df6Gh8Jk0LzXc"'
put f14-region.json '.title = "Query load in us-east-1"'
put f14-literal-bucket.json '.outputs.rawResults.s3PrefixTemplate = "s3://example-artifacts-bucket/experiments/${RUN_ID}/raw/"'
put f14-endpoint-url.json '.metrics[0].description = "latency measured against https://api.example.invalid/v1"'
put f14-model-id.json '.metrics[0].description = "LLM latency of amazon.titan-embed-text-v2:0 calls"'
put f14-email.json '.title = "contact someone@example.invalid"'
put f14-non-ascii.json '.title = "Query load \u2014 four levels"'

# ------------------------------------------------------------------ stage 12: structure
put f12-unknown-field.json '.notes = "free text is not part of the format"'
put f12-bad-kind.json '.kind = "chaos-monkey"'
put f12-wrong-type.json '.limits.maxConcurrency = "50"'
put f12-missing-limit.json 'del(.limits.costBoundUsd)'
put f12-bad-usd.json '.limits.costBoundUsd = "2"'
put f12-workload-mismatch.json 'del(.workload.concurrencyLevels)'
put f12-path-without-run-id.json '.outputs.rawResults.localPathTemplate = "experiments/example-query-load/runs/latest/raw/"'
put f12-short-commit-sha.json '.code.commitSha = "f7f9a33"'
put f12-env-var-not-allowed.json '.target.regionFrom = "HOME"'
put f12-too-few-levels.json '.workload.concurrencyLevels = [1, 10]'
# Secret-named environment variables (review finding: awsProfileFrom = SCHOLARCHAIN_API_KEY).
put f12-env-var-secret-key.json '.target.awsProfileFrom = "SCHOLARCHAIN_API_KEY"'
put f12-env-var-secret-session.json '.workload.endpointFrom = "SCHOLARCHAIN_SESSION_ENDPOINT"'
put f12-env-var-secret-password.json '.target.accountIdFrom = "SCHOLARCHAIN_DB_PASSWORD"'
put f12-env-var-secret-mixed-case.json '.target.regionFrom = "SCHOLARCHAIN_Api_Token"'

# ------------------------------------------------------------------ stage 13: cross-field rules
put f13-over-concurrency.json '.workload.concurrencyLevels = [1, 10, 50, 100]'
put f13-estimate-above-bound.json '.limits.costEstimateUsd = "3.00"'
put f13-over-duration.json '.limits.durationCapMinutes = 10'
put f13-over-request-budget.json '.limits.requestBudget = 1000'
put f13-over-model-calls.json '.workload.modelCallsPerRequest = 1'
put f13-levels-not-increasing.json '.workload.concurrencyLevels = [10, 1, 25, 50]'
put f13-s3-without-run-id.json '.outputs.metrics.s3PrefixTemplate = "s3://${SCHOLARCHAIN_ARTIFACTS_BUCKET}/experiments/${EXPERIMENT_ID}/metrics/"'
put f13-raw-path-other-experiment.json '.outputs.rawResults.localPathTemplate = "experiments/other-experiment/runs/${RUN_ID}/raw/"'
put f13-pending-with-fields.json '.approval.approver = "human-architect"'
jq -S '.workload.judge.promptRef = .workload.answerPromptRef' "$out/ok-evaluation.json" > "$out/f13-evaluation-same-prompt.json"
jq -S '.workload.modes = ["graph-only", "vectors-only", "opensearch-hybrid"]' "$out/ok-retrieval-comparison.json" > "$out/f13-retrieval-missing-fused.json"
# Phase 16 D2: answerPromptRef stays required for an llm-judge (the judged prompt must be named).
jq -S 'del(.workload.answerPromptRef)' "$out/ok-evaluation.json" > "$out/f13-llm-judge-without-answer-prompt.json"
# A deterministic judge may name an answer prompt; it still makes no model call.
jq -S '.workload.answerPromptRef = "prompts/answer-synthesis-prompt-v1.txt"' "$out/ok-evaluation-deterministic.json" > "$out/ok-evaluation-deterministic-with-prompt.json"
jq -S '.workload.judge.callsPerItem = 1' "$out/ok-evaluation-deterministic.json" > "$out/f13-evaluation-deterministic-calls.json"
# not-evaluated: every budget is 0, the reason and inventory are required, unknown fields refused.
jq -S '.limits.modelCallBudget = 5' "$out/ok-not-evaluated.json" > "$out/f13-not-evaluated-model-budget.json"
jq -S '.limits.costBoundUsd = "1.00"' "$out/ok-not-evaluated.json" > "$out/f13-not-evaluated-cost.json"
jq -S '.workload.inventory += [.workload.inventory[0]]' "$out/ok-not-evaluated.json" > "$out/f13-not-evaluated-duplicate-inventory.json"
jq -S 'del(.workload.reason)' "$out/ok-not-evaluated.json" > "$out/f12-not-evaluated-missing-reason.json"
jq -S 'del(.workload.inventory[0].sha256)' "$out/ok-not-evaluated.json" > "$out/f12-not-evaluated-inventory-without-sha.json"
jq -S '.workload.suitePath = "load-tests/eval/x.jsonl"' "$out/ok-not-evaluated.json" > "$out/f12-not-evaluated-evaluation-field.json"
jq -S '.workload.missingData = []' "$out/ok-not-evaluated.json" > "$out/f12-not-evaluated-no-missing-data.json"

# ------------------------------------------------------------------ stages 20-21: approval block
cp -- "$out/ok-pending.json" "$out/f20-missing-approval.json"
jq -S 'del(.approval.manifestSha256)' "$out/ok-approved.json" > "$out/f20-incomplete-approval.json"
jq -S '.limits.requestBudget = 25000' "$out/ok-approved.json" > "$out/f21-checksum-mismatch.json"

# ------------------------------------------------------------------ gate files for stages 22-23
sha="$(sha_of ok-approved.json)"
line="EXPERIMENT-APPROVED experiment_id=example-query-load manifest_sha256=$sha approver=human-architect approved_on=2026-11-14 cost_bound_usd"
gate() { printf '# Phase 15 human gate (TEST FIXTURE, not a real approval)\n\nDecisions.\n\n%s\n' "$2" > "$out/$1"; }
gate gate-ok.md "- \`$line=2.00\`"
gate gate-missing.md "- No experiment was approved in this fixture."
gate gate-revoked.md "- \`$line=2.00\`
- \`EXPERIMENT-REVOKED manifest_sha256=$sha\`"
gate gate-low-bound.md "- \`$line=1.00\`"
gate gate-wrong-approver.md "- \`EXPERIMENT-APPROVED experiment_id=example-query-load manifest_sha256=$sha approver=someone-else approved_on=2026-11-14 cost_bound_usd=2.00\`"
gate gate-wrong-date.md "- \`EXPERIMENT-APPROVED experiment_id=example-query-load manifest_sha256=$sha approver=human-architect approved_on=2026-11-13 cost_bound_usd=2.00\`"
gate gate-stale.md "- \`EXPERIMENT-APPROVED experiment_id=example-query-load manifest_sha256=$(printf '%064d' 0) approver=human-architect approved_on=2026-11-14 cost_bound_usd=2.00\`"
gate gate-ambiguous.md "- \`$line=2.00\`
- \`$line=5.00\`"
gate gate-prefixed.md "- \`X$line=2.00\`"
# Line-anchored record grammar: each of these lines quotes, negates or decorates a record, so none
# of them is an approval. Each was counted as one by the earlier unanchored rule.
gate gate-not-record-rejected.md "- REJECTED, superseded: \`$line=2.00\`"
gate gate-not-record-negated.md "- not approved: $line=2.00"
gate gate-not-record-blockquote.md "> \`$line=2.00\`"
gate gate-not-record-trailing.md "- \`$line=2.00\` (draft)"
gate gate-not-record-unbalanced.md "- \`$line=2.00"
gate gate-not-record-double-backtick.md "- \`\`$line=2.00\`\`"
gate gate-not-record-double-marker.md "- - \`$line=2.00\`"
gate gate-not-record-plus-marker.md "+ \`$line=2.00\`"
# Accepted forms: bare; indentation (tab and spaces), a "* " marker and trailing blanks; and a
# valid record next to a quoted, rejected one (not ambiguous: the quoted line is not a record).
# Fixtures are LF only (.gitattributes normalizes *.md to LF); run-tests.sh derives CRLF copies.
gate gate-ok-bare.md "$line=2.00"
gate gate-ok-indented.md "$(printf '\t')  * \`$line=2.00\`  $(printf '\t')"
gate gate-ok-beside-rejected.md "- REJECTED: \`$line=9.00\`
- \`$line=2.00\`"
# Revocation fails closed: any line holding the EXPERIMENT-REVOKED token and manifest_sha256=<sha>
# revokes, whatever surrounds them, and overrides an approval wherever it appears in the file.
gate gate-revoked-first.md "EXPERIMENT-REVOKED manifest_sha256=$sha
- \`$line=2.00\`"
gate gate-revoked-quoted.md "- \`$line=2.00\`
- REJECTED: \`EXPERIMENT-REVOKED manifest_sha256=$sha\`"
gate gate-revoked-reason.md "- \`$line=2.00\`
- \`EXPERIMENT-REVOKED manifest_sha256=$sha\` (reason: the cost estimate was wrong)"
gate gate-revoked-prose.md "- \`$line=2.00\`
The human decided on 2026-11-15 that this is EXPERIMENT-REVOKED, for manifest_sha256=$sha, pending a new estimate."
gate gate-revoked-sha-first.md "- \`$line=2.00\`
> manifest_sha256=$sha: EXPERIMENT-REVOKED."
# Not revocations of this manifest: another sha, a longer hex string, or a token or key that is
# part of a longer word. Each keeps the valid approval.
gate gate-revoked-other-sha.md "- \`$line=2.00\`
- \`EXPERIMENT-REVOKED manifest_sha256=$(printf 'a%.0s' $(seq 1 64))\`"
gate gate-revoked-longer-hex.md "- \`$line=2.00\`
- \`EXPERIMENT-REVOKED manifest_sha256=${sha}0\`"
gate gate-revoked-prefixed-token.md "- \`$line=2.00\`
- \`XEXPERIMENT-REVOKED manifest_sha256=$sha\`
- \`EXPERIMENT-REVOKEDX manifest_sha256=$sha\`"
gate gate-revoked-prefixed-key.md "- \`$line=2.00\`
- \`EXPERIMENT-REVOKED old_manifest_sha256=$sha\`"
gate gate-revoked-token-only.md "- \`$line=2.00\`
- EXPERIMENT-REVOKED: none this phase. Approved checksum $sha stands."

# ------------------------------------------------------------------ run records
msha="$sha"
head_sha='f7f9a3347cd4174f3639d6f0d15728874df5674e'
started='2026-11-20T14:00:00Z'
rid_hash="$(printf 'scholarchain-experiment-run-v1\n%s\n%s\n%s\n' "$msha" "$head_sha" "$started" | sha256sum | cut -c1-12)"
rid="example-query-load.20261120T140000Z.$rid_hash"
limits="$(jq -c .limits "$out/ok-approved.json")"
jq -n -S --arg rid "$rid" --arg msha "$msha" --arg head "$head_sha" --arg t0 "$started" --argjson limits "$limits" '{
  schemaVersion: "scholarchain-experiment-run-record-v1", recordType: "start", runId: $rid,
  experimentId: "example-query-load", kind: "query-load",
  manifest: {path: "experiments/example-query-load/manifest.json", sha256: $msha},
  approval: {phase: "phase-15", approver: "human-architect", approvedOn: "2026-11-14",
             gateFile: "docs/agent-runs/phase-15/human-gate.md",
             gateFileBlobSha: "0000000000000000000000000000000000000000", approvedCostBoundUsd: "2.00"},
  code: {commitSha: $head, headSha: $head, treeClean: true},
  environment: "course", region: "us-east-1", account: {id: "000000000000", alias: "none"},
  limitsApplied: $limits, datasetSnapshot: "dblp-2026-11-05", startedAt: $t0,
  outputs: {rawResults: {s3Prefix: "s3://example-artifacts-bucket/experiments/example-query-load/runs/\($rid)/raw/",
                         localPath: "experiments/example-query-load/runs/\($rid)/raw/"},
            metrics: {s3Prefix: "s3://example-artifacts-bucket/experiments/example-query-load/runs/\($rid)/metrics/",
                      localPath: "experiments/example-query-load/runs/\($rid)/raw/metrics/"}},
  toolVersions: {bash: "5.1.16", jq: "1.6", git: "2.34.1", awsCli: "2.0.0",
                 runExperimentSha256: "1111111111111111111111111111111111111111111111111111111111111111",
                 validatorSha256: "2222222222222222222222222222222222222222222222222222222222222222"},
  clock: {method: "chronyc-tracking", synchronized: true, offsetMillis: 3},
  failures: []}' > "$out/ok-run-start.json"
jq -S '.recordType = "final" | .endedAt = "2026-11-20T14:25:30Z" | .durationSeconds = 1530
       | .exitStatus = {code: 0, outcome: "succeeded", reason: "all levels completed"}' "$out/ok-run-start.json" > "$out/ok-run-record.json"
jq -S '.exitStatus = {code: 1, outcome: "failed", reason: "level 50 driver exited 1"}
       | .failures = [{at: "2026-11-20T14:20:00Z", step: "EXECUTE", message: "load generator exited 1 at level 50"}]' \
  "$out/ok-run-record.json" > "$out/ok-run-record-failed.json"
jq -S '.durationSeconds = 1500' "$out/ok-run-record.json" > "$out/f13-record-duration-mismatch.json"
jq -S '.runId |= sub("\\.[0-9a-f]{12}$"; ".000000000000")
       | .outputs |= with_entries(.value |= map_values(gsub("\\.[0-9a-f]{12}/"; ".000000000000/")))' \
  "$out/ok-run-record.json" > "$out/f13-record-runid-hash.json"
jq -S '.exitStatus = {code: 1, outcome: "failed", reason: "driver exited 1"}' "$out/ok-run-record.json" > "$out/f13-record-failed-without-failures.json"
jq -S '.exitStatus.code = 0 | .exitStatus.outcome = "timed-out"' "$out/ok-run-record.json" > "$out/f13-record-outcome-code.json"
jq -S 'del(.endedAt)' "$out/ok-run-record.json" > "$out/f13-record-final-without-end.json"
jq -S '.clock.synchronized = false' "$out/ok-run-record.json" > "$out/f12-record-clock-unsynchronized.json"
jq -S '.code.treeClean = false' "$out/ok-run-record.json" > "$out/f12-record-dirty-tree.json"
jq -S '.exitStatus.reason = "aws_secret_access_key=Zx9Qw3Er5Ty7Ui1Op2As4Df6Gh8Jk0LzXc"' "$out/ok-run-record.json" > "$out/f14-record-secret.json"
jq -S '.schemaVersion = "scholarchain-experiment-run-record-v0"' "$out/ok-run-record.json" > "$out/f11-record-version.json"
jq -S '.kind = "not-evaluated"' "$out/ok-run-record.json" > "$out/f13-record-not-evaluated.json"
