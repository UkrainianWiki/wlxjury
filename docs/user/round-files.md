# Choosing a round's files

Choose a file source, then use **Filters** and the other controls to narrow the round's files. This
page also covers the top-files cut, the rejection filter and adding files by name.

On a round whose source can't be changed now, its source and **Filters** are read only, as rows of
its **Which files** section. A running round's **Which files** has its own form, which previews a
change before it is applied: see [Changing the files of a running round](round-files-running.md#a-edit-source).

While a round waits for review and has no votes, you can change its source and filters and re-apply
them. Re-applying a list round looks its list up again, so files that weren't eligible are
considered again. If a list round's first search for files failed (for example, Commons didn't
answer), you can re-apply it with its list as well, or retry its job.

<a id="a-choose-files"></a>
## Choosing the file source

<a id="a-file-source"></a>Choose **File source** before saving a new round: no source is selected for
you, and a round can't be saved without one. Each choice shows its own settings under it:

- **All contest files** starts with the contest's current files; the choice shows their count. To
  take files only from one category, choose **Category within contest files** instead.
- **Category within contest files** starts with contest files in the category you enter in
  **Category**, right under the choice, and, under **More category options**, an optional second
  category.
  - Without scripts in the browser, the box is **Only files in category**, under **Filters**.
  - To leave a category's files out, choose **All contest files** and use **Leave out files in
    category**.
  - If you choose another source after entering a category, the form clears the category and its
    options so that they don't act as a filter; choosing a category source again brings them back.
- <a id="a-commons-category"></a>**Commons category (all its files)** starts with every file that is
  directly in the category you enter in **Category**, right under the choice, as Commons has it,
  including files that are not among the contest's files:
  - As with **Category within contest files**, the round doesn't take files in its subcategories.
  - With **Either category** under **More category options**, the round takes the files of both
    categories; with the other options the second category filters them as it does for any source.
  - A category can give at most 100,000 files: the round's search for files stops with a message if
    it has more, or if it has none.
  - The tool doesn't follow a category redirect: it reads a category that only redirects to another
    one (it has `{{Category redirect}}`) as it is, so enter the category it redirects to.
  - When you press **Save and find matching files**, the round's search for files lists the
    category's files on Commons and checks each file as it checks a [file list](#a-file-list)'s
    lines: the same filters, upload dates and conflicts of interest.
  - On step 2, the source line with its counts opens the **List lines** tab, as for a file list. Its
    status tabs are **Eligible**, **Not eligible** (marked deleted on Commons, left out by a filter, or
    outside the upload dates) and **Not found** (a file the category lists but Commons no longer has).
  - Under the choice, **Also add these files to the contest's files** decides whether the files
    from outside the contest join the contest's files ([what that does](#a-files-to-contest)).
  - **Distribute new files** reads the category again, so the round takes files added to it on
    Commons since; files that left it stay in the round. **Count new files** uses the category as
    last read, so it can show fewer files than **Distribute new files** then takes.

  <img src="images/admin-round-commons-category.png" alt="File source with Commons category (all its files) chosen: its help, Category:Castles in Ukraine typed in Category, Leave out files in category, More category options, and Also add these files to the contest's files" width="853">

  Files added to the category or removed from it on Commons don't change the round by themselves:
  they reach it only when the tool reads the category again:

  | Read again by | Files that left the category | Files new in the category |
  |---|---|---|
  | **Re-apply filters**, before the round is distributed | taken out (extras and files you disqualified stay as they are) | added |
  | **Distribute new files**, once it is distributed | stay in the round | added and given out |
  | [**Which files**' preview and its apply](round-files-running.md#a-edit-source), once it is distributed | without votes: leave; voted: stay or are disqualified, as you choose | added |
- **Previous round(s)** starts with the files of the earlier rounds you choose under it, with their
  vote filters and the cut (see [The top files](#a-top-files)).
- <a id="a-file-list"></a>**File list** starts only with the files the list names, which may be
  Commons files outside the contest's files. Enter up to 100,000 non-empty lines, one file name or
  Commons link per line, in the box **Files for the source list** under the choice, and press
  **Save and find matching files**.

  <img src="images/admin-round-source.png" alt="File source with File list chosen: three file names in Files for the source list, Or upload a CSV file, and Also add these files to the contest's files" width="853">

  The box takes about 30,000 lines (the form sends at most 2 MB): for a longer list, upload it as a
  [CSV file](#a-file-list-csv); the form says so if a pasted list is too large. For all the files
  of a whole contest, an international one included, choose **All contest files**, or **Category
  within contest files**, rather than a list.

  A list entered while another source is chosen is not used: the form asks you to choose **File
  list** or remove the list. Exception: if you re-apply a list round after choosing another source,
  the form saves the other source even though the old list is still in the box.

  While the round's files are found, the tool looks up each line on Commons and takes the file if
  the round's other settings allow it: its filters, leaving out conflicts of interest, and the
  rounds it leaves out. There is no way to take a file these rules leave out.

  <a id="a-file-list-lines"></a>The list's lines are the **List lines** tab of the round's **Matching files**,
  step 2 of the round's setup. The round's source line opens it, on the Rounds page, in **File rules**
  (its **Which files** section, where it is read) and on a preview, and so does the tab itself on **Matching files**. It shows each line with what was found
  for it, by status, each status a tab of its own with its count:

  - **Eligible**: the round takes the file
  - **Not eligible**: the round's settings leave the file out; a file the tool has marked deleted
    on Commons is listed here as **Marked deleted on Commons**
  - **Not found**: a file Commons doesn't have, a line with no file name, or a title that leads to
    no file
  - **Duplicate**: a line naming a file listed already (a line with an old name of a renamed file
    counts as the file it was renamed to)
  - **Not taken (export status)**, in a list uploaded from a round's files CSV: rows for files that
    weren't in that round (disqualified or deleted there); the list doesn't take them

  The tab is part of **Matching files**: the round's [header and menu](rounds.md#a-round-menu) and the
  page's other tabs stay above it, and the Rounds page's filter stays in its links. Long lists are paged.

  A round keeps its last versions of the list: a preview of a change of its files links the list it
  proposes, which the tab shows with **Back to Preview of a file change**, and an older version opens from the link
  that names it. The tab is there for a round whose source is a file list or a
  [Commons category](#a-commons-category); for another round only while it shows such a version.

  <img src="images/admin-round-file-list-lines.png" alt="A file list's lines on Matching files, its List lines tab marked among the page's tabs: the tabs All lines 6, Eligible 3, Not eligible 1 and Not found 1, and each line with what it was found as: three eligible files, one not eligible with its reason (fewer megapixels than the round's minimum), one missing and one duplicate" width="1280">

  <a id="a-file-list-reasons"></a>A file that isn't eligible says which of the round's rules left it out,
  and the files that aren't eligible are counted by reason: under the status tabs of **List lines**, and
  beside the round's source on the other tabs of **Matching files** once every line has been looked up (while
  lines are still being looked up, **List lines** says so and counts the files checked so far, and the source
  shows no count by reason). If a
  file breaks several rules, it shows the first one in the order of this list:

  - **Not eligible: conflict of interest (the author is one of the contest's members, series admins or
    root users)**: the round leaves out conflicts of interest, and the file's author is one of those
    people (members of any role but "no": jurors, organizers, admins, board, auditors, staff). The
    reason doesn't name the person, and the Disqualified tab of the round's **Matching files** doesn't
    list the file either: it covers only the files in the round. To take such files, untick **Leave
    out conflicts of interest** on **File rules**. Only those who may open that tab see this reason;
    anyone else
    sees **Not eligible**.
  - **Not eligible: in a round this round leaves out**: the file is in a round chosen under **Leave out
    files that are in round(s)** on **File rules**. Change that choice to take it.
  - **Not eligible: not taken by the round's category rule**, **not in the round's regions**, **not one
    of the round's monument ids**, **not in the round's special nomination**, **not the round's media
    type**, **smaller than the round's minimum file size**, **fewer megapixels than the round's
    minimum**: the round filter of that name leaves the file out. Change the filter on **File
    rules** to take it.

  A line shows only the first reason, as it was when the list was last looked up. Changing a setting
  doesn't change the lines: they keep the reason of that check until the list is looked up again, by:

  - **Re-apply filters**, while the round is in review: the form saves the list again, and the tool
    looks every line up with the round's new settings
  - **Which files**' **Preview the change**, once the round is distributed: its preview looks the list up, and
    applying the change makes that check the round's list
  - for a **Commons category** source, also **Distribute new files** and **Find the matching files
    again**, which read the category again

  **Distribute new files** and **Find the matching files again** on a file list don't look its lines up
  again (see below). A file that also breaks a rule further down this list stays out after you change the
  setting of its first one, and shows that next reason after the next look-up.

  A list checked before the tool recorded reasons shows **Not eligible** alone on its lines. Its files
  are counted as **no reason given** only beside other reasons (files marked deleted, or outside the
  upload dates); if none of its files has another reason, no count by reason is shown. The **Not
  eligible** tab lists the files of every reason.

  With [upload dates](#a-upload-dates), a line can also have one of these statuses:

  - **Not eligible: uploaded before the upload dates** (or **after**): a file uploaded outside them
  - **Upload time not checked yet**: a file whose first upload the tool hasn't checked yet; a later
    search for files asks Commons about it again
  - **No upload time on Commons**: a file Commons gives no upload time for; the tool doesn't ask
    again

  Re-applying a round in review looks its list up again. If a file's information on Commons differs
  from what the tool stored, the list says so, and the round uses what Commons gives now. A list in
  which no line names a file can't be saved. A list whose files are all missing or not eligible
  leaves the round with no files, and it can't be distributed.

  Each later search for the round's files (such as **Distribute new files**) checks the list's eligible
  files against the round's rules again, without looking its lines up again: their statuses stay as
  the last look-up left them. A file now deleted on Commons, no longer passing a rule, or now in a round
  this round leaves out isn't taken, nothing replaces it, and **Matching files** lists it. Files
  already in the round stay.

  <a id="a-file-list-csv"></a>**A CSV file as the list.** Under the box, **Or upload a CSV file** takes a
  file instead of typed lines: up to 100,000 rows that name a file, in a file of at most 10 MB (100,000
  rows of file name and `file_id` are about 7 MB). The file is one of:

  - one file name or Commons link per line, with no header row, as typed in the box (a name may hold
    a comma)
  - a table, with or without a header row: the tool finds the column of file names by what it holds,
    whatever its name

  In a table, the tool takes as the list the column in which most of the first 200 rows name a file
  (a name ending in an extension such as `.jpg`, a name with `File:`, or a Commons link). The first
  row is a header if its cell in that column names no file. Columns are separated by commas,
  semicolons or tabs; quoted cells may hold those, quotes and line breaks.

  A column named `file_id` in the header, the file's Commons page id, is read too; other columns
  are ignored. A column named `filename` (or `img_name`) is the list whatever it holds. The round's
  export (see [The round's files as CSV](results.md#o-round-entries)) is such a file.

  <img src="images/admin-round-file-list-csv.png" alt="Or upload a CSV file with a file chosen, regional-shortlist.csv, and its help" width="853">

  For example, each of these two files gives the list `Castle.jpg`, `File:Tower.png`. One name per
  line:

  ```
  Castle.jpg
  File:Tower.png
  ```

  A table with a header row:

  ```
  photo,author,year
  Castle.jpg,Anna,2024
  File:Tower.png,Petro,2025
  ```

  The tool refuses a file in which no column mostly holds file names. It also checks how the file is
  written:

  - Save it as UTF-8: in Excel, **Save as** and choose **CSV UTF-8** (a plain "CSV" from a Cyrillic
    Excel is Windows-1251). The tool refuses a file in another encoding, with that advice, rather
    than read it wrongly.
  - The tool refuses a quote that opens a cell (or a line, in a file without a header row) and is
    never closed, naming the row where it opened.
  - The tool removes one leading `'` before `=`, `+`, `-`, `@` or another `'`. The tool's own CSV
    exports add it so that a spreadsheet doesn't read the cell as a formula, so a file downloaded
    from the tool uploads unchanged.
  - Leave the box empty when you upload a file. The file's rows become the list and go through the
    same check as typed lines; each line is numbered as its row in the file (the header is row 1).
  - If the form comes back with an error, the box shows the file's rows, so you don't need to
    choose the file again. If the list is too long to show there, choose the file again.
  - The tool refuses a file with a typed list beside it: clear the box or remove the file.
  - The tool refuses a file over 10 MB with its own message: remove the columns the list doesn't
    need, keeping `filename` and `file_id` (and, in a round's files CSV, `status` and `added_how`, so
    that its files not in that round stay not taken).

  A saved list too long to show stays as it is when **File rules** is saved again. You can't type
  in its box then, since typed lines would replace the whole list: upload a new file to change it,
  on **File rules** (in a distributed round, in its **Which files**).

  The tool checks a row's `file_id`: if Commons gives the row's file name another page id (a file
  deleted and uploaded again under the same name, or a wrong row), the line is listed under **Not
  found** as **file_id doesn't match**, and the round doesn't take it. A row whose `file_id` isn't a
  whole number is listed as **file_id is not a page id**.

  The tool finds duplicates by the page id Commons gives, not by `file_id`: a wrong `file_id` on an
  earlier row doesn't hide a later, correct row for the same file. The box shows a row's `file_id`
  after its name, separated by a tab and `file_id=`; a typed or pasted line written that way is read
  the same, as the file's page id. **List lines** has **Download the lines (CSV)**: each line's
  number, the name and `file_id` as entered, its outcome and status, and the title and page id
  found.

  <a id="a-files-to-contest"></a>**Also add these files to the contest's files.** Under the list and
  under **Commons category (all its files)**, a box, unticked by default, decides where the round's
  files from outside the contest end up. Tick it for files that belong to the contest and were
  missed by its import; leave it for files you want in this round only (another contest's, an
  exception):

  - Unticked, the files the round takes stay the round's only.
  - Ticked, every search for the round's files adds every file of the round from outside the
    contest to the contest's files, those already in the round too, as an import adds files. The
    searches are: saving the round, **Re-apply filters**, **Distribute new files**, and the search
    after an applied change of source. The contest files page and its counts show the added files,
    and other rounds that take all contest files, or a category within them, can take them with
    **Distribute new files** or a re-apply.

  The box is a setting of the round:

  - The form of a new round, or of one being re-applied, shows the box, ticked once it is on.
  - A running or stopped round's [**Which files**](round-files-running.md#a-edit-source) shows the
    box as a new round's form does; its preview carries it, and applying the change saves it. Where
    that section is read only, it shows the setting as a row ("Yes" or "No").

  Files added can't be taken out of the contest's files again, so ticking the box asks you to tick
  **Yes, add them** under it before the save. If the contest's files come from a category (not yet
  a list of its own), the tool first gives the contest its own file list, a copy of that category's
  files. **Yes, add them** says which category and how many files, and afterwards **Matching files**
  and the round's change log say "The contest now uses its own file list (N files copied from
  Category:…)".

  **Matching files** says how many files the latest search added, and the change log records the
  setting and, for each search, the number of files it actually added. A contest whose files come
  from a category another contest uses too gets none added (the box and **Matching files** say so):
  import the contest's files first, which gives it a list of its own.

  Under **Add extra files** the same box is a choice for that add only: ticked, the files of that
  list from outside the contest join the contest's files, again after **Yes, add them** (not asked
  when the round's own setting is on, which adds them anyway). Files added this way have no country
  until an import reads it from Commons, so an international contest's country counts and filters
  leave them out until then.

<a id="a-round-filters"></a>
## Narrowing the files with filters

The filters add up: a file must pass all applicable filters. Leave a filter at its default to not
use it. Filters are optional with every source: a round for all contest files may use any of them
(leaving out a category's files included) or none. Only a round that takes its files from a
category needs a category source. **Add extra files** doesn't change the source; see [Adding files
by name](#a-add-files).

Filters that use earlier rounds:

- <a id="a-previous-rounds"></a>**Previous rounds**: take the files of one or more earlier rounds, which must all be rated the
  same way (all yes/no, all comments only, or all rated on the same scale with the same number
  of criteria). With several, each earlier round a file was in is
  checked on its own, with its own jurors, votes and file score: a file is taken if it passes
  the filters in at least one of them.
- <a id="a-selected-by"></a>**Selected by at least X jurors**: for earlier yes/no rounds. A file is taken when at least X
  jurors selected it. The menu loads with the list of [cuts](#a-top-files) when you choose a
  previous round: it offers the numbers of selections the earlier rounds' files reached, from 1 up
  to the most any file got, each with how many files it keeps with the other filters, for example
  **2 (340 files kept)**; **No filtering** (for example **No filtering (1,200 files kept)**) takes
  all the files of the earlier rounds. Until it has loaded, the menu shows **No filter (all files
  of the previous round)**. A saved number that the votes no longer reach stays chosen, marked
  **(above available votes)**.
- **Number of top files from the previous rounds** (the cut): take only the best files of the
  earlier rated or yes/no rounds. The cut list loads when you choose a previous round. See
  [The top files](#a-top-files).
- **Rejected files**: take or drop files by how many jurors rejected them in the earlier rounds.
  See [The rejection filter](#a-rejection-filter).
- <a id="a-leave-out-rounds-setting"></a>**Leave out files that are in round(s)**: choose one or more other rounds of the contest. A file
  that is in any of them isn't taken, whatever the votes it got there. It works with or without
  previous rounds, and with every other filter. See the [example](#a-leave-out-rounds) below.

Filters on the file itself:

- <a id="a-media-type"></a>**Media type**: **All**, **Video** or **Image**.
- <a id="a-category-first"></a>**Only files in category**: a Commons category. The round takes only the contest's files
  directly in it, not files in its subcategories.
- <a id="a-category-second"></a>**Leave out files in category**: a Commons category whose files are not taken. Fill either
  box, both or neither: with both, the round takes the files of the first category that are not
  in the second. Typing in either box suggests Commons categories.
- <a id="a-category-options"></a>**More category options** (closed at first): what the second box does:
  - **Leave its files out**, the default
  - **Files must be in both categories**: takes only the files that are in the two categories; the
    second box reads **…and also in category**
  - **Files may be in either category**: takes the files of both; the second box reads **…or in
    category**

  The last two need both boxes filled. The **Filters** section opens by itself when the round has a
  category.
- <a id="a-regions"></a>**Regions** and **Monument ids (comma separated)**: for contests where the tool knows the
  regions (Ukraine's, Wiki Loves Monuments and Wiki Loves Earth alike). Choose one or more
  regions, or list monument ids. A file's region is the first part of its monument id (`07` of
  `07-101-0001`). The list has only the real regions, so a file of a special nomination (its own
  monument id prefix) or a file without a monument id is left out by any choice of regions. To
  leave out only these files, tick **Select all** at the top of the regions list.
- <a id="a-min-size"></a>**Minimum resolution (Mpx)** (megapixels) and **Minimum file size (MB)**: leave out small files.
- <a id="a-special-nomination"></a>**Special nomination**: only the files of one special nomination, for contests that have them.

<img src="images/admin-round-filters.png" alt="The Filters section of a new round: Leave out files that are in round(s), Media type, Category:Castles in Ukraine in Only files in category, More category options open with Leave its files out chosen, Regions, Monument ids, Minimum resolution, Minimum file size and Special nomination" width="851">

<a id="a-upload-dates"></a>
## Taking files by upload date

**Upload dates** (under the filters): which files the round takes by when they were first
uploaded to Commons. Choose one:

- **No date rule**: the upload time plays no part. A new round starts here when the contest has no
  upload period.
- **Use contest upload dates**: the contest's upload period, as its admins set it on the contest's
  files page ([Upload period](contest-files.md#a-upload-period)); the choice shows it. It can't be
  chosen while the contest has none. A new round starts here when the contest has one, also a round
  that takes its files from previous rounds.
- **Custom upload range**: a **First day** and a **Last day** of your own, read in the contest's
  timezone.

<img src="images/admin-round-upload-dates.png" alt="Upload dates with Custom upload range chosen and both days set; under Use contest upload dates, the contest's upload period and its timezone" width="853">

Both days are included: the period runs from midnight at the start of the first day to midnight at
the end of the last day, in the contest's timezone (Europe/Kyiv unless the contest's admins changed
it), summer time changes included. A file counts by its **first upload**, its oldest version on
Commons, so a new version uploaded after the contest never makes an on-time file late. A file
uploaded before the first day or after the last day is not taken. Two kinds of files are not taken
either, and are counted apart, not as late:

- **Upload time not checked yet**: a file of the round's source (the contest's files, the previous
  rounds' files, or the files of its list) whose first upload the tool hasn't asked Commons about
  yet, for example a file imported before the tool recorded first uploads. Every later search for
  files (**Distribute new files**, re-applying the filters) asks Commons about these files first,
  and takes each once its first upload is known and within the dates. Root's [**Check first
  uploads**](root.md#a-first-uploads) records them for the whole contest.
- **No upload time on Commons**: Commons answered the file's history without an upload time. The
  tool doesn't ask again.

A file added with **Add extra files** is checked when it is added: one uploaded outside the dates,
or whose upload time Commons doesn't give then, isn't added and is reported with the job. The tool
doesn't check it again: add it again once Commons gives its upload time. There is no way to take a
file these dates leave out.

While some candidates have no recorded upload time yet, **Count new files** and the cut list say how
many: the search for files looks them up first, so it may take more files than the count, and the
cuts may change.

The form refuses to save a round with a [top N](#a-top-files) and upload dates while files it ranks
have no recorded upload time: it names the first ten of them and how many there are. The search for
files would ask Commons about them first and rank again, and files Commons can't answer stay out,
so the cut the form checked could change. You can:

- ask root to run **Check first uploads**, which records them for the contest
- tick **Save anyway**, shown with the refusal: the round is saved and its search for files looks
  them up and ranks again (if the cut then falls inside a tie, the search stops and says so: choose
  the top N again)
- save the round without a date rule

Saving a round fixes the dates it applies: changing the contest's period or timezone later doesn't
change a saved round. Re-applying a round in review with **Use contest upload dates** takes the
contest's dates as they are then; the form says when they differ from the round's. Once the round is
distributed, **Which files** on its **File rules** changes the rule through a preview: see [Changing
the upload dates](round-files-running.md#a-edit-upload-dates).

<a id="a-leave-out-rounds"></a>
## Example: leaving out the files of another round

Round Q-00 still has files nobody voted for, and round Q-01 took its selected files. To make round
Q-00-1 for the rest of Q-00 (its rejected and unvoted files), with files of 4 Mpx and up, no special
nominations, each file to one of four jurors and yes/no votes, set:

- **Previous rounds**: Q-00. **Selected by at least X jurors**: **No filtering** (all of Q-00's files).
- **Leave out files that are in round(s)**: Q-01.
- **Minimum resolution (Mpx)**: 4.
- **Regions**: **Select all** (the special nominations' files have no region of the list).
- **Jurors**: the four jurors; **Jurors per file**: each file to 1 juror; **Vote type**: Yes/No.

The round keeps the setting: **Distribute new files** later leaves out the files that are in Q-01
then. The tool reads the files of the rounds to leave out while the round's distribution runs, so a
file that reaches Q-01 after that stays in Q-00-1 too. For that reason the tool refuses:

- on the form, a round to leave out that is still being distributed, or whose creation's
  distribution failed ("The round to leave out, Q-01, is still being distributed, or its
  distribution failed…"): let it finish, or retry it, then save again
- **Distribute new files** on Q-01 (or resuming its failed distribution) while Q-00-1 is being
  filled ("A round that leaves out this round's files, Q-00-1, is still being filled…"); a Retry of
  Q-01's distribution on its job page fails with that message: distribute again when Q-00-1's
  distribution has finished

The form also refuses:

- the round itself, and rounds of another contest ("The rounds to leave out must be other rounds of
  this contest")
- a round that is also a previous round of the new round, which would leave it with no files ("A
  round to leave out can't also be a previous round of this round…")

<a id="a-top-files"></a>
## The top files (the cut)

**Number of top files from the previous rounds** takes only the best files of the earlier rounds:
for example the 50 best-rated files of a regional round go on to the national round. It shows once
you choose previous rounds that are rated or yes/no. The files are ranked best first by the earlier
rounds' votes, after the other filters that use earlier rounds, and the round takes those above a
**cut**.

<a id="a-choose-cut"></a>
### Choosing the cut

The form loads the cut list as soon as you select a previous round, or when you open a form that
already has one selected. Each option shows the number of files and the last score included, such
as **top 88 · score ≥ 8.0**. For a yes/no round it shows the last vote level included, such as
**top 88 · 3 yes, 0 no**.

<img src="images/admin-round-previous.png" alt="Previous rounds with a rated round chosen, and Number of top files from the previous rounds open: No top N, then top 1 · score ≥ 9.0, top 3 · score ≥ 8.8 and more; under it, Cuts available: 69" width="829">

- Files with the same score are never split, so only cuts between two different scores are
  listed: you can't pick a number that falls inside a tie. Under the list, the form says how many
  files can be taken in all.
- All available cuts are listed in order by number of files. The list opens below the field;
  type in the field to find a cut, such as its number of files or its score.
- **No top N** takes all the matching files.
- The list refreshes in place when you change the previous rounds or a filter that affects the
  ranking. If the earlier rounds' votes changed since the cut was chosen, the form tells you.
  If you save during a refresh, the form waits for it to finish.

Nothing is saved until you save the form. The round's [change log](statistics.md#o-round-changes)
records the cut and its selection details.

**The round keeps** (earlier rated rounds): **the files scoring at least the cut's score** (the
default) or **the top N files**. A score can't fall inside a tie: if votes change before the round's
files are chosen, the round still takes every file scoring at least that score, so the number of
files can change. The top N takes exactly N files; if votes change so that N falls inside a tie, the
round's setup stops and asks for a new N.

The score follows the earlier round's [file score rule](scoring.md#a-score-rule). For a round with
[criteria](scoring.md#a-criteria), each juror's mark for a file is the sum of their criteria marks;
the round's rule then averages or totals those sums across jurors. The hint under the choice says
which rule applies. Earlier yes/no rounds always keep the top N.

<a id="a-top-files-binary"></a>
**Top files of a yes/no round by** (earlier yes/no rounds) decides how their files are ranked for
the cut:

- **Approvals, then fewest rejections**, the default: the most "yes" votes first, and among those
  the fewest "no"
- **Approvals minus rejections**: "yes" votes less "no" votes
- **Approvals only**: the "yes" votes alone

A round created before this choice existed shows **Legacy rule** and keeps it. The results' menu of
orders for a yes/no round uses the same orders, see [Results](results.md#o-results).

**Show this cut in the ratings**: opens the earlier round's ratings in a new tab, on the page with
the cut, with a line between the last file taken and the first one left out. It's offered only when
those ratings list the same files in the same order:

- one earlier round
- no other filter that uses earlier rounds (**Leave out conflicts of interest** counts only if that
  round has a file it leaves out)
- all the jurors' votes visible to you there (not while you are a juror of that round and it is
  open)

A round saved earlier with both a number of top files and a minimum score keeps them. Re-applying
its filters asks you to choose one cut; a number that now falls inside a tie is explained ("N = 45
is inside a tie (places 41–48); choose 40 or 48"), and you choose another. On an existing round
whose filters can't be changed, the cut is shown locked.

<a id="a-rejection-filter"></a>
## The rejection filter

The rejection filter uses how many jurors rejected each file in an earlier round, each earlier
round on its own. On the create-round form, it shows when you choose an earlier yes/no round
or a rated round with worst marks enabled. A worst mark counts as a rejection. A saved filter
still counts worst marks already given if the earlier round turns the option off.

In **Rejected files**, choose what to do and how many rejections to require, in one step:

- Choose **No filtering** to ignore rejections (before the menu's counts load, it reads **No filter
  (keep rejected files)**).
- Choose **Exclude files with 2 or more rejections** to leave out files that two or more jurors
  rejected. If a file appeared in several earlier rounds, it is left out only if it reached the
  rejection threshold in each of those rounds.
- Choose **Keep only files with 2 or more rejections** to review the files that two or more jurors
  rejected.

**Selected by at least X jurors** and **Rejected files** offer thresholds reached by the previous
rounds' votes. Each choice shows how many distinct files it would keep with the other filters
applied, before a top N cut. A file that appeared in two previous rounds counts once.

<a id="a-add-files"></a>
## Adding files by name

In **Add extra files**, type or paste file names or Commons addresses, one per line, in **Files to
add**. You can add files this way both when you create a round and later. The tool adds these files
to the round whatever its filters say, with these exceptions:

- the [upload dates](#a-upload-dates) and, when the round [leaves them
  out](conflicts.md#a-leave-out-conflicts), conflicts of interest still apply: the tool leaves such
  files out and reports them
- files already in the round, or disqualified from it, are skipped
- if a line doesn't name a file, nothing is added and the page lists the lines

Tick **Also add these files to the contest's files** beside them to add them to the contest's files
too ([what that does](#a-files-to-contest)).

<img src="images/admin-round-add-files.png" alt="Add extra files open, with two file names in Files to add, and the box Also add these files to the contest's files" width="851">
