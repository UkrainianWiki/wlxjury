# The web module (modularization M5) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** done (#706, #707); approved by the maintainer (2026-12-31) with all five decisions as recommended.

**Goal:** The Twirl pages, their controllers and their routes are an sbt module of their own, `web`. The root keeps the wiring, the configuration and the mount of the APIs.

**Architecture:** `web → web-auth, flow`. It doesn't see `api` or `graphql`, nor they it. The root's `conf/routes` has two lines: `/api`, then the pages' routes file. First the routes are split and the guards that read them follow (the first PR); then the files move, unchanged (the second PR). No address, page or permission changes.

**Tech Stack:** sbt 1, Scala 2.13, Play 3 (its routes compiler and Twirl), specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4 and §7, step M5. The model is [M4's plan](2026-12-31-api-modules-plan.md).

## What a trial showed (2026-12-31)

In a throwaway worktree at `35c3256c` the module, the routes and the moves were made in full:

- **No code has to be cut.** `app/controllers` and `app/views` (328 files) use nothing that stays in the root. The module compiled at the first attempt, and so did the root and all tests.
- **18 sources stay in the root:** `app/modules/` (13), `ApiRouter`, `ErrorHandler`, `CsrfErrorHandler`, and what Play generates for two lines of routes.
- **The routes work split in two files.** This was the open question of the design (§4). Play generates `controllers.routes` in the module, and the root includes `web.Routes` after `/api`.
- **The full suite:** 7,013 of 7,067 examples passed, 44 did not, 10 were skipped. 39 of the 44 come from one test helper: `views.AppRoutes` builds the router without its controllers and didn't expect a nested routes file. The other 5 are lists that have to learn of the module. With both changed, the 1,243 examples of `security`, `deployment`, `testkit`, `views` and `controllers.site` passed.
- **The release:** one jar more. Its application starts on an empty database and answers as before: readiness for any Host name, the redirects to sign in, a trailing slash, 404, a refused Host, the fingerprinted assets, `/api/docs/`, and 401 and 403 of the APIs.
- **`sbt run`** picks up a changed template and a changed route of the module, and shows Play's page for a compile error there.

**Two guards would have gone blind, and passed.** Both read `conf/routes` as a file:

- `SecurityHeadersSpec` refuses a route marked `nocsrf` or `nocsp`;
- `ApiRouterGuardSpec` refuses any other route under `/api`.

After the split that file has two lines, so neither would see a page's route again. This is the real risk of the step, so the first PR deals with it before anything moves.

**Read by path as well:** `.gitattributes` (templates always checked out with LF: the policy allows the inline scripts by their SHA-256, so on Windows a page's scripts would be blocked), `scripts/deployment/test_release_script.py` (`Guide.scala`), Jest's `theme-switch.test.js` (`layout.scala.html`), `flow`'s `ViewScan` and four of its specs, `RetiredRoundPagesSpec`.

Not tried: the first PR alone (the split routes while both files are in the root's `conf/`), the browser specs, coverage, the shared compile cache, the release script's tests, the time of a full run against `master`'s.

## What it brings, and what it doesn't

- The compiler keeps the pages and the APIs apart, in both directions. Today only the APIs' side is kept.
- The root shows in 18 files how an installation is put together. M6 needs that: it binds the account modules there, or leaves them out.
- **It doesn't make Vue easier by itself** (the design, §4). What does is a rule in a service that both a page and an API can call.
- Nothing gets faster by design; compile times were not compared.

## Decisions (the maintainer, 2026-12-31: all as recommended)

1. **Two pull requests:** the routes and their guards, then the move? *Recommended: yes.* The first is where a guard could go blind, and it stays small to read. The second is then renames, the build and lists.
2. **`public/` stays in the root?** *Recommended: yes.* Play serves a module's assets below another folder, so every asset's address would change, and Jest, ESLint, the coverage and the browser tests read `public/` by path. The alternative is a module that has its scripts beside its templates, for much more change. It can be done later by itself.
3. **`ErrorHandler` and `CsrfErrorHandler` stay in the root?** *Recommended: yes.* They answer for both: a page's error with a page, an API's with JSON. In `web` they would make it depend on `api`.
4. **The messages stay in the root's `conf/`?** *Recommended: yes.* The services' and the APIs' texts are in the same four files, and the message guards read them there.
5. **The pages' specs stay in `test/` for now?** *Recommended: yes.* By their compiled references about 83 specs (141 s of a full run) could go to `web/test/`, and a few more to `web-auth/test/`. The other 332 of the root start the application or read all sources. It should be a step of its own with a trial, as `module-tests` was, or be left out: it brings order, not speed.

## Global Constraints

- No rule changes: no address, permission, denial, log line, status, header or text. A test's assertion that has to change is a finding: stop and report it. Changed paths and the lists named below are expected.
- No guard's rule gets weaker, and none passes by reading less than before.
- Read [secure-coding.md](../security/secure-coding.md) §6, §9 and §11 before Task 1. Each PR is reviewed with the [security checklist](../security/review-checklist.md).
- Packages keep their names. Files move with `git mv`, in a commit that changes nothing in them.
- The jars of the release stay the same but for the module's own. `conf/db/migration/` isn't touched.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.
- sbt only through `scripts/agent-check.py --lock` with the Commons credentials unset (CLAUDE.md, "Running checks as an agent"). "sbt: X" below is that with X as the command.
- No changelog fragment: nothing visible changes.

## Review Focus

1. **Every route is still seen by every guard:** the same number of routes, by method, pattern and action, before and after. `RouteAuthSpec` and `SignedOutSpec` read them from the compiled router, the two guards above from the files.
2. **The order:** `/api` before the pages, whose last route matches every path that ends with a slash.
3. **`+ anyhost`** still applies to the readiness route only.
4. **A file left behind:** a merge of an older branch could bring back a file of `app/controllers/` or `app/views/`, which would compile in the root.
5. **Line endings:** `.gitattributes` covers the templates at their new place.

---

## First PR: `cleanup/web-routes`

### Task 1: One reader of the routes files

**Files:** `test/security/{SourceScan,SourceScanSpec}.scala`, `test/security/output/SecurityHeadersSpec.scala`, `test/api/ApiRouterGuardSpec.scala`, `test/controllers/round/header/RetiredRoundPagesSpec.scala`, `test/views/AppRoutes.scala`, `test/security/access/RouteAuthSpec.scala`

**Interface, produced:** `SourceScan.routes: Seq[Source]`, the application's routes files. It starts at `conf/routes` and follows each `->` line to a generated router, `x.Routes`, whose file is `x.routes` in the `conf/` of the root or of a module. A named file that isn't found is an error, and so is one found twice.

- [ ] **Step 1:** Keep the list of `views.AppRoutes.all` (method, pattern, action), sorted, from `master`.
- [ ] **Step 2:** Write the examples of `SourceScanSpec`: a file followed through one and through two includes; a missing one and one in two places refused; a router that isn't generated (`api.ApiRouter`) not followed; `Paths.get("conf/routes")` in another spec refused. See them fail.
- [ ] **Step 3:** Make the change. The three specs read `SourceScan.routes`. `ApiRouterGuardSpec`'s rule covers every file: one entry under `/api` in all of them together.
- [ ] **Step 4:** `AppRoutes` builds an included generated router as it builds the application's, and gives any other nulls as today. A new example of `RouteAuthSpec` compares the two views: as many routes in `AppRoutes.all` as route lines in `SourceScan.routes`.
- [ ] **Step 5:** sbt: `testOnly security.* api.* views.* controllers.round.header.*`: 0 failed. Commit "The guards read every routes file".

### Task 2: The pages' routes in a file of their own

**Files:** `conf/routes`, create `conf/web.routes`

- [ ] **Step 1:** `git mv conf/routes conf/web.routes`, without its `/api` line. The new `conf/routes`:

```
# The application's routes: the REST and GraphQL APIs (api.ApiRouter), then the pages' (web.routes), which end with a
# catch-all.
->          /api                                                                    api.ApiRouter
->          /                                                                       web.Routes
```

- [ ] **Step 2:** `AppRoutes.all` is Task 1's list.
- [ ] **Step 3:** Plant `+ nocsrf` before a route of `web.routes`, then a route `/api/x` there: `SecurityHeadersSpec` and `ApiRouterGuardSpec` fail. Remove the plants.
- [ ] **Step 4:** What names `conf/routes` where it now means the pages' file: `RetiredRoundPages`' doc, `docs/ui/practices.md`, `docs/testing/practices.md` §4, `docs/api.md`. Commit "The pages' routes in web.routes".
- [ ] **Step 5:** The full suite with `fmtCheck`; an independent review with the security checklist; push, open the PR.

If Play doesn't take the second file inside the root's own `conf/`, this task moves to the second PR, and Task 1 goes first alone.

---

## Second PR: `feature/web-module`

Starts from `master` with the first PR merged.

### Task 3: The module

**Files:**
- Move: `app/controllers/` and `app/views/` to `web/app/`, `conf/web.routes` to `web/conf/web.routes`
- Modify: `build.sbt`, `project/BuildIdentity.scala` (`SourcePaths` gets `"web"`), `.gitattributes` (`web/app/views/**`), `scripts/deployment/test_release_script.py`, `javascript-test/theme-switch.test.js`, `flow`'s `FlowTool` and its four specs, `test/deployment/BuildIdentitySpec.scala`, `test/testkit/AppClasses.scala`, `test/security/access/ApiModulesSpec.scala`
- Create: `test/security/access/WebModuleSpec.scala`

**The project,** modelled on `webAuth`: `web` (`file("web")`, `wlxjury-web`, on `webAuth` and `flow`), with the plugins `SbtTwirl` and `RoutesCompiler`. Not `PlayScala`: it would bring a release and a run of the module's own. The template imports, the routes imports and generator, and the coverage's exclusions are the root's settings by reference. The webjars and Play's `filters` become `webLibraries`. The root depends on and aggregates `web`, and has its id in its own `remoteCacheKey(Compile, …)`.

`AppClasses.locations` and `upperLocations` get the root's own class, `modules.AppModule`, beside `SecuredController`, which is `web`'s now.

**The rules of `WebModuleSpec`:**

- `web`'s classes name neither Tapir nor Sangria, nor `api/` or `graphql/`;
- the scan is not vacuous: they name Twirl and `play.api.mvc`;
- `app/` of the root holds exactly `api/ApiRouter.scala`, `ErrorHandler.scala`, `CsrfErrorHandler.scala` and the 13 files of `modules/`.

- [ ] **Step 1:** Keep the root's runtime jar list and `AppRoutes.all` from the branch's start.
- [ ] **Step 2:** `git mv`, one commit that only moves. Then `build.sbt`: sbt: `web/compile`, `Test/compile`. The jar list is step 1's.
- [ ] **Step 3:** sbt: `testOnly testkit.* deployment.* security.* api.*`: what fails is a list named above. Fix them; no allowlist changes.
- [ ] **Step 4:** Write `WebModuleSpec`; see it fail with a file planted in `app/controllers/`. Plant a violation in `web` for each of `RawSqlSpec`, `LogHygieneSpec`, `ErrorTextSpec` and `RawHtmlSinksSpec`: each finds it. Remove the plants.
- [ ] **Step 5:** `git check-attr eol web/app/views/layout.scala.html` says `lf`.
- [ ] **Step 6:** Commit "Module web (modularization M5)".

### Task 4: The documents

**Files:** `CLAUDE.md` (layers), `docs/testing/practices.md` (§1.8a, §1.8d, §1.8e), `docs/ui/practices.md`, `docs/db/practices.md`, `docs/api.md`, `docs/security/register.md` (API1), `docs/workflow/practices.md` §4.8, `docs/deployment.md` (build ID), the design's §4 and §7, the roadmap

- [ ] **Step 1:** Change them; `python3 scripts/docs-links.py` passes. Commit "Docs: the web module".

### Task 5: The whole application

- [ ] **Step 1:** The full suite with `fmtCheck`: 0 failed, as many examples as `master` and this plan's own. Its time against `master`'s in the same conditions.
- [ ] **Step 2:** Coverage: the module's lines are counted, its generated code isn't, and in CI the total is within 0.1 points of `master`'s.
- [ ] **Step 3:** The shared cache: a push, then a pull and `Test/compile` in a fresh worktree compile nothing.
- [ ] **Step 4:** `sbt run`: a template, a controller and a route changed in `web/`, and a compile error.
- [ ] **Step 5:** `sbt dist` and the start of its application, with the requests of the trial; `scripts/deployment/test_release_script.py`.
- [ ] **Step 6:** All browser specs, Chromium and Firefox: every page has moved.
- [ ] **Step 7:** An independent review; push, open the PR.

## Risks

- **Open pull requests:** #608 (the Scala 3 port) changes 21 of the files that move, and `build.sbt`; git carries the changes over, since the move changes nothing in the files. #489 changes `build.sbt`. #626 and #304 change none of them (checked 2026-12-31).
- **A new branch from before the move** that adds a file to `app/controllers/` or `app/views/`: `WebModuleSpec` refuses it.
- **Undo:** revert the second PR, then the first if need be; no data, setting or migration changes.
