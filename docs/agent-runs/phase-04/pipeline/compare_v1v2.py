# Compare an earlier v1 run with the v2 run.
# usage: python3 -I compare_v1v2.py <v1 output dir> <v1 run id> <v2 output dir> <v2 run id> [--map-labels]
# Per output directory (relative to each job root, excluding _reports and _SUCCESS): line counts and
# a hash of the sorted lines with run IDs replaced by RUN. With --map-labels, the v2 version labels
# are mapped back to the v1 labels first, so only content changes remain.
import gzip, hashlib, os, sys

V2_LABELS = [
    ("hadoop-source-normalization-v2+hadoop-normalization-v2", "hadoop-source-normalization-v1"),
    ("hadoop-normalization-v2", "hadoop-normalization-v1"),
]


def roots(out):
    r = {}
    for job in sorted(os.listdir(out)):
        for snap in os.listdir(os.path.join(out, job)):
            for rid in os.listdir(os.path.join(out, job, snap)):
                r[job] = os.path.join(out, job, snap, rid)
    return r


def read(p):
    op = gzip.open if p.endswith(".gz") else open
    with op(p, "rt", encoding="utf-8") as f:
        return f.read().splitlines()


def scan(out, rid, map_labels):
    tok = rid.replace(":", "-")
    dirs = {}
    for job, root in roots(out).items():
        for d, _, files in os.walk(root):
            rel = os.path.relpath(d, root)
            top = rel.split(os.sep)[0]
            if top == "_reports" or top.startswith("_empty-input"):
                continue
            for f in files:
                if f.startswith(("_", ".")):
                    continue
                for l in read(os.path.join(d, f)):
                    l = l.replace(rid, "RUN").replace(tok, "RUN")
                    if map_labels:
                        for a, b in V2_LABELS:
                            l = l.replace(a, b)
                    dirs.setdefault(f"{job}/{rel}", []).append(l)
    return {k: (len(v), hashlib.sha256("\n".join(sorted(v)).encode()).hexdigest()) for k, v in dirs.items()}


a = scan(sys.argv[1], sys.argv[2], False)
b = scan(sys.argv[3], sys.argv[4], "--map-labels" in sys.argv)
same = diff = 0
for k in sorted(set(a) | set(b)):
    if a.get(k) == b.get(k):
        same += 1
    else:
        diff += 1
        print(f"DIFF {k}: v1 lines={a.get(k, ('-',))[0]} v2 lines={b.get(k, ('-',))[0]}")
print(f"directories equal={same} differing={diff} (labels mapped: {'--map-labels' in sys.argv})")
