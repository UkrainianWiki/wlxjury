"""Tests of master_red.py (master-red.yml): which issue it opens, comments on or closes, from
synthetic workflow_run events and API answers. Standard library only.

    python3 -B -m unittest discover -s scripts -p test_master_red.py
"""
import importlib.util
import os
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("master_red", os.path.join(HERE, "master_red.py"))
red = importlib.util.module_from_spec(spec)
spec.loader.exec_module(red)

REPO = "UkrainianWiki/wlxjury"
SHA = "1111111111111111111111111111111111111111"
OLD_SHA = "2222222222222222222222222222222222222222"
ENV = {"GITHUB_REPOSITORY": REPO, "GITHUB_SERVER_URL": "https://github.com"}
BOT = "github-actions[bot]"


class FakeApi:
    """The API calls master_red makes, answered from lists and dicts; records what it sends."""

    def __init__(self, issues=(), comments=None, jobs=(), head=SHA):
        self.issues, self.comments, self.jobs = list(issues), comments or {}, list(jobs)
        self.head, self.sent, self.branches = head, [], []

    def get_json(self, path):
        if path.startswith(f"repos/{REPO}/issues?"):
            return self.issues if "page=1" in path else []
        if "/comments?" in path:
            number = int(path.split("/issues/")[1].split("/")[0])
            return self.comments.get(number, []) if "page=1" in path else []
        if "/jobs?" in path:
            return {"jobs": self.jobs if "page=1" in path else []}
        if "/branches/" in path:
            self.branches.append(path.split("/branches/")[1])
            return {"name": "master", "commit": {"sha": self.head}}
        raise AssertionError(path)

    def send(self, method, path, payload):
        self.sent.append((method, path, payload))
        return {"number": 42} if path == f"repos/{REPO}/issues" else {}


def event(**changes):
    run = {"id": 500, "run_attempt": 1, "event": "push", "head_branch": "master", "head_sha": SHA,
           "conclusion": "failure", "head_repository": {"full_name": REPO},
           "head_commit": {"message": "Jest 30 in the JS tests (#576)\n\nbody text"}}
    run.update(changes)
    return {"workflow_run": run}


def issue(number=7, body=None, user=BOT, **extra):
    data = {"number": number, "user": {"login": user},
            "body": body if body is not None else red.MARKER + f"\nfirst\n<!-- master-red-sha: {OLD_SHA} -->\n"}
    data.update(extra)
    return data


def comment(body, user=BOT):
    return {"user": {"login": user}, "body": body}


JOBS = [{"name": "sbt test (mariadb:10.6.22)", "conclusion": "failure",
         "html_url": "https://github.com/UkrainianWiki/wlxjury/actions/runs/500/job/1"},
        {"name": "sbt test (mariadb:10.11.14)", "conclusion": "success", "html_url": "https://x/2"},
        {"name": "sbt dependency cache", "conclusion": "cancelled", "html_url": None}]


class FailureTest(unittest.TestCase):
    def test_opens_an_issue_naming_the_commit_the_failed_jobs_and_the_run(self):
        fake = FakeApi(jobs=JOBS)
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
        self.assertIn("- sbt dependency cache\n", body)
        self.assertNotIn("10.11.14", body)
        self.assertIn(f"<!-- master-red-sha: {SHA} -->", body)
        self.assertIn("<!-- master-red-run: 500/1 -->", body)

    def test_comments_on_the_open_issue_instead_of_opening_another(self):
        fake = FakeApi(issues=[issue()], jobs=JOBS)
        self.assertEqual(red.run(event(), ENV, fake), "#7: commented")
        [(method, path, payload)] = fake.sent
        self.assertEqual((method, path), ("POST", f"repos/{REPO}/issues/7/comments"))
        self.assertIn(f"<!-- master-red-sha: {SHA} -->", payload["body"])

    def test_a_rerun_of_this_workflow_posts_nothing_twice(self):
        fake = FakeApi(issues=[issue()], comments={7: [comment("x\n<!-- master-red-run: 500/1 -->")]})
        self.assertEqual(red.run(event(), ENV, fake), "#7: this run is already there")
        self.assertEqual(fake.sent, [])

    def test_a_rerun_of_ci_is_a_new_entry_with_its_attempt(self):
        fake = FakeApi(issues=[issue()], comments={7: [comment("x\n<!-- master-red-run: 500/1 -->")]})
        self.assertEqual(red.run(event(run_attempt=2), ENV, fake), "#7: commented")
        body = fake.sent[0][2]["body"]
        self.assertIn("/actions/runs/500/attempts/2)", body)
        self.assertIn("<!-- master-red-run: 500/2 -->", body)

    def test_a_timeout_counts_as_a_failure(self):
        self.assertEqual(red.run(event(conclusion="timed_out"), ENV, FakeApi()), "opened #42")

    def test_ignores_a_users_issue_or_a_pr_with_the_marker(self):
        fake = FakeApi(issues=[issue(number=8, user="someone"),
                               issue(number=9, pull_request={"url": "x"}),
                               issue(number=10, body="quoting " + red.MARKER)])
        self.assertEqual(red.run(event(), ENV, fake), "opened #42")

    def test_a_commit_title_mentions_no_one(self):
        fake = FakeApi()
        red.run(event(head_commit={"message": "Thanks @someone"}), ENV, fake)
        body = fake.sent[0][2]["body"]
        self.assertNotIn("@someone", body)
        self.assertIn("@\u2060someone", body)


class SuccessTest(unittest.TestCase):
    def test_closes_the_issue_when_masters_head_passes(self):
        fake = FakeApi(issues=[issue()], comments={7: [comment(f"<!-- master-red-sha: {'3' * 40} -->")]})
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "#7: closed")
        self.assertEqual(fake.branches, ["master"])
        (m1, p1, c1), (m2, p2, c2) = fake.sent
        self.assertEqual((m1, p1), ("POST", f"repos/{REPO}/issues/7/comments"))
        self.assertIn("CI passes on master again at **1111111**", c1["body"])
        self.assertEqual((m2, p2, c2), ("PATCH", f"repos/{REPO}/issues/7",
                                        {"state": "closed", "state_reason": "completed"}))

    def test_a_rerun_that_passes_on_the_failing_head_closes_it(self):
        fake = FakeApi(issues=[issue(body=red.MARKER + f"\n<!-- master-red-sha: {SHA} -->\n")])
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "#7: closed")

    def test_a_late_pass_of_an_older_commit_leaves_it_open(self):
        # the older commit's run finishes after the newer head's failure (overlapping runs)
        fake = FakeApi(issues=[issue()], head=OLD_SHA)
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake),
                         "#7: left open, 1111111 is not master's head")
        self.assertEqual(fake.sent, [])

    def test_green_with_no_open_issue_does_nothing(self):
        fake = FakeApi()
        self.assertEqual(red.run(event(conclusion="success"), ENV, fake), "green, no open issue")
        self.assertEqual(fake.sent, [])


class SkipTest(unittest.TestCase):
    def check_skipped(self, ev, expected, env=ENV):
        fake = FakeApi(issues=[issue()])
        self.assertEqual(red.run(ev, env, fake), expected)
        self.assertEqual(fake.sent, [])

    def test_a_pr_run_is_skipped_even_from_a_branch_named_master(self):
        self.check_skipped(event(event="pull_request"), "skipped: not a push to master")

    def test_another_branch_is_skipped(self):
        self.check_skipped(event(head_branch="release/26.12"), "skipped: not a push to master")

    def test_a_forks_branch_is_skipped(self):
        self.check_skipped(event(head_repository={"full_name": "someone/wlxjury"}),
                           "skipped: not this repository's branch")

    def test_cancelled_is_skipped(self):
        self.check_skipped(event(conclusion="cancelled"), "skipped: conclusion cancelled")

    def test_odd_fields_are_skipped(self):
        self.check_skipped(event(head_sha="not-a-sha"), "skipped: unexpected run fields")
        self.check_skipped(event(id=True), "skipped: unexpected run fields")
        self.check_skipped(event(), "skipped: unexpected repository or server",
                           env={"GITHUB_REPOSITORY": "a/b c", "GITHUB_SERVER_URL": "https://github.com"})


class DryRunTest(unittest.TestCase):
    def test_sends_nothing_and_prints_what_it_would_send(self):
        fake, lines = FakeApi(jobs=JOBS), []
        outcome = red.run(event(), ENV, red.DryRun(fake, log=lines.append))
        self.assertEqual(fake.sent, [])
        self.assertEqual(lines[0], f"--- would POST repos/{REPO}/issues")
        self.assertEqual(outcome, "opened #?")


if __name__ == "__main__":
    unittest.main()
