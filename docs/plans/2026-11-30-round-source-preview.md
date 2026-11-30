# Preview a source or filter change on a distributed round (R2b)

**Status:** design, decided 2026-11-30, for R2's bullets 2–3 of the
[round-editing parity plan](2026-11-28-round-editing-parity.md); the open questions are at the
end (decided). Line references are to `master` at `083045b1` (#248). "RDH" is
`app/services/distribution/RoundDistributionHandler.scala`.

**Decided (user, 2026-11-30):** a source or filter edit on a distributed round may remove files.
This supersedes D19 of the [two-step plan](2026-11-02-round-images-two-step.md) ("filter edits
after distribution only add files") for distributed rounds. Removal happens only after a preview:
- an unvoted file leaves on confirmation, together with its open tasks;
- a voted file is listed separately and leaves only by an explicit disqualify, with its votes
  kept aside;
- no row is deleted (D16/D16a).

Applying is R4. R2b is the preview only, and generating it changes no membership, settings or
tasks.

## 1. Shape

Every source gets the same preview: all contest files, category, previous rounds and list.

- It runs as a job of a new kind, `round_source_preview`, with its own dedupe key
  (`round_source_preview:round:<id>`), not the round's distribution key.
- It evaluates the proposed settings with the fill's own evaluator and classifies the round's
  current `round_image` rows.
- It never writes `round_image`, `vote`, the round's settings or status, and never freezes
  another round.
- The job row is the preview. `params` hold the proposed settings and the base they were built
  on. At Done, `state` holds the counts, a digest per category and capped id lists.
- A non-list preview needs no migration. A list preview writes a proposed source version, which
  needs V120 (§3).

## 2. Entry, form and display

**Entry.** A distributed round's form today shows neither the source nor editable filters
(`app/views/editRound.scala.html:202`, `noEdit` at :248). Two places get the entry, each showing
the source summary (`snippets/roundSource`) and **Edit source and filters…**:
- that spot in the round form;
- the review page header, next to the source (`RoundReviewController.scala:110`).

Both show it, for distributed rounds only (not distributing, lifecycle `active` or `paused`), to
the users the form and the POST let in: the same extracted admin helper (§6), not `mayEdit` or
`Secured.administersRound`. A round in review keeps Re-apply (`RoundService.reapplyable`, :587).
Finalized and cancelled rounds, and retired contests, are refused.

**Form.** `GET /admin/rounds/:id/source/edit`, admins only.
- The File source fieldset (`editRound.scala.html:208-244`) moves to
  `round/edit/sourceChoice.scala.html`, shared by both pages.
- It is followed by `round/edit/imageFiltering(..., noEdit = false, withPrevious = false)`.
- The form is filled as `roundForm` fills it (`RoundController.scala:144-150`).
- COI, extras and jurors keep their own actions.

**Submit.** `POST /admin/rounds/:id/source/preview`.
- It binds the stored round's data, overlaid by the posted source and filter keys.
- It merges with the same code as re-apply: `RoundService.scala:617-631` is extracted as
  `RoundService.withFilters(stored, edited)`, used by re-apply, the preview and R4.
- It validates exactly as re-apply does: `validSource`, the list checks (`listNotChosen` and
  `unreadable`, defined at `RoundController.scala:715-723`; re-apply refuses with them at :966 and
  :986, and a refused source at :950 as a new round does at :911-912), `previousRounds`,
  `excludedRoundsError`, the category rule, and `checkCut(round, skipDqOf = Some(id))`. A refusal
  is a 400 through `FormRefusal`.
- `cutList` (:277) also accepts a distributed round posted from this page, still checking admin,
  contest and status.

**Preview page.** `/admin/rounds/:id/source/preview/:jobId?show=<category>&page=n` shows:
- the before and after counts;
- the source lineage before and after;
- the settings diff through `RoundChanges.diff` with the settings log's labels;
- a warning naming the rounds that take files from this round or leave its files out:
  `RoundLineage.links(round, rounds).next` for those taking files, plus a new helper
  `RoundLineage.excluders(round, rounds)` for those whose `excludeRounds` holds it, extracted from
  the two copies of that filter (`RoundService.scala:230-231`, RDH:1648-1649). The helper keeps
  their semantics, cancelled rounds included, so the lock and busy checks that use it don't
  change; only the warning leaves cancelled rounds out.
  `RoundController.takenFrom` (:1476) is not enough: it is only a Boolean over previous rounds;
- one tab per category with its count;
- tiles of 30 ids per page, loaded by `ImageJdbc.findByPageIds`;
- for a list, a link to the proposed version's lines on `RoundSourceController.browse`.

## 3. One evaluator, one job

**Evaluator.** RDH's evaluator is opened (`private[distribution]`), not copied: `contextFor`
(:323), `nextWindow` (:1089), `candidates` (:1102), the ranking (:617-636) and the resolve body
(:822-885, `resolveChunk` :439). The context is built in `prepare`, outside a transaction, with
`countOnly = true` and `jobSource = true`.
- `countOnly = true` means no busy or jury checks.
- `jobSource = true` is required, or `listSource` falls back to the current list (:382).
- Category files are read fresh in `prepare`, not from the picker's cache.

**Passes.**
- **Re-apply semantics (D17).** A source edit on a live round is a re-apply, so the preview
  evaluates as a re-apply's fill does, not as "Count new files" (`countNewIn`, :1122-1131, which
  ranks a top-N without `skipDqOf`).
- **Pass A, added.** The fill's own windows, `nextWindow` plus `candidates`. The `notInRound`
  anti-join (:1762) leaves out every file with a row in the round. Round exclusions are in every
  candidate query (:1771). Prior disqualifications are never added, since any row blocks the
  anti-join.
  - Not a top-N: added equals `countNew`.
  - A top-N reads the ranked set, not `candidates`: the Rank phase ranks with
    `skipDqOf = Some(roundId)`, as re-apply's does (:621), and each window of the ranking is read
    through `DistributionSource.imagesIn` (:1947, the same anti-join), as the fill's Distribute
    phase does (:676-677). The slots of the round's disqualified files go to the next ranked files.
    Rank also ranks without `skipDqOf`; the added files found only in the first ranking are
    reported as their own sub-count of added, "replacing disqualified files". So added = `countNew`
    plus those replacements, and with no disqualified file added = `countNew`.
- **Pass B, the round's rows.** A keyset over `round_image` by primary key. Each window is
  checked with `candidates(..., restrictTo = Some(ids))`, as the re-apply scan does (:650-652), or,
  for a top-N, against the ranked set (with `skipDqOf`).
  - **Conflict of interest.** With `excludeCoi`, the filter leaves out the COI accounts' files
    (`ExcludeAuthors`, `DistributeImages.scala:79`; the context's `coi`, RDH:350, 368). The context
    also gets the same filter without the author exclusion (`perImageFilters` with no
    `excludeAuthors`). A failing `in` file that passes it fails only because of the COI filter.
    For a top-N that is a file of a COI account that is in a ranking done without the author
    exclusion (a third ranking in the Rank phase, also with `skipDqOf = Some(roundId)`, only when
    the round has COI accounts).

**Why a job for every source.** Lists must be one, since Commons is read only in jobs. A
50k-file round, a top-N over all previous votes or a Commons category takes seconds (db §5.5a).
One path gives one result shape, one page and one fingerprint. A `round_distribution` mode was
rejected for three reasons:
- it would share the round key and mark the round busy for its excluders (RDH:1633);
- `latestJob`, the review page and `RoundNextStep` would take it for a fill;
- it would freeze previous rounds.

**Phases:** `resolve` (lists only), then `rank` (top-N only), `added`, `members`, Done. Each step
is one window in one short transaction (§5.5b).

**Gate.**
- The POST runs in three steps, never nested:
  1. it validates (§2), writing nothing;
  2. it cancels the round's earlier failed preview, if any, in its own transaction, as Cancel
     does (`JobScheduler.cancelOrRefuse`, which opens its own `DB.localTx`, JobScheduler:313-318;
     called under the round lock it would wait on itself through a second connection until a lock
     wait timeout), deleting its proposed version;
  3. only then it opens the queueing transaction, which locks only the round.
- The queueing transaction refuses, queueing nothing, while a round-key job is active (fill,
  distribute, rebalance, reassign).
- A second preview while one is queued or running shows the running one.
- A POST refused in step 3 may already have cancelled the earlier failed preview in step 2; that
  is the one write a refused POST can leave (§6).
- A fill or rebalance started during a preview is allowed: the digests (§5) make the preview
  stale, not wrong.
- Cancel deletes the job's proposed version (lock order: `job`, `round`, `round_source`). A
  failure keeps it for Retry.
- `onRetry` refuses (`JobScheduler`'s handler refusal, with a message key such as
  `round.source.preview.retry.superseded`, in all four `conf/messages.*` files) when a newer
  preview of the round exists (any source) or, for a list preview, its proposed version is gone.

**Lock order.** The V120 PR updates db practices §7.1:
- "a save and a fill of one round never run together" no longer holds for previews: a preview has
  its own dedupe key, so its version's writes and its `resolve` can run beside a fill of the round;
- the POST's queueing transaction: `round`, then the job insert, then the `round_source` delete
  (an earlier proposed version) and insert;
- Cancel, and the POST's cancel of an earlier failed preview (its own transaction, before the
  queueing one): `job`, `round`, `round_source`;
- `resolve`'s `RoundWrites.lock` (RDH:835) briefly locks the round. It does not block votes,
  which never lock the round (§7.2), but it does block the counts' recompute, which locks the
  round for update.

**List version, V120.** `round_source.preview_job_id BIGINT UNSIGNED NULL`, indexed, with a
foreign key to `job(id)` `ON DELETE CASCADE`.
- The POST transaction enqueues the job and writes the version with its lines `pending`.
- `resolve` reuses R1's code against it, with dispositions from the proposed context. Like R1, it
  inserts shared `images` rows only for new eligible files, under the round lock, and changes no
  membership.
- Three readers add `AND preview_job_id IS NULL`, so fills, "Distribute new files",
  `sourceIsCurrent`, `latestFillJob`, `inputOf` and `failedListCreation` ignore proposed versions:
  - `DistributionSource.currentSource` (RDH:1796);
  - `RoundSourceSnapshot.summaries` (:70-72);
  - the retention query in `RoundSourceSnapshot.write` (:139).
- Retention keeps three applied versions plus at most one proposed version per round; a new
  preview deletes the earlier proposed one.
- R4 promotes a version by clearing `preview_job_id`. Its id is above the base's, so it becomes
  current.
- **Rollback past V120:** an older release reads a proposed version as the round's source. Run
  `DELETE FROM round_source WHERE preview_job_id IS NOT NULL` first. This goes into the roadmap
  and `docs/deployment.md`.

## 4. Categories and SQL

Pass B reads `round_image ri JOIN images i` by `(round_id, page_id > ?)` in windows of at most
5,000. Each row is classified; the first match wins:

| Category | Rule | Default |
|---|---|---|
| Already disqualified | `dq` | stays `dq`; sub-count of those passing the new rules (not for a top-N, where it is always 0: the ranking skips them, `skipDqOf`) |
| Deleted on Commons | `deleted` or `images.deleted_at` | left as is |
| Manually added exceptions | `in` and `added_how` is `list` or `manual` | kept; sub-count no longer matching |
| Unchanged | `in` and passes | – |
| Conflict of interest | `in`, fails only because of the COI filter (§3) | not a removal; links to the round's conflicts page (`RoundConflictsController.page`), since conflicts keep their own action |
| Unvoted removal | `in`, fails, no work recorded | shows its open tasks |
| Voted removal | `in`, fails, work recorded | shows its cast votes |
| Added | pass A | – |
| List lines not found or not eligible | the proposed version's lines | paged by `lineCount` and `linesPage`; browse accepts a proposed version |

**Work recorded** means a cast vote, `vote.rate <> 0`, or a criteria mark. A `vote` row with
`rate = 0` is an open assignment, not work: it is one of the open tasks an unvoted removal shows.
It is checked only for a window's failing ids:
- `vote` rows with `rate <> 0`, grouped by `page_id`, using `vote_round_page_rate_idx`;
- `vote_aside` rows with `rate <> 0`;
- for criteria rounds, a `criteria_rate > 0` on a vote whose `rate` is 0.

These are plain reads. Counts come from the votes, never from `round_image`'s count columns
(§3.7a).

**Counts.** "Before" is the files `in` the round. There are two "after" values:
- voted removals kept: before − unvoted removals + added;
- voted removals disqualified: that, minus the voted removals.

**State per category:** the count, the digest, and the first 2,000 ids in ascending order.
Unchanged keeps only its count and digest. That totals about 130 KB. Beyond the cap the page
says "the first 2,000 of N"; counts are exact.

## 5. Stale-preview protection

At Done, the state carries the fingerprint: round, job, base and proposed source versions, base
and proposed settings hashes, and the digests.
- The settings hash is SHA-256 of one canonical JSON. It is extracted from `enqueueOrFail`'s
  settings (`RoundService.scala:297-319`) plus the source mode and `excludeCoi` (which those
  settings lack, and which changes the COI category), so job params and fingerprint share one
  definition.
- A category digest is `(count, Σh₁(id), Σh₂(id) mod 2⁶⁴)`. It is order- and window-independent.

The classification is a pure accumulator, `SourcePreview.Diff`, which R4's apply reuses.
`SourcePreview.matches` requires the same versions and hashes, and equal digests for unvoted
removals and voted removals; nothing else.
- Added is not compared. Adding is safe, so R4 recomputes it at apply, and the apply page shows
  the new added count.
- A vote after the preview on a file it would remove moves that file between the removal
  categories, so R4 refuses.
- A vote on an unchanged file does not invalidate the preview.

**R4's apply-time precondition.** Matching digests are necessary but not sufficient: a juror's
vote locks only its own `vote` row, never the round (db §7.2; `VoteJdbc.rateIn`, :237 and
:249), so a vote can land between the recheck and the removal. R4 therefore:
- pauses voting in the round while it applies (the parity plan's R4 keeps the round closed to
  jurors while membership is partial);
- in each removing transaction, after the round, locks the affected files' `vote` rows
  `FOR UPDATE` in page order (db §7.1, §7.3), and rechecks `rate <> 0` and `criteria_rate` under
  that lock before it removes a file as unvoted.

`SourcePreview.computeAll(round, proposed)` runs the same steps in one read-only session, as
`countNewIn` does. It is for specs and for R4 only, never for R2b's page: a 50k-row round read in
one session belongs in a job, not a request.

**The page shows "out of date" when any of these holds:**
- a newer preview exists;
- the current source differs from the base;
- the stored settings hash differs;
- a fill was created after the preview: a `round_distribution` job that adds files. A distribute
  and its top-up (mode `distribute`, RDH:233-234) give out files already in the round, so they do
  not;
- the round is no longer distributed (active or paused); a move between active and paused does
  not count.

Votes are rechecked only at apply, and the page says so. The fingerprint needs no migration: job
rows are kept.

## 6. Authorization

| Action | Who | Notes |
|---|---|---|
| Form GET, preview POST | the round's contest admins (a real Admin row, or account reach, CA17) and root | the check of the job's poll, Cancel and Retry (`JobController.adminOf`, :80-81: `contestPermission(User.ADMIN_ROLES, …, accountReach = true)` on `Secured.inContestReal`), extracted to one helper both use, so an admin cannot start a preview they cannot poll or cancel; not `Secured.administersRound`, whose `Secured.inContest` merges a series-derived role in an action that opts in; CSRF; no contest switch on the POST |
| Preview page GET | the review page's `ViewRoles` (admins, organizers read-only, root) | 404 unless the job is a `round_source_preview` of this round in the round's contest |
| Job poll | admins only, as now | an organizer sees a static "being generated" |

**Negative tests:**
- a juror is refused everywhere;
- an organizer gets 403 on the form and the POST, and a page without buttons;
- another contest's admin gets 404, also with a mismatched round/job pair or a
  `round_distribution` job id;
- an inactive membership is refused;
- a series-derived admin without account reach is refused on the form and the POST, as on the job
  poll;
- signed out gets the login page, or 401 as JSON;
- a POST without CSRF gets 403;
- these are refused with nothing written: a round in review, one being created, finalized or
  cancelled, one with an active round-key job, and a second preview while one runs. The one
  exception: a POST refused in the queueing transaction may already have cancelled the round's
  earlier failed preview (§3, Gate), which the spec asserts;
- the GETs write nothing;
- root is allowed.

## 7. History

R2b writes no `RoundChanges` and no `round_image_event`, since nothing changes. Its record is the
job row (creator, proposed settings, base, fingerprint), the version's `checked_by`, and one INFO
line with ids and counts only.

R4 adds a `RoundChanges` path (for example `source_edit`) with the preview's job id, and an event
per disqualification. R4 also chooses the row state for unvoted files that leave, likely `dq` with
its own code.

## 8. Tests

- **Parity, with re-apply as the oracle.** On twin rounds, re-apply on the twin in review adds
  exactly "added" (top-N replacements included) and prunes only `fill` and `new_files` rows
  (`RoundImageJdbc.Prunable`, :466; `filledWindow`, :474). Its pruned set equals the preview's
  unvoted removals minus the `legacy` and `repair` rows, plus the prunable rows of two preview
  categories that are no removal there. Each difference is asserted separately:
  - the `legacy` and `repair` rows: unvoted removals in the preview (decision 1), never pruned by
    re-apply;
  - an `in` row of a prunable origin whose image has `deleted_at` set: re-apply prunes it (its
    candidates and ranking need `deleted_at IS NULL`, RDH:1847, 1877, 2004), while the preview
    puts it under "Deleted on Commons" and leaves it as is;
  - likewise an `in` row of a prunable origin in the "Conflict of interest" category: re-apply
    prunes it, the preview counts it as no removal.

  Run it for each of these:
  - all contest files;
  - category;
  - previous rounds, with and without vote filters;
  - top-N, yes/no and rated;
  - lists.

  Each case has an exclusion, a `dq` file, a `list` extra, a `manual` extra, a `legacy` row that
  passes today's rules, a `deleted` row (status `deleted`), an `in` row whose image has
  `deleted_at` set, and, with `excludeCoi`, a file of a COI account. A no-op preview gives no
  removals and added = `countNew` plus the D17 replacements; with no disqualified file, added =
  `countNew`.
- **A failing legacy row.** A separate case: a `legacy` row that fails today's rules is an unvoted
  removal even in a no-op preview (decision 1).
- **Untouched.** Snapshot before and after: `round_image`, votes, `vote_aside`, the round row,
  previous rounds' freeze flags, the current source, `RoundChanges`, round-key jobs. A list
  preview's version is never current: "Distribute new files" still fills from the old one.
- **R4's stale case, prepared.** A vote on an unvoted removal after the preview makes `matches`
  false; a vote on an unchanged file keeps it true; so does a new file of the source (added is
  not compared). A distribute or top-up job, or a move between active and paused, does not mark
  the page out of date; a fill does.
- **Performance.** `EXPLAIN` pass B and the vote lookup on the Gatling fixture, and record a
  50k-file preview's time here.
- **Browser and docs.** A browser story and a screenshot. Messages in all four files. Update
  `docs/user/round-review.md` and `round-files.md`.

## 9. Split

R2b is M overall.

| PR | Contents | Share | Migration |
|---|---|---|---|
| 1 | The evaluator opened; `withFilters` and the settings hash; the preview job with `Diff` and `Fingerprint` for non-list sources; parity, untouched and fingerprint specs | ~35% | none |
| 1 or 2 | The UI: `sourceChoice`, edit page, POST, preview page, `cutList`, messages, docs, authorization specs, browser story | ~35% | none |
| 2 | List previews: V120, the three reader filters, the shared resolve, browse of a proposed version, Cancel cleanup, rollback notes, list specs | ~30% | V120 |

## Decisions (user, 2026-11-30)

1. **Old rounds' rows are judged too.** `legacy` and `repair` rows (every round from before V84)
   are checked against the new rules like any other row and can leave, marked as older rows in
   the lists.
2. **The entry stays hidden until R4.** R2b ships without the **Edit source and filters…** link
   (behind a flag or simply not linked); the link appears in the release that can apply the
   change, so admins never meet a preview they cannot act on. Specs reach the routes directly.
   *As built:* R4 A2 (`feature/round-membership-apply-form`) adds the link on the round form and the review page,
   with the apply form on the preview page.

Taken as defaults unless the maintainer says otherwise:
- organizers view previews read-only (D20);
- 2,000 listed ids per category, with exact counts;
- list previews write a proposed version (V120) rather than looking the list up again at apply;
- partly rated criteria votes count as voted;
- no preview while a round-key job runs;
- the preview uses re-apply semantics (D17), since a source edit is a re-apply on a live round: in
  a top-N, the slots of disqualified files are refilled by the next ranked files, and those
  refills are their own sub-count of added, "replacing disqualified files" (§3). "Count new files"
  ranks without skipping them, so for a top-N with disqualified files the preview's added exceeds
  `countNew` by those replacements.
