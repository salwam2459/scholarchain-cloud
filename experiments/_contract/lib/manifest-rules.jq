# manifest-rules.jq - forbidden-literal scan (stage 14) and cross-field rules (stage 13) for
# experiment manifests. Owner: experiment-engineer (experiments/**). jq 1.6 and later.
# Each def emits one error string per violation and nothing when the input is acceptable.

def sc_pstr($p): "$" + ($p | map(if type == "number" then "[\(.)]" else ".\(.)" end) | join(""));

# Every string value and every object key, with its path.
def sc_all_strings:
  (paths(type == "string") as $p | {p: $p, s: getpath($p)}),
  (paths(type == "object") as $p | getpath($p) | keys[] as $k | {p: ($p + [$k]), s: $k}),
  (if type == "object" then keys[] as $k | {p: [$k], s: $k} else empty end);

# Stage 14. $mode is "manifest" or "run-record". Run records may hold the real account ID, Region
# and resolved bucket names (they are run evidence, not source); secrets are forbidden everywhere.
def sc_literal_errors($mode):
  sc_all_strings | .p as $p | .s as $s | sc_pstr($p) as $at
  | (if ($s | test("^[ -~]*$") | not) then
       "\($at): non-ASCII or control character (strings must be printable ASCII)" else empty end),
    (if ($s | test("(AKIA|ASIA|AGPA|AIDA|AROA|ANPA)[A-Z0-9]{16}")) then
       "\($at): looks like an AWS access key ID" else empty end),
    (if ($s | test("-----BEGIN [A-Z ]*PRIVATE KEY")) then
       "\($at): contains a private key header" else empty end),
    (if ($s | test("(?i)(password|passwd|secret|api[_-]?key|access[_-]?key|session[_-]?token|bearer|authorization)[\"' ]*[:=]")) then
       "\($at): looks like a credential assignment" else empty end),
    (if ([$s | scan("[A-Za-z0-9/+=]{32,}")] | any(test("[A-Z]") and test("[a-z]") and test("[0-9]"))) then
       "\($at): contains a high-entropy token that looks like a secret" else empty end),
    (if ($s | test("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")) then
       "\($at): contains an email address" else empty end),
    (if $mode == "manifest" then
       (if ($s | test("^[0-9a-f]{40}$|^[0-9a-f]{64}$") | not)
           and ($s | test("(^|[^0-9])[0-9]{12}([^0-9]|$)")) then
          "\($at): contains a 12-digit number (hardcoded AWS account ID)" else empty end),
       (if ($s | test("arn:aws")) then
          "\($at): contains an ARN (account IDs and resource names come from the environment)" else empty end),
       (if ($s | test("(^|[^a-z0-9])[a-z]{2}(-gov|-iso[a-z]?)?-(north|south|east|west|central|northeast|southeast|northwest|southwest)-[0-9]{1,2}([^0-9]|$)")) then
          "\($at): contains a hardcoded AWS Region (use target.regionFrom)" else empty end),
       (if ($s | test("s3://")) and ($s | test("^s3://\\$\\{") | not) then
          "\($at): contains an S3 URI with a literal bucket (use a ${SCHOLARCHAIN_*_BUCKET} placeholder)" else empty end),
       (if ($s | test("(?i)https?://|wss?://")) then
          "\($at): contains a hardcoded endpoint URL (use an *From environment variable)" else empty end),
       (if ($s | test("(?i)(^|[^a-z0-9])(amazon|anthropic|meta|cohere|mistral|ai21|stability|openai|deepseek)\\.[a-z0-9-]+")) or ($s | test("(?i)(^|[^a-z0-9])(gpt-[0-9]|claude-[0-9a-z])")) then
          "\($at): contains a hardcoded model ID (model IDs live in configuration)" else empty end)
     else empty end);

def sc_cents: split(".") | (.[0] | tonumber) * 100 + (.[1] | tonumber);

# Stage 13, defense in depth for the envVar schema rule: an environment-variable name field
# (any key ending in "From") must not name a secret-bearing variable. Case-insensitive, so it still
# holds if the schema's character class is ever widened.
def sc_secret_named_env_vars:
  paths(type == "string") as $p
  | select(($p | last | type) == "string" and ($p | last | test("From$")))
  | getpath($p) as $v
  | select($v | test("KEY|SECRET|TOKEN|PASSWORD|CREDENTIAL|SESSION"; "i"))
  | "\(sc_pstr($p)): \($v | tojson) names a secret-bearing variable (KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL or SESSION); name only a non-secret variable";

# Stage 13: cross-field rules. Input is a manifest that passed stage 12.
def sc_manifest_rules:
  . as $m
  | $m.limits as $l
  | ($l.durationCapMinutes * 60) as $cap
  | $m.workload as $w
  | ("experiments/" + $m.experimentId + "/") as $home
  | (if ($l.costEstimateUsd | sc_cents) > ($l.costBoundUsd | sc_cents) then
       "$.limits.costEstimateUsd: \($l.costEstimateUsd) exceeds costBoundUsd \($l.costBoundUsd)" else empty end),
    (if ($m.metrics | map(.name) | length) != ($m.metrics | map(.name) | unique | length) then
       "$.metrics: metric names are not unique" else empty end),
    (if any($m.metrics[]; .source == "cloudwatch") and ($m.outputs.metrics.cloudwatchNamespaces | length) == 0 then
       "$.outputs.metrics.cloudwatchNamespaces: a cloudwatch metric is declared but no namespace is listed" else empty end),
    ($m.outputs.rawResults.localPathTemplate as $r
     | (if ($r | startswith($home + "runs/${RUN_ID}/raw/") | not) then
          "$.outputs.rawResults.localPathTemplate: must start with \($home)runs/${RUN_ID}/raw/" else empty end)),
    ($m.outputs.metrics.localPathTemplate as $r
     | (if ($r | startswith($home + "runs/${RUN_ID}/raw/") | not) then
          "$.outputs.metrics.localPathTemplate: must start with \($home)runs/${RUN_ID}/raw/ (metrics are raw results)" else empty end)),
    (if $m.outputs.derivedPath != ($home + "derived/") then
       "$.outputs.derivedPath: must be \($home)derived/" else empty end),
    (["rawResults", "metrics"][] as $o
     | $m.outputs[$o].s3PrefixTemplate as $t
     | (if ($t | contains("${RUN_ID}") | not) then
          "$.outputs.\($o).s3PrefixTemplate: must contain ${RUN_ID} (one write-once prefix per run)" else empty end)),
    (if $m.outputs.rawResults.s3PrefixTemplate == $m.outputs.metrics.s3PrefixTemplate then
       "$.outputs: rawResults and metrics must use different S3 prefixes" else empty end),
    ( if $m.kind == "query-load" then
        ($w.concurrencyLevels | length) as $n
        | ($n * $w.maxRequestsPerLevel) as $reqs
        | (if ($w.concurrencyLevels | max) > $l.maxConcurrency then
             "$.workload.concurrencyLevels: level \($w.concurrencyLevels | max) exceeds limits.maxConcurrency \($l.maxConcurrency)" else empty end),
          (if $w.concurrencyLevels != ($w.concurrencyLevels | sort) then
             "$.workload.concurrencyLevels: levels must be strictly increasing" else empty end),
          (if ($n * ($w.warmupSeconds + $w.durationPerLevelSeconds)) > $cap then
             "$.workload: \($n) levels x (warmupSeconds + durationPerLevelSeconds) = \($n * ($w.warmupSeconds + $w.durationPerLevelSeconds)) s exceeds limits.durationCapMinutes (\($cap) s)" else empty end),
          (if $reqs > $l.requestBudget then
             "$.workload: \($n) levels x maxRequestsPerLevel = \($reqs) exceeds limits.requestBudget \($l.requestBudget)" else empty end),
          (if ($reqs * $w.modelCallsPerRequest) > $l.modelCallBudget then
             "$.workload: worst-case model calls \($reqs * $w.modelCallsPerRequest) exceed limits.modelCallBudget \($l.modelCallBudget)" else empty end),
          (if $l.ecsMaxTasks < 1 then "$.limits.ecsMaxTasks: query-load needs at least 1" else empty end)
      elif $m.kind == "elasticity" then
        ($w.profile | map(.durationSeconds) | add) as $d
        | (if ($w.profile | map(.concurrency) | max) > $l.maxConcurrency then
             "$.workload.profile: concurrency \($w.profile | map(.concurrency) | max) exceeds limits.maxConcurrency \($l.maxConcurrency)" else empty end),
          (if ($d + $w.cooldownObservationSeconds) > $cap then
             "$.workload: profile plus cooldown = \($d + $w.cooldownObservationSeconds) s exceeds limits.durationCapMinutes (\($cap) s)" else empty end),
          (if $w.maxRequestsTotal > $l.requestBudget then
             "$.workload.maxRequestsTotal: \($w.maxRequestsTotal) exceeds limits.requestBudget \($l.requestBudget)" else empty end),
          (if ($w.maxRequestsTotal * $w.modelCallsPerRequest) > $l.modelCallBudget then
             "$.workload: worst-case model calls \($w.maxRequestsTotal * $w.modelCallsPerRequest) exceed limits.modelCallBudget \($l.modelCallBudget)" else empty end),
          (if (($w.profile | map(.concurrency)) as $c | ($c | max) <= $c[0] or ($c | max) <= $c[-1]) then
             "$.workload.profile: must rise above its first and last step (scale-out then scale-in)" else empty end),
          (if $w.scaleTarget == "ecs-service" and $l.ecsMaxTasks < 1 then
             "$.limits.ecsMaxTasks: an ecs-service scale target needs at least 1" else empty end),
          (if $w.scaleTarget == "emr-cluster" and $l.emrMaxCapacityUnits < 1 then
             "$.limits.emrMaxCapacityUnits: an emr-cluster scale target needs at least 1" else empty end)
      elif $m.kind == "pipeline-baseline" or $m.kind == "pipeline-burst" then
        (if $w.emrRequestedMaxCapacityUnits > $l.emrMaxCapacityUnits then
           "$.workload.emrRequestedMaxCapacityUnits: \($w.emrRequestedMaxCapacityUnits) exceeds limits.emrMaxCapacityUnits \($l.emrMaxCapacityUnits)" else empty end),
        (if $w.maxWallMinutes > $l.durationCapMinutes then
           "$.workload.maxWallMinutes: \($w.maxWallMinutes) exceeds limits.durationCapMinutes \($l.durationCapMinutes)" else empty end),
        (if ($w.pipeline == "hadoop-then-spark") != (($w.runConfigPaths | length) == 2) then
           "$.workload.runConfigPaths: hadoop-then-spark needs exactly 2 run configurations, hadoop or spark exactly 1" else empty end)
      elif $m.kind == "embedding-backlog-drain" then
        (if $w.chunkCount > $l.requestBudget then
           "$.workload.chunkCount: \($w.chunkCount) exceeds limits.requestBudget \($l.requestBudget)" else empty end),
        (if ($w.chunkCount * $w.modelCallsPerChunk) > $l.modelCallBudget then
           "$.workload: chunkCount x modelCallsPerChunk = \($w.chunkCount * $w.modelCallsPerChunk) exceeds limits.modelCallBudget \($l.modelCallBudget)" else empty end),
        (if $w.drainTimeoutMinutes > $l.durationCapMinutes then
           "$.workload.drainTimeoutMinutes: \($w.drainTimeoutMinutes) exceeds limits.durationCapMinutes \($l.durationCapMinutes)" else empty end),
        (if $l.ecsMaxTasks < 1 then "$.limits.ecsMaxTasks: embedding workers need at least 1" else empty end)
      elif $m.kind == "retrieval-comparison" then
        ($w.querySetSize * ($w.modes | length)) as $reqs
        | (["graph-only", "vectors-only", "fused"] - $w.modes) as $missing
        | (if ($missing | length) > 0 then
             "$.workload.modes: must include graph-only, vectors-only and fused (missing \($missing | join(", ")))" else empty end),
          (if $reqs > $l.requestBudget then
             "$.workload: querySetSize x modes = \($reqs) exceeds limits.requestBudget \($l.requestBudget)" else empty end),
          (if ($reqs * $w.modelCallsPerQuery) > $l.modelCallBudget then
             "$.workload: worst-case model calls \($reqs * $w.modelCallsPerQuery) exceed limits.modelCallBudget \($l.modelCallBudget)" else empty end)
      elif $m.kind == "failure-recovery" then
        (if $w.recoveryTimeoutMinutes > $l.durationCapMinutes then
           "$.workload.recoveryTimeoutMinutes: \($w.recoveryTimeoutMinutes) exceeds limits.durationCapMinutes \($l.durationCapMinutes)" else empty end),
        (if $w.injectionCount > ($l.maxRetries + 1) * 10 then
           "$.workload.injectionCount: \($w.injectionCount) is out of proportion to limits.maxRetries" else empty end)
      elif $m.kind == "evaluation" then
        (if $w.judge.kind == "llm-judge" then
           (if ($w.judge | has("promptRef") | not) then
              "$.workload.judge.promptRef: an llm-judge needs its own prompt" else empty end),
           (if ($w | has("answerPromptRef") | not) then
              "$.workload.answerPromptRef: an llm-judge needs answerPromptRef, the prompt whose answers it judges (law 3 compares the two prompts)" else empty end),
           (if $w.judge.promptRef == $w.answerPromptRef then
              "$.workload.judge.promptRef: the judge prompt must differ from answerPromptRef (evaluation data is not produced by the prompt under evaluation)" else empty end),
           (if $w.judge.callsPerItem < 1 then
              "$.workload.judge.callsPerItem: an llm-judge needs at least 1 call per item" else empty end)
         else
           (if $w.judge.callsPerItem != 0 then
              "$.workload.judge.callsPerItem: must be 0 unless judge.kind is llm-judge" else empty end),
           (if ($w.judge | has("promptRef")) then
              "$.workload.judge.promptRef: only an llm-judge has a prompt" else empty end)
         end),
        (if ($w.itemCount * $w.judge.callsPerItem) > $l.modelCallBudget then
           "$.workload: itemCount x judge.callsPerItem = \($w.itemCount * $w.judge.callsPerItem) exceeds limits.modelCallBudget \($l.modelCallBudget)" else empty end),
        (if $w.judge.kind == "human-labels" and ($w | has("labelsPath") | not) then
           "$.workload.labelsPath: human-labels needs labelsPath" else empty end)
      elif $m.kind == "not-evaluated" then
        (["emrMaxCapacityUnits", "ecsMaxTasks", "requestBudget", "modelCallBudget", "tokenBudget", "maxRetries"][] as $k
         | (if $l[$k] != 0 then
              "$.limits.\($k): \($l[$k]) must be 0 (a not-evaluated manifest has no run)" else empty end)),
        (["costBoundUsd", "costEstimateUsd"][] as $k
         | (if $l[$k] != "0.00" then
              "$.limits.\($k): \($l[$k]) must be 0.00 (a not-evaluated manifest has no run)" else empty end)),
        (if ($w.inventory | map(.path) | length) != ($w.inventory | map(.path) | unique | length) then
           "$.workload.inventory: paths are not unique" else empty end)
      else empty end ),
    (sc_secret_named_env_vars),
    (if $m.approval.status == "pending" and ($m.approval | keys) != ["status"] then
       "$.approval: a pending approval block holds only status (the human fills in the rest)" else empty end);

# Stage 20 (approval required): an approved block must be complete.
def sc_approval_missing:
  if .approval.status != "approved" then "$.approval.status: is \(.approval.status | tojson), not \"approved\""
  else (["approver", "approvedOn", "phase", "manifestSha256"] - (.approval | keys)) as $missing
       | if ($missing | length) > 0 then "$.approval: status approved but missing \($missing | join(", "))" else empty end
  end;

# Repository paths a manifest references; each must exist at HEAD (--check-repo).
def sc_referenced_paths:
  [ .dataset.datasetManifestPath,
    (.dataset.inputs[] | .source | select(startswith("repo:")) | ltrimstr("repo:")),
    .code.loadGeneratorPaths[],
    (.workload | (.querySetPath, .suitePath, .labelsPath, .answerPromptRef, .judge.promptRef?, (.runConfigPaths // [])[],
                  ((.reasonEvidence // [])[] | .path), ((.inventory // [])[] | .path),
                  (.chunkSource | select(type == "string" and startswith("repo:")) | ltrimstr("repo:")))
      | select(type == "string")) ]
  | unique | .[];

# Inventory entries of a not-evaluated manifest, as "<sha256> <path>" lines; with --check-repo each
# sha256 must equal the sha256 of the file at HEAD.
def sc_inventory_pins:
  if .kind == "not-evaluated" then (.workload.inventory[] | "\(.sha256) \(.path)") else empty end;
