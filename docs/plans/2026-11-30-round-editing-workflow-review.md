# Round creation and editing: workflow review from an admin's point of view

**Status:** review, 2026-11-30; all eleven questions decided by the maintainer the same day
([Decisions](#decisions)); the [Work order](#work-order) groups the blocker and should-fix findings
into PRs. **Built (2026-12-03):** every group of the work order is on master and was in 26.12.1 (deployed
2026-12-02): G1 in #262, G2 in #261, G3 in #263, G4 #269, G5 #268, G6 #274, G7 #273, G8 #277, G9 #275 (V123),
G10 #272; W1 #291, W2 and W3 in #294. Still open, the later findings listed at the end and, from W2/W3's PR,
"Previous rounds" vs "Previous round(s)", the five names for one search for files, and finding 9 (finding the
matching files again from the review page and the form); they are picked up as their own PRs, not by this file. Nothing was run: this review reads the code, templates, scripts, messages, user guide
and the open PRs (#258, #261, #262, #263, #264).
- Baseline: `master` at `0e312b80` (#257). The PRs at their heads of 2026-11-30; #263 at `34a8ff05`.
- These decisions are not findings by themselves: the
  [parity plan](2026-11-28-round-editing-parity.md), the
  [source preview plan](2026-11-30-round-source-preview.md), the
  [membership apply plan](2026-11-30-round-membership-apply.md), and the quorum plan in #261. When a
  decision causes a concrete problem, the finding names the decision.

**Severity:** **B** blocks the release; **S** should be fixed before the release; **L** can wait.

**"Where"** says `master` or the PR the finding belongs to, so it can go to that PR's builder. Line
numbers are of `master`, or of the PR's version of the file.

**Security:** no authorization, CSRF or data-exposure problem was found. The checks covered:
permissions and the 404s for a juror of the open round, CSRF on the new POSTs, no contest switch
on a POST, ids-only log lines, formula-safe CSV and `noStore` on downloads.

**Counts:** 1 blocker, 43 should-fix, 23 later (67 findings).

## Lifecycle steps

| # | Step | Built in | Findings |
|---|---|---|---|
| 1 | Create: name, track, directions, note, deadline, File source, Filters, Upload dates, vote filters and the cut, extra files; then **Save and find matching files** | master; CSV list #258; Commons category #263; leave-page warning #264 | F01–F10, F32, F40–F54 |
| 2 | Check the matching files (review page); **Re-apply filters** | master | F60, F67 |
| 3 | Jurors and file distribution; **Distribute to jurors** | master | F55, F63 |
| 4 | Running round: start, stop, edit name, directions, note, deadline, score rule | master | F11, F12, F15 |
| 5 | Jury changes: add, reassign, top-up; jurors per file | master; quorum #261 | F07, F14, F33–F39 |
| 6 | **Edit source and filters…** and its preview (`round_source_preview`) | master (unlinked); link and apply form #262 | F04, F21–F31 |
| 7 | Apply (`round_membership`): phases, Retry, Cancel, half applied, root's Abandon, `retriesAfterCommit` | master (A1); form and progress #262 | F15–F20, F23 |
| 8 | Disqualification by a source change (`dq_code = source`, `vote_aside`) | master | F16, F19 |
| 9 | Upload period, first-upload rule, files from outside the contest | master (V121) | F02–F04, F32 |
| 10 | File list (CSV), its line report, the round's entries export | #258 | F40–F50 |
| 11 | A Commons category as the source | #263 | F51–F54 |
| 12 | Finish a round and go on to the next (lineage plan) | master: Stop only, no Finalize | F10, F13 |
| 13 | Two admins at once, jobs running, what a juror sees | all | F09, F11, F12, F16, F22, F39 |

## Findings

### master: creating and setting up a round

**F01 (S) A literal "?" in a checkbox label and in instructions.**
- **Where:**
  - master `app/views/editRound.scala.html:420-421`
  - `conf/messages.en:382`, `:406`, `:410`, `:1194`
  - `public/javascripts/round-form.js:257-266`
- **Path:**
  1. Edit a distributed round. The checkbox reads "Distribute ? new files".
  2. Press **Count** (`count.new.files` = "Count"). The number appears in a separate span; the label keeps "?".
- **Problem:** refusals tell the admin to "tick “Distribute ? new files”" (`round.start.refused.incomplete`, `.cancelled`, `round.juror.add.next.votes`). Other texts say "Distribute new files". All four languages have the "?".
- **Fix:** label the box "Distribute new files" and the button "Count new files"; show the count beside them; quote the same label in the messages.

**F02 (S) "Add extra files" says it ignores the filters, but the upload-date rule still applies.**
- **Where:** master `conf/messages.en:387` (`add.files.help`); parity plan R3 decision 4.
- **Path:** a round with an upload-date rule → paste a file uploaded after the period under **Add extra files** → Save.
- **Problem:** the help says "The files are added to the round whatever its filters". Under decision 4 the date rule is a hard block for extras. The admin learns this only from the job's report.
- **Fix:** "…whatever its filters, except the upload dates: a file outside them is left out and reported."

**F03 (S) A refusal sends admins to a root-only button.**
- **Where:** master `conf/messages.en:2435` (`round.upload.topn.unchecked`).
- **Path:** a top N with a date rule, some ranked files unchecked → Save.
- **Problem:** "Root's Check first uploads records them now; or tick Save anyway". An admin has no such button.
- **Fix:** "…or ask the tool's administrators to check first uploads; or tick Save anyway".

**F04 (S) The upload-date rule of a distributed round can't be changed anywhere, but the form says it can.**
- **Where:**
  - master `app/views/round/edit/uploadDates.scala.html:72-77`, `conf/messages.en:2396` (`round.upload.locked`)
  - #262 `app/views/round/sourceEdit.scala.html`: no upload-date section
  - parity plan R3, unchecked bullet "show and apply the same rule there"
- **Path:**
  1. On a running round's form, Upload dates reads "A distributed round's rule will be changed with its file source."
  2. With #262, open **Edit source and filters…**.
  3. There is no Upload dates section there.
- **Problem:** the text promises a step that doesn't exist. On master the text is ahead of the code; with #262 it points to a page without the field.
- **Fix:** now: "Can't be changed once the round is distributed." Later: add the rule to the source edit page (the R3 follow-up).

**F05 (L) "Category within contest files" has no field of its own.**
- **Where:** master `app/views/round/edit/sourceChoice.scala.html:26-27`, `conf/messages.en:2281`.
- **Path:** choose **Category within contest files** → the panel says "Enter the category in Only files in category, under Filters" → scroll down to Filters to find the box.
- **Problem:** the choice and its input are in different sections. With #263 there are two category choices, and only one of them names the field.
- **Fix:** move (or mirror) the category box into the choice's panel.

**F06 (S) Error references go to "the organizers".**
- **Where:** master `conf/messages.en:393-394`, `:1296`, `:2134`, `:2348-2349`.
- **Path:** any failed creation, distribution, re-apply, top N or preview shows "…tell the organizers this reference".
- **Problem:** the reader is the admin. Organizers are the read-only role below admins. `round.find.again.failed.reference` (`:419`) and the guide say "the tool's administrators (root)".
- **Fix:** "send the tool's administrators this reference" everywhere.

**F07 (S) Wrong advice for files waiting for a juror.**
- **Where:** master `conf/messages.en:1235` (`round.juror.reassign.waiting`); `app/controllers/RoundController.scala:876`.
- **Path:** reassign a juror's files. The result says some "wait for a juror… “Distribute new files” can give them out".
- **Problem:** only **Also give out the N files waiting for a juror** gives them out. `round.juror.add.waiting.left` and the guide say so correctly.
- **Fix:** "…tick “Also give out the files waiting for a juror” on the round form."

**F08 (L) Cancel throws away unsaved changes without asking; Reset asks.**
- **Where:** master `public/javascripts/round-form-draft.js:208-212` and `:217-218`.
- **Path:** edit fields → **Cancel**.
- **Problem:** the draft is discarded with no question. **Reset form** asks "Discard your unsaved changes and reset this form?".
- **Fix:** ask the same question on Cancel when the draft has changes.

**F09 (L) Two admins on one round: the last save wins silently, and a restored draft can bring back old values.**
- **Where:** master `RoundController.saveEdit` (`app/controllers/RoundController.scala:816-850`, no stale check); `public/javascripts/round-form-draft.js:169-178` (restores `after` without comparing `before` to the page's value).
- **Path:**
  1. Admin A opens the form and edits the directions.
  2. Admin B saves new directions.
  3. A comes back in the same tab (draft restored) and saves.
- **Problem:** B's change is overwritten, with no notice. Only the change log shows it.
- **Fix:** restore only fields whose `before` equals the page's value (else say "changed by someone else since"). Optionally, post the round's settings hash and refuse a stale save.

**F10 (L) A next round can be created from a round that is still open, without a warning on the form.**
- **Where:** master `app/views/round/edit/previousRounds.scala.html`.
- **Path:** round 1 is still running → Add round → Previous round(s): round 1 → Save.
- **Problem:** the form says nothing. The warning comes only at Distribute (`round.review.prev.changed`), and votes cast after the distribution don't reach the new round (`round.juror.add.next.votes`).
- **Fix:** a note under the choice: "Round 1 is still open: votes cast after this round is distributed won't change its files."

### master: running a round

**F11 (S) A round paused by a job shows as stopped, with Start and no Stop.**
- **Where:** master `app/views/rounds.scala.html:142` (`startStop(round.active, …)`), `app/db/scalikejdbc/Round.scala:786-802` (`setActiveGuarded`).
- **Path:**
  1. A juror add, reassign, source change (or with #261, a quorum change) runs on an open round.
  2. The Rounds page shows Active "No" with the Start button.
  3. To stop the round meanwhile, the admin has no Stop.
  4. Pressing Start records `active_before_freeze` with no message, and the row still reads "No".
- **Problem:** the state is shown wrong ("stopped" while it is paused for a few minutes), and the action offered is the wrong one.
- **Fix:** for a frozen round, show "Paused – files being updated" and offer the action for its `active_before_freeze` state, with a flash saying it takes effect when the job ends. Decided, [Q13](#decisions): record the choice and apply it at release.

**F12 (L) Jurors are told a pause takes "a few seconds".**
- **Where:** master `conf/messages.en:1161`, `:1163` (`vote.error.paused`, `round.paused.text`).
- **Problem:** a source change keeps the round frozen through the whole recheck, the remove windows and verify. On a large round that is minutes.
- **Fix:** "this may take a few minutes".

**F13 (L) Refusals mention a "finished" round that can't exist; there is no Finalize, Create next round or Delete.**
- **Where:** master `conf/messages.en:2341`, `:2355`; #261 `round.quorum.refused.not.editable`; `Round.Status.Finalized` is never written.
- **Path:** an admin ends a round with Stop only. The guide's "The life of a round" step 5 ("create it from these results") has no button. A mistaken round can't be removed.
- **Problem:** refusals list "finished" as a reason, but the admin can never reach that state. Finalize, Cancel, Reinstate and Delete are decided in the [lineage plan](2026-11-10-round-lineage.md) (decisions 9 and 12) but not built.
- **Fix:** drop "finished" from the texts until Finalize exists. Keep the lineage plan's order.

**F14 (L) A half-applied round still takes juror adds and reassigns.**
- **Where:** master `app/services/distribution/RoundRebalanceService.scala:79-135` (no `requireNotHalfApplied`).
- **Problem:** files about to leave are handed out to a new juror, then taken back by the Retry's `remove`.
- **Fix:** refuse with `round.membership.half.applied`, as a preview, an apply and **Distribute new files** are refused.

### master: applying a source change (A1)

**F15 (S) A half-applied change blocks every round-form save, including name, directions and deadline.**
- **Where:**
  - master `app/controllers/RoundController.scala:825-828` (`requireNotHalfApplied` in `saveEdit`)
  - #261 `:829` (`RoundJobGate.requireNotHalfApplied`, the same for quorum)
  - `conf/messages.en:2360`; #261 `docs/user/round-jurors.md:195-197` (doesn't list the form)
- **Path:**
  1. An apply fails after `commit`.
  2. The admin wants to tell jurors the deadline moved, and saves the form.
  3. The reply is "A change of round 3's files is half applied. Retry it…; if that isn't possible, ask root to abandon it."
- **Problem:** the Retry check (`retryPossible`: editable, the source version, the settings hash) doesn't read the name, track, directions, note or deadline. Blocking them is wider than the reason for the gate. A non-root admin whose Retry is refused can't update the jurors' directions until root acts.
- **Fix:** gate only the fields in the settings hash (filters, conflicts of interest, new files, re-apply). Save the others.

**F16 (S) After a failure past `commit`, jurors vote again on a half-changed round, and "disqualify" also sets aside their new votes.**
- **Where:**
  - master `app/services/distribution/RoundMembershipHandler.scala:463-471` (`end`: released on failure)
  - `:394-396` (`leave` = failing files with work recorded, when `voted = disqualify`)
- **Decisions in conflict:** membership plan decision 1 ("on failure the round returns to active or stopped") against parity plan R4 bullet 3 ("keep the round closed to jurors while membership is partial").
- **Path:**
  1. The admin applies with "Disqualify them".
  2. The job fails in `remove`, and the round reopens.
  3. A juror rates a file from the "Leaving, no votes" set.
  4. The Retry disqualifies it and sets the new vote aside (counted as `votedAfterCheck`).
- **Problem:** the juror's fresh vote disappears from the round. The admin chose to disqualify only the files the preview listed as voted.
- **Fix:** decided, [Q1](#decisions): a file that got its first vote after the recheck stays, whatever the voted choice, and the job's result lists it.

**F17 (S) A failed final check says "Retry checks again", but a Retry repeats the failure.**
- **Where:** master `job.error.membership.verify`, `RoundMembershipHandler.lastResort` (verify failures are a last resort).
- **Problem:** the admin retries in a loop. Nothing says that only root can end it.
- **Fix:** "…If a Retry fails again, ask the tool's administrators to abandon it."

**F18 (S) The change log calls a source change and root's Abandon "filters re-applied".**
- **Where:** master `app/services/distribution/RoundMembershipService.scala:81` and the handler's `commit` (`ContestChangeJdbc.RoundFiltersReapplied`); text `round.change.round_filters_reapplied`.
- **Problem:** an Abandon reads "Round 3: filters re-applied by …" followed by root's reason. #262's `docs/user/statistics.md` documents this instead of fixing it.
- **Fix:** a text per path: "source and filters changed by {1}", "change of files abandoned by {1}".

**F19 (L) The Abandon help promises a "put back" that isn't built.**
- **Where:** master `conf/messages.en:2363` ("…can be put back later"); PR B, not built.
- **Problem:** nothing in the UI requalifies `dq_code = source` files today.
- **Fix:** "…can be put back once that is built", or drop the clause until PR B.

### #262: the Edit link, the apply form and its progress

**F20 (B) An apply that is out of date at `commit` ends in a Retry/Cancel loop with no way to preview again.**
- **Where:**
  - #262 `app/controllers/RoundSourcePreviewController.scala:359-364` (`applyHolds` holds the preview for a Failed apply) and `:387`
  - master `app/services/distribution/SourcePreview.scala:326` (`staleness` has no "votes" reason)
- **Path:**
  1. Preview a change on an open round.
  2. A juror votes on a file under "Leaving, no votes".
  3. **Apply the change**. The job fails at `commit` with "The preview is out of date: the round, its votes or its settings changed since. Preview the change again."
- **Problem:**
  - The preview page shows neither the form nor **Preview again**, and has no stale banner and no link to the edit page.
  - It offers Retry: Retry pauses the round again and fails the same way.
  - Cancel brings back the apply form, which fails again.
  - `round.source.apply.help` promises "…you preview again". On a busy round this is the most likely outcome of an apply. A list source must be pasted again.
- **Fix:** end a `StaleKey` failure as out of date: no Retry, and **Preview again** shown (`againFields`).

**F21 (S) An applied preview always says "This preview is out of date".**
- **Where:** #262 `app/views/round/sourcePreview.scala.html:86-104`.
- **Problem:** the apply wrote the new source and settings and its follow-up added files. So all three stale reasons show next to "Applied: …", and the admin's own change looks undone.
- **Fix:** no stale banner once `applyJob` is done, or "Applied on {date}; the round has changed since."

**F22 (S) A second admin's preview silently opens the first admin's running preview.**
- **Where:** master `app/services/distribution/SourcePreviewService.scala:56` → `RoundSourcePreviewController.scala:223`; also #262's **Preview again**.
- **Problem:** admin B's settings are dropped with no message. When the job ends, B gets an apply form for A's change.
- **Fix:** back to B's form with "Another preview of round N is running; yours was not started".

**F23 (S) Half applied: the link is still offered, and the state is not said where the admin looks.**
- **Where:**
  - #262 `app/views/roundReviewHead.scala.html:35-42`, `app/views/editRound.scala.html:124` (`sourceEditOffered` doesn't check `halfApplied`)
  - #262 `app/views/round/sourcePreview.scala.html:45`
- **Path:** an apply fails after `commit` → the review page says only "…applying it failed (date)" → **Edit source and filters…** opens the form → after filling it, the POST is refused.
- **Problem:** on the preview page the text says "Retry it (its job on the Rounds page)", although the Retry button is just above it.
- **Fix:**
  - Hide the link while half applied.
  - Show `round.membership.half.applied` on the review page and the round form.
  - Drop "(its job on the Rounds page)" where the button is shown.

**F24 (S) A newer preview can't be found once the round has had an apply.**
- **Where:** #262 `RoundSourcePreviewController.scala:468-469` (`latestChange`).
- **Path:**
  1. An apply finished last week.
  2. Today the admin previews a new change and leaves the page.
  3. The review page says "Latest change of source and filters: applied {old date}" and links the old preview.
- **Problem:** nothing links today's preview, so the admin must fill in the form again.
- **Fix:** show the newer of the latest apply and the latest done preview, or both.

**F25 (S) The edit form's Filters still say they can't be changed.**
- **Where:** #262 `app/views/editRound.scala.html` (the new source line) against master `conf/messages.en:2168` (`round.filters.locked`).
- **Problem:** under the new **Edit source and filters…** link, the Filters section of the same page says "The round's filters can be changed only while it is waiting for review, with no votes and no job running."
- **Fix:** for a distributed round: "Change them with Edit source and filters… above".

**F26 (S) An admin who is also a juror of the open round gets no link and no reason.**
- **Where:**
  - #262 `RoundSourcePreviewController.scala:448-450`, `:475-477` (`mayEditSource` needs `othersVotesVisible`)
  - #261 `app/views/roundStatTable.scala.html:173` (`others && quorumOffered`)
- **Path:** in a small contest the admin is one of the jurors. They open their running round's form or statistics.
- **Problem:** **Edit source and filters…** and the quorum **Change…** aren't shown, and nothing says why. The rule itself (own votes only) is right.
- **Fix:** in place of the link: "You are a juror of this round: another admin, or root, changes its files and jurors per file."

**F27 (L) The apply result leaves out the added files and mixes in English.**
- **Where:** #262 `sourcePreview.scala.html:49`, `round.source.apply.done`, `views.JobStatusText`.
- **Problem:** an add-only change reads "Applied: 0 files without votes left the round, 0 … disqualified, 0 … kept", then "Distribute new files: Done", where "Done" is English in every language.
- **Fix:** add the added count; label the follow-up "New files given to jurors: {status}", with the status localized.

**F28 (L) "A newer preview of this round exists" has no link.**
- **Where:** #262 `RoundSourcePreviewController.scala:387`.
- **Problem:** the admin can't open the newer preview from there. **Preview again** makes a colleague's preview out of date in turn.
- **Fix:** link `latestPreview` and offer it before **Preview again**.

**F29 (L) The guide offers Preview again for a round that is no longer distributed.**
- **Where:** #262 `docs/user/round-files.md:326-327`.
- **Problem:** `offered` needs `changeable`, so no button is shown in that case.
- **Fix:** drop that case from the sentence.

**F30 (L) Smaller gaps on the edit and preview pages.**
- **Where:** #262 and master `app/views/round/sourceEdit.scala.html:47`.
- **Problem:**
  - The link is offered while a job of the round runs; the form is refused only after it is filled in (`round.source.preview.busy`).
  - The apply form is shown while the round is busy; the POST returns 409.
  - The preview page has no link back to the round.
  - The source edit page doesn't load `round-form-draft.js`, so edited filters are lost without a warning.
  - Its Cancel goes to the review page, not to the round form the admin came from.
- **Fix:** hide or disable while busy; add the links; load the draft script there.

**F31 (L) Translation wording.**
- **Where:** #262 `conf/messages.uk`, `conf/messages.ru`.
- **Problem:**
  - uk: the link "Змінити джерело і фільтри…" doesn't match the title "Редагувати джерело і фільтри".
  - ru/uk: the new keys say "оценки/оцінки" for votes, where `round.source.apply.stale` says "голоса/голоси".
  - ru: "Просмотреть снова" sits beside "Посмотреть изменение".
  - `round.membership.refused.linked.busy` and `.excluded.busy` take `r.description`, so a named round reads "Round Final selection, which…".
- **Fix:** align the words; pass the number and the name.

### #264: the leave-page warning

**F32 (S) Upload dates (and #258's file field) still don't warn or come back with the draft.**
- **Where:** #264 `public/javascripts/round-form-draft.js:7-11`.
- **Path:** choose **Custom upload range**, enter days → follow a link → no "leave page?" question; Back → the days are gone.
- **Problem:** `uploadRule`, `uploadFirstDay`, `uploadLastDay` and `uploadSaveAnyway` aren't in `editable`. #258's "Also add these files to the contest's files" box and CSV file input need the same check. A file can't be restored, so #258 should say "choose the file again".
- **Fix:** add them in #264 (the same theme). #264 otherwise works as intended: a successful save clears the draft, and a refused one keeps it.

### #261: jurors per file

**F33 (S) The round form still says jurors per file is locked, under another name.**
- **Where:** master `app/views/editRound.scala.html:277-282`, `conf/messages.en:2170`, against #261 `roundStatTable.scala.html:173`.
- **Path:** open a running round's form. **File distribution** is read only, with "Chosen with the round's jurors, on its jurors page, before its images are distributed."
- **Problem:**
  - The statistics page now has "Jurors per file: 2 — Change…".
  - One setting has two names: "File distribution / Each file to all jurors" and "Jurors per file / Every file to all jurors".
  - The two controls offer different ranges: 1 to jurors − 1, and 1 to max(eligible, N).
  - The form has no link to the change (help-link principle).
- **Fix:** add "Change…" beside the locked field on a distributed round, and use one name for the setting.

**F34 (S) "No juror gets their own file" holds only for the fill and the top-up.**
- **Where:**
  - #261 `docs/user/round-jurors.md:169-170`, `round.quorum.short`
  - master `RoundRebalanceHandler.scala:1205`, `RoundReassign.scala:264`
  - `conf/messages.en:1253`, `:1255`
- **Decision:** D2 of the quorum plan (fill and top-up only).
- **Path:**
  1. The preview says some files "can't reach 2 jurors: … because its author is a juror (no juror gets their own file). They wait for a juror."
  2. **Add juror…** gives waiting files to the new juror first, with no author check. **Reassign files…** may give them to the author.
- **Problem:**
  - "N files waiting for a juror" counts author-blocked files that the top-up now skips, so the number never drops.
  - `round.waiting.topup.help` was not updated.
- **Fix:** decided, [Q6](#decisions): the rule extends to Add juror, Reassign and the waiting count; a file only its author could take is reported as such.

**F35 (S) The hint for stopped jurors' tasks points to a button that isn't there.**
- **Where:** #261 `app/views/round/quorum.scala.html:115-117`, `round.quorum.departed`.
- **Problem:**
  - On a stopped round (allowed) the page says "use “Reassign files…” on the statistics page". Reassign is offered only on a running round, and is an icon button whose name is only a tooltip.
  - "Stopped jurors" also counts jurors without an active membership.
- **Fix:** show the sentence only on a running round; name the button as it looks; say "stopped or no longer jurors".

**F36 (S) "The ticks changed" on a page without ticks.**
- **Where:** #261 `quorum.scala.html:134` reuses `round.juror.preview.stale`.
- **Fix:** a new key in all four files, e.g. "The number changed: click “{0}” first."

**F37 (S) "Change to Every file to all jurors".**
- **Where:** #261 `quorum.scala.html:143`, `RoundQuorumController.scala:56-61`.
- **Problem:** `round.quorum.to.all` is substituted into `round.quorum.confirm`, `.queued` and `.done`, giving "Changing round 3's jurors per file to Every file to all jurors: queued." (ru: "Изменить на Каждый файл — всем членам жюри").
- **Fix:** a `{1,choice,0#all jurors|…}` pattern, as `round.quorum.now` has.

**F38 (L) Smaller points on the quorum page.**
- **Where:** #261 `quorum.scala.html:53-57`; `RoundQuorumController.scala:64`; `RoundRebalanceHandler.scala:201-202`.
- **Problem:**
  - The select opens on "Every file to all jurors", not the current number, so a quick "Show what this does" previews the largest change.
  - The busy refusal is shown twice.
  - The job label uses the round's database id, shows "0" for "all", and is English only.
  - `round.juror.add.pause` is shown for stopped rounds too.
  - "too few for 0 per file".
- **Fix:** preselect `round.distribution`; skip the duplicate notice; use the round number and a message key.

**F39 (L) Jurors aren't told, and the preview has no per-juror effect.**
- **Where:** #261; `LargeViewController.scala:99`.
- **Problem:** a juror whose open task was trimmed gets the generic "not found" page. Raising N gives finished jurors new files without notice. The admin can't see who gains or loses how many tasks.
- **Fix:** per-juror added and removed counts in the preview; a specific "this file is no longer yours in this round".

### #258: CSV file lists and the entries export

**F40 (S) Typing into the empty box silently replaces a long saved list.**
- **Where:** #258 `app/views/round/edit/sourceChoice.scala.html:48-52`, `RoundController.scala:1543-1544`, `docs/user/round-files.md:70`.
- **Path:**
  1. Re-apply a list round whose saved list is too long to show.
  2. The box is empty, with "…is kept as it is. To change it, upload a new CSV file."
  3. The admin types a few names, thinking they are added, and saves.
- **Problem:** the typed lines become the whole list, without a warning. The guide says the list "stays as it is … unless a new file replaces it".
- **Fix:** disable the box while the list is kept, or refuse typed text with a message.

**F41 (S) The source edit page says "upload a new CSV file" but has no file field.**
- **Where:** #258 `sourceChoice.scala.html:50-52` (the note is outside `@if(fileUpload)`), `RoundSourcePreviewController.scala:146-149`, `:161`.
- **Problem:** a dead end for a distributed list round with a long list, and typing replaces the list (F40).
- **Fix:** a note for this page, or a file field there.

**F42 (S) A CSV over 10 MB gets the "don't paste" message.**
- **Where:** #258 `FormFileParser.scala:79-80`, `ErrorHandler.scala:52-53`, `conf/messages.en:2449`.
- **Problem:** the admin uploaded a file and reads "…can't be typed or pasted: upload it as a CSV file (up to 10 MB) instead."
- **Fix:** a separate key: "The file is over 10 MB…".

**F43 (S) The upload limit holds every round save, and the message blames "lists".**
- **Where:** #258 `editRound.scala.html:153` (always multipart), `FormFileParser.scala:57`, `conf/messages.en:2450`.
- **Path:** two admins upload large CSVs on slow connections → a third admin, in any contest, renames a round → "Other lists are being uploaded right now. Wait a moment and save the form again."
- **Problem:** the message is on an error page whose only link is "Go to the start page".
- **Fix:** take a permit only for a large body or a file part. Reword the message and link back to the form.

**F44 (S) "Also add these files to the contest's files" does nothing for files already in the round; the log records the request, not the result.**
- **Where:** #258 `RoundDistributionHandler.scala:916`, `RoundService.scala:185`, `conf/messages.en:2460-2462`, `round-files.md:90`.
- **Path:**
  1. Create a list round with the box unticked.
  2. Re-apply with it ticked: the files already in the round are not linked.
  3. Or, with a shared contest category, follow the advice to "Import the contest's files first", then re-apply: still not linked.
- **Problem:** the change log says "→ Yes" even when the job links nothing.
- **Fix:** decided, [Q7a and Q7b](#decisions): a stored round setting that every fill uses; ticking it links every round file from outside the contest, and the log records the count actually added.

**F45 (S) The upload help contradicts the refusal.**
- **Where:** #258 `conf/messages.en:2442` against `:2453`.
- **Problem:** the help says "Its rows replace the box's lines". The server refuses a file together with typed text ("A file and a typed list were both sent…"), and the file must be chosen again.
- **Fix:** "Leave the box empty when you upload a file."

**F46 (S) The shared-category message names the wrong thing.**
- **Where:** #258 `conf/messages.en:2462` (all four files).
- **Problem:** "…they come from a category another contest has too". It is the contest's files that come from the shared category, not the round's.
- **Fix:** "Not added: this contest's files are a category another contest uses too…".

**F47 (S) Uploading an entries export as a list also takes disqualified and deleted files.**
- **Where:** #258 `RoundSourceController.scala:112+` (every `round_image` row), `docs/user/results.md:127`, `docs/testing/stories.md:89` ("takes the same files").
- **Problem:** the guide promises a round-trip. A new round from the export brings back files disqualified as conflicts of interest or by a source change.
- **Fix:** decided, [Q8](#decisions): reading an export as a list takes only rows with status `in`; the line report lists the skipped rows and why.

**F48 (L) The 413 and 503 pages are dead ends, and Back loses the chosen file.**
- **Where:** #258 `ErrorHandler.scala:52-56`.
- **Fix:** a "Back to the round form" link; after a draft restore, "choose the file again".

**F49 (L) The line report hides a bad `file_id` and disagrees with itself.**
- **Where:** #258 `roundSource.scala.html:56`, `RoundSourceController.scala:96`.
- **Problem:** a `badid` line doesn't show the value given. `outcome` and `status` disagree (`unresolved`/`mismatch`, `unreadable`/`badid`).
- **Fix:** show `givenIdText`; one outcome column.

**F50 (L) #258 wording and missing aids.**
- **Where:** #258 `conf/messages.*`, `docs/user/results.md`, the round form.
- **Problem:**
  - `round.source.list.too.long` shows 10,485,760 characters, which is unreachable by typing.
  - ru/uk drop "about" in "about 30,000"; the figure assumes Latin names.
  - `results.md` calls `added_how = list` "a pasted list", but it means Add extra files.
  - The download names differ from the existing `WLXJury_Round_<name>` pattern.
  - The kept-list note doesn't link to the list.
  - Ticking "Also add…" can't be undone and may switch the contest to its own category with no notice (decided, [Q9](#decisions): only after a confirmation).
- **Fix:** as listed.

### #263: a Commons category as the source

The branch's `33c48e48` already counts a category before listing it, and keeps "Also add these files to the contest's files" on a re-read, as the review of #263 asked. Those two points are not repeated here.

**F51 (S) "0 eligible" while the category is being read, and after a failed read.**
- **Where:** #263 `app/views/snippets/roundSource.scala.html:14-19`; `RoundSourceSnapshot.withListCounts` counts pending lines only.
- **Path:**
  1. Save a Commons category round and look at step 2 or the Rounds page while the job lists the category.
  2. Or: a **Distribute new files** read fails.
- **Problem:** with no lines yet the summary reads "Source: Commons category (0 eligible, 0 not eligible, 0 not found)". After a failed read, the empty version stays current, and its link opens an empty page.
- **Fix:** count a version that still needs its intake as pending ("being checked"). Make a version current only once its intake succeeded.

**F52 (S) Count shows a bare number that is not a fresh read.**
- **Where:** #263 `editRound.scala.html:440`, `RoundController.newFilesCount`; the parity plan's decision of 2026-11-30 (Count reads the current version).
- **Problem:** files were added on Commons, but Count says "0". The admin doesn't tick the box, though Distribute would take the new files.
- **Fix:** add a note: "from the last reading of the category; Distribute reads it again".

**F53 (S) Misleading messages.**
- **Where:** #263 `EditRound.scala:420-428`, `conf/messages.en`.
- **Problem:**
  - `round.source.mode.required` ("Choose a file source.") appears when the admin chose the Commons category but left the category empty.
  - `round.source.all.category` names only **Category within contest files**.
  - `round.source.commons.category.empty` ("The category {0} has no files on Commons.") is also shown for a misspelt category, and for one with only subcategories.
  - `…too.large` reads "The category Category:A, Category:B has…" and says "from a category" also for the contest-category source, which has no cap.
- **Fix:** a key at the category field; name both category choices; "…has no files directly in it, or doesn't exist (files of its subcategories are not taken)"; "The categories {0} together…", "…from a Commons category or a file list".

**F54 (L) The category's page still speaks of a list.**
- **Where:** #263 `app/views/roundSource.scala.html`.
- **Problem:**
  - Only the heading changed. The rest still says "Round file list", "The list's lines", "As entered", "Download the lines (CSV)".
  - The summary doesn't name the category.
  - The form shows no count for the choice.
  - Cancel takes effect only after the whole listing.
  - Older readings' reports disappear with the kept versions.
- **Fix:** keys for the category page; name the category in the summary.

### master: the user guide

**F55 (S) The Create round page no longer has the rating settings the guide lists.**
- **Where:** master `docs/user/round-create.md:21-24`, `:36`, `:49-52`; `docs/user/rounds.md:34-35`. The settings moved to `app/views/round/jurorsForm.scala.html:108-155` (#245).
- **Path:** the help link on the round form heading → the list shows Rating type, File score, Worst mark, Criteria and a criteria screenshot. None of these is on the page.
- **Fix:** move them to `round-jurors.md` "Choosing the jurors". List `round.review.rating.changed` among the refusals there.

**F56 (S) "The distribution of files" and "The life of a round" describe the old one-step flow.**
- **Where:** master `docs/user/round-create.md:57`; `docs/user/rounds.md:53-59`.
- **Problem:** "After you save a new round, the tool gives its files to its jurors… The round starts by itself". Now: save and find files → check them → jurors → distribute → the round opens.
- **Fix:** rewrite both with the three setup steps.

**F57 (S) "To work with other jurors, create another round".**
- **Where:** master `docs/user/round-create.md:45-46`.
- **Problem:** Add juror, Start and give a fair share, and Reassign exist.
- **Fix:** link `round-jurors.md#a-add-juror` and the reassign section.

**F58 (S) The help link on "Edit round" opens the creation section.**
- **Where:** master `app/views/editRound.scala.html:109`.
- **Fix:** a topic `edit-round` → `round-create.md#a-edit-round` in `app/views/HelpLinks.scala`.

**F59 (S) "Selected by at least X jurors (X from 1 to 6)" is wrong.**
- **Where:** master `docs/user/round-files.md:60-61`, against `app/views/round/edit/voteFilterChoices.scala.html:18-25`.
- **Problem:** the menu offers the thresholds the votes reached, each with "(N kept)".
- **Fix:** describe the menu as it is.

**F60 (S) Reinstating a setup through "Distribute new files" is stale; "Find the matching files again" isn't documented.**
- **Where:** master `docs/user/round-review.md:59-61`; `app/views/rounds.scala.html:141`.
- **Problem:** a round being set up has no jurors, so the box is locked (`round.new.files.locked`). The refusals already point to **Find the matching files again**, which no guide page mentions.
- **Fix:** document the button. Keep "Distribute new files" for rounds with jurors.

**F61 (S) The guide says "Stop" a juror; the buttons say "Pause/Resume the juror's voting".**
- **Where:** master `docs/user/round-jurors.md:57`, `:97`; `conf/messages.en:707-708`.
- **Fix:** decided, [Q10](#decisions): Pause/Resume everywhere for a juror.

**F62 (L) Labels that differ from the guide.**
- **Where:** master `docs/user/round-files.md:125`, `:239`, `:262`; `docs/user/round-create.md:88`.
- **Problem:** the guide says "Count new files" (the button reads "Count"), "No filter (keep rejected files)" (it reads "No filtering (N kept)"), and "Distribute N new files" (F01).
- **Fix:** follow F01; quote the labels as shown.

**F63 (L) The jurors form (step 3) has no help link to "Choosing the jurors".**
- **Where:** master `app/views/round/jurorsForm.scala.html:28-31`, `:88-91`.
- **Fix:** a `round-jurors` topic on the heading.

### master: translations

**F64 (S) ru/uk: the newer source and upload-date texts say "тур", the rest say "раунд".**
- **Where:** master `conf/messages.ru`, `conf/messages.uk`: 16 keys of V117/V121, e.g. `round.source.previous` ("Предыдущие туры", "Попередні тури") next to `previous.round` ("Предыдущие раунды").
- **Fix:** "раунд" in those keys. Check the five non-round keys with "тур" separately.

**F65 (S) fr: "file" translated as "image" in the distribution and filter labels.**
- **Where:** master `conf/messages.fr:310`, `:323`, `:348`, `:350-351`, `:372`, `:1262`.
- **Problem:** "Distribution d'image", "Chaque image à…", "Ajouter des images", next to texts that say "fichiers". Contests include video.
- **Fix:** "fichier(s)".

**F66 (L) ru/uk: two different words for "eligible / not eligible".**
- **Where:** uk `round.source.status.ineligible` "Не відповідає" against `.status.early` "Не підходить: …"; ru `.eligible` "Соответствует" against `.ineligible` "Не подходит".
- **Fix:** one pair per language.

**F67 (L) Ambiguous or awkward English.**
- **Where:** master `conf/messages.en:1290`, `:1132`, `:880`.
- **Problem:**
  - "Files added from a list … stay" and "From the pasted list: {0}" mean Add extra files. A **File list** source is looked up again on a re-apply.
  - `criteria.help` has "each rated on the round stars".
- **Fix:** "added with Add extra files"; "on the round's star scale".

## Cross-cutting issues

**Wording consistency** (the same thing under different names):
- **Files and images, in one setup flow.**
  - Step 2: "12 files match".
  - Step 3: "Images that passed the filters", "Images in each place".
  - The form's link: "Review images". The Rounds page column: "Images".
  - Round-related English says "image(s)" 48 times and "file(s)" 177 times.
  - Use "files" (decided, [Q11](#decisions)).
- **One search, five names:** "Save and find matching files", "Find the matching files again", "Re-apply filters", "the search for files", and "its images are being selected". "Re-apply filters" also re-applies the source and the upload dates.
- **File distribution and jurors per file:** "File distribution / Each file to N juror(s)" against "Jurors per file", and `round.membership.refused.jury` "check its jurors and jurors per file" (F33).
- **Pausing a juror:** Pause/Resume, Start/Stop and "stopped" are all used (F61).
- **The job column is headed "Distribution"** (`job.status`), although it shows juror adds, reassigns, source changes and quorum changes. Name it "Job".
- **Previous rounds:** "Previous rounds" (`previous.round`) and "Previous round(s)" (`round.source.previous`).
- **Who to ask:** "the organizers", "root", "the tool's administrators" (F06, F03, F17).
- **"Round {0}" with the description:** reads "Round Final selection" for a named round (F31).

**States with no way out for a non-root admin:**
- A change of files, or with #261 of jurors per file, half applied with no Retry possible: only root's Abandon ends it, and until then every round-form save is refused (F15, F17, F23).
- An out-of-date apply: Retry and Cancel loop (F20).
- A round left frozen with no job: root's Release only (`round.freeze.left`). The admin sees "held inactive" and has no action.
- A mistaken round: it can't be deleted or cancelled (F13, lineage plan decisions 9 and 12).

**Missing confirmations:**
- Cancel on the round form discards the draft (F08).
- Ticking "Also add these files to the contest's files" can't be undone and may switch the contest's category (F50).
- Start pressed on a round paused by a job is recorded silently (F11).

**Missing help links:**
- The jurors form heading (F63).
- The "Edit round" heading opens the creation section (F58).
- The locked **File distribution** field has no link to its change (F33).
- The half-applied message has no link to the guide's recovery section (F15).

## Decisions

All eleven questions of the review were answered; none is open. Qn is the review's question n.

- **Q1. Votes cast while a change of files is half applied (F16)** (maintainer, 2026-11-30).
  The round keeps reopening to its jurors after a failure. A file that got its first vote after
  the job's recheck stays in the round, whatever the voted choice, and the job's result lists such
  files. This settles the conflict with the parity plan's R4 bullet "keep the round closed to
  jurors while membership is partial", which is to be corrected to match (in G6 below).
- **Q2. What a half-applied round refuses (F15)** (maintainer, 2026-11-30). Only changes to the
  fields a Retry depends on: the source, the filters, the file distribution and the jurors per
  file. The name, directions, coordinator note, deadline and the other details save normally.
- **Q3. An apply found out of date (F20)** (maintainer, 2026-11-30). It ends in its own "out of
  date" state, not as a failure: nothing is changed and the round reopens. The page says the round
  changed since the preview and offers only **Preview again**, no Retry. Votes cast since the
  preview are a stale reason. Being built in #262 now.
- **Q4. Abandon (F15, F17, F23)** (maintainer, 2026-11-30). It stays root-only. The admin's page
  says "ask the tool's administrators" and shows the job's reference.
- **Q5. The upload-date rule of a distributed round (F04)** (maintainer, 2026-11-30). The
  `round.upload.locked` text is fixed now: the rule can't be changed once the files are out. The
  upload-date field on the source edit page comes later, as R4 PR C.
- **Q6. "Never a juror's own file" (quorum D2, F34)** (maintainer, 2026-11-30). It extends to
  Add juror, Reassign and the waiting count. A file only its author could take is reported as
  such, not as waiting.
- **Q7a. "Also add these files to the contest's files" is a stored round setting (F44)**
  (maintainer, 2026-11-30, with #263's review). A small migration stores it; the form shows it
  ticked; every fill uses it (a re-apply, the R4 source edit's follow-up and "Distribute new
  files"); the preview and apply page shows it and lets the admin change it; changes are logged.
- **Q7b. What ticking it links (F44)** (maintainer, 2026-11-30). Every round file from outside the
  contest, including files already in the round; the change log records the count actually added.
- **Q8. An entries export read as a list (F47)** (maintainer, 2026-11-30). Only rows with status
  `in` are taken; the line report lists the skipped rows and why; the export stays complete.
- **Q9. The contest switching to its own file list (F50)** (maintainer, 2026-11-30). Allowed after
  a confirmation: when a save would switch it, the round form asks the admin to confirm first. The
  help, the job's result and the change log say "the contest now uses its own file list (N files
  copied from Category:…)". The shared case stays refused.
- **Q10. A juror's state (F61)** (maintainer, 2026-11-30). **Pause/Resume** everywhere: buttons,
  messages in all four languages and the guide. Start/Stop is only for the round itself.
- **Q11. Files or images (cross-cutting)** (maintainer, 2026-11-30). "Files" across the round
  pages, their messages in all four languages and the guide; "images" only where it means
  pictures. French's "image" for "file" is fixed with it (F65).
- **Q12. An airtight pause** (maintainer, 2026-12-01). Not one of the review's questions: it came
  from the reviews of #261 and #262.
  - *Context:* a round is already paused while an apply or a jurors-per-file job runs, but the
    vote path's "is it paused?" check takes no lock. A vote checked just before the freeze can
    therefore be saved after it. The reviews of #261 and #262 kept finding variants of this ("a vote
    after the recheck", "a rating cleared before `ratedBefore`").
  - *Options considered:* A, an airtight pause; B, closing the round from the confirmed preview
    until the apply ends, which blocks jurors during the admin's review and still needs A at the
    moment of closing; C, a fix per case.
  - *Chosen: A.* Votes and rating clears take a shared lock on the round row and check "paused"
    again in their transaction; the job's freeze (`FOR UPDATE` on the round row) waits for the
    votes in flight. The pause stays limited to the job's run. The jobs' own rechecks remain as a
    safety net. Built as G10 below.
- **Q13. Start/Stop while a job holds the round (F11, G7 / PR #273)** (maintainer, 2026-12-01).
  - *Options considered:* (a) record the choice and apply it when the job ends, as F11 proposed;
    (b) refuse Start and Stop during the job, which the builder built first: simpler, but an admin
    then can't stop a round for the length of an apply.
  - *Chosen: (a).* The jurors stay paused meanwhile. Jobs that check "running" part-way (reassign,
    add) finish their current change first, and the recorded state applies at release.

## Work order

The blocker and should-fix findings, grouped by decided points only, one theme per PR. A group in
an **open PR** is a fix commit there; a group **on master** is a follow-up PR started from master
after the PRs it needs have merged (never from an open PR's branch). Migrations count from V123:
#263 holds V122. Sizes: S (hours), M (about a day), L (several days).

**The 26.11.18 tag** already waits for the docs plan #265 P1–P4. It also waits for G1–G10 and
W1–W3 below, which carry the blocker and every should-fix finding (G3 and G9 only if #263 is in the
release). The later findings are listed at the end.

### Fix commits in the open PRs

| Group | Where | Findings | Decisions | Migration | Size |
|---|---|---|---|---|---|
| **G1** an out-of-date apply, and the preview page's states | #262 | F20 (B), F21, F22, F23, F24, F25, F26 (the source link) | Q3; Q4's text on the review page and the round form | none | M |
| **G2** jurors per file: the form, the hints, own files | #261 | F33, F34, F35, F36, F37, F26 (the quorum link) | Q6 | none | M |
| **G3** Commons category: summary, Count note, messages | #263, after #258 is in master and master is merged into #263 | F51, F52, F53 | none new | its own V122 only | S |

G1's F22 has its cause on master (`SourcePreviewService`), but its fix is in the controller and the
**Preview again** form #262 already changes, so it goes there. G1 carries Q4 because #262 adds the
review page's change line and the round form's source line where the text goes.

### Follow-up PRs on master

| Group | Starts after | Findings | Decisions | Migration | Size |
|---|---|---|---|---|---|
| **G4** CSV lists: the kept list, upload limits, messages, the export read back | #258 merged | F40, F41, F42, F43, F45, F46, F47 | Q8 | none | M |
| **G5** the leave-page warning: upload dates, the file field, "Also add" | #258 and #264 merged | F32 | none | none | S |
| **G10** an airtight pause: votes and rating clears lock the round row and check "paused" again | #261 merged | none of the review's numbered findings: the class of findings in #261's and #262's reviews (#261's open CodeRabbit thread on rating clears; the cases #262's `changedSinceRecheck` catches) | Q12 | none | M |
| **G6** a half-applied change: votes since the recheck, the narrower gate, Retry texts, the change log, the source edit's `lastResort` | #261, #262 and G10 merged | F15, F16, F17, F18; F14 (later) rides along, the same gate | Q1, Q2; the parity plan's R4 bullet and the membership plan corrected | none | M |
| **G7** a round paused by a job on the Rounds page (PR #273) | #261 merged (it edits `rounds.scala.html` too) | F11 | Q13 | none | S |
| **G8** English texts of the round form and its refusals | G6 merged | F01, F02, F03, F04, F06, F07; F12 (later) may ride along | Q5 (the text only) | none | S |
| **G9** "Also add these files to the contest's files" as a round setting, with the switch confirmation | #258 and #263 merged | F44, F50 (the switch notice) | Q7a, Q7b, Q9 | **V123**: the round's stored setting | M |

G10 is its own PR, before the tag, after #261 (which it touches in the quorum job's freeze) and
before G6. It makes every vote and rating clear take a shared lock on the round row and check
"paused" in its transaction, so that the jobs' freeze (`FOR UPDATE` on the round row) waits for the
votes in flight; the jobs' own rechecks stay as a safety net. Its checks: race specs (a vote and a
rating clear against the freeze of an apply and of a jurors-per-file job, each side first), and a
Gatling `VotingSimulation` run before and after, compared as performance practices §1 describes,
since the shared lock is on the vote path. It resolves #261's open CodeRabbit thread on rating
clears.

G6 gets simpler after G10. With an airtight pause, a vote after the recheck can only come while the
round is open again after a failure, so Q1's "a file first voted after the recheck keeps its file"
covers only that window. G6 also takes a follow-up from #261's builder: R4's source-edit
`RoundMembershipHandler.lastResort` tests the phase (`st.phase == Phase.Verify`), as the quorum job
did before CodeRabbit flagged it, so a first crash in "verify" counts as a failed final check and
offers Abandon at once. It should decide by the failure's key (`job.error.membership.verify`),
not by the phase the job stopped in.

G9 replaces #263's carry-over of the choice (`RoundService.categoryToContest`) with the stored
setting. Its V123 must reach production after #263's V122: Flyway refuses a migration older than
the applied top. If #263 is held out of the release, G9 waits for it, or #263 renumbers its
migration above the then highest before it merges.

### The guide (#265)

These findings go to #265's PRs rather than to their own:
- F56: P1 (`rounds.md`'s "The life of a round") and P2a (`round-create.md:57`).
- F55, F57, F60: P2a (`round-create.md`, `round-jurors.md`, `round-review.md`).
- F59: P2a, or P2b if the vote-filter section moves with the split of `round-files.md`.
- F58: P3 (a new `edit-round` help topic).

P2a writes its new text with the decided words (Pause/Resume, files), so the wording PRs below
change it only where P2a didn't rewrite it.

### Wording PRs, last

| Group | Findings | Decisions | Size |
|---|---|---|---|
| **W1** Pause/Resume for a juror: buttons, messages in four languages, the guide | F61; cross-cutting "pausing a juror" | Q10 | S |
| **W2** "files" across the round pages, their messages in four languages and the guide; French "image" for "file" | F65; cross-cutting "files and images" | Q11 | M |
| **W3** ru/uk "раунд" for "тур" in the source and upload-date texts | F64 | none needed (the rest of the files says "раунд") | S |

### Order, to avoid conflicts

The same files recur: `RoundMembershipHandler` (G1, G6), the round form `editRound.scala.html`
(G1, G2, G5's script, G8, G9), `conf/messages.*` (nearly every group), `docs/user/round-files.md`
(#262, #263, G4, G9, P2a/P2b, W2). Hence:

1. **Now, in parallel:** G1 in #262 and G2 in #261. They meet only at the end of
   `conf/messages.*`; whichever merges second merges master first.
2. **When #258 and #264 merge:** G4 and G5 in parallel (G5 touches only `round-form-draft.js` and
   its test). Master is merged into #263, then G3.
3. **When #261 merges:** G10 and G7 in parallel (G10 is on the vote path and the freeze, G7 on the
   Rounds page).
4. **When #262 and G10 have merged:** G6; G8 after G6, since both change `RoundController` and the
   messages.
5. **When #263 merges:** G9.
6. **The guide:** #265's P1 any time. P2a and P2b after the R-PRs merge, as #265 plans, and also
   after G4 and G9, which change `round-files.md` sections that P2b's split moves.
7. **Wording:** W1, then W2, then W3, one at a time (each rewrites the four messages files), after
   P2a and P2b and before P3. P3's label check compares the guide's labels with the tool's, so the
   labels must be final first. P4's screenshots then show the final words.
8. **P3, then P4, then the tag.**

### Later (not before the tag)

- The round form: F05, F08, F09, F10, in one PR.
- #262's polish: F27, F28, F29, F30, F31 (in #262 if cheap, else a follow-up).
- #261's polish: F38, F39. CSV polish: F48, F49, F50 (its wording part). #263's polish: F54.
- F12 (if not with G8), F14 (with G6), F62 (with P2a or W2), F63 (P3), F66 and F67 (with W2 and W3).
- F13 (Finalize, Cancel, Reinstate, Delete) follows the lineage plan. F19 follows R4 PR B. Q5's
  upload-date field is R4 PR C.
