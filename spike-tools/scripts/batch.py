#!/usr/bin/env python3
"""Runs cells one after another, each alone on the lock: batch.py <cells-file>.
A line: <name> <cell.py args...>; '#' comments. Appends each cell's result to target/checks/spike/results.jsonl."""
import json, os, re, subprocess, sys, time

root = os.getcwd()
res_file = os.path.join(root, "target", "checks", "spike", "results.jsonl")
os.makedirs(os.path.dirname(res_file), exist_ok=True)
for line in open(sys.argv[1]):
    line = line.strip()
    if not line or line.startswith("#"):
        continue
    name, *args = line.split()
    gb = "10"
    for i, x in enumerate(args):
        if x == "--gb":
            gb = args[i + 1]; del args[i:i + 2]; break
    cmd = ["python3", "scripts/agent-check.py", "--lock", "--exclusive", "--run-gb", gb, "--timeout", "900", "--",
           "python3", ".superpowers/tmp/spike/cell.py", "--name", name] + args
    t0 = time.time()
    p = subprocess.run(cmd, capture_output=True, text=True)
    out = p.stdout + p.stderr
    logs = re.findall(r"target/checks/[\w.\-/]+\.log", out)
    result = None
    m = re.findall(r"SPIKE-RESULT (\{.*\})", out)
    if m:
        result = json.loads(m[-1])
    metrics = os.path.join(root, "target", "checks", "spike", name, "metrics.json")
    rec = {"name": name, "agent_check_rc": p.returncode, "log": logs[-1] if logs else None,
           "outer_wall_s": round(time.time() - t0, 1), "started": time.strftime("%H:%M:%S", time.localtime(t0))}
    if os.path.exists(metrics):
        rec["metrics"] = json.load(open(metrics))
    with open(res_file, "a") as f:
        f.write(json.dumps(rec) + "\n")
    short = result or {"rc": p.returncode}
    print(name, rec["log"], json.dumps(short), flush=True)
    if "LOCK OWNER GONE" in out or "STALE LOCK" in out:
        print("LOCK PROBLEM: stopping", out[-2000:], flush=True)
        sys.exit(75)
