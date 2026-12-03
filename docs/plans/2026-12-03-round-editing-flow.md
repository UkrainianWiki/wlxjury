# One editing flow for a round: one form, edit in place, preview on save

**Status:** design, **postponed until after 26.12.2** (the maintainer, 2026-12-03: the rework and the plan's
decisions, §10, come after that release). The approach (A, below) and the staged setup were chosen by the maintainer
on 2026-12-03; the rest is proposed. Written against master `ca4759c6`. Nothing is built yet.

## 1. Why

The maintainer, testing the round pages on 2026-12-03, kept meeting the same pattern: a control shown disabled on
the round form with a note to change it on another page (the Filters card, **Jurors per file**, **Vote type**), the
same button two or three times on one page, and settings changed in different places in different states. Moving
single parts around (a button here, a row there) fixed one place and broke the next. The ask: "the whole working and
consistent editing flow, not just moving some parts around".

What the tool does today, in short (the full map, with file and line references, was made for this plan; the
inconsistencies are numbered as found):

- **One setting, two places.** Rating, file score, worst mark, criteria and the texts for jurors are edited on the
  jurors form (setup step 3) before distribution and on the round form after it; during setup the texts and the
  rating are saved only by **Distribute to jurors**, never on their own.
- **Pointers instead of controls.** Filters, previous rounds, the cut and "Leave out files in rounds" are disabled on
  a distributed round's form with "change them with Edit source and filters…" (`round.filters.locked.source.edit`);
  **Jurors per file** is disabled with "this number changes on its own page" (`round.distribution.change`); the upload
  dates say "changed with Re-apply filters" (`round.upload.locked`), a button not on that page; the rating says
  "set up a new round" (`round.rates.locked.distributed`); "Leave out conflicts of interest" on an open round tells
  the admin to stop it and use another page (`coi.disqualify.open`).
- **Duplicates.** A distributed round's form links **Edit source and filters…** three times (the source line, the
  Filters card, the "Also add" line) and **Change…** for the jurors per file twice (the field and the jurors table the
  Jurors panel loads).
- **A gap.** A distributed round's upload dates can't be changed anywhere: the source edit page has no field for them.
- **Three ways a change takes effect.** Preview then apply (source, jurors per file, add juror, reassign); saved at
  once (name, texts, file score, worst mark, criteria, conflicts box); a job without a preview and without a pause
  (Distribute new files, Add extra files, top-up).
- **Two meanings of "votes".** Some locks count every vote row, an unrated task included (re-apply, the jurors form,
  the rating's reason); the criteria lock counts cast votes only. A stopped round with no cast vote has criteria
  editable and its vote type locked.

## 2. Goals, non-goals, anti-goals

**Goals**

- One place changes a round's settings: its form, in every state.
- Every setting on the form is editable now, or read only as text with why (a fact, not a pointer to a page), or not
  shown yet because the setup hasn't reached it. Never a disabled control whose change happens elsewhere.
- One rule for when a save previews: before distribution, finding the files is the test; after it, a change that
  touches the jurors' tasks or votes is previewed and then applied under the round's pause; anything else saves at
  once.
- Each action appears once on a page.
- The setup keeps its order: the files are tried and checked before the jurors are chosen, and the jurors part is
  not shown before that.

**Non-goals**

- New settings, or new rules for what may change (the decisions already taken stand: §8).
- The contest's own pages, the galleries, voting, results.
- Finalizing or cancelling a round (lineage plan decisions 9 and 12; not built, F13).

**Anti-goals** (a failure even if it works)

- A jurors section shown, even disabled, before the files are settled.
- A save on a distributed round that changes the jurors' tasks with no preview.
- A text that tells the admin to go to another page to do what the page in front of them is about.
- The same setting changeable in two places again (a form section and a page of its own).

## 3. Approaches

**A. One form, edit in place, preview on save (chosen, 2026-12-03).** Every setting is edited on the round form;
a save that changes jurors' tasks of a distributed round opens a preview of what changes, then **Apply**. The pages
that change one setting today (source edit, jurors per file, the jurors form) become the form's sections and the
preview step. Large, built in phases (§9). Chosen because it removes "locked here, editable there" instead of
rewording it, keeps the decided preview-then-apply rule for distributed rounds, and closes the upload-dates gap.

**B. Round info as the hub.** The read-only Round info page shows the settings in groups, each with one **Edit**
opening that group's editor; no full form for a distributed round. Builds on Round info Q8, but you still edit away
from where you read, and each group keeps a page of its own. Not chosen.

**C. Keep the pages, tidy the form.** No disabled controls: a group changed elsewhere is shown as text with one
button. Small and consistent to look at, but it keeps the "go to another page" model the maintainer objected to.
Not chosen.

**Staged setup (the maintainer, 2026-12-03).** Asked whether the jurors should be fillable before the files are
found: no, "user still be prompted with jurors editing interface when he still may not be sure about correct filters
and amount of files". The jurors section appears only after the files are found and checked (§5).

**Montage** (hatnote/montage at `0ba7a974`, read 2026-12-03 for this plan; the feature comparison is the Montage
parity plan's):

- A round is one card that switches in place between a read view and an edit form; what can't change is shown as
  text or hidden, never disabled with a pointer. Creating and editing are two components with different fields, and
  a later round created by "advance" silently gets default settings: the drift this plan avoids with one form.
- The first round's files are checked before the round exists ("Check source": counts and problem rows, no write,
  a token that goes stale when the source changes; Save imports exactly what was checked). That is this plan's
  "finding the files is the test" and its "out of date → Preview again".
- Jurors are chosen on the creation form and saved without giving out work: tasks are made only by **Activate**
  (§10 Q3).
- Jurors and jurors per file change only while the round is paused; the server moves, adds or cancels open tasks,
  keeps completed votes, and logs the counts, but shows no preview and the UI drops the counts. One request is one
  transaction, in a fixed order (jurors per file before jurors) (§10 Q1, Q2).
- Its only check is "Edit is disabled while the round is active"; a finalized round's form shows inputs the server
  then refuses. The form should show each field's own rule, from the same computation the server uses (P7).

## 4. Principles

- **P1. One form per round.** **Add round** and **Edit round N** open the same form, in every state; it is the only
  place a round's settings change. Actions on jurors' work that are not settings stay where they are: pause and
  resume a juror and **Reassign files…** (statistics), Start and Stop (Rounds page), disqualify and requalify
  (Disqualified files page), the root's tools.
- **P2. Three ways to show a setting.** Editable; read only, as text, with the reason as a fact ("Jurors have voted
  in this round, so its rating can't change." not "set up a new round"); or absent while the setup hasn't reached it.
  `SettingLock.Elsewhere` goes; no message names another page to do the change.
- **P3. The setup grows as it goes** (§5): Details and Files first; the review; then the Jurors section. The step bar
  says where the round is and what comes next.
- **P4. One Save, one preview rule.** Before distribution, saving the Files section finds the files again (the review
  is the test). After distribution, a save whose changes touch the jurors' tasks or votes (§6, the "preview" rows)
  opens **Preview the change**, which lists every effect of that save; **Apply** runs them in one job under the
  round's pause; the other changes of the same save (name, texts, deadline, file score) are saved at once.
- **P5. One meaning of "votes": cast votes** (a rate above 0, or a criterion rate). An unrated row is a task, not a
  vote. Every lock and every text uses this meaning (the rating-lock plan's Q2 b, made general). The setup states,
  which have no tasks before the first distribution, read "has tasks" where they need it, by that name.
- **P6. Each action once per page.** **Edit source and filters…** and the two **Change…** go: the fields are on the
  form. The statistics keep shortcuts that open the form at its Jurors section (**Add juror…**, **Jurors per
  file: N — Change…**), not pages of their own.
- **P7. One lock computation.** `RoundEditState` stays the one place the form and Round info read (round info plan
  §5), with three outcomes: `Editable`, `ReadOnly(reason)`, `NotYet` (a setup stage). Whether a change is previewed is
  the change's property (§6), not a lock.

## 5. The form in each state

| State | Sections shown | Main button | After it |
|---|---|---|---|
| **New round** (step 1) | Details (name, track), Files (source, filters, previous rounds and cut, leave out rounds, upload dates, conflicts of interest, also add to contest) | **Find files** | the fill job, then the review page |
| **Being set up, files found** (step 2) | the review page (as today: files, checks, source line) with **Edit filters** (back to the form's Files section) and **Choose jurors →** | — | the form, stage 3 |
| **Being set up, choosing jurors** (step 3) | Details; Files as a one-line summary with **Edit filters** (opens the section in place; saving it finds the files again and goes back to the review, the jurors kept); Jurors (jurors, jurors per file, rating, file score, worst mark, criteria when on, directions, coordinator note, deadline) | **Save** (keeps the jurors' part without distributing) and **Distribute to jurors…** | Distribute: a preview ("each juror gets about N files"), then the distribution job |
| **Being set up, a job running** (finding files, distributing) | the job's state; Details editable; the rest read only with the job as the reason | — | reload when the job ends (as today) |
| **Distribution stopped part-way** (tasks given, in review) | as step 3, but Files and the jurors read only ("Some of the round's files were already given to these jurors."): changing them would change given tasks with no preview | **Distribute to jurors…** (finishes it) | as above |
| **Distributed, running or stopped** | every section: Details, Files, Jurors (with the jurors table as today), Rating, Tools | **Save** | at once, or **Preview the change** (§6, §7) |
| **Held by a job** (apply, juror added, …) | as distributed; Files, Jurors and Rating read only with the job as the reason | **Save** (Details, file score) | — |
| **A change half applied** | as distributed; what the half-applied gate refuses (workflow review Q2) read only with that reason; the alert with Retry, as today | **Save** (name, texts, deadline) | — |

The jurors form page and the source edit page go (§8). The review page stays as step 2: it is where the files are
looked at, not where a setting changes.

**When stage 3 shows** (my call, from the maintainer's "not prompted with the jurors before sure about the files"):
**Choose jurors →** on the review page records that the files were checked (a timestamp on the round, a state, not
a setting: a migration). The form shows the Jurors section only once it is set; finding the files again (an
**Edit filters** save) clears it, so the round goes back through the review, its chosen jurors kept. **Edit
round N** from anywhere opens the form at the stage the round is at; a round whose files are found but not checked
opens on the review page's link, not the jurors.

**The Jurors section of a distributed round** (my call): the jurors table as the form's Jurors panel shows it today
(each juror's state, pause and resume, **Resume and give a fair share…**, **Reassign files…**, the same table as the
statistics), the jurors per file, and an **Add juror** field. Pausing is how a juror stops getting work (there is no
removing a juror); adding takes one juror per save, as today's job does. The table is on the statistics page too:
that is one action per page (P6), not two places for one setting, as these are actions on jurors' work (P1).

**Organizers** (my call): the round form stays the admins' and root's (`ADMIN_ROLES`, as today). Organizers read a
round's settings on Round info and its figures (jurors per file, files) there and on the statistics; the old
`/quorum` and `/add-juror` URLs send an organizer to Round info's Jurors group, an admin to the form's Jurors
section. **Preview the change** stays readable by the round's organizers, as today's source preview is; Apply is
the admins'. Phases 3 and 4 carry the negative tests (another contest's admin, an organizer, a juror, an inactive
membership, signed out).

## 6. Each setting after distribution: at once, or previewed

| Setting | Changes | Preview? | Pause? | Notes |
|---|---|---|---|---|
| Name, track label, directions, coordinator note, deadline | at once | no | no | as today |
| File score, worst mark | at once | no | no | the warning about later rounds stays |
| Criteria | at once until the first cast vote, then read only | no | no | as today, by P5's meaning |
| Source, filters, previous rounds and cut, leave out rounds | Apply | yes: files added, leaving unvoted, leaving voted (keep or disqualify, chosen in the preview) | yes | today's source preview and apply, started from the form |
| Upload dates | Apply | yes, with the source | yes | **new**: closes the gap (workflow review Q5 planned it on the source edit page) |
| Also add these files to the contest's files | Apply | yes, with the source | yes | on the form's Files section (workflow review Q7a had it on the apply step) |
| Leave out conflicts of interest | stopped: at once with the count asked (today); open: Apply | open: yes, the files leaving | open: yes | removes `coi.disqualify.open`'s "stop the round, then…" |
| Jurors (add one) | Apply | yes: who gets which share (today's add-juror figures) | yes | the jurors list on the form; adding a paused juror back = "Resume and give a fair share" |
| Jurors per file | Apply | yes: today's quorum figures | yes | |
| Vote type, highest rate | Apply until the first cast vote, then read only | yes: "no votes yet; the jurors see the new rating" | yes | the rating-lock plan's rule (Q1 c, Q2 b) |
| Distribute new files, Add extra files, top-up | Apply | yes: the files and who gets them (today only **Count**) | yes | the same pause as every other task change (today they don't pause) |

One save may change several previewed settings (say filters and jurors per file). The preview lists all their
effects together, and Apply runs them in one job, in a fixed order (files, then jurors, then jurors per file, then
rating), with one commit step as today's membership apply has (my call): before it, nothing has changed and a failure
leaves the round as it was; the commit records the new settings; the steps after it (tasks removed and added, a
short transaction each, db practices §5.5a) make the round match, and a failure there is "half applied" as today,
its Retry redoing the remaining steps, the half-applied gate (workflow review Q2) also refusing the rating. Until a phase builds a setting's part of that job (§9), a save that mixes it with
another previewed change is refused before anything is saved, naming the two, as a refused save is today.

## 7. The preview step

- **Preview the change** (the name of today's source preview, round flow plan D4) is one page for every previewed
  save. It shows, per changed setting, before → after and what it does to files, tasks and votes; the choices the
  change needs (voted files leaving: keep or disqualify); the reason, required as today.
- It is computed by a job when it reads many files (today's `round_source_preview`), else on the request (today's
  quorum and add-juror figures).
- **Apply** runs one `round_membership`-style job under the round's airtight pause (workflow review Q12); out of date
  → **Preview again** only (membership apply 6, workflow review Q3); Cancel before the commit only (membership apply
  2); root's Abandon (Q4).
- **Back** returns to the form with the unsaved values kept (the form's draft, setup steps D5).
- The changes saved at once in the same save (name, texts, file score) are saved when the preview opens, and the
  preview says so, so that leaving it loses nothing.

## 8. What happens to today's pages and decisions

**Pages**

| Today | After |
|---|---|
| Jurors form (`/admin/rounds/:id/jurors`, step 3) | the form's stage 3; the route redirects to the form |
| Edit source and filters… (`/source/edit`) | the form's Files section; the route redirects to the form at Files |
| Source preview and apply pages | the preview step (§7), generalized |
| Jurors per file page (`/quorum`) | its figures in the preview; the route redirects to the form at Jurors |
| Add juror page (`/add-juror`) | the jurors list on the form plus the preview; the route redirects to the form at Jurors |
| Reassign files…, pause and resume a juror | unchanged (statistics) |
| Review page (step 2) | unchanged, its **Edit** links to the form's sections |
| Round info | unchanged, read only; its one Edit per group opens the form at that section |
| Statistics | **Add juror…** and **Jurors per file — Change…** open the form at Jurors |
| Rounds page | one action per state in the state column (inconsistency 23 of the map) |

**Earlier decisions this changes** (each stays recorded in its plan; this plan says what replaces it):

- Setup steps D1 (each step owns its settings): kept as stages of one form, not separate pages; D4 (the full form
  after distribution, "each with its lock or its own page"): every setting on the form, no own pages; D6 (read-only
  Filters with the Edit-source button): the Filters are editable, previewed on save.
- Round info Q6 (the form keeps its locked fields): the form keeps every setting; a locked one is text with its
  reason, not a disabled control. Q8 (one Edit per group, to where it changes): always the form's section.
- Parity plan's "Proposed edit rules" (entry pages for source, jurors, jurors per file): the entries are the form;
  the preview-then-apply rule itself stands (decision 3 of 2026-11-30).
- Workflow review Q5 (upload dates on the source edit page later) and Q7a (also add on the apply step): on the form,
  previewed with the source.
- Quorum plan's entry (the statistics' **Change…** page) and the round editing plan's add-juror page: the form.

**Decisions that stand as they are:** the preview-then-apply rule and voted files leaving only by explicit choice
(parity decision 3); membership apply 1–6; workflow review Q1–Q4, Q6, Q9–Q13; the rating rule (rating-lock plan Q1 c,
Q2 b); quorum Q1 and its defaults; round editing D1–D3 (reassign on running rounds only); round flow navigation
D1–D4 (Back to the origin, same-tab links, names).

## 9. Build order

Each phase is its own PR and leaves the tool consistent: a group moves onto the form whole, with its pointers and its
page removed in the same PR.

1. **Lock model and texts** (M). `SettingLock` becomes `Editable` / `ReadOnly(reason)` / `NotYet`; P5's meaning of
   votes; read-only settings shown as text with factual reasons; the "elsewhere" pointers stay only where a later
   phase removes them. `RoundEditStateSpec`, Round info's specs.
2. **Setup on one form** (L). Stage 3 on the form (the jurors form's fields and its Distribute with its preview);
   **Save** keeps the jurors' part without distributing; the review page's **Choose jurors →**; the jurors form route
   redirects.
3. **Files on the form after distribution** (L). The Files section editable on a distributed round; Save → the
   source preview → apply; upload dates and "also add" in it; the source edit page and its three links go.
4. **Jurors and jurors per file on the form** (L). Adding a juror and the jurors per file in the Jurors section,
   previewed with today's figures; the add-juror and quorum pages redirect; the statistics' shortcuts open the form.
5. **Rating until the first vote** (M). The rating-lock plan's rule, through the preview.
6. **The rest of the task changes** (M). Distribute new files, Add extra files, top-up and the conflicts box on an
   open round through the preview, under the pause.
7. **Mixed saves** (M). One preview and one job for a save that changes several previewed settings (§6).
8. **The Rounds page** (S). Its state column shows one action, the next step's (today it can offer **Edit round
   N**, **Check the files**, **Distribute to jurors**, **Find the matching files again** and Start/Stop in one
   column); the pencil opens the form at the round's stage.
9. **The guide** (M). `docs/user` (round-create, round-files, round-files-running, round-jurors, rounds,
   statistics) rewritten for one form; screenshots with the P4 shot work.

## 10. Open questions for the maintainer

- **Q1. Mixed saves.** Allow one save to change several previewed settings (one preview, one job, §6), or keep one
  previewed change per save? Recommended: allow it (phase 7), refusing the mix until then.
- **Q2. Task changes without a pause today.** Distribute new files, Add extra files and the top-up give out new tasks
  without pausing the round. Put them through the preview and the pause like every other task change (§6)?
  Recommended: yes, one rule.
- **Q3. "Save" during setup.** Stage 3's **Save** keeps the jurors, rating and texts without distributing (today only
  Distribute saves them). Recommended: yes.

## 11. Left to the builder

The form's markup and section order within these rules; how the preview job generalizes today's source preview and
membership apply (one job kind with steps, or today's kinds called in order); the redirects' exact targets (anchors
of the form's sections); message keys and their wording in all four languages; which specs move with the pages they
test. Each phase updates the practices doc it touches (UI practices for the form, db practices for a new job step)
and the guide pages of its group.
