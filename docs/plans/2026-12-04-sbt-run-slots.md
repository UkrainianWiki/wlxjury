# sbt run slots: several sbt and test runs at once when memory allows

Status: drafted, not decided. The script, its tests and the practices text are on the branch
`feature/sbt-run-slots`; the open questions are §6, what was not verified is §7. Date: 2026-12-04.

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
- **How many.** `default_slots`: `min(3, cores // 4, floor((MemTotal − 8 GB) / 5 GB))`, at least
  1. `--slots` or `AGENT_CHECK_SLOTS` sets the number; `--run-gb` or `AGENT_CHECK_RUN_GB` and
  `--reserve-gb` or `AGENT_CHECK_RESERVE_GB` change the two memory figures. On the 62 GB, 12-core
  host that is 3; on a 16 GB host it is 1.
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
  would otherwise get three runs, and the specs that measure time are the risk §4 could not rule
  out.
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

Migration: merge `origin/master` into each worktree in use before its next run; until then, set
`AGENT_CHECK_SLOTS=1` on the host, which is the old behaviour for every copy. Both orders were
tried with the two copies on a temporary lock directory, the gap included. Workflow §4.2's
paragraph on copies without slots leaves the practices doc once no such worktree is left.

`CLAUDE.md` states the old rule in two places ("Rules that are never broken" and "Running checks
as an agent") and gives the full suite's command line. It is not changed on this branch: an agent
doesn't change it without the maintainer's word. Its text follows the decisions of §6.

## 4. What else two runs from different worktrees share

Line numbers are of this branch's base.

| Resource | Verdict | Evidence |
|---|---|---|
| The test database (Testcontainers) | safe: one MariaDB container per test JVM, on a port Docker picks; Ryuk removes a killed run's | `test/db/scalikejdbc/SharedTestDb.scala:116`, `:136` (`container.jdbcUrl`); `docs/testing/practices.md:257` |
| The test config's fixed database URL (`localhost:3310`) | safe: a default that the specs' apps override with the container's URL; nothing listens on it | `test/resources/application.conf:48`; `test/db/scalikejdbc/SharedTestDb.scala:136` |
| The test database's memory | counted in the 5 GB: 1 GB tmpfs cap, 128M buffer pool, about 350 MB in use | `test/db/scalikejdbc/SharedTestDb.scala:71`, `:59`–`:68` |
| `QueryPlanSpec`'s own MariaDB | safe: a second container of the same run, only with `-Dwlxjury.query-plans=true` | `test/plans/PlanDb.scala:67`; `build.sbt:413` |
| Play test servers | safe, with a small race: the port is found free, closed, then bound, so two runs can in theory pick the same one | `test/security/SecurityHeadersSpec.scala:289`; `test/gatling/setup/GatlingTestFixture.scala:268` |
| The fixture server (`UiShotsServer`, browser tests, `ui-shots.py`) | safe across worktrees: a free port, and its state file under the worktree's `target/`; heavy, and under the heavy-run slot | `test/gatling/setup/GatlingTestFixture.scala:73`; `test/gatling/setup/UiShotsServer.scala:40`; `browser-test/lib/server.js:9` |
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
| The heavy-run slot (`.heavy-run.lock`) | unchanged, and it limits the gain: it covers sbt runs, so two builders' runs still go one at a time | `docs/workflow/practices.md` §4.7 |
| Cores | not verified: one run uses several (sbt, the forked test JVM, MariaDB, Jest's workers, Playwright's 3); hence one slot for every 4 cores | `build.sbt:398`, `:430`; `javascript-test/package.json:5`; `browser-test/playwright.config.js:23` |
| Specs that measure time | not verified: a bound of the wait plus 2 s, sleeps of 500 ms before an assertion, Playwright's 10 s expectations | `test/db/scalikejdbc/VotePauseLockSpec.scala:232`; `test/controllers/RetireAccountSpec.scala:486`; `browser-test/playwright.config.js:18`–`:19` |
| Time limits of a run | not verified: 1200 s and 1800 s were set for a run that is alone | `docs/testing/practices.md:270`–`:272`; `test/db/TestDocker.scala:17`, `:22` |

What the design does with the unsafe rows: the runs marked **alone** or **unsafe** pass
`--exclusive` (workflow §4.2 lists them); the script cannot tell them from the command, so this
is a rule for the caller, as taking the lock at all is.

## 5. The defaults, and why

- **3 slots at most.** On the 62 GB host memory alone would allow ten. Three keeps each run about
  4 cores of 12, and nothing has shown yet that the specs that measure time pass beside other
  runs.
- **5 GB a run.** §4.7's figure for a run with a fresh worktree's first test compile: sbt at
  `-Xmx3g` is a process of 3.5–4 GB, plus the 768m test JVM and MariaDB.
- **8 GB kept free** for the desktop, the IDE, a browser, a dev server and Docker. A guess.
- **10 minutes** during which a held slot counts as not yet using its memory: a cold test compile
  takes 3–8 minutes (testing §8.1a).

## 6. For the maintainer to decide

1. The cap (3) and the cores rule (one slot for every 4 cores).
2. The reservation (5 GB) and the reserve (8 GB).
3. Whether the full suite runs alone (drafted: yes, `--exclusive`), or shares like any run.
4. Whether sbt runs leave the heavy-run slot of §4.7. While they are under it, two builders still
   run one at a time, and the slots only admit other runs beside a builder's.
5. Whether a run that shares should be the default of `--lock` (drafted: yes, and the runs that
   must be alone pass `--exclusive`), or the other way round: `--lock` alone as before and a flag
   for runs that may share. The second forgets safely; the first needs no change to the commands
   in use.
6. Whether the fixture server (a lock taken by hand, so alone) should get a way to hold a slot
   that shares: while it is up, no sbt run is admitted, as before this change.
7. The transition of §3: `AGENT_CHECK_SLOTS=1` on the host until the open worktrees have merged
   master, or accept the gap.

## 7. Not verified

- Two sbt test runs side by side: memory in use, the specs that measure time, the time limits.
  A first check would be the full suite in two worktrees at once, twice, before the cap is raised
  above 1 for everyone.
- sbt's and npm's shared caches under two runs at once (§4).
- The script on Windows and macOS: its tests ran on Linux only (CI runs them on Linux too); the
  new code uses `mkdir`, `os.listdir` and `os.replace`, with no call that is new to either.
- Whether 5 GB holds for a run with a warm compile and the Gatling fixture's larger database
  (512M buffer pool).
