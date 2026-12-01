# Apply a previewed source or filter change to a distributed round (R4 PR A1)

**Status:** design, from the design review of 2026-11-30, for R4's first bullet of the
[round-editing parity plan](2026-11-28-round-editing-parity.md). It applies a preview of
[R2b](2026-11-30-round-source-preview.md) (§5, §7 and "R4's apply-time precondition" there) under the
rules of the [two-step plan](2026-11-02-round-images-two-step.md) (D16, D16a, D17, D20, P3-4). A1 is
unlinked: the service entry exists and the specs call it; A2 adds the POST and the link, PR B the
manual disqualify and requalify. Line references are to `master` at `6d7c6cb8` (#255). "RDH" is
`app/services/distribution/RoundDistributionHandler.scala`.

**Decided (maintainer, 2026-11-30):**

1. Pause, restore, Retry and Cancel as in §4: the round returns to active or stopped as it was, and
   a newer start or stop made meanwhile wins.
2. **Cancel only before the settings are saved; a full undo to the previous round state is planned
   for later** ("we can plan an undo for later"). After `commit` the job can only finish, or, after a
   failure, be retried at its cursor. The undo is described in §8 as planned, not built.
3. **Requalifying a file that no longer matches the round's source or filters is refused**, with no
   "keep as an exception" override: the admin changes the filters first, through Edit source and
   filters. With the date rule, conflicts of interest and files deleted on Commons (hard blocks
   already), every rule failure refuses a requalify (PR B).
4. **Files a source change removed (`dq_code = 'source'`) stay out** when a later change would take
   them again. The preview counts them apart (as built: the `dq_passing` sub-count, "N removed
   earlier would match again"); they come back only on request, through the `dq` tab's "Put back
   the files change N removed" (PR B), which also reverts a mistaken change.
5. **Root's Abandon** (maintainer, 2026-11-30): a `round_membership` job failed after `commit` whose Retry is not
   possible (the round no longer editable, its source or settings changed since, or its count check failed) can be
   ended by root alone, as Cancelled: the change stays partly applied, the files it removed stay `dq` (`source`) with
   their votes aside (PR B's "Put back the files change N removed" brings them back), and a change log entry with
   path `source_edit_abandoned` and root's reason records it. Admins keep "Cancel only before the change is saved".
6. **Out of date is its own outcome** (maintainer, 2026-11-30, F20 of the workflow review): an apply that finds
   at `commit` (or `pause`) that the preview no longer matches ends as "out of date", not as a failed job:
   nothing is changed, the round is reopened (or left stopped) as it was, the page says the round changed since
   the preview and offers only **Preview again** (no Retry), and votes cast since the preview count as a stale
   reason.

## 1. Job kind `round_membership`

- **Actions:** `params.action`: `source_edit` (A1); `disqualify` and `requalify` (PR B, later). The
  handler's phases are named per action so that B adds its own without changing A1's.
- **Dedupe key:** the round's existing key, `RoundDistributionHandler.dedupeKey` (RDH:1590), as
  `round_rebalance` uses it, so it never runs beside a fill, distribute, rebalance or reassign of the
  round. `priority = true` (it holds the round paused) and `jobs.concurrency.round_membership = 1`.
- **Why not a `round_distribution` mode:** many readers take that kind's latest job as "the fill":
  `RoundService.latestJob` (:888), `distributionJob` (:295), `distributeNewFiles` (:318),
  `RoundNextStep`, and `SourcePreview.staleness` (:305).
- **Readers of the rebalance kind widened** to `{round_rebalance, round_membership}`:
  `Round.pausedCond` (`Round.scala`:614), `RoundFreezes.FreezingKinds` (:19),
  `RoundDistributionHandler.requireNoPreviousRebalance` (RDH:1927), `RoundStartBlock.latestJobs`
  (:108), `views/rounds.scala.html` (:149), `RoundFormWait` (:49) and
  `AccountRetirement.RoundJobKinds` (:84).
- **Paused texts:** `round.paused.text` and `vote.error.paused` say the round is "being updated"
  instead of "being reassigned", in all four messages files.

## 2. The service entry (A2's POST calls it; A1 has no route)

`RoundMembershipService.applySourceEdit(user, roundId, previewJobId, voted, reason)`, `voted` one of
`keep` and `disqualify`. `voted` is required when the preview has voted removals; `reason` is
required, trimmed, 1 to 255 characters, stored as the change log's comment and never logged.

One transaction locks the round, its previous rounds, the rounds it leaves out and the rounds
leaving it out, in id order, as `RoundService.enqueueOrFail` does (:208). Each refusal is a keyed
result with nothing written:

- the job is a Done `round_source_preview` of this round in its contest;
- `SourcePreview.staleness` is empty;
- `SourcePreview.editable` holds and the contest is not retired;
- no round-key job of the round is active;
- no round taking files from this one (`RoundLineage.links(..).next`, :306) and no excluder (:320)
  has an active round-key job;
- `requireNoPreviousRebalance`;
- if files are added, `DistributeImages.checkJury`.

Then it enqueues the job and logs one INFO line with ids and counts only.

## 3. Phases

Each step is one window in one short transaction; the lock order is `job`, then the round(s) by id,
then the rest (§7).

- **`uploads`:** R3a's lookup of the first uploads not checked yet (`uploadsToCheck`, RDH:2106, in
  `prepare`; `FirstUploadIntake.write` in the step, as RDH's `uploads` phase at :1070). The round is
  not paused yet. If every batch fails, the job fails with `job.error.first.uploads`, retryable.
- **`pause`:** locks the round and checks the refusals of §2 again; `Round.freeze(roundId +:
  previousIds)`, recorded in `state.frozen`; the invariants baseline
  (`RoundRebalanceHandler.baseline`); `inBefore`; and **the before-state a later undo needs**: the
  round's filter settings as stored and the current source version id.
- **`rank` and `members` (the recheck):** the preview's own steps, run while the round is frozen;
  pass A (added) is skipped. The classification of `RoundSourcePreviewHandler.advance` (:135, Members
  :179) is extracted into `classifyWindow`, shared by the preview, the recheck and `remove`.
  `computeAll` stays, for specs only.
- **`commit`, one transaction:**
  1. `SourcePreview.matches(preview.fingerprint, recheck)`; if false the job ends out of date (decision 6, As
     built A2), nothing changed.
  2. `Round.updateFilters` (:577) with `SourcePreview.proposedOf`.
  3. The source. A list's proposed version is promoted, `UPDATE round_source SET preview_job_id =
     NULL WHERE preview_job_id = :previewJob`; any other source is written with
     `RoundSourceSnapshot.write(.., mode, None)`. Applied-version retention does **not** run here but
     at Done, so the base version still exists for a later undo.
  4. The change log entry: kind `round_filters_reapplied`, path `source_edit`, through an extended
     `RoundChanges.logged` (:216) with detail `{job, preview, counts: {before, unvoted, voted,
     votedChoice, addedPreviewed, votedCast}}` and the reason as its comment.
  5. The first `remove` window.
- **`remove`:** keyset windows over `round_image` (`RoundImageJdbc.previewWindow`, :507), classified
  against the stored settings; a top N's ranked list is kept in the state. For each failing `in` row
  that is not a manually added exception nor a conflict-of-interest file:
  - its `vote` rows are locked `ORDER BY page_id, id FOR UPDATE` and `VoteJdbc.workRecorded` (:282)
    is computed again under the lock;
  - no work recorded: the file leaves;
  - work recorded: with `voted = keep` it stays `in`; with `voted = disqualify` it leaves, its votes
    set aside;
  - a vote that lands after the recheck is never lost, and is counted as "voted after the check": a file with no
    work at `commit` (`state.unvotedAtCommit`) that has some under the lock got its first vote since, and stays `in`
    whatever the voted choice (decision Q1 of the review, 2026-11-30); the job's result lists such files
    (`state.votedAfter`). With the airtight pause (G10) that can only happen while the round is open again after a
    failure, before a Retry;
  - a member whose first upload is still not checked after `uploads` is never removed ("upload time
    not checked: kept").
- **What "leaves" means:** `ImageJdbc.moveVotesAsideInRound`, then `RoundImageJdbc.disqualify`
  (:295) with a new `DqCode.Source = "source"` (`DqCode`, :53) and `dq_detail = "job <id>"`, then a
  `round_image_event` with code `source`: the sequence of `RoundConflicts.disqualifyLocked` (:156).
  Rate-0 open tasks move to `vote_aside` (D16a); nothing is deleted.
- **`verify`:** `COUNT(dq_code = 'source' AND dq_detail = 'job <id>') = state.left`, and no new
  violation of invariants 1–3. Then the deferred applied-version retention, then
  `Round.release(frozen, close = false)`, then Done.
  - The follow-up is "Distribute new files": a `round_distribution` fill with `distributeAfter`,
    origin `new_files`, pinned to the new source version. Its previous rounds' freeze is handed over
    in `onFollowUpQueued`, as `endFill` does (RDH:1155).
  - It ranks with `skipDqOf`: RDH's Rank (:741) gets a `skipDq` parameter, so the additions match
    the preview's "replacing disqualified files" (D17).

## 4. Pause, restore, Retry and Cancel (decided, maintainer, 2026-11-30)

- `Round.freeze` and `Round.release` keep `active_before_freeze`. On success, failure, Cancel and
  Retry the round returns to active or stopped as it was; if someone starts or stops it meanwhile
  (`setActiveGuarded`), that newer choice wins.
- A restart (lease takeover) keeps the freeze and resumes from `state`. A job given up after its
  attempts whose cleanup failed shows as left frozen, and root releases it.
- **Retry:** before `commit`, from `pause` with a full recheck, refused once a newer preview exists
  or the round is no longer editable; after `commit`, from `remove` at the saved cursor.
- **Cancel only before `commit`.** Nothing has changed then apart from the upload facts, which are
  facts about Commons files and stay; Cancel releases the freeze to the original state.
- **After `commit` there is no Cancel.** `onCancelled` refuses it with
  `JobScheduler.CancelRefusal("round.membership.cancel.committed")` ("the change is saved; it can
  only finish"), and the job UI hides Cancel: the handler's `details` carry `cancellable: false`,
  which `job-status.js` reads, and the pages that render the job's status pass `cancellable` from
  its state. The job can only finish, or, after a failure, be retried from `remove` at its cursor.
- After Done there is no Cancel either; a change is undone by a new preview and apply, or by PR B's
  "Put back the files change N removed".

## 5. Preview changes in A1

- `SourcePreview` gets a `votedCast` accumulator (cast votes of the voted removals, for the counts).
- A category "upload time not checked: kept", for members whose first upload is unknown under a date
  rule.
- An `uploads` phase in the preview job too, so the preview and the apply see the same facts. #255's
  `State.unchecked` is reconciled with it (the counts of candidates left out as not checked stay).

## 6. Migrations

None, so V122 stays free: `round_image.dq_code` is VARCHAR(16) with no CHECK (V84),
`round_image_event.code` has no CHECK (V88), `job.kind` has none (V60), and the change log's paths
are JSON with the reused kinds passing `contest_change_kind_chk`.

## 7. Lock order

db practices §7.1 gets the commit step's order: `job` → the round(s) by id → `round_source` →
`contest_change` → `vote` → `criteria_rate` → `vote_aside` → `round_image` → `round_image_event`.
A `remove` window takes `job` → the round(s) → `images` (the window's files, page order) → `vote` →
`criteria_rate` → `vote_aside` → `round_image` → `round_image_event`, as `RoundConflicts`'
disqualification does.

## 8. Planned: undo (later)

*Planned, not built (maintainer, 2026-11-30).* A1 keeps what makes it cheap: the before-state in the
job's state (the stored filter settings and the base source version id) and applied-version
retention deferred to Done. The undo, as a Cancel after `commit` or as its own action, would run as
phases inside the job, not in the request:

1. requalify every row this job disqualified (`dq_code = 'source' AND dq_detail = 'job <id>'`),
   reusing the body of `RoundConflicts.requalify` (:216): `ImageJdbc.lockFiles`,
   `moveVotesBackInRound`, `RoundImageJdbc.requalifyRows` (:197), so votes, rates, `criteria_rate`
   and rate-0 assignments come back;
2. restore the before-state filter settings with `Round.updateFilters`;
3. restore the source: a promoted list version gets `preview_job_id` set back to the preview job, so
   the base version is current again; a non-list source writes the base mode back, or the stored
   before-version becomes current again (`currentSource` returns the base);
4. write a change log entry, path `source_edit_undone`, linked to the job;
5. release the freeze to the original state;
6. end Cancelled, with the note "the change was undone".

It must be idempotent and resumable (a crash mid-undo resumes it). `JobScheduler.cancelOrRefuse`
runs `onCancelled` in one transaction, so the undo would be "Cancel requested → the job runs undo
phases → Cancelled". Its spec: Cancel after `commit` and one `remove` window leaves settings, source,
membership, votes, aside rows and criteria marks exactly as before, the round's active state
restored, and both change log entries.

## 9. Tests (A1)

`RoundMembershipHandlerSpec`, with hooks as in the rebalance handler:

- **Parity:** the apply's removals equal the preview's unvoted removals, plus its voted ones with
  `disqualify`.
- **Follow-up:** `imagesAdded` equals the preview's added, the D17 replacements included.
- **A vote after the preview:** `commit` refuses, nothing changes, and the round is restored to
  active, and in a second case to stopped.
- **A vote racing a `remove` window** (a hook between the plain read and the lock): kept with
  `keep`, set aside with `disqualify`, never lost.
- **An already-disqualified extra** stays `dq`.
- **A later round S:** S's rows, votes and aside rows are untouched; the apply is refused while S has
  a job; S's fill is refused while the apply runs; S's next "Distribute new files" skips R's
  disqualified files.
- **Interrupted job:** a hook throws in `remove` window 2: on failure the round is released, and
  Retry finishes with the own-row count, invariants 1–3, the `RoundCounts` recount and
  `in = before − left`; a lease takeover resumes frozen.
- **Cancel:** before `commit` it restores everything (settings, source, membership, the round's
  active state); after `commit` it is refused and the job finishes.
- **Pause:** a juror gets `round_paused` and the paused page, not 403, while the job runs.
- **Upload dates:** an unchecked member is kept.
- **List versions:** promotion makes the version current, retention keeps three at Done, and
  "Distribute new files" uses the new list (after #256).

Specs to run: `security.*` (`SeriesReachGuardSpec` if callers change), `RoundDistributionJobSpec`,
the rebalance specs, `SourcePreviewSpec` and `RoundSourcePreviewSpec`.

## As built (A1, `feature/round-membership-apply`)

- **Job and service:** `services.distribution.RoundMembershipHandler` (kind `round_membership`, the round's
  dedupe key, `priority`, `jobs.concurrency.round_membership = 1`) and `RoundMembershipService.applySourceEdit`
  (no route). `RoundRebalanceHandler.PausingKinds` (rebalance and membership) is what the readers of §1 read.
- **Phases** as §3. The recheck runs `RoundSourcePreviewHandler.advance` from `rank`; `classifyWindow` (and its
  `Classified`) is shared by the preview's `members`, the recheck and `remove`. A window's failing files are
  share-locked in `images`, then their `vote` rows locked `FOR UPDATE` by page and id, and
  `VoteJdbc.workRecorded` is read again under the lock.
- **Freeze:** `pause` freezes the round and the previous rounds of the *proposed* settings (those the recheck
  reads); a Retry after `commit` freezes the round and its stored previous rounds (the same, once saved).
- **Removals tied to the recheck (review of #257):** `state.removals` keeps every `unvoted` and `voted` file of
  the recheck, delta-encoded in base 36 (`Removals`, a few hundred KB for tens of thousands of files); `remove`
  acts only on a window's failing files in that set, so a run after a Retry or a lease takeover, which reads the
  categories, conflicts of interest and previous rounds' votes again, never removes a file the admin didn't
  preview. `commit` checks again, under the round's lock, that the round is editable.
- **Half applied (review of #257):** a Retry after `commit` is refused (`round.membership.retry.changed`) unless the
  round is editable, its current source is the version the job wrote and its settings hash is the preview's
  proposed one. While the round's latest `round_membership` job is failed after `commit`, a new apply, a source
  preview and "Distribute new files" are refused with `round.membership.half.applied`
  (`RoundMembershipHandler.halfApplied`, `requireNotHalfApplied`).
- **Abandon (decision 5):** `RoundMembershipService.abandon`, `POST /admin/jobs/:id/abandon`
  (`RoundMembershipJobController`, root only, CSRF, a reason, logged with ids), offered to root beside such a job on
  the Rounds page; refused while `RoundMembershipHandler.retryPossible` holds, unless the failure would repeat
  (`RoundMembershipHandler.lastResort`, by the failure's key, not the phase it stopped in: its final check failed
  (`job.error.membership.verify` or the invariants' keys), its attempts exhausted, or a step crashed again after a
  Retry following `commit`, counted in `state.retriesAfterCommit`: a single crash is usually finished by a Retry,
  so root tries Retry first, as the Abandon form says). It prunes the
  source versions past the three kept, as Done would have. The
  job's state records `abandonedBy`. While a change is half applied the round form refuses only what its Retry reads
  (decision Q2 of the review, 2026-11-30): a re-apply; a save changing "Leave out conflicts of interest" (the
  checkbox shown locked) or the score rule of a round whose files a half-applied round takes (that round's settings
  hash reads it: `RoundLineage.links(..).next`), each refused as a whole with a key naming the field
  (`round.half.applied.coi`, `.score.rule`); "Distribute new files" and a pasted list after a save, refused by the
  saved form ("Round N is saved. Its new files weren't distributed:"); the conflicts page's Disqualify and
  Requalify (`RoundConflicts.Outcome.HalfApplied`), which its Retry would undo. The name, rating, track,
  directions, coordinator note and deadline save normally. The
  change log reads such entries by their path: "source and filters changed", "change of files abandoned"
  (`RoundChangeText.headKey`, `logKey`).
- **Rounds it leaves out:** the refusals also check that no round in `excludeRounds` (stored or proposed) is
  being distributed (`round.membership.refused.excluded.busy`).
- **Upload not checked:** a member is kept as "upload time not checked" only if it passes every other rule, the
  date rule taken as passed (`eligibleFilter(.., unknownPasses = true)`; a top N's `rankedUnknownPass`); one
  failing another rule is an ordinary removal.
- **Voted choice:** forced to `keep` when the preview has no voted removal.
- **Lists (after #256, V120):** the preview's phases are `resolve`, `uploads`, `rank`, `added`, `members`
  (`computeAll` from `resolve`, its `uploads` taken as done: it looks nothing up). `commit` promotes the preview's
  proposed version (`RoundSourceSnapshot.proposedOf`, then `promote`) and inserts the shared `images` rows a fill
  needs that the preview kept in its version only (its files of unknown first upload,
  `RoundSourceSnapshot.insertSharedRows`); the `uploads` step records a list version's `unknown` files from Commons'
  answer when they have no shared row. Retention at Done (`RoundSourceSnapshot.retain`) counts and deletes applied
  versions only (`preview_job_id IS NULL`).
- **Before-state:** `state.before` (the stored filters as `SourcePreview.filtersJson`, "Leave out conflicts of
  interest", the base source version and mode), written by the first `pause`. Retention:
  `RoundSourceSnapshot.write(.., retain = false)` at `commit`, `RoundSourceSnapshot.retain` at Done; a list is
  promoted by `RoundSourceSnapshot.promote` (V120, after #256).
- **Change log:** `RoundChanges.Path.SourceEdit`; `RoundChanges.logged`/`record` take `extra` (written even with no
  setting changed) and `comment` (the reason).
- **Cancel:** `onCancelled` throws `CancelRefusal("round.membership.cancel.committed")` once committed; the status
  JSON's `details.cancellable` and `RoundMembershipHandler.cancellable(job)` (the Rounds page) hide the button.
- **Follow-up:** `RoundDistributionHandler.sourceEditFollowUp` (a fill with `distributeAfter`, `skipDq`, pinned to
  the new version; its previous rounds frozen in `onFollowUpQueued`), queued when the preview added files or left
  some out as not checked yet; the service checks the jury in the same case.
- **Preview (§5):** an `uploads` phase (`RoundDistributionHandler.uploadChunk` / `writeUploads`, shared with the
  fill; the round's own `in` files not checked yet are looked up too, `DistributionSource.membersToCheck`), the
  category `unchecked` ("Kept: upload time not checked", a tab), and `State.votedCast`. `computeAll` starts at
  `rank` (no lookup in a read-only session).
- **Changelog:** `changes/unreleased/feature-round-membership-apply.md` (the paused text).
- **Messages:** `round.membership.*`, `round.source.apply.stale`, `job.error.membership.*`, `coi.code.source`,
  `round.source.preview.tab.unchecked`, `round.source.preview.about.unchecked`; the paused texts say "being
  updated"; `error.previous.round.rebalancing` names a change of files too. The refusal keys a job can fail with
  are in `JobError.RefusalKeys`.

## As built (A2, `feature/round-membership-apply-form`)

- **POST** `/admin/rounds/:id/source/apply/:jobId` (`RoundSourcePreviewController.applyChange`): the preview POST's
  gate (`withAdminRound`: `Secured.realAdminOf` and other jurors' votes visible; an organizer 403, a juror of the open
  round and anyone else 404), the job a preview of the round in its contest (404), CSRF. `reason` (trimmed, 1 to 255)
  and `voted` (required with voted removals) are checked first (400), then `RoundMembershipService.applySourceEdit`
  (its refusals 409; the reason and the choice 400). A refusal renders the preview page with its message, logged as
  `form_refused` (form `round_source_apply`, its key and field only). Success redirects to the preview page.
- **The preview page** (`round/applyForm`): to those who may apply (`RoundSourcePreviewController.mayEditSource`),
  while the preview is done and current and no apply of it holds (one cancelled doesn't): the counts (added,
  unvoted, voted with `votedCast`, unchanged, COI, exceptions, unchecked), §5's warnings (`RoundLineage.links(..).next`,
  `excluders`, the results), the voted files' choice (radios, none checked, `required`) and the reason
  (`maxlength` 255), posted once. Out of date: "Preview again", a form posting the preview's own filters
  (`againFields`) to the preview POST. Once applied: the apply's job (status, Retry and Cancel as
  `RoundMembershipHandler.cancellable`; organizers its state), then its counts, the files voted after the check
  and its "Distribute new files" job.
- **The link** "Edit source and filters…" (`RoundSourcePreviewController.sourceEditOffered`: `SourcePreview.editable`,
  the contest not retired, `mayEditSource`) beside the source on the round form (`RoundFormState.source`) and the
  review page, with the help link `edit-source`. The review page's "latest change of source and filters" line
  (`latestChange`: the round's latest apply's preview, else its latest done preview) for viewers who see other
  jurors' votes: organizers open the preview read only there.
- **Guide:** round-files.md "Changing the files of a running round" (`a-edit-source`, `a-apply-source`,
  `a-apply-voted`, `a-apply-reason`); round-review.md, round-create.md and statistics.md link it.
- **List previews (after #256):** the apply takes a list preview as any other (A1's service and job promote its
  proposed version); "Preview again" posts the preview's id (`againPreview`), not its lines: the POST reads the
  proposed version's lines on the server (`RoundSourceSnapshot.versionInput`, a preview of the same round in its
  contest only), so a list longer than the form may be (#258's limit) previews again too; it is not offered once a
  newer preview replaced that version (a POST naming it is refused with `round.source.preview.again.replaced`). A
  refused Preview again of a list preview (another preview running, the round busy, a cut inside a tie, Commons
  unavailable, a cut inside a tie, the settings refused) shows that preview's page again with the refusal
  (`round-source-preview-again-error`) and "Edit source and filters…" beside it, never the form, which couldn't
  carry a long list back (`RoundSourcePreviewController.Again`); its "Preview again" stays only for a refusal that
  passes by itself (`AgainRetryKeys`). A POST naming a list preview that was applied (its version promoted) says so
  (`round.source.preview.again.applied`) instead of "replaced". A half-applied round refuses the apply
  (`round.membership.half.applied`, A1's service), shown on the preview page.
- **Review of #262:** an abandoned apply shows as such on the review page's line and holds the preview (no form
  again); the form is held back, with the half-applied message, while the round's latest source edit is half
  applied; the apply and the review page's line find their job by its params (`JobJdbc.latestOfSubjectForPreview`,
  `latestOfSubjectWithAction`), so a later action of the kind (PR B) never hides it; the reason shows in the
  round's change list on the statistics page (`RoundChangeText.reason`, `source_edit` and `source_edit_abandoned`
  entries, as plain text, to those who see that list).
- **Out of date (decision 6, F20 of the workflow review):** `pause` (its refusal `round.source.apply.stale`, from
  `SourcePreview.staleness`) and `commit` (the recheck's fingerprint no longer matching, checked before its first
  write) end the job through `RoundMembershipHandler.endOutOfDate`: the rounds it froze released as they were
  (`Round.release`), a change log entry (kind `round_filters_reapplied`, path `source_edit_out_of_date`, detail
  `{job, preview, outOfDate}`, the admin's reason as its comment; `RoundChangeText.headKey` gives it its own line,
  `round.change.source.edit.out.of.date`), and **Done** with `state.outOfDate`, what changed as `SourcePreview.Stale`
  keys (never empty). Done, not Failed: no Retry (`job.retry.not.failed`), no Cancel, not half applied
  (`halfApplied` reads failed jobs only), no follow-up; the job's poll reloads the preview page as for any Done.
  `RoundMembershipHandler.outOfDate(job)` tells it apart; the status JSON's `details.outOfDate` too.
- **What changed:** `SourcePreview.changes(preview, now)` compares the fingerprints: `stale.source` (either version),
  `stale.settings` (either hash), `stale.votes` (the removals' files the same together, moved between "no votes"
  and "voted": the digests are additive, `Digest.plus`), `stale.files` (the removals' files not the same); `commit`
  adds `stale.votes` when a kept unvoted id has work recorded now. `stale.files` when nothing else is known.
- **Votes as a stale reason:** `SourcePreview.staleness` adds `stale.votes` (`SourcePreview.votedSince`: a file of
  the preview's kept "Leaving, no votes" ids, the first 2000, with work recorded now: a cast vote, one set aside, a
  criteria mark), so the page shows the banner and "Preview again" before an apply, the service refuses the apply,
  and `pause` ends out of date. Past the first 2000 such files only the recheck finds a vote. A vote on a kept file
  or on a voted removal is no reason.
- **The page:** an out-of-date apply holds no form and no apply's job controls: its card says
  `round.source.apply.state.out.of.date` (nothing changed, the round as it was), and the "out of date" banner lists
  its recorded reasons with the preview's own ones now, with "Preview again" (`againFields`, the preview's POST:
  `withAdminRound`, CSRF), or "Edit source and filters…" when a list's proposed version is gone (`editAgain`). The
  review page's line says `round.review.source.change.out.of.date`; the Rounds page's jobs column says
  `round.source.apply.state.out.of.date.short` instead of the job's "Done". The upload facts an `uploads` step
  recorded before stay (facts about Commons files, as on Cancel).
- **An applied preview (F21):** the "out of date" banner and "Preview again" show only while no apply of the preview
  holds (running, failed, done or abandoned): its own change wrote the round's source and settings and its
  "Distribute new files" added files, so the job's card says what it did instead.
- **Another account's running preview (F22):** the preview POST (and so "Preview again") shows the viewer's own
  queued or running preview of the round, as before, but refuses one started while another account's runs:
  the form again with `round.source.preview.other.running` (400, `form_refused`), never that account's change
  shown as the viewer's.
- **Half applied, where the admin looks (F23, Q4):** `RoundSourcePreviewController.sourceEditState` (a
  `SourceEditState`) decides what the round form and the review page show beside the source
  (`round/sourceEditNote`): the link, or, while the round's latest source edit is half applied, no link but
  `round.membership.half.applied.state` with the job's number and its failure's reference: Retry it, else ask the
  tool's administrators (Abandon stays root's, Q4; one text for every viewer, so no root check here). The preview page
  says `.here` beside the job's Retry, and `.state` where it holds the form back for another preview's half-applied
  change; the refusals' `round.membership.half.applied` asks the tool's administrators instead of "root".
- **A newer preview after an apply (F24):** `latestChange` gives the latest apply's preview and, when the round's
  latest done preview is newer, that one too (`SourceChange.newer`): the review page links it on a line of its own,
  `round.review.source.change.newer`.
- **The locked Filters (F25):** on the round form of a distributed round whose source the viewer may edit, the
  Filters' lock line says `round.filters.locked.source.edit` (change them with "Edit source and filters…" above)
  instead of `round.filters.locked` (only while waiting for review), which other locked forms keep.
- **An admin who is a juror of the open round (F26, the source link):** `sourceEditState` gives them
  `SourceEditState.Juror`: in place of the link, `round.own.votes.changes` (another admin, or root, changes its source
  and filters and its jurors per file: one sentence with #261's quorum reason, merged when #261 took master in). The rule (own votes only) is unchanged; the quorum link's half is #261's (G2).
- **G1's review:** a job's number goes into the messages as digits (`SourceEditState.HalfApplied.message`: MessageFormat
  would group a `Long`, "12,345", and the admin passes it on to root); a failure without a reference uses the
  `.noref` keys instead of "(reference -)"; the out-of-date apply's "Preview the change again below"
  (`round.source.apply.state.out.of.date.again`, or `.edit` for "Edit source and filters…") only when the banner
  offers it; the locked Filters of a half-applied round, or of an admin who is a juror of the open round, point to the
  note beside the source (`round.filters.locked.source.note`).
- **CodeRabbit's review of #262:** `commit` reads the recheck's removals' work again on every run
  (`changedSinceRecheck`: the removals without work now, as a digest, against the recheck's unvoted digest), so a vote
  written after the recheck's `members` (a request that passed the pause check before `pause`) ends the job out of
  date (Q3, `stale.votes`; a voted removal that lost its work, `stale.files`). Since the airtight pause (#272,
  `Round.voteGate`) no vote is written while the job holds the round frozen, so this read is a safety net; a vote can
  land on a removal only while the round is open again after a failure, before a Retry, and a `remove` window counts
  it as voted after the check (§3) and keeps it whatever the voted choice (decision Q1, G6); the preview keeps the round's filters as it found them
  (`params.baseFilters`, `baseExcludeCoi`) and its page's settings diff starts from them
  (`SourcePreview.baseRoundOf`; older previews: the live round), so an applied preview still shows its change; the
  review page's line falls back to the latest done preview (`SourcePreview.latestDonePreview`), whatever newer one
  runs or failed.
- **After the airtight pause** (`fix/airtight-round-pause`, the maintainer's decision of 2026-12-01: votes and rating
  clears share-lock the round row and recheck it in their transaction, so a job's freeze waits for the votes in
  progress and none lands while the round is frozen; `docs/plans/2026-12-01-airtight-round-pause.md`): the job's own
  rechecks (`changedSinceRecheck`, the outcome check at commit) stay as a safety net; they no longer
  race a vote that passed the pause check before the freeze.
