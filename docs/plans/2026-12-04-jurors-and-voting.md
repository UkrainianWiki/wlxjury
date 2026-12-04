# "Jurors and voting" (design D, step 2): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** being built, part 1 first (2026-12-04). The maintainer saw the plan and its four questions with their
recommendations and said to continue; none was changed, so the plan is built as written, and "Questions for the
maintainer" stays open for a later change of mind.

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
6. **A vote from a page that shows the old rating** (CodeRabbit on #324). A juror opened a yes/no page; the round
   became rated before any vote; the juror then votes on the page still open. The vote's request carries only a
   number (`…/select/{n}`), so today "yes" would be stored as rate 1 of the new scale. Expected: the vote is
   refused, nothing is stored, and the juror is told to reload the page. Test in part 3.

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
- [ ] **A vote posted from a page of the old rating is refused** (Review Focus 6). The pause refuses votes only
  while the change runs; afterwards a page opened before it still posts. The stored value must never depend on
  what an old page meant by its number: the vote's request names the rating its page showed (the vote type and
  the highest rate), the server compares it with the round's, and a difference is refused with a message key that
  tells the juror to reload (four files), storing nothing. A request that names no rating (a page opened before
  this release) is refused the same way once the round's rating has been changed after it was given out. The
  gallery's and the large view's vote requests both; the criteria's marks too. **The comparison and the store are
  not separable by a change's commit:** the round's rating is read for the comparison in the vote's own
  transaction, after the vote gate's shared lock on the round's row (`Round.voteGate`,
  `app/db/scalikejdbc/Round.scala`), which the change's `FOR UPDATE` waits for; never before the gate or in an
  earlier transaction. Specs: each vote endpoint, a page of the old vote type and one of the old highest rate; a
  vote that reads the round before the change and would store after it (it waits for the gate, then is refused);
  a browser test of a page left open across a change.
- [ ] Then the save and the section. `testOnly security.*`.

### Task 9: guide, texts, changelog

- [ ] `docs/user/round-jurors.md` (`a-rating-type`), `round-create.md`, `rounds.md`: "until a juror votes"; the
  locked texts of #286 that this rule replaces; the rating lock plan's status; a changelog fragment; the roadmap.
  One fresh review of the branch, then its fixes.

---

## What this plan leaves to later steps

- The round's tabs and header (step 3): until then the page is reached by its links, and the step bar of a round
  being set up stays as it is with the new name.
- Loading a section without reloading the page.
- Who may open which tab, an organizer's view of this page included (step 3).
- `RoundOrigin`'s clean-up (step 6).
- The criteria's and the worst mark's rules.
