#!/usr/bin/env python3
"""Open, update and close the "CI fails on master" issue after each CI run on master (master-red.yml).

Runs in a `workflow_run` job after every completed CI run. Only a run of a push to master
counts. A failed run opens the issue, or comments on the one that is open: the commit, the
failed jobs and a link to the run. A passing run closes it with a comment, but only when its
commit is master's current head (CI's runs of different commits overlap). A pass of an older
commit, which can finish after a newer commit's failure, leaves the issue open.

The issue is the open one that github-actions[bot] wrote with MARKER at the start of its body.
Each failure carries a hidden mark with its commit (SHA_MARK, for the reader) and one with its
run and attempt (RUN_MARK), so a rerun of this workflow posts nothing twice. Nothing read from the event or the
API reaches a shell or a `${{ }}` expression: the script reads the event from GITHUB_EVENT_PATH
and calls the API through the runner's `gh`.

    python3 -I scripts/master_red.py                         # in the workflow, with GH_TOKEN set
    python3 scripts/master_red.py --dry-run --run-id N       # what it would do for CI run N
    python3 -B -m unittest discover -s scripts -p test_master_red.py
"""
import argparse
import json
import os
import re
import subprocess
import sys

MARKER = "<!-- wlxjury-master-red -->"
BOT = "github-actions[bot]"
BRANCH = "master"
SHA_MARK = re.compile(r"<!-- master-red-sha: ([0-9a-f]{40}) -->")
RUN_MARK = "<!-- master-red-run: {id}/{attempt} -->"
FAILED = {"failure", "timed_out", "startup_failure"}
JOB_FAILED = {"failure", "timed_out", "cancelled", "startup_failure"}
SHA_RE = re.compile(r"\A[0-9a-f]{40}\Z")
REPO_RE = re.compile(r"\A[A-Za-z0-9_.-]{1,100}/[A-Za-z0-9_.-]{1,100}\Z")
SERVER_RE = re.compile(r"\Ahttps://[A-Za-z0-9.-]+\Z")
MAX_PAGES = 30
MAX_TITLE = 200


def _is_int(value):
    return type(value) is int  # bool is an int subclass: refused


def quiet(text):
    """A line of commit or job text as it may appear in the issue: one line, at most MAX_TITLE
    characters, and an @ that mentions no one (a word joiner after it)."""
    line = next((part.strip() for part in (text or "").splitlines() if part.strip()), "")
    if len(line) > MAX_TITLE:
        line = line[:MAX_TITLE - 1] + "…"
    return line.replace("@", "@\u2060")


class Gh:
    """The GitHub API through the runner's preinstalled `gh` (GH_TOKEN from the job)."""

    def _run(self, args, body=None):
        result = subprocess.run(["gh", "api", "-H", "Accept: application/vnd.github+json"] + args,
                                input=body, capture_output=True, check=False, timeout=120)
        if result.returncode != 0:
            raise RuntimeError(f"gh api {args[-1]} failed ({result.returncode})")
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
    sep = "&" if "?" in path else "?"
    for page in range(1, MAX_PAGES + 1):
        items = api.get_json(f"{path}{sep}per_page=100&page={page}")
        if not isinstance(items, list):
            return
        yield from items
        if len(items) < 100:
            return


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
                jobs.append((quiet(job["name"]), url if isinstance(url, str) and url.startswith("https://") else None))
        if len(listed) < 100:
            break
    return jobs


def failure_entry(run, run_url, jobs):
    """The text that names one failed run: commit, title, run, jobs, and the hidden marks."""
    sha, title = run["head_sha"], quiet(((run.get("head_commit") or {}).get("message")))
    lines = [f"**{sha[:7]}** {title}".rstrip(), "",
             f"[CI run {run['id']}, attempt {run['run_attempt']}]({run_url}) ended with `{run['conclusion']}`.",
             ""]
    if jobs:
        lines.append("Failed jobs:")
        lines += [f"- [{name}]({url})" if url else f"- {name}" for name, url in jobs]
    else:
        lines.append("No failed job listed: see the run.")
    lines += ["", f"<!-- master-red-sha: {sha} -->",
              RUN_MARK.format(id=run["id"], attempt=run["run_attempt"])]
    return "\n".join(lines) + "\n"


def issue_body(entry):
    return (f"{MARKER}\n"
            "CI failed on a push to master. Each further failing run on master adds a comment; "
            "the next passing run closes this issue (workflow practices §6.6).\n\n" + entry)


def run(event, env, api, log=print):
    """Do the job for one workflow_run event. Returns a short outcome for the log."""
    repo = env.get("GITHUB_REPOSITORY", "")
    server = env.get("GITHUB_SERVER_URL", "https://github.com")
    if not REPO_RE.match(repo) or not SERVER_RE.match(server):
        return "skipped: unexpected repository or server"
    wr = event.get("workflow_run") or {}
    if wr.get("event") != "push" or wr.get("head_branch") != BRANCH:
        return "skipped: not a push to master"
    if (wr.get("head_repository") or {}).get("full_name") != repo:
        return "skipped: not this repository's branch"
    run_id, attempt, sha, conclusion = wr.get("id"), wr.get("run_attempt"), wr.get("head_sha"), wr.get("conclusion")
    if not (_is_int(run_id) and run_id > 0 and _is_int(attempt) and attempt > 0
            and isinstance(sha, str) and SHA_RE.match(sha)):
        return "skipped: unexpected run fields"
    run_url = f"{server}/{repo}/actions/runs/{run_id}"
    if attempt > 1:
        run_url += f"/attempts/{attempt}"
    found = open_issue(api, repo)

    if conclusion in FAILED:
        entry = failure_entry(wr, run_url, failed_jobs(api, repo, run_id, attempt))
        if found is None:
            created = api.send("POST", f"repos/{repo}/issues",
                               {"title": f"CI fails on master at {sha[:7]}", "body": issue_body(entry)})
            return f"opened #{created.get('number', '?')}"
        number, body = found
        mark = RUN_MARK.format(id=run_id, attempt=attempt)
        if mark in body or any(mark in c for c in bot_comments(api, repo, number)):
            return f"#{number}: this run is already there"
        api.send("POST", f"repos/{repo}/issues/{number}/comments", {"body": entry})
        return f"#{number}: commented"

    if conclusion == "success":
        if found is None:
            return "green, no open issue"
        number, body = found
        # CI's runs of different commits overlap (ci.yml's concurrency group has the commit), so
        # an older commit's pass can finish after a newer one's failure: only a pass of the
        # branch's current head closes the issue, as every failing commit is that head or before it
        branch = api.get_json(f"repos/{repo}/branches/{BRANCH}")
        head = ((branch.get("commit") or {}).get("sha")) if isinstance(branch, dict) else None
        if head != sha:
            return f"#{number}: left open, {sha[:7]} is not master's head"
        api.send("POST", f"repos/{repo}/issues/{number}/comments",
                 {"body": f"CI passes on master again at **{sha[:7]}**: [CI run {run_id}]({run_url}). Closing."})
        api.send("PATCH", f"repos/{repo}/issues/{number}", {"state": "closed", "state_reason": "completed"})
        return f"#{number}: closed"

    return f"skipped: conclusion {conclusion}"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--dry-run", action="store_true",
                        help="read through the API, print what would be sent, send nothing")
    parser.add_argument("--run-id", type=int,
                        help="with --dry-run: take this CI run as the event (repository from --repo)")
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""),
                        help="owner/name (default: GITHUB_REPOSITORY)")
    args = parser.parse_args(argv)
    api = Gh()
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
