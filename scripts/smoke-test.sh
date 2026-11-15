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
#   api         (when api_url is set; routes and header names from modules/services)
#     API-HEALTH       GET /healthz is 200 (liveness); GET /readyz is 200 (readiness-v2 READY)
#     API-AUTH-ERROR   GET /v1/jobs/smoke without X-Api-Key is 401 api-error-v1 UNAUTHORIZED
#     API-KEY          the key is read from Secrets Manager by the ARN in outputs.json
#                      (api_key_secret_arn) at run time, written only to a mode-600 temporary
#                      header file that curl reads with -H @file (never on a command line, in
#                      output, or in evidence), and deleted by an EXIT trap
#     API-BAD-REQUEST  POST /v1/query with the key and an unknown field is 400 INVALID_REQUEST
#     API-QUERY        a bounded researcher query: POST /v1/query, mode SYNC, constraints
#                      timeoutMillis = --query-timeout-ms (<= the 25 s sync timeout), a fresh
#                      Idempotency-Key; 200 query-response-v1 with at least one claim that cites
#                      an evidence ID (graph depth, result counts, and evidence items are bounded
#                      by the server configuration, never by the request)
#     API-EVIDENCE     GET /v1/evidence/{evidenceId} of the first cited evidence ID is 200
#     API-IDEMPOTENCY  the same POST with the same Idempotency-Key is 200 with
#                      'Idempotent-Replayed: true' and the same queryId, jobId, status, and bundle
# NEVER: any AWS write, any Terraform command, print or store the API key.
#
# USAGE: bash scripts/smoke-test.sh <env> --outputs <outputs.json from deploy.sh>
#        [--http-timeout-seconds N] [--query-timeout-ms N] [--question <text>]
#        [--expect-dimension N] [--expect-distance-metric M] [--expect-data-type T]
# Environment: AWS_PROFILE (a read-only profile is enough for every check except the key read),
#   SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, SCHOLARCHAIN_EVIDENCE_ROOT, and optionally
#   SCHOLARCHAIN_SMOKE_SECRET_PROFILE: the profile that may call secretsmanager:GetSecretValue on
#   the API key ARN only (default AWS_PROFILE). The Terraform deployer role is DENIED secret reads
#   (modules/identity), so with the deployer profile the API-KEY check fails closed.
# Prerequisites: curl 7.55+ (-H @file), jq, aws CLI v2, timeout.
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
query_timeout_ms=20000
question='Who are the most frequent coauthors in the collaboration graph?'
expect_dimension=1024
expect_metric=cosine
expect_dtype=float32
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --outputs) need_value "$@"; outputs="$2"; shift 2 ;;
    --http-timeout-seconds) need_value "$@"; http_timeout="$2"; shift 2 ;;
    --query-timeout-ms) need_value "$@"; query_timeout_ms="$2"; shift 2 ;;
    --question) need_value "$@"; question="$2"; shift 2 ;;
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
# The server's SYNC bound is scholarchain.api.query.sync-timeout-millis = 25000 (scholarchain.conf).
sc_uint --query-timeout-ms "$query_timeout_ms" 1000 25000
[ "${#question}" -le 600 ] || sc_die "--question must be at most 600 characters (max-question-chars)"
[[ "$question" =~ ^[[:print:]]+$ ]] || sc_die "--question must be printable text"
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
  [[ "$api_url" =~ ^https?://[A-Za-z0-9.-]+(:[0-9]+)?$ ]] || sc_die "outputs.json api_url '$api_url' is not a base URL"
  # Unauthenticated GET: status code, body saved for evidence.
  code() { curl -sS -o "$evidence/http-$2.body" -w '%{http_code}' --max-time "$http_timeout" "$api_url$1" || printf 'ERR'; }
  err_code() { jq -r '.error.code // empty' "$evidence/http-$1.body" 2>/dev/null || true; }

  dc_step API-HEALTH
  c="$(code /healthz healthz)"; if [ "$c" = 200 ]; then sc_note "ok   /healthz 200"; else check_fail "API /healthz returned $c"; fi
  c="$(code /readyz readyz)"
  if [ "$c" = 200 ] && [ "$(jq -r '.status // empty' "$evidence/http-readyz.body" 2>/dev/null)" = READY ]; then
    sc_note "ok   /readyz 200 READY"
  else
    check_fail "API /readyz returned $c ($(jq -c '.' "$evidence/http-readyz.body" 2>/dev/null | head -c 300))"
  fi
  dc_ok API-HEALTH

  dc_step API-AUTH-ERROR
  c="$(code /v1/jobs/smoke unauth)"
  if [ "$c" = 401 ] && [ "$(err_code unauth)" = UNAUTHORIZED ]; then sc_note "ok   /v1 without X-Api-Key 401 UNAUTHORIZED"; else check_fail "API /v1 without key returned $c $(err_code unauth), expected 401 UNAUTHORIZED"; fi
  dc_ok API-AUTH-ERROR

  dc_step API-KEY
  secret_arn="$(jq -r '.stack.value.api_key_secret_arn // empty' "$O")"
  secret_profile="${SCHOLARCHAIN_SMOKE_SECRET_PROFILE:-$AWS_PROFILE}"
  [[ "$secret_profile" =~ ^[A-Za-z0-9._-]+$ ]] || sc_die "SCHOLARCHAIN_SMOKE_SECRET_PROFILE has unexpected characters"
  hdr=''
  # The temporary header file is the only place the key is ever written; it is removed on exit.
  trap '[ -z "$hdr" ] || rm -f -- "$hdr"' EXIT
  have_key=0
  if [[ ! "$secret_arn" =~ ^arn:aws[a-z-]*:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+$ ]]; then
    check_fail "API-KEY outputs.json has no api_key_secret_arn; the authenticated checks cannot run"
  else
    hdr="$(mktemp)"
    chmod 600 "$hdr"
    # Command substitution keeps the value in this shell only; set -x is never enabled here.
    if key="$(timeout --kill-after=10s 60 aws --profile "$secret_profile" --region "$region" --cli-connect-timeout 15 \
      --cli-read-timeout 30 secretsmanager get-secret-value --secret-id "$secret_arn" --query SecretString --output text 2> "$evidence/secret-read.err")"; then
      key="${key%$'\r'}"
      if [ "${#key}" -ge 32 ] && [[ "$key" =~ ^[[:graph:]]+$ ]]; then
        printf 'X-Api-Key: %s\n' "$key" > "$hdr"
        have_key=1
        sc_note "ok   key read from Secrets Manager (length >= 32; value not shown) with profile $secret_profile"
      else
        check_fail "API-KEY the secret value is shorter than 32 characters or not one printable token (value not shown)"
      fi
      unset key
    else
      check_fail "API-KEY secretsmanager get-secret-value failed with profile $secret_profile: $(head -c 300 "$evidence/secret-read.err")"
    fi
  fi
  dc_ok "API-KEY have_key=$have_key"

  if [ "$have_key" = 1 ]; then
    # Authenticated JSON POST: <name> <body file> [idempotency key]. Writes http-<name>.body/.headers.
    post_query() {
      local name="$1" body="$2" ikey="${3:-}" extra=()
      [ -z "$ikey" ] || extra=(-H "Idempotency-Key: $ikey")
      curl -sS -o "$evidence/http-$name.body" -D "$evidence/http-$name.headers" -w '%{http_code}' \
        --max-time "$((query_timeout_ms / 1000 + 10))" -H @"$hdr" -H 'Content-Type: application/json' \
        "${extra[@]}" --data-binary @"$body" "$api_url/v1/query" || printf 'ERR'
    }

    dc_step API-BAD-REQUEST
    printf '{"question": "smoke", "unexpectedField": true}\n' > "$evidence/req-bad.json"
    c="$(post_query bad "$evidence/req-bad.json")"
    if [ "$c" = 400 ] && [ "$(err_code bad)" = INVALID_REQUEST ]; then sc_note "ok   unknown field 400 INVALID_REQUEST"; else check_fail "API-BAD-REQUEST returned $c $(err_code bad), expected 400 INVALID_REQUEST"; fi
    dc_ok API-BAD-REQUEST

    dc_step API-QUERY
    ikey="smoke-$(date -u +%Y%m%dT%H%M%SZ)-$(sc_nonce | cut -c1-12)"
    jq -n --arg q "$question" --argjson t "$query_timeout_ms" '{question: $q, mode: "SYNC", constraints: {timeoutMillis: $t}}' > "$evidence/req-query.json"
    c="$(post_query query "$evidence/req-query.json" "$ikey")"
    evidence_id=''
    if [ "$c" = 200 ] && [ "$(jq -r '.schemaVersion // empty' "$evidence/http-query.body")" = query-response-v1 ]; then
      evidence_id="$(jq -r '[.answer.claims[]?.evidenceIds[]?] | first // empty' "$evidence/http-query.body")"
      sc_note "query status=$(jq -r .status "$evidence/http-query.body") claims=$(jq '[.answer.claims[]?] | length' "$evidence/http-query.body") queryId=$(jq -r .queryId "$evidence/http-query.body")"
      if [ -n "$evidence_id" ]; then sc_note "ok   query answered with a cited evidence ID"; else check_fail "API-QUERY no returned claim cites an evidence ID (status $(jq -r .status "$evidence/http-query.body"))"; fi
    else
      check_fail "API-QUERY POST /v1/query returned $c $(err_code query), expected 200 query-response-v1"
    fi
    dc_ok API-QUERY

    dc_step API-EVIDENCE
    if [ -n "$evidence_id" ]; then
      enc="$(jq -rn --arg e "$evidence_id" '$e | @uri')"
      c="$(curl -sS -o "$evidence/http-evidence.body" -w '%{http_code}' --max-time "$http_timeout" -H @"$hdr" "$api_url/v1/evidence/$enc" || printf 'ERR')"
      if [ "$c" = 200 ]; then sc_note "ok   GET /v1/evidence/{id} 200"; else check_fail "API-EVIDENCE GET /v1/evidence/{id} returned $c $(err_code evidence)"; fi
    else
      check_fail "API-EVIDENCE no evidence ID to fetch (see API-QUERY)"
    fi
    dc_ok API-EVIDENCE

    dc_step API-IDEMPOTENCY
    c="$(post_query replay "$evidence/req-query.json" "$ikey")"
    replayed="$(tr -d '\r' < "$evidence/http-replay.headers" 2>/dev/null | sed -n 's/^[Ii]dempotent-[Rr]eplayed: *//p' | head -n 1)"
    same="$(jq -n --slurpfile a "$evidence/http-query.body" --slurpfile b "$evidence/http-replay.body" \
      '[$a[0], $b[0]] | map({queryId, jobId, status, bundle: .answer.evidenceBundleId}) | .[0] == .[1]' 2>/dev/null || echo false)"
    if [ "$c" = 200 ] && [ "$replayed" = true ] && [ "$same" = true ]; then
      sc_note "ok   same Idempotency-Key replayed the same result"
    else
      check_fail "API-IDEMPOTENCY replay returned $c Idempotent-Replayed=${replayed:-absent} same-result=$same"
    fi
    dc_ok API-IDEMPOTENCY
  fi
  rm -f -- "$hdr"
  hdr=''
else
  sc_note "api service not enabled; HTTP checks skipped"
fi

status=PASSED
[ "$failures" = 0 ] || status=FAILED
printf 'DONE status=%s environment=%s failures=%s aws_mutations=0 evidence=%s\n' "$status" "$env_name" "$failures" "$evidence"
[ "$failures" = 0 ]
