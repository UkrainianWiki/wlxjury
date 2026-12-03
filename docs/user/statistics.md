<a id="o-following"></a>
# Following the voting

<a id="o-start"></a>
## Where to start

After you sign in, the tool opens the **Statistics** of a round of your contest: the latest
open round, or the latest round if none is open. A contest with no round yet shows **No round
configured yet**.

- The row of round names above the statistics table switches round. An icon before each name shows
  its type: a tick and a cross for **Yes/No**, a star for **Rated** (none for a comments-only
  round), in colour for a started round and in grey for a stopped one, whose name is grey too;
  point at the icon for its type and state. With many rounds, the **Status** (**All**, **Active**, **Not active**), **Type**
  (**All**, **Yes/No**, **Rated**) and **Order** (**Oldest first**, **Newest first**, **Active
  first**) menus in the top bar narrow and order this row; each item shows in grey how many rounds
  it would list. A choice that leaves out the round you are looking at opens the first round it
  lists, in the chosen order (the oldest, the newest or the first active), so a choice that lists
  only one round opens it; a choice that keeps the round stays on it. If no round matches, the
  page stays on the round and says so, with a link to all rounds. **Statistics** in the pages menu,
  with choices made on the **Rounds** page, opens the round it would open otherwise if the
  choices keep it, else the first round they list, else the round itself, which says none match.
  A round opened from a saved or shared link whose choices leave it out still shows in the row,
  selected, with a dashed outline: point at it for **Not in the chosen filter**. The choices stay
  in the page's address and when you switch round. The round menu of the galleries shows the same icons and grey names, without these menus, and groups the rounds by track as the row does, each track's name as a heading.
- When the contest's rounds are on two tracks or more, each round belongs to a **track**, the line
  of rounds it is on: for example Quality, Quantity, **Main** (the main competition; in a contest
  without one, the track of the first round when it is named after that round, such as "Round 1"),
  a region or a special nomination. The row groups the rounds by track, with a coloured badge
  naming the track before each group's rounds (point at a round to see its track); **Group by
  track** at the end of the **Order** menu turns that off and on, and ungrouped, each round has its
  track's badge after its name. The **Track** menu next to **Status** and **Type** narrows
  the row to one track's rounds. A round alone on a track named after it gets no group label and no
  item in the menu, as it would only repeat its name; the groups and the menu show only when two
  tracks or more remain besides those, so a contest whose rounds were each created on their own has
  neither. The tool finds each round's track and only admins can change it; see
  [Tracks](tracks.md#a-tracks).
- The pages menu at the start of the top bar (its button the menu icon and the page you are on,
  **Statistics** here) opens the other pages: **Contest files** opens the contest's files, and
  **Statistics**, on every page of the contest, the statistics of the round you are looking at,
  or else of the latest open round (once the contest has a round).
- On a page whose bar has no filters, order or pages (a round's Disqualified files page) these pages
  are links in the top bar instead, the page you are on highlighted, from a window 1280 pixels
  wide. The statistics, the galleries and the contest files have filters, so their pages are in
  the pages menu.
- The contest menu at the top of the page switches contest, if you are in more than one.

There is no **Rounds** or **Users** menu for you: those are the admins'. The admins create the
rounds, give their files to the jurors, start them and stop them; a round being prepared is
hidden from the jurors until all its files are given. Admins also have **Edit round N** under the
row of rounds, which opens the round's form.

<a id="o-statistics"></a>
## Statistics

**Round info**, at the top, opens the round's [info page](rounds.md#o-round-info): all its
settings, read only. Admins also have **Edit round N** there, the round form. On the same row:

- for admins, on a running or stopped round, **Add juror…** (see [Adding a juror to a
  round](round-jurors.md#a-add-juror));
- once the round is distributed, **Jurors per file: N** (or **Jurors per file: all**), with
  **Change…** while the number can change: it opens the page that shows what a change does, where
  admins confirm it (see [Changing the jurors per file](round-jurors.md#a-jurors-per-file)). An
  admin who is a juror of the round sees, instead, that another admin or root changes it.

Above the table, the round's own information, when it has any:

- **Created from:** the rounds this round took its files from, and **Rounds created from it:** the
  rounds that took files from it, each a link to its statistics;
- **Deadline:** and its date, for information only (voting stays open after it);
- **Directions for jurors**, the text the round's jurors see in their gallery, and the
  **Coordinator note (not shown to jurors)**, which only the contest's admins and organizers, and
  root, see. The section can be closed with its heading. Admins set all three on the round form, see
  [Directions, coordinator note and deadline](round-create.md#a-round-details).

**Statistics** shows a row for each juror of the round: **N**, **Juror name**, **Email**, the
juror's **Voting** state, the number of **Files** the juror has, and the juror's votes: for a
yes/no round **Selected**, **Unrated** and **Rejected**, for a rated round **Rated** and
**Unrated**. The icons next to the counts open the juror's gallery or file list, or only their
selected, unrated or rejected files.

The **Voting** column shows **Active**, or **Paused** when the admins have paused the juror's
voting in this round: the round is then hidden from that juror, and their votes are kept. Admins
see pause and resume buttons in this column instead, see [Pausing a
juror](round-jurors.md#a-pause-juror), can [add a juror](round-jurors.md#a-add-juror) to a
running or a stopped round, and can [reassign a juror's unrated files](round-jurors.md#a-reassign-juror) to the
other jurors. While a job changes the round's files (a juror being added, a juror's files
reassigned, a change of the jurors per file or of the round's files) the round is paused for its
jurors, usually for a few seconds; you still see its files.

The last row, **Total**, sums up all the jurors, with links to the results of all jurors, see
[Results](results.md). In a yes/no round a file with votes of two kinds is counted in each, so the
columns of the totals can add up to more than the files.

A round not yet distributed to its jurors (being set up, or waiting in review) has no votes: instead of the
table, a line says so, for example **Not distributed to its jurors yet, so it has no votes.**,
with the link **Round files** to its [review page](round-review.md#a-review) (unless its setup step below
links that page already). Its galleries and file lists aren't linked until then; an old link to one of
them opens **Round files**.

Under the table:

- in a round where each file goes to a set number of jurors, **N files are waiting for a juror**
  when some files have fewer jurors than that (after an admin reassigned a juror's files and no
  other ticked juror could take some of them), shown while the round is running; an admin gives
  them out with the round form's **Also give out the N files waiting for a juror**, and adding a
  juror gives them to the new juror first; files that only their author could take are counted on a
  line of their own (no juror is given their own file);
- for a rated round, the round's **File score** rule, see [The score](scoring.md#o-score);
- **Comments on the round's files N**, the [comments report](comments.md#o-comments-report): N is the
  number of comments written in this round on its files. When the round's files also have
  comments from other rounds of the contest, **all rounds M** follows with all of them, and
  opens the report with **All rounds of the contest**;
- for a round still being set up, its step, for example **Setting up – step 2 of 3: check the files**,
  with a link to that step: **Check the files** (its [review page](round-review.md#a-review)), or for
  admins **Distribute to jurors** once its files are found (**Edit round N** after a re-apply
  of its filters failed or was cancelled); while a reviewed round's files are being given out to its
  jurors, the link **Round files** (on the line that says it has no votes yet). The review page shows the round's files as they will go to the jurors, by
  status (in the round, deleted on Commons, disqualified), read only to organizers; an admin
  distributes them;
- the link **Disqualified files and conflicts of interest**, see [The Disqualified files
  page](conflicts.md#o-conflicts-page), with the number of the round's disqualified files and of
  its files that are conflicts of interest now, for example "2 disqualified · 3 conflicts". With
  neither it says "none", and while the round has a history of disqualified and requalified files, "none · history N"
  (500+ when it has more than the 500 latest events the page lists);
- the link **Authors of this round**, see [The authors list](monuments-authors.md#o-authors-list), with the number of
  authors the list shows and of the files without a stored author, for example "148 · 12 files
  without an author". "None stored" can mean that the files were imported without their
  authors; the link then still opens the list while some files have no author, for example
  "none stored · 12 files without an author";
- **Deleted on Commons**, when some of the round's files were deleted on Commons: the number
  links to these files.

A link whose number is 0 is plain text. The numbers of the conflicts and authors links appear
a moment after the page; until then, the links work without them.

<img src="images/organizer-round-statistics.png" alt="The statistics page: the Status, Type and Order menus in the top bar, the row of rounds with their type icons, and a row for each juror, with the Voting column" width="1280">

<a id="o-round-changes"></a>
## Changes to a round

At the bottom of a round's statistics, two lists say who changed the round and when, newest
first, each with the time in UTC. A list shows only when it has entries, and each shows the latest
20.

**Changes to this round's settings:** every save of the round's settings, with who saved it:

- **Round 3 created by** a name: the settings the round was created with, those not left at their
  defaults (the rating type always);
- **Round 3 changed by** a name: a save of the round form, a start or stop on the rounds list
  (also one pressed while a job holds the round, applied when the job ends), the jurors per file
  and the rating settings on the round's jurors form, or a setup's **Cancel** and its start again
  with **Find the matching files again** (its state);
- **Round 3: filters re-applied by** a name: **Re-apply filters** on a round held for
  [review](round-review.md#a-review);
- **Round 3: source and filters changed by** a name: a change applied with [Edit source and
  filters](round-files-running.md#a-edit-source) on a running round, with the reason given for it, as
  "Reason: …"; **Round 3: change of files abandoned by** a name: root's **Abandon** of such a
  change, with root's reason; **Round 3: a change of files by** a name **was not applied**: the
  round had changed since its preview;
- **Round 3: jurors per file changed by** a name: a change of the jurors per file of a running or
  stopped round; **Round 3: change of jurors per file abandoned by** a name: root's **Abandon** of
  such a change, with root's reason;
- **Round 3: track label changed by** a name, see [Tracks](tracks.md#a-tracks);
- **Round 3: files added to the contest's files by a search for its files started by** a name: a
  search for the round's files that added files from outside the contest to the contest's files,
  with **Files added to the contest's files** and their number, and, when the contest switched to a
  file list of its own for them, **The contest's file list**: "The contest now uses its own file
  list (N files copied from Category:…)", or "The contest now has its own file list" when it had
  no category to copy from (see [Also add these files to the contest's
  files](round-files.md#a-files-to-contest)).

Each entry lists the settings that changed, as "setting: old → new", for example "File score:
Average over the jurors who rated it → Total of the rates". The settings followed are the name, the
rating type, half stars, the criteria, the file score, the worst mark, the previous rounds and
their filters (selected by at least, rejected by at least and its mode, the top files, the order of
a yes/no round's top files and the minimum score), the categories and their combination, the
regions, the monument ids, the minimum size and resolution, the media type, the special
nomination, the rounds to leave out, leaving out conflicts of interest, the jurors per file,
whether the round is open to jurors (and, for a start or stop pressed during a job, whether it is
open when the job ends), its state, the track label, the directions for jurors, the coordinator
note, the deadline, the **Upload dates** (the rule, its days and the timezone), and **Also add these
files to the contest's files**. When **Add extra files** adds its files to the contest's files too,
the entry lists **Extra files also added to the contest's files**. Older entries may list **File
list also added to the contest's files** instead of the round's setting. A save that changes
nothing adds no entry. The top files say how the cut was chosen, for example "(chosen from the candidate
cuts: scores drop 8.2 → 7.1)" or "(chosen from the list)", see [The top
files](round-files.md#a-top-files). A long value is shortened, ending in "…": point at it to read it
whole. Lists of files are never shown.

**Changed by a juror of this round:** the round stopped, started again, or closed by creating the
next round, by an account that is also one of this round's jurors (for example an admin who judges
it too), with that account's name. These are listed apart, so that a juror's own change to the
round they judge is easy to see.

Who sees the lists: the contest's organizers and admins, and root, as for the rest of the
statistics page; not someone who is a juror of the round while it is open, who sees only their own
votes there. A juror never sees them. Root also sees the contest's round changes in the change log
of the contest's **Series and status** page.

