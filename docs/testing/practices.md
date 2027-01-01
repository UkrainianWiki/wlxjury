# Testing practices

How the jury tool is tested: which layer a test belongs to, how it stays isolated, what it may
and may not assert, and what a run costs. Each rule has a short why and an example in this
repository. Reviewers tick [review-checklist.md](review-checklist.md). Rules owned by another
practices doc are pointed to, not repeated: DB isolation and lock specs in
[db/practices.md](../db/practices.md) §7.6, §9; load tests and benchmarks in
[performance/practices.md](../performance/practices.md); negative authorization cases and the
security guards in [secure-coding.md](../security/secure-coding.md) §9 and §21; how agents run
checks in [workflow](../workflow/practices.md) §9. **Sources:** the CI plan
([`2026-11-03-ci-and-scalawiki-packages.md`](../plans/2026-11-03-ci-and-scalawiki-packages.md)),
the test-speed results in `98a8a79e:docs/plans/2026-11-01-open-followups.md`, and the
theme-modes invariants in `98a8a79e:docs/plans/2026-10-31-theme-modes-and-design-system.md`.

## Contents

1. [Layers](#1-layers)
2. [Isolation and the shared server](#2-isolation-and-the-shared-server)
3. [Concurrency: lock, invariant and stress tests](#3-concurrency-lock-invariant-and-stress-tests)
4. [Guard, parity and migration specs](#4-guard-parity-and-migration-specs)
5. [Wikimedia, live and high-load tests](#5-wikimedia-live-and-high-load-tests)
6. [What a test asserts](#6-what-a-test-asserts)
7. [Flaky tests](#7-flaky-tests)
8. [Runtime budget and CI](#8-runtime-budget-and-ci)
9. [Coverage](#9-coverage)
10. [Browser tests](#10-browser-tests)
11. [Guards](#11-guards)
12. [Where the code doesn't follow these yet (for triage)](#12-where-the-code-doesnt-follow-these-yet-for-triage)

## 1. Layers

**1.1 Put a test in the lowest layer that can show the behaviour.** *Why:* a unit spec runs in
milliseconds; a spec through the router starts an app and seeds its rows.

| Layer | Where, how | Use it for |
|---|---|---|
| Unit | specs2/munit without a database (`views.*` renders, `CsvSpec`, `CommonsLoginSpec`) | pure logic, a template's output, parsing |
| DB spec | `SharedTestDb`: `testkit.RollbackDbSpec` with `AutoRollbackDb` (or `dbTest`), or `testkit.DbSpec`'s committed examples (§1.4, §2) | DAOs, SQL, transactions, migrations |
| Play-app spec | `testkit.AppDbSpec` (§1.4): `testDbApp { implicit app => }`; a fake Commons by `testDbAppFaking` (§2.6); a custom config by an implicit `cfg` map, or one app a spec's examples share: `db.scalikejdbc.OwnDbApp` | controllers, services wired by Guice |
| Router + CSRF | `CsrfTestApp.withCsrfApp` (the CSRF filter on; the test config has it off) | POSTs with and without the token, `Csrf-Token` headers |
| Production filters | `security.ProductionFilters.withSharedApp`; `withApp` / `withAppWith` / `OwnApp` for app-level state | CSP, allowed hosts, security headers, `SecurityHeadersSpec`, `LoginCsrfSpec` |
| Jest | `javascript-test/*.test.js` on `public/javascripts/`, jsdom (the default environment, `jsdom-environment.js`; a spec that builds its own windows runs in `node-jsdom-environment.js` and takes the global `JSDOM`, never `require("jsdom")`: dependencies §2.1); `sbt test` runs it (`jsTest`, `npm ci`) | page scripts: votes, keys, menus, pager |
| Python | `scripts/deployment/test_deployment.py` (68 tests, `python:3.8.20-slim`, `--network none`), `test_database_restore`, `test_release_script` (24, in `Dockerfile.test` against the `sbt dist` ZIP); `scripts/test_agent_check.py`, `scripts/test_local_images_maintenance.py` (a temporary cache folder) | the deploy and release tools |
| Gatling | `test/gatling/simulations/`, compiled by `Gatling/compile`, not `Test/compile` (the fixture and benchmarks of `test/gatling/setup/` are in `Test`); `sbt gatlingAll` | load and latency: [performance](../performance/practices.md) §1 |
| Browser | `browser-test/` (Playwright: one current build each of Chromium, Firefox and WebKit) on the `UiShotsServer` fixture: §10 | what only a real engine shows: votes and Back, keys, first frames, CSP and console |

**1.2 One Play app per JVM.** `SharedPlayApp` and `ProductionFilters.withSharedApp` reuse one app
and the shared container; a spec never stops them (no `running`, no `TestServer` around the shared
app). A spec that needs its own app uses `withApp`/`OwnApp` (`OwnDbApp` without the release's
filters) and stops it in `afterAll`. *Why:*
each app start costs seconds; one not built by `SharedDbApp` also replaces the default pool (§2.4).

**1.2a The test apps share one `MessagesApi`.** A per-test app (`testDbAppWith`, `testDbApp` with
a config) and `ProductionFilters`' apps bind the shared app's `Langs` and `MessagesApi`
(`db.scalikejdbc.SharedMessages`) instead of loading the messages again. An app keeps its own when
its config sets a setting they read (`play.i18n.*`, the session cookie's path or domain:
`SharedMessages.Paths`) or its overrides bind `MessagesApi` or `Langs` (a bound `Langs` gets a
`MessagesApi` built from it); a spec that tests how the messages
load does one of these, or builds its own `GuiceApplicationBuilder`. *Why:* parsing the four
`conf/messages.*` files is the largest part of an app's start, and they don't change during a run.

**1.3 Jobs run inline in tests** (`jobs.mode = inline` in `test/resources/application.conf`;
`services.TestRoundServices` without an app). A spec of the scheduler itself
(`JobSchedulerSpec`) builds its own.

**1.4 A spec extends a base class, not the traits.** The bases are in the package `testkit`, of `services/test/` (the
database's) and `test/` (those with the Play app, §1.8e):

| Base | It is | For |
|---|---|---|
| `org.specs2.mutable.Specification` | specs2's own | a unit spec: no database, no Play helpers; it says `sequential`, or why its examples may run at once (§2.7a) |
| `testkit.AppSpec` | `PlaySpecification`, `sequential` | Play's test helpers (`FakeRequest`, `status`, `contentAsString`) without a database; with `PlayTestDb`, a Play-app spec that needs no more of `AppDbSpec` |
| `testkit.AppDbSpec` | `PlaySpecification` with `PlayTestDb` (`testkit.AppDbSpecBase`), `sequential` | a spec through the Play app: `testDbApp { implicit app => }` (§2.1), of the serial group (§2.7) since `last-specs-scoped`, and `ReadOnlyFixtureSpec`'s (on it, its specs in the group or not): a spec outside them extends `ScopedAppDbSpec` (`ExamplesAtOnceSpec`) |
| `testkit.ScopedAppDbSpec` | `AppDbSpec` without `sequential` (both on `testkit.AppDbSpecBase`), with a `parallelReason`; its `route` and `call` refused while the example's thread holds a connection (§2.4a) | a converted `AppDbSpec` spec, whose examples' rows, Commons keys and log lines are their own: its examples run at once (§2.7a) |
| `testkit.ReadOnlyFixtureSpec[F]` | `AppDbSpec` with `BeforeAll` (`buildFixture` once, its roots `fixtureRows`) and `AroundEach` (the write check) | a spec through the Play app whose examples only read: `readApp { app => }` on `fixture` (§2.1b) |
| `testkit.DbSpec` | `Specification` with `TestDb`, `BeforeAll` (`SharedTestDb.init()`), `BeforeEach` (`SharedTestDb.beforeExample()`: the id-keyed caches reset; the tables are emptied once per fork, §2.1a), `sequential` | a spec through services or `autoSession` without the app, or one whose examples commit their data (§2.1), of the serial group (§2.7), alone since `three-beside` (§2.7a): a spec outside it extends `ScopedDbSpec` (`ExamplesAtOnceSpec`) |
| `testkit.ScopedDbSpec` | `DbSpec` without `sequential` (both on `testkit.DbSpecBase`), with a `parallelReason` | a converted `DbSpec` spec, whose examples' rows are their own: its examples run at once (§2.7a) |
| `testkit.RollbackDbSpec` | `Specification` with `TestDb`, `BeforeAll` (`SharedTestDb.init()`), `sequential` | a DAO spec whose examples roll back (`AutoRollbackDb { implicit session => }`) or read only the schema (§2.1) |
| `testkit.ScopedRollbackDbSpec` | `RollbackDbSpec` without `sequential` (both on `testkit.RollbackDbSpecBase`), with a `parallelReason` | a converted `RollbackDbSpec` spec, whose examples' keys are their own: its examples run at once (§2.7a) |

The database bases give a spec's reads and writes outside a transaction an implicit auto session,
as the DAOs' defaults once did (the explicit-sessions plan's `readers-no-default`): `s` in `DbSpec`
and `PlayTestDb` (so `AppDbSpec` and `ReadOnlyFixtureSpec`), `session` in `RollbackDbSpecBase` (the name
of `AutoRollbackDb`'s). A spec's own transaction names its session the same (`DB.localTx { implicit s => }`,
`implicit session =>` in a `RollbackDbSpec`), and so does a hook's parameter (`(implicit s: DBSession)`),
so that it shadows the base's: under another name the two are ambiguous, since Scala 2 gives an
inner implicit no priority. For the same reason a spec declares no implicit session of its own beside
the base's, and names no other local value `s` where it reads (a series id is `sid`, a fixture `fx`,
a scheduler `scheduler`): it would hide the base's. A spec without a database (a statement built but not
run, a mocked repository) gives what takes a session `scalikejdbc.NoSession`, which fails if anything reads.

In a specs2 spec a nested `Seq` is flattened with its element type given (`lines.flatten[String]`), a
`Seq` of `Option`s as usual. *Why:* specs2's matchers put an implicit conversion from a `Seq` to a `Seq` of
checks in scope, which Scala 3 picks for a bare `flatten`: the result holds specs2's `ValueCheck`s and not the
elements, so an equality fails and a negative check (`must not(contain(token))`) passes whatever the
lines say (found by the Scala 3 port, #608).

A spec's own statements use its base's session: a statement, or a run of them, is not wrapped in
`DB.autoCommit(implicit s => …)`, since on the auto session each bare statement already gets its own
connection, committed at once, and `DB.autoCommit` groups nothing. Nor is a read wrapped in
`DB.readOnly`; its one difference, a session that refuses writes, is no check a spec relies on (a
reader under test runs in the app's read anyway). A wrapper only where it does something:
`DB.localTx` around writes that must commit together, or a deliberate second connection inside an open
transaction (a lock spec, a hook), where a local `implicit s` would otherwise take the write.

Other traits follow the base (`extends AppDbSpec with AccountTestSupport`). A spec that needs more
before each example overrides `before` and calls `super.before`; one whose examples still need empty
tables mixes in `testkit.CleanTablesEachExample` with its reason (§2.1a); more before the first, `beforeAll`
and `super.beforeAll()`. Every base says `sequential` but `ScopedDbSpec`, `ScopedRollbackDbSpec` and `ScopedAppDbSpec`, a converted spec's (§2.7a). A spec on the database extends one of these,
never `Specification` or `PlaySpecification` with `TestDb`, `PlayTestDb` or its own truncation
(`testkit.SpecBasesSpec`, §11); one that differs extends `AppSpec` with what it needs. A spec with a database or
an app of its own (the migration specs, `SchemaBaselineSpec`, `ConnectionPoolConfigSpec`,
`MigrationOrderSpec`, `ReadinessDatabaseSpec`, the Docker and Gatling smoke specs) mixes none of
these and stays on `Specification`.
*Why:* a trait's members get forwarders in every class that mixes it in, and `PlaySpecification`
is a trait of specs2's `SpecificationLike` and ten Play traits; through an abstract class they are
generated once. Measured: the cold test compile 15 % faster, its sampled live heap about a fifth
smaller, and it passes at 2048m ([plan](../plans/2026-11-30-test-framework-evaluation.md) §11).

**1.4a A spec's own members are `private`.** A top-level member of a spec class or of its
companion object (a helper `def`, a fixture `val`, an `implicit val`, a case class) is `private`;
`protected` in a base that subclasses use; an `override` (also of an abstract member) keeps its
parent's visibility. One that another spec of the same file reads is `private[package]`
(`UserContestSpec.badRoles`); one that a spec in another file reads stays public, and its file is
on `testkit.SpecMembersSpec`'s allowance with the reader as its reason (`RouteAuthSpec.Public`,
read by `SignedOutSpec`). Test sources compile with `-Wunused:privates` as an error
(`build.sbt`; not the Gatling simulations), so a private member or default argument nothing reads
fails the compile and is deleted. *Why:* a public helper looks shared and is never reported as dead; most
specs' helpers are read by their own examples only.

**1.5 A reusable component is tested once, as a component.** Its model gets a pure spec and its
template a view spec that renders it from model values, edges included; a page that uses it
checks only that it passes the component the right values (its count, its page, its URLs), not
the component's rendering again. Example: the pager. `controllers.gallery.PagerSpec` tests `Pager`'s
arithmetic, `views.gallery.PagerNavViewSpec` renders `pagerNav`/`pageLinks` (the range, the four links,
the page box's URL, `max` and width, nothing for one page), and `GalleryOrderSpec` and
`ContestFilesPageSpec` keep one range per page and the links that show the page's URLs. *Why:* a
page spec starts an app and seeds a database to check what a template shows for given values,
and each page that repeats it is one more place to change when the component does.

**1.6 A page's logic is tested once, as a page model.** What a page decides (its order and ties,
the columns it shows, its counts, the numbers' form, its URLs) sits in a page model the controller
builds from what it read and the template draws; logic found in a controller or a template moves
there first. The model gets a pure spec that builds its input in memory, and its template may get
a view spec that renders it from model values; the SQL that gives the model its rows gets a DAO
spec whose examples each seed the few rows that show one rule, not one fixture shared by all. The
page's app-level spec keeps authorization with every negative case (§6.3), the wiring (a
request's parameters reach the model, the page shows its result) and a smoke render. Example: the
authors list. `controllers.contest.AuthorsPageSpec` tests `AuthorsPage` (built from rows by
`AuthorsPage.from`), `views.gallery.AuthorsViewSpec` renders `authors.scala.html` from it,
`db.scalikejdbc.authors.AuthorStatsSpec` tests `AuthorStats`' grouping and counts, and
`AuthorsSpec` keeps the refusals, one sorted round page and the links to the list. A component
a page reuses is §1.5's. *Why:* each ordering case behind a Play app and a
54-line fixture cost a truncation and requests, and the shared fixture hid which row showed which
rule; on the model a case costs microseconds.

A rule a service applies in more than one save (what a save writes and refuses, from what was
posted and what is stored) is likewise one value, called by each save in its transaction after its
locks (db practices §5.4); its call sites keep their wiring examples as §1.6a says. Where two
copies of such a rule differ, the value names the differences and they are recorded for the
maintainer's decision, not kept as a pattern. Example: `services.RatingEdit` (the jurors form's
Distribute and the Rating section's save), `services.round.RatingEditSpec`.

**1.6a A rule with a pure spec isn't run again through the app.** Once a rule's cases are checked
as values, a spec through the app or the database keeps one example per place that applies the
rule (its call site), chosen so that breaking that place's wiring fails it, as a mutation shows
when the example is written; plus authorization, CSRF and every negative case (§6.3). It doesn't
repeat the rule's cases. A place may read the rule wrongly in a way only some inputs show (the
round's columns instead of the rule's operands, a country's scheme instead of the contest's):
the kept examples include such an input. Example: the category rule. `CategoryRuleSpec` has the
truth tables, empty and identical operands and the clauses inferred from older rows;
`CategoryClauseSpec` runs a union and a minus through the reference filter, round creation, "Count
new files" and a top-up, and an older, never canonicalized row whose operand is not its column (an
exclusion stored as the second category, without a clause). A union is lost if the round is read
back without its clause, a minus fails if the two operands are swapped, and the older row fails if
a place reads `round.category` instead of the rule's first operand. In the same way
`RegionSchemeSpec` names regions while the gallery's region menu keeps a Ukrainian contest's
nomination and another country's ids, the contest files' menu and the monument card a nomination
each; and `RoundCountsSpec` does the counts' arithmetic while `RoundCountsVoteSpec` keeps the votes'
routes, the worst mark and the gate. *Why:* the 16 category cases removed took about 4 s through
round creation and repeated the value spec's cases. Only one of them (an exclusion stored as the
second category) told the rule's operands from the round's columns, and only in the reference
filter: creation stores the canonical form, so no case checked how the production places read
them. One example with the right input checks more than many cases.

**1.7 Where a DAO or migration spec goes.** A DAO spec is in the sub-package of
`db.scalikejdbc` for the tables it tests:

| Package | Its specs |
|---|---|
| `db.scalikejdbc.round` | rounds: their finders, status, creation time, stars, jurors and their statistics, a list version's lookups, the criteria catalogue and a round's criteria |
| `db.scalikejdbc.round.files` | a round's files, `round_image`: its writers and readers, its invariants, counts and events, the round-first guard |
| `db.scalikejdbc.vote` | `vote`, `vote_aside`, the selections and a juror's reads of them |
| `db.scalikejdbc.image` | images, categories, monuments, regions, the contest's file lists |
| `db.scalikejdbc.authors` | the authors list's SQL (`AuthorStats`), first uploads |
| `db.scalikejdbc.user` | users, memberships, contests, tokens, COI members |
| `db.scalikejdbc.locking` | the lock-order and row-lock specs (db §7.1), which wait on `INNODB_TRX` (§3.1) |
| `db.scalikejdbc.platform` | what every DAO stands on, across tables: the schema baseline, the connection's time zone, SQL logging, the transaction runner, the test apps' shared messages |
| `db.scalikejdbc` | no spec: the harness (`SharedTestDb`, `TestDb`, `AutoRollbackDb`, `SharedPlayApp`, `PlayTestDb`, `OwnDbApp`, `HikariTestPool`, `LockWaits`, `HeldRoundLock`, `TestVoteWrites`, …) |
| `db.migrations` | a migration's spec, the migration rules' guards, the Flyway upgrade (db §8.8 says when a migration's spec goes) |
| `db` | the pool and column-length checks, the source guard `VoteRowLockSpec`, and the migration helpers that controller specs import |

A spec's file opens with chained package clauses, one per level (`package db.scalikejdbc`, then
`package round` and `package files`), so the DAOs and `TestDb` are in scope without imports and
`private[scalikejdbc]` members stay visible. `testOnly db.*` still runs them all: sbt's `*` matches
dots too. A package over about 15 files is split one level further, as §1.8's are. The harness (15
files) stays in `db.scalikejdbc` itself, the one package without specs: there the clauses put it in
scope of every DAO spec, and a `db.scalikejdbc.harness` would change the imports of the 158 files
that use it, for a package that is read by name anyway. A helper only one package's specs use goes
with them (`MessageStub` in `services.regions`). *Why:* as §1.8's: a package of about 12 specs is
read at a glance.

**1.8 A controller spec goes in its feature's package.** `test/controllers` is grouped by feature,
and a package over about 15 files is split one level further by what its specs test, so that a
package holds about 12:

| Package | Its specs |
|---|---|
| `controllers.round` | a round's phases, its state for a juror, the Rounds page's start block, its origin and viewers, Round info |
| `controllers.round.header` | the round's frame, header, headings, labels, links and menu, its actions against the pages, the retired round pages |
| `controllers.round.list` | the Rounds page's menus, reads and rows, the round statistics' counts |
| `controllers.round.edit` | the round form as a page: its state, its errors and refused saves, the contest checks of its save and cut list |
| `controllers.round.edit.settings` | what a save records: the settings log, the criteria, the directions, note and deadline, the track |
| `controllers.round.edit.steps` | File rules at its own address (its page model and reads), the setup steps and wizard |
| `controllers.round.edit.form` | the round form's fields and choices |
| `controllers.round.source` | which files a round takes |
| `controllers.round.jurors` | "Jurors and voting" |
| `controllers.round.files` | Matching files: its tabs, the review page and Distribute, the file list repair |
| `controllers.round.files.list` | a round's lists (`RoundList`): their filters, places, counts and the lists of all the jurors' votes |
| `controllers.account.members` | what admins and root do to others' accounts: the users page, its filter and order, finding and adding (from another contest too), accounts in several contests, an email changed by an admin, the account reviews' fixes |
| `controllers.account.members.roles` | roles and root, the last admin, removing a member |
| `controllers.account.members.passwords` | another account's password set by an admin, links to share and the list of links |
| `controllers.account.duplicates` | one person's several accounts: the duplicates report, join, retire, a wiki account taken or not confirmed |
| `controllers.account.own` | a person's own account: the profile, its API tokens, an invitation's acceptance |
| `controllers.account.signin` | sign-in, OAuth, sessions |
| `controllers.contest` | the contest's files page, authors, health, the contests page, CSV, a retired contest |
| `controllers.contest.imports` | a contest's imports, its upload period and monument id template |
| `controllers.contest.series` | contest series and the reuse report |
| `controllers.gallery` | a round's galleries: order, regions, menus, the pager, monuments |
| `controllers.gallery.comments` | comments and the comments reports |
| `controllers.gallery.votes` | votes, whose votes a viewer sees, the results by score rule and by criteria |
| `controllers.gallery.image` | the large view, the image proxy, stored authors |
| `controllers.jobs` | the jobs' pages and controls |
| `controllers.site` | the admin pages' current contest, help links, a juror's contests, setup |
| `controllers.site.http` | what every request passes: hosts, CSRF, `Secured`, missing resources and denials, readiness, log lines, column lengths |
| `controllers.site.assets` | assets, webjars, image URLs, colour sets and themes |
| `controllers` | a spec across features: the audits' `MutationAuthorizationSpec` and `CoiAuthorizationSpec` |

A spec opens with chained clauses, `package controllers` and then `package round.edit.form`, so
the members of `controllers` (also `private[controllers]` ones) stay visible without imports. A new
spec goes beside the specs of the feature it tests, in the row of the table that names it; one goes
in `controllers` itself only when it spans features. The helpers specs share (`CsrfTestApp`, `AccountTestSupport` with `RecordingMail` and `OfflineWikiAccounts`,
`Fixtures`, `RoundPhaseFixtures`, `AuthzCast`, `RoundFormSource`, `LogCapture`, `NavMenus`, `CsvRows`, `TestBlocking`,
`SharedWikimedia`) are
in `test/testkit/` beside the bases, imported as `testkit.CsrfTestApp`. *Why:* a sub-package
`controllers.testkit` would hide the root `testkit` from every spec in `controllers`; a package of
about 12 specs is read at a glance, one of 25 is not.

`testkit` itself stays one package of 25 files, over the 15: its 19 bases and helpers and the 6
specs of the kit (`SpecBasesSpec`, `SpecMembersSpec`, `WriteCheckSpec`, `PageLoadsSpec`,
`ReadOnlyFixtureBaseSpec`, `SharedWikimediaSpec`), each beside what it tests. A spec imports each
member by its name (`testkit.DbSpec`, `testkit.SignIn`), so a member is looked up by name rather
than found by browsing. Sub-packages (the bases, the fixtures, the request helpers) would change
the imports of 365 files (359 import a base, 181 a fixture or a request helper) and tell the
reader nothing the name doesn't.

**1.8a A view spec goes in its page's package.** `test/views` is grouped by what its specs render,
under the name of `web/app/views`' own folder where there is one (`large`, `round`, `bs`) and the
controllers' feature name otherwise, a package holding about 12:

| Package | Its specs |
|---|---|
| `views.large` | the large view: the URLs its votes and keys go to, its side column, the image's box, the next file's photo, image loading, the fixtures of its keys for Jest |
| `views.gallery` | the galleries and lists: by rate, the tiles' stars and descriptions, the chips and their fixture for Jest, the criteria results, the file list, the comments report, the pager, the authors list |
| `views.round` | a round's pages: the header, icons, labels, Round info's rows, the change log's entries, the statistics table, start and stop, the Track chip, the cut picker, the jurors per file summary |
| `views.site` | what every page shares: the layout, the colour mode and set, the headings, the account menu, the tab icon, a job's status |
| `views.bs` | the form helpers of `views/bs` (with their test template `bstest`) and fields built on them: the category suggestions, the collapsible cards, the timezone select |
| `views.scripts` | the scripts and the content security policy: no inline scripts, the inline ones' hashes, the policy, the scripts' texts |
| `views.texts` | messages and links: the messages files complete, plurals, help links, links that leave the tool, wiki links, Commons user pages |
| `views` | no spec: the helpers specs of several packages read (`LargeViewRenders`, `AppRoutes`, `ExternalLinksCheck`, `HelpLinksCheck`) |

A spec opens with chained clauses, `package views` and then `package large`, so the members of
`views` (the helpers, also `private[views]` ones) stay visible without imports. A new view spec
goes in the row of the table that names what it renders, never in `views` itself; a helper only one
package's specs read goes with them, one that several read stays in `views` beside the others.
*Why:* as §1.8's: 49 specs in one package are not read at a glance. The shared helpers render
views or check their links, and the controller and security specs that use them name them as
`views.…`; unlike a `controllers.testkit`, a package `views` hides nothing.

**1.8b A service spec goes in its service's package.** The package `services` of the specs (mostly in
`services/test/services`, §1.8e) is grouped as
`services/app/services` is: a spec of `services.X` code is in `services.X`. The specs of the services in
`services/app/services` itself are grouped by what they test, and a package over about 15 files is split one
level further, as §1.8's are:

| Package | Its specs |
|---|---|
| `services.round` | a round through `RoundService`: its creation and number, its settings log, the rating change, the lineage and track, the settings fingerprint, the criteria switch, the cut picker |
| `services.images` | the local image cache (`LocalImageCacheService`, its benchmarks, its live and Docker specs), changed images |
| `services.site` | the safeguards every part uses: `PasswordHasher`, `Passwords`, `LogSafe`, the links and User-Agent towards Commons |
| `services.distribution` | the distribution job itself: its passes, end check and image check, the previous rounds merged, the review and its Distribute; the hold of a round by a job of the pausing kinds (`RoundHoldSpec`, with a handler of its own; each handler's spec keeps one example that it holds its round) |
| `services.distribution.source` | which files a round takes and keeps: filters, categories, rounds left out, lists and CSV, the source preview and its apply (`RoundMembershipHandler`), conflicts of interest (`RoundConflictsHandler`) |
| `services.distribution.jurors` | a distributed round's jurors (`RoundRebalanceHandler`): a juror added, the jurors per file, a reassign, the jury's changes in the log, the handlers' locks, a juror's role re-checked |
| `services.imports` | the import jobs: a contest's files, winners pages, monument lists, authors, first uploads, the file check and deleted files, contests from a category; the fake sources |
| `services.imports.commons` | the Commons client: the anonymous bots and the test config's anonymity, the login, the API's paging, the live monument lists |
| `services.imports.text` | the text of a page or a pasted list: titles, authors, countries, monument ids |
| `services.jobs`, `services.oauth`, `services.series`, `services.diagnostics`, `services.regions`, `services.places` | their `services/app/services` package |
| `services` | the helpers that specs of several packages (and controller and DAO specs) share: `TestRoundServices`, `TestImportServices`, `TestConflicts`, `FakeWikimedia`, `NoLiveWikimedia` |

A spec opens with one chained clause per level, `package services` and then `package round` (or
`package distribution` and `package source`), so the members of `services` and of each package
above it (also their `private[...]` ones) stay visible without imports; the specs that were already
in a package (`package services.imports`) keep their one clause. A helper that one package's
specs use goes with them (`CommonsImageFetcher` in `services.images`); one that several share stays
in `services`. `testOnly services.*` still runs them all. *Why:* as §1.8's: a package of about 12
specs is read at a glance, and a spec is found beside the code it tests.
**1.8c A security guard goes in the package of what it guards.** `test/security` is grouped by
the kind of rule its specs check:

| Package | Its specs |
|---|---|
| `security.access` | who may do what: every routed action behind a builder (`RouteAuthSpec`), every non-public route refused to the signed out (`SignedOutSpec`), role values, the series admins' reach, what the modules `web-auth`, `api`, `graphql` and `web` may use and hold, and what stays in the root (`WebAuthModuleSpec`, `ApiModulesSpec`, `WebModuleSpec`), and that bcrypt, the sending of mail and Google's provider are in `accounts-password` and `accounts-email` alone (`AccountModulesSpec`) |
| `security.data` | the database: SQL text and digests (`RawSqlSpec`), the structural writes and their locks, the auto sessions' allowances, the juror vote writers, a contest's own category, what the modules `core` and `services` may name and hold (`CoreModuleSpec`, `ServicesModuleSpec`) |
| `security.output` | what leaves the app: exception text, CSV, log lines, raw HTML sinks, the security headers (`SecurityHeadersSpec`), a round's number in messages |
| `security` | no guard: the helpers that guards and other specs share, `SourceScan` (a scan of the sources of all modules, §1.8d) with its `SourceScanSpec`, and `ProductionFilters` (an app with the release's filters and policy) |

A spec opens with chained clauses, `package security` and then `package access`, so `SourceScan` and
`ProductionFilters` stay in scope without imports; other specs keep naming them
`security.ProductionFilters`. `testOnly security.*` still runs them all; `SignedOutSpec` and
`SecurityHeadersSpec` start the test app (Docker), the others scan the sources. A new guard goes in
the row that names its rule (secure-coding §21 lists them). *Why:* a guard is found beside the
guards of the same kind of rule, and 17 files in one package are not read at a glance.

**1.8d A spec that reads the application's or the tests' sources reads them through `SourceScan`.** `"app"` there is
the sources of every module: `build.sbt` gives the test JVMs the source folders of the application and
of each project it depends on (`-Dwlxjury.source-roots`), so a new module is scanned without being
named in a spec. A new module keeps its sources in `<module>/app/`, whose files the guards see as
`app/…`, so an allowlist stays right when a file moves between modules; `flow`'s are seen as
`flow/src/main/scala/…`. A missing list, a listed folder without a Scala file and one `app/` path in
two modules are errors. `"test"` is, in the same way, the tests of every module that has a `test` folder
(`-Dwlxjury.test-roots`), seen as `test/…`, and `testkit.ClassRefs.testClasses` their compiled classes
(`-Dwlxjury.test-classes`). `files` blanks the comments, `read` keeps the text as it is.
`SourceScan.routes` is `conf/routes` and the routes files it includes (`web/conf/web.routes`, the pages'), wherever they are. *Why:* a guard
that walks a folder itself passes on a module it never looked at. Enforced by `security.SourceScanSpec`,
which also refuses a module's folder that isn't its `app` or `test`, and a walk of `app/` or `test/`
(but `test/resources/`) or a read of a routes file by path in another spec. The exception is `flow`: its `ViewScan` and its own specs read `web/app/views` by path, since the
module can't use a helper of the application's tests.
A spec that reads the application's compiled classes reads them through `testkit.AppClasses`, for the same
reason: the classes of `services`, `controllers` and `modules` are in several folders (`testkit.AppClassesSpec` counts the modules).

**1.8e A spec goes in the lowest module that compiles it.** Its package stays the same (§1.7–§1.8c); only the folder
differs, and `test/…` in these practices means the folder of any module:

| Folder | Its specs and helpers |
|---|---|
| `core/test/` | what needs `core` alone, without the shared database: the domain, the texts, the migrations' rules; the gate of the specs in flight and the plain helpers (`Unique`, `LogCapture`) |
| `services/test/` | what needs the services or the shared test database: the services, the jobs, the imports and the DAOs' specs, since the harness (`SharedTestDb`, `DbSpec`, `TestData`) refuses the live Wikimedia through classes of `services` |
| `accounts-password/test/`, `accounts-email/test/` | the specs of the hasher, and of the mailer and the real providers; what needs the JVM's hasher but no application (`testkit.PasswordSignIns`) |
| `test/` | the rest: specs that start the application, of requests and pages, of `web-auth`, `api`, `graphql` and `web`; the guards that read all sources or classes; `deployment`, `plans`, `stress` and `gatling` |

`services`' specs see `core`'s helpers, the account modules' see both, the root's see all. Fixture accounts' hashes come from `testkit.TestPasswords`, which needs no hasher. A helper goes to the lowest module with a spec that uses
it. **The root runs them all:** `sbt test` and `testOnly` in the root take the specs of `flow`, `core`, `services` and the account modules
with their own, in the forks and with the balance of §8.5, and don't run the modules' tasks beside it. One module's
specs run alone with `sbt core/test`, `sbt "services/testOnly services.jobs.*"`: compiled without the pages and the
root's specs, in one fork, one spec at a time. `warts`' specs need a classpath of their own: `sbt test` runs them, but a `testOnly` reaches
them only as `warts/testOnly`. *Why:* the compiler shows that a spec of `core` or `services` needs nothing above it.
Enforced by the compiler; that such a spec starts no application, by `testkit.ModuleTestsSpec`; that a file isn't in
two modules, by `security.SourceScan`.

**1.9 A spec reuses the shared helpers; it doesn't copy them.** Before writing a private helper,
look in the package `testkit` (in `core/test/`, `services/test/` and `test/`, §1.8e): `SignIn` (a session as a sign-in issues it, `sessionFor(user, contestId)`,
`request.signedInAs(user, contestId)`, and `request.signedInTo(cast, email)`, in the contest an
`AuthzCast` signs its member in to), `AccountTestSupport.person` (an account with a role,
a password, a verified email or not, a wiki account), `TestData`'s builders of a spec's data:
`createContest`, `createUser`, `member`, `memberOf`, `createRoot`, `createRound`, `addJurors`,
`newFiles` (640×480 unless a size is given), `addToContestCategory`, `addContestFiles` (a spec's own files,
inserted and put into the contest's own category, made its files' one), `votes` with `saveVotes`, `addComment`; `AuthzCast`, an
authorization spec's cast (a contest's jurors, organizer and admin, an inactive member, another
contest's admin, root), whose differences (which kind of inactive membership, which contest is the
other, its juror or organizer, root or not, the admin the cast's or the one the spec's contest helper
makes) are parameters, also for a cast an example adds to its contest; and `Fixtures`' named scenarios:
`adminContest` (contests and their admin, with root and jurors if asked; what differs between
specs, such as names, verification, password and the admin's other contests, is a parameter) and
`verifiedRoot` (root alone); and `LogCapture`, what a block logs: one logger's lines or events
(`lines`, `events`: at DEBUG and up, or at the level given, such as INFO), several loggers' lines
(`apply`), every event the loggers' levels pass (`all`, with loggers to take at DEBUG; `errors`,
with the exceptions' causes) and, on `everyThread` alone, ScalikeJDBC's statement lines (`sql`),
each kept by whose they are: `LogCapture.ids(contests, rounds, accounts, tokens)` (the example's
own ids), `onThread` or, in the serial group, `everyThread` (§2.6a); a capture sets no logger's level, so captures nest and
overlap; a spec attaches no appender of its own. `Statements.onThread` counts the statements a
block runs on its own thread (§2.6a). A helper that a second spec needs moves there
rather than being copied; one that differs in substance stays the spec's own. The authorization
cast is `AuthzCast`; accounts that are the example's point (a performer matrix, accounts that
collide, an account made before the admin on purpose) stay in the example, and the contest and
admin made before them come from `adminContest`; an admin made after them, or a second admin,
stays in the example too. A spec that sends an older or partial session on purpose
(`SessionsSpec`) builds it itself. A fixture reads as its scenario (who, which files and authors,
which votes and comments), built from the builders; one over about 25 lines is split or uses
them, and keeps in its own words only the state that is its subject (a raw row no DAO writes, a
file set aside). A fixture account's password hash comes from `testkit.TestPasswords`
(`secretHash`, `hash(password)`: bcrypt as the app's hasher makes it, at the tests' cost, once per password and JVM),
which `member`, `person`, `adminContest`, `AuthzCast` and `phaseContest` use; only a spec of
hashing itself (a salt, a cost, a legacy hash's upgrade, a changed password) calls
`PasswordHasher`. *Why:* a copied helper drifts from its copies, and a long fixture hides what
its examples rely on; a fresh bcrypt hash per fixture account was about 30 s of CPU a run in one
fork (14,922 accounts; plan [§12](../plans/2026-11-30-test-framework-evaluation.md)).

The round specs' contest and its accounts are `RoundPhaseFixtures.phaseContest`, and the viewers of
its rounds `viewers(c)` (each a `RoundPhaseFixtures.Who`, as a request has them); a spec that needs
only those its pages refuse takes `outsiders(c)` (another contest's admin, and an admin there whose
membership of `c` has the role "no"), and one that needs only a series admin `seriesAdmin(c)` (the
first of `seriesAccounts(c)`). A round form spec
whose contest, files and accounts are all the plainer contest takes them from `phaseContest`'s
options (fewer files and accounts, another contest's admin), as `RoundFormRefusalSpec` and
`CutPickerFormSpec` do; one that builds its own contest and files, and whose accounts are the
authorization matrix, takes that cast from `AuthzCast`, as `CriteriaOffSpec` does. A set-up takes
its accounts from one of the two, not both.

**1.9a A fixture takes the ids the database assigns; its unique values are its example's own.** A
contest, round, account or comment gets its id from its insert, as in the app: the fixture returns
what it inserted and the spec passes that id on (`ac.contest.getId`, `round.getId`), never contest
10 or round 1. What a fixture picks itself and a unique key holds, or a spec asserts on, comes from
`testkit.Unique`: an account's email (`Unique.email("admin")`, `admin-<n>@example.com`: one
account per email), a live series' name (`Unique.name`), a cast's emails (`AuthzCast(…, tag =
Unique.tag())`), a value the app looks up among every account (a wiki account, `Unique.wikiName("Shared Wiki")`,
`WikiTakenPanelSpec`), each made in the example, not once for the spec; and a file's Commons page
id (`images.page_id`, the file's key, from Wikimedia, not the database) from `Unique.pageIds(n)`
(`TestData.newFiles(n)`), or a file shared read-only by the spec's examples; and a monument row's id
(`monument.id`, the table's key, which `TestData.insertMonuments` upserts) in the lists' form from
`Unique.monuments(range)`, a block of the spec's own range of the last four digits, listed there
(`GroupedListSpec`, `RegionMenuSpec`). The shared builders do so:
`TestDb.newContests(n)` / `newContest()`,
`Fixtures.adminContest(contests = n)` (its admin, root and jurors at unique emails), `verifiedRoot`,
`TestData.createUser`, `createRoot`, `newFiles`, `TestDb.contestUser` / `createUsers` (`email<i>-<n>`),
and `RoundPhaseFixtures.phaseContest` (its emails, root, series and grants; its page ids are
`1000 × contest id + n`, from the id the database assigned). The compiler refuses the fixed-id
paths: the helpers that took a contest's id or a list of page ids are gone (`createContests(10, 20)`,
`Fixtures.adminContestAt`, `createFiles(1L to 8L)`, `phaseContest(plain = true)`), `TestData.insertContest`
takes no id, and an `AuthzCast` without a `tag` doesn't compile; `TestData.insertContests` refuses a
contest with an id when it runs. What review still checks, since no type tells it: a literal email or
other unique value written to the database (a fixture's own, not from `Unique`); a literal page id
written to the database (`Image(501L, …)` inserted, `insertImagesFor(1L)`); an id chosen as "no such
row", which stays below the database's first id, 1,000,000 (999, 999999), never the next one (`getId + 1`: another
example's, created beside it); a literal monument id written to the `monument` table; a direct DAO call with an
id (`ContestJuryJdbc.create(Some(10), …)`); a row inserted in `vote_aside` without an id, which took that
table's own AUTO_INCREMENT, an id other examples' votes have too (both tables counted from the first id), so the app's
move of such a vote aside (`REPLACE INTO vote_aside`) dropped the fixture's row, or the fixture's row made that move
a duplicate key: `TestData.insertAside` gives the row an id of `vote`'s, as the app's rows aside have (2026-12-23,
`RoundImageJdbcSpec`'s sync saw `SyncResult(0,1)`; since V132 the column has no counter, db practices §6.2: an insert
without an id is refused under `STRICT_TRANS_TABLES`, MariaDB's default `sql_mode`, which the tests' server keeps (the
app and the tests set none), and is written as id 0 with a warning without it); and the whole-table statements (`findAll()`, a count of
every row, a cleanup inside an example): scoped to the example's rows, or the spec cleans before each
example with its reason (§2.1a). A spec
that asserts a migration's behaviour on known ids (`FlywayUpgradeSpec`'s databases of its own,
`VoteGalleryIndexSpec`'s scratch database) keeps them, with the reason beside them. *Why:* examples running at once share one database: two
inserts of contest 10 or of `admin@example.com` are a duplicate key, and in rolled-back examples a
deadlock between InnoDB's locks on the key (the test-cost plan's parallel spike, 2026-12-20). `Unique`
is a counter per JVM: each test JVM has its own database (§8.5), whose rows stay to the fork's end
(the cleanup runs once per fork, §2.1a), so a value never comes back within the JVM.
- **Wiki account names per example:** a wiki account a spec writes (`users.wiki_account`, by a fixture, a form or
  SQL) and the files' authors that name it are the example's own, `Unique.wikiName("Board member")` (`Board member
  <n>`; a base written with `_`, `Board_member`, gives `Board_member_<n>`), never a literal. The app looks a wiki
  account up among every account: another account with it on the edit form (`User.otherAccountsWithWikiAccount`),
  a verified name's owner, sign-in by Wikimedia, an import by wiki account, and a root user's or a series admin's
  wiki account is a conflict of interest in every contest it reaches; two examples in flight that write one name see
  each other's account. A spec that needs both forms takes one value and writes the other with
  `.replace(' ', '_')`; its expectations are built from that value, never by the app's normalizer
  (`CoiMembers.normalize`). Left as literals: names that never reach the database (pure value specs, in-memory
  users rendered by a view spec, fakes' profiles of a pure spec), rolled-back examples (`AutoRollbackDb`), authors
  of files no account of the example names, and the screenshot server and benchmarks of `test/gatling` and
  `test/stress`, which run alone on a database of their own.

## 2. Isolation and the shared server

**2.1 Choose isolation by session.** Pure DAO specs with the session threaded:
`AutoRollbackDb { implicit session => }` (specs2, in a `testkit.RollbackDbSpec`) or `dbTest { session => }`
(`AutoRollbackMunitDb`). Anything that
goes through a service, `autoSession` or a Play app commits: `testkit.DbSpec` or `testkit.AppDbSpec`
(§1.4), whose examples run beside the rows of the examples before them, the tables emptied once per
fork (§2.1a). *Why:* `autoSession` opens its own connection and sees only committed data, so an outer
rollback transaction is invisible to it (`SecuredController.userFromRequest`, `GalleryService`,
`TestData.addRoundUsers`).

| Scenario | Approach |
|---|---|
| Pure DAO tests (session explicitly threaded) | extend `testkit.RollbackDbSpec`, `AutoRollbackDb { implicit session => }` (specs2); or `dbTest { session => }` (`AutoRollbackMunitDb`) |
| Service/controller tests (`autoSession` internally) | extend `testkit.DbSpec`: `BeforeAll` + `BeforeEach(SharedTestDb.beforeExample())`; the example's rows are its own (§2.1a) |
| Tests needing a running Play app | extend `testkit.AppDbSpec` (`PlayTestDb`), call `testDbApp { implicit app => }` |
| Tests through the Play app whose examples only read | extend `testkit.ReadOnlyFixtureSpec[F]`: the fixture built once (`buildFixture`), `readApp { app => }` (§2.1b) |
| Tests needing custom Play config | add `implicit val cfg: Map[String, String] = Map(...)` before `testDbApp` call — starts a fresh per-test app; for examples that share the config, `private val own = new OwnDbApp(cfg)`, `own { app => }`, stopped in `afterAll` (`own.stop()`; several: `OwnDbApp.stopAll`): one app per spec, its caches reset per call (§2.6) |
| Tests through the release's filters (CSP, allowed hosts, CSRF on) | `ProductionFilters.withSharedApp { app => }` (or `CsrfTestApp.withCsrfApp`): one JVM-wide app, its caches reset per call, never stopped by a spec (no `running`, no `TestServer`); an example that moves app-level state (the pre-S3 upgrade window), binds modules or serves the app uses `ProductionFilters.withApp` / `withAppWith`; one config shared by a spec's examples: `ProductionFilters.OwnApp`, stopped in `afterAll` |

**2.1a The cleanup, once per fork, and its guard.** The tables are emptied once per test JVM, at the
first use of its database (`SharedTestDb.init()`), not before each example: an example's committed
rows stay beside those of the examples before it, to the fork's end. It is isolated by the ids the
database assigns and the unique values of `testkit.Unique` (§1.9a): it reads and asserts on its own
rows (its contest, rounds, accounts, page ids), never on a whole table. A whole-table statement is scoped to the
example's rows where that keeps what it tests: a read by the example's contest, round, accounts or page ids in
the statement (a mapper's `findAllBy`, a `WHERE`), not every row read and filtered after (below); "exactly N
rows" as N of the example's; a `DELETE` or `UPDATE` with the example's scope; a "latest N" read
(`ContestChangeJdbc.recentBatches`, `SeriesAdminJdbc.recentBySeriesAdmins`) with a limit above every row the
fork holds, the example's found by its id, as other specs in flight may write after it; its order is checked
among the example's own rows (two of them, the newer first) and its limit by a small one (`recentBatches(1)` at
most one row). A negative ("none written") is scoped by every value the request carried, so that it still fails
when the code writes a row for the example. A scoped read is proved by mutation; in a rolled-back example no
other example's rows are beside it, so dropping the filter alone proves nothing there: the mutation adds a
foreign row (another contest's round, another page's vote, a row the mapper can't read), which the scoped read
must pass and the unscoped one fail. Before each example
`SharedTestDb.beforeExample()` resets only the id-keyed caches (`RoundImageCounts`,
`RegionCountCache`; the shared app's Wikimedia is keyed by example, §2.6) (`DbSpec`'s `before`, `AutoRollbackDb`,
`dbTest`, `testDbApp` and its variants, `OwnDbApp`'s and `ProductionFilters`' apps), and refuses to
go on beside a lock spec's stuck operation (`HeldRoundLock`).
- **A reader beside others never maps every row of a shared table.** A mapper reads some nullable columns as
  numbers (`ImageJdbc`'s width and height, `Round`'s contest, rates and distribution, `VoteJdbc`'s page and round,
  `Comment`'s round): another spec's legal row with one of them NULL fails a read of every row (a
  `ResultSetExtractorException`), whatever the filter after it. `SelectionSpec` failed so beside a vote without a
  page id (#620). The rows of this kind that specs outside the serial group commit, each the point of its example,
  are: a vote without a page id (`RoundListDbSpec`, `RoundImageReadParitySpec`); an `account_change` without a
  contest (`LogTablesSpec`'s accepted fields); jobs without a contest or a subject (`RemoveMemberSpec`'s queued
  account join and a distribution left `running`, `AddFromContestSpec`'s failed join of account 999999). The guard
  puts a spec whose code reaches a mapper's `findAll()` in the serial group (§2.7); a read of a whole table by SQL
  of the spec's own (`COUNT(*)`, a high-water `MAX(id)`) is the reviewers' to see: a bound or a mark that others'
  rows can't break may stay (`DuplicateAccountsDbSpec`'s plan bound, `RoundActionsParitySpec`'s last ids), and the
  criteria catalogue is read as its shipped rows first (`CriterionJdbc.all().take(n)`), and its negatives look for
  names of the example's own (`Unique`) in the whole catalogue (`CriteriaOffSpec`'s two, `RoundCriteriaSpec`'s
  `named`): the criterion mapper reads no nullable column as a number.
- **A text key compares by its column's collation,** not byte for byte: the tables' collations ignore accents and
  case, so `… in Bénin` and `… in Benin`, `Armenia` and `armenia`, are one key. An `INSERT IGNORE` or a
  find-or-insert by such a key (a category's title, `CategoryJdbc.findOrInsert`, `CategoryLinkJdbc.addCountries`)
  keeps the row of whichever example came first, in its spelling. A key an example writes is its own as a whole,
  not only in its spelling: a `Unique` part in it (a WLx contest's country categories by a year of the example's
  own, `Unique.year()`, as `PageImportSpec`, `ContestFilesPageSpec` and `ReviewPlacesJurorsFormDbSpec` do).
  `PageImportSpec` failed so on master beside the specs that write `… 2026 in Bénin` (#621).
- **Where the whole table is the point** (a DAO's `findAll()` under test on a fresh table, the DAOs' in
  one spec, `FindAllFreshTableSpec`, a root-wide
  view or job that takes every row, a key of the whole table such as a category's title or a
  monument's id, a check that nothing at all was written, a lock spec whose locks depend on where its
  entries fall in an index's pages, `VoteMovesLockSpec`, db §7.6), the spec mixes in
  `testkit.CleanTablesEachExample` with its reason (`cleanTablesReason`; for munit,
  `AutoRollbackMunitDb.cleanTablesReason`), and the cleanup runs before each of its examples and once
  more after its last (a step, also after a failure), so what it wrote that the whole table keys on (a
  root-wide job left running, a fixed title) doesn't reach the specs after it. Its examples run one at
  a time (the trait says `sequential`), and the spec is in the serial group (`testkit.SerialGroup`,
  §2.7; `SerialGroupSpec` fails it without the marker): its cleanup deletes the rows of any example
  beside it. So are the specs and fixtures that call `SharedTestDb.truncateAll()` themselves, and
  the build of a `ReadOnlyFixtureSpec` that is in the group for another reason (§2.1b).
- **The cleanup:** `SharedTestDb.truncateAll()` (and `SharedPlayApp.truncateAll()`, the same) empties
  only the tables that have rows. The tables come from the schema (`information_schema`, read once
  after the migrations), not a hand list, so a new migration's table is cleaned without a change
  here. One statement counts every table's rows, up to 1,001. A table with rows gets a `DELETE`
  under `SET STATEMENT foreign_key_checks = 0` (a `TRUNCATE` above 1,000 rows); an empty one gets
  nothing. The id-keyed caches are cleared. `SharedTestDb.keptTables` names the tables left as the
  migrations made them, each with its reason: Flyway's history, the shipped criteria (`criterion`
  loses only the rows a test added), and the one-row tables of V80 and V81.
- **The guard:** after a delete, the count runs again; every cleaned table must be empty and every
  kept table at its row count after the migrations, or the example fails with the tables and their
  counts: a write while it ran (a job's thread left running) shows there.
- **Ids:** after the migrations every table's `AUTO_INCREMENT` is set to 1,000,000
  (`SharedTestDb.FirstId`). Neither the cleanup's `DELETE` nor its `TRUNCATE` (which sets the
  counter back to where it was) resets it, so generated ids grow from there over a JVM's examples
  and never come back. They never meet the small ids specs choose (a missing round 999999),
  whatever ran before in the fork, and a spec that assumes ids from 1 fails every time, not in one
  order only (§2.5).
- **The rows a fork keeps:** they grow until the next cleanup (a `CleanTablesEachExample` spec's, or one
  inside an example): measured 2026-12-22 in one fork per chunk of the suite (5,858 examples in three
  forks), the data directory was 141–165 MB at each fork's end on the container's 1 GB tmpfs (§2.2), and
  the forks ran 7,609 `DELETE`s instead of master's 33,032. The profile of
  `-Dwlxjury.test.mariadb-args=…` (§8.6) writes each table's rows and bytes (`tables.tsv`) and the data
  directory's size (`data-dir.txt`) at the fork's end.

*Why:* a cleanup between examples deletes the rows of the examples running beside it, so examples
can't run at once while it does (the explicit-sessions plan's §7, `cleanup-per-fork`); and it cost
about 2–4 ms an example (the three chunks 558–564 s on one fork each, 567–588 s with the cleanup
before each example, alternately). The cleanup itself counts before it deletes because a
`TRUNCATE` re-creates the table's file, 0.7–1.5 ms even on an empty table; the 33 `TRUNCATE`s of
every call were 11 % of a one-fork run, and the hand list had missed `vote_orphan`, which the app
writes ([plan](../plans/2026-11-30-test-framework-evaluation.md) §12).

**2.1b A spec whose examples only read builds its fixture once.** `testkit.ReadOnlyFixtureSpec[F]`
calls the spec's `buildFixture(app)` once, before the first example (`beforeAll`), beside the rows of the
examples and specs before it, and the spec names the fixture's roots (`fixtureRows`: its contests, and the
accounts, rounds and files of none of them, root's account by id or email; `PhaseContest.rows`), from which
`testkit.FixtureRows` finds the rest in the database: the contests' rounds, members, files (by the contest and its
category), series, categories, monuments, votes, sources and criteria. A spec of the base that is in the serial
group for another reason (a capture of every thread's lines, ScalikeJDBC's listener: `GraphQLApiReadSpec`,
`GraphQLRoundsReadSpec`, `RoundFrameReadSpec`, `RoundSourcePreviewReadSpec`) cleans the tables before each build, as
all did before (the maintainer's `write-check-scope`, 2026-12-26, #639); the examples read `fixture` and run on the shared app as it left it
(`readApp { app => … }`, or `readAppFaking(fakes)` for §2.6's fakes), each with the caches a cleanup resets reset
(`SharedTestDb.resetCaches`: the id-keyed caches and the app's Wikimedia). `testDbApp` and its
variants are a writing spec's, so there they refuse, and so does every cleanup inside an example
(`SharedTestDb.truncateAll`, `SharedPlayApp.truncateAll`: `SharedTestDb.refusingCleanups`). A failed build is every example's
error, with the build's own exception. A spec that mixes reads and writes splits in two:
`<Name>ReadSpec` with the examples that only read on the common fixture, the rest in `<Name>Spec`
(an `AppDbSpec`).
- **Scoped beside other specs** (the maintainer's `write-check-scope`, 2026-12-26): when the JVM runs more than one
  spec at a time and the spec is not in the serial group, the check below reads only the fixture's rows
  (`FixtureRows.sums`: each table's count and MD5 sum of the rows its keys reach, `FixtureRows.Predicates`; a table of
  the schema in neither `Predicates` nor `Unscoped` fails the read) and their definitions, and no other connection's
  transactions; a build again first deletes the old fixture's rows by its keys now and at its baseline
  (`FixtureRows.remove`, checked empty after). One spec at a time or in the group, it is the whole server's, below,
  and the build fails if it made a row its roots don't reach (`FixtureRows.requireComplete`: rows at or above each
  table's next id before the build that are not the fixture's; in a table without generated ids, the rows added less
  the fixture's, a net count, so a row of an earlier spec's its keys already reached can hide one they miss). One spec
  at a time is CI's default run (`sbt test` and coverage, one spec in flight) and a recycled run; a dispatched CI run
  with `specs_in_flight` above 1 gets the scoped check. What the scoped check misses, `WriteCheckScopeSpec`'s table: a
  write to another contest's rows, to a row of no fixture's key (an account of no contest, a file of none, a category,
  a job or a change log row of another contest, a criterion or a series that no fixture's round uses and no fixture's
  account made), to the unscoped tables (`legacy_password_retirement`, `session_upgrade_window`), and a transaction
  left open; CI's default run sees each. So an example reads only its fixture's rows (never root's list of every
  contest, a count over a whole table: the reviewers check it, as only a mapper's `findAll()` is the guard's, §2.7),
  and a fixture's roots name every contest it makes and every account of none (CI's completeness check fails the build
  otherwise).
- **The write check** (`testkit.WriteCheck`, before and after every example, on a connection of
  its own as root, `testkit.DbWrites`): the database's state against its baseline after the
  build. The state is every table's checksum (`CHECKSUM TABLE`; for `job` and `round_image`, whose
  generated column made it come out different for the same rows now and then, a query's count and
  sum of each row's MD5 over their other columns: no order, and no two rows changed alike cancel,
  as in an XOR of CRC32s) and every table's definition (its `SHOW CREATE TABLE` without
  `AUTO_INCREMENT`: columns, generated expressions, collations, indexes, foreign keys, checks; the
  tables listed when read, so one created or dropped counts). A row inserted, updated or deleted,
  a `TRUNCATE` and an `ALTER` fail the example: "the database was written in this example (tables
  changed: api_token; Handler_update +1, …)". So does a transaction of another
  connection left open with rows written (`INNODB_TRX`, which needs root; it is a cache, filled
  again at most every 100 ms, so the baseline waits for a fresh read and an example's check may
  miss one opened in the last 100 ms; its commit is then seen at the next check). InnoDB's own
  transactions (connection 0) don't count: the one that writes is the statistics thread's save of
  a table's persistent statistics, in the `mysql` schema, never the database's tables, after a
  table's rows changed by a tenth (each build); a CI runner short of CPU held one open for a
  second, which failed two read-only specs (`DbWrites.InnoDbOwnConnection`). A residual, not
  seen on CI: such a save also moves the redo log, so a baseline (`WriteCheck.reset`, which wants
  the counters still) taken while one runs right after the build may refuse it, failing the
  spec's examples. The fix, if it shows: wait out connection 0's work before the baseline, or set
  `innodb_stats_auto_recalc=OFF` on the test server (`SharedTestDb.forTests`). The latter's cost:
  the specs' queries would be planned on stale statistics (those of a table's first open or its
  last `ANALYZE`); `QueryPlanSpec` has its own server (`PlanDb`) and keeps them. The fixture is
  then built again, so the next example starts from it; a change between two examples (a thread
  left running) fails the next one, before it runs. A write rolled back changes nothing and passes.
  A rebuild restores rows, not a schema: after an example changed a definition or created or
  dropped a table, the spec's remaining examples are errors naming the change and the example.
- **The counters only gate it.** MariaDB's global counters (`Handler_write`, `Handler_update`,
  `Handler_delete`; `Com_commit`, `Com_rollback` and the XA ones; `Com_truncate`, `Com_alter_table`
  and the other DDL; InnoDB's redo log, `Innodb_lsn_current`) are read at each check. No committed
  row and no definition changes without the redo log moving: the change itself writes it, and so
  does the end of the transaction that made it, an implicit end too (`SET autocommit=1`, which no
  `Com_commit` counts). So with none moved the state isn't read (about 1 ms a check), and with no
  DDL its definitions aren't (a checksum read about 5 ms; the baseline with its definitions, a
  `SHOW CREATE TABLE` a table, 14–40 ms a build). Moved, they decide nothing: a read moves the
  handler counters too (a window function, `ROW_NUMBER() OVER`, counts about one `Handler_update`
  a row: the large view's `RoundImageQuery.imageRank`), InnoDB's background work (purge, statistics)
  the redo log, about once a spec in the converted ones, and a `TRUNCATE` or DDL moves no handler
  counter. In the message they are detail.
- **Why the whole server:** a fork's specs run one at a time on its own container, and the tests'
  config starts no timer that writes (jobs inline, `roundCounts.mode = manual`, the legacy password
  retirement off), so what the check sees is the running spec's: the app's pool, the shared pool
  and the test's own code alike, with the app unchanged. A SELECT-only account for the app (the
  GET audit's `GetReadOnlySpec` design) would need the shared pool, which the fixtures and the app
  share, swapped per spec (100 ms a registration, §2.4) and would turn a write into a 500 or into
  nothing where the app swallows the error, instead of a failure naming it. The check's own reads
  move no counter (`WriteCheckSpec`).
- **What writes:** page GETs write nothing (the contest switch and `last_seen` are the cookie); a
  Bearer request touches `api_token.last_used_at`, an OAuth sign-in its `user_identity`, and the
  image proxy's 404 path stores Commons' answer ([GET audit](../plans/2026-12-16-get-writes-audit.md)).
  A refused POST that writes nothing is a read here.
- **Pages loaded once:** where a spec's examples load the same pages (the same address, session
  and headers), its fixture keeps a `testkit.PageLoads` and they GET through it: the first load
  routes the request and keeps its whole answer, and the same GET again, in that example or
  another, gets that answer. The key is the address, the session and the headers only, so it
  refuses what it can't tell apart (`PageLoadsSpec`): a flash or cookies (Play's `withFlash` and
  `withCookies` set the request's attributes), a second app, and a load under `readAppFaking`
  (load those with `route`). A kept page carries its first load's CSRF token, harmless as no kept
  page is posted from. The write check keeps the answers true; a fixture built again starts with
  none. A spec whose examples each load other pages gains nothing from it. Example:
  `RoundMenuParitySpec`, whose examples load the tabs of the same 14 rounds for the same ten
  accounts: 2,439 page loads before, 1,023 after.

*Why:* the cleanup costs about 5 ms since §2.1a, but a spec's fixture costs 20–230 ms an example;
built once, the examples that share it skip it. Sized by a one-fork run (test-levels
[plan](../plans/2026-12-15-test-levels.md), `fixture-once-per-spec`): about 12 s of a 710 s run over
all such specs; the ten converted first went from 36.3 s to 33.5 s in one fork.

The DAOs are available in specs as `contestDao`, `imageDao`, `roundDao`, `selectionDao`
(`VoteJdbc`) and `userDao` (`TestDb`). The set-up registers no ORM association: a spec's finders run the
statements production runs (db §3.6).

**2.2 One MariaDB per JVM, on tmpfs** (so one per fork, §8.5). `SharedTestDb.forTests`: MariaDB 10.6 (`SharedTestDb.Image`;
10.11 by `-Dwlxjury.test.mariadb-image=mariadb:10.11.14`, which moves the Gatling fixture to that
version too), data directory on tmpfs (`size=1g`, so a runaway spec fails with "table is full"),
64M buffer pool, 16M redo log, flushing off, 1M `max_allowed_packet`, 2000 open tables, and
glibc's malloc at two arenas (`MALLOC_ARENA_MAX=2`). The
same setup serves the migration specs' scratch databases (on this server) and
`SchemaBaselineSpec`'s container; not the Gatling fixture's, which stays production-like. The
data lives in the Docker VM's memory: about 0.25–0.4 GB a container, its tmpfs included
([plan](../plans/2026-11-30-test-framework-evaluation.md) §12, "Memory of the forks and their
containers"). *Why:* `TRUNCATE` re-creates table files:
0.5–1 s per `truncateAll` on disk, 30–40 ms on tmpfs (before §2.1a's cleanup); the suite went from 21:25 to 6:57
(`2d5d0ef4`). It is fast, not durable: never a benchmark (performance §4.6).

**2.2a The tests connect to the container's own address on Linux.** `db.TestDbAddress` picks the
JDBC URL of every container the tests start (the shared test database, and through it the
migration specs' scratch databases and every app on it; the Gatling fixture, so the fixture
server and the browser tests; `QueryPlanSpec`'s and `SchemaBaselineSpec`'s): on Linux with Docker
on a local Unix socket, the container's address on Docker's network and port 3306, once a probe
has connected there and found that container's server (its `@@hostname`); else Testcontainers'
`localhost:<mapped port>`. Each fork prints which, once: `[test-db] the test database at the
container's own address (172.17.0.3:3306; probed)` or `… at the mapped port (localhost:32768; <why>)`
(CI's `sbt test` job lists the lines in its step "Test database address" and its summary). `-Dwlxjury.test.db-direct` on sbt's command line (forwarded to the
forks and to Gatling's JVM): `auto`, the default, as above; `false` the mapped port always; `true`
the direct address or a failed start that says why, to check that a host takes it. Docker Desktop
(macOS, Windows, Linux), rootless Docker, Podman and a remote `DOCKER_HOST` or Testcontainers Cloud
keep their containers out of the host's reach: no probe (not Linux, not a Unix socket) or a failed
one (it waits 2 s for a connection), and the mapped port. `TestDbAddressSpec` checks the choice with the probe faked.
*Why:* through the mapped port every statement goes through Docker's userland proxy
(`docker-proxy`): the direct address saved about 25 s of a 3-fork full run (8 %) and the proxy's
90–130 CPU s ([plan](../plans/2026-11-30-test-framework-evaluation.md) §12, "Run levers
(2026-12-17)", (a)).

**2.3 Lock timeouts fail fast.** The test server runs `--innodb-lock-wait-timeout=10` (row
locks, MariaDB's default 50 s) and `--lock-wait-timeout=60` (metadata locks, default a day). *Why:* a leaked lock or an open transaction now fails the spec with an error naming
it instead of hanging the suite (one `CoiRoundSpec` statement once waited 26 minutes; CI plan,
"Test coverage"). A spec that tests a timeout sets its own session value and resets it in
`finally` (`CriteriaRateSpec`).

**2.4 Pool lifecycle.** The tests run on HikariCP, as production. Without a Play app,
ScalikeJDBC's default pool is `SharedTestDb`'s `HikariTestPool` (`db.scalikejdbc`): Play's
HikariCP settings (autoCommit, 30 s connection timeout, idle timeout and max lifetime), READ
COMMITTED as production's `transactionIsolation` (`CriteriaRateSpec`), 2 idle and at most specs2's threads for the
specs in flight in the JVM (2N, at least 4, §8.5) plus 4, never below 8 (`SharedTestDb.poolSize`, `SharedPoolSizeSpec`:
8 one spec at a time, the default, and at 2; 12 at 4),
where production keeps 10 and 30. HikariCP sets that level on a new connection only if it differs from
the default it read from the pool's first connection, in production as here, so a global level
changed during a pool's life is not picked up; only `WritePathStress` changes it, and it builds
new pools afterwards (and checks each path's level). The Gatling fixture (`gatling.pool=small`),
its external target and `WritePathStress` use the same class (`WritePathStress` takes only
`maxSize` from its `ConnectionPoolSettings`). Production's app makes its own HikariCP pool
ScalikeJDBC's default at its start (`PlayDBApiAdapterModule`; `ConnectionPoolConfigSpec`), and
`running(app)` or `app.stop()` closes it. The test apps on the shared container (`SharedPlayApp`,
`PlayTestDb`'s per-test apps, `ProductionFilters`') are built by `db.scalikejdbc.SharedDbApp.builder()`,
which puts in that module's place one that loads the same `scalikejdbc.global.*` settings and
registers no pool: `SharedTestDb`'s pool stays the default through their start and stop, and the
app's own Play pool serves only what injects `DBApi` (the readiness check, the job scheduler's
lifecycle). A spec that builds its own app on the shared container starts from
`SharedDbApp.builder()` too. A spec whose app keeps the module (on another database, or testing
production's module list: `MigrationOrderSpec`, `SchemaBaselineSpec`) or that registers a pool of
its own calls `SharedTestDb.reregisterDefault()` in a `finally`; it registers the shared pool again
only when that is no longer the default or was closed, so the call costs nothing after an app of
`SharedDbApp`. Every spec on the shared container, the shared app's included, so runs on that
pool (8 connections one spec at a time). A spec with more database users at once registers a larger pool of its own
for the example and calls `reregisterDefault()` after it, as `RoundCountsLockSpec` does (22 threads,
24 connections); threads that only queue for a connection, holding no lock another one waits on
(`VotePauseLockSpec`'s 12 votes beside a job), need none. Registering closes a replaced `HikariTestPool`; a replaced Play pool (a plain
`DataSourceConnectionPool`) is not closed that way, Play closes it when the app stops. *Why:*
otherwise every later spec in the JVM fails on a closed pool; ScalikeJDBC's `ConnectionPool.add`
sleeps a fixed 100 ms on every registration ("rarely NPE occurs", scalikejdbc-core 4.3.5), and a
registration at each app's start and again after its stop slept 50.6 s of a one-fork run
([plan](../plans/2026-11-30-test-framework-evaluation.md) §12); and a spec on another pool than
production's tests a pool that never runs. *Why specs2's threads plus 4:* the parallel spike measured a peak of
up to the examples in flight plus 4 (an example's code holding a second connection on purpose, as the lock specs
do, or by mistake), and a pool of only the examples in flight starved twice (the plan's §12, "The pool"; decided
2026-12-22, `pool-rule`, as the specs in flight plus 4). The examples in flight are at most specs2's threads less the
specs running (§2.7a), up to 2N - 1 at a fork's tail: at N = 5 the specs in flight plus 4 gave one spec's 9
examples a pool of 9, each holding a connection and asking for a second (§2.4a), the stall §2.7a describes;
production's pool is untouched. That second connection was ScalikeJDBC's first read of a mapper's column names,
which `SharedTestDb` now does once per fork before any example (`db.scalikejdbc.MapperColumns`, §2.4a), so an
example holds one connection of the shared pool; the margin of 4 stays (the maintainer's rule) for the second
connections the guard doesn't see (a spec's own `DB.localTx`, which isn't marked, beside another session; threads an
example starts) and, once an app's examples run at once, Play's dispatcher threads, which borrow outside specs2's
count.

*An app's examples at once* (package 3, the explicit-sessions plan's `parallel-specs`): their connections are held by
specs2's threads (the example's fixtures and reads, and the front of each request, which Play runs on the calling
thread: the filters, `SessionLifetimeFilter`'s read, `Secured`'s session read), Play's default dispatcher (actions
without an execution context of their own), the blocking dispatcher (`withAuthOn`), the vote dispatcher, and a spec's
own (`AllJurorsListSpec`'s stream on Scala's global context); each holds one at a time, and none waits for a second
(at each peak of the measured runs every holder was running a statement or its code, none parked on another thread's
work). An example's requests take one connection each while the example waits, so the examples at once times the
requests each sends before it reads their answers (up to 4 seen, one example at a time) can pass the pool: the
excess queue for milliseconds (at most 37 ms measured; HikariCP opens connections on demand too, which the same
count includes), as production's requests queue for its 30, but no stall is reachable while no holder waits for
another connection: the nesting guard keeps it so on a thread (§2.4a), `ScopedAppDbSpec` between an example and its
requests (§2.4a), and the app's one read per action between a request's threads (db §5.1). So the rule is unchanged,
specs2's threads plus 4 (proposed so in package 3, for the maintainer to decide); `-Dwlxjury.test.pool-size=N` (off by default, §8.6) sets another size to
measure one (a pool of 40 at 6 specs in flight ran as the rule's 16).

**2.4a The pool refuses a second connection** (enforced; the explicit-sessions plan's `nesting-guard`). While a
session of the runner is open (`PoolTxRunner`'s `write`, `localTx`, `read` and `autoCommit`, its quiet ones), its
thread is marked (`db.scalikejdbc.OpenSessions`), and so is an example's own transaction (the body of
`AutoRollbackDb { implicit session => }`, `dbTest`). The specs' pools (`HikariTestPool(…, refuseNested = true)`: `SharedTestDb`'s and
the ones a spec registers for its examples) refuse a borrow from a marked thread with `NestedBorrows.Refused`: an auto
session's statement (an ORM finder's default, an explicit `AutoSession`), another runner session or a `DB.readOnly`
inside one is a second connection, where a request would hold two of the pool's (db §5.1, §5.2), and the test fails
instead of passing on the pool's spare connections. The Gatling setups' and `WritePathStress`'s pools don't refuse:
they measure what production does (performance §1). A refusal is recorded too (the first 100 of a scope, the rest
counted): an example that caught it (an error page, a job's error, a `Try`) fails at its end (`testkit.ExampleScope`:
the bases' `around`, the apps' scopes and `dbTest`, as the live Wikimedia's refusals, §5.3). The fix is to pass the
caller's session on (or read before the transaction, or after it ends). A hook that stands for a concurrent request
inside a step or a read (a vote, a Stop, a committed read) runs on a thread of its own, `testkit.AnotherRequest(…)`, as
production's request would; it fails after 90 s instead of hanging when it waits on something its caller holds. The
guard lets no borrow through. ScalikeJDBC reads a mapper's column names (`SQLSyntaxSupport.columns`, for a mapper
without `columnNames`) on a connection of its own at its first use, and keeps them for the JVM: it was the one borrow
allowed until 2026-12-23. Now `SharedTestDb` reads every mapper's once per fork before any example
(`db.scalikejdbc.MapperColumns.load`, one after another, outside any session), and again in `reregisterDefault`, since
`PlayDBApiAdapter` empties ScalikeJDBC's cache at its app's stop (with the cache full, nothing is read); the app does
the same at its start (db §5.6a), and so does `QueryPlanSpec`'s own database after its migrations (`plans.PlanDb.start`,
§4.5: #563 left it out, and every run was refused until it was added; only master's CI showed it). So a mapper
missing from `MapperColumns.Mappers` fails the first example that meets it inside a session, and `MapperColumnsSpec` fails on any mapper of the app not in the list (found in the
compiled classes with `testkit.ClassRefs`). `NestingGuardSpec` proves the refusal with a mapper of its own on a table
no mapper maps (`job`), whose cached columns alone it clears. Production's pool (Play's) doesn't check; the mark costs it a
thread-local counter per session. Not caught: work handed to another thread inside a session (the mark is the
thread's); a refusal on a background thread after its example's scope ended (logged; it fails the scopes open at that
moment, if any, §5.3's record by scope); a spec's own `DB.localTx` (not marked); and the deliberate second connections
of the lock-wait specs (`LockWaits`, `testkit.DbWrites`: root connections from `DriverManager`, not the pool). A spec
that provokes a refusal on purpose takes it on its own thread in `NestedBorrows.expecting { … }` (`NestingGuardSpec`),
a scope whose refusals neither its example's scope nor another example's sees; one provoked on another thread can't be
taken so.

**A request's thread is not the example's.** An app spec's request runs on the app's dispatchers, whose threads the
mark doesn't reach: an example that calls the app while its own thread holds a connection (inside its `DB.localTx`, a
`DB.readOnly`, an `AutoRollbackDb`) holds one connection and its request takes a second, and a request that needs a row
the example's open transaction locks waits for the example, which waits for it, until the lock wait times out. With an
app's examples at once that is two connections an example, more than the pool's margin covers (§2.4), and the guard
can't see it. So `testkit.ScopedAppDbSpec` refuses it: the specs' pools count the connections each thread holds
(`HikariTestPool.heldOnThread`, a borrowed connection until it is closed), and the base's `call`, which Play's `route`
goes through, fails with "an example of a ScopedAppDbSpec calls the app while its thread holds a connection" when the
example's thread holds one (`testkit.HeldConnectionCallSpec`), naming how many it holds and, with
`-Dwlxjury.test.pool-peak=true`, where each was borrowed. The fix is to commit first, then call the app. The check runs
at the call, when the request is sent, not while the example waits for the answer (`status(...)`): a connection borrowed
on the example's thread after the call is the nesting guard's to see. A helper object's request is checked as the
spec's own: its method takes the spec's `route` as an implicit `testkit.AppRequests`, which `AppDbSpecBase` gives, and
sends with `AppRequests.route` (`VoteRatingGuardFixture`, `NavbarMenusPages`; a helper trait's self-type reaches the
spec's `route` itself). A request through Play's `Helpers` (`Helpers.route`, `Helpers.call`, written so or imported)
passes by every spec's `call`, so it is a compile error in the tests (enforced: the wart `warts.NoHelpersRequest`, with
`NoHelpersRequestSpec`); a deliberate one, a spec with an app and a database of its own or a benchmark beside no spec,
suppresses it with `@SuppressWarnings(Array("warts.NoHelpersRequest"))` and its reason. An action the example applies
to a request itself goes through the same check: `call(action, request)` where the request may change (Play's `call`
adds `Content-Length` and the body's `Content-Type`, and sends the body to the action's parser), otherwise the base's
`runChecked(action)(request)` for `action(request).run()` (no body, or `runChecked(action)(request, Some(body))`) and
`applyChecked(action)(request)` for `action(request)` (the body as it is, not parsed), which apply it exactly as
before, after the check. An action applied directly (`controller.status(id).apply(request).run()`, `action(request)`)
in a class or object on `ScopedAppDbSpec`, or in a trait whose self-type is or extends it, is a compile error
(enforced: the wart `warts.NoDirectActionCall`, with `NoDirectActionCallSpec`). Left alone: `Action.apply()`; specs
on other bases, the view specs and `AppDbSpec`, also one nested in a checked spec. Not checked: a helper trait whose
self-type is only `AppDbSpecBase` (`RoundEditRequests`, `ApiRequests`, `LoginControllers`) or that has none
(`AccountTestSupport`), since it is mixed into specs of both bases and `runChecked` is the converted base's (none of
them applies an action directly; their requests go through the spec's `route`); a helper object outside the spec;
and an action passed on as a function, an alias (`val f: RequestHeader => Accumulator[ByteString, Result] = action`)
or `requests.map(action)`. The check runs only on the converted base: the serial lock specs hold a lock while a request waits for it on purpose (`AnotherRequest`, §2.7).

**2.5 Order independence.** A spec seeds what it reads and never relies on ids from 1 (generated
ids start at 1,000,000, §2.1a) or on rows another spec left or didn't: the rows of the examples before it stay (§2.1a), so it reads its own. A
spec's raw `INSERT INTO vote` adds its `round_image` row too, or calls `RoundImageJdbc.sync`
([db](../db/practices.md) §3.7).

**2.6 Commons answers on the shared app, by key** (enforced). The shared app binds `CommonsSource`,
`MonumentListSource` and `DistributeImages`' category files (`categoryFileIds`) to keyed classes
(`testkit.SharedWikimedia`): each call goes to the fakes of the example that owns its key (a file's page id or
title, a category, a template, a list page, a name probed; `testkit.FakesRegistry`), and a key no example owns is
refused (`testkit.LiveWikimedia`, §5.3): the call fails with "live Wikimedia reached without a fake:
<source>.<call>: set SharedWikimedia fakes or Fakes.offline (testing §5.3)". Only under a live flag of
§5.3 do the keys no example owns go to the app's own live, anonymous source. A spec sets its fakes with
`testDbAppFaking(SharedWikimedia.Fakes.commons(fake)) { implicit app => }`, adding
`.withMonumentLists(lists)` and `.withCategoryFiles(Map(category -> ids))` as needed (a source left out
refuses, also for its keys), and `.withFailedCategories(names*)` for a category read that fails as when Commons
doesn't answer (it throws `CategoryReadFailed`, no refusal); `Fakes.offline` is `services.NoLiveWikimedia`'s
empty Wikimedia.
- **What an example owns** (`Fakes.keys`): what its fakes know (a `FakeCommonsSource`'s files, by page id and
  title, their categories, its renamed titles, categories, templates and names probed; a
  `FakeMonumentListSource`'s templates and list pages; the categories of `withCategoryFiles` and their files, and
  those of `withFailedCategories`),
  and what it names besides with `.owning(names*)` and `.owningPages(ids)`: what it asks that its fakes answer by
  their default (a missing file's title, a stored file Commons no longer has, a category whose files are all the
  fake's, a source `Fakes.offline` answers empty). Names are compared with underscores as spaces, the spaces
  collapsed and trimmed (not all of Commons' rule: a title's first letter and `Image:` are not folded). Each is the example's own (`testkit.Unique`: a name with `Unique.name` or the example's page id in it,
  page ids from `Unique.pageIds`), never a literal another spec uses: a key another running example holds is
  refused at the registration, naming it, so that two examples never answer each other. Made in the example, not
  once for the spec (a spec's `private val` is shared by its examples, which may run at once, §2.7a): a file's title
  with its page id in it (`File:Upload <page id>.jpg`), a category or a name probed from `Unique` in the example's
  fixture (`CommonsCategorySourceSpec`'s `Files`, `ImportIdentityWarningSpec`'s `Sources`; the explicit-sessions
  plan's `parallel-specs`, `fixed-keys`).
- **Dispatch:** a call whose keys are one example's goes to its fake as it came (an example's own request or job:
  its keys are its own); one whose keys are several examples' (the file checks' batch, `CommonsFileCheck`, which
  gathers the checks of every request within its window) is split between their fakes and the answers put
  together; one with a key no example owns is refused before any fake is asked. A call without a key:
  `maxIdsPerRequest` is the smallest of the Commons fakes registered at the time (the anonymous 50 with none), so
  that a batch never exceeds its owner's fake's limit; an empty batch is answered empty, unasked. So a spec whose
  fake sets a `maxIdsPerRequest` other than the default and asserts how many requests it got stays in the serial
  group (§2.7): another example's fake running beside it could lower the limit. A key whose example set no Commons
  fake is refused as one no example owns.
- **When they hold:** `testDbAppFaking` registers them after `SharedTestDb.beforeExample` for its body,
  and they end with it, also on a failure (`SharedWikimedia.faking`): nothing outlives its example, and nothing
  else ends them, neither a cleanup (a truncate inside the body keeps them) nor another example's start or end, so
  examples that run at once in one JVM (`-Dwlxjury.test.specs-in-flight`, §8.5) each keep their own. A spec that
  uses `SharedPlayApp.app` without these (`ReadinessDatabaseSpec`) owns no key, and its calls are refused.
- **What the app keeps of their answers** (the category files that the cut picker and "Count new files" cache,
  `RoundDistributionHandler`; the file checks' answers and the checks still waiting for their batch,
  `CommonsFileCheck`) is keyed the same way: forgotten for the example's keys as its fakes start and end
  (`FakesRegistry.forgettingWith`: the shared app's and `ProductionFilters`' shared app's), held until then, and
  for the keys no running example owns at those moments and before each example (`SharedTestDb.beforeExample`,
  `FakesRegistry.forgetUnowned`), never for the keys of the examples beside it. So one example's answers never
  reach the next, also when a spec's examples reuse a key one after another, and an answer kept from a refusal (a
  file check's "unknown") never answers a later example's key it doesn't own: that one is refused again. `OwnDbApp` and `ProductionFilters`' `OwnApp`, one spec's at a time, forget all of theirs before
  each example, also an answer of an example of the same spec beside it (`CriteriaOffSpec`'s and
  `GalleryRegionsSpec`'s, whose examples run at once, read none of them), which then reads it again.
- **A caught refusal fails the example:** every refusal is recorded, and an example scope
  (`LiveWikimedia.checked`: `testDbApp`, `testDbAppFaking`, `testDbAppWith`, an `OwnDbApp`'s call,
  `ReadOnlyFixtureSpec`'s `readApp`, `ProductionFilters`' apps, and each example of `DbSpec` and
  `RollbackDbSpec`) fails an example that returned after one ("N calls refused and caught: …"), so that
  a refusal the app turned into an error page or a job's error isn't hidden. A spec with an app of its
  own outside these (its own `GuiceApplicationBuilder`) or on `AppSpec` without them has no such check
  (§5.3's "Not covered"). A scope sees only the refusals recorded while it is open, on its own thread
  or on one outside any scope (§5.3's record by scope); nothing clears them, and a truncate inside the
  body keeps them.
- **The apps of their own** (a per-test app, an `OwnDbApp`, `ProductionFilters`' apps) bind the same keyed
  sources under their overrides (`SharedWikimedia.under`): a source a spec overrides is its fake, the rest answer
  by key. A spec that binds something else keeps `testDbAppWith(bind[CommonsSource].toInstance(fake), …)` and its
  own app; one that needs another config key for several examples shares one app among them
  (`db.scalikejdbc.OwnDbApp`, stopped in `afterAll`) and takes its fakes with `SharedWikimedia.faking(fakes) { … }`
  in the body; `ProductionFilters`' shared app takes them with `withSharedAppFaking(fakes)`. These specs are
  serial (§2.7) for their app, but for an app on `SharedDbApp` that §2.7's `Beside` lists; the keys are the same.
- **Any fake:** `Fakes.commons` takes any `CommonsSource`: a spec's subclass of `FakeCommonsSource`
  with state of its own (`FlakyCommons`' `down`, `RoundUploadDatesSpec`'s answers) works as it did on
  an app of its own, owning what its base class knows. A spec's `DistributeImages` that overrides only
  `categoryFileIds` is a `.withCategoryFiles(Map(category -> ids))`.

`testkit.SharedWikimediaSpec` checks the binding, the answers through the app's services, the fakes kept through
a truncate and gone with their example, the kept answers forgotten by key, the refusals (each source, the apps of
their own, the bots at once and once, the thumbnail downloads, a caught refusal, also after a truncate, one on a
thread outside any scope) and the live sources when a flag is set (through `unownedWhen`, without setting one); a
flagged run skips it. `testkit.FakesRegistrySpec` holds the keys' rules on a registry of each example's own:
two examples on threads of their own each answered by their fakes, a key of no example refused, one example's end
leaving the other's, an owned key's default answer, a key another example holds refused at the registration, a
batch of two examples' keys split, the batch size, the category files and the forgetting.
*Why:* an app built only to swap Commons cost about 0.2 s, and the suite built 235 of them
([plan](../plans/2026-11-30-test-framework-evaluation.md) §12, "For `swappable-commons-source`").
On the shared app the examples cost what a `testDbApp` example does. Keyed, not one set of fakes for the JVM:
with specs in flight, one example's fakes answered another's requests and one example's cleanup wiped another's
fakes (the explicit-sessions plan's `parallel-specs`, about 150 failures at 4 in flight).

**2.6a Log lines and statements, by example** (enforced; the explicit-sessions plan's `parallel-specs`, §7's
`testkit.LogCapture`). A spec that reads what a block logs takes it with `testkit.LogCapture`, which keeps each
capture's lines by whose they are, so that the specs in flight in one JVM (`-Dwlxjury.test.specs-in-flight`, §8.5)
neither read each other's lines nor undo each other's levels:
- **By the example's ids:** `LogCapture.ids(contests = …, rounds = …, accounts = …, tokens = …)` keeps the lines that
  name one of the example's own ids, from any thread (the app's dispatchers, a job's), and every line of the block's
  own thread. Database-assigned ids are the example's own, and log lines identify accounts by id (secure-coding §13). A
  line names an id in a `key=value` field of the log line format (operations practices §1.1), by the key's kind
  (`testkit.LogIds`): a key ending in `contestId` (`contestId`, `currentContestId`, `targetContestId`,
  `sourceContestId`) or `contest` names contests; one ending in `roundId` or `round`, rounds; one ending in `accountId`
  (`byAccountId`, `keptAccountId`, `joinedAccountId`), or `userId`, `jurorId`, `targetId`, `rootId`, `by`, `startedBy`,
  `account`, accounts; one ending in `tokenId`, tokens (an API token's id and an account token's alike, two tables'
  ids: a capture by tokens takes the logger whose tokens they are, `services.ApiTokenService` or
  `services.AccountTokenService`). A value is an id or ids separated by commas, the whole value: `contestId=123` is not
  contest 12, and an id of one kind never matches another kind's field (contest 12 is not `roundId=12`). A number
  elsewhere names nothing: a path's `/round/12`, a count, a page id, a job's id, `from=`/`to=` (accounts in some lines,
  series in others).
- **A line that names none of the ids, on another thread, is dropped.** So a scoped capture's assertion that a line is
  not logged (a denial, a refusal, `must beEmpty`) holds for a line that would name the example's ids, and its exact
  counts (`=== Seq(…)`, `haveSize(n)`) are of lines that name them. Each such assertion is about a line that always
  carries one of them (a denial's `accountId=`, a round's `roundId=`), shown by mutation when it is converted (the line
  logged with the example's id fails the example; the plan's `parallel-specs` row). An assertion about a line that may
  carry none (a signed-out request's, an unknown token's `api_token_refused`), or about
  every line naming a value any spec may log ("no line names `@`") is made on `LogCapture.everyThread`, in the serial
  group (§2.7): an id filter would let it pass without reading the line. One about every line naming a value of the
  example's own ("no line names its email or its token") is made on `LogCapture.byValues`, beside the others (below).
- **By thread:** `LogCapture.onThread` keeps the block's own thread's lines alone: for work that stays on it (a
  service's or a DAO's call, a job run inline; not a request to an app, whose actions run on its dispatchers).
- **By values:** `LogCapture.byValues` takes every thread's lines and gives them only by the values they name
  (`lines.naming(values: _*)`, each line led by its level, with its exception's text): for a check that no line of
  any thread names a value of the example's own, a `Unique` email or name, a password or a token name made with
  `Unique.tag()`, a token or a reference the example was given, in each form the code could write it (a wiki account
  with spaces, underscores and a form's or a URL's encoding; a hash by its first 29 characters, so a cut-off one
  counts; an address by a mail domain of the example's own, `@example<tag>.org`, so a masked one counts). A value
  is 8 characters at least (`naming` refuses a shorter one). Another spec's line can't contain it, so the check holds beside the specs in
  flight, and the guard (§2.7) doesn't count it (the maintainer's `absent-lines`, 2026-12-25). A check that a line
  is there names the example's ids instead (`LogCapture.ids`, nested around it: `AccountTestSupport.accountLogNaming`),
  or a value of its own (a request's `ref=`). A value any spec may log (`@`, a fixed name such as `Same`) is no value
  of the example's: such a check is made on `everyThread`, or on the example's own values in its place (each spec's
  mutation shows the check fails when the line names one: `ShareLinkSpec`, `WikiConfirmSpec`, `ApiSpec`, …).
- **Every thread:** `LogCapture.everyThread`, for a spec of the serial group only; §2.7's guard holds it. It alone has
  `sql`, ScalikeJDBC's statement lines, which turns on the JVM's statement log for the block (`GlobalSettings`, every
  spec in flight): a scoped capture has no `sql` (it does not compile; `LogCaptureSpec` holds it).
- **Levels:** a capture sets no logger's level: it sees each call before the logger's level does (a logback turbo
  filter), so a logger it takes at DEBUG answers `isDebugEnabled` with true while any capture of it is open, and by its
  own level again once the last one ends; captures nest and overlap. The filter sees SLF4J's classic calls (the app
  makes no other); SLF4J 2's fluent calls (`atDebug().log(…)`) go to the appenders past it, so a capture misses
  them. The filter is put back when logback is reset, so an app built inside a block keeps the capture's lines (an app
  on `SharedDbApp` doesn't reset it, and one of Play's own builder is serial, §2.7). The block waits for the work it
  starts (a result's body, a job) before it returns.
- **Statements:** a spec that counts the statements a block runs takes them with `testkit.Statements.onThread`, the
  statements ScalikeJDBC completes on the block's own thread (its JVM-wide listener, set once ahead of the one it
  finds and again if a spec or an app replaced it, each statement counted once): for work on that thread. A spec that
  counts a request's statements (the app's threads) sets `GlobalSettings.queryCompletionListener` itself and is in
  the serial group (§2.7), as is one that changes ScalikeJDBC's other settings: such examples are a spec of their own
  (`<Name>StatementsSpec`, as `controllers.round.files.RoundFilesStatementsSpec`), so that the page's other examples
  stay out of the group.

`testkit.LogCaptureSpec` holds the captures' rules: two captures by ids on threads of their own, each with its own
ids' lines from a third thread; a line with no id kept on the block's thread and dropped on another; the thread's
own capture and every thread's; nested captures' levels, overlapping ones on two threads (the logger passes DEBUG
while the second is open after the first ended, and by its own level after, never set), a throwing block; `all`'s
levels; a capture kept through a reset of logback; the ids a line names and the numbers it doesn't; the capture by
values, which gives every thread's lines that name a value (an exception's text too) and no other, and refuses no
value or an empty one.
`testkit.StatementsSpec` holds the count: two blocks on two threads each with its own statements, nested blocks, a
listener set ahead of ours or one that replaced it. *Why:* at 4 specs in flight, after the Wikimedia fakes were
keyed (§2.6), the JVM-wide capture and listener were most of the failures left: another example's lines in a
capture, overlapping captures restoring the levels in the wrong order, an app's start dropping every appender, and
the statements of other specs in a count (the plan's `parallel-specs` row).

**2.7 The serial group** (enforced; the explicit-sessions plan's `serial-group`, §7). A spec that must run
alone in its fork, with no other spec of the fork beside it once specs run at once (`parallel-specs`), extends
`testkit.SerialGroup` and says why in one line, a string literal:
`override protected def serialReason: String = "runs DDL or locks tables"`. In it:
- **the lock and concurrency specs:** a lock spec's wait as root (`LockWaits`), threads, executors, futures
  and latches of the spec's own, another request on a thread (`AnotherRequest`), a connection outside the pools
  (`DriverManager`): what one transaction waits for, another spec's would change. Threads count only in a spec
  on the database (it extends a shared base, or its code or the app code it calls reaches the database, see the
  guard below): a spec off the database whose threads, ports, files and fakes are its own (`ProvidersSpec`,
  `CommonsLoginSpec`, `FakesRegistrySpec`) waits on nothing another spec holds, and runs beside the others. A spec
  on the database whose threads (its own or another request's) touch only its example's rows (its contests, rounds,
  accounts, page ids, and keys of its own: names, tokens) runs beside the others too: `SerialGroupSpec.OwnRowThreads`
  lists it with what its threads do and why they wait on no other spec's rows, and allows it those two facilities
  only (the maintainer's `threads-allow`, 2026-12-25; the reviewers check the reason against the code). A thread
  that waits on a row another spec may lock, or reads past the example's rows, keeps it in the group: so
  `RoundCountsVoteSpec` recounts its own round (`untilClean(round)`) and `CommonsFileCheckSpec` and
  `ImageProxyFileCheckSpec` name their files `<name>_<n>`, the example's own, where a file is found by its title. A
  spec off the database calls no app service that reaches it (reviewers check what the guard can't follow);
  `LocalImageCacheServiceSpec` stays in the group: its service reads the database (each example that reaches a
  read overrides it, which the scan can't see), and it holds up to about 110 MB after a collection in a fork's
  384 MB heap. Its retries after a 429 are in `LocalImageCacheRetrySpec`, out of the group, at a millisecond for each
  second of the wait (the service's `retryUnit`, a second by default); the widths it asks of Wikimedia are in
  `LocalImageCacheWidthsSpec`, beside the group (`SerialGroupSpec.Beside`): its futures wait on its own services,
  whose database reads (a download run's, the start's cleanup of a cache with files of unused sizes) its examples
  never reach, and it holds about 50 MB after a collection;
- **DDL and table locks:** a DDL statement waits on the metadata lock of every open transaction that read its
  table, and every later statement on that table queues behind it; DDL also commits implicitly;
- **the whole server's state:** the commit-visibility specs (a `ReadOnlyFixtureSpec`'s write check reads every table
  as root only when the JVM runs one spec at a time, and beside others the fixture's rows, §2.1b: the base is one of
  the guard's shared bases, and its specs carry the marker only for a reason of their own);
- **the JVM's shared state:** a spec that swaps the default pool (`SharedTestDb.reregisterDefault`,
  `ConnectionPool.singleton`) or builds or stops a Play app of its own with Play's builder (a
  `GuiceApplicationBuilder`, or the `GuiceApplicationLoader`), `running(app)`, `Play.start` / `Play.stop`, specs2's
  `WithApplication`, `WithServer` or `WithBrowser`, a `TestServer` or an app's `stop`: Play's builder resets logback at the
  app's start (`LoggerConfigurator`), its production module list registers a pool of its own as the default, and
  `running` and the test server start and stop Play's global app (a port too). An app of its own on `SharedDbApp`
  (`testDbAppWith`, `testDbApp` with a config map, `OwnDbApp`, `ProductionFilters.withApp` / `withAppWith` /
  `OwnApp`) does neither: its environment's class loader hides Play's logging configurator (the tests' configuration of
  logback, `TestLogging`, is applied when the fork's runner is made, before any spec, and again after each spec of
  the group, by the JVM's gate, `GatedFramework.AfterSerial`, since an app of Play's own builder in `Mode.Prod` leaves production's
  `logback.xml` behind, its file appender included; `MigrationOrderSpec` builds its production-mode app on
  `SharedDbApp.environment` for that reason, and checks that the tests' logging is unchanged while its app runs; the
  restore sees only a reset, which clears its mark: a serial spec that sets a logger's level or adds an appender
  without a reset would leave that to the specs after it, a known limit, which no spec reaches today), and its Play pool is its own (one idle connection), the shared one left
  the default (§2.4); a setting of its whose effect is the JVM's or every row's (`SharedDbApp.jvmWide`: a started job
  scheduler, the round counts' or the legacy passwords' timer, the slow-statement threshold, `scalikejdbc.global.*`,
  the timing filter) is refused beside other specs (`SharedDbApp.requireAppScoped`; `SharedDbAppSpec` and
  `SharedMessagesSpec` hold both). It is still a facility of the group, under a label of its own, but for the specs
  `SerialGroupSpec.Beside` lists with it, each with why its rows and keys are its own: `ThemeSwitchSpec` and
  `SharedMessagesSpec` (the plan's `own-app-spike`, 2026-12-27), and `CriteriaOffSpec`, `GalleryRegionsSpec`,
  `ThumbSwitchBackPagesSpec`, `StyleSpec`, `ImageProxyControllerSpec` (the files its thumbnails name, found by title,
  named by the example, `Unique.wikiName`), `OAuthRouterSpec`, `DeletedFilePagesSpec` and `RoundEditPageOwnAppSpec`
  (`own-app-beside`, 2026-12-27), all ten with their examples at once since `last-specs-scoped` (§2.7a). A spec with another facility beside its app (a cleanup, every thread's lines,
  another request, the parser's permits) stays in the group by that one;
- **every thread's log lines or statements:** a capture of every thread (`LogCapture.everyThread`) and ScalikeJDBC's
  JVM-wide settings set by the spec (`GlobalSettings`: its statement listener, a count of a request's statements on
  the app's threads; its logging): another spec's lines or statements would be its too. The scoped captures,
  `LogCapture.ids` and `onThread`, and `Statements.onThread` are not (§2.6a);
- **a reset of logback** (`LoggerContext.reset`, as an app's start resets it): every logger's level and appender;
- **a database, a container or a pool of its own** (the migration specs, `SchemaBaselineSpec`, the Docker and
  Gatling smoke specs). Not `FlywayUpgradeSpec`: its DDL, root connections and dumps are on databases of its own
  on the fork's server, which no spec outside the group reads, and it uses neither the default pool nor a Play app,
  so `SerialGroupSpec.Beside` lists it with those three facilities, the only ones it may reach (run at 4 specs in
  flight beside 80 others, twice, 2026-12-23; its scratch tables are named as the app's, so the tests' URL says
  `nullDatabaseMeansCurrent=true`, db §5.6a). Nor `TimestampDefaultsMigrationSpec`, beside it the same way with
  two of them (DDL and root connections on its scratch databases `v86_explicit` / `v86_implicit`; on the shared
  database it only reads three columns' definitions in `information_schema`; 2026-12-23). Nor `VoteGalleryIndexSpec`,
  with the same two (its scratch database `v85_rerun<tag>`, its tables copied by `CREATE TABLE ... LIKE`, which waits
  on no transaction open on the shared tables, checked on MariaDB 10.6 and 10.11; on the shared database it reads
  `information_schema`, writes `images` rows of its own page ids, `insertImagesFor` of `Unique.pageIds`, and writes
  and reads votes of those page ids and its own juror and round numbers), nor `TxRunnerSpec`, beside it with a
  connection outside the pools alone (its consistent reads take no lock and wait on none, and select the example's
  own titles in SQL by its suffix, `LIKE` escaped, never every row of `category`; 2026-12-26, `ddl-split`);
- **a Commons fake with a `maxIdsPerRequest` of its own whose requests the spec counts:** the shared app batches by
  the smallest limit of the fakes registered at the time (§2.6), so another example's fake beside it changes the
  count;
- **a cleanup inside an example or a fixture** (`SharedTestDb.truncateAll()` / `cleanTables` outside the
  cleanup once per fork, §2.1a): it deletes the rows of the specs beside it;
- **a cleanup before each example** (`CleanTablesEachExample`, or a munit suite's
  `AutoRollbackMunitDb.cleanTablesReason`: a `cleanTablesReason` of the spec's own), for a spec whose point is
  the whole table (§2.1a);
- **a job scheduler started or polled** (`JobScheduler.start`, `poll`): its threads read every job. One made and
  not started only queues, and the tests' apps run their jobs inline. A spec that needs its own job run in the
  background mode's steps (a chunk at a time, cancelled between two, taken over after its instance died) runs it by
  its id on a scheduler never started, `services.jobs.JobById` (`claim`, `step`, `run`: the poll's claim of that
  one job, of a kind the scheduler has a handler for, and its workers' steps, from the test code in the scheduler's
  package; the scheduler's `isStarted`, package-private, is there for it alone), and stays out of the group
  (`RoundDistributionJobSpec`). It refuses an inline scheduler and a started one, whose poll would take over a job
  claimed this way once the lease ran out (no heartbeat holds it). A follow-up a step queues stays queued (nothing
  wakes a poll): the spec runs it by its id too. `JobByIdSpec` holds its rules (another queued job left queued, a
  job of a kind without a handler left alone, a stop between steps on Cancel, a stale lease taken over and a live
  one not), and `JobSchedulerSpec` the refusal of a started scheduler. A scheduler given the contests whose jobs it
  claims (`claimContests`, a constructor parameter production leaves unset; its poll's `JobJdbc.claimable` then reads
  `contest_id IN` those) reads no other job: `JobSchedulerSpec`'s schedulers claim only their example's contests' jobs,
  of kinds only its handlers have, under dedupe keys of those contests, and it is beside the group
  (`SerialGroupSpec.Beside`, with its latch's threads; `scheduler-own-jobs`, 2026-12-30). The scan can't tell which
  scheduler a spec starts, so in a spec that starts or polls one, a scheduler made without its contests (the
  constructor's default) is a facility of its own, which `Beside` doesn't allow: every scheduler `JobSchedulerSpec`
  makes names its contests (its inline ones none);
- **the form parser's permits** (`FormFileParser.inFlight`, a semaphore of the app's singleton): on the shared app
  another spec's large upload holds one while it is read, and a permit a spec takes is the others' too. The examples
  that take or count them are on an app of their own (`RoundListCsvOwnAppSpec`). The scan sees this parser's
  semaphore only; another singleton's JVM-wide state that a spec takes or counts is the reviewers' to see;
- **a mapper's read of a whole table, every row mapped** (a CRUD mapper's `findAll`, as `Round.findAll()`, and its
  pages of the whole table, `findAllWithLimitOffset` and `findAllWithPagination`; the app's other `findAll()` of a
  list, `SeriesJdbc`'s and `Comment`'s; not a `findAll` of given keys, `ScreenProfileJdbc`'s): another spec's rows
  are in it, and one its mapper can't read fails it (§2.1a). A spec beside others reads its own rows by their ids
  (`findAllBy`); an example on the whole table is in a small serial spec (`FindAllFreshTableSpec`). The scan
  sees these names in the specs' code and their helpers' only: the app's whole-table readers under other names
  (`User.findAllLive()`, `CriterionJdbc.all()`, `RoundImageInvariants.all()`), a reader called from app code the
  spec runs (a service, a page that lists every row) and a spec's own SQL over a whole table are the reviewers' to
  see;
- **a root-wide job under its one global dedupe key** (the author normalisation, the first-upload backfill, the
  round-images check of every round, the reuse scan), by its handler's members (`RoundImageCheckHandler.allJob` /
  `AllDedupeKey`, `AuthorNormalizeHandler.newJob` / `DedupeKey`, `FirstUploadBackfillHandler.newJob`,
  `ReuseScanHandler.newJob` / `DedupeKey` / `latest` / `latestDone`) or by its route (a reverse route, or its path
  as a string): another spec's job of the kind would hold the key, or be the latest one read;
- **what the scan can't see,** each in `SerialGroupSpec.Unseen` with what it is: `RegionCountInvalidationSpec`,
  which counts `RegionCountCache.loads`, a counter of the JVM's, and empties the cache (another spec's loads, its
  examples' cache resets and its monument id changes would be its: the count can't be scoped to the example's
  category; the explicit-sessions plan's `parallel-specs`, package 1), and `RoundImageCountsDbSpec`, which checks
  that writes invalidate `RoundImageCounts`, the JVM's cache, which every other example's start empties
  (`SharedTestDb.resetCaches`): beside one, a write that no longer invalidates could pass; and the two caches' own
  specs, `RegionCountCacheSpec` and `RoundImageCountsSpec`, which empty them, count their loads of fixed keys and set
  `RegionCountCache`'s clock: another spec's example start empties the cache between two of their reads, a hit then
  a load (`RoundImageCountsSpec` failed so at 4 and 6 specs in flight, package 2); and `ExamplesAtOnceRunSpec`, whose two examples
  meet at a barrier: they need two of specs2's threads at once, which other specs' examples in flight could hold
  past its 10 s wait. Whole-table assertions that can be scoped to the example's own rows are
  scoped instead (§2.1a; a search that reads every account searches for a word of the example's own, in its
  accounts' names: `AccountSearchSpec`; a page that lists every account reads the example's own names among them, and
  counts by its menus on a contest type of the example's own, which only its accounts have: `UsersFilterSpec`; a
  catalogue of every criterion is read as its shipped rows first and the example's own by their `Unique` names, its
  rates by the example's round: `RoundCriteriaSpec`); a spec whose can't cleans before each example and joins the
  group by that facility.

A spec is serial as a whole, so a long spec with one lock example keeps all its examples out of the others'
way: such an example moves to a spec of its own (`<Name>LockSpec`, as `RoundDistributionJobLockSpec`, `RoundMembershipHandlerLockSpec`; a count of a request's statements,
`<Name>StatementsSpec`, §2.6a; an example on a Play app of Play's own builder, or one that takes the form parser's permits, `<Name>OwnAppSpec` (`RoundListCsvOwnAppSpec`; `RoundEditPageOwnAppSpec`, its app on `SharedDbApp`, is beside the group now); one with the jobs in
the background, whose scheduler polls every job, `<Name>JobSpec`; examples whose page reads every row of a
table, a spec named for them, `SeriesAssignSpec`, `UsersFilterAllAccountsSpec`; examples that run DDL, move a
row every spec reads or capture every thread's lines, a spec named for what they do, `LegacyPasswordRetirementSpec`,
`SessionUpgradeWindowSpec`, `ApiTokenUnknownScopeSpec`, `TxRunnerQuietLogSpec`), as a spec whose examples only read moves them to a
`<Name>ReadSpec` (§2.1b). The helpers both use go to a trait of the package (`RoundRulesRequests`; a fixture's, `RoundMembershipHandlerFixture`).

**How the build runs it.** `Test / serialSpecs` (`build.sbt`) finds the specs that extend the marker in the
test compile's analysis, as sbt finds the specs themselves, and each fork runs its serial specs first, one
after another, then its others (`TestForks.serialFirst`, `deployment.TestForksSpec`); sbt logs how many there
are ("Serial group: N of the M specs"). The order holds for `test` and for a `testOnly` with one pattern: a
`testOnly` with several patterns runs them pattern by pattern, and the munit specs run as a block of their own,
so nothing may rely on it. The group stays in each fork, spread by the balance (§8.5): a serial spec needs its
fork's JVM and container to itself, not the host, so the forks run their serial specs at the same time.

**The gate** (`testkit.SpecGate`, `SpecGateSpec`): with specs in flight (`-Dwlxjury.test.specs-in-flight=N`,
§8.5), a serial spec runs alone in its JVM, in whatever order the specs come, never relying on the order above.
Each spec runs through a fair read-write lock: a spec of the serial group takes it exclusively for its whole run,
every other spec shared, so a serial spec waits for the specs in flight to end and holds back those that come after
it (fair: they don't starve it), and they go in when it is done. Around it, a fair semaphore of N slots bounds the
specs in flight; a spec takes its slot first and the gate second, so one that holds the gate never waits for a slot.
Both are taken by the test frameworks the build runs the specs through (`testkit.GatedFramework`:
`GatedSpecs2Framework` and `GatedMunitFramework`, specs2's and munit's own around each spec's task), on the thread of
sbt's forked runner (`sbt.ForkMain`) that runs the spec, for its whole run. specs2 runs the spec's steps and
examples on its own executor meanwhile, so a spec waiting at the gate holds none of the executor's threads, and
starves no spec in flight whatever specs2's pool's size; a `BeforeAll` step or the spec's `map` would hold one, and
with every spec in flight holding one, the spec that holds the gate could find none for its examples. It also
covers the specs outside the shared bases and the munit suites, without a line in them. Every spec outside the
group takes it shared, not only the bases on the database: what a serial spec changes is the JVM's (the default
pool, logging, an app's start and stop), not the database's alone. One spec at a time (the default) neither is
ever contended. The munit suites (`ContestSpec`, the `dbTest` suites) run as a block of their own, after the specs2
specs (sbt's forked runner runs one framework's specs, then the next's), so they never run beside a specs2 spec;
among themselves they take the gate as the specs2 specs do (one of the group, a suite with a
`cleanTablesReason` of its own, alone; none is now, and `SerialGroupSpec`'s probes keep the scan's munit case).
A serial spec's own examples stay one at a time as well: it says `sequential` (through its base, or itself) like
the others (§2.7a).
*Why not a fork of its own:* one fork for the group would run the serial specs one at a time across the whole
run (on the plan's count, more than half of the suite's time, `serial-group`'s row), and it would cost a JVM,
a container and an app's start in every run, the one-fork runs too, which gain most from specs at once.

**The guard:** `testkit.SerialGroupSpec` reads the compiled test classes (`testkit.ClassRefs`, ASM: no class
is initialised or run, never the sources, §4.1a) and follows each spec's code, its class, nested and anonymous
classes, companion and the test classes it extends, through the calls into the other test classes (a lambda's
body where it is made; a class made, its constructor and overrides; an object's static initializer), as far
as the bases and shared fixtures, whose use of the facilities is the cleanup between examples and the shared
app's (`SerialGroupSpec.Shared`), and the facilities' own helpers and the captures (`LogCapture`, `Statements`,
whose JVM-wide hooks keep each block's own: only `LogCapture.everyThread` is a hit, not `LogCapture.byValues`). It
fails:
- on a spec that reaches a facility above without the marker, with the path to it
  (`RoundSpec.ofNewContest -> db.scalikejdbc.SharedTestDb$.truncateAll`), but the facilities `Beside` allows it and
  the threads `OwnRowThreads` allows it;
- on a `Beside` or `OwnRowThreads` entry that isn't a spec outside the group the scan finds those facilities in;
- on a marked spec that reaches none and isn't in `Unseen`, and on an `Unseen` entry the scan sees or that
  isn't marked: the group shrinks only by intent, when a change removes what put a spec in it;
- on a reason that isn't a one-line string literal.

DDL counts as a string constant that starts a DDL statement, and threads as above, only in a spec on the
database (a parser's input or a pure spec's own executors don't): one that extends a shared base, whose code
calls or uses a database API or a shared base or fixture (`CsrfTestApp.withCsrfApp`, `SharedTestDb`; an object
named, as an initializer names a mapper's, is not), or whose calls into the app reach code that does database
work there (a call that takes a session, `PoolTxRunner`, JDBC, ScalikeJDBC's connections, sessions and
statements; an object's constants and initializer are not). The scan follows the app's calls as far as they go
statically: a call through an interface (a repository trait) or dispatched to an override isn't followed, so a
spec off the database calls no app service that reaches the database, and its reviewers check that. The hit
names why the spec is on the database. Its self-tests: facilities found in named real specs (a lock spec, a DDL spec, a
`WriteCheckSpec`'s root reads, a `ReadOnlyFixtureSpec` with none (its base shared), a fixture object's cleanup, a capture of every thread, a statement listener,
a reset of logback, the form parser's permits, and specs on the scoped captures alone not flagged) and every facility in some spec; the
probes in `testkit.SerialGroupProbes` (compiled, never run): each facility flagged through a helper, a lambda,
an object or a class made, the shared app and DDL text without a database not flagged, threads without a
database not flagged, and flagged on a database base, beside a call into a shared fixture and beside an app
service whose code reaches the database two calls in, the capture by values not flagged and every thread's
flagged, and the reason's checks; and `OwnRowThreads` a probe each way: a probe's threads or another request on a
database base allowed when it is listed and flagged when it isn't, and a listed probe's cleanup still flagged; and
`Beside`'s app on the shared database a probe each way: a probe's `testDbApp` with a config or `testDbAppWith` allowed
when it is listed with it and flagged when it isn't, and Play's own builder and a served app (`TestServer`) flagged
when listed with it.
*Its cost* (`serial-guard-cost`, 2026-12-24): a read keeps one copy of each name and reference (`ClassRefs.Pool`;
a call of `List.apply` is one object however many methods make it) and each class's methods and each method's
references in arrays; each method's next steps and its hits are found once for all the specs, so the walk from each
spec only follows them; and a spec is found from its parents in the bytecode, loading only the first one outside the
test classes, never each test class. The guard's verdicts (each spec's facilities with their paths) stayed the same;
alone in one fork it went from 7–13 s and about 165 MB live to 3–4 s and 75 MB, and after the 90 specs before it in
its fork of 3 (384m) from 22–38 s, 37 full collections of a full heap, to 4–6 s. A change to the scan shows the full
result unchanged: every spec's facilities and paths, and the probes', dumped before and after.

**2.7a A spec says `sequential`, or why its examples may run at once** (enforced; the explicit-sessions plan's
`parallel-specs`, `play-sequential`). specs2 runs a spec's examples at once unless the spec or a test class it
extends says `sequential`. Play's sbt plugin gave every spec specs2's `sequential true` (`Test / testOptions`), so
none ran its examples at once whatever it said; the build drops that argument (`TestForks.withoutSequential`, by
value: specs2's other arguments stay), and each spec says it itself:
- **the bases say `sequential`:** `DbSpec`, `RollbackDbSpec`, `AppSpec` and `AppDbSpec` (and `CleanTablesEachExample`),
  until a package's fixtures are converted (the examples' rows their own, §2.1a); a converted spec extends the base's
  variant that runs its examples at once (`testkit.ScopedDbSpec` for `DbSpec`, `testkit.ScopedRollbackDbSpec` for
  `RollbackDbSpec`, `testkit.ScopedAppDbSpec` for `AppDbSpec`, below);
- **every other specs2 spec says `sequential`** in its body, unless it is shown to share no mutable state between its
  examples (a pure spec of values: `PagerSpec`, `RankSpec`, `PluralSpec`, `CommentTimeSpec`, `PlaceSchemeSpec`), which
  mixes in `testkit.ExamplesAtOnce` and says why in `parallelReason`, one line, a string literal. When in doubt,
  `sequential`.

A log capture or a statement count is no reason to stay `sequential`: a scoped one keeps the block's own lines and
statements, its example's ids' or its thread's, also beside another example of the same spec (§2.6a).

When a package is converted, its specs move to a base that doesn't say `sequential` and gives the `parallelReason`
for them; a spec under it that still needs its examples in order (they depend on each other's state, change one
shared fixture, or lock and wait on purpose) says `sequential` with a reason: `testkit.SequentialExamples.sequentialReason`,
or its `serialReason` or `cleanTablesReason`. The end state (the maintainer, 2026-12-20): the bases are not `sequential`,
and a spec that is says why.

**How a base is switched over, package by package.** A base and its variant share one body without `sequential`:
`testkit.DbSpecBase` (the container, the cleanup once per fork, the caches' reset before each example, the example's
scope, the session `s`), under `DbSpec`, which says `sequential`, and `testkit.ScopedDbSpec`, which mixes in
`ExamplesAtOnce` with the reason "each example's rows are its own (database-assigned ids, Unique values), read and
written by their ids alone". A package's PR converts its specs (below) and changes their `extends DbSpec` to
`extends ScopedDbSpec`; nothing else of the base changes, and the guard needs no change. When every spec on `DbSpec`
is converted, `DbSpec` drops its `sequential` and takes the reason, and `ScopedDbSpec` goes. `RollbackDbSpec` has
its variant the same way since package 2: `testkit.RollbackDbSpecBase` (the container, the example's scope, the
session `session`), under `RollbackDbSpec` (`sequential`) and `testkit.ScopedRollbackDbSpec`, with the reason "each
example's keys are its own (database-assigned ids, Unique values) and its rows roll back with it". `AppDbSpec` has
its variant since package 3: `testkit.AppDbSpecBase` (`PlaySpecification` with `PlayTestDb`: the shared app, the session
`s`), under `AppDbSpec` (`sequential`; no longer under `AppSpec`, which says it too) and `testkit.ScopedAppDbSpec`, with
the reason "each example's rows, Commons keys and log lines are its own (database-assigned ids, Unique values)", whose
`route` and `call` refuse an example that holds a connection (§2.4a). A helper trait whose self-type names the base
names `AppDbSpecBase`, so that specs of both bases mix it in (`RoundListVersions`, `RoundFilesDisqualifiedFixture`).

**Converting a spec** for its examples at once:
- every fixture takes the ids the database assigns and `testkit.Unique` values, per example, not per spec: no
  fixed contest, round, account or vote id (a missing one stays: round 999999, file 404), no round of another
  contest's id (`Round(None, 1, …, 10)`);
- every read and write is scoped to the example's own rows (§2.1a): no whole-table count, `findAll` without a
  filter or `DELETE` / `UPDATE` without its ids; a read whose result isn't asserted (a plan's check) may stay;
- no mutable state of the spec's shared by its examples: a `var` counter (a round number: `Unique.next()`), a
  fixture built once and changed, a buffer filled by the examples;
- what is a connection's own is read on one connection: a session's status counters (`SHOW SESSION STATUS`) in
  `DB.readOnly { implicit s => }` (`RoundSelectSpec`), since the auto session's statements may each take another of
  the pool's connections, which the examples beside it use too.
- a rollback spec's examples (`ScopedRollbackDbSpec`) see none of each other's rows, which roll back unseen (READ
  COMMITTED), so a read of a whole table sees what was committed and the example's own rows, as one at a time
  (`CriterionJdbcSpec`'s catalogue counts); but they take InnoDB's locks as if they committed: an insert or an upsert
  of a key another open example has inserted, and its duplicate check, waits for that example's rollback. So every
  key an example writes is its own, as its ids are: a unique title or name (`category.title`, a former title in
  `image_renames`, `criterion`'s names: `Unique.name`), a monument's id (`Unique.next()`), never a fixed one another
  example or spec may write too.

specs2 runs a converted spec's examples on its own pool (`specs2ThreadsNb`: 2N for N specs in flight, at least 4, the
default's one spec too, §8.5), in batches of `batchSize` (by default the cores), less a thread for each spec
running: at the default 3 examples of the spec at once, and up to 2N - 1 with N in flight when one spec is left at
a fork's tail; the shared pool is those threads plus 4 (§2.4), above them at every N. Not the host's cores,
specs2's own default: with it, 11 examples at once on 12 cores held the pool's 8 connections and each waited for a
second one, its first read of a mapper's column names (§2.4a, read before any example since 2026-12-23), until the
pool's 30 s timeout.

**Converted** (package 1, the explicit-sessions plan's `parallel-specs`): the `DbSpec` specs of `db.scalikejdbc`'s
`round`, `round.files`, `vote`, `user` and `image` packages, 19 specs: `RoundUsersSpec`, `RoundSelectSpec`,
`RoundCreatedAtSpec`, `RoundStatusSpec`, `RoundUserStatSpec`, `RoundWritesGuardSpec`, `RoundImageJdbcSpec`,
`RoundImageVotelessReadersSpec`, `RoundImageEventSpec`, `VoteTableSpec`, `VoteCastSpec`,
`FindByRoundSelectionSpec`, `VoteVotedAtSpec`, `AccountTokenJdbcSpec`, `CoiMembersSpec`, `ApiTokenJdbcSpec`,
`CategoryFindOrInsertSpec`, `CategoryMembersSpec`, `ImageMonumentIdSyncSpec`. Kept: `RoundImageCountsDbSpec`, in the
serial group (§2.7: the JVM's cache it checks). Every line of an example is checked, joined with `and` or not: a
specs2 `mutable.Specification`, which every base here is (`DbSpecBase`, `RollbackDbSpecBase`, Play's
`PlaySpecification`), throws a failed `must` or `===` where it is (specs2 4.20's
`specification.mutable.SpecificationFeatures` mixes in `MustThrownMatchers` and `ShouldThrownMatchers`). Checked
2026-12-25 (#622): a line before the last of `CoiRoundSpec`'s first example, made to fail, failed the example. Only an
acceptance spec (`org.specs2.Specification`) or a check that builds a `Result` without a matcher needs `and`.
`ApiTokenJdbcSpec` and `VoteVotedAtSpec` mix `ThrownExpectations` in, which changes nothing there.

**Converted** (package 2): the `RollbackDbSpec` specs of the same packages and `authors`, 16 specs, on
`ScopedRollbackDbSpec`: `AuthorStatsSpec`, `FirstUploadJdbcSpec`, `ContestFilesDbSpec`, `ImageColumnsSpec`,
`ImageDbNewDbSpec`, `ImageJdbcSpec`, `MonumentSpec`, `RegionCountsSpec`, `RegionStatSpec`, `CriterionJdbcSpec`,
`RoundCriteriaStarsSpec`, `RoundSourceInputJdbcSpec`, `UserContestSpec`, `UserIdentityJdbcSpec`, `JurorImagesSpec`,
`VoteMoveIndexesSpec`; `SharedPoolSizeSpec` on `ScopedDbSpec`; and two pure specs with a `parallelReason`
(`SelectionQuerySpec`, `UserContestRolesSpec`). Kept: the serial group's (`ImageSpec`, `RoundSpec`, `UserDbSpec`,
`SelectionSpec`, `SharedCategoryGuardsSpec`, `RoundCountsSpec`, `RoundImageReadParitySpec`, `UserPasswordSpec`,
`RoundImageCountsDbSpec`, and the munit suite `ContestSpec`), now with `RegionCountCacheSpec` and
`RoundImageCountsSpec` (§2.7). The munit suite `ImagesSqlSpec` (`AutoRollbackMunitDb`) is as it was: munit runs a
suite's tests one at a time, so it runs only beside other specs in flight, its examples' rows rolled back. The
converted specs' jurors, creators and checkers are accounts each example creates (`TestDb.newJurorIds`), not ids it
picks, though `vote.jury_id`, `criterion.created_by` and `round_source.checked_by` have no foreign key (§1.9a).
Their examples at once still wait for each other now and then, a few milliseconds: InnoDB locks the record next to
the one a statement looks for, also at READ COMMITTED, in a unique index's duplicate check (an insert into
`category.title`) and past a primary key that has no such row (`RoundSourceInputJdbc.resolve`'s line with no number),
and with the ids the database assigns, that record is often another example's (one fork, as it runs now: 6 waits a
run of the package, 16 ms in all; at 4 and 6 specs in flight 0 to 5 a run, at most 23 ms; no deadlock in any run). A
wait ends when the other example rolls back, in a chain of waits; not in a cycle: two examples that each hold a
next-record lock the other then needs, as another spec in flight may do the same (`CategoryLinkJdbc.addCountries`'
`INSERT IGNORE` of a title already inserted, `RoundSourceInputJdbc.resolve`'s lookup of a missing line), deadlock,
and InnoDB rolls one back as its victim. A spec's rollback transaction is not run again, as the app's `WriteTx` runs
a victim again, so that example fails. Not seen in the runs. Found later (2026-12-23, #575): `RoundImageJdbcSpec`'s sync example failed with `SyncResult(0,1)`, its rows aside
inserted without an id (§1.9a; 1 in 30 runs of the spec alone, now `TestData.insertAside`); and its deadlock is with a
restore of another example's file (`DeletedFiles.restore`), whose check that a row aside is not of a disqualified file
(`ImageJdbc.notDisqualified`, then a `NOT EXISTS` on `round_image`, now the joined check `disqualifiedJoin`) the server ran, on a fork's statistics of a young
table, as a materialized scan of the whole of `round_image` that share-locked each row in turn (`EXPLAIN`:
`MATERIALIZED`, `ALL`; one lookup by key, `unique_subquery`, from 2,000 rows), so it waited on another example's
row. **Fixed 2026-12-23 in #583** (`restore-plan-pin`): the check is a `LEFT JOIN` through `round_image`'s primary key,
one lookup for each row aside, and the move's locking reads don't join it (db §7.3a; `QueryPlanSpec` holds it). The
same probe, master and the branch alternately, one fork: 7 deadlocked examples in 12 runs on master (in 3 of them; 4
more in 2 runs before), none in 12 on the branch.

**Converted** (package 3): the first `AppDbSpec` package, 20 specs of `controllers.round` (its own pages, `header`,
`files` and `files.list`), on `ScopedAppDbSpec`: `RoundStartBlockSpec`, `RoundNotDistributedSpec`, `RoundInfoPageSpec`,
`RoundStatePageSpec`, `RoundOriginSpec`, `RoundHeaderSpec`, `RoundLinksSpec`, `RoundFrameSpec`, `RoundActionsPagesSpec`,
`RoundHeadingsSpec`, `RetiredRoundPagesSpec`, `RoundLabelPagesSpec`, `RoundImagesReviewSpec`, `RoundFilesPageSpec`,
`FilesCommentReturnSpec`, `RoundFilesLinesSpec`, `RoundFilesDisqualifiedSpec`, `RoundAuthorFilterSpec`,
`RoundMonumentFilterSpec`, `AllJurorsListSpec`. Their requests run on the shared app's dispatchers beside each other's,
as production's requests of other contests and rounds do; the shared app keeps nothing of one example for another (its
Commons fakes and their answers are by key, §2.6; its caches by id). Two needed more than the base: the two filter specs'
monument (`monument.id` is unique, and `MonumentJdbc.batchInsert` upserts it, so a fixed id was one row of the whole JVM,
which `MonumentControllerSpec` writes with another name) is the example's own, `07-101-0001-<n>`, sorted where
`07-101-0001` was; `RoundImagesReviewSpec`'s count of a round's jobs counts the round's (`subject_type = 'round'`), not
every job whose subject id is the round's id, which a contest's or an account's may be (every table's ids start at
1,000,000, §2.1a). Beside them, at 4 specs in flight, `RoundRulesPageSpec` (still on `AppDbSpec`) failed 3 examples
whose "nothing changed" snapshot of a round saw `counts_gen_done` move: the counts' recount writes it for every dirty
round, and another spec in flight runs it for the whole database (`RoundCountsRecompute.untilClean`); its snapshots now
compare that column apart: no save writes it and the recount only raises it, at most to the round's `counts_gen` (still
compared), so it is reported when it goes back or passes `counts_gen`.

**Converted** beside the package: `controllers.round.edit.form.RoundUploadDatesSpec`, once out of the serial group
(its printed count of a request's statements, never asserted, dropped: the explicit-sessions plan's `parallel-specs`,
`upload-dates-count`); its examples' contests, rounds, accounts, Commons page ids and titles were its own already.

**Converted** out of the serial group (`handler-split`, the test plan of 2026-12-23, §3): the jurors' job specs of
`services.distribution.jurors`, `RoundReassignJobSpec`, `RoundRebalanceJobSpec` and `RoundQuorumJobSpec`, on
`ScopedDbSpec`. Their examples with another transaction at once (another request's write or read inside a step, votes on
threads of their own beside a started scheduler, a wait seen as root, `RoundRebalanceJobSpec`'s `ALTER TABLE
round_user`) moved, unchanged, to `RoundReassignJobLockSpec`, `RoundRebalanceJobLockSpec` and `RoundQuorumJobLockSpec`,
in the group; each pair shares a fixture trait (`RoundReassignJobFixture`, `RoundRebalanceJobFixture`,
`RoundQuorumJobFixture`) whose handlers' hooks run their code on the step's thread, and the lock spec's subclass of a
handler runs it as another request (`AnotherRequest`) or behind a latch, so the guard finds neither in the converted
spec. The truncations between a loop's cases were leftovers: each case builds its own contest. The reads of every row
are the round's (`RoundImageInvariants.violations(r)`, not `all()`; the criteria rates of the round's votes; the round's
entry of `RoundFreezes.allLeftFrozen()`), and so is the quorum's recount. `HandlerLocksSpec` stays whole: each of its
examples waits on a lock.

**Converted** (package 4, `distribution-package`, the test plan of 2026-12-23, §2): the 14 `DbSpec` specs of
`services.distribution` and `services.distribution.source`, on `ScopedDbSpec`: `RoundMembershipHandlerSpec`,
`RoundDistributionJobSpec`, `RoundRedistributionFiltersSpec`, `RoundConflictsHandlerSpec`, `RoundReviewFlowSpec`,
`SourcePreviewSpec`, `CoiRoundSpec`, `CommonsCategoryIntakeSpec`, `ExcludeRoundsSpec`, `RoundReviewJurorsReapplySpec`,
`SourcePreviewListSpec`, `PreviousRoundsMergeSpec`, `CategoryClauseSpec`, `ListReasonsSpec`. Their rows were the
example's own already, for the specs in flight beside them (database-assigned ids, `ExamplePages`' page ids, titles and
wiki names; jobs read by the round as a subject (`subject_type` and `subject_id`, or a round job's `kind`) or by the
contest, change log entries, votes and invariants by the round), and their examples with another transaction at once
were apart (`RoundMembershipHandlerLockSpec`, `RoundDistributionJobLockSpec`). What was left was the spec's own state,
shared by its examples at once: `RoundReviewFlowSpec`'s counter of legacy round numbers (a `Unique.next()` each now) and
`RoundConflictsHandlerSpec`'s list of the examples' schedulers, stopped after each example (inline schedulers, never
started, whose `stop` does nothing: dropped, since one example's `after` would stop another's). Three counts of a
round's jobs by `subject_id` alone (`RoundReviewFlowSpec`'s two, `RoundReviewJurorsReapplySpec`'s), which a contest's or
an account's job of the same id would join, name the subject type now. `RoundConflictsHandlerSpec` compares its 1,200
files and 2,400 votes with `sameAs` (the sizes, a few elements missing or not expected, the first position out of
order): specs2's diff of two failed sequences that long ran a fork's 384m heap out with three examples at once.
`SourcePreviewSpec`'s handlers and scheduler stay the spec's: inline, they keep a job's state by its id, and the example
that fakes a category's files builds handlers of its own (a handler caches a category's files by its name).

**Converted** (package 5, `parity-package`, the test plan of 2026-12-23, §2):
`controllers.round.header.RoundActionsParitySpec`, on `ScopedDbSpec`. Each example builds its own phase contest
(`RoundPhaseFixtures`: database-assigned ids, `Unique` emails and tags, page ids from the contest's id) and reads and
changes only its rounds, their jobs by the round's key or subject and its contest's change log; its one spec-level service (`RoundRebalanceService`) keeps no state, and its
schedulers run only the job they queue (inline) or none (never started). "Give out the files" keeps its high-water
mark (`MAX(id)` of `job` and `contest_change` before each press) with its deletes scoped by the contest: a row above
the mark in the example's contest is the press's own, also with the spec's other examples at once. No example moved,
none needs another transaction at once (no lock spec), and the spec stays whole: its 21 examples take 1–3 s each, so
a split would not shorten a fork's tail.

**Converted** (package 6, `source-package`, the test plan of 2026-12-23, §2): the nine `AppDbSpec` specs of
`controllers.round.source`, on `ScopedAppDbSpec`: `RoundSourceApplySpec`, `RoundListCsvSpec`, `RoundSourcePreviewSpec`,
`RoundMembershipAbandonSpec`, `RoundSourcePreviewCutSpec`, `CommonsCategorySourceSpec`, `RoundReapplySourceSpec`,
`RoundFindFilesAgainSpec`, `RoundSourceReasonsSpec`. Their contests, rounds, accounts, page ids, titles, categories and
wiki names were the example's own already, their `DB.localTx` blocks commit before the next request (the call check
refused none), their requests are answered before what they wrote is read, and their jobs run inline, each by its id
(`JobScheduler.started`): a fixture job left queued to make a round busy is run by no other example's request. What
changed: two reads of a round's jobs by `subject_id` alone (`RoundReapplySourceSpec`'s state of a refused re-apply,
`RoundMembershipAbandonSpec`'s held round) name the subject type, and the fill whose attempts an example sets is the
round's by its kind; `RoundListCsvSpec`'s `to_contest` entries are read from the round's contest's log, not every
contest's; the category whose links `linkCounted` counts is a `Unique` title; and three fixture jobs inserted with ids
of their own (12345, 12346, 23456) take the ids the database assigns (the page still shows the number ungrouped).
`RoundListCsvRequests`' self-type is `AppDbSpecBase`, which the serial `RoundListCsvOwnAppSpec` mixes it into too. No
example moved, none needs a lock spec, and none of the specs is split. Left in the serial group: `RoundSourceCheckSpec`
and `RoundListCsvOwnAppSpec` (apps of their own) and `RoundSourcePreviewReadSpec` (a `ReadOnlyFixtureSpec`).

**Converted** (package 7, `edit-package`, the test plan of 2026-12-23, §2): the 18 database specs of
`controllers.round.edit` and its `steps`, `form` and `settings` packages, 17 on `ScopedAppDbSpec`:
`RoundRulesPageSpec`, `RoundFormRefusalSpec`, `CutPickerFormSpec`, `RoundEditPageSpec`,
`RoundSaveContestAuthorizationSpec`, `RoundTrackSpec`, `RoundSetupWizardSpec`, `RoundDetailsSpec`,
`RoundSetupStepsSpec`, `RoundChangesSpec`, `RoundExcludeRoundsFormSpec`, `RoundAverageRuleFormSpec`,
`RoundCutListContestAuthorizationSpec`, `RoundWorstMarkFormSpec`, `RoundEditStateLoadSpec`, `RoundScoreRuleWarningSpec`
and `RoundCriteriaSpec` (out of the serial group since `clean-scope`); and `RoundEditStateLoadDbSpec` on
`ScopedDbSpec`. Their rows, Commons keys (but two, below) and log lines were the example's own already: phase contests and fixtures
built in the example, page ids from `Unique` or from the contest's id, the round's jobs, change log entries and criteria
read by the example's round, contest or accounts, and log lines by `LogCapture.ids`. None calls the app holding a
connection: each `DB.localTx` commits before the next request. Their jobs run inline, in the request or in the
example's own service. What changed: the request helpers they share with the lock specs
(`RoundRulesRequests`, `RoundFormRequests`, `RoundEditRequests`) name `AppDbSpecBase` as their self-type; a count of a
round's jobs by `subject_id` alone (`RoundSaveContestAuthorizationSpec`'s) names the subject type, since a contest's or an
account's job with the same id would join it; a job poll that ran while the example ended the job
(`RoundFormRefusalSpec`'s "running") is answered first. And in the review (#637), `RoundRulesPageSpec`'s two category
keys, `Category:Stored cat` and `Category:Out cat`, are `Unique` names, and `RoundSetupWizardSpec`'s fake of no files
is made for each example, not once in a `val` for three; `RoundChangesSpec`'s Pause and Resume log entries are read
beside another round of the same contest whose juror is paused too, so the change log's read by the round is proved
by a row it must leave out. Kept as they were: the serial group's `RoundRulesLockSpec`,
`RoundFormRefusalLockSpec`, `RoundEditPageOwnAppSpec` and `CriteriaOffSpec`, and the read-only fixture specs
(`RoundRulesPageReadSpec`, `CutPickerFormReadSpec`, `ReadOnlyFixtureSpec`). No example moved and none was split: the
longest, `RoundRulesPageSpec`, runs its examples three at a time.

**Converted** (package 8, `jurors-package`, the test plan of 2026-12-23, §2): the 12 specs of
`controllers.round.jurors` outside the serial group, on `ScopedAppDbSpec`: `RoundJurorsPageSpec`,
`RoundJurorsAuthorizationSpec`, `OwnVotesJurorChangesSpec`, `RoundReviewJurorsReapplyPageSpec`,
`RoundQuorumAuthorizationSpec`, `RoundReassignAuthorizationSpec`, `ReviewPlacesJurorsFormSpec`,
`ReviewAfterDistributionSpec`, `RoundJurorChangesSpec`, `RoundJurorWarningsSpec`; on `ScopedDbSpec`:
`ReviewPlacesJurorsFormDbSpec`, `RoundJurorChangesDbSpec`. Their rows were the example's own already (database-assigned
ids, `Unique` emails, tags, page ids, series names and a contest's year where its country categories' titles name it),
their reads the example's (the rebalance jobs counted by the example's contests, the latest job by its contest or by its
round as the subject, votes by round and juror, change log entries by contest and round, log lines by ids), and no
example calls the app inside its own `DB.localTx`. The plan's two hazards needed nothing more: the distribution's jobs
run inline on the request and are read by the example's contest or round; a rebalance job an example leaves queued or
running (a fixture's, never run) is seen only by readers of its own round or accounts since #567
(`AccountJoinJdbc.rebalancesAdding` reads the given accounts' adds, and a reassign's or a quorum change's NULL `add`
matches none; `RoundFreezes`' holders count by round), and `OwnVotesJurorChangesSpec`'s walk ends what it leaves
running by its contest, as before. `OwnVotesJurorChangesSpec`'s walks are two spec-level lazy values, each computed
once by the first example that reads it while the others that read it wait on it (they only read it): its five walks
still run one after another, and only its root example, which reads neither, runs beside them, so that spec gains
little at once. `RoundJurorsRequests`' self-type names `AppDbSpecBase`, as the serial
`RoundJurorsStatementsSpec` and `RoundJurorsOwnAppSpec` mix it in too. Kept in the serial group: those two and
`RoundQuorumAuthorizationReadSpec` (a `ReadOnlyFixtureSpec`). No example moved, none needs a lock spec, and none is
split: `RoundJurorsPageSpec`'s 60 examples take up to 6 s, `RoundJurorsAuthorizationSpec`'s up to 3.3 s, the
others' under 1.6 s but for the two of `OwnVotesJurorChangesSpec` that compute its walks (8–10 s). **Measuring a spec at once:** neither
of the usual figures is its wall time. specs2's `Finished in` printed 0.8–1.3 s for `OwnVotesJurorChangesSpec` at
once, whose walks take 10 s and more: its text printer's clock starts at the first fragment it is handed, after the
first examples have run (specs2's `TextPrinter`, `SimpleTimer.timerFold`). The JUnit report's `time` is the sum of
the examples' times (462 s for the same spec, its examples waiting on one lazy value). In a forked run with one spec
in flight, a spec's wall time is its report's `timestamp` (when it ended, to the second; in-process, the timestamp is
the spec's start) less the previous spec's, and a fast app
spec whose name sorts first (`testOnly` ran them by name) marks the start (#638's figures).

**Converted** (package 9, `sweep-accounts`, the first half of `small-sweep`, the test plan of 2026-12-23, §2): the 67
database specs of `controllers.account`, `controllers.contest`, `controllers.site` and `controllers.round` outside the
serial group (the round package's own pages, `files.list`, `header` and `list` the earlier packages left; the series,
imports and contest pages; the site's pages and `http`; every account package), 47 on `ScopedAppDbSpec` and 20 on
`ScopedDbSpec`, 679 examples at once. Their rows were the example's own already (#558's and #566's captures by ids and
searches by a word of the example's own, `Unique` emails, wiki names, series names and page ids), their reads by the
example's contest, round, accounts or values, and none calls the app inside its own `DB.localTx`. What changed is what
examples at once share: `WikiConfirmSpec`'s and `RetireAccountSpec`'s wiki names took a tag the spec kept in a `var`
that `before` set, which an example beside it set again (made in each example now); `OAuthChooserSpec`'s fake
Wikimedia was one object whose profile each sign-in set before its callback read it (a provider of each sign-in's own
now); and two of `ContestHealthPageSpec`'s examples deadlocked in `HealthFixtures.importJob`'s job insert, which runs
again as a deadlock's victim (`PoolTxRunner.write`, as the app's writes do). `RoundsPageReadsSpec`'s update of a
round's job names the subject type. `AccountJoinSpec`'s three examples with another request inside a join's step
(`AnotherRequest`: two of the pool's connections at once) moved unchanged to `AccountJoinLockSpec`, in the serial
group, with the helpers both use in `AccountJoinFixture`; `SerialGroupSpec.OwnRowThreads` no longer lists
`AccountJoinSpec`. The request helpers they share with serial specs (`UsersFilterPages`, `ContestTemplateRequests`,
`LoginControllers`, `PasswordStorageRequests`, `SessionsRequests`) name `AppDbSpecBase`. None is split: the longest
takes about 3 s at once. One fork, from the reports' end times, 48–77 s `-- sequential` → 25–32 s at once (a loaded
host).

**Converted** (`sweep-services`, the second part of `small-sweep`, the test plan of 2026-12-23, §2): the 63 database
specs of `controllers.gallery` (`comments`, `image`, `votes`), `controllers.jobs`, `services` (`diagnostics`,
`distribution`'s and `source`'s left, `images`, `imports`, `jobs`, `oauth`, `round`, `series`), `db.scalikejdbc`
(`platform`, `RoundImageReadParitySpec`), `api`, `graphql` and `views.site` outside the serial group, on
`ScopedAppDbSpec` (29) and `ScopedDbSpec` (34). Most needed only the base: their contests, rounds, accounts, page
ids, series names and job keys were the example's own, their reads by the example's ids (jobs by contest, or by the
round as the subject; comments by round and contest; change log entries by contest), their schedulers inline and
their `DB.localTx` blocks closed before the next request. What changed is the state a spec kept for its examples:
`LargeImageSpec`'s contest, round, juror and first page id, five fields its `setUp` set, now an `Example` each
example makes (`implicit val ex: Example = new Example`, read through accessors of the same names), and its vote and
tile blocks' files and token values of their own; `ImageProxyFileCheckSpec`'s tag of its file names, a field set
before each example, now a value each example takes (`implicit val tag: Tag = newTag()`); `ImageProxyWidthSpec`'s
requests to the fake Wikimedia, a queue of the spec's cleared before each example, now read by the example's file
names (`asked(names)`), its negatives too, as the names are what a request for its files carries; and
`RoundCountsVoteSpec`'s counter of jurors' names, `Unique.next()`. Two specs wrote monument rows of fixed ids
(`MonumentControllerSpec`'s, once per spec; `MonumentCardRegionSpec`'s literals), which their examples at once
upserted as one row and waited on: each example's are a block of its own now (`Unique.monuments`, 9000-9899 and
8000-8099). `ApiRequests`' and `ApiTokenScopeRequests`' self-type names `AppDbSpecBase`, as the serial
`ApiRefusedTokenLogSpec` and `ApiTokenUnknownScopeSpec` mix them in too, and the fixture names of
`LocalImageCacheFileCheckSpec`'s rename are its own (a rename keeps the former title, `image_renames`' key). And
`HealthFixtures.importJob`, which inserted a queued import job with its contest's dedupe key and set it done in one
transaction, commits the two apart, each in a `PoolTxRunner.write` that runs it again as a deadlock's victim, as the app's
enqueue and then a step's write do: two of `ContestHealthSpec`'s examples at once deadlocked on the unique index of
the active jobs' keys (`job_active_dedupe_uidx`), each holding it between its insert and its update (one fork, 2 of
19 examples in a run), and #644's retry of both in one block would, after a committed insert, insert a second job. In the review (#645), `ApiSpec`'s
count of every contest of one long name reads the contest the API created by the id it answered, and
`VoteRatingGuardFixture.rows` reads on the caller's session, so two examples' reads inside their own
`DB.localTx` no longer take a second connection. Left as they are: `ContestSpec`'s `contests.size === 1`, whose
import (`ContestService.importContests`) skips a contest of the same name, year and country anywhere: it holds as no
other spec imports Wiki Loves Earth 2013 in Ukraine; `MapperColumnsSpec`'s map of classes, filled only inside its
one lazy value; and the request helpers of `VoteRatingGuardFixture` and `NavbarMenusPages`, objects that call
`Helpers.route`, which the call check doesn't see (none holds a connection today; a follow-up). No example moved, none needs a lock spec, and none of the specs is
split (the longest, `RoundsJobManageSpec`, has three examples). One fork, from the reports' end times: 52–109 s
`-- sequential` → 40–62 s at once in five alternated pairs (a loaded host). Found later (2026-12-27, #656's CI):
`DeletedFilesSpec`'s "keep the current votes of a file deleted again" deadlocked with another of its examples, whose
file was the next in `vote_aside`'s unique key: the example's move aside waited for that file's entry (the duplicate
check past its own entries not purged yet, db §6.2) while it held the table's AUTO-INC lock, and the other example's
next move aside waited for that lock. The cause was the app's, not the fixture's: two moves aside of any files can
meet so, in production too. **Fixed 2026-12-27 in V132** (`deleted-files-deadlock`): `vote_aside.id` has no
`AUTO_INCREMENT`, and `VoteMovesLockSpec` holds the case. The probe, the spec's 21 examples 100 times in one run with
coverage on, one fork: 1 deadlocked example in 2,100 before (`SHOW ENGINE INNODB STATUS` named the two statements).

**Converted** (`auth-specs-scoped`, the rest of `small-sweep`, the test plan of 2026-12-23, §2; #652): the two audit
specs of the `controllers` package itself, `CoiAuthorizationSpec` (16 examples) and `MutationAuthorizationSpec` (50),
on `ScopedAppDbSpec`. Their rows, reads and log captures were the example's own already. What changed: the four
distribution jobs `MutationAuthorizationSpec` queues named round 1 as their subject (a Cancel wrote round 1's settings
log), and now each names a stopped round of the job's contest; its five large-view votes go through the spec's `call`,
which the held-connection check sees, in place of `Helpers.call`, with the same requests; and `CoiAuthorizationSpec`'s
reads of a round's conflicts jobs name the subject type. Every refusal case and "nothing written" check is unchanged
(104 refusal assertions before and after). One fork, from the reports' end times: 9–13 s `-- sequential` → 5–6 s at
once in three alternated pairs.

**Converted** (`last-specs-scoped`, the test plan of 2026-12-23, §2; #671): 19 of the 22 specs on `DbSpec` and `AppDbSpec`
outside the serial group, 145 examples, among them the ten that left the group with an app of their own on `SharedDbApp`
(`own-app-spike`, `own-app-beside`, §2.7): on `ScopedAppDbSpec` `OAuthRouterSpec`, `GalleryRegionsSpec`,
`DeletedFilePagesSpec`, `ImageProxyControllerSpec`, `ThumbSwitchBackPagesSpec`, `CriteriaOffSpec`,
`RoundEditPageOwnAppSpec`, `StyleSpec`, `ThemeSwitchSpec`, `SharedMessagesSpec`, `ErrorHandlerSpec`, `SignedOutSpec`,
`SupportErrorLogLinesSpec` and `testkit.PageLoadsSpec`; on `ScopedDbSpec` `RoundCountsTaskSpec`,
`DistributeImagesBatchSpec`, `CriteriaResultsSpec`, `ImageDistributorSpec` and `testkit.FixtureIdsSpec`. Their rows were
the example's own already (database-assigned ids, `Unique` emails, tags, page ids and file names, a phase contest's
files by its tag, the contest's own category), and so were their reads and their apps of their own (one an example, or
an `OwnDbApp` the examples share: it forgets every answer at each example's start, and these read none, §2.6). What
examples at once shared: `OAuthRouterSpec`'s fake Google, one object whose profile an example set before its callback
read it (a provider of each app's own now, as `OAuthChooserSpec`'s); `ThumbSwitchBackPagesSpec`'s requests to its local
Wikimedia, a queue cleared before each example and asserted whole, now read by the files of the example's contest
(`asked(c)`, its negative too: a request for any of its files, not only the switched one, would show); and
`StyleSpec`'s filter applied to a request directly (`filter(page)(request).run()`), now through `runChecked`, the
request unchanged. `CriteriaResultsSpec`'s comment named a cleanup before each example that is long gone. No example
moved, none needs a lock spec, and none is split. One fork, from the reports' end times (their files' times: the reports
carry no timestamp), the marker `api.ApiTokenRetiringSpec`: 22–45 s `-- sequential` → 23–27 s at once in three
alternated pairs (a host at a load average of 22–28 on 12 cores). With this, every spec left on `DbSpec` and
`AppDbSpec` is in the serial group (35 and 55; and `ReadOnlyFixtureSpec`'s, on `AppDbSpec`) but three beside it on
`DbSpec`, whose examples share state of the spec's (`VoteGalleryIndexSpec`'s scratch database, `TxRunnerSpec`'s title
suffix, `JobSchedulerSpec`'s schedulers); `ExamplesAtOnceSpec` lists the three and fails any other spec on either base
outside the group. What the end state above still takes is the plan's (§2, `bases-end-state`).

**Converted** (`three-beside`, the test plan of 2026-12-23, §2, `bases-end-state`; #681): the three, on `ScopedDbSpec`,
56 examples at once, none of them `sequential`. What their examples shared is each example's own now:
`VoteGalleryIndexSpec`'s scratch database, one the spec's that each example dropped and made again, is one an example
(`newScratch()`, the names kept to be dropped after the spec), the DDL of examples at once on databases apart, each
`CREATE TABLE ... LIKE` of the shared tables as before; `TxRunnerSpec`'s title suffix, a `var` set before each
example, is a value the example makes (`TxRunnerTitles()`, a class now, with no self-type on a base;
`TxRunnerQuietLogSpec`, in the group, makes its own too); and `JobSchedulerSpec`'s background schedulers, in one
buffer the spec stopped after each example, are stopped by the example that made them (`ownSchedulers`, whose
`Started` the spec's `background` takes, so an example can't make one without it). Its examples wait on their jobs
(`await`, `eventually`); the two whose big job had to outlast a small one by its steps' length (a priority kind's
steps, another contest's turns) hold the big job's last step on a latch until the small one is done
(`CountingHandler.holdLast`: a scheduler that made the small one wait never ends it), since beside other examples an
enqueue may wait for a pool connection longer than the big job's margin, and the hand-back's wait for the next
instance's step is 10 s, not 1. They passed at 4 in flight in ten runs, one shuffled, at a load average of 20–41 on
12 cores, and at 1 in flight (CI's). No example moved, none needs a lock spec,
and every assertion is unchanged. One fork, from the specs' own times after a warm-up spec in the same JVM:
10.0–13.5 s `-- sequential` → 5.5–6.6 s at once in three alternated pairs. With this, every spec on `DbSpec` is in
the serial group, and every one on `AppDbSpec` in it or a `ReadOnlyFixtureSpec`: `ExamplesAtOnceSpec`'s
`OnSequentialBaseBeside` is empty.

**Converted** (`fake-oauth-own`, the test plan of 2026-12-23, §2, `bases-end-state`; #686): `OAuthAcceptSpec`
(19 examples) and `LinkPageProvidersSpec` (10), on `ScopedAppDbSpec` since #676 but `sequential`
(`SequentialExamples`), now with their examples at once. What their examples shared was `FakeOAuth`'s: one fake Google
and one fake Wikimedia, whose profile an example set before its callback read it, and the tag of the examples'
subjects and wiki names, a `var` set before each example. An example that signs in now takes its own
(`oauthApp { implicit app => implicit oauth => … }`, a `FakeOAuth.ExampleOAuth`: its two providers and its tag, which
`controller`, `subj`, `wiki`, `google` and `wikimedia` read), as `OAuthRouterSpec` has a provider of each app's own.
`OAuthControllerSpec` and `AccountHandoverSpec` take the same and stay in the serial group by their lock waits and
threads of their own. Every assertion is unchanged. One fork, from the reports' end times after a serial spec's
(`AccountHandoverSpec`, which runs first): 2.1–2.7 s `-- sequential` → 0.8–1.7 s at once in three alternated pairs
(a load average of 22–29 on 12 cores).

**A spec outside the serial group recounts its own rounds only** (`RoundCountsRecompute.untilClean(round)`,
`runOnce(round)`; not guarded): a recount of every round clears the marks of a round another spec in flight has just
voted on, before that spec reads them (`GroupedListSpec`'s marked files and its reads while a recount is pending,
`RoundCountsTaskSpec`'s dirty round before its ticks). `GroupedListSpec`, `RoundImageVotelessReadersSpec` and
`RoundCountsTaskSpec` recounted every round too, and moved to their own rounds in the same PR (`handler-split`).

**The guard:** `testkit.ExamplesAtOnceSpec` reads the compiled test classes (`testkit.ClassRefs`, as §2.7's guard)
and fails a specs2 spec, a class or an `object`, that runs its examples at once (no call of specs2's `sequential` in
the body of it or of a test class it extends: a constructor, a trait's or an object's initialiser, or an acceptance
spec's `is`; a call in another method, which may never run, doesn't count) without a `parallelReason` of its own or
a base's; one that says `sequential` beside a `parallelReason`
without a reason to keep it; and a reason that isn't a one-line string literal. Its probes
(`testkit.ExamplesAtOnceProbes`, compiled, never run) cover today's bases and a converted one, so a package's PR
switches a base over without changing the guard. `testkit.ExamplesAtOnceRunSpec` holds the build to it: its two
examples wait for each other, and pass only when specs2 runs them at once, as it does without Play's argument.
*Why:* `sequential` was a workaround for examples that collided (the cleanup before each example, fixed ids), not a
need; a spec that keeps it says why, as a serial spec does, and the rest can run their examples at once once their
fixtures allow (the plan's §7).

## 3. Concurrency: lock, invariant and stress tests

**3.1 Lock specs wait on `INNODB_TRX`, never on sleeps.** Hold the lock in one transaction, start
the other on a thread, poll `information_schema.INNODB_TRX` until it shows `LOCK WAIT`, assert
nothing changed, release, assert the outcome; then check that the spec fails without the lock.
Every lock spec waits through `LockWaits` (`services/test/db/scalikejdbc/`), never a copy of its own, and
reads the view through it (`LockWaits.asRoot`): each read starts 120 ms after the JVM's last one
ended (the view's cache keeps a read's rows for 100 ms), the first one 25 ms after the wait starts
at the earliest. Where the example
knows what its waiter must wait for, the wait says so: `rowLockWaits` counts only waits for that
row's primary-key record lock in that mode (not waits on other rows; any transaction's wait on
that row still counts), `waitsFor` only waits for a lock the given holder's transaction holds on
that table. Where it matters which transaction waits, pass the waiter's connection (`of`). The
opposite check, that a held transaction blocks nothing, is `blockedBy` (the holder's connection):
never `lockWait`, which counts any transaction of the server waiting for any lock, InnoDB's own too
(`VoteMovesLockSpec`, `HandlerLocksSpec`: the holder records its connection in its transaction, a
job's held step too).
Details: db §7.6. *Examples:* `CriteriaRateSpec`,
`RoundImageLockSpec`, `WritePathLockSpec`.
*Why:* a sleep is either too short on a slow runner or wastes time on a fast one, and proves
nothing about blocking.

**3.2 Invariant specs.** A spec that writes votes asserts
`RoundImageInvariants.violations(roundId)` (or `all()`) is empty after each scenario (db §9.4).
*Why:* `round_image` must follow every `vote`/`vote_aside` write; the invariant catches a writer
that forgot it, whatever the scenario checked.

**3.3 The stress harness is opt-in.** `db.stress.WritePathStress` (`test/stress/`, a `main`, never
in `sbt test`) for a change to a write path's locks: count deadlocks and invariant breaks, compare
variants in one JVM; its latencies are not production's (db §7.7, performance §2.8).

## 4. Guard, parity and migration specs

**4.1 Guard specs scan the sources.** A rule that can be checked mechanically gets a guard: most
are in `test/security/` (`testOnly security.*`, secure-coding §21), others are `db.*` and
`views.*` specs (db §10, [UI](../ui/practices.md) §8). A guard's allowlist is one entry per file
or action with a reason; a hit is fixed or allowlisted for that one file, never silenced by
widening a pattern (secure-coding header).

**4.1a A spec checks behaviour or a rule, never the text of code** (the maintainer, 2026-12-15). A
spec runs the code (a request through the router, a rendered template, a function's result) or
scans the sources for a rule that holds over all of them, with its allowlist and self-test (4.1,
4.2). It never asserts a copy of a piece of code: a line or expression of a `.scala`,
`.scala.html`, `.js` or `.css` file, or a count of tokens in one. A pattern guard's allowlist
may give a file the number of matches it is allowed (`CategoryOwnershipGuardSpec`,
`SeriesReachGuardSpec`'s budgets): that counts a rule's hits, so a new site in a listed file is
reviewed, and is not a copy of the code. Reading configuration or
migrations as data (the routes files' entries, `SourceScan.routes`, `application.conf` through `ConfigFactory`,
migration SQL) is not code text. *Why:* a text copy breaks on every rewording or reformatting of
correct code, and passes on a change that keeps the line but means something else (another route
beside it, an equal bypass written differently). *Bad:* `must contain("private lazy val
guardedRoutes: Routes = callerRoutes.map(...)")` on `app/api/ApiRouter.scala`. *Good:*
`ApiRouterGuardSpec` sends every method of a set of paths through the router and compares each
answer with the guarded group's or Tapir's; `RawSqlSpec`'s pattern (`createUnsafely(` only in
listed files); `SeriesAdminsSpec`'s "SeriesAdminJdbc's readers", which runs each reader of grants
on a waiting, a revoked, a deleted account's and a retired series' grant, where a scan once
matched the readers' bodies for `$liveJoin`; `NoInlineScriptsSpec`, which allows an inline script
by its file alone and leaves its text to `InlineScriptHashesSpec`'s hashes of the rendered pages.
A stylesheet's rule is checked by its effect: a computed style in Jest with the
stylesheet loaded (`round-header-menu.test.js`, `large-view.test.js`), where jsdom applies only
the `screen` and `all` media and lays nothing out; otherwise a browser test, `emulateMedia` for
forced colours and print (`round-frame.spec.js`), a box's size for layout (`voting.spec.js`'s
J-25).

**4.2 A guard must not pass vacuously** (enforced in the guards §11 names). Each guard needs a
self-test that its scan finds the thing it guards: a known good match in the real sources, and a bad example it
flags. An allowlist guard finds a hit in every file it lists, so an entry the scan no longer sees
fails, and plants a sample of each form its pattern names, each of which must be flagged. A check
that must find nothing (`must beEmpty`, `forall`) has a planted sample that it flags, and the
scan sees a good match in the real sources, so a scan that reads no file fails too. The planted
samples go through the same function as the real scan: each scan is a function of its sources.
*Examples:* `RouteAuthSpec` "be classified by the scan as built (it is not vacuous)",
`LogHygieneSpec` "be found by the scan", `VoteRowLockSpec` (sees `VoteJdbc.rateIn`'s lock by id),
`TestConfigAnonymousSpec` (`env -u NAME` allowed, `-u NAME=x` flagged), `RawHtmlSinksSpec` (a sink
in every reviewed file; each Twirl and DOM form flagged, a vendored file and `Accepts.Html()` not),
`JurorVoteWritesSpec` (sees the voting pages' gated writes; each way around them flagged, a gated
call not).
*Why:* a scan whose pattern no longer matches anything (a renamed method, a moved file) passes
forever.

**4.3 Parity specs for rewritten reads.** A rewritten query passes the old one's spec on the same
data, checked against the old code once, over juror and organizer, binary and rated, with and
without a region and a filter (db §9.3). *Example:* `RoundImageReadParitySpec`. Once production
has run the rewritten read, the old query goes: the parity spec gives way to fixed expectations on
a few rows for each rule its combinations covered (§1.6), as a migration's spec goes once
production has run it (§4.4). *Example:* the old rank queries of `ListPositionSpec` and the
in-memory model of `GroupedListParitySpec` gave way to `JurorListPlacesSpec` and
`GroupedListSpec` (2026-12-18). *Why:* a kept oracle only re-tests history, and its
combinations cost every run (35 s); a fixed place names the rule it shows.

**4.4 Migration specs run on production-like chains.** A migration is tested on a database built
the way production's was, not only on a fresh one: `FlywayUpgradeSpec` (a 9.16.3-built V70
database upgraded by Flyway 13 equals a fresh one). It uses its own databases on the shared
server, dropped after (db §8.4, §9.2). A one-time data migration's spec is deleted once
production has run it; a guard the migration added that the app relies on stays, in its table's
DAO spec (db §8.8). `FlywayUpgradeSpec`'s per-migration checks go when a later release that
migrates is deployed (workflow §7.4). *Why:* B44 passed on fresh databases and could not have
migrated production's history (`docs/plans/2026-11-03-flyway.md` §1).

**4.5 Query plan checks.** `QueryPlanSpec` (`test/plans/`,
[`2026-11-13-query-plan-checks.md`](../plans/2026-11-13-query-plan-checks.md)) checks the juror
statements' query plans on a seeded corner with production-scaled statistics:
`sbt -Dwlxjury.query-plans=true "testOnly plans.QueryPlanSpec"`, about 1 min, in a forked JVM and
MariaDB container (datadir on disk) of its own (`Test / testGrouping`), with no other fork beside it (§8.5). It also checks the vote moves
(`ImageJdbc.moveVotesAside`, `moveVotesBack`, db §7.3a) on a fixture of their own: files in four rounds with three
jurors each and a small `vote_aside`, then an archive and a restore of 1,100 files; every statement EXPLAINed with
the values it ran with in each scenario that ran it (the first of a scenario's runs of it: an archive's first 500
files), its access to `vote` and to `vote_aside` held to the move's own index with round and file
bound (no other round's entries, no scan, no subquery, no list of ids, not the round alone), and its access to
`round_image` in the two move functions (the restore's check of a disqualified file's rows aside) to one lookup of its
primary key, round and file bound, never in a subquery; a scenario without a plan of its own move's statements fails
by name, and so does a restore without a plan of the move back on `round_image`. On the same fixture it checks the locking statements of the jobs
that move or remove votes by their ids (`RoundRebalanceHandler`, `RoundImageCheckHandler`: `PlanScenarios.handlerLocks`
runs their DAO functions on 600 files of a round): `images`, `vote`, `vote_aside`, `criteria_rate` and `round_image`
each by one lookup of the statement's own row, and every function must have left a plan; and the paced prefetch's read
of a round's files given to its jurors (`ThumbPrefetchJdbc.jurorFiles`, `PlanScenarios.prefetchFiles`) as a keyset
step: `round_image` from the cursor by its primary key, `images` by a lookup per file, `vote` by the step's files through
`vote_page_jury_round_uidx` (never the jurors' rows of the whole round), no table read whole. The rules on made-up plans, without a database:
`plans.PlanCheckSpec`, in the default group. Without the property,
`sbt test` and `testOnly` leave it out and say so: it runs where it guards a release, CI's master
pushes, weekly and manual runs and `release/*` PRs (the maintainer, 2026-12-02), and on a PR that can break it: one
that changes its paths or is labelled `query-plans` (the maintainer, 2026-12-23). `ci.yml`'s step "Query plans in this
run?" lists the PR's files (`git diff` against the merge commit's first parent) and runs it when one is under its
paths: the SQL its scenarios run (the DAOs `core/app/db/scalikejdbc/` with `MapperColumns`; `CommentJdbc` and
`CriteriaRate` in `core/app/ua/org/wikimedia/wlx/jury/`; `RoundService` and `distribution/` in
`services/app/services/`, whose distribution its scenario runs), the migrations (`conf/db/migration/`, `db.Migrations`: the schema and indexes), and what its own
database and seed share with the shared one (the tests' pool `HikariTestPool`, its nesting guard `NestedBorrows`,
`SharedTestDb`, `TestDb`, `TestDocker`, `TestDbAddress`, `MigrationScript`, and `test/plans/`). The step's log names
the files that matched; a failed `git diff` or `grep` fails the step rather than leaving the spec out. Of the 200
merges before 2026-12-23 these paths took 71 (37 for the pool, guard, `MapperColumns`, `test/plans/` and migrations
alone), each about a minute longer; #563, which turned master red for 14 merges, was among them. Left out on purpose:
the other services with SQL (the spec doesn't run them) and controllers, and `build.sbt` (its group: a master run's
10.6 leg fails when the spec didn't run, `ci.yml`'s "Query plan summary", which also fails a master, weekly or manual
run's 10.6 leg whose step said not to run it). The label is for a PR that changes its statements from elsewhere (a
service the spec reaches through another, an optimizer setting); it counts from the PR's next push. Outside its group, or on 10.11, it skips and says why;
`testOnly db.*` doesn't include it. Its report: `target/query-plans/summary.md`.

**4.6 The flow module's specs.** The `flow` project (the round pages' flow model, UI practices §3.7) has specs of its
own: no database, no Play, a few seconds (`sbt flow/test`; `sbt test` runs them too). Three of them compare with
files: `RulesSpec` with the findings expected of each model (`flow/src/test/resources/flow/*.findings.tsv`),
`StatsSpec` with the models' comparison (`compare.md`), `ReportSpec` with the reports beside the plans. When a model
changes on purpose, these files are written again with the module's tool (`sbt "flow/runMain flow.FlowTool
expected"` for the first two, `render` for the reports) and their diff is read in review: it is the change of what
the round pages offer. They are pinned to LF (`.gitattributes`), since the specs compare line for line.
`ViewScanSpec` fails on a view folder with no template or no route, so it can't pass by reading nothing (§4.2).
It compares what a link carries only where the URL is written in the link's `href` itself: a template that builds an
address in a def (the lineage links' `snippets/roundLinks`) is matched by route alone, and a controller spec holds what
its links carry (`RoundFilesPageSpec` for Matching files), as the model's rows say.
The round menu's links are addresses `controllers.RoundHeader` builds, not routes its template writes, so the scan
does not look for them in the template (it still reports a route the template writes that the model lacks);
`AsBuiltMenuSpec` holds them to `RoundMenuRule` for every phase and viewer on each page that shows the menu
(`RoundMenu.on`), and the header's buttons to where the header shows them: none on a page no origin names
(`RoundMenu.noOrigin`).
`RoundActionsSpec` has, for each action of a round, the phases, viewers and facts in which it is offered, refused
(with which message key) or hidden, written from the application's function that decides it. The rules O1 and O2
hold both models' buttons to it; `ActionsMatrixSpec` has what they leave: every button is an action's, and the
proposed design shows no button where it would not be done. What today's pages show where it would be refused is
in their expected findings. A missed phase in `RoundActions` is a compile error in the module.

In the application, four specs hold the module to the pages (they need the test database): `RoundPhasesSpec` and
`RoundViewersSpec` for the adapters that give a round its phase and a user their viewer, and the two below.
`RoundPhaseFixtures` (`test/controllers`) makes a contest with an account of each kind (`phaseContest()`) and a
round in any phase (`roundIn(contest, phase)`), as the specs of the round's states make them; a spec of a round page
mixes it in and loops over `flow.Phase.all` rather than building its own rounds (its header says what its rounds
are not: a job there is a row, never run). `RoundActionsParitySpec` compares `RoundActions`' answer, for the
actions whose decision is a function of the application, in every phase and for each account, with that function;
`RoundActionsPagesSpec` opens today's pages for a round of every phase and holds the model's button rows to what
they show (a submit that is disabled with its reason beside it counts as not shown). Some buttons' rows it does
not open, and they are read from their templates (a preview's two forms, root's Abandon); Matching files'
Disqualify and Requalify it opens on the Disqualified tab of rounds it gives a conflict and a disqualified file. Both specs fail if they compared nothing: an action offered in no case, a button found on no page, an
account that opens no page it may. A page rebuilt on `RoundActions` gets its rows checked the same way, and then
has no O1 finding. A rebuilt page's own spec loops over the phases too: `RoundJurorsPageSpec` opens "Jurors and
voting" for a round of every phase from `RoundPhaseFixtures`, as its admin and root, checks which sections and
buttons each phase shows and the reason in a refused button's place, and posts its save as every account.
The round's header, on every page of the round's menu, is a component (§1.5): `views.round.RoundHeaderViewSpec` renders
it from values, with no app and no database, for every phase, viewer, page and the facts its buttons read, its
expectations taken from `flow.RoundMenuRule` and `flow.RoundActions`; a page's spec checks that its `#round-header`
is the rendering of `RoundHeader.load` for the page's user (`RoundActionsPagesSpec`), not the header's cases again.
The view spec proves the rendering, not the rules: their answers are proved by the module's `flow.RoundActionsSpec`
and `flow.RoundMenuRuleSpec`, and the mapping of an account to its viewer by `RoundViewersSpec` and
`RoundMenuParitySpec`.
The navbar is one too: it renders values, its database facts read once by `views.NavbarFacts.load` (main, mainAdmin).
`views.site.NavbarMenusViewSpec` renders its Votes, Comments and Pages menus with no app and no database for each kind
of viewer and the facts they read, its expectations the rules written out in the spec (a juror's menus open only their
own list; the organisers' bar only with others' votes visible), and `views.site.NavbarFactsLoadSpec` what the load
reads for which bar. The page specs (`NavbarMenusReadSpec`,
`NavbarMenusSpec`, the comments specs, `GalleryOrderSpec`) keep the counts the controllers pass, each fact's wiring and
every refusal, not the menus' rendering again.

**4.7 The full-names wart's spec.** `warts.NoQualifiedNameSpec` (the `warts` project, workflow §5.6) compiles
snippets with WartRemover's own compiler run and the wart, and holds the lines it reports to the lines a snippet marks
`// flagged`: written full names in each position flagged once, also where the typer rewrites or moves the code (an
inserted `.apply`, a folded constant, `classOf`, a hoisted qualifier, the arguments of a call with default or repeated
parameters), and an imported name, `_root_`, `views.html`, a package reached by an import, a macro's generated code
and a definition under `@SuppressWarnings(Array("warts.NoQualifiedName"))` left alone. The reports are warnings, as
at `-Dwlxjury.full-names=warn`, through a reporter that keeps one message per point as sbt's does, so that a compiler
warning there cannot hide one. Each example compiles in a temporary folder it deletes afterwards. No database, no
Play, a few seconds (`sbt warts/test`; `sbt test` runs it too, `testOnly` in the root doesn't). It forks, since its compiler reads the test classpath from `java.class.path`.

## 5. Wikimedia, live and high-load tests

**5.1 Tests are anonymous to Wikimedia.** The test config sets `commons.user`/`commons.password`
to `""` with no `${?COMMONS_USER}`; `CommonsLogin.credentials` gives no account in Mode.Test
unless `commons.allowTestLogin`; wlxjury's bots come from `services.imports.AnonymousBots`, and
`AppModule` seeds scalawiki's bot cache with them. The only opt-in is a deliberate manual one with
all three in the forked JVM:
`set Test / javaOptions ++= Seq("-Dcommons.allowTestLogin=true", "-Dcommons.user=…", "-Dcommons.password=…")`.
No spec or CI job sets it, and `build.sbt` doesn't forward it from sbt's command line. How the
bots stay anonymous inside scalawiki, and the one case not covered, is
[integrations](../integrations/practices.md) §1.1. Guards: `TestConfigAnonymousSpec` (the test
config and the workflows/actions pass no `COMMONS_*` / `SCALAWIKI_*` credentials and no secrets
but `GITHUB_TOKEN`), `AnonymousBotsSpec` (the app seeds the bots, and `app/` creates no bot or
`MonumentQuery` with scalawiki's default login). *Why:* a machine with the bot's credentials
logged the bot in from every test JVM, and a changed bot password became a stream of failed
logins on its account (CI plan, "Anonymous Wikimedia access").

**5.2 The `env -u` prefix.** On a machine that has bot credentials, run sbt and Docker by hand as
`env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD <command>`;
`coverage.yml` does the same.

**5.3 Live and high-load tests are behind flags, off by default.** `-Dintegration=true`:
`AppendImagesSpec` "get international images", `ImagesFromListSpec`,
`LocalImageCacheServiceIntegrationSpec`, `MwMonumentListSourceSpec` (uk.wikipedia's monument lists)
(CI weekly, `integration.yml`, anonymous);
`-Ddocker.tests=true`: `LocalImageCacheServiceDockerSpec` (50 downloads); `-Dimport.scale=true`:
`ImportScaleSpec`. `build.sbt` forwards these keys to the forked test JVM, with
`generate.baseline`, `import.latencyMs`, `import.pageSize` and `wlxjury.test.mariadb-image`; the
Gatling flags (`gatling.*`, the stress flags of performance §1.3) go through
`Gatling / javaOptions`. Everything else uses fakes: `FakeCommonsSource`, `FakeWikimedia`,
`FakeMonumentListSource`, mock servers.
- **Refused by default** (enforced, `testkit.LiveWikimedia`; the maintainer, 2026-12-20): a test can't
  reach the live Wikimedia without a fake. What refuses:
  - a test app's Commons, monument lists and category files, for a call the example set no fake for
    (§2.6), on the shared app and on the apps of their own (`testDbAppWith`, a config's `testDbApp`,
    `OwnDbApp`, `ProductionFilters`' apps);
  - a test app's thumbnail downloads from a Wikimedia host (`services.NoLiveThumbnails`, the app's
    `LocalImageCacheService`); a spec's own server on the loopback (`wlxjury.thumbs.wiki-base-url`)
    is reached as before;
  - the test JVM's scalawiki bots of commons and uk.wikipedia (`MwBot.cache`, put there by
    `SharedTestDb.init` before any app seeds its own): `Global.commons`, the app's `MwBot`, scalawiki's
    default calls such as `CampaignList` and the special nominations' monument query, and a
    `new DistributeImages(ImageJdbc)` with a category. A bot's request is answered at once with the API
    error `live-wikimedia-refused`, which scalawiki turns into an `MwException` without a retry (a
    failed request would be retried by its `DslQuery` for about two minutes), and which `MwApi` doesn't
    retry either.

  Each refusal is recorded, and an example scope fails an example that caught one (§2.6): the shared and
  own apps' wrappers, `DbSpec`'s and `RollbackDbSpec`'s examples. Not covered: a spec that builds its own
  `GuiceApplicationBuilder` (`AllowedHostsSpec`, `MigrationOrderSpec`, `ConnectionPoolConfigSpec`,
  `SchemaBaselineSpec`, `LocalImageCacheServiceDockerSpec`) keeps production's sources, and only the
  bots refuse there, without the scope's check; a spec on `AppSpec` without the shared database has no
  scope either; `LocalImageCacheService`s a spec makes itself download from wherever their config says
  (`LocalImageCacheServiceSpec`'s point at the loopback: its own server, or a port nothing listens on).
  Only `-Dintegration=true` or `-Ddocker.tests=true` (`LiveWikimedia.Flags`) let the live sources, bots
  and downloads through: JVM-wide, while the flag is set, for the whole run (the flagged runs carry only
  the live specs above; `SharedWikimediaSpec` skips itself there); anonymous as ever (§5.1).
  `ImportScaleSpec` runs on a fake Commons and needs no live access.
- **The record is kept by scope** (`testkit.RefusalRecord`, the nesting guard's too, §2.4a; the explicit-sessions
  plan's `parallel-specs`), not JVM-wide, so that specs in flight (§8.5) neither fail on each other's refusals nor
  lose their own. Nothing is cleared: a scope sees what is recorded while it is open, never what came before.
  - A refusal on a thread inside a scope (the example's own: the scope marks it, a thread-local stack of scopes)
    reaches that thread's scopes only, the ones it is nested in included.
  - One on a thread outside any scope (Play's dispatchers, which run a request's action; a job's executor; a
    `Future`; an example's thread outside a scope) can't be attributed: it fails every scope open at that moment,
    and the failure names the thread and says that an example running at the same time may have caused it. It is
    still a missing fake, of whichever example made the call. At one spec at a time it is usually the example's own,
    but work an earlier example left running (a job, a `Future`) that is refused once the next example's scope is
    open fails that next example.
  - An example that provokes a refusal on purpose (to test the guard or a page's error) takes it on its own thread
    in `LiveWikimedia.expecting { … }`, which returns the calls refused in it; no scope around it, and no other
    example's, sees them (`SharedWikimediaSpec`). One provoked on another thread can't be taken so.
  `testkit.RefusalRecordSpec` holds the rules on threads of its own, with a record of each example's own.
- **What a spec takes:** one whose request runs an import or a distribution job (jobs run inline) or
  asks Commons on the request's thread takes the fakes it needs, or
  `testDbAppFaking(SharedWikimedia.Fakes.offline)` or `testDbAppWith(services.NoLiveWikimedia.bindings: _*)`
  when it needs nothing back (an empty Commons, no monument lists, empty categories); the users page's
  wiki-account look-up (`Global.commons`) is answered by the account specs' `OfflineWikiAccounts`. On the shared
  app the fakes answer only the keys the example owns (§2.6): a call with a key no running example owns is
  refused as a missing fake, `Fakes.offline` included, so an example owns what its requests ask, also what it
  makes in its body (`SharedWikimedia.own`, `ownPages`: a contest's files, a source named after a database id).

A sweep: the suite under `strace -f -e trace=connect`; a test JVM's `connect()` to a non-loopback address
is a leak (`jsTest`'s `npm ci` reaches the npm registry, which is not a spec). *Why:* a test that relied
on the live Wikimedia passed or failed for reasons nobody controls, and waited on it; no network
flakiness by default, and no load on Wikimedia from every run. The live group by hand:
`sbt -Dintegration=true "testOnly controllers.contest.imports.AppendImagesSpec controllers.contest.imports.ImagesFromListSpec services.images.LocalImageCacheServiceIntegrationSpec services.imports.commons.MwMonumentListSourceSpec"`
(with the direct launcher on Windows the `-D` goes before `-jar`).

**5.4 OAuth providers are faked.** `OAuthControllerSpec`, `OAuthAcceptSpec`, `LinkPageProvidersSpec` and
`AccountHandoverSpec` (`FakeOAuth`: providers of each example's own, `oauthApp`) and `OAuthRouterSpec` (each app's
own) use fake providers;
`ProvidersSpec` runs the real `GoogleProvider` and `WikimediaProvider` against a local fake
server, one per spec; `GoogleIdTokensSpec` checks Google's ID tokens as a value. No spec calls Google or Wikimedia ([integrations](../integrations/practices.md) §3).

**5.5 Mail is mocked.** `play.mailer.mock = yes`; specs read invitation and password links from
`testkit.RecordingMail`.

## 6. What a test asserts

**6.1 Ids, data attributes, roles and visible text; never CSS classes.** Find elements by `id`,
`data-*`, ARIA role or accessible name, and assert text; a class only where the class is the
behaviour (`is-invalid`, `active`), or an icon by its glyph's name (`bi-check-lg`: which icon is
drawn, never its colour). `views.AccessibleText` reads an element as its users get it: `spoken`
(what a screen reader reads: the text without the `aria-hidden` and `hidden` parts, an
`aria-labelledby` or `aria-label` in place of an element's content; markup only, no style sheet),
`shown` (the marks drawn for the eye only) and `glyphs` (the icons drawn); `GalleryByRateViewSpec`
and `LargeViewSideSpec` use them, `AccessibleTextSpec` tests them. *Why:* the Bootstrap 3 → 5 move renamed most classes; tests
on styling broke without any behaviour change (theme-modes invariants). Don't run tests that
merely assert CSS class names (§8.1).

**6.2 No assertion passes when its element is missing.** Select first and assert that it exists
(a count, `must beSome`, `toHaveLength(1)`), then assert on it. Never `forall` over an empty
selection, `if (found) check`, or `must not(contain(x))` on a page that may not have rendered. An absence
comes with a presence that proves the page rendered what it is checked around: the same check
finding the thing on a page that has it (`GalleryByRateViewSpec`: no tally on a rated round's
page, the same rows' binary page showing one per file), or an equality that says both
(`ThemeViewSpec`: a garbage theme cookie's page is the dark cookie's).
*Why:* a renamed id turns such a test green for good.

**6.3 Negative cases.** A permission change has specs for the roles that must be refused and for
other contests' resources (secure-coding §9 "Tests"); a CSRF change has a refused-token case
through `withCsrfApp`.

**6.4 Messages in all four files.** Every message key the app uses is in `conf/messages.en`,
`.fr`, `.uk` and `.ru`, with the same placeholders; the files have the same keys.
`views.texts.MessagesCompletenessSpec` reads keys from `app/` (literal `Messages("…")`, helpers that
take a key, and `dynamicKeys` for keys built at run time). A new helper taking a key, or a key
built in a new way, needs a pattern or an entry there. *Why:* a missing key shows the raw key or
English on one language's pages. UI side: [UI](../ui/practices.md) §1.

**6.5 Errors by key.** A spec of an error page checks the message key's text and that request or
exception text is absent (`ErrorHandlerSpec`, `security.output.ErrorTextSpec`; secure-coding §12).

## 7. Flaky tests

**7.1 A flaky test is a bug.** Find the cause, fix it or skip the example with the reason and a
roadmap or plan entry; never add a retry around an assertion or raise a timeout to hide it.

**7.2 Inject the clock.** Code that measures time takes a clock (`RegionCountCache.now`,
`ImageProxyController`'s file check in `ImageProxyFileCheckSpec`); specs advance it instead of
sleeping. A spec that must measure real time uses `System.nanoTime`, never the wall clock, and
generous bounds. *Why:* a laptop that slept, or a VM clock correction, makes the wall clock leap
during a run, and an age or TTL check then fails or passes at random.

**7.2a Wait for the event, not for a time.** A spec waits on what it waits for: a latch or promise
the awaited code completes (`ProvidersSpec`'s slow endpoint, `CommonsFileCheckSpec`'s blocked
request, `LocalImageCacheServiceSpec`'s `GatedEc`, which holds the service's tasks so an example evicts an
image between a write's start and its move), `eventually` on the state (a job's committed step, `JobScheduler.heldJobs`), a lock wait
(`LockWaits`, §3.1), a job awaited to its end (the job specs' voters vote until it is done), a
direct call of the poll it would wait for (`JobScheduler.poll`), or a timestamp written back by SQL
for an order by time (`CommentsFilterDbSpec`, `RoundJobHoldDbSpec`, `SourcePreviewSpec`'s fill signal). That nothing happened is shown once the work that
could do it is done: the service's tasks run out (`LocalImageCacheServiceSpec`'s `TrackingEc`),
the scheduler let the job go. A lease or a lock timeout that runs on the database's clock (the job
lease's `NOW(3)`, the vote gate's `innodb_lock_wait_timeout`) is backdated by SQL where the example
doesn't test it, and waited out once where it does; two requests that each wait it out go at once
(`RoundCountsVoteSpec`). The vote gate's wait is a setting (`wlxjury.votes.gateWaitSeconds`,
`Round.VoteGateWait`), 1 s in the tests' config (set for the JVM by an app's start and by
`SharedTestDb.init`; another value in a spec's app is JVM-wide, `SharedDbApp.jvmWide`): the examples that
wait it out take a second, and production's 3 s is waited out once (`VotePauseLockSpec`), its value read
from conf/application.conf (`VoteGateWaitSpec`). An example whose vote waits at the gate for a holder it
then releases, and must be answered paused rather than busy, runs at production's wait
(`testkit.GateWait.withGateWait`, serial specs only: `VotePauseLockSpec`, `RoundQuorumJobLockSpec`), so a
slow runner doesn't turn its answer into a timeout.
The job lease is set back by SQL where the example tests it too (`JobSchedulerSpec`): once
the scheduler has let the job go (`heldJobs`), so that the next poll's claim is the event, and a lease left alone
(a dropped job's, not renewed) is read after a heartbeat seen on a job the scheduler holds with no step running.
A sleep in a test handler stands for work, never for a wait.
*Why:* the fixed waits were about 29 s of a run in one fork (plan
[2026-11-30](../plans/2026-11-30-test-framework-evaluation.md) §12), and a sleep long enough for a
slow runner proves nothing a condition doesn't.

**7.3 Windows: paths and temp files.** Compare paths with `/` separators (`LocalImageCacheServiceSpec`,
`a65e165c`); give each spec its own temp directory and don't fail an example on a deletion that
Windows refuses while a file is still open (another process or an unclosed stream holds it);
`deleteOnExit` and the next run clean it. Bind-mounted config files are world-writable on Windows
and MariaDB ignores them: pass server options as flags (`GatlingTestFixture`).

**7.4 Docker.** `TestDocker` fails with "start or restart Docker" if the daemon doesn't answer; a
container left by a killed run is removed by Ryuk.

**7.5 A request is answered before what it touches is read or written.** A route's result (`route(...)`,
a helper's `Future[Result]`) is a Future, and an action built with `withAuthOn` runs on the blocking
pool: await it with `status(x)` before the next read or write of what it touches, or read first and
then send (`RoundJurorsPageSpec`'s stale rating). *Why:* otherwise a "nothing changed" check can run
before the request does, and a database write meant to come after the request (`TestData.setRoundActive`
between two Stops) races with it; one such count failed on CI. Concurrency specs that overlap
requests on purpose (§3.1) are the exception.

## 8. Runtime budget and CI

**8.1 Affected specs first.** Compile, then run the specs of the change (with its negative cases)
through `python scripts/agent-check.py -- …` from Git Bash ([workflow](../workflow/practices.md)
§9.4). Locally, the full suite runs once at a release boundary when required; after a failure,
fix and rerun the affected specs before another full run. Repeat broad tests only for a
shared-code change, unresolved risk, or an explicit clean-release gate. CI runs the full suite on
every PR (§8.3). No local tests for documentation-only changes or for tests that merely assert
CSS class names.

**8.1a Every local run has a time limit.** `agent-check.py` stops the run's whole process tree
after `--timeout` seconds (default 1200 for targeted specs; `--timeout 1800` for the full suite:
about 15 min alone in one fork and up to 19 beside two other runs, 2026-12-10, compile included;
in the default 3 forks the specs take about 7 min, §8.5) and exits 124 with `TIMED OUT after N s`, keeping the
log. `--timeout 0` means none (the CI workflows pass it and rely on each job's
`timeout-minutes`). A 124 is a stalled run, not a failing test: read the log's tail (the last
spec started, a Hikari clock-leap warning) before rerunning, and never raise the limit to hide a
hang (§7.1).
The tree is a Windows Job Object (killed with the script, a hard kill included; `taskkill /T /F`
only if the job can't be made, and the exit line says `tree=job-object` or `tree=taskkill`) or a
POSIX process group (the script's SIGTERM/SIGHUP/SIGINT forwarded to it), so neither a timeout
nor a stopped agent leaves a test JVM behind. On a normal exit, closing the job kills anything
the command left running (an `sbt --client` server, daemons): don't use the script for commands
that start daemons. A run longer than the Bash tool's 600 s foreground limit goes in the
background (workflow §9.5). `scripts/test_agent_check.py` runs in CI (`ci.yml`, its Windows
parts mocked or skipped). The script's `time.monotonic()` is `GetTickCount64()` on Windows
(Python 3.8), which per Microsoft's docs keeps counting in sleep, so a run that slept past the limit is stopped once
the host wakes; Linux's `CLOCK_MONOTONIC` doesn't count a suspend. On Windows it also holds a
keep-awake request while the command runs (`SetThreadExecutionState(ES_CONTINUOUS |
ES_SYSTEM_REQUIRED)` from the waiting thread, released at the end, a timeout or an interrupt;
not the display, which may still sleep; `--allow-sleep` opts out), so idle sleep on battery
doesn't stop a long run; lid and power-button actions and critical-battery hibernation still
can, which is what the timeout and the stress harness's INVALID marking (§8.1b) are for. Agents
never change the machine's power settings.
*Why:* a run whose host went to sleep, or whose spec hung on a lock, held the shared sbt lock and
the laptop's memory all night, with no output to say why; on 2026-11-05 the AC power dropped at
01:15 and the laptop, its lid closed, slept 6 s later on battery.

**8.1b A stress variant the host slept through is INVALID.** `WritePathStress` marks a variant
INVALID (summary and `results.json`: `valid`, `invalidReason`) when its `nanoTime` elapsed time
is more than `stress.seconds + 300`, or HikariCP logged a clock leap or retrograde clock change
during it: its `Thread.sleep` doesn't count the host's sleep, its elapsed time does. Its numbers
are not compared or recorded as results; rerun it (`WallTimeCheckSpec`).

**8.2 sbt runs take a slot of the shared lock** across worktrees and agents
([workflow](../workflow/practices.md) §4.2): as many runs at once as the host's memory and cores
allow (one per 4 cores, 5 GB each), one on a small host, on macOS and on Windows. The full suite
shares the lock, admitted at its forks' memory (`--run-gb 7` for the default 3 forks, §8.5), or
runs alone in 5 forks on a host of 12 or more cores (`--lock --exclusive --run-gb 10`, §8.5); the fixture server (§10.6) takes an ordinary slot admitted as 8 GB (`--run-gb
8`). A benchmark, a load test and the live specs (§5.3) run alone (`agent-check.py --lock
--exclusive`, or the lock taken by hand).

**8.3 CI on every PR.** `ci.yml`: the full sbt suite (in 3 forks, §8.5; a manual run's
`test_forks` input chooses another number, its `specs_in_flight` input the specs at once in each fork,
1 unless set), Jest and `Gatling/compile` on MariaDB 10.6.22 (10.11.14 on
master pushes and weekly), about 10 minutes with the cold compile (16 in one fork), and the
`sbt dependency cache` job, the one job that saves the sbt dependency cache every sbt job restores
(dependencies practices §2.2a); `QueryPlanSpec` only on master pushes, weekly and
manual runs, `release/*` PRs, PRs that change its paths and PRs labelled `query-plans` (§4.5), never in `coverage.yml`; `deployment.yml`: the Python tests and the release
tests; `coverage.yml`: the same suite instrumented (§9); `integration.yml`: the live group
weekly. The check to require on `master` is `CI / sbt test (mariadb:10.6.22)` (CI plan, U8);
coverage is never required. `format.yml`: the `scalafmt` job, `sbt fmtCheck` alone, without a
database or scalawiki, on every PR and master push (workflow §5.5); the maintainer makes it a
required check.

**8.4 Read results by totals and exit code.** A failure-path test may log `[error]`; the totals and
the process's exit code decide. Full logs stay under `target/checks/`.

**8.5 The suite runs in forks.** `Test / testGrouping` (`build.sbt`; the rules in
`project/TestForks.scala`, checked by `deployment.TestForksSpec`) splits the specs, those of the modules too (§1.8e), into N groups, each
a forked JVM with its own MariaDB container (§2.2; at its own address on Linux, §2.2a), and runs the N at once. The forks' heap is set
by the build (`TestForks.ForkHeapMb`, 384m), so a plain `sbt test` is bounded too (without it a fork
gets the JVM's default, a quarter of the memory available to it); a `-Xmx` in `Test / javaOptions`
(a benchmark's, a measurement's) comes after it and wins. 384m is 1.6× the largest heap in use after
a full collection in a full run (241 MB), as fast as 768m, since the Gatling fixture is built in
batches; before, its build held about 0.5 GB and set the heap at 768m (plan §12, "The test forks'
heap" and "The Gatling fixture in batches, the forks' heap in the build"). So a spec keeps what it builds large in
itself, never in an `object` or another JVM-wide value: such a value stays to the fork's end, and every spec after
it runs in what is left. Until 2026-12-23 the class scans of `SerialGroupSpec` and `ExamplesAtOnceSpec`
(`ClassRefs.testClasses`, and the app's classes) held about 120 MB that way (now about 40 and 30 MB while their
spec runs, §2.7's guard's cost). With the forks of a refreshed
durations file, `ImageProxyWidthSpec`, whose image proxy holds about 100 MB for a moment, came after them in one
fork and ran out of heap. Each spec now reads the classes itself, and they go with it:
- **N** is `-Dwlxjury.test.forks=N` on sbt's command line, read when the build loads (not by `set`);
  without it, one fork per 4 cores, at most 3 (3 on a 12-core host, 1 on CI's 4 cores, which sets
  its own: §8.3), and no more than a shared lock slot has room for ("Choosing N", "Recycled forks");
  5 for a run alone on the lock with the room for them on 12 or more cores ("Choosing N"). `-Dwlxjury.test.forks=1` is the one JVM of before, in the same order.
- **The groups** are balanced by the specs' times in `project/test-durations.tsv` (committed;
  seconds per spec from sbt's JUnit reports, `target/test-reports/TEST-*.xml`): longest first, each
  to the group with the least time so far. A spec not there by its full name takes the time of
  the one spec there with the same class name (a spec moved to another package), else the median.
  It is refreshed at each release and after a move of the test tree (and whenever sbt warns that
  it is stale: more than 5 % of the specs in neither name, or entries for specs that no longer
  exist): clear `target/test-reports` (sbt keeps the reports of specs that no longer exist), run
  the full suite in one fork, one spec at a time (`-Dwlxjury.test.forks=1 -Dwlxjury.test.specs-in-flight=1`), then
  `sbt testDurations`, which writes the file from that run's reports, and commit it. Never from a run with specs in
  flight (a local run of 3 forks or more by default, "Specs in flight" below): its reports' times include the
  neighbours' load, and the balance divides the others' times by N again. Or take a master push's CI run instead of
  a local one (CI runs one spec at a time): its `sbt test` job uploads the
  reports (the artifact `test-reports-0-attempt-1`, MariaDB 10.6; `gh run download <run> -n <artifact>`); copy its
  `target/test-reports/TEST-*.xml` into the cleared folder and run `sbt testDurations` (refreshed so 2026-12-30
  from CI run 52754693154 of master `be219f36`, 3 forks on CI's 4 cores: each spec's time there, not one fork's; a PR's own run serves as well when it adds specs).
  **A fork's start in a row:** a report's time is the sum of the spec's examples (for a spec whose examples run
  at once, more than its wall time), so the first examples in a fork carry the fork's start: the JVM's warm-up and
  the database's first statements on its first spec, the shared app's start on its first app spec, 5–30 s each in
  CI. Before committing, look at the first specs of each group in the run (`sbt -Dwlxjury.test.forks=3
  -Dwlxjury.test.specs-in-flight=1 "show Test/testGrouping"` with the file the run had: CI's groups, one spec at a
  time, which a local run's default of 4 in flight would balance otherwise) against their times in earlier master runs where they ran later,
  and give a row the start inflated its time from those runs (the median; for a spec with no such run, its time
  after another app spec in one fork locally), naming the rows in the PR. Left in, such a row counts as a long
  spec and its fork gets less of the rest (2026-12-30: `AuthorNormalizeAuthorizationSpec` 30.2 → 1.8 s,
  `ConnectionPoolConfigSpec` 22.3 → 2.3 s, `RoundFilesStatementsSpec` 13.7 → 1.6 s, `SessionUpgradeWindowSpec` 7.4 →
  2.2 s, `RoundRebalanceJobLockSpec` 6.8 → 4.7 s; 2026-12-23: `ConnectionPoolConfigSpec` 15.5 → 2.3 s,
  `GraphQLApiSpec` 10.3 → 3.8 s, `SeriesAssignSpec` 8.4 → 1.4 s; the refresh before kept three such rows at
  21–22 s, which left the 3 forks 201, 201 and 227 s of the run's times). **A row is not a spec's wall time:** the
  sum of its examples counts the examples run at once one after another and leaves out what the spec does outside
  them. In the 2026-12-30 run the specs whose examples run at once had 1.75–1.84 times their wall time in their
  rows, the others 0.75–0.93 times (each group's rows against its wall time, in the run's two jobs; what they set
  up outside the examples is in no row), and one spec far less: `GatlingSmokeSpec`, 2.4–3.3 s of 36–60 s (its Gatling
  fixture outside the examples). So the balance overweights the first and underweights the second, and the serial group, mostly of the
  second, was 18 % of the file's seconds against 33 % of the forks' wall time (#678; a spec's wall time there is
  the gap between its report's `timestamp` and the one before it in its fork, as sbt stamps a forked spec's report
  when the spec has ended). A stale file only unbalances the forks. The build names no spec but
  `QueryPlanSpec`. sbt logs the groups' expected times at the start, for all the specs, before
  `testOnly`'s filter.
- **The serial group first:** each group runs its specs of the serial group (§2.7) first, one after another,
  then the others; `sbt "show Test/testGrouping"` shows the order. It holds for `test` and a `testOnly` with
  one pattern, not for several patterns (run pattern by pattern) or the munit specs (a block of their own).
- **`testOnly`** filters within the groups: a fork whose group has no selected spec doesn't start,
  so one spec is one JVM, and `testOnly controllers.*` is up to N.
- **One fork, to rerun what a fork did:** `-Dwlxjury.test.forks=1 "testOnly <specs>"` runs them in
  one JVM. A spec that fails only in the full run, beside others, is an order dependency within its
  fork (§2.5): `sbt "show Test/testGrouping"` lists each fork's specs in their order (`fork-<n>`;
  its JVM has `-Dwlxjury.test.fork=<n>`).
- **Another order, to find such a dependency before a merge does:** `-Dwlxjury.test.order=reverse` or
  `=shuffle:<seed>` (a seeded shuffle, the same for the same seed and specs; `TestForks.inForkOrder`) orders
  the specs inside each fork's group, the serial group's and the others each, the serial ones still first;
  unset, they keep sbt's order. A `testOnly` of several patterns runs pattern by pattern, in the order given,
  so the option reorders only the specs within each pattern: such a run also reverses or shuffles the
  patterns' list. Since the cleanup runs once per fork
  (§2.1a), a spec that passes only after another (its fixed unique value inserted first, its whole-table
  count after a cleaning spec) fails in one of these: a change that moves specs off the cleanup runs the
  affected chunks once reversed and once shuffled.
- **Choosing N:** a run takes about 2.5 GB for sbt and about 1.35 GB a fork (its JVM, about 1.0–1.15
  GB resident, and its container, about 0.2–0.6 GB). sbt's JVM is about 4 GB while scalac
  compiles in it, and `Test / trimSbtHeap` (`build.sbt`, `project/SbtHeap.scala`) gives that heap
  back with one full GC after `Test/compile` and before the forks start (`test`, `testOnly`,
  `testQuick`): 1.6–1.8 GB from then on, about 0.2 s. The 2.5 GB counts that, and the Gatling
  smoke fixture's container near the end. A full run of 3 forks that compiled first peaked at
  6.6–7.0 GB at 768m (warm runs at 384m: 5.9–6.1 GB), so it takes its lock slot with `--run-gb 7` (workflow §4.7); the
  [plan](../plans/2026-11-30-test-framework-evaluation.md) §12 has the times and the memory of N = 1
  to 4, and in "Memory of the forks and their containers" what a fork holds and why. The forked
  JVMs run the serial collector with at most two malloc arenas (`build.sbt`), and the containers
  a 64M pool, a 16M redo log and two arenas (§2.2): about 0.5 GB less a fork than G1 and the
  defaults, at the same speed. Without the property, a run that `agent-check.py --lock` admitted
  beside other runs gets no more forks than its slot has room for, one per 1.35 GB above 2.5, at
  least one (`AGENT_CHECK_ADMITTED_GB`; the default 5 GB slot: one, `--run-gb 6`: two, `--run-gb
  7`: three); if that is fewer than the cores give, the run is recycled instead ("Recycled forks":
  the default slot two, `--run-gb 6` three). A run alone on the lock (`--exclusive`, or one slot)
  gets 5 forks on a host of 12 or more cores when its figure has room for them (`--run-gb 10`: 2.5
  + 1.35 × 5 = 9.25; `TestForks.AloneForks`), else the cores' number; a run alone doesn't wait for
  memory, so `agent-check.py` admits it as no more than the memory available then
  (`alone_room`; Linux), and with less than 10 GB it falls back to the cores' number. 5 forks took
  a quiet full run 35–50 s (13–17 %) under 3 forks', at a peak of 6.7–7.3 GB; 6 forks no faster
  (plan §12, "Run levers (2026-12-17)" and "5 forks alone on the lock"). A run without the script
  (CI) gets the cores' number. The full suite in one JVM grew to about 1.75 GB at 768m, so in one fork it takes
  about 4.5 GB after its compile (sbt, the fork, its container and the Gatling fixture's): the
  default slot. An explicit `-Dwlxjury.test.forks=N` always wins and is not capped: the lock still
  counts the run at its `--run-gb`, so a run that names N reserves 2.5 + 1.35 × N GB for it, rounded
  up (`--run-gb 7` for 3).
- **Recycled forks:** a run that is memory-limited, admitted by `agent-check.py --lock` beside other
  runs with a `--run-gb` that has room for fewer forks than the cores give, and without
  `-Dwlxjury.test.forks`, splits the specs into twice as many groups as forks, balanced as above,
  and runs them N at a time (`TestForks.plan`). Each group is a JVM and a container of its own, so
  each JVM runs half as many specs and peaks 125–165 MB lower, and a run is counted at about 1.15 GB
  a fork instead of 1.35 (3 recycled forks peaked at 4.9–5.3 GB in all). N is then one fork per 1.15 GB above 2.5, within the cores'
  number: the default 5 GB slot runs 2 (4 groups), `--run-gb 6` 3 (6 groups). In the same forks
  recycling costs 16–17 % more wall time (3 forks: 352 s against 301–306 s), so a run with the
  memory, a run alone and a run that names N keep one group per fork; for a memory-limited run the
  fork it gains pays for it (`--run-gb 6`: 3 recycled forks 352 s against 2 plain 414 s; the default
  slot's full suite 437 s in 2 recycled forks instead of one fork). On a 4-core host (CI) the cores
  give one fork, so no run there is recycled. `-Dwlxjury.test.recycle=on` or `off` on sbt's command
  line decides instead, for any run (`on` also with `-Dwlxjury.test.forks=N`: 2N groups, N at a
  time); `auto`, or unset, is the rule above. sbt's log line says `recycled: N at a time`. A run
  that names N forks with `on` reserves 2.5 + 1.15 × N GB, rounded up (plan §12, "Recycled forks at
  384m").
- **Specs in flight** (the explicit-sessions plan's `parallel-specs`, `specs-first`; the default decided 2026-12-24,
  `flight-default`): `-Dwlxjury.test.specs-in-flight=N` on sbt's command line, read when the build loads, runs up to
  N specs at once in each fork; `=1` runs each fork's specs one after another. Unset, it is 4 in a local run of 3
  forks or more that isn't recycled, and 1 otherwise: on CI (where `CI` is set, GitHub's runners), in a recycled
  (memory-limited) run and with fewer forks (`TestForks.defaultSpecsInFlight`). In the full-suite A/B 4 in flight
  took 3 forks from 286 to 206 s (−28 %) and 5 forks from 225 to 170 s (−24 %), at peaks of 5.0–5.1 and 7.3–7.4 GB,
  within the figures above; one fork at 8 in flight lost at the forks' 384m heap (GC 18–20 % of its time), and
  CI's cells gained nothing beyond CI's own spread (the
  [test-cost plan](../plans/2026-11-30-test-framework-evaluation.md) §12, "The full-suite A/B of specs in flight").
  An explicit `-Dwlxjury.test.forks=3` (or more) on a small local host gets 4 in flight too, CI's shape, where 4 in
  flight gained nothing; such a run adds `-Dwlxjury.test.specs-in-flight=1` for one spec at a time.
  With more than one in flight the forks are balanced on that model: a fork takes about its serial specs' time,
  which run alone, plus the others' divided by N, so the serial specs are placed first, spread over the forks by
  their own time, and the others after them at their time over N (`TestForks.balance`, `balance-serial`; the
  file's rows carry no fork's start since #585, "A fork's start in a row" above, so the serial specs' times are their
  own); sbt's
  log line gives each group's expected seconds so. Above 1 the build turns on
  `Test / testForkedParallel` and `Test / parallelExecution` (sbt runs a forked JVM's specs at once only with both,
  also at one fork), passes N to the forks, and logs "Specs in flight: N in each fork". sbt's forked runner
  (`sbt.ForkMain`) then runs the JVM's specs on a pool of `Runtime.availableProcessors` threads; the bound is
  `testkit.SpecGate`'s N slots (§2.7's gate), not the JVM's processor count, which `-XX:ActiveProcessorCount` would
  change for the GC, the JIT, the ForkJoin common pool, Play's and Pekko's dispatchers and specs2's defaults too (the
  parallel spike's way). So N is at most the cores' number (the build caps it there and warns): on CI's 4 cores, 4.
  specs2's own pool (`specs2ThreadsNb`, the executor it runs a spec's steps and examples on; specs2's default is the
  cores, at least 4) is set to 2N, at least 4, at every N, the default's 1 too (`TestForks.specs2Threads`): a spec in
  flight holds one of its threads while it waits on its examples, which take another (at 1 specs2 deadlocks); so the
  examples at once are at most these threads less the specs running, 3 at the default and up to 2N - 1 at a fork's
  tail, and the shared pool follows them (§2.4: specs2's threads plus 4, at least 8).
  Not specs2's default: on 12 cores a spec whose examples run at once ran 11 of them against the pool's 8, and each
  one's first read of a mapper's column names (ScalikeJDBC's `SQLSyntaxSupport.columns`, a second connection, §2.4a,
  read before any example since 2026-12-23)
  waited for a pool its neighbours held, until Hikari's 30 s timeout (the plan's `parallel-specs`, package 1).
  `threadsNb` (the examples' own futures) keeps its default. Specs not converted keep their examples one at a time
  (§2.7a) and the serial group runs alone (§2.7); the munit suites run as a block after the specs2 specs. A spec
  that fails only beside others in flight is diagnosed by the explicit-sessions plan's §7 rule, never retried away.
  The Gatling simulations keep one at a time in their JVM (`Gatling / testForkedParallel` off).
- **A fork-safe spec** keeps to its JVM and its container: its own database's tables, temporary
  files of its own, a free port (`new ServerSocket(0)`). One that is not writes a fixed path another
  spec reads, binds a fixed port, or expects another spec to have run before it in its JVM (§2.5).
  Such a spec is made safe: a spec that needs another's state sets it up itself (a group of its
  own is another JVM, which has none of that state), and a spec that needs a resource no other
  spec may use at the same time takes a unique one (a free port, a path of its own). A group of
  its own still runs beside the other forks; only a group weighted N on `ForkedTestGroup`, as
  `QueryPlanSpec`'s is, runs alone.
- **`QueryPlanSpec`'s group** (§4.5) counts as N forks, so it runs alone, before or after the
  others.

*Why:* the examples' own work, one spec after another in one JVM, was three quarters of a full run
(plan §10); the forks run it side by side: 3 forks took a full run from 971 s to 401 s locally and
CI's from 824 s to 454 s, for about 2.7 GB more when nothing is compiled, 10.0 GB in all with a compile first (plan §12;
8.9 GB since the forks' and containers' memory was cut, "Memory of the forks and their containers"; 6.6–7.0 GB since sbt gives its compile's heap back, "sbt's heap after the compile"). One container per fork, not one schema per fork in a
shared container: the lock specs read the whole server's `INNODB_TRX` (`LockWaits`,
`HandlerLocksSpec`), the migration specs create and drop databases of fixed names, and a shared
server would mix the forks' locks and load; a container costs about 4.5 s to start, in parallel with
the others, and 0.25–0.4 GB (plan §12).

**8.6 Profiling a run.** To see where a run's time goes by activity rather than by spec, profile
one full run. Run it alone on the lock (`--exclusive`) and in one fork (`-Dwlxjury.test.forks=1`), so
the timeline is one JVM's. Take three things, none of them part of the default suite:
- **The test MariaDB's statements:** put `-Dwlxjury.test.mariadb-args="--performance-schema=ON
  --performance-schema-digests-size=100000"` on sbt's command line. `build.sbt` forwards it to the
  forks, and every test container gets those server options after the suite's own
  (`db.scalikejdbc.MariaDbProfile`). The shared container of each fork writes these files to
  `target/test-profile/fork-<n>-<start>/`:
  - `SHOW GLOBAL STATUS` at its start, after the migrations and at the end;
  - with the Performance Schema on, `setup_consumers` and `events_statements_summary_by_digest`,
    read as root before the container stops.
  - at the end, each table's rows, data and index bytes (`tables.tsv`, from `information_schema`: InnoDB's
    row counts are estimates) and the data directory's size (`data-dir.txt`, `du -sk`), §2.1a.

  A full run has about 25,000 digests, because the migration specs' scratch schemas count apart, so
  the default table of 20,000 would overflow into its `NULL` row. The Performance Schema adds about
  0.3 GB to the container.
- **The test JVM:** JFR, only for that run, with `set Test / javaOptions ++=
  Seq("-XX:StartFlightRecording=filename=<file>,settings=<jfc>,dumponexit=true,maxsize=0")`. Without
  `maxsize=0` the recording keeps only its last 250 MB. Set `jdk.SocketRead` and `jdk.ThreadSleep` to
  a 0 ms threshold in the `.jfc` to see every round trip to MariaDB and every fixed sleep (about
  2 million and 0.4 million events, 0.8 GB).
- **The processes' CPU:** sample `utime`/`stime` every few seconds for the fork (by thread,
  `/proc/<pid>/task/*/stat`), for sbt, and for the containers (their cgroups' `cpu.stat`).

- **The shared pool's peak:** `-Dwlxjury.test.pool-peak=true` on sbt's command line (forwarded to the forks;
  `db.scalikejdbc.PoolPeak`) samples the shared pool every 10 ms (HikariCP's active connections and the threads
  waiting for one) and adds the peaks to `target/test-profile/pool-fork-<n>.txt` (a line a run) and the fork's log at
  its end: for sizing the pool with specs in flight (§2.4, §8.5). With it the specs' pools also count the connections
  held by kind of thread (specs2's, each of the app's dispatchers), the peak of their sum with each holder's thread and
  where it borrowed, the borrows that waited 5 ms or more and the longest, and the seconds from the pool's start to the
  fork's end. `-Dwlxjury.test.pool-size=N` (off by default) sets the shared pool's size instead of the rule
  (`SharedTestDb.sharedPoolSize`), to measure another one.

These tools add about 8 % to the run. The plan's §12, "Where the run's time goes", has the method
and what one run found.

## 9. Coverage

**9.1 What it measures.** scoverage (statements, branches) for Scala, V8 for Jest (`coverage.yml`,
job summary by `scripts/coverage-summary.py`; locally `sbt coverage test coverageAggregate`, one report of
the application and its modules, then a new session before any benchmark or `dist`). It measures what runs, not what is asserted: a line
run by a test without an assertion on its result counts as covered. Twirl templates are not
measured (generated code is excluded; the hand-written `web/app/views/bs/` helpers are); the vendored,
patched gallery (`unitegallery.js`, `ug-theme-tiles.js`) and `jquery.hotkeys`, `jquery.raty` are
outside Jest's `collectCoverageFrom`. The gallery's patches are asserted instead, by
`unitegallery-patches.test.js`: each patch has a test that fails when the patch is reverted
([vendor doc](../vendor/unitegallery.md) §2, §4). Its tests load the files with `eval`, which V8
coverage doesn't count. A one-off measurement (2026-11-04) put the theme at 86.2 % of lines and
82.4 % of branches, with every wlxjury line covered. The theme is about a quarter ours, so it
stays excluded.

**9.2 The baseline** (`4a861818`, run [41649422116](https://github.com/UkrainianWiki/wlxjury/actions/runs/41649422116)):
Scala **89.87 %** statements, **85.84 %** branches; JS **96.76 %** lines, **91.39 %** branches;
1,902 Scala examples, 253 Jest tests. Scala moves by about a tenth between runs (timing-dependent
scheduler paths): read smaller differences as noise.

**9.3 How to use it.** Read the report for the files a change touched: an uncovered branch there
is a missing test case. No minimum is enforced yet (a threshold a few points under a stable
baseline is a later decision, CI plan), so the gallery batch changed no threshold. With its 28
tests, Jest counts 281 tests at 96.76 % of lines and 91.39 % of branches (2026-11-04, local; the
vendored files excluded, as in the baseline).

**9.4 Story coverage.** Line coverage says which lines ran, not which flows a juror or an organizer
can rely on. [stories.md](stories.md) lists what each role does, a story per row with an ID
(`J-` juror, `O-` organizer, `A-` admin, `R-` root, `S-` system or security, two digits; never
reused, a retired one marked *(retired)*), its juror guide section, and *Part:* in Notes while
the tests show only some of it. Tests cite stories:

- **Playwright:** the native tag, on a test or a `describe` (which covers its tests):
  `test('…', { tag: ['@J-21', '@J-24'] }, async (…) => …)`; `npx playwright test --grep @J-21`
  runs a story's tests. The `storyLabels` fixture turns the tags into the Allure report's labels
  (§10.10) and fails a test whose tag the catalogue lacks.
- **Scala:** the ID in brackets in an example's or a `should` block's name, the block covering its
  examples: `"a juror's own votes [J-27]" should { … }`, munit `test("[J-02] …")`. No Allure
  adapter exists for specs2 or munit; the name reaches sbt's JUnit XML unchanged.
- **Which Scala specs:** the story-level ones only, those that drive a request through the
  router or a Play app (or the controller with its database) for a catalogue flow: most of
  `test/controllers/` and the request-level ones of `test/views/` and `test/security/`, about 40
  files, one tag per block where possible. *Not tagged:* `test/db/`, `test/services/`,
  `test/ua/`, `test/stress/`, `test/gatling/`, template-rendering view specs, parity specs, the
  source-scan guards (`RawSqlSpec`, `LogHygieneSpec` …), form-mapping unit specs and Jest. *Why:*
  a unit test shows a rule, not a story; tagging ~2,000 examples would make the matrix noisy and
  the tags churn with every refactor. A story whose only tests are service specs says so in Notes.

`scripts/story-coverage.py` (standard library only; a step of `ci.yml` after the tests, in one
matrix leg, and locally `python scripts/story-coverage.py`) reads the catalogue, the tags in
`browser-test/tests/*.js` and the bracketed IDs in `test/**/*.scala` and each module's
`<module>/test/`, and writes the matrix (story, state, browser tests, Scala specs) to stdout, `target/story-coverage.md` and the job's
summary. **It fails** on: an ID the catalogue lacks or retired, in any test, a `fixme` or skipped
one too; a malformed ID (`J-7`, `X-01`, `j-01`, `J01`) in a tag, a Scala name or a catalogue
row; a tag string not attached to a test's or a describe's `tag` option; a Scala ID outside its
`[..]` group (`J-27]`, `[J-27`; string data shaped like an ID, `"S-10"`, counts too: build
such a value instead); a duplicate row; a guide section link without its `#anchor`, and
a guide or Notes link to a missing file, heading or explicit `<a id="…">` (headings and ids in a
code block or an HTML comment are none, as `scripts/docs-links.py` reads them); and a vacuous run: no tag in either layer, or
a raw count of the quoted tags (`'@J-21'`, comments included) and of the `[J-27` groups in the
Scala code (comments left out; a type parameter such as `[A1]` is no ID) that differs from
what it parsed (§4.2; `--self-test` runs each case on
`scripts/testdata/story-coverage/`). **It reports, without failing:** the uncovered stories by
role, those cited by one layer only, the tests in `test.fixme`/`test.skip` (not counted), and
the guide's sections no story links, by their slug or by an `<a id>` on the id lines right above
the heading, which `scripts/docs-links.py` requires on topic pages (drift). States: *covered* (cited, no *Part:*), *partly
covered* (cited, with *Part:*), *uncovered*. It is static: a tag says a test cites the story, not
that the test asserts the whole outcome (reviewers check a new tag against the sentence) or that
it passed (the Allure report, §10.10). A guard (`RouteAuthSpec`'s scan) shows a rule, not a
story, and carries no tag.

**9.5 Where the numbers show.** Three places, all from the one Coverage run:

- **The run summary** of `coverage.yml` (`scripts/coverage-summary.py`), with the reports as
  artifacts.
- **A PR comment**, one per PR, updated in place on every Coverage run (found by the hidden
  marker `<!-- wlxjury-coverage-comment -->`): Scala statements and branches, JS lines and
  branches, the change against the latest successful Coverage run on the PR's base branch ("no
  base run" when there is none, e.g. its summaries expired after 90 days), and a link to the run.
  The Coverage job writes `coverage-summary.json` (`coverage-summary.py --json`) as the artifact
  `coverage-summary-attempt-N`; `coverage-comment.yml`, a `workflow_run` workflow, reads it with
  `scripts/coverage_comment.py`. That workflow is the only one with a write right on PRs
  (`pull-requests: write`, for the comment; its `actions: read`, for the artifacts, only reads;
  `master-red.yml` writes issues, workflow §6.6),
  so it never checks out or runs the PR's code: it checks out only its script, at the default
  branch, and refuses a summary that isn't exactly the format (known keys, a 40-hex SHA equal to
  the run's head, the run's PR, percentages from 0 to 100) or can't be decoded at all, and a run
  that isn't a PR from this repository (fork PRs get no comment). Its tests, hostile input
  included, are `scripts/test_coverage_reports.py`, a step of `coverage.yml`. A `workflow_run`
  workflow runs only from the default branch, so the comment starts once the workflow is on
  `master`.

  **What the two columns measure.** The PR column is measured on GitHub's test merge commit of
  the PR into its base (a `pull_request` run checks that out), labelled with the PR's head SHA.
  The base column comes from the base branch's latest successful Coverage run: for `master`, a
  push run on that commit; for a stacked base (another PR's branch), the
  lower PR's own `pull_request` run, which measured *its* merge commit into the branch below it.
  So in a stack the change is between two merge commits, not between two branch heads. A run
  without a summary, e.g. of a PR branch whose `coverage.yml` predates this step, is skipped with
  "the run has no coverage summary", and as a base it counts as "no base run".
- **Coveralls** ([coveralls.io](https://coveralls.io/github/UkrainianWiki/wlxjury)), once
  enabled: the history per branch and per-file line coverage. `coverage.yml` sends both
  reports in one build with `coverallsapp/github-action` (scoverage's Cobertura XML and Jest's
  lcov, their paths made relative to the repository by `scripts/coveralls-paths.py`),
  authenticated by the job's read-only `GITHUB_TOKEN` (enough for a public repository, on pushes
  and on PRs; no `COVERALLS_REPO_TOKEN`). The step is skipped unless the repository variable
  `COVERALLS_ENABLED` is `true`, and `continue-on-error` keeps a Coveralls failure from failing
  the job. **What Coveralls receives:** each measured file's path, per-line hit counts and
  branch counts, and an MD5 digest of the file (not its text: Coveralls shows the source by
  fetching the public file from GitHub), plus the commit's SHA, branch, subject line and its
  author's and committer's names and e-mail addresses, and the run's id and URL. On a PR run
  the commit reported is GitHub's test merge commit (what the run checked out), not the PR's
  head. Nothing from `target/` but the two reports; no secret but `GITHUB_TOKEN`. **Turning
  Coveralls on adds a third party that keeps this data** (per-file coverage history and the
  commits' names and e-mail addresses), under Coveralls' own terms and retention.

  **To turn it on** (the user's steps): sign in at coveralls.io with GitHub; add the
  repository `UkrainianWiki/wlxjury` (the organisation may first have to approve the Coveralls
  app under its third-party access settings); leave Coveralls' own PR comments off (its
  "Leave comments?" setting, which also needs the `@coveralls` user invited), since the comment
  above already shows the totals; then set the variable: repository Settings → Secrets and
  variables → Actions → Variables → `COVERALLS_ENABLED` = `true`. The next push to `master` or
  PR run uploads. To turn it off, delete the variable or set it to anything else.

## 10. Browser tests

`browser-test/`: `@playwright/test` (JavaScript, its own `package.json` and lockfile, outside
`javascript-test/` so that Jest doesn't collect its specs) against the `UiShotsServer` fixture,
in **one build of each engine: the one the pinned Playwright bundles** (1.64.1: Chromium 156,
Firefox 157, WebKit 27.2). *Why Playwright Test rather than the Python Playwright of
`ui-shots.py`:* projects per engine, sign-in projects as dependencies, traces and screenshots on
failure, and an HTML report come with it; Node is already in CI for Jest. What each spec covers:
[browser-tests.md](browser-tests.md).

**What is supported, tested and linted** are three different things. *Supported* is the policy
([UI](../ui/practices.md) §6.1, §6.1a): the current and previous majors of Chromium-based
browsers, Firefox and Safari, and the floor Chrome 109 and Firefox 115. *Tested in a browser* is
only the current Playwright build of each engine. *Linted* is the whole supported range
(`.browserslistrc`; `npm --prefix javascript-test run lint`, a step of `ci.yml`'s job). Older
versions are not run and not planned, so they have only the lint, which can't see rendering or
behaviour differences, or a feature a polyfill or a fallback covers.

**10.1 What runs.** `playwright.config.js` has a project per engine (`chromium`, `firefox`,
`webkit`), each depending on its sign-in project (`setup-<engine>`, `tests/auth.setup.js`), which
signs in through the login form once per role (juror, organizer, admin, root) and saves the
session to `target/browser-test/auth/<engine>-<role>.json`. A test takes a role with
`test.use({ role: 'juror' })`, or opens another session with `contextAs(role)`. Screenshots run
only when asked for. The specs, one by one: [browser-tests.md](browser-tests.md).

**10.2 Every page passes** (`lib/fixtures.js`, for every context of every test). Images and
videos from `upload.wikimedia.org` and this host's `/wikipedia/commons/thumb/` get a placeholder
PNG; a request to any other host, lookalikes included, is refused and fails the test. A CSP
violation (of the enforced policy, or of the report-only one, "(report only)": the own-gallery
plan's G-7), a console error, an uncaught page error, a response of 400 or more or a failed request
fails it, listed by page (a request the page cancelled by leaving, or the guard refused, is
reported as such). A test that opens a 403 or 404 page on purpose says so with
`diagnostics.expectStatus(403)`, for the page's own document only. The only other allowances:
Firefox's console line for a font download a navigation cancelled, its line for an image whose
data stopped short ("Image corrupt or truncated"), checked after the test and accepted only for the
guard's placeholder on a page whose top frame began a navigation after the image's latest request
and within 0.5 s of the line, before or after it (`FIREFOX_IMAGE_CUT`: a test that leaves a gallery while thumbnails
arrive; Firefox writes none for a body the server cut short or garbled), U22's page error in the
two tests that leave a gallery by a POST, in Firefox only, and, in WebKit only, what it reports of
the report-only policy that isn't the page's: each `<select>`'s own inner styles as a style
attribute (a select of the page, and those jQuery's feature tests create), its console line for
each report-only style violation (the event is the check), its notice that a report-only
policy without `report-to` has no effect, and the `<style>` Playwright puts in the page for its
screenshot at each test's end (`WEBKIT_REPORT_ONLY`, `isReportOnlyNotice`; Chromium and Firefox
report none of them). The route doesn't see WebSockets; the
`websocket` event reports one to another host. In local WebKit runs on Windows an init script
(`noMediaSources`) removes the pages' media sources (the original URL stays in `data-wlx-src`).
*Why:* WebKit's media player there fetches from Commons past the routes, and a webm keeps the
load event from firing. The fixture runs with the production CSP, CSRF checked on POSTs, and its
image proxy fetching from a stub in its JVM, never from Commons (`-Dui.csp=production
-Dui.csrf=on -Dui.images=stub`, `fixture-server.mjs`). It refreshes a session's `last_seen` once a
day, not every 5 minutes (`-Dwlxjury.session.touchMinutes=1440`): a refresh in the middle of a
test changes the HttpOnly session cookie, which keeps Chromium from restoring a page from its
back/forward cache ([browser-tests.md](browser-tests.md#back-after-a-vote-which-engine-catches-a-dropped-no-store)).
The guides' screenshots use a docs image
mode: [browser-tests.md](browser-tests.md#opt-in-screenshots).

**10.3 Back after a vote, without routes.** The Back checks run in a second browser per worker
(`routelessAs`): no routes, other hosts sent to a proxy that isn't there (`127.0.0.1:9`; this host
bypasses it), and Chromium (its full build) with its back/forward cache. *Why:* any Playwright
route turns the HTTP cache off, and Playwright starts Chromium with
`--disable-back-forward-cache`, so a page Back brings back is always loaded again and the checks
would pass without `no-store`. The guard's listeners still report every other host.
`guards.spec.js` checks that the proxy refuses an image, an https `fetch` and a `wss://`
WebSocket, with each engine's error (`lib/proxy-errors.js`). **The texts differ by platform**: a
local Windows run doesn't prove CI's Linux ones; `npm run check:proxy-errors` checks the patterns
against both, and a new text comes from a CI log. Which engine catches a dropped `no-store`:
[browser-tests.md](browser-tests.md#back-after-a-vote-which-engine-catches-a-dropped-no-store).

**10.4 Sharing a server.** Each engine votes as its own juror and each voting test changes the
file's vote, so the three engines can run at once against one server and a rerun votes again.
The jurors per engine: [browser-tests.md](browser-tests.md#jurors-and-fixture-data). A page that
reloads itself when a background job ends (`job-status.js`: the Rounds page, a round's review and
jurors pages) changes under a test while a spec in another worker runs a job in its contest. So the specs that set
rounds up, whose fills, distributions and source changes are jobs (`review`, `round-form-back`, `round-menu`'s admin
tests, `source-apply`, `rating`, `criteria-form` and `cut-picker`), do so in a contest of their own, the **round setup
contest** (`UiShotsServer`'s `roundSetup`, `fixture.roundSetup`: the fixture's files of two monuments; a rated round
of every file, scored by its two jurors, a previous round for a cut and the round a new one leaves out; those two
jurors, whom the specs give their rounds to and no spec signs in as; a rater per engine, who signs in to vote; its own
organizer, and its own admin, the role `roundSetupAdmin`; not in the guides' screenshot mode, where these specs skip),
never in the fixture's contest. A new spec that saves a round, gives one out or applies a change of its files does so
there too. The fixture contest's Rounds page and its rounds' pages then change only under a test of their own, and a
test that works on them after their load (opens menus, measures, scans: `pages.spec.js`'s tour,
`rounds-filter.spec.js`, `organizer.spec.js`, `round-layout.spec.js`'s 320 px test, which lost its `page.evaluate` to
such a reload, "Execution context was destroyed", while the specs set rounds up there) reads them as they are, and
`round-frame.spec.js` reads each tab's bar of rounds once. `phone-menus.spec.js` takes the round icons contest's
Rounds page, as root, which no spec writes to. A test that must work on the round setup contest's Rounds page after
its load (`review.spec.js`'s A-28, which opens a row's menu, and its step 3 check, which measures a cell) calls
`holdJobPolls(page or context)` (`lib/actions.js`) before opening it: the job polls get the server's answer with an
ended job still running, so the page stays as loaded. A held answer asks for the next poll in a minute, so a held page
polls once after its load, and a test waits for that poll before it leaves the page (`heldPollsIn`): WebKit reports a
fetch the page drops by leaving it as "Fetch API cannot load … due to access control checks", a console error that
Playwright's WebKit driver raises as a page error (`rounds-filter.spec.js`'s Rounds pages, CI, 2026-12-19). Never in a
test that waits for a job to end. A
`waitForLoadState` doesn't help: the reload comes after the load, when the first poll sees the job ended. A test that
waits for its own job to end waits on the page as it is, for the page's own reload or for where the job leads (a
distribute from the review: the round's statistics), and opens no page meanwhile (`source-apply.spec.js`'s
`afterJob`, `matched` of `review.spec.js` and `round-menu.spec.js`). The fixture server's pages poll a job every
500 ms, not every 3 s (`-Djobs.statusPollInterval=500ms`, `fixture-server.mjs`), so that wait is short. A `page.goto` in a loop cancels that reload
when the two meet, and Firefox reports such a cancel as `<unknown error>` or `NS_ERROR_FAILURE` instead of
`NS_BINDING_ABORTED` once the response has begun, a failed request for §10.2 (CI, 2026-12-18). A page that polls
no job (a juror's gallery, the statistics), or one without script (`criteria-form.spec.js`'s tests without script),
navigates nowhere by itself: a reload loop there is safe. A request a page makes after its load is the same: the
statistics page asks for its links' counts (`roundstat-counts.js`), and a test waits for them before it opens
another page (`statCountsIn` in `lib/actions.js`, also at the end of `signIn`, where an organizer lands on the
statistics). A contest's bar
of rounds grows with its rounds (the round setup contest's with every run), so its round pages' header sits lower: a
test that reads something below the header in the window (`round-frame.spec.js`'s help tooltip, which ran out of a
700 px window and read as covered while other specs added rounds to the fixture contest) first gives it room. Where a page lands after its load is read once (`wholeInWindow` in `gallery-back.spec.js`), not with
`toBeInViewport`, which retries and so passes a scroll that arrives late or misses why one stopped short
(`file-anchor.js`'s scroll inherited the root's smooth `scroll-behavior`, WebKit, CI, 2026-12-19).

**10.5 Accessibility.** In Chromium each page of the tour gets an axe-core scan (WCAG 2.1 A and
AA rules; axe is injected from `node_modules` by `@axe-core/playwright`, never a CDN); its
findings go to `target/browser-test/a11y/<page>.json` and the test's attachments (CI: the
`accessibility-report` artifact). A serious or critical finding fails the test unless the spec's
`KNOWN` list has its rule for that page, pointing to its triage entry ([UI](../ui/practices.md)
§9): the same rule on another page fails. An entry whose rule has no serious or critical
finding on its page fails as stale, and one naming no page of the tour fails too
(`lib/a11y-triage.js`; `npm run check:a11y-triage` tests both while the list is empty). So only
a finding that shows on every run is triaged; an intermittent one (a fading tooltip or menu, a
page still loading) is fixed instead, since its entry would make the test flaky. The list is
empty since U19 and U20 were found gone (2026-12-10).

**10.6 Run it locally** (Git Bash; Docker running; Python 3, since `start` takes a slot of the
shared sbt lock itself, [workflow](../workflow/practices.md) §4.2):

```bash
cd browser-test
npm ci
npx playwright install chromium firefox webkit   # once per Playwright version; never two at once
env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD node fixture-server.mjs start
npx playwright test                          # the three engines; or --project=firefox
npx playwright test tests/voting.spec.js --project=webkit --headed
npx playwright show-report ../target/browser-test/report
NO_UPDATE_NOTIFIER=1 npm run report   # the Allure report, checked (§10.10)
node fixture-server.mjs stop
```

`start` compiles, starts `Test/runMain gatling.setup.UiShotsServer` in the background (log:
`target/ui-shots/server-browser-test.log`), returns when `server.json` answers, and reuses a
server that already answers. Outside CI it runs sbt through `scripts/agent-check.py --lock
--run-gb 8`: an ordinary slot of the lock, admitted as a run of 8 GB, held until `stop` (the
script's lines, such as a wait for a slot, in `target/ui-shots/server-lock.log`; `FIXTURE_TIMEOUT`,
default 7200 s, stops a server left running; `PYTHON` names the Python 3 if `python3`, or `python`
on Windows, isn't it; the slot's owner is `AGENT_CHECK_OWNER`, else `fixture-server@<folder>`).
sbt runs, and the fixture servers and Playwright runs of other worktrees, go beside it when memory
allows. Ctrl+C during `start`, or its deadline, stops what it started and gives the slot back;
`start`, and `ui-shots.py --start-server`, refuse while `server.pid` names an earlier start of
the checkout that still runs;
`stop` also stops a start that was cut short (a live `server.pid` without `server.json`; on
Linux only a process that is verifiably this checkout's start, elsewhere through the stop file
alone) and
clears a `server.json` whose server was killed. On CI (`CI` set and not `0`, `false`, `no` or
`off`) each job is alone on its runner and sbt starts without the lock. Stop a server started by `ui-shots.py` first: it lacks
`-Dui.csrf=on`, `-Dui.images=stub`, `-Dwlxjury.session.touchMinutes=1440` and `-Djobs.statusPollInterval=500ms`. Flags: `--project=<engine>`, `--headed`, `--debug`,
`-g <title>`, `--trace on`; `WLX_CHROMIUM_BFCACHE=off` runs the routeless Chromium without its
back/forward cache (U23). A failed test keeps its trace and screenshot under
`target/browser-test/results/` (`npx playwright show-trace <zip>`); the routeless browser's pages
have no trace. Delete `target/browser-test/` when done.

**With Linux's fonts:** `node linux-fonts.mjs <Playwright arguments>` runs the tests in the
official Playwright image of the version in `package-lock.json` (pinned by digest, Ubuntu 24.04 as
CI's runners) with DejaVu Sans as `system-ui`, against the fixture server on the host
(`host.docker.internal`); `LINUX_FONTS=image` keeps the image's own fonts. *Why:* Ubuntu draws
text wider than Windows, so a width test can pass on Windows and fail on CI. On a Linux host the
results in `target/browser-test/` are root's.

```bash
node linux-fonts.mjs tests/navbar.spec.js -g "one line"                     # the three engines
node linux-fonts.mjs tests/navbar.spec.js -g "one line" --project=chromium
```

**10.7 Adding a test.** A spec under `browser-test/tests/` imports `test` and `expect` from
`lib/fixtures.js` (never from `@playwright/test`, which has no guards), takes a role, finds
elements by role and accessible name, label or text (`getByRole`, `getByLabel`, `getByText`;
an id or `data-*` attribute where the page has no name, as raty's stars), and asserts that an
element exists before asserting on it (`one()` in `lib/actions.js`, §6.2). Waits are Playwright's
auto-waiting `expect`s, `waitForURL`, and `waitForRequest`/`waitForResponse` on a named request,
never `waitForTimeout` or `networkidle`. A click or `check()` inside a collapsible waits for its
opening to end (`openCollapse` in `lib/actions.js`, `show` on the panel): while it opens, the panel
clips and scrolls its content, which moves between the press and the release (A-42's "did not
change its state"). Never assert inside an `if` on whether an element is there (it passes when
the element is missing, §6.2), never select by CSS class (§6.1), and take the base URL from
`server.json`. A check of what the browser keeps between pages (Back, caches)
uses `routelessAs` (§10.3). Keep it to what only a browser shows: a template's output belongs in
a view spec, a script's logic in Jest (§1.1). A test of a flow in [stories.md](stories.md)
carries its story tag (`{ tag: '@J-21' }`, §9.4); a new user-visible flow gets a story first. A
test of the harness itself (the guards' self-tests) needs none. Add the spec's row to
[browser-tests.md](browser-tests.md).

**10.8 CI** (`.github/workflows/browser.yml`, its actions pinned by SHA): one job per engine in
parallel on every PR and on pushes to the integration branches, `fail-fast: false`; not a
required check yet. The fixture's dump (`data/cache`, keyed as `GatlingDbCache.cacheKey`) is
saved right after the fixture starts, so a failed test run still keeps it; Playwright's browser is
cached by the lockfile's hash. A stacked PR's first runs are cold: a run reads only its own
branch's and its base branch's caches. The start step has its own 25-minute timeout. Traces,
screenshots, the HTML report and the server's log are uploaded on a failure or a cancellation;
the accessibility report and each engine's Allure results always. The `report` job merges them
(§10.10); its failure fails no engine's job.

**10.9 Times.** Which engines run per PR is decided from **GitHub's job duration** of each
engine's job (its summary shows the fixture start and the tests), not from local times. The
compile is most of each job: one compiling job sharing `target/` is the first saving, before
dropping an engine from PRs.

**10.10 The Allure report.** `allure-playwright` writes each test's result to
`target/browser-test/allure-results/`, labelled with its engine, tags and stories (§9.4).
`npm run report` (from `browser-test/`; `NO_UPDATE_NOTIFIER=1` keeps npm's notice out) runs
`allure generate` (Allure Report 3, `allurerc.mjs`) and then the check, and builds **one HTML
file**, `target/browser-test/allure-report/index.html`, that opens without a server. Results
accumulate until `target/browser-test/` is deleted.

- **The allure2 plugin, not Awesome.** *Why:* Awesome, Allure 3's default report, hard-codes
  Google Analytics with no opt-out (upstream: allure3#476, PR #784); the allure2 plugin honours
  `ALLURE_NO_ANALYTICS`, set to `true` in `allurerc.mjs` and in the report job's env. **Recheck
  on every Allure update:** the plugin's analytics switch, and that the check still passes.
- **The check** (`allure-offline.mjs`) fails a report that loads anything from another host
  (a Google Analytics loader, a script, stylesheet, image, frame, media or `url()`) or is no
  report at all; else it puts a Content-Security-Policy `<meta>` first in `<head>`
  (`default-src 'none'`, `base-uri` left out since the report sets its own `<base>`), so the
  browser refuses any other host even if a later Allure adds one. `npm run report:selftest`
  checks it. *Why:* no report is used or uploaded unchecked.
- **Traces** are attachments; the report's CSP blocks the hosted trace viewer, so a trace is
  neither sent to `trace.playwright.dev` nor viewable in the report. Download it (or the
  `browser-failures-<engine>-attempt-<n>` artifact) and open it with `npx playwright show-trace`.
- **CI:** the `report` job merges each engine's latest attempt and uploads
  `allure-report-attempt-<n>` (14 days). **Pages:** `pages.yml` (master pushes only) rebuilds the
  report from the engines' results after `scripts/allure-public-filter.py` has deleted every
  attachment but the failure screenshots (traces, videos, logs), drops the stack traces, cuts
  failure messages to their first line, removes the `host` label, checks it with
  `allure-offline.mjs`, and publishes it with the Scala coverage HTML and an index page. Test
  names, steps and screenshots are public there; the fixture's data is synthetic or public Commons
  data (plan [`2026-11-04-story-coverage.md`](../plans/2026-11-04-story-coverage.md) §4.5).
- **History:** a JSONL file (`historyPath`, the last 30 runs by `historyLimit`) in the Actions
  cache, appended only on pushes to the branches `browser.yml` runs on push, so a PR's report shows
  trends against its base without adding to them. A cache unused for seven days is evicted: the
  trend restarts, no result is lost.
- **Not in it yet:** the Scala specs (`ci.yml` is another workflow; their IDs are in the matrix,
  §9.4).

## 11. Guards

| Rule | Enforced by | State |
|---|---|---|
| 1.4 a spec on the database extends a `testkit` base | `testkit.SpecBasesSpec` (a scan of `test/`'s class headers, with its self-test and an allowance per file with a reason, empty) | enforced |
| 1.4a a spec's own members private; none unused | `testkit.SpecMembersSpec` (with its self-test); `-Wunused:privates` as an error in Test (`build.sbt`) | enforced |
| 1.8d the sources read through `SourceScan`, from the build's list of modules; the routes through `SourceScan.routes` | `security.SourceScanSpec`, `RouteAuthSpec` (as many routes as the router has) | enforced |
| 1.8e a module's own specs need nothing above it, and start no application | the compiler; `testkit.ModuleTestsSpec` | enforced; that a spec could go lower: review |
| 2.1b a `ReadOnlyFixtureSpec`'s examples write nothing and clean nothing | its write check before and after each example (`testkit.WriteCheck`) and `SharedTestDb.refusingCleanups`, with `WriteCheckSpec`'s self-test | enforced per spec |
| 2.7 a spec that uses a serial-only facility is in the serial group; a marked spec uses one or is listed with why | `testkit.SerialGroupSpec` (the compiled test classes' references, with its self-tests and probes; `Unseen` holds the specs with what the scan can't see) | enforced |
| 2.7 a spec of the serial group runs alone in its JVM with specs in flight | `testkit.SpecGateSpec` (the gate's rules; probe specs through specs2's runner and the gated framework, at once) | enforced |
| 2.7a a specs2 spec says `sequential`, or why its examples may run at once; the build drops Play's `sequential true` | `testkit.ExamplesAtOnceSpec` (the compiled test classes, with its probes), `testkit.ExamplesAtOnceRunSpec` | enforced |
| 2.4 the pool belongs to Play's app; the tests' own pool is HikariCP | `ConnectionPoolConfigSpec` | enforced |
| 2.4a no second connection inside a session of the runner or an example's transaction | `HikariTestPool` at run time (every spec on the shared pool), with `NestingGuardSpec`'s self-test; every mapper's column names read before the examples: `MapperColumnsSpec` (the list against the compiled classes) | enforced in the tests; work handed to another thread not caught |
| 2.4a an example of a `ScopedAppDbSpec` calls the app holding no connection, also through a helper object or an action it applies itself | `ScopedAppDbSpec.call`, `runChecked` and `applyChecked` at run time, with `HeldConnectionCallSpec`; no request through Play's `Helpers` in the tests: the wart `warts.NoHelpersRequest` (`build.sbt`, with `NoHelpersRequestSpec`); no action applied to a request directly in a class on `ScopedAppDbSpec`: the wart `warts.NoDirectActionCall` (with `NoDirectActionCallSpec`) | enforced on the converted base; off with `-Dwlxjury.full-names=off` |
| 3.1 lock specs fail without the lock | each lock spec's own "without the lock" check (db §7.6) | enforced per spec |
| 3.2 `round_image` invariants | `RoundImageInvariants` in the write specs | enforced |
| 4.1a no assertion on the text of code | review (the checklist's line) | review; no spec in §12 asserts it now |
| 4.2 guards not vacuous | a self-test in `RouteAuthSpec`, `LogHygieneSpec`, `RoleValuesSpec`, `VoteRowLockSpec`, `TestConfigAnonymousSpec`, `SessionDefaultsSpec`, `SpecBasesSpec`, and in `RawHtmlSinksSpec`, `RawSqlSpec`, `ErrorTextSpec`, `ExportsSpec`, `CategoryOwnershipGuardSpec`, `RoundArgIdsSpec`, `StructuralWritesSpec`, `SeriesReachGuardSpec` (a hit in every listed file, a planted sample of each form flagged); `JurorVoteWritesSpec` (its list is empty: the scan sees the voting pages' gated calls, each ungated form planted) | enforced in the guards named; a new guard by review (the checklist's line) |
| 4.4 production-like chains | `FlywayUpgradeSpec` | enforced |
| 5.1 anonymous Wikimedia, no credentials in workflows | `TestConfigAnonymousSpec`, `AnonymousBotsSpec` | enforced |
| 5.3 live specs off by default | `skipAllUnless` / `skipped` in each live spec | enforced per spec |
| 6.1 no CSS-class assertions | review | planned: a scan of `test/` and `javascript-test/` for class selectors, with an allowlist of classes that are the behaviour (`is-invalid`, `active`; Jest's `show`, `collapsed`, `tomselected`, `loading`) |
| 6.2 no assertion on a missing element | review; `one()` in `browser-test/lib/actions.js` | review; the browser tests' helper requires exactly one match |
| 6.4 messages in all four files | `views.texts.MessagesCompletenessSpec` | enforced |
| 8.3 formatted sources (workflow §5.5) | `sbt fmtCheck`; CI's `scalafmt` job (`format.yml`) | enforced |
| 9 coverage | `coverage.yml` (report only) | enforced as a report; no minimum (planned after a stable baseline) |
| 9.5 the PR comment reads its artifact as validated data, never the PR's code | `scripts/test_coverage_reports.py` (a step of `coverage.yml`); review of `coverage-comment.yml` | enforced for the parser; the workflow by review |
| 9.4 story IDs known, guide anchors exist | `scripts/story-coverage.py` in `ci.yml` (with its `--self-test`); the `storyLabels` fixture in each browser test | enforced |
| 9.4 uncovered stories | the script's summary (`target/story-coverage.md`, the job's summary) | a report; no minimum until the catalogue has settled |
| 10.10 Allure report per run | `browser.yml`'s `report` job | enforced as a report (advisory: it fails no engine's job) |
| 10.10 no analytics, nothing from another host in the report | `allure-offline.mjs` in `npm run report` (the report job, before the upload), with its self-test; `ALLURE_NO_ANALYTICS` | enforced in the report job; recheck on every Allure update |
| 10 browser tests, one current build per engine | `browser.yml`: a job per engine (Chromium, Firefox, WebKit) on every PR | enforced in CI once the job runs; not yet a required check |
| 10 the supported range (previous majors, the floor) | the compatibility lint (`.browserslistrc`; `ci.yml`'s job), with its self-test (`lint:selftest`) | enforced for our scripts' APIs and the CSS features caniuse lists; nothing runs in those versions |
| 10.2 zero CSP violations, console errors, failed requests, other hosts per page | `browser-test/lib/fixtures.js` (every test); its self-tests in `guards.spec.js` | enforced in CI once the job runs; not yet a required check |
| 10.3 Back after a vote | `voting.spec.js` in the routeless browser | enforced in Firefox once the job runs; in Chromium U23 asserted instead; WebKit can't show it (manual in Safari) |
| 10.5 accessibility | axe-core per page of `pages.spec.js` (Chromium) | enforced in CI once the job runs, for serious and critical findings not triaged for that page; the rest a report; not yet a required check |
| 7.2 no wall-clock waits in specs | review | planned |

## 12. Where the code doesn't follow these yet (for triage)

Ids continue the dependencies doc's T1–T4.

- **T7 (7.2, 7.2a):** fixed waits on the database's clock.
  *Done 2026-12-30 (scheduler-own-jobs):* `JobSchedulerSpec`'s lease set back by SQL, not waited out.
  *Done 2026-12-30 (vote-gate-wait):* the vote gate's wait a setting, 1 s in the tests' config
  (`RoundCountsVoteSpec`, `RoundRatingChangeSpec`), production's 3 s waited out once
  (`VotePauseLockSpec`); `SourcePreviewSpec`'s fill-signal examples set their timestamps back by SQL
  instead of sleeping.
- **fixed-ids (1.9a):** the compiler refuses the fixed-id paths since the explicit-sessions plan's
  `db-assigned-ids` guard (`createContests(10)`, `adminContestAt`, `createFiles(1L to 8L)` and
  `phaseContest(plain = true)` removed, `insertContest` without an id, `AuthzCast`'s `tag` required);
  review still checks literal emails and unique keys written to the database, "no such" ids below
  1,000,000, direct DAO calls with an id and the whole-table statements (§2.1a: scoped since
  `cleanup-per-fork`, or the spec cleans before each example, `CleanTablesEachExample`).
  `TimestampDefaultsMigrationSpec`'s scratch databases `v86_explicit` / `v86_implicit` keep fixed values, its own: no
  other spec reads them (`SerialGroupSpec.Beside`, §2.7). (The job scheduler's specs are on the database's ids since
  `scheduler-own-jobs`: their jobs' contests and dedupe keys are the example's own, §2.7.)
