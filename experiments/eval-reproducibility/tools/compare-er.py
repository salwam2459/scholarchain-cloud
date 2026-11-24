#!/usr/bin/env python3
"""compare-er.py - compare an entity-resolution replay summary with the recorded one (group 7).

Owner: experiment-engineer. Standard library only.

The replay runs scholarchain.er.run.ResolveCandidates from the fresh clone with the recorded
invocation of er-exp-a-20261121T223026Z (same inputs, attempt nonce, decidedAt and LLM client). Its
_reports/summary.json is compared with the recorded one field by field. Only runId is masked: it
is derived from the code version, which is code.commitSha here and 667a074 there. Every other
difference is listed, never hidden.

USAGE
  python3 compare-er.py --replay <summary.json> --reference <summary.json> --out <new file>
EXIT CODES: 0 equal apart from the masked fields; 1 a difference or an unreadable input; 2 usage.
"""
import json
import sys

MASKED = ["runId"]


def walk(a, b, path, out):
    if isinstance(a, dict) and isinstance(b, dict):
        for k in sorted(set(a) | set(b)):
            p = "%s.%s" % (path, k)
            if k not in a:
                out.append({"path": p, "reference": "<absent>", "replay": b[k]})
            elif k not in b:
                out.append({"path": p, "reference": a[k], "replay": "<absent>"})
            else:
                walk(a[k], b[k], p, out)
    elif isinstance(a, list) and isinstance(b, list) and len(a) == len(b):
        for i, (x, y) in enumerate(zip(a, b)):
            walk(x, y, "%s[%d]" % (path, i), out)
    elif a != b or type(a) is not type(b):
        out.append({"path": path, "reference": a, "replay": b})


def main(argv):
    a = dict(zip(argv[0::2], argv[1::2]))
    if len(argv) % 2 or set(a) != {"--replay", "--reference", "--out"}:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        with open(a["--replay"], encoding="utf-8") as f:
            rep = json.load(f)
        with open(a["--reference"], encoding="utf-8") as f:
            ref = json.load(f)
    except (OSError, ValueError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    masked = {k: {"reference": ref.get(k), "replay": rep.get(k)} for k in MASKED}
    diffs = []
    walk({k: v for k, v in ref.items() if k not in MASKED}, {k: v for k, v in rep.items() if k not in MASKED}, "$", diffs)
    result = {"schemaVersion": "eval-er-replay-v1", "masked": masked, "maskedReason": "runId is derived from the code version",
              "differences": diffs, "result": "equal apart from runId" if not diffs else "DIFFERENT",
              "replaySummary": rep}
    try:
        with open(a["--out"], "x", encoding="utf-8") as f:
            f.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK differences=%d" % len(diffs))
    return 0 if not diffs else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
