# The core module (modularization M1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** approved by the maintainer (2026-12-31) with all five decisions as recommended, and a sixth of theirs: the domain's package gets a new name first. Built natively, one independent review for each pull request.

**Goal:** The database layer and the domain classes are an sbt module of their own, `core`, that compiles without the rest of the application.

**Architecture:** First the references from `db` and `org.intracer.wmua` up into `services` and `controllers` are cut, with every file still in `app/` (the first PR). Then the files move to `core/app/` and `core` becomes a project the application depends on (the second PR). Packages keep their names, so imports, the guards' allowlists and git's rename detection go on working.

**Tech Stack:** sbt 1, Scala 2.13, Play 3, ScalikeJDBC, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4 and §7, step M1.

## What a trial showed (2026-12-31)

The whole of it was tried in a throwaway worktree at `7ed8d0af`:

- `core` compiles with 85 files, about 14,700 of the application's 78,800 lines. The application and all tests compile against it.
- 80 files moved, 72 of them unchanged; 34 more were edited, 22 of those tests. All but three references are constants or small values; the three are the sign-in's password check, the authors' display names and the job kinds.
- Play's server isn't on `core`'s classpath. Play's `play` library is: the domain uses its `Messages`, `Configuration`, `Logger` and the email check. That library also holds `play.api.mvc`, so the compiler alone doesn't keep requests out of `core`; a guard does (Task 4).

- The full suite on the split build: 6,779 of 6,793 examples passed, 10 were skipped and 4 failed, all four about the folder layout: `SerialGroupSpec` (three, it reads the compiled classes of one place) and `BuildIdentitySpec` (`core` missing in its list). No guard's allowlist had to change. The trial had the migrations in `conf/` (decision 1) and the full-names wart as warnings.

## Decisions (the maintainer, 2026-12-31)

1. **The migrations stay in `conf/db/migration/`,** unlike the design's §4, which puts them in `core`. The release's `conf/` folder is where `docs/deployment.md` has the operator run a migration's file by hand, and the build, 13 tests and tools and two CI workflows read them there. In `core` they would be inside a jar. Flyway finds them on the classpath either way. They can move when a second program uses `core`.
2. **Two pull requests:** the cuts, then the move. The second is then renames, the build and the paths, and quick to review.
3. **`JobJdbc` stays with the jobs** in the application and goes to `services` in M2. `core` gets only what its queries need: `JobStatus` and the kinds of a round's jobs. `Job` can't move yet, since its error texts know the handlers.
4. **`org.intracer.wmua.cmd` stays in the application** (the distribution's filters): one of its two files makes requests to Wikimedia. It goes to `services` in M2.
5. **The password check leaves `User`** for `services.PasswordSignIn`, an object with today's `User.login` unchanged. The interface `Passwords` comes in M6, when there is a second implementation.
6. **`org.intracer.wmua` becomes `ua.org.wikimedia.wlx.jury`** (the maintainer's own), in a pull request of its own before the other two: it changes a line in about 570 files, which would hide everything else.

## Global Constraints

- No behaviour changes. A test's assertion that has to change is a finding: stop and report it. Changed imports and changed receivers (`User.login` → `PasswordSignIn.login`) are expected.
- No guard's rule or allowlist gets weaker. `app/…` paths in allowlists stay as they are (`security.SourceScan` reads `core/app/x` as `app/x`).
- Packages keep their names, after Task 0. A moved file is moved with `git mv`, and its commit changes nothing else in it.
- The jars of the release stay the same but for `core`'s own.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.
- sbt only through `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' '<command>'`. "sbt: X" below is that line with X as the command.
- No changelog fragment: nothing visible changes.

## Review Focus

1. **A sign-in after the password check moved:** the order and the cost stay (one read, then the hash check outside it, also for an unknown account), and so do the refusals and the rehash. `PasswordStorageSpec`, `PasswordHasherBusySpec`, `PasswordSwitchLinksSpec` pass with the receiver changed only. Task 1.
2. **A job kind that differs from its handler's:** the round wouldn't be seen as held, and jurors could vote in it. A test compares each of them. Task 2.
3. **CI skips the query plans** because its list of paths still says `app/db/`: a change of a query would merge unchecked. A test ties the list to the folders. Task 4.
4. **A test that takes one folder of compiled classes for the whole application.** There are three, and only one of them failed in the trial: `StatementCapture` would name the wrong caller of a query without a word. They share one list of the places. Task 3.
5. **Another jar in the release** (`core` must repeat the root's exclusions, or two play-json versions and a second connection pool come back). The jar lists are compared. Task 3.

---

## Before both: `cleanup/domain-package`

### Task 0: The domain's package

**Files:** `app/org/intracer/wmua/**` → `app/ua/org/wikimedia/wlx/jury/**` and `test/org/intracer/wmua/**` → `test/ua/org/wikimedia/wlx/jury/**`, by `git mv`; every other file that names the package or its folder.

- [ ] **Step 1:** Replace `org.intracer.wmua` by `ua.org.wikimedia.wlx.jury`, and `org/intracer/wmua` by `ua/org/wikimedia/wlx/jury`, in `app`, `test`, `project/test-durations.tsv`, `.github`, `CLAUDE.md` and the practices docs.
- **Never in `conf/db/migration/`:** six applied migrations name the package in a comment. Flyway compares their checksums, and a changed comment stops the start. History stays too: `docs/history`, `docs/plans` (but this plan), `CHANGELOG.md`.
- The sbt organization `org.intracer` stays: it names our jars in the release and in Docker's layers, not a package.
- [ ] **Step 2:** `test/plans/StatementCapture.scala`'s list of the application's packages gets `ua.org.wikimedia.` for `org.intracer.`. No test fails without it: a query's caller would be named wrongly.
- [ ] **Step 3:** `git diff origin/master --stat -- conf` is empty, and `git grep -lE "org[./]intracer[./]wmua"` lists only those migrations and documents.
- [ ] **Step 4:** sbt: `fmt` (the imports' order and line widths), then the full suite with `fmtCheck`: 0 failed, the totals of `master`.
- [ ] **Step 5:** Commit "The domain's package is ua.org.wikimedia.wlx.jury"; push, open the PR. Its body has step 1's command, for a branch that merges `master` afterwards.

---

## First PR: `cleanup/core-cuts`

### Task 1: The values and the password check

**Files:**
- Create: `app/controllers/ThemeCookies.scala`, `app/controllers/PageStyle.scala`, `app/controllers/Greeting.scala`
- Create: `app/db/scalikejdbc/StoredPassword.scala`, `app/services/PasswordSignIn.scala`
- Modify: `app/controllers/{Theme,Style,UserController,LoginController,Secured}.scala`, `app/modules/StyleCookieFilter.scala`, `app/views/{layout,logged,login,editUser}.scala.html`
- Modify: `app/db/scalikejdbc/{User,PasswordUse,LegacyPasswordRetirementJdbc}.scala`, `app/services/PasswordHasher.scala`
- Test: the 22 test files that call what moved

**Interfaces, produced:**
- `Theme` and `Style` keep their values, `find`, `parse`, `CookieName`, `label`, `ofContestType` and import nothing of `play.api.mvc`.
- `ThemeCookies.of(request: RequestHeader): Theme` (was `Theme.of`).
- `PageStyle.of(request): Style`, `PageStyle.forPage(request): Style`, `PageStyle.contestSet(request): Option[Style]`, `PageStyle.Page: TypedKey[PageStyle]`, `PageStyle.Shown: TypedKey[Style]` (were `Style`'s).
- `db.scalikejdbc.StoredPassword`: `RetiredLegacy: String`, `isLegacy(stored: String): Boolean`. `PasswordHasher` uses them and no longer has its own.
- `services.PasswordSignIn.login(username: String, password: String, passwords: PasswordUse, deadline: Long = PasswordHasher.default.deadline()): Option[User]`: the body of `User.login`, which goes.
- `User.upgradeHash` becomes public: its caller is in another package now. Its comment says that it is the sign-in's.

- [ ] **Step 1:** sbt: `testOnly controllers.account.signin.* controllers.site.* db.scalikejdbc.user.* services.site.*`; note the totals.
- [ ] **Step 2:** Make the moves above and change the callers, tests included.
- [ ] **Step 3:** `grep -nE "import (controllers|services)" app/db/scalikejdbc/{User,PasswordUse,LegacyPasswordRetirementJdbc,ContestJuryJdbc}.scala app/ua/org/wikimedia/wlx/jury/ContestJury.scala` lists only `controllers.{FeatureFlag, Style, Theme, TileLoading}` and `controllers.Greeting`: files that move along in Task 3.
- [ ] **Step 4:** The same tests as in step 1, with `controllers.account.*`, `views.site.*` and `security.*`: 0 failed, and step 1's specs with the same totals.
- [ ] **Step 5:** Commit "Cuts for core: the colour values and the password check apart from requests and bcrypt".

### Task 2: The job kinds, the titles and the authors

**Files:**
- Create: `app/services/jobs/JobStatus.scala`, `app/services/jobs/RoundJobKinds.scala`, `app/services/imports/SourceName.scala`
- Modify: `app/services/jobs/Job.scala`, `app/services/imports/{CommonsSource,ImageText,StoredAuthors}.scala`, `app/services/RoundLineage.scala`
- Modify: `app/services/distribution/{RoundDistributionHandler,RoundRebalanceHandler,RoundMembershipHandler,RoundConflictsHandler}.scala`
- Modify: `app/db/scalikejdbc/{Round,AccountJoinJdbc}.scala`
- Test: `test/services/jobs/RoundJobKindsSpec.scala`

**Interfaces, produced:**
- `services.jobs.RoundJobKinds`: `final val Distribution = "round_distribution"`, `Rebalance = "round_rebalance"`, `Membership = "round_membership"`, `Conflicts = "round_conflicts"`, `SubjectType = "round"`; `val Pausing: Seq[String] = Seq(Rebalance, Membership, Conflicts)`; `def distributionKey(roundId: Long): String`. Each handler's `Kind`, `SubjectType`, `PausingKinds` and `dedupeKey` stay, defined by these. `final val`, since `PausingKinds` is read while an object starts.
- `JobStatus` in a file of its own, unchanged. `SourceName` likewise.
- `StoredAuthors` holds `Author` (with `Named`, `Unknown`, `Uploader`), `MaxAuthor` and `storedAuthor`; `ImageText` keeps the names `Author` and `storedAuthor` for its callers.
- `Round.MainTrackLabel: String = "Main"`; `RoundLineage.MainLabel` is defined by it.
- `AccountJoinJdbc.roundBusy` asks `SELECT 1 FROM job WHERE active_dedupe_key = …` itself instead of reading the job through `JobJdbc`.

- [ ] **Step 1: Write the failing test** `RoundJobKindsSpec`:

```scala
"the kinds a round's queries name" should {
  "be the handlers' own" in {
    (RoundDistributionHandler.Kind === "round_distribution") and (RoundJobKinds.Distribution === "round_distribution") and
      (RoundRebalanceHandler.Kind === RoundJobKinds.Rebalance) and (RoundMembershipHandler.Kind === RoundJobKinds.Membership) and
      (RoundConflictsHandler.Kind === RoundJobKinds.Conflicts) and
      (RoundRebalanceHandler.PausingKinds === Seq("round_rebalance", "round_membership", "round_conflicts")) and
      (RoundDistributionHandler.dedupeKey(7) === "round_distribution:round:7") and
      (RoundJobKinds.distributionKey(7) === "round_distribution:round:7")
  }
}
```

- [ ] **Step 2:** sbt: `testOnly services.jobs.RoundJobKindsSpec`: fails to compile, `RoundJobKinds` not found.
- [ ] **Step 3:** Make the changes above.
- [ ] **Step 4:** `grep -rnE "^import (_root_\.)?(services|controllers|views|modules|api|graphql)\b" app/db app/ua/org/wikimedia/wlx/jury/*.scala` lists only `controllers.{FeatureFlag, Style, Theme, TileLoading}`, `controllers.Greeting`, `services.imports.{StoredAuthors, WikiTitle}`, `services.jobs.{JobStatus, RoundJobKinds}`.
- [ ] **Step 5:** sbt: `testOnly services.* db.* ua.org.wikimedia.* security.*`: 0 failed.
- [ ] **Step 6:** Commit "Cuts for core: job kinds, titles and authors without the handlers and the Commons client".
- [ ] **Step 7:** The full suite with `fmtCheck`; push, open the PR.

---

## Second PR: `feature/core-module`

Starts from `master` with the first PR merged.

### Task 3: The module

**Files:**
- Modify: `build.sbt`, `project/BuildIdentity.scala` (`SourcePaths` gets `"core"`), `test/deployment/BuildIdentitySpec.scala`
- Move to `core/app/`, same path below it: `app/db/**`; `app/ua/org/wikimedia/wlx/jury/*.scala` (not `cmd/`); `app/controllers/{Theme,Style,FeatureFlag,TileLoading,Greeting}.scala`; `app/services/imports/{WikiTitle,SourceName,StoredAuthors}.scala`; `app/services/jobs/{JobStatus,RoundJobKinds}.scala`
- Create: `test/testkit/AppClasses.scala`, `test/plans/StatementCaptureSpec.scala`
- Modify: `test/testkit/SerialGroupSpec.scala`, `test/db/scalikejdbc/platform/MapperColumnsSpec.scala`, `test/plans/StatementCapture.scala`

**Interfaces, produced:** `testkit.AppClasses.locations: Seq[Path]`, where the application's classes were compiled to: the code sources of `db.scalikejdbc.User` (`core`) and `controllers.Secured` (the root); `AppClasses.read(): Map[String, ClassRefs.ClassInfo]`, the classes of all of them. The three tests above read these.

**The project,** modelled on `flow`: `name := "wlxjury-core"`, `organization`, `version`, `scalaVersion` of the root, `Compile / scalaSource := baseDirectory.value / "app"`, the remote cache's keys and pushes as `flow` has them, `.configure(fullNamesWart)`. The root gets `.dependsOn(flow, core).aggregate(flow, core, warts)` and `core`'s key in its own `remoteCacheKey(Compile, …)`.

Its libraries: `play`, `scalikejdbc`, `scalikejdbc-orm`, `flyway-core`, `scalawiki-core`, `scalawiki-wlx`, and `com.sun.mail:jakarta.mail` at the version `play-mailer` brings (1.6.7; `User` parses pasted addresses with it). The versions, the exclusions on scalawiki, `excludeDependencies`, `dependencyOverrides`, the parser-combinators scheme and the local resolver are shared values, used by both projects. `core` gets the compiler options that Play's plugin gives the root (`-deprecation`, `-unchecked`), so that moved files lose no warning.

- [ ] **Step 1:** On the branch's start, sbt: `export root/Runtime/externalDependencyClasspath`; keep the sorted jar names. (Without `root/`, sbt adds the other projects' lists.)
- [ ] **Step 2:** Move the files with `git mv`; change `build.sbt`. Commit both together, nothing else: "Module core: the database layer and the domain (modularization M1)".
- [ ] **Step 3:** sbt: `core/compile` passes; `export core/Compile/externalDependencyClasspath` has no `play-server`, `play-netty-server`, `play-guice`, `bcrypt`, `tapir` or `sangria` jar.
- [ ] **Step 4:** Step 1's list again: the same. `core`'s own list has no `play-json` 2.9.4, `commons-dbcp2`, `commons-logging` or `jfreechart`, which the trial's had without the exclusions.
- [ ] **Step 5:** sbt: `testOnly testkit.SerialGroupSpec`: 3 examples fail, as in the trial. Write `AppClasses`, use it in the three tests: they pass, `SerialGroupSpec`'s lists unchanged. Prove the other two: a mapper planted in `app/services/` makes `MapperColumnsSpec`'s "list every mapper of the app" fail, and a new `test/plans/StatementCaptureSpec.scala` finds a caller in `services` and one in `db` (`isAppClass` becomes `private[plans]`). Remove the plant.
- [ ] **Step 6:** sbt: `Test/compile`, then `testOnly security.* deployment.* db.* testkit.*`: 0 failed, no allowlist changed. `BuildIdentitySpec` passes with `core` in `SourcePaths`, and fails without.
- [ ] **Step 7:** `sbt run`: a changed line in `core/app/` is picked up at the next request.
- [ ] **Step 8:** Commit "Module core: the tests that read compiled classes read every module's".

### Task 4: The boundary, CI and the documents

**Files:**
- Create: `test/security/data/CoreModuleSpec.scala` (a guard goes in the package of its rule, testing practices §1.8c)
- Modify: `.github/workflows/ci.yml` (`PATHS`), `.github/workflows/coverage.yml`
- Modify: `CLAUDE.md` (layers), `docs/db/practices.md`, `docs/testing/practices.md` §1.8d and the query plans' paths, `docs/workflow/practices.md` §4.8, `docs/security/secure-coding.md` §3 (`PasswordSignIn`), the design's §4 and §7, the roadmap

**The rules of `CoreModuleSpec`,** over `SourceScan.files("core/app", ".scala")`:

- no import of `play.api.mvc`, `play.api.routing`, `play.api.http`, `play.api.libs.ws`, `play.api.cache`, `views`, `modules`, `org.apache.pekko`, `at.favre`; none of `org.scalawiki` outside its `dto` packages;
- `services.*` and `controllers.*` files in `core/app` are exactly the ten Task 3 names: a new one is a decision, not an accident;
- each folder in `ci.yml`'s `PATHS` exists, and `core/app/db/scalikejdbc/` is one of them.

- [ ] **Step 1:** Write the spec. sbt: `testOnly security.CoreModuleSpec`: the third rule fails, `PATHS` still says `app/db/scalikejdbc/`. Plant `import play.api.mvc.Request` in a file of `core/app` and see the first fail; remove it.
- [ ] **Step 2:** `PATHS`: `app/db/` → `core/app/db/` and `app/ua/org/wikimedia/wlx/jury/` → `core/app/ua/org/wikimedia/wlx/jury/`. The spec passes.
- [ ] **Step 3:** Coverage: `coverageAggregate` instead of `coverageReport` (it writes to the same folder; one task is enough), without `warts`, so that `core`'s statements stay in the total; the summary's file is the aggregate's. The coverage run's summary must show about the same number of statements as `master`'s (the PR's comment has percentages only): a drop of a fifth means that `core` is missing.
- [ ] **Step 4:** The documents. `python3 scripts/docs-links.py` passes.
- [ ] **Step 5:** The full suite with `fmtCheck`. The browser specs `sign-in pages theme guards`, Chromium and Firefox. `sbt dist`: the ZIP has `lib/org.intracer.wlxjury-core-….jar` and `conf/db/migration/default/`.
- [ ] **Step 6:** Commit "Module core: its boundary checked, CI and the docs". Push, open the PR.

## Risks

- **Open pull requests:** the Scala 3 port (#608) changes 14 files of `app/` and `build.sbt`, none of them moved here; six are edited by the first PR or near it. Merge `master` into it after each PR, as the design says. For Task 0, run the replacement on that branch first: the merge then has the same lines on both sides.
- **A stale file left in `app/`** after a merge of an older branch: `SourceScan` refuses the same `app/` path in two modules, and names both files.
- **Undo:** revert the second PR; no data, setting or migration changes.
