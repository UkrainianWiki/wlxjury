# The flow module (design D, step 0): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** built on `feature/flow-module` (2026-12-04), task by task as written; the maintainer chose to have it
built in one session with one review of the whole branch. What was decided on the way, what the review found and
what is left open are at the end, in "As built".

**Goal:** Move the round pages' flow model from the pilot (a TOML file checked by a Python script) into a small
Scala module of the build, with the same findings, and remove the script.

**Architecture:** A new sbt project `flow` without dependencies, which the application depends on. It holds the
round's phases and the viewers as sealed families, the model's types, today's round pages and design D as two
values, the rules as pure functions, and a command-line tool that writes the reports and the walker's page. The
pilot's findings, written to files by the script before it goes, are the tests' expected output.

**Tech Stack:** Scala 2.13.17, in what 2.13 and 3 share (sealed families of case objects and case classes, plain
values; no implicit conversions, no macros, no enumeration library). specs2-core for the module's tests. sbt 1.9.6.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §4 and §6 (step 0), and
[the flow model plan](2026-12-04-flow-model.md) §3 (the model and its rules), §12.3 to §12.6. The pilot is the
reference for behaviour: `docs/plans/flow-model/flow.py` and `round-pages.toml`, `round-pages.variant-d.toml`.

## Global Constraints

- The module's main sources have **no library dependency**; its tests depend on specs2-core only, at the version
  Play's `specs2` brings (4.20.9).
- **Parity before removal:** the Scala rules give exactly the pilot's findings on today's pages (39) and on design
  D (none, and one accepted); the script and the two ported TOML files are removed only in the last task.
- **Six phases in this step,** the pilot's: `matching`, `nofiles`, `unfinished`, `ready`, `open`, `stopped`. The
  phases the pilot left out, and the function that classifies a round, are step 1's (design D plan §6).
- **Two viewers in this step,** the pilot's: an admin (root the same) and an organizer.
- Only today's pages (`AsBuilt`) and design D (`DesignD`) are ported. Variants A, B and C stay as the pilot left
  them, their `.toml` and generated `.md` as a record.
- **Run sbt only as** `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u
  SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 '<command>'`. Below, "sbt:
  `flow/testOnly flow.XSpec`" means that line with the command in the quotes.
- **Commits:** the message in a file outside the repository, `git commit -F <file> -- <paths>`; no `--amend`, no
  `--no-verify`; the session's attribution line last.
- No personal data and no local paths in any file; repository-relative paths only.
- The branch is `feature/flow-module`, made from `docs/round-flow-model` (the plans' and the pilot's branch); its
  PR targets that branch until the plans' PR is merged, then `master` (workflow practices §6.5).

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **A view scan that reads nothing.** A renamed or missing `app/views` would make "the model and the views list
   the same links" hold with nothing compared. Expected: the scan fails loudly. Test in task 5.
2. **A model row that points nowhere.** A link to a page the model lacks, a `next` step or an entry page that is no
   page. Expected: named as a model error before any rule runs, not an exception from a lookup. Test in task 2.
3. **A label key that `conf/messages.en` lacks,** on a control with no words of its own. The pilot shows the key in
   brackets and goes on. Expected: a model error naming the control. Test in task 2.
4. **A control nobody ever sees:** its viewers or phases share nothing with its page's. Expected: a model error.
   Test in task 2.
5. **A report that no longer matches its model.** Someone changes a model and does not render. Expected: a test
   fails until the report is written again. Test in task 7.

---

## File structure

| File | Holds |
|---|---|
| `build.sbt` | the `flow` project; `root` depends on it and aggregates it |
| `flow/src/main/scala/flow/Phase.scala` | `Phase`, `Viewer` |
| `flow/src/main/scala/flow/Model.scala` | `PageId`, `Label`, `Carries`, `Landing`, `Becomes`, the controls, `Page`, `RoundMenu`, `FlowModel` |
| `flow/src/main/scala/flow/Texts.scala` | the messages' words |
| `flow/src/main/scala/flow/Validation.scala` | a model's errors |
| `flow/src/main/scala/flow/models/AsBuilt.scala` | today's round pages |
| `flow/src/main/scala/flow/models/DesignD.scala` | design D |
| `flow/src/main/scala/flow/Rules.scala` | the twelve rules on a model, `Finding` |
| `flow/src/main/scala/flow/ViewScan.scala` | the views' links and forms, and the two rules against them |
| `flow/src/main/scala/flow/Stats.scala` | counts, clicks, the comparison table |
| `flow/src/main/scala/flow/Report.scala`, `Walker.scala`, `FlowTool.scala` | the report, the walker's page, the command line |
| `flow/src/main/resources/flow/walker.template.html` | moved from `docs/plans/flow-model/` |
| `flow/src/test/scala/flow/*Spec.scala` | one spec per file above |
| `flow/src/test/resources/flow/*.findings.tsv`, `compare.md` | the pilot's output, the tests' expected values |

---

### Task 1: The module in the build

**Files:**
- Modify: `build.sbt` (the `flow` project before `root`; `root` gets `.dependsOn(flow).aggregate(flow)`)
- Create: `flow/src/main/scala/flow/Phase.scala`
- Test: `flow/src/test/scala/flow/PhaseSpec.scala`

**Interfaces:**
- Produces:
  ```scala
  package flow
  sealed abstract class Phase(val id: String, val says: String)
  object Phase {
    case object Matching extends Phase("matching", "being set up, step 2: its files are being found")
    case object NoFiles extends Phase("nofiles", "being set up, step 2: no file matched")
    case object Unfinished extends Phase("unfinished", "being set up, step 2: a re-apply failed or was cancelled")
    case object Ready extends Phase("ready", "being set up, step 3: files found, jurors next")
    case object Open extends Phase("open", "given out, open to jurors")
    case object Stopped extends Phase("stopped", "given out, stopped")
    val all: Seq[Phase]      // in the order above
    val setup: Set[Phase]    // the first four
    val given: Set[Phase]    // Open, Stopped
    def byId(id: String): Option[Phase]
  }
  sealed abstract class Viewer(val id: String, val says: String)
  object Viewer {
    case object Admin extends Viewer("admin", "an admin of the round's contest (root the same)")
    case object Organizer extends Viewer("organizer", "an organizer: sees the organisation info, changes nothing")
    val all: Seq[Viewer]
    def byId(id: String): Option[Viewer]
  }
  ```
- The project: `lazy val flow = (project in file("flow"))` with `name := "wlxjury-flow"`, `scalaVersion :=
  (LocalRootProject / scalaVersion).value`, `libraryDependencies += "org.specs2" %% "specs2-core" % "4.20.9" %
  Test`, and for both `Test` and `run`: `fork := true`, `baseDirectory := (LocalRootProject / baseDirectory).value`
  (the tests and the tool read `app/views`, `conf/messages.en` and `docs/plans/flow-model` by those relative
  paths).

- [ ] **Step 1: Write the failing test**

```scala
class PhaseSpec extends org.specs2.mutable.Specification {
  "the phases" should {
    "be the pilot's six, in its order" in {
      Phase.all.map(_.id) must_== Seq("matching", "nofiles", "unfinished", "ready", "open", "stopped")
    }
    "split into setup and given out" in {
      (Phase.setup ++ Phase.given) must_== Phase.all.toSet
      (Phase.setup intersect Phase.given) must beEmpty
    }
    "be found by id" in { Phase.byId("ready") must beSome(Phase.Ready: Phase); Phase.byId("x") must beNone }
  }
  "the viewers" should {
    "be an admin and an organizer" in { Viewer.all.map(_.id) must_== Seq("admin", "organizer") }
  }
  "the module" should {
    "run from the repository's root" in { new java.io.File("conf/messages.en").isFile must beTrue }
  }
}
```

- [ ] **Step 2: Run it to see it fail.** sbt: `flow/testOnly flow.PhaseSpec`. Expected: the build does not know
  the project `flow`.
- [ ] **Step 3: Add the project to `build.sbt` and write `Phase.scala`.**
- [ ] **Step 4: Run it to see it pass.** sbt: `flow/testOnly flow.PhaseSpec`. Expected: 5 examples, 0 failures.
- [ ] **Step 5: Check the application still compiles with the module on its classpath.** sbt: `compile`.
  Expected: success.
- [ ] **Step 6: Commit** `build.sbt` and `flow/`.

### Task 2: The model's types, the messages' words, and a model's errors

**Files:**
- Create: `flow/src/main/scala/flow/Model.scala`, `Texts.scala`, `Validation.scala`
- Test: `flow/src/test/scala/flow/ModelSpec.scala`, `TextsSpec.scala`, `ValidationSpec.scala`

**Interfaces:**
- Consumes: `Phase`, `Viewer` (task 1).
- Produces:
  ```scala
  final case class PageId(id: String)
  final case class Label(key: String, text: Option[String] = None, generic: Boolean = false)

  sealed abstract class Carries(val keepsFilter: Boolean, val namesThisPage: Boolean, val passesOrigin: Boolean)
  object Carries {
    case object Nothing extends Carries(false, false, false)          // the pilot's ""
    case object Filter extends Carries(true, false, false)            // "filter"
    case object OriginAndFilter extends Carries(true, true, false)    // "origin+filter"
    case object PassAndFilter extends Carries(true, false, true)      // "pass+filter"
    case object All extends Carries(true, false, true)                // "all": a page's own reload, Back
  }
  sealed trait Landing
  object Landing { final case class On(page: PageId) extends Landing; case object Origin extends Landing }
  sealed trait Becomes
  object Becomes { final case class To(phase: Phase) extends Becomes; case object Toggle extends Becomes }

  /** What every control has. `viewers` and `phases` None: its page's. */
  final case class Shown(viewers: Option[Set[Viewer]] = None, phases: Option[Set[Phase]] = None,
                         when: Option[String] = None, view: Option[String] = None, accept: Option[String] = None,
                         fromMenu: Boolean = false)

  sealed trait Control { def id: String; def label: Label; def shown: Shown }
  final case class Link(id: String, label: Label, to: PageId, carries: Carries = Carries.Nothing,
                        newTab: Boolean = false, variant: Option[String] = None, shown: Shown = Shown()) extends Control
  final case class Button(id: String, label: Label, action: String, done: Landing, refused: Landing,
                          carries: Carries = Carries.Nothing, becomes: Option[Becomes] = None,
                          after: Option[String] = None, says: Option[String] = None, shown: Shown = Shown()) extends Control
  final case class Back(id: String, label: Label, shown: Shown = Shown()) extends Control
  final case class Stay(id: String, label: Label, get: Option[String] = None, carries: Carries = Carries.All,
                        shown: Shown = Shown()) extends Control

  final case class Page(id: PageId, name: String, route: String, title: Option[String] = None,
                        also: Seq[String] = Nil, backKey: Option[String] = None, backText: Option[String] = None,
                        views: Seq[String] = Nil, takesFilter: Boolean = false, takesOrigin: Boolean = false,
                        defaultBack: Option[PageId] = None, defaultBackFor: Map[Viewer, PageId] = Map.empty,
                        inTopMenu: Boolean = false, external: Boolean = false, reference: Boolean = false,
                        partOf: Option[String] = None, viewers: Set[Viewer] = Viewer.all.toSet,
                        phases: Set[Phase] = Phase.all.toSet, controls: Seq[Control] = Nil)

  final case class MenuItem(to: PageId, label: Label, setupLabel: Option[Label] = None, carries: Option[Carries] = None)
  final case class RoundMenu(items: Seq[MenuItem], buttons: Seq[Button] = Nil)
  final case class Unmodelled(view: String, routes: Seq[String], why: String)

  final case class FlowModel(title: String, proposed: Boolean, commit: String, entry: Map[Viewer, PageId],
                             next: Map[Phase, PageId], pages: Seq[Page], note: Option[String] = None,
                             nextSkip: Set[PageId] = Set.empty, ignoreRoutes: Set[String] = Set.empty,
                             unmodelled: Seq[Unmodelled] = Nil, menu: Option[RoundMenu] = None) {
    /** Every control with its viewers and phases filled in from its page, and the menu's links and buttons
      * added in front of each menu page's own controls (the pilot's `Model._menu`). */
    def resolved: FlowModel
    def page(id: PageId): Option[Page]
  }

  final class Texts(val messages: Map[String, String]) {
    def has(key: String): Boolean
    def apply(key: String): String     // the pilot's Model.text: '' as ', a choice format as its last option, {0} as N
    def of(label: Label): String       // label.text, else apply(label.key)
  }
  object Texts {
    def parse(file: String): Map[String, String]   // "key = value" and "key=value" lines
    def plain(text: String): String                // the pilot's plain(): for comparing names
  }

  object Validation { def errors(model: FlowModel, texts: Texts): Seq[String] }
  ```
- `Validation.errors` reports, each naming its page and control: a `to`, a landing, a default Back, an entry, a
  `next` or a menu item that is no page of the model; a control whose viewers or phases share nothing with its
  page's; two controls of one page with the same id whose phases and viewers overlap; a label whose key the
  messages lack, when the label has no `text` (the key `back` apart); a page whose `name` the messages lack, when
  it has no `title`; a button with `after` naming no control of its page.

- [ ] **Step 1: Write the failing tests.** `TextsSpec`: `parse` on `"a = B\nb=C''s\n# x"` gives `Map("a" -> "B",
  "b" -> "C's")`; `apply("edit.round.n")` on `"edit.round.n = Edit round {0}"` gives `"Edit round N"`;
  `apply("round.info.files.dq")` on the real line of `conf/messages.en` gives `"N"`, as the pilot does;
  `apply("back")`, a key the messages lack, gives the pilot's `"Back to … (the page that opened this one)"`, and
  any other missing key its words in brackets, the dots as spaces;
  `plain("Edit round N…")` gives `"edit round"`. `ModelSpec`: on a two-page model with a menu, `resolved` gives a
  control without `shown.viewers` its page's viewers, and each menu page the other's link first, with the setup
  label in the setup phases only. `ValidationSpec`: one example per error of the list above (the four of Review
  Focus 2 to 4 among them), each asserting the error names the page id and the control id; and a model with none
  gives `Nil`.
- [ ] **Step 2: Run them to see them fail.** sbt: `flow/test`. Expected: compile errors, the types are missing.
- [ ] **Step 3: Write `Model.scala`, `Texts.scala`, `Validation.scala`.** `resolved` and `Texts.apply` follow the
  pilot's `Model.__init__`, `Model._menu` and `Model.text` in `flow.py`.
- [ ] **Step 4: Run them to see them pass.** sbt: `flow/test`. Expected: 0 failures.
- [ ] **Step 5: Commit.**

### Task 3: The two models, written out by the pilot, and its findings as files

**Files:**
- Modify: `docs/plans/flow-model/flow.py` (two commands, used once: `emit-scala` and `findings`)
- Create: `flow/src/main/scala/flow/models/AsBuilt.scala`, `DesignD.scala`
- Create: `flow/src/test/resources/flow/round-pages.findings.tsv`, `round-pages.variant-d.findings.tsv`,
  `compare.md`
- Test: `flow/src/test/scala/flow/ModelsSpec.scala`

**Interfaces:**
- Consumes: the types of task 2.
- Produces: `flow.models.AsBuilt.model: FlowModel` and `flow.models.DesignD.model: FlowModel`; each object has its
  page ids as values (`val Rounds = PageId("rounds")` …) that its controls refer to, so a mistyped target does not
  compile.
- `flow.py findings [--model FILE]` prints one line per finding, sorted: `rule<TAB>page id<TAB>accepted reason or
  -<TAB>text`. `flow.py emit-scala [--model FILE]` prints the model as a Scala object of the shapes above; a
  control's fields left at their defaults are not printed; one control per line.

- [ ] **Step 1: Add the two commands to `flow.py`; write the three expected files.** `findings` for
  `round-pages.toml` (39 lines) and for `round-pages.variant-d.toml` (1 line, accepted); `compare` for the two
  models into `compare.md`.
- [ ] **Step 2: Write the failing test.**

```scala
class ModelsSpec extends org.specs2.mutable.Specification {
  val texts = new Texts(Texts.parse(new String(java.nio.file.Files.readAllBytes(
    java.nio.file.Paths.get("conf/messages.en")), "UTF-8")))
  "today's pages" should {
    "have no model error" in { Validation.errors(models.AsBuilt.model, texts) must beEmpty }
    "be the pilot's 14 pages and 121 controls" in {
      val pages = models.AsBuilt.model.pages.filterNot(_.external)
      pages.size must_== 14
      pages.map(_.controls.size).sum must_== 121
    }
  }
  "design D" should {
    "have no model error" in { Validation.errors(models.DesignD.model, texts) must beEmpty }
    "be 7 views of 3 pages" in {
      val pages = models.DesignD.model.pages.filterNot(_.external)
      pages.size must_== 7
      pages.map(p => p.partOf.getOrElse(p.id.id)).distinct.size must_== 3
    }
  }
}
```

- [ ] **Step 3: Run it to see it fail.** sbt: `flow/testOnly flow.ModelsSpec`. Expected: `models` is missing.
- [ ] **Step 4: Write the two model files** from `emit-scala`'s output, and tidy them by hand: the page ids as
  values at the top, a comment line per page as the TOML has.
- [ ] **Step 5: Run it to see it pass.** Expected: 4 examples, 0 failures. A model error here is a row the pilot
  let through (Review Focus 3): give the control its `text`, or fix the row, and note it in the commit message.
- [ ] **Step 6: Commit.**

### Task 4: The twelve rules on a model

**Files:**
- Create: `flow/src/main/scala/flow/Rules.scala`
- Test: `flow/src/test/scala/flow/RulesSpec.scala`

**Interfaces:**
- Consumes: `FlowModel.resolved`, `Texts` (task 2); the two models and the expected files (task 3).
- Produces:
  ```scala
  final case class Finding(rule: String, page: String, text: String, accepted: Option[String] = None) {
    def line: String   // rule, page, the accepted reason or "-", text, joined by tabs
  }
  object Rules {
    val titles: Seq[(String, String)]   // N1, N2, N3, T1, F1, B1, B2, D1, A1, R1, S1, P1 and the pilot's RULES texts
    def check(model: FlowModel, texts: Texts): Seq[Finding]   // resolves the model itself
  }
  ```
- From here on every function that takes a `FlowModel` takes it as written and calls `resolved` itself; no caller
  resolves.

- [ ] **Step 1: Write the failing test.** For each of the two models: `Rules.check(model,
  texts).map(_.line).sorted` equals the lines of its expected file whose rule is not `V1` or `V2`. And one example
  per rule on a model of two or three pages built in the spec, that breaks only that rule (a link named otherwise
  than its page for N1, a new tab to a page that is no reference for T1, and so on): twelve small examples, each
  asserting the one finding's rule and page.
- [ ] **Step 2: Run it to see it fail.** sbt: `flow/testOnly flow.RulesSpec`.
- [ ] **Step 3: Write `Rules.check`,** a port of `check_model` and `merge` in `flow.py`, rule by rule, in the
  pilot's order. The findings' texts are the pilot's, word for word: the expected files decide.
- [ ] **Step 4: Run it to see it pass.** Expected: 0 failures; today's pages 39 findings, design D none and one
  accepted.
- [ ] **Step 5: Commit.**

### Task 5: The views' links and forms, and the two rules against them

**Files:**
- Create: `flow/src/main/scala/flow/ViewScan.scala`
- Test: `flow/src/test/scala/flow/ViewScanSpec.scala`

**Interfaces:**
- Consumes: `FlowModel`, `Finding` (tasks 2, 4).
- Produces:
  ```scala
  final case class ViewUse(view: String, line: Int, route: String, kind: String, newTab: Boolean, carries: String)
  object ViewScan {
    /** Every `routes.Controller.method` of the templates under `views`. Fails (IllegalStateException) if the
      * folder has no template or the scan finds no route at all. */
    def scan(views: java.nio.file.Path): Seq[ViewUse]
    def check(model: FlowModel, uses: Seq[ViewUse]): Seq[Finding]   // V1 and V2; Nil for a proposed model
    val titles: Seq[(String, String)]                                // V1, V2
  }
  ```

- [ ] **Step 1: Write the failing test.** On `app/views`: `ViewScan.check(AsBuilt.model, scan)` is empty
  (the pilot's V1 and V2 hold). The three changes the pilot was tried with each give a finding: `AsBuilt.model`
  without the first control of its `stat` page (V1, naming `roundStat`); with `newTab = true` on the first control
  of `info` (V2); with `Carries.Nothing` on the Rounds page's `round-info-link` (V2). `scan` of an empty temporary
  folder throws; `scan` of a folder with one template that has no route throws (Review Focus 1). For a proposed
  model `check` gives `Nil`.
- [ ] **Step 2: Run it to see it fail.** sbt: `flow/testOnly flow.ViewScanSpec`.
- [ ] **Step 3: Write `ViewScan`,** a port of `extract_views` and `check_views` in `flow.py`.
- [ ] **Step 4: Run it to see it pass.**
- [ ] **Step 5: Commit.**

### Task 6: Counts, clicks and the comparison

**Files:**
- Create: `flow/src/main/scala/flow/Stats.scala`
- Test: `flow/src/test/scala/flow/StatsSpec.scala`

**Interfaces:**
- Consumes: the models, `Rules`, `ViewScan` (tasks 3 to 5).
- Produces:
  ```scala
  final case class Stats(pages: Int, views: Int, controls: Int, links: Int, buttons: Int, actions: Int,
                         originPages: Int, originLinks: Int, busiest: Int, busiestPage: String,
                         findings: Int, accepted: Int, clicks: Seq[(String, Option[Int])])
  object Stats {
    val tasks: Seq[(String, Phase, String)]   // the pilot's TASKS: a task, the round's phase, the button's id
    def of(model: FlowModel, texts: Texts, findings: Seq[Finding]): Stats
    def table(models: Seq[(FlowModel, Stats)]): String   // the pilot's compare table, as markdown
  }
  ```

- [ ] **Step 1: Write the failing test.** `Stats.table` for today's pages and design D equals
  `flow/src/test/resources/flow/compare.md`, line for line; and by name: today's pages have `controls == 121`,
  `links == 87`, `originLinks == 45`, and the click count of "Add a juror" is `Some(4)`; design D has `pages == 3`,
  `views == 7`, `controls == 48`.
- [ ] **Step 2: Run it to see it fail.**
- [ ] **Step 3: Write `Stats`,** a port of `stats`, `clicks` and `compare_table` in `flow.py`.
- [ ] **Step 4: Run it to see it pass.**
- [ ] **Step 5: Commit.**

### Task 7: The report, the walker's page and the command line

**Files:**
- Create: `flow/src/main/scala/flow/Report.scala`, `Walker.scala`, `FlowTool.scala`
- Move: `docs/plans/flow-model/walker.template.html` to `flow/src/main/resources/flow/walker.template.html`
- Modify: `docs/plans/flow-model/round-pages.md`, `round-pages.variant-d.md` (written again by the tool)
- Test: `flow/src/test/scala/flow/ReportSpec.scala`

**Interfaces:**
- Consumes: everything above.
- Produces:
  ```scala
  object Report { def markdown(model: FlowModel, name: String, texts: Texts, findings: Seq[Finding], stats: Stats): String }
  object Walker { def page(model: FlowModel, texts: Texts, findings: Seq[Finding], template: String): String }
  object FlowTool {
    val models: Seq[(String, FlowModel)]   // "round-pages" -> AsBuilt.model, "round-pages.variant-d" -> DesignD.model
    def main(args: Array[String]): Unit    // check | render | compare | findings; exit code 1 on a model error
  }
  ```
- `render` writes `docs/plans/flow-model/<name>.md` for each model and `target/flow-model/<name>.html`; `check`
  prints each rule with its findings, as the pilot's `check` does; `findings` prints the lines of task 4's format.
  The walker's data is the JSON the template reads today (the pilot's `data` in `cmd_render`), written by a small
  writer of the module's own: strings escaped, `</` as `<\/`.

- [ ] **Step 1: Write the failing test.** `Report.markdown` for each model has: a mermaid block per diagram of the
  pilot (three for today's pages); a "Findings" section with the count of `Rules.titles` and `ViewScan.titles`
  lines; a section for each page that is not external, with one table row per control. The file
  `docs/plans/flow-model/<name>.md` equals `Report.markdown` for its model (Review Focus 5). `Walker.page` on a
  template `x /*MODEL*/null y` gives a text that starts with `x {` and ends with `} y` and has the substrings `"rounds":`
  and `"findings":[`; a model whose first label's `text` is `</script>` gives `<\/script>` and no `</script>`.
- [ ] **Step 2: Run it to see it fail.**
- [ ] **Step 3: Write `Report`, `Walker` and `FlowTool`,** ports of `mermaid`, `cmd_render`, `cmd_check` and
  `cmd_compare` in `flow.py`. The report's words may differ from the pilot's where that reads better; its sections
  and tables are the test's.
- [ ] **Step 4: Write the reports.** sbt: `flow/runMain flow.FlowTool render`. Expected: the two `.md` files
  rewritten, two pages under `target/flow-model/`.
- [ ] **Step 5: Run the test to see it pass,** and open `target/flow-model/round-pages.variant-d.html` in a
  browser once: the Rounds page shows, a click on "File rules" moves to it.
- [ ] **Step 6: Commit.**

### Task 8: The pilot's script goes; the docs say where the model is

**Files:**
- Delete: `docs/plans/flow-model/flow.py`, `round-pages.toml`, `round-pages.variant-d.toml`
- Create: `docs/plans/flow-model/README.md` (what the folder holds now: the two generated reports, and variants A
  to C as the pilot left them, with the commit that has the script)
- Modify: `docs/ui/practices.md` (a rule: a changed link, button, Back or page of the round pages changes
  `flow/src/main/scala/flow/models/AsBuilt.scala` in the same PR, and the report is written again), and
  `docs/ui/review-checklist.md` (its line)
- Modify: `docs/testing/practices.md` (the module's tests: `flow/test`, no database, what the expected files are
  and how they are written again with `FlowTool findings`)
- Modify: `docs/plans/2026-12-04-round-pages-d.md` (§4 and §6: step 0 done; the phases beyond the six and the
  classifying function are step 1's), `docs/plans/2026-12-04-flow-model.md` (§3.1: the files as they are now),
  `docs/plans/2026-11-02-roadmap.md`
- Ask the maintainer before changing: `CLAUDE.md` ("Layer structure": a line for `flow/`)

- [ ] **Step 1: Check parity one last time with both tools.** `python3 docs/plans/flow-model/flow.py findings`
  against sbt: `flow/runMain flow.FlowTool findings round-pages`, and the same for design D: no difference.
- [ ] **Step 2: Delete the three files; write the README and the docs' changes.**
- [ ] **Step 3: Run the module's tests and the docs' checks.** sbt: `flow/test`; `python3 scripts/docs-links.py`.
  Expected: 0 failures; the link check passes.
- [ ] **Step 4: Run the affected application specs:** none read the model yet, so `Test/compile` only. sbt:
  `Test/compile`. Expected: success.
- [ ] **Step 5: Commit, and open the PR** against `docs/round-flow-model`, with "Changelog: none" (nothing a user
  sees) and "Checks:" naming the commands above.

---

## What this plan leaves to later steps

- The phases the pilot left out, the viewers beyond two, and `RoundPhase.of`: step 1.
- The views and controllers using the model's values: from step 2 on, page by page.
- A compiler flag that makes a missed case an error: step 1, with `RoundActions`' total match.

## As built (2026-12-04)

The eight tasks as written, 87 examples in the module's specs. The module's tool and the pilot's script gave the
same findings for both models before the script was removed: 39 on today's pages, none on design D and its one
accepted. The reports the tool writes differ from the pilot's in one line each, the one that says what wrote them.
The module's main sources also compile with the Scala 3.9.0 compiler (no error, 8 warnings).

**Decided while building** (where the plan was wrong or silent):

- **P1, "every form says where it lands", has no check:** a button's type has both its landings, so a model that
  breaks the rule does not compile. Its title stays in the reports.
- **"Of them links" counts the round menu's buttons among the links** (design D: 21, one of them the header's
  Start and Stop), as the pilot did: the plan asked for the pilot's table line for line. It changes no decision
  (the maintainer asked, 2026-12-04): one row of the comparison is one too high for a design with a menu button.
  It is corrected when step 1 next writes the comparison again.
- **The specs share a small model** (`Fixtures.scala`), which keeps every rule, so that each rule's example shows
  what it adds.
- **The walker was tried in a headless browser with two clicks** on design D (Rounds, the round's name, File
  rules): the Rounds page of a round at its step 3 does not offer File rules, which the plan's one click assumed.
- **`CLAUDE.md`'s "Layer structure" has a line for `flow/`,** added on the maintainer's word (2026-12-04), after
  the tasks.

**What the review of the whole branch found, and what was done** (one reviewer, fresh, after task 8):

- **`Phase.given` is a word Scala 3 reserves** (this plan's own name, task 1): renamed `Phase.givenOut`.
  `Scala3WordsSpec` now fails on a name of the module that Scala 3 reserves.
- **A model's errors did not look at the round menu:** a menu link's or button's label without words, and a menu
  button no menu page would show, are named now; also a viewer with no first page, and two pages of one id.
- **The module's jar had an identity of its own and was outside the release's dirty check:** it takes the
  application's organization and version, and `flow` is among `BuildIdentity.SourcePaths` (its message, its spec
  and `docs/deployment.md` with it).
- **The files the specs compare with were not pinned to LF:** `.gitattributes` pins them.
- **The docs said `findings` and `compare` write the expected files, which they only print:** `FlowTool expected`
  writes them, and a spec fails when they are not as the tool writes them.

**Left as they are, for a later step or the maintainer** (the review's smaller points):

- A rule or a count asked of a model with an error throws from a lookup; the tool checks a model's errors first,
  the specs call the rules directly. Step 1 could have the rules refuse such a model by name.
- `FlowModel.resolved` must not run on its own result (a comment says so; nothing calls it twice).
- A missing `app/views` fails the scan with the file system's exception, not the scan's own; an empty folder and a
  folder without routes have the scan's.
- The report's own spec says only that a report differs, not which, nor to run `render`.
- `FlowTool check` with a name it does not know prints nothing.
- Under Scala 3 the eight warnings are `: _*` (five in `Walker.scala`) and an ordering passed by hand (three in
  `ViewScan.scala`).
- `Fixtures.List` and `Carries.Nothing` shadow Scala's own names.
- `ViewScanSpec` leaves its temporary folders.
- `ignoreRoutes` and `unmodelled` are lists nothing checks for entries no template uses any more.
- The specs2 version in `build.sbt` is written beside Play's, not taken from it.
- The forked tests' base folder is the repository's root; a narrower way would set only the working folder.
- A page that takes an origin and has no default Back gets a finding that ends without a page.
- The folder's README names "the plans' PR" for the pilot's script, not a commit: there is none on `master` yet.
- Not ported, by the plan: the pilot's `extract` command and `check --strict`; variants A to C can no longer be
  rendered. Not run: the coverage job with the new project; `sbt dist`.

