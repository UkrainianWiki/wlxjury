# Disqualify and Requalify on an open round (pause, apply as a job, reopen): implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Status:** decided (the maintainer, 2026-12-06: selection by person, question 9, and "other recommendations
too", on all eighteen questions below). The tasks are written for the recommendations. Part 1 is merged (#349),
part 2 too (#351); part 3 is built on `feature/coi-open-round` ("As built: part 3").

**Goal:** An admin disqualifies a round's conflicts of interest, and requalifies disqualified files, on an open
round as on a stopped one: the tool pauses the round, applies the change as a background job in steps of one
short transaction each, any number of files, and reopens the round as it was. The round form's "Leave out
conflicts of interest", the Disqualify button and the Requalify button on the Disqualified tab of Matching files
follow one rule.

**Architecture:** A new job kind, `round_conflicts`, under the round's dedupe key and among the kinds that hold a
round (`RoundRebalanceHandler.PausingKinds`), does what `RoundConflicts.disqualifyLocked` and
`RoundConflicts.requalify` do today, a window of files per step, with the round frozen by the job
(`Round.freeze`, `Round.release`) as a juror's add, a reassign, a change of the jurors per file and a source edit's
apply already do. The three entry points stop writing files themselves: under the round's lock they check the
refusals, fix the files the admin asked for, and queue the job. `flow.RoundActions` offers both actions in an open
round once the job takes them.

**Tech Stack:** Play 3 and Twirl, ScalikeJDBC, the job framework (`services.jobs`), the `flow` module; specs2 with
the test database, the browser tests (Playwright). No new library. No migration (question 2 explains why none is
needed).

**Spec:** the maintainer's decisions of 2026-12-06 (below, "Decided"); [the two-step plan](2026-11-02-round-images-two-step.md)
§7, §14 and §15 (P1b, the events, the residual cases); [the source edit's apply](2026-11-30-round-membership-apply.md)
(§1, §3, §4, §7: the job this one is modelled on); [the round-editing workflow review](2026-11-30-round-editing-workflow-review.md),
decisions Q1, Q2 and Q4; [the airtight pause](2026-12-01-airtight-round-pause.md); [Matching files](2026-12-05-matching-files.md)
question 3 and "As built: part 2".

## Today

What the code does at this branch's base (`7db1adfe`). Each statement names the file and the function it was read
in.

### The three entry points

- **The Disqualified tab's Disqualify** (`app/controllers/RoundConflictsController.scala`, `disqualify`) posts the
  ticked page ids (`pageId[]`) and calls `RoundConflicts.disqualify(…, only = Some(ids))`. The tab ticks every
  conflict by default (`app/views/round/files/disqualified.scala.html`, the `checked` checkboxes of `#coi-matches`).
- **The tab's Requalify** (`RoundConflictsController.requalify`) posts the ticked ids and a reason code
  (`RoundConflicts.RequalifyReason.All`: `mistaken_match`, `conflict_ended`) and calls `RoundConflicts.requalify`.
- **The round form's "Leave out conflicts of interest"** saved ticked on an existing round
  (`app/controllers/RoundController.scala`, `saveEdit` → `leaveOutConflictsIn` → `RoundConflicts.disqualifyIn(…,
  excludeCoi = true)`), in the save's own transaction with its other settings and their change log entry
  (`RoundChanges.logged(…, Path.Edit)`). Ticked on a round that leaves them out already, the save does nothing, so a
  file requalified on the tab stays (`leaveOutConflictsIn`'s comment: "review finding 2"). A round held in review has
  a fourth path: "Re-apply filters" disqualifies with `RoundConflicts.disqualifyLocked` under the re-apply's lock,
  before its fill (`RoundController.reapplyFilters`); such a round has no votes.

### The gate

`RoundConflicts.gate` locks the round for update and refuses, in this order: being created or a job on the round's
dedupe key (`Outcome.Distributing`); a change of the round's files or jurors per file half applied
(`Outcome.HalfApplied`, from `RoundJobGate.halfApplied`); frozen (`Outcome.Frozen`, `freeze_count > 0`); open
(`Outcome.Open`, `Round.openCond`). `RoundConflictsController.refusal` gives the words: `coi.action.setup`,
`coi.action.busy`, the half-applied key, `coi.disqualify.frozen`, `coi.action.open`.

On an open or frozen round the round form's path still sets the flag (`RoundConflicts.disqualifyIn`: `setFlag()`
for `Open | Frozen`) and the save says so (`RoundController.leaveOutConflictsDone`: `coi.disqualify.open` with the
round's conflicts counted, or `coi.disqualify.frozen`; the Rounds page then links the tab by the flash `coiRound`).
The browser asks before a save only where it would disqualify: `CoiCounts.toConfirm` is 0 for a round open, being
created or frozen (`CoiCounts.open`), and `public/javascripts/round-form.js` reads it.

`flow.RoundActions.conflicts` (`flow/src/main/scala/flow/RoundActions.scala`) mirrors the gate: `Offered` only in
`Stopped`, `Refused("coi.action.open")` in `Open`, `coi.action.busy` in `HeldOpen` and `HeldStopped`,
`coi.disqualify.frozen` in `FrozenForOther` and `LeftFrozen`, `coi.action.setup` before the round is given out.
`test/controllers/RoundActionsParitySpec.scala` holds it to the gate by calling `RoundConflicts.requalify` with no
files; the tab shows the forms only where the rule says `Offered` (`RoundReviewController.conflictActions`,
`DisqualifiedTab.offered`).

### What a disqualify and a requalify write

- **Disqualify** (`RoundConflicts.disqualifyLocked`): the conflicts read now (`CoiMembers.roundFiles` with
  `CoiMembers.forContest`: every `in` or `deleted` row whose author is a member's wiki account), filtered by `only`;
  their statuses before (`RoundImageJdbc.statuses`); their votes and open tasks moved to `vote_aside` with their ids
  (`ImageJdbc.moveVotesAsideInRound` → `moveVotesAside`, which locks the `vote` rows `FOR UPDATE`, moves
  `criteria_rate` with them and syncs the rows); the rows marked `dq` with code `coi` and the member as detail
  (`RoundImageJdbc.disqualify`, which skips a row already `dq` and records a `disqualify` event only for the rows it
  marks, `RoundImageEventJdbc.record`). After the commit: the counts invalidated and one INFO line on the `coi`
  logger (`RoundConflicts.logDisqualified`).
- **Requalify** (`RoundConflicts.requalify`): of the ids asked, those `dq` now; the files locked
  (`ImageJdbc.lockFiles`); the votes moved back (`ImageJdbc.moveVotesBackInRound`), except for a file whose latest
  event's prior status was `deleted` and whose image is still deleted (`keepAside`); the rows lifted with a
  `requalify` event (`RoundImageJdbc.requalifyRows`). A file whose prior status was `in` comes back `in` with its
  votes even if deleted on Commons meanwhile, because "a round that is not open keeps a deleted file's votes until it
  opens" (the method's comment; `services.imports.DeletedFiles`).
- Both are idempotent per file: a file already `dq` (or no longer `dq`) is skipped and gets no event.
- **No round change log entry.** Neither action writes `contest_change`; the history is `round_image_event` and the
  log line. Only the round form's save logs the flag (`Path.Edit`, field `excludeCoi`).

### The two limits found

1. **The tab refuses more than 2,000 ticked files** (`RoundConflictsController.MaxFiles`, its form's `verifying`;
   `coi.too.many.selected`, "select at most 2,000 and repeat for the rest"). The table has no paging and no
   select-all: it lists every conflict and every disqualified file (`RoundConflicts.review`). The request body keeps
   Play's 100 KB (secure-coding §18), which would cap ticked ids at about 4,000 anyway.
2. **The round form's path disqualifies all conflicts in one transaction**, every vote moved aside. Nothing bounds
   it: `RoundImageJdbc.disqualify` reads and updates all the ids in one `IN` list, as does `moveVotesAside`
   (neither is cut by `RoundImageJdbc.Chunk`). The fixture of the performance tests has one author with 2,706 files
   (`data/wlm-UA-images-2025.csv`, its `author` column counted).

### A job that holds a round

- **Holding.** A job of a kind in `RoundRebalanceHandler.PausingKinds` (today `round_rebalance` and
  `round_membership`), with the round's dedupe key (`RoundDistributionHandler.dedupeKey`), freezes the round in its
  first step (`Round.freeze`: `active = 0`, `freeze_count + 1`, the active flag saved in `active_before_freeze`) and
  lists it in its state's `frozen`. `Round.heldCond` is "frozen, not being created, and such a job holds its key";
  `Round.pausedCond` adds `active_before_freeze = 1`. The phases `HeldOpen` and `HeldStopped`
  (`controllers.RoundPhases`) and the header's and Rounds page's "Paused while …" / "Stopped – …"
  (`services.distribution.RoundJobHold`, its `whatKey` per kind) read them.
- **Start or Stop meanwhile** (`Round.setActiveOutcome`): saved in `active_before_freeze` for the job's end
  (`StartStop.SavedForJob`, change log path `start_during_job` or `stop_during_job`); a Start of a held round that
  was to stay stopped also moves aside the votes of its files deleted on Commons (`Round.startOrStop` →
  `ImageJdbc.archiveDeletedVotesInRound`, because `isOpen` counts a frozen round with `active_before_freeze = 1` as
  open).
- **Ending.** `Round.release` restores the saved flag on success, on failure (`onFailed`) and on Cancel
  (`onCancelled`); a Retry freezes again (`RoundRebalanceHandler.onRetry`, `RoundMembershipHandler.onRetry`). A job
  given up after its attempts whose cleanup failed leaves the round frozen, flagged as left frozen; root releases it
  (`RoundFreezes.release`).
- **Half applied** (`RoundJobGate`): only the source edit and the quorum change, which save a setting at their
  commit; once one fails after it, other changes of the round's files or tasks are refused until its Retry or
  root's Abandon (decision Q2 of 2026-11-30). An add and a reassign are never half applied.
- **What a juror meets while the round is held open.** The gallery and the large view show the paused page
  (`GalleryController`, `LargeViewController`: `views.html.roundPaused`, `round.paused.text` "Files of round {0} are
  being updated"); a vote is answered `409 round_paused` (`GalleryController.selectWS`, `Round.voteGate`;
  `vote-errors.js`: `vote.error.paused`). A vote in flight when the job freezes the round holds the round in share
  mode, so the freeze waits for it (the airtight pause, `Round.voteGate`); one after it sees the round paused. After
  the job, a vote on a file that left the juror's list finds no vote row and is answered `404 not_found`
  (`vote.error.not.found`, "This file is no longer assigned to you. Reload the page."); the large view of a file no
  longer in the juror's list redirects to the list's first page (`LargeViewController.showRound`).
- **Retry of a step after a crash.** A step's writes and the job's new state commit together
  (`JobScheduler.runStep`, `StepResult`); a crash rolls both back and the step runs again from the state that
  committed.

### What the code has that the decision did not name

1. **The decided list of refusals leaves out "half applied",** which the code refuses today
   (`Outcome.HalfApplied`, decision Q2) and the guide says so (`docs/user/round-files-running.md`, "While a saved
   change waits for its Retry"). Question 4.
2. **The source edit's plan already gave disqualify and requalify to `round_membership`** as its "PR B"
   (`RoundMembershipHandler.Action`'s comment: "`disqualify` and `requalify` come with PR B";
   [membership plan](2026-11-30-round-membership-apply.md) §1). PR B was never built. Question 1.
3. **Requalify takes any disqualified file, whatever its code**: `RoundConflicts.requalify` selects `status = dq`
   only, and the tab gives every disqualified row a checkbox. So a file a source edit removed (`source`) can be
   requalified here with "A mistaken match", which the membership plan's decision 3 says PR B would refuse when the
   file fails the round's rules. This plan keeps that as it is (question 18).
4. **Requalify's rule for a file deleted on Commons assumes the round is not open** (above). On an open round it
   would put a deleted file's votes back into an open round, and `Round.release` moves no votes aside. Question 7.
5. **A job cannot count its own rows** as the source edit's "verify" does (`dq_code = source AND dq_detail = 'job
   <id>'`): a conflict's `dq_detail` is the member (`CoiMembers.Member.describe`) and `round_image_event` has no job
   column. Question 2 proposes a check that needs no column.
6. **The log line lists every file** (`RoundConflicts.logDisqualified`, `requalify`): unbounded with thousands.
   Question 11.
7. **A new kind among the pausing kinds costs a statement on every round page**: `RoundPhases.reading` and
   `RoundStartBlock.latestByKind` read the latest job of each such kind with one `JobJdbc.latestBySubjects` each.
   Question 1.
8. **An admin who judges the open round** (`RoundFacts.ownVotesOnly`) is refused a source change
   (`RoundActions.sourceChange`: `round.own.votes.changes`) and may not manage its job
   (`RoundMembershipHandler.mayManage`); the conflicts rule never asked, since an open round was refused. Question 4.
9. **A source edit that turns "Leave out conflicts of interest" on writes the flag and keeps the conflicts in the
   round** (`RoundMembershipHandler.commit`: `Round.writeExcludeCoi`; `RoundSourcePreviewHandler.classifyWindow` sorts
   them as `coi`, never failing). A fourth path that sets the flag without disqualifying. Question 18.

## Decided (the maintainer, 2026-12-06)

The decision of 2026-11-03 ("no one-step stop and disqualify", two-step plan §14) was made before the tool could
pause a round for a change. Now:

1. **Disqualify and Requalify work on an open round:** the tool pauses the round, applies the change, and reopens it
   as it was. The three entry points follow one rule: the round form's "Leave out conflicts of interest" ticked and
   saved; the Disqualify button and the Requalify button on the Disqualified tab of Matching files.
2. **As a job, not one transaction.** The work is not bounded (one uploader who is a juror or organizer can have
   thousands of files). The 2,000 limit of the tab and the round form's single transaction both go: a job that
   holds the round and works in steps of one short transaction each, any number of files, with its progress and
   state shown and the round's change log recording it.
3. **The conflicts table gets paging or a count-and-select-all control.**
4. **Cases that still refuse:** a round frozen because another round's job is reading its votes; a round already
   held by another job of its own; a round being set up.

## Questions for the maintainer

**Decided, 2026-12-06:** the maintainer took the recommendation of each of the eighteen (question 9, selection
by person, by name).

Each has a recommendation, and the tasks below assume it.

1. **One job kind, or a mode of the source edit's.** (a) A new kind `round_conflicts`
   (`services.distribution.RoundConflictsHandler`), added to `PausingKinds`, with the round's dedupe key. Cost: one
   statement more per round page (finding 7), a concurrency line in `conf/application.conf`, a registration in
   `modules.JobSchedulerProvider`, its keys. Every reader of the pausing kinds takes it with no change
   (`Round.heldCond`, `RoundFreezes.FreezingKinds`, `requireNoPreviousRebalance`, `AccountRetirement.RoundJobKinds`,
   `RoundFormWait`, the Rounds page's jobs column). (b) `round_membership` with `params.action = disqualify |
   requalify`, as PR B planned: no extra statement, but the 800-line handler's `prepare` (the preview's context),
   `step`, `halfApplied`, `cancellable`, `abandonOffered`, `outOfDate`, `title`, `details` and
   `RoundJobHold.whatKey` each split by action, and a later reader that forgets the action reads a disqualify as a
   source edit. **Recommended: (a).** The extra statement is measured in task 3 (the statement counts of
   `RoundFilesDisqualifiedSpec`, `RoundHeaderSpec`); reading the pausing kinds' latest jobs in one statement is a
   separate change, not this plan's. The dedupe key is the round's, so the job never runs beside a fill, a
   distribution, an add, a reassign, a quorum change or a source edit, and a second admin's press finds the first
   job (`JobScheduler.enqueue`'s `Left`).
2. **The steps, their size, their locks, and what a crash leaves.** Recommended:
   - **"pause"**: `job` → `round` (`RoundRebalanceHandler.lockRun`); the refusals of question 4 again; the freeze
     (`Round.freeze`, recorded in `state.frozen`; once: a Retry freezes again); the invariants' baseline
     (`RoundRebalanceHandler.baseline`); the change log's start entry (question 12), once.
   - **"apply"**: the next window of the job's files (question 8) after `state.cursor`, at most
     `jobs.roundConflicts.chunkFiles` (default 500: at the fixture's 20 jurors, at most 10,000 vote rows, under the
     distribution's 15,000 of db §5.5), each checked again and written by today's sequence. Disqualify: `job` →
     `round` → `vote` → `vote_aside` → `criteria_rate` → `round_image` → `round_image_event`. Requalify: `job` →
     `round` → `images` (page order) → `vote` → `vote_aside` → `criteria_rate` → `round_image` →
     `round_image_event`. Both are §7.1's order with the job first, as the source edit's "remove" window.
   - **"verify"**: under the round's lock, the job's files read again in chunks of 2,000
     (`RoundImageJdbc.statuses`): for a disqualify, those `dq` now equal those found `dq` already plus those the job
     disqualified; for a requalify, those not `dq` now equal those found not `dq` already plus those it requalified.
     Then the invariants against the baseline (`RoundRebalanceHandler.invariantsFailure`); then `Round.release`, the
     end entry, Done. Exact, because nothing else writes the round's rows while the job holds its key and its freeze
     (a juror's vote cannot pass the gate, a requalify or a source edit cannot be queued). No column is needed, so no
     migration.
   - **A crash** rolls back the window with its cursor; the window runs again. A file the rolled-back run had
     written is not written, and no event is lost or doubled: the writes and the cursor commit together, and the
     writers skip a file already in the target state.
3. **Failure, Cancel and Retry; is it ever half applied.** Each window leaves the round consistent: a file is wholly
   disqualified (votes aside, row `dq`, event) or untouched, and the tab lists the rest as conflicts. Recommended:
   **never half applied** (`RoundJobGate.halfApplied` does not read it; nothing is refused after a failure);
   **Cancel at any time** (it ends between two windows, the round released, the end entry "cancelled" with the
   counts, and `cancelledNote` saying how many of the files were done and that the rest are as they were); **Retry**
   from "pause" (refusals again, the round frozen again) at the cursor, each file checked again; **no Abandon**
   (Cancel is always there). The alternative treats a failed job as half applied, which would refuse every other
   change of the round's files until its Retry, for no consistency it buys.
4. **What refuses, in which order.** The decided three, and three the decision does not name. Recommended order,
   checked when the admin asks (under the round's lock) and again in "pause":
   (1) being set up (`distributing`, in review, a creation failed or cancelled): `coi.action.setup`;
   (2) a job on the round's key, or held by a job of its own: `coi.action.busy`;
   (3) a change half applied: its key, **kept** (its Retry would undo a requalify of its files: decision Q2 stands);
   (4) frozen for another round's job, or left frozen: `coi.disqualify.frozen`;
   (5) **an admin who judges the open round** (`ownVotesOnly`): `round.own.votes.changes`, as for a source change,
   and the job's `mayManage` as the source edit's (the job's counts come from others' votes);
   (6) a retired contest: **not refused**, as today (the gate never checked it; the round of a retired contest cannot
   be started, so it is stopped).
   Open and stopped rounds are offered.
5. **The round's state during and after.** Recommended, all as the existing holding jobs do: held open, the round
   reopens at the end; held stopped, it stays stopped; a Start or Stop pressed meanwhile is saved for the job's end
   and wins (`Round.setActiveOutcome`, F11); a failure or a Cancel releases it as it was or as saved, with the files
   done so far disqualified (question 3). A stopped round is frozen too, so that a Start meanwhile cannot open it in
   the middle of the work.
6. **What a juror sees.** Recommended: what exists, nothing new. While the job runs: the paused page and
   `round_paused` (the texts say files are being updated, which is true). A vote in flight when "pause" runs commits
   first and its row moves aside with the file; no vote is lost or written to a `dq` file
   (`RoundImageJdbc.addVoted` refuses one). After: the file is gone from the lists and counts; a vote from an old
   page gets "This file is no longer assigned to you. Reload the page."; a large view open on it lands on the list's
   first page on reload. The juror's own counts drop by the votes moved aside, and come back on requalify. No notice
   to jurors that files left (a source edit gives none either). The alternative is a notice like the one the rating
   change shows on the galleries.
   *Note, 2026-12-08 (the fix round of part 3, H1):* a vote from an old large view, which got the generic "The page
   you asked for was not found.", now gets a 404 page that says the vote could not be saved (the file is no longer
   assigned to them, or the round's criteria have changed: `vote.error.not.found.page`), with a link back to the
   juror's files of the round; a file never theirs gets the same page.
7. **Requalify on an open round.** The file returns to the jurors' lists with its old votes and open tasks (exact
   rates and criteria rates, `moveVotesBackInRound`). No vote can collide with them: a `dq` file has no `vote` rows
   (invariant 3, `addVoted`'s refusal), the distribution's anti-join never gives it out again, and while the job
   holds the round no vote is written at all. The one change: the rule for a file deleted on Commons. Recommended:
   each window reads `Round.openCond` under the round's lock; **on a round open by it (held open included), a file
   whose image is deleted now stays `deleted` with its votes aside, whatever its prior status**; on a round not open,
   today's rule. A Start pressed during the job is serialized with the windows by the round's lock: a window after
   it sees the round open; files requalified before it are caught by the Start's own
   `archiveDeletedVotesInRound`. On an open round both residual cases of §15 (A, B) then come out right; on a stopped
   round they stay as pinned.
8. **What the job keeps of what was asked.** (a) The page ids, fixed when the admin asks (under the round's lock),
   stored in `params` in the source edit's compact form (`services.distribution.Removals`: base-36 deltas, a few
   hundred KB for tens of thousands); each window checks each file again: for a disqualify, still a conflict now
   (`CoiMembers.forContest`, read once per window) and `in` or `deleted`; for a requalify, still `dq`. A file that
   fails is counted as skipped ("no longer a conflict", "already disqualified", "no longer in the round"), as today's
   `coi.disqualify.stale` reports. (b) A rule ("every conflict of the round") evaluated window by window: it would
   also take files that became conflicts after the admin pressed, which the admin never saw. **Recommended: (a).**
   The round form's save fixes the round's conflicts at the save.
9. **Selection on the tab.** Today the ticked ids are posted, all ticked by default. Options: (a) **by person**: the
   conflicts section starts with the people whose files are conflicts (person, role, number of files), each ticked
   by default, and "Disqualify the files of the ticked people (N files)"; the files below it, 100 a page, as links;
   the disqualified files 100 a page with per-page ticks for Requalify, and one more button "Requalify the N files
   whose conflict has ended" (those `matchNow` is empty for); (b) "Disqualify all N" and per-page ticks of 100 for
   both tables; (c) ticks kept across pages in the browser and posted, which again meets the 100 KB body. A match is
   by account, so a person is the natural unit: one uploader with thousands of files is one tick. **Recommended:
   (a).** The POST carries the rule (`all`, the ticked people's user ids, or the ticked page ids of one page, at most
   100); the service turns it into ids under the round's lock (question 8). The pagers use the tab's own parameters
   `coiPage` and `dqPage`, kept by the tab's links. The Modern Web Guidance skill is consulted for the pager and the
   checkbox group; the UI review checklist applies.
10. **The round form's tick.** Options: (a) the save queues the job at once, in its transaction, and says so ("Round
    N: disqualifying its M conflicts of interest; the round is paused for its jurors meanwhile", the flash linking
    the tab, where the job's status shows); (b) the save only sets the flag and the tab offers the job.
    **Recommended: (a)**, one rule for the three entry points. The browser's question asks on an open round too
    (`CoiCounts.toConfirm` no longer 0 for `open`), its text saying the round is paused meanwhile. Frozen for
    another round: as today (the flag set, the files not, `coi.disqualify.frozen` with the tab's link). A job on the
    key: as today (`coi.remove.distributing`, the flag not set). A round held in review keeps its re-apply path in
    one transaction (no votes there; decided case 4).
11. **Who may, as whom, what is logged.** Who may is unchanged: the round's contest's admins and root
    (`RoundConflictsController.mayEdit`), checked in the round's contest (`Secured.inContest`), never switching it
    on a POST; organizers read the tables. The job runs as the admin who asked (`job.createdBy`): `dq_by`, the
    events' `created_by` and the change log's actor, as today; a Cancel's entry names who pressed it
    (`StepContext.by`). Its status, Cancel and Retry are for the contest's real admins (`JobController.withJob`) less
    one who judges the open round (`mayManage`). Logged on the `coi` logger, ids and counts only: one line when
    queued (round, job, action, files asked, account id), one when done, failed or cancelled (the counts); no file
    list (the history has the files).
12. **The round's change log.** Recommended: four paths, as the juror's add has (`juror_add`, `juror_add_end`):
    `coi_disqualify` and `coi_requalify` at "pause" (the job, the files asked, the reason code for a requalify),
    `coi_disqualify_end` and `coi_requalify_end` at its end (`RoundChanges.ended`: finished, failed with the
    reference, or cancelled; the counts). `views.RoundChangeText` gives them their lines. The round form's save
    keeps its own `edit` entry for the flag.
13. **`flow.RoundActions` and the models.** Recommended: `conflicts` offers both actions in `Open` as in `Stopped`
    (refused by question 4's order); `HeldOpen` and `HeldStopped` stay `coi.action.busy`; `ownVotesOnly` refuses
    in `Open` with `round.own.votes.changes`. The parity spec compares the rule with the service's refusal (task 8).
    `AsBuilt` and `DesignD`: the two buttons' phases `Open` and `Stopped`. `flow.Stats.tasks`' "Disqualify files"
    moves to `Phase.Open` (the common case now); its click count in `compare.md` is read before and after.
14. **Messages and the guide.** Go: `coi.action.open`, `coi.disqualify.open`, `coi.too.many.selected`. Reworded:
    `coi.round.help` (no "only while the round is stopped"), `coi.exclude.edit`, `coi.exclude.confirm` (the pause),
    `coi.disqualify.help`, `coi.disqualified` and `coi.requalified` (queued, not done). New: the job's title, status
    and refusal keys (`job.error.coi.*`), `round.held.coi.disqualify` ("conflicts of interest are being
    disqualified") and `round.held.coi.requalify` ("files are being requalified") for `RoundJobHold`, the queued
    flashes, the cancel note, the four change log lines, the tab's pager and people table; four files each. The guide:
    question 17's list, plus a whats-new item and the stories A-10 and J-29.
15. **Performance and tests.** Recommended: the window size measured on the fixture with its 2,706-file author
    made a juror (task 10): each "apply" step well under a second (db §5.5), heap per step (performance §4.1); a lock
    spec for a vote in flight at "pause" and one after it (waits, then `round_paused`, never lost); the stress
    harness's `coi_disqualify` path queues the job on open rounds too.
16. **Order and size.** Recommended: three PRs, each releasable alone. Part 1, the job for a stopped round: the
    three entry points on it, the round form's single transaction and the tab's direct writes gone, the open round
    still refused. Part 2, the tab's selection and paging, the 2,000 limit gone. Part 3, the open round. Which
    release each reaches is the maintainer's; recommended: 26.12.3 is not held for any of them. The Matching files
    plan's part 3 (the lines tab, merged as #346) touches the same page but not this tab.
17. **What it reverses** (each changed in part 3, task 11, unless named):
    - the decision of 2026-11-03, two-step plan §14 ("no one-step stop and disqualify") and §15 ("disqualifying
      stays a second, explicit step"): a note under each, pointing here. W7 of the write-path plan (structural
      writes only on a round not open) is kept in substance: the job writes while the round is frozen and no vote
      passes the gate; its code form, `Round.openCond` in `gate`, no longer decides;
    - Matching files plan question 3 ("the button where `RoundActions` offers it (a stopped round)") and "As built:
      part 2" ("Offered … in a stopped round free of jobs"): a note under each; "Offered means allowed" stays true;
    - `docs/user/conflicts.md` lines 15, 91–95, 102–109, 120 and 132; `docs/user/juror-visibility.md` lines 23–25;
      `docs/user/whats-new-26.12.md` lines 177–180 (if 26.12.3 is not out, that item is rewritten; else a new item in
      the next release's page); `docs/user/whats-new-26.11.md` lines 147 and 165 are history and stay;
    - the doc comments of `RoundConflicts` (its header and `gate`), `RoundConflictsController`,
      `RoundController.leaveOutConflictsIn` and `leaveOutConflictsDone`, `CoiCounts`, `DisqualifiedTab`,
      `RoundActions.conflicts`, the template's header comment; the story A-10.
    `docs/user/round-files-running.md` line 175 stays true (half applied still refuses).
18. **Two neighbours left as they are.** (a) Requalify of a file disqualified for another reason (finding 3): kept;
    the source edit's PR B decides it. (b) A source edit turning the flag on (finding 9): its apply does not queue
    this job; the tab offers it after. Recommended: both left, each listed in "What this leaves out".

## Global Constraints

- **Three PRs,** each with its guide text, help links, messages in all four `conf/messages.*` files, screenshots
  looked at before they are committed, a changelog fragment `changes/unreleased/<branch>.md`, and the practices doc
  it affects (db practices §5.5b and §7.1 name the new kind and its lock order in part 1).
- **Authorization** (secure-coding §9, §10): no permission widened. The POSTs keep their builders
  (`withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true))`) and their check in the round's contest
  (`Secured.inContest`), never switching the session's contest. Negative tests for each POST and for the job's
  status, Cancel and Retry: another contest's admin, an organizer, a juror, the board, an inactive membership, signed
  out, and (part 3) an admin who judges the open round.
- **Own votes:** nothing on the tab shows a vote; the job's details show files, not votes, and its status is
  refused to one who sees only their own votes in the round (`mayManage`).
- **CSRF and errors** (secure-coding §11, §12): every action a POST with the token; a refusal a message key shown on
  the tab it was pressed on; a missing round a 404; a job's failure a `JobError` key with a reference.
- **No personal data in logs** (secure-coding §13): account ids, round, job and page ids, counts, codes; never a
  member's account name or a file title.
- **Long work is a job** (db §5.5a, §5.5b): no request writes more than its own settings, the flag and the job row;
  each step one transaction, the job's row locked first, then the round.
- **One sbt or test JVM at a time,** through `scripts/agent-check.py --lock`; the affected specs first, `security.*`
  for each PR.
- **Front end:** the Modern Web Guidance skill before each template or script change, inside the browser floor; the
  UI review checklist.
- **No personal data and no local paths** in any file; commits with the message from a file.

## Review Focus

What the decisions imply and no task below would otherwise test, most likely first:

1. **A Start or Stop pressed while the job runs.** On a held-open round a Stop is saved and the round ends stopped;
   on a held-stopped round a Start is saved, its deleted files' votes move aside at once, and a requalify window after
   it keeps a deleted file `deleted`. Test in tasks 2 and 9.
2. **A second press, a crafted or a stale POST.** Two admins pressing Disqualify at once: one job, the other told a
   job is running; a POST of ids of another round, of a file no longer a conflict, of more than a page: skipped or
   refused, nothing else written. Test in tasks 3 and 6.
3. **A failure mid-way, then a vote, then Retry.** The round reopens after a failed window; jurors vote on the files
   not yet done; Retry pauses again and finishes; the verify's counts still match. Test in task 2.
4. **The tab while the job runs:** the forms replaced by the job's status, the buttons' reason `coi.action.busy`, the
   header "Paused while conflicts of interest are being disqualified"; on Done the page reloads to the new tables.
   Test in task 4.
5. **A large round:** the 2,706-file author's files in windows of 500, each step under a second; the history cut at
   500 says so. Test in task 10.

---

## Part 1: the job, for a stopped round (PR 1)

Branch `feature/coi-job`.

### Task 1: the writes in windows

**Files:**
- Modify: `app/db/scalikejdbc/RoundConflicts.scala` (`disqualifyLocked`, `requalify`, `logDisqualified`),
  `app/db/scalikejdbc/CoiMembers.scala` (`roundFiles`), `app/controllers/RoundController.scala` (`reapplyFilters`:
  the new signature)
- Test: `test/services/distribution/CoiRoundSpec.scala`, `test/db/scalikejdbc/CoiDisqualifyLockSpec.scala`

**Interfaces:**
- Produces:
  - `CoiMembers.roundFiles(roundId, members, statuses = …, only: Option[Seq[Long]] = None)`: `only` restricts the
    query (`ri.page_id IN (…)`, in chunks of `RoundImageJdbc.Chunk`), not a filter after it.
  - `RoundConflicts.disqualifyLocked(roundId: Long, contestId: Long, by: Long, only: Option[Seq[Long]] = None,
    excludeCoi: Boolean = false)(implicit session): Seq[(Long, String, CoiMembers.Member)]`: `by` an account id;
    `only` passed to `roundFiles`.
  - `RoundConflicts.requalifyLocked(roundId: Long, pageIds: Seq[Long], reason: String, by: Long, openNow: Boolean)(implicit
    session): Seq[Long]`: today's body of `requalify` after the gate; with `openNow`, every file whose image is
    deleted now is kept aside (question 7). `requalify` calls it with `openNow = false` (the gate admits no open
    round).
  - The log lines: counts and ids of round and account, no file list (question 11).

- [ ] **Step 1:** `CoiRoundSpec`: `disqualifyLocked` with `only` of 3 of 5 conflicts writes those 3 and reads no
  other row (a statement listener); `requalifyLocked(openNow = true)` of a file disqualified as `in` and deleted on
  Commons since: `deleted`, its votes aside, its event's new status `deleted`; `openNow = false`: as today; the
  residual cases A and B with `openNow = true` come out as a file never disqualified would; the existing examples
  unchanged.
- [ ] **Step 2:** run `testOnly services.distribution.CoiRoundSpec`; the new examples fail.
- [ ] **Step 3:** the code; the callers' new signature.
- [ ] **Step 4:** `CoiRoundSpec`, `CoiDisqualifyLockSpec`, `RoundReviewFlowSpec`, `security.StructuralWritesSpec`;
  commit.

### Task 2: the job `round_conflicts`

**Files:**
- Create: `app/services/distribution/RoundConflictsHandler.scala`
- Modify: `app/services/distribution/RoundRebalanceHandler.scala` (`PausingKinds`), `RoundJobHold.scala`
  (`whatKey`, `WhatKeys`), `app/modules/JobSchedulerProvider.scala`, `conf/application.conf` (`jobs.concurrency
  .round_conflicts = 1`, `jobs.roundConflicts.chunkFiles = 500`), `app/db/scalikejdbc/RoundChanges.scala` (the four
  paths), `app/views/RoundChangeText.scala`, `conf/messages.*`, `docs/db/practices.md` (§5.5b, §7.1)
- Test: `test/services/distribution/RoundConflictsHandlerSpec.scala` (new), `test/controllers/RoundJobHoldSpec.scala`,
  `views.MessagesCompletenessSpec`

**Interfaces:**
- Consumes: task 1's `disqualifyLocked`, `requalifyLocked`; `Removals`; `RoundRebalanceHandler.lockRun`, `baseline`,
  `invariantsFailure`; `Round.freeze`, `Round.release`.
- Produces:
  - `RoundConflictsHandler.Kind = "round_conflicts"`; `priority = true`.
  - `params`: `roundId`, `action` (`RoundConflictsHandler.Action.Disqualify = "disqualify"`, `Requalify =
    "requalify"`), `reason` (a requalify's code), `pages` (`Removals`), `asked` (their count), `source` (`"form"` or
    `"tab"`).
  - `ConflictsState(phase: String = "pause", cursor: Long = 0L, frozen: Seq[Long] = Nil, checks: VerifyChecks =
    VerifyChecks(), done: Long = 0L, already: Long = 0L, skipped: Long = 0L, votesAside: Long = 0L, started: Boolean =
    false)`; phases `pause`, `apply`, `verify`, `done`.
  - `RoundConflictsHandler.refusal(round: Round, run: RoundRun, frozenByUs: Boolean)(implicit session): Option[JobError]`:
    question 4's order (in part 1 also `Open` → `coi.action.open`, which task 8 removes).
  - `onFailed`, `onCancelled`: the round released, the end entry; `cancelledNote`; `onRetry`: from `pause` at the
    cursor; no Abandon. `mayManage`: as `RoundMembershipHandler.mayManage`.
  - `RoundJobHold.CoiDisqualifyKey = "round.held.coi.disqualify"`, `CoiRequalifyKey = "round.held.coi.requalify"`.

- [ ] **Step 1:** `RoundConflictsHandlerSpec`: a stopped round with 1,200 conflicts and a juror's votes, the window
  set to 500: three "apply" steps, every vote moved aside with its criteria rates, the round frozen during and
  stopped after, one `disqualify` event per file, the verify passing, the two change log entries; requalify likewise,
  votes back exactly; a crash hook in the second window: the window rolled back with its cursor, Retry finishes with no
  double event (Review Focus 3, with a vote while released); Cancel after the first window: the round released, 500
  done, the note; a Start saved during a held-stopped job (Review Focus 1); a refusal at "pause" (frozen by another
  round's distribution): failed, the round as it was; a file that stopped being a conflict before its window:
  skipped; the invariants after each scenario (testing §3.2).
- [ ] **Step 2:** run it; it fails.
- [ ] **Step 3:** the handler, its registration, the config, the keys, the change log paths and texts.
- [ ] **Step 4:** the spec, the specs of the other readers of `PausingKinds` (`RoundRebalanceJobSpec`,
  `RoundMembershipHandlerSpec`, `RoundPhasesSpec`, `RoundHeaderSpec`, `RetireAccountSpec`, `RoundJobHoldSpec`),
  `views.MessagesCompletenessSpec`; commit.

### Task 3: the entry points queue the job

**Files:**
- Create: `app/services/distribution/RoundConflictsService.scala`
- Modify: `app/controllers/RoundConflictsController.scala`, `app/controllers/RoundController.scala`
  (`leaveOutConflictsIn`, `leaveOutConflictsDone`), `app/db/scalikejdbc/RoundConflicts.scala` (`gate` kept for the
  re-apply's equivalent only, or removed if no reader is left), `test/stress/WritePathStress.scala` (`coi_disqualify`)
- Test: `test/controllers/RoundFilesDisqualifiedSpec.scala`, `CoiAuthorizationSpec`, `RoundActionsParitySpec`,
  `security.SeriesReachGuardSpec`

**Interfaces:**
- Consumes: task 2's kind, params and `refusal`.
- Produces:
  - `RoundConflictsService.Selection`: `All`, `People(userIds: Seq[Long])`, `Pages(pageIds: Seq[Long])`.
  - `RoundConflictsService.queueIn(user: User, round: Round, action: String, selection: Selection, reason:
    Option[String], source: String)(implicit session): Either[JobError, Job]`: in the caller's transaction, the round
    locked first; the refusal; the ids fixed (question 8); no ids: `coi.disqualify.stale` / `coi.requalify.stale`;
    then the job. `queue(…)`: the same in its own `WriteTx.write`, then `JobScheduler.started`.
  - `RoundConflictsService.refusalOf(round: Round)(implicit session): Option[JobError]`: the refusal alone, for the
    parity spec.
  - The tab's POSTs answer the tab with the flash `coi.disqualify.queued` / `coi.requalify.queued` (the count) or the
    refusal. The round form's ticked save queues with `Selection.All` in its transaction (question 10).

- [ ] **Step 1:** the specs: each POST queues one job of the files asked and lands on the tab; a second press finds
  the first job (Review Focus 2); ids of another round's files are skipped; every negative case of the Global
  Constraints, nothing queued; the round form's save on a stopped round queues and says so, on a frozen one sets the
  flag only, with a job on the key refuses as today; the parity spec compares `refusalOf` with the rule for a round of
  every phase.
- [ ] **Step 2:** run; fail; then the code. The statements per GET of the tab, before and after, printed for the PR
  (question 1's cost).
- [ ] **Step 3:** `security.*`, the affected specs; commit.

### Task 4: the job on the tab and the Rounds page

**Files:**
- Modify: `app/controllers/RoundReviewController.scala` (`DisqualifiedTab`: the round's latest `round_conflicts`
  job), `app/views/round/files/disqualified.scala.html` (`snippets.jobStatus` above the tables while a job is
  queued, running or failed, with Cancel and Retry), `app/views/rounds.scala.html` (nothing if the jobs column takes
  every pausing kind; checked), `flow/…/AsBuilt.scala` (the status on the tab)
- Test: `RoundFilesDisqualifiedSpec`, `RoundHeaderSpec`, `RoundActionsPagesSpec`

- [ ] **Step 1:** the specs: Review Focus 4; the header's held state with the new `whatKey`; the Rounds page's state
  and jobs column; an organizer sees the status without Cancel and Retry.
- [ ] **Step 2:** run; fail; then the code; `flow/test`; commit.

### Task 5: part 1's docs

**Files:** `docs/user/conflicts.md` (Disqualify and Requalify run as a job; the round's state during it; Cancel and
Retry; still only on a stopped round), `docs/user/statistics.md` (the change log's new lines), `HelpLinks` if a
topic is added, `docs/testing/stories.md` (A-10), `changes/unreleased/feature-coi-job.md`, this file ("As built:
part 1").

- [ ] **Step 1:** the texts; `python3 scripts/docs-links.py`, `story-coverage.py`, `changelog-fragments.py check`;
  commit.

Then, for the PR: one fresh review of the branch on the most capable model; the full Scala suite once; the browser
tests on CI.

---

## Part 2: the tab's selection and paging (PR 2)

Branch `feature/coi-tab-selection`, on part 1.

### Task 6: people, pages, and the rules posted

**Files:**
- Modify: `app/db/scalikejdbc/RoundConflicts.scala` (`review` paged: the people with their counts, a page of
  conflicts, a page of disqualified files, the counts; the history as today), `app/controllers/RoundReviewController.scala`
  (`coiPage`, `dqPage`, clamped), `app/controllers/RoundConflictsController.scala` (the form: `all`, `person[]`,
  `pageId[]` of at most 100, `ended`), `app/views/round/files/disqualified.scala.html`, `conf/messages.*`,
  `flow/…/AsBuilt.scala`
- Test: `RoundFilesDisqualifiedSpec`, `browser-test/tests/pages.spec.js`

**Interfaces:**
- Consumes: task 3's `Selection`.
- Produces: `RoundConflictsController.MaxFiles` and `coi.too.many.selected` gone; `PageSize = 100` for both tables;
  a POST with more than 100 `pageId[]` refused whole (`error.invalid`), never cut.

- [ ] **Step 1:** the specs: the people table and its counts; "Disqualify the files of the ticked people" queues
  exactly their files; "Requalify the N files whose conflict has ended" queues those; a page of 100 with per-page
  ticks; `coiPage` and `dqPage` beyond the last page clamped, kept by the tab's links and the forms' landing; the
  statements per GET with 3,000 conflicts bounded (no read of every row); a crafted `person[]` of another contest's
  account selects nothing.
- [ ] **Step 2:** run; fail; then the code, after the Modern Web Guidance skill for the pager and the checkbox
  group; commit.

### Task 7: part 2's docs

**Files:** `docs/user/conflicts.md` (the people table, the pages, the two buttons), its screenshot
(`organizer-conflicts`, made on CI and looked at), `docs/testing/stories.md`,
`changes/unreleased/feature-coi-tab-selection.md`, this file ("As built: part 2").

- [ ] **Step 1:** the texts; the checks of task 5; commit.

Then the review, the full suite and CI as for part 1.

---

## Part 3: the open round (PR 3)

Branch `feature/coi-open-round`, on part 2.

### Task 8: the rule offers both actions in an open round

**Files:**
- Modify: `app/services/distribution/RoundConflictsHandler.scala` (`refusal`: no `Open`; `ownVotesOnly`),
  `RoundConflictsService.scala`, the handler's requalify window (`openNow` from `Round.openCond` under the lock),
  `app/controllers/RoundController.scala` (`leaveOutConflictsIn`: an open round queues; `CoiCounts.toConfirm`),
  `app/views/editRound.scala.html` (the confirm's text), `flow/src/main/scala/flow/RoundActions.scala`
  (`conflicts`), `app/controllers/RoundActionFacts.scala` (`withConflicts` reads `ownVotesOnly`),
  `conf/messages.*` (question 14)
- Test: `RoundFilesDisqualifiedSpec`, `CoiAuthorizationSpec`, `RoundActionsParitySpec`,
  `flow/src/test/scala/flow/RoundActionsSpec.scala`, `RoundConflictsHandlerSpec`

- [ ] **Step 1:** the specs: on an open round each entry point queues the job, the round paused during and open
  after; a juror's gallery and vote during (`round_paused`) and after (the file gone, `not_found`); a requalify on
  an open round of a file deleted on Commons since: `deleted`, votes aside (Review Focus 1); an admin who judges the
  open round refused with `round.own.votes.changes`, and refused its job's status; `RoundActionsSpec`: `Open`
  offered, `Stopped` as before, held and frozen as before; the parity spec for every phase.
- [ ] **Step 2:** run; fail; then the code; the keys that go removed with their last reader.
- [ ] **Step 3:** `security.*`; commit.

### Task 9: the models

**Files:** `flow/…/AsBuilt.scala`, `flow/…/DesignD.scala` (the two buttons' phases), `flow/src/main/scala/flow/Stats.scala`
(question 13), the reports and expected files under `docs/plans/flow-model/` and `flow/src/test/resources/flow/`,
`StatsSpec`.

- [ ] **Step 1:** render and expected for both models; `flow/test`; the commit message lists every finding that
  went or came (33 on today's pages before this plan, and one accepted since #346; design D 1). A new finding of design D is a question for the
  maintainer: stop and report it. Commit.

### Task 10: performance, locks, stress

**Files:**
- Create: `test/gatling/setup/CoiJobBenchmark.scala`
- Modify: `test/db/scalikejdbc/CoiDisqualifyLockSpec.scala`, `test/stress/WritePathStress.scala`,
  `docs/performance/practices.md` (the result)

- [ ] **Step 1:** `CoiDisqualifyLockSpec`: a vote holding the round in share mode when "pause" runs: the freeze waits
  (`LockWaits`), the vote commits, its row moves aside with the file; a vote after the freeze: `round_paused`,
  nothing written; each fails without the lock (testing §3.1).
- [ ] **Step 2:** the benchmark on the fixture: the 2,706-file author made a juror of the binary round, the round
  open; each step's time, its vote rows and heap after GC at 500, 1,000 and 2,000 files a window. The default stays
  500 unless a step at 500 is not well under a second; the numbers in the PR and in this file.
- [ ] **Step 3:** the stress harness's `coi_disqualify` queues and runs the job on open and stopped rounds; one run
  of the affected variants, its deadlocks and invariant breaks reported; commit.

### Task 11: part 3's docs

**Files:** question 17's list; `docs/user/conflicts.md`, `juror-visibility.md`, `round-files-running.md` (a pausing
job among the others), `whats-new-26.12.md` or the next release's page, `docs/testing/stories.md` (A-10, J-29),
`docs-screenshots.spec.js` if a picture shows the buttons, `changes/unreleased/feature-coi-open-round.md`, the notes
in the two-step plan and the Matching files plan, the roadmap, this file ("As built: part 3").

- [ ] **Step 1:** the texts; the checks of task 5; commit.

Then the review, the full suite, CI and the screenshots as for part 1.

---

## What this leaves out

- Requalifying a file disqualified for another reason (a source edit's `source`): unchanged, the source edit's PR B
  (question 18).
- A source edit that turns "Leave out conflicts of interest" on queues no disqualify; the tab offers it (question
  18).
- The re-apply of a round held in review keeps its disqualify in its own transaction (no votes there).
- The history stays the newest 500 events; a job of thousands of files fills it. Grouping it by job, or paging it,
  is a later change.
- Overrides ("author X is not account Y", two-step plan §7) and a notice to jurors that files left.
- Reading the pausing kinds' latest jobs in one statement (question 1).

## As built: part 1

Built on `feature/coi-job` (2026-12-06), stacked on #346's head, then on master after its merge: task 1 (`23c7e978`),
task 2 (`806aa755`), task 3 (`38ef08a0`), task 4 (`a851e61b`), task 5 (this section, the guide, the stories, the
fragment), the fixes of the review of tasks 1 and 2, the final review's (Y1 to Y10, CodeRabbit's Z1 to Z4) and the
re-review's (V1 to V6); PR #349. Where the build differs from the tasks above, this section
holds.

**What was built:**

- **Task 1, the writes in windows:** `CoiMembers.roundFiles(…, only)` reads only the files given (`ri.page_id IN`,
  in chunks of `RoundImageJdbc.Chunk`); `RoundConflicts.disqualifyLocked(roundId, contestId, by: Long, only:
  Option[Seq[Long]], excludeCoi)`; `RoundConflicts.requalifyLocked(roundId, pageIds, reason, by, openNow)`, where
  `openNow` keeps every file deleted on Commons now `deleted`, its votes aside. The `coi` log lines carry counts and
  ids only (`coi_disqualified`, `coi_requalified` until task 3, then the job's `coi_job_queued`, `coi_job_done`,
  `coi_job_failed`, `coi_job_cancelled`).
- **Task 2, the job:** `RoundConflictsHandler` (`round_conflicts`, priority, the round's dedupe key, among
  `RoundRebalanceHandler.PausingKinds`), phases `pause`, `apply` (`jobs.roundConflicts.chunkFiles`, 500), `verify`;
  the refusals in question 4's order with its own `job.error.coi.*` keys (a change half applied keeps its key);
  `openNow` read from the round as locked in each requalify window already in part 1 (Review Focus 1: a Start saved
  while it holds a stopped round); the change log paths `coi_disqualify`, `coi_requalify`, `coi_disqualify_end`,
  `coi_requalify_end`; `RoundJobHold`'s clauses `round.held.coi.disqualify`, `round.held.coi.requalify`. One
  statement more on each round page: the header 5 to 6 (open) and 6 to 7 (held), "Jurors and voting" 97 to 98,
  the Rounds page 15 to 16.
- **Task 3, the entry points:** `RoundConflictsService` (`queueIn`, `queue`, `leaveOutIn`, `started`,
  `Selection.All | People | Pages`): under the round's lock the refusal, in the tab's words through one mapping
  (`TabKeys`: `coi.action.setup`, `coi.action.busy`, the half-applied key, `coi.disqualify.frozen`, `coi.action.open`),
  the files fixed as they are now, then the job; the parity spec presses `queueIn` itself (no file asked) and compares
  its answer with `flow.RoundActions` (`refusalOf` went in the final review). The
  tab's two POSTs and the round form's tick queue it; `RoundConflicts.disqualify`, `disqualifyIn`, `requalify`, `gate`
  and `Outcome` went (no caller left); the re-apply of a round held in review keeps `disqualifyLocked` in its own
  transaction, with its own text `coi.disqualified.reapply`. `coi.disqualified` and `coi.requalified` say the work is
  queued. The plan's `coi.disqualify.queued` / `coi.requalify.queued` were not added: the two reworded keys serve.
  `Selection.People` is for part 2, tested at the service. Specs that used the removed functions drive the job through
  `services.TestConflicts`; the stress harness's `coi_disqualify` queues and runs it.
- **Task 4, the job on the tab:** the round's latest `round_conflicts` job (`RoundPhases.Reading.latestConflicts`,
  final review Y3) while it is queued, running or failed, or done with its follow-up refused (V1, below), as the header
  reads it (no statement of its own): its polled status with Cancel and Retry for those `JobController.mayManage`
  admits (the job page's own rule, Y6), its label and state only for others; done, the tab's own address with the
  filter. The Rounds page shows the kind already. The flow model has no rows for
  job statuses on any page, so none was added; its findings are unchanged.
- **The review of tasks 1 and 2 (X1 to X9), as later reviews left it:** each "apply" window checks its own files in its
  transaction after its writes, by file (Z1), not by count: a disqualify's files it disqualified `dq`, the window's
  other files as they were, no `vote` row left for those it disqualified and each of their rows from before the window
  in `vote_aside` now, by id (V3); a requalify's files each in the status `RoundConflicts.requalifyDecided` gave it
  (`in`, or `deleted` with its votes aside, also a file with no row at all: V3), one back `in` with what the move
  leaves (each juror's row aside back, merged with one already in `vote`: Y4) and none aside, one kept `deleted` with
  its rows as they were. On a mismatch it throws `JobScheduler.StepCheckFailed`, new, so that the window's writes and
  cursor roll back and the job fails with `job.error.coi.verify` (a status) or `job.error.coi.verify.votes` (the
  rows, Y4) and a reference; "verify" checks only the invariants. The hold counters of task 2 went. A
  Retry bound to fail is refused at once (`onRetry` runs the refusals); a state that does not read fails the job at once
  and touches nothing (`job.error.coi.state`; a round it held stays frozen, flagged as left frozen); `chunkFiles` is
  clamped to 1..`RoundImageJdbc.Chunk` with a WARN line; the log lines carry the action only if it is a known one;
  each disqualify's files with the member each matched are a `coi_matched` line (`round_image_event` has no column for
  the member, and no migration was wanted).
- **The final review (Y1): the round form's combined save.** "Leave out conflicts of interest" ticked with
  "Distribute new files", a pasted list or "Also give out the waiting files" queues the conflicts job with that ask in
  its params (`params.then`, `NewFilesAsk`); the job queues the distribution as its follow-up when it is done
  (`RoundDistributionHandler.newFilesFollowUp`, `StepResult.Done.followUp`), with the same checks as "Distribute new
  files" read then; its start entry and its previous rounds' freeze once it is queued (`onFollowUpQueued` now receives
  the queued job). A failed or cancelled job queues none: its end entry (`newFiles: not_distributed`), its cancel note
  and the tab beside a failed job say the files asked for were not distributed; a Retry that finishes queues it. Where
  master's "Distribute new files" would resume a failed fill, the follow-up refuses (`job.error.coi.then.failed`): a
  resumed fill would take the round's key the conflicts job holds.
- **The re-review (V1): the combined save checked at the save.** `RoundConflictsService.leaveOutIn` runs the
  follow-up's checks as a dry run under the round's lock (`RoundDistributionHandler.newFilesRefusal`, the one function
  the job's last step asks too: a change half applied, a failed fill waiting, a top-up alone with no waiting files,
  the previous rounds unreadable, a round it leaves out or one leaving it out being distributed, the jurors unable to
  take the files, a previous round held). Refused, the job is queued without the ask and the save answers with the form
  again, the list kept, "Round N is saved. Its new files weren't distributed:", the refusal's words, then the job
  started; no promise. A refusal at the job's end (a round busy by then) is kept in its Done state
  (`ConflictsState.followUpRefused`, key and arguments) and shown on the tab (`coi.then.refused`) until a distribution
  of the round is queued; the end entry stores its arguments (`newFilesArgs`) and the change log renders with them. With
  a follow-up asked, "verify" runs the invariants in a step of their own, then a step locks the follow-up's rounds and
  queues it (V4).
- **The re-review (V2) and its reviews: the vote moves.** `ImageJdbc.moveVotesAside` and `moveVotesBack` do what
  master's statements did, with their access fixed (db practices §7.3a). Each statement joins from its files, a table
  of one bound value (`VoteMoveIndexes.files`), to `vote` or `vote_aside` through the index that starts with the
  round, named in the statement, the round bound: one lookup by round and file for each file (the restore of deleted
  files, which is by file in every round, through the unique key that starts with the file). The same vote in `vote`
  of a row aside is reached by the unique key with its three columns bound, in a join of fixed order. No write reads
  `vote` in a subquery: which rows go back, and which rows' criteria rates go, are read plainly once the locks are
  held, and the writes name them by id beside the join (the restore's two `NOT EXISTS` took shared locks on other
  rounds' rows). The locking reads select the rows, not `DISTINCT` pairs (for those the server may lock one entry of
  each pair only). A move takes 500 files at a time (the archive and the restore pass any number), and the archive
  moves one round at a time. The sync both end with (`RoundImageJdbc.syncChunk`) reads the two tables the same way,
  and the read of criteria rates in a move back (`VoteJdbc.votedByCriteria`) names their key and asks 500 votes at a
  time. Two earlier shapes are gone. The first rewrite of V2 (by lists of ids) made the read of a disqualify's window
  go through the file's key (the same files' votes of every round locked for the step) and scanned the small
  `vote_aside`. The named index with the files as an `IN` list still read a whole round, or all of `vote_aside`, at
  some sizes and from 1,000 files. `QueryPlanSpec` holds each statement's access to both tables (the index, the
  access type, round and file bound) on files that are in four rounds with three jurors, and for an archive and a
  restore of 1,100 files; `VoteMovesLockSpec` holds that a juror's vote, a delete and a move of the same file in
  another round are not blocked, nor other files' rows by a move of 1,200 files. The names of the indexes (five then,
  eight since the handlers' check below) are one
  list, checked at the application's start and in its readiness. The locks outside the round that remain are the
  engine's (the first open point below; db practices §6.2). The harness attributes deadlock victims from the paths'
  own counts.
- **The final review (Y3, Y6).** The tab shows the round's latest `round_conflicts` job (`RoundPhases.Reading.latestConflicts`,
  read with the other pausing kinds' latest jobs: no statement more), so a failed one behind a newer job of another kind
  keeps its Retry. Whether the tab shows its polled status, Cancel and Retry is `JobController.mayManage`, the job page's
  own rule (a real admin of the contest, `Secured.realAdminOf`, and the handler's `mayManage`). **Open point for the
  maintainer:** an admin by a contest series' derived role without its account rules may start the job (the POSTs'
  permission is unchanged) and then sees only the static line, without Cancel and Retry, as for a juror's add today.
- **Open points for the maintainer (the vote moves' review, 2026-12-07).**
  - **The locks a vote move takes outside its round** (db practices §6.2; accepted as a documented limit,
    2026-12-07). When: a vote is moved back to `vote` while an entry of its key in `vote_page_jury_round_uidx` is
    still marked deleted (it was moved aside and purge has not removed the entry: a few milliseconds after a commit,
    longer while an old read is open on the server). What is locked: the insert checks for duplicates past that entry
    and takes shared next-key locks (the entry and the gap before it) on each entry marked deleted that it passes and
    on the entry after them, the next one present in key order: the same juror's vote of the file in the next round,
    else the next juror's, else the next file's first vote, in any round. What waits, until the move's commit: a
    delete or a move aside of that vote, and an insert into a locked gap (a move back of the same file in a
    neighbouring round, a distribution's new row for the file in another round). A juror's vote does not wait. A move
    aside soon after a move back does the same on `vote_aside`, with exclusive locks. It can deadlock, not only wait:
    two workers moving the same 10 files back and aside in rounds 2 and 3, 150 times each, had 4 deadlocks, also
    without a held read. No vote is lost: the victim is rolled back and retried (the job scheduler, `WriteTx`). Master
    has it too. Two ways out, neither built: the two unique keys starting with the round (a migration of `vote` and
    `vote_aside`; `vote_page_id_fk` then needs an index that starts with the file again), or not moving rows between
    two tables. **The separator case, accepted 2026-12-23** (the maintainer): found 2026-12-22 (`VoteMovesLockSpec`;
    db practices §6.2), an insert of a key that is a leaf page's separator checks for a duplicate with nothing marked
    deleted, so the same waits come whatever purge does, for a move and for any vote deleted and created again (a
    distribution, a rebalance). §6.2's accepted limit is widened to it; neither way out is built for it, since not
    moving rows avoids it for the moves only.
  - **Other code with the shapes the vote moves had.** Checked on 2026-12-08, before part 3: each statement's plan
    and its locks on a MariaDB 10.6.22 at READ COMMITTED with the project's migrations, on tables of 48 votes, of
    30,000 and of 1.5 million, with the list lengths the code can pass. A statement was changed where it read or
    locked rows that are not its own (db practices §7.3a):
    - **The share-mode reads of `images` by a list of files** (`RoundRebalanceHandler`'s six,
      `RoundImageCheckHandler`'s monument step, and `RoundTopUp.window`, which a change of the jurors per file runs).
      From 1,000 files, where the table was small beside the list, they read the whole table and share-locked every
      file's row: a requalify of any round and the marking of a deleted file waited. With `deleted_at IS NULL` and 200
      to 999 files they read through the index of `deleted_at` and locked the entry of every file not deleted. A short
      list of page ids alone was read from an index without the rows: the row itself was not locked. They are
      `ImageJdbc.lockShared` now: joined from the files through the table's primary key, named, 500 at a time (the
      review of 2026-12-08, K3: through `images_page_monument_idx`, as first built, the read took the index entry and
      then the row, and deadlocked with a writer that held the row and then changed the monument id).
    - **`RoundRebalanceHandler`'s four reads of `criteria_rate` by vote ids.** From 1,000 ids, on a table small beside
      the list, they read the whole table and share-locked the rates of every round's votes: a juror's criteria vote
      in another round waited, and so did a delete of a vote's rates there. With the engine's lock of the point above
      that can close a cycle with a requalify's window on the same file (the handler: `criteria_rate` shared, then its
      insert into `vote`; the window: its insert's duplicate check in `vote`, then its delete of rates). The two waits
      on `criteria_rate` were measured; the cycle itself was not reproduced. They are `VoteJdbc.votedByCriteria` now
      (the index named, 500 ids at a time), which selects the
      rows without `DISTINCT`; with it the read locked every rate of its votes too (measured).
    - **Its deletes by lists of ids** (`criteria_rate` by vote ids, `vote` by ids). Where the list was a quarter of a
      small table and more, they read the whole table and waited for a row of another round that another writer held;
      they kept only their own rows locked. They are `VoteJdbc.deleteRates` (joined from the ids, the rates' key
      named: with the key named and the ids as a list the delete still read the table) and `VoteJdbc.deleteInRound`
      (joined from the files through the round's index, the ids beside it; it locks every vote of those files in the
      round, the round's own).
    - **The trim's read of `vote` by round and a list of files** (a change of the jurors per file). It locked the
      whole round's index entries at some sizes, and from 1,000 files it read the whole table. It is
      `VoteJdbc.lockInRound` now.
    - **`RoundImageCheckHandler`'s step for the criteria rates of no vote** (root's repair of every round): `vote`,
      `vote_aside` and `criteria_rate` by lists of ids. Where the table was small beside the list (`vote_aside` with
      1,000 ids of 3,240 rows, `vote` in a test) it read a whole index and kept every row of every round locked, none
      of them its own. Each id is a statement of its own now (`VoteJdbc.archiveOrphanRates`, which looks the votes
      up itself and leaves a rate whose vote it finds): a row by its id alone is one lookup at any size. The id keys
      can't be named in a join (production's differ), and a join from the ids with no index named read a table of one
      row whole (`QueryPlanSpec`'s first run of it). A step archives at most 250 rates (up to 1,250 statements; 5,000
      rates in one step were 25,000). The step runs only for rates that should not exist.
    - **`RoundImageJdbc.syncChunk`'s `round_image … FOR UPDATE` by a list of files** read no other round's row at any
      size. From 1,000 files it kept every row of its round locked. Every other writer of those rows holds the round
      first, so nothing waited for it. It is joined from the files now, as the sync's two other reads, through the
      table's primary key (V84's, named).
    - **`RoundRebalanceHandler`'s reads of `vote` and of `vote_aside` by ids `FOR UPDATE`** (a move's and a
      reassign's rows, up to 2,000 ids). First reported clean: a range of the id key, or from 1,000 ids one lookup
      for each, at every size then tried. The review of 2026-12-08 (K1) found the size that was missing: from 1,000
      ids that are more than about half of the table, the server read the table whole through the id key, kept every
      row locked and waited for another round's row that another writer held (1,000 ids of 1,003 rows and of 1,700;
      not 2,000 of 3,900; the same where the id key is `UNIQUE KEY id`). They are `VoteJdbc.lockInRoundByIds` now:
      joined from the votes' files through the round's index, the ids beside it, 500 votes at a time.
    - `VoteJdbc.lockPairs` (`deleteVotes`; test callers only) was `SELECT DISTINCT … FOR UPDATE`, which may lock one
      entry of each pair only. Done in the last points' commit: it selects the rows, and a delete by round and file
      names the round's index (`byRoundAndFile`).
    - `HandlerLocksSpec` holds ten waits (each failed on the statement it replaced); `QueryPlanSpec` holds each
      changed statement's access on the vote moves' fixture, as a lookup for each file or id.
    - **Not covered by the stress harness.** It has no path that adds a juror, reassigns a juror's files or changes
      the jurors per file, so its runs say nothing about `RoundRebalanceHandler`.
    - **Open: the same list shapes elsewhere, not checked.** `ImageJdbc.lockFiles` (`images … FOR UPDATE` by a list
      of files: every structural writer that starts from files), `RoundDistributionHandler` and
      `RoundMembershipHandler` (`images` in share mode, the texts the handlers above had), `AuthorNormalizeHandler`,
      and `round_image` by a list of files in `RoundCounts` and in `RoundImageJdbc.disqualify`, `markVotelessDeleted`
      and `restoreVoteless`.
  - **`images_page_monument_idx` is checked now; other named indexes are not.** `VoteMoveIndexes` lists eight: the
    vote moves' five, `images_page_monument_idx`, and the primary keys of `images` and of `round_image`. The start
    and the readiness check them, names and columns. `ImageJdbc` takes the name from that list; `ImageDbNew` names it
    itself. Open: whether the check should cover every index a statement names.
  - **The tab's notice of a refused distribution** (a conflicts job done, its follow-up refused at its end). The tab
    reads the round's latest conflicts job only. The notice stays until a distribution of the round is queued after
    the job's end, or another disqualify or requalify is started. The round's change log keeps the record. Ruling of
    2026-12-07: no second read for an older job's refusal; the user guide says what happens.
  - **The requalify window's check restates the move's rule** (`RoundConflictsHandler.expectedBack`): which of a
    juror's two rows stays. A change of the rule in `ImageJdbc.moveVotesBack` is made in both places; the handler's
    spec fails otherwise.
  - **The stress harness's distributions.** `distribute_new` and `distribute_list` fail 1 to 6 times a run with
    `job.error.count.mismatch` (thirteen runs of 90 s). They did in the run before the re-review's fixes too
    (`53f11450`). Not compared with master.
    In the review's runs of this plan's lock fix (2026-12-08, four variants of 92 s) one variant ended with two
    rounds not clean after the final recount, one of them with 1,997 files of drift, after five failed
    distributions on that round; a drift of a few files is frequent in earlier runs, that size is not. Not tied to
    a commit and not ruled out. Open: find the cause of `job.error.count.mismatch` under the harness (a harness
    artifact, or a defect of the distribution under concurrent writers).
    **Found 2026-12-08: a harness artifact, both.** The failures are the distribute's end check: the harness's
    test-only removals leave files without votes behind a running distribute's cursor. None of 2,567 jobs failed
    without them, which shows that the removals are needed for the failures and no more: without them a distribute
    has no file to give, so its end check cannot fail. The harness now tells a failure whose files left were all
    stripped by a removal (its own line) from one with another file left (a path's failure), from marks written in
    the writers' own transactions. The rounds not clean, the 1,997 files too, were a recount the harness's `recount` path had left
    part-way, ended by its one final pass at its old generation. The harness runs its final recount on a recompute of its own; the end check answers with a key of its own
    (`job.error.distribute.left`). Details: db practices §7.7, `DistributeEndCheckSpec`, `RoundCountsLockSpec`.
  - **`views.RoundStatTableViewSpec`** fails when no spec before it has started the test database ("Connection pool is
    not yet initialized": it reads `Round.openIds` through `GalleryService`). The same before the vote moves' fix
    (`b665e420`).
  - **The harness's `remove_unrated`** named its votes by ids alone, and each deadlock of the conflicts job in the
    stress runs was with it. It names its round now (`TestVoteWrites.removeUnrated`).

## As built: part 2

Built on `feature/coi-tab-selection` (2026-12-07), on master after #349: task 6 (`7edf8a88`, the code) and task 7
(this section, the guide, the stories, the fragment). Where the build differs from tasks 6 and 7 above, this section holds.

**What was built:**

- **What is posted, and how it becomes files.** Disqualify posts `person[]` (the people ticked, account ids) or `all`,
  exactly one of the two; a file's id (`pageId[]`) on Disqualify, both rules at once or a malformed id is refused with
  `error.invalid`, none ticked with `coi.people.none.selected`. Requalify posts the files ticked on one page
  (`pageId[]`, at most `RoundConflicts.PageSize`, 100: more is refused whole with `error.invalid`, never cut) with a
  reason, or `ended` (no id, the reason `conflict_ended`; `ended` with ids is refused). Under the round's lock
  `RoundConflictsService.filesOf` turns the rule into page ids, which the job keeps (question 8): `People` matches the
  ids among the contest's own people (`CoiMembers.forContest`) in memory and reads the round's conflicts of those
  accounts only, so an id of another contest's account, of someone with no conflict or of no account selects nothing
  (`coi.disqualify.people.stale`); `Ended` (new) reads the round's files disqualified as conflicts (`dq_code = coi`)
  whose author matches no one now (`RoundConflicts.endedFiles`), none: `coi.requalify.ended.stale`. Nothing of the
  request reaches SQL but numbers and the requalify reason's code, one of a fixed list (the people's ids are not bound
  at all). A reason posted with `ended` is refused if it is no code, and otherwise ignored for `conflict_ended`.
- **The tab** (`round/files/disqualified`): the people whose files are conflicts (account, role, number of files),
  each ticked by default where Disqualify is offered, the account its box's label; "Disqualify the files of the ticked
  people (N files)", N every person's files as rendered, said again as boxes change by `coi-people.js` (progressive
  enhancement, Jest `coi-people.test.js`, the plural forms of `views.Plural`); under it **Their files** (an h3), 100 a
  page, each with whose, no checkbox. The disqualified files 100 a page, a checkbox each for Requalify, and "Requalify
  the N files whose conflict has ended" (its own form, `coi-requalify-ended`) while there are any. No "select all": the
  people start ticked, and a person is one tick.
- **Paging.** `coiPage` and `dqPage`, read as typed form fields (`DisqualifiedTab.TabPages`, not route parameters: the
  page's reverse routes stay as they are), below 1 or not a number the first page, past the last the last
  (`RoundConflicts.pageWithin`). Each table's pager under it: the project's `pageLinks`, which takes an id now
  (`pagenav` stays the navbar's), in a `nav` named by what it pages (`coi.pager.matches`, `coi.pager.disqualified`);
  its links keep the other table's page, `tab=dq` and the Rounds page's filter, and lead to their table's heading (the
  conflicts' pager to **Their files**, `#coi-files`, under the table of people; the other to the section's `h2`). The
  forms post both pages (hidden fields) and land on them; the job's way on (`DisqualifiedTab.url`) keeps them. A file's
  large view does not: its way back is the tab's first pages.
- **Reads per GET of the tab** (`RoundConflicts.review`): the contest's people, the people with their counts in one
  grouped read (`CoiMembers.roundPeople`, `GROUP BY BINARY i.author`, matched as `matchOf` does), one page of the
  conflicts (`CoiMembers.roundFilesPage`, `BINARY … IN` so that a page holds 100 and the pages add up to the counts),
  one page of the disqualified files (`RoundImageJdbc.disqualifiedPage`), the ended count (`RoundConflicts.endedCount`,
  grouped by author; only for a viewer offered its button, Requalify offered: the fix round's G8), the history and its files' titles and statuses; the conflicts' total is the people's sum and the
  disqualified files' the page's status counts. The statistics' counts (`RoundStatLinks`) read their own totals, as
  before. Statements per GET of the tab with 3,002 conflicts of three people and 1,500 disqualified files
  (`RoundFilesDisqualifiedSpec`): before, admin 42 and organizer 36, one of them with 2,001 parameters (the statuses
  of every conflict and disqualified file, in chunks of 2,000); after, admin 41 and organizer 34 (no ended count for
  the organizer), at most 100 parameters in one. With the small fixture of the older example (an open round: no ended
  count), 42 and 35 before and after.
  The plans, `EXPLAIN` in the spec's database (MariaDB 10.6) on that fixture, each held by the spec: the people, the
  conflicts' page and the ended count read `round_image` by its primary key, `ref` on the round (the round's rows only;
  the two grouped ones with a temporary table and a sort of their few groups), and `images` by its primary key
  (`eq_ref`); the disqualified files' page reads `round_image` by its primary key, `ref` on the round. No scan of
  `images`, no read of another round's rows. At scale (the reviewer's measure: a round of 60,000 files with 2,500
  conflicts and 1,000 disqualified files, in a contest of 500,000 images): the people's read about 85 ms, the
  conflicts' last page about 80 ms, the disqualified files' page and the ended count about 18 ms each; the round's rows
  by its primary key, `images` by its primary key, no filesort on the paged reads.
- **Messages:** new `coi.people.person`, `coi.people.role`, `coi.people.files`, `coi.round.files.heading`,
  `coi.disqualify.people.{one,few,many,other}`, `coi.disqualify.people.stale`, `coi.people.none.selected`,
  `coi.requalify.ended.{one,few,many,other}`, `coi.requalify.ended.help`, `coi.requalify.ended.stale`,
  `coi.pager.matches`, `coi.pager.disqualified`; reworded `coi.disqualify`, `coi.disqualify.help`, `coi.requalify`,
  `coi.requalify.help`; gone `coi.too.many.selected` (and `RoundConflictsController.MaxFiles`). Four files each.
- **The flow model** (`AsBuilt`): Disqualify and Requalify keep their ids and actions; the third button,
  `coi-requalify-ended`, is Requalify's action (`RoundActions.buttons`, as "Preview again" is the preview's), shown in
  a stopped round while there are such files; the two pagers a reload of the page (`round-dq-pager`). 33 findings and
  one accepted, as before; the report and `compare.md` count 103 controls, 29 buttons, 18 actions.
- **The browser tests' fixture** (`UiShotsServer`): a contest of its own, "UI conflicts of interest", with a stopped
  yes/no round whose three new images are by two of its members with a wiki account (a juror with two, an organizer
  with one): the tour (`pages.spec.js`) scans its Disqualified tab as root, the table of people with its checkboxes.
  Not in the guides' screenshot mode, whose tab is the fixture's binary round's, with its one conflict there, as before.
  The first build gave the binary round that conflict in the browser tests' run too, and `cut-picker.spec.js` failed
  (CI, Chromium): with "Leave out conflicts of interest" ticked (a new round's default) the picker leaves the conflict
  out of the rated round's files, so `RoundDistributionHandler.cutViewData` finds `ranking.listed != ranking.keys.size`
  and `RoundService.cutViewable` gives the cuts no link to the rated round's view (on purpose, `CutPicker.viewable`'s
  doc; `CutPickerRankingSpec`, "count conflicts of interest … only when they leave a file out"). The main contest is
  back without a conflict, as on master.
- **The table of people** is as wide as the files' table under it: the account takes the width left and wraps, the
  checkbox, the role and the number of files as wide as their contents (`.wlx-col-fit`), each column after the first
  with a wider gap (`.wlx-coi-people`); a long name in the files' "Whose" wraps too. `coi-people.js` counts the boxes
  again on `pageshow`.

**Not done:** keeping the tab's pages in a file's large view's way back; a "select all" box; the tab's own browser test
of a disqualify by person (the fixture's round is open). The screenshot `organizer-conflicts` shows the table of people
now: to be made again on CI and looked at.

## As built: part 3

Built on `feature/coi-open-round` (2026-12-08), on master after #351: task 8 (`ddcd79f9`), task 9 (`0d6bbaa3`),
the coordinator's ruling on the tick (`0543438d`), task 10 (`ef7fdde4`) and task 11 (this section, the guide, the
stories, the notes, the fragment). Where the build differs from tasks 8 to 11 above, this section holds.

**What was built:**

- **The rule (task 8).** `RoundConflictsHandler.refusal` refuses an open round no more. In question 4's order, after
  "frozen", it refuses an admin who judges the open round: the account that asks (the press's, or the job's creator,
  as whom the job runs) is a juror of the round while it runs (`RoundRun.running`: active, not frozen, not being set
  up), by `GalleryService.ownVotesOnlyIn`, the juror half of `ownVotesOnlyRounds` read on the caller's connection with
  the openness as locked. Its key is the job's own, `job.error.coi.own.votes` (a failed job's status is read by
  other admins, to whom "You are a juror of this round" would be wrong); `RoundConflictsService.TabKeys` gives the
  tab and the round form `round.own.votes.changes`, a source change's words. The check is not asked while the job
  holds the round (`frozenByUs`): a Start saved while an admin-juror's job holds a stopped round does not fail it
  (F11). `mayManage` is unchanged (part 1 had made it the source edit's). `flow.RoundActions.conflicts` offers both
  actions in `Open` as in `Stopped`, refused there with `round.own.votes.changes` to one who judges it, after a job
  on the key and a change half applied. The parity spec holds the rule, `queueIn` and the tab together for every
  phase and viewer. `coi.action.open`, `coi.disqualify.open`, `job.error.coi.open` and `OpenKey` went.
- **The entry points.** The tab's two POSTs and the round form's tick queue the job on an open round as on a stopped
  one; "queued" is followed by `coi.paused.meanwhile` ("Round N is paused for its jurors meanwhile.") when the round
  was open at the press (read by the request, a message only). The round form's question asks on an open round too
  (`CoiCounts.toConfirm`: not where the save would not disqualify: being set up, frozen, or the viewer judges the
  open round); `coi.exclude.confirm` says the round is paused meanwhile. The combined save (the tick with
  "Distribute new files" or a list) works on an open round: `newFilesRefusal` says nothing of open or stopped; at
  the job's end `Round.release` reopens the round, then the follow-up is queued and runs on the open round
  (`CoiAuthorizationSpec`, jobs in the background: the round open and not frozen after both).
- **The tick for an admin who judges the open round** (the coordinator's ruling on concern 4, 2026-12-08: a box
  that can be ticked and is refused at the save is the pattern design D removes). `RoundEditState.excludeCoi` is
  `Locked(round.own.votes.changes)` where the save would refuse them the tick (`coiJudged`: they judge the round, it
  runs by `RoundRun.of(round).running`, the box is not ticked); the form renders it as the half-applied lock
  (disabled, held at its stored value, the reason as its help), and Round info says the reason in the group's place.
  Unticking stays theirs (the save takes it). A change half applied keeps its own reason first. The save's refusal
  stays the server's rule: a crafted POST is refused, nothing queued, the flag not set (`RoundConflictsService.FlagUnset`
  has `round.own.votes.changes`).
- **Requalify on an open round.** Part 1's `openNow`, read from the locked round in each window, now meets an open
  round by the ordinary path: a file deleted on Commons stays `deleted` with its votes aside, whatever its status
  before (`RoundFilesDisqualifiedSpec`, through the tab).
- **What a juror sees** is what exists: during, the paused page and `round_paused`; after, the file gone from the
  lists and counts, a vote from an old page answered `404 not_found`; requalified, the vote or the task back.
  `RoundFilesDisqualifiedSpec` shows it with the jobs in the background as in production (the POST's transaction
  queues the job; a worker takes it after the commit; the spec holds the worker after the pause's commit,
  `CoiPauseLatch`); `RoundConflictsHandlerSpec` drives the steps one by one (requalify, a Stop saved meanwhile, a
  failed window then Retry).
- **The models (task 9).** `AsBuilt`: Disqualify, Requalify and "Requalify the N files whose conflict has ended" in
  `Open` and `Stopped`; `DesignD`: Disqualify and Requalify likewise; `flow.Stats.tasks`' "Disqualify files" in
  `Phase.Open`. No finding went or came (as built 33 and one accepted, design D none and one accepted); "Disqualify
  files" 2 clicks in both, before and after. `flow/test` fails at task 8's commit alone (`ActionsMatrixSpec`, O2) and
  passes from task 9's: the PR is squashed (the coordinator's ruling).
- **The tab's reads** (the coordinator's ruling on concern 3: accepted). On an open round, for an admin, 45 statements
  per GET (42 in part 2): `RoundActionFacts.withConflicts` reads whether the viewer judges the round, in `Open` only
  (two statements: `Round.openIds`, `User.roundsJuredIn`), and Requalify, now offered there, reads the ended count
  (one). The organizer 35, as before. A stopped round's counts are part 2's (admin 41, organizer 34 with 3,002
  conflicts).
- **Locks (task 10).** `CoiDisqualifyLockSpec`, on an open round: a vote holding the round in share mode (its gate)
  when "pause" runs, the pause waits on the round's row, the vote commits, its row moves aside with the file; a vote
  that comes while "pause" holds the round waits for the freeze's commit and is answered `round_paused`, nothing
  written. Both fail with the gate's `LOCK IN SHARE MODE` taken out (run 2026-12-08): the first finds no wait on the
  round (the job waits on the vote's row instead), the second is done without waiting, the vote written.
- **The benchmark (task 10, `CoiJobBenchmark`, one run on the fixture, 2026-12-08, `-Xmx1g`, SQL logging off,
  MariaDB 10.6.22).** The fixture's author of 2,706 files made a juror of the contest, the binary round (383,670 vote
  rows) open; their files have 10 vote rows each. Per "apply" step, the handler's time (its transaction's work,
  without the job row's update and the commit: fix round, H6), median (min–max), disqualify / requalify:

  | Files a window | Steps | Vote rows a step | Disqualify ms | Requalify ms |
  |---|---|---|---|---|
  | 500 | 6 | 5,000 | 282 (122–571) | 339 (130–356) |
  | 1,000 | 3 | 10,000 | 506 (406–585) | 602 (453–657) |
  | 2,000 (as asked: `RoundImageJdbc.Chunk` is 2,000) | 2 | up to 20,000 | 669 (338–1,001) | 795 (397–1,194) |

  Again at `-Xmx512m` (fix round, H6; commit `c59a8cda`; GCs matched to steps by their own start time, the forced ones
  left out; log `target/checks/20261208-130913-396738.log`, results `target/gatling/coi-job-bench-20261208-130923`):

  | Files a window | Disqualify ms | Requalify ms | Job total, disqualify / requalify (press to Done) |
  |---|---|---|---|
  | 500 | 313 (130–682) | 323 (135–387) | 2,906 / 2,524 ms |
  | 1,000 | 496 (352–520) | 601 (556–647) | 1,949 / 2,365 ms |
  | 2,000 | 639 (344–933) | 769 (439–1,099) | 1,859 / 2,032 ms |

  No `OutOfMemoryError`; one GC started in a step (60 MB after it, a 2,000-file requalify); 50–51 MB live after the
  forced GCs. "pause" 60–196 ms, "verify" 61–200 ms.

  The first run (`-Xmx1g`, the first table) again: "pause" 58–193 ms, "verify" 58–209 ms. Heap: one GC ran during
  the steps, 59 MB after it (a 2,000-file requalify; that run matched a GC to a step by when its notice arrived, so
  it may have been a forced one);
  51–52 MB live after a GC forced at each step's end (the JVM with the fixture's app). The round was open, not
  frozen, after each job. **The default stays 500:** each step well under a second; at 2,000 a step passes a second
  and db §5.5's 15,000 vote rows. Limits: one run, each size once, in the order 500, 1,000, 2,000 (the first cold),
  the Docker VM's database. Log `target/checks/20261208-115714-153161.log`, results
  `target/gatling/coi-job-bench-20261208-115749/summary.txt`.
- **The stress harness (task 10).** `coi_disqualify` runs on the stopped round and on an open one (round 7), whose
  jurors vote through the gate (`vote_coi_open`). After each job on the open round it checks that the round is open
  again (`Round.openIds` in this run; released and taking votes, active and not frozen, since the fix round, H5) and
  that no vote row of the round keeps a `voted_at` between the server's time in the step that froze it and in the step
  that released it (the harness's handler records both; a check of the timestamps as read, not of every write: see
  the fix round, H5). The harness's admin judges no
  round, so the admin-who-judges refusal never comes there. One run of 90 s, baseline (2026-12-08): 176 conflicts
  jobs done, 88 of them on the open round; 196 gated votes answered `round_paused`; 0 deadlocks; 0 steps retried;
  `round_image` invariants clean, no round left frozen; 6 distribution jobs failed with `job.error.count.mismatch`,
  5 of them seen by the `distribute_new` path (known, older); round 1's counts not clean at the end with a drift of 2 files, as in part 1's runs on disk (2 to 4 files on
  round 1 or 3). Part 1's baseline (two runs of 90 s): about 140 conflicts jobs each, 0 and 1 deadlock. Row lock
  waits 6,072 (part 1's runs 3,596 to 4,049): the new path's gated votes wait for the conflicts job's steps.
  Results `target/stress/write-paths-20261208-115505`.

**The fix round** (the whole-branch review and CodeRabbit on #352, H1 to H12, 2026-12-08):

- H1: a vote from an old large view on a file no longer the juror's (or never theirs: the same answer) is a 404 page
  that says the vote could not be saved (the file is no longer assigned to them, or the round's criteria have
  changed: the same branch answers a vote for a criterion the round no longer has), with a link back to their files
  of the round
  (`vote.error.not.found.page`, `vote.error.not.found.back`; `errorPage`'s link takes its label, `backKey`).
- H2, H8: `refusal`'s `by` has no default; `RoundRun.of` became `RoundRun.running(round)`, a Boolean.
- H3: a spec holds that the own-votes clause is not asked of a round the job holds (a Start saved while a juror-admin's
  job holds a stopped round: Done, the round open); it fails with the review's mutation (the clause asked with
  `openNow`), run 2026-12-08.
- H4, H7: the specs' timing: a vote awaited before the requalify; the lock spec takes `Paused` or `Busy` after the
  observed lock wait (both answered `round_paused`).
- H5: the stress harness checks the released flags after each job on the open round, and its time check is
  described as a check of the timestamps as read (not a vote cleared to 0, the same rate again, a timestamp
  overwritten). Its run of 90 s with the new check (2026-12-08, `target/stress/write-paths-20261208-131022`): 180
  conflicts jobs, 90 on the open round, 195 gated votes `round_paused`, 0 deadlocks, 0 steps retried, the invariants
  clean (the counts too), no round left frozen; 2 distribution jobs failed with `job.error.count.mismatch` (the
  paths counted 3 failures: 2 by `distribute_new`, 1 by `distribute_list`).
- H6: the benchmark's step time is the handler's, each job's total added, GCs matched by start time, the commit id
  recorded, a run at `-Xmx512m` (above).
- H9: `RoundController`'s comment says that a round frozen for another round's job gets the flag set for any admin,
  the admin who judges it included (the frozen refusal comes first, question 10).
- H10: `round.own.votes.changes` and `job.error.coi.own.votes` say "an admin or root who is not one of its jurors";
  the failed job's text tells the other admins to cancel it and then press again themselves, and to ask again for files
  asked for with it on the round form.
- H11, H12: the guide's sentences corrected; `docs/security/secure-coding.md` §22 states the rule for a juror of an
  open round whatever their role, with the changes and job statuses it refuses.

**Open points for the maintainer:**

- An admin who judges a round frozen for another round's job while it is open: the tick sets the flag, as for any
  admin (the frozen refusal comes before the own-votes one; question 10, "Frozen for another round: as today"). Their
  later Disqualify is refused by the own-votes clause once the round runs again.
- An admin who judges an open round may still add a juror to it and reassign a juror's files
  (`flow.RoundActions.addJuror` and `reassign` ask no own-votes rule), while the source change, the jurors per file,
  the rating and now the conflicts are refused to them. Whether those two previews show such an admin other jurors'
  counts was not checked. Open: refuse them too, or say why not (secure-coding §22 lists what is refused today).
  **Decided, 2026-12-08 (the maintainer): not refused.** A contest's only admin who also judges must be able to
  administer it, assigning files included. Checked by a spec (`OwnVotesJurorChangesSpec`): both flows show such an
  admin the jurors' progress the table already gives them, plus a juror's set-aside votes and, for an account that
  can receive files itself, which files a juror has not voted on; both accepted. secure-coding §22 says so.
- A stress run of 40 s at the fix round's head (the review's) had one server deadlock: a juror's activation and a
  conflicts job, both in `REPLACE INTO vote_aside`, on `vote_aside_page_jury_round_uidx`: the shape of part 1's
  first open point (db practices §6.2). Nothing failed, the invariants were clean. The builder's two runs of 90 s
  had none.
- `round.rates.locked.own.votes` (the rating's lock) still says "another admin, or root"; root who judges the round
  is refused too.

- The plan `2026-12-06-round-tabs-frame-and-file-rules.md` (a draft on another branch): its question B2 names the
  save's open-round message `coi.disqualify.open`, which went; the tick now also has the judging admin's lock, and
  its keys list (around its line 794) names `coi.disqualify.open`.
- "Other code with the shapes the vote moves had" (part 1's open points) was checked and fixed on its own branch
  (#353, merged before this part); what it left open is listed there.

