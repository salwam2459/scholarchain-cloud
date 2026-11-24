#!/usr/bin/env python3
"""reports.py - copy and summarize the sbt JUnit XML reports of the fresh-clone build (group 7).

Owner: experiment-engineer. Standard library only.

USAGE
  python3 reports.py copy --clone <dir> --to <new dir> --replace TOKEN=VALUE...
      Copies every <module>/target/test-reports/TEST-*.xml of the clone to <to>/<module>/, keeping
      the module path. Each copy drops the <properties> elements (JVM system properties: user name,
      class path, home) and the hostname attribute, and replaces each VALUE with <TOKEN>, so no
      local path or user name reaches raw output.
  python3 reports.py summary --reports <dir> --sbt-exit <code> --out <new file>
      Writes per-module and total suites, tests, failures, errors and skipped.
EXIT CODES: 0 done; 1 no report found or a report is unreadable; 2 usage.
"""
import json
import os
import sys
import xml.etree.ElementTree as ET


def copy(clone, to, subs):
    found = 0
    for dirpath, dirnames, files in os.walk(clone):
        dirnames[:] = [d for d in dirnames if d not in (".git", "node_modules")]
        if os.path.basename(dirpath) != "test-reports" or os.path.basename(os.path.dirname(dirpath)) != "target":
            continue
        module = os.path.relpath(os.path.dirname(os.path.dirname(dirpath)), clone).replace(os.sep, "/")
        for name in sorted(files):
            if not (name.startswith("TEST-") and name.endswith(".xml")):
                continue
            tree = ET.parse(os.path.join(dirpath, name))
            root = tree.getroot()
            for parent in [root] + list(root.iter()):
                for child in list(parent):
                    if child.tag == "properties":
                        parent.remove(child)
            for el in root.iter():
                el.attrib.pop("hostname", None)
            text = ET.tostring(root, encoding="unicode")
            for k, v in subs:
                text = text.replace(v, "<%s>" % k)
            dest = os.path.join(to, module if module != "." else "root")
            os.makedirs(dest, exist_ok=True)
            with open(os.path.join(dest, name), "x", encoding="utf-8") as f:
                f.write('<?xml version="1.0" encoding="UTF-8"?>\n' + text + "\n")
            found += 1
    return found


def summary(reports, sbt_exit):
    mods, total = {}, {"suites": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for dirpath, _, files in os.walk(reports):
        for name in sorted(files):
            if not name.endswith(".xml"):
                continue
            mod = os.path.relpath(dirpath, reports).replace(os.sep, "/")
            m = mods.setdefault(mod, {"suites": 0, "tests": 0, "failures": 0, "errors": 0, "skipped": 0})
            root = ET.parse(os.path.join(dirpath, name)).getroot()
            for case in root.iter("testcase"):
                m["tests"] += 1
                for tag, key in (("failure", "failures"), ("error", "errors"), ("skipped", "skipped")):
                    if case.find(tag) is not None:
                        m[key] += 1
            m["suites"] += 1
    for m in mods.values():
        for k in total:
            total[k] += m[k]
    return {"schemaVersion": "eval-build-summary-v1", "sbtCleanCheckExit": sbt_exit, "passed": sbt_exit == 0,
            "modules": dict(sorted(mods.items())), "total": total}


def main(argv):
    try:
        if argv[:1] == ["copy"]:
            a = dict(zip(argv[1:5:2], argv[2:6:2]))
            subs = [tuple(x.split("=", 1)) for x in argv[6:]] if argv[5:6] == ["--replace"] else []
            subs = sorted([s for s in subs if len(s) == 2 and s[1]], key=lambda kv: len(kv[1]), reverse=True)
            if set(a) != {"--clone", "--to"}:
                raise ValueError
            n = copy(a["--clone"], a["--to"], subs)
            print("OK reports=%d" % n)
            return 0 if n else 1
        if argv[:1] == ["summary"] and len(argv) == 7:
            a = dict(zip(argv[1::2], argv[2::2]))
            s = summary(a["--reports"], int(a["--sbt-exit"]))
            with open(a["--out"], "x", encoding="utf-8") as f:
                f.write(json.dumps(s, indent=2, sort_keys=True) + "\n")
            print("OK tests=%d failures=%d errors=%d" % (s["total"]["tests"], s["total"]["failures"], s["total"]["errors"]))
            return 0 if s["total"]["suites"] else 1
    except (ValueError, KeyError, IndexError):
        pass
    except (ET.ParseError, OSError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
