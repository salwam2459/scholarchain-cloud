#!/usr/bin/env bash
# archive-evidence.sh - gather a release's evidence into one versioned directory, seal it as a
# checksummed archive, and optionally upload it create-only to the approved S3 prefix.
#
# Owner: infra-engineer (scripts/**). Executors: deploy-engineer and experiment-engineer
#   (docs/agents.md section 6, permission ask).
#
# MODES
#   seal    --dir <evidence dir>: seal one existing evidence directory (Phase 12 behaviour).
#   gather  --gather --env <env> --label <release or run label> [sources...]: create the NEW
#           versioned directory <SCHOLARCHAIN_EVIDENCE_ROOT>/archive/<env>/<UTC time>-<label>/,
#           copy every named source into it, write INDEX.json (origin, kind, file count, and the
#           plan checksum, image digests, and task revisions found), then seal it like 'seal'.
#   Gather sources (each optional, each may be given as often as noted; at least one is required):
#     --plan-dir <dir>            plan.sh evidence: plan.sha256 (the plan checksum), plan.tfplan,
#                                 plan.txt, summary.*, metadata.txt, approval.txt  -> plan/
#     --package-dir <dir>         package.sh evidence: artifacts.sha256/json, image.txt   -> package/
#     --deploy-dir <dir>          deploy.sh evidence: deployed.json (image digests, task
#                                 revisions), outputs.json, summary, run.log           -> deploy/
#     --smoke-dir <dir>           smoke-test.sh evidence                               -> smoke/
#     --pipeline-evidence <dir>   (repeat) run-bounded-pipeline.sh attempt directories, which
#                                 hold the run manifests (input-manifest.txt, steps.json,
#                                 run-summary.txt, reports)                     -> pipeline/<n>/
#     --run-manifest <file>       (repeat) any other run manifest or configuration  -> run-manifests/
#     --experiment-run <experiments/<id>/runs/<runId>>  (repeat) an experiment run directory
#                                 (raw results, run records, SHA256SUMS)        -> experiments/<runId>/
#     --test-reports              sbt JUnit reports (modules/*/target/test-reports, tests/*/target/
#                                 test-reports) of the current checkout               -> test-reports/
#     --release-dir <releases/<id>>  the release record (release metadata)             -> release/
#     --metrics-from <UTC> --metrics-to <UTC> [--metrics-namespace NS ...] [--metrics-period S]
#                                 READ-ONLY CloudWatch export of the environment's metrics
#                                 (dimension values containing scholarchain-<env>) -> metrics/.
#                                 Default namespaces: AWS/ECS AWS/ApplicationELB AWS/DynamoDB
#                                 AWS/States AWS/SQS AWS/Neptune AWS/ElasticMapReduce.
#       [--metrics-cluster-id j-... (repeat)]
#                                 Phase 15: EMR cluster metrics carry JobFlowId=<cluster ID>, not
#                                 the scholarchain-<env> name, so the filter above misses them.
#                                 With a metric window, AWS/ElasticMapReduce metrics whose JobFlowId
#                                 equals a cluster ID are also exported (READ-ONLY, at most 100
#                                 metrics per cluster). The IDs are the ones given here plus every
#                                 'clusterId=j-...' line of a run-summary.txt in the gathered
#                                 pipeline/ and experiments/ copies (dc_emr_cluster_ids); at most 8
#                                 distinct IDs: more refuses before any CloudWatch call (the
#                                 explicit IDs are also bounded before the sts call). They are
#                                 listed in metrics/emr-cluster-ids.txt.
# SEAL (both modes)
#   1. writes SHA256SUMS over every file of the directory (sorted, relative paths)
#   2. creates <dir>.tar.gz next to it and <dir>.tar.gz.sha256; refuses if either exists
#   3. --upload-uri s3://<bucket>/evidence/<prefix> --execute: create-only upload of the archive
#      and its checksum (refuses when the key already exists; If-None-Match on the put). The URI
#      must be under an 'evidence/' prefix (the approved prefix). SSE comes from the bucket default.
#      Without --execute the upload is only printed. Course note: the course buckets are destroyed
#      at cleanup, so the local archive outside the repository is the durable record there.
# NEVER: modify or delete a source or the sealed directory, follow a symbolic link, overwrite an
#   archive or an S3 object, copy anything outside the named sources, or read secrets.
#
# USAGE: bash scripts/archive-evidence.sh --dir <evidence dir> [--upload-uri s3://bucket/evidence/... --execute]
#    or: bash scripts/archive-evidence.sh --gather --env <env> --label <label> [sources...]
#        [--upload-uri s3://bucket/evidence/... --execute]
# Environment: SCHOLARCHAIN_EVIDENCE_ROOT (gather); for the metric export and the upload also
#   AWS_PROFILE, SCHOLARCHAIN_EXPECTED_ACCOUNT_ID, AWS_REGION. AWS CLI error output is shown with
#   the AWS_PROFILE value masked ('<value of AWS_PROFILE>').
# Step markers: '::step:: [archive-evidence] NAME', '::ok::', '::fail::'. Final line 'DONE ...'.
# Exit codes: 0 archived (and uploaded); 1 failure; 2 refusal.
set -euo pipefail

# shellcheck disable=SC2034 # read by the sourced helpers
SC_TAG='[archive-evidence]'
# shellcheck source=lib/deploy-common.sh
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/deploy-common.sh"

usage() { sed -n '2,/^set -euo pipefail$/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }

readonly MAX_GATHER_BYTES=2147483648
readonly MAX_METRIC_CLUSTERS=8
readonly CLUSTER_ID_RE='^j-[A-Z0-9]{8,20}$'
metric_clusters=()
dir=''
upload=''
execute=0
gather=0
env_name=''
label=''
plan_dir=''
package_dir=''
deploy_dir=''
smoke_dir=''
release_dir=''
test_reports=0
metrics_from=''
metrics_to=''
metrics_period=300
pipeline_dirs=()
run_manifests=()
experiment_runs=()
namespaces=()
need_value() { [ "$#" -ge 2 ] && [ -n "$2" ] || sc_die "option $1 needs a value (see --help)"; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dir) need_value "$@"; dir="$2"; shift 2 ;;
    --upload-uri) need_value "$@"; upload="$2"; shift 2 ;;
    --execute) execute=1; shift ;;
    --gather) gather=1; shift ;;
    --env) need_value "$@"; env_name="$2"; shift 2 ;;
    --label) need_value "$@"; label="$2"; shift 2 ;;
    --plan-dir) need_value "$@"; plan_dir="$2"; shift 2 ;;
    --package-dir) need_value "$@"; package_dir="$2"; shift 2 ;;
    --deploy-dir) need_value "$@"; deploy_dir="$2"; shift 2 ;;
    --smoke-dir) need_value "$@"; smoke_dir="$2"; shift 2 ;;
    --pipeline-evidence) need_value "$@"; pipeline_dirs+=("$2"); shift 2 ;;
    --run-manifest) need_value "$@"; run_manifests+=("$2"); shift 2 ;;
    --experiment-run) need_value "$@"; experiment_runs+=("$2"); shift 2 ;;
    --test-reports) test_reports=1; shift ;;
    --release-dir) need_value "$@"; release_dir="$2"; shift 2 ;;
    --metrics-from) need_value "$@"; metrics_from="$2"; shift 2 ;;
    --metrics-to) need_value "$@"; metrics_to="$2"; shift 2 ;;
    --metrics-namespace) need_value "$@"; namespaces+=("$2"); shift 2 ;;
    --metrics-period) need_value "$@"; metrics_period="$2"; shift 2 ;;
    --metrics-cluster-id) need_value "$@"; metric_clusters+=("$2"); shift 2 ;;
    -h | --help) usage; exit 0 ;;
    *) sc_die "unknown argument: $1 (see --help)" ;;
  esac
done
dc_require_tools tar sha256sum find sort timeout jq cp
[ "$gather" = 1 ] || [ -n "$dir" ] || sc_die "give --dir <evidence dir> or --gather (see --help)"
[ "$gather" = 0 ] || [ -z "$dir" ] || sc_die "--dir and --gather are mutually exclusive"
utc_re='^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$'
if [ -n "$upload" ]; then
  sc_match --upload-uri "$upload" "$SC_S3_URI_RE" "an s3://bucket/prefix URI without a trailing slash"
  [[ "$upload" =~ ^s3://[^/]+/evidence(/|$) ]] || sc_die "--upload-uri must be under the approved prefix s3://<bucket>/evidence/"
fi

# aws_ready: validates the credentials environment for the read-only export and the upload.
aws_ready() {
  dc_require_tools aws
  dc_only_profile_credentials
  account="$(dc_expected_account)"
  # shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
  DC_AWS_PROFILE="$AWS_PROFILE"
  # WO-15-EA-I-R2: every dc_awsj call below (sts, the CloudWatch export, the upload) re-emits the
  # AWS CLI's stderr with the profile name masked, as run-bounded-pipeline.sh and run-experiment.sh do.
  # shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
  DC_AWS_MASK_VALUE="$AWS_PROFILE"
  # shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
  DC_AWS_MASK_NAME=AWS_PROFILE
  DC_AWS_REGION="${AWS_REGION:-}"
  [[ "$DC_AWS_REGION" =~ ^[a-z]{2}(-[a-z]+)+-[0-9]$ ]] || sc_die "AWS_REGION must be set"
  local caller
  caller="$(dc_awsj sts get-caller-identity | jq -r '.Account | strings')" || sc_die "sts get-caller-identity failed"
  [ "$caller" = "$account" ] || sc_die "credentials resolve to account $caller, not SCHOLARCHAIN_EXPECTED_ACCOUNT_ID"
}

# ------------------------------------------------------------------ gather
if [ "$gather" = 1 ]; then
  dc_step GATHER-PRECHECK
  dc_env_dir "$env_name" > /dev/null
  [[ "$label" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || sc_die "--label must be 1-64 of [A-Za-z0-9._-]"
  [ -n "$plan_dir$package_dir$deploy_dir$smoke_dir$release_dir$metrics_from" ] || [ "$test_reports" = 1 ] ||
    [ "${#pipeline_dirs[@]}" -gt 0 ] || [ "${#run_manifests[@]}" -gt 0 ] || [ "${#experiment_runs[@]}" -gt 0 ] ||
    sc_die "--gather needs at least one source (see --help)"
  if [ -n "$metrics_from$metrics_to" ]; then
    [[ "$metrics_from" =~ $utc_re ]] && [[ "$metrics_to" =~ $utc_re ]] || sc_die "--metrics-from and --metrics-to must both be UTC YYYY-MM-DDTHH:MM:SSZ"
    [[ "$metrics_from" < "$metrics_to" ]] || sc_die "--metrics-from must be before --metrics-to"
    sc_uint --metrics-period "$metrics_period" 60 86400
    [ "${#namespaces[@]}" -gt 0 ] || namespaces=(AWS/ECS AWS/ApplicationELB AWS/DynamoDB AWS/States AWS/SQS AWS/Neptune AWS/ElasticMapReduce)
    for ns in "${namespaces[@]}"; do [[ "$ns" =~ ^[A-Za-z0-9/_.-]{1,255}$ ]] || sc_die "bad --metrics-namespace '$ns'"; done
  fi
  [ "${#metric_clusters[@]}" -eq 0 ] || [ -n "$metrics_from" ] ||
    sc_die "--metrics-cluster-id needs a metric window (--metrics-from and --metrics-to)"
  for c in "${metric_clusters[@]}"; do [[ "$c" =~ $CLUSTER_ID_RE ]] || sc_die "--metrics-cluster-id must be an EMR cluster ID (j-...), got '$c'"; done
  # The explicit IDs alone are bounded here, before the sts call; the full set (with the gathered
  # run summaries) is bounded again by dc_emr_cluster_ids before any CloudWatch call.
  [ "${#metric_clusters[@]}" -eq 0 ] || dc_emr_cluster_ids /dev/null "$MAX_METRIC_CLUSTERS" "${metric_clusters[@]}" > /dev/null || exit 2
  # check_src <path> <must be outside the repo: 1|0>: a directory without symbolic links.
  check_src() {
    local p="$1" outside="$2"
    [ -d "$p" ] || sc_die "not a directory: $p"
    case "$p" in /*) ;; *) sc_die "source paths must be absolute: $p" ;; esac
    if [ "$outside" = 1 ] && sc_is_inside_repo "$p"; then sc_die "evidence directories live outside the repository: $p"; fi
    [ -z "$(find "$p" -type l -print -quit)" ] || sc_die "$p contains a symbolic link; refusing (links are never followed)"
  }
  for p in "$plan_dir" "$package_dir" "$deploy_dir" "$smoke_dir"; do [ -z "$p" ] || check_src "${p%/}" 1; done
  for p in "${pipeline_dirs[@]}"; do check_src "${p%/}" 1; done
  for f in "${run_manifests[@]}"; do [ -f "$f" ] && [ ! -L "$f" ] || sc_die "--run-manifest is not a regular file: $f"; done
  for r in "${experiment_runs[@]}"; do
    [[ "$r" =~ ^experiments/[a-z][a-z0-9-]{2,63}/runs/[a-z][a-z0-9-]{2,63}\.[0-9]{8}T[0-9]{6}Z\.[0-9a-f]{12}/?$ ]] ||
      sc_die "--experiment-run must be experiments/<id>/runs/<runId>, got '$r'"
    check_src "$SC_REPO_ROOT/${r%/}" 0
  done
  if [ -n "$release_dir" ]; then
    [[ "$release_dir" =~ ^releases/[A-Za-z0-9][A-Za-z0-9._-]{0,63}/?$ ]] || sc_die "--release-dir must be releases/<release-id>"
    check_src "$SC_REPO_ROOT/${release_dir%/}" 0
  fi
  [ -z "$metrics_from" ] || aws_ready
  dir="$(dc_evidence_dir archive "$env_name" "$label")"
  sc_note "gathering into $dir"
  dc_ok GATHER-PRECHECK

  dc_step GATHER
  index='[]'
  add_index() { # <kind> <origin> <dest rel>
    local n
    n="$(find "$dir/$3" -type f | wc -l | tr -d ' ')"
    index="$(jq -c --arg k "$1" --arg o "$2" --arg d "$3" --argjson n "$n" '. + [{"kind": $k, "origin": $o, "path": $d, "files": $n}]' <<< "$index")"
    sc_note "$1: $2 -> $3 ($n files)"
  }
  copy_dir() { # <kind> <source dir> <dest rel>
    mkdir -p -- "$dir/$3"
    cp -R -- "${2%/}/." "$dir/$3/"
    add_index "$1" "$2" "$3"
  }
  [ -z "$plan_dir" ] || copy_dir plan "$plan_dir" plan
  [ -z "$package_dir" ] || copy_dir package "$package_dir" package
  [ -z "$deploy_dir" ] || copy_dir deployment "$deploy_dir" deploy
  [ -z "$smoke_dir" ] || copy_dir smoke-test "$smoke_dir" smoke
  i=0
  for p in "${pipeline_dirs[@]}"; do i=$((i + 1)); copy_dir pipeline-run "$p" "pipeline/$i"; done
  if [ "${#run_manifests[@]}" -gt 0 ]; then
    mkdir -p -- "$dir/run-manifests"
    i=0
    for f in "${run_manifests[@]}"; do i=$((i + 1)); cp -- "$f" "$dir/run-manifests/$i-$(basename "$f")"; done
    add_index run-manifests "${run_manifests[*]}" run-manifests
  fi
  for r in "${experiment_runs[@]}"; do r="${r%/}"; copy_dir experiment-run "$r" "experiments/$(basename "$r")"; done
  [ -z "$release_dir" ] || copy_dir release-record "${release_dir%/}" release
  if [ "$test_reports" = 1 ]; then
    mkdir -p -- "$dir/test-reports"
    while IFS= read -r d; do
      dest="test-reports/$(printf '%s' "${d%/target/test-reports}" | tr '/' '_')"
      mkdir -p -- "$dir/$dest"
      cp -R -- "$SC_REPO_ROOT/$d/." "$dir/$dest/"
    done < <(cd "$SC_REPO_ROOT" && find modules tests -maxdepth 4 -type d -path '*/target/test-reports' 2>/dev/null | LC_ALL=C sort)
    [ -n "$(find "$dir/test-reports" -type f -print -quit)" ] || sc_die "--test-reports: no target/test-reports found; run 'sbt check' first"
    add_index test-reports "sbt target/test-reports @ $(git -C "$SC_REPO_ROOT" rev-parse HEAD)" test-reports
  fi
  if [ -n "$metrics_from" ]; then
    dc_step METRICS
    # EMR cluster IDs (explicit ones, then those recorded in the gathered run summaries; copies
    # only), collected and bounded BEFORE any CloudWatch call: a refusal exports nothing.
    cluster_lines="$(dc_emr_cluster_ids "$dir" "$MAX_METRIC_CLUSTERS" "${metric_clusters[@]}")" || exit 2
    mkdir -p -- "$dir/metrics"
    printf '%s' "${cluster_lines:+$cluster_lines$'\n'}" > "$dir/metrics/emr-cluster-ids.txt"
    n_clusters="$(grep -c . "$dir/metrics/emr-cluster-ids.txt" || true)"
    sc_note "EMR cluster IDs: $n_clusters (bound $MAX_METRIC_CLUSTERS; metrics/emr-cluster-ids.txt)"
    for ns in "${namespaces[@]}"; do
      dc_cw_export "$dir/metrics" "$ns" "scholarchain-$env_name" "$metrics_from" "$metrics_to" "$metrics_period" ||
        dc_fail "METRICS CloudWatch export of $ns failed"
    done
    while read -r c _; do
      [ -n "$c" ] || continue
      dc_cw_export_dimension "$dir/metrics" AWS/ElasticMapReduce JobFlowId "$c" "$metrics_from" "$metrics_to" "$metrics_period" ||
        dc_fail "METRICS CloudWatch export of AWS/ElasticMapReduce JobFlowId=$c failed"
    done < "$dir/metrics/emr-cluster-ids.txt"
    sc_note "EMR clusters exported by JobFlowId: $n_clusters"
    add_index cloudwatch-metrics "$metrics_from..$metrics_to period=${metrics_period}s ${namespaces[*]} emrJobFlowIds=$n_clusters" metrics
    dc_ok METRICS
  fi
  bytes="$(du -sb "$dir" | cut -f1)"
  [ "$bytes" -le "$MAX_GATHER_BYTES" ] || sc_die "gathered $bytes bytes, above the $MAX_GATHER_BYTES bound"

  # Facts for the index, read from the copies (never from the sources after copying).
  # WO-15-AE-JQ: jq 1.6 (the installed version) cannot parse a keyword as a variable name ($label
  # failed with "unexpected label, expecting IDENT or __loc__"), so no jq variable here is named
  # after a jq keyword, and every object key is a quoted string (no bare or shorthand keys).
  plan_sha="$( [ -f "$dir/plan/plan.sha256" ] && cut -d' ' -f1 "$dir/plan/plan.sha256" || true)"
  deployed='null'
  [ ! -f "$dir/deploy/deployed.json" ] || deployed="$(jq -c '{"image": .image, "imageDigest": .imageDigest,
      "planSha256": .planSha256, "plannedGitSha": .plannedGitSha, "taskDefinitions": [.taskDefinitions[]? |
      {"family": .family, "revision": .revision, "taskDefinitionArn": .taskDefinitionArn}]}' "$dir/deploy/deployed.json")"
  jq -n --arg env "$env_name" --arg lbl "$label" --arg git "$(git -C "$SC_REPO_ROOT" rev-parse HEAD)" \
    --arg at "$(dc_utc_now)" --arg plan "$plan_sha" --argjson deployed "$deployed" --argjson sources "$index" \
    --argjson bytes "$bytes" \
    '{"schema": "scholarchain-evidence-index-v1", "environment": $env, "label": $lbl, "gatheredAt": $at,
      "gatheredAtGitSha": $git, "planSha256": (if $plan == "" then null else $plan end), "deployment": $deployed,
      "bytes": $bytes, "sources": $sources}' > "$dir/INDEX.json"
  dc_ok "GATHER sources=$(jq length <<< "$index") bytes=$bytes"
fi

# ------------------------------------------------------------------ seal
case "$dir" in /*) ;; *) sc_die "--dir must be an absolute path" ;; esac
dir="${dir%/}"
[ -d "$dir" ] || sc_die "not a directory: $dir"
! sc_is_inside_repo "$dir" || sc_die "evidence directories live outside the repository"
[ -z "$(find "$dir" -type l -print -quit)" ] || sc_die "$dir contains a symbolic link; refusing"
archive="$dir.tar.gz"
[ ! -e "$archive" ] && [ ! -e "$archive.sha256" ] || sc_die "archive already exists: $archive"
[ ! -e "$dir/SHA256SUMS" ] || sc_die "$dir/SHA256SUMS already exists (already sealed?)"

dc_step SEAL
(cd "$dir" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$dir/SHA256SUMS"
files="$(wc -l < "$dir/SHA256SUMS" | tr -d ' ')"
dc_ok "SEAL files=$files"

dc_step ARCHIVE
tar -C "$(dirname "$dir")" -czf "$archive" "$(basename "$dir")"
sha="$(sc_sha256 "$archive")"
printf '%s  %s\n' "$sha" "$(basename "$archive")" > "$archive.sha256"
dc_ok "ARCHIVE $archive sha256=$sha"

if [ -n "$upload" ]; then
  bucket="${upload#s3://}"; prefix="${bucket#*/}"; bucket="${bucket%%/*}"
  [ "$prefix" != "$bucket" ] || prefix=''
  key="${prefix:+$prefix/}$(basename "$archive")"
  if [ "$execute" = 0 ]; then
    sc_note "dry run: would upload s3://$bucket/$key and s3://$bucket/$key.sha256 (create-only)"
  else
    [ -n "${account:-}" ] || aws_ready
    # shellcheck disable=SC2034 # read by dc_awsj (lib/deploy-common.sh)
    DC_AWS_TIMEOUT=600
    dc_step UPLOAD
    for k in "$key" "$key.sha256"; do
      if dc_awsj s3api head-object --bucket "$bucket" --key "$k" --expected-bucket-owner "$account" > /dev/null 2>&1; then
        sc_die "s3://$bucket/$k already exists; archives are create-only"
      fi
    done
    dc_awsj s3api put-object --bucket "$bucket" --key "$key" --body "$archive" --expected-bucket-owner "$account" \
      --checksum-algorithm SHA256 --if-none-match '*' > /dev/null || dc_fail "UPLOAD put-object $key failed"
    dc_awsj s3api put-object --bucket "$bucket" --key "$key.sha256" --body "$archive.sha256" --expected-bucket-owner "$account" \
      --if-none-match '*' > /dev/null || dc_fail "UPLOAD put-object $key.sha256 failed"
    dc_ok "UPLOAD s3://$bucket/$key"
  fi
fi

printf 'DONE status=ARCHIVED dir=%s archive=%s sha256=%s files=%s uploaded=%s\n' "$dir" "$archive" "$sha" "$files" \
  "$([ -n "$upload" ] && [ "$execute" = 1 ] && echo yes || echo no)"
