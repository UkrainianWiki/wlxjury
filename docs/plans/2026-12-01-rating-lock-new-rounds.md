# The rating type's lock on rounds with no votes: the text now, the rule later

**Status:** decided; the per-state text built and deployed, the rule built (2026-12-05), in review. 26.12.1 (planned
as 26.11.18): the per-state text (option A), built in #286 and deployed. The rule, rate-0 rows not counted as votes
(Q2 b), until the first cast vote also while the round runs (Q1 c), is built in part 3 of the "Jurors and voting"
plan (design D, step 2, where the rating moves: [its plan](2026-12-04-jurors-and-voting.md), "As built: part 3";
[design D](2026-12-04-round-pages-d.md), §9, 10; the maintainer, 2026-12-04), on `feature/vote-type-until-first-vote`.
Built differently from the decisions below: the change is one transaction under the round's lock, not the freeze of
2026-12-03 (a vote waits for it at the vote gate, then is checked against the new rating); and a stale-page guard
on votes and a notice to the jurors were added after all (the maintainer, 2026-12-05): a vote from a page that shows
the old rating is refused with a message to reload, and a juror who hasn't voted is told the rating changed. Row 1's
and row 4's texts below (`round.rates.locked.distributed`, `round.rates.locked.given`) are gone: the cast-vote reason
(`round.rates.locked.voted`) replaces them. The maintainer's decisions of 2026-12-01 and 2026-12-03 are below.

## Decisions (the maintainer, 2026-12-01)

- **Now, in 26.11.18: the text only (option A).** The locked text names the actual reason for the round's state (Q3
  a); the rule stays as it is for now. Built in PR #286 by its builder; the texts and the conditions that select them
  are in [The texts for 26.11.18](#the-texts-for-261118-option-a).
- **Later, after 26.11.18: the rule.** In the maintainer's words: "0 values should not be counted as votes as of now,
  they are unrated". So **Q2 is (b)**: the rate-0 rows the distribution adds are not votes for this lock; a vote is a
  rate other than 0 or a criterion mark, in `vote` or `vote_aside`.
- **Q1 is (c), by the pause (the maintainer, 2026-12-03).** Asked B or C, the maintainer: "aren't we already pausing
  round for other updates, so this could pause too until first vote?" So a distributed round may change its vote type
  and highest rate until its first cast vote, also while it runs, and the change does not get its own guard on the
  vote path: it pauses the round as a change of its files or of its jurors per file does (the freeze: `Round.freeze`, `Round.pausedCond`; the
  Rounds page's "paused while a job changes its files", #273), checks under the round's lock that no vote was cast,
  saves the rating, and resumes the round; a vote cast as it pauses is refused with "reload shortly" (#272), so a
  page opened before the change can't record a vote of the old type. **Q4 is moot** (it applied to B only).
- **Q3 is (a)**: one reason per state. **Q5 is moot**: the text goes into #286, the rule is its own PR later.

## The report

The maintainer, 2026-12-01, testing a local build of PR #286 (`fix/rating-type-split`, head `a0b9170c`, which
includes the Round info page, #287): on a newly created round, with no votes and no job running, the rating fields
(**Vote type** and **Rate from 1 to**) are read only, with the text

> The vote type and the highest rate can be changed only while the round is waiting for review, with no votes and no
> job running, and no later round takes its files.

That reads as wrong for a new round with no votes.

## Which form, which lock

The text is the message `round.rates.locked.help` (`conf/messages.en:2223`; fr 2207, ru 2184, uk 2199 on the branch).
It predates #286: `bbae090d` (#225) added it, and #286 only renamed "the rating type" to "the vote type and the
highest rate". Production shows the same lock and text today.

Three places show it:

| Where | Lock | When it is shown |
|---|---|---|
| The round form (Edit round) of an existing round | `RoundEditState.rates` (`app/controllers/RoundEditState.scala:144`), `Locked(RatesLockedHelpKey)` unless `ratesEditable` (`:95`: `reapply && !takenFrom`) | the rating fields (`round.edit.ratingChoice`, `app/views/editRound.scala.html:347-361`; a new round's form has no rating fields, it posts hidden Yes/No) |
| The jurors form (step 3) | its own `ratesEditable` (`app/controllers/RoundReviewController.scala:270-271`: in review, no active job, no vote row, no later round taking its files) with the same key (`app/views/round/jurorsForm.scala.html:123-125`) | only while the round is in review (`ready`, `:248`); after the distribution the form has no rating fields |
| Round info (#287) | `RoundEditState.rates` again | a row note, not fields, and only for a rated round (`app/views/roundInfo.scala.html:149`) |

The report names "the rating fields", so it is the round form or the jurors form. For a new round the jurors form
locks only with a later round taking its files or after a partial distribution (below), so the round form is the
likely one.

## Why a new round is locked

`RoundEditState.load` sets `reapply = RoundService.reapplyable(stored)` (`RoundEditState.scala:236`), and the rating
is editable only when that holds:

```scala
// app/services/RoundService.scala:1026-1028
def reapplyable(round: Round)(implicit session: DBSession): Boolean =
  (round.inReview || failedListCreation(round)) && !RoundImageJdbc.hasVotes(round.getId) &&
    JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).isEmpty
```

`reapplyable` is the rule for **Re-apply filters** (P3-5), which may delete files and so needs "no vote row at all".
The rating borrows it ("being set up", #184). Three parts of it can fail on a round with no votes:

1. **Not in review.** `Round.inReview` is `distributing && lifecycle == paused` (`app/db/scalikejdbc/Round.scala:113`).
   The creation inserts the round `distributing = true` (`RoundService.scala:162`); the form always asks for review
   (`review = true`, `app/controllers/RoundController.scala:1025`; `distributeAfter = !review`,
   `RoundService.scala:179`); the fill's end sets it `paused` (`RoundDistributionHandler.scala:1499`). So a new round
   stays in review through steps 2 and 3. The jurors form's **Distribute to jurors** ends it: the round is then
   running (`distributing = false`, `active`), and `inReview` is false for good.
2. **"Votes" are vote rows, not cast votes.** `RoundImageJdbc.hasVotes` (`app/db/scalikejdbc/RoundImageJdbc.scala:489-491`)
   is true for any row in `vote` or `vote_aside`. The distribution inserts a row of rate 0 for every file it gives a
   juror (`RoundDistributionHandler.scala:232`), so a distributed round "has votes" before any juror votes. A cast
   vote is `rate <> 0` or a criterion mark: `CriterionJdbc.hasVote` (`app/db/scalikejdbc/CriterionJdbc.scala:120`),
   which the criteria's lock uses.
3. **A job.** The creation's fill (step 2) and the distribute (step 3) share the round's dedupe key; while either
   runs, the round is locked. Both end on their own; the round form isn't reloaded when they do.

A later round taking its files (`RoundController.takenFrom`, `RoundController.scala:1791`) can't happen to a new round
unless another round was already created from it.

### The state the maintainer most likely saw

The two-step setup, then the round form:

1. **Save and find matching files** → the review page (step 2), the fill runs, the round ends in review.
2. The jurors form (step 3): jurors, jurors per file and the rating (Yes/No unless chosen otherwise, or a prefill) →
   **Distribute to jurors** → the distribute job → since #284 the round's statistics.
3. **Edit round** on the statistics (or the pencil on the Rounds page) → the round form: running, `distributing = 0`,
   one rate-0 row per assigned file, no cast vote, no job, no later round.

There `reapplyable` is false twice over (not in review, and vote rows), `takenFrom` is false, and the fields show the
text. Of its four conditions, the one that fails is "waiting for review", in words that don't say "not yet
distributed"; and "with no votes" is true as the user counts votes but false as the code does. The text lists all
the conditions without saying which one applies.

The other states that show the same text on a round with no cast vote:

- **Stopped right after its distribution** (paused, `distributing = 0`): the same as above.
- **A partial distribution** (a distribute that failed or was cancelled after giving out some files): still in review,
  but with rate-0 rows, so both the jurors form and the round form lock the rating, and the text again says "with no
  votes" (the guide says so, `docs/user/round-create.md:100-104`).
- **The round form opened during step 2 or 3**, while the fill or the distribute runs: correct ("no job running"),
  but it stays on the page after the job ends.

The guides already state the real rule as "until the round is distributed" (`docs/user/rounds.md:31-34`,
`docs/user/round-create.md:127-131`, `docs/user/round-jurors.md:41-43`), and the Round info plan's table says "once
distributed, voted, or a later round takes its files". The save's refusal, `round.rates.locked`
(`conf/messages.en:2156`), names votes, a job and a later round, and never "distributed".

## Is it the text or the rule?

**Both (c).**

**The text (a)** is misleading for every state it is shown in: it names the internal "waiting for review" for "not yet
distributed", calls rate-0 rows "votes", and gives four conditions where one applies.

**The rule (b)** is stricter than the data needs, and stricter than the criteria's rule. A round's criteria lock once
the round is *started*: running, or with a cast vote (`CriterionJdbc.started`, `CriterionJdbc.scala:113`; the guide:
"A round stopped before its first vote keeps the full form"). The rating locks once it is *distributed*, even stopped
with no cast vote. What depends on a round's own rating once it is distributed with no cast vote:

| What | Depends on the rating? |
|---|---|
| Its vote rows (rate 0) | No: 0 is "not voted" in every rating. A ✗ (-1) or a yes/no "no" (-1) exists only once cast |
| `criteria_rate` | No rows until a juror marks a criterion (the distribution writes none) |
| Its distribution, top N, cut, filters | No: they read the *previous* rounds' ratings (`RoundService.distributionSettings`, `RoundService.scala:859`) |
| Its settings hash (`SourcePreview.settingsHashOf`, `canonicalSettings`, `RoundService.scala:907`) | No: its own rating isn't in it. A later round's hash records this round's rating, so the later-round check stays |
| The counts (`round_image`, `RoundCounts`) | No: all zero; they read only `vote`'s rows and rates |
| Its score rule, worst mark, criteria | Yes, changed with it as on the jurors form today (an unrated type drops criteria and the worst mark) |
| Its change log | Logged, as every rating change is (`RoundChanges.logged`) |
| **Jurors' open pages while it runs** | **Yes.** A vote is checked against the rating read before its transaction (`LargeViewController.scala:82`, `acceptsRate`); the vote gate re-reads only `active` and `distributing` under its share lock (`Round.voteGate`, `Round.scala:716`). A page rendered for Yes/No posts 1 for "Yes"; after a change to "Rate from 1 to 5", 1 is a valid one-star vote. The change silently turns a Yes into the lowest rate, or one star into a Yes the other way |

So a stopped (or not yet opened) round with no cast vote can change its rating safely, with the checks below under
the round's lock. A running round can't without guarding the vote path against stale pages.

## Options

### A. The text only, a reason per state

Keep the rule; say which condition applies, in the user's words:

- not distributed yet is never a lock (it's the editable state);
- **distributed**: "The vote type and the highest rate can't change once the round is distributed. To use another
  rating, set up a new round.";
- **a job running**: "… can't change while a job of the round is running (finding its files or distributing them).
  Reload the page when it ends.";
- **files given out** (a partial distribution): "… can't change: some files were already given to jurors.";
- **a later round takes its files**: "… can't change: round N takes its files." (naming the round).

`RoundEditState` computes one reason (`SettingLock.Locked(key, args)`), the round form, the jurors form, the save's
refusal (`round.rates.locked`) and Round info read it. Round info shows the note for every rating type, not only a
rated one.

Risk: low. Cost: four message files, the help keys' review in ru/uk/fr. The maintainer's complaint about the rule
stays: a round distributed by mistake as Yes/No needs a new round.

### B. Text, and the rule: until the round is started (recommended)

The rating follows the criteria's rule: editable while the round is **not started**, i.e. not running and with no cast
vote (`CriterionJdbc.started(roundId, criteriaRates = true)`), no job of it active, no later round taking its files,
nothing half applied. That covers a round in review, a partially distributed one, and a distributed round stopped
before its first vote. A running round with no votes gets the reason "Stop the round to change its vote type; it can
change until a juror votes."

What changes:

- `RoundEditState.ratesEditable` stops reading `reapply`; a new fact `started` (already read for `startedCriteria`).
  `reapplyable` keeps its own rule for the filters (vote rows matter there).
- The save's check under the round's lock (`RoundController.scala:920-926`, `writeRating` at `:791`) and the jurors
  form's (`RoundService.scala:503-505`, `RoundReviewController.scala:270`) read the same rule, under the lock:
  `CriterionJdbc.started` (a locking read of the votes, as `RoundCriterion.update` does), no active job by the
  dedupe key, `RoundJobGate.requireNotHalfApplied`, `takenFrom`. One function, used by all three and the form.
- The criteria and the worst mark change with the rating, by the rules they have now.
- `Round.updateRates`' comment (`Round.scala:571-574`) and the guides (rounds.md, round-create.md, round-jurors.md,
  round-info) say "until the round is started".
- The text as in A, plus the "stop it first" reason for a running round.

Risks: a juror's stale page after the round is started again (opened with the old rating before it was stopped,
voting after the restart). The page of a stopped round shows "closed", and a restart reloads nothing, so a juror who
kept a large view open across stop, change and start could post the old meaning. Small (the window is the admin's own
stop–change–start), and closed by C's guard if wanted. A stop and start of a round with no votes has no other effect
(no mail, the change log records both).

### C. Text, and the rule: until the first cast vote, also while running

As B, and a running round with no cast vote can change too. It needs a stale-page guard on every vote path: the
large view, the gallery's vote (`GalleryController.selectWS`) and the criterion vote post the rating they were
rendered with (the rates id, and the criteria), and the vote gate reads the round's `rates` under its share lock and
refuses a vote of another rating ("The round's rating changed: reload the page"). The rating change takes the round
`FOR UPDATE`, so it waits for votes in progress, then re-reads "no cast vote". The criteria's rule (`RoundCriterion.update`,
refused while running) relaxes the same way, or a running round can change its rating only without criteria.

Risks: the vote path is the hottest and was just made airtight (2026-12-01-airtight-round-pause.md); a new refusal
there, the JS of three pages, browser tests, and a performance check of the gate. A juror who opened the round and is
reading the directions sees the new rating only on reload.

## Recommendation

For the later rule: **B** (the criteria's rule, until the round is started), with rate-0 rows not counted (decided,
Q2 b). It fixes the reported case (a round distributed with the wrong rating: stop it, change it, start it) without
touching the vote path. C only if stopping first is too much friction in practice; it can come later on top of B.

## The texts for 26.11.18 (option A)

The rule doesn't change: the rating is editable for a new round, and for a stored round when
`RoundService.reapplyable` holds and no later round takes its files (`RoundEditState.ratesEditable`). Only when it is
locked, one reason is chosen, by the first condition that holds, in this order (the stored round, read as the form or
the save reads it):

| # | Condition (first that holds) | Key | English text |
|---|---|---|---|
| 1 | Distributed: `!round.distributing` (running, stopped, or later; opened to its jurors at least once) | `round.rates.locked.distributed` | The vote type and the highest rate can’t change once the round is distributed to its jurors, even before anyone votes. To use another rating, set up a new round. |
| 2 | A later round takes its files: `RoundController.takenFrom` | `round.rates.locked.taken` | The vote type and the highest rate can’t change: round {0} takes this round’s files. |
| 3 | A job of the round is queued or running: `JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(id))` | `round.rates.locked.job` | The vote type and the highest rate can’t change while a job of this round is running (finding its files or giving them to jurors). Reload the page when it ends. |
| 4 | Files already given to jurors: `RoundImageJdbc.hasVotes` (any row; in review after a distribution that didn't finish) | `round.rates.locked.given` | The vote type and the highest rate can’t change: some of the round’s files were already given to jurors by a distribution that didn’t finish. |
| 5 | Otherwise: still being created, its files not found (a fill cancelled or failed, not a list round's, which is editable) | `round.rates.locked.setup` | The vote type and the highest rate can’t change until the round’s files are found: find the matching files again on its review page. |

Notes for the builder:

- {0} in row 2: the lowest number of the later rounds taking its files (naming one is enough and always true).
- Row 5 is also where a round cancelled during its setup (`lifecycle == cancelled`, still `distributing`) lands; check
  that its review page offers what the text says, or give it row 1's sense ("set up a new round") if it doesn't.
- Row 1 comes before row 3 so that a running round with a job of its own (an added juror, a source edit) gets its
  lasting reason, not "reload when it ends". Row 3 comes before rows 4 and 5 so that a round in step 2 (its fill
  running: `draft`, not in review) or in step 3's distribute gets the job, not "distributed" or "setup".
- The facts beyond today's (`distributing`, the active job, any vote row, the taking round's number) are read only when
  the rating is locked, so the form's GET for an editable round reads nothing more.
- `round.rates.locked.help` goes. The save's refusal `round.rates.locked` becomes "{0} Nothing was saved.", with {0}
  the reason's text, computed from the state the save read under the round's lock; the jurors form's distribute
  refusal (`RoundService.scala:503-505`) too.
- The round form, the jurors form and Round info read the same reason; Round info shows its note for every rating
  type, not only a rated one (`roundInfo.scala.html:149`).
- The four `conf/messages.*` files; the ru/uk/fr wording is reviewed on the PR as usual.
- Tests: the reason per state in `RoundEditStateLoadSpec` (rows 1–5, and the order where two hold: distributed with a
  job, in review with a job and vote rows), the refusal's text in `RoundFormRefusalSpec`, the jurors form's rows 2 and
  4, Round info's note on a yes/no round.

## Open questions for the maintainer

**Q1. The later rule** (after 26.11.18; rate-0 rows not counted, decided). When may a distributed round change its
vote type and highest rate?
- (b) Until it is started: in review, or stopped with no cast vote, as the criteria (option B, recommended).
- (c) Until its first cast vote, also while it runs, with the stale-page guard on votes (option C).

**Q2.** Decided (b), 2026-12-01: a cast vote only; rate-0 rows are unrated.

**Q3.** Decided (a), 2026-12-01: one reason per state (the table above).

**Q4. Under B, later: what the form offers a running round with no votes.** Open only if Q1 is (b).
- (a) The reason only ("Stop the round to change its vote type; it can change until a juror votes"; recommended).
- (b) The reason with a link to the Rounds page's Stop for that round.
- (c) Nothing more than the generic locked reason.

**Q5.** Moot: the text is built in #286, the rule is its own PR after 26.11.18.

## Work order

- **26.11.18: the per-state text (A), in #286.** Built by #286's builder from the table above. Size S (about half a
  day with the four message files and the specs). No migration.
- **Later: the rule, rate-0 rows not counted (Q2 b), until the first cast vote (Q1 c), by the pause.** Its own PR.
  About B's size plus the pause, M–L (about 2–3 days): the shared rule, the checks under the round's lock, the pause
  and resume around the save (as the jobs that change a round's files do: the round paused, its votes refused
  meanwhile, its earlier Start or Stop kept), the cast-vote reason in place of row 1's and row 4's texts, the guides,
  specs for each state and the negative cases (a cast vote, a criterion mark only, a vote aside, a job, a later round,
  half applied, a vote racing the change). The plan's first estimate for C (a new stale-page guard on the vote path,
  three pages' scripts, a gate benchmark: about 3 more days) is not needed. No migration.

## Tests (for whichever option is chosen)

- `RoundEditStateLoadSpec`: the reason per state (in review; distributed running with rate-0 rows; stopped with
  none cast; one cast vote; a criterion mark only; a vote aside; a job; a later round; half applied).
- `RoundFormRefusalSpec`: a save that changes the rating in each locked state is refused with that state's key, and
  in each open state saves it (with the criteria and worst mark dropped for an unrated type), and a vote cast between
  the form and the save refuses it under the lock.
- `RoundReviewJurorsReapplyPageSpec`: the jurors form after a partial distribution.
- `RoundInfoPageSpec`: the note for every rating type.
- C only: the stale-page refusal on each vote path, and the gate's benchmark.
