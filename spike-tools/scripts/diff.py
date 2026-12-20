#!/usr/bin/env python3
"""Failures in <cell> that are not failures in <base>: diff.py <base> <cell>; prints counts by cause and spec."""
import collections, sys
def load(c):
    d = {}
    for l in open(f"target/checks/spike/{c}/failures.tsv"):
        f = l.rstrip("\n").split("\t")
        d[(f[1], f[2])] = (f[0], f[4][:160])
    return d
base, cell = load(sys.argv[1]), load(sys.argv[2])
only = {k: v for k, v in cell.items() if k not in base}
gone = [k for k in base if k not in cell]
print(f"{sys.argv[2]}: {len(cell)} failures, {len(only)} not in {sys.argv[1]}, {len(gone)} of its failures passed here")
print(collections.Counter(v[0] for v in only.values()).most_common())
by_spec = collections.defaultdict(list)
for (s, n), (c, m) in only.items():
    by_spec[s].append((c, m))
for s, l in sorted(by_spec.items(), key=lambda x: -len(x[1])):
    print(f"  {len(l):3d} {s}: " + "; ".join(sorted({f'{c}: {m[:90]}' for c, m in l}))[:400])
