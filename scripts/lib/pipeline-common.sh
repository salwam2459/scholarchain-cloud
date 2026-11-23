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
# input-tree collector and a static check of the Spark job's HOCON file, and (WO-15-EA-R4) checked
# AWS CLI result helpers (sc_aws_out, sc_s3_ls, sc_emr_instance_count) that run only the AWS CLI
# wrapper their caller passes in, so a failed call refuses instead of reading as empty or 0, and
# (WO-15-EA-R5) the flattened 'emr add-steps --steps' payload builder (sc_emr_steps_json), and
# (WO-15-EB-3) the optional EMR capacity timeline (sc_capacity_*; off unless CAPACITY_TIMELINE=1),
# whose read-only EMR reads also run only through the caller's wrapper.
# The Hadoop configuration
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
  # EMR capacity timeline (WO-15-EB-3; optional, off unless CAPACITY_TIMELINE=1)
  CAPACITY_TIMELINE CAPACITY_SNAPSHOT_SECONDS CAPACITY_MAX_SNAPSHOTS CAPACITY_POST_RUN_MINUTES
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
  # EMR capacity timeline (WO-15-EB-3; optional, off unless CAPACITY_TIMELINE=1)
  CAPACITY_TIMELINE CAPACITY_SNAPSHOT_SECONDS CAPACITY_MAX_SNAPSHOTS CAPACITY_POST_RUN_MINUTES
)

declare -gA SC_CFG=()
# Phase 15 (WO-15-EA-I): KEY -> environment variable name, for every value given as an env: reference.
declare -gA SC_CFG_ENV=()
# Phase 15 (WO-15-EA-I-R1): keys whose env: reference was deliberately NOT read (KEY -> variable
# name) because the caller listed them in SC_CFG_DEFER_ENV (space-separated keys). Only sc_cfg_arg
# adds a key there (run-bounded-pipeline.sh: EVIDENCE_ROOT for --evidence-root, EMR_CLUSTER_ID for
# --cluster-id). SC_CFG keeps the raw 'env:...' text for such a key, so a caller must never read it.
declare -gA SC_CFG_DEFERRED=()
# Run-time values from command-line arguments that the file checksum does not pin (KEY -> value):
# EVIDENCE_ROOT (--evidence-root), EMR_CLUSTER_ID (--cluster-id), RUN_ID (--run-id). They join the
# resolved digest (sc_resolved_lines). Written only by sc_cfg_arg, which validates each value.
declare -gA SC_CFG_ARG=()
# WO-15-EA-I-R2: reset whenever this library is sourced, so a value inherited from the caller's
# environment can never defer a key (callers reset it again before sc_load_config, and
# sc_load_config refuses a deferred key that has no sc_cfg_arg value).
SC_CFG_DEFER_ENV=''

# Characters a configuration value may contain. No whitespace, quotes, '$', '`', ';', '|', '&',
# '<', '>', '(', ')', or backslash: values are spliced into step JSON and -D arguments.
SC_SAFE_VALUE_RE='^[A-Za-z0-9._:/=+,@%~-]*$'

# Environment reference (Phase 15, WO-15-EA-I): a value 'env:NAME' or 'env:NAME/suffix' is replaced
# by the value of environment variable NAME, followed by the literal '/suffix' (which stays in the
# approved file, so for example the S3 prefix or the run directory below a root is still pinned by
# the file checksum). This keeps account IDs, bucket names, profiles, and machine-specific roots
# out of committed run configurations. NAME must be SCHOLARCHAIN_* or AWS_PROFILE and must not look
# secret (sc_env_name_secret); it must be set and non-empty, and the resolved value must pass the
# same character check as a literal value. No nesting, no defaults. Any other value that starts
# with 'env:' (for example 'env:', 'env:lower', 'env:1X', 'env:NAME:x') is refused, never kept as a
# literal, so a typo in a reference cannot become a bucket or a path.
SC_ENV_REF_RE='^env:([A-Z][A-Z0-9_]*)(/.*)?$'

# sc_env_name_secret <NAME>: 0 when an env: reference NAME looks like a secret. NAME is already
# upper case (SC_ENV_REF_RE). Refused words (substring): KEY, SECRET, TOKEN, PASS (so PASSWORD and
# PASSPHRASE), PWD, CREDENTIAL, SESSION, PRIVATE, CERT; and PAT as a whole '_'-separated word (a
# personal access token; a substring test would also refuse ..._PATH). This list is a strict
# superset of dc_sensitive_name (lib/deploy-common.sh), which is deliberately left unchanged because
# it mirrors DeploymentConfig.SensitiveWords in modules/services (service-engineer); every name
# dc_sensitive_name refuses is refused here as well (tested in scripts/tests/run-tests.sh, group E).
sc_env_name_secret() {
  case "$1" in
    *KEY* | *SECRET* | *TOKEN* | *PASS* | *PWD* | *CREDENTIAL* | *SESSION* | *PRIVATE* | *CERT*) return 0 ;;
  esac
  [[ "_${1}_" == *_PAT_* ]]
}

# sc_env_ref_var_ok <where> <key> <NAME>: refuses a variable NAME that the reference of <key> may
# not use: not SCHOLARCHAIN_* or AWS_PROFILE; AWS_PROFILE for any key other than AWS_PROFILE
# (WO-15-EA-I-R2: the profile value would otherwise enter the resolved list, the evidence, and the
# dry-run output under another key); or a secret-looking name. Checks the name only, never reads it.
sc_env_ref_var_ok() {
  local where="$1" key="$2" var="$3"
  [[ "$var" =~ ^(SCHOLARCHAIN_[A-Z0-9_]+|AWS_PROFILE)$ ]] ||
    sc_die "$where: $key refers to env:$var; only SCHOLARCHAIN_* variables and AWS_PROFILE may be referenced"
  [ "$var" != AWS_PROFILE ] || [ "$key" = AWS_PROFILE ] ||
    sc_die "$where: $key refers to env:AWS_PROFILE; only the AWS_PROFILE key may (the profile value is never printed, recorded, or digested)"
  if sc_env_name_secret "$var"; then
    sc_die "$where: $key refers to env:$var, whose name looks secret; secrets never come from a run configuration"
  fi
}

# sc_resolve_env_ref <where> <key> <NAME> <suffix>: prints the resolved value or refuses. Never
# prints the variable's value in a refusal.
sc_resolve_env_ref() {
  local where="$1" key="$2" var="$3" rest="$4" v
  sc_env_ref_var_ok "$where" "$key" "$var"
  v="${!var:-}"
  [ -n "$v" ] || sc_die "$where: $key refers to environment variable $var, which is not set or empty"
  v="$v$rest"
  [[ "$v" =~ $SC_SAFE_VALUE_RE ]] ||
    sc_die "$where: $key resolved from environment variable $var has characters outside [A-Za-z0-9._:/=+,@%~-]"
  [[ "$v" != env:* ]] || sc_die "$where: $key: environment variable $var holds another env: reference (no nesting)"
  printf '%s' "$v"
}

# sc_sorted_keys <assoc array name>: the array's keys, one per line, in byte order (LC_ALL=C).
sc_sorted_keys() {
  local -n sc_sk_arr="$1"
  [ "${#sc_sk_arr[@]}" -gt 0 ] || return 0
  printf '%s\n' "${!sc_sk_arr[@]}" | LC_ALL=C sort
}

# sc_cfg_env_note: one line per environment-sourced, deferred, or argument-given key (names only,
# never values).
sc_cfg_env_note() {
  local k
  for k in $(sc_sorted_keys SC_CFG_ENV); do
    sc_note "config $k <- environment variable ${SC_CFG_ENV[$k]}"
  done
  for k in $(sc_sorted_keys SC_CFG_DEFERRED); do
    sc_note "config $k: environment variable ${SC_CFG_DEFERRED[$k]} not read (a command-line argument takes precedence)"
  done
  for k in $(sc_sorted_keys SC_CFG_ARG); do
    sc_note "config $k <- command-line argument"
  done
}

# ------------------------------------------------------------------ resolved-values digest
# The run configuration checksum (--approved-config-sha256) pins the file, but not the values an
# env: reference or a command-line argument supplies at run time (account ID, bucket URIs, evidence
# root, local runs root, cluster ID, resumed run ID). Those are pinned by a second human-approved
# digest.
#
# CANONICAL FORM (scholarchain-resolved-config-v1). The resolved list is:
#   - every key of SC_CFG_ENV (resolved from the environment) EXCEPT AWS_PROFILE, with its value
#     as resolved (SC_CFG[KEY], the variable's value followed by the literal /suffix), and
#   - every key of SC_CFG_ARG (a run-time value from a command-line argument, exactly as given,
#     added by sc_cfg_arg only): EVIDENCE_ROOT from --evidence-root, EMR_CLUSTER_ID from
#     --cluster-id, and RUN_ID from --run-id (WO-15-EA-I-R2, human decision), each when given. An
#     argument key replaces an environment key of the same name (it cannot be both: sc_cfg_arg
#     defers that reference, so sc_load_config does not read it).
#   One line per key: KEY '=' VALUE '\n' (LF, no CR, no other whitespace; every value, from the
#   file, the environment, or an argument, passes SC_SAFE_VALUE_RE, so it holds no whitespace or
#   newline). Lines are ordered by KEY in byte order (LC_ALL=C). No
#   header, no trailing blank line. The digest is the lowercase hex sha256 of those bytes.
#   When no key qualifies the list is empty and the digest is the sha256 of zero bytes,
#   e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855; it is still required.
#   AWS_PROFILE is excluded: the profile name is never printed or recorded, and the account the
#   profile reaches is pinned instead (EXPECTED_ACCOUNT_ID, checked against sts).
SC_RESOLVED_EMPTY_SHA256='e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855'

# sc_resolved_lines: prints the canonical resolved list (see above).
sc_resolved_lines() {
  local k
  local -A sc_rl=()
  for k in "${!SC_CFG_ENV[@]}"; do
    [ "$k" = AWS_PROFILE ] || sc_rl[$k]="${SC_CFG[$k]}"
  done
  for k in "${!SC_CFG_ARG[@]}"; do
    [ "$k" != AWS_PROFILE ] || sc_die "internal: AWS_PROFILE may not be a digest argument"
    sc_rl[$k]="${SC_CFG_ARG[$k]}"
  done
  for k in $(sc_sorted_keys sc_rl); do printf '%s=%s\n' "$k" "${sc_rl[$k]}"; done
}

# sc_resolved_sha256: the digest of sc_resolved_lines.
sc_resolved_sha256() { sc_resolved_lines | sha256sum | cut -d' ' -f1; }

# sc_check_resolved_approval <approved hex> <actual hex>: refuses unless the human-approved digest
# is given, is 64 lowercase hex characters, and equals the digest of this run.
sc_check_resolved_approval() {
  [ -n "$1" ] || sc_die "--execute needs --approved-resolved-sha256 (the human-approved digest of the resolved account, bucket, evidence-root, cluster-ID, and run-ID values; the dry run prints it)"
  [[ "$1" =~ ^[0-9a-f]{64}$ ]] || sc_die "--approved-resolved-sha256 must be 64 lowercase hex characters"
  [ "$1" = "$2" ] ||
    sc_die "resolved-values sha256 $2 does not match --approved-resolved-sha256 $1 (an environment variable, --evidence-root, --cluster-id, or --run-id differs from the approved dry run)"
}

# sc_cfg_arg <option> <KEY> <value> <ERE> <description>: records a run-time value given by a
# command-line argument (SC_CFG_ARG; it joins the resolved digest) and defers the configuration's
# env: reference of the same KEY (SC_CFG_DEFER_ENV). Call before sc_load_config. WO-15-EA-I-R2: the
# value must be non-empty, pass SC_SAFE_VALUE_RE (no whitespace, newline, quote, or shell
# metacharacter; that refusal never echoes the value, so a newline cannot forge an output line),
# must not start with 'env:', and must match <ERE> (the per-key form). AWS_PROFILE is never an
# argument key (the profile is excluded from the digest).
sc_cfg_arg() {
  local opt="$1" key="$2" v="$3" re="$4" desc="$5"
  [[ "$key" =~ ^[A-Z][A-Z0-9_]*$ ]] && [ "$key" != AWS_PROFILE ] ||
    sc_die "internal: '$key' may not be a command-line digest key"
  [ -n "$v" ] || sc_die "$opt needs a non-empty value"
  [[ "$v" =~ $SC_SAFE_VALUE_RE ]] ||
    sc_die "$opt has characters outside [A-Za-z0-9._:/=+,@%~-] (no whitespace or newline; the value is not shown)"
  [[ "$v" != env:* ]] || sc_die "$opt must be a literal value, not an env: reference"
  [[ "$v" =~ $re ]] || sc_die "$opt must be $desc, got '$v'"
  SC_CFG_ARG[$key]="$v"
  [[ " ${SC_CFG_DEFER_ENV:-} " == *" $key "* ]] || SC_CFG_DEFER_ENV="${SC_CFG_DEFER_ENV:+$SC_CFG_DEFER_ENV }$key"
}

# sc_write_cfg_env <file> <evidence root used>: the evidence record of every value the file
# checksum does not pin (scholarchain-run-config-env-v2). Lines, in this order:
#   KEY=NAME=<resolved value>    per environment-sourced key (sorted); AWS_PROFILE=NAME=<not recorded>
#   KEY=NAME=<not read>          per deferred key (sorted)
#   KEY=argument=<value>         per command-line argument key (sorted)
#   evidenceRootUsed=<path>      the evidence root this run actually writes under
#   resolvedSha256=<hex>         sc_resolved_sha256 (its canonical list is run-config.resolved.txt)
sc_write_cfg_env() {
  local k
  [ "$#" -eq 2 ] && [ -n "$2" ] || sc_die "internal: sc_write_cfg_env <file> <evidence root used>"
  {
    printf '# scholarchain-run-config-env-v2 (values not pinned by the run configuration checksum)\n'
    for k in $(sc_sorted_keys SC_CFG_ENV); do
      if [ "$k" = AWS_PROFILE ]; then
        printf '%s=%s=<not recorded>\n' "$k" "${SC_CFG_ENV[$k]}"
      else
        printf '%s=%s=%s\n' "$k" "${SC_CFG_ENV[$k]}" "${SC_CFG[$k]}"
      fi
    done
    for k in $(sc_sorted_keys SC_CFG_DEFERRED); do
      printf '%s=%s=<not read: a command-line argument takes precedence>\n' "$k" "${SC_CFG_DEFERRED[$k]}"
    done
    for k in $(sc_sorted_keys SC_CFG_ARG); do
      printf '%s=argument=%s\n' "$k" "${SC_CFG_ARG[$k]}"
    done
    printf 'evidenceRootUsed=%s\n' "$2"
    printf 'resolvedSha256=%s\n' "$(sc_resolved_sha256)"
  } > "$1"
}

# sc_mask_value <value> <variable name>: copies stdin to stdout with every occurrence of <value>
# replaced by '<value of NAME>' (mirrors er_masked_lines in lib/experiment-common.sh, without its
# prefix and line limit, so callers can still match the AWS CLI's own error text). CR is removed.
# An empty <value> masks nothing.
sc_mask_value() {
  local val="$1" name="$2" l
  while IFS= read -r l || [ -n "$l" ]; do
    l="${l%$'\r'}"
    [ -z "$val" ] || l="${l//"$val"/<value of $name>}"
    printf '%s\n' "$l"
  done
}

# sc_evidence_root <value>: validates an evidence root (absolute; no '..' segment, as
# dc_evidence_dir; outside the repository or under releases/) and prints it (Git Bash: /c/... form).
sc_evidence_root() {
  local r="$1"
  case "$r" in /* | [A-Za-z]:/*) ;; *) sc_die "EVIDENCE_ROOT must be an absolute path, got '$r'" ;; esac
  [[ "$r/" != */../* ]] || sc_die "EVIDENCE_ROOT must not contain '..', got '$r'"
  if command -v cygpath >/dev/null 2>&1; then r="$(cygpath -u "$r")"; fi
  if sc_is_inside_repo "$r" && [[ "$r/" != "$SC_REPO_ROOT/releases/"* ]]; then
    sc_die "EVIDENCE_ROOT must be outside the repository or under releases/, got '$r'"
  fi
  printf '%s' "$r"
}

# sc_load_config <file> [key-array name]: reads KEY=VALUE lines into SC_CFG. Blank lines and '#'
# comments allowed. Only keys of the named array (default SC_CONFIG_KEYS) are accepted. A value
# 'env:NAME[/suffix]' is resolved from the environment (see SC_ENV_REF_RE), unless its key is
# listed in SC_CFG_DEFER_ENV (then it is recorded in SC_CFG_DEFERRED, still checked for form and
# variable name, and not read). Any other value starting with 'env:' is refused. WO-15-EA-I-R2: a
# key in SC_CFG_DEFER_ENV without an sc_cfg_arg value refuses (an inherited or stray SC_CFG_DEFER_ENV
# can never skip a reference), and no key other than AWS_PROFILE may read the variable the
# AWS_PROFILE key reads.
sc_load_config() {
  local file="$1" line key value n=0 k known pvar
  local -a sc_defer=()
  local -n sc_keys="${2:-SC_CONFIG_KEYS}"
  read -r -a sc_defer <<< "${SC_CFG_DEFER_ENV:-}"
  for k in "${sc_defer[@]}"; do
    [[ "$k" =~ ^[A-Z][A-Z0-9_]*$ ]] && [ -n "${SC_CFG_ARG[$k]+set}" ] ||
      sc_die "internal: SC_CFG_DEFER_ENV names '$k' without a command-line value (only sc_cfg_arg may defer a key)"
  done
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
    if [[ "$value" =~ $SC_ENV_REF_RE ]]; then
      if [[ " ${sc_defer[*]} " == *" $key "* ]]; then
        local dvar="${BASH_REMATCH[1]}"
        sc_env_ref_var_ok "$file:$n" "$key" "$dvar"
        SC_CFG_DEFERRED[$key]="$dvar"
      else
        SC_CFG_ENV[$key]="${BASH_REMATCH[1]}"
        value="$(sc_resolve_env_ref "$file:$n" "$key" "${BASH_REMATCH[1]}" "${BASH_REMATCH[2]}")" || exit 2
      fi
    elif [[ "$value" == env:* ]]; then
      sc_die "$file:$n: value of $key starts with 'env:' but is not 'env:NAME' or 'env:NAME/suffix' (NAME = [A-Z][A-Z0-9_]*)"
    fi
    SC_CFG[$key]="$value"
  done < "$file"
  # The profile's variable feeds AWS_PROFILE only (it is excluded from the digest by key, so the
  # same variable under another key would put the profile value in the list and the evidence).
  pvar="${SC_CFG_ENV[AWS_PROFILE]:-}"
  if [ -n "$pvar" ]; then
    for k in "${!SC_CFG_ENV[@]}" "${!SC_CFG_DEFERRED[@]}"; do
      [ "$k" != AWS_PROFILE ] || continue
      [ "${SC_CFG_ENV[$k]:-${SC_CFG_DEFERRED[$k]:-}}" != "$pvar" ] ||
        sc_die "$file: $k refers to env:$pvar, the variable AWS_PROFILE is read from; only the AWS_PROFILE key may read it"
    done
  fi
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

# The sc_collect_tree spec of the Hadoop J09 export tree (relative to SPARK_LOCAL_HADOOP_EXPORT):
# exactly what CollaborationPipeline.run (modules/spark) reads from --hadoop-export. The export
# manifest, the seven tables it always reads, and author-affiliations (Phase 9,
# ResearcherIdentityExport.AffiliationInputTable) are all required. WO-15-EA-R6 (human decision):
# author-affiliations is 'dir:', not 'optdir:', so staging refuses a download without that folder
# (the Experiment A export lists 892 affiliation records, so a missing folder is an error, not 0
# records). Accepted consequence: a valid export with 0 affiliation records and no folder, which
# the Spark job itself would accept, is refused at staging. Staged under the same 'export/<table>'
# layout as the other tables.
# shellcheck disable=SC2034 # read by run-bounded-pipeline.sh (Spark arm INPUTS step)
declare -gra SC_SPARK_HADOOP_EXPORT_SPECS=(
  file:_reports/export-manifest.json
  dir:export/works dir:export/author-mentions dir:export/author-paper dir:export/pair-candidates
  dir:export/venues dir:export/topics dir:export/institutions
  dir:export/author-affiliations
)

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

# ------------------------------------------------------------------ AWS CLI results (WO-15-EA-R4)
# These helpers never call AWS themselves: the caller passes its own AWS CLI wrapper (in
# run-bounded-pipeline.sh: awsc, which applies the Region, profile, timeouts, CR removal, and
# profile masking) as a command. They exist so that a failed AWS CLI call is never read as empty
# output or as a count of 0: a process substitution ('done < <(awsc ...)', 'read ... < <(awsc ...)')
# discards the exit status, which is how an AWS CLI without 'emr list-instance-groups' (rc 252,
# "invalid choice") once became "cluster requests 0 instances".

# Upper bound on the characters of AWS CLI error text quoted in a refusal (bounded output).
readonly SC_AWS_ERR_MAX_CHARS=2000

# sc_aws_err_text <file>: the CLI error text of <file> on one line (CR removed, blank lines
# dropped, lines joined with ' | ', cut at SC_AWS_ERR_MAX_CHARS), or 'no error output'.
sc_aws_err_text() {
  local t
  t="$(tr -d '\r' < "$1" | sed '/^[[:space:]]*$/d' | awk 'NR > 1 { printf " | " } { printf "%s", $0 }')"
  t="${t:0:$SC_AWS_ERR_MAX_CHARS}"
  printf '%s' "${t:-no error output}"
}

# sc_aws_out <var> <what> <command...>: runs <command...> (the caller's AWS wrapper and its
# arguments) with stdout captured into the variable named <var> (CR removed) and stderr captured.
# A non-zero exit refuses (sc_die, exit 2) with <what>, the exit code, and the command's own error
# text, so the real error is shown and nothing is parsed. On success any stderr text (CLI warnings)
# is passed on to stderr. The captured stderr is the wrapper's, so it is already masked.
sc_aws_out() {
  local __sc_var="$1" __sc_what="$2" __sc_o __sc_errf __sc_rc=0 __sc_e
  shift 2
  __sc_errf="$(mktemp)"
  __sc_o="$("$@" 2> "$__sc_errf")" || __sc_rc=$?
  if [ "$__sc_rc" != 0 ]; then
    __sc_e="$(sc_aws_err_text "$__sc_errf")"
    rm -f -- "$__sc_errf"
    sc_die "$__sc_what failed (AWS CLI exit $__sc_rc): $__sc_e"
  fi
  [ ! -s "$__sc_errf" ] || tr -d '\r' < "$__sc_errf" >&2
  rm -f -- "$__sc_errf"
  printf -v "$__sc_var" '%s' "${__sc_o//$'\r'/}"
}

# sc_s3_ls <what> <command...>: prints the output of an 'aws s3 ls' run through <command...>.
# 'aws s3 ls' exits 1 with no output and no error text when nothing matches the prefix; that, and
# only that, is an empty listing (rc 0, nothing printed). Any other failure (another exit code, or
# exit 1 with error text) refuses with the CLI's error. Call it in a command substitution: a
# refusal then ends the substitution with rc 2, so the caller can refuse (set -e) or warn.
sc_s3_ls() {
  local what="$1" o errf rc=0 e
  shift
  errf="$(mktemp)"
  o="$("$@" 2> "$errf")" || rc=$?
  if [ "$rc" = 0 ] || { [ "$rc" = 1 ] && [ ! -s "$errf" ] && [ -z "$o" ]; }; then
    rm -f -- "$errf"
    [ -z "$o" ] || printf '%s\n' "${o//$'\r'/}"
    return 0
  fi
  e="$(sc_aws_err_text "$errf")"
  rm -f -- "$errf"
  sc_die "$what failed (AWS CLI exit $rc): $e"
}

# sc_emr_instance_count <aws wrapper> <cluster id> <allowed types> <max instances>
# The instance-count and instance-type bounds of an EMR cluster, read from 'emr describe-cluster'
# (Cluster.InstanceGroups: InstanceGroupType, InstanceType, RequestedInstanceCount,
# RunningInstanceCount). The AWS CLI v2 has no 'emr list-instance-groups' subcommand; its
# describe-cluster returns the instance groups of an instance-group cluster.
# Sets SC_EMR_INSTANCES (sum of RequestedInstanceCount), SC_EMR_RUNNING (sum of
# RunningInstanceCount), and SC_EMR_GROUPS ('TYPE:instance-type:requested/running', space
# separated). Refuses (sc_die) when the call fails (with the CLI's error), when the cluster has no
# instance groups (empty or missing, for example an instance-fleet cluster: never counted as 0),
# on a malformed group row, on an instance type outside <allowed types> (comma list), and when the
# requested total is outside 2..<max instances>.
sc_emr_instance_count() {
  local aws_fn="$1" cid="$2" allowed="$3" max="$4" out row gtype itype req run extra n=0
  sc_aws_out out "emr describe-cluster --cluster-id $cid (instance groups)" "$aws_fn" emr describe-cluster \
    --cluster-id "$cid" \
    --query 'Cluster.InstanceGroups[].[InstanceGroupType,InstanceType,RequestedInstanceCount,RunningInstanceCount]' \
    --output text
  SC_EMR_INSTANCES=0
  SC_EMR_RUNNING=0
  SC_EMR_GROUPS=''
  case "$(printf '%s' "$out" | tr -d '[:space:]')" in
    '' | None | null)
      sc_die "emr describe-cluster returned no Cluster.InstanceGroups for $cid (empty or missing; an instance-fleet cluster is not supported); the instance count is not assumed to be 0"
      ;;
  esac
  while IFS= read -r row || [ -n "$row" ]; do
    row="${row%$'\r'}"
    [[ "$row" =~ [^[:space:]] ]] || continue
    gtype='' itype='' req='' run='' extra=''
    read -r gtype itype req run extra <<< "$row"
    [[ "$gtype" =~ ^(MASTER|CORE|TASK)$ && "$itype" =~ ^[a-z0-9]+\.[a-z0-9]+$ &&
      "$req" =~ ^[0-9]{1,4}$ && "$run" =~ ^[0-9]{1,4}$ && -z "$extra" ]] ||
      sc_die "emr describe-cluster returned a malformed instance-group row for $cid: '$row' (want InstanceGroupType InstanceType RequestedInstanceCount RunningInstanceCount)"
    [[ ",$allowed," == *",$itype,"* ]] || sc_die "instance type $itype is not in EMR_ALLOWED_INSTANCE_TYPES"
    SC_EMR_INSTANCES=$((SC_EMR_INSTANCES + 10#$req))
    SC_EMR_RUNNING=$((SC_EMR_RUNNING + 10#$run))
    SC_EMR_GROUPS+="${SC_EMR_GROUPS:+ }$gtype:$itype:$((10#$req))/$((10#$run))"
    n=$((n + 1))
  done <<< "$out"
  [ "$n" -gt 0 ] || sc_die "emr describe-cluster returned no instance-group rows for $cid; the instance count is not assumed to be 0"
  [ "$SC_EMR_INSTANCES" -ge 2 ] && [ "$SC_EMR_INSTANCES" -le "$max" ] ||
    sc_die "cluster requests $SC_EMR_INSTANCES instances; bound is 2..$max"
}

# sc_emr_scaling_bound <MaximumCapacityUnits> <EMR_MAX_INSTANCES> (WO-15-EB-3 R1): EMR managed
# scaling counts core and task units only, never the primary node, so a cluster can reach
# MaximumCapacityUnits + 1 instances. Refuses unless that total is <= EMR_MAX_INSTANCES, the same
# primary-inclusive count sc_emr_instance_count bounds. (Before R1 the runner compared the units
# themselves, so a 3-unit policy passed EMR_MAX_INSTANCES=3 while allowing 4 instances.)
sc_emr_scaling_bound() {
  [[ "$1" =~ ^[0-9]{1,4}$ ]] || sc_die "managed scaling maximum '$1' is not a whole number"
  [[ "$2" =~ ^[0-9]{1,4}$ ]] || sc_die "internal: EMR_MAX_INSTANCES '$2' is not a whole number"
  [ $((10#$1 + 1)) -le "$((10#$2))" ] ||
    sc_die "managed scaling maximum $((10#$1)) core/task units + 1 primary = $((10#$1 + 1)) instances exceeds EMR_MAX_INSTANCES=$((10#$2))"
}

# ------------------------------------------------------------------ EMR add-steps payload (WO-15-EA-R5)
# 'aws emr add-steps --steps' is an AWS CLI customization, not the API's StepConfig list: each
# step is a FLAT object, and the CLI builds HadoopJarStep (Jar, Args, MainClass, Properties)
# itself. aws-cli/2.39.6 rejects the API's nested shape with 'Unknown parameter in [0]:
# "HadoopJarStep", must be one of: Type, Name, ActionOnFailure, Jar, Args, MainClass, Properties,
# LogUri, EncryptionKeyArn'. SC_EMR_STEP_KEYS is that list (pinned from the CLI's own message);
# scripts/tests/run-tests.sh (group J) checks every generated step against it.
# shellcheck disable=SC2034 # read by scripts/tests/run-tests.sh (group J)
readonly SC_EMR_STEP_KEYS='Type Name ActionOnFailure Jar Args MainClass Properties LogUri EncryptionKeyArn'

# sc_json_str <text>: <text> as a JSON string (backslash and double quote escaped; callers pass
# validated values without control characters).
sc_json_str() { local s="${1//\\/\\\\}"; s="${s//\"/\\\"}"; printf '"%s"' "$s"; }

# sc_json_args <arg...>: the arguments as a JSON array of strings, in order.
sc_json_args() {
  local first=1 a
  printf '['
  for a in "$@"; do
    [ "$first" = 1 ] || printf ','
    first=0
    sc_json_str "$a"
  done
  printf ']'
}

# sc_emr_step_json <name> <arg...>: one flattened 'emr add-steps --steps' object: a CUSTOM_JAR step
# running command-runner.jar with <arg...> as Args, ActionOnFailure CANCEL_AND_WAIT.
sc_emr_step_json() {
  local name="$1"
  shift
  printf '{"Type":"CUSTOM_JAR","Name":%s,"ActionOnFailure":"CANCEL_AND_WAIT","Jar":"command-runner.jar","Args":%s}' \
    "$(sc_json_str "$name")" "$(sc_json_args "$@")"
}

# sc_emr_steps_json <jar s3> <remote jar> <conf s3> <remote conf> <fetch timeout s> <name 1>
#                   <name 2> <name 3> <pipeline arg...>
# Prints the three-step steps.json of a run, in order: 1 'aws s3 cp' of the jar, 2 'aws s3 cp' of
# the configuration, 3 the pipeline command (<pipeline arg...>). One step per line, in a JSON array.
# Steps 1 and 2 run on the cluster (command-runner.jar) and are bounded like every other AWS CLI
# call (WO-15-EA-I5, R-P13-SH-AWS-TIMEOUT): 'timeout --kill-after=10s <fetch timeout s>s aws s3 cp
# ...', where the caller passes its validated AWS_CLI_TIMEOUT_SECONDS. 'timeout' is GNU coreutils
# (/usr/bin/timeout on the Amazon Linux 2023 nodes of EMR 7.x), the same command step 3 already
# runs under. The pipeline step (3) is passed through unchanged.
sc_emr_steps_json() {
  local jar_s3="$1" remote_jar="$2" conf_s3="$3" remote_conf="$4" fetch_s="$5" n1="$6" n2="$7" n3="$8"
  [[ "$fetch_s" =~ ^[1-9][0-9]*$ ]] ||
    sc_die "sc_emr_steps_json: fetch timeout '$fetch_s' is not a positive whole number of seconds"
  shift 8
  printf '[\n'
  sc_emr_step_json "$n1" timeout --kill-after=10s "${fetch_s}s" aws s3 cp --only-show-errors "$jar_s3" "$remote_jar"
  printf ',\n'
  sc_emr_step_json "$n2" timeout --kill-after=10s "${fetch_s}s" aws s3 cp --only-show-errors "$conf_s3" "$remote_conf"
  printf ',\n'
  sc_emr_step_json "$n3" "$@"
  printf '\n]\n'
}

# ------------------------------------------------------------------ EMR capacity timeline (WO-15-EB-3)
# Records requested, provisioned, and released EMR capacity over a run (Experiment B). OFF unless
# the run configuration sets CAPACITY_TIMELINE=1: with the key absent (or 0) the runner makes no
# capacity call, writes no capacity file, and adds no run-summary line, so every existing
# configuration (Experiment A included), its file checksum, and its resolved digest are unchanged.
# The CAPACITY_* keys must be literal values: an env: reference is refused, so they are pinned by
# the configuration checksum and never join the resolved digest (sc_resolved_lines lists env: and
# argument values only).
#   CAPACITY_TIMELINE           0 or 1 (absent: 0). The other keys are refused while it is not 1.
#   CAPACITY_SNAPSHOT_SECONDS   instance-group snapshot interval, 15..600, default 60. While the
#                               steps run, a snapshot is taken at the first step poll at or after
#                               the due time, so the effective interval is a multiple of POLL_SECONDS.
#   CAPACITY_POST_RUN_MINUTES   window after the steps end, 0..SC_CAP_CEIL_POST_MINUTES, default 20.
#                               WO-15-EB-3 R1: the window starts at EMR's own step end time (the
#                               latest Status.Timeline.EndDateTime of the run's steps, from
#                               'emr describe-step'), not at the client's detection, which is later;
#                               if that read fails the client time is used and the failure recorded.
#                               The window plus the worst case of the reads that can follow its end
#                               must finish SC_CAP_IDLE_MARGIN_SECONDS before the idle
#                               auto-termination (EMR_EXPECTED_IDLE_TIMEOUT_SECONDS, and the cluster's
#                               own timeout at --execute), so the last list-instances sees scale-in
#                               and not the termination of the whole cluster:
#                                 window + (SC_CAP_MAX_PAGES + 1) * AWS_CLI_TIMEOUT_SECONDS
#                                        + SC_CAP_IDLE_MARGIN_SECONDS <= idle timeout
#                               (the +1 is a post-run snapshot that starts just before the window
#                               ends; each read is bounded by the client timeout). Course: 1200 +
#                               5 * 60 + 300 = 1800 <= 1800. The reads before the window (COLLECT,
#                               the steps-end list) end before it in practice (about 16 calls of at
#                               most 60 s < 1200 s); if they do not, the final list starts at once.
#   CAPACITY_MAX_SNAPSHOTS      bound on instance-group snapshots, 3..SC_CAP_CEIL_SNAPSHOTS, default
#                               (MAX_WALL_MINUTES * 60 + window) / interval + 3 (capped at the ceiling).
# Reads (read-only EMR calls only), each through the caller's wrapper (awsc: client timeout, Region,
# profile, stderr masking) and checked by sc_aws_out (a failed call is never parsed as empty or 0):
#   emr get-managed-scaling-policy --output json     once, before add-steps
#   emr describe-cluster --query Cluster.InstanceGroups[].[Id,InstanceGroupType,Market,
#     InstanceType,RequestedInstanceCount,RunningInstanceCount,Status.State] --output text
#                                                    before add-steps, every interval while the steps
#                                                    run, at the steps' end, every interval in the
#                                                    post-run window (the AWS CLI v2 has no 'emr
#                                                    list-instance-groups')
#   emr list-instances --max-items 50 [--starting-token T] --output json
#                                                    every page, at the steps' end and at the end of
#                                                    the window (Status.Timeline: CreationDateTime,
#                                                    ReadyDateTime, EndDateTime per instance)
# Evidence, in <attempt>/capacity/ (fixed names):
#   capacity-config.txt                      settings, window, counts, complete=0|1
#   managed-scaling-policy.submission.json   the policy as the run started
#   instance-groups.tsv                      utc label groupId type market instanceType requested running state
#   list-instances.<steps-end|post-run>.page-NNN.json, list-instances.<...>.pages.txt
#   errors.txt                               one line per failed read (only when one failed),
#                                            redacted by sc_redact_text
# SENSITIVE CONTENT: the list-instances pages are raw EMR API output. Per instance they hold Id,
#   Ec2InstanceId, PublicDnsName, PublicIpAddress, PrivateDnsName, PrivateIpAddress, Status (State,
#   StateChangeReason Code and Message, Timeline CreationDateTime, ReadyDateTime, EndDateTime),
#   InstanceGroupId, Market, InstanceType, and EbsVolumes (Device, VolumeId). The IP addresses and
#   DNS names (private and public) must be redacted by any import of capacity/ into the repository
#   (experiment-engineer's importer); the instance-group snapshot and the policy hold no address.
# Failure handling: before add-steps a failed read refuses the run (nothing is submitted). After
# submission a failed read is recorded in errors.txt with the CLI's (masked) error and a WARN, and
# no data row is written for it; the run continues, because exiting would leave running steps
# uncancelled. The runner then ends with rc 2 (capacity record incomplete) instead of rc 0; a
# failed or cancelled step, a timeout, or an interrupt during the steps keep rc 1, 124, and 130
# (sc_exit_decision).
# Pacing (R1): a snapshot is one call bounded by the client timeout, taken once per step poll at
# most, and the next one is due an interval after it RETURNS, so a slow read never causes a burst
# and delays step-state detection and the wall-clock cancel by at most one call.
readonly SC_CAP_CEIL_SNAPSHOTS=400
readonly SC_CAP_CEIL_POST_MINUTES=25
readonly SC_CAP_IDLE_MARGIN_SECONDS=300
readonly SC_CAP_PAGE_ITEMS=50
# 4 pages of 50 instance records: a cluster of at most CEIL_INSTANCES (4) nodes plus replacements
# needs one; the bound keeps the worst-case final read inside the idle margin (formula above).
readonly SC_CAP_MAX_PAGES=4
readonly SC_CAP_KEYS='CAPACITY_TIMELINE CAPACITY_SNAPSHOT_SECONDS CAPACITY_MAX_SNAPSHOTS CAPACITY_POST_RUN_MINUTES'
# State (set by sc_capacity_config; SC_CAP_DIR is set only once the record has started).
SC_CAP_ON=0 SC_CAP_INTERVAL=0 SC_CAP_MAX=0 SC_CAP_POST_S=0 SC_CAP_COUNT=0 SC_CAP_NEXT=0
SC_CAP_ERRORS=0 SC_CAP_LISTS=0 SC_CAP_STOP=0 SC_CAP_COMPLETE=0 SC_CAP_DIR='' SC_CAP_CLI_S=0
SC_CAP_WINDOW_START=0 SC_CAP_WINDOW_SRC='' SC_CAP_WINDOW_INTERRUPTED=0

# Clock, UTC stamp, and sleep; tests replace sc_cap_now and sc_cap_sleep with a fake clock.
sc_cap_now() { date -u +%s; }
sc_cap_utc() { date -u -d "@$(sc_cap_now)" +%Y-%m-%dT%H:%M:%SZ; }
# The sleep runs in the background so an INT or TERM trap of the caller runs at once.
sc_cap_sleep() {
  sleep "$1" &
  wait "$!" || true
}

# sc_capacity_config <MAX_WALL_MINUTES> <idle timeout seconds> <AWS_CLI_TIMEOUT_SECONDS>: reads and
# validates the CAPACITY_* keys (see above) and sets SC_CAP_ON, SC_CAP_INTERVAL, SC_CAP_POST_S,
# SC_CAP_MAX, SC_CAP_CLI_S. Makes no AWS call.
sc_capacity_config() {
  local wall_s=$((10#$1 * 60)) idle="$2" k on post_min def
  [[ "${3:-}" =~ ^[1-9][0-9]{0,3}$ ]] || sc_die "internal: sc_capacity_config needs the AWS CLI timeout in seconds"
  SC_CAP_ON=0 SC_CAP_INTERVAL=0 SC_CAP_MAX=0 SC_CAP_POST_S=0 SC_CAP_COUNT=0 SC_CAP_NEXT=0
  SC_CAP_ERRORS=0 SC_CAP_LISTS=0 SC_CAP_STOP=0 SC_CAP_COMPLETE=0 SC_CAP_DIR='' SC_CAP_CLI_S=$((10#$3))
  SC_CAP_WINDOW_START=0 SC_CAP_WINDOW_SRC='' SC_CAP_WINDOW_INTERRUPTED=0
  for k in $SC_CAP_KEYS; do
    [ -z "${SC_CFG_ENV[$k]:-}" ] ||
      sc_die "$k must be a literal value (pinned by the configuration checksum), not an env: reference"
  done
  on="${SC_CFG[CAPACITY_TIMELINE]:-0}"
  case "$on" in 0 | 1) ;; *) sc_die "CAPACITY_TIMELINE must be 0 or 1, got '$on'" ;; esac
  if [ "$on" = 0 ]; then
    for k in $SC_CAP_KEYS; do
      [ "$k" = CAPACITY_TIMELINE ] || [ -z "${SC_CFG[$k]:-}" ] ||
        sc_die "$k is set but CAPACITY_TIMELINE is not 1 (the capacity timeline is off)"
    done
    return 0
  fi
  SC_CAP_INTERVAL="${SC_CFG[CAPACITY_SNAPSHOT_SECONDS]:-60}"
  sc_uint CAPACITY_SNAPSHOT_SECONDS "$SC_CAP_INTERVAL" 15 600
  SC_CAP_INTERVAL=$((10#$SC_CAP_INTERVAL))
  post_min="${SC_CFG[CAPACITY_POST_RUN_MINUTES]:-20}"
  sc_uint CAPACITY_POST_RUN_MINUTES "$post_min" 0 "$SC_CAP_CEIL_POST_MINUTES"
  SC_CAP_POST_S=$((10#$post_min * 60))
  sc_capacity_check_idle "$idle"
  def=$(((wall_s + SC_CAP_POST_S) / SC_CAP_INTERVAL + 3))
  [ "$def" -le "$SC_CAP_CEIL_SNAPSHOTS" ] || def="$SC_CAP_CEIL_SNAPSHOTS"
  SC_CAP_MAX="${SC_CFG[CAPACITY_MAX_SNAPSHOTS]:-$def}"
  sc_uint CAPACITY_MAX_SNAPSHOTS "$SC_CAP_MAX" 3 "$SC_CAP_CEIL_SNAPSHOTS"
  SC_CAP_MAX=$((10#$SC_CAP_MAX))
  SC_CAP_ON=1
}

# sc_capacity_check_idle <idle timeout seconds>: refuses a post-run window that would not end
# SC_CAP_IDLE_MARGIN_SECONDS before the idle auto-termination.
sc_capacity_check_idle() {
  [[ "$1" =~ ^[0-9]+$ ]] || sc_die "capacity timeline: idle timeout '$1' is not a whole number of seconds"
  local tail_s=$(((SC_CAP_MAX_PAGES + 1) * SC_CAP_CLI_S))
  [ $((SC_CAP_POST_S + tail_s + SC_CAP_IDLE_MARGIN_SECONDS)) -le "$((10#$1))" ] ||
    sc_die "CAPACITY_POST_RUN_MINUTES ($((SC_CAP_POST_S / 60)) min) + worst-case final reads ($((SC_CAP_MAX_PAGES + 1)) x ${SC_CAP_CLI_S}s = ${tail_s}s) must end at least ${SC_CAP_IDLE_MARGIN_SECONDS}s before the ${1}s idle auto-termination (the window would record the cluster's termination, not scale-in)"
}

# sc_redact_text: copies stdin to stdout with account IDs (any run of 12 digits, as in ARNs), IAM
# role, user, and assumed-role session names, IPv4 addresses, and host names (EC2 and other
# *.internal / *.amazonaws.com names) replaced by placeholders. For capacity/errors.txt and its WARN
# (R1); the profile is already masked by the caller's wrapper.
sc_redact_text() {
  sed -E \
    -e 's/[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.(internal|amazonaws\.com)\b/<host>/g' \
    -e 's/(^|[^0-9])[0-9]{12}([^0-9]|$)/\1<account-id>\2/g' \
    -e 's/(^|[^0-9])[0-9]{12}([^0-9]|$)/\1<account-id>\2/g' \
    -e 's#(assumed-role|federated-user)/[A-Za-z0-9+=.@_-]+(/[A-Za-z0-9+=.@_-]+)?#\1/<role>/<session>#g' \
    -e 's#(:role|:user|:instance-profile)/[A-Za-z0-9+=.@_/-]+#\1/<name>#g' \
    -e 's/(^|[^0-9.])[0-9]{1,3}(\.[0-9]{1,3}){3}([^0-9.]|$)/\1<ip>\3/g' \
    -e 's/(^|[^0-9.])[0-9]{1,3}(\.[0-9]{1,3}){3}([^0-9.]|$)/\1<ip>\3/g' \
    -e 's/(^|[^0-9.])[0-9]{1,3}(-[0-9]{1,3}){3}([^0-9]|$)/\1<ip>\3/g'
}

# sc_capacity_snapshot <aws wrapper> <cluster id> <label>: one describe-cluster instance-group read,
# appended to $SC_CAP_DIR/instance-groups.tsv with its UTC time. Refuses (sc_die) when the call
# fails (with the CLI's error), when it returns no instance group, or on a malformed row; nothing is
# appended then.
sc_capacity_snapshot() {
  local fn="$1" cid="$2" label="$3" out row id gtype market itype req run state extra ts rows='' n=0
  sc_aws_out out "emr describe-cluster --cluster-id $cid (capacity $label)" "$fn" emr describe-cluster \
    --cluster-id "$cid" \
    --query 'Cluster.InstanceGroups[].[Id,InstanceGroupType,Market,InstanceType,RequestedInstanceCount,RunningInstanceCount,Status.State]' \
    --output text
  ts="$(sc_cap_utc)"
  while IFS= read -r row || [ -n "$row" ]; do
    row="${row%$'\r'}"
    [[ "$row" =~ [^[:space:]] ]] || continue
    id='' gtype='' market='' itype='' req='' run='' state='' extra=''
    read -r id gtype market itype req run state extra <<< "$row"
    [[ "$id" =~ ^ig-[A-Za-z0-9]{1,64}$ && "$gtype" =~ ^(MASTER|CORE|TASK)$ && "$market" =~ ^(ON_DEMAND|SPOT)$ &&
      "$itype" =~ ^[a-z0-9]+\.[a-z0-9]+$ && "$req" =~ ^[0-9]{1,4}$ && "$run" =~ ^[0-9]{1,4}$ &&
      "$state" =~ ^[A-Z_]{1,32}$ && -z "$extra" ]] ||
      sc_die "emr describe-cluster (capacity $label) returned a malformed instance-group row for $cid: '$row'"
    rows+="$ts"$'\t'"$label"$'\t'"$id"$'\t'"$gtype"$'\t'"$market"$'\t'"$itype"$'\t'"$((10#$req))"$'\t'"$((10#$run))"$'\t'"$state"$'\n'
    n=$((n + 1))
  done <<< "$out"
  [ "$n" -gt 0 ] ||
    sc_die "emr describe-cluster (capacity $label) returned no Cluster.InstanceGroups for $cid; capacity is not recorded as 0"
  printf '%s' "$rows" >> "$SC_CAP_DIR/instance-groups.tsv"
}

# sc_capacity_list_instances <aws wrapper> <cluster id> <stem>: every page of emr list-instances
# (--max-items SC_CAP_PAGE_ITEMS, then --starting-token NextToken), each saved as
# list-instances.<stem>.page-NNN.json, then list-instances.<stem>.pages.txt (pages, instances,
# complete=1). Refuses on a failed call, a response without "Instances", a malformed or repeated
# NextToken, or more than SC_CAP_MAX_PAGES pages (never a silently truncated list); pages.txt is
# written only when the last page has no NextToken.
sc_capacity_list_instances() {
  local fn="$1" cid="$2" stem="$3" out token='' prev='' page=0 total=0 n toks
  local -a args
  while :; do
    page=$((page + 1))
    [ "$page" -le "$SC_CAP_MAX_PAGES" ] ||
      sc_die "emr list-instances for $cid has more than $SC_CAP_MAX_PAGES pages of $SC_CAP_PAGE_ITEMS; the instance list is incomplete and is not recorded as complete"
    args=(emr list-instances --cluster-id "$cid" --max-items "$SC_CAP_PAGE_ITEMS" --output json)
    [ -z "$token" ] || args+=(--starting-token "$token")
    sc_aws_out out "emr list-instances --cluster-id $cid (capacity $stem, page $page)" "$fn" "${args[@]}"
    [[ "$out" == *'"Instances"'* ]] ||
      sc_die "emr list-instances (capacity $stem, page $page) for $cid returned no Instances list; it is not recorded as empty"
    printf '%s\n' "$out" > "$SC_CAP_DIR/list-instances.$stem.page-$(printf '%03d' "$page").json"
    n="$(printf '%s\n' "$out" | grep -oE '"Id": "ci-[A-Za-z0-9]+"' | wc -l | tr -d ' ')"
    total=$((total + n))
    toks="$(printf '%s\n' "$out" | sed -n 's/^ \{0,4\}"NextToken": "\(.*\)",\{0,1\}[[:space:]]*$/\1/p')"
    [ "$(printf '%s' "$toks" | grep -c '')" -le 1 ] ||
      sc_die "emr list-instances (capacity $stem, page $page) for $cid returned more than one NextToken"
    prev="$token"
    token="$toks"
    [ -n "$token" ] || break
    [[ "$token" =~ ^[A-Za-z0-9+/=_-]{1,8192}$ ]] ||
      sc_die "emr list-instances (capacity $stem, page $page) for $cid returned a malformed NextToken"
    [ "$token" != "$prev" ] ||
      sc_die "emr list-instances (capacity $stem, page $page) for $cid returned the same NextToken again"
  done
  printf 'pages=%s\ninstances=%s\ncomplete=1\n' "$page" "$total" > "$SC_CAP_DIR/list-instances.$stem.pages.txt"
}

# sc_capacity_record_error <label> <rc> <stderr file>: one errors.txt line (UTC, label, rc, the
# refusal text: the profile already masked by the caller's wrapper, then sc_redact_text) and a WARN
# with the same text; counts SC_CAP_ERRORS.
sc_capacity_record_error() {
  local e
  e="$(sc_aws_err_text "$3" | sc_redact_text)"
  SC_CAP_ERRORS=$((SC_CAP_ERRORS + 1))
  printf '%s\t%s\trc=%s\t%s\n' "$(sc_cap_utc)" "$1" "$2" "$e" >> "$SC_CAP_DIR/errors.txt"
  sc_warn "capacity read ($1) failed; recorded in capacity/errors.txt as missing, never as 0: $e"
}

# sc_capacity_start <aws wrapper> <cluster id> <dir>: before add-steps. Creates <dir>, saves the
# managed scaling policy, and takes the 'submission' snapshot. Any failure refuses the run.
sc_capacity_start() {
  local fn="$1" cid="$2" pol
  [ "$SC_CAP_ON" = 1 ] || return 0
  SC_CAP_DIR="$3"
  mkdir -p -- "$SC_CAP_DIR"
  sc_aws_out pol "emr get-managed-scaling-policy --cluster-id $cid (capacity submission)" "$fn" \
    emr get-managed-scaling-policy --cluster-id "$cid" --output json
  [[ "$pol" == *'"ComputeLimits"'* ]] ||
    sc_die "emr get-managed-scaling-policy returned no ManagedScalingPolicy.ComputeLimits for $cid; the policy is not recorded as empty"
  printf '%s\n' "$pol" > "$SC_CAP_DIR/managed-scaling-policy.submission.json"
  printf 'utc\tlabel\tgroupId\ttype\tmarket\tinstanceType\trequested\trunning\tstate\n' > "$SC_CAP_DIR/instance-groups.tsv"
  sc_capacity_snapshot "$fn" "$cid" submission
  SC_CAP_COUNT=1
  SC_CAP_NEXT=$(($(sc_cap_now) + SC_CAP_INTERVAL))
  {
    printf 'schema=scholarchain-emr-capacity-v1\nclusterId=%s\nstartedAt=%s\n' "$cid" "$(sc_cap_utc)"
    printf 'snapshotSeconds=%s\nmaxSnapshots=%s\npostRunSeconds=%s\npageItems=%s\nmaxPages=%s\n' \
      "$SC_CAP_INTERVAL" "$SC_CAP_MAX" "$SC_CAP_POST_S" "$SC_CAP_PAGE_ITEMS" "$SC_CAP_MAX_PAGES"
  } > "$SC_CAP_DIR/capacity-config.txt"
}

# sc_capacity_take <aws wrapper> <cluster id> <label>: one counted snapshot after submission. A
# failure is recorded (sc_capacity_record_error), never fatal. At SC_CAP_MAX nothing is read.
sc_capacity_take() {
  local errf rc=0
  [ -n "$SC_CAP_DIR" ] || return 0
  [ "$SC_CAP_COUNT" -lt "$SC_CAP_MAX" ] || return 0
  SC_CAP_COUNT=$((SC_CAP_COUNT + 1))
  errf="$(mktemp)"
  (sc_capacity_snapshot "$1" "$2" "$3") 2> "$errf" || rc=$?
  # Due an interval after the read RETURNS: a slow read never triggers a catch-up burst.
  SC_CAP_NEXT=$(($(sc_cap_now) + SC_CAP_INTERVAL))
  if [ "$rc" != 0 ]; then
    sc_capacity_record_error "snapshot $3" "$rc" "$errf"
  else
    [ ! -s "$errf" ] || cat -- "$errf" >&2
  fi
  rm -f -- "$errf"
  return 0
}

# sc_capacity_tick <aws wrapper> <cluster id> <label>: a snapshot when one is due (the interval has
# passed and fewer than SC_CAP_MAX were taken); called on every step poll.
sc_capacity_tick() {
  [ -n "$SC_CAP_DIR" ] || return 0
  [ "$SC_CAP_COUNT" -lt "$SC_CAP_MAX" ] || return 0
  [ "$(sc_cap_now)" -ge "$SC_CAP_NEXT" ] || return 0
  sc_capacity_take "$@"
}

# sc_capacity_record_instances <aws wrapper> <cluster id> <stem>: sc_capacity_list_instances with
# a failure recorded, never fatal; counts SC_CAP_LISTS on success.
sc_capacity_record_instances() {
  local errf rc=0
  [ -n "$SC_CAP_DIR" ] || return 0
  errf="$(mktemp)"
  (sc_capacity_list_instances "$1" "$2" "$3") 2> "$errf" || rc=$?
  if [ "$rc" != 0 ]; then
    sc_capacity_record_error "list-instances $3" "$rc" "$errf"
  else
    SC_CAP_LISTS=$((SC_CAP_LISTS + 1))
    [ ! -s "$errf" ] || cat -- "$errf" >&2
  fi
  rm -f -- "$errf"
  return 0
}

# sc_capacity_post_window <aws wrapper> <cluster id> <end epoch>: snapshots every interval (within
# SC_CAP_MAX) until <end epoch>, or until SC_CAP_STOP=1 (the caller's INT/TERM trap). Bounded by
# the end time: it sleeps, never busy-waits, and never runs past <end epoch>.
sc_capacity_post_window() {
  local fn="$1" cid="$2" end="$3" now wait_s
  [ -n "$SC_CAP_DIR" ] || return 0
  while [ "$SC_CAP_STOP" = 0 ]; do
    now="$(sc_cap_now)"
    [ "$now" -lt "$end" ] || break
    if [ "$SC_CAP_COUNT" -lt "$SC_CAP_MAX" ] && [ "$now" -ge "$SC_CAP_NEXT" ]; then
      sc_capacity_take "$fn" "$cid" post-run
      continue
    fi
    wait_s=$((end - now))
    if [ "$SC_CAP_COUNT" -lt "$SC_CAP_MAX" ] && [ $((SC_CAP_NEXT - now)) -lt "$wait_s" ]; then
      wait_s=$((SC_CAP_NEXT - now))
    fi
    [ "$wait_s" -ge 1 ] || wait_s=1
    sc_cap_sleep "$wait_s"
  done
  [ "$SC_CAP_STOP" = 0 ] || SC_CAP_WINDOW_INTERRUPTED=1
}

# sc_capacity_window_start <aws wrapper> <cluster id> <client epoch> <step id...> (R1): sets
# SC_CAP_WINDOW_START to EMR's step end time, the latest Step.Status.Timeline.EndDateTime of the
# given steps (one read-only 'emr describe-step' each), and SC_CAP_WINDOW_SRC=emr-step-end. If a
# read fails or a step has no parseable EndDateTime, the failure is recorded (errors.txt; the
# record is then incomplete), and the client epoch is used (SC_CAP_WINDOW_SRC=client-detection).
sc_capacity_window_start() {
  local fn="$1" cid="$2" client="$3" id errf rc t e best=0 ok=1
  shift 3
  [ -n "$SC_CAP_DIR" ] || return 0
  for id in "$@"; do
    errf="$(mktemp)"
    rc=0
    t="$( (sc_aws_out e "emr describe-step --cluster-id $cid --step-id $id (capacity window start)" "$fn" emr describe-step \
      --cluster-id "$cid" --step-id "$id" --query 'Step.Status.Timeline.EndDateTime' --output text
      printf '%s' "$e") 2> "$errf")" || rc=$?
    if [ "$rc" = 0 ] && [[ "$t" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]+)?(Z|[+-][0-9]{2}:?[0-9]{2})?$ ]] &&
      e="$(date -u -d "$t" +%s 2> /dev/null)" && [[ "$e" =~ ^[0-9]+$ ]]; then
      [ "$e" -le "$best" ] || best="$e"
    else
      [ "$rc" != 0 ] || printf '==> %s REFUSED: emr describe-step %s returned no parseable EndDateTime: %s\n' "$SC_TAG" "$id" "${t:0:80}" > "$errf"
      sc_capacity_record_error "window-start $id" "$([ "$rc" = 0 ] && echo 2 || echo "$rc")" "$errf"
      ok=0
    fi
    rm -f -- "$errf"
  done
  if [ "$ok" = 1 ] && [ "$best" -gt 0 ]; then
    SC_CAP_WINDOW_START="$best" SC_CAP_WINDOW_SRC=emr-step-end
  else
    SC_CAP_WINDOW_START="$client" SC_CAP_WINDOW_SRC=client-detection
  fi
}

# sc_capacity_finish: SC_CAP_COMPLETE=1 when no read failed, both instance lists (steps-end and
# post-run) were saved, and the window was not interrupted; records the counts and the window in
# capacity-config.txt.
sc_capacity_finish() {
  [ -n "$SC_CAP_DIR" ] || return 0
  SC_CAP_COMPLETE=0
  [ "$SC_CAP_ERRORS" != 0 ] || [ "$SC_CAP_LISTS" != 2 ] || [ "$SC_CAP_WINDOW_INTERRUPTED" != 0 ] || SC_CAP_COMPLETE=1
  printf 'windowStart=%s\nwindowStartSource=%s\nwindowInterrupted=%s\n' \
    "$SC_CAP_WINDOW_START" "${SC_CAP_WINDOW_SRC:-none}" "$SC_CAP_WINDOW_INTERRUPTED" >> "$SC_CAP_DIR/capacity-config.txt"
  printf 'endedAt=%s\nsnapshots=%s\nerrors=%s\ninstanceLists=%s\ncomplete=%s\n' \
    "$(sc_cap_utc)" "$SC_CAP_COUNT" "$SC_CAP_ERRORS" "$SC_CAP_LISTS" "$SC_CAP_COMPLETE" >> "$SC_CAP_DIR/capacity-config.txt"
}

# sc_capacity_summary_lines: the run-summary.txt lines of a run with a capacity record.
sc_capacity_summary_lines() {
  [ -n "$SC_CAP_DIR" ] || return 0
  printf 'capacityRecord=capacity\ncapacityComplete=%s\ncapacitySnapshots=%s\ncapacityErrors=%s\ncapacityInstanceLists=%s\ncapacityWindowInterrupted=%s\n' \
    "$SC_CAP_COMPLETE" "$SC_CAP_COUNT" "$SC_CAP_ERRORS" "$SC_CAP_LISTS" "$SC_CAP_WINDOW_INTERRUPTED"
}

# sc_exit_decision <interrupted> <timed out> <final step state> <capacity record started 0|1>
#                  <capacity complete 0|1> (R1): prints '<rc> <DONE text>' for the runner's last
# line. Order: an interrupt while the steps ran is 130; the wall-clock bound is 124; then the step
# outcome: COMPLETED is 0, or 2 when a started capacity record is incomplete (the experiment's
# evidence contract failed, the pipeline did not); SKIPPED-ALREADY-COMPLETE is 0; any other state
# (FAILED, CANCELLED, INTERRUPTED, UNKNOWN) is 1. An interrupt of the post-run capacity window is
# not <interrupted>: the steps had already ended, so the step outcome decides (and the record is
# incomplete, so COMPLETED gives 2).
sc_exit_decision() {
  if [ "$1" = 1 ]; then
    printf '130 (interrupted)'
  elif [ "$2" = 1 ]; then
    printf '124 (wall-clock bound reached)'
  else
    case "$3" in
      COMPLETED)
        if [ "$4" = 1 ] && [ "$5" != 1 ]; then
          printf '2 state=COMPLETED (capacity record incomplete; see capacity/errors.txt and capacity-config.txt)'
        else
          printf '0 state=COMPLETED'
        fi
        ;;
      SKIPPED-ALREADY-COMPLETE) printf '0 state=SKIPPED-ALREADY-COMPLETE' ;;
      *) printf '1 state=%s' "$3" ;;
    esac
  fi
}
