"""Tests of master_red.py (master-red.yml): how it reconciles the issue with master's head, from
synthetic workflow_run events and API answers. Standard library only.

    python3 -B -m unittest discover -s scripts -p test_master_red.py
"""
import contextlib
import importlib.util
import io
import os
import subprocess
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("master_red", os.path.join(HERE, "master_red.py"))
red = importlib.util.module_from_spec(spec)
spec.loader.exec_module(red)

REPO = "UkrainianWiki/wlxjury"
HEAD = "1111111111111111111111111111111111111111"
OLD = "2222222222222222222222222222222222222222"
ENV = {"GITHUB_REPOSITORY": REPO, "GITHUB_SERVER_URL": "https://github.com"}
BOT = "github-actions[bot]"
UNSET = object()


def ci_run(id_=500, sha=HEAD, conclusion="failure", attempt=1, status="completed", event="push",
           updated="2026-12-23T10:00:00Z", message="Jest 30 in the JS tests (#576)\n\nbody text"):
    return {"id": id_, "run_attempt": attempt, "event": event, "head_branch": "master", "head_sha": sha,
            "status": status, "conclusion": conclusion, "workflow_id": 7, "updated_at": updated,
            "head_repository": {"full_name": REPO}, "head_commit": {"message": message}}


class FakeApi:
    """The API calls master_red makes, answered from lists and dicts; records what it sends."""

    def __init__(self, runs=(), issues=(), comments=None, jobs=(), branch=UNSET, workflow="7"):
        self.runs, self.issues, self.comments = list(runs), list(issues), comments or {}
        self.jobs, self.workflow = list(jobs), workflow
        # branch: one answer, or a list of answers in turn (the last one repeats)
        self.branches = [{"name": "master", "commit": {"sha": HEAD}} if branch is UNSET else branch]
        if isinstance(branch, tuple):
            self.branches = list(branch)
        self.sent, self.pages = [], {}

    def get_json(self, path):
        if path == f"repos/{REPO}/branches/master":
            return self.branches.pop(0) if len(self.branches) > 1 else self.branches[0]
        if path.startswith(f"repos/{REPO}/actions/workflows/{self.workflow}/runs?"):
            sha = path.split("head_sha=")[1].split("&")[0]
            kind = path.split("event=")[1].split("&")[0]
            return {"workflow_runs": [r for r in self.runs if r["head_sha"] == sha and r["event"] == kind]}
        if path in self.pages:
            return self.pages[path]
        if path.startswith(f"repos/{REPO}/issues?"):
            return self.issues if "page=1" in path else []
        if "/comments?" in path:
            number = int(path.split("/issues/")[1].split("/")[0])
            return self.comments.get(number, []) if "page=1" in path else []
        if "/jobs?" in path:
            return {"jobs": self.jobs if "page=1" in path else []}
        raise AssertionError(path)

    def send(self, method, path, payload):
        self.sent.append((method, path, payload))
        return {"number": 42} if path == f"repos/{REPO}/issues" else {}


def event(**changes):
    run = ci_run()
    run.update(changes)
    return {"workflow_run": run}


def issue(number=7, body=None, user=BOT, **extra):
    data = {"number": number, "user": {"login": user}, "body": body if body is not None else red.MARKER + "\nfirst\n"}
    data.update(extra)
    return data


def comment(body, user=BOT):
    return {"user": {"login": user}, "body": body}


JOBS = [{"name": "sbt test (mariadb:10.6.22)", "conclusion": "failure",
         "html_url": "https://github.com/UkrainianWiki/wlxjury/actions/runs/500/job/1"},
        {"name": "sbt test (mariadb:10.11.14)", "conclusion": "success", "html_url": "https://x/2"},
        {"name": "sbt dependency cache", "conclusion": "cancelled", "html_url": None}]


class RedTest(unittest.TestCase):
    def test_opens_an_issue_naming_the_commit_the_failed_jobs_and_the_run(self):
        fake = FakeApi(runs=[ci_run()], jobs=JOBS)
        self.assertEqual(red.run(event(), ENV, fake), "opened #42")
        [(method, path, payload)] = fake.sent
        self.assertEqual((method, path), ("POST", f"repos/{REPO}/issues"))
        self.assertEqual(payload["title"], "CI fails on master at 1111111")
        body = payload["body"]
        self.assertTrue(body.startswith(red.MARKER))
        self.assertIn("**1111111** Jest 30 in the JS tests (#576)\n", body)
        self.assertNotIn("body text", body)
        self.assertIn("(https://github.com/UkrainianWiki/wlxjury/actions/runs/500) ended with `failure`", body)
        self.assertIn("- [sbt test (mariadb:10.6.22)](https://github.com/UkrainianWiki/wlxjury/actions/runs/500/job/1)", body)
        self.assertIn("- sbt dependency cache (cancelled: a timeout or by hand)\n", body)
        self.assertNotIn("10.11.14", body)
        self.assertIn("<!-- master-red-run: 500/1 -->", body)

    def test_comments_on_the_open_issue_instead_of_opening_another(self):
        fake = FakeApi(runs=[ci_run()], issues=[issue()], jobs=JOBS)
        self.assertEqual(red.run(event(), ENV, fake), "#7: commented")
        [(method, path, payload)] = fake.sent
        self.assertEqual((method, path), ("POST", f"repos/{REPO}/issues/7/comments"))
        self.assertIn("<!-- master-red-run: 500/1 -->", payload["body"])

    def test_a_rerun_of_this_job_posts_nothing_twice(self):
        fake = FakeApi(runs=[ci_run()], issues=[issue()], comments={7: [comment("x\n<!-- master-red-run: 500/1 -->")]})
        self.assertEqual(red.run(event(), ENV, fake), "#7: this run is already there")
        self.assertEqual(fake.sent, [])

    def test_a_rerun_of_ci_is_a_new_entry_with_its_attempt(self):
        fake = FakeApi(runs=[ci_run(attempt=2)], issues=[issue()],
                       comments={7: [comment("x\n<!-- master-red-run: 500/1 -->")]})
        self.assertEqual(red.run(event(run_attempt=2), ENV, fake), "#7: commented")
        body = fake.sent[0][2]["body"]
        self.assertIn("/actions/runs/500/attempts/2)", body)
        self.assertIn("<!-- master-red-run: 500/2 -->", body)

    def test_a_timeout_cancels_the_run_and_counts_as_red(self):
        # a job past its timeout-minutes ends cancelled, and so does the run (seen on CI's runs)
        self.assertEqual(red.run(event(), ENV, FakeApi(runs=[ci_run(conclusion="cancelled")])), "opened #42")

    def test_a_weekly_runs_failure_counts(self):
        fake = FakeApi(runs=[ci_run(event="schedule")])
        self.assertEqual(red.run(event(event="schedule"), ENV, fake), "opened #42")
        self.assertIn("[weekly CI run 500, attempt 1]", fake.sent[0][2]["body"])

    def test_ignores_a_users_issue_or_a_pr_with_the_marker(self):
        fake = FakeApi(runs=[ci_run()], issues=[issue(number=8, user="someone"),
                                                issue(number=9, pull_request={"url": "x"}),
                                                issue(number=10, body="quoting " + red.MARKER)])
        self.assertEqual(red.run(event(), ENV, fake), "opened #42")

    def test_a_commit_title_mentions_no_one_and_hides_nothing(self):
        title = "Thanks @someone <!-- master-red-run: 9/9 --> & more"
        fake = FakeApi(runs=[ci_run(message=title)])
        red.run(event(), ENV, fake)
        body = fake.sent[0][2]["body"]
        self.assertNotIn("@someone", body)
        self.assertIn("@\u2060someone &lt;!-- master-red-run: 9/9 --&gt; &amp; more", body)
        self.assertNotIn("<!-- master-red-run: 9/9 -->", body)

    def test_a_run_with_no_head_commit_still_opens(self):
        run = ci_run()
        run["head_commit"] = None
        fake = FakeApi(runs=[run])
        self.assertEqual(red.run(event(), ENV, fake), "opened #42")
        self.assertIn("**1111111**\n", fake.sent[0][2]["body"])


class ReconcileTest(unittest.TestCase):
    def test_a_dropped_event_the_heads_failure_found_by_lookup_opens_the_issue(self):
        # the head's own event was dropped; an older commit's pass triggers this run
        fake = FakeApi(runs=[ci_run(id_=400, sha=OLD, conclusion="success"), ci_run(id_=500)])
        self.assertEqual(red.run(event(id=400, head_sha=OLD, conclusion="success"), ENV, fake), "opened #42")
        self.assertIn("<!-- master-red-run: 500/1 -->", fake.sent[0][2]["body"])

    def test_a_late_pass_of_an_older_commit_leaves_it_open(self):
        fake = FakeApi(runs=[ci_run(id_=400, sha=OLD, conclusion="success"), ci_run(id_=500)],
                       issues=[issue()], comments={7: [comment("<!-- master-red-run: 500/1 -->")]})
        self.assertEqual(red.run(event(id=400, head_sha=OLD, conclusion="success"), ENV, fake),
                         "#7: this run is already there")
        self.assertEqual(fake.sent, [])

    def test_while_the_heads_run_runs_nothing_changes(self):
        fake = FakeApi(runs=[ci_run(status="in_progress", conclusion=None)], issues=[issue()])
        self.assertEqual(red.run(event(head_sha=OLD), ENV, fake),
                         "waiting: master's head 1111111 has no finished run yet")
        self.assertEqual(fake.sent, [])

    def test_a_running_rerun_waits_too(self):
        fake = FakeApi(runs=[ci_run(id_=500, conclusion="success"), ci_run(id_=501, status="queued", conclusion=None)],
                       issues=[issue()])
        self.assertTrue(red.run(event(), ENV, fake).startswith("waiting"))
        self.assertEqual(fake.sent, [])

    def test_the_run_that_finished_last_decides(self):
        runs = [ci_run(id_=500, conclusion="failure", updated="2026-12-23T10:00:00Z"),
                ci_run(id_=600, conclusion="success", event="schedule", updated="2026-12-23T12:00:00Z")]
        fake = FakeApi(runs=runs, issues=[issue()])
        self.assertEqual(red.run(event(), ENV, fake), "#7: closed")

    def test_no_run_of_the_head_yet_changes_nothing(self):
        fake = FakeApi(runs=[ci_run(sha=OLD)], issues=[issue()])
        self.assertEqual(red.run(event(head_sha=OLD), ENV, fake), "waiting: master's head 1111111 has no run yet")
        self.assertEqual(fake.sent, [])

    def test_a_forks_run_of_the_head_does_not_count(self):
        run = ci_run()
        run["head_repository"] = {"full_name": "someone/wlxjury"}
        fake = FakeApi(runs=[run], issues=[issue()])
        self.assertEqual(red.run(event(), ENV, fake), "waiting: master's head 1111111 has no run yet")

    def test_a_malformed_or_missing_branch_answer_leaves_the_issue_open(self):
        for branch in ({}, {"commit": None}, {"commit": {"sha": "abc"}}, [], None):
            fake = FakeApi(runs=[ci_run(conclusion="success")], issues=[issue()], branch=branch)
            self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "skipped: master's head unknown")
            self.assertEqual(fake.sent, [])


class ListingTest(unittest.TestCase):
    def test_a_page_that_isnt_a_list_raises_before_any_write(self):
        fake = FakeApi(runs=[ci_run()])
        fake.issues = {"message": "Server Error"}
        with self.assertRaises(RuntimeError):
            red.run(event(), ENV, fake)
        self.assertEqual(fake.sent, [])

    def test_more_pages_than_the_limit_raise(self):
        class Full(FakeApi):
            def get_json(self, path):
                if path.startswith(f"repos/{REPO}/issues?"):
                    return [issue(number=1, user="someone")] * 100
                return super().get_json(path)
        fake = Full(runs=[ci_run()])
        with self.assertRaises(RuntimeError):
            red.run(event(), ENV, fake)
        self.assertEqual(fake.sent, [])

    def test_manual_runs_of_the_head_cannot_hide_its_push_run(self):
        manual = [ci_run(id_=900 + i, event="workflow_dispatch", conclusion="success") for i in range(40)]
        fake = FakeApi(runs=manual + [ci_run(id_=500)])
        self.assertEqual(red.run(event(), ENV, fake), "opened #42")


class ScheduleTest(unittest.TestCase):
    def test_the_periodic_run_reconciles_without_a_workflow_run(self):
        fake = FakeApi(runs=[ci_run()], workflow="ci.yml")
        env = dict(ENV, GITHUB_EVENT_NAME="schedule")
        self.assertEqual(red.run({"schedule": "23 */3 * * *"}, env, fake), "opened #42")


class GreenTest(unittest.TestCase):
    def test_master_moving_before_the_close_leaves_it_open(self):
        moved = {"commit": {"sha": OLD}}
        fake = FakeApi(runs=[ci_run(conclusion="success")], issues=[issue()],
                       branch=({"commit": {"sha": HEAD}}, moved))
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake),
                         "#7: left open, master moved on from 1111111")
        self.assertEqual(fake.sent, [])

    def test_closes_the_issue_when_masters_head_passes(self):
        fake = FakeApi(runs=[ci_run(conclusion="success")], issues=[issue()])
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "#7: closed")
        (m1, p1, c1), (m2, p2, c2) = fake.sent
        self.assertEqual((m1, p1), ("POST", f"repos/{REPO}/issues/7/comments"))
        self.assertIn("CI passes on master's head again at **1111111**", c1["body"])
        self.assertIn("<!-- master-red-closed: 500/1 -->", c1["body"])
        self.assertEqual((m2, p2, c2), ("PATCH", f"repos/{REPO}/issues/7",
                                        {"state": "closed", "state_reason": "completed"}))

    def test_after_a_failed_patch_the_retry_only_closes(self):
        fake = FakeApi(runs=[ci_run(conclusion="success")], issues=[issue()],
                       comments={7: [comment("passes\n<!-- master-red-closed: 500/1 -->")]})
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "#7: closed")
        self.assertEqual([m for m, _, _ in fake.sent], ["PATCH"])

    def test_green_with_no_open_issue_does_nothing(self):
        fake = FakeApi(runs=[ci_run(conclusion="success")])
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "green, no open issue")
        self.assertEqual(fake.sent, [])


class SkipTest(unittest.TestCase):
    def check_skipped(self, ev, expected, env=ENV):
        fake = FakeApi(runs=[ci_run()], issues=[issue()])
        self.assertEqual(red.run(ev, env, fake), expected)
        self.assertEqual(fake.sent, [])

    def test_a_pr_run_is_skipped_even_from_a_branch_named_master(self):
        self.check_skipped(event(event="pull_request"), "skipped: not a push or weekly run of master")

    def test_another_branch_is_skipped(self):
        self.check_skipped(event(head_branch="release/26.12"), "skipped: not a push or weekly run of master")

    def test_a_forks_branch_is_skipped(self):
        self.check_skipped(event(head_repository={"full_name": "someone/wlxjury"}),
                           "skipped: not this repository's branch")

    def test_a_neutral_head_is_skipped(self):
        fake = FakeApi(runs=[ci_run(conclusion="neutral")], issues=[issue()])
        self.assertEqual(red.run(event(), ENV, fake), "skipped: master's head ended with neutral")
        self.assertEqual(fake.sent, [])

    def test_odd_fields_are_skipped(self):
        self.check_skipped(event(workflow_id=True), "skipped: unexpected run fields")
        self.check_skipped(event(), "skipped: unexpected repository or server",
                           env={"GITHUB_REPOSITORY": "a/b c", "GITHUB_SERVER_URL": "https://github.com"})


class GhTest(unittest.TestCase):
    def test_a_failure_raises_with_ghs_first_error_line(self):
        failed = subprocess.CompletedProcess([], 1, stdout=b"", stderr=b"\ngh: Not Found (HTTP 404)\nmore\n")
        with mock.patch.object(red.subprocess, "run", return_value=failed):
            with self.assertRaises(RuntimeError) as raised:
                red.Gh().get_json("repos/x/y/branches/master")
        self.assertEqual(str(raised.exception),
                         "gh api repos/x/y/branches/master failed (1): gh: Not Found (HTTP 404)")


class MainTest(unittest.TestCase):
    def test_without_the_event_path_it_says_so(self):
        err = io.StringIO()
        with mock.patch.dict(os.environ, {}, clear=True), contextlib.redirect_stderr(err):
            self.assertEqual(red.main([], api=FakeApi()), 2)
        self.assertIn("GITHUB_EVENT_PATH is not set", err.getvalue())

    def test_run_id_goes_with_dry_run(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as raised:
            red.main(["--run-id", "5", "--repo", REPO], api=FakeApi())
        self.assertEqual(raised.exception.code, 2)


class DryRunTest(unittest.TestCase):
    def test_sends_nothing_and_prints_what_it_would_send(self):
        fake, lines = FakeApi(runs=[ci_run()], jobs=JOBS), []
        outcome = red.run(event(), ENV, red.DryRun(fake, log=lines.append))
        self.assertEqual(fake.sent, [])
        self.assertEqual(lines[0], f"--- would POST repos/{REPO}/issues")
        self.assertEqual(outcome, "opened #?")


if __name__ == "__main__":
    unittest.main()
