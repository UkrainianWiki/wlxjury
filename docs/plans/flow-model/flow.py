#!/usr/bin/env python3
"""Pilot of the flow model plan (docs/plans/2026-12-04-flow-model.md): the round pages' flow as data.

    python3 docs/plans/flow-model/flow.py check [--model FILE]    # the model's rules, and the model against the views
    python3 docs/plans/flow-model/flow.py render [--model FILE]   # its report (diagrams, tables, findings) and walker
    python3 docs/plans/flow-model/flow.py compare FILE [FILE ...] # models side by side: pages, controls, clicks
    python3 docs/plans/flow-model/flow.py extract [VIEW ...] [--redirects]   # the views' links and forms, as built

The model is round-pages.toml (Python 3.11's tomllib). The views are read as text, not parsed: `extract` finds
every `routes.Controller.method` of a template, what it is part of (a link, a form), and whether its URL is wrapped
to carry the origin or the Rounds page's filter. Standard library only; run from the repository's root.
A model with `proposed = true` in its `[meta]` is a design, not the pages as built: it is not compared with the
views. The walker (a page to click through a model) is written to target/flow-model/, which git ignores.
"""
import html
import json
import re
import sys
import tomllib
from collections import defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent.parent
VIEWS = ROOT / "app" / "views"
CONTROLLERS = ROOT / "app" / "controllers"
MODEL = HERE / "round-pages.toml"
WALKER_TEMPLATE = HERE / "walker.template.html"
WALKER_DIR = ROOT / "target" / "flow-model"

ROUTE = re.compile(r"routes\.(\w+)\.(\w+)")
CARRIES_BOTH = re.compile(r"RoundOrigin\.link\(|\bonward\(|\bfrom[A-Z]\w*\(|\b(back|origin)\.addTo\(")
CARRIES_FILTER = re.compile(r"\.addTo\(")


# ----------------------------------------------------------------------------------------------- the views, as built

def enclosing(text, pos):
    """The headers (`@if(...)`, `case ... =>`, `else`) of the blocks open at `pos`: a brace scan, not a parser."""
    stack, start = [], 0
    for i, ch in enumerate(text[:pos]):
        if ch == "{":
            head = text[start:i].strip()
            stack.append(head.splitlines()[-1].strip()[-110:] if head else "")
            start = i + 1
        elif ch == "}":
            if stack:
                stack.pop()
            start = i + 1
    return [h for h in stack if re.search(r"@if|\bif ?\(|else|case |match", h)]


def element(line, col):
    """What the route reference at `col` of its line is part of."""
    before = line[:col]
    found = {"link": before.rfind("<a "), "form": max(before.rfind("<form"), before.rfind("form(")),
             "field": before.rfind("<input")}
    kind = max(found, key=found.get)
    if found[kind] < 0:
        return "def" if re.match(r"\s*@\w+(\([^)]*\))?\s*=", line) else "expr"
    return kind


def extract_views():
    rows = []
    for path in sorted(VIEWS.rglob("*.scala.html")):
        text = path.read_text(encoding="utf-8")
        offset = 0
        for n, line in enumerate(text.splitlines(keepends=True), 1):
            for m in ROUTE.finditer(line):
                if m.group(1) == "Assets":
                    continue
                tag = line[max(line.rfind("<", 0, m.start()), 0):]
                tag = tag[:tag.find("</a>") + 4] if "</a>" in tag else tag
                ident = re.search(r'id="([^"]*)"', tag)
                keys = re.findall(r'[Mm]essages\("([^"]+)"', tag[tag.find(m.group(0)):])
                kind = element(line, m.start())
                wrap = line[max(0, m.start() - 90):m.start()]
                both = bool(CARRIES_BOTH.search(wrap))
                rows.append({
                    "view": str(path.relative_to(VIEWS)).replace(".scala.html", ""),
                    "line": n,
                    "route": m.group(1) + "." + m.group(2),
                    "kind": kind,
                    "id": ident.group(1) if ident else "",
                    "label": keys[0] if keys else "",
                    "blank": 'target="_blank"' in tag,
                    "carries": "origin+filter" if both else "filter" if CARRIES_FILTER.search(wrap) else "",
                    "when": enclosing(text, offset + m.start()),
                })
            offset += len(line)
    return rows


def extract_redirects():
    rows = []
    for path in sorted(CONTROLLERS.glob("*.scala")):
        text = path.read_text(encoding="utf-8")
        defs = [(m.start(), m.group(1)) for m in re.finditer(r"\n  (?:private |protected )?def (\w+)", text)]
        for m in re.finditer(r"Redirect\(", text):
            depth, i = 1, m.end()
            while depth and i < len(text):
                depth += {"(": 1, ")": -1}.get(text[i], 0)
                i += 1
            method = next((name for pos, name in reversed(defs) if pos < m.start()), "")
            rows.append({"controller": path.stem, "method": method, "line": text.count("\n", 0, m.start()) + 1,
                         "to": " ".join(text[m.end():i - 1].split())[:150]})
    return rows


def cmd_extract(args):
    only = [a for a in args if not a.startswith("-")]
    for r in extract_views():
        if only and not any(o in r["view"] for o in only):
            continue
        if not only and not r["route"].startswith("Round") and "ound" not in r["view"]:
            continue
        flags = ("new tab " if r["blank"] else "") + (r["carries"] or "-")
        print(f'{r["view"]}:{r["line"]}  {r["kind"]:5} {r["route"]:45} {flags:14} id={r["id"] or "-"} label={r["label"] or "-"}')
        for w in r["when"]:
            print(f"        | {w}")
    if "--redirects" in args:
        for r in extract_redirects():
            if "ound" in r["controller"]:
                print(f'{r["controller"]}.{r["method"]}:{r["line"]}  -> {r["to"]}')


# ----------------------------------------------------------------------------------------------- the model

class Model:
    def __init__(self, path=MODEL):
        self.path = Path(path).resolve()
        self.raw = tomllib.loads(self.path.read_text(encoding="utf-8"))
        self.proposed = bool(self.raw["meta"].get("proposed"))
        self.groups = self.raw["groups"]
        self.states = list(self.raw["states"])
        self.roles = list(self.raw["roles"])
        self.messages = self._messages(ROOT / self.raw["meta"]["messages"])
        self.screens = {}
        for sid, s in self.raw["screen"].items():
            s = dict(s)
            s["id"] = sid
            s["roles"] = s.get("roles", self.roles)
            s["states"] = self.expand(s.get("states", "any"))
            s["views"] = s.get("views", [])
            controls = []
            for c in s.get("controls", []):
                c = dict(c)
                c["on"] = sid
                c["roles"] = c.get("roles", s["roles"])
                c["states"] = self.expand(c["states"]) if "states" in c else s["states"]
                c["kind"] = "link" if "to" in c else "post" if "post" in c else "back" if c.get("back") else "self"
                c["carries"] = c.get("carries", "all" if c["kind"] in ("self", "back") else "")
                c["view"] = c.get("view", s["views"][0] if s["views"] else "")
                c["text"] = c.get("text") or self.text(c["label"])
                controls.append(c)
            s["controls"] = controls
            s["title"] = s.get("title") or self.text(s["name"])
            self.screens[sid] = s
        self._menu()

    def _menu(self):
        """The round menu (`[menu]`): the same links on each of its pages, to the others. A link's words while the
        round is being set up may be its step's (`setup_label`)."""
        menu = self.raw.get("menu")
        if not menu:
            return
        setup, items = self.expand("setup"), menu["items"]
        for sid in [i["to"] for i in items]:
            page, made = self.screens[sid], []
            for item in items:
                target = self.screens[item["to"]]
                if item["to"] == sid:
                    continue
                roles = [r for r in page["roles"] if r in target["roles"]]
                states = [st for st in page["states"] if st in target["states"]]
                labels = {item["label"]: [st for st in states if st not in setup or "setup_label" not in item]}
                if "setup_label" in item:
                    labels[item["setup_label"]] = [st for st in states if st in setup]
                for label, sts in labels.items():
                    if roles and sts:
                        made.append({"id": "menu-" + item["to"], "label": label, "to": item["to"], "on": sid, "menu": True,
                                     "kind": "link", "roles": roles, "states": sts, "view": "round/menu",
                                     "carries": item.get("carries", "filter" if target.get("filter") else ""),
                                     "text": item.get("text", self.text(label)) if label == item["label"] else self.text(label)})
            for b in menu.get("buttons", []):  # the shared header's buttons: back on the page they were pressed on
                roles = [r for r in b.get("roles", self.roles) if r in page["roles"]]
                states = [st for st in self.expand(b.get("states", "any")) if st in page["states"]]
                if roles and states:
                    made.append(dict(b, on=sid, menu=True, kind="post", ok=sid, refused=sid, roles=roles, states=states,
                                     view="round/menu", carries=b.get("carries", "filter"), text=self.text(b["label"])))
            page["controls"] = made + page["controls"]

    def expand(self, states):
        names = [states] if isinstance(states, str) else states
        out = []
        for n in names:
            out.extend(self.groups.get(n, [n]))
        return [s for s in self.states if s in out]

    @staticmethod
    def _messages(path):
        out = {}
        for line in path.read_text(encoding="utf-8").splitlines():
            m = re.match(r"([A-Za-z0-9_.]+)\s*=\s*(.*)", line)
            if m:
                out[m.group(1)] = m.group(2).strip().replace("''", "'")
        return out

    def text(self, key):
        value = self.messages.get(key)
        if value is None:
            return {"back": "Back to … (the page that opened this one)"}.get(key, "(" + key.replace(".", " ") + ")")
        value = re.sub(r"\{0,choice,[^}]*?([^#<|}]+)\}", r"\1", value)
        return re.sub(r"\{(\d)[^}]*\}", "N", value)

    def controls(self):
        for s in self.screens.values():
            yield from s["controls"]

    def route_of(self, c):
        if c["kind"] == "link":
            return self.screens[c["to"]]["route"]
        return c.get("post") or c.get("get")

    def default_back(self, screen, role):
        s = self.screens[screen]
        return s.get("default_back_" + role, s.get("default_back"))

    def visible(self, c, role, state):
        return role in c["roles"] and state in c["states"]

    def available(self, screen, role, state):
        s = self.screens[screen]
        return s.get("external") or (role in s["roles"] and state in s["states"])


def plain(text):
    """A name as compared: no round number, no dots or quotes, lower case."""
    return re.sub(r"\s+", " ", re.sub(r"\bN\b|[….:'\"()]", " ", text)).strip().lower()


def overlap(a, b):
    return bool(set(a["roles"]) & set(b["roles"])) and bool(set(a["states"]) & set(b["states"]))


# ----------------------------------------------------------------------------------------------- the rules

RULES = {
    "N1": "One name per page: a link says its page's name",
    "N2": "\"Back to …\" says the page's name",
    "N3": "One label, one thing: the same words never name a link and a button, or two pages",
    "T1": "Same tab: only reference pages open in a new one",
    "F1": "The Rounds page's filter is kept between pages that take it",
    "B1": "Back and Cancel return to the page the user came from",
    "B2": "A page with no Back has a link to every page that opens it",
    "D1": "One link per target on a page",
    "A1": "Offered means available: a link opens a page that has something to offer in that state",
    "R1": "Every page is reachable, and none is a dead end",
    "S1": "A round being set up: every page offers its next step",
    "P1": "Every form says where it lands",
    "V1": "The model and the views list the same links and forms",
    "V2": "The model and the views agree on new tabs and on what a link carries",
}


def check_model(m):
    out = []

    def add(rule, screen, text, control=None, among=()):
        accepted = next((c["accept"] for c in list(among) + [control] if c and c.get("accept")), None)
        out.append({"rule": rule, "screen": screen, "control": control and control["id"], "text": text,
                    "accepted": accepted})

    name = lambda sid: m.screens[sid]["title"]
    links = [c for c in m.controls() if c["kind"] == "link"]

    # N1
    for c in links:
        target = m.screens[c["to"]]
        if c.get("generic") or target.get("external"):
            continue
        if c["label"] in [target["name"], target.get("back_key")] + target.get("also", []):
            continue
        if plain(target["title"]) and plain(target["title"]) in plain(c["text"]):
            continue
        add("N1", c["on"], f'"{c["text"]}" opens "{target["title"]}"', c)
    # N2
    for s in m.screens.values():
        back = s.get("back_text") or ("back_key" in s and m.text(s["back_key"]))
        named = m.text(s["name"]) if s["name"] in m.messages else s["title"]  # a proposed page's name is its title
        if back and plain(named) not in plain(back):
            add("N2", s["id"], f'the way back to "{s["title"]}" is named "{back}"')
    # N3
    uses = defaultdict(lambda: defaultdict(list))
    for c in m.controls():
        if not c.get("generic") and c["kind"] in ("link", "post"):
            thing = f'a link to "{name(c["to"])}"' if c["kind"] == "link" else f'the button of {c["post"]}'
            uses[c["label"]][thing].append(c)
    for label, things in sorted(uses.items()):
        if len(things) > 1:
            parts = [f'{thing} (on {", ".join(dict.fromkeys(name(c["on"]) for c in cs))})' for thing, cs in things.items()]
            post = next((c for cs in things.values() for c in cs if c["kind"] == "post"), None)
            add("N3", (post or next(iter(things.values()))[0])["on"], f'"{m.text(label)}" is ' + " and ".join(parts))
    # T1
    for c in links:
        if c.get("tab") == "new" and not m.screens[c["to"]].get("reference"):
            add("T1", c["on"], f'"{c["text"]}" opens "{name(c["to"])}" in a new tab', c)
    # F1
    ends = defaultdict(list)
    for c in m.controls():
        a = m.screens[c["on"]]
        if c["kind"] == "link":
            targets = [c["to"]]
        elif c["kind"] == "post":
            targets = [t for t in (c["ok"], c["refused"]) if t != "origin"]
        elif c["kind"] == "self" and c["carries"] != "all":
            targets = [c["on"]]
        else:
            continue
        for t in dict.fromkeys(targets):
            b = m.screens[t]
            if b.get("external") or not b.get("filter") or "filter" in c["carries"] or c["carries"] == "all":
                continue
            if a.get("filter"):
                add("F1", a["id"], f'"{c["text"]}" goes to "{b["title"]}" without the filter', c)
            else:
                ends[a["id"]].append(b["title"])
    for sid, titles in ends.items():
        add("F1", sid, f'"{name(sid)}" takes no filter, so it is lost on the way to ' +
            ", ".join(f'"{t}"' for t in dict.fromkeys(titles)))
    # B1, B2
    no_way_back = set()
    for c in links:
        a, b = m.screens[c["on"]], m.screens[c["to"]]
        if b.get("external") or a["id"] == b["id"]:
            continue
        if b.get("origin"):
            defaults = {m.default_back(b["id"], r) for r in c["roles"]}
            if "origin" in c["carries"]:
                continue
            if "pass" in c["carries"]:
                add("B1", a["id"], f'"{c["text"]}" opens "{b["title"]}" with this page\'s own origin: its Back skips "{a["title"]}"', c)
            elif defaults != {a["id"]}:
                add("B1", a["id"], f'"{c["text"]}" opens "{b["title"]}" without saying where from: its Back goes to ' +
                    " or ".join(f'"{name(d)}"' for d in sorted(defaults)), c)
        elif not a.get("nav"):
            back = [d for d in b["controls"] if d["kind"] == "link" and d["to"] == a["id"] and overlap(c, d)]
            if not back and (a["id"], b["id"]) not in no_way_back:
                no_way_back.add((a["id"], b["id"]))
                add("B2", b["id"], f'opened from "{a["title"]}" ("{c["text"]}"), it has no link back there', c)
    for s in m.screens.values():
        if s.get("origin") and not any(c["kind"] == "back" for c in s["controls"]):
            add("B1", s["id"], "takes an origin but has no Back or Cancel")
    # D1
    for s in m.screens.values():
        by_target = defaultdict(list)
        for c in [c for c in s["controls"] if c["kind"] == "link"]:
            by_target[(c["to"], c.get("variant"))].append(c)
        for (target, _), cs in by_target.items():
            same = lambda c, d: c["label"] == d["label"] or not (c.get("generic") or d.get("generic"))
            most, states = [], []
            for role in m.roles:
                for state in m.states:
                    seen = [c for c in cs if m.visible(c, role, state)]
                    seen = [c for c in seen if any(d is not c and same(c, d) for d in seen)]
                    if len(seen) > 1 and state not in states:
                        states.append(state)
                    most = seen if len(seen) > len(most) else most
            if most:
                add("D1", s["id"], f'{len(most)} links to "{name(target)}": ' + ", ".join(f'"{c["text"]}"' for c in most) +
                    ("" if set(states) == set(s["states"]) else f' (while the round is {", ".join(states)})'), most[0], most)
    # A1
    for c in links:
        b = m.screens[c["to"]]
        if b.get("external"):
            continue
        missing = [s for s in c["states"] if s not in b["states"]]
        roles = [r for r in c["roles"] if r not in b["roles"]]
        if missing:
            add("A1", c["on"], f'"{c["text"]}" opens "{b["title"]}" while the round is {", ".join(missing)}, when that page has nothing to do', c)
        if roles:
            add("A1", c["on"], f'"{c["text"]}" opens "{b["title"]}" for {", ".join(roles)}, who may not open it', c)
    # R1, S1
    for role in m.roles:
        for state in m.states:
            start = m.raw["entry"][role]
            reached, todo = {start}, [start]
            nav = [s["id"] for s in m.screens.values() if s.get("nav") and m.available(s["id"], role, state)]
            for n in nav:
                if n not in reached:
                    reached.add(n)
                    todo.append(n)
            while todo:
                sid = todo.pop()
                for c in m.screens[sid]["controls"]:
                    if not m.visible(c, role, state):
                        continue
                    targets = [c["to"]] if c["kind"] == "link" else \
                        [t for t in (c["ok"], c["refused"]) if t != "origin"] if c["kind"] == "post" else []
                    for t in targets:
                        if t not in reached and m.available(t, role, state):
                            reached.add(t)
                            todo.append(t)
            for s in m.screens.values():
                if s.get("external"):
                    continue
                if m.available(s["id"], role, state) and s["id"] not in reached:
                    add("R1", s["id"], f"no path to it for {role} while the round is {state}")
                if s["id"] in reached and not s.get("nav"):
                    onward = [c for c in s["controls"] if m.visible(c, role, state) and c["kind"] in ("link", "back")]
                    if not onward:
                        add("R1", s["id"], f"a dead end for {role} while the round is {state}")
            nxt = m.raw["next"].get(state)
            if isinstance(nxt, str) and role == "admin":
                for sid in sorted(reached):
                    s = m.screens[sid]
                    if s.get("external") or sid == nxt or sid in m.raw["next"].get("skip", []) or not m.available(sid, role, state):
                        continue
                    if not any(c["kind"] == "link" and c["to"] == nxt and m.visible(c, role, state) for c in s["controls"]):
                        add("S1", sid, f'while the round is {state}, no link to its next step, "{name(nxt)}"')
    # P1
    for c in m.controls():
        if c["kind"] == "post" and not ("ok" in c and "refused" in c):
            add("P1", c["on"], f'"{c["text"]}" does not say where it lands', c)
    return merge(out)


def merge(findings):
    """R1 and S1 repeat per state: one line per screen and text, the states joined."""
    out, seen = [], {}
    for f in findings:
        m = re.match(r"(.*)while the round is (\w+)(.*)", f["text"])
        if f["rule"] in ("R1", "S1") and m:
            key = (f["rule"], f["screen"], m.group(1), m.group(3))
            if key in seen:
                seen[key]["states"].append(m.group(2))
                continue
            f = dict(f, states=[m.group(2)], parts=(m.group(1), m.group(3)))
            seen[key] = f
        out.append(f)
    for f in seen.values():
        f["text"] = f["parts"][0] + "while the round is " + " or ".join(dict.fromkeys(f["states"])) + f["parts"][1]
    return out


def check_views(m):
    out = []
    ignore = set(m.raw.get("ignore", {}).get("routes", []))
    unmodelled = {(u["view"], r) for u in m.raw.get("unmodelled", []) for r in u["routes"]}
    views = {v for s in m.screens.values() for v in s["views"]} | {c["view"] for c in m.controls()}
    built = defaultdict(list)
    for r in extract_views():
        if r["view"] in views and r["route"] not in ignore:
            built[(r["view"], r["route"])].append(r)
    modelled = defaultdict(list)
    for c in m.controls():
        route = m.route_of(c)
        if route:
            modelled[(c["view"], route)].append(c)
    for key in sorted(set(built) - set(modelled) - unmodelled):
        lines = ", ".join(str(r["line"]) for r in built[key])
        out.append({"rule": "V1", "screen": key[0], "control": None,
                    "text": f"{key[0]} (line {lines}) uses {key[1]}, which the model does not list"})
    for key in sorted(set(modelled) - set(built)):
        ids = ", ".join(c["id"] for c in modelled[key])
        out.append({"rule": "V1", "screen": modelled[key][0]["on"], "control": None,
                    "text": f"the model lists {key[1]} in {key[0]} ({ids}), which the view does not use"})
    for key in sorted(set(modelled) & set(built)):
        want_tab = {c.get("tab") == "new" for c in modelled[key]}
        has_tab = {r["blank"] for r in built[key] if r["kind"] == "link"} or {False}
        if want_tab != has_tab and any(c["kind"] == "link" for c in modelled[key]):
            out.append({"rule": "V2", "screen": modelled[key][0]["on"], "control": None,
                        "text": f"{key[0]} → {key[1]}: new tab in the model {sorted(want_tab)}, in the view {sorted(has_tab)}"})
        norm = lambda c: "origin+filter" if ("origin" in c or "pass" in c or c == "all") else c
        want = {norm(c["carries"]) for c in modelled[key] if c["kind"] == "link"}
        has = {r["carries"] for r in built[key] if r["kind"] == "link"}  # a URL written in the href itself
        if want and has and not want <= has:
            lines = ", ".join(str(r["line"]) for r in built[key])
            out.append({"rule": "V2", "screen": modelled[key][0]["on"], "control": None,
                        "text": f"{key[0]} → {key[1]} (line {lines}): the model says it carries {sorted(want)}, the view's "
                                f"URL is wrapped as {sorted(has)}; read the template"})
    return out


def model_arg(args):
    return Model(Path(args[args.index("--model") + 1])) if "--model" in args else Model()


def findings_of(m):
    """The findings, and those the model accepts with a reason."""
    found = check_model(m) + ([] if m.proposed else check_views(m))
    return [f for f in found if not f.get("accepted")], [f for f in found if f.get("accepted")]


def cmd_check(args):
    m = model_arg(args)
    findings, accepted = findings_of(m)
    by_rule = defaultdict(list)
    for f in findings:
        by_rule[f["rule"]].append(f)
    for rule, title in RULES.items():
        if m.proposed and rule.startswith("V"):
            continue
        fs = by_rule.get(rule, [])
        print(f"{rule} {title}: {'ok' if not fs else str(len(fs))}")
        for f in fs:
            print(f"     {m.screens[f['screen']]['title'] if f['screen'] in m.screens else f['screen']}: {f['text']}")
    for f in accepted:
        print(f"accepted {f['rule']} {m.screens[f['screen']]['title']}: {f['text']} ({f['accepted']})")
    s = stats(m)
    print(f"\n{s['pages']} pages, {s['views']} views, {s['controls']} controls, {len(findings)} findings, {len(accepted)} accepted")
    return 1 if findings and "--strict" in args else 0


# ----------------------------------------------------------------------------------------------- compare

TASKS = [  # a task, the round's state, the button that does it (its id, the same in every model)
    ("Distribute a round to its jurors", "ready", "round-jurors-form"),
    ("Change a running round's settings", "open", "round-form-save"),
    ("Pause or resume a juror", "open", "round-juror-pause"),
    ("Add a juror", "open", "round-juror-add-form"),
    ("Reassign a juror's files", "open", "round-juror-reassign-form"),
    ("Change the jurors per file", "open", "round-quorum-form"),
    ("Change the source or filters", "open", "round-source-apply-submit"),
    ("Disqualify files", "stopped", "coi-disqualify"),
]


def clicks(m, state, button, role="admin"):
    """The fewest clicks from the role's first page to the button, the button's included. A button with `after`
    needs one more click on its page first (Edit, Preview the change)."""
    start = m.raw["entry"][role]
    seen, todo, best = {start: 0}, [start], None
    while todo:
        sid = todo.pop(0)
        for c in m.screens[sid]["controls"]:
            if not m.visible(c, role, state):
                continue
            cost = seen[sid] + 1 + (1 if c.get("after") else 0)
            if c["kind"] == "post" and c["id"] == button:
                best = min(best or 99, cost)
            target = c.get("to") if c["kind"] == "link" else c.get("ok") if c["kind"] == "post" else None
            if target and target != "origin" and target not in seen and m.available(target, role, state):
                seen[target] = cost
                todo.append(target)
    return best


def stats(m):
    real = [s for s in m.screens.values() if not s.get("external")]
    own = [c for s in real for c in s["controls"] if not c.get("menu")]
    menu = len(m.raw.get("menu", {}).get("items", [])) + len(m.raw.get("menu", {}).get("buttons", []))
    shown = []
    for s in real:
        most = max((len({c["id"] for c in s["controls"] if m.visible(c, "admin", st)})
                    for st in m.states), default=0)
        shown.append(most)
    findings, accepted = findings_of(m)
    return {
        "pages": len({s.get("page", s["id"]) for s in real}), "views": len(real), "controls": len(own) + menu, "menu": menu,
        "links": sum(c["kind"] == "link" for c in own) + menu, "buttons": sum(c["kind"] == "post" for c in own),
        "actions": len({c["post"] for c in own if c["kind"] == "post"}),
        "origin": sum("origin" in c["carries"] or "pass" in c["carries"] for c in own),
        "origin_pages": sum(bool(s.get("origin")) for s in real),
        "busiest": max(shown), "busiest_page": real[shown.index(max(shown))]["title"],
        "findings": len(findings), "accepted": len(accepted),
        "clicks": {name: clicks(m, state, button) for name, state, button in TASKS},
    }


def compare_table(models):
    rows = [("Pages", "pages"), ("Views (a page's tabs counted each)", "views"),
            ("Controls (a round menu's links counted once)", "controls"), ("of them links", "links"),
            ("of them buttons", "buttons"), ("Different actions behind the buttons", "actions"),
            ("Pages with a Back to the page that opened them", "origin_pages"),
            ("Links that must carry the way back", "origin"),
            ("Most controls an admin sees on one page", "busiest"), ("Findings", "findings"),
            ("Findings accepted with a reason", "accepted")]
    all_stats = [stats(m) for m in models]
    out = ["| | " + " | ".join(m.raw["meta"]["title"] for m in models) + " |", "|---|" + "---|" * len(models)]
    for title, key in rows:
        cells = [str(s[key]) + (f' ({s["busiest_page"]})' if key == "busiest" else "") for s in all_stats]
        out.append(f"| {title} | " + " | ".join(cells) + " |")
    out.append("| **Clicks from Rounds to the button, with it** | " + " | ".join("" for _ in models) + " |")
    for name, _, _ in TASKS:
        out.append(f"| {name} | " + " | ".join(str(s["clicks"][name] or "–") for s in all_stats) + " |")
    return out


def cmd_compare(args):
    print("\n".join(compare_table([Model(Path(a)) for a in args])))


# ----------------------------------------------------------------------------------------------- render

def mermaid(m, role, states, title):
    lines = ["```mermaid", "flowchart LR"]
    used, edges = set(), defaultdict(list)
    for c in m.controls():
        if role not in c["roles"] or not set(c["states"]) & set(states):
            continue
        a = c["on"]
        if not set(m.screens[a]["states"]) & set(states):
            continue
        if c["kind"] == "link":
            edges[(a, c["to"], "link")].append(c)
        elif c["kind"] == "post":
            for t in dict.fromkeys(t for t in (c["ok"],) if t not in ("origin", a)):
                edges[(a, t, "post")].append(c)
    for (a, b, kind), cs in edges.items():
        used.update((a, b))
        texts = list(dict.fromkeys(c["text"].replace('"', "'") for c in cs))
        label = " / ".join(texts[:3]) + (f" +{len(texts) - 3}" if len(texts) > 3 else "")
        tab = " ↗" if any(c.get("tab") == "new" for c in cs) else ""
        arrow = "-.->" if kind == "post" else "-->"
        lines.append(f'  {a} {arrow}|"{label}{tab}"| {b}')
    for sid in sorted(used):
        s = m.screens[sid]
        back = "<br/>↩ Back to the page that opened it" if s.get("origin") else ""
        shape = ('(["', '"])') if s.get("external") else ('["', '"]')
        lines.append(f'  {sid}{shape[0]}{s["title"].replace(chr(34), "")}{back}{shape[1]}')
    lines.append("```")
    return [f"### {title}", ""] + lines + [""]


def when(m, c, s):
    parts = []
    if c["roles"] != s["roles"]:
        parts.append(", ".join(c["roles"]))
    if c["states"] != s["states"]:
        groups = [g for g, members in m.groups.items() if m.expand(g) == c["states"]]
        parts.append(groups[0] if groups else ", ".join(c["states"]))
    if c.get("if"):
        parts.append(c["if"])
    return "; ".join(parts)


def does(m, c):
    name = lambda t: "the page that opened it" if t == "origin" else f'"{m.screens[t]["title"]}"'
    if c["kind"] == "link":
        return "→ " + name(c["to"]) + (" (new tab)" if c.get("tab") == "new" else "")
    if c["kind"] == "post":
        ok, refused = name(c["ok"]), name(c["refused"])
        return (f"button: done → {ok}" + ("" if c["refused"] == c["on"] else f"; refused → {refused}") +
                (f'; it says "{c["says"]}"' if c.get("says") else ""))
    if c["kind"] == "back":
        return "↩ the page that opened it" + (f' (else "{m.screens[m.screens[c["on"]]["default_back"]]["title"]}")'
                                              if m.screens[c["on"]].get("default_back") else "")
    return "this page again"


CARRIES = {"": "", "all": "", "filter": "filter", "origin+filter": "this page as the way back, filter",
           "pass+filter": "the origin it was opened with, filter"}


def cmd_render(args):
    m = model_arg(args)
    findings, accepted = findings_of(m)
    st, name = stats(m), m.path.name
    about = (f"a proposed design, {m.raw['meta'].get('note', '')}" if m.proposed
             else f"the pages as read on master at `{m.raw['meta']['commit']}`")
    md = [
        f"# {m.raw['meta']['title']}: the flow " + ("as proposed" if m.proposed else "as built"),
        "",
        f"Generated by `flow.py render` from [{name}]({name}) ({about}); do not edit. The plan is "
        "[the flow model plan](../2026-12-04-flow-model.md).",
        "",
        f"{st['pages']} pages" + (f" ({st['views']} views)" if st["views"] != st["pages"] else "") +
        f", {st['controls']} controls, {len(findings)} findings" +
        (f", {len(accepted)} accepted with a reason." if accepted else "."),
        "",
        "## Diagrams",
        "",
        "A solid arrow is a link, a dotted one a button's success; ↗ opens a new tab. Back and Cancel are not drawn: "
        "a page marked ↩ returns to the page that opened it.",
        "",
    ]
    md += mermaid(m, "admin", m.groups["setup"], "An admin, a round being set up")
    md += mermaid(m, "admin", m.groups["given"], "An admin, a round given out")
    md += mermaid(m, "organizer", m.states, "An organizer")
    md += ["## Findings", ""]
    by_rule = defaultdict(list)
    for f in findings:
        by_rule[f["rule"]].append(f)
    for rule, title in RULES.items():
        if m.proposed and rule.startswith("V"):
            continue
        fs = by_rule.get(rule, [])
        md.append(f"**{rule} {title}:** " + ("holds." if not fs else str(len(fs))))
        md.append("")
        for f in fs:
            screen = m.screens[f["screen"]]["title"] if f["screen"] in m.screens else f["screen"]
            md.append(f"- {screen}: {f['text']}")
        if fs:
            md.append("")
    if accepted:
        md += ["**Accepted, each with its reason:**", ""]
        md += [f"- {f['rule']} {m.screens[f['screen']]['title']}: {f['text']} *{f['accepted']}*" for f in accepted] + [""]
    menu = m.raw.get("menu")
    if menu:
        md += ["## The round menu", "", "The same links on each of these pages, to the others (in brackets, a link's words "
               "while the round is being set up):", ""]
        md += [f"- {i.get('text', m.text(i['label']))}" + (f" ({m.text(i['setup_label'])})" if "setup_label" in i else "") for i in menu["items"]]
        md += [f"- the button {m.text(b['label'])}" for b in menu.get("buttons", [])]
        md.append("")
    md += ["## Pages", ""]
    for s in m.screens.values():
        if s.get("external"):
            continue
        facts = [", ".join(s["roles"]), "takes the filter" if s.get("filter") else "takes no filter"]
        if s.get("origin"):
            facts.append(f'Back to the page that opened it, else "{m.screens[s["default_back"]]["title"]}"')
        md += [f"### {s['title']} (`{s['id']}`)", "", "; ".join(facts) + ".", "",
               "| Control | Does | Carries | When |", "|---|---|---|---|"]
        for c in s["controls"]:
            if not c.get("menu"):
                md.append(f'| {c["text"]} | {does(m, c)} | {CARRIES.get(c["carries"], c["carries"])} | {when(m, c, s)} |')
        if any(c.get("menu") for c in s["controls"]):
            md.append("| *the round menu* | → the round's other pages | filter | |")
        md.append("")
    report = m.path.with_suffix(".md")
    report.write_text("\n".join(md), encoding="utf-8")
    print(f"wrote {report.relative_to(ROOT)}")

    data = {
        "meta": m.raw["meta"], "roles": m.raw["roles"], "states": m.raw["states"], "entry": m.raw["entry"],
        "rules": {k: v for k, v in RULES.items() if not (m.proposed and k.startswith("V"))}, "findings": findings,
        "proposed": m.proposed,
        "screens": {sid: {k: s.get(k) for k in ("id", "title", "roles", "states", "filter", "origin", "nav", "external",
                                                 "default_back", "default_back_organizer")} |
                    {"controls": [{k: c.get(k) for k in ("id", "text", "kind", "to", "ok", "refused", "carries", "tab",
                                                         "roles", "states", "if", "becomes", "generic", "menu", "says")}
                                  for c in s["controls"]]}
                    for sid, s in m.screens.items()},
    }
    page = WALKER_TEMPLATE.read_text(encoding="utf-8").replace(
        "/*MODEL*/null", json.dumps(data, ensure_ascii=False).replace("</", "<\\/"))
    walker = WALKER_DIR / ("walker.html" if m.path == MODEL else m.path.stem + ".html")
    walker.parent.mkdir(parents=True, exist_ok=True)
    walker.write_text(page, encoding="utf-8")
    print(f"wrote {walker.relative_to(ROOT)}")


# ----------------------------------------------------------------------------------------------- to the Scala module

def cmd_findings(args):
    """One line per finding, sorted: rule, page id, the accepted reason or -, text, joined by tabs. The Scala
    module's tests expect these lines (docs/plans/2026-12-04-flow-module.md, task 3)."""
    m = model_arg(args)
    findings, accepted = findings_of(m)
    for line in sorted("\t".join([f["rule"], f["screen"], f.get("accepted") or "-", f["text"]])
                       for f in findings + accepted):
        print(line)


SCALA_NAMES = {"addjuror": "AddJuror", "srcedit": "SourceEdit", "contestfiles": "ContestFiles"}
CARRIES = {"": "Carries.Nothing", "filter": "Carries.Filter", "origin+filter": "Carries.OriginAndFilter",
           "pass+filter": "Carries.PassAndFilter", "all": "Carries.All"}


def cmd_emit_scala(args):
    """The model as a Scala object of the flow module's types, as it is written (no defaults filled in): used once,
    to move the pilot's models into the module."""
    m = model_arg(args)
    raw = m.raw
    name = lambda sid: SCALA_NAMES.get(sid, sid[:1].upper() + sid[1:])
    q = lambda text: json.dumps(text, ensure_ascii=False)
    phase = lambda st: "Phase." + {"matching": "Matching", "nofiles": "NoFiles", "unfinished": "Unfinished",
                                   "ready": "Ready", "open": "Open", "stopped": "Stopped"}[st]
    viewer = lambda r: "Viewer." + r[:1].upper() + r[1:]

    def phases(states):
        if states in ("setup", "given"):
            return "Phase." + states
        if states == "any":
            return "Phase.all.toSet"
        return "Set[Phase](" + ", ".join(phase(st) for st in m.expand(states)) + ")"

    def label(key, text=None, generic=False):
        return "Label(" + ", ".join([q(key)] + (["text = Some(" + q(text) + ")"] if text else []) +
                                    (["generic = true"] if generic else [])) + ")"

    def shown(c):
        parts = []
        if "roles" in c:
            parts.append("viewers = Some(Set[Viewer](" + ", ".join(viewer(r) for r in c["roles"]) + "))")
        if "states" in c:
            parts.append("phases = Some(" + phases(c["states"]) + ")")
        for key, field in (("if", "when"), ("view", "view"), ("accept", "accept")):
            if key in c:
                parts.append(field + " = Some(" + q(c[key]) + ")")
        return ["shown = Shown(" + ", ".join(parts) + ")"] if parts else []

    def landing(target):
        return "Landing.Origin" if target == "origin" else "Landing.On(" + name(target) + ")"

    def control(c):
        lab = label(c["label"], c.get("text"), c.get("generic"))
        if "to" in c:
            parts = [q(c["id"]), lab, name(c["to"])]
            if c.get("carries"):
                parts.append(CARRIES[c["carries"]])
            elif c.get("tab") == "new" or "variant" in c:
                pass
            if c.get("tab") == "new":
                parts.append("newTab = true")
            if "variant" in c:
                parts.append("variant = Some(" + q(c["variant"]) + ")")
            return "Link(" + ", ".join(parts + shown(c)) + ")"
        if "post" in c:
            parts = [q(c["id"]), lab, q(c["post"]), landing(c["ok"]), landing(c["refused"])]
            if c.get("carries"):
                parts.append("carries = " + CARRIES[c["carries"]])
            if "becomes" in c:
                parts.append("becomes = Some(" + ("Becomes.Toggle" if c["becomes"] == "toggle"
                                                   else "Becomes.To(" + phase(c["becomes"]) + ")") + ")")
            for key in ("after", "says"):
                if key in c:
                    parts.append(key + " = Some(" + q(c[key]) + ")")
            return "Button(" + ", ".join(parts + shown(c)) + ")"
        if c.get("back"):
            return "Back(" + ", ".join([q(c["id"]), lab] + shown(c)) + ")"
        parts = [q(c["id"]), lab]
        if "get" in c:
            parts.append("get = Some(" + q(c["get"]) + ")")
        if "carries" in c:
            parts.append("carries = " + CARRIES[c["carries"]])
        return "Stay(" + ", ".join(parts + shown(c)) + ")"

    out = ["package flow.models", "", "import flow._", "", "object " + (args[args.index("--object") + 1] if "--object" in args else "Model") + " {", ""]
    out += ["  val {} = PageId({})".format(name(sid), q(sid)) for sid in raw["screen"]]
    out += ["", "  val model: FlowModel = FlowModel(",
            "    title = {},".format(q(raw["meta"]["title"])),
            "    proposed = {},".format("true" if m.proposed else "false"),
            "    commit = {},".format(q(raw["meta"]["commit"]))]
    if raw["meta"].get("note"):
        out.append("    note = Some({}),".format(q(raw["meta"]["note"])))
    out.append("    entry = Map(" + ", ".join("{} -> {}".format(viewer(r), name(sid)) for r, sid in raw["entry"].items()) + "),")
    nxt = {k: v for k, v in raw["next"].items() if k != "skip"}
    out.append("    next = Map(" + ", ".join("{} -> {}".format(phase(st), name(sid)) for st, sid in nxt.items()) + "),")
    if raw["next"].get("skip"):
        out.append("    nextSkip = Set(" + ", ".join(name(sid) for sid in raw["next"]["skip"]) + "),")
    if raw.get("ignore", {}).get("routes"):
        out.append("    ignoreRoutes = Set(\n      " + ",\n      ".join(q(r) for r in raw["ignore"]["routes"]) + "\n    ),")
    if raw.get("unmodelled"):
        out.append("    unmodelled = Seq(")
        for u in raw["unmodelled"]:
            out.append("      Unmodelled({}, Seq({}), {}),".format(q(u["view"]), ", ".join(q(r) for r in u["routes"]), q(u["why"])))
        out[-1] = out[-1].rstrip(",")
        out.append("    ),")
    menu = raw.get("menu")
    if menu:
        out.append("    menu = Some(RoundMenu(")
        out.append("      items = Seq(")
        for i in menu["items"]:
            parts = [name(i["to"]), label(i["label"], i.get("text"))]
            if "setup_label" in i:
                parts.append("setupLabel = Some(" + label(i["setup_label"]) + ")")
            if "carries" in i:
                parts.append("carries = Some(" + CARRIES[i["carries"]] + ")")
            out.append("        MenuItem(" + ", ".join(parts) + "),")
        out[-1] = out[-1].rstrip(",")
        out.append("      )" + ("," if menu.get("buttons") else ""))
        if menu.get("buttons"):
            out.append("      buttons = Seq(")
            for b in menu["buttons"]:
                out.append("        " + control(dict(b, ok="origin", refused="origin")) + ",")
            out[-1] = out[-1].rstrip(",")
            out.append("      )")
        out.append("    )),")
    out.append("    pages = Seq(")
    for sid, sc in raw["screen"].items():
        parts = [name(sid), q(sc["name"]), q(sc["route"])]
        for key, field in (("title", "title"), ("back_key", "backKey"), ("back_text", "backText"), ("page", "partOf")):
            if key in sc:
                parts.append(field + " = Some(" + q(sc[key]) + ")")
        if sc.get("also"):
            parts.append("also = Seq(" + ", ".join(q(a) for a in sc["also"]) + ")")
        if sc.get("views"):
            parts.append("views = Seq(" + ", ".join(q(v) for v in sc["views"]) + ")")
        for key, field in (("filter", "takesFilter"), ("origin", "takesOrigin"), ("nav", "inTopMenu"),
                           ("external", "external"), ("reference", "reference")):
            if sc.get(key):
                parts.append(field + " = true")
        if "default_back" in sc:
            parts.append("defaultBack = Some(" + name(sc["default_back"]) + ")")
        if "default_back_organizer" in sc:
            parts.append("defaultBackFor = Map(Viewer.Organizer -> " + name(sc["default_back_organizer"]) + ")")
        if "roles" in sc:
            parts.append("viewers = Set[Viewer](" + ", ".join(viewer(r) for r in sc["roles"]) + ")")
        if "states" in sc and sc["states"] != "any":
            parts.append("phases = " + phases(sc["states"]))
        if sc.get("controls"):
            out.append("      Page(" + ", ".join(parts) + ", controls = Seq(")
            out += ["        " + control(c) + "," for c in sc["controls"]]
            out[-1] = out[-1].rstrip(",")
            out.append("      )),")
        else:
            out.append("      Page(" + ", ".join(parts) + "),")
    out[-1] = out[-1].rstrip(",")
    out += ["    )", "  )", "}"]
    print("\n".join(out))


if __name__ == "__main__":
    commands = {"extract": cmd_extract, "check": cmd_check, "render": cmd_render, "compare": cmd_compare,
                "findings": cmd_findings, "emit-scala": cmd_emit_scala}
    if len(sys.argv) < 2 or sys.argv[1] not in commands:
        sys.exit(__doc__)
    sys.exit(commands[sys.argv[1]](sys.argv[2:]) or 0)
