#!/usr/bin/env python3
"""deploy-check.py - "deployment from an approved plan", from the existing deploy records (group 7).

Owner: experiment-engineer. Standard library and git only. No deployment, no AWS call.

For every deploy record directory <deploy root>/<stamp>-<sha12>/ (written by scripts/deploy.sh):
  - sha256 of plan.tfplan is recomputed and compared with the plan_sha256 the run logged;
  - the outcome, git_sha and api_service are read from run.log (the DONE and OUTPUTS lines);
  - the human gate files docs/agent-runs/phase-*/human-gate.md at --commit (read with git) are
    searched for a PLAN-APPROVED record of that plan_sha256 (whole-line grammar, as in
    scripts/lib/deploy-common.sh) and for a PLAN-REVOKED line naming it.
A record counts as "deployed from an approved plan" when it ended DEPLOYED, the plan file hashes to
the logged plan_sha256, an unrevoked PLAN-APPROVED record names it, and the approved git_sha equals
the deployed git_sha. Only these extracted fields are written: no log line is copied, so no
account ID, path or host name leaves the evidence root.

USAGE
  python3 deploy-check.py --deploy-root <dir> --repo <dir> --commit <sha> --out <new file>
EXIT CODES: 0 written and every DEPLOYED record is from an approved plan; 1 otherwise or on an
  input error (the file is written when the inputs could be read); 2 usage.
"""
import hashlib
import json
import os
import re
import subprocess
import sys

REC = r"PLAN-APPROVED environment=([a-z][a-z0-9]{1,15}) plan_sha256=([0-9a-f]{64}) git_sha=([0-9a-f]{40}) approver=([a-z][a-z0-9-]{1,31}) approved_on=([0-9]{4}-[0-9]{2}-[0-9]{2})"
APPROVED = re.compile(r"^[ \t]*(?:[-*] )?(?:`%s`|%s)[ \t]*\r?$" % (REC, REC))
DIR_RE = re.compile(r"^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{12}$")


def git(repo, *args):
    p = subprocess.run(["git", "-C", repo] + list(args), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if p.returncode != 0:
        raise RuntimeError("git %s failed: %s" % (args[0], p.stderr.decode("utf-8", "replace").strip()))
    return p.stdout.decode("utf-8", "replace")


def gate_records(repo, commit):
    names = [n for n in git(repo, "ls-tree", "-r", "--name-only", commit, "--", "docs/agent-runs").splitlines()
             if re.match(r"^docs/agent-runs/phase-[0-9]{2}/human-gate\.md$", n)]
    approvals, revoked = {}, set()
    for n in sorted(names):
        for i, line in enumerate(git(repo, "cat-file", "blob", "%s:%s" % (commit, n)).split("\n"), 1):
            m = APPROVED.match(line)
            if m:
                g = [x for x in m.groups() if x is not None]
                approvals.setdefault(g[1], []).append({"file": n, "line": i, "environment": g[0], "gitSha": g[2], "approver": g[3], "approvedOn": g[4]})
            if re.search(r"(^|[^A-Za-z0-9_-])PLAN-REVOKED([^A-Za-z0-9_-]|$)", line):
                for sha in re.findall(r"(?:^|[^A-Za-z0-9_])plan_sha256=([0-9a-f]{64})(?![0-9a-fA-F])", line):
                    revoked.add(sha)
    return approvals, revoked


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def first(pattern, text):
    m = re.search(pattern, text, re.M)
    return m.group(1) if m else None


def record(d, approvals, revoked):
    log_path, plan_path = os.path.join(d, "run.log"), os.path.join(d, "plan.tfplan")
    out = {"record": os.path.basename(d)}
    if not os.path.isfile(log_path) or not os.path.isfile(plan_path):
        out.update(status="INCOMPLETE", fromApprovedPlan=False, problem="run.log or plan.tfplan missing")
        return out
    with open(log_path, encoding="utf-8", errors="replace") as f:
        log = f.read()
    done = first(r"^(DONE status=.*)$", log) or ""
    status = first(r"status=([A-Z-]+)", done) or "UNKNOWN"
    logged = first(r"plan_sha256=([0-9a-f]{64})", done) or first(r"plan_sha256=([0-9a-f]{64})", log)
    deployed_git = first(r"git_sha=([0-9a-f]{40})", done) or first(r"^::ok:: \[deploy\] PLAN-FACTS .*?\bgit=([0-9a-f]{40})", log)
    plan_sha = sha256(plan_path)
    gates = approvals.get(logged or "", [])
    gate = gates[0] if len(gates) >= 1 else None
    out.update(status=status, applied=first(r"applied=([01])", done), tfplanSha256=plan_sha, loggedPlanSha256=logged,
               tfplanMatchesLog=plan_sha == logged, gitSha=deployed_git,
               apiService=first(r"^::ok:: \[deploy\] OUTPUTS .*?\bapi_service=([A-Za-z0-9_.:-]+)", log),
               gate=gate, gateRecords=len(gates), revoked=(logged in revoked),
               approvedGitShaMatches=(gate is not None and gate["gitSha"] == deployed_git))
    out["fromApprovedPlan"] = bool(status == "DEPLOYED" and out["tfplanMatchesLog"] and gate is not None
                                   and not out["revoked"] and out["approvedGitShaMatches"])
    return out


def main(argv):
    a = dict(zip(argv[0::2], argv[1::2]))
    if len(argv) % 2 or set(a) != {"--deploy-root", "--repo", "--commit", "--out"}:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        approvals, revoked = gate_records(a["--repo"], a["--commit"])
        dirs = sorted(x for x in os.listdir(a["--deploy-root"]) if DIR_RE.match(x) and os.path.isdir(os.path.join(a["--deploy-root"], x)))
        recs = [record(os.path.join(a["--deploy-root"], x), approvals, revoked) for x in dirs]
        releases = [n for n in git(a["--repo"], "ls-tree", "-r", "--name-only", a["--commit"], "--", "releases").splitlines()]
    except (OSError, RuntimeError) as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    deployed = [r for r in recs if r["status"] == "DEPLOYED"]
    by_status = {}
    for r in recs:
        by_status[r["status"]] = by_status.get(r["status"], 0) + 1
    result = {"schemaVersion": "eval-deploy-check-v1", "commit": a["--commit"], "records": recs,
              "summary": {"records": len(recs), "byStatus": dict(sorted(by_status.items())), "deployed": len(deployed),
                          "deployedFromApprovedPlan": sum(1 for r in deployed if r["fromApprovedPlan"]),
                          "tfplanMismatches": sum(1 for r in deployed if r.get("tfplanMatchesLog") is False),
                          "tfplanMismatchesAllRecords": sum(1 for r in recs if r.get("tfplanMatchesLog") is False),
                          "apiServiceValues": sorted({r.get("apiService") for r in deployed if r.get("apiService")}),
                          "releasesAtCommit": releases},
              "newDeployment": False,
              "rule": "DEPLOYED, sha256(plan.tfplan) equals the logged plan_sha256, an unrevoked PLAN-APPROVED record names it, and its git_sha equals the deployed git_sha"}
    ok = all(r["fromApprovedPlan"] for r in deployed) and bool(deployed)
    result["result"] = "every deployment is from an approved plan" if ok else "NOT every deployment is from an approved plan"
    try:
        with open(a["--out"], "x", encoding="utf-8") as f:
            f.write(json.dumps(result, indent=2, sort_keys=True) + "\n")
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    print("OK records=%d deployed=%d fromApprovedPlan=%d" % (len(recs), len(deployed), result["summary"]["deployedFromApprovedPlan"]))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
