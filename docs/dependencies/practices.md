# Dependencies and supply chain

What the jury tool depends on and how a dependency is added, pinned, updated and checked: Scala
libraries and sbt plugins, webjars and vendored JavaScript, npm packages for the tests, GitHub
Actions, container images and downloaded tools. Each rule has a short why and an example. The
security rule (no unused dependency, a new one reviewed) is
[secure-coding.md](../security/secure-coding.md) §19; scalawiki's pin and package are
[integrations](../integrations/practices.md) §2. **Sources:** secure-coding §19 and guard G11;
the [CI plan](../plans/2026-11-03-ci-and-scalawiki-packages.md) (pinned runner, actions and
images, the sbt-scoverage choice); `build.sbt`, `project/plugins.sbt`,
`javascript-test/package.json`; the PR series' base notes (`origin/stack/series-doc`).

## Contents

1. [Choosing a version](#1-choosing-a-version)
2. [Pinning](#2-pinning)
3. [Pekko and scalawiki](#3-pekko-and-scalawiki)
4. [Downloaded tools and checksums](#4-downloaded-tools-and-checksums)
5. [Updates](#5-updates)
6. [Licenses](#6-licenses)
7. [The vendored gallery](#7-the-vendored-gallery)
8. [Guards](#8-guards)
9. [Where the build doesn't follow these yet (for triage)](#9-where-the-build-doesnt-follow-these-yet-for-triage)

## 1. Choosing a version

**1.1 At least two weeks old.** A new dependency or a new version is one released at least 14 days
before it is merged: a library, a plugin, a webjar, an npm package, an action or an image. Check the
release date on the registry (Maven Central, npm, the action's tag, the image's tag), not the
date it was announced. One exception (the user, 2026-11-03): a security fix that can't wait may be
newer, if the PR says why and links the advisory; pin its exact version and read its changelog.
It covers base images too (the user, 2026-11-04): a container's `FROM` may move to a digest
younger than two weeks only when that digest carries nothing but security fixes of the OS or the
JRE. The PR links each advisory it fixes (the Ubuntu USN, the JDK's CVE or the image's release
note), pins the new digest, and says why the fix can't wait; a base update with anything else in
it waits the two weeks. *Why:* a compromised or broken release is usually found and pulled within
days; waiting costs little. For a base image's JRE, though, it would cost more than on a host
whose package updates patch its JRE.

**1.2 Compatible with the build, checked at the source.** Check the version against the build's
Scala, sbt and JDK before choosing it, and read its sources in `target/dep-sources/`
(`sbt extractDepSources`) before the web. *Example:* scoverage's compiler plugin is published
per full Scala version, so sbt-scoverage moves with `scalaVersion`: 2.3.1 while the build was on
2.13.15 (2.4.x starts at 2.13.16; 2.1.0 couldn't resolve at all, CI plan, "Test coverage"), 2.4.4
with 2.13.17 (dependency-updates batch, 2026-11-04) and 2.13.18 (its compiler plugin 2.5.2 has a
`_2.13.18` build; the sbt 1.13 update, #498).

**1.2c The build is Scala 3.9** (the long-term-support line) since the Scala 3 port (#608), on
scalawiki 0.8, its first Scala 3 release; the subproject `warts/` alone stays on 2.13. A library
without a Scala 3 build is not added. specs2-mock has none: a spec mocks with `mockito-scala` (`IdiomaticMockito with
ArgumentMatchersSugar`), the Mockito project's own, chosen over ScalaMock because it mocks concrete classes in
nearly the same words, and is what scalawiki uses (#608). Its specs2 module is not used: it turns any matcher into a value
implicitly, which makes `beSome(contain(…))` ambiguous under Scala 3. Gatling is Scala 2.13 still and brings 2.13 jars to the test classpath beside the
Scala 3 ones (`conflictWarning` in `build.sbt`). `DelayedInit` is gone: a library whose trait runs code after the
subclass's body through it compiles and does nothing (ScalikeJDBC's `AutoRollback`, replaced by the
function `AutoRollbackDb`). §1.2b is about the 2.13 line, kept for `warts/` and
for its reasons: Scala 3 doesn't have its miscompile (checked on 3.9.0, 2026-12-19).

**1.2b The compiler is never older than the scala-library a dependency needs.** Scala 2.13's
library is backward but not forward binary compatible: a jar built against 2.13.18 may call a
library member that 2.13.17 lacks, which fails with `NoSuchMethodError` at run time, not at
compile time. Since sbt 1.10 the newest scala-library a dependency declares is the one on the
classpath, and sbt refuses a 2.13 compiler older than it (SIP-51); sbt 1.9.6 put the compiler's
own library there instead, which hid the mismatch. So `scalaVersion` follows the newest 2.13.x
the dependency graph asks for, and the build never pins `scala-library` down with
`dependencyOverrides` (`sbt evicted` shows who asks for which). Play 3.0.12 asks for **2.13.18**
(released 2025-11-17), which the build uses since the move to sbt 1.13.1 (#498); the build
had been held at 2.13.17 for the miscompile below, on sbt 1.9.6.

**A known miscompile in 2.13.18, avoided by the code's shape.** 2.13.18 miscompiles a numeric
literal widened into varargs when the call's arguments are lifted into temporary vals, which
happens when a later parameter list's default argument is used or named arguments are given out
of order. The varargs `Seq` then holds the boxed literal (an `Integer` where a `Long` is due), and
unboxing it throws `ClassCastException` at run time; 2.13.15–2.13.17 widen it. Found by
`DistributeImagesBatchSpec` through `TestDb.createContests(10)` (2026-11-04). The repro, compiled
with `scala.tools.nsc.Main` and run:

```scala
trait S; object AutoS extends S
object R {
  def create(ids: Long*)(implicit s: S = AutoS): Seq[Long] = ids.map(_ + 1)
  def main(a: Array[String]): Unit = println(create(10)) // 2.13.18: ClassCastException
}
```

*The cause.* `NamesDefaults` lifts the arguments into vals; a single varargs argument is reset
(`resetAttrs`) and typed again as `Seq.apply(…)` without the expected element type (line 337 of
`scala/tools/nsc/typechecker/NamesDefaults.scala` in 2.13.18). Since
[scala/scala#11170](https://github.com/scala/scala/pull/11170) (in 2.13.18) the reset restores the
literal as written, before its widening, so it is typed as an `Int` again. The same mechanism is
[scala/bug#13208](https://github.com/scala/bug/issues/13208) ("untypecheck undoes numeric
widening of constants", a 2.13.18 regression found through a macro); its fix,
[scala/scala#11416](https://github.com/scala/scala/pull/11416), was closed unmerged and the issue
closed as not planned (2026-11-27). The review of #498 reproduced the failure on 2.13.19-M1, so
no release fixes it. This bug is reported as
[scala/bug#13211](https://github.com/scala/bug/issues/13211) (2026-12-19), with the repro and the
shapes below.

*Failing on 2.13.18* (each a `ClassCastException`, fine on 2.13.17; checked 2026-12-18), the
literal being one `Int` (or a `final val K = 10` constant) or one `Char`:
- a default used in any list after numeric varargs: `create(10)`, or `c(ids: Long*)(s: S = AutoS)`
  called as `c(10)()`, a leading parameter (`e(1, 10)`), a negative literal, `Double*` and
  `Float*`, a `Char` literal into `Int*`, varargs in a middle list (`mid(a: Int)(ids: Long*)(b: Int
  = 1)` called as `mid(1)(10)()`), and a constructor with a later defaulted implicit list
  (`new C(10)`);
- a default after generic varargs `g[T](xs: T*)(implicit s: S = AutoS)`, the element type fixed
  from outside: `g[Long](10)`, or `val x: Seq[Long] = g(10)`;
- named arguments out of order into numeric varargs, with no default at all: `lead(a: Int, ids:
  Long*)` called as `lead(ids = 10, a = 1)`.

Fine: two literals (`create(10, 20)`), a `Long` literal (`create(10L)`), a variable, a method
without the later list, an implicit list without a default, the same method called with an
implicit `S` in scope or the list given explicitly (the default unused), and named arguments in
order.

**So no method takes a default in any parameter list after numeric or generic (`T*`) varargs,
and no call passes named arguments out of order into numeric varargs.** The test helper that had
a default, `insertImagesFor` (and `TestDb.createContests`, removed since), takes an implicit
`db.scalikejdbc.SessionOrAuto` instead (the caller's `DBSession`, else `AutoSession`, by implicit
priority, no default). In review, `rg -U "\w\*\s*\)\s*\("` lists our varargs methods with a later
list; a library method can have the shape too, and no search of our sources sees it, hence the
check below.

*The check, on every Scala update* (and when a dependency adds a varargs method we call):
compile everything with `-Vprint:typer` and the control source, then scan the output for a lifted
varargs `val x$N: Seq[A] = …Seq.apply[B](…)` whose built element type `B` is numeric and differs
from the declared `A`. `scripts/varargs-widening.py` does the scan; its positive control,
`scripts/testdata/varargs-widening/VarargsWideningControl.scala`, has the failing shape, and the
script fails if the control isn't reported (the scan would be blind), or if anything else is
(exit 1):

```bash
python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set ThisBuild / scalacOptions += "-Vprint:typer"' 'set Test / unmanagedSources += (LocalRootProject / baseDirectory).value / "scripts/testdata/varargs-widening/VarargsWideningControl.scala"' 'Test/compile' 'Gatling/compile' 'flow/Test/compile'
python3 scripts/varargs-widening.py target/checks/<that run's log>
```

The option change makes the run (and the next ordinary compile) a full recompile. On 2.13.18
(#498, 2026-12-18): 53 lifted varargs besides the control, none of them mismatched (none in
`app/`), and the control reported.

**On each Scala 2.13 update** (a new 2.13.x, or a milestone tried), read scala/bug#13211's status
and the release notes, and run the typer scan above on the new version. Relax the rule (allow a
default after numeric or generic varargs again) only when a release fixes #13211 and the scan on
that release reports the control as built right (`Seq.apply[Long](10L)`, so the script then exits
2 as blind: the expected outcome, recorded with the update) and nothing else; until then the rule
stands, whatever the scan finds in our code.

2.13.19 is a milestone only (2.13.19-M1). 2.13.18 fixed two known regressions of 2.13.17, and
neither affected this build:
- annotations invisible to macros when the annotation class extends a class with arguments
  (scala/bug#13140, scala/scala#11173). This matters to Tapir's derived schemas, but `app/` puts
  no such annotation on a derived type;
- the `-Xlint:infer-any` false positives (scala/scala#11162). The build doesn't enable `-Xlint`.

**1.2a Java 21 is the baseline** since the Scala 3 port (#608; Java 17 before, the user, 2026-11-04):
scalawiki 0.8's class files are Java 21's. The build compiles with `-release:21` (scalac) and
`--release 21` (javac); CI, the deployment test image and the Docker image run 21, and production
must ([deployment.md](../deployment.md), "Java 21 is required"). One that needs a newer JDK (class
files above version 65, or its APIs) waits until the baseline moves. An older Java is not supported:
don't hold a version back, or add a pin, for it. `javap -v` on a class from the jar shows its level
(`major version: 65` is Java 21).

**1.3 Used, maintained, reviewed.** A new dependency is used by the code that adds it, has recent
releases and a responsive upstream, and is named in the PR's "Security" section
(`dependencies`); an unused one is removed (S10 removed `play-pac4j`, comparing `sbt dist`'s
classpath before and after). Prefer a library already on the classpath, or a few lines of own
code, to a new one.

## 2. Pinning

**2.1 Exact versions everywhere.** sbt dependencies and plugins at exact versions (no `latest`,
no ranges, no `-SNAPSHOT` but scalawiki's pinned build); webjars at exact versions (`jquery`
3.7.1, `bootstrap` 5.3.8, `tom-select` 2.6.2); Jest's tools through `javascript-test/package-lock.json`
and `npm ci` (Jest 30.5.2, its packages at `^30.5.2`), with `jsdom` 30.1.3 (released 2026-10-15)
pinned exactly: the folder's own environments (`jsdom-environment.js`, Jest's jsdom environment
given this jsdom; `node-jsdom-environment.js`, Jest's node environment with jsdom's `JSDOM`, for
specs that build their own windows) run on it, since `jest-environment-jsdom` 30 depends on jsdom
26, whose `parse5` 7 has GHSA-wp8c-jm64-5g84 (§5.4). jsdom 27.0.1 and later pull in packages
that are ES modules only (`parse5` 8; `@exodus/bytes` through `html-encoding-sniffer` is the first
a `require("jsdom")` reaches), which Jest's CommonJS runtime can't `require()` without
`--experimental-vm-modules` (Node 24.9 and later), so the environment passes `JSDOM` in and a
spec takes it from there, not from `require("jsdom")`; the browser tests' `@playwright/test` 1.64.1 (released 2026-10-14) and
`@axe-core/playwright` 4.14.0 (2026-10-15, with `axe-core` 4.14.0) at exact versions in
`browser-test/package.json` and its lockfile, the browsers being the builds that Playwright
version names (Chromium 156, Firefox 157, WebKit 27.2; CI caches them by the lockfile's hash);
the browser tests' report tools `allure` 3.21.0 (Allure Report 3, released 2026-10-16) and
`allure-playwright` 3.14.0 (2026-10-19) and `allure-js-commons` 3.14.0 (the fixture's import, a
direct dependency) at exact versions in the same files, their ~170 transitive packages locked
with `npm install --before` 14 days back (the newest `allure`, 3.22.x, was too new on 2026-11-04;
one update PR per bump, given its release rate), two of them through `overrides` (§5.4:
`dompurify` 3.5.1, `glob` 14.0.7). Test tools only, never served or packaged. The
report uses Allure 3's **allure2 plugin, not its default Awesome one** (the user, 2026-11-04):
Awesome hard-codes Google Analytics with no opt-out (upstream allure3#476 and PR #784 open),
allure2 honours `ALLURE_NO_ANALYTICS`; `browser-test/allure-offline.mjs` then fails the report on
any analytics loader or other host and adds a CSP (no CDN: checked with the network blocked,
testing §10.10). **Recheck on every Allure update;**
the compatibility lint's `eslint` 10.15.0 (2026-11-13; §5.4), `eslint-plugin-compat` 7.0.2, `globals` 17.13.0,
`stylelint` 17.16.0, `stylelint-no-unsupported-browser-features` 8.1.2, `browserslist` 4.29.4 and
`caniuse-lite` 1.0.30001817 at exact versions in `javascript-test/package.json` (all released 14
days or more before 2026-11-04; `caniuse-lite` is the data that `.browserslistrc`'s "last 2" is
read from, so updating it moves the range); Python tools at exact versions where installed
(`playwright==1.48.0`). *Why:* the same commit must build the same thing next month.

**2.1a The formatter is pinned in two places.** `project/plugins.sbt` pins the `sbt-scalafmt`
plugin (2.6.2, released 2026-07-17), and `version` in `.scalafmt.conf` pins scalafmt itself
(3.11.5, released 2026-07-27), which the plugin fetches from Maven Central through coursier;
IntelliJ and Metals read the same `version`. sbt-scalafmt 2.6.x refuses to run on sbt below
1.12.9 (the build is on 1.13.2), so the plugin was held at 2.5.6 until the sbt update; a plugin
update leaves `.scalafmt.conf` and the code as they are (2.6.2's `fmtCheck` passed with no
reformat). A new scalafmt version
reformats code: its PR runs `sbt fmt` and carries the reformat (workflow §5.5). *Why:* the
formatter's output is part of what CI checks; an unpinned formatter would fail unchanged code.

**2.1b WartRemover runs the project's own wart.** `project/plugins.sbt` pins `sbt-wartremover`
(3.6.3, released 2026-10-07), and the subproject `warts/` builds against `wartremover` of the same
version (`wartremover.Wart.PluginVersion`), the compiler plugin that loads it. The plugin is published
per full Scala version (`wartremover_<scala>`), so a `scalaVersion` update checks that a build of it
exists on Maven Central and may move the plugin with it. *Why:* the wart's classes are compiled
against the plugin's API and loaded by it, so both must be the same version.

**2.2 Actions by commit SHA.** A workflow `uses:` a third-party action by its full commit SHA, with
the tag as a comment: `sbt/setup-sbt@ecad189dd245444b9ae0a0cd5922fd938b88906f # v1.5.12`.
*Why:* a tag can be moved to other code; a SHA can't. First-party `actions/*` follow the same
rule, and every workflow and the scalawiki action pin every action this way (done 2026-11-05).
The pin is the tag's commit (`git/ref/tags/<tag>`, peeled for an annotated tag), and the
release is one whose `action.yml` says `runs.using: node24` (`gh api
repos/actions/<name>/contents/action.yml?ref=<tag>`) and is two weeks old (§1.1). On
2026-11-05: `actions/checkout` v7.0.1, `actions/setup-java` v6.1.0, `actions/setup-node`
v7.1.0, `actions/cache` (with `cache/restore` and `cache/save`) v6.1.0, `actions/upload-artifact`
v7.0.2, `actions/download-artifact` v8.0.2 and `sbt/setup-sbt` v1.5.12 (a composite action whose
own `actions/cache` is v6.1.0). setup-java v6 caches the JDK too when `cache` is set; the
workflows set no `cache` (§2.2a), so it caches nothing and the JDK comes from the runner's tool
cache. download-artifact v8 fails on a digest
mismatch (`digest-mismatch: error`), and `browser.yml`'s report sets `merge-multiple: false`
(the default) since it reads each `allure-results-*-attempt-*` artifact's own directory.
`coverallsapp/github-action` v2.3.8 (`8d6379e14d29928660c4ba802d8e85393440b329`, released
2026-07-27; a composite action, so no Node runtime of its own) sends coverage to Coveralls from
`coverage.yml` (testing practices §9.5). It downloads Coveralls' `coverage-reporter` binary from
that project's GitHub releases; the workflow pins the binary to v0.6.22 (2026-08-19) with
`coverage-reporter-version`, since the action's default is `latest`. **The action's checksum
check protects against a broken download only, not a compromised release:** it compares the
binary with `coveralls-checksums.txt` fetched from the same release, so whoever can replace the
binary there can replace the checksum too. The binary's hash can't be pinned in our workflow: the
action has no input for a local reporter, and its install step always downloads into `~/bin` and
puts that first on `PATH`, so a binary we verify ourselves would not be the one it runs. The only
way to pin the hash would be to drop the action and run the reporter ourselves. The hash checked
on 2026-11-05, for comparison on the next update: `coveralls-linux-x86_64.tar.gz` v0.6.22,
SHA-256 `cd042b63bcb2c03fd0fd3372c040507331f5013a997828071e2ab7f9584fc7d6` (recomputed from the
download, equal to the release's checksum file). The step runs only when Coveralls is enabled,
with the job's read-only token. It replaces the `sbt-coveralls` plugin, which nothing ran and which is
removed from `project/plugins.sbt` (2026-11-05). The PR comment (`coverage-comment.yml`) adds no
action: it uses `actions/checkout` as above and the `gh` preinstalled on the runner image, from
`scripts/coverage_comment.py` (standard library only); so does the master-red issue (`master-red.yml`,
`scripts/master_red.py`, workflow §6.6).

**2.2a One sbt dependency cache, saved by one job, and retried downloads** (2026-12-18). Every
job that runs sbt restores the same cache through `.github/actions/sbt-dependencies` (Coursier's
cache, `~/.ivy2/cache` and `~/.sbt`, by `actions/cache/restore`), keyed `sbt-deps-v1-` and the
hash of the dependency inputs: `build.sbt`, `project/*.sbt`, `project/build.properties`,
`.scalafmt.conf` (the scalafmt it fetches) and `project/scalawiki.sha` (scalawiki's own
dependencies). A miss restores the newest cache with the prefix, so a run downloads only what
changed. Only ci.yml's `sbt dependency cache` job saves it: when the key is missing it fetches
what every workflow needs (`update` of every project, the compiler bridge, scalafmt, `coverage
update`) and saves, on master for every branch's runs and on a PR that changes those inputs for
that PR's later runs (a PR reads its own caches and its base branch's); otherwise it stops after
a lookup. The saver computes the key once, before sbt runs, and saves under it. A job then
fetches what the cache lacks in a step of its own, `.github/actions/sbt-resolve` (`sbt update
scalaCompilerBridgeBinaryJar` by default): sbt runs up to four times, 30, 60 and 90 s apart, again
only when the output shows a download error. That step costs every job that has it one more sbt
start and build load, about 20–40 s, even on an exact hit: the price of retrying downloads before
the real work, where a retry is cheap. The Format job doesn't have it: it only restores, and
fetches nothing but scalafmt, which the cache holds. `~/.ivy2/local`, where the scalawiki action
publishes its pinned build, is not in this cache, nor Ivy's copy of scalawiki's metadata, nor
sbt's lock files: the saver deletes those from its runner before saving, since `actions/cache`
takes a listed directory whole and a `!` pattern below it excludes nothing. Bump
`v1` in the action when the cache has grown with old versions: the saver adds to what it
restored. *Why:* with setup-java's `cache: sbt` every job saved the same key and the first to
finish won: the Format job's cache held the build's plugins and scalafmt only, every later job
was an exact hit that saved nothing and fetched the application's jars from Maven Central, and
Maven Central answered HTTP 429 to `sbt dist`, `Docker/publishLocal`, the browser fixture and
`sbt test` several times a day. Its key also changed with every `project/*.scala` edit, with no
fallback. sbt 1.9.6's Coursier (lm-coursier 2.1.1) did not retry a failed download and read no
retry setting. sbt 1.13.1 (lm-coursier 2.1.13, Coursier 2.1.23) didn't either: it reported a
429 as `download error: Caught java.io.IOException (Server returned HTTP response code: 429 …)`,
the same wording as 1.9.6's. The build's sbt 1.13.2 (lm-coursier 2.1.16, Coursier 2.1.27; since
2026-12-23) retries HTTP 429,
408 and the 5xx answers curl retries itself, with backoff and `Retry-After` (Coursier 2.1.25 and
2.1.26), and reports a 429 that outlasts them as `retryable HTTP error: <url> (HTTP 429)`; that is
not enough on CI either: on #498's 1.13.2 run a 429 for `scala-library` 2.13.18's POM outlasted
Coursier's own retries (the step failed after 490 s). So `sbt-resolve`'s retries stay, and the
step counts both wordings as a download error (so does `agent-check.py`'s summary). *Example:* adding a library to `build.sbt` gives a new key; the PR's first run
restores master's cache and fetches only the new jars, its saver job saves the PR's own cache, and
after the merge master's saver does the same for everyone.

**2.3 Images by exact tag.** `mariadb:10.6.22`, `mariadb:10.11.14`, `python:3.8.20-slim`,
`koalaman/shellcheck:v0.11.0` (and `rhysd/actionlint:1.7.7` when run by hand); Testcontainers' image through
`SharedTestDb.Image`; runners `ubuntu-24.04`, not `ubuntu-latest` (Testcontainers' Docker API
compatibility depends on the engine version, so a runner move is deliberate). Never `latest` or
`stable`. *Why:* a moving tag changes the test server under an unchanged commit. An exact tag
is not immutable either (§2.2: a tag can be moved; the official images are rebuilt under the same
tag for OS fixes), so it pins the version, not the bytes. That residual risk is accepted for test
and CI images: the server and runtime versions are what the tests depend on, and a digest would
need a bump for every rebuild.

**2.4 Bases pinned too.** The bench server and `Dockerfile.test` name their Ubuntu release and
production's MariaDB build (performance §2.6).

## 3. Pekko and scalawiki

**3.1 Pekko follows scalawiki and Play.** Pekko HTTP comes with scalawiki, whose versions are in its
`project/Dependencies.scala` (`Library.Pekko`: `PekkoV`, `PekkoHttpV`), and Play itself is built on
Pekko (actor, stream). A Pekko version must suit both: bump scalawiki first, check that the Play
line in use accepts that Pekko, then `PekkoVersion` (1.0.3) and `PekkoHttpVersion` (1.0.1) in
`build.sbt`, then rerun the image cache specs (`LocalImageCacheService*Spec`, which use Pekko HTTP's
client). Pekko 2.0 waits for a Play release that supports it (none known yet; user, 2026-11-04).
*Why:* two Pekko versions on one classpath fail at run time, not at compile time (secure-coding §19;
the `build.sbt` comment).

**3.3 The next major lines** (user, 2026-11-04): Play 3.1 is not released yet; Pekko 2.0 comes with
a Play release that supports it (3.1); Scala 3 came with scalawiki 0.8 (§1.2c); sbt 2 is worth investigating for development speed (roadmap, "sbt 2
investigation").

**3.2 scalawiki is pinned by commit** until a tagged package exists (integrations §2.1, §2.4).

**3.4 What wlxjury excludes from scalawiki, until scalawiki changes.** `build.sbt` excludes
`ScalawikiPlayJson2` from scalawiki-core and -wlx: these are its `com.typesafe.play` play-json
and play-functional 2.9.4, the same classes as Play's `org.playframework` 3.0.x and loaded first.
It also excludes `ScalawikiCharts` from -wlx: scala-chart, scala-swing, jfreechart and jcommon,
which only its stat-bot reports use. `SpecialNominationFilterSpec` covers the `ContestStat` path
next to them. Both exclusions go once the scalawiki PR (play-json 3, a `scalawiki-stat` module)
is published; that PR's plan is in the roadmap's dependency-updates entry. The same commit
excludes `commons-logging` (jcl-over-slf4j provides it) and jaxb-api's `javax.activation-api`
(jakarta.activation 1.2.1, from play-mailer 10, carries it). *Why:* two copies of the same class
on the classpath load whichever comes first, unannounced, because the group IDs differ.

From ScalikeJDBC (dependency updates part 2, step 1; user, 2026-11-04), `build.sbt` excludes
`commons-dbcp2` and `commons-pool2` in every scope (and with them dbcp2's
`jakarta.transaction-api` 1.3.3 left): scalikejdbc-core's default pool, which nothing
registers once the tests use HikariCP as production does (testing §2.4, `HikariTestPool`). It
would come back only through `ConnectionPool.add`/`singleton` with a URL and no factory, or
scalikejdbc-config's `DBs.setup*`, which nothing calls; the grep for `ConnectionPool.add`,
`singleton(`, `DBs.` and `Commons2ConnectionPool` finds only `DataSourceConnectionPool`s and
`WritePathStress`'s own factory. With dbcp2 gone, nothing brings `commons-logging` at run time;
in Test play-test's htmlunit, commons-beanutils and commons-validator still do, so its exclusion
stays. joda-time 2.13.1 and joda-convert 2.2.4 stay, with `scalikejdbc-joda-time`: every
scalikejdbc-orm mapper (`CRUDMapper`, through `SQLSyntaxSupportBase`, which mixes in
`JodaTimeImplicits`) calls `scalikejdbc.jodatime.JodaBinders` when it is constructed, and the
joins, includes and `withTableName` copies of `CRUDFeatureWithId` carry the same (a `jdeps`
scan of scalikejdbc-orm 4.3.5). Excluding `scalikejdbc-joda-time` would fail every DAO at run
time, not at compile time. Keeping it without joda-time fails too, from the bytecode:
`JodaBinders$`'s static initializer links lambdas whose implementation methods take and return
joda types (`$anonfun$jodaDateTime$1(java.util.Date): org.joda.time.DateTime`), so the first
`CRUDMapper` constructed would throw `NoClassDefFoundError` for `org.joda.time.DateTime`. They go when scalikejdbc-orm drops `JodaTimeImplicits` from `SQLSyntaxSupportBase`, or wlxjury
leaves scalikejdbc-orm.

## 4. Downloaded tools and checksums

**4.1 Verify what is downloaded.** A tool fetched by a script or workflow outside a package manager
(a binary, an archive, an installer) is checked against a SHA-256 recorded next to the URL, and the
step fails on a mismatch. A git fetch by full commit SHA (the scalawiki action) counts as verified.
*Why:* a download URL serves whatever is there today.

**4.2 Prefer a pinned image or action** to a download in a `run:` step.

**4.3 The native scalafmt for the optional hook** (CONTRIBUTING.md, "Formatting") is installed by
each person, not by a script: with coursier (`cs install scalafmt:3.11.5`, from Maven Central),
or as the scalafmt release's binary, checked against the SHA-256 that GitHub lists for the asset
(3.11.5's `scalafmt-linux-glibc`:
`4a29c3651f64fbaf9adcca01c6ac2ba0e8281a3d20e08c12b152582139fae290`). The hook runs it only when
its version is `.scalafmt.conf`'s.

## 5. Updates

**5.1 One update, one PR.** An update PR changes one library or one coherent group (Play and its
plugins; Pekko with scalawiki), on top of the stack, with: the release notes read (breaking
changes, migrations), the two-week rule (§1.1), `Test/compile` and the affected specs, and the
classpath diff for a framework update (`sbt dist`'s `lib/`). A major update (Play, Scala,
Bootstrap) gets its own plan.

**5.2 The old scala-steward PRs.** `app/scala-steward-intracer` opened update PRs against the old
`master` (6 open, e.g. #169 jQuery 3.7.1, #159 Bootstrap 3.4.1, #168 sbt-scoverage 2.0.9). Most are
superseded by the stack (Bootstrap 5.3.8, jQuery 3.7.1, sbt-scoverage 2.3.1): close each with a
comment naming the stack PR that superseded it; redo any still useful as an update PR (§5.1). Turning
an update bot on again is a later decision; until then G11 is the report.

**5.3 A report at the release gate.** Before a release, a dependency update and vulnerability
report (sbt and npm) is read and its findings triaged (secure-coding §19, G11: a report, not a
failure; no plugin yet).

**5.4 A vulnerable transitive npm package.** A Dependabot alert or `npm audit` finding in a
test tool's lockfile is fixed in that folder with `npm audit fix --package-lock-only --before
<14 days back>` (or `npm update <package> --before ...`), never `--force`; then `npm ci`,
`npm audit` and the folder's tests. Where the range takes several fixed releases, the lowest
one is taken with `--before` set just after its release, when the newer ones change behaviour
(`postcss-selector-parser` 7.1.7 → 7.1.8 under `stylelint`'s `^7.1.5`, 2026-12-23: 7.2.0 changed
escaping and attribute parsing); a newer release that only fixes things is taken over the
lowest (`axios` 1.20.0 → 1.21.1 under Allure's `^1.20.0`, 2026-12-23: 1.21.1 raised its
`follow-redirects` floor for a CVE and fixed a timer, 1.22.0 rejects a nullish URL). Where a
direct dependency's range keeps the vulnerable version, the direct dependency moves within its
major if a release two weeks old takes the fix
(`eslint` 10.13.0 → 10.15.0 for `minimatch` 11, 2026-12-18); else an `overrides` entry in that
`package.json` pins the fixed version exactly, when the folder's tests, and for the browser tests
`npm run report`, pass with it: `browser-test` overrides `dompurify` (3.5.1; `allure` 3.21.0 pins
3.4.16, and only plugins this report doesn't enable import it) and `glob` (14.0.7; `allure`'s
`^13.0.6`); `javascript-test` overrides `glob` (14.0.7; Jest 30.5's `^13.0.6` and `test-exclude`'s
`^10.4.1`) and `test-exclude`'s `minimatch` (11.0.10; its `^10.2.2`), the Jest 30 update, 2026-12-23.
The folder's coverage runs on the V8 provider, so its tests don't load `test-exclude` (nor `glob`
and `minimatch` through it); the overrides were checked by calling `test-exclude`'s
`shouldInstrument` and `glob`'s `globSync` directly against the pinned versions, with the folder's
`collectCoverageFrom` include and exclude (the right files in, the vendored ones out).
An override goes when its direct dependency's own range takes the fix (recheck on every Allure
and Jest update). Where the direct dependency is built to take the vulnerable package from us,
that comes before an override: Jest 30's jsdom environment takes any jsdom, so `javascript-test`
pins jsdom 30.1.3 (`parse5` 8.1.1) and runs it through `@jest/environment-jsdom-abstract`
instead of overriding `parse5` 7 → 8 under jsdom 26 (§2.1). A finding with no fixed version in
reach stays open, named in the PR with the reason. *Why:* a test tool runs on developers' machines and runners with their
files and tokens; an override is the narrowest change that takes a fix the upstream range
doesn't, and the tests show it still works.

## 6. Licenses

**6.1 Compatible with GPL-3.0-or-later.** The project is GPL-3.0-or-later (`LICENSE`; it was
Apache-2.0 before 2026-11). A new dependency's license is compatible (Apache-2.0, MIT, BSD,
LGPL, MPL-2.0, GPL-3.0 or GPL-2.0-or-later); GPL-2.0-only (without a linking exception), EPL-1.0,
CDDL, advertising or credit clauses (Exolab, Apache-1.1) and unknown licenses are not. LGPL
and MPL-2.0 libraries are allowed with an entry in `NOTICE`. Where a component is dual
licensed, record the option chosen in `NOTICE`. Any other copyleft library that is served to
browsers or linked into the app needs the user's decision first. Name
the license in the PR. *Example:* `axe-core` and `@axe-core/playwright` are MPL-2.0 (a
file-level copyleft): test tools only, injected into the test browsers by the browser tests,
never served by the app or packaged with it, so no decision was needed; Playwright is Apache-2.0.
The compatibility lint's tools are MIT; `caniuse-lite`'s data is CC-BY-4.0 (attribution; test
tooling only, not shipped). `allure`, `allure-playwright` and `allure-js-commons` are Apache-2.0;
their transitive packages are MIT, Apache-2.0, ISC, BSD, BlueOak-1.0.0 (`glob`, `minimatch` …),
PSF-2.0 (`argparse`) and `dompurify`'s MPL-2.0 or Apache-2.0: all permissive or with a permissive
choice, and test tooling only. `sbt-scalafmt`, scalafmt, `sbt-wartremover` and WartRemover are
Apache-2.0 (build tools, never packaged).

**6.2 Vendored files keep their notice.** A copied file keeps its upstream copyright and license
header (`jquery.raty.js`: MIT; `jquery.hotkeys.js`: dual MIT or GPL v2); a file without
one (`unitegallery.js`, upstream MIT) gets its license recorded in the gallery inventory (§7).

## 7. The vendored gallery

`unitegallery.js` (Unite Gallery 1.7.28, 2016), `ug-theme-tiles.js`, `jquery.raty.js` 2.7.1 and
`jquery.hotkeys.js` are copied into `public/javascripts/`, and the gallery is patched for wlxjury
(`wlxjury:` comments; [UI](../ui/practices.md) §7). The patch inventory, with how the version was
identified and how to diff against upstream again, is [docs/vendor/unitegallery.md](../vendor/unitegallery.md).
Upstream is unmaintained: last tag 2016, last release commit 2017. **Decision (user,
2026-11-04):** our own tiles will replace the gallery later, planned with a UI developer with the
other frontend changes after the API is prepared; the patched copy stays until then
([investigation](../investigations/2026-11-04-gallery-keep-or-replace.md)). Until then: no new
patch without a `wlxjury:` comment and a test in `unitegallery-patches.test.js` that fails when
the patch is reverted, and prefer replacing to patching more of it (secure-coding §8).

## 8. Guards

| Rule | Enforced by | State |
|---|---|---|
| 1.1 at least two weeks old | review | planned: a check of new versions' release dates in update PRs |
| 1.3 no unused dependency | review; `sbt dist` classpath diff | review only |
| 2.1 npm lockfile | `npm ci` in `jsTest` and in `browser.yml` (fails on a lockfile mismatch) | enforced |
| 2.2 actions by SHA | review | planned: a workflow scan for `uses:` without a 40-hex SHA |
| 2.3 images by exact tag | review | planned: the same scan for `latest`/`stable` tags in workflows and scripts |
| 3.1 Pekko in step | `build.sbt` comment; image cache specs | review only |
| 4.1 checksums | review | planned (no downloaded tool today) |
| 5.3 update and vulnerability report | G11 | planned (no plugin yet) |
| 6.1 licenses | review | `NOTICE` lists the bundled components; planned: a license report with the G11 report |

## 9. Where the build doesn't follow these yet (for triage)

- **T1 (2.2), closed 2026-11-05:** every workflow and `.github/actions/scalawiki` pin every
  action by commit SHA, on Node 24 releases (§2.2; `browser.yml` first, 2026-11-04). The rest
  had used `actions/*@v4` by tag, which GitHub warned ran on the deprecated Node 20.
- **T2 (2.3):** `docs/deployment.md` "Local verification" runs `python:3.8-slim` and
  `koalaman/shellcheck:stable`, while CI runs `python:3.8.20-slim` and `v0.11.0`.
- **T3 (2.1):** `scripts/ui-shots.py` installs `"pillow<11"`, a range.
- **T4 (6.2):** `unitegallery.js` and `ug-theme-tiles.js` carry no license header; their upstream MIT license and copyright are recorded in `NOTICE`.
- **T5 (1.3), closed 2026-11-05:** Node 20 reached its end of life in April 2026, and
  `eslint-plugin-compat` 7.0.2 declares Node >= 22. `ci.yml` (whose job runs the lint),
  `browser.yml` and `coverage.yml` run Node 22.23.4 (2026-10-20, `setup-node` pinned by SHA).
  `javascript-test/` needs more since the Jest 30 update (2026-12-23): jsdom 30.1.3 declares Node
  `^22.22.2 || ^24.15.0 || >=26`, so the JS tests need Node 22.22.2 or later on 22, 24.15 or later
  on 24; npm only warns on an older one (`EBADENGINE`).
- **T6 (5.1):** `ErrorHandler.withCookieCells` is redundant since Play 3.0.9, which always gives a
  request its cookies, session and flash (playframework #13407, #13415). Remove it, with its
  malformed-URI spec, in a later clean-up.
