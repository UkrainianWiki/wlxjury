# Test build cost: specs2 vs ScalaTest vs MUnit, a module split, and sbt caching

Status: stage 1 (static reading, counting and research) done; stage 2 (measurements) not started. **Decided
(the maintainer, 2026-12-03): §9's recommended defaults, Q1–Q10, as written there.** The quick wins of §0 went
in with #293 (`QueryPlanSpec` only with `-Dwlxjury.query-plans=true`: master pushes, the weekly and manual runs,
release PRs and PRs labelled `query-plans`). Date: 2026-11-30.

**Goal.** Lower the test compile's memory and time and the test run's time. The levers compared
are: a framework change (§4); cheaper fixes that keep specs2 (§5.1); an sbt module split of the app (§5.2);
sbt's caches (§5.3); a split of only the test sources (§5.4); and the test database's cost (§5.5). They
can be combined (§8). Stage 1 ran no sbt.

## 0. Immediate fix, independent of the evaluation

**What we know.** On 2026-11-30, fresh-worktree test compiles in two builders' worktrees behaved as
follows:
- four runs failed at `-Xmx1536m` with `OutOfMemoryError` in scalac's typer;
- runs passed at 2560m and 3g;
- 2048m was never tried locally.

The source is uncommitted local agent-check logs. CI passes at `-J-Xmx2g` (Linux, no global sbt
plugins). CLAUDE.md and CONTRIBUTING.md still give the launcher `-Xmx512m`, a figure from when there
were 242 test sources; there are about 455 now.

**Recommendation (a docs change to CLAUDE.md, CONTRIBUTING.md and the run-slot practice):**
- Document `-Xmx3g` as the known-good value for a fresh worktree's first test compile, and keep
  512m–2g for incremental work.
- State the footprint: a 3g sbt heap is a process of about 3.5–4 GB, plus the 768m forked test JVM
  and MariaDB.
- For such compiles, raise the run-slot free-RAM threshold from 3.5 GB to about 5 GB.
- Stage 2's baseline then measures 2048m with an empty global sbt base (A3). If it passes, the
  documented value drops to it.
- The forked test JVM keeps 768m: the OOM is in sbt's JVM, where Zinc runs scalac.

## 1. Current state, counted statically (master `6d7c6cb8`; counts approximate)

**Shape of the suite:**
- `test/` holds about 455 `.scala` files (~99k lines), 36 of them Gatling (6k lines), which compile
  in `Test`.
- The main code is 253 `.scala` files, 165 Twirl templates and the routes.
- 371 specs2 classes, all *mutable*: ~219 extend `Specification`, ~154 `extends PlaySpecification`,
  ~243 are marked `sequential`.
- Not used: `s2"""`, `AroundEach`, `ForEach`, tags, ScalaCheck, matcher-extra.
- Lifecycle: `BeforeAll` in ~114 files, `BeforeEach` in ~83; `new AutoRollbackDb {}`
  (scalikejdbc-test's specs2 `Scope`) 122 times.
- Three MUnit suites; no ScalaTest.
- Examples: ~3,930 specs2 plus 114 MUnit. CI run 46406256002 reported 4,186 (Skipped 11,
  Pending 1).
- Mockito goes through `specs2-mock` in 15 files.
- The specs2 modules are core, junit and mock 4.20.9, all via Play's `play-specs2`.
- `FakeRequest`, `CSRFTokenHelper`, `status`/`contentAsString` are play-test's, so they port
  unchanged.
- The harness (`SharedTestDb`, `testDbApp` with ~1,500 calls, `ProductionFilters`, Testcontainers
  used directly) is framework-neutral, except `AutoRollbackDb`.
- Unused test dependencies: `scalatest`, `testcontainers-scala-scalatest` (0.41.0), and
  `io.chrisdavenport:testcontainers-specs2` 0.2.0-M5. No spec imports the two framework
  integrations; the harness uses Testcontainers' core directly (§4).
- `story-coverage.py` reads story IDs from any Scala string literal, so it works with any framework.

| Assertion (lines) | Count |
|---|---:|
| `a === b` | ~9,700 |
| `must contain(…)` | ~1,380 |
| `must beSome(…)` | ~1,120 |
| `must beTrue` | ~915 |
| `must beEmpty` | ~840 |

Then come `must not(…)` (~750), `beNone` (~665), `must_==` (~530) and `forall` (~435); ~7,160
lines use `must` in all.

## 2. Run time: where it goes (verified on CI data)

The JUnit XML of CI run 46406256002 (MariaDB 10.11 leg) gives sbt's `Test/compile` 114 s and
`test` 489 s. I classified each suite by its source:

| Kind | Suites | Examples | Suite time | Share |
|---|---:|---:|---:|---:|
| Play app | 140 | 1,767 | 187 s | 44 % |
| DB only | 117 | 1,181 | 171 s | 41 % |
| pure | 120 | 1,239 | 63 s | 15 % |

Two pure specs do I/O: `LocalImageCacheServiceSpec` (28 s) and `ProvidersSpec` (26 s). The other 118
pure suites (1,142 examples) take about 9 s in all. That puts the framework's overhead **under 2 %**
of the run; MariaDB and Play dominate. The suites add up to 422 s of the 489 s. The 67 s gap is the
JVM fork, discovery, the container's start, **and `jsTest`**: `Test / test` depends on it (npm ci and
Jest, `build.sbt`). C splits these apart.

## 3. Hypotheses about the compile cost

- **H1. Trait mixins.** `PlaySpecification` is a *trait* (specs2's `SpecificationLike` plus 9 Play
  traits) mixed into ~154 classes, so each class gets forwarders. ~248 classes mix in
  `BeforeAll`/`BeforeEach`. The evidence is play-specs2 sources from 3.0.7 (stale dep-sources; the
  build uses 3.0.12) and specs2 4.20.9 sources.
- **H2. Implicits and by-names on every assertion.** `===` goes through
  `typedEqualExpectation[T](t: => T)` and `must` through `theValue[T](t: => T)`. specs2's core and
  matcher declare 135 `implicit def`s, searched on ~17k assertion lines.
- **Outside evidence (thin):** Artima, 2013-02-12, written by ScalaTest's author (biased), on
  Scala 2.10 and specs2 1.13. For 10,000 tests in 100 files: specs2 mutable 140.7 s, ScalaTest
  `WordSpec` with matchers 49.7 s, method-style `Spec` 25.6 s. It counted 795 inherited members and
  149 implicits for specs2, against 104 and 5 for ScalaTest `Spec`. No recent benchmark compares
  specs2 4, ScalaTest 3.2 and MUnit 1; MUnit's speed claims are secondary and give no numbers.
- **H3–H5 (others to measure):**
  - large files (42 over 500 lines);
  - Gatling's DSL and Play's helper implicits in the same compile;
  - Twirl, routes and the main code;
  - specs2 5.x is Scala 3 only (`specs2-core_2.13` ends at 4.23.0, 2025-10-20), so only
    4.20.9 → 4.23.0 is possible on 2.13.

## 4. Candidates

| | specs2 4.20.9 (4.23.0 latest on 2.13) | ScalaTest 3.2.20 | MUnit 1.3.x |
|---|---|---|---|
| Play 3 | `play-specs2` | scalatestplus-play 7.0.2 (2025-07-04, `_2.13`, `_3`) | none; a small base over play-test's `Helpers` is enough (our app harness is our own) |
| Scala 3 LTS | 4.x/5.x published | yes | yes |
| Mockito | specs2-mock (Mockito 4.11) | scalatestplus `mockito-5-12` | plain Mockito |
| Testcontainers integration | `com.dimafeng:testcontainers-scala-specs2` 0.44.1 (2025-12-23, `_2.13`, `_3`). The build's `io.chrisdavenport:testcontainers-specs2` is a different, older project: 0.2.0-M5 (2023-11-21), `_2.13` only | `testcontainers-scala-scalatest` 0.44.1 (2025-12-23, `_2.13`, `_3`); declared in `build.sbt` at 0.41.0 | `testcontainers-scala-munit` 0.44.1 (2025-12-23, `_2.13`, `_3`) |
| License, upkeep | MIT; one main maintainer, focus on 5.x | Apache-2.0; 3.2.20 (2026-03-25) | Apache-2.0; scalameta, frequent releases, the Scala Toolkit's default |
| Structure | none | `AnyWordSpec` keeps `"x" should { "y" in {…} }`; `BeforeAndAfterAll`/`Each` map ~1:1 | `should` blocks flattened into `test("x should y")`; setup code in a `should` body moves to fixtures |
| Assertions | none | `===` → `mustBe`/`assert(a == b)`; `contain` depends on the type; `forall` → `Inspectors` | `assertEquals`, `assert(c, clue)`, `intercept` |
| Effort (agent days, rough) | 0.5 | 8–12 | 12–18 |

**Would we use the Testcontainers modules?** Not for a migration. `SharedTestDb` starts one shared
MariaDB container per JVM itself, through testcontainers-scala's core (`MariaDBContainer`), whatever
the framework. Its lifecycle code could later be replaced by the framework's container fixture
(`ForAllTestContainer`, `TestContainerForAll` and the like). That is optional and not a cost driver.
The two declared integration modules stay unused (§1) and are removed by §5.1 item 1.

**The silent-assertion trap.** A statement-level `a === b` still compiles in ScalaTest (a discarded
`Boolean`). In MUnit, so does `a == b` if a converter emits that instead of `assertEquals`.
`-Wnonunit-statement` can't serve as a blanket error for two reasons. It also flags every ScalaTest
`assert`/`mustBe` that isn't a block's last statement (they return `Assertion`). And it flags specs2's
`===` (a `MatchResult`) during coexistence, plus main code, since the build has no warning flags
today. Use instead a scoped `-Wconf` (by message, `src=` the ported packages) or a scalafix/grep
guard; the pilot shows which one works. ScalaTest also has an assertions-only variant (`AnyWordSpec`
without `Matchers`), which stage 2 measures.

## 5. Other levers

### 5.1 Keep specs2, make it cheaper

Five small changes, each measured:
1. Drop the three unused test dependencies, and bump MUnit 0.7.29 → 1.x.
2. Add base classes, `abstract class AppSpec extends PlaySpecification` and a `DbSpec` with
   `BeforeAll`/`BeforeEach`: one line per spec, and a direct test of H1.
3. Move Gatling out of `Test` into its own config or subproject.
4. Bump specs2 to 4.23.0, if `play-specs2` 3.0.12 accepts it.
5. Allow one compile at a time (`Tags.limit(Tags.Compile, 1)`), and compare GC choices.

### 5.2 Split the build into sbt modules

The `app/` import graph has cycles:
- model and DB import each other (`Round` and `User` live in `db.scalikejdbc`);
- DB imports `services` (`PasswordHasher`, `JobStatus`, `StoredAuthors`) and `controllers.Greeting`;
- model and services import controllers (`Secured`, `Greeting`, `Global`, `RoundStat`,
  `RateDistribution`);
- 45 of the 165 templates name DAOs or services, which is allowed above core.

**Feasible split:** `core` (model, DB, services, migrations) and `web` (controllers, views, routes,
API, GraphQL, the Guice modules; Play's plugin only here). About six controller-package objects move
to core first. A `testkit` module would hold the harness, and a `perf` module Gatling and JMH.

**Gains:**
- About 210 of 417 test files (by imports, rough) could compile without Play, Twirl or routes.
- Each compiler run is smaller.
- An edit in `web` never invalidates `core`.
- Parallel module compiles raise the peak, hence §5.1 item 5.

**Costs:**
- 15 specs with hard-coded `app/` paths (guards);
- migrations read from `conf/` by `db.Migrations`, `BuildIdentity` and the manifest;
- `dist`, coverage aggregation, `extractDepSources`, `jsTest`, `testGrouping`, CI and agent docs.

Effort: 5–8 agent days.

### 5.3 sbt caching

**On sbt 1.x.** The build is on 1.9.6; the latest is 1.13.1 (2026-10-28). The upgrade costs about
0.5 day and brings a newer Zinc. sbt 1's experimental remote cache (`pushRemoteCache`/
`pullRemoteCache`) can keep `Compile`/`Test` outputs in a local folder shared by the worktrees, set by
a system property and never a path in the repository. A fresh worktree might then skip most of its
~3 min, ~2.5 GB cold compile. CI's `disk-cache: false` stays: setup-sbt's sbt 2 cache did nothing on
sbt 1, and its post step failed (#358, #359).

**On sbt 2** (2.0.0 2026-06-14; 2.1.2 2026-11-30):
- every task is cached in a content-addressed disk cache shared across the machine, compilation
  included;
- `test` becomes incremental;
- remote cache over Bazel gRPC, or HTTP since 2.1;
- the build definition moves to Scala 3; `BuildIdentity.scala` must also compile in the 2.13 tests;
- the other plugins are ready: native-packager 1.13.0, scoverage 2.4.4, jmh 0.4.8; sbt-digest has
  only 2.2.0-M1, and gatling-sbt 4.19+ needs a Gatling newer than our 3.8.4.

The blocker is Play:

| Plugin | sbt 2 artifact | Status |
|---|---|---|
| Play `sbt-plugin` (ours 3.0.12) | 3.1.0-M5…M9 only (2026-04-07…12) | **blocked** until Play 3.1 is final |

Effort is 3–5 agent days once that release is out.

### 5.4 Split only the test sources into subprojects

**The shape.** The app stays one module, and no app cycles need breaking.
- `test-support` holds the harness (`SharedTestDb`, `TestDb`, `PlayTestDb`/`SharedPlayApp`,
  `ProductionFilters`, `CsrfTestApp`, the fakes and fixtures) and `test/resources`.
- Four or five test modules each depend on the app (`dependsOn(root % "compile->compile")`) and on
  `test-support`: pure, db/DAO, services, controllers with Play, and `gatling`. Gatling's module
  replaces §5.1 item 3.
- They compile one at a time (`Global / concurrentRestrictions += Tags.limit(Tags.Compile, 1)`).
  sbt compiles independent modules in parallel by default, which would raise the peak.

**Gains.** scalac's peak follows the size of one compile run. Today ~455 files compile together, so
each module should need a fraction of that heap. An incremental compile touches one module.

**Costs and checks:**
- Moving files, and the grouping. The ~45 non-spec helpers (e.g. `TestRoundServices`, `FakeWikimedia`,
  `AccountTestSupport`, `SourceScan`) go to `test-support` or to their only user's module, decided
  by imports and then by compiling.
- The 15 specs with hard-coded `app/` paths need a base directory.
- The shared `test/resources/application.conf`, and `Test / fork` and `javaOptions` per module.
- `jsTest`'s dependency, `testGrouping` (QueryPlanSpec's own JVM, in the db module), and scoverage
  aggregation.
- Whether `testOnly x.y.Spec` from the root aggregate still works, so docs and agent commands stay
  as they are.
- The CI jobs.

Effort: about 2–4 agent days.

### 5.5 Test the database in DAO specs, mock it in service specs?

**The option** (the maintainer's question, 2026-12-01): test the database mostly through the DAO
methods, and have service specs use database mocks.

**Assessment: broad database mocks for services are not recommended here.**
- Much of the behaviour is in SQL and in the database. Bugs found in reviews on 2026-11-30 that
  mocks would have hidden:
  - a case-insensitive `LOCATE` (`utf8mb4_general_ci`) against case-sensitive Scala code;
  - a `TIMESTAMP` read without `DbTime` (the time zone);
  - lock order, and races between `FOR UPDATE` and `LOCK IN SHARE MODE`;
  - job steps that rely on a transaction's commit or rollback.
- Services call the DAOs as Scala objects (`Round.findById`, `VoteJdbc…`; about 210 such calls in
  `app/services`), not through injected interfaces: only `RoundRepo`/`ImageRepo` are bound in
  `AppModule`, and one service file uses them. Mocking needs that refactor first, in every service.
- The gain is bounded: DB-only suites took 171 s of the run (§2), and only the service specs among
  them would change.

**Already done: the test MariaDB is tuned.** `SharedTestDb.forTests`
(`test/db/scalikejdbc/SharedTestDb.scala`), used by the shared container and by the specs that start
a MariaDB of their own, puts `/var/lib/mysql` on tmpfs (capped at 1 GB, so a runaway spec fails with
"table is full"), with `--innodb-flush-method=fsync` (O_DIRECT doesn't work on tmpfs),
`--innodb-flush-log-at-trx-commit=0`, `--innodb-doublewrite=0`, and a 128M buffer pool, a 48M redo
log and larger table caches instead of Testcontainers' my.cnf. Its comment records the effect:
`truncateAll` went from 0.5–1 s on disk to 30–40 ms on tmpfs. `PlanDb` (`test/plans/PlanDb.scala`,
QueryPlanSpec's own container) has the same flush and doublewrite settings but keeps its data on disk
on purpose, with production's 256M buffer pool, since it checks query plans. The Gatling fixture
stays production-like. `sync_binlog` matters only with the binary log on, which the `mariadb` image
leaves off. Server tuning is therefore not a new step.

**Recommended instead, in this order:**
1. **Measure** where the run's time goes (part of §6 C): the Play app's start per spec
   (`running(app)`), the container's start, the per-example `SharedTestDb.truncateAll()`
   (`SharedPlayApp.truncateAll` alike), or the queries. Sources:
   - CI's JUnit XML, as in §2;
   - the `target/checks/*.log` files that `scripts/agent-check.py` writes, one folder per
     builder: specs2's per-specification "Total for specification" and
     "Finished in" lines. Sample the last few full `test` runs on master, and a few
     `testOnly` runs of DB-heavy and Play-app specs. The logs are local and stay uncommitted; the
     figures go here with the log's file name (`<stamp>-<pid>.log`) and its commit.
   - A rough bound to check: `truncateAll` truncates 33 tables, 30–40 ms on tmpfs (the comment on
     `SharedTestDb.forTests`); before each of up to ~2,900 DB and app examples, that is up to
     about 100 s.
2. **Truncate only the tables a spec touched:** for example, compare each table's `AUTO_INCREMENT`
   or row count with the empty state, or record the tables a spec's DAOs wrote, and truncate those.
   It needs no change to the specs, only to the two `truncateAll`s; the risk is a table missed,
   which a debug mode (truncate all and compare) can catch.
3. **Extract pure logic from services** (a functional core with an imperative shell) and test it
   without a database. Examples: `RoundQuorum.plan` and `RoundQuorum.trimWindow` (pure functions
   over the buckets a query returns, #261), and the CSV parsing (`RoundListCsv`, #258;
   `User.parseList`). The database specs then keep the SQL, locks and transactions; the
   combinations move to fast specs. This is ordinary refactoring, done when a service is touched.
4. **Parallel forks,** each with its own schema in the one container: `testGrouping` into N JVMs,
   each running the migrations into `wlxjury_<n>`. Costs: each fork's heap (768m) and Play app
   against the free-RAM check and the 5 GB a run reserves (workflow §4.7, §4.2); the migrations once per fork; the specs that use fixed
   schema names or a container of their own.
5. **How these relate to the other levers:**
   - §5.4's test-only split already groups the specs as pure, db/DAO, services and controllers.
     Item 3 grows the pure module, which needs no container; item 4's forks map onto those
     modules' own `Test / fork`.
   - §5.2's app split puts `core` (model, DB, services) without Play; item 3's pure logic is what
     its tests can reach without the database.
   - sbt 2's incremental `test` (§5.3) reruns only the specs whose code changed. The more logic
     sits in pure specs, the less a change reruns database specs.
   - None of these changes the framework question (§4): they cut run time, which §2 puts mostly in
     MariaDB and Play.

### 5.6 App start: compile-time DI instead of Guice, or fewer app starts?

**The option** (the maintainer's question, 2026-12-15): the app is wired by Guice at run time. Would
compile-time DI speed up the app's start, and what else would it bring or cost?

**Where app starts happen in the tests (counted on master `c24f5924`):**
- `testDbApp` with no extra config, the usual call, reuses `SharedPlayApp`: one app per test JVM.
- A fresh app, with its own Guice injector, starts for:
  - each `testDbAppWith(overrides)` call: 174 call sites in 23 files. 136 of the overrides only
    replace `CommonsSource` with a fake (`bind[CommonsSource]`); `MonumentListSource`,
    `DistributeImages` and a few services make up the rest;
  - each `testDbApp` with an implicit config map: 11 files;
  - the 10 files that call `GuiceApplicationBuilder` themselves (`ProductionFilters`,
    `AllowedHostsSpec`, `ConnectionPoolConfigSpec`, the migration and schema specs, among others).
- **Measured** (the baseline, §10 "App start: Guice share", master `c24f5924`, local full run of
  993 s in the test JVM):
  - a full run builds 249 apps, about 100 s, 10 % of the run. 231 of them are per-test apps
    (≈ 91 s), 1 is the shared app, and 17 come from specs' own builders;
  - a warm build takes 439 ms (median). Guice's own share is at most ~60 ms (≤ 14 %); the
    rest is the components' own work: `MessagesApi` 182–191 ms (presumably reading the four
    `conf/messages.*` files on every build; not measured apart), `PlayDBApiAdapter` 100 ms, the
    `ActorSystem`
    40–50 ms, and the migrations check 31–48 ms;
  - the first build in a JVM takes 2.2 s, about 1.3 s of it Guice's first pass and class
    loading, once per JVM.
- A fresh start also does work that isn't DI and stays with any wiring:
  `AppModule.configure`'s `KOATUU.load()`, the password-hasher and SQL-logging settings, the
  migrations check, the HikariCP pool, the eager tasks (`JobScheduler`, `RoundCountsTask` and
  others), and `SharedTestDb.reregisterDefault()` after the stop.

**What the app's wiring is today:**
- `modules.AppModule`, a Guice `AbstractModule`: 4 bindings, 5 eager singletons, 3 `@Provides`.
- Three Play `Module`s: `DatabaseMigrationsModule`, `CsrfModule` and `AllowedHostsModule` (the
  last two replace Play's own through `play.modules.disabled`).
- `scalikejdbc.PlayDBApiAdapterModule`, a custom loader (`modules.LogSdtErrLoader`), and play-mailer.
- 89 files with `@Inject`, 39 of them controllers, routed by `InjectedRoutesGenerator`, and
  `api.ApiRouter` under `/api`.

**Compile-time DI** means Play's `BuiltInComponentsFromContext` plus a components class that
constructs the controllers, services, filters and the router, by hand or with macwire.

*For it:*
- Starting the app reflects nothing. Guice's injector build goes away: its scan of the bindings and
  of the classes it creates on demand, and its proxies. Measured, that is at most ~60 ms per warm
  build × 248 builds ≈ 15 s, plus part of the first build's 1.3 s: **about 1.5 % of the run.**
- A missing or mistyped dependency fails the compile, instead of the start or the first request
  that needs it.
- The object graph is plain code, readable and steppable in a debugger. The order of the eager
  tasks and of the filters is written out rather than implied by bindings.
- Test overrides become a subclass that overrides a `lazy val`, checked by the compiler, instead
  of `bind[...]` against a module.
- Scala 3 (the planned move): manual wiring needs nothing, and macwire supports Scala 3. Guice
  also works on Scala 3, so this is neither a reason for the move nor a blocker.

*Against it, or its costs:*
- Every module is wired by hand:
  - Play's filters, CSRF and allowed hosts included, through `HttpFiltersComponents` or our own;
  - the DB API adapter (`PlayDBApiAdapter` is a plain constructor);
  - play-mailer (`MailerComponents`);
  - the 39 controllers plus `ApiRouter` passed to the generated `Routes`.

  `play.modules.enabled` and `play.modules.disabled` stop applying, so the toggles they carry become
  code.
- The filter order, the eager tasks' start (`JobScheduler` takes over the jobs a previous run left)
  and the stop hooks have to come out the same. That change touches config, filters and security
  headers, so it is a security change: secure-coding §6, and `testOnly security.*` with
  `ProductionFilters` ported.
- The test harness is rewritten: `SharedPlayApp`, `PlayTestDb`'s per-test app, `ProductionFilters`,
  the 10 direct builder sites and the 174 override sites. The ~1,500 `testDbApp` calls keep their
  shape, and play-test's helpers work with any `Application`.
- Compile cost, which is this plan's own target. macwire's `wire[...]` is a macro, so its
  expansions add to the compile. Manual `new` wiring adds no macro but is longer. Either way, the
  components class depends on every controller's constructor, so a constructor change recompiles
  it: a small file.
- Production starts the app once per deploy, so DI saves next to nothing there; the gain is in
  tests.
- Effort (rough): 3–5 agent days plus review, in one PR for the app's wiring (a coexistence phase,
  with both loaders switched by config, is possible but doubles the wiring for a while) and one or
  two for the harness.

**Two cheaper levers, whatever the DI.**

*Share one `MessagesApi` across the test apps.* The per-test apps (`PlayTestDb.perTestApp`) and
the specs' own builders could bind the shared app's `MessagesApi` instance instead of loading the
messages again: ≈ 190 ms × 248 builds ≈ 47 s, about 4.7 % of the run, for a few lines in the
harness. The messages files don't change during a run. A spec that tests the messages' loading
itself keeps its own.

*Fewer app starts.* Most fresh starts exist
only to swap `CommonsSource`. `SharedPlayApp` could bind a test `CommonsSource` that delegates to a
per-example fake. The harness would set the fake before an example and clear it after, and reset
whatever the shared app's singletons cached from it: `CommonsFileCheck` keeps the answers it got.
Those examples would then run on the shared app like the ~1,500 `testDbApp` calls. The other
override kinds could follow the same way if the measurement says they're worth it.
- The risk is state that leaks between examples through the shared app's singletons, as with any
  shared app. The `truncateAll` before each example and a reset hook per swappable source cover
  what we know of.
- Effort: about 1 agent day for `CommonsSource`, plus moving the 136 call sites (mechanical).

**Questions for the maintainer** (open; the defaults are recommendations):
- **Q11.** Fewer per-test app starts: share one `MessagesApi` across the test apps, then a
  swappable `CommonsSource` in the shared app? *Default: yes to the `MessagesApi` (≈ 47 s, a few
  lines). The swappable `CommonsSource` comes after Q10's parallel forks, measured again then:
  the per-test apps are ≈ 91 s (9 %) today, just under a 10 % bar, and forks spread them over
  JVMs.*
- **Q12.** Compile-time DI? *Default: no, not for test speed: it saves about 1.5 % of a run
  (§10). Revisit only if compile-checked wiring is wanted for its own sake, or when the Scala 3
  move rewrites the modules anyway; then manual wiring rather than macwire, with no macro cost on
  the compile.*

## 6. Stage-2 measurement protocol

**Conditions:**
- [ ] Hold the sbt lock alone (`agent-check.py --lock --exclusive`: a measurement is a benchmark,
  workflow §4.2), after the free-RAM check by hand (≥ 5 GB for cold compiles). The heavy-run slot
  is gone since 2026-12-10 ([slots plan](2026-12-04-sbt-run-slots.md), decision 4); part H below
  is the one part that isn't alone.
- [ ] Record free RAM and whether Defender's real-time scan covers `target/`.
- [ ] Laptop on AC; Temurin 17.0.9; the direct launcher; Docker up with the image pulled.
- [ ] Warm dependency caches (`update` and `Test/update` once).
- [ ] A *cold compile* deletes only `target/scala-2.13` and `project/target`, which keeps
  `target/checks/`; GC logs go to a folder outside `target/`.
- [ ] Each figure is the median of 3, with the range.
- [ ] Each compile also runs with an empty global sbt base.

**A. Clean compile:**
1. Time `Compile/compile` and `Test/compile` (Gatling is part of `Test`).
2. Peak heap after GC, from `-Xlog:gc*`.
3. The lowest passing `-Xmx`: 2048m first, then 2560m and 3g.
4. Harness **plus one package** at a time (controllers, db, services, views, gatling, other).
5. `-Vstatistics`; `-Yprofile-enabled -Yprofile-trace:<file>` per compilation unit; scalac-profiling
   for implicit searches (H2).

This answers where the heap goes: specs2 specs, Gatling, or Twirl, routes and the main code.

**B. Incremental compile.** Edit one example in `views.HelpLinksSpec` and one in
`MutationAuthorizationSpec`; edit a non-API line in `controllers.Secured`; make an API change to
`db.scalikejdbc.Round`. Record the time and the number of files recompiled.

**C. Run time:**
- `testOnly` subsets: DB (`db.scalikejdbc.*`), app (10 controller specs) and pure;
- `jsTest` alone;
- the container's start-to-ready time;
- JVM fork and discovery;
- Play app starts;
- one non-`sequential` DB spec, as is and made `sequential`.

**D. Pilot:**
- *Heap* is dominated by classpath loading on a few files, so port **one whole package** (about 40
  files, e.g. `db/scalikejdbc`) to each variant.
- *Time and ergonomics* use 8 specs: `views.BsFormHelpersSpec`, `views.HelpLinksSpec`,
  `db.scalikejdbc.JurorImagesSpec`, `services.distribution.RoundDistributionJobSpec`,
  `controllers.RoundEditPageSpec`, `security.SecurityHeadersSpec`, `controllers.PasswordStorageSpec`
  and `controllers.MutationAuthorizationSpec`.
- Variants: ScalaTest with Matchers, ScalaTest assertions-only, MUnit. Each is compiled alone (a
  throwaway subproject, cold, then 5 warm compiles) against the specs2 originals, with and without
  §5.1's base classes.
- Example names and story tags are kept, and the silent-assertion guard is tried out (§4).

**E. Cheaper levers.** A and B are repeated after each of: §5.1 items 1–5, sbt 1.13.x, and test-JVM
heap 768m vs 1g.

**G. Test-only split (§5.4).** On a throwaway branch with 4–5 test modules compiled one at a time:
- the cold test compile's peak heap after GC, the lowest passing `-Xmx` and the time, against
  baseline A;
- B's incremental cases;
- a check that root `testOnly` and the full `test` find the same examples as today (4,186).

**F. Fresh worktree, time to green.** From `git worktree add` to `Test/compile` plus
`testOnly controllers.ContestFilesPageSpec`, measured with no cache, with the shared sbt 1 remote
cache, and later with sbt 2's disk cache.

**H. Two test runs side by side** from two worktrees (`agent-check.py --lock --slots 2`), each
against the same run alone:
- peak memory per run (sbt, the forked test JVM, the container) and the host's lowest
  `MemAvailable`;
- run time of each;
- the specs that measure time (the [slots plan](2026-12-04-sbt-run-slots.md), §4, lists them):
  any that fail only beside another run;
- whether the 1200 s and 1800 s limits (testing §8.1a) still hold.

Affected specs first, then the full suite twice. The slots' defaults were set before this, from
three runs side by side on 2026-12-10 (slots plan, §5 and §6: no fixed cap, the full suite shares
the lock); H checks them again on this plan's host.

**Duration.** A alone is about 50 cold compiles at about 3 min, so A–F take **2–3 days of slot
time** in idle batches, not half a day.

## 7. Decision criteria and the migration path

- **Run time** is no reason to migrate unless C shows the framework's overhead above 10 %; §2 bounds
  it under 2 %.
- **Migrate** only if all three hold:
  - the ported package needs ≥ 35 % less peak heap and the 8 specs ≥ 30 % less compile time than
    the specs2 originals *with base classes*;
  - with A's per-package shares, that is a ≥ 25 % saving on the whole test compile;
  - after E, the cold `Test/compile` still misses the target: passing at `-Xmx2g` with heap after
    GC ≤ 1.5 GB, and ≤ 150 s cold.
- **Incremental compiles (B):** a lever is worth keeping if it cuts the common case, editing one spec
  or a non-API main line, by ≥ 30 %, or brings it under 20 s.
- **MUnit over ScalaTest** only with ≥ 15 % more gain than ScalaTest assertions-only.
- **Test-only split** (G): adopt it if it reaches the target, or cuts the cold test compile's peak
  heap by ≥ 30 %, and finds the same 4,186 examples.
- **App module split** if A shows the main code, Twirl and routes, or the non-web tests as a large share
  and E misses the target.
- **Path, if migrating** (both frameworks run side by side; MUnit already does):
  1. a neutral `AutoRollback` loan fixture;
  2. new specs in the new framework;
  3. one package per PR, converter script first, names and tags kept, the scoped silent-assertion
     guard on from the first PR;
  4. a guard against `import org.specs2` in finished packages;
  5. specs2 removed last;
  6. testing practices §1–§2 updated alongside.
- **Review cost:** about 10 port PRs, each with a full review and thread cycle, are part of the
  effort figure. JUnit XML (CI) and Allure (browser tests only) are framework-neutral.

## 8. Recommended order (default)

1. §0's docs fix now.
2. Stage-2 baseline (A–C) on master, so later gains are attributed; C includes §5.5's split of the
   run time, which picks its run-time lever (Q10).
3. §5.1, then sbt 1.13.x, then the shared sbt 1 remote cache (F), each measured.
4. The test-only split (§5.4, G). It needs no app refactoring and may reach §7's target alone.
5. The pilot (D), only if the target is still missed; then the decision by §7.
6. The app module split only if still needed, or for its architecture. The untangling can start
   earlier as ordinary refactoring.
7. sbt 2 after Play 3.1 is final and two weeks old, with Gatling upgraded.

## 9. Questions for the maintainer: decided as the recommended defaults (2026-12-03)

Each question's *Default* below is the decision.

- **Q1.** Raise CI's sbt heap from 2g? *Default: no, while CI passes; revisit after A3.*
- **Q2.** Is §7's target (pass at 2g, ≤ 150 s cold) right? *Default: yes.*
- **Q3.** May stage 2 take the heavy-run slot for 2–3 days of idle batches? *Default: yes, one
  part (A–G) per idle window.* (Since 2026-12-04 that is the sbt lock held alone; the heavy-run
  slot is gone: §6's first condition.)
- **Q4.** May §5.1 items 1–3 go ahead before the framework decision? *Default: yes, one PR after
  baseline A.*
- **Q5.** If migrating, to what? *Default: ScalaTest `AnyWordSpec` assertions-only, unless MUnit
  wins by §7's margin.*
- **Q6.** Is the app module split wanted for architecture regardless? *Default: no; decide after stage
  2.*
- **Q7.** Adopt sbt 1's remote cache in a shared local folder? *Default: yes, if F halves a fresh
  worktree's time to green.*
- **Q8.** sbt 2? *Default: track it; spike when Play 3.1.0 is final.*
- **Q9.** Split only the test sources (§5.4) before any framework pilot or app split? *Default: yes:
  measure it in G right after the cheap fixes. If G meets §7, adopt it, with the grouping by
  imports, and skip the pilot.*
- **Q10.** Which of §5.5's run-time levers to try first, instead of database mocks for services?
  *Default: measure first (§5.5 item 1, with §6 C); the server is tuned already. The next change
  follows the measurement: targeted truncation (item 2) if `truncateAll` is a large share, parallel
  forks (item 4) if the queries and app starts are; extracting pure logic (item 3) goes on as
  ordinary refactoring when a service is touched.*

## Sources (accessed 2026-11-30)

- Artima, "How the Use of Scala's Features Affects Compile Time", 2013-02-12:
  https://www.artima.com/articles/how-the-use-of-scalas-features-affects-compile-time
- Maven Central listings for the versions and dates above (specs2, ScalaTest, MUnit,
  scalatestplus-play, sbt, and the plugins' `_sbt2_3` artifacts).
- scalatestplus-play: https://github.com/playframework/scalatestplus-play
- sbt 2 caching and changes: https://www.scala-sbt.org/2.x/docs/en/concepts/caching.html,
  https://www.scala-sbt.org/2.x/docs/en/changes/sbt-2.0-change-summary.html
- MUnit in the Scala Toolkit: https://docs.scala-lang.org/toolkit/testing-intro.html
- Local, not committed: dep-sources (play-specs2 3.0.7, specs2 4.20.9), CI run 46406256002's JUnit
  XML, and agent-check logs of 2026-11-30.
