#!/usr/bin/env python3
"""collect.py - performance and elasticity figures from Experiments A and B (Phase 16, group 5).

Owner: experiment-engineer. Standard library only; no network, no AWS.

Reads only committed, redacted evidence: each run's derived/<runId>/ tables (summary.json,
steps.tsv, hadoop-jobs.tsv, failures.tsv, scaling.tsv when present) written by the experiment's
derive.py from its raw/, and checks each run's raw/SHA256SUMS. The evidence archives given are
verified by digest only (archive file sha256 equals its .sha256 sidecar); their content, which
holds unredacted values, is never read or copied.

USAGE
  python3 collect.py --repo <dir> --run <label>=<experimentId>/<runId>... [--archive <label>=<file>...]
      --out-json <new file> --out-tsv <new file>

MEASURED (per run): pipeline step wall seconds and states; throughput = MAP_INPUT_RECORDS and
  exported output records divided by the hadoop-pipeline-full step wall seconds; failed and killed
  task attempts; non-COMPLETED steps; recorded failures by step; scaling delays from the recorded
  capacity rows (scale-out request and provisioning, task-instance readiness, scale-in release and
  instance end); the estimated cost recorded by the run (an estimate, not billed cost).
  Spark arm (WO-16-G5-RERUN), when the run has a spark-collaboration step: its state and wall
  seconds, and from summary.json spark.*: jobs, stages, tasks, input and output records, shuffle
  read and write, instances, pipeline run ID and cost estimate; Spark throughput = output records
  and input records over the spark-collaboration step wall seconds, only for a COMPLETED step (a
  failed attempt has no figures, they stay null, never zero). Spark input records are the sum over
  derive.py's Spark job groups (spark-groups.tsv), so a record read by several jobs counts each time.
  sparkAttempts lists every given run with a spark-collaboration step, ordered by that step's
  start time; its ordinal is the position among the runs given, not a recorded attempt number.
NOT AVAILABLE: request latency p50, p95, p99 (no request-serving load was run: the serving path
  was never enabled); recovery time (no failure-recovery experiment was run).
EXIT CODES: 0 written; 1 an input is missing or a raw checksum or archive digest fails; 2 usage.
"""
import csv
import hashlib
import json
import os
import sys

NOT_AVAILABLE = {
    "latencyMillis": {"p50": None, "p95": None, "p99": None, "status": "not available",
                      "reason": "no request-serving load was run: the serving path was never enabled (api_service_enabled = false; every deployed run shows api_service=none), so no request latency exists to report"},
    "recoveryTimeSeconds": {"value": None, "status": "not measured",
                            "reason": "no failure-recovery experiment (failure injection) was run; the failed attempts of A and B are recorded failures, not injected faults with a measured recovery"},
}
PIPELINE_STEP = {"hadoop": "hadoop-pipeline-full", "spark": "spark-collaboration"}


class InputError(Exception):
    pass


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def tsv(path):
    if not os.path.isfile(path):
        return None
    with open(path, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def intval(v):
    try:
        return int(v)
    except (TypeError, ValueError):
        return None


def verify_raw(raw):
    sums = os.path.join(raw, "SHA256SUMS")
    if not os.path.isfile(sums):
        raise InputError("%s: no SHA256SUMS" % raw)
    bad, n = [], 0
    with open(sums, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            want, rel = line.split(None, 1)
            rel = rel.lstrip("*").strip()
            n += 1
            p = os.path.join(raw, rel)
            if not os.path.isfile(p) or sha256(p) != want:
                bad.append(rel)
    if bad:
        raise InputError("%s: %d file(s) fail SHA256SUMS, e.g. %s" % (raw, len(bad), bad[0]))
    return n


SPARK_FIELDS = ("jobs", "stages", "tasks", "inputRecords", "outputRecords", "shuffleReadBytes", "shuffleReadRecords",
                "shuffleWriteBytes", "shuffleWriteRecords")


def spark_figures(sp, step):
    """The Spark arm of one run, or None when the run has no spark-collaboration step."""
    if not step:
        return None
    completed = step["state"] == "COMPLETED"
    w = step["wallSeconds"]
    out = {"stepId": step["stepId"], "stepState": step["state"], "startUtc": step["startUtc"], "endUtc": step["endUtc"],
           "wallSeconds": w, "failure": step["failure"], "stepWallSecondsSum": sp.get("stepWallSecondsSum"), "clusterId": sp.get("clusterId"),
           "instances": sp.get("instances"), "pipelineRunId": sp.get("runId"), "costEstimateUsd": sp.get("costEstimateUsd")}
    for k in SPARK_FIELDS:
        out[k] = sp.get(k) if completed else None
    throughput = None
    if completed and w:
        inp, outp = out["inputRecords"], out["outputRecords"]
        throughput = {"wallSeconds": w,
                      "inputRecordsPerSecond": inp / w if inp is not None else None,
                      "outputRecordsPerSecond": outp / w if outp is not None else None,
                      "basis": "summary.json spark.inputRecords (summed over the Spark job groups; a record read by several jobs counts each time) and spark.outputRecords, over the spark-collaboration step wall time"}
    out["throughput"] = throughput
    return out


def spark_attempts(figures):
    rows = [(r["spark"]["startUtc"], r["label"], r) for r in figures if r.get("spark")]
    rows.sort(key=lambda x: (x[0], x[1]))
    return {"basis": "every given run with a spark-collaboration step, ordered by its start time; the ordinal is the position among the runs given",
            "attempts": [{"ordinal": i + 1, "label": lab, "runId": r["runId"], "clusterIds": r["clusterIds"],
                          "stepState": r["spark"]["stepState"], "startUtc": start, "wallSeconds": r["spark"]["wallSeconds"],
                          "failure": r["spark"]["failure"]}
                         for i, (start, lab, r) in enumerate(rows)]}


def run_figures(repo, label, exp_id, run_id):
    d = os.path.join(repo, "experiments", exp_id, "derived", run_id)
    raw = os.path.join(repo, "experiments", exp_id, "runs", run_id, "raw")
    if not os.path.isdir(d):
        raise InputError("%s: no derived directory experiments/%s/derived/%s" % (label, exp_id, run_id))
    verified = verify_raw(raw)
    with open(os.path.join(d, "summary.json"), encoding="utf-8") as f:
        s = json.load(f)
    steps = tsv(os.path.join(d, "steps.tsv")) or []
    jobs = tsv(os.path.join(d, "hadoop-jobs.tsv")) or []
    failures = tsv(os.path.join(d, "failures.tsv")) or []
    scaling = tsv(os.path.join(d, "scaling.tsv"))
    h = s.get("hadoop") or {}
    by_state, arms = {}, {}
    for st in steps:
        by_state[st["state"]] = by_state.get(st["state"], 0) + 1
        if st["name"].endswith(PIPELINE_STEP.get(st["arm"], "\0")):
            arms[st["arm"]] = {"stepId": st["stepId"], "state": st["state"], "startUtc": st["startUtc"],
                               "endUtc": st["endUtc"], "wallSeconds": intval(st["durationSeconds"]),
                               "failure": st.get("failure") or ""}
    hadoop = arms.get("hadoop")
    throughput = None
    if hadoop and hadoop["state"] == "COMPLETED" and hadoop["wallSeconds"]:
        w = hadoop["wallSeconds"]
        inp, outp = h.get("MAP_INPUT_RECORDS"), h.get("outputRecords")
        throughput = {"wallSeconds": w, "inputRecords": inp, "exportedRecords": outp,
                      "inputRecordsPerSecond": inp / w if inp is not None else None,
                      "exportedRecordsPerSecond": outp / w if outp is not None else None,
                      "basis": "MAP_INPUT_RECORDS summed over J01 to J09 and the exported J09 records, over the hadoop-pipeline-full step wall time"}
    spark = spark_figures(s.get("spark") or {}, arms.get("spark"))
    attempts = {}
    for k in ("NUM_FAILED_MAPS", "NUM_FAILED_REDUCES", "NUM_KILLED_MAPS", "NUM_KILLED_REDUCES"):
        vals = [intval(j.get(k)) for j in jobs]
        attempts[k] = {"sum": sum(v for v in vals if v is not None), "jobsReporting": sum(1 for v in vals if v is not None), "jobs": len(jobs)}
    fail_by_step = {}
    for f in failures:
        fail_by_step[f["step"]] = fail_by_step.get(f["step"], 0) + 1
    cap = s.get("capacity") or {}
    so, si = cap.get("scaleOut") or {}, cap.get("scaleIn") or {}
    scale = None
    if cap:
        scale = {
            "scaleOut": {"outcome": so.get("outcome"), "passed": so.get("passed"), "via": so.get("via"),
                         "stepsStartToRequestSeconds": so.get("requestLatencySeconds"),
                         "requestToProvisionedSeconds": so.get("provisionLatencySeconds"),
                         "taskInstanceCreatedToReadySeconds": so.get("taskReadyLatencySeconds"),
                         "requestRowUtc": so.get("requestRow"), "provisionedRowUtc": so.get("provisionedRow")},
            "scaleIn": {"outcome": si.get("outcome"), "passed": si.get("passed"),
                        "stepsEndToReleasedSeconds": si.get("releaseLatencySeconds"),
                        "stepsEndToInstanceEndSeconds": si.get("instanceEndLatencySeconds"),
                        "releasedRowUtc": si.get("releasedRow")},
            "peakRequested": cap.get("peakRequested"), "peakRunning": cap.get("peakRunning"),
            "events": cap.get("events"), "snapshots": cap.get("snapshots"),
            "criteria": [{k: r[k] for k in ("criterion", "outcome", "result")} for r in (scaling or [])],
            "source": "derived capacity rows (instance-group and list-instances snapshots), the recorded metrics, not configuration",
        }
    return {
        "label": label, "experimentId": exp_id, "runId": run_id, "outcome": s.get("outcome"),
        "commitSha": s.get("commitSha"), "manifestSha256": s.get("manifestSha256"), "datasetSnapshot": s.get("datasetSnapshot"),
        "clusterIds": s.get("clusterIds"), "instances": h.get("instances"), "rawFilesVerified": verified,
        "steps": {"byState": by_state, "pipeline": arms, "hadoopStepWallSecondsSum": h.get("stepWallSecondsSum")},
        "throughput": throughput,
        "spark": spark,
        "errors": {"taskAttempts": attempts, "stepsNotCompleted": sum(v for k, v in by_state.items() if k != "COMPLETED"),
                   "recordedFailuresByStep": fail_by_step, "runFailuresCount": s.get("failures"),
                   "checksFailed": s.get("checksFailed"), "checksPassed": s.get("checksPassed")},
        "scaling": scale,
        "cost": {"estimatedCostUsdSum": s.get("estimatedCostUsdSum"), "hadoopArmEstimateUsd": h.get("costEstimateUsd"),
                 "sparkArmEstimateUsd": spark["costEstimateUsd"] if spark else None,
                 "costBoundUsd": s.get("costBoundUsd"), "kind": "estimate recorded by the run (hourly estimate x bounded wall time), not billed cost"},
        **NOT_AVAILABLE,
    }


def archive_check(label, path):
    side = path + ".sha256"
    if not os.path.isfile(path) or not os.path.isfile(side):
        raise InputError("archive %s: file or .sha256 sidecar missing" % label)
    with open(side, encoding="utf-8") as f:
        recorded = f.read().split()[0]
    got = sha256(path)
    if got != recorded:
        raise InputError("archive %s: sha256 %s differs from its sidecar %s" % (label, got, recorded))
    return {"label": label, "file": os.path.basename(path), "sha256": got, "sidecarAgrees": True, "contentRead": False}


def flat_rows(runs):
    rows = [["label", "runId", "outcome", "metric", "value", "unit", "note"]]
    for r in runs:
        def add(metric, value, unit, note=""):
            rows.append([r["label"], r["runId"], r["outcome"] or "", metric, "" if value is None else str(value), unit, note])
        for arm, st in sorted(r["steps"]["pipeline"].items()):
            add("%s.pipelineStepWall" % arm, st["wallSeconds"], "seconds", st["state"])
        tp = r["throughput"]
        if tp:
            add("hadoop.inputRecordsPerSecond", tp["inputRecordsPerSecond"], "records-per-second")
            add("hadoop.exportedRecordsPerSecond", tp["exportedRecordsPerSecond"], "records-per-second")
        sp = r.get("spark")
        if sp:
            note = "" if sp["stepState"] == "COMPLETED" else "not produced (spark step %s)" % sp["stepState"]
            stp = sp["throughput"] or {}
            add("spark.inputRecordsPerSecond", stp.get("inputRecordsPerSecond"), "records-per-second", note)
            add("spark.outputRecordsPerSecond", stp.get("outputRecordsPerSecond"), "records-per-second", note)
            for k in SPARK_FIELDS:
                add("spark.%s" % k, sp[k], "bytes" if k.endswith("Bytes") else "count", note)
            add("spark.instances", sp["instances"], "count", "CLUSTER-VERIFY value before submission")
            add("spark.costEstimateUsd", sp["costEstimateUsd"], "usd", "estimate, not billed")
        for k, v in sorted(r["errors"]["taskAttempts"].items()):
            add("hadoop.%s" % k, v["sum"], "count", "%d of %d jobs report the counter" % (v["jobsReporting"], v["jobs"]))
        add("stepsNotCompleted", r["errors"]["stepsNotCompleted"], "count")
        add("runFailuresRecorded", r["errors"]["runFailuresCount"], "count")
        sc = r["scaling"]
        if sc:
            add("scaleOut.outcome", sc["scaleOut"]["outcome"], "label")
            add("scaleOut.stepsStartToRequest", sc["scaleOut"]["stepsStartToRequestSeconds"], "seconds")
            add("scaleOut.requestToProvisioned", sc["scaleOut"]["requestToProvisionedSeconds"], "seconds")
            add("scaleOut.taskInstanceCreatedToReady", sc["scaleOut"]["taskInstanceCreatedToReadySeconds"], "seconds")
            add("scaleIn.outcome", sc["scaleIn"]["outcome"], "label")
            add("scaleIn.stepsEndToReleased", sc["scaleIn"]["stepsEndToReleasedSeconds"], "seconds")
            ends = sc["scaleIn"]["stepsEndToInstanceEndSeconds"] or []
            add("scaleIn.stepsEndToInstanceEnd", ",".join(str(x) for x in ends) if ends else None, "seconds")
        add("estimatedCostUsdSum", r["cost"]["estimatedCostUsdSum"], "usd", "estimate, not billed")
        add("latency.p50", None, "milliseconds", "not available")
        add("latency.p95", None, "milliseconds", "not available")
        add("latency.p99", None, "milliseconds", "not available")
        add("recoveryTime", None, "seconds", "not measured")
    return "\n".join("\t".join(x) for x in rows) + "\n"


def main(argv):
    repo, runs, archives, out_json, out_tsv = None, [], [], None, None
    i = 0
    try:
        while i < len(argv):
            k, v = argv[i], argv[i + 1]
            if k == "--repo":
                repo = v
            elif k == "--run":
                label, rest = v.split("=", 1)
                exp_id, run_id = rest.split("/", 1)
                runs.append((label, exp_id, run_id))
            elif k == "--archive":
                label, path = v.split("=", 1)
                archives.append((label, path))
            elif k == "--out-json":
                out_json = v
            elif k == "--out-tsv":
                out_tsv = v
            else:
                raise ValueError(k)
            i += 2
        if not (repo and runs and out_json and out_tsv):
            raise ValueError("missing option")
    except (ValueError, IndexError):
        print(__doc__, file=sys.stderr)
        return 2
    try:
        figures = [run_figures(repo, *r) for r in runs]
        checked = [archive_check(*a) for a in archives]
    except (InputError, OSError, KeyError, ValueError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    walls = [(r["label"], r["throughput"]["wallSeconds"]) for r in figures if r["throughput"]]
    result = {
        "schemaVersion": "eval-perf-elasticity-v1",
        "runs": figures,
        "archives": checked,
        "sparkAttempts": spark_attempts(figures),
        "variability": {
            "hadoopPipelineWallSeconds": dict(walls),
            "sparkPipelineWallSeconds": {r["label"]: r["spark"]["wallSeconds"] for r in figures
                                         if r.get("spark") and r["spark"]["stepState"] == "COMPLETED"},
            "note": "the completed Hadoop runs read the same pinned inputs but differ in configuration (A: 4 reducers on 3 instances; B: 16 reducers with a task-group scale-out), so they are not repeats of one configuration and no interval is computed; each B attempt is a single observation of its scaling behaviour",
            "sparkNote": "%d of the %d given runs with a Spark step completed it; no interval is computed from %s" % (
                sum(1 for r in figures if r.get("spark") and r["spark"]["stepState"] == "COMPLETED"),
                sum(1 for r in figures if r.get("spark")),
                "a single observation" if sum(1 for r in figures if r.get("spark") and r["spark"]["stepState"] == "COMPLETED") <= 1
                else "runs that are not declared repeats of one configuration"),
        },
    }
    try:
        with open(out_json, "x", encoding="utf-8") as f:
            f.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
        with open(out_tsv, "x", encoding="utf-8") as f:
            f.write(flat_rows(figures))
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK runs=%d archives=%d" % (len(figures), len(checked)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
