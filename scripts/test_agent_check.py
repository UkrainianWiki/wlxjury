import contextlib
import datetime
import importlib.util
import io
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

SCRIPT = Path(__file__).with_name("agent-check.py")
spec = importlib.util.spec_from_file_location("agent_check", SCRIPT)
helper = importlib.util.module_from_spec(spec)
spec.loader.exec_module(helper)


class AgentCheckTest(unittest.TestCase):
    def test_sbt_prefixed_benchmark_summary_is_retained(self):
        text = "SQL debug output\n" * 1000
        text += "[info] [pairs] page-juror threads=1 block=1 paired delta mean=1.20 ms\n"
        text += "[success] Total time: 40 s\n"
        summary = helper.summarize(text, 0)
        self.assertIn("paired delta mean=1.20 ms", summary)
        self.assertNotIn("SQL debug output", summary)

    def test_failure_keeps_the_download_error_before_the_last_error_line(self):
        text = "[error]   download error: Caught java.io.IOException (Server returned HTTP response code: 429)\n"
        text += "[error]   not found: /home/runner/.m2/repository/x.pom\n" + "[info] noise\n" * 100
        text += "[error] Total time: 2 s\n"
        self.assertIn("HTTP response code: 429", helper.summarize(text, 1))
        self.assertNotIn("HTTP response code", helper.summarize(text, 0))

    def test_failure_keeps_coursiers_retryable_http_error(self):
        # sbt 1.13's Coursier, after its own retries
        text = "[error]   retryable HTTP error: https://repo1.maven.org/maven2/x/x.pom (HTTP 429)\n"
        text += "[error]   not found: /home/runner/.ivy2/local/x/ivy.xml\n" + "[info] noise\n" * 100
        text += "[error] Total time: 2 s\n"
        self.assertIn("retryable HTTP error", helper.summarize(text, 1))

    def test_success_ignores_expected_application_errors(self):
        text = "[error] s.j.JobScheduler - simulated failure\n" * 1000
        text += "[info] Passed: Total 20, Failed 0, Errors 0, Passed 20\n"
        summary = helper.summarize(text, 0)
        self.assertIn("Passed: Total 20", summary)
        self.assertNotIn("simulated failure", summary)

    def test_failure_keeps_diagnostics_and_bounds_large_output(self):
        text = "noise\n" * 10000 + "[error] app/Foo.scala:12: type mismatch\nactual type\nexpected type\n"
        text += "[error] Compilation failed\n"
        summary = helper.summarize(text, 1)
        self.assertIn("Foo.scala:12", summary)
        self.assertIn("expected type", summary)
        self.assertIn("Compilation failed", summary)
        self.assertLess(len(summary), 6000)

    def test_nonzero_exit_and_raw_log_are_preserved(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "check.log"
            command = [sys.executable, str(SCRIPT), "--log", str(log), "--", sys.executable,
                       "-c", "print('raw marker'); raise SystemExit(7)"]
            result = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(result.returncode, 7)
            self.assertIn("raw marker", log.read_text())
            self.assertIn("exit=7", result.stdout)
            again = subprocess.run(command, capture_output=True, text=True)
            self.assertEqual(again.returncode, 2)
            self.assertEqual(log.read_text().count("raw marker"), 1)

    def run_with_unicode_log(self, encoding):
        """agent-check on a failing command whose log has Cyrillic, typographic quotes and an
        emoji, with PYTHONIOENCODING as given (None: unset)."""
        text = "[error] Помилка “quoted” \U0001F600 failed"
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "check.log"
            command = [sys.executable, str(SCRIPT), "--log", str(log), "--", sys.executable, "-c",
                       "import sys; sys.stdout.buffer.write({!r}.encode('utf-8')); raise SystemExit(1)".format(text)]
            env = {k: v for k, v in os.environ.items() if k not in ("PYTHONIOENCODING", "PYTHONUTF8")}
            if encoding:
                env["PYTHONIOENCODING"] = encoding
            result = subprocess.run(command, capture_output=True, env=env)
            self.assertEqual(result.returncode, 1, result.stderr.decode("utf-8", "replace"))
            self.assertNotIn(b"UnicodeEncodeError", result.stderr)
            return result.stdout

    def test_the_summary_is_utf8_whatever_the_console_code_page(self):
        # a Windows console's code page (cp1252) could not encode the log's text: print() raised
        # UnicodeEncodeError and the summary was lost
        out = self.run_with_unicode_log(None).decode("utf-8")
        self.assertIn("exit=1", out)
        self.assertIn("Помилка", out)

    def test_an_explicit_pythonioencoding_is_kept_with_unencodable_text_replaced(self):
        out = self.run_with_unicode_log("cp1252")
        self.assertIn(b"exit=1", out)
        self.assertIn(b"\x93quoted\x94", out)  # cp1252's typographic quotes, not UTF-8
        self.assertIn(b"[error] ??????? ", out)


# The child starts a grandchild that writes a marker after GRANDCHILD_DELAY s unless it is killed,
# then sleeps far past the timeout.
GRANDCHILD_DELAY = 5
CHILD = r"""
import subprocess, sys, time
marker = sys.argv[1]
grandchild = "import time; time.sleep({delay}); open(r'" + marker + "', 'w').write('alive')"
subprocess.Popen([sys.executable, "-c", grandchild])
print("child started", flush=True)
time.sleep(60)
print("child finished", flush=True)
""".replace("{delay}", str(GRANDCHILD_DELAY))


# One slot unless a test names more: otherwise the host's memory and cores would choose, and the
# user's own AGENT_CHECK_* settings
ENV = {k: v for k, v in os.environ.items() if not k.startswith("AGENT_CHECK_")}
ENV["AGENT_CHECK_SLOTS"] = "1"


def run_check(*args, **env):
    return subprocess.run([sys.executable, str(SCRIPT)] + list(args), capture_output=True, text=True,
                          env=dict(ENV, **env))


class TimeoutTest(unittest.TestCase):
    def test_timeout_stops_the_whole_tree_and_keeps_the_log(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "check.log"
            marker = Path(directory) / "grandchild-alive"
            started = time.monotonic()
            result = run_check("--timeout", "2", "--log", str(log), "--",
                               sys.executable, "-c", CHILD, str(marker))
            self.assertLess(time.monotonic() - started, 30)
            self.assertEqual(result.returncode, 124, result.stdout + result.stderr)
            self.assertIn("TIMED OUT after 2 s", result.stdout)
            self.assertIn("job-object" if os.name == "nt" else "process-group", result.stdout)
            self.assertIn("child started", log.read_text())
            self.assertNotIn("child finished", log.read_text())
            # The grandchild would write its marker GRANDCHILD_DELAY s after it started.
            time.sleep(GRANDCHILD_DELAY + 2)
            self.assertFalse(marker.exists(), "the grandchild survived the timeout")

    def test_zero_timeout_means_no_limit(self):
        with tempfile.TemporaryDirectory() as directory:
            log = Path(directory) / "check.log"
            result = run_check("--timeout", "0", "--log", str(log), "--",
                               sys.executable, "-c", "import time; time.sleep(3); print('done')")
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("done", log.read_text())
            self.assertNotIn("TIMED OUT", result.stdout)

    def test_default_timeout_is_twenty_minutes(self):
        self.assertEqual(helper.DEFAULT_TIMEOUT, 1200)


def start_check(*args):
    return subprocess.Popen([sys.executable, str(SCRIPT)] + list(args),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, env=ENV)


def wait_for(path, text, seconds=20):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if path.exists() and text in path.read_text(errors="replace"):
            return
        time.sleep(0.2)
    raise AssertionError("{!r} never appeared in {}".format(text, path))


class TreeTest(unittest.TestCase):
    """What stops the command's tree when this script is stopped, or can't make a job object."""

    @unittest.skipUnless(os.name == "nt", "a Windows job object")
    def test_a_hard_kill_of_the_script_kills_its_tree_and_the_next_run_removes_its_slot(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            log = Path(directory) / "check.log"
            marker = Path(directory) / "grandchild-alive"
            check = start_check("--lock", str(lock), "--log", str(log), "--",
                                sys.executable, "-c", CHILD, str(marker))
            wait_for(log, "child started")
            check.kill()  # TerminateProcess: no cleanup runs in the script
            check.communicate()
            time.sleep(GRANDCHILD_DELAY + 2)
            self.assertFalse(marker.exists(), "the tree outlived the script")
            self.assertIn("tree=job-object", (lock / "owner").read_text())  # stranded, as by any hard kill
            again = run_check("--lock", str(lock), "--lock-wait", "600", "--log", str(Path(directory) / "again.log"),
                              "--", sys.executable, "-c", "print('ran')")
            # the job closed with the script: nothing of the run is left, so its slot is removed
            self.assertEqual(again.returncode, 0, again.stdout + again.stderr)
            self.assertIn("removed the slot {}".format(lock), again.stdout)
            self.assertIn("its command's job object closed with it", again.stdout)
            self.assertIn("ran", (Path(directory) / "again.log").read_text())
            self.assertFalse(lock.exists())

    @unittest.skipUnless(os.name == "nt", "the taskkill fallback")
    def test_without_a_job_object_taskkill_stops_the_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "grandchild-alive"
            with mock.patch.object(helper, "WindowsJob", side_effect=OSError("no jobs here")), \
                    tempfile.TemporaryFile() as output:
                code, timed_out, method = helper.run_with_timeout(
                    [sys.executable, "-c", CHILD, str(marker)], output, 2, keep_awake=False)
            self.assertTrue(timed_out)
            self.assertEqual(method, "taskkill")
            time.sleep(GRANDCHILD_DELAY + 2)
            self.assertFalse(marker.exists(), "the grandchild survived taskkill /T")

    def test_a_failed_job_object_set_up_kills_the_suspended_child_instead_of_resuming_it(self):
        process = mock.MagicMock(pid=999999, _handle=1234)
        job = mock.MagicMock()
        job.assign.side_effect = TypeError("bad handle")
        with mock.patch.object(helper, "ON_WINDOWS", True), \
                mock.patch.object(helper.subprocess, "Popen", return_value=process), \
                mock.patch.object(helper, "WindowsJob", return_value=job), \
                mock.patch.object(helper, "_resume") as resume:
            with self.assertRaises(TypeError):
                helper._start(["anything"], None, use_job=True)
        resume.assert_not_called()
        process.kill.assert_called_once_with()
        job.close.assert_called_once_with()

    @unittest.skipIf(os.name == "nt", "POSIX signals")
    def test_sigterm_is_forwarded_to_the_group_and_the_lock_released(self):
        import signal
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            log = Path(directory) / "check.log"
            marker = Path(directory) / "grandchild-alive"
            check = start_check("--lock", str(lock), "--log", str(log), "--",
                                sys.executable, "-c", CHILD, str(marker))
            wait_for(log, "child started")
            check.send_signal(signal.SIGTERM)
            _, err = check.communicate(timeout=30)
            self.assertEqual(check.returncode, 128 + signal.SIGTERM, err)
            self.assertIn("STOPPED by signal", err)
            self.assertFalse(lock.exists())
            time.sleep(GRANDCHILD_DELAY + 2)
            self.assertFalse(marker.exists(), "the group outlived the signal")


class KeepAwakeTest(unittest.TestCase):
    """The Windows keep-awake request, with ctypes mocked (on any platform)."""
    SET = helper.ES_CONTINUOUS | helper.ES_SYSTEM_REQUIRED
    RELEASE = helper.ES_CONTINUOUS

    def run_mocked(self, command, timeout, keep_awake=True):
        fake = mock.MagicMock()
        calls = fake.windll.kernel32.SetThreadExecutionState
        with mock.patch.object(helper, "IS_WINDOWS", True), mock.patch.dict(sys.modules, {"ctypes": fake}), \
                tempfile.TemporaryFile() as output:
            # no job object: ctypes is a mock here
            result = helper.run_with_timeout(command, output, timeout, keep_awake=keep_awake, use_job=False)
        return result, [c.args for c in calls.call_args_list]

    def test_request_is_held_during_the_run_and_released_after(self):
        (code, timed_out, _), calls = self.run_mocked([sys.executable, "-c", "pass"], 60)
        self.assertEqual((code, timed_out), (0, False))
        self.assertEqual(calls, [(self.SET,), (self.RELEASE,)])

    def test_request_is_released_on_timeout(self):
        (_, timed_out, _), calls = self.run_mocked([sys.executable, "-c", "import time; time.sleep(30)"], 1)
        self.assertTrue(timed_out)
        self.assertEqual(calls, [(self.SET,), (self.RELEASE,)])

    def test_request_is_released_on_interrupt(self):
        fake = mock.MagicMock()
        calls = fake.windll.kernel32.SetThreadExecutionState
        process = mock.MagicMock(pid=999999)
        process.wait.side_effect = KeyboardInterrupt
        with mock.patch.object(helper, "IS_WINDOWS", True), mock.patch.dict(sys.modules, {"ctypes": fake}), \
                mock.patch.object(helper.subprocess, "Popen", return_value=process), \
                mock.patch.object(helper, "kill_tree") as kill:
            with self.assertRaises(KeyboardInterrupt):
                helper.run_with_timeout(["anything"], None, 60, use_job=False)
        kill.assert_called_once_with(process, None)
        self.assertEqual([c.args for c in calls.call_args_list], [(self.SET,), (self.RELEASE,)])

    def test_allow_sleep_and_other_platforms_make_no_request(self):
        _, calls = self.run_mocked([sys.executable, "-c", "pass"], 60, keep_awake=False)
        self.assertEqual(calls, [])
        fake = mock.MagicMock()
        with mock.patch.object(helper, "IS_WINDOWS", False), mock.patch.dict(sys.modules, {"ctypes": fake}), \
                tempfile.TemporaryFile() as output:
            helper.run_with_timeout([sys.executable, "-c", "pass"], output, 60, use_job=False)
        fake.windll.kernel32.SetThreadExecutionState.assert_not_called()


class LockTest(unittest.TestCase):
    def test_lock_has_an_owner_during_the_run_and_is_removed_after(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            log = Path(directory) / "check.log"
            show = "print(open(r'" + str(lock / "owner") + "').read())"
            result = run_check("--lock", str(lock), "--owner", "test-agent", "--log", str(log), "--",
                               sys.executable, "-c", show)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            owner = log.read_text()
            self.assertIn("owner=test-agent", owner)
            self.assertRegex(owner, r"pid=\d+")
            self.assertRegex(owner, r"started=\d{4}-\d\d-\d\dT")
            self.assertIn("timeout=1200", owner)
            self.assertIn("command=" + sys.executable + " -c", owner)
            self.assertFalse(lock.exists())

    def test_the_owner_file_names_the_commands_tree_once_it_runs(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            log = Path(directory) / "check.log"
            # the owner file is rewritten once the command runs: it looks until it has been
            show = ("import os, time\n"
                    "for _ in range(100):\n"
                    "    text = open(r'" + str(lock / "owner") + "').read()\n"
                    "    if 'tree=' + 'starting' not in text: break\n"  # not in its own command= line
                    "    time.sleep(0.1)\n"
                    "print(text)\n"
                    "print('OWN' + 'GROUP ' + str(os.getpgrp() if hasattr(os, 'getpgrp') else '-'))")
            result = run_check("--lock", str(lock), "--log", str(log), "--", sys.executable, "-c", show)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            owner = log.read_text()
            if os.name == "nt":
                self.assertIn("tree=job-object", owner)
                self.assertNotIn("pgid=", owner)
            else:
                self.assertIn("tree=process-group", owner)
                # the command's own process group, which its children (sbt's test JVMs) are in
                self.assertIn("pgid=" + owner.split("OWNGROUP ")[1].split()[0] + "\n", owner)
            self.assertNotIn("tree=not-started", owner)

    def test_the_command_learns_what_it_was_admitted_as(self):
        show = ("import os; print('gb=' + os.environ.get('AGENT_CHECK_ADMITTED_GB', '-') + ' alone=' + "
                "os.environ.get('AGENT_CHECK_ADMITTED_ALONE', '-'))")
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            for i, (args, env, expected) in enumerate([
                    ([], {}, "gb=5 alone=yes"),
                    (["--run-gb", "8"], {}, "gb=8 alone=yes"),
                    ([], {"AGENT_CHECK_RUN_GB": "6.5"}, "gb=6.5 alone=yes"),
                    (["--run-gb", "2"], {"AGENT_CHECK_SLOTS": "3"}, "gb=2 alone=no"),
                    (["--run-gb", "2", "--exclusive"], {"AGENT_CHECK_SLOTS": "3"}, "gb=2 alone=yes")]):
                log = Path(directory) / "check{}.log".format(i)
                result = run_check("--lock", str(lock), "--log", str(log), *args, "--",
                                   sys.executable, "-c", show, AGENT_CHECK_RESERVE_GB="0", **env)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn(expected, log.read_text(), args)
            # without the lock nothing was admitted, so nothing is said
            log = Path(directory) / "unlocked.log"
            result = run_check("--log", str(log), "--", sys.executable, "-c", show)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("gb=- alone=-", log.read_text())

    def test_a_run_alone_is_admitted_as_no_more_than_the_memory_available(self):
        self.assertEqual(helper.alone_room(10.0, (62.0, 30.0)), 10.0)
        self.assertEqual(helper.alone_room(10.0, (62.0, 10.0)), 10.0)
        # less available: the build is told so, and gives the run the default forks, not 5
        self.assertEqual(helper.alone_room(10.0, (62.0, 8.27)), 8.2)
        self.assertEqual(helper.alone_room(5.0, (16.0, 0.01)), 0.1)
        # unknown memory (macOS, Windows): the run's own figure
        self.assertEqual(helper.alone_room(10.0, None), 10.0)

    @unittest.skipUnless(helper.read_memory(), "memory that can be read (/proc/meminfo)")
    def test_a_run_alone_that_asks_for_more_than_is_available_is_told_what_is(self):
        show = "import os; print('gb=' + os.environ['AGENT_CHECK_ADMITTED_GB'])"
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            log = Path(directory) / "check.log"
            result = run_check("--lock", str(lock), "--log", str(log), "--exclusive", "--run-gb", "1000000", "--",
                               sys.executable, "-c", show)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("lock: alone, admitted as ", result.stdout)
            self.assertLess(float(log.read_text().split("gb=")[1].split()[0]), 1000000)

    def test_admitted_environment_names_the_figure_and_whether_the_run_is_alone(self):
        self.assertEqual(helper.admitted_environment(8.0, False),
                         {"AGENT_CHECK_ADMITTED_GB": "8", "AGENT_CHECK_ADMITTED_ALONE": "no"})
        self.assertEqual(helper.admitted_environment(5.5, True)["AGENT_CHECK_ADMITTED_ALONE"], "yes")

    def test_a_lock_whose_owner_process_is_gone_without_a_tree_line_is_reported_not_removed(self):
        # an owner file of a copy of this script from before the reaper: its command's group is unknown
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            lock.mkdir()
            ended = subprocess.Popen([sys.executable, "-c", "pass"])
            ended.wait()
            (lock / "owner").write_text("owner=killed-agent\npid={}\nhost={}\nstarted={}\ntimeout=1200\n".format(
                ended.pid, helper.socket.gethostname(),
                datetime.datetime.now().astimezone().isoformat(timespec="seconds")))
            started = time.monotonic()
            result = run_check("--lock", str(lock), "--lock-wait", "600", "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertLess(time.monotonic() - started, 30)
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("LOCK OWNER GONE", result.stderr)
            self.assertIn("has no tree= line", result.stderr)
            self.assertIn("owner=killed-agent", result.stderr)
            self.assertTrue((lock / "owner").exists())

    def test_a_lock_with_a_long_timeout_is_stale_only_after_it_plus_five_minutes(self):
        self.assertEqual(helper.stale_after({}), 3600)
        self.assertEqual(helper.stale_after({"timeout": "0"}), 3600)
        self.assertEqual(helper.stale_after({"timeout": "1800"}), 3600)
        self.assertEqual(helper.stale_after({"timeout": "7200"}), 7500)
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            lock.mkdir()
            ninety_minutes_ago = datetime.datetime.now().astimezone() - datetime.timedelta(minutes=90)
            (lock / "owner").write_text("owner=long-run\nstarted={}\ntimeout=7200\n".format(
                ninety_minutes_ago.isoformat(timespec="seconds")))
            result = run_check("--lock", str(lock), "--lock-wait", "1", "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("LOCK BUSY", result.stderr)  # waited for: 90 min < 2 h + 5 min

    def test_a_failed_owner_write_removes_the_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            with mock.patch.object(helper.Path, "write_text", side_effect=OSError("disk full")):
                with self.assertRaises(OSError):
                    helper.acquire_lock(lock, "test-agent", ["sbt"], 1)
            self.assertFalse(lock.exists())

    def test_a_missing_parent_is_a_clear_error(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "missing" / "jvm.lock"
            result = run_check("--lock", str(lock), "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
            self.assertIn("parent directory", result.stderr)
            self.assertNotIn("Traceback", result.stderr)

    def test_lock_is_released_after_a_timeout(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            marker = Path(directory) / "grandchild-alive"
            result = run_check("--lock", str(lock), "--timeout", "1", "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", CHILD, str(marker))
            self.assertEqual(result.returncode, 124, result.stdout + result.stderr)
            self.assertFalse(lock.exists())

    def test_busy_lock_is_waited_for_then_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            lock.mkdir()
            (lock / "owner").write_text(helper.lock_owner_text("other-agent", ["sbt", "test"]))
            result = run_check("--lock", str(lock), "--lock-wait", "1", "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("LOCK BUSY", result.stderr)
            self.assertIn("owner=other-agent", result.stderr)
            self.assertTrue((lock / "owner").exists(), "someone else's lock was touched")

    def test_lock_older_than_an_hour_is_reported_without_waiting(self):
        with tempfile.TemporaryDirectory() as directory:
            lock = Path(directory) / "jvm.lock"
            lock.mkdir()
            two_hours_ago = (datetime.datetime.now().astimezone() - datetime.timedelta(hours=2))
            (lock / "owner").write_text("owner=gone-agent\npid=1\nstarted={}\ncommand=sbt test\n".format(
                two_hours_ago.isoformat(timespec="seconds")))
            started = time.monotonic()
            result = run_check("--lock", str(lock), "--lock-wait", "600", "--log", str(Path(directory) / "c.log"),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertLess(time.monotonic() - started, 30)
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("STALE LOCK", result.stderr)
            self.assertIn("owner=gone-agent", result.stderr)
            self.assertTrue(lock.exists())


# A reservation any host has: where memory can be read, it admits
SMALL = ["--run-gb", "0.001", "--reserve-gb", "0"]
# Runs until the file named by its argument exists (a minute at most)
HOLD = "import pathlib, sys, time\nfor _ in range(600):\n    if pathlib.Path(sys.argv[1]).exists(): break\n    time.sleep(0.1)"


def owner_text(name, minutes_ago=0, pid=None, slots=None, timeout=1200):
    """An owner file as another run on this host wrote it: without `slots`, as a run that is
    alone, a lock taken by hand or a script that knows the one lock only."""
    started = datetime.datetime.now().astimezone() - datetime.timedelta(minutes=minutes_ago)
    text = "owner={}\npid={}\nhost={}\nstarted={}\ntimeout={}\ncwd=.\ncommand=sbt test\n".format(
        name, pid or os.getpid(), helper.socket.gethostname(), started.isoformat(timespec="seconds"), timeout)
    return text + ("slots={}\n".format(slots) if slots else "")


# Linux's owner file names the owner's start (pid_start=), boot and pid namespace (from /proc);
# other hosts' don't
NAMESPACE = helper.this_namespace() or {}
PID_START = (["pid_start"] if helper.process_start_ticks(os.getpid()) is not None else []) + sorted(NAMESPACE)


def hold(slot, text):
    slot.mkdir()
    (slot / "owner").write_text(text)
    return slot


def ended_pid():
    ended = subprocess.Popen([sys.executable, "-c", "pass"])
    ended.wait()
    return ended.pid


class SlotTest(unittest.TestCase):
    """Several runs at once: slot 0 is the lock directory, slot N the directory <lock>.N."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.dir = Path(directory.name)
        self.lock = self.dir / "jvm.lock"
        self.out = io.StringIO()
        self.err = io.StringIO()

    def slot(self, index):
        return helper.slot_path(self.lock, index)

    def acquire(self, slots, memory=(64.0, 60.0), wait=0.3, owner="test-agent", **kwargs):
        """acquire_lock in this process, on a host with `memory` (total, available) GB."""
        with mock.patch.object(helper, "read_memory", return_value=memory), \
                contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(self.err):
            return helper.acquire_lock(self.lock, owner, ["sbt", "test"], wait, slots=slots, **kwargs)

    def check(self, *args, **env):
        return run_check("--lock", str(self.lock), "--log", str(self.dir / "check.log"), *args, **env)

    # the number of slots

    def test_slots_come_from_memory_and_cores(self):
        self.assertFalse(hasattr(helper, "DEFAULT_MAX_SLOTS"))  # no cap (plan decision 1, 2026-12-10)
        self.assertEqual(helper.default_slots((62.7, 50.0), cores=12), 3)   # the cores: 12 / 4
        self.assertEqual(helper.default_slots((62.7, 1.0), cores=12), 3)    # the total, not what is free now
        self.assertEqual(helper.default_slots((125.0, 100.0), cores=128), 23)  # the memory: (125 - 8) / 5
        self.assertEqual(helper.default_slots((125.0, 100.0), cores=64), 16)  # the cores: 64 / 4
        self.assertEqual(helper.default_slots((31.3, 20.0), cores=8), 2)    # two per eight cores
        self.assertEqual(helper.default_slots((31.3, 20.0), cores=64), 4)   # the memory: (31.3 - 8) / 5
        self.assertEqual(helper.default_slots((62.7, 50.0), cores=7), 1)    # one per four cores
        self.assertEqual(helper.default_slots((62.7, 50.0), cores=4), 1)
        self.assertEqual(helper.default_slots((62.7, 50.0), cores=64), 10)  # the memory: (62.7 - 8) / 5
        self.assertEqual(helper.default_slots((15.6, 12.0), cores=16), 1)   # (15.6 - 8) / 5
        self.assertEqual(helper.default_slots((18.0, 12.0), cores=16), 2)
        self.assertEqual(helper.default_slots((3.8, 2.0), cores=16), 1)     # never less than one
        self.assertEqual(helper.default_slots((62.7, 50.0), cores=None), 1)
        self.assertEqual(helper.default_slots((62.7, 50.0), run_gb=20, reserve_gb=8, cores=12), 2)

    def test_unknown_memory_gives_one_slot(self):
        self.assertEqual(helper.default_slots(None, cores=64), 1)

    def test_memory_is_read_from_meminfo(self):
        meminfo = self.dir / "meminfo"
        meminfo.write_text("MemTotal:       65778368 kB\nMemFree:         1000000 kB\n"
                           "MemAvailable:   52428800 kB\nHugePages_Total:       0\n")
        total, available = helper.read_memory(meminfo)
        self.assertAlmostEqual(total, 62.73, places=2)
        self.assertAlmostEqual(available, 50.0, places=2)
        meminfo.write_text("MemTotal:       65778368 kB\nMemFree:         1000000 kB\n")
        self.assertIsNone(helper.read_memory(meminfo))  # no MemAvailable: unknown
        self.assertIsNone(helper.read_memory(self.dir / "missing"))  # macOS, Windows
        with mock.patch.object(helper, "MEMINFO", str(self.dir / "missing")):
            self.assertIsNone(helper.read_memory())

    def test_the_slot_options_are_checked(self):
        for args in (["--slots", "0"], ["--run-gb", "0"], ["--reserve-gb", "-1"], ["--run-gb", "nan"],
                     ["--run-gb", "inf"], ["--reserve-gb", "nan"], ["--reserve-gb", "inf"]):
            result = self.check(*args, "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
            self.assertFalse(self.lock.exists())

    def test_the_slots_come_from_the_flag_then_the_variable_and_exclusive_is_one(self):
        show = "import pathlib, sys; print(pathlib.Path(sys.argv[1], 'owner').read_text())"
        for number, (args, env, expected) in enumerate([
                (["--slots", "2"], {}, "slots=2"),
                ([], {"AGENT_CHECK_SLOTS": "3"}, "slots=3"),
                (["--slots", "2"], {"AGENT_CHECK_SLOTS": "3"}, "slots=2"),
                (["--exclusive"], {"AGENT_CHECK_SLOTS": "3"}, None),
                (["--exclusive", "--slots", "2"], {}, None),
                ([], {"AGENT_CHECK_SLOTS": "1"}, None)]):
            log = self.dir / "{}.log".format(number)
            result = run_check("--lock", str(self.lock), "--log", str(log), *(SMALL + args),
                               "--", sys.executable, "-c", show, str(self.lock), **env)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            if expected:
                self.assertIn(expected, log.read_text())
                self.assertIn("lock: {} (of {} slots)".format(self.lock, expected[-1]), result.stdout)
            else:
                self.assertNotIn("slots=", log.read_text())
                self.assertNotIn("lock:", result.stdout)
            self.assertFalse(self.lock.exists())

    # one slot

    def test_one_slot_is_the_lock_directory_with_the_owner_fields_and_no_others(self):
        slot, text = self.acquire(1, memory=(64.0, 0.1))  # one slot never asks about memory
        self.assertEqual(slot, self.lock)
        self.assertEqual([line.partition("=")[0] for line in text.splitlines()],
                         ["owner", "pid", "host", "started", "timeout", "cwd", "command", "tree"] + PID_START)
        self.assertIn("\ntree=not-started\n", text)
        self.assertEqual((self.lock / "owner").read_text(), text)
        self.assertIsNone(self.acquire(1, owner="second"))
        self.assertIn("LOCK BUSY: gave up waiting for {} after".format(self.lock), self.err.getvalue())
        self.assertRegex(self.out.getvalue(),
                         "^Waiting for {} \\(\\d s old\\), held by:\nowner=test-agent\n".format(re.escape(str(self.lock))))
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"])
        helper.release_lock(slot, text)
        self.assertEqual(os.listdir(str(self.dir)), [])

    # two slots and more

    def test_two_slots_admit_two_runs_and_a_third_waits(self):
        first = self.acquire(2, owner="first")
        second = self.acquire(2, owner="second")
        self.assertEqual((first[0], second[0]), (self.lock, self.slot(1)))
        self.assertEqual(self.slot(1).name, "jvm.lock.1")
        for slot, text in (first, second):
            self.assertEqual((slot / "owner").read_text(), text)
            self.assertIn("slots=2\n", text)
        self.assertIsNone(self.acquire(2, owner="third"))
        busy = self.err.getvalue()
        self.assertIn("LOCK BUSY: gave up waiting for a free slot of {} (2 slots)".format(self.lock), busy)
        self.assertIn("owner=first", busy)
        self.assertIn("owner=second", busy)
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock", "jvm.lock.1"])
        # a freed slot is taken again, the lowest first
        helper.release_lock(*first)
        third = self.acquire(2, owner="third")
        self.assertEqual(third[0], self.lock)
        helper.release_lock(*second)
        helper.release_lock(*third)
        self.assertEqual(os.listdir(str(self.dir)), [])

    def test_two_runs_hold_two_slots_at_once_and_a_third_gives_up(self):
        go = self.dir / "go"
        runs = [start_check("--lock", str(self.lock), "--slots", "2", *SMALL, "--owner", "run-{}".format(n),
                            "--log", str(self.dir / "run-{}.log".format(n)),
                            "--", sys.executable, "-c", HOLD, str(go)) for n in (1, 2)]
        try:
            wait_for(self.lock / "owner", "slots=2")
            wait_for(self.slot(1) / "owner", "slots=2")
            third = self.check("--slots", "2", *SMALL, "--lock-wait", "1", "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(third.returncode, 75, third.stdout + third.stderr)
            self.assertIn("LOCK BUSY", third.stderr)
            self.assertIn("owner=run-1", third.stderr)
            self.assertIn("owner=run-2", third.stderr)
            self.assertFalse((self.dir / "check.log").exists(), "the third run's command ran")
        finally:
            go.write_text("go")
            outputs = [run.communicate(timeout=60) for run in runs]
        self.assertEqual([run.returncode for run in runs], [0, 0], outputs)
        # a run may first print a wait (the other's slot 0 seen before its owner file): the
        # admission line is the one that counts
        admitted = [[line for line in out.splitlines() if line.startswith("lock: ")] for out, _ in outputs]
        self.assertEqual([len(lines) for lines in admitted], [1, 1], outputs)
        self.assertEqual(sorted(lines[0] for lines in admitted),
                         ["lock: {} (of 2 slots)".format(slot) for slot in (self.lock, self.slot(1))])
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["go", "run-1.log", "run-2.log"])

    def test_a_slot_above_the_runs_own_count_is_counted(self):
        hold(self.slot(2), owner_text("counts-three", slots=3))
        first = self.acquire(2)
        self.assertEqual(first[0], self.lock)
        self.assertIsNone(self.acquire(2, owner="second"))  # two are held: slot 1 stays free
        self.assertFalse(self.slot(1).exists())

    # memory

    def test_a_run_is_not_admitted_beside_others_past_the_total_less_the_reserve(self):
        memory = (20.0, 20.0)  # less the 8 GB reserve: two runs of 5 GB, not three
        first = self.acquire(3, memory)
        second = self.acquire(3, memory)
        self.assertEqual((first[0], second[0]), (self.lock, self.slot(1)))
        self.assertIsNone(self.acquire(3, memory))
        self.assertIn("LOCK BUSY: gave up waiting for memory (3 runs, 15 GB in all, don't fit 20.0 GB less 8 GB "
                      "kept free)", self.err.getvalue())
        self.assertIn("Waiting for memory (", self.out.getvalue())
        self.assertFalse(self.slot(2).exists())
        # the reservation and the reserve are the caller's to set; the held slots keep their 5 GB
        self.assertIsNone(self.acquire(3, memory, run_gb=4, reserve_gb=8))  # 5 + 5 + 4 > 12
        third = self.acquire(3, memory, run_gb=4, reserve_gb=6)
        self.assertEqual(third[0], self.slot(2))

    def test_a_run_needs_available_memory_also_for_runs_that_have_just_started(self):
        memory = (64.0, 7.0)
        first = self.acquire(3, memory)  # 7 GB available: one run of 5 GB
        self.assertIsNone(self.acquire(3, memory))
        self.assertIn("7.0 GB available, 10 GB needed", self.err.getvalue())
        self.assertFalse(self.slot(1).exists())
        # the first run is twenty minutes old: what it takes is no longer in the available figure
        (self.lock / "owner").write_text(owner_text("first", minutes_ago=20, slots=3))
        second = self.acquire(3, memory)
        self.assertEqual(second[0], self.slot(1))
        self.assertEqual(first[0], self.lock)

    def test_a_run_with_several_slots_waits_for_memory_even_alone_and_one_slot_never_does(self):
        self.assertIsNone(self.acquire(3, (64.0, 2.0)))
        self.assertIn("LOCK BUSY: gave up waiting for memory (2.0 GB available, 5 GB needed", self.err.getvalue())
        self.assertEqual(os.listdir(str(self.dir)), [])
        self.assertEqual(self.acquire(1, (64.0, 2.0))[0], self.lock)  # as before slots

    def test_each_held_slot_counts_at_its_own_figure(self):
        memory = (30.0, 30.0)  # 22 GB less the reserve
        fixture = self.acquire(3, memory, run_gb=8)
        self.assertIn("run_gb=8\n", fixture[1])
        test_run = self.acquire(3, memory)  # 8 + 5 of 22
        self.assertEqual(test_run[0], self.slot(1))
        self.assertIn("run_gb=5\n", test_run[1])
        # 8 + 5 = 13 held: a third run of 9.5 makes 22.5, past the 22; one of 9 fits
        self.assertIsNone(self.acquire(3, memory, run_gb=9.5))
        self.assertIn("3 runs, 22.5 GB in all, don't fit 30.0 GB less 8 GB kept free", self.err.getvalue())
        self.assertEqual(self.acquire(3, memory, run_gb=9)[0], self.slot(2))

    def test_an_owner_file_without_run_gb_counts_as_the_default(self):
        hold(self.lock, owner_text("old-copy", slots=3))  # a script from before run_gb=
        hold(self.slot(1), owner_text("odd", slots=3) + "run_gb=nonsense\n")
        self.assertEqual(helper.slot_run_gb(self.lock), helper.DEFAULT_RUN_GB)
        self.assertEqual(helper.slot_run_gb(self.slot(1)), helper.DEFAULT_RUN_GB)
        hold(self.slot(2), owner_text("zero", slots=3) + "run_gb=0\n")
        self.assertEqual(helper.slot_run_gb(self.slot(2)), helper.DEFAULT_RUN_GB)
        self.assertIsNone(self.acquire(4, (25.9, 60.0)))  # 4 runs of 5 don't fit 17.9
        self.assertIn("4 runs, 20 GB in all, don't fit 25.9 GB less 8 GB kept free", self.err.getvalue())
        self.assertEqual(self.acquire(4, (28.0, 60.0))[0], self.slot(3))

    def test_young_slots_count_at_their_own_figure_in_the_available_memory(self):
        fixture = self.acquire(3, (64.0, 30.0), run_gb=8)
        self.assertEqual(fixture[0], self.lock)
        self.assertIsNone(self.acquire(3, (64.0, 12.9)))  # 5 for this run and 8 for the young fixture
        self.assertIn("12.9 GB available, 13 GB needed (5 GB for this run and 8 GB for the 1 started in the last "
                      "10 min)", self.err.getvalue())
        self.assertEqual(self.acquire(3, (64.0, 13.0))[0], self.slot(1))

    def test_unknown_memory_leaves_the_slots_alone_to_count(self):
        first = self.acquire(2, None)
        second = self.acquire(2, None)
        self.assertEqual((first[0], second[0]), (self.lock, self.slot(1)))
        self.assertIsNone(self.acquire(2, None))

    @unittest.skipUnless(helper.read_memory(), "memory that can be read (/proc/meminfo)")
    def test_the_memory_options_reach_the_admission(self):
        result = self.check("--slots", "2", "--run-gb", "1000000", "--lock-wait", "1",
                            "--", sys.executable, "-c", "print('ran')")
        self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
        self.assertIn("LOCK BUSY: gave up waiting for memory (", result.stderr)
        result = self.check("--slots", "2", "--lock-wait", "1", "--", sys.executable, "-c", "print('ran')",
                            AGENT_CHECK_RUN_GB="1000000")
        self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
        self.assertFalse(self.lock.exists())

    # a gone or stale owner, slot by slot

    def test_a_gone_owner_without_a_tree_line_in_any_slot_is_reported_and_nothing_is_taken(self):
        hold(self.slot(1), owner_text("killed-agent", pid=ended_pid(), slots=3))
        for mode in (["--slots", "3"] + SMALL, ["--slots", "1"], ["--exclusive"]):
            started = time.monotonic()
            result = self.check(*mode, "--lock-wait", "600", "--", sys.executable, "-c", "print('ran')")
            self.assertLess(time.monotonic() - started, 30)
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("LOCK OWNER GONE: {} names pid".format(self.slot(1)), result.stderr)
            self.assertIn("owner=killed-agent", result.stderr)
            self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock.1"])  # slot 0 was free, and stays so
            self.assertTrue((self.slot(1) / "owner").exists(), "a slot was removed automatically")

    def test_a_stale_slot_is_reported_and_every_abandoned_slot_is_named(self):
        hold(self.lock, owner_text("holds-slot-0", slots=3))
        hold(self.slot(1), owner_text("killed-agent", pid=ended_pid(), slots=3))
        hold(self.slot(2), owner_text("old-agent", minutes_ago=120, slots=3))
        started = time.monotonic()
        result = self.check("--slots", "4", *SMALL, "--lock-wait", "600", "--", sys.executable, "-c", "print('ran')")
        self.assertLess(time.monotonic() - started, 30)
        self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
        self.assertIn("LOCK OWNER GONE: {} names pid".format(self.slot(1)), result.stderr)
        self.assertIn("STALE LOCK: {} is 120 min old".format(self.slot(2)), result.stderr)
        self.assertNotIn("owner=holds-slot-0", result.stderr)
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock", "jvm.lock.1", "jvm.lock.2"])

    def test_a_slot_with_a_long_timeout_is_waited_for_until_it_plus_five_minutes(self):
        hold(self.lock, owner_text("first", slots=2))
        hold(self.slot(1), owner_text("long-run", minutes_ago=90, slots=2, timeout=7200))
        self.assertIsNone(self.acquire(2))
        self.assertIn("LOCK BUSY", self.err.getvalue())  # waited for: 90 min < 2 h + 5 min
        self.assertNotIn("STALE LOCK", self.err.getvalue())

    # a run that is alone, and the lock path of scripts without slots

    def test_a_lock_without_a_slots_line_admits_nobody_else(self):
        # as a script without slots writes it, or a hand (no pid), or nobody yet (no owner file)
        by_hand = "owner=someone\nstarted={}\ncommand=sbt test\n".format(
            datetime.datetime.now().astimezone().isoformat(timespec="seconds"))
        for text in (owner_text("old-script"), by_hand, None):
            self.lock.mkdir()
            if text:
                (self.lock / "owner").write_text(text)
            result = self.check("--slots", "3", *SMALL, "--lock-wait", "1", "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
            self.assertIn("LOCK BUSY: gave up waiting for {} after".format(self.lock), result.stderr)
            self.assertIn(text or "(no owner file)", result.stderr)
            self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"], "a slot was taken beside a run that is alone")
            if text:
                (self.lock / "owner").unlink()
            self.lock.rmdir()

    def test_a_script_without_slots_reads_slot_0_of_a_sharing_run_as_a_held_lock(self):
        slot, text = self.acquire(3)
        self.assertEqual(slot, self.lock)  # the first sharing run takes the path such a script knows
        with self.assertRaises(FileExistsError):
            self.lock.mkdir()  # its whole test
        fields = helper.owner_fields(self.lock)
        self.assertEqual(sorted(fields),
                         sorted(["command", "cwd", "host", "owner", "pid", "run_gb", "slots", "started", "timeout",
                                 "tree"] + PID_START))
        self.assertEqual(fields["run_gb"], "5")
        self.assertFalse(helper.owner_gone(fields))
        self.assertLess(helper.lock_age(self.lock), helper.stale_after(fields))

    def test_a_sharing_run_beside_a_sharing_slot_0_takes_slot_1(self):
        hold(self.lock, owner_text("shares", slots=3))
        result = self.check("--slots", "3", *SMALL, "--", sys.executable, "-c", "print('ran')")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("lock: {} (of 3 slots)".format(self.slot(1)), result.stdout)
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["check.log", "jvm.lock"])

    def test_a_run_that_is_alone_gives_slot_0_back_when_the_others_do_not_empty_in_time(self):
        hold(self.slot(1), owner_text("shares", slots=2))
        self.assertIsNone(self.acquire(1))
        self.assertIn("LOCK BUSY: gave up waiting for the other slots of {} to empty".format(self.lock),
                      self.err.getvalue())
        self.assertIn("owner=shares", self.err.getvalue())
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock.1"])

    def test_a_run_that_is_alone_holds_slot_0_while_the_others_empty_then_runs(self):
        hold(self.slot(1), owner_text("shares", slots=2))
        result = []
        with mock.patch.object(helper, "LOCK_POLL_SECONDS", 0.1):
            alone = threading.Thread(target=lambda: result.append(self.acquire(1, wait=30, owner="alone")))
            alone.start()
            try:
                wait_for(self.lock / "owner", "owner=alone")
                claimed = (self.lock / "owner").read_text()
                self.assertNotIn("slots=", claimed)
                # nobody new is admitted beside the run still going, though a slot is free
                with mock.patch.object(helper, "read_memory", return_value=(64.0, 60.0)), \
                        contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    self.assertIsNone(helper.acquire_lock(self.lock, "newcomer", ["sbt"], 0.3, slots=3))
                self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock", "jvm.lock.1"])
                self.assertTrue(alone.is_alive())
                time.sleep(1.1)  # the owner file's time is in whole seconds
            finally:
                (self.slot(1) / "owner").unlink()
                self.slot(1).rmdir()
                alone.join(timeout=30)
        slot, text = result[0]
        self.assertEqual(slot, self.lock)
        self.assertEqual((self.lock / "owner").read_text(), text)
        self.assertNotEqual(text, claimed)  # a new `started`: the stale clock counts the run, not the wait
        self.assertNotIn("slots=", text)
        self.assertEqual(os.listdir(str(self.lock)), ["owner"])
        helper.release_lock(slot, text)
        self.assertEqual(os.listdir(str(self.dir)), [])

    def test_a_sharing_run_gives_its_slot_back_when_slot_0_was_taken_alone_meanwhile(self):
        hold(self.lock, owner_text("shares", slots=2))
        take = helper.take_slot

        def take_then_slot_0_changes_hands(slot, text):
            taken = take(slot, text)
            # between this run's look and its mkdir, slot 0 was released and taken by a run that is alone
            (self.lock / "owner").write_text(owner_text("alone"))
            return taken

        with mock.patch.object(helper, "take_slot", side_effect=take_then_slot_0_changes_hands) as taking:
            self.assertIsNone(self.acquire(2))
        taking.assert_called_once_with(self.slot(1), mock.ANY)
        self.assertIn("LOCK BUSY: gave up waiting for {} after".format(self.lock), self.err.getvalue())
        self.assertIn("owner=alone", self.err.getvalue())
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"])

    # the stop file

    def test_the_stop_file_stops_the_run_and_gives_the_slot_back(self):
        stop = self.dir / "agent.stop"
        marker = self.dir / "grandchild-alive"
        log = self.dir / "run.log"
        run = start_check("--lock", str(self.lock), "--slots", "2", *SMALL, "--stop-file", str(stop),
                          "--log", str(log), "--", sys.executable, "-c", CHILD, str(marker))
        wait_for(log, "child started")
        self.assertIn("slots=2", (self.lock / "owner").read_text())
        started = time.monotonic()
        stop.write_text("")
        out, err = run.communicate(timeout=30)
        self.assertLess(time.monotonic() - started, 15)
        self.assertEqual(run.returncode, helper.STOP_EXIT, out + err)
        self.assertIn("STOPPED: {} appeared; the command's tree was stopped".format(stop), err)
        self.assertFalse(self.lock.exists(), "the slot was not given back")
        self.assertFalse(stop.exists(), "the stop file was left")
        time.sleep(GRANDCHILD_DELAY + 2)
        self.assertFalse(marker.exists(), "the tree outlived the stop file")

    def test_the_stop_file_ends_a_wait_for_a_slot_holding_nothing(self):
        stop = self.dir / "agent.stop"
        hold(self.lock, owner_text("alone"))
        for mode in (["--slots", "2"] + SMALL, ["--exclusive"]):
            run = start_check("--lock", str(self.lock), *mode, "--lock-wait", "600", "--stop-file", str(stop),
                              "--log", str(self.dir / "never.log"), "--", sys.executable, "-c", "print('ran')")
            time.sleep(2)  # waiting
            started = time.monotonic()
            stop.write_text("")
            out, err = run.communicate(timeout=30)
            self.assertLess(time.monotonic() - started, 10)
            self.assertEqual(run.returncode, helper.STOP_EXIT, out + err)
            self.assertIn("the command was not started", err)
            self.assertFalse((self.dir / "never.log").exists())
            self.assertFalse(stop.exists())
            self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock"])
            self.assertIn("owner=alone", (self.lock / "owner").read_text())

    def test_the_stop_file_ends_a_wait_with_slot_0_claimed_and_gives_it_back(self):
        hold(self.slot(1), owner_text("shares", slots=2))
        stop = self.dir / "agent.stop"
        timer = threading.Timer(1.0, stop.write_text, [""])
        timer.start()
        try:
            with self.assertRaises(helper.StopRequested):
                self.acquire(1, wait=30, stop_file=stop)
        finally:
            timer.cancel()
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["agent.stop", "jvm.lock.1"])

    def test_a_stop_file_there_before_the_start_never_runs_the_command(self):
        stop = self.dir / "agent.stop"
        for lock_args in (["--lock", str(self.lock), "--slots", "2"] + SMALL, ["--lock", str(self.lock)], []):
            stop.write_text("")
            log = self.dir / "never.log"
            result = run_check(*lock_args, "--stop-file", str(stop), "--log", str(log),
                               "--", sys.executable, "-c", "print('ran')")
            self.assertEqual(result.returncode, helper.STOP_EXIT, result.stdout + result.stderr)
            self.assertIn("the command was not started", result.stderr)
            self.assertFalse(log.exists(), "the command ran")
            self.assertFalse(stop.exists())
            self.assertEqual(os.listdir(str(self.dir)), [])

    def test_a_slot_whose_owner_file_is_not_written_yet_is_waited_for(self):
        self.slot(1).mkdir()  # taken by a run that hasn't written its owner file yet
        self.assertIsNone(self.acquire(3))
        self.assertIn("the owner file of {} isn't written yet".format(self.slot(1)), self.err.getvalue())
        self.assertFalse(self.lock.exists())
        (self.slot(1) / "owner").write_text(owner_text("fixture", slots=3) + "run_gb=8\n")
        self.assertEqual(self.acquire(3)[0], self.lock)

    def test_a_fresh_owner_less_slot_is_looked_at_again_soon(self):
        self.slot(1).mkdir()
        sleeps = []
        with mock.patch.object(helper.time, "sleep", side_effect=lambda seconds: sleeps.append(seconds)):
            self.assertIsNone(self.acquire(3, wait=0.5))
        self.assertTrue(sleeps and max(sleeps) <= 0.4, sleeps)  # short retries, not the 15 s poll
        self.assertNotIn("LOCK WITHOUT OWNER", self.err.getvalue())

    def test_an_old_owner_less_slot_is_reported_at_once_and_left(self):
        for index in (1, 0):
            slot = self.slot(index)
            slot.mkdir()
            old = time.time() - helper.OWNERLESS_SECONDS - 30
            os.utime(str(slot), (old, old))
            for mode in (["--slots", "3"] + SMALL, ["--exclusive"]):
                started = time.monotonic()
                result = self.check(*mode, "--lock-wait", "600", "--", sys.executable, "-c", "print('ran')")
                self.assertLess(time.monotonic() - started, 30)
                self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
                self.assertIn("LOCK WITHOUT OWNER: {} has had no owner file for".format(slot), result.stderr)
                self.assertFalse((self.dir / "check.log").exists())
                self.assertEqual(os.listdir(str(self.dir)), [slot.name])
            slot.rmdir()

    def test_an_exclusive_run_waits_for_a_fresh_owner_less_slot(self):
        self.slot(1).mkdir()
        result = self.check("--exclusive", "--lock-wait", "1", "--", sys.executable, "-c", "print('ran')")
        self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
        self.assertIn("LOCK BUSY", result.stderr)
        self.assertNotIn("LOCK WITHOUT OWNER", result.stderr)
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock.1"])

    def test_a_slot_claimed_by_another_run_between_the_check_and_the_claim_is_counted(self):
        memory = (20.0, 20.0)  # 12 GB less the reserve
        take = helper.take_slot

        def a_fixture_first(slot, text):
            if slot == self.lock and not self.slot(1).exists():
                hold(self.slot(1), owner_text("fixture", slots=3) + "run_gb=8\n")  # after this run's check
            return take(slot, text)

        with mock.patch.object(helper, "take_slot", side_effect=a_fixture_first) as taking:
            self.assertIsNone(self.acquire(3, memory, wait=0.5))  # 8 + 5 don't fit 12
        taking.assert_called_once_with(self.lock, mock.ANY)  # claimed, then given back
        self.assertIn("2 runs, 13 GB in all, don't fit 20.0 GB less 8 GB kept free", self.err.getvalue())
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock.1"])

    def test_a_run_that_is_alone_does_not_start_when_its_owner_file_could_not_be_refreshed(self):
        hold(self.slot(1), owner_text("shares", slots=2))
        threading.Timer(0.5, lambda: (self.slot(1) / "owner").unlink() or self.slot(1).rmdir()).start()
        with mock.patch.object(helper, "restamp", return_value=False):
            self.assertIsNone(self.acquire(1, wait=30))
        self.assertIn("could not refresh the owner file of {}; giving it back".format(self.lock), self.err.getvalue())
        self.assertEqual(os.listdir(str(self.dir)), [])

    def test_on_windows_a_signal_or_the_stop_file_stops_the_job_without_a_process_group(self):
        for stop in (helper.Terminated(21), helper.StopRequested("x.stop")):
            process = mock.MagicMock(pid=999999)
            process.wait.side_effect = stop
            job = mock.MagicMock()
            with mock.patch.object(helper, "ON_WINDOWS", True), \
                    mock.patch.object(helper, "_start", return_value=(process, job, "job-object")), \
                    mock.patch.object(helper, "kill_tree") as kill_tree, \
                    mock.patch.object(helper.os, "killpg", create=True) as killpg:
                with self.assertRaises(type(stop)):
                    helper._run_with_timeout(["anything"], None, 10)
            killpg.assert_not_called()
            kill_tree.assert_called_once_with(process, job)
            job.close.assert_called_once_with()

    def test_a_slot_taken_first_by_another_run_is_not_taken_twice(self):
        take = helper.take_slot

        def another_run_first(slot, text):
            if slot == self.lock:
                hold(slot, owner_text("faster", slots=2))  # between this run's look and its mkdir
            return take(slot, text)

        with mock.patch.object(helper, "take_slot", side_effect=another_run_first) as taking:
            slot, text = self.acquire(2, wait=5)
        self.assertEqual([call.args[0] for call in taking.call_args_list], [self.lock, self.slot(1)])
        self.assertEqual(slot, self.slot(1))
        self.assertIn("owner=faster", (self.lock / "owner").read_text())
        self.assertIn("owner=test-agent", (self.slot(1) / "owner").read_text())

    # an empty or unparseable owner file

    def make_old(self, slot):
        old = time.time() - helper.OWNERLESS_SECONDS - 30
        for path in (slot / "owner", slot):
            if path.exists():
                os.utime(str(path), (old, old))

    def test_an_empty_owner_file_is_a_claim_in_progress_and_waited_for(self):
        for index in (1, 0):
            for content in ("", "garbage\n", "owner=half-written\n"):
                slot = self.slot(index)
                hold(slot, content)
                for slots in (3, 1):
                    sleeps = []
                    self.err = io.StringIO()
                    with mock.patch.object(helper.time, "sleep", side_effect=lambda seconds: sleeps.append(seconds)):
                        self.assertIsNone(self.acquire(slots, wait=0.5))
                    self.assertNotIn("LOCK WITHOUT OWNER", self.err.getvalue())
                    self.assertIn("LOCK BUSY", self.err.getvalue())
                    self.assertTrue(sleeps and max(sleeps) <= 0.4, sleeps)  # short retries, not the 15 s poll
                    self.assertEqual(os.listdir(str(self.dir)), [slot.name])
                    self.assertEqual((slot / "owner").read_text(), content)
                (slot / "owner").unlink()
                slot.rmdir()

    def test_an_empty_owner_file_counts_as_not_written_for_memory(self):
        hold(self.slot(1), "")
        self.assertIsNone(self.acquire(3))
        self.assertIn("the owner file of {} isn't written yet".format(self.slot(1)), self.err.getvalue())

    def test_an_old_empty_owner_file_is_reported_at_once_and_left(self):
        for index in (1, 0):
            for content in ("", "garbage\n"):
                slot = self.slot(index)
                hold(slot, content)
                self.make_old(slot)
                for mode in (["--slots", "3"] + SMALL, ["--exclusive"]):
                    started = time.monotonic()
                    result = self.check(*mode, "--lock-wait", "600", "--", sys.executable, "-c", "print('ran')")
                    self.assertLess(time.monotonic() - started, 30)
                    self.assertEqual(result.returncode, 75, result.stdout + result.stderr)
                    self.assertIn("LOCK WITHOUT OWNER: {} has had an owner file without pid= or started= "
                                  "(empty or unparseable) for".format(slot), result.stderr)
                    self.assertFalse((self.dir / "check.log").exists())
                    self.assertEqual(os.listdir(str(self.dir)), [slot.name])
                    self.assertEqual((slot / "owner").read_text(), content, "an abandoned slot was touched")
                (slot / "owner").unlink()
                slot.rmdir()

    def test_the_owner_file_is_written_in_one_step(self):
        written = []
        write_text = helper.Path.write_text
        replace = helper.os.replace

        def spy_write(path, *args, **kwargs):
            written.append(path.name)
            return write_text(path, *args, **kwargs)

        def spy_replace(source, target):
            # the owner file appears whole: when it is put in place, its text is complete
            self.assertFalse(os.path.exists(target) and os.path.getsize(target) == 0)
            self.assertEqual(Path(source).read_text(encoding="utf-8"), text_box[0])
            return replace(source, target)

        text_box = [helper.lock_owner_text("test-agent", ["sbt"], slots=2)]
        with mock.patch.object(helper.Path, "write_text", spy_write), \
                mock.patch.object(helper.os, "replace", side_effect=spy_replace) as replaced:
            self.assertTrue(helper.take_slot(self.lock, text_box[0]))
        self.assertNotIn("owner", written)  # never written in place
        self.assertEqual(written, ["owner.new"])
        replaced.assert_called_once_with(str(self.lock / "owner.new"), str(self.lock / "owner"))
        self.assertEqual(os.listdir(str(self.lock)), ["owner"])
        self.assertEqual((self.lock / "owner").read_text(), text_box[0])

    def test_a_kill_before_the_owner_file_is_in_place_leaves_no_slot(self):
        with mock.patch.object(helper.os, "replace", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                helper.take_slot(self.lock, helper.lock_owner_text("test-agent", ["sbt"]))
        self.assertEqual(os.listdir(str(self.dir)), [])

    # the queue: waiters in arrival order

    def queue(self):
        return helper.queue_path(self.lock)

    def ticket(self, owner="earlier", pid=None, host=None, seconds_ago=0.0, wait=3600, prefix="", suffix="",
               untouched=0.0):
        """A ticket as another waiter wrote it, `seconds_ago` before now, last touched `untouched`
        seconds ago."""
        self.queue().mkdir(exist_ok=True)
        nanos = time.time_ns() - int(seconds_ago * 1e9)
        name = "{}{:020d}-{}-{}{}".format(prefix, nanos, pid or os.getpid(), host or helper.ticket_host(), suffix)
        path = self.queue() / name
        path.write_text("owner={}\npid={}\nwait={:g}\n".format(owner, pid or os.getpid(), wait))
        if untouched:
            old = time.time() - untouched
            os.utime(str(path), (old, old))
        return path

    def test_the_queue_is_beside_the_slots_and_not_a_slot(self):
        self.assertEqual(self.queue(), self.dir / "jvm.lock-queue")
        self.ticket()
        self.assertEqual(helper.held_slots(self.lock), [])

    def test_a_run_that_finds_a_slot_and_nobody_queued_takes_it_at_once_without_a_ticket(self):
        with mock.patch.object(helper, "join_queue") as joining:
            first = self.acquire(2)
            second = self.acquire(2, owner="second")
        self.assertEqual((first[0], second[0]), (self.lock, self.slot(1)))
        joining.assert_not_called()
        self.assertFalse(self.queue().exists())
        # one that has to wait takes a place, and gives it up when it stops waiting
        self.assertIsNone(self.acquire(2, owner="third"))
        self.assertFalse(self.queue().exists())

    def test_a_newer_waiter_does_not_take_a_free_slot_while_an_older_ticket_is_queued(self):
        earlier = self.ticket(seconds_ago=1)  # this process: alive
        for slots in (2, 1):
            self.err = io.StringIO()
            self.assertIsNone(self.acquire(slots, owner="newer"))
            self.assertIn("LOCK BUSY: gave up waiting for its turn (1 run(s) queued ahead in {})".format(self.queue()),
                          self.err.getvalue())
            self.assertIn("owner=earlier", self.err.getvalue())
            self.assertIn("Waiting for its turn", self.out.getvalue())
            self.assertEqual(os.listdir(str(self.dir)), [self.queue().name], "a slot was taken past the queue")
            self.assertEqual(os.listdir(str(self.queue())), [earlier.name], "the newer run's ticket was left")
        earlier.unlink()
        self.assertEqual(self.acquire(2)[0], self.lock)

    def test_the_oldest_waiter_takes_the_freed_slot_and_its_ticket_goes(self):
        held = hold(self.lock, owner_text("running"))  # alone: nobody is admitted beside it
        result = []
        with mock.patch.object(helper, "LOCK_POLL_SECONDS", 0.1):
            first = threading.Thread(target=lambda: result.append(self.acquire(2, wait=30, owner="first-waiter")))
            first.start()
            try:
                deadline = time.monotonic() + 20
                while not (self.queue().exists() and os.listdir(str(self.queue()))):
                    self.assertLess(time.monotonic(), deadline, "the waiter wrote no ticket")
                    time.sleep(0.05)
                [name] = os.listdir(str(self.queue()))
                self.assertIn("owner=first-waiter\n", (self.queue() / name).read_text())
                self.assertIn("exclusive=no\n", (self.queue() / name).read_text())
                # a newcomer queues behind it rather than behind the held slot alone
                with mock.patch.object(helper, "read_memory", return_value=(64.0, 60.0)), \
                        contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as err:
                    self.assertIsNone(helper.acquire_lock(self.lock, "newcomer", ["sbt"], 0.3, slots=2))
                self.assertIn("gave up waiting for its turn (1 run(s) queued ahead", err.getvalue())
                self.assertIn("owner=first-waiter", err.getvalue())
            finally:
                (held / "owner").unlink()
                held.rmdir()
                first.join(timeout=30)
        slot, text = result[0]
        self.assertEqual(slot, self.lock)
        self.assertIn("owner=first-waiter", text)
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"], "the ticket or the queue was left")
        helper.release_lock(slot, text)

    def test_an_exclusive_waiter_leaves_the_queue_when_it_holds_slot_0_and_the_queue_behind_it_waits(self):
        hold(self.slot(1), owner_text("shares", slots=2))
        result = []
        with mock.patch.object(helper, "LOCK_POLL_SECONDS", 0.1):
            alone = threading.Thread(target=lambda: result.append(self.acquire(1, wait=30, owner="alone")))
            alone.start()
            try:
                wait_for(self.lock / "owner", "owner=alone")
                self.assertFalse(self.queue().exists())  # took slot 0 at once: no ticket
                with mock.patch.object(helper, "read_memory", return_value=(64.0, 60.0)), \
                        contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as err:
                    self.assertIsNone(helper.acquire_lock(self.lock, "shared", ["sbt"], 0.3, slots=3))
                self.assertIn("LOCK BUSY: gave up waiting for {} after".format(self.lock), err.getvalue())
            finally:
                (self.slot(1) / "owner").unlink()
                self.slot(1).rmdir()
                alone.join(timeout=30)
        slot, text = result[0]
        helper.release_lock(slot, text)
        self.assertEqual(os.listdir(str(self.dir)), [])

    def test_a_ticket_whose_process_is_gone_is_skipped_and_removed(self):
        dead = ended_pid()
        gone = self.ticket(owner="killed-waiter", pid=dead, seconds_ago=5)
        half = self.ticket(owner="killed-writing", pid=dead, seconds_ago=4, prefix=".", suffix=".tmp")
        slot, text = self.acquire(2)
        self.assertEqual(slot, self.lock)
        self.assertFalse(gone.exists())
        self.assertFalse(half.exists())
        self.assertEqual(os.listdir(str(self.queue())), [])

    def test_a_touched_ticket_is_honoured_from_any_host_however_old(self):
        # queued two hours ago on another host, its waiter still looking: live
        other = self.ticket(owner="elsewhere", pid=1, host="another-host", seconds_ago=2 * 3600, wait=600)
        self.assertIsNone(self.acquire(2))
        self.assertIn("owner=elsewhere", self.err.getvalue())
        self.assertTrue(other.exists())
        self.assertFalse(self.lock.exists())

    def test_an_untouched_ticket_is_dead_whatever_its_host_or_pid_and_is_removed(self):
        for host, pid in ((None, os.getpid()), ("another-host", 1)):  # a live (or reused) pid; another host
            self.out = io.StringIO()
            silent = self.ticket(owner="silent", pid=pid, host=host, seconds_ago=200,
                                 untouched=helper.TICKET_DEAD_SECONDS + 10)
            slot, text = self.acquire(2)
            self.assertEqual(slot, self.lock)
            self.assertFalse(silent.exists(), "a ticket without a heartbeat was left")
            self.assertIn("removed queue ticket {} (owner=silent): untouched for".format(silent.name),
                          self.out.getvalue())
            helper.release_lock(slot, text)

    def test_dead_tickets_are_named_in_the_lock_busy_report(self):
        hold(self.lock, owner_text("running"))
        gone = self.ticket(owner="killed-waiter", pid=ended_pid(), seconds_ago=30)
        self.assertIsNone(self.acquire(2))
        self.assertIn("removed queue ticket {} (owner=killed-waiter): pid".format(gone.name), self.err.getvalue())
        self.assertIn("no longer runs", self.err.getvalue())
        self.assertEqual(self.out.getvalue().count("removed queue ticket"), 1)  # once, not on every look

    def test_a_waiter_touches_its_ticket_on_every_look_and_writes_it_again_if_removed(self):
        hold(self.lock, owner_text("running"))
        looks = []

        def look(seconds, stop_file=None):
            [name] = os.listdir(str(self.queue()))
            path = self.queue() / name
            looks.append((name, time.time() - path.stat().st_mtime, seconds))
            if len(looks) == 1:
                old = time.time() - 600
                os.utime(str(path), (old, old))  # as if untouched for ten minutes
            elif len(looks) == 2:
                path.unlink()  # removed by another waiter (after a suspend, say)
                self.queue().rmdir()
            else:
                raise KeyboardInterrupt

        with mock.patch.object(helper, "pause", side_effect=look):
            with self.assertRaises(KeyboardInterrupt):
                self.acquire(2, wait=30)
        self.assertEqual(len(looks), 3)
        self.assertEqual(len(set(name for name, _, _ in looks)), 1, "the ticket lost its place")
        self.assertLess(looks[1][1], 5, "the ticket was not touched")
        self.assertLess(looks[2][1], 5)
        self.assertFalse(self.queue().exists())

    def test_the_head_of_the_queue_looks_more_often_than_the_others(self):
        hold(self.lock, owner_text("running"))
        for ahead, expected in ((False, helper.HEAD_POLL_SECONDS), (True, helper.LOCK_POLL_SECONDS)):
            earlier = self.ticket(seconds_ago=1) if ahead else None
            pauses = []

            def look(seconds, stop_file=None):
                pauses.append(seconds)
                raise KeyboardInterrupt

            with mock.patch.object(helper, "pause", side_effect=look):
                with self.assertRaises(KeyboardInterrupt):
                    self.acquire(2, wait=600)
            self.assertEqual(pauses, [expected])
            if earlier:
                earlier.unlink()
        self.assertLess(helper.HEAD_POLL_SECONDS, helper.LOCK_POLL_SECONDS)
        self.assertGreater(helper.TICKET_DEAD_SECONDS, 2 * helper.LOCK_POLL_SECONDS)

    def test_joining_the_queue_retries_any_os_error_then_is_a_lock_error(self):
        write = helper.write_ticket
        failures = [PermissionError("delete pending"), FileNotFoundError("folder removed")]

        def flaky(path, text):
            if failures:
                raise failures.pop(0)
            return write(path, text)

        with mock.patch.object(helper, "write_ticket", side_effect=flaky), \
                mock.patch.object(helper.time, "sleep"):
            path = helper.join_queue(self.lock, "owner=x\n")
        self.assertEqual(path.read_text(), "owner=x\n")
        with mock.patch.object(helper, "write_ticket", side_effect=PermissionError("delete pending")), \
                mock.patch.object(helper.time, "sleep"):
            with self.assertRaises(helper.LockError) as raised:
                helper.join_queue(self.lock, "owner=x\n")
        self.assertIn("can't write a ticket into the queue", str(raised.exception))
        self.assertIn("delete pending", str(raised.exception))

    def test_a_slot_with_only_owner_new_is_reported_with_its_text(self):
        slot = self.slot(1)
        slot.mkdir()
        (slot / "owner.new").write_text(owner_text("killed-renaming", slots=3))  # killed before the rename
        self.make_old(slot)
        self.assertIsNone(self.acquire(3, wait=30))
        self.assertIn("LOCK WITHOUT OWNER: {} has had no owner file for".format(slot), self.err.getvalue())
        self.assertIn("owner.new (never renamed to owner):\nowner=killed-renaming", self.err.getvalue())
        self.assertEqual(os.listdir(str(slot)), ["owner.new"])

    def test_the_ticket_is_removed_when_the_wait_is_interrupted(self):
        hold(self.lock, owner_text("running"))
        for stop in (helper.Terminated(15), KeyboardInterrupt(), helper.StopRequested("x.stop")):
            seen = []

            def interrupted(seconds, stop_file=None):
                seen.append(os.listdir(str(self.queue())))
                raise stop

            with mock.patch.object(helper, "pause", side_effect=interrupted):
                with self.assertRaises(type(stop)):
                    self.acquire(2, wait=30)
            self.assertEqual(len(seen), 1)
            self.assertEqual(len(seen[0]), 1, "no ticket while waiting")
            self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"], "the ticket was left")

    @unittest.skipIf(os.name == "nt", "POSIX signals")
    def test_sigterm_while_waiting_removes_the_ticket(self):
        import signal
        hold(self.lock, owner_text("running"))
        run = start_check("--lock", str(self.lock), "--slots", "2", *SMALL, "--lock-wait", "600",
                          "--log", str(self.dir / "never.log"), "--", sys.executable, "-c", "print('ran')")
        try:
            deadline = time.monotonic() + 20
            while not (self.queue().exists() and os.listdir(str(self.queue()))):
                self.assertLess(time.monotonic(), deadline, "the waiter wrote no ticket")
                time.sleep(0.05)
        finally:
            run.send_signal(signal.SIGTERM)
            out, err = run.communicate(timeout=30)
        self.assertEqual(run.returncode, 128 + signal.SIGTERM, out + err)
        self.assertEqual(os.listdir(str(self.dir)), ["jvm.lock"])


if __name__ == "__main__":
    unittest.main()


# Holds the reapers' mutex of the lock named by its second argument until it is killed
MUTEX_HOLDER = r"""
import importlib.util, sys, time
from pathlib import Path
spec = importlib.util.spec_from_file_location("agent_check", sys.argv[1])
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)
with check.reap_mutex(Path(sys.argv[2]), 5) as mutex:
    print("held" if mutex.held else "not held", flush=True)
    time.sleep(60)
"""


def gone_text(name="killed-agent", pid=None, tree="not-started", **fields):
    """An owner file of a run on this host whose pid no longer runs (or `pid`), with `tree=`
    (None: no such line, as a copy of this script from before the reaper wrote it)."""
    text = owner_text(name, pid=pid or ended_pid())
    if tree is not None:
        text += "tree={}\n".format(tree)
    return text + "".join("{}={}\n".format(k, v) for k, v in dict(NAMESPACE, **fields).items() if v is not None)


class ReapTest(unittest.TestCase):
    """A slot whose owner is verifiably gone is removed by the next run; any other is left."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.dir = Path(directory.name)
        self.lock = self.dir / "jvm.lock"
        self.out = io.StringIO()
        self.err = io.StringIO()

    def reap(self, slot=None):
        with contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(self.err):
            return helper.reap_gone(self.lock, slot or self.lock)

    def acquire(self, slots=1, wait=0.3):
        with mock.patch.object(helper, "read_memory", return_value=(64.0, 60.0)), \
                contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(self.err):
            return helper.acquire_lock(self.lock, "test-agent", ["sbt", "test"], wait, slots=slots)

    def check(self, *args, log="check.log"):
        return run_check("--lock", str(self.lock), "--lock-wait", "600", "--log", str(self.dir / log), *args,
                         "--", sys.executable, "-c", "print('ran')")

    def living_group(self):
        """A process that leads a process group of its own until the test ends: (its pid, a stop)."""
        release = self.dir / "release-{}".format(time.monotonic_ns())
        member = subprocess.Popen([sys.executable, "-c", HOLD, str(release)], start_new_session=True)

        def stop():
            release.touch()
            member.wait(timeout=30)
        self.addCleanup(lambda: member.poll() is not None or stop())
        return member.pid, stop

    # what is removed

    def test_a_gone_owner_that_had_not_started_its_command_is_removed_and_the_slot_taken(self):
        hold(self.lock, gone_text())
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("agent-check: removed the slot {}: its owner, pid ".format(self.lock), result.stdout)
        self.assertIn("which is not running, and it had not started its command. Its owner file was:\n"
                      "owner=killed-agent\n", result.stdout)
        self.assertIn("ran", (self.dir / "check.log").read_text())
        # no slot, no tombstone: only the log and the reapers' mutex file
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["check.log", "jvm.lock-reap"])

    def test_gone_owners_in_several_slots_are_all_removed(self):
        hold(self.lock, gone_text("first", slots=3))
        hold(helper.slot_path(self.lock, 2), gone_text("second", slots=3))
        slot, text = self.acquire(slots=3)
        self.assertEqual(slot, self.lock)
        self.assertIn("owner=first", self.out.getvalue())
        self.assertIn("owner=second", self.out.getvalue())
        self.assertFalse(helper.slot_path(self.lock, 2).exists())
        helper.release_lock(slot, text)

    def test_a_gone_owner_whose_process_group_is_empty_is_removed(self):
        if os.name == "nt":
            self.skipTest("POSIX process groups")
        pgid, stop = self.living_group()
        stop()
        hold(self.lock, gone_text(tree="process-group", pgid=pgid))
        self.assertEqual(self.reap(), "reaped")
        self.assertIn("and its command's process group {} has no process left".format(pgid), self.out.getvalue())
        self.assertFalse(self.lock.exists())

    @unittest.skipIf(os.name == "nt", "POSIX process groups")
    def test_a_hard_killed_runs_slot_is_kept_while_its_command_runs_then_removed(self):
        release = self.dir / "release"
        check = start_check("--lock", str(self.lock), "--log", str(self.dir / "first.log"), "--",
                            sys.executable, "-c", HOLD, str(release))
        self.addCleanup(release.touch)
        wait_for(self.lock / "owner", "tree=process-group")
        pgid = int(helper.owner_fields(self.lock)["pgid"])
        check.kill()  # SIGKILL: no cleanup; the command's group runs on
        check.communicate()
        kept = self.check(log="second.log")
        self.assertEqual(kept.returncode, 75, kept.stdout + kept.stderr)
        self.assertIn("LOCK OWNER GONE: {} names pid {}".format(self.lock, check.pid), kept.stderr)
        self.assertIn("but its command's process group {} still has processes".format(pgid), kept.stderr)
        self.assertTrue((self.lock / "owner").exists())
        release.touch()
        deadline = time.monotonic() + 20
        while helper.group_alive(pgid) and time.monotonic() < deadline:
            time.sleep(0.1)
        removed = self.check(log="third.log")
        self.assertEqual(removed.returncode, 0, removed.stdout + removed.stderr)
        self.assertIn("removed the slot {}: its owner, pid {} on this host, which is not running, and its "
                      "command's process group {} has no process left".format(self.lock, check.pid, pgid),
                      removed.stdout)
        self.assertIn("ran", (self.dir / "third.log").read_text())

    @unittest.skipUnless(helper.process_start_ticks(os.getpid()) is not None, "Linux's /proc")
    def test_a_reused_pid_is_told_by_its_start_where_proc_shows_it(self):
        mine = str(helper.process_start_ticks(os.getpid()))
        host = helper.socket.gethostname()
        fields = dict(NAMESPACE, host=host, pid=str(os.getpid()), tree="not-started")
        self.assertIsNone(helper.owner_verdict(dict(fields, pid_start=mine)))  # the owner itself
        self.assertIsNone(helper.owner_verdict(fields))  # no pid_start=: reads as alive, kept
        removable, why = helper.owner_verdict(dict(fields, pid_start=str(int(mine) + 1)))
        self.assertTrue(removable)
        self.assertIn("which now names another process", why)

    # what is left

    def test_a_running_owner_is_not_touched(self):
        hold(self.lock, gone_text(pid=os.getpid(), pid_start=helper.process_start_ticks(os.getpid()) or ""))
        before = (self.lock / "owner").read_text()
        self.assertIsNone(self.reap())
        self.assertIsNone(self.acquire())
        self.assertIn("LOCK BUSY", self.err.getvalue())
        self.assertNotIn("removed", self.out.getvalue())
        self.assertEqual((self.lock / "owner").read_text(), before)

    def test_another_hosts_owner_is_not_touched(self):
        text = gone_text().replace("host=" + helper.socket.gethostname(), "host=another-host")
        hold(self.lock, text)
        self.assertIsNone(self.reap())
        self.assertIsNone(self.acquire())
        self.assertIn("LOCK BUSY", self.err.getvalue())  # waited for: its pid can't be looked at
        self.assertEqual((self.lock / "owner").read_text(), text)

    def test_a_gone_owner_whose_process_group_has_a_process_left_is_reported_not_removed(self):
        if os.name == "nt":
            self.skipTest("POSIX process groups")
        pgid, stop = self.living_group()
        text = gone_text(tree="process-group", pgid=pgid)
        hold(self.lock, text)
        self.assertIsNone(self.reap())
        self.assertIsNone(self.acquire(wait=600))
        self.assertIn("LOCK OWNER GONE: {} names pid".format(self.lock), self.err.getvalue())
        self.assertIn("but its command's process group {} still has processes".format(pgid), self.err.getvalue())
        self.assertEqual((self.lock / "owner").read_text(), text)
        stop()
        self.assertEqual(self.reap(), "reaped")  # once the group is empty

    def test_only_a_tree_this_platform_can_check_is_removed(self):
        host = helper.socket.gethostname()
        posix = os.name != "nt"
        for on_windows in (False, True):
            # the namespace this run would write, and read as its own, on that platform
            with mock.patch.object(helper, "ON_WINDOWS", on_windows):
                mine = helper.this_namespace() or {}
            gone = dict(mine, host=host, pid=str(ended_pid()))
            cases = [
                ("not-started", True, "it had not started its command"),
                ("job-object", on_windows, "job object closed with it" if on_windows
                 else "a Windows job object, which this host can't see"),
                ("starting", False, "stopped while starting its command"),
                ("taskkill", False, "without a job object"),
                ("something-else", False, "isn't one this script knows"),
                (None, False, "has no tree= line")]
            if on_windows:
                cases.append(("process-group", False, "a POSIX process group, which Windows can't see"))
            elif posix:
                cases.append(("process-group", False, "names no process group"))  # no pgid=
            for tree, removable, why in cases:
                fields = dict(gone, tree=tree) if tree else dict(gone)
                # the pid is gone on either platform (Windows' own pid_alive needs its kernel32)
                with mock.patch.object(helper, "ON_WINDOWS", on_windows), \
                        mock.patch.object(helper, "pid_alive", return_value=False):
                    verdict = helper.owner_verdict(fields)
                self.assertEqual(verdict[0], removable, (on_windows, tree))
                self.assertIn(why, verdict[1], (on_windows, tree))
        for tree in ("starting", "taskkill", None):
            with self.subTest(tree=tree):
                text = gone_text(tree=tree)
                hold(self.lock, text)
                self.assertIsNone(self.reap())
                self.assertEqual((self.lock / "owner").read_text(), text)
                (self.lock / "owner").unlink()
                self.lock.rmdir()
        # no pid, or none that names a process
        self.assertIsNone(helper.owner_verdict({"host": host}))
        self.assertIsNone(helper.owner_verdict({"host": host, "pid": "0", "tree": "not-started"}))

    @unittest.skipUnless(NAMESPACE, "Linux's /proc")
    def test_on_linux_only_an_owner_of_this_pid_namespace_and_boot_is_removed(self):
        self.assertEqual(sorted(NAMESPACE), ["boot_id", "pid_ns"])
        for fields, why in [
                ({"pid_ns": None, "boot_id": None}, "=(none) isn't this run's"),  # an older file, or another platform's
                ({"pid_ns": "1"}, "pid_ns=1 isn't this run's"),  # a container that shares the hostname
                ({"boot_id": "another-boot"}, "boot_id=another-boot isn't this run's")]:
            with self.subTest(fields=fields):
                text = gone_text(**fields)
                hold(self.lock, text)
                self.assertIsNone(self.reap())
                self.assertIsNone(self.acquire(wait=600))
                self.assertIn("LOCK OWNER GONE: {} names pid".format(self.lock), self.err.getvalue())
                self.assertIn(why, self.err.getvalue())
                self.assertEqual((self.lock / "owner").read_text(), text)
                (self.lock / "owner").unlink()
                self.lock.rmdir()
        hold(self.lock, gone_text())
        self.assertEqual(self.reap(), "reaped")  # its own namespace and boot

    def test_where_there_is_no_proc_an_owner_without_a_namespace_is_judged_as_before(self):
        host = helper.socket.gethostname()
        gone = {"host": host, "pid": str(ended_pid()), "tree": "not-started"}
        with mock.patch.object(helper, "this_namespace", return_value=None):  # macOS, Windows
            self.assertTrue(helper.owner_verdict(gone)[0])
            # a file a Linux wrote under this host's name (WSL beside Windows): its pids aren't these
            removable, why = helper.owner_verdict(dict(gone, pid_ns="4026531836", boot_id="b"))
        self.assertFalse(removable)
        self.assertIn("names a Linux pid namespace", why)

    # races

    def test_two_reapers_remove_a_gone_slot_once_and_never_the_slot_of_a_run_that_took_it(self):
        dead = ended_pid()
        for round_ in range(20):
            hold(self.lock, gone_text(pid=dead))
            fresh = helper.lock_owner_text("newcomer-{}".format(round_), ["sbt"])
            start = threading.Barrier(3)
            outcomes, taken = [], []

            def reaper():
                start.wait()
                outcomes.append(helper.reap_gone(self.lock, self.lock))

            def taker():
                start.wait()
                deadline = time.monotonic() + 20
                while time.monotonic() < deadline:
                    if helper.take_slot(self.lock, fresh):
                        taken.append(True)
                        return

            threads = [threading.Thread(target=f) for f in (reaper, reaper, taker)]
            with contextlib.redirect_stdout(self.out), contextlib.redirect_stderr(self.err):
                for thread in threads:
                    thread.start()
                for thread in threads:
                    thread.join(30)
            self.assertEqual(taken, [True], round_)
            self.assertEqual(outcomes.count("reaped"), 1, outcomes)
            self.assertEqual((self.lock / "owner").read_text(), fresh, "the new run's slot was removed")
            helper.release_lock(self.lock, fresh)
        self.assertEqual(sorted(os.listdir(str(self.dir))), ["jvm.lock-reap"])  # no tombstone left

    def test_a_slot_another_reaper_removed_and_a_run_took_before_the_mutex_is_left(self):
        hold(self.lock, gone_text())
        fresh = helper.lock_owner_text("newcomer", ["sbt"])
        real = helper.reap_mutex
        interleaved = []

        def mutex(lock, wait=None):
            if not interleaved:
                interleaved.append(True)
                # between this reaper's look and its mutex: the other reaper, then a new run
                self.assertEqual(helper.reap_gone(self.lock, self.lock), "reaped")
                self.assertTrue(helper.take_slot(self.lock, fresh))
            return real(lock, wait)

        with mock.patch.object(helper, "reap_mutex", side_effect=mutex):
            self.assertEqual(self.reap(), "retry")
        self.assertEqual((self.lock / "owner").read_text(), fresh)

    def test_a_run_cannot_take_the_slot_between_the_reapers_check_and_its_rename(self):
        hold(self.lock, gone_text())
        fresh = helper.lock_owner_text("newcomer", ["sbt"])
        real = helper._entomb
        tried = []

        def contested(slot, tomb):
            tried.append(helper.take_slot(slot, fresh))  # the slot still exists: mkdir fails
            real(slot, tomb)

        with mock.patch.object(helper, "_entomb", side_effect=contested):
            self.assertEqual(self.reap(), "reaped")
        self.assertEqual(tried, [False])
        self.assertTrue(helper.take_slot(self.lock, fresh))  # once it is gone
        self.assertEqual((self.lock / "owner").read_text(), fresh)

    # the reapers' mutex

    def test_the_mutex_of_a_killed_holder_is_free_again_and_a_held_one_is_waited_for(self):
        hold(self.lock, gone_text())
        holder = subprocess.Popen([sys.executable, "-c", MUTEX_HOLDER, str(SCRIPT), str(self.lock)],
                                  stdout=subprocess.PIPE, text=True, env=ENV)
        self.addCleanup(lambda: holder.poll() is not None or (holder.kill(), holder.wait()))
        self.assertEqual(holder.stdout.readline().strip(), "held")
        with helper.reap_mutex(self.lock, 0.2) as mutex:
            self.assertFalse(mutex.held)
        with mock.patch.object(helper, "REAP_WAIT_SECONDS", 0.2):
            self.assertEqual(self.reap(), "busy")
            # a run waits for it, as for a held slot: neither removed nor reported
            self.assertIsNone(self.acquire(wait=0.5))
        self.assertIn("LOCK BUSY", self.err.getvalue())
        self.assertNotIn("LOCK OWNER GONE", self.err.getvalue())
        self.assertTrue((self.lock / "owner").exists())
        holder.kill()  # a hard kill: the kernel gives its lock back, nothing is left to remove
        holder.wait()
        holder.stdout.close()
        self.assertEqual(self.reap(), "reaped")
        self.assertFalse(self.lock.exists())

    def test_a_mutex_held_past_the_bound_is_reported_with_the_slot(self):
        hold(self.lock, gone_text())
        holder = subprocess.Popen([sys.executable, "-c", MUTEX_HOLDER, str(SCRIPT), str(self.lock)],
                                  stdout=subprocess.PIPE, text=True, env=ENV)
        self.addCleanup(lambda: holder.poll() is not None or (holder.kill(), holder.wait()))
        self.addCleanup(holder.stdout.close)
        self.assertEqual(holder.stdout.readline().strip(), "held")
        started = time.monotonic()
        with mock.patch.object(helper, "REAP_WAIT_SECONDS", 0.1), \
                mock.patch.object(helper, "REAP_GIVE_UP_SECONDS", 0.5), \
                mock.patch.object(helper, "LOCK_POLL_SECONDS", 0.2), \
                mock.patch.object(helper, "HEAD_POLL_SECONDS", 0.2):
            self.assertIsNone(self.acquire(wait=600))
        self.assertLess(time.monotonic() - started, 30)
        self.assertIn("gave up removing {} after".format(self.lock), self.err.getvalue())
        self.assertIn("the reapers' mutex {} is held by another process".format(helper.reap_mutex_path(self.lock)),
                      self.err.getvalue())
        self.assertIn("LOCK OWNER GONE: {} names pid".format(self.lock), self.err.getvalue())
        self.assertIn("but it could not be removed", self.err.getvalue())
        self.assertTrue((self.lock / "owner").exists())

    def test_a_failed_rename_is_tried_again_on_the_next_look_and_reported_only_if_it_keeps_failing(self):
        hold(self.lock, gone_text())
        real = helper._entomb
        failures = [PermissionError("sharing violation")] * 2

        def flaky(slot, tomb):
            if failures:
                raise failures.pop()
            real(slot, tomb)

        with mock.patch.object(helper, "_entomb", side_effect=flaky), \
                mock.patch.object(helper, "HEAD_POLL_SECONDS", 0.1):
            slot, text = self.acquire(wait=600)
        self.assertEqual(slot, self.lock)
        self.assertIn("removed the slot", self.out.getvalue())
        self.assertNotIn("LOCK OWNER GONE", self.err.getvalue())
        helper.release_lock(slot, text)
        # always failing: reported after the bound, with the error, and left
        hold(self.lock, gone_text())
        with mock.patch.object(helper, "_entomb", side_effect=PermissionError("sharing violation")), \
                mock.patch.object(helper, "REAP_GIVE_UP_SECONDS", 0.5), \
                mock.patch.object(helper, "HEAD_POLL_SECONDS", 0.1):
            self.assertIsNone(self.acquire(wait=600))
        self.assertIn("renaming it failed: sharing violation", self.err.getvalue())
        self.assertIn("LOCK OWNER GONE", self.err.getvalue())
        self.assertTrue((self.lock / "owner").exists())

    # the command's start

    def main(self, *args):
        """main() in this process (its signal handlers mocked): (exit code, stdout, stderr)."""
        argv = ["agent-check.py", "--lock", str(self.lock), "--log", str(self.dir / "main.log")] + list(args)
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.object(sys, "argv", argv), mock.patch("signal.signal"), \
                mock.patch.dict(os.environ, {"AGENT_CHECK_SLOTS": "1"}), \
                contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = helper.main()
        return code, out.getvalue(), err.getvalue()

    def test_the_owner_file_says_starting_until_the_command_runs_and_such_a_slot_is_kept(self):
        seen = []
        real = helper._start

        def spy(command, output, use_job):
            # the moment before the command starts: what a kill of this script would leave
            seen.append((self.lock / "owner").read_text())
            return real(command, output, use_job)

        with mock.patch.object(helper, "_start", side_effect=spy):
            code, out, err = self.main("--", sys.executable, "-c", "print('ran')")
        self.assertEqual(code, 0, out + err)
        self.assertEqual(len(seen), 1)
        self.assertIn("\ntree=starting\n", seen[0])
        left = seen[0].replace("pid={}\n".format(os.getpid()), "pid={}\n".format(ended_pid()))
        hold(self.lock, left)
        self.assertIsNone(self.reap())
        removable, why = helper.owner_verdict(helper.parse_owner(left))
        self.assertFalse(removable)
        self.assertIn("tree=starting", why)
        self.assertEqual((self.lock / "owner").read_text(), left)

    def test_the_command_does_not_start_if_the_owner_file_cannot_say_it_is_starting(self):
        marker = self.dir / "ran"
        real = helper.write_owner

        def full_disk(slot, text):
            if "tree=starting" in text:
                raise OSError("No space left on device")
            return real(slot, text)

        with mock.patch.object(helper, "write_owner", side_effect=full_disk):
            code, out, err = self.main("--", sys.executable, "-c", "open(r'{}', 'w').close()".format(marker))
        self.assertEqual(code, 2, out + err)
        self.assertIn("could not write tree=starting into the owner file of {}; the command was not started "
                      "and the slot is given back".format(self.lock), err)
        self.assertFalse(marker.exists())
        self.assertFalse(self.lock.exists())

    # a previous boot (Linux): every process of it is gone

    def booted(self, minutes_ago):
        """This boot as if it had started `minutes_ago`."""
        return mock.patch.object(helper, "boot_time", return_value=time.time() - minutes_ago * 60)

    @unittest.skipUnless(NAMESPACE, "Linux's /proc")
    def test_an_owner_from_a_previous_boot_is_removed_whatever_its_pid_and_tree(self):
        # its pid runs now (another process of this boot) and its tree would be reported
        text = owner_text("before-the-outage", minutes_ago=120) + "tree=process-group\npgid=1\n" + \
            "boot_id=an-earlier-boot\npid_ns={}\n".format(NAMESPACE["pid_ns"])
        hold(self.lock, text)
        with self.booted(30):
            slot, held = self.acquire()
        self.assertEqual(slot, self.lock)
        self.assertIn("removed the slot {}: its owner, pid {} on this host, which ran in a previous boot "
                      "(boot_id=an-earlier-boot, not this boot's; started=".format(self.lock, os.getpid()),
                      self.out.getvalue())
        self.assertIn("owner=before-the-outage", self.out.getvalue())
        helper.release_lock(slot, held)

    @unittest.skipUnless(NAMESPACE, "Linux's /proc")
    def test_another_boot_id_that_started_after_this_boot_is_kept_and_reported(self):
        # a machine of the same name sharing the folder: its run started after this boot
        text = gone_text(boot_id="another-machine")
        hold(self.lock, text)
        with self.booted(30):
            self.assertIsNone(self.reap())
            self.assertIsNone(self.acquire(wait=600))
        self.assertIn("LOCK OWNER GONE: {} names pid".format(self.lock), self.err.getvalue())
        self.assertIn("boot_id=another-machine isn't this run's", self.err.getvalue())
        self.assertEqual((self.lock / "owner").read_text(), text)
        # with a pid that runs here, it is waited for and left
        alive = text.replace("pid={}\n".format(helper.owner_fields(self.lock)["pid"]), "pid={}\n".format(os.getpid()))
        (self.lock / "owner").write_text(alive)
        with self.booted(30):
            self.assertIsNone(self.acquire())
        self.assertIn("LOCK BUSY", self.err.getvalue())
        self.assertEqual((self.lock / "owner").read_text(), alive)

    @unittest.skipUnless(NAMESPACE, "Linux's /proc")
    def test_an_older_scripts_owner_file_from_before_this_boot_is_removed(self):
        # no boot_id=, tree= or namespace: as the script before the reaper wrote it, from a POSIX checkout
        text = owner_text("old-script", minutes_ago=120).replace("cwd=.\n", "cwd=/srv/checkout\n")
        hold(self.lock, text)
        with self.booted(60):
            self.assertEqual(self.reap(), "reaped")
        self.assertIn("which ran before this boot (started=", self.out.getvalue())
        self.assertFalse(self.lock.exists())
        # kept: one that started after this boot; one from a Windows checkout (WSL's machine may
        # have booted after it started); a newer copy's file without boot_id= (another platform's);
        # and any where the boot time can't be read
        for kept, booted in [(text, 150), (text.replace("cwd=/srv/checkout", "cwd=C:\\work\\checkout"), 60),
                             (text + "tree=job-object\n", 60), (text, None)]:
            with self.subTest(kept=kept, booted=booted):
                hold(self.lock, kept)
                with mock.patch.object(helper, "boot_time",
                                       return_value=None if booted is None else time.time() - booted * 60):
                    self.assertIsNone(self.reap())
                self.assertEqual((self.lock / "owner").read_text(), kept)
                (self.lock / "owner").unlink()
                self.lock.rmdir()

    @unittest.skipUnless(NAMESPACE, "Linux's /proc")
    def test_the_boot_time_is_read_from_proc(self):
        booted = helper.boot_time()
        self.assertLess(booted, time.time())
        self.assertGreater(booted, time.time() - 400 * 24 * 3600)
