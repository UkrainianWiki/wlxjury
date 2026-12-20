#!/usr/bin/env python3
import json, re, sys
recs = {}
for l in open("target/checks/spike/results.jsonl"):
    r = json.loads(l); recs[r["name"]] = r
def row(n, label=None):
    r = recs.get(n)
    if not r or not r.get("metrics"): return f"| {label or n} | — |"
    m = r["metrics"]; pools = list(m["pool"].values())
    pk = max(int(p["peak_active"]) for p in pools); pend = max(int(p["peak_pending"]) for p in pools)
    avg = sum(float(p["avg_active"]) for p in pools)
    wait = sum(float(p["wait_total_ms"]) for p in pools); tmo = sum(int(p["timeouts"]) for p in pools)
    log = (r.get("log") or "").split("/")[-1].replace(".log", "")
    causes = ", ".join(f"{k} {v}" for k, v in sorted(m["by_cause"].items(), key=lambda x: -x[1]))
    ff = m["failures"] + m["errors"]
    forks = "/".join(str(round(x)) for x in sorted(m["fork_uptimes_s"]))
    return (f"| {label or n} (`{log}`) | {forks} | {ff} | {causes or '—'} | {m['peak_all_gb']} | "
            f"{m['run_cpu_s']:.0f} / {m['container_cpu_s']:.0f} / {m['others_cpu_s']:.0f} | {pk} / {avg:.2f} / {pend} | {wait/1000:.1f} s / {tmo} |")
hdr = ("| Cell (log) | Fork times s | Failed | Causes | Peak in all GB | CPU s: run / containers / others | Pool: peak active / avg active / peak waiting | Waits / timeouts |\n"
       "|---|---|---:|---|---:|---|---|---|")
for group in sys.argv[1:]:
    print(hdr)
    for n in group.split(","):
        print(row(n))
    print()
