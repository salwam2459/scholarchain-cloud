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
# Segments: split on command separators and subshell boundaries.
segments="${norm//[;&|()\{\}\`]/$'\n'}"
mapfile -t SEGS <<< "$segments"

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
aws_block() {
  hl_block "$HOOK" "$1" "$2" \
    "Direct AWS mutation is not an implementation path. Infrastructure changes go through Terraform (owner: infra-engineer, gate: human plan approval)." \
    "Operational changes go through approved scripts (docs/agents.md section 6). Data destruction is human-only."
}
for seg in "${SEGS[@]}"; do
  read -r -a toks <<< "$seg"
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
if m ">>?[[:space:]]*[^[:space:]]*$CP" \
  || m "(^|[[:space:]])(tee|cp|mv|rm|ln|install|truncate|touch|chmod|chown|rsync|dd|patch|unlink)([[:space:]][^|;&]*)?$CP" \
  || m "(^|[[:space:]])sed[[:space:]]+(-[a-z]*i|--in-place)[^|;&]*$CP" || m "(^|[[:space:]])perl[[:space:]]+-[a-z]*i[^|;&]*$CP" \
  || m "(^|[[:space:]/])git(\.exe)?[[:space:]][^|;&]*(checkout|restore|rm|mv|apply|am|stash|reset)[^|;&]*$CP" \
  || m "(set-content|add-content|out-file|copy-item|move-item|remove-item)[^|;&]*$CP"; then
  hl_block "$HOOK" CONSTITUTION-SHELL-WRITE \
    "Shell writes to constitutional files (CLAUDE.md, docs/agents.md, .claude/agents|hooks|commands, settings, .mcp.json) are denied." \
    "Owner: factory-engineer, using Edit/Write so the change is visible as a diff, followed by human ratification."
fi
if m 'last-test-run' && { m '(^|[[:space:]])(touch|tee|cp|mv|rm|ln|echo|printf|sed|perl|python[0-9.]*|py|node|install|truncate|dd|set-content|out-file|new-item)([[:space:]]|$)' || m '>'; }; then
  hl_block "$HOOK" TEST-MARKER-FORGERY "The test marker .claude/.last-test-run may only be written by 'sbt check' (markTestRun) after tests pass." \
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
plain="${norm//datasets\/scripts\//}"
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
