---
description: Run a bounded ScholarChain Hadoop-to-Spark-to-load data pipeline through the approved script, via deploy-engineer.
argument-hint: <environment> <dataset-manifest-entry-or-subset> <commit-sha> [--max-core-nodes N]
---

# /run-pipeline

Responsible agent: `deploy-engineer` (lifecycle stage L18). It runs
`scripts/run-bounded-pipeline.sh` only. Local bounded runs for development stay in the owning
engineer's phase (`hadoop-engineer` or `spark-engineer`) and do not use this command.

Arguments: `$ARGUMENTS`, in order: environment, selected dataset subset from
`datasets/dataset-manifest.yaml`, commit SHA, and an optional EMR capacity bound.

## Gates

1. The dataset subset exists in the manifest with checksums, and dataset validation has passed.
2. `git status --porcelain` is empty, `HEAD` equals the commit SHA, and `sbt check` passed on it
   (fresh test marker).
3. Job artifacts were packaged from this commit (checksums recorded by `scripts/package.sh`).
4. The environment is approved (plan checksum recorded in the current `human-gate.md`).
5. **Scale bound**: the EMR capacity requested is within the approved bounded default. Anything
   larger is an expensive scale change and needs explicit human approval with a cost estimate.
6. The human approves the cloud run in this session. The script invocation is also
   permission-prompted.

## Work order to send to deploy-engineer

```text
Use the deploy-engineer agent to run the bounded ScholarChain pipeline for <subset> on <env> at
commit <sha>, via bash scripts/run-bounded-pipeline.sh <env> <subset> [--max-core-nodes N].
Record dataset snapshot, run IDs, configuration, output locations, Hadoop counters, Spark
invariant counts, duration, and estimated cost. Do not edit scripts or code; do not terminate,
resize, or create EMR clusters outside the script. Return the standard report contract.
```
