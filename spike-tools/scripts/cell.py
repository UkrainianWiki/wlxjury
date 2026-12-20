#!/usr/bin/env python3
"""One cell of the parallel spike: sbt testOnly of the spec set with the trial properties, sampled.

Writes target/checks/spike/<name>/: metrics.json, failures.tsv, the forks' pool and spec-order files,
the JUnit reports, thread dumps on a stall. Prints one SPIKE-RESULT line.
"""
import argparse, json, os, re, resource, shutil, subprocess, sys, threading, time, glob
import xml.etree.ElementTree as ET

ap = argparse.ArgumentParser()
ap.add_argument("--name", required=True)
ap.add_argument("--forks", type=int, default=1)
ap.add_argument("--threads", type=int, default=1)
ap.add_argument("--specs", type=int, default=1)
ap.add_argument("--pool", type=int, default=8)
ap.add_argument("--cleanup", default="example")
ap.add_argument("--parallel", default="false")
ap.add_argument("--specset", default=".superpowers/tmp/spike/specset.txt")
ap.add_argument("--dump-after", type=int, default=400)
ap.add_argument("--today", action="store_true", help="no trial properties except the stats")
ap.add_argument("--full", action="store_true", help="the whole suite (sbt test), not the spec set")
ap.add_argument("--cpus", default=None, help="taskset CPU list for sbt and its forks (not the containers)")
a = ap.parse_args()

root = os.getcwd()
out = os.path.join(root, "target", "checks", "spike", a.name)
if os.path.exists(out):
    shutil.rmtree(out)
os.makedirs(out)
stats = os.path.join(out, "pool")
names = [l.strip() for l in open(a.specset) if l.strip()]

props = [f"-Dwlxjury.test.forks={a.forks}", "-Dwlxjury.test.recycle=off",
         f"-Dwlxjury.trial.stats={stats}"] + ([] if a.full else [f"-Dwlxjury.trial.specset={os.path.abspath(a.specset)}"])
if not a.today:
    props += [f"-Dwlxjury.trial.threads={a.threads}", f"-Dwlxjury.trial.specs={a.specs}",
              f"-Dwlxjury.trial.pool={a.pool}", f"-Dwlxjury.trial.cleanup={a.cleanup}",
              f"-Dwlxjury.trial.parallel={a.parallel}"]
env = dict(os.environ)
for k in ["COMMONS_USER", "COMMONS_PASSWORD", "SCALAWIKI_LOGIN", "SCALAWIKI_PASSWORD"]:
    env.pop(k, None)
cmd = ([ "taskset", "-c", a.cpus] if a.cpus else []) + ["sbt", "-J-Xmx3g", "-J-Dfile.encoding=UTF-8"] + props + [
    'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")', "test" if a.full else "testOnly " + " ".join(names)]

# --- sampling -------------------------------------------------------------------------------
def read(p):
    try:
        with open(p) as f:
            return f.read()
    except Exception:
        return ""

def host_cpu():
    f = read("/proc/stat").splitlines()[0].split()[1:]
    v = list(map(int, f))
    idle = v[3] + v[4]
    return (sum(v) - idle) / os.sysconf("SC_CLK_TCK")

def proc_cpu(pid):
    s = read(f"/proc/{pid}/stat")
    if not s:
        return 0.0
    f = s.rsplit(")", 1)[1].split()
    return (int(f[11]) + int(f[12])) / os.sysconf("SC_CLK_TCK")

def qemu_pid():
    for p in os.listdir("/proc"):
        if p.isdigit() and "qemu-system" in read(f"/proc/{p}/comm"):
            return int(p)
    return None

def children_map():
    m = {}
    for p in os.listdir("/proc"):
        if not p.isdigit():
            continue
        s = read(f"/proc/{p}/stat")
        if not s:
            continue
        f = s.rsplit(")", 1)[1].split()
        m.setdefault(int(f[1]), []).append(int(p))
    return m

def descendants(pid):
    m = children_map(); res = []; todo = [pid]
    while todo:
        x = todo.pop()
        for c in m.get(x, []):
            res.append(c); todo.append(c)
    return res

def rss_mb(pid):
    for l in read(f"/proc/{pid}/status").splitlines():
        if l.startswith("VmRSS:"):
            return int(l.split()[1]) / 1024
    return 0.0

state = {"peak_total": 0, "peak_sbt": 0, "fork_peaks": {}, "peak_containers_mb": 0, "container_cpu_pct_sum": 0.0,
         "container_samples": 0, "peak_forks_alive": 0, "dumps": 0}
stop = threading.Event()
started = time.time()
proc = None

def sampler():
    while not stop.is_set():
        if proc is not None:
            total = 0; forks = 0
            for p in [proc.pid] + descendants(proc.pid):
                cl = read(f"/proc/{p}/cmdline")
                if "java" not in read(f"/proc/{p}/comm") and "java" not in cl[:200]:
                    continue
                r = rss_mb(p); total += r
                if not ("xsbt.boot" in cl or "sbt-launch" in cl):
                    forks += 1
                    state["fork_peaks"][p] = max(state["fork_peaks"].get(p, 0), r)
                else:
                    state["peak_sbt"] = max(state["peak_sbt"], r)
            state["peak_total"] = max(state["peak_total"], total)
            state["peak_forks_alive"] = max(state["peak_forks_alive"], forks)
            el = time.time() - started
            if (state["dumps"] == 0 and el > a.dump_after) or (state["dumps"] == 1 and el > a.dump_after * 1.6):
                state["dumps"] += 1
                for p in descendants(proc.pid):
                    cl = read(f"/proc/{p}/cmdline")
                    if "java" in read(f"/proc/{p}/comm") and not ("xsbt.boot" in cl or "sbt-launch" in cl):
                        with open(os.path.join(out, f"threaddump-{state['dumps']}-{p}.txt"), "w") as f:
                            subprocess.run(["jcmd", str(p), "Thread.print"], stdout=f, stderr=subprocess.STDOUT)
        stop.wait(1.0)

def unit_mb(s):
    m = re.match(r"([\d.]+)\s*([KMG]i?B|B)", s.strip())
    if not m:
        return 0.0
    v = float(m.group(1)); u = m.group(2)
    return v * {"B": 1 / 1048576, "KiB": 1 / 1024, "KB": 1 / 1024, "MiB": 1, "MB": 1, "GiB": 1024, "GB": 1024}[u]

containers = {}  # id -> {"peak": MB, "cpu": s}

def docker_sampler():
    while not stop.is_set():
        try:
            r = subprocess.run(["docker", "--context", "default", "ps", "-q", "--no-trunc"],
                               capture_output=True, text=True, timeout=20)
            mem = 0.0
            for cid in r.stdout.split():
                base = f"/sys/fs/cgroup/system.slice/docker-{cid}.scope"
                cur = read(base + "/memory.current").strip()
                if not cur:
                    continue
                c = containers.setdefault(cid, {"peak": 0.0, "cpu": 0.0, "cpu0": None})
                pk = read(base + "/memory.peak").strip()
                c["peak"] = max(c["peak"], int(pk or cur) / 1048576)
                mem += int(cur) / 1048576
                for l in read(base + "/cpu.stat").splitlines():
                    if l.startswith("usage_usec"):
                        u = int(l.split()[1]) / 1e6
                        if c["cpu0"] is None:
                            c["cpu0"] = u
                        c["cpu"] = u
            state["peak_containers_mb"] = max(state["peak_containers_mb"], mem)
        except Exception:
            pass
        stop.wait(1.0)

qp = qemu_pid()
h0 = host_cpu(); q0 = proc_cpu(qp) if qp else 0.0
threading.Thread(target=sampler, daemon=True).start()
threading.Thread(target=docker_sampler, daemon=True).start()
log_path = os.path.join(out, "sbt.log")
with open(log_path, "w") as log:
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env, text=True, bufsize=1)
    for line in proc.stdout:
        sys.stdout.write(line); log.write(line)
    rc = proc.wait()
wall = time.time() - started
stop.set()
h1 = host_cpu(); q1 = proc_cpu(qp) if qp else 0.0
ru = resource.getrusage(resource.RUSAGE_CHILDREN)
run_cpu = ru.ru_utime + ru.ru_stime

# --- results ---------------------------------------------------------------------------------
text = read(log_path)
totals = re.findall(r"Total time: (\d+) s", text)
tests_line = re.findall(r"Passed: Total (\d+), Failed (\d+), Errors (\d+), Passed (\d+)(?:, Skipped (\d+))?", text)
failed_line = re.findall(r"Failed: Total (\d+), Failed (\d+), Errors (\d+), Passed (\d+)(?:, Skipped (\d+))?", text)
reports = os.path.join(root, "target", "test-reports")
rep_out = os.path.join(out, "test-reports"); os.makedirs(rep_out)
failures = []; total = fails = errs = skipped = 0
for x in glob.glob(os.path.join(reports, "TEST-*.xml")):
    if os.path.getmtime(x) < started:
        continue
    shutil.copy(x, rep_out)
    try:
        t = ET.parse(x).getroot()
    except Exception:
        continue
    for tc in t.iter("testcase"):
        total += 1
        for kind in ("failure", "error"):
            for e in tc.findall(kind):
                if kind == "failure": fails += 1
                else: errs += 1
                msg = (e.get("message") or "").replace("\n", " ")[:400]
                body = (e.text or "")
                failures.append((tc.get("classname"), tc.get("name").replace("\n", " ")[:200], kind, msg,
                                 body.replace("\n", " | ")[:3000]))
        if tc.find("skipped") is not None:
            skipped += 1

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from classify import classify

with open(os.path.join(out, "failures.tsv"), "w") as f:
    for c, n, k, m, b in failures:
        f.write("\t".join([classify(m, b), c or "", n or "", k, m, b]) + "\n")
by_cause = {}
for c, n, k, m, b in failures:
    by_cause[classify(m, b)] = by_cause.get(classify(m, b), 0) + 1
pool = {}
for p in sorted(glob.glob(os.path.join(stats, "fork-*-pool.txt"))):
    d = dict(l.rstrip("\n").split("\t", 1) for l in open(p) if "\t" in l)
    pool[d.get("fork", p)] = d
cc = state["container_samples"] or 1
res = {
    "name": a.name, "args": vars(a), "rc": rc, "wall_s": round(wall, 1),
    "sbt_total_times": totals, "tests": total, "failures": fails, "errors": errs, "skipped": skipped,
    "by_cause": by_cause, "failed_specs": sorted({c for c, *_ in failures}),
    "peak_rss_total_mb": round(state["peak_total"]), "peak_rss_sbt_mb": round(state["peak_sbt"]),
    "fork_peaks_mb": sorted(round(v) for v in state["fork_peaks"].values()),
    "peak_containers_mb": round(state["peak_containers_mb"]),
    "peak_all_gb": round((state["peak_total"] + state["peak_containers_mb"]) / 1024, 2),
    "run_cpu_s": round(run_cpu, 1), "host_busy_cpu_s": round(h1 - h0, 1), "vm_cpu_s": round(q1 - q0, 1),
    "others_cpu_s": round((h1 - h0) - run_cpu - (q1 - q0) - sum(c["cpu"] for c in containers.values()), 1),
    "container_cpu_s": round(sum(c["cpu"] for c in containers.values()), 1),
    "container_peaks_mb": sorted(round(c["peak"]) for c in containers.values()),
    "fork_uptimes_s": sorted(float(d.get("uptime_s", 0)) for d in pool.values()),
    "pool": {k: {x: d.get(x) for x in ["peak_active", "avg_active", "avg_active_when_busy", "peak_pending", "avg_pending",
                                       "share_with_pending", "acquisitions", "wait_total_ms", "wait_max_ms",
                                       "waits_over_10ms", "waits_over_100ms", "timeouts", "usage_total_s",
                                       "active_histogram"]} for k, d in pool.items()},
    "dumps": state["dumps"],
}
json.dump(res, open(os.path.join(out, "metrics.json"), "w"), indent=1)
print("SPIKE-RESULT " + json.dumps({k: res[k] for k in ["name", "rc", "wall_s", "sbt_total_times", "tests", "failures",
      "errors", "by_cause", "peak_all_gb", "run_cpu_s", "container_cpu_s", "vm_cpu_s", "others_cpu_s", "fork_uptimes_s", "dumps"]}))
for k, d in res["pool"].items():
    print(f"SPIKE-POOL fork {k}: " + json.dumps(d))
sys.exit(rc)
