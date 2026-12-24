# Test build cost: specs2 vs ScalaTest vs MUnit, a module split, and sbt caching

Status: stage 1 (static reading, counting and research) done; stage 2's baseline (A–C on master
`c24f5924`, §8 step 2) measured on 2026-12-15, results in §10; §8 step 3 under way: §5.1's first three fixes measured in §11 (the
base classes pass 2048m; the sampled live heap, median 1,567 MB, is still 67 MB over the 1.5 GB target); Q10's run-time lever,
`parallel-forks`, built and measured in §12; sbt 1.13 measured in §13 (2026-12-18, on 1.13.2: no change in compile time, heap or the suite; shipped as 1.13.1, and as 1.13.2 since #584); the shared remote cache in §14 (2026-12-18: a fresh worktree's time to green 155 s → 38 s, adopted by Q7) (3 forks: a full run 971 s → 401 s locally, CI's `test` 824 s → 454 s); where a run's time goes, by activity, and the forks' memory and lambda classes in §12's last subsections (2026-12-16); the lambda-class questions (`memory-criterion`, `recycled-forks`, `fourth-fork`, `by-value-rewrite`, `junit-target`) decided by the maintainer on 2026-12-16, in §12. The isolation plan's run levers (the container's own address, `SET autocommit`, AppCDS, 4–6 forks) measured in §12's "Run levers (2026-12-17)", its questions decided by the maintainer on 2026-12-17 as recommended (5 forks for a run alone on the lock, the container's own address on Linux: each its own PR; the container's address done in #449). **Decided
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

**On sbt 1.x.** The build was on 1.9.6; the latest was 1.13.1 (2026-10-28). The upgrade costs about
0.5 day and brings a newer Zinc. *Done in #498:* sbt 1.13.1 (2026-10-28), measured in §13 on 1.13.2 (2026-12-07), a patch release apart; sbt 1.13.2 in #584 (2026-12-23, §13's "On 1.13.2"). sbt 1's experimental remote cache (`pushRemoteCache`/
`pullRemoteCache`) can keep `Compile`/`Test` outputs in a local folder shared by the worktrees, set by
a system property and never a path in the repository. A fresh worktree might then skip most of its
~3 min, ~2.5 GB cold compile. *Built and measured 2026-12-18 (§14, #502).* CI's `disk-cache: false` stays: setup-sbt's sbt 2 cache did nothing on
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
4. **Parallel forks** (built as a container per fork, §12), each with its own schema in the one container: `testGrouping` into N JVMs,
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

**Questions for the maintainer, all decided** (word labels, [docs README](../README.md) §4):
- **shared-messages-api.** Should the test apps share one `MessagesApi`, instead of each loading
  the messages again (≈ 47 s a run, a few lines in the harness)? **Decided: yes (the maintainer,
  2026-12-15).** Done in #399 (`8aa23bd7`, `db.scalikejdbc.SharedMessages`):
  - the per-test apps and `ProductionFilters`' apps bind the shared app's `Langs` and
    `MessagesApi`, unless their config sets an i18n or session-cookie path, or their overrides
    bind their own;
  - measured alone on the lock, paired and interleaved, 40 pairs in two JVMs: an app build took
    432 ms (385–545) with its own messages and 217 ms (188–264) with the shared ones. The paired
    saving was **214 ms** (137–337), shared faster in 40 of 40 (log `20261215-151901-64261`);
  - about 243 builds share, so ≈ 52 s a run, about 5 % of §10's 993 s. The full suite
    (`20261215-154738-113125`, 5,544 tests, 0 failures) ran 1,010 s in sbt against §10's
    1,006 s: the saving is inside the run-to-run noise there. The 72 specs that build fresh apps
    went from 357 s to 325 s.
- **swappable-commons-source.** Should the shared app get a swappable `CommonsSource`, so that most
  of the 231 per-test apps go? **Decided (the maintainer, 2026-12-15), as recommended: after
  Q10's parallel forks, measured again then.** The per-test apps are ≈ 91 s (9 %) today, just
  under a 10 % bar, and forks spread them over JVMs.
- **compile-time-di.** Compile-time DI instead of Guice? **Decided: no (the maintainer,
  2026-12-15), as recommended:** not for test speed, since it saves about 1.5 % of a run (§10).
  Revisit only if compile-checked wiring is wanted for its own sake, or when the Scala 3 move
  rewrites the modules anyway; then manual wiring rather than macwire, with no macro cost on the
  compile.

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
- a check that root `testOnly` and the full `test` find the same examples as an unmodified `sbt test` on
  the same revision (5,539 on `c24f5924`, §10; 4,186 when this was written).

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
- **Run memory** (decided 2026-12-16, §12 "Lambda classes in the test JVMs"): a lever counts for
  the test run's memory if it cuts a 3-fork full run's peak (sbt, the forks and the containers) by
  ≥ 0.5 GB, or a fork JVM's peak by ≥ 150 MB, at ≤ 5 % more wall time, measured alone on the lock.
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
  heap by ≥ 30 %, and finds the same examples as an unmodified run on the same revision (§6 G).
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
3. §5.1, then sbt 1.13.x, then the shared sbt 1 remote cache (F), each measured. *sbt 1.13.1 done
   in #498 (§13, measured on 1.13.2), with Scala 2.13.18: no change in compile time or heap; the remote
   cache (F) is next. Follow-up: sbt 1.13.2 from 2026-12-21 or later, its own PR; done in #584.*
   *The shared remote cache done 2026-12-18 in #502 (§14): F's time to green 155 s → 38 s, adopted
   by Q7.*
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
  worktree's time to green.* **F (§14): 155 s → 38 s, so adopted** (#502).
- **Q8.** sbt 2? *Default: track it; spike when Play 3.1.0 is final.*
- **Q9.** Split only the test sources (§5.4) before any framework pilot or app split? *Default: yes:
  measure it in G right after the cheap fixes. If G meets §7, adopt it, with the grouping by
  imports, and skip the pilot.*
- **Q10.** Which of §5.5's run-time levers to try first, instead of database mocks for services?
  *Default: measure first (§5.5 item 1, with §6 C); the server is tuned already. The next change
  follows the measurement: targeted truncation (item 2) if `truncateAll` is a large share, parallel
  forks (item 4) if the queries and app starts are; extracting pure logic (item 3) goes on as
  ordinary refactoring when a service is touched.*

## 10. Stage-2 baseline results (A–C on master, 2026-12-15)

**What was measured.** Master `c24f5924` (#394), in a fresh worktree. Host: Linux 6.8, 12 cores,
62 GB RAM, 48–50 GB available before each run; no Defender, not a laptop. The 1-minute load at a
run's start was 0.6–11, the tail of the run before it (runs went back to back under the lock).
JDK: OpenJDK 17.0.21.1 (the distribution's build, not Temurin 17.0.9), passed with
`-java-home`; sbt 1.9.6 (the build) through launcher 1.12.11; G1 (the default); Docker 29.9;
`mariadb:10.6.22`. Every run went through `agent-check.py --lock --exclusive` and was alone:
98 runs, about 98 minutes under the lock, no wait. The commands were

```bash
python3 scripts/agent-check.py --lock --exclusive --timeout <s> -- env -u COMMONS_USER -u COMMONS_PASSWORD \
  -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -java-home <jdk17> -J-Xmx<heap> -J-Dfile.encoding=UTF-8 \
  -J-Xlog:gc*:file=<gc log outside target/>:uptime,level,tags [-Dsbt.global.base=<empty dir>] \
  'set Test / javaOptions ++= Seq("-Xmx768m", "-Dfile.encoding=UTF-8")' [throwaway set …] <tasks>
```

plus one `update Test/update flow/Test/update` before anything was timed. A *cold* run deleted
`target/scala-2.13`, `project/target` and also `flow/target/scala-2.13` (the `flow` module came
after §6 was written; a cold compile without it would reuse its classes). Times are sbt's
`Total time` of each task, medians of 3 with min–max unless one run is named. "Live" is the heap
after a full GC: in A3 the full GC G1 ran itself at the ceiling; in A4 a `jcmd GC.run` every 3 s
(sampled, so a lower bound, and those runs are slower). G1's "max heap after any GC" at `-Xmx3g`
is not a live figure: it follows the ceiling (2.5–2.7 GB in every 3g run). The driver scripts,
CSVs, GC logs and traces stay local, outside the repository.

**Global sbt plugins.** `~/.sbt/1.0/plugins` on this host holds no `.sbt` file, only a leftover
`project/` and `target/`. The empty global base made no difference: 1–2 s, within the spread.

### A1–A3: clean compile

| `-Xmx`, global base | `Compile/compile` | `Test/compile` | whole run (wall) | result |
|---|---:|---:|---:|---|
| 3g, default | 44 s (43–44) | 90 s (90–91) | 147 s (146–149) | 3 of 3 passed |
| 3g, empty | 45 s (44–45) | 92 s (92–92) | 151 s (150–155) | 3 of 3 passed |
| 2560m, empty | 45 s (44–46) | 95 s (91–123) | 155 s (147–181) | 3 of 3 passed; one full GC each, live 2,195–2,228 MB after it |
| 2304m, empty (one run) | 56 s | 128 s | 198 s | passed; 3 full GCs, live 2,224 MB |
| 2048m, empty (one run) | 46 s | — | 219 s | **`OutOfMemoryError`** in `Test/compile` (549 sources), after about 100 full GCs at 92–99 % of the time in GC |

- The cold compile has 1,077 sources: the build definition (1), `flow` (14), the app (496 Scala
  sources with the generated Twirl and routes, and 1 Java), `flow`'s tests (16) and the tests
  (549, Gatling included). Test sources are now about 138k lines (§1 counted ~99k).
- **Peak live heap of the cold test compile: about 2.2 GB** (2,195–2,228 MB after the full GC
  at 2560m; 2,038 MB sampled). §7's target is ≤ 1.5 GB.
- **The lowest passing `-Xmx` of 2048m, 2560m and 3g is 2560m** (3 of 3). 2304m passed once,
  at 128 s, close to the edge. 2048m fails on this host, so §0's documented 3g stays. CI's
  test jobs now start sbt at `-J-Xmx3g` (`ci.yml`), so §0's "CI passes at 2g" is out of date.
- Logs (A1, default base): `20261215-114136-78080`, `20261215-114637-81592`,
  `20261215-115135-83489`; (empty base): `20261215-114403-80547`, `20261215-114905-82384`,
  `20261215-115405-84511`; A3: 2048m `20261215-115710-86224`; 2560m `20261215-120107-87242`,
  `20261215-120540-88981`, `20261215-120807-89813`; 2304m `20261215-121108-92248`.

### A4: harness plus one package

The harness is every test source that isn't a `*Spec.scala`, outside `test/gatling/`. That is 53
files, among them the query-plan tools, the stress harness and the JMH benchmarks. Two more files
are added because specs of another package use them: `db.UsersPasswordNullableMigrationSpec`
(from a controllers spec) and `gatling/setup/HeapWatcher` (from `services.imports.ImportScaleSpec`).
A package's set is its specs; "gatling" is `test/gatling/`; "other" is api, deployment,
graphql, modules, org, plans, security, stress and the top level. Each run compiled the tests
cold in its own JVM, against the app already compiled. A throwaway
`set Test / unmanagedSources / excludeFilter := …` picked the files. The time is from runs
without sampling, live from runs with it. "Main" is a cold `Compile/compile` alone.

| Set | Sources (with the harness's 57) | Test lines (the set's own) | `Test/compile` | Live (sampled) | Over the harness: time, live |
|---|---:|---:|---:|---:|---|
| harness alone | 57 | ~6k | 14 s | 280 MB | — |
| + controllers | 253 | 72k | 73 s | 1,347 MB | +59 s, +1,067 MB |
| + services | 138 | 26k | 35 s | 526 MB | +21 s, +246 MB |
| + db | 136 | 13k | 25 s | 405 MB | +11 s, +125 MB |
| + views | 103 | 6k | 21 s | 394 MB | +7 s, +114 MB |
| + other | 110 | 9k | 32 s | 389 MB | +18 s, +109 MB |
| + gatling | 94 | 6k | 21 s | 315 MB | +7 s, +35 MB |
| all tests | 549 | 138k | 107 s (90–92 s after the app in one JVM, A1) | 2,038 MB (≥ 2.2 GB, A3) | |
| main (`Compile/compile`) | 511 | — | 43 s | 597 MB | |

- **The heap is in the specs2 specs, mostly the controllers.** The increments add up to the
  whole: 280 + 1,696 MB against 2,038 MB sampled. Controllers are 63 % of the increments and
  52 % of the test lines. Per thousand lines: views 19 MB, controllers 15, other 12, db and
  services 10, Gatling 5.
- **Gatling is about 2 % of the heap** (+35 of the 1,696 MB of increments) and, by A5's trace,
  2 % of the time; by A4's runs its +7 s is about 6 % of the 107 s. Moving it out (§5.1 item 3)
  is tidy, but no lever for the target.
- **The app's code, Twirl and routes compile in their own task:** 43 s, about 0.6 GB live. In
  the test compile they are a classpath, which the harness-only run puts at about 280 MB with
  the harness. They are not the test compile's peak.
- One run each was enough: no two packages are close.
- Logs (unsampled time, then sampled heap): harness `20261215-122935-121015`,
  `20261215-122248-110201`; controllers `20261215-122957-121826`, `20261215-122309-110959`; db
  `20261215-123116-122799`, `20261215-122434-112589`; services `20261215-123148-123467`,
  `20261215-122506-113537`; views `20261215-123229-124209`, `20261215-122548-114522`; gatling
  `20261215-123257-124925`, `20261215-122620-115780`; other `20261215-123324-125915`,
  `20261215-122643-116580`; all `20261215-123404-127313`, `20261215-122713-117435`; main
  `20261215-123714-130054`, `20261215-123616-129141`. A first round without the two shared files
  failed to compile in controllers and services, so it isn't used.

### A5: profiled cold `Test/compile`

One run with `-Vstatistics -Yprofile-enabled -Yprofile-trace:<file>` on `Test / scalacOptions`
(both work on 2.13.17; the trace was 322 MB): 115 s, scalac's own total 110.8 s. Log
`20261215-123810-130605`.

| Phase | Time | Share |
|---|---:|---:|
| typer | 44.2 s | 40 % |
| xsbt-api (Zinc's API extraction) | 11.2 s | 10 % |
| uncurry | 8.2 s | 7 % |
| erasure | 8.0 s | 7 % |
| mixin | 8.0 s | 7 % |
| jvm | 8.0 s | 7 % |
| fields | 4.1 s | 4 % |
| all others | 19.1 s | 17 % |

- **Implicit search: 18.3 s, 16.5 % of the compile** (41 % of typer), from 215,058 searches.
  Of the outermost searches, 13.8 s (152,451 searches) are implicit *views*, the conversions
  behind `a === b`, `x must …` and `and`. That is H2, about 12 % of the test compile. Other costs:
  `AsExecution` 2.2 s, `Map` 0.4 s, `DBSession` 0.3 s, `Timeout` 0.3 s.
  *Corrected 2026-12-16:* the views are not all of H2. A specs2 check costs 0.7–1.0 ms more to
  compile than the same check in ScalaTest, MUnit or JUnit, in typer and in the later phases: 15–26
  s of the cold test compile, about twice the views ("Lambda classes in the test JVMs", §12,
  "specs2's share of the test compile, per check").
- scalac-profiling 1.2.2 (`-Xplugin:` with the published `_2.13.17` jar, on the command line) ran
  in a second profiled compile: 123 s, close to the 3g ceiling (log `20261215-124011-131847`).
  It counts 180,990 search firings. About 57 % of them are specs2's assertion machinery:
  - views to `===` 13 %, to `and` 12 % and to `must` 9 %;
  - `MatchResult` 7 %, `Diffable` 4 %, `AsResult` 3 %, views to `in` 3 %, `AsExecution` 3 %;
  - `ValueCheck` and `ImplicitParam` 2 % each.
- **Trait mixins (H1):** `mixin` 7 %, `fields` 4 % and most of `xsbt-api`'s 10 % grow with the
  members inherited from `PlaySpecification` and specs2's traits. They are about a fifth of the
  compile, an upper bound for what §5.1's base classes can save.
- **By package, from the trace** (each file's time in all phases): controllers 59 %, services 14 %,
  other 8 %, db 8 %, views 5 %, Gatling 2 %, harness 2 %. No file dominates. The costliest units
  are the account and round controller specs (`AccountSearchSpec`, `AccountJoinSpec`,
  `AddFromContestSpec`, `RoundFilesDisqualifiedSpec`, `AccountInvitationSpec`), at 1.0–1.5 s each
  of 111 s.

### B: incremental compile

Each case: edit, `Test/compile` in a fresh sbt, revert, `Test/compile` again; 3 cycles, the
default global base, 3g. Edit and revert compiles took the same time. The times are sbt's task
time and the whole invocation, sbt's start included.

| Change | Recompiled | Task | Invocation |
|---|---|---:|---:|
| nothing (no-op `Test/compile`) | 0 | 3 s | 8 s |
| one example of `views.HelpLinksSpec` | 1 test file | 7 s (7–8) | 13 s |
| one example of `controllers.MutationAuthorizationSpec` | 1 test file | 10 s (10–11) | 16 s (15–16) |
| a non-API line in `controllers.Secured` (a JSON string in a method body) | 1 app file | 7 s (7–7) | 13 s |
| an API change in `db.scalikejdbc.Round`: `setActive` gets a parameter with a default | 1 app + 38 test files | 33 s (33–34) | 39 s |

- **The common cases are already under 20 s** (7–10 s of task, 13–16 s with sbt's start), so
  §7's second incremental clause (under 20 s) is met on master; a lever still counts there if it
  cuts the common case by ≥ 30 % (the first clause). Only an API change to a widely used DAO
  costs half a minute.
- The first API change tried, a parameter on `Round.findByContest`, doesn't compile:
  `RoundRepo` declares it. `setActive` (50 files name it) was used instead.
- Logs: help `20261215-124544-135473` … `20261215-124649-138506`; mutation
  `20261215-124701-139112` … `20261215-124821-142220`; Secured `20261215-124836-142839` …
  `20261215-124941-145864`; Round `20261215-125102-149738` … `20261215-125416-153547`.

### C: run time

A throwaway timing patch, never committed and reverted after, measured the run. It wrapped:
- `SharedTestDb`'s container start, the migrations and `truncateAll`;
- `SharedPlayApp`'s build and `truncateAll`;
- `PlayTestDb`'s per-test app build and stop.

A module in `play.modules.enabled` counted every Play app build in the test JVM. specs2's
`Finished in` lines give each spec's time. sbt's JUnit XML records only the examples' own time,
without `BeforeAll` or app builds, so it isn't used for times here.

| Run | Task | Test JVM | Split |
|---|---:|---:|---|
| `testOnly views.BsFormHelpersSpec` (pure, 35 examples) | 6 s (6–6) | — | spec 2.4 s: **JVM fork, discovery and exit ≈ 3.6 s** |
| `testOnly no.such.Spec` (one run) | 2 s | none | sbt's test task without a fork |
| `jsTest` alone | 9 s (8–13) | — | the first run includes the `npm ci` check |
| `testOnly db.scalikejdbc.*` (405 tests by sbt: 381 specs2 examples and the MUnit suites) | 44 s (44–49) | 40.8 s | truncateAll 349 calls, **8.6 s (21 %)**; container and migrations 5.3 s (13 %); the shared app 2.2 s (5 %); the rest ≈ 25 s (61 %) |
| 10 controller specs¹ (334 examples) | 98 s (98–99) | 95.4 s | truncateAll 330 calls, **8.8 s (9 %)**; app builds 37, **≥ 16 s (17 %)**: 34 per-test apps 13.8 s and the shared one 2.2 s (2 more untimed); container and migrations 5.2 s (5 %); the rest ≈ 65 s (68 %) |
| the pure specs² (132 specs, 1,398 examples; one run) | 85 s | — | `LocalImageCacheServiceSpec` 27.5 s and `ProvidersSpec` 26.4 s; the other 130 specs 26 s |
| full `sbt test` (one run, with the patch) | 1,006 s | 993 s | below |

¹ `RoundJurorsPageSpec`, `OAuthControllerSpec`, `RoundListCsvSpec`, `RoundsFilterSpec`,
`AccountJoinSpec`, `ImageProxyControllerSpec`, `RoundEditPageSpec`, `PasswordStorageSpec`,
`MutationAuthorizationSpec`, `ContestFilesPageSpec`.
² Specs whose source names no database or app harness; `views.HeadingsViewSpec` is among them
and errs when run alone (notes below).

- **The container's start to ready: 4.06 s (3.90–4.21, n = 15); the migrations 1.16 s
  (1.12–1.19).** Once per test JVM.
- **Sequential or not:** `db.scalikejdbc.ImageDbNewDbSpec` (28 examples, not `sequential`) took
  6.95 s (6.83–6.99) as is and 6.80 s (6.74–6.87) with `sequential` added (interleaved runs, a
  temporary edit, reverted). specs2's concurrency within a spec gains nothing there.

**The full run** (log `20261215-130915-184837`): sbt counted 5,540 tests (9 skipped, 1 pending):
master's 5,539 and the one example of the throwaway timing spec below. Then Jest's 795. The forked JVM ran 993 s, and the specs' own
`Finished in` add up to 947 s.

| Part | Time | Share of the JVM's 993 s |
|---|---:|---:|
| `SharedTestDb.truncateAll` + `SharedPlayApp.truncateAll`: 4,124 calls, 25.8 ms each | 106.5 s | **10.7 %** |
| Play app builds: 249 (231 per-test 90.8 s, the shared one 2.2 s, 17 by specs' own builders ≈ 7.5 s) | ≈ 100 s | **≈ 10 %** |
| the container and the migrations | 5.2 s | 0.5 % |
| outside the specs: fork, discovery, MUnit, exit | ≈ 46 s | 4.6 % |
| the rest, inside the specs: the examples' own work (queries, requests, rendering, fixtures; not split further) and the timing spec's ≈ 4 s | ≈ 735 s | **≈ 74 %** |

**Q10's answer: the examples' own work and the app starts, not `truncateAll`.** The examples'
work (queries, requests, rendering, fixtures) was not split further, so "the queries" in Q10's
wording stands for that unsplit remainder.
- `truncateAll` is about a tenth of the run, close to §5.5's bound of ~100 s. Targeted truncation
  (§5.5 item 2) can save at most that, about 1.8 minutes of 17.
- The examples' own work, run one spec after another in one JVM, is three quarters of the run.
  App builds are another tenth.
- So by Q10's rule, **parallel forks (§5.5 item 4) come next**. Targeted truncation is a cheap
  second, bounded at ~11 %.
- The framework's overhead was not measured across the suite. The 130 pure specs without I/O
  take 26 s in all, framework and their own logic together, under 3 % of the run; that bounds
  it only in those specs. In the database and app specs the framework's share per example is
  not separated from the examples' work, so §7's 10 % run-time clause is not shown here (§2's
  estimate of under 2 % is not contradicted).

Logs: one spec `20261215-125626-158164`, `20261215-125638-158902`, `20261215-125651-159591`;
none `20261215-125703-160272`; jsTest `20261215-125711-160864`, `20261215-125729-161444`,
`20261215-125743-161889`; db `20261215-125954-169714`, `20261215-130406-175949`,
`20261215-130640-180387`; controllers `20261215-130050-171377`, `20261215-130456-177549`,
`20261215-130730-182000`; pure `20261215-130234-174202`; ImageDbNewDbSpec as is
`20261215-125757-162341`, `20261215-125853-166006`, `20261215-125915-167254`, sequential
`20261215-125814-163534`, `20261215-125836-164790`, `20261215-125932-168467`.

### App start: Guice share

A throwaway spec built a Play app the way `testDbApp`'s per-test path does it (a
`GuiceApplicationBuilder` with the shared container's settings), 9 times in one JVM, in 3 JVMs. It
split each build into three steps:
- `applicationModule()`: loading the configuration and the modules;
- `Guice.createInjector`: the bindings and the eager singletons;
- `instanceOf[Application]`: the rest of the graph.

A Guice `ProvisionListener` took each provision's self time (its own time less its dependencies').
The provision self times are the components' own work. What is left of a step is Guice's own
(binding, reflection, and on the first start class loading). Logs `20261215-125532-155223`,
`20261215-125604-156732`; the third JVM was the full run.

| Step | Warm start (median of 25, min–max) | First start in a JVM (2 runs) |
|---|---:|---:|
| whole build | 439 ms (363–482) | 2,224 / 2,211 ms |
| configuration and modules | 31 ms (7–60) | 195 / 194 ms |
| `createInjector` | 355 ms (326–388) | 1,955 / 1,936 ms |
| … of which the components' own work | 330 ms (314–353) | 621 / 621 ms |
| `instanceOf[Application]` | 50 ms (17–72) | 73 / 81 ms |
| … of which the components' own work | 49 ms | 70 / 78 ms |
| stop | 8 ms (5–14) | 29 / 22 ms |

- **Guice's own share of a warm start is about 25 ms in `createInjector`, under 1 ms in
  `instanceOf`, and part of the 31 ms of module loading: at most ~60 ms of 439 (≤ 14 %).** The
  rest is the components' own work, which compile-time DI would still do. Per warm start:
  - `MessagesApi` 182–191 ms, about 43 % (presumably loading the four `conf/messages.*` files on
    every build: an inference, not measured);
  - `PlayDBApiAdapter` 100 ms (ScalikeJDBC's pool for Play, a steady 100 ms);
  - the Pekko `ActorSystem` 40–50 ms;
  - `DatabaseMigrations`' check 31–48 ms.
- **The first start in a JVM takes 2.2 s,** about 1.3 s of it in `createInjector` outside any
  provision: Guice's first pass and class loading, once per JVM.
- **A full run builds 249 apps** (231 per-test apps through `testDbApp` with extra settings or
  `testDbAppWith`, the shared one, and 17 by specs' own builders), **about 100 s, 10 % of the
  run**.
- **Compile-time DI would save at most about 60 ms × 248 warm builds ≈ 15 s, plus part of the
  first start's 1.3 s: about 1.5 % of the run. Not worth a DI change for test speed.** Fewer
  per-test apps save more: each costs ~0.4 s, and 231 of them ≈ 91 s. So does a `MessagesApi`
  shared across test apps, ≈ 190 ms × 248 ≈ 47 s.

### Against §7, and notes for the maintainer

- **Target (§7, Q2): not met on master.** The cold `Test/compile` takes 90–92 s, under the 150 s
  limit, but it needs about 2.2 GB live: 2048m fails, 2560m is the lowest passing.
- **Where the heap goes (A4):** the specs2 specs, controllers about 60 % of heap and time. Not
  Gatling (≈ 2 % of heap, 2–6 % of time); not the app's code, Twirl and routes (their own 43 s, 0.6 GB compile).
  - §5.2's app split: not decidable before E. §7's criterion names the main code, Twirl and
    routes (not a large share: their own task) *or the non-web tests*: db, services, other and
    Gatling are about 30 % of the heap increments (515 of 1,696 MB) and 32 % of A5's trace.
  - §5.4's test-only split (G): its largest module, controllers with the harness, sampled 1,347 MB
    against 2,038 MB for all tests, about 34 % less. So G plausibly meets §7's second clause
    (a ≥ 30 % cut of the peak) on its own. To reach the target (the first clause, ≤ 1.5 GB at
    2g), 1.35 GB sampled (higher at the true peak) is at the edge: that clause needs §5.1's base
    classes with it, or the controller specs split in two.
- **H1 and H2 are both visible (A5):** implicit views for assertions are ≈ 12 % of the compile;
  `mixin` + `fields` + `xsbt-api` ≈ 21 %. D, if it runs, has these to beat.
  *Corrected 2026-12-16:* H2 is larger than the views: specs2's checks cost 15–26 s, 20–35 % of
  today's 75 s cold test compile (§12, "specs2's share of the test compile, per check").
- **Incremental (B):** the common cases are under 20 s already, so §7's second clause is met; a
  lever is kept for B only if it cuts them by ≥ 30 % (the first clause).
- **Run time (C):** parallel forks next (Q10), then targeted truncation; fewer per-test Play apps is
  worth a look (≈ 91 s); compile-time DI is not (≈ 1.5 %).
- **Outside this batch:**
  - `views.HeadingsViewSpec` ("have its title as its one h1 …") errs with "Connection pool is not
    yet initialized" when run without a database spec before it in the JVM: an order dependency.
    A template reads a DAO (CLAUDE.md lists `navbar`), and the spec doesn't start
    `SharedTestDb`. Seen in the pure run (`20261215-130234-174202`); the full run passes.
  - The suite has grown since §1 and §2: 5,539 tests (4,186 then), 549 test sources (about 455).
  - The app-build counter's 258 in the full run is the 249 builds of the suite plus the throwaway
    timing spec's 9.
  - `RoundRepo` (a trait the app binds) pins `Round.findByContest`'s signature, so B's API case
    should name `setActive` in any repeat.

## 11. §5.1 results: munit-1, base-classes, gatling-config (2026-12-15)

**What was measured.** §5.1's first three fixes (Q4), one commit each, measured cumulatively:
- `munit-1`: MUnit 0.7.29 → 1.3.6. The unused test libraries the item also named went with #293.
- `base-classes`: `testkit.AppSpec` (`PlaySpecification`), `AppDbSpec` (`AppSpec` with
  `PlayTestDb`, `sequential`) and `DbSpec` (`Specification` with `TestDb`, `BeforeAll` →
  `SharedTestDb.init()`, `BeforeEach` → `SharedTestDb.truncateAll()`, `sequential`); 294 specs
  moved onto them by script (testing practices §1.4). The 197 that mixed in `PlaySpecification`
  now inherit it once.
- `gatling-config`: the 8 simulations and `ReviewDistribute` (9 sources) compile in the `Gatling`
  configuration instead of `Test`.

The parts are §10's: `cold-compile` (A1: cold `Compile/compile` and `Test/compile` at 3g, the
default global base), `live-heap` (A2: a test-only cold `Test/compile`, empty global base, a
`jcmd GC.run` every 3 s, so a lower bound, as §10's A4), `lowest-heap` (A3: does 2048m pass, 3 of
3; stopped at the first failure) and `incremental` (B's four cases, 3 edit and 3 revert compiles
each). Host, JDK, sbt, flags, commands and cold deletions as §10; every run alone under
`agent-check.py --lock --exclusive`.

**Paired with the base.** At the start another project's sbt ran on the host, and an unpaired cold
compile took 53 | 102 s against §10's 44 | 90 s. So every `cold-compile` and `incremental` run of an
item was paired with the same run on an unmodified worktree of `c24f5924` (§10's revision),
alternating base and item. The base's `live-heap` was measured again (3 runs). Each figure is the
median of 3 (`incremental`: of 6), with min–max.

**`live-heap` and `lowest-heap` were not paired.** The base's `live-heap` runs (14:00, 14:51,
14:53) were not interleaved with `base-classes`' (16:41–16:46) or `gatling-config`'s (18:29–18:34);
only `munit-1`'s (14:56–15:00) followed the base's directly. So the heap's change between columns
carries the host's drift over those hours, which the paired `cold-compile` runs do not. The two
1,591 MB of `base-classes` are two runs (1 and 3) with the same sampled maximum; run 2 had 1,751.

The columns are the branch's commits: base `c24f5924`, `munit-1` `85bd94d7`, `base-classes`
`113e91f5`, `gatling-config` `a76f84ab`.

| Part | base `c24f5924` | `munit-1` `85bd94d7` | + `base-classes` `113e91f5` | + `gatling-config` `a76f84ab` |
|---|---:|---:|---:|---:|
| test sources | 549 | 549 | 551 | 542 |
| `cold-compile`: `Test/compile`, item (its paired base) | — | 91 s (88–94) (base 92, 90–95) | **75 s (75–76)** (base 88, 88–88) | **74 s (73–75)** (base 88, 87–89) |
| `cold-compile`: `Compile/compile` | 43–45 s | 45 s (42–45) | 43 s (42–44) | 42 s (42–43) |
| `live-heap` (sampled) | 2,029 MB (2,004–2,093) | 2,073 MB (2,039–2,252)¹ | **1,591 MB (1,591–1,751)** | **1,567 MB (1,490–1,596)** |
| `lowest-heap`: 2048m | out of memory (§10) | out of memory | **passes 3 of 3**, `Test/compile` 75–76 s, one full GC each | **passes 3 of 3**, 73–74 s, one full GC each |
| `incremental`: one example of `HelpLinksSpec` | 7 s | 7.5 s (base 7) | 7 s (base 7) | 7 s (base 7) |
| `incremental`: one example of `MutationAuthorizationSpec` | 10–11 s | 12.5 s (base 11) | 10 s (base 10) | 10 s (base 10) |
| `incremental`: a non-API line in `Secured` | 7–9.5 s | 8 s (base 9.5) | 7 s (base 7) | 7 s (base 7) |
| `incremental`: an API change in `Round` (39 files) | 32–34 s | 34.5 s (base 34) | 30.5 s (base 32) | 30 s (base 33) |

¹ The first of the three also compiled `flow`'s 16 test sources in the same JVM (a fresh
worktree): 2,252 MB; the other two 2,073 and 2,039 MB.

- **`munit-1` changes nothing measurable,** as expected: three suites, 29 tests.
- **`base-classes` is the lever: −13 s (−15 %) of the cold test compile (paired), −438 MB (−22 %)
  of the sampled live heap (not paired, see above), and 2048m passes,** where it failed on master.
  H1 is confirmed. The cut is about
  three quarters of the upper bound §10's profile (A5) put on the trait members' phases (`mixin` + `fields` +
  `xsbt-api` ≈ 21 %). In the first 2048m run, the one full GC came mid-compile and left
  1,666 MB; in the other two it came after the compile.
- **`gatling-config` adds about 1 s and 24 MB,** within the spread, as §10 predicted (≈ 2 % of
  the heap). It is kept for tidiness, since it is not invasive:
  - Only the simulations moved. `test/gatling/setup/` stays in `Test`: the browser tests' fixture
    server, the benchmarks, two specs of `sbt test` (`CommonsFileUrlSpec`, `DocsPhotosSpec`), and
    `HeapWatcher`, which `ImportScaleSpec` uses. `GatlingSmokeSpec`, in `test/gatling/`, stays in
    `Test` too.
  - The Gatling libraries stay in `Test`, so `Test/dependencyClasspath` is unchanged.
  - `Gatling/definedTestNames` finds the 8 simulations, each forked with the test config, and
    `ci.yml` runs `Gatling/compile`.
  - The results still go to `target/gatling/`, where `scripts/gatling-stats.py` reads them:
    `Gatling/target` is `target/gatling` and the Gatling framework's `-rf` points there, as
    before. `Gatling/sourceDirectory` and `Gatling/resourceDirectory` now have `configSettings`'
    defaults under `src/gatling/`, which nothing reads (the sources are set to
    `test/gatling/simulations/`, the resources to none).
  - The commented-out attempt in `build.sbt` had failed because the configuration had no
    compile of its own; it now has one (`Defaults.configSettings`).
  - No simulation was run (each needs the 38k-file fixture and the lock alone).
- **`incremental`:** no lever cuts the common cases by ≥ 30 % (§7's first clause); they were and
  stay under 20 s (the second). The API change in `Round` is 2–3 s (≈ 8 %) faster with the base
  classes.

**Against §7's target (Q2: passing at 2g, live heap after GC ≤ 1.5 GB, cold ≤ 150 s):** two of
three clauses now hold. 2048m passes 3 of 3, and the cold test compile takes 74 s. The live heap is
**not met:** the sampled median is 1,567 MB (1,490–1,596; a lower bound), 67 MB over the 1.5 GB
target, with one of three runs (1,490 MB) under it. Separately, the heap after the one mid-compile
full GC of a 2048m run (`base-classes`' run 1) was 1,666 MB. So §8 goes on:
- sbt 1.13.x and F;
- then G. Its largest module, the controllers with the harness, sampled 1,347 MB on master (§10),
  before the base classes cut about a fifth of the heap.

The pilot (D) now has the base-class figures to beat (§7: "with base classes").

**Correctness.**
- Full suite on `a76f84ab` (the three commits): 5,539 tests, 0 failed, 9 skipped, 1 pending. The
  same tests and skips per suite as §10's full run on `c24f5924` (`junitdiff.py` over the JUnit
  XML; only §10's throwaway timing spec differs). Log `20261215-175229-192053`.
- The same check after `base-classes` alone: log `20261215-150640-40610`.
- `testOnly security.*`: 71 passed (`20261215-181143-204331`).
- After merging master (#395–#401), log `20261215-194013-243656`:
  - 5,545 tests, 0 failed, 9 skipped, 1 pending: §10's 5,539 plus #399's `SharedMessagesSpec` (6);
    every other suite as in §10;
  - `security.*` 71 passed.

**For the maintainer.** §0 says the documented 3g drops to 2048m once it passes. It now passes 3 of
3, but with one full GC per run, a sampled live heap of 1,490–1,751 MB and 1,666 MB after the one
mid-compile full GC, of 2 GB, so there is little margin. This batch
leaves CLAUDE.md's `-Xmx3g` as it is. A docs change to 2048m (CLAUDE.md, CONTRIBUTING.md, workflow
§4.7) is the maintainer's call; G, if adopted, widens the margin. **Decided (the maintainer,
2026-12-15): keep `-Xmx3g` for now;** look again when a later step (G) widens the margin.

**Lock time:** 191 measurement runs alone under the lock, about 142 minutes, with 45 s between
runs from `base-classes`' runs on, so that other builders' waiters got in. Plus four full-suite and check
runs that shared the lock.

**Logs** (bare stamps; the CSV, GC logs and driver scripts stay local):
- `cold-compile`:
  - base with `munit-1`: `20261215-134546-217142`, `20261215-135055-223940`,
    `20261215-135555-226957`; `munit-1`: `20261215-134822-219222`, `20261215-135325-225464`,
    `20261215-135821-228437`;
  - base with `base-classes`: `20261215-162309-147400`, `20261215-162914-148761`,
    `20261215-163521-150140`; `base-classes`: `20261215-162618-148086`,
    `20261215-163224-149423`, `20261215-163830-150807`;
  - base with `gatling-config`: `20261215-175500-194059`, `20261215-181732-206793`,
    `20261215-182338-208377`; `gatling-config`: `20261215-181439-206085`,
    `20261215-182044-207709`, `20261215-182647-209014`.
- `live-heap`:
  - base: `20261215-140045-229860`, `20261215-145121-25014`, `20261215-145359-28417`;
  - `munit-1`: `20261215-145637-32989`, `20261215-145851-34854`, `20261215-150052-36677`;
  - `base-classes`: `20261215-164124-151448`, `20261215-164401-152762`, `20261215-164631-153976`;
  - `gatling-config`: `20261215-182943-209659`, `20261215-183221-210943`,
    `20261215-183448-212226`.
- `lowest-heap`:
  - `munit-1`: `20261215-150255-38646`;
  - `base-classes`: `20261215-164902-155243`, `20261215-165157-155870`, `20261215-165453-156522`;
  - `gatling-config`: `20261215-183715-213449`, `20261215-184010-214068`,
    `20261215-184305-214699`.
- `incremental` (base and item alternating), from–to:
  - `munit-1`: `20261215-150831-41409` … `20261215-162126-146779`;
  - `base-classes`: `20261215-165945-158270` … `20261215-175028-190996`;
  - `gatling-config`: `20261215-184754-216415` … `20261215-193812-242979`.

## 12. Parallel forks: results (2026-12-15)

§5.5's `parallel-forks` (item 4), next by Q10's rule after §10 (the maintainer, 2026-12-03). Branch
`cleanup/test-parallel-forks`, on master `8b3042f7` (#399). #402 (§11's base classes) was still
in review, so this was built and measured without it; after #402 merged, the branch merged master
and was checked again ("After merging #402", below).

### What was built

- **`fork-groups`.** `Test / testGrouping` splits the specs into N groups, each a forked JVM with
  the same options as before (768m), and sbt runs the N at once: `Test / parallelExecution` is on
  for N > 1 and `Global / concurrentRestrictions` is sbt's default with `Tags.ForkedTestGroup`
  limited to N instead of 1. Each JVM still runs its specs one after another
  (`testForkedParallel` stays off). The rules are in `project/TestForks.scala`, which the build
  uses and `deployment.TestForksSpec` compiles and checks, as `BuildIdentity` is.
- **`fork-count`.** N is `-Dwlxjury.test.forks=N` on sbt's command line, else one per 4 cores,
  at most 3. `-Dwlxjury.test.forks=1` takes the code path of before: the one `<default>` group,
  in `definedTests`' order, groups one at a time, sbt's default restrictions. Its run found the
  same tests per suite as the base (below).
- **`balance-by-report-times`.** The groups are balanced by `project/test-durations.tsv`, each
  spec's seconds in a full run, committed (463 specs, 17 KB). Longest first, each spec to the
  group with the least time so far; a spec not in the file counts at the median of the file
  (0.4 s). `sbt testDurations` writes the file from `target/test-reports/TEST-*.xml`, the
  `time` of each `testsuite`. The reports were checked against specs2's own `Finished in`
  lines of the same full run (log `20261215-154738-113125`): 959 s against 947 s in all, no spec
  more than 8 s apart (`SharedMessagesSpec`, whose examples run concurrently). The second set of
  files in that folder, without the `TEST-` prefix, sums examples that run at once and is not used.
  The file in the branch comes from this branch's first one-fork run.
- **`plans-alone`.** `QueryPlanSpec`'s group (with `-Dwlxjury.query-plans=true`) is tagged with
  weight N on `ForkedTestGroup`, so it runs only when no other fork does: it seeds about a million
  votes into a container on disk. With N = 1 it stays after the others, in testGrouping's order.
- **`container-per-fork`.** Each fork starts its own tmpfs MariaDB, as each test JVM did; nothing
  in `SharedTestDb` changed. Chosen over `schema-per-fork` (one container for the run, `wlxjury_<n>`
  per fork), the plan's first idea, for these reasons:
  - *What one fork's specs would see of another's on a shared server.* `LockWaits` and
    `HandlerLocksSpec` count every transaction in `LOCK WAIT` on the server
    (`information_schema.INNODB_TRX`), so a lock spec would see another fork's waits; six
    migration specs create and drop scratch databases of fixed names and find the shared schema
    by the name `wlxjury` in its URL (`FlywayUpgradeSpec`, `ConvertToInnoDbMigrationSpec`,
    `VoteGalleryIndexSpec`, `TimestampDefaultsMigrationSpec`, `VoteVotedAtMigrationSpec`,
    `MonumentWikidataMigrationSpec`); and the forks' load, buffer pool and 1 GB tmpfs would be
    one server's.
  - *Who starts and stops the shared container.* A fork can't: the first to end would take it
    away from the others (Testcontainers' Ryuk stops a container when its JVM goes). sbt would
    have to start it (Testcontainers on the build's classpath, or `docker run` with a clean-up of
    its own after a killed run) and pass it to the forks.
  - *What a container per fork costs* (the runs below): **4.0 s to start alone, 4.4–5.0 s with
    2–4 starting at once, in parallel, so about half a second of wall time; the migrations
    1.2 s alone, 1.4–2.0 s in parallel; about 0.5 GB each** (with Ryuk's container, about 10 MB).
    `schema-per-fork` would save about 1 GB at 3 forks, 13 % of the run's peak, and no time.
- **Specs that assume one JVM.** The full runs at N = 2, 3 and 4 found the same tests as the
  base, so none had to be pinned. Checked by reading: no spec binds a fixed port
  (`SecurityHeadersSpec` and the Gatling fixture take a free one); the fixed paths under
  `target/` (`flyway-evidence`, `fixtures-actual`, `schema-baseline.sql`) are each one spec's;
  `LocalImageCacheServiceDockerSpec` (`-Ddocker.tests`, `/tmp/wlxjury-jury-images`) is the only
  spec of its kind; `HeadingsViewSpec`'s order dependency was fixed in #398.
- **CI.** `ci.yml` and `coverage.yml` pass `-Dwlxjury.test.forks=3`; a manual CI run takes a
  `test_forks` input. scoverage names each JVM's measurement files by a random id of that JVM
  (`scoverage.Invoker`, `scoverage.measurements.<uuid>.<thread>`), and `coverageReport` reads
  them all.

### What was measured

Host, JDK and sbt as §10 (OpenJDK 17.0.21.1, sbt 1.9.6, launcher 1.12.11, Docker 29.4.2,
`mariadb:10.6.22`). "Base" is an unmodified worktree of `8b3042f7`; "forks N" this branch with
`-Dwlxjury.test.forks=N`, at branch commit `50d90ce8` (the durations file of this branch's
first one-fork run) with the throwaway patch below. `299a784c`, after the runs, changed only the
time a spec missing from the file gets; none was missing, so the groups and figures hold for it.
Every run was a full `sbt test` (an incremental `Test/compile` with no
change, then the specs, `flow`'s specs and Jest) through `agent-check.py --lock --exclusive`, alone,
in the order base, 3, 2, 4, 1, base, 3, 4, 2, 3, base, with a minute between runs (the one-fork
run that wrote the durations file came first). A throwaway patch, on both worktrees and never
committed, counted the app builds per JVM (a module in `play.modules.enabled`) and timed the
per-test apps, the shared app's build, the container's start and the migrations. A sampler read
every second the resident memory of sbt's JVM and the forks' JVMs (`VmRSS`) and the containers'
`memory.current` (cgroup v2, the tmpfs included); "peak" is the largest sum of the three. Times
are medians with min–max.

| Run | Runs | `sbt test` (task) | Forks' JVM time, summed | Longest fork | Peak memory (sbt + forks + containers) |
|---|---:|---:|---:|---:|---|
| base `8b3042f7` | 3 | 971 s (959–990) | 950 s (945–976) | — | 4.9 GB (4.9–5.1): 1.4–1.7 + 2.1–2.2 + 1.2–1.3 |
| forks 1 | 2 | 962 s, 999 s | 945 s, 984 s | — | 5.1 GB, 4.6 GB |
| forks 2 | 2 | 529 s, 553 s | 1,008 s, 1,052 s | 515 s, 539 s | 6.2 GB, 6.5 GB: 1.3–1.6 + 3.2 + 1.7 |
| **forks 3** | 3 | **401 s (395–417)** | 1,107 s (1,094–1,150) | 386 s (381–402) | **7.7 GB (7.4–7.9)**: 1.4–1.7 + 4.2–4.3 + 1.8–1.9 |
| forks 4 | 2 | 344 s, 354 s | 1,219 s, 1,264 s | 329 s, 339 s | 8.5 GB, 8.3 GB: 1.2–1.5 + 5.0 + 2.0–2.1 |

- **3 forks cut the run by 576 s (542–589), from 971 s to 401 s (−59 %), faster in 3 of 3
  pairs** (each 3-fork run beside a base run: 971 → 395, 990 → 401, 959 → 417). 2 forks save
  about 430 s, 4 forks about 620 s.
- **One fork is the base:** 962 s against 971 s and 999 s against 990 s in its two pairs, the
  same tests (below).
- **The forks' summed JVM time grows with N** (950 s → 1,107 s at 3, 1,240 s at 4): 12 cores
  shared by N JVMs, N MariaDB servers and sbt. 4 forks gain 50 s over 3 for 0.8 GB more.
- **The balance holds:** the forks of a run end within 30 s of each other at 3 (357, 355, 381 s in
  the first run) and within 45 s at 4. The longest fork is close to a third of the base plus the
  growth above.
- **Memory per fork:** a fork's JVM is 2.1–2.2 GB resident when it runs every spec and
  1.4 GB at 3 forks (1.25 GB at 4); a fork's MariaDB about 0.5 GB with its Ryuk container. sbt's
  own JVM was 1.2–1.7 GB here, since these runs had nothing to compile: a run that compiles first
  holds sbt at 3.5–4 GB (§0). The peak came while a spec that starts a container of its own ran beside
  the forks' (three containers at the base's peak). So a run of 3 forks with nothing to compile
  takes about 2.7 GB more than one.
- **With a compile first:** one full run of 3 forks after deleting the compile outputs
  (`target/scala-2.13`, `project/target`, `flow/target/scala-2.13`), alone, on the branch's
  review-fix tree (log `20261215-230655-605795`, 545 s in all, 531 s in sbt, the same 5,565
  tests passing): **peak 10.0 GB**, sbt 4.3 GB + the forks' JVMs 4.4 GB (about 1.45 GB each) +
  the containers 1.6 GB. Hence the one figure the docs used: about 4 GB for sbt and 2 GB a fork,
  `--run-gb 10` for 3 forks (since 1.5 GB a fork and `--run-gb 9`: "Memory of the forks and their
  containers", below) (workflow §4.7, testing practices §8.5), and the build's cap on a
  shared run's forks by its `--run-gb` (`TestForks.forksFor`: the default 5 GB slot gets one fork).
- **The containers' start:** 4.0–4.1 s alone, 4.3–4.4 s with 2 at once, 4.5–4.7 s with 3,
  4.8–5.0 s with 4; the migrations 1.2 s alone, 1.4 s, 1.6–1.7 s and 1.8–2.1 s.
- **Test counts: the same in every run.** Each run's JUnit reports were compared per suite
  (tests, failures, errors, skipped) with the first base run's: every branch run at N = 1, 2, 3
  and 4 had the base's 462 suites with the same counts, plus `deployment.TestForksSpec` (new, 12
  examples then, 18 after the review fixes). sbt's totals: 5,545 tests in the base (5,536 passed,
  9 skipped, 1 pending), 5,557 on the branch; no failure in any run.
- The sampler's files and each run's JUnit reports are in the builder's ignored scratch folder of
  the worktree (`.superpowers/tmp/runs/`, one `<run>.csv`, `.out` and `.reports` per run), not
  in the repository.
- Logs, in run order: forks 1 `20261215-201646-287170`; base `20261215-203314-311332`; forks 3
  `20261215-205031-335494`; forks 2 `20261215-205813-352677`; forks 4 `20261215-210808-371396`;
  forks 1 `20261215-211458-388484`; base `20261215-213242-418237`; forks 3
  `20261215-215134-444112`; forks 4 `20261215-220024-464880`; forks 2 `20261215-220759-484272`;
  forks 3 `20261215-221818-513584`; base `20261215-222943-542794`. A trial at 4 forks before
  them (`20261215-200902-267657`, beside another worktree's compile) passed too. About 150
  minutes under the lock (20:16–22:50, the minute's gaps included), alone; the last 3-fork run waited about 3 minutes for another
  builder's run first.

### After merging #402 (2026-12-16)

The branch merged master `0ef4ef2d` (#402) in `fef17055`; the runs are at `ee8c3f8e` (that merge
plus the review fixes: the docs and `LogbackTestConfigSpec`'s XML parsing), alone under
`agent-check.py --lock --exclusive`, with the sampler as above.
- **One fork** (`-Dwlxjury.test.forks=1`, `--run-gb 7`, `target/test-reports` cleared, the test
  compile of the merged tree included): 1,048 s in sbt, 5,566 tests passed (9 skipped, 1
  pending), the suites' times 873 s in all. Peak **7.1 GB**: sbt 3.9 + the one fork 2.2 + the
  containers 1.3, which is the "about 7 GB, `--run-gb 7`" of a full suite in one fork (testing
  practices §8.5). Log `20261216-090635-10410`. `sbt testDurations` wrote
  `project/test-durations.tsv` from it (464 specs; `5087c01f`).
- **Three forks** on that file (`--run-gb 10`, nothing to compile): 411 s in sbt, groups expected
  at 291 s each, peak 7.0 GB. **The same 464 suites with the same tests, failures, errors and
  skips per suite as the one-fork run** (JUnit reports compared), 5,566 passed. Log
  `20261216-094436-68812`.
- Against the runs before the merge: the same suites and counts but for this branch's own specs
  (`LogbackTestConfigSpec` new, `TestForksSpec` 18 examples).

### CI (GitHub's 4-core runners)

Manual runs of `ci.yml` on this branch (`test_forks` input; the 10.6 leg only, with
`QueryPlanSpec`, which ran alone and passed in every run), one at a time: a manual run's
concurrency group keeps one pending run, so two of the first four were cancelled; two more failed
on Maven Central's HTTP 429 before sbt started. Those four are left out. "Step" is the "Compile and
test" step, a cold compile included; "test" is sbt's `test` task.

| Forks | Runs | `test` | Step |
|---:|---|---:|---:|
| 1 | `49628873542` | 824 s | 16:02 |
| 2 | `49616958647`, `49620734690` | 668 s, 539 s | 14:24, 11:29 |
| **3** | `49617486641`, `49623160866`, `49637771008` | **454 s (437–521)** | 9:21–11:17 |
| 4 | `49626039363`, `49637656189` | 684 s, 449 s | 15:04, 9:59 |

The one-fork row is a single run; master's last push runs (one fork, both legs) took 839–949 s in
`test` and 15–19 minutes in the step, which backs it.
- **CI runs 3 forks:** about 45 % less `test` time than one fork. 4 are no faster on the runner's
  4 cores, which sbt, the forks and their MariaDBs share; one of the two 4-fork runs was the
  slowest of all.
- Memory is no limit there: 3 forks and sbt at 3g take about 10 GB of the runner's 16.
- A hosted runner's times vary by about ±20 % between runs, so 3 against 4 is settled only as
  "no gain". `coverage.yml` runs 3 forks too.

### For `swappable-commons-source` (§5.6)

The per-test apps, per fork, in the three 3-fork runs (the throwaway counter):

| Fork | App builds | Per-test apps | Their build time | The fork's JVM time |
|---|---:|---:|---:|---:|
| 1 | 119 | 107 | 20.1–21.3 s | 357–373 s |
| 2 | 64 | 59 | 11.5–12.9 s | 355–375 s |
| 3 | 74 | 69 | 13.7–14.9 s | 381–402 s |

- **A run builds 253 apps with one fork and 257 with three** (2 more per extra fork: each JVM
  builds its own shared app and `ProductionFilters`' shared app). The 235 per-test apps take
  44–49 s in all, whatever N: about 0.2 s each since #399's shared `MessagesApi`, where §10
  measured 0.4 s.
- Each JVM's first build (the shared app) takes 3.3–3.6 s beside the other forks, 2.3 s alone.
- **So the per-test apps are about 4 % of the forks' summed time and about 3.7 % of the longest
  fork** (fork 3, 14–15 s of 381–402 s); fork 1, which builds the most, spends 5.6–5.7 % of its
  357–373 s on them. Moving them all to the shared app would save at most
  about 20 s of a 3-fork run's 400 s, under the 10 % bar of §5.6's question: by its decision,
  `swappable-commons-source` is not worth it for speed now.
- Forks 1 and 2 of the 2-fork runs: 82 and 173 builds, 13.8–14.1 s and 30.2–30.4 s; the 4-fork
  runs' forks: 7.6–20.9 s each.

### Notes for the maintainer

- **Defaults:** locally one fork per 4 cores, at most 3 (3 on this host); CI 3. The cap keeps a
  12-core host's three lock slots at 9 forks in all. 4 forks would save about 50 s more locally,
  for 0.8 GB.
- **Memory:** a run of 3 forks takes about 2.7 GB more than one, 10.0 GB in all with a compile
  first. The lock reserves 5 GB a run unless told otherwise, and `agent-check.py` tells the run
  what it reserved (`AGENT_CHECK_ADMITTED_GB`); a run beside others gets only the forks that fit
  (one in the default slot), and a full run of 3 forks is given `--run-gb 10` (CLAUDE.md, workflow
  §4.7). A `testOnly` of a few specs starts only the forks whose groups hold one of them, but
  even 2 specs can land in 2 forks.
- **The durations file** goes stale as specs are added, moved or slowed. A moved spec keeps its
  time by its class name (for the planned move of `test/controllers` into sub-packages); a new one
  counts at the median. It is refreshed by `sbt testDurations` after a full run, at each release
  and after a move of the test tree (testing practices §8.5); sbt warns when more than 5 % of the
  specs are in neither name or the file names specs that no longer exist. A stale file only
  unbalances the forks.
- **With #402:** merged in (`fef17055`) and checked below; its base classes changed the compile,
  not the tests a run finds.
- **Open:** none for the maintainer. `schema-per-fork` stays possible if memory per fork ever
  matters (about 0.5 GB each); the spec changes it needs are listed above.

### Where the run's time goes (2026-12-16)

§10 split one full run in one JVM by harness step: `truncateAll` 10.7 %, Play app builds about 10 %
(about half that since #399), the container and the migrations 0.5 %, outside the specs 4.6 %, and
"the examples' own work" about 74 %, never split further. This run splits the same wall time by
activity: the JVM computing, waiting on MariaDB (and what MariaDB did meanwhile), fixed sleeps, Docker
and GC.

**The runs.** Master `3080cfa0` (#410) with this section's opt-in hook (`db.scalikejdbc.MariaDbProfile`,
testing practices §8.6), in a worktree whose tests were compiled before. Each run was one full `sbt test`
in one fork (`-Dwlxjury.test.forks=1`), alone on the lock (`agent-check.py --lock --exclusive
--run-gb 7`). Host, JDK and sbt as §10 (OpenJDK 17.0.21.1, sbt 1.9.6, `mariadb:10.6.22`). Every run
passed 5,565 tests (10 skipped, 1 pending), 453 suites.

| Run | Log | What it took | `sbt test` | The fork's wall | Suites' time (JUnit) |
|---|---|---|---:|---:|---:|
| profiled | `20261216-131458-161467` | JFR, Performance Schema, samplers | 1,032 s | 1,018 s | 945 s |
| plain | `20261216-134539-235112` | samplers only | 959 s | 944 s | 874 s |

A first profiled run (`20261216-124233-92339`) is not used for the split: its JFR file kept only
the last 250 MB, about 290 s, and its digest table overflowed (below). Its host and process
figures agree with the second run's.

**How each number was obtained.**
- **JFR on the test fork** (`settings=profile` with these changes: `jdk.SocketRead` and
  `jdk.ThreadSleep` at a 0 ms threshold, `jdk.ThreadPark` and `jdk.JavaMonitorWait` at 1 ms, the
  per-object GC events off; `stackdepth=128`, `maxsize=0`). A small program over
  `jdk.jfr.consumer.RecordingFile` wrote each event's time, thread and frames. The fork's wall was
  then split by **exact unions of intervals, in priority order**: GC pauses (`jdk.GCPhasePause`);
  `jdk.SocketRead`s in the MariaDB driver on a foreground thread (not Hikari's connection adders,
  schedulers or JFR); other socket reads and parks in `TestDocker`/Testcontainers; `jdk.ThreadSleep`
  on a foreground thread with a test or app frame. What no interval covers is "the JVM computing".
  97 % of the foreground execution samples fall there, so the label holds.
- **CPU by thread:** `utime + stime` of every thread of the fork from `/proc/<pid>/task/*/stat`, of
  sbt, and of each container's cgroup (`cpu.stat`), every 2 s. Threads that lived less than 2 s are
  missed by thread, but kept in the process's total.
- **What the Java CPU did:** `jdk.ExecutionSample` every 10 ms, put into buckets by the topmost frame
  of a known library or of the app (the app's and the tests' classes are read from `target/`). JFR
  samples only threads running Java code: its 9,697 foreground samples are about 97 s, against about
  400 s of the foreground threads' CPU. Class loading, the interpreter's calls into the VM and native
  code are under-sampled, so the buckets are shares of the sampled Java time. Their seconds below
  are those shares of the 400 s.
- **MariaDB:** `--performance-schema=ON --performance-schema-digests-size=100000` through the hook.
  The run had 24,650 digests: the scratch schemas of the migration specs count apart. The default
  20,000 overflowed in the first run: 342k statements, 13 % of the time, went into the `NULL` row.
  The consumers were `global_instrumentation`, `thread_instrumentation` and `statements_digest` (10.6's
  defaults; every `events_*` consumer off). `events_statements_summary_by_digest` and `SHOW GLOBAL
  STATUS` were read in the fork's shutdown hook, before the container stopped.
- **The host,** every second: `/proc/pressure/*`, `vmstat`, `mpstat -P ALL`, `iostat -x`, `pidstat`,
  `scaling_cur_freq` and the thermal-throttle counters.
- The scripts and the raw files (2 GB, the JFR file 0.8 GB) stay in the builder's ignored scratch
  folder of the worktree, not in the repository.

**The tool's own cost.** The profiled run took 74 s more of fork wall than the plain one (+7.8 %).
Its suites took 70 s more (+8 %), most in the specs with the most statements (`FlywayUpgradeSpec`
+8.5 s), so most of it is per statement: a JFR event for each of 2.17 million socket reads, and P_S
on each statement. Its fork used 77 s more CPU (JFR's own threads 21 s), MariaDB 31 s more (+9 %).
P_S added about 0.28 GB to the container (peak 1,061 MB, against 781 MB). JFR added about 0.43 GB to
the fork (2,649 MB, against 2,214 MB). The plain run had more other load on the host (below), so
74 s is if anything a low figure for the overhead. The split below is the profiled run's. Without
the tools, the MariaDB row would be about 60 s smaller.

**The joined table** (the profiled run, the fork's 1,018 s of wall):

| Activity | Wall | Share | How measured | What it is |
|---|---:|---:|---|---|
| **Waiting on MariaDB** | **494 s** | **48.5 %** | union of the driver's socket reads on foreground threads; 2.14 million reads | summed per thread (525 s; two threads waiting at once count twice there): the test threads 347 s, Play's action threads 108 s, the rest 70 s. Server side, below. |
| … MariaDB executing statements | 353 s | (35 %) | P_S `SUM_TIMER_WAIT`, all threads, 2.06 million statements | SELECT 149 s, TRUNCATE 97 s, SELECT … FOR UPDATE 25 s, UPDATE 23 s, INSERT 16 s, the lock specs' timed waits 13 s, SET 9 s, … LOCK IN SHARE MODE 9 s, DDL 6 s |
| … the round trip outside the statement | ≈ 140 s | (14 %) | the difference | about 65 µs a statement: driver, loopback TCP and Docker's userland proxy (`docker-proxy`, 103 CPU s in the run) |
| **The JVM computing** | **411 s** | **40.4 %** | the time no wait covers; 97 % of the foreground samples are in it | about 400 s of foreground threads' CPU; buckets below |
| **Fixed sleeps** | **78 s** | **7.7 %** | `jdk.ThreadSleep` with a test or app frame, foreground | ScalikeJDBC's pool registration 50.6 s, `LockWaits.poll` 16.6 s, `TestDocker`'s start 9.7 s, the job specs' sleeps about 24 s |
| **Docker and other I/O** | **30 s** | **3.0 %** | parks in `TestDocker`/Testcontainers, other socket reads | `GatlingDbCache.restore` 17.3 s, the containers' starts 11.6 s |
| **GC pauses** | **4.5 s** | **0.4 %** | `jdk.GCPhasePause` | 896 collections, the longest 43 ms |

The rows add up to the wall by construction, in priority order. A MariaDB read that overlaps a
sleep counts as MariaDB. Two threads waiting on MariaDB at once count once (the summed reads are
525 s against the union's 494 s). The server's 353 s include statements of background threads and
of threads running beside the test thread, so "the round trip" is an estimate. The MariaDB
container used 391 s of CPU in the profiled run and 360 s in the plain one. That is more than its
statements' time: connection set-up (5,096 connections), InnoDB's background threads and P_S.

**The JVM's CPU.** The fork used 728 s of CPU over 1,018 s of wall (651 s over 944 s in the plain
run), by thread:
- the test threads (`specs2-*`): 261 s;
- the C1/C2 compiler threads: **160 s** (168 s in the plain run);
- Play's `application-blocking-dispatcher`: 83 s;
- G1's concurrent and parallel threads: 76 s;
- `specs2.user-*`: 18 s;
- `LocalImageCache*`: 12 s;
- JFR: 21 s;
- threads that lived less than 2 s: 57 s.

So about 400 s are foreground threads, on the wall's path. The compiler and GC threads, about
235 s, ran on other cores, beside it. The sampled Java time, by bucket:

| Bucket | Share of samples | ≈ CPU |
|---|---:|---:|
| class loading: jar entry lookups (`ZipFile.getEntry`), two thirds under Play's app builds, a quarter under Flyway | 13.6 % | 55 s |
| ScalikeJDBC (binding, mapping) | 9.7 % | 39 s |
| the MariaDB driver | 9.5 % | 38 s |
| Play, Pekko, Netty | 9.0 % | 36 s |
| specs2 | 8.9 % | 36 s |
| the specs' and fixtures' own code | 8.3 % | 33 s |
| **bcrypt** (`at.favre`): 14,922 users inserted, each hashed by the fixtures (`RoundPhaseFixtures.member`, `AccountTestSupport.hash`) | 7.5 % | 30 s |
| Twirl templates | 5.1 % | 20 s |
| Jsoup (the specs' HTML parsing) | 4.7 % | 19 s |
| JSON (play-json, Jackson) | 4.4 % | 18 s |
| the app's own code (services 4.3 %, controllers, db, other) | 7.6 % | 30 s |
| Flyway | 3.3 % | 13 s |
| Typesafe config 1.8 %, Guice 1.7 % | 3.5 % | 14 s |
| other libraries, JDK only, logging | ≈ 3 % | 12 s |

The statements cost the JVM too. The driver and ScalikeJDBC are 19 % of the Java time, about 37 µs
of client CPU per statement. A statement thus costs the wall about 0.24 ms of waiting plus 0.04 ms
of CPU: **2.06 million statements are about 575 s, 56 % of the run.**

**MariaDB's statements** (2,060,841, 353 s; Questions 2,075,288, 2,000 a second; 5,096
connections; `Created_tmp_disk_tables` 22,202). The suite runs about 370 statements a test.
- **`truncateAll`:** 4,089 calls × 33 tables = 134,937 `TRUNCATE`s, **96.9 s on the server**, 0.72 ms
  each (1.45 ms for `vote_aside`, 1.17 ms for `vote`, the tables with the most indexes). The two
  `truncateAll`s' reads were **112 s** of the test thread's wait (`SharedTestDb` 58.2 s,
  `SharedPlayApp` 54.1 s): **11 % of the wall**, §10's 10.7 % again.
- **The migration specs' scratch schemas:** 198,578 statements, 21 s on the server; `FlywayUpgradeSpec`
  is 200k reads and 32 s of waiting.
- **Top statements by total time** (count; total; average; rows examined / sent; notes):
  1. the `Round` ORM select (`r.id AS i_on_r, …`, `Round.findById`/`findByContest` with its joins):
     74,134; **29.5 s**; 398 µs; 873k / 402k. It made 15,973 disk temporary tables, with a sort
     each, and used no index 32,533 times. The joins were test-only: the mapper's jurors' association
     (`Round.usersRef`), which only the tests' set-up registered, so production's finders read `round`
     alone. The association is removed (#431, `RoundSelectSpec`);
  2. `SET STATEMENT innodb_lock_wait_timeout … FOR SELECT … FROM round … LOCK IN SHARE MODE`: 1,003;
     13.0 s; 12.9 ms. The lock specs wait on a held lock on purpose;
  3. `UPDATE round_source_input SET outcome … WHERE source_id … AND line_number …`: **151,630**;
     10.7 s; 71 µs. One statement per list line in `RoundDistributionHandler.applyResolved`, 16.4 s
     of the action threads' wait; from the list-intake specs (`RoundListCsvSpec`,
     `RoundSourceApplySpec`, `RoundSourceCheckSpec`, `RoundSourcePreviewSpec`). An N+1 in the app
     code, so in production too;
  4. `SELECT id FROM round WHERE id IN (?) ORDER BY id FOR UPDATE`: 29,120; 9.2 s; 314 µs;
  5. `SELECT … FROM job` (the scheduler's claim and polls): 70,369; 7.3 s; with two more `job`
     selects (27,942 and 27,229), `UPDATE job` (26,763) and the subjects' lookup (21,392): about 21 s
     for the jobs' polling and state;
  6. the 33 `TRUNCATE`s: 6 to 25 in this list, 3.0–5.9 s each;
  7. `SET autocommit = ?`: 195,003; 4.4 s; 22 µs. One per transaction's start and end; with the
     round trip, about 14 s of wall;
  8. `SELECT … FROM monument`: 40,270, 4.1 s; the `users` select: 30,332, 3.5 s; `series_admin`'s
     live admins: 18,311, 3.6 s; `SELECT … FROM vote … FOR UPDATE`: 29,947, 3.7 s.
- **Top by count:** `SET autocommit` 195,003; the `round_source_input` update 151,630; `COMMIT`
  96,310; the `Round` select 74,134; the `job` select 70,369; `SELECT id FROM vote WHERE page_id …`
  50,072; `monument` 40,270; `users` 30,332; `vote … FOR UPDATE` 29,947; `round_user … LOCK IN SHARE
  MODE` 29,920; `round_criterion … LOCK IN SHARE MODE` 29,629.
- **`SHOW GLOBAL STATUS` after the migrations to the end:** `Com_select` 1,157,770; `Com_set_option`
  263,852; `Com_update` 251,187; `Com_truncate` 134,937; `Com_insert` 114,136; `Com_commit` 102,762;
  `Handler_read_key` 5.0 M; `Handler_read_next` 8.4 M; `Handler_read_rnd_next` 2.8 M;
  `Handler_tmp_write` 2.0 M; `Created_tmp_tables` 400,052 (22,202 on disk); `Select_full_join`
  22,769; `Select_scan` 263,766. The migrations themselves: 3,537 statements.
- **The data is tiny:** at most a few thousand rows a table. These figures show counts, round trips,
  chatty fixtures, N+1 patterns and truncation's cost, not plans on production-size data:
  `QueryPlanSpec` (§4.5 of the testing practices) covers plans.

**Where the waits on MariaDB are,** by the first test or app frame of the test thread's reads (top
spots, seconds of waiting):
- the two `truncateAll`s: 112 s;
- `RoundPhaseFixtures`: `inReview` 16.7, `open` 15.0, `sessionOf` 2.7, 34 s in all. These are the
  14-phase fixtures of `RoundMenuParitySpec`, `RoundActionsParitySpec`, `RoundActionsPagesSpec`,
  `RoundJurorsPageSpec` and others;
- `RoundDistributionHandler.applyResolved` (the per-line update above): 16.4 s;
- `ListPositionSpec`: 17.5 s; `GroupedListParitySpec`: 8.4 s;
- `RoundRebalanceJobSpec` and `RoundReassignJobSpec`: 25.3 s and 13.0 s, 359k reads. Their 3-second
  voter loops query in a loop, several threads at once;
- `FlywayUpgradeSpec`: 32 s;
- `GatlingTestFixture.init`: 8.5 s.

By suite, the 43 suites over 5 s are 614 s of the suites' 945 s. Their reads summed 273 s, about 45 %.
The most database-bound: `FlywayUpgradeSpec` (67 %), `ListPositionSpec` (76 %), the job specs above
(over 100 %: concurrent threads), `RoundMenuParitySpec` and `RoundActionsParitySpec` (57–58 %).

**Fixed sleeps** (seconds on test and app threads):
- **ScalikeJDBC's `ConnectionPool.add` sleeps 100 ms on every registration** ("wait a little because
  rarely NPE occurs", scalikejdbc-core 4.3.5): `SharedTestDb.registerPools` 266 times (26.6 s, each
  `reregisterDefault` after a per-test app) and Play's ScalikeJDBC module 240 times (24.0 s, one per
  per-test app): **50.6 s, 5 % of the wall.** This is §10's "`PlayDBApiAdapter` 100 ms (a steady
  100 ms)": that is this sleep;
- `LockWaits.poll`: 16.6 s;
- `TestDocker`'s start of the containers: 9.7 s;
- `JobSchedulerSpec`: about 16 s over its examples and handlers;
- `RoundDistributionJobSpec`: 7.8 s;
- the oauth fake provider's endpoint: 2.0 s;
- `RetireAccountSpec`: 4 × 0.5 s;
- `CommentsFilterSpec`: 1.1 s.

**The host during the run.** 12 cores, `intel_pstate`, governor `powersave`, EPP
`balance_performance`.
- **Run queue** (`vmstat`): mean 1.8, median 1, p95 5. The cores' busy time added up to 1.74 cores
  on average (median 1.34; `mpstat`), spread evenly over all 12 (13–15 % each). In 921 of 1,037
  seconds no core was over 50 % busy: no core was pegged. The test thread moves between cores, and
  the JIT, GC and MariaDB run beside it.
- **Pressure stall:** CPU `some` 9.8 s over 1,017 s, `full` 0; memory 0; I/O `some` 2.5 s (sbt's
  writes; the data is on tmpfs). Swap: none in or out.
- **Frequency:** 0.8–4.66 GHz, median 4.3 GHz. The throttle counters stayed at 0.
- **Other load:** IntelliJ used 275 CPU s during the profiled run (685 s during the plain one, with
  46 seconds of all 12 cores busy) and Chrome 7 s (82 s). The run itself used `java` 736 s,
  `mariadbd` 403 s and `docker-proxy` 103 s. The plain run's PSI CPU `some` was 20.8 s.

**So a run in one fork is serial-bound, not CPU-bound.** The test thread alternates between the JVM
(40 %) and MariaDB (49 %), with sleeps (8 %), on an otherwise idle host: about 1.7 of 12 cores busy,
almost no stall. Neither side is saturated. Each statement is a synchronous round trip, about
0.28 ms of wall with the client's CPU. A faster CPU or a tuned server helps little. Fewer statements
and fewer round trips help, and so do fewer sleeps. The JIT's 160 s and G1's 76 s of CPU are off the
wall's path at one fork. Under 3 forks on CI's 4 cores they compete with the forks and their MariaDBs.

**The workstreams, ranked by measured potential** (seconds of a one-fork run; a run in 3 forks
saves about a third of each):
1. **Targeted truncation (§5.5 item 2): up to about 110 s (11 %).** `truncateAll` is 112 s of
   waiting plus its client CPU; empty tables cost as much as full ones (0.7–1.5 ms per `TRUNCATE` on
   tmpfs). The saving depends on how few of the 33 tables a spec writes. It is the largest single
   item, and its change touches only the two `truncateAll`s.
2. **ScalikeJDBC's 100 ms sleep: 50.6 s (5 %), not on the list before.** Register the default pool
   once instead of replacing it after each per-test app (`reregisterDefault`), and keep Play's
   ScalikeJDBC module from re-registering it per app (for example a named pool, or the shared
   pool bound into the per-test app). It is small and has no effect on what the specs check.
3. **Fewer queries in the chatty spots: about 50–80 s realistic, of about 150 s measured in them.**
   - the phase fixtures (34 s of waiting; `phase-pages-once`, with `round-header-view`);
   - the rebalance and reassign voter loops (38 s summed over threads; with `no-fixed-waits`'
     "run voters until the job is done");
   - `FlywayUpgradeSpec` (32 s; it migrates scratch schemas by design, so little to gain);
   - the parity oracles of `ListPositionSpec` and `GroupedListParitySpec` (26 s;
     `retire-parity-oracles`);
   - the list intake's per-line `UPDATE` (16 s; an app change, a batch or one `UPDATE … JOIN`,
     which helps production too);
   - ~~the `Round` select's disk temporary tables (29.5 s on the server)~~: done in #431 (the joins were
     test-only, the jurors' association is removed; the round specs' run went from 29.4 s to 10.8 s on the server);
   - the jobs' polling (about 21 s on the server).
4. **bcrypt in the fixtures: about 30 s of CPU (3 %).** Users are created with a fresh cost-4 hash
   each (14,922 inserts). A precomputed hash constant for fixture users removes it. Two helpers
   (`RoundPhaseFixtures.member`, `AccountTestSupport.hash`) carry most of it.
5. **`no-fixed-waits` (the test-levels plan): about 25–30 s, as estimated there.** The sleeps of
   its specs come to about 29 s (`JobSchedulerSpec` 16 s, `RoundDistributionJobSpec` 7.8 s, the rest 5 s); `LockWaits.poll`'s 16.6 s is partly needed (it polls for a lock wait to
   start).
6. **`round-header-view`, `phase-pages-once`, `page-model-specs`:** the specs they trim are
   database-bound (55–60 % waiting, mostly in the phase fixtures). The test-levels plan's 20–30 s and
   15–25 s hold, and building the fixture once is what saves most of it.
7. **Twirl or Play overhead: no lever on its own.** Twirl is 5 % of the Java time (about 20 s), Play
   9 % (36 s), JSON 4 % (18 s), Guice 1.7 %. They shrink only with fewer page loads (6) and fewer
   per-test apps (`shared-fake-commons`, which also takes most of the 55 s of jar lookups under
   Play's app builds).

Not ranked, since not measured: the round trip's ≈ 65 µs outside the statement, about 140 s over the
run. Part of it is Docker's userland proxy on the mapped port (`docker-proxy`, 103 CPU s). Connecting
to the container's own address on Linux (or Docker's `userland-proxy: false`) would skip it.
Worth one trial run before any work.

**Left open.**
- The JFR sampler covers about a quarter of the foreground CPU. Class loading and VM time are
  under-counted, so the buckets' seconds are approximate.
- The round-trip share (≈ 140 s) is a difference of two measurements from different clocks.
- `perf` was not used (`perf_event_paranoid` = 4), and the digests left no question that only a
  native profile of `mariadbd` would answer.
- The plain run had more IDE load than the profiled one, so the 74 s overhead is approximate.

### Memory of the forks and their containers (2026-12-16)

Branch `cleanup/test-run-memory`, on master `78cd1bf9` (#407). The #408 builder's sampler had a
one-fork full run at 7.4 GB with a cold compile (sbt 3.9, the fork 2.2, the containers 1.3), the
fork growing steadily under its `-Xmx768m` (1.26 GB at 10 % of the run, 2.23 GB at the end). This
item found what grows, cut what could be cut without a cost in time, and resized the reservation.
Sharing one MariaDB between the forks was not tried (the maintainer's decision: one container per
fork, for the reasons under "What was built").

**How it was measured.** The sampler of §12 (sbt's and the forks' `VmRSS`, the containers'
cgroup `memory.current`, every second), and beside it a throwaway probe: each fork's RSS and
threads every 5 s; `jcmd VM.native_memory summary` (with `-XX:NativeMemoryTracking=summary` for
that run only) and the thread names every 60 s; `VM.classloader_stats` and a class histogram
every 180 s in the first run; each container's cgroup `memory.stat` (anon, and shmem: its tmpfs)
every 15 s and the server's status (`Memory_used`, the buffer pool's pages, the Aria page cache,
open tables) every 2 minutes; and in one run `-Xlog:class+load` for the fork. Containers are
told apart by the ports each fork is connected to, so runs beside other builders' count only
their own.

**What grows in the forked JVM** (one fork, master's settings, NMT, MB committed; RSS from
`/proc`):

| At | RSS | Heap | Metaspace + class space | Code cache | GC | Symbols | RSS − NMT's total | Classes |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 10 % | 1,148 | 427 | 222 | 90 | 72 | 41 | 248 | 43,079 |
| 50 % | 1,855 | 688 | 424 | 150 | 83 | 59 | 367 | 101,230 |
| end | 2,247 | 768 | 574 | 173 | 87 | 72 | 466 | 146,554 |

- **Classes, about 575 MB by the end, and nothing leaks.** All but about 9,000 of them are in the
  application class loader, which never unloads. 98,575 of the 126,400 classes loaded by 78 % of
  the run (the class-load log) were lambda classes: the JVM spins one hidden class per
  `invokedynamic` call site the first time it runs, and specs2's by-name blocks make every
  example and expectation one. `controllers.RoundJurorsPageSpec` alone has 1,971 such sites in its
  bytecode; 1,864 ran. So a JVM's class memory grows with the specs it runs, about 4 KB a class:
  that is why a fork of three ends at about 1.4 GB and one fork at 2.2. A
  `-XX:MaxMetaspaceSize` would only fail the run; `-Ydelambdafy:inline` would turn the lambdas
  into as many class files and does not exist in Scala 3 (the planned move).
  *Corrected 2026-12-16:* a lambda class takes about 2.7 KB, not 4, and the lambdas are not most of
  a fork's memory: see the note under "Left open" below and "Lambda classes in the test JVMs".
- **Memory the JVM doesn't account for: 466 MB by the end.** glibc's malloc keeps up to 8 arenas
  per core (96 here) for a JVM's 90–160 threads, and freed memory stays resident in them.
  `MALLOC_ARENA_MAX=2` in the fork's environment (as production's JVM has, performance §4.7):
  48 MB.
- **The collector's own memory: 87 MB with G1.** The serial collector at the same heap: 2 MB. Its
  pauses in a 3-fork run: 4.6–5.3 s per fork of 347–378 s (-Xlog:gc), at most 99 ms each.
- **The code cache: 173 MB.** C1 alone (`-XX:TieredStopAtLevel=1`) holds it at 52 MB, but the
  five slowest specs took 119 s against 98 s (+20 %), so it is not taken.
- **The heap** is fully used by the end either way (768 MB committed).
- **No harness leak.** The forks hold 90–160 threads throughout and no group grows: two Play apps
  live (`SharedPlayApp` and `ProductionFilters`' shared app: 24 Pekko dispatcher threads, two
  `application-scheduler`, two `HikariPool-default housekeeper`) while 235 per-test apps start
  and stop. Nothing in `PlayTestDb`, `SharedPlayApp`, `ProductionFilters` or `HikariTestPool`
  needed a fix. Direct buffers ("Other") stay at 1–32 MB.

**What grows in a container** (one fork, master's settings): its anonymous memory rises from 56
to 455 MB over the run while the server's own count of what it has allocated (`Memory_used`)
stays at about 300 MB: glibc's arenas again, for the server's threads (30–35 connections). Its
tmpfs holds 168–206 MB (the 48 MB redo log at its full size, `ibdata1` grown to 74 MB with undo,
the system tables, the data). The buffer pool fills to 113 MB at the start (the migration specs'
scratch databases) and holds 16–56 MB of pages afterwards. The Aria page cache (128 MB by
default) is allocated lazily and used 91 blocks (under 1 MB), and `performance_schema` is off in
10.6: neither needs a setting. No spec reads the pool's or the log's size (the only `SET GLOBAL`
is `VoteMovesLockSpec`'s `innodb_max_purge_lag_wait`; the `@@` reads are the session's
`sql_mode`, `tx_isolation`, `time_zone`, `tx_read_only` and `max_allowed_packet`).

**What changed:**
- `SharedTestDb.forTests`: a 64M buffer pool (was 128M), a 16M redo log (was 48M) and
  `MALLOC_ARENA_MAX=2` in the container's environment. The isolation level, `sql_mode`, the
  character set and the time zone are as before. The same settings serve `SchemaBaselineSpec`'s
  container; `QueryPlanSpec`'s and the Gatling fixture's are unchanged.
- `build.sbt`: `-XX:+UseSerialGC` and `MALLOC_ARENA_MAX=2` in the test forks' options
  (`Test / testGrouping`, `QueryPlanSpec`'s JVM included), not in `Test / javaOptions` and
  `Test / envVars`, which the Gatling configuration inherits: the benchmarks keep their JVM
  settings. `-Xmx768m` stays on the command line, as before.
- `TestForks.PerForkGb` 2.0 → 1.5, so `forksFor`: 5 GB one fork, 7 GB two, 9 GB three; the docs'
  figures with it (below).

**The effect, one fork** (a full run each, beside other builders' runs, NMT on in both):

| | The fork's peak RSS | Its container at the end | Suite (sbt's task) |
|---|---:|---:|---:|
| master's settings (`20261216-111413-190896`) | 2,255 MB | 655 MB (peak 659) | 947 s |
| this branch (`20261216-123946-84531`) | 1,755 MB | 393 MB (peak 562, the scratch databases at the start) | 948 s |

**The effect, three forks** (each a full run alone, `--lock --exclusive`, after an incremental
compile; peak = the largest sum of sbt, the forks and the containers):

| Run (log) | `sbt test` | Forks' peak RSS | Containers' peak | Peak in all |
|---|---:|---|---|---:|
| master's settings (`20261216-125635-117011`) | 395 s | 4.58 GB: 1,425–1,625 MB each | 1.71 GB: 452–723 MB each | 8.05 GB |
| master's settings (`20261216-141544-316628`) | 412 s | 4.76 GB: 1,511–1,691 MB each | 1.71 GB: 455–740 MB each | 8.66 GB |
| this branch (`20261216-132139-175344`) | 449 s | 3.86 GB: 1,177–1,397 MB each | 1.03 GB: 252–582 MB each | 6.65 GB |
| this branch (`20261216-135236-255161`) | 397 s | 3.89 GB: 1,183–1,424 MB each | 1.04 GB: 255–605 MB each | 6.41 GB |
| this branch (`20261216-142847-351891`) | 390 s | 3.85 GB: 1,170–1,369 MB each | 1.04 GB: 255–570 MB each | 6.76 GB |
| this branch, cold compile (`20261216-144401-394498`) | 503 s | 3.88 GB: 1,185–1,388 MB each | 1.05 GB: 252–522 MB each | **8.9 GB** (sbt 4.0) |

- **About 0.25 GB less per fork's JVM and 0.2–0.25 GB less per container**, so about 1.4–1.9 GB
  less in a 3-fork run; with a compile first, 8.9 GB against §12's 10.0 GB. The largest container
  is the fork's that runs `FlywayUpgradeSpec` (its scratch databases fill the tmpfs early, then
  are dropped); a fourth, short-lived container near the end is `GatlingSmokeSpec`'s fixture
  (production-like, 0.5–0.6 GB for about 15 s), unchanged.
- **Time: no change.** Master's settings 395 s and 412 s; this branch 449 s, 397 s and 390 s. The
  449 s run was slower across the board (its specs' times summed to 1,151 s against 1,015 s, no
  one spec standing out) and its two repeats, the same code, came back at 397 s and 390 s, so it
  is counted as the host's noise. The smaller pool reads 2,000–3,000 pages from tmpfs per
  container over a run against master's 250–950: a few megabytes copied in memory. Each option
  alone, the five specs that had slowed most in a run beside other builders, in one sbt session
  alone on the lock, each configuration twice in mirrored order (`20261216-121250-56922`): master's
  settings 105 s and 99 s; the container's settings 96 s and 102 s; the serial collector 96 s and
  98 s; the fork's two arenas 97 s and 98 s; C1 alone 119 s and 119 s; serial and C1 together
  123 s and 122 s.
- **The same tests:** every run passed 5,565 tests (5,555, 10 skipped, 1 pending; `flow`'s 217 and
  Jest's), and the JUnit reports of master's and this branch's runs have the same 453 suites with
  the same tests, failures, errors and skips per suite.

**The reservation.** About 4 GB for sbt after a compile and about 1.5 GB a fork (its JVM 1.2–1.4
GB, its container 0.25–0.4 GB, the scratch databases' fork up to 0.6 GB at the start), so
`--run-gb 9` for the default 3 forks (the cold run's 8.9 GB), and `TestForks.forksFor` gives a
shared run one fork per 1.5 GB above 4. A full run in one fork stays at `--run-gb 7`: sbt 3.9 GB,
the fork 1.75 GB, its container and the Gatling fixture's at the end about 1 GB.

**Left open:** the class memory of the specs' lambdas (above) was read here as most of what a fork
still holds, which it is not (the correction below). Whether `ibdata1`'s undo growth (74 MB of
tmpfs) is worth separate undo tablespaces was not measured.

*Corrected 2026-12-16* ("Lambda classes in the test JVMs", below): a lambda class takes about 2.7
KB of metaspace, not 4 KB. The specs' lambda classes are 76–109 MB of a fork's memory in a 3-fork
run, and about 270 MB even with all of them in one JVM (98.6k classes). The figures above are left
as measured that day. A fork of a 3-fork run with this subsection's settings, about 1.35 GB at its
peak:
- the heap, `-Xmx768m`: 768 MB, all of it committed by the end;
- all classes (metaspace and class space): 320–354 MB, of which the specs' lambdas are 76–109 MB;
- the code cache: 150–170 MB;
- symbols, threads and the JVM's other internals: about 60–80 MB;
- malloc's two arenas: about 50 MB;
- the serial collector: about 2 MB.

The heap is the largest part, and it is being measured separately: a coming subsection, "The test
forks' heap", from another PR.

### Targeted truncation: results (2026-12-16)

Item 1 above (§5.5 item 2), built in #424. `truncateAll` no longer truncates a hand list. One
statement counts the rows of every table of the schema (from `information_schema`, read once after
the migrations, up to 1,001 rows each). Only the tables with rows get a `DELETE` (a `TRUNCATE` above
1,000 rows). After a delete, the count runs again as the guard. Generated ids start at 1,000,000
(testing practices §2.1a).

**The choices, measured first** on the test server (tmpfs, one connection, in-JVM wall per
statement):
- An empty table's `TRUNCATE`: 1.3 ms (`users`), 2.0 ms (`vote`).
- An empty table's `DELETE`: 0.2 ms; a `DELETE` of 5 rows: 0.3 ms, against 1.2 ms for a `TRUNCATE`
  of the same 5 rows.
- `ALTER TABLE … AUTO_INCREMENT = 1`: 0.55–0.65 ms. So a reset after each delete costs about
  2× a `DELETE`. Instead the ids start once at 1,000,000 and grow.
- Finding the tables with rows: an `EXISTS` union over the 40 tables takes 1.1 ms, a capped `COUNT`
  union 1.2 ms. `information_schema.TABLES` takes 0.7–1.2 ms. Its `AUTO_INCREMENT` is exact in
  MariaDB 10.6, but it is no help for the tables without one, nor after a `DELETE`. `TABLE_ROWS` is
  an estimate. `Handler_*` counters are server-wide, not per table, and the Performance Schema's
  table I/O is off by default and costs on every statement (the profiled run's +9 % above). The
  capped count was taken because it also chooses `DELETE` or `TRUNCATE`.
- A plain `SELECT 1` round trip: 0.18 ms.

**What an example leaves.** Of a one-fork run's 4,089 calls, 404 found nothing to clean. The
others cleaned 8 tables on average (most often 12), 32,561 deletes in
all. The most frequent: `contest_jury` 3,532, `users` 3,502, `user_contest` 3,341, `category`
2,806, `round` 2,762, `images` 2,699, `round_image` 2,480, `vote` 2,199. No call reached the
`TRUNCATE` path's 1,000 rows. The guard never fired. Of the 40 tables, 7 were not in the hand
list. Of those, `vote_orphan` is written by the app: two specs deleted their own row there. The
other six are kept (`flyway_schema_history`; `criterion`, whose rows above the shipped ones are
deleted; the one-row tables of V80 and V81) or are empty migration leftovers
(`category_members_orphans`, `v62_rounds_turned_off`), which the cleanup now covers.

**Per call:** 36 statements before (2 `SET`s, 33 `TRUNCATE`s, the criteria `DELETE`), now on
average 9.9 (the count, 8.0 `DELETE`s, and the guard's count in 90 % of the calls).

| Run (master `77c53db3` + #424) | Log | Cleanup calls | Cleanup's time (in the JVM) | Per call | `sbt test` |
|---|---|---:|---:|---:|---:|
| 1 fork, alone on the lock | `20261216-160006-611435` | 4,089 | 16.6 s | 4.1 ms | 809 s (suites 730 s) |
| 3 forks, beside other runs | `20261216-153703-547070` | 1,464 / 1,327 / 1,298 | 9.9 / 8.3 / 8.7 s | 6.3–6.7 ms | 471 s |

Before, the two `truncateAll`s were 112 s of the test thread's waiting in the profiled run (27 ms a
call, client CPU not counted). **At one fork the cleanup saves about 95 s** (112 s to 16.6 s). The
whole `sbt test` went from 959 s (the plain run above, on `3080cfa0`) to 809 s, but the base moved
(#411, #412, #415) and so did the host's load, so the 150 s is not all this change. **At 3 forks,
about 25–30 s of each fork's wall** (about 1,300–1,460 calls, each about 20 ms shorter), so about
that much off the run. CI's `sbt test` (3 forks on 4 cores) took 386 s on the PR, against 452 s,
469 s and 531 s on master's last three pushes.

**Specs that relied on ids from 1** (a first trial deleted without any id base): eight; six fixed
in #424, two by #429. They are `LargeImageSpec` (ids 1 in the expected JSON), `RoundReassignJobSpec` and
`RoundQuorumJobSpec` (two runs compared by account ids), `RoundMembershipHandlerSpec` (a round
read after the cleanup that only matched because its id came again), `CoiRoundSpec` and
`HandlerLocksSpec` (made-up ids counted as "above 100000"/"above 900000"), and
`RoundImageCheckAuthorizationSpec` and `RoundFilesPageSpec`. The last two found an app bug: three
controllers' flash messages formatted a job id above 999 with grouping ("job 1,000,402"), fixed apart
in #429 with its own spec and changelog line. The per-suite test counts are the same as master's CI.

### sbt's heap after the compile (2026-12-16)

Branch `cleanup/sbt-heap-after-compile`, on #425's branch. In #425's cold 3-fork run sbt's JVM
held 4.0 GB through the whole test run: scalac runs in sbt's JVM (`-Xmx3g`), a cold `Test/compile`
grows its committed heap to 2.8–3.1 GB, and G1 gives committed heap back only after a full GC or a
periodic one (`G1PeriodicGCInterval`, off by default), and then only down to what
`MaxHeapFreeRatio` (70 % free) allows. About 250 MB of it is still in use after the compile.

**What changed:** `Test / trimSbtHeap` (`build.sbt`, `project/SbtHeap.scala`) runs after
`Test/compile` and before `Test / testGrouping`, so before the forks of `test`, `testOnly` and
`testQuick` start: it sets `MinHeapFreeRatio` 10 and `MaxHeapFreeRatio` 20, runs `System.gc()`,
and puts the two back (40 and 70), so the heap grows again as sbt needs it. Both flags are
manageable, set at run time through `HotSpotDiagnosticMXBean`, so no launcher option is needed and
the `sbt` script, the direct launcher on Windows and CI behave alike. It logs one line: the heap
committed before and after, in use after, and the milliseconds. The Gatling configuration has its
own `testGrouping` and is unchanged.

**How it was measured:** #425's sampler (sbt's and the forks' `VmRSS`, the containers'
`memory.current`, every second); runs on OpenJDK 17, `Test/compile` and then `test` in one sbt
session as the documented commands, `--lock --exclusive`, the default 3 forks; cold = the
compiled classes of the root, `flow` and the build removed first.

| Run (log) | Trim (heap committed, in use after) | sbt before → after the trim | sbt during the forks | Peak in all | `Test/compile` + `test` |
|---|---|---:|---:|---:|---:|
| cold (`20261216-164312-725458`) | 3,072 → 338 MB (255), 179 ms | 3.79 → 1.76 GB | 1.74–1.76 GB | **6.98 GB** (sbt 1.74, forks 3.92, containers 1.48) | 121 s + 407 s |
| cold (`20261216-170354-792646`) | 3,024 → 316 MB (240), 164 ms | 4.18 → 1.59 GB | 1.57–1.59 GB | **6.58 GB** (sbt 1.57, forks 3.62, containers 1.55) | 118 s + 383 s |
| warm (`20261216-174913-928433`) | 800 → 408 MB (310), 144 ms | 1.24 → 1.24 GB | 1.48–1.57 GB | 6.68 GB (sbt 1.56, forks 3.74, containers 1.54) | 3 s + 415 s |

- **sbt during the tests: 1.6–1.8 GB against 4.0**, about 2.2–2.4 GB less; what stays is mostly
  outside the heap (metaspace about 210 MB, the code cache about 175 MB, G1's own structures about
  130–195 MB for a 3 GB heap, by NMT in a cold `Test/compile` of the same tree, `20261216-161056-639706`). The run's peak
  is now in the test phase, near the end (the forks at their largest and the Gatling smoke
  fixture's container): 6.6–7.0 GB against #425's 8.9 GB. The compile phase alone stays under
  4.2 GB.
- **Time: no cost seen.** The trim's full GC takes 144–179 ms. Cold, `Test/compile` and `test`
  took 501–528 s together against #425's 503 s for `test` with its compile; warm, `test` took
  415 s against #425's 390–449 s. Every run passed 5,565 tests.
- **A periodic GC instead** (`-XX:G1PeriodicGCInterval=30000` on sbt's JVM, the trim turned off
  with `set Test / trimSbtHeap := {}`; a cold `Test/compile` and `testOnly` of 599 tests in one
  fork, `20261216-163335-697308`): sbt stayed at 4.06 GB for the first 200 s of the tests, since sbt's
  own young collections while it logs the tests' output keep the periodic one from being due, and
  then fell to 2.35 GB, the default `MaxHeapFreeRatio`'s limit. Late and partial, and it needs a
  launcher option on every launch path, so it was not taken nor measured further; nor was the
  fallback (`Test/compile` and the tests as two sbt launches).

**The reservation:** `TestForks.SbtGb` 4.0 → 2.5 (sbt after the trim, with the Gatling fixture's
container near the end), `PerForkGb` stays 1.5: `--run-gb 7` for the default 3 forks (the cold
runs' 6.6–7.0 GB), and a shared run gets one fork per 1.5 GB above 2.5 (the default 5 GB slot:
one, 6 GB: two, 7 GB: three). A full run in one fork fits the default slot by these figures (sbt
1.6–1.8 GB, the fork 1.75, its container and the Gatling fixture's about 1 GB: about 4.5 GB),
not measured as a run of its own here.

### Lambda classes in the test JVMs (2026-12-16)

Branch `docs/test-lambda-classes`, on master `2adb5a73` (#420) with #425's settings merged in (the
serial collector, two malloc arenas, the smaller containers). "Memory of the forks and their
containers" left the class memory of the specs' lambdas open: by the end of a one-fork full run
147k classes and about 575 MB of metaspace and class space, 98.6k of the 126.4k classes seen by
78 % of the run being lambda classes. This item checked where they come from, what each framework
and four options that keep specs2 would change, and what they cost in time. Nothing here is
migrated: the ports and the build changes were local and are not committed.

**How a lambda becomes a class.** scalac 2.13 compiles every function literal and every by-name
argument to an `invokedynamic` call site whose bootstrap is `LambdaMetafactory.altMetafactory`
with `FLAG_SERIALIZABLE` (flags 5, with a bridge, for a by-name `Function0`; read with `javap -v`
from `RoundListSpec`'s class file). The first time a call site runs, the JVM spins one hidden class
for it, defined in the caller's loader; the application loader never unloads it. Scala 3 does the
same: 3.8.3 compiles a by-name argument to the same `altMetafactory` site with flags 5 (checked on a
two-line class). What one costs, measured on 200 generated classes of 100 serializable capturing
lambdas each, against the same classes without lambdas (`Spin`, 3 runs on each JDK, `-Xmx768m`
and the serial collector as the forks):

| JDK | CPU per call site, first run | again | metaspace per lambda class |
|---|---:|---:|---:|
| 17.0.21 | 70–71 µs | 0.5–0.7 µs | 2,628 bytes |
| 21.0.13 | 63–69 µs | 0.4–0.5 µs | 2,675 bytes |

The local forks run on JDK 21 (the `java` on the path); CI's on 17. The counts below are the same
on both (the ports were run on both).

**The libraries' signatures, checked** (from the source jars, specs2 4.20.9, MUnit 1.3.6, ScalaTest
3.2.20, JUnit Jupiter 6.1.3, and the bytecode of the ports):
- **specs2:** `a === b` is two by-name parameters, `typedEqualExpectation[T](t: => T)` and
  `===[S >: T](other: => S)` (`TypedEqual`); `a must m` is `theValue[T](t: => T)` and
  `must(m: => Matcher[T])`; `must_==(other: => Any)` the same; `(r1) and (r2)` two more,
  `combineMatchResult(m: => MatchResult[T])` and `and(other: => MatchResult[S])`. An example is one
  (`>>`/`in(r: => R)`), a `should` block one (`should(f: => Fragment)`). So a check is two lambda
  classes, three with an `and`.
- **MUnit:** `assertEquals(obtained, expected, clue: => Any = "values are not the same")`: the
  default clue is a thunk built at the call site, one lambda per check, even with no clue written.
  `assert(cond: => Boolean, clue: => Any = …)` is two. A test is one (`test(name)(body: => Any)`).
- **ScalaTest:** `assert` is a macro (`AssertionsMacro`); its expansion builds no lambda (none in
  the port's bytecode). `assertResult(expected)(actual: Any)` and `shouldBe(right: Any)` take
  values. An example is one (`in(f: => Any)`), a `should` block one. `Assertions` (`assert`,
  `assertResult`, `assertThrows`, `===`) is in `scalatest-core`, which every style module brings;
  the port was built against `scalatest-wordspec` alone, without a matchers module (3.2.0's
  modules, [release notes](https://www.scalatest.org/release_notes/3.2.0)).
- **ScalaTest `RefSpec` and JUnit Jupiter:** an example is a method, found by reflection: no lambda
  per example, none per `assert` or `Assertions.assertEquals(Object, Object)`.

**Where the lambdas come from, by static count.** Every `invokedynamic` to `LambdaMetafactory` in
`target/scala-2.13/test-classes`, each assigned to the call that consumes the lambda (ASM's
`SourceInterpreter` over each method's frames, a lambda stored in a local followed to its first
load), then sorted: an **example** (`in`, `should`, `>>`, MUnit's `test`), an **expectation** (the
calls above, `aka`, `forall` and the other matchers), a **fixture or helper** (`testDbApp`,
`localTx`, `withCsrfApp`, the spec's own helper methods, any app or testkit method), and **other**
(collection and `Option` operations, `Future`). 103,242 call sites in all:

| | Specs | Call sites | Examples | Expectations | Fixtures, helpers | Other | Checks | Sites per check |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| specs2 specs | 451 | 100,940 | 6,933 | 77,968 | 5,346 | 10,693 | 26,046 | 3.88 (3.00 expectation sites) |
| MUnit specs (3) | 3 | 86 | 5 | 40 | 32 | 9 | 29 | 2.97 (1.38) |
| non-spec classes (testkit, fixtures, Gatling setup) | — | 2,216 | 1 | 0 | 400 | 1,815 | — | — |

The specs2 expectations by call: `===` 29.9k (14.9k checks, two each), `and` 24.3k (12.1k
combinations, two each), `must`, `must_==` and `mustEqual` 21.9k (11k checks), `aka` 0.5k, `forall`
0.5k, the rest under 1k. **Three quarters of the suite's lambda call sites are its expectations, and
a quarter of all of them are the `and` between two expectations.** Examples are 7 %. The specs2
median spec has 123 call sites, the 90th percentile 518, the largest
`controllers.round.files.RoundFilesDisqualifiedSpec` 2,381;
`controllers.round.jurors.RoundJurorsPageSpec` has 1,869 in this revision (1,541 of them
expectations, for 409 checks; #425 counted 1,971 sites on an earlier revision, of which 1,864 ran).

**One spec in five frameworks.** `controllers.round.files.list.RoundListSpec`, 35 examples in 9
`should` blocks, 125 checks (`===`, `must beNone`, `beSome`, `beTrue`, `beEmpty`, `startWith`,
`(…) and (…)` chains, one `forall`), on `RoundList`'s URLs and orders, without a database or an app,
so that what differs is the framework's and not Play's. The ports keep every example's name and
check: ScalaTest `AnyWordSpec` (`scalatest-wordspec` only, `assert(a == b)`); ScalaTest `RefSpec`
(each block an `object` with a backticked name, each example a method); MUnit (`test("x should y")`,
`assertEquals`, the blocks' values kept in `locally { }`); JUnit Jupiter (`@Test` methods with
`@DisplayName` as the example's name, `Assertions.assertEquals(expected, actual)`, `assertTrue`,
`@TestInstance(PER_CLASS)`; this spec has no set-up, so `@BeforeEach`/`@BeforeAll` were not
needed); and specs2 with the by-value syntax of `by-value-syntax` below. Each ran in a JVM of its
own with the forks' settings (`-Xmx768m`, `-XX:+UseSerialGC`, `MALLOC_ARENA_MAX=2`), through the
framework's own runner (`specs2.run`, ScalaTest's `Runner`, JUnit 4's `JUnitCore` for MUnit, the
JUnit Platform launcher), once with `-Xlog:class+load` and NMT's summary at exit, then five times
timed, interleaved. Every figure but the bytecode's is the port minus a one-example spec of the
same framework in the same way, so the framework's own start is left out. JDK 21; JDK 17's counts
were within 2 %.

| Variant | Lines | Lambda call sites in the class files: examples, checks, other | Lambda classes its own classes spun | Lambda classes in all | Classes loaded | Metaspace and class space | Its framework's one-example spec | CPU | Wall | scalac allocation, the file alone |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| specs2, as is | 345 | 368: 44, 300, 24 | 369 | +945 | +2,620 | +12.9 MB | 14.4 MB | +3.38 s | +0.88 s | 83 MB |
| specs2, `by-value-syntax` | 348 | 118: 44, 50 (the 24 `and`s), 24 | 129 | +687 | +2,367 | +12.2 MB | 14.4 MB | +3.24 s | +0.78 s | 77 MB |
| ScalaTest `AnyWordSpec`, `assert` only | 326 | 70: 44, 0, 26 | 70 | +531 | +2,057 | +11.3 MB | 9.7 MB | +1.57 s | +0.84 s | 66 MB |
| ScalaTest `RefSpec`, `assert` only | 326 | 26: 0, 0, 26 | 26 | +517 | +2,115 | +11.7 MB | 9.4 MB | +1.53 s | +0.69 s | 66 MB |
| MUnit | 325 | 193: 35, 132, 26 | 193 | +645 | +2,164 | +12.0 MB | 7.7 MB | +1.48 s | +0.64 s | 66 MB |
| JUnit Jupiter, `Assertions` | 345 | 26: 0, 0, 26 | 26 | +476 | +2,309 | +15.4 MB | 6.6 MB | +1.62 s | +0.71 s | 51 MB |

- **The spec's own lambdas** follow the signatures exactly: specs2 2.4 per check (295 for 125
  checks, plus 35 examples, 9 blocks and 26 collection lambdas), MUnit 1.1 (one clue per
  `assertEquals`, two per `assert`), ScalaTest `AnyWordSpec` none per check, `RefSpec` and JUnit
  none per check and none per example: only the spec's 26 `map`/`filter` lambdas.
- **But they are a small part of what the spec loads.** The same spec loads 2,000–2,600 classes
  whatever the framework: `RoundList`, Play's request and cookie code, the collections, and the
  lambdas those spin (about 500, hosted by Play's and the app's classes). The framework moves
  about 340 lambda classes of them, 0.9 MB of metaspace, of the spec's 11–13 MB.
- **JUnit's delta is not comparable on its own:** its one-example spec loads almost none of the Scala
  library (6.6 MB), so its delta holds the 340-odd Scala collection classes the other baselines
  already had. The whole JVM that ran the spec, the framework's start included: specs2 27.9 MB of
  metaspace and class space, 5,305 classes, 1,463 lambda classes, 5.5 s CPU; JUnit 22.5 MB, 4,808,
  1,021 (465 of them the JUnit Platform's own), 3.2 s; ScalaTest 21.5–21.7 MB, about 3,970, 640–670,
  2.7–2.8 s; MUnit 20.3 MB, 4,012, 744, 2.5 s.
- **specs2's own share is per JVM, not per spec:** its one-example spec loads 4.7–7.8 MB more
  metaspace and 2.4 MB more code cache than the others', once per fork; it is not in the deltas.
- **Time:** the spec's CPU is about 1.8 s more under specs2 than under the others (3.4 s against
  1.5–1.7 s over the baseline), its wall 0.1–0.2 s more. Most of that is specs2's own code being
  compiled by the JIT in a fresh JVM; the by-value copy, 240 lambdas fewer, saves 0.1 s of CPU, so
  the spins themselves are not it. In a fork that runs 150 specs the JIT's share is paid once.
- **Compile:** scalac on the one file, warm (six compiles in one JVM, the last four): specs2
  allocates 83 MB, the by-value copy 77 MB, ScalaTest (either style) and MUnit 66 MB (−20 %),
  JUnit 51 MB (−39 %); the times, 0.26–0.43 s each, were too close for a run beside other builders
  to tell apart. This is one small file; the slope below measures the compile per check.

**specs2's share of the test compile, per check** (added 2026-12-16). A5's profile credits specs2
only with its 13.8 s of implicit views (§10). Two more measurements, about 15 minutes of runs:
- **A synthetic slope.** One generated spec in four styles at N = 100, 200, 400 and 800 checks,
  with the suite's mix: 4 checks per example (the suite has 3.8), 8 examples per block, `===` on a
  case class and on a collection, `must contain`, then `must beSome`, `must beRight` or `===` on a
  `Map` in turn (2.33 `===` and 1.67 `must` per 4 checks, the suite's 57/42 %), the first three
  joined by `and` (0.5 per check, the suite's 0.46). The others are the same checks as ScalaTest's
  `assert(a == b)` (`scalatest-wordspec` only), MUnit's `assertEquals`/`assert`, and JUnit's
  `assertEquals`/`assertTrue`. Each was compiled alone against the test class path, warm in one JVM
  (JDK 17, `-Xmx3g`), all 16 files per round, 3 rounds of warm-up and 5 measured (medians; log
  `20261216-192558-1140115`):

  | Style | N = 100 | 200 | 400 | 800 | Per check (fit, N = 100–400) | Allocation per check |
  |---|---:|---:|---:|---:|---:|---:|
  | specs2 | 337 ms, 80 MB | 511 ms, 110 MB | 792 ms, 172 MB | 1,673 ms, 297 MB | **1.50 ms** | 315 KB |
  | ScalaTest, assertions only | 241 ms, 50 MB | 300 ms, 67 MB | 466 ms, 100 MB | 793 ms, 167 MB | 0.76 ms | 170 KB |
  | MUnit | 196 ms, 45 MB | 302 ms, 64 MB | 438 ms, 101 MB | 781 ms, 174 MB | 0.79 ms | 191 KB |
  | JUnit Jupiter | 154 ms, 34 MB | 185 ms, 45 MB | 299 ms, 66 MB | 502 ms, 108 MB | 0.50 ms | 109 KB |

  A specs2 check costs 0.71–1.00 ms more than the same check in the others, and allocates 1.6–2.9
  times as much. At 800 checks specs2's time grows faster than linearly (1.67 s against 1.58 s
  from 400's doubling; its allocation stays linear); the suite's largest spec has 531 checks, its
  median 31, so the fit is over 100–400.
- **Against the real suite.** Each spec file's time in A5's trace (all phases; the 2026-12-15
  revision's 453 specs2 spec files, 104 s of the trace's 109 s), fitted against its checks, examples
  and lines (its lambda sites counted in that revision's test classes, as above):

  | Model (453 files) | Per file | Per check | Per line | R² |
  |---|---:|---:|---:|---:|
  | checks | 75 ms | 2.72 ms | — | 0.71 |
  | lines | 44 ms | — | 0.68 ms | 0.73 |
  | checks and lines | 51 ms | 1.12 ms | 0.42 ms | 0.74 |
  | the same, typer only | 0 ms | 0.71 ms | 0.19 ms | 0.68 |

  Checks and lines go together (a check is mostly a line of its own), so the third row is the one
  to compare: a check with its line costs 1.54 ms in the profiled compile, about 1.25 ms at the
  unprofiled speed (A5's 110.8 s against A1's 90–92 s), against the synthetic specs2 check's 1.50
  ms. The two agree within a fifth. Typer is 0.71 of the 1.12 ms; the rest is in the later phases
  (`uncurry`, `erasure`, `delambdafy`, the backend), where each check's 2–3 closures are lowered.
  Examples add nothing once checks and lines are in the model (their coefficient comes out
  negative).
- **specs2's share.** The per-check difference, 0.71–1.00 ms, scaled by the real suite's 0.83
  (1.25/1.50) to 0.59–0.83 ms, times the suite's 26,046 checks: **15–26 s, 20–35 % of today's
  cold test compile of about 75 s** (§11, after the base classes). The 13.8 s of implicit views
  (about 11 s unprofiled) are inside this, so specs2's assertions cost about twice what §10
  counted. A fixed cost per spec file comes on top: the synthetic files' per-file intercepts differ
  by 38–99 ms, but each was a compiler run of its own; in the one-run compile the whole per-file
  constant, for everything in a file, is 51–75 ms profiled, and the base classes have since taken
  13 s out of the compile (§11). That part is 0–10 s, not measured.
- **What each alternative would save**, the per-check part only: ScalaTest assertions-only 16–19 s
  (21–26 % of 75 s), MUnit 15–18 s (20–25 %), JUnit Jupiter 22–26 s (29–35 %); in allocation per
  check 46 %, 39 % and 65 % less than specs2. §7's second clause asks for ≥ 25 % of the whole test
  compile: ScalaTest and MUnit are at the threshold, JUnit above it. The pilot (D) measures it on
  a real package, with the heap §7's first clause needs, which this slope does not give (allocation
  is not the live heap).

**JUnit Jupiter through sbt** (local only; `jupiter-interface` 0.20.0 of 2026-11-18, Apache-2.0,
which needs JUnit 6.1.3 and Java 17, from Maven Central and the plugin's README):
- **sbt needs the plugin, not only the library.** With `jupiter-interface` alone as a test
  dependency sbt found no JUnit test (`Passed: Total 0`); with `sbt-jupiter-interface` 0.20.0 in
  `project/plugins.sbt` it found both JUnit classes and ran the port's 35 tests.
- **One example:** `testOnly <class> -- --tests=<regex>` matches the regex against the whole
  `<class>#<method>(<parameters>)` (`jupiter-interface`'s `TestFilter`, from its bytecode), so
  `--tests=example05` selected nothing and `--tests=.*#example05\(\)` selected the one method; the
  others are reported as skipped (`Passed 1, Skipped 34`). It selects by method name, not by
  `@DisplayName`.
- **The groups:** `Test / testGrouping` placed the JUnit classes in the fork groups as any other
  class (sbt's annotation fingerprint), so the grouping by class works unchanged.
- **The names:** sbt's output and the JUnit XML report name each test by its method,
  `example01()`; `@DisplayName` reaches only sbt's output, and only with `--display-mode=tree`
  (`+ a list URL's filter should be read from filter=`). The XML report, which CI reads, loses
  the examples' names unless the methods carry them. specs2 writes `group should::example`,
  ScalaTest (both styles) and MUnit `group should example`; `RefSpec`'s names are decoded in both
  (`a juror's order by vote time` / `should be by rate …`), though it runs its examples in
  alphabetical order, not the source's.
- **Pitfalls in Scala** (a probe of each): `assertEquals(3: Any, count: Any)` with a `Long` count
  fails (`expected: java.lang.Integer@…<3> but was: java.lang.Long@…<3>`): the `Object` overload
  is Java's `equals`, where Scala's `==` is cooperative; `assertEquals(3, count)` passes only
  because the compiler picks the `long` overload. A failing `List` or case class prints the two
  `toString`s, no diff. `Seq` against `List`, `Some(3)` against `Some(3L)` and `Map`s passed.
  The order is `(expected, actual)`, MUnit's `(obtained, expected)`. Every assertion boxes its
  Scala value types into the `Object` overload unless a primitive one matches.

**What each option would save.** In the base full run below, each of the three forks ended with
71k–82k classes and 320–354 MB of metaspace and class space (from each JVM's `hsperfdata` counters,
read without attaching). Its group's specs have 28k–40k lambda call sites in their class files,
22k–31k of them expectations; the fork's classes less its specs' call sites come to about 42k in
each, the same in all three, so nearly every call site of a spec runs, and the specs' lambdas are
76–109 MB of a fork's class memory (2.7 KB each), the expectations' 59–84 MB.

- **`framework-port`** (any of the four other frameworks, the whole suite). Saves the expectations'
  lambda classes and, with `RefSpec` or JUnit, the examples' too: about 78k–85k classes, **about
  0.21–0.23 GB in a full run, 60–90 MB per fork** (5–6 % of a fork's 1.1–1.5 GB), plus specs2's
  own 5–8 MB of metaspace and 2.4 MB of code cache per JVM. Effort: §4's 8–18 agent days and
  about 10 port PRs. For memory alone that is the most expensive way to the same saving as
  `by-value-syntax`.
- **`by-value-syntax`** (specs2 kept). A trait in `testkit` of about 20 lines (`ByValue`: `a is b`
  for `a === b`, `a mustBe m` for `a must m`, each a by-value parameter handed to specs2's own
  `createExpectable(…).applyMatcher(new BeEqualTo(…))`; the by-name calls into specs2 are then two
  call sites in `ByValue` for the whole JVM). Per check: **0 lambda classes against 2** (the port:
  369 → 129 spun by the spec, 240 fewer for 125 checks, 0.7 MB). What stays is the `and`: specs2's
  `combineMatchResult` and `and` take by-name arguments, two per `and`, and `ByValue` cannot change
  that; in a mutable spec a failed check throws at once, so `(a is b) and (c is d)` means the same
  as two statements, and the rewrite makes them statements. With that, about 76k of the suite's
  78k expectation call sites go: **about 0.2 GB in a full run, 55–80 MB per fork**. What the
  rewrite would take:
  - `===` → `is`: a token replacement on 14.3k lines in 417 files. `is` is alphanumeric, so it
    binds more loosely than `===`; an unparenthesised `a === b and c` would change its parse, and the
    compiler catches the result (a type error), so compiling is the check. `!==`, `====` and
    `must_===` (65 uses) stay or get their own by-value names.
  - `must m` and `must_==` → `mustBe m` and `is`: about 10.1k uses, except where the value must stay
    by-name: `must throwA`/`throwAn` (115), `must not(throwA(…))`, `eventually`, `aka` (231); a
    by-value `mustBe throwA` would throw before the matcher runs, so those are left as they are
    (a scalafix rule can tell them apart by the matcher's type, a regex cannot).
  - `(…) and (…)` → statements: 12.1k combinations on 3,058 lines, many over several lines and
    some the last value of a block; that needs scalafix (a semantic rule on `MatchResult`'s `and`),
    not a regex. About 2 agent days for the rules, the helper and the run, then one large mechanical
    PR (or one per package), each checked by compiling and the same test counts per suite.
  - No spec reads the test sources for `===` (checked by grep), so the rewrite changes no
    asserted text. Its cost is the review of a 400-file diff and two expectation styles while it is
    under way. It does not carry over to specs2 5 on Scala 3, which has no `MatchResult` and no
    `must_==` (below); a by-value `is` there would be written again.
- **`recycled-forks`** (specs2 kept). Six groups, three at a time (`Test / testGrouping` with 6
  groups balanced as now, `Tags.ForkedTestGroup` still limited to 3; a local change of 3 lines for
  the measurement). Each JVM runs half as many specs, so it ends with 48k–62k classes and 233–285
  MB of class memory instead of 71k–82k and 320–354 MB, and it is not only the classes: the heap,
  the code cache and malloc's arenas are a JVM's too. Measured, each alone on the lock after the
  same compile, with the sampler of "Memory of the forks and their containers":

  | Run (agent-check log or sampler run) | sbt's total | Wall, CPU of the run | Peak, sbt, forks and containers | Forks and containers: peak, mean while forks run | Fork JVMs' peaks | Classes at a fork's end |
  |---|---:|---:|---:|---:|---|---:|
  | 3 groups (`20261216-165204-768834`, base) | 391 s | 400 s, 872 s user | 7,021 MB | 5,485 MB, 3.73 GB | 1,395 / 1,122 / 1,485 MB (mean 1,334) | 71k–82k |
  | 6 groups, 3 at a time (same log) | 417 s | 425 s, 1,061 s user | 5,288 MB | 3,966 MB, 3.02 GB | 1,325 / 958 / 968 / 1,029 / 953 / 985 MB (mean 1,036) | 48k–62k |
  | 6 groups, 3 at a time, repeat (`20261216-173351-891463`) | 419 s | 427 s, 1,084 s user | 5,482 MB | 4,131 MB, 3.03 GB | 1,151 / 1,033 / 1,030 / 1,281 / 934 / 966 MB (mean 1,066) | 48k–62k |

  All three passed the same 5,565 tests (and `flow`'s 217) with the same 453 suites in the JUnit
  reports. **A fork JVM peaks 270–300 MB lower on average, the run 1.5–1.7 GB lower,** and the forks
  and containers hold 0.7 GB less through the run.

  The run starts 3 more JVMs and 3 more containers (about 10 s each, overlapping the other forks)
  and each new JVM compiles the same hot code again: **26–28 s more wall (+7 %), 22–24 % more CPU**
  (the base run is at the low end of the same settings' 390–449 s in "Memory of the forks and their
  containers", so against those runs' 390 s and 397 s it is +5–7 %); the repeat confirmed it, both
  recycled runs within 2 s of each other. Effort: a quarter of a day (`TestForks` gets a group count
  apart from the fork count, `TestForksSpec` a case, the reservation in testing §8.5 and workflow
  §4.7 goes down).
- **`group-class-loader`** (assessed, not built, as asked, since `recycled-forks` reaches the
  saving). A class loader per group inside one JVM, so that a finished group's classes, its lambda
  classes included, can be unloaded. sbt's `ForkMain` (test-agent 1.11) loads the frameworks and the
  specs through its own class loader, the application loader, which never unloads; this needs a
  fork main or a wrapping test framework of our own that runs each group's specs in a child
  `URLClassLoader` over the test classes, with the app's classes, Play, ScalikeJDBC, Testcontainers
  and `SharedTestDb`, `SharedPlayApp`, `ProductionFilters`' app and `HikariTestPool` in the parent.
  Then nothing in the parent may keep a reference into the child: the specs set ScalikeJDBC's
  `GlobalSettings` (63 assignments in the specs, each a closure of a spec's class), register pools
  (8 `ConnectionPool.add`/`singleton`), add shutdown hooks (4), and start Pekko and Play threads
  whose context class loader is the child; any one of them keeps a whole group's classes alive.
  `SharedTestDb` and `SharedPlayApp` are in the package `db.scalikejdbc` with the DAO specs, and the
  testkit and the specs share objects, so the line between the layers would be drawn through the
  test tree. It saves `recycled-forks`' JVM and container starts, about 10 s per group, and costs
  several agent days plus a class of leak that fails silently (the memory just does not go down).
  Not worth it while recycling the JVM does the same.
- **`appcds-archive`** (specs2 kept). A dynamic AppCDS archive (`-XX:ArchiveClassesAtExit` in a
  training run, `-XX:SharedArchiveFile` in the forks), whose read-only pages the forks would share.
  Checked on the 132 specs that need no database or app, run one after another in one JVM by a
  small driver (`specs2.run` per spec), three such JVMs at once, the forks' settings:
  - **No Scala lambda is archived.** The JDK archives a lambda proxy class only if it is not
    serializable and has no extra interfaces or bridge methods: `LambdaProxyClassArchive.register`
    in JDK 17 (`!isSerializable && altInterfaces.length == 0 && altMethods.length == 0`), and the
    same on 21 by experiment. scalac's are all serializable (flags 5 or 1, above). Of the 200 × 100
    generated lambdas, 20,012 came from the archive when plain (`Supplier`) and 12 (the JDK's own)
    when serializable, on 17 and 21 alike. In the specs' run, 401 of 18,569 lambda classes came from
    the archive: Java libraries' lambdas, none of ours.
  - **What is archived** are the ordinary classes: 12,346 of 32,487 loaded came from the dynamic
    archive (JDK 21). Three JVMs at once: proportional set size at the end 2,054 MB against
    2,102 MB without, **48 MB less for three JVMs**; each ran 47 s against 49.7 s, 53.4 s against
    56.2 s in all (−5 %), from the classes not being parsed and verified again.
  - **It needs jars.** A non-empty directory on the class path refuses the dump outright (`Cannot
    have non-empty directory in paths`, the JVM does not start, on 17 and 21): sbt's forks have
    `target/scala-2.13/classes` and `test-classes` on theirs, so the build would need `exportJars`
    for both. And the archive checks every jar's time and size: after a recompile of the test classes
    the JVM warns `This file is not the one used while building the shared archive file … timestamp
    has changed` and drops the whole dynamic archive. Every code change would need a training run
    (a full run's worth of class loading, in one JVM per group) before the forks could use it.
  - **JDK 17, the same run:** 12,287 of 31,988 classes from the archive, 370 of 18,047 lambda
    classes (again none of ours); the three JVMs' peak proportional set size was the same with and
    without it (2,051 MB against 2,050 MB), 7 MB less at the end; each ran 52 s against 53–54 s
    (−3 %). A touched jar dropped the whole archive here too.
  - So it would save 0–16 MB per fork and 2–3 s per JVM, for a training run after every change.
    Not worth it.

**The time side.** A full run spins about 105k–115k lambda classes in all (98.6k by 78 % of a
one-fork run): at 65–70 µs each about 7–8 s of CPU, 1 % of a one-fork run's 651 s of fork CPU,
spread over the forks. The 55 s of class loading in "Where the run's time goes" is something else:
`ZipFile.getEntry`, looking classes up in the jars, under Play's app builds and Flyway; a hidden
lambda class is spun from bytes in memory and needs no lookup. The JIT's code cache does not grow
with them either: a lambda class's one method runs once per call site, far below the
invocation counts at which C1 compiles (`Tier3InvocationThreshold`, 200), and the by-value copy's
code cache was the same as specs2's (11.4 MB against 11.3). What the code cache holds is the hot
code of Play, the app and the framework. So fewer lambda classes save memory, and about 1 % of
CPU, not wall time.

**Scala 3** (the planned move; sources below, read 2026-12-16):
- scalac 3 compiles lambdas and by-name arguments as 2.13 does (3.8.3: `altMetafactory`, flags 5,
  checked above), so everything here carries over: a by-name check is still a class per call site.
- **specs2 5.x is Scala 3 only** (5.11.0's POM needs `scala3-library` 3.9.0). Its `===` is still
  by-name (`extension [T: Diffable](t: => T) def ===(other: => T): Result`, `TypedEqual.scala` on
  `main`), as is `must(m: => Matcher[T])`; `must_==`, `mustEqual`, `MatchResult` and so `and` on a
  `MatchResult` are gone, `Scope` moved to `org.specs2.execute`. So a move to specs2 5 is itself a
  rewrite of the expectations, of the same files `by-value-syntax` would touch.
- **But Play keeps us on specs2 4 on Scala 3:** `play-specs2_3` 3.0.10 depends on `specs2-core_3`
  4.20.9, 3.1.0-M9 on 4.23.0; specs2 4 is cross-built for Scala 3. `scalikejdbc-test_3` 4.3.5
  (2025-08-16) has `scalikejdbc.specs2.mutable.AutoRollback`, built against `specs2-core_3` 4.21.0
  (provided). So the suite can move to Scala 3 on specs2 4 as it is; `===`, `must_==` and `and`
  stay.
- The others: `scalatest-core_3`, `scalatest-wordspec_3` and `scalatest-refspec_3` 3.2.20 are
  published (3.3.0-SNAP4 the latest snapshot); `munit_3` 1.3.6; JUnit Jupiter and
  `jupiter-interface` are Java, so any Scala version. `RefSpec` finds its examples by reflection on
  the encoded names (`$u0020` for a space), which Scala 3.8.3 encodes the same way (checked:
  `` object `a yes/no round` `` compiles to `R$a$u0020yes$divno$u0020round$`); it is JVM only
  (its scaladoc), which this suite is.

**Against §7, with memory as a criterion.** §7 has criteria for compile memory and time and for run
time, none for the test run's memory, which "Memory of the forks and their containers" found is
what bounds the forks per host. Proposed: **a lever counts for run memory if it cuts a 3-fork full
run's peak (sbt, the forks and the containers) by ≥ 0.5 GB, or a fork JVM's peak by ≥ 150 MB, at ≤
5 % more wall time, measured alone on the lock** (0.5 GB is a third of a fork's 1.5 GB
reservation; 5 % is under the full runs' noise of 390–449 s). Weighed by it:

| Option | Memory per fork | Memory, a full run | Wall | Effort | Meets it |
|---|---:|---:|---:|---|---|
| `recycled-forks` | 270–300 MB a fork JVM | 1.5–1.7 GB at the peak, 0.7 GB on average | +26–28 s (+5–7 %), CPU +22–24 % | ¼ day, one small PR | memory: yes, three times over; time: just over |
| `by-value-syntax` | 55–80 MB | about 0.2 GB | none measurable | 2 days and a 400-file rewrite | no (under 0.5 GB and 150 MB) |
| `framework-port` (any of the four) | 60–90 MB, + 5–8 MB metaspace | about 0.23 GB | none measurable | 8–18 days, about 10 PRs (§4) | no |
| `group-class-loader` | as `recycled-forks`, if no leak | as `recycled-forks` | about 10 s less than it | several days, fragile | not built |
| `appcds-archive` | 0–16 MB | at most 0.05 GB | −3 to −5 % per JVM | a training run after every change | no |

**Recommendation.**
1. **`recycled-forks` as the fallback when memory, not the cores, limits the forks; not the
   default.** It is the only option that meets the memory criterion, by far, and it costs 5–7 % of
   the wall time, so a run that has the memory keeps 3 groups. Where the lock has room for fewer
   forks than the cores allow, `TestForks.forksFor` now gives fewer forks (one per 1.5 GB above 4
   GB), and a fork fewer costs far more than 7 % (§12: 971 s in one fork, 401 s in three). With
   twice the groups, the 3 forks and their containers peaked at 4.0–4.1 GB instead of 5.5 GB, so the
   same 3 forks fit in about 1.4 GB less. A quarter of a day: a group count apart from the fork
   count in `TestForks`, a case in `TestForksSpec`, and testing §8.5 and workflow §4.7's reservation
   figures. Running 8–12 groups was not measured; more groups mean more JVM and container starts.
2. **Do not rewrite the expectations for memory** (`by-value-syntax`): 0.2 GB of a 7 GB run, for a
   400-file diff that specs2 5 would make again. Neither is memory a reason to migrate
   (`framework-port`): it saves about the same, and §7's compile criteria still decide that, on §6
   D's package. What the ports add for D: per check, specs2 costs 0.7–1.0 ms of compile more than
   the others, 15–26 s of the cold test compile (above), so a port is at or above §7's 25 %; and at
   run time the specs2 spec takes about 1.8 s more CPU than the others, specs2's own JIT warm-up,
   paid once per fork.
3. **Not JUnit Jupiter as the migration target**, though it spins the fewest lambdas and its
   compile is the cheapest: its `assertEquals(Object, Object)` is Java's `equals`, so a Scala
   `Int` against a `Long` of the same value fails (`expected: java.lang.Integer@…<3> but was:
   java.lang.Long@…<3>`), where specs2, ScalaTest and MUnit use Scala's `==`; a failing
   collection or case class prints both `toString`s with no diff; the arguments are `(expected,
   actual)`, the reverse of MUnit's; and sbt needs a plugin for it (above). ScalaTest's
   `RefSpec` gets the same zero lambdas per example and check with Scala's `==` and the
   framework's diffs, and with `AnyWordSpec` the whole difference is the 44 example and block
   lambdas per 35 examples. If D is run, ScalaTest assertions-only (`scalatest-wordspec`, no
   matchers) stays its candidate, as §4 has it; MUnit only with §7's 15 % more.
   *Decided 2026-12-16 (`junit-target` below):* JUnit Jupiter stays a measured column of D for its
   compile saving; ScalaTest assertions-only stays the favoured candidate.
4. **No `appcds-archive` and no `group-class-loader`.** Scala's lambdas are never archived, the
   archive refuses sbt's class directories and is dropped at every recompile; the class loader
   needs our own fork main and a leak-free test tree, for what `recycled-forks` does with a setting.

**Questions for the maintainer, all decided** (the maintainer, 2026-12-16; word labels, [docs
README](../README.md) §4):
- **memory-criterion.** Add run memory to §7 as above (≥ 0.5 GB of a 3-fork run's peak, or ≥ 150
  MB of a fork JVM's, at ≤ 5 % more wall time, alone on the lock)? **Decided: yes (the maintainer,
  2026-12-16), as recommended.** It is §7's run-memory bullet now.
- **recycled-forks.** Build six groups three at a time as the shared run's fallback when memory
  allows fewer forks than the cores (above), and keep three groups otherwise? **Decided: yes, as
  the fallback, not the default (the maintainer, 2026-12-16), as recommended** (+5–7 % wall time).
  It is built after the Gatling fixture-batches PR (branch `cleanup/gatling-fixture-batches`),
  which lowers the fork heap and `PerForkGb`, and measured again then, since the forks will be
  smaller. *Results (2026-12-16, "Recycled forks at 384m" below):* at 384m recycling the same 3
  forks costs 16–17 % wall time, not 5–7 %, and saves 125–165 MB a fork JVM; built so that a
  memory-limited run takes the fork it frees (the default 5 GB slot 2 recycled forks, `--run-gb 6`
  three).
- **fourth-fork.** Spend what `recycled-forks` frees on a fourth fork where the host has the cores
  (8 groups, 4 at a time)? **Decided: not now (the maintainer, 2026-12-16), as recommended;** a
  fourth fork is measured on its own first.
- **by-value-rewrite.** Rewrite the expectations to by-value checks (`is`, statements for `and`)
  for 0.2 GB? **Decided: no (the maintainer, 2026-12-16), as recommended:** neither as a sweep nor
  as a second style in new specs.
- **junit-target.** Keep JUnit Jupiter as a column of §6 D's pilot? **Decided: yes (the
  maintainer, 2026-12-16), against the draft's "no", after the compile slope:** JUnit Jupiter
  stays a measured column of D, since it saves the most compile time (22–26 s, against 16–19 s
  for ScalaTest assertions-only and 15–18 s for MUnit). ScalaTest assertions-only stays the
  favoured candidate, for JUnit's Scala ergonomics (item 3: the sbt plugin, method names in the
  reports, Java's `equals`, no diff for collections).

### The test forks' heap (2026-12-16)

Branch `cleanup/test-fork-heap`, on master `501ec721`. A fork's JVM is about 1.35 GB in a 3-fork
full run, and its heap, `-Xmx768m`, is the largest part. The figure was chosen, never measured
against what the specs keep live. This item measured the live set and three heap sizes.

**Where the heap is set.** Only on the command line: `set Test / javaOptions ++= Seq("-Xmx768m",
…)` in CLAUDE.md's commands, CONTRIBUTING.md and the three workflows that run sbt's tests
(`ci.yml`, `coverage.yml`, `integration.yml`). The build sets none: `Test / javaOptions` has the
config file and `jna.nosys`, and `Test / testGrouping`'s fork options add `-XX:+UseSerialGC` and
`MALLOC_ARENA_MAX=2` (#425). A run without the `set`, such as CLAUDE.md's plain `sbt test`, gives
each fork the JVM's default heap: a quarter of the memory available to the JVM (Java 17 counts a
container's limit and caps the base at 128 GB; 15.7 GB on the 62 GB host here,
4 GB on CI's 16 GB runner) and an initial heap of 1/64 of it. With `-Xmx768m` on this host the
initial heap (1/64 of the memory, about 1 GB) is capped at 768 MB, so the whole heap is committed
from the start. The serial collector splits it 1:2 (`NewRatio` 2): 256 MB young, 512 MB old at
768m, 213 and 427 MB at 640m.

**How it was measured.** Six full runs of the default 3 forks, each alone on the lock
(`--lock --exclusive --timeout 2400`), one after another in one session, after a warm
`Test/compile` (OpenJDK 17, the commands as CLAUDE.md's with the `-Xmx` changed). Each fork wrote
`-Xlog:gc*` to a file of its own (`gc-%p.log`). A sampler read sbt's and each fork's `VmRSS` and
CPU from `/proc` every second, and each test container's cgroup `memory.current` and `cpu.stat`.
`/usr/bin/time` gave the CPU of sbt and its forks. The live set is the heap in use after each full
collection: the serial collector's full GC is a whole-heap mark and compaction.

**The live set.** The full collections come from two causes. Each fork has 6–7 for "Metadata GC
Threshold" as its class space grows (in the first 60 % of the run), and the rest are allocation
failures in the old generation.
- **Without the Gatling fixture's build** (119 full collections in the six runs): median 41 MB,
  p95 143 MB, max 241 MB. Per fork it grows from 17 MB at the start to 41–52 MB at 10 % of the run,
  75–91 MB at 20 % and 122–156 MB from 60 % on. Most of the growth is in the first fifth of the
  run; after that it grows slowly. After the last full collection (55–85 % of the
  run), the old generation after young collections stays at 150–220 MB to the end. That is not a
  bound on the whole live set, which can also hold survivors in the young generation, so 241 MB is
  the largest *sampled* live set, not a measured ceiling. The two points of 224 and 241 MB are fork 3 at about 30 % of the run,
  during `LocalImageCacheServiceSpec`, in the 512m run and a 640m run, where a full collection
  happened to fall in that spec.
- **`GatlingSmokeSpec`'s fixture build**: up to 444–513 MB live (the largest per run) for about
  35–45 s; median 447 MB over the 110 full collections in it in the five runs that built it.
  `GatlingDbSetup.load` builds all the fixture's monuments, images and votes in memory before its
  batch inserts. The build runs when `data/cache` has no dump of the fixture, which is always the
  case on CI and in a fresh worktree's first run. A later run restores the dump (`GatlingDbCache`)
  and never holds that set. Every run below built the fixture, except the one marked "from the
  cache", which ran before the dump was deleted between runs.

**The runs** (the fixture's fork first in each list):

| Run (log) | `sbt test` | CPU of sbt and the forks | Each fork's GC pauses (full GCs) | Forks' peak RSS | Peak in all | Result |
|---|---:|---:|---|---|---:|---|
| 768m (`20261216-190430-1085552`) | 332 s | 1,017 s | 13.9 s (17), 4.7 s (6), 5.1 s (7) | 1,435, 1,153, 1,419 MB: 4,007 | 6.72 GB | passed |
| 768m (`20261216-193104-1152096`) | 324 s | 1,003 s | 7.5 s (8), 4.8 s (6), 4.7 s (6) | 1,441, 1,167, 1,405 MB: 4,013 | 6.78 GB | passed |
| 640m (`20261216-192457-1135855`) | 336 s | 1,012 s | 17.5 s (23), 5.3 s (7), 4.9 s (6) | 1,354, 1,290, 1,153 MB: 3,797 | 6.56 GB | passed |
| 640m (`20261216-193829-1169611`) | 336 s | 1,025 s | 16.7 s (22), 5.4 s (7), 5.1 s (6) | 1,350, 1,353, 1,151 MB: 3,854 | 6.55 GB | passed |
| 512m (`20261216-191757-1119912`) | 366 s | 1,036 s | 48.0 s (74), 5.8 s (9), 5.2 s (6) | 1,171, 1,220, 1,081 MB: 3,472 | 6.05 GB | **1 error**: `GatlingSmokeSpec`, `OutOfMemoryError: Java heap space` in the fixture's build |
| 640m, fixture from the cache (`20261216-191032-1101570`) | 315 s | 993 s | 5.2 s (7), 4.6 s (6), 5.0 s (6) | 1,292, 1,085, 1,127 MB: 3,504 | 6.21 GB | passed |

Every run that passed had the same totals: 5,593 tests (5,583 passed, 10 skipped, 1 pending) and
`flow`'s 217. The 512m run counted 5,587 (5,576 passed, 1 error, 10 skipped, 1 pending), since
`GatlingSmokeSpec`'s examples never ran. The containers' CPU was 311–318 s in every run,
and their peak 1.51–1.54 GB.

- **512m fails.** The fixture's fork spent 43 s of its run in 67 full collections over the
  fixture's 245–494 MB, and then ran out of heap. The other forks passed at 512m with 5–6 s of
  GC each, as at 768m.
- **640m passes, at about 2.4 % more wall time** (336 s twice against 324 s and 332 s). The
  fixture's 452–513 MB doesn't fit the 427 MB old generation, so its fork makes 15–16 full
  collections in 40 s (12–13 s of pauses, against 2.7–9.1 s at 768m). The other forks' GC is the
  same. The saving is small: the forks' peak RSS is 3,797–3,854 MB against 4,007–4,013 MB, about
  60 MB a fork, and the run's peak is 6.55 GB against 6.72–6.78 GB. A fork's RSS counts only the
  heap pages it has touched. Fork 1 peaks at 1,151–1,167 MB at either size, since its old
  generation never holds more than about 220 MB. The forks whose old generation fills (the
  fixture's, and fork 3 with garbage from about 30 % of the run on) are 60–130 MB smaller at
  640m. The headroom over the fixture's live set is 1.25× (640/513).
- **768m:** 1.5× the max live set (513 MB), and the fixture's fork already spends 3–9 s in full
  collections there. A larger fixture would need more.

**Decision: the heap stays 768m.** No smaller heap meets "at most about 3 % wall time, no
failures, 1.5× over the max live set": 640m costs 2.4 % and leaves 1.25×, for about 0.2 GB of a
run's 6.7 GB, which changes no `--run-gb` figure. 512m fails. Nothing in the build, the commands,
`TestForks.PerForkGb` or `--run-gb` changes; testing §8.5 now says where the heap is set and
points here.

**Left open:**
- **The heap in the build.** It is still only on the command line, and a fork started without it
  gets a quarter of the memory available to the JVM. Putting `-Xmx768m` into `Test / testGrouping`'s fork
  options would keep a plain `sbt test` within the 1.5 GB a fork that `--run-gb` counts. That
  would be a change in behaviour for such runs, so it is not made here.
- **The fixture's build is what sets the heap.** Without it the largest sampled live set is 241 MB, so
  384–448m would leave 1.5× and 512m about 2×. If `GatlingDbSetup.load` inserted its rows in
  batches as it generated them, the forks could take 512m: 3.47 GB of forks' peak RSS in the
  failed 512m run against 4.01, about 0.5 GB a run. That needs a 512m run to measure the time.

*Decided 2026-12-16 (the maintainer), as recommended:* both items above are built together in one
PR: the Gatling fixture inserted in batches, then the forks' heap measured again and set in the
build's fork options, with the commands and CI no longer passing `-Xmx`.

### The Gatling fixture in batches, the forks' heap in the build (2026-12-16)

Branch `cleanup/gatling-fixture-batches`, on master `f0399f78` (#433). "The test forks' heap" (#437)
found the forks' heap set only on the command line (`-Xmx768m`) and set by one spec:
`GatlingSmokeSpec`'s fixture build held up to 513 MB live, where every other spec stayed under
241 MB. The maintainer decided (2026-12-16): build the fixture in batches, set the heap in the
build, then measure and choose it.

**The fixture in batches.** `GatlingDbSetup.load` read both CSVs whole (the monuments' 42 MB into
maps of 20 columns a row) and drew all 767,340 votes before its inserts. It now streams the CSVs
(`testkit.CsvRows.eachWithHeaders`, FastCSV's iterator) and draws the votes a batch at a time,
each inserted before the next: the same batch sizes (monuments and images 1,000, category links
and votes 5,000) in the same order, in the one transaction as before. The random draws are those
of the eager for-comprehensions it replaces, in their order: per round, first every file's shuffle
of the jurors, then each chosen juror's rate. The cache key and `FixtureVersion` are unchanged.
- **The same data.** Two dumps built before (`base1`, `base2`) and two after (`new1`, `new2`), all
  of `GatlingSmokeSpec` in one fork, compared table by table, row by row in the dump's order (the
  primary key's). Same tables and row counts everywhere (767,340 votes, 76,734 `round_image`
  rows, 38,367 images and category links, 1,619 monuments, 21 users, 2 rounds). `category`,
  `category_members`, `contest_jury`, `images`, `monument`, `round_user` and `user_contest`
  are identical. In `vote` only `voted_at` differs (`NOW(3)` at the insert); in `users` the
  creation time and the bcrypt hash (a random salt); in `criterion`, `round`,
  `legacy_password_retirement` and `session_upgrade_window` only times, and in `round` and
  `round_image` the counts, which differ between the two dumps before as much as before and after.
- **The counts' race (before as after).** The fixture's app is up while `load` runs, and its
  recount timer recounts a round at the same time as `load`'s `RoundCountsRecompute.untilClean`,
  which leaves that round to it (`busy`): the dump takes that round part-counted (14,000–36,000 of
  its 38,367 files, the generation not caught up), a different part each time. Every `round_image`
  row counted in both of two dumps has the same counts (50,000–74,367 rows a pair, all six
  pairs), and a round counted in both is equal in all 38,367 rows. A restored dump's app finishes
  the recount. Not changed here.
- **The cache.** A dump made before the change (`base2`) restored with the new code: the same
  key, `GatlingSmokeSpec`'s 7 examples passed.
- **Heap.** The fixture's fork at 768m: heap in use after a young collection at most 376–391 MB
  before, 107 MB after. At `-Xmx256m` the build and `GatlingSmokeSpec` passed with no full
  collection but the class space's.
- **Time.** `GatlingSmokeSpec` alone, the build timed by `GatlingTestFixture` (a line it logs now):
  22.7 s and 21.7 s before, 21.0 s, 22.5 s and 20.8 s (at 256m) after. In the full runs below,
  beside the other forks: 25.4–28.4 s.

**The heap in the build.** `TestForks.forkJvmOptions` puts `-Xmx<ForkHeapMb>m` first in the forks'
options, then `Test / javaOptions`, then `-XX:+UseSerialGC`. The JVM takes the last `-Xmx`
(`-Xmx512m -Xmx1g` is a 1 GB heap, by `-XX:+PrintFlagsFinal`), so a command line's or a
benchmark's `-Xmx` in `Test / javaOptions` still wins; the runs below set theirs so. The commands
in CLAUDE.md and CONTRIBUTING.md and the three workflows lost their `-Xmx768m`. `QueryPlanSpec`'s
own JVM gets the same heap: it passed at 384m (6 examples, 131 MB at most before a collection).
`TestForksSpec` checks the order and that its own fork was started with the build's heap.

**The runs.** As in "The test forks' heap": the full suite (with `flow`'s and Jest) in the default 3
forks, each alone on the lock (`--lock --exclusive --timeout 2400`) after a warm `Test/compile`,
`data/cache` deleted before each (the fixture built, as on CI), one GC log per fork, the same
sampler. In run order:

| Run (log) | `sbt test` | CPU of sbt and the forks | Each fork's GC pauses (full GCs) | Forks' peak RSS | After full GCs: max, p95 | Peak in all |
|---|---:|---:|---|---|---|---:|
| 768m (`20261216-201223-1204768`) | 311 s | 997 s | 4.5 s (6), 4.9 s (6), 5.1 s (7) | 1,127, 1,288, 1,440 MB | 151, 133 MB | 6.73 GB |
| 512m (`20261216-201806-1220480`) | 306 s | 986 s | 5.0 s (6), 5.6 s (6), 5.7 s (8) | 1,098, 1,125, 1,196 MB | 216, 177 MB | 6.19 GB |
| 448m (`20261216-202343-1235427`) | 300 s | 960 s | 5.2 s (6), 5.9 s (7), 6.2 s (10) | 1,028, 1,124, 1,105 MB | 228, 187 MB | 5.61 GB |
| 384m (`20261216-202922-1251212`) | 302 s | 968 s | 5.4 s (6), 6.3 s (7), 7.1 s (15) | 1,032, 1,107, 1,076 MB | 240, 222 MB | 5.94 GB |
| 384m (`20261216-203655-1267651`) | 303 s | 976 s | 5.4 s (6), 6.1 s (7), 7.4 s (15) | 1,052, 1,145, 1,064 MB | 240, 222 MB | 6.13 GB |
| 768m (`20261216-204229-1282819`) | 300 s | 966 s | 4.3 s (6), 4.7 s (6), 5.0 s (7) | 1,119, 1,181, 1,415 MB | 158, 132 MB | 6.09 GB |

Every run passed: 5,598 tests (5,588 passed, 10 skipped, 1 pending) and `flow`'s 217. The
containers' CPU was 279–287 s and their peak 1.51–1.54 GB in every run.
- **384m is as fast as 768m:** 302 and 303 s against 311 and 300 s. The fork with the most garbage
  (fork 3) makes 15 full collections instead of 7, for about 2 s more of pauses, in a fork of
  265–270 s.
- **The heap in use after a full collection** was at most 240 MB (fork 3, about 30 % into its run,
  as #437's 241 MB); with fewer full collections at 768m it is sampled less. The old generation
  after young collections, an upper bound on the live set, was at most 254 MB at 384m. So 384m is
  1.6× the largest heap in use after a full collection (1.5× the upper bound), 448m 1.9×.
- **Memory:** the forks' JVMs at the run's peak 3.13–3.16 GB at 384m against 3.59–3.76 GB at 768m;
  with their containers (0.90–0.91 GB: 0.22–0.64 GB each, one fork's always the largest) **1.31–1.32 GB
  a fork at 384m**, 1.46–1.52 GB at 768m. sbt was 1.1–1.6 GB at the peak and the Gatling fixture's
  container 0.60–0.62 GB while it lived (about 45 s).

**Decision: 384m in the build** (`TestForks.ForkHeapMb`), the smallest heap measured with no more
time than 768m, no failure and 1.6× over the largest heap in use after a full collection.
`TestForks.PerForkGb` 1.5 → 1.35 (the measured 1.31–1.32, rounded up). `SbtGb` stays 2.5, and so do
the figures the docs give: `--run-gb 7` for 3 forks (2.5 + 3 × 1.35 = 6.55, rounded up; the cold
3-fork runs of "sbt's heap after the compile" peaked at 6.6–7.0 GB at 768m), the default 5 GB slot
one fork, `--run-gb 6` two. A run that names N reserves 2.5 + 1.35 × N GB (4 forks: 8 instead of 9).
The scripts, sampler files and GC logs are in the builder's ignored scratch folder of the worktree,
not in the repository.

### Recycled forks at 384m (2026-12-16)

Branch `cleanup/test-recycled-forks`, on master `1b18058e` (#438). The maintainer decided
(2026-12-16, `recycled-forks` above): recycled forks as the shared run's fallback when memory, not
the cores, limits the forks; not the default. Measured again with the 384m forks of #438 before
choosing the figures.

**What was built.** `TestForks.plan` gives the forks and a group count apart from them
(`TestForks.Plan`); `Test / testGrouping` balances the specs into the groups as before, one JVM and
container each, and `Tags.ForkedTestGroup` still runs at most the forks' number at once.
`QueryPlanSpec`'s group is unchanged (weighted the forks' number, so alone). The rule:
- **Memory-limited** is a run that `agent-check.py --lock` admitted beside others
  (`AGENT_CHECK_ADMITTED_ALONE=no`) with a `--run-gb` that has room for fewer plain forks than the
  cores give (`forksFor(gb)` below one per 4 cores, at most 3), and without `-Dwlxjury.test.forks`.
- Such a run is recycled: two groups a fork, and as many forks as its slot has room for recycled,
  one per `PerRecycledForkGb` (1.15) above `SbtGb` (2.5), within the cores' number and never fewer
  than plain. On 12 cores the default 5 GB slot runs 2 recycled forks (4 groups) instead of one,
  `--run-gb 6` 3 (6 groups) instead of 2; `--run-gb 7` keeps 3 plain forks.
- A run with the memory, alone on the lock, without agent-check, or that names N keeps one group
  per fork. On 4 cores (CI) the cores give one fork, so nothing there is recycled.
- `-Dwlxjury.test.recycle=on|off` forces either for any run (`on` with `-Dwlxjury.test.forks=N`:
  2N groups, N at a time; in a shared run the recycled count); `auto` or unset is the rule.

**How it was measured.** As in "The Gatling fixture in batches": the full suite (with `flow`'s and
Jest) after a warm `Test/compile`, each alone on the lock (`--lock --exclusive --timeout 2400`),
`data/cache` deleted before each (the fixture built, as on CI), OpenJDK 17, the build's 384m heap,
one GC log per fork, the same sampler (sbt's and each fork JVM's `VmRSS` every second, each test
container's cgroup `memory.current`). The mode and forks forced with `-Dwlxjury.test.forks=N
-Dwlxjury.test.recycle=on|off`. In run order:

| Run (agent-check log) | `sbt test` | CPU of sbt and the forks (forks alone), containers | Fork JVMs' peaks (mean) | Peak in all: sbt + forks + containers | Forks and containers: peak, mean while forks run |
|---|---:|---|---|---:|---|
| 3 plain (`20261216-211647-1319788`) | 306 s | 1,340 s* (875 s), 306 s | 973 / 1,122 / 1,042 MB (1,046) | 6.41 GB* | 4,584 MB, 3.23 GB |
| 3 recycled, 6 groups (`20261216-212539-1339359`) | 352 s | 1,319 s (1,132 s), 293 s | 961 / 875 / 989 / 887 / 870 / 923 MB (918) | 5.27 GB | 3,841 MB, 2.57 GB |
| 2 plain (`20261216-213223-1357458`) | 414 s | 859 s (677 s), 250 s | 1,174 / 1,167 MB (1,170) | 4.67 GB | 2,991 MB, 2.28 GB |
| 2 recycled, 4 groups (`20261216-214008-1373261`) | 437 s | 1,015 s (837 s), 255 s | 948 / 1,034 / 1,014 / 1,037 MB (1,008) | 4.48 GB | 2,863 MB, 1.97 GB |
| 3 plain, repeat (`20261216-214815-1390838`) | 301 s | 1,048 s (871 s), 278 s | 999 / 1,110 / 1,016 MB (1,042) | 5.70 GB | 4,587 MB, 3.18 GB |
| 3 recycled, repeat (`20261216-215406-1405678`) | 353 s | 1,267 s (1,089 s), 287 s | 892 / 900 / 869 / 866 / 844 / 925 MB (883) | 4.88 GB | 3,570 MB, 2.45 GB |

\* The first run compiled the test sources again (the check before it had run on another JDK):
sbt's CPU 410 s against 137–143 s in the others, and sbt at 1,981 MB at the run's peak against
1.25–1.79 GB. Its forks' figures are like the repeat's.

Every run passed: 5,606 tests (5,596 passed, 10 skipped, 1 pending) and `flow`'s 217. The
containers: each group's 0.21–0.29 GB but one group's 0.60–0.63 GB in every run (plain or
recycled), and the Gatling fixture's 0.60–0.62 GB near the end. The largest heap in use after a
full collection was 226–281 MB in every run, as in #438.

- **The same forks, recycled, now cost 16–17 % wall time** (3 forks: 352 and 353 s against 306 and
  301 s; 2 forks: 437 s against 414 s, +6 %) and 21–26 % more CPU (fork CPU +25–29 %). At 768m it
  was 5–7 %: the 384m run is faster (301–306 s against 390–400 s) and its forks shorter, so each
  extra JVM's start, container and JIT warm-up (about 25 s of a fork's 130–200 s) is a larger share.
- **A fork JVM peaks 125–165 MB lower** (mean 883–918 MB against 1,042–1,046 MB with 3 forks,
  1,008 against 1,170 with 2), against 270–300 MB at 768m: a 384m heap leaves less garbage to keep.
  The forks and their containers peak 0.75–1.0 GB lower with 3 forks (3,570–3,841 MB against
  4,584–4,587), 0.13 GB with 2, and hold 0.6–0.7 GB less on average with 3.
- **So recycling alone no longer meets the memory criterion's time bound** (§7: ≤ 5 % more wall):
  it meets the memory side (a fork JVM's −125–165 MB, the run −0.4–0.8 GB) at three times the
  time. Recycling the forks a run would have anyway only spends time.
- **But it lets a memory-limited run take one more fork in the same memory.** At each run's peak, the
  fork JVMs with their containers (the fixture's left out) came to 1.12–1.16 GB a fork with 3
  recycled forks and 1.25 GB with 2, against 1.30 GB with 3 plain and 1.46 GB with 2 (fewer forks
  run more specs each, so each is larger; `SbtGb`'s 2.5 covers that, sbt itself being 1.25–1.79 GB at
  the peaks). What decides is the run in all: 3 recycled forks peaked at 4.88–5.27 GB, within the
  6 GB that has room for 2 plain forks, and ran in 352–353 s against the 2 plain forks' 414 s
  (−15 %); 2 recycled forks peaked at 4.48 GB, within the default 5 GB slot that has room for one
  plain fork, and ran the full suite in 437 s (one fork took about 15 min with its compile at 768m,
  testing §8.1a).
- **A targeted run in the default slot** (`testOnly controllers.round.files.*`, 17 specs, beside
  other runs, twice each): 2 recycled forks (4 groups) 90 and 94 s, one plain fork 93 and 92 s; CPU
  336–343 s against 207–208 s. The same wall time for 60 % more CPU, within the same slot.

**Decision.** Built as the fallback for a memory-limited run, with the fork it frees:
`TestForks.PerRecycledForkGb` = 1.15, so that `--run-gb 6` has room for 3 recycled forks (2.5 + 3 ×
1.15 = 5.95, against the measured 4.88–5.27 GB) and the default slot for 2 (4.8, against 4.48 GB);
1.2 would leave `--run-gb 6` at 2 forks, where 3 recycled ones fit with 0.7 GB to spare. `PerForkGb` (1.35), `SbtGb` (2.5) and `--run-gb 7` for 3 plain
forks do not change, nor do CLAUDE.md's figures; testing §8.5 and workflow §4.7 say what a shared
run of 5 or 6 GB now gets. A run that names N recycled forks (`-Dwlxjury.test.recycle=on`)
reserves 2.5 + 1.15 × N GB, rounded up.

**For the maintainer.** The rule takes in the default 5 GB slot of a targeted `testOnly` on a
12-core host: such a run now starts up to twice as many JVMs, two at a time, for about the same
wall time and 60 % more CPU (above). Where that matters, `-Dwlxjury.test.recycle=off` gives the one
plain fork back; a rule that recycled only above the default slot would keep targeted runs as they
were and lose the full suite's 2 forks in 5 GB.

*Decided 2026-12-17 (the maintainer):* the rule stays as built. A targeted `testOnly` in the
default slot recycles too, and `-Dwlxjury.test.recycle=off` is the way back to one plain fork.

### Run levers (2026-12-17)

Branch `docs/test-run-levers`, on master `3b49be1c` (#440). The isolation plan's `run-levers` item
([2026-12-16-test-db-isolation-and-parallelism.md](2026-12-16-test-db-isolation-and-parallelism.md),
§2 and §3 item 2): four levers, each alone against today's base (384m forks set by the build,
`PerForkGb` 1.35, `SbtGb` 2.5, recycled forks when memory is short, targeted truncation, the shared
pool kept, precomputed hashes, no fixed waits, the Gatling fixture built in batches). Trial flags
and a trial patch in the worktree only, never committed: nothing in the build or the app changes
here. Master moved on while the runs went (#441 took database-only examples out of the Play app,
#443 fakes the shared app's Commons per example): both change the base, so a PR that adopts a lever
measures it again on its own base.

**How it was measured.** As in "Recycled forks at 384m": the full suite (with `flow`'s and Jest)
after a warm `Test/compile`, each run alone on the lock (`--lock --exclusive --timeout 2400`),
`data/cache` deleted before each (the Gatling fixture built, as on CI), OpenJDK 17.0.21, Docker
29.4.2, `mariadb:10.6.22`, the forks forced with `-Dwlxjury.test.forks=N
-Dwlxjury.test.recycle=off`, one GC log per fork, the same sampler (sbt's and each fork JVM's
`VmRSS` and CPU every second, each of the run's containers' cgroup memory and CPU) and
`/usr/bin/time` for the CPU of sbt and its children. New here, from the sixth run on: each
`docker-proxy` process's CPU every 2 s, `vmstat` every second, and every process on the host every
5 s (its CPU, and whether it runs in the worktree), so that each run's window shows what else ran.
A fork's time is its JVM's life, from the sampler.

**The host was not quiet.** The lock keeps other sbt runs out, not other work: other agents' JVMs
(an sbt build of another project, short Java tools) and the IDE ran beside most runs. The
processes that were not the run's used 128–1,967 CPU s in a run's window (up to 5 of the 12 cores;
"others" below). That load slows a run: over the nine 3-fork runs whose load was sampled and whose lever saved
nothing (the bases, `train`, `reorder1`, `cds1`, `cdsv`), the wall time rose about 0.05 s per CPU
second of others' load (a least-squares line, 0.0488 s and 301 s at none; residuals −12 to +5 s).
So each lever is compared with runs under similar load, and with the two quiet runs without a
lever that paid (`base6` 306 s at 133 CPU s, `train` 310 s at 128; #440's bases were 301 and
306 s). The first
five runs (before 10:40) have no host samplers, so their load is unknown.

**All runs**, in run order. CPU: sbt and its children (`/usr/bin/time`); containers: the run's
MariaDB containers' cgroup CPU; proxy: `docker-proxy`'s CPU; others: the CPU of every process not
of the run in its window; fork JVMs' peaks in fork order; busiest: the last fork's end against the
other forks' ends, from sbt's start. Every run passed: 5,608 tests (5,598 passed, 10 skipped, 1
pending) and `flow`'s 217.

| Run (agent-check log) | Forks | Lever | `sbt test` | Others (CPU s) | At a quiet host | CPU: sbt and children, containers, `docker-proxy` | Fork JVMs' peaks (MB) | Peak in all | Last fork's end / the others' |
|---|---:|---|---:|---:|---:|---|---|---:|---|
| base1 (`20261217-095859-22649`) | 3 | — | 336 s | — | — | 1,043 s, 301 s, — | 985, 1112, 1054 | 5.62 GB | 345 / 314–337 s |
| direct1 (`20261217-100840-53190`) | 3 | (a) | 309 s | — | — | 1,007 s, 286 s, — | 964, 1105, 1086 | 5.89 GB | 317 / 280–295 s |
| f4 (`20261217-102108-83463`) | 4 | (d) | 293 s | — | — | 1,156 s, 304 s, 97 s | 939, 1070, 1004, 1007 | 6.49 GB | 300 / 239–252 s |
| f5 (`20261217-102920-105911`) | 5 | (d) | 302 s | — | — | 1,401 s, 352 s, 119 s | 854, 904, 980, 997, 996 | 7.01 GB | 309 / 258–292 s |
| f6 (`20261217-104006-132866`) | 6 | (d) | 276 s | ≈350* | 265 s | 1,488 s, 344 s, 116 s | 911, 868, 934, 864, 841, 953 | 7.77 GB | 284 / 206–240 s |
| base2 (`20261217-104621-155463`) | 3 | — | 334 s | — | — | 985 s, 287 s, 93 s | 997, 1118, 1049 | 5.93 GB | 341 / 309–336 s |
| train (`20261217-105916-192562`) | 3 | jars first, class-load log | 310 s | 128 | 310 s | 980 s, 285 s, 90 s | 991, 1124, 1080 | 5.68 GB | 318 / 287–307 s |
| base3 (`20261217-110634-211169`) | 3 | — | 378 s | 1,470 | 313 s | 1,119 s, 330 s, 106 s | 993, 1114, 1041 | 5.64 GB | 386 / 356–380 s |
| direct2 (`20261217-111326-233661`) | 3 | (a) | 306 s | 604 | 283 s | 1,020 s, 293 s, 3 s | 971, 1110, 1034 | 6.06 GB | 315 / 282–304 s |
| cds1 (`20261217-112453-268153`) | 3 | (c) archive | 324 s | 541 | 304 s | 1,025 s, 299 s, 95 s | 980, 1110, 1066 | 5.64 GB | 338 / 310–334 s |
| f6b (`20261217-113104-288228`) | 6 | (d) | 368 s | 1,967 | 278 s | 1,597 s, 376 s, 130 s | 951, 935, 864, 854, 858, 924 | 7.42 GB | 379 / 274–332 s |
| base4 (`20261217-113800-313259`) | 3 | — | 400 s | 1,920 | 313 s | 1,129 s, 335 s, 110 s | 965, 1112, 1052 | 5.55 GB | 406 / 381–403 s |
| f4b (`20261217-114525-334476`) | 4 | (d) | 316 s | 623 | 292 s | 1,211 s, 317 s, 104 s | 920, 1031, 1008, 1031 | 6.52 GB | 322 / 256–276 s |
| reorder1 (`20261217-115129-352537`) | 3 | jars first | 333 s | 605 | 310 s | 1,049 s, 302 s, 97 s | 978, 1102, 1063 | 5.79 GB | 342 / 314–338 s |
| base5 (`20261217-115923-374172`) | 3 | — | 361 s | 1,480 | 295 s | 1,074 s, 318 s, 102 s | 972, 1124, 1066 | 5.62 GB | 368 / 337–361 s |
| direct3 (`20261217-120840-397099`) | 3 | (a) | 322 s | 1,092 | 275 s | 1,067 s, 296 s, 3 s | 989, 1124, 1075 | 5.56 GB | 335 / 301–322 s |
| cdsv (`20261217-121750-418853`) | 3 | (c) archive, `-Xshare:on`, class-load log | 328 s | 514 | 309 s | 1,004 s, 298 s, 96 s | 991, 1126, 1051 | 5.64 GB | 336 / 306–330 s |
| f6c (`20261217-122426-439131`) | 6 | (d) | 286 s | 527 | 267 s | 1,513 s, 348 s, 119 s | 917, 890, 940, 866, 841, 956 | 7.93 GB | 292 / 201–250 s |
| base6 (`20261217-123013-459373`) | 3 | — | 306 s | 133 | 306 s | 980 s, 284 s, 91 s | 982, 1111, 1079 | 5.62 GB | 314 / 286–305 s |
| f5b (`20261217-123552-474173`) | 5 | (d) | 257 s | 137 | 257 s | 1,328 s, 324 s, 105 s | 856, 871, 937, 908, 1001 | 7.27 GB | 264 / 217–248 s |
| direct4 (`20261217-124040-489985`) | 3 | (a) | 284 s | 187 | 281 s | 959 s, 272 s, 3 s | 967, 1103, 1074 | 5.62 GB | 291 / 263–281 s |
| f6d (`20261217-124604-505130`) | 6 | (d) | 299 s | 876 | 263 s | 1,528 s, 359 s, 120 s | 922, 888, 912, 866, 833, 961 | 8.09 GB | 306 / 206–253 s |
| f4c (`20261217-125135-523810`) | 4 | (d) | 337 s | 1,044 | 292 s | 1,241 s, 329 s, 108 s | 944, 1007, 1012, 1038 | 5.95 GB | 346 / 270–300 s |
| base7 (`20261217-125746-542603`) | 3 | — | 355 s | 1,116 | 307 s | 1,086 s, 316 s, 102 s | 974, 1150, 1054 | 5.61 GB | 364 / 335–351 s |

\* `f6` ran before the host sampler: its others' load is estimated from `vmstat` (8.1 cores busy
against the run's own 6.9). "At a quiet host" is the run's time less 0.0488 s per CPU second of
others' load above 130 (the quiet bases'), the line's slope.

#### (d) More forks: the largest saving

| Forks | Runs (others, CPU s) | `sbt test`; at a quiet host | CPU of sbt and its children | Peak in all | `--run-gb` (2.5 + 1.35 × N) | Last fork's end / the others' |
|---|---|---:|---:|---:|---:|---|
| 3 | base1–base7 (7 runs; 133–1,920) | 306–400 s; 295–313 s, median 307 s | 980–1,129 s | 5.55–5.93 GB | 7 (6.55) | base6: 314 / 286–305 s |
| 4 | f4, f4b, f4c (unknown, 623, 1,044) | 293, 316, 337 s; 292 s and 292 s | 1,156–1,241 s | 5.95–6.52 GB | 8 (7.9) | 300 / 239–252, 322 / 256–276, 346 / 270–300 s |
| 5 | f5, f5b (unknown, 137) | 302, 257 s; 257 s | 1,328–1,401 s | 7.01–7.27 GB | 10 (9.25) | 309 / 258–292, 264 / 217–248 s |
| 6 | f6, f6b, f6c, f6d (≈350, 1,967, 527, 876) | 276–368 s; 263–278 s, median 266 s | 1,488–1,597 s | 7.42–8.09 GB | 11 (10.6) | 284 / 206–240, 292 / 201–250, 306 / 206–253 s |

- **Wall time against forks.** At a quiet host (the runs' times less their others' load, by the
  line above) 3 forks take about 307 s (295–313), 4 forks 292 s (−15 s, −5 %), 5 forks 257 s
  (−50 s, −16 %; one quiet run, the other 5-fork run's load was not sampled) and 6 forks 263–278 s
  (median 266 s, −41 s, −13 %). The quiet runs alone say the same: 3 forks 306 and 310 s, 5 forks
  257 s. Beyond 5 nothing more: the sixth fork adds as much contention as it takes work.
- **CPU.** The run's CPU grows with the forks: 980–1,129 s at 3, 1,156–1,241 s at 4, 1,328–1,401 s
  at 5, 1,488–1,597 s at 6 (+50 %); the forks' own 863–1,029 s, 1,057–1,134 s, 1,232–1,299 s and
  1,387–1,483 s. Each fork is a JVM that starts, loads its classes and compiles the same hot code,
  and a MariaDB container. The host was busy 4.7–4.8 of its 12 cores on average in the quiet
  3-fork runs and 7.4 in the quiet 5-fork run.
- **The busiest fork.** `project/test-durations.tsv` balances the groups by the one-fork times
  (expected 218 s each at 4). Under N forks the database- and page-heavy specs slow more than the
  rest (`FlywayUpgradeSpec` 40–55 s at 3 forks, 67–93 s at 6; `RoundSourceApplySpec` 18 s at 3,
  51–77 s at 6), so the last fork ends 80–105 s after the earliest at 6 forks, 45–75 s at 4 and 5, 25–35 s at 3
  (the table). A balance measured at N forks would shorten the tail.
- **Memory against `--run-gb`.** Peak in all 6.0–6.5 GB at 4 forks (`--run-gb` 8), 7.0–7.3 GB at 5
  (10), 7.4–8.1 GB at 6 (11): each within 2.5 + 1.35 × N. A fork JVM peaks lower with more forks
  (840–960 MB at 6 against 970–1,130 MB at 3), since each runs fewer specs.
- **The specs pass at 6 forks** in all four runs, the lock and timing specs included
  (`HandlerLocksSpec`, the `LockWaits` specs, `WallTimeCheckSpec`, the job specs), also in `f6b`
  beside 5 cores of others' load: 5,608 tests, no failure, in each of the nine runs at 4–6 forks.
- **What it would take.** `TestForks`' default is one fork per 4 cores, at most 3. A run admitted
  alone on the lock (`AGENT_CHECK_ADMITTED_ALONE=yes`) with the memory for it (`--run-gb 10`) could
  get 5 on 12 or more cores; shared runs keep today's rule, so the host's three slots still hold
  at most 9 forks. CI's 4 cores gain nothing (CI sets 3 forks on 4 cores already). A change in
  `TestForks.plan` and `TestForksSpec`, testing §8.5's and workflow §4.7's figures, a
  `--run-gb 10` in the documented full-suite command, and 5 against 6 measured again on a quiet
  host in that PR (one quiet 5-fork run here). A durations file measured at 5 forks would also
  shorten the tail.

#### (a) The database's own address: the next saving

`SharedTestDb` takes Testcontainers' `jdbcUrl`, `jdbc:mariadb://localhost:<mapped port>/wlxjury`,
so every statement goes through Docker's userland proxy (`docker-proxy`, one process per mapped
port and address family). Testcontainers gives the container's own address on Docker's network
(`container.getContainerInfo.getNetworkSettings.getNetworks`, here 172.17.0.x on the default
bridge), reachable from the host on Linux. The trial patch (`-Dwlxjury.test.db-direct=true`)
replaced the host and port in the URL `SharedTestDb` hands out, and in its migration run, with
that address and 3306; every spec that derives its URL from `SharedTestDb.jdbcUrl` followed (the
migration specs' scratch databases among them). The Gatling fixture's, `SchemaBaselineSpec`'s and
`QueryPlanSpec`'s own containers kept the mapped port. Docker's `userland-proxy: false` was not
tried: it is a daemon-wide setting that needs Docker restarted under the other builders' runs.

| Run (others, CPU s) | `sbt test` | Against the base | Forks' CPU | Containers' CPU | `docker-proxy` |
|---|---:|---:|---:|---:|---:|
| direct1 (unknown) | 309 s | base1, base2: 334, 336 s (unknown load) | 911 s | 286 s | — |
| direct2 (604) | 306 s | line 331 s: −25 s | 916 s | 293 s | 3 s |
| direct3 (1,092) | 322 s | line 354 s: −32 s | 947 s | 296 s | 3 s |
| direct4 (187) | 284 s | quiet bases 306, 310 s: −22 to −26 s | 863 s | 272 s | 3 s |

- **About 25 s of a 3-fork run (8 %):** 284 s against the quiet bases' 306–310 s, and 24–32 s
  under the line of the loaded runs. `docker-proxy`'s 90–130 s of CPU a run goes (3 s remain:
  the Ryuk containers' ports). The forks' and containers' CPU stay as they were: the saving is
  latency, about 35 µs a statement (about 0.7 million statements a fork).
- **CI:** GitHub's Ubuntu runners run Docker Engine on the host, so the bridge address is
  reachable there too, and the proxy's CPU competes with the 3 forks on 4 cores; not measured on
  CI.
- **macOS and Windows:** Docker Desktop runs the containers in a VM whose bridge the host can't
  reach, nor can a rootless Docker's or Podman's, nor a remote `DOCKER_HOST` or Testcontainers
  Cloud. So the direct address must be a Linux-only choice with a fallback.
- **What it would take** (its own PR, test code only): in `SharedTestDb`, when the Docker host is
  local (Testcontainers' `DockerClientFactory` host is `localhost` on a Unix socket) and the
  container has a bridge address, try a TCP connect to it with a short timeout and use it, else the
  mapped port; `-Dwlxjury.test.db-direct=off` to force the mapped port; the same for the Gatling
  fixture's container; one line in testing §2.2. `TestDocker` and the rest stay.
- **Done 2026-12-17 in #449** (`db-direct`, decided as recommended): `db.TestDbAddress` picks the
  URL of every container the tests start (the shared test database, the Gatling fixture,
  `QueryPlanSpec`'s and `SchemaBaselineSpec`'s); on Linux with Docker on a local Unix socket, a
  JDBC probe (2 s connect timeout) of the bridge address that must find the container's own
  server (`@@hostname`), else the mapped port; `-Dwlxjury.test.db-direct=auto|false|true` (`true`
  fails the start where `auto` falls back); one `[test-db]` line per container, which CI's `sbt
  test` job lists (testing §2.2a). Measured again on its base (master `0ef93ec9`, after #441 and
  #443), alternating, each run alone on the lock (`--exclusive --timeout 2400`), 3 forks,
  `-Dwlxjury.test.recycle=off`, `data/cache` deleted before each; "at a quiet host" as above:

  | Run (others, CPU s) | Path | `sbt test` | At a quiet host | CPU: sbt and children | `docker-proxy` |
  |---|---|---:|---:|---:|---:|
  | auto1 (99) | direct | 272 s | 272 s | 912 s | 0 s |
  | off1 (158) | mapped port (`=false`) | 303 s | 302 s | 932 s | 91 s |
  | auto2 (349) | direct | 279 s | 268 s | 913 s | 0 s |
  | off2 (486) | mapped port (`=false`) | 317 s | 300 s | 941 s | 95 s |

  About −31 s (−10 %) of a 3-fork full run (270 s against 301 s at a quiet host; −31 and −38 s
  pair by pair), the proxy's 91–95 CPU s gone, 5,627 tests passing on both paths. CI's runners
  take the direct path in every fork and for the Gatling fixture: the PR's two `sbt test (10.6)`
  runs took `test` 302 and 277 s (jobs 9:31 and 9:07), against 401–512 s (jobs 11:16–14:13) for
  five other PRs' runs that afternoon (master's pushes, with `QueryPlanSpec`: 439–465 s); CI's
  times vary by run, so that is two runs, not a measurement.

#### (c) AppCDS of the library jars: no saving

#425 rejected C1 alone (+20 % on the five slowest specs) and #435 ("Lambda classes in the test
JVMs", `appcds-archive`) found that Scala's lambdas are never archived, that the archive refuses
class directories and is dropped when a jar changes, and that the JVMs ran 3–5 % faster on specs
without a database. New here: a static archive of the JDK's and the library jars' classes only,
for the forks of a full run.
- **Built cheaply and kept valid:** one training run with `-Xlog:class+load` (`train` above) gave
  19,552 classes (3,872 of the JDK, 15,680 from coursier's jars); `java -Xshare:dump` with that list
  and the coursier jars as the class path took 31 s and wrote 184 MB. The forks' class path had to
  put the coursier jars first (`set Test / fullClasspath`, the class directories and the
  scalawiki jars after them: those have an `application.conf` and a `logback.xml` that would
  otherwise win, and change when scalawiki is published again). No file is in both a class
  directory and a coursier jar. The archive stays valid until a library jar changes (a dependency
  update); a stale archive turns sharing off silently (`-Xshare:auto`), the JDK's own archive with
  it.
- **Used:** with `-Xshare:on` (which fails a JVM that can't map it), 16,453–18,413 classes a fork
  came from the archive, 160–324 from jars. The archive's heap objects are ignored under the forks'
  serial collector (JDK 17 maps them only under G1).
- **No saving:** `cdsv` (archive, class-load log) 328 s at others 514 against `train` (the same
  class path and log, no archive) 310 s at 128, which is on the line at 514; `cds1` 324 s at 541
  against `reorder1` (the class path alone) 333 s at 605. The forks' CPU: 903 and 908 s against
  878 and 939 s. The forks' peak RSS is the same. Reading 16–18 thousand classes from the archive
  instead of the jars saves a few seconds a fork at most, within the noise of a 300 s fork.
- So not worth a training run and a class path order of its own. Not taken.

#### (b) The `SET autocommit` round trips: no setting skips them

The 195,003 `SET autocommit = ?` of the profiled one-fork run (about 14 s of wall there, about
5 s a fork at 3) are not redundant: neither the driver nor the pool sends one when the state is
unchanged. From the source jars of the versions on the test class path (mariadb-java-client 3.5.3,
HikariCP 5.0.1, scalikejdbc-core 4.3.5):
- **Connector/J** `Connection.setAutoCommit` returns at once when the value equals the server's
  `SERVER_STATUS_AUTOCOMMIT` flag, which every reply carries; `setReadOnly` sends nothing on a
  plain connection; `setTransactionIsolation` already skips an unchanged level through the
  server's session tracking (MariaDB 10.2+), so `useLocalSessionState` adds nothing.
- **HikariCP** resets autocommit on return (`PoolBase.resetConnectionState`) only when the
  connection's dirty bit is set and the value differs from the pool's default.
- **ScalikeJDBC** `Tx.begin` calls `setAutoCommit(false)` and `Tx.commit` and `rollback` call
  `setAutoCommit(true)`: two real changes per transaction, the third round trip being the
  `COMMIT` (96,310 `COMMIT`s: 192,620 of them; the other 2,383 at rollbacks).

The candidate settings make it worse or unsafe: the pool's `autoCommit=false` keeps the two per
transaction (ScalikeJDBC sets it back on, the pool resets it off) and adds two to every
`autoCommit`/`autoSession` call; ScalikeJDBC's `GlobalSettings.jtaDataSourceCompatible` skips its
calls, so `localTx` would run without a transaction. What would remove one of the three round trips
is an explicit `START TRANSACTION` on a connection left in autocommit (its `COMMIT` leaves
autocommit on): a connection wrapper, or the application's own transaction runner of the explicit
sessions plan. That is at most about 97,000 statements, about 7 s at one fork and 2–3 s of a
3-fork run. Nothing was measured, since there is no setting to measure; the statements were counted
in "Where the run's time goes". **Production** would share any such change: it would gain one round
trip per transaction (a fraction of a millisecond on its LAN) and risk transaction semantics in a
wrapper. Not worth its own PR; a note for the runner's design.

#### Ranked, and what each would take

1. **(d) 5 forks for a run alone on the lock: about 50 s of a quiet 3-fork run's 306–310 s
   (−16 %),** for 1.4 GB more at the peak (7.3 against 5.6 GB) and a third more CPU. 4 forks save
   about 15 s; 6 no more than 5. A `TestForks` rule and its spec, the docs' figures, and a
   durations file measured at the default N.
2. **(a) The container's own address: about 25 s (8 %)** at 3 forks, `docker-proxy`'s 90–130 CPU s
   with it, no memory. Test code only (above), Linux only, with the mapped port as the fallback.
   Not measured together with (d); the proxy's latency is per statement in every fork, so it
   should save at 5 forks too.
3. **(c) AppCDS of the library jars: none measurable.** Not taken.
4. **(b) `SET autocommit`: no setting exists;** at most 2–3 s of a 3-fork run through a wrapper or
   the runner. Not taken.

**Questions for the maintainer, all decided 2026-12-17** (word labels, [docs README](../README.md) §4):
- **fork-cap.** Give a full run admitted alone on the lock, with `--run-gb 10`, 5 forks on a host
  of 12 or more cores, and keep shared runs at one fork per 4 cores, at most 3 (and CI at 3)? About
  50 s of 307 (−16 %), 1.4 GB more at the peak, a third more CPU; the fourth fork alone saves only
  15 s. Options: `alone-five` (recommended), `four` (any run with the room gets 4), `keep-three`.
  **Decided 2026-12-17 (the maintainer), as recommended: `alone-five`;** its own PR, which
  measures 5 against 6 again on its base. **Done 2026-12-17 in #448** ("5 forks alone on the lock",
  below: 5 kept).
- **db-direct.** Connect the tests to the container's own address on Linux, with a probe and the
  mapped port as the fallback and `-Dwlxjury.test.db-direct=off` to force it (test code only, its
  own PR)? About 25 s of a 3-fork run (8 %), no memory, `docker-proxy`'s 90–130 CPU s gone.
  Recommended: `yes`; `no` keeps the mapped port everywhere. **Decided 2026-12-17 (the
  maintainer), as recommended: `yes`,** its own test-only PR.
- **appcds-drop.** Close `appcds-archive` for the test JVMs: no measurable saving from a library
  archive either? Recommended: `yes`. **Decided 2026-12-17 (the maintainer), as recommended:
  `yes`.**
- **autocommit-production.** No driver or pool setting removes the `SET autocommit` round trips,
  so nothing changes in production's pool or driver; at most one of the three round trips per
  transaction could go, through a wrapper or the explicit sessions plan's transaction runner
  (`START TRANSACTION` on an autocommit connection): note it for the runner's design, no PR of its
  own? Recommended: `runner-note`; `none` drops it. **Decided 2026-12-17 (the maintainer), as
  recommended: `runner-note`;** the note is in the [explicit sessions plan](2026-12-16-explicit-db-sessions.md),
  §3 item 1.

#### 5 forks alone on the lock (2026-12-17, #448)

`fork-cap` = `alone-five` built: `TestForks.plan` gives 5 forks to a run that `agent-check.py`
admitted alone (`AGENT_CHECK_ADMITTED_ALONE=yes`) on 12 or more cores when its figure has room for
5 (`forksFor`: `--run-gb 10`); `-Dwlxjury.test.forks` still wins, shared runs and CI keep one per
4 cores, at most 3. A run alone never waited for memory, so `agent-check.py` now admits it as no
more than the memory available then (`alone_room`): with less than 9.25 GB free the build falls
back to 3 instead of overcommitting.

**How it was measured.** As above: the full suite after a warm `Test/compile`, each run
`--lock --exclusive --run-gb 10 --timeout 2400`, `data/cache` deleted before each,
`-Dwlxjury.test.recycle=off` and `-Dwlxjury.test.forks=N` (the `*d` runs without it: the new
default, whose log line said 5 groups), alternating 3, 5 and 6 with the db-direct builder's runs
between. A lighter sampler: the run's process tree's RSS and its new containers' cgroup memory
every second (peak in all), `/usr/bin/time` for the CPU of sbt and its children, the containers'
and `docker-proxy`'s CPU, and the host's busy CPU, so that "others" is the host's less the run's.
"At a quiet host" uses the line above (0.0488 s per CPU s of others above 130). Two bases: first
on #446 (`a`–`c`), then, once the container's own address (#449, `db-direct`) was merged, on that
base (`d`–`f`; no `docker-proxy` CPU, 10 more tests). Every run passed: 5,618 tests (5,628 on
#449) and `flow`'s 217.

| Run | Base | Forks | `sbt test` | Others (CPU s) | At a quiet host | CPU: sbt and children, containers, `docker-proxy` | Peak in all |
|---|---|---:|---:|---:|---:|---|---:|
| a3 | #446 | 3 | 359 s | 1,300 | 302 s | 1,064 s, 318 s, 104 s | 5.59 GB |
| a5 | #446 | 5 | 249 s | 67 | 249 s | 1,183 s, 316 s, 102 s | 6.97 GB |
| a6 | #446 | 6 | 309 s | 1,085 | 262 s | 1,410 s, 362 s, 129 s | 7.67 GB |
| b3 | #446 | 3 | 350 s | 1,078 | 304 s | 1,023 s, 309 s, 101 s | 5.79 GB |
| b5d | #446 | 5 | 267 s | 422 | 253 s | 1,222 s, 325 s, 106 s | 7.11 GB |
| b6 | #446 | 6 | 306 s | 967 | 265 s | 1,411 s, 357 s, 127 s | 7.60 GB |
| c5 | #446 | 5 | 275 s | 589 | 253 s | 1,229 s, 336 s, 111 s | 7.17 GB |
| c6 | #446 | 6 | 260 s | 152 | 259 s | 1,341 s, 338 s, 114 s | 7.78 GB |
| c3 | #446 | 3 | 317 s | 488 | 300 s | 953 s, 295 s, 95 s | 5.70 GB |
| d3 | #449 | 3 | 279 s | 365 | 268 s | 899 s, 270 s, 0 s | 5.59 GB |
| d5 | #449 | 5 | 254 s | 612 | 230 s | 1,220 s, 328 s, 0 s | 6.75 GB |
| d6 | #449 | 6 | 249 s | 196 | 246 s | 1,326 s, 329 s, 0 s | 7.84 GB |
| e3 | #449 | 3 | 290 s | 597 | 267 s | 940 s, 281 s, 0 s | 5.83 GB |
| e5d | #449 | 5 | 277 s | 942 | 237 s | 1,258 s, 330 s, 0 s | 6.76 GB |
| e6 | #449 | 6 | 247 s | 280 | 240 s | 1,327 s, 335 s, 0 s | 7.53 GB |
| f5 | #449 | 5 | 266 s | 779 | 234 s | 1,242 s, 328 s, 0 s | 6.72 GB |
| f6 | #449 | 6 | 249 s | 208 | 245 s | 1,329 s, 330 s, 0 s | 7.57 GB |

- **On #449's base** 3 forks take 279–290 s (267–268 s at a quiet host), 5 forks 254–277 s
  (230–237 s), 6 forks 247–249 s (240–246 s). No two runs of 5 and 6 had equal load: the 6-fork
  runs were the quiet ones (others 196–280 CPU s), the 5-fork runs had 612–942. Raw, 6 is 5–30 s
  faster; at a quiet host 5 is 5–15 s faster. On #446's base the two quietest runs were a 5 and a
  6 at about equal load: `a5` 249 s at 67, `c6` 260 s at 152.
- **5 against 3:** about 35 s (−13 %) at a quiet host on #449's base, about 50 s (−17 %) on #446's,
  as "Run levers" found.
- **Memory:** peak in all 6.7–7.2 GB at 5 forks, 7.5–7.8 GB at 6, 5.6–5.8 GB at 3; within
  `--run-gb 10` for 5 (and 11 for 6). 6 forks take about 0.8 GB and 100 CPU s more than 5.
- **So 5 stays the default:** 6 is not clearly better (faster only in the runs that had less of
  the others' load, slower at equal or adjusted load), and costs memory and CPU.

The scripts, sampler files, GC logs, the trial patch and the archive are in the builder's ignored
scratch folder of the worktree, not in the repository.

### Parallel spike (2026-12-20)

The explicit-sessions plan's `parallel-spike` row
([2026-12-16-explicit-db-sessions.md](2026-12-16-explicit-db-sessions.md), §4 and §7): how much running
examples or specs at once would save, and what collides when they do. A measurement only: trial switches in a
patch, never committed to master. Branch `docs/parallel-spike-results`; every cell on master `dd3a99ed` (#539;
its code is #538's `8b8fa496`), before #540 (`37647c9e`, merged during the runs), whose `LiveWikimedia` scopes
the cells therefore don't have. **The tools and the raw data** are on the branch `docs/parallel-spike-tools` (kept,
not for merge): the trial patch with its new files (`SpikeTrial`'s pool sampler and borrow timer, the barrier, the
probe specs), the cell runner, the classifier, the no-contention model, each cell's `metrics.json` and the
parallel-only lists. `target/checks/` (the agent-check logs cited below by name) is not in the repository.

**The cells' names.** `today`: today's setup (each spec `sequential`, the cleanup before each example, pool 8);
`e`: examples in flight, the cleanup once per spec; `s`: specs in flight; `b`: specs in flight with the barrier
cleanup (below); `base14`: the 14 `RollbackDbSpec` files only. `fN`: N forks; `tN`: N examples in flight
(`specs2ThreadsNb`); `sN`: N specs in flight; `pN`: a pool of N; `-a`, `-b`, `-c`: the first, second and third run
of the same cell; `-exclean`, `-specclean`, `-forkclean`: specs in flight with the cleanup before each example,
once per spec or once per fork. (The two `-forkclean` cells' folders under `target/checks/spike/` are named `-a`.)

**The spec set.** The 145 spec classes that extend `testkit.DbSpec` (123) or `testkit.RollbackDbSpec` (22), from
the compiled test classes; the row's 124 `DbSpec` files count `SpecBasesSpec`, whose `extends DbSpec` is in a
string. 1,524 examples. A cell is one `sbt testOnly` of the set (`-Dwlxjury.test.forks=N
-Dwlxjury.test.recycle=off`, the trial properties on sbt's command line, the groups balanced over the set only),
alone on the lock (`agent-check.py --lock --exclusive`), after one warm `Test/compile`. Today's setup ran three
times at each fork count (`-a`, `-b`, `-c`); a cell with a setting ran once, since none ran green and what it
measures is its failures and the pool, not its time.

**The host.** 12 cores, 62 GB, OpenJDK 21.0.13, sbt 1.13.1, `mariadb:10.6.22`. **The tests' containers run on the
host's own Docker (Docker 29.4.2, `/var/run/docker.sock`), not in Rancher Desktop's VM:** Testcontainers'
`~/.testcontainers.properties` picks `UnixSocketClientProviderStrategy`, the default socket, while the `docker`
CLI's current context is Rancher Desktop's. So the VM (raised to 8 CPUs and 16 GB for this spike; qemu, KVM) ran
none of these runs (its CPU in a cell: 0.2 s), and it bounded none of §12's earlier fork measurements either;
each fork reached its container at the container's own address (testing §2.2a's probe). Another builder's runs
took the lock between cells; no cell ran beside another run. "Others" below is the host's busy CPU less the run's
(sbt and its children, the containers): IDE and agent processes, 13.5–149 CPU s in a cell of the
whole set (8–11 in the 14-file cells).

**How a cell was sampled.** The run's process tree's RSS every second (sbt, each fork JVM), each container's
cgroup memory peak and CPU, the host's and the VM's CPU (`/proc/stat`, qemu's process), the CPU of sbt and its
children (`getrusage`); in each fork the shared pool sampled every 10 ms (active, idle, threads waiting) and every
borrow timed (HikariCP's metrics tracker: the wait, the time held, timeouts); each fork's spec order (each
`beforeAll`'s time); JUnit reports, every failure classified by cause from its message; a thread dump of each fork
at 400 s.

#### What the trial had to find first

Three things in the build decided what the two settings mean. Each was found by a probe spec (six examples
that sleep, counting how many run at once, and two such specs counting how many are open at once):

1. **No spec runs its examples at once today, whatever it says.** Play's sbt plugin (`PlaySettings`) adds
   `Tests.Argument(Specs2, "sequential", "true", "junitxml", "console")` to `Test / testOptions`, so every specs2
   spec in this build runs its examples one after another. The row's baseline, "14 of `RollbackDbSpec`'s 22
   files already run their examples at once at the default 12", is not so: they run one at a time like the rest.
   Taken out (the trial drops `sequential true` from that argument), the probe ran all 6 of its examples at
   once. Run at once, those 14 files fail: 22 examples of 111 at 12 in flight (19 deadlocks among their rolled-back
   transactions' inserts of fixed ids, 3 duplicate keys), 14 at 4 (`base14-t12`
   `20261220-093547-807286`, `base14-t4` `20261220-093604-808584`; green one at a time, `base14-today`
   `20261220-084042-747755`). A rolled-back example still takes InnoDB's locks on the keys it inserts.
2. **specs2 runs the examples on its own pool, `specs2ThreadsNb`, not on `threadsnb`'s.** With `threadsnb 4` the
   probe still ran all 6 at once (the pool's default is `max(cores, 4)`, 12 here, so 6 is the probe's own size);
   with `specs2ThreadsNb 4` exactly 4. At 1 it
   deadlocks (a thread dump: the pool's one thread waits on the examples it queued; `probe-t1`, stopped). And a
   spec in flight holds one of those threads while it waits on its examples, so S specs in flight need a pool of
   about 2S (at `specs2ThreadsNb` 2, two specs ran one after another; at 4, at once). So *examples in flight* is
   `specs2ThreadsNb` (with `threadsnb` the same), 2 or more; 1 is `sequential`.
3. **Specs in flight needs `Test / parallelExecution` as well as `Test / testForkedParallel`.** sbt forks a group's
   specs in parallel only when both are on (`Defaults`: the forked group's `parallel` is `parallelExecution &&
   testForkedParallel`); the build turns `parallelExecution` off at one fork. The forked JVM then runs its specs
   on a pool of `Runtime.availableProcessors` threads (`sbt.ForkMain`), which is the bound; the trial sets it
   with `-XX:ActiveProcessorCount=S` on the fork (and `-XX:CICompilerCount=4`, the JIT's count at 12 cores, so
   that S doesn't change the compiler threads too). The flag changes everything else that reads the processor
   count as well, and the trial did not pin those: the GC's threads, the ForkJoin common pool, Play's and Pekko's
   dispatchers in a test app, and specs2's own defaults.

**The cleanup.** The row moves the cleanup to once per spec. That alone, one example at a time, fails 1,072 of
the 1,524 examples in 111 of the 145 specs (`e-f1-t1-p8-a` `20261220-084614-754584`): 1,018 duplicate keys
(contest 10, round 1, a fixed email or page id that the spec's earlier example committed), 43 assertions over
rows another example of the spec left (counts, whole lists) and 11 errors. So no setting can be timed on the
whole set before `db-assigned-ids`: a failing example ends early. Three cleanups were tried:
- **once per spec** (`spec`), for examples in flight;
- **once per fork** (`fork`), for specs in flight, whose per-spec cleanup would wipe the specs beside it;
- **a barrier** (`barrier`): the cleanup before each example kept, but it waits until no example of another spec
  is running, and holds new ones back while it runs (a fair semaphore around each example, outside the spec's own
  `before`). Specs in flight then collide only across specs.

#### Examples in flight (1 fork, the cleanup once per spec)

`DbSpec` not `sequential`, Play's `sequential true` dropped, `specs2ThreadsNb` and `threadsnb` at the setting, the
pool at the setting's sizes. "Fork times" are not comparable here: a failing example ends early, and one that waits
on a lock (10 s, testing §2.3) ends late. Today's setup first, on the same set. Every cell: 1,524 examples; fork JVM
0.63–0.87 GB, its container 0.24–0.26 GB.

| Cell (log) | Fork times s | Failed | Causes | Peak in all GB | CPU s: run / containers / others | Pool: peak active / avg active / peak waiting (over forks: the max / the sum / the max) | Waits / timeouts |
|---|---|---:|---|---:|---|---|---|
| today-f1-a (`20261220-084337-750830`) | 147 | 0 | — | 1.92 | 164 / 61 / 79 | 6 / 0.90 / 6 | 0.3 s / 0 |
| e-f1-t1-p8-a (`20261220-084614-754584`) | 56 | 1072 | fixed ids/keys 1018, assertion 43, other error 11 | 1.9 | 122 / 13 / 34 | 5 / 0.55 / 15 | 0.1 s / 0 |
| e-f1-t2-p2-a (`20261220-101508-877349`) | 175 | 1111 | fixed ids/keys 1000, assertion 53, deadlock 22, other error 19, cleanup guard 7, lock wait 5, pool timeout 4, row deleted under it 1 | 1.88 | 122 / 10 / 119 | 2 / 1.46 / 13 | 194.3 s / 4 |
| e-f1-t2-p4-a (`20261220-103845-911524`) | 102 | 1108 | fixed ids/keys 1001, assertion 52, deadlock 24, other error 19, cleanup guard 10, row deleted under it 2 | 2.27 | 119 / 11 / 81 | 4 / 0.26 / 2 | 0.1 s / 0 |
| e-f1-t2-p8-a (`20261220-102451-892587`) | 69 | 1111 | fixed ids/keys 1008, assertion 57, deadlock 20, other error 16, cleanup guard 8, row deleted under it 2 | 1.87 | 119 / 10 / 42 | 6 / 0.40 / 10 | 0.1 s / 0 |
| e-f1-t4-p4-a (`20261220-101814-882029`) | 86 | 1138 | fixed ids/keys 946, deadlock 91, assertion 61, other error 23, cleanup guard 13, pool timeout 4 | 1.83 | 122 / 12 / 59 | 4 / 2.00 / 11 | 120.4 s / 4 |
| e-f1-t4-p8-a (`20261220-093621-809865`) | 110 | 1135 | fixed ids/keys 949, deadlock 90, assertion 55, other error 24, cleanup guard 16, row deleted under it 1 | 1.86 | 122 / 11 / 66 | 7 / 0.30 / 4 | 0.1 s / 0 |
| e-f1-t4-p16-a (`20261220-102610-894952`) | 98 | 1135 | fixed ids/keys 967, deadlock 77, assertion 54, other error 22, cleanup guard 12, row deleted under it 3 | 2.15 | 122 / 11 / 62 | 8 / 0.28 / 2 | 0.1 s / 0 |
| e-f1-t8-p8-a (`20261220-101950-885480`) | 115 | 1148 | fixed ids/keys 944, deadlock 121, assertion 51, other error 22, cleanup guard 9, row deleted under it 1 | 2.24 | 129 / 17 / 88 | 8 / 0.52 / 7 | 0.1 s / 0 |
| e-f1-t8-p16-a (`20261220-094926-831566`) | 164 | 1152 | fixed ids/keys 947, deadlock 121, assertion 55, other error 23, cleanup guard 6 | 2.2 | 130 / 16 / 110 | 9 / 0.28 / 8 | 0.1 s / 0 |
| e-f1-t8-p32-a (`20261220-102758-897689`) | 166 | 1149 | fixed ids/keys 947, deadlock 123, assertion 51, other error 20, cleanup guard 7, row deleted under it 1 | 1.83 | 137 / 18 / 133 | 8 / 0.37 / 2 | 0.1 s / 0 |
| e-f1-t12-p12-a (`20261220-102155-888585`) | 166 | 1159 | fixed ids/keys 922, deadlock 150, assertion 59, other error 22, cleanup guard 5, row deleted under it 1 | 1.85 | 135 / 16 / 118 | 12 / 0.30 / 2 | 0.1 s / 0 |
| e-f1-t12-p24-a (`20261220-093821-812728`) | 166 | 1154 | fixed ids/keys 926, deadlock 148, assertion 53, other error 21, cleanup guard 6 | 1.92 | 132 / 15 / 115 | 12 / 0.24 / 8 | 0.1 s / 0 |
| e-f1-t12-p32-a (`20261220-103307-905455`) | 188 | 1159 | fixed ids/keys 948, deadlock 131, assertion 53, other error 22, cleanup guard 5 | 2.21 | 130 / 13 / 149 | 11 / 0.12 / 8 | 0.1 s / 0 |

#### Specs in flight (1 fork, each spec `sequential` inside)

`Test / testForkedParallel` and `parallelExecution` on, `-XX:ActiveProcessorCount=S`, `specs2ThreadsNb` 2S. With
today's cleanup before each example (`exclean`), one spec's cleanup deletes the rows of the examples running in
the others (510 guard failures at 4: rows written while the cleanup ran; 136 foreign-key failures: a parent row
deleted under an insert); once per spec (`specclean`) or once per fork (`forkclean`), the examples of each spec meet the
rows of the spec's own earlier examples, as in the 1-thread cell above; with the barrier, only other specs' rows.
Two rows are not comparable with the rest: `s-f1-s4-p8-specclean`'s reports list 1,566 test cases, the 1,524
examples and 42 failed `beforeAll` steps (its per-spec cleanup failing beside other specs); and `b-f1-s4-p8-a`'s
269 CPU s include a recompile of 146 test sources (the barrier's first batch), so its CPU is left out below.

| Cell (log) | Fork times s | Failed | Causes | Peak in all GB | CPU s: run / containers / others | Pool: peak active / avg active / peak waiting (over forks: the max / the sum / the max) | Waits / timeouts |
|---|---|---:|---|---:|---|---|---|
| today-f1-a (`20261220-084337-750830`) | 147 | 0 | — | 1.92 | 164 / 61 / 79 | 6 / 0.90 / 6 | 0.3 s / 0 |
| s-f1-s2-p4-exclean (`20261220-100325-855637`) | 70 | 636 | cleanup guard 225, other error 207, assertion 89, row deleted under it 75, fixed ids/keys 39, deadlock 1 | 1.94 | 130 / 25 / 40 | 4 / 0.98 / 3 | 0.5 s / 0 |
| s-f1-s4-p8-exclean (`20261220-100047-848639`) | 45 | 1200 | cleanup guard 510, other error 240, fixed ids/keys 179, row deleted under it 136, assertion 113, deadlock 21, lock wait 1 | 2.02 | 136 / 21 / 28 | 5 / 1.54 / 3 | 0.1 s / 0 |
| s-f1-s4-p8-specclean (`20261220-100255-853997`) | 20 | 755 | fixed ids/keys 588, assertion 55, cleanup guard 47, other error 47, row deleted under it 14, deadlock 4 | 2.2 | 122 / 6 / 14 | 6 / 1.08 / 3 | 0.1 s / 0 |
| s-f1-s4-p8-forkclean (`20261220-100146-850653`) | 25 | 1276 | fixed ids/keys 1139, assertion 68, other error 43, cleanup guard 17, row deleted under it 8, deadlock 1 | 1.84 | 136 / 8 / 16 | 6 / 1.03 / 7 | 0.1 s / 0 |
| s-f1-s8-p16-forkclean (`20261220-100221-852314`) | 24 | 1283 | fixed ids/keys 1150, assertion 68, other error 32, cleanup guard 26, row deleted under it 7 | 1.86 | 135 / 6 / 16 | 6 / 0.96 / 3 | 0.1 s / 0 |
| b-f1-s1-p8-a (`20261220-104124-915586`) | 150 | 0 | — | 2.08 | 166 / 62 / 88 | 6 / 0.90 / 6 | 0.3 s / 0 |
| b-f1-s2-p4-a (`20261220-104840-925552`) | 100 | 391 | fixed ids/keys 276, deadlock 69, cleanup guard 19, other error 15, assertion 10, row deleted under it 2 | 2.06 | 150 / 39 / 62 | 4 / 0.96 / 8 | 0.6 s / 0 |
| b-f1-s4-p8-a (`20261220-100822-862333`) | 71 | 592 | fixed ids/keys 412, deadlock 108, assertion 30, cleanup guard 25, other error 11, row deleted under it 6 | 2.47 | 269 / 24 / 53 | 6 / 0.98 / 2 | 0.1 s / 0 |
| b-f1-s8-p16-a (`20261220-105030-928521`) | 74 | 674 | fixed ids/keys 444, deadlock 146, assertion 38, cleanup guard 23, other error 17, row deleted under it 6 | 1.92 | 155 / 27 / 49 | 7 / 0.94 / 4 | 0.1 s / 0 |
| b-f1-s12-p24-a (`20261220-105154-931072`) | 80 | 590 | fixed ids/keys 397, deadlock 125, assertion 28, cleanup guard 24, other error 11, row deleted under it 5 | 1.94 | 158 / 33 / 48 | 8 / 0.93 / 7 | 0.3 s / 0 |

#### Forks, with and without the settings

| Cell (log) | Fork times s | Failed | Causes | Peak in all GB | CPU s: run / containers / others | Pool: peak active / avg active / peak waiting (over forks: the max / the sum / the max) | Waits / timeouts |
|---|---|---:|---|---:|---|---|---|
| today-f2-a (`20261220-101059-865415`) | 86/88 | 0 | — | 2.69 | 218 / 68 / 45 | 8 / 1.73 / 15 | 0.8 s / 0 |
| today-f3-a (`20261220-101236-868860`) | 68/70/71 | 0 | — | 3.55 | 272 / 77 / 38 | 8 / 2.49 / 7 | 0.4 s / 0 |
| today-f5-a (`20261220-101356-872604`) | 53/56/57/58/62 | 0 | — | 4.8 | 383 / 96 / 38 | 8 / 3.90 / 14 | 0.8 s / 0 |
| e-f2-t4-p8-a (`20261220-105324-933771`) | 29/108 | 1137 | fixed ids/keys 971, deadlock 79, assertion 50, other error 25, cleanup guard 10, row deleted under it 2 | 2.6 | 173 / 17 / 85 | 6 / 0.84 / 9 | 0.2 s / 0 |
| e-f2-t8-p16-a (`20261220-105523-937292`) | 28/110 | 1141 | fixed ids/keys 970, deadlock 99, assertion 47, other error 19, cleanup guard 6 | 2.87 | 181 / 22 / 89 | 8 / 1.06 / 6 | 0.3 s / 0 |
| e-f3-t4-p8-a (`20261220-105723-940652`) | 25/26/155 | 1134 | fixed ids/keys 1003, assertion 61, deadlock 35, cleanup guard 18, other error 16, row deleted under it 1 | 3.25 | 216 / 18 / 130 | 5 / 0.96 / 2 | 0.2 s / 0 |
| b-f2-s4-p8-a (`20261220-110008-945106`) | 49/63 | 566 | fixed ids/keys 389, deadlock 122, assertion 24, cleanup guard 16, other error 11, row deleted under it 4 | 2.69 | 206 / 40 / 42 | 5 / 1.86 / 3 | 0.1 s / 0 |
| b-f3-s4-p8-a (`20261220-110121-948121`) | 37/39/44 | 569 | fixed ids/keys 384, deadlock 121, assertion 25, cleanup guard 23, other error 12, row deleted under it 4 | 3.37 | 260 / 41 / 32 | 4 / 2.52 / 2 | 0.2 s / 0 |

The baseline, the 14 `RollbackDbSpec` files:

| Cell (log) | Fork times s | Failed | Causes | Peak in all GB | CPU s: run / containers / others | Pool: peak active / avg active / peak waiting (over forks: the max / the sum / the max) | Waits / timeouts |
|---|---|---:|---|---:|---|---|---|
| base14-today (`20261220-084042-747755`) | 8 | 0 | — | 1.64 | 60 / 2 / 9 | 2 / 0.32 / 0 | 0.0 s / 0 |
| base14-t1 (`20261220-084319-749504`) | 9 | 0 | — | 1.46 | 62 / 2 / 11 | 2 / 0.33 / 0 | 0.0 s / 0 |
| base14-t4 (`20261220-093604-808584`) | 8 | 14 | deadlock 11, fixed ids/keys 3 | 1.62 | 63 / 2 / 8 | 6 / 0.66 / 1 | 0.0 s / 0 |
| base14-t12 (`20261220-093547-807286`) | 8 | 22 | deadlock 19, fixed ids/keys 3 | 2.02 | 62 / 2 / 8 | 12 / 1.03 / 12 | 1.2 s / 0 |

#### What collides, by cause

Counted over the cells above. **Parallel-only** is a failure in a cell with settings that isn't one in the
same cleanup's one-at-a-time cell: for examples in flight, against `e-f1-t1-p8-a` (15 cells); for specs in flight,
against `b-f1-s1-p8-a` (the barrier one at a time: green; 6 cells). The full lists, with each example's cause and in
how many of the cells it failed, were written to `target/checks/spike/parallel-only-examples.tsv` and
`parallel-only-specs.tsv`. Those files are not in the repository; they are on the `docs/parallel-spike-tools` branch.

| Cause | The cleanup moved, 1 at a time (`e-f1-t1`) | Examples in flight, parallel-only | Specs in flight (barrier), parallel-only |
|---|---:|---:|---:|
| Fixed ids or keys: a duplicate key (contest 10, round 1, `alice@example.com`, page id 61, the database `v85_rerun`) | 1,018 | 114 | 759 |
| Fixed ids or keys: a deadlock between two inserts of them (InnoDB's locks on a duplicate key, also in rolled-back examples) | — | 56 | 229 |
| Whole-table or unscoped assertions ("exactly N rows", a list of every row, the job scheduler polling every job, the series and reuse reports, `TxRunnerSpec`'s set of every row's title) | 43 | 32 | 59 |
| The cleanup beside running examples (its guard; a parent row deleted under an insert) | — | 8 | 38 |
| The schedulers' shared buffers (`ConcurrentModificationException`, below) | — | 5 | — |
| Other errors (a row the example expected missing or another there: `None.get`, "no jurors selected") | 11 | 6 | 37 |
| A lock wait (10 s) | — | 1 | — |
| `LogCapture`, `SharedWikimedia`, the app's caches | 0 | 0 | 0 |
| Examples / specs | 1,072 in 111 | 222 in 116 | 1,122 in 129 |

**Top three causes:** fixed ids and keys (with their deadlocks: 1,018, 170 and 988), whole-table assertions (43,
32, 59), the cleanup beside running examples (8 and 38, in parallel only); then other errors (11, 6, 37).
**The helpers are not countable yet:** no failure was
`LogCapture`'s, `SharedWikimedia`'s or a cache's, because the examples of the specs that use them (7 call
`LogCapture`, 3 the Commons fakes, 6 the id-keyed caches) fail first on fixed ids: of their failures in every cell,
all but the whole-table and cleanup ones are duplicate keys or deadlocks. What the reading of the code still says
(the explicit-sessions plan's §7, with #539's refinements and #540):
- `LogCapture`: a capture that asserts "nothing logged" or counts lines without an entity id (`TxRunnerSpec`'s
  "the quiet runner logs no statement", `SqlLoggingSpec`) takes other examples' lines; keep the example's own thread
  where its work stays on it, else serial.
- `SharedWikimedia`'s fakes, and #540's `testkit.LiveWikimedia` (merged as `37647c9e` after these runs, so not on
  their base): its refusal record (a queue) and its scope depth are JVM-wide, every `DbSpec` and `RollbackDbSpec`
  example now runs inside a `LiveWikimedia.checked` scope, test apps bind `NoLiveThumbnails`, and
  `SharedWikimediaSpec` toggles `sys.props("integration")` briefly. In parallel, one spec's refusal can fail another
  spec's example and one spec's scope can end or wipe another's record. A further helper to make per-example (the
  record and the depth per example) before `parallel-specs`; its failures to be counted as their own cause.
- The 8 specs with a spec-level `mutable.Buffer` of schedulers stopped in `after` (`RoundConflictsHandlerSpec`,
  `RoundDistributionJobSpec`, `RoundRebalanceJobSpec`, `JobSchedulerSpec`, `RoundHoldSpec` and three more): with
  examples in flight one example's `after` iterates it while another adds (31 `ConcurrentModificationException`s).
  Spec state shared by examples, a cause of its own for `parallel-specs`.

**Parallel-only failures and their causes** (a real concurrency bug or an artifact of the test, the explicit-sessions plan's §7
rule). Every
one seen is an artifact of the tests: fixed ids and keys and their deadlocks (the deadlocks' app frames:
`ContestJuryJdbc.create` with a fixed id, `ImageJdbc.batchInsert` of fixed page ids, from `TestData`), whole-table
assertions, the cleanup beside running examples, and the specs' shared buffers. The specs with the most
parallel-only failures: with examples in flight `JobSchedulerSpec` (22: the scheduler polls every job, so
another example's jobs run in its scheduler), `JurorImagesSpec` (11 deadlocks), `VoteGalleryIndexSpec` (9: a fixed
scratch database name), `ContestHealthSpec` (9); with specs in flight the round-job specs
(`RoundMembershipHandlerSpec` 53, `RoundRebalanceJobSpec` 50, `RoundDistributionJobSpec` 50,
`RoundConflictsHandlerSpec` 41), all contest 10. No seed: specs2 keeps the declaration order and sbt the groups'
order; each fork's spec order is in `target/checks/spike/<cell>/pool/fork-N-specs.txt`. No cell stalled (no thread
dump at 400 s fired); the one stall was the probe's `specs2ThreadsNb 1`, a property of specs2.

**Production-side findings: none.** No failure points at app code under concurrency: no cache error, no deadlock
between the app's own writers, no pool exhaustion from the app. One test-side one worth fixing:
`ImageDbNewDbSpec`'s `filesByVotes` fixture is defined outside `new AutoRollbackDb { }` and writes on
`RollbackDbSpec`'s `AutoSession`, so it commits outside the rolled-back example and borrows a second connection
while the example holds one: with a pool as large as the examples in flight (2 at 2, 4 at 4) the pool starved, 4
borrows timing out at 30 s (`e-f1-t2-p2-a`, `e-f1-t4-p4-a`). The shape `nesting-guard` would refuse.

#### The pool

The shared pool's measured peak of active connections against what was in flight (examples in flight, 1 fork):

| In flight | Pool | Peak active | Average active | Waiting threads (peak; share of samples) | Waits, total / max | Timeouts |
|---:|---:|---:|---:|---|---|---:|
| 1 (today) | 8 | 6 | 0.90 | 6; 0.0 % | 0.3 s / 5 ms | 0 |
| 2 | 2 | 2 | 1.46 | 13; 69 % | 194 s / 30 s | 4 |
| 2 | 4 | 4 | 0.26 | 2; 0.1 % | 0.1 s / 15 ms | 0 |
| 2 | 8 | 6 | 0.40 | 10; 0.0 % | 0.1 s / 6 ms | 0 |
| 4 | 4 | 4 | 2.00 | 11; 38 % | 120 s / 30 s | 4 |
| 4 | 8 | 7 | 0.30 | 4; 0.0 % | 0.1 s / 7 ms | 0 |
| 4 | 16 | 8 | 0.28 | 2; 0.0 % | 0.1 s / 6 ms | 0 |
| 8 | 8 | 8 | 0.52 | 7; 0.0 % | 0.1 s / 12 ms | 0 |
| 8 | 16 | 9 | 0.28 | 8; 0.0 % | 0.1 s / 9 ms | 0 |
| 8 | 32 | 8 | 0.37 | 2; 0.0 % | 0.1 s / 8 ms | 0 |
| 12 | 12 | 12 | 0.30 | 2; 0.0 % | 0.1 s / 7 ms | 0 |
| 12 | 24 | 12 | 0.24 | 8; 0.0 % | 0.1 s / 8 ms | 0 |
| 12 | 32 | 11 | 0.12 | 8; 0.0 % | 0.1 s / 8 ms | 0 |

Specs in flight (sequential inside) peaked at 5–8 at 4, 8 and 12 in flight. **The rule: a pool of the examples in
flight plus 4, and never below today's 8.** N in flight gave a peak of up to N + 5 at 1 (6) and N + 4 at 2 (6, pool
8) and at 4 (8, pool 16): that margin is fan-out inside an example (the explicit-sessions plan's §7: an example's
code holding a second connection, as the lock specs do on purpose and `ImageDbNewDbSpec` does by mistake, above),
not the examples in flight. At a pool of N the pool starved twice. The rule covers every measured peak, with no
margin left at 4 in flight (pool 8, peak 8). So the pool should follow the setting, through a setting in
`SharedTestDb` (`max(8, inFlight + 4)`), as the trial's `wlxjury.trial.pool` did; production's pool is untouched.

**Where a serial fork's time goes.** The database is not saturated, but it is not idle either. The low averages
above (0.1–0.5 active) come from cells that fail 70–75 % of their examples early: their MariaDB used 10–18 CPU s,
against 61 s in the green run. In the green `today-f1-a` (147 s, one example at a time) a connection was held for
83 s in all by HikariCP's usage timer and at least one was active in 77 % of the samples (the sampler's average, 0.90 active over the samples, is about 125–130 connection-seconds; the timer's 83 s is lower because it records each of the run's 160,250 borrows in whole milliseconds, rounded down, and most borrows are shorter than one: the sampler's figure is the closer one, and either way a held connection is not the database working), and MariaDB used 61 CPU s (about 9 s of them the
migrations), about 0.4 of a core of 12. So a serial fork's time is one example after another: roughly a third of it
MariaDB working and the rest the JVM's side (fixtures, the app's code, specs2), plus each fork's start (about 13 s
of wall, about 64 CPU s) and its longest spec. No wait above 15 ms but the starved ones. What share the database
takes with examples or specs in flight is not measured: no cell with a setting ran green. The app specs, with
Play's dispatchers and the app's own pool, are not measured here (the explicit-sessions plan's §7: when they join).

#### Time: what the measured forks and the model say

No cell with a setting ran green, so the time of the settings is not measured. Two numbers stand in for it.

**Forks** isolate the specs by container, so they are specs in flight without collisions, at a fork's cost: today's
setup on the spec set took 150 s at 1 fork, 88 s at 2, 70 s at 3 and 62 s at 5 (longest fork, the median of three
runs; spread below). The memory and CPU are the `-a` runs': 1.9, 2.7, 3.6 and 4.8 GB in all, and 224, 285, 350 and
479 CPU s (each fork's start: about 64 CPU s, its JVM's JIT and its container's migrations, and 0.85 GB on this set).

**A no-contention model** from today's 1-fork run's per-example times (each spec's examples on T threads in order,
each spec's time outside its examples kept, the specs on S workers, today's grouping for N forks; the script is on
the `docs/parallel-spike-tools` branch):

| Forks | Today (measured) | Specs 2 | Specs 3 | Specs 4 | Specs 8 | Examples 2 | Examples 4 | Examples 8 | Specs 4 × examples 4 |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 150 | 80 | 58 | 47 | 30 | 88 | 62 | 53 | 25 |
| 2 | 88 | 47 | 36 | 30 | 29 | 52 | 39 | 34 | 20 |
| 3 | 70 | 36 | 29 | 29 | 29 | 39 | 31 | 28 | 18 |
| 5 | 62 | 29 | 29 | 29 | 29 | 30 | 25 | 24 | 17 |

The model's 1 fork with 2 or 3 specs in flight (80 and 58 s) is close to the measured 2 and 3 forks (88 and 70 s),
which carry a fork's start each. Its bounds: specs in flight stop at the longest spec plus the JVM's start
(`RoundActionsParitySpec` 16 s + 13 s = 29 s); examples in flight stop at the specs with few long examples (53 s at
8). The CPU doesn't bound it on this host: the set is 160–230 CPU s at 1 fork whatever the setting (the failing
1-fork cells 120–170, `b-f1-s4-p8-a`'s recompile left out; the 2- and 3-fork cells 173–260), against 12 cores.

**The ceiling** (`ceiling-f5-full`, `20261220-110425-953367`): the whole suite, today's setup, 5 forks: 205 s,
5,941 tests and `flow`'s 217 green, forks 144, 174, 174, 184 and 187 s, peak 7.03 GB, 1,169 CPU s of sbt and its
children and 272 of the containers (1,441 in all; others 95). So the suite is 1,441 CPU s: on 12 cores at least
about 120 s, on CI's 4 at least about 360 s of this host's cores.

#### The best setup per memory budget

A budget's forks today by testing §8.5's two rules: plain forks at 2.5 GB + 1.35 GB a fork, which gives 1 fork at
5 GB, 3 at 7 and 5 at 10; and recycled forks at about 1.15 GB a fork, which gives the 5 GB slot 2 forks, recycled,
instead of one. The time is the spec set's (measured for today, modelled for the settings), the suite's by its CPU.

| Budget | Today | Today's time (set; suite) | With specs in flight (after `db-assigned-ids`) | Its time, modelled (set; suite's floor by CPU) |
|---|---|---|---|---|
| 5 GB (an agent's default slot) | 2 forks (recycled) | 88 s; about 440 s (§12, "Recycled forks at 384m": 437 s, an older base) | 1 fork, 8 specs in flight, pool 12 | 30 s; about 100 s (1,190 CPU s on 12 cores) |
| 7 GB | 3 forks | 70 s; about 280 s (§12, "5 forks alone on the lock": 279–290 s) | 1 fork, 8 specs in flight (2 forks: 29 s, to be decided by the A/B) | 30 s; about 100 s (2 forks: about 105 s) |
| 10 GB | 5 forks | 62 s; 205 s (measured) | 1 fork, 8 specs in flight, examples in flight for the long specs (2 or 3 forks with 4 × 4: 20 and 18 s, to be decided by the A/B) | 25–30 s; about 100 s (3 forks: about 110 s) |

**The recommendation is 1 fork at every budget, until the A/B says otherwise.** In the model, a second fork with 8
specs in flight gains 1 s (29 s against 30), and each fork adds its start (about 64 CPU s) to the suite's CPU
floor, so on the model more forks pay only with examples in flight as well (4 × 4: 25 s at 1 fork, 20 at 2, 18 at
3). The budget's memory then buys more in flight, not forks. The suite's floors are the CPU divided by the cores,
never reached: a fork's specs have a longest one (`FlywayUpgradeSpec` 38 s, `RoundMenuParitySpec` 31 s in the full
suite), and the app specs aren't measured. What it shows: the gain is largest where today's memory buys few forks,
as the explicit-sessions plan's §7 ("Who gains most") expected. The fork JVMs peaked at 0.63–0.87 GB (today's
1-fork runs 754–872 MB); the cells with settings peaked lower because their examples failed early, so what in-fork
parallelism costs in memory is not measured until a green run.

#### CI (3 forks on 4 cores)

CI's runner has 4 cores and runs 3 forks. Two measurements bear on it:
- **The spec set on 4 cores** (`taskset` on sbt and its forks; the containers not held to them): 150 s at 1 fork,
  90 s at 2, 74 s at 3 (`today-f1-cpu4-a` `20261220-112302-998402`, `today-f2-cpu4-a` `20261220-112544-1002821`,
  `today-f3-cpu4-a` `20261220-110757-963303`), against 150, 88 and 70 s on 12 cores. The spec set barely loads
  the cores: one fork is about 1.1 cores busy.
- **The whole suite is CPU-bound there.** 1,441 CPU s at 5 forks (the ceiling), about 64 CPU s of it a fork's start:
  about 1,310 at 3 forks, 1,250 at 2 and 1,190 at 1. On 4 cores that is at least 330, 312 and 296 s. CI's 3 forks
  took 386 s (§12's cleanup change, an older base), 1.17 times their floor.

At that factor CI would take about 386 s at 3 forks as today, about 365 s at 2 forks with specs in flight, and about
350 s at 1 fork with specs in flight. That is at most 10 %: what one fork saves is the other forks' starts, not the
cores' work. Memory falls from about 5.6 GB (3 forks, measured in §12) to about 3.85 GB for one fork by the
build's rule (§12 measured 4.6–5.1 GB for the full suite in one fork at the older 768m heap); the spec set's 2 GB
is not the suite's. Specs or examples in flight within the forks can't beat the 4 cores' floor, so for CI `parallel-specs` is a memory and simplicity change, not a speed one. Fewer forks with
specs in flight (1 or 2) is the CI setting to try in `parallel-specs`' own A/B.

#### The trial switches

A local patch, applied only for these runs and never committed to master (no specs); kept on the
`docs/parallel-spike-tools` branch: `SpikeTrial` (the cleanup's mode, `DbSpec`'s `sequential`, the pool's size,
the pool's sampler and borrow timer), `SpikeBarrierEach`, the probe specs, and the build's (the spec set's
grouping, `specs2ThreadsNb`, dropping Play's `sequential true`, `parallelExecution` with `testForkedParallel`,
`-XX:ActiveProcessorCount`). **Drop them**; what the next steps take from them is three settings and a fact:
- `parallel-specs`' first PR sets in the build: specs in flight with `Test / testForkedParallel` *and*
  `parallelExecution`, bounded by `-XX:ActiveProcessorCount=S` on the forks; specs2's `specs2ThreadsNb` at least 2S
  (and at least 2: 1 deadlocks). The flag also sizes the JIT's and the GC's threads, the ForkJoin common pool,
  Play's and Pekko's dispatchers in a test app and specs2's defaults, so that PR pins those it must keep
  (`-XX:CICompilerCount`, `-XX:ParallelGCThreads` and `-XX:ConcGCThreads`, specs2's thread counts) or bounds sbt's
  pool another way (**done another way in the first PR**, the explicit-sessions plan's `parallel-specs` row: N slots of
  `testkit.SpecGate` in a wrapped test framework, the JVM's processor count unchanged);
- examples in flight need Play's `Tests.Argument(Specs2, "sequential", "true", …)` taken out of `Test /
  testOptions`, which makes every spec without its own `sequential` run its examples at once: the `AppSpec`
  specs without `PlayTestDb` too (the `RollbackDbSpec` 14 deadlock): that PR lists them first;
- the pool's size follows the setting (`max(8, inFlight + 4)`) in `SharedTestDb`;
- the sampler (the pool's peak, waits and timeouts per fork) is worth bringing back, as a test-only setting, for
  `parallel-specs`' measurements; it is in the patch on `docs/parallel-spike-tools`.

#### Confirmation A/B

The brief's A/B (recommended against today, A B A B A B per budget) could not be run. The recommended setup fails
26–44 % of the set's examples until `db-assigned-ids`, so it has no green B side. The 27 specs that pass in every
cell take 2.1 s of the 134 s that the set's specs take in `today-f1-a` (its fork's 147 s less 13 s of the JVM's
start and the rest outside the specs), too little to time. What was run is the A side alone: today's setup three
times at each fork count, so that `parallel-specs`' A/B knows its noise (longest fork; `today-f{N}-a`, `-b`, `-c`):

| Forks | Runs (s) | Median | Spread | Wall of the `testOnly` (median) |
|---:|---|---:|---:|---:|
| 1 | 147.1, 150.3, 149.9 | 149.9 | 3.3 s (2.2 %) | 160 s |
| 2 | 88.0, 88.2, 89.2 | 88.2 | 1.2 s (1.4 %) | 98 s |
| 3 | 70.5, 69.7, 70.2 | 70.2 | 0.9 s (1.3 %) | 80 s |
| 5 | 61.6, 61.4, 61.9 | 61.6 | 0.6 s (1.0 %) | 72 s |

Alone on the lock, the host's runs are steady: a gain above about 5 % shows in three pairs. **`parallel-specs`' A/B**,
once the set runs green: per budget (5, 7, 10 GB), A = today's forks (2, 3, 5), B = the recommended setup (1 fork
with 8 specs in flight, the pool at `max(8, inFlight + 4)`), and at 7 and 10 GB also 2 or 3 forks with specs and
examples in flight, A B A B A B on the whole suite alone on the lock, reporting the medians, the spread and the
gain, and CI's time at 1, 2 and 3 forks.

#### Decision for the maintainer

**Decided (the maintainer, 2026-12-20): go on, with `db-assigned-ids` next (`ids-first` accepted).**
**Decided (the maintainer, 2026-12-22): `specs-first`, `pool-rule` and `play-sequential` as recommended** (below):
specs in flight first; the pool at `max(8, inFlight + 4)`; Play's global `sequential true` removed in
`parallel-specs`' first PR, with the bases declaring `sequential` themselves until each package is converted.
**Decided (the maintainer, 2026-12-22, on #553): `slot-bound` and `gate-all`.** Specs in flight are bounded by N
slots of `testkit.SpecGate` in the wrapped test frameworks, capped at the fork's cores, not by
`-XX:ActiveProcessorCount` (the JVM's thread pools unchanged); every spec without the serial marker shares the gate,
not only the database bases, since plain specs touch JVM-wide state too.
**Amended (the maintainer, 2026-12-22, on #560): `pool-rule` counts specs2's threads.** A spec starts its examples
in batches as large as the core count, so examples at once are bounded by specs2's 2N threads (at least 4), not by
N; the pool is `max(8, specs2Threads(N) + 4)` (8 at the default and at 2 in flight, 12 at 4, 14 at 5).
**Kept (the maintainer, 2026-12-23, on #571's proposal): `pool-rule` stays `max(8, specs2Threads(N) + 4)`** with the
app specs' examples at once. Play's and the app's dispatchers borrow outside specs2's threads; the nesting guard,
`ScopedAppDbSpec`'s call check and one read per action keep each borrower to one connection, so a borrower past the
pool's size queues rather than stalls, within those checks' limits (a spec's own `DB.localTx` isn't marked, and the
call check runs at the call, not while the example waits: testing §2.4a). Measured: the longest wait 37 ms, and a
pool for every thread (about 40) gained nothing at 6 in flight. Revisited at the full-suite A/B before specs in flight becomes a default.

**`ids-first`: does `parallel-specs` pay? Yes, but not before `db-assigned-ids`, and for the small budgets most.** Measured:
no setting runs the set green today. Moving the cleanup once per spec alone fails 70 % of the examples, and specs
in flight with the cleanup kept and fenced (the barrier) still fail 26–44 %, nearly all on fixed ids and keys. So
the order of the row stands: `db-assigned-ids`, then `cleanup-per-fork` and `serial-group`, then `parallel-specs`.
Modelled on today's per-example times: one fork with 8 specs in flight would take the set in about 30 s, against
150 s today and 62 s at 5 forks, at one fork's memory (on the spec set 2 GB against 4.8; the suite's fork by the
build's rule 3.85 GB against 9.25). That matters most for the 5 GB slot, the
single-fork runs, macOS and Windows, and least for CI (CPU-bound, above).

**`specs-first`: which axis first? Specs in flight.** It gains more (30 s against 53 s at 8, one fork), needs only isolation between
specs (each keeps its order and fixtures: no spec-level shared state, no Play-wide `sequential` change), and its
bound is the longest spec, which examples in flight then split. Its fixes, by these counts: fixed ids and keys
(988 of its 1,122), whole-table assertions (59), the cleanup beside running examples (38: the 10 specs that call
`truncateAll` themselves, `cleanup-per-fork`'s job), other errors (37). The helpers (`LogCapture`, the Commons fakes and #540's
refusal record, the schedulers' buffers) can be counted only once the ids no longer fail first: count them in
`parallel-specs`' first package.

**Asked of the maintainer:**
- `ids-first` (accepted 2026-12-20): `db-assigned-ids` before any parallel setting;
- `specs-first` (accepted 2026-12-22): take specs in flight first, then examples in flight package by package;
- `pool-rule` (accepted 2026-12-22; amended on #560 to `max(8, specs2Threads(N) + 4)`, above): the pool at `max(8, inFlight + 4)`, as a `SharedTestDb` setting; production's
  pool untouched; the first runs at 4 in flight (no margin left at the measured peak, 8) show whether +4 holds;
- `play-sequential` (decided 2026-12-22: drop it): `parallel-specs`' first PR filters Play's specs2
  `sequential true` out of `Test / testOptions` (it is what keeps every spec's examples one at a time today,
  including the 14 `RollbackDbSpec` files this plan counted as parallel), and in the same PR the bases (`DbSpec`,
  `AppSpec`, `RollbackDbSpec`) declare `sequential` themselves, and so does every specs2 spec that extends none of
  them (a plain `Specification`, such as `SeriesProposalsSpec`, whose fixture counter isn't synchronized), listed
  from the code in that PR and kept in step by the guard, unless it is shown to share no mutable state; a package's
  PR then drops it for its converted specs, and a spec that keeps it gives the reason the guard requires (the
  explicit-sessions plan's §7).

### The full-suite A/B of specs in flight (2026-12-24)

The parallel-tests plan's `specs-ab` ([2026-12-23-parallel-tests-next.md](2026-12-23-parallel-tests-next.md) §1;
decided `ab-matrix`, `ab-rule`, `ab-ci`, `ab-timing`). It compares the whole suite (`test`) one spec at a time
against specs in flight (`-Dwlxjury.test.specs-in-flight=N`, #553) at each memory budget: A B A B A B alone on the
lock, then one pool run of each B cell (`-Dwlxjury.test.pool-peak=true`). Before it, #595 set `SerialGroupSpec`'s
and `ExamplesAtOnceSpec`'s rows of the durations file from a CI run after #590, which moved the forks' expected
times at 3 from 210 to 201 s each, and #592 gave `ci.yml`'s manual run a `specs_in_flight` input.

**How it was run.** The 18 timed runs and the pool runs used master `0f1634fc` (#592) after one warm
`Test/compile`. Each budget's runs went inside one `agent-check.py --lock --exclusive --run-gb <budget>`, on the
spike's host (12 cores, 62 GB, OpenJDK 21.0.13, `mariadb:10.6.22` on the host's own Docker). The spike's runner
(`docs/parallel-spike-tools`), adapted to master's properties, sampled each run:
- every second, the process tree's RSS and the containers' cgroup memory;
- the CPU of sbt and its children, of the containers and of the host;
- the JUnit reports;
- each fork's GC log (`-Xlog:gc` to a file per fork; the serial collector's pauses summed);
- the pool files.

Times are sbt's `Total time` of `test`, 6,073 examples a run. The reruns after #596 used master `b955fea4`
(6,109 examples).

**Other CPU, and the runs left out.** Each run's *other CPU* is the host's busy CPU less the run's (sbt and its
children) and its containers': agents, the IDE, and processes outside the lock. On a quiet host it was 0.41–0.58
cores in every cell. Another project's sbt runs (about 4–6 cores at times) and an `npm ci` ran outside the
wlxjury lock during some runs. **A run with more than 0.7 cores of other CPU is left out of the times and kept for
failures.** After the first exclusions, each rerun waited for a quiet window: under 1 core busy for 15 s, up to
30 min a run. The waits took 15–375 s each, 24 min in all (within the 2 h set for them). The load still came back
during most runs: after #596 no 5 GB run was quiet, so that budget's times are the quiet runs on `0f1634fc` only,
**written with what we have**. One spec at a time barely felt it (left-out
`slot-today` runs took 327–347 s against 310–331 quiet), but one fork at 8 in flight slowed by a quarter
(457–469 s against 361–373).

| Run | Time (s) | Other CPU (cores) | Used |
|---|---:|---:|---|
| `slot-today-1`, `slot-flight-1` | 347, 387 | 2.22, 2.01 | no |
| `slot-today-2`, `-3` | 310, 331 | 0.53, 0.44 | yes |
| `slot-flight-2`, `-3` (and `-pool`, 394, not timed) | 361, 373 | 0.47, 0.49 (0.45) | yes |
| `three-*`, all 6 (and `-pool`) | 205–286 | 0.41–0.54 | yes |
| `five-*` 1–3, all 6 (and `-pool`) | 170–225 | 0.41–0.51 | yes |
| after #596: `five-today-r1`, `five-flight-r1` | 206, 184 | 0.56, 0.58 | yes |
| after #596: `five-today-r2`, `-r3`, `five-flight-r2`, `-r3` | 277, 235, 253, 204 | 5.77, 3.49, 5.50, 2.73 | no |
| after #596: `slot-today-r1`, `-q1` | 333, 327 | 1.71, 1.55 | no |
| after #596: `slot-flight-r1`, `-q1` | 457, 469 | 3.70, 5.31 | no |
| 768m heap (below): `slot-flight768-1`, `-2`, `slot-flight1g-1` | 306, 304, 305 | 0.47, 0.43, 0.52 | yes |
| 768m heap after #596: `-r1`, `-r2`, `-q1`, `-q2` | 400, 383, 351, 320 | 5.86, 4.25, 3.05, 1.46 | no |
| after #596: `slot-today-q2` | 398 | 4.90 | no |
| after #596: `five-today-q1`, `five-flight-q1`, `five-flight-q2` | 201, 182, 181 | 0.59, 0.60, 0.62 | yes |
| after #596: `five-today-q2` | 218 | 2.21 | no |

#### Time

| Budget | A | A's runs (s) | Median | B | B's runs (s) | Median | B against A |
|---|---|---|---:|---|---|---:|---:|
| 5 GB | `slot-today`: 2 forks recycled | 310, 331 | 320.5 | `slot-flight`: 1 fork, 8 in flight | 361, 373 | 367 | **+14.5 %** (slower) |
| 7 GB | `three-today`: 3 forks | 286, 286, 286 | 286 | `three-flight`: 3 forks, 4 in flight | 207, 206, 205 | 206 | **−28.0 %** |
| 10 GB | `five-today`: 5 forks | 224, 225, 225 | 225 | `five-flight`: 5 forks, 4 in flight | 170, 170, 170 | 170 | **−24.4 %** |

The quiet runs spread by under 1 % in each cell, except the 5 GB cell (`slot-today` 21 s, 6.5 %; `slot-flight`
12 s, 3.3 %). **On master after #596**, the 10 GB budget's quiet runs took 206 and 201 s (A, median 203.5) and 184, 182 and
181 s (B, median 182): −10.6 %. On that master one fork was the long one in both: in the first pair (`-r1`) A's
forks ran 134–194 s, B's 113–171 s. That is
the forks' balance below, not the setting.

**Why one fork at 8 loses at the default heap: the 384m heap.** `slot-flight`'s one fork spent 18.3–20.2 % of its
time in GC: 146–174 full collections, 66–76 s of pauses in a 375 s run. Each of `slot-today`'s forks spent
2.2–3.8 % (8–10 full collections). Eight specs in flight hold more at once than one, in a heap sized for one
(testing §8.5). The same cell with the fork's heap raised (`-Xmx` in `Test / javaOptions`, which wins over the
build's), quiet runs only:

| Fork heap | Runs (s) | GC | Fork's RSS | Run's peak |
|---|---|---|---:|---:|
| 384m (the build's) | 361, 373 | 18.3–19.8 % | 1.46–1.54 GB | 4.62–4.66 GB |
| 768m | 306, 304 | 4.5–4.6 % (14–15 full) | 1.84–1.87 GB | 4.53–4.58 GB |
| 1g | 305 | 4.3 % | 1.89 GB | 4.62 GB |

At 768m, one fork with 8 in flight takes 304–306 s, against `slot-today`'s 310–331 (−5 % on the median): under
§1's 5 %. It stays inside the 5 GB slot; its peak is at or below `slot-today`'s (4.47–5.24 GB), since one
container replaces four. 1g gains nothing on 768m. Both 768m runs failed #596's invariant-5 example (they ran
before #596). The four 768m runs after #596 had no failure, but too much other CPU to time.

#### Failures, flakes

No example failed in any A run (all 17 local A runs, left-out ones included). In the B runs, three examples failed. Each
was diagnosed under the explicit-sessions plan's §7 rule as an artifact of the test, not a concurrency bug of the
app, and each was fixed in a PR of its own:

| Example | Runs | Cause | Fix |
|---|---|---|---|
| `RoundMembershipHandlerSpec`, "a list's change should promote the preview's version …" | `slot-flight-2`, `five-flight-2` | expected the round's three applied source versions at consecutive ids; another spec's round took an id between them | #596: the versions by the ids their inserts got |
| `RoundMembershipHandlerSpec`, "end out of date when a file it would remove got a vote since the preview …" | `slot-flight-pool`, `slot-flight768-1`, `slot-flight768-2` | the fixture's `cast` set a rate by a bare `UPDATE`, without the count mark every production writer leaves. Another spec's `RoundCountsRecompute.untilClean`, which recounts every round, read the votes before the cast committed and left the round clean with its counts wrong (invariant 5). Not reproduced by sequencing: the race is inside one recount transaction | #596: `cast` writes through `VoteJdbc.rate`, which marks the file |
| `MonumentControllerSpec`, "a monument's page should show the list's data …" | CI's `one-four-3` | the `monument` table is keyed by id, and `GroupedListSpec` upserts the same `07-101-0001`, named by its id. Reproduced: that row written after the fixture fails with CI's message | #598: the spec's monument ids its own |

Each is a flake in §1's sense (some runs of a cell, not all), fixed before any default changes. The B runs after
#596 (11, left-out ones included) and CI's cells after #598 had no failure. **One failure is open:**
`services.distribution.*` at 8 in flight in one fork, with #596's changes, passed 15 of 16 runs. The one failure
was in a script that kept only the totals, so its example and cause are unknown. All 10 runs since, with the full
output and reports kept, passed. Until it is seen again and diagnosed, no default with 8 in flight.

#### The pool

| Cell (pool run) | Pool | Peak active | Peak waiting | Borrows that waited 5 ms or more | Longest wait | Timeouts |
|---|---:|---:|---:|---:|---:|---:|
| `slot-flight` (8 in flight, 384m) | 20 | 18 | 12 | 93 | **379 ms** | 0 |
| `three-flight` (each fork) | 12 | 10, 10, 12 | 8, 4, 8 | 3, 0, 139 | 11, 3, 21 ms | 0 |
| `five-flight` (each fork) | 12 | 8–11 | 1–8 | 8–155 | 8–80 ms | 0 |

No Hikari timeout anywhere. At 4 in flight the longest wait stays under §1's 100 ms. At 8 in flight it is 379 ms,
which by §1's rule **reopens `pool-rule` for 8 in flight**. That run's fork spent 21 % of its time in GC, and a full
collection stops the holders too, so the wait may come from the heap rather than the pool. No pool run was made
at 768m.

#### Memory and GC

| Cell | Run's peak (GB) | Fork's RSS (max) | Containers (GB) | GC per fork |
|---|---|---:|---:|---|
| `slot-today` | 4.47–5.24 | 1.02–1.05 GB | 1.07–1.13 | 2.2–3.8 % |
| `slot-flight` | 4.62–4.66 | 1.46–1.54 GB | 0.83 | 18.3–20.2 % |
| `three-today` | 5.36–5.89 | 1.14–1.16 GB | 1.52 | 2.3–3.4 % |
| `three-flight` | 5.00–5.14 | 1.13–1.15 GB | 0.85–0.90 | 3.5–6.6 % |
| `five-today` | 6.90–7.05 | 1.00 GB | 1.76–1.77 | 2.2–3.6 % |
| `five-flight` | 7.30–7.41 | 1.01–1.03 GB | 1.99–2.01 | 3.3–6.6 % |

Every B stayed within its budget's figure, and no run hit an `OutOfMemoryError`. At 4 in flight a fork spends
about the same GC seconds as one spec at a time (three forks: 6.7–7.0 s against 6.0–6.4 s), spread over a shorter
run, hence the higher share: its heap is not the limit. At 8 in flight in one fork it is (above).

**The forks' balance.** A run takes its longest fork's time, and the forks don't end together. `three-today`'s
forks ran 274, 184 and 179 s (expected 201 each by the file), `three-flight`'s 195, 135 and 109 s, `five-today`'s
139–213 s, `five-flight`'s 115–158 s. With specs in flight a fork takes about its serial specs' time plus the
rest's divided by N, which the balance by summed time doesn't model: §1's `balance-serial`.

#### CI's cells

Dispatched by `workflow_dispatch` (#592's input), one at a time, since a commit's manual runs share one concurrency
group. `--ref master` ran each on master as it stood at its start: `0f1634fc` (the first), `f1735992` (the next
two), `2eb774cf` (the next six), `15f44226` (the pair after #598); 6,078–6,114 examples. Times are sbt's
`Total time` of `test`, with `QueryPlanSpec`, as in every manual run.

| Cell | Runs (s) | Median | Against `three-today` |
|---|---|---|---:|
| `three-today`: 3 forks | 467, 385, 419; after #598 458 | 438.5 | — |
| 1 fork, 4 in flight | 404, 371, 505 (failed: `MonumentControllerSpec`, above); after #598 468 (passed) | 436 | −0.6 % |
| 2 forks, 2 in flight | 352, 368, 416 | 368 | −16.1 % |

CI's own spread is wide (`three-today` 385–467 s, 21 %), wider than any gain here. The spike's model expected at
most about 10 % on CI's 4 CPU-bound cores, and the cells agree: 2 forks at 2 is the only setting below the A range,
by one run. CI's memory isn't sampled. By the build's figures, 1 fork takes about 3.85 GB and 3 forks about 6.55 GB.

#### Outcome, by §1's table

- **`slot-flight`:** loses at the build's 384m heap (+14.5 %, GC 18–20 %). By §1's rule, GC above a few per cent
  sets the fork heap for flight by its own measurement first. At 768m it is −5 %, under the 5 % rule, and only two
  quiet runs back that figure. Its pool waited 379 ms, and the distribution failure at 8 in flight is open. **Not
  a gain; no default from this cell.**
- **`three-flight`:** wins at −28 %, with no failure in its runs, the pool's longest wait 21 ms and memory at
  5.0–5.1 GB of 7.
- **`five-flight`:** wins at −24 % in the three pairs on `0f1634fc` and −11 % in the quiet runs after #596
  (2 A, 3 B), with no failure after #596, the pool's longest wait 80 ms and memory at 7.3–7.4 GB of 10.
- **CI:** no gain beyond CI's own noise; its one failure is fixed in #598.

**Decided 2026-12-24 (the maintainer): as recommended below** (the parallel-tests plan's §1 decisions).

**Recommended to the maintainer (`flight-default`, `balance-serial`):**
- **`flight-default`:** an unset `specs-in-flight` defaults to **4 for local runs of 3 or more forks that aren't
  recycled** (the 7 GB and 10 GB budgets). #596 and #598, the fixes of every failure seen in flight, are merged.
  - Memory-limited runs (`TestForks.plan`'s recycled forks, such as 3 recycled forks at `--run-gb 6` on 12 cores)
    keep one spec at a time, whatever their forks. One fork at 8 in flight first needs its own heap (768m, above),
    a timed A/B at that heap on a quiet host, a pool run under 100 ms, and the open distribution failure resolved:
    diagnosed and fixed, or shown to be unrelated to specs in flight.
  - CI keeps 3 forks, one spec at a time: its cells gain nothing beyond CI's noise.
- **`balance-serial`:** with the default, as §1 says. The forks' spread above (up to 86 s between forks at 4 in
  flight) is now most of what is left to gain, and it is what moved the 10 GB runs after #596.

## 13. sbt 1.13 and Scala 2.13.18: results (2026-12-18)

§8 step 3's sbt update, measured as §6 E says: A and B on the new sbt against master, plus one
full suite each. Branch `cleanup/sbt-update`, #498.

**The build shipped sbt 1.13.1; the measurements below are of 1.13.2, a patch release apart**
(the maintainer, 2026-12-19: 1.13.1 so that #498 merges now; sbt 1.13.2 from 2026-12-21 or later,
its own PR: #584, below, "On 1.13.2"). Both have the same sbt IO (1.13.6, with the `IO.unzip` zip-slip check); 1.13.2 adds
Coursier 2.1.27 (1.13.1: 2.1.23) and Zinc 1.13.1 (1.13.1: 1.13.0). The checks were rerun on 1.13.1
(below, "On 1.13.1").

**What changed.** sbt 1.9.6 → **1.13.2** as measured (released 2026-12-07 on GitHub and Maven
Central; the two-week rule, dependencies §1.1, would let it merge from 2026-12-21), shipped as
1.13.1 (2026-10-28). sbt-scalafmt 2.5.6 →
**2.6.2** (2026-07-17), which needs sbt 1.12.9+; same scalafmt 3.11.5 and `.scalafmt.conf`,
`fmtCheck` passes and `fmt` changes nothing. No other plugin needed a bump: Play's `sbt-plugin`
3.0.12 (the latest 3.0.x), native-packager 1.13.0, sbt-digest 2.1.0, scoverage 2.4.4 (2.4.5 is
from 2026-12-08, too new), jmh 0.4.8 and gatling-sbt 4.2.4 all load and run on 1.13.2. Two build
changes were needed:
- **Scala 2.13.17 → 2.13.18.** Since sbt 1.10 the newest scala-library a dependency declares wins
  (Play's 2.13.18), and sbt refuses a 2.13 compiler older than it (SIP-51): the first
  `Test/compile` failed with "Expected `root / scalaVersion` to be 2.13.18 or later". sbt 1.9.6
  had put 2.13.17's library under Play, which 2.13's backward-only binary compatibility doesn't
  make safe. A first version of the PR pinned the library down with `dependencyOverrides`; on
  review the compiler moved up instead (dependencies §1.2b: the compiler is never older than the
  library a dependency needs). 2.13.18's known miscompile (a numeric literal widened into varargs
  when the arguments are lifted: a later list's default used, or named arguments out of order; the
  mechanism of scala/bug#13208, unfixed in 2.13.19-M1) is avoided by the code's shape: the two
  test helpers that had that shape, `TestDb.createContests` and `insertImagesFor`, take an
  implicit `SessionOrAuto` instead of a default `AutoSession`. The typer scan of §1.2b
  (`scripts/varargs-widening.py`, with its positive control) found 53 lifted varargs, none
  mismatched. Against master the `Runtime`, `Test` and
  `flow` classpaths (`export …/fullClasspath`) and the entries of `dist`'s ZIP differ only in
  `scala-library` and `scala-reflect` 2.13.17 → 2.13.18 (and the build id); the compile's warnings
  are the same 16 (app) and 55 (tests). scoverage's compiler plugin 2.5.2 has a `_2.13.18` build,
  scalafmt doesn't depend on it, and nothing else in the build is published per full Scala
  version.
- **`extractDepSources`.** sbt 1.13.1's `IO.unzip` refuses an entry outside the target folder;
  jquery 3.7.1's sources jar has absolute entries (`/home/…`), so the task failed. It now skips
  such entries, and a jar that still fails is reported and its folder removed (338 jars extracted).

**The build's own tasks on 1.13.2:** `Test / trimSbtHeap` (its log line in every test run), the
fork grouping (5 groups alone, 4 recycled in a shared slot, by `project/test-durations.tsv`),
`testDurations`, `extractDepSources`, `dist` (the manifest, `logback-production.xml` and the
diagnostics CLI in the ZIP), `Gatling/compile` and the simulations' discovery (`Gatling/testOnly`
finds all 7 of `gatlingAll`'s), `fmt`/`fmtCheck`, `flow/test` (217), and `BuildIdentity` and
`TestForks` compiled into the tests. `gatlingAll` itself was not run: it is a benchmark with its
fixture, and its tasks are the ones checked.

**How it was measured.** As §10: the same host (Linux 6.8, 12 cores, 62 GB, 48 GB available
before each run), OpenJDK 17.0.21.1 through `-java-home`, launcher 1.12.11, the same command
shapes (`-J-Xmx<heap>`, `-J-Xlog:gc*` to a file outside `target/`, `set Test / javaOptions ++=
Seq("-Xmx768m", …)`). Master `845e46f5` (#493) in a detached worktree against the branch on the
same commit; every run alone (`--lock --exclusive`), master and branch alternating. A cold run
deleted `target/scala-2.13`, `project/target` and `flow/target/scala-2.13`. Times are sbt's
`Total time`, medians of 3 with min–max. Other agents' runs took the lock between these runs.

### A: clean compile (the app's 500 Scala sources and 1 Java, `flow`'s 30, the tests' 625)

A and B ran with Scala 2.13.17 on both sides, before the move to 2.13.18; they compare the sbt
versions, not the compilers, and weren't repeated on 2.13.18.

| `-Xmx` | sbt | `Compile/compile` | `Test/compile` | whole run | full GCs; heap after it |
|---|---|---:|---:|---:|---|
| 3g | 1.9.6 | 43 s (42–44) | 82 s (81–82) | 140 s (140–140) | none |
| 3g | 1.13.2 | 43 s (43–44) | 80 s (80–81) | 139 s (139–140) | none |
| 2560m | 1.9.6 | 43 s (43–47) | 82 s (81–88) | 140 s (139–150) | none |
| 2560m | 1.13.2 | 44 s (43–45) | 81 s (80–83) | 141 s (139–144) | none |
| 2048m | 1.9.6 | 43 s (43–44) | 84 s (82–84) | 142 s (139–144) | one each: 1,686, 1,578 MB, and 271 MB (between the two compiles) |
| 2048m | 1.13.2 | 43 s (43–44) | 81 s (80–85) | 140 s (137–144) | one each: 1,644, 1,756, 1,675 MB |

- **No change in time:** within 1–3 s everywhere, inside the spread.
- **No change in heap that this can show:** 2048m passes on both, with one full GC per run; the
  heap after it is the live set at whatever moment the GC fell (1.6–1.8 GB in the test compile on
  both). The same order as §11's 1,567 MB sampled after the base classes; §7's 1.5 GB target is
  still missed. 2560m and 3g had no full GC.

### B: incremental compile (3g, each in a fresh sbt; 3 cycles of edit and revert, 6 compiles a case)

| Change | Recompiled (both) | Task, 1.9.6 | Task, 1.13.2 | Invocation, 1.9.6 | Invocation, 1.13.2 |
|---|---|---:|---:|---:|---:|
| nothing | 0 | 3 s (3–3) | 2 s (2–3) | 10.0 s | 8.9 s |
| one example of `views.texts.HelpLinksSpec` | 1 test file | 7.5 s (7–8) | 7 s (7–7) | 13.2 s | 12.4 s |
| one example of `controllers.MutationAuthorizationSpec` | 1 test file | 10 s (10–10) | 9.5 s (9–10) | 15.7 s | 15.2 s |
| a non-API line in `controllers.Secured` (a JSON string) | 1 app file | 7 s (7–8) | 7 s (7–7) | 13.2 s | 12.4 s |
| an API change in `db.scalikejdbc.Round`: `setActiveGuarded` gets a parameter with a default | 3 app + 18 test files | 26 s (25–26) | 25 s (24–26) | 31.5 s | 30.9 s |

- Zinc 1.13 recompiles exactly the same files. The task times are equal within a second; the
  invocation is about 0.5–1 s shorter, sbt's start. §7's incremental clause (≥ 30 %) is not met:
  sbt 1.13.2 is no lever for compile time or heap, only an update.
- The API case differs from §10's: `Round.setActive` now has few callers (2 test files), so the
  case moved to `setActiveGuarded`, the method its callers use now.

### The full suite (alone, `--lock --exclusive --run-gb 10`: 5 forks)

| sbt | Tests | `sbt test` |
|---|---|---:|
| 1.9.6 | 5,881 (5,871 passed, 10 skipped, 1 pending), `flow` 217 | 199 s |
| 1.13.2 | 5,881 (5,871 passed, 10 skipped, 1 pending), `flow` 217 | 204 s |
| 1.13.2, Scala 2.13.18 | 5,881 (5,871 passed, 10 skipped, 1 pending), `flow` 217 | 194 s |

One run each; the differences are within §12's run-to-run spread (247–277 s at 5–6 forks). On
2.13.18 no test throws `ClassCastException`. The mutation: `createContests` back on a default
`AutoSession` fails both examples of `DistributeImagesBatchSpec` with `ClassCastException`.

**For the maintainer.** `sbt dist` runs Scaladoc (`Main Scala API documentation`) on master and
on 1.13.2 alike, although `includeDocumentationInBinary := false` keeps it out of the ZIP. Not
changed here. CI's `sbt-resolve` retries stay: 1.13.1's Coursier doesn't retry a 429, and
1.13.2's retries were not enough on CI (dependencies §2.2a).

**On 1.13.1 (2026-12-19).** Rechecked on the shipped version (JDK 17, through the lock): `fmtCheck`,
`Test/compile`, `Gatling/compile`, `flow/test` (217), `extractDepSources` (still needed: 1.13.1's
`IO.unzip` refuses jquery's 16 absolute entries, which the task skips and names), `testOnly
security.*` with `DistributeImagesBatchSpec`, `ContestFilesPageSpec`, `BuildIdentitySpec`,
`WebJarsSpec` and `LayoutSpec` (20 specs, no failure), and the typer scan of dependencies §1.2b (53
lifted varargs besides the control, none mismatched). CI runs the full suite. A–B and the full
suites were not rerun.

**On 1.13.2 (2026-12-23, #584).** The build ships 1.13.2 since then (`project/build.properties`;
released 2026-12-07, past the two-week rule). Between 1.13.1 and 1.13.2 the release notes and the
source diff show lm-coursier 2.1.16 (Coursier 2.1.27: its own retries of HTTP 429, 408 and 5xx,
dependencies §2.2a), Zinc 1.13.1 (backported invalidation and pipelining fixes), lm 1.13.0, a sbt
User-Agent on requests to Maven Central, and the thin client's and `sbt.bat`'s fixes; nothing in
test forking (`Test / fork`, the grouping, `testForkedParallel`), in Scala 2.13 compilation besides
Zinc's invalidation, or in `RemoteCache.scala` (unchanged, so workflow §4.8's pull still empties the
class folder before it unzips). Checked through the lock on JDK 21: `fmtCheck`, `Test/compile`, and
`testOnly testkit.* db.scalikejdbc.round.RoundSpec` (19 specs, 141 examples, no failure). **The
shared compile cache's key changes with it:** the key holds the sbt version, so on the same tree
1.13.1 and 1.13.2 give other keys for every configuration of the app and `flow` (`show
Compile/remoteCacheId` under `-Dsbt.version=1.13.1` and 1.13.2); 1.13.1's entries are misses and
the first run on 1.13.2 pushes its own (here: 4 misses, a full compile, 4 entries pushed). CI
runs the full suite; A–B were not rerun, as §13 measured 1.13.2 already.

The scripts, result files and GC logs are in the builder's ignored scratch folder of the
worktree, not in the repository.

## 14. The shared sbt 1 remote cache: F (2026-12-18)

§8 step 3's last part and Q7. Branch `cleanup/sbt-remote-cache`, #502, stacked on #498 (Scala 2.13.18),
measured on sbt 1.13.2. The build shipped 1.13.1, a patch release apart (§13), and ships 1.13.2
since #584; the sbt version is part of the key, so a pair was rerun on 1.13.1 (2026-12-19, merge `c46677ca`, JDK 17, fresh
worktrees alone on the lock): a miss in 156 s (everything compiled, 4 entries pushed), then a hit
in 37 s (4 pulled, nothing compiled, the push skipped).

**What was built.** `build.sbt` sets `ThisBuild / pushRemoteCacheTo` to a `MavenCache` in the folder
that `-Dwlxjury.remote-cache` or `WLXJURY_REMOTE_CACHE` names, and to nothing without it: off by
default, and no path in the repository. The folder for agents is `.sbt-remote-cache` beside the
sbt lock, shared by the worktrees (workflow §4.8). `pushRemoteCache` stores the classes and Zinc
analysis of `Compile` and `Test` of `root` and `flow`; `pullRemoteCache` extracts them. CI is
untouched.

**The key.** sbt 1's own `remoteCacheId` hashes the unmanaged sources and the stamps of the library
jars (`outputFileStamps`, by modification time, which its hash step reads as no hash at all), and
nothing else: an edit to a Twirl template, `conf/routes`, a resource, `scalacOptions` or `flow`'s
sources would keep the key of `root`'s `Compile` and find an entry of other classes. The build's
`remoteCacheKey` hashes, with paths from the repository's root: the unmanaged sources, the
generated ones (Twirl, routes; Play writes them with relative `SOURCE` paths and no dates), the
unmanaged resources, the libraries (by their place in Coursier's cache, or by content for a
SNAPSHOT or a jar outside it, e.g. scalawiki from `~/.ivy2/local`), the Scala and sbt versions,
the configuration's `scalacOptions` and `javacOptions`, and the key of what compiles before it:
`flow/Compile` for `root/Compile`, and each project's `Compile` for its `Test`. Computing the four
keys takes about 5 s (it runs the Twirl and routes generators first, which a compile runs anyway).

**F: a fresh worktree's time to green.** From `git worktree add --detach` to a passing
`Test/compile` and `testOnly controllers.contest.ContestFilesPageSpec` (28 examples), in one sbt;
with the cache, `pullRemoteCache` first. The cache held the entries pushed from another worktree on
the same commit (`f3164b8c`). Each run alone on the lock (`--lock --exclusive`), `-Xmx3g`, JDK
17.0.21.1, 3 rounds alternating.

| Run | `git worktree add` | sbt (the build's own compile included) | Total | Tasks |
|---|---:|---:|---:|---|
| no cache | 0.3–0.5 s | 153–155 s | **155 s** (153–155) | `Test/compile` 123–125 s, the spec 14 s |
| cache | 0.3 s | 38 s | **38 s** (38–38) | pull 5 s, `Test/compile` 3 s (nothing compiled), the spec 14–15 s |

- **About a quarter of the time**, far past Q7's half. The cache run compiles only the build
  definition (`project/`, 3 files, which isn't cached); the 4 entries are extracted and Zinc finds
  nothing to compile. The sbt JVM never needs the cold compile's heap, so a fresh worktree with the
  cache would also start at less than §4.7's 5 GB (not measured).
- **Pushing** after the compile takes 3 s; the four entries are 36 MB.

**A stale or foreign entry can't give wrong classes.** In a fresh worktree two files were edited
(a string in `controllers.Secured`, a line of HTML in `apiTokens.scala.html`), so both `root` keys
changed; then the old entries were forced (`remoteCacheIdCandidates` set to the old keys) and
pulled. Zinc recompiled the 2 changed sources (`Secured` and the template's generated source) and
nothing else, and every class file of the four class folders (2,837, 1,785, 133 and 41) was byte
for byte equal to a clean compile of the same edited tree in another worktree. That is Zinc's own
check: after a pull it compares each source's hash and each library with the analysis, as in any
incremental compile; the key only decides which entry is fetched.

**A `git merge`** changes the key of whatever it touches, so a worktree after a merge finds no
entry unless one was pushed for exactly that tree, and compiles incrementally from its own classes
as before; a pull never replaces them with an entry of other sources. Pulling the nearest entry
(e.g. the one of the merge-base with `origin/master`) and letting Zinc compile the difference would
also be safe, by the check above, but sbt 1 looks entries up by key only; not built.

**What the 38 s needs.** It holds only on a hit: the same JDK and a tree whose every source,
resource, library and option match an entry. How often a fresh worktree hits (how many start on a
commit someone already pushed) was not measured; a miss costs the ordinary cold compile plus the
3 s push.

**After review (2026-12-18).** The review of #502 found that a Java 21 run matched the entries
pushed under JDK 17 and then recompiled everything (123 s), and that sbt's push (Ivy's publish)
rewrote an entry in place, under a concurrent pull. The key now holds the JDK (its folder and
version), and the build's own push writes an entry only when its key has none, staged and renamed
into place (workflow §4.8; so a push takes an ordinary slot, §4.2's exception). Checked on commit
`da4f5af7`, each run in a fresh worktree, alone on the lock, `pullRemoteCache`, `Test/compile`,
`pushRemoteCache` and `ContestFilesPageSpec`:

| Run | sbt | Pulled | Compiled | Pushed |
|---|---:|---|---|---|
| JDK 17, empty cache | 158 s | none ("not found") | everything (`Test/compile` 123 s) | 4 entries |
| JDK 17 again | 38 s | 4 entries | the build definition only | none ("already there") |
| Java 21, JDK 17 entries in the cache | 159 s | none | everything (124 s) | 4 entries of its own |
| Java 21 again | 37 s | 4 entries | the build definition only | none |

The Java 21 runs left every file of the JDK 17 entries as it was (size and time), and the JDK 17
runs left the Java 21 entries as they were. A first try at the JDK 17 miss hit instead: Ivy's
per-user record (`~/.cache/sbt/v1/cache/org.intracer/`) still pointed at entries of the same keys
pushed to a test folder, and the pull read them from there although `-Dwlxjury.remote-cache` named
the shared folder (workflow §4.8 says so); the record and the test entries were deleted before the
runs above. `fmtCheck` and `flow/test` (217) passed in that first try's run.

The scripts, logs and results are in the builder's ignored scratch folder of the worktree.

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

### For "Lambda classes in the test JVMs" (accessed 2026-12-16)

- ScalaTest 3.2.0 release notes (the modules, `scalatest-core` and the style modules):
  https://www.scalatest.org/release_notes/3.2.0
- ScalaTest `RefSpec` scaladoc, 3.2.19 (discovery by encoded names, JVM only):
  https://www.scalatest.org/scaladoc/3.2.19/org/scalatest/refspec/RefSpec.html
- sbt-jupiter-interface (the plugin, `--tests`, JUnit 6 for 0.20.0):
  https://github.com/sbt/sbt-jupiter-interface
- specs2 on `main` (5.x): `TypedEqual.scala` and `MustExpectations.scala`,
  https://github.com/etorreborre/specs2; the 5.0.0 release notes,
  https://github.com/etorreborre/specs2/releases/tag/SPECS2-5.0.0
- Maven Central POMs and listings: `jupiter-interface` 0.20.0, `scalikejdbc-test_3` 4.3.5,
  `play-specs2_3` 3.0.10 and 3.1.0-M9, `specs2-core_3` 5.11.0, `scalatest-core_3`,
  `scalatest-wordspec_3` and `scalatest-refspec_3` 3.2.20, `munit_3` 1.3.6:
  https://repo1.maven.org/maven2/
- JDK 17 `java.lang.invoke.LambdaProxyClassArchive` (from the JDK's `src.zip`; which lambda proxies
  CDS archives): https://github.com/openjdk/jdk17u/blob/master/src/java.base/share/classes/java/lang/invoke/LambdaProxyClassArchive.java
- Local, not committed: the call-site counter (ASM 9.8), the five ports and their runners, the
  `Spin` and CDS drivers, the samplers' CSVs and the agent-check logs of 2026-12-16.
