#!/usr/bin/env python3
import subprocess
T = ".superpowers/tmp/spike/"
def tables(cells):
    return subprocess.run(["python3", T + "tables.py", cells], capture_output=True, text=True).stdout.strip()
body = open(T + "section-body.md").read()
body = body.replace("EXAMPLES_TABLE", tables("today-f1-a,e-f1-t1-p8-a,e-f1-t2-p2-a,e-f1-t2-p4-a,e-f1-t2-p8-a,e-f1-t4-p4-a,e-f1-t4-p8-a,e-f1-t4-p16-a,e-f1-t8-p8-a,e-f1-t8-p16-a,e-f1-t8-p32-a,e-f1-t12-p12-a,e-f1-t12-p24-a,e-f1-t12-p32-a"))
body = body.replace("SPECS_TABLE", tables("today-f1-a,s-f1-s2-p4-exclean,s-f1-s4-p8-exclean,s-f1-s4-p8-specclean,s-f1-s4-p8-a,s-f1-s8-p16-a,b-f1-s1-p8-a,b-f1-s2-p4-a,b-f1-s4-p8-a,b-f1-s8-p16-a,b-f1-s12-p24-a"))
body = body.replace("FORKS_TABLE", tables("today-f2-a,today-f3-a,today-f5-a,e-f2-t4-p8-a,e-f2-t8-p16-a,e-f3-t4-p8-a,b-f2-s4-p8-a,b-f3-s4-p8-a"))
body = body.replace("BASE_TABLE", tables("base14-today,base14-t1,base14-t4,base14-t12"))
body = body.replace("CI_SECTION", open(T + "section-ci.md").read().strip())
body = body.replace("AB_SECTION", open(T + "section-ab.md").read().strip())
section = open(T + "section-head.md").read().rstrip() + "\n" + body.rstrip() + "\n\n"
p = "docs/plans/2026-11-30-test-framework-evaluation.md"
s = open(p).read()
marker = "## 13. sbt 1.13 and Scala 2.13.18: results (2026-12-18)"
assert s.count(marker) == 1 and "### Parallel spike (2026-12-20)" not in s
s = s.replace(marker, section + marker)
open(p, "w").write(s)
print("inserted", len(section.splitlines()), "lines")
