# Creating and changing a round

This page covers a round's **File rules**, the background jobs that find and give out a new
round's files, and what you can change on an existing round. Which files a round takes is in
[Choosing a round's files](round-files.md), its jurors in [A round's jurors](round-jurors.md).

<a id="a-create-round"></a>
## Creating a round

Press **Add round**. The page **Add round** starts with the setup's three steps (below) and the
line "Which files this round takes", then has these parts:

- **Round name (optional)**: a name for the round next to its number.
- **Track label (optional)**: leave it empty unless you want another track than the one the tool
  picks; see [Tracks](tracks.md#a-tracks).
- **File source** and **Filters**: which files the round takes: all contest files, a category within
  them, a [Commons category with all its files](round-files.md#a-commons-category) (also files outside the
  contest's), previous rounds or a file list. [Choosing files](round-files.md#a-choose-files) describes them.
- **Upload dates**: no date rule, the contest's upload dates or a custom range of days; a new
  round starts at the contest's upload dates when the contest has them. See [Upload
  dates](round-files.md#a-upload-dates).
- **Leave out conflicts of interest**: see [Leaving them out of a round](conflicts.md#a-leave-out-conflicts).
- **Add extra files**: a list of files to add, see [Adding files by name](round-files.md#a-add-files).

The round's rating type (**Vote type** and **Highest rate**), **File score**, **Criteria** and **Worst
mark**, and its **Directions for jurors**, **Coordinator note** and **Deadline**, are not on this form:
they are chosen with the jurors, on the round's jurors form (step 3, [Choosing the
jurors](round-jurors.md#a-round-jurors)), and once the round is given out they change on its [Jurors
and voting](round-jurors.md#a-jurors-and-voting) page.

<a id="a-setup-steps"></a>
A new round is set up in three numbered steps. They are the first three tabs of the [round's
menu](rounds.md#a-round-menu), under the header of each of the round's pages. Each step's page has
that step's settings only:

1. **File rules** (this form): the name, the track label and everything that decides the round's
   files: the file source, the filters, the upload dates, **Leave out conflicts of interest** and
   **Add extra files**. A line under the menu says what the step is for: "Which files this round
   takes".
2. **Matching files**: the files that matched, to check. The line under
   the menu says "Check the matching files, then go on to the jurors".
3. **Jurors and voting** (its jurors form): the jurors, the jurors per file, the rating, the
   directions for jurors, the coordinator note and the deadline, then **Distribute to jurors**.
   Once the round is given out, the same page, [Jurors and
   voting](round-jurors.md#a-jurors-and-voting), is where its jury, its rating and these texts
   change.

The menu marks the step of the page you are on, ticks the steps the round has passed, and links the
steps you can open now: **Jurors and voting** once the round's files are found and checked. The
header's state says where the round is, for example **Setting up – step 3 of 3: choose jurors**;
once its files are given out, it says **Active**. While the round is set up, the question mark
after its state opens this section. On **Add round** no step is a link yet: the round doesn't exist
until you save it.

<img src="images/admin-round-steps.png" alt="The header of a new round: Add round with its question mark, then the menu's three steps, 1 File rules current, 2 Matching files and 3 Jurors and voting, none a link, and the question mark that explains the steps" width="1280">

The form ends with one button, **Save and find matching files**: the tool picks the contest's files
that match the settings, for you to check, which can take a few minutes. The tool then opens
**Matching files** (step 2), which says "Round N is saved. Step 2 of 3: its matching files are being
found." The round waits there, hidden from the jurors: see [Matching files: reviewing a round's
files](round-review.md#a-review).

Reference links such as **Show this cut in the ratings** open in a new tab, keeping your draft in
the form tab. Links to the round's own pages (the tabs of the round's menu, its jurors per file,
its conflicts) open in the same tab, and so do the buttons of the
round's header: each is a way off the form.

With unsaved edits, your browser warns you before you reload or leave, also by a tab of the menu or
a button of the header; choosing to leave drops them. The draft restores your edits when the browser didn't warn you: when you return to the form
with the browser's Back button, or when the tool refuses a save. The form shows a notice when it
restores them. A browser can't restore a chosen CSV file, so the form asks you to choose it again.

**Reset form** asks for confirmation, then discards the draft and brings back the form's starting
values. On a new round, **Cancel** discards the draft and returns to the rounds list; a round's **File
rules**, a tab of the round's menu, has no Cancel: use **Reset form**, or leave it by a tab.

If you press Save twice, or send the form again from the browser's Back button, the tool makes
one round, not two, and tells you.

You choose the jurors on the jurors form; a distributed round's **File rules** can't change them. A
distributed round's jurors still change on its [Jurors and voting](round-jurors.md#a-jurors-and-voting)
page: [add a juror](round-jurors.md#a-add-juror), [pause or resume a juror](round-jurors.md#a-pause-juror),
[move a juror's unrated files to the others](round-jurors.md#a-reassign-juror), or [change the
jurors per file](round-jurors.md#a-jurors-per-file).

<a id="a-distribution"></a>
## The distribution of files

A new round's files are found and given out by background jobs, one for each part of its
setup:

1. **Save and find matching files** (step 1) starts a job that finds the files matching the
   round's settings. Nothing goes to a juror yet: when it has finished, the files wait on the
   round's **Matching files** (step 2, [Matching files: reviewing a round's
   files](round-review.md#a-review)).
2. **Distribute to jurors** on the jurors form (step 3, [Choosing the
   jurors](round-jurors.md#a-round-jurors)) starts the job that gives each juror their share of the
   files. The round opens to its jurors by itself when it has finished.

The rounds list, and the top of **File rules**, show the job under **Job**: its state,
for example queued or running, and its progress as a number of files done out of the total.

While a job runs the round is hidden from jurors, and you can't start the round: the tool says that its
files are still being found or distributed. You can leave the page and come back.

When the step 3 distribution finishes, **Matching files**, where **Distribute to jurors** took you,
opens the round's **Statistics**, with a notice of how many files went to how many jurors. If the
distribution fails or is cancelled, the round stays at step 3 of its setup, and **Distribute to
jurors** on its jurors form (**Next: jurors and voting**) gives out the rest.

- **Cancel** stops the job. It shows while the job runs and after it fails.
- **Retry** runs a failed job again, from where it stopped. It shows only for a failed job.

If a job fails, the state shows why. A distribution that ended with files left without jurors
(a file came back on Commons while it ran, for example) says how many: **Retry** gives them out.
A message with a **reference** is for [root](root.md), the
tool's administrators: send them the reference. If the tool restarts during a job, it resumes the
job by itself.

A round has one distribution job at a time. Starting a second one for the same round, for
example from another browser tab, tells you that the first one is still running.

What a cancelled or stopped job leaves depends on the step:

- **Step 1, finding the files.** Cancelling it cancels the round's setup: the rounds list shows **Not
  started – its creation was cancelled** (or **Not started – its creation didn't finish** for a
  setup that stopped without finishing). A new round with no jurors yet (every new round is set up
  to wait for review) has **Find the matching files again** in its row. It finds
  the round's files again, and the round waits on its **Matching files** (step 2) for you to check
  them, choose its jurors and distribute it. When you cancel the setup, the round's change log
  records who cancelled it and who started it again.
- **Step 3, the distribution.** A cancelled or failed distribution leaves the round at **Setting up
  – step 3 of 3: choose jurors**, with **Next: jurors and voting** again: its **Distribute to
  jurors** gives out the rest
  (a failed one can also be retried with **Retry**). If some files were already given out, they stay
  with their jurors, and the jurors can't change any more; the rating type, the criteria and the
  worst mark still change on the jurors form until the first vote is cast, and the file score at any
  time (see [The vote type and the highest rate](round-jurors.md#a-rating-type)).
- **An older round**, set up to be given out right after its files were found, has no **Find the
  matching files again**: one that already has its jurors is finished from its form (tick
  **Distribute new files** and **Save**); one without jurors can't be
  finished: set up a new round instead.

<a id="a-edit-round"></a>
## Changing a round

Open a round's **File rules** from the rounds list (**File rules** in the menu of the round's tabs,
beside its name; see [The rounds list](rounds.md#a-rounds-list)) or with **File rules** in the
[round's menu](rounds.md#a-round-menu) on its other pages. Its header names the round, and the question mark after "Which files this round
takes", under the menu, opens this section. Organizers read the same page (see [File rules,
read](rounds.md#o-round-info)).

The page is in sections: **Name and track**, **Which files**, **Conflicts of interest**, **New and
extra files** and, once the round is past its setup, **Local image cache**. A section you can change
now shows its fields; one you can't shows its settings read only, with the reason under its heading
where there is one (for example a change of the round's files half applied, that you are a juror
of the open round, or, while a round being set up has its files being found or votes, that its
filters change only while it waits for review with no votes and no job running). **Save** keeps you on **File rules**, with its message and the rounds list's
choices (Status, Type, Track, Order); a re-apply of a round being set up goes on to its **Matching
files**.

While a round is set up, the page is one form with one button. Once it is distributed, each section
is a form of its own with its own button, which saves only that section: **Save** in **Name and
track**, **Preview the change** in **Which files**, **Save** in **Conflicts of interest** and **Give
out the files** in **New and extra files**. Text you type in one section stays when you press
another section's button: **File rules** comes back with it and says so. A page opened before the
round was distributed and saved after it saves nothing: **File rules** comes back with what you
typed in its sections and says why.

On a distributed round you can change the following (a round still being set up has a shorter
form, see [A round being set up](#a-edit-setup-round)):

- the round's name, and the track label at any time (see [Tracks](tracks.md#a-tracks)), in **Name and track**
- its source, filters and upload dates in **Which files**, which previews the change first; see
  [Changing the files of a running round](round-files-running.md#a-edit-source)
- **Leave out conflicts of interest**, see [Leaving them out of a round](conflicts.md#a-leave-out-conflicts)
- **Add extra files**, **Distribute new files** and **Also give out the N waiting files**, in **New
  and extra files**

To start over, create another round. The jurors per file change in [their section of Jurors and
voting](round-jurors.md#a-jurors-per-file).

<img src="images/admin-round-edit-locked.png" alt="A distributed round's File rules: each section its own form, Which files with its File source, its Filters, its Upload dates and the button Preview the change" width="877">

**File rules** has neither the round's jurors and their number per file, nor the directions for
jurors, the coordinator note and the deadline, nor its rating (the vote type, the highest rate, the
[file score](scoring.md#a-score-rule), the [worst mark](scoring.md#a-worst-mark) and the criteria):
they are on [Jurors and voting](round-jurors.md#a-jurors-and-voting), a tab of the round's menu (see
[The vote type and the highest rate](round-jurors.md#a-rating-type)). A round whose creation failed, was cancelled or didn't finish shows its rating on its
**Statistics** until it is found again or retried. The round's files are on **Matching files**, in
the round's menu.

The section **Local image cache** of a distributed round has **Download images locally**, which
fills the [local image cache](contest-files.md#a-image-cache) with this round's files. The section
**Conflicts of interest** of any existing round has the number of its disqualified files and
**Matching files: conflicts of interest of this round**, which open the [Disqualified
tab](conflicts.md#o-conflicts-page) of the round's **Matching files**.

<a id="a-edit-setup-round"></a>**A round being set up.** Before a new round is distributed (while it
waits at step 2 or 3), its form is step 1's, as for a new round: the name, the track label and what
decides its files. With no votes yet, you change its source and filters and press **Re-apply
filters** ([Matching files: reviewing a round's files](round-review.md#a-review)). A line above the
form says so: saving finds the round's files again, and you check them at step 2 again. Its rating,
its criteria and its directions, coordinator note and deadline are set on its jurors form (step 3),
and its form's save keeps them as they are.

<a id="a-round-details"></a>
## Directions, coordinator note and deadline

Three optional settings tell people about the round. During setup, you set them on the jurors form
(step 3, [Choosing the jurors](round-jurors.md#a-jurors-form-details)) and **Distribute to jurors**
saves them. Once the round is distributed, they are on its [Jurors and
voting](round-jurors.md#a-jurors-and-voting) page, under **Directions and coordinator note** and
**Deadline**, and you can change them at any time, also while its jurors vote: **Save**, under the
deadline, saves all three at once and the jurors go on voting. A refused save keeps what you typed and
marks the error at the top and at its field. Each change is listed in the round's changes on its
[Statistics](statistics.md#o-round-changes), with who made it and the old and new values. **File
rules** opened before the round was distributed and saved after it saves nothing: it comes back
saying the page was out of date, with what you typed in its sections.

<img src="images/admin-jurors-form-texts.png" alt="Directions for jurors (two lines), Coordinator note and Deadline filled in on the jurors form, each with its help under it" width="1078">

**Directions for jurors** and **Coordinator note** are plain text, up to 2,000 characters each. Line
breaks inside a text are kept; blank lines and spaces at its start and end are removed when it is
saved, and a text with only blank lines and spaces is saved as empty. HTML and wiki or Markdown
formatting are shown as typed, not formatted.

<a id="a-round-directions"></a>
**Directions for jurors** is shown to the round's jurors behind a **Directions** button in the top
bar of their gallery and in the large view's row of buttons; a dot on the button tells them when the
directions are new or changed (see [The gallery](juror-gallery.md#j-round-directions)).
It is also shown to the contest's admins and organizers on the round's **Statistics** and
**Matching files**. Use it for what the jurors should look at, for example "Rate the photo, not
the monument's fame", or how many files to select.

<a id="a-coordinator-note"></a>
**Coordinator note** is for the contest's admins and organizers. It is never shown to jurors. Root
and the contest's admins and organizers see it:

- on the round's **Statistics** and **Matching files**
- in the galleries and the large view when they view them, behind the same **Directions** button
  there, which they see even when the round has only a coordinator note
- on the form that sets it

Use it for notes such as how the round was set up or what is still to do.

<a id="a-round-deadline"></a>
**Deadline** is a date, with no time and no time zone, so everyone sees the same date. It is for
information only: voting stays open after it, and the round is stopped only when you stop it
([Starting and stopping a round](rounds.md#a-start-stop)). Jurors see it with the directions,
behind the **Directions** button of their gallery and of the large view; the rounds list shows it
under the round's name, and **Statistics** and **Matching files** at the top. Leave it empty for
none.

<a id="a-image-check"></a>
## Repairing a round's file list

If a round's counts look wrong to you, for example a file that has votes but isn't counted in the
round, ask root to repair its file list. Only root runs the repair, and you rarely need one.

For each round the tool keeps a list of its files, with each file's state in the round (given to
jurors, deleted on Commons, disqualified), next to the jurors' votes on them. The two should
always agree. They can drift apart after an upgrade of the tool that changes how the list is kept,
or after the tool was rolled back to an older version.

**Root:** **Repair the round's file list**, on the round's [**Matching files**](round-review.md#a-review-repair), under
the files of its first tab, **In the round**, repairs that round, in any state of the round. It runs in the background as a job: the page says "Repair of the round's file list
queued (job N)", and shows the job's state under the button, with a link to the job, until it is done.
While a repair of the round is queued or running, pressing the button again only says so ("A repair of
the round's file list is already queued or running").

<img src="images/admin-round-image-check.png" alt="Root's Repair the round's file list under the files of a round's Matching files, with the result of a repair: no mismatches" width="1280">

The repair compares every file of the round with its votes, and repairs what it can:

- a file that has votes in the round but is missing from its list is added
- a file whose state doesn't match its votes gets the right state
- a file whose monument id in the round differs from the file's own monument id gets the file's

It only reports, without changing anything, what it can't safely repair: a file shown in the
round as deleted on Commons that isn't marked deleted (its votes would have to move), and a
disqualified file with votes (it stays disqualified; [requalify](conflicts.md#a-disqualify) it to
take it back). A file with no votes yet is never removed from the list: it is a file given to the
round and not voted on yet.

When the repair is done, its result stays under the button in one line, for example "Repair of the
round's file list (job 29, 2026-11-12): no mismatches", or the numbers of what it fixed and reported,
such as "2 rows added, 1 status fixed, 1 row with a mismatch not repaired (reported)". Votes are never
changed or lost.

A round whose files are being distributed at that moment (its distribution queued or running) is
**skipped**, because the distribution writes the same list: the result says "1 round skipped
(distribution running)". Repair it again once the distribution has finished.

**Root:** **Repair every round's file list**, under the list on the rounds page, repairs every round of
every contest, one after another, and then also archives criteria rates that belong to no vote
("orphaned criteria rates archived"). Its result counts the rounds checked ("1,823 rounds checked, no
mismatches"), and shows on the rounds page for root.

