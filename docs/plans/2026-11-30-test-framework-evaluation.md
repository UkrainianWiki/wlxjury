# Test build cost: specs2 vs ScalaTest vs MUnit, a module split, and sbt caching

Status: stage 1 (static reading, counting and research) done; stage 2 (measurements) not started.
Nothing here is decided. Date: 2026-11-30.

**Goal.** Lower the test compile's memory and time and the test run's time. Four levers are
compared: changing the Scala test framework away from specs2 (§4), cheaper fixes that keep specs2
(§5.1), splitting the build into sbt modules (§5.2), and sbt's caches (sbt 1.x latest or sbt 2,
§5.3). They can be combined; §8 gives the recommended order. Stage 2 (§6) runs when the shared test
slot is free. Stage 1 ran no sbt.

## 0. Immediate fix, independent of the evaluation

Builders compiling the tests in a fresh worktree on 2026-11-30 ran out of heap at `-Xmx1536m`
(four `OutOfMemoryError: Java heap space` runs in two worktrees, in scalac's typer) and passed at
`-Xmx2560m`. CLAUDE.md's two commands and CONTRIBUTING.md's example still give the sbt launcher
`-Xmx512m`. The 512m figure dates from 242 test sources (CI plan 2026-11-03, which already saw
512m fail on a cold `Test/compile`); there are 457 now. CI passes at `-J-Xmx2g` on Linux runners.

**Recommendation:** in a separate small PR, set the launcher to `-Xmx2560m` in CLAUDE.md and
CONTRIBUTING.md, with the reason. The forked test JVM keeps `-Xmx768m`: the OOM is in sbt's JVM,
where Zinc runs scalac, not in the tests. Whether CI moves from 2g to 2560m for headroom is question
Q1 (§9).

## 1. Current state, counted statically (master `6d7c6cb8`)

**Sources.** `test/` holds 453 `.scala` files with 99,166 lines: 417 outside `test/gatling/` and 36
Gatling files (6,058 lines). CI compiles 457 test sources (with `project/BuildIdentity.scala`). The
main code is 253 `.scala` files (54,081 lines), 165 Twirl templates (10,839 lines) and `conf/routes`;
CI compiles that as "422 Scala sources and 1 Java source". The tests have 6 files over 1,000 lines,
42 over 500 and 150 under 100. The largest are `LocalImageCacheServiceSpec` (1,482 lines) and
`MutationAuthorizationSpec` (1,478).

**Spec styles.** There are 371 specs2 classes, all mutable: 219 extend `mutable.Specification` and
152 extend `PlaySpecification`. Nothing uses the immutable style or `s2"""`. Three MUnit suites exist
(`ContestSpec`, `ImagesSqlSpec`, `WallTimeCheckSpec`, with `AutoRollbackMunitDb.dbTest`) and no
ScalaTest suites. 242 files declare `sequential`; the other ~129 run their examples concurrently.
That is specs2's default and a run-time difference to keep in mind when porting.

**Examples.** About 3,930 specs2 `"…" in {` examples inside 1,159 `should` blocks, plus 114 MUnit
tests. CI's run 46406256002 (2026-11-30) reported 4,186 examples in 377 suites (9 skipped, 1
pending). 15 files generate examples with `Fragment`/`Fragments.foreach`.

**Lifecycle.** `BeforeAll` in 114 files, `BeforeEach` in 83 (`truncateAll` in 119 files),
`AfterAll` in 16, `AfterEach` in 5, `BeforeAfterAll`/`BeforeAfterEach` in 1 each. Nothing uses
`AroundEach` or `ForEach`. 248 classes mix these traits into `Specification`. `new AutoRollbackDb { }`
is used 122 times in 17 files: it is a specs2 `Scope` from scalikejdbc-test's specs2 `AutoRollback`.
`step(` appears in 6 files.

**Matchers** (rough counts of matching lines, outside Gatling):

| Pattern | Lines | Pattern | Lines |
|---|---:|---|---:|
| `a === b` (typed equality) | ~10,100 | `must beFalse` | 460 |
| `must contain(…)` | 1,381 | `forall(…)` | 435 |
| `must beSome(…)` | 1,124 | `beRight`/`beLeft` | 152 |
| `must beTrue` | 915 | `throwA`/`throwAn` | 118 |
| `must beEmpty` | 837 | `startWith`/`endWith` | 128 |
| `must not(…)` | 752 | ordering (`beGreaterThan`…) | 125 |
| `must beNone` | 665 | `beLike`/`.which` | ~70 |
| `must_==` | 531 | `haveSize` / `beMatching` | 59 / 47 |

That makes 7,162 lines with `must`. Lines joining results with `and` number ~1,800 (an overcount).
`aka` appears twice.

**specs2 modules.** `specs2 % Test` (Play's) brings `play-specs2` 3.0.12, which pins specs2-core,
-junit and -mock 4.20.9 (2024-10-15) and Mockito 4.11. Nothing uses matcher-extra, ScalaCheck,
DataTables, tags or sections. `org.specs2.mock.Mockito` is used in 15 files (`.returns` 100,
`there was` 6, `any[…]` 76); plain `org.mockito` in 1.

**Play.** `PlaySpecification` is used in 152 classes. `WithApplication` is never used, and
`running(...)` only in 3 files. The helpers are play-test's, not specs2's, so they move as they are:
`FakeRequest` (156 files, 863 uses), `CSRFTokenHelper` (116), `status(…)` (2,225),
`contentAsString` (891) and `redirectLocation` (266).

**Harness.** These are framework-neutral objects: `SharedTestDb` (one MariaDB per JVM),
`SharedPlayApp`, `PlayTestDb.testDbApp` (125 files, 1,531 calls), `ProductionFilters`/`CsrfTestApp`
(44 files) and `TestDocker`. Testcontainers is used directly (`com.dimafeng` `MariaDBContainer`), so
testcontainers-scala's framework modules don't matter. Only `AutoRollbackDb` is bound to specs2.

**Build.** The build has `Test / fork := true`, `parallelExecution := false`, and a `testGrouping`
that gives QueryPlanSpec its own JVM. Gatling sources compile in `Test` (the exclusion in
`build.sbt` is commented out), and JMH (2 files) shares Test's classes. These Test dependencies are
**unused**: `scalatest` 3.2.20, `testcontainers-scala-scalatest`, and
`io.chrisdavenport testcontainers-specs2` 0.2.0-M5 (no imports). MUnit is at 0.7.29 (2021); the
current release is 1.3.6.

**Reports and tags.** CI uploads sbt's JUnit XML (`target/test-reports/`). Allure covers only the
browser tests. `scripts/story-coverage.py` takes story IDs (`[J-04]`) from **any Scala string
literal** in a spec: `[J-nn]` appears in 25 files and bracketed IDs in 63. It is framework-neutral
as long as test names stay string literals. No guard spec scans test syntax.

## 2. Run time: where it goes (verified on CI data, not assumed)

Source: the JUnit XML of CI run 46406256002, MariaDB 10.11 leg, master `6d7c6cb8`. On that leg sbt
reported 114 s for `Test/compile` (main and tests) and 489 s for `test`. Each suite was classified
by its source: *app* uses a Play app (`testDbApp`, `withSharedApp`…), *db* uses `SharedTestDb` or a
container, and *pure* uses neither.

| Kind | Suites | Examples | Suite time | Share |
|---|---:|---:|---:|---:|
| app | 140 | 1,767 | 187 s | 44 % |
| db | 117 | 1,181 | 171 s | 41 % |
| pure | 120 | 1,239 | 63 s | 15 % |

54 s of the "pure" time is I/O in two specs: `LocalImageCacheServiceSpec` (files, 28 s) and
`ProvidersSpec` (a local fake HTTP server, 26 s). The other 118 pure suites (1,142 examples) take
**~9 s together** (median 18 ms per suite), test bodies included. specs2's own overhead is therefore
under ~8 ms per example. Even a framework with zero overhead would save **under 2 %** of the run,
which is dominated by MariaDB and Play. The suite times add up to 422 s of the 489 s. The rest is
JVM fork, discovery and the container's start, which stage 2 measures separately (§6, C). A framework
change is **not** a run-time lever. The run-time levers are DB and app costs (truncation, app starts,
the container) and the concurrency of the ~129 non-`sequential` specs.

## 3. Hypotheses about the compile cost, with evidence

| # | Hypothesis | Evidence here | Outside evidence |
|---|---|---|---|
| H1 | **Trait mixins.** Every spec class gets forwarders for a large inherited surface. `PlaySpecification` is a *trait* (specs2's `SpecificationLike` plus 9 Play traits), mixed into 152 classes; 248 more classes mix `BeforeAll`/`BeforeEach` traits in. | play-specs2 3.0.7 sources: `trait PlaySpecification extends SpecificationLike with PlayRunners with HeaderNames with Status …`. specs2's own `Specification` is an abstract class. | Artima, 2013-02-12, by ScalaTest's author (biased; Scala 2.10, specs2 1.13): specs2 mutable had 795 members vs 104 for ScalaTest `Spec`; turning traits into classes was estimated to save ~0.5 s per specs2 class. specs2 later made `Specification` an abstract class. |
| H2 | **Implicit conversions and by-name arguments on every assertion.** | `===` goes through `implicit def typedEqualExpectation[T](t: => T)` (by-name), and `must` through `theValue[T](t: => T)`. specs2-core and -matcher 4.20.9 declare 135 `implicit def`s; ~17,000 assertion lines each search them. | Same article: 149 implicits in scope for specs2 mutable vs 5 for ScalaTest `Spec`; 10,000 tests in 100 files compiled in 140.7 s (specs2 mutable) vs 49.7 s (ScalaTest `WordSpec` + `MustMatchers`) vs 25.6 s (ScalaTest `Spec`). One by-name class per assertion side. **Old (2013), single source, author bias.** |
| H3 | **Large files and long example bodies.** | 42 files over 500 lines; one compilation run of 457 files. | The same article cites a complaint that files full of lambdas compile slowly. No recent data. |
| H4 | **Not only specs2.** The test compile also typechecks Gatling's DSL (36 files) and Play helper implicits (`FakeRequest`, `CSRFTokenHelper`), and its classpath holds three unused test libraries. Twirl, routes and the main code drive the main compile's heap. | Counts above. The OOM traces don't say which file. | none |
| H5 | **specs2 version.** 5.x is Scala 3 only (Maven Central: `specs2-core_2.13` ends at 4.23.0, 2025-10-20; `specs2-core_3` reaches 5.11.0, 2026-10-26), so on 2.13 only 4.20.9 → 4.23.0 is possible. | none | There is no changelog claim of compile speed-ups. |

**Thin evidence.** No published benchmark compares the compile cost of specs2 4.x, ScalaTest 3.2
and MUnit 1.x on Scala 2.13 or 3. The claims that MUnit compiles faster are secondary and give no
numbers. MUnit's design (plain assertions, one suite style, no matcher DSL) makes H1 and H2 plausible
causes, but stage 2's pilot must show it.

## 4. Candidates

| | specs2 (4.20.9 now, 4.23.0 latest on 2.13) | ScalaTest 3.2.20 (+ scalatestplus-play) | MUnit 1.3.x |
|---|---|---|---|
| Play 3 | `play-specs2` (Play's own) | scalatestplus-play 7.0.2 (2025-07-04, Play 3.0, `_2.13` and `_3`) | none; a small base (play-test's `Helpers`, `FutureAwaits`) is enough, since our app harness is our own |
| Scala 3 LTS | 4.x and 5.x are published for 3; Play's module stays on 4.x | 3.2.x for 3 | yes (1.x for 2.13 and 3) |
| Mockito | specs2-mock (Mockito 4.11) | scalatestplus `mockito-5-12` (`MockitoSugar`) | the plain Mockito Java API |
| Testcontainers | not used through a framework module | not needed (the harness is neutral) | not needed |
| License, upkeep | MIT; essentially one maintainer, whose focus is 5.x (Scala 3) | Apache-2.0; 3.2.20 (2026-03-25), 3.3.0 alphas | Apache-2.0; scalameta, monthly releases; the Scala Toolkit's default |
| Structure | none | `AnyWordSpec` keeps `"x" should { "y" in {…} }` as it is; `BeforeAndAfterAll`/`Each` map almost 1:1 | `should` blocks flattened into `test("x should y")`; setup code inside a `should` body moves to fixtures |
| Assertions | none | `===` → `mustBe`/`assert(a == b)`; `contain` is type-dependent (`include` for strings); `forall` → `Inspectors.forAll`; `beLike` → `inside`. **Trap:** a statement-level `a === b` still compiles in ScalaTest (a discarded `Boolean`) and asserts nothing, so it needs `-Wnonunit-statement` as an error, or a guard | `assertEquals`, `assert(cond, clue)`, `intercept`; nothing left over compiles silently |
| Story tags | names stay literals | names stay literals | names stay literals; the matrix's displayed names change when flattened |
| Effort (agent days, rough, with review) | 0.5 (version bump, if play-specs2 accepts 4.23) | 8–12 (converter script ~2, `AutoRollbackDb` fixture, 371 classes in package batches) | 12–18 (more restructuring, more hand fixes) |

A middle variant to measure: ScalaTest `AnyWordSpec` with **assertions only** (no `Matchers`
mixin). It keeps the structure and avoids most implicits.

## 5. Other levers

### 5.1 Keep specs2, make it cheaper (each one small and measurable)

1. Remove the three unused test dependencies, and bump MUnit to 1.x.
2. Add test base classes: `abstract class AppSpec extends PlaySpecification`, and
   `abstract class DbSpec extends Specification with BeforeAll with BeforeEach` (doing the
   truncation). That's a one-line change per spec and tests H1 directly.
3. Move Gatling (36 files) out of `Test` into its own sbt config or subproject (§5.2).
4. Bump specs2 to 4.23.0, if `play-specs2` 3.0.12 works with it.
5. Split the six 1,000+ line specs.
6. Compiler and JVM settings: restrict to one compile at a time
   (`Global / concurrentRestrictions += Tags.limit(Tags.Compile, 1)`) to cap the peak, and test G1
   versus Parallel GC. `-Xss` only if a `StackOverflowError` appears.

### 5.2 Split the build into sbt modules

The `import` graph between packages in `app/` (from `git grep`; references by full name are not
counted) shows these cycles, which block a clean split today:

- **Model and DB:** 7 model files import `db.scalikejdbc` (`Round`, `User`, `VoteSql`, `VoteJdbc`),
  and 12 DB files import the model. `Round` and `User` live in `db.scalikejdbc`. The model and the
  DAOs are **one module** unless types move.
- **DB → services/controllers:** `PasswordHasher` (2 files), `JobStatus`, `StoredAuthors` and
  `controllers.Greeting`.
- **Model → controllers/services:** `Greeting`, `Global.commons` and `AnonymousBots`.
- **Services → controllers:** 9 imports (`Secured` ×4, `Global`, `Greeting`, `RateDistribution`,
  `RoundStat`), and `AccountNotices` uses `play.api.mvc`.
- **Views → DAOs:** 45 of 165 Twirl templates name `db.`/`services.`. That's allowed in a split,
  since the web module sits above core.

**Feasible split:** `core` (model, DB, services, `db.Migrations`) and `web` (controllers, views,
routes, api, graphql, modules; Play's plugin only here). Before the split, the ~6 controller-package
objects that core uses move into core. A `testkit` module holds `SharedTestDb`, `TestDb`, the
fixtures and `AutoRollback*`; `perf` holds Gatling and JMH and depends on `web`'s tests. By imports,
~210 of the 417 test files don't touch the web layer and could compile in `core/Test` without Twirl
or routes on the classpath (the count is rough; stage 2 checks it by compiling). A three-way
model/DB/services split needs the model and DB cycle broken first: that's later, if at all.

**Expected gains:**
- each compiler run has a smaller working set (the peak heap is the largest run, if compiles don't
  overlap);
- core's tests compile without Play, Twirl or routes;
- an edit in `web` never invalidates `core`.

Zinc's name hashing already limits incremental recompiles inside one module, so the incremental gain
is moderate. Parallel module compiles **raise** the peak; hence the limit in §5.1 item 6.

**Costs:**
- Moving `app/` paths breaks the hard-coded file paths in 15 specs (guards such as `RawSqlSpec` and
  `RouteAuthSpec`).
- Flyway's migrations sit in `conf/db/migration/default`, read from the classpath. Core's tests
  need them: the `unmanagedResourceDirectories` setting would bring them. `BuildIdentity` and
  `deploymentManifest` read that path.
- Packaging: `dist`/Universal mappings, and the Docker layer rule (core's jar is `org.intracer`, so
  it fits).
- Build tasks and tooling: coverage aggregation (`coverageAggregate`), `extractDepSources`,
  `jsTest`, `testGrouping`, CI commands, and the agent docs (`testOnly` from the aggregate still
  works).
- Effort: **5–8 agent days**, with the untangling.

### 5.3 sbt caching: sbt 1.x latest, sbt 1's remote cache, sbt 2

**Today:**
- sbt 1.9.6 (2023). The latest 1.x is 1.13.1 (2026-10-28); 1.12.15 is from 2026-08-07.
- Each worktree recompiles from scratch: ~3 min of cold `Test/compile` (184 s and 192 s in two
  builders' logs on 2026-11-30) at ~2.5 GB.
- CI sets `disk-cache: false` on setup-sbt in all six workflows. Its sbt 2 disk cache did nothing on
  sbt 1, and its post step hashed the whole checkout and failed on a file sbt was deleting as it
  exited (#358, #359).

**sbt 1.x latest:**
- Cost: ~0.5 day, a newer Zinc, and a plugin check.
- The **sbt 1 remote cache** (`pushRemoteCache`/`pullRemoteCache`, experimental since 1.4) stores
  the compile outputs and Zinc analysis of `Compile` and `Test` in any resolver, including a local
  directory.
- So a cache folder shared by the worktrees could let a fresh worktree skip most of the cold
  compile. The folder's location would come from a system property, never a path in the repository.
- Unknowns for stage 2: whether Twirl and routes regenerate identically (Zinc hashes contents, so
  this is likely), and the cache key across branches.

**sbt 2:**
- The release is 2.0.0 (2026-06-14); the latest is 2.1.2 (2026-11-30).
- **All tasks are cached** in a content-addressed, machine-wide disk cache, so it is shared by
  worktrees when paths are relative. Compilation is included (`Compile / compile / cacheStores`).
- `test` becomes incremental (it caches results); a full run is a separate command, which changes
  CI's and the agents' semantics.
- Remote cache: Bazel-compatible gRPC, and HTTP since 2.1.0 (`Global / remoteCache`), e.g. a
  bazel-remote server, or GitHub's cache for the disk cache folder (10 GB limit).
- The docs claim a 5–20× speedup for long builds. Whether Play's Twirl and routes tasks declare
  their outputs, and so get cached, is unknown.

**Plugin status for sbt 2** (Maven Central, `_sbt2_3` artifacts, 2026-11-30):

| Plugin (ours) | For sbt 2 | Status |
|---|---|---|
| Play `sbt-plugin` 3.0.12 | only 3.1.0-M5…M9 (2026-04-07…12); no final; Play 3.0.x is sbt 1 only | **blocker**: needs Play 3.1 |
| sbt-native-packager 1.13.0 | 1.13.0 (2026-10-08) | ok |
| sbt-scoverage 2.4.4 | 2.4.4 (2026-01-13) | ok |
| sbt-digest 2.1.0 | 2.2.0-M1 (2026-04-10) only | milestone |
| gatling-sbt 4.2.4 (Gatling 3.8.4) | 4.19.0+ (2026-07-20); 4.20.2 is from 2026-11-16, under two weeks old | needs a Gatling upgrade |
| sbt-jmh 0.4.8 | 0.4.8 (2025-09-29) | ok |

The build definition moves to Scala 3. That covers `extractDepSources`, `jsTest`,
`deploymentManifest`, the Universal checks and `testGrouping`. `project/BuildIdentity.scala` is
compiled by the build *and* by the 2.13 tests, so it must stay cross-compatible. File-producing
tasks declare their outputs. All six CI workflows change, as do CLAUDE.md, workflow §4/§9 and
`agent-check.py`: check whether sbt 2's runner leaves a server behind, since the script kills
daemons at exit. Effort: **3–5 agent days**, after Play 3.1 is final and two weeks old.

## 6. Stage-2 measurement protocol

**Conditions:**
- One machine (the laptop), on AC power, holding the sbt lock, with nothing else running.
- Temurin 17.0.9 and the direct launcher.
- Docker up, with the image pulled.
- `update`/`Test/update` done once beforehand, so the Coursier and Ivy caches are **warm**.
  "Cold compile" means `target/` and `project/target/` are deleted and a new sbt JVM starts.
- Each figure is the median of 3 runs, with the range.
- The global sbt plugins are recorded, and each compile is measured once more with an empty global
  base, since CI has none and passes at 2g.
- Logs go to `target/checks/` (agent-check), and results into this file.

**A. Clean compile.** Launcher flags: `-Xlog:gc*:file=target/measure/gc-%p.log:time,uptime,level,tags`.
Steps:
1. `Compile/compile`, `Test/compile` and `Gatling/compile` as separate commands, timed.
2. Peak *heap after GC* from the GC log.
3. The lowest passing `-Xmx` by bisection over 1536/2048/2560/3072m.
4. Per-package share: compile `Test` with `Test / unmanagedSources / excludeFilter` restricted to
   one top package at a time (controllers, db, services, views, gatling, the rest).
5. scalac's own view: `-Vstatistics` (per phase) and `-Yprofile-trace` (per compilation unit; check
   that 2.13.17 emits it), plus scalacenter's scalac-profiling for implicit searches (tests H2).

This step answers where the 2.5 GB goes: specs2 specs, Gatling, Twirl/routes or the main code.

**B. Incremental compile.** Change one example's text in:
- a small pure spec (`views.HelpLinksSpec`);
- the largest spec (`MutationAuthorizationSpec`);
- a non-API line of `controllers.Secured`;
- an API change in `db.scalikejdbc.Round`.

Record the time and the number of recompiled files each time.

**C. Run time.**
- One `testOnly` subset of each kind, with JUnit XML: db (`db.scalikejdbc.*`), app (10 controller
  specs), and pure (`views.*` without app specs).
- Split out the container: the start-to-ready time of `SharedTestDb` (Testcontainers' "started in"
  log line), JVM fork and discovery (wall time minus suite times), and Play app starts (count and
  time).
- The concurrency effect: one non-`sequential` DB spec, run as is and with `sequential`.
- Compare with §2's CI split.

**D. Pilot.** Port 8 specs on a throwaway branch:
- pure: `views.BsFormHelpersSpec`, `views.HelpLinksSpec` (generated examples);
- DAO: `db.scalikejdbc.JurorImagesSpec` (`AutoRollbackDb`);
- service: `services.distribution.RoundDistributionJobSpec`;
- app: `controllers.RoundEditPageSpec`;
- CSRF and filters: `security.SecurityHeadersSpec`;
- Mockito: `controllers.PasswordStorageSpec`, `controllers.MutationAuthorizationSpec` (the largest).

Port them to three variants: (1) ScalaTest `AnyWordSpec` + `MustMatchers`, (2) ScalaTest with
assertions only, (3) MUnit. Compile each set *alone*, against the same harness: a throwaway `pilot`
subproject, cold and then warm (5 clean compiles in one session). Compare time and peak heap with
the specs2 originals compiled the same way, and with the originals after §5.1 item 2 (base classes).
The examples must pass and must keep their names (story tags).

**E. Cheaper alternatives, each measured with A and B against the baseline:**
- §5.1 items 1–4 and 6;
- sbt 1.13.x;
- `Test / fork` and `Test / javaOptions` heap (768m vs 1g: run time and GC);
- parallel execution only if the shared DB allows it. Today it doesn't: one container and
  truncation.

**F. Fresh worktree, time to green.** From `git worktree add` to the first targeted spec passing
(`Test/compile` then `testOnly controllers.ContestFilesPageSpec`), measured three ways:
1. with no cache;
2. with the sbt 1 remote cache in a shared folder, pulled first;
3. on an sbt 2 spike branch, once Play's sbt 2 plugin is usable, with the machine-wide disk cache.

## 7. Decision criteria and the migration path

- **Run time is not a reason to migrate.** That holds unless C measures the framework's overhead
  above 10 % of the run; §2 bounds it under 2 %.
- **Migrate** only if all of these hold:
  - the pilot's ported files need **≥ 35 % less peak heap and ≥ 30 % less compile time** than the
    specs2 originals *with base classes*;
  - the specs2 specs' share of the cold `Test/compile` (from A's per-package numbers) makes that a
    **≥ 25 % saving for the whole test compile**;
  - after E, the cold `Test/compile` still misses the target: passing at `-Xmx2g` locally with heap
    after GC ≤ 1.5 GB, and ≤ 150 s cold.
- **MUnit over ScalaTest** only if MUnit's gain over ScalaTest's assertions-only variant is ≥ 15 %,
  worth its ~5 more agent days.
- **Split modules** if A shows the main code, Twirl and routes, or the non-web tests, as a large
  share of the peak, and E doesn't reach the target.
- **Phased migration** (both frameworks coexist; sbt runs every registered framework, and MUnit
  already does):
  1. The harness becomes neutral first (`AutoRollback` as a loan fixture for both).
  2. New specs are written in the new framework from the decision day.
  3. Port one package per PR (≤ ~40 files): pure, views, db, services, controllers, security.
     Converter script first, then compile fixes. Example names and story tags are kept, and
     `-Wnonunit-statement` (ScalaTest) is an error from the first PR.
  4. A guard flags `import org.specs2` in finished packages.
  5. specs2 and `play-specs2` go in the last PR.
  6. testing practices §1 and §2 change in the same PRs.

## 8. Recommended order (default)

The coordinator's proposed order is confirmed, with three corrections: measure the baseline first,
treat sbt 2 as blocked by Play rather than "when plugins are ready", and add sbt 1's remote cache as
the cheap worktree step.

1. **Now:** §0 (heap docs). Independent of everything else.
2. **Stage-2 baseline** (A–C) on the current master, so that each later step's gain is attributed.
3. **Cheap levers, each measured:** §5.1 items 1–4 and 6, then sbt 1.13.x, then the shared sbt 1
   remote cache for worktrees (F).
4. **Framework pilot** (D), then the decision by §7.
5. **Module split** only if the target is still missed, or for its own architectural value. The
   untangling (§5.2) can start earlier as ordinary refactoring.
6. **sbt 2** after Play 3.1 (with its sbt 2 plugin) is final and two weeks old, and Gatling is
   upgraded. A module split done before it makes sbt 2's per-module caching more useful, but sbt 2
   is not a reason to split.

## 9. Open questions for the maintainer (each with a recommended default)

- **Q1.** Should CI's sbt heap rise from 2g to 2560m for headroom? *Default: yes, in the §0 PR. The
  runners have 16 GB.*
- **Q2.** Is the target in §7 (passing at `-Xmx2g` locally, ≤ 150 s cold) the right one? *Default:
  yes.*
- **Q3.** May stage 2 take the test slot for about half a day (A–F, 3 runs each)? *Default: yes, as
  one batch when the queue is idle.*
- **Q4.** May §5.1 items 1–3 (unused dependencies, base classes, Gatling out of `Test`) go ahead
  before the framework decision, since they help under any choice? *Default: yes, as one PR after
  baseline A.*
- **Q5.** If a migration is justified, which target? *Default: ScalaTest `AnyWordSpec` with
  assertions only, unless MUnit wins by §7's margin. It keeps the spec structure and has a Play 3 /
  Scala 3 module.*
- **Q6.** Is the module split wanted for architecture regardless of the numbers? *Default: no;
  decide after stage 2.*
- **Q7.** sbt 1's remote cache in a local shared folder for worktrees, configured by a system
  property? *Default: try it in stage 2 (F); adopt it if a fresh worktree reaches green in under
  half the time.*
- **Q8.** sbt 2 and Play 3.1: track them, and start a spike when Play 3.1.0 is final? *Default:
  yes; no work before.*

## Sources (accessed 2026-11-30)

- Artima, "How the Use of Scala's Features Affects Compile Time", 2013-02-12, by ScalaTest's
  author: https://www.artima.com/articles/how-the-use-of-scalas-features-affects-compile-time
- Maven Central listings (the versions and dates above): `org/specs2/specs2-core_2.13`,
  `specs2-core_3`, `org/scalatest/scalatest_3`, `org/scalameta/munit_2.13`,
  `org/scalatestplus/play/scalatestplus-play_3`, `org/playframework/sbt-plugin_sbt2_3`,
  `org/scala-sbt/sbt`, and the `_sbt2_3` artifacts of the plugins in §5.3.
- scalatestplus-play README (Play 3.0 → 7.0.x): https://github.com/playframework/scalatestplus-play
- sbt 2 caching: https://www.scala-sbt.org/2.x/docs/en/concepts/caching.html; sbt 2 changes:
  https://www.scala-sbt.org/2.x/docs/en/changes/sbt-2.0-change-summary.html
- MUnit in the Scala Toolkit: https://docs.scala-lang.org/toolkit/testing-intro.html. Claims that
  MUnit compiles faster are secondary tutorials without numbers (thin evidence).
- In this repository: play-specs2 3.0.7 and specs2 4.20.9 sources (`target/dep-sources`), CI run
  46406256002's JUnit XML and log, and the agent-check logs of 2026-11-30 (not committed).
