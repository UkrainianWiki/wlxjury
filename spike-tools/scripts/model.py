#!/usr/bin/env python3
"""No-contention model of the spec set's fork time from one run's JUnit reports: model.py <cell> [forks...]

A spec's time = its overhead (suite time less its examples') + the makespan of its examples on T threads (in order,
each to the first free thread); a fork's = its JVM's start (uptime less the suites) + its specs on S workers.
Forks: the specs dealt by today's balancing (longest first to the least loaded), on their measured times."""
import glob, heapq, json, sys
import xml.etree.ElementTree as ET

cell = sys.argv[1]
specs = []
for x in glob.glob(f"target/checks/spike/{cell}/test-reports/*.xml"):
    r = ET.parse(x).getroot()
    ex = [float(tc.get("time") or 0) for tc in r.iter("testcase")]
    specs.append((r.get("name"), float(r.get("time") or 0), ex))
m = json.load(open(f"target/checks/spike/{cell}/metrics.json"))
uptime = max(m["fork_uptimes_s"])
suites = sum(s[1] for s in specs)
start = uptime - suites

def makespan(times, workers):
    if workers <= 1:
        return sum(times)
    h = [0.0] * workers
    for t in times:
        heapq.heappush(h, heapq.heappop(h) + t)
    return max(h)

def spec_time(s, t):
    name, total, ex = s
    over = max(total - sum(ex), 0)
    return over + makespan(ex, t)

def fork_time(group, t, s):
    return start + makespan([spec_time(x, t) for x in group], s)

def groups(n):
    g = [[] for _ in range(n)]; load = [0.0] * n
    for s in sorted(specs, key=lambda s: -s[1]):
        i = load.index(min(load)); g[i].append(s); load[i] += s[1]
    return g

print(f"{cell}: {len(specs)} specs, suites {suites:.1f} s, JVM start and rest {start:.1f} s, uptime {uptime:.1f} s")
print(f"longest specs: " + ", ".join(f"{n.split('.')[-1]} {t:.1f}" for n, t, _ in sorted(specs, key=lambda s: -s[1])[:6]))
print("| forks | specs in flight | examples in flight | modelled longest fork s |")
print("|---:|---:|---:|---:|")
for forks in [1, 2, 3, 5]:
    g = groups(forks)
    for s, t in [(1, 1), (1, 2), (1, 4), (1, 8), (1, 12), (2, 1), (4, 1), (8, 1), (12, 1), (4, 4), (4, 8), (8, 8)]:
        print(f"| {forks} | {s} | {t} | {max(fork_time(x, t, s) for x in g):.0f} |")
