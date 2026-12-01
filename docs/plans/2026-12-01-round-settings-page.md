# A read-only round settings page, separate from the edit form

**Status:** plan, 2026-12-01; draft PR. **No decision taken yet:** the open questions are in
[§8](#8-open-questions), one per decision. Nothing is built. Baseline: `master` at `2e8d3703` (#275);
the rounds-page change in progress on `fix/rounds-page-cleanup` (not merged); the docs plan for
26.11.18 (`docs/plans/2026-11-30-release-26-11-18-docs.md`, draft #265, decided D1–D8) and the
round-editing workflow review (`docs/plans/2026-11-30-round-editing-workflow-review.md`, draft #266,
work order G1–G10, W1–W3), both on their PRs' branches.

Marks: **[user]** decided by the maintainer; anything else is this plan's proposal.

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
   (`User.canViewOrgInfo`). Giving auditors access would be a role change of its own (§8, Q4).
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
   A settings page can name, for each group, the one place where it changes now.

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
| Leave out conflicts of interest | not shown (the conflicts page lists the conflicts) | form (saving it ticked disqualifies them, asked first) | while a change is half applied (`coiHeld`) |
| Jurors | statistics' jurors table | setup: jurors form; running: **Add juror**, **Reassign**; pause and resume on the statistics | — |
| Jurors per file | statistics line `round-quorum-line` (R5) | setup: jurors form; distributed: the jurors per file page (R5, **Change…**) | the form's field always on an existing round; no "Change…" for an admin who is a juror of the open round |
| Open or stopped, status | Rounds page, statistics | Rounds page's Start/Stop | held by a job (G7, #273) |

Not settings, but on the form today: **Add extra files** (a one-off action with its own "also add"
box), **Distribute new files** and **Also give out the N files waiting for a juror** (actions on
save), **Count new files**, and below the form the **local image cache**, the **Conflicts of interest
of this round** button and **Check round images**. The legacy `RoundLimits` are on no page.

## 4. Who may see and who may change

| Viewer | Statistics | Review page | Round form | Jurors form | Source edit | Jurors per file page |
|---|---|---|---|---|---|---|
| Root | yes | yes | yes | yes | yes | yes |
| Admin of the contest (also a series admin with reach, `derived = true`) | yes | yes | yes | yes | yes, unless a juror of the open round | yes, unless a juror of the open round |
| Organizer of the contest | yes | read only | **403** | 403 | 403 (the preview page read only) | read only (the preview's figures) |
| Juror of the contest | 403 | 403 | 403 | 403 | 403 | 403 |
| No role, board, auditor, staff (inactive membership) | 403 | 403 | 403 | 403 | 403 | 403 |
| Admin of another contest | 403 | 403 | 403 | 403 | 403 | 403 |

Each check runs as the user in the round's contest (`Secured.inContest`); only page GETs switch the
session's contest (`Secured.switchingContest`).

## 5. Options

### A. A read-only "Round settings" page; the form keeps editing

A page per round, `GET /admin/rounds/:id/settings`, grouped as the form is, each group with a value
per setting and, beside the group's heading, one link to the place that changes it now, or the lock
reason (§2, finding 5):

| Group | Rows | Its link |
|---|---|---|
| Round | name, track (its label, or "Automatic: X"), status (being set up, open, stopped) | **Edit** → the form |
| About the round | directions, coordinator note, deadline (`snippets.roundDetails`, `disclosure = false`) | **Edit** → the form, at the field |
| Files | source (`snippets.roundSource`), previous rounds (named, linked to their settings), vote filters and the cut, the filters, leave out files in rounds, upload dates (`UploadDates.rule`), also add to the contest's files, leave out conflicts of interest (with the conflicts page's link) | setup: **Edit** → the form's filters (re-apply); distributed: **Edit source and filters…**; else the reason (half applied, juror of the open round) |
| Rating | rating type, file score, worst mark, criteria (by name) | setup: **Edit** → the form or the jurors form; then the file score and the worst mark → the form; the type and criteria "locked: …" |
| Jurors | the number of jurors (the names stay on the statistics, with their state), jurors per file | setup: the jurors form; distributed: **Add juror**, **Change…** (jurors per file) |

A setting that doesn't apply (the worst mark of a yes/no round) is left out; one at its default
reads "none" or the form's default label ("No filter"). Values use the form's labels (so the guide's
bold labels and P3's label check match) and `RoundChangeText.value` for codes.

- **The link into the form** opens its section: `?section=files` (or `rating`, `details`) opens that
  collapsible on the server (its `open` flag) and the URL's `#heading…` scrolls to it; no new script.
- **Links to the page:** the statistics page ("Settings", next to the cleanup's **Edit round N**,
  for every viewer of the statistics), the review page (beside its **Edit** link), the round form's
  heading ("View settings"), and, if Q5 says so, the Rounds page.
- **One computation of the locks:** the state now computed in `roundFormView` moves into one function
  (`RoundEditState.of(user, round, rounds)`), which both the form and the page call, so the page never
  offers a change the form would refuse, nor the other way round.
- **Guard:** a spec that each `RoundChanges.Fields` setting is either a row of the page or on a short
  list of those left out with a reason (`active`, `status` are the status row; `halfStar` not shown),
  so a new setting can't be added to the form and forgotten here.

**Effort:** L, about 4–6 days with tests and docs: the shared lock state (M, a refactor the form's
specs cover), the controller, route and template (M), the section links into the form (S), messages
in four languages (S), tests (M: controller and view specs, the negative authorization cases, one
browser path), docs (M: guide section, help topics, one or two shots). Two PRs: the refactor, then
the page with its links and docs.

**Risk:** low to moderate. New read-only route: an authorization surface, but the same check as the
statistics page. The refactor touches `roundFormView` and the form, which the workflow review's G
groups (G1, G2, G5, G8, G9) all touch before the tag; after the tag they are quiet. The page shows no votes and no vote-derived counts.

**Help links (D3):** each row gets its form field's topic (`tracks`, `round-directions`,
`coordinator-note`, `round-deadline`, `score-rule`, `worst-mark`, `criteria`, `file-source`,
`categories`, `leave-out-rounds`, `upload-dates`, `files-to-contest`, `leave-out-conflicts`,
`jurors-per-file`, and P3's new `rating-type`, `previous-rounds`, `selected-by`, `media-type`,
`regions`, `min-size`, `special-nomination`); the round name stays without (D3's exception). One new
topic, `round-settings`, for the page heading. Built after P3, it adds one topic; built before, it
adds P3's missing ones itself.

**Docs (#265 P2–P4):** a new guide section (proposed `rounds.md`, `<a id="o-round-settings">`, read
by admins and organizers, listed in both contents pages); "Changing a round" (`round-create.md`,
`#a-edit-round`) says to open the settings, then **Edit**; `statistics.md` names the link; a story in
`docs/testing/stories.md`; one shot of the page (an organizer's, no Edit links) and perhaps one
admin crop of a group with its link. The form's shots planned in P4 stay valid.

**Rounds-page change:** fits as is. The cleanup's pencil stays **Edit round** → the form, the row's
name → the statistics; the settings page adds a "Settings" button beside the statistics page's
**Edit round N** (shown to organizers too, who get no Edit). It lands after the cleanup merges
(both edit `roundStat.scala.html`, and Q5's option b edits `rounds.scala.html`).

**Routes and authorization:**

```
# a round's settings, read only (this plan): its contest's admins, organizers and root; the Edit links for its admins and root
GET  /admin/rounds/:id/settings   @controllers.RoundSettingsController.page(id: Long)
```

- `withAuthOn(blocking)(rolePermission(RoundReviewController.ViewRoles, derived = true))`; signed out:
  the login page (`SignedOutSpec` covers the route by itself).
- No round: 404 (`error.round.not.found`), never a `.get`. Then `Secured.inContest(sessionUser,
  round.contestId)` and `canViewOrgInfo(round)`, else `onUnAuthorized` with
  `Secured.Denial.round(round, ADMIN_ROLES ++ ORG_COM_ROLES)` (the 403 page, logged on
  `security.authz`), exactly as `roundStat`. A GET page: `Secured.switchingContest`.
- The links: **Edit** and the jurors form only for `Secured.administersRound`; the source edit by
  `RoundSourcePreviewController.sourceEditState` (Offered, HalfApplied, Juror); jurors per file by
  `RoundQuorumController.mayPreview` (organizers get the read-only preview, as on the statistics).
- No POST: the page changes nothing, so no CSRF form. Edits keep their own routes and checks.
- Negative tests: another contest's admin, an organizer of another contest, a juror of the contest,
  an inactive membership (no role, auditor), a series admin without reach, signed out, a missing
  round; positive: root, an admin, an organizer (no Edit links), an admin who is a juror of the open
  round (the source's reason, no "Change…").

### B. A "Settings" section on the statistics page

The same groups and values as A, as a section (collapsed by default) of the statistics page, which
organizers and admins already reach from the navbar's **Statistics**. No new route.

- **Effort:** M to L, about 3–4 days (the same model and template as A, no route; the statistics
  page's specs grow).
- **Risk:** moderate. The statistics page is loaded most (the organizers' landing page); the summary
  adds about ten reads per view (the source summary, the lock states, the conflicts counts), or a
  script that loads it on opening. It mixes watching the round with configuring it, and the page
  already carries the jurors table, the links and two change lists. The "Jurors per file" and "File
  score" lines would show twice unless moved into the section.
- **Help links:** the rows' topics as in A, plus one for the section
  (`statistics.md#o-round-settings`).
- **Docs:** a section in `statistics.md`; P4's `organizer-round-statistics` shot changes (regenerated).
- **Rounds-page change:** none; the cleanup's **Edit round N** sits above the section.
- **Routes and authorization:** none new; the statistics' `canViewOrgInfo`, the links as in A.

### C. A view mode of the form, with an Edit toggle

The form opens with every field disabled and an **Edit** button that enables the editable ones
(a `?mode=edit` GET, to work without scripts).

- **Effort:** L, about 5–7 days.
- **Risk:** high. The form is the most changed template of the release (the G groups G1, G2, G5, G8, G9 all touch it), and has
  new, edit and re-apply states; a view mode doubles them. Disabled controls are hard to read
  (greyed, collapsed sections closed, multi-selects as boxes, the cut list loaded by script) and
  are skipped by the keyboard, so it doesn't answer "difficult to see the settings themselves", and
  a form still suggests unfinished work. For organizers to use it, `editRound` would have to admit
  them, and every admin-only part of the page (job Retry and Cancel, the image cache and image check
  POSTs, the draft script, the conflicts counts' confirmation) be hidden for them: a wider
  authorization change than A's read-only route.
- **Help links:** the form's icons (complete after P3); nothing new.
- **Docs:** "Changing a round" rewritten around the toggle; P4's form shots
  (`admin-round-form-top` and the filter crops) need a prepare step that presses **Edit**.
- **Rounds-page change:** the pencil would open the view mode, not an edit (its "Edit round" label
  then says too much).
- **Routes and authorization:** `editRound` widened to `ViewRoles` with `administersRound` for the
  edit mode; `saveRound` unchanged.

### D. The change log's table as the page (a quick interim)

A page or a statistics disclosure that lists `RoundChanges.values(round)` through
`RoundChangeText.label`/`value`, in `RoundChanges.Fields` order: every logged setting, its value, in
the change log's words.

- **Effort:** S to M, about 1–1.5 days.
- **Risk:** low; always in step with the change log (one formatter).
- **Weak result:** no groups and no Edit links or lock reasons; previous rounds and left-out rounds as
  ids (a mapping to names is extra work); region codes; the change log's labels, which differ from
  the form's in places ("Minimum file size (MB)"), so P3's label check would need a second label map.
- **Help links, docs, routes:** a smaller A; one help topic per row through a field → topic map.

### Considered and left out

- **The review page as the settings page:** it already shows the source, the upload rule and the
  directions, but it is the files page (tabs by status, a pager, the large view); its head is crowded
  and it is step 2 of the setup, which says "not finished" as the form does.
- **The pencil opening the settings page** (settings first, Edit from there): Q5's option c; it
  undoes the cleanup's decision of 2026-12-01 (the pencil is **Edit round**), so it is a question,
  not a default.

## 6. Recommendation

**A**, in two PRs (the shared lock state, then the page with its links, help topics and docs), **after
the 26.11.18 tag**, as the first round-pages batch of the next release:

- It answers both halves of the request: a page that only shows, so a visit no longer looks like an
  unfinished setup, and values written out in groups instead of greyed controls.
- It gives organizers the settings for the first time, with no change to who may edit.
- It costs the help links one topic and the guide one section once P3 is in; built before P3 it would
  have to add P3's missing topics itself and put a new page into P3's and P4's scope.
- The form keeps working as it does; what to drop from it later is a separate question (Q6).

B is the fallback if a new page is unwanted; C is not recommended; D only if something is wanted
before A can be built, and then it should still not enter 26.11.18 (below).

## 7. Release fit

The 26.11.18 tag waits for the docs plan's P2b, P3 and P4 and the wording PRs W1–W3 (and the G
groups of #266). Any of A–D in 26.11.18 would:

- add a page (or section) whose settings each need a help icon (D3), so P3 grows, and P3 can only
  place them once the page has merged;
- add a guide section (P2b's round pages) and a shot (P4's final regeneration);
- add messages in four languages, which W1–W3 reword, so it would have to merge before them or follow
  their words;
- need its own review and its negative authorization tests.

That puts A's 4–6 days, plus review, in front of P3, so the tag would wait about one more batch.
After the tag none of this touches the release: the page's PR carries its own guide section, help
topics and shot (D6: a UI PR regenerates its pages' shots, or lists them for the release step).

## 8. Open questions

One decision each; the recommendation is this plan's, the choice the maintainer's.

**Q1. Which design?**
- (a) A: a read-only settings page, grouped like the form, with per-group Edit links; the form keeps editing.
- (b) B: a Settings section on the statistics page.
- (c) C: a view mode of the form with an Edit toggle.
- (d) D: the change log's settings table as an interim page.
- *Recommended: (a).* It shows the settings as text, gives organizers access without widening any
  edit permission, and leaves the form as it is.

**Q2. In 26.11.18 or after it?**
- (a) After the 26.11.18 tag, as the first round-pages batch of the next release.
- (b) In 26.11.18: the tag then also waits for this page, and P3 and P4 include it.
- *Recommended: (a).* The tag already waits for P2b, P3, P4 and W1–W3; this would add about one batch
  in front of P3, and after P3 the page needs one new help topic instead of many.

**Q3. Who sees the settings page?**
- (a) Root and the contest's admins and organizers (`canViewOrgInfo`), the Edit links for admins and
  root only; jurors and inactive memberships get the 403 page, as on the statistics.
- (b) Admins and root only (organizers keep seeing no settings).
- *Recommended: (a).* Organizers watch the rounds read only; the settings explain what they watch,
  and the statistics already show them some of them.

**Q4. Should auditors see it?**
- (a) No: `auditor` stays a role without access, as `board` and `staff` (this plan changes no role).
- (b) Yes: a separate security change, giving the auditor role read access to round settings (and
  deciding which other read-only pages it opens), with its own negative tests and register entry.
- *Recommended: (a)* for this plan; (b), if wanted, as its own plan, since today the role grants
  nothing anywhere.

**Q5. How do the Rounds page's rows reach the settings?**
- (a) Not directly: the row stays as the cleanup makes it (name → statistics, pencil → **Edit
  round**); the statistics and review pages and the form link to the settings.
- (b) A third link per row: a "Settings of round N" icon button beside the pencil.
- (c) The pencil opens the settings page (relabelled), and **Edit** is on that page.
- *Recommended: (a).* The cleanup's row was decided today; one click from the statistics is enough,
  and (b) adds a third control to every row. (c) reverses the pencil decision.

**Q6. What does the form keep once the page exists?**
- (a) Everything as now: the locked fields stay visible on the form (context while editing).
- (b) Only what can be changed: the locked fields leave the form, each replaced by one line linking to
  the settings page.
- *Recommended: (a)* for this step (nothing removed unasked); (b) can follow as its own change once
  the page has been used.

**Q7. Where do the form's tools go: the local image cache, Conflicts of interest of this round, and
Check round images?**
- (a) They stay at the bottom of the form.
- (b) They move to the settings page (for admins), off the form.
- (c) They move to the statistics page (for admins).
- *Recommended: (a)* for this step; the settings page links the conflicts page (organizers may open
  it) but takes no actions. Moving them is a separate, small change if wanted.

**Q8. How fine are the Edit links?**
- (a) One **Edit round** button for the page (the whole form).
- (b) One link per group, each to the place that changes it now (the form's section, the jurors form,
  the source edit, **Add juror**, the jurors per file page), or the lock reason.
- (c) One link per setting.
- *Recommended: (b).* It tells where each kind of change happens (four pages today) without
  repeating a link on every row.

## 9. Build notes (for when it is decided)

- Read `docs/security/secure-coding.md` §9, §12 first; review with the security and UI checklists;
  run `testOnly security.*`. The template work consults the Modern Web Guidance skill and ends its
  PR with the skill's note.
- Layout: the `main` layout with the statistics' round tabs (`snippets.roundTabs`, the same filter),
  so a viewer can step through the rounds' settings; groups as `<section>` with `<h2>`, rows as a
  description list (`dl.row`, as `round/applyForm`), the Edit link in the group's heading row.
- Messages: the page title and group headings (`round.settings.*`), "Settings", "View settings", in
  all four `conf/messages.*`; values reuse existing keys.
- Docs in the same PR (docs/README.md §3): the guide section and its anchor, `views.HelpLinks` and
  `HelpLinksSpec`, the story, the shot and `images/README.md`; a changelog fragment.

## Decisions

None yet.
