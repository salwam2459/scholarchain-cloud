#!/usr/bin/env bash
# smoke-test.sh - read-only post-deployment checks of one environment.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer and incident-responder
#   (docs/agents.md section 6, permission ask).
#
# CHECKS (each prints '::ok::' or a FAIL line; any failure exits 1)
#   identity    caller account == SCHOLARCHAIN_EXPECTED_ACCOUNT_ID
#   dynamodb    every table in outputs.json is ACTIVE with the key schema the code uses
#               (scholarchain.storage.items.Tables and the serving-tables module)
#   vectors     the vector bucket exists; each of the five indexes reports dimension, distance
#               metric, and data type equal to --expect-dimension, --expect-distance-metric,
#               --expect-data-type (defaults 1024, cosine, float32: vector-index-spec of
#               embedding-ingestion-example.conf and the Terraform vector_index_spec default)
#   neptune     the cluster is 'available' with IAM authentication and storage encryption on
#   workflow    both state machines are ACTIVE; the pipeline-events DLQ is empty
#   ecs         every task definition family's latest revision uses outputs.image
#   api         (when api_url is set) GET /healthz is 200; GET /readyz is 200; GET /v1/jobs/smoke
#               without an API key is 401 (authentication enforced). The API key itself is never
#               read: a secret read is not a smoke-test action.
# NEVER: any AWS write, any Terraform command, any secret read.
#
# USAGE: bash scripts/smoke-test.sh <env> --outputs <outputs.json from deploy.sh>
#        [--http-timeout-seconds N] [--expect-dimension N] [--expect-distance-metric M]
#        [--expect-data-type T]
# Environment: AWS_PROFILE (a read-only profile is enough), SCHOLARCHAIN_EXPECTED_ACCOUNT_ID,
#   SCHOLARCHAIN_EVIDENCE_ROOT.
# Exit codes: 0 every check passed; 1 a check failed; 2 usage error or refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[smoke-test]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

env_name=''
outputs=''
http_timeout=10
expect_dimension=1024
expect_metric=cosine
expect_dtype=float32
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --outputs) need_value "$@"; outputs="$2"; shift 2 ;;
    --http-timeout-seconds) need_value "$@"; http_timeout="$2"; shift 2 ;;
    --expect-dimension) need_value "$@"; expect_dimension="$2"; shift 2 ;;
    --expect-distance-metric) need_value "$@"; expect_metric="$2"; shift 2 ;;
    --expect-data-type) need_value "$@"; expect_dtype="$2"; shift 2 ;;
    -h | --help) usage; exit 0 ;;
    -*) sc_die "unknown option: $1 (see --help)" ;;
    *) [ -z "$env_name" ] || sc_die "only one environment may be given"; env_name="$1"; shift ;;
  esac
done
[ -n "$env_name" ] && [ -n "$outputs" ] || sc_die "usage: bash scripts/smoke-test.sh <env> --outputs <outputs.json>"
sc_uint --http-timeout-seconds "$http_timeout" 1 60
sc_uint --expect-dimension "$expect_dimension" 1 4096
sc_match --expect-distance-metric "$expect_metric" '^(cosine|euclidean)$' "cosine or euclidean"
sc_match --expect-data-type "$expect_dtype" '^float32$' "float32"

dc_require_tools jq aws timeout tee curl
dc_env_dir "$env_name" > /dev/null
[ -f "$outputs" ] || sc_die "outputs file not found: $outputs"
dc_only_profile_credentials
account="$(dc_expected_account)"
evidence="$(dc_evidence_dir smoke "$env_name" "$(sc_sha256 "$outputs" | cut -c1-12)")"
exec > >(tee -a "$evidence/run.log") 2>&1
cp -- "$outputs" "$evidence/outputs.json"
O="$evidence/outputs.json"
region="$(jq -r '.stack.value.core_environment.SCHOLARCHAIN_AWS_REGION // empty' "$O")"
[[ "$region" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || sc_die "outputs.json has no Region"

awsj() {
  timeout --kill-after=10s 90 aws --profile "$AWS_PROFILE" --region "$region" --output json \
    --cli-connect-timeout 15 --cli-read-timeout 60 "$@"
}
failures=0
check_fail() { printf '::fail:: %s %s\n' "$SC_TAG" "$*"; failures=$((failures + 1)); }

dc_step IDENTITY
caller="$(awsj sts get-caller-identity | jq -r '.Account | strings')" || sc_die "sts get-caller-identity failed"
[ "$caller" = "$account" ] || sc_die "credentials resolve to account $caller, not $account"
dc_ok IDENTITY

dc_step DYNAMODB
# Expected key schemas (hash, range) by logical name, from the code.
declare -A want_keys=(
  [run_ledger]='runId eventKey' [entity_link_cache]='sourceId linkKey' [query_session]='sessionId queryId'
  [evidence_bundle]='queryId bundleId' [artifact_registry]='runId artifactKey' [query_audit]='sessionId queryId'
  [job_registry]='pk sk' [researcher_metrics]='pk sk' [collaboration_groups]='pk sk' [metric_rankings]='pk sk'
  [coauthor_edge_support]='pk sk' [serving_catalog]='pk sk'
)
while IFS=$'\t' read -r logical table; do
  if ! awsj dynamodb describe-table --table-name "$table" > "$evidence/ddb-$logical.json" 2>&1; then
    check_fail "DYNAMODB $table not describable"
    continue
  fi
  got="$(jq -r '.Table | "\(.TableStatus) \([.KeySchema[] | select(.KeyType == "HASH")][0].AttributeName) \([.KeySchema[] | select(.KeyType == "RANGE")][0].AttributeName)"' "$evidence/ddb-$logical.json")"
  if [ "$got" = "ACTIVE ${want_keys[$logical]:-?}" ]; then sc_note "ok   $table $got"; else check_fail "DYNAMODB $table is '$got', expected 'ACTIVE ${want_keys[$logical]:-?}'"; fi
done < <(jq -r '.stack.value.dynamodb_tables | to_entries[] | "\(.key)\t\(.value)"' "$O")
dc_ok DYNAMODB

dc_step VECTORS
vbucket="$(jq -r '.stack.value.vector_bucket_name' "$O")"
awsj s3vectors get-vector-bucket --vector-bucket-name "$vbucket" > "$evidence/vector-bucket.json" 2>&1 || check_fail "VECTORS bucket $vbucket not readable"
while IFS=$'\t' read -r logical index; do
  if awsj s3vectors get-index --vector-bucket-name "$vbucket" --index-name "$index" > "$evidence/index-$logical.json" 2>&1; then
    got="$(jq -r '.index | "\(.dimension) \(.distanceMetric) \(.dataType)"' "$evidence/index-$logical.json")"
    want="$expect_dimension $expect_metric $expect_dtype"
    if [ "$got" = "$want" ]; then sc_note "ok   $index $got"; else check_fail "VECTORS $index is '$got', expected '$want'"; fi
  else
    check_fail "VECTORS index $index not readable"
  fi
done < <(jq -r '.stack.value.vector_index_names | to_entries[] | "\(.key)\t\(.value)"' "$O")
dc_ok VECTORS

dc_step NEPTUNE
if [ -z "$(jq -r '.stack.value.neptune_endpoint // empty' "$O")" ]; then
  sc_note "Neptune is disabled in $env_name (neptune.enabled = false); check skipped"
else
  cluster_id="scholarchain-$env_name-graph"
  if awsj neptune describe-db-clusters --db-cluster-identifier "$cluster_id" > "$evidence/neptune.json" 2>&1; then
    got="$(jq -r '.DBClusters[0] | "\(.Status) iam=\(.IAMDatabaseAuthenticationEnabled) encrypted=\(.StorageEncrypted)"' "$evidence/neptune.json")"
    if [ "$got" = "available iam=true encrypted=true" ]; then sc_note "ok   $cluster_id $got"; else check_fail "NEPTUNE $cluster_id is '$got'"; fi
  else
    check_fail "NEPTUNE $cluster_id not describable"
  fi
fi
dc_ok NEPTUNE

dc_step WORKFLOW
while IFS= read -r arn; do
  st="$(awsj stepfunctions describe-state-machine --state-machine-arn "$arn" | jq -r '.status')" || st=ERROR
  if [ "$st" = ACTIVE ]; then sc_note "ok   $arn"; else check_fail "WORKFLOW $arn status $st"; fi
done < <(jq -r '.stack.value.state_machine_arns | .[]' "$O")
queue_url="$(jq -r '.stack.value.pipeline_events_queue' "$O")"
dlq_url="${queue_url}-dlq"
depth="$(awsj sqs get-queue-attributes --queue-url "$dlq_url" --attribute-names ApproximateNumberOfMessages | jq -r '.Attributes.ApproximateNumberOfMessages')" || depth=ERROR
if [ "$depth" = 0 ]; then sc_note "ok   DLQ empty"; else check_fail "WORKFLOW pipeline-events DLQ depth $depth"; fi
dc_ok WORKFLOW

dc_step ECS
image="$(jq -r '.stack.value.image' "$O")"
while IFS= read -r family; do
  img="$(awsj ecs describe-task-definition --task-definition "$family" | jq -r '.taskDefinition.containerDefinitions[0].image')" || img=ERROR
  if [ "$img" = "$image" ]; then sc_note "ok   $family $img"; else check_fail "ECS $family uses $img, expected $image"; fi
done < <(jq -r '.stack.value.task_definition_families | .[]' "$O")
dc_ok ECS

api_url="$(jq -r '.stack.value.api_url // empty' "$O")"
if [ -n "$api_url" ]; then
  dc_step API
  code() { curl -sS -o "$evidence/http-$2.body" -w '%{http_code}' --max-time "$http_timeout" "$api_url$1" || printf 'ERR'; }
  c="$(code /healthz healthz)"; if [ "$c" = 200 ]; then sc_note "ok   /healthz 200"; else check_fail "API /healthz returned $c"; fi
  c="$(code /readyz readyz)"; if [ "$c" = 200 ]; then sc_note "ok   /readyz 200"; else check_fail "API /readyz returned $c"; fi
  c="$(code /v1/jobs/smoke unauth)"; if [ "$c" = 401 ]; then sc_note "ok   /v1 without key 401"; else check_fail "API /v1 without key returned $c, expected 401"; fi
  dc_ok API
else
  sc_note "api service not enabled; HTTP checks skipped"
fi

status=PASSED
[ "$failures" = 0 ] || status=FAILED
printf 'DONE status=%s environment=%s failures=%s aws_mutations=0 evidence=%s\n' "$status" "$env_name" "$failures" "$evidence"
[ "$failures" = 0 ]
