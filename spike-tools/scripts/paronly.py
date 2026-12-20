#!/usr/bin/env python3
"""Parallel-only failures: in any of <cells> but not in <base>: paronly.py <out.tsv> <base> <cells...>"""
import collections, sys
def load(c):
    d = {}
    for l in open(f"target/checks/spike/{c}/failures.tsv"):
        f = l.rstrip("\n").split("\t")
        d[(f[1], f[2])] = (f[0], f[4][:200])
    return d
out, base, cells = sys.argv[1], load(sys.argv[2]), sys.argv[3:]
seen = {}
hits = collections.Counter()
for c in cells:
    for k, v in load(c).items():
        if k not in base:
            seen.setdefault(k, v); hits[k] += 1
with open(out, "w") as f:
    for (s, n), (cause, m) in sorted(seen.items()):
        f.write(f"{cause}\t{s}\t{n}\t{hits[(s, n)]}/{len(cells)}\t{m}\n")
print(len(seen), "parallel-only examples in", len({s for s, _ in seen}), "specs")
print(collections.Counter(v[0] for v in seen.values()).most_common())
bys = collections.defaultdict(collections.Counter)
for (s, n), (c, m) in seen.items():
    bys[s][c] += 1
for s, c in sorted(bys.items(), key=lambda x: -sum(x[1].values()))[:25]:
    print(f"  {sum(c.values()):3d} {s.split('.')[-1]}: {dict(c)}")
