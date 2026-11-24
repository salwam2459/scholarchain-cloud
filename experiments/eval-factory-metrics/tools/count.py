#!/usr/bin/env python3
"""count.py - agentic-factory metrics counted from docs/agent-runs/ (Phase 16, group 6).

Owner: experiment-engineer. Standard library and git only; no network, no AWS, no model judging.

Every file is read from the tree of --commit with git (ls-tree, cat-file), never from the working
tree, so the counts are a function of the commit and the rules file. Every counted item cites its
file and line in the items table. Rules marked needsHumanConfirmation are pattern matches: their
items are candidates that a human confirms before the count is reported as the metric.

USAGE
  python3 count.py --repo <dir> --commit <sha> --rules <counting-rules.json> --out-json <new file> --out-items <new file>
                   [--mask TOKEN=VALUE ...]
  --mask replaces each local root VALUE in excerpts with <TOKEN> (longest value first, empty values
  ignored), the token form of experiments/_eval/lib/sanitize.py filter, so a doc line that quotes a
  local absolute path does not fail the runner's local-path scan. Counts and citations are unchanged.
EXIT CODES: 0 written; 1 git or rules error; 2 usage.
"""
import hashlib
import importlib.util
import json
import os
import re
import subprocess
import sys

_spec = importlib.util.spec_from_file_location(
    "eval_sanitize", os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "_eval", "lib", "sanitize.py"))
sanitize = importlib.util.module_from_spec(_spec)
sys.dont_write_bytecode = True  # no __pycache__ under experiments/_eval/lib (a clean tree is a run precondition)
_spec.loader.exec_module(sanitize)
MASKS = []

SEVERITIES = ["critical", "major", "minor"]
TWELVE = re.compile(r"(?<![0-9])[0-9]{12}(?![0-9])")
EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
PHASE = re.compile(r"^docs/agent-runs/phase-([0-9]{2})/")


class RuleError(Exception):
    pass


def git(repo, *args):
    p = subprocess.run(["git", "-C", repo] + list(args), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode != 0:
        raise RuleError("git %s: %s" % (" ".join(args[:2]), p.stderr.decode("utf-8", "replace").strip()))
    return p.stdout


def load_tree(repo, commit):
    names = git(repo, "ls-tree", "-r", "--name-only", commit, "--", "docs/agent-runs").decode("utf-8").splitlines()
    files = {}
    for n in names:
        if n.endswith(".md"):
            text = git(repo, "cat-file", "blob", "%s:%s" % (commit, n)).decode("utf-8", "replace")
            files[n] = text.replace("\r\n", "\n").split("\n")
    return names, files


def excerpt(line):
    s = line.strip().replace("\t", " ")
    for k, v in MASKS:
        s = s.replace(v, "<%s>" % k)
    s = TWELVE.sub("<12-digit>", s)
    s = EMAIL.sub("<email>", s)
    return s[:160] + ("..." if len(s) > 160 else "")


def phase_of(path):
    m = PHASE.match(path)
    return m.group(1) if m else "-"


def rx(rule, key):
    flags = re.IGNORECASE if rule.get("caseInsensitive") else 0
    try:
        return re.compile(rule[key], flags)
    except (KeyError, re.error) as e:
        raise RuleError("%s.%s: %s" % (rule.get("id"), key, e))


def matching(files, pattern):
    f = re.compile(pattern)
    return sorted(p for p in files if f.search(p))


def rule_lines(rule, files, items):
    line_re = rx(rule, "line")
    owner_re = rx(rule, "ownerLine") if "ownerLine" in rule else None
    per_phase, by_owner, count = {}, {}, 0
    for path in matching(files, rule["files"]):
        lines = files[path]
        for i, l in enumerate(lines, 1):
            if not line_re.search(l):
                continue
            count += 1
            ph = phase_of(path)
            per_phase[ph] = per_phase.get(ph, 0) + 1
            detail = ""
            if owner_re:
                detail = "owner=<none found>"
                for j in range(i, min(i + rule.get("ownerWindow", 40), len(lines))):
                    m = owner_re.search(lines[j])
                    if m:
                        detail = "owner=" + excerpt(m.group(1))[:60]
                        break
                key = detail[len("owner="):]
                by_owner[key] = by_owner.get(key, 0) + 1
            items.append([rule["id"], ph, path, str(i), detail, excerpt(l), "yes" if rule.get("needsHumanConfirmation") else "no"])
    out = {"count": count, "perPhase": dict(sorted(per_phase.items()))}
    if owner_re:
        out["byRoutedOwner"] = dict(sorted(by_owner.items()))
    return out


def rule_files(rule, names, items):
    f = re.compile(rule["files"])
    per_phase = {}
    for n in sorted(names):
        m = f.search(n)
        if m:
            ph = m.group(1)
            per_phase[ph] = per_phase.get(ph, 0) + 1
            items.append([rule["id"], ph, n, "-", "repair file", "", "no"])
    phases = sorted({phase_of(n) for n in names if phase_of(n) != "-"})
    full = {ph: per_phase.get(ph, 0) for ph in phases}
    return {"count": sum(per_phase.values()), "perPhase": full,
            "phasesWithRepairs": sum(1 for v in full.values() if v > 0), "phases": len(full)}


def rule_findings(rule, files, items):
    bullet, numbered, word = rx(rule, "bullet"), rx(rule, "numbered"), rx(rule, "severityWord")
    per_phase, unconfirmed = {}, []
    totals = {s: 0 for s in SEVERITIES}
    for path in matching(files, rule["files"]):
        lines = files[path]
        hits = [(i, l, bullet.search(l)) for i, l in enumerate(lines, 1)]
        hits = [(i, l, m) for i, l, m in hits if m]
        form = "bullet"
        if not hits:
            hits = [(i, l, numbered.search(l)) for i, l in enumerate(lines, 1)]
            hits = [(i, l, m) for i, l, m in hits if m]
            form = "numbered"
        if not hits:
            words = sum(1 for l in lines if word.search(l))
            if words:
                unconfirmed.append({"file": path, "severityWordLines": words})
                items.append([rule["id"], phase_of(path), path, "-", "no finding line", "%d lines name a severity" % words, "yes"])
            continue
        ph = phase_of(path)
        bucket = per_phase.setdefault(ph, {s: 0 for s in SEVERITIES})
        for i, l, m in hits:
            s = m.group(1).lower()
            bucket[s] += 1
            totals[s] += 1
            items.append([rule["id"], ph, path, str(i), "%s (%s form)" % (s, form), excerpt(l), "no"])
    return {"count": sum(totals.values()), "bySeverity": totals, "perPhase": dict(sorted(per_phase.items())),
            "reviewFilesWithoutFindingLines": unconfirmed}


def rule_first_pass(rule, files, items):
    unit_files, repair_files = re.compile(rule["unitFiles"]), re.compile(rule["repairFiles"])
    owner = rx(rule, "unitLine")
    units, repaired = {}, {}
    phases_with_reports = set()
    for path in sorted(files):
        ph = phase_of(path)
        if unit_files.search(path):
            phases_with_reports.add(ph)
            for i, l in enumerate(files[path], 1):
                m = owner.search(l)
                if m:
                    units.setdefault((ph, m.group(1)), (path, i))
        elif repair_files.search(path):
            for i, l in enumerate(files[path], 1):
                m = owner.search(l)
                if m:
                    repaired.setdefault((ph, m.group(1)), (path, i))
    per_agent = {}
    for (ph, agent), (path, line) in sorted(units.items()):
        a = per_agent.setdefault(agent, {"units": 0, "accepted": 0, "rate": None})
        a["units"] += 1
        rep = repaired.get((ph, agent))
        if rep is None:
            a["accepted"] += 1
        items.append([rule["id"], ph, path, str(line), "agent=%s" % agent,
                      "first pass accepted" if rep is None else "repaired in %s:%d" % rep, "no"])
    for a in per_agent.values():
        a["rate"] = a["accepted"] / a["units"] if a["units"] else None
    all_phases = sorted({phase_of(p) for p in files if phase_of(p) != "-"})
    total_units = sum(a["units"] for a in per_agent.values())
    total_acc = sum(a["accepted"] for a in per_agent.values())
    return {"units": total_units, "accepted": total_acc, "rate": (total_acc / total_units) if total_units else None,
            "perAgent": dict(sorted(per_agent.items())),
            "phasesWithoutAgentReport": [p for p in all_phases if p not in phases_with_reports]}


def main(argv):
    opts, masks = {}, []
    i = 0
    while i < len(argv):
        if argv[i] not in ("--repo", "--commit", "--rules", "--out-json", "--out-items", "--mask") or i + 1 >= len(argv):
            print(__doc__, file=sys.stderr)
            return 2
        if argv[i] == "--mask":
            masks.append(argv[i + 1])
        else:
            opts[argv[i]] = argv[i + 1]
        i += 2
    if len(opts) != 5:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        MASKS[:] = sanitize.pairs(masks)
    except ValueError as e:
        print("ERROR --mask: %s" % e, file=sys.stderr)
        return 2
    try:
        with open(opts["--rules"], "rb") as f:
            raw_rules = f.read()
        rules = json.loads(raw_rules)
        commit = git(opts["--repo"], "rev-parse", "--verify", opts["--commit"] + "^{commit}").decode().strip()
        names, files = load_tree(opts["--repo"], commit)
        items, results = [], {}
        kinds = {"lines": lambda r: rule_lines(r, files, items), "files": lambda r: rule_files(r, names, items),
                 "findings": lambda r: rule_findings(r, files, items), "first-pass": lambda r: rule_first_pass(r, files, items)}
        ids = [r["id"] for r in rules["rules"]]
        if len(ids) != len(set(ids)):
            raise RuleError("rule IDs are not unique")
        for r in rules["rules"]:
            if r.get("type") not in kinds:
                raise RuleError("%s: unknown rule type %r" % (r.get("id"), r.get("type")))
            res = kinds[r["type"]](r)
            results[r["id"]] = dict(res, metric=r["metric"], rule=r["rule"], needsHumanConfirmation=bool(r.get("needsHumanConfirmation")))
    except (RuleError, ValueError, KeyError, OSError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    out = {"schemaVersion": "eval-factory-metrics-v1", "commit": commit, "rulesSha256": hashlib.sha256(raw_rules).hexdigest(),
           "filesListed": len(names), "markdownFilesRead": len(files), "results": results,
           "humanConfirmationRequired": [k for k, v in results.items() if v["needsHumanConfirmation"]],
           "items": len(items), "method": "deterministic pattern counts over git blobs at the commit; no model judging"}
    try:
        with open(opts["--out-json"], "x", encoding="utf-8") as f:
            f.write(json.dumps(out, indent=2, sort_keys=True) + "\n")
        with open(opts["--out-items"], "x", encoding="utf-8") as f:
            f.write("\t".join(["rule", "phase", "file", "line", "detail", "excerpt", "needsHumanConfirmation"]) + "\n")
            for it in items:
                f.write("\t".join(it) + "\n")
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK commit=%s files=%d items=%d" % (commit, len(files), len(items)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
