# A running round's files

Giving a distributed round the files added since, and changing its source and filters. How a new
round's files are chosen is in [Choosing a round's files](round-files.md).

<a id="a-distribute-new-files"></a>
## Distributing new files

When files are added to the contest after a round was created (by an import, also of a file
list), the round can take them. Open the round form: the box **Distribute new files** is there, and
**Count new files** shows how many files the round would take. Tick the box and press **Save** to start the
distribution of these files to the round's jurors, by the same filters as before.

A round whose source is a [Commons category](round-files.md#a-commons-category) reads the category on Commons again
each time: **Distribute new files**, and **Find the matching files again** on the Rounds page, save
a new reading of the category and add its eligible files that the round doesn't have yet. Files that
left the category since stay in the round. With the round's setting [**Also add these files to the
contest's files**](round-files.md#a-files-to-contest) on, each such reading adds every file of the round from outside the contest
to the contest's files, not only the new ones; the setting is changed on a new round's form, by a re-apply, or on the
page of **Edit source and filters…**. **Count new files** doesn't ask Commons: once the
category is read, it counts the files of that reading and says when it was, so it may show fewer files than the
distribution then takes; while a new reading is under way, or after it failed, it says so instead. Meanwhile the
round's pages keep showing the last reading's files and lines, with the new reading's state; a failed one says why,
and **Retry** beside the round's job status (for its admins) reads the category again. After a change of the round's
categories (re-applying its filters), the pages show only the new reading's state until it succeeds, never the old
category's files as the new one's.

The round keeps its own settings. For example, a next round whose files were taken from this
round by its score keeps the rule it started with.

<a id="a-edit-source"></a>
## Changing the files of a running round

Once a round is distributed (open or stopped for its jurors, not finalized or cancelled), its form
shows the source and the filters read only. To change them, use the button **Edit source and filters…** at the top of the
form's **Filters** section, or beside the round's source at the top of the round form (above its fields), on its [review
page](round-review.md#a-review), or in the **Files** group of its [info page](rounds.md#o-round-info). Its **Cancel**, and
the preview page's **Back to …** link, go back to the page you opened it from. It is there for the contest's admins and root, not for organizers, and not for an admin who is a juror
of the round while it is open (who sees only their own votes there: the page tells them so, and
another admin, or root, changes the round's files); where it isn't offered, the **Filters** section says so instead.

1. **Edit.** The page shows the round's **File source** and **Filters**, as for a new round. Change
   them and press **Preview the change**. The round's other settings (its name, conflicts of
   interest, extra files, jurors) keep their own controls on the round form. A [file
   list](round-files.md#a-file-list) can be chosen or changed too, typed or pasted, or as **Or upload a CSV file**
   ([A CSV file as the list](round-files.md#a-file-list-csv), with the same limits and refusals as on the round
   form): the preview looks its lines up on Commons, and links them by status (not found, not eligible, all), as the
   review page links a list round's. Applying it makes that list the round's source.
   With a file list or a Commons category, the panel has [**Also add these files to the contest's
   files**](round-files.md#a-files-to-contest), as on the round form, ticked as the round has it; turning it on asks
   for **Yes, add them** under it before the preview. It is part of the change: the preview carries it, and its
   page shows it beside the source, before and after.
2. **Preview.** A preview runs in the background and changes nothing: not the round's files, its
   settings or its jurors' tasks. One preview of a round runs at a time: while another admin's runs,
   yours is not started and the form says so; preview yours when it has finished. When it is done, it shows the files before and after (with the
   voted files kept, and with them disqualified), the settings before and after, the rounds the
   change affects, and the files by what would happen to them: **Added**; **Leaving, no votes**
   (with their open tasks); **Leaving, voted**; **Conflicts of interest** (not removed here: they
   have their own page); **Kept: upload time not checked**; **Added by hand or with “Add extra files”** (kept);
   **Already disqualified** (they stay disqualified, even if they match again); **Deleted on
   Commons**; **Unchanged**. Older files of the round (from before the tool recorded how a file was
   added) are judged like any other and marked "older entry".
3. **Apply.** <a id="a-apply-source"></a>Under the counts, **Apply this change** repeats what the
   change does, with the number of cast votes of the voted files that no longer match, and warns
   about the rounds that take files from this round (their files and votes don't change; their next
   **Distribute new files** takes only files still in this round), the rounds that leave this
   round's files out (their files don't change; their next **Distribute new files** also leaves out
   the files added here), and the results (disqualified files' votes no longer count). Fill in
   these two fields first:
   - <a id="a-apply-voted"></a>**Voted files that no longer match** (asked only when there are
     some, with nothing chosen for you): **Keep them in the round, with their votes**, or
     **Disqualify them**: they leave the round and their cast votes are set aside, so the round's
     results no longer count them.
   - <a id="a-apply-reason"></a>**Reason for the change** (required, at most 255 characters): kept
     with the change in the round's change log, with your name, and shown there as "Reason: …"
     ([Changes to a round](statistics.md#o-round-changes)).

   Pressing **Apply the change** then starts a job:
   - the round is paused for its jurors while it runs, and is open or stopped again as it was
     when it ends (if someone starts or stops it meanwhile, that choice stays);
   - <a id="a-apply-out-of-date"></a>the round is checked again first; if it changed since the
     preview (a file that would leave without votes got a vote, its source or settings changed, or
     the files that would leave are not the same), nothing changes: the job ends as "Not applied:
     the round changed since this preview", the round is open or stopped again as it was, the
     round's change log notes it with your reason, and the page offers only **Preview again**
     (no Retry, which would find the same);
   - files without votes leave the round with their open tasks; the voted files that no longer
     match stay or are disqualified, as you chose; nothing is deleted: a file that leaves is
     disqualified with the code "source", its votes and tasks kept aside;
   - files the change adds are given to the jurors by a **Distribute new files** that follows.
   - with a file list or a Commons category as the new source, the change saves **Also add these files to the
     contest's files** as you chose it on the edit page (a preview from before the box moved there keeps the
     round's setting): turning it on makes the **Distribute new files** that follows add the round's files from
     outside the contest to the contest's files, those already in the round too. Another source turns it off.

   The preview page shows the job while it runs, then what it did: the files that left, the voted
   files disqualified or kept, the files kept because their upload time is not checked yet, and the
   files that got their first vote after the check, listed: they stay in the round whatever you
   chose for the voted files (this can happen while the round is open again after a failure,
   before its **Retry**); then the **Distribute new files** job. An applied preview is not called out of date: its
   own change is what changed the round.

The apply is refused, with nothing changed, while the round or a round linked to it (one taking its
files or leaving them out) has a job running, while the round's jurors couldn't take the added
files, and when the preview is out of date. An out-of-date preview (a newer preview, a changed
source or settings, files added to the round since, a vote since on a file that would leave without
votes, or the round no longer distributed) says why and shows
**Preview again**, which previews the same change against the round as it is now (for a file list,
while its preview's list is kept: a newer preview replaces it, and then you start from **Edit source
and filters…**).

While the change runs, **Cancel** on its job stops it before anything is saved; once the change is
saved it can only finish, or, after a failure, be retried from where it stopped (**Retry**). While
a saved change waits for its Retry, nothing its Retry depends on can change: no other change of
the round's files or jurors per file starts, the Disqualified files page's **Disqualify** and **Requalify**
are refused, and so is **Re-apply filters** on the round form. A save of the round form that
changes **Leave out conflicts of interest** (shown locked meanwhile), or the file score of a round
whose files this round takes, is refused as a whole: nothing of it is saved. Any other save goes
through (the name, the directions, the coordinator note, the deadline and the other details), but
its **Distribute new files** and pasted list of files are refused, the form saying the round is
saved and its new files weren't distributed. The round form and the review page say so in place of
**Edit source and filters…**, with the job's number and reference. If a Retry can't finish it, give those to the tool's
administrators. <a id="a-abandon-change"></a>If a Retry is no
longer possible (the round's source or settings changed since), **root** can **Abandon the change**
on the Rounds page, with a reason: the change stays partly applied, the files it removed stay
disqualified with their votes aside, and the round's files can be changed again.

The review page shows the round's latest change of source and filters, with a link to its preview:
the contest's organizers open it read only, without the apply form. A change previewed after the
latest apply, and not applied, has a line and a link of its own there.
