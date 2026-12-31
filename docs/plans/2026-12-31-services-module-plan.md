# The services module (modularization M2) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** approved by the maintainer (2026-12-31) with all five decisions as recommended. Built natively, one independent review for each pull request.

**Goal:** The business rules, the jobs and the imports are an sbt module of their own, `services`, that compiles without controllers, pages or requests.

**Architecture:** As M1 was done. First the references from `services` up into `controllers`, `views`, `modules` and `play.api.mvc` are cut, with every file still in `app/` (the first PR). Then the files move to `services/app/` and `services` becomes a project between `core` and the application (the second PR). Packages keep their names.

**Tech Stack:** sbt 1, Scala 2.13, Play 3, ScalikeJDBC, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4 and §7, step M2. The model is [M1's plan](2026-12-31-core-module-plan.md).

## What a trial showed (2026-12-31)

In a throwaway worktree at `c808fa39`, `app/services` and `cmd` (103 files, about 33,100 lines) were moved to a module on top of `core`, with stand-ins for what they use from above:

- The module compiles. The 31 imports that a search finds are all there is: no hidden reference came up.
- Play's server, Guice, Tapir and Sangria aren't on its classpath. Beyond `core`'s libraries it needs seven: Pekko streams, Pekko HTTP, Nimbus, `play-mailer`, FastCSV, bcrypt and `play-jdbc-api` (one interface, for the readiness check).
- `play.api.mvc` is on the classpath through Play's own library, as in `core`. A guard keeps it out, not the compiler.

Not tried: the application and the tests against the split build. M1's trial and build had no trouble there; Task 4 is where it would show.

## Decisions (the maintainer, 2026-12-31)

1. **Two pull requests again:** the cuts, then the move.
2. **Only what the move needs leaves the controllers.** The design also says that rules leave the controllers in this step, for Vue. `RoundController`, `UserController` and others hold many more rules than the eight things cut here. The rest stays; move a rule when an API or a Vue component needs it. Otherwise M2 has no clear end and mixes moves with rewrites.
3. **The list's values move down, `RoundList` doesn't.** `VoteFilter`, `ListOrder`, `RateDistribution` and `ImageCursor` go to `services`. `RoundList` stays: it is mostly the lists' URLs and request reading. GraphQL uses it too, so M4 has to split it. The design's §4 names `RoundList` under `services`.
4. **Links:** an interface for `UserService` only, whose mails need three pages' addresses. The two other places (`CutPicker`, `WikiTakenPanel`) are called only by controllers, so the controllers make the links themselves. A little simpler than the design, which has an interface for `CutPicker` too.
5. **Moved files keep their package,** as in `core`: `controllers.VoteFilter` is then in `services/app/controllers/`. It looks odd, but about 160 files that name these stay as they are, and open branches merge. The names can be corrected once all modules exist.

## Global Constraints

- No behaviour changes. A test's assertion that has to change is a finding: stop and report it. Changed imports, receivers and constructor arguments are expected.
- No guard's rule gets weaker. Allowlists stay as they are, with one exception: where Task 2 moves an account check to another file, its entry in `SeriesReachGuardSpec` moves with it, and the counts of the old and new file add up to the old count.
- Packages keep their names. A moved file is moved with `git mv`, and that commit changes nothing else in it.
- The jars of the release stay the same but for `services`' own.
- `conf/db/migration/` isn't touched.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.
- sbt only through `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' '<command>'`. "sbt: X" below is that line with X as the command.
- No changelog fragment: nothing visible changes.

## Review Focus

1. **Where a mailed link points:** still the request's host only if it is in `wlxjury.allowedHosts` exactly, else `wlxjury.host`, also with a forged `Host` header, without a request and with an invalid setting. The existing link specs pass with constructor arguments changed only. Task 1.
2. **Who may delete or edit an account:** `mayEditAccountNow` is read under the row lock, by root, oneself, or an admin of every contest of the account. It moves with no change, and `AccountRetirement` still calls it inside its transaction. Task 2.
3. **An API token's user** gets their real memberships only, never a series grant: `ApiTokenService` uses the raw rule, not the session's. `SeriesReachGuardSpec` still sees that. Task 2.
4. **A log line that loses its escaping or its reference:** `logValue` escapes quotes and control characters in names that come from outside. Task 1 pins it with a test.
5. **CI skips the query plans** when `RoundService` or the distribution changes, because its paths still say `app/services/`. `CoreModuleSpec` fails on a path without files. Task 4.

---

## First PR: `cleanup/services-cuts`

### Task 1: Logs, links and requests

**Files:**
- Create: `app/services/AccountLinks.scala`, `app/services/AllowedHostNames.scala`, `app/controllers/{RouteAccountLinks,LinkHosts,NoticeCookies,CutPickerLinks}.scala`
- Modify: `app/services/{LogSafe,UserService,AccountNotices,CutPicker,WikiTakenPanel}.scala`; the services that import `controllers.Secured` for a log line; `app/controllers/{Secured,UserController,RoundController,LoginResults,AddFromContestController,OAuthChooserController}.scala`; `app/modules/{AllowedHostsModule,AppModule}.scala`
- Test: `test/services/site/LogSafeSpec.scala`; the specs that build a `UserService` or call what moved

**Interfaces, produced:**
- `LogSafe.logValue(value: String): String` and `LogSafe.newReference(): String`, the bodies of `Secured`'s. `Secured`'s two stay for the controllers and call these.
- `trait AccountLinks { def signIn: String; def invitation(token: String): String; def emailConfirm(token: String): String }`: paths, not full addresses; `UserService.linkUrl` goes on adding the host.
- `class RouteAccountLinks extends AccountLinks` over `routes.LoginController.{index, invitation, emailConfirmPage}`, bound in `AppModule`.
- `UserService(sendMail: SendMail, configuration, passwords, tx, links: AccountLinks)`. No default for `links`. `SendMail`, the trait there is, takes the place of the class `SMTPOrWikiMail`; `AppModule` binds it to that class. This is the design's `Mailer` interface.
- `AllowedHostNames.Key: String`, `AllowedHostNames.parse(value: String): Seq[String]`, from `modules.AllowedHosts`, whose `config` uses them.
- `LinkHosts.of(request: RequestHeader): LinkHost` (was `LinkHost.of`).
- `NoticeCookies.{seenUpTo, pendingFor, dismissed}`, from `AccountNotices`, signatures unchanged. `CookieName` and `SessionKey` go along if nothing in `services` reads them.
- `CutPickerLinks.viewUrl`, from `CutPicker`, signature unchanged.
- `WikiTakenPanel.build` gets `joinUrl: (Option[Long], Seq[Long]) => String`; `UserController` gives `AccountJoinController.previewUrl`. Whether there is a link stays the panel's decision.

- [ ] **Step 1: Write the failing test:**

```scala
"a value from outside in a log line" should {
  "stay on one line and inside its quotes" in {
    (LogSafe.logValue("a\"b\\c\nd\re\tf\u0007") === "\"a\\\"b\\\\c\\nd\\re\\tf?\"") and
      (LogSafe.newReference() must beMatching("[0-9a-f]{8}"))
  }
}
```

- [ ] **Step 2:** sbt: `testOnly` that spec: fails to compile, `logValue` is not a member of `LogSafe`. In the same run, with the test left out: `testOnly controllers.account.* controllers.site.* services.*`; note the totals.
- [ ] **Step 3:** Make the changes above.
- [ ] **Step 4:** `grep -rnE "^\s*import (modules|play\.api\.mvc|controllers)\b" app/services` lists none of `modules`, `play.api.mvc` and `controllers.{routes, AccountJoinController, GalleryView}`, nor a grouped import (`controllers.{…}`) with one of them.
- [ ] **Step 5:** sbt: the tests of step 2, with `views.round.* controllers.gallery.* controllers.round.edit.* modules.* security.*`: 0 failed, step 2's totals and one more.
- [ ] **Step 6:** Commit "Cuts for services: links, log values and cookies without requests".

### Task 2: The account rules

**Files:**
- Create: `app/services/{LoginNames,ContestMemberships,AccountEditing}.scala`
- Modify: `app/services/{ShareLinkService,ApiTokenService,AccountRetirement}.scala`, `app/services/series/SeriesAdmins.scala` (a comment's import), `app/controllers/{Secured,OAuthController,OAuthChooserController,LoginController,UserController}.scala`, `test/security/access/SeriesReachGuardSpec.scala`

**Interfaces, produced:**
- `LoginNames.normalize(userName: String): String` (was `Secured.normalizeUserName`, which goes) and `LoginNames.of(user: User)(implicit session: DBSession): Option[String]` (was `OAuthController.loginName`, which goes; `ShareLinkService.loginName` goes too, its callers use this).
- `ContestMemberships.inCurrentContest(user: User, currentContestId: Option[String])(implicit session: DBSession): User`. `Secured.inCurrentContest` stays and calls it: the guard and about 25 tests name it.
- `AccountEditing.mayEditAccountNow(actor: User, account: User)(implicit session: DBSession): Boolean` (was `UserController`'s, which goes).

- [ ] **Step 1:** sbt: `testOnly security.access.* controllers.account.* controllers.contest.series.* api.*`; note the totals.
- [ ] **Step 2:** Move the bodies, unchanged but for the names above.
- [ ] **Step 3:** `SeriesReachGuardSpec` fails and names the files. Move the entries of the moved lines, with their reasons; nothing else in it changes. Prove that it still guards: in `ApiTokenService`, a call of the session's rule with the series grants makes it fail. Remove the plant.
- [ ] **Step 4:** The tests of step 1: 0 failed, the same totals.
- [ ] **Step 5:** Commit "Cuts for services: the account rules apart from the controllers".

### Task 3: The lists' values and the texts

**Files:**
- Create: `app/controllers/{VoteFilter,ListOrder,JurorCounts,RateDistribution,RoundStat}.scala`, `app/graphql/ImageCursor.scala`, each with the code cut from `RoundList`, `GalleryController`, `RoundController` and `RoundQueries`
- Modify: those four, `app/controllers/EditRound.scala`, `app/services/{RoundService,RatingEdit}.scala`

**Interfaces, produced:**
- The six types as they are (`JurorCounts`, a juror's counts by region and rate, since `RateDistribution` is made from it; the trial's stand-in hid that), in files of their own that import nothing of `play.api.mvc` or `controllers.routes`.
- `VoteFilter.of(request)` becomes `RoundList.filterOf(request)`: its only caller but for a spec.
- `RoundService.RatesLockedKey = "round.rates.locked"` and `RoundService.WorstMarkRatedOnly = "error.worst.mark.rated.only"`; `RoundController`'s and `EditRound`'s are defined by them.

- [ ] **Step 1:** Make the changes.
- [ ] **Step 2:** The imports from above that are left, with `grep -rnE "^\s*import (controllers|views|modules|graphql|api|play\.api\.mvc)\b" app/services app/ua`, are only of `controllers.{Global, Greeting, RateDistribution, RoundStat, Style}` and `views.{JobTitleText, RoundLabel}`.
- [ ] **Step 3:** sbt: `testOnly controllers.gallery.* controllers.round.* graphql.* views.* services.* security.*`: 0 failed.
- [ ] **Step 4:** Commit "Cuts for services: the lists' values in files of their own".
- [ ] **Step 5:** The full suite with `fmtCheck`; push, open the PR.

---

## Second PR: `feature/services-module`

Starts from `master` with the first PR merged.

### Task 4: The module, its boundary and CI

**Files:**
- Modify: `build.sbt`, `project/BuildIdentity.scala` (`SourcePaths` gets `"services"`), `test/deployment/BuildIdentitySpec.scala`, `test/testkit/AppClasses.scala` (`classOf[UserService]` beside the two there), `.github/workflows/ci.yml` (`PATHS`)
- Move to `services/app/`, same path below it: `app/services/**`; `app/ua/org/wikimedia/wlx/jury/cmd/**`; `app/controllers/{Global,VoteFilter,ListOrder,JurorCounts,RateDistribution,RoundStat}.scala`; `app/graphql/ImageCursor.scala`; `app/views/{JobTitleText,RoundLabel}.scala`
- Create: `test/security/data/ServicesModuleSpec.scala`

**The project,** modelled on `core`: `name := "wlxjury-services"`, `.dependsOn(core)`, `coreLibraries`, `sharedResolution`, the remote cache's settings with `core`'s id as its upstream. The root depends on and aggregates it, and has its id in its own `remoteCacheKey(Compile, …)`. Its seven libraries become a shared list, `servicesLibraries`, that the root uses too, so each version is written once; `play-jdbc-api` is at `playVersion`. The webp reader stays with the root: it is found at run time.

**The rules of `ServicesModuleSpec`,** over `services/app`, sharing `CoreModuleSpec`'s scan where the rules are the same:

- none of `play.api.mvc`, `play.api.routing`, `play.api.http`, `play.api.libs.ws`, `play.filters`, `views.html`, `controllers.routes`, `modules`, `api`, `sttp.tapir`, `sangria`;
- the files outside `services/` and `ua/` are exactly the nine listed above: a new one is a decision;
- `app/services` doesn't exist: a file left there by a merge would compile in the root unnoticed;
- each rule is shown to refuse a planted line.

- [ ] **Step 1:** On the branch's start, sbt: `export root/Runtime/externalDependencyClasspath`; keep the sorted jar names.
- [ ] **Step 2:** Move the files with `git mv`; change `build.sbt`. Commit both together: "Module services: the business rules, jobs and imports (modularization M2)".
- [ ] **Step 3:** sbt: `services/compile`, `Test/compile`. `services`' classpath has no `play-server`, `play-netty-server`, `play-guice`, `tapir` or `sangria` jar. The root's jar list is step 1's.
- [ ] **Step 4:** sbt: `testOnly testkit.AppClassesSpec deployment.BuildIdentitySpec security.data.CoreModuleSpec`: all three fail, for the missing module and the old `PATHS`. Fix them: `app/services/` → `services/app/services/` twice in `PATHS`. They pass.
- [ ] **Step 5:** Write `ServicesModuleSpec`; see it fail with `import play.api.mvc.Request` planted in a service; remove the plant.
- [ ] **Step 6:** sbt: `testOnly security.* deployment.* testkit.* services.*`: 0 failed, no allowlist changed.
- [ ] **Step 7:** Commit "Module services: its boundary checked, and CI".

### Task 5: The whole application, and the documents

**Files:** `CLAUDE.md` (layers), `docs/testing/practices.md` (§1.8d, the packages' table, the query plans' paths), `docs/workflow/practices.md` §4.8, `docs/deployment.md` (build ID), the design's §4 and §7, the roadmap

- [ ] **Step 1:** The documents. `python3 scripts/docs-links.py` passes.
- [ ] **Step 2:** `sbt run`: a changed line in `services/app/` is picked up at the next request. A page of a round with a default name shows its label, which `RoundLineage` reads from `conf/messages.*` on the classpath.
- [ ] **Step 3:** `sbt dist`: the ZIP has `lib/org.intracer.wlxjury-services-….jar`. The ZIP's application starts and answers its readiness check.
- [ ] **Step 4:** The browser specs `sign-in pages theme guards` and those of the gallery, Chromium and Firefox.
- [ ] **Step 5:** The full suite with `fmtCheck`: 0 failed. The PR's coverage total is within half a point of `master`'s.
- [ ] **Step 6:** Commit "Docs: the services module". Push, open the PR; its run has the query plans, since moved files are on their paths.

## Risks

- **Open pull requests:** the Scala 3 port (#608) changes 7 files under `app/services`, #626 one. They merge `master` after each PR; git follows the renames. A file they add under `app/services/` has to be moved by hand to `services/app/services/`.
- **A file left in `app/services/`** after such a merge compiles, in the root. `ServicesModuleSpec` refuses that folder.
- **Undo:** revert the second PR; no data, setting or migration changes.
