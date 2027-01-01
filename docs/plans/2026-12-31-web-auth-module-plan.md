# The web-auth module (modularization M3) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** approved by the maintainer (2026-12-31) with all four decisions as recommended. Built natively, one independent review for each pull request.

**Goal:** Who is signed in and who may do what is an sbt module of its own, `web-auth`, that the APIs can use without the pages.

**Architecture:** `Secured.scala` holds two things: `object Secured`, the session and the permission decisions, and `abstract class Secured`, the action builders that render refusals. They are split into two files first (the first PR). Then the object moves to `web-auth/app/`, on top of `services`, with what it needs (the second PR). No rule changes.

**Tech Stack:** sbt 1, Scala 2.13, Play 3, ScalikeJDBC, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4 and §7, step M3. The model is [M2's plan](2026-12-31-services-module-plan.md).

## What a trial showed (2026-12-31)

In a throwaway worktree at `02a00be5` the split, the module and the moves were made in full:

- **`object Secured` needs no template and no route.** All of them are in the class. The design calls M3 the riskiest step and expected decisions to be separated from rendering one by one; they already are.
- **The module compiles,** with four files of `controllers` beside `Secured` (`SessionLifetime`, `ProviderProof`, `PageStyle`, `ThemeCookies`) and the files of `modules` for the execution contexts, request timing and the session's lifetime. It needs no library that `services` hasn't. Play's server, its filters, Guice, Tapir and Sangria aren't on its classpath.
- **One reference had to be cut:** `Secured.jsonError` takes its logger and `identifier` from `FormRefusal`, which has a page in its signature.
- **A class and its companion object can't be in two modules** under one name: both make `controllers/Secured.class`. One of them needs another name (decision 2).
- **The application and all tests compile.** Of the guards, the authorization, session, API and GraphQL specs, 1,043 of 1,047 passed. The four that failed are lists that must learn of the new file and module: `SeriesReachGuardSpec`, `ServicesModuleSpec`, `AppClassesSpec`, `BuildIdentitySpec`. `RouteAuthSpec` and the negative authorization specs passed unchanged.

Not tried: the full suite, `sbt run`, the release and the browser specs.

## Decisions (the maintainer, 2026-12-31)

1. **Two pull requests again:** the split, then the move. The first is where a mistake could be, and it stays small to read; the second is renames and build work.
2. **The class gets the new name, `SecuredController`;** the object stays `Secured`. The class is named in about 40 places, all one-line changes, the object in about 1,500, most of them tests, and the guards look for its name. The docs' "a `Secured` builder" becomes "a `SecuredController` builder" where they define it.
3. **The page's colour set goes along** (`PageStyle`, `ThemeCookies`), because the switch to a resource's contest moves the page's colours with it (`Secured.switchingContest`). It isn't the session's matter, strictly. The alternative would move the contest switch out of `Secured` and change about 40 call sites in the code that must not change its behaviour.
4. **The session's lifetime filter goes along, the CSRF module doesn't.** The design names CSRF helpers under `web-auth`, but `CsrfModule` asks `api.ApiAuth` and uses Play's filters, so it belongs above both. It stays in the root, which wires `api` and `web` together.

## Global Constraints

- No rule changes: no permission, denial, log line, redirect, cookie or status. A test's assertion that has to change is a finding: stop and report it. Changed names, imports and the lists of files named below are expected.
- No guard's rule gets weaker. In `SeriesReachGuardSpec` the entry of `Secured.scala` is divided between the two files, and the counts add up to the old one.
- Read [secure-coding.md](../security/secure-coding.md) §9 to §15 before Task 1. Each PR is reviewed with the [security checklist](../security/review-checklist.md).
- Packages keep their names. A moved file is moved with `git mv`, and that commit changes nothing else in it.
- The jars of the release stay the same but for `web-auth`'s own. `conf/db/migration/` isn't touched.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.
- sbt only through `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' '<command>'`. "sbt: X" below is that line with X as the command.
- No changelog fragment: nothing visible changes.

## Review Focus

1. **A check lost in the split:** every line of the old `Secured.scala` is in one of the two new files, once. Task 1 compares them.
2. **A refusal that becomes another:** page, JSON and redirect for each builder, signed out and denied. `SecuredSpec`, `DenialContestReasonSpec` and the `*AuthorizationSpec`s pass with the class's new name only.
3. **The contest switch** still happens on page GETs only, and an error switches nothing.
4. **A filter that isn't loaded:** the configuration names the session's lifetime filter as text, so a wrong name fails at the start, not in the compiler. Task 4 starts the release.
5. **A file left behind:** a merge of an older branch could bring back `app/controllers/Secured.scala`. `SourceScan` refuses one path in two modules, and `AppClasses` one class.

---

## First PR: `cleanup/secured-split`

### Task 1: The decisions and the builders in two files

**Files:**
- Create: `app/controllers/SecuredController.scala`, `abstract class SecuredController(cc: ControllerComponents)`: the old class, from its comment to its end
- Modify: `app/controllers/Secured.scala` (the object alone); the controllers that extend the class and `LoginResults`' self type; `services/app/services/LogSafe.scala`; `app/controllers/FormRefusal.scala`
- Test: `test/controllers/site/http/{SecuredSpec,DenialContestReasonSpec}.scala` (the class's name), `test/security/access/SeriesReachGuardSpec.scala`, `test/security/data/{CoreModuleSpec,ServicesModuleSpec}.scala` and `test/testkit/AppClasses.scala` (`classOf[SecuredController]` for the root's classes), `test/services/site/LogSafeSpec.scala`

**Interfaces, produced:**
- `LogSafe.identifier(value: String): String`, the body of `FormRefusal`'s, which stays and calls it.
- `Secured` logs `json_error` with a logger of its own, of the same name, `support.event`.

- [ ] **Step 1:** Write the failing test in `LogSafeSpec`:

```scala
"a field name or a message key in a log line" should {
  "keep only an identifier's characters, at most 100" in {
    (LogSafe.identifier("error.rate[0]_x-1") === "error.rate[0]_x-1") and
      (LogSafe.identifier("a b\n\"é") === "a?b???") and
      (LogSafe.identifier("x" * 101) must haveSize(100))
  }
}
```

- [ ] **Step 2:** sbt: `testOnly` that spec: it doesn't compile, `identifier` is not a member of `LogSafe`. With the test left out, sbt: `testOnly security.* testkit.* controllers.site.* controllers.*AuthorizationSpec controllers.account.* api.* graphql.* views.site.* services.site.*`; note the totals.
- [ ] **Step 3:** Split the file and make the changes. Compare: the lines of the two new files, without imports, against the old file's. The only differences are the class's name and the lines of `supportLogger` and `identifier`.
- [ ] **Step 4:** `SeriesReachGuardSpec` fails and names both files. Divide the entry: `Secured.scala` 3 (`realAdminOf`'s two lines and `realAdminIn`), `SecuredController.scala` 2 (the permission's definition). Nothing else in it changes.
- [ ] **Step 5:** `object Secured` names no page: `grep -nE "views\.|routes\.|RoundList|Html" app/controllers/Secured.scala` finds comments only.
- [ ] **Step 6:** sbt: the tests of step 2: 0 failed, the same totals and one more.
- [ ] **Step 7:** The documents that name the class: `CLAUDE.md`, secure-coding §9, the review checklist, testing practices. `python3 scripts/docs-links.py` passes.
- [ ] **Step 8:** Commit "Secured split: the decisions apart from the action builders". The full suite with `fmtCheck`; an independent review with the security checklist; push, open the PR.

---

## Second PR: `feature/web-auth-module`

Starts from `master` with the first PR merged.

### Task 2: The module and its boundary

**Files:**
- Modify: `build.sbt`, `project/BuildIdentity.scala` (`SourcePaths` gets `"web-auth"`), `test/deployment/BuildIdentitySpec.scala`, `test/testkit/{AppClasses,AppClassesSpec}.scala`
- Move to `web-auth/app/`, same path below it: `app/controllers/{Secured,SessionLifetime,ProviderProof,PageStyle,ThemeCookies}.scala`; `app/modules/{RequestTiming,BlockingExecutionContext,VoteExecutionContext,SignInExecutionContext,SessionLifetimeFilter,SessionUpgradeWindow}.scala`
- Create: `test/security/access/WebAuthModuleSpec.scala`

**The project,** modelled on `services`: `lazy val webAuth = (project in file("web-auth"))`, `name := "wlxjury-web-auth"`, `.dependsOn(services)`, the same libraries, `sharedResolution`, the remote cache's settings with `services`' id as its upstream. The root depends on and aggregates it, and has its id in its own `remoteCacheKey(Compile, …)`.

`AppClasses.locations` gets `Secured.getClass` for the module; `SecuredController` stays the root's.

**The rules of `WebAuthModuleSpec`:**

- the module's classes, read with `AppClasses.naming`, use none of Play's server, router, cache and HTTP client, `play.filters`, Twirl, Tapir, Sangria and Guice. Allowed of `AppClasses.WebPackages`: `play.api.mvc`, `play.mvc`, `play.api.http` and `play.api.inject`, the last in `RequestTimingFilter` only (its stop hook);
- the root's classes use what is refused, so the scan is not vacuous;
- the module's files are exactly the eleven above: a new one is a decision.

- [ ] **Step 1:** On the branch's start, sbt: `export root/Runtime/externalDependencyClasspath`; keep the sorted jar names.
- [ ] **Step 2:** Move the files with `git mv`; change `build.sbt`. Commit both together: "Module web-auth: the session and the permission decisions (modularization M3)".
- [ ] **Step 3:** sbt: `webAuth/compile`, `Test/compile`. The root's jar list is step 1's.
- [ ] **Step 4:** sbt: `testOnly testkit.AppClassesSpec deployment.BuildIdentitySpec`: both fail, for the missing module. Fix them; they pass.
- [ ] **Step 5:** Write `WebAuthModuleSpec`; see it fail with a method that returns `play.twirl.api.Html` planted in `Secured`; remove the plant.
- [ ] **Step 6:** sbt: `testOnly security.* deployment.* testkit.* controllers.site.* controllers.*AuthorizationSpec api.* graphql.*`: 0 failed, no allowlist changed.
- [ ] **Step 7:** Commit "Module web-auth: its boundary checked".

### Task 3: The documents

**Files:** `CLAUDE.md` (layers, where `Secured` is), `docs/testing/practices.md` (§1.8d, the packages' table), `docs/workflow/practices.md` §4.8, `docs/deployment.md` (build ID), `docs/performance/practices.md` (request timing), the design's §4 and §7, the roadmap

- [ ] **Step 1:** Change them; `python3 scripts/docs-links.py` passes. Commit "Docs: the web-auth module".

### Task 4: The whole application

- [ ] **Step 1:** The full suite with `fmtCheck`: 0 failed.
- [ ] **Step 2:** `sbt run`: a changed line in `web-auth/app/` is picked up at the next request, and a compile error there shows Play's error page.
- [ ] **Step 3:** `sbt dist`: the ZIP has `lib/org.intracer.wlxjury-web-auth-….jar`. Its application starts, with `-Dwlxjury.allowedHosts=localhost`, `-Ddb.default.migration.auto=true` and an empty database, and answers `/health/ready`.
- [ ] **Step 4:** The browser specs `access sign-in passwords guards navbar pages theme`, Chromium and Firefox.
- [ ] **Step 5:** An independent review; push, open the PR.

## Left for M4

What `api` and `graphql` still take from the pages' side after this: `ReadinessController.isLocal` (`ApiAuth`), `RoundList` (`RoundQueries`), and `CsrfModule`'s and the error handlers' use of `api`, which stay in the root.

## Risks

- **Open pull requests:** none of #608, #626 and #489 changes a file that moves here (checked 2026-12-31). A controller that a branch adds has to extend `SecuredController`; the compiler says so.
- **Undo:** revert the second PR, then the first if need be (the first alone would bring the class `Secured` back beside the module's object); no data, setting or migration changes. Sessions go on: the keys and the cookie don't change.
