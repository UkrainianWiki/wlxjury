# Choosing a round's files

Choose a file source, then use **Filters** and the other controls to narrow the round's files. (On
a round whose source can no longer be changed on its form, the filters are under **Media
filtering**; a running round's source and filters are changed with
[Edit source and filters](#a-edit-source).)

<a id="a-choose-files"></a>
## Choosing the round's files

<a id="a-file-source"></a>Choose **File source** before saving a new round: no source is selected for
you, and a round can't be saved without one. Each choice shows its own settings under it:

- **All contest files** starts with the contest's current files; the choice shows their count. It
  can't be combined with a category the round only takes files from: choose the next one then.
- **Category within contest files** starts with contest files in the category you enter in
  **Only files in category**, under **Filters**. A category used only to leave files out is a filter
  on **All contest files**.
- <a id="a-commons-category"></a>**Commons category (all its files)** starts with every file that is
  directly in the category you enter in **Only files in category**, under **Filters**, as Commons has
  it, including files that are not among the contest's files. Files in its subcategories are not taken, as with **Category within contest
  files**. With **Either category** under **More category options**, the files of both categories are
  taken; with the other options the second category filters them as it does for any source. A category
  can give at most 100,000 files: the round's search for files stops with a message if it has more,
  or if it has none. A category that only redirects to another one (it has {{Category redirect}}) is
  read as it is, usually with no files: enter the category it redirects to. When you press **Save and find matching files**, the round's search for files
  lists the category's files on Commons and checks each one as a [file list](#a-file-list)'s line is
  checked, with the same filters, upload dates and conflicts of interest. Step 2 links the files
  found, with their statuses, as for a file list: **Eligible**, **Not eligible** (marked deleted on
  Commons, a filter, the upload dates) and **Not found** (a file the category lists but Commons no
  longer has). Under the choice, **Also add these files to the contest's files** decides whether the
  files from outside the contest join the contest's files ([what that does](#a-files-to-contest)).
  **Distribute new files** reads the category again, so files added to it on Commons since are
  taken; files that left it stay in the round. **Count new files** counts only the files of the last read of
  the category, so it may show fewer than **Distribute new files** then takes.
- **Previous round(s)** starts with the files of the earlier rounds you choose under it, with their
  vote filters and the cut (described below).
- <a id="a-file-list"></a>**File list** starts only with the files the list names, which may be
  Commons files outside the contest's files. Enter up to 100,000 non-empty lines, one file name or
  Commons link per line, in the box under the choice, and press **Save and find matching files**. The
  box takes about 30,000 lines (the form sends at most 2 MB): for a longer list, upload it as a CSV
  file (below); the form says so if a pasted list is too large. For all the files of a whole contest,
  an international one included, choose **All contest files**, or **Category within contest files**,
  rather than a list. A list entered while another source is chosen is not used: the form asks you to
  choose **File list** or remove the list. A round's saved list is the exception: re-applying a list
  round with another source chosen, its saved list still in the box, saves the other source. While the
  round's files are found, each line is looked up on Commons, and a file it names is taken if the
  round's other settings allow it: its filters, leaving out conflicts of interest, and the rounds it
  leaves out. There is no way to take a file these rules leave out.

  Step 2, the review page, links the list: each line with what was found for it, by status:
  **Eligible**, **Not eligible**, and **Not found** (a file Commons doesn't have, a line with no file
  name, a title that leads to no file); a list uploaded from a round's files CSV also has **Not taken (export
  status)**: its files that were not in that round (disqualified or deleted there), which the list doesn't take. A line with an old name of a renamed file counts as the file
  it was renamed to; a line naming a file listed already is a **Duplicate**. A file the tool has
  marked deleted on Commons is listed under **Not eligible** as **Marked deleted on Commons**, and
  the round doesn't take it. With [upload dates](#a-upload-dates), a file uploaded outside them is
  listed as **Not eligible: uploaded before the upload dates** (or **after**), one whose first upload
  the tool hasn't checked yet as **Upload time not checked yet** (a later search for files asks Commons
  about it again), and one Commons gives no upload time for as **No upload time on Commons** (not asked
  again); re-applying a round in review looks its list up again. If a file's information
  on Commons differs from what the tool stored, the list says so; the information found for the list
  is used. A list in which no line names a file can't be saved. A list whose files are all missing or
  not eligible leaves the round with no files, and it can't be distributed.

  Later, files the round takes from its list are those found then: one that is deleted on Commons,
  no longer passes a rule or is now in a round this round leaves out is left out, nothing takes its
  place, and the review page lists it. Files already in the round stay.

  <a id="a-file-list-csv"></a>**A CSV file as the list.** Under the box, **Or upload a CSV file** takes a
  file instead of typed lines: up to 100,000 rows that name a file, in a file of at most 10 MB (100,000
  rows of file name and file_id are about 7 MB). The file is one of:

  - a table whose first row names its columns: a **filename** column (or **img_name**), with the file
    name with or without `File:`, a Commons link too, and optionally **file_id**, the file's Commons
    page id. Other columns are ignored. Columns are separated by commas, semicolons or tabs; quoted
    cells may hold those, quotes and line breaks. The round's export (see
    [The round's files as CSV](results.md#o-round-entries)) is such a file;
  - one file name or Commons link per line, with no header row, as typed in the box.

  Save it as UTF-8: in Excel, **Save as** and choose **CSV UTF-8** (a plain "CSV" from a Cyrillic Excel
  is Windows-1251); a file in another encoding is refused, with that advice, rather than read wrongly. A
  quote that opens a cell (or a line, in a file without a header row) and is never closed is refused,
  naming the row where it opened. A cell that starts with `'` before `=`, `+`, `-`, `@` or another `'`
  loses that one `'`: it is the guard a spreadsheet export puts there, so a downloaded file uploads
  unchanged. Leave the box empty when you upload a file: the file's rows become the list, each line
  numbered as its row in the file (the header is row 1), and go through the same check as typed lines;
  the box shows them if the form comes back with an error, so the file need not be chosen again, unless
  the list is too long to show there (then choose the file again). A file with a typed list beside it is
  refused: clear the box or remove the file. A file over 10 MB is refused with its own message: remove the
  columns the list doesn't need, keeping filename and file_id (and, in a round's files CSV, status and added_how,
  so that its files not in that round stay not taken).

  A saved list too long to show stays as it is when the round's form is saved again. Its box can't be
  typed into then, since typed lines would replace the whole list: upload a new file to change it. The
  distributed round's source edit page can't replace such a list.

  A row's **file_id** is checked: if Commons gives the row's file name another page id (a file deleted
  and uploaded again under the same name, a wrong row), the line is listed under **Not found** as
  **file_id doesn't match**, and the round doesn't take it. A file_id that is no whole number is
  **file_id is not a page id**. A file_id doesn't make a line a duplicate by its name: two rows naming one
  file are told apart by the page id Commons gives, so a wrong file_id on an earlier row doesn't hide a
  later right one. The box shows a row's file_id after its name, separated by a tab and `file_id=`; a
  typed or pasted line written that way is read the same, as the file's page id. The list's page has
  **Download the lines (CSV)**: each line's number, the
  name and file_id as entered, its outcome and status, and the title and page id found.

  <a id="a-files-to-contest"></a>**Also add these files to the contest's files.** Under the list and under
  **Commons category (all its files)**, a box, unticked by default, decides where the round's files from outside
  the contest end up. It is a setting of the round: the form of a new round, or of one being re-applied, shows the box
  ticked once it is on; a running or stopped round's form shows it read only beside the round's source ("Also add
  these files to the contest's files: Yes" or "No"), and the apply form of
  [**Edit source and filters…**](#a-edit-source) shows the box and lets you change it with the change. Unticked, the files the round takes stay the round's only, as before. Ticked, every search for the
  round's files (saving the round, **Re-apply filters**, **Distribute new files**, and the search after an
  applied change of source) adds every file of the round from outside the contest to the contest's files,
  those already in the round too, as an import adds files: the contest files page and its counts show them,
  and other rounds that take all contest files, or a category within them, can take them with **Distribute new
  files** or a re-apply. Tick it for files that belong to the contest and were missed by its import;
  leave it for files you want in this round only (another contest's, an exception). Files added can't be
  taken out of the contest's files again, so ticking it asks you to tick **Yes, add them** under it before
  the save. A contest whose files come from a category (not yet a list of its own) gets its own file list
  first, that category's files copied into it: **Yes, add them** says which category and how many files, and
  afterwards the review page and the round's change log say "The contest now uses its own file list (N files
  copied from Category:…)". The review page says how many files the latest search added, and the change log
  records the setting and, for each search, the number of files it actually added. A contest whose files come
  from a category another contest uses too gets none added (the box and the review page say so): import the
  contest's files first, which gives it a list of its own.

  Under **Add extra files** the same box is a choice for that add only: ticked, the files of that list from
  outside the contest join the contest's files, again after **Yes, add them** (not asked when the round's own
  setting is on, which adds them anyway). Files added this way aren't put in the contest's countries (an
  import reads those from Commons): an international contest's country counts and filters include them only
  once an import reads them from Commons.

The filters add up: a file must pass all applicable filters. Leave a filter at its default to not
use it. Filters are optional with every source: a round for all contest files may use any of them
(leaving out a category's files included) or none. Only a category the round takes its files from
needs **Category within contest files** (or **Commons category (all its files)**) as its source. **Add extra files** is a separate operation:
its extra files follow the existing add-files rules rather than becoming the source list.

**From earlier rounds**

- **Previous rounds**: take the files of one or more earlier rounds, which must all be rated the
  same way (all yes/no, all comments only, or all rated on the same scale with the same number
  of criteria). With several, each earlier round a file was in is
  checked on its own, with its own jurors, votes and file score: a file is taken if it passes
  the filters in at least one of them.
- **Selected by at least X jurors**: for earlier yes/no rounds. A file is taken when at least X
  jurors selected it. The menu loads with the cut list when you choose a previous round: it offers
  the numbers of selections the earlier rounds' files reached, from 1 up to the most any file got,
  each with how many files it keeps with the other filters, for example **2 (340 files kept)**; **No
  filtering** (for example **No filtering (1,200 files kept)**) takes all the files of the earlier
  rounds. Until it has loaded, the menu shows **No
  filter (all files of the previous round)**. A saved number that the votes no longer reach stays
  chosen, marked **(above available votes)**.
- **Number of top files from the previous rounds** (the cut): take only the best files of the
  earlier rated or yes/no rounds. The cut list loads when you choose a previous round. See
  [The top files](#a-top-files).
- The **rejection filter**: take or drop files by how many jurors rejected them in the earlier
  rounds. See [The rejection filter](#a-rejection-filter).
- <a id="a-leave-out-rounds-setting"></a>**Leave out files that are in round(s)**: choose one or more other rounds of the contest. A file
  that is in any of them isn't taken, whatever the votes it got there. It works with or without
  previous rounds, and with every other filter. See the [example](#a-leave-out-rounds) below.

**By the file itself**

- **Media Type**: **All**, **Video** or **Image**.
- <a id="a-category-first"></a>**Only files in category**: a Commons category. Only the contest's files that are directly in
  it are taken, not the files of its subcategories.
- <a id="a-category-second"></a>**Leave out files in category**: a Commons category whose files are not taken. Fill either
  box, both or neither: with both, the round takes the files of the first category that are not
  in the second. Typing in either box suggests Commons categories.
- <a id="a-category-options"></a>**More category options** (closed at first): what the second box does. **Leave its files out**
  is the default. **Files must be in both categories** takes only the files that are in the two
  categories, and the second box reads **…and also in category**. **Files may be in either
  category** takes the files of both, and the second box reads **…or in category**. These two
  need both boxes filled. The **Filters** section opens by itself when the round has a
  category.
- **Regions** and **Monument ids (comma separated)**: for contests where the tool knows the
  regions (at present Ukraine's, Wiki Loves Monuments and Wiki Loves Earth alike). Choose one or more
  regions, or list monument ids. A file's region is the first part of its monument id (`07` of
  `07-101-0001`). The list has only the real regions, so a file of a special nomination (its own
  monument id prefix) or a file without a monument id is left out by any choice of regions. To
  leave out just these files, tick **Select all** at the top of the regions list.
- **Minimum resolution (Mpx)** and **Minimum file size (MB)**: leave out small files.
- **Special nomination**: only the files of one special nomination, for contests that have them.

<a id="a-upload-dates"></a>**Upload dates** (under the filters): which files the round takes by when they were first
uploaded to Commons. Choose one:

- **No date rule**, the default: the upload time plays no part, as in rounds created before this
  setting.
- **Use contest upload dates**: the contest's upload period, as its admins set it on the contest's
  files page ([Upload period](contest-files.md#a-upload-period)); the choice shows it. It can't be
  chosen while the contest has none.
- **Custom upload range**: a **First day** and a **Last day** of your own, read in the contest's
  timezone.

Both days are included: the period runs from midnight at the start of the first day to midnight at
the end of the last day, in the contest's timezone (Europe/Kyiv unless the contest's admins changed
it), summer time changes included. A file counts by its **first upload**, its oldest version on
Commons, so a new version uploaded after the contest never makes an on-time file late. A file
uploaded before the first day or after the last day is not taken. Two kinds of files are not taken
either, and are counted apart, not as late:

- **Upload time not checked yet**: a file of the round's source (the contest's files, the previous
  rounds' files, or the files of its list) whose first upload the tool hasn't asked Commons about yet,
  usually a file imported before the tool recorded first uploads. Every later search for files
  ("Distribute new files", re-applying the filters) asks Commons about these files first, and takes
  each once its first upload is known and within the dates. Root's **Check first uploads** records
  them for the whole contest.
- **No upload time on Commons**: Commons answered the file's history without an upload time. It is
  not asked again.

A file added with **Add extra files** is checked when it is added: one uploaded outside the dates, or
whose upload time Commons doesn't give then, is not added and is reported with the job; it is not
looked up again later, so add it again. There is no way to take a file these dates leave out.

While some candidates have no recorded upload time yet, **Count new files** and the cut list say how
many: the search for files looks them up first, so it may take more files than the count, and the
cuts may change. A round with a top N and upload dates is refused on saving while files it ranks have
no recorded upload time: the form names the first ten of them and how many there are. The search for
files would ask Commons about them first and rank again, and files Commons can't answer stay out, so
the cut it checked could change. Ask the tool's administrators to check first uploads (root's
**Check first uploads** records them for the contest); or tick
**Save anyway**, shown with the refusal: the round is saved and its search for files looks them up and
ranks again (if the cut then falls inside a tie, the search stops and says so: choose the top N again);
or save the round without a date rule.

The round saves the dates it applies when it is saved: changing the contest's period or timezone
later doesn't change a saved round. Re-applying a round in review with **Use contest upload dates**
takes the contest's dates as they are then; the form says when they differ from the round's. Once
the round is distributed, its rule is shown but can't be changed on the form.

While a round waits for review and has no votes, its source and filters can be changed and
re-applied. Re-applying a list round looks its list up again, so files that were not eligible are
considered again. A list round whose first search for files failed (for example, Commons didn't
answer) can be re-applied with its list as well, or its job retried.

<a id="a-leave-out-rounds"></a>
**Example: the files of the previous round that didn't pass into round X.** Round Q-00 still has
files nobody voted for, and round Q-01 took its selected files. A round Q-00-1 for the rest of
Q-00 (its rejected and unvoted files), of 4 Mpx and up, without the special nominations, with one
of four jurors per file, yes/no:

- **Previous rounds**: Q-00. **Selected by at least X jurors**: **No filtering** (all of Q-00's files).
- **Leave out files that are in round(s)**: Q-01.
- **Minimum resolution (Mpx)**: 4.
- **Regions**: **Select all** (the special nominations' files have no region of the list).
- **Jurors**: the four jurors; **Jurors per file**: each file to 1 juror; **Rating type**: Yes/No.

The round keeps the setting: "Distribute new files" later leaves out the files that are in Q-01
then. The files of the rounds to leave out are read while the round's distribution runs, so a file
that reaches Q-01 after that stays in Q-00-1 too. The form therefore refuses a round to leave out
that is still being distributed, or whose creation's distribution failed ("The round to leave out,
Q-01, is still being distributed, or its distribution failed…"): let it finish, or retry it, then
save again. In the same way "Distribute new files" on Q-01 (or resuming its failed distribution) is
refused while Q-00-1 is being filled ("A round that leaves out this round's files, Q-00-1, is still
being filled…"), and a Retry of Q-01's distribution on its job page fails with that message:
distribute again when Q-00-1's distribution has finished. The form also refuses the round itself, rounds of another contest ("The
rounds to leave out must be other rounds of this contest") and a round that is also a previous
round of the new round, which would leave it with no files ("A round to leave out can't also be a
previous round of this round…").

<a id="a-top-files"></a>
## The top files (the cut)

**Number of top files from the previous rounds** takes only the best files of the earlier rounds:
for example the 50 best-rated files of a regional round go on to the national round. It shows once
you choose previous rounds that are rated or yes/no. The files are ranked best first by the earlier
rounds' votes, after the section's other filters, and the round takes those above a **cut**.

**Choosing the cut.** The form loads the cut list as soon as you select a previous round, or
when you open a form that already has one selected. Each option shows the number of files and
the last score included, such as **top 88 · score ≥ 8.0**. For a yes/no round it shows the last
vote level included, such as **top 88 · 3 yes, 0 no**.

- Files with the same score are never split, so only cuts between two different scores are
  listed: you can't pick a number that falls inside a tie. Under the list, the form says how many
  files can be taken in all.
- All available cuts are listed in order by number of files.
- **No top N** takes all the matching files.
- The list refreshes in place when you change the previous rounds or a filter that affects the
  ranking. If the earlier rounds’ votes changed since the cut was chosen, the form tells you.
  If you save during a refresh, the form waits for it to finish.

Nothing is saved until you save the form. The round's [change log](statistics.md#o-round-changes)
records the cut and its selection details.

**The round keeps** (earlier rated rounds): **the files scoring at least the cut's score** (the
default) or **the top N files**. A score can't fall inside a tie, so the files scoring at least it
are taken even if votes change before the round's files are chosen (their number may then change).
The top N takes exactly N files; if votes change so that N falls inside a tie, the round's setup
stops and asks for a new N. The score follows the earlier round's [file score rule](scoring.md#a-score-rule).
For a round with [criteria](scoring.md#a-criteria), each juror's mark for a file is the sum of
their criteria marks. The round's rule then averages or totals those sums across jurors. The hint
under the choice says which rule applies.
Earlier yes/no rounds always keep the top N.

<a id="a-top-files-binary"></a>
**Top files of a yes/no round by** (earlier yes/no rounds) decides how their files are ranked for
the cut:

- **Approvals, then fewest rejections**, the default: the most "yes" votes first, and among those
  the fewest "no";
- **Approvals minus rejections**: "yes" votes less "no" votes;
- **Approvals only**: the "yes" votes alone.

A round created before this choice existed shows **Legacy rule** and keeps it. The results' menu of
orders for a yes/no round uses the same orders, see [Results](results.md#o-results).

**Show this cut in the ratings**: opens the earlier round's ratings in a new tab, on the page with
the cut, with a line between the last file taken and the first one left out. It is offered only
when those ratings list the same files in the same order: one earlier round, none of the other
filters of this section (leaving out conflicts of interest counts only when one of their files is
in that round), and all the jurors' votes visible to you there (not while you are a juror of that
round and it is open).

**Rounds saved earlier.** A round saved earlier with both a number of top files and a minimum score
keeps them. Re-applying its filters asks you to choose one cut; a number that now falls inside a
tie is explained ("N = 45 is inside a tie (places 41–48); choose 40 or 48"), and you choose
another. On an existing round whose filters can't be changed, the cut is shown locked.

<a id="a-rejection-filter"></a>
## The rejection filter

The rejection filter uses how many jurors rejected each file in an earlier round, each earlier
round on its own. On the create-round form, it shows when you choose an earlier yes/no round
or a rated round with worst marks enabled. A worst mark counts as a rejection. A saved filter
still counts worst marks already given if the earlier round turns the option off.

In **Rejected files**, choose what to do and how many rejections to require in one step.

- Choose **No filtering** to ignore rejections (before the menu's counts load, it reads **No filter
  (keep rejected files)**).
- Choose **Exclude files with 2 or more rejections** to leave out files that two or more jurors
  rejected. If a file appeared in several earlier rounds, it is left out only if it reached the
  rejection threshold in each of those rounds.
- Choose **Keep only files with 2 or more rejections** to review the files that two or more jurors
  rejected.

The approval and rejection menus offer thresholds reached by the previous rounds' votes. Each
choice shows how many distinct files it would keep with the other filters applied, before a Top N
cut. A file that appeared in two previous rounds counts once.

<a id="a-add-files"></a>
## Adding files by name

In **Add extra files**, type or paste file names or Commons addresses, one per line, in **Files to
add**. The tool adds these files to the round whatever its filters say, except the [upload
dates](#a-upload-dates) and, when the round [leaves them out](conflicts.md#a-leave-out-conflicts),
conflicts of interest: such files are left out and reported. Files already in the round, or
disqualified from it, are skipped. If a line doesn't name a file, nothing is added and the page lists the lines.
You can add files this way both when you create a round and later.
Tick **Also add these files to the contest's files** beside them to add them to the contest's files
too ([what that does](#a-files-to-contest)).

<a id="a-distribute-new-files"></a>
## Distributing new files

When files are added to the contest after a round was created, or a file list is added to it,
the round can take them. Open the round form: the box **Distribute new files** is there, and
**Count new files** shows how many files the round would take. Tick the box and press **Save** to start the
distribution of these files to the round's jurors, by the same filters as before.

A round whose source is a [Commons category](#a-commons-category) reads the category on Commons again
each time: **Distribute new files**, and **Find the matching files again** on the Rounds page, save
a new reading of the category and add its eligible files that the round doesn't have yet. Files that
left the category since stay in the round. With the round's setting [**Also add these files to the
contest's files**](#a-files-to-contest) on, each such reading adds every file of the round from outside the contest
to the contest's files, not only the new ones; the setting is changed on a new round's form, by a re-apply, or on the
apply page of **Edit source and filters…**. **Count new files** doesn't ask Commons: once the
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
shows the source and the filters read only, and its **Filters** point to the link. To change them, use **Edit source and filters…** beside
the round's source, at the top of the round form (above its fields) or on its [review
page](round-review.md#a-review). The link is there for the contest's admins and root, not for organizers, and not for an admin who is a juror
of the round while it is open (who sees only their own votes there: the page tells them so, and
another admin, or root, changes the round's files).

1. **Edit.** The page shows the round's **File source** and **Filters**, as for a new round. Change
   them and press **Preview the change**. The round's other settings (its name, conflicts of
   interest, extra files, jurors) keep their own controls on the round form. A [file
   list](#a-file-list) can be chosen or changed too: the preview looks its lines up on Commons, and
   links them by status (not found, not eligible, all), as the review page links a list round's.
   Applying it makes that list the round's source.
2. **Preview.** A preview runs in the background and changes nothing: not the round's files, its
   settings or its jurors' tasks. One preview of a round runs at a time: while another admin's runs,
   yours is not started and the form says so; preview yours when it has finished. When it is done, it shows the files before and after (with the
   voted files kept, and with them disqualified), the settings before and after, the rounds the
   change affects, and the files by what would happen to them: **Added**; **Leaving, no votes**
   (with their open tasks); **Leaving, voted**; **Conflicts of interest** (not removed here: they
   have their own page); **Kept: upload time not checked**; **Added by hand or list** (kept);
   **Already disqualified** (they stay disqualified, even if they match again); **Deleted on
   Commons**; **Unchanged**. Older files of the round (from before the tool recorded how a file was
   added) are judged like any other and marked "older entry".
3. **Apply.** <a id="a-apply-source"></a>Under the counts, **Apply this change** repeats what the
   change does, with the number of cast votes of the voted files that no longer match, and warns
   about the rounds that take files from this round (their files and votes don't change; their next
   **Distribute new files** takes only files still in this round), the rounds that leave this
   round's files out (their files don't change; their next **Distribute new files** also leaves out
   the files added here), and the results (disqualified files' votes no longer count). Pressing
   **Apply the change** starts a job:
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
   - with a file list or a Commons category as the new source, the form has [**Also add these files to the
     contest's files**](#a-files-to-contest), ticked as the round has it: the change saves your choice, and
     turning it on (after **Yes, add them**) makes the **Distribute new files** that follows add the round's
     files from outside the contest to the contest's files, those already in the round too. Another source
     turns it off.

   The preview page shows the job while it runs, then what it did: the files that left, the voted
   files disqualified or kept, the files kept because their upload time is not checked yet, and the
   files that got their first vote after the check, listed: they stay in the round whatever you
   chose for the voted files (this can happen while the round is open again after a failure,
   before its **Retry**); then the **Distribute new files** job. An applied preview is not called out of date: its
   own change is what changed the round.
   - <a id="a-apply-voted"></a>**Voted files that no longer match** (asked only when there are
     some, with nothing chosen for you): **Keep them in the round, with their votes**, or
     **Disqualify them**: they leave the round and their cast votes are set aside, so the round's
     results no longer count them.
   - <a id="a-apply-reason"></a>**Reason for the change** (required, at most 255 characters): kept
     with the change in the round's change log, with your name, and shown there as "Reason: …"
     ([Changes to a round](statistics.md#o-round-changes)).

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
the round's files or jurors per file starts, the conflicts page's **Disqualify** and **Requalify**
are refused, and so is **Re-apply filters** on the round form. A save of the round form that
changes **Leave out conflicts of interest** (shown locked meanwhile), or the file score of a round
whose files this round takes, is refused as a whole: nothing of it is saved. Any other save goes
through (the name, the directions, the coordinator note, the deadline and the other details), but
its **Distribute new files** and pasted list of files are refused, the form saying the round is
saved and its new files weren't distributed. The round form and the review page say so in place of
**Edit source and filters…**, with the job's number and reference. If a Retry can't finish it, give those to the tool's
administrators. If a Retry is no
longer possible (the round's source or settings changed since), **root** can **Abandon** the change
on the Rounds page, with a reason: the change stays partly applied, the files it removed stay
disqualified with their votes aside, and the round's files can be changed again.

The review page shows the round's latest change of source and filters, with a link to its preview:
the contest's organizers open it read only, without the apply form. A change previewed after the
latest apply, and not applied, has a line and a link of its own there.
