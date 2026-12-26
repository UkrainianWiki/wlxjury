<a id="a-review"></a><a id="reviewing-a-rounds-images"></a><a id="reviewing-a-rounds-files"></a>
# Matching files: reviewing a round's files

A new round's files are found first and wait on the round's **Matching files**, a tab of the
[round's menu](rounds.md#a-round-menu), so a wrong filter is caught before any juror gets a file.

The page is step 2 of the round's setup. Its header names the round, says its state, for example
**Setting up – step 2 of 3: check the files**, and marks **Matching files** in the menu. Under the
menu, a line says "Check the matching files, then go on to the jurors". Once the files are found,
a line says how many match, for example "12 files match (the contest has 340)". The page's main
button is **Next: jurors and voting**, which opens **Jurors and voting** (its jurors form, step 3).
While the files are being found, or if none matches, that button is disabled and says why.

<img src="images/admin-review-head.png" alt="Matching files of a round whose files are found: its header with Setting up – step 3 of 3: choose jurors and the menu, File rules ticked and Matching files marked; the line Check the matching files, then go on to the jurors; its deadline, source and the contest's upload dates, the number of files that match, Download the round's files (CSV), the conflicts of interest among them, and Next: jurors and voting" width="1280">

The rounds list shows a round being set up as **Step 2 of 3: check the files** (with **Next:
matching files**) or **Step 3 of 3: choose jurors** (with **Next: jurors and voting**) in place of
Start; the round's name opens the same page.
The header of the round's pages shows the same step.

**Matching files** has tabs for the files **In the round**, **Deleted on Commons** and
**Disqualified**, each with its number of files after its name, and, for a round whose source is a
[file list](round-files.md#a-file-list-lines) or a Commons category, **List lines**. The first two show the round's
files as the contest's files page does (tiles, pages, the place menu, the large view). The
**Disqualified** tab lists the round's disqualified files, its conflicts of interest and their
history, where admins disqualify and requalify files ([The Disqualified tab of Matching
files](conflicts.md#o-conflicts-page)). Above the tabs are how the files were
added (for example by the round's filters or with **Add extra files**), the round's conflicts of
interest, if it has any, and its jurors. Under the header, as on the round's **Statistics**, are the
rounds it was created from (**Created from:**), its deadline, its directions for jurors and, for
the contest's admins and organizers, its coordinator note ([Directions, coordinator note and
deadline](round-create.md#a-round-details)).

The round's source is shown on this page, on the Rounds page, in **File rules**' **Which files** section
where that section is read, and on a preview, as a link to this page: for a [file list](round-files.md#a-file-list)
or a Commons category, its counts open the **List lines** tab, read only and paged (all the lines, or
the eligible, not eligible or not found ones); for any other source the link opens the first tab.

On this page itself the source links **List lines** from the other tabs. It is text when the round's
current source has no lines, on every tab, **List lines** showing an older or a proposed list included,
and on **List lines** showing the current version; on **List lines** showing an older or a proposed
version of a round whose source has lines, it links the current version's lines. The page also lists the checked files that the latest search left out (deleted on
Commons, no longer eligible, or in a round this round leaves out). **Download the round's files
(CSV)** downloads every file of the round with its page id, source, how it was added and its
disqualification ([The round's files as CSV](results.md#o-round-entries)).

With **Also add these files to the contest's files** ticked, the page says how many of the
round's files its latest search added to the contest's files. If the contest switched to a file
list of its own for them ([what that does](round-files.md#a-files-to-contest)), the page also says
which category's files it copied and how many.

<a id="a-review-upload-dates"></a>A round with [upload dates](round-files.md#a-upload-dates) shows
them here: their first and last day and the timezone, and whether they are the contest's dates or
the round's own. Under them, the files the dates left out are counted apart: **uploaded before**,
**uploaded after**, **with the upload time not checked yet** and **with no upload time on
Commons** (neither counted as late). For a file list these are its lines' statuses. For any other
round, the latest search for files counted them, and the first files not checked yet are listed by
name. These counts are of the files the search for files left out, not of the round's own files. A
later search for files ("Distribute new files", re-applying the filters) asks Commons about those
again; files with no upload time on Commons are not asked again.

Once the round is given out, its upload dates can change in **Which files** of its **File rules**
([Changing the upload dates](round-files-running.md#a-edit-upload-dates)). The files such a
change takes out are on the **Disqualified** tab with the code "source", as the files a filter's
change takes out. A file of the round whose upload time is still not checked (Commons gave no
answer for it) stays in the round if it passes every other rule; a file recorded with **no upload
time on Commons** leaves, as a file outside the dates does. While the round is open or stopped and
has files not checked, a line under the dates says how many: a preview of a change of the round's
files asks Commons about them again and lists those it keeps on its tab **Kept: upload time not
checked**, where a file Commons never answers for stays.

- On the **In the round** and **Deleted on Commons** tabs, the **Loading files** menu before the pager chooses
  **Pages** or **Continuous**, as on the contest's files page ([Pages or continuous
  loading](juror-gallery.md#j-tile-loading)): with **Continuous** the next files load as you scroll down, **Show
  earlier files** adds those before a page after the first, and Back from a file's large view opens the tab at that
  file. While the round's files are being searched, no files show,
  with either choice.
- The **place menu**, with the pager, is in the row under the tabs' line (in a wide window it stays
  under the top bar while you scroll), not in the top bar. It lists the contest's places with the files of the tab shown in each:
  the countries of an international contest (by the contest's country categories), the regions of
  a national one. Open it to check that each country (region) has the number of files it should;
  choosing a place shows only its files.
- In a file's large view you and the contest's organizers can write **comments**. They are the
  round's ordinary comments. Jurors see them only once the round is distributed, and so do the
  jurors of other rounds that have the same file.
- **Next: jurors and voting** opens **Jurors and voting**, the round's jurors form ([Choosing the
  jurors](round-jurors.md#a-round-jurors)). Until the round is distributed it is hidden from the
  jurors: they don't see it in their menus, its gallery or its large view.
- To change the files, open **File rules**. While the round waits for review
  and has no votes, you can change its filters (such as previous rounds, categories, regions and
  sizes), and the form's main button is **Re-apply filters**: the round's files are found again.
  Files the filters chose before (also those **Distribute new files** added) that no longer pass
  are taken out, and new matches are added. A top-N is chosen again from scratch (files you
  disqualified don't take a place in it). A file list is looked up again, so files that were not
  eligible are considered again. Files added as extras and disqualified files stay as they are.
- After a re-apply, **Matching files** shows how many files were added and removed, and the first
  removed files by name. Check the files again, and re-apply again if needed. If a re-apply fails
  or is cancelled, **Matching files** says so, and **Next: jurors and voting** stays disabled until
  you re-apply the filters or retry the job. Other changes on the form, such as the name, are saved
  only when a re-apply starts.
- If votes in the previous round(s) change after the files were found, **Matching files** and the
  jurors form warn you. Re-apply the filters to select by the current votes, or tick **Distribute
  anyway** on the jurors form to give out the files as they are.
- A file deleted on Commons while the round waits is never given to a juror.
- If you cancel the job that finds a new round's files (step 1), the round's setup is cancelled.
  The rounds list shows **Not started – its creation was cancelled**, with **Find the matching
  files again** in its row, which finds its files again; the round then waits on this page again.
  A cancelled or failed distribution (step 3) leaves the round at step 3, with **Next: jurors and
  voting** again. See [The distribution of files](round-create.md#a-distribution).

Once the round is distributed:

- **Matching files** says so in a notice at the top: "The round's files have been given out to its
  jurors. Follow the voting on Statistics." **Statistics** in the round's menu opens them, and
  **File rules** the round's rules. The header shows the round's state, for example **Active**.
- Its source and filters can still change: **Which files** on its **File rules** tab previews the
  change and applies it (see [Changing the files of a running round](round-files-running.md#a-edit-source)).
- The page then shows the round's latest change of source and filters, its state, and **View the
  preview**. The state is one of: previewed, being applied, applied, failed, cancelled, not applied
  because the round had changed since its preview, or left partly applied and abandoned by root. A
  change previewed after it and not applied has a line and a link of its own. On **List lines**
  showing that preview's proposed list, the line has no link: **Back to Preview of a file change** is there.
  An organizer who is a juror of the open round sees neither the line nor the preview (a preview
  shows which files are voted); a proposed list's **List lines** and its CSV open for them as for the
  rest of the page's staff, saying that it is a proposed list, without **Back to Preview of a file change**. An
  admin or root who is a juror of the round sees them as any admin does.

  <img src="images/admin-review-latest-change.png" alt="The latest change of source and filters, previewed and not applied, with View the preview, above Download the round's files (CSV)" width="1280">

<a id="a-review-repair"></a>**Root:** under the files of **In the round**, **Repair the round's file list** checks
the round's list of files against its votes and repairs any mismatch, in any state of the round
([Repairing a round's file list](round-create.md#a-image-check)).

The contest's organizers see **Matching files** too, without **Next: jurors and voting**; they can't
open **Jurors and voting** or re-apply the filters, and their **File rules** tab shows the round's
rules read only ([File rules, read](rounds.md#o-round-info)). They open the latest change's preview
read only, without **Edit source and filters…** or the apply form.
