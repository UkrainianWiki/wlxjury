<a id="o-following"></a>
# Following the voting

A round's **Statistics** page shows how far each juror has got with the voting, what is left to do
and who changed the round. This page says how to reach a round's **Statistics** and what each part
of the page shows.

<a id="o-start"></a>
## Where to start

After you sign in, the tool opens the **Statistics** of a round of your contest: the latest
open round, or the latest round if none is open. A contest with no round yet shows **No round
configured yet**. From there, the row of rounds, the pages menu and the contest menu take you to
the other rounds, pages and contests.

<a id="o-round-row"></a>
### The row of rounds

The row of round names above the round's header switches round. It is on each of a round's tabs
(see [A round's header and menu](rounds.md#o-round-menu)): on **Statistics** it opens each round's
**Statistics**, on **Matching files** each round's files, and so on. An icon before each name shows
its type: a tick and a cross for **Yes/No**, a star for **Rated**, and none for a comments-only
round. The icon is in colour for a started round and in grey for a stopped one, whose name is grey
too. Point at the icon for its type and state. Under the row of rounds are the round's header and
its menu (see [A round's Statistics](#o-statistics)).

With many rounds, the **Status** (**All**, **Active**, **Not active**), **Type** (**All**,
**Yes/No**, **Rated**) and **Order** (**Oldest first**, **Newest first**, **Active first**) menus in
the top bar narrow and order this row. Each item shows in grey how many rounds it would list. When
you make a choice:

- if it keeps the round you are looking at, the page stays on it;
- if it leaves that round out, the first round it lists opens, in the chosen order (the oldest,
  the newest or the first active);
- if no round matches, the page stays on the round and says so, with a link to all rounds.

**Statistics** in the pages menu opens the round you are on, keeping the choices made on the
**Rounds** page. On a page of no round (the **Rounds** page itself, for example) it opens the open
round, or the latest, and only there do these choices pick another round, the same way as above.
The choices stay in the page's address and when you switch round. A round opened from a saved or
shared link, or from **Statistics** on one of its pages, whose choices leave it out still shows in
the row, selected, with a dashed outline: point at it for **Not in the chosen filter**.

The round menu of the galleries shows the same icons and grey names, without these menus. It
groups the rounds by track as the row does, each track's name as a heading.

<a id="o-round-tracks"></a>
### Tracks of rounds

When the contest's rounds are on two tracks or more, each round belongs to a **track**, the line
of rounds it is on: for example Quality, Quantity, **Main** (the main competition), a region or a
special nomination. In a contest without a main competition, **Main** is the track of the first
round when that track is named after the round, such as "Round 1".

The row groups the rounds by track, with a coloured badge naming the track before each group's
rounds; point at a round to see its track. **Group by track** at the end of the **Order** menu
turns the groups off and on; ungrouped, each round has its track's badge after its name. The
**Track** menu next to **Status** and **Type** narrows the row to one track's rounds.

<img src="images/organizer-round-tabs.png" alt="The row of rounds grouped by track: Main, Quality, Quantity and a region, each badge before its rounds" width="1264">

A round alone on a track named after it gets no group label and no item in the menu, as it would
only repeat its name. The groups and the **Track** menu appear only when at least two tracks are
left after these one-round tracks, so a contest whose rounds were each created on their own has
neither. The tool finds each round's track, and only admins can change it; see
[Tracks](tracks.md#a-tracks).

<a id="o-pages-menu"></a>
### The pages menu

The pages menu at the start of the top bar opens the other pages. Its button shows the menu icon
and the page you are on, **Statistics** here. **Contest files** opens the contest's files. On every
page of the contest, once it has a round, **Statistics** opens the **Statistics** of the round
you're looking at, or of the latest open round.

On a page whose bar has no filters, order or pages,
these pages are links in the top bar instead (in a window at least 1280 pixels wide), with the
current page highlighted. A round's tabs (**Statistics** among them), the galleries and the contest
files have filters, so their pages are in the pages menu. On a round's tabs the menu's button is as
wide on each tab, whichever tab's name it shows.

There is no **Rounds** or **Users** menu for you: those are the admins'. The admins create the
rounds, give their files to the jurors, start them and stop them; a round being prepared is
hidden from the jurors until all its files are given.

<a id="o-contest-menu"></a>
### Switching contest

The contest menu at the top of the page switches contest, if you are in more than one.

<a id="o-statistics"></a>
## A round's Statistics

At the top, the round's header names the round and says its state, for example **Active**,
**Inactive** or **Setting up – step 2 of 3: check the files**. Under it, the round's menu opens the
round's other pages (see [A round's header and menu](rounds.md#o-round-menu)); under the menu, "The
votes of each juror and the totals" with its question mark opens this section:

- **File rules**: the rules that decide the round's files; for organizers read only (see [File rules,
  read](rounds.md#o-round-info)), for admins the round's form
- **Matching files**: the round's files, as they go to the jurors
- **Jurors and voting** (admins only): the page of the round's jury, with its jurors, the jurors
  per file, the rating, and the directions, coordinator note and deadline (see [The Jurors and voting
  page](round-jurors.md#a-jurors-and-voting)). The jury changes there: adding a juror, reassigning
  a juror's unrated files and changing the jurors per file
- **Statistics**: this page, marked

Admins also have the round's Start or Stop in the header, once the round is given out to its
jurors.

Under the menu, once the round is distributed, **Jurors per file: N** (or **Jurors per file:
all**), as text (see [Changing the jurors per file](round-jurors.md#a-jurors-per-file)). Before it is
given out, once its jurors are chosen (a **Distribute** queued, or a creation that failed, was
cancelled or didn't finish), the line also says how many jurors it has: **Jurors: N**.

Above the table, the round's own information, when it has any:

- **Created from:** the rounds this round took its files from, and **Rounds created from it:** the
  rounds that took files from it, each a link to its **Statistics**, keeping the choices made on the
  **Rounds** page;
- **Deadline:** and its date, for information only (voting stays open after it);
- **Directions for jurors**, the text the round's jurors see in their gallery, and the
  **Coordinator note (not shown to jurors)**, which only the contest's admins and organizers, and
  root, see. Click the section's heading to close it. Admins set all three on the round's jurors
  form during its setup, then on **Jurors and voting**, see [Directions, coordinator note and
  deadline](round-create.md#a-round-details).

<img src="images/organizer-round-details.png" alt="Above the table: the deadline, the directions for jurors under their heading, and the coordinator note, not shown to jurors" width="1280">

**Statistics** shows a row for each juror of the round, with these columns:

- **N**, **Juror name** and **Email**;
- **Voting**: the juror's voting state;
- **Files**: the number of files the juror has;
- the juror's votes: **Selected**, **Unrated** and **Rejected** in a yes/no round, **Rated** and
  **Unrated** in a rated round.

The icons next to the counts open the juror's gallery or file list, or only their selected,
unrated or rejected files.

<img src="images/organizer-round-statistics.png" alt="A round's Statistics: the Status, Type and Order menus in the top bar, the row of rounds with their type icons, the round's header and its menu of three tabs with Statistics marked, Jurors per file, and the first three jurors' rows with their counts and icons" width="1280">

The **Voting** column shows **Active**, or **Paused** when the admins have paused the juror's
voting in this round: the round is then hidden from that juror, and their votes are kept.

Admins see pause and resume buttons in this column instead (see [Pausing a
juror](round-jurors.md#a-pause-juror)), except while a job holds the round: then the column is
**Voting** for them too, and a line above the table says why. **Statistics** is a page to read:
admins [add a juror](round-jurors.md#a-add-juror), [reassign a juror's unrated
files](round-jurors.md#a-reassign-juror) and change the jurors per file on **Jurors and voting**.

While the tool updates the round's files (a juror being added, a juror's files reassigned, a
change of the jurors per file or of the round's files, conflicts of interest being disqualified or
files requalified), the round is paused for its jurors: a few
seconds when a juror is added, a few minutes on a large round when its files change. You still see
its files.

The last row, **Total**, sums up all the jurors, with links to the results of all jurors, see
[Results](results.md). In a yes/no round a file with votes of two kinds is counted in each, so the
columns of the totals can add up to more than the files.

A round not yet distributed to its jurors (being set up, or waiting in
[review](round-review.md#a-review)) has no votes. Instead of the table, a line says so, for example
**Not distributed to its jurors yet, so it has no votes.** Its files are on **Matching files**, in
the round's menu. Its galleries and file lists aren't linked until then; an old link to one of them
opens **Matching files**.

**Matching files** shows the round's files as they will go to the jurors, by status (in the round,
deleted on Commons, disqualified). It is read only to organizers; an admin distributes the files.

Under the table:

- in a round where each file goes to a set number of jurors, while the round is running, **N files
  are waiting for a juror** shows when some files have fewer jurors than that number. This happens
  after an admin reassigned a juror's files and no other ticked juror could take some of them. An
  admin gives them out with **Also give out the N files waiting for a juror**, in the **New and extra
  files** section of the round's **File rules**,
  and a new juror gets them first. Files that only their author could take are counted on a line of
  their own (no juror is given their own file);
- <a id="o-round-rating"></a>for organizers, the round's rating: its **Rating type** and, for a rated round, its
  **Worst mark** and **Criteria**. Admins read and change the rating on [Jurors and
  voting](round-jurors.md#a-rating-type), and see the line here wherever that page does not give it
  to them: while its tab is not yet a link (the round's files being found, none found, a re-apply
  that didn't finish), and while the round is being created (a **Distribute** queued, a creation
  that failed, was cancelled or didn't finish);
- for a rated round, the round's **File score** rule, see [The score](scoring.md#o-score);
- **Comments on the round's files N**, the [comments report](comments.md#o-comments-report): N is the
  number of comments written in this round on its files. When the round's files also have
  comments from other rounds of the contest, **all rounds M** follows with all of them, and
  opens the report with **All rounds of the contest**;
- the link **Matching files: disqualified files and conflicts of interest**, to the Disqualified tab
  of the round's **Matching files** (see [The Disqualified tab of Matching
  files](conflicts.md#o-conflicts-page)), with the number of the round's disqualified files and of
  its files that are conflicts of interest now, for example "2 disqualified · 3 conflicts". With
  neither, it says **Matching files: no disqualified files and no conflicts of interest**, and, when
  the round has a history of disqualified and requalified files, "· history N" after it (500+ when
  the round has more than the 500 latest events the tab lists). The history's count shows only
  then: while the round has a disqualified file or a conflict of interest, the link shows those
  numbers and not the history's;
- the link **Authors of this round**, see [The authors list](monuments-authors.md#o-authors-list),
  with the number of authors the list shows and of the files without a stored author, for example
  "148 · 12 files without an author". "None stored" can mean that the files were imported without
  their authors. While some files have no author, the link still opens the list, for example
  "none stored · 12 files without an author";
- **Deleted on Commons**, when some of the round's files were deleted on Commons: the number
  links to these files.

A link whose number is 0 is plain text. The numbers of the conflicts and authors links appear
a moment after the page loads; until then, the links work without them.

<img src="images/organizer-stat-under-table.png" alt="Under the statistics table: the Total row, Comments on the round's files 4, Matching files: disqualified files and conflicts of interest 1 conflict, and Authors of this round 267" width="1280">

<a id="o-round-changes"></a>
## Changes to a round

At the bottom of a round's **Statistics**, two lists say who changed the round and when, newest
first, each with the time in UTC (Coordinated Universal Time). A list shows only when it has
entries, and each shows the latest 20.

**Changes to this round's settings:** every save of the round's settings, with who saved it, and
what happened to the round's distributions and jury. The jury's changes and a distribution's end
are entries of this list too, so a round with many of them shows fewer saves of its settings
among its latest 20; the page does not show older entries (root sees a contest's latest 50 round
entries in its change log):

- **Round 3 created by** a name: the settings the round was created with, those not left at their
  defaults (the rating type always);
- **Round 3 changed by** a name: a save of **File rules**, a start or stop on the rounds list
  (also one pressed while the tool was updating the round's files, applied once that was done),
  a **Save** of the directions, coordinator note and deadline or of the **Rating** section on its
  [Jurors and voting](round-jurors.md#a-jurors-and-voting) page, or a setup cancelled with
  **Cancel** and started again with **Find the matching files again** (the entry shows the
  state). Older entries of the round's jurors form read this way too;
- **Round 3: distribution to its jurors started by** a name: **Distribute** on the round's jurors
  form, also when no setting changed. The entry is added when Distribute is pressed; how the
  distribution ended is a later entry (below). The entry shows **Jurors**,
  how many jurors get the files, and **Jurors per file**, "All jurors" when every juror gets every
  file. The first time a round is given out, it also states its rating as chosen, changed or kept:
  the rating type and, for a rating, the file score and the criteria or the worst mark, for
  example "Rating type: 1-20 rating". It is not shown as a change from the Yes/No a new round
  starts with. The entry also lists the other settings that form changed, such as the texts for
  the jurors. Pressed again after a distribution that failed or was cancelled, a changed setting
  shows "old → new";
- **Round 3: distribution of new files to its jurors started by** a name: **Distribute new files**
  (or **Also give out the files waiting for a juror** alone, or **Find the matching files again** on
  a setup that was to be given out), with what was asked: **New files matching the round**, **Files
  of a list** and their number, **Also give out the files waiting for a juror**. Finding the files
  of a round held for review gives nothing to the jurors and adds no entry;
- **Round 3: distribution to its jurors finished**, **failed** or **cancelled by** a name: the end of
  a distribution whose start is listed, once its job ends. A finished one shows **Files given out**
  and **Jurors** (and **Waiting files given out**); a failed one shows the **Reference** its job page
  shows, to send to the tool's administrators. These entries name nobody: the start says who. A
  **Retry** on the job page continues the same distribution: no new start, and its end is listed
  again when it ends; after a Retry that counted the files again (its count check had failed), the
  finished entry leaves the number of files out. A cancel that also cancels a round's setup shows
  only the setup's own entry;
- **Round 3: juror added by** a name, followed by the juror: [Add juror](round-jurors.md#a-jury-changes) on a round
  given out, with **Files taken from** and the jurors chosen to give files, when there are; on a
  round held for review the juror is added at once. **Round 3: juror resumed with a fair share of
  files by** a name: **Resume and give a fair share…** for a paused juror. The entry is added when
  the add starts; **Round 3: adding a juror finished** (with **Files given out**), **failed** (with
  its **Reference**) or **cancelled by** a name follows when its job ends. An add refused when it
  starts (the jury changed, the juror is already active) adds no entry, unlike a distribution that
  started and then failed;
- **Round 3: juror's files reassigned by** a name, followed by the juror: **Reassign files…**, with
  **Files to** and the jurors who get them, or "all the other jurors" when every juror gets every
  file; **Round 3: reassigning a juror's files finished** (with **Files moved** and **Files left
  waiting for a juror**, or **Files removed**), **failed** or **cancelled by** a name follows when its
  job ends; a refused reassign adds no entry. After a Retry that counted again, the finished entries
  of an add or a reassign leave their numbers out;
- **Round 3: juror paused by** a name and **Round 3: juror resumed by** a name, followed by the
  juror: **Pause** and **Resume** in the round's jurors table;
- **Round 3: disqualifying conflicts of interest, started by** a name, with **Files asked**: the
  [Disqualify](conflicts.md#a-disqualify) button on the Disqualified tab, or **Leave out conflicts of
  interest** saved ticked on the round's **File rules**; **Round 3: requalifying files, started by** a name, with
  **Files asked** and its **Reason**: the Requalify button. The entry is added when the job starts;
  **… finished**, **… failed** (with its **Reference** when a step crashed or its check failed; a refusal
  has none) or **… cancelled by** a name follows when it
  ends, with **Files changed**, **Files already as asked** and **Files skipped** (no longer a conflict
  of interest, or no longer in the round), and, only for a job started before this version with new files asked for
  with it on **File rules**, **New files asked for with it**: distributed next, or not distributed (and why). A Retry
  adds no new start;
- **Round 3: filters re-applied by** a name: **Re-apply filters** on a round held for
  [review](round-review.md#a-review);
- **Round 3: source and filters changed by** a name: a change applied from [Which
  files](round-files-running.md#a-edit-source) of a running round's **File rules**, with the reason given for it, as
  "Reason: …"; **Round 3: change of files abandoned by** a name: root's **Abandon** of such a
  change, with root's reason; **Round 3: a change of files by** a name **was not applied**: the
  round had changed since its preview;
- **Round 3: jurors per file changed by** a name: a change of the jurors per file of a running or
  stopped round; **Round 3: change of jurors per file abandoned by** a name: root's **Abandon** of
  such a change, with root's reason;
- **Round 3: track label changed by** a name, see [Tracks](tracks.md#a-tracks);
- **Round 3: files added to the contest's files by a search for its files started by** a name: a
  search for the round's files that added files from outside the contest to the contest's files,
  with **Files added to the contest's files** and their number. When the contest switched to a
  file list of its own for them, the entry also has **The contest's file list**: "The contest now
  uses its own file list (N files copied from Category:…)", or "The contest now has its own file
  list" when it had no category to copy from (see [Also add these files to the contest's
  files](round-files.md#a-files-to-contest)).

Each entry lists the settings that changed, as "setting: old → new", for example "File score:
Average over the jurors who rated it → Total of the rates". A save that changes nothing adds no
entry; **Distribute** always adds one. The settings followed are:

- the name and the rating: the rating type, half stars, the criteria, the file score and the worst
  mark;
- the source and the filters: the previous rounds and their filters (selected by at least,
  rejected by at least and its mode, the top files, the order of a yes/no round's top files and the
  minimum score), the categories and their combination, the regions, the monument ids, the minimum
  size and resolution, the media type, the special nomination, the rounds to leave out, and leaving
  out conflicts of interest;
- the jurors and the state: the jurors per file, whether the round is open to jurors (and, for a
  start or stop pressed while the tool was updating the round's files, whether it is open once
  that is done), its state and the track label;
- the texts and the dates: the directions for jurors, the coordinator note, the deadline, and the
  **Upload dates** (the rule, its days and the timezone);
- the contest's files: **Also add these files to the contest's files**. When **Add extra files**
  adds its files to the contest's files too, the entry lists **Extra files also added to the
  contest's files**. Older entries may list **File list also added to the contest's files**
  instead of the round's setting.

The top files say how the cut was chosen, for example "(chosen from the candidate cuts: scores
drop 8.2 → 7.1)" or "(chosen from the list)", see [The top files](round-files.md#a-top-files).

A long value is shortened, ending in "…": point at it to read it whole. Lists of files are never
shown.

**Changed by a juror of this round:** the round stopped, started again, or closed by creating the
next round, by an account that is also one of this round's jurors (for example an admin who judges
it too), with that account's name. These are listed apart, so that a juror's own change to the
round they judge stands out.

Who sees the lists: the contest's organizers and admins, and root, as for the rest of the
statistics page. An admin or root who is also a juror of an open round sees them too: they
administer the round (the entries say what changed, not how anyone voted). An organizer who is a
juror of an open round doesn't see them while it is open. A juror never sees them. Root also sees the contest's round
changes in the change log of the contest's **Series and status** page.

