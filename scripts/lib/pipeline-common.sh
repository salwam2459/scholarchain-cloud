# shellcheck shell=bash
# pipeline-common.sh - shared, AWS-free helpers for the Hadoop pipeline runners.
#
# Owner: infra-engineer (scripts/**). Sourced by scripts/run-bounded-pipeline.sh (EMR smoke run)
# and scripts/run-local-pipeline.sh (WSL local bounded run). Not executable on its own.
#
# Nothing in this file calls AWS, starts a JVM job, or writes outside the paths its caller passes.
# It provides: step markers, a strict KEY=VALUE run-configuration reader (never sourced or
# evaluated), value validators, the input manifest and its digest, run-ID computation through
# core's RunIdTool, and the HadoopPipeline -D argument builder. The configuration keys are listed
# in SC_CONFIG_KEYS and documented in infra/runs/hadoop-smoke.example.conf.

# Caller sets SC_TAG (for example '[run-bounded-pipeline]') before sourcing.
: "${SC_TAG:=[pipeline]}"

sc_step() { printf '==> %s %s\n' "$SC_TAG" "$*"; }
sc_note() { printf '    %s\n' "$*"; }
sc_warn() { printf '==> %s WARN: %s\n' "$SC_TAG" "$*" >&2; }
sc_die() { printf '==> %s REFUSED: %s\n' "$SC_TAG" "$*" >&2; exit 2; }

SC_LIB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SC_REPO_ROOT="$(cd "$SC_LIB_DIR/../.." && pwd)"
readonly SC_LIB_DIR SC_REPO_ROOT

# ------------------------------------------------------------------ run configuration

# Every key either runner accepts. Unknown keys are refused so a typo never silently falls back.
SC_CONFIG_KEYS=(
  # shared: pipeline, sample, inputs
  PIPELINE_SCOPE SAMPLE_LABEL MAX_INPUT_BYTES HADOOP_JAR HADOOP_CONF_XML
  SNAPSHOT SNAPSHOT_OPENALEX SNAPSHOT_CROSSREF SNAPSHOT_ORCID
  LOCAL_INPUT_ROOT INPUT_DBLP_XML INPUT_DBLP_DTD INPUT_OPENALEX INPUT_CROSSREF INPUT_ORCID
  INPUT_DOI_REQUESTS INPUT_STATUS_OPENALEX INPUT_STATUS_CROSSREF INPUT_STATUS_ORCID
  # EMR smoke run
  AWS_REGION AWS_PROFILE EXPECTED_ACCOUNT_ID EMR_CLUSTER_ID EMR_CLUSTER_NAME EMR_RELEASE_LABEL
  EMR_MAX_INSTANCES EMR_ALLOWED_INSTANCE_TYPES EMR_EXPECTED_IDLE_TIMEOUT_SECONDS
  EMR_CLUSTER_HOURLY_USD_ESTIMATE COST_BOUND_USD
  STEP_TIMEOUT_MINUTES MAX_WALL_MINUTES POLL_SECONDS AWS_CLI_TIMEOUT_SECONDS
  RAW_S3_URI ARTIFACTS_S3_URI OUTPUT_S3_URI EVIDENCE_ROOT
  # local WSL run
  LOCAL_OUTPUT_ROOT LOCAL_JAVA_HOME LOCAL_JAVA_XMX LOCAL_TIMEOUT_MINUTES LOCAL_SBT_TIMEOUT_MINUTES
)

declare -gA SC_CFG=()

# Characters a configuration value may contain. No whitespace, quotes, '$', '`', ';', '|', '&',
# '<', '>', '(', ')', or backslash: values are spliced into step JSON and -D arguments.
SC_SAFE_VALUE_RE='^[A-Za-z0-9._:/=+,@%~-]*$'

# sc_load_config <file>: reads KEY=VALUE lines into SC_CFG. Blank lines and '#' comments allowed.
sc_load_config() {
  local file="$1" line key value n=0 k known
  [ -f "$file" ] || sc_die "configuration file '$file' not found"
  while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    line="${line%$'\r'}"
    [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
    if [[ ! "$line" =~ ^([A-Z][A-Z0-9_]*)=(.*)$ ]]; then
      sc_die "$file:$n: expected KEY=VALUE"
    fi
    key="${BASH_REMATCH[1]}"
    value="${BASH_REMATCH[2]}"
    known=0
    for k in "${SC_CONFIG_KEYS[@]}"; do [ "$k" = "$key" ] && known=1 && break; done
    [ "$known" = 1 ] || sc_die "$file:$n: unknown key '$key'"
    [ -z "${SC_CFG[$key]+set}" ] || sc_die "$file:$n: duplicate key '$key'"
    [[ "$value" =~ $SC_SAFE_VALUE_RE ]] || sc_die "$file:$n: value of $key has characters outside [A-Za-z0-9._:/=+,@%~-]"
    SC_CFG[$key]="$value"
  done < "$file"
}

# sc_cfg <KEY>: prints the value; refuses when missing or empty.
sc_cfg() {
  local v="${SC_CFG[$1]:-}"
  [ -n "$v" ] || sc_die "configuration key $1 is required"
  printf '%s' "$v"
}

# sc_cfg_or <KEY> <default>
sc_cfg_or() { printf '%s' "${SC_CFG[$1]:-$2}"; }

# sc_uint <name> <value> <min> <max>: refuses unless value is an integer in [min, max].
sc_uint() {
  [[ "$2" =~ ^[0-9]+$ ]] || sc_die "$1 must be a non-negative integer, got '$2'"
  [ "$2" -ge "$3" ] && [ "$2" -le "$4" ] || sc_die "$1 must be between $3 and $4, got $2"
}

# sc_match <name> <value> <regex> <description>
sc_match() { [[ "$2" =~ $3 ]] || sc_die "$1 must be $4, got '$2'"; }

# sc_decimal <name> <value> <max>: non-negative decimal no greater than max.
sc_decimal() {
  [[ "$2" =~ ^[0-9]+(\.[0-9]+)?$ ]] || sc_die "$1 must be a non-negative decimal, got '$2'"
  awk -v v="$2" -v m="$3" 'BEGIN { exit !(v + 0 <= m + 0) }' || sc_die "$1 must be at most $3, got $2"
}

SC_SNAPSHOT_RE='^[A-Za-z0-9][A-Za-z0-9._-]*$'
SC_RUN_ID_RE='^run:v1:[0-9a-f]{64}$'
SC_S3_URI_RE='^s3://[a-z0-9][a-z0-9.-]{1,61}[a-z0-9](/[A-Za-z0-9._=+-]+)*$'

# sc_repo_path <name> <repo-relative path>: refuses absolute paths and '..'; prints the full path.
sc_repo_path() {
  local name="$1" rel="$2"
  case "$rel" in /* | [A-Za-z]:*) sc_die "$name must be relative to the repository root, got '$rel'" ;; esac
  [[ "/$rel/" == */../* ]] && sc_die "$name must not contain '..', got '$rel'"
  printf '%s/%s' "$SC_REPO_ROOT" "$rel"
}

# sc_is_inside_repo <absolute path>: 0 when the path is the repository or below it.
sc_is_inside_repo() {
  local p="$1"
  case "$p/" in "$SC_REPO_ROOT/"*) return 0 ;; esac
  return 1
}

# ------------------------------------------------------------------ hashing and identity

sc_sha256() { sha256sum -- "$1" | cut -d' ' -f1; }

sc_file_bytes() { wc -c < "$1" | tr -d '[:space:]'; }

# sc_nonce: 32 lowercase hex characters from the OS random source.
sc_nonce() {
  local n
  if command -v openssl >/dev/null 2>&1; then
    n="$(openssl rand -hex 16 | tr -d '\r\n')"
  else
    n="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
  fi
  [[ "$n" =~ ^[0-9a-f]{32}$ ]] || sc_die "could not generate a 32-hex nonce"
  printf '%s' "$n"
}

# sc_git_state: sets SC_GIT_SHA (full) and SC_GIT_DIRTY (0 or 1).
sc_git_state() {
  SC_GIT_SHA="$(git -C "$SC_REPO_ROOT" rev-parse HEAD 2>/dev/null)" || sc_die "not a git checkout: $SC_REPO_ROOT"
  if [ -n "$(git -C "$SC_REPO_ROOT" status --porcelain 2>/dev/null)" ]; then SC_GIT_DIRTY=1; else SC_GIT_DIRTY=0; fi
}

# sc_code_version: 'git-<sha12>' or 'git-<sha12>-dirty'.
sc_code_version() {
  local v="git-${SC_GIT_SHA:0:12}"
  [ "$SC_GIT_DIRTY" = 1 ] && v="$v-dirty"
  printf '%s' "$v"
}

# sc_run_token <run id>: the path form of a run ID (':' replaced by '-').
sc_run_token() { printf '%s' "${1//:/-}"; }

# sc_compute_run_id <classpath> <stage> <code version> <input digest> <config digest> <nonce>
# Runs core's RunIdTool (no clock, no randomness). Sets SC_RUN_ID and SC_RUN_FINGERPRINT.
# Returns 1 (without exiting) when java or the tool is unavailable, so a dry run can continue.
sc_compute_run_id() {
  local cp="$1" out
  command -v java >/dev/null 2>&1 || return 1
  out="$(cd "$SC_REPO_ROOT" && java -cp "$cp" scholarchain.hadoop.jobs.RunIdTool "$2" "$3" "$4" "$5" "$6" 2>&1 | tr -d '\r')" || return 1
  SC_RUN_ID="$(printf '%s\n' "$out" | sed -n 's/^runId=//p')"
  SC_RUN_FINGERPRINT="$(printf '%s\n' "$out" | sed -n 's/^fingerprint=//p')"
  [[ "$SC_RUN_ID" =~ $SC_RUN_ID_RE ]] || return 1
}

# ------------------------------------------------------------------ inputs and manifest

# Input kinds in a fixed order: kind, configuration key, HadoopPipeline property, scope.
SC_INPUT_KINDS=(
  "dblp-xml|INPUT_DBLP_XML|scholarchain.hadoop.dblp.input|teams"
  "dblp-dtd|INPUT_DBLP_DTD|scholarchain.hadoop.dblp.dtd|teams"
  "openalex|INPUT_OPENALEX|scholarchain.hadoop.j02.openalex.input|full"
  "crossref|INPUT_CROSSREF|scholarchain.hadoop.j02.crossref.input|full"
  "orcid|INPUT_ORCID|scholarchain.hadoop.j02.orcid.input|full"
  "doi-requests|INPUT_DOI_REQUESTS|scholarchain.hadoop.j02.doi-requests.input|full"
  "status-openalex|INPUT_STATUS_OPENALEX|scholarchain.hadoop.j02.fetch-status.openalex.input|full"
  "status-crossref|INPUT_STATUS_CROSSREF|scholarchain.hadoop.j02.fetch-status.crossref.input|full"
  "status-orcid|INPUT_STATUS_ORCID|scholarchain.hadoop.j02.fetch-status.orcid.input|full"
)
SC_MAX_DBLP_INPUTS=16 # HadoopKeys.MaxDblpInputs in modules/hadoop

# Parallel arrays describing every input file, in manifest order.
SC_IN_KIND=() SC_IN_PROP=() SC_IN_REL=() SC_IN_ABS=() SC_IN_SHA=() SC_IN_BYTES=()
SC_IN_TOTAL_BYTES=0

# sc_kind_in_scope <kind scope> <pipeline scope>
sc_kind_in_scope() { [ "$1" = teams ] || [ "$2" = full ]; }

# sc_collect_inputs <pipeline scope> <input root (absolute)> <max bytes>
# Fills the SC_IN_* arrays. Refuses missing files, '..', duplicates within a kind, a file listed
# under two kinds (J02 refuses that), more than 16 DBLP files, no DTD or more than one DTD, and a
# total size above the bound.
sc_collect_inputs() {
  local scope="$1" root="$2" max="$3" spec kind key prop kscope list rel abs sha bytes i
  local -A seen_sha=()
  [ -d "$root" ] || sc_die "LOCAL_INPUT_ROOT '$root' is not a directory"
  for spec in "${SC_INPUT_KINDS[@]}"; do
    IFS='|' read -r kind key prop kscope <<< "$spec"
    list="${SC_CFG[$key]:-}"
    if ! sc_kind_in_scope "$kscope" "$scope"; then
      [ -z "$list" ] || sc_warn "$key is ignored for PIPELINE_SCOPE=$scope"
      continue
    fi
    [ -n "$list" ] || sc_die "$key is required for PIPELINE_SCOPE=$scope"
    local -a files=()
    IFS=',' read -r -a files <<< "$list"
    [ "${#files[@]}" -ge 1 ] || sc_die "$key lists no file"
    [ "$kind" != dblp-dtd ] || [ "${#files[@]}" -eq 1 ] || sc_die "$key must list exactly one dblp.dtd"
    [ "$kind" != dblp-xml ] || [ "${#files[@]}" -le "$SC_MAX_DBLP_INPUTS" ] || sc_die "$key lists more than $SC_MAX_DBLP_INPUTS files"
    for rel in "${files[@]}"; do
      [ -n "$rel" ] || sc_die "$key has an empty list element"
      case "$rel" in /* | [A-Za-z]:*) sc_die "$key: '$rel' must be relative to LOCAL_INPUT_ROOT" ;; esac
      [[ "/$rel/" == */../* ]] && sc_die "$key: '$rel' must not contain '..'"
      abs="$root/$rel"
      [ -f "$abs" ] || sc_die "$key: input file not found: $abs"
      sha="$(sc_sha256 "$abs")"
      bytes="$(sc_file_bytes "$abs")"
      if [ -n "${seen_sha[$sha]:-}" ]; then
        sc_die "$key: '$rel' has the same content as an earlier input (${seen_sha[$sha]}); each input must be distinct"
      fi
      seen_sha[$sha]="$kind:$rel"
      SC_IN_KIND+=("$kind") SC_IN_PROP+=("$prop") SC_IN_REL+=("$rel") SC_IN_ABS+=("$abs")
      SC_IN_SHA+=("$sha") SC_IN_BYTES+=("$bytes")
      SC_IN_TOTAL_BYTES=$((SC_IN_TOTAL_BYTES + bytes))
    done
  done
  [ "$SC_IN_TOTAL_BYTES" -le "$max" ] || sc_die "inputs total $SC_IN_TOTAL_BYTES bytes, above MAX_INPUT_BYTES=$max"
  i="${#SC_IN_KIND[@]}"
  [ "$i" -ge 2 ] || sc_die "no inputs collected"
}

# sc_write_manifest <file>: 'scholarchain-input-manifest-v1' then one line per input:
# <sha256> <bytes> <kind> <path relative to LOCAL_INPUT_ROOT>. Its sha256 is the input digest.
sc_write_manifest() {
  local file="$1" i
  {
    printf '# scholarchain-input-manifest-v1\n'
    for i in "${!SC_IN_KIND[@]}"; do
      printf '%s %s %s %s\n' "${SC_IN_SHA[$i]}" "${SC_IN_BYTES[$i]}" "${SC_IN_KIND[$i]}" "${SC_IN_REL[$i]}"
    done
  } > "$file"
}

# ------------------------------------------------------------------ HadoopPipeline arguments

# sc_pipeline_defines <scope> <run id> <output root> <uri-for-input-index function>
# Fills SC_DEFINES with '-D' 'key=value' pairs. The function is called with an input index and
# prints that input's URI (file://... locally, s3://... on EMR). Inputs of one property are joined
# with commas in manifest order.
sc_pipeline_defines() {
  local scope="$1" run_id="$2" out_root="$3" uri_fn="$4" i prop
  local -A joined=()
  local -a order=()
  SC_DEFINES=(
    -D "scholarchain.hadoop.pipeline.scope=$scope"
    -D "scholarchain.run-id=$run_id"
    -D "scholarchain.snapshot=$(sc_cfg SNAPSHOT)"
    -D "scholarchain.hadoop.output-root=$out_root"
  )
  if [ "$scope" = full ]; then
    SC_DEFINES+=(
      -D "scholarchain.hadoop.snapshot.openalex=$(sc_cfg SNAPSHOT_OPENALEX)"
      -D "scholarchain.hadoop.snapshot.crossref=$(sc_cfg SNAPSHOT_CROSSREF)"
      -D "scholarchain.hadoop.snapshot.orcid=$(sc_cfg SNAPSHOT_ORCID)"
    )
  fi
  for i in "${!SC_IN_KIND[@]}"; do
    prop="${SC_IN_PROP[$i]}"
    if [ -z "${joined[$prop]+set}" ]; then
      order+=("$prop")
      joined[$prop]="$("$uri_fn" "$i")"
    else
      joined[$prop]="${joined[$prop]},$("$uri_fn" "$i")"
    fi
  done
  for prop in "${order[@]}"; do SC_DEFINES+=(-D "$prop=${joined[$prop]}"); done
}

# sc_validate_shared_config: checks the keys both runners use. Sets SC_SCOPE.
sc_validate_shared_config() {
  SC_SCOPE="$(sc_cfg PIPELINE_SCOPE)"
  case "$SC_SCOPE" in teams | full) ;; *) sc_die "PIPELINE_SCOPE must be 'teams' or 'full', got '$SC_SCOPE'" ;; esac
  sc_match SNAPSHOT "$(sc_cfg SNAPSHOT)" "$SC_SNAPSHOT_RE" "a snapshot label [A-Za-z0-9][A-Za-z0-9._-]*"
  if [ "$SC_SCOPE" = full ]; then
    local k
    for k in SNAPSHOT_OPENALEX SNAPSHOT_CROSSREF SNAPSHOT_ORCID; do
      sc_match "$k" "$(sc_cfg "$k")" "$SC_SNAPSHOT_RE" "a snapshot label"
    done
  fi
  sc_match SAMPLE_LABEL "$(sc_cfg SAMPLE_LABEL)" '^[A-Za-z0-9][A-Za-z0-9._=+,-]*$' "a sample label"
  # 2 GiB is the absolute ceiling for a "bounded sample" run; the configured bound is usually far lower.
  sc_uint MAX_INPUT_BYTES "$(sc_cfg MAX_INPUT_BYTES)" 1 2147483648
}
