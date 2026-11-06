#!/usr/bin/env python3
"""ScholarChain dataset sample tools. Owner: dataset-engineer.

Offline helpers used by datasets/scripts/*.sh. This module never opens a network connection.
It uses only the Python standard library and must be run in isolated mode (python3 -I).

Subcommands
  check-sample     Validate one committed synthetic sample (format, record count, synthetic markers).
  orcid-checksum   Verify ISO 7064 MOD 11-2 check digits of ORCID iDs.
  dblp-extract     Copy the first N complete records (optionally only those whose dblp key starts
                   with one of several prefixes) from a local (possibly truncated) DBLP XML or
                   XML.GZ file into a well-formed DBLP XML document. N is at most 500, or at most
                   DBLP_DATA_DIR_MAX_RECORDS when the output really lies under datasets/downloads/.
  dblp-check-xml   Parse a DBLP XML document with expat, resolving entities only from the dblp.dtd
                   beside it, and check the root, record elements, keys, and record count.
  jsonl-extract    Copy the first N complete JSON lines from a local (possibly truncated) JSONL or
                   JSONL.GZ file, optionally keeping only allowlisted top-level fields.
  orcid-minimize   Reduce ORCID record XML (directory, .tar, or .tar.gz, possibly truncated) to the
                   documented privacy allowlist and write JSON Lines.

All input is untrusted data. XML is parsed with xml.etree.ElementTree, which does not fetch external
DTDs or entities. DOCTYPE declarations with internal entity definitions are rejected.
"""

import argparse
import io
import json
import os
import re
import sys
import tarfile
import tempfile
import xml.etree.ElementTree as ET
import xml.parsers.expat
import zlib

MAX_SAMPLE_RECORDS = 500  # hard ceiling for any committed sample and any extract outside the data folder
# DBLP extracts only: ceiling when the output's real path lies under datasets/downloads/ (git-ignored).
DBLP_DATA_DIR_MAX_RECORDS = 20000
DBLP_MAX_KEY_PREFIXES = 16
DBLP_KEY_PREFIX_RE = re.compile(r"[A-Za-z0-9/_.-]{1,64}")
# The data folder and the committed samples, derived from this file's own location
# (<repo>/datasets/scripts/sample_tools.py), never from an argument or the environment.
_DATASETS_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATA_DIR = os.path.join(_DATASETS_DIR, "downloads")
SAMPLES_DIR = os.path.join(_DATASETS_DIR, "samples")
SYNTHETIC_MARKER = "SYNTHETIC SAMPLE"
SYNTHETIC_DOI_PREFIX = "10.5555/"
SYNTHETIC_ORCID_BLOCK = "0000-0000-0000-"
SYNTHETIC_DBLP_KEY_PREFIX = "synthetic/"
ASCII_YEAR_RE = re.compile(r"[0-9]{1,4}")
DBLP_RECORD_TAGS = (
    "article", "inproceedings", "proceedings", "book", "incollection",
    "phdthesis", "mastersthesis", "www", "person", "data",
)
ORCID_RE = re.compile(r"\b(\d{4}-\d{4}-\d{4}-\d{3}[\dX])\b")
DOI_RE = re.compile(r"\b10\.\d{4,9}/[^\s\"<>]+")
OPENALEX_ID_RE = re.compile(r"https://openalex\.org/([A-Za-z]\d+)")
# Synthetic OpenAlex IDs are a letter followed by at least four zeros (for example W0000000001).
SYNTHETIC_OPENALEX_RE = re.compile(r"[A-Z]0000\d+")

# ORCID privacy allowlist (see datasets/schemas/orcid.md). Everything else is dropped.
ORCID_KEEP_DOC = (
    "orcid, given_names, family_name, credit_name, last_modified, "
    "employments[organization_name, disambiguated_organization_id, disambiguation_source, "
    "start_year, end_year], works[title, type, publication_year, external_ids[type, value, relationship]]"
)


class SampleError(Exception):
    pass


# --------------------------------------------------------------------------- helpers

def local(tag):
    return tag.rsplit("}", 1)[-1] if isinstance(tag, str) else ""


def orcid_valid(orcid):
    digits = orcid.replace("-", "")
    if not re.fullmatch(r"[0-9]{15}[0-9X]", digits):
        return False
    total = 0
    for ch in digits[:15]:
        total = (total + int(ch)) * 2
    result = (12 - total % 11) % 11
    expected = "X" if result == 10 else str(result)
    return digits[15] == expected


def reject_entity_declarations(text, path):
    if re.search(r"<!ENTITY", text):
        raise SampleError(f"{path}: entity declarations are not allowed in samples")


class TolerantGzipReader(io.RawIOBase):
    """Incremental gzip decoder that returns every byte decodable before a truncation point.

    Bounded sample downloads fetch only a byte-range prefix of a .gz file, so the stream ends
    without a gzip trailer. gzip.GzipFile raises EOFError and discards its buffered tail; this
    reader instead reports a clean end of stream. Multi-member gzip files are supported.
    """

    CHUNK = 1 << 16

    def __init__(self, path):
        super().__init__()
        self._fh = open(path, "rb")
        self._dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
        self._buf = b""
        self._eof = False
        self.truncated = False

    def readable(self):
        return True

    def _fill(self):
        while not self._buf and not self._eof:
            chunk = self._fh.read(self.CHUNK)
            if not chunk:
                tail = self._dec.flush() if not self._dec.eof else b""
                self._buf += tail
                self.truncated = not self._dec.eof
                self._eof = True
                break
            try:
                out = self._dec.decompress(chunk)
                while self._dec.eof and self._dec.unused_data:
                    rest = self._dec.unused_data
                    self._dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
                    out += self._dec.decompress(rest)
            except zlib.error:
                self.truncated = True
                self._eof = True
                break
            self._buf += out

    def readinto(self, b):
        self._fill()
        n = min(len(b), len(self._buf))
        b[:n] = self._buf[:n]
        self._buf = self._buf[n:]
        return n

    def close(self):
        self._fh.close()
        super().close()


def open_tolerant(path):
    with open(path, "rb") as fh:
        magic = fh.read(2)
    if magic == b"\x1f\x8b":
        return io.BufferedReader(TolerantGzipReader(path))
    return open(path, "rb")


def iter_lines_tolerant(path):
    """Yield complete byte lines; drop the incomplete final line of a truncated input."""
    with open_tolerant(path) as stream:
        for line in stream:
            if not line.endswith(b"\n"):
                return
            yield line


def check_synthetic_identifiers(text, path):
    for doi in DOI_RE.findall(text):
        if not doi.startswith(SYNTHETIC_DOI_PREFIX):
            raise SampleError(f"{path}: DOI {doi!r} is outside the synthetic prefix {SYNTHETIC_DOI_PREFIX}")
    for orcid in ORCID_RE.findall(text):
        if not orcid.startswith(SYNTHETIC_ORCID_BLOCK):
            raise SampleError(f"{path}: ORCID iD {orcid} is outside the synthetic block {SYNTHETIC_ORCID_BLOCK}")
        if not orcid_valid(orcid):
            raise SampleError(f"{path}: ORCID iD {orcid} has an invalid check digit")


# --------------------------------------------------------------------------- check-sample

def check_dblp_xml(path):
    raw = open(path, "rb").read()
    text = raw.decode("latin-1")
    if SYNTHETIC_MARKER not in text:
        raise SampleError(f"{path}: missing '{SYNTHETIC_MARKER}' marker comment")
    reject_entity_declarations(text, path)
    if not text.startswith('<?xml version="1.0" encoding="ISO-8859-1"?>'):
        raise SampleError(f"{path}: expected the DBLP XML declaration with ISO-8859-1 encoding")
    if '<!DOCTYPE dblp SYSTEM "dblp.dtd">' not in text:
        raise SampleError(f"{path}: expected <!DOCTYPE dblp SYSTEM \"dblp.dtd\">")
    try:
        root = ET.fromstring(raw)
    except ET.ParseError as exc:
        raise SampleError(f"{path}: XML is not well formed: {exc}")
    if root.tag != "dblp":
        raise SampleError(f"{path}: root element is {root.tag!r}, expected 'dblp'")
    keys = set()
    crossrefs = []
    for rec in root:
        if rec.tag not in DBLP_RECORD_TAGS:
            raise SampleError(f"{path}: unexpected record element {rec.tag!r}")
        key = rec.get("key")
        if not key or not rec.get("mdate"):
            raise SampleError(f"{path}: record {rec.tag} lacks key or mdate")
        if not key.startswith(SYNTHETIC_DBLP_KEY_PREFIX):
            raise SampleError(f"{path}: record key {key!r} must start with {SYNTHETIC_DBLP_KEY_PREFIX!r} (obviously fake keys only)")
        if key in keys:
            raise SampleError(f"{path}: duplicate record key {key}")
        keys.add(key)
        crossrefs.extend((key, c.text or "") for c in rec if c.tag == "crossref")
        if rec.find("title") is None:
            raise SampleError(f"{path}: record {key} lacks a title")
    for key, target in crossrefs:
        if target not in keys:
            raise SampleError(f"{path}: record {key} has crossref {target!r}, which is not a record key in the sample")
    check_synthetic_identifiers(text, path)
    return len(root)


def check_jsonl(path, id_field):
    raw = open(path, "rb").read()
    if b"\r" in raw:
        raise SampleError(f"{path}: CR characters found; JSON Lines samples must use LF")
    text = raw.decode("utf-8")
    count = 0
    ids = set()
    for n, line in enumerate(text.split("\n"), start=1):
        if line == "":
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError as exc:
            raise SampleError(f"{path}:{n}: invalid JSON: {exc}")
        if not isinstance(obj, dict):
            raise SampleError(f"{path}:{n}: each line must be a JSON object")
        rid = obj.get(id_field)
        if not rid:
            raise SampleError(f"{path}:{n}: missing identifier field {id_field!r}")
        if rid in ids:
            raise SampleError(f"{path}:{n}: duplicate identifier {rid}")
        ids.add(rid)
        if "title" in obj:
            title = obj.get("title")
            title_text = " ".join(title) if isinstance(title, list) else str(title or "")
            if "synthetic" not in title_text.lower():
                raise SampleError(f"{path}:{n}: synthetic work samples must say 'Synthetic' in the title")
        count += 1
    for oa_id in OPENALEX_ID_RE.findall(text):
        if not SYNTHETIC_OPENALEX_RE.fullmatch(oa_id):
            raise SampleError(f"{path}: OpenAlex ID {oa_id} is outside the synthetic zero-padded range")
    check_synthetic_identifiers(text, path)
    return count


def parse_orcid_record(path_or_bytes, label):
    try:
        if isinstance(path_or_bytes, bytes):
            root = ET.fromstring(path_or_bytes)
        else:
            root = ET.parse(path_or_bytes).getroot()
    except ET.ParseError as exc:
        raise SampleError(f"{label}: XML is not well formed: {exc}")
    if local(root.tag) != "record":
        raise SampleError(f"{label}: root element is {root.tag!r}, expected a record element")
    return root


def check_orcid_dir(path):
    if not os.path.isdir(path):
        raise SampleError(f"{path}: expected a directory of per-record XML files")
    count = 0
    for name in sorted(os.listdir(path)):
        if not name.endswith(".xml"):
            raise SampleError(f"{path}: unexpected non-XML file {name}")
        full = os.path.join(path, name)
        raw = open(full, "rb").read()
        text = raw.decode("utf-8")
        if SYNTHETIC_MARKER not in text:
            raise SampleError(f"{full}: missing '{SYNTHETIC_MARKER}' marker comment")
        reject_entity_declarations(text, full)
        root = parse_orcid_record(raw, full)
        record = minimize_orcid_root(root)
        if name != record["orcid"] + ".xml":
            raise SampleError(f"{full}: file name does not match the record iD {record['orcid']}")
        check_synthetic_identifiers(text, full)
        count += 1
    return count


def cmd_check_sample(args):
    fmt, path = args.format, args.path
    if fmt == "dblp-xml":
        count = check_dblp_xml(path)
    elif fmt == "crossref-jsonl":
        count = check_jsonl(path, "DOI")
    elif fmt == "openalex-jsonl":
        count = check_jsonl(path, "id")
    elif fmt == "orcid-xml-dir":
        count = check_orcid_dir(path)
    else:
        raise SampleError(f"unknown sample format {fmt}")
    if count > MAX_SAMPLE_RECORDS:
        raise SampleError(f"{path}: {count} records exceeds the sample ceiling {MAX_SAMPLE_RECORDS}")
    if args.records is not None and count != args.records:
        raise SampleError(f"{path}: manifest declares {args.records} records, found {count}")
    print(f"OK {fmt} {path} records={count}")


# --------------------------------------------------------------------------- orcid

def text_of(elem, *path):
    node = elem
    for name in path:
        if node is None:
            return None
        node = next((c for c in node if local(c.tag) == name), None)
    if node is None or node.text is None:
        return None
    value = node.text.strip()
    return value or None


def year_of(elem, date_name):
    # Only ASCII digits count. str.isdigit() accepts characters such as U+00B2 (superscript two)
    # that int() rejects, which used to abort the whole run on one bad record.
    value = text_of(elem, date_name, "year")
    return int(value) if value and ASCII_YEAR_RE.fullmatch(value) else None


def minimize_orcid_root(root):
    ident = text_of(root, "orcid-identifier", "path")
    if not ident:
        raise SampleError("ORCID record lacks orcid-identifier/path")
    if not orcid_valid(ident):
        raise SampleError(f"ORCID record iD {ident} has an invalid check digit")
    person = next((c for c in root if local(c.tag) == "person"), None)
    out = {
        "orcid": ident,
        "given_names": text_of(person, "name", "given-names") if person is not None else None,
        "family_name": text_of(person, "name", "family-name") if person is not None else None,
        "credit_name": text_of(person, "name", "credit-name") if person is not None else None,
        "last_modified": text_of(root, "history", "last-modified-date"),
        "employments": [],
        "works": [],
    }
    for emp in root.iter():
        if local(emp.tag) != "employment-summary":
            continue
        org = next((c for c in emp if local(c.tag) == "organization"), None)
        dis = next((c for c in org if local(c.tag) == "disambiguated-organization"), None) if org is not None else None
        out["employments"].append({
            "organization_name": text_of(org, "name") if org is not None else None,
            "disambiguated_organization_id": text_of(dis, "disambiguated-organization-identifier") if dis is not None else None,
            "disambiguation_source": text_of(dis, "disambiguation-source") if dis is not None else None,
            "start_year": year_of(emp, "start-date"),
            "end_year": year_of(emp, "end-date"),
        })
    for ws in root.iter():
        if local(ws.tag) != "work-summary":
            continue
        ext = []
        ids = next((c for c in ws if local(c.tag) == "external-ids"), None)
        for eid in (ids if ids is not None else []):
            if local(eid.tag) != "external-id":
                continue
            ext.append({
                "type": text_of(eid, "external-id-type"),
                "value": text_of(eid, "external-id-value"),
                "relationship": text_of(eid, "external-id-relationship"),
            })
        out["works"].append({
            "title": text_of(ws, "title", "title"),
            "type": text_of(ws, "type"),
            "publication_year": year_of(ws, "publication-date"),
            "external_ids": ext,
        })
    return out


def iter_orcid_inputs(path):
    """Yield (label, xml_bytes). Supports a directory, .tar, or .tar.gz (tolerates truncation)."""
    if os.path.isdir(path):
        for name in sorted(os.listdir(path)):
            if name.endswith(".xml"):
                full = os.path.join(path, name)
                yield full, open(full, "rb").read()
        return
    try:
        with open_tolerant(path) as raw, tarfile.open(fileobj=raw, mode="r|") as tar:
            for member in tar:
                if not member.isfile() or not member.name.endswith(".xml"):
                    continue
                fh = tar.extractfile(member)
                if fh is None:
                    continue
                yield member.name, fh.read()
    except (EOFError, tarfile.ReadError, zlib.error, OSError):
        return  # truncated bounded download: stop at the last complete member


def cmd_orcid_minimize(args):
    limit = bounded(args.n)
    written = 0
    skipped = 0
    with open(args.out, "w", encoding="utf-8", newline="\n") as out:
        for label, raw in iter_orcid_inputs(args.input):
            if written >= limit:
                break
            if b"<!ENTITY" in raw:
                print(f"skip {label}: entity declarations are not allowed", file=sys.stderr)
                skipped += 1
                continue
            # One malformed record is skipped and counted; it never aborts the run.
            try:
                record = minimize_orcid_root(parse_orcid_record(raw, label))
            except (SampleError, ValueError, TypeError, AttributeError) as exc:
                print(f"skip {label}: {type(exc).__name__}: {exc}", file=sys.stderr)
                skipped += 1
                continue
            record["source_member"] = os.path.basename(label)
            out.write(json.dumps(record, sort_keys=True, ensure_ascii=False) + "\n")
            written += 1
    print(f"orcid-minimize wrote {written} records and skipped {skipped} to {args.out} (allowlist: {ORCID_KEEP_DOC})")


# --------------------------------------------------------------------------- extraction

def bounded(n):
    if n < 1 or n > MAX_SAMPLE_RECORDS:
        raise SampleError(f"record count must be between 1 and {MAX_SAMPLE_RECORDS}, got {n}")
    return n


DBLP_BOUNDARY_RE = re.compile(rb"<(" + b"|".join(t.encode() for t in DBLP_RECORD_TAGS) + rb")\b([^>]*)>")
DBLP_RECORD_BYTES_CAP = 8 * 1024 * 1024
DBLP_READ_CHUNK = 1 << 20


def iter_dblp_records(path, counters=None):
    """Yield (tag, start_tag_attributes, record_bytes) for every DBLP record element, streaming.

    Record boundaries are found in the byte stream, not per line: in the real dump a closing tag
    and the next opening tag often share a line ('</incollection><incollection ...>'). Records do
    not nest. A final record cut off by a byte-range prefix is dropped (counted as
    truncated_final_record). A record above DBLP_RECORD_BYTES_CAP fails closed.
    """
    stream = open_tolerant(path)
    buf = bytearray()
    pos = 0
    eof = False
    try:
        while True:
            m = DBLP_BOUNDARY_RE.search(buf, pos)
            if m is None:
                if eof:
                    return
                # Keep everything from the last '<' on: a start tag cut by the chunk boundary
                # (attributes make it longer than any fixed tail) is completed by the next read.
                lt = buf.rfind(b"<", pos)
                buf = bytearray(buf[lt:]) if lt >= 0 else bytearray()
                pos = 0
                chunk = stream.read(DBLP_READ_CHUNK)
                if not chunk:
                    eof = True
                buf += chunk
                continue
            tag = m.group(1)
            end_tag = b"</" + tag + b">"
            e = buf.find(end_tag, m.end())
            while e < 0 and not eof:
                if len(buf) - m.start() > DBLP_RECORD_BYTES_CAP:
                    raise SampleError(f"a {tag.decode()} record exceeds {DBLP_RECORD_BYTES_CAP} bytes; refusing (fail closed)")
                chunk = stream.read(DBLP_READ_CHUNK)
                if not chunk:
                    eof = True
                    break
                buf += chunk
                e = buf.find(end_tag, m.end())
            if e < 0:
                if counters is not None:
                    counters["truncated_final_record"] = counters.get("truncated_final_record", 0) + 1
                return
            stop = e + len(end_tag)
            yield tag.decode(), bytes(m.group(2)), bytes(buf[m.start():stop])
            pos = stop
            if pos > DBLP_READ_CHUNK:
                del buf[:pos]
                pos = 0
    finally:
        stream.close()


def _real(path):
    """Canonical comparison form: symlinks, junctions, 8.3 short names, and '..' resolved."""
    return os.path.normcase(os.path.realpath(path))


def path_is_under(path, root):
    p, r = _real(path), _real(root)
    return p.startswith(r.rstrip(os.sep) + os.sep)


def parse_key_prefixes(text):
    """Comma-separated dblp key prefixes. Empty text means no filter (every record)."""
    if not text:
        return []
    prefixes = text.split(",")
    if len(prefixes) > DBLP_MAX_KEY_PREFIXES:
        raise SampleError(f"at most {DBLP_MAX_KEY_PREFIXES} key prefixes, got {len(prefixes)}")
    for p in prefixes:
        if not DBLP_KEY_PREFIX_RE.fullmatch(p):
            raise SampleError(f"key prefix {p!r} must be 1 to 64 of A-Z a-z 0-9 / _ . -")
    if len(set(prefixes)) != len(prefixes):
        raise SampleError(f"duplicate key prefix in {text!r}")
    return prefixes


def dblp_extract_limit(n, out):
    """Second, independent guard (make-samples.sh checks first): the cap follows the real path."""
    if os.path.islink(out):
        raise SampleError(f"{out} is a symbolic link; refusing to write through it")
    if path_is_under(out, SAMPLES_DIR) or _real(out) == _real(SAMPLES_DIR):
        raise SampleError(f"{out} resolves into datasets/samples/ (committed synthetic samples); refusing")
    if n < 1 or n > DBLP_DATA_DIR_MAX_RECORDS:
        raise SampleError(f"record count must be between 1 and {DBLP_DATA_DIR_MAX_RECORDS}, got {n}")
    if n > MAX_SAMPLE_RECORDS and not path_is_under(out, DATA_DIR):
        raise SampleError(
            f"record count {n} is above {MAX_SAMPLE_RECORDS}; that is allowed only when the output resolves "
            f"under {DATA_DIR} (git-ignored), and {out} resolves to {os.path.realpath(out)}")
    return n


DBLP_KEY_ATTR_RE = re.compile(rb'\skey\s*=\s*"([^"]*)"')
DBLP_AUTHOR_RE = re.compile(rb"<author[\s>]")
DBLP_DOI_EE_RE = re.compile(rb"<ee(?:\s[^>]*)?>\s*https?://(?:dx\.)?doi\.org/", re.IGNORECASE)
DBLP_XML_HEADER = (
    b'<?xml version="1.0" encoding="ISO-8859-1"?>\n<!DOCTYPE dblp SYSTEM "dblp.dtd">\n'
    b"<!-- Extracted locally by datasets/scripts/make-samples.sh. NOT for commit without human review. -->\n"
    b"<dblp>\n"
)
DBLP_XML_FOOTER = b"</dblp>\n"


def cmd_dblp_extract(args):
    prefixes = parse_key_prefixes(args.key_prefixes)
    limit = dblp_extract_limit(args.n, args.out)
    counters = {}
    scanned = kept = with_doi = max_authors = without_key = 0
    by_prefix = {p: 0 for p in prefixes}
    by_type = {}
    authors_hist = {"0": 0, "1": 0, "2": 0, "3": 0, "4plus": 0}
    out_dir = os.path.dirname(os.path.abspath(args.out))
    if not os.path.isdir(out_dir):
        raise SampleError(f"output directory {out_dir} does not exist")
    # Write to a fresh temporary file in the output directory (O_EXCL), then rename it over the
    # output: a symlink planted at the output path is replaced, never written through.
    fd, tmp = tempfile.mkstemp(prefix=".dblp-extract.", suffix=".tmp", dir=out_dir)
    stop_reason = "end-of-input"
    try:
        with os.fdopen(fd, "wb") as out:
            out.write(DBLP_XML_HEADER)
            for tag, attrs, rec in iter_dblp_records(args.input, counters):
                scanned += 1
                if prefixes:
                    m = DBLP_KEY_ATTR_RE.search(attrs)
                    if m is None:
                        without_key += 1
                        continue
                    key = m.group(1).decode("latin-1")
                    hit = next((p for p in prefixes if key.startswith(p)), None)
                    if hit is None:
                        continue
                    by_prefix[hit] += 1  # a key matching several prefixes counts for the first one given
                out.write(rec + b"\n")
                kept += 1
                by_type[tag] = by_type.get(tag, 0) + 1
                n_auth = len(DBLP_AUTHOR_RE.findall(rec))
                max_authors = max(max_authors, n_auth)
                authors_hist[str(n_auth) if n_auth < 4 else "4plus"] += 1
                if DBLP_DOI_EE_RE.search(rec):
                    with_doi += 1
                if kept >= limit:
                    stop_reason = "n-reached"
                    break
            out.write(DBLP_XML_FOOTER)
        os.replace(tmp, args.out)
    except BaseException:
        if os.path.exists(tmp):
            os.unlink(tmp)
        raise
    if stop_reason == "end-of-input" and counters.get("truncated_final_record"):
        stop_reason = "end-of-truncated-input"
    stats = [
        ("records_scanned", scanned), ("records_kept", kept), ("stop_reason", stop_reason),
        ("truncated_final_record", counters.get("truncated_final_record", 0)),
        ("records_without_key_skipped", without_key),
        ("records_with_doi_ee", with_doi), ("max_authors_per_record", max_authors),
    ]
    stats += [(f"kept_by_prefix.{p}", c) for p, c in by_prefix.items()]
    stats += [(f"kept_by_type.{t}", by_type[t]) for t in sorted(by_type)]
    stats += [(f"records_with_authors.{k}", v) for k, v in authors_hist.items()]
    for k, v in stats:
        print(f"STAT {k}={v}")
    print(f"dblp-extract wrote {kept} records (scanned {scanned}) to {args.out}")


def cmd_dblp_check_xml(args):
    """Strict streaming parse. Entities come only from dblp.dtd beside the file; nothing else is
    loaded (no network, no other external entity). An entity that the DTD does not define fails."""
    path = args.path
    dtd = os.path.join(os.path.dirname(os.path.abspath(path)), "dblp.dtd")
    if not os.path.isfile(dtd):
        raise SampleError(f"{path}: dblp.dtd not found beside the file; entities cannot be resolved")
    prefixes = parse_key_prefixes(args.key_prefixes)
    with open(path, "rb") as fh:
        head = fh.read(256)
    if not head.startswith(b'<?xml version="1.0" encoding="ISO-8859-1"?>'):
        raise SampleError(f"{path}: expected the DBLP XML declaration with ISO-8859-1 encoding")
    st = {"depth": 0, "root": None, "records": 0, "doctype": None, "keys": set()}
    parser = xml.parsers.expat.ParserCreate()
    parser.SetParamEntityParsing(xml.parsers.expat.XML_PARAM_ENTITY_PARSING_ALWAYS)

    def ext_ref(context, base, system_id, public_id):
        if context is not None or system_id != "dblp.dtd":
            raise SampleError(f"{path}: external entity {system_id!r} refused (only the dblp.dtd subset is loaded)")
        sub = parser.ExternalEntityParserCreate(context)
        with open(dtd, "rb") as dfh:
            sub.ParseFile(dfh)
        return 1

    def doctype(name, system_id, public_id, has_internal_subset):
        if has_internal_subset:
            raise SampleError(f"{path}: internal DTD subset is not allowed")
        st["doctype"] = (name, system_id)

    def skipped(name, is_parameter_entity):
        raise SampleError(f"{path}: entity &{name}; is not defined by dblp.dtd")

    def start(name, attrs):
        st["depth"] += 1
        if st["depth"] == 1:
            st["root"] = name
        elif st["depth"] == 2:
            if name not in DBLP_RECORD_TAGS:
                raise SampleError(f"{path}: unexpected record element {name!r}")
            key = attrs.get("key")
            if not key:
                raise SampleError(f"{path}: a {name} record has no key")
            if key in st["keys"]:
                raise SampleError(f"{path}: duplicate record key {key}")
            st["keys"].add(key)
            if prefixes and not any(key.startswith(p) for p in prefixes):
                raise SampleError(f"{path}: record key {key!r} does not start with any of {prefixes}")
            st["records"] += 1

    def end(name):
        st["depth"] -= 1

    parser.ExternalEntityRefHandler = ext_ref
    parser.StartDoctypeDeclHandler = doctype
    parser.SkippedEntityHandler = skipped
    parser.StartElementHandler = start
    parser.EndElementHandler = end
    try:
        with open(path, "rb") as fh:
            parser.ParseFile(fh)
    except xml.parsers.expat.ExpatError as exc:
        raise SampleError(f"{path}: XML is not well formed: {exc}")
    if st["doctype"] != ("dblp", "dblp.dtd"):
        raise SampleError(f"{path}: expected <!DOCTYPE dblp SYSTEM \"dblp.dtd\">, got {st['doctype']}")
    if st["root"] != "dblp":
        raise SampleError(f"{path}: root element is {st['root']!r}, expected 'dblp'")
    if args.records is not None and st["records"] != args.records:
        raise SampleError(f"{path}: expected {args.records} records, found {st['records']}")
    print(f"OK dblp-check-xml {path} records={st['records']} (entities resolved from {dtd})")


def cmd_jsonl_extract(args):
    limit = bounded(args.n)
    keep = [f for f in args.keep_fields.split(",") if f] if args.keep_fields else None
    written = 0
    with open(args.out, "w", encoding="utf-8", newline="\n") as out:
        for line in iter_lines_tolerant(args.input):
            if written >= limit:
                break
            try:
                obj = json.loads(line)
            except (json.JSONDecodeError, UnicodeDecodeError):
                continue
            if not isinstance(obj, dict):
                continue
            if keep is not None:
                obj = {k: obj[k] for k in keep if k in obj}
            out.write(json.dumps(obj, ensure_ascii=False) + "\n")
            written += 1
    print(f"jsonl-extract wrote {written} records to {args.out}")


def cmd_orcid_checksum(args):
    bad = [i for i in args.ids if not orcid_valid(i)]
    for i in args.ids:
        print(f"{i} {'valid' if i not in bad else 'INVALID'}")
    if bad:
        raise SampleError(f"{len(bad)} invalid ORCID iD(s)")


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("check-sample")
    c.add_argument("--format", required=True, choices=["dblp-xml", "crossref-jsonl", "openalex-jsonl", "orcid-xml-dir"])
    c.add_argument("--path", required=True)
    c.add_argument("--records", type=int)
    c.set_defaults(fn=cmd_check_sample)
    c = sub.add_parser("orcid-checksum")
    c.add_argument("ids", nargs="+")
    c.set_defaults(fn=cmd_orcid_checksum)
    c = sub.add_parser("dblp-check-xml")
    c.add_argument("--path", required=True)
    c.add_argument("--records", type=int)
    c.add_argument("--key-prefixes", default="")
    c.set_defaults(fn=cmd_dblp_check_xml)
    for name, fn in (("dblp-extract", cmd_dblp_extract), ("jsonl-extract", cmd_jsonl_extract), ("orcid-minimize", cmd_orcid_minimize)):
        c = sub.add_parser(name)
        c.add_argument("--in", dest="input", required=True)
        c.add_argument("--out", required=True)
        c.add_argument("--n", type=int, default=200)
        if name == "jsonl-extract":
            c.add_argument("--keep-fields", default="")
        if name == "dblp-extract":
            c.add_argument("--key-prefixes", default="")
        c.set_defaults(fn=fn)
    args = p.parse_args(argv)
    try:
        args.fn(args)
    except SampleError as exc:
        print(f"FAIL {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
