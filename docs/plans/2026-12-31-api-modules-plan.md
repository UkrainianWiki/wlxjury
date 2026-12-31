# The api and graphql modules (modularization M4) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**State:** approved by the maintainer (2026-12-31) with all five decisions as recommended. The cuts are merged (#700); the modules are built.

**Goal:** The REST API and the GraphQL API are sbt modules of their own, `api` and `graphql`, that know nothing of the server-rendered pages.

**Architecture:** `graphql → api → web-auth`. Three references to the root are cut first (the first PR). Then the files move, and Tapir and Sangria become the modules' libraries (the second PR). `ApiRouter`, which mounts both, stays in the root. No answer of either API changes.

**Tech Stack:** sbt 1, Scala 2.13, Play 3, Tapir 1.11, Sangria 4, ScalikeJDBC, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §4 and §7, step M4. The model is [M3's plan](2026-12-31-web-auth-module-plan.md).

## What a trial showed (2026-12-31)

In a throwaway worktree at `207d0f5d` the cuts, both modules and the moves were made in full:

- **Three references had to be cut:**
  - `ApiAuth` asks `ReadinessController.isLocal` whether a server-only token is used from the server itself;
  - `RoundQueries` builds a `RoundList`, the pages' class of 1,256 lines, only to take its query;
  - `CallerRoutes`, which `GraphQLController` implements, is in `ApiRouter`'s file, and `ApiRouter` takes `GraphQLController`.
- **Both modules compile.** `api` has Tapir and no Sangria; `graphql` has both. Neither has Guice, Netty, Play's filters or the webjars. `play-server` comes with Tapir's Play interpreter. Twirl's library is on every module's classpath, since `play` brings it, so the build alone doesn't keep templates out: a guard has to.
- **The module's classes use of the web's packages** only `play.api.mvc`, `play.api.http` and Tapir (`api`), and `play.api.mvc`, `play.api.http`, `play.api.routing` and Sangria (`graphql`).
- **The application and all tests compile.** Of the guards and the API, GraphQL, list and HTTP specs, 785 of 789 examples passed. The four that failed are lists that must learn of the new files, or look for Tapir and Sangria in the root: two each in `ServicesModuleSpec` and `WebAuthModuleSpec`.

Not tried: the full suite, `sbt run`, the release and the browser specs.

## Decisions (the maintainer, 2026-12-31: all as recommended)

1. **Two pull requests again:** the cuts, then the move of both modules. *Recommended.* The first is where a mistake could be, and it stays small to read.
2. **The list's query is one class, `controllers.RoundQuery`, in `services`,** which `RoundList` and GraphQL both use. *Recommended.* The alternative is that GraphQL builds its own `SelectionQuery`: less to move, but then a new order or filter on the pages could differ from GraphQL's, and a page's cursor holds the order's columns.
3. **`isLocal` moves to `web-auth` as `LoopbackClient.is`,** the same body, called by the readiness check and `ApiAuth`. *Recommended.* It decides about access, so there should be one of it.
4. **The tests get a step of their own, right after M4 and before M5.** *Recommended;* see the next section.
5. **M4's own specs stay in `test/`** until that step. *Recommended.*

## The tests

The question (the maintainer, 2026-12-31): the main sources are split by module; what about the tests? So far they all stay in the root's `test/` (the design's §7). So a change in `core` can't be tested without compiling the pages and every spec, and nothing shows that a module works without the ones above it.

Measured on the trial's compiled classes: the highest module each of the 607 timed specs reaches, itself or through the helpers it uses.

| Module | Specs, by their own references | Specs, helpers counted | Their time in one full run |
|---|---|---|---|
| `core` | 137 | 50 | 46 s |
| `services` | 144 | 191 | 326 s |
| `web-auth` | 58 | 74 | 152 s |
| `api` | 6 | 6 | 3 s |
| `graphql` | 5 | 4 | 6 s |
| root | 257 | 282 | 765 s |

- **325 of 607 specs** (533 of 1,298 s) need nothing of the root.
- **The shared helpers are in the way.** No spec that uses the shared test database stays in `core`: the harness itself uses `services`, in two places (`testkit.LiveWikimedia` takes `Global`, `db.scalikejdbc.TestDb` takes `ImageService`). The harness has to be divided first.
- **97 specs need neither the database nor Play's test library** (50 in `core`, 46 in `services`, 1 in `web-auth`). They can move first.

This is also step G, "test-only split", of the [test cost plan](2026-11-30-test-framework-evaluation.md) §5.4, next in its order. It looked for a border between groups of specs; the modules are that border now.

**The step, `module-tests`,** with a plan and a trial of its own:

1. The harness as modules for tests only: what needs `core` alone, what needs `services`, and what starts the application.
2. The specs without a database move to `<module>/test/`.
3. The specs on the test database move, if the trial shows that a full run gets no slower: each forked JVM has its own MariaDB, and today's balancing of the forks (`project/test-durations.tsv`) knows one project.
4. The guards that read all modules, the view specs and those that start the whole application stay in the root.

To be shown by that trial: `testOnly x.y.Spec` from the root still finds a spec; the same number of examples; coverage, the durations file, the serial group and the test warts for every module; the time and memory of a full run.

Why after M4: M4 is small and changes no spec's place. Why before M5: M5 moves the pages, and their specs would otherwise be moved without a pattern to follow.

## Global Constraints

- No rule changes: no permission, denial, log line, status, answer body or GraphQL schema. A test's assertion that has to change is a finding: stop and report it. Changed names, imports and the lists of files named below are expected.
- No guard's rule gets weaker.
- Read [secure-coding.md](../security/secure-coding.md) §9 and §11 and [api.md](../api.md) before Task 1. Each PR is reviewed with the [security checklist](../security/review-checklist.md).
- Packages keep their names. A moved file is moved with `git mv`, and that commit changes nothing else in it.
- The jars of the release stay the same but for the two modules' own. `conf/db/migration/` isn't touched.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.
- sbt only through `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' '<command>'`. "sbt: X" below is that line with X as the command.
- No changelog fragment: nothing visible changes.

## Review Focus

1. **The list's query:** `RoundList` passes every one of its conditions on to `RoundQuery`. One left out would show files that the filter should hide (the hidden rounds' comments, the author, the country).
2. **A server-only token** is still refused from another address and with a forwarding header.
3. **Every route under `/api` asks for its caller.** `ApiRouterGuardSpec` keeps its assertions.
4. **The scans that prove a guard isn't vacuous** look for Tapir and Sangria where they are now, instead of no longer looking for them.
5. **A file left behind:** a merge of an older branch could bring back a file of `app/api/` or `app/graphql/`. `SourceScan` refuses one path in two modules; the new guard, any file there but `ApiRouter.scala`.

---

## First PR: `cleanup/api-cuts`

### Task 1: The list's query apart from the list

**Files:**
- Create: `services/app/controllers/RoundQuery.scala`, `test/controllers/round/files/list/RoundQuerySpec.scala`
- Modify: `app/controllers/RoundList.scala`, `app/graphql/RoundQueries.scala`, `test/security/data/ServicesModuleSpec.scala` (`Values` gets `RoundQuery`)

**Interfaces, produced:**

```scala
final case class RoundQuery(round: Round, asUserId: Long, region: Option[String] = None,
    filter: VoteFilter = VoteFilter.All, order: ListOrder = ListOrder.ByRate, details: Boolean = false,
    commentsOnly: Boolean = false, commentsReport: Boolean = false, commentsRound: Option[Long] = None,
    commentsBy: Option[Long] = None, monument: Option[String] = None, author: Option[String] = None,
    pageIds: Option[Seq[Long]] = None, hiddenCommentRounds: Seq[Long] = Nil) {
  def aggregateBinary: Boolean
  def binaryOrder: BinaryOrder
  def rankKey: RankKey
  def query: SelectionQuery
}
```

The bodies are `RoundList`'s, with `orderColumns`, private as there. `RoundList` keeps the four members, each a call of its `RoundQuery`, so its users and their tests don't change.

- [ ] **Step 1:** Write `RoundQuerySpec` against today's `RoundList.query`, and see it pass: for a juror's list and all the jurors', a yes/no and a rated round, each `GalleryView`, and each condition set alone (region, filter, order, comments, scope, commenter, monument, author, country with its files, hidden rounds), the whole `SelectionQuery` as an expected value written out, not computed.
- [ ] **Step 2:** Make the cut. The spec passes unchanged. Then leave each condition out of `RoundList`'s call in turn: the spec fails each time.
- [ ] **Step 3:** `RoundQueries` takes `RoundQuery` in place of `RoundList`, in both places. `grep -n RoundList app/graphql/*.scala` finds nothing.
- [ ] **Step 4:** sbt: `testOnly controllers.round.files.* db.scalikejdbc.round.files.* graphql.* security.data.*`: 0 failed.
- [ ] **Step 5:** Commit "The list's query apart from the pages' list".

### Task 2: The loopback check and `CallerRoutes`

**Files:**
- Create: `web-auth/app/controllers/LoopbackClient.scala` (`object LoopbackClient { def is(request: RequestHeader): Boolean }`), `app/api/CallerRoutes.scala`
- Modify: `app/controllers/ReadinessController.scala`, `app/api/{ApiAuth,ApiRouter}.scala`
- Docs: `docs/operations/practices.md` (names `ReadinessController.isLocal`)
- Test: `test/controllers/site/http/ReadinessControllerSpec.scala` (the name), `test/security/access/WebAuthModuleSpec.scala` (`Files` gets `LoopbackClient`)

- [ ] **Step 1:** Move `isLocal`'s body and comment, and the trait, unchanged. No forwarding method stays in `ReadinessController`.
- [ ] **Step 2:** sbt: `testOnly api.* graphql.* security.* controllers.site.http.*`: 0 failed.
- [ ] **Step 3:** Commit "The loopback check and CallerRoutes in files of their own". The full suite with `fmtCheck`; an independent review with the security checklist; push, open the PR.

---

## Second PR: `feature/api-modules`

Starts from `master` with the first PR merged.

### Task 3: The modules and their boundary

**Files:**
- Modify: `build.sbt`, `project/BuildIdentity.scala` (`SourcePaths` gets `"api"` and `"graphql"`), `test/deployment/BuildIdentitySpec.scala`, `test/testkit/{AppClasses,AppClassesSpec}.scala`, `test/security/data/ServicesModuleSpec.scala`, `test/security/access/WebAuthModuleSpec.scala`
- Move to `api/app/api/`: `Api`, `ApiAuth`, `ApiFailure`, `CallerRoutes`, `DiagnosticsJson`, `JsonFormat`
- Move to `graphql/app/graphql/`: `GraphQLContext`, `GraphQLController`, `GraphQLSchema`, `PlayJsonMarshalling`, `QueryLimits`, `RoundQueries`
- Create: `test/security/access/ApiModulesSpec.scala`

**The projects,** modelled on `webAuth`: `api` (`file("api")`, `wlxjury-api`, on `webAuth`) and `graphql` (`file("graphql")`, `wlxjury-graphql`, on `api`), with `sharedResolution` and the remote cache's settings, the module below as the upstream. The four Tapir lines of the root's `libraryDependencies` become `apiLibraries`, Sangria's `graphqlLibraries`, each with its comment. The root depends on and aggregates both, and has their ids in its own `remoteCacheKey(Compile, …)`.

`AppClasses.locations` gets `ApiAuth.getClass` and `GraphQLSchema.getClass`.

**The rules of `ApiModulesSpec`,** read with `AppClasses.naming`:

- `api`'s classes use of `AppClasses.WebPackages` only `play.api.mvc`, `play.api.http` and Tapir; `graphql`'s only `play.api.mvc`, `play.api.http`, `play.api.routing` and Sangria. Neither names Twirl or `views.html`;
- the scan is not vacuous: `api`'s classes name Tapir, `graphql`'s Sangria, the root's what both are refused;
- each module's files are exactly those above, and `app/api/` has `ApiRouter.scala` alone, `app/graphql/` nothing.

In `ServicesModuleSpec` and `WebAuthModuleSpec` the check that the scan isn't vacuous reads the root's classes and the two modules' together, with the same list of packages as today.

- [ ] **Step 1:** On the branch's start, sbt: `export root/Runtime/externalDependencyClasspath`; keep the sorted jar names.
- [ ] **Step 2:** Move the files with `git mv`; change `build.sbt`. Commit both together: "Modules api and graphql (modularization M4)".
- [ ] **Step 3:** sbt: `api/compile`, `graphql/compile`, `Test/compile`. The root's jar list is step 1's.
- [ ] **Step 4:** sbt: `testOnly testkit.* deployment.* security.*`: what fails is a list named above. Fix them; they pass.
- [ ] **Step 5:** Write `ApiModulesSpec`; see it fail with a method that returns `play.twirl.api.Html` planted in `ApiAuth`, then in `GraphQLSchema`; remove the plants.
- [ ] **Step 6:** sbt: `testOnly security.* deployment.* testkit.* controllers.site.* controllers.*AuthorizationSpec api.* graphql.*`: 0 failed, no allowlist changed.
- [ ] **Step 7:** Commit "Modules api and graphql: their boundary checked".

### Task 4: The documents

**Files:** `CLAUDE.md` (layers; where the REST API is), `docs/api.md`, `docs/testing/practices.md` (§1.8d's module list), `docs/workflow/practices.md` §4.8, `docs/deployment.md` (build ID), the design's §4 and §7, the roadmap

- [ ] **Step 1:** Change them; `python3 scripts/docs-links.py` passes. Commit "Docs: the api and graphql modules".

### Task 5: The whole application

- [ ] **Step 1:** The full suite with `fmtCheck`: 0 failed.
- [ ] **Step 2:** `sbt run`: a changed line in `api/app/` and in `graphql/app/` is picked up at the next request, and a compile error there shows Play's error page.
- [ ] **Step 3:** `sbt dist`: the ZIP has both modules' jars. Its application starts, with `-Dwlxjury.allowedHosts=localhost`, `-Ddb.default.migration.auto=true` and an empty database, and answers `/health/ready` with 200, `/api/docs/` with Swagger UI, `/api/contests` signed out with 401, and `POST /api/graphql` with 403 (`csrf`) without a session or token and 401 with an unknown Bearer token.
- [ ] **Step 4:** The browser specs of the lists and the guards, Chromium and Firefox.
- [ ] **Step 5:** An independent review; push, open the PR.

## Risks

- **Open pull requests:** #608 (the Scala 3 port) changes `app/api/Api.scala` and `build.sbt`, #489 `build.sbt`; git carries the first over to the moved file, since the move changes nothing in it. #626 and #304 change no file that moves (checked 2026-12-31).
- **Undo:** revert the second PR, then the first if need be; no data, setting or migration changes.
