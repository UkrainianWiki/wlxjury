# "Matching files" as one page (design D, step 4): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** decided (the maintainer, 2026-12-05: "go with recommended", on all eight questions below); being
built, part 1 first. The tasks are written for the recommendations.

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
  those who administer; a proposed version's lines keep their extra check (`GalleryService.othersVotesVisible`).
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
    fixed word, read by the large view, which then leads back (its "back to the list" and its comment form's
    return) to the Disqualified tab instead of the list's page; any other value is ignored. A file of the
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
