# sbt run slots: several sbt and test runs at once when memory allows

Status: **decided (the maintainer, 2026-12-04): §6**, with defaults that are provisional. The cap,
the two memory figures and whether the full suite runs alone are set again from measurements when
the [test build cost plan](2026-11-30-test-framework-evaluation.md) is implemented (its §6 H: two
runs side by side). The script, its tests and the practices text are in PR #319 (branch
`feature/sbt-run-slots`); what was not verified is §7. Date: 2026-12-04.

**Goal.** Until now exactly one sbt or test JVM ran at a time across all worktrees
([workflow practices](../workflow/practices.md) §4.2, `scripts/agent-check.py --lock`). The rule
came from memory: the test compile needs about 3 GB of heap, and two runs didn't fit the laptop of
the time and its Docker VM. A host with 62 GB and 12 cores takes several runs of about 5 GB. This
change admits several runs when memory allows, and keeps one run at a time on a small host.

No sbt and no JVM was run for this plan: the findings of §4 come from reading the build, the
tests and the docs.

## 1. The design as built

- **Slots.** Slot 0 is the lock directory `.sbt-jvm.lock` itself, slot N the directory
  `.sbt-jvm.lock.N` beside it. A slot is taken with `mkdir` and holds one `owner` file with the
  fields the lock had; a run that shares the lock adds a `slots=` line.
- **How many.** `default_slots`: `min(2, cores // 4, floor((MemTotal − 8 GB) / 5 GB))`, at least
  1. `--slots` or `AGENT_CHECK_SLOTS` sets the number; `--run-gb` or `AGENT_CHECK_RUN_GB` and
  `--reserve-gb` or `AGENT_CHECK_RESERVE_GB` change the two memory figures. On the 62 GB, 12-core
  host that is 2; on a 16 GB host it is 1.
- **Memory** is read from Linux's `/proc/meminfo`. On macOS and Windows it is unknown: 1 slot,
  unless `AGENT_CHECK_SLOTS` says more, and then only the slots count. The reason is not only the
  missing file: the test database runs in Docker's VM there, whose memory limit the host's figures
  don't show.
- **Admission** of a run that shares the lock (`memory_refusal`): a slot is free; the held slots
  and this run, at 5 GB each, fit the total less the reserve; and `MemAvailable` has 5 GB for this
  run and 5 GB more for every held slot younger than 10 minutes. The lowest free slot is taken.
- **One slot is the old lock.** A run with one slot takes slot 0 with no `slots=` line, never
  reads memory, and writes the same owner file as before. `--exclusive` is one slot on any host.
- **Alone.** A slot 0 without a `slots=` line admits nobody else, whoever wrote it: a run with
  one slot, a lock taken by hand, or a copy of the script without slots. A run that is alone
  takes slot 0 first and then waits for the numbered slots to empty; a run that shares takes its
  slot first and then looks at slot 0 again, and gives its slot back if slot 0 is now held alone.
  One of the two always sees the other.
- **Abandoned slots.** `LOCK OWNER GONE` and `STALE LOCK` are judged for every slot that exists,
  each one is printed, the run exits 75, and nothing is removed. No run is admitted while any slot
  is in that state, also when another slot is free.

## 2. Where it differs from the first sketch, and why

- **A cores bound** (`cores // 4`) beside the memory bound: a host with much memory and few cores
  would otherwise get as many runs as the cap, and the specs that measure time are the risk §4
  could not rule out.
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
an agent") and gives the full suite's command line. An agent doesn't change it: the reviewer of
PR #319 applies that text.

## 4. What else two runs from different worktrees share

Line numbers are of this branch's base.

| Resource | Verdict | Evidence |
|---|---|---|
| The test database (Testcontainers) | safe: one MariaDB container per test JVM, on a port Docker picks; Ryuk removes a killed run's | `test/db/scalikejdbc/SharedTestDb.scala:116`, `:136` (`container.jdbcUrl`); `docs/testing/practices.md:257` |
| The test config's fixed database URL (`localhost:3310`) | safe: a default that the specs' apps override with the container's URL; nothing listens on it | `test/resources/application.conf:48`; `test/db/scalikejdbc/SharedTestDb.scala:136` |
| The test database's memory | counted in the 5 GB: 1 GB tmpfs cap, 128M buffer pool, about 350 MB in use | `test/db/scalikejdbc/SharedTestDb.scala:71`, `:59`–`:68` |
| `QueryPlanSpec`'s own MariaDB | safe: a second container of the same run, only with `-Dwlxjury.query-plans=true` | `test/plans/PlanDb.scala:67`; `build.sbt:413` |
| Play test servers | safe, with a small race: the port is found free, closed, then bound, so two runs can in theory pick the same one | `test/security/SecurityHeadersSpec.scala:289`; `test/gatling/setup/GatlingTestFixture.scala:268` |
| The fixture server (`UiShotsServer`, browser tests, `ui-shots.py`) | safe across worktrees: a free port, and its state file under the worktree's `target/`; heavy, with a larger database than a test run's and Playwright beside it: **alone** under the sbt lock, and under the heavy-run slot (decisions 4 and 6) | `test/gatling/setup/GatlingTestFixture.scala:73`; `test/gatling/setup/UiShotsServer.scala:40`; `browser-test/lib/server.js:9` |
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
| The heavy-run slot (`.heavy-run.lock`) | as found it covered every sbt run, so two builders' runs went one at a time whatever the lock admitted; since decision 4 it covers the fixture server, Playwright and `ui-shots.py` only | `docs/workflow/practices.md` §4.7 |
| Cores | not verified: one run uses several (sbt, the forked test JVM, MariaDB, Jest's workers, Playwright's 3); hence one slot for every 4 cores, and the cap of 2 | `build.sbt:398`, `:430`; `javascript-test/package.json:5`; `browser-test/playwright.config.js:23` |
| Specs that measure time | not verified: a bound of the wait plus 2 s, sleeps of 500 ms before an assertion, Playwright's 10 s expectations | `test/db/scalikejdbc/VotePauseLockSpec.scala:232`; `test/controllers/RetireAccountSpec.scala:486`; `browser-test/playwright.config.js:18`–`:19` |
| Time limits of a run | not verified: 1200 s and 1800 s were set for a run that is alone | `docs/testing/practices.md:270`–`:272`; `test/db/TestDocker.scala:17`, `:22` |

What the design does with the unsafe rows: the runs marked **alone** or **unsafe** pass
`--exclusive` (workflow §4.2 lists them); the script cannot tell them from the command, so this
is a rule for the caller, as taking the lock at all is.

## 5. The defaults, and why

All four are provisional: they are set again from the test build cost plan's measurement of two
runs side by side.

- **2 slots at most.** On the 62 GB, 12-core host memory would allow ten and the cores three.
  Nothing has been measured with runs side by side (CPU contention, the specs that measure time,
  the run time limits), and the step from 2 to 3 gains little.
- **5 GB a run.** §4.7's figure for a run with a fresh worktree's first test compile: sbt at
  `-Xmx3g` is a process of 3.5–4 GB, plus the 768m test JVM and MariaDB.
- **8 GB kept free** for the desktop, the IDE, a browser, a dev server and Docker. A guess.
- **10 minutes** during which a held slot counts as not yet using its memory: a cold test compile
  takes 3–8 minutes (testing §8.1a).

## 6. Decisions

Each was an open question of the draft, decided as the reviewing session recommended.

1. **The cap is 2 slots** by default, with one slot for every 4 cores and at least 1 (the
   maintainer, 2026-12-04). Reason: §5.
2. **The memory figures stay:** 5 GB a run, 8 GB reserve (the maintainer, 2026-12-04).
3. **The full suite runs alone** (`--exclusive`), until measured (the maintainer, 2026-12-04).
4. **An sbt or test run under the sbt lock no longer takes the heavy-run slot** of workflow §4.7:
   the lock's slots and its memory check do that job. The heavy-run slot stays for the heavy work
   the lock doesn't admit by memory: the browser tests' fixture server and the Playwright runs
   against it, and `scripts/ui-shots.py` (the maintainer, 2026-12-04). Two notes from applying it:
   - A run that is alone (one slot, `--exclusive`, macOS, Windows, a lock taken by hand) gets no
     memory check from the script. What covers it is the lock held alone, which keeps every other
     sbt run and the fixture server out, and §4.7's free-RAM check by hand, which stays.
   - A fixture server started through `agent-check.py --lock` without `--exclusive` (as
     `ui-shots.py shoot --start-server` can be) would share the lock on a host with two slots,
     with a database larger than the 5 GB figure was taken for. Workflow §4.2 therefore lists the
     fixture server among the runs that are alone, however it is started, and it keeps the
     heavy-run slot.
5. **`--lock` shares by default;** the runs workflow §4.2 lists pass `--exclusive` (the
   maintainer, 2026-12-04).
6. **The fixture server keeps taking the lock by hand, alone** (the maintainer, 2026-12-04). While
   it is up no sbt run is admitted, as before this change.
7. **The gap of §3 is accepted** (the maintainer, 2026-12-04): open worktrees merge master, and
   `AGENT_CHECK_SLOTS=1` is the way back to one run at a time on a host.

The cap, the two memory figures and whether the full suite runs alone (decisions 1–3) are
redefined from measurements in the implementation of the
[test build cost plan](2026-11-30-test-framework-evaluation.md) (§6 H there).

## 7. Not verified

- Two sbt test runs side by side: memory in use, the specs that measure time, the time limits.
  It is part H of the test build cost plan's measurement protocol (§6 there), and its result sets
  the defaults of §5.
- sbt's and npm's shared caches under two runs at once (§4).
- The script on Windows and macOS: its tests ran on Linux only (CI runs them on Linux too); the
  new code uses `mkdir`, `os.listdir` and `os.replace`, with no call that is new to either.
- Whether 5 GB holds for a run with a warm compile and the Gatling fixture's larger database
  (512M buffer pool).
