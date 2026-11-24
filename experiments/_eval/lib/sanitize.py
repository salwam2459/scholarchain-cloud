#!/usr/bin/env python3
"""sanitize.py - keep local absolute paths out of raw evaluation output. Owner: experiment-engineer.

Standard library only.

USAGE
  python3 sanitize.py filter TOKEN=VALUE...
      Copies stdin to stdout, replacing every occurrence of each VALUE with <TOKEN>. Values are
      replaced longest first, so a nested path (a scratch directory under the home directory) gets
      its own token. Empty values are ignored. Used while a file is produced, never on a written file.
  python3 sanitize.py scan <dir> VALUE...
      Lists "<relative file>:<line>" for every line of every file under <dir> that contains one of
      the values (bytes comparison). Exit 0 when none is found, 1 when any is found, 2 on usage error.
"""
import os
import sys


def pairs(args):
    out = []
    for a in args:
        if "=" not in a:
            raise ValueError("expected TOKEN=VALUE, got %r" % a)
        k, v = a.split("=", 1)
        if v:
            out.append((k, v))
    out.sort(key=lambda kv: len(kv[1]), reverse=True)
    return out


def filter_stream(subs):
    for line in sys.stdin.buffer:
        for k, v in subs:
            line = line.replace(v.encode("utf-8"), ("<%s>" % k).encode("utf-8"))
        sys.stdout.buffer.write(line)
        sys.stdout.buffer.flush()


def scan(root, values):
    needles = [v.encode("utf-8") for v in values if v]
    hits = []
    for dirpath, _, files in os.walk(root):
        for name in sorted(files):
            p = os.path.join(dirpath, name)
            try:
                with open(p, "rb") as f:
                    for n, line in enumerate(f, 1):
                        if any(x in line for x in needles):
                            hits.append("%s:%d" % (os.path.relpath(p, root), n))
            except OSError as e:
                hits.append("%s:unreadable (%s)" % (os.path.relpath(p, root), e.strerror))
    return hits


def main(argv):
    if argv and argv[0] == "filter":
        try:
            subs = pairs(argv[1:])
        except ValueError as e:
            print("ERROR %s" % e, file=sys.stderr)
            return 2
        filter_stream(subs)
        return 0
    if len(argv) >= 2 and argv[0] == "scan":
        hits = scan(argv[1], argv[2:])
        for h in hits[:50]:
            print(h)
        if len(hits) > 50:
            print("... %d more" % (len(hits) - 50))
        return 1 if hits else 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
