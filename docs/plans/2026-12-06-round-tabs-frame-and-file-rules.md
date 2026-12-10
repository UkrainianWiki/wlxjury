# The round's four tabs as one page, "File rules" and the Rounds page's row (design D: the frame, steps 5 and 6): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** decided (2026-12-08): the maintainer took the recommendation of each question (A1 to A10, B1 to B9, C1
to C6). Built (2026-12-09): parts A to C ("As built" below, the clean-up in "As built: part C2"); what remains is
Part D, the polish.

**Goal:** A round's four tabs, File rules, Matching files, Jurors and voting and Statistics, read as one page: the bar
of rounds, the round's name, state, buttons and tabs in the same place, at the same width, on the same background and
under the same top bar on each tab, each tab's own tools inside the tab's area (part A). Then the round form becomes the
File rules tab and Round info goes (part B, design D's step 5), and the Rounds page's row becomes the round's name and
one menu of its tabs, with the clean-up of what nothing uses (part C, step 6). Part D lists what is left for a polish
pass.

**Tech Stack:** Play 3 and Twirl, Bootstrap 5.3.8, ScalikeJDBC, the `flow` module; specs2 with the test database, the
browser tests (Playwright). No new library, no migration.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §1, §3, §6 (steps 5 and 6), §7, §8 and §9 (items 1
to 5, 11, 12 and 13); `flow/src/main/scala/flow/models/DesignD.scala` (the pages `Info`, which is File rules, `Add` and
`Rounds`); the open points of [step 3](2026-12-05-round-menu-and-header.md) ("What this step leaves to later steps",
"As built: part 1" and "part 2"), of [step 4](2026-12-05-matching-files.md) (its three "As built" sections) and of
[step 2](2026-12-04-jurors-and-voting.md); `docs/ui/practices.md` §3.4, §3.6 and §3.7.

## Today

### Where the code differs from the first comparison of the four pages

Read at this branch's head (`4613cbdb`). The table of the pages below holds; these points correct or extend the first comparison (three containers, one bar of rounds, one grey page).

1. **The widths differ less at 1366 px than the table suggests.** In Bootstrap 5.3.8 `.container-xxl` has a
   `max-width` (1320 px) only from 1400 px wide; below that it is 100 % wide, exactly as `.container-fluid`. So at
   1366 px (design D's review width, §7) File rules, Matching files and Statistics start at the same left edge and are
   as wide. The three left edges show from 1400 px: at 1920 px File rules' header starts at x = 312 and is 1296 px wide,
   Matching files' and Statistics' at x = 12 and 1896 px wide (computed from Bootstrap's rules, without a scrollbar,
   not measured). Jurors and voting is narrower at every width from 768 px: its column is `col-md-10`, left-aligned
   in the row, not centred (about 1114 px at 1366, 1076 px at 1920).
2. **File rules' HTML is mis-nested.** In `app/views/editRound.scala.html` the `</div>` of the centred `col-md-8` and
   of its `row` (lines 525 and 527) are inside the body of `bs.form` (closed at line 528; `app/views/bs/form.scala.html`
   writes `<form>…body…</form>`). The browser closes the column and the row before the form, so the sections after the
   form, "Local image cache" and "Conflicts of interest" with its button, render at the container's full width, left
   of the form's column.
3. **Two pages have the bar of rounds, not one:** Statistics (`roundStat.scala.html`, `#round-stat-rounds`) and Round
   info (`roundInfo.scala.html`, `#round-info-rounds`), each with the Status, Type, Track and Order menus in the top
   bar and a sticky top bar.
4. **Matching files' grey is the whole page,** header, tabs and the head's lines included (`main(gallery = true)` puts
   `class="gallery"` on `body`; `main.css` `body.gallery`). The tables of its Disqualified and List lines tabs are made
   transparent to sit on it (`main.css`, `#round-files-dq .table, #round-files-lines .table`, step 4's fix W11), and in
   light mode links on it get a darker blue for contrast (`codex-theme.css`, `[data-bs-theme=light] body.gallery`).
5. **The top bar differs from its first item on.** `navbar.scala.html` shows the pages as inline links from 1280 px
   (`pageLinks(inline)`, `.wlx-nav-pages-inline`) only on a bar with no filters, order or pager on a page that is not a
   gallery: File rules and Jurors and voting. Matching files (a gallery) and Statistics (its filter menus) show the
   folded Pages menu. Statistics alone has the page's help after it (`#nav-page-help`, for a path that starts with
   `/roundstat`).
6. **The current tab's mark changes its width.** `.wlx-setup-current` (main.css) sets `font-weight: 600`, so the
   current tab is wider than the same tab elsewhere, and the tabs after it move by a few pixels from tab to tab.
7. **§9, 11 is not built.** Design D's §6 row 5 says a new round's default "Use contest upload dates" was "built
   earlier as a small fix". It was not: `EditRound.UploadChoice` defaults to `UploadWindow.NoRule`
   (`app/controllers/EditRound.scala`), which `round/edit/uploadDates` shows. Part B builds it (task B8).
8. **Design D's model is behind the build in three places.** Its File rules page (`DesignD.Info`) names the route
   `RoundInfoController.page` and lists `criteria-catalogue` for a round given out, though the criteria are on Jurors
   and voting's Rating section since step 2, part 3 (`AsBuilt` says so at the round form). Its menu has no `on`, so in
   design D a preview has no header menu; as built (step 3, part 2) it has, which is where two findings come from
   (below). Its `round-form-save` is "the section of the name, track and conflicts of interest", while §9, 12 puts the
   conflicts of interest in the section of the rules that choose the files (question B2).
9. **Design D says two things about the Rounds row.** §2 carries in "The Rounds page links Jurors and voting and the
   file rules of a round given out, one click from the list" (`DesignD.Rounds`: `round-jurors-link`,
   `round-source-link`); §9, 1 decided one popup menu of the four tabs, which is two clicks (question C2).
10. **`RoundOrigin` does more than a way back.** §6 row 6 says it is "kept only for the preview". Today it is also the
    landing of every POST pressed on a page: the header's buttons (`RoundOrigin.landing`), Pause/Resume, the image
    cache's form, root's repair; and it carries the Rounds filter (`RoundOrigin.filterOf`). It can lose its Back role,
    not its landing role (question C4).

### The pages, verified and extended

| Page | Template | Layout | Container | Header and tabs | Above the header | Background | Top bar |
|---|---|---|---|---|---|---|---|
| File rules (admins) | `editRound.scala.html` | `mainAdmin` | `container-xxl pb-4` | the container's width; under it `#round-rules-help`, then `.row.justify-content-center > .col-md-8` with the form; image cache and conflicts at full width (point 2) | nothing | the page's | Pages as inline links from 1280 px; not sticky |
| File rules (organizers): Round info | `roundInfo.scala.html` | `main`, `stickyBar` | `container-fluid` | full width; content `.wlx-round-info` full width | the bar of rounds | the page's | Pages menu, Status, Type, Track, Order; sticky |
| Matching files | `contestFiles.scala.html` with `roundReviewHead.scala.html` | `main`, `gallery = true`, `stickyBar` | `container-fluid` | full width, in `#contest-files-head > #round-review`; `#round-files-help` only while set up | nothing | grey, whole page | Pages menu, place menu (not on Disqualified, List lines), pager (the lines' own on List lines, none on Disqualified); sticky |
| Jurors and voting | `round/jurorsForm.scala.html` | `mainAdmin` | `container-xxl pb-4` | in `.row > .col-md-10#round-jurors`, left-aligned; `#round-jurors-help` under it | nothing | the page's | Pages as inline links from 1280 px; not sticky |
| Statistics | `roundStat.scala.html` | `main`, `stickyBar` | `container-fluid` | full width; no help line | the bar of rounds (`snippets/roundTabs`), `#rounds-filter-none` when nothing matches | the page's | Pages menu with the page's help, Status, Type, Track, Order; sticky |
| Edit source and filters… | `round/sourceEdit.scala.html` | `mainAdmin` | `container-xxl pb-4` | the container's width, then a centred `col-md-8` | nothing | the page's | Pages as inline links; not sticky |
| A preview of a file change | `round/sourcePreview.scala.html` | `mainAdmin`, `stickyBar` | `container-xxl pb-4` | the container's width, its Back under it | nothing | the page's | Pages menu, its pager; sticky |
| Add round | `editRound.scala.html`, `RoundHeader.forNewRound` | `mainAdmin` | `container-xxl pb-4` | as File rules, "Add round" and three steps | nothing | the page's | as File rules |

Every one renders the header with `views.html.round.menu` from a `controllers.RoundHeader` its controller builds
(`RoundHeader.of` or `load`; `RoundController.formHeader` for the form). The navbar is outside the container on all,
full window width.

### What steps 5 and 6 find in the code

- **The round form** (`RoundController.editRound` → `roundForm` → `roundFormView`, template `editRound`) is one form
  posted to `POST /admin/rounds/save` (`saveRound` → `bindAndSave`, about 500 lines). What it shows depends on
  `RoundEditState` (`settingUp`, `givenOut`, the locks `filters`, `uploadDates`, `excludeCoi`, `rates`, …), not on
  `flow.RoundActions`. Its parts: name; track; the source (`round/edit/sourceChoice`, while set up) or the source line
  with "Edit source and filters…" (given out, `round/sourceEditNote`); the filters (`round/edit/imageFiltering`, locked
  once given out); the upload dates (`round/edit/uploadDates`, read only once given out); "Leave out conflicts of
  interest" (asked first when it would disqualify files); "Add extra files" (a list and its two boxes); for a round not
  set up, the jurors per file (locked, or `round/edit/quorumChange`), "Distribute new files", "Also give out the N
  waiting files", "Count new files"; for a round given out, two lines pointing to Jurors and voting's texts and Rating
  (`#round-form-texts-link`, `#round-form-rating-link`); for a round neither set up nor given out (its creation failed,
  was cancelled or did not finish), the texts, the rating, the file score, the worst mark and the criteria as fields;
  then Save (or "Save and find matching files", "Re-apply filters"), Cancel and Reset; after the form, the local image
  cache and the link to the Disqualified tab.
- **Cancel and Save follow `from`** (`RoundOrigin.back(req).without(Form)`; `bindAndSave`'s `toOrigin`). The header's
  File rules tab passes the page it is on; a header button pressed on the form lands on the form without the form's
  own `from` (step 3's open point); from Matching files' other tabs the form returns to its first tab (step 4, part 2,
  review C6).
- **The address** is `GET /admin/rounds/edit?id=…&contestId=…` for an existing round and without `id` for a new one,
  one route (`conf/routes` line 152); about fifteen places build it (`RoundHeader.url`, `RoundOrigin`, `rounds`,
  `roundInfo`, `contestHealth`, `series/reuseContest`, `ImageController`, `ErrorHandler`, …).
- **"Edit source and filters…"** (`RoundSourcePreviewController.edit`, `round/sourceEdit`) is the form's source and
  filters posted to `preview`; the preview keeps the stored upload window whatever is posted
  (`RoundSourcePreviewController.validated`: `edit.round.copy(uploadWindow = stored.uploadWindow)`).
- **Round info** (`RoundInfoController.page`, `RoundInfo.load`, `views.RoundInfoRows`) shows the round's settings read
  only in six groups, each with an Edit link or the lock's reason: Round (name, track), About (directions, coordinator
  note, deadline), Files (the files by status, the source, the previous rounds and their vote filters, the cut, the
  filters, "Leave out files in rounds", the upload dates, "Also add these files to the contest's files"), Conflicts
  ("Leave out conflicts of interest", a link to the Disqualified tab), Rating (vote type, file score, worst mark,
  criteria), Jurors (their number, the jurors per file). Above them the type's icon and word, Active or Inactive for
  a round frozen for another round's job or left frozen, and the track chip; the lineage links. For an organizer it is
  the File rules tab (`RoundHeader.originOf(Rules, administers = false)`), for an admin a page of that tab, reached by
  the Rounds row's "i" button.
- **The Rounds row** (`rounds.scala.html`): the name as text with the type icons, track chip, source line, deadline;
  an Actions column of four icon buttons (Round info, Statistics, the form, Jurors and voting once given out); the
  Active column with Start/Stop, or the setup's state and its next step ("Check the files", "Edit round N", "Next:
  jurors and voting"), or a job's hold; root's Release without the filter (`helper.form` with no `filterFields`).
- **The model's findings on today's pages: 33 and one accepted**
  (`flow/src/test/resources/flow/round-pages.findings.tsv`); design D: 0 and one accepted. Where each is expected to
  go (each PR lists the count as built):

| # | Finding | Goes with |
|---|---|---|
| 1 | A1 info: "Edit" opens Jurors and voting while it has nothing to do | B, part 1 (Round info goes) |
| 2, 3, 5 | B1 preview (×2), B1 srcedit: a link with this page's origin, its Back skips the page | B, parts 1 and 2 (File rules has no Back; the source edit goes) |
| 4 | B1 review, accepted (the lines tab of a proposed list) | stays |
| 6 | B2 info opened from a preview (organizer) | B, part 1 |
| 7, 9, 10, 11, 13 | B2 Jurors and voting, Matching files, Statistics opened from the source edit or Round info | B, parts 1 and 2 |
| 8, 12 | B2 Jurors and voting, Statistics opened from a preview | accepted in A (question A7) |
| 14, 15 | D1 form: two links to Jurors and voting, three to the source edit | B, parts 1 and 2 |
| 16 | D1 review: "Jurors and voting" and "Next: jurors and voting" while ready | C, part 2 (accepted as in design D) |
| 17 | D1 rounds: two links to File rules while unfinished | C, part 1 |
| 18, 19 | F1 add, form: the wait box's link to Rounds without the filter | B, part 1 |
| 20 | F1 form: the lineage links without the filter | B, part 1 |
| 21 | F1 rounds: Release without the filter | C, part 1 |
| 22 | F1 stat: the lineage links without the filter | D (polish) |
| 23, 24, 29 | N1 preview, review, stat: "File rules" opens "Round info" | B, part 1 |
| 25, 26, 27 | N1 rounds: "Check the files", "Edit round N" (×2) | C, part 1 |
| 28 | N1 rounds: "Info on round N" | B, part 1 |
| 30 | N2 preview: its way back is "Back to the preview" | D |
| 31 | N3 info: "File rules" names two pages | B, part 1 |
| 32 | O1 srcedit: "Preview the change" shown while a job holds the round | B, part 2 |
| 33, 34 | T1 add, form: the wait box opens Rounds in a new tab | B, part 1 (accepted: the form's typed values stay) |

## Decided

- **The maintainer, 2026-12-06:** (1) no release now: finish design D's steps 5 and 6, then polish; (2) the four tab
  pages differ too much to be seen as a tabbed set (different widths, different elements on top). Point 2 is a new
  requirement on design D and comes first, since steps 5 and 6 build into it.
- **Design D binds as decided** ([its plan](2026-12-04-round-pages-d.md)): the tabs and their order (§1); one way of
  editing, a section open or shown with its reason, each section's button saying what it does (§1); the addresses
  (§9, 3: File rules at `…/rounds/{id}/rules`, every page that goes redirects to its tab); the two bars, the bar of
  rounds above, the round's tabs in its header (§9, 2); the help lines under the tabs (§9, 4); root's buttons on the
  tab of what they fix (§9, 5); the Rounds row (§9, 1); the new round's upload-date default (§9, 11); File rules of a
  round given out holds the upload dates and the conflicts of interest (§9, 12); the source line links Matching files
  for every source (§9, 13, built). What D takes back is in its §8.
- **Retired addresses** (step 4's Global Constraints, the maintainer, 2026-12-05): each a GET of
  `controllers.RetiredRoundPages` in the block "RETIRED ROUND PAGES" of `conf/routes`, with the old page's check
  first, logged by its fixed name; when the set is deleted is the maintainer's (question C5).
- **The maintainer, 2026-12-09, for the clean-up (task C3):**
  - **D1. The combined save is removed.** No page has sent the conflicts-of-interest tick together with "Give out the
    files" in one save since part B2; its server path goes (the list is in "As built: part B2", "Open points"). A
    conflicts job an older build stored with that follow-up must still be read, shown and finished or retried, and an
    old change-log entry keeps its words. `RoundActionsParitySpec` holds "Give out the files" to the code that refuses
    it, for every phase, in place of the scan of `RoundService.distributeNewFiles`' source.
  - **D2. Matching files' "Edit source and filters…" is dropped** (a round given out; the File rules tab is on the same
    page). The preview's own link of that name, and the one in its refused-cut box, stay.

## Questions for the maintainer

**Decided, 2026-12-08:** the maintainer took the recommendation of each of the twenty-five ("go on with
recommended").

Each has a recommendation, and the tasks assume it.

### Part A, the frame

**A1. The width.** Today three containers (table above). Options: (a) one frame at the window's width on all four
tabs (`main`'s `container-fluid`, 12 px on each side), the gallery, the tables and the statistics' table at the frame's
width, and the forms (File rules' fields, Jurors and voting's sections with fields) in a column of
`max-inline-size: 60rem` (960 px) that starts at the frame's left edge, not centred; (b) everything in
`container-xxl`: from 1400 px wide, 1320 px centred, the gallery included, which `docs/ui/practices.md` §3.4 keeps at
the full width; (c) the frame in `container-xxl` and the gallery at full width under it (the gallery's left edge then
differs from the header's). **Recommended: (a).** A centred form under a left-aligned header would move the content's
left edge from tab to tab again. Jurors and voting's jurors table, the statistics' table in `roundStatTable`, takes the
frame's width; its sections with fields take the form column. (Tasks A1, A2.)

**A2. The bar of rounds.** Options: (a) on all four tabs, above the header, with its Status, Type, Track and Order menus
in the top bar on all four; each round's link opens the same tab of that round (Matching files at its first tab, no
page or place), and a filter item opens this round if the filter keeps it, else the first round it keeps
(`RoundsFilter.statRound`, as on Statistics); (b) on none: the Rounds page lists the rounds; (c) as today, Statistics
and Round info only. **Recommended: (a):** design D keeps the bar above (§9, 2), and only a bar on every tab leaves the
header in the same place. A juror never sees a tab; an organizer has no Jurors and voting, so its bar is never theirs.
Jurors and voting of a round being set up shows its "not yet" page, as its tab's address does today (step 3's parity
spec). Each tab reads the contest's rounds already (`RoundController.roundForm`; `RoundReviewController`'s review page for
its lineage links and `jurorsView`; `roundStat`); the bar adds the contest's lineage where a page does not read it. (Task A1.)

**A3. Each tab's own tools.** Today only Matching files has some: the place menu (region, country) and the pager, in
the top bar. Options: (a) a row under the tabs, `nav#round-tools.wlx-round-tools`, in the same place on every tab and
absent where a tab has no tools (today: File rules, Jurors and voting, Statistics, Matching files' Disqualified tab), so
that the top bar is the same on all four; (b) keep them in the top bar, after the bar of rounds' menus. **Recommended:
(a).** With (b) the top bar of Matching files wraps sooner than the others (more items, the longest words in Ukrainian
and French), and the header then sits lower on that tab only. The cost of (a): the place menu and the pager are rendered
outside `navbar.scala.html` (the row is a `.navbar` too, so `menu-fit.js`, which acts inside `.navbar`, keeps working),
and the row is sticky (question A4). The contest's own files page (the same template without a round) keeps its tools in
the top bar. Not an ARIA toolbar: the `toolbar` guide of the Modern Web Guidance is for "controls that act on something
else" with one tab stop and arrow keys; these are menus and links in the tab order. (Tasks A1, A3.)

**A4. What sticks.** Today the top bar sticks on Matching files and Statistics, not on the two forms
(`docs/ui/practices.md` §3.6: "Not in the large views, nor on forms"). Options: (a) the top bar on all four, and under it
the tools row where a tab has one, from 576 px as today; the bar of rounds, the header and the tabs scroll away; (b) the
top bar, the header and the tabs: on a 768 px high window that is about a quarter of it, and a header that compacts when
stuck needs scroll-state queries (the `state-aware-sticky-headers` guide: Chrome 144 only, outside the floor) or a
script; (c) none. **Recommended: (a),** §3.6 changed to say so. `topbar.js` measures the navbar only
(`body > nav.navbar`); it then also measures the tools row: `--wlx-topbar-height` stays the navbar's (the row's `top`),
and a new `--wlx-sticky-height` (navbar and row) is the root's `scroll-padding-top`, so that a focused element or a
fragment's target lands below both (WCAG 2.4.11; the guide: "set the value to be equal or greater than the sticky
element's height"). (Task A3.)

**A5. The background.** Options: (a) the gallery's grey only behind the tiles, a panel `.wlx-image-panel` around
Matching files' `#gallery` on its In the round and Deleted tabs; the top bar, the bar of rounds, the header, the tabs,
the head's lines and the two tabs' tables on the page's colour, as on the other tabs; (b) no grey on Matching files;
(c) as today. **Recommended: (a):** photos stay on the neutral grey (§3.2), the frame looks the same on every tab. The
W11 rule that made the tables transparent goes (they then look as the statistics' table does), and the light mode's
darker link colour applies inside the panel (`codex-theme.css`). The contest's own files page keeps `body.gallery`.
(Task A2.)

**A6. One frame template.** Options: (a) a new `round/frame.scala.html` inside `main`, from one value
`controllers.RoundFrame` that each tab's controller builds, rendering the bar of rounds, the header, the tab's help line,
the tools row, then the tab's content in its width; File rules and Jurors and voting move from `mainAdmin` to `main`;
(b) a layout of its own calling `layout` and the navbar (a second copy of `main`'s scripts); (c) `mainAdmin` for all
(it has no pager, place menu or gallery scripts). **Recommended: (a).** What each page stops rendering: Statistics its
`snippets.roundTabs`, `#rounds-filter-none` and `round/menu`; the form its `round/menu`, `#round-rules-help` and the
centred row; Jurors and voting its `.row > .col-md-10` wrapper, `round/menu` and `#round-jurors-help`;
`roundReviewHead` its `round/menu` and `#round-files-help`, and `contestFiles` its pager and place menu in the top bar
(for a round) and `gallery = true` (for a round). `main` gets no frame logic: `RoundFrame` passes it what it passes
today (title, `roundFilter`, `stickyBar`). (Tasks A1, A2.)

**A7. The pages of a tab that remain.** After step 5 these are a preview (it stays, design D §3) and, until then, "Edit
source and filters…" and Round info. Options: (a) in the frame, without the bar of rounds: the header and tabs at the
frame's left edge and width, their tab marked as today, their own name as `h2`; (b) with the bar too (a round's link
there would open which page?); (c) the header without the tabs, as design D's model has it (no `on`). **Recommended:
(a).** The two B2 findings of a preview (Jurors and voting and Statistics opened from it have no link back) are then
accepted in the model with the reason "a preview is reopened from Matching files' line of the latest change; the tabs
link no preview". Round info and the source edit get the frame in part A only if step 5 does not follow in the same
release; recommended: they do not (part B removes them). (Task A2.)

**A8. The help line under the tabs.** Today File rules, Jurors and voting and (while set up) Matching files have one,
each its own id; Statistics has its help in the top bar. **Recommended:** the frame renders one line on every tab,
`p.form-text#round-tab-help`, the tab's words and its help topic: File rules "Which files this round takes"
(`round.rules.help`, `edit-round`, a new round `create-round`); Matching files while set up "Check the matching files,
then go on to the jurors" (`round.files.help.setup`), else a new line "The round's files, by their status"
(`round.files.help`), topic `review`; Jurors and voting `round.jurors.help` (`jurors-and-voting`, or `round-jurors`
before it is given out); Statistics a new line "The votes of each juror and the totals" (`round.stat.help`), topic
`statistics`, which leaves the top bar. New words go through translation review. (Task A1.)

**A9. The current tab's mark.** **Recommended:** the current tab keeps its 2 px underline and `aria-current`, and loses
`font-weight: 600`, so no tab changes width between tabs (the `tabs` guide: "Do not apply any styling that changes the
dimensions of the tab (… font-weight …)"; the `navbar` guide: not by colour alone). The tabs keep wrapping on a phone:
the menu is navigation (the `tabs` guide: "DO NOT use this or the WAI-ARIA tabs pattern for page navigation"), and a
scrolling row with fades needs scroll-driven animations, which Firefox 115 lacks. (Task A2.)

**A10. How it is checked.** A code review does not see a page's boxes. **Recommended:** a browser test,
`browser-test/tests/round-frame.spec.js`, that walks the four tabs of one round given out for an admin and the three of
an organizer, at 1920, 1366 and 390 px, and asserts on each tab: the same bounding box (x, y, width) of `#round-header`
and of `#round-header-menu`; the same computed `background-color` of `body` and of `#round-header`; the same list of the
top bar's item ids; the bar of rounds present; nothing wider than the window. Plus the guide's screenshots of the four
tabs at 1366 and 390 px, looked at side by side in the PR. (Task A4.)

### Part B, File rules (step 5)

**B1. The sections and their buttons.** Design D §1: "a section's button says what it does". **Recommended:** while the
round is set up (and for a new round), one form as today, sections under `h2` headings, one button: "Save and find
matching files" (new round), "Re-apply filters" (`round-form-reapply`), "Save" while its files are matched. Once given
out, four sections, each its own form: **Name and track** (Save, `round-form-save`); **Which files** (the source, the
filters, the previous rounds and the cut, "Leave out files in rounds", the upload dates, "Also add these files to the
contest's files": "Preview the change", posting to `RoundSourcePreviewController.preview`, `round-source-preview-submit`);
**Conflicts of interest** (B2); **New and extra files** ("Add extra files", "Distribute new files", "Also give out the N
waiting files", "Count new files": its button "Give out the files", a new action `round-new-files`). The three Save
forms post to `saveRound` with a `section` field and the save binds that section only, keeping the rest as stored. The
alternative: one Save form for name, track, conflicts and new files, and the Which files form under it (a smaller change
of the save, the conflicts then outside the files' section). (Tasks B3, B5.)

**B2. "Leave out conflicts of interest" of a round given out.** §9, 12 says it keeps its own way of applying (the
juror's files disqualified, votes kept, asked first) "from the same section" as the rules that choose the files;
`DesignD.Info`'s `round-form-save` puts it with the name and track. **Recommended:** its own form and Save at the end of
the Which files section, a new action `round-coi-save` (its locks today, `RoundEditState.excludeCoi`: a change half
applied, and, since #352, an admin who judges the open round, `round.own.votes.changes`), and `DesignD` changed to
say so. Since #352 the save queues the conflicts job on an open round too (the round is paused for its jurors
meanwhile); the open-round message `coi.disqualify.open` is gone. (Task B5.)

**B3. What leaves the round form.** **Recommended:** File rules holds only its sections (§1). The jurors per file, the
two pointers to Jurors and voting (findings 14) and, for a round whose creation failed, was cancelled or did not finish,
the texts, the rating, the file score, the worst mark and the criteria go: those rounds are found again or retried, and
once given out their rating changes on Jurors and voting until the first vote, their texts any time. The alternative is
Jurors and voting's Rating and Texts sections in those three phases (`flow.RoundActions` hides both there today). (Task
B3.)

**B4. An organizer's File rules.** Options: (a) the same page in read mode: each section as Round info's rows
(`views.RoundInfoRows`, the groups Round, Files and Conflicts), no form, no button; (b) the form with every field
disabled. **Recommended: (a),** and the same read mode for an admin's section that `RoundActions` refuses, with the
reason under the section's heading: one rendering of a locked section for everyone. Disabled fields leave the tab
order and read poorly. (Task B3.)

**B5. Round info's content: where each piece goes.** **Recommended:**

| Piece | After |
|---|---|
| Name, track | File rules, Name and track |
| Directions, coordinator note, deadline | Jurors and voting's texts (admins, as today); Statistics and Matching files show them already (`snippets.roundDetails`) |
| The files by status | Matching files' tab counts and its "N of the contest's M files match"; dropped |
| Source and every filter, the upload dates, "Also add to the contest's files" | File rules, Which files (fields or read rows) |
| Leave out conflicts of interest, link to the Disqualified tab | File rules, Conflicts of interest, with "N disqualified" to the tab (`round-info-files-dq-link` of `DesignD.Info`) |
| Rating: vote type, highest rate, file score, worst mark, criteria | Jurors and voting's Rating for admins; for organizers one new line on Statistics, `#round-stat-rating`, beside `#round-average-rule` (the alternative: a read-only Jurors and voting for organizers, step 3's question 1) |
| Jurors' number, jurors per file | Statistics (its table; `round/statActions`), Jurors and voting |
| Type's icon and word; Active or Inactive when frozen | the header's state line says Active or Inactive for `FrozenForOther` and `LeftFrozen` (`RoundHeader.stateOf`) |
| Lineage links | File rules (with the filter: finding 20), Statistics, Matching files |
| The bar of rounds and its menus | the frame (A2) |
| Per-group Edit links | gone: the sections are in place |
| The header's buttons (root's release and abandon) | File rules' header, origin `Rules` |

(Task B3.)

**B6. Addresses.** **Recommended:** `GET /admin/rounds/:id/rules` (File rules, everyone who opens Round info today);
`GET /admin/rounds/new?contestId=…` (Add round, with `topImages` and `submitToken`); retired, each to its place:
`/admin/rounds/edit` (with `id` to `…/rules`, `section` and the fragment kept by the browser; without `id` to
`…/rounds/new`, its token and `topImages` kept, so that Back to a saved new round's address still lands on the round),
`…/info` to `…/rules`, `…/source/edit` to `…/rules#round-rules-files`. (Tasks B2, B5.)

**B7. Cancel and the form's origin.** **Recommended:** File rules of an existing round has no Cancel and takes no
`from`: it is a tab; Save lands on File rules with its message, the header's buttons on File rules, a re-apply on
Matching files; Reset form stays. Add round keeps Cancel, to Rounds. This closes step 3's "a header button on the round
form forgets the form's origin" and step 4's "File rules opened from the Disqualified tab returns to the first tab".
(Task B2.)

**B8. An organizer while a round is set up.** Today they see steps 1 and 2 while the state says "step 3 of 3" (step 3's
open point). **Recommended:** step 3 shown as text with the reason "The contest's admins choose the jurors" (new key
`round.menu.jurors.admins`) in the setup's phases, hidden otherwise: a new `TabState.Text(key)` in `flow.RoundMenuRule`,
whose address the parity spec expects refused, unlike `NotYet`. (Task B1.)

**B9. Three PRs.** **Recommended:** part 1, the tab at its address for everyone, its sections open or in read mode by
`RoundActions`, Round info retired, the Rounds row's "i" gone and its links retargeted; part 2, the given-out sections
as their own forms, "Edit source and filters…" retired, the conflicts' own Save; part 3, the upload dates of a round
given out through the preview and apply (§9, 12) and the new round's default (§9, 11). Each releasable alone; none
released before step 6 (the maintainer's point 1).

### Part C, the Rounds row (step 6)

**C1. Where the round's name leads.** **Recommended:** while set up, to its current step by the model's `next`
(matching or no file matched: Matching files; a re-apply unfinished: File rules; ready: Jurors and voting); otherwise
Statistics, also for a creation that failed, was cancelled or did not finish. (Task C1.)

**C2. The menu of its tabs.** Options: (a) beside the name, a button "Tabs of round N" (a Bootstrap dropdown of links,
as the navbar's menus: no `role="menu"`, the `navbar` guide) listing the four tabs, numbered while set up, Jurors and
voting as text with its reason where `RoundMenuRule` says `NotYet`; the Actions column goes; (b) the menu and, for a
round given out, Jurors and voting and File rules as icon buttons too (§2's one click). **Recommended: (a),** §9, 1 being
the later answer; `DesignD.Rounds`' two links become the menu's items, and the model's click counts (`compare.md`) for
"change the jurors" and "change the source" rise by one, listed in the PR. (Task C1.)

**C3. The next step's words.** Findings 25 to 27: "Check the files" and "Edit round N" open pages named otherwise.
**Recommended:** "Next: matching files" (`round.next.files`) and, for a re-apply unfinished, "Next: file rules" (a new
key), as "Next: jurors and voting" already is. (Task C1.)

**C4. `RoundOrigin`.** **Recommended:** keep the landings (the header's buttons, Pause/Resume, the image cache, root's
repair), its values `Rounds`, `Stat`, `Review`, `Jurors` and `Rules` (renamed from `Form`); `Info` goes; its Back role
(`RoundOrigin.Back`, `key`) only for the preview; a bookmark's `from=info` or `from=form` is read as none. (Task C3.)

**C5. When the retired set is deleted.** Options: with step 6's release; a number of weeks after it in which the log
(`round.retired`) shows no use; never by date, only on the maintainer's word. **Recommended:** the maintainer reads the
log four weeks after the release that has step 6, and says. (No task; task C3 writes the date into
`RetiredRoundPages`' doc.)

**C6. Two PRs.** **Recommended:** part 1 the row; part 2 the clean-up. (Tasks C1 to C3.)

## Architecture

**The frame (A):** `controllers.RoundFrame` holds what is the same on every tab: the header (`RoundHeader`), the bar of
rounds (`views.RoundTabs` and its `RoundsFilterBar`), the tab's help line, the tab's tools, the content's width. Each
tab's controller builds it once, from the reads it has (the contest's rounds, the phase, the viewer), and passes it to
`views.html.round.frame`, which `main` wraps. The pages lose what the frame renders. The model does not change in A
(no link, button or target changes), except that the bar's links appear on three more pages: rows of their own.

**File rules (B):** the round form's GET moves to `…/rules` for everyone who opens Round info today. A new helper,
`controllers.RoundRulesPage` (as `RoundJurorsPage` for Jurors and voting), reads the phase, the viewer and the facts
once and asks `flow.RoundActions` for each section's action; the template renders each section open (the action
`Offered`), in read mode with the reason (`Refused`) or in read mode (`Hidden`). The POSTs keep their routes;
`saveRound` gains a `section`. The live model's pages `Form` and `Info` become one page, `rules`.

**The row (C):** `rounds.scala.html`'s name becomes a link and its Actions column one menu, both from
`RoundMenuRule.of` for the round's phase (the page reads each round's start block and job already, `setupSteps`,
`jobs`, `jobHolds`).

## Global Constraints

- **Six PRs:** A (one), B (three), C (two), in that order, each with its guide text, help links, messages in all four
  `conf/messages.*` files, screenshots and changelog fragment (design D's plan §7). None is released before C is merged.
- **Authorization:** no one gains a page. `…/rules` opens for whom Round info opens today (`rolePermission(
  RoundReviewController.ViewRoles, derived = true)`, then `canViewOrgInfo` in the round's contest via
  `Secured.inContest`); its forms and every POST for those who administer the round, as today
  (`contestPermission(User.ADMIN_ROLES, …)` on `saveRound`, the preview's own). A tab and the bar's links are GETs and
  may switch the session's contest; a POST never does. Negative tests for the page, each section's POST and each
  retired address: another contest's admin, an organizer (the POSTs), a juror, an inactive membership, signed out.
- **Own votes:** nothing on File rules or the Rounds row shows a vote; Statistics' new rating line shows the round's
  settings only.
- **CSRF and errors:** every button a POST with the token; a refusal a message key shown in its section; a missing round
  a 404, never a `.get`.
- **"Offered means allowed":** a section is open, and its button shown, exactly where `RoundActions` says `Offered`; O1
  and O2 hold for File rules' rows with no finding. A new action (`round-coi-save`, `round-new-files`) gets its rule,
  its example in `RoundActionsSpec` and its parity example in `RoundActionsParitySpec` first.
- **The model first:** each PR changes `flow.models.AsBuilt` (and `DesignD` where the build decides what the design
  left open), writes the reports and expected files again (`flow/runMain flow.FlowTool render`, then `expected`), and
  says which findings went and came (33 and one accepted before A).
- **Retired addresses** as step 4's Global Constraints: `RetiredRoundPages`, its block, `RetiredRoundPagesSpec`, the log
  line; nothing in `app/` or `public/javascripts` links one.
- **Front end:** the Modern Web Guidance skill before each template, script or stylesheet change, inside the floor
  (Chrome 109, Firefox 115); the UI review checklist; logical properties (`max-inline-size`, `inset-block-start`);
  screenshots at 1366 and 390 px; a wrapping rule only on the element that holds the long text.
- **Each tab reads what it read,** plus the bar's lineage; each task gives the statements a GET of its page runs,
  before and after (`GlobalSettings.queryCompletionListener`, as step 4).
- **Run sbt only through** `scripts/agent-check.py --lock`; start with the affected specs.
- **No personal data and no local paths** in any file; commits with the message from a file.

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **Old addresses with all they carry.** `/admin/rounds/edit?id=…&contestId=…&from=info&status=active&section=files
   #sourceMode_field`, `/admin/rounds/edit?contestId=…&topImages=10&submitToken=…` after its round was saved (Back),
   `…/info?status=…&track=…`, `…/source/edit?from=review`, each for an account the old page refused. Expected: one 303
   to the same content with the Rounds filter, the refusal where the old page refused. Tests in tasks B2 and B5.
2. **Typed text in one section when another section's button is pressed** (File rules gets several forms in part 2).
   Expected: each form keeps its draft (`round-form-draft.js`, one key per form) and the browser asks before the page is
   left with unsaved text, not when the section's own button is pressed. Test in task B5.
3. **A save from a stale tab:** the round was given out between the GET and the POST of the setup's form, or a job took
   it. Expected: File rules again with the reason in the section, nothing half saved, the posted values kept. Test in
   task B5.
4. **The frame under stress:** a round named with 200 characters, a contest with 30 rounds in four tracks, at 390 px,
   an open place menu in the sticky tools row. Expected: nothing wider than the window, the menu within the window,
   a focused tile below both sticky rows. Test in task A4.
5. **Every phase and viewer on File rules:** a round of each of the 14 phases for an admin, root, a series admin, an
   organizer and an admin who judges the open round. Expected: the page opens, each section open or with its reason, no
   button `RoundActions` does not offer. Test in task B3 (`RoundActionsPagesSpec`).
6. **The bar's links across phases:** from Jurors and voting of an open round to a round being set up, from Matching
   files' Disqualified tab to another round. Expected: the other round's tab opens (its "not yet" page where so), the
   filter kept, no page of the first round's tab or region carried. Test in task A1.

---

## Part A: one frame for the four tabs (PR A)

Branch `feature/round-frame`. Before step 5.

### Task A1: the frame's value and template, the bar of rounds and the help line on every tab

**Files:**
- Create: `app/controllers/RoundFrame.scala`, `app/views/round/frame.scala.html`, `test/controllers/RoundFrameSpec.scala`
- Modify: `app/controllers/RoundController.scala` (`roundStat`, `roundFormView`), `app/controllers/RoundReviewController.scala`
  (`files`, `jurors`), `app/controllers/RoundsFilter.scala` (`statRound` used by a tab's address builder),
  `app/views/RoundTabs.scala`, `app/views/navbar.scala.html` (`#nav-page-help` goes), `conf/messages.*`,
  `flow/…/AsBuilt.scala` (the bar's links on File rules, Matching files and Jurors and voting)
- Test: `RoundsFilterSpec`, `RoundTrackSpec`, `RoundActionsPagesSpec`, `RoundMenuParitySpec`, `HelpLinksPageSpec`,
  `views.MessagesCompletenessSpec`

**Interfaces:**
- Produces:
  ```scala
  package controllers
  final case class RoundFrame(
      header: RoundHeader,
      rounds: Option[views.RoundTabs],          // None: a page of a tab (A7), no bar
      bar: Option[RoundsFilterBar],             // the top bar's Status, Type, Track, Order; with `rounds`
      help: Option[RoundFrame.Help],
      width: RoundFrame.Width)
  object RoundFrame {
    final case class Help(key: String, topic: String)
    sealed trait Width
    object Width { case object Full extends Width; case object Form extends Width }
    /** The bar of rounds for `tab`: each visible round's link to the same tab (Matching files at `tab=in`), the filter kept. */
    def bar(tab: flow.MenuTab, round: Round, visible: Seq[Round], lineage: Option[services.RoundLineage.Lineage],
        filter: RoundsFilter): (views.RoundTabs, RoundsFilterBar)
  }
  ```
- `views.html.round.frame(frame: RoundFrame, tools: Html = HtmlFormat.empty)(content: Html)`: `div.wlx-round-frame#round-frame`
  with `data-tab`; in it the bar (`snippets.roundTabs`, id `round-stat-rounds` on every tab), `#rounds-filter-none`,
  `round/menu`, `p.form-text#round-tab-help`, the tools row when `tools` is not empty (task A3), then
  `div.wlx-round-content` (with `.wlx-round-content-form`, `max-inline-size: 60rem`, for `Width.Form`) and `pb-4`.
- Keys (four files): `round.files.help`, `round.stat.help`, `round.tools.label` (A3).

- [ ] **Step 1:** `RoundFrameSpec`: for an admin on each of the four tabs and an organizer on three, of an open round
  in a contest of three rounds: the bar is there with the three rounds, the current marked, each link the same tab of
  its round with the filter (`?status=active&track=…`); a filter item opens this round if kept, else the first kept;
  `#round-tab-help` with its key's text and topic on each tab; `#nav-page-help` nowhere. Review Focus 6.
- [ ] **Step 2:** run; fail.
- [ ] **Step 3:** `RoundFrame`, the template, the controllers' builds, the keys; Statistics' bar from the frame
  (no change for its viewers).
- [ ] **Step 4:** the model's rows; `flow/test`; the affected specs; the statements per GET of each tab before and after;
  commit.

### Task A2: the four tabs in the frame; widths, background, the current tab

**Files:**
- Modify: `app/views/editRound.scala.html` (`main`, the frame, the form in `Width.Form`; the mis-nested column gone:
  point 2), `app/views/round/jurorsForm.scala.html` (`main`, no `.row > .col-md-10`; `round/jurors/perFile`, `share`,
  `rating`, `texts` in `.wlx-round-content-form` wrappers, the jurors table at full width), `app/views/roundStat.scala.html`,
  `app/views/contestFiles.scala.html` (for a round: `gallery = false`, `.wlx-image-panel` around `#gallery`'s row),
  `app/views/roundReviewHead.scala.html`, `app/views/round/sourcePreview.scala.html` (`main`, the frame without a bar:
  A7), `public/stylesheets/main.css` (`.wlx-round-content-form`, `.wlx-image-panel`, `.wlx-setup-current` without
  `font-weight`, the W11 rule gone), `public/stylesheets/codex-theme.css` (the link rule for `.wlx-image-panel`),
  `flow/…/AsBuilt.scala` (the preview's two B2 accepted)
- Test: `RoundFormRefusalSpec`, `RoundSetupWizardSpec`, `RoundJurorsPageSpec`, `RoundFilesPageSpec`,
  `RoundFilesDisqualifiedSpec`, `RoundFilesLinesSpec`, `RoundSourcePreviewSpec`, `RoundHeaderSpec`; browser tests
  `round-menu.spec.js`, `review.spec.js`, `theme.spec.js`

- [ ] **Step 1:** the specs: each page has `#round-frame` with one `h1`, its content inside `.wlx-round-content`; the
  form's `#round-form`, `#round-cache-status` and the conflicts link inside it (valid nesting: a parse of the page finds
  the form's column closing after the form); Matching files for a round has no `class="gallery"` on `body` and
  `.wlx-image-panel` on its first two tabs only; the contest's files page keeps `body.gallery`.
- [ ] **Step 2:** run; fail; then the templates and the styles (both modes; the panel's links at 4.5:1 on
  `--wlx-image-bg`).
- [ ] **Step 3:** the model; `flow/test`; the affected specs; commit.

### Task A3: the tools row, the same top bar, the sticky bar on every tab

**Files:**
- Create: `app/views/round/tools.scala.html` (the place menu and the pager as a `.navbar` row)
- Modify: `app/views/contestFiles.scala.html` (for a round, its place menu and pager in `round/tools`, not in `main`'s
  `filters` and `pager`), `app/views/editRound.scala.html`, `round/jurorsForm.scala.html` (`stickyBar = true`),
  `public/javascripts/topbar.js` (and `javascript-test/topbar.test.js`), `public/stylesheets/main.css` (`.wlx-round-tools` sticky at
  `top: var(--wlx-topbar-height)` from 576 px, its menus' `max-height` as the bar's), `docs/ui/practices.md` §3.4, §3.6
  and §3.7
- Test: `browser-test/tests/topbar.spec.js`, `review.spec.js`, `phone-menus.spec.js`

**Interfaces:**
- Produces: `--wlx-sticky-height` on the root: the navbar's height plus the tools row's where one is sticky; the root's
  `scroll-padding-top` from 576 px. `--wlx-topbar-height` unchanged in meaning.

- [ ] **Step 1:** `topbar.test.js`: with and without a `.wlx-round-tools` row, the two variables. `topbar.spec.js`: on
  each tab of a round the top bar sticks; on Matching files the tools row sticks under it; a tile focused by the keyboard
  and Back to gallery's file land below both (WCAG 2.4.11); below 576 px neither sticks.
- [ ] **Step 2:** run; fail; then the code.
- [ ] **Step 3:** the practices: §3.4 (the round's tabs: one frame at the window's width, forms in a 60rem column),
  §3.6 (the round's tabs on the list, forms included; a tab's tools row sticks under the bar), §3.7 (the frame); commit.

### Task A4: the frame's browser test, screenshots, guide, fragment

**Files:**
- Create: `browser-test/tests/round-frame.spec.js`, `changes/unreleased/feature-round-frame.md`
- Modify: `browser-test/tests/docs-screenshots.spec.js` (the four tabs at 1366 and 390 px), `docs/user/rounds.md` (the
  header's section: the bar on every tab, the help line), `statistics.md` (its help), `docs/testing/stories.md`,
  `docs/testing/browser-tests.md`, this file ("As built: part A")

- [ ] **Step 1:** `round-frame.spec.js` as question A10 says, and Review Focus 4; tagged with the story of moving
  between a round's tabs (O-13).
- [ ] **Step 2:** the guide and the stories; `python3 scripts/docs-links.py`, `story-coverage.py`,
  `changelog-fragments.py check`; commit.

Then, for the PR: one fresh review of the branch on the most capable model; the full Scala suite once; the browser tests
on CI in three engines; the screenshots of the four tabs side by side in the PR, looked at.

---

## Part B: File rules (step 5)

### Part 1: the tab at `…/rules`, its sections, Round info retired (PR B1)

Branch `feature/file-rules-tab`, on part A.

#### Task B1: the model first

**Files:**
- Modify: `flow/src/main/scala/flow/models/AsBuilt.scala` (the pages `Form` and `Info` become `rules`; its sections'
  rows; `menu`'s two File rules items one), `DesignD.scala` (`Info`: route `RoundController.rules`, no
  `criteria-catalogue`), `flow/src/main/scala/flow/RoundMenuRule.scala` (B8: `TabState.Text`), `RoundMenuRuleSpec`,
  `AsBuiltMenuSpec`, the reports and expected files

- [ ] **Step 1:** `RoundMenuRuleSpec`: an organizer in each setup phase gets Jurors and voting as `Text(
  "round.menu.jurors.admins")`, hidden otherwise; the rest unchanged.
- [ ] **Step 2:** run; fail; then the rule; the model's rows as the tasks below will build them (a row moves in the
  commit of its template where `ViewScanSpec` needs it, as in step 3); `flow/test`; list the findings that go and come;
  a new finding in design D is a question for the maintainer: stop and report it; commit.

#### Task B2: the addresses, no origin on the tab

**Files:**
- Modify: `conf/routes` (`GET /admin/rounds/:id/rules` → `RoundController.rules(id: Long)`, `GET /admin/rounds/new` →
  `RoundController.newRound(contestId: Long, topImages: Option[Int] ?= None, submitToken: Option[String] ?= None)`; the
  retired `…/edit` and `…/info` in the block), `app/controllers/RoundController.scala` (`editRound` split into the two;
  `toOrigin` and Cancel for an existing round gone), `app/controllers/RetiredRoundPages.scala` (`editRound`, `info`),
  `app/controllers/RoundHeader.scala` (`url` and `originOf` for `Rules`: one address, origin `RoundOrigin.Rules`),
  `app/controllers/RoundOrigin.scala`, every builder of the old address (`rounds.scala.html`, `contestHealth`,
  `series/reuseContest`, `ImageController`, `ErrorHandler`, `round-form-token.js`'s history entry)
- Delete: `app/controllers/RoundInfoController.scala`, `app/views/roundInfo.scala.html` (after task B3 moved their parts)
- Test: `test/controllers/RoundRulesPageSpec.scala` (new), `RetiredRoundPagesSpec`, `RoundOriginSpec`,
  `RoundMenuParitySpec`, `RoundHeaderSpec`, `RoundInfoPageSpec` (its examples kept or moved, none dropped),
  `MutationAuthorizationSpec`, `security.SeriesReachGuardSpec`

**Interfaces:**
- Produces: `RoundController.rules(id)`: 404 for no round; the builder `rolePermission(RoundReviewController.ViewRoles,
  derived = true)`, then `canViewOrgInfo` in the round's contest. `newRound` as `editRound` without `id` today.
  `RetiredRoundPages.editRound(id, contestId, topImages, submitToken)` and `info(id)`, log names `edit-round`,
  `round-info`, each "retired in" the release of step 6.

- [ ] **Step 1:** `RoundRulesPageSpec`: the page for each kind of account (Global Constraints); Review Focus 1 for
  `…/edit` and `…/info`; Save lands on `…/rules` with its flash and the Rounds filter, a re-apply on Matching files; no
  Cancel on an existing round's page, Cancel on Add round to Rounds; the header's Start pressed on File rules lands on
  File rules.
- [ ] **Step 2:** run; fail; then the routes, the controllers, the links.
- [ ] **Step 3:** the model; `flow/test`; the affected specs; `security.*`; commit.

#### Task B3: the sections, open or read by `RoundActions`; Round info's parts moved

**Files:**
- Create: `app/controllers/RoundRulesPage.scala`, `app/views/round/rules/section.scala.html` (a section's heading,
  its reason, its open or read body), `app/views/round/rules/readRows.scala.html` (from `roundInfo`'s `group`, `row`,
  `setting` and `views.RoundInfoRows`)
- Modify: `app/views/editRound.scala.html` (sections: `#round-rules-name`, `#round-rules-files`, `#round-rules-coi`,
  `#round-rules-new-files`, `#round-rules-cache`; B3's parts gone), `app/views/RoundInfoRows.scala` (kept as File rules'
  read rows), `app/controllers/RoundHeader.scala` (`stateOf`: Active or Inactive for `FrozenForOther` and
  `LeftFrozen`), `app/views/roundStat.scala.html` (`#round-stat-rating` for organizers: B5), `app/views/round/edit/waitBox.scala.html`
  (the filter: findings 18, 19), `snippets/roundLinks` call on the form with the filter (finding 20),
  `flow/src/main/scala/flow/RoundActions.scala` only if a section shows its rule wrong (parity decides), `conf/messages.*`
- Test: `RoundRulesPageSpec`, `RoundActionsPagesSpec`, `RoundActionsParitySpec`, `RoundEditPageSpec`,
  `RoundSetupWizardSpec`, `RoundFormRefusalSpec`, `RoundInfoRowsSpec`, `RoundHeaderSpec`; `browser-test/tests/organizer.spec.js`,
  `round-form-back.spec.js` (its Cancel cases go), `pages.spec.js`

**Interfaces:**
- Produces:
  ```scala
  package controllers
  final case class RoundRulesPage(round: Round, viewer: flow.Viewer, sections: Map[String, flow.Availability])
  object RoundRulesPage {
    val Sections: Seq[String] = Seq("name", "files", "coi", "new-files", "cache")
    /** Each section's action: name round-form-save; files round-form-reapply while set up, round-source-preview-submit
      * given out; coi round-form-save (part 2: round-coi-save); new-files round-form-save (part 2: round-new-files);
      * cache round-cache-start. Hidden for anyone but the round's admins and root. */
    def load(round: Round, user: User, reading: RoundPhases.Reading)(implicit s: DBSession): RoundRulesPage
  }
  ```

- [ ] **Step 1:** `RoundRulesPageSpec` over `RoundPhaseFixtures`: Review Focus 5; an organizer sees every section in
  read mode with no form and no reason; an admin a refused section in read mode with its reason; the rating, texts and
  jurors per file nowhere on the page in any phase (B3); Statistics' rating line for an organizer and not for an admin
  who has Jurors and voting (B5's table, row by row); the header's frozen state says Active or Inactive.
- [ ] **Step 2:** run; fail; then the code; the keys of the removed parts go with their last reader.
- [ ] **Step 3:** the model; `flow/test`; the affected specs; statements per GET of `…/rules` against the form's and
  Round info's before; commit.

#### Task B4: part 1's guide, help links, stories, fragment

**Files:** `docs/user/round-create.md` (`a-create-round`, `a-edit-round`: the tab, its sections, no Cancel),
`rounds.md` (Round info's section goes, its anchor `o-round-info` to File rules' read mode), `organizer-guide.md`,
`admin-guide.md`, `statistics.md` (the rating line), `app/views/HelpLinks.scala` with its specs (`round-info` moved),
`docs/testing/stories.md` (O-12, A-40), `docs-screenshots.spec.js` (`admin-round-info`, `admin-round-info-rating` from
File rules), `changes/unreleased/feature-file-rules-tab.md`, this file ("As built: part B1").

- [ ] **Step 1:** the texts; the checks of task A4's step 2; commit.

Then the review, the full suite, CI and the screenshots as for part A.

### Part 2: the sections of a round given out (PR B2)

Branch `feature/file-rules-given-out`, on part 1.

#### Task B5: four forms, "Edit source and filters…" retired, the conflicts' own Save

**Files:**
- Modify: `app/views/editRound.scala.html` (given out: the four sections as their own forms; Which files from
  `round/sourceEdit`'s form, posting to `RoundSourcePreviewController.preview`), `app/controllers/RoundController.scala`
  (`bindAndSave`: `section` = `name|coi|new-files`, binding that section's fields and keeping the rest as stored),
  `app/controllers/EditRound.scala` (the section's fields), `app/controllers/RoundSourcePreviewController.scala` (`edit`
  → retired; the preview's "Edit source and filters…" again to `…/rules#round-rules-files`), `RetiredRoundPages`
  (`sourceEdit`, log name `source-edit`), `flow/src/main/scala/flow/RoundActions.scala` (`round-coi-save`,
  `round-new-files`), `RoundActionsSpec`, `public/javascripts/round-form-draft.js` (one draft per form),
  `flow/…/AsBuilt.scala`, `DesignD.scala` (B2)
- Delete: `app/views/round/sourceEdit.scala.html`
- Test: `RoundRulesPageSpec`, `RoundSourcePreviewSpec`, `RoundActionsParitySpec`, `CoiAuthorizationSpec`,
  `RetiredRoundPagesSpec`; `browser-test/tests/source-preview.spec.js`, `source-apply.spec.js`

- [ ] **Step 1:** `RoundActionsSpec` and `RoundActionsParitySpec`: `round-coi-save` equals `RoundEditState.excludeCoi`
  and the save's refusals, `round-new-files` the save's refusals of a distribution (`distributionRefusedForm`), for a
  round of every phase.
- [ ] **Step 2:** `RoundRulesPageSpec`: each section's POST changes only its fields (a crafted post of another section's
  field changes nothing); Review Focus 1 for `…/source/edit`, 2 and 3; the negative cases of each POST.
- [ ] **Step 3:** run; fail; then the code.
- [ ] **Step 4:** the model (the page `srcedit` goes); `flow/test`; the affected specs; `security.*`; commit.

#### Task B6: part 2's docs

**Files:** `docs/user/round-files-running.md` (`a-edit-source`: the section), `round-create.md`, `conflicts.md`,
`HelpLinks` (`edit-source`), stories A-10, A-42, `docs-screenshots.spec.js` (`admin-source-preview`),
`changes/unreleased/feature-file-rules-given-out.md`, this file.

- [ ] **Step 1:** the texts; the checks; commit.

### Part 3: the upload dates of a round given out; a new round's default (PR B3)

Branch `feature/file-rules-upload-dates`, on part 2.

#### Task B7: a changed upload-date rule through the preview and the apply (§9, 12)

**Files:**
- Modify: `app/controllers/RoundSourcePreviewController.scala` (`validated`: the posted window, not the stored one),
  `app/services/distribution/SourcePreview.scala` (files outside the window as a category of their own),
  `RoundMembershipHandler` (the apply takes them out; first uploads not checked yet looked up, as for a list),
  `round/sourcePreview.scala.html` (its tab of them), `app/views/round/edit/uploadDates.scala.html` (open in the Which
  files section), `conf/messages.*`
- Test: `RoundSourcePreviewSpec`, `RoundMembershipHandlerSpec`, a DAO spec for the lookup

- [ ] **Step 1:** the specs: a narrower window previews the files it leaves out, the apply takes them out with their
  votes as a source change does; a file with no recorded first upload is looked up, then judged; a wider window adds
  what matches; the rule unchanged changes nothing. Read `docs/db/practices.md` §5.5a first: the lookup is a job's step.
- [ ] **Step 2:** run; fail; then the code; commit.

#### Task B8: a new round takes the contest's upload dates by default (§9, 11)

**Files:** `app/controllers/EditRound.scala` or `RoundController.roundForm` (a new round's `UploadChoice` is
`UploadWindow.Contest` where the contest has dates), `RoundSetupWizardSpec`, `docs/user/round-create.md`,
`changes/unreleased/feature-file-rules-upload-dates.md`, this file. The point §9, 11 left open (a round from previous
rounds) is answered by the default being the form's first value only: such a round shows the same default.

- [ ] **Step 1:** spec: a contest with dates gives a new round "Use contest upload dates", one without "No date rule",
  a saved round keeps its rule; then the code; the docs; commit.

Then the review, the full suite, CI and the screenshots as for part A.

---

## Part C: the Rounds row and the clean-up (step 6)

### Part 1: the row (PR C1)

Branch `feature/rounds-row`, on part B.

#### Task C1: the name a link, one menu of the tabs, the next step's words, Release with the filter

**Files:**
- Create: `app/views/round/tabsMenu.scala.html` (the row's menu, from `RoundHeader.Tab`s)
- Modify: `app/views/rounds.scala.html` (the name; the Actions column gone; the header's column with it),
  `app/controllers/RoundController.scala` (`rounds`: each round's phase and `RoundMenuRule.of`, from the reads it has),
  `conf/messages.*` (`round.next.files` reworded, `round.next.rules` new, `rounds.tabs.menu` "Tabs of round {0}"),
  `public/stylesheets/main.css` (`.wlx-rounds-table`), `flow/…/AsBuilt.scala`, `DesignD.scala` (`Rounds`: C1, C2)
- Test: `RoundsFilterSpec` (which holds the row's links today), `RoundMenuParitySpec` (the menu's
  links open), `HelpLinksPageSpec`; `browser-test/tests/rounds-filter.spec.js`, `pages.spec.js`, `phone-menus.spec.js`

- [ ] **Step 1:** the specs: the name's link per phase (C1); the menu's four items per phase and viewer, numbered while
  set up, Jurors and voting as text with its reason where not yet; no `.round-info-link`, `.round-stat-link`,
  `.round-edit-link`, `.round-jurors-link`; root's Release posts the filter; the menu opens and closes by keyboard and
  stays inside the table's box on a phone.
- [ ] **Step 2:** run; fail; then the code; the statements of a GET of Rounds before and after (a contest of 30 rounds).
- [ ] **Step 3:** the model (findings 17, 21, 25 to 27 go; C2's click counts in the commit message); commit.

#### Task C2: part 1's docs

**Files:** `docs/user/rounds.md` (`a-rounds-list`), `admin-guide.md`, stories, `docs-screenshots.spec.js`
(`admin-rounds-*`), `changes/unreleased/feature-rounds-row.md`, this file.

- [ ] **Step 1:** the texts; the checks; commit.

### Part 2: the clean-up (PR C2)

Branch `cleanup/round-pages`, on part 1.

#### Task C3: `RoundOrigin`, unused keys and help topics, the guide's contents pages

**Files:** `app/controllers/RoundOrigin.scala` (C4) and its callers, `RoundOriginSpec`; the message keys, help topics,
templates, CSS and helpers left without a reader by parts B and C (each proven so by a search of `app/`, `public/`,
`flow/`, `test/`, `browser-test/`, `docs/user/` and `HelpLinks`): among the candidates `round.info*`,
`rounds.action.info`, `round.back.info`, `round.back.form`, `round.source.edit.*`, `round.form.texts.elsewhere`,
`round.form.rating.elsewhere`, `edit.round`, `edit.round.n`, `.wlx-round-info*`; `docs/user/README.md`,
`admin-guide.md`, `organizer-guide.md` (their contents name the pages as they are now); `AsBuilt.scala` (finding 16
accepted with design D's reason); `RetiredRoundPages`' doc (C5's date); `docs/ui/practices.md` §3.7;
`changes/unreleased/cleanup-round-pages.md`; this file; the design D plan and the roadmap (status).

- [ ] **Step 1:** the clean-up, each deletion after its search; `Test/compile`, `views.MessagesCompletenessSpec`,
  `flow/test`, the specs named for a round page, `views.*`, `security.*`; commit.
- [ ] **Step 2:** the docs; the checks; commit.

Then the review, the full suite, CI and the screenshots as for part A.

---

## Part D: then polish (not planned in detail)

For the maintainer to order after step 6:

- **Findings left:** 22 (Statistics' lineage links without the filter), 30 (a preview's way back named "Back to the
  preview"), and what parts A to C leave or accept (8, 12, 4, 16, 33, 34 with their reasons).
- **Open points of the built steps:** a comment from the files' large view (decided 2026-12-06, on
  `fix/files-comment-return`; check it is merged); a Rating section left open across a deploy posts no signature
  (step 2, part 3); Jurors and voting reads a full jurors-per-file preview on every view (part 2); the statistics' table
  calls DAOs while rendering ("templates run no queries"); `RoundReviewController` at about 800 lines; the pages of a
  tab read the viewer and phase again for their header (step 3, part 2); the Rounds page's success flash has no `role`
  (step 4, part 2); no count on List lines (part 3); root's Matching files' axe scan not run (part 3);
  `views.PageTitle`'s `implicit def` under Scala 3 (step 3).
- **Translations for native speakers:** "File rules", "Matching files", "Jurors and voting" (step 3's question 6 lists
  the proposals), the keys step 4 listed (`coi.action.busy`, `coi.disqualify.stale`, `coi.requalify.stale`, the
  renamed links, `coi.exclude.edit`), the keys of the conflicts job and its open round (#349, #351, #352), and the
  new keys of parts A to C (`round.files.help`,
  `round.stat.help`, `round.tools.label`, `round.menu.jurors.admins`, `round.next.rules`, `rounds.tabs.menu`, the
  sections' headings and buttons).
- **Names and texts:** one word for the tabs in the guide's headings and in the changelog of 26.12; "Round N" or the
  name in quotes the same everywhere (`views.RoundLabel`); the French "Les consignes pour les jurés" against "Consignes
  aux jurés" (step 2, part 1); `round.texts.refused` for a creation that failed (step 2, part 1).
  Done on `fix/round-texts`: the tabs' other names ("review page", "statistics page", "round form", "Round info") are
  the tabs' names in the guide, its two headings, the help topics' labels, the messages and the fragments ("jurors form"
  kept: a form on Jurors and voting); the round pages and their controllers' messages name a round through
  `views.RoundLabel` (`controllers.RoundLabelPagesSpec`); a service's refusal shown now names its rounds by their labels
  too (`views.RoundLabel.relabel`: an argument the English text puts after "round", the number of a round the caller
  has), while a job's error stored in its row keeps the round's number; the French "Les consignes pour les jurés" was
  already gone with `round.form.texts.elsewhere` (#363); a creation that failed, was cancelled, did not finish or is
  being given out has `round.texts.refused.creating` (and the rating's `round.rating.refused.creating`). The round's
  own change log on Statistics names its entries by the round's current label; the contest's change log on the series
  page keeps the number each entry stored.
- **Visual consistency:** the four tabs' screenshots side by side in both modes after step 6; the heading levels under
  the frame (each tab's sections `h2`); the spacing between the frame's rows; the Rounds table's columns once the
  Actions column is gone. *Done* (`fix/round-pages-layout`): the four tabs of a round given out and of one being set up
  compared at 1280 and 390 px in both modes; the frame's rows one gap apart on every tab (`--wlx-round-frame-gap`, 1rem:
  the bar of rounds to the header was 4 px, the tools row to the content 8 px, the rest 16), Matching files' Import and
  Authors buttons at the frame's start edge (8 px in), a set-up round's note on File rules at the content's top; the
  heading outline was already one `h1`, sections `h2`, parts `h3`, no level skipped, in every phase and on a preview
  (`RoundHeadingsSpec`, axe's `heading-order` in `round-layout.spec.js`); the Rounds table's short columns' cells on one
  line at every width (on a phone they wrapped a word to a line), their headings wrapping below 576 px, the files' counts
  at the column's end; the table scrolls in its own box at 768 px and below, as before (the name's 17rem and the Active
  column's 12rem state leave no room), never the page.

**Added 2026-12-08, from the work since this plan was written** (the conflicts job, #349 to #353):

Resolved on 2026-12-10 (`feature/judging-admin-administers`): an admin or root who judges an open round now
administers it as one who does not, its change log on Statistics included, so the first two items below no longer
apply (`round.rates.locked.own.votes` and `round.own.votes.changes` are removed; the rule is asked only where votes
are shown, secure-coding §22).

- `round.rates.locked.own.votes` says "another admin, or root"; root who judges the round is refused too.
- An admin who judges an open round may still add a juror and reassign a juror's files; the other changes of the round
  are refused to them (secure-coding §22). Decided 2026-12-08: they stay offered (a contest's only admin must be
  able to administer it). The check found, for this list: the Rounds page renders a job's status line with Cancel
  without asking the job's `mayManage` (a jurors-per-file job's line reached an admin whose status poll is refused;
  fixed on `fix/rounds-job-manage`: the page asks `JobController.mayManage` per job; its line of the job's state as
  text for those refused went on 2026-12-10, when every viewer the page admits could manage the job);
  root's contest change log on the series page is not withheld from a root who judges the open round, while the
  round's own log on Statistics is; the own-votes rule is asked under three names in three orders with two kinds of
  answer (a 404, or the page with the reason); `round.own.votes.changes` names two changes only and lacks "while it
  is open".
- The distribution's end check answers with `job.error.count.mismatch`'s words ("round N has 1 of 0 files after the
  distribution"): its own text is planned as a small change. Done: a distribute's end check by #354
  (`job.error.distribute.left`); the count check after adding a round's files on `fix/round-texts`
  (`job.error.count.total`, `job.error.count.own`, the round's number; the old key still renders).
- A proposed list's lines are shown to all the round's staff (the maintainer, 2026-12-08: accepted that its reason
  "previous rounds" derives from a previous round's votes, as the current list's does): a small follow-up to #346.

## What this leaves out

- Loading a section of a tab without reloading the page.
- A read-only Jurors and voting for organizers (question B5's alternative).
- The preview's own tabs for a proposed list (step 4's question 6).
- Stories as paths in the model (design D's plan §9, 9).
- The move to Scala 3 (design D's plan §4.1, §9, 8).
- The job handlers' titles (`RoundDistributionHandler.title`, `RoundMembershipHandler`'s, `RoundSourcePreviewHandler`'s):
  English text that names the round by its id, shown in `.job-status-label` on the round pages; message keys naming
  the round through `views.RoundLabel` are a follow-up PR (review I1 of `fix/round-texts`).
- `security.RoundArgIdsSpec` spots a round's id only by an argument's name (`getId`, `roundId`, `.id`): a stronger
  rule, that an argument right after "round" must read as a round's number, is a follow-up (re-check of
  `fix/round-texts`).
- `round.track.previous.missing` and `.missing.some` (`rounds.scala.html`, the Rounds page's warning of a previous
  round gone) put round ids right after "Previous round", against the convention in `views.RoundLabel.roundArgs`' doc;
  older than `fix/round-texts` and not relabelled: to reword ("A previous round, id {0}, …").

## As built: part A

Branch `feature/round-frame`, PR #358: four commits (tasks A1 to A4) and a fix round after the whole-branch review
(F1 to F10); master merged in by the coordinator three times (with #352 and later PRs).

**What was built.**

- `controllers.RoundFrame` (the header, the bar of rounds with its top-bar menus, the tab's help line, the content's
  width) and `views.html.round.frame`, with `round/framed` (the frame where a controller built one, else the content
  alone) and `round/tools` (a tab's tools row). Each tab's controller builds the frame from the contest's rounds and the
  contest it read already: `RoundController.roundStat` and `roundFormView`, `RoundReviewController.files`, and
  `RoundReviewController.jurorsFrame` (Jurors and voting's GET and the refused Distribute that shows its form again).
- The bar of rounds (`#round-stat-rounds`) and its Status, Type, Track and Order menus on the four tabs; each round's
  link is the same tab of that round with the filter (`RoundFrame.tabUrl`), each menu item this round or the first one
  its filter keeps (`RoundsFilter.statRound`).
- One help line, `#round-tab-help`, on every tab: the keys `round.files.help` and `round.stat.help` are new, the
  statistics' help left the top bar (`#nav-page-help` and its styles went).
- File rules and Jurors and voting in `main`; the frame at the window's width; the forms in `.wlx-round-content-form`
  (60rem from the start edge); the round form's mis-nested column fixed; Jurors and voting's jurors' table at the
  frame's width, in a `.table-responsive` box as on the statistics, so that it scrolls in its own box on a phone.
- Matching files without `body.gallery`: the grey only in `.wlx-image-panel` behind the tiles (In the round, Deleted);
  the W11 rule went; the contest's own files page unchanged.
- The current tab without `font-weight` (A9).
- Task A3: Matching files' place menu and pager in `nav#round-tools.navbar.wlx-round-tools` under the help line (the List
  lines tab's pager too; no row on the Disqualified tab or another tab without tools); the top bar the same on the four
  tabs. `stickyBar` on the two forms' tabs: the top bar sticks on all four from 576 px, the tools row under it
  (`top: var(--wlx-topbar-height)`). `topbar.js` keeps `--wlx-topbar-height` (the bar's) and the new
  `--wlx-sticky-height` (the bar and the tools row; the bar alone without the row), the root's `scroll-padding-top`.
  `menu-fit.js` fits an open menu inside its `.navbar`, and the row, a `.navbar`, is as wide as the window (out over the
  frame's gutters: the fix round's F1; inset, it clipped the place menu's right edge on a phone).
- The fix round: the Pages button reserves the room of the widest of the viewer's tabs' names
  (`RoundFrame.pageNameKeys`, carried by the bar's `RoundsFilterBar.pageNames`; Round info too, for an organizer), and
  every page a round's tabs lead to (an organizer's Round info included) keeps the window's scrollbar's room
  (`scrollbar-gutter: stable` on `html.wlx-round-tab`, which layout's `rootClass` sets server-side where the top bar
  carries the tabs' names, also in Firefox 115; a short page had none, and Round info, without the frame, none either:
  CI's Chromium, with classic scrollbars, found it 15 px wider), the bars' menus capped by the window's layout width
  (`--wlx-window-width` from `menu-fit.js`, not `100vw`, which counts that room in some engines: a menu so capped was
  clipped by the tools row at 320 px; the root's own box, since Chromium's `clientWidth` counts the kept room where no
  scrollbar shows), the Pages button's shown name at its start, so that the top bar's items have the same boxes on the tabs at every
  width in the four languages (before: the bar wrapped on some tabs only, en 640 to 700 px, uk 768, fr 576 and 800 to
  840, ru 576 and 800 to 840, moving the header by 40 px); the help line's tooltip one layer above the sticky tools row;
  the current step underlined in forced colours; the Pages button's reserved names hidden on paper too (a print rule in
  `codex-theme.css`, linked for every medium; `main.css` is the screen's).
- `menu-fit.js` caps a tools row's open menu while the row is not stuck (at the page's top under the round's header, or
  on a phone) by the room under its own top, less its 8 px gutter, and lets it scroll inside itself, only where that
  room is at least 12rem (about six items), and never taller than the stylesheet's own cap; with less room, or its top
  above the window (scrolled past on a phone), it keeps the stylesheet's size and the page scrolls to it. While
  the menu is open the cap follows the page's scroll (a passive listener, once a frame), growing with the room, and goes
  once the row is stuck, where `main.css`'s cap stands; closed, no cap and no listener stay (CodeRabbit on #358 and the
  re-review's N1: a cap of the room at opening alone shrank the menu to a sliver when the row entered from the window's
  bottom, and never grew back).
- Task A4: `browser-test/tests/round-frame.spec.js` (question A10 and Review Focus 4, on a new fixture contest of 30
  rounds on four tracks, one named with 200 characters: `UiShotsServer`'s `frameContest`), the guide (`rounds.md`,
  `statistics.md`, `round-review.md`), the story A-43, the fragment, review pictures of the frame in the
  `docs_screenshots` run.

**Where it differs from tasks A1 to A4.**

- The flow model's `RoundMenu` has an `accept` (a finding about a menu link on a page to a page, accepted for a
  reason): the preview's two B2 findings (question A7) are about menu links, which had no `accept` of their own.
- The bar's links are rows of the model on all four tabs (a `Stay` each, no route for the view scan, as the menu's
  links), Statistics included; its `Unmodelled` entry for its own URL went.
- Jurors and voting's texts' draft is kept by the forms of `#round-frame` (`data-round-draft-keep="round-frame"`), since
  the header left `#round-jurors`.
- A new round's form has the frame without the bar of rounds (no round yet), as a preview has.
- File rules and Jurors and voting lost the top bar's inline links (Contest files, Users, Rounds, Statistics), which
  `mainAdmin` showed from 1280 px: on the round's tabs those pages are in the Pages menu, as on Statistics, so that the
  top bar is the same on the four tabs.
- The `docs_screenshots` run uploads review pictures (`docs/user/images/review/`, git-ignored, never copied into the
  guide) beside the guide's images: `.github/workflows/browser.yml`.
- The bar drops a track the contest does not have (RoundsFilter's rule, as on the statistics before), while the
  header's tabs keep the filter as given.

**Statements per GET** (an admin, an open round of three; `RoundFrameSpec`): File rules 46, Matching files 37, Jurors
and voting 98, Statistics 63, before part A and after each task.

**Findings of the model:** 33 and one accepted before; 31 and three accepted after (the preview's two B2 accepted, none
came).

**Open points for the maintainer.**

- The frame's chrome on a phone is tall: at 390 px the top bar takes three rows (the pages menu; Status and Type with the
  theme and account menus; Order) and the bar of rounds four rows for seven rounds, so the round's name starts about
  260 px down (the review pictures of `9a5a1050`). As decided (the bar and its menus on every tab); the tools row adds
  one row where it fits.
- Matching files, once given out, shows two help marks close together: the help line's and the green notice's (polish).
  *Done* (`fix/round-pages-layout`): the help line's kept, the same place on every tab; the notice's and the state line's
  (a round being created) went.
- The bar drops a track the contest does not have, the header's tabs keep it (above).
- The Pages menu's **Statistics** item on a round's tab opens the contest's current round's statistics, not this round's
  (as before part A on these pages; polish). Fixed on 2026-12-10: on each tab and the preview it opens this round's
  statistics, with the Rounds page's filter (the bar's; on the preview the header's) (`pageRound`, navbar.scala.html).
- File rules at 320 px in French and Russian scrolls sideways by 10 and 26 px: "Edit source and filters…" with its help
  icon in one `text-nowrap` beside the source (`round/sourceEditNote`), unchanged since before this branch (the same
  template and the same column width there); polish. *Gone* by the time of `fix/round-pages-layout`: no page scrolls
  sideways at 320 px in the four languages (the four tabs, the Rounds page; `round-layout.spec.js`).
- A round name of 600 characters posted to the form's save fails with "Data too long for column 'name'" instead of a
  form error: older than this branch, outside it; recorded. Fixed in the follow-up `fix/round-name-length`: the form refuses a name
  longer than the column at its field.
- A phone held sideways (844 × 390): the sticky top bar and the tools row take 98 px (49 + 49) of 390, a quarter, in
  English and in Ukrainian (a headless render of the fix round); left as it is.

## As built: part B1

Branch `feature/file-rules-tab`, stacked on `feature/round-frame` (#358): four commits, tasks B1 to B4.

**What was built.**

- B1: `flow.TabState.Text(key)`, a tab shown as text with its reason whose page refuses the viewer; an organizer's
  "Jurors and voting" is `Text("round.menu.jurors.admins")` in the four phases of the setup (question B8), hidden
  otherwise. `DesignD`: File rules at `RoundController.rules`, Add round at `RoundController.newRound`, no criteria
  catalogue link on File rules.
- B2: `GET /admin/rounds/:id/rules` (`RoundController.rules`, for whom Round info opened) and `GET /admin/rounds/new`
  (`RoundController.newRound`); the old `…/edit` and `…/info` retired in `controllers.RetiredRoundPages` (`edit-round`,
  `round-info`), each with the old page's own check first. `RoundOrigin.Form` is `Rules`; `from=form` and `from=info`
  read as none; File rules takes no origin and has no Cancel: Save lands on it with its message and the Rounds page's
  filter, a re-apply on Matching files, the header's buttons on it; Add round's Cancel goes to Rounds. The Rounds row's
  Round info button went; every builder of the old addresses moved to the new ones.
- B3: `controllers.RoundRulesPage`: the sections Name and track, Which files, Conflicts of interest, New and extra files
  and Local image cache, each with its action (the form's own button, Re-apply or Save; the files Re-apply while set up,
  "Preview the change" once given out; the cache's start) and its availability from `flow.RoundActions`, the facts read
  from what the form read already. An open section is its fields in the round form; a refused one read with the
  action's reason; a hidden one read. A round given out reads its files with "Edit source and filters…" beside its
  source, today's way in, until part 2. An organizer gets File rules read in the round's frame (`round/rules/read`), no
  form; `roundInfo.scala.html`, `RoundInfo` and `RoundInfo.Sections` are gone. The form lost the jurors per file, its two
  lines to Jurors and voting and, for a round whose creation failed, was cancelled or did not finish, the texts and the
  rating (question B3). The header's state says Active or Inactive beside a frozen round's; Statistics has a rating line
  (`#round-stat-rating`) for an organizer and for an admin where Jurors and voting has no Rating section (question B5).
- B4: the guide (`rounds.md`'s Round info section is "File rules, read", its anchor `o-round-info` kept;
  `round-create.md`'s "Changing a round"; the other pages that named Round info, the round form's Cancel or its lines),
  the stories O-12, O-13, A-02, A-15 and A-40, `docs/testing/browser-tests.md`, `docs/ui/practices.md` §3.7,
  `docs/security/secure-coding.md` (`ErrorHandler.formBack`'s paths), the screenshots spec (the guide's pictures from File
  rules, review pictures of File rules and Add round), the fragment.
- The fix round after the whole-branch review (R0 to R9), one commit for the code, one for the docs:
  - R0: the screenshots spec's Rounds row has three links (Statistics, File rules, Jurors and voting), the File rules
    one at `…/rules`; the spec run in docs mode in Chromium.
  - R1: File rules' read rows wrap an unbroken value inside their cell (`.wlx-rules-rows dd`, `overflow-wrap: anywhere`;
    the dead `#round-info dd` and `#round-form-source [role="group"]` gone); the fixture's contest "Unbroken values" and
    `round-frame.spec.js` check an organizer's and an admin's page at 1366 and 390 px.
  - R2: `RoundFormState.reapply`, one value for the hidden `reapply`, the button's Re-apply and the filters, source and
    upload dates to change: the form state's re-apply and Which files open (`RoundRulesPage.open`).
  - R3, R4: a Save of File rules as a browser posts it keeps every stored value it no longer shows, in all 14 phases (only
    the name changes); a member of two contests (an admin in another, an organizer in the round's, the session in the
    other) gets File rules read with the session switched, Add round and the retired `…/edit` 403;
    `RoundMenuParitySpec` tells the form from the read page by the viewer.
  - R5: Statistics' rating line for an admin wherever Jurors and voting gives no rating through a link, asked of
    `flow.RoundMenuRule` (its tab not a link: Matching, no files, a re-apply unfinished) and of what that page shows
    (the jurors form at step 3, the Rating section given out or held): no file matched and a re-apply unfinished now
    have it. The jurors' number and the jurors per file on Statistics before the round is given out, once its jurors
    are chosen (`round_user`), also while a Distribute is queued and after a creation that failed, was cancelled or did
    not finish.
  - R6: an admin's Which files, hidden while the round is still set up (its files being matched, votes in its review),
    says `round.filters.locked` under its heading, from `RoundRulesPage.reason`; an organizer no reason.
  - R7: the round form's bottom margin is the sections' (Save and Reset form no longer touch the Local image cache's
    heading); the open Which files' legends (File source, Upload dates) at 1rem, under the section's 1.25rem `h2`.
  - R8, R9: comments true of the code since task B3; `RoundFrameSpec` bounds an organizer's File rules at 17 statements;
    the fragment with the PR's number; the images' README true of the files.

**Where it differs from tasks B1 to B4.**

- `AsBuilt`'s pages Form and Info became one page `rules` in task B2's commit, not B1's: `ViewScanSpec` holds the model
  to the routes and templates, which changed there.
- The finding "B2 rules opened from a preview" is accepted in the model with question A7's reason (the tabs link no
  preview), as Jurors and voting's and Statistics': File rules has no Back since question B7. Question A7 named Jurors
  and voting and Statistics only: File rules' acceptance is the maintainer's to confirm (an open point below).
- The retired `…/edit` drops `topImages` when it names a round (no page built such an address: the old form's own Reset
  address only carried a request's), and sends an `id` of another contest's round, or of none, to Add round of the
  contest it names, as the old page showed that form; `section=files` opens File rules' filters, `section=rating` goes
  to Jurors and voting's Rating section.
- Statements per GET (`RoundFrameSpec`, an open round of three): an admin's File rules 46, as the form's before (47
  after task B2, until its header's facts were read from the contest the form read); an organizer's 17 (Round info 28).
  Statistics of a round not yet given out reads one statement more since the fix round (the round's jurors, for the
  jurors' line of R5; also when none is chosen): 28 for a round ready to be given out, 27 for one being distributed or
  whose creation failed (the re-check's measure, an admin and an organizer alike; no spec bounds these). An open
  round's Statistics is unchanged (63 for an admin).
- Round info's parts that are on no page now, each decided by a question: the count of a round's files by status
  (question B5: Matching files' tab counts), the page's own heading, introduction and per-group Edit links (question B5:
  the sections are in place).
- Root's review pictures of a frozen round use the fixture's round held by a job of its own (F6): the fixture has no
  round frozen for another round's job.

**Findings of the model:** today's pages 31 and 3 accepted before part B1; 19 and 4 after task B2; 12 and 6 after task
B3 (the wait box's new tab accepted with the plan's reason). Design D: 0 and 1 accepted throughout.

**Open points for the maintainer.**

- The finding "B2 rules opened from a preview", accepted in the model with question A7's reason, which named Jurors and
  voting and Statistics only: to confirm for File rules, or to give it its own answer.
- Older than this branch: `POST /admin/rounds/save` answers 403 to an admin of two contests whose session is in the
  other one (`contestPermission` without `Secured.inContest`; the page's GET switches the session first, so it takes a
  second tab), while the header's Stop, the cache's start and the preview's submit succeed for the same account.
  Fixed in the follow-up `fix/round-save-other-contest`: the save and the cut picker's `POST /admin/rounds/cut-list`
  check as the user in the round's contest (`Secured.inContest`; a new round's posted contest), and the session's
  contest is not switched.
- `round.source.preview.busy`'s "preview again", read by someone who previewed nothing (the polish list). Done on
  `fix/round-texts`: "Nothing was previewed: a job of round N is running (…). Preview when it has finished."
- File rules at 320 px in French and Russian still scrolls sideways by 10 and 26 px ("Edit source and filters…" in one
  `text-nowrap` beside the source, as before part B1); English at 390 and 320 px does not. *Gone* with that link (see
  part A's open points).
- The guide's pictures of File rules (`organizer-round-rules`, `admin-round-edit-locked`) wait for the next
  `docs_screenshots` run; `admin-round-info-rating` and `admin-round-filters-source-edit` went with what they showed.

## As built: part B2

Branch `feature/file-rules-given-out`, stacked on `feature/file-rules-tab` (#359): task B5 (the model, the code and the
specs), task B6 (the docs), then the older round form specs the full suite found posting the one form's fields for a
round given out (fourteen specs: `RulesSection` in `test/controllers/RoundFormSource.scala` names the section their
fields are about, and the examples whose meaning changed say so).

**What was built.**

- `flow.RoundActions`: `round-coi-save`, the conflicts' own Save (`RoundEditState.excludeCoi`'s locks and the save's
  refusals of the tick, in the save's order: a change of the round half applied refuses any change,
  `round.half.applied.coi.locked`; a job on the round's key, `coi.remove.distributing`, and one who judges the open
  round, `round.own.votes.changes`, only the tick: a box ticked stays theirs to untick, the new fact
  `RoundFacts.coiLeftOut`; frozen rounds take the tick as the flag, as the save does), and `round-new-files`, "Give out
  the files" (a change half applied, its key; a job on the key, `round.distribute.running`; no jurors,
  `round.new.files.locked`; what else the distribution reads, a failed fill waiting, the rounds it leaves out busy, the
  jurors unable to take the files, it says after the press). Both hidden while the round is set up or created.
  `RoundActionsSpec`; `RoundActionsParitySpec` holds `round-coi-save` to `RoundEditState.excludeCoi` and
  `RoundConflictsService.leaveOutIn` itself (as the account, rolled back) for a round of every phase with its box off
  and on and a round with a change half applied, `round-new-files` to the half-applied gate, the key and
  `RoundDistributionHandler.newFilesRefusal`.
- File rules of a round given out, for those who administer it (`RoundRulesPage.forms`): four forms, each named by its
  section's title alone (`aria-labelledby` on the `h2`'s `-title` span, not its help link), its submit inside it, its errors at its top (an `h3`). Name and track (Save,
  `round-form-save`), Which files (the source edit page's form, `id="round-form"`, multipart, posting to
  `RoundSourcePreviewController.preview` with `from=rules` and the Rounds page's filter; its upload dates read), the
  conflicts of interest's own form (Save, `round-coi-save`) and New and extra files ("Give out the files",
  `round-new-files`). The three saves post to `saveRound` with `section` (`RoundRulesPage.SavedFields`): the save binds
  the round as stored (`RoundController.storedFields`) with that section's posted fields only (an unticked box posts
  nothing: unticked), refuses first where `flow.RoundActions` refuses the section's action (File rules again, 400, the
  reason announced in the section, nothing saved), then runs the round form's save with its own checks under the
  round's lock. Each section a draft of its own (`RoundFormDraft.sectionKey`); a form of the page sent
  (`data-round-draft-home="round-frame"`: another section's button, the header's, a section's Reset form) keeps the
  others' typed text, restored with each form's notice when File rules comes back; leaving otherwise asks, and "Leave"
  drops the drafts, as the one form's.
- A refused POST of a section shows File rules with every other section as stored and the posted section with what was
  posted (`RoundController.shownForm`, the request's `RoundRulesPage.Posted`); "Give out the files" refused by the
  distribution says "The files of round N weren't given out:" (`round.new.files.not.given`), with the wait box holding
  that form (`round-form-wait.js`'s `data-form`); with nothing ticked or listed it is refused
  (`round.new.files.nothing`); given out, its success says the files are being given out (`round.new.files.started`).
- A POST without a known section for a round given out (an old tab of the one form; the setup's form posted after the
  round was given out): File rules again, 400, `round.rules.stale` at the top of the sections (`#round-rules-stale`,
  focused), nothing saved, the posted values in the sections they belong to (the filters in Which files). A section
  posted for a round still set up or created is the one form's post, as before; a section naming no round, the 404
  page.
- "Edit source and filters…" retired: `GET …/source/edit` is `RetiredRoundPages.sourceEdit` (log name `source-edit`,
  retired in 26.12.3), the old page's own check first (`RoundSourcePreviewController.mayEditSource`; an organizer the
  403 page, anyone else and a missing round the 404 page), then a 303 to `…/rules?{filter}#round-rules-files`, `from`
  and anything else dropped; a round its form could not change (not distributed, a retired contest) is redirected too,
  File rules says why (a retired contest's given-out round: Which files read, under its heading the old page's
  `round.source.preview.retired`, for those who administer it, from `RoundRulesPage.reason`). A refused preview shows File rules again with Which files and its errors
  (`RoundController.filesRefused`); Matching files' and a preview's "Edit source and filters…" lead to the section;
  `round/sourceEdit` deleted; `ErrorHandler.formBack` takes File rules' address for the preview's POST too.
- The model: `AsBuilt` (the page `srcedit` out; File rules' three section buttons; Matching files' and the preview's
  link to the section, the variant "the Which files section", File rules naming `round.source.edit.link` among its
  names), `DesignD` (question B2: the conflicts' own Save after Which files; "Give out the files").
- Keys added in the four files: `round.rules.save.new.files`, `round.new.files.nothing`, `round.new.files.started`,
  `round.new.files.not.given`, `round.rules.stale`. Removed with its last reader: `round.source.edit.title`.

**Where it differs from tasks B5 and B6.**

- The conflicts' form is its own section right after Which files, as part 1 placed it (`#round-rules-coi`, its own `h2`),
  not inside Which files' section (question B2 says "at the end of the Which files section").
- The one form's combined save (the tick with "Distribute new files" or a list in one press, the disqualify plan's Y1
  and V1) can't be posted any more: each section saves its own fields, a body that is not a form is refused before it
  is read, and the one form asks the new files with the tick only of a round still set up under the round's lock, where
  no conflicts job is queued. Held by `RoundRulesPageSpec`'s "refuse a body that is not a form before reading it …
  [F1]" and "queue no conflicts job with the new files as its follow-up from the one form of a round still set up that
  is given out while its save waits for the round's lock … [F3]". Its server path stays
  (`RoundConflictsService.leaveOutIn`'s ask, the job's follow-up); its six `CoiAuthorizationSpec` examples are skipped
  with that reason (an open point below).
- The warnings that a given-out round's texts or rating posted to the round form were not changed
  (`round.texts.not.changed`, `round.rating.not.changed`) can't be given any more: a section posts neither, a stale
  one-form post saves nothing, and since the second fix round (G1) neither does one whose round is given out while it
  waits for the round's lock.
- An admin's File rules of a round given out shows no source line where Which files is open (its form instead); the
  organizer's, and a read Which files, keep it.
- The browser test `rules-sections.spec.js` was written after the code (Jest's multi-form examples first, seen failing).

**The source edit page, each part and where it is now.**

| The page | Now |
|---|---|
| its heading "Edit source and filters" and its help link (`edit-source`) | the section's `h2` "Which files" with the same help link |
| its help line (`round.source.edit.help`) | `#round-rules-files-help`, at the form's top |
| the round's header, File rules a marked link | File rules itself, its tab text |
| File source (`round/edit/sourceChoice`: the CSV file, "Also add these files to the contest's files", "Yes, add them") | the same, in the section's form |
| Filters (`round/edit/imageFiltering`, its cut list) | the same, an `h3` |
| hidden `sourcePreview`, `toContestShown` | the same |
| the round's other fields hidden (for the cut list) | only `id`, `contest`, `number`, `roles` (`RoundSourcePreviewController.CutListFields`): what the cut list binds |
| `from` and the filter as hidden fields | the form's action (`from=rules`, the filter) |
| Preview the change | the same button |
| Cancel | none (File rules is a tab, question B7); the section's Reset form |
| a refused preview: the page again with its errors | File rules again, 400, Which files with what was posted, its errors, the cut's picker where a top N was refused |
| the GET's 409 for a round not distributed or a retired contest | Which files read (its action hidden); the old address redirects there after its check |
| the GET's 403 (an organizer) and 404 (anyone else) | the old address answers so; File rules reads the section for an organizer, refuses a juror or another contest's admin (403) |
| the upload dates (not shown; the stored window kept) | shown read only in the section (their change is part 3) |

**The setup's form, per phase** (the field names each form of an admin's File rules posts, a probe of every phase
before and after): the eight phases of a round set up or created post the same one form with the same fields; the six
of a round given out post Name and track (`id`, `name`, `section`, `trackLabel`, `trackShown`), Which files (the
source and filter fields, `id`, `contest`, `number`, `roles`, `sourcePreview`, `toContestShown`), the conflicts' form
(`excludeCoi`, `id`, `section`) and New and extra files (`fileList`, `extrasToContest`, `extrasToContestConfirmed`,
`newImages`, `topUpWaiting` where shown, `id`, `section`), each where its action is offered (held: Name and track only).

**Statements per GET** (`RoundFrameSpec`, an admin of an open round of three): File rules 46 before, 45 after; an
organizer's 17, as before.

**The full suite** at the branch's last code commit: 5,272 examples, 5,257 passed, 15 skipped (part 1: 9; the six of the
combined save above), 1 pending; the flow module's 214.

**Findings of the model:** today's pages 12 and 6 accepted before; 8 and 6 after (gone: B1 of a preview's "Edit source
and filters…" with its own origin, B2 of Jurors and voting and of Statistics opened from the source edit page, O1 of its
"Preview the change" shown while the round is held by its job; B2 of File rules opened from a preview stays accepted,
now also on the preview's own link, with question B7's reason). Design D: 0 and 1 accepted, unchanged.

**The fix round** (after the whole-branch review). The review found two Important points, both in the save: a JSON
body reached the one form's save with its section and round read from a map the binding did not read, and a section's
save wrote columns of other sections as read before the round's lock; and the browser tests failed on Matching files'
link to the section. As built:

- F0: `review.spec.js` holds Matching files' "Edit source and filters…" to `…/rules?{filter}#round-rules-files`, and
  the page to no other link of its own to File rules.
- F1: the save and the source preview refuse a body that is not a form before reading it (`FormFileParser.isForm`,
  `RoundController.notAForm`: the 400 page, `form_refused` with `error.invalid`), so that the section, the round, the
  binding, the token, the re-apply and the filter read the one map; a query string's `section` decides nothing (the
  binding reads the body of a POST). Before this branch (51df4d4e) a JSON body was bound and saved as the one form,
  its re-apply, token and filter unread; it is now 400 for a round set up too.
- F2: the Gatling simulations that save an existing round post its section (`name`; `new-files` for "Distribute new
  files").
- F3: under the round's lock a section writes its own columns only: the name as the row has it but for Name and track,
  the box only from the conflicts' section, the new files' ask only from the one form of a round still set up.
- F4: the conflicts' tick refused under the lock answers as its first refusal (File rules again, 400, the reason in
  the section, nothing "saved"); "Give out the files" refused after its commit says "The files of round N weren't
  given out:" and why, in the section, nothing "saved".
- F5: the wait box holds the form whose POST was refused (New and extra files', else the round form).
- F6: the model lists Which files' source line for an admin also in the phases given out (where its preview is
  refused); no finding changed.
- F7: a retired contest's given-out round: Which files read says why, with the old page's key.
- F8 to F10: `round.rules.stale` states no cause; the Russian keys' "раздан"; the guide's What's new; the forms named
  by their section's title alone; `sourceEditNote`'s `asButton` and `CoiFormCrash` removed; a repeated `section`
  names no section (the stale 400).
- F9's tests: `RoundRulesPageSpec`'s table of the three sections × the six phases given out × the box off and on, on
  a round of non-default values everywhere (the whole row, jurors, criteria, jobs before and after); crafted sections,
  multipart, another contest's round; `RoundActionsParitySpec` pins the checks of `RoundService.distributeNewFiles`
  that its "Give out the files" copies; `rules-sections.spec.js` submits each of the four forms and reads its body.
- The second fix round (the re-check's Minor points and CodeRabbit's threads). G1: the one form's save that finds its
  round given out under the round's lock (by someone else: this save gives out nothing before its commit) is rolled
  back and answered as a stale post, 400 with `round.rules.stale`, nothing saved or queued. G2: "Give out the files"
  that resumed a failed distribution waiting for its Retry instead of its list answers 200, headed
  `round.new.files.resumed` ("its failed distribution was resumed instead"), the list kept in the form to send again
  (`round.new.files.resumed.kept`), not "weren't given out". Also: New and extra files' "Yes, add them" no longer
  exempted by a box of Which files' form, which it doesn't send (G5); "Give out the files" refused after its commit shows
  what it posted, read and escaped, under the reason (`#round-rules-new-files-posted`, `round.new.files.posted`; G6);
  the conflicts' tick refused under the lock posts one box, and its section shows the stored setting read with the
  reason. The examples now assert the values a section applied (G7), read the row after each crafted request (G8) and
  require each interleaved request to be seen waiting for the lock (G9).
- The full suite after the fix round: 5,281 examples, 5,266 passed, 15 skipped (as before), 1 pending; the flow
  module's 214.

**Open points for the maintainer.**

- The one form's combined save of the conflicts' tick with new files (Y1, V1) is reachable by no request: remove
  its server path, or offer the combination again (for example "Give out the files" queued as the conflicts job's
  follow-up while it runs). Removed, these go (the review's list): `RoundController`'s `newFilesAsk`, the `ask`
  parameter of `leaveOutConflictsIn`, the `notAsked` branch, `queuedWithJob`, `coi.then.distribute` in
  `leaveOutConflictsDone`; `RoundConflictsService`'s `leaveOutIn`'s `ask`, `LeaveOut.notAsked`, `queueIn`'s `ask`;
  `RoundConflictsHandler`'s `NewFilesAsk`, `ThenParam`, `thenOf`, the follow-up step, `followUpRefused`, the four
  `job.error.coi.then.*` keys; `RoundDistributionHandler`'s `newFilesFollowUp`, `followUpRounds` (and
  `newFilesRefusal` once the parity spec's `round-new-files` is held to another function);
  `round/files/disqualified.scala.html:71-75`; the `newFiles: not_distributed` end entry and its text in
  `RoundChangeText`; the keys `coi.then.distribute`, `coi.then.refused`; the six skipped examples and the follow-up
  examples of `RoundFilesDisqualifiedSpec`, `RoundConflictsHandlerSpec`, `TestConflicts`.
- Matching files of a round given out keeps "Edit source and filters…", now a link to File rules' Which files: a
  second way to that tab from a tab's page, kept so that nobody loses it. Keep or drop it with the Rounds row (step
  6); `RoundActionsPagesSpec` excludes it by name until then, and says so.
- The acceptance of "B2 rules opened from a preview" on the preview's "Edit source and filters…" (question B7's
  reason) is the build's: to confirm.
- On a round held by its job, the conflicts' and the new files' reasons are the save's words, "its files are being
  distributed", also for a job that changes its jurors (`coi.remove.distributing`, `round.distribute.running`): wording
  for the polish list.
- While a conflicts job holds the round, New and extra files is read, does not say to come back, and the page does
  not refresh when the job ends: for the polish list.
- `RoundActionsParitySpec`'s tripwire for `round-new-files` scans `RoundService.distributeNewFiles`' source for a set of
  names, so a second `require`, another `throw` or a refusal of a new result type passes unseen: to be replaced when the
  clean-up re-points the action (task C3).
- Dead since this part, for the clean-up (task C3): `RoundEditState`'s `round.filters.locked.source.edit` and
  `.source.note` (shown by no page now), `round/edit/imageFiltering`'s `sourceEditUrl`, the two warnings above.
- The guide's pictures that change, for the next `docs_screenshots` run: `admin-round-edit-locked` (Which files, its own
  form) and `admin-source-preview` (taken from File rules' Which files).

## As built: part B3

Branch `feature/file-rules-upload-dates`, stacked on `feature/file-rules-given-out` (#360): tasks B7 and B8.

**What was built.**

- B7, the preview: Which files of a round given out has the upload-date rule as fields (`round/edit/uploadDates`, its
  three choices and the custom days, `preview = true`), in its own form, posted with the source and the filters to
  `RoundSourcePreviewController.preview`. The upload fields are among the keys the POST takes from the request
  (`RoundSourcePreviewController.UploadKeys`, part of `FilterKeys`), so a refused preview shows them as posted. The POST
  computes the posted window as a re-apply does (`EditRound.uploadWindowOf`: "Use contest upload dates" takes the
  contest's dates as they are when previewed; a custom range in the contest's timezone); a refusal (a first day after
  the last, a malformed day, the contest's dates where it has none) is File rules again, 400, at the field with the
  round form's keys, nothing queued. A form without the choice (an older page) previews the round's own window. The
  cut is ranked by the posted window; the job keeps it (`params.uploadWindow`, and `baseUploadWindow`), and
  `SourcePreview.proposedOf` and `baseRoundOf` read them (a preview from before them: the round's own window).
  "Use contest upload dates" whose contest's dates differ from the round's saved window says so
  (`round.upload.contest.changed.preview`). `round.upload.locked` is shown on no page: the setup's one form, where the
  rule is read only, shows the stored rule without it.
- B7, the categories: where the preview sets another window than the round's (`Prepared.datesChanged`), a file of the
  round that fails only the new dates (first uploaded before or after them, or with no upload time on Commons; every
  other rule passed) is `outside` (no work recorded) or `outside_voted` (work recorded): `classifyWindow`'s `outside`,
  a subset of its failing files, from `RoundDistributionHandler.outsideDates` (a list by its proposed version's
  dispositions `early`, `late`, `no_time`; a top N by its ranking under the round's saved dates, `State.rankedSavedDates` (the fix round, X5); any other
  source by its candidates and per-image filters without the date rule, then each file's first upload). A file a filter
  removes as well is the filter's removal (as a file failing a filter and a conflict of interest, or a filter and an
  unchecked upload, is). Both categories are removals (`Category.Removals`, the fingerprint's digests); the page has one
  tab for them, "Leaving: outside the upload dates", with its count, the voted ones as its sub-count, and a row of the
  summary ("Files outside the new upload dates"); the settings table has the rule's row in File rules' words. A preview
  of the round's own window classifies as before.
- B7, the apply: the stored preview's window decides (nothing posted at the apply does). Its `uploads` step looks up
  the first uploads not checked yet of the candidates and of the round's own files, as for a list; its `commit` writes
  the window with the filters (`Round.updateFilters`), in the change log's entry (`uploadDates`, from and to, path
  `source_edit`, its counts with `outside` and `outsideVoted`); `remove` takes the files outside the dates out as any
  removal: without work they leave, with work by the voted choice (one choice for the filters' and the dates' voted
  files: `Diff.votedRemovals`, the service's and the form's), the same tables, lock order, change log and jurors' notice.
  What a wider window lets in is added by the follow-up "Distribute new files", pinned to the new settings.
- B7, staleness: the existing check covers a changed window: the settings hash (`RoundService.canonicalSettings`) has
  held the window since R3a, so another apply, a re-apply or a hand's change of it makes the preview stale
  (`stale.settings`); a second preview `stale.newer`; a fill `stale.fill`. Votes since: `votedSince` and the commit's
  recheck read the date removals without votes too.
- B8: a new round's form (its GET) starts at "Use contest upload dates" where the contest has upload dates, else at
  "No date rule" (`RoundController.roundFormView`, from the contest the form reads already: no statement more); a form
  shown again keeps what was posted; a saved round keeps its rule on File rules and on a re-apply. One form for every
  source, so a round that takes its files from previous rounds has the same default. No path prefills a "new round like
  this one"; the form's `?topImages=` keeps the default.

**Where it differs from tasks B7 and B8.**

- A file outside the dates with votes follows the apply's voted choice, as a voted file a filter removes does (R4's
  "a separate explicit choice for voted files"); the plan said "takes the files outside it out with their votes".
- A file of the round whose first upload stays unknown after the lookup is kept ("Kept: upload time not checked"), as
  a source change with a rule keeps it today; decided by the maintainer on 2026-12-09 ("Keep", below).
- `docs/user/round-files-running.md` has the change's section (`a-edit-upload-dates`), the guide's `round-files.md`
  the default and a link there.

**Statements per GET** (`RoundFrameSpec`, an admin of an open round of three): File rules 45 before and after; an
organizer's 17, as before. The preview page reads no statement more (its new tab, counts and settings row come from
the job's row); the new-round form neither (its default from the contest the form read already).

**Queries.** One new statement, `DistributionSource.listDatedOut` (a list version's files left out by the dates, over
`round_source_file` by its primary key, `source_id` and `page_id`, in chunks of 1,000); the rest reuse the evaluator's
statements (`candidates`, `firstUploadsOf`, `rankRows`). None of `QueryPlanSpec`'s statements changed.

**Findings of the model:** unchanged, today's pages 8 and 6 accepted, design D 0 and 1: the preview's tabs are one
control of the model (`round-source-preview-tab`), and the lock's note none.

**Decided by the maintainer on 2026-12-09: Keep.** A file of a running round whose first upload is still unknown after
the apply's lookup, when the change sets a window, stays in the round ("Kept: upload time not checked"), with its votes,
until a later preview's lookup learns its first upload. The other two options: take it out (a file, with its votes if
so chosen, leaving because Commons did not answer), or refuse the apply while any stays unknown (every change of the
round blocked while one file has no history on Commons). The kept files are on record (the fix round below): the
change log's entry counts them (`counts.keptUnchecked`), and Matching files says how many the round has under its
rule. A re-apply of a round in review leaves such a file out, but a round in review has no votes.

**The fix round after the whole-branch review and CodeRabbit** (`fix-brief`'s X1 to X9).

- X1 (CodeRabbit): a top N whose ranked files are not checked yet could not preview a date rule: the POST's cut check
  ranks without them (no candidates, above all, a tie). Now the POST refuses only an N below 1 while files it ranks are
  not checked (`RoundController.checkCut`'s `afterLookup`; a threshold stays one since the second fix round);
  the preview's job checks the cut once its `uploads` phase has asked Commons (`RoundSourcePreviewHandler.cutRefusal`,
  at its `rank` phase, by the round form's rules and `cutInTie`), and fails with the form's message, nothing proposed.
  A dated top N's preview ranks n + 1 files once more for it.
- X2 (CodeRabbit): a list round gaining a rule counted a member its version left `unknown` as a removal: the keep-check
  read the fill's candidates (`eligible` only). It reads `listCandidates(…, unknownToo = true)` now; the fill's
  candidates are unchanged, and a file of unknown upload is never an addition.
- X3: the apply form's row "Voted files that no longer match" counts every voted removal, the filters' and the dates'
  (`Diff.votedRemovals`), with their cast votes, as its legend and warning; "Files outside the new upload dates" keeps
  its sub-count.
- X4: the kept files on record: `counts.keptUnchecked` in the change log's entry (the recheck's `unchecked` count; no
  page shows a source edit's counts), and on Matching files, under the rule of a round given out, one line with the
  number of the round's files `in` it (not exceptions, not deleted) whose first upload is not checked
  (`RoundImageJdbc.uncheckedUploadsIn`: `round_image` by its primary key's prefix `round_id`, each image by its primary
  key), read only for a round with a rule whose files' change can be previewed (the second fix round, Y5).
- X5: "outside the upload dates" for a top N is a member that leaves and would have stayed under the round's saved dates
  with the other proposed settings: `State.rankedSavedDates`, the ranking by the saved window (none: without a rule),
  in place of the ranking without dates; the same one extra ranking as before.
- X6: the tab "Leaving: outside the upload dates", the summary's row and the apply form's row only where the preview sets
  new dates (`PreviewView.newDates`: other than the round's, and not none); elsewhere `?show=outside` shows the first
  tab, as an unknown tab does. The model's `round-source-preview-tab` is generic ("its tabs"): no change.
- X9: `remove` no longer computes the files outside the dates (`classifyWindow(…, withOutside = false)`): one
  `candidates` and one `firstUploadsOf` less per window (a commit step of one window, 12 files: 54 statements, then 52).
- X7: specs for the parts without one, and a browser example (`source-apply.spec.js`, the fixture recording every file's
  first upload in UiShotsServer); X8: texts and guides.

**The second fix round** (`fix-brief-2`'s Y1 to Y5, after the reviewer's re-check):

- Y1: the job's three cut refusals are stored and shown as the form's text: `top.n.no.candidates` and
  `top.n.above.all` joined the tie keys in `JobError.RefusalKeys` (as `RoundSourcePreviewHandler.CutRefusalKeys`).
  Only the source preview's job stores these two; the fill's backstop stores only the tie keys, so no other job kind's
  page changes.
- Y2: a cut posted as a threshold stays a threshold while the check is deferred (`kept.stored(n)`, as without the
  deferral): a form left as it is previews "Nothing changes", also while a ranked file is not checked or Commons never
  answers for it; the job checks only a top N's cut.
- Y3: the apply's recheck checks the cut too (`RoundMembershipHandler.recheck`, at its `rank` phase): a lookup that
  makes the cut one the form refuses ends the apply out of date (with a reason of its own, `stale.cut`), nothing saved; the next preview says
  why. The follow-up fill and its `topNChecked` backstop are unchanged.
- Y4: a preview that failed on a cut refusal shows the message first, with "Edit source and filters…" back to Which
  files (the Rounds filter kept). The page of a done preview has no way to open the form with the proposed settings
  ("Preview again" posts them to a new preview), so the failed one offers only that link; its Retry stays below it,
  as a fill's refusal keeps its Retry.
- Y5: the Matching files line (and its statement) only for a round whose files' change can be previewed
  (`SourcePreview.editable`, its contest not retired, as the preview's page asks it), no longer for a round held in
  review or finalized; its text says where the files are listed (the preview's tab "Kept: upload time not checked")
  and that a file Commons has no upload history for stays there. The guide no longer says the change log shows the
  count (no page shows a source edit's counts).

**Statements per GET** after the fix rounds: Matching files of a round with a rule whose files' change can be
previewed (open or stopped), one more (the count of files not checked: 38 for three files, `RoundUploadDatesSpec`);
without a rule, while set up, held in review, finalized or cancelled, as before (37, `RoundFrameSpec`). The preview page
and File rules as before.

**Open points for the maintainer.**

- A round saved with "Use contest upload dates" whose contest's period changed since proposes the new dates on every
  preview, also one that changes only a filter, and is refused while the contest has no period until Custom (or no rule)
  is chosen: a consequence of B7 point 1 (the contest's dates as they are when previewed).
- Setting a rule for the first time on a round of all contest files looks up every unchecked file of the contest (the
  preview's and the apply's `uploads` phases), which may take long on a large contest.
- A POST with `uploadRuleShown` and no `uploadRule` proposes no rule, as the round form binds it.
- Dead since this part, for the clean-up (task C3): `round.upload.locked` and `RoundEditState.uploadDates`' `Locked`
  (shown by no page), with `UploadLockedKey` (`RoundEditState.Keys`); check the CSS rule
  `.wlx-rules-section #round-upload-saved > h3`.
- Older than this branch: `views.RoundStatTableViewSpec` runs a query through `GalleryService.othersVotesVisible` (the
  template asks whether the viewer sees others' votes), so it fails when run alone ("Connection pool is not yet
  initialized") and passes only with database specs in the same JVM.
- Older than this branch: `bs.FieldView` renders a constraint's number through the messages, so `maxlength="32"` of an
  upload day's field becomes a region's name (seen on a refused preview); a small fix of its own.
- The guide's pictures that change, for the next `docs_screenshots` run: `admin-round-edit-locked` (Which files with its
  upload dates; its alt text names them now), `admin-round-upload-dates` (a new round's form, its default) and
  `admin-source-preview` (taken from File rules' Which files); no new picture.

## As built: part C1

Branch `feature/rounds-row`, stacked on `feature/file-rules-upload-dates` (#361): task C1 in four commits (the row with
the model and its specs; the stylesheet and the browser tests; two fixes of the name's width beside the menu's button,
found on the guide's pictures and by the icons' line-up test), task C2 (the docs).

**What was built.**

- The round's name is a link (question C1): while the round is set up, to the tab of its next step
  (`flow.RoundMenuRule.nameTab`, from `RoundMenuRule.next`, which agrees with both models' `next`: Matching files while
  its files are matched or none matched, File rules for a re-apply that did not finish, Jurors and voting once ready);
  otherwise Statistics, also for a creation that failed, was cancelled or did not finish. Where the next tab is not a
  link for the viewer, Statistics: an organizer's Jurors and voting is text while the round is set up, so a ready
  round's name would lead an organizer to Statistics (the Rounds page refuses organizers, before and after: no
  organizer sees the row).
- One menu of the round's tabs beside the name (question C2, option (a)): a button "Tabs of round N"
  (`rounds.tabs.menu`, with the same tooltip, as compact as Start and Stop) opening a Bootstrap dropdown of links
  (`round/tabsMenu`, no `role="menu"`, Bootstrap's keys: Enter and Space open it, Escape closes it and returns focus,
  the arrows move between the links). Its items are `RoundHeader.Row`'s tabs, `RoundHeader.tabsOf` for the viewer with
  no tab marked: the values the round's header renders. Numbered while set up (an ordered list); a tab not open yet is
  text with its reason, visually hidden, as in the frame. The Actions column, its header and its three icon links
  (`.round-stat-link`, `.round-edit-link`, `.round-jurors-link`; `.round-info-link` went in part B1) are gone from the
  page, the stylesheet, the scripts and the tests.
- The next step's words (question C3): "Next: matching files" (`round.next.files`, reworded from "Check the files"),
  "Next: file rules" (`round.next.rules`, new, in place of "Edit round N"), as "Next: jurors and voting".
- Root's Release of a round left frozen posts the Rounds page as its origin (`from=rounds`) and the filter
  (`RoundOrigin.fields`): it lands on the list as filtered. Before, its form posted neither, and
  `RoundJurorsController.releaseFreeze`, with no origin, landed on the list without the filter (finding 21). The POST,
  its permission and what it reads are unchanged.
- The table scrolls sideways in its own box on a narrow screen (`.table-responsive`), which would clip a menu
  positioned inside it: the menu is positioned against the window (`data-bs-popper-config='{"strategy":"fixed"}'`,
  Popper's fixed strategy, Bootstrap's own way for a dropdown in an overflow box). The button is right after the name
  in the name's flex line (icon, name, button, then the track chip, which goes to a line of its own when they don't
  fit); the name's width is the cell's less the icon's and the button's room (`--wlx-tabs-menu-room`, 3rem), and it
  wraps anywhere, so a name of 200 characters without a space keeps the button beside it, inside the row. On a phone
  the name's cell keeps 17rem (14rem before), so that the name beside the button still reads by lines
  (`rounds-filter.spec.js`: the 85-character name in four lines at most at 390 px).
- `RoundController.rows`: each round's phase (`RoundPhases.of`, from the latest jobs, holds, rounds left frozen and
  setup steps the page read already; a round in review's "none matched" from its setup step) and viewer
  (`RoundViewers.of`, no statement for those who open the page), then `RoundHeader.row`. The row carries its phase as
  `data-phase` for the specs.

**Where it differs from task C1.**

- The Job column's "Matching files: N" of a round in review is text since the fix round (F4 below): its link to
  Matching files went, the menu's Matching files (and while the round is set up its name or its next step's button)
  leading there; the count stays.
- The model's acceptance of the next step's button beside the menu's tab of the same page (D1, three findings in each
  model, design D §9, 1's reason) is the build's: §9, 1 says the next step's button stays in the row, the rule D1
  counts it.
- The click counts: "change the source or filters" is 3 by the model's fewest way, unchanged (Matching files' line of a
  change already previewed, then the preview's Apply); a first change through the menu's File rules takes 4 (3 before,
  by the Actions column's File rules). "Change a running round's settings" rises too.
- The model needed two fields: `Link.after` (a link a click after a control of its page, the menu's button, counted by
  `Stats`, checked by `Validation`) and `Shown.built` (a link whose address a controller builds, which the view scan
  does not look for in the template, as the round menu's links). `Stats` takes the fewest clicks also where a page is
  first reached by a longer way (a link after the menu's button listed before a direct link).
- The browser test of a 200-character name without a space makes the frame contest's long name (200 characters with
  spaces) one word in the page before it measures; no fixture has such a name.

**The row's controls, before and after, per viewer.** The Rounds page opens for root, a contest's admin (also one who
judges the open round) and a series admin with the derived Admin role; it refuses an organizer, a juror, another
contest's admin, an inactive membership (403) and the signed out (sign-in), before and after (`RoundMenuParitySpec`).
Those who open it see the same row: root has Release and Abandon besides.

| Control | Before | After |
|---|---|---|
| The round's name | text | a link: its next step while set up, else Statistics |
| Statistics | an icon link, every phase | the menu's link, every phase |
| File rules | an icon link ("Edit round N"), every phase | the menu's link, every phase |
| Jurors and voting | an icon link, given out (held included) | the menu's link where the frame's tab is one: ready, being created, given out, held; text with its reason while the files are matched, none matched or a re-apply did not finish |
| Matching files | the source line's link; "Check the files" at step 2; the review line's link while ready | the source line's link, the menu's link, "Next: matching files" at step 2; the review line's count as text |
| Next step | "Check the files", "Edit round N", "Next: jurors and voting" | "Next: matching files", "Next: file rules", "Next: jurors and voting" (same targets) |
| Start, Stop (POST `setRound`, with the filter) | given out or held | unchanged |
| Find the matching files again (POST, with the filter) | cancelled or unfinished creation meant for review, no jurors | unchanged |
| A job's status line, Cancel and Retry (POSTs) | as `RoundJobGate.cancellable` | unchanged |
| Abandon the change (root, POST with `returnTo`) | a failed change after saving | unchanged |
| Release (root, POST) | left frozen; landed on the list without the filter | left frozen; posts `from=rounds` and the filter, lands on the list as filtered |
| The flash's link to the Disqualified tab | after a save that disqualified files | unchanged |
| Root's checks of all rounds (POSTs, under the list) | root | unchanged |

No POST changed its route, permission or fields read. Nobody gains a page: the menu's Jurors and voting while the round
is being created and ready opens the page the round's own tabs open (`RoundMenuParitySpec`, every phase and account).

**Where the name leads** (`RoundMenuRule.nameTab`; root, an admin, one who judges the open round and a series admin
alike): matching or none matched, Matching files; a re-apply unfinished, File rules; ready, Jurors and voting; being
distributed, its creation failed, cancelled or unfinished, given out, held, frozen for another round or left frozen,
Statistics. An organizer (no row: the page refuses them): Matching files, File rules, Statistics while ready, then
Statistics.

**Statements per GET** of Rounds (`RoundsRowSpec`, an admin, a round of each phase): 23 for 15 rounds and 30 for 30
rounds before (6b4e101b) and after. The seven more for fifteen more rounds are the page's reads per round of before:
the matching files of the ready and the no-files rounds (`RoundController.setupSteps`, one each), the saved stop of the
held-stopped round (`RoundJobHold.of`, one) and the jurors of the cancelled and the unfinished creations
(`User.findRoundJurors` for `RoundStartBlock.mayFindFilesAgain`, two each). The row's phase and tabs read nothing for
these rounds. `RoundController.rows` had one fallback read: a round in review whose setup step gave no count of its
matching files (its latest job is not its distribution's) read them (`RoundNextStep.inCount`), as its own pages do;
`RoundsRowSpec` sets one up by writing the job's row itself (after a failed re-apply, an ended job of another kind on
the round's key). No action found produces such a job on a round in review: an add of a juror there writes no job, and
the other job kinds refuse a round being set up. Since `fix/rounds-page-reads` (2026-12-10) the page reads 14
statements for 15 rounds and 14 for 30 (22 and 29 before, with a sign-in's session): the latest jobs of every kind in
one read, and the matching files, the saved stops and the jurors each in one read for all the rounds that need them.
The fallback's count is in the matching files' read (`RoundController.filesIn`, `RoundImageJdbc.statusCountsOf`):
`RoundsRowSpec`'s contest of that one round reads 10 statements, then 11 with the job, the one more being that read,
which no round needed before. The plans of the new reads (`EXPLAIN` on the test MariaDB 10.6 with synthetic rows, the
branch's review): `JobJdbc.latestBySubjectsOfKinds` a range scan on `job_subject_idx` at 60k jobs (a full scan at
4.8k, as the per-kind read it replaces); `RoundImageJdbc.statusCountsOf` a range on `round_image`'s primary key at 400k
rows; `User.roundsWithJurors` a dependent `EXISTS` on `vote_round_jury_rate_idx` per round, its `round_user` branch
materialised; `JobJdbc.activeByDedupeKeys` a range on `job_active_dedupe_uidx`.

**Findings of the model:** today's pages 8 and 6 accepted before, 3 and 9 after (gone: D1 of the two links to File
rules, F1 of Release without the filter, N1 of "Check the files" and of "Edit round N" twice; come, accepted: D1 of the
next step's button beside the menu's tab of the same page, for Matching files, File rules and Jurors and voting); left:
16, 22, 30. Design D 0 and 1 before, 0 and 4 after (the same three D1, accepted). **Clicks from Rounds** (today's pages
and design D alike): add a juror, reassign a juror's files and change the jurors per file 3 to 4; change a running
round's settings 2 to 3; change the source or filters 3 by Matching files' line of a change already previewed, 4 for a
first change through the menu's File rules (3 before, by the Actions column's File rules); distribute, pause or resume
and disqualify unchanged (2).

**The guide's pictures that change** (the coordinator's `docs_screenshots` run): `admin-rounds-actions` (now the first
round's Number, Name and Active columns with the menu of its tabs open), `admin-rounds-list` (the row: the name a link,
the menu's button, no Actions column) and `admin-track-chips` (the table's start, its names now links); perhaps
`admin-rounds-type-menu` (its crop is the Type menu, over the table's top). No new picture.

**Open points for the maintainer.**

- The model's acceptance of D1 for the next step's button beside the menu's tab (above): to confirm.
- Unused since this part, for the clean-up (task C3): `rounds.actions`, `rounds.action.stat`, `rounds.action.edit`,
  `rounds.action.jurors`, and `round.review` (its last reader was the Job column's link, F4).
- A round in review whose latest job is not its distribution's (above) shows the setup step its distribution job gives
  (for instance "re-applying its filters failed" with "Next: file rules") in its Active column while its phase, its name
  and its menu say ready: two readings of one round (the Active column's state is `setupSteps`', from the latest
  distribution job; the phase is the latest job's). The round's own pages showed both before this part (the header
  "step 3 of 3: choose jurors", the bodies the unfinished re-apply, whose refusal of Distribute is the one that
  holds); inside one row of Rounds they are new with the menu. Only a job row written by hand reaches it, as far as
  the review found. Fixed in the follow-up `fix/round-one-reading`: one reading, the one Distribute's refusal holds
  (`RoundService.reviewJury` reads the latest distribution job). A round's start block (`RoundStartBlock.of`) is read
  from its latest distribution job everywhere: its phase (`RoundPhases.of`), the Rounds row's Active column and menu,
  the header's state, the facts (`reapplyCancelled`) and a refused start (`RoundStartBlock.of(round)`); a job of
  another kind on the round's key, newer or not, changes none of them. The round of the example reads "re-applying
  its filters failed" in its row and its header, its name leads to File rules and Distribute is refused, as its pages'
  bodies said; `RoundController.rows`' fallback read of the matching files went (the Rounds page reads no statement
  more for such a round). No round reached by an action changes: other job kinds refuse a round being set up.

**The fix round** (after the whole-branch review of PR #362, F1 to F6):

- F1: between a phone and a desktop (576 to about 900 px, more in Ukrainian, Russian and French) the table gave the name's
  column its smallest width, which `overflow-wrap: anywhere` makes one character: names broke one letter a line, the
  menu's button under them. The name's cell keeps `min(17rem, 100vw - 6rem)` at every width (17rem but on a narrow
  phone), so an ordinary name reads by words beside its icon and button; the table scrolls in its own box where the
  columns don't fit. Measured after the fix, Chromium and Firefox, en, uk, ru and fr, at 320, 390, 576, 640, 768, 900,
  1024 and 1366 px, on the frame contest and the round icons contest: no name broken inside a word, every button on
  its name's first line and inside the window, the page never scrolling sideways; the name's cell 224 px at 320, 272 px
  from 390 up to where all columns fit (900 px in English, 1024 in the others), wider above. `rounds-filter.spec.js`
  holds it at 640 and 768 px in Ukrainian.
- F2: the 200-character name's example now fails without either rule of the name: without `overflow-wrap: anywhere`
  its cell is wider than the window and the buttons leave it; without the name's width rule the button falls under the
  name. Both shown with the stylesheet so edited, in both engines, then restored.
- F3: at 320 px every row's button is inside the window before anything is scrolled (the name's cell 224 px).
- F4: the Job column's "Matching files: N" is text (above); the model's link left `AsBuilt`, and its D1 of Matching
  files now says "while the round is matching, nofiles", true of the page. No acceptance is hidden behind another: each
  of the three accepted D1 has one accepted link (the next step's button).
- F5: an inactive round's name is in the secondary grey with its row (`.table > tbody > tr.wlx-round-inactive
  .wlx-round-name`): 4.5:1 or more on the page and the stripes in both modes, measured by `rounds-filter.spec.js`'s
  look check on the name itself.
- F6: these texts, `RoundsRowSpec`'s comment and the fallback's example, `snippets/startStop`'s comment.

The guide's pictures that change after the fix round (the docs-mode run of `docs-screenshots.spec.js`, looked at):
`admin-rounds-list` (the names on one line beside their buttons, the inactive round's name grey, "Matching files: N" as
text), `admin-rounds-actions` and `admin-track-chips` (the name's link grey in an inactive row); perhaps
`admin-rounds-type-menu`.

## As built: part C2

Branch `cleanup/round-pages`, stacked on `feature/rounds-row` (#362), PR #363: task C3 in six commits, by theme (D1, D2
with the model, `RoundOrigin`, the dead keys and helpers, a spec of D2 the full suite found, the docs); then the merge
of #362's fix round with `round.review`'s removal (two commits), the fragment's PR number, and the fix round after the
whole-branch review (G1 to G6 below, five commits). It changes nothing a person can see but D2, and, for a conflicts
job an older build stored with the combined save, its end entry's words (G2).

**What the "As built" sections left for the clean-up, and what became of each** (each removal after a search of `app/`,
`conf/routes`, `public/`, `flow/`, `test/`, `browser-test/`, `docs/user/`, `scripts/` and `HelpLinks`, and of the
prefixes keys are built from):

| Left by | Item | Now |
|---|---|---|
| B2 | the combined save (the list under "Open points") | removed (D1, below) |
| B2 | `RoundActionsParitySpec`'s scan of `distributeNewFiles`' source | replaced: the action held to `RoundService.distributeNewFiles` itself, every phase (D1) |
| B2 | Matching files' "Edit source and filters…" and `RoundActionsPagesSpec`'s exclusion of it | removed (D2) |
| B2 | `round.filters.locked.source.edit`, `.source.note` | removed: `RoundEditState.filters` is Editable or `round.filters.locked` (a round given out changes them in Which files' own form) |
| B2 | `round/edit/imageFiltering`'s `sourceEditUrl` | removed, with its "Edit source and filters…" row |
| B2 | `round.texts.not.changed`, `round.rating.not.changed` | removed, with the save's two warnings (`textsDiffer`, `ratingDiffers`): no request reaches them (a section posts neither; a stale one-form post saves nothing) |
| B2 | `CoiFormCrash` | gone already (B2's fix round) |
| B3 | `round.upload.locked`, `RoundEditState.uploadDates`' `Locked`, `UploadLockedKey` | removed: `uploadDates` had no reader |
| B3 | the CSS rule `.wlx-rules-section #round-upload-saved > h3` | stays: the setup's one form still shows the saved rule read (`#round-upload-saved`, its `h3`) inside Which files where its re-apply is not offered by `RoundEditState` though the section is open |
| B3 | `round.to.contest.state`, `.change` (Round info's line, found by the search) | removed |
| C1 | `rounds.actions`, `rounds.action.stat`, `rounds.action.edit`, `rounds.action.jurors` | removed (`rounds.action.start`, `.stop` and their `.when.job.ends` stay: Start and Stop's labels) |
| plan | `round.info*` | `round.info.files.dq` stays (File rules' "N disqualified", `RoundRulesPage.Keys`); no other key left |
| plan | `rounds.action.info`, `.wlx-round-info*` | gone already |
| plan | `round.back.info` | removed with `RoundOrigin.Info` |
| plan | `round.back.form` | stays: `RoundOrigin.Rules`' Back text ("Back to File rules"), a preview opened from File rules |
| plan | `round.source.edit.*` | `round.source.edit.link` stays (the preview's two links), `round.source.edit.help` stays (Which files' help line); `.title` went in B2 |
| plan | `round.form.texts.elsewhere`, `round.form.rating.elsewhere` | removed |
| plan | `edit.round`, `edit.round.n` | stay: File rules' title and `h1` where the round has no header (a refused save shown after the round was deleted) |
| plan | `RoundOrigin` (question C4) | `Info` removed; the landings by `RoundOrigin.landing` and the new `landingOf`; `RoundOrigin.Back` and its text only for the preview (`Back.without` and the second `url` removed) |
| plan | finding 16 | accepted in `AsBuilt` with design D's reason |
| plan | `RetiredRoundPages`' doc | question C5's rule written |
| C1 (#362's fix round) | `round.review` | removed after #362's fix round was merged in (the Job column's "Matching files: N" is text); the merge left nothing else without a reader (`RoundNextStep.CheckFiles` stays: the row's `data-step`; `.round-review` stays: the Job column's line) |

**D1: stored rows.** A `round_conflicts` job an older build stored with `params.then` (the combined save's ask) runs as a
plain conflicts job: its params' and state's extra fields (`then`; `verified`, `followUpRefused`) are read and ignored,
queued or running it ends Done with no distribution queued, failed its Retry finishes it so, cancelled it has the plain
note (none before its first step); its end entry, when it finishes, fails or is cancelled after its start, says the new
files asked for with it were not given out and where to give them out (`newFiles: not_distributed`, the reason
`job.error.coi.then.removed` with the round's number: the fix round's G2, below); done, the Disqualified tab no longer shows the
refusal of its follow-up, as it shows no done job. An end entry it wrote keeps its words: `RoundChangeText` still renders
`newFiles` (`round.change.coi.newfiles.*`) and its reason, among them the four `job.error.coi.then.*` keys, kept for that
(`RoundChangeText.LegacyNewFilesReasons`). Examples: `RoundConflictsHandlerSpec`'s four stored-row examples and
`RoundFilesDisqualifiedSpec`'s, written first and seen failing on the code before them.

**D1: no check lost.** The dry run in `RoundConflictsService.leaveOutIn` (`newFilesRefusal`) refused nothing a person
could meet: the one form asked the new files with the tick only of a round still set up, which `queueIn` refuses as being
set up before any job, and the refusal was returned only with a job queued. The job's follow-up step and its locks, the
`notAsked` branch, `queuedWithJob` and the tab's lines served the removed path only. "Give out the files", the path that
remains, is refused by `flow.RoundActions` on the page (half applied, a job on the key, no jurors) and then by
`RoundService.distributeNewFiles` (half applied, a job on the key, a failed fill resumed or given up, the rounds it leaves
out or that leave it out, the previous rounds, the jurors, the top-up's require, a previous round's juror add):
`RoundActionsParitySpec` holds the first to the second, for every phase and a round with a change half applied.

**D2.** Matching files of a round given out shows the source line without the link; a half-applied change's and a
judging admin's notes stay (`round/sourceEditNote`). The preview's link and the refused cut's stay. No guide picture shows
the link; the review pictures `frame-files-1366` and `frame-files-390` (the head of Matching files of a round given out)
lose it.

**Findings of the model:** today's pages 3 and 9 accepted before; 2 and 10 after (finding 16 accepted). Controls and
links: 97 and 43 before, 95 and 41 after with #362's fix round merged in (Matching files' "Edit source and filters…"
out here, the Rounds row's link of "Matching files: N" out there). Design D 0 and 4, 59 controls and 24 links,
unchanged. Left: 22 (Statistics' lineage links without the filter)
and 30 (a preview's way back named "Back to the preview"), Part D's.

**Lines:** the four code commits remove 882 lines and add 352 (and the spec's fix after the full suite, 3 and 5) (D1 557 and 189, D2 70 and 62, `RoundOrigin` 52 and 56,
the dead keys and helpers 206 and 48), the docs commit on top.

**Checks run:** `flow/test` (219); the round pages' and conflicts' specs, `views.*`, `security.*` (444, with
database specs in the same run), `Gatling/compile`; the browser specs of the round pages and the conflicts tab in Chromium and
Firefox (278 passed, 12 skipped by engine; `phone-menus` 13 and 5); the docs screenshots in docs mode in Chromium (14;
the images restored); `docs-links.py`, `story-coverage.py`, `changelog-fragments.py check`, `check-private-strings.py
--all`. The full suite at the dead keys' commit: 5,311 examples, 5,301 passed, 9 skipped (part B1's; the six of the
combined save went), 1 pending, 1 failed: `RoundFilesPageSpec`'s example that still looked for Matching files' link,
fixed in a commit of its own and run again (15 of 15).

**Open points for the maintainer.**

- The four `job.error.coi.then.*` keys stay (the brief listed them to go) because a stored end entry can carry one as its
  reason; they can go when no such entry is kept.
- `snippets/helpSection` has no caller since #243 (older than design D): not removed here.
- Older than this branch, for a small fix of its own (found by the whole-branch review of #363):
  `round/edit/imageFiltering.scala.html` (line 33) and `round/edit/previousRounds.scala.html` (line 29) pass an `Option`
  as an attribute's value, so the locked filters render `aria-describedby="Some(round-filters-locked)"`, on the base and
  here alike, and the reason is never tied to its fields.

**The fix round** (after the whole-branch review of #363, which compared 1,560 POST answers, 364 `from` requests and 780
rendered pages base against head and found nothing changed besides D1 and D2):

- G1: the guide no longer documents the combined save (`conflicts.md`: two presses on a round given out, the second
  read only with its reason while the job holds the round; `statistics.md`: "New files asked for with it" only on jobs
  started before this version).
- G2 (decided by the coordinator: built): a conflicts job an older build stored with `params.then` (queued, failed for
  a Retry, cancelled) ends with an end entry that says the new files asked with it were not given out and why
  (`newFiles: not_distributed`, the new reason `job.error.coi.then.removed`); nothing else comes back. Examples with the
  base's row shapes, seen failing first.
- G3, G4: comments that described the removed link and warnings say what the pages show now;
  `RoundSourcePreviewController.sourceEditOffered` and `RoundEditState.jurorsPerFileSaidBesideSource`, read by specs
  only, removed.
- G5: stories A-40 and A-42, `round-menu.spec.js`' comments, the guide's contents entry of `round-files.md`, the
  roadmap's row, this section's count of commits, the image cache's landing (always File rules' cache section, not by
  origin: `RoundOrigin`'s doc and `docs/ui/practices.md` §3.7), the fragment's line.
- G6: `RoundActionsParitySpec` compares a round given out with no juror (`round.new.files.locked`) and names the refusals
  of `distributeNewFiles` no fixture reaches, with the spec that holds each.
