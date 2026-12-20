import re, sys, collections
for cell in sys.argv[2:]:
    lines = open(f"target/checks/spike/{cell}/sbt.log", errors="replace").read().splitlines()
    c = collections.Counter()
    for i, l in enumerate(lines):
        if sys.argv[1] in l:
            seen = set()
            for f in lines[i:i + 45]:
                m = re.search(r"((?:services|db\.scalikejdbc|controllers|org\.intracer\.wmua)\.[\w.$]+)\(", f)
                if m and not re.search(r"Spec\b|Spec[.$]|TestData|Fixtures|TestDb|testkit|LockWaits|TestVoteWrites", m.group(1)):
                    seen.add(m.group(1))
            c.update(seen)
    print("==", cell, sys.argv[1])
    for k, v in c.most_common(12):
        print(f"{v:5d} {k}")
