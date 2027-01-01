# Source roots (modularization M0) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The guards that scan the sources see every module's sources, and go on doing so when files move between modules.

**Architecture:** sbt gives the tests the source folders of the application and of every project it depends on, in one system property. `security.SourceScan` is the only reader of those folders. A module keeps its sources in `<module>/app/`, and a file's path in the guards starts at `app/`, so an allowlist entry stays the same when its file moves.

**Tech Stack:** sbt 1, Scala 2.13, specs2.

**Spec:** [2026-12-30-modularization.md](2026-12-30-modularization.md) §7, step M0.

## Global Constraints

- No application source changes; no guard's rule or allowlist gets weaker. A new hit in `flow` is fixed, or allowlisted for that file with a reason.
- Branch `cleanup/source-roots` from `origin/master`, a worktree of its own. No changelog fragment (no visible change).
- sbt only as `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++= Seq("-Dfile.encoding=UTF-8")' '<command>'`. "sbt: X" below is that line with X as the command.
- Imports, not full names. `sbt fmt` before each commit. Commits by `git commit -F <file> -- <paths>`.

## Review Focus

1. **The property is missing** (a run from an IDE): the guards fail and name the property; they never scan nothing and pass. Task 1.
2. **A root in the list holds no Scala file:** a failure naming it. Task 1.
3. **Two modules hold the same `app/…` path:** a failure naming both files, since one allowlist entry would cover both. Task 1.
4. **A new spec walks `app/` by itself** and misses the modules: a test names the spec. Task 2.
5. **A module outside `BuildIdentity.SourcePaths`:** a dirty tree there would pass as clean: a test names the root. Task 1.

---

### Task 1: The roots, and `SourceScan` over them

**Files:**
- Modify: `build.sbt` (beside the other `Test / javaOptions`)
- Modify: `test/security/SourceScan.scala`
- Create: `test/security/SourceScanSpec.scala`
- Modify: `test/deployment/BuildIdentitySpec.scala`

**Interfaces:**
- Produces, in `security.SourceScan`:
  ```scala
  val RootsProperty = "wlxjury.source-roots"
  def rootsOf(property: Option[String]): Seq[String]            // throws IllegalStateException naming RootsProperty if None or blank
  lazy val roots: Seq[String]                                   // rootsOf(sys.props.get(RootsProperty))
  def read(root: String, extensions: String*): Seq[Source]      // the text as it is
  def files(root: String, extensions: String*): Seq[Source]     // read, then stripComments (as today)
  private[security] def readIn(roots: Seq[String], root: String, extensions: Seq[String]): Seq[Source]
  ```
- What `root` means: `"app"` is all roots; `"app/…"` is that folder in each root that ends in `app`; anything else (`"test"`, `"public/javascripts"`) is a plain folder, as today.
- A path from a root that ends in `app` starts at `app/` (`core/app/db/X.scala` is `app/db/X.scala`). From another root it is the repository's path (`flow/src/main/scala/flow/Phase.scala`).

- [ ] **Step 1: Write the failing tests** in `SourceScanSpec`, on folders made with `Files.createTempDirectory`:

```scala
"read every root's files for \"app\", a module's paths starting at app/" in {
  // given <tmp>/app/a/A.scala, <tmp>/core/app/b/B.scala, <tmp>/flow/src/main/scala/F.scala
  readIn(roots, "app", Seq(".scala")).map(_.path) must contain(
    exactly("app/a/A.scala", "app/b/B.scala", endWith("flow/src/main/scala/F.scala")))
}
"read a folder of app/ in each module that has it" in {
  readIn(roots, "app/b", Seq(".scala")).map(_.path) === Seq("app/b/B.scala")
}
"refuse a root without a Scala file, naming it" in {
  readIn(roots :+ emptyRoot, "app", Seq(".scala")) must throwAn[IllegalStateException].like {
    case e => e.getMessage must contain(emptyRoot) }
}
"refuse the same app/ path in two modules, naming it" in {
  readIn(rootsWithTheSameFile, "app", Seq(".scala")) must throwAn[IllegalStateException].like {
    case e => e.getMessage must contain("app/a/A.scala") }
}
"refuse a run without the property" in {
  forall(Seq(None, Some(""), Some(" ")))(rootsOf(_) must throwAn[IllegalStateException](message = "wlxjury.source-roots"))
}
"have the application's and flow's folders in this build" in {
  roots must contain(allOf("app", "flow/src/main/scala"))
}
```

  In `BuildIdentitySpec`: `forall(SourceScan.roots)(root => BuildIdentity.SourcePaths must contain(root.takeWhile(_ != '/')))`.

- [ ] **Step 2: Run them.** sbt: `testOnly security.SourceScanSpec deployment.BuildIdentitySpec`. Expected: a compile error, `readIn` is not a member.
- [ ] **Step 3: Add the property to `build.sbt`.** `Test / javaOptions += s"-Dwlxjury.source-roots=…"`, the value being `Compile / scalaSource` of `ScopeFilter(inDependencies(ThisProject), inConfigurations(Compile))` (it includes the project itself), relative to the root's `baseDirectory`, `/`-separated, sorted, joined by `,`. The projects come from the dependencies, never from a list by hand.
- [ ] **Step 4: Write `rootsOf`, `roots`, `readIn`, `read` and `files`** with the signatures above.
- [ ] **Step 5: Run the tests of step 2.** Expected: all pass.
- [ ] **Step 6: Run the guards that use `SourceScan`.** sbt: `testOnly security.access.RouteAuthSpec security.access.RoleValuesSpec security.access.SeriesReachGuardSpec security.data.* security.output.* controllers.round.header.RetiredRoundPagesSpec controllers.site.http.PageCsrfTokenSpec db.VoteRowLockSpec`. Expected: all pass, or a hit in a `flow/…` path, handled as the Global Constraints say.
- [ ] **Step 7: Drop `SessionDefaultsSpec`'s own `replaceFirst("^.*?(app/)", "$1")`** (line 57): the paths already start there. Run that spec again. Expected: pass.
- [ ] **Step 8: Commit.**

### Task 2: The specs that walk `app/` themselves

**Files:**
- Modify, each to read through `SourceScan.read` (they strip comments their own way or not at all, which stays): `test/views/scripts/TemplateSources.scala`, `test/views/texts/MessagesCompletenessSpec.scala`, `test/views/texts/HelpLinksSpec.scala`, `test/views/texts/ExternalLinksViewSpec.scala`, `test/views/site/StyleViewSpec.scala`, `test/views/site/JobStatusViewSpec.scala`, `test/views/bs/CategorySuggestViewSpec.scala`, `test/views/bs/CollapsibleIndicatorViewSpec.scala`, `test/controllers/site/assets/AssetDigestSpec.scala`, `test/services/imports/commons/AnonymousBotsSpec.scala`
- Modify: `test/security/SourceScanSpec.scala`

**Interfaces:**
- Consumes: `SourceScan.read(root, extensions*)` from task 1.

- [ ] **Step 1: Write the failing test** in `SourceScanSpec`:

```scala
"be the only reader of the application's sources in the tests" in {
  val ownWalk = """(?:Paths\.get|new File|Path\.of)\(\s*"app(?:["/])""".r
  SourceScan.hits(SourceScan.files("test", ".scala").filterNot(_.path.contains("/SourceScan")), ownWalk) must beEmpty
}
```

- [ ] **Step 2: Run it.** sbt: `testOnly security.SourceScanSpec`. Expected: FAIL, naming the ten files above.
- [ ] **Step 3: Change the ten files.** Their assertions stay as they are.
- [ ] **Step 4: Run** `SourceScanSpec` and the specs of the changed files (for `TemplateSources`: `NoInlineScriptsSpec`, `NoInlineStylesSpec`). Expected: all pass.
- [ ] **Step 5: Commit.**

### Task 3: The guards see `flow`, and the rule is written down

**Files:**
- Modify: `docs/testing/practices.md` (the section on guard specs), `docs/security/secure-coding.md` §21, `docs/plans/2026-12-30-modularization.md` §4 and §7

- [ ] **Step 1: Plant a violation in `flow` for each guard in turn,** uncommitted, and note which find it: `RawSqlSpec` (`MessageDigest`), `LogHygieneSpec` (a log line with an email), `ErrorTextSpec` (`getMessage` shown), `ExportsSpec` (`CSVWriter`), `RawHtmlSinksSpec` (`Html(`), `AnonymousBotsSpec` (`MwBot.fromHost(`). Expected: each fails and names the `flow/…` file. A guard that doesn't is fixed. Remove the plants: `git status --short flow` prints nothing.
- [ ] **Step 2: Write the rule** in the two practices docs: a new module's sources are in `<module>/app/`; a guard reads them through `SourceScan`; the list comes from the build. In the plan's §4, add the `<module>/app/` layout to "Rules for all of them"; in §7, name step 1's result.
- [ ] **Step 3: Record what stays:** `conf/routes` is read by `RetiredRoundPagesSpec`, `ApiRouterGuardSpec`, `SecurityHeadersSpec` and `AppRoutes`, and `flow.ViewScan` reads `app/views` by path. Neither moves before M5, whose row in §7 gets a line naming them.
- [ ] **Step 4: Run** `python3 scripts/docs-links.py`, then the full suite once: `--lock --run-gb 7 --timeout 1800`, `test`. Expected: no failures.
- [ ] **Step 5: Commit, push, open the PR** (ready for review).
