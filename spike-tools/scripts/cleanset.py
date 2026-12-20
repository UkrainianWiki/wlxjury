#!/usr/bin/env python3
"""Specs that passed whole in every named cell: cleanset.py <out> <cell>..."""
import glob, sys
import xml.etree.ElementTree as ET
out, cells = sys.argv[1], sys.argv[2:]
ok = None
for c in cells:
    good = set()
    for x in glob.glob(f"target/checks/spike/{c}/test-reports/*.xml"):
        r = ET.parse(x).getroot()
        bad = any(tc.find("failure") is not None or tc.find("error") is not None for tc in r.iter("testcase"))
        if not bad and int(r.get("tests") or 0) > 0:
            good.add(r.get("name"))
    ok = good if ok is None else ok & good
    print(c, len(good))
open(out, "w").write("\n".join(sorted(ok)) + "\n")
print("clean in all:", len(ok))
