#!/usr/bin/env python3
"""known-graph.py - known small-graph test results from sbt JUnit XML (Phase 16, group 2).

Owner: experiment-engineer. Standard library only.

The known small graphs are the hand-checkable fixtures of the Spark test suites (modules/spark,
owner spark-engineer). This tool does not run them: it reads the JUnit XML reports that
`sbt clean check` wrote in the fresh clone of group 7 (eval-reproducibility), so the result is
tied to a recorded clean build at code.commitSha.

USAGE
  python3 known-graph.py --reports <dir with TEST-*.xml> --out <new file>
EXIT CODES: 0 written and every required suite passed; 1 a required suite is missing or has a
  failing, erroring or skipped test (the file is still written); 2 usage.
"""
import json
import os
import sys
import xml.etree.ElementTree as ET

PACKAGE = "scholarchain.spark."
SUITES = [
    ("KnownGraphSpec", "degree, weights, first and last years, representative works, canonical edges and support (jobs 1 to 3)"),
    ("ComponentsSpec", "connected components per window"),
    ("ConnectedLabelsSpec", "connected-label propagation (component labels)"),
    ("PathsSpec", "bounded shortest paths, ties, depth bound, unreachable pairs"),
    ("CommunitiesSpec", "communities, cross-community edges and bridge measures"),
    ("CorenessSpec", "k-core (coreness)"),
    ("TemporalSpec", "temporal changes between windows"),
]


def read_suite(path):
    root = ET.parse(path).getroot()
    suites = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
    cases = []
    for s in suites:
        for c in s.iter("testcase"):
            status = "passed"
            for tag in ("failure", "error", "skipped"):
                if c.find(tag) is not None:
                    status = tag
            cases.append({"name": c.get("name", ""), "status": status, "timeSeconds": c.get("time")})
    return cases


def main(argv):
    if len(argv) != 4 or argv[0] != "--reports" or argv[2] != "--out":
        print(__doc__, file=sys.stderr)
        return 2
    reports, out = argv[1], argv[3]
    result, ok = {"schemaVersion": "eval-known-graph-v1", "source": "sbt JUnit XML of the group 7 fresh-clone build", "suites": []}, True
    for name, covers in SUITES:
        path = os.path.join(reports, "TEST-%s%s.xml" % (PACKAGE, name))
        entry = {"suite": PACKAGE + name, "covers": covers, "file": os.path.basename(path)}
        if not os.path.isfile(path):
            entry.update(status="MISSING", tests=0)
            ok = False
        else:
            try:
                cases = read_suite(path)
            except ET.ParseError as e:
                entry.update(status="UNREADABLE", tests=0, error=str(e))
                ok = False
            else:
                counts = {k: sum(1 for c in cases if c["status"] == k) for k in ("passed", "failure", "error", "skipped")}
                good = len(cases) > 0 and counts["passed"] == len(cases)
                entry.update(status="passed" if good else "FAILED", tests=len(cases), **counts, cases=cases)
                ok = ok and good
        result["suites"].append(entry)
    result["allPassed"] = ok
    result["tests"] = sum(s["tests"] for s in result["suites"])
    try:
        with open(out, "x", encoding="utf-8") as f:
            f.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK suites=%d tests=%d allPassed=%s" % (len(SUITES), result["tests"], ok))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
