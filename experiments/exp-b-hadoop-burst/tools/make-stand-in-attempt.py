#!/usr/bin/env python3
"""make-stand-in-attempt.py - write a SYNTHETIC Experiment B Hadoop attempt directory, shaped like the
output of run-bounded-pipeline.sh with CAPACITY_TIMELINE=1, for tests of import-pipeline-evidence.sh
and derive.py. Owner: experiment-engineer. Work order WO-15-EB-5. AWS-FREE, standard library only.

TEST ONLY. Every account ID, bucket name, user name, path, profile, IP address, and DNS name it writes
is FAKE (123456789012 is the AWS documentation example account; 10.0.x.x and 54.10.20.x are fake). The
Hadoop parts come from Experiment A's committed, REDACTED raw evidence (the template): its
<redacted:...> placeholders are replaced by the fake values, so the stand-in carries values the
importer must find and redact again. Then the attempt is converted to B:
  run-config.conf       the B run configuration (--config, default HEAD's infra/runs/exp-b-hadoop.course.conf
                        as checked out), configFileSha256 its sha256;
  run-summary.txt       confSha256 and configDigest of exp-b-burst.xml, the stand-in cluster ID,
                        instances=4, costEstimateUsd=1.45, gitSha (--git-sha), and the capacity lines;
  run-config.*.txt      the stand-in cluster ID; resolvedSha256 and resolvedConfigSha256 recomputed;
  reports/**/counters.json  reducers 16 and TOTAL_LAUNCHED_REDUCES = 16 + killed + failed per job;
  step-logs (gzip)      extra lines with the fake hosts in every address form the importer redacts, and
                        version strings it must keep;
  capacity/             capacity-config.txt, managed-scaling-policy.submission.json (2,3,2,2),
                        instance-groups.tsv (MASTER, CORE, TASK every 60 s: submission, wait, steps-end,
                        post-run), list-instances.steps-end.page-001/002.json (+ pages.txt),
                        list-instances.post-run.page-001.json (+ pages.txt), errors.txt when a read failed.
  Scenario (--scenario): scale (default: TASK 0 -> requested 1 -> running 1 during the steps, back to 0
  within the post-run window), no-scale-out, spot-not-granted, spot-reclaimed, no-scale-in,
  incomplete-errors (one post-run snapshot read failed: errors.txt, complete=0), interrupted (the
  post-run window was interrupted: no post-run list, complete=0); WO-15-EB-6: core-loss (TASK 0/0
  throughout, one stretch of CORE requested 2 running 1 before E), post-run-spot (TASK requested 1
  before E, running 1 only after E, the task instance only in the post-run list), core-scale-out
  (TASK 0/0, CORE 3 before E, back to 2/2 inside the post-run window), core-no-scale-in (the same
  without the return); WO-15-EB-7: post-run-spot keeps running 0 at the steps-end snapshot;
  ready-at-steps-end (TASK requested before E, every row before E running 0, the steps-end row running
  1, the instance ready at E - 10 in both lists, back to 0/0 in the window), steps-end-unlisted (TASK
  running before E, the instance only in the post-run list), steps-end-no-ready (the steps-end list
  shows it without ReadyDateTime), core-out-spot-not-granted (CORE 3 before E and back to 2/2, TASK
  requested but never running).
The output is deterministic: the same arguments give byte-identical files (gzip mtime 0, no name).

USAGE
  python3 -I make-stand-in-attempt.py --out <evidence root> --stamp <YYYYMMDDTHHMMSSZ>
      [--template <A raw/hadoop dir>] [--config <B run-config.conf>] [--repo <repo root>]
      [--scenario NAME] [--cluster-id j-...] [--git-sha <40 hex>]
  python3 -I make-stand-in-attempt.py --print-fakes
Prints the attempt directory <out>/<run token>/attempt-<stamp>. Refuses an --out inside the
repository's experiments/ directory and an existing attempt directory.
"""
import argparse
import datetime
import gzip
import hashlib
import json
import os
import re
import shutil
import sys

A_RUN = "exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4"
CONF_XML_SHA = "62a52f2ae2d38167940489b2570810c1ee2d49838f10d50be02e73769b9912fd"
FAKES = {
    "FAKE_ACCT": "123456789012",
    "B_ART": "fake-sb-artifacts-zz", "B_CUR": "fake-sb-curated-zz", "B_RAW": "fake-sb-raw-zz",
    "FAKE_USER": "fakeuser-zz", "FAKE_HOME": "/home/fakeuser-zz",
    "EV_ROOT": "/home/fakeuser-zz/fake-evidence", "RUNS_ROOT": "/home/fakeuser-zz/fake-runs",
    "FAKE_PROFILE": "fake-profile-zz",
    "IP_M": "10.0.1.10", "IP_C1": "10.0.1.21", "IP_C2": "10.0.1.22", "IP_T": "10.0.1.40",
    "PIP_M": "54.10.20.10", "PIP_C1": "54.10.20.21", "PIP_C2": "54.10.20.22", "PIP_T": "54.10.20.40",
    "IP_X": "10.0.9.9", "PIP_X": "54.10.20.99", "IP_E": "10.0.1.99",
    "DNS_M": "ip-10-0-1-10.ec2.internal", "DNS_C1": "ip-10-0-1-21.ec2.internal", "DNS_C2": "ip-10-0-1-22.ec2.internal",
    "DNS_T": "ip-10-0-1-40.ec2.internal", "PDNS_M": "ec2-54-10-20-10.compute-1.amazonaws.com",
    "PDNS_C1": "ec2-54-10-20-21.compute-1.amazonaws.com", "PDNS_C2": "ec2-54-10-20-22.compute-1.amazonaws.com",
    "PDNS_T": "ec2-54-10-20-40.compute-1.amazonaws.com", "DNS_X": "ip-10-0-9-9.us-west-2.compute.internal",
    "PDNS_X": "ec2-54-10-20-99.us-west-2.compute.amazonaws.com",
}
SCENARIOS = ("scale", "no-scale-out", "spot-not-granted", "spot-reclaimed", "no-scale-in", "incomplete-errors", "interrupted",
             "core-loss", "post-run-spot", "core-scale-out", "core-no-scale-in", "ready-at-steps-end", "steps-end-unlisted",
             "steps-end-no-ready", "core-out-spot-not-granted")
CORE_SCENARIOS = ("core-loss", "core-scale-out", "core-no-scale-in")
GROUPS = [("ig-STANDINMASTER1", "MASTER", "ON_DEMAND"), ("ig-STANDINCORE001", "CORE", "ON_DEMAND"), ("ig-STANDINTASK001", "TASK", "SPOT")]
TZ = datetime.timezone(datetime.timedelta(hours=-6))  # the AWS CLI prints local time with its offset


def die(msg):
    sys.stderr.write("REFUSED: %s\n" % msg)
    sys.exit(2)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def read(p):
    with open(p, "rb") as f:
        return f.read()


def write(p, b):
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "wb") as f:
        f.write(b)


def placeholders(data):
    def repl(m):
        k = m.group(1)
        if k == "account-id":
            return FAKES["FAKE_ACCT"]
        b = re.match(r"^bucket-([0-9]+)$", k)
        if b:
            return {1: FAKES["B_ART"], 2: FAKES["B_CUR"], 3: FAKES["B_RAW"]}.get(int(b.group(1)), "fake-sb-bucket-%s-zz" % b.group(1))
        if k == "local-evidence-root":
            return FAKES["EV_ROOT"]
        if k == "local-runs-root":
            return FAKES["RUNS_ROOT"]
        if k == "local-home":
            return FAKES["FAKE_HOME"]
        lp = re.match(r"^local-path-([0-9]+)$", k)
        if lp:
            return FAKES["FAKE_HOME"] + "/fake-path-" + lp.group(1)
        if k == "aws-profile":
            return FAKES["FAKE_PROFILE"]
        die("the template holds an unknown placeholder kind (not shown)")
    return re.sub(r"<redacted:([a-z0-9-]+)>", repl, data.decode("utf-8")).encode("utf-8")


def epoch(s):
    d = datetime.datetime.fromisoformat(s.replace("Z", "+00:00"))
    return int(d.timestamp())


def utc(t):
    return datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def local(t):
    return datetime.datetime.fromtimestamp(t, TZ).strftime("%Y-%m-%dT%H:%M:%S.123000%z")[:-2] + ":00"


def kv_lines(b):
    return b.decode("utf-8").splitlines()


def set_kv(b, values, append=()):
    out, seen = [], set()
    for line in kv_lines(b):
        k = line.split("=", 1)[0]
        if "=" in line and k in values:
            out.append("%s=%s" % (k, values[k]))
            seen.add(k)
        else:
            out.append(line)
    for k, v in append:
        out.append("%s=%s" % (k, v))
    missing = [k for k in values if k not in seen]
    if missing:
        die("the template run-summary.txt lacks a key the stand-in sets")
    return ("\n".join(out) + "\n").encode("utf-8")


def task_state(sc, t, S, E):
    """(requested, running, state) of the TASK group at time t."""
    if sc == "no-scale-out" or sc in CORE_SCENARIOS:
        return 0, 0, "RUNNING"
    if t < S + 170:
        return 0, 0, "RUNNING"
    if sc in ("post-run-spot", "ready-at-steps-end"):
        # requested during the steps; ready-at-steps-end: running first at the steps-end snapshot (E + 15);
        # post-run-spot: still running 0 at the steps-end snapshot, running only in the post-run window
        if t < (E if sc == "ready-at-steps-end" else E + 30):
            return 1, 0, "RESIZING"
        if t < E + 255:
            return 1, 1, "RUNNING"
        return (0, 1, "RESIZING") if t < E + 375 else (0, 0, "RUNNING")
    if sc in ("spot-not-granted", "core-out-spot-not-granted"):
        return (1, 0, "RESIZING") if t < E + 255 else (0, 0, "RUNNING")
    if t < S + 290:
        return 1, 0, "RESIZING"
    if sc == "spot-reclaimed":
        if t < E - 180:
            return 1, 1, "RUNNING"
        return (1, 0, "RESIZING") if t < E + 255 else (0, 0, "RUNNING")
    if sc == "no-scale-in" or t < E + 255:
        return 1, 1, "RUNNING"
    if t < E + 375:
        return 0, 1, "RESIZING"
    return 0, 0, "RUNNING"


def core_state(sc, t, S, E):
    """(requested, running, state) of the CORE group at time t (WO-15-EB-6/7 scenarios; 2/2 otherwise)."""
    if sc == "core-loss" and S + 350 <= t < S + 470:
        return 2, 1, "RESIZING"
    if sc in ("core-scale-out", "core-no-scale-in", "core-out-spot-not-granted") and S + 170 <= t:
        if t < S + 290:
            return 3, 2, "RESIZING"
        if sc == "core-no-scale-in" or t < E + 60:
            return 3, 3, "RUNNING"
        if t < E + 120:
            return 2, 3, "RESIZING"
    return 2, 2, "RUNNING"


def instance(n, ci, ec2, gid, market, pdns, pip, dns, ip, created, ready, end=None, state="RUNNING", reason=None):
    tl = {"CreationDateTime": local(created)}
    if ready is not None:
        tl["ReadyDateTime"] = local(ready)
    if end is not None:
        tl["EndDateTime"] = local(end)
    return {"Id": ci, "Ec2InstanceId": ec2, "PublicDnsName": pdns, "PublicIpAddress": pip, "PrivateDnsName": dns,
            "PrivateIpAddress": ip, "Status": {"State": state, "StateChangeReason": reason or {}, "Timeline": tl},
            "InstanceGroupId": gid, "Market": market, "InstanceType": "m5.xlarge",
            "EbsVolumes": [{"Device": "/dev/sdb", "VolumeId": "vol-0standin%07d" % n}]}


def instances(sc, S, E, post):
    f = FAKES
    base = [instance(1, "ci-STANDINM00001", "i-0a0000000000000a1", GROUPS[0][0], "ON_DEMAND", f["PDNS_M"], f["PIP_M"], f["DNS_M"], f["IP_M"], S - 1200, S - 900),
            instance(2, "ci-STANDINC00001", "i-0a0000000000000a2", GROUPS[1][0], "ON_DEMAND", f["PDNS_C1"], f["PIP_C1"], f["DNS_C1"], f["IP_C1"], S - 1200, S - 900),
            instance(3, "ci-STANDINC00002", "i-0a0000000000000a3", GROUPS[1][0], "ON_DEMAND", f["PDNS_C2"], f["PIP_C2"], f["DNS_C2"], f["IP_C2"], S - 1200, S - 900)]
    if sc in ("no-scale-out", "spot-not-granted", "core-out-spot-not-granted") or sc in CORE_SCENARIOS:
        return base
    released = {"Message": "Shrink requested by managed scaling; host %s (%s) was released" % (f["DNS_T"], f["IP_T"])}
    task = lambda created, ready, end, state, reason: instance(4, "ci-STANDINT00001", "i-0a0000000000000a4", GROUPS[2][0], "SPOT", f["PDNS_T"],
                                                               f["PIP_T"], f["DNS_T"], f["IP_T"], created, ready, end, state, reason)
    if sc == "post-run-spot":  # the task instance appears only in the post-run list, created after E
        return base + [task(E + 5, E + 60, E + 380, "TERMINATED", released)] if post else base
    if sc == "ready-at-steps-end":  # ready between the last poll before E and E; both lists show it
        return base + ([task(E - 100, E - 10, E + 380, "TERMINATED", released)] if post else [task(E - 100, E - 10, None, "RUNNING", None)])
    if sc == "steps-end-unlisted":  # running before E, but only the post-run list shows the instance
        return base + [task(S + 200, S + 280, E + 380, "TERMINATED", released)] if post else base
    if sc == "steps-end-no-ready":  # the steps-end list shows it without ReadyDateTime; the post-run list with it
        return base + ([task(S + 200, S + 280, E + 380, "TERMINATED", released)] if post else [task(S + 200, None, None, "PROVISIONING", None)])
    end, state, reason = None, "RUNNING", None
    if sc == "spot-reclaimed":
        end, state = E - 200, "TERMINATED"
        reason = {"Code": "INSTANCE_FAILURE", "Message": "Spot instance interruption: the instance was reclaimed (insufficient capacity)"}
    elif post and sc != "no-scale-in":
        end, state = E + 380, "TERMINATED"
        reason = {"Message": "Shrink requested by managed scaling; host %s (%s) was released" % (f["DNS_T"], f["IP_T"])}
    return base + [instance(4, "ci-STANDINT00001", "i-0a0000000000000a4", GROUPS[2][0], "SPOT", f["PDNS_T"], f["PIP_T"], f["DNS_T"], f["IP_T"],
                            S + 200, S + 280, end, state, reason)]


def page(items, token=None):
    d = {"Instances": items}
    if token:
        d["NextToken"] = token
    return (json.dumps(d, indent=4) + "\n").encode("utf-8")


def capacity(sc, cap, cluster, S, E):
    os.makedirs(cap)
    f = FAKES
    win_end = E + 1200
    snaps = [(S - 10, "submission")]
    t = S + 50
    while t < E:
        snaps.append((t, "wait"))
        t += 60
    snaps.append((E + 15, "steps-end"))
    t = E + 75
    stop = E + 675 if sc == "interrupted" else win_end
    while t <= stop and t < win_end:
        snaps.append((t, "post-run"))
        t += 60
    failed = {snaps[-14][0]} if sc == "incomplete-errors" else set()
    rows = ["utc\tlabel\tgroupId\ttype\tmarket\tinstanceType\trequested\trunning\tstate"]
    for t, label in snaps:
        if t in failed:
            continue
        rq, rn, st = task_state(sc, t, S, E)
        for gid, gtype, market in GROUPS:
            r = (1, 1, "RUNNING") if gtype == "MASTER" else (core_state(sc, t, S, E) if gtype == "CORE" else (rq, rn, st))
            rows.append("\t".join([utc(t), label, gid, gtype, market, "m5.xlarge", str(r[0]), str(r[1]), r[2]]))
    write(os.path.join(cap, "instance-groups.tsv"), ("\n".join(rows) + "\n").encode("utf-8"))
    pol = {"ManagedScalingPolicy": {"ComputeLimits": {"UnitType": "Instances", "MinimumCapacityUnits": 2, "MaximumCapacityUnits": 3,
                                                      "MaximumOnDemandCapacityUnits": 2, "MaximumCoreCapacityUnits": 2}}}
    write(os.path.join(cap, "managed-scaling-policy.submission.json"), (json.dumps(pol, indent=4) + "\n").encode("utf-8"))
    se = instances(sc, S, E, post=False)
    write(os.path.join(cap, "list-instances.steps-end.page-001.json"), page(se[:2], "eyJzdGFuZGluIjoidG9rZW4tMSJ9"))
    write(os.path.join(cap, "list-instances.steps-end.page-002.json"), page(se[2:]))
    write(os.path.join(cap, "list-instances.steps-end.pages.txt"), b"pages=2\ninstances=%d\ncomplete=1\n" % len(se))
    lists = 1
    if sc != "interrupted":
        pr = instances(sc, S, E, post=True)
        write(os.path.join(cap, "list-instances.post-run.page-001.json"), page(pr))
        write(os.path.join(cap, "list-instances.post-run.pages.txt"), b"pages=1\ninstances=%d\ncomplete=1\n" % len(pr))
        lists = 2
    errors = 0
    if failed:
        t = sorted(failed)[0]
        line = "%s\tsnapshot post-run\trc=2\t==> [run-bounded-pipeline] REFUSED: emr describe-cluster --cluster-id %s (capacity post-run) failed: Could not connect to the endpoint URL: \"https://<host>/\" from <ip> via %s\n" % (
            utc(t), cluster, f["IP_E"])
        write(os.path.join(cap, "errors.txt"), line.encode("utf-8"))
        errors = 1
    interrupted = 1 if sc == "interrupted" else 0
    complete = 1 if (errors == 0 and lists == 2 and interrupted == 0) else 0
    cfg = ["schema=scholarchain-emr-capacity-v1", "clusterId=%s" % cluster, "startedAt=%s" % utc(S - 10),
           "snapshotSeconds=60", "maxSnapshots=90", "postRunSeconds=1200", "pageItems=50", "maxPages=4",
           "windowStart=%d" % E, "windowStartSource=emr-step-end", "windowInterrupted=%d" % interrupted,
           "endedAt=%s" % utc((stop if interrupted else win_end) + 20), "snapshots=%d" % len(snaps), "errors=%d" % errors,
           "instanceLists=%d" % lists, "complete=%d" % complete]
    write(os.path.join(cap, "capacity-config.txt"), ("\n".join(cfg) + "\n").encode("utf-8"))
    return [("capacityRecord", "capacity"), ("capacityComplete", str(complete)), ("capacitySnapshots", str(len(snaps))),
            ("capacityErrors", str(errors)), ("capacityInstanceLists", str(lists)), ("capacityWindowInterrupted", str(interrupted))]


EXTRA_SYSLOG = (
    "2026-11-21 21:05:00,001 INFO org.apache.hadoop.yarn.client.DefaultNoHARMFailoverProxyProvider (main): Connecting to ResourceManager at {DNS_M}/{IP_M}:8032\n"
    "2026-11-21 21:05:00,002 INFO org.apache.hadoop.mapreduce.Job (main): The url to track the job: http://{DNS_M}:20888/proxy/application_1795294490677_0010/\n"
    "2026-11-21 21:05:00,003 INFO synthetic (main): nodes IP-10-0-1-21.EC2.INTERNAL:8041 and ip-10-0-1-22:8041 (bare label), task {DNS_T}\n"
    "2026-11-21 21:05:00,004 INFO synthetic (main): encoded http%3A%2F%2F{IP_T}%3A8042%2Fnode and [{IP_C2}]:8042\n"
    "2026-11-21 21:05:00,005 INFO synthetic (main): {{\"host\":\"{DNS_X}\",\"addr\":\"\\/{IP_X}\\/\"}}\n"
    "2026-11-21 21:05:00,006 INFO synthetic (main): public {PDNS_X} [{PIP_X}] and {PDNS_M}\n"
    "2026-11-21 21:05:00,007 INFO synthetic (main): versions hadoop 3.3.6-amzn-2, emr-7.0.0, aws-cli 2.39.6, java 1.8.0.392, seq 1.2.3.4.5, octet 256.1.1.1\n"
    # WO-15-EB-6: URL escapes other than %2F %3A %40 %5B, a JSON-escaped tab, single and double encoded hosts
    "2026-11-21 21:05:00,008 INFO synthetic (main): escaped GET%20%2F{DNS_C1}%3A8041 bare %2Fip-10-0-3-7 k%3D10.0.3.8 tab\\t10.0.3.9 double %252F{DNS_C2}\n"
)
EXTRA_CONTROLLER = "HOSTNAME={DNS_M}\nINFO synthetic cwd {FAKE_HOME}/fake-work\n"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out")
    ap.add_argument("--stamp")
    ap.add_argument("--repo", default=os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..")))
    ap.add_argument("--template")
    ap.add_argument("--config")
    ap.add_argument("--scenario", default="scale", choices=SCENARIOS)
    ap.add_argument("--cluster-id", default="j-STANDINB00001")
    ap.add_argument("--git-sha", default="6dcd6ccdd273e9fd713216b4b257d027b9871b8b")
    ap.add_argument("--print-fakes", action="store_true")
    a = ap.parse_args()
    if a.print_fakes:
        for k in sorted(FAKES):
            print("%s=%s" % (k, FAKES[k]))
        return
    if not a.out or not re.match(r"^[0-9]{8}T[0-9]{6}Z$", a.stamp or ""):
        die("--out and --stamp YYYYMMDDTHHMMSSZ are required")
    if not re.match(r"^j-[A-Za-z0-9]{1,64}$", a.cluster_id) or not re.match(r"^[0-9a-f]{40}$", a.git_sha):
        die("--cluster-id j-... and --git-sha <40 hex> are required forms")
    repo = os.path.realpath(a.repo)
    out = os.path.realpath(a.out)
    if (out + "/").startswith(os.path.join(repo, "experiments") + "/"):
        die("--out is inside experiments/; a stand-in attempt is evidence-root data and never enters the repository")
    tpl = a.template or os.path.join(repo, "experiments", "exp-a-pipeline-baseline", "runs", A_RUN, "raw", "hadoop")
    cfgp = a.config or os.path.join(repo, "infra", "runs", "exp-b-hadoop.course.conf")
    if not os.path.isdir(tpl) or not os.path.isfile(cfgp):
        die("the template raw/hadoop directory or the B run configuration is missing")
    summ0 = read(os.path.join(tpl, "run-summary.txt")).decode("utf-8")
    token = re.search(r"^runToken=(run-v1-[0-9a-f]{64})$", summ0, re.M)
    if not token:
        die("the template run-summary.txt has no runToken")
    att = os.path.join(out, token.group(1), "attempt-" + a.stamp)
    if os.path.exists(att):
        die("the attempt directory already exists")
    os.makedirs(att)
    # 1 the template with fake values in place of the placeholders (gzip members too)
    for r, ds, fs in os.walk(tpl):
        ds.sort()
        for n in sorted(fs):
            p = os.path.join(r, n)
            rel = os.path.relpath(p, tpl)
            b = read(p)
            if b[:2] == b"\x1f\x8b":
                b = gzip.compress(placeholders(gzip.decompress(b)), compresslevel=9, mtime=0)
            else:
                b = placeholders(b)
            write(os.path.join(att, rel), b)
    # 2 B conversion
    conf = read(cfgp)
    write(os.path.join(att, "run-config.conf"), conf)
    old_cluster = re.search(r"^clusterId=(j-[A-Za-z0-9]+)$", summ0, re.M).group(1)
    for n in ("run-config.resolved.txt", "run-config.env.txt"):
        p = os.path.join(att, n)
        write(p, read(p).replace(old_cluster.encode(), a.cluster_id.encode()))
    rsha = sha(read(os.path.join(att, "run-config.resolved.txt")))
    p = os.path.join(att, "run-config.env.txt")
    write(p, re.sub(rb"(?m)^resolvedSha256=[0-9a-f]{64}$", b"resolvedSha256=" + rsha.encode(), read(p)))
    for r, _ds, fs in os.walk(os.path.join(att, "reports")):
        for n in fs:
            if n != "counters.json":
                continue
            p = os.path.join(r, n)
            d = json.loads(read(p).decode("utf-8"))
            d["reducers"] = 16
            jc = d.setdefault("counters", {}).setdefault("org.apache.hadoop.mapreduce.JobCounter", {})
            jc["TOTAL_LAUNCHED_REDUCES"] = 16 + int(jc.get("NUM_KILLED_REDUCES", 0)) + int(jc.get("NUM_FAILED_REDUCES", 0))
            write(p, (json.dumps(d, indent=2) + "\n").encode("utf-8"))
    times = []
    for n in sorted(os.listdir(os.path.join(att, "steps"))):
        tl = json.loads(read(os.path.join(att, "steps", n)).decode("utf-8"))["Step"]["Status"]["Timeline"]
        times.append((epoch(tl["StartDateTime"]), epoch(tl["EndDateTime"])))
    S, E = min(x for x, _ in times), max(y for _, y in times)
    for r, _ds, fs in os.walk(os.path.join(att, "step-logs")):
        for n in fs:
            p = os.path.join(r, n)
            extra = EXTRA_SYSLOG if n == "syslog.gz" else (EXTRA_CONTROLLER if n == "controller.gz" else "")
            if extra:
                b = gzip.decompress(read(p)) + extra.format(**FAKES).encode("utf-8")
                write(p, gzip.compress(b, compresslevel=9, mtime=0))
    cap_lines = capacity(a.scenario, os.path.join(att, "capacity"), a.cluster_id, S, E)
    p = os.path.join(att, "run-summary.txt")
    write(p, set_kv(read(p), {"gitSha": a.git_sha, "codeVersion": "git-" + a.git_sha[:12], "confSha256": CONF_XML_SHA,
                              "configFileSha256": sha(conf), "resolvedConfigSha256": rsha, "configDigest": "sha256:" + CONF_XML_SHA,
                              "clusterId": a.cluster_id, "instances": "4", "costEstimateUsd": "1.45"}, cap_lines))
    print(att)


if __name__ == "__main__":
    main()
