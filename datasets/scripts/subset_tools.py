#!/usr/bin/env python3
"""ScholarChain bounded DOI-driven subset tools. Owner: dataset-engineer.

Offline helpers for extract-dblp-doi-slice.sh and fetch-{openalex,crossref,orcid}-subset.sh.
This module never opens a network connection: all HTTP requests are made by curl from
datasets/scripts/lib.sh (ds_net_api_get), so the validator's PATH shims see every call.
Standard library only. Run in isolated mode (python3 -I).

Subcommands
  dblp-doi-slice     Stream a local dblp.xml.gz (never unpacked to disk) and write the DOI slice
                     defined by a deterministic rule (see datasets/schemas/doi-subsets.md).
  api-plan           Turn a slice DOI list into a request plan (item, key, URL) for one source.
  check-api-json     Validate one OpenAlex or Crossref response and store the record.
  orcid-collect      Collect ORCID iDs reachable from the slice (DBLP author attributes, OpenAlex
                     authorships, Crossref authors) and write the ORCID request plan.
  orcid-api-minimize Reduce one ORCID public API record (XML) to the privacy allowlist.
  assemble           Write the source JSON Lines file (plan order, latest state per item).

All input (XML, JSON, API responses) is untrusted data and is never executed or interpreted as
instructions.
"""

import argparse
import hashlib
import json
import os
import re
import sys
import urllib.parse

sys.dont_write_bytecode = True  # never leave __pycache__ under datasets/scripts
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sample_tools  # noqa: E402  (same trusted directory: datasets/scripts)

SampleError = sample_tools.SampleError

# Hard ceilings. The shell wrappers enforce the same numbers before calling these tools; the
# Python side enforces them again so that no caller can bypass them.
SLICE_DOIS_CEILING = 10000
SCAN_RECORDS_CEILING = 20000000
ORCID_CANDIDATES_CEILING = 2000
MIN_AUTHORS_CEILING = 100
READ_CHUNK = 1 << 20

# Every DBLP record element is scanned for its boundaries by sample_tools.iter_dblp_records (so
# that a non-selected record is skipped as a whole); only DEFAULT_TYPES (or --types) are selected.
DEFAULT_TYPES = ("article", "inproceedings", "incollection", "book", "proceedings",
                 "phdthesis", "mastersthesis")
KEY_RE = re.compile(rb'\skey="([^"]*)"')
YEAR_RE = re.compile(rb"<year>([0-9]{4})</year>")
AUTHOR_RE = re.compile(rb"<author[\s>]")
AUTHOR_ORCID_RE = re.compile(rb'<author\b[^>]*\sorcid="([^"]*)"')
EE_RE = re.compile(rb"<ee\b[^>]*>(.*?)</ee>", re.S)
DOI_URL_RE = re.compile(r"^https?://(?:dx\.)?doi\.org/(.+)$", re.I)
DOI_SHAPE_RE = re.compile(r"^10\.[0-9]{4,9}/[\x21-\x7e]+$")
XML_ENTITIES = {"&amp;": "&", "&lt;": "<", "&gt;": ">", "&quot;": '"', "&apos;": "'"}
OTHER_ENTITY_RE = re.compile(r"&(?!amp;|lt;|gt;|quot;|apos;)[A-Za-z0-9#]+;")
KEY_PREFIX_RE = re.compile(r"^[A-Za-z0-9/_-]*$")
ORCID_IN_TEXT_RE = re.compile(r"([0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X])")

ENDPOINTS = {
    # URL templates. Contact parameters are never part of a plan; lib.sh adds one at request time
    # only when SCHOLARCHAIN_API_CONTACT is set, and it is never written to disk.
    "openalex": "https://api.openalex.org/works/doi:{doi}",
    "crossref": "https://api.crossref.org/works/{doi}",
    "orcid": "https://pub.orcid.org/v3.0/{orcid}/record",
}


def die(msg):
    raise SampleError(msg)


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(READ_CHUNK), b""):
            h.update(chunk)
    return h.hexdigest()


def write_atomic(path, data):
    tmp = path + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(data)
    os.replace(tmp, path)


def read_kv(path):
    out = {}
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.rstrip("\n")
                if "=" in line:
                    k, v = line.split("=", 1)
                    out[k] = v
    return out


# --------------------------------------------------------------------------- DOI normalization

def doi_from_ee(raw):
    """Return (doi, reason). doi is lower case, XML-unescaped, percent-decoded, or None."""
    text = raw.decode("latin-1").strip()
    m = DOI_URL_RE.match(text)
    if not m:
        return None, "not-doi"
    value = m.group(1)
    if OTHER_ENTITY_RE.search(value):
        return None, "entity"
    for ent, ch in XML_ENTITIES.items():
        value = value.replace(ent, ch)
    if re.search(r"%[0-9A-Fa-f]{2}", value):
        value = urllib.parse.unquote(value)
    value = value.strip().lower()
    if not DOI_SHAPE_RE.match(value):
        return None, "invalid"
    return value, "ok"


# --------------------------------------------------------------------------- dblp-doi-slice

def cmd_dblp_doi_slice(args):
    n = args.n
    if not 1 <= n <= SLICE_DOIS_CEILING:
        die(f"--n must be between 1 and {SLICE_DOIS_CEILING}, got {n}")
    if not 1 <= args.max_scan_records <= SCAN_RECORDS_CEILING:
        die(f"--max-scan-records must be between 1 and {SCAN_RECORDS_CEILING}")
    if not 0 <= args.min_authors <= MIN_AUTHORS_CEILING:
        die(f"--min-authors must be between 0 and {MIN_AUTHORS_CEILING}")
    if not KEY_PREFIX_RE.match(args.key_prefix):
        die("--key-prefix may contain only letters, digits, '/', '_', and '-'")
    types = tuple(sorted(set(t for t in args.types.split(",") if t))) if args.types else DEFAULT_TYPES
    for t in types:
        if t not in sample_tools.DBLP_RECORD_TAGS:
            die(f"--types: unknown DBLP record element {t!r}")
    if not os.path.isfile(args.input):
        die(f"input not found: {args.input}")

    input_sha = sha256_file(args.input)
    rule = {
        "rule": "first-n-distinct-dois-in-document-order",
        "n": n,
        "types": ",".join(types),
        "min_authors": args.min_authors,
        "key_prefix": args.key_prefix,
        "max_scan_records": args.max_scan_records,
        "doi_source": "first <ee> link per record matching https?://(dx.)?doi.org/",
    }
    rule_text = json.dumps(rule, sort_keys=True)
    rule_id = hashlib.sha256(rule_text.encode()).hexdigest()[:10]
    slice_dir = os.path.join(args.out_root, f"dblp-sha256={input_sha[:16]}", f"n={n}_rule={rule_id}")
    sdir = os.path.join(slice_dir, "slice")
    prov_path = os.path.join(sdir, "slice.provenance")
    dois_path = os.path.join(sdir, "dois.tsv")
    orcid_path = os.path.join(sdir, "dblp-orcids.tsv")

    prev = read_kv(prov_path)
    if (prev.get("input_sha256") == input_sha and prev.get("rule_json") == rule_text
            and os.path.isfile(dois_path) and os.path.isfile(orcid_path)
            and prev.get("dois_sha256") == sha256_file(dois_path)
            and prev.get("dblp_orcids_sha256") == sha256_file(orcid_path)):
        print(f"slice already present and verified: {slice_dir}")
        print(f"slice_dir={slice_dir}")
        return

    c = {k: 0 for k in ("records_scanned", "records_selected_type", "records_below_min_authors",
                        "records_without_doi", "doi_entity_skipped", "doi_invalid_skipped",
                        "duplicate_doi_skipped", "dois_written", "dblp_orcid_links",
                        "dblp_orcid_invalid", "truncated_final_record")}
    rows, orcid_rows, seen = [], [], set()
    stop_reason = "end-of-input"
    last_key = ""
    for tag, attrs, rec in sample_tools.iter_dblp_records(args.input, c):
        if c["records_scanned"] >= args.max_scan_records:
            stop_reason = "max-scan-records"
            break
        c["records_scanned"] += 1
        km = KEY_RE.search(attrs)
        key = km.group(1).decode("latin-1") if km else ""
        last_key = key
        if tag not in types or not key.startswith(args.key_prefix):
            continue
        c["records_selected_type"] += 1
        n_authors = len(AUTHOR_RE.findall(rec))
        if n_authors < args.min_authors:
            c["records_below_min_authors"] += 1
            continue
        doi = None
        for ee in EE_RE.findall(rec):
            cand, why = doi_from_ee(ee)
            if cand:
                doi = cand
                break
            if why == "entity":
                c["doi_entity_skipped"] += 1
            elif why == "invalid":
                c["doi_invalid_skipped"] += 1
        if doi is None:
            c["records_without_doi"] += 1
            continue
        if doi in seen:
            c["duplicate_doi_skipped"] += 1
            continue
        seen.add(doi)
        ym = YEAR_RE.search(rec)
        rows.append((doi, key, tag, ym.group(1).decode() if ym else "", str(n_authors)))
        for position, orc in enumerate(AUTHOR_ORCID_RE.findall(rec), start=1):
            o = orc.decode("latin-1").strip()
            if sample_tools.orcid_valid(o):
                orcid_rows.append((doi, key, o))
                c["dblp_orcid_links"] += 1
            else:
                c["dblp_orcid_invalid"] += 1
        if len(rows) >= n:
            stop_reason = "n-reached"
            break
    c["dois_written"] = len(rows)

    os.makedirs(sdir, exist_ok=True)
    tsv = "doi\tdblp_key\trecord_type\tyear\tn_authors\n" + "".join("\t".join(r) + "\n" for r in rows)
    write_atomic(dois_path, tsv.encode("utf-8"))
    otsv = "doi\tdblp_key\torcid\n" + "".join("\t".join(r) + "\n" for r in orcid_rows)
    write_atomic(orcid_path, otsv.encode("utf-8"))
    lines = [
        f"input_file={os.path.basename(args.input)}",
        f"input_sha256={input_sha}",
        f"rule_id={rule_id}",
        f"rule_json={rule_text}",
        f"stop_reason={stop_reason}",
        f"last_scanned_key={last_key}",
    ] + [f"{k}={v}" for k, v in c.items()] + [
        f"dois_sha256={sha256_file(dois_path)}",
        f"dblp_orcids_sha256={sha256_file(orcid_path)}",
        "network_calls=none",
    ]
    write_atomic(prov_path, ("\n".join(lines) + "\n").encode("utf-8"))
    print(" ".join(f"{k}={v}" for k, v in c.items()) + f" stop_reason={stop_reason}")
    print(f"slice_dir={slice_dir}")


# --------------------------------------------------------------------------- api-plan

def read_slice_dois(path):
    out = []
    with open(path, encoding="utf-8") as fh:
        for i, line in enumerate(fh):
            line = line.rstrip("\n")
            if i == 0 and line.startswith("doi\t"):
                continue
            if not line:
                continue
            doi = line.split("\t", 1)[0]
            if not DOI_SHAPE_RE.match(doi):
                die(f"{path}:{i + 1}: not a normalized DOI: {doi!r}")
            out.append(doi)
    return out


def doi_key(doi):
    return hashlib.sha256(doi.encode("utf-8")).hexdigest()[:32]


def cmd_api_plan(args):
    if args.source not in ("openalex", "crossref"):
        die("api-plan --source must be openalex or crossref")
    dois = read_slice_dois(args.dois)
    if len(dois) > SLICE_DOIS_CEILING:
        die(f"{args.dois} lists {len(dois)} DOIs, above the ceiling {SLICE_DOIS_CEILING}")
    tmpl = ENDPOINTS[args.source]
    lines = []
    for doi in dois:
        url = tmpl.format(doi=urllib.parse.quote(doi, safe="/"))
        lines.append(f"{doi}\t{doi_key(doi)}\t{url}\n")
    write_atomic(args.out, "".join(lines).encode("utf-8"))
    print(f"plan_items={len(lines)}")


# --------------------------------------------------------------------------- check-api-json

def cmd_check_api_json(args):
    raw = open(args.input, "rb").read()
    try:
        obj = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        die(f"response is not JSON: {type(exc).__name__}")
    if not isinstance(obj, dict):
        die("response is not a JSON object")
    if args.source == "crossref":
        if obj.get("status") != "ok" or not isinstance(obj.get("message"), dict):
            die("Crossref response lacks status=ok and a message object")
        record = obj["message"]
    elif args.source == "openalex":
        if not str(obj.get("id", "")).startswith("https://openalex.org/"):
            die("OpenAlex response lacks an https://openalex.org/ id")
        record = obj
    else:
        die("check-api-json --source must be openalex or crossref")
    data = json.dumps(record, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    write_atomic(args.out, data)


def record_doi(source, record):
    if source == "crossref":
        return str(record.get("DOI") or "").lower()
    d = str(record.get("doi") or "").lower()
    return d[len("https://doi.org/"):] if d.startswith("https://doi.org/") else d


# --------------------------------------------------------------------------- orcid

def orcid_from_text(value):
    m = ORCID_IN_TEXT_RE.search(str(value or ""))
    return m.group(1) if m else None


def iter_jsonl(path):
    if not os.path.isfile(path):
        return
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            if line.strip():
                yield json.loads(line)


def cmd_orcid_collect(args):
    if not 1 <= args.max_candidates <= ORCID_CANDIDATES_CEILING:
        die(f"--max-candidates must be between 1 and {ORCID_CANDIDATES_CEILING}")
    sd = args.slice_dir
    dois = read_slice_dois(os.path.join(sd, "slice", "dois.tsv"))
    order = {d: i for i, d in enumerate(dois)}
    found = {}  # orcid -> [first_doi_index, first_doi, sources set]
    c = {"dblp": 0, "openalex": 0, "crossref": 0, "invalid_checksum": 0}

    def add(orcid, doi, source):
        if orcid is None:
            return
        if not sample_tools.orcid_valid(orcid):
            c["invalid_checksum"] += 1
            return
        c[source] += 1
        idx = order.get(doi, len(order))
        cur = found.get(orcid)
        if cur is None:
            found[orcid] = [idx, doi, {source}]
        else:
            cur[2].add(source)
            if idx < cur[0]:
                cur[0], cur[1] = idx, doi

    otsv = os.path.join(sd, "slice", "dblp-orcids.tsv")
    if os.path.isfile(otsv):
        with open(otsv, encoding="utf-8") as fh:
            for i, line in enumerate(fh):
                parts = line.rstrip("\n").split("\t")
                if i == 0 or len(parts) != 3:
                    continue
                add(parts[2], parts[0], "dblp")
    for env in iter_jsonl(os.path.join(sd, "openalex", "works.jsonl")):
        for a in (env.get("record") or {}).get("authorships") or []:
            add(orcid_from_text(((a or {}).get("author") or {}).get("orcid")), env.get("requested_doi"), "openalex")
    for env in iter_jsonl(os.path.join(sd, "crossref", "works.jsonl")):
        for a in (env.get("record") or {}).get("author") or []:
            add(orcid_from_text((a or {}).get("ORCID")), env.get("requested_doi"), "crossref")

    ranked = sorted(found.items(), key=lambda kv: (kv[1][0], kv[0]))
    os.makedirs(os.path.join(sd, "orcid"), exist_ok=True)
    rows = "orcid\tfirst_doi\tsources\n" + "".join(
        f"{o}\t{v[1]}\t{','.join(sorted(v[2]))}\n" for o, v in ranked)
    write_atomic(os.path.join(sd, "orcid", "orcids.tsv"), rows.encode("utf-8"))
    plan = "".join(f"{o}\t{o}\t{ENDPOINTS['orcid'].format(orcid=o)}\n" for o, _ in ranked[:args.max_candidates])
    write_atomic(os.path.join(sd, "orcid", "plan.tsv"), plan.encode("utf-8"))
    print(f"orcid_links_dblp={c['dblp']} orcid_links_openalex={c['openalex']} "
          f"orcid_links_crossref={c['crossref']} orcid_invalid_checksum={c['invalid_checksum']} "
          f"distinct_orcids={len(found)} orcid_candidates_planned={min(len(found), args.max_candidates)}")


def cmd_orcid_api_minimize(args):
    raw = open(args.input, "rb").read()
    if b"<!ENTITY" in raw or b"<!DOCTYPE" in raw:
        die("ORCID response contains a DOCTYPE or entity declaration; refusing")
    root = sample_tools.parse_orcid_record(raw, "orcid-api-response")
    record = sample_tools.minimize_orcid_root(root)
    if record["orcid"] != args.orcid:
        die(f"ORCID response is for {record['orcid']}, not the requested {args.orcid}")
    data = json.dumps(record, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    write_atomic(args.out, data)


# --------------------------------------------------------------------------- assemble

def cmd_assemble(args):
    latest = {}
    if os.path.isfile(args.status):
        with open(args.status, encoding="utf-8") as fh:
            for line in fh:
                p = line.rstrip("\n").split("\t")
                if len(p) >= 5:
                    latest[p[0]] = p
    counts = {"planned": 0, "ok": 0, "miss": 0, "error": 0, "pending": 0, "doi_mismatch": 0}
    out_lines = []
    with open(args.plan, encoding="utf-8") as fh:
        for line in fh:
            item, key, url = line.rstrip("\n").split("\t")
            counts["planned"] += 1
            st = latest.get(item)
            state = st[1] if st else "pending"
            if state == "ok":
                counts["ok"] += 1
            elif state == "miss":
                counts["miss"] += 1
                continue
            elif state == "pending":
                counts["pending"] += 1
                continue
            else:
                counts["error"] += 1
                continue
            rec_path = os.path.join(args.records, key + ".json")
            record = json.loads(open(rec_path, encoding="utf-8").read())
            env = {"source": args.source, "endpoint": url, "http_status": int(st[2]),
                   "retrieved_at_utc": st[4], "record": record}
            if args.source == "orcid":
                env["source"] = "orcid-public-api"
                env["requested_orcid"] = item
                env["privacy"] = "minimized to the allowlist in datasets/schemas/orcid.md"
            else:
                env["requested_doi"] = item
                env["doi_match"] = record_doi(args.source, record) == item
                if not env["doi_match"]:
                    counts["doi_mismatch"] += 1
            out_lines.append(json.dumps(env, ensure_ascii=False, sort_keys=True) + "\n")
    write_atomic(args.out, "".join(out_lines).encode("utf-8"))
    print(" ".join(f"{k}={v}" for k, v in counts.items()))


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    c = sub.add_parser("dblp-doi-slice")
    c.add_argument("--in", dest="input", required=True)
    c.add_argument("--out-root", required=True)
    c.add_argument("--n", type=int, required=True)
    c.add_argument("--min-authors", type=int, required=True)
    c.add_argument("--key-prefix", default="")
    c.add_argument("--types", default="")
    c.add_argument("--max-scan-records", type=int, required=True)
    c.set_defaults(fn=cmd_dblp_doi_slice)
    c = sub.add_parser("api-plan")
    c.add_argument("--source", required=True)
    c.add_argument("--dois", required=True)
    c.add_argument("--out", required=True)
    c.set_defaults(fn=cmd_api_plan)
    c = sub.add_parser("check-api-json")
    c.add_argument("--source", required=True)
    c.add_argument("--in", dest="input", required=True)
    c.add_argument("--out", required=True)
    c.set_defaults(fn=cmd_check_api_json)
    c = sub.add_parser("orcid-collect")
    c.add_argument("--slice-dir", required=True)
    c.add_argument("--max-candidates", type=int, required=True)
    c.set_defaults(fn=cmd_orcid_collect)
    c = sub.add_parser("orcid-api-minimize")
    c.add_argument("--orcid", required=True)
    c.add_argument("--in", dest="input", required=True)
    c.add_argument("--out", required=True)
    c.set_defaults(fn=cmd_orcid_api_minimize)
    c = sub.add_parser("assemble")
    c.add_argument("--source", required=True, choices=["openalex", "crossref", "orcid"])
    c.add_argument("--plan", required=True)
    c.add_argument("--status", required=True)
    c.add_argument("--records", required=True)
    c.add_argument("--out", required=True)
    c.set_defaults(fn=cmd_assemble)
    args = p.parse_args(argv)
    try:
        args.fn(args)
    except SampleError as exc:
        print(f"FAIL {exc}", file=sys.stderr)
        return 1
    except (OSError, ValueError, KeyError) as exc:
        print(f"FAIL {type(exc).__name__}: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
