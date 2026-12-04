# `RoundActions`' core (design D, step 1): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** draft, 2026-12-04; for the maintainer's review before it is built.

**Goal:** One function that says, for every action of a round, whether it is offered, refused with its reason or
hidden, from the round's phase, the viewer and a few facts; proved against the conditions the application uses
today, with a round of every phase ready for the specs of the steps that follow. No page changes.

**Architecture:** The flow module gets the phases the pilot left out, the other viewers, and `RoundActions`, a pure
total function. Both models say for each button in which phases and to whom it is offered; a spec of the module
holds `RoundActions` to those rows. In the application, three small adapters give a round its phase, a user their
viewer and the facts, and a spec with a real round of every phase holds `RoundActions` to today's guards. Nothing
calls `RoundActions` yet but the specs: step 2 builds the first page on it.

**Tech Stack:** Scala 2.13.17 in what 2.13 and 3 share (the module); Play 3 and ScalikeJDBC (the adapters);
specs2; the specs' MariaDB by Testcontainers.

**Spec:** [the round pages, design D](2026-12-04-round-pages-d.md) §4, §5 and §6 (step 1);
[the flow model plan](2026-12-04-flow-model.md) §11.1, §11.2, §12.6; the
[UI-path plan](2026-11-25-ui-path-testing.md) §3 a ("offered means allowed").

## Global Constraints

- **No template, route or message changes, and no behaviour change:** the adapters and `RoundActions` are read by
  specs only. Where today's page and today's guard disagree, the disagreement is written down (task 8), not fixed.
- **Two PRs.** Part A (tasks 1 to 4) is the module only: branch `feature/round-actions-core`, from
  `feature/flow-module`. Part B (tasks 5 to 8) is the application: branch `feature/round-actions-app`, from part
  A's. Each targets the branch under it until that is merged (workflow practices §6.5).
- **The module stays without dependencies** and in what Scala 2.13 and 3 share; `Scala3WordsSpec` holds.
- **A phase's or a viewer's `id` has only letters, digits and `_`:** the rules join phases by a pattern of word
  characters.
- **An action's id is its button's id in the models** (`round-juror-add-form`, `round-start-stop`, …), the same in
  `RoundActions`, both models and the specs.
- **A refusal's key is the message key the application shows today** for that refusal (`RoundRebalanceHandler`'s,
  `RoundStartBlock`'s, …), written as a string in the module and held equal to the application's constant by a
  spec of part B.
- **Security (CLAUDE.md, "Rules that are never broken"):** a viewer is decided in the round's own contest
  (`Secured.inContest`), never by switching the session's; a juror of an open round sees only their own votes
  (`GalleryService.othersVotesVisible`). The adapters add no permission and remove none. Part B's PR runs
  `testOnly security.*`.
- **Run sbt only through** `python3 scripts/agent-check.py --lock -- env -u COMMONS_USER -u COMMONS_PASSWORD -u
  SCALAWIKI_LOGIN -u SCALAWIKI_PASSWORD sbt -J-Xmx3g -J-Dfile.encoding=UTF-8 'set Test / javaOptions ++=
  Seq("-Xmx768m", "-Dfile.encoding=UTF-8")' '<command>'`. Below, "sbt: `X`" means that line with `X`.
- **Commits:** the message in a file outside the repository, `git commit -F <file> -- <paths>`; no `--amend`, no
  `--no-verify`. No personal data and no local paths in any file.
- **When a model changes,** its report and the specs' expected files are written again (`flow.FlowTool render`,
  then `expected`) and their diff is read: it is the change.

## Review Focus

What the spec implies and no task below would otherwise test, most likely first:

1. **A round in a state nobody listed.** Flags that no phase's rule matches (a `status` of `finalized`, which
   nothing writes yet; `active` and `distributing` both set). Expected: the function that gives a round its phase is
   total and says which rule it fell under, never throws. Test in task 5.
2. **A viewer decided in the wrong contest.** A user who administers another contest, or whose session is in
   another contest, asked about this round. Expected: no viewer (None), as `Secured.administersRound` and
   `User.canViewOrgInfo` decide in the round's contest. Test in task 6.
3. **An admin who is a juror of the open round.** Expected: `AdminJuror`, for whom every action that shows or moves
   other jurors' votes or files is hidden; once the round is stopped they are `Admin` again. Tests in tasks 3 and 6.
4. **An action offered while a job holds the round.** The pages show some buttons that the POST then refuses (a
   juror's pause, "round.juror.busy"). Expected: `RoundActions` says `Refused` with that key, never `Offered`. Test
   in task 3, and the page's side in task 8.
5. **A model's button without a row in `RoundActions`, or the reverse.** Expected: the module's spec fails by name.
   Test in task 4.

---

## The families and the table (decided here; the tasks build them)

**Phases** (13 as planned; 14 as built, with `frozen_for_other`, see "As built: part A"; the table is in the order of
the rules: the first that matches gives the phase):

| Phase (`id`) | When | From today's |
|---|---|---|
| `matching` | being created, a job finds its files and will hold it in review | `RoundStartBlock.Selecting` |
| `distributing` | being created, a job gives it out and opens it when done | `RoundStartBlock.Distributing` |
| `creation_cancelled` | being created, no job running, its creation cancelled | `RoundStartBlock.Cancelled` |
| `unfinished` | in review, a re-apply failed or was cancelled | `ReapplyFailed`, `ReapplyCancelled` |
| `nofiles` | in review, no file matched | `NotDistributed`, no file `in` |
| `ready` | in review, files found | `NotDistributed`, files `in` |
| `creation_failed` | being created, its last job failed | `RoundStartBlock.Failed` |
| `creation_incomplete` | being created, no job running, none failed or cancelled | `RoundStartBlock.Incomplete` |
| `held_open` | given out, held by a job of its own, opens again when the job ends | `RoundJobHold`, `open` |
| `held_stopped` | given out, held by a job of its own, stays stopped | `RoundJobHold`, not `open` |
| `left_frozen` | given out, frozen with no job holding it | `RoundFreezes.leftFrozen` |
| `open` | given out, open to its jurors | `active`, none of the above |
| `stopped` | given out, stopped | none of the above |

`Phase.all` keeps the pilot's order and puts the new ones where a round passes them: matching, nofiles,
unfinished, ready, distributing, creation_failed, creation_cancelled, creation_incomplete, open, stopped,
held_open, held_stopped, left_frozen. (The findings' words join phases in that order: the six keep theirs.)

Groups: `Phase.pilot` (the six of step 0), `Phase.setup` (matching, nofiles, unfinished, ready), `Phase.creating`
(distributing and the three `creation_…`), `Phase.givenOut` (open, stopped), `Phase.held` (the two `held_…` and
left_frozen).

**Viewers** (5 as planned; as built four, and "judges the open round" a fact, see "As built: part A"): `admin` (administers the round's contest and sees the other jurors' votes), `root`, `admin_juror`
(administers it and is a juror of the open round, so sees only their own votes), `organizer`, `juror`. Whether an
admin is one by a real row or a series grant with reach (`Secured.realAdminOf`), which the source change asks for,
is a fact, not a viewer.

**The actions** (16), each with the function that decides it today, its oracle:

| Action (`id`) | Oracle |
|---|---|
| `round-form-save-find` (a new round) | `RoundController.saveRound`, the create branch |
| `round-form-save` | `RoundController.saveRound`, the edit branch; `RoundEditState` |
| `round-form-reapply` | `RoundService.reapplyable` |
| `round-find-again` | `RoundStartBlock.mayFindFilesAgain` |
| `round-jurors-form` (Distribute) | `RoundNextStep.distributeAllowed`; `RoundReviewController.mayDistribute` |
| `round-start-stop` | `RoundStartBlock.of` (Start refused), `RoundService.startOrStop`, the contest retired |
| `round-juror-pause` | `Secured.administersRound`; `RoundRebalanceService.setJurorActive` (refused while a job has the round's key) |
| `round-juror-add-form` | `RoundRebalanceHandler.addOffered`, `roundRefusal` |
| `round-juror-reassign-form` | `RoundRebalanceHandler.isRunning`, `reassignRefusal`; `RoundReassign.reassignableJurors` |
| `round-quorum-form` | `RoundQuorum.offered`; `RoundQuorumController.mayPreview` |
| `round-source-preview-submit` | `RoundSourcePreviewController.sourceEditState` is `Offered` |
| `round-source-apply-submit` | `RoundMembershipHandler.refusal`; `sourceEditState` |
| `coi-disqualify`, `coi-requalify` | `RoundConflictsController.refusal`; `RoundConflicts` |
| `round-cache-start` | `ImageController.startRoundImageCache` |
| `round-release-freeze` | root; `RoundFreezes.leftFrozen` |
| `round-job-abandon` | root; `RoundJobGate.abandonOffered` |

---

## Part A: the module

### Task 1: The phases and the viewers

**Files:**
- Modify: `flow/src/main/scala/flow/Phase.scala`, `flow/src/main/scala/flow/models/AsBuilt.scala`, `DesignD.scala`
- Test: `flow/src/test/scala/flow/PhaseSpec.scala`

**Interfaces:**
- Produces: `Phase` with the thirteen cases of the table above (`Matching`, `NoFiles`, `Unfinished`, `Ready`,
  `Distributing`, `CreationFailed`, `CreationCancelled`, `CreationIncomplete`, `Open`, `Stopped`, `HeldOpen`,
  `HeldStopped`, `LeftFrozen`), their `id`s as written there, and `Phase.all` in the order given under the table; `Phase.pilot`, `Phase.setup`, `Phase.creating`, `Phase.givenOut`, `Phase.held: Set[Phase]`.
  `Viewer.Admin`, `Viewer.Root`, `Viewer.AdminJuror`, `Viewer.Organizer`, `Viewer.Juror`, `Viewer.all` in that
  order, ids `admin`, `root`, `admin_juror`, `organizer`, `juror`.
- In both models every page and every control says its phases (`Phase.pilot` where it meant "any"): none relies
  on the default any more, so that a page widened later does not widen its links. Every model has an entry for each
  viewer (`root` and `admin_juror` where `admin` enters, `juror` at Statistics).

- [ ] **Step 1: Change the failing tests.** `PhaseSpec`: `Phase.all.map(_.id)` is the thirteen in the order given
  under the table;
  the five groups are as written and `pilot ++ creating ++ held` is `all`; every id matches `[a-z0-9_]+`;
  `Viewer.all.map(_.id)` is the five.
- [ ] **Step 2: Run them to see them fail.** sbt: `flow/testOnly flow.PhaseSpec`.
- [ ] **Step 3: Add the cases and groups; make the models say `Phase.pilot`.**
- [ ] **Step 4: Run all the module's specs.** sbt: `flow/test`. Expected: 0 failures, and no expected file or
  report differs (`git status` shows only the sources): the models offer what they offered.
- [ ] **Step 5: Commit.**

### Task 2: A model says which phases it covers

**Files:**
- Modify: `flow/src/main/scala/flow/Model.scala`, `Rules.scala`, `Validation.scala`, both models
- Test: `flow/src/test/scala/flow/RulesSpec.scala`, `ValidationSpec.scala`

**Interfaces:**
- Produces: `FlowModel.walked: Set[Phase] = Phase.pilot`: the phases whose links the model lists. The rules that
  walk links per phase (D1's "while the round is", A1, R1, S1) look at `walked` only. A page's and a button's
  phases are not bounded by it: a page is open in every phase it has a button in.
- `Validation.errors` names a link, a Back or a reload whose phases reach outside `walked`.

- [ ] **Step 1: Write the failing tests.** `RulesSpec`: the small model with a link shown in `Phase.Distributing`
  and `walked = Phase.pilot` gives no R1 or S1 finding for that phase; with `walked = Phase.all.toSet` it gives the
  dead end. `ValidationSpec`: a link whose phases include `Phase.HeldOpen` in a model that walks the pilot's six is
  an error naming the page and the link; a button there is none.
- [ ] **Step 2: Run them to see them fail.**
- [ ] **Step 3: Add `walked` and use it in the four rules and the validation.**
- [ ] **Step 4: Run all the module's specs.** Expected: 0 failures, no expected file differs.
- [ ] **Step 5: Commit.**

### Task 3: `RoundActions`

**Files:**
- Create: `flow/src/main/scala/flow/RoundActions.scala`
- Test: `flow/src/test/scala/flow/RoundActionsSpec.scala`

**Interfaces:**
- Consumes: `Phase`, `Viewer` (task 1).
- Produces:
  ```scala
  sealed trait Availability
  object Availability {
    case object Offered extends Availability
    /** Shown or not, the action would be refused, with this message key. */
    final case class Refused(key: String) extends Availability
    case object Hidden extends Availability
  }

  /** What the round's own state does not say. The defaults are the favourable case. */
  final case class RoundFacts(
      contestRetired: Boolean = false,
      legacy: Boolean = false,          // no round_user rows: a round from before them
      busy: Boolean = false,            // a job has the round's key and does not hold the round yet
      halfApplied: Boolean = false,     // a change of its files or jurors per file failed after saving
      realAdmin: Boolean = true,        // an admin by a real row, or a series grant that reaches the contest
      hasJurors: Boolean = true,
      reviewFirst: Boolean = true,      // its creation was to hold it in review
      reapplyCancelled: Boolean = false,// unfinished by a cancelled re-apply, not a failed one
      reassignable: Boolean = true,     // a juror with unrated files and enough others to take them
      abandonable: Boolean = false      // its failed change is one root may abandon
  )

  object RoundActions {
    /** Every action, by its button's id in the models. */
    val all: Seq[String]
    def of(phase: Phase, viewer: Viewer, facts: RoundFacts = RoundFacts()): Map[String, Availability]
  }
  ```
- `of` is a `match` on the phase for each action, with no default case; its keys are exactly `all`.

- [ ] **Step 1: Write the failing test,** from the oracles' own words (read each oracle of the table above first;
  the example's name cites it). At least these, each asserting `RoundActions.of(...)(id)`:
  - Add a juror: `Offered` to `Admin` in `Open` and `Stopped`; `Refused("job.error.rebalance.frozen")` in the
    three held phases, `Refused("job.error.rebalance.setting.up")` in the setup and creating phases,
    `"job.error.rebalance.retired"` with `contestRetired`, `"job.error.rebalance.legacy"` with `legacy`,
    `"job.error.rebalance.busy"` with `busy`; `Hidden` to `Organizer` and `Juror` in every phase.
  - Reassign: `Offered` to `Admin` in `Open` only; `Refused("job.error.rebalance.reassign.not.running")` in
    `Stopped`; `Hidden` without `reassignable`.
  - Jurors per file and the source change: `Hidden` to `AdminJuror` in every phase (Review Focus 3); `Offered` to
    `Admin` in `Open` and `Stopped`; the source change `Hidden` without `realAdmin`.
  - A juror's pause: `Offered` to `Admin` and `AdminJuror` in `Open` and `Stopped`; `Refused("round.juror.busy")`
    in `HeldOpen` and `HeldStopped` and with `busy` (Review Focus 4).
  - Start and Stop: `Offered` in `Open`, `Stopped`, `HeldOpen`, `HeldStopped`, `LeftFrozen`; `Refused` with
    `RoundStartBlock`'s refused key of each setup and creating phase: `"round.start.refused.selecting"`
    (`Matching`), `"round.still.distributing"` (`Distributing`), `"round.start.refused.not.distributed"` (`NoFiles`,
    `Ready`), `"round.start.refused.reapply.failed"` or, with `reapplyCancelled`, `"….reapply.cancelled"`
    (`Unfinished`), `"round.start.refused.failed"` (`CreationFailed`), and for `CreationCancelled` and
    `CreationIncomplete` `"round.start.refused.cancelled"` and `"….incomplete"`, with `".no.jurors"` added without
    jurors and `reviewFirst`, `".no.jurors.new"` without jurors and not `reviewFirst`
    (`RoundStartBlock.refusedKey`); `"round.start.refused.retired"` with `contestRetired`.
  - Distribute: `Offered` to `Admin` in `Ready` only; `Refused("round.next.matching")` in `Matching`,
    `"round.next.no.files"` in `NoFiles`, `"round.review.reapply.unfinished"` in `Unfinished`.
  - Find the matching files again: `Offered` in `CreationCancelled` and `CreationIncomplete` with `reviewFirst`
    and no jurors; `Hidden` otherwise.
  - Root's two: `Offered` to `Root` only, the release in `LeftFrozen`, the abandon with `abandonable`.
  - For every phase and viewer: the map's keys are `RoundActions.all`; for `Organizer` and `Juror` every value is
    `Hidden`.
- [ ] **Step 2: Run it to see it fail.** sbt: `flow/testOnly flow.RoundActionsSpec`.
- [ ] **Step 3: Write `RoundActions`.** One private function per action, `(Phase, Viewer, RoundFacts) =>
  Availability`, in the order of its oracle's checks (the first refusal wins, as there).
- [ ] **Step 4: Run it to see it pass.**
- [ ] **Step 5: Make a missed phase an error for the module.** In `build.sbt`, the `flow` project gets
  `scalacOptions += "-Wconf:cat=other-match-analysis:error"`. Check it works: remove one `case` from one action's
  `match`, sbt: `flow/compile` fails naming it; restore it.
- [ ] **Step 6: Commit.**

### Task 4: The models' buttons in every phase, held to `RoundActions`

**Files:**
- Modify: both models (each button's phases and viewers, for all thirteen phases and five viewers; root's two
  buttons and "Find the matching files again" move from `unmodelled` into rows)
- Create: `flow/src/test/scala/flow/ActionsMatrixSpec.scala`
- Modify: the two reports and the expected files (written again)

**Interfaces:**
- Consumes: `RoundActions` (task 3), `FlowModel.resolved` (step 0).
- The rule the spec holds, for each model: for every action, the set of (viewer, phase) in which some page of the
  model shows a button of that id equals the set in which `RoundActions.of(phase, viewer)` with the favourable
  facts is not `Hidden`. A model may leave an action out (design D has no separate "Edit source" page, but the same
  buttons); it may not show one `RoundActions` does not know.

- [ ] **Step 1: Write the failing test.** `ActionsMatrixSpec`: for `AsBuilt` and `DesignD`, the rule above, the
  failure naming the action, the viewer and the phase of each difference; every button id of a model is in
  `RoundActions.all` (Review Focus 5); every id of `RoundActions.all` is a button of `AsBuilt`.
- [ ] **Step 2: Run it to see it fail:** the models' buttons still say the pilot's six phases and two viewers.
- [ ] **Step 3: Give each button of both models its phases and viewers** until the spec passes; a page's phases
  and viewers widen to hold its buttons, its links keep theirs (task 1 made them say so). Where the spec and
  a model's row disagree and the oracle sides with the row, `RoundActions` is wrong: fix it with its own example
  first (task 3's spec).
- [ ] **Step 4: Write the reports and the expected files again;** read their diff. Expected: the reports' tables
  show the buttons' new phases; no finding appears or goes (the links did not change), or each that does is
  explained in the commit message.
- [ ] **Step 5: Run all the module's specs; commit; open part A's PR** (draft, "Changelog: none").

## Part B: the application

### Task 5: A round's phase

**Files:**
- Create: `app/controllers/RoundPhases.scala`
- Create: `test/controllers/RoundPhaseFixtures.scala`
- Test: `test/controllers/RoundPhasesSpec.scala`

**Interfaces:**
- Produces:
  ```scala
  object RoundPhases {
    /** From what the Rounds page already reads; the first rule of the plan's table that matches. */
    def of(round: Round, latestJob: Option[Job], hold: Option[RoundJobHold], leftFrozen: Boolean, filesIn: => Int): flow.Phase
    /** `of`, its inputs read now. */
    def read(round: Round)(implicit session: DBSession = AutoSession): flow.Phase
  }
  ```
- `RoundPhaseFixtures`, a trait for specs with the test database: `contest()` (as `RoundSetupStepsSpec.setUp`: 8
  files, two jurors, an organizer, an admin; plus root, and an admin who is a juror), and `roundIn(phase:
  flow.Phase): Round` for each of the thirteen, made as the existing specs make them (`RoundSetupStepsSpec`'s
  `inReview`, `open`, `matching`, `endedJob`; `RoundJobHoldSpec` and `RoundFindFilesAgainSpec` for the held and
  the cancelled ones; a `freeze_count` set by hand for left frozen).

- [ ] **Step 1: Write the failing test.** `RoundPhasesSpec` (with `BeforeEach(SharedTestDb.truncateAll())`): for
  each of the thirteen phases, `RoundPhases.read(roundIn(phase)) must_== phase`; `of` on a round with `status =
  Some("finalized")` and on one with `active` and `distributing` both set returns a phase without throwing (Review
  Focus 1: stopped, and by its job's rule); `of` agrees with `RoundNextStep.of` on the four setup phases (`Matching`,
  `NoFiles`, `Unfinished`, `Ready` to its four states) for the same inputs.
- [ ] **Step 2: Run it to see it fail.** sbt: `testOnly controllers.RoundPhasesSpec`.
- [ ] **Step 3: Write the fixtures and `RoundPhases`,** on `RoundStartBlock.of`, `RoundJobHold.of` and
  `RoundFreezes.leftFrozen`: it adds no rule of its own.
- [ ] **Step 4: Run it to see it pass. Commit.**

### Task 6: A user's viewer, and the facts

**Files:**
- Create: `app/controllers/RoundViewers.scala`, `app/controllers/RoundActionFacts.scala`
- Test: `test/controllers/RoundViewersSpec.scala`

**Interfaces:**
- Produces:
  ```scala
  object RoundViewers {
    /** Who `sessionUser` is to the round, decided in the round's own contest; None: nobody. */
    def of(sessionUser: User, round: Round): Option[flow.Viewer]
  }
  object RoundActionFacts {
    def read(sessionUser: User, round: Round)(implicit session: DBSession = AutoSession): flow.RoundFacts
  }
  ```
- `RoundViewers.of`: root is `Root`; `Secured.administersRound` and `GalleryService.othersVotesVisible` give
  `Admin`, without the second `AdminJuror`; `User.canViewOrgInfo(round)` gives `Organizer`; a juror of the round
  `Juror`; else None. Each read through `Secured.inContest(sessionUser, round.contestId)`.

- [ ] **Step 1: Write the failing test.** With the fixtures: each of the five accounts gets its viewer for an open
  round; the admin who is a juror is `AdminJuror` while it is open and `Admin` once it is stopped (Review Focus
  3); an admin of another contest, an organizer of another contest, a member whose membership is inactive, and a
  user whose session is in another contest get None or their viewer in this round's contest, never the other's
  (Review Focus 2); `RoundActionFacts.read` gives `contestRetired`, `legacy`, `busy` and `halfApplied` for a round
  made so, and the favourable defaults for a plain open round.
- [ ] **Step 2: Run it to see it fail.**
- [ ] **Step 3: Write the two adapters.**
- [ ] **Step 4: Run it to see it pass; sbt: `testOnly security.*`. Commit.**

### Task 7: `RoundActions` against today's guards

**Files:**
- Test: `test/controllers/RoundActionsParitySpec.scala`

**Interfaces:**
- Consumes: the fixtures (task 5), the adapters (tasks 5, 6), `flow.RoundActions`, and each oracle of the plan's
  table.

- [ ] **Step 1: Write the test.** For every phase's fixture round and every viewer's account, with `a =
  RoundActions.of(RoundPhases.read(round), viewer, RoundActionFacts.read(user, round))`:
  - `a("round-juror-add-form") == Offered` exactly when `RoundRebalanceHandler.addOffered(round)` and the viewer
    administers; when refused, its key is `RoundRebalanceHandler.roundRefusal`'s;
  - `a("round-juror-reassign-form")` against `isRunning` and `RoundReassign.reassignableJurors(round).nonEmpty`;
  - `a("round-quorum-form")` against `RoundQuorum.offered(round) && RoundQuorumController.mayPreview(user, round)`;
  - `a("round-source-preview-submit")` against `RoundSourcePreviewController.sourceEditOffered(user, round)`;
  - `a("round-jurors-form")` against `RoundNextStep.of(...).exists(_.distributeAllowed)` and its state's reason key;
  - `a("round-find-again")` against `RoundStartBlock.mayFindFilesAgain(round)`;
  - `a("round-start-stop")`: `Refused` exactly when `RoundStartBlock.of(round)` is defined, with its refused key;
  - `a("round-juror-pause")`: `Refused("round.juror.busy")` exactly when `RoundRebalanceService.setJurorActive`
    would return false (a job has the round's key), read without changing anything;
  - the refusal keys the module writes as strings equal the application's constants (`RoundRebalanceHandler.FrozenKey`
    and the others task 3 used).
- [ ] **Step 2: Run it.** sbt: `testOnly controllers.RoundActionsParitySpec`. A failure is one of three, decided by
  reading the oracle: `RoundActions` is wrong (fix it with its own example in the module's spec first, in a commit
  on part A's branch, merged in); the fixture is not in the phase it claims (fix the fixture); or today's guards
  disagree with each other (write it into task 8's list and make the example say so).
- [ ] **Step 3: Commit when it passes.**

### Task 8: What the pages show against what is allowed; the docs

**Files:**
- Test: `test/controllers/RoundActionsPagesSpec.scala`
- Modify: `docs/plans/2026-12-04-round-pages-d.md` (§5, §6: step 1 built; its two PRs), this plan ("As built"),
  `docs/plans/2026-11-02-roadmap.md`, `docs/testing/practices.md` (§4.6: the matrix spec, the parity spec, the
  fixtures and how a later page's spec uses them)

- [ ] **Step 1: Write the spec.** For the pages that show an action's button today (Rounds, Statistics, the round
  form, the jurors form, Disqualified files, the source preview), for every phase's fixture round and the admin,
  organizer and juror accounts: GET the page; the button's element (its id or form action, as the model's row
  names it) is present exactly when `RoundActions` says `Offered` or `Refused`. A refusal the page shows a live
  button for is not a failure here: it is listed.
- [ ] **Step 2: Run it; write the list.** Every case where a page shows a button that would be refused, or hides
  one that is allowed, goes into this plan's "As built" as a table (action, phase, viewer, page, what the POST
  says), for the maintainer. The step that rebuilds the page fixes it. The example for each asserts today's
  behaviour, with a comment naming the list.
- [ ] **Step 3: The docs.** sbt: `testOnly controllers.RoundActions*` and `testOnly security.*`; `python3
  scripts/docs-links.py`.
- [ ] **Step 4: Commit; open part B's PR** (draft; "Changelog: none"; "Security:" naming the viewer adapter and
  that no permission changes, with the specs run).

---

## As built: part A

What was decided while building, where it differs from the tasks above, and what the one review of part A's branch
found. The tables under "The families and the table" are the plan's; this section is what was built.

- **Fourteen phases.** `frozen_for_other` was added: a round given out and frozen while a job of another round reads
  it (a next round being created from it). It is neither held by a job of its own nor left frozen; adding a juror,
  a reassign and a change of the jurors per file are refused there, the apply of a change of its files waits for
  the other round's job, a start or stop is saved for the freeze's end. Found while writing part B's phase adapter.
  `Phase.held` has it.
- **Four viewers, and a fact.** The viewers are `admin`, `root`, `organizer` and `juror`; there is no `admin_juror`.
  That someone judges the round while it is open, and so sees only their own votes in it, is a fact
  (`RoundFacts.ownVotesOnly`): the application's rule (`GalleryService.othersVotesVisible`) holds for an admin,
  root and an organizer alike, and only while the round is open, which a fifth viewer could not say (the review's
  I4). For such a person the jurors per file and the change of the files are refused with the reason the pages
  show them in the link's place (`round.own.votes.changes`); a juror's pause, add and reassign, and root's two,
  stay theirs.
- **A page's phases and viewers; a link's.** A page says every phase it is open in and everyone who opens it; a
  page that says nothing is open in the pilot's six phases. The models' link rows were not rewritten to name their
  phases (task 1's "every control says its phases"). Instead a model says which phases and which viewers its links
  are listed for (`FlowModel.walked`, the pilot's six; `walkedBy`, an admin and an organizer): a link, a Back or
  a reload without phases or viewers of its own takes its page's within those, a button all of its page's. A link
  that names a phase or a viewer outside them is a model's error. R1 and S1 walk only those phases and viewers.
  The reports say so in one line under their counts.
- **Offered, refused, hidden.** `Offered`: shown, and it would be done. `Refused(key)`: the action's own page, or
  the page that would link it, says why it can't be done now. `Hidden`: no page has anything to say (not this
  viewer's; a round not given out has no jurors to change). Where a page and its POST check in different orders,
  `RoundActions` follows the page.
- **A button's row is the page as built; two rules hold it to `RoundActions`.** A model lists a button for the
  viewers and phases its page shows it in. O1: a button is shown only where its action would be done. O2: an
  action has its button wherever it would be done. Both are rules of the module like the other twelve, with
  findings in the reports. Design D keeps both (no finding: `ActionsMatrixSpec`). Today's pages have ten O1
  findings, all of them a button the page shows and the POST refuses (the review's I7; task 4 had first made the
  rows equal to where the action is offered, which hid exactly these):

  | Button | Page | Shown where it would be refused | The POST says |
  |---|---|---|---|
  | Disqualify, Requalify | Disqualified files | being set up or created | `coi.action.setup` |
  | Disqualify, Requalify | Disqualified files | held by a job of its own | `coi.remove.distributing` |
  | Disqualify, Requalify | Disqualified files | frozen for another round, or left frozen | `coi.disqualify.frozen` |
  | Disqualify, Requalify | Disqualified files | open | `coi.action.open` |
  | Pause/Resume | Statistics; the round form's Jurors panel | held by a job of its own | `round.juror.busy` |

  The conflicts page says the reason above its forms and leaves them live. Only these two templates were read for
  it in part A; part B's task 8 opened the pages with a round of every phase and found two more (below).
- **Sixteen actions.** A new round's "Save and find matching files" acts on no round and has no phase
  (`RoundActions.withoutRound`). A model's other buttons of an action (its Stop on Disqualified files, "Preview
  again", design D's Save on "Jurors and voting") are held by O1 only (`RoundActions.buttons`).
- **The facts** are `RoundFacts`: beside the plan's, `halfApplied` is the refusal's message key (it differs by the
  job that failed), `hasVotes` and `failedListCreation` are there for the re-apply (a round of a file list whose
  creation's fill failed can have its list applied again, and its form is then the re-apply's), and
  `ownVotesOnly` (above).
- **Two buttons the pilot left out** are rows of the Rounds page now, in both models: "Find the matching files
  again" and root's "Abandon the change". Design D has them where today's pages do, until the step that rebuilds
  the Rounds row decides (D's plan §9: root's buttons go to the tab of what they fix).
- **The counts.** Both models have two more controls (123 and 50) and 15 actions. A round menu's button is
  counted among the buttons, no longer among the links (the pilot's count, kept in step 0 for parity): design D
  has 20 links and 21 buttons. Today's pages have 49 findings: the pilot's 39 and the ten above.

**The review of part A** (one fresh reviewer, the whole branch, read against the application's code) found no
critical issue and seven important ones, all fixed in one pass, each with its example first:

- Adding a juror, a reassign and a change of the jurors per file checked "frozen" before "a job on the round's
  key", and the last used the add's words: the application checks the job first, each with its own message
  (`job.error.rebalance.busy`, `round.quorum.refused.busy`), then a change half applied, then the rest. A round
  held by a job of its own is "busy", never "frozen" (I1).
- Adding a juror and a reassign ignored a change half applied; the reassign also a job on the key (I2).
- Adding a juror to a round held in review is not refused as "being set up": the application takes the juror's
  row there, and no page offers it. It is hidden (I3).
- The admin who judges the round (I4): the fact above.
- The apply of a change of the files shared the preview's rule and message: it has its own
  (`round.membership.refused.busy`, and `round.membership.refused.linked.running` while a round linked to it has a
  job) (I5).
- `RoundActions`' own description claimed the application's specs hold it to the application; they are part B's.
  It says so now (I6).
- A button's row meant "would be done" where today's page shows it more widely (I7): the two rules above.

Smaller points of the review, not acted on: a start or stop of a round left frozen is "offered" though it only
saves the state the round takes at its release; root's Abandon is listed for a round held by a job, which is rare;
"hidden" against "refused" in the phases of a round being set up follows each action's own page and is not one
rule for all.

**After part B's review:** the phases `matching` and `distributing` each cover a round held in review (set up in
steps: a re-apply, the review's Distribute) and a creation that opens by itself (its first fill, a one-pass
distribution). The round form is the setup's form for the first and shows no local image cache; `RoundFacts.inReview`
says which (the favourable default: in review, as a round set up in steps is).

**Known gaps:** an abandonable change in a held round is a reading of the application's code.

## As built: part B

- **A round's phase** (`controllers.RoundPhases`): `RoundStartBlock.of` for a round being created, then the job of
  its own that holds it (`RoundJobHold`), then left frozen (`RoundFreezes.leftFrozen`), then frozen otherwise (for
  another round's job), then open or stopped. A round of a status nothing writes yet, or both open and being
  created, has a phase too (stopped; its creation's rule).
- **A user's viewer** (`controllers.RoundViewers`): root; one who administers the round
  (`Secured.administersRound`); one who sees its organizer info (`User.canViewOrgInfo`); an active jury member of
  its contest who judges it; else nobody. Each read as the user in the round's own contest (`Secured.inContest`).
  Nobody: an admin, an organizer or a juror of another contest; a member whose membership is inactive; a juror of
  the contest who does not judge the round; the members of a retired contest. The same answer whatever contest
  the session is in (`RoundViewersSpec`).
- **The facts** (`controllers.RoundActionFacts`): each from the function the pages use. Two notes: a round from
  before its jurors' rows still "has jurors" (those with votes in it), as the round form counts them; "has votes"
  is a row of `vote` or `vote_aside`, which a round given out always has. A guard spec lists every reader of
  `Secured.realAdminOf`; the adapter is listed there as one more, with its reason.
- **The fixtures** (`RoundPhaseFixtures`): `phaseContest()` and `roundIn(contest, phase)` for the fourteen
  phases. A held round is as a job's first step leaves it: frozen, and listed in the job's state (without that the
  application sees it as left frozen too).
- **Parity** (`RoundActionsParitySpec`): for a round of every phase and five accounts (root, an admin, an admin
  who judges the round, an organizer, a juror), thirteen examples compare `RoundActions` with the application: the
  add and reassign pages' previews, the jurors per file's offer and preview, the source edit's state and a job on
  the key, `RoundNextStep`, `RoundStartBlock`, `mayFindFilesAgain`, the jurors' table and `setJurorActive`, the
  conflicts' gate under the round's lock, the round form's `reapplyable` and `settingUp`, `leftFrozen`, and the
  refusals' keys against the application's constants. After part A's review fixes it found nothing more in
  `RoundActions`; its failures were two faults of the fixtures.
- **Today's model against the pages** (`RoundActionsPagesSpec`, in place of task 8's hand-written list): the
  pages are opened for a round of every phase as root, an admin, an organizer and a juror, and a page shows a
  button's form exactly where the model's row lists it. So the list of "the page shows a button that would be
  refused" is the model's O1 findings, in its report and its expected file, and stays right as pages change. It
  corrected two rows, which added two findings and one of R1:

  | Button | Page | Shown where it would not be done | What happens |
  |---|---|---|---|
  | Preview the change | Edit source and filters | held by a job of its own | the POST says `round.source.preview.busy` |
  | Add | Add juror | held in review, no job | it adds the juror to the review's jurors; no page links it there (R1) |

  With part A's ten, today's pages have 52 findings: the pilot's 39, twelve O1 and this R1.
- **Not opened by the spec,** their rows read from the templates: the conflicts page's Disqualify and Requalify
  (they need files with a conflict of interest); a preview's "Preview again" and "Apply the change" (they need a
  preview); the round form's Pause/Resume (its Jurors panel is the statistics' table, loaded by script); root's
  "Abandon the change" (a failed job's row).
- **Still a reading, held by no spec:** the facts no fixture has (a list round whose creation's fill failed; a
  retired contest's refusals; a round with no jurors' rows) are examples of the module's spec only, and of
  `RoundViewersSpec` for the reading of the fact; `matching` as a creation's first fill (part A's known gap).
- **The review of part B** (one fresh reviewer, read against the application) found no critical issue and five
  important ones, all in the tests, fixed in one pass: a series admin's case for the viewer (they are an admin
  here only for the user as an action that opts in to derived roles sees them, which the adapters' descriptions
  now say); a juror of the round whose membership stopped being a juror's, and a paused one; the pause compared
  with the application's `setJurorActive`, not restated; both big specs fail when they compare nothing; the round
  "being given out" made as the review's Distribute leaves it (in review, with its jurors), which showed the
  image cache's rule wrong for it (part A, "After part B's review"). Smaller points not acted on: the facts
  adapter's cost for a list of rounds (a batch form before the Rounds row); its `session` reaches only some of its
  reads; the phase adapter gives the start block the round's latest job of any kind, as `RoundStartBlock.of(round)`
  does, where the Rounds page gives it the latest distribution job (they differ only for a round being created
  with a newer job of another kind on its key, refused today); no spec checks that every key `RoundActions` can
  refuse with is a message; the add page's finding says "nothing to do" where the POST does add the juror; some
  comparisons of the parity spec restate a private rule of the application (the conflicts' outcome to its message,
  the form's "setting up", the apply's linked round).
- **Not done here:** the phase list was to be checked against the maintainer's local copy of production before
  this merges (which states rounds really are in); that is the maintainer's to run.

## What this plan leaves to later steps

- The pages reading `RoundActions`: step 2 ("Jurors and voting") is the first.
- Both models' links in the phases beyond the pilot's six (`walked`): each page's step, when it is rebuilt.
- The round's tabs as a function (who may open which tab when): step 3, with the tabs.
- An action's service method asking for its phase as a type (flow model plan §12.6): with the page that calls it.
