# sbt run slots: several sbt and test runs at once when memory allows

Status: **decided and measured**: decided by the maintainer on 2026-12-04 (§6), and decisions 1,
3, 4 and 6 revised on 2026-12-10 from runs side by side (§5): no fixed cap, the full suite
shares the lock, the fixture server takes an ordinary slot, and the heavy-run slot is gone. The
script, its tests and the practices text are in PR #319 (branch `feature/sbt-run-slots`); what
is not verified is §7. Dates: 2026-12-04, 2026-12-10.

**Goal.** Until now exactly one sbt or test JVM ran at a time across all worktrees
([workflow practices](../workflow/practices.md) §4.2, `scripts/agent-check.py --lock`). The rule
came from memory: the test compile needs about 3 GB of heap, and two runs didn't fit the laptop of
the time and its Docker VM. A host with 62 GB and 12 cores takes several runs of about 5 GB. This
change admits several runs when memory allows, and keeps one run at a time on a small host.

No sbt and no JVM was run for the draft: the findings of §4 come from reading the build, the
tests and the docs. The defaults were then set from the runs of 2026-12-10 (§5), when every
builder's sbt run went through this branch's script.

## 1. The design as built

- **Slots.** Slot 0 is the lock directory `.sbt-jvm.lock` itself, slot N the directory
  `.sbt-jvm.lock.N` beside it. A slot is taken with `mkdir` and holds one `owner` file with the
  fields the lock had; a run that shares the lock adds a `slots=` line and a `run_gb=` line (the
  memory it reserves, `--run-gb`).
- **How many.** `default_slots`: `min(cores // 4, floor((MemTotal − 8 GB) / 5 GB))`, at least 1,
  with no fixed cap (decision 1, revised 2026-12-10). `--slots` or `AGENT_CHECK_SLOTS` sets the
  number; `--run-gb` or `AGENT_CHECK_RUN_GB` and `--reserve-gb` or `AGENT_CHECK_RESERVE_GB` change
  the two memory figures. On the 62 GB, 12-core host that is 3; on a 16 GB host it is 1.
- **Memory** is read from Linux's `/proc/meminfo`. On macOS and Windows it is unknown: 1 slot,
  unless `AGENT_CHECK_SLOTS` says more, and then only the slots count. The reason is not only the
  missing file: the test database runs in Docker's VM there, whose memory limit the host's figures
  don't show.
- **Admission** of a run that shares the lock (`memory_refusal`): a slot is free; beside at least
  one held slot, the held slots, each at its own `run_gb=` (5 GB where an owner file has none),
  and this run at its `--run-gb` fit the total less the reserve (a first run, with no slot held,
  skips this rule, as a run with one slot does); and `MemAvailable` has this run's memory plus
  that of every held slot younger than 10 minutes. A held slot whose owner file isn't written yet
  is waited for. The lowest free slot is taken, and memory is checked again with every slot held
  after the claim: if it no longer allows the run, the slot is given back and the run waits.
- **One slot is the old lock.** A run with one slot takes slot 0 with no `slots=` line, never
  reads memory, and writes the same owner file as before. `--exclusive` is one slot on any host.
- **Alone.** A slot 0 without a `slots=` line admits nobody else, whoever wrote it: a run with
  one slot, a lock taken by hand, or a copy of the script without slots. A run that is alone
  takes slot 0 first and then waits for the numbered slots to empty; a run that shares takes its
  slot first and then looks at slot 0 again, and gives its slot back if slot 0 is now held alone.
  One of the two always sees the other.
- **Abandoned slots.** `LOCK OWNER GONE`, `STALE LOCK` and `LOCK WITHOUT OWNER` (a slot
  directory with no owner file for over 60 s; a younger one is waited for, with short looks) are
  judged for every slot that exists,
  each one is printed, the run exits 75, and nothing is removed. No run is admitted while any slot
  is in that state, also when another slot is free.
- **Stopping a run so that it gives its slot back.** A timeout, SIGTERM, SIGHUP and SIGINT
  (POSIX), Ctrl+C and Ctrl+Break (Windows), and the file named by `--stop-file` (checked every
  2 s, also while waiting for a slot; exit 143). A hard kill (SIGKILL; on Windows any terminate,
  Node's `child.kill()` and Python's `Popen.terminate()` included) leaves the slot as `LOCK OWNER
  GONE`. `fixture-server.mjs` and `ui-shots.py` stop the `agent-check.py` they started through
  its stop file, and kill only if it hasn't ended a minute later.

## 2. Where it differs from the first sketch, and why

- **A cores bound** (`cores // 4`) beside the memory bound: a host with much memory and few cores
  would otherwise get as many runs as memory allows (ten on the 62 GB host), and the specs that
  measure time were the risk §4 could not rule out. Three runs on 12 cores took the load average
  to 12 and failed nothing (§5).
- **Young slots count twice in the available-memory check.** `MemAvailable` doesn't show yet what
  a run that started a minute ago will take, so three runs starting together on a host with 14 GB
  available would all pass a plain "5 GB available" check.
- **With one slot nothing about memory is checked,** not even available memory: behaviour on a
  small host is exactly the old one. With several slots the available-memory check also applies to
  a run that would be alone on the host, as §4.7's "check free RAM before a heavy run" asks.
- **Any abandoned slot stops every run,** not only the runs that would need that slot: the killed
  run's JVM and container may still hold memory, and today one abandoned lock also stops
  everything until a person looks.
- **`--exclusive`** was added, since §4 found runs that must not share (benchmarks, runs that
  write a shared store). It is the caller's to pass: the script doesn't read the command.
- **A run that is alone restamps its owner file** (`started=`) while it waits with slot 0 for the
  others, and when it starts: otherwise a long wait would make its slot read as stale.
- **Each held slot counts its own memory** (`run_gb=`, 2026-12-10): with one figure for all, a
  fixture server's 8 GB counted only at its own admission, and the runs after it counted it as 5.
- **Memory is checked again after the claim** (2026-12-10, from the review): the check and the
  `mkdir` aren't one step, so two runs claiming at once could both pass against a budget that fits
  only one. After its `mkdir` a run looks at every other slot again, so of two such runs the later
  one sees the earlier; a slot without its owner file yet counts as unknown, not as 5 GB. No
  admission lock: it would be one more directory to be left behind by a killed run.
- **A stop file beside the signals** (2026-12-10): on Windows a script that started
  `agent-check.py` detached has no signal to send it that runs its cleanup (a terminate is
  `TerminateProcess`, and Ctrl+Break reaches only a process of the same console), so a deadline or
  an interrupt of `fixture-server.mjs` or `ui-shots.py` would leave the slot as `LOCK OWNER GONE`.
  A file is the one way that works on every platform and can be tested on Linux.

## 3. Scripts without slots, and the migration

Each worktree runs its own copy of `scripts/agent-check.py`. A copy from before this change knows
slot 0 only:

- While its run holds slot 0, a new copy admits nobody (no `slots=` line): the old run is alone
  from then on.
- It waits for a slot 0 that a new copy holds, since the owner file has the fields it reads.
- **The gap:** it doesn't look at the numbered slots. If new runs hold slots 1 or 2 and slot 0 is
  free, an old copy takes slot 0 and runs beside them. The number of runs still doesn't pass the
  slot count, but the old run checks no memory and may be a run that should be alone. New runs
  take the lowest free slot, so slot 0 is usually held while any run is going; the gap opens when
  the run in slot 0 ends before the others.

Migration (decision 7, §6): the gap is accepted. Open worktrees merge `origin/master` before
their next run; `AGENT_CHECK_SLOTS=1` on a host is the way back to one run at a time there, for
every copy. Both orders were tried with the two copies on a temporary lock directory, the gap
included. Workflow §4.2's paragraph on copies without slots leaves the practices doc once no such
worktree is left.

`CLAUDE.md` states the rule in two places ("Rules that are never broken" and "Running checks as
an agent") and gives the full suite's command line. Its text is the maintainer's decision: the
slots and the runs that are alone (2026-12-04), and the full suite without `--exclusive`
(2026-12-10), in this PR.

## 4. What else two runs from different worktrees share

Line numbers are of this branch's base.

| Resource | Verdict | Evidence |
|---|---|---|
| The test database (Testcontainers) | safe: one MariaDB container per test JVM, on a port Docker picks; Ryuk removes a killed run's | `test/db/scalikejdbc/SharedTestDb.scala:116`, `:136` (`container.jdbcUrl`); `docs/testing/practices.md:257` |
| The test config's fixed database URL (`localhost:3310`) | safe: a default that the specs' apps override with the container's URL; nothing listens on it | `test/resources/application.conf:48`; `test/db/scalikejdbc/SharedTestDb.scala:136` |
| The test database's memory | counted in the 5 GB: 1 GB tmpfs cap, 128M buffer pool, about 350 MB in use | `test/db/scalikejdbc/SharedTestDb.scala:71`, `:59`–`:68` |
| `QueryPlanSpec`'s own MariaDB | safe: a second container of the same run, only with `-Dwlxjury.query-plans=true` | `test/plans/PlanDb.scala:67`; `build.sbt:413` |
| Play test servers | safe, with a small race: the port is found free, closed, then bound, so two runs can in theory pick the same one | `test/security/SecurityHeadersSpec.scala:289`; `test/gatling/setup/GatlingTestFixture.scala:268` |
| The fixture server (`UiShotsServer`, browser tests, `ui-shots.py`) | safe across worktrees: a free port, and its state file under the worktree's `target/`; heavy, with a larger database than a test run's and Playwright beside it: an ordinary slot counted as 8 GB (`--run-gb 8`), beside other fixture servers and sbt runs (decisions 4 and 6, revised 2026-12-10). Two at once beside targeted sbt runs (all three slots held): no failure (§5) | `test/gatling/setup/GatlingTestFixture.scala:73`; `test/gatling/setup/UiShotsServer.scala:40`; `browser-test/lib/server.js:9` |
| Gatling, fixture mode | no shared port or file (a free port; the dump cache under the worktree's `data/cache`), but **alone**: a load test's numbers | `test/gatling/setup/GatlingDbCache.scala:23`; `docs/performance/practices.md:115` |
| Gatling, external target | **unsafe** together: one target at fixed ports | `test/resources/gatling-perf.conf:100`, `:102` |
| Benchmarks, JMH, the stress harness | **alone**: "no tests while a benchmark runs" | `docs/performance/practices.md:114`–`:115` |
| scalawiki's `publishLocal` | **unsafe** beside any run: it rewrites the jars in `~/.ivy2/local` that every wlxjury sbt run resolves and loads | `build.sbt:287`–`:289`; `project/plugins.sbt:4`; `DEV.md:25` |
| `sbt Docker/publishLocal` and the compose smoke test | **unsafe** two at once: one image tag (`wlxjury:local`), one compose project and port | `build.sbt:196`; `scripts/docker/smoke-test.sh:11`, `:19` |
| `npm ci` in `jsTest` | safe: it runs in the worktree's own `javascript-test/`, as long as `node_modules` is never linked between worktrees (§4.1). npm's download cache in the home folder is shared: not verified | `build.sbt:35`, `:42`; `docs/workflow/practices.md` §4.1 |
| sbt's own stores (the boot folder, the Ivy and Coursier caches, the compiler bridge) | not verified here: sbt and Coursier lock them, and two sbt runs at once are ordinary use | `project/build.properties` (sbt 1.9.6) |
| Build output, logs, coverage | safe: under each worktree's `target/` | `scripts/agent-check.py` (`target/checks`); `build.sbt:11` |
| The live specs (`-Dintegration=true`, `-Ddocker.tests=true`) | **alone**: twice the anonymous requests from one address; and one fixed directory | `docs/testing/practices.md:193`–`:196`; `test/services/LocalImageCacheServiceDockerSpec.scala:38` |
| `sbt run` (the dev server) | **unsafe** two at once: port 9000; not a check, and not under the lock by this change | `DEV.md:41` |
| The heavy-run slot (`.heavy-run.lock`) | as found it covered every sbt run, so two builders' runs went one at a time whatever the lock admitted; from decision 4 (2026-12-04) it covered the fixture server, Playwright and `ui-shots.py` only; gone since 2026-12-10 (decisions 4 and 6): the lock's memory check covers them | `docs/workflow/practices.md` §4.7 |
| `npx playwright install` | **one at a time** on a host: it writes the browser cache in the home folder that every worktree's Playwright reads; the one rule left of the heavy-run slot | `docs/workflow/practices.md` §4.7; `docs/testing/practices.md` §10.6 |
| Cores | one run uses several (sbt, the forked test JVM, MariaDB, Jest's workers, Playwright's 3); hence one slot for every 4 cores. Three runs on 12 cores: a load average of 12 at the peak, full suites 25 % slower, no failure (§5) | `build.sbt:398`, `:430`; `javascript-test/package.json:5`; `browser-test/playwright.config.js:23` |
| Specs that measure time | no failure in the full suites run beside one or two others (§5): a bound of the wait plus 2 s, sleeps of 500 ms before an assertion; Playwright's 10 s expectations beside full suites were not counted apart | `test/db/scalikejdbc/VotePauseLockSpec.scala:232`; `test/controllers/RetireAccountSpec.scala:486`; `browser-test/playwright.config.js:18`–`:19` |
| Time limits of a run | 1800 s holds for the full suite: 19:00 at most beside two others (§5); 1200 s for targeted specs | `docs/testing/practices.md:270`–`:272`; `test/db/TestDocker.scala:17`, `:22` |

What the design does with the unsafe rows: the runs marked **alone** or **unsafe** pass
`--exclusive` (workflow §4.2 lists them); the script cannot tell them from the command, so this
is a rule for the caller, as taking the lock at all is.

## 5. The defaults, and the measurements

**The measurements (2026-12-10, the 62 GB, 12-core host).** All builders' sbt runs went through
this branch's script with three slots (`--slots 3`), and the fixture server through `--run-gb 8`
in an ordinary slot. Full suites (sbt's "Total time"; about 5,340 Scala examples, 219 of the flow
module, about 770 Jest tests):

| Run | Beside | Time |
|---|---|---|
| Baseline, 2026-12-08/09, seven runs | alone | 14:30, 14:31, 14:59, 15:08, 15:13, 15:37, 15:57 |
| 2026-12-10 02:21–02:38 | 1 run | 16:39 |
| 2026-12-10 02:39–02:57 | 1 run | 17:10 |
| 2026-12-10, one builder's suite | 1–2 runs | 17:57 |
| 2026-12-10 03:05–03:25 | 2 runs (all three slots held at its start) | 18:53 |
| 2026-12-10 03:17–03:36 | 2 runs | 19:00 |
| 2026-12-10, another builder's suite | 1–2 runs | 15:56 |

No failure was caused by running side by side. Against the median alone (15:08), a suite beside
one run took 10–19 % longer and beside two 25–26 %: three suites at once end in about 19 minutes,
one after another in about 45.

Memory and load were logged every 30 s from 02:20:57 to 04:52:02 (303 samples; used is the total
less `MemAvailable`, of 62.7 GB):

| Slots held | Samples | Used, mean | Used, peak | Available, lowest | Load (1 min), peak |
|---|---|---|---|---|---|
| 0 | 53 | 6.5 GB | 6.7 GB | 56.1 GB | 4.5 |
| 1 | 86 | 10.0 GB | 12.8 GB | 49.9 GB | 6.5 |
| 2 | 88 | 11.1 GB | 14.3 GB | 48.4 GB | 10.1 |
| 3 | 76 | 14.7 GB | **18.9 GB** (03:30:29) | **43.8 GB** (03:30:29) | 12.0 |

The peak, three slots held, is about 12 GB above the host idle: about 4 GB a run, inside the 5 GB
figure. Five builders' work, each with its own full suite, went from brief to reviewed PR in about
four hours, and no run waited for the lock longer than another run's own slot.

**Fixture servers side by side (2026-12-10, 05:07–05:15).** Two fixture servers, each in an
ordinary slot counted as 8 GB, and a Playwright run against one of them (`health.spec.js` on
Chromium, 9 tests passed) went side by side beside targeted sbt runs (`testOnly`, among them
`security.*`; all three slots held): no failure. No full suite ran in that window. The one whose
start was timed served after 364 s. In that window the host used 20.1 GB at the peak
(05:14:33), kept 42.7 GB available at the lowest (05:14:33), and the load average peaked at
14.4 (05:10:03). That is one Playwright run of one spec beside targeted runs, not two full
Playwright runs beside full suites (§7).

**The defaults.**

- **No fixed cap** (decision 1, revised 2026-12-10): one slot for every 4 cores, as many as memory
  allows with the reserve, at least 1. On the measured host that is 3, the cores' bound.
- **5 GB a run.** §4.7's figure for a run with a fresh worktree's first test compile: sbt at
  `-Xmx3g` is a process of 3.5–4 GB, plus the 768m test JVM and MariaDB; the measured peak was
  about 4 GB a run.
- **8 GB a fixture server** (`--run-gb 8`, decision 6, revised 2026-12-10): its database is the
  Gatling fixture's (a 512M buffer pool and more data than a test run's), and Playwright runs
  beside it. An estimate: not measured on its own.
- **8 GB kept free** for the desktop, the IDE, a browser, a dev server and Docker. With three
  slots held the host still had 43.8 GB available.
- **10 minutes** during which a held slot counts as not yet using its memory: a cold test compile
  takes 3–8 minutes (testing §8.1a).

## 6. Decisions

Each was an open question of the draft, decided by the maintainer on 2026-12-04 as the reviewing
session recommended; decisions 1, 3 and 6 were revised on 2026-12-10 from the measurements of §5.

1. **No fixed cap** (the maintainer, 2026-12-10): one slot for every 4 cores, as many as memory
   allows with the reserve, at least 1 (`default_slots`, `CORES_PER_RUN`); `--slots` and
   `AGENT_CHECK_SLOTS` still set the number. On the measured host that is 3. *Before:* a cap of 2
   (2026-12-04), until two runs side by side were measured.
2. **The memory figures stay:** 5 GB a run, 8 GB reserve (the maintainer, 2026-12-04); §5's peak
   of about 4 GB a run bears them out.
3. **The full suite shares the lock** like any other run (the maintainer, 2026-12-10): beside two
   others it took 19 minutes and failed nothing (§5). What still runs alone (`--exclusive`):
   benchmarks and load tests, runs that write what other worktrees read (scalawiki's
   `publishLocal`, `Docker/publishLocal`), the live specs, and a lock taken by hand. *Before:* the
   full suite alone (2026-12-04), until measured.
4. **No run takes the heavy-run slot** of workflow §4.7; the slot is gone from the practices
   (2026-12-10). An sbt or test run under the sbt lock stopped taking it on 2026-12-04 (the
   maintainer): the lock's slots and its memory check do that job. The fixture server and the
   Playwright runs against it, and `scripts/ui-shots.py`, kept it until 2026-12-10, one at a
   time across worktrees; with decision 6 they are in the lock's memory check (8 GB a server),
   and two fixture servers and a Playwright run beside targeted sbt runs (all three slots held)
   failed nothing (§5), so the
   coordinator dropped it for them too, within the maintainer's "your call" on decision 6. No code
   ever took it: it was a rule for agents, written by hand. One rule of it stays: no two `npx
   playwright install` at once on a host (the shared browser cache). *Before:* the heavy-run slot
   for the fixture server, Playwright and `ui-shots.py`, one at a time (2026-12-04). A note from
   applying it:
   - A run that is alone (one slot, `--exclusive`, macOS, Windows, a lock taken by hand) gets no
     memory check from the script. What covers it is the lock held alone, which keeps every other
     sbt run and the fixture server out, and §4.7's free-RAM check by hand, which stays.
5. **`--lock` shares by default;** the runs workflow §4.2 lists pass `--exclusive` (the
   maintainer, 2026-12-04).
6. **The fixture server takes an ordinary slot** through `agent-check.py --lock`, counted as a run
   of 8 GB (`--run-gb 8`), not the whole lock (the maintainer, 2026-12-10). Reason: with five
   builders at once, a fixture server waiting alone first stops every new run and then waits for
   the runs going (a full suite: about 16 minutes), so each browser-test pass held every builder.
   Its port is free-picked and its state is under its own worktree's `target/` (§4), and memory is
   counted for it, at 8 GB in every later run's admission too (`run_gb=` in its owner file). Every
   way it starts takes the slot: `browser-test/fixture-server.mjs start` (outside CI, `CI` unset or
   `0`, `false`, `no`, `off`; a CI job is alone on its runner), `scripts/ui-shots.py shoot
   --start-server`, and the commands by hand of testing §10.6 and performance §1.7; each holds the
   slot until the server stops, with a limit of 2 h (`--timeout 7200`, `FIXTURE_TIMEOUT`) for a
   server left running, whose slot reads as stale only after 2 h 5 min. The two scripts name the
   slot's owner (`AGENT_CHECK_OWNER`, else `fixture-server@<folder>` or
   `ui-shots-fixture@<folder>`) and stop `agent-check.py` through its stop file (§1): on a start's
   deadline, on Ctrl+C or SIGTERM before the server is ready (`fixture-server.mjs` also sends
   SIGTERM on POSIX), and `fixture-server.mjs stop` for a start cut short (a live `server.pid`, no
   `server.json`). `stop` signals that pid only when Linux's `/proc` shows this checkout's
   `agent-check.py` with this checkout's `--stop-file` (on CI: sbt running `UiShotsServer` in
   this checkout's folder); where `/proc` can't be read it writes the stop file only, and any
   other process is left alone (a reused pid may be another worktree's run). It removes a stale `server.json` whose process is gone and whose URL doesn't
   answer. With no Python, `start` says so and names `PYTHON`. It needs no other slot (decision 4,
   2026-12-10). *Before:* the lock taken by hand, alone (2026-12-04): while the server was up no
   sbt run was admitted.
7. **The gap of §3 is accepted** (the maintainer, 2026-12-04): open worktrees merge master, and
   `AGENT_CHECK_SLOTS=1` is the way back to one run at a time on a host.

## 7. Not verified

- The script on Windows and macOS: its tests ran on Linux only (CI runs them on Linux too); the
  new code uses `mkdir`, `os.listdir` and `os.replace`, with no call that is new to either. There
  one slot is the default, so nothing runs side by side unless `AGENT_CHECK_SLOTS` says so.
  `fixture-server.mjs` on Windows without the sbt launcher runs `sbt.bat` through the script: not
  tried.
- **Two full Playwright runs beside full suites** (the open measurement): two fixture servers
  and one Playwright run of one spec beside targeted sbt runs were measured (§5), not two runs of the
  whole Playwright suite, three engines each, beside one or two full suites. The 8 GB of a
  fixture server is an estimate, not measured on its own. To be recorded in §5 when such runs
  happen.
- The stop file and Ctrl+Break on Windows: the stop file was tried on Linux only (unit tests, and
  `fixture-server.mjs` and `ui-shots.py` against a fake sbt with the POSIX signal left out, and
  `stop` with `/proc` made unreadable, as on macOS and Windows), and
  Ctrl+Break not at all. If it fails there, a deadline or an interrupt of either script leaves
  the slot as `LOCK OWNER GONE` (`agent-check.py` exits 75 for the next run): the person checks
  that the owner's `pid=` is gone and removes the slot (workflow §4.6).
- sbt's and npm's shared caches (§4): the runs of §5 used them side by side without an error; not
  examined further.
