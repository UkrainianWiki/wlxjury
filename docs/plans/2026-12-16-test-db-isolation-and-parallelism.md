# The test database: isolation and parallelism (2026-12-16)

**State:** recorded at the maintainer's request (2026-12-16); §4's questions decided as recommended
(2026-12-16): `run-levers` at §3's point, and the rolled-back tests through the application's runner
(`tests-tx-runner`), since the explicit sessions plan starts now; `shared-test-connection` is not built. Each item names where it fits in the current work (§3). Sources: the test-cost plan's §12
([2026-11-30-test-framework-evaluation.md](2026-11-30-test-framework-evaluation.md), "Parallel forks"
and "Where the run's time goes"), testing practices §2.

## 1. Why the suite isn't isolated by rolled-back transactions

The rolled-back design exists: `AutoRollbackDb` (specs2) and `dbTest` (`AutoRollbackMunitDb`), used
by 164 examples in 22 files, the DAO specs that thread their session. It never covered the rest,
and it never ran examples in parallel:

- **The application works on its own connections.** `autoSession` (415 defaulted parameters) and
  `DB.localTx` borrow from the pool, commit their own work and don't see the test's uncommitted
  rows: a controller spec in a rolled-back transaction can't find the account it just created.
  So everything through a service or the app truncates instead (testing §2.1).
- **The rolled-back examples truncate too.** Since `81ee2112` (2026-10-05) `AutoRollbackDb.db()`
  empties the database before it opens the transaction: specs that commit left rows behind that
  collided with the rolled-back examples' inserts. The rolled-back examples pay the truncation and
  keep only the rollback's isolation.
- **Examples in parallel in one database would block each other.** The fixtures use fixed ids and
  keys (contest 10, `admin@example.com`): two open transactions inserting contest 10 wait on each
  other's key lock until one ends, or deadlock (the test server's 10 s lock wait). A `TRUNCATE`
  waits for every open transaction on its table. Parallel examples would need generated ids and
  keys throughout the fixtures.

The parallelism the suite has is by process: N forks, each with its own MariaDB (§12 "Parallel
forks"), 971 s to 401 s at 3.

## 2. The items

| Label | What | Gain (estimate) | Limits |
|---|---|---|---|
| `rollback-skip-clean` | `AutoRollbackDb` and `dbTest` truncate only tables the dirty-table guard marks, usually none | a part of the 164 examples' truncations | none new: a committed write from the example's own setup must still mark its table |
| `run-levers` | One measuring run of four levers, each alone on the same base: (a) the tests connect to the container's own address, or Docker runs without its userland proxy, instead of the mapped port; (b) the `SET autocommit` round trips (one per transaction's start and end: 195,003 statements, about 14 s of wall): find whether the driver or the pool sends them when the state is unchanged, and the setting that skips those; (c) AppCDS for the test JVMs, and C1 only (`-XX:TieredStopAtLevel=1`); (d) 4, 5 and 6 forks on 12 cores | (a) part of the ≈ 140 s of round trips at one fork; (b) ≈ 14 s; (c) unknown, a guess of 30–50 s (class loading 55 s, compiler threads 160 s of CPU); (d) the most: the run is serial per fork (about 1.7 of 12 cores busy) | (b) is a driver or pool setting that production would share: measured in tests, adopted only with its own review; (d) costs about 2 GB a fork (§12's memory figures; the memory investigation in flight may lower it). **Measured 2026-12-17** (the test-cost plan's §12, "Run levers (2026-12-17)"): (d) 5 forks about −50 s of a quiet 3-fork run's 307 s, 4 forks −15 s, 6 forks no more than 5; (a) about −25 s at 3 forks; (c) none (a library archive; C1 alone as #425 rejected it); (b) no setting skips them, they are real state changes. **Decided 2026-12-17 (the maintainer), as recommended:** (d) and (a) become their own PRs (`alone-five`: 5 forks for a full run alone on the lock with `--run-gb 10` on 12+ cores, shared runs and CI at 3; done 2026-12-17 in #448, 5 kept against 6 measured again; `db-direct`: the container's address on Linux, with a probe, the mapped port as fallback and an off switch); (c) and (b) not taken, (b) a note for the explicit sessions plan's runner. **`db-direct` done 2026-12-17 in #449:** measured again on its base, about −31 s (−10 %) of a 3-fork full run (270 s against 301 s at a quiet host) and `docker-proxy`'s 91–95 CPU s; CI's runners take the direct path (the test-cost plan's §12, "Run levers (2026-12-17)", (a)) |
| `shared-test-connection` | A test-only pool that hands every caller one connection per example, its commits and rollbacks turned into savepoints, the example's transaction rolled back at the end (as Rails' and Django's transactional tests) | what truncation costs after targeted truncation: likely tens of seconds at one fork | fakes `commit`, `getAutoCommit` and `setTransactionIsolation` (MariaDB refuses that inside a transaction); one connection makes every `FOR UPDATE` and `LOCK IN SHARE MODE` pass at once and never retries a deadlock, so the lock, stress and concurrency specs and those checking a commit's visibility opt out; the id-keyed caches (`CountryFilesCache`, `RegionCountCache`, `RoundImageCounts`) are still reset; not parallel (§1) |
| `tests-tx-runner` | The same through the application's own transaction runner, once the app takes its sessions from it ([explicit sessions plan](2026-12-16-explicit-db-sessions.md), §5). **2026-12-20 (the maintainer):** the goal is parallel examples inside a fork, committed and isolated by contest and round with the ids the database assigns; §1's generated ids are now the main piece, and the rollback runner is optional, only if committed parallel runs still collide (the explicit sessions plan, §6 `runner-goal`, §7) | as `shared-test-connection` | as above, minus the faked connection; needs that plan's writer and reader steps |
| `schema-per-fork` | The forks' databases as schemas of one MariaDB container | about 0.5 GB a fork, no time (§12) | §12 rejected it for now: lock specs count the server's lock waits (`LockWaits`, `HandlerLocksSpec`), six migration specs use fixed scratch database names, and sbt would have to own the shared container's life |

## 3. Where they fit

1. **`rollback-skip-clean`: now,** inside the targeted-truncation PR in flight (asked of its builder
   2026-12-16), or right after it if it doesn't fit there. **Done there without a change of its
   own** (2026-12-16): the rolled-back examples call the same cleanup, which counts the rows of
   every table and deletes only from those with rows, so after an example that committed nothing
   it is one statement. It finds dirty tables by their committed rows, not by marks, so a committed
   write from the example's setup (a DAO's default `autoSession`) is cleaned and checked by the
   guard (testing §2.1a).
2. **`run-levers`: after the test-harness PRs in flight merge** (targeted truncation, the pool
   registration, the fixture hash, `no-fixed-waits`, the shared fixtures) and after the memory
   investigation reports, so that it measures the base those leave and knows a fork's memory.
   One builder, `--lock --exclusive` (a measurement run alone, workflow §4.2), trial flags only,
   results as a subsection of the test-cost plan's §12. It comes before §8 step 3's sbt 1.13.x
   and shared remote cache, which change the build rather than the run. (d)'s outcome sets the
   default fork count; (b) and (a), if they pay, become their own PRs.
   **Measured (2026-12-17)** in the test-cost plan's §12, "Run levers (2026-12-17)", with
   questions for the maintainer: `fork-cap` (5 forks for a run alone on the lock), `db-direct` (the
   container's own address on Linux), `appcds-drop` and `autocommit-production`.
   **Decided 2026-12-17 (the maintainer), as recommended:** `alone-five` and `db-direct` become
   their own PRs, after the repository-wide scalafmt reformat (`alone-five` done 2026-12-17 in
   #448); `appcds-drop` yes;
   `autocommit-production` a note in the explicit sessions plan, §3 item 1. `db-direct` done
   2026-12-17 in #449 (−31 s of a 3-fork full run; testing §2.2a).
3. **`shared-test-connection` or `tests-tx-runner`: decided together, after `run-levers`.** If the
   explicit sessions plan is taken and its writer steps are near, skip the faked connection and
   wait for the runner. If not, and truncation still costs more than about 30 s at one fork after
   targeted truncation, spike `shared-test-connection` on the `DbSpec` specs (one thread, no app),
   then the app specs.
4. **`schema-per-fork`: only if memory per fork limits the fork count** after the memory
   investigation and `run-levers` (d), with §12's blockers fixed first.

## 4. Questions for the maintainer

- **run-levers-now:** run `run-levers` at §3's point, or earlier on today's base? Recommended: at
  §3's point; on today's base half the levers would be measured against costs about to go. **Decided (the maintainer, 2026-12-16): as recommended**.
- **rollback-route:** `tests-tx-runner` (with the explicit sessions plan) or `shared-test-connection`
  (tests only)? Recommended: decide with the explicit sessions plan's `timing`; the runner if its
  writer steps start within the test-cost work. **Decided (the maintainer, 2026-12-16): as recommended**: the runner.
