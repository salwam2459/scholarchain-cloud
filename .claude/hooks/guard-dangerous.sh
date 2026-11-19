#!/usr/bin/env bash
# guard-dangerous.sh - PreToolUse guard for Bash and the aws-api MCP server.
#
# Floor invariants enforced here (may be made stricter, never weaker):
#   terraform/tofu apply and destroy in every form, Terraform state surgery, non-Terraform IaC deploys
#   force pushes (--force, -f, --force-with-lease, --force-if-includes, +refspec, --mirror, deletes)
#   destructive git history or worktree operations
#   rm -rf on broad paths, disk and partition operations
#   any mutating direct AWS CLI call (S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, EMR, ...);
#     direct AWS use is read-only, all mutation goes through Terraform or approved scripts
#   destructive AWS SDK calls from inline interpreters, HTTP DELETE
#   destructive graph and database statements
#   secret reads (.env files, keys, credential stores, environment dumps, secret APIs)
#   shell writes to constitutional files and forging of the test marker
#   execution of approved scripts by agents not listed as executors in docs/agents.md section 6
#
# Contract: reads the hook JSON on stdin, exits 0 to allow, exits 2 with an actionable message on
# stderr to block. It only inspects text; it never executes the inspected command.
# Implementation note: pattern tests use bash [[ =~ ]] (no subprocesses) for speed on Git Bash.
# Precision rules (no block category is removed): in a SIMPLE command (see below) an inert echo of
# prose that mentions aws, a read-only query that names a scripts/ path, and a read-only inspection
# of the test marker are not treated as AWS calls, script executions, or marker writes.
# Rules that changed for every command, SIMPLE or not:
#   CONSTITUTION-SHELL-WRITE: git subcommands are matched as whole words (so 'am' no longer matches
#     inside '--name-only'); merge-file, bundle, worktree, clone, init, and config were added; the
#     git form also matches a protected directory named without a trailing slash.
#   CONSTITUTION-SHELL-WRITE and TEST-MARKER-FORGERY: new file-writing-option rule (git --output,
#     --output-directory, -o and their abbreviations; curl and wget -o/-O/--output; sort -o).
#   TEST-MARKER-FORGERY: writer words also match after any non-word character (for example
#     '/usr/bin/touch'), not only after whitespace.
#   GIT-EXEC-CONFIG (new): external diff and diff-driver configuration and git config injection.
# Segmentation is unchanged in effect (same segment set); the AWS, script-executor, and marker
# exemptions above are the only rules that behave differently for SIMPLE commands.
set -u
HOOK=guard-dangerous
# shellcheck source=hook-lib.sh
. "$(dirname "$0")/hook-lib.sh"

input=$(cat)
mapfile -d '' -t F < <(printf '%s' "$input" | hl_json_fields tool_name tool_input.command tool_input.cli_command agent_id agent_type)
if [ "${#F[@]}" -ne 5 ]; then
  # No JSON parser or unparsable input: fail safe by inspecting the raw payload text.
  cmd="$input"; agent_id=""; agent_type=""
else
  cmd="${F[1]} ${F[2]}"; agent_id="${F[3]}"; agent_type="${F[4]}"
fi
[ -n "${cmd// /}" ] || exit 0
actor="orchestrator"
[ -n "$agent_id" ] && actor="${agent_type:-unknown-subagent}"

# Normalized text: lower case, backslashes to slashes, quotes removed, whitespace collapsed.
norm="${cmd,,}"
norm="${norm//\\//}"
norm="${norm//[\'\"]/}"
norm="${norm//[$'\n\t\r']/ }"
while [[ "$norm" == *"  "* ]]; do norm="${norm//  / }"; done
# Pipelines: split on ';', '&&', and '||'. Segments: pipelines further split on '&', '|', and
# subshell or grouping characters (the same segment set as splitting on all of them at once).
# SEG_INERT[k] is 1 when segment k is a whole pipeline that is a plain echo (see INERT below).
p="${norm//&&/$'\n'}"; p="${p//||/$'\n'}"; p="${p//;/$'\n'}"
mapfile -t PIPES <<< "$p"
# SIMPLE=1 when the command is literal text that runs as written: no command or process
# substitution, subshell, group, backtick, embedded newline or CR; no word that defines, redefines,
# or indirectly runs commands (function, alias, unalias, enable, builtin, command, eval, exec,
# source, '.', trap, hash, declare, typeset, shopt); and no git configuration or environment
# injection (git -c, --config-env, GIT_CONFIG_*, GIT_EXTERNAL_DIFF, diff.external, textconv).
# The three precision exemptions (inert echo, read-only query, read-only marker inspection) apply
# only when SIMPLE=1. A non-SIMPLE command gets none of them.
SIMPLE=1
[[ "$norm" == *[\(\)\{\}\`]* || "$cmd" == *[$'\n\r']* ]] && SIMPLE=0
REDEF='(^|[^a-z0-9_.-])(function|alias|unalias|enable|builtin|command|eval|exec|source|trap|hash|declare|typeset|shopt)([[:space:]]|$)'
DOTSRC='(^|[;&|!]|[[:space:]](then|do|else))[[:space:]]*\.[[:space:]]'
GITINJ='(git_external_diff|git_config|--config-env|diff\.external|textconv|(^|[[:space:]/])git(\.exe)?[[:space:]]([^|;&]*[[:space:]])?-c[[:space:]])'
[[ "$norm" =~ $REDEF || "$norm" =~ $DOTSRC || "$norm" =~ $GITINJ ]] && SIMPLE=0
trim() { local s="${1#"${1%%[! ]*}"}"; TRIM="${s%"${s##*[! ]}"}"; }   # sets TRIM (no subshell)
SEGS=(); SEG_INERT=()
for pl in "${PIPES[@]}"; do
  trim "$pl"; inert=0
  # INERT: a whole pipeline that is only 'echo ...', with no pipe, background, or redirection, in a
  # SIMPLE command. Its text is printed and never reaches an interpreter or a file.
  if [ "$SIMPLE" = 1 ] && [[ "$TRIM" =~ ^echo([[:space:]]|$) ]] && [[ "$TRIM" != *[\|\&\<\>]* ]]; then inert=1; fi
  mapfile -t parts <<< "${pl//[&|()\{\}\`]/$'\n'}"
  for part in "${parts[@]}"; do SEGS+=("$part"); SEG_INERT+=("$inert"); done
done
# ro_query <trimmed pipeline> -> 0 for a single read-only query (no pipe, background, or
# redirection) that cannot execute or write the paths it names. Accepted forms, with the
# subcommand directly after 'git' (no global option, -c, or env prefix):
#   git check-attr | check-ignore | ls-files   (never run diff drivers, textconv, or pagers)
#   git log | status, only with the options listed below (no patch, stat, pickaxe, or signature
#     output, so no external diff, textconv, or gpg program runs)
#   ls | cat | head | tail | wc | stat | grep | sha256sum | md5sum
# git diff, show, and blame are not accepted: they can run diff.external or textconv drivers.
ro_query() {
  local s="$1" t sub
  local -a A
  [[ "$s" == *[\|\&\<\>]* ]] && return 1
  [[ "$s" == *--output* || "$s" == *--ext-diff* || "$s" == *--textconv* ]] && return 1
  [[ "$s" =~ ^git(\.exe)?[[:space:]]+(check-attr|check-ignore|ls-files)([[:space:]]|$) ]] && return 0
  if [[ "$s" =~ ^git(\.exe)?[[:space:]]+(log|status)([[:space:]]+(.*))?$ ]]; then
    sub="${BASH_REMATCH[2]}"
    read -r -a A <<< "${BASH_REMATCH[4]:-}"
    for t in "${A[@]}"; do
      case "$sub:$t" in
        *:--|*:--no-color|log:--oneline|log:-n|log:--max-count=*|log:--since=*|log:--until=*|log:--after=*|log:--before=*|\
        log:--author=*|log:--name-only|log:--follow|log:--all|log:--reverse|log:--date=*|log:--abbrev-commit|log:--no-merges|\
        log:--decorate|log:--decorate=*|log:--no-decorate|log:--first-parent|log:--graph) ;;
        log:--format=*|log:--pretty=*) [[ "$t" == *%g* ]] && return 1 ;;   # %G? runs the gpg program
        log:-[0-9]*) [[ "$t" =~ ^-[0-9]+$ ]] || return 1 ;;
        status:--porcelain|status:--porcelain=*|status:--short|status:-s|status:-b|status:-sb|status:--branch|\
        status:-u*|status:--untracked-files|status:--untracked-files=*|status:--ignored|status:--ignored=*) ;;
        *:-*) return 1 ;;
      esac
    done
    return 0
  fi
  [[ "$s" =~ ^(ls|cat|head|tail|wc|stat|grep|sha256sum|md5sum)([[:space:]]|$) ]]
}
# ro_marker <trimmed pipeline> -> 0 for a read-only inspection of the test marker. Only redirections
# to /dev/null (including &>/dev/null) and file-descriptor duplication (2>&1) are tolerated; any
# other redirection (>& file, <> file, > file, >| file) fails.
ro_marker() {
  local s="$1"
  while [[ "$s" =~ (\&|[0-9])?\>[[:space:]]*(/dev/null|\&[0-9])([[:space:]]|$) ]]; do s="${s/"${BASH_REMATCH[0]}"/ }"; done
  [[ "$s" == *[\|\&\<\>]* ]] && return 1
  [[ "$s" =~ ^(ls|stat|test|\[|cat|head|tail|wc)([[:space:]]|$) ]]
}

m() { [[ "$norm" =~ $1 ]]; }
sm() { [[ "$2" =~ $1 ]]; }   # sm <regex> <segment>

# ---------------------------------------------------------------- Terraform and other IaC
TF='(^|[^a-z0-9_.-])(terraform|tofu|terragrunt)(\.exe)?'
if m "$TF[^|;&]*[[:space:]](apply|destroy)([[:space:]]|$)" || m '(^|[[:space:]])-auto-approve'; then
  hl_block "$HOOK" TF-APPLY-DESTROY \
    "terraform/tofu apply and destroy are denied for every agent tool call, including echoed or wrapped forms." \
    "Safe alternative: infra-engineer runs 'bash scripts/plan.sh <env>' and presents the plan." \
    "Apply happens only through scripts/deploy.sh after the human records the plan checksum (owner: deploy-engineer, gate: human)."
fi
if m "$TF[^|;&]*[[:space:]](state[[:space:]]+(rm|push|mv|replace-provider)|force-unlock|workspace[[:space:]]+delete|taint|untaint|import)([[:space:]]|$)"; then
  hl_block "$HOOK" TF-STATE-MUTATION \
    "Direct Terraform state mutation is denied." \
    "Safe alternative: describe the required state change in your report; the human performs it after review (owner: human)."
fi
if m '(^|[[:space:]/])(cdk|pulumi|sam|copilot|eksctl|serverless|sls)[[:space:]][^|;&]*(deploy|destroy|delete|up|remove)([[:space:]]|$)'; then
  hl_block "$HOOK" NON-TERRAFORM-IAC \
    "All AWS infrastructure is Terraform; other IaC deploy or destroy commands are denied." \
    "Safe alternative: route the infrastructure change to infra-engineer."
fi

# ---------------------------------------------------------------- Git
GITPUSH='(^|[[:space:]/])git(\.exe)?([[:space:]]+-c[[:space:]]+[^[:space:]]+|[[:space:]]+-[^[:space:]]+)*[[:space:]]+push([[:space:]]|$)'
FORCE='[[:space:]](--force|--force-with-lease(=[^[:space:]]*)?|--force-if-includes|-[a-z]*f[a-z]*|--mirror|--delete|-d|--prune)([[:space:]]|$)|[[:space:]]\+[^[:space:]]|[[:space:]]:[^[:space:]]'
for seg in "${SEGS[@]}"; do
  if sm "$GITPUSH" "$seg" && sm "$FORCE" "$seg"; then
    hl_block "$HOOK" GIT-FORCE-PUSH \
      "Force pushes, +refspec pushes, mirror pushes, and remote ref deletion are denied." \
      "Safe alternative: leave the branch as is and report; the human resolves history (owner: human)."
  fi
done
if m '(^|[[:space:]/])git(\.exe)?[[:space:]][^|;&]*(reset[[:space:]]+--(hard|merge|keep)|clean[[:space:]]+-[a-z]*f|filter-branch|filter-repo|update-ref[[:space:]]+-d|reflog[[:space:]]+(expire|delete)|checkout[[:space:]]+(-f|--force)|checkout[[:space:]]+--[[:space:]]+\.|restore[[:space:]]+(--[a-z]+[[:space:]]+)*\.([[:space:]]|$)|stash[[:space:]]+(clear|drop)|config[[:space:]]+--(global|system))'; then
  hl_block "$HOOK" GIT-DESTRUCTIVE \
    "Commands that discard work, rewrite history, or change global git config are denied in a multi-agent tree." \
    "Safe alternative: revert only your own files with Edit, or report the needed cleanup to the human."
fi

# ---------------------------------------------------------------- Broad deletion and disks
for seg in "${SEGS[@]}"; do
  read -r -a toks <<< "$seg"
  [ "${#toks[@]}" -gt 0 ] || continue
  i=0
  [ "${toks[0]}" = "sudo" ] && i=1
  if [ "${toks[$i]:-}" = "rm" ]; then
    recursive=0; targets=()
    for t in "${toks[@]:$((i + 1))}"; do
      case "$t" in
        --recursive) recursive=1 ;;
        --no-preserve-root) recursive=1; targets+=("/") ;;
        --*) ;;
        -*) [[ "$t" == *[rR]* ]] && recursive=1 ;;
        *) targets+=("$t") ;;
      esac
    done
    if [ "$recursive" = 1 ]; then
      for t in "${targets[@]}"; do
        t2="${t%/}"; t2="${t2#./}"
        case "$t2" in
          ""|"/"|"/*"|"~"|"~/*"|"."|"*"|".."|"../*"|'$home'|'${home}'|'$home/*'|"c:"|"/c"|"/c/*"|"c:/*"|".git"|'$claude_project_dir'|'${claude_project_dir}'|\
          modules|datasets|infra|docs|tests|experiments|load-tests|scripts|prompts|releases|reports|project|.claude|.github)
            hl_block "$HOOK" RM-BROAD \
              "Recursive deletion of '$t' is denied (root, home, repository root, .git, or a top-level owned directory)." \
              "Safe alternative: delete specific files you own with explicit paths, or report the cleanup need." ;;
        esac
      done
    fi
  fi
  if sm '(^|[[:space:]])xargs([[:space:]]+-[^[:space:]]+)*[[:space:]]+rm[[:space:]]+-[a-z]*r' "$seg"; then
    hl_block "$HOOK" RM-BROAD "xargs-driven recursive deletion is denied." "Safe alternative: delete explicit, owned paths."
  fi
done
if m '(^|[[:space:]])find[[:space:]][^|;&]*[[:space:]]-delete([[:space:]]|$)' \
  || m '(^|[[:space:]])(rmdir|rd)[[:space:]]+/s' || m 'remove-item[^|;&]*-recurse' || m '(^|[[:space:]])del[[:space:]]+/[sq]'; then
  hl_block "$HOOK" RM-BROAD "Bulk or recursive deletion commands are denied." "Safe alternative: delete explicit, owned paths."
fi
if m '(^|[[:space:]/])(mkfs(\.[a-z0-9]+)?|fdisk|sfdisk|cfdisk|parted|gdisk|sgdisk|wipefs|diskpart|shred|blkdiscard)([[:space:]]|$)' \
  || m '(^|[[:space:]])dd[[:space:]][^|;&]*of=/dev/' || m '>[[:space:]]*/dev/(sd|hd|nvme|xvd|disk|mmcblk)' \
  || m '(^|[[:space:]])format[[:space:]]+[a-z]:' || m '(clear-disk|initialize-disk|remove-partition|format-volume)' \
  || m ':\(\)[[:space:]]*\{'; then
  hl_block "$HOOK" DISK-OPERATION "Disk, partition, and filesystem destruction commands are denied." "There is no agent use case for these commands."
fi

# ---------------------------------------------------------------- AWS CLI (direct use is read-only)
# Single-word AWS CLI operations (and common verbs) that never qualify for the inert-echo exemption.
INERT_CLI_OPS=' decrypt encrypt sign verify invoke ssh socks get put deploy package push install uninstall register deregister login logout publish upload converse cp mv rm sync mb rb website presign import export set query scan tail wait search suggest execute run start stop create update delete remove terminate send copy restore apply attach '
aws_block() {
  hl_block "$HOOK" "$1" "$2" \
    "Direct AWS mutation is not an implementation path. Infrastructure changes go through Terraform (owner: infra-engineer, gate: human plan approval)." \
    "Operational changes go through approved scripts (docs/agents.md section 6). Data destruction is human-only."
}
for ((k = 0; k < ${#SEGS[@]}; k++)); do
  read -r -a toks <<< "${SEGS[$k]}"
  n=${#toks[@]}; i=0
  while [ "$i" -lt "$n" ]; do
    case "${toks[$i]}" in aws|aws.exe|aws2|*/bin/aws|*/aws.exe|*/aws2) break ;; esac
    i=$((i + 1))
  done
  [ "$i" -lt "$n" ] || continue
  j=$((i + 1))
  while [ "$j" -lt "$n" ] && [ "${toks[$j]#--}" != "${toks[$j]}" ]; do
    case "${toks[$j]}" in
      --profile|--region|--endpoint-url|--output|--query|--cli-read-timeout|--cli-connect-timeout|--color|--ca-bundle|--cli-binary-format) j=$((j + 2)) ;;
      *) j=$((j + 1)) ;;
    esac
  done
  svc="${toks[$j]:-}"; op="${toks[$((j + 1))]:-}"
  [ -n "$svc" ] || continue
  if [ "$svc" = "help" ] || [ "$op" = "help" ] || [ -z "$op" ]; then continue; fi
  # Prose in an inert echo (for example 'echo == AWS tag exclusion ==') is not a CLI call. Echoed
  # text that is shaped like a CLI operation (hyphenated operation, a single-word CLI operation
  # such as 'kms decrypt', 'lambda invoke', or 'emr ssh', or an s3/configure command) is still
  # classified below, as is every echo that is piped, redirected, substituted, or not SIMPLE
  # (for example when echo is redefined or eval, exec, or source appears anywhere).
  if [ "${SEG_INERT[$k]}" = 1 ] && [[ ! "$op" =~ ^[a-z0-9]+(-[a-z0-9]+)+$ ]] \
    && [[ "$INERT_CLI_OPS" != *" $op "* ]] && [ "$svc" != s3 ] && [ "$svc" != configure ]; then continue; fi
  rest=" ${toks[*]:$((j + 2))} "
  case "$svc:$op" in
    configure:list|configure:list-profiles) continue ;;
    configure:*) aws_block AWS-CREDENTIALS "aws configure $op can expose or modify credentials." ;;
    secretsmanager:get-secret-value|secretsmanager:batch-get-secret-value|ecr:get-login-password|ecr:get-authorization-token|ecr-public:get-login-password|sts:get-session-token|sts:get-federation-token|sts:assume-role*|codeartifact:get-authorization-token|rds:generate-db-auth-token|neptune:generate-db-auth-token|kms:decrypt)
      aws_block AWS-SECRET-READ "aws $svc $op reads secret or credential material." ;;
    ssm:get-parameter*) [[ "$rest" == *" --with-decryption "* ]] && aws_block AWS-SECRET-READ "Decrypting SSM parameters reads secret material."; continue ;;
    s3:ls|s3:presign) continue ;;
    s3:cp)
      pos=(); for t in "${toks[@]:$((j + 2))}"; do case "$t" in -) pos+=("$t") ;; -*) ;; *) pos+=("$t") ;; esac; done
      if [ "${#pos[@]}" -ge 2 ] && [ "${pos[0]#s3://}" != "${pos[0]}" ] && [ "${pos[1]#s3://}" = "${pos[1]}" ] \
        && [[ "$rest" != *" --recursive "* ]]; then continue; fi
      aws_block AWS-S3-WRITE "aws s3 cp that writes to S3 (or copies recursively) is a mutation." ;;
    s3:rm|s3:rb|s3:mv|s3:sync|s3:mb|s3:website)
      aws_block AWS-S3-DESTRUCTIVE "aws s3 $op mutates or deletes S3 data (recursive removal and bucket deletion are floor-denied)." ;;
    emr:terminate-job-flows|emr:modify-instance-groups|emr:modify-instance-fleet|emr:put-managed-scaling-policy|emr:remove-managed-scaling-policy|emr:add-instance-groups|emr:add-instance-fleet|emr:run-job-flow|emr:set-termination-protection|emr:put-auto-termination-policy|emr:add-job-flow-steps)
      aws_block AWS-EMR "aws emr $op terminates, scales, creates, or submits work outside the reviewed path." ;;
    dynamodb:delete-table|dynamodb:delete-item|dynamodb:delete-backup|dynamodb:delete-table-replica|dynamodb:batch-write-item)
      aws_block AWS-DYNAMODB "aws dynamodb $op mutates or deletes DynamoDB data." ;;
  esac
  case "$op" in
    describe*|list*|get-*|head-*|scan|query|batch-get*|lookup*|search*|filter*|tail|wait|start-query|stop-query|estimate*|validate*|simulate*) continue ;;
    delete*|terminate*|remove*|purge*|batch-delete*|batch-write-item|schedule-key-deletion|disable-key*|deregister*|revoke*|detach*|disassociate*)
      aws_block AWS-DESTRUCTIVE "aws $svc $op is a destructive operation (S3, DynamoDB, Neptune, S3 Vectors, ECR, KMS, EMR and all other services)." ;;
    *) aws_block AWS-MUTATION "aws $svc $op is not a read-only operation." ;;
  esac
done
if m '(--no-deletion-protection|deletion-protection-enabled[[:space:]=]+false|--no-deletion-protection-enabled)'; then
  aws_block AWS-DESTRUCTIVE "Disabling deletion protection is denied."
fi

# ---------------------------------------------------------------- SDK, HTTP, graph and database
SDKOPS='(delete_bucket|delete_object|delete_table|delete_item|delete_db_cluster|delete_db_instance|delete_graph|delete_vector_bucket|delete_index|delete_vectors|delete_repository|batch_delete_image|delete_secret|schedule_key_deletion|disable_key|terminate_job_flows|get_secret_value|deletebucket|deleteobject|deletetable|deleteitem|deletedbcluster|deletedbinstance|deletegraph|deletevectorbucket|deleteindex|deletevectors|deleterepository|batchdeleteimage|deletesecret|schedulekeydeletion|disablekey|terminatejobflows|getsecretvalue)'
if { m '(boto3|botocore|@aws-sdk|aws-sdk|awssdk|software\.amazon\.awssdk)' \
     || m '(^|[[:space:]/])(python[0-9.]*|py|node|ruby|perl|scala|scala-cli|amm)(\.exe)?[[:space:]]+(-[0-9a-z]+[[:space:]]+)*-[a-z]*[ce]([[:space:]]|$)'; } \
   && m "$SDKOPS"; then
  hl_block "$HOOK" AWS-SDK-DESTRUCTIVE "Inline AWS SDK calls that delete, terminate, or read secrets are denied." \
    "Safe alternative: destructive data operations are human-only; secret values are injected at runtime from Secrets Manager."
fi
if m '(^|[[:space:]])curl[[:space:]][^|;&]*(-x|--request)[[:space:]=]*delete'; then
  hl_block "$HOOK" HTTP-DELETE "HTTP DELETE requests from agent shells are denied." "Safe alternative: report the needed deletion to the human."
fi
if m '\.drop\(\)' || m 'detach[[:space:]]+delete' || m 'match[^;]*\)[[:space:]]*delete[[:space:]]' \
  || m '(^|[[:space:]])drop[[:space:]]+(table|database|graph|index|schema|keyspace|collection)' \
  || m 'truncate[[:space:]]+table' || m 'databasereset' || m '(^|[[:space:]])(flushall|flushdb)([[:space:]]|$)'; then
  hl_block "$HOOK" DB-DESTRUCTIVE "Destructive Neptune (Gremlin/openCypher), DynamoDB, or SQL statements are denied." \
    "Safe alternative: loaders are idempotent; reloads go through storage-engineer code and approved scripts."
fi

# ---------------------------------------------------------------- Secrets
s="$norm"
ENVRE='(^|[^a-z0-9_.$-])(\.env(\.[a-z0-9_.-]+|rc)?)'
while [[ "$s" =~ $ENVRE ]]; do
  h="${BASH_REMATCH[2]}"
  case "$h" in
    .env.example|.env.sample|.env.template|.env.dist) ;;
    *) hl_block "$HOOK" SECRET-READ "Commands touching '$h' are denied; .env files may hold secrets." \
         "Safe alternative: use .env.example (dummy values) and Secrets Manager references by ARN." ;;
  esac
  s="${s#*"${BASH_REMATCH[0]}"}"
done
if m '(id_rsa|id_ed25519|id_ecdsa|id_dsa)' || m '\.(pem|p12|pfx|jks|keystore|ppk)([[:space:]]|$)' \
  || m '[a-z0-9_-]\.key([[:space:]]|$)' || m '\.aws/(credentials|sso/cache|cli/cache)' || m '(^|[[:space:]/])\.ssh(/|[[:space:]]|$)' \
  || m '\.git-credentials' || m '(^|[[:space:]/])\.netrc' || m '\.docker/config\.json' || m '(^|[[:space:]/])\.?secrets?/' \
  || m '\.tfstate' || m 'credentials\.json' || m 'service-account[^[:space:]]*\.json' || m '(^|[[:space:]/])\.pypirc' \
  || m '/proc/[^[:space:]]*/environ' \
  || m '\$\{?(github_pat|github_token|gh_token|aws_secret_access_key|aws_session_token|tfe_token|anthropic_api_key)' \
  || m '(^|[[:space:]])(dir|ls|gci|get-childitem)[[:space:]]+env:'; then
  hl_block "$HOOK" SECRET-READ "Reading keys, credential stores, Terraform state, or secret environment variables is denied." \
    "Safe alternative: reference secrets by name or ARN; never print their values."
fi
for seg in "${SEGS[@]}"; do
  s="${seg#"${seg%%[! ]*}"}"; s="${s%"${s##*[! ]}"}"
  if sm '^(sudo[[:space:]]+)?printenv([[:space:]].*)?$|^(env|set|export[[:space:]]+-p|declare[[:space:]]+-p?x|compgen[[:space:]]+-e)$' "$s"; then
    hl_block "$HOOK" SECRET-READ "Dumping the process environment can expose tokens (for example GITHUB_PAT)." \
      "Safe alternative: test for a variable without printing it: [ -n \"\${VAR:-}\" ] && echo set."
  fi
done

# ---------------------------------------------------------------- Control plane and test marker
CP='(claude\.md|docs/agents\.md|\.claude/(agents|hooks|commands)/|\.claude/settings(\.local)?\.json|\.claude\.json|\.mcp\.json)'
# CPD: CP plus the protected directories named without a trailing slash or with ./ or // segments.
CPD='(claude\.md|docs/agents\.md|\.claude/+(\./+)*(agents|hooks|commands)([/[:space:]]|$)|\.claude/settings(\.local)?\.json|\.claude\.json|\.mcp\.json)'
if m ">>?[[:space:]]*[^[:space:]]*$CP" \
  || m "(^|[[:space:]])(tee|cp|mv|rm|ln|install|truncate|touch|chmod|chown|rsync|dd|patch|unlink)([[:space:]][^|;&]*)?$CP" \
  || m "(^|[[:space:]])sed[[:space:]]+(-[a-z]*i|--in-place)[^|;&]*$CP" || m "(^|[[:space:]])perl[[:space:]]+-[a-z]*i[^|;&]*$CP" \
  || m "(^|[[:space:]/])git(\.exe)?([[:space:]][^|;&]*)?[[:space:]=!](checkout|checkout-index|restore|rm|mv|apply|am|stash|reset|merge-file|bundle|worktree|clone|init|config)([[:space:]][^|;&]*)?$CPD" \
  || m "(set-content|add-content|out-file|copy-item|move-item|remove-item)[^|;&]*$CP"; then
  hl_block "$HOOK" CONSTITUTION-SHELL-WRITE \
    "Shell writes to constitutional files (CLAUDE.md, docs/agents.md, .claude/agents|hooks|commands, settings, .mcp.json) are denied." \
    "Owner: factory-engineer, using Edit/Write so the change is visible as a diff, followed by human ratification."
fi
# File-writing options: git --output, --output-directory, -o (format-patch, archive) and any
# abbreviation of them; curl and wget -o, -O, --output, --output-document; sort -o. A pipeline that
# uses one and names a protected path (constitutional file or directory, or the test marker) is a
# write. A non-SIMPLE command is checked as a whole, since the path may sit in a substitution.
WOPT='(^|[^a-z0-9_.-])(git|curl|wget|sort)(\.exe)?[[:space:]]([^|;&]*[[:space:]])?(--o(u(t(p(u(t)?)?)?)?)?([=[:space:]-]|$)|-[a-z0-9]*o)'
WCHK=("${PIPES[@]}"); [ "$SIMPLE" = 1 ] || WCHK+=("$norm")
for pl in "${WCHK[@]}"; do
  sm "$WOPT" "$pl" || continue
  if [[ "$pl" == *last-test-run* ]]; then
    hl_block "$HOOK" TEST-MARKER-FORGERY "A command with a file-writing option that names the test marker is a marker write; .claude/.last-test-run may only be written by 'sbt check' (markTestRun)." \
      "Safe alternative: run 'sbt check'."
  fi
  if sm "$CPD" "$pl"; then
    hl_block "$HOOK" CONSTITUTION-SHELL-WRITE \
      "A git, curl, wget, or sort file-writing option (--output, -o, --output-directory) aimed at a constitutional path is a shell write and is denied." \
      "Owner: factory-engineer, using Edit/Write so the change is visible as a diff, followed by human ratification."
  fi
done
# External diff and diff-driver configuration runs arbitrary programs from later, read-looking git
# commands (git diff, show, log -p, blame), and config injection through the environment or
# --config-env does the same. There is no agent use case for either.
if m '(git_external_diff|diff\.external|diff\.[^[:space:]=]+\.(textconv|command)|git_config_(parameters|count|key_[0-9]+|value_[0-9]+)|--config-env)'; then
  hl_block "$HOOK" GIT-EXEC-CONFIG \
    "Setting or injecting GIT_EXTERNAL_DIFF, diff.external, diff.<driver>.textconv or .command, GIT_CONFIG_* variables, or --config-env is denied: it makes git run arbitrary programs." \
    "Safe alternative: use plain git diff/log output; a needed diff driver is a build-engineer .gitattributes change reviewed by the human."
fi
if m 'last-test-run' && { m '(^|[^a-z0-9_-])(touch|tee|cp|mv|rm|ln|echo|printf|sed|perl|python[0-9.]*|py|node|install|truncate|dd|set-content|out-file|new-item)([[:space:]]|$)' || m '>'; }; then
  # Exempt only a SIMPLE command in which every pipeline that names the marker is a read-only
  # inspection (for example 'ls -l .claude/.last-test-run 2>/dev/null || echo missing').
  marker_ro=0
  if [ "$SIMPLE" = 1 ]; then
    marker_ro=1
    for pl in "${PIPES[@]}"; do
      [[ "$pl" == *last-test-run* ]] || continue
      trim "$pl"; ro_marker "$TRIM" || { marker_ro=0; break; }
    done
  fi
  [ "$marker_ro" = 1 ] || hl_block "$HOOK" TEST-MARKER-FORGERY "The test marker .claude/.last-test-run may only be written by 'sbt check' (markTestRun) after tests pass." \
    "Safe alternative: run 'sbt check'."
fi

# ---------------------------------------------------------------- Supply chain and permission bypass
if m '(curl|wget|iwr|invoke-webrequest)[^|]*\|[[:space:]]*(sudo[[:space:]]+)?((ba|z|da)?sh|iex|invoke-expression|python[0-9.]*)([[:space:]]|$)'; then
  hl_block "$HOOK" PIPE-TO-SHELL "Piping downloaded content into an interpreter is denied." "Safe alternative: download, checksum, review, then run."
fi
if m 'dangerously-skip-permissions' || m 'permission-mode[[:space:]=]+bypasspermissions'; then
  hl_block "$HOOK" PERMISSION-BYPASS "Launching tools with permission checks disabled is denied." "There is no agent use case for bypass mode."
fi

# ---------------------------------------------------------------- Approved script executors
# A script named only as an argument of a read-only query pipeline (for example
# 'git check-attr eol -- scripts/deploy.sh') is not an execution. In a SIMPLE command those pipelines
# are left out of the scan; every other pipeline, and every non-SIMPLE command, is scanned whole.
plain="$norm"
if [ "$SIMPLE" = 1 ]; then
  plain=""
  for pl in "${PIPES[@]}"; do trim "$pl"; ro_query "$TRIM" || plain+="$pl"$'\n'; done
fi
plain="${plain//datasets\/scripts\//}"
if [[ "$plain" == *scripts/* ]]; then
  while IFS=$'\t' read -r scell ecell _; do
    hl_ticks_arr "$scell"; script="${HL_TICKS[0]:-}"; script="${script,,}"
    [ -n "$script" ] || continue
    [[ "$plain" == *"$script"* ]] || continue
    hl_ticks_arr "$ecell"; execs=" ${HL_TICKS[*]} "
    if [ "$execs" = " human " ]; then
      hl_block "$HOOK" SCRIPT-HUMAN-ONLY \
        "$script is human-only (docs/agents.md section 6). It must be invoked by the human outside agent tool calls." \
        "Safe alternative: list the affected resources in your report and stop."
    fi
    if [ "$actor" != "orchestrator" ] && [[ "$execs" != *" $actor "* ]]; then
      hl_block "$HOOK" SCRIPT-EXECUTOR "$actor is not an approved executor of $script. Approved:$execs" \
        "Safe alternative: return STATUS: BLOCKED-ON naming one of the approved executors."
    fi
  done < <(hl_md_rows scripts)
fi

exit 0
