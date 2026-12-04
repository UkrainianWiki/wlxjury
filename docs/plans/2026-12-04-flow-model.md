# Flow model: the round pages' navigation as data, drawn and checked

**Status:** draft, 2026-12-04; nothing decided. Written from the maintainer's question of the same day: the round
pages' navigation was changed many times, flows and controls are still illogical or contradict each other, and is
there a way to model the user's flows while planning, show them for approval, and check them for consistency. A pilot
is in [flow-model/](flow-model/): a model of the round pages as built on master at `4e8bc6da`, a script that checks
and draws it, and its findings (§4). No application code, test or CI step is changed. The questions are in §8.

## 1. The problem

- The [UI-path plan](2026-11-25-ui-path-testing.md) (2026-11-25) found that each page decides alone what it offers
  and each controller alone what it allows. The [round flow plan](2026-12-02-round-flow-navigation.md) (2026-12-02)
  found twelve more contradictions of another kind: where Back, Cancel and a success go, three links to one page,
  several names for one page, no rule for new tabs, the Rounds page's filter lost.
- Both were found by reading the pages after they were built, and fixed page by page. Nothing holds the whole
  picture: which page offers which control, in which round state, to whom, where it leads and what it takes along.
  A plan describes its own change in prose, so a contradiction with another page shows only once both are built.
- What exists: `controllers.RoundOrigin` (where Back and Cancel go), `controllers.RoundNextStep` (a round's setup
  step, one source for every page), and the `RoundActions` matrix the UI-path plan decided (its §4 step 3, "offered
  means allowed"), which is not built: `app/` has no `RoundActions` at `4e8bc6da`.

## 2. Approaches

| Approach | What is approved | What is checked | Why or why not |
|---|---|---|---|
| Mock-ups in a design tool (Figma) | pictures of screens, a click-through of one path | nothing | It shows how one screen looks in one state. The contradictions here are between pages and states: a picture can't be compared, diffed or checked, and it lives outside the repository. |
| Diagrams drawn by hand in a plan (Mermaid) | the diagram | nothing | Reviewable in a PR, but drawn from the author's belief, not from a model or the code, and it goes stale. |
| A statechart tool (XState with its visual editor) | the statechart | paths generated for browser tests | A real option. It makes a JavaScript toolchain and an outside editor the source of truth of a Scala application's pages. |
| A formal model (TLA+, Alloy) | the specification | every reachable state | Too much for navigation. It would pay off for the round's lifecycle with concurrent jobs, a different question. |
| **The flow as data in the repository, checked and drawn by a script** (the pilot) | the model's diff, the generated diagram, a page to click through | the rules of §3.2 on the model; the model against the views | Small, in the PR, no new toolchain; the rules are the project's own decisions (D1–D4 of the round flow plan) written once. |
| The flow in Scala, read by the views and controllers | the same, exported | the same, and the code can't differ from it | The end state (§7 step 4): it joins `RoundOrigin` and `RoundActions`. More work, and worth it only once the model's shape has settled. |

Recommended: the data model now, moving into Scala as the one source when `RoundActions` is built.

## 3. The pilot

### 3.1 Files

- [flow-model/round-pages.toml](flow-model/round-pages.toml): the model. 14 round pages (Rounds, Add round, Edit
  round N, Round info, Statistics, Round files, the jurors form, Jurors per file, Add juror, Reassign, Disqualified
  files, Edit source and filters, its preview, a file list's lines) and 4 pages outside them, 121 controls. A control
  is one line: its label's message key, the page it opens or the action it posts with where a success and a refusal
  land, what it carries (the filter, this page as the way back), a new tab, and who sees it in which round state.
- [flow-model/flow.py](flow-model/flow.py): `check` (the rules), `render` (the report and the walker), `extract` (the
  views' links and forms as built). Python 3.11, standard library.
- [flow-model/round-pages.md](flow-model/round-pages.md): generated. Three diagrams (an admin with a round being set
  up, an admin with a round given out, an organizer), the findings, and a table of every page's controls.
- [flow-model/walker.template.html](flow-model/walker.template.html): the walker's page. `render` writes it with the
  model to `target/flow-model/walker.html`: pick a role and a round state, then click through what each page offers.
  It shows where Back would go and whether the Rounds page's filter is still carried, follows a button's success or
  refusal, and lists the findings of the page it is on.

Round states in the model: being set up (files being found; no file matched; a re-apply unfinished; ready for its
jurors), given out (open; stopped). Roles: an admin, an organizer.

### 3.2 The rules

Each is one of the project's decisions, or a rule the earlier findings imply, checked on the model alone.

| Rule | From | As built |
|---|---|---|
| N1 One name per page: a link says its page's name | round flow D4 | 5 |
| N2 "Back to …" says the page's name | D4 | 2 |
| N3 One label, one thing: the same words never name a link and a button, or two pages | D4 | 1 |
| T1 Same tab: only reference pages open in a new one | D2 | 2 |
| F1 The Rounds page's filter is kept between pages that take it | D3 | 8 |
| B1 Back and Cancel return to the page the user came from | D1 | 5 |
| B2 A page with no Back has a link to every page that opens it | D1 | 5 |
| D1 One link per target on a page | D2 | 10 |
| A1 Offered means available: a link opens a page that has something to do in that state | UI-path §3 a | 1 |
| R1 Every page is reachable, and none is a dead end | UI-path §3 b | holds |
| S1 A round being set up: every page offers its next step | UI-path §3 b | holds |
| P1 Every form says where it lands | round flow findings 1, 3 | holds |
| V1 The model and the views list the same links and forms | | holds |
| V2 The model and the views agree on new tabs and on what a link carries | | holds |

### 3.3 What keeps the model and the pages the same

Today, by the pilot (static, both directions):

- **V1:** every `routes.Controller.method` a round template uses is a control of the model in that template, and
  every control of the model is found in its template. A link added to a template without a line in the model fails,
  and so does a line whose link was removed. Data endpoints and what the pilot leaves out are listed in the model
  with a reason (`[ignore]`, `[[unmodelled]]`).
- **V2:** a new tab, and what a link carries, where the URL is written in the `href` itself.
- Tried by changing the model: a control dropped, a new tab added and a filter removed were each reported.

Not checked yet; in the pilot these are as read from the templates and controllers:

- when a control shows (the round's state, the role);
- where a form's success and refusal land (the controllers' redirects);
- URLs built in Scala (`RoundInfo.formUrl`, `RoundOrigin.Back.url`) or over several lines of a template.

What would check them (§7 steps 3 and 4):

1. **A rendered-page spec.** One fixture round per state; each page rendered for each role; its `a[href]` and
   `form[action]` compared with the model's controls for that state and role, failing in both directions; each form
   posted once to succeed and once to be refused, the redirect compared with the model.
2. **One source.** The views and controllers build their links and redirects from the model, as `RoundOrigin` does
   for Back: the target, what is carried, the tab and the label then can't differ, and only the conditions need the
   spec.

### 3.4 Limits of the pilot

- Left out: a round whose creation failed, was cancelled or did not finish; a round a job holds or that was left
  frozen; jurors' pages; root's maintenance buttons (listed as unmodelled). The gallery, users and contest pages
  are not modelled.
- `extract` reads templates as text. It is exact for a route used in a link or a form on one line, which is how
  the round templates are written.
- The findings are the rules' output on a model one reader transcribed. Each should be confirmed on the page before
  it is fixed.

## 4. Findings as built (`4e8bc6da`)

The full list is in [round-pages.md](flow-model/round-pages.md#findings) (39). Grouped, with a proposed class:
**fix** (contradicts a decision), **decide** (the maintainer's), **accept** (decided before: to be recorded in the
model with its reason, so the rule stops reporting it).

| # | Rule | Finding | Class |
|---|---|---|---|
| 1 | A1 | Round info's Jurors group links the jurors form in every setup state. The step bar, the next-step box, and Round info's own About and Rating groups link it only once the files are found (`RoundNextStep.distributeAllowed`). While the files are being found the form has nothing to fill in. | fix |
| 2 | B1 | A proposed list's lines page links "Back to the preview" without the preview's origin or the filter: after a look at the lines, the preview's Back goes to Round files, not to the page that opened the source edit. | fix |
| 3 | B1 | "Edit round N" in the setup line of Disqualified files, and "Which files" in the jurors form's step bar, open the round form without saying where from: its Cancel and Save go to the Rounds page. Statistics and Round info pass themselves. | fix |
| 4 | B1 | From the preview, "The round's conflicts of interest" and "Edit source and filters…" pass on the preview's own origin: Back on Disqualified files, and Cancel on the source edit, skip the preview. | decide |
| 5 | B2 | The jurors form is opened from Round info and from Disqualified files, and links back only to Round files and Rounds. | decide |
| 6 | N1 | The page titled "Disqualified files" (renamed 2026-12-02) is linked under four names, none of them its title: "Conflicts of interest of this round" (round form, Round info), "Disqualified files and conflicts of interest" (Statistics, the Rounds page's notice), "The round's conflicts of interest" (preview), "Why they were disqualified, and requalifying them" (Round files). | fix |
| 7 | N2 | "Back to the round form" names a page that every link calls "Edit round N" (D4). | fix |
| 8 | N3 | "Distribute to jurors" is a link that opens the jurors form (on five pages) and the button that distributes. The step bar calls the same page "Jurors"; Round info, "Edit". | decide |
| 9 | D1 | The round form of a round given out has three links to "Edit source and filters…" (beside the source, at "also add these files", in Filters) and two "Change…" to Jurors per file (the field, the Jurors panel). | decide |
| 10 | D1 | Round info has two links to Statistics and up to three to Round files. Statistics hides its "Round files" when its setup line links the page (D2, `RoundNextStep.linksReview`); Round info does not. | fix |
| 11 | D1 | Round files of a round being set up: the step bar's "Which files" and the box's "Edit round N" open the same form, its "Jurors" and "Distribute to jurors" the same jurors form; the jurors form has "Check the files" and "Round files". With an unfinished re-apply, Rounds, Round info and Statistics each show "Edit round N" twice. | decide |
| 12 | F1 | The links to another round ("Round N", its statistics) drop the filter on the round form, Statistics and Add juror. Root's "Release" comes back to the unfiltered Rounds page. | fix |
| 13 | T1, F1 | "Round N on the Rounds list" in the form's wait box opens a new tab, without the filter. | accept or decide (the wait box keeps the form open on purpose) |
| 14 | F1 | Round files and a list's lines take no filter, so it ends there (to Statistics, Round info, the preview). | accept (round flow plan §4, "The review page takes no filter") |
| 15 | B2 | Round files of a round given out has no "Edit round N" (decided 2026-12-01), so the form's "Round files" has no link back; Statistics of a round given out does not link Round files. | accept or decide |
| 16 | N1, N2 | "Info on round N" (the Rounds page's icon) for "Round info"; "Back to the preview" for "Preview of a file change". | accept |

Seen by walking, not reported by a rule: Round info → Edit round N → Change… (jurors per file) → Back returns to the
form, whose Cancel now goes to the Rounds page, not to Round info. This is the round flow plan's "one level" (§4, as
built). A rule for a round trip (B1 over two steps) would report it if it is not wanted.

### What the rules would have reported before the round flow plan

Of that plan's twelve findings: 1–3, 5 and 6 are B1 or P1 (a success or Back that ignores where the user came from);
4 is B1 (a page with no way back); 7 is D1; 8 is T1; 10 is F1; 11 is N1 to N3. Not covered: 9 (an action offered on
one page only) and 12 (a help topic), which the model has no fields for.

## 5. How a plan would use it

1. A plan that adds, removes or moves a link, a button, a Back or a page changes `round-pages.toml` in its own
   draft PR. The diff is the proposed flow: one line per control.
2. `flow.py check` passes, or each finding is accepted in the model with its reason. `flow.py render` gives the
   diagram and the walker, which the maintainer reads and clicks through before deciding.
3. The build follows the model. V1 and V2 fail in CI until the templates match it, and afterwards whenever a
   template changes without it.
4. Review: "a changed link, button or redirect changes the model" joins the UI review checklist.

## 6. Cost

The pilot took one session: reading 14 pages' templates and their controllers' redirects, 121 lines of model, about
450 lines of script. Keeping it: one line per changed control. The rendered-page spec (§7 step 3) is the larger
piece: fixtures for six round states and two roles.

## 7. Steps (proposed, each its own PR)

1. **This PR:** the plan and the pilot, as documents. Nothing runs in CI.
2. **Triage and rules:** the maintainer's classes for §4; the fixes as their own PRs; accepted findings recorded in
   the model (`accept = "reason"` on the control, which `check` then lists apart). Then `flow.py check --strict` in
   CI, with a self-test as the other guards have (testing practices §4.2), and the script moved to `scripts/`.
3. **Rendered-page spec** (§3.3): the conditions and the redirects checked against the running pages; the states of
   §3.4 added to the model.
4. **One source:** with the `RoundActions` matrix (UI-path plan §4 step 3), the conditions move to Scala, the views
   and controllers read them, and the data file is exported from the code or replaced by it.
5. **Other areas,** if it proves useful: users and invitations, the contest pages, the juror's gallery and large view.

## 8. Questions for the maintainer

1. **Adopt the model for changes to the round pages (§5)?** Recommended: yes, from step 2 on.
2. **Where the model lives.** (a) The data file, checked by a script (the pilot), until step 4; (b) Scala from the
   start, the diagram and walker exported from it. Recommended: (a), since the shape of the model will still change
   while the rules are triaged.
3. **The rules.** Are the fourteen of §3.2 the project's rules? In particular D1: does a setup step's link (the step
   bar, the next-step box, a setup line) replace a page's permanent link to the same page, as on the round form and
   Statistics, or may both show?
4. **The findings of §4:** which to fix, which to accept.
5. **The walker.** Generated locally to `target/` (the pilot), or also published with a PR that changes the model, so
   that it can be opened without a checkout?
6. **The states left out (§3.4):** added with step 3, or before the first use in a plan?

## 9. Not in this PR

No application code, test, CI step or practices doc changes. The practices docs (UI, testing, workflow) get their
rule in the PR that puts the check into CI (step 2).
