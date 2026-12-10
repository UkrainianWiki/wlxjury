<a id="o-results-part"></a>
# A round's results

A round's results show its files with the jurors' votes, one juror's or all jurors' together: as a
gallery, a gallery by rate, a file list or a CSV file. This page covers these views, the large view
for all jurors and the download of a round's files.

<a id="o-results"></a>
## Reading the results

The bar at the top of a round's results has, from left to right:

- the pages menu: its button shows the menu icon and the page you are on, for example
  **Gallery**. Its items are **Contest files**, for admins **Users** and **Rounds**, and
  **Statistics**; for root also **Contests**;
- the filters: the round, the juror menu (its people icon, then a single juror's name, or **All
  jurors**), the votes menu, the [**Comments**](comments.md#o-comments-filter) menu and the region
  menu;
- after a thin line, the order menu and the view menu: **Gallery**, **By rate**, **File list** and
  **CSV** (comma-separated values, a file for a spreadsheet);
- the pager.

The views of **All jurors** take no votes. Your own files in a round, if you have any, are under
your name in the juror menu, with the same bar.

The votes menu is the jurors' own, with the same icons (see [The votes
menu](juror-gallery.md#j-votes-menu)): **All**, **Unrated**, **Selected** and **Rejected**, or in a
rated round **All**, **Unrated** and **Rated**. A choice keeps the region and the other filters. In
a single juror's view each choice has its count, and on **All** the button adds how many of the
juror's files in the list are unrated (**All 900 · 40 unrated**). The view of **All jurors** has no
counts.

In a window narrower than 1800 pixels (2100 in the comments list), the menus get shorter:

- the pages menu shows only its icon;
- the votes menu shows its choice and count without the unrated, and in the comments list only its
  icon;
- the **Comments** menu shows a speech bubble and its count, or the person the comments list is
  filtered by;
- the order menu shows a sort icon;
- the region menu shows only the chosen place, without the word "Region" (or "Country").

In the comments list the names are also cut shorter. Point at an icon to see its name. A long
juror name or region is cut short; point at it to see it whole. The bar and its pager stay on one
line from 1280 pixels.

You can see a juror's votes only for a juror of that round. Choosing another person's page
shows the tool's "not found" page. If you are a juror of the round yourself, then while it is open
you see only your own votes in it: not another juror's, not all the jurors' together, and on its
**Statistics** each juror's progress but not their selections (the conflict-of-interest rule).
Once the round is closed you see its results as usual.

In a single juror's **Gallery** each file shows that juror's vote, read-only: in a yes/no round a
green ✓ or a red ✗ in the tile's lower-left corner, in a rated round the juror's stars (or ✗).

In the **Gallery** of **All jurors**' votes on a yes/no round, each file shows its tally in the
same corner: approvals (✓) and rejections (✗). The files are in the order chosen in the order menu
next to the views (see [The by-rate gallery](#o-by-rate)). The file's comments (💬 3) follow the
vote or the tally.

A single juror's **Gallery** and **By rate** views have an order menu by that juror's votes, which
works as the juror's own (see [Sorting your files](juror-gallery.md#j-sorting)): **In file
order**, **By rating**, **Newest votes first** and **Oldest votes first**. In the vote-time orders
each file shows when the juror voted, in your time zone. The large view of a single juror's vote
shows that time in every order. The views of **All jurors** keep their own order and show no vote
times.

<a id="o-by-rate"></a>
## The by-rate gallery

**By rate** shows the files of the round as a gallery, best first, with each file's rank and
score. In a yes/no round the order depends on the order menu next to the views: **Approvals, then
fewest rejections** or **Approvals minus rejections**.

In the view of **All jurors**, the votes menu shows the files with at least one matching vote. In a
yes/no round, **Selected** shows the files with at least one selection, **Rejected** those with at
least one rejection and **Unrated** those with at least one unrated vote. In a rated round,
**Rated** shows the files with at least one rate (a worst mark included) and **Unrated** those with
at least one unrated vote.

Under each thumbnail, on one line where they fit, come:

- the file's rank;
- in a rated round, its stars and score;
- its chips: a yes/no round's tally (✓ approvals, ✗ rejections) or a single juror's ✓ or ✗ (with
  the vote's time in the vote-time orders);
- its comments (💬 3), as on the gallery's tiles.

A rated round's score follows its [file score](scoring.md#o-score), with the divisor shown. In a
round with criteria, each file shows its stars for each criterion. A file with worst marks shows
how many ("n worst marks").

Clicking a file opens its [large view](#o-large-view).

<img src="images/organizer-results-by-rate.png" alt="The by-rate gallery of all jurors: its menus in the top bar and the first row of files, each with its rank, stars and score" width="1280">

<a id="o-file-list"></a>
## The file list

**File list** shows the files of the round in a table: the rank, the file, its score, and a
column for each juror with their vote. The table also shows the author of each file, for
organizers and admins. In a round with criteria it has the average of each criterion. Use it to
compare the jurors, or to look for a file by name.

<img src="images/organizer-results-file-list.png" alt="The file list of all jurors: rank, author, file, total rating, Mpx and the first six jurors' columns, for three files" width="610">

When there are many files, the pager at the top works as in the [jurors'
gallery](juror-gallery.md#j-pager).

<a id="o-large-view"></a>
## The large view for all jurors

Open a file from the by-rate gallery or the file list to see it large with all jurors' votes, the
file's score and its comments. In a yes/no round its approvals and rejections (**✓ 12 ✗ 3**) are
under the buttons, as on the file's tile in the gallery of all jurors. After them come its comments
(**💬 3**), a link to the comments under the file. In a round with criteria, it shows the stars of
every criterion. The view takes no votes. The keys that move between files work as in the [jurors'
large view](juror-large-view.md#j-keyboard).

**Comments:** while the round is open, the view has a comment box under the file, as the jurors'
large view has: type your comment and press **Submit comment**. Each comment shows its author and
time (in your time zone; some older comments have none), and the round's name if it was written in
another round of the contest. Only admins, organizers and root see that round name; jurors see the
comment without it.

Comments are not private: whoever opens the file's large view in the contest sees them, with your
name: its admins and organizers, and the jurors who have the file.

When the round is stopped, the file's comments are still shown, but no new ones can be added: the
tool refuses a comment on a stopped round's file, even one sent from a page you opened before the
round stopped.

<a id="o-csv"></a>
## The CSV

The **CSV** view downloads the round's results as a file for a spreadsheet, with a row for each
file, in the order of the list you were on. Its columns are:

- **Rank** and **File**;
- **Overall**, the score; in a round with criteria, **Overall (sum of the criteria)**;
- in a round with criteria, a column for each criterion's average;
- a column for each juror, with their vote.

The last row explains the jurors' values:

- in a yes/no round, 1 is selected, -1 rejected, 0 not voted yet, and empty not assigned;
- in a rated round with the worst mark, -1 is the worst mark.

The file is named **WLXJury_Round_** with the round's name. The tool puts a `'` in front of cells
that start with a character a spreadsheet would read as a formula, so they don't run as one.

<a id="o-round-entries"></a>
## The round's files as CSV

A round's **Matching files** has **Download the round's files (CSV)**, for the contest's admins and
organizers. It has a row for each file in the round, also those deleted on Commons and those
disqualified, and no votes. Its columns are:

- **filename** and **file_id**: the file's name and its Commons page id, which stays the same when
  a file is renamed;
- **title**, and **status**: `in`, `deleted` or `dq`;
- **added_how**: `fill` by the round's source and filters, `list` from a pasted list, `new_files`
  by **Distribute new files**, `manual`, `repair`, or `legacy` from before this was recorded;
- **added_by_job** and **added_at_utc**;
- the round's source, **source_version** and **source_mode**, empty if not recorded;
- for a file list, the file's **list_line** and **list_status** there;
- for a disqualified file, **dq_reason** and **dq_at_utc**.

Times are in UTC (Coordinated Universal Time).

You can upload the file as another round's [file list](round-files.md#a-file-list-csv): the tool
reads its filename and file_id columns, and takes only the files with status `in`. The others
(`dq`, `deleted`) are listed in the new round's line report as not taken, with their status in the
exported round; the CSV itself still lists every file of the round. Cells that start with a
character that a spreadsheet would read as a formula, or with `'`, get a `'` in front, which an
upload removes again.
