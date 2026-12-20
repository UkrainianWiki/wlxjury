#!/usr/bin/env python3
"""Re-classifies every cell's failures.tsv and by_cause (metrics.json, results.jsonl)."""
import collections, glob, json, os, sys
sys.path.insert(0, os.path.dirname(__file__))
from classify import classify
for f in glob.glob("target/checks/spike/*/failures.tsv"):
    rows = [l.rstrip("\n").split("\t") for l in open(f) if l.strip()]
    for r in rows:
        r[0] = classify(r[4], r[5] if len(r) > 5 else "")
    open(f, "w").write("".join("\t".join(r) + "\n" for r in rows))
    m = os.path.join(os.path.dirname(f), "metrics.json")
    if os.path.exists(m):
        d = json.load(open(m)); d["by_cause"] = dict(collections.Counter(r[0] for r in rows)); json.dump(d, open(m, "w"), indent=1)
recs = [json.loads(l) for l in open("target/checks/spike/results.jsonl")]
for r in recs:
    m = f"target/checks/spike/{r['name']}/metrics.json"
    if os.path.exists(m) and r.get("metrics") and r["metrics"].get("wall_s") == json.load(open(m)).get("wall_s"):
        r["metrics"]["by_cause"] = json.load(open(m))["by_cause"]
open("target/checks/spike/results.jsonl", "w").write("".join(json.dumps(r) + "\n" for r in recs))
