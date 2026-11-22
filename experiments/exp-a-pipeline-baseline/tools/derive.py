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
  2 reads raw/redaction-record.json (required: raw/ holds REDACTED copies, WO-15-EA-M2; a run
    without the record is refused, so derived data is only built from redacted raw data; account
    IDs, bucket names, and local paths appear as <redacted:...> placeholders, which no derived
    value depends on), raw/import-record.json, raw/hadoop/** (steps, run-summary.txt, reports/**/counters.json),
    raw/spark/** (steps, run-summary.txt, reports/summary.json), raw/metrics/** (CloudWatch
    get-metric-data exports, AWS/ElasticMapReduce by JobFlowId from archive-evidence.sh
    --metrics-cluster-id); the Spark arm reads the J09 export of the Hadoop arm's EMR run e7ca4a95
    (not J01 output), so the J01 comparison applies to the Hadoop arm only. inputs-j01.tsv has
    one row per DBLP slice of raw/expected-inputs.tsv: a J01 input is that slice when its path holds
    /sha256=<the slice sha256>/ (the EMR staged form <raw uri>/<kind>/sha256=<sha>/<basename>) or,
    for a local run, ends with the slice's prefixes=.../dblp.xml suffix; result is pass (inputRecords
    equals records_kept), FAIL (differs), or absent (no such input); other inputs are 'unexpected';
  3 writes experiments/exp-a-pipeline-baseline/derived/<runId>/:
      steps.tsv hadoop-jobs.tsv spark-groups.tsv checks.tsv failures.tsv inputs-j01.tsv
      reference-parity.tsv cloudwatch.tsv summary.json results.md
      plots/step-durations.svg plots/hadoop-records.svg plots/spark-shuffle.svg
  steps.tsv has a failure column (WO-15-EA-CLOSE-2): empty for a COMPLETED step; otherwise the EMR
  FailureDetails the import stored as steps[].failure (Reason, Message, LogFile, in that order, as
  'Field: value' joined by '; ', escaped to one line by escape_text: backslash, tab, CR, LF as \\\\,
  \\t, \\r, \\n; every other control character (Unicode category Cc: U+0000-U+001F, U+007F-U+009F,
  NEL included) as \\xNN; U+2028 and U+2029 as \\u2028 and \\u2029; so str.splitlines() never splits
  a cell), or 'absent' when none was stored. When none was stored for a step that is not COMPLETED
  (WO-15-EA-CLOSE-5), the cell is instead 'stderr (first exception message): ' and the first line of
  that step's own sealed raw/<arm>/step-logs/<stepId>/stderr.gz (step ID fully matching
  s-<1 to 64 letters or digits>) matching a Java/Scala exception header after one log4j prefix is
  stripped (never a 'Caused by:' line), followed by its message continuation lines, joined by LF. The
  continuation stops before the first line that is a stack frame (whitespace then 'at '), a
  'Caused by: ' line, a 'Suppressed: ' line, a '... N more' line, an empty or whitespace-only line,
  or a log4j-prefixed line, and as soon as the text exceeds 300 characters; the text is then cut at
  300 characters with ' [truncated at 300 characters]'. A trailing CR is removed from every line; at
  most 64 MiB decompressed is scanned. Source order: FailureDetails, then stderr, then none. The same
  escaping applies to steps.tsv name,
  checks.tsv detail, failures.tsv message, and the results.md failure lines, so a tab or a line
  break in recorded text cannot change a table's column count. results.md quotes the cause next to
  each "<arm> step <id> ended <state>" failure and adds one limitation per step that ended FAILED
  ("recorded cause: ..." for FailureDetails; "EMR recorded no FailureDetails; stderr (first
  exception message): ..." for the fallback; "no failure cause was recorded by EMR", with a note when stderr.gz
  was read but gave no header, the scan cap was reached, or it could not be decompressed). The text
  is only quoted, never paraphrased. Both the decoded and the escaped form of each quoted value are checked;
  a value holding an unredacted bucket reference (s3://, s3a://, s3n://, arn:aws:s3:::, path-style
  s3[.-]<region>.amazonaws.com/<bucket>, virtual-host <bucket>.s3[.-]...amazonaws.com; anything but
  a <redacted:bucket-N> placeholder), a home path, or an account-context number refuses (exit 2,
  value not printed, nothing written), so derive never introduces such a value.
  The output is deterministic (sorted rows, no generation timestamp), so a rerun on the same raw
  data is byte-identical; that is the reproducibility check. The output directory is replaced
  as a whole. Raw files are only read.
EXIT: 0 written; 2 refused (integrity failure or unusable input).
"""

import argparse
import gzip
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile
import zlib

EXP_ID = "exp-a-pipeline-baseline"
REDACTION_SCHEMA = "scholarchain-experiment-redaction-v1"
HADOOP_TASK = "org.apache.hadoop.mapreduce.TaskCounter"
HADOOP_JOB = "org.apache.hadoop.mapreduce.JobCounter"
JOB_COUNTERS = ["TOTAL_LAUNCHED_MAPS", "TOTAL_LAUNCHED_REDUCES", "NUM_FAILED_MAPS",
                "NUM_FAILED_REDUCES", "NUM_KILLED_MAPS", "NUM_KILLED_REDUCES",
                "MILLIS_MAPS", "MILLIS_REDUCES"]
TASK_COUNTERS = ["MAP_INPUT_RECORDS", "MAP_OUTPUT_RECORDS", "REDUCE_INPUT_RECORDS",
                 "REDUCE_OUTPUT_RECORDS", "REDUCE_SHUFFLE_BYTES", "SPILLED_RECORDS"]
SPARK_FIELDS = ["jobs", "stages", "tasks", "inputRecords", "outputRecords", "shuffleReadBytes",
                "shuffleReadRecords", "shuffleWriteBytes", "shuffleWriteRecords"]
# records_kept of the two pinned DBLP slices (datasets/dataset-manifest.yaml), keyed by the slice
# path suffix in expected-inputs.tsv. Hadoop arm only: the Spark arm reads the J09 export of the
# Hadoop arm's EMR run e7ca4a95, not J01 output.
SLICE_RECORDS = {"prefixes=journals+conf_n=10000/dblp.xml": 10000, "prefixes=journals_n=5000/dblp.xml": 5000}
HEX64 = re.compile(r"^[0-9a-f]{64}$")


def expected_slices(raw):
    """[(expected-inputs path, sha256, records_kept)] for the two DBLP slices, from the SEALED copy
    raw/expected-inputs.tsv. On EMR, run-bounded-pipeline.sh stages each input at
    <raw uri>/<kind>/sha256=<sha256>/<basename> and J01 records that staged path, so the sha256 is the
    only stable key; the local form (.../prefixes=.../dblp.xml) is matched by suffix as well."""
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
    """The expected slice a J01 input path is, or None: by /sha256=<sha>/ (EMR staged form) first,
    then by the local prefixes= suffix."""
    for s in slices:
        if "/sha256=%s/" % s[1] in path:
            return s
    for s in slices:
        if path.endswith("/" + s[2]):
            return s
    return None


def j01_label(path):
    """A non-identifying label for a J01 input that matches no expected slice."""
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


# Run-specific limitations (WO-15-EA-M4-R1): lineage statements are made only for a run whose import
# record shows it used that lineage, so deriving the failed 77cece8b attempt never claims the e7ca4a95
# inputs. The lineage is identified by the import's spark.input-pairing check (passed, and its detail
# names the e7ca4a95 export the import pins); any other Spark arm is described from its own resolved
# input paths in raw/spark/run-config.resolved.txt (redacted copy: only the runs root is replaced).
NEW_LINEAGE_TOKEN = "run-v1-e7ca4a95dbd29b42cb0cb8eef9820d4a1575b24fa5d5e816a3c923fb647520c9"
OLD_EXPORT_TOKEN = "run-v1-77cece8b27f457cc792c5a6e6e3ced897dd791ff66defa1144910bb737fba5af"
# The failed <arm>.commit detail written by import-pipeline-evidence.sh (WO-15-EA-M4-R2).
COMMIT_DETAIL = re.compile(r"^gitSha '([^']*)' does not satisfy the commit rule against code\.commitSha (\S*); "
                           r"descends: (?:yes|no); drifted paths: (.*)$")
NEW_LINEAGE_LIMITATIONS = [
    "One lineage (human decision, WO-15-EA-L1/M4): the Spark arm read the J09 export of the Hadoop arm's EMR run "
    "run:v1:e7ca4a95 (downloaded to the local runs root), entity-resolution decisions run:v1:c777d56a "
    "(er-exp-a-20261121T223026Z/decisions-run) computed locally from that run's J06 candidates and J01/J02 works, "
    "and the path benchmarks benchmarks-exp-a-20261121T231441Z remapped to them, so Spark numbers are downstream "
    "of the Hadoop arm's output. The download and the local entity-resolution step are not part of the EMR "
    "measurement. The tree digests in raw/spark/run-summary.txt identify those inputs; checks spark.input-pairing "
    "and spark.input-trees compare them with the pins.",
    "Entity-resolution policy er-v2 (given-name guard, Phase 11) has had no fresh gold-set evaluation since "
    "Phase 11; its only before/after figures come from a biased what-if on the er-v1 gold labels.",
    "Adjudication used the in-process fake-abstain-all client (model fake:er-adjudicator-fake-v1), so the 500 "
    "selected pairs are UNRESOLVED; no real model was called.",
    "The first entity-resolution attempt er-exp-a-20261121T222946Z (nonce 7094417043413de34eae1933cf05ad67) "
    "failed with rc=2 in 0 s (core refused unset SCHOLARCHAIN_ENVIRONMENT and SCHOLARCHAIN_AWS_REGION) and wrote "
    "no decisions; it is kept in the local runs root at er-exp-a-20261121T222946Z, not in imported evidence. "
    "The decisions used are from the second attempt.",
    "An earlier Spark arm attempt on cluster j-0691913U7LESAC3WADU, on the 77cece8b export with er-v1 decisions, "
    "failed because that export predates Phase 9 (no author-affiliations table); it is preserved in the "
    "evidence root and imported as its own failed run, never discarded.",
    "Comparisons with Phase 6 Spark outputs change three inputs at once (Hadoop lineage 77cece8b to e7ca4a95, "
    "entity-resolution policy er-v1 to er-v2, identity rule spark-identity-cluster-v1 to v2); every hashed "
    "researcher ID differs from Phase 6, so Phase 6 numbers are not a like-for-like reference.",
]


# Step failure causes (WO-15-EA-CLOSE-2). import-pipeline-evidence.sh stores each step's EMR
# .Status.FailureDetails object unchanged as steps[].failure (null when EMR recorded none), read from
# the REDACTED staged copy of steps/*.json and covered by its pre-seal scan. derive.py quotes only the
# fields below, in this order, and adds no value of its own.
FAILURE_FIELDS = ["Reason", "Message", "LogFile"]
NO_CAUSE = "no failure cause was recorded by EMR"
# Fallback cause (WO-15-EA-CLOSE-5). Source order, fixed: (1) the stored EMR FailureDetails; (2) only
# for a step that is not COMPLETED and whose stored failure is null, the first Java/Scala exception
# header in that step's own sealed, redacted raw/<arm>/step-logs/<stepId>/stderr.gz; (3) NO_CAUSE.
# Rule for (2): the decompressed bytes are read in order, at most STDERR_SCAN_CAP bytes (a capped read
# drops its last, partial line); each line is decoded as UTF-8 (invalid bytes replaced, so the result
# is a function of the bytes only), a trailing CR is removed, and one log4j prefix (LOG4J_PREFIX) is
# stripped. The FIRST line matching EXCEPTION_HEADER is taken: the outermost exception, never a later
# "Caused by:" line (those do not match the header). An exception message that continues on the next
# lines (Spark's AnalysisException/SparkException put the plan there) keeps its continuation lines,
# joined with LF; it stops before the first line matching STACK_END (a stack frame: whitespace then
# "at "; "Caused by: "; "Suppressed: "; "... N more"; an empty or whitespace-only line) or LOG4J_PREFIX,
# and once the text exceeds STDERR_CAUSE_MAX characters. The text is cut to
# STDERR_CAUSE_MAX characters with STDERR_TRUNCATED appended, escaped by escape_text, and labelled
# STDERR_LABEL so that it is never mistaken for EMR FailureDetails. The leak guard checks the text
# before truncation (up to STDERR_CAUSE_MAX + STDERR_GUARD_MARGIN characters, so that a value cut at the
# bound is still seen whole) and the written text, decoded and escaped. When the cap is reached before
# a header, or stderr.gz cannot be decompressed, the cause is NO_CAUSE with a note saying so; a missing
# stderr.gz (or an arm or step ID that is not a step-log name) gives NO_CAUSE alone.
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
STEP_LOG_ID = re.compile(r"s-[A-Za-z0-9]{1,64}")  # used with fullmatch: no trailing newline accepted
STDERR_NOTE_NONE = "stderr.gz holds no exception line"
STDERR_NOTE_CAP = "stderr.gz holds no exception line in its first %d MiB (scan cap reached)" % (STDERR_SCAN_CAP >> 20)
STDERR_NOTE_BAD = "stderr.gz could not be decompressed"
STEP_ENDED = re.compile(r"^(hadoop|spark) step (\S+) ended (\S+)$")
# Fail-closed guard for quoted failure text: forms the importer's redaction never leaves behind. A hit
# means the import record was not redacted as expected, so derive refuses rather than emit it.
EMR_SERVICE_USERS = ("hadoop", "yarn", "hdfs", "mapred", "spark", "hive", "livy", "zeppelin", "emr-notebook",
                     "ec2-user", "ssm-user", "root")
LEAK_FORMS = [
    ("bucket reference", re.compile(r"s3[an]?://(?!<redacted:bucket-[0-9]+>)", re.I)),
    ("bucket ARN", re.compile(r"arn:aws[a-z-]*:s3:::(?!<redacted:bucket-[0-9]+>)", re.I)),
    # The importer's path-style and virtual-host forms (import-pipeline-evidence.sh BUCKET_REFS); a
    # placeholder never matches: path-style requires a bucket-name character after the host, and a
    # virtual-host name must end directly before ".s3", which '>' of a placeholder cannot.
    ("path-style bucket", re.compile(r"(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/"
                                     r"(?!<redacted:bucket-[0-9]+>)[a-z0-9]", re.I)),
    ("virtual-host bucket", re.compile(r"(?<![A-Za-z0-9.-])[a-z0-9][a-z0-9.-]{0,62}\.s3[.-](?:[a-z0-9-]+\.)*"
                                       r"amazonaws\.com", re.I)),
    ("account-context number", re.compile(r"(?:arn:aws[a-z-]*:[a-z0-9-]*:[a-z0-9-]*:|account|owner)[^0-9\n]{0,40}"
                                          r"(?<![0-9])[0-9]{12}(?![0-9])", re.I)),
    ("home path", re.compile(r"[\\/]Users[\\/]+(?!<redacted:)(?!(?:Shared|Public|Default)(?:[\\/\s'\"]|$))", re.I)),
    ("home path", re.compile(r"[\\/]home[\\/]+(?!(?:%s)(?:[\\/\s'\"]|$))(?!<redacted:)[A-Za-z0-9._-]"
                             % "|".join(re.escape(u) for u in EMR_SERVICE_USERS))),
]


def escape_text(s):
    """Deterministic single-line form: backslash, tab, CR, LF escaped as \\\\ \\t \\r \\n; every other
    category Cc character (U+0000-U+001F, U+007F-U+009F; fixed ranges, independent of the Unicode
    database version) as \\xNN; U+2028 and U+2029 as \\uNNNN. The result has no character on which
    str.splitlines() or a TSV reader splits."""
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
    """escape_text for a recorded value; None stays None (written as 'absent')."""
    return None if v is None else escape_text(v if isinstance(v, str) else str(v))


def leak_guard(text, where):
    """Refuses (exit 2, the value not printed) when text, decoded or escaped, holds a form the importer's
    redaction would not have left. Both forms are checked: a line break between a key and a number is a
    barrier only in the decoded form."""
    for kind, pat in LEAK_FORMS:
        if pat.search(text) or pat.search(escape_text(text)):
            refuse("%s holds an unredacted %s; derived data is built only from redacted raw data (WO-15-EA-M2), "
                   "so it is not quoted" % (where, kind))


def stderr_exception(raw, step):
    """(text, None) for the first exception header (with its message continuation lines) in the step's
    own raw/<arm>/step-logs/<stepId>/stderr.gz, already truncated and escaped, or (None, note): note is
    None when there is no stderr.gz to read, otherwise one of the STDERR_NOTE_* texts."""
    arm, sid = str(step.get("arm")), str(step.get("id"))
    if arm not in ("hadoop", "spark") or not STEP_LOG_ID.fullmatch(sid):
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
        lines = lines[:-1]  # the last line may be cut by the cap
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
    """(source, text) for one import-record step: ('emr', the recorded EMR FailureDetails escaped to one
    line) when the import stored any of Reason, Message, LogFile; otherwise, for a step that is not
    COMPLETED, ('stderr', the first exception line of its stderr.gz); otherwise (None, note), note None
    or a STDERR_NOTE_* text. Refuses (exit 2) when quoted text holds a form the importer's redaction
    would not have left."""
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
    """steps.tsv failure cell for a step that is not COMPLETED."""
    src, text = cause
    if src == "emr":
        return text
    if src == "stderr":
        return "%s: %s" % (STDERR_LABEL, text)
    return None


def cause_phrase(cause):
    """results.md wording for a failed step's cause, naming its source."""
    src, text = cause
    if src == "emr":
        return "recorded cause: %s" % text
    if src == "stderr":
        return "EMR recorded no FailureDetails; %s: %s" % (STDERR_LABEL, text)
    return NO_CAUSE + ("; %s" % text if text else "")


def run_limitations(rec, raw, hs, ss):
    out = []
    checks = {c.get("name"): c for c in (rec.get("checks") or [])}
    if os.path.isdir(os.path.join(raw, "spark")):
        pairing = checks.get("spark.input-pairing")
        if pairing and pairing.get("passed") is True and NEW_LINEAGE_TOKEN in str(pairing.get("detail")):
            out += NEW_LINEAGE_LIMITATIONS
        else:
            rv = kv_file(os.path.join(raw, "spark", "run-config.resolved.txt"))
            names = ["SPARK_LOCAL_HADOOP_EXPORT", "SPARK_LOCAL_ER_DECISIONS", "SPARK_PATH_BENCHMARKS"]
            used = "; ".join("%s=%s" % (k, rv.get(k) or "absent") for k in names)
            state = "failed" if pairing else "is absent"
            out.append("This run's Spark arm did not use the pinned lineage (check spark.input-pairing %s); its "
                       "resolved inputs were: %s. Statements about the pinned lineage (e7ca4a95 export, er-v2 "
                       "decisions c777d56a, remapped benchmarks) do not apply to it." % (state, used))
            if OLD_EXPORT_TOKEN in (rv.get("SPARK_LOCAL_HADOOP_EXPORT") or ""):
                out.append("This Spark attempt read the pre-Phase 9 J09 export of Hadoop run 77cece8b (no "
                           "author-affiliations table), the cause of the failed first Spark arm attempt; it is "
                           "preserved in the evidence root and imported as its own failed run.")
    # Commit rule (WO-15-EA-M4-R2): quote what the import computed with git at import time (its check
    # detail), never a constant, so the text is exact for whatever code.commitSha the manifest names.
    for arm, summ in (("hadoop", hs), ("spark", ss)):
        commit = checks.get("%s.commit" % arm)
        if commit is None or commit.get("passed") is True:
            continue
        m = COMMIT_DETAIL.search(str(commit.get("detail")))
        sha = (m.group(1) if m else summ.get("gitSha")) or "unknown"
        paths = m.group(3) if m else "not recorded by the import"
        out.append("The %s arm ran at git %s, which differs from code.commitSha outside the allowed paths (%s); "
                   "check %s.commit is recorded as failed and the data is kept." % (
                       arm.capitalize(), sha[:12], paths, arm))
    return out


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
    red = load_json(os.path.join(raw, "redaction-record.json"))
    if (not isinstance(red, dict) or red.get("schemaVersion") != REDACTION_SCHEMA or red.get("runId") != run_id
            or not isinstance(red.get("files"), list) or not isinstance(red.get("resolvedConfig"), list)):
        refuse("raw/redaction-record.json missing, unreadable, or for another run ID; derived data is built only "
               "from redacted raw data (WO-15-EA-M2)")
    red_files = [f for f in red["files"] if isinstance(f, dict)]
    redaction = {
        "filesRedacted": len(red_files),
        "filesScanned": red.get("filesScanned"),
        "placeholderKinds": sorted(str(k) for k in (red.get("placeholderKinds") or [])),
        "redactedFiles": sorted(str(f.get("path")) for f in red_files),
        "resolvedConfigOriginalMatches": sorted(str(r.get("arm")) for r in red["resolvedConfig"]
                                                if isinstance(r, dict) and r.get("originalMatchesResolvedConfigSha256") is True),
        "resolvedConfigRedactedDiffers": sorted(str(r.get("arm")) for r in red["resolvedConfig"]
                                                if isinstance(r, dict) and r.get("redactedMatchesResolvedConfigSha256") is False),
    }

    # ---- steps
    steps = [s for s in (rec.get("steps") or []) if isinstance(s, dict)]
    # failure column: empty for a COMPLETED step; for any other state the recorded cause, or 'absent'.
    causes = {}
    for s in steps:
        if s.get("state") != "COMPLETED":
            causes[(str(s.get("arm")), str(s.get("id")))] = failure_cause(s, raw)
    step_rows = [(s.get("arm"), s.get("id"), escape_opt(s.get("name")), s.get("state"), s.get("startUtc"),
                  s.get("endUtc"), s.get("durationSeconds"),
                  "" if s.get("state") == "COMPLETED" else cause_cell(causes[(str(s.get("arm")), str(s.get("id")))]))
                 for s in steps]
    step_rows.sort(key=lambda r: (str(r[0]), str(r[4]), str(r[1])))
    failed_step_limitations = []
    for r in step_rows:
        if r[3] != "FAILED":
            continue
        failed_step_limitations.append(
            "The %s arm failed: EMR step %s (%s) ended FAILED; %s." % (
                str(r[0]).capitalize(), r[1], fmt(r[2]), cause_phrase(causes[(str(r[0]), str(r[1]))])))

    # ---- hadoop counters
    hadoop_rows, j01_rows, hadoop_reports = [], [], {}
    slices = expected_slices(raw)
    if slices is None:
        limitations.append("raw/expected-inputs.tsv missing; J01 inputs are matched by the local prefixes= suffix only")
        slices = [("dblp-xml-slices/*/" + k, "absent", k, n) for k, n in sorted(SLICE_RECORDS.items())]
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
            # One row per expected slice (pass, FAIL, or absent), then any input matching no slice.
            seen, extra = {}, []
            for inp in d.get("inputs") or []:
                if not isinstance(inp, dict):
                    continue
                path = str(inp.get("path", ""))
                s = j01_match(path, slices)
                if s is None:
                    extra.append([j01_label(path), None, num(inp.get("inputRecords")), None, "unexpected"])
                elif s[0] not in seen:
                    seen[s[0]] = num(inp.get("inputRecords"))
            for path, sha, _suffix, n in slices:
                got = seen.get(path)
                j01_rows.append([path, sha, got, n,
                                 "absent" if got is None else ("pass" if got == n else "FAIL")])
            j01_rows += sorted(extra, key=lambda r: str(r[0]))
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
    emr_cw = [r for r in cw_rows if "JobFlowId=" in str(r[0]) and isinstance(r[1], int) and r[1] > 0]
    if not cw_rows:
        limitations.append("no CloudWatch datapoints in raw/metrics/; EMR metrics are exported only by archive-evidence.sh "
                           "--gather with --metrics-cluster-id <cluster ID> and a metric window, and list-metrics returns "
                           "only metrics with data in the last two weeks")
    elif not emr_cw:
        limitations.append("raw/metrics/ holds no AWS/ElasticMapReduce datapoint with a JobFlowId dimension; emrClusterMetrics "
                           "is absent (gather with --metrics-cluster-id <cluster ID>)")
    else:
        limitations.append("CloudWatch EMR metrics are cluster-wide aggregates at the export period over the metric window, "
                           "not per step and not per arm")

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
                   "clusterId": hs.get("clusterId"), "resolvedConfigSha256": hs.get("resolvedConfigSha256"),
                   "jobs": len(hadoop_rows),
                   **{k: total(hadoop_rows, hi[k]) for k in JOB_COUNTERS + TASK_COUNTERS}},
        "spark": {"stepState": ss.get("pipelineStepState"), "stepWallSecondsSum": wall["spark"],
                  "instances": ss.get("instances"), "costEstimateUsd": ss.get("costEstimateUsd"),
                  "clusterId": ss.get("clusterId"), "resolvedConfigSha256": ss.get("resolvedConfigSha256"),
                  "hadoopExportTree": ss.get("hadoopExportTree"), "erDecisionsTree": ss.get("erDecisionsTree"),
                  "pathBenchmarksTree": ss.get("pathBenchmarksTree"),
                  "runId": ss.get("runId"), "groups": len(spark_rows),
                  **{k: total(spark_rows, si[k]) for k in SPARK_FIELDS}},
        "estimatedCostUsdSum": rec.get("estimatedCostUsdSum"),
        "costBoundUsd": (rec.get("limitsApplied") or {}).get("costBoundUsd"),
        "checksPassed": sum(1 for c in checks if c.get("passed") is True), "checksFailed": sum(1 for c in checks if c.get("passed") is not True),
        "failures": len(failures),
        "j01InputParity": [r[4] for r in j01_rows],
        "referenceParity": {"equal": sum(1 for r in parity_rows if r[4] == "equal"),
                            "different": sum(1 for r in parity_rows if r[4] == "different")},
        "limitations": sorted(set(limitations)),
        "redaction": redaction,
    }
    limitations_fixed = [
        "Cost is the run script's estimate (hourly estimate x (MAX_WALL_MINUTES + idle timeout) / 60), not billed cost; "
        "billed cost needs Cost Explorer after the billing delay, and cluster time before the first step is not included.",
        "One run at one capacity on one bounded corpus: a baseline, not a scaling curve; no variance estimate from n=1.",
        "Step durations include YARN scheduling and S3 I/O on a shared cluster; EMR managed scaling may change node count "
        "between or during steps, and the recorded instance count is the CLUSTER-VERIFY value before submission.",
        "The J01 input-record comparison (inputs-j01.tsv) applies to the Hadoop arm only.",
        "raw/ holds redacted copies (WO-15-EA-M2): the account ID, bucket names, local runs and evidence roots, home "
        "user name, and AWS profile name are replaced by <redacted:...> placeholders before sealing, and "
        "raw/redaction-record.json gives each changed file's original and redacted sha256. The redacted "
        "run-config.resolved.txt no longer hashes to resolvedConfigSha256; the import's resolved-sha256 check ran "
        "against the original file in the evidence root, which stays outside the repository.",
    ] + failed_step_limitations + run_limitations(rec, raw, hs, ss)

    # ---- write (replace derived/<runId> as a whole)
    derived_root = os.path.join(exp_root, "derived")
    os.makedirs(derived_root, exist_ok=True)
    tmp = tempfile.mkdtemp(prefix=".tmp-", dir=derived_root)
    try:
        os.makedirs(os.path.join(tmp, "plots"))
        write_tsv(os.path.join(tmp, "steps.tsv"), ["arm", "stepId", "name", "state", "startUtc", "endUtc", "durationSeconds", "failure"], step_rows)
        write_tsv(os.path.join(tmp, "hadoop-jobs.tsv"), ["job", "hadoopJobId", "reducersConfigured"] + JOB_COUNTERS + TASK_COUNTERS, hadoop_rows)
        write_tsv(os.path.join(tmp, "spark-groups.tsv"), ["jobGroup"] + SPARK_FIELDS, spark_rows)
        write_tsv(os.path.join(tmp, "inputs-j01.tsv"), ["slice", "sha256", "inputRecords", "datasetManifestRecordsKept", "result"], j01_rows)
        write_tsv(os.path.join(tmp, "reference-parity.tsv"), ["job", "counter", "phase04Local", "emr", "result"], parity_rows)
        write_tsv(os.path.join(tmp, "checks.tsv"), ["name", "passed", "detail"],
                  sorted([c.get("name"), c.get("passed"), escape_opt(c.get("detail"))] for c in checks))
        write_tsv(os.path.join(tmp, "failures.tsv"), ["at", "step", "message"],
                  [[f.get("at"), f.get("step"), escape_opt(f.get("message"))] for f in failures])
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
        for k in sorted(redaction):
            v = redaction[k]
            lines.append("| redaction.%s | %s |" % (k, ", ".join(v) if isinstance(v, list) else fmt(v)))
        lines += ["", "## Failures", ""]
        def failure_line(f):
            line = "- %s %s: %s" % (f.get("at"), f.get("step"), escape_opt(f.get("message")))
            m = STEP_ENDED.match(str(f.get("message"))) if f.get("step") == "STEPS" else None
            if m and (m.group(1), m.group(2)) in causes:
                line += " (%s)" % cause_phrase(causes[(m.group(1), m.group(2))])
            return line
        lines += [failure_line(f) for f in failures] or ["- none recorded"]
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
