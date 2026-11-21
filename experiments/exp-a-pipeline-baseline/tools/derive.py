#!/usr/bin/env python3
"""derive.py - rebuild Experiment A tables, plots, results summary, and limitations from raw data.

Owner: experiment-engineer (experiments/**). AWS-free, Python 3 standard library only.

USAGE
  python3 -I experiments/exp-a-pipeline-baseline/tools/derive.py --run-dir \
      experiments/exp-a-pipeline-baseline/runs/<runId> [--reference-counters <dir>]

  --reference-counters defaults to docs/agent-runs/phase-04/pipeline/counters (the Phase 4 local
  run on the same two DBLP slices). Hadoop code changed after Phase 4, so that comparison is
  reported as information, never as a pass or fail.

WHAT IT DOES
  1 verifies raw/SHA256SUMS against every file under raw/ and refuses on any mismatch, missing,
    or extra file (raw data is immutable; derived data must come from exactly the sealed bytes);
  2 reads raw/import-record.json, raw/hadoop/** (steps, run-summary.txt, reports/**/counters.json),
    raw/spark/** (steps, run-summary.txt, reports/summary.json), raw/metrics/** (CloudWatch
    get-metric-data exports);
  3 writes experiments/exp-a-pipeline-baseline/derived/<runId>/:
      steps.tsv hadoop-jobs.tsv spark-groups.tsv checks.tsv failures.tsv inputs-j01.tsv
      reference-parity.tsv cloudwatch.tsv summary.json results.md
      plots/step-durations.svg plots/hadoop-records.svg plots/spark-shuffle.svg
  The output is deterministic (sorted rows, no generation timestamp), so a rerun on the same raw
  data is byte-identical; that is the reproducibility check. The output directory is replaced
  as a whole. Raw files are only read.
EXIT: 0 written; 2 refused (integrity failure or unusable input).
"""

import argparse
import hashlib
import json
import os
import shutil
import sys
import tempfile

EXP_ID = "exp-a-pipeline-baseline"
HADOOP_TASK = "org.apache.hadoop.mapreduce.TaskCounter"
HADOOP_JOB = "org.apache.hadoop.mapreduce.JobCounter"
JOB_COUNTERS = ["TOTAL_LAUNCHED_MAPS", "TOTAL_LAUNCHED_REDUCES", "NUM_FAILED_MAPS",
                "NUM_FAILED_REDUCES", "NUM_KILLED_MAPS", "NUM_KILLED_REDUCES",
                "MILLIS_MAPS", "MILLIS_REDUCES"]
TASK_COUNTERS = ["MAP_INPUT_RECORDS", "MAP_OUTPUT_RECORDS", "REDUCE_INPUT_RECORDS",
                 "REDUCE_OUTPUT_RECORDS", "REDUCE_SHUFFLE_BYTES", "SPILLED_RECORDS"]
SPARK_FIELDS = ["jobs", "stages", "tasks", "inputRecords", "outputRecords", "shuffleReadBytes",
                "shuffleReadRecords", "shuffleWriteBytes", "shuffleWriteRecords"]
# records_kept of the two pinned DBLP slices (datasets/dataset-manifest.yaml), keyed by path suffix.
EXPECTED_J01 = {"prefixes=journals+conf_n=10000/dblp.xml": 10000, "prefixes=journals_n=5000/dblp.xml": 5000}


def refuse(msg):
    sys.stderr.write("REFUSED: %s\n" % msg)
    sys.exit(2)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_seal(raw):
    sums = os.path.join(raw, "SHA256SUMS")
    if not os.path.isfile(sums):
        refuse("raw/SHA256SUMS missing; the run was never sealed")
    listed = {}
    with open(sums, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            digest, name = line[:64], line[66:]
            listed[os.path.normpath(name)] = digest
    present = set()
    for root, _dirs, files in os.walk(raw):
        for n in files:
            rel = os.path.normpath(os.path.relpath(os.path.join(root, n), raw))
            if rel != "SHA256SUMS":
                present.add(rel)
    if present != set(listed):
        refuse("raw/ files differ from SHA256SUMS (extra %s, missing %s)"
               % (sorted(present - set(listed))[:5], sorted(set(listed) - present)[:5]))
    for rel, digest in sorted(listed.items()):
        if sha256(os.path.join(raw, rel)) != digest:
            refuse("checksum mismatch for raw/%s" % rel)
    return len(listed)


def load_json(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def kv_file(path):
    out = {}
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as f:
            for line in f:
                if "=" in line:
                    k, v = line.rstrip("\n").split("=", 1)
                    out.setdefault(k, v)
    return out


def find(root, name):
    hits = []
    for r, _d, files in os.walk(root):
        for n in files:
            if n == name:
                hits.append(os.path.join(r, n))
    return sorted(hits)


def num(v):
    if isinstance(v, (int, float)):
        return int(v) if float(v).is_integer() else v
    return None


def fmt(v):
    return "absent" if v is None else str(v)


def write_tsv(path, header, rows):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\t".join(header) + "\n")
        for r in rows:
            f.write("\t".join(fmt(x) for x in r) + "\n")


def svg_bars(path, title, unit, items):
    """Horizontal bar chart; items = [(label, value)]. Absent values are drawn as 'absent'."""
    w, left, bar, gap, top = 760, 260, 18, 6, 40
    h = top + len(items) * (bar + gap) + 30
    vals = [v for _l, v in items if isinstance(v, (int, float))]
    vmax = max(vals) if vals and max(vals) > 0 else 1
    esc = lambda s: str(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" font-family="sans-serif" font-size="12">' % (w, h),
           '<text x="10" y="22" font-size="14">%s (%s)</text>' % (esc(title), esc(unit))]
    for i, (label, v) in enumerate(items):
        y = top + i * (bar + gap)
        out.append('<text x="%d" y="%d" text-anchor="end">%s</text>' % (left - 8, y + 13, esc(label)))
        if isinstance(v, (int, float)):
            bw = int((w - left - 90) * (v / vmax))
            out.append('<rect x="%d" y="%d" width="%d" height="%d" fill="#4a78a8"/>' % (left, y, max(bw, 1), bar))
            out.append('<text x="%d" y="%d">%s</text>' % (left + max(bw, 1) + 6, y + 13, esc(v)))
        else:
            out.append('<text x="%d" y="%d" fill="#a33">absent</text>' % (left, y + 13))
    if not items:
        out.append('<text x="10" y="%d" fill="#a33">no data in raw/</text>' % (top + 12))
    out.append("</svg>")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(out) + "\n")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True)
    ap.add_argument("--reference-counters", default=None)
    a = ap.parse_args()

    run_dir = os.path.abspath(a.run_dir)
    raw = os.path.join(run_dir, "raw")
    run_id = os.path.basename(run_dir.rstrip(os.sep))
    exp_root = os.path.dirname(os.path.dirname(run_dir))
    if os.path.basename(exp_root) != EXP_ID or os.path.basename(os.path.dirname(run_dir)) != "runs":
        refuse("--run-dir must be experiments/%s/runs/<runId>" % EXP_ID)
    repo = os.path.dirname(os.path.dirname(exp_root))
    ref_dir = a.reference_counters or os.path.join(repo, "docs", "agent-runs", "phase-04", "pipeline", "counters")
    n_files = verify_seal(raw)

    rec = load_json(os.path.join(raw, "import-record.json"))
    if not isinstance(rec, dict) or rec.get("runId") != run_id:
        refuse("raw/import-record.json missing, unreadable, or for another run ID")
    limitations = [str(x) for x in (rec.get("limitations") or [])]

    # ---- steps
    steps = rec.get("steps") or []
    step_rows = [(s.get("arm"), s.get("id"), s.get("name"), s.get("state"), s.get("startUtc"),
                  s.get("endUtc"), s.get("durationSeconds")) for s in steps]
    step_rows.sort(key=lambda r: (str(r[0]), str(r[4]), str(r[1])))

    # ---- hadoop counters
    hadoop_rows, j01_rows, hadoop_reports = [], [], {}
    for p in find(os.path.join(raw, "hadoop", "reports"), "counters.json"):
        d = load_json(p)
        if not isinstance(d, dict) or "job" not in d:
            limitations.append("unreadable Hadoop counters report: %s" % os.path.relpath(p, raw))
            continue
        hadoop_reports[d["job"]] = d
    for job in sorted(hadoop_reports):
        d = hadoop_reports[job]
        c = d.get("counters") or {}
        jc, tc = c.get(HADOOP_JOB) or {}, c.get(HADOOP_TASK) or {}
        hadoop_rows.append([job, d.get("hadoopJobId"), d.get("reducers")]
                           + [num(jc.get(k)) for k in JOB_COUNTERS] + [num(tc.get(k)) for k in TASK_COUNTERS])
        if job.startswith("j01"):
            for inp in d.get("inputs") or []:
                path = str(inp.get("path", ""))
                exp = next((v for k, v in EXPECTED_J01.items() if path.endswith(k)), None)
                got = num(inp.get("inputRecords"))
                j01_rows.append([path.rsplit("/dblp-xml-slices/", 1)[-1], got, exp,
                                 "absent" if exp is None or got is None else ("equal" if got == exp else "DIFFERENT")])
    if os.path.isdir(os.path.join(raw, "hadoop")) and not hadoop_reports:
        limitations.append("no Hadoop counters reports in raw/hadoop/reports/; record and task counts are absent")
    if hadoop_reports and not any((r.get("counters") or {}).get(HADOOP_JOB) for r in hadoop_reports.values()):
        limitations.append("no org.apache.hadoop.mapreduce.JobCounter group in any report; launched and failed task counts are absent")

    # ---- reference parity (information only)
    parity_rows = []
    for job in sorted(hadoop_reports):
        ref = load_json(os.path.join(ref_dir, "%s.counters.json" % job))
        if not isinstance(ref, dict):
            parity_rows.append([job, "*", None, None, "no reference"])
            continue
        emr_c, ref_c = hadoop_reports[job].get("counters") or {}, ref.get("counters") or {}
        for g in sorted(set(emr_c) | set(ref_c)):
            if not g.startswith("scholarchain"):
                continue
            for k in sorted(set(emr_c.get(g) or {}) | set(ref_c.get(g) or {})):
                e, r = num((emr_c.get(g) or {}).get(k)), num((ref_c.get(g) or {}).get(k))
                parity_rows.append([job, "%s.%s" % (g, k), r, e, "equal" if e == r else "different"])
    limitations.append("reference-parity.tsv compares with the Phase 4 local run; Hadoop code changed after Phase 4 "
                       "(Phases 5, 9, 11), so a difference is information to explain, not a failure")

    # ---- spark stage metrics
    spark_rows = []
    sp_summary = load_json(os.path.join(raw, "spark", "reports", "summary.json"))
    if isinstance(sp_summary, dict) and isinstance(sp_summary.get("stageMetrics"), dict):
        for g in sorted(sp_summary["stageMetrics"]):
            m = sp_summary["stageMetrics"][g] or {}
            spark_rows.append([g] + [num(m.get(k)) for k in SPARK_FIELDS])
    elif os.path.isdir(os.path.join(raw, "spark")):
        limitations.append("raw/spark/reports/summary.json missing or without stageMetrics; Spark task and shuffle counts are absent")

    # ---- cloudwatch
    cw_rows = []
    for r, _d, files in os.walk(os.path.join(raw, "metrics")):
        for n in sorted(files):
            if ".data-" not in n or not n.endswith(".json"):
                continue
            d = load_json(os.path.join(r, n)) or {}
            for res in d.get("MetricDataResults") or []:
                vals = [v for v in res.get("Values") or [] if isinstance(v, (int, float))]
                cw_rows.append([res.get("Label"), len(vals),
                                round(sum(vals) / len(vals), 4) if vals else None, max(vals) if vals else None])
    cw_rows.sort(key=lambda x: str(x[0]))
    if not cw_rows:
        limitations.append("no CloudWatch datapoints in raw/metrics/; archive-evidence.sh selects metrics whose dimension "
                           "values contain scholarchain-<env>, and EMR metrics carry JobFlowId=j-..., so EMR metrics may "
                           "never match (route to infra-engineer)")

    # ---- summaries
    hs, ss = kv_file(os.path.join(raw, "hadoop", "run-summary.txt")), kv_file(os.path.join(raw, "spark", "run-summary.txt"))
    def total(rows, i):
        vals = [r[i] for r in rows if isinstance(r[i], (int, float))]
        return sum(vals) if vals else None
    hi = {k: 3 + i for i, k in enumerate(JOB_COUNTERS + TASK_COUNTERS)}
    si = {k: 1 + i for i, k in enumerate(SPARK_FIELDS)}
    wall = {}
    for arm in ("hadoop", "spark"):
        ds = [r[6] for r in step_rows if r[0] == arm and isinstance(r[6], int)]
        wall[arm] = sum(ds) if ds else None
    failures = rec.get("failures") or []
    checks = rec.get("checks") or []
    summary = {
        "runId": run_id, "experimentId": EXP_ID, "outcome": rec.get("outcome"),
        "manifestSha256": (rec.get("manifest") or {}).get("sha256"),
        "approvalVerified": (rec.get("approval") or {}).get("verified"),
        "commitSha": (rec.get("code") or {}).get("commitSha"),
        "clusterIds": rec.get("clusterIds"), "region": rec.get("region"),
        "datasetSnapshot": rec.get("datasetSnapshot"),
        "startedAt": rec.get("startedAt"), "endedAt": rec.get("endedAt"),
        "rawFilesVerified": n_files,
        "hadoop": {"stepState": hs.get("pipelineStepState"), "stepWallSecondsSum": wall["hadoop"],
                   "instances": hs.get("instances"), "costEstimateUsd": hs.get("costEstimateUsd"),
                   "jobs": len(hadoop_rows),
                   **{k: total(hadoop_rows, hi[k]) for k in JOB_COUNTERS + TASK_COUNTERS}},
        "spark": {"stepState": ss.get("pipelineStepState"), "stepWallSecondsSum": wall["spark"],
                  "instances": ss.get("instances"), "costEstimateUsd": ss.get("costEstimateUsd"),
                  "runId": ss.get("runId"), "groups": len(spark_rows),
                  **{k: total(spark_rows, si[k]) for k in SPARK_FIELDS}},
        "estimatedCostUsdSum": rec.get("estimatedCostUsdSum"),
        "costBoundUsd": (rec.get("limitsApplied") or {}).get("costBoundUsd"),
        "checksPassed": sum(1 for c in checks if c.get("passed") is True), "checksFailed": sum(1 for c in checks if c.get("passed") is not True),
        "failures": len(failures),
        "j01InputParity": [r[3] for r in j01_rows],
        "referenceParity": {"equal": sum(1 for r in parity_rows if r[4] == "equal"),
                            "different": sum(1 for r in parity_rows if r[4] == "different")},
        "limitations": sorted(set(limitations)),
    }
    limitations_fixed = [
        "Cost is the run script's estimate (hourly estimate x (MAX_WALL_MINUTES + idle timeout) / 60), not billed cost; "
        "billed cost needs Cost Explorer after the billing delay, and cluster time before the first step is not included.",
        "One run at one capacity on one bounded corpus: a baseline, not a scaling curve; no variance estimate from n=1.",
        "Step durations include YARN scheduling and S3 I/O on a shared cluster; EMR managed scaling may change node count "
        "between or during steps, and the recorded instance count is the CLUSTER-VERIFY value before submission.",
        "Spark inputs are whatever SPARK_LOCAL_HADOOP_EXPORT and SPARK_LOCAL_ER_DECISIONS name in the approved Spark "
        "configuration; see the tree digests in raw/spark/run-summary.txt for their exact identity.",
    ]

    # ---- write (replace derived/<runId> as a whole)
    derived_root = os.path.join(exp_root, "derived")
    os.makedirs(derived_root, exist_ok=True)
    tmp = tempfile.mkdtemp(prefix=".tmp-", dir=derived_root)
    try:
        os.makedirs(os.path.join(tmp, "plots"))
        write_tsv(os.path.join(tmp, "steps.tsv"), ["arm", "stepId", "name", "state", "startUtc", "endUtc", "durationSeconds"], step_rows)
        write_tsv(os.path.join(tmp, "hadoop-jobs.tsv"), ["job", "hadoopJobId", "reducersConfigured"] + JOB_COUNTERS + TASK_COUNTERS, hadoop_rows)
        write_tsv(os.path.join(tmp, "spark-groups.tsv"), ["jobGroup"] + SPARK_FIELDS, spark_rows)
        write_tsv(os.path.join(tmp, "inputs-j01.tsv"), ["slice", "inputRecords", "datasetManifestRecordsKept", "result"], j01_rows)
        write_tsv(os.path.join(tmp, "reference-parity.tsv"), ["job", "counter", "phase04Local", "emr", "result"], parity_rows)
        write_tsv(os.path.join(tmp, "checks.tsv"), ["name", "passed", "detail"],
                  sorted([c.get("name"), c.get("passed"), c.get("detail")] for c in checks))
        write_tsv(os.path.join(tmp, "failures.tsv"), ["at", "step", "message"],
                  [[f.get("at"), f.get("step"), f.get("message")] for f in failures])
        write_tsv(os.path.join(tmp, "cloudwatch.tsv"), ["label", "datapoints", "average", "maximum"], cw_rows)
        with open(os.path.join(tmp, "summary.json"), "w", encoding="utf-8", newline="\n") as f:
            json.dump(summary, f, indent=2, sort_keys=True)
            f.write("\n")
        svg_bars(os.path.join(tmp, "plots", "step-durations.svg"), "EMR step wall-clock duration", "seconds",
                 [("%s %s" % (r[0], r[2]), r[6]) for r in step_rows])
        svg_bars(os.path.join(tmp, "plots", "hadoop-records.svg"), "Hadoop MAP_INPUT_RECORDS per job", "records",
                 [(r[0], r[hi["MAP_INPUT_RECORDS"]]) for r in hadoop_rows])
        svg_bars(os.path.join(tmp, "plots", "spark-shuffle.svg"), "Spark shuffle write per job group", "bytes",
                 [(r[0], r[si["shuffleWriteBytes"]]) for r in spark_rows])
        lines = ["# Experiment A results: %s" % run_id, "",
                 "Generated by tools/derive.py from the sealed raw/ of this run (%d files verified against SHA256SUMS)." % n_files,
                 "Every number below is copied from raw data; nothing is estimated here except where labelled.", "",
                 "## Summary", "",
                 "| Field | Value |", "|---|---|"]
        for k in ["outcome", "approvalVerified", "commitSha", "clusterIds", "region", "datasetSnapshot", "startedAt", "endedAt",
                  "estimatedCostUsdSum", "costBoundUsd", "checksPassed", "checksFailed", "failures"]:
            lines.append("| %s | %s |" % (k, fmt(summary[k])))
        for arm in ("hadoop", "spark"):
            for k in sorted(summary[arm]):
                lines.append("| %s.%s | %s |" % (arm, k, fmt(summary[arm][k])))
        lines += ["", "## Failures", ""]
        lines += ["- %s %s: %s" % (f.get("at"), f.get("step"), f.get("message")) for f in failures] or ["- none recorded"]
        lines += ["", "## Limitations", ""]
        lines += ["- %s" % x for x in limitations_fixed + summary["limitations"]]
        lines += ["", "Tables: steps.tsv, hadoop-jobs.tsv, spark-groups.tsv, inputs-j01.tsv, reference-parity.tsv, checks.tsv, "
                  "failures.tsv, cloudwatch.tsv. Plots: plots/*.svg.", ""]
        with open(os.path.join(tmp, "results.md"), "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(lines))
        dest = os.path.join(derived_root, run_id)
        if os.path.isdir(dest):
            shutil.rmtree(dest)
        os.replace(tmp, dest)
    except BaseException:
        shutil.rmtree(tmp, ignore_errors=True)
        raise
    print("derived=%s" % os.path.relpath(os.path.join(derived_root, run_id), repo).replace(os.sep, "/"))
    print("DONE status=DERIVED run_id=%s outcome=%s" % (run_id, summary["outcome"]))


if __name__ == "__main__":
    main()
