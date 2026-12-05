# The round's menu and header (design D, step 3): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** decided (the maintainer, 2026-12-05: "Go with your recommendations", on all seven questions below);
built in two parts: part 1 merged (2026-12-05, "As built: part 1" below, #340); part 2 built (2026-12-05, "As
built: part 2" below, `feature/round-menu-subpages`), in review. The tasks are written
for the recommendations.

**Goal:** Every page of a round carries one header (the round's name and state, Start and Stop) and one menu of
four tabs, "File rules", "Matching files", "Jurors and voting" and "Statistics", in place of the links these pages
have to each other today. While a round is set up, the menu is its step bar.

**Architecture:** One template, `views/round/menu.scala.html`, renders a value, `controllers.RoundHeader`, that a
controller builds once from the round, its phase, the viewer and `flow.RoundActions`. Which tab a viewer gets in a
phase is one pure function of the flow module, `flow.RoundMenuRule`, which a parity spec holds equal to what the
pages' controllers allow, so that a tab shown is a page that opens. The header's buttons post to the routes they
have today and land on the page they were pressed on. The pages keep their addresses and their content; they lose
their links to the other tabs, their own state lines and the step bar. The live model (`flow.models.AsBuilt`) gets
the menu in the same PR as each template.

**Tech Stack:** Play 3 and Twirl, the `flow` module, specs2 with the test database, the browser tests
(Playwright). No new library, no new script, no migration.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §1 (the header and the tabs), §3, §6 (step 3),
§7, §8 and §9 (items 2, 3, 4 and 5); `flow/src/main/scala/flow/models/DesignD.scala` (`menu`, and the pages'
viewers); `flow/src/main/scala/flow/Model.scala` (`RoundMenu`, `MenuItem`, `FlowModel.resolved`, which already
puts a model's menu on its pages as the links `menu-<page>` and the header's buttons, in the view `round/menu`).

## Questions for the maintainer

**Decided, 2026-12-05:** the maintainer took the recommendation of each of the seven. The proposed words of
question 6 still go through translation review with the PR that introduces them.

Each has a recommendation, and the tasks below assume it. An answer that differs changes the task named.

1. **Who gets which tab.** Recommended: what each can open today. Those who administer the round: all four.
   An organizer: File rules (read only: today's Round info), Matching files and Statistics, not Jurors and voting
   (step 2's question 1). A juror: no menu. (As first written this said "their statistics page stays as it is":
   a juror has no page of a round's statistics today, it answers them "access denied", which task 3's spec
   found.) (Tasks 1 and 3.)
2. **Where "File rules" leads until step 5.** Recommended: for those who administer, the round form; for an
   organizer, Round info. Round info stays a page until step 5 and shows the menu with File rules marked; an admin
   still reaches it from the Rounds page's "i" button. The alternative is a "Round info" link in the header for
   admins, which step 5 would remove again. (Tasks 2, 4 and 7.)
3. **The page's heading.** Recommended: the header's `h1` is the round, written as everywhere ("Round 3", or the
   name in quotes), and the marked tab says which page it is; the browser's title is the tab's name and the round
   ("Matching files: round 3"). The pages' own headings ("Edit round 3", "Round 3: its files (given out)",
   "Jurors and voting of round 3") go. (Tasks 2 to 6.)
4. **The addresses.** Recommended: none changes in this step. `…/rounds/{id}/files` comes with step 4, which
   rebuilds that page, and `…/rounds/{id}/rules` with step 5 (design D's plan §9, 3 says which, not when). The
   name "Matching files" comes now, since the tab has it. (No task.)
5. **While a round is set up.** Recommended: the first three tabs are numbered and marked done or current as the
   step bar is today; "Jurors and voting" is text, not a link, until the files are checked, as today; "Statistics"
   is a fourth tab without a number; the step bar's last item, "Open to jurors", goes, since the header's state
   says where the round is. (Task 2.)
6. **The words.** "File rules" and "Matching files" in the other three languages, for translation review
   (design D's plan §7). Proposed, from the words the tool already uses for "find the matching files"
   («знайти відповідні файли», «найти подходящие файлы», « trouver les fichiers correspondants »):

   | | File rules | Matching files |
   |---|---|---|
   | uk | Правила файлів | Відповідні файли |
   | ru | Правила файлов | Подходящие файлы |
   | fr | Règles des fichiers | Fichiers correspondants |

7. **Two PRs.** Recommended: part 1, the header and menu on the four tabs' pages, with the name "Matching
   files"; part 2, the same header on the pages that later steps fold into a tab (Round info, Disqualified files,
   a list's lines, Edit source and filters, the preview), and the removal of the step bar's templates and unused
   keys. Each is releasable alone.

## Global Constraints

- **Two PRs,** each with its guide text, help links, messages in all four `conf/messages.*` files, screenshots and
  changelog fragment (design D's plan §7).
- **Nothing a page does changes:** no action, no service, no address and no permission. A page that opens today
  for a viewer opens after this step, and one that is refused is refused with the same status.
- **Authorization:** the menu's links are page GETs and may switch the session's contest; the header's buttons are
  POSTs, keep their `Secured` builders and permissions, and never switch (`Secured.inContest`). A tab is shown
  exactly where its page opens for that viewer: `RoundMenuParitySpec` follows every tab of every phase and viewer
  (admin, root, organizer, juror, another contest's admin, an inactive membership, signed out).
- **Own votes:** a juror gets no menu and opens none of a round's pages, as today.
- **CSRF and errors:** every header button is a POST with the token; a refusal is a message key shown on the page
  it was pressed on.
- **"Offered means allowed":** a header button is shown exactly where `flow.RoundActions` says `Offered`, its
  reason where `Refused`, nothing where `Hidden`; the rules O1 and O2 hold for the menu's rows with no finding.
- **The model first:** each PR changes `flow.models.AsBuilt`, writes the reports and expected files again
  (`flow/runMain flow.FlowTool render`, then `expected`), and reads their diff. The findings' count before this
  step is 46: each PR says which went and which came.
- **One name per thing:** in code the new bar is the round's menu (`RoundHeader`, `round/menu`), never "round
  tabs": that is the bar of rounds (`views.RoundTabs`), which stays above it (design D's plan §9, 2).
- **Front end:** the Modern Web Guidance skill before each template or stylesheet change, inside the browser
  floor; the UI review checklist; screenshots at 1366 and 390 px for review. The menu is navigation (links in a
  `nav`), not an ARIA tab list.
- **Run sbt only through** `scripts/agent-check.py --lock`; start with the affected specs.
- **No personal data and no local paths** in any file; commits with the message from a file.

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **A tab that leads to a refusal, or a page whose tab is missing.** An organizer, a series admin, one who
   administers and judges the round, another contest's admin. Expected: each shown tab opens, each hidden tab's
   address is refused as today. Test: `RoundMenuParitySpec` (task 3).
2. **A round in a state without a step:** its creation failed, was cancelled or did not finish, it is being given
   out, it is held by a job, frozen for another round's job, or left frozen. Expected: the header has a state text
   and the right buttons in each of the 14 phases, and no page fails. Test: `RoundHeaderSpec` over
   `RoundPhaseFixtures` (task 2), and `RoundActionsPagesSpec` (tasks 4 to 7).
3. **Start or Stop pressed on a header that is out of date** (someone else stopped the round; a job took it).
   Expected: the page it was pressed on again, with the refusal's message or "will be started when its job ends";
   never the Rounds page, never an error page, the session's contest not switched. Test: task 2.
4. **The new-round form,** where no round exists yet. Expected: the header shows the three steps with only the
   first current, no state, no Start, and no link that needs a round. Test: task 5.
5. **A long name and a narrow screen.** A round named with 200 characters, at 390 px. Expected: the name wraps,
   the tabs wrap or scroll inside their bar, nothing overflows the page; one `h1`; the page tour's axe scan passes
   on every page with the menu. Test: the browser tests of tasks 4 to 7.
6. **Links from outside:** bookmarks and guide links with `from=` values, the Rounds page's filter in the address.
   Expected: every old address answers as today; the filter is carried by each tab, so the bar of rounds and the
   way back to Rounds keep it. Test: task 3 (the filter) and `RoundOriginSpec` (unchanged examples pass).

---

## Part 1: the header and menu on the four tabs' pages (PR 1)

Branch `feature/round-menu`. The four pages: the round form (File rules, for those who administer), the review
page (Matching files), "Jurors and voting" with the jurors form, and Statistics.

### Task 1: the menu's rule and the model

**Files:**
- Create: `flow/src/main/scala/flow/RoundMenuRule.scala`, `flow/src/test/scala/flow/RoundMenuRuleSpec.scala`
- Modify: `flow/src/main/scala/flow/models/AsBuilt.scala`, `flow/src/test/scala/flow/ActionsMatrixSpec.scala`,
  `flow/src/test/scala/flow/ModelsSpec.scala`, the reports and expected files under `docs/plans/flow-model/` and
  `flow/src/test/resources/flow/`

**Interfaces:**
- Produces:
  ```scala
  package flow
  sealed abstract class MenuTab(val id: String)
  object MenuTab {
    case object Rules extends MenuTab("rules")
    case object Files extends MenuTab("files")
    case object Jurors extends MenuTab("jurors")
    case object Statistics extends MenuTab("stat")
    val all: Seq[MenuTab] = Seq(Rules, Files, Jurors, Statistics)
  }
  sealed trait TabState
  object TabState {
    case object Open extends TabState                         // a link
    final case class NotYet(key: String) extends TabState     // shown as text, with this reason
    case object Hidden extends TabState
  }
  object RoundMenuRule {
    /** None: this viewer gets no menu. */
    def of(phase: Phase, viewer: Viewer): Option[Seq[(MenuTab, TabState)]]
    /** The step numbers while the round is set up: Rules 1, Files 2, Jurors 3; none otherwise. */
    def step(tab: MenuTab, phase: Phase): Option[Int]
  }
  ```
  The rule: `Viewer.Juror` gets `None`. `Admin` and `Root`: all four, `Jurors` `NotYet("round.menu.jurors.not.yet")`
  in `matching`, `nofiles` and `unfinished`, `Open` otherwise. `Organizer`: `Rules`, `Files` and `Statistics`
  `Open`, `Jurors` `Hidden`. Where a page refuses its viewer in a phase today, the tab is `Hidden` there: task 3's
  parity spec is the judge, and this function is corrected to it, never the page to the function.
- `AsBuilt.model.menu = Some(RoundMenu(items, buttons))`: the four items with `setupLabel` for the first three
  (the same keys; the number is the template's), and the header's buttons `round-start-stop`,
  `round-release-freeze` and `round-job-abandon`, each `shown` as `RoundActions` offers it.

- [ ] **Step 1:** write `RoundMenuRuleSpec`: for every phase and viewer, the rule above as a table (one example
  per row of the rule; `Phase.all` × `Viewer.all` is total, no `MatchError`); `step` is `Some(1|2|3)` exactly in
  `Phase.setup`.
- [ ] **Step 2:** run `flow/testOnly flow.RoundMenuRuleSpec`; it fails to compile.
- [ ] **Step 3:** write `RoundMenuRule`.
- [ ] **Step 4:** add the menu to `AsBuilt` and remove from its pages the rows of the links and state lines that
  tasks 4 to 7 remove (leave each until its task if the specs that read the templates need it: `ViewScanSpec`
  holds the model to the views, so a row goes in the commit of its template).
- [ ] **Step 5:** `flow/test`; write the reports and expected files again; read the diff and note the findings
  that went and came.
- [ ] **Step 6:** commit.

### Task 2: the header's value, its template, and the buttons' landing

**Files:**
- Create: `app/controllers/RoundHeader.scala`, `app/views/round/menu.scala.html`,
  `test/controllers/RoundHeaderSpec.scala`
- Modify: `app/controllers/RoundController.scala` (`setRound`), `app/controllers/RoundJurorsController.scala`
  (`releaseFreeze`), `app/controllers/RoundMembershipJobController.scala` (`abandon`),
  `app/controllers/RoundOrigin.scala` (only if a page of the menu has no origin yet), `conf/messages.*`,
  the stylesheet that holds `.wlx-setup-*`

**Interfaces:**
- Consumes: `RoundMenuRule.of`, `RoundMenuRule.step`; `flow.RoundActions.of`; `controllers.RoundPhases.read`,
  `RoundViewers.of`, `RoundActionFacts.read`; `RoundStartBlock.stateKey`, `RoundNextStep.stateKey`,
  `RoundJobHold.stateKey` and `afterKey`.
- Produces:
  ```scala
  package controllers
  final case class RoundHeader(
      round: Option[Round],                 // None: the new-round form
      here: flow.MenuTab,
      tabs: Seq[RoundHeader.Tab],
      state: Option[RoundHeader.State],     // None for a new round
      startStop: flow.Availability,
      release: flow.Availability,           // root's release of a left freeze
      abandon: flow.Availability,           // root's abandon of a failed change
      abandonJob: Option[Job],              // the failed job the abandon posts to; its form asks the reason,
                                            // as the Rounds page's does (the service refuses an empty one)
      origin: RoundOrigin,                  // the page the buttons land on
      filter: RoundsFilter)
  object RoundHeader {
    final case class Tab(tab: flow.MenuTab, labelKey: String, url: Option[String], current: Boolean,
        step: Option[Int], done: Boolean, notYetKey: Option[String])
    final case class State(key: String, args: Seq[Any], afterKey: Option[String])
    def load(round: Round, user: User, here: flow.MenuTab, filter: RoundsFilter)(implicit s: DBSession): Option[RoundHeader]
    def forNewRound(filter: RoundsFilter): RoundHeader
  }
  ```
  `load` is `None` where `RoundMenuRule.of` is. A tab's `url`: `Rules` is the round form for those who administer
  and Round info for an organizer; `Files` the review page; `Jurors` the page; `Statistics` the statistics; each
  with `filter.addTo`, except that the review page gets the filter without its Status: `status` is that page's
  own parameter (its tabs of files), and `review?status=active` is a 404. Until step 4 ("the Rounds page's filter
  carried through it") the bar of rounds and the way back lose the Status filter on that one page; the type,
  track and order stay. `labelKey`: `round.tab.rules`, `round.tab.files`, `round.tab.jurors`, `statistics`.
- In part 1 a button's origin is its tab's page (the round form for `Rules`). Part 2 adds the origin as an
  argument, since Round info and the round form are both `Rules` (task 8).
- `views.html.round.menu(header: RoundHeader)`: a `header` with the `h1` (the round as `RoundLabel` writes it; "Add
  round" for a new one), the state line (`id="round-header-state"`), the buttons' forms
  (`id="round-header-start-stop"`, `round-header-release`, `round-header-abandon`; a `Refused` button's reason in
  its place), then `nav#round-menu` with a list of the tabs: `a#round-menu-<id>`, `aria-current="page"` on the
  current one, the step's number and the "done" text of the step bar while set up, a `NotYet` tab as text with
  its reason.
- The state, one function for every phase, from the keys that exist: `round.setup.state.2`/`.3` and the
  `RoundStartBlock` keys while set up, `RoundJobHold`'s while a job holds the round, `round.badge.active` and
  `round.badge.inactive` otherwise. New keys only for a phase that has no text today.
- `setRound`, `releaseFreeze` and `abandon` read `RoundOrigin.of(request)` and land on that page with the message
  they give today; without an origin they land where they do today.

- [ ] **Step 1:** write `RoundHeaderSpec` (with `RoundPhaseFixtures`): for a round of each of the 14 phases and
  for an admin, root, an organizer and a juror, `load` gives the tabs of `RoundMenuRule`, a state whose key exists
  in `messages.en`, and the three buttons as `RoundActions` answers; the rendered template has one `h1`, the
  current tab marked, a form with the CSRF field exactly for each `Offered` button; `forNewRound` renders three
  numbered steps, the first current, no link, no form.
- [ ] **Step 2:** add to it the landing examples: Start and Stop posted with `from=stat`, `review`, `form` and
  `jurors` each answer a redirect to that page, also when refused (a round held by a job: "will be started when
  its job ends"; a round started by someone else meanwhile); another contest's admin, an organizer, a juror and a
  signed-out request are refused as today; the session's contest is unchanged after the POST.
- [ ] **Step 3:** run it; it fails.
- [ ] **Step 4:** write `RoundHeader`, the template, the keys (four files: `round.tab.rules`, `round.tab.files`,
  `round.menu.label`, `round.menu.jurors.not.yet`, and a state key only where none exists) and the landing.
- [ ] **Step 5:** run `controllers.RoundHeaderSpec`, `controllers.RoundOriginSpec`,
  `controllers.MutationAuthorizationSpec`, `views.MessagesCompletenessSpec`, `security.*`.
- [ ] **Step 6:** commit.

### Task 3: a tab shown is a page that opens

**Files:**
- Create: `test/controllers/RoundMenuParitySpec.scala`

**Interfaces:**
- Consumes: `RoundHeader.load`, `RoundPhaseFixtures`, the four pages' routes.

- [ ] **Step 1:** write the spec: for a round of each phase and each kind of account (admin, root, organizer,
  juror of the round, another contest's admin, an inactive membership, signed out), every tab `Open` in
  `RoundHeader.load` answers 200 at its `url`; every tab `Hidden` or absent is refused at the address it would
  have (the status the page gives today: 403, 404, or the sign-in redirect); a `NotYet` tab's address answers as
  the page does today (the jurors form's own "not yet" page). The filter: with `?status=…&track=…` each tab's
  `url` carries it.
- [ ] **Step 2:** run it. Where it fails, correct `RoundMenuRule` (and its spec and the model) to what the pages
  do; list each correction in the commit message. Do not change a page's permission.
- [ ] **Step 3:** commit.

### Task 4: Statistics

**Files:**
- Modify: `app/views/roundStat.scala.html`, `app/views/roundStatTable.scala.html`,
  `app/controllers/RoundController.scala` (`roundStat`), `flow/…/AsBuilt.scala`
- Test: `test/controllers/RoundInfoPageSpec.scala`, `RoundSetupStepsSpec.scala`, `RoundNotDistributedSpec.scala`,
  `RoundsFilterSpec.scala`, `RoundJurorsAuthorizationSpec.scala`, `SeriesAdminAuthorizationSpec.scala`,
  `HelpLinksPageSpec.scala`, `RoundActionsPagesSpec.scala`; `browser-test/tests/organizer.spec.js`,
  `pages.spec.js`

- [ ] **Step 1:** change the specs first: the page has `nav#round-menu` under the bar of rounds, with
  "Statistics" current, for an admin and an organizer (a juror is refused the page, as today); it has no `#round-stat-info`,
  `#round-stat-edit`, `#round-stat-jurors`, no `round-setup-state` line and no `#round-review-link` (the sentence
  that the round's files are not given out stays, without its link); its `h1` is the round.
- [ ] **Step 2:** run them; they fail.
- [ ] **Step 3:** render `round/menu` in the page; remove the three buttons, the state line and the link; the
  page's hidden `h1` goes; `roundStat` loads the header. The link to Disqualified files and to the authors stay.
- [ ] **Step 4:** the model's rows; `flow/test`; the affected specs; commit.

### Task 5: the round form (File rules) and the new-round form

**Files:**
- Modify: `app/views/editRound.scala.html`, `app/controllers/RoundController.scala` (`roundFormView`),
  `flow/…/AsBuilt.scala`
- Test: `RoundSetupWizardSpec`, `RoundSetupStepsSpec`, `RoundFormRefusalSpec`, `RoundInfoPageSpec`,
  `RoundEditPageSpec`, `RoundOriginSpec`, `test/views/RoundLabelSpec.scala`; `browser-test/tests/review.spec.js`,
  `round-form-back.spec.js`, `image-cache.spec.js`

- [ ] **Step 1:** change the specs first: an existing round's form has the menu with "File rules" current and
  the header's state; a new round's has the three steps, the first current (Review Focus 4); no
  `#round-setup-steps`, no `#round-form-info`, no `#round-review-link`; under the menu the line "Which files this
  round takes" (`round.rules.help`, design D's plan §9, 4). The pointers to a section of "Jurors and voting"
  (`#round-form-texts-link`, `#round-form-rating-link`, the jurors per file's) stay: they name a section. Cancel
  and Save land where they do today.
- [ ] **Step 2:** run; fail; then the template and the controller; the form's `h1` goes (question 3).
- [ ] **Step 3:** the model's rows; `flow/test`; the affected specs; commit.

### Task 6: the review page (Matching files) and "Jurors and voting"

**Files:**
- Modify: `app/views/roundReviewHead.scala.html`, `app/views/contestFiles.scala.html`,
  `app/views/round/nextStep.scala.html`, `app/views/round/jurorsForm.scala.html`,
  `app/controllers/RoundReviewController.scala`, `conf/messages.*`, `flow/…/AsBuilt.scala`
- Test: `ReviewAfterDistributionSpec`, `RoundFormRefusalSpec`, `RoundImagesReviewSpec`, `RoundSetupStepsSpec`,
  `RoundJurorsPageSpec`, `ReviewPlacesJurorsFormSpec`, `RoundSourcePreviewSpec`,
  `RoundConflictsAuthorizationSpec`; `browser-test/tests/review.spec.js`, `source-apply.spec.js`

- [ ] **Step 1:** change the specs first. The review page: the menu with "Matching files" current; while the round
  is set up, the line "Check the matching files, then go on to the jurors" (`round.files.help.setup`); no step
  bar, no `#round-review-stats`, `#round-review-info`, `#round-review-edit`, `#round-next-settings`; the box's
  forward button "Next: jurors and voting" (`#round-review-distribute-link`) stays, as the design keeps it
  (`round-review-next`). The jurors form and "Jurors and voting": the menu with its tab current; no step bar, no
  `#round-jurors-review`, no `#round-jurors-rounds` (Rounds is the first item of the top bar). "Round files"
  reads "Matching files" wherever it is shown: `round.review`, `round.back.review`, and the Back texts that quote
  it.
- [ ] **Step 2:** run; fail; then the templates, the controller and the keys (four files).
- [ ] **Step 3:** the model's rows; `flow/test`; the affected specs; commit.

### Task 7: the guide, the help links, the stories, the screenshots, the fragment

**Files:**
- Modify: `docs/user/rounds.md`, `round-create.md`, `round-review.md`, `round-jurors.md`, `statistics.md`,
  `conflicts.md`, `whats-new-26.12.md` (the maintainer, 2026-12-05: 26.12.3 is not cut before step 3 is merged,
  and not necessarily right after it, so this step is in the release that page describes, and so is every later
  step merged before the cut: the setup steps' names, "Matching files" for "Round files", and an item for the
  round's header and menu; if that page is not on master yet, the same text goes into its PR), `app/views/HelpLinks.scala`
  and `test/views/HelpLinksSpec.scala`, `docs/testing/stories.md`, `browser-test/tests/docs-screenshots.spec.js`,
  `docs/ui/practices.md` (the round's menu as the way between a round's pages), `docs/plans/2026-12-04-round-pages-d.md`
  and the roadmap (status), this file ("As built: part 1")
- Create: `changes/unreleased/feature-round-menu.md`

- [ ] **Step 1:** the guide: the setup's steps are "File rules", "Matching files", "Jurors and voting"; a section
  on the round's header and menu (anchor `a-round-menu`, organizers' `o-round-menu`); "Round files" becomes
  "Matching files" with its anchors kept; every sentence that sends the reader to a removed link.
- [ ] **Step 2:** the help topic of the menu (`round-menu`), on the header; `setup-steps` moves from the step
  bar's last item to the header's state while a round is set up.
- [ ] **Step 3:** the stories that walk between a round's pages name the menu; a browser test, tagged with its
  story, that sets a round up through the three numbered tabs and reads the header's state at each (it runs on
  CI).
- [ ] **Step 4:** the screenshots: the header and menu of a round being set up and of an open round, at 1366 and
  390 px for review; every guide image that shows a removed link or the step bar is listed for the CI run.
- [ ] **Step 5:** `python3 scripts/docs-links.py`, `story-coverage.py`, `changelog-fragments.py check`,
  `views.HelpLinksSpec`, `controllers.HelpLinksPageSpec`; commit.

Then, for the PR: one fresh review of the branch on the most capable model; the full Scala suite once; the browser
tests on CI in three engines; the guide's screenshots from CI.

---

## Part 2: the pages that a later step folds into a tab (PR 2)

Branch `feature/round-menu-subpages`, on part 1. These pages stay until their step (design D's plan §3): Round
info (step 5), Disqualified files and a list's lines (step 4), "Edit source and filters…" (step 5), the preview of
a file change (stays).

### Task 8: the header on the five pages

**Files:**
- Modify: `app/views/roundInfo.scala.html`, `app/views/round/conflicts.scala.html`,
  `app/views/roundSource.scala.html`, `app/views/round/sourceEdit.scala.html`,
  `app/views/round/sourcePreview.scala.html`, their controllers (`RoundInfoController`,
  `RoundConflictsController`, `RoundSourceController`, `RoundSourcePreviewController`), `flow/…/AsBuilt.scala`
- Test: `RoundInfoPageSpec`, `RoundConflictsAuthorizationSpec`, `RoundSourcePreviewSpec`, `RoundOriginSpec`,
  `RoundActionsPagesSpec`, `RoundMenuParitySpec`; `browser-test/tests/source-preview.spec.js`, `pages.spec.js`

**Interfaces:**
- Consumes: `RoundHeader.load(round, user, here, filter)`, with `here` the tab the page belongs to: `Rules` for
  Round info and "Edit source and filters…", `Files` for Disqualified files and a list's lines; the preview takes
  the tab that opened it (its origin: the round form or Round info is `Rules`, the review page `Files`; else
  `Rules`).
- Produces: `load` and `of` take the page's origin as an argument, `origin: Option[RoundOrigin]` (none: no
  buttons). Round info passes `Info`, Disqualified files and "Edit source and filters…" an origin of their own if
  `RoundOrigin` has one, else none. **A list's lines and the preview show the header without its buttons:** each
  is addressed by an id (the source's, the job's) that `RoundOrigin` does not carry, and an origin stays a fixed
  word, never an address, so a button pressed there could not land back on it. Start and Stop are one tab away.
- **On these pages the page's tab stays a link.** Part 1 made the current tab text (a link to the page's own
  address dropped its origin). A page of part 2 is not its tab's own page: Disqualified files and a list's lines
  belong to "Matching files", Round info and "Edit source and filters…" to "File rules", and the way back to
  the tab's page is the tab. So the header takes whether the page is the tab's own (`RoundHeader.Tab.current`
  for the mark, and a link unless the page is the tab's own): the tab is marked as the part of the round the
  page is in (`aria-current="true"`, the same look) and is a link to the tab's page. An admin's "File rules" tab
  on Round info leads to the round form, as everywhere.

- [ ] **Step 1:** change the specs first: each page has the menu with its tab current and the header's state; it
  has no plain link to a tab's page: Round info loses `#round-info-stat`, `#round-info-review`,
  `#round-info-form`, `#round-info-jurors-stat` and `#round-info-files-link` (its per-group "Edit" links stay:
  they open a field of the form); Disqualified files loses `#coi-round-back` and its own state line (its Stop
  with the question stays until step 4); a list's lines lose the link "Round files"; the preview keeps its Back
  (design D's plan §8). `RoundMenuParitySpec` gains these pages: each opens for a viewer exactly where its tab is
  shown, or the difference is listed in the spec with its reason (Round info opens for an admin whose "File
  rules" tab leads to the form).
- [ ] **Step 2:** run; fail; then the templates and controllers.
- [ ] **Step 3:** the model's rows; `flow/test`; the affected specs; commit.

### Task 9: what nothing uses any more

**Files:**
- Delete where no caller is left: `app/views/round/setupSteps.scala.html`, `round/setupState.scala.html`, the
  unreached branch of `round/nextStep.scala.html`
- Modify: `conf/messages.*` (keys with no reader: `round.setup.step.*`, `round.review.stats.open`, the state keys
  only the removed lines read), `app/controllers/RoundOrigin.scala` (an origin no link writes any more keeps
  being read: a bookmark may carry it; say so in its comment), the stylesheet, the guide's sentences on these
  pages, `docs/user/images/README.md` after the CI run, `changes/unreleased/feature-round-menu-subpages.md`,
  this file ("As built: part 2")

- [ ] **Step 1:** grep each template and key for readers (templates, controllers, scripts, specs, the browser
  tests, the guide); delete what has none; `views.MessagesCompletenessSpec` and the unused-key check, if the
  project has one, pass.
- [ ] **Step 2:** `Test/compile`, the specs named for a round page, `flow/test`, `security.*`; commit.

Then, for the PR: the review, the full suite, the browser tests and the screenshots as for part 1.

---

## What this step leaves to later steps

- The round form's Save and Cancel still land where they do today (the page the form was opened from, else
  Rounds); a tab carries no origin, so a form opened by its tab cancels to Rounds. Step 5 makes the form the tab.
- The Rounds page's row keeps its four buttons and its Start and Stop (step 6).
- Statistics keeps its link to Disqualified files, and that page its own Stop (step 4).
- `editRound`, `round/conflicts`, the source pages and `rounds` keep their own conditions (steps 4 to 6).
- The addresses `…/files` and `…/rules` (question 4).
- Root's repair of a round's file list stays on Round info until step 4 puts it on "Matching files" (design D's
  plan §9, 5); of root's buttons, this step moves only the release and the abandon into the header, and the Rounds
  page keeps them too.
- Stories as paths in the model (design D's plan §9, 9) are not built here, as in step 2: the module has no notion
  of a path yet. The stories this step touches change as text, and the browser tests keep their tags.

## As built: part 1

Built on `feature/round-menu` (2026-12-05), PR #340: tasks 1 to 7, each reviewed against its brief, then one
review of the whole branch and one fix wave. The header and menu are on the four tabs' pages. Where the build
differs from the tasks above, this section holds.

**What differs from the plan, each decided while building:**

- **Start and Stop show only for a round given out or held by a job** (`RoundHeader.StartStopPhases`). Before
  that the header shows the state and nothing in their place: `RoundActions`' refusals for those phases are the
  Rounds page's texts ("Retry its job in its row"). The constraint "its reason where `Refused`" holds for the
  header's buttons in the phases where they show (a retired contest's Start), not in the setup's.
- **The "File rules" tab carries the page it is on** (`from=`, with the filter), as the links it replaces did, so
  the round form's Save and Cancel come back there. "What this step leaves to later steps" said a form opened by
  its tab would cancel to Rounds until step 5: that line no longer holds. What is left for step 5: a header button
  pressed on the round form lands on the form without the origin the form was opened with (it needs a second
  field).
- **The current tab is text with `aria-current`, not a link.** As a link to its own address it dropped the page's
  origin.
- **A juror has no page of a round at all** (the statistics answer a juror "access denied" today): question 1's
  first wording was wrong, and task 3's spec found it.
- **Organizers see the header's state line in every phase,** the creation's and the frozen states' texts
  included, which only admins saw before.
- **The header reads less than first built.** `RoundHeader.factsNeeded`: the round's facts are read only for
  those who administer a round given out or held; `RoundActionFacts.forHeader`: only what the three buttons need.
  A page that has the viewer, the phase or the facts builds the header from them (`RoundHeader.of`).
- **The model got what it lacked:** `RoundMenu.on` (the pages that render the menu), `MenuItem.viewers` (File
  rules is the round form for those who administer, Round info for an organizer) and what a tab carries;
  `ViewScan` skips "listed, not in the template" for the menu's links only, since `RoundHeader` builds their
  addresses; `AsBuiltMenuSpec` holds the model's menu to `RoundMenuRule` and to the header's buttons. The
  new-round form is not in `on`: it shows the steps without links, which the model cannot say; a spec holds it.
- **`flow.RoundActions` was wrong for a retired contest:** it refused a Stop of an open round, which the
  application does (`Round.setActiveOutcome` refuses only a Start). Corrected, with a parity example.
- **The page's title** is a value, `views.PageTitle` (the navbar's name and the browser's title), on `main` and
  `mainAdmin`; a key converts to it at the other call sites. The first version (the title a key, or a composed
  title) made the navbar's page button show "Matching files: round “name”" and widened the page for a long name.
- **The bar of rounds wraps a long name** (an older fault the new browser test found).
- **Help:** two icons in the header: the menu's (`round-menu`) after the round's name, and, while a round is set
  up, the setup steps' (`setup-steps`) on the state line; on the new-round form after the steps.
- **Start and Stop are a button with its words** beside the state line.

**The model's findings on today's pages: 46 before, 60 after.** All of the new ones are of three kinds, true
until a later step: a name (links elsewhere still say "Edit round N" and "Check the files"; an organizer's File
rules tab opens Round info), the filter (links into and out of Matching files, which now takes it), and two links
to one page that the design keeps (the form's pointers to a section of Jurors and voting; the review page's
"Next: jurors and voting"). One finding of the rule N3 ("File rules" names two pages, one per kind of viewer)
cannot be accepted without changing the rule.

**Statements per page GET for an open round, before the header and after:** the round form 41 and 45, Matching
files 33 and 36, Jurors and voting 102 and 99, Statistics 65 and 62 (each counted when its page was built).

**Open points for the maintainer:**

- On Matching files the Rounds filter's Status is not carried, and the page's own links (its tabs of files, the
  pager, the region menu) drop the rest of the filter: step 4.
- While a round is set up an organizer sees steps 1 and 2 only, though the state says "step 3 of 3": showing the
  third step as text needs a third state of a tab in the rule, the model and the specs.
- Start pressed on a round frozen by a job is saved for after the freeze with no message, as on the Rounds page
  today; it is now on four more pages.
- The not-yet tab's reason is read by a screen reader only; the line under the menu says what to do.
- The words "File rules" and "Matching files" in Ukrainian, Russian and French, and the other new texts, are
  proposals for translation review.
- `views.PageTitle`'s conversion from a key is an `implicit def`: under Scala 3 it may have to become a
  `Conversion`, or the call sites pass the value.
- Statistics and the round form read the round before its jobs, so a distribute that commits between the two
  reads shows a stale state until the next load; the review page reads the job first. Not changed: it needs a
  new entry point to the phase's reading.

**For part 2** (tasks 8 and 9): the origin as an argument of the header (task 8, as written); keys and templates
with no reader since part 1: `round.review.stats.open`, `round.jurors.setup.heading`, `round.setup.steps`,
`round.setup.step.1` to `.3` and `.open`, the headings only the header-less fallbacks read
(`round.review.title`, `round.review.given.out.title`, `round.jurors.heading`, `edit.round`), the template
`round/setupSteps` and `round/nextStep`'s unreached branch.

## As built: part 2

Built on `feature/round-menu-subpages` (2026-12-05), from master after #340 and #339: task 8 (the header on the
five pages) and task 9 (what nothing used any more; the guide, the stories, the browser tests, the fragment), each
reviewed against its brief, then task 8's fix round and, after one review of the whole branch, one fix wave. Where
the build differs from the tasks above, this section holds.

**What was built:**

- **The header on the five pages.** Round info and "Edit source and filters…" belong to File rules, Disqualified
  files and a list's lines to Matching files, a preview to the tab its Back leads to (File rules when the round form
  or Round info opened it, else Matching files: `RoundHeader.tabOf`). Each page has the round as its one `h1`, its
  own name as its `h2` (its parts `h3`) and the browser's title "Round info: round 3" (`RoundHeader.titleOf`).
  Disqualified files is named by its full name, "Disqualified files and conflicts of interest" (`coi.round.page.link`,
  as the links to it say), so that its `h2` differs from its section "Disqualified files".
- **The origin is an argument** of `RoundHeader.load` and `of`, after `here`, also on the tabs' pages. Round info
  passes `Info`; Disqualified files, a list's lines, the source edit and a preview pass none, and get no button and
  read no fact for one.
- **What the pages lost:** Round info its links to the statistics, the review page and the form, its link to
  Matching files in the Files group and to the statistics in the Jurors group, its own state line and the setup's
  state line; Disqualified files its Back and its state lines; a list's lines its link "Round files". Round info
  keeps its per-group Edit links, Disqualified files its own Stop, a preview its Back, the source edit its Cancel.
  Round info keeps Active or Inactive beside the round's type for a round frozen for another round's job or left
  frozen, whose header state says who holds it, not whether it is open (task 8's fix round 1). The type's icon has
  its word beside it ("Rating", "Yes/No", "Comments only", the round form's vote types; the fix wave), so that line
  is never an icon alone.
- **The clean-up:** the templates `round/setupSteps` and `round/setupState`, `round/nextStep`'s branch for the round
  form, `RoundNextStep.stateKey`, `linksReview`, `WhichFiles` and `Steps`, Round info's `filesLink`, the step bar's
  separator rules and the class `wlx-setup-link`, and fourteen keys from the four messages files, thirteen in task 9:
  `round.review.stats.open`, `round.jurors.setup.heading`, `round.setup.steps`, `round.setup.step.1`, `.2` and
  `.open`, `round.review.title`, `round.review.given.out.title`, `round.jurors.heading`, `round.info.title`,
  `coi.round.title.of`, `round.source.edit.heading`, `round.source.preview.heading`; in the fix wave
  `coi.round.title`, which the page's new name left without a reader.
- **Long text wraps on the pages of a tab** (the fix wave): Round info's settings' values (the round's name and its
  track label among them), a list's heading, a preview's source cells and its lines on the rounds the change affects
  (`overflow-wrap: anywhere` on the element that holds the text), and Disqualified files' file cells (`text-break`).
  Its person and "by" cells stay whole: a cell with `text-break` can be given less than its shortest word when the
  table is narrow, and a name or an e-mail address would then split mid-word.
- **The model:** `RoundMenu.on` gains the five pages; `RoundMenu.noOrigin` (new) names the four without an origin,
  where `resolved` puts no header button and File rules passes on another page (`Carries.PassAndFilter`); Round info
  is open to root and in every phase, as the statistics are, a list's lines to root. A page that takes an origin
  and has no Back (Disqualified files) is drawn without "↩ Back to the page that opened it", and a link into it is
  judged as one into a page without an origin (B2: whether a link leads back), its own B1 saying it has no Back.
- **The guide, the stories and the browser tests:** the header's section lists the pages of a tab; the info page,
  the Disqualified files page, a list's lines, the source pages and the round form's Save and Cancel say what
  changed; stories O-12, O-13, A-40 and A-42; `round-menu.spec.js` (the long name on Round info, Disqualified files,
  the source edit and a preview; an organizer on Round info and Disqualified files; Stop on Round info).

**What differs from the plan, each decided while building:**

- **On a page of a tab, the tab is a link,** marked `aria-current="true"` with the current tab's look; it is text
  only where its address is the page itself (an organizer's File rules on Round info, `RoundHeader.ownPage`).
- **Only Round info has the header's buttons.** No value is added to `RoundOrigin`: the plan's task 8 said an origin
  of their own "if `RoundOrigin` has one, else none", and Disqualified files keeps its own Stop with its question
  until step 4, where a second Stop in its header would make two.
- **`round.setup.step.3` stays:** the flow model names it (the Jurors page's `also`). `edit.round` and
  `edit.round.n` stay: the round form's title and its fallback read them, and so do the Rounds page and the model.
- **No header-less fallback is left but the round form's.** Every role that opens one of these pages maps to a
  viewer with a menu, which `RoundMenuParitySpec` holds for every phase and account; so the fallback headings of
  Matching files, Jurors and voting, Statistics and the five pages went, with Jurors and voting's own hold line. The
  round form keeps its own: a refused save shown again after the round was deleted has no header.
- **No new story:** O-13 covers the way from a page of a tab back to its tab's page.
- **The long name in the browser test** is checked on the four tabs' pages, Round info, Disqualified files, the
  source edit and a preview, not on a list's lines: the browser tests' fixture has no file list outside the guides'
  screenshots, and a new list's lines are looked up on Commons. The test now gives its round out and leaves it
  stopped.
- **Disqualified files keeps `from` through its forms** though nothing reads it there now that it has no Back.
- **File rules from a page no origin names passes on another page as the form's way back** (`RoundHeader.Passes`,
  task 8's fix round 1): from Disqualified files and a list's lines Matching files, the page of their tab, so the
  form's Save and Cancel land there; from the source edit and a preview the page that opened them, none without one.
- **Round info reads the phase once** and builds its header with `RoundHeader.of` from its own reads (its setup step,
  "being searched", the viewer and the contest), as the review page does (task 8's fix round 1).

**The model's findings on today's pages: 60 before part 2, 58 after.** The ones that went: links that said "Check
the files" or "Edit round N", links without the filter and duplicate links to a tab's page, most on Round info and
Disqualified files. The ones that came are mostly of two kinds, true until steps 4 and 5: eleven B2, mostly a tab's
page opened from a page of a tab with no link back there (the menu links the tabs' pages, not the pages of a tab),
and B1 for File rules opened from a page no origin names, whose form's Back skips that page (it passes on Matching
files, or the page that opened it); with them B1 for Disqualified files, which takes an origin and has no Back, N1
for an organizer's File rules, which opens Round info, and one F1. By rule: B1 4 to 7, B2 3 to 11, D1 7 to 4, F1 15
to 9, N1 17 to 13; the others as they were. Task 9 changed no finding; the fix wave turned one B1 into a B2 (the
preview's link to Disqualified files, which has no Back to skip the preview: no link leads back there) and renamed
the page in the findings that name it. The B1 of the File rules tab on Disqualified files
and a list's lines says "with this page's own origin": the model's nearest word (`PassAndFilter`) for a link that
passes on another page; they pass on Matching files.

**Statements per page GET, before the header and after** (an open round, admin and organizer): Round info 36 and
40, 26 and 29; Disqualified files 10 and 14; a list's lines 13 and 17; Edit source and filters 27 and 31; a preview
19 and 23, 17 and 21. The header reads the viewer and the phase again: the pages' own reads are not passed to it,
but on Round info since task 8's fix round 1, which reads the phase, the viewer and the contest once: 38 before the
fix and 37 after (organizer 27 and 27); a round at setup step 2, 29 and 25 (organizer 25 and 21). The fix wave added
no statement (the type's word comes from the round already read).

**Open points for the maintainer:**

- The statements above: Disqualified files, a list's lines, the source edit and a preview read the viewer and the
  phase again for their header (3 to 4 statements). Passing a page's own reads to `RoundHeader.of`, as the tabs'
  pages and Round info do, would save them.
- The eleven B2 findings: from Statistics, Jurors and voting or an organizer's Round info no link leads back to the
  page of a tab the user came from (and none from Disqualified files to the preview that linked it); steps 4 and 5
  fold those pages into their tabs.
- The model's `Carries.PassAndFilter` is exact for the source edit and the preview, which pass on the page that
  opened them, and imprecise for Disqualified files and a list's lines: there the form's Save and Cancel land on
  Matching files, while the model computes the page they were opened from.
- The eight removed fallbacks: a page without a header (none today, by the parity spec) renders without its `h1` and
  its state line, since each template is `@for(h <- header)`; it does not fail.
- A list's "Back to the preview" carries no origin (the preview links the lines without one), so a preview opened
  from the round form or Round info, left for its list and come back to, is marked Matching files, where its Back
  then goes.
- Disqualified files takes the origin it was opened with and has no Back (a listed B1): an admin who opened it from
  Round info had "Back to Round info", and no tab of theirs leads there now (their File rules is the round form). The
  browser's Back and the Rounds page's "i" do; step 4 folds the page into Matching files.
- Disqualified files, a list's lines, the source edit and a preview have no Start or Stop in their header (one tab
  away); Disqualified files keeps its own Stop until step 4.
- Disqualified files keeps the `from` it was opened with through its forms, with no reader: it can go with step 4.
- A crafted `from` on Disqualified files gives no field and no link (an example holds it, task 8's fix round 1).
- The browser tests not run here (`round-menu.spec.js`, and task 8's `source-preview`, `source-apply`, `pages`,
  `docs-screenshots`) run on CI; the page tour's new entry and the header's scans on the source pages may find an
  older accessibility issue there.
- The guide's images to make again on CI: `admin-round-info`, `admin-round-info-rating`, `organizer-conflicts`,
  `admin-round-file-list-lines`; `admin-source-preview` and `admin-source-apply` only if the run shows a change
  (their crops are under the header and their headings kept their look).
