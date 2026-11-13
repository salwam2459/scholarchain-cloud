# shellcheck shell=bash
# pipeline-common.sh - shared, AWS-free helpers for the Hadoop and Spark pipeline runners.
#
# Owner: infra-engineer (scripts/**). Sourced by scripts/run-bounded-pipeline.sh (EMR runs) and
# scripts/run-local-pipeline.sh (WSL local bounded Hadoop run). Not executable on its own.
#
# Nothing in this file calls AWS, starts a JVM job, or writes outside the paths its caller passes.
# It provides: step markers, a strict KEY=VALUE run-configuration reader (never sourced or
# evaluated), value validators, the input manifest and its digest, run-ID computation through
# core's RunIdTool, the HadoopPipeline -D argument builder, and for the Spark collaboration run the
# input-tree collector and a static check of the Spark job's HOCON file. The Hadoop configuration
# keys are listed in SC_CONFIG_KEYS (infra/runs/hadoop-smoke.example.conf), the Spark run keys in
# SC_SPARK_RUN_KEYS (infra/runs/spark-collaboration.example.conf).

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

# Every key of a Spark collaboration run configuration (run-bounded-pipeline.sh --pipeline spark).
# A separate set, so a Spark file is refused by the Hadoop runners and a Hadoop file by Spark mode.
SC_SPARK_RUN_KEYS=(
  # run and inputs
  SAMPLE_LABEL SNAPSHOT MAX_INPUT_BYTES SPARK_JAR SPARK_JOB_CONFIG
  SPARK_LOCAL_HADOOP_EXPORT SPARK_LOCAL_ER_DECISIONS SPARK_PATH_BENCHMARKS
  # Spark resource bounds
  SPARK_DRIVER_MEMORY SPARK_EXECUTOR_MEMORY SPARK_EXECUTOR_CORES
  SPARK_MAX_EXECUTORS SPARK_CHECKPOINT_URI
  # EMR (same meaning as in the Hadoop smoke run)
  AWS_REGION AWS_PROFILE EXPECTED_ACCOUNT_ID EMR_CLUSTER_ID EMR_CLUSTER_NAME EMR_RELEASE_LABEL
  EMR_MAX_INSTANCES EMR_ALLOWED_INSTANCE_TYPES EMR_EXPECTED_IDLE_TIMEOUT_SECONDS
  EMR_CLUSTER_HOURLY_USD_ESTIMATE COST_BOUND_USD
  STEP_TIMEOUT_MINUTES MAX_WALL_MINUTES POLL_SECONDS AWS_CLI_TIMEOUT_SECONDS
  RAW_S3_URI ARTIFACTS_S3_URI OUTPUT_S3_URI EVIDENCE_ROOT
)

declare -gA SC_CFG=()

# Characters a configuration value may contain. No whitespace, quotes, '$', '`', ';', '|', '&',
# '<', '>', '(', ')', or backslash: values are spliced into step JSON and -D arguments.
SC_SAFE_VALUE_RE='^[A-Za-z0-9._:/=+,@%~-]*$'

# sc_load_config <file> [key-array name]: reads KEY=VALUE lines into SC_CFG. Blank lines and '#'
# comments allowed. Only keys of the named array (default SC_CONFIG_KEYS) are accepted.
sc_load_config() {
  local file="$1" line key value n=0 k known
  local -n sc_keys="${2:-SC_CONFIG_KEYS}"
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
    for k in "${sc_keys[@]}"; do [ "$k" = "$key" ] && known=1 && break; done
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

# ------------------------------------------------------------------ Spark collaboration run

# sc_local_path <name> <path>: an absolute path (Linux or C:/ form) as given, or a path relative to
# the repository root. Refuses '..' and empty values; prints the full path.
sc_local_path() {
  local name="$1" p="$2"
  [ -n "$p" ] || sc_die "$name is empty"
  [[ "/$p/" == */../* ]] && sc_die "$name must not contain '..', got '$p'"
  case "$p" in
    /* | [A-Za-z]:/*)
      if command -v cygpath >/dev/null 2>&1; then p="$(cygpath -u "$p")"; fi
      printf '%s' "${p%/}"
      ;;
    *) sc_repo_path "$name" "${p%/}" ;;
  esac
}

# Relative paths of staged files: they become S3 key suffixes and step arguments.
SC_SAFE_REL_RE='^[A-Za-z0-9._=+-]+(/[A-Za-z0-9._=+-]+)*$'

# Per input tree: 1 when its root exists, and the sha256 of its manifest lines (the tree digest).
declare -gA SC_TREE_PRESENT=() SC_TREE_DIGEST=()

# sc_collect_tree <kind> <root> <strict 0|1> <spec>...
# Appends every file a Spark input tree contributes to the SC_IN_* arrays (SC_IN_REL is relative
# to <root>). A spec is 'file:<rel>' (required file), 'dir:<rel>' (required directory with at least
# one file), or 'optdir:<rel>' (staged when present). Files under a directory are taken at any
# depth in byte order, except names starting with '.' (checksum sidecars); '_SUCCESS' markers are
# kept so an empty table still exists as an S3 prefix. A missing root refuses when strict, and
# otherwise warns and records the tree as absent (dry run).
sc_collect_tree() {
  local kind="$1" root="$2" strict="$3" spec type rel abs f name sha bytes lines='' count=0
  shift 3
  if [ ! -d "$root" ]; then
    [ "$strict" = 0 ] || sc_die "$kind: directory not found: $root"
    sc_warn "$kind: directory not found: $root (dry run continues without it; --execute would refuse)"
    SC_TREE_PRESENT[$kind]=0
    SC_TREE_DIGEST[$kind]='<absent>'
    return 0
  fi
  local -a found
  for spec in "$@"; do
    type="${spec%%:*}"
    rel="${spec#*:}"
    abs="$root/$rel"
    found=()
    case "$type" in
      file)
        [ -f "$abs" ] || sc_die "$kind: required file not found: $abs"
        found=("$rel")
        ;;
      dir | optdir)
        if [ ! -d "$abs" ]; then
          [ "$type" = optdir ] && continue
          sc_die "$kind: required directory not found: $abs"
        fi
        while IFS= read -r f; do
          name="${f##*/}"
          case "$name" in .*) continue ;; esac
          found+=("$rel/${f#"$abs"/}")
        done < <(LC_ALL=C find "$abs" -type f -print | LC_ALL=C sort)
        [ "${#found[@]}" -ge 1 ] || sc_die "$kind: directory has no files: $abs"
        ;;
      *) sc_die "internal: bad tree spec '$spec'" ;;
    esac
    for f in "${found[@]}"; do
      [[ "$f" =~ $SC_SAFE_REL_RE ]] || sc_die "$kind: file name outside [A-Za-z0-9._=+-/]: $f"
      sha="$(sc_sha256 "$root/$f")"
      bytes="$(sc_file_bytes "$root/$f")"
      SC_IN_KIND+=("$kind") SC_IN_PROP+=("$kind") SC_IN_REL+=("$f") SC_IN_ABS+=("$root/$f")
      SC_IN_SHA+=("$sha") SC_IN_BYTES+=("$bytes")
      SC_IN_TOTAL_BYTES=$((SC_IN_TOTAL_BYTES + bytes))
      lines+="$sha $bytes $f"$'\n'
      count=$((count + 1))
    done
  done
  SC_TREE_PRESENT[$kind]=1
  SC_TREE_DIGEST[$kind]="$(printf '%s' "$lines" | sha256sum | cut -d' ' -f1)"
  sc_note "$kind: $count files, tree sha256 ${SC_TREE_DIGEST[$kind]}"
}

# sc_hocon_flatten <file>: prints 'dotted.key<TAB>value' for every leaf of a plain HOCON file.
# Supported subset: 'key {' ... '}' blocks, 'key = value' or 'key: value' (dotted keys allowed),
# lists '[...]' on one or more lines (printed raw), '#' and '//' comments. Quotes around a scalar
# value are removed. include, substitutions, '+=', triple quotes, quoted keys, and inline objects
# are refused (exit 1, message on stderr), so the static check never guesses.
sc_hocon_flatten() {
  awk '
    function trim(s) { sub(/^[ \t\r]+/, "", s); sub(/[ \t\r]+$/, "", s); return s }
    function nocomment(s,   i, c, q, out) {
      q = 0; out = ""
      for (i = 1; i <= length(s); i++) {
        c = substr(s, i, 1)
        if (c == "\"") q = !q
        if (!q && (c == "#" || (c == "/" && substr(s, i + 1, 1) == "/"))) break
        out = out c
      }
      return out
    }
    function prefix(   i, p) { p = ""; for (i = 1; i <= depth; i++) p = p stack[i] "."; return p }
    function fail(msg) { printf "%s:%d: %s\n", FILENAME, FNR, msg > "/dev/stderr"; bad = 1; exit 1 }
    function emit(k, v) {
      v = trim(v)
      if (v ~ /^".*"$/) v = substr(v, 2, length(v) - 2)
      printf "%s\t%s\n", k, v
    }
    {
      line = trim(nocomment($0))
      if (inlist) { buf = buf " " line; if (index(line, "]")) { emit(listkey, buf); inlist = 0 }; next }
      if (line == "") next
      if (line ~ /^include[ \t]/ || index(line, "${") || index(line, "+=") || index(line, "\"\"\"") || line ~ /^"/)
        fail("unsupported HOCON syntax (include, substitution, +=, triple quote, or quoted key)")
      if (line == "}") { if (depth == 0) fail("unbalanced }"); depth--; next }
      if (line ~ /^[A-Za-z0-9_.-]+[ \t]*([=:][ \t]*)?\{$/) {
        k = line; sub(/[ \t]*([=:][ \t]*)?\{$/, "", k); depth++; stack[depth] = k; next
      }
      if (match(line, /^[A-Za-z0-9_.-]+[ \t]*[=:][ \t]*/)) {
        k = substr(line, 1, RLENGTH); v = substr(line, RLENGTH + 1); sub(/[ \t]*[=:][ \t]*$/, "", k)
        if (substr(v, 1, 1) == "[" && !index(v, "]")) { inlist = 1; listkey = prefix() k; buf = v; next }
        if (v ~ /^[{]/ || v ~ /[}]$/) fail("inline objects are not supported")
        emit(prefix() k, v); next
      }
      fail("cannot parse line")
    }
    END { if (!bad && (depth != 0 || inlist)) { printf "%s: unclosed block or list\n", FILENAME > "/dev/stderr"; exit 1 } }
  ' "$1"
}

# Keys of the Spark job file, from core's ConfigLoader (core and graph groups) and from
# SparkJobSettings.requiredKeys (modules/spark/src/main/scala/scholarchain/spark/SparkJobSettings.scala).
# Keep in step with that file; the job's own loader stays the authority.
SC_SPARK_JOB_REQUIRED_KEYS=(
  scholarchain.environment scholarchain.aws.region
  scholarchain.graph.windows scholarchain.graph.coauthor-policy-version
  scholarchain.graph.bridge.measure scholarchain.graph.bridge.sample-size scholarchain.graph.bridge.seed
  scholarchain.spark.shuffle-partitions scholarchain.spark.output-partitions
  scholarchain.spark.max-representative-work-ids scholarchain.spark.max-responsible-work-ids
  scholarchain.spark.identity.accepted-er-policy-version scholarchain.spark.identity.max-iterations
  scholarchain.spark.checkpoint-interval scholarchain.spark.quantile-accuracy
  scholarchain.spark.components.max-iterations scholarchain.spark.communities.max-iterations
  scholarchain.spark.communities.seed scholarchain.spark.communities.update-probability
  scholarchain.spark.kcore.max-iterations scholarchain.spark.paths.max-depth
  scholarchain.spark.paths.max-benchmark-pairs scholarchain.spark.paths.estimate.sample-size
  scholarchain.spark.paths.estimate.seed scholarchain.spark.paths.estimate.max-depth
  scholarchain.spark.paths.estimate.effective-diameter-quantile scholarchain.spark.temporal.comparisons
  scholarchain.spark.semantic.max-coauthors-per-profile scholarchain.spark.semantic.max-members-per-community
  scholarchain.spark.semantic.min-community-size scholarchain.spark.semantic.max-work-summaries
  scholarchain.spark.identity-export.max-external-ids scholarchain.spark.identity-export.max-reason-codes
  scholarchain.spark.identity-export.max-affiliation-institutions
  scholarchain.spark.identity-export.max-affiliation-raw-strings
  scholarchain.spark.rankings.top-k
)
SC_SPARK_BRIDGE_MEASURE='cross-community-degree+participation-coefficient'

# sc_check_spark_job_config <HOCON file> <strict 0|1>
# Static pre-flight of the Spark job file, so a bad file fails before any cluster time is spent:
# config-version 1; every required key present, non-empty, not '__UNSET__'; graph.windows a list
# of distinct 'YYYY-YYYY' with start <= end; the supported bridge measure; and checkpoint-interval
# equal to 1 (EMR: a checkpoint every iteration, because state cached on an executor is lost with
# it), which warns in a dry run and refuses when strict. Sets SC_SPARK_WINDOWS and
# SC_SPARK_MAX_BENCHMARKS.
sc_check_spark_job_config() {
  local file="$1" strict="$2" flat k v n=0 item list
  local -A hk=() seenw=()
  local -a errors=() items=()
  flat="$(sc_hocon_flatten "$file")" ||
    sc_die "SPARK_JOB_CONFIG $file is outside the plain HOCON subset the static check reads"
  while IFS=$'\t' read -r k v; do
    [ -n "$k" ] || continue
    hk[$k]="$v"
    n=$((n + 1))
    [[ "$v" != *__UNSET__* ]] || errors+=("$k: placeholder __UNSET__")
  done <<< "$flat"
  [ "${hk[scholarchain.config-version]:-}" = 1 ] ||
    errors+=("scholarchain.config-version: must be 1, got '${hk[scholarchain.config-version]:-}'")
  for k in "${SC_SPARK_JOB_REQUIRED_KEYS[@]}"; do
    [ -n "${hk[$k]:-}" ] || errors+=("$k: missing or empty")
  done
  [ "${hk[scholarchain.graph.bridge.measure]:-}" = "$SC_SPARK_BRIDGE_MEASURE" ] ||
    errors+=("scholarchain.graph.bridge.measure: must be '$SC_SPARK_BRIDGE_MEASURE'")
  list="${hk[scholarchain.graph.windows]:-}"
  SC_SPARK_WINDOWS=''
  if [[ "$list" =~ ^\[(.*)\]$ ]]; then
    IFS=',' read -r -a items <<< "${BASH_REMATCH[1]}"
    for item in "${items[@]}"; do
      item="${item//[[:space:]]/}"
      item="${item//\"/}"
      if [[ "$item" =~ ^([0-9]{4})-([0-9]{4})$ ]] && [ "${BASH_REMATCH[1]}" -le "${BASH_REMATCH[2]}" ]; then
        [ -z "${seenw[$item]:-}" ] || errors+=("scholarchain.graph.windows: duplicate window $item")
        seenw[$item]=1
        SC_SPARK_WINDOWS+="${SC_SPARK_WINDOWS:+,}$item"
      else
        errors+=("scholarchain.graph.windows: '$item' is not YYYY-YYYY with start <= end")
      fi
    done
    [ -n "$SC_SPARK_WINDOWS" ] || errors+=("scholarchain.graph.windows: at least one window is required")
  elif [ -n "$list" ]; then
    errors+=("scholarchain.graph.windows: must be a HOCON list of \"YYYY-YYYY\" strings")
  fi
  SC_SPARK_MAX_BENCHMARKS="${hk[scholarchain.spark.paths.max-benchmark-pairs]:-}"
  [[ -z "$SC_SPARK_MAX_BENCHMARKS" || "$SC_SPARK_MAX_BENCHMARKS" =~ ^[1-9][0-9]*$ ]] ||
    errors+=("scholarchain.spark.paths.max-benchmark-pairs: must be an integer >= 1")
  if [ "${#errors[@]}" -gt 0 ]; then
    for k in "${errors[@]}"; do printf '==> %s REFUSED: SPARK_JOB_CONFIG %s\n' "$SC_TAG" "$k" >&2; done
    sc_die "SPARK_JOB_CONFIG $file failed the static check (${#errors[@]} problems)"
  fi
  v="${hk[scholarchain.spark.checkpoint-interval]}"
  if [ "$v" != 1 ]; then
    [ "$strict" = 0 ] || sc_die "scholarchain.spark.checkpoint-interval is $v; an EMR run requires 1"
    sc_warn "scholarchain.spark.checkpoint-interval is $v; an EMR run requires 1 (--execute would refuse)"
  fi
  sc_note "job config: $n keys read, all ${#SC_SPARK_JOB_REQUIRED_KEYS[@]} required keys set, environment=${hk[scholarchain.environment]}"
  sc_note "windows: $SC_SPARK_WINDOWS  bridge: ${hk[scholarchain.graph.bridge.measure]}  checkpoint-interval: $v"
  sc_note "(static check of a plain HOCON subset; SparkJobSettings in the job remains the authority)"
}
