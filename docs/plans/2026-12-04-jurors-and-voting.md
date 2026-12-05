# "Jurors and voting" (design D, step 2): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** part 1 built (2026-12-04, "As built: part 1" below), in review; part 2 built (2026-12-05, "As built:
part 2" below, with the texts' draft of the Review Focus's item 2), in review; part 3 built (2026-12-05, "As built:
part 3" below, with task 8b's guard and notice), in review, its open points for the maintainer listed there. The
maintainer saw the plan and its four questions with their recommendations and said to continue; none was changed,
so the plan is built as written, and "Questions for the maintainer" stays open for a later change of mind.

**Goal:** One page, "Jurors and voting", holds a round's jury for its whole life: the jurors and every change of
them, the jurors per file, the files each juror gets, the rating, and what the jurors are told. Statistics becomes a
page to read. The vote type and the highest rate can be changed there until the first vote is cast.

**Architecture:** The jurors form's address (`/admin/rounds/{id}/jurors`) becomes the page for every phase from
"files found" on. Its controller reads the round's phase, the viewer and the facts once
(`RoundPhases`, `RoundViewers`, `RoundActionFacts`) and asks `flow.RoundActions`; the template shows a button where
an action is offered, the reason in its place where it is refused, and nothing where it is hidden. The POSTs keep
their services and their checks under the round's lock; what changes is where they land (back on the page) and what
they say. The live model (`flow.models.AsBuilt`) changes in the same PR as each template.

**Tech Stack:** Play 3 and Twirl, ScalikeJDBC, the `flow` module; specs2 with the test database, the browser
tests (Playwright); no new library and no new script in parts 1 and 2 beyond what the pages load today.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §1, §2, §3, §6 (step 2), §7 and §9 (item 10);
[the flow model plan](2026-12-04-flow-model.md) §10.2; [the rating lock plan](2026-12-01-rating-lock-new-rounds.md)
(the rule for part 3); `flow/src/main/scala/flow/models/DesignD.scala` (the page's rows).

## Global Constraints

- **Three PRs,** each releasable alone and each with its guide text, help links, messages in all four
  `conf/messages.*` files, screenshots and changelog fragment (design D's plan §7): part 1 the page, part 2 the
  jury's changes in place, part 3 the vote type until the first cast vote.
- **Authorization:** every action keeps its `Secured` builder and permission. The page is a GET and may switch the
  session's contest; a POST never does (`Secured.inContest`). The page is for those who administer the round
  (`RoundViewers`: `Admin`, `Root`); an organizer, a juror, another contest's admin, an inactive membership and a
  signed-out request are refused, each with a test. The adapters take the user as the action's builder passes them.
- **Own votes:** one who judges the round while it is open changes neither its jurors per file nor its files
  (`RoundFacts.ownVotesOnly`); the page says why in the button's place (`round.own.votes.changes`), as today.
- **CSRF and errors:** every button is a POST with the token; a refusal is a message key shown at its section, with
  the logged reference where the service gives one.
- **"Offered means allowed":** the page shows a button exactly where `RoundActions` says `Offered`. The model's
  rules O1 and O2 hold for the page's rows with no finding, and `RoundActionsPagesSpec` opens the page for a round
  of every phase.
- **The model first:** each PR changes `flow.models.AsBuilt` (and `DesignD` where the build decides something the
  design left open), writes the reports and expected files again, and reads their diff.
- **Front end:** the Modern Web Guidance skill before each template or stylesheet change, inside the browser floor;
  the UI review checklist; screenshots at 1366 and 390 px for review.
- **Run sbt only through** `scripts/agent-check.py --lock`; start with the affected specs.
- **No personal data and no local paths** in any file; commits with the message from a file.

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **A change confirmed on a page that is out of date.** The jury changed, or a vote was cast, between the preview
   and the confirm. Expected: nothing is changed and the section shows the preview again with its reason (the
   services' `JuryChanged`, the quorum's stale outcome, part 3's "a vote was cast"). Tests in parts 2 and 3.
2. **Typed texts lost by another section's button.** The directions are edited, then "Add juror" is pressed.
   Expected: each section is its own form; a section with unsaved text says so before the page is left (the round
   form's guard, reused). Test in part 1.
3. **A juror of the open round who administers it.** Expected: pause, add and reassign stay theirs; the jurors per
   file and the vote type show the reason. Test in part 1 (the page) and part 3.
4. **Old addresses.** `…/add-juror`, `…/reassign-juror` and `…/quorum`, with or without their parameters, and
   `from=` values of pages that no longer link them. Expected: each redirects to the page with its section open;
   an unknown juror is a 404. Test in part 2.
5. **A round nobody can change now** (held by a job, frozen for another round, being given out). Expected: the
   page opens, shows the jury and the job, and every button's place has its reason. Test in part 1.
6. **A vote from a page that shows the old rating, and a juror who was not told** (CodeRabbit on #324; the
   maintainer, 2026-12-05). A juror opened a yes/no page; the round became rated before any vote; the juror then
   votes on the page still open. The vote's request carries only a number (`…/select/{n}`), so "yes" would be
   stored as rate 1 of the new scale; the pause of the change refuses a vote only while the change runs. The
   maintainer first decided against a guard (very unlikely: a round made with the wrong rating is closed fast),
   then for one, "just to make sure that nothing goes wrong in any way", and named the bigger problem: "juror
   finding out without any notice that round type is changed" (stale jurors, not only stale pages). Expected, in
   task 8b: the vote is refused, nothing is stored, and the juror is told to reload; and a juror of a round whose
   rating changed after it was given out is told so on the round's pages. Tests in part 3.

---

## Decided here (for the maintainer to confirm with the plan)

- **The address and the phases.** `GET /admin/rounds/{id}/jurors` is the page from `ready` on: the form of
  step 3 while the round is held in review (as today), the sections below once it is given out. Before its files
  are found, and for a creation that failed or was cancelled, it shows the round's state and its next step, no
  section.
- **The sections, in the decided order** (flow model plan §10.2): **Jurors** (the table: each juror, their files
  and progress, Pause or Resume; "Add juror…"; "Reassign files…" beside a juror with unrated files; "Resume and
  give a fair share…" beside a paused one); **Jurors per file** (the number, "Change…"); **Files for each juror**
  (one line: the round's files × jurors per file ÷ active jurors, or "every file" when every juror gets all);
  **Rating** (the vote type and highest rate, the file score rule, the criteria, the worst mark); **Directions and
  coordinator note**; **Deadline**. Each section that can be saved is its own form with its own button.
- **A preview "in place" is the page again with the section open** (part 2): choosing a juror or a number is a GET
  of the page with that choice (`?add=`, `?reassign=`, `?perFile=`), and the section then holds the preview and
  the confirm button, at its anchor. No new script: it works without JavaScript, and a later step may load the
  section without the reload. The services' previews (`RoundRebalanceService.preview`, `reassignPreview`,
  `RoundQuorum.preview`) are unchanged.
- **After a change the user is on the page,** at the section, with the success message. For a juror added, files
  reassigned and the jurors per file changed it ends with "Each juror's share changed. Check the directions and the
  deadline below." (decided 2026-12-04). A refusal shows the section's preview again with the reason.
- **Statistics** loses "Add juror…", "Change…", "Reassign files…" and "Resume and give a fair share…"; it keeps
  the jurors per file as text and Pause/Resume beside a juror, and gets one link, "Jurors and voting". The round
  form loses its Jurors panel and, for a round given out, the rating and the texts for jurors: a line links the
  page instead. Round info's jury links lead to the page.
- **The Rounds page:** a round given out gets the link "Jurors and voting"; a round waiting for its jurors keeps
  its button, now "Next: jurors and voting".
- **`RoundOrigin`** gets one more value, `Jurors`, so that Pause/Resume returns to the page it was pressed on
  (Statistics or this one). The add, reassign and quorum pages stop using origins: they always land on the page.
  The clean-up of `RoundOrigin` is step 6's.
- **The names.** The page is "Jurors and voting" (`round.tab.jurors`) in its title, its links and the step bar
  ("3 Jurors and voting"). The Ukrainian, Russian and French names are settled in part 1's PR by translation
  review; the plan proposes none.

## Questions for the maintainer

1. **An organizer and the jurors per file.** Today an organizer may open the jurors per file page and see the
   figures of a change, without the button. The page is for those who administer the round, so that view would go;
   an organizer keeps the number on Statistics. **Recommended:** let it go. The alternative is a read-only view of
   the page for organizers, which is step 3's question (who may open which tab).
2. **"In place" without a script.** As decided above: the page again with the section open. **Recommended:** yes
   for this step; it is the smallest thing that puts every change on one page.
3. **Three PRs, each released when ready.** After part 1 the jury's changes still open their own pages (and come
   back to the new page); after part 2 they are sections. **Recommended:** yes. The alternative is one PR of about
   twice the size.
4. **The vote type of a round with criteria.** The rating lock plan leaves the criteria and the worst mark to "the
   rules they have now". **Recommended:** unchanged in this step: a round that has criteria keeps its vote type
   (`voteTypeHeld`), with that reason.

---

## Part 1: the page

Branch `feature/jurors-and-voting-page`. A user sees: one page for a round's jury from step 3 to its end, with the
texts for jurors saved there; the links to it. The jury's changes still open their pages and return to this one.

### Task 1: the model's rows and the page's facts

**Files:**
- Modify: `flow/src/main/scala/flow/models/AsBuilt.scala` (the Jurors page: its name, phases, sections' controls;
  Statistics, the round form, Round info and Rounds: the links that change), `flow/src/main/scala/flow/RoundActions.scala`
  (an action for the texts' save, if `round-form-save` does not fit: see Interfaces)
- Test: `flow/src/test/scala/flow/RoundActionsSpec.scala`, `ModelsSpec.scala`; the expected files

**Interfaces:**
- Produces: the page's rows in `AsBuilt` as `DesignD` has them for part 1 (`round-jurors-form`, `round-voting-save`,
  `round-juror-pause`, and links `round-juror-add-link`, `round-juror-share`, `round-juror-reassign`,
  `round-quorum-link` to today's pages until part 2); `RoundActions.buttons("round-voting-save")` stays
  `"round-form-save"` only if the save of the texts is offered exactly where the form's Save is; otherwise a new
  action `round-texts-save` (offered to those who administer in every phase from `ready` on: the texts are saved
  in any state, also while jurors vote), with its examples first.

- [ ] **Step 1:** write the failing examples (the action's phases; the model's page open in `ready`, the phases
  given out and held; no O1 or O2 finding on the page).
- [ ] **Step 2:** run `flow/test`; see them fail.
- [ ] **Step 3:** the rule and the rows; `FlowTool render`, then `expected`; read the diff (the findings of
  Statistics' and the round form's Pause/Resume stay until those templates change in task 3).
- [ ] **Step 4:** `flow/test` passes. Commit.

### Task 2: the page for a round given out

**Files:**
- Modify: `app/controllers/RoundReviewController.scala` (`jurors`, `jurorsView`), `app/views/round/jurorsForm.scala.html`
  (split: the step's form as today, and the sections), `conf/routes` (a POST for the texts' save),
  `conf/messages.{en,fr,ru,uk}`, `app/controllers/RoundOrigin.scala` (`Jurors`)
- Create: `app/views/round/jurors/` (one template per section: `juryTable`, `perFile`, `share`, `rating`, `texts`),
  `app/controllers/RoundJurorsPage.scala` (the page's value: the phase, the viewer, the actions, each section's data)
- Test: `test/controllers/RoundJurorsPageSpec.scala` (new), `RoundActionsPagesSpec.scala` (the page's buttons),
  `RoundOriginSpec.scala`

**Interfaces:**
- Consumes: `RoundPhases.read`, `RoundViewers.of`, `RoundActionFacts.read`, `flow.RoundActions.of`.
- Produces:
  ```scala
  // and each section's data: the jurors' table, the texts' form, the rating's locks
  final case class RoundJurorsPage(round: Round, phase: flow.Phase, viewer: flow.Viewer,
      actions: Map[String, flow.Availability], jury: RoundRebalanceService.Jury, texts: Form[RoundService.Details])
  object RoundJurorsPage { def load(user: User, round: Round): Option[RoundJurorsPage] }  // None: nobody to the round
  // a template helper: the button, its reason, or nothing
  @round.jurors.action(page.actions("round-juror-pause")) { button } 
  ```
  `POST /admin/rounds/{id}/jurors/texts` → `RoundReviewController.saveTexts(id)`: `withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true))`,
  the round read in its own contest, `Round.setDetails` in one transaction, back to the page's texts section.

- [ ] **Step 1: the failing spec.** `RoundJurorsPageSpec`, with `RoundPhaseFixtures`: for a round of every phase the
  page answers 200 to the admin and root and shows the sections of that phase (none before `ready`; the step's form
  in `ready`; the six sections once given out); 403 or 404 for an organizer, a juror, another contest's admin, an
  inactive membership; a redirect to sign-in when signed out; the texts' save keeps what was typed and says so; a
  refused save (too long, a wrong date) shows the form again with its error; one who judges the open round sees the
  jurors per file's reason; a held round shows each reason and the job (Review Focus 3, 5).
- [ ] **Step 2:** run it; see it fail.
- [ ] **Step 3:** the page value, the controller, the templates (consult the Modern Web Guidance skill first:
  forms, tables, the section headings as landmarks), the messages in four files.
- [ ] **Step 4:** the spec passes; `RoundActionsPagesSpec` passes with the page among those it opens;
  `testOnly security.*`. Commit.

### Task 3: the links to the page, and what leaves the other pages

**Files:**
- Modify: `app/views/roundStat.scala.html`, `roundStatTable.scala.html`, `round/statActions.scala.html` (the link to
  the page; the jury's links stay until part 2), `app/views/editRound.scala.html` (no Jurors panel; for a round
  given out no texts and no rating, a line linking the page), `app/views/roundInfo.scala.html`,
  `app/views/rounds.scala.html` (the link; "Next: jurors and voting"), `public/javascripts/round-form.js` (the
  panel's lazy load goes), `app/controllers/RoundController.scala` (`saveRound` no longer takes the texts of a
  round given out; `setRoundUser` returns to `Jurors` when pressed there), the model, the messages
- Test: `test/controllers/RoundEditPageSpec.scala`, `RoundInfoPageSpec.scala`, `RoundsFilterSpec.scala`,
  `test/views/RoundStatTableViewSpec.scala`, `javascript-test/round-form.test.js`,
  `browser-test/tests/organizer.spec.js`, `review.spec.js`

- [ ] **Step 1:** change the specs to the new places (each link's presence and target; the round form of a round
  given out has neither the texts nor the Jurors panel; a save of that form leaves the stored texts as they are).
- [ ] **Step 2:** run them; see them fail.
- [ ] **Step 3:** the templates, the script, the controller, the model; reports and expected files again.
- [ ] **Step 4:** the specs, `flow/test`, the browser tests named above. Commit.

### Task 4: guide, help links, stories, screenshots, changelog

**Files:**
- Modify: `docs/user/round-jurors.md` (the page as the place for the jury, its sections; anchors kept),
  `statistics.md`, `rounds.md`, `round-create.md`, `admin-guide.md`; `app/views/HelpLinks.scala`;
  `docs/testing/stories.md` (the stories this touches, as paths in the model: design D's plan §9, 9);
  `browser-test/tests/docs-screenshots.spec.js`; `docs/ui/practices.md` (the page reads `RoundActions`: the rule
  for the pages that follow); `docs/plans/2026-12-04-round-pages-d.md` and the roadmap (part 1 built)
- Create: `changes/unreleased/feature-jurors-and-voting-page.md`

- [ ] `HelpLinksSpec`, `scripts/docs-links.py`, `scripts/story-coverage.py`, the screenshots' spec; the UI review
  checklist; the PR with its "Modern Web Guidance" note. One fresh review of the branch, then its fixes.

---

## Part 2: the jury's changes in place

Branch `feature/jurors-changes-in-place`, from part 1's. A user sees: Add juror, Reassign files and the jurors per
file as sections of the page, each with its preview and confirm button; the three old pages redirect.

### Task 5: the sections with their previews

**Files:**
- Modify: `app/controllers/RoundReviewController.scala` (`jurors` takes `add`, `reassign`, `perFile` and the
  donors' and receivers' ticks), `RoundJurorsPage.scala` (the three previews), `app/views/round/jurors/*`,
  `app/controllers/RoundJurorsController.scala` and `RoundQuorumController.scala` (the POSTs land on the page; the
  GETs redirect to it), `conf/routes`, the messages (the success sentence), the model (`AsBuilt`: the three pages
  go, their buttons become the page's with `after` and `says`)
- Delete: `app/views/round/addJuror.scala.html`, `reassignJuror.scala.html`, `quorum.scala.html` once nothing
  renders them
- Test: `RoundJurorsPageSpec.scala`, `RoundJurorsAuthorizationSpec.scala`, `RoundReassignAuthorizationSpec.scala`,
  `RoundQuorumAuthorizationSpec.scala`, `RoundOriginSpec.scala`, `javascript-test/preview-confirm.test.js`

- [ ] **Step 1: the failing specs.** For each of the three changes: the choice opens its preview in its section;
  the confirm lands on the page with the decided sentence; `JuryChanged`, a busy round, a change half applied and
  each of the service's refusals show the section again with the reason and change nothing (Review Focus 1); every
  negative authorization case of the old page holds for the new address; the old addresses redirect, keeping the
  choice (Review Focus 4); the confirm button is there exactly where `RoundActions` offers it.
- [ ] **Step 2 to 4:** as in task 2. The services are not changed.

### Task 6: Statistics as a page to read; the guide

**Files:**
- Modify: `roundStatTable.scala.html`, `round/statActions.scala.html` (the jury's links go; Pause/Resume and the
  jurors per file's text stay), the model, `docs/user/round-jurors.md`, `statistics.md`, the screenshots, the
  stories; a changelog fragment
- Test: `RoundStatTableViewSpec.scala`, `RoundActionsPagesSpec.scala`, `browser-test/tests/organizer.spec.js`

- [ ] The specs first, then the templates; the model's findings for these pages are gone from the expected file
  (the add page that works for a round in review with no link to it; Pause/Resume shown while a job holds the
  round, if the table now reads `RoundActions`). One fresh review of the branch, then its fixes.

---

## Part 3: the vote type and the highest rate until the first cast vote

Branch `feature/vote-type-until-first-vote`, from part 2's. The rule is the rating lock plan's (decided 2026-12-01
and 2026-12-03; design D's plan §9, 10): a vote is a rate other than 0 or a criterion's mark, in `vote` or
`vote_aside`; a round given out may change its vote type and highest rate until its first cast vote, also while it
runs; the change is applied under the round's pause; not while a job has the round, a change is half applied, or a
later round takes its files.

### Task 7: the rule in `RoundActions` and one function in the application

**Files:**
- Modify: `flow/src/main/scala/flow/RoundActions.scala` (an action `round-rating-save`; facts `votesCast`,
  `takenByLaterRound`), `app/controllers/RoundActionFacts.scala`, `app/controllers/RoundEditState.scala` (its
  `ratesEditable` and `ratesReason` read the same rule), `app/services/RoundService.scala` (the one check, under
  the round's lock)
- Test: `RoundActionsSpec.scala`, `RoundActionsParitySpec.scala`, `RoundEditStateLoadSpec.scala`

**Interfaces:**
- Produces: `RoundActions`' answer for `round-rating-save`: offered to those who administer in `ready`, `nofiles`
  and `unfinished` as today's jurors form allows, and in `open` and `stopped` while no vote is cast; refused with
  its own reason for each state that refuses it (a vote was cast; a job has the round; a change is half applied; a
  later round takes its files; held or frozen; the round has criteria and criteria are off), each a message key in
  four files; hidden before the round's files are found. `RoundService.ratingChangeRefusal(round)(implicit
  session): Option[JobError]`, read under the round's lock by the save and plainly by the facts.

- [ ] Examples first (the module's, then the parity example against the new function); then the rule.

### Task 8: the change, applied under the pause

**Files:**
- Modify: `app/services/RoundService.scala` (the save: the round locked and paused as a change of its files
  pauses it, "no cast vote" read again, the rating saved, the round resumed; a vote cast meanwhile is refused with
  the existing "reload shortly"), `app/controllers/RoundReviewController.scala` (a POST for the rating section),
  `app/views/round/jurors/rating.scala.html`, `conf/routes`, the messages, the model
- Test: `test/services/RoundRatingChangeSpec.scala` (new: each state of the rating lock plan's "Tests", and a vote
  racing the change), `RoundJurorsPageSpec.scala`, `RoundFormRefusalSpec.scala`, a browser test of the section

- [ ] The specs first: the change in each open state; each refusal with its key and nothing changed; a vote cast
  between the page and the save refuses it under the lock; a juror's vote during the change gets "reload shortly"
  and the round is open again after; the round's earlier Start or Stop is kept.
- [ ] The success message of a rating change ends with a sentence telling the admin that jurors who have the
  round open must reload the page (a message key, four files). The guard on votes and the jurors' notice are task
  8b's.
- [ ] Then the save and the section. `testOnly security.*`.

### Task 8b: a vote from a page of the old rating is refused; jurors are told the rating changed

Added 2026-12-05 (the maintainer; Review Focus 6). After task 8, which leaves the vote path as it is.

**Files:**
- Modify: the vote endpoints (`GalleryController.selectWS`, `LargeViewController.rateByPageId`, the criteria's
  marks), the service that stores a vote under the vote gate (`Round.voteGate`), the gallery's and the large
  view's templates and scripts (the value each vote request sends), the messages, the jurors' pages' notice
- Test: a spec per vote endpoint, `RoundRatingChangeSpec`, Jest for the scripts, a browser test of a page left
  open across a change and of the notice

- [ ] **The guard.** Each vote request names the rating its page showed (the stored rates id: the vote type and
  the highest rate in one value). The server compares it with the round's rating in the vote's own transaction,
  after the vote gate's shared lock on the round's row, which the change's `FOR UPDATE` waits for; never before
  the gate or in an earlier transaction. A difference is refused with a message key that tells the juror the
  rating changed and to reload (four files), storing nothing: in the gallery beside the file, in the large view
  as its other refusals are shown. **No marker on the round** (the maintainer: "marking a round just for that
  seems redundant"): a request that names no rating (a page opened before this release) is stored as today
  unless the round's change log holds a rating change made after the round was given out (task 8's entry), read
  only for such a request.
- [ ] **The jurors' notice.** A juror of a round whose vote type or highest rate changed after it was given out
  sees, on the round's gallery and large view, what changed and when ("This round's rating changed on …: it is
  now …, it was …"), from task 8's entry in the round's change log, until they cast their first vote in the
  round (a change is only possible before any vote, so every juror of the round starts there; a juror who voted
  since has seen the new rating). No stored "seen" state and no migration; the log is read only for a juror with
  no cast vote in the round. The admin's success message says the jurors will see this notice.
- [ ] Specs first: each vote endpoint with a page of the old vote type and of the old highest rate; a vote that
  reads the round before the change and would store after it (it waits for the gate, then is refused); a request
  without the value before and after a change; the notice for a juror with no vote, gone after their first vote,
  never for an organizer's or admin's read-only view of a juror's files, never naming who changed it; a browser
  test of both. `testOnly security.*`. The gate's cost: one comparison of a value already read under the lock;
  say in the report what a vote request, the gallery and the large view each read now and before.
- [ ] **Measured before it is put up for merge** (the maintainer asked whether the guard affects voting,
  2026-12-05): `gatling.simulations.VotingSimulation` on the branch's base and on its head, as
  `docs/performance/practices.md` says (never in an sbt session where `coverage` is on), the two results in the
  PR. A difference beyond the run-to-run spread is a finding to fix, not to explain.

### Task 9: guide, texts, changelog

- [ ] `docs/user/round-jurors.md` (`a-rating-type`), `round-create.md`, `rounds.md`: "until a juror votes"; the
  locked texts of #286 that this rule replaces; the rating lock plan's status; a changelog fragment; the roadmap.
  One fresh review of the branch, then its fixes.

---

## As built: part 1

- **The page** (`RoundReviewController.jurors`, `controllers.RoundJurorsPage`, `app/views/round/jurors/`): before
  the round is given out, what the jurors form showed before (the job, the state, step 3's form while the round is
  ready); once it is given out (open, stopped, held by a job, frozen), six sections under their own headings:
  Jurors, Jurors per file, Files for each juror, Rating, Directions and coordinator note, Deadline. A job of the
  round's own that holds it is said above them. The texts and the deadline are one form with one Save
  (`POST /admin/rounds/{id}/jurors/texts`, `RoundReviewController.saveTexts`: the round's contest checked without
  switching the session, the save under the round's lock, logged in the round's change log).
- **The links** (task 3): the Rounds row's fourth icon button for a round given out; "Next: jurors and voting" on
  the Rounds row, the setup line and the review page's next step of a round waiting for its jurors (the jurors
  form's own submit keeps "Distribute to jurors"); "Jurors and voting" on Statistics once the round is given out;
  the round form's line in the texts' place; Round info's Edit of the texts and of the jurors and its "Change…".
  The round form of a round given out lost its Jurors panel (with `GET /roundstat/{id}/table`, its lazy load and
  its message) and its texts; a stale or crafted round form's posted texts are dropped before the form is bound,
  and when they differ from the stored ones the save says so in a warning (`round.texts.not.changed`).
- **Help and guide** (task 4): a help icon on every section heading of the page, two new topics
  (`jurors-and-voting`, `files-for-each-juror`, both in `docs/user/round-jurors.md`); the guide, the stories A-32
  and A-40, the UI practices (§3.7: a rebuilt page asks `RoundActions` through one helper) and the testing practices
  (§4.6) follow the page.

**Decided while building.**

- The model's rows changed with their templates: task 1 added only the module's action and design D's row, and the
  live model's rows came with the page (task 2) and with the links (task 3), since two specs hold the live model to
  the templates and the suite had to pass after every task.
- The texts' save is an action of its own, `round-texts-save`, not the round form's save under another name. It is
  offered to those who administer the round in the six phases of a round given out and hidden before (while the
  round is ready, Distribute saves the texts, with no button of their own). Design D's `round-voting-save` is
  `round-texts-save` in those phases; `RoundActions` has 17 actions.
- In part 1 the page's Jurors and Jurors per file are the statistics' table with its actions row, shown with this
  page as their way back (`RoundOrigin.Jurors`, which Pause/Resume's return uses too). The jury's changes open their
  own pages and come back here. No new table was built, since part 2 replaces those links by sections.
- The rating is shown read only (with the lock's reason, and an Edit to the round form's field where something can
  still change), and the round form keeps its rating fields: the rating's POST is part 3's. Only the Jurors panel
  and the texts left the round form.
- No guard for unsaved text was made: the round form's draft script is tied to that form and its server key. Text
  typed in the directions is lost if another button of the page is pressed first; the guide says to save first.
- Statistics links the page only once the round is given out. While it is ready, the setup line's "Next: jurors and
  voting" already links it, and a second link would be the model's D1.
- Organizers no longer get "Change…" beside the jurors per file on Round info: it leads to this page, which is for
  those who administer the round (the plan's question 1, taken as recommended). It comes back with step 3's "who
  may open which tab" if wanted.
- The Rounds row's link is an icon button named "Jurors and voting of round X", like its three neighbours; the name
  contains the page's name, so N1 holds.
- The stories are updated as text in `docs/testing/stories.md`. Design D's plan §9 (item 9) wanted the stories this
  step touches as paths in the model; the module has no notion of a path yet, so a story the pages no longer allow
  is not caught by the model until paths exist.

**The task reviews.** Task 1 and task 2 were reviewed clean. Before task 3's review, two of its own concerns were
fixed: Statistics' link in `ready` (above) and a stale round form's texts (they were validated and could refuse
the form; now they are dropped). Its review found no critical or important issue and three gaps in the tests, fixed
in one round: the jurors form's submit label is asserted in `ready`, `nofiles` and `unfinished`; the round form's
line is asserted absent for a new round, one being set up and one being created; the texts' save checks the change
log's old and new values and the statistics' entry.

**The model's findings.** Today's pages had 52 findings before; they have 49. Gone: the round form's O1
(Pause/Resume shown while a job holds the round), its D1 (two "Change…" links to the jurors per file, the panel's
and the form's) and the jurors page's N3 ("Distribute to jurors" both a link and a button). None came. On the way,
task 2 added five N1 ("Distribute to jurors" opening a page named "Jurors and voting", on Rounds, Round info,
Statistics, Round files and Disqualified files) and one R1 (no link to the page once the round is given out); task
3's links removed them, and its first version's D1 on Statistics (two links to the page in `ready`) went with the
fix above.

**The final review.** One fresh review of the whole branch found no critical issue. What it found was fixed in one
wave:

- Tests of rules that are never broken: the page hides the other jurors' votes, their lists and the totals by vote
  from an admin who judges the round while it is open or held open, and shows them once it is stopped; the texts'
  POST for an unknown round answers 404.
- A silent loss: a round form posting texts for a round given out (a stale form, or the form of a round whose
  creation ended before Save) saved the rest and dropped the texts without a word. The save now says so in a
  warning when the posted texts differ from the stored ones, on the page it lands on (Round info and the review
  page show the warning too now).
- Hardening: `RoundJurorsPage.load` and `RoundJurorsPage.offered` give nothing to a viewer other than the round's
  admins and root, also when called without the controller's check.
- Tests that had lost their meaning: the round form's refusal example asserts that its name is not saved (the
  texts' assertion could no longer fail); the texts' POST clears a stored text with an empty field, leaves an open
  round open with its votes as they were, and saves in a held and in a frozen round; the page of an open round with
  a job on its key that does not hold it shows Pause/Resume's reason.
- Docs: the UI practices say that only the texts' save asks `RoundJurorsPage.offered` (Pause/Resume and Distribute
  keep their own checks); the roadmap's row and the changelog line say what part 1 gives.

**Not done in part 1.**

- No warning about unsaved text when another button of the page is pressed: the Review Focus's item 2 is not met
  in part 1 and waits for the maintainer's decision.
- A held round shows no live job status on the page, only its hold line, so Pause/Resume stays refused until the
  page is reloaded.
- The "files for each juror" line divides by the active jurors, so with a paused juror who keeps their files it can
  differ from the table above it.
- The jurors per file page (`…/quorum`) is still open to an organizer by its address, with no link to it.
- The guide's images were made again by the manual CI run (`docs-screenshots.spec.js`, 2026-12-04): six changed and
  `admin-jurors-page-share` is new. `admin-rounds-type-menu` was left: the menu is the same, and the new crop
  shows a corner of the Actions heading, which moved left with the row's fourth button.
- The rating is read only; its editing moves to the page in part 3.
- An organizer's "Change…" on Round info is gone (above).
- Round info no longer says why a juror can't be added (a legacy round with no list of jurors, for one); the page
  shows the round's state, and "Add juror…" is simply absent there.
- On a held round, "Add juror…" and "Change…" are absent from the page with no reason in their place; only
  Pause/Resume and the texts' Save go through the `RoundActions` helper. Part 2's sections can show the reasons.

**Smaller points left open.**

- Tests: the stopped round's save asserts its message loosely (`contain("saved")`); the browser test
  `organizer.spec.js` no longer checks that the pause button posts its own form; `ActionsMatrixSpec` has a comment
  line of about 200 characters; the warning of a round form whose round is given out between its binding and its
  lock (`saveEdit`'s second check) has no example.
- Code: a third copy of the `Details` constructor (the page, the review controller, the round form); `saveTexts`
  reads the messages twice and, on its error path, the facts and the phase twice; `RoundFormErrors`' `Texts` and
  `Shown.givenOut` can no longer be reached (the texts are dropped before binding), and `Texts` repeats
  `EditRound.DetailFields`; `rounds.scala.html` writes `!round.distributing` where the other places use
  `RoundEditState.givenOut`; the live model's Jurors page lists `round.next.jurors` in `also`, which N1 does not
  need; the page reuses `roundStatTable` and `round/statActions`, which call DAOs while rendering, so the "templates
  run no queries" debt grows by one page.
- Words: `round.texts.refused` says the texts are "saved with Distribute" also for a creation that failed, was
  cancelled or did not finish; the English `round.form.texts.elsewhere` ends
  "…are on Jurors and voting." where the other languages say "on the page «…»"; French "Les consignes pour les
  jurés" where the labels say "Consignes aux jurés".
- Elsewhere: `docs/performance/data/large-view-timing/scripts/scenarios.json` still has the removed table fragment
  as a scenario; a page opened before the deploy that posts Pause with `from=form` lands on the round form without
  its warning, which the form no longer shows.

---

## As built: part 2

- **The texts keep what was typed** (task 4a, the Review Focus's item 2): the texts' form of the page uses the round
  form's draft script (`round-form-draft.js`, no second script) under a key of its own (`RoundFormDraft.textsKey`,
  a UUID of the account, the contest and the round), given only where `RoundActions` offers `round-texts-save`. Typed
  text is kept in the tab's `sessionStorage`, the browser asks before the page is left for another page, the text
  comes back with the round form's notice and **Reset form**, and a save that succeeded clears it (the receipt on the
  next page). The form has `autocomplete="off"`, as the round form has.
- **The jury's changes in place** (task 5): **Add juror…** under the jurors' table, a paused juror's **Resume and
  give a fair share…** and a juror's **Reassign files…** in the table, and the jurors per file's **Change…** in its
  section are GET forms or links of the page with the choice (`?add=`, `?reassign=`, `?perFile=`, and the old pages'
  ticks). The section then shows the services' preview (unchanged), the confirm (a POST, only where `RoundActions`
  offers the change) and **Cancel** (the page without the choice). The POSTs keep their addresses, builders and checks
  and land on the page at the section; a refusal (`JuryChanged`, a busy round, a change half applied, the quorum's
  stale outcome, a form error) answers 409 or 400 with the section's preview again, or its reason where
  `RoundActions` now refuses the change, and the notice in focus. The three old GETs redirect to the page with the
  choice, for everyone their builders admit. A refused add or jurors per file shows its reason in its place, also on
  a held round.
- **The sentence after a change**: a change done at once that moved files ends "Each juror's share changed. Check the
  directions and the deadline below." (`round.jurors.shares.changed`); a queued one ends "Each juror's share may
  change. Check the directions and the deadline below." (`round.jurors.shares.will.change`, the key's name kept).
- **Statistics as a page to read** (task 6): the statistics lost **Add juror…**, the jurors per file's **Change…**
  (and an admin juror's reason in its place), **Resume and give a fair share…** and **Reassign files…**; they keep
  the jurors per file as text, each juror's Pause or Resume and the one link **Jurors and voting**. The jurors' table
  (`roundStatTable`) is one template on the two pages: the page passes `here` (its origin, for Pause/Resume's way
  back) and the jury's changes (`jurorsAdd`, `jurorsReassign`, Hidden by default), which the statistics never pass.
  The statistics' Pause/Resume follows `flow.RoundActions` as the page's does: the controller asks for the one action
  (`RoundJurorsPage.availability`; Hidden for anyone but the round's admins and root, whose facts are then not read),
  and the table shows the buttons, the reason once above it, or each juror's state. The POST keeps its own checks.
- **Guide, stories, screenshots** (task 6): `docs/user/round-jurors.md` says the jury changes on the page only, how a
  change is previewed, confirmed and cancelled, the sentence after it, a refusal, the old addresses and the typed
  text kept in the tab; `statistics.md` and `round-create.md` say the statistics only read; story A-04 is the page's
  (its browser tests go through the page, the statistics checked for none of the changes); the screenshots' spec
  checks the jurors per file's form in `admin-jurors-page-share` and no **Change…** on the organizer's statistics.

**Decided while building.**

- The texts' draft is kept when the page is left after the browser's question (`data-round-draft-keep`), unlike the
  round form's, which drops it (the maintainer, 2026-12-02): Pause/Resume and every preview leave the page and come
  back to it, and the text must survive them (task 4a).
- The add's and the reassign's previews have anchors of their own (`#round-jurors-add`, `#round-jurors-reassign`);
  a reassign confirmed or cancelled lands on the jurors' table (`#round-jurors-jurors`), since its block is gone then.
- Where `RoundActions` hides the reassign (nothing unrated, too few jurors to take the files), `?reassign=` still
  shows that juror's preview with its reason and no confirm, as the old page did.
- The confirm forms keep the Rounds page's filter; the origins went (`from`), since every change lands on the page.
- A queued change gets a reminder too. The fix wave below words it "may change": a queued change can give nothing,
  or be refused when it runs.
- A refused confirm's notice has `tabindex="-1" autofocus`: the browser takes it into view and focus with no script.
- The statistics' table tells the pages apart by parameters, not by a copy: `here` and the jury's changes, which
  default to Hidden. The statistics' `quorumChange` (the controller's read of `RoundQuorumController.mayPreview`
  for that page) went with **Change…**.
- `RoundJurorsPage.availability` is the statistics' one call into `RoundActions`; `offered` (the texts' save) is
  now `availability == Offered`.
- No message key was added, changed or removed in task 6: the keys the statistics' links used are the page's too.

**The model's findings.** After part 1: 49. Task 5 removed the add, reassign and jurors per file pages (10 rows) and
their F1, O1 and R1 (among them the add page that worked for a round in review with no link to it), and brought one
D1 and three N1 on Statistics (its links of the jury's changes then opened "Jurors and voting"): 50. Task 6 took those
links off (D1 and three N1 gone) and made Statistics' Pause/Resume follow `RoundActions` (its O1, Pause/Resume shown
while a job holds the round, gone): 45. None came. Compare, part 2 as a whole: controls 128 → 122, links 91 → 83
(task 6's step alone: 126 → 122, 87 → 83).

**Decided in the fix wave after the whole-branch review** (2026-12-05):

- A change's success message, and the texts' Save's, is shown in the section its redirect lands on, not at the top
  of the page: the redirect's flash names the section (`RoundJurorsPage.SuccessAt`, beside `success`); a success
  with no section (Pause/Resume's, an add to a round held in review) stays at the top. The message keeps
  `role="status"` and the id `flash-success`.
- Where the draft is kept (`data-round-draft-keep`, its value the element `round-jurors`), the browser doesn't ask
  when one of the page's own forms is sent (the previews, the confirms, Pause/Resume) or a link to the page's own
  address is followed (**Reassign files…**, **Resume and give a fair share…**, **Cancel**): the text is kept and comes
  back, so "changes may not be saved" would be untrue, and a confirm's button, disabled by `submit-once.js` before
  the question, no longer stays dead after "Stay". It still asks for a link to another page, a reload, Back, closing
  the tab and the sign-out form. The draft is stored again before the question is skipped, and the question is kept
  if that fails (after a sign-out answered with "Stay", or in a tab whose storage refuses it). The round form is
  unchanged. This replaces task 4a's question before Pause/Resume.
- The old `GET …/quorum` redirects everyone its builder admits, also an admin who judges the open round: the page
  shows them `round.own.votes.changes` and no preview. `POST …/quorum` keeps its 404 and its logged denial.
- The reminder after a queued change says "may change": a queued resume can give nothing, and a queued job can be
  refused when it runs. The three queued messages say that a line above the jurors shows the job while it runs (the
  page has no job column).
- Signing out in a tab forgets the tab's round drafts (`sign-out-drafts.js`, loaded by the layout with the sign-out
  addresses: a form posting to one of them removes every `wlxjury:round-draft:*` key of the tab).
- The two refusals that sent the admin to the statistics (`job.error.rebalance.stopped.juror`,
  `job.error.rebalance.reassign.alone`) and the one that placed Pause there (`job.error.rebalance.reassign.nothing`)
  name the jurors' table of Jurors and voting; a busy confirm's refusal is said once in its section (the notice, not
  also the locked reason); `RoundJurorsPage.load` keeps a reassign only of a juror of the round.

**Not done in part 2.**

- The browser tests and the guide's screenshots run on CI only; the guide's images made again by its manual run.
  `admin-jurors-page-share` changes (the section's list and button); no shot shows the add's or the reassign's
  preview.
- The rest of part 1's "Not done" stands, except the unsaved text (task 4a), the held round's reasons (now in place
  of **Add juror…** and **Change…**) and the jurors per file page open to an organizer (its address now leads to the
  page, which refuses them).

**Open points for the maintainer.**

- The texts' draft is kept after the browser's "Leave" question, unlike the round form's (the round form's decision
  of 2026-12-02): to confirm. Text typed and left on purpose comes back when the page is opened again in the tab,
  with the notice and **Reset form**.
- The wording after a queued change ("Each juror's share may change. Check the directions and the deadline below.")
  is the coordinator's, after the review, not the maintainer's.
- An organizer's view of a jurors per file change is gone (the plan's question 1, taken as recommended): an
  organizer sees the number on the statistics, as text; the figures of a change are on the page, which is the
  round's admins'.
- Every plain view of the page reads the jury (the add's select) and a full jurors-per-file preview (to size the
  number's select) where those changes are offered: a cost on each open of the page of a large round.
- `RoundReviewController` holds the page's shared renderer (`jurorsPage`, `jurorsView`, used by the GET and by the
  three POSTs' refusals) and has grown (784 lines); a controller of the page's own is a candidate for step 3.
- The statistics read about twenty queries more for an admin (`RoundActionFacts.read`, for Pause/Resume); an
  organizer's view reads none of them.
- The statistics' table still calls DAOs while rendering (part 1's "templates run no queries" debt), now on both
  pages.

---

## As built: part 3

- **The rule** (task 7): `flow.RoundActions`' action `round-rating-save`, with the facts `votesCast` and
  `takenByLaterRound`, and one statement in the application, `RoundService.ratingChangeRefusal`, held equal by
  `RoundActionsParitySpec`. A cast vote is a rate other than 0 in `vote` or `vote_aside`, or, in a round with
  criteria, a criterion's mark above 0 on a vote of rate 0 (`VoteJdbc.castIn`); the rows of rate 0 a distribution
  adds, and a mark cleared to 0, are not votes. Offered to those who administer in `nofiles`, `unfinished` and `ready`
  (the jurors form) and in `open` and `stopped`; refused, in this order, for one who judges the open round
  (`round.rates.locked.own.votes`), a cast vote (`.voted`), a later round taking its files (`.taken`), then a job of
  the round (`.job`, also while held or being given out), a change half applied (`.half.applied`) and frozen
  (`.frozen`); hidden before its files are found. Every place that read "the round has votes" for the rating reads
  the rule now: the round form, Round info, the jurors form and its Distribute (`distributeReviewed`); the jury's
  changes, the re-apply and the criteria's own lock keep `hasVotes`.
- **The Rating section's Save** (task 8): the section of a round given out is a form with its own Save
  (`POST /admin/rounds/{id}/jurors/rating`, `RoundReviewController.saveRating`: the round's contest checked without
  switching the session, `Secured.administersRound`, 404 for an unknown round). The vote type and the highest rate
  are open where `RoundActions` offers `round-rating-save`; the file score, the worst mark and the criteria (a rated
  round's only) by the round form's locks; the vote type held at Rating for a round with criteria while criteria are
  turned off (`round.vote.type.locked.criteria`) or once they are started (`round.vote.type.locked.started`). The
  Save is shown, and its POST acts, where `round-rating-save` is offered or, for a rated round, `round-form-save`
  (`RoundJurorsPage.ratingSaveShown`). `RoundService.saveRating` is one transaction under the round's `FOR UPDATE`
  (with the rounds that take its files when the score rule changes), the rule read again under the lock, logged in
  the round's change log on the path `rating` (`changed.rates`, from and to). The form names what its page showed
  (`ratingSignature`, `RoundService.ratingSectionSignature`: the vote type and highest rate, the file score rule, the
  worst mark and the criteria, as the jurors form's Distribute names them), compared under that lock: another value
  now (a save from another tab or by another admin since) is refused with `round.rating.stale` and the
  section as the round is now, so a stale section reverts nothing. Its other refusals (a duplicate criterion, a worst
  mark with criteria, a score rule half applied) show the section with what was posted. The success message names the round
  and, when the vote type or the highest rate changed, says that jurors who haven't voted will see a notice and that
  a page left open asks them to reload (`round.rating.saved`, `round.rating.saved.reload`).
- **The round form of a round given out** has no rating fields: one line links the section
  (`round.form.rating.elsewhere`). A rating posted to it (a stale or crafted form) is replaced by the stored one before
  binding (`RoundController.withoutGivenOutRating`), with a warning when it differed (`round.rating.not.changed`);
  its save writes the score rule and the worst mark as read under its lock, so it never writes back what the section
  saved meanwhile. Round info's Rating Edit opens the section; under the type, `round.rates.elsewhere` says the
  vote type and the highest rate change there until the first vote is cast (a pointer, without the lock icon).
- **The guard and the notice** (task 8b, the Review Focus's item 6): each vote request names the rating its page
  showed (the round's rates id: a query parameter of the gallery's tile votes, a hidden field of the large view's
  vote form), compared in `Round.voteGate`'s statement under the round's shared lock (it now also reads `rates` and
  `contest_id`); another rating refuses the vote before any `vote` row is read, storing nothing (`VoteGate.RatingChanged`):
  the gallery answers 409 `round_rating_changed` and shows `vote.error.rating.changed` in its alert, the large view
  shows the same file again with `vote.rating.changed`, which names the rating now (`vote.rating.changed.comments`
  for a round made comments only, which takes no votes). A request that names no rating (a page opened before the
  release) reads the round's latest rating change under the gate (`RoundRatingChanges.latest`) and is refused if
  there is one: the gallery then answers 400 `invalid_rate`, since that page runs the older `vote-errors.js`, which
  reads every 409 but `round_paused` as "closed" and explains `invalid_rate` as "Reload the page and vote again". A juror of the round viewing their own files with no
  cast vote in it sees the notice `round.rating.changed.notice` (the day in UTC, the rating now as the round has it and
  before as the change's entry says, never who)
  on the round's gallery, by rate, comments report and file list, until their first vote; never on the large view,
  the CSVs or an organizer's or admin's view of a juror's files.
- **Guide, stories, screenshots, changelog** (task 9): `docs/user/round-jurors.md` has a section of its own for the
  vote type and the highest rate (the help topic `rating-type`'s id, `a-rating-type`, moved there from the jurors
  form's list: it says what they are, until when they change, the section, its refusals, the Save and its message,
  what jurors see); the jurors' pages say what a juror sees (`juror-rounds.md` `j-rating-changed`, the gallery, the
  large view, the common problems); `round-create.md`, `rounds.md`, `scoring.md`, `statistics.md` and
  `round-files-running.md` lost the sentences of the old rule and of the round form's rating; stories A-41 and J-40
  link their sections. The screenshots' spec makes the section (`admin-jurors-page-rating`) and the notice
  (`juror-gallery-rating-changed`) from a new docs state, F9 (`UiShotsServer`: a yes/no round given out to the juror,
  made a 1-5 rating by `RoundService.saveRating` before any vote), and takes the score rule's warning and the worst
  mark's option from the section, since the round form of a round given out no longer has them.

**Decided while building.**

- One who judges the open round is answered first, so that "a vote was cast" never tells them whether others voted;
  the lasting reasons (a vote, a later round) come before the passing ones (a job, half applied, frozen), as the
  rating lock plan's order of 2026-12-01 did.
- Criteria turned off is not a refusal of the action (the brief listed it): the vote type alone stays Rating, the
  highest rate follows the rule.
- The cast vote is its own query (`VoteJdbc.castIn`), not the criteria's `RoundCriterion.hasVote`, which counts a
  mark cleared to 0.
- At a round's first Distribute, a round still in review whose only vote rows are of rate 0 (a distribution that did
  not finish) can change its criteria too, not only its rating: the jurors form shows them together, and left on
  `hasVotes` it would have shown criteria its save refused (task 7's judgement call, accepted by the coordinator).
- The pause is one transaction under the round's `FOR UPDATE` (db practices §7.1, §7.2), not the freeze of the
  decision of 2026-12-03: no job, no held phase, no state left half way; a vote in progress commits first and the
  change then sees it; a vote that comes during the change waits at the gate (at most 3 s, then "reload shortly")
  and is checked against the new rating by the guard.
- No new action for the section's other fields: the round form's `round-form-save` answers them, as it did when the
  round form saved them. The model has two rows for the one button.
- The section shows the file score, the worst mark and the criteria for a rated round only, as the read-only rows
  did: a yes/no round made rated gets its stored score rule, and its worst mark or criteria take a second save.
- The notice is on the galleries only (the coordinator's option C): the large view is the voting loop and has no
  per-juror counts, so a notice there would cost a read on every view; its refusal names the rating instead. Each
  gallery decides from the juror's counts per rate it reads anyway, and reads the cast votes and the log only when
  they show none.
- The change is found behind one function, `RoundRatingChanges.latest(roundId, contestId)`, its body a bounded read
  (the contest's `RecentEntries`, 200, newest entries); a column on the round would change only its body. The gate
  passes the contest's id it already reads, so a vote that names no rating makes one plain read more, not two.
- The gallery's refusal stays in its alert, as its other refusals are shown (the amendments over the brief's "beside
  the file"); its text is static and does not name the new rating, which the reloaded gallery's notice says.
- Every simulation and `GatlingSmokeSpec` name the rating (`GatlingTestFixture.ratesOf`), so the load tests measure
  today's pages, not the path of a page from before the release.
- `round.rates.locked.distributed` and `round.rates.locked.given`, two of #286's per-state texts, are removed: the
  cast-vote reason replaces both. `round.rates.locked.setup` stays for the application only (the module hides those
  phases).
- The guide's anchor `a-rating-type` moved from the jurors form's bullet to the new section, which every help link
  of the topic (the vote type field on the jurors form and in the section, the section's heading, the rounds list's
  column, Round info's row) now opens; no help link changed.

**Decided in the final review's fix wave** (2026-12-05).

- A vote that names no rating, refused for a rating change, is answered 400 `invalid_rate` by the gallery, not 409
  `round_rating_changed`: only a page from before the release sends one, and its script shows every 409 but
  `round_paused` as "This round is closed for voting", while it explains `invalid_rate` with "Reload the page and
  vote again" (`GalleryController.selectWS`, beside the gate's answer). A vote that names its rating keeps 409.
- The Rating section's Save names what its page showed and is refused when that changed (above), the jurors form's
  signature reused, not a second scheme. No other form writes these fields of a round given out: the round form drops
  all four as posted and keeps the stored ones (`RoundController.withoutGivenOutRating`), writing the score rule and
  the worst mark as read under its lock; the jurors form's Distribute, which writes them before, is refused once the
  round is no longer in review and has the same signature; the REST API writes no round.
- **A rollback after a rating change:** no schema changed, and the older build ignores the votes' `rates` value and
  the change log's unknown path `rating`. A rating changed before the rollback stays; the guard and the notice go.

**The model's findings.** After part 2: 45. Task 7 first came with three O1 on the round form's Save of a read-only
rating, then, its rows corrected, with one O2 (the rating's action done in open and stopped with no button: the
round form's Re-apply row); task 8 gave it the section's Save (O2 gone) and removed the section's Edit to the round
form, which brought `B2 jurors: opened from "Edit round N" ("Change…"), it has no link back there`: 46. Today's pages:
controls 122 → 126, buttons 21 → 25, actions 16 → 17, links 83, links that carry the way back 32 → 30, the busiest
page Jurors and voting 17 → 18. Design D: 0 findings; controls 50 → 51, buttons 21 → 22, actions 16 → 17, its busiest
page 12 → 13.

**The measurement** (task 8b; `gatling.simulations.VotingSimulation`, performance §1.4, one sbt session per run,
`coverage` off; 20 users, a 10 s ramp, 60 s at a constant rate; 2100 votes a run, all answered 200; the base
`a7d768d0`, the head `ecadb4f4`, then `1ccd1a0b` after the review's fix). "cast vote", in ms:

| Run | Commit | mean | p50 | p75 | p95 | p99 | max |
|---|---|---|---|---|---|---|---|
| B1 | base | 21 | 16 | 29 | 40 | 51 | 158 |
| B2 | base | 21 | 16 | 28 | 40 | 50 | 168 |
| B3 | base | 20 | 16 | 28 | 40 | 47 | 151 |
| H1 | head, votes naming their rating | 15 | 12 | 23 | 29 | 35 | 159 |
| H2 | head, votes naming their rating | 20 | 16 | 27 | 40 | 47 | 167 |
| H0 | `ecadb4f4`, votes naming none | 25 | 20 | 33 | 51 | 57 | 173 |
| H0′ | `1ccd1a0b`, votes naming none | 23 | 17 | 31 | 44 | 53 | 171 |
| H0″ | `1ccd1a0b`, votes naming none | 22 | 17 | 29 | 44 | 51 | 137 |

The evidence is the statements: a vote from today's pages runs the same statements with the guard as without it (13
or 14: the gate returns one more column of the row it already locks, and the comparison is in Scala). The timings
cannot add to that: two or three runs cannot resolve a difference of a few milliseconds, as H1 shows, 5 to 6 ms faster
than every base run and noise. A vote that names no rating, only from a page opened before the release, ran two reads
more under the gate at first (H0); after the fix it runs one, the bounded log read (14 or 15 statements); its runs
were 1 to 2 ms slower at the mean and 4 at p95 under the simulation's load, a difference of the same size as that
noise.

**Not done in part 3.**

- The browser tests (`rating.spec.js`, A-41 and J-40) and the screenshots run on CI only. The images
  `admin-jurors-page-rating` and `juror-gallery-rating-changed` are new, made by the screenshots' CI run and committed
  from it (`613bb5a9`). `admin-round-info-rating` (the
  cast-vote reason under the rating type) and `admin-score-rule-warning` (now from the section) change;
  `juror-round-menu` and `admin-rounds-type-menu` may change, since F9 adds a round to the juror's menu and to the
  Type menu's counts.
- The other simulations were changed to name the rating but not run; only `GatlingSmokeSpec` ran.
- The rest of part 2's "Not done" stands.

**Open points for the maintainer.**

- **How the tool knows a round's rating was changed.** Today a bounded read of the contest's 200 newest change-log
  entries (`RoundRatingChanges.latest`). A change older than that is not found: a page opened before the release
  then has its vote stored as a rate of the new scale, and a juror who has not voted gets no notice. On a busy
  contest 200 entries can pass within a day. A column on the round (the time of its latest rating change) would make
  it exact and remove the one extra read of a vote that names no rating; only `latest`'s body would change. Asked of
  the maintainer on 2026-12-05, not answered when this was written.
- **Whether a vote that names no rating is always refused with "reload".** Today such a vote (only from a page
  opened before the release) is stored unless a change of the round's rating is found (the read above). The
  reviewer's alternative: refuse every one with the gallery's "reload" answer (400 `invalid_rate`). Simpler and exact,
  no read of the log on the vote path, and one reload message for each tab left open across the deploy; it reverses
  "stored as today unless a change is found". Asked of the maintainer on 2026-12-05 with the column question.
- **A Rating section left open across the deploy posts no signature** and is not checked, as Distribute treats a form
  without one: it can still put back a change made since it was opened, once, until it is reloaded.
- **The "pause" is one transaction under the round's lock,** not the freeze of the decision of 2026-12-03. No vote is
  stored while the change holds the round, and a vote that waited for it is refused by the guard (its page shows the
  old rating). A vote is answered "reload shortly" only when the change outlasts the gate's 3 s; otherwise it waits a
  few milliseconds. A freeze with "reload shortly" for every vote during the change would need a job (a held phase,
  other actions refused meanwhile, Retry or Cancel on failure).
- **The jurors' notice is not on the large view:** it would cost a read in the voting loop. A juror on a large view
  of the old rating learns of the change at their first vote there, whose refusal names the rating now.
- **"Jurors and voting" has no link back to the round form of a round given out** (the model's new B2): the section's
  Edit to the round form went with task 8. A link "Edit round N" on the page would remove it; a UI decision.
- **A round in review with rows of rate 0 only can change its criteria at Distribute** (above): to confirm.
- **`DesignD`'s row for the Rating section's Save before the round is given out** (`nofiles`, `unfinished`,
  `ready`) is the builders' reading of the design (§1: one way of editing, a section's fields open where the round's
  state allows); as built, a round in review keeps the jurors form's Distribute, which saves the rating.
- **The measurement** above: today's pages vote with the same statements as before the guard; the path of a page
  from before the release costs one bounded read, until the open pages of the deploy are gone or a column replaces
  the read.
- An open round with criteria can't become yes/no: the vote type is held at Rating with its reason, since its
  criteria can't be dropped while it runs; a stopped one with no vote can.
- The notice's date is the change's day in UTC, as the round's deadline is shown.
- Code left as it is: the rounds that take the files are chosen from a read made before the transaction (as the
  round form's save does); `saveRating`'s checks could move from the controller into `RoundJurorsPage`; a juror
  stopped on the round after the controller's checks, whose round's rating also changed, is told "rating changed"
  first and "closed" after the reload.

---

## What this plan leaves to later steps

- The round's tabs and header (step 3): until then the page is reached by its links, and the step bar of a round
  being set up stays as it is with the new name.
- Loading a section without reloading the page.
- Who may open which tab, an organizer's view of this page included (step 3).
- `RoundOrigin`'s clean-up (step 6).
- The criteria's and the worst mark's rules.
