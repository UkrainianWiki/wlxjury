# A running round's files

How to give a round that is already distributed the files added to the contest after it was
created, and how to change its source and filters. How a new round's files are chosen is in
[Choosing a round's files](round-files.md).

<a id="a-distribute-new-files"></a>
## Distributing new files

When files are added to the contest after a round was created (by an import, also of a file
list), the round can take them. Open the round form: the box **Distribute new files** is there,
and **Count new files** shows how many files the round would take. Tick the box and press
**Save** to give these files to the round's jurors, by the same filters as before.

<img src="images/admin-round-new-files.png" alt="The box Distribute new files and, under it, Count new files pressed, with its count, 0" width="877">

For a round whose source is a [Commons category](round-files.md#a-commons-category), the tool
reads the category's files from Commons again each time (a new reading). **Distribute new
files**, and **Find the matching files again** on the Rounds page, both save a new reading and
add its eligible files that the round doesn't have yet. Files that left the category since stay
in the round.

With the round's setting [**Also add these files to the contest's
files**](round-files.md#a-files-to-contest) on, each new reading adds every file of the round
from outside the contest to the contest's files, not only the new ones. You change the setting on
a new round's form, when you re-apply the round's filters, or in **Which files** of a running round's **File rules**.

**Count new files** doesn't ask Commons: it counts the files of the latest reading and shows its
date, so the distribution may take more files than it shows. While a new reading is under way, or
after it failed, it says so instead.

During a new reading, and after a failed one, the round's pages keep showing the last reading's
files and its checked lines, with the new reading's state. A failed reading says why,
and **Retry** beside the round's job status (for its admins) reads the category again. After a
change of the round's categories (re-applying its filters), the pages show only the new reading's
state until it succeeds; they never show the old category's files under the new category.

A distribution keeps the settings it was started with. For example, when a later round takes
files from this round by their score, its distribution keeps the score rule it started with, even
if this round's rule changes while it runs ([The file score](scoring.md#a-score-rule)).

<a id="a-edit-source"></a>
## Changing the files of a running round

Once a round is distributed (open or stopped for its jurors, not finalized or cancelled), each section of
its **File rules** has its own form and its own button, and saves only what it shows:

- **Name and track**: **Save**.
- **Which files**: the round's **File source**, **Filters** and **Upload dates**, with **Preview the
  change**.
- **Conflicts of interest**: **Leave out conflicts of interest**, with its own **Save**
  ([Conflicts of interest](conflicts.md#a-leave-out-conflicts)).
- **New and extra files**: **Add extra files**, **Distribute new files** and **Also give out the N
  waiting files**, with **Give out the files**.

Text you type in one section stays when you press another section's button: the page comes back with
it, and says so. Leaving the page another way (a link elsewhere, a reload) asks first.

To change the round's files, use **Which files**. **Edit source and filters…** beside the round's
source on its [review page](round-review.md#a-review) opens that section. The preview page's **Back
to …** link goes back to **File rules** when you came from there, otherwise to **Matching files**.
The preview starts with the round's [header and menu](rounds.md#a-round-menu), the tab its **Back to
…** leads to marked; its header has no Start or Stop.

Only the contest's admins and root have the form; organizers read the section. An admin who is a
juror of the round doesn't have it while the round is open: they see only their own votes there, and
the section tells them so. Another admin, or root, changes the round's files then. Where the form
isn't offered (the round is paused by a job, a change is half applied), the section says why.

1. **Edit.** Change the **File source**, **Filters** and **Upload dates**, as for a new round, and
   press **Preview the change**. If the form has a mistake, **File rules** comes back with the section, what you typed
   and the error. The round's other settings keep their own sections and buttons; its jurors are on
   [Jurors and voting](round-jurors.md#a-jurors-and-voting).

   You can also choose or change a [file list](round-files.md#a-file-list): type or paste it, or
   use **Or upload a CSV file** ([A CSV file as the list](round-files.md#a-file-list-csv), with the
   same limits and refusals as on the round form). The preview looks its lines up on Commons and
   links them by status (not found, not eligible, all): each link opens the proposed list on the
   **List lines** tab of the round's **Matching files**, whose **Back to the preview** brings you back.
   Applying the change makes that list the round's source.

   <a id="a-edit-upload-dates"></a>**Upload dates**: choose another rule or other days, as for a
   [new round](round-files.md#a-upload-dates). **Use contest upload dates** takes the contest's
   upload period as it is when you preview. For a round saved with **Use contest upload dates**,
   the section says when the contest's period changed since the round was saved, and when the
   contest has no upload period now (choose **Custom upload range** or **No date rule** then). A
   first day after the last day, a day that isn't a date, or the contest's dates when the contest
   has none: **File rules** comes back with the error, and no preview starts.

   With upload dates, the preview asks Commons for the first uploads the tool hasn't recorded yet.
   A top N is checked against its cut only after that: if the files Commons dated leave no file to
   rank, fewer files than N, or the cut inside a tie, the preview ends with the same message the
   form gives, and nothing is proposed. The preview's page then links **Edit source and
   filters…** back to **Which files**, where you choose another top N (its **Retry** would only
   find the same). A cut kept as a score ("at least …") stays a score: it can't fall inside a tie.
   If the apply's own lookup dates files so that the cut would no longer hold, the apply ends as
   "Not applied" and nothing changes; preview again, and the preview says why.

   With a file list or a Commons category, the panel has [**Also add these files to the contest's
   files**](round-files.md#a-files-to-contest), as on the round form, ticked as the round has it.
   If you turn it on, tick **Yes, add them** under it before you preview. The box is part of the
   change: the preview includes it, and the preview page shows it beside the source, before and
   after.
2. **Preview.** A preview runs in the background and changes nothing: not the round's files, its
   settings or its jurors' tasks. One preview of a round runs at a time: while another admin's
   preview runs, the form tells you and doesn't start yours. Preview yours when theirs has
   finished.

   When it is done, the preview shows the files before and after (with the voted files kept, and
   with them disqualified), the settings before and after, and the rounds the change affects. It
   also groups the files by what would happen to them:
   - **Added**
   - **Leaving, no votes**, with their open tasks
   - **Leaving, voted**
   - **Leaving: outside the upload dates**, only when the change sets new upload dates (not when it
     keeps the dates, nor when it removes the rule): the files that pass every other rule but were
     first uploaded before or after the new dates, or have no upload time on Commons. In a top N,
     a file that would have stayed with the round's dates as they were. They leave as the files a
     filter removes do; the tab says how many of them have votes, and those leave only if you
     disqualify the voted files. A file that a filter removes as well is counted under
     **Leaving**. The counts above the tabs show how many files are outside the new dates.
   - **Conflicts of interest**: not removed here, they have their own page
   - **Kept: upload time not checked**: files that pass every other rule but whose first upload
     Commons didn't give, also after the preview asked: they stay. Once the change is applied,
     **Matching files** says under the round's upload dates how many such files the round has,
     while the round is open or stopped; the next preview asks Commons about them again
   - **Added by hand or with “Add extra files”**: kept
   - **Already disqualified**: they stay disqualified, even if they match again
   - **Deleted on Commons**
   - **Unchanged**

   Older files of the round, from before the tool recorded how a file was added, are judged like
   any other and marked "older entry".

   <img src="images/admin-source-preview.png" alt="A preview's counts, the files in the round when previewed and after the change, with the voted files kept or disqualified, and its settings before and after: Minimum resolution — and 3" width="1280">

3. **Apply.** <a id="a-apply-source"></a>Under the counts, **Apply this change** repeats what the
   change does, with the number of cast votes of the voted files that no longer match. It warns
   about:
   - the rounds that take files from this round: their files and votes don't change, and their
     next **Distribute new files** takes only files still in this round;
   - the rounds that leave this round's files out: their files don't change, and their next
     **Distribute new files** also leaves out the files added here;
   - the results: disqualified files' votes no longer count.

   Fill in these two fields first:
   - <a id="a-apply-voted"></a>**Voted files that no longer match** (asked only when there are
     some, with nothing chosen for you): **Keep them in the round, with their votes**, or
     **Disqualify them**: they leave the round and their cast votes are set aside, so the round's
     results no longer count them.
   - <a id="a-apply-reason"></a>**Reason for the change** (required, at most 255 characters): kept
     with the change in the round's change log, with your name, and shown there as "Reason: …"
     ([Changes to a round](statistics.md#o-round-changes)).

   <img src="images/admin-source-apply.png" alt="Apply this change: the counts of files added, leaving, voted and unchanged, the warning about the cast votes, the choice for the voted files that no longer match, Reason for the change and the button Apply the change" width="1270">

   The row **Voted files that no longer match** counts every voted file that would leave, the
   filters' and those outside the new upload dates, with their cast votes; the row **Files outside
   the new upload dates** counts those outside the dates, with and without votes. One choice is
   for all the voted files.

   Pressing **Apply the change** then starts a job:
   - With upload dates, the job first asks Commons for the first uploads the tool hasn't recorded
     yet, of the round's files and of the files it could add, before it pauses the round. If
     Commons answers none of its requests, the job fails there and **Retry** asks again.
   - The round is paused for its jurors while the job runs, as it is while a juror is added or
     files are disqualified on its Disqualified tab. When the job ends, the round is open
     or stopped again as it was; if someone starts or stops it meanwhile, that choice stays.
   - <a id="a-apply-out-of-date"></a>The job checks the round again first. If the round changed
     since the preview, nothing changes. It has changed when a file that would leave without votes
     got a vote, when its source or settings changed, or when the files that would leave are not
     the same. The job then ends as "Not applied: the round changed since this preview", and the
     round is open or stopped again as it was. The round's change log notes it with your reason,
     and the page offers only **Preview again** (no Retry, which would find the same).
   - The change saves the new upload dates with the round's other settings, in its change log.
   - Files without votes leave the round with their open tasks. The voted files that no longer
     match stay or are disqualified, as you chose. Nothing is deleted: a file that leaves is
     disqualified with the code "source", its votes and tasks kept aside.
   - A **Distribute new files** that follows gives the files the change adds to the jurors.
   - With a file list or a Commons category as the new source, the change saves **Also add these
     files to the contest's files** as you chose it on the edit page. If it is on, the
     **Distribute new files** that follows adds the round's files from outside the contest to the
     contest's files, also those already in the round. Another source turns it off.

   The preview page shows the job while it runs. Then it shows what the job did: the files that
   left, the voted files disqualified or kept, the files kept because their upload time is not
   checked yet, and the files that got their first vote after the check, listed. Those stay in the
   round whatever you chose for the voted files; this can happen while the round is open again
   after a failure, before its **Retry**. After that the page shows the **Distribute new files**
   job. An applied preview isn't marked out of date.

The apply is refused, with nothing changed:

- while the round, or a round linked to it (one taking its files or leaving them out), has a job
  running;
- when the change adds files and the round has no jurors, or fewer jurors than its jurors per
  file;
- when the preview is out of date.

A preview is out of date, and says why, when:

- there is a newer preview of the round;
- the round's source or settings changed since;
- files were added to the round since;
- a file that would leave without votes got a vote since;
- the apply's own check of upload times changed the ranking so that the top N can no longer be kept;
- the round is no longer distributed.

An out-of-date preview shows **Preview again**, which previews the same change against the round
as it is now. For a file list, this works while the preview's list is kept: a newer preview
replaces it, and then you start again from **Which files** on **File rules** (the preview's **Edit
source and filters…** opens it).

While the change runs, **Cancel** on its job stops it before anything is saved. Once the change is
saved, it can only finish, or, after a failure, be retried from where it stopped (**Retry**).

While a saved change waits for its Retry, the tool blocks every change its Retry depends on:

- no other change of the round's files or jurors per file starts;
- **Disqualify** and **Requalify** on the Disqualified tab of **Matching files** are refused;
- **Re-apply filters** on the round form is refused.

While the change waits, a save of the round form that changes **Leave out conflicts of
interest** (shown locked meanwhile), or a save that changes the file score of a round whose files
this round takes, is refused as a whole: nothing of it is saved. So is a change of the round's vote
type or highest rate. Any other save goes through (the name and the other details, and the
directions, the coordinator note and the deadline on [Jurors and
voting](round-jurors.md#a-jurors-and-voting)). The round form's **Distribute new
files** and pasted list of files are refused, though, and the form says the round is saved and its
new files weren't distributed.

The round form and the review page say that the change waits for its Retry, in place of **Edit
source and filters…**, with the job's number and reference. If a Retry can't finish the change,
give the job's number and reference to the tool's administrators.

<a id="a-abandon-change"></a>If a Retry is no longer possible (the round's source or settings
changed since), root can **Abandon the change** on the Rounds page or in the [round's
header](rounds.md#a-round-menu), with a reason. The change stays partly applied, the files it removed stay disqualified with their votes aside, and the
round's files can be changed again.

The review page shows the round's latest change of source and filters, with a link to its preview:
the contest's organizers open it read only, without the apply form. A change previewed after the
latest apply, and not applied, has a line and a link of its own there.
