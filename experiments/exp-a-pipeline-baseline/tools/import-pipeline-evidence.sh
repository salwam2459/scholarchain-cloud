#!/usr/bin/env bash
# import-pipeline-evidence.sh - turn the evidence of ONE Experiment A attempt into a write-once
# experiment run: experiments/exp-a-pipeline-baseline/runs/<runId>/raw/.
#
# Owner: experiment-engineer (experiments/**). AWS-FREE: reads local directories and git only.
# Why it exists: scripts/run-experiment.sh refuses pipeline kinds (Phase 13 human decision).
#   deploy-engineer runs scripts/run-bounded-pipeline.sh (/run-pipeline); experiment-engineer then
#   collects that run's evidence. This script is that collection step.
#
# USAGE
#   bash experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh --phase NN \
#     [--hadoop-attempt <dir>] [--spark-attempt <dir>] [--metrics-dir <dir>] [--note <text>]...
#   <dir> is an attempt directory <EVIDENCE_ROOT>/<token>/attempt-<UTC>/ written by
#   run-bounded-pipeline.sh. --metrics-dir is the metrics/ directory of an archive-evidence.sh
#   --gather run (read-only CloudWatch export). --note records a failure that left no evidence
#   (for example "spark run refused before EVIDENCE: <reason>"). At least one attempt or note.
#   A missing attempt is a recorded failure, never a silent omission.
#   TEST ONLY: --repo <dir> --no-approval-check (dir must not be this checkout) skips the gate
#   check and records approval.verified=false.
#
# WHAT IT DOES
#   1 approval: experiments/_contract/validate-experiment-manifest.sh --phase NN --check-repo
#     (approved, checksum matches the gate line, commit rule, clean tree).
#   2 run ID: exp-a-pipeline-baseline.<first attempt stamp>.<h12>, h12 = first 12 hex of
#     sha256("scholarchain-experiment-pipeline-import-v1\n<manifestSha>\n<hadoop stamp|none>\n
#     <spark stamp|none>\n"). Deterministic: the same evidence gives the same ID, and an existing
#     run directory is refused, so evidence is never imported twice.
#   3 copies each attempt byte for byte (cp -R; symbolic links refused) to raw/hadoop/ and
#     raw/spark/, the metrics to raw/metrics/, and the manifest to raw/manifest.json.
#   4 checks (each recorded with its result; a failed check is a failure, never a refusal, so the
#     data is kept): run-config.conf equals the committed runConfigPaths file at HEAD and its sha256
#     equals configFileSha256; pinned inputs (expected-inputs.tsv) match input-manifest.txt; both
#     summaries name one cluster; instances <= limits.emrMaxCapacityUnits; step states; timeouts;
#     step durations <= workload.maxWallMinutes; summed cost estimate <= limits.costBoundUsd.
#   5 raw/import-record.json (noclobber), raw/SHA256SUMS over every file, chmod -R a-w raw/.
#   Outcome: succeeded (both attempts present, every check passed), partial (evidence present but
#   a check failed or one attempt missing), failed (no step completed).
# NEVER: contact AWS, edit or delete an existing raw file, overwrite a run directory, drop a failed
#   attempt, or read credentials.
# EXIT: 0 imported (whatever the outcome; read import-record.json), 2 refused (nothing written).
set -euo pipefail

readonly EXP_ID='exp-a-pipeline-baseline'
readonly RECORD_SCHEMA='scholarchain-experiment-pipeline-import-v1'
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script_path="$here/$(basename "${BASH_SOURCE[0]}")"
repo="$(cd "$here/../../.." && pwd)"
self_repo="$repo"

die() { printf 'REFUSED: %s\n' "$*" >&2; exit 2; }
note() { printf '  %s\n' "$*"; }

phase='' hadoop='' spark='' metrics='' no_approval=0
notes=()
while [ "$#" -gt 0 ]; do
  case "$1" in
    --phase) phase="${2:-}"; shift 2 ;;
    --hadoop-attempt) hadoop="${2:-}"; shift 2 ;;
    --spark-attempt) spark="${2:-}"; shift 2 ;;
    --metrics-dir) metrics="${2:-}"; shift 2 ;;
    --note) notes+=("${2:-}"); shift 2 ;;
    --repo) repo="$(cd "${2:-.}" && pwd)"; shift 2 ;;
    --no-approval-check) no_approval=1; shift ;;
    -h | --help) sed -n '2,/^set -euo pipefail$/p' "$script_path" | sed '$d' | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
for t in jq git sha256sum date find sort cmp; do command -v "$t" > /dev/null 2>&1 || die "'$t' is not installed"; done
[ "${BASH_VERSINFO[0]}" -ge 4 ] || die "bash 4 or later is required"
[[ "$phase" =~ ^[0-9]{2}$ ]] || die "--phase NN is required (two digits)"
[ -n "$hadoop$spark" ] || [ "${#notes[@]}" -gt 0 ] || die "give --hadoop-attempt, --spark-attempt, or --note"
# The ScholarChain repository is identified by its root commit; a throwaway test repository has
# another root, so the approval bypass can never be used on a real checkout or clone.
readonly PROJECT_ROOT_COMMIT='74a795febcb9a1515ee31e56e787c64d37416c7a'
if [ "$no_approval" = 1 ]; then
  roots="$(git -C "$repo" rev-list --max-parents=0 HEAD 2>/dev/null || true)"
  if [ "$repo" = "$self_repo" ] && [ -z "$roots" ] || grep -qx "$PROJECT_ROOT_COMMIT" <<< "$roots"; then
    die "--no-approval-check is for tests only and needs --repo pointing at a throwaway repository"
  fi
fi

M_REL="experiments/$EXP_ID/manifest.json"
M="$repo/$M_REL"
VALIDATOR="$repo/experiments/_contract/validate-experiment-manifest.sh"
[ -f "$M" ] || die "no manifest at $M_REL"
attempt_ok() { # <dir> <label>
  [ -d "$1" ] || die "$2 attempt directory not found: $1"
  [ -z "$(find "$1" -type l -print -quit)" ] || die "$2 attempt contains a symbolic link; refused"
  case "$(cd "$1" && pwd)/" in "$repo"/experiments/*) die "$2 attempt is inside experiments/; give the original evidence directory" ;; esac
}
[ -z "$hadoop" ] || attempt_ok "$hadoop" hadoop
[ -z "$spark" ] || attempt_ok "$spark" spark
[ -z "$metrics" ] || attempt_ok "$metrics" metrics

# ------------------------------------------------------------------ 1 approval
gate_rel="docs/agent-runs/phase-$phase/human-gate.md"
if [ "$no_approval" = 0 ]; then
  out="$(cd "$repo" && bash "$VALIDATOR" --phase "$phase" --check-repo "$M_REL" 2>&1)" || {
    printf '%s\n' "$out" | sed 's/^/    /' >&2
    die "the validator refused the manifest (see above); no run directory was created"
  }
  approval_verified=true
else
  approval_verified=false
fi
manifest_sha="$(cd "$repo" && bash "$VALIDATOR" --checksum "$M_REL")"
head_sha="$(git -C "$repo" rev-parse HEAD)"
gate_blob="$(git -C "$repo" rev-parse "HEAD:$gate_rel" 2>/dev/null || echo none)"

# ------------------------------------------------------------------ 2 run ID
stamp_of() { local b; b="$(basename "$1")"; [[ "$b" =~ ^attempt-([0-9]{8}T[0-9]{6}Z)$ ]] || die "not an attempt directory name: $b"; printf '%s' "${BASH_REMATCH[1]}"; }
h_stamp=none s_stamp=none
[ -z "$hadoop" ] || h_stamp="$(stamp_of "$hadoop")"
[ -z "$spark" ] || s_stamp="$(stamp_of "$spark")"
first="$(printf '%s\n%s\n' "$h_stamp" "$s_stamp" | grep -v '^none$' | LC_ALL=C sort | head -n 1 || true)"
[ -n "$first" ] || first="$(date -u +%Y%m%dT%H%M%SZ)"
h12="$(printf '%s\n%s\n%s\n%s\n' "$RECORD_SCHEMA" "$manifest_sha" "$h_stamp" "$s_stamp" | sha256sum | cut -c1-12)"
run_id="$EXP_ID.$first.$h12"
run_dir="$repo/experiments/$EXP_ID/runs/$run_id"
RAW="$run_dir/raw"
[ ! -e "$run_dir" ] || die "run directory already exists: experiments/$EXP_ID/runs/$run_id (evidence already imported)"

# ------------------------------------------------------------------ 3 copy (write-once)
mkdir -p -- "$repo/experiments/$EXP_ID/runs"
mkdir -- "$run_dir"
mkdir -- "$RAW"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
: > "$work/checks.jsonl"
: > "$work/failures.jsonl"
now() { date -u +%Y-%m-%dT%H:%M:%SZ; }
failure() { jq -nc --arg at "$(now)" --arg s "$1" --arg m "${2:0:2000}" '{at: $at, step: $s, message: $m}' >> "$work/failures.jsonl"; }
check() { # <name> <passed true|false> <detail>
  jq -nc --arg n "$1" --argjson p "$2" --arg d "${3:0:2000}" '{name: $n, passed: $p, detail: $d}' >> "$work/checks.jsonl"
  [ "$2" = true ] || failure "CHECK" "$1: $3"
}
for n in "${notes[@]}"; do failure "NOTE" "$n"; done
[ -n "$hadoop" ] && cp -R -- "$hadoop" "$RAW/hadoop" || failure "COPY" "no Hadoop attempt was imported"
[ -n "$spark" ] && cp -R -- "$spark" "$RAW/spark" || failure "COPY" "no Spark attempt was imported"
: > "$work/limitations.jsonl"
# CloudWatch is secondary evidence (the measurements come from the pipeline counters and step
# records), so its absence is a recorded limitation, not a failure.
[ -n "$metrics" ] && cp -R -- "$metrics" "$RAW/metrics" ||
  jq -nc '"no CloudWatch metrics export was imported; emrClusterMetrics is absent for this run"' >> "$work/limitations.jsonl"
cp -- "$M" "$RAW/manifest.json"
cp -- "$repo/experiments/$EXP_ID/expected-inputs.tsv" "$RAW/expected-inputs.tsv"

# ------------------------------------------------------------------ 4 checks
kv() { [ -f "$1" ] || return 0; sed -n "s/^$2=//p" "$1" | head -n 1; } # <run-summary.txt> <key>; empty when absent
lim() { jq -r --arg k "$1" '.limits[$k]' "$M"; }
max_wall="$(jq -r .workload.maxWallMinutes "$M")"
mapfile -t cfg_paths < <(jq -r '.workload.runConfigPaths[]' "$M")
cluster_ids=() cost_sum=0 step_rows='[]'
for arm in hadoop spark; do
  d="$RAW/$arm"
  idx=0; [ "$arm" = hadoop ] || idx=1
  [ -d "$d" ] || continue
  s="$d/run-summary.txt"
  if [ ! -f "$s" ]; then check "$arm.summary-present" false "run-summary.txt missing (the attempt ended before SUMMARY)"; continue; fi
  check "$arm.summary-present" true "run-summary.txt present"
  want_schema=scholarchain-emr-smoke-run-v1; [ "$arm" = hadoop ] || want_schema=scholarchain-emr-spark-run-v1
  [ "$(kv "$s" schema)" = "$want_schema" ] && check "$arm.summary-schema" true "$want_schema" ||
    check "$arm.summary-schema" false "schema is '$(kv "$s" schema)', expected $want_schema"
  # run configuration: committed bytes and recorded checksum
  cfg_rel="${cfg_paths[$idx]:-}"
  if [ -n "$cfg_rel" ] && [ -f "$d/run-config.conf" ] && git -C "$repo" show "HEAD:$cfg_rel" > "$work/$arm.conf" 2>/dev/null; then
    cmp -s "$work/$arm.conf" "$d/run-config.conf" && check "$arm.config-committed" true "run-config.conf equals HEAD:$cfg_rel" ||
      check "$arm.config-committed" false "run-config.conf differs from HEAD:$cfg_rel"
  else
    check "$arm.config-committed" false "run-config.conf or HEAD:$cfg_rel missing"
  fi
  got=''; [ ! -f "$d/run-config.conf" ] || got="$(sha256sum "$d/run-config.conf" | cut -c1-64)"
  [ -n "$got" ] && [ "$got" = "$(kv "$s" configFileSha256)" ] && check "$arm.config-sha256" true "$got" ||
    check "$arm.config-sha256" false "sha256 of run-config.conf '$got' vs configFileSha256 '$(kv "$s" configFileSha256)'"
  # state, timeout, interruption
  st="$(kv "$s" pipelineStepState)"
  [ "$st" = COMPLETED ] && check "$arm.step-state" true "$st" || check "$arm.step-state" false "pipelineStepState=$st"
  [ "$(kv "$s" timedOut)" = 0 ] && check "$arm.not-timed-out" true "timedOut=0" || check "$arm.not-timed-out" false "timedOut=$(kv "$s" timedOut)"
  [ "$(kv "$s" interrupted)" = 0 ] && check "$arm.not-interrupted" true "interrupted=0" || check "$arm.not-interrupted" false "interrupted=$(kv "$s" interrupted)"
  # capacity
  inst="$(kv "$s" instances)"
  [[ "$inst" =~ ^[0-9]+$ ]] && [ "$inst" -le "$(lim emrMaxCapacityUnits)" ] && check "$arm.capacity" true "instances=$inst" ||
    check "$arm.capacity" false "instances='$inst' vs emrMaxCapacityUnits=$(lim emrMaxCapacityUnits)"
  cluster_ids+=("$(kv "$s" clusterId)")
  c="$(kv "$s" costEstimateUsd)"
  [[ "$c" =~ ^[0-9]+(\.[0-9]+)?$ ]] && cost_sum="$(awk -v a="$cost_sum" -v b="$c" 'BEGIN { printf "%.2f", a + b }')" ||
    failure "COST" "$arm costEstimateUsd unreadable: '$c'"
  # code: the run's HEAD must satisfy the commit rule against code.commitSha
  run_git="$(kv "$s" gitSha)"; want="$(jq -r .code.commitSha "$M")"
  if [ "$run_git" = "$want" ]; then
    check "$arm.commit" true "gitSha equals code.commitSha"
  elif git -C "$repo" merge-base --is-ancestor "$want" "$run_git" 2>/dev/null &&
       [ -z "$(git -C "$repo" diff --no-renames --name-only "$want" "$run_git" | grep -vE '^(experiments/|docs/agent-runs/|releases/)' || true)" ] &&
       [ -z "$(git -C "$repo" diff --no-renames --name-only "$want" "$run_git" | grep -E '^experiments/_contract/' || true)" ]; then
    check "$arm.commit" true "gitSha $run_git descends from code.commitSha with only experiment or evidence changes"
  else
    check "$arm.commit" false "gitSha '$run_git' does not satisfy the commit rule against code.commitSha $want"
  fi
  # step records: timeline durations
  for f in "$d"/steps/*.json; do
    [ -f "$f" ] || { check "$arm.step-records" false "no steps/*.json"; break; }
    row="$(jq -c --arg arm "$arm" '.Step | {arm: $arm, id: .Id, name: .Name, state: .Status.State,
      start: (.Status.Timeline.StartDateTime // null), end: (.Status.Timeline.EndDateTime // null),
      failure: (.Status.FailureDetails // null)}' "$f" 2>/dev/null)" || { failure "STEPS" "unreadable step record $(basename "$f")"; continue; }
    st0="$(jq -r .start <<< "$row")"; en0="$(jq -r .end <<< "$row")"; dur=null
    if [ "$st0" != null ] && [ "$en0" != null ]; then
      dur=$(( $(date -u -d "$en0" +%s) - $(date -u -d "$st0" +%s) ))
      [ "$dur" -le $((max_wall * 60)) ] || failure "DURATION" "$arm step $(jq -r .id <<< "$row") took ${dur}s, above maxWallMinutes=$max_wall"
      st0="$(date -u -d "$st0" +%Y-%m-%dT%H:%M:%SZ)"; en0="$(date -u -d "$en0" +%Y-%m-%dT%H:%M:%SZ)"
    fi
    [ "$(jq -r .state <<< "$row")" = COMPLETED ] || failure "STEPS" "$arm step $(jq -r .id <<< "$row") ended $(jq -r .state <<< "$row")"
    step_rows="$(jq -c --argjson r "$row" --arg s "$st0" --arg e "$en0" --argjson dur "$dur" \
      '. + [$r + {startUtc: (if $s == "null" then null else $s end), endUtc: (if $e == "null" then null else $e end), durationSeconds: $dur}]' <<< "$step_rows")"
  done
done
# pinned inputs (Hadoop arm only)
if [ -f "$RAW/hadoop/input-manifest.txt" ]; then
  while IFS=$'\t' read -r p sha bytes _ref; do
    case "$p" in '#'* | path | '') continue ;; esac
    line="$(awk -v p="$p" '$4 == p { print $1 " " $2 }' "$RAW/hadoop/input-manifest.txt")"
    if [ -z "$line" ]; then check "input:$p" false "not in input-manifest.txt"; continue; fi
    gsha="${line%% *}"; gbytes="${line##* }"
    if [ "$gsha" = "$sha" ] && { [ "$bytes" = - ] || [ "$bytes" = "$gbytes" ]; }; then check "input:$p" true "sha256 and bytes match"
    else check "input:$p" false "got sha256 $gsha bytes $gbytes, expected $sha bytes $bytes"; fi
  done < "$RAW/expected-inputs.tsv"
fi
uniq_clusters="$(printf '%s\n' "${cluster_ids[@]:-}" | sed '/^$/d' | LC_ALL=C sort -u)"
if [ "${#cluster_ids[@]}" -gt 0 ]; then
  [ "$(printf '%s\n' "$uniq_clusters" | sed '/^$/d' | wc -l | tr -d ' ')" = 1 ] && check "one-cluster" true "$uniq_clusters" ||
    check "one-cluster" false "clusters: $(printf '%s ' $uniq_clusters)"
fi
awk -v a="$cost_sum" -v b="$(lim costBoundUsd)" 'BEGIN { exit !(a + 0 <= b + 0) }' && check "cost-bound" true "estimate sum $cost_sum <= $(lim costBoundUsd)" ||
  check "cost-bound" false "estimate sum $cost_sum > costBoundUsd $(lim costBoundUsd)"

# ------------------------------------------------------------------ 5 record and seal
completed="$(jq '[.[] | select(.state == "COMPLETED")] | length' <<< "$step_rows")"
if [ ! -s "$work/failures.jsonl" ]; then outcome=succeeded
elif [ "$completed" -gt 0 ]; then outcome=partial
else outcome=failed; fi
started="$(jq -r '[.[] | .startUtc | select(. != null)] | sort | .[0] // "unknown"' <<< "$step_rows")"
ended="$(jq -r '[.[] | .endUtc | select(. != null)] | sort | .[-1] // "unknown"' <<< "$step_rows")"
region="$(kv "$RAW/hadoop/run-summary.txt" region)"; [ -n "$region" ] || region="$(kv "$RAW/spark/run-summary.txt" region)"
set -o noclobber
jq -S -n --arg schema "$RECORD_SCHEMA" --arg rid "$run_id" --arg eid "$EXP_ID" --slurpfile m "$M" \
  --arg mpath "$M_REL" --arg msha "$manifest_sha" --arg phase "phase-$phase" --arg gate "$gate_rel" --arg blob "$gate_blob" \
  --argjson verified "$approval_verified" --arg head "$head_sha" --arg region "${region:-unknown}" \
  --arg clusters "$uniq_clusters" --arg started "$started" --arg ended "$ended" --arg outcome "$outcome" \
  --arg hstamp "$h_stamp" --arg sstamp "$s_stamp" --arg cost "$cost_sum" --arg imported "$(now)" \
  --argjson steps "$step_rows" --slurpfile checks "$work/checks.jsonl" --slurpfile failures "$work/failures.jsonl" \
  --slurpfile limitations "$work/limitations.jsonl" \
  --arg vbash "${BASH_VERSINFO[0]}.${BASH_VERSINFO[1]}" --arg vjq "$(jq --version)" \
  --arg selfsha "$(sha256sum "$script_path" | cut -c1-64)" \
  '{schemaVersion: $schema, runId: $rid, experimentId: $eid, kind: $m[0].kind,
    manifest: {path: $mpath, sha256: $msha},
    approval: ($m[0].approval + {phase: $phase, gateFile: $gate, gateFileBlobSha: $blob, verified: $verified}),
    code: {commitSha: $m[0].code.commitSha, headShaAtImport: $head},
    environment: $m[0].target.environment, region: $region,
    clusterIds: ($clusters | split("\n") | map(select(. != ""))),
    datasetSnapshot: $m[0].dataset.snapshot, limitsApplied: $m[0].limits, workload: $m[0].workload,
    startedAt: $started, endedAt: $ended,
    timeSource: "EMR step timeline (AWS service clock, UTC); import time from the local clock",
    attempts: {hadoop: $hstamp, spark: $sstamp},
    steps: $steps, estimatedCostUsdSum: $cost,
    checks: $checks, failures: $failures, limitations: $limitations, outcome: $outcome, importedAt: $imported,
    toolVersions: {bash: $vbash, jq: $vjq, importScriptSha256: $selfsha}}' > "$RAW/import-record.json"
(cd "$RAW" && LC_ALL=C find . -type f ! -name SHA256SUMS -print0 | LC_ALL=C sort -z | xargs -0 -r sha256sum) > "$RAW/SHA256SUMS"
set +o noclobber
chmod -R a-w "$RAW"
printf 'run_id=%s\n' "$run_id"
printf 'raw=experiments/%s/runs/%s/raw/\n' "$EXP_ID" "$run_id"
printf 'outcome=%s failures=%s checks=%s\n' "$outcome" "$(wc -l < "$work/failures.jsonl" | tr -d ' ')" "$(wc -l < "$work/checks.jsonl" | tr -d ' ')"
printf 'DONE status=IMPORTED run_id=%s outcome=%s\n' "$run_id" "$outcome"
