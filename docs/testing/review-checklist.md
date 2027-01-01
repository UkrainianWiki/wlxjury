# Testing review checklist

For every change with tests, and every change that should have them. Each line points to
[practices.md](practices.md). DB-specific items are in [the DB checklist](../db/review-checklist.md)
"Tests"; authorization cases in [the security checklist](../security/review-checklist.md).

## Layer and isolation

- [ ] Each test sits in the lowest layer that shows the behaviour; CSRF behaviour through
  `CsrfTestApp.withCsrfApp`, headers and CSP through `ProductionFilters` (§1.1).
- [ ] No spec stops the shared app; an own app is stopped in `afterAll` (§1.2).
- [ ] A new spec extends a `testkit` base class (`DbSpec`, `RollbackDbSpec`, `AppDbSpec`, `AppSpec`)
  where it fits, not the traits it holds; a spec on the database always does (`SpecBasesSpec`, §1.4).
- [ ] A spec's statements use its base's session: no `DB.autoCommit` / `DB.readOnly` around statements
  or reads; a wrapper only for `localTx` atomicity or a deliberate second connection (§1.4).
- [ ] A nested `Seq` in a specs2 spec is flattened with its type, `flatten[String]` (§1.4).
- [ ] A spec's own helpers and fixtures are `private` (`protected` in a base); one another spec
  reads is on `SpecMembersSpec`'s allowance with its reader as the reason (§1.4a).
- [ ] A new or changed fixture takes the ids its inserts return (no contest 10, round 1) and its
  emails, unique names and page ids from `testkit.Unique` (`newContests`, `adminContest`,
  `newFiles`); the compiler refuses the old fixed-id helpers, so review checks what no type tells:
  literal emails, unique keys and page ids written to the database, "no such" ids below 1,000,000,
  a DAO call with an id, a whole-table statement (§1.9a).
- [ ] A `ReadOnlyFixtureSpec`'s examples read only its fixture's rows: no list of every contest as root, no count
  over a whole table. Beside other specs its write check and its build again see only those rows, and the guard
  sees only a mapper's `findAll()` (§2.1b, §2.7); its `fixtureRows` names every contest it makes and every account of none.
- [ ] A reusable component (model and template) is tested by a pure spec and a view spec; a page
  using it checks only the values it passes, not the component's rendering (§1.5).
- [ ] A page's logic is in a page model tested by a pure spec; its rows' SQL by a DAO spec with a
  few rows per example; the page's app spec keeps authorization, wiring and a smoke render (§1.6).
- [ ] A rule with a pure spec isn't repeated through the app: each call site keeps one example, proved by a mutation, plus every authorization, CSRF and negative case (§1.6a).
- [ ] A rule two saves apply is one value; where its copies differed, the differences are recorded
  for the maintainer's decision (§1.6).
- [ ] AutoRollback only with the session threaded; anything through a service, `autoSession` or an
  app commits (§2.1), beside the rows of the examples before it: it reads and asserts on its own rows
  (its contest, rounds, accounts, page ids), read by them in the statement (`findAllBy`, a `WHERE`), never
  every row of a shared table mapped and filtered after, a negative scoped by every value the request carried;
  a spec whose point is the whole table mixes in `CleanTablesEachExample` with its reason (§2.1a). A value
  with a unique key (a token hash, a title, a root's wiki account) is the example's own (`Unique`), and the
  affected specs passed once reversed and once shuffled (`-Dwlxjury.test.order`, §8.5).
- [ ] `running(app)` is followed by `SharedTestDb.reregisterDefault()` in a `finally` (§2.4).
- [ ] The spec seeds what it reads; a raw `INSERT INTO vote` keeps `round_image` (§2.5).
- [ ] A new example that fakes only Commons, the monument lists or a category's files does it on
  the shared app (`testDbAppFaking`), not on an app of its own (§2.6).
- [ ] A log capture keeps the example's own lines: `LogCapture.ids(…)` with the ids its lines carry, or
  `onThread` for work on the block's thread; a statement count is `Statements.onThread`. A negative or exact
  assertion on a scoped capture is about a line that always names one of the ids, shown by a mutation (the line
  logged with the example's id fails it); one about a line that may carry none, or about every line, is on
  `LogCapture.everyThread` in a serial spec (§2.6a).
- [ ] A spec that locks, runs DDL, starts threads, opens a connection of its own, swaps the pool, builds an
  app of its own, captures every thread's log lines, sets ScalikeJDBC's settings (a request's statement count),
  resets logback, cleans the tables inside an example or reads the whole server extends
  `testkit.SerialGroup` with a one-line reason (`SerialGroupSpec` holds the list to the code); a long spec with
  one such example moves it to a spec of its own rather than making all its examples serial (§2.7). An app of its own
  on `SharedDbApp` with no other such reason is listed in `SerialGroupSpec.Beside` with its reason instead (§2.7).
- [ ] A new specs2 spec says `sequential` (through its base, or in its body if it extends `Specification` or
  `PlaySpecification`), or is a pure spec of values with a one-line `parallelReason` (`testkit.ExamplesAtOnce`);
  a spec that keeps `sequential` under a converted base gives a `sequentialReason`. When in doubt, `sequential`
  (`ExamplesAtOnceSpec` holds it to the code, §2.7a).
- [ ] The spec is fork-safe: no fixed path another spec reads, no fixed port, nothing another spec
  must have done first in its JVM. It sets up the state it needs itself (a group of its own is
  another JVM and doesn't help) and takes unique resources; a spec that must have a shared
  resource to itself runs alone, weighted N on `ForkedTestGroup` as `QueryPlanSpec`'s group is,
  not merely in a group of its own (§8.5).

## Concurrency and guards

- [ ] A race is tested with a lock spec that waits on `INNODB_TRX`, no sleeps, and fails without
  the lock (§3.1).
- [ ] Vote-writing specs assert `RoundImageInvariants` empty (§3.2).
- [ ] A new guard has a self-test that it finds a real match and flags a bad example; an allowlist
  entry names one file and a reason (§4.1, §4.2).
- [ ] No spec asserts the text of code (a line, expression or token count of a source file): it
  runs the code or scans for a rule with an allowlist (§4.1a).
- [ ] A rewritten read has a parity spec over the listed cases (§4.3).
- [ ] A migration that transforms data is tested on a production-like chain (§4.4).

## Wikimedia and external services

- [ ] No credentials in test config, specs or workflows; bots from `AnonymousBots` (§5.1).
- [ ] A spec that reads live Wikimedia is behind `-Dintegration` or `-Ddocker.tests` and skips
  otherwise; a new flag is forwarded in `build.sbt` (§5.3).
- [ ] OAuth providers and mail are faked (§5.4, §5.5).

## Assertions

- [ ] Elements found by id, data attribute, role or text; no CSS class unless it is the behaviour
  or an icon's glyph (§6.1).
- [ ] Every assertion fails when its element is missing: no conditional checks, no assertion over
  a possibly empty selection; an absence paired with a presence of what it is checked around (§6.2).
- [ ] Permission changes have the refused roles and other contests' resources as cases (§6.3).
- [ ] A new action or button → add it to the round action matrix (`RoundActions`, once it exists)
  and both specs: offered == allowed, and every page showing a round offers its next step; until
  the matrix exists, check by hand ([UI-path testing plan](../plans/2026-11-25-ui-path-testing.md)
  §3 a, b, e).
- [ ] New message keys are in all four files with the same placeholders;
  `MessagesCompletenessSpec` knows any new helper or built key (§6.4).

## Runs and coverage

- [ ] No sleep-based waits or wall-clock timing; clocks injected (§7.2).
- [ ] Each request is awaited (`status(x)`) before what it touches is read or written, unless the
  spec overlaps requests on purpose (§7.5).
- [ ] The affected specs ran (and their results are in the PR); a local full suite only at a release
  boundary, CI's on every PR (§8.1).
- [ ] The coverage report was read for the touched files; uncovered branches there are either
  tested or explained (§9.3).
- [ ] A new user-visible flow has a story ID in [stories.md](stories.md) and a tagged test, or is
  listed there as uncovered; a new tag cites a story whose sentence the test shows (§9.4).
- [ ] A change that adds a test layer, a flag or a guard updates this practices doc in the same PR
  ([workflow](../workflow/practices.md) §8).

## Before merge

- [ ] The PR's Scala and sbt files are formatted (`sbt fmtCheck`, CI's `scalafmt` job); a change to `.scalafmt.conf`
  comes with its reformat ([workflow](../workflow/practices.md) §5.5).
- [ ] Every review thread (CodeRabbit's or a person's) has a reply on the thread (the fixing
  commit, or a reply per [workflow](../workflow/practices.md) §3.1) and is resolved; the `master`
  ruleset blocks the merge otherwise. No CodeRabbit review (rate limit) is no reason to wait
  ([workflow](../workflow/practices.md) §3.4).
