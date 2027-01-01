# Development workflow

How work moves from a plan to production: branches and PRs to master, the batch cycle, review
triage, worktrees and the shared sbt lock, commits, integration, releases and the changelog.
Each rule has a short why and an example in this repository. Agent rules (models, effort,
`agent-check.py`, bounded waits) are §9; what to test and when is
[testing/practices.md](../testing/practices.md) §8. **Sources:** the roadmap's "Running agents
(how)" ([`2026-11-02-roadmap.md`](../plans/2026-11-02-roadmap.md#running-agents-how)); the PR series
and the review triage ([`2026-11-03-pr-series.md`](../plans/2026-11-03-pr-series.md),
[`2026-11-03-pr-review-triage.md`](../plans/2026-11-03-pr-review-triage.md)); the hotfix record in
[`docs/history/security/`](../history/security/2026-11-02-role-allowlist-hotfix.md);
[`CHANGELOG.md`](../../CHANGELOG.md).

## Contents

1. [Plans and the roadmap](#1-plans-and-the-roadmap)
2. [The batch cycle](#2-the-batch-cycle)
3. [Review triage](#3-review-triage)
4. [Worktrees, the sbt lock and the environment](#4-worktrees-the-sbt-lock-and-the-environment)
5. [Commits](#5-commits)
6. [Branches, PRs and merging](#6-branches-prs-and-merging)
7. [Releases, hotfixes and the changelog](#7-releases-hotfixes-and-the-changelog)
8. [Keeping the practices docs current](#8-keeping-the-practices-docs-current)
9. [Agent efficiency](#9-agent-efficiency)
10. [Guards](#10-guards)

## 1. Plans and the roadmap

**1.1 Work starts from a plan, and the roadmap indexes every plan.** A batch has a plan section
(scope, decisions, checks) under `docs/plans/`; the roadmap names its branch, state and what it
waits for, and is updated when a batch starts, lands or gets a decision. *Why:* an agent or a
person restarting from the roadmap finds every open thread (roadmap header).

**1.2 Decisions are the user's and are recorded.** A plan lists its open questions, each with a
word label ([docs README](../README.md) §4, "Labels are words"); the answer
goes into the plan with "(user, <date>)", and the roadmap's "Inputs still needed" lists what
still waits. *Example:* round-images D1–D20, all decided 2026-11-02.

**1.3 A plan's lifecycle** (active → done → rules folded into practices → deleted, or moved to
`docs/history/`) is in [docs/README.md](../README.md) §2.

**1.4 A plan exists in the repository from its first draft.** A plan or design is committed to
`docs/plans/` (a draft PR while undecided), never kept only in an agent's scratchpad or a temp
directory; see CLAUDE.md "Plans and decisions as an agent". *Why:* a reviewed plan with 16
open decisions was lost with a cleaned scratchpad (2026-11-25).

## 2. The batch cycle

**2.1 Implement → orchestrator check → independent review → fixes → follow-up review.** The
implementer works on its own branch and worktree and records results in the plan; the
orchestrator checks the diff and the results before asking for review; an independent reviewer
gets the final diff, the invariants and the validation results; the implementer fixes; a second
review only if the fixes are material. *Why:* an author doesn't see their own gaps (the docs
consolidation's review found a lost escape in a copied query), and one review plus one follow-up
is normally enough (§9.6).

**2.2 One batch, one theme.** A batch does what its plan section says; a finding outside it goes
to a plan or the triage (§3), not into the diff. At most 2–3 batches are open at once (PR series,
"Per-PR gate"). *Why:* a reviewer can check one theme; parallel batches touching the same files
conflict on merge.

**2.3 Results with ids.** A batch records the commit it tested, the command, totals and the log
path under `target/checks/` (performance §2.5 for measurements). *Example:* "235 total, 0 failed,
1 skipped (`target/checks/20261103-142924-27616.log`)" (PR series, revision 5).

## 3. Review triage

**3.1 Every valid review comment gets one class** (CodeRabbit's and our own stack-aware
reviews alike):
1. **fixed later in the stack**: the reply names the first later PR whose tip no longer has it;
2. **already planned**: the reply links the plan section;
3. **not fixed and not planned**: a new entry in the triage document (id `R<PR>-<n>`, severity,
   the tip's file:line and at the final tip, the failure scenario, a suggested fix, the plan or
   batch that should take it), and the reply links it;
4. **not applicable or a false positive**: the reply gives the reason.

*Why:* in a stack, most comments on an early PR are already fixed later; replying with the PR
that fixes it avoids reopening done work, and the entries keep the rest from being lost.
*Example:* R198-1 (a job that crashes the JVM is retried forever) is cited by performance §4.2.

**3.2 A stack-aware review** checks each finding against the later tips and the plans before
flagging it, and flags only what is neither fixed later nor planned.

**3.3 CodeRabbit one PR at a time.** Its reviews come about one per 45–50 minutes and its chat
answers are limited per hour, so reviews are requested one PR at a time, in stack order. The
user's choice of 2026-11-03 was to request one review, triage it, then request the next. On
2026-11-13 the maintainer asked for the loop to run continuously on its own (started, restarted
and continued automatically, from a scheduled task) with a triage queue, so it no longer waits
for triage: each review with comments, and each parked PR, is queued, and the queue can run
ahead of triage. The orchestrator triages from the queue (replies in each thread, new entries
in the triage document) and marks the PR triaged. A fix pushed to a PR during triage changes the
PR's own-diff hash, so the loop requests a re-review (queued again if it has comments); a merge
of the base, or a stack rebuild that keeps the PR's changes, does not. The loop halts until
`--resume` after 3 different PRs in a row without a usable answer, or on a reply saying reviews
are paused or disabled. The tools and their limits:
[`scripts/review/`](../../scripts/review/README.md); the loop's files live outside every checkout
and its request state is rebuilt from GitHub, so nothing is lost with a session.

**3.4 Every review thread is answered and resolved before merge** (the maintainer's decision of
2026-11-26), on every PR, CodeRabbit's threads and people's alike: a reply on the thread (the
fixing commit for a point fixed in this PR, otherwise a reply per §3.1), then the thread is
resolved. Real points go to the PR's builder as fixes. If CodeRabbit posted nothing (its rate
limit), the PR doesn't wait for it: our own review stays the gate. The `master` ruleset requires
conversation resolution, so an unresolved thread blocks the merge (§10). *Why:* a point left in
an open thread is lost at the squash.

## 4. Worktrees, the sbt lock and the environment

**4.1 One worktree per batch.** `git worktree add ../wlxjury-<name> -b <topic>/<name> origin/master`,
with the topic prefixes of CONTRIBUTING.md (`fix/`, `feature/`, `docs/`, ...).
The user's own checkout of this repository (with untracked files) and of wlxjury-infra (uncommitted
work and secrets) are never modified by agents. Never link or copy
`node_modules` or `data/cache` between worktrees: `sbt test`'s `jsTest` runs `npm ci`, which wiped
the original checkout's packages through a junction; a copied fixture dump measures another schema.

**4.2 sbt and test JVMs run in the slots of one lock, across all worktrees.** A run is admitted
when a slot is free and memory allows it; a host with one slot runs one sbt or test JVM at a time.

*The slots.* The lock is the directory `.sbt-jvm.lock` in the folder that holds the repository and
its worktrees, the same for every worktree:
`LOCK="$(cd "$(git rev-parse --git-common-dir)/../.." && pwd)/.sbt-jvm.lock"` (`AGENT_CHECK_LOCK`
overrides it for `agent-check.py`). Slot 0 is that directory, slot N the directory `$LOCK.N` beside
it. A slot is held while its directory exists (`mkdir`, so two runs never take one), with an
`owner` file inside: `owner=` (the agent or person), `pid=`, `host=`, `started=` (ISO time with
offset), `timeout=` (seconds, 0 for none), `cwd=` and `command=`, one per line, and, if the run shares
the lock, `slots=` (the number of slots it counted) and `run_gb=` (the memory it reserves). Then
`tree=`, what the command's processes are, by which a gone owner is judged (*Abandoned slots*
below): `not-started` while the run waits or is admitted, `starting` just before the command
starts, and once it runs how its tree is stopped: `process-group` with `pgid=` (POSIX: the command
leads a process group of its own, whose id is its pid, and sbt's test JVMs are in it),
`job-object` (Windows) or `taskkill` (Windows without a job object); and on Linux `pid_start=`, the
owner's start in clock ticks since boot (`/proc/<pid>/stat`), which tells a reused pid apart, and
`boot_id=` and `pid_ns=` (the boot and the pid namespace, `/proc/sys/kernel/random/boot_id` and
the inode of `/proc/self/ns/pid`), which say where its pids mean something. If the `starting` line
can't be written (a full disk), the command isn't started: the slot is given back and the exit is 2.
`agent-check.py` writes it as `owner.new` inside the slot and renames it to `owner`, so `owner` is
never seen empty or half-written, and rewrites it the same way when `tree=` changes.

*How many.* `agent-check.py` counts the slots on the host it runs on: as many runs of 5 GB as fit
the total memory less 8 GB, one for every 4 cores, at least 1, with no fixed cap (`default_slots`;
3 on a 62 GB, 12-core host).
`--slots N` or `AGENT_CHECK_SLOTS` sets the number instead (`AGENT_CHECK_SLOTS=1`: one run at a
time on that host); `--run-gb` or `AGENT_CHECK_RUN_GB` and `--reserve-gb` or
`AGENT_CHECK_RESERVE_GB` change the two memory figures. The memory is read from Linux's
`/proc/meminfo`. The command learns what it was admitted as: `AGENT_CHECK_ADMITTED_GB` (its
`--run-gb`; for a run alone, which doesn't wait for memory, no more than the memory available when
it was admitted) and `AGENT_CHECK_ADMITTED_ALONE` (`yes` when it holds the whole lock), which the build
reads to size the test forks (testing §8.5). macOS and Windows have none, and there the test database's memory is the Docker
VM's, not the host's: one slot, unless `AGENT_CHECK_SLOTS` says otherwise, and then the slots
alone count. The figures were measured with three runs side by side on 2026-12-10, full suites
included ([the slots plan](../plans/2026-12-04-sbt-run-slots.md) §5).

*Admission.* A run that shares the lock takes the lowest free slot. Before it does, memory must
allow it (`memory_refusal`), each held slot counted at its own `run_gb=` (5 GB where an older
script wrote none) and this run at its `--run-gb`: beside a held slot, the held slots and this
run fit the total less the reserve; and this run's memory is available now (`MemAvailable`),
plus that of every held slot younger than 10 minutes, whose run hasn't taken its memory yet. A
held slot whose owner file isn't written yet is waited for, and after its claim the run checks
memory again with every other slot, giving its slot back if two runs claimed at once and don't
both fit. A held slot and memory are waited for (`--lock-wait`, default 3600 s; then `LOCK BUSY`,
exit 75).

*The queue.* Waiters are admitted in arrival order. A run that has to wait writes a ticket into the
folder `$LOCK-queue` beside the slots (not `$LOCK.<name>`, which the hand check below lists): a
file named `<wall-clock ns>-<pid>-<host>` with `owner=`, `pid=`, `host=`, `queued=`,
`exclusive=`, `run_gb=`, `wait=` (its `--lock-wait`) and `command=`, written under a dot-name and
renamed. The waiter touches the ticket (its file time) on every look, a heartbeat. It takes the
ticket out when it stops waiting (admitted, `LOCK BUSY`, an abandoned slot, the stop file, a
signal, Ctrl+C) or when it takes slot 0 to wait there alone, and removes the folder when no
ticket is left in it. The rule is strict FIFO: a run tries for a slot only while no live ticket
is older than its own, whatever that older waiter waits for, so a shared run behind an exclusive
waiter waits too, and a small run waits behind one that waits for memory. A run that finds a slot
it may take and no live ticket takes it at once and writes none, as before. The head of the queue
(no live ticket ahead of it) looks every 2.5 s, so a freed slot isn't idle for long; the others
every 15 s.

A ticket is dead when the pid in its file name no longer runs and the host in its name is this
one (the fast path), or when it has been untouched for 90 s (twice the 15 s look plus a minute),
whatever its host or pid: its waiter was killed hard, its pid was reused, or its host sleeps. Any
waiter skips and removes a dead ticket, and names it in its wait output and in its `LOCK BUSY`
report: a ticket is a queue entry, not a slot, so the rule that agents never remove a slot doesn't
cover it. After a suspend every ticket reads as untouched for a moment and may be removed; its
waiter writes it again under the same name on its next look and keeps its place. The order is
the wall clock's (the time in the names): a clock stepped back can let a newcomer in ahead of
earlier waiters, which is unfair but never a deadlock.

*Alone.* With one slot a run is alone, and `--exclusive` asks for that on any host: the run takes
slot 0 with no `slots=` line and holds it while it waits for the other slots to empty. Nobody else
is admitted while slot 0 has no `slots=` line, whoever wrote it: such a run, a hand, or a copy of
`agent-check.py` without slots. These run alone:

- a benchmark, a load test or the stress harness (Gatling, JMH, `WritePathStress`, a `*Benchmark`
  main): no tests while a benchmark runs ([performance](../performance/practices.md) §2.3);
- a run that writes a store other worktrees read: scalawiki's `publishLocal` (the jars in
  `~/.ivy2/local` that every other run loads) and `sbt Docker/publishLocal` (the image tag
  `wlxjury:local`). *Exception:* `pushRemoteCache` to the shared compile cache (§4.8) takes an
  ordinary slot. It writes only an entry that isn't there, staged and renamed into place in one
  step, so a run reading the cache sees no entry or a whole one and never one that changes under
  it, which is what running alone protects the other stores from (they are overwritten in place);
- the live specs (`-Dintegration=true`, `-Ddocker.tests=true`): two runs double the anonymous
  requests to Wikimedia from one address, and `LocalImageCacheServiceDockerSpec` writes one
  directory under `/tmp`;
- any other lock taken by hand.

The full suite (`sbt test`) shares the lock like any other run. The fixture server
(`UiShotsServer`) takes an ordinary slot, admitted as a run of 8 GB (`--run-gb 8`: its database
is larger than a test run's), and holds it from its start to its stop: `browser-test/fixture-server.mjs start` and `scripts/ui-shots.py shoot
--start-server` run sbt through `agent-check.py --lock --run-gb 8` themselves (the script's own
lines go to `target/ui-shots/server-lock.log`, or `server-<label>-lock.log`; the owner is
`AGENT_CHECK_OWNER`, else `fixture-server@<folder>` or `ui-shots-fixture@<folder>`), and a server
started by hand runs through it too (testing §10.6, performance §1.7). Fixture servers and the
Playwright runs against them go side by side, with each other and with sbt runs, when the lock
admits them; only `npx playwright install` runs one at a time on a host (§4.7).

*Stopping a run.* `agent-check.py` gives its slot back when its command ends, on a timeout, on
SIGTERM, SIGHUP or SIGINT (POSIX), on Ctrl+C or Ctrl+Break (Windows), and when the file named by
`--stop-file` appears (exit 143; it looks every 2 s, also while it waits for a slot and just
before the command starts, which then never starts). A hard kill
runs none of that: SIGKILL, and on Windows any terminate (`TerminateProcess`: Node's
`child.kill()`, Python's `Popen.terminate()`), which leaves the slot behind. On Windows the job
takes the command's tree with it, and the next run removes the slot; on POSIX the command's
process group runs on, and the slot reads as `LOCK OWNER GONE` until the group has ended
(*Abandoned slots*).
A script that starts `agent-check.py` and must stop it creates the stop file and kills only if
that fails: `fixture-server.mjs` (`target/ui-shots/server-lock.stop`, on its start deadline, on
Ctrl+C or SIGTERM before the server is ready, and in `stop` when the start was cut short: a
signal only to a process `/proc` shows is this checkout's start, the stop file alone where `/proc`
can't be read, nothing to any other process) and
`ui-shots.py` (`server-<label>-lock.stop`).

*Taking it.* Prefer `python scripts/agent-check.py --lock --owner <name> -- <sbt command>`: it
takes a slot, writes `owner` (its own PID: the process that holds the slot for the whole run),
prints `lock: <directory> (of N slots)` when it shares the lock, and removes the slot when the run
ends, a timeout (exit 124) included; if writing `owner` fails it removes the slot again. Name
yourself with `--owner` or `AGENT_CHECK_OWNER`. By hand the lock is taken alone, never a numbered
slot: `mkdir "$LOCK"` as its own command, check that it succeeded, then write `owner` without
`pid=` (a Bash tool shell's `$$` exits with the command, so the lock would read as abandoned) and
without `slots=`: `printf 'owner=%s\nstarted=%s\ncommand=%s\n' <name> "$(date -Iseconds)"
'<command>' > "$LOCK/owner"`; then wait until no `"$LOCK".*` directory is left before starting
(`ls -d "$LOCK".*`); release with `rm "$LOCK/owner"` and `rmdir "$LOCK"`, only if you took it. A
lock taken by hand doesn't queue: take it only while `$LOCK-queue` holds no ticket. If
the directory exists, another run holds it: wait and retry, never delete it. Release a slot
between runs, not at the end of a session, and never chain the lock, the run or the release with
`git commit` in one command.

*Abandoned slots.* A slot whose owner is verifiably gone is removed by `agent-check.py` itself,
which then takes a slot or waits as usual and prints one line, `agent-check: removed the slot
<directory>: its owner, pid N on this host, <why>. Its owner file was:` followed by the file.
Verifiably gone means all of: `host=` is this host; on Linux `boot_id=` and `pid_ns=` are this
run's, and elsewhere the file has neither (a container that shares the hostname, `--network host`,
or WSL beside Windows sees other pids under the same name); its `pid=` no longer runs, or on Linux
runs as another process (its start isn't `pid_start=`); and nothing of its command can be left:
`tree=not-started`, `tree=process-group` read on POSIX whose `pgid=` has no process left (`killpg`
with signal 0: a killed `agent-check.py` leaves its command's group running, and a killed sbt can
leave its test JVMs, which hold the memory the slot counts), or `tree=job-object` read on Windows
(the job, whose only handle the owner held, closed with it and killed its tree). The group holds
what the command forks, not what runs elsewhere: Docker containers run under `dockerd`, so
Testcontainers' MariaDB is outside it and is removed by Ryuk about 10 s after the JVM ends, and
anything that calls `setsid` (Playwright's browsers) leaves it; admission reads `MemAvailable`, so
such leftovers' memory is still counted.

A slot from a previous boot of this host is removed too, whatever its pid, tree or namespace,
since every process of that boot is gone (on this host most restarts are power cuts): on Linux,
when `host=` is this host, `started=` is over a minute before this boot (`/proc/stat`'s `btime`,
else now less `/proc/uptime`), and `boot_id=` isn't this boot's, or the file has none and is an
older copy's (no `tree=` line, a `cwd=` starting with `/`). The start time keeps a live run on
another machine of the same name that shares the folder, which started after this boot; the
`cwd=` keeps a Windows run beside WSL, whose virtual machine may have booted after the run
started. Two runs may see the same gone owner
while a third takes the slot once one of them has removed it, so the removal is done under the
reapers' mutex, an OS lock (`flock`; `msvcrt.locking` on Windows) on the file `$LOCK-reap`
beside the slots, which the kernel gives back when its holder dies, a hard kill included: under
it the `owner` file is read again and must still be the one judged gone, and the slot is renamed
to `$LOCK-reaped-<ns>-<pid>` in one step and deleted. A slot taken meanwhile has another `owner`,
and `mkdir` can't take a slot until the rename has moved it, so a new owner's slot is never
removed. A removal the mutex blocks (held past 5 s) or whose rename fails (on Windows, a handle
open in the slot) is tried again on the next look; after 60 s of that it is reported, saying
which. `$LOCK-reap` stays; don't remove it.

Every other abandoned slot is not waited on, but reported (`agent-check.py` exits 75) with the
`owner` file to the orchestrator or the user, who releases it only under §4.6 (removing `owner`,
an `owner.new` if there is one, which `LOCK WITHOUT OWNER` prints, then the directory). An agent
never removes a slot by hand, whatever it reads. Reported: a gone owner that isn't verifiably gone
(`LOCK OWNER GONE`, saying why: its process group still has processes; `tree=starting`, a run
killed while it started its command; `tree=taskkill`, whose tree can't be looked at; no `tree=`
line, an `owner` written by a copy of the script from before the reaper, which records the
script's pid but not its command's group, unless it is from before this boot; a boot that started
before the owner did, a pid namespace or a tree another than this run's, or none on Linux; a
removal blocked or failing for 60 s); one older than max(1 h, `timeout=` + 5 min) by
`started=`, or the directory's time if there is no `owner` (`STALE LOCK`; its pid runs, or names
another host); and a slot directory that has had no `owner` for over 60 s (`LOCK WITHOUT OWNER`:
a run killed between its `mkdir` and its `owner`; a younger one is a claim or a release in
progress, looked at again within a second). An `owner` that is empty or has neither `pid=` nor
`started=` counts as none: there is no process to look at and no start time, so it too is a
claim in progress for 60 s, by the later of the directory's and the file's time, and then `LOCK
WITHOUT OWNER` (an older copy of the script, which writes `owner` in place, can still leave one
empty). A pid reused since its owner died reads as alive where `pid_start=` can't be compared
(macOS, Windows, an older `owner`): that slot is waited for and then reported as `STALE LOCK`.
While any slot is reported no run is admitted, also when another slot is free: the killed run's
JVM and container may still hold its memory.

*A copy of `agent-check.py` without slots* (a branch that hasn't merged the master that has them)
knows slot 0 only. While its run holds slot 0 nobody else is admitted, and it waits for a held
slot 0; but it doesn't wait for the numbered slots to empty, and it checks no memory. A copy from
before the queue neither writes a ticket nor reads one: it takes a slot it finds free ahead of
the queued runs, and its waits aren't queued (a transition caveat, gone once every worktree has
merged the queue). Merge `origin/master` into a worktree before its next run.

*Why:* the one-run rule was memory: two test JVMs didn't fit the laptop and its Docker VM. A host
with more runs several, but only what memory allows, and not the runs that measure time or write
what others read; the reasons for each figure, and what two runs share, are in
[the slots plan](../plans/2026-12-04-sbt-run-slots.md). Three full suites side by side took 19
minutes each, none failed, and the host kept 43.8 GB available (2026-12-10); a fixture server that
waited for the whole lock held every builder. A lock removed by a chained command that failed halfway is held forever or
released for someone else's run; and a lock without an owner, left by an agent that stopped while
its host slept, had others waiting all night with nobody to ask. Twice in one day (2026-12-22) a
session that ended left a slot whose `agent-check.py` was gone, and every agent stopped until the
maintainer removed it by hand: hence the reaper, which removes such a slot once nothing of its run
is left, and only then. A run killed between its `mkdir`
and its owner write left an empty `owner`, which had no pid to check and no start time, so
waiters waited for it until the hour-long stale limit (2026-12-15). Waiters looked every 15 s, so
a run that ended and at once started another `--exclusive` run retook the lock within seconds,
and others waited through its back-to-back runs (2026-12-15): hence the queue.

**4.3 The `env -u` prefix.** Every sbt or Docker run by hand on a machine with bot credentials:
`env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD <command>`
(testing §5.2).

**4.4 Windows, Linux and macOS.** On Windows sbt runs from Git Bash with the direct launcher and
UTF-8, since `sbt.bat` can strip quotes from `set ... Seq(...)` commands; Windows PowerShell 5.1 splits
`-Dfile.encoding=UTF-8` at the dot and drops the inner double quotes of the `set` argument when
passing them to a native program. On Linux and macOS, `sbt` itself (bash keeps the quotes), with
`-J-Xmx3g -J-Dfile.encoding=UTF-8`, and `python3` where `python` isn't installed. The command
lines are in CLAUDE.md, "Build, run and test".

**4.5 gh.** Scripts take the GitHub CLI from `GH` or `--gh`, else `gh` on `PATH` (set `GH` where
it isn't on `PATH`). Agents use it to read (PR lists, checks,
logs) unless the task says to write.

**4.6 After an agent fails, stalls or is stopped, the orchestrator cleans up what it left.** Right
away, before starting another run: list the processes it may have left (`java`, `node`, `python`
running `agent-check.py`; on Windows PowerShell's `Get-CimInstance Win32_Process -Filter
"Name='java.exe'" | Select ProcessId,ParentProcessId,CreationDate,CommandLine`, since `wmic` is
gone from current Windows 11), the Docker
containers it started (`docker ps --format '{{.ID}} {{.CreatedAt}} {{.Names}} {{.Image}}'`:
Testcontainers' `mariadb` and its Ryuk container), and the sbt lock's slots (§4.2, each one's
`owner` file). Stop or release only what is verifiably that agent's: the command line names its
worktree or its command, and the start time falls within its run; the slot's `owner` names it, or
its `pid=` is gone and `started=` is within its run. Anything else (another agent's JVM, the
user's dev server, a slot with another owner) is left alone and reported. Record what was found and done (PIDs,
container ids, the lock's `owner` text) in the batch's results or the session's notes. *Why:*
after the host slept mid-run, a stopped agent's forked test JVM and its container kept the
memory and the lock, and the next runs waited on them; cleaning up by name alone (`taskkill /IM
java.exe`) would have killed a parallel batch's run.

**4.7 Free memory, and two builders.** Before a heavy run (sbt, the fixture server, Playwright),
check free RAM: about 5 GB when it includes a fresh worktree's first test compile, about 3.5 GB
otherwise, 8 GB for the fixture server; a test run of several forks takes about 2.5 GB for sbt
(about 4 GB while it compiles, 1.6–1.8 GB once the build has given the compile's heap back before
the forks start, with the Gatling fixture's container near the end) and about 1.35 GB a fork (its
JVM and its MariaDB container: testing §8.5), so 7 GB for the default 3 forks, given to the lock as
`--run-gb 7`, 10 GB for the 5 forks a full run alone on the lock gets on 12 or more cores
(`--lock --exclusive --run-gb 10`; with less available, `agent-check.py` says so and the build
falls back to the default forks), and about 5 GB (the default slot) for the full suite in one fork. Without `-Dwlxjury.test.forks`, a run that shares the lock gets
only the forks its `--run-gb` has room for, at least one; if that is fewer than the cores give, it
runs recycled forks instead, twice as many groups at about 1.15 GB a fork (on 12 cores the default
5 GB slot, for a few specs, runs two, `--run-gb 6` three; testing §8.5). An explicit `-Dwlxjury.test.forks=N` is not capped, and the lock still counts the run
at its `--run-gb`: a run that names N reserves 2.5 + 1.35 × N GB for it, rounded up (`--run-gb 7` for 3). A local run of 3 forks or more runs 4 specs at a time in each fork unless `-Dwlxjury.test.specs-in-flight` says otherwise (testing §8.5, "Specs in flight"), within the same figures: the full suite at 4 in flight peaked at 5.0–5.1 GB in 3 forks and 7.3–7.4 GB in 5, each fork about 1.0–1.15 GB resident as one spec at a time (the [test-cost plan](../plans/2026-11-30-test-framework-evaluation.md) §12, "The full-suite A/B of specs in flight"); a recycled run and CI keep one spec at a time. On Linux `agent-check.py --lock` makes the check itself
for a run that shares the lock (§4.2), the fixture server's included; a run that is alone (one
slot, `--exclusive`), a run on macOS or Windows and a run without the script are checked by hand. That compile needs sbt's own heap, the launcher's `-Xmx`, at `-Xmx3g` (CLAUDE.md,
"Running checks as an agent"): a process of about 3.5–4 GB while it compiles (`Test / trimSbtHeap` gives
the compile's heap back before the forks start), plus each fork's test JVM
(its 384m heap set by the build; about 1.0–1.15 GB resident) and MariaDB (about 0.2–0.6 GB). scalac runs in sbt's JVM, so an `OutOfMemoryError` in its typer needs a larger launcher
heap, not a larger `Test / javaOptions`. CI's test jobs, the browser tests' fixture server and
`scripts/ui-shots.py` start sbt at 3g too.

Two builders (implementers, §2.1) and more work at once: their sbt runs, fixture servers and
Playwright runs go side by side when §4.2 admits them. One rule beyond the lock: no two `npx
playwright install` at once on a host (both write the browser cache in the home folder). A
builder opens its draft PR early, once the affected specs pass locally, so CI runs the full suite and
all three browsers; locally it runs the affected specs
plus `security.*`, and Playwright on Chromium only. In CI, the browser jobs delete the runner's Microsoft apt source
(`microsoft-prod.*`) before `playwright install --with-deps`: its `apt-get update` fetches every source, and a 403
from `packages.microsoft.com` (2026-12-16) failed the job before any test ran; nothing here needs that source. *Why:* several heavy runs at once made the
host kill processes (2026-11-16/17), and builders that wrote the lock without reading it
overwrote each other's (2026-11-26); fresh-worktree compiles ran out of heap at 1536m, and a CI
fixture server's at 2g (2026-11-30); the documented `-Xmx512m` dated from about 242 test sources
(now about 455). A heavy-run slot (`.heavy-run.lock`) kept the fixture server and Playwright one
at a time across worktrees until 2026-12-10, when two fixture servers and a Playwright run went
side by side beside targeted sbt runs (all three slots held) with no failure; the lock's memory check now covers them
([the slots plan](../plans/2026-12-04-sbt-run-slots.md), decisions 4 and 6).

**4.8 The shared compile cache.** A fresh worktree's first `Test/compile` (about 2 minutes and
a 3g sbt heap) can come from the shared remote cache instead: the classes and Zinc analysis of
`Compile` and `Test` of the application, `core`, `services`, `web-auth`, `api`, `graphql`, `web`, `accounts-password`, `accounts-email` and `flow`, kept in the folder `.sbt-remote-cache` beside the lock, the
same for every worktree:
`RC="$(cd "$(git rev-parse --git-common-dir)/../.." && pwd)/.sbt-remote-cache"`. The build uses it
only when `-Dwlxjury.remote-cache="$RC"` (or `WLXJURY_REMOTE_CACHE`) names it; without it nothing
changes, and `pullRemoteCache` or `pushRemoteCache` fails with a message naming the setting. A
folder inside the checkout is refused when the build loads. In a fresh worktree, pull before the
compile and push after it:

```bash
python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD \
  sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 -Dwlxjury.remote-cache="$RC" pullRemoteCache fmt Test/compile pushRemoteCache 'testOnly …'
```

`pullRemoteCache` fetches the entry whose key matches the worktree and says "remote cache artifact
not found" otherwise. `pushRemoteCache` stores the current classes only when their key has no
entry yet (about 3 s, 36 MB an entry; "already there" otherwise). An entry is keyed by everything
its classes are compiled from (`remoteCacheKey` in `build.sbt`): the JDK (its folder and version),
the sources with their paths, the generated Twirl and routes sources, the resources, the
libraries, the Scala and sbt versions, the compiler options, and the keys of the configurations
compiled before it (`flow`, `core`, `services`, `web-auth`, `api`, `graphql`, `web` and the account modules before the app, `Compile` before `Test`,
`core`'s `Test` before `services`', `services`' before the account modules', and theirs and `flow`'s before the app's). **A hit needs the same JDK**
as the run that pushed it: Zinc's analysis records the JDK's classes, so an entry of another JDK
would be extracted and then recompiled in full; with the JDK in the key, a run on another JDK
misses and pushes its own entry beside the first. A `git merge` or any edit that changes one of
those gives a new key, so the pull finds nothing and the compile is the ordinary incremental one;
push again once it is compiled.

An entry that doesn't match can't give wrong classes either: after a pull Zinc checks each source
and library against the analysis, as in any incremental compile, and recompiles what differs
(checked: an entry of other sources, forced, gave classes byte for byte equal to a clean
compile's). Nor can a concurrent push: it writes the entry into `.staging/` in the folder and
renames the whole entry into place, so a pull sees no entry or a whole one, and an entry once
written never changes (sbt's own push, through Ivy, rewrote an entry in place, and a pull at that
moment could read a missing or truncated jar). Two runs pushing the same key at once both stage
it; the second rename finds the entry there and drops its copy. That is why a run that pulls or
pushes takes an ordinary slot, not the whole lock (§4.2's exception).

**The folder runs as code:** the pulled class files are loaded by every run that pulls them, so
the folder and everything in it must be writable by its owner only. The push gives each folder and
file it creates owner-only write (`755`, `644`) whatever the umask (a `umask 002` would leave them
group-writable); a folder made before, or by hand, needs `chmod -R go-w "$RC"` once.

The folder is a cache: deleting it, or entries in it, only costs the next compile (`find "$RC"
-type d -name '0.0.0-*' -mtime +14 -prune -exec rm -r {} +` drops those older than two weeks; a
push killed midway leaves a folder in `.staging/`, safe to delete). **Delete only alone on the
lock** (`agent-check.py --lock --exclusive -- find …`): sbt's pull (1.13.2's `RemoteCache`, unchanged since 1.13.1) finds
the entry's jar in place, then empties the configuration's class folder and only then unzips the
jar, so an entry deleted in between fails that pull with the class folder empty. It gives no wrong
classes: rerun the pull, or let the next `Test/compile` recompile what is missing (Zinc finds the
class files gone; in a fresh worktree that is the whole configuration). Ivy also keeps a per-user
record of every entry it pulled, with the entry's location (`~/.cache/sbt/v1/cache/org.intracer/`),
and reads an entry from there while the file still exists: a pull can find a shared entry even
when `-Dwlxjury.remote-cache` names another folder, and deleting that record changes nothing but
the next lookup. CI doesn't use the cache. *Why:* a fresh worktree from `git worktree add` to a
green `ContestFilesPageSpec` took 153–155 s without it and 38 s with it, on a hit (the test
framework plan, §14).

## 5. Commits

**5.1 Commit only your paths.** `git commit -- <paths>`, never `git commit -a` in a shared tree.
`git add <paths>` and then a bare `git commit` commits everything staged, someone else's staged
files too: check `git diff --cached --name-only` first, or keep the pathspec on the commit.
*Why:* other agents' and the user's files are in the same status and the same index.

**5.2 Messages from a file.** Write the message with the Write tool into your own scratch folder
and commit with `git commit -F <file>`; never a heredoc or a multi-line `-m` (backslashes and
quotes get lost in the shell). The subject says what changed; the body says why and names the
plan.

**5.3 Trailers.** End the message with the attribution line the session gives (for example
`Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`). A squashed or curated commit keeps
the author, committer and dates of the last original commit in its range, adds
`Co-authored-by:` for every other distinct author in it, and one Claude trailer only if an
original had one (PR series, "Authorship and dates"). *Why:* the stack must show who wrote the
work and when, not when it was rearranged.

**5.4 Never amend or force.** New commits for fixes; no `--amend`, rebase or force push on a
pushed branch; no `--no-verify`.

**5.5 Commits are formatted.** Scala and sbt files are formatted by scalafmt with
`.scalafmt.conf`: `sbt fmt` before committing, `sbt fmtCheck` to check (people's IDE setting and
the optional hook: CONTRIBUTING.md, "Formatting"). A change to `.scalafmt.conf` or to scalafmt's
`version` comes with its reformat in the same PR, and a reformat is a commit of its own (only
`sbt fmt`'s output), so it can be listed in `.git-blame-ignore-revs`. *Why:* a diff then holds the
change, not the formatting; the code drifted from a config that nothing ran
([plan](../plans/2026-12-17-scalafmt-check.md)).

**5.6 Imports, not fully qualified names.** Scala code names a class, object or method through
an import: `PoolTxRunner.read` with `import db.scalikejdbc.PoolTxRunner`, not
`db.scalikejdbc.PoolTxRunner.read`. A full name stays only where it is needed:
- two names that clash in one file: a renaming import
  (`import org.scalawiki.dto.{Image => CommonsImage}`), or `_root_.` where an import can't
  work (a name in scope hides the package);
- Scaladoc links;
- strings (config keys, logger names).

The rare deliberate exception beyond these is a definition marked
`@SuppressWarnings(Array("warts.NoQualifiedName"))`, WartRemover's own suppression, with the
reason in a comment beside it.

Twirl templates keep Play's `views.html.<name>(...)` call. The code was rewritten to imports in
one generated commit (Scalafix, run once and not kept; `.git-blame-ignore-revs`), and the compile
refuses a new full name. The check is the WartRemover wart `warts.NoQualifiedName` (the
subproject `warts/`), which the compiler runs on the main code of the application and its modules, tests and Gatling
simulations: each hit is a compile error, at the chain's first name. `-Dwlxjury.full-names=warn`
makes the hits warnings, all of them listed, and `=off` leaves the wart out, for a one-off local
run only. It reads the compiler's symbols, so it finds a written chain that starts at a top-level
package, the project's or any library's, without a list of roots. Left alone: an imported name,
`_root_.` chains, `views.html.<name>`, a nested package reached by an import
(`mutable.ListBuffer` after `import scala.collection.mutable`), the generated routes and Twirl
sources, and the code a macro expands to. It runs only on the files a compile compiles:
changing `-Dwlxjury.full-names` changes the scalac options, so the next compile recompiles
everything; at `=warn`, an up-to-date compile, or one that pulls a shared cache entry, lists
nothing after that, and `Compile/printWarnings` (`Test/printWarnings`) repeats the stored
warnings. A change to the wart's own code does not re-run it on unchanged files: delete the class
folders (`target/scala-2.13/classes`, `test-classes`) first. *Why:* a file's dependencies then
show in its imports, and lines stay short. The subproject has two more warts, on the tests only and
always errors, `warts.NoHelpersRequest` and `warts.NoDirectActionCall` (testing practices §2.4a);
`=off` leaves them out too.

## 6. Branches, PRs and merging

Since 2026-11-20 every change is a PR to `master`, merged as one squash commit. The short version
for people is [CONTRIBUTING.md](../../CONTRIBUTING.md).

**6.1 Branch from master, one PR per change.** `git switch -c <topic>/<short-name> origin/master`
(`fix/`, `feature/`, `docs/`), in its own worktree when several changes are in flight (§4.1); the
PR targets `master` and keeps to one theme (§2.2). *Why:* a squash makes one commit per PR, which
is reviewed, bisected and reverted as one change.

**6.2 Squash with GitHub's button.** `master` requires a PR, linear history, resolved review
threads (§3.4), no force push and no deletion (enforced). Planned, once the maintainer sets them:
"Squash and merge" as the only merge method and head branches deleted after the merge; until then,
use "Squash and merge". The PR title and description become the commit's message, so the title
says what changed and the description is a short summary of why (the PR template); long notes,
screenshots and logs go in comments. The PR's own commits stay on the PR, not on master. *Why:*
master reads as one line of reviewed changes; the work history stays one click away.

**6.3 Who pushes and edits PRs, and without force.** Contributors push their own branches and
open their PRs. Nobody force-pushes a branch under review. Only the PR's author or a maintainer
edits a PR body; anyone else who needs a change there asks for it. A PR is merged by a maintainer.
*Why:* two writers of one body overwrite each other.

**6.4 Review fixes are new commits; master comes in by a merge.** Fix on the branch with new
commits (§5.4); take newer master with `git merge origin/master`, never a rebase. The squash
flattens it all anyway. *Why:* reviewers' threads stay attached to the commits they commented on.

**6.5 Stack only when a change needs an unmerged one.** The child PR targets the parent's
branch; merge bottom-up. After the parent PR is squash-merged, find its squash commit
(`Sp=$(git log origin/master --grep '(#NNN)' --format=%H -1)`, with the parent's PR number), and
in the child branch run `git merge "$Sp^"` (a normal merge of master just before the squash; on
a conflict keep the child's side), then `git merge -s ours "$Sp"`, then check that
`git diff origin/master...HEAD --stat` shows only the child's changes, and push. If the parent's
branch was deleted, GitHub retargets the child PR to master; otherwise change its base to
`master` by hand. Merges only. *Why:* the squash shares no history with the parent's commits, so
a plain merge of master would conflict on the parent's own lines.

**6.6 CI must be green** before merging (testing §8.3). The `master` ruleset requires
`sbt test (mariadb:10.6.22)`, `private-strings` and `scalafmt`. The browser tests and coverage
run on every PR but are not to be required until
reruns on one master SHA separate flakes from failures; a red one is still looked at (testing §7).
A red master is noticed by an issue: `master-red.yml` (a `workflow_run` workflow, `scripts/master_red.py`) runs after
each CI run of master, a push or the weekly run, and reconciles the issue with the state it reads from the API, not
with its event: the result of the CI run of master's current head that finished last (push or weekly). Red (failed,
timed out, failed to start, or cancelled: a master run is never cancelled by CI's concurrency, and a job past its
`timeout-minutes` ends `cancelled`, as the test job's 45 minutes did in run 45661742606 on 2026-11-25) opens "CI fails
on master at <commit>" with the commit, the failed jobs and a link to the run, or comments on that issue while it is open; green closes it; while a
run of the head runs, nothing changes. CI's runs of different commits overlap (`ci.yml`'s concurrency group has the
commit), so an older commit's result that finishes late decides nothing, and an event the job's concurrency drops
(GitHub keeps one pending) loses nothing, since the run that replaced it reads the same state. It also runs every three
hours on its own, so a write that failed on an API error is made then; and it reads master's head again just before a
close, so a push in between leaves the issue open. The weekly run counts
because it is the 10.11 and query plan run that a quiet week has no push for. The maintainer, or the next PR's
author, looks at it before merging more. Its job alone has `issues: write` (with `actions: read` for the head's runs and
their jobs and `contents: read` for its script and master's head), uses no secret but `GITHUB_TOKEN`, and runs only
the default branch's script, never a PR's code. *Why:* master was red for 14 merges (#563–#576) and nobody looked at
master's runs.

**6.7 Branches from before 2026-11-20.** Until then finished work collected on
`ukwikidev/followups` and reached GitHub as stacked PRs (`[NN] <title>` on `stack/NN-<theme>`,
each based on the previous one; the series and its rules are described in
`docs/plans/2026-11-03-pr-series.md`). Master then got that work as squash commits, one per
stacked PR, #184–#390, with the top `88a0355e` (its tree is `stack/207-guide-shots`'s). A branch
made on the old history bridges once: if it contains `origin/stack/207-guide-shots`,
`git merge -s ours -m "Bridge: master's squash of #184-#390 has this content" 88a0355e`; if not,
first `git merge origin/stack/207-guide-shots`, then the same. `git diff 88a0355e...HEAD --stat`
must show only the branch's own changes. The rest of the stack (#391–#395) goes to master
bottom-up by §6.5. `stack/207-guide-shots` stays until every bridged branch is merged.

## 7. Releases, hotfixes and the changelog

**7.1 A release is a tree that was tested.** Its commit had the full suite run (or the same tree
did); the roadmap's "Before any production deploy" lists the maintainer's manual checks per release
(every release, then per migration range); the ZIP is built only after them. At the local release
build `test_database_restore` always runs and `test_release_script` only if `scripts/deployment/`
changed since the last released version; the release record lists which ran and why (operations
§3.3). The deploy itself is
[deployment.md](../deployment.md) and [operations](../operations/practices.md) §4.

**7.2 Releases are cut from master; hotfixes go to master first.** From 26.11.15 on, a release
is a release-commit PR on master (§7.4), squash-merged, and its tag goes on that master commit.
Earlier releases are recorded by their `release/<version>` branches (26.11.14 was deployed on
2026-11-24 from `release/26.11.14`, kept in the private archive; 26.11.15 is the first release
cut from this repository's master). A hotfix while master has unreleased work: the smallest fix as a PR to
master first; then a `release/<version>` branch from the last release's tag (once release tags
exist; until then from its `release/<version>` branch) gets the squash commit with
`git cherry-pick -x`, and the hotfix release is built, deployed and tagged there. Planned
(pending the maintainer's settings): a ruleset protecting `release/*`. A fix that needs its own
runbook or data script gets them in the same PR; the hotfix record moves to `docs/history/` and
is deleted when a release replaces it. Its changelog fragment rides along with the cherry-pick:
on the release branch `fold --into "### 26.11.13.1"` puts it in the hotfix's block, and master
skips it later only once that block is on master (§7.3). *Why:* production can't take the untested distance
between its release and master for one fix, and a fix made on master first can't be lost by the
next release. *Example:* 26.11.13.1, on `release/26.11.13.1` from `release/26.11.13`.

**7.3 The changelog** (`CHANGELOG.md`) lists each change in one short user-facing line (decided
2026-11-24; [CONTRIBUTING.md](../../CONTRIBUTING.md), "Changelog entries"). Each release has
**Features**, **Fixes**, **Security** and **Operations** groups as needed, with its migrations on one
line; implementation detail stays in the PRs and the git history. It leaves out unmerged work,
hosting and server details, refactors, tests-only, docs-only and CI changes. "Unreleased
(on master, not yet deployed)" comes first, then the release built but not deployed. Deployed releases are dated from their migrations
(production's `flyway_schema_history.installed_on`, the first migration a deploy applied; a change
without a migration is dated from a deploy record); earlier releases by their development period
or git tag. A batch adds its line in the same PR as a fragment file,
`changes/unreleased/<branch-name>.md` ([format](../../changes/unreleased/README.md); decided
2026-11-26: lines appended under Unreleased made every open PR conflict in CHANGELOG.md, and
GitHub ran no PR CI until master was merged in). CI's `changelog fragments` check refuses a PR
that adds a line under Unreleased: one that makes Unreleased longer with a line the base did not
have. Rewording a line there (a typo fix) passes; a new line always goes in a fragment. The check
cannot tell a line replaced by an unrelated one from a reword: review catches that. **Hotfixes:**
the hotfix's released block is ported to master's CHANGELOG.md (its deploy record PR) **before
master's next fold**; the fold then skips the hotfix's fragment, whose line is already in
CHANGELOG.md, and deletes it. Folded before the port, the line would land twice, in Unreleased
and in the hotfix's block. The release commit folds the fragments into Unreleased
(`python3 scripts/changelog-fragments.py fold`, which deletes them) and moves the block under its
release heading (§7.4) with its date. Cite only this repository's PRs, as `(#123)`.

**7.4 Calendar versions** (decided 2026-11-03). A release is named `YY.MM` for the month it
ships (`26.11`), with `.N` for an extra deploy in the same month (`26.11.1`, `26.11.2`). Between
releases `build.sbt` carries the next release as a snapshot (`version := "26.11-SNAPSHOT"`;
rename it if the release slips to a later month). Releasing:
1. the release commit sets `version := "26.11"` and folds the changelog fragments
   (`python3 scripts/changelog-fragments.py fold`, then the Unreleased lines move under the
   release's heading, §7.3): a PR to master, squash-merged, then the tag on
   that commit, pushed before the deploy: the build's help links open the guide at it
   (a hotfix release: on its `release/<version>` branch, §7.2; up to 26.11.14 each
   release commit was on its own `release/<version>` branch);
2. build with `-Dwlxjury.buildId=26.11` (the ID becomes `26.11-<commit>`, the ZIP
   `wlxjury-26.11.zip`; [deployment.md](../deployment.md), "Build and rehearse");
3. after the deploy, the changelog heading becomes `## 26.11 (YYYY-MM-DD)` with the deploy date
   (§7.3), and the next PR to master sets the next snapshot:
   `26.12-SNAPSHOT`, or `26.11.1-SNAPSHOT` if another deploy is planned in the same month. Never
   leave `26.11-SNAPSHOT` after `26.11` ships: a snapshot names the release still to come, and
   later builds would read as older than the deployed `26.11`;
4. after the deploy of a release that migrates the database, a PR to master deletes from
   `db.migrations.FlywayUpgradeSpec` the per-migration checks of the migrations before the
   release's first, keeping the release's own and the unreleased ones (a guard the app relies on
   moves to its table's DAO spec first, [db](../db/practices.md) §8.8). *Why:* a migration's
   rollback SQL is needed only to undo the latest release that migrated, and each check costs every
   test run a database of its own. *Example:* 26.12.1 (V116–V123) let V84–V115's checks go.

The release artifact is the ZIP (`sbt dist`); there are no Debian or RPM packages (dropped
2026-11-04). Builds before the scheme are `0.13-…` and keep their names; `26.11` sorts after
`0.13`. *Why:* the version says when a deployed build shipped. *Guard:* `deployment.BuildIdentitySpec` checks the version's form in the packaged
manifest.

## 8. Keeping the practices docs current

**8.1 The rule.** A batch that adds a test layer, a tool, a guard or a rule updates the matching
practices doc (and its checklist line and guards table) in the same PR; the reviewer checks it.
Which doc is which: [docs/README.md](../README.md) §3. *Why:* the docs are read before a change
(CLAUDE.md's pointers); a rule only in a plan is lost when the plan is deleted.

**8.2 Code that contradicts a rule** goes to the practices doc's "where the code doesn't follow
these yet" list (db §11) or the triage, not silently into the rule's wording.

**8.3 Lists that follow the code.** A PR that fixes an entry of a "where the code doesn't follow
these yet" list, or a security register item, updates that entry in the same PR; a release
that deploys a register item's fix updates its status. *Why:* stale lists send triage after
fixed code and hide what is really open.

## 9. Agent efficiency

These rules apply to every coding agent (Codex and Claude). What to test and when is
[testing](../testing/practices.md) §8; how to benchmark is
[performance](../performance/practices.md) §2.

**9.1 Choose the model and effort for the task**, not by defaulting to the most capable option.
Use a lower-cost near-peer for routine implementation and independent reviews when it meets the
need: GPT-6.1 Sol is described as near GPT-6 Astra on coding, computer use and professional work
at one-fifth of Astra's standard input/output token prices; Claude Opus 5.5 is described as
performing at Claude Fable 5.1 level on most work, with 60% lower standard input/output token
prices ($4/$20 vs. $10/$50 per million tokens). Check current prices and task-specific benchmark
gaps before extended or high-volume use; token prices do not necessarily map directly to a
product's subscription quota. Escalate to the more expensive model when a relevant capability
gap, task difficulty or a failed first attempt justifies it. Use medium effort for ordinary
implementation and low effort/a smaller available model for mechanical extraction, log summaries
and simple edits when the host allows selection. Reserve high effort for unresolved
authorization, migrations, concurrency or architecture decisions; high effort does not by itself
require the most expensive model. Instructions cannot change a running model: report the actual
setting rather than claiming a switch. Codex defaults are in `.codex/config.toml`; explicit
app/session choices may override them. Sources:
[GPT-6.1 Sol](https://openai.com/index/introducing-gpt-6-1-sol/) and
[Claude Opus 5.5](https://www.anthropic.com/claude-opus-5-5).

**9.2 Keep the task bounded.** Confirm the signed-in account and target contest before
investigating a reported permission failure. Do not weaken authorization because another account
has the expected role.

**9.3 Keep the context small, not the evidence.** Search with `rg -n` first, then read the
relevant range. Do not repeatedly dump whole controllers, plans, dependency catalogs or tool
inventories. Parse structured results with scripts; give the model the derived table and
anomalies, not raw samples. Preserve full logs and machine-readable benchmark results. Reduce
what enters model context, not evidence or required safety/release checks. Do not change
sandbox, approval or deployment safeguards to save usage.

**9.4 Run checks through `scripts/agent-check.py`.** `python scripts/agent-check.py -- COMMAND`
saves full output under `target/checks/`, prints a bounded summary, and preserves the exit code.
To inspect an existing log: `python scripts/agent-check.py --summarize PATH --exit-code 1`.
Inspect a named failing block only if the summary is insufficient. A successful failure-path test
may log `[error]`; use test totals and the process exit code, not that prefix alone. `--lock`
takes a slot of the shared sbt lock, `--lock --exclusive` the whole lock for a run that must be
alone (§4.2); `--timeout` stops a stalled run (testing §8.1a). Compile
changed Scala/tests before a costly run; on Windows use the direct sbt launcher from Git Bash,
on Linux and macOS `sbt` (§4.4), with `-Xmx3g` and about 5 GB free for a fresh worktree's first
test compile (§4.7), which the shared compile cache can replace (§4.8). After editing Scala, format it in the same sbt run as the compile:
`agent-check.py --lock -- sbt fmt Test/compile …` (§5.5); `fmt` needs no test forks.

**9.5 Long runs and waits.** The Bash tool's foreground limit is 600 s (10 min): run a check
expected to take longer (a cold compile, the full suite, a Gatling or stress run) with
`run_in_background`, inside `agent-check.py --timeout …`, and wait for its completion notice
instead of a foreground call that the tool would cut off. While a process runs, use the tool's
bounded wait (up to 60 seconds) rather than alternating sleep, clock, tail and status calls. Keep
required user updates short. Do not reopen unchanged source, reanalyse the plan, or print raw
logs on each wait. Resume investigation only on completion, failure, or a meaningful progress
change.

**9.6 The independent reviewer.** Use an independent reviewer only when requested or required.
Give it the final diff, relevant invariants and concise validation results. One review plus one
follow-up for material fixes is normally enough; do not re-review each assertion, import or
helper qualification. Do not rerun tests in the reviewer unless a specific uncertainty requires
it.

## 10. Guards

| Rule | Enforced by | State |
|---|---|---|
| 3.4 review threads resolved before merge | the `master` ruleset (conversation resolution required) | enforced |
| 4.2 sbt runs in slots, by memory | the slot directories; `agent-check.py --lock` counts the slots, checks memory, writes `owner`, waits in arrival order (the queue), reports a slot whose owner is gone or that is older than an hour (`scripts/test_agent_check.py`) | by convention (taking it by hand stays possible; `--exclusive` is the caller's to pass) |
| 4.2, testing 8.1a time limit per run | `agent-check.py --timeout` (default 1200 s, tree killed, exit 124; `scripts/test_agent_check.py`) | enforced for runs through the script |
| 4.6 cleanup after a failed agent | the orchestrator | manual |
| 4.3 no credentials in CI | `TestConfigAnonymousSpec` (workflows) | enforced |
| 5.3 trailers | review | planned: none |
| 5.5 formatted commits | `sbt fmtCheck`; the optional `pre-commit` hook; CI's `scalafmt` job (`format.yml`), required on `master` | enforced (required check); the hook is opt-in |
| 5.6 imports, not full names | the wart `warts.NoQualifiedName` (`-Dwlxjury.full-names`, default `error`) | enforced: compile error |
| no `return` inside a lambda | scalac's `-Xlint:nonlocal-return` (`build.sbt`) | enforced: compile error |
| 6.1, 6.2 PR required, linear history, no force push or deletion on master | the `master` ruleset | enforced |
| 6.2 squash as the only merge method; head branches deleted after the merge | the repository's merge settings | planned (pending maintainer settings) |
| 6.4, 6.5 merges, no rebase or force push on PR branches | review | by convention only |
| 6.6 green CI on PRs | `ci.yml`, `private-strings` and `format.yml` on every PR; `sbt test (mariadb:10.6.22)`, `private-strings` and `scalafmt` required on `master` | enforced (required checks); browser tests and coverage not required |
| 7.2 `release/*` protected | a ruleset | planned (pending maintainer settings) |
| 7.1 pre-deploy checks | roadmap list, done by the user | manual |
| 7.3 changelog line per batch | review | planned |
| 7.4 calendar version form | `deployment.BuildIdentitySpec` (the packaged manifest's version) | enforced |
| 8.1 practices updated with the batch | the reviewer (testing checklist's last line) | review only |
