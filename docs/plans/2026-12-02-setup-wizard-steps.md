# A round's setup steps: each step owns its settings

**Status:** decided by the maintainer on 2026-12-02 (§2); to build on `feature/setup-wizard-steps`, stacked on
#294 (`feature/rounds-page-actions`), for **26.12.1**. It refines the setup steps of the UI-path plan
([2026-11-25-ui-path-testing.md](2026-11-25-ui-path-testing.md) §4 step 1, "set up in numbered steps").

## 1. Findings (the maintainer, 2026-12-02, on the local copy of production)

1. **The step bar and the step-3 box disagree.** On the round form of a round at step 3, the bar highlights 1
   "Which files" (the step of the page: `setupSteps(page = WhichFiles, …)`) while the box under it says "Setting up –
   step 3 of 3: choose jurors" (`round/nextStep`, the round's step).
2. **The form has every setting, so the steps don't shorten anything.** The point of the steps was to split a long
   form so that each step offers fewer choices. A round being set up shows on the form its source and filters, its
   name, track, directions, coordinator note, deadline, conflicts of interest, and the jurors form's settings (rating,
   jurors per file) read only, besides the steps.
3. **Leaving the form for step 3 warns about unsaved changes.** The step-3 box's "Distribute to jurors" button
   leaves the form; with an edit not saved, the draft's guard (`round-form-draft.js`) asks whether to leave.

## 2. Decisions (the maintainer, 2026-12-02)

- **D1 Each step owns its settings.** While a round is new or being set up (`RoundEditState`: a new round, or
  `reapply`, held in review):
  - **Step 1, Which files (the round form):** only what decides the round's files: its **name** and **track**, its
    **file source**, **filters**, **upload dates** and **conflicts of interest** (they take files out). Its button
    saves and finds the files ("Save and find matching files"; "Re-apply filters" for a round being set up), and goes
    on to step 2 as now. Nothing of step 3 on it: neither the jurors form's settings (rating, jurors per file, shown
    read only today) nor the step-3 box (`round/nextStep`) and its Distribute button.
  - **Step 2, Check the files (Round files):** as now.
  - **Step 3, Jurors (the jurors form):** the **jurors**, **jurors per file**, **rating** (as now) and the texts for
    the jurors: **directions for jurors**, **coordinator note**, **deadline** (D2), then **Distribute to jurors**.
- **D2 The juror-facing texts are set at step 3**, with the jurors, before distributing; after distribution they are
  edited on **Edit round N** as now.
- **D3 The step bar marks the page.** The step of the page is highlighted (`aria-current="step"`), the steps the
  round has passed are ticked, and the steps the round can't reach yet are plain. Nothing else on a step's page states
  another step as current: the round's state line on the form goes ("Setting up – step 3 of 3" is the bar's ticks).
  Going back to step 1 says what saving does: the files are found again, and the round is at step 2 again.
- **D4 After distribution, Edit round N is the full form**, as now (no step bar; its settings each with its lock or
  its own page).
- **D5 The round form's leave warning stays** (the maintainer, 2026-12-02): `round-form-draft.js`'s warning
  (`beforeunload` while edits are unsaved) is kept as it is. With D1 the step-3 box and its Distribute button leave the
  form, so the warning shows only when the admin really leaves unsaved edits (a step-bar link, the top bar, closing the
  tab); the step bar's links do not save first. To look at again after these changes; no code change for it beyond
  what D1 removes.
- **D6 Filters on a distributed round's Edit round N** (the maintainer, 2026-12-02): the Filters section shows its
  current values read only (the locked fields) and, at its top in place of its reason line ("…with “Edit source and
  filters…” above…"), an **Edit source and filters…** button (`btn btn-outline-secondary`, pencil icon, same tab) to the
  source edit page (`RoundSourcePreviewController.edit(id, from = form)`, the Rounds filter kept), only when the source
  edit is offered (`SourceEditState.Offered`). When it isn't (half applied, an admin who is a juror of the open round),
  the section keeps its reason line. The file source line at the top of the form (`round/sourceEditNote`,
  `#round-form-source-edit`) gets the same button look. No reason text says "above": none points elsewhere (four
  languages).
- **D7 Texts for jurors with the jurors on Edit round N** (the maintainer, 2026-12-02): on a distributed round's full
  form, the directions for jurors, coordinator note and deadline (`round/edit/detailsFields`) move from beside the name
  into the Jurors part of the form, next to the jurors / jurors per file, as step 3 groups them. Their save is
  unchanged (the round form's). The setup form (step 1) still has none of them (D1).

## 3. Open points for the build (decide while building; record here)

- A round being set up that already has **directions, a coordinator note or a deadline** (saved on the form before
  this change): the jurors form shows them filled; the form no longer does until it is distributed.
- **A new round's form** (nothing saved): the same fields as step 1; the jurors form gets the texts.
- **The jurors form's POST** saves the texts with the distribution (one transaction with what it saves today, or just
  before queuing the job); a refused POST keeps them in the form; the change log records them as the form does
  (`ContestChangeJdbc` round setting kinds).
- **Round info** for a round being set up: its groups as now (it shows settings, it doesn't set them); its Edit links
  point to the step that sets each group (texts → the jurors form while being set up).
- **The draft guard** stays on the form (step 1 only now) and covers the jurors form's new text fields if it covers
  that form at all (check).
- **Specs and guide:** the form's fields per state, the jurors form's new fields and their save, the bar's marks;
  `round-create.md` (the steps), `round-jurors.md` (step 3's fields).

## 4. As built (2026-12-02)

- **"Being set up"** is `RoundEditState.settingUp`: a new round, a round held in review (`Round.inReview`: not
  distributed yet, also while its files are being found and while its Distribute's job runs), or one `reapply` takes
  (a list round whose creation's fill failed). It ends exactly when the round leaves review, distributed: then the full
  form (D4). A creation that failed, was cancelled or didn't finish (not a list round) keeps the full form, whose
  "Distribute new files" finishes it.
- **Step 1, the round form while being set up**, has: the name, the track label, the file source and its panels, the
  filters, the upload dates, "Leave out conflicts of interest", "Add extra files", and the save buttons ("Save and find
  matching files"; "Re-apply filters"); above them the Round info link and the round's links, the step bar, a job's
  status; below them the conflicts page's button. **Removed** from it: the directions, the coordinator note and the
  deadline; the rating (vote type and highest rate, file score, worst mark, criteria); the jurors per file (read only)
  and the hidden jurors select; the Jurors panel; the step-3 box (`round/nextStep`: "Setting up – step N of 3", "Jurors
  can't see this round yet", Distribute); "Distribute new files", its top-up and "Count new files" (shown before on a
  round in review whose files were being found); the local image cache (a distributed round's: its files may still
  change). The save keeps the stored values of what the form doesn't post: no `detailsShown`, `averageRule`,
  `worstMarkShown`, `criteriaShown` (the saves already keep the stored ones without them), the vote type posted hidden
  as stored. The error summary links none of step 3's fields, which the form doesn't show
  (`RoundFormErrors.Shown.setup`; an older page may still post them, and the saves still take them).
- **Step 3, the jurors form**, has the directions, the coordinator note and the deadline after the rating, before
  Distribute: one template piece with the round form (`round/edit/detailsFields`: the same labels, help, help topics,
  `maxlength` from the same mappings, `EditRound.detailMapping` / `deadlineMapping`, the date's min and max), filled
  from the round (texts saved on the form before this change show there). Distribute saves them **in its own
  transaction**, under the round's lock, after the checks that refuse it (`RoundService.distributeReviewed`'s
  `details`), inside its `RoundChanges.logged` block: the change log's `round_changed` entry, path `jurors`, with the
  jurors per file and the rating. A text over its limit or a deadline out of range: the form again, 400, as posted, the
  error at the field and in the summary at the top, nothing saved or distributed. A refusal of the service (no juror,
  too many per file, …) with texts typed that the round doesn't have: the form again (400, as the page reads it now),
  the texts as typed, the refusal above it; with nothing typed, back to the form with the message, as before.
  Authorization unchanged (the jurors form's POST, `Secured.administersRound`).
- **The step bar** was already so (D3): the page's step `aria-current="step"`, the passed steps ticked, the steps not
  reachable yet plain. The form's "Setting up – step N of 3" line went with the step-3 box; the review page's box shows
  no step line, and the jurors form's heading is its own step's. Back at step 1 with the filters editable (`reapply`),
  a line under the bar: "Saving finds the round's files again; you then check them at step 2." (`round.setup.step.1.again`,
  four languages); not while its files are being found (the save then doesn't find them again).
- **Round info** of a round being set up: "About the round" and "Rating" link the jurors form (`#directions_field`,
  `#voteType_field`) once its Distribute is allowed (`RoundNextStep.distributeAllowed`, as the step bar links it);
  before that no link, the rating's lock reason if it is locked. Name, files and conflicts link the form as before.
- **Draft guard**: the form's leave warning unchanged (D5); its draft skips the fields a form doesn't have, so a draft
  with the texts restores on the step-1 form (Jest pins it). The jurors form gets **no leave guard**: it has none for its jurors and rating either;
  a refused Distribute keeps the typed texts, the case that would lose them.
- **Not changed:** a round partly given out by a failed distribution is still held in review, so its form is step 1's:
  its file score changes on the jurors form, its worst mark once it is distributed. The guide's screenshot
  `admin-new-round-form.png` shows the fields of before until the screenshots are taken again.
- **D6, the Filters' button:** `round/edit/imageFiltering`'s `sourceEditUrl`, given by the form when its filters' lock
  is `Elsewhere` (the source edit offered): the button `#round-filters-source-edit` with its help link (`edit-source`)
  first in the section, in a row `#round-filters-source-edit-row`. The locked fields keep `aria-describedby=
  "round-filters-locked"`, which is then the reason as a visually hidden span beside the button, not the button: a
  description reads no link (Modern Web Guidance, accessibility: "Avoid including interactive elements in an
  `aria-describedby` target"). Not offered: the visible reason line as before. The top's link is `sourceEditNote`'s
  `asButton` (the form only; the review page and Round info keep their link). Reworded:
  `round.filters.locked.source.edit` (no "above"), `round.filters.locked.source.note` ("…which you can't use now",
  without pointing at the note beside the source, which says why).
- **D7, the texts:** on the full form after the Jurors panel and the jurors per file, before the rating (inside the
  jurors' block of the form, `!setup`); posted with the form, saved as before (`detailsShown`). The error summary's
  order is the mapping's, unchanged.
- **The cut's list (the maintainer's bug report, 2026-12-02):** the round form's "Number of top files from the previous
  rounds" was a native select of every valid cut, often hundreds; near the window's bottom the browser opened its tall
  popup upward over the pointer and the click's mouseup picked a cut at once. It is now a single-choice Tom Select
  (`cut-list.js`'s `enhanceCut`, made again for each cut box the list loads, the old one destroyed): its list opens
  below the field with its own height and scroll and is searched by typing. The native select stays the form's field
  (the server's options unchanged); a held threshold's "Choose…" is the control's placeholder, so "No top N" stays a
  choice and `required` still asks for a cut. Jest and `cut-picker.spec.js` use the enhanced control.
