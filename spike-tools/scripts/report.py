#!/usr/bin/env python3
"""Tabulates target/checks/spike/results.jsonl (latest record per cell name): report.py [name-regex]"""
import json, re, sys

recs = {}
for l in open("target/checks/spike/results.jsonl"):
    r = json.loads(l)
    recs[r["name"]] = r
pat = re.compile(sys.argv[1]) if len(sys.argv) > 1 else None
print("| cell | log | sbt testOnly s | longest fork s | tests | fail+err | causes | peak all GB (sbt, forks, containers MB) | CPU s run / containers / others | pool peak act / avg act / peak pend | wait total ms / max ms / >10ms |")
print("|---|---|---:|---:|---:|---:|---|---|---|---|---|")
for n, r in recs.items():
    if pat and not pat.search(n):
        continue
    m = r.get("metrics")
    if not m:
        print(f"| {n} | {r.get('log')} | no metrics (rc {r['agent_check_rc']}) |"); continue
    pools = m["pool"].values()
    def mx(k, f=float):
        v = [f(p[k]) for p in pools if p.get(k) not in (None, "")]
        return max(v) if v else 0
    def sm(k):
        return sum(float(p[k]) for p in pools if p.get(k) not in (None, ""))
    avg = sum(float(p["avg_active"]) for p in pools)
    log = (r.get("log") or "").split("/")[-1].replace(".log", "")
    causes = ", ".join(f"{k} {v}" for k, v in sorted(m["by_cause"].items(), key=lambda x: -x[1]))
    t = m["sbt_total_times"][-1] if m["sbt_total_times"] else "-"
    print(f"| {n} | `{log}` | {t} | {max(m['fork_uptimes_s'] or [0]):.0f} | {m['tests']} | {m['failures'] + m['errors']} | {causes} | "
          f"{m['peak_all_gb']} ({m['peak_rss_sbt_mb']}, {'/'.join(map(str, m['fork_peaks_mb']))}, {m['peak_containers_mb']}) | "
          f"{m['run_cpu_s']:.0f} / {m['container_cpu_s']:.0f} / {m['others_cpu_s']:.0f} | "
          f"{mx('peak_active', int)} / {avg:.2f} / {mx('peak_pending', int)} | {sm('wait_total_ms'):.0f} / {mx('wait_max_ms'):.0f} / {sm('waits_over_10ms'):.0f} |")
