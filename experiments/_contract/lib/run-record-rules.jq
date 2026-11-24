# run-record-rules.jq - cross-field rules (stage 13) for experiment run records. Owner:
# experiment-engineer (experiments/**). jq 1.6 and later. The run-ID hash is checked in bash.

def sc_cents: split(".") | (.[0] | tonumber) * 100 + (.[1] | tonumber);

def sc_run_record_rules:
  . as $r
  | ($r.startedAt | fromdateiso8601) as $t0
  | ("experiments/" + $r.experimentId + "/") as $home
  | (if $r.kind == "not-evaluated" then
       "$.kind: a not-evaluated manifest has no run, so it has no run record" else empty end),
    (if ($r.runId | split(".")[0]) != $r.experimentId then
       "$.runId: must start with experimentId \($r.experimentId)" else empty end),
    (if ($r.runId | split(".")[1]) != ($r.startedAt | gsub("[-:]"; "")) then
       "$.runId: timestamp segment must equal startedAt in compact form" else empty end),
    (if $r.manifest.path != ($home + "manifest.json") then
       "$.manifest.path: must be \($home)manifest.json" else empty end),
    (if $r.approval.gateFile != ("docs/agent-runs/" + $r.approval.phase + "/human-gate.md") then
       "$.approval.gateFile: must be the human gate of approval.phase" else empty end),
    (if ($r.limitsApplied.costBoundUsd | sc_cents) > ($r.approval.approvedCostBoundUsd | sc_cents) then
       "$.limitsApplied.costBoundUsd: exceeds approval.approvedCostBoundUsd" else empty end),
    (["rawResults", "metrics"][] as $o
     | $r.outputs[$o] as $x
     | (if ($x.localPath | startswith($home + "runs/" + $r.runId + "/raw/") | not) then
          "$.outputs.\($o).localPath: must be under \($home)runs/\($r.runId)/raw/" else empty end),
       (if ($x.s3Prefix | contains("/" + $r.runId + "/") | not) then
          "$.outputs.\($o).s3Prefix: must contain the runId as a path segment" else empty end)),
    (if $r.recordType == "start" then
       ([ "endedAt", "durationSeconds", "exitStatus" ][] | select(. as $k | $r | has($k))
        | "$.\(.): a start record must not have this field")
     else
       ([ "endedAt", "durationSeconds", "exitStatus" ][] | select(. as $k | $r | has($k) | not)
        | "$.\(.): a final record needs this field"),
       (if ($r | has("endedAt")) and ($r | has("durationSeconds")) then
          ($r.endedAt | fromdateiso8601) as $t1
          | (if $t1 < $t0 then "$.endedAt: earlier than startedAt" else empty end),
            (if ($t1 - $t0) != $r.durationSeconds then
               "$.durationSeconds: \($r.durationSeconds) is not endedAt - startedAt (\($t1 - $t0))" else empty end)
        else empty end),
       (if ($r | has("exitStatus")) then
          ({"succeeded": 0, "failed": 1, "timed-out": 3, "aborted": 4}[$r.exitStatus.outcome]) as $want
          | (if $r.exitStatus.code != $want then
               "$.exitStatus.code: outcome \($r.exitStatus.outcome) requires code \($want)" else empty end),
            (if $r.exitStatus.outcome != "succeeded" and ($r.failures | length) == 0 then
               "$.failures: a run that did not succeed must list at least one failure" else empty end)
        else empty end)
     end),
    ($r.failures | to_entries[] | select((.value.at | fromdateiso8601) < $t0)
     | "$.failures[\(.key)].at: earlier than startedAt");
