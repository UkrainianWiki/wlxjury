import re
def classify(msg, body):
    t = msg + " " + body
    if "Deadlock found" in t: return "deadlock"
    if "Lock wait timeout" in t: return "lock wait"
    if "Cannot add or update a child row" in t or "foreign key constraint fails" in t: return "row deleted under it"
    if "Duplicate entry" in t or "database exists" in t: return "fixed ids/keys"
    if "not clean after the cleanup" in t: return "cleanup guard"
    if "Connection is not available" in t: return "pool timeout"
    if "testkit.LogCapture" in t: return "LogCapture"
    if "SharedWikimedia" in t or "FakeWikimedia" in t: return "SharedWikimedia"
    if re.search(r"RoundImageCounts|RegionCountCache|CountryFilesCache", t): return "app caches"
    if msg.startswith("java.lang.Exception:") or msg.startswith("org.specs2"): return "assertion"
    return "other error"
