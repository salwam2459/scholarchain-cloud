---
description: Run an approved ScholarChain experiment manifest (elasticity, load, retrieval, failure, evaluation) through experiment-engineer.
argument-hint: <experiments/<id>/manifest.yaml> <environment>
---

# /experiment

Responsible agent: `experiment-engineer` (lifecycle stage L20).

Arguments: `$ARGUMENTS`, in order: path to a committed experiment manifest, then the target
environment.

## Gates

1. The manifest is committed and states hypothesis, workload, concurrency levels, resource bounds,
   cost bound, duration, metrics, and stop conditions. The human approved it in the current phase
   `human-gate.md`.
2. The target environment is deployed, healthy (latest smoke test passed), and approved.
3. `git status --porcelain` is empty, and the commit SHA is recorded.
4. Concurrency, EMR capacity, ECS maximums, and model-call budgets do not exceed the manifest.
   Raising them is an expensive scale change that needs a new human approval.
5. No production code, configuration default, prompt, or infrastructure change happens during the
   run. A change means a new experiment ID.

## Work order to send to experiment-engineer

```text
Use the experiment-engineer agent to execute <manifest> against <env> via
bash scripts/run-experiment.sh <manifest>. Write raw results to
experiments/<id>/runs/<run-id>/raw/ (write-once), derived outputs to experiments/<id>/derived/,
record commit SHA, dataset snapshot, configuration, resource limits, synchronized start/end times,
Region, and run IDs. Keep failed runs. Do not modify production code. Return the standard report contract.
```
