# Change the jurors per file of a running round, with a preview (R5 PR 1)

**Status:** design, reviewed 2026-11-30, for R5's first bullet of the
[round-editing parity plan](2026-11-28-round-editing-parity.md). It builds on
[R4 A1](2026-11-30-round-membership-apply.md) (#257): its `extra`/`comment` change log entries, its
Cancel-before-commit rule, its half-applied refusal and root's Abandon. Line references are to
`master` at `478c57e4` plus #257. "RRH" is `app/services/distribution/RoundRebalanceHandler.scala`;
"RDH" is `app/services/distribution/RoundDistributionHandler.scala`.

The round's "jurors per file" (N, `round.distribution`) is fixed when a round is created. R5 lets an
admin change it on a running or a stopped round: a preview (a read-only GET, no job) shows what the
change does to the files, the tasks and the scores; the confirm queues a job that changes the stored
N and then trims or fills the open tasks to it. PR 2 adds the full jury page and a juror's replace.

## Decisions (maintainer, 2026-11-30)

- **Q1: a departing juror's cast votes are kept.** There is no withdrawal of cast votes. So **no
  migration**: V122 stays free for R6b.
- **D2: new tasks never go to a file's author**, even in rounds that keep conflict-of-interest
  files. A file may then not reach N; it is reported as "author is a juror". This applies to the
  quorum's fill and to the distribution's top-up tick ("Also give out the waiting files"), and since
  the workflow review's Q6 (maintainer, 2026-11-30) to Add juror, Reassign and the waiting count: a
  file only its author could take is reported as such, not as waiting.
- **Defaults:**
  - N is capped at the number of eligible active jurors;
  - stopped jurors' open tasks count toward a file's coverage;
  - the trim drops stopped jurors' tasks first, then the most loaded jurors';
  - the change is allowed on running and stopped rounds.

## 1. A new action on `round_rebalance`, not `round_membership`

- **Why `round_rebalance`:**
  - it writes only `vote` rows (and their `criteria_rate`): `round_image` membership is untouched;
  - RRH has everything this needs: `lockRun` (:1056), `roundRefusal` (:1085), the reassign's
    delete-unrated-under-lock (`move`, :650-702), `RoundReassign.waitingWindow` (:256) and
    `holders` (:208), and the invariant baseline and its check (`baseline` :915,
    `invariantsFailure` :930);
  - its dedupe key `RoundDistributionHandler.dedupeKey` (RDH:1590), `priority`,
    `jobs.concurrency.round_rebalance = 1` and `PausingKinds` give the paused page, `round_paused`,
    `RoundFreezes`, `requireNoPreviousRebalance` and the Rounds page's job column unchanged.
- **Dispatch on `params.action`:** `add` | `reassign` | `quorum` (and `replace` for PR 2). RRH:289
  dispatches on `from` today; a job without `action` keeps reading as before (`from` means
  reassign, `add` means add).
- **Params:** `{roundId, action: "quorum", from, to, by, shown}`; `shown` is the preview's
  outcome (§4; as built).
- **`QuorumState`:** `phase`, `cursor`, `frozen`, `committed`, `checks` (`VerifyChecks`),
  `ratedBefore`, `added`, `removed`, `above`, `short` (with `shortReasons`), `rescanned`.

## 2. Phases

Each step is one transaction. The lock order is the reassign's: `job` → `round` → `images` (shared,
page order) → `vote` (`FOR UPDATE` by id) → `criteria_rate` → `round_image` (`syncPairs` /
`addVoted`).

1. **`stop`, which also commits.**
   - `lockRun`, then the refusals, in this order:
     - `roundRefusal` (frozen by another job, being set up, retired contest, legacy round);
     - not editable (`RoundMembershipHandler.editable`: finalized or cancelled);
     - held in review: refused, pointing to the jurors form, which already writes N
       (`RoundService` :540);
     - `to == current`;
     - `to` above the eligible active jurors: "add a juror first";
     - half applied (§4).
   - Then:
     - `Round.freeze`; a stopped round stays stopped (`active_before_freeze`);
     - the invariant baseline and `ratedBefore`;
     - `UPDATE round SET distribution` inside `RoundChanges.logged(kind = round_changed, path =
       "quorum", extra = {job, preview counts})`, with #257's `extra`/`comment`;
     - `committed = true`.
2. **`trim`** (rows above N): keyset windows over the round's `in`, not-deleted files with
   `COUNT(vote) > N`.
   - The window's images share-locked, its rows locked `FOR UPDATE` by id, and
     `RoundReassign.unrated` (:123: rate 0, no criterion above 0) read again under the lock.
   - Up to `rows − N` unrated rows per file are deleted: **stopped jurors' rows first, then the
     most loaded jurors'** (by a live load map of unrated rows), the lowest id on a tie. The rate-0
     `criteria_rate` rows go first, then the `vote` rows, then `syncPairs`.
   - The per-step check: the window's rated rows are unchanged, and each file's rows equal its count
     before less what was removed; otherwise the step throws and rolls back.
   - **Rated rows never go.** A file with more rated rows than N keeps them all and counts as
     `above`.
3. **`fill`** (rows below N, or N = 0).
   - RDH's top-up window (:1116) is extracted into a shared `RoundTopUp.window`, used by the
     distribution's top-up tick and by this phase.
   - **Who is eligible for a file:**
     - an active round juror with an active jury membership (`eligibleJuror` :1068), not deleted,
       not in an account join;
     - no row of the file in `vote` **or** `vote_aside` (no duplicates);
     - only `in` files;
     - **never the file's author** (D2), by `CoiMembers.matchOf` (:97) against the juror's wiki
       account, in the quorum's fill **and** the top-up tick.
   - The least loaded first; rows written with `Origin.Manual`.
   - A file that can't reach N stays "waiting for a juror" (`waitingCond` :248) and counts in
     `short`, by reason: not enough eligible jurors, or the author is a juror.
   - **N = 0 means "all eligible jurors"** in both directions:
     - to 0: each eligible active juror gets every `in` file they lack (`toGiveCond` :1197);
     - from 0 to N: an ordinary trim;
     - a stopped juror's rows stay; their unrated ones are reported, to be reassigned.
4. **`verify`:** a rescan from the start, with one extra pass allowed (`rescanned`):
   - no file is short that an eligible juror could take (`waitingTakeable` :290, with the author
     rule);
   - no file has rows above N with a removable unrated row;
   - rated rows ≥ `ratedBefore`, and none deleted;
   - no new violation of invariants 1–3.
   - Then `Round.release`, the counts invalidated, and one INFO line with ids and counts only.

## 3. Cancel, Retry, half applied and Abandon: #257 §4 reused

- **Cancel only before `stop` committed;** afterwards `CancelRefusal("round.quorum.cancel.committed")`,
  and `details.cancellable` false.
- **Retry** resumes at the cursor; it is refused (`round.quorum.retry.changed`) unless the round is
  editable and its `distribution == to`.
- **Half applied:** #257's `RoundMembershipHandler.halfApplied` generalized into a shared
  `RoundJobGate.halfApplied(roundId)`: a source edit **or** a quorum job failed after its commit.
  Callers: the quorum, add and reassign POSTs (new), and the source preview, the source apply and
  "Distribute new files" (existing).
- **Root's Abandon** (`POST /admin/jobs/:id/abandon`) also takes a quorum job whose Retry is refused,
  with change log path `quorum_abandoned`.

## 4. The preview: a read-only GET, computed on request, no job

- One aggregate query in a new `RoundQuorum`: per `in`, not-deleted file, `(rows, rated,
  partlyRated, openStopped)`, grouped by that tuple: a few dozen buckets.
- `CoiMembers.roundFiles` (:136), restricted to files whose author is a juror of the round.
- A pure `RoundQuorum.plan(buckets, from, to, eligible)` gives the figures; the job applies the same
  per-file rule.
- **The page shows:**
  - files by vote rows, before → after;
  - tasks to add and to remove;
  - files above the target, as a histogram by rated count;
  - files that can't reach N, by reason;
  - files set aside, untouched;
  - stopped jurors' open tasks;
  - the rounds created from this one (`RoundLineage.links(..).next`), with a warning that a later
    Sum round's cut picker scales by `p.distribution` (`RoundService` :685, `CutPicker.range` :233);
  - **the effect on score denominators** per `AverageRule.keySql` (:38), the round's own rule
    highlighted:
    - **Rated:** none now; later the denominator is the ratings received;
    - **Assigned:** trimmed files with ≥ 1 rating rise, filled files with ≥ 1 rating fall until
      rated, each counted;
    - **Sum and yes/no:** uneven coverage for the files above and short, counted;
    - a partly rated criteria vote is kept: a row under Assigned, not rated under Rated.
- **Stale previews:** the POST carries `from`, the jury signature (`RoundRebalanceService.signature`)
  and a digest (row count, rated count). If any changed, read under the round's lock, the page is
  shown again with fresh figures (the `JuryChanged` and `preview-confirm.js` pattern).
- **Entry:** in PR 1 the stat table's "Jurors per file: N — Change…" (`roundStatTable.scala.html`
  :32, :70, :165) links the preview. The full jury page is PR 2.

## 5. Authorization

- Every action: `withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true))` plus
  `withAdminRound` (`Secured.administersRound`, `inContest`), as `RoundJurorsController` :32-180.
- The preview is read-only for organizers: the figures only, no button.
- POSTs carry CSRF.
- **Negative tests:** a juror 403, an organizer's POST 403; another contest's admin, and another
  contest's round under one's own contest; a series admin below their start year; an inactive
  membership; signed out; no CSRF 403; the GETs write nothing; a retired contest; finalized or
  cancelled rounds.
- `security.StructuralWritesSpec` lists the new raw `DELETE FROM vote`
  (`RoundRebalanceHandler.scala#quorumTrim`: `lockRun`, then `requireRounds`).

## 6. Tests

`RoundQuorumPlanSpec` (pure), `RoundQuorumJobSpec`, `RoundQuorumAuthorizationSpec`.

1. **2 → 1:** F1 rated by A and B: both kept, counted above; F2 rated by A with B open: B's row
   removed; F3 both open: one removed, the stopped juror's first; F4 a partly rated criteria vote:
   kept; a rating landing before the lock (a `beforeLock` hook): kept; aside rows untouched.
2. **1 → 3:** exactly 3 rows per file, no duplicate (page, juror); a stopped juror's open row
   counts; with conflicts of interest kept, a file authored by juror C reaches 2 and is reported
   "author is a juror"; an inactive membership is reported; N above the jurors is refused; 0 ↔ 2.
3. **Counts and scores:** fixture rounds for Rated, Assigned, Sum, yes/no and criteria; the
   predicted per-rule changes equal the actual `keySql` keys before and after; `RoundCounts.drift`
   empty.
4. **Pause and recovery:** `round_paused` during the job; Cancel while queued changes nothing, and
   after commit is refused; a failure in trim window 2 releases the round as it was, and Retry ends
   equal to an uninterrupted run; the half-applied refusals across all callers; Abandon on a round
   finalized meanwhile; the change log entries; the author rule in the top-up tick.

## As built (PR 1, `feature/round-quorum`)

- **Job:** `RoundRebalanceHandler` dispatches on `RoundRebalanceHandler.actionOf` (`params.action`, else `from` →
  reassign, `add` → add); `fromOf` is None for a quorum job, whose `from` is the old N. The quorum phases are
  `quorumStep` (`stop`, the commit), `quorumTrim`, `quorumFill` and `quorumVerify`; `quorumEnd` (Cancel refused
  once committed) and `quorumRetry` (`RoundRebalanceHandler.quorumRetryPossible`: editable and `distribution == to`).
  The state is `QuorumState` in `app/services/distribution/RoundQuorum.scala`, with `abandonedBy`. Hooks for specs:
  `beforeQuorumLock` (after a trim window's plain read) and `beforeQuorumTrim` (rows locked, before the delete).
- **Trim:** "departed" jurors' unrated rows go first: stopped, or without an active jury membership (not in
  `RoundQuorum.eligibleJurors`), a slight widening of "stopped" so that the preview and the job read one set; then
  the most loaded (a live count of unrated rows), the lowest id. The per-step check compares each file's rows and
  rated rows before and after under the lock.
- **Fill and the top-up:** `RoundTopUp.window` (files waiting for a juror with N > 0, every acted-on file with
  N = 0) and `RoundTopUp.takeable` (the count check, the author rule applied) serve the quorum's `fill`/`verify` and
  the distribution's top-up tick; `RoundReassign.waitingTakeable` is gone. The author is matched by
  stored, normalized author against the jurors' wiki accounts (`RoundQuorum.authors`: account → every juror id
  with it, since one person may hold several juror accounts and `users.wiki_account` isn't unique; review of #261),
  each excluded. A short file's reason is `author` only if the author's accounts would have been enough.
- **Preview:** `RoundQuorum.preview` (the busy and half-applied refusals first, then `RoundQuorum.refusal`),
  `RoundQuorum.buckets` (one aggregate query of `(rows, rated, positive, partly, departed, held, blocked, aside)`;
  `positive` was added so that the Assigned rule's predicted changes equal the rank keys: a file rated only with
  ✗ has no grade and its key stays 0), the pure `RoundQuorum.plan` and `perFile`. `held` is counted from the joined
  vote rows (`COUNT(DISTINCT IF(...))`) plus a small grouped lookup of eligible jurors holding a file only aside
  (also its own column, `aside`: to every juror the summary names the files so held, which don't go to those jurors;
  review of #295);
  `blocked` is a count, `RoundQuorum.blockedCounts` (the author's juror accounts without a row, through
  `CoiMembers.roundFiles`); both enter the query as a `CASE` over short page lists.
- **POST and page:** `RoundQuorumController` (`GET`/`POST /admin/rounds/:id/quorum`), the view
  `round/quorum.scala.html` (a select of 0..max(eligible, N) and `preview-confirm.js`), the queueing
  `RoundRebalanceService.quorum` (stale figures → `JuryChanged`, the page again with `round.quorum.stale`). Stale
  means `from` or the jury signature changed, or the confirmed **outcome** did (`Plan.outcome`: tasks added and
  removed, files above N, files short by reason; computed once, under the round's lock), not any new vote: a rating
  on a running round that changes none of these passes (review of #261; the design's row and rated-row digest
  refused every confirm while jurors voted). The
  preview and the POST answer 404 to a juror of the open round (`GalleryService.othersVotesVisible`, as the source
  preview), since the figures count others' votes. `RoundRebalanceService.juryOf` (the jury as the add page lists
  it) moved to the companion so the preview reads it without a service.
- **Entry:** the stat table's "Jurors per file: N — Change…" (`round-quorum-line`, `round-quorum-link`, a help link
  to `round-jurors.md#a-jurors-per-file`) for the contest's admins and organizers, the link only while
  `RoundQuorum.offered` (read by `RoundController`, passed to the templates) and for a viewer who sees the other
  jurors' votes.
- **Gate:** `RoundJobGate` (`halfApplied`, `refusal`, `requireNotHalfApplied`, `cancellable`, `abandonOffered`)
  replaces the callers of `RoundMembershipHandler.halfApplied`/`requireNotHalfApplied` (the round form, the
  re-apply, the source preview's POST, "Distribute new files", the source apply) and is new in the add, reassign and
  quorum POSTs. The Rounds page reads `RoundJobGate.cancellable` and `abandonOffered`.
- **Abandon:** `RoundMembershipService.abandon` takes a quorum job too (`abandonQuorum`: refused with
  `round.quorum.abandon.retry.possible` while `quorumRetryPossible`, unless its failure would repeat:
  `RoundRebalanceHandler.quorumLastResort`, the source edit's `lastResort` rule with the quorum job's own
  `retriesAfterCommit`, counted by its Retries after the commit); change log path `quorum_abandoned`;
  `RoundMembershipJobController` accepts a quorum job and flashes `round.quorum.abandoned`.
- **Change log:** `RoundChanges.Path.Quorum` and `QuorumAbandoned`, kind `round_changed`, the `distribution`
  field's change shown as any other; `extra` holds the job and the preview's figures.
- **Refusal keys** a job can fail with: `RoundQuorum.RefusalKeys` in `JobError.RefusalKeys`; its own failures are
  `job.error.quorum.verify` and `job.error.quorum.rated`.
- **Review of #261 (CodeRabbit, 2026-11-30):** the half-applied gate reads every failed quorum job of the round
  (`JobJdbc.failedOfSubject`), not only the newest job of its kind; a distribution's queueing (`enqueueOrFail`) and
  its Retry (`RoundDistributionHandler.onRetry`) check it again under the round's lock, under which a failure is
  recorded; a quorum job's poll, Cancel and Retry are refused (404) to a juror of the open round
  (`RoundRebalanceHandler.mayManage`); a fill window gives at most `chunkRows` rows (one file at least, so a window
  of one file may exceed it when that file alone needs more rows); `RoundTopUp.takeable` pages
  through its candidates instead of stopping at a capped list; a Retry after the commit moves `ratedBefore` by what
  the jurors changed while the round was released (`ratedAtEnd`); "verify" reports `above`, `short` and its reasons
  as they are when it ends (`RoundTopUp.shortfall`); its log lines are written after the commit. The first
  distribution of a round still gives a file to its author in rotation where the round keeps conflict-of-interest
  files: outside D2, which names the fill and the top-up tick (a follow-up, "assign around").
- **Group G2 of the round-editing workflow review** (`docs/plans/2026-11-30-round-editing-workflow-review.md`,
  F33–F37 and F26's quorum half; decision Q6, maintainer, 2026-11-30):
  - **Q6, D2 widened:** no juror gets their own file in Add juror and Reassign either. The add's "give" (N = 0),
    "waiting" and "move" leave out the new juror's own files (`RoundReassign.notAuthoredBy` on `toGiveCond`,
    `waitingForCond` and RRH's `movable`, with `RoundReassign.accountOf`: the juror's wiki account normalized as
    stored authors are, matched byte for byte), so the add page's figures and the job agree. A reassign chooses no
    receiver who authored the file (`RoundReassign.takenOrOwn`: `holders` plus the receivers' own files, in the
    job's "move" and "aside" and in its preview); with no other receiver, the file waits.
  - **The waiting count** (Q6): `RoundReassign.waitingSplit` splits the files below N into `waiting` and
    `authorOnly` (every active juror, `User.distributionJurors` as the top-up, who lacks the file is its author;
    `authorOnlyCount` from `RoundQuorum.blockedCounts`). The statistics show the author-only files apart
    (`round.waiting.author`); the round form's "Also give out the N files waiting for a juror" counts only `waiting`,
    and `round.waiting.topup.help` says "never its author". `round.quorum.short` no longer says an author-blocked
    file waits.
  - **F33:** the round form's locked field is named as the setting is everywhere else, **Jurors per file**
    (`file.distribution` relabelled in the four languages, also on the jurors form and the Rounds list), with the
    form's option texts on the quorum page (`each.file.to.all.jurors`; `round.quorum.to.all` is gone). On a round
    where `RoundQuorum.offered`, its help is "Change…" (in a new tab, as the form's other links to pages of their own:
    `RoundCriteriaSpec`'s rule) with the help link (`round/edit/quorumChange.scala.html`,
    `RoundFormState.quorumChange`); the options reach the stored N, which a quorum change may have set to as many as
    the round's jurors.
  - **F26:** an admin who is a juror of the round gets the reason in place of "Change…" on the statistics line
    (`round-quorum-own-juror`) and on the round form. An organizer who is a juror gets nothing (organizers change
    nothing). After master (#262) came in, the quorum's and the source link's reasons are one sentence,
    `round.own.votes.changes` (source and filters, jurors per file); the round form says it once, beside the source,
    and the jurors per file field only when that note doesn't show.
  - **#262 merged in:** its `sourceEditState` and the preview page's held-back form read `RoundJobGate.halfApplied`,
    so a half-applied quorum change hides "Edit source and filters…" too and says so in its own words
    (`round.quorum.half.applied.state`, `.noref`; `SourceEditState.HalfApplied.message` picks the text by the job's
    kind); "Preview again" counts both kinds' refusals as passing (`RoundJobGate.HalfAppliedKeys`).
  - **F35:** "stopped jurors" is "paused jurors and former jurors" (the review's Q10 words), and the hint to use the
    two-arrows button "Reassign files…" is `round.quorum.departed.reassign`, shown only on a running round.
  - **F36:** the page's stale hint is its own `round.quorum.preview.stale` ("The number changed").
  - **F37:** `round.quorum.confirm`, `.queued` and `.done` word the number with a choice pattern (0: all jurors);
    the controller passes the number.
  - **Review of G2:**
    - with every file to every juror (N = 0), a reassign removes the juror's unrated row only where another
      active juror of the round has the file; one no other active juror has (its author among them isn't given
      it) stays with the juror (`RoundReassign.noOtherHolder`, `keptRows`; `ReassignState.kept`, and
      `asideCursor` so the "aside" windows pass the rows kept). The page and the result say how many
      (`round.juror.reassign.all.kept`, `.done.kept`: such a file waits until the juror is started again or a juror
      is added, whom "Add juror…" gives it; with every row kept, `round.juror.reassign.all.none`: the juror is only
      stopped); `round.juror.reassign.all` counts only the rows removed; a repass counts the kept rows afresh;
    - `RoundQuorumController.mayPreview(sessionUser, round)` reads the conflict-of-interest rule as the user in
      the round's own contest (`Secured.inContest`): the preview and POST, the statistics' and the round form's
      "Change…" (`quorumChange`, an `Option[Boolean]` on both templates) all use it, so an admin of two contests
      with the session in the other gets no false juror reason;
    - the add's "give", "waiting" and "move" check the author again on the image rows they share-lock, as
      `RoundTopUp.window` does: a file whose author became the new juror after the plain read isn't given.
  - **CodeRabbit on #261 (858674e8):**
    - `RoundMembershipHandler.halfApplied` reads every failed source edit of the round (`failedOfSubject`), as the
      quorum check does: a newer job that failed or was cancelled before its commit no longer hides an older one
      that saved its change;
    - an add's and a reassign's Retry are refused under the round's lock while a source edit or a quorum change
      is half applied (`refuseWhileHalfApplied`), and the add and reassign pages show that refusal, in the POSTs'
      order;
    - the quorum job's "stop" computes the plan's outcome again under the round's lock and compares it with the
      confirmed one (`params.shown`): votes cast between the POST and "stop" that change it (both open rows of a file
      rated) leave nothing saved and the job failed with `round.quorum.refused.outcome` (show the figures again);
      a vote that changes none of it passes, and the trim's locked rating check still covers later votes;
    - Abandon's last-resort rule reads a recorded failed final check (`verifyFailed`), not the phase: a first crash
      in "verify" falls under the crash-after-Retry rule;
    - the add's and the reassign's `state=done` lines are logged after the commit;
    - a fill to every juror (N = 0) no longer reads the round's open work for each window: every taker gets the
      file, so the order doesn't matter.
- **No migration** (Q1): V122 stays free.
- **Specs:** `RoundQuorumPlanSpec` (pure), `RoundQuorumJobSpec` (the job, the scores against `AverageRule.key`, the
  pause, Cancel, Retry, the half-applied refusals, root's Abandon, the author rule in the top-up tick),
  `RoundQuorumAuthorizationSpec` (A-38; with G2: the page's texts, the statistics' and the round form's "Change…",
  the admin juror's reason, the form refused to an organizer, a juror, another contest's admin, an inactive member
  and signed out); `StructuralWritesSpec` lists `quorumTrim`, `SeriesReachGuardSpec` the controller's opt-ins and
  its `othersVotesVisible`. Q6: `RoundRebalanceJobSpec` (the add's own files with N = 0 and N > 0, the waiting
  split) and `RoundReassignJobSpec` (no receiver gets their own file; with none other it waits).
- **After the airtight pause** (`fix/airtight-round-pause`, the maintainer's decision of 2026-12-01: votes and rating
  clears share-lock the round row and recheck it in their transaction, so a job's freeze waits for the votes in
  progress and none lands while the round is frozen; `docs/plans/2026-12-01-airtight-round-pause.md`): the job's own
  rechecks (the outcome check at "stop", `ratedBefore` in "verify") stay as a safety net; they no longer
  race a vote that passed the pause check before the freeze.
