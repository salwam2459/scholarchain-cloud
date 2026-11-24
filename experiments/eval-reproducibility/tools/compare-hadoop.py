#!/usr/bin/env python3
"""compare-hadoop.py - compare a local Hadoop replay with Experiment A's Hadoop arm (group 7).

Owner: experiment-engineer. Standard library only.

The replay is scripts/run-local-pipeline.sh (LocalJobRunner) on A's pinned inputs. It is compared
by record counts only: per job the TaskCounter record counters, and per J09 export table the
record count of the export manifest, against A1's committed derived tables hadoop-jobs.tsv and
hadoop-outputs.tsv. Task counts, bytes, spills and times depend on the runner, the reducer count
and the machine, so they are reported for information, never compared.

USAGE
  python3 compare-hadoop.py --local-output <LOCAL_OUTPUT_ROOT>/<run token>/output
      --a-derived <experiments/exp-a-pipeline-baseline/derived/<A1 runId>> --out-json <new> --out-tsv <new>
EXIT CODES: 0 every compared count is equal; 1 a count differs or an input is missing (files are
  still written when the inputs could be read); 2 usage.
"""
import csv
import json
import os
import sys

RECORD_COUNTERS = ["MAP_INPUT_RECORDS", "MAP_OUTPUT_RECORDS", "REDUCE_INPUT_RECORDS", "REDUCE_OUTPUT_RECORDS"]
INFO_COUNTERS = ["SPILLED_RECORDS", "REDUCE_SHUFFLE_BYTES"]
TASK = "org.apache.hadoop.mapreduce.TaskCounter"


def tsv(path):
    with open(path, encoding="utf-8", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def find_reports(root):
    counters, manifest = {}, None
    for dirpath, _, files in os.walk(root):
        if os.path.basename(dirpath) != "_reports":
            continue
        if "counters.json" in files:
            with open(os.path.join(dirpath, "counters.json"), encoding="utf-8") as f:
                c = json.load(f)
            counters[c.get("job")] = c
        if "export-manifest.json" in files:
            with open(os.path.join(dirpath, "export-manifest.json"), encoding="utf-8") as f:
                manifest = json.load(f)
    return counters, manifest


def as_int(v):
    try:
        return int(v)
    except (TypeError, ValueError):
        return None


def main(argv):
    a = dict(zip(argv[0::2], argv[1::2]))
    if len(argv) % 2 or set(a) != {"--local-output", "--a-derived", "--out-json", "--out-tsv"}:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        counters, manifest = find_reports(a["--local-output"])
        jobs = tsv(os.path.join(a["--a-derived"], "hadoop-jobs.tsv"))
        tables = tsv(os.path.join(a["--a-derived"], "hadoop-outputs.tsv"))
    except (OSError, ValueError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    rows, diffs, compared = [], [], 0
    for j in jobs:
        job = j["job"]
        local = (counters.get(job) or {}).get("counters", {}).get(TASK, {})
        for k in RECORD_COUNTERS + INFO_COUNTERS:
            want, got = as_int(j.get(k)), as_int(local.get(k)) if job in counters else None
            kind = "compared" if k in RECORD_COUNTERS else "information"
            ok = (want == got) if kind == "compared" else None
            if kind == "compared":
                compared += 1
                if not ok:
                    diffs.append("%s %s: A1 %s, replay %s" % (job, k, want, got))
            rows.append({"scope": "job", "name": job, "metric": k, "a1": want, "replay": got, "kind": kind,
                         "result": "" if ok is None else ("equal" if ok else "DIFFERENT")})
    local_tables = {t.get("table"): t.get("records") for t in (manifest or {}).get("tables", [])}
    for t in tables:
        name = t["table"]
        if name.startswith("("):
            continue
        want, got = as_int(t.get("records")), as_int(local_tables.get(name))
        compared += 1
        if want != got:
            diffs.append("table %s: A1 %s, replay %s" % (name, want, got))
        rows.append({"scope": "table", "name": name, "metric": "records", "a1": want, "replay": got, "kind": "compared",
                     "result": "equal" if want == got else "DIFFERENT"})
    missing = [j["job"] for j in jobs if j["job"] not in counters]
    if manifest is None:
        diffs.append("the replay wrote no J09 export manifest")
    for m in missing:
        diffs.append("the replay has no counters report for %s" % m)
    result = {"schemaVersion": "eval-hadoop-replay-v1", "a1Derived": os.path.basename(a["--a-derived"].rstrip("/")),
              "replayRunId": next(iter(counters.values()), {}).get("runId"), "jobsCompared": len(jobs) - len(missing),
              "countsCompared": compared, "differences": diffs, "result": "equal record counts" if not diffs else "DIFFERENT",
              "rule": "per job %s and per J09 export table records must be equal; %s are information only" % (", ".join(RECORD_COUNTERS), ", ".join(INFO_COUNTERS)),
              "rows": rows}
    try:
        with open(a["--out-json"], "x", encoding="utf-8") as f:
            f.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
        with open(a["--out-tsv"], "x", encoding="utf-8") as f:
            f.write("scope\tname\tmetric\ta1\treplay\tkind\tresult\n")
            for r in rows:
                f.write("\t".join("" if r[k] is None else str(r[k]) for k in ("scope", "name", "metric", "a1", "replay", "kind", "result")) + "\n")
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK compared=%d differences=%d" % (compared, len(diffs)))
    return 0 if not diffs else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
