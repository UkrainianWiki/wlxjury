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
the form too; not yet decided.

## 3. Tests

Each finding gets a spec on the page it changes (the origin's Cancel/Back and success targets, the
filter kept, the names); `RoundsFilterSpec`, `RoundInfoPageSpec`, `RoundSourcePreviewSpec`,
`RoundSourceApplySpec` and the quorum, juror and conflicts specs are updated. The full suite runs
once before the PR (the maintainer, 2026-12-02).
