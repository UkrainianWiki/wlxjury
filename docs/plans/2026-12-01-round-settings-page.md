# A read-only round info page, separate from the edit form

**Status:** plan, 2026-12-01; **all eight questions decided by the maintainer the same day**
([Decisions](#decisions)); the page is in **26.11.18** (Q2), with the [work order](#7-work-order-for-261118)
below. Nothing is built. Baseline: `master` at `2e8d3703` (#275); the rounds-page change in progress
on `fix/rounds-page-cleanup` (not merged); the docs plan for 26.11.18
(`docs/plans/2026-11-30-release-26-11-18-docs.md`, draft #265, decided D1–D8) and the round-editing
workflow review (`docs/plans/2026-11-30-round-editing-workflow-review.md`, draft #266, work order
G1–G10, W1–W3), both on their PRs' branches.

Marks: **[user]** decided by the maintainer; anything else is this plan's proposal.

**Name.** The page is **Round info** (proposed with Q5's decision): the round's settings, with links
to its statistics, its review page and its form. "Round settings" would undersell it once the
Rounds page's round name opens it (Q5). Code, route, messages, help topic and anchor follow the name:
`RoundInfoController`, `/admin/rounds/:id/info`, `round.info.*`, topic `round-info`, anchor
`#o-round-info`. Inside the page the settings are the groups of §5.

## 1. The request

The maintainer, 2026-12-01: "Now that we can edit everything, maybe worth having a separate round
info page + edit page. Now to see the settings you have to edit them. That implies too much that you
have to (and maybe that you haven't created or finished configuring the round), and it's difficult to
see the settings themselves."

Today the only place that shows all of a round's settings is the round form
(`RoundController.editRound`, `app/views/editRound.scala.html` and its partials under
`app/views/round/edit/`). On an existing round most of that form is locked fields (the filters, the
rating type, the jurors per file), mixed with a few editable ones (name, track, directions, note,
deadline, file score, worst mark, conflicts of interest), "Distribute new files", and tools (local
image cache, check round images). A reader can't tell at a glance what the round does, and every
visit looks like an unfinished setup.

## 2. Findings in short

1. **Organizers can't see most settings at all.** `editRound` and `saveRound` take
   `contestPermission(User.ADMIN_ROLES, …)` (admin, root): an organizer gets the 403 page. So do the
   Rounds page (`RoundController.rounds`) and the jurors form (`RoundReviewController.jurors`). The
   statistics page's own comment says so ("they have no round form"). Organizers see the
   directions, note and deadline, the file score line, the jurors per file line, the source and
   upload rule (review page), and the conflicts page; never the filters, previous rounds and their
   vote filters, the cut, the criteria, the worst mark, "Leave out files in rounds", "Leave out
   conflicts of interest" or "Also add these files to the contest's files". The only trace of
   those is the creation entry of **Changes to this round's settings** on the statistics page (a
   creation lists the settings not at their defaults), and only while it is among the latest 20.
2. **Auditors see nothing, by design.** In this code `auditor`, like `board` and `staff`, is a
   non-access role (`User.NON_ACCESS_ROLES`: in no permission set; a membership with only it is not
   active); it exists so that their files count as conflicts of interest. The read-only viewers of
   a round's organisation info are root and the contest's admins and organizers
   (`User.canViewOrgInfo`). Unchanged (Q4).
3. **Jurors see nothing of the settings** but the directions and the deadline (their gallery and
   large view) and the round's type through its stars or buttons. That stays.
4. **The pieces exist.** `RoundChanges.values` already turns a round into every logged setting
   (`RoundChanges.Fields`), and `views.RoundChangeText.label`/`value` show each in the viewer's
   language (codes translated, lists joined, "—" for none). `snippets.roundSource` (the source in
   one line), `snippets.roundDetails` (directions, note, deadline), `views.UploadDates.rule`,
   `snippets.roundLinks` (the rounds a round was created from) and `views.TrackChip` render the rest.
   What the form knows about locks is computed in `RoundController.roundFormView` into
   `RoundFormState` (re-apply, rating editable, criteria locked, jurors per file "Change…", source
   edit offered or why not, conflicts held while half applied).
5. **The lock rules are spread over four pages,** each with its own reason text already
   (`round.filters.locked*`, `round.rates.locked.help`, `criteria.locked`,
   `round.distribution.locked`, `round.half.applied.coi.locked`, `round.own.votes.changes`): the form,
   the jurors form, the source edit and its apply page (R2b, R4), and the jurors per file page (R5).
   The info page names, for each group, the one place where it changes now.
6. **"Edit round now embeds stats" (the maintainer, Q5): partly.** The form's **Jurors** panel
   (`editRound.scala.html`, `collapsible("jurors", …)`) loads the statistics page's jurors table on
   opening (`#round-stat-table`, `RoundController.roundStatTable`, `views.html.roundStatTable`): each
   juror's counts, pause and resume, **Reassign**, **Add juror**, the waiting files and the jurors per
   file line. Its endpoint is for admins and root only (`withAdminRound`). The rest of the statistics
   page is not on the form: the round tabs and filter, the comments report link, the conflicts and
   authors links with their counts, the jurors' and the settings' change lists, the deleted files.
   So an admin on the form sees the jurors' progress; an organizer, who can't open the form, sees it
   only on the statistics.

## 3. Inventory: every setting, where it is shown and where it changes

"Form" is the round form. "Setup" is a round being set up (in review, no vote, no job:
`RoundService.reapplyable`; the form is then in its re-apply state). "Distributed" is a running or
stopped round after its first distribution (`SourcePreview.editable`).

| Setting | Shown read only today (outside the form) | Changed where | Locked when |
|---|---|---|---|
| Number | everywhere (tabs, headings) | nowhere (set at creation) | always |
| Name | round tabs, headings, Rounds page | form | never |
| Track label | the track chips (Rounds page, the statistics' tabs) name the track, not whether it is a label or automatic | form | never |
| Directions for jurors, coordinator note, deadline (V119) | statistics and review pages (`snippets.roundDetails`); jurors' gallery and large view (directions, deadline); Rounds page (deadline) | form | never (saved while jurors vote) |
| Rating type | the type icon (`snippets.roundIcon`) in the tabs and the Rounds page | new round: jurors form (step 3); setup: form or jurors form (#184) | once distributed, voted, or a later round takes its files |
| File score (score rule, V90) | statistics line `round-average-rule` (rated rounds) | form, jurors form | refused while a round taking its files has a half-applied change (`RoundJobGate.scoreRuleRefusal`); a warning names the later rounds that took files by it |
| Worst mark (V92) | not shown as a setting (jurors see the ✗ button) | form, jurors form (rated rounds) | not locked on the form |
| Criteria | not shown as a setting (the large view and results show them per criterion) | form, jurors form | once started, running or voted (`RoundController.lockedCriteria`) |
| Half stars | not shown | no form (a new round takes it from the contest's latest criteria round) | — |
| File source (all, category, previous rounds, list, Commons category) | review page and Rounds page (`snippets.roundSource`); the form's top line on a distributed round | new round: form; setup: form (re-apply); distributed: **Edit source and filters…** (preview, then apply) | a change half applied; an admin who is a juror of the open round; a retired contest; a job holding the round |
| Previous rounds, "Selected by at least", "Rejected by at least" and its mode, the minimum score, top N and its order | the previous rounds' names in `snippets.roundLinks`; the rest only on the form (locked) | as the source | as the source |
| Filters: category, second category and their combination, regions, monument ids, media type, minimum resolution and size, special nomination | only on the form (locked) | as the source | as the source |
| Leave out files in rounds (V95) | only on the form | as the source | as the source |
| Upload dates (V121) | review page (`round-review-upload-rule`); the form (read only) | new round, setup: form; distributed: not yet (R4 PR C, later) | after distribution |
| Also add these files to the contest's files (V123) | the form's line `round-form-to-contest` for a list or category source | new round, setup: form; distributed: the apply page of a source edit | — |
| Leave out conflicts of interest | not shown (the conflicts page lists the conflicts) | form only, in every state (saving it ticked disqualifies them, asked first); not on the source edit | only while a change is half applied (`RoundEditState.excludeCoi`, `round.half.applied.coi.locked`) |
| Jurors | statistics' jurors table (also in the form's Jurors panel, finding 6) | setup: jurors form; running: **Add juror**, **Reassign**; pause and resume on the statistics | — |
| Jurors per file | statistics line `round-quorum-line` (R5) | setup: jurors form; distributed: the jurors per file page (R5, **Change…**) | the form's field always on an existing round; no "Change…" for an admin who is a juror of the open round |
| Open or stopped, status | Rounds page, statistics | Rounds page's Start/Stop | held by a job (G7, #273) |

Not settings, but on the form today, and staying there (Q6, Q7): **Add extra files** (a one-off
action with its own "also add" box), **Distribute new files** and **Also give out the N files
waiting for a juror** (actions on save), **Count new files**, and below the form the **local image
cache**, the **Conflicts of interest of this round** button and **Check round images**. The legacy
`RoundLimits` are on no page.

## 4. Who may see and who may change

| Viewer | Statistics | Review page | Round form | Jurors form | Source edit | Jurors per file page | **Round info** (new) |
|---|---|---|---|---|---|---|---|
| Root | yes | yes | yes | yes | yes | yes | yes, with Edit links |
| Admin of the contest (also a series admin with reach, `derived = true`) | yes | yes | yes | yes | yes, unless a juror of the open round | yes, unless a juror of the open round | yes, with Edit links |
| Organizer of the contest | yes | read only | **403** | 403 | 403 (the preview page read only) | read only (the preview's figures) | yes, no Edit links |
| Juror of the contest | 403 | 403 | 403 | 403 | 403 | 403 | 403 |
| No role, board, auditor, staff (inactive membership) | 403 | 403 | 403 | 403 | 403 | 403 | 403 |
| Admin of another contest | 403 | 403 | 403 | 403 | 403 | 403 | 403 |

Each check runs as the user in the round's contest (`Secured.inContest`); only page GETs switch the
session's contest (`Secured.switchingContest`).

## 5. The design: a Round info page (option A, decided)

One page per round, `GET /admin/rounds/:id/info`, in the `main` layout with the statistics' round
tabs (`snippets.roundTabs`, the Rounds page's filter kept), so a viewer steps through the rounds'
info as through their statistics.

**The head:** the round's number and name, its type icon and track chip, its status (being set up,
open, stopped; a job holding it), and the links the page is the hub for (Q5 [user]):

- **Statistics** (every viewer);
- **Review** (the review page; every viewer, as its own permission allows: admins, organizers, root);
- **Edit round** (the pencil, as on the Rounds page; admins and root only);
- for a round being set up, its setup step (`round/setupState`, as on the statistics).

**The settings,** grouped as the form is, each group with a value per setting and, beside the
group's heading, one Edit link (Q8 [user]) to the place that changes it now, or the lock reason
(§2, finding 5); organizers get the values without links (Q3 [user]):

| Group | Rows | Its link |
|---|---|---|
| Round | name, track (its label, or "Automatic: X") | **Edit** → the form |
| About the round | directions, coordinator note, deadline (`snippets.roundDetails`, `disclosure = false`) | **Edit** → the form, at the field |
| Files | source (`snippets.roundSource`), previous rounds (named, linked to their info pages), vote filters and the cut, the filters, leave out files in rounds, upload dates (`UploadDates.rule`), also add to the contest's files | setup: **Edit** → the form's filters (re-apply); distributed: **Edit source and filters…**; else the reason (half applied, juror of the open round). On a distributed round the upload-dates row also has its own lock reason (below) |
| Conflicts of interest | **Leave out conflicts of interest** (yes or no), with the link to the round's conflicts page (`RoundConflictsController.page`, which organizers may open too) | in every state, setup and distributed: **Edit** → the form at the field (`editRound…#excludeCoi_field`); while a change to the round is half applied, the lock reason in its place (below) |
| Rating | rating type, file score, worst mark, criteria (by name) | setup: **Edit** → the form or the jurors form; then the file score and the worst mark → the form; the type and criteria "locked: …" |
| Jurors | the number of jurors (the names stay on the statistics, with their state, link "Statistics"), jurors per file | setup: the jurors form; distributed: **Add juror**, **Change…** (jurors per file) |

**Conflicts of interest is a group of its own** (CodeRabbit on #281): the setting is not part of
the source or filters, and "Edit source and filters…" doesn't change it (the source edit page carries
it hidden, unchanged); on any round it changes only on the round form. Inside the Files group a
distributed round would have offered no path to it, and a second link there would break Q8's one
link per group. Its own group keeps one link: **Edit** → the form's field `#excludeCoi_field` (the
checkbox is outside the form's collapsibles, so the fragment alone scrolls to it; no `section`
needed). The form locks the field only while a change to the round is half applied: I1's
`RoundEditState.excludeCoi` is `Locked(RoundEditState.CoiLockedKey)`, the key
`round.half.applied.coi.locked`, exactly when `coiHeld` is defined (`RoundJobGate.halfApplied`); the
info page shows that key's text in place of **Edit** then, and **Edit** otherwise. Saving it ticked
still disqualifies the round's conflicts, asked first on the form; the info page only links there.

**Upload dates on a distributed round: a row lock under a group link** (CodeRabbit on #281). The
group's one link covers what it can change; a row it can't change says so itself. "Edit source and
filters…" doesn't change the upload-date rule: the source edit page has no upload-date field
(`round/sourceEdit.scala.html`), and its preview POST keeps the stored rule whatever is posted
(`RoundSourcePreviewController.validated`: `edit.round.copy(uploadWindow = stored.uploadWindow)`).
Changing it after distribution is R4 PR C (later, the workflow review's Q5). I1's
`RoundEditState.uploadDates` is `Editable` for a new round and a re-apply, else
`Locked(RoundEditState.UploadLockedKey)`, the key `round.upload.locked` ("Chosen when the round is
created, and changed with "Re-apply filters" while it is held in review. It can't be changed once the
round is distributed."). So on a distributed round the upload-dates row shows its rule and, under it,
that key's text as the row's lock reason (the form's locked-reason look, `wlx-locked-reason` with
the lock icon), while the Files group keeps **Edit source and filters…** (or its half-applied or
juror reason) for the other settings. In setup the row has no reason: the group's **Edit** (the
form's re-apply) changes it. Any other row the group's link can't change gets the same treatment:
its `RoundEditState` lock's text under the row.

A setting that doesn't apply (the worst mark of a yes/no round) is left out; one at its default
reads "none" or the form's default label ("No filter"). Values use the form's labels (so the guide's
bold labels and P3's label check match) and `RoundChangeText.value` for codes. The page shows no
votes and no vote-derived counts.

**Entry points (Q5 [user]):**

- **Rounds page:** the row's round **name opens Round info** (in place of the statistics, which the
  cleanup makes it open); the pencil stays **Edit round** → the form. The Rounds page is for admins
  and root, so this is their way in.
- **Statistics:** a **Round info** link beside the cleanup's **Edit round N**, for every viewer
  (organizers' way in: the navbar's **Statistics**, then Round info).
- **Review page:** **Round info** beside its **Edit** link.
- **Round form:** **Round info** in its heading.
- The navbar's **Statistics** stays as it is (the maintainer: "until we decide otherwise").

**The form keeps everything (Q6 [user]):** its locked fields, its Jurors panel with the embedded
jurors table (finding 6), and its tools at the bottom (Q7 [user]).

**The link into the form** opens its section: `?section=files` (or `rating`, `details`) opens that
collapsible on the server (its `open` flag) and the URL's `#heading…` scrolls to it; no new script.
A field outside the collapsibles takes its wrapper's id alone (`#excludeCoi_field`).

**One computation of the locks:** the state now computed in `roundFormView` moves into one function
(`RoundEditState.of(user, round, rounds)`), which both the form and the page call, so the page never
offers a change the form would refuse, nor the other way round.

**Guard:** a spec that each `RoundChanges.Fields` setting is either a row of the page or on a short
list of those left out with a reason (`active`, `status` are the head's status; `halfStar` not shown),
so a new setting can't be added to the form and forgotten here.

**Routes and authorization:**

```
# a round's info, read only (round info plan): its contest's admins, organizers and root; the Edit links for its admins and root
GET  /admin/rounds/:id/info   @controllers.RoundInfoController.page(id: Long)
```

- `withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true))`; signed out:
  the login page (`SignedOutSpec` covers the route by itself).
- No round: 404 (`error.round.not.found`), never a `.get`. Then `Secured.inContest(sessionUser,
  round.contestId)` and `canViewOrgInfo(round)`, else `onUnAuthorized` with
  `Secured.Denial.round(round, ADMIN_ROLES ++ ORG_COM_ROLES)` (the 403 page, logged on
  `security.authz`), exactly as `roundStat`. A GET page: `Secured.switchingContest`.
- The links: **Edit**, **Edit round** and the jurors form only for `Secured.administersRound`; the
  source edit by `RoundSourcePreviewController.sourceEditState` (Offered, HalfApplied, Juror); jurors
  per file by `RoundQuorumController.mayPreview` (organizers get the read-only preview, as on the
  statistics).
- No POST: the page changes nothing, so no CSRF form. Edits keep their own routes and checks.
- Negative tests: another contest's admin, an organizer of another contest, a juror of the contest,
  an inactive membership (no role, auditor), a series admin without reach, signed out, a missing
  round; positive: root, an admin, an organizer (no Edit links), an admin who is a juror of the open
  round (the source's reason, no "Change…"). The Rounds page's name link: its target checked as
  the row's links are today (`RoundsFilterSpec`, `RoundTrackSpec`), the filter kept.

**Help links (D3):** the page heading gets the new topic `round-info`; each row its form field's
topic (`tracks`, `round-directions`, `coordinator-note`, `round-deadline`, `score-rule`,
`worst-mark`, `criteria`, `file-source`, `categories`, `leave-out-rounds`, `upload-dates`,
`files-to-contest`, `leave-out-conflicts`, `jurors-per-file`); the round name stays without (D3's
exception). The topics P3 adds (`rating-type`, `previous-rounds`, `selected-by`, `media-type`,
`regions`, `min-size`, `special-nomination`) go on the info page's rows in P3, as on the form's.

**Docs:** a guide section in `rounds.md`, `<a id="o-round-info"></a>` "A round's info page", read by
admins and organizers, listed in both contents pages; `rounds.md`'s rounds list section (the name now
opens Round info); "Changing a round" (`round-create.md`, `#a-edit-round`: from Round info or the
pencil); `statistics.md` (the Round info link); a story in `docs/testing/stories.md`; shots in P4.

## 6. Options considered

Kept for the record; the maintainer chose A (Q1).

- **(A) a read-only page,** grouped like the form, per-group Edit links; the form keeps editing.
  Effort L (about 4–6 days with tests and docs, two PRs); risk low to moderate (a new read-only
  route with the statistics' check; the refactor touches `roundFormView`). **Chosen**, as Round info.
- **(B) a "Settings" section on the statistics page:** M–L; the statistics page is loaded most, the
  section adds about ten reads per view, and mixes watching the round with configuring it. The
  maintainer's Q5 answer points the same way: "Statistics may give an overwhelming amount of
  information and buttons."
- **(C) a view mode of the form with an Edit toggle:** L; high risk (the form's new, edit and
  re-apply states doubled; disabled controls hard to read; organizers let into the form route).
- **(D) the change log's table** (`RoundChanges.values` through `RoundChangeText`): S–M; no groups,
  no Edit links, round ids, the change log's labels.
- **Left out:** the review page as the settings page (it is the files page and step 2 of the setup);
  the pencil opening the info page (the pencil stays **Edit round**, Q5).

## 7. Work order for 26.11.18

**Q2 [user]: in 26.11.18.** The tag also waits for Round info; P3 and P4 include it. Two PRs,
one theme each:

| PR | What | Starts after | Size |
|---|---|---|---|
| **I1** shared lock state | `RoundEditState.of`, extracted from `roundFormView`; the form unchanged (its specs cover it) | now (the G groups that touch `roundFormView`, G1, G2, G6, G8, G9, have merged) | M (about a day) |
| **I2** Round info | the route, controller, template and messages (four languages); the links (Rounds page name, statistics, review page, form); the `section` opening of the form; the guard spec and the negative authorization tests; the guide section (§5 Docs), the `HelpLinks` row `round-info` and the rows' existing topics, the story, a changelog fragment | I1 and the rounds-page cleanup merged (both edit `rounds.scala.html` and `roundStat.scala.html`; the cleanup makes the name open the statistics, I2 points it to Round info) | L (3–4 days) |

The release's order (docs plan #265 §5, workflow review #266 "Order") with I1 and I2 in it:

1. **Now, in parallel:** I1; the rounds-page cleanup; docs P1, P2a and P4's preparation as planned;
   the remaining G groups.
2. **After I1 and the cleanup:** I2. Its guide text lives in `rounds.md`, `round-create.md` and
   `statistics.md`, not in `round-files.md`, so it doesn't wait for P2b's split, nor P2b for it.
3. **P2b** as planned (after #263, G4, G9). It grows only if a moved section links Round info
   (minutes).
4. **W1, then W2, then W3** after P2a, P2b **and I2**, so that the wording PRs reword I2's new
   messages and guide text with the rest (I2 is written in the decided words already: Pause/Resume,
   "files", "раунд"). They grow a little: the info page's labels are the form's keys, so mostly no
   new strings; its own `round.info.*` keys and guide section are in their scope.
5. **P3** after W3: its §4.3 topics go on the info page's rows too, its label check covers the info
   page, and `round-info` is checked like the others. P3 grows by about a quarter to half a day.
6. **P4** last: new shots of Round info (an organizer's page without Edit links; an admin's Files
   group with its **Edit source and filters…** link, from the docs fixture's distributed round); the
   Rounds page shot needs nothing new (the name link looks the same). P4 grows by about half a day.
7. **The tag.**

The tag now waits for one more batch (I1, I2: about 4–5 days with review) in front of W1 and P3.

**The 26.11.18 docs plan** (`docs/plans/2026-11-30-release-26-11-18-docs.md`, on #265's branch)
should get a line naming Round info: in its §5 work order (I2 before W1–W3 and P3), §4.3 (the info
page's rows take the same topics, plus `round-info`) and §3.2 (its shots). That is #265's to edit;
this plan doesn't change it.

## 8. Build notes

- Read `docs/security/secure-coding.md` §9, §12 first; review with the security and UI checklists;
  run `testOnly security.*`. The template work consults the Modern Web Guidance skill and ends its
  PR with the skill's note.
- Layout: groups as `<section>` with `<h2>`, rows as a description list (`dl.row`, as
  `round/applyForm`), the Edit link in the group's heading row; the head's links as the statistics
  page's buttons.
- Messages: the page title, group headings and link labels (`round.info.*`), in all four
  `conf/messages.*`; values reuse existing keys.
- Docs in the same PR (docs/README.md §3): the guide section and its anchor, `views.HelpLinks` and
  `HelpLinksSpec`, the story; the shots come with P4.

## Decisions

All by the maintainer, 2026-12-01.

- **Q1 [user]:** (a) A, the read-only page, grouped like the form, with per-group Edit links; the form keeps editing.
- **Q2 [user]:** (b) in 26.11.18 (against this plan's recommendation of after the tag): the tag also waits for it; P3 and P4 include it (§7).
- **Q3 [user]:** (a) root and the contest's admins and organizers see it; the Edit links for admins and root only; jurors and inactive memberships get the 403 page.
- **Q4 [user]:** (a) the auditor role is unchanged: no access.
- **Q5 [user]:** the maintainer's own answer, none of the options as offered: "Statistics may give an overwhelming amount of information and buttons. Maybe go to statistics from round info. Actually edit round now embeds stats, so we can do round info until we decide otherwise." The Rounds page row's name opens the round info page (not the statistics); the info page links to the statistics and to Edit; the pencil stays **Edit round**. The page is named **Round info** (this plan's proposal, §5). "Edit round embeds stats": the form's Jurors panel loads the statistics' jurors table, not the rest of the statistics page (§2, finding 6).
- **Q6 [user]:** (a) the form keeps everything, its locked fields included.
- **Q7 [user]:** (a) the image cache, the conflicts button and Check round images stay on the form.
- **Q8 [user]:** (b) one Edit link per group, to the place that changes it now, or the lock reason.
