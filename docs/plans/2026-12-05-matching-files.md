# "Matching files" as one page (design D, step 4): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** decided (the maintainer, 2026-12-05: "go with recommended", on all eight questions below). Parts 1 and 2
are merged (#344, #345), part 3 is in review (#346) and completes the step. The tasks are written for the recommendations.

**Goal:** One page holds a round's files: "Matching files", at `/admin/rounds/{id}/files`, with four tabs inside
it: the files in the round, those deleted on Commons, the disqualified files with why and the conflicts of
interest (today the page "Disqualified files"), and a file list's lines (today a page of its own). The Rounds
page's filter is carried through the page, and the old addresses redirect.

**Architecture:** The review page's controller and template become the page; its own parameter moves from
`status` to `tab`, which frees `status` for the Rounds filter, so every link of the page can carry the whole
filter. The Disqualified tab renders what `RoundConflicts.review` gives today and its two actions follow
`flow.RoundActions` (shown where they would be done, their reason otherwise); the lines tab renders what
`RoundSourceSnapshot` gives for one version of the round's list. The POSTs keep their routes and services and
land on the tab they were pressed on. The header's Start and Stop serve the page; Disqualified files' own Stop
goes. The live model (`flow.models.AsBuilt`) changes in the same PR as each template.

**Tech Stack:** Play 3 and Twirl, ScalikeJDBC, the `flow` module; specs2 with the test database, the browser
tests (Playwright). No new library, no migration.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §1 (the table's row "Matching files"), §3,
§6 (step 4), §7, §8 and §9 (items 3, 5 and 13); [step 3's plan](2026-12-05-round-menu-and-header.md), "What this
step leaves to later steps" and the open points of "As built: part 1" and "As built: part 2" that name step 4;
`flow/src/main/scala/flow/models/DesignD.scala` (the page `Files`).

## Questions for the maintainer

**Decided, 2026-12-05:** the maintainer took the recommendation of each of the eight. Task 1 was built ahead of
the answer to show question 7's cost: three findings more on today's pages (an admin has no link back to Round
info from Disqualified files, Matching files and Statistics), none in design D.

Each has a recommendation, and the tasks below assume it.

1. **The page's own parameter.** Today the page reads `status=in|deleted|dq`, which is also the Rounds filter's
   word (`status=active`), so the filter's Status cannot travel through the page. Recommended: the page's tabs
   are `tab=in|deleted|dq|lines`, and `status`, `type`, `track`, `order` and `group` are the Rounds filter's on
   this page as everywhere. (Tasks 2 and 3.)
2. **Old addresses.** Recommended: each answers a redirect (303) to its place on the page and stays so:
   `…/review` (with its `status`, page, region and country) → `…/files`; `…/conflicts` → `…/files?tab=dq`;
   `/admin/rounds/source/{id}` → `…/files?tab=lines&version={id}`. An anchor in an old link (`#coi`) keeps
   working: the tab has the same ids. (Tasks 2, 4 and 6.)
3. **Disqualify and Requalify only where they would be done.** Today both buttons show in every state and are
   refused when the round is open, held, frozen or being set up (eight findings of the flow model). Recommended:
   as on "Jurors and voting": the button where `RoundActions` offers it (a stopped round), its reason in its
   place otherwise. (Task 4.)
   *Note, 2026-12-08:* since part 3 of [Disqualify and Requalify on an open round](2026-12-06-disqualify-open-round.md)
   `RoundActions` offers both in an open round too (refused to an admin who judges it). "Offered means allowed" stays.
4. **Stopping the round from the Disqualified tab.** The page's own "Stop the round" with its question goes;
   the header's Stop serves, as on every tab, and lands back on the Disqualified tab. Recommended: no question on
   the header's Stop there either (it asks none anywhere else); the tab's note says "Stop the round to disqualify
   or requalify". The alternative keeps the question on that tab only. (Task 4.)
5. **What the Disqualified tab shows.** Today the review page's Disqualified tab is a gallery of the disqualified
   files with a link "Why they were disqualified…", and the other page has the tables. Recommended: the tab is
   the tables (the conflicts of interest in the round, the disqualified files with the reason and "now", the
   history), each file's name a link to its large view; no second gallery. (Task 4.)
6. **A list's lines.** A round keeps several versions of its list (the three last applied, a preview's proposed
   one, the last read of a Commons category). Recommended: the tab shows the current version; another version
   by `version={id}` (the address the old page's redirect and the preview's links use), with "Back to the
   preview" where it is a preview's. The tab is there only for a round whose source is a file list or a Commons
   category (and while a version named in the address is shown: a proposed or older list opens for any
   round it belongs to; added in review, 2026-12-05). The design's "a tab of the preview" for a proposed list is left: the preview links the tab. (Task 6.)
7. **The model's rule for "a link back".** The rule B2 accepts a return link that only some of the incoming
   viewers have (found in step 3: an admin has no way back from Disqualified files to Round info, and the rule
   was satisfied by the organizer's). Recommended: the rule asks for a return for every incoming viewer and
   phase; it is this step's first task, with the findings it adds in today's pages and in design D listed before
   any page changes. (Task 1.)
8. **Three PRs.** Recommended: part 1, the address, the tabs' parameter and the filter through the page; part 2,
   the Disqualified tab; part 3, the lines tab, the source line's link for every source, root's repair button,
   and the removal of what is left of the two pages. Each releasable alone.

## Global Constraints

- **Three PRs,** each with its guide text, help links, messages in all four `conf/messages.*` files, screenshots
  and changelog fragment (design D's plan §7).
- **Authorization:** no permission changes. The page and each tab are GETs and may switch the session's contest;
  a POST never does (`Secured.inContest`). Who opens the page today opens it after (admins, root, organizers:
  `RoundReviewController.ViewRoles`, derived roles); Disqualify, Requalify and the header's buttons stay with
  those who administer; a proposed version's lines keep their extra check (`GalleryService.othersVotesVisible`:
  until 2026-12-08; since then they follow the page's own access, "As built: part 3", the proposed list for all staff).
  A juror, another contest's admin, an inactive membership and a signed-out request are refused as today, each
  with a test, for the page, each tab, each redirecting old address and each POST.
- **Own votes:** nothing on the page shows a vote; the conflict-of-interest reason among a list's reasons shows
  only where `canViewRoundConflicts`, as today.
- **CSRF and errors:** every button is a POST with the token; a refusal is a message key shown on the tab it was
  pressed on; a missing round, an unknown `tab`, a version of another round or contest: a 404, never a `.get`.
- **Retired addresses are marked for removal together** (the maintainer, 2026-12-05): every redirect of a
  retired round page is an action of one controller, `controllers.RetiredRoundPages`, routed in one block of
  `conf/routes` under a header one search finds, each line with the release that retired it; a spec
  (`RetiredRoundPagesSpec`) holds the block and the class to each other and checks that each redirects to a page
  that opens and that nothing links a retired address; a use of one is logged by its fixed name, so that usage
  can be read before the set is deleted. The three redirects of step 2 (`…/add-juror`, `…/reassign-juror`,
  `…/quorum`) move there in part 1; parts 2 and 3 and step 5 add theirs. When the set is deleted is the
  maintainer's to say.
- **"Offered means allowed":** Disqualify and Requalify are shown exactly where `RoundActions` says `Offered`;
  the rules O1 and O2 hold for the page's rows with no finding.
- **The model first:** each PR changes `flow.models.AsBuilt`, writes the reports and expected files again and
  reads their diff. The findings' count before this step is 58: each PR says which went and which came.
- **Nothing else a page does changes:** the lists, counts, CSV downloads, the large view, the comments on a
  file, the next-step box, the notices: as today, at the new address.
- **Each tab reads its own data only** (the Disqualified tables and a list's lines are not read for the files'
  tabs), and the page builds the header from the reading it already has; each task gives the statements a GET of
  its tab runs, before and after.
- **Front end:** the Modern Web Guidance skill before each template, script or stylesheet change, inside the
  browser floor; the UI review checklist; a wrapping rule only on the element that holds the long text, never on
  a flex row or a table cell beside short ones; the guide's screenshots looked at before they are committed.
- **Run sbt only through** `scripts/agent-check.py --lock`; start with the affected specs.
- **No personal data and no local paths** in any file; commits with the message from a file.

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **Old addresses with everything they can carry.** `…/review?status=dq&page=3&region=…&country=…`,
   `…/review/file/{pageId}?status=deleted` (`…/review/regions`, the page's own script's address, is not
   redirected), `…/conflicts?from=info&status=active#coi`,
   `/admin/rounds/source/{id}?show=ineligible&page=2` for a current, an older and a proposed version, and each
   for an account that may not see it. Expected: one redirect to the same content, the filter kept, a refusal
   exactly where the old page refused (the lines page answered a 404, never a 403). Tests in tasks 2, 4 and 6.
2. **`status` now means the Rounds filter on this page.** A bookmark `…/files?status=dq` (a mistaken mix of old
   and new) must not be a 404 nor read as a tab: unknown filter values fall to the default, the tab is `in`.
   Test in task 2.
3. **A POST from the Disqualified tab that is refused or out of date** (the round was started meanwhile; a file
   is no longer a conflict; more than the limit ticked). Expected: the tab again with the reason, nothing changed,
   the ticked boxes not silently applied; the filter and the tab kept. Test in task 4.
4. **The header's Stop pressed on a tab** lands on that tab, not on the page's first one, with the filter; a
   crafted `tab` in the POST is one of the four words or ignored. Test in task 4.
5. **A list still being looked up, or a Commons category not read yet.** Expected: the lines tab shows the state
   the old page showed; the In-the-round tab is not blocked by it. Test in task 6.
6. **A long list and a long history:** the lines tab pages as today (its page is clamped), the history is cut at
   500 with its note, the disqualify form's limit of 2,000 holds. Tests in tasks 4 and 6.

---

## Part 1: the address, the tabs' parameter, the filter through the page (PR 1)

Branch `feature/matching-files-page`.

### Task 1: the rule B2 asks for a return for every incoming viewer and phase

**Files:**
- Modify: `flow/src/main/scala/flow/Rules.scala`, `flow/src/test/scala/flow/RulesSpec.scala`, the reports and
  expected files under `docs/plans/flow-model/` and `flow/src/test/resources/flow/`, `StatsSpec`/`ModelsSpec`
  counts

**Interfaces:**
- Produces: B2 as today, except that a page opened from another without a Back has a link back **for each
  viewer and phase in which the incoming link is shown**; a finding names the viewers and phases left without
  one. `overlap` is no longer the test.

- [ ] **Step 1:** `RulesSpec`: an example with the incoming link shown to Admin and Organizer and the return
  shown to Organizer only: `broken("B2")` naming Admin; one where the return covers both: no finding; the
  existing B2 examples unchanged.
- [ ] **Step 2:** run `flow/testOnly flow.RulesSpec`; the first example fails.
- [ ] **Step 3:** the rule.
- [ ] **Step 4:** render and expected for both models; `flow/test`; list in the commit message every finding the
  change adds or rewords in today's pages (58 before) and in design D (1 before). A new finding of design D is a
  question for the maintainer: stop and report it.
- [ ] **Step 5:** commit.

### Task 2: the page at `…/files`, its tabs by `tab`, the old address redirecting

**Files:**
- Modify: `conf/routes`, `app/controllers/RoundReviewController.scala` (`review`, `regions`, `file`, `Statuses`,
  `filesPageFor`), `app/controllers/GalleryController.scala` (`ContestFilesView`: `pageUrl`, `regionUrl`,
  `countryUrl`, `largeUrl`, `commentUrl`), `app/controllers/ImageDiscussionController.scala` (the comment's way
  back), `app/controllers/RoundOrigin.scala` (`url(Review, …)`), `app/controllers/RoundHeader.scala`,
  `app/views/roundReviewHead.scala.html`, `app/views/contestFiles.scala.html`, `app/views/large/contestFile.scala.html`,
  `flow/…/AsBuilt.scala`
- Test: `test/controllers/RoundFilesPageSpec.scala` (new), `RoundImagesReviewSpec`, `ReviewAfterDistributionSpec`,
  `ReviewPlacesJurorsFormSpec`, `RoundMenuParitySpec`, `RoundHeaderSpec`, `RoundOriginSpec`,
  `RoundActionsPagesSpec`, `RoundNotDistributedSpec`, `security.SeriesReachGuardSpec`

**Interfaces:**
- Produces:
  - `GET /admin/rounds/:id/files` → `RoundReviewController.files(id, tab ?= "in", page ?= 1, region ?= "all",
    country: Option[String] ?= None)`; `GET …/files/regions` and `GET …/files/file/:pageId` likewise with `tab`.
  - `RoundReviewController.Tabs: Seq[String] = Seq("in", "deleted", "dq")` in this task (`"lines"` joins in task
    6); an unknown `tab` is a 404.
  - `GET …/review`, `…/review/file/:pageId`: 303 to the new address with `status` read as the tab (only
    `in|deleted|dq`; anything else is the Rounds filter's) and every other parameter kept. `…/review/regions`
    goes without a redirect: only the page's own place menu calls it; a page left open across the deploy shows
    the menu's "could not load" line until it is reloaded, and each of its links redirects.
  - `RoundOrigin.url(Review, …)` and the header's Files tab: the new address with the **whole** filter, Status
    included.

- [ ] **Step 1:** `RoundFilesPageSpec`: the page at the new address for each tab and each kind of account (as
  `RoundImagesReviewSpec` has it for the old); the redirects of Review Focus 1 for the review page's two
  redirecting addresses (`…/review`, `…/review/file/{pageId}`; `…/review/regions` has none); Review Focus 2; an unknown `tab` is a 404; the specs listed above changed to the new address.
- [ ] **Step 2:** run them; they fail.
- [ ] **Step 3:** the routes, the controller and the links.
- [ ] **Step 4:** the model's rows (the page's address; the Stay rows of its tabs); `flow/test`; the affected
  specs; commit.

### Task 3: every link of the page carries the Rounds filter

**Files:**
- Modify: `app/controllers/GalleryController.scala` (`ContestFilesView`), `app/views/roundReviewHead.scala.html`
  (the tabs, the CSV link, `snippets/roundLinks`' use), `app/views/snippets/roundLinks.scala.html`,
  `app/views/large/contestFile.scala.html`, `app/controllers/RoundController.scala` (the redirects to the page
  after a save, a re-apply), `app/controllers/RoundReviewController.scala` (after Distribute),
  `app/views/rounds.scala.html` ("Check the files", "Matching files"), `flow/…/AsBuilt.scala`
- Test: `RoundFilesPageSpec`, `RoundsFilterSpec`, `RoundOriginSpec`, `RoundMenuParitySpec` (its example "the
  filter on every tab": Files now with Status); `browser-test/tests/rounds-filter.spec.js`, `review.spec.js`

**Interfaces:**
- Consumes: task 2's addresses; `RoundsFilter.fromRequest`, `filter.addTo`.
- Produces: `ContestFilesView` for a round's files holds the filter and adds it to every address it builds.

- [ ] **Step 1:** `RoundFilesPageSpec`: with `?status=active&type=rated&track=…&order=newest&group=…`, every
  address the page renders (its tabs, the pager's, the region and country menus' and their JSON's, each tile's
  large view and its way back, the comment form's return, the CSV, the lineage links, the header's tabs, the
  links to the page from the Rounds list) carries the same five values; the bar of rounds on the statistics
  reached from the page shows the same filter.
- [ ] **Step 2:** run; fail; then the code.
- [ ] **Step 3:** the model: the page's F1 findings and the Rounds page's two go; `flow/test`; commit.

### Task 3a: part 1's guide, stories and fragment

**Files:**
- Modify: `docs/user/round-review.md`, `rounds.md`, `whats-new-26.12.md` (if this ships in 26.12.3),
  `docs/testing/stories.md`, `docs/testing/browser-tests.md`, this file ("As built: part 1"), the design D plan
  and the roadmap (status)
- Create: `changes/unreleased/feature-matching-files-page.md`

- [ ] **Step 1:** the guide's sentences on the page's address and on the filter kept across it; nothing about
  the tabs to come.
- [ ] **Step 2:** `python3 scripts/docs-links.py`, `story-coverage.py`, `changelog-fragments.py check`; commit.

Then, for the PR: one fresh review of the branch on the most capable model; the full Scala suite once; the
browser tests on CI in three engines; the guide's screenshots from CI, looked at.

---

## Part 2: the Disqualified tab (PR 2)

Branch `feature/matching-files-disqualified`, on part 1.

### Task 4: the tab, its two actions by `RoundActions`, the header's Stop landing on a tab

**Files:**
- Create: `app/views/round/files/disqualified.scala.html` (from `app/views/round/conflicts.scala.html`)
- Modify: `app/controllers/RoundReviewController.scala` (the tab's data: `RoundConflicts.review`),
  `app/controllers/RoundConflictsController.scala` (`page` → a redirect; `disqualify`, `requalify`: the landing),
  `app/controllers/RoundController.scala` (`setRound`: the landing's tab; `returnTo=conflicts` goes),
  `app/controllers/RoundOrigin.scala` or `RoundHeader.scala` (the tab carried by the header's forms),
  `app/views/round/menu.scala.html`, `app/views/roundReviewHead.scala.html`, every link into the old page
  (`roundStat.scala.html`, `roundInfo.scala.html`, `editRound.scala.html`, `rounds.scala.html`'s flash,
  `round/sourcePreview.scala.html`), `conf/messages.*`, `flow/src/main/scala/flow/RoundActions.scala` only if
  the page shows that its rule for `coi-disqualify`/`coi-requalify` is wrong (parity decides), `flow/…/AsBuilt.scala`
- Delete: `app/views/round/conflicts.scala.html`
- Test: `test/controllers/RoundFilesDisqualifiedSpec.scala` (new, from `RoundConflictsAuthorizationSpec`, which
  goes when each of its examples has its place), `CoiAuthorizationSpec`, `RoundActionsParitySpec`,
  `RoundActionsPagesSpec`, `RoundHeaderSpec`, `RoundMenuParitySpec`, `HelpLinksPageSpec`;
  `browser-test/tests/round-menu.spec.js`, `pages.spec.js`

**Interfaces:**
- Consumes: `RoundConflicts.review(round)`, `RoundConflicts.disqualify`/`requalify` and their `gate`;
  `flow.RoundActions` (`coi-disqualify`, `coi-requalify`); part 1's page.
- Produces:
  - `…/files?tab=dq`: the three tables with the ids they have today (`#coi`, `#coi-matches`,
    `#coi-disqualified`, `#coi-history`), each file's name a link to its large view.
  - The large view reads a file from the list of the `tab` it is given, and a conflict of interest not yet
    disqualified is in the round or deleted, not in the disqualified list. So a link from the tables carries
    the list its file is in now (`tab=in`, `deleted` or `dq`, by its status in the round) and `back=dq`: one
    fixed word, read by the large view, whose "back to the list" then leads to the Disqualified tab instead of
    the list's page; its previous and next and its comment form keep the word (a comment in a round in review
    returns to the file's large view, as today, with it); any other value is ignored. Where a comment lands for
    a round given out does not change in part 2 (the open point of "As built: part 1"). A file of the
    history that is in none of the three lists any more is text.
  - `GET …/conflicts` → 303 to `…/files?tab=dq` with the filter; `from` is read no more.
  - `POST …/conflicts/disqualify` and `…/requalify`: unchanged routes and permissions; every outcome lands on
    `…/files?tab=dq` with the filter posted.
  - The header's forms on this page post `tab` (one of `RoundReviewController.Tabs`, else ignored), and
    `setRound`, `releaseFreeze` and `abandon` with origin `review` land on that tab.

- [ ] **Step 1:** `RoundFilesDisqualifiedSpec`: the tab for an admin, root and an organizer in a round of every
  phase: the tables; Disqualify and Requalify as forms exactly where `RoundActions` offers them and their reason
  where it refuses (the eight O1 findings' states); no `#coi-round-stop`; the large view opened from the tables for a conflict whose file is in
  the round, for one whose file is deleted and for a disqualified file, each leading back to the tab; a crafted
  `back`; Review Focus 1 for `…/conflicts`;
  Review Focus 3 and 4; the negative cases of the two POSTs (another contest's admin, an organizer, a juror, an
  inactive membership, signed out, a missing CSRF token, a missing round); every example of
  `RoundConflictsAuthorizationSpec` kept or replaced, none dropped.
- [ ] **Step 2:** `RoundActionsParitySpec`: the module's answer for the two actions equals `RoundConflicts.gate`
  for a round of every phase.
- [ ] **Step 3:** run; fail; then the tab, the redirects, the landings, the links into it (each to
  `…/files?tab=dq`, with `#coi` where it had it).
- [ ] **Step 4:** the keys: the tab's note in place of the alert with its own Stop ("Stop the round to disqualify
  or requalify"), four files; keys of the removed Stop and Back go with their last reader.
- [ ] **Step 5:** the model: the page `Conflicts` goes; its rows move to the page's Disqualified tab; the
  findings one by one; `flow/test`; the affected specs; `security.*`; commit.

### Task 5: part 2's docs

**Files:** `docs/user/conflicts.md` (the page is a tab: how to get there; no own Stop; the buttons only for a
stopped round; its anchors stay), `round-review.md`, `rounds.md`, `statistics.md`, `whats-new-26.12.md`,
`app/views/HelpLinks.scala` with its specs (the topics `conflicts`, `conflicts-in-round`, `disqualified-files`,
`disqualify-history`, `disqualify` on the tab), `docs/testing/stories.md`, `docs-screenshots.spec.js`
(`organizer-conflicts` from the tab), `changes/unreleased/feature-matching-files-disqualified.md`, this file
("As built: part 2").

- [ ] **Step 1:** the texts; the checks of task 3a's step 2; commit.

Then the review, the full suite, CI and the screenshots as for part 1.

---

## Part 3: the lines tab, the source line, root's repair, the clean-up (PR 3)

Branch `feature/matching-files-lines`, on part 2.

### Task 6: a list's lines as a tab

**Files:**
- Create: `app/views/round/files/lines.scala.html` (from `app/views/roundSource.scala.html`)
- Modify: `app/controllers/RoundReviewController.scala` (`Tabs` gains `"lines"`; the tab's data),
  `app/controllers/RoundSourceController.scala` (`browse` → a redirect; `report` unchanged),
  `app/views/snippets/roundSource.scala.html`, `app/views/round/sourcePreview.scala.html` (its links to a
  proposed list), `app/views/roundReviewHead.scala.html`, `flow/…/AsBuilt.scala`
- Delete: `app/views/roundSource.scala.html`
- Test: `test/controllers/RoundFilesLinesSpec.scala` (new), `RoundSourceCheckSpec`, `RoundSourceReasonsSpec`,
  `CommonsCategorySourceSpec`, `RoundListCsvSpec`, `RoundSourcePreviewSpec`, `RoundMenuParitySpec`

**Interfaces:**
- Produces: `…/files?tab=lines` with `version: Option[Long]` (none: the round's current or shown version),
  `show ?= "all"` (`RoundSourceSnapshot.Show.Values`) and `page`. Without `version`: the tab is listed only for a
  round whose current source has lines, and for another round `tab=lines` is a 404. With `version`: a version of
  this round that the viewer may see opens whatever the round's current source is (a preview's proposed list
  for a round that has none yet; a kept older list after the source changed), and the tab is listed while it is
  shown. `GET /admin/rounds/source/:id` → 303 to it, answering a 404 exactly where it did (a version of no
  round, of another contest, a proposed one the viewer may not see).

- [ ] **Step 1:** `RoundFilesLinesSpec`: the tab for the current version, an older one and a proposed one (with
  "Back to the preview", which carries the origin the preview was opened with), its four sub-tabs and their
  counts; a proposed list and a kept older list of a round whose current source has no lines (they open; the
  tab without `version` is a 404 there), the reasons, the lines' CSV, the pending state (Review Focus 5), the paging (Review Focus 6), the
  filter on every address; who may see it, as the old page; Review Focus 1 for the old address.
- [ ] **Step 2:** run; fail; then the tab and the redirect.
- [ ] **Step 3:** the model (the page `Lines` goes); `flow/test`; the affected specs; commit.

### Task 7: the source line links the page for every source; root's repair on the page

**Files:**
- Modify: `app/views/snippets/roundSource.scala.html` (every source: a link to `…/files`, to `tab=lines` where
  the source has lines, with the filter where the caller has one), its callers (`rounds.scala.html`,
  `roundReviewHead.scala.html`, `roundInfo.scala.html`, `editRound.scala.html`, `round/sourcePreview.scala.html`),
  `app/views/roundInfo.scala.html` and `RoundInfoController` (the repair section goes),
  `app/views/roundReviewHead.scala.html` and `RoundReviewController` (root's repair: the section
  `#round-files-repair`, the form with `from=review` and the filter, the latest job's state),
  `app/controllers/RoundImageCheckController.scala` (the landing), `flow/…/AsBuilt.scala`
- Test: `RoundSourceCheckSpec`, `RoundStartBlockSpec`, `RoundInfoPageSpec`, `RoundImageCheckAuthorizationSpec`,
  `RoundFilesPageSpec`

- [ ] **Step 1:** the specs: the source line is a link for each of the five kinds of source on the Rounds page,
  the page itself (where it leads to the lines tab or is text when it would lead to the page it is on) and Round
  info; the repair button on the page for root only, in every phase the action allows, landing on the page with
  its flash; gone from Round info.
- [ ] **Step 2:** run; fail; then the code; the model (the repair is modelled now: the `Unmodelled` row goes);
  commit.

### Task 8: what nothing uses any more; part 3's docs

**Files:** the templates, controllers' helpers, message keys and CSS left without a reader by this step (each
proven so by a search of the tree: templates, controllers, scripts, the flow models' label keys, specs, browser
tests, the guide, `HelpLinks`); `RoundOrigin`'s reading of `from` on the pages that are gone;
`RoundMenu.noOrigin` and `RoundHeader.Passes` cases for the two pages; `docs/user/round-files.md` (a list's lines:
`a-file-list-lines`, `a-file-list-reasons`), `round-review.md`, `rounds.md` (the header's section: the pages of a
tab are now three), `round-create.md` (`a-image-check`), `whats-new-26.12.md`, `HelpLinks` and its specs
(`file-list-lines`, `commons-category`, `image-check`), `docs/testing/stories.md`, `browser-test/tests/`
(`round-menu.spec.js`: the long name on the page's four tabs; `pages.spec.js`'s tour: the tabs in place of the
two pages), `docs-screenshots.spec.js` (`admin-round-file-list-lines` from the tab),
`docs/ui/practices.md` §3.7, `changes/unreleased/feature-matching-files-lines.md`, this file ("As built: part
3"), the design D plan and the roadmap.

- [ ] **Step 1:** the clean-up, each deletion after its search; `Test/compile`, `views.MessagesCompletenessSpec`,
  `flow/test`, the specs named for a round page, `views.*`, `security.*`; commit.
- [ ] **Step 2:** the docs and tests; the checks; commit.

Then the review, the full suite, CI and the screenshots as for part 1.

---

## What this step leaves to later steps

- The round form as the File rules tab, Round info's removal, "Edit source and filters…" as a section, the
  upload dates and the conflicts-of-interest setting of a round given out (step 5; design D's plan §9, 12).
- The preview's own tabs for a proposed list (question 6): the preview links the lines tab.
- The Rounds page's row (step 6).
- Stories as paths in the model (design D's plan §9, 9), as in steps 2 and 3.

---

## As built: part 1

Built on `feature/matching-files-page` (2026-12-05), from master `cb7b98d7` (step 3 complete, #340 and #342):
task 1 (`12486b7e`), tasks 2 and 3 (`e1a5864a`, `c71b92a1`), task 3a (the guide, the stories, the browser
tests' doc, the fragment) and two fix rounds after the reviews; PR #344. Where the build differs from the tasks above, this section holds.

**What was built:**

- **Task 1, the rule B2:** every link of a page into another is judged together. For each viewer and phase the
  model walks in which one of them is shown, and where the page it opens is open, that page needs a link back. A
  finding names the viewers left without one, and the phases only where some are. `overlap` is gone. Five
  `RulesSpec` examples.
- **Task 2, the address:** the page is `GET /admin/rounds/:id/files` (`RoundReviewController.files`), with
  `…/files/regions` and `…/files/file/:pageId`. Its tabs of files are `tab=in|deleted|dq`
  (`RoundReviewController.Tabs`, renamed from `Statuses`); an unknown `tab`, and `tab=lines` for now, is a 404.
  `RoundOrigin.url(Review, …)`, the header's Files tab, the gallery's redirect for a round not distributed
  (`filesPageFor`), the save's and re-apply's landing, a distribute still running, the large view and the
  comment's way back all use the new address.
- **Task 3, the filter through the page:** `ContestFilesView` for a round's files holds the Rounds filter
  (`status`, `type`, `track`, `order`, `group`) and adds it to every address it builds: the tabs of files, the
  pager, the region and country menus and their JSON, each tile's large view (and in it the way back, previous
  and next, the strip, the keyboard navigation, the comment form), the round's CSV, the lineage links. Through
  `r.filter`, now whole (`withStatus(All)` is gone), the header's tabs and buttons, the next-step box, "Edit
  source and filters…", the latest change's links and the links to Disqualified files carry it too, and so do
  the Rounds page's "Check the files" and "Matching files" and the page's redirect after a distribute. The
  contest's own files page (same template, `filter = Default`) carries none, as before.

**What was decided while building:**

- **Task 1 was built before the maintainer answered question 7** (the coordinator's ruling): one rule and its
  examples, showing what the question costs; the commit would have been dropped on a no. The answer was yes.
- **Retired addresses are marked for removal together** (the maintainer asked; the coordinator's ruling, now in
  Global Constraints): `controllers.RetiredRoundPages`, one block of `conf/routes`, a spec, a log line. Step 2's
  three redirects moved there in task 2's commit.
- **`…/review?status=<unknown>` is a 303 now, not a 404:** a `status` that is not a tab is the filter's and parses
  to the default. `…/files?tab=<unknown>` is the 404.
- **`…/review/regions` goes without a redirect** (only the page's own script called it): a 404.
- **The redirect checks as the page does, then redirects:** the builder `rolePermission(ViewRoles, derived =
  true)`, the round in its contest and `mayOpen`; a refused account gets the page's refusal, not a 303. The
  action itself switches no contest: the builder's own switch (to a contest where the account has the role, as
  for the old page's GET) and then the target page's (to the round's) leave the session where the old page
  left it. It does not check a country (the page answers a 404).
  `page`, `region` and `country` are kept as the route parses them; the filter by `RoundsFilter.fromRequest`;
  nothing else is copied (`from` and unknown parameters are dropped; a crafted `region` is encoded).
- **Names:** the retired actions `addJuror`, `reassignJuror`, `quorum`, `review`, `reviewFile`; their log names
  `add-juror`, `reassign-juror`, `quorum`, `review`, `review-file`. `ContestFilesView.reviewStatus` keeps its name
  (the `round_image` status a tab lists). The old routes take `status: Option[String]`.
- **The comment's address keeps its own `review=` parameter** for the tab, with the filter added; the comment's
  way back reads the filter from the query.
- **The CSV link carries the filter,** though the download ignores it; `filesPageFor` adds none (the gallery's and
  the navbar's requests carry none).
- **`DesignD.scala`'s page `Files`** named the route `RoundReviewController.review`; renamed to `files`, as in
  AsBuilt. Its report and finding did not change.
- **The guide:** `docs/user/rounds.md` no longer says that Matching files drops Status and its own links drop
  the filter. `round-review.md` and `whats-new-26.12.md` had no sentence on the address or the filter to correct;
  no item was added for the address.

**Retired addresses and how they are marked:** the block `# RETIRED ROUND PAGES (design D)` … `# END OF RETIRED
ROUND PAGES` of `conf/routes`, each route a GET of `controllers.RetiredRoundPages`, preceded by the release that
retired it and where it leads:

| Retired address | Retired in | Leads to |
|---|---|---|
| `GET /admin/rounds/:id/add-juror` | 26.12.3 | `…/jurors?add=`, the donors ticked kept |
| `GET /admin/rounds/:id/reassign-juror` | 26.12.3 | `…/jurors?reassign=` (or the jurors), the receivers ticked kept |
| `GET /admin/rounds/:id/quorum` | 26.12.3 | `…/jurors?perFile=` |
| `GET /admin/rounds/:id/review` | 26.12.3 | `…/files`, `status` as `tab` where it is `in`, `deleted` or `dq` |
| `GET /admin/rounds/:id/review/file/:pageId` | 26.12.3 | `…/files/file/:pageId`, likewise |

`RetiredRoundPagesSpec` holds the block and the class to each other (both ways, GETs only), checks that each
route has its "retired in" line, that each redirects to an address that answers 200, and that nothing in `app/`
or `public/javascripts` names one, by reverse route or as text (the patterns are built from the block's own
routes). Each redirect writes `retired_round_page name=<name>` at INFO on the logger `round.retired` (no query,
no account; none on a refusal); both logback files set that logger to INFO. A POST that shares a retired GET's
path (`…/add-juror`, `…/reassign-juror`, `…/quorum`) may appear in a template only as a form's action, and the
spec holds that too. What deleting the set takes is listed once, in the class's doc: the class (with its two
helpers), the block, the spec, the logger's lines, the operations sentence, a guard spec's entry and the
old-address examples of four specs. `docs/ui/practices.md` §3.7 and
`docs/operations/practices.md` §1.3 say so. The POSTs `…/add-juror`, `…/reassign-juror` and `…/quorum` stay with
their controllers.

**The model's findings on today's pages: 58 before the step, 61 after task 1, 58 after task 3.** Design D: 1
(accepted) throughout.

- Task 1 added three B2, each "(for admin)": Disqualified files, Matching files and Statistics opened from Round
  info have no link back there for an admin (their File rules tab is the round form). It reworded eleven B2 to
  name the viewers left without a link back. None removed.
- Task 2 changed no finding (the page's route name in AsBuilt, DesignD and a `ViewScanSpec` text).
- Task 3 removed three F1: the Rounds page's "Check the files" and "Matching files" to Matching files without the
  filter, and Matching files' "Round N" to Statistics without the filter. `StatsSpec` pins 58.

**Statements per GET of the page** (an open round, the first tab, the second request): admin 36 and organizer 32
at `…/review` before, admin 36 and organizer 32 at `…/files` after task 3. No statement added.

**Open points for the maintainer:**

- The three B2 findings task 1 added (an admin has no link back to Round info from Disqualified files, Matching
  files and Statistics) stay on today's pages; design D has none of them.
- When the retired set is deleted is the maintainer's to say; the log line shows whether the addresses are still
  used.
- The redirect to the page after Distribute while the job still runs (`toReview`) is checked by reading only: in
  the tests jobs run inline, so Distribute always ends at once and goes to the statistics.
- A list's lines (`/admin/rounds/source/{id}`) take no filter until part 3; the round form's and the statistics'
  lineage links carry none (their F1s stay, by this step's scope).
- The browser tests moved to `…/files`, with a new test tagged `@A-28` (`review.spec.js`); it loads the Rounds
  page and clicks its link again until the click lands (testing practices §10.4, T9).
- The guide's screenshots were made on CI at the new address: the page's images are pixel-identical to the
  committed ones (one differs by a date), so none was committed.
- **A comment from the files' large view of a round given out** lands on the round's voting large view, without
  the filter, and for a stopped round it is refused; only for a round in review does it return to the files'
  large view. That is older than this step and unchanged by it. Part 2 does not change it either: its `back=dq`
  is kept by the comment form only where the comment returns to the files' large view (a round in review).
  Whether a round given out should return there too is the maintainer's to say; it is listed in part 2's PR.
  Decided by the maintainer on 2026-12-06: for those who may open Matching files it returns to the files' large
  view, in its tab, region and country, with the filter and `back=dq`, for a round in review and for an open
  one; for a stopped round the comment is refused as before, and the refusal's way back is that view. Built on
  the branch `fix/files-comment-return` (`ImageDiscussionController.returnUrl`).
- **For part 3:** `RoundReviewController.Tabs` is read as "a status of `round_image`" by the page's reading, the
  comment's return and a messages spec. The lines tab must not join that list: a separate list of the tabs of
  files and of the page's tabs.
- The fix rounds: a pair's B2 is accepted only if every link left without a way back is (no model has one);
  ViewScan does not compare the lineage links (said at the model's rows and in testing practices §4.6).

---

## As built: part 2

Built on `feature/matching-files-disqualified` (2026-12-06), on part 1's head: task 4 (`ae1c8453`), the merge of
part 1's review fixes (`5e93970d`), the rulings on task 4's concerns (`666f4b5d`), task 5, the guide (`f22f5ba8`),
the review fixes C1–C5 (`1abadf01`), the final fix wave after the branch's review (`1e71823f`) and the fixes after
its re-review (the commit after `3b1b0f78`); PR #345. Where the build differs from the tasks above, this section holds.

**What was built:**

- **The tab:** `GET /admin/rounds/:id/files?tab=dq` (`RoundReviewController.files`, `DisqualifiedTab`, template
  `round/files/disqualified`) shows, under the page's header, head and tabs and in place of the gallery, what the
  page "Disqualified files" showed, with the same ids: an intro (`#coi-round-help`), then three sections, each an
  `h2`: `#coi` (conflicts of interest in the round), `#coi-disqualified-heading` (the disqualified files, with why
  and "now"), `#coi-history-heading` (the history, cut at 500). No pager, place menu or gallery scripts there; the
  head's conflicts' count is not shown on the tab (it is the section). Each table is a scrollable region (focusable,
  `role="region"`) named by its heading's own words (a span, not its help link's). Each tab reads its own data:
  `RoundConflicts.review` (which now also reads each file's status in the round, in one chunked read) only for
  `tab=dq`, no gallery list there. `…/files/regions?tab=dq` answers the 404 of an unknown tab.
- **The buttons' rule:** Disqualify and Requalify as `flow.RoundActions` answers them (`coi-disqualify`,
  `coi-requalify`), from the header's reading plus the two facts they read (`RoundActionFacts.withConflicts`:
  a job on the round's key, a change half applied), via `RoundReviewController.conflictActions`. Offered (admin,
  root, a series admin, in a stopped round free of jobs; since 2026-12-08 an open one too, part 3 of
  [Disqualify and Requalify on an open round](2026-12-06-disqualify-open-round.md)): the checkboxes and the form. Refused: the reason in the
  form's place, under each table that has rows, no checkbox; it is the one message (no separate note to stop the
  round). Hidden (organizers): neither. The reasons: `coi.action.setup` (setup and creation phases),
  `coi.action.busy` (held by a job of its own, or a job on its key), `coi.disqualify.frozen` (frozen for another
  round's job or left frozen), `coi.action.open` (open), the half-applied key. The page's own Stop, its question and
  `confirm-submit.js` (with its Jest test) are gone.
- **`back=dq`:** each file's name on the tab links its large view in the list it is in now (`tab=in|deleted|dq`, its
  status), with `back=dq` and the filter (`DisqualifiedTab.fileUrl`); a file in none of the lists is text. `back`
  (route parameter of `file`, read by `RoundReviewController.backOf`: only the word `dq`, else none, never echoed)
  changes only the large view's way back to the list ("Back to gallery" and Esc: `ContestFilesView.listUrl`) to the
  tab; previous, next, the strip and the comment form keep the word; a comment posted in a round in review returns to
  the same large view with `back=dq`.
- **The landings:** the two POSTs (routes, builders, permissions unchanged) land on `…/files?tab=dq` with the filter
  the form posted, in every outcome; a Disqualify or Requalify whose ticked files are none eligible any more says so
  in an error (`coi.disqualify.stale`, `coi.requalify.stale`), nothing changed. The header's buttons on Matching
  files post `tab`; one rule, `RoundOrigin.landing(origin, round, tab, filter)`, lands `setRound`, `releaseFreeze`
  and `abandon` on that tab (an unknown tab: the first; another origin: the tab ignored). `setRound`'s
  `returnTo=conflicts` and its flash are gone. Matching files' head announces its flashes (`role="alert"` on the
  error, `role="status"` on the success).
- **The links into the tab** are named for the page they open: `coi.round.page.link` "Matching files: disqualified
  files and conflicts of interest" (Rounds' flash, Statistics), `coi.round.link` "Matching files: conflicts of
  interest of this round" (the round form, Round info), `round.source.preview.conflicts` "Matching files: the
  round's conflicts of interest" (a preview), and the Statistics link's text with nothing to count, `coi.round.none`
  "Matching files: no disqualified files and no conflicts of interest". Every link into the old page leads to the
  tab (`#coi` where it had it), with the filter, no origin.
- **The files' large view's comment form follows the POST's own condition** (`ImageDiscussionController.takesComment`,
  which the POST's accepting branches read too): for a round given out it shows only where the comment would be
  accepted (the round open, the file in the round). It was shown, and its POST refused with the text lost, for a
  disqualified or deleted file and in a stopped or frozen round. Nobody's POST changed. Its cost: for staff on an
  open round two statements more per large view (the contest's rounds, one `round_image` row), none on a list.
- **The guide** (`conflicts.md` and ten other pages, `whats-new-26.12.md`), the stories O-13, A-10, A-42, the
  browser tests' doc, the changelog fragment; the help topics `conflicts`, `conflicts-in-round`,
  `disqualified-files`, `disqualify-history` and `disqualify` are on the tab where the old page had them, their
  anchors unchanged (`HelpLinks.scala` needed no change).

**The retired address:** the set's table gains its row.

| Retired address | Retired in | Leads to |
|---|---|---|
| `GET /admin/rounds/:id/conflicts` | 26.12.3 | `…/files?tab=dq`, the Rounds filter kept, `from` and the rest dropped |

`RetiredRoundPages.conflicts`: the old page's builder (`rolePermission(User.RoundConflictsRoles, derived = true)`)
and check (`canViewRoundConflicts` in the round's contest), then 303; log name `conflicts`. A link's `#coi` is the
browser's and survives the redirect.

**Messages (four files):**

- Added: `coi.action.busy` ("Round {0}: a job is changing its files or jurors. Disqualify or requalify once it has
  finished."), `coi.disqualify.stale` ("Round {0}: none of the ticked files is left to disqualify: each is already
  disqualified or no longer a conflict of interest. Nothing changed.": both causes), `coi.requalify.stale` ("Round
  {0}: none of the ticked files is disqualified now. Nothing changed.").
- Added in task 4 and removed by the rulings: `coi.stop.note`.
- Removed (no reader left): `coi.round.stop.help`, `coi.round.stop.confirm`, `coi.round.stopped`,
  `coi.round.started`, `round.review.dq.why`.
- Reworded: `coi.exclude.edit` (it named the page); `coi.disqualify.open`, which now ends "To disqualify them, stop
  the round first." (the Rounds page's link to the tab follows it); `coi.round.page.link`, `coi.round.link`,
  `round.source.preview.conflicts`, `coi.round.none` (the page's name first); `help.more.conflicts` ("More about the
  Disqualified tab of Matching files").
- `coi.remove.distributing` stays: the round form's save reads it.

**The model's findings on today's pages: 58 before part 2, 45 after task 4, 40 after the rulings; the merge and C1
changed none.** Design D: 1 (accepted) throughout. Counts: pages 11 → 10, views 11 → 10, controls 98 → 96, links
53 → 51, buttons 28 → 27, origin links 24 → 13. The model's comparison (`compare.md`) gives "Change the source or
filters" 3 clicks where it gave 4: the Rounds page's error-flash link to the tab leads to Matching files, and
`Stats.clicks` counts a link that is shown only after one particular save. No page changed for it.

- Task 4, gone (19): the eight O1 of Disqualify and Requalify shown where refused; the old page's two B1 (File rules
  with its own origin; an origin with no Back), its B2 from a preview and from Round info, Jurors and voting's B2
  from it; the N1 of its File rules, of "Why they were disqualified…", and three N1 of links that named the page
  (reworded).
- Task 4, come (6): five N1 of the links that still said the old page's words, and N3 of File rules reworded
  without the page.
- The rulings, gone (5): those five N1.

**Statements per GET** (an open round of `RoundPhaseFixtures` with a conflict and a disqualified file, the second
request, counted with `GlobalSettings.queryCompletionListener` in `RoundFilesDisqualifiedSpec`):

| GET | before part 2 | after |
|---|---|---|
| `…/files` (tab in), admin / organizer | 35 / 31 | 35 / 31 |
| `…/files?tab=dq`, admin / organizer | 35 / 31 (the gallery) | 41 / 34 (the tables) |
| `…/conflicts`, admin / organizer | 16 / 16 (the page) | 6 / 6 (the redirect) |

"Before" was measured the same way on part 1's code (the spec run before task 4's code). A round without a conflict
gives the same 35 / 31, so the conflict is not what differs from part 1's 36 / 32, which came from a probe not
kept in the repository, on another fixture. No spec pins a page's absolute statement count (the project's statement
specs compare counts: `ContestsFilterSpec`, `UsersFilterSpec`, `RoundJurorsPageSpec`, `RoundHeaderSpec`), so none
is pinned for `tab=in`; this spec pins that `tab=in` reads no history and `tab=dq` one history read and no gallery.

**Open points for the maintainer:**

- **A comment from the files' large view of a round given out:** a comment accepted from an open round (a file in the
  round) lands on the round's voting large view, without the filter and `back=dq`. Whether it should return to the
  files' large view is the maintainer's to say. Decided by the maintainer on 2026-12-06: it returns to the files'
  large view, as a round in review's does (also a refusal's way back); a juror's comment from the voting large view
  returns there as before. Built on the branch `fix/files-comment-return`.
- **The open-round message of the round form's save** (`coi.disqualify.open`) no longer says where to disqualify:
  outside the Rounds page no link follows it. The header's Matching files tab and Stop are on those pages.
- **File rules opened from the Disqualified tab** carries `from=review`: the round form's Save and Cancel land on
  Matching files' first tab, not the Disqualified tab. Only the header's buttons land on the tab. Design D's step 5
  rebuilds File rules (review C6).
- **The fr, ru and uk texts** to review: `coi.action.busy`, `coi.disqualify.stale`, `coi.requalify.stale`, the four
  renamed link texts, `coi.disqualify.open`, `coi.exclude.edit`.
- **The Rounds page's success flash** (`rounds.scala.html`, `#flash-success`) has no `role`; Statistics, Round info,
  the round form and Jurors and voting have `role="alert"` on the error and `role="status"` on the success (review
  C3 changed only Matching files').
- **Nothing calls `…/files/regions?tab=dq`** now; it answers 404.
- `docs/plans/flow-model/round-pages.variant-a.toml` still names `RoundConflictsController.page`: a historical
  proposed variant no spec reads.

---

## As built: part 3

Built on `feature/matching-files-lines` (2026-12-06), on part 2's head `d26263e8`: task 6 (`e0a36ffa`), task 7
(`eb44115a`), task 8's rulings (`b0a48ffe`), its clean-up and its docs, then the fixes after the review of tasks 6
and 7 (V1 in the rulings' commit, V2–V5 in a fourth commit); PR #346. Where the build differs from the tasks above, this
section holds.

**What was built:**

- **The lines tab:** `GET /admin/rounds/:id/files?tab=lines` (`RoundReviewController.files`, which gains `version:
  Option[Long]` and `show`; template `round/files/lines`, data `LinesTabView`, read by `linesTabView`). Under the
  page's header, its whole head and its row of tabs it shows what the page `/admin/rounds/source/{id}` showed, with
  the same ids: the list's name as its `h2` (a Commons category's own title), a proposed list's note and "Back to
  the preview", the CSV link, the pending state, the status sub-tabs with their counts, the not-eligible count by
  reason (a conflict of interest only where `RoundSourceController.showsCoi`: today every viewer of the page), the
  line help and the table; the bar's pager is the lines'. No gallery, place menu or gallery scripts. Not stored
  (`no-store`): the tab's 200 and its own 404s for a version or a round without lines, and the retired redirect; the
  page's own refusals (403, the sign-in page) as on every tab. The tables (its and the Disqualified tab's) sit on the
  page's grey (final fix W11). Every address of the tab carries the Rounds filter, `tab=lines`, the version named and `show`; while
  a proposed version is shown with its "Back to the preview" (to a viewer who may open the preview), also the
  preview's `from` (V2).
- **The page's tabs and the tabs of files:** `RoundReviewController.Tabs` stays the three tabs of files (a
  `round_image` status: the page's reading, the large view, the place menu's JSON, the comment's return, a messages
  spec); `PageTabs = Tabs :+ LinesTab` is what `files` and the header's landing accept. `…/files/file/…?tab=lines` and
  `…/files/regions?tab=lines` are the 404 of an unknown tab.
- **The version rules:** the page's check first (403 or the sign-in page, as for every tab), then the version's:
  without `version`, the round's current version or the one it shows while a newer Commons category reading is not
  done (`Summary.linesVersion`), else the 404 page; with `version`, a list version of this round (its round and
  contest the page's, `listRound`; a version of another round, of another contest, a number that is no version, a
  version of a source without lines: the 404 page), a proposed one too, for everyone who may open the page (see "A
  proposed list's lines for all the page's staff" below). A
  version named opens whatever the round's current source is; the tab is listed where the round's current source
  has lines and while a version named is shown, its label "List lines" with no count (the summary counts files, not
  lines). A `version` that is no number is Play's 400 (the route's binder).
- **The landing with a version:** the header's buttons on the lines tab post `tab=lines` and the version its address
  named (`RoundHeader.version`, `RoundOrigin.VersionField`; none on the unversioned tab, which means the round's current
  list before and after the button); `RoundOrigin.landing` lands back on the tab with it (a
  non-number ignored; the tab checks it again), a preview's proposed version included. (Final fix W2 had them post
  neither there and land on the page's first tab, since a Start could hide the list from the one who pressed it; gone
  with the decision below, as the list no longer disappears for them.)
- **The source line** (`snippets/roundSource`, task 7): a link for every kind of source, with the caller's Rounds
  filter, on the Rounds page, Round info, the round form and a preview: a list or a Commons category read (also one
  whose newer reading is not done) to the lines tab (a preview's proposed source with its version named and the
  preview's origin, W1; a proposed source without lines of its own is text, W9), a Commons
  category never read, all files, a category, previous rounds, not recorded to the first tab. Text for a viewer who
  may not open Matching files (none reaches those pages today). On Matching files: the lines tab from the other tabs
  for a source with lines; text for a source without lines; on the lines tab text only where it shows the version
  the line would link, else a link to the current version's lines (V3). The texts are unchanged. Its link is
  underlined at rest everywhere (`a.round-source-link`, W10: the theme underlines a link at rest only inside `p`,
  `small`, `.form-text`, `.alert` and `dd`, so the round form's field column and a preview's table cell showed it by
  colour alone).
- **The head on the lines tab:** the latest-change line about the preview whose proposed list the tab shows keeps
  its words without its link ("Back to the preview" is the one link to it there; V1, ruling A1); the head's reasons
  of the current version (`#round-review-source-reasons`) are not shown there (the tab shows its version's, V3).
- **Root's repair** (task 7): the section `#round-files-repair` (`round/files/repair`) under the files of the first
  tab, In the round, for root only, in every phase (the action has no phase check: also while the round is set up or
  its files are searched): the heading, the help `image-check`, the form (POST `RoundImageCheckController.checkRound`,
  CSRF, `from=review` and the filter, submit-once) and the latest job's state, read for root on that tab only.
  `checkRound` lands on Matching files by default; its permission and its job are unchanged. Round info lost the
  section and its read.
- **The new action and design D:** `flow.RoundActions` gains `round-files-repair` (Offered for root in every phase,
  Hidden for others), so that the repair is a modelled button; `ActionsMatrixSpec` asks every action to have a button
  in both models, so design D's page Files has it too (design D: 0 findings, 1 accepted, unchanged). `RoundActionsParitySpec`
  holds the module's answer for root and for others; the builder's refusals are `RoundImageCheckAuthorizationSpec`'s.

**The retired address:** the set's table gains its row.

| Retired address | Retired in | Leads to |
|---|---|---|
| `GET /admin/rounds/source/:id` | 26.12.3 | `…/files?tab=lines&version=:id`, `show` (a known one), `page` and the Rounds filter kept, the rest dropped |

`RetiredRoundPages.sourceLines`: the old page's builder (`rolePermission(Secured.ViewerRoles, derived = true)`) and check
(`RoundSourceController.visibleList`: the 404 page for everyone it refuses, never a 403 but the builder's), wrapped in
`noStore` as the page was; log name `source-lines`. `…/source/:id/report` stays live.

**Messages (four files):** added `round.review.tab.lines` (List lines); removed `round.source.checked` (the page's
name, no reader).

**The model's findings on today's pages: 40 before part 3, 36 after task 6, 35 after task 7, 34 rows after the
rulings: 33 and one accepted** (the final fix wave changed none; a preview's proposed source line is a row of its own).
Design D: 0 (1 accepted) throughout.

- Task 6, gone (7): the list page's two B1 (Back to the preview without its origin; File rules skipping the page),
  the B2 of Round info, Jurors and voting and Statistics opened from it, its F1, its N1 of File rules; N3 reworded.
- Task 6, come (3): B1 of the tab's Back to the preview (it passes the preview's origin); D1 of Matching files' two
  links to a preview; F1 of the round form's source line without the filter.
- Task 7, gone (1): that F1.
- The rulings: the D1 gone (the head's line drops its link on that tab, so Back to the preview is a use of its own,
  a variant); the B1 accepted: "the lines tab of a proposed list is a side page of its preview: it returns to the
  preview as the preview was opened, with its own origin, so the preview's Back goes where it went".

**A proposed list's lines for all the page's staff (the maintainer, 2026-12-06 and 2026-12-08; branch
`feature/proposed-lists-staff`):** a preview's proposed list was first hidden, with its preview page, from a staff
member who is a juror of the open round (`RoundSourceController.proposedVisible`, `GalleryService.othersVotesVisible`:
the 404 page, logged as a denial). The preview page shows which of the round's files are voted (other jurors'
votes), so it stays hidden from them; the proposed list's lines show none of the round's votes, so they now follow
the page's own access (`RoundReviewController.mayOpen`: the contest's admins and organizers, root), as the current
and older versions' lines do.

- **What changed:** `linesVersion` no longer checks the viewer for a proposed version, nor logs a denial;
  `RoundSourceController.visibleList` (the CSV, `report`, and the retired address, `RetiredRoundPages.sourceLines`)
  takes the page's roles alone; `proposedVisible` is gone. The other 404s are as they were (a version of another round
  or contest, no version, a version with no lines; without `version` a round whose current source has no lines), and
  so is the 404 of the CSV and the retired address for everyone else (a juror, another contest's admin).
- **Nothing of the preview reaches them:** "Back to the preview" (`#round-source-preview`) and the preview's `from` on
  the tab's own links only for a viewer who may open the preview (`LinesTabView.previewOpen`,
  `RoundSourcePreviewController.othersVotesSeen`); the others get the note that it is a proposed list
  (`#round-source-proposed`) and its lines. The head's latest-change line is not rendered for them (`latestChange`
  is None). The preview page, its apply, `mayEditSource` and `latestChange` keep `othersVotesSeen`.
- **The premise, checked twice.** The first attempt at this change stopped because it read a listed file's
  eligibility and its reason "previous" (`FilterReason.Previous`) as coming from the previous rounds' votes; the
  maintainer ruled on 2026-12-08 to accept that. The review of this change then showed that the exposure does not
  exist: a list (a File list or a Commons category) takes no previous rounds (`RoundService.sourceRefusal`, asked at
  the round's save, at a re-apply and at the preview's POST), without a previous round the filters hold no vote
  filter (`DistributeImages.perImageFilters`), and the list step asks the filters with no votes at all
  (`ImageWithRating(image, Nil)` in `RoundDistributionHandler`'s list step). So **a list version's dispositions and
  reasons are decided without any vote,** of this round or of another. What they are decided from: the round's
  per-file filters, conflicts of interest, the rounds it leaves out (`round_image` of those rounds: membership, not
  votes), files marked deleted and the first uploads' dates. The ruling covers only what was put to the maintainer;
  a later change that lets a list take previous rounds, or passes votes to the list step, is a new question, not one
  already ruled on. The lines (`RoundSourceSnapshot.linesPage`, `linesAfter`) and the counts (`summaryOf`,
  `breakdown`) read `round_source_input` and `round_source_file`.
- **The header's buttons** on a proposed list's lines post `tab=lines` and the version named, and land back on it, as
  on every tab (W2's first tab gone). The landing carries the filter, the tab and the version, not the preview's
  `from`: after a header button, "Back to the preview" leads to the preview without the page it was opened from
  (navigation only; W2's second reason, accepted with its removal).

**Statements per GET** (an open round of `RoundPhaseFixtures` with a 5-line list as its source, the second request,
`GlobalSettings.queryCompletionListener` in `RoundFilesLinesSpec`; "before" the same example on part 2's code):

| GET | before part 3 | after |
|---|---|---|
| `…/files` (tab in), admin / organizer | 37 / 33 | 37 / 33 (root: one more, its latest repair) |
| `…/files?tab=lines`, admin / organizer | — (404) | 38 / 34 |
| `/admin/rounds/source/{id}`, admin / organizer | 17 / 17 (the page) | 7 / 7 (the redirect) |

**What was deleted:** `RoundSourceController.browse` and `app/views/roundSource.scala.html` (task 6);
`RoundInfo.repair` and Round info's section (task 7); `RoundHeader.Passes` (`TabPage`, `PageBack`): a page no origin
names passes the page that opened it as `passes: Option[RoundOrigin]`; the key `round.source.checked`;
`UiShotsServer`'s `listSourceId`.

**Open points for the maintainer:**

- **A header button's landing on the lines tab:** for a version deleted between the page and the press (an older one,
  or a proposed one a newer preview replaced) the landing is the 404 page, its flash not seen: left as it is (the
  tab's 404 stays the same for every reason).
- The Matching files tab row has no count for List lines (no query added for a label).
- The lines tab of a round with no file list cannot be in the browser tests (the fixture has no file list outside
  the guides' screenshots; a list is looked up on Commons), so `round-menu.spec.js`'s long name is not tried on it.
- Root's Matching files is in the page tour now (`pages.spec.js`); its axe scan has not run yet.
