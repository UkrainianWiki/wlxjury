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
