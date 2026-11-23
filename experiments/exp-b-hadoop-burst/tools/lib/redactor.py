#!/usr/bin/env python3
"""redactor.py - Experiment B (exp-b-hadoop-burst) evidence redactor, leak scan, capacity layout
check, and B-specific evidence checks. Owner: experiment-engineer (experiments/**). AWS-FREE, Python 3.8+
standard library only. Called by tools/import-pipeline-evidence.sh (which copies this file into its
private staging directory and records its sha256) and, for the generic address rules only, by
tools/test-tools.sh.

The account, bucket, local path, home user, and profile rules are copied from the redactor embedded in
experiments/exp-a-pipeline-baseline/tools/import-pipeline-evidence.sh (WO-15-EA-M2..M4), unchanged
except for the arms (B has a Hadoop arm and a metrics export, no Spark arm). WO-15-EB-5 adds:

ADDRESS REDACTION (IP addresses and EC2 DNS names)
  Discovered values, from the ORIGINAL evidence:
    - every non-empty PublicIpAddress, PrivateIpAddress (kind ip) and PublicDnsName, PrivateDnsName
      (kind dns) of every capacity/list-instances.<stem>.page-NNN.json page;
    - every strict IPv4 dotted quad (IPV4: four octets 0..255 without leading zeros, not touching a
      digit, a letter, or a '.', except right after any URL escape %XX or a JSON escape \\t \\n \\r \\b
      \\f \\uXXXX (WO-15-EB-6; a lone % never blocks, WO-15-EB-7); not followed by a digit or by
      '.<digit>'), so version strings such as 2.39.6, 7.0.0, emr-7.0.0, 1.8.0.392, v1.2.3.4 and
      1.2.3.4.5 are not addresses (HOST and IPDASH below use the same escape boundaries);
    - every EC2 host name (HOST: one to eight labels before ec2.internal, compute.internal,
      compute.amazonaws.com or compute-<n>.amazonaws.com, any case), and every bare ip-a-b-c-d or
      ec2-a-b-c-d host label with valid octets (IPDASH, kind dns),
    in any copied file, gzip members decompressed.
  Numbering: <redacted:ip-N> and <redacted:dns-N>, N by first appearance (file byte order within a
    file, files in sorted relative path order hadoop/... then metrics/...); the same value gives the
    same placeholder everywhere (dns names compared case-insensitively).
  Rewriting: dns values first, then ip values, longest first, each value at a boundary (ip: not
    touching a digit; dns: not touching a letter, digit or '-'), before the account, bucket, path,
    home, and profile rules of A. Ec2InstanceId, Id, InstanceGroupId, Market, InstanceType, Status
    (State, StateChangeReason Code, Timeline) and EbsVolumes are never rewritten; an address inside
    StateChangeReason.Message is (it is copied text).
  Fail closed (refuse before raw/ is written): a list-instances page that is not JSON with an
    Instances list, a page key that names an address other than the four fields (for example
    Ipv6Address, MacAddress, HostName), and, after redaction and again over the whole staged raw/
    before sealing, in every file content and file name: a strict IPv4 (ipv4-address), an EC2 host
    name (ec2-host-name), an ip-/ec2- host label (ec2-ip-host), a discovered ip value not touching a
    digit, the dashed a-b-c-d form of a discovered list-instances ip, and a discovered dns value
    anywhere (any case). WO-15-EB-6 adds, fail closed only: a RELAXED RFC 1918 dotted quad (10/8,
    172.16/12, 192.168/16, one to three digits per part, touching anything but a digit:
    private-ipv4-relaxed), every address pattern again on the content and names URL-decoded once and
    twice (<kind>-url-decoded), and every DIRECTORY name (empty directories included).

MODES
  redact  --raw <staged raw> --run-id <id> [--arm hadoop|metrics <original dir>]... [--vocab <file>]...
          [--findings <file>] --record <file>
  scan    --raw <staged raw> [--arm ...]... [--vocab <file>]... [--findings <file>]
  layout  --capacity <original capacity dir> [--findings <file>]
          refuses a file name the runner does not write (unknown file), a subdirectory, and a
          list-instances page sequence that is not 001..N as its pages.txt says (missing or extra page),
          or, without pages.txt, not contiguous from 001; more than 4 pages; a malformed pages.txt
  checks  --raw <staged raw> --out <file> --a-outputs <file or ''> --reducers N --max-instances N
          --instance-type T --policy MIN,MAX,MAXOD,MAXCORE [--snapshot-seconds N --post-run-seconds N
          --max-snapshots N]
          writes the B-specific checks (one JSON object per line) and a final {"capacity": {...}} line
  generic          stdin -> stdout with the generic address rules only (TEST ONLY: no evidence read)
Values are never printed; findings name a kind, an arm, a fixed category, a file ordinal, a line.
Exit 0 clean; 3 leak, refused value, unverifiable file, or refused layout (fail closed); 2 usage or
internal error.
"""
import gzip
import hashlib
import json
import os
import re
import sys
import zlib

SCHEMA = "scholarchain-experiment-redaction-v1"
FINDINGS = None
# ------------------------------------------------------------------ A's rules (copied)
NAME = rb"[a-z0-9][a-z0-9.-]{0,62}"
BUCKET_REFS = (
    ("s3-uri", re.compile(rb"s3[an]?://(" + NAME + rb")")),
    ("s3-arn", re.compile(rb"arn:aws[a-z-]*:s3:::(" + NAME + rb")")),
    ("path-style", re.compile(rb"(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/(" + NAME + rb")")),
    ("virtual-host", re.compile(rb"(?<![A-Za-z0-9.-])(" + NAME + rb")\.s3[.-](?:[a-z0-9-]+\.)*amazonaws\.com")),
)
S3_VALUE = re.compile(r"^s3[an]?://([a-z0-9][a-z0-9.-]{0,62})(?:/|$)")
D12 = rb"(?<![0-9A-Za-z])[0-9]{12}(?![0-9A-Za-z])"
ACCT_WORD = rb"(?i:account|owner)"
ACCT_KEY = ACCT_WORD + rb"(?:[A-Za-z0-9_.-]|[ \t](?=[A-Za-z])){0,40}"
QUOTE = rb"(?:\\?[\"'])"
XML_ATTRS = rb"(?:[ \t\r\n][^<>]{0,200}?)?"
XML_OPEN = rb"<[A-Za-z0-9_.:-]{0,40}?" + ACCT_WORD + rb"[A-Za-z0-9_.-]{0,40}"
NV_TEXT = rb"[^\"'\\,{}\[\]<>\r\n]{0,40}?"
NV_NAME = (rb"(?<![A-Za-z0-9_])" + QUOTE + rb"?(?i:name|key)" + QUOTE + rb"?[ \t]*[:=][ \t]*" + QUOTE + rb"?"
           + NV_TEXT + ACCT_WORD + NV_TEXT + QUOTE + rb"?")
NV_VALUE = rb"(?<![A-Za-z0-9_])" + QUOTE + rb"?(?i:value|values)" + QUOTE + rb"?[ \t]*[:=][ \t]*\[?[ \t]*" + QUOTE + rb"?"
NV_SEP = rb"[ \t\r\n]*,[ \t\r\n]*"
ACCOUNT_CONTEXTS = (
    ("arn", re.compile(rb"arn:aws[a-z-]*:[^\s\"'<>,;()\[\]{}|\\]*?" + D12)),
    ("key", re.compile(ACCT_KEY + rb"[\"'\\ \t]*(?:=>|[=:])?[\"'\\ \t\[(]*" + D12)),
    ("xml-element", re.compile(XML_OPEN + XML_ATTRS + rb">[ \t\r\n]*(?:<[A-Za-z0-9_.:-]{1,60}" + XML_ATTRS + rb">[ \t\r\n]*)?" + D12)),
    ("xml-attribute", re.compile(XML_OPEN + rb"[ \t\r\n][^<>]{0,200}?" + D12)),
    ("name-value", re.compile(NV_NAME + NV_SEP + NV_VALUE + D12)),
    ("value-name", re.compile(NV_VALUE + D12 + QUOTE + rb"?" + NV_SEP + NV_NAME)),
    ("principal", re.compile(rb"\"AWS\"[ \t]*:[ \t]*\[?[ \t]*\"" + D12)),
    ("ecr-host", re.compile(D12 + rb"\.dkr\.ecr")),
    ("aws-host", re.compile(D12 + rb"[a-z0-9.-]*\.amazonaws\.com")),
    ("s3-uri", re.compile(rb"s3[an]?://[a-z0-9.-]*?" + D12)),
    ("path-style", re.compile(rb"\.amazonaws\.com(?:\.cn)?/[a-z0-9.-]*?" + D12)),
)
LOCAL_VALUE = re.compile(r"^(?:/|[A-Za-z]:[/\\])")
HOME_USER = re.compile(r"(?:^|[/\\])(?:Users|home)[/\\]+([^/\\]+)", re.I)
EVIDENCE_HOME = re.compile(rb"(?<![A-Za-z0-9])(?:Users|home)[/\\]+([A-Za-z0-9._-]{2,64})", re.I)
NOT_PERSONAL_USERS = {"hadoop", "yarn", "hdfs", "mapred", "spark", "hive", "livy", "zeppelin", "emr-notebook",
                      "ec2-user", "ssm-user", "root", "shared", "public", "default", "default user", "all users"}
ENV_SOURCE = re.compile(r"^(?:argument|SCHOLARCHAIN_[A-Z0-9_]+|AWS_PROFILE)$")
NAME_OK = re.compile(r"^[^/\\:*?\"<>|\x00-\x1f]{2,64}$")
PROFILE_CTX = rb"(?i:(?<![A-Za-z0-9_])(?:aws_(?:default_)?profile|--profile|profile)(?:[\"']?[ \t]*[=:][ \t]*[\"']?|[ \t]+)|\[profile[ \t]+)"
LOCAL_RANK = {"local-runs-root": 0, "local-evidence-root": 1, "local-path": 2}
ARMS = ("hadoop", "metrics")
FIXED_NAMES = {"run-summary.txt", "run-config.conf", "run-config.env.txt", "run-config.resolved.txt",
               "input-manifest.txt", "steps.json", "step-ids.txt", "manifest.json",
               "expected-inputs.tsv", "import-record.json", "redaction-record.json", "SHA256SUMS"}

# ------------------------------------------------------------------ WO-15-EB-5 address rules
OCT = rb"(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
# WO-15-EB-6 boundaries. An address may start right after an escape: any URL escape %XX (so %2F, %3A,
# %3D, %2C, %20, %22, and the %25XX of double encoding) or a JSON/C escape \t \n \r \b \f \uXXXX (the
# letter of the escape is not a letter of the text). WO-15-EB-7: a '%' alone never blocks a match (so
# "%ip-10-0-9-9...compute.internal" and "%54.10.20.99" are found: when in doubt, more is redacted). A
# match that starts at the hex digits of a %XX (or %25XX) escape that decodes to a URL separator is
# moved past the escape by escape_start() when the rest is itself a full match, so in
# %2Fip-10-0-1-10.ec2.internal the host starts at 'ip', not at '2F', and gets the plain host's placeholder.
AFTER_ESC = rb"(?<=%25[0-9A-Fa-f]{2})|(?<=%[0-9A-Fa-f]{2})|(?<=\\[tnrbf])|(?<=\\u[0-9A-Fa-f]{4})"
IPV4 = re.compile(rb"(?:" + AFTER_ESC + rb"|(?<![0-9A-Za-z.]))" + OCT
                  + rb"(?:\." + OCT + rb"){3}(?![0-9])(?!\.[0-9])")
HOST = re.compile(rb"(?:" + AFTER_ESC + rb"|(?<![A-Za-z0-9.-]))(?:[A-Za-z0-9-]{1,63}\.){1,8}"
                  rb"(?i:ec2\.internal|compute\.internal|compute(?:-[0-9]{1,2})?\.amazonaws\.com(?:\.cn)?)(?![A-Za-z0-9-])")
IPDASH = re.compile(rb"(?:" + AFTER_ESC + rb"|(?<![A-Za-z0-9-]))(?i:ip|ec2)-" + OCT + rb"(?:-" + OCT + rb"){3}(?![0-9])")
ADDRESS_PATTERNS = (("ipv4-address", IPV4), ("ec2-host-name", HOST), ("ec2-ip-host", IPDASH))
# WO-15-EB-6 fail-closed RELAXED scan (never used to rewrite): an RFC 1918 dotted quad (10/8, 172.16/12,
# 192.168/16) with one to three digits per part, touching anything but a digit (a letter, '.', an escape
# letter), also after URL-decoding the text once and twice. A hit left after redaction refuses.
RFC1918 = re.compile(rb"(?<![0-9])(?:10(?:\.[0-9]{1,3}){3}|172\.(?:1[6-9]|2[0-9]|3[01])(?:\.[0-9]{1,3}){2}"
                     rb"|192\.168(?:\.[0-9]{1,3}){2})(?![0-9])")
RELAXED_PATTERNS = (("private-ipv4-relaxed", RFC1918),)
URL_ESC = re.compile(rb"%([0-9A-Fa-f]{2})")


def url_decoded(data):
    """The text URL-decoded once and twice (only when it holds an escape)."""
    out, cur = [], data
    for _ in range(2):
        if b"%" not in cur:
            break
        cur = URL_ESC.sub(lambda m: bytes([int(m.group(1), 16)]), cur)
        out.append(cur)
    return out
ADDR_FIELDS = {"PublicIpAddress": "ip", "PrivateIpAddress": "ip", "PublicDnsName": "dns", "PrivateDnsName": "dns"}
KEPT_FIELDS = ["Ec2InstanceId", "EbsVolumes", "Id", "InstanceGroupId", "InstanceType", "Market", "Status"]
PAGE_REL = re.compile(r"^capacity/list-instances\.(steps-end|post-run)\.page-([0-9]{3})\.json$")


def address_key(k):
    """True when a JSON key names an address or host (other than the four known fields it is refused)."""
    s = k.lower()
    return ("ipaddress" in s or "ipv4" in s or "ipv6" in s or "dns" in s or "hostname" in s or s == "ip"
            or s.endswith("address") or s.endswith("addresses") or s == "host")


def finding(kind, arm=None, cat=None, ordinal=None, line=None, gz=False, where="content"):
    return {"kind": kind, "arm": arm, "category": cat, "fileOrdinal": ordinal, "line": line, "gzip": gz, "where": where}


LAYOUT_MESSAGES = {
    "capacity-unknown-file": "the runner writes no file with this name; the capacity record is refused (name not shown)",
    "capacity-subdirectory": "a subdirectory; the runner writes none; refused (name not shown)",
    "capacity-page-missing": "a list-instances page named by pages.txt is missing; the page sequence is incomplete",
    "capacity-page-extra": "a list-instances page beyond the count in pages.txt; the page sequence is inconsistent",
    "capacity-page-gap": "list-instances pages are not contiguous from page-001 (no pages.txt); a page is missing",
    "capacity-too-many-pages": "more than 4 list-instances pages (the runner bound); refused",
    "capacity-pages-index-malformed": "pages.txt is not 'pages=N, instances=M, complete=1' (N 1..4)",
    "unverifiable-capacity-page": "a list-instances page is not JSON with an Instances list, so its address fields cannot be found",
    "unknown-address-field": "a list-instances page has an address or host field other than PublicIpAddress, PrivateIpAddress, PublicDnsName, PrivateDnsName",
}


def message(f):
    loc = "%s/%s (file %d)" % (f["arm"], f["category"], f["fileOrdinal"]) if f["arm"] else (f["category"] or "redactor")
    k = f["kind"]
    if f["where"] == "file-name":
        return "LEAK %s: the file name holds a %s" % (loc, k)
    if f["where"] == "directory-name":
        return "LEAK %s: the directory name holds a %s" % (loc, k)
    if k in LAYOUT_MESSAGES:
        return "REFUSED %s: %s" % (loc, LAYOUT_MESSAGES[k])
    if k == "bucket-name-too-short":
        return "REFUSED %s: a bucket name shorter than 3 characters cannot be redacted safely" % loc
    if k == "bucket-name-too-long":
        return "REFUSED %s: a bucket reference longer than 63 characters is not a bucket name" % loc
    if k == "bucket-name-in-vocabulary":
        return ("REFUSED %s: a bucket name equals a word of the manifest, schema, or tool vocabulary, so it "
                "cannot be told apart from ordinary text" % loc)
    if k == "unverifiable-gzip":
        return "LEAK-UNVERIFIABLE %s: gzip content cannot be decompressed, so it cannot be redacted or scanned" % loc
    if k == "staged-copy-differs":
        return "ERROR %s: the staged copy differs from the evidence-root file" % loc
    if k == "gzip-roundtrip":
        return "ERROR %s: recompressed gzip does not round-trip" % loc
    if k.startswith("internal-error") or k.startswith("usage"):
        return "redactor: %s" % k
    extra = ""
    if k == "account-id":
        extra = " (anywhere, including a bare JSON number or a decimal, which are never rewritten)"
    elif k.startswith("account-context-"):
        extra = " (a 12-digit number where an account ID can appear)"
    elif (k.replace("-url-decoded", "") in ("ipv4-address", "ec2-host-name", "ec2-ip-host", "private-ipv4-relaxed")
          or re.match(r"^(ip|dns)-[0-9]+$", k)):
        extra = " (an IP address or EC2 host name)"
    return "LEAK %s: %s remains at line %s%s%s" % (loc, k, f["line"], " (gzip content)" if f["gzip"] else "", extra)


def fail(code, found):
    if FINDINGS:
        with open(FINDINGS, "a", encoding="utf-8", newline="\n") as fh:
            for f in found:
                fh.write(json.dumps(f, sort_keys=True) + "\n")
    lines = [message(f) for f in found]
    for line in lines[:50]:
        sys.stderr.write(line + "\n")
    if len(lines) > 50:
        sys.stderr.write("... and %d more\n" % (len(lines) - 50))
    sys.exit(code)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def read(p):
    with open(p, "rb") as f:
        return f.read()


def walk(root):
    out = []
    for r, ds, fs in os.walk(root):
        ds.sort()
        for n in fs:
            p = os.path.join(r, n)
            out.append((os.path.relpath(p, root).replace(os.sep, "/"), p))
    return sorted(out)


CAP_CATEGORIES = {"capacity-config.txt": "capacity-config", "managed-scaling-policy.submission.json": "capacity-policy",
                  "instance-groups.tsv": "capacity-groups", "errors.txt": "capacity-errors"}


def category(arm, rel):
    """A fixed, non-identifying name for a file: never a name taken from the evidence."""
    parts = rel.split("/")
    if len(parts) == 1 and parts[0] in FIXED_NAMES:
        return parts[0]
    if arm == "metrics":
        return "metrics-data" if ".data-" in parts[-1] and parts[-1].endswith(".json") else "metrics-file"
    if arm == "record":
        return "top-level-file"
    if parts[0] == "capacity":
        if len(parts) == 2 and parts[1] in CAP_CATEGORIES:
            return CAP_CATEGORIES[parts[1]]
        if len(parts) == 2 and parts[1].endswith(".pages.txt"):
            return "capacity-pages-index"
        if PAGE_REL.match(rel):
            return "capacity-page"
        return "capacity-file"
    if parts[0] == "steps" and len(parts) == 2 and parts[1].endswith(".json"):
        return "step-record"
    if parts[0] == "step-logs":
        return "step-log"
    if parts[0] == "reports":
        return {"counters.json": "counters-report", "summary.json": "summary-report",
                "export-manifest.json": "export-manifest"}.get(parts[-1], "report")
    return "other-file"


def decoded(b):
    if b[:2] == b"\x1f\x8b":
        try:
            return gzip.decompress(b), "gzip"
        except (OSError, EOFError, zlib.error):
            return None, "gzip"
    return b, "bytes"


def lines_of(p):
    return read(p).decode("utf-8", "replace").splitlines() if os.path.isfile(p) else []


def path_forms(p):
    base = {p}
    m = (re.match(r"^/mnt/([A-Za-z])(/.*)?$", p) or re.match(r"^/([A-Za-z])(/.*)?$", p)
         or re.match(r"^([A-Za-z]):([/\\].*)?$", p))
    if m:
        rest = (m.group(2) or "").replace("\\", "/")
        for d in {m.group(1).lower(), m.group(1).upper()}:
            base |= {"/" + d + rest, "/mnt/" + d + rest, d + ":" + rest, d + ":" + rest.replace("/", "\\")}
    forms = set(base)
    for f in base:
        forms.add(f.replace("\\", "\\\\"))
        forms.add(f.replace("/", "\\/"))
    return {f for f in forms if len(f) >= 4}


def bucket_names(data):
    for _name, rx in BUCKET_REFS:
        for m in rx.finditer(data or b""):
            n = m.group(1).rstrip(b".-")
            if n:
                yield n.decode("ascii")


def arm_files(arms):
    """[(arm, rel within arm, path)] of the original arms, in sorted 'arm/rel' order."""
    out = []
    for arm in ARMS:
        if arms.get(arm):
            out += [(arm, rel, p) for rel, p in walk(arms[arm])]
    return sorted(out, key=lambda x: x[0] + "/" + x[1])


def page_fields(arms):
    """({value: kind} of the four list-instances fields, findings) from the ORIGINAL pages."""
    values, bad, n = {}, [], 0
    d = arms.get("hadoop")
    if not d:
        return values, bad, n
    for ordinal, (rel, p) in enumerate(walk(d), 1):
        if not PAGE_REL.match(rel):
            continue
        try:
            doc = json.loads(read(p).decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            doc = None
        if not isinstance(doc, dict) or not isinstance(doc.get("Instances"), list):
            bad.append(finding("unverifiable-capacity-page", "hadoop", "capacity-page", ordinal))
            continue

        def visit(o):
            if isinstance(o, dict):
                for k, v in o.items():
                    if k in ADDR_FIELDS:
                        if isinstance(v, str) and v:
                            values.setdefault(v, ADDR_FIELDS[k])
                        elif v not in (None, ""):
                            bad.append(finding("unknown-address-field", "hadoop", "capacity-page", ordinal))
                    elif address_key(k):
                        bad.append(finding("unknown-address-field", "hadoop", "capacity-page", ordinal))
                    else:
                        visit(v)
            elif isinstance(o, list):
                for x in o:
                    visit(x)
        visit(doc)
        n += 1
    return values, bad, n


def ip_literal(v):
    return re.compile(rb"(?:" + AFTER_ESC + rb"|(?<![0-9]))" + re.escape(v.encode("utf-8")) + rb"(?![0-9])")


def dns_literal(v):
    return re.compile(rb"(?:" + AFTER_ESC + rb"|(?<![A-Za-z0-9-]))" + re.escape(v.encode("utf-8")) + rb"(?![A-Za-z0-9-])", re.I)


HEX2 = re.compile(rb"[0-9A-Fa-f]{2}")


def url_separator(xx):
    """True when the escape %xx decodes to an ASCII character that cannot be part of an address or host."""
    c = int(xx, 16)
    return c < 0x80 and not (chr(c).isalnum() or chr(c) in ".-")


def escape_start(data, s, e, rx):
    """A match that starts at the two hex digits of a %XX escape (after '%') or of the XX of %25XX (double
    encoding), where the escape decodes to a URL separator and the text after it is itself a full match,
    starts after the escape (repeated), so the same address gets the same placeholder however it was
    encoded (WO-15-EB-6, WO-15-EB-7). Any other match is kept whole: more is redacted, never less."""
    while s + 2 < e and HEX2.fullmatch(data, s, s + 2) and url_separator(data[s:s + 2]):
        if not ((s >= 1 and data[s - 1:s] == b"%") or (s >= 3 and data[s - 3:s] == b"%25")):
            break
        if not rx.fullmatch(data, s + 2, e):
            break
        s += 2
    return s


def address_matches(data, lits):
    """Non-overlapping address matches [(start, end, how)] in byte order: the field literals and the
    generic patterns, the leftmost (then longest) match first."""
    ms = []
    for rx in lits:
        ms += [(m.start(), m.end(), "literal") for m in rx.finditer(data)]
    for how, rx in ADDRESS_PATTERNS:
        ms += [(escape_start(data, m.start(), m.end(), rx), m.end(), how) for m in rx.finditer(data)]
    ms.sort(key=lambda x: (x[0], -(x[1] - x[0])))
    out, end = [], -1
    for s, e, how in ms:
        if s >= end:
            out.append((s, e, how))
            end = e
    return out


def discover_addresses(arms):
    """{"ip": {value: N}, "dns": {lowercase value: N}, "fieldIps": [...], "fieldValues": n, "pages": n}
    numbered by first appearance in sorted file order; findings for unusable pages."""
    fields, bad, pages = page_fields(arms)
    lits = [ip_literal(v) if k == "ip" else dns_literal(v) for v, k in sorted(fields.items(), key=lambda x: (-len(x[0]), x[0]))]
    ips, dns = {}, {}
    lower = {f.lower(): k for f, k in fields.items() if k == "dns"}
    for arm, rel, p in arm_files(arms):
        data, _enc = decoded(read(p))
        if data is None:
            continue
        for s, e, how in address_matches(data, lits):
            v = data[s:e].decode("utf-8", "replace")
            kind = fields.get(v) or lower.get(v.lower())
            if kind is None:
                kind = "ip" if how == "ipv4-address" else "dns"
            if kind == "ip":
                ips.setdefault(v, len(ips) + 1)
            else:
                dns.setdefault(v.lower(), len(dns) + 1)
    for v, k in sorted(fields.items()):  # a field value that appears nowhere else still gets its number
        if k == "ip":
            ips.setdefault(v, len(ips) + 1)
        else:
            dns.setdefault(v.lower(), len(dns) + 1)
    return {"ip": ips, "dns": dns, "fieldIps": sorted(v for v, k in fields.items() if k == "ip"),
            "fieldValues": len(fields), "pages": pages}, bad


def address_rules(addr):
    rules, checks = [], []
    for v, n in sorted(addr["dns"].items(), key=lambda x: (-len(x[0]), x[0])):
        rules.append((dns_literal(v), "dns-%d" % n, "all"))
        checks.append((re.compile(re.escape(v.encode("utf-8")), re.I), "dns-%d" % n))
    for v, n in sorted(addr["ip"].items(), key=lambda x: (-len(x[0]), x[0])):
        rules.append((ip_literal(v), "ip-%d" % n, "all"))
        checks.append((ip_literal(v), "ip-%d" % n))
    for v in addr["fieldIps"]:
        if re.match(r"^[0-9]{1,3}(\.[0-9]{1,3}){3}$", v):
            checks.append((ip_literal(v.replace(".", "-")), "ip-%d" % addr["ip"][v]))
    for kind, rx in ADDRESS_PATTERNS + RELAXED_PATTERNS:
        checks.append((rx, kind))
    return rules, checks


# ------------------------------------------------------------------ discovery of A's values (copied)
def discover(arms):
    accounts, resolved, local, users, profiles = [], [], {}, set(), set()

    def add(lst, v):
        if v and v not in lst:
            lst.append(v)

    def add_local(v, kind):
        v = v.rstrip("/\\")
        if len(v) >= 4 and (v not in local or LOCAL_RANK[kind] < LOCAL_RANK[local[v]]):
            local[v] = kind

    def classify(key, source, value, refs):
        if not value or value.startswith("<"):
            return
        if key in ("EXPECTED_ACCOUNT_ID", "account"):
            add(accounts, value)
            return
        m = S3_VALUE.match(value)
        if m:
            add(resolved, m.group(1).rstrip(".-"))
            return
        if LOCAL_VALUE.match(value):
            name, suffix = refs.get(key, (source, ""))
            root = value[: len(value) - len(suffix)] if suffix and value.endswith(suffix) and len(value) > len(suffix) else value
            if name == "SCHOLARCHAIN_LOCAL_RUNS_ROOT":
                kind = "local-runs-root"
            elif key in ("EVIDENCE_ROOT", "evidenceRootUsed", "evidenceRoot") or name == "SCHOLARCHAIN_EVIDENCE_ROOT":
                kind = "local-evidence-root"
            else:
                kind = "local-path"
            add_local(root, kind)

    d = arms.get("hadoop")
    if d:
        refs = {}
        for line in lines_of(os.path.join(d, "run-config.conf")):
            if line.lstrip().startswith("#") or "=" not in line:
                continue
            k, v = (x.strip() for x in line.split("=", 1))
            if v.startswith("env:"):
                name, slash, suffix = v[4:].partition("/")
                refs[k] = (name, slash + suffix)
            elif k in ("AWS_PROFILE", "AWS_DEFAULT_PROFILE") and v:
                profiles.add(v)
        for line in lines_of(os.path.join(d, "run-config.env.txt")):
            if line.startswith("#") or "=" not in line:
                continue
            parts = line.split("=", 2)
            if len(parts) == 3 and ENV_SOURCE.match(parts[1]):
                key, source, value = parts
            else:
                (key, value), source = line.split("=", 1), ""
            if key not in ("AWS_PROFILE", "resolvedSha256"):
                classify(key, source, value, refs)
        for line in lines_of(os.path.join(d, "run-config.resolved.txt")):
            if "=" in line:
                key, value = line.split("=", 1)
                if key == "AWS_PROFILE":
                    profiles.add(value)
                else:
                    classify(key, "", value, refs)
        for line in lines_of(os.path.join(d, "run-summary.txt")):
            if "=" in line:
                key, value = line.split("=", 1)
                if key in ("account", "evidenceRoot") or S3_VALUE.match(value):
                    classify(key, "", value, refs)
    found = set()
    for _arm, _rel, p in arm_files(arms):
        data, _enc = decoded(read(p))
        found.update(bucket_names(data))
        for m in EVIDENCE_HOME.finditer(data or b""):
            u = m.group(1).decode("ascii")
            if u.lower() not in NOT_PERSONAL_USERS:
                users.add(u)
    buckets = resolved + sorted(found - set(resolved))
    for v in local:
        users.update(m.group(1) for m in HOME_USER.finditer(v))
    home = os.path.expanduser("~").rstrip("/\\")
    for v in (os.environ.get("USERNAME"), os.environ.get("USER"), os.path.basename(home) if home != "~" else ""):
        if v:
            users.add(v)
    for k in ("AWS_PROFILE", "AWS_DEFAULT_PROFILE"):
        if os.environ.get(k):
            profiles.add(os.environ[k])
    return {"accounts": accounts, "buckets": buckets, "nResolved": len(resolved), "local": local,
            "users": sorted(u for u in users if NAME_OK.match(u)),
            "profiles": sorted(p for p in profiles if p != "default" and not p.startswith("env:") and NAME_OK.match(p))}


def vocabulary(paths):
    words = set()
    for p in paths:
        if not os.path.isfile(p):
            continue
        for t in re.findall(rb"[A-Za-z0-9.-]+", read(p)):
            for w in [t.strip(b".-")] + re.split(rb"[.-]+", t):
                if w and w == w.lower():
                    words.add(w.decode("ascii"))
    return words


def refused_values(v, vocab):
    out = []
    for i, b in enumerate(v["buckets"], 1):
        kind = None
        if len(b) < 3:
            kind = "bucket-name-too-short"
        elif len(b) > 63:
            kind = "bucket-name-too-long"
        elif b in vocab:
            kind = "bucket-name-in-vocabulary"
        if kind:
            out.append(finding(kind, cat="discovery of bucket-%d" % i))
    return out


def bare_json_number(s, a, b):
    i = a - 1
    while i >= 0 and s[i:i + 1] in (b" ", b"\t", b"\r", b"\n"):
        i -= 1
    j = b
    while j < len(s) and s[j:j + 1] in (b" ", b"\t", b"\r", b"\n"):
        j += 1
    return i >= 0 and s[i:i + 1] in (b":", b"[", b",") and (j >= len(s) or s[j:j + 1] in (b",", b"]", b"}"))


def bucket_rx(e):
    end = rb"(?![a-z0-9-])(?!\.[a-z0-9])"
    return [
        re.compile(rb"(?:s3[an]?://|arn:aws[a-z-]*:s3:::|(?<![A-Za-z0-9.-])s3(?:[.-][a-z0-9-]+)*\.amazonaws\.com(?:\.cn)?/)(?P<v>" + e + rb")" + end),
        re.compile(rb"(?<![A-Za-z0-9.-])(?P<v>" + e + rb")(?=\.s3[.-](?:[a-z0-9-]+\.)*amazonaws\.com)"),
        re.compile(rb"(?i:\"bucket(?:[_-]?name)?\"[ \t]*:[ \t]*\")(?P<v>" + e + rb")(?=\")"),
        re.compile(rb"(?i:(?<![A-Za-z0-9_-])(?:--)?bucket(?:[_-]?name)?(?:=|[ \t]+))(?P<v>" + e + rb")" + end),
    ]


def build_rules(v, addr):
    """[(regex, kind, mode)] in application order (addresses first), and the checks [(regex, kind)]."""
    lit, checks = [], []
    for a in v["accounts"]:
        e = re.escape(a.encode("utf-8"))
        lit.append((len(a), re.compile(rb"(?<![0-9])(?<![0-9]\.)" + e + rb"(?![0-9])"), "account-id", "account"))
        checks.append((re.compile(e), "account-id"))
    for i, b in enumerate(v["buckets"], 1):
        e = re.escape(b.encode("ascii"))
        for rx in bucket_rx(e):
            lit.append((len(b), rx, "bucket-%d" % i, "group"))
        checks.append((re.compile(e), "bucket-%d" % i))
        for a in v["accounts"]:
            if a in b:
                checks.append((re.compile(re.escape(b.replace(a, "<redacted:account-id>").encode("utf-8"))), "bucket-%d" % i))
    n = 0
    for p, kind in sorted(v["local"].items()):
        if kind == "local-path":
            n += 1
            kind = "local-path-%d" % n
        for f in path_forms(p):
            rx = re.compile(re.escape(f.encode("utf-8")))
            lit.append((len(f), rx, kind, "all"))
            checks.append((rx, kind))
    lit.sort(key=lambda r: (-r[0], r[2], r[1].pattern))
    a_rules, a_checks = address_rules(addr)
    rules = a_rules + [(rx, kind, mode) for _n, rx, kind, mode in lit]
    checks = a_checks + checks
    for u in v["users"]:
        e = re.escape(u.encode("utf-8"))
        rules.append((re.compile(rb"(?:[/\\]+mnt)?(?:[/\\]+[A-Za-z]|[A-Za-z]:)?[/\\]+(?:Users|home)[/\\]+" + e + rb"(?![A-Za-z0-9._-])", re.I), "local-home", "all"))
        checks.append((re.compile(rb"(?:Users|home)[/\\]+" + e + rb"(?![A-Za-z0-9._-])", re.I), "local-home"))
    for p in v["profiles"]:
        rx = re.compile(PROFILE_CTX + rb"(?P<v>" + re.escape(p.encode("utf-8")) + rb")(?![A-Za-z0-9._-])")
        rules.append((rx, "aws-profile", "group"))
        checks.append((rx, "aws-profile"))
    for _name, rx in BUCKET_REFS:
        checks.append((rx, "bucket-reference"))
    for name, rx in ACCOUNT_CONTEXTS:
        checks.append((rx, "account-context-" + name))
    return rules, checks


def redact_bytes(data, rules):
    toks, counts = {}, {}
    for rx, kind, mode in rules:
        t = toks.setdefault(kind, b"\x00\x01RDCT%d\x01\x00" % len(toks))
        hits = [0]

        def repl(m, t=t, mode=mode, hits=hits):
            if mode == "account" and bare_json_number(m.string, m.start(), m.end()):
                return m.group(0)
            hits[0] += 1
            if mode == "group":
                s, e, o = m.start("v"), m.end("v"), m.start()
                return m.group(0)[: s - o] + t + m.group(0)[e - o:]
            return t
        data = rx.sub(repl, data)
        if hits[0]:
            counts[kind] = counts.get(kind, 0) + hits[0]
    for kind, t in toks.items():
        data = data.replace(t, b"<redacted:" + kind.encode("ascii") + b">")
    return data, counts


def leaks(data, checks, arm, cat, ordinal, enc):
    out = []
    for rx, kind in checks:
        m = rx.search(data)
        if m:
            out.append(finding(kind, arm, cat, ordinal, data.count(b"\n", 0, m.start()) + 1, enc == "gzip"))
    # WO-15-EB-6: the address patterns again on the URL-decoded text (once, twice); the line is counted in
    # the decoded text
    for dec in url_decoded(data):
        for kind, rx in ADDRESS_PATTERNS + RELAXED_PATTERNS:
            m = rx.search(dec)
            if m:
                out.append(finding(kind + "-url-decoded", arm, cat, ordinal, dec.count(b"\n", 0, m.start()) + 1, enc == "gzip"))
    return out


def name_leaks(rel, checks, arm, cat, ordinal, where="file-name"):
    b = rel.encode("utf-8")
    out = [finding(kind, arm, cat, ordinal, where=where) for rx, kind in checks if rx.search(b)]
    for dec in url_decoded(b):
        out += [finding(kind + "-url-decoded", arm, cat, ordinal, where=where)
                for kind, rx in ADDRESS_PATTERNS + RELAXED_PATTERNS if rx.search(dec)]
    return out


def walk_dirs(root):
    """Every directory below root (empty ones included), as sorted relative paths: their names are scanned
    too (WO-15-EB-6), because cp -R copies an empty directory that no file path would show."""
    out = []
    for r, ds, _fs in os.walk(root):
        for n in ds:
            out.append(os.path.relpath(os.path.join(r, n), root).replace(os.sep, "/"))
    return sorted(out)


def kv(p):
    out = {}
    for line in lines_of(p):
        if "=" in line:
            k, v = line.split("=", 1)
            out.setdefault(k, v)
    return out


def prepared(arms, vocab):
    v = discover(arms)
    addr, bad = discover_addresses(arms)
    bad += refused_values(v, vocabulary(vocab))
    if bad:
        fail(3, bad)
    return v, addr, build_rules(v, addr)


def kind_family(k):
    return re.sub(r"-[0-9]+$", "-N", k)


def cmd_redact(raw, arms, record, run_id, vocab):
    v, addr, (rules, checks) = prepared(arms, vocab)
    files, problems, scanned, kinds = [], [], 0, set()
    for arm in ARMS:
        if arm not in arms:
            continue
        for ordinal, rel in enumerate(walk_dirs(os.path.join(raw, arm)), 1):
            problems += name_leaks(arm + "/" + rel, checks, arm, "directory", ordinal, where="directory-name")
        for ordinal, (rel, p) in enumerate(walk(os.path.join(raw, arm)), 1):
            scanned += 1
            cat = category(arm, rel)
            op = os.path.join(arms[arm], *rel.split("/"))
            staged = read(p)
            if not os.path.isfile(op) or read(op) != staged:
                problems.append(finding("staged-copy-differs", arm, cat, ordinal))
                continue
            data, enc = decoded(staged)
            if data is None:
                problems.append(finding("unverifiable-gzip", arm, cat, ordinal, gz=True))
                continue
            new, counts = redact_bytes(data, rules)
            problems += leaks(new, checks, arm, cat, ordinal, enc) + name_leaks(arm + "/" + rel, checks, arm, cat, ordinal)
            if new == data:
                continue
            out = gzip.compress(new, compresslevel=9, mtime=0) if enc == "gzip" else new
            if enc == "gzip" and gzip.decompress(out) != new:
                problems.append(finding("gzip-roundtrip", arm, cat, ordinal, gz=True))
                continue
            with open(p, "wb") as f:
                f.write(out)
            kinds.update(counts)
            files.append({"path": arm + "/" + rel, "encoding": enc, "originalSha256": sha(staged),
                          "redactedSha256": sha(out), "placeholderKinds": sorted(counts),
                          "replacements": sum(counts.values())})
    if problems:
        fail(3, problems)
    resolved = []
    op, rp = os.path.join(arms.get("hadoop", ""), "run-config.resolved.txt"), os.path.join(raw, "hadoop", "run-config.resolved.txt")
    if "hadoop" in arms and os.path.isfile(op) and os.path.isfile(rp):
        want = kv(os.path.join(arms["hadoop"], "run-summary.txt")).get("resolvedConfigSha256") or None
        o, r = sha(read(op)), sha(read(rp))
        resolved.append({"arm": "hadoop", "path": "hadoop/run-config.resolved.txt", "resolvedConfigSha256": want,
                         "originalSha256": o, "redactedSha256": r,
                         "originalMatchesResolvedConfigSha256": o == want,
                         "redactedMatchesResolvedConfigSha256": r == want})
    families = sorted({kind_family(k) for k in kinds})
    rec = {
        "schemaVersion": SCHEMA, "runId": run_id,
        "decision": "WO-15-EA-M2 (human decision): the account ID, bucket names, local paths, home user name, "
                    "and AWS profile name are redacted from every copied evidence file before raw/ is written; "
                    "WO-15-EB-5 (human decision): IP addresses and EC2 DNS names too, in the capacity/list-instances "
                    "pages and in every other copied file",
        "placeholderKinds": sorted(kinds),
        "placeholderFamilies": families,
        "placeholders": {
            "account-id": "the AWS account ID (EXPECTED_ACCOUNT_ID, account=)",
            "bucket-N": "an S3 bucket name; N numbers resolved-value buckets first, then other referenced buckets",
            "local-runs-root": "the local runs root (SCHOLARCHAIN_LOCAL_RUNS_ROOT)",
            "local-evidence-root": "the local evidence root (EVIDENCE_ROOT, evidenceRootUsed, evidenceRoot)",
            "local-path-N": "another local absolute path value",
            "local-home": "a remaining home directory path naming the user",
            "aws-profile": "the AWS CLI profile name",
            "ip-N": "an IP address: a list-instances PublicIpAddress or PrivateIpAddress value, or a strict IPv4 "
                    "dotted quad anywhere in copied text; N by first appearance in sorted file order",
            "dns-N": "an EC2 DNS name: a list-instances PublicDnsName or PrivateDnsName value, an *.ec2.internal, "
                     "*.compute.internal, *.compute[-n].amazonaws.com host, or an ip-a-b-c-d / ec2-a-b-c-d host "
                     "label anywhere in copied text; N by first appearance in sorted file order",
        },
        "valuesFound": {"accountIds": len(v["accounts"]), "buckets": len(v["buckets"]),
                        "bucketsFromResolvedValues": v["nResolved"], "localPaths": len(v["local"]),
                        "homeUserNames": len(v["users"]), "awsProfileNames": len(v["profiles"]),
                        "ipAddresses": len(addr["ip"]), "dnsNames": len(addr["dns"]),
                        "listInstancesPages": addr["pages"], "listInstancesAddressValues": addr["fieldValues"]},
        "addressRedaction": {
            "listInstancesFieldsRedacted": sorted(ADDR_FIELDS),
            "listInstancesFieldsKept": KEPT_FIELDS,
            "numbering": "ip-N and dns-N count values by first appearance: files in sorted relative path order "
                         "(hadoop/... then metrics/...), byte order within a file; the same value (dns names "
                         "case-insensitively) gets the same placeholder in every file",
            "note": "Status.StateChangeReason.Message is copied text: an address inside it is redacted; State, "
                    "Code, and Timeline are kept",
        },
        "files": sorted(files, key=lambda f: f["path"]),
        "filesScanned": scanned,
        "resolvedConfig": resolved,
        "failClosed": {"rule": "abort before raw/ is written: the discovered account ID anywhere, a discovered bucket "
                               "name as a token, a local path, home path, or profile left after redaction, an "
                               "unredacted bucket reference, a 12-digit number in an account-ID context, an IP "
                               "address or EC2 host name (strict IPv4, EC2 host, ip-/ec2- host label, a discovered "
                               "address), a list-instances page that is not JSON or names an unknown address "
                               "field, or an unreadable gzip file, in this pass or in the final scan of the whole "
                               "raw/ before sealing, refuses the import (exit 2, no run directory, a refusal "
                               "record under refused/); a 12-digit number in no account-ID context is kept",
                       "accountContextRule": "a 12-digit number in an ARN; after an account, owner, or account-ID key "
                                             "written with spaces, underscores, hyphens, dots, or camel case (key=, key:, "
                                             "quoted, bracketed, flag, or XML attribute); as the content of an XML element "
                                             "named for an account or owner (one nested element allowed) or inside its start "
                                             "tag; as the Value of a Name/Value (or Key/Value) pair whose Name is an account "
                                             "or owner key, in either order, JSON, JSON-escaped, or CLI shorthand; as an IAM "
                                             "principal; in an AWS host name; or in the bucket part of an S3 URI or path-style URL",
                       "accountContextPatterns": {n: rx.pattern.decode("ascii") for n, rx in ACCOUNT_CONTEXTS},
                       "bucketReferencePatterns": {n: rx.pattern.decode("ascii") for n, rx in BUCKET_REFS},
                       "addressPatterns": {n: rx.pattern.decode("ascii") for n, rx in ADDRESS_PATTERNS},
                       "relaxedAddressPatterns": {n: rx.pattern.decode("ascii") for n, rx in RELAXED_PATTERNS},
                       "addressRule": "strict dotted quad (octets 0..255, no leading zero, not touching a digit, "
                                      "letter or '.', except right after a URL escape %XX or a JSON escape \\t \\n "
                                      "\\r \\b \\f \\uXXXX, a match at the hex of a separator escape moved past it, a lone % never blocking; not followed by a "
                                      "digit or '.<digit>'), EC2 host names and ip-/ec2- host labels with the same "
                                      "escape boundaries; discovered ip values not touching a digit, the dashed form "
                                      "of list-instances ip values, discovered dns values anywhere in any case; "
                                      "fail closed only: an RFC 1918 dotted quad (10/8, 172.16/12, 192.168/16) "
                                      "touching anything but a digit, and every address pattern again on the text "
                                      "and file and directory names URL-decoded once and twice; directory names, "
                                      "empty directories included, are scanned like file names"},
        "originals": "originalSha256 is of the unredacted bytes of the same path in the evidence root (gzip: of the "
                     "compressed file); those originals stay only in the evidence root, outside the repository. "
                     "Digests recorded inside the evidence (resolvedConfigSha256, configFileSha256, and so on) are "
                     "left as they are and refer to the originals.",
    }
    with open(record, "x", encoding="utf-8", newline="\n") as f:
        json.dump(rec, f, indent=2, sort_keys=True)
        f.write("\n")


def cmd_scan(raw, arms, vocab):
    _v, _addr, (_rules, checks) = prepared(arms, vocab)
    problems, ordinals = [], {}
    for ordinal, rel in enumerate(walk_dirs(raw), 1):
        problems += name_leaks(rel, checks, "raw", "directory", ordinal, where="directory-name")
    for rel, p in walk(raw):
        seg = rel.split("/", 1)
        arm, sub = (seg[0], seg[1]) if len(seg) == 2 and seg[0] in ARMS else ("record", rel)
        ordinals[arm] = ordinals.get(arm, 0) + 1
        cat = category(arm, sub)
        data, enc = decoded(read(p))
        if data is None:
            problems.append(finding("unverifiable-gzip", arm, cat, ordinals[arm], gz=True))
            continue
        problems += leaks(data, checks, arm, cat, ordinals[arm], enc) + name_leaks(rel, checks, arm, cat, ordinals[arm])
    if problems:
        fail(3, problems)


# ------------------------------------------------------------------ capacity layout (fail closed)
CAP_FIXED = ("capacity-config.txt", "managed-scaling-policy.submission.json", "instance-groups.tsv", "errors.txt")
CAP_PAGE = re.compile(r"^list-instances\.(steps-end|post-run)\.page-([0-9]{3})\.json$")
CAP_INDEX = re.compile(r"^list-instances\.(steps-end|post-run)\.pages\.txt$")
PAGES_TXT = re.compile(rb"^pages=([1-9][0-9]{0,2})\ninstances=([0-9]{1,5})\ncomplete=1\n$")
MAX_PAGES = 4
STEMS = ("steps-end", "post-run")


def cmd_layout(cap):
    bad, pages, index = [], {s: [] for s in STEMS}, {}
    names = sorted(os.listdir(cap))
    for i, n in enumerate(names, 1):
        p = os.path.join(cap, n)
        if os.path.isdir(p):
            bad.append(finding("capacity-subdirectory", "hadoop", "capacity-file", i))
            continue
        m, mi = CAP_PAGE.match(n), CAP_INDEX.match(n)
        if n in CAP_FIXED:
            continue
        if m:
            pages[m.group(1)].append((int(m.group(2)), i))
        elif mi:
            index[mi.group(1)] = (p, i)
        else:
            bad.append(finding("capacity-unknown-file", "hadoop", "capacity-file", i))
    for s in STEMS:
        got = sorted(x for x, _i in pages[s])
        if any(x > MAX_PAGES for x in got):
            bad.append(finding("capacity-too-many-pages", "hadoop", "capacity-page", max(i for _x, i in pages[s])))
        if s in index:
            p, i = index[s]
            m = PAGES_TXT.match(read(p))
            if not m or int(m.group(1)) > MAX_PAGES:
                bad.append(finding("capacity-pages-index-malformed", "hadoop", "capacity-pages-index", i))
                continue
            want = list(range(1, int(m.group(1)) + 1))
            if [x for x in want if x not in got]:
                bad.append(finding("capacity-page-missing", "hadoop", "capacity-pages-index", i))
            if [x for x in got if x not in want]:
                bad.append(finding("capacity-page-extra", "hadoop", "capacity-pages-index", i))
        elif got != list(range(1, len(got) + 1)):
            bad.append(finding("capacity-page-gap", "hadoop", "capacity-page", min(i for _x, i in pages[s])))
    if bad:
        fail(3, bad)


# ------------------------------------------------------------------ B-specific checks (redacted copy)
HADOOP_TASK = "org.apache.hadoop.mapreduce.TaskCounter"
HADOOP_JOB = "org.apache.hadoop.mapreduce.JobCounter"
JOBS = ["j01-dblp-extract", "j02-source-normalize", "j03-exact-identifier-index", "j04-exact-identifier-join",
        "j05-blocking-key", "j06-candidate-join", "j07-publication-team", "j08-coauthor-pair-expansion",
        "j09-graph-candidate-export"]
SLICE_RECORDS = {"prefixes=journals+conf_n=10000/dblp.xml": 10000, "prefixes=journals_n=5000/dblp.xml": 5000}
TSV_HEADER = "utc\tlabel\tgroupId\ttype\tmarket\tinstanceType\trequested\trunning\tstate"
ROW = re.compile(r"^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z)\t(submission|wait|steps-end|post-run)\t(ig-[A-Za-z0-9]{1,64})\t"
                 r"(MASTER|CORE|TASK)\t(ON_DEMAND|SPOT)\t([a-z0-9]+\.[a-z0-9]+)\t([0-9]{1,4})\t([0-9]{1,4})\t([A-Z_]{1,32})$")
PLACEHOLDER = re.compile(r"^<redacted:(ip|dns)-[0-9]+>$")


def find_reports(raw, name):
    out = []
    for r, _d, files in os.walk(os.path.join(raw, "hadoop", "reports")):
        for n in files:
            if n == name:
                out.append(os.path.join(r, n))
    return sorted(out)


def jload(p):
    try:
        with open(p, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def num(v):
    return v if isinstance(v, int) and not isinstance(v, bool) else None


def counter_token(s):
    return "".join(c if (c.isascii() and c.isalnum()) else "_" for c in s.upper())


def cmd_checks(raw, out, a_outputs, reducers, max_inst, itype, policy, settings):
    checks = []

    def check(name, passed, detail):
        checks.append({"name": name, "passed": bool(passed), "detail": detail[:2000]})
    h = os.path.join(raw, "hadoop")
    summ = kv(os.path.join(h, "run-summary.txt"))
    # ---- reducers per job
    reports = {}
    for p in find_reports(raw, "counters.json"):
        d = jload(p)
        if isinstance(d, dict) and isinstance(d.get("job"), str):
            reports.setdefault(d["job"], d)
    det, ok = [], True
    for j in JOBS:
        d = reports.get(j)
        if d is None:
            ok = False
            det.append("%s absent" % j)
            continue
        jc = (d.get("counters") or {}).get(HADOOP_JOB) or {}
        jc = jc if isinstance(jc, dict) else {}
        launched = num(jc.get("TOTAL_LAUNCHED_REDUCES"))
        net = None if launched is None else launched - (num(jc.get("NUM_KILLED_REDUCES")) or 0) - (num(jc.get("NUM_FAILED_REDUCES")) or 0)
        good = d.get("reducers") == reducers and net == reducers
        ok = ok and good
        det.append("%s reducers=%s launched-killed-failed=%s%s" % (j, d.get("reducers"), net, "" if good else " (FAIL)"))
    check("hadoop.reducers-%d" % reducers, ok, "; ".join(det))
    # ---- J01 input records per DBLP slice (by /sha256=<sha>/ of the pinned slice)
    slices = []
    for line in lines_of(os.path.join(raw, "expected-inputs.tsv")):
        cols = line.split("\t")
        if len(cols) >= 2 and not cols[0].startswith("#") and cols[0] != "path":
            for suf, n in sorted(SLICE_RECORDS.items()):
                if cols[0].endswith("/" + suf) and re.match(r"^[0-9a-f]{64}$", cols[1]):
                    slices.append((suf, cols[1], n))
    j01 = reports.get("j01-dblp-extract") or {}
    det, ok = [], len(slices) == 2
    for suf, s, n in sorted(slices):
        got = [num(i.get("inputRecords")) for i in (j01.get("inputs") or []) if isinstance(i, dict)
               and ("/sha256=%s/" % s) in str(i.get("path", ""))]
        good = got == [n]
        ok = ok and good
        det.append("%s inputRecords=%s expected %d" % (suf, got[0] if len(got) == 1 else ("absent" if not got else "ambiguous"), n))
    check("hadoop.j01-input-records", ok, "; ".join(det) or "expected-inputs.tsv names no DBLP slice")
    # ---- output parity with A (J09 export manifest) and exported counters
    a_rows = {}
    if a_outputs and os.path.isfile(a_outputs):
        for i, line in enumerate(lines_of(a_outputs)):
            cols = line.split("\t")
            if i > 0 and len(cols) >= 2 and re.match(r"^[0-9]+$", cols[1]):
                a_rows[cols[0]] = int(cols[1])
    a_total = a_rows.pop("(total)", None)
    mans = [p for p in find_reports(raw, "export-manifest.json") if "/j09-graph-candidate-export/" in p.replace(os.sep, "/")]
    man = jload(mans[0]) if len(mans) == 1 else None
    b_rows = {}
    if isinstance(man, dict) and isinstance(man.get("tables"), list):
        for t in man["tables"]:
            if isinstance(t, dict) and isinstance(t.get("table"), str) and num(t.get("records")) is not None:
                b_rows[t["table"]] = t["records"]
    if not a_rows:
        check("hadoop.output-parity", False, "A's pinned hadoop-outputs table is unavailable or does not match its pin")
    elif not b_rows:
        check("hadoop.output-parity", False, "no readable J09 export manifest in raw/hadoop/reports (found %d)" % len(mans))
    else:
        diff = ["%s A=%s B=%s" % (k, a_rows.get(k, "absent"), b_rows.get(k, "absent"))
                for k in sorted(set(a_rows) | set(b_rows)) if a_rows.get(k) != b_rows.get(k)]
        b_total = sum(b_rows.values())
        if a_total != b_total:
            diff.append("(total) A=%s B=%s" % (a_total, b_total))
        check("hadoop.output-parity", not diff,
              "all %d J09 export tables and the total (%s records) equal A's pinned hadoop-outputs" % (len(a_rows), b_total)
              if not diff else "record counts differ from A: " + "; ".join(diff))
    j09 = reports.get("j09-graph-candidate-export") or {}
    grp = (j09.get("counters") or {}).get("scholarchain.j09") or {}
    grp = grp if isinstance(grp, dict) else {}
    if b_rows:
        bad = ["%s records=%s counter=%s" % (k, n, num(grp.get("EXPORTED_%s" % counter_token(k))))
               for k, n in sorted(b_rows.items()) if num(grp.get("EXPORTED_%s" % counter_token(k))) != n]
        if num(grp.get("EXPORTED_RECORDS")) != sum(b_rows.values()):
            bad.append("total records=%d EXPORTED_RECORDS=%s" % (sum(b_rows.values()), num(grp.get("EXPORTED_RECORDS"))))
        check("hadoop.exported-counters", not bad, "every exportedCounter result is equal (%d tables and the total)" % len(b_rows)
              if not bad else "different: " + "; ".join(bad))
    else:
        check("hadoop.exported-counters", False, "no J09 export manifest tables to compare")
    # ---- capacity record
    cap = os.path.join(h, "capacity")
    facts = {"present": os.path.isdir(cap), "complete": False, "incompleteReasons": [], "runnerRc2": False}
    reasons = facts["incompleteReasons"]
    check("capacity.present", facts["present"], "capacity/ present in the Hadoop attempt" if facts["present"]
          else "capacity/ is missing although the run configuration sets CAPACITY_TIMELINE=1")
    cfgp = os.path.join(cap, "capacity-config.txt")
    cfg = kv(cfgp) if os.path.isfile(cfgp) else {}
    if not facts["present"]:
        reasons.append("capacity/ missing")
    elif not cfg:
        reasons.append("capacity-config.txt missing or empty")
    if cfg:
        want = {"schema": "scholarchain-emr-capacity-v1", "snapshotSeconds": str(settings[0]), "postRunSeconds": str(settings[1]),
                "maxSnapshots": str(settings[2]), "pageItems": "50", "maxPages": str(MAX_PAGES)}
        bad = ["%s=%s (expected %s)" % (k, cfg.get(k, "absent"), w) for k, w in sorted(want.items()) if cfg.get(k) != w]
        if cfg.get("clusterId") != summ.get("clusterId"):
            bad.append("clusterId differs from run-summary.txt clusterId")
        check("capacity.config", not bad, "schema, settings, and clusterId as configured" if not bad else "; ".join(bad))
        if "complete" not in cfg:
            reasons.append("capacity-config.txt has no complete= line (the runner did not finish the record)")
        elif cfg.get("complete") != "1":
            reasons.append("capacity-config.txt complete=%s" % cfg.get("complete"))
        if cfg.get("windowInterrupted") == "1":
            reasons.append("the post-run window was interrupted (windowInterrupted=1)")
        if "instanceLists" in cfg and cfg.get("instanceLists") != "2":
            reasons.append("instanceLists=%s (expected 2)" % cfg.get("instanceLists"))
        if cfg.get("windowStartSource") not in (None, "emr-step-end"):
            reasons.append("windowStartSource=%s (the step end time was not read from EMR)" % cfg.get("windowStartSource"))
    errp = os.path.join(cap, "errors.txt")
    n_err = len([x for x in lines_of(errp) if x.strip()]) if os.path.isfile(errp) else 0
    facts["errorsLines"] = n_err
    if n_err:
        reasons.append("errors.txt has %d line%s (a capacity read failed)" % (n_err, "" if n_err == 1 else "s"))
    elif os.path.isfile(errp):
        reasons.append("errors.txt is present but empty (the runner never writes an empty errors.txt)")
    # policy
    pol = jload(os.path.join(cap, "managed-scaling-policy.submission.json"))
    lim = ((pol or {}).get("ManagedScalingPolicy") or {}).get("ComputeLimits") if isinstance(pol, dict) else None
    keys = ["MinimumCapacityUnits", "MaximumCapacityUnits", "MaximumOnDemandCapacityUnits", "MaximumCoreCapacityUnits"]
    if isinstance(lim, dict):
        got = [lim.get(k) for k in keys]
        facts["policy"] = dict(zip(keys, got), UnitType=lim.get("UnitType"))
        check("capacity.policy", got == list(policy), "%s (expected %s); UnitType %s" % (
            ", ".join("%s %s" % (k, g) for k, g in zip(keys, got)), ",".join(str(x) for x in policy), lim.get("UnitType")))
    else:
        facts["policy"] = None
        check("capacity.policy", False, "managed-scaling-policy.submission.json missing or without ManagedScalingPolicy.ComputeLimits")
    # instance-groups.tsv
    tsv = os.path.join(cap, "instance-groups.tsv")
    rows, bad_rows = [], 0
    tl = lines_of(tsv)
    header_ok = bool(tl) and tl[0] == TSV_HEADER
    for line in tl[1:]:
        m = ROW.match(line)
        if m:
            rows.append(m.groups())
        else:
            bad_rows += 1
    snaps = {}
    for r in rows:
        snaps.setdefault((r[0], r[1]), []).append(r)
    facts["snapshotRows"] = len(rows)
    facts["snapshotGroups"] = len(snaps)
    facts["snapshotsRecorded"] = int(cfg["snapshots"]) if re.match(r"^[0-9]+$", cfg.get("snapshots", "")) else None
    snap_err = len([x for x in lines_of(errp) if "\tsnapshot " in x]) if os.path.isfile(errp) else 0
    count_ok = facts["snapshotsRecorded"] is None or facts["snapshotsRecorded"] - snap_err == len(snaps)
    check("capacity.instance-groups", header_ok and bad_rows == 0 and len(rows) > 0 and count_ok,
          "header %s, %d rows in %d snapshots, %d malformed rows; snapshots recorded %s minus %d failed snapshot reads" % (
              "ok" if header_ok else "wrong or missing", len(rows), len(snaps), bad_rows, fmt(facts["snapshotsRecorded"]), snap_err))
    over = [k for k, rs in snaps.items() if sum(int(r[6]) for r in rs) > max_inst or sum(int(r[7]) for r in rs) > max_inst]
    check("capacity.instance-bound", bool(rows) and not over, "no snapshot above %d requested or %d running instances in total (%d snapshots)" % (
        max_inst, max_inst, len(snaps)) if not over else "%d snapshots above %d instances in total, first at %s" % (len(over), max_inst, sorted(over)[0][0]))
    prof = []
    types = {r[3] for r in rows}
    for r in rows:
        if r[5] != itype:
            prof.append("a %s group of type %s" % (r[3], r[5]))
        if r[3] in ("MASTER", "CORE") and r[4] != "ON_DEMAND":
            prof.append("the %s group is %s" % (r[3], r[4]))
        if r[3] == "TASK" and r[4] != "SPOT":
            prof.append("the TASK group is %s" % r[4])
    if rows and "TASK" not in types:
        prof.append("no TASK group")
    check("capacity.group-profile", bool(rows) and not prof, "every group %s; MASTER and CORE ON_DEMAND; TASK SPOT" % itype
          if not prof else "; ".join(sorted(set(prof))))
    # list-instances pages
    groups = {r[2] for r in rows}
    lists, page_bad, addr_bad = {}, [], 0
    for stem in STEMS:
        idx = os.path.join(cap, "list-instances.%s.pages.txt" % stem)
        pages = sorted(n for n in (os.listdir(cap) if os.path.isdir(cap) else []) if CAP_PAGE.match(n) and CAP_PAGE.match(n).group(1) == stem)
        inst = 0
        for n in pages:
            d = jload(os.path.join(cap, n))
            ins = d.get("Instances") if isinstance(d, dict) else None
            if not isinstance(ins, list):
                page_bad.append("%s page unreadable" % stem)
                continue
            for x in ins:
                inst += 1
                st = (x.get("Status") or {}) if isinstance(x, dict) else {}
                ok = (isinstance(x, dict) and re.match(r"^ci-[A-Za-z0-9]+$", str(x.get("Id"))) and re.match(r"^i-[0-9a-f]+$", str(x.get("Ec2InstanceId")))
                      and x.get("InstanceGroupId") in groups and x.get("Market") in ("ON_DEMAND", "SPOT")
                      and isinstance(st, dict) and isinstance((st.get("Timeline") or {}), dict) and (st.get("Timeline") or {}).get("CreationDateTime"))
                if not ok:
                    page_bad.append("%s instance %d lacks Id, Ec2InstanceId, a known InstanceGroupId, Market, or CreationDateTime" % (stem, inst))
                for k in ADDR_FIELDS:
                    v = x.get(k) if isinstance(x, dict) else None
                    if v not in (None, "") and not PLACEHOLDER.match(str(v)):
                        addr_bad += 1
        idx_kv = kv(idx) if os.path.isfile(idx) else {}
        lists[stem] = {"pages": len(pages), "indexed": os.path.isfile(idx), "instances": inst,
                       "indexInstances": int(idx_kv["instances"]) if re.match(r"^[0-9]+$", idx_kv.get("instances", "")) else None}
        if not os.path.isfile(idx):
            reasons.append("list-instances.%s.pages.txt missing (that instance list is incomplete or was not taken)" % stem)
        elif lists[stem]["indexInstances"] != inst:
            page_bad.append("%s pages hold %d instances, pages.txt says %s" % (stem, inst, fmt(lists[stem]["indexInstances"])))
    facts["lists"] = lists
    check("capacity.list-instances", facts["present"] and not page_bad and all(lists[s]["pages"] > 0 for s in STEMS),
          "; ".join("%s: %d pages, %d instances" % (s, lists[s]["pages"], lists[s]["instances"]) for s in STEMS)
          + ("" if not page_bad else "; problems: " + "; ".join(page_bad[:10])))
    check("capacity.addresses-redacted", addr_bad == 0, "every list-instances address field is empty or a <redacted:ip-N>/<redacted:dns-N> placeholder"
          if addr_bad == 0 else "%d address field values are not placeholders" % addr_bad)
    # run-summary capacity lines and the runner's rc 2 rule (lib/pipeline-common.sh sc_exit_decision)
    if summ.get("capacityRecord") != "capacity":
        reasons.append("run-summary.txt has no capacity lines (the attempt ended before SUMMARY or the timeline was off)")
    else:
        if summ.get("capacityComplete") != "1":
            reasons.append("run-summary.txt capacityComplete=%s" % summ.get("capacityComplete"))
        if summ.get("capacityWindowInterrupted") == "1":
            reasons.append("run-summary.txt capacityWindowInterrupted=1")
        if summ.get("capacityErrors") not in (None, "0"):
            reasons.append("run-summary.txt capacityErrors=%s" % summ.get("capacityErrors"))
    facts["runnerRc2"] = summ.get("pipelineStepState") == "COMPLETED" and summ.get("capacityRecord") == "capacity" and summ.get("capacityComplete") != "1"
    if facts["runnerRc2"]:
        reasons.append("the runner ended with rc 2 (pipelineStepState=COMPLETED with an incomplete capacity record)")
    facts["windowStart"] = cfg.get("windowStart")
    facts["windowStartSource"] = cfg.get("windowStartSource")
    facts["windowInterrupted"] = cfg.get("windowInterrupted")
    facts["incompleteReasons"] = sorted(set(reasons))
    facts["complete"] = not facts["incompleteReasons"]
    check("capacity.record-complete", facts["complete"], "complete=1, no errors.txt, both instance lists, window not interrupted, runner rc not 2"
          if facts["complete"] else "incomplete: " + "; ".join(facts["incompleteReasons"]))
    with open(out, "x", encoding="utf-8", newline="\n") as f:
        for c in checks:
            f.write(json.dumps(c, sort_keys=True) + "\n")
        f.write(json.dumps({"capacity": facts}, sort_keys=True) + "\n")


def fmt(v):
    return "absent" if v is None else str(v)


def cmd_generic():
    data = sys.stdin.buffer.read()
    addr = {"ip": {}, "dns": {}, "fieldIps": [], "fieldValues": 0, "pages": 0}
    for s, e, how in address_matches(data, []):
        v = data[s:e].decode("utf-8", "replace")
        if how == "ipv4-address":
            addr["ip"].setdefault(v, len(addr["ip"]) + 1)
        else:
            addr["dns"].setdefault(v.lower(), len(addr["dns"]) + 1)
    rules, _checks = address_rules(addr)
    out, _counts = redact_bytes(data, rules)
    sys.stdout.buffer.write(out)


def main(argv):
    global FINDINGS
    if len(argv) < 2 or argv[1] not in ("redact", "scan", "layout", "checks", "generic"):
        fail(2, [finding("usage")])
    mode = argv[1]
    if mode == "generic":
        cmd_generic()
        return
    opts, arms, vocab, i = {}, {}, [], 2
    single = ("--raw", "--run-id", "--record", "--findings", "--capacity", "--out", "--a-outputs", "--reducers",
              "--max-instances", "--instance-type", "--policy", "--snapshot-seconds", "--post-run-seconds", "--max-snapshots")
    while i < len(argv):
        a = argv[i]
        if a == "--arm" and i + 2 < len(argv) and argv[i + 1] in ARMS:
            arms[argv[i + 1]] = argv[i + 2]
            i += 3
        elif a == "--vocab" and i + 1 < len(argv):
            vocab.append(argv[i + 1])
            i += 2
        elif a in single and i + 1 < len(argv):
            opts[a] = argv[i + 1]
            i += 2
        else:
            fail(2, [finding("usage-bad-argument")])
    FINDINGS = opts.get("--findings")
    if mode == "layout":
        if not os.path.isdir(opts.get("--capacity", "")):
            fail(2, [finding("usage-missing-directory")])
        cmd_layout(opts["--capacity"])
        return
    raw = opts.get("--raw")
    if not raw or not os.path.isdir(raw) or any(not os.path.isdir(d) for d in arms.values()):
        fail(2, [finding("usage-missing-directory")])
    if mode == "redact":
        if not opts.get("--record") or not opts.get("--run-id"):
            fail(2, [finding("usage-redact-needs-record-and-run-id")])
        cmd_redact(raw, arms, opts["--record"], opts["--run-id"], vocab)
    elif mode == "scan":
        cmd_scan(raw, arms, vocab)
    else:
        try:
            pol = [int(x) for x in opts["--policy"].split(",")]
            cmd_checks(raw, opts["--out"], opts.get("--a-outputs", ""), int(opts["--reducers"]), int(opts["--max-instances"]),
                       opts["--instance-type"], pol, (int(opts.get("--snapshot-seconds", "60")),
                                                      int(opts.get("--post-run-seconds", "1200")), int(opts.get("--max-snapshots", "90"))))
        except (KeyError, ValueError):
            fail(2, [finding("usage-checks-arguments")])


if __name__ == "__main__":
    try:
        main(sys.argv)
    except SystemExit:
        raise
    except Exception as e:  # never echo file content; the type is enough to locate the defect
        sys.stderr.write("redactor: internal error %s\n" % type(e).__name__)
        fail(2, [finding("internal-error")])
