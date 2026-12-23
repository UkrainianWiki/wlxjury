#!/usr/bin/env python3
"""Run a check with a full disk log and bounded, failure-focused console output.

A run has a time limit (--timeout, default 1200 s; 0 means none). When it runs out, the whole
process tree is stopped, the log is kept, a "TIMED OUT after N s" line is printed and the exit
code is 124. On Windows the command starts suspended in a Job Object with
JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE (the sbt launcher JVM, its forked test JVM, anything they
start): a timeout terminates the job, and so does this script's own death, a hard kill included;
`taskkill /T /F` only if the job can't be made (the exit line says which: tree=job-object or
tree=taskkill). On a normal exit, closing the job kills anything the command left running (an
`sbt --client` server, a daemon): this script is not for commands that start daemons.
Elsewhere the command gets its own process group: SIGTERM, SIGHUP or SIGINT to
this script is forwarded to that group, which is then killed (exit 128 + the signal). On Windows
Ctrl+C and Ctrl+Break (SIGBREAK) stop the job's tree. The deadline is checked against
time.monotonic() in short polls: on Windows that is GetTickCount64(), which counts sleep and
hibernation, so a run the host slept past is stopped soon after it wakes; Linux's
CLOCK_MONOTONIC doesn't count a suspend.

A hard kill of this script (TerminateProcess, which is what Node's child.kill() and Python's
Popen.terminate() do on Windows, or a POSIX SIGKILL) runs none of its cleanup: the tree goes with
the job on Windows (a POSIX SIGKILL leaves the command's process group running), and a slot of
the lock stays, which the next run removes once its owner is verifiably gone (below). A caller that must
stop it names a file with --stop-file and creates it: within about two seconds the run, or the
wait for a slot, stops as on SIGTERM, the slot is given back, the file is removed and the exit is
143. That works on every platform, also where no signal reaches the script (a detached process
on Windows).

On Windows, while the command runs, the waiting thread holds a keep-awake request
(SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED), released at the end, a timeout or
an interrupt included), so idle sleep (e.g. on battery after a power cut) doesn't stop a long run.
The display may sleep; lid and power-button actions and critical-battery hibernation still
apply. --allow-sleep opts out.

--lock takes a slot of the shared sbt lock (default: $AGENT_CHECK_LOCK, else .sbt-jvm.lock in the
folder that holds the repository and its worktrees), writes an `owner`
file inside it (who, PID, host, start time, timeout, working directory, command, what the
command's process tree is; written to `owner.new` and renamed, so it is never seen empty or
half-written) and removes both at exit, a timeout included. Slot 0 is the lock directory itself, slot N the directory beside it
named <lock>.N. The number of slots (--slots, $AGENT_CHECK_SLOTS) is 1 unless the host's memory
and cores allow more (default_slots): with one slot the run is alone, as --exclusive asks for on
any host. With more, a run takes the lowest free slot, writes `slots=` and `run_gb=` (--run-gb,
the memory it reserves) into its owner file, and is admitted only if memory allows it, each held
slot counted at its own run_gb (memory_refusal; Linux's /proc/meminfo). A slot 0
whose owner file has no `slots=` line (a run that must be alone, a lock taken by hand, a script
that knows the one lock only) admits nobody else, and a run that must be alone holds slot 0
while it waits for the other slots to empty. The command learns what it was admitted as from
$AGENT_CHECK_ADMITTED_GB (its --run-gb; a run alone, which doesn't wait for memory, no more than
the memory available when it was admitted: alone_room) and $AGENT_CHECK_ADMITTED_ALONE (yes when
it holds the whole lock): build.sbt sizes the test forks by them (testing practices §8.5).

A held slot is waited for (--lock-wait), and so is memory. A slot whose owner is verifiably
gone is removed (reap_gone), and the run goes on: its owner file names this host and, on Linux,
this run's boot and pid namespace (`boot_id=`, `pid_ns=`; elsewhere neither: a container or WSL
sharing the hostname sees other pids), a PID that no longer runs (or, on Linux, that now names
another process: `pid_start=`, the process's start in clock ticks since boot, differs), and
`tree=` says nothing of its command can be left: `not-started` (it was waiting or about to
start), `process-group` read on POSIX with a `pgid=` that has no process left (the command runs
in a group of its own, its test JVMs in it), or `job-object` read on Windows (the job, whose one
handle the owner held, closed with it). An owner from a previous boot of this host (Linux: it
started over a minute before this boot, /proc/stat's btime, and its `boot_id=` isn't this
boot's, or it has none and is an older copy's file from a POSIX `cwd=`) is gone with that boot:
removed whatever its pid or tree. If `tree=starting` can't be written before the command
starts, the command isn't started (exit 2): the file would say `not-started` under it. The removal is
done under the reapers' mutex, an OS lock on the file <lock>-reap (flock; msvcrt.locking on
Windows), which the kernel releases when its holder dies: the owner file is read again under it
and must be the one judged gone; the slot is then renamed to <lock>-reaped-<ns>-<pid> in one step
and deleted. A slot taken meanwhile has another owner file, and take_slot can't take a slot until
it is gone, so a new owner's slot is never removed. A removal the mutex blocks or whose rename
fails is tried again on the next look, and reported after REAP_GIVE_UP_SECONDS. One line says what was removed and why, with
its owner file. Not waited for, but reported (exit 75), and not removed: a gone owner that isn't
verifiably gone (its process group still has processes, `tree=starting` or `taskkill`, no `tree=`
line: an older copy of this script, another boot, pid namespace or platform), one older than max(an hour, its timeout + 5 min) (STALE
LOCK), and one that has had no owner file for over a minute (a run killed between taking it and
writing the file), an empty owner file or one with neither `pid=` nor `started=` counting as none
(LOCK WITHOUT OWNER). A PID reused since reads as alive where `pid_start=` can't be compared
(macOS, Windows, an older owner file): such a slot is waited for, then reported as stale. While
any slot is reported no run is admitted.

Waiters are admitted in arrival order. A run that has to wait writes a ticket into the folder
<lock>-queue beside the slots (<ns>-<pid>-<host>: owner, pid, host, time, whether it is
exclusive, run_gb, its --lock-wait, command), touches it on every look (the heartbeat), and
takes it out when it stops waiting (admitted, given up, the stop file, a signal, Ctrl+C) or takes
slot 0 to wait there alone. Strict FIFO: a run tries for a slot only while no live ticket is
older than its own, whatever that waiter waits for (a shared run behind an exclusive one waits
too); a run that finds a slot it may take and no ticket takes it at once, writing none. The head
of the queue looks every 2.5 s, the others every 15 s. A ticket is a queue entry, not a slot, so
any waiter skips and removes a dead one, and says so in its wait output and in LOCK BUSY: one
whose name's PID on this host (the host in its name) no longer runs, and one untouched for 90 s,
whatever its host or PID. A waiter whose own ticket was removed (after a suspend every ticket
reads as untouched) writes it again under the same name and keeps its place. The order is the
wall clock's: a clock stepped back can let a newcomer in ahead (unfair, never a deadlock).
Copies of this script from before the queue ignore it.
"""
import argparse
import datetime
import getpass
import math
import os
from pathlib import Path
import random
import re
import shutil
import socket
import subprocess
import sys
import time


ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]")
SUMMARY = re.compile(
    r"Passed: Total|Error: Total|Total time:|Compilation failed|compilation failed|"
    r"All package validations passed|Your package is ready|"
    r"^Test Suites:|^Tests:|^FAILED \(|^OK(?: \(.*\))?$|\[pairs\]|\[bench\] written"
)
FAILURE = re.compile(
    r"==> X |\[error\]\s+[x!] |\[error\].*\.(?:scala|java):\d+|"
    r"^FAIL(?:ED)?\b|^ERROR:|^Traceback \("
)

# A failed dependency download: the sbt error ends with a "not found" line for a local repository,
# while the cause (a remote's HTTP 429) is on an earlier "download error" line (the Coursier of sbt
# 1.9.6 and 1.13.1) or "retryable HTTP error" line (the build's sbt 1.13.2, after its own retries)
DOWNLOAD = re.compile(r"download error|HTTP response code|retryable HTTP error")

TIMEOUT_EXIT = 124
LOCK_EXIT = 75
STOP_EXIT = 143  # 128 + SIGTERM: what --stop-file's stop exits with, on every platform
DEFAULT_TIMEOUT = 1200


def default_lock():
    """$AGENT_CHECK_LOCK, else .sbt-jvm.lock beside the repository's own checkout: every worktree
    resolves to the same directory (git's common dir is that checkout's .git)."""
    if os.environ.get("AGENT_CHECK_LOCK"):
        return os.environ["AGENT_CHECK_LOCK"]
    here = Path(__file__).resolve().parent
    try:
        common = subprocess.run(["git", "-C", str(here), "rev-parse", "--git-common-dir"],
                                capture_output=True, text=True, check=True).stdout.strip()
        main = (here / common).resolve().parent
    except (OSError, subprocess.CalledProcessError):
        main = here.parent
    return str(main.parent / ".sbt-jvm.lock").replace("\\", "/")


DEFAULT_LOCK = default_lock()
STALE_LOCK_SECONDS = 3600
POLL_SECONDS = 2.0
LOCK_POLL_SECONDS = 15.0  # between two looks at a held slot or at memory
HEAD_POLL_SECONDS = 2.5   # the same for the head of the queue: a freed slot isn't left idle for long
# a waiter touches its queue ticket on every look; one untouched this long has no waiter (killed
# hard, its pid reused, its host asleep): skipped and removed, whatever its host or pid
TICKET_DEAD_SECONDS = 2 * LOCK_POLL_SECONDS + 60

# Slots (docs/workflow/practices.md §4.2): no cap; the figures were measured with three runs side
# by side (docs/plans/2026-12-04-sbt-run-slots.md §5).
DEFAULT_RUN_GB = 5.0      # one sbt run with its test JVM and MariaDB (workflow practices §4.7)
DEFAULT_RESERVE_GB = 8.0  # kept for everything else on the host
CORES_PER_RUN = 4         # sbt and scalac, the forked test JVM, MariaDB, Jest's workers
YOUNG_SECONDS = 600       # a run this young may not have reached its memory yet (a cold compile)
OWNERLESS_SECONDS = 60    # a slot without its owner file is a claim in progress this long, then abandoned
REAP_WAIT_SECONDS = 5.0   # how long a reaper waits for the reapers' mutex before it looks again later
REAP_GIVE_UP_SECONDS = 60.0  # a removal blocked (the mutex held) or failing this long is reported
BOOT_MARGIN_SECONDS = 60.0  # an owner started this long before this boot ran in a previous one (clock skew)
# The owner file's `tree=`: what the command's processes are, so that a gone owner's slot can be
# judged (owner_verdict). Before the command starts, `not-started`; just before it, `starting`;
# once it runs, how its tree is stopped: `process-group` (with `pgid=`), `job-object` or `taskkill`.
TREE_NOT_STARTED = "not-started"
TREE_STARTING = "starting"
# What the command was admitted as, for build.sbt's test forks (project/TestForks.scala)
ADMITTED_GB_VARIABLE = "AGENT_CHECK_ADMITTED_GB"
ADMITTED_ALONE_VARIABLE = "AGENT_CHECK_ADMITTED_ALONE"
MEMINFO = "/proc/meminfo"


def summarize(text, exit_code=None, max_lines=40, max_chars=6000):
    lines = ANSI.sub("", text).splitlines()
    summaries = [line for line in lines if SUMMARY.search(line)]
    selected = summaries[-12:]
    if exit_code != 0:
        anchors = [i for i, line in enumerate(lines) if FAILURE.search(line)]
        indices = set()
        for i in anchors[:3]:
            indices.update(range(max(0, i - 1), min(len(lines), i + 9)))
        detail = [lines[i] for i in sorted(indices)] if anchors else lines[-20:]
        detail += [line for line in lines if DOWNLOAD.search(line)][:6]
        selected = detail + selected
    # Application error logs in successful failure-path tests are not test failures.
    if not selected:
        selected = ["No recognized summary; inspect the full log if needed."]
    unique = list(dict.fromkeys(selected))
    result = "\n".join(unique[:max_lines])
    if len(unique) > max_lines or len(result) > max_chars:
        result = result[:max_chars] + "\n[Summary truncated; full output is in the log.]"
    return result


IS_WINDOWS = os.name == "nt"  # the keep-awake request (tests patch it)
ON_WINDOWS = os.name == "nt"  # processes, job objects, pids
ES_CONTINUOUS = 0x80000000
ES_SYSTEM_REQUIRED = 0x00000001
CREATE_SUSPENDED = 0x00000004
JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
STILL_ACTIVE = 259
ERROR_ACCESS_DENIED = 5


class Terminated(BaseException):
    """SIGTERM, SIGHUP or SIGINT to this script (POSIX): forwarded to the child's group; SIGBREAK
    (Ctrl+Break, Windows): the job's tree is stopped."""

    def __init__(self, signum):
        super().__init__(signum)
        self.signum = signum


class StopRequested(BaseException):
    """The --stop-file appeared: the run stops as on SIGTERM, and the slot is given back."""

    def __init__(self, path):
        super().__init__(path)
        self.path = path


def check_stop(stop_file):
    """Raises StopRequested if the stop file exists."""
    if stop_file is not None and os.path.exists(str(stop_file)):
        raise StopRequested(stop_file)


def pause(seconds, stop_file=None):
    """Sleeps, looking at the stop file every second."""
    end = time.monotonic() + seconds
    while True:
        check_stop(stop_file)
        left = end - time.monotonic()
        if left <= 0:
            return
        time.sleep(min(1.0, left))


def _kernel32():
    import ctypes
    from ctypes import wintypes
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.CreateJobObjectW.restype = wintypes.HANDLE
    k.CreateJobObjectW.argtypes = [ctypes.c_void_p, ctypes.c_wchar_p]
    k.SetInformationJobObject.restype = wintypes.BOOL
    k.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    k.AssignProcessToJobObject.restype = wintypes.BOOL
    k.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    k.TerminateJobObject.restype = wintypes.BOOL
    k.TerminateJobObject.argtypes = [wintypes.HANDLE, wintypes.UINT]
    k.CloseHandle.restype = wintypes.BOOL
    k.CloseHandle.argtypes = [wintypes.HANDLE]
    k.OpenProcess.restype = wintypes.HANDLE
    k.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    k.GetExitCodeProcess.restype = wintypes.BOOL
    k.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
    return k


class WindowsJob:
    """A Job Object with JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE holding the child and everything it
    starts: terminating it stops exactly that tree, and so does this script's death (its handle,
    not inherited by the child, is the job's only one). Raises OSError if it can't be made."""

    def __init__(self):
        import ctypes
        from ctypes import wintypes

        class IoCounters(ctypes.Structure):
            _fields_ = [(n, ctypes.c_ulonglong) for n in (
                "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                "ReadTransferCount", "WriteTransferCount", "OtherTransferCount")]

        class BasicLimits(ctypes.Structure):
            _fields_ = [("PerProcessUserTimeLimit", ctypes.c_int64), ("PerJobUserTimeLimit", ctypes.c_int64),
                        ("LimitFlags", wintypes.DWORD), ("MinimumWorkingSetSize", ctypes.c_size_t),
                        ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", wintypes.DWORD),
                        ("Affinity", ctypes.c_size_t), ("PriorityClass", wintypes.DWORD),
                        ("SchedulingClass", wintypes.DWORD)]

        class ExtendedLimits(ctypes.Structure):
            _fields_ = [("BasicLimitInformation", BasicLimits), ("IoInfo", IoCounters),
                        ("ProcessMemoryLimit", ctypes.c_size_t), ("JobMemoryLimit", ctypes.c_size_t),
                        ("PeakProcessMemoryUsed", ctypes.c_size_t), ("PeakJobMemoryUsed", ctypes.c_size_t)]

        self.k = _kernel32()
        self.handle = self.k.CreateJobObjectW(None, None)
        if not self.handle:
            raise ctypes.WinError(ctypes.get_last_error())
        info = ExtendedLimits()
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not self.k.SetInformationJobObject(self.handle, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                                              ctypes.byref(info), ctypes.sizeof(info)):
            error = ctypes.WinError(ctypes.get_last_error())
            self.close()
            raise error

    def assign(self, process_handle):
        import ctypes
        if not self.k.AssignProcessToJobObject(self.handle, process_handle):
            raise ctypes.WinError(ctypes.get_last_error())

    def terminate(self):
        if self.handle:
            self.k.TerminateJobObject(self.handle, 1)

    def close(self):
        """Closing the last handle kills what is left in the job (KILL_ON_JOB_CLOSE)."""
        if self.handle:
            self.k.CloseHandle(self.handle)
            self.handle = None


def _resume(process):
    """Resumes a child created suspended (it was suspended so that it joins the job before it
    can start anything)."""
    import ctypes
    from ctypes import wintypes
    ntdll = ctypes.WinDLL("ntdll")
    ntdll.NtResumeProcess.restype = ctypes.c_long
    ntdll.NtResumeProcess.argtypes = [wintypes.HANDLE]
    status = ntdll.NtResumeProcess(int(process._handle))
    if status != 0:
        raise OSError("NtResumeProcess failed: status {:#x}".format(status & 0xFFFFFFFF))


def pid_alive(pid):
    """Whether a process with this id runs on this host (an id reused since reads as alive)."""
    if ON_WINDOWS:
        import ctypes
        from ctypes import wintypes
        k = _kernel32()
        handle = k.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return ctypes.get_last_error() == ERROR_ACCESS_DENIED
        try:
            code = wintypes.DWORD()
            return bool(k.GetExitCodeProcess(handle, ctypes.byref(code))) and code.value == STILL_ACTIVE
        finally:
            k.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def process_start_ticks(pid):
    """When the process started, in clock ticks since boot (Linux: field 22 of /proc/<pid>/stat):
    with the pid it names one process, whatever the wall clock did since. None elsewhere (no
    /proc), or when the process is gone or its stat can't be read."""
    try:
        text = Path("/proc/{}/stat".format(pid)).read_text(encoding="ascii", errors="replace")
        return int(text[text.rindex(")") + 2:].split()[19])  # fields from the 3rd on, after the name
    except (OSError, ValueError, IndexError):
        return None


def this_namespace():
    """Where this run's pids live (Linux): `pid_ns`, the inode of /proc/self/ns/pid, and `boot_id`
    (/proc/sys/kernel/random/boot_id). A pid means a process only within one pid namespace and one
    boot: a container that shares the hostname (`--network host`), or WSL beside Windows, sees
    other pids under the same name. None where there is no /proc (macOS, Windows)."""
    if ON_WINDOWS:
        return None
    try:
        fields = {"pid_ns": str(os.stat("/proc/self/ns/pid").st_ino)}
    except OSError:
        return None
    try:
        fields["boot_id"] = Path("/proc/sys/kernel/random/boot_id").read_text(encoding="ascii").strip()
    except OSError:
        pass
    return fields


def boot_time():
    """When this host booted, as a wall-clock time (Linux: /proc/stat's `btime`, else now less
    /proc/uptime); None where neither can be read (macOS, Windows)."""
    if ON_WINDOWS:
        return None
    try:
        for line in Path("/proc/stat").read_text(encoding="ascii", errors="replace").splitlines():
            if line.startswith("btime "):
                return float(line.split()[1])
    except (OSError, ValueError, IndexError):
        pass
    try:
        return time.time() - float(Path("/proc/uptime").read_text(encoding="ascii").split()[0])
    except (OSError, ValueError, IndexError):
        return None


def owner_started(fields):
    """The owner file's `started=` as a wall-clock time, or None."""
    try:
        started = datetime.datetime.fromisoformat(fields.get("started", ""))
    except ValueError:
        return None
    if started.tzinfo is None:
        started = started.astimezone()
    return started.timestamp()


def previous_boot(fields):
    """Why the owner ran in a previous boot of this host (Linux), or None: it started more than
    BOOT_MARGIN_SECONDS before this boot (boot_time), and its `boot_id=` isn't this boot's, or it
    has none and was written by a copy of this script from before the reaper on a Linux or macOS
    (no `tree=` line, a `cwd=` starting with "/"). The start time keeps a run on another machine
    of the same name that shares the folder, which started after this boot; the `cwd=` keeps a
    Windows run beside WSL, whose virtual machine may have booted after it started. The caller
    has checked `host=`."""
    mine = this_namespace()
    booted = boot_time()
    started = owner_started(fields)
    if mine is None or booted is None or started is None or started >= booted - BOOT_MARGIN_SECONDS:
        return None
    when = "started={}, before this boot at {}".format(
        fields.get("started"), datetime.datetime.fromtimestamp(booted).astimezone().isoformat(timespec="seconds"))
    theirs = fields.get("boot_id")
    if theirs:
        if theirs == mine.get("boot_id"):
            return None
        return "which ran in a previous boot (boot_id={}, not this boot's; {})".format(theirs, when)
    if "tree" in fields or not fields.get("cwd", "").startswith("/"):
        return None
    return "which ran before this boot ({}; an owner file of a copy of agent-check.py without boot_id=)".format(when)


def pid_reused(pid, fields):
    """Whether the running process `pid` is not the owner whose fields these are: the owner file's
    `pid_start=` and the process's start (process_start_ticks) are both known and differ. False
    where either isn't known (macOS, Windows, an owner file without the line): a reused pid then
    reads as the owner, alive, which keeps its slot."""
    recorded = fields.get("pid_start")
    current = process_start_ticks(pid)
    return bool(recorded) and current is not None and str(current) != recorded


def group_alive(pgid):
    """Whether a process of the process group `pgid` is left (POSIX: killpg with signal 0). A group
    that can't be looked at (no permission, Windows) counts as alive."""
    if ON_WINDOWS:
        return True
    try:
        os.killpg(pgid, 0)
        return True
    except ProcessLookupError:
        return False
    except OSError:
        return True


def kill_tree(process, job=None):
    """Stops the process and every descendant (the sbt launcher and its forked JVMs): the job
    object's tree on Windows (`taskkill /T` if there is none), the process group elsewhere."""
    if job is not None:
        job.terminate()
    elif ON_WINDOWS:
        subprocess.run(["taskkill", "/T", "/F", "/PID", str(process.pid)],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    else:
        import signal
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


class KeepAwake:
    """While open, asks Windows not to idle-sleep (SetThreadExecutionState, from the calling
    thread, which must be the one that waits). The display may still sleep (no
    ES_DISPLAY_REQUIRED), and lid or power-button actions and the critical-battery hibernate
    still apply. A no-op elsewhere, or when ctypes can't reach kernel32."""

    def __init__(self, enabled=True):
        self.kernel32 = None
        if enabled and IS_WINDOWS:
            try:
                import ctypes
                self.kernel32 = ctypes.windll.kernel32
            except (ImportError, AttributeError, OSError):
                self.kernel32 = None

    def __enter__(self):
        if self.kernel32 is not None:
            self.kernel32.SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED)
        return self

    def __exit__(self, *exc):
        if self.kernel32 is not None:
            self.kernel32.SetThreadExecutionState(ES_CONTINUOUS)
        return False


def run_with_timeout(command, output, timeout, keep_awake=True, use_job=True, stop_file=None, on_start=None):
    """Returns (exit code, timed out, how the tree is stopped: "job-object", "taskkill" or
    "process-group"). On Windows the child runs in a job object (taskkill /T if one can't be
    made, or use_job is False) and the host is kept from idle sleep while it runs, unless
    keep_awake is False; elsewhere it gets a process group of its own, whose id is the child's
    pid. `on_start(pid, method)` is called once the child runs (the lock's owner file records the
    tree). Raises StopRequested, after the tree is stopped, once `stop_file` exists."""
    with KeepAwake(keep_awake):
        return _run_with_timeout(command, output, timeout, use_job, stop_file, on_start)


def _start(command, output, use_job):
    """Starts the command; returns (process, job or None, method)."""
    kwargs = {"stdout": output, "stderr": subprocess.STDOUT, "shell": False}
    if not ON_WINDOWS:
        kwargs["start_new_session"] = True
        return subprocess.Popen(command, **kwargs), None, "process-group"
    new_group = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0x200)
    kwargs["creationflags"] = new_group | (CREATE_SUSPENDED if use_job else 0)
    process = subprocess.Popen(command, **kwargs)
    if not use_job:
        return process, None, "taskkill"
    job = None
    try:
        job = WindowsJob()
        job.assign(int(process._handle))
    except OSError as error:
        # no job object: run under the taskkill /T fallback
        if job is not None:
            job.close()
        job = None
        print("agent-check: no job object ({}); a timeout stops the tree with taskkill /T".format(error),
              file=sys.stderr)
    except BaseException:
        # anything else: the child, still suspended, never runs
        process.kill()
        process.wait()
        if job is not None:
            job.close()
        raise
    try:
        _resume(process)
    except BaseException:
        kill_tree(process, job)
        if job is not None:
            job.close()
        raise
    return process, job, "job-object" if job is not None else "taskkill"


def _run_with_timeout(command, output, timeout, use_job=True, stop_file=None, on_start=None):
    process, job, method = _start(command, output, use_job)
    deadline = time.monotonic() + timeout if timeout > 0 else None
    try:
        if on_start is not None:
            on_start(process.pid, method)
        while True:
            # Short waits re-read the monotonic clock: GetTickCount64() on Windows (Python 3.8
            # here), which per Microsoft's docs goes on counting in sleep and hibernation, so a
            # run the host slept past is stopped once it wakes; CLOCK_MONOTONIC on Linux, which
            # doesn't count a suspend.
            wait = POLL_SECONDS if deadline is None else max(0.05, min(POLL_SECONDS, deadline - time.monotonic()))
            try:
                return process.wait(timeout=wait), False, method
            except subprocess.TimeoutExpired:
                if deadline is not None and time.monotonic() >= deadline:
                    kill_tree(process, job)
                    return process.returncode, True, method
                check_stop(stop_file)
    except (Terminated, StopRequested) as stop:
        # POSIX: forwarded first, so the tree can stop cleanly; then killed (the job on Windows)
        if not ON_WINDOWS:
            import signal
            try:
                os.killpg(process.pid, getattr(stop, "signum", signal.SIGTERM))
                process.wait(timeout=10)
            except (ProcessLookupError, PermissionError, subprocess.TimeoutExpired):
                pass
        kill_tree(process, job)
        raise
    except BaseException:
        # Ctrl+C or an error here must not leave the JVMs running.
        kill_tree(process, job)
        raise
    finally:
        if job is not None:
            job.close()  # stragglers the command left in the job go with it


class LockError(Exception):
    """The lock can't be taken at all (e.g. its parent directory is missing)."""


def alone_room(run_gb, memory):
    """The figure a run alone on the lock is admitted as: its --run-gb, but no more than the memory
    available when it is admitted (read_memory), to a tenth below; its --run-gb where the memory is
    unknown. A run alone doesn't wait for memory (nothing else in the lock takes it), so the build
    sizes its test forks by what is there instead: a full run's `--run-gb 10` gets 5 forks only
    with 10 GB available, else the default (project/TestForks.scala, testing practices §8.5)."""
    if memory is None:
        return run_gb
    return min(run_gb, max(0.1, math.floor(memory[1] * 10) / 10))


def admitted_environment(run_gb, alone):
    """The variables that tell the command what the lock admitted it as: the memory it reserved
    (--run-gb) and whether it holds the whole lock (one slot, --exclusive included)."""
    return {ADMITTED_GB_VARIABLE: "{:g}".format(run_gb), ADMITTED_ALONE_VARIABLE: "yes" if alone else "no"}


def lock_owner_text(owner, command, timeout=0, slots=1, run_gb=DEFAULT_RUN_GB):
    """The owner file's text. A run that shares the lock (more than one slot) adds `slots=`
    (without that line the holder of slot 0 is alone: alone_hold) and `run_gb=`, the memory it
    reserves, which the admission of the runs after it counts (slot_run_gb). Then `tree=` (the
    command hasn't started: with_fields changes it when it does) and, on Linux, `pid_start=`
    (process_start_ticks), `boot_id=` and `pid_ns=` (this_namespace): what owner_verdict judges a
    gone owner by."""
    fields = [
        ("owner", owner),
        ("pid", os.getpid()),
        ("host", socket.gethostname()),
        ("started", datetime.datetime.now().astimezone().isoformat(timespec="seconds")),
        ("timeout", "{:g}".format(timeout)),
        ("cwd", os.getcwd()),
        ("command", " ".join(command).replace("\n", " ")),
    ]
    if slots > 1:
        fields.append(("slots", slots))
        fields.append(("run_gb", "{:g}".format(run_gb)))
    fields.append(("tree", TREE_NOT_STARTED))
    started = process_start_ticks(os.getpid())
    if started is not None:
        fields.append(("pid_start", started))
    fields += sorted((this_namespace() or {}).items())
    return "".join("{}={}\n".format(k, v) for k, v in fields)


def with_fields(text, updates):
    """The owner text with the `updates` (key to value; None takes the line out): a line that is
    there keeps its place, a new one goes at the end."""
    lines, seen = [], set()
    for line in text.splitlines():
        key = line.partition("=")[0]
        if key in updates:
            seen.add(key)
            if updates[key] is not None:
                lines.append("{}={}".format(key, updates[key]))
        else:
            lines.append(line)
    lines += ["{}={}".format(k, v) for k, v in updates.items() if k not in seen and v is not None]
    return "".join(line + "\n" for line in lines)


def owner_fields(lock):
    return parse_owner(read_owner(lock))


def stale_after(fields, minimum=STALE_LOCK_SECONDS):
    """A lock is stale past max(an hour, its run's timeout + 5 min); an hour with no timeout."""
    try:
        timeout = float(fields.get("timeout", "0"))
    except ValueError:
        timeout = 0
    return max(minimum, timeout + 300) if timeout > 0 else minimum


def owner_verdict(fields):
    """None while the owner may still run: another host's, one without a pid, or a pid on this host
    that runs and, as far as can be told, is the owner (pid_reused). Else (removable, why): the
    owner is gone, and `removable` says whether nothing of its command can be left, by `tree=`:
    `not-started`; `process-group` whose `pgid=` has no process left (group_alive); `job-object`,
    the Windows job the owner held the one handle of, closed with it (KILL_ON_JOB_CLOSE). Not
    removable: a group with processes left (a killed sbt's test JVMs hold the memory the slot
    counts), `starting` (killed while starting it: a group may run whose id the file doesn't
    have), `taskkill` (no job object: the tree can't be looked at), and no `tree=` line (an older
    copy of this script, whose command's group isn't in the file: its id is the command's pid,
    not the owner's). Nor is an owner whose pids this run may not see as they are: on Linux one
    whose file names no pid namespace and boot, or others (this_namespace: a container, WSL);
    elsewhere one whose file names any (a Linux beside this host under its name); and a tree only
    the other platform has (`job-object` read outside Windows, `process-group` read on it).
    An owner from a previous boot of this host (previous_boot) is gone with every process of that
    boot, whatever its pid, tree or namespace: removable. `why` completes "names pid N on this
    host, "."""
    if fields.get("host") != socket.gethostname():
        return None
    previous = previous_boot(fields)
    if previous is not None:
        return True, previous
    try:
        pid = int(fields.get("pid", ""))
    except ValueError:
        return None
    if pid <= 0:
        return None
    if not pid_alive(pid):
        gone = "which is not running"
    elif pid_reused(pid, fields):
        gone = "which now names another process (its start isn't pid_start={})".format(fields.get("pid_start"))
    else:
        return None
    tree = fields.get("tree")
    if tree is None:
        return False, gone + ", but its owner file has no tree= line (a copy of agent-check.py from before " \
                             "the reaper), so whether its command's processes are left can't be told"
    mine = this_namespace()
    if mine is not None:
        for key in sorted(mine):
            if fields.get(key) != mine[key]:
                return False, gone + ", but its owner file's {}={} isn't this run's {}: its pid may be another " \
                    "namespace's or boot's (a container, WSL), where it may still run".format(
                        key, fields.get(key, "(none)"), mine[key])
    elif fields.get("pid_ns") or fields.get("boot_id"):
        return False, gone + ", but its owner file names a Linux pid namespace, whose pids this host " \
                             "can't see (WSL beside Windows, a container)"
    if tree == TREE_NOT_STARTED:
        return True, gone + ", and it had not started its command"
    if tree == "job-object":
        if not ON_WINDOWS:
            return False, gone + ", but its command ran in a Windows job object, which this host can't see"
        return True, gone + ", and its command's job object closed with it"
    if tree == "process-group":
        if ON_WINDOWS:
            return False, gone + ", but its command ran in a POSIX process group, which Windows can't see"
        try:
            pgid = int(fields.get("pgid", ""))
        except ValueError:
            pgid = 0
        if pgid <= 1:
            return False, gone + ", but its owner file names no process group (pgid=)"
        if group_alive(pgid):
            return False, gone + ", but its command's process group {} still has processes (a test JVM " \
                                 "holds the memory the slot counts)".format(pgid)
        return True, gone + ", and its command's process group {} has no process left".format(pgid)
    if tree == TREE_STARTING:
        return False, gone + ", but it was stopped while starting its command (tree=starting), whose " \
                             "processes can't be looked for"
    if tree == "taskkill":
        return False, gone + ", but its command ran without a job object (tree=taskkill), whose " \
                             "processes can't be looked for"
    return False, gone + ", but its tree={} isn't one this script knows".format(tree)


def owner_gone(fields):
    """The owner file names a process on this host that is no longer running (or a pid reused
    since, where that can be told: pid_reused)."""
    return owner_verdict(fields) is not None


def read_owner(lock):
    text = read_owner_file(lock)
    return "(no owner file)\n" if text is None else text


def read_owner_file(lock):
    """The owner file's text, or None if there is none (or it can't be read)."""
    try:
        return (lock / "owner").read_text(encoding="utf-8", errors="replace")
    except OSError:
        return None


def parse_owner(text):
    fields = {}
    for line in text.splitlines():
        key, sep, value = line.partition("=")
        if sep:
            fields.setdefault(key.strip(), value.strip())
    return fields


def owner_written(slot):
    """Whether the slot's owner file says something the lock can be judged by: a `pid=` or a
    `started=` line. A missing, empty or unparseable owner file has neither, so no pid to look at
    and no start time: a claim in progress, or a run killed before its owner file was complete
    (an empty file was left by a kill between the mkdir and the write before the write was made
    atomic, and still can be by an older copy of this script)."""
    fields = owner_fields(slot)
    return "pid" in fields or "started" in fields


def write_owner(slot, text):
    """Writes the slot's owner file in one step: a temporary file inside the slot, then
    os.replace, so the `owner` file is never seen empty or half-written. Raises OSError, leaving
    the old `owner` (if any) in place and no temporary file."""
    fresh = slot / "owner.new"
    try:
        fresh.write_text(text, encoding="utf-8")
        os.replace(str(fresh), str(slot / "owner"))
    finally:
        try:
            fresh.unlink()
        except OSError:
            pass


def lock_age(lock):
    """Seconds since the lock was taken: the owner file's `started`, else the directory's mtime."""
    for line in read_owner(lock).splitlines():
        if line.startswith("started="):
            try:
                started = datetime.datetime.fromisoformat(line[len("started="):].strip())
                if started.tzinfo is None:
                    started = started.astimezone()
                return (datetime.datetime.now().astimezone() - started).total_seconds()
            except ValueError:
                break
    try:
        return time.time() - lock.stat().st_mtime
    except OSError:
        return 0.0


def read_memory(path=None):
    """(total, available) in GB, from Linux's /proc/meminfo (MemTotal, MemAvailable); None where
    there is none (macOS, Windows) or it lacks either line: the host's memory is then unknown."""
    try:
        text = Path(path or MEMINFO).read_text(encoding="ascii", errors="replace")
    except OSError:
        return None
    kb = {}
    for line in text.splitlines():
        key, _, value = line.partition(":")
        number = value.split()[:1]
        if number and number[0].isdigit():
            kb[key.strip()] = int(number[0])
    if "MemTotal" not in kb or "MemAvailable" not in kb:
        return None
    return kb["MemTotal"] / 1048576.0, kb["MemAvailable"] / 1048576.0


def default_slots(memory, run_gb=DEFAULT_RUN_GB, reserve_gb=DEFAULT_RESERVE_GB, cores=None):
    """How many runs this host takes at once when nothing says so: as many as fit its memory less
    the reserve, one per CORES_PER_RUN cores, at least 1; and 1 where the memory is unknown
    (read_memory: macOS, Windows)."""
    if memory is None:
        return 1
    by_memory = int((memory[0] - reserve_gb) // run_gb)
    by_cores = (cores or 1) // CORES_PER_RUN
    return max(1, min(by_memory, by_cores))


def slot_path(lock, index):
    """Slot 0 is the lock directory itself, the one path a script without slots knows."""
    return lock if index == 0 else lock.with_name("{}.{}".format(lock.name, index))


def held_slots(lock):
    """Every slot that exists now, as (index, directory), lowest first: also those above this
    run's own count, which a run that counts more slots may hold."""
    found = [(0, lock)] if lock.exists() else []
    prefix = lock.name + "."
    try:
        names = os.listdir(str(lock.parent))
    except OSError:
        names = []  # a missing parent is take_slot's to report
    for name in names:
        number = name[len(prefix):]
        if name.startswith(prefix) and number.isascii() and number.isdigit() and int(number) > 0:
            found.append((int(number), lock.parent / name))
    return sorted(found, key=lambda slot: slot[0])


def alone_hold(lock):
    """Slot 0 is held with no `slots=` line in its owner file: by a run that must be alone, by
    hand, by a script that knows the one lock only, or by a run that hasn't written the file
    yet. Nobody else is admitted while it is."""
    return lock.exists() and "slots" not in owner_fields(lock)


def slot_run_gb(slot):
    """The memory the run in this slot reserves: its owner file's `run_gb=`, DEFAULT_RUN_GB where
    there is none (an owner file of a script from before the line) or it isn't a positive number."""
    try:
        value = float(owner_fields(slot).get("run_gb", ""))
    except ValueError:
        return DEFAULT_RUN_GB
    return value if value > 0 else DEFAULT_RUN_GB


def memory_refusal(held, memory, run_gb, reserve_gb):
    """Why memory doesn't allow one more run beside the `held` slots, or None. Each held slot
    counts at its own figure (slot_run_gb: a fixture server's 8 GB, a test run's 5), this run at
    `run_gb`. Two rules, since available memory doesn't show yet what a run that has just started
    will take: the held slots and this run fit the total less the reserve; and this run's memory
    is available now, plus that of each held slot younger than YOUNG_SECONDS. Unknown memory
    refuses nothing: the slots alone then count."""
    if memory is None:
        return None
    # a slot taken a moment ago whose owner file isn't written yet (or is empty): its figure is unknown
    unwritten = [str(path) for _, path in held if not owner_written(path)]
    if unwritten:
        return "the owner file of {} isn't written yet".format(", ".join(unwritten))
    total, available = memory
    figures = [(slot_run_gb(path), lock_age(path) < YOUNG_SECONDS) for _, path in held]
    runs = len(held) + 1
    reserved = run_gb + sum(gb for gb, _ in figures)
    if held and reserved > total - reserve_gb:
        return "{} runs, {:g} GB in all, don't fit {:.1f} GB less {:g} GB kept free".format(
            runs, reserved, total, reserve_gb)
    young = [gb for gb, is_young in figures if is_young]
    needed = run_gb + sum(young)
    if available < needed:
        return "{:.1f} GB available, {:g} GB needed ({:g} GB for this run and {:g} GB for the {} started " \
               "in the last {:g} min)".format(available, needed, run_gb, sum(young), len(young), YOUNG_SECONDS / 60)
    return None


def ownerless_age(slot):
    """Seconds since an owner-less slot last changed (its directory, or its owner file if there is
    one); None if its owner file is written (owner_written) or the slot is gone. An owner file
    that is empty or has neither `pid=` nor `started=` counts as none."""
    if owner_written(slot):
        return None
    try:
        changed = slot.stat().st_mtime
    except OSError:
        return None
    try:
        changed = max(changed, (slot / "owner").stat().st_mtime)
    except OSError:
        pass
    return time.time() - changed


def abandoned(slot, stale_seconds=STALE_LOCK_SECONDS):
    """Reports a slot whose owner is gone or which is stale, or that has had no owner file, or an
    empty or unparseable one, for OWNERLESS_SECONDS (a run killed between its mkdir and its owner
    file); whether it did. A younger owner-less slot is a claim in progress, or a release
    half-done: waited for."""
    age = ownerless_age(slot)
    if age is not None:
        if age > OWNERLESS_SECONDS and not owner_written(slot):
            if (slot / "owner").exists():
                why = "an owner file without pid= or started= (empty or unparseable)"
            else:
                why = "no owner file"
            shown = read_owner(slot) if why != "no owner file" else ""
            try:
                # a run killed between writing owner.new and renaming it: whose it was
                shown += "owner.new (never renamed to owner):\n" + \
                    (slot / "owner.new").read_text(encoding="utf-8", errors="replace")
            except OSError:
                pass
            print("LOCK WITHOUT OWNER: {} has had {} for {:.0f} s (a run killed between taking "
                  "it and writing its owner). Not removed and not waited for: report it; the user decides.\n{}"
                  .format(slot, why, age, shown), file=sys.stderr, end="")
            return True
        return False
    fields = owner_fields(slot)
    verdict = owner_verdict(fields)
    if verdict is not None:
        removable, why = verdict
        if removable:
            why += ", but it could not be removed"
        print("LOCK OWNER GONE: {} names pid {} on this host, {} (a run killed without releasing it). "
              "Not removed and not waited for: report it; the user decides (an agent never removes a slot "
              "by hand).\n{}".format(slot, fields.get("pid"), why, read_owner(slot)), file=sys.stderr, end="")
        return True
    age = lock_age(slot)
    if age > stale_after(fields, stale_seconds):
        print("STALE LOCK: {} is {:.0f} min old; not waiting. Report it; the user decides (an agent never "
              "removes a slot by hand).\n{}".format(slot, age / 60, read_owner(slot)),
              file=sys.stderr, end="")
        return True
    return False


# The reaper (docs/workflow/practices.md §4.2): a slot whose owner is verifiably gone (owner_verdict)
# is removed by the next run that looks at it. Two runs may see the same gone owner, and a third may
# take the slot once one of them has removed it: the other must not then remove the new owner's slot.
# So the removal is done under a mutex of its own (reap_mutex), the owner file is read again under it
# and must still be the one judged gone, and the slot is renamed away in one step (_entomb). While
# the slot exists take_slot can't take it (mkdir), so the file read under the mutex is the one the
# rename moves: no one but a reaper, who holds the mutex, can remove a slot whose owner is gone.

def reap_mutex_path(lock):
    """The reapers' mutex: a file beside the slots, not <lock>.<something> (the hand check lists
    those). It stays; only its OS lock is taken and given back."""
    return lock.with_name(lock.name + "-reap")


def _os_lock(handle):
    """Takes the OS lock on the open file without waiting; OSError if another holds it."""
    if ON_WINDOWS:
        import msvcrt
        handle.seek(0)
        msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
    else:
        import fcntl
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)


def _os_unlock(handle):
    if ON_WINDOWS:
        import msvcrt
        handle.seek(0)
        msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
    else:
        import fcntl
        fcntl.flock(handle.fileno(), fcntl.LOCK_UN)


class ReapMutex:
    """While open, this run holds the reapers' mutex if `held`: an OS lock (flock, an open file's
    own, so two threads conflict too; msvcrt.locking on Windows) on reap_mutex_path, waited for up
    to `wait` seconds. The kernel gives it back when its holder dies, a hard kill included, so it
    is never stale and nothing has to remove it."""

    def __init__(self, lock, wait=None):
        self.path = reap_mutex_path(lock)
        self.wait = REAP_WAIT_SECONDS if wait is None else wait
        self.handle = None
        self.held = False

    def __enter__(self):
        try:
            self.handle = open(str(self.path), "a+b")
        except OSError:
            return self
        deadline = time.monotonic() + self.wait
        while True:
            try:
                _os_lock(self.handle)
                self.held = True
                return self
            except OSError:
                if time.monotonic() >= deadline:
                    return self
                time.sleep(0.05)

    def __exit__(self, *exc):
        if self.handle is not None:
            if self.held:
                try:
                    _os_unlock(self.handle)
                except OSError:
                    pass
            self.handle.close()
        self.held = False
        return False


def reap_mutex(lock, wait=None):
    return ReapMutex(lock, wait)


def _entomb(slot, tomb):
    """Moves the slot out of the way in one step: once it is gone, take_slot can take it anew."""
    os.rename(str(slot), str(tomb))


def reap_gone(lock, slot, errors=None):
    """Removes the slot if its owner is verifiably gone (owner_verdict), and says so with its owner
    file: "reaped". "retry": the owner file changed before the mutex was taken (another reaper
    removed the slot, and maybe a run took it): look again. "busy": the mutex is held past
    REAP_WAIT_SECONDS; "failed": the rename failed (on Windows a handle open in the slot), its
    error in `errors` under the slot's name: both tried again on a later look (acquire_lock gives
    up after REAP_GIVE_UP_SECONDS). None when it isn't to be removed (abandoned() judges it)."""
    seen = read_owner_file(slot)
    if seen is None:
        return None
    verdict = owner_verdict(parse_owner(seen))
    if verdict is None or not verdict[0]:
        return None
    with reap_mutex(lock) as mutex:
        if not mutex.held:
            return "busy"
        if read_owner_file(slot) != seen:
            return "retry"
        # judged again under the mutex: the pid or the group may have come back
        verdict = owner_verdict(parse_owner(seen))
        if verdict is None or not verdict[0]:
            return None
        tomb = lock.with_name("{}-reaped-{}-{}".format(lock.name, time.time_ns(), os.getpid()))
        try:
            _entomb(slot, tomb)
        except OSError as error:
            if errors is not None:
                errors[str(slot)] = str(error)
            return "failed"
        # this one, and any a reaper killed half-way left: nothing else names them
        prefix = lock.name + "-reaped-"
        try:
            names = os.listdir(str(lock.parent))
        except OSError:
            names = []
        for name in names:
            if name.startswith(prefix):
                shutil.rmtree(str(lock.parent / name), ignore_errors=True)
    print("agent-check: removed the slot {}: its owner, pid {} on this host, {}. Its owner file was:\n{}".format(
        slot, parse_owner(seen).get("pid"), verdict[1], seen), end="")
    sys.stdout.flush()
    return "reaped"


def take_slot(slot, text):
    """Takes the slot (mkdir is atomic) and writes its owner file in one step (write_owner: a kill
    leaves either no owner file or a whole one, never an empty one); False if it is held."""
    try:
        slot.mkdir()
    except FileNotFoundError:
        raise LockError("can't take the lock {}: its parent directory {} doesn't exist".format(slot, slot.parent))
    except FileExistsError:
        return False
    try:
        write_owner(slot, text)
    except BaseException:
        # a lock without its owner file would be held with nobody to ask
        for name in ("owner.new", "owner"):
            try:
                (slot / name).unlink()
            except OSError:
                pass
        slot.rmdir()
        raise
    return True


def restamp(slot, texts, text):
    """Replaces this run's owner file with `text` (a new `started`) in one step. `texts`, the
    owner texts this run wrote, gets it before the file does: a run stopped half-way still
    knows the slot as its own (own_text). If the file can't be replaced, the old one stays, and
    the result is False."""
    texts.append(text)
    try:
        write_owner(slot, text)
        return True
    except OSError:
        return False


def own_text(slot, texts):
    """Which of this run's owner texts the slot holds (the newest if none of them: release_lock
    then leaves the slot in place)."""
    current = read_owner(slot)
    return current if current in texts else texts[-1]


def owners_text(slots):
    """The owner files of the slots: one as it is, several under their directories' names."""
    if len(slots) == 1:
        return read_owner(slots[0])
    return "".join("{}:\n{}".format(slot, read_owner(slot)) for slot in slots)


# The queue (docs/workflow/practices.md §4.2): waiters are admitted in arrival order. A run that has
# to wait writes a ticket, a file named <wall-clock ns, 20 digits>-<pid>-<host>, into the folder
# <lock>-queue beside the slots (not <lock>.<something>, which a hand checks for with
# `ls -d "$LOCK".*`), touches it (its mtime) on every look, and takes it out when acquire_lock
# returns or raises (admitted, given up, stopped, a signal) or when it takes slot 0 to wait there
# alone. Strict FIFO: a run may take a slot only while no live ticket is older than its own (or,
# before it has one, while there is no live ticket at all); whatever the older waiter waits for, a
# shared run behind an exclusive one included. A ticket is a queue entry, not a lock slot, so any
# waiter may remove a dead one: one whose name's pid on this host (the host in its name) no longer
# runs, and one untouched for TICKET_DEAD_SECONDS, whatever its host or pid. A waiter whose own
# ticket was removed (after a suspend, every ticket reads as untouched) writes it again under the
# same name, so it keeps its place. Older copies of this script don't read the queue.

def queue_path(lock):
    return lock.with_name(lock.name + "-queue")


def ticket_host():
    """This host's name as it is written in a ticket's file name."""
    return re.sub(r"[^A-Za-z0-9._-]", "_", socket.gethostname()) or "host"


def parse_ticket_name(name):
    """(wall-clock ns, pid, host) of a ticket's file name, or None if it isn't one."""
    parts = name.split("-", 2)
    if len(parts) != 3 or not (parts[0].isascii() and parts[0].isdigit() and parts[1].isascii()
                               and parts[1].isdigit()) or not parts[2]:
        return None
    return int(parts[0]), int(parts[1]), parts[2]


def ticket_text(owner, command, exclusive, run_gb, wait_seconds):
    fields = [
        ("owner", owner),
        ("pid", os.getpid()),
        ("host", socket.gethostname()),
        ("queued", datetime.datetime.now().astimezone().isoformat(timespec="seconds")),
        ("exclusive", "yes" if exclusive else "no"),
        ("run_gb", "{:g}".format(run_gb)),
        ("wait", "{:g}".format(wait_seconds)),
        ("command", " ".join(command).replace("\n", " ")),
    ]
    return "".join("{}={}\n".format(k, v) for k, v in fields)


def write_ticket(path, text):
    """Writes a ticket under its name in one step (a dot-file, then os.replace: never seen
    half-written), making the queue folder if needed. Raises OSError."""
    fresh = path.parent / ("." + path.name + ".tmp")
    try:
        path.parent.mkdir(exist_ok=True)
        fresh.write_text(text, encoding="utf-8")
        os.replace(str(fresh), str(path))
    finally:
        try:
            fresh.unlink()
        except OSError:
            pass


def join_queue(lock, text, tries=10):
    """Writes this run's ticket and returns its path. Each try has a new name; it is tried again on
    any OSError (the folder removed by a waiter leaving it between the mkdir and the write; on
    Windows a folder whose delete is pending refuses new files). LockError after the last try."""
    queue = queue_path(lock)
    error = None
    for attempt in range(tries):
        if attempt:
            time.sleep(0.05)
        path = queue / "{:020d}-{}-{}".format(time.time_ns(), os.getpid(), ticket_host())
        try:
            write_ticket(path, text)
            return path
        except OSError as failed:
            error = failed
    raise LockError("can't write a ticket into the queue {}: {}".format(queue, error))


def refresh_ticket(ticket, text):
    """The heartbeat: touches this run's ticket. If another waiter removed it (it read as
    untouched, e.g. after a suspend), it is written again under the same name, so it keeps its
    place. A failure is let be: the next look tries again."""
    try:
        os.utime(str(ticket))
        return
    except FileNotFoundError:
        pass
    except OSError:
        return
    try:
        write_ticket(ticket, text)
    except OSError:
        pass


def leave_queue(ticket):
    """Takes this run's ticket out, and the queue folder with it if no other ticket is left."""
    if ticket is None:
        return
    try:
        ticket.unlink()
    except OSError:
        pass
    try:
        ticket.parent.rmdir()
    except OSError:
        pass  # another waiter's ticket is in it


def ticket_fields(path):
    fields = {}
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return fields
    for line in text.splitlines():
        key, sep, value = line.partition("=")
        if sep:
            fields.setdefault(key.strip(), value.strip())
    return fields


def queue_ahead(lock, ticket):
    """(the live tickets older than `ticket`, every live one when it is None, oldest first;
    (name, line) for each dead ticket removed or skipped). A ticket, or a dot-file being written, is dead when its name's
    pid on this host no longer runs, or when it has been untouched for TICKET_DEAD_SECONDS
    (whatever its host or pid: its waiter was killed hard, its pid reused, or its host sleeps). A
    dead one is removed: it is a queue entry, not a lock slot, so any waiter may take it out."""
    queue = queue_path(lock)
    try:
        names = sorted(os.listdir(str(queue)))
    except OSError:
        return [], []
    here = ticket_host()
    ahead, dead = [], []
    for name in names:
        if ticket is not None and name == ticket.name:
            continue
        writing = name.startswith(".") and name.endswith(".tmp")
        parsed = parse_ticket_name(name[1:-len(".tmp")] if writing else name)
        if parsed is None:
            continue
        _, pid, host = parsed
        path = queue / name
        try:
            untouched = time.time() - path.stat().st_mtime
        except OSError:
            continue  # taken out meanwhile
        if host == here and not pid_alive(pid):
            why = "pid {} on this host no longer runs".format(pid)
        elif untouched > TICKET_DEAD_SECONDS:
            why = "untouched for {:.0f} s".format(untouched)
        else:
            if not writing and (ticket is None or name < ticket.name):
                ahead.append(path)
            continue
        owner = ticket_fields(path).get("owner", "?")
        try:
            path.unlink()
            dead.append((name, "removed queue ticket {} (owner={}): {}".format(name, owner, why)))
        except OSError as error:
            dead.append((name, "skipped queue ticket {} (owner={}): {}; could not remove it: {}".format(
                name, owner, why, error)))
    return ahead, dead


def queue_text(tickets):
    return "".join("{}:\n{}".format(path.name, "".join(
        "{}={}\n".format(k, v) for k, v in ticket_fields(path).items())) for path in tickets)


def acquire_lock(lock, owner, command, wait_seconds, stale_seconds=STALE_LOCK_SECONDS, timeout=0,
                 slots=1, run_gb=DEFAULT_RUN_GB, reserve_gb=DEFAULT_RESERVE_GB, stop_file=None):
    """Returns (the slot's directory, the owner text written), or None after reporting a busy,
    stale or abandoned slot, or memory that didn't allow the run in time. Removes someone else's
    slot only when its owner is verifiably gone (reap_gone); the others the user decides on.
    Raises StopRequested, holding nothing, once `stop_file` exists.

    With one slot the run is alone: it takes slot 0 without a `slots=` line, which admits nobody
    else, and holds it while it waits for the other slots to empty. With more it takes the lowest
    free slot once memory allows, and gives it back if slot 0 was taken meanwhile by a run that
    is alone: that run takes slot 0 first and looks at the others after, this one the other way
    round, so one of the two always sees the other.

    Waiters go in arrival order (the queue, above): a run that has to wait writes a ticket, and
    tries for a slot only while no live ticket is older than its own; one that finds no ticket
    and a slot it may take takes it at once, writing none."""
    deadline = time.monotonic() + wait_seconds
    said = None
    claim = None  # slot 0, held by this run (alone) while the other slots empty
    texts = []    # the owner texts this run wrote into it, the newest last
    waited = False
    ticket = None  # this run's place in the queue while it waits
    ticket_body = ticket_text(owner, command, slots == 1, run_gb, wait_seconds)
    dropped = {}   # the dead queue tickets this run removed or skipped, by name: reported once
    stuck = {}     # slots whose removal has been blocked or failing, by name: since when
    reap_errors = {}  # the last rename error of each, by name
    try:
        while True:
            check_stop(stop_file)
            held = held_slots(lock)
            indexes = set(index for index, _ in held)
            theirs = [slot for index, slot in held if claim is None or index != 0]
            # a slot whose owner is verifiably gone is removed, and the slots are looked at again
            reaped = {}
            for slot in theirs:
                outcome = reap_gone(lock, slot, reap_errors)
                if outcome in ("busy", "failed"):
                    # held for now and tried again on a later look; reported once it keeps failing
                    first = stuck.setdefault(str(slot), time.monotonic())
                    if time.monotonic() - first >= REAP_GIVE_UP_SECONDS:
                        print("agent-check: gave up removing {} after {:.0f} s: {}".format(
                            slot, time.monotonic() - first,
                            "the reapers' mutex {} is held by another process".format(reap_mutex_path(lock))
                            if outcome == "busy" else "renaming it failed: " + reap_errors.get(str(slot), "?")),
                            file=sys.stderr)
                        outcome = None
                else:
                    stuck.pop(str(slot), None)
                reaped[slot] = outcome
            if "reaped" in reaped.values():
                continue
            # every other one is reported, not only the first; one whose removal waits for a later
            # look is held for now
            if [slot for slot in theirs if reaped[slot] is None and abandoned(slot, stale_seconds)]:
                return None
            retry = False
            queued = ""  # the tickets ahead, when they are what this run waits for
            # a run holding slot 0 alone is past the queue: it left it when it took the slot
            ahead, dead = queue_ahead(lock, ticket) if claim is None else ([], [])
            for name, line in dead:
                if name not in dropped:
                    print("agent-check: " + line)  # visible in the wait output, and in LOCK BUSY
                    sys.stdout.flush()
                    dropped[name] = line
            if claim is not None:
                fresh = True
                if theirs or waited:
                    # the stale clock counts the run, not this wait
                    fresh = restamp(claim, texts, lock_owner_text(owner, command, timeout))
                if not theirs:
                    if not fresh:
                        # its owner file would still date from before the wait: others would soon
                        # read the run as stale
                        print("agent-check: could not refresh the owner file of {}; giving it back".format(claim),
                              file=sys.stderr)
                        return None
                    taken, claim = (claim, own_text(claim, texts)), None
                    return taken
                waited = True
                key, what, blocking = "others", "the other slots of {} to empty".format(lock), theirs
            elif ahead:
                key, blocking = "queue", theirs
                what = "its turn ({} run(s) queued ahead in {})".format(len(ahead), queue_path(lock))
                queued = "queued ahead:\n" + queue_text(ahead)
            elif 0 in indexes and (slots == 1 or alone_hold(lock)):
                key, what, blocking = "lock", str(lock), [lock]
            elif slots > 1 and len(held) >= slots:
                key, what, blocking = "slot", "a free slot of {} ({} slots)".format(lock, slots), theirs
            else:
                refusal = memory_refusal(held, read_memory(), run_gb, reserve_gb) if slots > 1 else None
                if refusal:
                    key, what, blocking = "memory", "memory ({})".format(refusal), theirs
                else:
                    index = min(set(range(slots)) - indexes)
                    slot = slot_path(lock, index)
                    text = lock_owner_text(owner, command, timeout, slots, run_gb)
                    key, what, blocking, retry = "race", str(slot), [slot], True
                    if take_slot(slot, text):
                        if slots == 1:
                            texts.append(text)
                            claim = slot
                            # nobody is admitted beside slot 0 held alone: the queue behind it waits
                            leave_queue(ticket)
                            ticket = None
                            continue
                        try:
                            alone = index > 0 and alone_hold(lock)
                            # memory again, with every slot taken meanwhile (the check above and
                            # the mkdir aren't one step): of two runs that claim at once, the later
                            # one sees the earlier, and gives its slot back if they don't fit
                            late = None if alone else memory_refusal(
                                [(i, path) for i, path in held_slots(lock) if path != slot],
                                read_memory(), run_gb, reserve_gb)
                        except BaseException:
                            release_lock(slot, text)
                            raise
                        if not alone and not late:
                            return slot, text
                        release_lock(slot, text)
                        if alone:
                            what, blocking = str(lock), [lock]
                        else:
                            what, blocking = "memory ({})".format(late), theirs
            if time.monotonic() >= deadline:
                print("LOCK BUSY: gave up waiting for {} after {:g} s.\n{}{}{}".format(
                    what, wait_seconds, owners_text(blocking), queued,
                    "".join(line + "\n" for line in dropped.values())),
                    file=sys.stderr, end="")
                return None
            if claim is None:
                if ticket is None:
                    # this run waits: it takes its place in the queue, behind every live ticket
                    ticket = join_queue(lock, ticket_body)
                else:
                    refresh_ticket(ticket, ticket_body)  # the heartbeat, on every look
            if retry or any(ownerless_age(slot) is not None for slot in blocking):
                # another run took the slot, or slot 0, in between, or a slot is being taken or
                # released (no owner file for a moment): look again soon
                pause(0.1 + 0.3 * random.random(), stop_file)
                continue
            if said != key:
                if key == "lock":
                    print("Waiting for {} ({:.0f} s old), held by:\n{}".format(lock, lock_age(lock), read_owner(lock)),
                          end="")
                elif blocking:
                    print("Waiting for {}; held:\n{}{}".format(what, owners_text(blocking), queued), end="")
                else:
                    print("Waiting for {}.\n{}".format(what, queued), end="")
                sys.stdout.flush()
                said = key
            # the head of the queue looks more often: a slot freed meanwhile is its to take
            poll = HEAD_POLL_SECONDS if claim is None and not ahead else LOCK_POLL_SECONDS
            pause(min(poll, max(0.1, deadline - time.monotonic())), stop_file)
    finally:
        # on every way out: admitted, given up, an abandoned slot, the stop file, a signal, Ctrl+C
        leave_queue(ticket)
        if claim is not None:
            release_lock(claim, own_text(claim, texts))


def release_lock(lock, text):
    """Removes the lock only if its owner file is still the one this run wrote."""
    if read_owner(lock) != text:
        print("Lock {} no longer has this run's owner file; left in place.".format(lock), file=sys.stderr)
        return
    try:
        (lock / "owner").unlink()
        lock.rmdir()
    except OSError as error:
        print("Could not release lock {}: {}".format(lock, error), file=sys.stderr)


def utf8_safe_console():
    """Make printing safe on any console: a Windows console's code page (cp1252) cannot encode
    much of what a log holds (Cyrillic, typographic quotes, emoji), and print() raised
    UnicodeEncodeError, losing the summary. Output is UTF-8, an unencodable character replaced.
    An explicit PYTHONIOENCODING is kept: its encoding as given, with errors replaced unless it
    names its own error handler ("cp1252:strict")."""
    explicit = os.environ.get("PYTHONIOENCODING", "").strip()
    if explicit and ":" in explicit:
        return
    for stream in (sys.stdout, sys.stderr):
        try:
            if explicit:
                stream.reconfigure(errors="replace")
            else:
                stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError, OSError):
            pass


def main():
    utf8_safe_console()
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--log", type=Path)
    parser.add_argument("--summarize", type=Path, help="Summarize an existing log without running anything")
    parser.add_argument("--exit-code", type=int, help="Known exit code for an existing log")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT,
                        help="Seconds before the process tree is stopped (exit 124); 0 means no limit. "
                             "Default %(default)s")
    parser.add_argument("--allow-sleep", action="store_true",
                        help="Don't keep Windows from idle sleep while the command runs")
    parser.add_argument("--lock", nargs="?", const=DEFAULT_LOCK, type=Path,
                        help="Take a slot of this lock directory for the run (default " + DEFAULT_LOCK + ")")
    parser.add_argument("--lock-wait", type=float, default=3600,
                        help="Seconds to wait for a slot, or for memory, before giving up (exit 75). "
                             "Default %(default)s")
    parser.add_argument("--slots", type=int, default=os.environ.get("AGENT_CHECK_SLOTS") or None,
                        help="How many runs the lock admits at once (default $AGENT_CHECK_SLOTS, else from the "
                             "host's memory and cores; 1 where its memory can't be read). "
                             "With 1 the run is alone")
    parser.add_argument("--exclusive", action="store_true",
                        help="This run must be alone: one slot, whatever the host allows")
    parser.add_argument("--run-gb", type=float, default=os.environ.get("AGENT_CHECK_RUN_GB") or DEFAULT_RUN_GB,
                        help="Memory one run reserves, in GB (default $AGENT_CHECK_RUN_GB, else {:g})".format(
                            DEFAULT_RUN_GB))
    parser.add_argument("--reserve-gb", type=float,
                        default=os.environ.get("AGENT_CHECK_RESERVE_GB") or DEFAULT_RESERVE_GB,
                        help="Memory kept for everything else on the host, in GB (default "
                             "$AGENT_CHECK_RESERVE_GB, else {:g})".format(DEFAULT_RESERVE_GB))
    parser.add_argument("--owner", default=os.environ.get("AGENT_CHECK_OWNER"),
                        help="Who takes the lock (default $AGENT_CHECK_OWNER, else user@host)")
    parser.add_argument("--stop-file", type=Path,
                        help="Stop the run, or the wait for a slot, once this file exists, as on SIGTERM: the "
                             "slot is given back and the file removed (exit {})".format(STOP_EXIT))
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if args.summarize:
        if args.command or args.log:
            parser.error("--summarize cannot be combined with a command or --log")
        print(summarize(args.summarize.read_text(encoding="utf-8", errors="replace"), args.exit_code))
        return 0
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command or args.exit_code is not None:
        parser.error("supply -- COMMAND, or use --summarize with an optional --exit-code")
    if args.timeout < 0:
        parser.error("--timeout must be 0 (no limit) or positive")
    if args.slots is not None and args.slots < 1:
        parser.error("--slots must be 1 or more")
    if not (math.isfinite(args.run_gb) and math.isfinite(args.reserve_gb)) or args.run_gb <= 0 \
            or args.reserve_gb < 0:
        parser.error("--run-gb must be a positive number and --reserve-gb 0 or more")
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    log = args.log or Path("target/checks") / (stamp + "-" + str(os.getpid()) + ".log")
    log.parent.mkdir(parents=True, exist_ok=True)
    held = None
    import signal

    def forward(signum, _frame):
        raise Terminated(signum)

    # Windows: Ctrl+C is a KeyboardInterrupt, which stops the tree too; Ctrl+Break would end the
    # script with no cleanup, leaving its slot to read as LOCK OWNER GONE
    for name in (("SIGBREAK",) if ON_WINDOWS else ("SIGTERM", "SIGHUP", "SIGINT")):
        if hasattr(signal, name):
            signal.signal(getattr(signal, name), forward)
    started = None
    texts = []  # the owner texts this run wrote into its slot, the newest last (own_text)

    def mark_tree(tree, pgid=None):
        """The owner file says what the command's processes are (owner_verdict); False if it could
        not be written (the file then keeps what it said)."""
        if held is None:
            return True
        return restamp(held[0], texts, with_fields(texts[-1], {"tree": tree, "pgid": pgid}))

    def on_start(pid, method):
        mark_tree(method, pid if method == "process-group" else None)  # the group's id is the child's pid

    try:
        if args.lock:
            owner = args.owner or "{}@{}".format(getpass.getuser(), socket.gethostname())
            if args.exclusive:
                slots = 1
            elif args.slots is not None:
                slots = args.slots
            else:
                slots = default_slots(read_memory(), args.run_gb, args.reserve_gb, os.cpu_count())
            try:
                held = acquire_lock(args.lock, owner, command, args.lock_wait, timeout=args.timeout,
                                    slots=slots, run_gb=args.run_gb, reserve_gb=args.reserve_gb,
                                    stop_file=args.stop_file)
            except LockError as error:
                print("agent-check: " + str(error), file=sys.stderr)
                return 2
            if held is None:
                return LOCK_EXIT
            texts.append(held[1])
            if slots > 1:
                print("lock: {} (of {} slots)".format(held[0], slots))
            admitted_gb = args.run_gb
            if slots == 1:
                admitted_gb = alone_room(args.run_gb, read_memory())
                if admitted_gb < args.run_gb:
                    print("lock: alone, admitted as {:g} GB of --run-gb {:g}: the memory available".format(
                        admitted_gb, args.run_gb))
            # the command and its children (sbt, which sizes its test forks by them) inherit these
            os.environ.update(admitted_environment(admitted_gb, slots == 1))
        check_stop(args.stop_file)  # a stop asked for before the command starts: it never starts
        # killed from here until on_start has written the tree, this run's slot is kept; if the
        # file can't say so, it would still say not-started while the command runs, and a kill of
        # this script would get the slot removed under it: the command isn't started
        if not mark_tree(TREE_STARTING):
            print("agent-check: could not write tree={} into the owner file of {}; the command was not "
                  "started and the slot is given back".format(TREE_STARTING, held[0]), file=sys.stderr)
            return 2
        started = time.monotonic()
        try:
            # No shell interpolation; never overwrite evidence from an earlier check.
            with log.open("xb") as output:
                code, timed_out, method = run_with_timeout(command, output, args.timeout,
                                                           keep_awake=not args.allow_sleep,
                                                           stop_file=args.stop_file, on_start=on_start)
        except OSError as error:
            print("Could not run check: " + str(error), file=sys.stderr)
            return 2
        elapsed = time.monotonic() - started
        if timed_out:
            print("TIMED OUT after {:g} s (process tree stopped: {}) elapsed={:.1f}s log={}".format(
                args.timeout, method, elapsed, log.resolve()))
            print(summarize(log.read_text(encoding="utf-8", errors="replace"), TIMEOUT_EXIT))
            return TIMEOUT_EXIT
        print("exit={} elapsed={:.1f}s tree={} log={}".format(code, elapsed, method, log.resolve()))
        print(summarize(log.read_text(encoding="utf-8", errors="replace"), code))
        return code if code >= 0 else 128 - code
    except Terminated as stop:
        print("STOPPED by signal {}: the command's process group was sent it, then killed; log={}".format(
            stop.signum, log.resolve()), file=sys.stderr)
        return 128 + stop.signum
    except StopRequested as stop:
        print("STOPPED: {} appeared; {}".format(
            stop.path, "the command's tree was stopped; log={}".format(log.resolve()) if started is not None
            else "the command was not started"), file=sys.stderr)
        try:
            os.remove(str(stop.path))
        except OSError:
            pass
        return STOP_EXIT
    finally:
        if held is not None:
            release_lock(held[0], own_text(held[0], texts))


if __name__ == "__main__":
    sys.exit(main())
