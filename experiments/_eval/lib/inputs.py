#!/usr/bin/env python3
"""inputs.py - input digests for local evaluation runs (Phase 16). Owner: experiment-engineer.

Standard library only. No network, no AWS.

USAGE
  python3 inputs.py digest <path> [--as file|tree|tree-sha256sum]
      Prints "<type> <sha256> <files> <bytes>" for a file or a directory (default type: file for a
      file, tree for a directory).
  python3 inputs.py verify --tsv <expected-inputs.tsv> --repo <dir> --out <file>
      Verifies every pinned input and writes the resolved table to --out. Exit 0 when every input
      matches its pin, 1 when any input is missing or differs (each problem on stderr), 2 on a
      usage or format error. Roots are taken from the environment: runs = SCHOLARCHAIN_LOCAL_RUNS_ROOT,
      evidence = SCHOLARCHAIN_EVIDENCE_ROOT, repo = --repo, datasets = <repo>/datasets/downloads.
      The output never contains an absolute path: each row names its root token and relative path.

DIGESTS
  file: sha256 of the file bytes.
  tree: the tree digest of scripts/lib/pipeline-common.sh sc_collect_tree, so a pin computed by the
        pipeline scripts and a pin computed here agree: every regular file under the directory at
        any depth, except names starting with "." (checksum sidecars), ordered by the byte order of
        the relative path; one line "<sha256> <bytes> <relative path>\\n" per file; the sha256 of the
        concatenated lines. A tree with no file is an error.
  tree-sha256sum: the sha256 of the output of `find . -type f | LC_ALL=C sort | xargs sha256sum`
        run inside the directory (dot files included, lines "<sha256>  ./<relative path>"). This is
        the form of the digests quoted in the Phase 16 plan (WO-16-P0), kept so those pins verify.

EXPECTED-INPUTS FORMAT (tab-separated, '#' comments, one header line)
  name  root  path  type  sha256  note
  name: [a-z][a-z0-9-]{1,63}; root: runs | evidence | repo | datasets; path: relative, no '..',
  no leading '/'; type: file | tree | tree-sha256sum; sha256: 64 lowercase hex; note: free text.
"""
import hashlib
import os
import re
import sys

ROOT_ENV = {"runs": "SCHOLARCHAIN_LOCAL_RUNS_ROOT", "evidence": "SCHOLARCHAIN_EVIDENCE_ROOT"}
HEADER = ["name", "root", "path", "type", "sha256", "note"]
NAME_RE = re.compile(r"^[a-z][a-z0-9-]{1,63}$")
SHA_RE = re.compile(r"^[0-9a-f]{64}$")
CHUNK = 1 << 20


def file_sha256(path):
    h = hashlib.sha256()
    n = 0
    with open(path, "rb") as f:
        while True:
            b = f.read(CHUNK)
            if not b:
                break
            h.update(b)
            n += len(b)
    return h.hexdigest(), n


def tree_files(root):
    """Relative paths of every regular file under root, skipping names that start with '.'."""
    out = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        for name in filenames:
            if name.startswith("."):
                continue
            full = os.path.join(dirpath, name)
            if os.path.isfile(full):
                out.append(os.path.relpath(full, root).replace(os.sep, "/"))
    out.sort(key=lambda p: p.encode("utf-8"))
    return out


def tree_digest(root):
    rels = tree_files(root)
    if not rels:
        raise ValueError("directory has no files")
    lines = []
    total = 0
    for rel in rels:
        sha, n = file_sha256(os.path.join(root, rel))
        total += n
        lines.append("%s %d %s\n" % (sha, n, rel))
    return hashlib.sha256("".join(lines).encode("utf-8")).hexdigest(), len(rels), total


def sha256sum_list_digest(root):
    """sha256 of `find . -type f | LC_ALL=C sort | xargs sha256sum` run inside root (dot files included)."""
    rels = []
    for dirpath, dirnames, filenames in os.walk(root):
        for name in filenames:
            full = os.path.join(dirpath, name)
            if os.path.isfile(full):
                rels.append("./" + os.path.relpath(full, root).replace(os.sep, "/"))
    if not rels:
        raise ValueError("directory has no files")
    rels.sort(key=lambda p: p.encode("utf-8"))
    lines = []
    total = 0
    for rel in rels:
        sha, n = file_sha256(os.path.join(root, rel[2:]))
        total += n
        lines.append("%s  %s\n" % (sha, rel))
    return hashlib.sha256("".join(lines).encode("utf-8")).hexdigest(), len(rels), total


def digest_as(path, kind):
    """Digest of path as the given input type (file, tree or tree-sha256sum)."""
    if kind == "file":
        if not os.path.isfile(path):
            raise FileNotFoundError("not a file")
        sha, n = file_sha256(path)
        return sha, 1, n
    if not os.path.isdir(path):
        raise FileNotFoundError("not a directory")
    return tree_digest(path) if kind == "tree" else sha256sum_list_digest(path)


def digest(path):
    if os.path.isdir(path):
        sha, files, total = tree_digest(path)
        return "tree", sha, files, total
    if os.path.isfile(path):
        sha, n = file_sha256(path)
        return "file", sha, 1, n
    raise FileNotFoundError(path)


def safe_rel(p):
    return bool(p) and not p.startswith("/") and ".." not in p.split("/") and "\\" not in p and "//" not in p


def read_expected(tsv):
    rows = []
    errors = []
    header_seen = False
    with open(tsv, encoding="utf-8") as f:
        for n, line in enumerate(f, 1):
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            cells = line.split("\t")
            if not header_seen:
                if cells != HEADER:
                    errors.append("%s:%d: header must be %s" % (tsv, n, "\t".join(HEADER)))
                header_seen = True
                continue
            if len(cells) != len(HEADER):
                errors.append("%s:%d: %d columns, expected %d" % (tsv, n, len(cells), len(HEADER)))
                continue
            r = dict(zip(HEADER, cells))
            if not NAME_RE.match(r["name"]):
                errors.append("%s:%d: bad name %r" % (tsv, n, r["name"]))
            if r["root"] not in ("runs", "evidence", "repo", "datasets"):
                errors.append("%s:%d: bad root %r" % (tsv, n, r["root"]))
            if not safe_rel(r["path"]):
                errors.append("%s:%d: unsafe path %r" % (tsv, n, r["path"]))
            if r["type"] not in ("file", "tree", "tree-sha256sum"):
                errors.append("%s:%d: bad type %r" % (tsv, n, r["type"]))
            if not SHA_RE.match(r["sha256"]):
                errors.append("%s:%d: bad sha256 %r" % (tsv, n, r["sha256"]))
            rows.append(r)
    if not header_seen:
        errors.append("%s: no header line" % tsv)
    names = [r["name"] for r in rows]
    if len(names) != len(set(names)):
        errors.append("%s: input names are not unique" % tsv)
    return rows, errors


def root_dir(token, repo):
    if token == "repo":
        return repo
    if token == "datasets":
        return os.path.join(repo, "datasets", "downloads")
    env = ROOT_ENV[token]
    v = os.environ.get(env, "")
    if not v:
        raise KeyError("%s is not set (needed for root %s)" % (env, token))
    if not os.path.isabs(v):
        raise KeyError("%s must be an absolute path" % env)
    return v


def verify(tsv, repo, out):
    rows, errors = read_expected(tsv)
    if errors:
        for e in errors:
            print("ERROR " + e, file=sys.stderr)
        return 2
    problems = []
    lines = ["\t".join(["name", "root", "path", "type", "expectedSha256", "actualSha256", "files", "bytes", "status"])]
    for r in rows:
        actual, files, total, status = "-", "0", "0", "ok"
        try:
            base = root_dir(r["root"], repo)
            actual, nfiles, nbytes = digest_as(os.path.join(base, r["path"]), r["type"])
            files, total = str(nfiles), str(nbytes)
            if actual != r["sha256"]:
                status = "MISMATCH"
                problems.append("%s: %s %s:%s has sha256 %s, pinned %s" % (r["name"], r["type"], r["root"], r["path"], actual, r["sha256"]))
        except (KeyError, FileNotFoundError, ValueError, OSError) as e:
            status = "MISSING"
            if isinstance(e, KeyError):
                msg = e.args[0]
            elif isinstance(e, OSError) and e.strerror:
                msg = e.strerror
            else:
                msg = str(e)
            problems.append("%s: %s %s:%s unavailable (%s)" % (r["name"], r["type"], r["root"], r["path"], msg))
        lines.append("\t".join([r["name"], r["root"], r["path"], r["type"], r["sha256"], actual, files, total, status]))
    with open(out, "x", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    for p in problems:
        print("ERROR " + p, file=sys.stderr)
    return 1 if problems else 0


def main(argv):
    if argv and argv[0] == "digest" and len(argv) in (2, 4):
        try:
            if len(argv) == 4:
                if argv[2] != "--as" or argv[3] not in ("file", "tree", "tree-sha256sum"):
                    print(__doc__, file=sys.stderr)
                    return 2
                kind = argv[3]
                sha, files, total = digest_as(argv[1], kind)
            else:
                kind, sha, files, total = digest(argv[1])
        except (FileNotFoundError, ValueError) as e:
            print("ERROR %s: %s" % (argv[1], e), file=sys.stderr)
            return 1
        print("%s %s %d %d" % (kind, sha, files, total))
        return 0
    if argv and argv[0] == "verify":
        opts = {}
        rest = argv[1:]
        while rest:
            if len(rest) < 2 or rest[0] not in ("--tsv", "--repo", "--out"):
                print(__doc__, file=sys.stderr)
                return 2
            opts[rest[0]] = rest[1]
            rest = rest[2:]
        if set(opts) != {"--tsv", "--repo", "--out"}:
            print(__doc__, file=sys.stderr)
            return 2
        return verify(opts["--tsv"], opts["--repo"], opts["--out"])
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
