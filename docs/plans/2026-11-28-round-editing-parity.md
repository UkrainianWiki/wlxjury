# Round sources, editing after distribution, and Montage parity

**Status:** R1 built on `feature/round-file-sources` (V117), in review, for 26.11.18; R2's first item
(directions, coordinator note, deadline; V119) built on `feature/round-directions-deadline`; R3a
(contest upload dates and the round's upload-date rule; V121) built on `feature/round-upload-dates`;
the rest of R2, R3b and R4–R6 proposed. Written 2026-11-28. Baseline: WLX `origin/master` at `994b9cbb`, including the cut picker (#237–238), vote-filter counts (#240), rating choices on the Jurors step (#245) and cut-list and gallery paging fixes (#246–247).

## Why this work

1. **The round's starting set is implicit.** With no previous round selected, file matching starts from all contest files. Including a category narrows those candidates. A pasted list goes through a separate add path that can look up Commons files and generally bypasses the match filters. An organizer cannot use that list as the exclusive starting set on creation. Step 2 catches mistakes before distribution, but the creation form can still start the wrong job.
2. **The current edit form mixes fields with different consequences.** Name, track, scoring and worst mark already have edit paths. Source and filter re-application is limited to pre-distribution review with no votes. Existing add-files, COI and jury operations cover specific changes. A distributed round has no general way to review a changed eligibility rule or change its jurors per file. Rating and criteria changes have guards around votes and downstream use. #245 moved the initial rating choices and kept the existing edit controls.
3. **The contest's upload window cannot be enforced.** Contest year is used as context, and size, resolution, media type and COI rules exist. WLX does not have the first Commons upload timestamp available as a round filter. A capture date or the date a file entered WLX would answer a different question.

WLX baseline: [file selection and add-files semantics](../user/round-files.md), [review and re-apply](../user/round-review.md), [jury actions](../user/round-jurors.md), [rating setup](2026-11-28-round-juror-rating.md), [selection and edit controller](../../app/controllers/RoundController.scala), [fill and assignment jobs](../../app/services/distribution/RoundDistributionHandler.scala).

Montage baseline: [rounds parity refresh, rows 1–26](2026-11-02-montage-rounds-parity.md), the archived [as-built notes, MT-F3.8/F4/F5/F6](https://github.com/UkrainianWiki/wlxjury-archive/blob/ca0aac68/docs/comparison/02-montage.md), the [comparison, F4–F8 and F11](https://github.com/UkrainianWiki/wlxjury-archive/blob/ca0aac68/docs/comparison/03-comparison.md), and the [API investigation, sections 1–4](https://github.com/UkrainianWiki/wlxjury/blob/70f4b316/docs/investigations/2026-11-24-montage-api-compatibility.md). The [Montage coordinator guide](https://commons.wikimedia.org/wiki/Commons:Montage#Manual_for_coordinators) documents category and CSV imports, campaign-date checks and progression. The as-built notes distinguish UI features from API-only actions. Their WLX editing matrix and the November 20 parity refresh predate the baseline above.

| Area | Montage comparison | WLX work now |
|---|---|---|
| Source and import | Explicit category, selected list, CSV/Sheet/gist, or previous-round advance. Category sources can bring in files directly. Checked imports report row outcomes. Import into a paused existing round is exposed by API. | Require an explicit source. Use the current review flow. Add exclusive lists, checked imports, direct category intake and later URL input. |
| Editing after start | Backend edits for name, description, directions, config, deadline and show-stats. The ordinary edit form is disabled while active in the reviewed version. Paused-only quorum and jury operations. Deadline is informational. | Keep existing setting edits. Add directions, deadline, safe membership reconciliation and quorum. Reuse jury actions and make them easier to find. |
| Eligibility and corrections | Campaign window checks the entry's stored upload timestamp. Rules for resolution, file type and uploader. Paused manual disqualification and requalification by API. | Add upload date, MIME and uploader checks. Offer preview and manual correction in the UI, using WLX's vote-preserving history. |
| Progression and accountability | Review, activation, threshold preview, finalize/advance and admin audit. | Review-first, incremental assignment, multi-round inputs, top-N/threshold cuts with tie handling, reachable vote counts, vote timestamps, settings change log and COI history already cover much of this. Add source/provenance and jury events to the existing history. Plan explicit finalization and advance against lineage. |

## Proposed edit rules

| Setting or action | Before distribution | Distributed and active or stopped |
|---|---|---|
| Name, track, directions, coordinator description, informational deadline | Edit on the relevant setup page. | Save directly. Keep current score-rule and worst-mark edits with their existing warnings and historical vote meaning. |
| Source, membership filters and earlier-round cut | Edit and re-apply in review. | Preview the membership diff. Apply under a short pause/freeze. Add newly eligible files, remove unvoted files on confirmation, and show voted files separately for an explicit keep or disqualify decision. Preserve prior disqualifications and independently added exceptions by default. |
| Add files and manual disqualify/requalify | Preview and apply before sending tasks. | Preview additions or the files affected. Apply under the same write gate. Requalifying restores existing votes where appropriate, and assigns newly eligible work at most once. |
| Jury, jurors per file | Choose together on the Jurors step. | Use the current add/reassign operations and a quorum preview. Keep submitted votes. Changing coverage is a separate action from changing the scoring rule. |
| Rating type, rating scale and criteria structure | Use #245 and existing guards. | Keep the existing restrictions. Propose a guarded correction for a distributed round that has never received a vote and has no downstream dependents. Once anyone voted, use a successor/correction round for structural changes. |

Apply file or assignment writes using the shared round dedupe key and existing lock order. Preserve the original active/stopped state across success, failure, retry, cancellation and restart. Refuse stale previews when the round settings, resolved set, changed vote status or relevant dependencies no longer match. Finalized rounds, retired contests and rounds with a job in progress need explicit lifecycle guards. Warn when results or downstream rounds may be affected. Editing a source round must never silently rebuild a later round.

## Delivery order

**Implementation notes, 2026-11-29.** The maintainer requested that checked sources cache the
resolved file information as well as stable Commons IDs. Keep that checked snapshot separate
from the shared current image metadata and pin an immutable source version to each job. Record
eligibility per checked version so a fresh check can reconsider files that were not eligible. The
existing `round_image` membership remains the record of files admitted to the round. Checked
sources should also be browsable as a paged, read-only list before distribution, including
eligible and not eligible files; a saved round's source follows the contest-scoped review
visibility for admins and organizers. Changes remain admin-only.

**Decisions, 2026-11-29.**

1. **Files lost after the check: skip and report** (user, 2026-11-29). A list that changed since it
   was checked is refused before its first fill so the admin checks again; afterwards (retry,
   "Distribute new files", top-up, re-running a fill on an existing round) checked files that are
   deleted on Commons, newly fail a rule or land in an excluded round are left out and listed in the
   job's result. Never fall back to the contest set; a distributed round must never get stuck.
2. **Setup flow: one button, check in step 2** (user, 2026-11-29). The decided flow of the
   [UI-path plan](2026-11-25-ui-path-testing.md) stays: one button, "Save and find matching files",
   and step 2 is where the files are checked before the jurors. No separate Check list,
   confirmation or "Save round with this source" page. Pasting a list and pressing the button saves
   the round; the list is resolved by the job, never on a request thread; step 2 shows the paged,
   read-only list with eligible, not eligible and not found lines. Empty or wholly unresolved lists
   must not open a round.
3. **List scope: both as built** (user, 2026-11-29). A list may name Commons files outside the
   contest's set; the rules are hard blocks with no override (as D8). "Held for review" is named
   "Not eligible".
4. **Release** (user, 2026-11-29): this work goes into 26.11.18, which so carries V117 (and V118
   from the stacked branch); see the roadmap's
   [Before any production deploy of 26.11.18](2026-11-02-roadmap.md#before-any-production-deploy-of-261118).

**As built after the decisions.** Saving a list round writes an immutable source version (one
exception since R3a, V121: a file recorded as `unknown`, its first upload not checked, becomes
`eligible`, `early`, `late` or `no_time` once a later fill learns it): one
`round_source` row and a `round_source_input` row per non-empty line, `unreadable`, `duplicate` (the
title of an earlier line) or `pending`. The round's fill job, pinned to the version, starts with a
`resolve` phase: `prepare` looks the next pending lines up on Commons outside any transaction
(their files, and `titleTargets` for redirects, so that only files a line names are taken), the step
records each line's outcome and each named file's checked information and disposition (eligible or
not) in `round_source_file`, apart from `images`, then the fill takes the eligible files. Retry
resumes at the first pending line. With the check inside the first fill there is no window between
a checked list and its first fill, so decision 1's refusal needs no mechanism of its own: every
later fill of the version leaves out and reports (`DistributionState.pruned.leftOut`, the review
page). A distribute or top-up gives out the files already admitted and checks nothing again.
Re-applying in review writes and resolves a new version; a round keeps its last three versions. A
listed file the tool has marked deleted on Commons is recorded as such (`deleted`), not eligible, so
count and fill agree; only an eligible file gets a shared `images` row. A list round whose creation's fill failed
can be re-applied with a new list. Dropped as no longer needed: drafts (their expiry, per-admin
scoping, cleanup and cap), the source-check endpoint and confirmation page, binding a checked draft
(and its image locks), the checked-settings comparison and "check the list first".

Sizes are relative and provisional. Ship R1 first and start the R3 metadata work alongside it. Ship the upload-window rule once the source evaluator and metadata are ready. R2 metadata fields can proceed independently, while its membership preview uses R1. R4 uses that preview, R5 uses the shared pause/apply rules, and R6 extends the checked-source and lifecycle work.

### R1. Make the source explicit and support a list-only round (M)

- [x] Put **File source** first on **Which files**. Require an affirmative choice and no preselected **All contest files**. Other choices are **Category**, **Previous round(s)** and **File list**. Show all-contest scope and candidate count clearly. Use separate labels for **Filters** and **Add extra files**. Put vote filters and the cut under Previous round(s), and keep the other existing filters available when applicable.
- [x] Wire the choice through `EditRound`, `RoundController`, `RoundService` and the distribution job payload. A list source resolves its own unique Commons files, then runs the applicable eligibility checks. It must never fall back to the contest set, including on an empty list, a partial failure, re-apply, retry or “Distribute new files.” Keep explicit extras as a separate, labelled operation. Preserve the existing extra-file policy until the exception rules in R3 are decided.
- [x] For the first category slice, label the scope **Category within contest files** and keep current inclusion/exclusion/AND/OR behavior. Add direct Commons-category intake in R6. Preserve multi-round inputs, vote scopes, top-N/score cuts, tie handling, lineage and round exclusions. Keep the source summary and counts visible in review and on the rounds page.
- [x] Store the chosen source and job settings explicitly. Keep a legacy source mode for existing rounds and queued jobs, preserving both effective membership and previous-round/category combinations. Recover only provenance the data establishes. Store new list selections and provenance separately from transient form text so a job retry uses the same checked selection.

*As built (the review of 2026-11-29):* each choice's own fields sit under it, shown only while it is
chosen (a stylesheet rule, no script needed; `round-source.js` also disables the hidden ones, but
never a list box with text, so a typed list reaches the server's refusal instead of being dropped): the
previous rounds with their vote filters and the cut under Previous round(s), the list under File list;
the other filters under **Filters**, the extras under **Add extra files**. A new round is refused
without a source, a pasted list with another source (a re-apply's saved list, which its form shows,
is taken as the saved one: the round switches to the other source), and All contest files with a
category it only takes files from. Counts: All contest files shows the contest's count; Previous round(s) shows the cut
list's count of files that can be taken (it exists); Category within contest files shows none, since
its count needs the category's files from Commons. The review and rounds pages show every round's
source, a list's with its counts (the rounds page's Images column has every round's); a round from
before sources were recorded shows the source its settings establish (previous rounds, a category it
takes files from) or "not recorded", with no backfill. *Changed by the maintainer, 2026-12-03:* "not recorded" read
oddly on many older rounds; such a round (no previous rounds, no including category) now shows "all contest files",
the only other source before V117, and its form and source edit start from it (`RoundSourceSnapshot.legacyMode`).
Still no backfill. A source preview made before that change on such a round reads as out of date once (its settings
hash had no source mode), so it is previewed again.

**Accept when:** in a 340-file contest, a 12-file list selects exactly its 12 resolvable, eligible files. Empty, missing or unchecked inputs cannot open a round accidentally. Count, preview and fill use the same selection rules. Previous-round, category and legacy examples produce their expected sets. Duplicate submissions and retries produce one round and no duplicate assignments.

**V117 deploy notes.** V117 adds `round_source`, `round_source_input` and `round_source_file`
(empty; milliseconds). An older release ignores them and would fill a list round from the whole
contest (a job still in its `resolve` phase fails there, an unknown phase), so its jobs are finished
or cancelled and list rounds left alone before a rollback. The
pre-deploy queries, the rollback SQL and these steps are in the roadmap,
[Before any production deploy of 26.11.18](2026-11-02-roadmap.md#before-any-production-deploy-of-261118),
and [deployment](../deployment.md#before-rolling-back-past-round-file-lists). (V118, first-upload
metadata, is a later stacked branch with its own notes; it adds columns to `round_source_file`.)

### R2. Edit low-impact settings and preview membership changes (M)

- [x] Add directions to the juror-facing round page, a coordinator description and an informational deadline with consistent timezone display. Keep existing name, track, score and worst-mark controls. Gate organizer statistics visibility only if there is a concrete use case and define who sees what before adding a control.
- [ ] Build the **Edit source and filters** preview for distributed rounds (R2b, designed in the [source preview plan](2026-11-30-round-source-preview.md)); the link appears with R4, which can apply the change (that plan's decision 2). Compare the current round membership with proposed candidates and report added, unchanged, unrated removals, voted removals, disqualified, and manually added exceptions. Show changed source lineage, before/after counts, and a sample or paginated list. Generating the preview changes no membership or settings.
- [ ] Reuse the same source evaluator from R1 and the review page's candidate display. Use `RoundChanges` for metadata and the applied diff, and `round_image_event` for individual disqualification and restoration. Record who applied a change, what changed, counts and the job reference.

*As built (R2a, `feature/round-directions-deadline`, V119):* three nullable `round` columns,
`directions` and `coordinator_note` (TEXT, plain text, at most 2,000 characters as a textarea counts
them, line breaks normalized and kept, shown escaped with `white-space: pre-line`) and `deadline`
(DATE: a date only, no time and no timezone, so it reads the same for everyone without deciding R3's
contest timezone; it blocks nothing). Set on the round form, under the track label, for a new round and
an existing one in any state, by its own setter in the edit's (or re-apply's) transaction, so a
distributed round's are saved directly while its jurors vote; the same permission as the name (the
contest's admins and root: "organizer" above means the coordinator, which is admin work in WLX). Each
change is part of the save's round change log entry (`RoundChanges`, with who and the old and new
values, texts cut there as every text is); app logs never carry the texts. Directions and deadline are
shown in the juror's galleries and the large view's side column, on the round's statistics and review
pages; the deadline also on the Rounds page; the coordinator note only to those who see the round's
organisation info (`User.canViewOrgInfo`: root, the contest's admins and organizers), never to jurors.
No statistics visibility control (no use case yet).

*Decision (the maintainer, 2026-12-01): directions behind a top-bar button.* Testing on a local app,
the box at the top of the juror gallery (an open `<details>` that reopened on every page, its
deadline line not foldable) took room above the photos, and the large view repeated it as a side
section. So the deadline and directions leave the juror gallery and the large view: no box above
the photos and no side section. Instead a small **Directions** button in the top bar of the juror
gallery and by-rate gallery (in the navbar's help group, before Help; the bar wraps on a phone, so
it stays visible) and in the large view's row of buttons (its last button), shown only when the
round has a deadline or directions, or a coordinator note the viewer may see. It opens a native
modal `<dialog>` (`showModal`, by the button's invoker command or `round-directions.js` where
commands are missing) with the same content: the deadline with its "for information" note, the
directions, and the coordinator note for those allowed. The button carries a dot until the viewer
has opened the current version: a hash of the deadline, the directions and the visible note
(`views.RoundDirections.version`, a MurmurHash3: not cryptographic, an equality check only), kept
per account and round in localStorage; without storage the dot shows,
and changed directions bring it back. The button's accessible name includes "(new)" while the dot
shows. Without scripts the content is in a closed disclosure in the page (`<noscript>`). The large
view's keys neither vote nor move while the dialog is open. The large view's section kept-open-on-every-file mode
(`sideSection` `remember = false`), which served only the directions' side section, is removed. The round's statistics and review pages
keep the details in place (`snippets.roundDetails`), unchanged.

**Accept when:** an organizer can update directions and the deadline while jurors continue voting. A file-change preview leaves membership and tasks untouched. An old preview cannot authorize the removal of a file that has since received a vote.

**As built (R2b PR 1).** The preview of a source or filter change on a distributed round, for every source
but a pasted list, with no migration, as decided in
[2026-11-30-round-source-preview.md](2026-11-30-round-source-preview.md) (its §9 PR 1 row and the UI row):

- **No link yet** (decision 2): the routes `GET /admin/rounds/:id/source/edit`, `POST /admin/rounds/:id/source/preview`
  and `GET /admin/rounds/:id/source/preview/:jobId` exist and the specs reach them; the round form and the
  review page say in a comment where the link goes in the release whose R4 applies the change.
- **The job:** kind `round_source_preview` (`RoundSourcePreviewHandler`), its own dedupe key, concurrency 1;
  phases `rank` (a top-N only), `added`, `members`, each step one window in one transaction, reading plainly
  with only its job row locked. It runs on RoundDistributionHandler's evaluator (`contextFor`,
  `nextWindow`, `candidates` and the ranking opened as `private[distribution]`), the category files read
  fresh per run (`freshCategoryIds`). `SourcePreview` holds the pure `Diff` accumulator, the
  order-independent `Digest`, `Fingerprint` and `matches` (removal digests, versions and hashes only), the
  stale signals of §5 and the categories of §4 with the D17 "replacing disqualified files" sub-count (the
  three sub-counts keep counts and digests only; the done state keeps no ranking);
  `computeAll` runs the same steps in one read-only session for specs and R4.
- **Shared code:** `RoundService.withFilters` (re-apply uses it), `RoundService.distributionSettings`
  (the job params' settings, extracted from `enqueueOrFail`) and `canonicalSettings` (with `excludeCoi`
  and the source mode, the rounds left out and the regions in one order), hashed by `services.SettingsHash`
  (SHA-256; that file allowlisted in `security.RawSqlSpec`), `RoundLineage.excluders` (both copies'
  semantics kept; the page's warning leaves cancelled rounds out), `Secured.realAdminOf` (the job poll's
  rule, now also `JobController`'s; its callers listed in `security.SeriesReachGuardSpec`),
  `RoundController.checkCut` in the companion, the File source partial `round/edit/sourceChoice` shared with
  the round form, and `cutList` accepting a distributed round posted from the source edit page.
- **Gate:** the POST validates as a re-apply does, cancels the round's earlier failed preview in its own
  transaction, then queues under the round's lock; refused while a round-key job is active; a second
  preview while one runs shows the running one; `onRetry` refuses once a newer preview exists, and
  otherwise starts again from the first phase (contexts read again), a fill finished before that start no
  longer marking it out of date.
- **Lists** are refused with `round.source.preview.list.later`; V120 and the resolve phase are PR 2 (built:
  below; the refusal is gone).
- **Tests:** `services.distribution.SourcePreviewSpec`:
  - parity with re-apply as the oracle, each case with every §8 decoration (an exclusion, a disqualified
    file, a list and a manual extra, a legacy row passing today's rules, a `deleted` row, an image marked
    deleted, a conflict of interest) and so the three stated differences: all contest files; previous rounds
    without a vote filter, then with one on the same round; a yes/no top-N and a rated top-N (the conflict
    of interest found through the ranking without the author exclusion); a category source. The D17
    replacement sub-count on an undecorated yes/no top-N, against "Count new files";
  - the legacy row failing today's rules (decision 1);
  - untouched: a distributed round with a previous round (rows, votes, `vote_aside`, the round and its
    previous round's row and freeze count, the current source, the settings log, its distribution jobs);
  - work recorded through a cast vote, a criteria mark on a vote of rate 0, and a vote in `vote_aside`;
  - the fingerprint (a vote on an unvoted removal breaks `matches`; a vote on an unchanged file and a new
    file don't), digests' order independence, every stale signal (newer, source, settings, fill, not
    distributed; not a distribute, nor active to paused; a fill before a Retry not counted);
  - the gate (busy, running, an earlier failed preview cancelled; review, being created, finalized and
    cancelled refused) and Retry.

  `services.SettingsHashSpec` (one hash for one set of settings). `controllers.RoundSourcePreviewSpec`: the
  §6 negative list through the router (a juror, an organizer, a member with no role, an admin of a retired
  contest, another contest's admin, a series admin below their start year, signed out; root allowed; a round
  in review, being created, finalized or cancelled; an active round-key job; CSRF; the GETs writing nothing;
  an organizer's page without the job's buttons), `cutList`'s flag (allowed, 409 without it, 403 for an
  organizer, another contest's admin and a series admin without reach, 409 for a finalized or cancelled
  round), no link. The browser spec `source-preview.spec.js`.
- **Follow-up:** `EXPLAIN` of pass B (`RoundImageJdbc.previewWindow`: the `round_image` primary key range,
  each row joined to `images` by its key) and of the work lookup (`VoteJdbc.workRecorded`: `page_id IN` one
  window under `round_id`, the `(round_id, page_id, rate)` index) on the Gatling fixture, and a 50k-file
  preview's time, are not recorded yet (db practices §3.1).

**As built (R2b PR 2).** A changed pasted file list previewed on a distributed round, with **V120**
(`round_source.preview_job_id`, nullable, indexed, a foreign key to `job(id)` `ON DELETE CASCADE`), as the
[source preview plan](2026-11-30-round-source-preview.md)'s §3 "List version" and its §9 PR 2 row decide:

- **The proposed version.** The POST's queueing transaction, after the job's insert, deletes the round's earlier
  proposed version and, for a list, writes the new one with its lines `pending` and the job's id
  (`RoundSourceSnapshot.write(..., previewJobId)`). Lock order there: `round`, the job's insert, `round_source`. A
  round keeps three applied versions (the retention counts only those) and at most one proposed version. The
  list is validated as a re-apply's (`RoundService.validSource` with the list, the form's limits); PR 1's
  `round.source.preview.list.later` refusal and its key are gone.
- **Never current.** `DistributionSource.currentSource`, `RoundSourceSnapshot.summaries` and the applied versions'
  retention in `RoundSourceSnapshot.write` take only `preview_job_id IS NULL`; every other reader of
  `round_source` goes through them (`currentList`, `inputOf`, `latestFillJob`, `sourceIsCurrent`,
  `failedListCreation`, the preview's own base and "out of date") or reads one version by its id
  (`listRound`, `lineCount`, `linesPage`, the list's lookup and candidates).
- **`resolve`,** the preview's first phase (any other source moves on at once): RoundDistributionHandler's lookup
  extracted, not copied (`nextResolveChunk` in `prepare`, `resolveStep` in the step, used by the fill's `resolve`
  too), against the proposed version with the proposed context's dispositions (its filters and, since V121, its
  upload-date rule: `early`, `late`, `unknown` and `no_time` as a fill records them, the step's tally kept by the
  fill); a shared `images` row only for an eligible file (`previewOnly`: a fill also stores one for an `unknown`
  file, for its `uploads` phase; a preview keeps that file in its version only, so R4's apply looks it up before
  taking it), under the round's lock; no membership change. Its "not checked yet" count is the version's `unknown`
  files the round has no row of (`RoundSourceSnapshot.uncheckedOutside`), and its progress counts the lines to look
  up before the first chunk. The conflict-of-interest category of a list
  also checks the version's files found not eligible (`listCandidates(..., anyChecked = true)`), since the
  lookup decided them with the conflicts left out, and matches the version's checked author. The fingerprint's proposed source is the version.
- **Cancel** (`onCancelled`) deletes the job's proposed version (`job`, `round`, `round_source`); a failure keeps
  it. **Retry** refuses with `round.source.preview.retry.superseded` once a newer preview exists and with
  `round.source.preview.list.gone` when the version is no longer kept; otherwise it undoes the version's lookup
  (`RoundSourceSnapshot.resetLookup`, under the round's lock) and starts from `resolve`, so no part of a run mixes
  two lookups. A run whose version is gone (deleted while it runs, as a rollback's `DELETE` would) fails with the
  same key, checked at each step and before Done, so its passes never run on an empty list.
- **Browse.** `RoundSourceController.browse` shows a proposed version's lines (paged by `lineCount` and
  `linesPage`, the tabs as for a list round) with the preview page's visibility: `ViewRoles` and
  `GalleryService.othersVotesVisible` (404 to a juror of the open round); it says the list is a preview's and
  links back to the preview instead of the review. The preview page shows the proposed list's summary as the
  source after and links to its lines not found, not eligible and all.
- **Docs:** db practices §7.1 (the preview's lock orders, and "a save and a fill never run together" not covering
  it), the roadmap's 26.11.18 notes and [deployment](../deployment.md#before-rolling-back-past-round-file-lists)
  (the rollback: the previews', list rounds' and dated rounds' jobs finished or cancelled while the app takes
  requests, then the app stopped, not only maintenance, then the `DELETE`, then the older release). The changelog fragment has no Features line, since the feature stays unlinked (decision 2); its
  Operations line lists V120.
- **Tests:** `services.distribution.SourcePreviewListSpec`: parity with a re-apply of the same list on a twin round
  in review (each §8 decoration, a small and a Commons-only file, a missing line; shared rows only for new
  eligible files; the round untouched); a list round's proposed version never current ("Distribute new files" from
  the old list, the summaries, the form's list, the latest fill, the mode) and out of date once the source
  changes; retention of three applied and one proposed version (a preview of another source deletes it too);
  failure keeps it, Retry looks it up again, Cancel deletes it, Retry refused once newer or gone; a version
  deleted mid-lookup fails the run with the version gone, the round untouched; a listed conflict of interest is
  found by the author Commons gave the version, not a stored author that differs.
  `controllers.RoundSourcePreviewSpec`: a list's POST queued with its version and the page's links, an empty list
  refused; browse of the proposed version (admin, organizer and root allowed; a juror of the open round, organizer
  or admin, a juror, an inactive member and another contest's admin 404; signed out to sign in; nothing written).
  `db.FlywayUpgradeSpec` V120. No browser test: the new paths are server-rendered links and text with no script
  (testing practices §10.7), covered by the router specs.

### R3. Add contest upload dates and eligibility rules (M–L)

- [ ] Take up [support diagnostics D-6](2026-11-18-support-diagnostics.md#4-recommendation-and-pr-split) for first Commons upload time and provenance. Store original uploader separately from credited author. The archived model notes describe earliest revision metadata and the public Montage guide warns that updates can affect eligibility. WLX should define the rule explicitly as the first file upload so a later overwrite cannot make a timely submission late. Read first revision metadata via Commons, store timestamps in UTC and backfill in resumable batches. Keep missing metadata explicit and report its coverage.
- [x] Configure the contest's eligible upload period with a named timezone. Offer **Use contest upload dates** and a **Custom upload range** on the round. Include the first local day and all of the last local day by using an exclusive boundary at the next local midnight. Save the effective window applied to the round. Changing the contest default requires a new round preview and apply to affect that round.
- [x] Use the same rule for the fill, review/re-apply, "Distribute new files", "Count new files", the cut picker and added files (R3a). Count early, late, not checked and no-time uploads separately. A file whose first upload is unknown is left out and reported, with no per-file exception (decision 2 below; the proposed "hold for review with a recorded exception" was decided against). Preserve an existing round with no date rule. Make the effective date boundaries visible in the review page's source summary and a list's statuses.
- [ ] Follow-up with R2b's source preview: show and apply the same rule there (its preview of a distributed round's changed source or window). Taken up by design D's step 5, "File rules" ([the plan](2026-12-04-round-pages-d.md) §9, 12; the maintainer, 2026-12-05).
- [ ] Follow with a MIME allowlist using stored MIME types and with matching the first uploader for COI alongside the credited author. Reuse size and resolution filters. Treat capture date as a separate proposal if contests request it.

**Accept when:** a file at the first boundary passes, a file at the exclusive final boundary fails, and missing metadata is reported independently. Cover a timezone transition, a renamed file, a file overwritten after the contest, legacy imports and mixed-date lists. The same file receives the same decision in preview and apply.

**Metadata checkpoint** (branch `feature/first-upload-metadata`, stacked on R1; V118). Nullable UTC
epoch-millisecond first-upload times and original uploaders, with a checked marker, on `images` and on
a list version's files (`round_source_file`). An import, a list round's resolve step and **Add files**
look up the files not checked yet before their step's transaction (one request per 50 files) and
record them in it, locking the files' rows in page order after the locks the step already takes,
never other rounds. Only a file Commons answered with its upload history is marked checked; a missing
page, one scalawiki can't parse, one without image info or a failed request leaves it unchecked
(counted in an import's `firstUploadsUnchecked`). A failed 50-file batch is logged with its API code
and a reference and doesn't discard the others. Root's **Check first uploads** (`first_upload_backfill`,
concurrency 1) asks every stored file not checked and not marked deleted, resumable, and reports
coverage. Pre-deploy queries, the forward/back/forward and timing checks and the rollback SQL are in
the roadmap's "Before any production deploy of 26.11.18". This checkpoint does not implement the
date, MIME or uploader rules, nor D-6's importing-job link and check H3.

*Known limits of the lookup* (not ruled out, not seen): scalawiki's query follows the API's
`continue` to the end and merges a file's versions that `iicontinue` splits across responses
(`iilimit=max` is per file, and the API continues rather than cut a history short), but it returns
only the merged pages. If one response's `imageinfo` of a file failed to parse, scalawiki would drop
that part silently, and a history whose oldest part was lost would give a later version as the
first upload; a page dropped whole is left unchecked. Real answers carry ISO timestamps and a user
or `userhidden`, so this needs a change of the API's format. Reading the raw answer (as
`titleTargets` does) would make it detectable; until then the recorded first upload is the oldest
version Commons returned.

**Decided (user, 2026-11-30), decision 4 below:**

1. **The date rule is the first upload:** the file's first revision on Commons (V118's
   `first_upload_ms`), so a later overwrite never makes an on-time entry late. Capture date is not
   a rule; it is a separate proposal only if a contest asks for it.
2. **Unknown first upload: leave out, report, recheck.** With a date rule, a file whose first
   upload time is unknown is not taken, is listed separately as "Upload time unknown" (not counted
   as late), and is looked up again by every later fill or re-apply, entering once Commons answers.
   Hard block with no per-file override, as D8. This replaces the proposed "hold for review with a
   recorded exception".
3. **The contest's named timezone decides the days.** Each contest gets a timezone (default
   Europe/Kyiv for new contests); the period runs from local midnight of the first day to the local
   midnight after the last day (exclusive), daylight-saving changes included.
4. **Extra files obey the date rule** (user, 2026-11-30): a file added with
   **Add extra files** is checked as the source's files are, a hard block too; one left out (outside
   the dates, or with no answer from Commons when added) is reported with the job and not looked up
   again later: the admin adds it again.

**Resolutions reported to the maintainer (2026-11-30), not maintainer decisions:**

- A file Commons answers without an upload time gets its own status `no_time` ("No upload time on
  Commons"), is never asked again and never counted as late. This narrows decision 2's "looked up
  again by every later fill": only files not checked yet are.
- A top N with a date rule is refused on saving while its ranked files include files not checked yet,
  naming the first ten and their count; an explicit **Save anyway** (unticked, shown only with that
  refusal) saves it, and the fill looks them up and ranks again, its Rank step stopping with the
  tie's keyed message (`TopNCheckedParam`'s backstop) if the cut then falls inside a tie. Files Commons
  never answers stay unchecked even after root's backfill, so the refusal alone could block a round.

**As built (R3a, `feature/round-upload-dates`, V121):** the contest's upload period (two nullable
dates on `contest_jury`, both or neither) and its IANA timezone (`contest_jury.timezone`, NOT NULL
DEFAULT `Europe/Kyiv`, checked against `java.time.ZoneId`'s region ids), set on the contest's files
page by those who set its files source (its admins, root, series admins where they administer it:
`contestPermission(ADMIN_ROLES, derived = true)`; the Contests page is root's and only adds
contests), logged by ids. The round's rule (`round.upload_rule`: NULL, `contest` or `custom`) is
chosen on the round form for a new round and a re-apply only (the same condition as the file source),
and saved as the effective window, `[upload_start_ms, upload_end_ms)` in UTC milliseconds with the
zone it was read in (`upload_zone`); a contest's later change never touches it (a re-apply with
`contest` takes the contest's dates as they are then, and the form says when they differ). A
distributed round shows its rule read only: changing it is R2b's preview and R4's apply (the source
edit), which must compute the window the same way (`EditRound.uploadWindowOf`) and treat a new window
as a source change. One evaluator (`RoundDistributionHandler.eligible`: the per-image filters, then
the rule) serves the fill, a re-apply's scan, "Distribute new files", "Count new files", the top-N's
ranking and the cut picker; a list version's files are decided by their own recorded first upload
(`round_source_file`), others by the shared `images` row; unknown means not checked yet, and a
checked file without a time is `no_time`. A
fill with a rule starts with an `uploads` phase: the candidates' files not checked yet (the contest's
category, the previous rounds' files, or a list's `unknown` files), 500 per step, looked up in
`prepare` outside any transaction (`FirstUploadIntake`) and recorded in the step; a list's `unknown`
file gets its first upload and its disposition by the rule recorded there (`eligible`, `early`,
`late`, `no_time`; the one change a version's disposition gets; `unknown` files have a shared `images`
row so a later fill can take them). The resolve step gives a list's files the dispositions `early`,
`late`, `unknown` and `no_time` (V121 widens the CHECK). The rule also applies to **Add extra files** (decision 2: no
per-file exception). Counts: the fill's state (`Pruned.uploads`: early, late, unknown, noTime, the first 100
unknown titles; the job's details and status line), the review page (the rule's days and timezone,
the counts: a list's from its dispositions, any other round's from its latest fill), the list's
statuses ("Not eligible: uploaded before/after the upload dates", "Upload time not checked yet", "No
upload time on Commons"). The
lookups are by primary key (`images`, `round_source_file`) and the `uploads` phase's reads go through
`category_members (category_id, page_id)` and `round_image`'s primary key: no new index. A top N
reports the files the rule left out while ranking its first N + 1 (each once). Not in R3a: the MIME
allowlist, uploader COI matching and capture date (R3b).

*After the review of 2026-11-30:* **which files are looked up again**: the round's source files whose
first upload is not checked yet (the contest's category, the previous rounds' files, a list's
`unknown` files), at the start of each later fill or re-apply. Not rechecked: a file Commons answered
with no upload time (a checked row with `first_upload_ms` NULL: its own status, `no_time`, "No upload
time on Commons", counted apart from "not checked yet" in `Pruned.uploads.noTime`, the job's counts,
the review page and a list's dispositions; a hard block, never late), and a file added through
**Add extra files** (checked when added; one left out is reported and added again by the admin).
Extras obey the date rule (decision 4, item 4). A fill whose lookup Commons
answers not at all (every batch failed) fails at its cursor with `job.error.first.uploads`, as root's
backfill does, and Retry resumes there; a partial failure goes on. Count new files and the cut list
report the candidates not checked yet (the fill looks them up first and may take them), and a top N
with a date rule is refused on save while its ranked files include any, unless saved anyway
(`round.upload.topn.unchecked`, `uploadSaveAnyway`; see the resolutions above). The API's contest JSON
carries `uploadFirstDay`, `uploadLastDay` and `timezone`; they are read-only there (create and update
ignore them; the derived Tapir schema shares one case class for input and output, so they stay in the
input schema, documented as ignored in `docs/api.md`). A contest whose stored timezone this Java
doesn't know reads as `Europe/Kyiv`, its older name `Europe/Kiev` on old time zone data, else UTC,
logged once. With R2b's source preview (#253): the preview evaluates with the same rule
(`eligibleFilter` in its rankings and windows) and the round's own saved window (its form shows the
rule read only), and `RoundService.canonicalSettings` includes the window (mode, start, end, zone),
so a changed rule or window makes a preview stale. The preview never refuses a dated top N for files
with no recorded upload time (it writes nothing): its page says how many candidates it left out as not
checked yet (`SourcePreview.State.unchecked`, ranked ones or Added's), as "Count new files" does. **R4's
apply must run the fill's `uploads` lookup first**, and may then rank and add differently from the preview:
that is the fingerprint's job (a lookup that changes what the preview read makes the preview stale), so the
apply re-checks it after the lookup.

**V121 deploy notes.** Columns on `contest_jury` and `round` added instantly, and the
`round_source_file` disposition CHECK replaced in one statement (a copy of that small table). V120 is
R2b's list preview (#256), merged after V121: Flyway refuses a migration older than the applied top, so V121
must not reach production before V120, and 26.11.18 ships both. The
pre-deploy queries and the rollback SQL are in the roadmap's
[Before any production deploy of 26.11.18](2026-11-02-roadmap.md#before-any-production-deploy-of-261118)
("if included") and in [deployment](../deployment.md#before-rolling-back-past-round-file-lists).

### R4. Apply file changes on distributed rounds and generalize disqualification (L)

- [ ] Build the apply action on the shared round job gate. Keep the round in its previous state once the work ends. Give newly eligible files to jurors incrementally. Remove open assignments for files that leave the round after confirmation. Require a reason and a separate explicit choice for voted files, with a count showing the effect on the round's results.
- [ ] Implement P3-4's manual removal/put-back in review and general manual disqualify/requalify for distributed rounds. Reuse `RoundConflicts`, the existing vote-aside mechanism and event history. Show all disqualifications with reason, time and actor where authorized. For a file that still violates a rule, report the rule before restoration and require an explicit override if kept.
- [ ] Make re-apply and top-up honor manual decisions. Persist adds/removals and the applied settings together where transactional. For a chunked job, checkpoint work and define the safe retry or cancel recovery before release. The round is closed to jurors while the job runs; after a failure it returns to active or stopped as it was (membership plan decision 1), and a file first voted after the job's recheck stays whatever the voted choice, listed in the job's result (decision Q1 of the review, 2026-11-30); while the change is half applied, only the settings its Retry reads are refused (Q2). Protect earlier-round ranking reads using existing source locking and stale checks.

**Accept when:** the admin can correct a misconfigured distributed round without losing a vote. The round recovers from an interrupted job with membership, assignments and counts consistent. Requalifying restores supported votes and criteria marks. Test a vote arriving after preview, an already-disqualified extra and a later round that used the current round's files.

### R5. Change jurors per file and improve jury changes (L)

- [ ] Extend the round rebalance path with a quorum preview and apply. Increasing coverage fills missing tasks among eligible jurors, respecting COI and current or aside assignment rows. Decreasing coverage removes only surplus unrated tasks. Report files whose rated vote count exceeds the new target and files that cannot reach the target. Preserve the meaning of WLX's `0 = all eligible jurors` in both directions.
- [ ] Bring **Add juror**, **give a fair share** and **reassign unrated files** together with quorum editing. Offer a one-step replacement that previews and moves open work atomically. Keep recorded votes and add coverage and jury changes to round history.
- [ ] Treat excluding a departing juror's submitted votes as a separate maintainer decision. The [round editing plan](2026-11-16-round-editing.md#8-later-discarding-a-jurors-votes) specifically deferred it. If approved, specify reversible exclusion and coverage replacement, preview results and downstream effects, and keep an audit trail.

**Accept when:** for two jurors per file changing to one, two existing ratings both survive and only surplus open assignments may be removed. Going from one to three creates no duplicate assignments and explains files for which three eligible jurors are unavailable. Verify rating counts, scores under all existing denominator rules, and preservation of votes and aside rows when replacing or stopping a juror.

### R6. Finish round import and lifecycle parity (M–L by slice)

- [ ] Expand checked file lists to uploaded CSV and direct Commons categories, then public CSV/Sheet/gist URLs. Use a contest-scoped checked selection for apply. Report per row found, renamed, duplicate, missing, unreadable or ineligible, with line numbers and a downloadable report. Accept pasted names/Commons URLs and a compatible `filename` with optional `file_id` in CSV. For URL imports, review supported hosts, redirect validation, address checks and fetch limits before implementation.
- [ ] Export round entries with stable Commons IDs, source and eligibility provenance and disqualification state, with a formula-safe CSV. Update the existing settings history with intake and manual actions. Reuse the round selection and image history already in place.
- [ ] Use the [round lineage plan](2026-11-10-round-lineage.md) for **Finalize** and **Create next round**. Preview the count and affected results before finalizing. Save the advance rule with the selected files and prevent further votes. Use current top-N/threshold controls, with an arbitrary valid score threshold or counts-by-threshold only where the cut picker leaves a demonstrable gap. Keep cancel/delete policy in the lineage plan and allow simultaneous WLX tracks.

**Accept when:** a checked import applies the exact reviewed IDs once and exports a reusable file list. Failed imports cannot leave a silently different source or publish an empty round. Finalizing records the chosen selection and prevents vote writes, and successor creation retains provenance without silently altering other tracks.

**Decided (user, 2026-11-30): files from outside the contest's set.** Files a round takes from outside the
contest's files (hand-added extras, pasted or CSV file lists, later direct category intake) get an admin
choice per add, a checkbox **"Also add these files to the contest's files"**, unticked by default. Ticked:
the outside files the round actually takes are also linked into the contest's file set (`category_members`
of `contest_jury.categoryId`) as an import links them, so the contest files page shows them and other
all-contest or category rounds can take them on their next fill. Unticked: round only, as before. The box
sits beside **Add extra files** and beside the File list source; the linking is done by the job step that
admits the files (the List phase for extras, the fill for lists), never on the request thread, in lock
order, with the region and country caches invalidated as an import does; the choice is recorded with the
job's params (a Retry repeats it) and in the change log. The guide explains the trade-off.

*As built (R6a, `feature/round-list-csv-export`, no migration):*

- **CSV upload** (bullet 1, the uploaded-CSV slice): the round form is `multipart/form-data`; its body is read
  by `controllers.FormFileParser` (`Secured.withAuthOn`'s new `parser`): url-encoded as before, multipart
  with its file parts in memory, never on disk (Play's default parser writes them to temporary files), given
  to the action as url-encoded fields so every `asFormUrlEncoded` reader works; 2 MB for the fields
  (`RoundSourceController.MaxFormBytes`) and 10 MB for a file (see Limits below), the error handler's 413
  page above them. `RoundController
  .withUploadedList` turns the file into the list box's text (`services.distribution.RoundListCsv.toList`,
  FastCSV 4.4.1, after the review): a header row naming `filename` (else `img_name`) and optionally
  `file_id`, comma, semicolon or tab separated (detected on the header), quotes, a BOM, CRLF, UTF-16 by its
  BOM; or a header-less list as typed (a single quoted cell unquoted); a first row of several columns without
  `filename` is refused, as is `file_id` alone (page ids alone aren't looked up: no Commons lookup by id in
  this slice). One list line per CSV record, so a line's number is the row's (header = 1). A row's `file_id`
  rides on its line after `RoundSourceSnapshot.GivenIdMarker` (`<TAB>file_id=`), so the version's
  `submitted` text keeps it (no column, no migration), the form shows it on a re-apply, and a Retry or a
  re-apply reads it again. Refusals are message keys at the list (`round.source.csv.*`), never parser text;
  a typed list besides a file is refused (`round.source.csv.both`), the round's saved list on a re-apply
  form excepted (read only for a round the user administers). The formula guard of `Csv.text` (and
  Montage's) is removed from a cell on reading, exactly one `'`, so an export uploads unchanged: the two
  exports for upload (entries, line report) also guard a text that starts with `'` (`'@Beach.jpg` is written
  `''@Beach.jpg`; CodeRabbit on #258); the other exports keep their bytes.
- **Outcomes:** the resolve step compares a given `file_id` with the page id Commons gives for the name: a
  disagreement is stored as `unresolved` with Commons' page id (an unresolved line otherwise has none) and
  shown as **file_id doesn't match** (`RoundSourceSnapshot.Mismatch`); a `file_id` that is no whole number
  makes the line `unreadable`, shown as **file_id is not a page id** (`BadId`). Both are derived for display
  (`Line.shownOutcome`): a distinct stored outcome needs V122's CHECK change, not done. The other outcomes,
  V121's dispositions included, are the pasted list's, per row.
- **Line report** (bullet 1's downloadable report): `GET /admin/rounds/source/:id/report`
  (`RoundSourceController.report`), the list page's visibility (the contest's admins and organizers, root;
  404 for anyone else): line, input, file_id_given, outcome, status code, status text in the viewer's
  language, resolved title and page id.
- **Entries export** (bullet 2's export): `GET /admin/rounds/:id/entries` (`RoundSourceController.entries`),
  linked from the review page, the review page's visibility (404 for others), streamed in windows of 1,000
  by page id (`RoundImageJdbc.entries`): filename, file_id, title, status, added_how, added_by_job,
  added_at_utc, source_version, source_mode, list_line, list_status, dq_reason, dq_at_utc; no vote-derived
  column, and no `dq_detail` (a conflict of interest's member name). Every cell through `Csv.cell`; served by
  the new `Csv.download`, which `GalleryController.csvStream` now calls (`security.ExportsSpec`: `Csv.scala`
  only).
- **Also add to the contest's files:** `listToContest` (beside File list) and `extrasToContest` (beside Add
  extra files) on the round form, `RoundService.ToContest` through `submit`, `reapplyFilters` and
  `distributeNewFiles` into the job's params (`RoundDistributionHandler.ListToContestParam`,
  `ExtrasToContestParam`, dropped from the distribute a fill queues); the Distribute (list source) and List
  (extras) steps link the files they admit (`alsoToContest` → `ImageService.linkToContest`): into the
  contest's own category, switching a contest to it first as an import does (its previous category copied);
  a category the contest may not copy (blank or another contest's too) gets nothing (said on the review
  page), so a contest never loses its other files. Counted in `Passes.toContest` / `toContestShared` (the
  state's 22-field limit); the creation's, re-apply's or edit's change log entry records the choice
  (`round.change.field.listToContest` / `extrasToContest`). The source edit page (R2b) has neither the file
  field nor the box yet.
- **After review (#258): one CSV library, FastCSV 4.4.1** (the maintainer, 2026-11-30; MIT, no dependencies),
  for reading and writing; scala-csv is no longer a direct dependency (scalawiki-wlx still brings 2.0.0 for its
  own code). scala-csv's reader re-parsed an open quote's record for each line it joined (quadratic in a
  2 MB file of short lines). `RoundListCsv` reads with FastCSV in one pass over the decoded text: comment
  handling off, empty lines kept as rows, `allowUnclosedQuote(false)` (an unclosed quote refused naming the
  row where its record began, `round.source.csv.unclosed`; the library's default would read it silently to the
  end), `allowExtraCharsAfterClosingQuote(true)` (`"Hello" bar.jpg` is `Hello bar.jpg`), field-count
  mismatches ignored, explicit limits (1,024 columns, 11 MiB a cell or row); its messages are never shown or
  logged. Only CR and LF end a row (scala-csv also ended one at U+0085, U+2028 and U+2029). No file-wide line
  count (the maintainer): multi-line cells may hold many more lines than rows. `Csv` writes with FastCSV, its
  comment character U+0000 so a first cell starting with `#` isn't quoted, no buffer per row: the exports'
  bytes are scala-csv's (`CsvFormatSpec`, written before the switch). The specs read CSV through
  `controllers.CsvRows` (FastCSV).
- **Limits (the maintainer, 2026-11-30, from Commons' numbers: WLM 2025 Ukraine 38,248 files, WLE 2024
  78,568, WLM 2024 239,004):** a list takes up to 100,000 lines (`RoundSourceSnapshot.MaxLines`), pasted or
  CSV; a typed or pasted list stays within the form's 2 MB (about 30,000 lines; a larger body's 413 page says
  to upload a CSV file, `round.form.too.large`); a CSV file up to 10 MB (`FormFileParser.MaxFileBytes`, about
  7 MB for 100,000 rows of name and file_id); `MaxChars` 10 MiB. The version's lines are inserted in JDBC
  batches of 1,000 in the saving transaction (100,000 lines: a few seconds, with the parse of the list's
  text a few times over); a re-apply keeps three versions (older ones' lines go by the foreign keys in that
  transaction). The lookup is the fill's, 50 titles a Commons request, a step each. The line report streams
  1,000 lines at a time (`linesAfter`). A saved list longer than `InlineChars` (500,000 characters) isn't put
  back in the form's box (it would not fit the 2 MB when posted): the form keeps it (`sourceListKept`), and a
  refused form with a long uploaded list asks for the file again.
- **Follow-up review (#258):** the round form's multipart body is refused unread unless the signed session
  names an account within its lifetime (`Secured.signedInSession`, no database read); at most two are read and
  converted at once (`FormFileParser.MaxInFlight`, a 503 page past them, `round.form.busy`); the CSV is
  converted to the list's text inside the body parser (on the blocking pool) and its bytes dropped, a posted
  `upload:` field dropped from any body (only the parser writes those), the decoded text read in place, and a
  long list parsed once per request (`RoundSourceSnapshot.withParseMemo` around the action). A session holding
  both permits with slow bodies only makes uploads wait (accepted, secure-coding §18). A file replaces a kept
  saved list (the flag dropped, so a refused form asks for the file again). The R2b source edit page keeps a
  long saved list on the server too. *Measured* (`RoundListCsvSpec`, the test database in Docker on a
  developer laptop, 2026-11-30): a 100,000-row CSV saved and resolved through its fill (20 lookup steps of
  5,000 titles against a stubbed Commons, then the fill) in 81 s; deleting a 100,000-line version with its
  lines (a re-apply's retention, by the foreign keys) in 0.3 s. Production's lookup is 50 titles a request,
  2,000 steps with Commons' own latency. The one-column path needs a header of exactly one cell (`filename,,,` is read as
  columns). A line giving a `file_id` is never a duplicate by its title (the fill tells lines apart by page
  id). The linking runs before the step's `vote` and `round_image` rows (db practices §7.1), a concurrent
  add of the contest's category is read again, and an edit's "Add files" choice is logged by
  `distributeNewFiles` with the job that does it. Linked files get no country categories (documented).

*As built (R6b, `feature/round-category-intake`, V122): direct Commons category intake* (bullet 1's "direct
Commons categories"; decision 1 below, and the maintainer's decision of 2026-11-30 above):

- **The source:** a new mode `commons_category`, labelled **Commons category (all its files)** beside **Category
  within contest files** on the File source (`round/edit/sourceChoice`), with its own help link
  (`round-files.md#a-commons-category`). **V122** replaces V117's `round_source_mode_chk` to allow it (a copy of
  the small `round_source`; rollback SQL in the migration, the roadmap and deployment). The category is the round's
  own category rule, as for `category`, so nothing new is stored: `RoundSourceSnapshot.intakeCategories` takes the
  first category, and the second too for "either category" (`or`); `and` and `minus` filter by the second category
  (`Round.withFixedCategories` adds the namespace to a name typed without it). The version's files are its
  categories', so the filter takes being in them as given (`RoundSourceSnapshot.filterRule`, the review of #263):
  "only" and "either" read no category to filter, "in both" and "leave out" only the second one, and never a whole
  first category, which the cap doesn't bound. Like the existing
  category handling (`DistributeImages.categoryFileIds`, `freshCategoryIds`), only direct File-namespace members:
  no subcategories, no depth setting.
- **A list's version:** `RoundSourceSnapshot.Checked` (`list`, `commons_category`) is every place a version with
  lines and files was `list`: `DistributionSource.currentList` (so `c.listSource`, the fill's candidates, the
  count, "leftOut", "also add"), the summaries, `listRound` (browse and the line report), the entries export, the
  review page's dated counts, the source preview's proposed version (written with no lines), its Cancel and Retry
  (Retry also deletes a category version's lines: the run lists it again), and R4's apply (#257): a Commons
  category's proposed version is promoted as a list's (`RoundMembershipHandler`), with its files as the preview
  listed them, and the follow-up fill reads it (`sourceEditFollowUp`), never listing the category again.
  `inputOf` (the form's list) stays `list` only.
- **The intake, reusing #256's resolve:** a `commons_category` version is written with no line. In the fill's
  `resolve` phase, `prepare` lists the categories' files on Commons outside any transaction
  (`RoundDistributionHandler.nextIntakeChunk`: `CommonsSource.listFileTitles`, a new paged listing that keeps
  titles, 500 a request, each file once by page id, in Commons' order), after asking each category's file count
  (`categoryFileCount`, `intakeCount`: in `prepare` before the job's context, which reads the filter's category, is
  built, so a category over the cap is refused before anything lists one); the step (`intakeStep`) writes them as the version's lines, `pending`, in batches of 1,000,
  under the round's lock, only while the version has none (`DistributionSource.needsIntake`). Then #256's
  `resolveStep` looks them up as a pasted list's lines: the same evaluator (filters, marked deleted, conflicts of
  interest, the rounds left out, R3a's upload-date dispositions), outcomes, browsing, the line report, the counts
  and the preview all work unchanged. The source preview (R2b) runs the same intake on its proposed version before
  its `resolve` (`RoundSourcePreviewHandler.step`). **The cap:** over `RoundSourceSnapshot.MaxLines` (100,000, as
  lists, #258) by Commons' count, or by the listing (stopped one past it), the job fails with
  `round.source.commons.category.too.large`, nothing written; a category with no file fails with
  `round.source.commons.category.empty`, so no round opens on an empty source; Commons failing to count or list it
  (an API error, a timeout) fails it with `round.source.commons.category.unavailable`, never the exception's text.
  Retry lists it again. The listing records no `continue` cursor (integrations practices §5, I3): a restart lists the
  category again, so its one step writes a whole listing (up to 100,000 rows in one transaction, as a pasted list's
  save; not split across steps, since a version has all its lines or none: db practices).
- **Also add to the contest's files:** the round form's `categoryToContest` box in the category's panel (unticked;
  the R2b source edit page has no box, as for a list), bound to `ToContest.list` when the source is a Commons
  category, so #258's `ListToContestParam` and `alsoToContest` link the outside files the fill admits, and the change
  log records `listToContest`. Reading the category again ("Distribute new files", "Find files again") keeps the
  choice: `RoundService.categoryToContest` takes it from the fill of the current version, so each reading's fill
  carries it on.
- **As built (the workflow review's G9, V123, `feature/round-also-add-setting`; decisions Q7a, Q7b, Q9 of
  docs/plans/2026-11-30-round-editing-workflow-review.md):** the choice for a list or Commons category source is the
  round's stored setting `round.also_to_contest` (`Round.alsoToContest`), replacing `ListToContestParam` and
  `RoundService.categoryToContest`: the round form fills it from the round (a new round, a re-apply with the source
  choice save it; on only for `list` and `commons_category`, `RoundService.alsoToContest`), the source edit's apply form
  has the box (`alsoToContest`, saved by the apply's commit; turned on, its verify queues the follow-up search even with
  no file added), and every fill reads it: its new `link` step (`RoundDistributionHandler.link`, after the last adding
  step) links every `in` file of the round outside the contest's category (`RoundImageJdbc.inOutsideCategory`), those
  already in the round included (Q7b), and logs what it actually added (path `to_contest`: `toContestAdded`, and
  `toContestOwnList` when the contest switched to its own list, with the category copied and the count; Q9). Turning
  it on, or ticking an add's extra files' box while it is off, asks "Yes, add them" (`listToContestConfirmed`,
  `categoryToContestConfirmed`, `extrasToContestConfirmed`, `alsoToContestConfirmed` on the apply form), whose text
  says the switch to the contest's own list with the category and its file count (`ImageService.linkPlan`); not asked
  for a shared category, which gets nothing (a note under the box). V123 sets the setting for the rounds whose fills
  carried `listToContest` and whose source is still a list or a Commons category. The extra files' box stays a choice
  per add (`ExtrasToContestParam`).
- **"Distribute new files"** (decided below, user 2026-11-30): on a Commons category round it writes a new version of
  the same source under the round's lock in its queueing transaction (`RoundService.distributeNewFiles`), so the fill
  lists the category again and takes its new files; files that left the category stay in the round (Distribute new
  files only adds). A failed fill resumed instead keeps its version. "Count new files" counts the current version's
  files (it doesn't read Commons on the request), so it may count fewer than the distribute then takes; the guide
  says so.
- **The workflow review's G3 (F51-F53):** a version not listed yet reads in its summary as being read, or as not
  read with its fill's reason (`Summary.unread`, `readFailure`), never as 0 eligible files, and doesn't link its
  empty page; "Count new files" says it counts the category's last reading, with its time, and that "Distribute new
  files" reads it again (`RoundSourceSnapshot.categoryReadAt`); a missing category is said at "Only files in
  category" (`round.source.commons_category.category.required`); `round.source.all.category` names both category
  choices; the empty and too-large refusals name one category or several ("together"), say a missing or
  subcategory-only category reads as empty, and that the cap is for a Commons category or a file list. Commons
  failing is logged with its exception and a reference, which the job's message gives; a name that is no title is
  refused by `round.source.commons.category.invalid` before Commons is asked.
- **Decided (user, 2026-11-30): a failed reading's version stays current, and the last version read is kept.** The
  version stays current after a failed reading, so its Retry (pinned to it) works; but the round's newest version
  that was read successfully is never deleted by `retain`'s three-version limit while the current one is a Commons
  category's (`RoundSourceSnapshot.lastRead`). Until a new reading succeeds, the summary (review and Rounds pages)
  shows that version's counts and links its lines (`Summary.shownId`), and the review page its fill's left-out files,
  with the newest reading's state: under way (its job queued or running), failed (its reason; Retry is beside the
  round's job status, for its admins), or not read (cancelled, or no job). A proposed version's state is its source
  preview's. The reading shown (`RoundSourceSnapshot.shownReading`) is the newest version with lines and no applied
  version of another mode after it (`lastRead`), and only while the current version is a reading of the same
  categories again: its fill is "Distribute new files"' or "Find the matching files again"', not a re-apply's (review
  of #263). A version doesn't record its categories, and a re-apply or a source edit may change them, so after one the
  round shows the new reading's state alone, never another category's counts as its own. `retain` keeps `lastRead`
  while the current version is a Commons category's (the version it writes has no fill yet to tell a re-read from a
  re-apply); the entries export and the lines page follow the version shown. "Count new files" gives the time the version was read: the
  end of the source preview an R4 apply promoted (the apply reuses its listing), else of the version's first done fill
  (the one that read it); else it says it is being read, failed or not read (`RoundSourceSnapshot.categoryCountBasis`).
  A re-apply that posts no source and changes a Commons category round's categories reads them as a new version (its
  old version lists the old categories, which its filter takes as given), or is refused without a category to take. A category's name is checked without its `Category:` prefix, by the form
  and the job alike (`WikiTitle.isLegalCategory`).
- **Tests:** `services.distribution.CommonsCategoryIntakeSpec` (a stubbed Commons category: its files in order, a
  contest file, files outside the contest, a small one, one marked deleted, one Commons no longer has; the
  checkbox ticked and unticked; the upload-date rule's early, unknown and in-window files; count and fill agree;
  Distribute new files reads the category again and keeps "Also add"; empty, over the limit by count and by
  listing; refused by its count before any category is listed or read as a filter; "in both" and "leave out" read
  only the second category; "either" takes a file of both once; Commons failing to count or list it, then Retry;
  Retry after an empty category's refusal; no category refused; a source preview's Added against a re-apply of the
  same source on a twin round in review, the round untouched; a preview's Retry lists the category again). `controllers.CommonsCategorySourceSpec` (the form's two labels and the box; saved with the one button,
  the review's summary and the lines' page; linked when ticked, not when unticked; a name without its namespace taken as the category; none refused;
  an organizer, a juror, another contest's admin, an inactive member refused, signed out sent to sign in; no
  CSRF token refused; nothing written).

**Decided (user, 2026-11-30): a Commons category round reads its category again.** "Distribute new files" and
"Find files again" on a `commons_category` round save a new version read from Commons and add its eligible new
files, as built; files that left the category stay in the round. The alternative, keeping the version read when the
round was saved (a fixed snapshot, as a pasted list), was not taken: a live category is the point of taking one.
"Count new files" counts the current version without reading Commons, so it may show fewer files than the
distribute then takes; the guide (`round-files.md`, "Distributing new files") says so.

## Decisions to record before implementation

1. **Category intake.** Approve the first slice using the existing contest set and the R6 direct Commons intake. For direct intake, decide whether confirmed files also enter the contest's shared file inventory. Label the two scopes separately wherever both are offered.
2. **List permissions and exceptions.** Confirm that a deliberate round list can refer to valid Commons files outside the contest's current set, like existing Add files. Decide whether specific rules such as COI or date are hard blocks or can be overridden by an authorized admin with a recorded reason. *Decided (user, 2026-11-29): both as built; hard blocks, no override (decision 3 above).*
3. **Live changes.** Approve the proposed preview-and-pause flow and the default of keeping voted files. Confirm the no-vote/no-downstream correction rule for rating/criteria. Separately decide whether to allow excluding a departing juror's votes or exposing a new stats visibility setting. *Decided for source and filter edits (user, 2026-11-30): "yes, should be able to remove files from round".* A source or filter edit on a distributed round may remove files, as the edit rules table above says, following D16/D16a: no row is deleted; removal happens only after a preview; an unvoted file leaves on confirmation and its open assignments are removed; a voted file is shown separately and leaves only through an explicit disqualify choice, its votes kept aside. This supersedes D19 ("filter edits after distribution only add files", [two-step plan](2026-11-02-round-images-two-step.md)) for distributed rounds. Still open: the rating/criteria correction rule, excluding a departing juror's votes, and a stats visibility setting.
4. **Eligibility.** Approve first Commons upload as the initial date rule, strict handling of unknown metadata, the local date boundary and the use of a contest timezone. Confirm whether any contest needs capture date. *Decided (user, 2026-11-30): first upload, strict, local days in the contest's timezone; see R3.*

## Checks and related work

- Exercise create, review and apply from their normal UI entries, including the case where an organizer used to accidentally match every file. Cover existing records and queued jobs, stale forms, duplicate submissions, deletion/rename and partial failures. Test round scope, negative authorization and CSRF on any new endpoints.
- For implementation read [secure coding](../security/secure-coding.md), [DB practices](../db/practices.md) and [UI practices](../ui/practices.md), consult Modern Web Guidance before frontend changes, use the review checklists, and run affected controller, job, DAO and browser specs and `testOnly security.*` using the shared sbt lock. Update the corresponding guide pages and user stories with each release.
- Remaining entries in the broad parity plan continue on their own tracks: damped score and extra statistics (7–8), faves and juror flags/tags (18–19, 26), ranking/Schulze and publishing (20–21). WLX galleries already let jurors vote in any order (17), and the formula guard already exists (25). [Round tags](2026-11-19-round-tags-brainstorm.md), [pre-jury and roles](2026-11-10-roles-prejury-montage.md) and the API investigation cover adjacent work. The import/export work here can support migration between tools without requiring an API facade.
