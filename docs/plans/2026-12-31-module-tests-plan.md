# The specs by module (modularization, module-tests) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** approved by the maintainer (2026-12-31) with all five decisions as recommended.

**Goal:** The specs that need nothing of the root are in the module they test and compile against that module alone. A full run stays one run, as fast as today.

**Architecture:** `core/test/` and `services/test/` hold those specs, with the parts of the test harness they use. `services`' tests see `core`'s, the root's see both. The modules only compile their specs; the root runs them all, in the forks and with the balance it has today.

**Tech Stack:** sbt 1, Scala 2.13, specs2, munit, Testcontainers, ASM.

**Spec:** [M4's plan](2026-12-31-api-modules-plan.md), "The tests", and [2026-12-30-modularization.md](2026-12-30-modularization.md) §7.

## What a trial showed (2026-12-31)

In a throwaway worktree at `ba7a75de` the files were moved, the build was changed and the full suite ran.

- **203 of the 607 timed specs can move with no change to the harness** (307 of about 1,298 s): 25 to `core`, 178 to `services`. With the helpers they use that is 264 files, all moved unchanged.
- **That is fewer than M4's plan said (325).** It counted the classes a spec refers to. A spec that starts the application refers to little of the root but needs its routes and wiring at run time, so it stays. So do `security`, `deployment`, `plans`, `stress` and `gatling`, which read or start the whole repository.
- **One run by the root works.** It found all 643 specs, `flow`'s included, and ran as many examples as before, 7,054. It took 372 s; the last full run before the split took 368 s, both on a busy computer. The balance of the forks, the durations file and the serial group work as they are, once the root's list of specs has the modules' too.
- **A module's specs also run alone:** `core/test` (187 examples) in 15 s without Docker or the pages, and 189 examples of `services` in 40 s.
- **Five examples failed because guards read `test/` by path,** in `SpecMembersSpec`, `SpecBasesSpec`, `CoreModuleSpec` and `SessionDefaultsSpec` (2). Others read `test/` too and passed while seeing fewer files. That is the risk of this step, so the first pull request deals with it alone.
- **Two more examples failed by time,** on a computer with a load of about 40: `CommonsFileCheckSpec` (a window of 200 ms, known) and `ProvidersSpec` (its fake provider has 1 s to answer). `ProvidersSpec` passed when run again, from the root and from `services`. `CommonsFileCheckSpec` failed again under the same load, from the root; it was not run on the unmoved code beside it.
- The Gatling simulations and the benchmarks compile.

**What it does not bring:**

- A full run gets no faster.
- A change in `core` costs about the same in a warm sbt session. With a method added to a DAO, one of `core`'s specs ran in 21 s and compiling the rest took 10 s, since sbt compiles only what is affected with or without the split.
- Compiling all specs from nothing took longer: 513 s (50, 193 and 270 s) against 374 s, each measured once on a busy computer. The shared compile cache avoids most such compiles.

**What it does bring:** the compiler shows that a spec of `core` or `services` needs nothing above it. One module's specs can be compiled and run without the pages and the other 400 specs. And M5 gets a pattern for the pages' specs.

Not tried: coverage, the shared cache for the modules' specs, the browser fixture server, CI.

## Decisions (the maintainer, 2026-12-31: all as recommended)

1. **Do it now, before M5?** *Recommended: yes.* The gain is order rather than speed, and the price is moving 264 files. M5 would otherwise move the pages' specs with no pattern. The alternative is to leave all specs in the root for good and go on with M5.
2. **One run by the root** (`test`, `testOnly` and the durations as today; the modules compile their specs), or each module running its own? *Recommended: one run.* With a run for each module, the forks of each would have to be balanced apart, each with its own database container. A module's own `testOnly` still works.
   One thing changes: `testOnly` in the root no longer reaches the specs of `warts`, which need a classpath of their own; `warts/testOnly` does. `test` still runs them.
3. **The specs of the DAOs go to `services/test/`** with the shared test database? *Recommended: yes, for now.* The harness refuses the live Wikimedia through classes of `services`. Taking that apart would let about 53 of them go to `core/test/`, but frees no spec from the root. It would also make the refusal something each run has to switch on, which could be forgotten.
4. **The 8 specs of `web-auth` and `api` that could move** (5 s) stay in the root? *Recommended: yes.* They need the account fixtures split from the controllers, and M5 will touch those anyway.
5. **Two pull requests:** the readers of `test/` first, then the move? *Recommended: yes.* The first is where a guard could go blind, and it stays small to read.

## Global Constraints

- The same examples run before and after, but for those this plan adds. No assertion, allowlist or flag changes, except paths and the lists named below.
- A guard that reads the tests reads those of every module. No guard passes by reading fewer files than before.
- Files move with `git mv`; the commit that moves them changes nothing in them.
- A test app still can't reach the live Wikimedia, whichever module starts the run.
- The release is the same: no test library reaches a module's runtime classpath.

---

## First pull request: `cleanup/test-roots`

### Task 1: One reader of the tests

**Files:** `build.sbt`, `test/security/{SourceScan,SourceScanSpec}.scala`, `test/testkit/{ClassRefs,ClassRefsSpec,AppClasses}.scala`, `test/deployment/BuildIdentitySpec.scala`, `scripts/story-coverage.py`

- `build.sbt` gives the test JVMs `-Dwlxjury.test-roots`, the test source folders of the application and every project it depends on that has the app's packages, as `wlxjury.source-roots` does for the main sources.
- `SourceScan.read("test")` and `read("test/x")` read all of them, a path starting at `test/` whatever the module, so allowlists stay right. The same path in two modules is an error, and so is a folder without a Scala file.
- `ClassRefs.testClasses` reads the compiled classes of every such folder; one class in two of them is an error.
- A spec that reads `test/` past `SourceScan` is refused, as `SourceScanSpec` does for `app/`. Resources (`test/resources/`) are not sources and stay as they are.
- `scripts/story-coverage.py` reads the story IDs of `<module>/test/` too; a spec that moves would lose its story without a failure.
- Not here, a change from the first version: the two workflows that name harness files by path (`SharedTestDb.scala`, for the MariaDB image and the query plans' paths). They fail when such a file moves, so they change with the move (Task 3).

- [ ] **Step 1:** Write the examples of `SourceScanSpec` for several test folders (all read, paths from `test/`, twice the same path refused, an empty folder refused); see them fail.
- [ ] **Step 2:** Make the change. sbt: `testOnly security.* testkit.* deployment.*`: 0 failed.
- [ ] **Step 3:** Each guard that reads the tests still sees them: note the number of files and classes each read before and after; they are equal.
- [ ] **Step 4:** The full suite with `fmtCheck`, a review, the PR.

## Second pull request: `feature/module-tests`

### Task 2: The build

**Files:** `build.sbt`, `scripts/` and docs where they name `test/`

- `testLibraries`: the root's test libraries, for `core` and `services` too. What the harness takes from the root's own libraries is added for tests only: MariaDB's driver, `flyway-mysql`, ScalikeJDBC's configuration and Play adapter, `play-guice`, `play-netty-server`.
- `moduleTests`, for both modules: sources in `<module>/test/`; the root's `javaOptions`, frameworks and options; the working directory is the repository's root; `conf/` and `test/resources/` on the classpath of the module's own run; one fork with the root's memory settings; the two request warts and the check for unused private members, as in the root.
- `services` depends on `core` with `test->test`, the root on `flow`, `core` and `services`. `project/TestForks.scala` is compiled into `core`'s tests, which hold `SpecGate`.
- The root's `Test / definedTests` gets the specs of the three, and `serialSpecs` reads their analyses. `test`, `testOnly` and `testQuick` don't aggregate, or a module's specs would run twice; `test` depends on `warts / Test / test`.
- The remote cache's key of `Test` names the `Test` keys it is compiled after.

- [ ] **Step 1:** Before the change: `sbt "show root/Test/definedTests"`; keep the sorted names.
- [ ] **Step 2:** Change the build with one spec moved to each module. sbt: `testOnly` of both from the root, and from their modules.

### Task 3: The move

**The rule:** a spec goes to the lowest of `core` and `services` whose main code, with the harness below, compiles it, unless it starts the application or reads the repository's sources or classes. A helper goes to the lowest module that has a spec using it, and stays in the root if only the root's specs use it.

- To `core/test/`: 25 specs and 11 helpers, from `db`, `testkit`, `ua` and `views`.
- To `services/test/`: 178 specs and 50 helpers, from `services`, `db`, `testkit`, `ua`, and a few of `controllers`, `graphql` and `views` whose subject is in `services`. `SharedTestDb`, `DbSpec`, `TestData`, `LiveWikimedia` and `SharedWikimedia` are among the helpers.

- [ ] **Step 1:** `git mv`, in one commit that only moves. sbt: `core/Test/compile`, `services/Test/compile`, `Test/compile`. A file that doesn't compile goes one module up.
- [ ] **Step 2:** The names of Task 2's step 1 are the same, with `flow`'s added.
- [ ] **Step 3:** The harness files' paths in `.github/workflows/{ci,browser}.yml`; `CoreModuleSpec` passes. Write `test/testkit/ModuleTestsSpec.scala`: a spec of `core` or `services` doesn't start the application or read the sources, and no file of the same path is left in the root. See it fail with one planted.
- [ ] **Step 4:** The guards read the same files (`SourceScan`'s paths, by name) and the same classes as in Task 1's step 3, and `ModuleTestsSpec` beside them.
- [ ] **Step 5:** sbt: `testOnly security.* testkit.* deployment.*`: 0 failed.

### Task 4: The documents

- [ ] CLAUDE.md (Testing: where a spec goes, `core/testOnly`, `warts/testOnly`), testing practices §1.4, §1.8b, §8.5 and §10, workflow §4.8, the design's §7 and the roadmap. `python3 scripts/docs-links.py` passes.

### Task 5: The whole

- [ ] **Step 1:** The full suite with `fmtCheck`, alone on the computer if possible: the number of examples is that of `master` plus this plan's own. Its time against `master`'s in the same conditions: no slower, where a difference within 5 % is the measurement's own; otherwise stop and report.
- [ ] **Step 2:** `coverage` over a few specs of each module, then `coverageAggregate`: the modules' lines are counted. In CI, the total is within 0.1 points of `master`'s.
- [ ] **Step 3:** `pushRemoteCache`, then `pullRemoteCache` and `Test/compile` in a fresh worktree: nothing is compiled.
- [ ] **Step 4:** `Gatling/compile`, `Jmh/compile`; the browser fixture server starts and `health.spec.js` passes.
- [ ] **Step 5:** `sbt dist`: the ZIP has the same jars as before.
- [ ] **Step 6:** `sbt testDurations` and commit the file, if the full run was undisturbed.
- [ ] **Step 7:** An independent review; the PR.

## Risks

- **A guard that reads fewer files and still passes.** Task 1, and the counts of its step 3 compared again after the move.
- **Open pull requests:** #608 changes 6 of the files that move, #626 and #489 one each; #489 also changes `build.sbt`. Git follows the renames when they merge `master`. A spec they add under `test/` stays in the root, where it still compiles and runs.
- **`testOnly` finds no spec of `warts`:** documented; `test` and CI run them.
- **Undo:** revert the second PR; the first can stay.
