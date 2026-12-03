# A round's jurors

Choosing a new round's jurors, and later pausing a juror, adding one, moving a juror's unrated
files to the others, or changing how many jurors each file gets.

<a id="a-round-jurors"></a>
## Choosing the jurors

A round's **jurors form** is where its jurors are chosen and its files given out: step 3 of the
round's setup ("Round 4 – step 3 of 3: jurors"). It opens from **Distribute to jurors** on the
review page, the round's statistics or the rounds list, and from the step bar. While the round's files are being found it shows the progress, and the
form when that is done.

The form shows the number of files that passed the round's filters and, for a contest with
places, the number in each country (region). Then:

- **Jurors**: the people who vote in this round. They show the round's jurors, or, for a round
  without jurors yet, all the contest's jurors; change them as you need. If the contest has no
  jurors yet, the form links the contest's users: add them first.
- <a id="a-file-distribution"></a>**Jurors per file**: **All jurors**, or **N juror(s)**, for contests
  with so many files that each juror takes a part. The files are shared out so that each file goes
  to the number of jurors you chose. Once the files are given out, the round form shows the number,
  with **Change…** while it can change (see [Changing the jurors per file](#a-jurors-per-file)).
- <a id="a-rating-type"></a>**Vote type**: **Comments only**, **Yes/No** or **Rating**; for **Rating**, **Highest rate**
  is the top of its scale, a number from 3 to 20: rates go from 1 to it (5 makes a 1-5 rating). It starts at 5, or at the
  highest rate of a rated previous round if that is more. The two together are the round's rating
  type; see [Kinds of rounds](rounds.md#a-round-kinds).
- **File score**: how a rated round scores a file in its results; see [The file
  score](scoring.md#a-score-rule).
- **Criteria** (a rated round only): the criteria jurors rate one by one, from the **Criteria
  catalogue**; see [Criteria](scoring.md#a-criteria). Turned off for new rounds for now: the form
  has no criteria, and a round that has some lists them read only ([Criteria are turned
  off](scoring.md#a-criteria-off)).
- **Worst mark** (a rated round without criteria only): lets jurors give a file the worst mark; see
  [The worst mark](scoring.md#a-worst-mark).
- <a id="a-jurors-form-details"></a>**Directions for jurors**, **Coordinator note** and **Deadline**, all
  optional: what the jurors read beside their files, a note for admins and organizers only, and a date for
  information; see [Directions, coordinator note and deadline](round-create.md#a-round-details). They
  are set here while the round is being set up, and saved when you press **Distribute to jurors**;
  once the round is distributed, they change on its form.
- **Distribute to jurors** gives each juror their share and opens the round to them when it has
  finished. You go to the review page, which shows the progress, and then to the round's
  [statistics](statistics.md#o-statistics), which say how many files went to how many jurors.

The rating settings start as the round was created: if the contest's latest round has criteria, with
those criteria and its rating type, otherwise as **Yes/No** (while criteria are [turned
off](scoring.md#a-criteria-off), a new round starts without them, and a round that has criteria keeps
**Rating** as its vote type: only the highest rate can change). **Criteria** and **Worst mark** show
only for a rated round: choosing **Yes/No** or **Comments only** hides them, and the round gets
neither. The rating type and the criteria can change here until the round is distributed, unless a
later round already takes its files; then the vote type and the highest rate are shown locked, the
reason under the vote type, and the criteria and worst mark are not shown. The file score can change at any time, here and on
the round form, except while a change of the files, or of the jurors per file, of a round that
takes this round's files is half applied (see [Changing the files of a running round](round-files-running.md#a-edit-source)).

Nothing is distributed, and nothing of the form saved, before you press the button. The tool refuses, and says why on the form,
when no juror is chosen, when a file would go to more jurors than are chosen, when the round's
jurors or its rating settings changed since you opened the form (open it again and check them),
when the last re-apply of its filters didn't finish, when a worst mark is chosen with criteria, or,
without **Distribute anyway**, when the previous rounds' votes changed. A refusal keeps the
directions, the coordinator note and the deadline you typed in the form; one of them too long (over
2,000 characters) or a deadline out of range is said at the field. Once a distribution has
started (the round has votes), its jurors, rating type and criteria can't change any more, and this
form no longer shows the criteria and worst mark; the file score can still change here, and, once the
round is distributed, on the round form with the worst mark.

<a id="a-pause-juror"></a>
## Pausing a juror

In the **Pause/Resume** column of the [statistics page](statistics.md#o-statistics), the
button next to a juror's name pauses their voting in that round (**Pause the juror's voting**),
and the same button resumes it (**Resume the juror's voting**). The round disappears from that
juror's view while they are paused; their votes are kept, and the juror's files stay assigned to
them. Organizers don't have the buttons: their column, **Voting**, shows each juror as
**Active** or **Paused**.

While a background job holds the round (its distribution, a juror being added, or a juror's
files being reassigned), these buttons are refused with a message: try again when the job has finished.

<a id="a-add-juror"></a>
## Adding a juror to a round

At the top of the [statistics page](statistics.md#o-statistics), beside **Round info** (and above
the jurors' table of the round form's jurors panel), **Add juror…** opens a page listing the round's jurors (paused ones
marked **paused**). Its list of people to add has only the contest's jurors who aren't in the
round. Choose one and **Preview the change**: the page says how many files they get, or why they
can't be added now. **Add** queues the work and goes back, with a message, to the page you opened
**Add juror…** from (the statistics, the round form, or the round's info page, whose **Jurors** group
has it too); the rounds list's job column shows the work, and the number of files given when it is
done. The page's **Back to …** link goes there too. The person must first be a juror of the contest (**Users**).

The round's own jurors aren't in that list. A paused juror is brought back from their row in the
table (**Resume and give a fair share…**, below). An active juror can't be added again: to give them
more files, pause them (**Pause the juror's voting**), then use **Resume and give a fair share…**.

- A running or a stopped round takes a juror: its distribution done, and not held by another
  round's distribution or another job. **Add juror…** and **Resume and give a fair share…** are
  shown only then. A round still being set up has neither: its jurors are chosen while it is set
  up. A retired contest's rounds take no juror.
- In a round where every file goes to every juror, the new juror gets every file of the round
  they don't have yet, unrated, except files deleted on Commons.
- In a round where each file goes to a set number of jurors, the new juror takes unrated files
  from the jurors ticked on the page, so that they all end with about as many unrated files; the
  page shows how many from each ("Y gets about 1,520: from A 410, B 390 …"). The round's active
  jurors are ticked; paused ones are listed unticked and marked: a ticked paused juror gives
  their unrated files and stays paused. Each juror gives the files assigned to them last first.
  Choose the jurors and **Preview the change** again to see the new figures: until then the
  confirm button is greyed out, with a note to show the figures first.
- In such a round, files **waiting for a juror** (with fewer jurors than the round gives each file,
  for example after a juror's files were reassigned) go to the new juror first, automatically:
  each counts toward the new juror's fair share, and the rest of the share comes from the ticked
  jurors as above. The page shows the split ("Y gets about 81 files: 12 waiting + 69 from
  others"). If more files are waiting than the share, the share is filled from them only and the
  others keep waiting (the page says how many); a file the new juror already has, or has set
  aside, isn't given to them. If no ticked juror has more unrated files than the new juror (their
  share of the others' files is nothing), the new juror still gets every waiting file they may
  take, and nothing from the others ("Y gets the 12 files waiting for a juror that they may
  take").
- Votes already given never move: only unrated files do. In a round with criteria, a file with
  any criterion rated has a vote and stays with its juror.
- **No juror is given their own file**: a file whose author is the new juror's wiki account isn't
  given to them, whether it is waiting, another juror's, or (with every file to every juror) one
  they don't have yet. The page's figures already leave such files out.
- A paused juror's row in the table has **Resume and give a fair share…**: the same page with
  that juror as its subject instead of the list. **Resume …** resumes them with a share
  of the others' unrated files (their own unrated files counted). They can then change their
  earlier votes in the round, as after a plain **Resume the juror's voting**.
- A running round pauses while the files are given (usually a few seconds): its jurors see a page saying
  so ("Reload the page in a minute or two") and their votes are refused meanwhile; then the round is open again.
- A stopped round stays stopped: its jurors can't vote in it, as before. When it is started again,
  every juror has their share, the new juror too.
- If the job fails, the round is open or stopped as last set (a Start or Stop pressed meanwhile
  is kept), and **Retry** resumes it. **Cancel** leaves the round the same way. A juror the job
  added stays in the round with the files given so far; only if it gave them nothing yet are they
  paused again (if they weren't active before).
- A juror who is already active in the round can't be added again. To give them the rest of a
  cancelled add, or more files, pause them, then use **Resume and give a fair share…**: they get
  only what they are short of.
- Rounds from before the rounds' jurors were stored (old rounds) can't take a juror.

<a id="a-reassign-juror"></a>
## Reassigning a juror's unrated files

When a juror can't go on, their unrated files can go to the round's other jurors. In the
**Pause/Resume** column of the [statistics page](statistics.md#o-statistics), the button with
two arrows next to a juror's name (**Reassign files…**) opens a page with the juror's files: how
many they have, how many are rated (a ✗ and, in a round with criteria, a file with any criterion
rated count as rated here), how many unrated, and how many set aside (files deleted on Commons or
disqualified). The button is there only while the round is running, for a juror with unrated
files to move, and only if enough other jurors of the round could take them, each with an active
jury membership of the contest: in a round where each file goes to N jurors, at least N others
(paused ones count: they are resumed); in a round where every file goes to every juror, at
least one other active juror. Otherwise add a juror first (**Add juror…**), or resume a paused
one. Opened directly, the page says why there is nothing to do.

- Only unrated files move. The juror's votes stay as they are, in every view and in the results.
  Afterwards the juror is paused in the round.
- In a round where each file goes to a set number of jurors, the page lists the round's other
  jurors: the active ones ticked, the paused ones unticked and marked **paused**. Ticking a
  paused juror resumes them, and they can then change their earlier votes in the round, as
  after a plain **Resume the juror's voting**. **Preview the change** shows, for the jurors ticked, how many files each
  gets ("340 unrated files → 4 jurors: A +85, B +85, C +85, D +85"): they end with about as many
  unrated files each. A file goes only to a juror who doesn't have it yet and isn't its author (**no
  juror is given their own file**). Until you show the
  figures for the jurors ticked, the confirm button is greyed out, with a note to show them first.
  A juror whose jury membership of the contest isn't active is listed unticked and marked **no
  active membership**: they can't receive files.
- <a id="a-waiting-files"></a>Files that every ticked juror already has, or that only their author among the ticked jurors
  lacks, can't move: the page says how many. They stay in the round **waiting for a juror**,
  counted under the statistics table while the round is running. A file that every active juror of
  the round but its author already has, and its author can't take, is counted there apart, as such,
  not as waiting: a juror added to the round, or a paused one resumed with a fair share, can
  take it. Adding a juror (see above) gives waiting files to the new juror first. Or tick
  **Also give out the N files waiting for a juror** on the round form (it is off by default; N
  leaves out the files only their author could take) to give each its missing jurors from the
  round's active jurors who don't have it, the least loaded first, never the file's author. Ticked alone,
  it gives out only those files; with **Distribute new files** or a pasted **Add extra files** list it
  does that too. If the round's last distribution had failed, saving resumes it instead and says
  so: tick the box again once it has finished.
- The juror's unrated files set aside go to ticked jurors too, so that a file restored on Commons
  or requalified comes back to an active juror, not to the paused one.
- In a round where every file goes to every juror, nothing is given: the other jurors have the
  files already. The juror's unrated files are only taken from them, except a file no other active
  juror has (its author, a juror, isn't given it): it stays with the juror, as the page says, so
  that it keeps a juror. With the juror paused it waits until they are resumed or a juror is
  added (**Add juror…** gives it to the new juror). If every unrated file stays, nothing is removed
  and the juror is only paused.
- Fewer ticked jurors than the files' number of jurors is refused: add a juror first. So are a
  juror without an active jury membership of the contest, a round that isn't running (start it
  first), and rounds from before the rounds' jurors were stored.
- **Reassign** queues the work and goes back, with a message, to the page you opened it from (the
  statistics, or the round form's **Jurors** panel); the rounds list's job column shows it. The round pauses for a few
  seconds meanwhile, as when a juror is added. If the job fails, the round is open again and
  **Retry** resumes it. **Cancel** also opens the round; if no file had moved yet, the juror and
  any paused juror it resumed are as they were before. If some files had moved already, the
  juror stays paused with the unrated files not yet moved, and the jurors it resumed stay resumed
  (the message after Cancel says so): **run Reassign files… again to move the rest**.
- In a round where every file goes to every juror, the message afterwards says how many unrated
  files were taken from the juror.
- To bring the juror back, use **Resume and give a fair share…** (see above).

<a id="a-jurors-per-file"></a>
## Changing the jurors per file

A running or a stopped round's number of jurors per file can change. At the top of the
[statistics page](statistics.md#o-statistics), beside **Round info**, and above the jurors' table
of the round form's jurors panel, the line **Jurors per file: N** has **Change…**; so has the round
form, under its locked **Jurors per file**, and the round's info page. It opens, in
the same tab, a page with the round's jurors, how many of them can take new files now (active in
the round and in the contest's jury), and the round's number now. Choose the new number (or
**All jurors**) and **Preview the change**: nothing changes until you confirm. If you change the number after showing the
figures, the confirm button is greyed out until you show them again.

An admin who is also a juror of a running round sees only their own votes in it, so they get no
**Change…**: the line says that another admin, or root, changes its jurors per file.

The page first says, under **What the change does**, in plain words:

- how many tasks are added (files go to more of the jurors who can take files, never to their
  author) and how many unrated tasks are removed (from jurors who haven't voted on those files; how
  many of them were paused or former jurors'), or that nothing changes for the jurors;
- that **votes already given are never removed**;
- how the files end up: how many have the new number of jurors; how many keep more, because all
  their jurors have voted on them (a file rated by more jurors than the new number keeps all of
  them); and how many can't reach the new number, and why: too few jurors who could take them (they
  wait for a juror), or only their author, a juror of the round, could take them (**no juror is
  given their own file**, also in rounds that keep conflicts of interest). To every juror, it says
  that each file goes to every juror who can take files, except its author.

For example, lowering a round where every file went to all 13 jurors and every file already has 8 to
13 votes to 1 juror per file adds no task and removes no vote: it only takes the unrated tasks away
from the jurors who hadn't voted on those files, and the files keep their 8 to 13 jurors.

Then a table counts the round's files by their number of jurors (a file's jurors: those who voted on
it and those with an unrated task of it), now and after the change. Below it the page shows:

- files set aside (deleted on Commons or disqualified): they stay as they are;
- open tasks of paused jurors and of former jurors (no longer active jury members of the contest):
  a lower number removes their unrated tasks first; the remaining ones stay with them and count
  toward a file's jurors; on a running round the page adds how to give
  them to others: the button with two arrows (**Reassign files…**) in the juror's row of the
  statistics page (above);
- the rounds created from this one: they don't change, but a later round that ranks by the sum of
  grades scales its cut by this round's jurors per file, so check its cut afterwards;
- the effect on the scores under each rule, the round's own marked: **Average over the jurors who
  rated it** doesn't change now; **Average over its assigned jurors** rises for a file that loses an
  unrated task and falls for a file that gets a new one, until it is rated; under **Total of the rates** (and in a
  yes/no round) files with another number of jurors than the others aren't compared on equal terms.
  A criteria vote with only some criteria rated is never removed, but in the scores it counts as
  an assigned file that isn't rated yet.

The details:

- Going down, a file loses only unrated tasks: paused jurors' first, then those of the jurors with
  the most unrated files. Going up (or to every juror), a file gets the jurors who don't have it
  yet (also not set aside), the least loaded first.
- The new number can't be above the number of jurors who can take new files: add a juror first
  (**Add juror…**). A round held in review sets it on its jurors form; a finished or cancelled
  round, or one of a retired contest, can't change it.
- The round pauses for a few seconds while the tasks change, as when a juror is added; a stopped
  round stays stopped. Confirming goes back, with a message, to the page you opened the page from (the
  statistics, the round form or the round's info page); the rounds list's job column shows the
  progress, and the round's change log the change, with who made it.
- If jurors' votes since you confirmed change what the change does (for example, both jurors of a
  file rated it, so it can't lose a task), nothing is changed and the job says so: show the figures
  again and confirm.
- **Cancel** works only until the new number is saved (at once, when the job starts). After that
  the job can only finish: if it fails, **Retry** resumes it. While such a job is failed, the
  round's other changes (adding or reassigning a juror, another change of the number, a change of
  its files, **Distribute new files**, **Disqualify** and **Requalify** on the Disqualified files page) are
  refused until it is retried. A round form save that changes **Leave out conflicts of interest**,
  or the file score of a round whose files this round takes, is refused as a whole; other saves
  (the name, the directions, the coordinator note, the deadline and the other details) go through. <a id="a-abandon-quorum"></a>If it can't be retried (the
  round was finished meanwhile), root can **Abandon the change**: the new number stays, with the tasks as
  the job left them.
- Organizers see the page and its figures, without the button.
