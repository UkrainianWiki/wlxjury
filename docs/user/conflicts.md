<a id="o-conflicts-part"></a>
# Conflicts of interest and disqualified files

<a id="o-conflicts"></a>
## What a conflict of interest is

A file is a conflict of interest when its author is a member of the contest in a role that
gives a conflict of interest (Juror, Organizer, Admin, and the Board, Audit committee and Staff
roles), or a root user. The tool recognises the files by the members' **Wiki account**. A
member without one can't be checked. An admin sets the wiki account, see [The contest's people](people.md#a-users).

The admins can leave these files out of a round, and disqualify them from a stopped round,
keeping their votes aside, see [Leaving conflicts of interest out of a
round](#a-leave-out-conflicts). A round's disqualified files, for this or any other reason, are on its
[Disqualified files page](#o-conflicts-page).

<a id="o-conflicts-page"></a>
## The Disqualified files page

The link **Disqualified files and conflicts of interest**, under the table on the round's
**Statistics** page, opens the page **Round “…”: disqualified files** (a round without a name is
named by its number). The number of the round's disqualified files on the round's info page, and
**Why they were disqualified, and requalifying them** on the **Disqualified** tab of its review
page (**Round files**), open it too. The links about conflicts of interest (the button
**Conflicts of interest of this round** on the round form, the link of the same name by **Leave
out conflicts of interest** on the round's info page, **Conflicts of interest among them** on its
review page) open it at its part **Conflicts of interest in the round**.

<img src="images/organizer-round-statistics-link.png" alt="The end of the statistics table, with the link Disqualified files and conflicts of interest and its count, 1 conflict" width="1280">

The page has:

- <a id="o-conflicts-in-round"></a>**Conflicts of interest in the round**: the files whose author is a conflicted member now,
  each with its author and reason.
- <a id="o-disqualified-files"></a>**Disqualified files**: every file taken out of the round, whatever the reason (a conflict of
  interest, a change of the round's files, by hand), with the reason and when. **Now** says whether
  a file taken out for a conflict of interest still is one; a file taken out for another reason
  shows a conflict of interest there only if it matches one now, otherwise a dash.
- <a id="o-disqualify-history"></a>**History**: every disqualification and requalification, newest first: when, which file, the
  reason, the status before and after, and who did it.

<!-- Not offered yet: applying a change of a running round's files is not linked in the tool. When
it is, add here: a file that a change of the round's files took out shows the reason **Left out by
a change of the round's files**, under Disqualified files and in the History, with a link to the
section "Changing the files of a running round" (round-files-running.md, a-edit-source). -->

For a round that is still being set up (not distributed to its jurors yet), the page shows the
round's setup step at the top, for example **Setting up – step 2 of 3: check the files**, with
**Check the files**, which opens the round's review page (**Round files**).

**Admins:** the link goes to the round's current step instead: **Distribute to jurors** once its
files are found, or **Edit round N** (the round form) after a re-apply of its filters failed or was
cancelled. A round with no setup step (being distributed, or its creation failed, was cancelled
or didn't finish) shows its state instead, such as **Not started – its creation didn't finish**.

In the picture, one of the round's files is a juror's own photo; no file is disqualified yet
and there is no history. A part with nothing in it says so. Admins also have the
controls to disqualify and requalify files there, see [Disqualifying and
requalifying](#a-disqualify); for organizers the page is read only.

<img src="images/organizer-conflicts.png" alt="The Disqualified files page of a round with one file by a juror that is a conflict of interest, no disqualified files and no history" width="1280">

<a id="a-leave-out-conflicts"></a>
## Leaving conflicts of interest out of a round

> **For admins.**

Tick **Leave out conflicts of interest** on the round form. The form shows how many of the
contest's files, and of the round's files, are conflicts.

- On a new round, these files are left out when its files are given to jurors.
- On an existing round, saving the form with the box ticked disqualifies the round's conflicts,
  keeping their votes aside. It works only while the round is stopped. On an open round the
  tick makes only the later distributions leave them out; the tool then shows a link to the
  round's Disqualified files page.

<a id="a-disqualify"></a>
## Disqualifying and requalifying

> **For admins.**

Disqualifying and requalifying work **only while the round is stopped**. Admins do both on the
round's [Disqualified files page](#o-conflicts-page), which the button **Conflicts of interest of
this round** at the bottom of the round form opens. Its **Back to …** link at the bottom goes to the page that opened it
(the round form, the statistics, the round's info or review page, or the rounds list); if no page
opened it, the link goes to the round form for admins and to the statistics for organizers. On an open round the page offers **Stop the round**, with a
confirmation. A round still being set up is not open: its jurors don't see it yet. The page says
so, and that its files can't be disqualified or requalified until it has been distributed; a
disqualify or requalify sent for such a round is refused with the same words.

- Select files and press **Disqualify the selected files**. They leave every juror's list and
  the results. Their votes are kept aside. **Distribute new files** never adds them again.
- Select files in **Disqualified files**, choose **Why** (**A mistaken match** or **The conflict
  has ended**) and press **Requalify the selected files**. The files come back with their votes.
  A file that was deleted on Commons while the round was open stays out.

Jurors don't need to do anything. Their round may disappear for a while, as long as it is
stopped.
