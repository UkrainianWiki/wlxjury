# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository. It holds the essentials; the details are in the docs listed under "Where the details are".

## Project

WLX Jury Tool is a Play Framework (Scala) web application for image selection and rating in Wiki Loves Monuments and Wiki Loves Earth photo contests. Jurors browse images, rate/select them across configurable rounds, and organizers manage contests and view aggregated results. Images are fetched from Wikimedia Commons.

## Rules that are never broken

- **Authorization:** every action is built with a `SecuredController` builder (`withAuth`, `withAuthOn`, `withAuthJson`, `withAuthForm`) and a contest-, round- or role-scoped permission, or is on the public list. A permission change has negative tests: another contest's admin, an organizer, a juror, an inactive membership, signed out. Never weaken authorization because another account has the expected role ([secure-coding](docs/security/secure-coding.md) §9, §10).
- **Contest switching:** only page GETs switch the session's contest (`Secured.isPageRequest`). A check against a resource's contest (round, job, comment) runs as the user in that contest via `Secured.inContest`, never by switching on a POST or poll.
- **Own votes:** a juror sees only their own votes (`GalleryService.viewerRounds` / `mayViewRound` / `viewAs`); others' only for `User.canViewOrgInfo`, and only of a juror of the round (otherwise 404).
- **CSRF:** every state change is a POST with the CSRF token (forms: `@csrfField()`; scripts: the `Csrf-Token` header from `data-csrf-token`); a GET handler changes nothing; no `+ nocsrf` route (secure-coding §11).
- **Errors:** users see message keys and a logged reference (`views.html.errorPage`, JSON `{error, reference}`), never request or exception text. A missing resource is a 404, never a `.get` on a lookup of a request-supplied id (secure-coding §12). Message keys are in all four `conf/messages.*` files.
- **No personal data in logs:** log lines identify accounts by id, never an email, name, password, token or a whole `User` (secure-coding §13).
- **No personal data or local paths in the repository:** files, commit messages and identities carry no names of people, account names, personal addresses, home folders or local paths of a checkout or worktree; write repository-relative paths and `{placeholder}` names. The hooks (`git config core.hooksPath .githooks`) and CI run `scripts/check-private-strings.py`; a hit is fixed, never bypassed ([CONTRIBUTING.md](CONTRIBUTING.md#private-strings)).
- **Security changes:** before changing authentication, sessions, roles or accounts, SQL, views or JavaScript, config or deployment, exports or logging, read [secure-coding.md](docs/security/secure-coding.md); review with [review-checklist.md](docs/security/review-checklist.md); run `testOnly security.*` (`SignedOutSpec` needs Docker). A guard hit, also one after a merge, is fixed or allowlisted for that one file (or action) with a reason, never silenced by widening a pattern. [register.md](docs/security/register.md) is updated in the same commit as a fix.
- **Merges, not rebases:** review fixes are new commits; newer master comes in by `git merge origin/master`. No `--amend`, rebase or force push on a pushed branch; no `--no-verify`. Commit only your own paths (`git commit -- <paths>`), with the message from a file (`git commit -F`) ([workflow](docs/workflow/practices.md) §5, §6).
- **Review before merge:** every change is a PR to `master` with one theme, reviewed (workflow §2.1), and merged by a maintainer with "Squash and merge" once CI is green (§6.2, §6.6). The practices doc a change affects is updated in the same PR (§8.1).
- **Review threads before merge:** every review thread, CodeRabbit's or a person's, gets a reply on the thread (the fixing `<commit>`, or one of workflow §3.1's classes) and is resolved; real points go to the builder. If CodeRabbit posted nothing (rate limit), don't wait for it: our own review stays the gate. The `master` ruleset blocks a merge while a thread is unresolved (workflow §3.4).
- **sbt and test JVMs run in the slots of one lock,** across all worktrees: the shared lock `.sbt-jvm.lock` in the folder that holds the repository and its worktrees, taken by `python scripts/agent-check.py --lock`, which admits a run when a slot is free and memory allows it (one slot per 4 cores and 5 GB; one run at a time on a small host, on macOS and on Windows). The full suite shares the lock, as a run of its test forks' memory (`--run-gb 7` for the default 3 forks; beside other runs the build gives a run only the forks its `--run-gb` has room for; alone on the lock, `--lock --exclusive --run-gb 10`, it gets 5 on 12 or more cores when 10 GB are available, testing §8.5); the fixture server takes a slot as 8 GB (`--run-gb 8`). A benchmark, a load test, the live specs and a run that writes what other worktrees read (scalawiki's `publishLocal`, `sbt Docker/publishLocal`) run alone: `--lock --exclusive`. A held slot is waited for; `agent-check.py` itself removes a slot whose owner is verifiably gone on this host (its pid and its command's process group or job ended) and says so; a `LOCK OWNER GONE`, `STALE LOCK` or `LOCK WITHOUT OWNER` it reports is reported to the user, and an agent never removes a slot by hand (workflow §4.2).

## Build, run and test

### Running the application

```bash
sbt run          # Start with auto-reloading on HTTP requests
sbt ~run         # Start with triggered background recompilation
```

Requires environment variables: `WLXJURY_DB_HOST`, `WLXJURY_DB`, `WLXJURY_DB_USER`, `WLXJURY_DB_PASSWORD`. Pending migrations: `sbt -Ddb.default.migration.auto=true run` applies them at start; without it the app refuses to start while one is pending (`db.Migrations`). Database, scalawiki and first-account setup: [DEV.md](DEV.md).

### Testing

```bash
sbt test:compile                                      # Compile all tests
sbt test                                              # Run all tests
sbt "testOnly db.scalikejdbc.round.RoundSpec"         # Run a single test class
sbt "testOnly db.scalikejdbc.*"                       # Run all DB tests
sbt "services/testOnly services.jobs.*"               # One module's specs, compiled without the pages and the root's
```

- Tests start MariaDB 10.6 with Testcontainers (Docker); no manual DB setup. Test configuration: `test/resources/application.conf` (jobs run inline, the CSRF filter is off; `testkit.CsrfTestApp.withCsrfApp` re-enables it).
- **Where a spec goes:** in the lowest module that compiles it, its package unchanged: `core/test/` (the domain, no shared database), `services/test/` (services, jobs, DAOs, the database harness), `accounts-password/test/` and `accounts-email/test/` (the hasher; the mailer and Google), else `test/` (whatever starts the app, requests, pages, `web-auth`, `api`, `graphql`, `web`, the guards). The root's `test` and `testOnly` run all of them but `warts`' (`test` runs those too; alone: `warts/testOnly`) ([testing](docs/testing/practices.md) §1.8e).
- **Isolation:** pure DAO specs roll back (`AutoRollbackDb`, `dbTest`); anything through a service, `autoSession` or a Play app commits, since `autoSession` reads only committed data. The tables are emptied once per fork, not per example: an example reads and asserts on its own rows (its contest, rounds, accounts, page ids from `testkit.Unique`), never a whole table; a spec whose point is the whole table mixes in `testkit.CleanTablesEachExample` with its reason ([testing](docs/testing/practices.md) §2.1a). A spec extends the shared bases of the package `testkit` (`DbSpec`, `AppDbSpec`, `AppSpec`) where they fit ([testing](docs/testing/practices.md) §1.4). A spec that uses `running(app)` calls `SharedTestDb.reregisterDefault()` in a `finally` ([testing](docs/testing/practices.md) §2).
- **Forks:** the specs run in N forked JVMs at once, each with its own MariaDB container, in groups balanced by `project/test-durations.tsv`: `-Dwlxjury.test.forks=N` on sbt's command line, else one per 4 cores, at most 3 (5 for a run alone on the lock with `--run-gb 10` on 12 or more cores); `=1` is a single JVM. A local run of 3 forks or more runs 4 specs at a time in each fork (`-Dwlxjury.test.specs-in-flight=N`; `=1` one at a time), CI and a recycled run one, within the same memory figures. A spec keeps to its JVM and container: no fixed paths or ports shared with another spec, nothing another spec must have run first (testing §8.5).
- **Tests are anonymous to Wikimedia:** the test config sets `commons.user` and `commons.password` to `""`, and no spec or workflow passes `COMMONS_*` / `SCALAWIKI_*` credentials. On a machine that has bot credentials, prefix sbt and Docker runs with `env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD`. Specs that read live Wikimedia run only with `-Dintegration=true` or `-Ddocker.tests=true` (testing §5); a test app without a fake can't reach it: its sources, thumbnail downloads and scalawiki bots refuse (`testkit.LiveWikimedia`; what isn't covered: testing §5.3). `QueryPlanSpec` (its own MariaDB on disk) runs only with `-Dwlxjury.query-plans=true` (testing §4.5).
- **What to run:** start with the affected specs, including negative authorization cases for permission changes; the full suite once at the release boundary when required; no tests for documentation-only changes (testing §8.1).

### Running checks as an agent

Run checks through `python scripts/agent-check.py -- COMMAND`: it saves full output under `target/checks/`, prints a bounded summary, preserves the exit code, stops a stalled run after `--timeout` (default 1200 s, exit 124) and takes a slot of the sbt lock with `--lock` (the whole lock, for a run that must be alone, with `--lock --exclusive`). Run a check longer than the Bash tool's 600 s foreground limit with `run_in_background`. Details (the lock's slots and their `owner` files, time limits, waits, models and effort): [workflow](docs/workflow/practices.md) §4.2 and §9, [testing](docs/testing/practices.md) §8.1a.

Format Scala with `sbt fmt` (`sbt fmtCheck` checks; `.scalafmt.conf`, workflow §5.5), in the same locked sbt run as the compile. Compile changed Scala/tests before a costly run. Where `python` isn't installed (current Linux distributions), run the scripts with `python3`. On Linux and macOS run sbt itself:

```bash
python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' 'Test/compile' 'testOnly controllers.contest.ContestFilesPageSpec'
```

A fresh worktree's first `Test/compile` can come from the shared compile cache: add `-Dwlxjury.remote-cache=<the .sbt-remote-cache folder beside the lock>` and run `pullRemoteCache` before the compile and `pushRemoteCache` after it (it writes only a missing entry, atomically, so it takes an ordinary slot: §4.2's exception); off by default, a hit only on the same JDK and tree (workflow §4.8).

On Windows use UTF-8 and the direct sbt launcher, since `sbt.bat` can strip quotes from `set ... Seq(...)` commands. Run it from Git Bash (the Bash tool): Windows PowerShell 5.1 splits `-Dfile.encoding=UTF-8` at the dot and drops the inner double quotes of the `set` argument when passing them to a native program.

```bash
python scripts/agent-check.py --lock -- java -Xmx3g -Dfile.encoding=UTF-8 -jar 'C:/Program Files (x86)/sbt/bin/sbt-launch.jar' 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' 'Test/compile' 'testOnly controllers.contest.ContestFilesPageSpec'
# the full suite, with the longer limit
python scripts/agent-check.py --lock --run-gb 7 --timeout 1800 -- java -Xmx3g -Dfile.encoding=UTF-8 -jar 'C:/Program Files (x86)/sbt/bin/sbt-launch.jar' 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' 'test'
```

`-Xmx3g` is sbt's own heap, where scalac runs; a fresh worktree's first `Test/compile` needs about 3 GB (1536m ran out). The process is then about 4 GB, until the build gives the compile's heap back before the test forks start (`Test / trimSbtHeap`: about 1.6–1.8 GB from then on); plus about 1.35 GB a test fork (its JVM, whose 384m heap the build sets (`TestForks.ForkHeapMb`; a `-Xmx` in `Test / javaOptions` overrides it), about 1.0–1.15 GB resident, and its MariaDB, about 0.2–0.6 GB): check about 5 GB of free RAM first for a few specs or the full suite in one fork, 7 GB for the full suite in the default 3, 10 GB for the full suite alone on the lock in 5 (`--lock --exclusive --run-gb 10`, 12 or more cores), and give the full suite that figure as `--run-gb`; a run that names `-Dwlxjury.test.forks=N` reserves 2.5 + 1.35 × N GB, rounded up, since the build caps only the default (workflow §4.7).

### Changelog entries as an agent

A changelog entry is one short user-facing line per change (a few words, no implementation details); see [CONTRIBUTING.md](CONTRIBUTING.md), "Changelog entries". Add it as a fragment file `changes/unreleased/<branch-name>.md` ([format](changes/unreleased/README.md)); never edit CHANGELOG.md's Unreleased (CI's `changelog fragments` check fails), only a release commit folds fragments in.

### Plans and decisions as an agent

- A plan or design (anything the maintainer will decide on, or with open questions) is committed to `docs/plans/YYYY-MM-DD-<topic>.md` on a branch, with a PR (a draft while undecided), as soon as it is written; decisions are recorded in that file when made. Before starting a planned feature, check its plan is in `docs/plans`; if not, recover it first (from git branches, from the session transcripts the agent tool keeps, e.g. Claude Code's `~/.claude/projects/<project>/*.jsonl`, or ask the maintainer).
- Runbooks, analysis outputs and review reports that must not be public go to the maintainer's durable local work folder outside the repository (ask if it is not known), not a temp directory, and never with a local path written into the repository.
- Session scratchpads and temp directories hold only files that can be regenerated. A plan, hand-off note or PR body never points at a scratchpad path.

### Front-end work as an agent

Work on a template, a script or CSS consults the Modern Web Guidance skill first: `.claude/skills/modern-web-guidance` (Claude Code) and `.agents/skills/modern-web-guidance` (Codex), one pinned copy (CLI `modern-web-guidance@1.0.2`, never `@latest`; telemetry off with `DISABLE_TELEMETRY=1` in `.claude/settings.json` and `.codex/config.toml`). Apply a guide only inside the browser floor or with its fallback, review with [ui/review-checklist.md](docs/ui/review-checklist.md), and end the PR with the skill's "Modern Web Guidance" note. Copied guide text or code is credited with a source link and a NOTICE entry; updating the skill is deliberate (the checklist's "Updating the skill").

### Performance tests (Gatling)

```bash
sbt gatlingAll                                                  # All simulations, RoundDistribution first
sbt "Gatling/testOnly gatling.simulations.VotingSimulation"     # One simulation
```

The simulations compile in the `Gatling` configuration (`sbt Gatling/compile`, which both commands run first), not in `Test/compile`. The simulations, the fixture and its cache, stress flags, JVM settings and results: [performance](docs/performance/practices.md) §1. Never benchmark in an sbt session where `coverage` is on (performance §2.3).

### Building the release

```bash
sbt dist    # The release ZIP, target/universal/wlxjury-<version>.zip (Universal / packageBin)
```

The ZIP is the only release artifact; `wlxjury-release` deploys it ([deployment.md](docs/deployment.md)).

### Looking Up Library Sources

**Before searching the web for any library API** (ScalikeJDBC, Testcontainers, Play, Pekko, etc.), check `target/dep-sources/` first — it contains extracted `.scala`/`.java` source files for all dependencies.

```bash
# One-time setup (re-run after adding new dependencies):
sbt extractDepSources

# Then search directly — much faster than web search:
# grep -r "class MariaDBContainer" target/dep-sources/
# grep -r "def withinTxSession" target/dep-sources/
```

Layout: `target/dep-sources/<org>/<artifact-name>-<version>/` — e.g.:
- `target/dep-sources/org.testcontainers/testcontainers-1.x.x/`
- `target/dep-sources/com.dimafeng/testcontainers-scala-core_2.13-0.41.0/`
- `target/dep-sources/org.scalikejdbc/scalikejdbc_2.13-4.3.2/`
- `target/dep-sources/com.typesafe.play/play_2.13-3.0.7/`

If `target/dep-sources/` is empty or missing, run `sbt extractDepSources` once.

ScalikeJDBC on GitHub: https://github.com/scalikejdbc/scalikejdbc — local jars: `~/.ivy2/cache/org.scalikejdbc/scalikejdbc_3/srcs/`. scalawiki is read at its pinned commit ([integrations](docs/integrations/practices.md) §2.2).

## Architecture

### Tech stack

- **Java 21** baseline (`-release:21` / `--release 21`; no older Java, [dependencies](docs/dependencies/practices.md) §1.2a)
- **Play Framework 3.0** (Scala 3.9, the long-term-support line; `warts/` alone is Scala 2.13; Netty server — Pekko HTTP server disabled)
- **ScalikeJDBC 4.3** with ORM (`CRUDMapper`) for database access
- **MariaDB** with **Flyway** 13 (Community) migrations (`conf/db/migration/default/`, V files only), run by `db.Migrations` (the app at start, `SharedTestDb`, migration specs)
- **Tapir 1.11** for the REST API, served under `/api` by Tapir's Play interpreter
- **Authentication** is the app's own: session cookie and `Secured` (no pac4j)
- **scalawiki** (internal library) for Wikimedia Commons integration

### Layer structure

```
core/app/              # The sbt module `core`: no requests, pages, HTTP clients or bcrypt (security.data.CoreModuleSpec)
  ua/org/wikimedia/wlx/jury/ # Domain model (case classes): Image, Vote, ContestJury,
                       #   Round, User, Comment, CriteriaRate, ImageWithRating
  db/                  # Repository interfaces (ImageRepo, RoundRepo), Migrations
  db/scalikejdbc/      # Repository implementations using ScalikeJDBC CRUDMapper
  db/scalikejdbc/rewrite/ # ImageDbNew: newer query builder for image queries
  controllers/, services/ # Only the values stored in a row: Theme, Style, FeatureFlag, WikiTitle, RoundJobKinds, …
services/app/          # The sbt module `services`, on core: no requests, pages, routes or Guice modules (security.data.ServicesModuleSpec)
  services/            # Business logic (ContestService, RoundService, ImageService, etc.), jobs, imports, sign-in providers
  controllers/, graphql/, views/ # Only what the services use or make: Global (thumbnail sizes and URLs), VoteFilter, ListOrder, …
  ua/org/wikimedia/wlx/jury/cmd/ # The distribution's filters
web-auth/app/          # The sbt module `web-auth`, on services: requests and sessions, but no pages, routes or Play filters (security.access.WebAuthModuleSpec)
  controllers/         # Secured (the session's user, permissions, denials), SessionLifetime, the page's colour set
  modules/             # Execution contexts, request timing, the session lifetime's filter
api/app/api/           # The sbt module `api`, on web-auth: the Tapir REST endpoints and their caller (ApiAuth), no pages (security.access.ApiModulesSpec)
graphql/app/graphql/   # The sbt module `graphql`, on api: the Sangria schema, its queries and limits, GraphQLController; no pages
web/                   # The sbt module `web`, on web-auth and flow: the pages; nothing of the APIs (security.access.WebModuleSpec)
  app/controllers/     # Play MVC controllers (extend SecuredController)
  app/views/           # Twirl templates
  conf/web.routes      # The pages' routes, included by conf/routes after /api
accounts-password/app/ # The sbt module `accounts-password`, on services: bcrypt (services.PasswordHasher); only the root's AppModule names it
accounts-email/app/    # The sbt module `accounts-email`, on services: the SMTP mailer and Google's provider; as above (security.access.AccountModulesSpec)
app/                   # The root: how the application is put together (WebModuleSpec lists its files); `public/` and `conf/` are the root's too
  api/                 # ApiRouter alone: serves the module api's endpoints and Swagger UI under /api
  modules/             # Guice DI: AppModule binds RoundRepo→Round, ImageRepo→ImageJdbc; filters, startup checks
  ErrorHandler, CsrfErrorHandler # A page's error as a page, an API's as JSON
flow/                  # The round pages' flow model, an sbt module of its own without dependencies:
                       #   the round's phases, the viewers, the pages and their controls as values
                       #   (flow/src/main/scala/flow/models), the rules that check them, flow.FlowTool
```

### Conventions

- **Layers:** a controller authorizes through a `SecuredController` builder, binds the form, calls a service and renders; business rules and transactions are in `services/app/services/`; SQL is in the DAOs under `core/app/db/scalikejdbc/` (raw SQL text only in the files `security.data.RawSqlSpec` lists); templates get ready values and run no queries (not yet so in `editUser`, `logged`, `monuments`, and `main` and `mainAdmin`, which read the navbar's facts with `views.NavbarFacts.load` and render `logged` for it; `navbar` itself renders values, so a view spec renders it with no database, `views.site.NavbarMenusViewSpec`; a view spec that renders `main` or `mainAdmin` signed in needs the shared test database, as `logged` and `NavbarFacts.load` query).
- **DAOs** extend `CRUDMapper[Entity]` and `SQLSyntaxSupport[Entity]` (`create`, `findById`, `findAll`, `save`, `destroy`). Many methods default to `autoSession`, which opens its own connection: inside a transaction pass the session ([db](docs/db/practices.md) §5.2).
- **Long work is a job,** never on a request thread: a `JobHandler` per kind in the `job` table, run one short transaction per step by `services.jobs.JobScheduler` (db §5.5a, §5.5b).
- **Errors are message keys:** user-visible failures carry a key and arguments (`JobError(key, args, reference)`, `views.html.errorPage`, JSON `{error, reference}`); the text comes from `conf/messages.*` (all four files).
- **Config:** defaults are in `conf/application.conf`, the tests' in `test/resources/application.conf`; production overrides go in the server's `production.conf` (secrets as `${?VAR}`) and are listed in the release notes; a setting whose silent misspelling would be dangerous is validated at start, as `db.Migrations` does: an unknown `db.<name>.migration.*` key fails the start instead of being ignored.
- **Imports, not full names:** name a class or object through an import, not `db.scalikejdbc.X.y` inline; a full name only on a clash (a renaming import, `import org.scalawiki.dto.{Image => CommonsImage}`, or `_root_.` where an import can't work), in Scaladoc links and strings; a rare deliberate exception is marked `@SuppressWarnings(Array("warts.NoQualifiedName"))` with its reason (workflow §5.6). The wart `warts.NoQualifiedName` makes each one a compile error (`-Dwlxjury.full-names=warn` lists them as warnings).
- **Table names:** new tables are singular snake_case (`job`, `round_image`); old plural tables keep their names (db §2.1).

### Key domain concepts

- **ContestJury**: A photo contest (e.g., "Wiki Loves Monuments 2024 Ukraine")
- **Round**: A judging round within a contest. Can be binary (select/reject) or rated (1–N stars). Rounds can filter images by region, category, monument, size, media type, and special nomination, and leave out the files of other rounds of the contest (`round.exclude_rounds`, V95, applied in every distribution query, not the pasted list).
- **Vote** (`ua.org.wikimedia.wlx.jury.Vote`, DAO `VoteJdbc`): A juror's vote/rating on an image in a round, a row of table `vote` (`page_id`, `jury_id`, `round_id`, `rate`). Votes of a file deleted on Commons are moved aside to `vote_aside` with their ids; `vote_orphan` keeps the votes V58 found without an image; a criteria round's per-criterion rates are `criteria_rate` rows (`vote_id`).
- **Round images** (`round_image`, V84; DAO `RoundImageJdbc`): one row per round and file, kept by every writer of `vote`/`vote_aside` in the same transaction; "which images are in the round" reads it (db §3.7, lock order §7.1).
- **User roles**: `root` (super-admin, `users.is_root`, no contest, never read from `user_contest`), and per contest exactly one of `User.ContestRoles` (`no`, `jury`, `organizer`, `admin`, `board`, `auditor`, `staff`) in `user_contest.role`: one account per email, a member of any number of contests with a role in each. Roles are checked exactly; adding one needs a migration (secure-coding §10). The session's `current_contest_id` picks the contest a request runs in (`Secured.inCurrentContest`); users loaded with `User.contestMembers` / `findByContest` / `loadJurors` carry their role in that contest, a plain `findById` has none.

### Authentication and authorization

Session-based auth via the Play session cookie (the user name, the account's id and its `auth_version`). `Secured` (`web-auth/app/controllers/Secured.scala`) has the session's user, the permissions and the denials, as values; `SecuredController`, the controllers' base class, provides the action builders: `withAuth(permission)` for pages, `withAuthOn(ec)(permission)` for slow blocking JDBC work, `withAuthJson(permission)` for endpoints called by script, `withAuthForm(permission)` for a form a script may also send. Denials go through `onUnAuthorized` / `onUnAuthorizedJson` and are logged on `security.authz` with the reference the user sees. Details: secure-coding §3 (passwords), §6 (security headers), §9 (authorization), §11 (CSRF), §12 (errors), §14 (accounts and invitations), §15 (sessions); Google and Wikimedia sign-in: [oauth.md](docs/oauth.md).

### REST API and Commons

- **REST API:** Tapir endpoints in `api/app/api/Api.scala`, served under `/api` by `api.ApiRouter` through Play's filters (allowed hosts included); Swagger UI at `/api/docs`. `api.ApiAuth` takes a personal Bearer token (root creates them; a read-only, server-only scope exists) or the session, with the `Secured` permissions; a session's write needs the CSRF header, a Bearer request without a session cookie skips CSRF ([api.md](docs/api.md), secure-coding §9 and §11).
- **Wikimedia Commons:** `scalawiki-core` and `scalawiki-wlx`, published locally from the commit in `project/scalawiki.sha`, provide the Commons API client (`MwBot`); bots are anonymous except production's optional bot password ([integrations](docs/integrations/practices.md) §1–§2).

## Where the details are

Read the practices doc before the change it covers; reviewers apply its checklist.

| Before | Read | Review with |
|---|---|---|
| auth, sessions, roles or accounts, SQL, views or JavaScript, config or deployment, exports or logging | [security/secure-coding.md](docs/security/secure-coding.md) | [security/review-checklist.md](docs/security/review-checklist.md); status: [register.md](docs/security/register.md) |
| SQL, schema, migrations, transactions or locking; jobs | [db/practices.md](docs/db/practices.md) | [db/review-checklist.md](docs/db/review-checklist.md) |
| a load test, benchmark, performance change or memory sizing | [performance/practices.md](docs/performance/practices.md) | [performance/review-checklist.md](docs/performance/review-checklist.md) |
| writing or running tests (isolation, flags, CI, browser tests) | [testing/practices.md](docs/testing/practices.md) | [testing/review-checklist.md](docs/testing/review-checklist.md) |
| branching, committing, a PR or a release; agent runs (models, `agent-check.py`, the lock, waits) | [workflow/practices.md](docs/workflow/practices.md) (people: [CONTRIBUTING.md](CONTRIBUTING.md)) | — |
| log lines, readiness, backups or the deploy | [operations/practices.md](docs/operations/practices.md) | — |
| calls to Wikimedia, the scalawiki pin or the OAuth providers | [integrations/practices.md](docs/integrations/practices.md) | — |
| templates, scripts, messages or themes (the large view votes by path) | [ui/practices.md](docs/ui/practices.md) | [ui/review-checklist.md](docs/ui/review-checklist.md) |
| adding or updating a dependency, action, image or downloaded tool | [dependencies/practices.md](docs/dependencies/practices.md) | — |

Which doc to update when, how to write docs, and the reference docs (API, deployment, OAuth): [docs/README.md](docs/README.md).
