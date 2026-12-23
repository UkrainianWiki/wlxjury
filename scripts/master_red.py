#!/usr/bin/env python3
"""Keep the "CI fails on master" issue in step with master's CI (master-red.yml).

Runs in a `workflow_run` job after a CI run of master (a push or the weekly run) completes. The
event is only a trigger: each run reconciles the issue with the state it reads from the API, so
an event that GitHub's concurrency dropped, or that finished out of order, changes nothing. The
state is the latest finished CI run (push or weekly) of master's current head:

- red (failed, timed out, failed to start, or cancelled: a master run is never cancelled by
  CI's concurrency, so a cancel is a job's `timeout-minutes` or a person's): open the issue
  with the commit, the failed jobs and a link to the run, or comment on the open one;
- green: comment and close the open issue (master's head read again just before, so a push
  in between leaves it open);
- the head's run not finished yet: nothing (its own completion triggers the next run).

The workflow also runs every three hours (`schedule`, CI_WORKFLOW the runs' workflow), so a
write that failed on an API error is made by the next reconcile without waiting for a CI run.

CI's runs of different commits overlap (ci.yml's concurrency group has the commit), so an older
commit's result, finishing late, never decides: only the head's does.

The issue is the open one that github-actions[bot] wrote with MARKER at the start of its body.
A failure entry carries a hidden mark of its run and attempt (RUN_MARK) and the closing comment
one of its own (CLOSE_MARK), so a rerun of this job posts nothing twice. Commit titles and job
names are escaped (no HTML comment can hide or forge a mark) and their @ mentions no one.
Nothing read from the event or the API reaches a shell or a `${{ }}` expression: the script
reads the event from GITHUB_EVENT_PATH and calls the API through the runner's `gh`.

    python3 -I scripts/master_red.py                         # in the workflow, with GH_TOKEN set
    python3 scripts/master_red.py --dry-run --run-id N       # what it would do, CI run N the trigger
    python3 -B -m unittest discover -s scripts -p test_master_red.py
"""
import argparse
import html
import json
import os
import re
import subprocess
import sys

MARKER = "<!-- wlxjury-master-red -->"
BOT = "github-actions[bot]"
BRANCH = "master"
KINDS = {"push", "schedule"}
RUN_MARK = "<!-- master-red-run: {id}/{attempt} -->"
CLOSE_MARK = "<!-- master-red-closed: {id}/{attempt} -->"
RED = {"failure", "timed_out", "startup_failure", "cancelled"}
JOB_FAILED = {"failure", "timed_out", "cancelled", "startup_failure"}
SHA_RE = re.compile(r"\A[0-9a-f]{40}\Z")
REPO_RE = re.compile(r"\A[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}\Z")
SERVER_RE = re.compile(r"\Ahttps://[A-Za-z0-9.-]+\Z")
MAX_PAGES = 30
MAX_TITLE = 200
HEAD_RUNS = 30
CI_WORKFLOW = "ci.yml"


def _is_int(value):
    return type(value) is int  # bool is an int subclass: refused


def _is_id(value):
    return _is_int(value) and value > 0


def quiet(text):
    """A line of commit or job text as it may appear in the issue: its first non-empty line, at
    most MAX_TITLE characters, < > & escaped, and an @ that mentions no one (a word joiner)."""
    line = next((part.strip() for part in (text or "").splitlines() if part.strip()), "")
    if len(line) > MAX_TITLE:
        line = line[:MAX_TITLE - 1] + "…"
    return html.escape(line, quote=False).replace("@", "@\u2060")


class Gh:
    """The GitHub API through the runner's preinstalled `gh` (GH_TOKEN from the job)."""

    def _run(self, args, body=None):
        result = subprocess.run(["gh", "api", "-H", "Accept: application/vnd.github+json"] + args,
                                input=body, capture_output=True, check=False, timeout=120)
        if result.returncode != 0:
            first = next((line.strip() for line in result.stderr.decode("utf-8", "replace").splitlines()
                          if line.strip()), "")
            raise RuntimeError(f"gh api {args[-1]} failed ({result.returncode}): {first[:300]}")
        return result.stdout

    def get_json(self, path):
        return json.loads(self._run([path]).decode("utf-8"))

    def send(self, method, path, payload):
        return json.loads(self._run(["--method", method, "--input", "-", path],
                                    json.dumps(payload).encode("utf-8")).decode("utf-8"))


class DryRun:
    """Reads through the real API, prints what would be sent instead of sending it."""

    def __init__(self, api, log=print):
        self.api, self.log = api, log

    def get_json(self, path):
        return self.api.get_json(path)

    def send(self, method, path, payload):
        self.log(f"--- would {method} {path}")
        for key, value in payload.items():
            self.log(f"{key}: {value}")
        return {}


def _pages(api, path):
    """Every item of a listing, or RuntimeError: a page that isn't a list, or more than MAX_PAGES
    full pages, would leave an issue or a mark unseen (a second issue, a repeated comment)."""
    sep = "&" if "?" in path else "?"
    for page in range(1, MAX_PAGES + 1):
        items = api.get_json(f"{path}{sep}per_page=100&page={page}")
        if not isinstance(items, list):
            raise RuntimeError(f"unexpected listing at {path} (page {page})")
        yield from items
        if len(items) < 100:
            return
    raise RuntimeError(f"more than {MAX_PAGES * 100} items at {path}")


def open_issue(api, repo):
    """The open issue this script wrote (number, body), or None."""
    for issue in _pages(api, f"repos/{repo}/issues?state=open&sort=created&direction=desc"):
        body = issue.get("body")
        if ("pull_request" not in issue and (issue.get("user") or {}).get("login") == BOT
                and isinstance(body, str) and body.startswith(MARKER) and _is_int(issue.get("number"))):
            return issue["number"], body
    return None


def bot_comments(api, repo, number):
    """The bodies of the bot's comments on the issue, oldest first."""
    return [c["body"] for c in _pages(api, f"repos/{repo}/issues/{number}/comments")
            if (c.get("user") or {}).get("login") == BOT and isinstance(c.get("body"), str)]


def branch_head(api, repo):
    """Master's current head commit (40 hex), or None when the answer isn't one."""
    branch = api.get_json(f"repos/{repo}/branches/{BRANCH}")
    sha = (branch.get("commit") or {}).get("sha") if isinstance(branch, dict) else None
    return sha if isinstance(sha, str) and SHA_RE.match(sha) else None


def head_run(api, repo, workflow, head):
    """(state, run): the CI result of master's head, from its push and weekly runs.
    state is "finished" (run is the one that finished last), "running" (one of them, or a rerun,
    hasn't finished) or "none" (no run of the head yet). Each kind is asked for by its event, so
    manual runs of the same commit can't fill the page."""
    runs = []
    for kind in sorted(KINDS):
        data = api.get_json(f"repos/{repo}/actions/workflows/{workflow}/runs"
                            f"?branch={BRANCH}&event={kind}&head_sha={head}&per_page={HEAD_RUNS}")
        listed = data.get("workflow_runs") if isinstance(data, dict) else None
        if not isinstance(listed, list):
            raise RuntimeError(f"unexpected runs listing for {kind}")
        runs += listed
    ours = [r for r in runs if isinstance(r, dict) and r.get("head_sha") == head
            and r.get("event") in KINDS and r.get("head_branch") == BRANCH
            and (r.get("head_repository") or {}).get("full_name") == repo
            and _is_id(r.get("id")) and _is_id(r.get("run_attempt")) and isinstance(r.get("updated_at"), str)]
    if not ours:
        return "none", None
    # While any run (or rerun: it keeps its id) of the head runs, the head has no result yet; then
    # the one that finished last (ISO times compare as text) is the head's state
    if any(r.get("status") != "completed" for r in ours):
        return "running", None
    return "finished", max(ours, key=lambda r: (r["updated_at"], r["id"]))


def failed_jobs(api, repo, run_id, attempt):
    """[(name, url)] of the attempt's jobs that failed, timed out or were cancelled."""
    jobs = []
    for page in range(1, MAX_PAGES + 1):
        data = api.get_json(f"repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs"
                            f"?per_page=100&page={page}")
        listed = data.get("jobs") if isinstance(data, dict) else None
        if not isinstance(listed, list):
            break
        for job in listed:
            if job.get("conclusion") in JOB_FAILED and isinstance(job.get("name"), str):
                url = job.get("html_url")
                name = quiet(job["name"]) + (" (cancelled: a timeout or by hand)" if job["conclusion"] == "cancelled" else "")
                jobs.append((name, url if isinstance(url, str) and url.startswith("https://") else None))
        if len(listed) < 100:
            break
    return jobs


def run_url(server, repo, run):
    url = f"{server}/{repo}/actions/runs/{run['id']}"
    return url + (f"/attempts/{run['run_attempt']}" if run["run_attempt"] > 1 else "")


def failure_entry(run, url, jobs):
    """The text that names one red run: commit, title, run, jobs, and the hidden run mark."""
    title = quiet((run.get("head_commit") or {}).get("message"))
    kind = "weekly CI run" if run.get("event") == "schedule" else "CI run"
    lines = [f"**{run['head_sha'][:7]}** {title}".rstrip(), "",
             f"[{kind} {run['id']}, attempt {run['run_attempt']}]({url}) ended with `{run['conclusion']}`.", ""]
    if jobs:
        lines.append("Failed jobs:")
        lines += [f"- [{name}]({job_url})" if job_url else f"- {name}" for name, job_url in jobs]
    else:
        lines.append("No failed job listed: see the run.")
    lines += ["", RUN_MARK.format(id=run["id"], attempt=run["run_attempt"])]
    return "\n".join(lines) + "\n"


def issue_body(entry):
    return (f"{MARKER}\n"
            "CI failed on master's head. Each further red result of master's head adds a comment; "
            "a passing run of master's head closes this issue (workflow practices §6.6).\n\n" + entry)


def run(event, env, api, log=print):
    """Reconcile the issue after one workflow_run event. Returns a short outcome for the log."""
    repo = env.get("GITHUB_REPOSITORY", "")
    server = env.get("GITHUB_SERVER_URL", "https://github.com")
    if not REPO_RE.match(repo) or not SERVER_RE.match(server):
        return "skipped: unexpected repository or server"
    if env.get("GITHUB_EVENT_NAME") == "schedule":
        # The periodic reconcile: a write that failed (an API error) is made by the next one
        workflow = CI_WORKFLOW
    else:
        wr = event.get("workflow_run") or {}
        if wr.get("event") not in KINDS or wr.get("head_branch") != BRANCH:
            return "skipped: not a push or weekly run of master"
        if (wr.get("head_repository") or {}).get("full_name") != repo:
            return "skipped: not this repository's branch"
        workflow = wr.get("workflow_id")
        if not _is_id(workflow):
            return "skipped: unexpected run fields"

    head = branch_head(api, repo)
    if head is None:
        return "skipped: master's head unknown"
    state, latest = head_run(api, repo, workflow, head)
    if state != "finished":
        return f"waiting: master's head {head[:7]} has {'no finished run' if state == 'running' else 'no run'} yet"
    conclusion = latest.get("conclusion")
    url = run_url(server, repo, latest)
    found = open_issue(api, repo)

    if conclusion in RED:
        entry = failure_entry(latest, url, failed_jobs(api, repo, latest["id"], latest["run_attempt"]))
        if found is None:
            created = api.send("POST", f"repos/{repo}/issues",
                               {"title": f"CI fails on master at {head[:7]}", "body": issue_body(entry)})
            return f"opened #{created.get('number', '?')}"
        number, body = found
        mark = RUN_MARK.format(id=latest["id"], attempt=latest["run_attempt"])
        if mark in body or any(mark in c for c in bot_comments(api, repo, number)):
            return f"#{number}: this run is already there"
        api.send("POST", f"repos/{repo}/issues/{number}/comments", {"body": entry})
        return f"#{number}: commented"

    if conclusion == "success":
        if found is None:
            return "green, no open issue"
        number, _ = found
        # Master may have moved since the head was read: close only on the head's own result
        if branch_head(api, repo) != head:
            return f"#{number}: left open, master moved on from {head[:7]}"
        mark = CLOSE_MARK.format(id=latest["id"], attempt=latest["run_attempt"])
        # A close comment already posted by an earlier try whose PATCH failed: only close now
        if not any(mark in c for c in bot_comments(api, repo, number)):
            api.send("POST", f"repos/{repo}/issues/{number}/comments",
                     {"body": f"CI passes on master's head again at **{head[:7]}**: "
                              f"[CI run {latest['id']}]({url}). Closing.\n\n{mark}\n"})
        api.send("PATCH", f"repos/{repo}/issues/{number}", {"state": "closed", "state_reason": "completed"})
        return f"#{number}: closed"

    return f"skipped: master's head ended with {conclusion}"


def main(argv=None, api=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--dry-run", action="store_true",
                        help="read through the API, print what would be sent, send nothing")
    parser.add_argument("--run-id", type=int,
                        help="with --dry-run: take this CI run as the trigger (repository from --repo)")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""),
                        help="owner/name (default: GITHUB_REPOSITORY)")
    args = parser.parse_args(argv)
    api = api or Gh()
    env = dict(os.environ, GITHUB_REPOSITORY=args.repo)
    if args.run_id is not None:
        if not args.dry_run:
            parser.error("--run-id goes with --dry-run")
        if not REPO_RE.match(args.repo):
            parser.error("--repo owner/name is needed")
        event = {"workflow_run": api.get_json(f"repos/{args.repo}/actions/runs/{args.run_id}")}
    else:
        path = os.environ.get("GITHUB_EVENT_PATH")
        if not path:
            print("GITHUB_EVENT_PATH is not set", file=sys.stderr)
            return 2
        with open(path, encoding="utf-8") as handle:
            event = json.load(handle)
    print(run(event, env, DryRun(api) if args.dry_run else api))
    return 0


if __name__ == "__main__":
    sys.exit(main())
