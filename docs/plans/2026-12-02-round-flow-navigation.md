# Round pages: where Cancel and Back go, one link rule, the filter kept, one name per page

**Status:** decided by the maintainer on 2026-12-02 (the decisions below); built on
`feature/rounds-page-actions`, in the UI PR for **26.12.1** (planned as 26.11.18). It follows a
review of the round create and edit flows on 2026-12-02, after the maintainer found that Cancel on
**Edit source and filters…**, opened from the round form, went to the review page.

The same PR also carries:

- the Rounds page's controls together: **Actions** after the name (Round info, Statistics, Edit
  round N), **Active** before **Jurors per file**, the values without "Each file to";
- the source edit page's Cancel back to the page that opened it (round form, Round info, review page);
- icons on Round info's **Edit source and filters…** (a pencil) and **Add juror…** (a person-plus).

## 1. Findings (code as of `bed509c7`)

1. Pausing or resuming a juror in the round form's Jurors panel posts to `setRoundUser`, which
   redirects to the statistics (`RoundController.scala:1241`), without the rounds filter.
2. The round form's Cancel and its plain Save always go to the Rounds page, also when it was opened
   from the review page, the statistics or Round info (`editRound.scala.html:526`,
   `RoundController.scala:656, 973`).
3. Jurors per file, Add juror and Reassign: Back always says "Back to the round's statistics"; a
   success goes to the unfiltered Rounds page (`RoundQuorumController.scala:65`,
   `RoundJurorsController.scala:59, 123`); from the form, jurors per file's "Change…" opens in a new
   tab, whose success lands on the Rounds page while the form tab shows the old number.
4. The source preview and apply page has no way back to the round's pages.
5. The preview page's own **Edit source and filters…** links carry no origin.
6. Conflicts: "Back to the round" always opens the round form (`round/conflicts.scala.html:200`),
   without the filter; organizers get no back link.
7. The form links to the review page three ways (**Review images**, new tab; **Check the files**;
   the step bar), and on the form itself **Change the settings** is an anchor to the form.
8. No rule for new tabs: jurors per file's "Change…" and Review images open one; Edit source and
   filters…, Conflicts, Round info, the Jurors panel's "Change…", Add juror… and Reassign don't.
9. **Find the matching files again** is only on the Rounds page; its refusal says "Reload the
   Rounds page".
10. The filter is lost after a new round's Save and a re-apply (to the review page), from the jurors
    form's Rounds link, after Distribute (to the statistics), and after Check round images and the
    image cache (back to the form).
11. Several names for one page or action: the review page ("Review images", "Check the files",
    "Check the matching files", "The round's review", headings in images and in files); the form
    ("Edit round", "Edit round N", "Edit the round", "Change the settings"; a new round's heading
    "Create round" under the button "Add round"); previews ("Show what this does" ×3, "Preview the
    change").
12. The form's help icon opens "Creating a round" also for an existing round.

The guide differs from the code in `round-create.md` (the pencil beside the number; "Edit round"),
`rounds.md` (Save and Cancel back to the filtered list), `round-files-running.md` (where Edit
source and filters… is) and `round-jurors.md` (what Add juror… and Change… from the form do).

## 2. Decisions (the maintainer, 2026-12-02)

- **D1 Back and Cancel go to the page the user came from** (findings 1–6): one origin parameter
  for the round's pages, as the source edit's: the round form, jurors per file, Add juror, Reassign,
  Conflicts, the source edit and its preview. The origin names a page (`rounds`, `stat`, `info`,
  `review`, `form`), never a URL; a success with a message goes back there with it.
- **D2 One link rule** (findings 7, 8, 12): links from the round form to the round's other pages open
  in the same tab, since the form's draft keeps its unsaved changes and asks before leaving
  (`round-form-draft.js`); one link to the review page; no **Change the settings** on the form
  itself; the form's help icon opens "Changing a round" for an existing round.
- **D3 The rounds filter is kept** on every way back to the Rounds page and between the round's
  pages (finding 10).
- **D4 Names:**
  - the review page is **Round files**: its links say **Round files**, setup step 2 and its button
    **Check the files**, its heading "Round N (name): its files", with "(before distribution)" or
    "(given out)"; *files*, not *images*, on the round's pages;
  - the round form is **Edit round N** on every link to an existing round's form, and a new round's
    heading is **Add round**, as its button; "Edit the round" and "Change the settings" go;
  - every preview button is **Preview the change**; the apply step keeps "Apply this change" and
    "Apply the change".
**Not in this PR (open):** finding 9, offering Find the matching files again on the review page and
the form too; not yet decided. A daily check of every round's file list against its votes (the
maintainer, 2026-12-02: root can't know when counts are wrong; planned for later, in the open
follow-ups, "Round file lists checked daily").

## 3. Tests

Each finding gets a spec on the page it changes (the origin's Cancel/Back and success targets, the
filter kept, the names); `RoundsFilterSpec`, `RoundInfoPageSpec`, `RoundSourcePreviewSpec`,
`RoundSourceApplySpec` and the quorum, juror and conflicts specs are updated. The full suite runs
once before the PR (the maintainer, 2026-12-02).

## 4. As built (D1–D3)

- **One origin for the round's pages:** `controllers.RoundOrigin` (`rounds`, `stat`, `info`, `review`, `form`; an
  unknown word is none, never a URL), with `RoundOrigin.Back` (the origin and the Rounds page's filter): `url` (where
  Back, Cancel and a success go, the page's own default without one), `key` (the "Back to …" text), `fields` (hidden
  fields), `addTo` (a URL keeping both); `RoundOrigin.link` for a link into a page. The source edit's `SourceEditFrom`
  is gone; its `?from=form|info|review` links are unchanged. The review page takes no filter (its `status` is its
  tab): a way back there, a new round's Save and a re-apply drop it.
- **Carried how:** the round form keeps it in its action's query, as it already kept the filter (also the refused
  form, its reload and reset URLs, Check round images and the image cache); jurors per file's confirm too, since its
  own `from` field is the number shown; the other forms as hidden fields.
- **Defaults:** the round form, the Rounds page; jurors per file, Add juror and Reassign, the statistics (their
  success went to the Rounds page before); Conflicts, the round form for its admins and the statistics for organizers
  (who now get the link; a `form` origin is the statistics for them); the source edit and its preview, the review page.
- **One level:** a page opened from the form comes back to the form, whose own origin is not carried along (its
  Cancel then goes to the Rounds page).
- **Messages:** Round info now shows a success or error message, and the round form the warning of a pause or
  resume. New texts `round.back.rounds`, `round.back.info`, `round.back.review` ("Back to the review page", for D4's
  pass) and `round.back.form`; `coi.round.back` ("Back to the round") went. Help topic `edit-round` (the guide's
  "Changing a round") for an existing round's form.
- **Finding 1, also:** the Jurors panel's table is inside the round form, and an HTML parser drops a form inside a
  form, so its pause and resume buttons submitted the round form itself. `round-form.js` now parses the table apart
  and inserts it as nodes; the forms post to `setRoundUser`, which comes back to the form.
- **D2:** on the form, the review page has one link (the step bar of a round being set up, else **Review images** at
  the bottom, same tab); the next-step box keeps only **Distribute to jurors**. Reference links (criteria catalogue,
  guide) still open a new tab (`RoundCriteriaSpec`).
- **Not done:** the changelog fragment (left to the PR).

## 5. As built (D4, the names)

- **Round files:** every link to the review page says **Round files** (`round.review`: the round form, Round info,
  the statistics, the File list's lines page, the jurors form, the Rounds page's line of a round in review);
  `round.back.review` is "Back to Round files". Setup step 2 and its next-step button (the Rounds page's Active
  column, the statistics' and conflicts' setup line, the review page's own box) are **Check the files**, and the
  step's state "Setting up – step 2 of 3: check the files".
- **The heading:** "Round N (name): its files (before distribution)" for a round in review, also while it is being
  set up (its step bar names the step: the heading no longer says "step 2 of 3"), and "… its files (given out)".
- **Files, not images,** on the review page and the jurors form: their state lines, Distribute's help and
  confirmation, the warnings of changed previous votes and of an unfinished re-apply (which now say "on the round's
  form" for the old "(Edit the round)": `round.next.no.files` and `round.review.reapply.unfinished` are also shown
  as a disabled button's reason, without the round's number). The Rounds page's start states and refusals
  ("its images are being selected", …) and "Check round images" are left as they are.
- **Edit round N:** every link to an existing round's form (`edit.round.n`: the review page's links and next-step
  box, the Rounds page's button after a failed or cancelled re-apply, the setup line); the form's heading too, and a
  new round's heading and page title **Add round** (`add.round`). Keys gone: `create.round`, `round.review.edit`,
  `round.next.settings`, `round.jurors.review`, `round.review.setup.title`. The review page of a round being set up
  has two links named **Edit round N** (its next-step box and the links under the heading), both to the form with
  the review page as the way back.
- **Preview the change:** Add juror, Reassign and jurors per file (`round.juror.add.show`,
  `round.juror.reassign.show`, `round.quorum.show`); their "click … first" hints quote the button and follow.
- Guide (`rounds.md`, `round-create.md`, `round-review.md`, `round-jurors.md`, `statistics.md`, `conflicts.md`),
  specs and browser tests (`review.spec.js`, `organizer.spec.js`) follow; the guide's anchors are unchanged.

## 6. As built (change 5: the "Also add…" box and the CSV file on Edit source and filters…, decided 2026-12-02)

The maintainer's decision: the box goes where it is when creating a round.

- **The edit page** (`round/sourceEdit`) renders `round/edit/sourceChoice` as the round form does (`fileUpload = true`,
  `toContest` built as the round form builds it: `ToContestView(ImageService.linkPlan(contest), round.alsoToContest)`):
  a multipart form, **Or upload a CSV file** in the File list panel, and the box with its **Yes, add them** in the File
  list and Commons category panels, ticked as the round has it. A hidden `toContestShown` says the page had the box.
- **The preview POST** takes the round form's parser (`FormFileParser` with `RoundController.uploadedFields`, the
  same 2 MB / 10 MB limits, permits and refusals; `ErrorHandler` gives its 413/503 the round form's pages, linking
  back only a same-host `/admin/rounds/<id>/source/edit`). With a file, `RoundController.withUploadedList` makes its
  rows the list (the saved list of this round only); a refusal re-renders the edit page at the list, 400. Typed lines
  over a kept saved list now get the round form's text (`round.source.list.kept.typed`, "upload a CSV file to replace
  it"); `round.source.list.kept.here` and `round.source.list.kept.typed.here` went.
- **How the value travels:** the box's fields join the keys the POST takes from the request
  (`RoundSourcePreviewController.ToContestKeys`). For a File list or Commons category posted with the box, the preview
  job's params carry `alsoToContest` and `alsoToContestConfirmed` (`SourcePreview.toContestOf`), and every preview
  carries the round's own value as `baseAlsoToContest`; no migration. Turning it on (the round has it off) without
  **Yes, add them** is refused on the edit page (400, at the confirmation, nothing queued), unless the contest's files
  are a shared category. "Preview again" posts the carried value back.
- **The preview page** shows it as a row of the settings table, after the source: "Also add these files to the
  contest's files" (`round.change.field.alsoToContest`), before and after, for a File list or Commons category or a
  round that has it on (another source turns it off).
- **The apply form** has no box. The apply saves the carried value; a preview without one (posted without the box, or
  queued before this change) keeps the round's setting; another source turns it off, as before. A carried "on" that
  was not confirmed (the round had it on when previewed) is refused with `round.to.contest.confirm.required` (409)
  if the round has it off by the apply.
- Specs: `RoundSourcePreviewSpec` (the page's upload and box, a CSV as the proposed list and its refusals, multipart
  authorization, the value carried and shown, the confirmation), `RoundSourceApplySpec` (its "Also add…" examples
  moved to the carried value, an old job kept unchanged, the 409), `ErrorHandlerSpec`; the browser test
  `source-preview.spec.js` checks the page's upload and box. Guide: `round-files-running.md`, `round-files.md`;
  secure-coding §18.

## 7. As built (the maintainer's requests of 2026-12-02 on the UI PR)

- **Fix 10, the Rounds page's buttons:** the Active column's Start/Stop is as compact as the Actions' icon buttons
  (`snippets/startStop` gives its button `wlx-start-stop`; main.css sizes it with `.wlx-round-actions > .btn` inside
  `.wlx-rounds-table` only, so a juror's pause and resume on the statistics keep Bootstrap's small button). Every one of
  these buttons is named, `aria-label` and `title` alike, for the round by `Round.description` (its name, else its
  number): `rounds.action.info` "Info on round {0}", `.stat` "Statistics of round {0}", `.edit` "Edit round {0}"
  (`edit.round.n` keeps the number for its other links), `.start`, `.stop` and their `.when.job.ends`; `startStop`'s
  new `roundName` is passed by the Rounds page only.
- **Fix 11, the Active column of a round with a state and a button** (being set up, not distributed, held by a job):
  the cell (`td.wlx-round-active-state`) wraps, its state at least 12rem wide, and its button is on a line of its own
  under it (`.wlx-round-next-step`, never broken); other rows keep Start/Stop and Yes/No on one line. The setup state
  is shorter there (`RoundNextStep.shortStateKey`: `round.setup.state.short.2`, `.3`, `.reapply.failed`,
  `.reapply.cancelled`, "Step 3 of 3: choose jurors"); the other pages keep "Setting up – …". A held round's state and
  what happens when its job ends come first, then its button.
- **Fix 12, a round not yet distributed** (`distributing`): its statistics show `round.not.distributed` ("Round N
  isn't distributed to its jurors yet, so it has no votes.") in place of the jurors' table, with **Round files**
  (`#round-review-link`) unless the setup line links that page (`RoundNextStep.linksReview`, D2); the round form's Jurors
  panel says the same without a link. Its gallery, by rate and file list are linked nowhere: the galleries' round menu
  points to Round files (`RoundReviewController.filesPageFor`), a comments report of it has no view menu nor gallery
  items in its Comments menu, the authors page links the contest files, a monument page shows its count as text, the
  comments report links no commenter's gallery in it. A request of one (a bookmark, a typed URL) by someone who may
  open Round files (`RoundReviewController.mayOpen`, the page's own check) is a 303 to it; its jurors are refused as
  before (the maintainer's correction of 2026-12-02: no notice page in their place).
- **Open points:** the review page of a round being set up has one **Edit round N**, its next-step box's (the heading's
  only without the box); the Rounds page's start states and refusals, and a resubmitted round's message, say *files*
  (`round.start.state.selecting`, `.distributing`, `round.start.refused.selecting`, `.reapply.failed`,
  `.reapply.cancelled`, `round.still.distributing`, `round.resubmitted.distributing`).
- Specs: `RoundsFilterSpec`, `RoundStartBlockSpec`, `RoundSetupStepsSpec`, `RoundJobHoldSpec`,
  `ReviewAfterDistributionSpec`, `StartStopViewSpec`, the new `RoundNotDistributedSpec`; browser tests
  `rounds-filter.spec.js` (Start/Stop's size and name, column 4's wrapping) and `review.spec.js`; guide `rounds.md`,
  `statistics.md`.

## 8. As built (W2: files across the round pages)

The round-editing workflow review's W2 (decision Q11; F65, F66, F67, and its cross-cutting wording list), in all four
messages files and the guide:

- **Files, not images,** where a contest file is meant: the Rounds page's column (`files` for `images`), the
  distribution's refusals and errors (`round.distribute.running`, `.running.files`, `job.error.count.mismatch`,
  `coi.remove.distributing`, `round.juror.add.next.votes`, `round.form.reapply.help`, `round.distribution.locked`),
  `help.more.review`, and the contest import page's **Or file list**. *Images* stay where pictures are meant: the large
  view's Previous/Next/Select/Reject image, the local image cache, "The image you rated … moved", the media type
  **Image**, the Commons category names ("Images from …").
- **The check of a round's files against its votes** (`round_image_check`): "Check round images" would have read as
  **Round files** or step 2's **Check the files**, so it is named for what it compares: the form's section **Files and
  votes**, its button **Check files against votes**, root's **Check every round's files against votes**, the job "Check
  of files and votes (job N)". The keys (`round.images.check.*`) and the help topic `image-check` keep their names.
- **French (F65):** every "image(s)" for a file is "fichier(s)", agreement included (contest files, source, import,
  each file to N jurors, add files, the review page's "Ajoutés …").
- **F66:** one pair for eligible / not eligible: uk «Відповідає / Не відповідає» (the upload-date states too), ru
  «Подходит / Не подходит». ru's last «туры» (four keys W3 missed) are «раунды».
- **F67:** the `list` origin is "Added with “Add extra files”" on the review page, the apply's count and the preview's
  note, and in the re-apply help; `criteria.help` says "on the round's star scale".
- **The job column** (`job.status`) is **Job** (the Rounds page and the round form's job line).
- **F31's busy refusals** (`round.membership.refused.linked.busy`, `.excluded.busy`) take the number and the name:
  "Round 3 (Final selection), which …".
- **A round in running text (the maintainer, 2026-12-02):** `views.RoundLabel.of` names it by its name in the language's quotes (`round.label.named`: “…”, «…», « … »), else by its number, never "Round 3 (3)": the 35 "Round {0} ({1})" keys take one placeholder, as do the Rounds page's `rounds.action.*` names, Round info's links, the state pages, the title-of headings and the source edit's lists of rounds; F31's refusals are stored as `.running` (number) and `.running.named` (name), and the old `.busy` keys stay for jobs stored before.
- **Left, not decided in the review:** "Previous rounds" (the field) against "Previous round(s)" (the source); the
  five names of one search; "Who to ask". F62's labels already match the guide.
- Guide: `round-create.md` (the check's section, the Job column), `rounds.md`, `round-review.md` (title; its old
  anchor `reviewing-a-rounds-images` kept), `admin-guide.md`, `README.md`, `root.md`, `contest-files.md`,
  `round-files-running.md`; `operations/practices.md` and `deployment.md` name the check by its new name.

## 9. As built (the repair of a round's file list: root only, the maintainer's decision of 2026-12-02)

- **Root only:** `RoundImageCheckController.checkRound` takes `rolePermission(Set(User.ROOT_ROLE))`, as `checkAll`
  (before: the round's contest's admins, `rolePermission(User.ADMIN_ROLES, derived = true)` and a contest check); a
  refusal is the builder's 403, logged on `security.authz`; root gets the 404 page for a missing round. The job's
  status, Cancel and Retry are root's too (`RoundImageCheckHandler.mayManage`; before, the contest's admins').
- **Not on the round form:** its "Files and votes" section (heading, button, help icon, the job's status) and the job
  passed to the form are gone. Root's button **Repair the round's file list** is at the bottom of Round info
  (`RoundInfo.repair`, root only), a POST with the CSRF token and `RoundOrigin.fields(Info, filter)`, back to Round
  info with the filter; the latest job's status or result under it (`snippets.imageCheckStatus`), the help icon
  `image-check`.
- **Names** (this replaces §8's): **Repair the round's file list**, root's **Repair every round's file list**; the job
  "Repair of the round's file list (job N)" / "Repair of every round's file list (job N)" (`round.images.check.*`,
  each of `queued`, `running`, `status`, `result` with an `.all` form, `views.ImageCheckSummary.key`); uk «Відновити
  список файлів раунду», ru «Восстановить список файлов раунда», fr « Réparer la liste des fichiers du tour ».
- Specs: `RoundImageCheckAuthorizationSpec` (root only; the contest's own admin, another contest's admin, an
  organizer, a juror, an inactive membership and the signed out refused, nothing queued; the job's controls),
  `RoundImageCheckResultPageSpec` (Round info, root only), `JobControlsReturnSpec`, `SeriesReachGuardSpec`,
  `MessagesCompletenessSpec`. Guide: `round-create.md#a-image-check`, `rounds.md`, `root.md`, `admin-guide.md`,
  `README.md`; `operations/practices.md`, `deployment.md`.

## 10. As built (the conflicts page is the Disqualified files page, the maintainer's decision of 2026-12-02)

The round's conflicts page (`RoundConflictsController`, `/admin/rounds/:id/conflicts`, URL kept) lists all its
disqualified files, whatever the reason (a conflict of interest, a change of the round's files, by hand), with
Requalify and the history; links naming conflicts led there for files a source change had disqualified.

- **Its name:** the title **Disqualified files** and the heading "Round “R”: disqualified files"
  (`coi.round.title`, `coi.round.title.of` with `views.RoundLabel`); its help says what it lists (`coi.round.help`).
  Its conflicts of interest are a section with the id `coi` (heading "Conflicts of interest in the round", kept).
- **Links for its disqualified files** open it at the top: Round info's "N disqualified", the review page's Disqualified
  tab line (both kept); the statistics' link is **Disqualified files and conflicts of interest**
  (`coi.round.page.link`), its counts "2 disqualified · 3 conflicts" (the disqualified first, as the name; the
  conflicts' plural forms `coi.round.files.*` say conflicts, not files), "…: none" (`coi.round.none`); the Rounds
  page's flash after "Leave out conflicts of interest" on an open round has the same name, and opens the section, where
  Disqualify is (its message, `coi.disqualify.open`, and the round form's `coi.exclude.edit` name the page).
- **Links about conflicts of interest** keep their words and open `…/conflicts#coi` (`RoundOrigin.link` and
  `Back.addTo` keep the fragment): Round info's row link, the review page's "Conflicts of interest among them: N",
  the round form's button, the source preview's link.
- The Back keys name no such page; the help topic `conflicts` keeps its key, its "More about disqualified files"
  (`help.more.conflicts`) opening the guide's section **The Disqualified files page** (`o-conflicts-page`, kept), the
  guide page now "Conflicts of interest and disqualified files".
- Specs: `RoundConflictsAuthorizationSpec` (the name, `#coi`, the links' texts and fragments), `RoundInfoPageSpec`.
  The guide images `organizer-round-statistics-link.png` and `organizer-conflicts.png` show the old names until the
  next regeneration (docs-screenshots).
