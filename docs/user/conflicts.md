<a id="o-conflicts-part"></a>
# Conflicts of interest and disqualified files

This page says which files are conflicts of interest, where a round's disqualified files are
listed, and how admins leave conflicts out of a round, disqualify files and requalify them.

<a id="o-conflicts"></a>
## What a conflict of interest is

A file is a conflict of interest when its author is a member of the contest in a role that
gives a conflict of interest (Juror, Organizer, Admin, and the Board, Audit committee and Staff
roles), or a root user. The tool recognises the files by the members' **Wiki account**. The tool
can't check a member without one. An admin sets the wiki account, see [The contest's people](people.md#a-users).

The admins can leave these files out of a round, and disqualify them from a round that is open
or stopped, keeping their votes aside, see [Leaving conflicts of interest out of a
round](#a-leave-out-conflicts). A round's disqualified files, for this or any other reason, are on
the [Disqualified tab](#o-conflicts-page) of its **Matching files**.

<a id="o-conflicts-page"></a>
## The Disqualified tab of Matching files

A round's disqualified files and its conflicts of interest are on the **Disqualified** tab of the
round's **Matching files** page, beside **In the round** and **Deleted on Commons**. To get there,
open **Matching files** in the round's [menu](rounds.md#a-round-menu), then the tab
**Disqualified**. These links open the tab too:

- **Matching files: disqualified files and conflicts of interest**, under the table on the round's
  **Statistics** page, and on the Rounds page after a save that left conflicts of interest in a
  round that another round's job was reading;
- the number of the round's disqualified files in the **Conflicts of interest** section of its **File
  rules**.

The links about conflicts of interest open the tab at its part **Conflicts of interest in the
round**:

- the link **Matching files: conflicts of interest of this round** in the **Conflicts of interest**
  section of the round's **File rules**;
- **Conflicts of interest among them** on the other tabs of **Matching files**;
- **Matching files: the round's conflicts of interest** on the preview of a change of the round's
  files.

An old link or bookmark to the round's Disqualified files page opens the tab.

<img src="images/organizer-round-statistics-link.png" alt="The end of the statistics table, with the link Matching files: disqualified files and conflicts of interest and its count, 1 conflict" width="1280">

The tab shows no tiles or place menu. It has:

- <a id="o-conflicts-in-round"></a>**Conflicts of interest in the round**: first a table of the people whose files are
  conflicts of interest now, each with their role and their number of files. Under it, **Their files**: the files,
  each with whose it is and the role, 100 to a page.
- <a id="o-disqualified-files"></a>**Disqualified files**: every file taken out of the round, whatever the reason (a conflict of
  interest, a change of the round's files, by hand), with the reason and when, 100 to a page. **Now** says whether
  the file is a conflict of interest today. A file taken out for a conflict of interest shows
  **Still a conflict of interest** with its reason, or **No longer a conflict of interest**. A file
  taken out for another reason shows **A conflict of interest** with its reason when it is one now,
  otherwise a dash.
- <a id="o-disqualify-history"></a>**History**: every disqualification and requalification, newest first: when, which file, the
  reason, the status before and after, and who did it. Only the latest 500 are shown.

<!-- Not offered yet: applying a change of a running round's files is not linked in the tool. When
it is, add here: a file that a change of the round's files took out shows the reason **Left out by
a change of the round's files**, under Disqualified files and in the History, with a link to the
section "Changing the files of a running round" (round-files-running.md, a-edit-source). -->

A list of more than 100 files has its own page links under it: the first, previous, next and last
page, and the files shown, which open a box to go to a page by its number. Paging one list keeps
the other list at its page.

A file's name opens its large view, in the tab the file is on now: **In the round**, **Deleted on
Commons** or **Disqualified**. There, **Back to gallery** (or Esc) brings you back to the
Disqualified tab. A file that is no longer in the round has no link.

For a round that is still being set up (not distributed to its jurors yet), the header says the
round's setup step, for example **Setting up – step 2 of 3: check the files**, and the menu's
numbered tabs open the steps. A round with no setup step (being distributed, or its creation
failed, was cancelled or didn't finish) shows its state there instead, such as **Not started – its
creation didn't finish**.

In the picture, one of the round's files is a juror's own photo: the juror is in the table of
people with 1 file, and the file is listed under it. No file is disqualified yet and there is no
history. An empty part says so.

Admins also have the controls to disqualify and requalify files on the tab, see [Disqualifying
and requalifying](#a-disqualify); for organizers the tab is read only.

<img src="images/organizer-conflicts.png" alt="The Disqualified tab of a round's Matching files, for an organizer: Conflicts of interest in the round with one person, a juror with 1 file, and that file, no disqualified files and no history" width="1280">

<a id="a-leave-out-conflicts"></a>
## Leaving conflicts of interest out of a round

> **For admins.**

Tick **Leave out conflicts of interest** in the **Conflicts of interest** section of the round's **File
rules**. The section shows how many of the contest's files, and of the round's files, are conflicts.
While the round is being set up, the round's one form saves it with the rest; once the round is given
out, the section has its own **Save**, which saves this box only. What the tick does depends on the round:

- On a new round, these files are left out when its files are given to jurors.
- On an existing round, open or stopped, saving the box ticked starts disqualifying
  the round's conflicts, keeping their votes aside, as a job (see [below](#a-disqualify-job)). Before
  the save, the browser asks you to confirm how many files that is; on an open round the question and
  the message after the save say that the round is paused for its jurors meanwhile.
- While another round's job reads the round's files (a next round being distributed, for example),
  the tick only leaves conflicts out of later distributions. The tool says that a job is reading or
  changing the round's files and to try again once it has finished; the box stays ticked, so a later
  save disqualifies nothing. On the Rounds page a link to the Disqualified tab of the round's
  **Matching files** follows: disqualify them there once that job has finished.
- If you are a juror of the round yourself, you see only your own votes in it while it is open. The
  section then shows the setting read only, with that reason, until the round is stopped: an admin or
  root who is not one of its jurors disqualifies the round's files. You can still untick a box that
  is ticked.
- While a job holds the round (a change of its files or jurors, for example), the section shows the
  setting read only with the reason, unless the box is ticked: unticking stays possible. While a
  change of the round is half applied, the setting can't change at all.

<a id="a-disqualify"></a>
## Disqualifying and requalifying

> **For admins.**

Disqualifying and requalifying work on a round that is open to its jurors and on a stopped one.
Admins do both on the [Disqualified tab](#o-conflicts-page) of the round's **Matching files**,
which the button **Matching files: conflicts of interest of this round** at the bottom of the round
form opens. On an open round, the tool pauses the round for its jurors while it works and opens it
again when it has finished (see [below](#a-disqualify-job)).

Where they can't be done now, the checkboxes and the buttons don't show: the tool says why, under
each list, in their place.

If you are a juror of the open round yourself, you see only your own votes in it, and the tab says
that an admin or root who is not one of its jurors disqualifies or requalifies its files. Once the round is stopped, you
can do it yourself.

A round still being set up is not open: its jurors don't see it yet. The tab says so, and that
its files can't be disqualified or requalified until it has been distributed. The tool also says
when a job is changing the round's files or jurors, or reading its files: try again once the job
has finished.

A change of the round's files or of its jurors per file that failed after it was saved is half
applied, and doesn't finish by itself. The tab says so: retry the change's job on the Rounds page,
and if that isn't possible, ask the tool's administrators to abandon it.

On an open or a stopped round:

- In the table of people, every person is ticked. Untick those whose files should stay, and press
  **Disqualify the files of the ticked people**, which says how many files that is. Every file of
  each ticked person is disqualified, on every page of the list. The files leave every juror's list
  and the results. Their votes are kept aside. **Distribute new files** never adds them again.
- Tick files in **Disqualified files**, choose **Why** (**A mistaken match** or **The conflict
  has ended**) and press **Requalify the ticked files**. This takes the files ticked on the page
  shown, up to 100; for more, requalify one page after another. The files come back with their
  votes. A file that was deleted on Commons while the round was open stays out. On an open round,
  every file that is deleted on Commons now stays out, with its votes kept aside.
- **Requalify the N files whose conflict has ended** takes every file disqualified as a conflict of
  interest whose author is no longer one of the contest's people with a conflict of interest (its
  **Now** says **No longer a conflict of interest**), on every page, with the reason **The conflict
  has ended**. The button shows while there are such files.

The files are fixed when you press the button: a file of a ticked person that becomes a conflict
of interest later is not taken. The number on the button is the one the page showed; the message
after the press says how many files were taken. If none of them is left to disqualify (each is already
disqualified, for example by another admin, or no longer a conflict of interest), or none is
disqualified any more when you requalify, the tool says so and changes nothing.

<a id="a-disqualify-job"></a>
### While the files are disqualified or requalified

Disqualifying and requalifying run as a job, a few hundred files at a time, however many files
there are: the round form's tick takes every conflict of the round, and a person ticked on the tab
all of their files. After you press the button (or save the round form ticked), the
tool says that the files are being disqualified or requalified, and the Disqualified tab shows the
job's progress above the lists. When the job has finished, the tab shows the new lists.

While the job runs:

- The round is held by the job. An open round is paused for its jurors: the header and the Rounds
  page say **Paused while conflicts of interest are being disqualified** (or **files are being
  requalified**), and the round opens again when the job ends. Pressing **Stop** meanwhile stops
  the round when the job ends. A stopped round stays stopped; the header says **Stopped –
  conflicts of interest are being disqualified**, and pressing **Start** meanwhile starts the round
  when the job ends.
- The buttons are not offered: the tab says that a job is changing the round's files. A second
  press, or another admin's, finds the job and starts nothing.
- **Cancel** stops the job between two steps. The files it has done stay disqualified (or
  requalified); the others are as they were, and the tool says how many were done.
- If the job fails, the round is released as it was (an open round opens again, and its jurors
  vote on the files not done yet), the tab shows why, and **Retry** pauses it again and goes on from
  where it stopped. Each file is checked again before it is changed. One exception: if the admin
  who started the job is a juror of the open round, Retry is refused for everyone. An admin or root
  who is not one of its jurors cancels that job and presses Disqualify or Requalify again.

Organizers see a line with the job's state on the tab, as of when the page was loaded (it is not
refreshed), without Cancel and Retry. An admin who may not manage the job sees the same line: one
whose admin right comes from a contest series' role without its account rules, for example, or a
juror of the open round.

If you save the round form with **Leave out conflicts of interest** ticked together with **Distribute new
files**, a list of files to add, or **Also give out the waiting files**, that distribution is checked when you
save. What happens to it:

- **It can be done:** the tool says both when you save, and the distribution starts when the job has finished.
- **It can't be done now** (the round's jurors can't take the files, a failed distribution of the round waits
  for its **Retry**, a round it leaves out or one leaving it out is being distributed, or a previous round is
  held by a job): the form comes back with your list, saying the round is saved and why its new files weren't
  distributed. The job is started without the distribution. Ask for the files again on the round form once the
  reason is gone.
- **It is refused when the job has finished** (another round became busy meanwhile): the tab shows the finished
  job with why, and so does the job's end in the round's change log. Distribute the files from the round form.
  The tab's notice stays until a distribution of the round is queued or another disqualify or requalify is
  started; the change log keeps the record.
- **The job fails:** the new files are not distributed. The tab says so beside the failed job, and so does the
  job's end in the round's change log. A **Retry** that finishes the job distributes them.
- **You cancel the job:** the new files are not distributed. The cancel's message says so, and so does the job's
  end in the round's change log. Ask for them again on the round form.

The round's change log on its statistics page records each job's start and end, with how many
files were asked for and done.

Jurors don't need to do anything. While the job holds an open round, its gallery and large view
show the page [Round paused](juror-rounds.md#j-round-paused), and a vote is refused with a message
to reload shortly. Afterwards, a disqualified file has left their lists and counts. In the round
open again, a vote from a gallery loaded before is answered "This file is no longer assigned to you.
Reload the page."; one from a large view loaded before opens a page that says "This vote could not be saved: the file is no longer assigned to you, or the round's criteria have changed."
with a link back to their files of the round. A requalified file comes back with their vote, or as
a file to vote on, unless it was deleted on Commons meanwhile and the round is open: then it stays
out, its votes kept aside.
