#!/usr/bin/env python3
"""derive.py - rebuild Experiment B (exp-b-hadoop-burst) tables, plots, results summary, scaling
outcomes, and limitations from the sealed raw data of one imported run.

Owner: experiment-engineer (experiments/**). Work order WO-15-EB-5. AWS-free, Python 3 standard
library only. Based on experiments/exp-a-pipeline-baseline/tools/derive.py (A's tool is not edited):
the seal, redaction-record, step, failure-cause, Hadoop counter, J01, output-record, CloudWatch, and
escaping code is A's, copied; the Spark arm, A's lineage statements, the Phase 4 reference parity,
and A's sibling-run CloudWatch coverage statements are not carried over (B has one Hadoop arm and
one cluster per run; B is compared with A's pinned tables instead); WO-15-EB-5 adds the capacity record.

USAGE
  python3 -I experiments/exp-b-hadoop-burst/tools/derive.py --run-dir \\
      experiments/exp-b-hadoop-burst/runs/<runId>

WHAT IT DOES
  1 verifies raw/SHA256SUMS against every file under raw/ (no extra, missing, or changed file, no
    symbolic link) and requires raw/redaction-record.json and raw/import-record.json of this run ID.
  2 A's tables from raw/hadoop/**: steps.tsv (with A's failure column and stderr fallback),
    hadoop-jobs.tsv, hadoop-outputs.tsv (J09 export manifest), inputs-j01.tsv, checks.tsv,
    failures.tsv, cloudwatch.tsv.
  3 CAPACITY (recorded metrics only, never configuration intent), from raw/hadoop/capacity/:
      capacity-timeline.tsv  one row per instance group per instance-groups.tsv snapshot and a (total)
                             row per snapshot: utc, label, phase (before-steps, steps, post-window,
                             after-window), seconds from the first step StartDateTime, group ID, type,
                             market, instance type, requested, running, released (the drop in running
                             since that group's previous snapshot), state;
      instances.tsv          one row per instance of the list-instances pages (the post-run list when it
                             has the instance, else the steps-end list): IDs, group ID and type, market,
                             instance type, state, StateChangeReason code, spot signal, creation, ready
                             and end times (UTC), ready latency, lifetime, the lists it was seen in.
                             Addresses and DNS names are never derived (raw/ holds placeholders);
      scale-events.tsv       every change of requested or running of a CORE or TASK group between
                             consecutive snapshots: scale-out-requested, scale-out-provisioned,
                             scale-in-requested, scale-in-released (spot-reclaimed when running drops
                             before E while requested stays, and a SPOT instance ended then);
      scaling.tsv            the manifest criteria on those rows (outcome, pass or FAIL, evidence):
                             scale-out (scale-out, spot-not-granted, no-scale-out), scale-in (scale-in,
                             no-scale-in-within-window), spot interruption (spot-reclaimed or none),
                             scaling bounds (policy, instance bound, types and markets), and the
                             capacity record's completeness (the import's capacity facts);
      plots/capacity-timeline.svg (requested dashed, running solid, per group), plots/instance-lifetimes.svg.
    Windows: steps from the first step StartDateTime S to the latest step EndDateTime E; the post-run
    window is (E, windowStart + postRunSeconds] from capacity-config.txt (E + 1200 when absent).
    Scale-out (manifest successCriteria[6]; bounds fixed by WO-15-EB-6 and WO-15-EB-7, and written into
    results.md and summary.json as INTERPRETATION lines). The request window is the rows taken after the
    submission snapshot and strictly before E. TASK path: a row in that window with TASK requested >= 1
    and a LATER row with TASK running >= 1 taken no later than the steps-end snapshot (the steps-end
    row included, so an instance that became ready between the last poll and E counts); a running row
    first seen in the post-run window does not count. The criterion passes on this path only when the
    steps-end list-instances pages
    THEMSELVES show a TASK instance with CreationDateTime and ReadyDateTime (a post-run-only instance,
    or a ReadyDateTime seen only in the post-run list, does not count). CORE path: a CORE row in the
    window with requested or running ABOVE 2 (a CORE row below 2 is a capacity loss, recorded in the
    evidence, never a scale-out). The manifest's list-instances clause names the task instance, so the
    CORE path rests on the rows. TASK requested in the window but not running by the steps-end snapshot
    is spot-not-granted (a later running row is named in the evidence as outside the bound), and such a
    never-granted request is cited in the evidence whatever the CORE outcome; no TASK
    request and no CORE row above 2 is no-scale-out.
    Scale-in (manifest successCriteria[7]): only capacity that scaled out can scale in, and every group
    that scaled out must come back within (E, window end]: TASK to requested 0 and running 0 with the
    post-run list showing the task instance (one of the steps-end task instances when there are any)
    with an EndDateTime in the window; CORE to requested 2 and running 2. Otherwise
    no-scale-in-within-window. A SPOT instance that ends before E, or whose StateChangeReason
    Code or Message names a Spot interruption or a capacity shortage, is spot-reclaimed (a result, never
    hidden). Time resolution is the snapshot cadence (60 s at 30 s step polls) plus one call.
  4 BASELINE: A's tables pinned in raw/manifest.json (a-steps-baseline, a-hadoop-jobs-baseline,
    a-hadoop-outputs) are read from the repository working tree and used only when their sha256 equals
    the pin (otherwise 'absent', a limitation). baseline-comparison.tsv: per job B and A reducers,
    launched maps and reduces, shuffle bytes, B/A ratios, and the pipeline step wall time;
    output-parity.tsv: the J09 table record counts of B and A. Descriptive only (n=1 each).
  5 writes experiments/exp-b-hadoop-burst/derived/<runId>/ (replaced as a whole) only after a
    fail-closed scan of every derived file: an unredacted bucket reference, an account-context number,
    a home path, an IPv4 address, or an EC2 host name refuses (exit 2, nothing written, value not shown).
  Deterministic (sorted rows, no generation timestamp): a rerun on the same raw data is byte-identical.
EXIT: 0 written; 2 refused (integrity failure or unusable input).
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
import tempfile
import zlib

EXP_ID = "exp-b-hadoop-burst"
REDACTION_SCHEMA = "scholarchain-experiment-redaction-v1"
HADOOP_TASK = "org.apache.hadoop.mapreduce.TaskCounter"
HADOOP_JOB = "org.apache.hadoop.mapreduce.JobCounter"
JOB_COUNTERS = ["TOTAL_LAUNCHED_MAPS", "TOTAL_LAUNCHED_REDUCES", "NUM_FAILED_MAPS",
                "NUM_FAILED_REDUCES", "NUM_KILLED_MAPS", "NUM_KILLED_REDUCES",
                "MILLIS_MAPS", "MILLIS_REDUCES"]
TASK_COUNTERS = ["MAP_INPUT_RECORDS", "MAP_OUTPUT_RECORDS", "REDUCE_INPUT_RECORDS",
                 "REDUCE_OUTPUT_RECORDS", "REDUCE_SHUFFLE_BYTES", "SPILLED_RECORDS"]
SLICE_RECORDS = {"prefixes=journals+conf_n=10000/dblp.xml": 10000, "prefixes=journals_n=5000/dblp.xml": 5000}
HEX64 = re.compile(r"^[0-9a-f]{64}$")
A_CLUSTER = "j-0691913U7LESAC3WADU"
POST_RUN_DEFAULT = 1200
# WO-15-EB-6 finding 7: the approved manifest is not edited (any change voids its approval checksum).
ERRATUM_TABLES = ("Erratum (manifest successCriteria[4], output parity with A): the manifest says '16 tables', but A's "
                  "pinned a-hadoop-outputs table (experiments/exp-a-pipeline-baseline/derived/.../hadoop-outputs.tsv) has "
                  "15 J09 export tables plus a (total) row; output-parity.tsv compares those 15 tables and the total "
                  "(16 rows). The manifest text is left as approved; the comparison itself is unchanged.")
# WO-15-EB-7 finding D: the reading of successCriteria[6] and [7] that scaling.tsv applies (fixed lines).
INTERPRETATION = [
    "Interpretation (successCriteria[6]): 'a CORE row shows requested or running different from 2' is read as above 2; "
    "a CORE row below 2 is a capacity loss, recorded in the evidence, not a scale-out.",
    "Interpretation (successCriteria[6]): the TASK request row must be taken after the submission snapshot and strictly "
    "before the latest step EndDateTime (E).",
    "Interpretation (successCriteria[6]): the later TASK running-1 row must be taken no later than the steps-end snapshot "
    "(that snapshot included); a running row first seen in the post-run window does not count.",
    "Interpretation (successCriteria[6]): the CORE scale-out path rests on the instance-groups.tsv rows only, because the "
    "list-instances clause names the task instance.",
    "Interpretation (successCriteria[7]): when both the TASK and the CORE group scale out, both must return (TASK to 0/0 "
    "with the task instance ending in the window, CORE to 2/2) for scale-in to pass.",
]
SPOT_SIGNAL = re.compile(r"(?i)spot|insufficient[ _-]?capacity|capacity[ _-]?shortage|interrupt")


# ------------------------------------------------------------------ copied from A's derive.py
def expected_slices(raw):
    out = []
    p = os.path.join(raw, "expected-inputs.tsv")
    if not os.path.isfile(p):
        return None
    with open(p, encoding="utf-8") as f:
        for line in f:
            cols = line.rstrip("\n").split("\t")
            if len(cols) < 2 or cols[0].startswith("#") or cols[0] == "path":
                continue
            for suffix, n in sorted(SLICE_RECORDS.items()):
                if cols[0].endswith("/" + suffix) and HEX64.match(cols[1]):
                    out.append((cols[0], cols[1], suffix, n))
    return sorted(out)


def j01_match(path, slices):
    for s in slices:
        if "/sha256=%s/" % s[1] in path:
            return s
    for s in slices:
        if path.endswith("/" + s[2]):
            return s
    return None


def j01_label(path):
    m = re.search(r"/(sha256=[0-9a-f]{64}/[^/]+)$", path)
    if m:
        return m.group(1)
    return path.rsplit("/dblp-xml-slices/", 1)[-1] if "/dblp-xml-slices/" in path else os.path.basename(path)


def refuse(msg):
    sys.stderr.write("REFUSED: %s\n" % msg)
    sys.exit(2)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def has_symlink(path):
    if os.path.islink(path):
        return True
    for root, dirs, files in os.walk(path):
        for n in dirs + files:
            if os.path.islink(os.path.join(root, n)):
                return True
    return False


def seal_problem(raw):
    sums = os.path.join(raw, "SHA256SUMS")
    if not os.path.isfile(sums):
        return "raw/SHA256SUMS missing; the run was never sealed", None
    if has_symlink(raw):
        return "raw/ is or contains a symbolic link", None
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
        return ("raw/ files differ from SHA256SUMS (extra %d, missing %d)"
                % (len(present - set(listed)), len(set(listed) - present))), None
    for rel, digest in sorted(listed.items()):
        if sha256(os.path.join(raw, rel)) != digest:
            return "checksum mismatch for a file under raw/ (path not shown)", None
    return None, listed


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
    if isinstance(v, (int, float)) and not isinstance(v, bool):
        return int(v) if float(v).is_integer() else v
    return None


def fmt(v):
    return "absent" if v is None else str(v)


def write_tsv(path, header, rows):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\t".join(header) + "\n")
        for r in rows:
            f.write("\t".join(fmt(x) for x in r) + "\n")


def esc_xml(s):
    return str(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def svg_bars(path, title, unit, items):
    w, left, bar, gap, top = 760, 260, 18, 6, 40
    h = top + len(items) * (bar + gap) + 30
    vals = [v for _l, v in items if isinstance(v, (int, float))]
    vmax = max(vals) if vals and max(vals) > 0 else 1
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" font-family="sans-serif" font-size="12">' % (w, h),
           '<text x="10" y="22" font-size="14">%s (%s)</text>' % (esc_xml(title), esc_xml(unit))]
    for i, (label, v) in enumerate(items):
        y = top + i * (bar + gap)
        out.append('<text x="%d" y="%d" text-anchor="end">%s</text>' % (left - 8, y + 13, esc_xml(label)))
        if isinstance(v, (int, float)):
            bw = int((w - left - 90) * (v / vmax))
            out.append('<rect x="%d" y="%d" width="%d" height="%d" fill="#4a78a8"/>' % (left, y, max(bw, 1), bar))
            out.append('<text x="%d" y="%d">%s</text>' % (left + max(bw, 1) + 6, y + 13, esc_xml(v)))
        else:
            out.append('<text x="%d" y="%d" fill="#a33">absent</text>' % (left, y + 13))
    if not items:
        out.append('<text x="10" y="%d" fill="#a33">no data in raw/</text>' % (top + 12))
    out.append("</svg>")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(out) + "\n")


COMMIT_DETAIL = re.compile(r"^gitSha '([^']*)' does not satisfy the commit rule against code\.commitSha (\S*); "
                           r"descends: (?:yes|no); drifted paths: (.*)$")
FAILURE_FIELDS = ["Reason", "Message", "LogFile"]
NO_CAUSE = "no failure cause was recorded by EMR"
STDERR_LABEL = "stderr (first exception message)"
STDERR_SCAN_CAP = 64 * 1024 * 1024
STDERR_CAUSE_MAX = 300
STDERR_GUARD_MARGIN = 4096
STDERR_TRUNCATED = " [truncated at %d characters]" % STDERR_CAUSE_MAX
EXCEPTION_HEADER = re.compile(r'^(Exception in thread "[^"]*" )?([a-zA-Z_$][\w$]*\.)+[A-Z][\w$]*(Exception|Error)(: .*)?$')
LOG4J_PREFIX = re.compile(r"^(?:\d{2}/\d{2}/\d{2}|\d{4}-\d{2}-\d{2})[ T]\d{2}:\d{2}:\d{2}(?:[.,]\d{1,3})? "
                          r"(?:\[[^\]]*\] )?(?:TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL|SEVERE) "
                          r"(?:\[[^\]]*\] )?[^\s:]+: ")
STACK_END = re.compile(r"^(?:\s+at |\s*Caused by: |\s*Suppressed: |\s*\.\.\. \d+ more|\s*$)")
STEP_LOG_ID = re.compile(r"s-[A-Za-z0-9]{1,64}")
STDERR_NOTE_NONE = "stderr.gz holds no exception line"
STDERR_NOTE_CAP = "stderr.gz holds no exception line in its first %d MiB (scan cap reached)" % (STDERR_SCAN_CAP >> 20)
STDERR_NOTE_BAD = "stderr.gz could not be decompressed"
STEP_ENDED = re.compile(r"^(hadoop) step (\S+) ended (\S+)$")
EMR_SERVICE_USERS = ("hadoop", "yarn", "hdfs", "mapred", "spark", "hive", "livy", "zeppelin", "emr-notebook",
                     "ec2-user", "ssm-user", "root")
# A's leak forms, plus (WO-15-EB-5) the importer's strict IPv4, EC2 host, and ip-/ec2- host label
# patterns (tools/lib/redactor.py ADDRESS_PATTERNS, as text patterns; test-tools.sh checks they agree).
OCT = r"(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
AFTER_ESC = r"(?<=%25[0-9A-Fa-f]{2})|(?<=%[0-9A-Fa-f]{2})|(?<=\\[tnrbf])|(?<=\\u[0-9A-Fa-f]{4})"
IPV4_TEXT = (r"(?:" + AFTER_ESC + r"|(?<![0-9A-Za-z.]))" + OCT
             + r"(?:\." + OCT + r"){3}(?![0-9])(?!\.[0-9])")
HOST_TEXT = (r"(?:" + AFTER_ESC + r"|(?<![A-Za-z0-9.-]))(?:[A-Za-z0-9-]{1,63}\.){1,8}"
             r"(?i:ec2\.internal|compute\.internal|compute(?:-[0-9]{1,2})?\.amazonaws\.com(?:\.cn)?)(?![A-Za-z0-9-])")
IPDASH_TEXT = r"(?:" + AFTER_ESC + r"|(?<![A-Za-z0-9-]))(?i:ip|ec2)-" + OCT + r"(?:-" + OCT + r"){3}(?![0-9])"
RFC1918_TEXT = (r"(?<![0-9])(?:10(?:\.[0-9]{1,3}){3}|172\.(?:1[6-9]|2[0-9]|3[01])(?:\.[0-9]{1,3}){2}"
                r"|192\.168(?:\.[0-9]{1,3}){2})(?![0-9])")
LEAK_FORMS = [
    ("bucket reference", re.compile(r"s3[an]?://(?!<redacted:bucket-[0-9]+>)", re.I)),
    ("bucket ARN", re.compile(r"arn:aws[a-z-]*:s3:::(?!<redacted:bucket-[0-9]+>)", re.I)),
    ("path-style bucket", re.compile(r"(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/"
                                     r"(?!<redacted:bucket-[0-9]+>)[a-z0-9]", re.I)),
    ("virtual-host bucket", re.compile(r"(?<![A-Za-z0-9.-])[a-z0-9][a-z0-9.-]{0,62}\.s3[.-](?:[a-z0-9-]+\.)*"
                                       r"amazonaws\.com", re.I)),
    ("account-context number", re.compile(r"(?:arn:aws[a-z-]*:[a-z0-9-]*:[a-z0-9-]*:|account|owner)[^0-9\n]{0,40}"
                                          r"(?<![0-9])[0-9]{12}(?![0-9])", re.I)),
    ("home path", re.compile(r"[\\/]Users[\\/]+(?!<redacted:)(?!(?:Shared|Public|Default)(?:[\\/\s'\"]|$))", re.I)),
    ("home path", re.compile(r"[\\/]home[\\/]+(?!(?:%s)(?:[\\/\s'\"]|$))(?!<redacted:)[A-Za-z0-9._-]"
                             % "|".join(re.escape(u) for u in EMR_SERVICE_USERS))),
    ("IPv4 address", re.compile(IPV4_TEXT)),
    ("EC2 host name", re.compile(HOST_TEXT)),
    ("EC2 host label", re.compile(IPDASH_TEXT)),
    ("private IPv4 address (relaxed RFC 1918 scan)", re.compile(RFC1918_TEXT)),
]


def escape_text(s):
    out = []
    for ch in s:
        o = ord(ch)
        if ch == "\\":
            out.append("\\\\")
        elif ch == "\t":
            out.append("\\t")
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif o < 0x20 or 0x7f <= o <= 0x9f:
            out.append("\\x%02x" % o)
        elif o in (0x2028, 0x2029):
            out.append("\\u%04x" % o)
        else:
            out.append(ch)
    return "".join(out)


def escape_opt(v):
    return None if v is None else escape_text(v if isinstance(v, str) else str(v))


URL_ESC = re.compile(r"%([0-9A-Fa-f]{2})")


def url_decoded(text):
    """The text URL-decoded once and twice (WO-15-EB-6, as tools/lib/redactor.py url_decoded)."""
    out, cur = [], text
    for _ in range(2):
        if "%" not in cur:
            break
        cur = URL_ESC.sub(lambda m: chr(int(m.group(1), 16)), cur)
        out.append(cur)
    return out


def leak_guard(text, where):
    forms = [text, escape_text(text)] + url_decoded(text)
    for kind, pat in LEAK_FORMS:
        if any(pat.search(f) for f in forms):
            refuse("%s holds an unredacted %s; derived data is built only from redacted raw data (WO-15-EA-M2, "
                   "WO-15-EB-5), so it is not quoted" % (where, kind))


def stderr_exception(raw, step):
    arm, sid = str(step.get("arm")), str(step.get("id"))
    if arm != "hadoop" or not STEP_LOG_ID.fullmatch(sid):
        return None, None
    path = os.path.join(raw, arm, "step-logs", sid, "stderr.gz")
    if not os.path.isfile(path) or os.path.islink(path):
        return None, None
    try:
        with open(path, "rb") as fh, gzip.GzipFile(fileobj=fh, mode="rb") as g:
            data = g.read(STDERR_SCAN_CAP + 1)
    except (OSError, EOFError, zlib.error):
        return None, STDERR_NOTE_BAD
    capped = len(data) > STDERR_SCAN_CAP
    data = data[:STDERR_SCAN_CAP]
    lines = data.split(b"\n")
    if capped:
        lines = lines[:-1]
    where = "raw/%s/step-logs/%s/stderr.gz exception line" % (arm, sid)
    limit = STDERR_CAUSE_MAX + STDERR_GUARD_MARGIN
    for i, b in enumerate(lines):
        line = b.decode("utf-8", "replace")
        if line.endswith("\r"):
            line = line[:-1]
        line = LOG4J_PREFIX.sub("", line, count=1)
        if not EXCEPTION_HEADER.match(line):
            continue
        text = line[:limit]
        for nb in lines[i + 1:]:
            if len(text) > STDERR_CAUSE_MAX:
                break
            nxt = nb.decode("utf-8", "replace")
            if nxt.endswith("\r"):
                nxt = nxt[:-1]
            if STACK_END.match(nxt) or LOG4J_PREFIX.match(nxt):
                break
            text = (text + "\n" + nxt)[:limit]
        leak_guard(text, where)
        if len(text) > STDERR_CAUSE_MAX:
            text = text[:STDERR_CAUSE_MAX] + STDERR_TRUNCATED
        out = escape_text(text)
        leak_guard(out, where)
        return out, None
    return None, (STDERR_NOTE_CAP if capped else STDERR_NOTE_NONE)


def failure_cause(step, raw):
    fd = step.get("failure")
    if isinstance(fd, dict):
        parts = [(k, fd.get(k)) for k in FAILURE_FIELDS if fd.get(k) not in (None, "")]
    elif fd in (None, ""):
        parts = []
    else:
        parts = [("FailureDetails", fd)]
    if not parts:
        if step.get("state") == "COMPLETED" or fd is not None:
            return None, None
        text, note = stderr_exception(raw, step)
        return ("stderr", text) if text is not None else (None, note)
    for k, v in parts:
        leak_guard(v if isinstance(v, str) else json.dumps(v, sort_keys=True),
                   "raw/import-record.json step %s failure %s" % (step.get("id"), k))
    return "emr", "; ".join("%s: %s" % (k, escape_text(v if isinstance(v, str) else json.dumps(v, sort_keys=True)))
                            for k, v in parts)


def cause_cell(cause):
    src, text = cause
    if src == "emr":
        return text
    if src == "stderr":
        return "%s: %s" % (STDERR_LABEL, text)
    return None


def cause_phrase(cause):
    src, text = cause
    if src == "emr":
        return "recorded cause: %s" % text
    if src == "stderr":
        return "EMR recorded no FailureDetails; %s: %s" % (STDERR_LABEL, text)
    return NO_CAUSE + ("; %s" % text if text else "")


EXPORT_MANIFEST = "export-manifest.json"
OUTPUT_TEXT_FIELDS = ["job", "schemaVersion", "contract", "partitionColumn", "derivedFrom", "path"]
OUTPUT_TOTAL = "(total)"
IDENT = re.compile(r"[A-Za-z][A-Za-z0-9_-]{0,63}")
MANIFEST_PREFIX = "manifest."
MOS_NOTE = ("REDUCE_OUTPUT_RECORDS is 0 for every Hadoop job in hadoop-jobs.tsv: the reducers write only through "
            "Hadoop MultipleOutputs (modules/hadoop ChainCommon, StageCommon, DblpExtractJob, with LazyOutputFormat), "
            "which does not count reduce output records, so the records written are taken from the export manifest.")


def counter_token(s):
    return "".join(c if (c.isascii() and c.isalnum()) else "_" for c in s.upper())


def safe_text(v, where):
    s = v if isinstance(v, str) else json.dumps(v, sort_keys=True)
    leak_guard(s, where)
    out = escape_text(s)
    leak_guard(out, where)
    return out


def hadoop_outputs(raw):
    reports = os.path.join(raw, "hadoop", "reports")
    paths = find(reports, EXPORT_MANIFEST)
    if not paths:
        return None
    tables, extra_keys, sources, not_exported, schemas = [], set(), [], [], set()
    total_counter, counter_seen = 0, False
    for i, p in enumerate(paths, 1):
        where = "export manifest %d" % i
        rel = safe_text(os.path.relpath(p, raw).replace(os.sep, "/"), "%s path" % where)
        d = load_json(p)
        if not isinstance(d, dict) or not isinstance(d.get("tables"), list):
            refuse("%s is unreadable or has no tables list" % where)
        for k in d:
            if not isinstance(k, str) or not IDENT.fullmatch(k):
                refuse("%s has a top-level field name that is not a plain identifier" % where)
        sources.append(rel)
        schemas.add("absent" if d.get("schemaVersion") is None else safe_text(d.get("schemaVersion"), "%s schemaVersion" % where))
        job = os.path.relpath(p, reports).replace(os.sep, "/").split("/", 1)[0]
        if not IDENT.fullmatch(job):
            refuse("%s lies under a job directory whose name is not a plain identifier" % where)
        group = {}
        cpath = os.path.join(os.path.dirname(p), "counters.json")
        if os.path.exists(cpath):
            cnt = load_json(cpath)
            groups = cnt.get("counters") if isinstance(cnt, dict) else None
            if not isinstance(groups, dict):
                refuse("%s: the counters report next to it is unreadable or its counters are not an object" % where)
            group = groups.get("scholarchain.%s" % job.split("-", 1)[0], {})
            if not isinstance(group, dict):
                refuse("%s: the job's scholarchain counter group in the counters report next to it is not an object" % where)
        if num(group.get("EXPORTED_RECORDS")) is not None:
            total_counter += num(group.get("EXPORTED_RECORDS"))
            counter_seen = True
        for j, t in enumerate(d["tables"], 1):
            tw = "%s table %d" % (where, j)
            if not isinstance(t, dict):
                refuse("%s is not an object" % tw)
            for k in t:
                if not isinstance(k, str) or not IDENT.fullmatch(k):
                    refuse("%s has a field name that is not a plain identifier" % tw)
            row = {"table": t.get("table"), "records": t.get("records"), "job": job}
            for k in OUTPUT_TEXT_FIELDS[1:]:
                row[k] = t.get(k)
            for k, v in t.items():
                if k not in row and isinstance(v, (int, float)) and not isinstance(v, bool):
                    extra_keys.add(k)
                    row[MANIFEST_PREFIX + k] = v
            for k in ["table"] + OUTPUT_TEXT_FIELDS[1:]:
                v = row[k]
                if v is not None and not (isinstance(v, (int, float)) and not isinstance(v, bool)):
                    row[k] = safe_text(v, "%s field %s" % (tw, k))
            r = row["records"]
            row["records"] = r if isinstance(r, int) and not isinstance(r, bool) and r >= 0 else None
            row["exportedCounter"] = num(group.get("EXPORTED_%s" % counter_token(str(t.get("table")))))
            tables.append(row)
        ne = d.get("notExported")
        if isinstance(ne, dict):
            for j, k in enumerate(sorted(ne), 1):
                if not IDENT.fullmatch(k):
                    refuse("%s notExported entry %d has a name that is not a plain identifier" % (where, j))
                v = "%s (%s)" % (k, ne[k]) if isinstance(ne[k], str) else k
                not_exported.append(safe_text(v, "%s notExported entry %d" % (where, j)))
    extras = [MANIFEST_PREFIX + k for k in sorted(extra_keys)]
    header = ["table", "records"] + extras + OUTPUT_TEXT_FIELDS + ["exportedCounter", "counterResult"]

    def result(a, b):
        return "absent" if a is None or b is None else ("equal" if a == b else "different")
    tables.sort(key=lambda x: (str(x["table"]), str(x["job"])))
    rows = [[x["table"], x["records"]] + [num(x.get(k)) for k in extras] + [x.get(k) for k in OUTPUT_TEXT_FIELDS]
            + [x["exportedCounter"], result(x["records"], x["exportedCounter"])] for x in tables]
    recs = [x["records"] for x in tables]
    total = sum(recs) if recs and all(isinstance(v, int) for v in recs) else None
    tcount = total_counter if counter_seen else None
    total_extras = []
    for k in extras:
        vals = [x.get(k) for x in tables]
        total_extras.append(sum(vals) if vals and all(isinstance(v, (int, float)) for v in vals) else None)
    total_row = [OUTPUT_TOTAL, total] + total_extras + [""] * len(OUTPUT_TEXT_FIELDS) + [tcount, result(total, tcount)]
    return {"header": header, "rows": rows, "total_row": total_row, "total": total, "totalCounter": tcount,
            "sources": sources, "schemas": sorted(schemas), "extras": extras, "notExported": not_exported,
            "tables": [(x["table"], x["records"]) for x in tables],
            "jobs": sorted({x["job"] for x in tables})}


def outputs_section(ho, hadoop_reports):
    lines = ["## Hadoop output records", ""]
    if ho is None:
        return lines + ["absent", ""]
    lines.append("Source: %s (schemaVersion %s). Records written per table, as the manifest records them; "
                 "hadoop-outputs.tsv holds the table with the job's EXPORTED_<TABLE> counter next to each value." % (
                     ", ".join("raw/%s" % s for s in ho["sources"]), ", ".join(ho["schemas"])))
    lines.append("")
    lines += ["- %s: %s" % (fmt(t), fmt(n)) for t, n in ho["tables"]]
    tr = ho["total_row"]
    lines.append("- total: %s (EXPORTED_RECORDS counter: %s, %s)" % (fmt(ho["total"]), fmt(ho["totalCounter"]), tr[-1]))
    lines.append("")
    if ho["notExported"]:
        lines.append("Not exported, per the manifest: %s." % "; ".join(ho["notExported"]))
    reduce_out = [num(((r.get("counters") or {}).get(HADOOP_TASK) or {}).get("REDUCE_OUTPUT_RECORDS"))
                  for r in hadoop_reports.values() if isinstance(r.get("counters") or {}, dict)
                  and isinstance((r.get("counters") or {}).get(HADOOP_TASK) or {}, dict)]
    if reduce_out and len(reduce_out) == len(hadoop_reports) and all(v == 0 for v in reduce_out):
        lines.append(MOS_NOTE)
    return lines + [""]


def to_epoch(s):
    try:
        d = datetime.datetime.fromisoformat(str(s).replace("Z", "+00:00"))
    except ValueError:
        return None
    if d.tzinfo is None:
        return None
    return int(d.timestamp())


def utc(t):
    return None if t is None else datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


# ------------------------------------------------------------------ WO-15-EB-5: capacity record
ROW = re.compile(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z)\t(submission|wait|steps-end|post-run)\t(ig-[A-Za-z0-9]{1,64})\t"
                 r"(MASTER|CORE|TASK)\t(ON_DEMAND|SPOT)\t([a-z0-9]+\.[a-z0-9]+)\t([0-9]{1,4})\t([0-9]{1,4})\t([A-Z_]{1,32})$")
PAGE = re.compile(r"^list-instances\.(steps-end|post-run)\.page-([0-9]{3})\.json$")
TOKEN = re.compile(r"^[A-Za-z0-9_.:-]{1,64}$")


def token(v, where):
    """A recorded identifier or code: a plain token or 'absent'; anything else refuses (value not shown)."""
    if v in (None, ""):
        return None
    if not isinstance(v, str) or not TOKEN.match(v):
        refuse("%s is not a plain identifier" % where)
    leak_guard(v, where)
    return v


def capacity_rows(cap):
    rows = []
    p = os.path.join(cap, "instance-groups.tsv")
    if not os.path.isfile(p):
        return rows
    with open(p, encoding="utf-8") as f:
        for i, line in enumerate(f):
            line = line.rstrip("\n")
            if i == 0:
                continue
            m = ROW.match(line)
            if m:
                g = m.groups()
                rows.append({"utc": g[0], "t": to_epoch(g[0]), "label": g[1], "group": g[2], "type": g[3], "market": g[4],
                             "itype": g[5], "requested": int(g[6]), "running": int(g[7]), "state": g[8]})
    return rows


def capacity_instances(cap, groups):
    """{ci id: row} merged over the lists (post-run wins); every field a token or a time."""
    out = {}
    for stem in ("steps-end", "post-run"):
        for n in sorted(os.listdir(cap)) if os.path.isdir(cap) else []:
            m = PAGE.match(n)
            if not m or m.group(1) != stem:
                continue
            d = load_json(os.path.join(cap, n))
            for k, x in enumerate((d or {}).get("Instances") or [] if isinstance(d, dict) else [], 1):
                if not isinstance(x, dict):
                    continue
                where = "capacity list %s page %s instance %d" % (stem, m.group(2), k)
                st = x.get("Status") if isinstance(x.get("Status"), dict) else {}
                tl = st.get("Timeline") if isinstance(st.get("Timeline"), dict) else {}
                rsn = st.get("StateChangeReason") if isinstance(st.get("StateChangeReason"), dict) else {}
                cid = token(x.get("Id"), where + " Id")
                if cid is None:
                    continue
                created, ready, end = (to_epoch(tl.get(k2)) if tl.get(k2) else None for k2 in ("CreationDateTime", "ReadyDateTime", "EndDateTime"))
                msg = rsn.get("Message") if isinstance(rsn.get("Message"), str) else ""
                code = token(rsn.get("Code"), where + " StateChangeReason.Code")
                gid = token(x.get("InstanceGroupId"), where + " InstanceGroupId")
                prev = out.get(cid, {})
                out[cid] = {"id": cid, "ec2": token(x.get("Ec2InstanceId"), where + " Ec2InstanceId"), "group": gid,
                            "type": groups.get(gid), "market": token(x.get("Market"), where + " Market"),
                            "itype": token(x.get("InstanceType"), where + " InstanceType"),
                            "state": token(st.get("State"), where + " Status.State"), "code": code,
                            "spotSignal": bool(SPOT_SIGNAL.search(msg) or SPOT_SIGNAL.search(code or "")),
                            "created": created, "ready": ready, "end": end,
                            # the steps-end list's own timeline (WO-15-EB-6): never filled in from the post-run list
                            "seCreated": created if stem == "steps-end" else prev.get("seCreated"),
                            "seReady": ready if stem == "steps-end" else prev.get("seReady"),
                            "seen": sorted(set(prev.get("seen", [])) | {stem})}
    return out


def phase_of(t, S, E, wend):
    if S is not None and t < S:
        return "before-steps"
    if E is None or t <= E:
        return "steps"
    if t <= wend:
        return "post-window"
    return "after-window"


def scaling(rows, inst, S, E, wend, policy, max_inst, itype, cap_facts):
    """(criteria rows, events, summary dict)."""
    by_type = {}
    for r in rows:
        by_type.setdefault(r["type"], []).append(r)
    task = sorted(by_type.get("TASK", []), key=lambda r: r["t"])
    core = sorted(by_type.get("CORE", []), key=lambda r: r["t"])
    # events: changes between consecutive snapshots of the same group
    events = []
    spot_end = sorted(i["end"] for i in inst.values() if i["market"] == "SPOT" and i["end"] is not None)
    for gtype, rs in (("CORE", core), ("TASK", task)):
        rs = sorted(rs, key=lambda r: (r["group"], r["t"]))
        for a, b in zip(rs, rs[1:]):
            if a["group"] != b["group"]:
                continue
            for field, up, down in (("requested", "scale-out-requested", "scale-in-requested"),
                                    ("running", "scale-out-provisioned", "scale-in-released")):
                if b[field] == a[field]:
                    continue
                kind = up if b[field] > a[field] else down
                if (kind == "scale-in-released" and E is not None and b["t"] <= E and b["requested"] >= a["requested"]
                        and any(a["t"] - 120 <= x <= b["t"] for x in spot_end)):
                    kind = "spot-reclaimed"
                events.append([b["utc"], phase_of(b["t"], S, E, wend), gtype, b["group"], field, a[field], b[field], kind])
    events.sort(key=lambda e: (e[0], e[2], e[3], e[4]))
    ev = lambda r: "%s %s %s requested %d running %d" % (r["utc"], r["type"], r["group"], r["requested"], r["running"])
    crit = []
    summ = {}
    # ---- scale-out: manifest successCriteria[6], with the bounds of INTERPRETATION (documented in the header,
    # results.md and summary.json). The request window is the rows after the submission snapshot and strictly
    # before E. The TASK path needs a request row in that window AND a later row with TASK running >= 1 taken
    # no later than the steps-end snapshot (that snapshot included; WO-15-EB-7), AND the steps-end
    # list-instances pages themselves showing a TASK instance with its CreationDateTime and ReadyDateTime
    # (never filled in from the post-run list). A CORE scale-out needs a CORE row in the request window with
    # requested or running ABOVE 2; a CORE row below 2 is a capacity loss, never a scale-out.
    def in_out_window(r):
        return r["label"] != "submission" and E is not None and r["t"] < E
    se_rows = [r["t"] for r in rows if r["label"] == "steps-end"]
    run_bound = min(se_rows) if se_rows else E
    req = next((r for r in task if in_out_window(r) and r["requested"] >= 1), None)
    run_in = next((r for r in task if req is not None and run_bound is not None and r["label"] != "submission"
                   and req["t"] < r["t"] <= run_bound and r["running"] >= 1), None)
    run_late = None if (run_in or not req) else next((r for r in task if r["t"] > req["t"] and r["running"] >= 1), None)
    core_up = next((r for r in core if in_out_window(r) and (r["requested"] > 2 or r["running"] > 2)), None)
    core_loss = next((r for r in core if in_out_window(r) and (r["requested"] < 2 or r["running"] < 2)), None)
    task_inst = sorted((i for i in inst.values() if i["type"] == "TASK"), key=lambda i: (i["created"] or 0, i["id"]))
    se_listed = [i for i in task_inst if "steps-end" in i["seen"] and i["seCreated"] is not None and i["seReady"] is not None]
    task_out = bool(req and run_in)
    task_pass = task_out and bool(se_listed)
    via = sorted((["TASK"] if task_out else []) + (["CORE"] if core_up else []))
    loss_note = ("; CORE below 2 at %s (a capacity loss, not a scale-out)" % ev(core_loss)) if core_loss else ""
    late_note = ("; TASK running >= 1 first at %s, after the steps-end snapshot (outside the scale-out bound)" % ev(run_late)) if run_late else ""
    # WO-15-EB-7 finding E: a TASK request that never reached running 1 within the bound is always cited
    not_granted = ("TASK request %s never reached running >= 1 by the steps-end snapshot (spot-not-granted)%s" % (ev(req), late_note)
                   if req and not run_in else "")
    if via:
        out_kind = "scale-out"
        parts = []
        if task_out:
            parts.append("TASK request %s; provisioned %s; steps-end list-instances task instance %s" % (
                ev(req), ev(run_in), ", ".join("%s created %s ready %s" % (i["id"], utc(i["seCreated"]), utc(i["seReady"])) for i in se_listed)
                or "absent (the steps-end pages show no TASK instance with CreationDateTime and ReadyDateTime)"))
        if core_up:
            parts.append("CORE scale-out %s" % ev(core_up))
        if not_granted:
            parts.append(not_granted)
        evid = "; ".join(parts) + loss_note
    elif req:
        out_kind = "spot-not-granted"
        evid = not_granted + loss_note
    else:
        out_kind = "no-scale-out"
        evid = "no row after submission and before the latest step end shows a TASK request or CORE requested or running above 2" + loss_note
    out_pass = task_pass or bool(core_up)
    crit.append(["scale-out", out_kind, "pass" if out_pass else "FAIL", evid])
    summ["scaleOut"] = {"outcome": out_kind, "passed": out_pass, "via": via,
                        "requestRow": req and req["utc"], "provisionedRow": run_in and run_in["utc"],
                        "provisionedAfterStepsEndRow": run_late and run_late["utc"],
                        "taskRequestNotGrantedRow": (req["utc"] if req and not run_in else None),
                        "runningRowBoundUtc": utc(run_bound),
                        "coreScaleOutRow": core_up and core_up["utc"], "coreLossRow": core_loss and core_loss["utc"],
                        "stepsEndTaskInstances": [i["id"] for i in se_listed],
                        "requestLatencySeconds": None if not (req and S is not None) else req["t"] - S,
                        "provisionLatencySeconds": None if not (req and run_in) else run_in["t"] - req["t"],
                        "taskReadyLatencySeconds": next((i["seReady"] - i["seCreated"] for i in se_listed), None)}
    # ---- scale-in: manifest successCriteria[7]. Only capacity that scaled out (above) can scale in, and every
    # group that scaled out must come back within (E, window end]: TASK to requested 0 and running 0 with the
    # post-run list showing the task instance (one of the steps-end task instances when there are any) with an
    # EndDateTime in the window; CORE to requested 2 and running 2.
    post_task = [r for r in task if E is not None and E < r["t"] <= wend]
    post_core = [r for r in core if E is not None and E < r["t"] <= wend]
    task_back = next((r for r in post_task if r["requested"] == 0 and r["running"] == 0), None) if task_out else None
    core_back = next((r for r in post_core if r["requested"] == 2 and r["running"] == 2), None) if core_up else None
    se_ids = {i["id"] for i in se_listed}
    ended = [i for i in task_inst if task_out and i["end"] is not None and E is not None and E < i["end"] <= wend
             and "post-run" in i["seen"] and (not se_ids or i["id"] in se_ids)]
    task_ok = bool(task_out and task_back and ended)
    core_ok = bool(core_up and core_back)
    in_pass = bool(via) and (task_ok or not task_out) and (core_ok or not core_up)
    in_kind = "scale-in" if in_pass else "no-scale-in-within-window"
    if not via:
        evid = "no TASK or CORE scale-out before the latest step end, so no added capacity could be released" + late_note
    else:
        parts = []
        if task_out:
            parts.append(("TASK released %s; %s" % (ev(task_back), ", ".join("%s ended %s" % (i["id"], utc(i["end"])) for i in ended))) if task_ok else
                         "TASK: no row in the post-run window shows requested 0 and running 0" if not task_back else
                         "TASK released %s but the post-run list shows no task instance ending in the window" % ev(task_back))
        if core_up:
            parts.append("CORE back to 2 at %s" % ev(core_back) if core_ok else
                         "CORE: no row in the post-run window shows requested 2 and running 2 (core count never back to 2)")
        evid = "; ".join(parts)
    crit.append(["scale-in", in_kind, "pass" if in_pass else "FAIL", evid])
    backs = [r for r in (task_back, core_back) if r is not None]
    back = max(backs, key=lambda r: r["t"]) if backs and in_pass else (backs[0] if backs else None)
    summ["scaleIn"] = {"outcome": in_kind, "passed": in_pass, "releasedRow": back and back["utc"],
                       "taskReleasedRow": task_back and task_back["utc"], "coreReleasedRow": core_back and core_back["utc"],
                       "instanceEnds": [utc(i["end"]) for i in ended],
                       "releaseLatencySeconds": None if not (back and E is not None) else back["t"] - E,
                       "instanceEndLatencySeconds": [i["end"] - E for i in ended] if E is not None else []}
    # spot interruption
    reclaimed = [i for i in task_inst if i["market"] == "SPOT" and ((i["end"] is not None and E is not None and i["end"] < E) or i["spotSignal"])]
    crit.append(["spot-interruption", "spot-reclaimed" if reclaimed else "none", "recorded" if reclaimed else "pass",
                 ", ".join("%s ended %s code %s" % (i["id"], fmt(utc(i["end"])), fmt(i["code"])) for i in reclaimed)
                 or "no SPOT instance ended before the latest step end or names a Spot interruption"])
    summ["spotReclaimed"] = [{"instance": i["id"], "end": utc(i["end"]), "code": i["code"]} for i in reclaimed]
    # bounds
    snaps = {}
    for r in rows:
        snaps.setdefault((r["utc"], r["label"]), []).append(r)
    over = sorted(k for k, rs in snaps.items() if sum(r["requested"] for r in rs) > max_inst or sum(r["running"] for r in rs) > max_inst)
    peak_req = max((sum(r["requested"] for r in rs) for rs in snaps.values()), default=None)
    peak_run = max((sum(r["running"] for r in rs) for rs in snaps.values()), default=None)
    pol_ok = policy is not None and [policy.get(k) for k in ("MinimumCapacityUnits", "MaximumCapacityUnits",
                                                              "MaximumOnDemandCapacityUnits", "MaximumCoreCapacityUnits")] == [2, 3, 2, 2]
    prof = [r for r in rows if r["itype"] != itype or (r["type"] in ("MASTER", "CORE") and r["market"] != "ON_DEMAND")
            or (r["type"] == "TASK" and r["market"] != "SPOT")]
    bounds_ok = pol_ok and not over and not prof and bool(rows)
    crit.append(["scaling-bounds", "as-approved" if bounds_ok else "deviation", "pass" if bounds_ok else "FAIL",
                 "policy %s; peak requested %s, peak running %s (bound %d); %d rows off the m5.xlarge ON_DEMAND/SPOT profile" % (
                     "2,3,2,2" if pol_ok else "not 2,3,2,2 or absent", fmt(peak_req), fmt(peak_run), max_inst, len(prof))])
    summ["peakRequested"], summ["peakRunning"] = peak_req, peak_run
    comp = bool(cap_facts and cap_facts.get("complete") is True)
    reasons = [safe_text(x, "capacity incomplete reason") for x in (cap_facts or {}).get("incompleteReasons") or []] if cap_facts else []
    crit.append(["capacity-record", "complete" if comp else "incomplete", "pass" if comp else "FAIL",
                 "complete=1, no errors.txt, runner rc not 2" if comp else ("; ".join(reasons) or "the import recorded no capacity facts")])
    summ["capacityComplete"] = comp
    summ["events"] = {"total": len(events), **{k: sum(1 for e in events if e[7] == k) for k in
                      ("scale-out-requested", "scale-out-provisioned", "scale-in-requested", "scale-in-released", "spot-reclaimed")}}
    return crit, events, summ


def svg_timeline(path, rows, S, E, wend):
    """Requested (dashed) and running (solid) per group over time; vertical lines at S, E, window end."""
    w, h, left, top, bottom = 820, 300, 60, 40, 50
    ts = [r["t"] for r in rows if r["t"] is not None] + [x for x in (S, E, wend) if x is not None]
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" font-family="sans-serif" font-size="12">' % (w, h),
           '<text x="10" y="22" font-size="14">EMR capacity per instance group (requested dashed, running solid; instances)</text>']
    if not rows:
        out.append('<text x="10" y="60" fill="#a33">no capacity rows in raw/</text></svg>')
    else:
        t0, t1 = min(ts), max(ts)
        span = max(t1 - t0, 1)
        vmax = max(max(r["requested"] for r in rows), max(r["running"] for r in rows), 1)
        x = lambda t: left + (w - left - 20) * (t - t0) / span
        y = lambda v: h - bottom - (h - top - bottom) * v / vmax
        for v in range(0, vmax + 1):
            out.append('<line x1="%d" y1="%.1f" x2="%d" y2="%.1f" stroke="#ddd"/><text x="%d" y="%.1f">%d</text>' % (left, y(v), w - 20, y(v), left - 20, y(v) + 4, v))
        for t, label in ((S, "first step start"), (E, "latest step end"), (wend, "post-run window end")):
            if t is not None:
                out.append('<line x1="%.1f" y1="%d" x2="%.1f" y2="%d" stroke="#888"/><text x="%.1f" y="%d" font-size="10">%s</text>' % (
                    x(t), top, x(t), h - bottom, x(t) + 2, h - bottom + 14, esc_xml(label)))
        colors = {"MASTER": "#777", "CORE": "#4a78a8", "TASK": "#c0504d"}
        for gtype in ("MASTER", "CORE", "TASK"):
            rs = sorted((r for r in rows if r["type"] == gtype), key=lambda r: r["t"])
            for field, dash in (("requested", ' stroke-dasharray="5,3"'), ("running", "")):
                pts = []
                for a, b in zip(rs, rs[1:] + [None]):
                    pts.append("%.1f,%.1f" % (x(a["t"]), y(a[field])))
                    if b is not None:
                        pts.append("%.1f,%.1f" % (x(b["t"]), y(a[field])))
                if pts:
                    out.append('<polyline fill="none" stroke="%s" stroke-width="2"%s points="%s"/>' % (colors[gtype], dash, " ".join(pts)))
            out.append('<text x="%d" y="%d" fill="%s">%s</text>' % (w - 200 + 60 * ["MASTER", "CORE", "TASK"].index(gtype), 22, colors[gtype], gtype))
        out.append("</svg>")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(out) + "\n")


def svg_lifetimes(path, inst, S, E, wend):
    items = sorted(inst.values(), key=lambda i: (i["created"] or 0, i["id"]))
    w, left, bar, gap, top = 820, 200, 16, 8, 40
    h = top + max(len(items), 1) * (bar + gap) + 40
    out = ['<svg xmlns="http://www.w3.org/2000/svg" width="%d" height="%d" font-family="sans-serif" font-size="12">' % (w, h),
           '<text x="10" y="22" font-size="14">Instance lifetimes (creation to end; darker from ready)</text>']
    ts = [t for i in items for t in (i["created"], i["ready"], i["end"]) if t is not None] + [t for t in (S, E, wend) if t is not None]
    if not items or not ts:
        out.append('<text x="10" y="60" fill="#a33">no list-instances data in raw/</text>')
    else:
        t0, t1 = min(ts), max(ts)
        span = max(t1 - t0, 1)
        x = lambda t: left + (w - left - 20) * (t - t0) / span
        for k, i in enumerate(items):
            yy = top + k * (bar + gap)
            out.append('<text x="%d" y="%d" text-anchor="end">%s %s %s</text>' % (left - 6, yy + 12, esc_xml(i["type"] or "?"), esc_xml(i["market"] or "?"), esc_xml(i["id"])))
            if i["created"] is not None:
                end = i["end"] if i["end"] is not None else t1
                out.append('<rect x="%.1f" y="%d" width="%.1f" height="%d" fill="#c9d6e8"/>' % (x(i["created"]), yy, max(x(end) - x(i["created"]), 1), bar))
                if i["ready"] is not None:
                    out.append('<rect x="%.1f" y="%d" width="%.1f" height="%d" fill="#4a78a8"/>' % (x(i["ready"]), yy, max(x(end) - x(i["ready"]), 1), bar))
        for t in (S, E, wend):
            if t is not None:
                out.append('<line x1="%.1f" y1="%d" x2="%.1f" y2="%d" stroke="#888"/>' % (x(t), top - 4, x(t), h - 30))
    out.append("</svg>")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(out) + "\n")


def pinned_table(repo, manifest, name):
    """(rows as lists, None) of an A table pinned in the sealed manifest copy when the working-tree file
    hashes to its pin; (None, reason) otherwise."""
    pin = next((i for i in (manifest.get("dataset") or {}).get("inputs") or [] if isinstance(i, dict) and i.get("name") == name), None)
    if not pin or not str(pin.get("source", "")).startswith("repo:"):
        return None, "not pinned in the manifest"
    rel = pin["source"][5:]
    p = os.path.join(repo, *rel.split("/"))
    if not os.path.isfile(p):
        return None, "missing from the repository"
    if sha256(p) != pin.get("sha256"):
        return None, "does not match its pin"
    with open(p, encoding="utf-8") as f:
        return [line.rstrip("\n").split("\t") for line in f], None


def ratio(b, a):
    return None if not isinstance(a, (int, float)) or not isinstance(b, (int, float)) or a == 0 else round(b / a, 4)


def intval(s):
    return int(s) if isinstance(s, str) and re.match(r"^-?[0-9]+$", s) else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True)
    ap.add_argument("--repo", default=None)
    a = ap.parse_args()

    run_dir = os.path.abspath(a.run_dir)
    raw = os.path.join(run_dir, "raw")
    run_id = os.path.basename(run_dir.rstrip(os.sep))
    exp_root = os.path.dirname(os.path.dirname(run_dir))
    if os.path.basename(exp_root) != EXP_ID or os.path.basename(os.path.dirname(run_dir)) != "runs":
        refuse("--run-dir must be experiments/%s/runs/<runId>" % EXP_ID)
    repo = os.path.abspath(a.repo) if a.repo else os.path.dirname(os.path.dirname(exp_root))
    seal_msg, sealed = seal_problem(raw)
    if seal_msg:
        refuse(seal_msg)
    n_files = len(sealed)
    rec = load_json(os.path.join(raw, "import-record.json"))
    if not isinstance(rec, dict) or rec.get("runId") != run_id:
        refuse("raw/import-record.json missing, unreadable, or for another run ID")
    limitations = [str(x) for x in (rec.get("limitations") or [])]
    red = load_json(os.path.join(raw, "redaction-record.json"))
    if (not isinstance(red, dict) or red.get("schemaVersion") != REDACTION_SCHEMA or red.get("runId") != run_id
            or not isinstance(red.get("files"), list)):
        refuse("raw/redaction-record.json missing, unreadable, or for another run ID; derived data is built only "
               "from redacted raw data (WO-15-EA-M2, WO-15-EB-5)")
    manifest = load_json(os.path.join(raw, "manifest.json")) or {}
    red_files = [f for f in red["files"] if isinstance(f, dict)]
    redaction = {"filesRedacted": len(red_files), "filesScanned": red.get("filesScanned"),
                 "placeholderFamilies": sorted(str(k) for k in (red.get("placeholderFamilies") or [])),
                 "ipAddresses": (red.get("valuesFound") or {}).get("ipAddresses"),
                 "dnsNames": (red.get("valuesFound") or {}).get("dnsNames")}

    # ---- steps (A)
    steps = [s for s in (rec.get("steps") or []) if isinstance(s, dict)]
    causes = {}
    for s in steps:
        if s.get("state") != "COMPLETED":
            causes[(str(s.get("arm")), str(s.get("id")))] = failure_cause(s, raw)
    step_rows = [(s.get("arm"), s.get("id"), escape_opt(s.get("name")), s.get("state"), s.get("startUtc"),
                  s.get("endUtc"), s.get("durationSeconds"),
                  "" if s.get("state") == "COMPLETED" else cause_cell(causes[(str(s.get("arm")), str(s.get("id")))]))
                 for s in steps]
    step_rows.sort(key=lambda r: (str(r[0]), str(r[4]), str(r[1])))
    failed_step_limitations = ["The Hadoop arm failed: EMR step %s (%s) ended FAILED; %s." % (
        r[1], fmt(r[2]), cause_phrase(causes[(str(r[0]), str(r[1]))])) for r in step_rows if r[3] == "FAILED"]
    starts = [to_epoch(str(r[4]).replace("Z", "+00:00")) for r in step_rows if r[4]]
    ends = [to_epoch(str(r[5]).replace("Z", "+00:00")) for r in step_rows if r[5]]
    S = min(starts) if starts else None
    E = max(ends) if ends else None

    # ---- hadoop counters (A)
    hadoop_rows, j01_rows, hadoop_reports = [], [], {}
    slices = expected_slices(raw) or []
    for ci, p in enumerate(find(os.path.join(raw, "hadoop", "reports"), "counters.json"), 1):
        d = load_json(p)
        if not isinstance(d, dict) or "job" not in d:
            limitations.append("an unreadable Hadoop counters report (ordinal %d in sorted path order)" % ci)
            continue
        cg = d.get("counters")
        if cg is not None and not isinstance(cg, dict):
            refuse("Hadoop counters report %d (sorted path order): its counters are not an object" % ci)
        for gi, g in enumerate(sorted(cg or {}), 1):
            if not isinstance(cg[g], dict):
                refuse("Hadoop counters report %d (sorted path order): counter group %d is not an object" % (ci, gi))
        hadoop_reports[safe_text(d["job"], "Hadoop counters report %d job" % ci)] = d
    for job in sorted(hadoop_reports):
        d = hadoop_reports[job]
        c = d.get("counters") or {}
        jc, tc = c.get(HADOOP_JOB) or {}, c.get(HADOOP_TASK) or {}
        hadoop_rows.append([job, token(d.get("hadoopJobId"), "Hadoop job ID"), num(d.get("reducers"))]
                           + [num(jc.get(k)) for k in JOB_COUNTERS] + [num(tc.get(k)) for k in TASK_COUNTERS])
        if job.startswith("j01"):
            seen, extra = {}, []
            for inp in d.get("inputs") or []:
                if not isinstance(inp, dict):
                    continue
                path = str(inp.get("path", ""))
                s = j01_match(path, slices)
                if s is None:
                    extra.append([safe_text(j01_label(path), "J01 input label"), None, num(inp.get("inputRecords")), None, "unexpected"])
                elif s[0] not in seen:
                    seen[s[0]] = num(inp.get("inputRecords"))
            for path, sha, _suffix, n in slices:
                got = seen.get(path)
                j01_rows.append([path, sha, got, n, "absent" if got is None else ("pass" if got == n else "FAIL")])
            j01_rows += sorted(extra, key=lambda r: str(r[0]))
    if not hadoop_reports:
        limitations.append("no Hadoop counters reports in raw/hadoop/reports/; record and task counts are absent")

    # ---- cloudwatch (A, without the sibling coverage statements)
    cw_rows = []
    for r, _d, files in os.walk(os.path.join(raw, "metrics")):
        for n in sorted(files):
            if ".data-" not in n or not n.endswith(".json"):
                continue
            d = load_json(os.path.join(r, n)) or {}
            for res in d.get("MetricDataResults") or [] if isinstance(d, dict) else []:
                if not isinstance(res, dict):
                    continue
                vals = [v for v in res.get("Values") or [] if isinstance(v, (int, float))]
                cw_rows.append([safe_text(res.get("Label") or "", "CloudWatch label"), len(vals),
                                round(sum(vals) / len(vals), 4) if vals else None, max(vals) if vals else None])
    cw_rows.sort(key=lambda x: str(x[0]))
    if not cw_rows:
        limitations.append("no CloudWatch datapoints in raw/metrics/; the scaling claims rest on the recorded capacity "
                           "rows only (CloudWatch corroboration absent, a limitation, not a failure)")
    else:
        limitations.append("CloudWatch EMR metrics are cluster-wide aggregates at the export period, not per step; they "
                           "corroborate, never replace, the recorded capacity rows")

    # ---- outputs (A)
    ho = hadoop_outputs(raw)

    # ---- capacity (WO-15-EB-5)
    cap = os.path.join(raw, "hadoop", "capacity")
    rows = capacity_rows(cap)
    groups = {r["group"]: r["type"] for r in rows}
    inst = capacity_instances(cap, groups)
    ccfg = kv_file(os.path.join(cap, "capacity-config.txt"))
    ws, pr = intval(ccfg.get("windowStart")), intval(ccfg.get("postRunSeconds"))
    wend = (ws if ws is not None else E) + (pr if pr is not None else POST_RUN_DEFAULT) if (ws is not None or E is not None) else None
    pol_doc = load_json(os.path.join(cap, "managed-scaling-policy.submission.json"))
    policy = ((pol_doc or {}).get("ManagedScalingPolicy") or {}).get("ComputeLimits") if isinstance(pol_doc, dict) else None
    policy = policy if isinstance(policy, dict) else None
    limits = manifest.get("limits") or {}
    max_inst = limits.get("emrMaxCapacityUnits") if isinstance(limits.get("emrMaxCapacityUnits"), int) else 4
    cap_facts = rec.get("capacity") if isinstance(rec.get("capacity"), dict) else None
    crit, events, scal = scaling(rows, inst, S, E, wend or 0, policy, max_inst, "m5.xlarge", cap_facts)
    timeline, prev_run = [], {}
    for r in sorted(rows, key=lambda r: (r["t"], r["label"], r["type"], r["group"])):
        rel = max(0, prev_run[r["group"]] - r["running"]) if r["group"] in prev_run else 0
        prev_run[r["group"]] = r["running"]
        timeline.append([r["utc"], r["label"], phase_of(r["t"], S, E, wend or 0), None if S is None else r["t"] - S,
                         r["group"], r["type"], r["market"], r["itype"], r["requested"], r["running"], rel, r["state"]])
    snaps = {}
    for r in rows:
        snaps.setdefault((r["t"], r["utc"], r["label"]), []).append(r)
    for (t, u, lab), rs in sorted(snaps.items()):
        timeline.append([u, lab, phase_of(t, S, E, wend or 0), None if S is None else t - S, "(total)", "", "", "",
                         sum(r["requested"] for r in rs), sum(r["running"] for r in rs), None, ""])
    timeline.sort(key=lambda x: (x[0], x[1], x[4] == "(total)", str(x[5]), x[4]))
    inst_rows = [[i["id"], i["ec2"], i["group"], i["type"], i["market"], i["itype"], i["state"], i["code"],
                  "yes" if i["spotSignal"] else "no", utc(i["created"]), utc(i["ready"]), utc(i["end"]),
                  None if i["ready"] is None or i["created"] is None else i["ready"] - i["created"],
                  None if i["end"] is None or i["created"] is None else i["end"] - i["created"], ",".join(i["seen"])]
                 for i in sorted(inst.values(), key=lambda i: (i["created"] or 0, i["id"]))]
    if not rows:
        limitations.append("raw/hadoop/capacity/instance-groups.tsv is absent or has no row; no scaling claim can be made")

    # ---- baseline (A's pinned tables)
    a_jobs, why_j = pinned_table(repo, manifest, "a-hadoop-jobs-baseline")
    a_steps, why_s = pinned_table(repo, manifest, "a-steps-baseline")
    a_out, why_o = pinned_table(repo, manifest, "a-hadoop-outputs")
    base_rows, parity_rows = [], []
    hj = {r[0]: r for r in hadoop_rows}
    jcol = {k: 3 + i for i, k in enumerate(JOB_COUNTERS + TASK_COUNTERS)}
    if a_jobs:
        hdr = a_jobs[0]
        for ar in a_jobs[1:]:
            if not ar or ar[0] not in hj:
                continue
            br = hj[ar[0]]
            av = lambda k: intval(ar[hdr.index(k)]) if k in hdr else None
            for metric, bk in (("reducersConfigured", None), ("TOTAL_LAUNCHED_MAPS", "TOTAL_LAUNCHED_MAPS"),
                               ("TOTAL_LAUNCHED_REDUCES", "TOTAL_LAUNCHED_REDUCES"), ("REDUCE_SHUFFLE_BYTES", "REDUCE_SHUFFLE_BYTES")):
                bval = br[2] if bk is None else br[jcol[bk]]
                base_rows.append([ar[0], metric, av(metric), bval, ratio(bval, av(metric))])
    else:
        limitations.append("A's pinned a-hadoop-jobs-baseline is %s; baseline-comparison.tsv has no per-job rows" % why_j)
    if a_steps:
        hdr = a_steps[0]
        a_main = [r for r in a_steps[1:] if len(r) == len(hdr) and r[0] == "hadoop" and r[2].endswith("hadoop-pipeline-full")]
        b_main = [r for r in step_rows if str(r[2]).endswith("hadoop-pipeline-full")]
        if a_main:
            av = intval(a_main[0][hdr.index("durationSeconds")])
            bv = b_main[0][6] if b_main else None
            base_rows.append(["hadoop-pipeline-full", "stepWallSeconds", av, bv, ratio(bv, av)])
    else:
        limitations.append("A's pinned a-steps-baseline is %s; the step wall-time comparison is absent" % why_s)
    if a_out:
        a_map = {r[0]: intval(r[1]) for r in a_out[1:] if len(r) > 1}
        b_map = {str(t): n for t, n in ho["tables"]} if ho else {}
        if ho:
            b_map[OUTPUT_TOTAL] = ho["total"]
        for t in sorted(set(a_map) | set(b_map)):
            parity_rows.append([t, a_map.get(t), b_map.get(t), "equal" if a_map.get(t) == b_map.get(t) else "different"])
    else:
        limitations.append("A's pinned a-hadoop-outputs is %s; output-parity.tsv has no rows" % why_o)

    # ---- summary
    hs = kv_file(os.path.join(raw, "hadoop", "run-summary.txt"))

    def total(rows_, i):
        vals = [r[i] for r in rows_ if isinstance(r[i], (int, float))]
        return sum(vals) if vals else None
    wall = [r[6] for r in step_rows if isinstance(r[6], int)]
    failures = rec.get("failures") or []
    checks = rec.get("checks") or []
    summary = {
        "runId": run_id, "experimentId": EXP_ID, "outcome": rec.get("outcome"),
        "manifestSha256": (rec.get("manifest") or {}).get("sha256"),
        "approvalVerified": (rec.get("approval") or {}).get("verified"),
        "commitSha": (rec.get("code") or {}).get("commitSha"),
        "clusterIds": rec.get("clusterIds"), "clusterIsA": A_CLUSTER in (rec.get("clusterIds") or []),
        "region": rec.get("region"), "datasetSnapshot": rec.get("datasetSnapshot"),
        "startedAt": rec.get("startedAt"), "endedAt": rec.get("endedAt"), "rawFilesVerified": n_files,
        "hadoop": {"stepState": hs.get("pipelineStepState"), "stepWallSecondsSum": sum(wall) if wall else None,
                   "instances": hs.get("instances"), "costEstimateUsd": hs.get("costEstimateUsd"),
                   "clusterId": hs.get("clusterId"), "jobs": len(hadoop_rows),
                   "reducersConfigured": sorted({r[2] for r in hadoop_rows if r[2] is not None}),
                   "outputRecords": None if ho is None else ho["total"],
                   **{k: total(hadoop_rows, jcol[k]) for k in JOB_COUNTERS + TASK_COUNTERS}},
        "capacity": {"snapshots": len(snaps), "rows": len(rows), "instances": len(inst),
                     "windowStartUtc": utc(ws), "windowEndUtc": utc(wend) if wend else None,
                     "firstStepStartUtc": utc(S), "latestStepEndUtc": utc(E), **scal},
        "criteria": {c[0]: {"outcome": c[1], "result": c[2]} for c in crit},
        "baseline": {"jobsCompared": len({r[0] for r in base_rows if r[0] != "hadoop-pipeline-full"}),
                     "outputParity": None if not parity_rows else all(r[3] == "equal" for r in parity_rows)},
        "estimatedCostUsdSum": rec.get("estimatedCostUsdSum"),
        "costBoundUsd": (rec.get("limitsApplied") or {}).get("costBoundUsd"),
        "checksPassed": sum(1 for c in checks if c.get("passed") is True),
        "checksFailed": sum(1 for c in checks if c.get("passed") is not True),
        "failures": len(failures), "j01InputParity": [r[4] for r in j01_rows],
        "limitations": sorted(set(limitations)), "redaction": redaction, "errata": [ERRATUM_TABLES], "interpretation": INTERPRETATION,
    }
    fixed = [
        "Cost is the run script's estimate (hourly estimate x (MAX_WALL_MINUTES + idle timeout) / 60), at list prices with "
        "the Spot bid ceiling, not billed cost.",
        "One run (n=1) on one bounded corpus; B differs from A in more than partitioning (the Spot task group, the "
        "capacity-recording calls, a different cluster, a jar built at a later commit), so the B/A ratios are descriptive.",
        "Scaling times are bounded by the snapshot cadence (60 s, taken at 30 s step polls) plus one call; list-instances "
        "times are EMR's own timeline.",
        "raw/ holds redacted copies (WO-15-EA-M2, WO-15-EB-5): account ID, bucket names, local roots, home user name, "
        "profile, IP addresses and EC2 DNS names are placeholders; no derived value depends on them.",
        "A dotted quad that touches a letter (a version tag such as the letter v before four numbers) is not rewritten as an "
        "address by the redaction rule unless the same value was found as an address elsewhere; an RFC 1918 dotted quad "
        "touching a letter is refused by the importer's fail-closed relaxed scan (WO-15-EB-6) rather than kept.",
        ERRATUM_TABLES,
    ] + INTERPRETATION + failed_step_limitations + summary["limitations"]
    commit = next((c for c in checks if c.get("name") == "hadoop.commit"), None)
    if commit and commit.get("passed") is not True:
        m = COMMIT_DETAIL.search(str(commit.get("detail")))
        fixed.append("The Hadoop arm ran at git %s, which differs from code.commitSha outside the allowed paths (%s); check "
                     "hadoop.commit is recorded as failed and the data is kept." % (
                         ((m.group(1) if m else hs.get("gitSha")) or "unknown")[:12], m.group(3) if m else "not recorded by the import"))

    # ---- write (replace derived/<runId> as a whole, after a fail-closed scan)
    derived_root = os.path.join(exp_root, "derived")
    os.makedirs(derived_root, exist_ok=True)
    tmp = tempfile.mkdtemp(prefix=".tmp-", dir=derived_root)
    try:
        os.makedirs(os.path.join(tmp, "plots"))
        write_tsv(os.path.join(tmp, "steps.tsv"), ["arm", "stepId", "name", "state", "startUtc", "endUtc", "durationSeconds", "failure"], step_rows)
        write_tsv(os.path.join(tmp, "hadoop-jobs.tsv"), ["job", "hadoopJobId", "reducersConfigured"] + JOB_COUNTERS + TASK_COUNTERS, hadoop_rows)
        write_tsv(os.path.join(tmp, "inputs-j01.tsv"), ["slice", "sha256", "inputRecords", "datasetManifestRecordsKept", "result"], j01_rows)
        write_tsv(os.path.join(tmp, "checks.tsv"), ["name", "passed", "detail"],
                  sorted([c.get("name"), c.get("passed"), escape_opt(c.get("detail"))] for c in checks))
        write_tsv(os.path.join(tmp, "failures.tsv"), ["at", "step", "message"],
                  [[f.get("at"), f.get("step"), escape_opt(f.get("message"))] for f in failures])
        write_tsv(os.path.join(tmp, "cloudwatch.tsv"), ["label", "datapoints", "average", "maximum"], cw_rows)
        if ho is None:
            write_tsv(os.path.join(tmp, "hadoop-outputs.tsv"), ["table", "records"], [])
        else:
            write_tsv(os.path.join(tmp, "hadoop-outputs.tsv"), ho["header"], ho["rows"] + [ho["total_row"]])
        write_tsv(os.path.join(tmp, "capacity-timeline.tsv"), ["utc", "label", "phase", "secondsFromFirstStepStart", "groupId", "type",
                                                               "market", "instanceType", "requested", "running", "released", "state"], timeline)
        write_tsv(os.path.join(tmp, "instances.tsv"), ["instanceId", "ec2InstanceId", "groupId", "groupType", "market", "instanceType",
                                                       "state", "stateChangeCode", "spotSignal", "creationUtc", "readyUtc", "endUtc",
                                                       "readyLatencySeconds", "lifetimeSeconds", "seenIn"], inst_rows)
        write_tsv(os.path.join(tmp, "scale-events.tsv"), ["utc", "phase", "groupType", "groupId", "field", "from", "to", "kind"], events)
        write_tsv(os.path.join(tmp, "scaling.tsv"), ["criterion", "outcome", "result", "evidence"], crit)
        write_tsv(os.path.join(tmp, "baseline-comparison.tsv"), ["job", "metric", "a", "b", "bOverA"], base_rows)
        write_tsv(os.path.join(tmp, "output-parity.tsv"), ["table", "aRecords", "bRecords", "result"], parity_rows)
        with open(os.path.join(tmp, "summary.json"), "w", encoding="utf-8", newline="\n") as f:
            json.dump(summary, f, indent=2, sort_keys=True)
            f.write("\n")
        svg_bars(os.path.join(tmp, "plots", "step-durations.svg"), "EMR step wall-clock duration", "seconds",
                 [("%s %s" % (r[0], r[2]), r[6]) for r in step_rows])
        svg_bars(os.path.join(tmp, "plots", "hadoop-records.svg"), "Hadoop MAP_INPUT_RECORDS per job", "records",
                 [(r[0], r[jcol["MAP_INPUT_RECORDS"]]) for r in hadoop_rows])
        svg_timeline(os.path.join(tmp, "plots", "capacity-timeline.svg"), rows, S, E, wend)
        svg_lifetimes(os.path.join(tmp, "plots", "instance-lifetimes.svg"), inst, S, E, wend)
        lines = ["# Experiment B results: %s" % run_id, "",
                 "Generated by tools/derive.py from the sealed raw/ of this run (%d files verified against SHA256SUMS)." % n_files,
                 "Every number below is copied from raw data; scale-out and scale-in come from the recorded capacity rows "
                 "and list-instances timelines, never from configuration.", "", "## Summary", "",
                 "| Field | Value |", "|---|---|"]
        for k in ["outcome", "approvalVerified", "commitSha", "clusterIds", "clusterIsA", "region", "datasetSnapshot", "startedAt",
                  "endedAt", "estimatedCostUsdSum", "costBoundUsd", "checksPassed", "checksFailed", "failures"]:
            lines.append("| %s | %s |" % (k, fmt(summary[k])))
        for k in sorted(summary["hadoop"]):
            lines.append("| hadoop.%s | %s |" % (k, fmt(summary["hadoop"][k])))
        lines += ["", "## Scaling criteria (recorded metrics)", "", "| Criterion | Outcome | Result | Evidence |", "|---|---|---|---|"]
        lines += ["| %s | %s | %s | %s |" % (c[0], c[1], c[2], escape_text(c[3]).replace("|", "/")) for c in crit]
        lines += ["", "Scale events (scale-events.tsv): %s." % ", ".join("%s %d" % (k, v) for k, v in sorted(scal["events"].items())),
                  "Windows: first step start %s, latest step end %s, post-run window end %s." % (fmt(utc(S)), fmt(utc(E)), fmt(utc(wend) if wend else None)), ""]
        lines += outputs_section(ho, hadoop_reports)
        lines += ["## Comparison with Experiment A (pinned tables)", ""]
        lines += ["- %s %s: A %s, B %s, B/A %s" % (r[0], r[1], fmt(r[2]), fmt(r[3]), fmt(r[4])) for r in base_rows] or ["- absent"]
        if parity_rows:
            diff = [r for r in parity_rows if r[3] != "equal"]
            lines.append("- J09 output records: %s" % ("all %d rows equal A's" % len(parity_rows) if not diff else
                                                         "different: " + ", ".join("%s A %s B %s" % (r[0], fmt(r[1]), fmt(r[2])) for r in diff)))
        lines += ["", "## Failures", ""]

        def failure_line(f):
            line = "- %s %s: %s" % (f.get("at"), f.get("step"), escape_opt(f.get("message")))
            m = STEP_ENDED.match(str(f.get("message"))) if f.get("step") == "STEPS" else None
            if m and (m.group(1), m.group(2)) in causes:
                line += " (%s)" % cause_phrase(causes[(m.group(1), m.group(2))])
            return line
        lines += [failure_line(f) for f in failures] or ["- none recorded"]
        lines += ["", "## Limitations", ""] + ["- %s" % x for x in fixed]
        lines += ["", "Tables: steps.tsv, hadoop-jobs.tsv, hadoop-outputs.tsv, inputs-j01.tsv, checks.tsv, failures.tsv, "
                  "cloudwatch.tsv, capacity-timeline.tsv, instances.tsv, scale-events.tsv, scaling.tsv, baseline-comparison.tsv, "
                  "output-parity.tsv. Plots: plots/*.svg.", ""]
        with open(os.path.join(tmp, "results.md"), "w", encoding="utf-8", newline="\n") as f:
            f.write("\n".join(lines))
        for r, _d, files in os.walk(tmp):
            for n in sorted(files):
                with open(os.path.join(r, n), encoding="utf-8") as fh:
                    leak_guard(fh.read(), "derived file %s" % n)
        dest = os.path.join(derived_root, run_id)
        if os.path.isdir(dest):
            shutil.rmtree(dest)
        os.replace(tmp, dest)
    except BaseException:
        shutil.rmtree(tmp, ignore_errors=True)
        raise
    print("derived=%s" % os.path.relpath(os.path.join(derived_root, run_id), repo).replace(os.sep, "/"))
    print("DONE status=DERIVED run_id=%s outcome=%s scaleOut=%s scaleIn=%s" % (
        run_id, summary["outcome"], scal["scaleOut"]["outcome"], scal["scaleIn"]["outcome"]))


if __name__ == "__main__":
    main()
