# Flow model: the round pages' navigation as data, drawn and checked

**Status:** decided, 2026-12-04, in the course of the day it was written; the pilot is built, nothing else. It
began from the maintainer's question: the round pages' navigation was changed many times, flows and controls are
still illogical or contradict each other, and is there a way to model the user's flows while planning, show them
for approval, and check them for consistency. A pilot is in [flow-model/](flow-model/): a model of the round pages
as built on master at `4e8bc6da`, a script that checks and draws it, and its findings (§4). No application code,
test or CI step is changed.

Where the decisions are:

- **The model is adopted,** and it moves into Scala as a small module, with the round's states as types and the
  `RoundActions` matrix as its function (§8, §11, §12).
- **The round pages are redesigned** as design D, one page per round with four tabs (§10; four designs were
  modelled and compared).
- **How D is built** is its own plan: [the round pages, design D](2026-12-04-round-pages-d.md).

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

**Since the flow module** ([its plan](2026-12-04-flow-module.md)) the model, the rules and the tool are Scala, in the
build's `flow` project: the models in `flow/src/main/scala/flow/models/`, the tool `flow.FlowTool` (`check`,
`render`, `compare`, `findings`). The pilot's script and its models of today's pages and of design D are removed;
the generated reports and variants A to C stay in [flow-model/](flow-model/README.md). What follows describes the
pilot as it was.

- `flow-model/round-pages.toml`: the model. 14 round pages (Rounds, Add round, Edit
  round N, Round info, Statistics, Round files, the jurors form, Jurors per file, Add juror, Reassign, Disqualified
  files, Edit source and filters, its preview, a file list's lines) and 4 pages outside them, 121 controls. A control
  is one line: its label's message key, the page it opens or the action it posts with where a success and a refusal
  land, what it carries (the filter, this page as the way back), a new tab, and who sees it in which round state.
- `flow-model/flow.py`: `check` (the rules), `render` (the report and the walker), `compare`
  (models side by side), `extract` (the views' links and forms as built). Python 3.11, standard library.
- [flow-model/round-pages.md](flow-model/round-pages.md): generated. Three diagrams (an admin with a round being set
  up, an admin with a round given out, an organizer), the findings, and a table of every page's controls.
- `flow-model/walker.template.html`: the walker's page. `render` writes it with the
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
  and so does a line whose link was removed. It compares by presence, a template and a route at a time, not by
  count: of two links of one template to the same route, one removed is not seen. Data endpoints and what the
  pilot leaves out are listed in the model with a reason (`[ignore]`, `[[unmodelled]]`).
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

(Written for the pilot. Since the flow module the model is `flow/src/main/scala/flow/models/AsBuilt.scala` and the
tool `flow.FlowTool`: UI practices §3.7.)

1. A plan that adds, removes or moves a link, a button, a Back or a page changes `round-pages.toml` in its own
   draft PR. The diff is the proposed flow: one line per control.
2. `flow.py check` passes, or each finding is accepted in the model with its reason. `flow.py render` gives the
   diagram and the walker, which the maintainer reads and clicks through before deciding.
3. The build follows the model. V1 and V2 fail in CI until the templates match it, and afterwards whenever a
   template changes without it.
4. Review: "a changed link, button or redirect changes the model" joins the UI review checklist.

## 6. Cost

The pilot took one session: reading 14 pages' templates and their controllers' redirects, 121 lines of model, about
750 lines of script (with §10's comparison). Keeping it: one line per changed control. The rendered-page spec (§7 step 3) is the larger
piece: fixtures for six round states and two roles.

## 7. Steps (proposed, each its own PR)

(The first proposal. What was decided instead is §11 and §12, and design D's build plan.)

1. **This PR:** the plan and the pilot, as documents. Nothing runs in CI.
2. **Triage and rules:** the maintainer's classes for §4; the fixes as their own PRs; accepted findings recorded in
   the model (`accept = "reason"` on the control, which `check` lists apart, as §10's models do). Then `flow.py check --strict` in
   CI, with a self-test as the other guards have (testing practices §4.2), and the script moved to `scripts/`.
3. **Rendered-page spec** (§3.3): the conditions and the redirects checked against the running pages; the states of
   §3.4 added to the model.
4. **One source:** with the `RoundActions` matrix (UI-path plan §4 step 3), the conditions move to Scala, the views
   and controllers read them, and the data file is exported from the code or replaced by it.
5. **Other areas,** if it proves useful: users and invitations, the contest pages, the juror's gallery and large view.

## 8. The questions of this plan's first draft, as decided (the maintainer, 2026-12-04)

1. **The model is adopted for changes to the round pages (§5):** each PR of design D's series changes the model
   first (its build plan, §6).
2. **Where the model lives:** in Scala, a module of its own (§12.4); the pilot's data file and script go when the
   module gives the same findings.
3. **The rules:** the fourteen of §3.2. For "one link per target on a page", a setup step's own Next button beside
   the tabs is accepted in the model with its reason.
4. **The findings of §4:** none is fixed apart on today's pages; each goes with the step of D that rebuilds its
   page.
5. **The walker:** written under `target/` by the tool that holds the model; not published.
6. **The states left out (§3.4):** modelled in the module before anything is built on it (D's build plan, §4).

## 9. Not in this PR

No application code, test, CI step or practices doc changes. The practices docs (UI, testing, workflow) get their
rule in the PR that makes the model a rule (step 0 of design D's series).

## 10. Simpler designs, modelled

The maintainer's second question (2026-12-04): 14 pages and 121 controls; is there a simpler model, with fewer pages,
controls and steps, that does the same tasks? This section is the model used as §5 describes: three designs written
as model files, checked by the same rules and compared by `flow.py compare`. Nothing here is decided beyond §10.2.

### 10.1 What the model shows about today's pages

- The 14 pages hold **13 different actions** (forms' buttons) and **87 links**. Every task is two to four clicks from
  the Rounds page. The load is in the parallel routes, not in the steps.
- 32 links go between five pages that show the same round (Rounds, the round form, Round info, Statistics, Round
  files); 24 are a setup step's links, repeated on seven pages; 45 links must carry the way back, and 73 the filter.
- Round info and the round form show the same settings; the form's Jurors panel is the Statistics page's table;
  Round files and Disqualified files show the same files; add juror, reassign, jurors per file and the source change
  are four flows of the same two steps (preview, confirm) on five pages.

### 10.2 Decided so far (the maintainer, 2026-12-04)

- **Statistics is loaded already** and stays a page to read: the votes of each juror in detail.
- **Jurors is the home of every jury change** (pause and resume, Add juror…, Reassign files…, jurors per file).
  Statistics repeats one of them in place, as a helper: pause and resume, beside the juror's votes.
- **The Rounds page links Jurors and "Edit source and filters…"** for a round given out, one click from the list.
- **What the jurors are told is edited where the jury is changed, on Jurors:** the directions, the coordinator note
  and the deadline. The maintainer's reasons: they are about people; how many files each juror gets is known only
  once the jurors and the jurors per file are chosen; and a change of the distribution (a juror added, files
  reassigned, the jurors per file) changes that number, so what the jurors were told may need changing with it.
  Today that means another page: the jury changes come back to Statistics, the texts are on the round form.
- **The rating is on Jurors too** (its type, the criteria, the file score rule, the worst mark; what of it can
  change in a round's state stays as it is, but for the vote type and the highest rate, which the maintainer
  opened until the first cast vote the same day: design D's plan, §9, 10). The maintainer's reasons: it can be planned ahead, but it depends on
  how many files there are and how many each juror gets, since many files call for a coarser vote than few; and the
  directions tell the jurors which kind of vote they have.
- **A jury change says so where it lands.** After a juror is added, files are reassigned or the jurors per file
  change, the success message on Jurors ends with "Each juror's share changed. Check the directions and the deadline
  below." (the maintainer, 2026-12-04). In the models it is the `says` of the three buttons.
- **The order on Jurors follows from this:** the jurors, the jurors per file, the files each juror gets, the rating,
  the directions and coordinator note, the deadline.

These hold in all four designs below.

### 10.3 Four designs

Each keeps the 13 actions. All four have one **round menu** on the round's main pages in place of the pages' own
links to each other; while a round is being set up, the menu shows its three step pages as the numbered steps (the
step bar is part of it).

- **A: one home per task** ([model](flow-model/round-pages.variant-a.toml), [report](flow-model/round-pages.variant-a.md)).
  Today's pages, less one. Jurors lives for the round's whole life: setup step 3 before distribution, the jury's
  changes after. The round form loses its Jurors panel and keeps one "Edit source and filters…". Add juror, Reassign
  and Jurors per file open from Jurors and come back to it. Disqualified files is a page of the menu and needs no
  Back. A file list's lines become a tab.
- **B: the same things merged** ([model](flow-model/round-pages.variant-b.toml), [report](flow-model/round-pages.variant-b.md)).
  A, and: Round info and the round form are one page, the settings as read with Edit per group in place; Disqualified
  files is a tab of Round files; add juror, reassign and jurors per file show their preview on Jurors in place. The
  source edit and its preview stay two pages.
- **C: one page per round** ([model](flow-model/round-pages.variant-c.toml), [report](flow-model/round-pages.variant-c.md)).
  B as one page "Round N" with four tabs (Statistics, Round files, Jurors, Round info) and a shared header with the
  round's state, Start and Stop. The source edit opens in Round info's Files group; its preview is the one page
  beside Rounds and Round N.
- **D: C with one way of editing** (model: `flow/src/main/scala/flow/models/DesignD.scala`; [report](flow-model/round-pages.variant-d.md)).
  The maintainer's idea (2026-12-04): the same editing when a round is created and when it is changed, each section
  open for editing where the round's state allows it, with no read page and no "Edit" click. The round form is the
  page, on two tabs ("File rules" and "Jurors and voting"); Round info as a page of its own goes, and an organizer sees
  the same tabs with nothing to change. A
  section's button says what it does in the round's state: Save; "Save and find matching files" or "Re-apply
  filters" before distribution; "Preview the change" for the source and filters of a round given out.

| | As built | A: one home per task | B: the same things merged | C: one page per round | D: C with one form |
|---|---|---|---|---|---|
| Pages | 14 | 13 | 8 | 3 | 3 |
| Views (a page's tabs counted each) | 14 | 13 | 8 | 7 | 7 |
| Controls (a round menu's links counted once) | 121 | 69 | 52 | 49 | 48 |
| of them links | 87 | 36 | 22 | 21 | 21 |
| of them buttons | 18 | 19 | 19 | 18 | 18 |
| Different actions behind the buttons | 13 | 13 | 13 | 13 | 13 |
| Pages with a Back to the page that opened them | 8 | 7 | 3 | 2 | 2 |
| Links that must carry the way back | 45 | 11 | 4 | 4 | 4 |
| Most controls an admin sees on one page | 19 (Edit round N) | 11 (Jurors) | 11 (Jurors) | 12 (Jurors) | 12 (Jurors) |
| Findings | 39 | 0 | 0 | 0 | 0 |
| Findings accepted with a reason | 0 | 2 | 2 | 1 | 1 |
| **Clicks from Rounds to the button, with it** |  |  |  |  |  |
| Distribute a round to its jurors | 2 | 2 | 2 | 2 | 2 |
| Change a running round's settings | 2 | 2 | 3 | 3 | 2 |
| Pause or resume a juror | 2 | 2 | 2 | 2 | 2 |
| Add a juror | 4 | 4 | 3 | 3 | 3 |
| Reassign a juror's files | 4 | 4 | 3 | 3 | 3 |
| Change the jurors per file | 4 | 4 | 3 | 3 | 3 |
| Change the source or filters | 4 | 3 | 3 | 4 | 3 |
| Disqualify files | 2 | 2 | 2 | 2 | 2 |

How to read it:

- **B and C are almost the same flow.** They differ by three controls. What C adds is presentation (tabs, one
  header) and what it costs: every round URL, the guide, the help links, the screenshots and the browser tests
  change at once. B can be reached from A one merge at a time.
- **A removes 52 controls and merges only a file list's lines into a tab.** The rules that report 39 findings today report none on A; two are
  accepted with a reason (the setup step's own "Next: jurors" beside the menu's step 3; "Edit source and filters…"
  again from a preview, whose Cancel leaves the whole change).
- **Clicks hardly change.** B and C save one on each jury change (no separate page for it) and cost one on a
  settings change (Edit, then Save). The gain of all three is fewer routes, names and ways back, not fewer clicks.
- A click count here is a path in the model. It does not measure how long a merged page is, how its groups read, or
  the work to build it.

To click through today's pages or design D: `sbt "flow/runMain flow.FlowTool render"`, then open the page it
writes under `target/flow-model/`. (Variants A to C were walked with the pilot's script, which is gone.)

- **D is C without the "Edit" click:** a settings change is two clicks again, a source change three.

What each design changes beyond links, to be checked before it is chosen:

- All three: Round files takes the Rounds page's filter along (today its `status` parameter is its own tab's).
- A, B, C: the setup line on Statistics, Round info and Disqualified files becomes text, since the menu has the
  step's link. This narrows the UI-path plan's decision that every such page links the current step.
- B, C: "Edit per group in place" rests on how little of a round given out can change on its form
  (`RoundEditState`). Changeable there: the name, track, directions, coordinator note and deadline, the file score
  rule, the worst mark, "leave out conflicts of interest", and "Distribute new files". Shown but not changeable
  there: the source and filters and the jurors per file (changed on their own pages), the upload dates, the rating
  type, the criteria once it has started, and the jurors. Round info already shows all of these as read, with the
  reason of each lock, so the merged page needs edit fields for the first list only. A round being set up can change
  everything: its step 1 stays the full form, as a second mode of the page.
- B, C: with each jury change's preview in place and the texts' section, Jurors has 11 (B) or 12 (C) controls for an admin of an open round.

- D: Round info, built as the page that shows a round's settings as read (the Round info plan, decided 2026-12-01),
  goes as a page; what it shows moves into the form's sections.
- D: one way of editing also asks for one place per setting. Today the texts for the jurors and the rating are on
  setup step 3 (the jurors form) before distribution and on the round form after it (the setup steps plan, D1). In
  the model they stay on the Jurors tab for the round's whole life, split as the setup steps split them: the first
  tab has what decides the round's files, Jurors what is about the jurors and their voting (the maintainer, 2026-12-04:
  the directions and the deadline are about people too). The Jurors tab is then the longest page: the jury and its
  changes, the rating, the texts (12 controls for an admin of an open round, as in C).
- D: a tab with sections of different buttons (Save here, "Preview the change" there) needs each section's button
  beside its fields, not one Save for the page.

### 10.4 Questions for the maintainer

7. **Decided (the maintainer, 2026-12-04): D is the target.** (The recommendation before the day's decisions was B,
   built as A first; most of them describe D.) How it is built is §11.
8. **The round menu:** D has it as its tabs, and the Rounds page has it as each round's popup (question 9).
9. **Decided in D's build plan (its §9, 1): a popup menu and the round's name as a link.** As asked: the Rounds
   page's row would have five links for a round given out in A (Round info, Statistics, Edit round N,
   Jurors, Edit source and filters…). Keep all five, or drop one that the menu reaches (B has four, C three)? The
   maintainer's idea (2026-12-04): all of them in one popup menu per round. It would be the round menu itself, the
   same names in the same order, shown as a popup on the Rounds row and as a row of links on the round's pages. Open:
   whether the round's name stays a direct link (to which page), since a popup alone adds a click to every task.
10. **Decided (the maintainer, 2026-12-04): the Jurors page is named "Jurors and voting",** in every design, since
    it holds the jury, the rating and what the jurors are told. Not "Jurors and votes": the votes themselves are on
    Statistics. In the models it has that name for the round's whole life, setup step 3 included ("3 Jurors and
    voting"); elsewhere in this section "Jurors" is short for it.
11. **Decided (the maintainer, 2026-12-04): the first two tabs are "File rules" and "Matching files".** One is the
    rules, the other their result, and the names say so: different head words, and "matching" has its object, the
    rules.
    - **"Matching files"** is the page of a round's files in every design, for the round's whole life: today's
      "Round files" and setup step 2's "Check the files", one page under two names. The tool already calls its
      content that ("Save and find matching files", "Matching files: N" on the Rounds page). "Check the files" stops
      being a name and becomes the step's sentence. The page lists a round's files by status and where they came
      from, with no votes; the galleries and lists on Statistics list the votes on them.
    - **"File rules"** is D's first tab, setup step 1 included: the source, the filters, the upload dates and the
      conflicts of interest, under the round's name and track. Not "Settings", which reads as all of a round's
      settings; not "Source and filters", which is more technical; not "Which files", which beside "Matching files"
      does not tell the rules from their result (it can stay as the tab's heading or help line). A link to the tab
      says "File rules": in D the Rounds page's second link for a round given out is that, not "Edit source and
      filters…".
    - D's tabs, in the order of the setup steps: File rules, Matching files, Jurors and voting, Statistics.
    - In §10.3 above, "Round files" is this page under its name of today.

**A gap seen on the way,** on today's jurors form: it has the matching files' count, the jurors, the jurors per file
and the deadline, but not the number they give, the files each juror gets. A line with it (files × jurors per file ÷
jurors, updated as the two are chosen) above the deadline is a small change of its own, in any design.

## 11. Building D: the matrix, the model, the tests and the guide

Two questions of the maintainer (2026-12-04) after choosing D: should the `RoundActions` matrix (decided 2026-11-25,
not built) be done with this change, and can it reuse the model, which came with a script in another language? And an
idea: the model could drive the tests' and the documentation's matrix. This section answers and proposes; its
questions are 12 to 14.

### 11.1 The matrix now, as D's first step

Yes, and before any page changes.

- **D's rule is the matrix.** "Each section open for editing where the round's state allows it, and shown with the
  reason where it does not" is the UI-path plan's `Offered | Refused(reason) | Hidden`, for every setting and every
  action, on every tab.
- **Its pieces exist, apart.** `RoundEditState` with `SettingLock` (`Editable`, `Elsewhere`, `Locked(reason)`) is
  that matrix for the settings; `RoundNextStep` for the setup step; `RoundRebalanceHandler.addOffered`,
  `RoundReassign.reassignableJurors`, `RoundQuorum.offered` and `RoundJobGate` for the jury's and the files'
  changes. Each page asks them in its own template. `RoundActions` is one function of the round and the viewer that
  gives all of them, which the tabs and the controllers both read.
- **Built first, as a refactor:** the conditions moved unchanged, no page changed, checked against the model of the
  pages as built (§11.2). D's tabs are then written on it. Written the other way round, D's templates would get
  their own conditions and be rewritten later.
- As the UI-path plan says, the refusals under the round's lock stay where they are; the matrix is the check before
  them.

### 11.2 The matrix and the model are one table

- **The model's "who" and "when" columns are the matrix's expected table.** A control's roles and states say when
  it is offered. `RoundActions` computes the same from a round and a viewer. With the same ids (a control's id is
  the action's), the same state names (the setup step's four and open or stopped) and the same roles, a spec is one
  loop: for each state and role, a fixture round, and `RoundActions` must offer exactly the model's controls. The
  UI-path plan's "table-driven spec over state × role × condition" gets its table from the model instead of a second
  one written in Scala.
- **On the other language:** the model is data (TOML); the script is tooling, as the repository's other 26 Python
  scripts are (`scripts/docs-links.py`, `scripts/story-coverage.py`, the private-strings check), run by CI. The
  application gets no Python. What must not happen is two hand-written copies of one fact with nothing between them.
- **Three ways to tie them,** from loose to tight:
  1. **A spec reads the model.** `flow.py export` writes the model as JSON beside it, committed and
     checked for freshness as the generated reports are; the spec reads it with play-json, which the application
     has. No new dependency. Two copies (a model line, a Scala condition), and a failing test when they differ.
  2. **Scala generated from the model** at build: the static part (ids, label keys, targets, what is carried,
     states, roles) becomes a Scala object, and a view can only render a control the model has. One copy; a
     generator to keep.
  3. **Scala as the source,** exporting the model for the checks and the drawings. One copy, in the application's
     language; a design variant then needs a compile, where today's four variants were four data files.
- **What Scala holds either way:** `RoundActions` (the conditions are code: they read the round's jobs, votes and
  jurors) and the round menu (D's tabs: their order, label keys, who sees them and when), rendered as the tabs and as
  the Rounds page's popup.

### 11.3 The model as the tests' and the guide's matrix

The repository has the parts: the story catalogue (`docs/testing/stories.md`) with `scripts/story-coverage.py`, the
help links' table (`views.HelpLinks`, `HelpLinksSpec`), `scripts/docs-links.py`, the guide's screenshots spec. Each
keeps its own list of what exists. The model can give them that list.

- **Tests, generated from the rows:** every control in every state for every role is a case of one spec, not a
  hand-written example: it is offered exactly when the model says; its link has the model's target and carries what
  the model says; its button, posted once to succeed and once to be refused, lands where the model says.
- **Negative authorization from the same rows:** for every button, each role the model does not list (an organizer,
  a juror, another contest's admin, signed out) is refused. The rule that a permission change has negative tests
  gets its cases from the model.
- **Coverage:** a report of the model's rows no test exercised, as the story coverage lists stories no test cites.
- **Stories as paths:** a story of the catalogue names its path through the model (the controls' ids, a role, a
  state). `flow.py` checks that each story can still be walked, so a design that breaks a story shows when it is
  planned; the browser journeys (UI-path plan §3 c) follow the same paths, tagged with the story's id as today.
- **The guide:** each page of the model names its guide page and anchor and its help topic. Checked: every page has
  them; a guide section names its page's controls by their labels' words (from `conf/messages.en`), so a renamed
  control fails the check until the guide follows; the screenshots' list is the model's pages in their states.
- **A table the guide can take:** per page, what can be done in which state, generated from the model.

### 11.4 Order (proposed)

1. This PR: the plan and the pilot.
2. The model's export, the spec that reads it, and `RoundActions` as a refactor of today's pages (§11.1, §11.2
   way 1), with the fixes of §4 that it surfaces.
3. D's build plan, a plan file of its own: the pages and their addresses (the old ones redirect), the messages in
   four languages, the guide, the help links, the stories and the screenshots, as a series of PRs that each change
   the model first. A likely series: "Jurors and voting" for the round's whole life (the texts and the rating there,
   the files-per-juror line, the message after a jury change); "Matching files" with Disqualified as its tab; "File
   rules" as the form, Round info removed; the tabs, the shared header and the Rounds page's popup.
4. The tests' and the guide's checks of §11.3, each when its part of D is built.

### 11.5 Questions for the maintainer

12. **Decided (the maintainer, 2026-12-04): way 3,** the model in Scala as a small module of its own, written with
    the `RoundActions` refactor (§12.4), the round's states as a sealed family (§12.6).
13. **Decided (the maintainer, 2026-12-04): stories as paths in the model** (§11.3) with each step of D, for the
    stories it touches.
14. **D's build plan** is written: [the round pages, design D](2026-12-04-round-pages-d.md), on this branch; the two plans
    stay in one PR.

## 12. Tying the matrix and the model: the ways compared; state-machine libraries

An investigation asked for by the maintainer (2026-12-04) after §11.2. Read in the repository on `4e8bc6da`; the
libraries' state checked on the web the same day (sources at the end).

### 12.1 What the repository gives and limits

- **Specs that read repository files exist** (`test/security/SourceScan.scala` and the guards built on it,
  `AssetDigestSpec`, `WebJarsSpec`): a spec reading the model is an established pattern.
- **One generator exists in the build** (`deploymentManifest`, a resource generator); no source generator. sbt
  1.9.6.
- **Compiler warnings are not errors** (`scalacOptions` has only the encoding and `-release:17`): a `match` on a
  sealed type that misses a case warns and compiles, unless that is turned into an error for it
  (`-Wconf:cat=other-match-analysis:error`).
- **A dependency must be at least 14 days old, maintained and used** (dependencies §1.1, §1.3), also a test-scope
  one.
- **One sbt at a time, across all worktrees** (workflow §4.2): whatever needs sbt while a design is being planned
  waits for the lock and a compile. This is a symptom, not a property of the project (the maintainer, 2026-12-04):
  the lock came from the machine's memory and the test compile's appetite for it, both to be resolved (the
  [test build cost plan](2026-11-30-test-framework-evaluation.md): the out-of-memory is in sbt's own JVM, where the
  one module's test sources compile; its levers include a module split). And a change is compiled and tested in any
  case. So the lock is not weighed against a way below.
- **Play's reverse routes are typed calls,** not strings: a control's address can't come from data alone. Some Scala
  function maps a control to its `Call`.
- **No fixture gives "a round in state X" by name** (a search of `test/` found none): the six states' fixtures are
  to be built in every way below, and are the larger part of the work.
- **The conditions are code in every way:** they read the round's jobs, votes and jurors. The model's states and
  roles are their coarse shape; a data condition ("a paused juror", "a juror with unrated files") is checked only
  where a fixture has it.

### 12.2 What each way guarantees

| A fact of the model | Way 1: a spec reads the model | Way 2: Scala generated from the model | Way 3: Scala is the source |
|---|---|---|---|
| The control is on its page | test (rendered page against the model) | test; and a round's view can only render a control through the model's helper | as way 2 |
| Its target, what it carries, its tab, its label | test | by construction: the helper takes them from the generated constants | by construction |
| When it is offered (state, role) | test | test; and compile time for "every control has a condition", if that warning is an error | test; or by construction if the condition's function is the model's field |
| Where its button lands | test | test, or by construction if the controllers ask the model | as way 2 |
| Found when | at test time | at compile time for a missing or removed control, else at test time | as way 2 |
| Hand-written copies of one fact | two, with a test between | one for the static columns | one |
| A design variant (as §10's four) | a data file, checked without a build | the same | a Scala value: a compile of a small module for each look |
| A plan's PR that changes the model | documents only | documents and a generated file | compiles: no longer a documents-only change |

### 12.3 Ways to build each

**Way 1.**

- **1a The model exported as JSON, committed** (`flow.py export`; CI checks it is fresh, as for the generated
  reports); the spec reads it with play-json. No dependency. One generated file in the repository.
- **1b The spec parses the TOML** with a test-scope parser. No generated file; a dependency to choose and keep.
- **1c The model in a format both read natively.** JSON: no comments, and a control per line is harder to keep
  readable. HOCON: Scala reads it with the config library Play brings, Python has no standard parser. Neither is
  better than 1a.
- **1d The other direction:** the spec writes what it saw (pages rendered per state and role) under `target/`, and
  `flow.py` compares. All the rules stay in one place; but the gate is a step after `sbt test`, not the test's own
  red or green.
- In each: **`RoundActions` as a pure function of a small facts record** (the state, the role, the counts it
  needs), filled from the database by its caller. The matrix spec then needs no database and runs in seconds; only
  the rendered-page spec needs fixtures.

**Way 2.**

- **2a An sbt source generator** reading the JSON export (sbt has a JSON parser; the TOML would need one on the
  build's classpath). Always fresh. Build logic in `build.sbt`, a generator's error stops every compile, IDE
  support for generated sources varies.
- **2b `flow.py` writes the Scala file, committed,** CI checks it is fresh. No build logic, the generated code is
  read in review. Python emits Scala.
- Generated: each control as a case object with its static columns, and the pages. Hand-written: the condition and
  the address of each control, as exhaustive matches; a Twirl helper that renders a link or a button from a control.
  A source scan (as `SourceScan`'s guards) refuses a round view that links a round page without the helper.
- The model then leaves `docs/plans`: the application's build reads it (`conf/` or a folder of its own).

**Way 3.**

- **3a The model as Scala values, an sbt task exporting JSON** for `flow.py`'s rules and drawings.
- **3b The same, and the rules and drawings ported to Scala** (a spec, a task): no Python in this at all; about
  750 lines to rewrite.
- **3c A Scala script outside sbt** (scala-cli): a new tool for the repository.
- **As a module of its own in each:** the model, the round's phases (§12.6) and the rules need nothing of Play or
  the database. A small sbt module without dependencies, which the application depends on, compiles in a small
  heap and in seconds once sbt is up, and is a first, cycle-free module for the test build cost plan's split.
- **Proposed designs beside the live one:** a variant is a value of the same types in the module that the
  application does not use; a plan's PR adds or changes it, the build's PR makes it the live model. §5's order
  (the model first, then the build) stays.
- **The move is mostly mechanical:** `flow.py` can write the TOML models out as Scala values once; the rules are
  about 300 lines to port, the report and the walker's page keep their templates. Parity is checkable: the same
  39 findings on the pages as built, none on the variants.

### 12.4 Recommendation

Revised on the maintainer's point about the lock (§12.1). The first version of this section chose 1a now and 2b
later, and set way 3 aside for needing sbt while planning. Without that argument:

**Way 3, as a module of its own (3b), written with the `RoundActions` refactor.** `RoundActions` and the round's
phases are new Scala in any case; writing them against a JSON export first and joining them to the model later
would be the same work twice. In Scala the three things asked for today are one: the model's states are the sealed
phases (§12.6), its controls are values the views and controllers use (targets, labels and what is carried by
construction), and the matrix is a total function over them. Nothing is exported, generated or kept fresh between
two languages.

What it costs, apart from the lock: the port (once; the Python script goes when the Scala rules give the same
findings); a plan that changes the model is no longer a documents-only change; a look at a variant is a compile of
the module. If that turns out slower than wanted before the build's memory is dealt with, 1a remains the fallback
that needs no build.

### 12.5 State-machine and matrix libraries

Asked (2026-12-04): are there libraries for a state machine or its matrix, and are they appropriate here?

| Library | What it gives | Here |
|---|---|---|
| Pekko's classic FSM (already on the classpath) | an actor that holds a state and reacts to messages | not appropriate: a round's state is rows and jobs in the database, derived by `RoundStartBlock` and `RoundNextStep`; an actor would be a second holder of it |
| stateless4j (Java) | states, triggers, guards, "the triggers permitted now", a graph export: the matrix's shape | not appropriate: no release after 2.6.0 and no activity for about six years, against dependencies §1.3; it would replace about fifty lines of Scala |
| Scala state-machine libraries | typed transitions | none found that is maintained |
| GraphWalker | test paths generated from a graph model, with coverage criteria | the Java version was archived in October 2026; its successor is a Rust command-line tool taking a JSON model. Possible later for browser journeys, as a downloaded tool (dependencies §4); `flow.py` can generate paths covering every edge itself |
| XState with its editor (JavaScript) | statecharts, a visual editor, test paths | §2: a JavaScript toolchain as the source of a server-rendered Scala application's pages |
| Decision-table and policy engines (DMN, Casbin, OPA) | a role × state → allowed table, evaluated | not checked today. Heavy for 13 actions; a policy engine would stand beside `Secured`, the project's one way of authorizing, which is a change of the security design, not of the round pages |

Why none is needed: a round is not a machine this change has to run. The services and jobs already move it, under
its lock. What is needed is a description to plan with, check and draw (the model), and a pure function from the
round's state, the viewer's role and a few facts to "offered, refused with a reason, or hidden" (`RoundActions`).
That is a table and a match. What is worth taking from those libraries is their vocabulary: a trigger permitted in
a state, behind a guard that has a description. The model has it as a control's states, roles, `if` and, for a
button, `becomes`.

### 12.6 The round's states as types

Asked (2026-12-04): could Scala hold a type-safe model of the state machine that refuses a wrong step at compile
time? Yes, for one kind of wrong step, and it fits the matrix.

- **What the compiler can refuse:** code that does an action without having shown the round is in the state for it.
  The action's entry point takes the state as a type (`def distribute(round: RoundPhase.Ready, …)`), so a controller
  or a job can only call it with a round it has classified, and a `match` over the states that forgets one does not
  compile (with that warning made an error, §12.1).
- **What it can't refuse:** the user's wrong step. A round's state is read from the database on each request and
  can change between two requests, so one runtime classification always comes first, and for a change it happens
  under the round's lock, in the transaction that acts. The types then make sure that nothing skips it. They say
  nothing about pages: of §4's 39 findings, only "offered means available" (A1) is of this kind; names, ways back,
  the filter and duplicate links are not steps of a state machine.
- **Two ways to write it.** (a) A phantom type on the round itself (`Round[Ready]`, with evidence for each
  transition): the full typestate pattern. `Round` is the ScalikeJDBC entity every DAO and service passes around,
  and its state is several columns and its latest job, so this would touch all of them. (b) A sealed family beside
  it, one case per state, each holding its round, made by one function: `RoundPhase.of(round, job, counts)`. The
  pieces exist: `RoundStartBlock` and `RoundNextStep.State` are sealed families made this way, for the states
  before distribution. Recommended: (b), with the model's state names as its cases.
- **With the matrix:** `RoundActions.of(phase, viewer)` is a total match over the phases, and an action's service
  method asks for its phase. The model's states and the family's cases are the same names, tied by §12.4's spec (or
  generated, way 2b). A button's `becomes` in the model is the method's result type.

Sources: [stateless4j](https://github.com/stateless4j/stateless4j);
[GraphWalker](https://github.com/graphwalker), [its releases](https://github.com/GraphWalker/graphwalker-project/releases)
and [its site](https://graphwalker.github.io/); [Pekko classic FSM](https://pekko.apache.org/docs/pekko/1.1/fsm.html);
[scala-fsm](https://github.com/anduintransaction/scala-fsm),
[simple-state-machine](https://index.scala-lang.org/driangle/simple-state-machine).

