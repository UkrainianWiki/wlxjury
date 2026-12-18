# A round's jurors

This page covers a round's **Jurors and voting** page: choosing a new round's jurors and, later,
pausing a juror, adding one, moving a juror's unrated files to the others, and changing how many
jurors each file gets.

<a id="a-jurors-and-voting"></a>
## The Jurors and voting page

**Jurors and voting** is the page of a round's jury, for the round's whole life. The contest's
admins and root open it; organizers and jurors don't. Before the round is given out to its jurors, it
is step 3 of the round's setup, the jurors form (see [Choosing the jurors](#a-round-jurors)). Once
the round is given out, it shows these sections, in this order:

- **Jurors**: the jurors' table, as on [Statistics](statistics.md#o-statistics), with its
  **Pause/Resume** column, and **Add juror…** under the table. In that column a paused juror also
  has **Resume and give a fair share…**, and in a running round a juror with unrated files has
  **Reassign files…** (see [Pausing a juror](#a-pause-juror), [Adding a juror to a
  round](#a-add-juror) and [Reassigning a juror's unrated files](#a-reassign-juror)).
- **Jurors per file**: **Jurors per file: N** (or **Jurors per file: all**), and while the number
  can change, a list of numbers with **Change…** (see [Changing the jurors per
  file](#a-jurors-per-file)).
- **Files for each juror**: about how many files each active juror gets (below).
- **Rating**: the vote type and highest rate, the file score, the worst mark and the criteria, in one
  form with its own **Save** (see [The vote type and the highest rate](#a-rating-type)). A setting
  that can't change now is shown read only, with the reason under its value.
- **Directions and coordinator note**, and **Deadline**: **Directions for jurors**, **Coordinator
  note** and **Deadline** in one form, saved together by its **Save** (see [Directions, coordinator
  note and deadline](round-create.md#a-round-details)).

You reach the page from:

- the rounds list: **Jurors and voting** in the menu of the round's tabs, beside its name, once the
  round's files are found and checked; a round waiting for its jurors has **Next: jurors and
  voting** in its **Active** column, and its name opens the page too
- the round's other pages: **Jurors and voting** in the [round's menu](rounds.md#a-round-menu), on
  **File rules**, **Matching files** and **Statistics**; while the round is being set up, the tab is
  a link once the round's files are found and checked, and **Matching files** also has **Next:
  jurors and voting**

<a id="a-jury-changes"></a>The round's jury changes on this page only: adding a juror, resuming a
paused juror with a fair share, reassigning a juror's unrated files and changing the jurors per
file. **Statistics** shows the jurors and the jurors per file, without these changes.

Each change is shown before it is made, in its own section of this page. **Add juror…**,
**Resume and give a fair share…**, **Reassign files…** and **Change…** open the change's preview
there: what the change does, the button that confirms it, and **Cancel**, which closes the
preview. Nothing changes until you confirm.

Confirming brings you back to the section, with a message there. When the change gave files to jurors
or took files from them, the message ends "Each juror's share changed. Check the directions and the
deadline below." When the change waits for its turn in the background, it ends "Each juror's share
may change. Check the directions and the deadline below.": a change that waits may give no files, or
be refused when it runs. While it runs, a line above the jurors says so; reload the page to see when
it has finished. Check then that the directions and the deadline still suit each juror's share.

If the round changed since the preview (a juror added or paused, a job started, the jurors' votes
changed), nothing is changed: the section shows the reason, and the preview again when it can be
made. Pausing or resuming a juror keeps you on the page.

The old addresses of the pages for adding a juror, reassigning a juror's files and changing the jurors
per file open this page at the section, with the same choice.

While a job of the round runs (a juror being added, a juror's files being reassigned, a change of its
jurors per file or of its files, files being disqualified or requalified), the page's header says so, for example **Paused while a juror is
being added**, with what happens when the job ends. The table's **Pause/Resume** column is then **Voting**, with each juror
**Active** or **Paused**, and a line above the table says why jurors can't be paused or resumed now.
In place of **Add juror…** and **Change…** the page says why they can't be used now, until the job
has finished; the same while another round's job reads this round's files.

The page keeps text you type in the directions, the coordinator note or the deadline and haven't
saved, in this browser tab. Pausing or resuming a juror, opening a change's preview, confirming or
cancelling it bring you back to this page with the text, so your browser doesn't ask. Before you
leave for another page (a link to another page, a reload, Back, closing the tab), your browser asks
first. If you leave anyway, the text stays in the tab: when the page is shown again, the text is
back in its field, with the notice "Restored your unsaved changes from this tab." **Save** stores
it, and says so under the section's heading; **Reset form** discards it and shows the stored text.
Signing out in the tab discards it too.

<a id="a-files-for-each-juror"></a>**Files for each juror** says about how many of the round's files
each active juror gets: the files in the round, times the jurors per file, divided by the active
jurors, for example "Files in the round: 1,200 × jurors per file: 3 ÷ active jurors: 9 — about 400
for each juror." Paused jurors don't count. In a round where every file goes to every juror, it says
"Every juror gets every file" with the number of files; with no active juror, that nobody votes in
the round now.

<img src="images/admin-jurors-page-share.png" alt="Jurors and voting of a round given out: under Jurors per file, 'Jurors per file: all', the list New number of jurors per file and the Change… button; under Files for each juror, 'Every juror gets every file (38,367).'" width="1066">

<a id="a-round-jurors"></a>
## Choosing the jurors

On a round's **jurors form** you choose its jurors and give out its files: step 3 of the round's
setup, the **Jurors and voting** page before the round is given out. Its header says **Setting up –
step 3 of 3: choose jurors**, and the round's menu marks step 3, **Jurors and voting**. It opens
from **Next: jurors and voting** on **Matching files** or the rounds list, and from that tab of the
round's menu. While the round's files are being found it shows the progress, and the form when
that is done.

The form shows the number of files that passed the round's filters and, for a contest with
places, the number in each country (region). Then:

- **Jurors**: the people who vote in this round. The list starts with the round's jurors or, for a
  round without jurors yet, all the contest's jurors; change them as you need. If the contest has no
  jurors yet, the form links the contest's users: add them first.
- <a id="a-file-distribution"></a>**Jurors per file**: **All jurors**, or **N juror(s)**, for contests
  with so many files that each juror takes a part. The files are shared out so that each file goes
  to the number of jurors you chose. Once the files are given out, **Statistics** shows the number;
  the **Jurors per file** section of **Jurors and voting** shows it with **Change…** while it can
  change (see [Changing the jurors per file](#a-jurors-per-file)).
- **Vote type** and, for **Rating**, **Highest rate**: the round's rating type (see [The vote type
  and the highest rate](#a-rating-type)). The highest rate starts at 5, or at the highest rate of a
  rated previous round if that is more.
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
  information; see [Directions, coordinator note and deadline](round-create.md#a-round-details). You
  set them here during setup, and **Distribute to jurors** saves them; once the round is
  distributed, they change in their sections of this page, **Jurors and voting**.
- **Distribute to jurors** gives each juror their share and opens the round to them when it has
  finished. You go to **Matching files**, which shows the progress, and then to the round's
  [Statistics](statistics.md#o-statistics), which says how many files went to how many jurors.

<img src="images/admin-jurors-form.png" alt="The jurors form: Jurors (all selected), Jurors per file, Vote type Rating, Highest rate 5, File score, the Criteria section and the Worst mark box, each with its help" width="1078">

A new round starts as **Yes/No**, or, if the contest's latest round has criteria, with that round's
criteria and rating type. While criteria are [turned off](scoring.md#a-criteria-off), a new round
starts without them, and a round that has criteria keeps **Rating** as its vote type: only the
highest rate can change. **Criteria** and **Worst mark** show only for a rated round: choosing
**Yes/No** or **Comments only** hides them, and the round gets neither.

The rating type, the criteria and the worst mark can change here until the first vote is cast in
the round, unless a later round already takes its files; then the vote type and the highest rate
are shown locked, the reason under the vote type, and the criteria and worst mark are not shown. The file score can change at any time, here and, once the round is
given out, on **Jurors and voting**, except while a change to a later round that takes this round's
files (its files or its jurors per file) is half applied (see [Changing the files of a running
round](round-files-running.md#a-edit-source)).

Nothing is distributed, and nothing of the form saved, before you press the button. The tool
refuses, and says why on the form, when:

- no juror is chosen
- a file would go to more jurors than are chosen
- the round's jurors or its rating settings changed since you opened the form (open it again and
  check them)
- the last re-apply of its filters didn't finish
- a worst mark is chosen with criteria
- the previous rounds' votes changed, unless you press **Distribute anyway**

A refusal keeps the directions, the coordinator note and the deadline you typed in the form; the
form marks a text over 2,000 characters, or a deadline out of range, at its field. Once a
distribution has started (some files are given to jurors, for example by a distribution that
failed), the round's jurors can't change any more on this form; its rating type, criteria and worst
mark still can, until the first vote is cast. Once the round is given out, they change in the
**Rating** section of **Jurors and voting** (see [The vote type and the highest
rate](#a-rating-type)).

<a id="a-rating-type"></a>
## The vote type and the highest rate

A round's **Vote type** is **Comments only**, **Yes/No** or **Rating**. For **Rating**, **Highest
rate** is the top of its scale, a number from 3 to 20: rates go from 1 to it (5 makes a 1-5
rating). The two together are the round's rating type; see [Kinds of
rounds](rounds.md#a-round-kinds).

The rating type can change until the first vote is cast in the round, also after the round is given
out and while its jurors vote. A vote is a select or a reject, stars, a worst mark or a criterion's
stars, also on a file deleted on Commons since. The files a distribution gives to the jurors are not
votes, nor is a vote that its juror cleared again. While the round is being set up, the rating type
is chosen on its jurors form (see [Choosing the jurors](#a-round-jurors)); once the round is given
out, in the **Rating** section of [Jurors and voting](#a-jurors-and-voting).

The **Rating** section has the **Vote type** and the **Highest rate** and, for a rated round, the
**File score**, the **Worst mark** (a round without criteria only) and the **Criteria**, in one form
with its own **Save**. The **Highest rate** box shows for **Rating** only. Each setting is open where
it can change now; one that can't is shown read only, with the reason under it. A rated round's
section always has its **Save**, for its other settings; a yes/no or comments-only round's section
has none once its vote type can't change.

<img src="images/admin-jurors-page-rating.png" alt="The Rating section of Jurors and voting, for a round given out with no vote cast yet: Vote type Rating, Highest rate 5, File score and the Worst mark box open, the Criteria section read only with its reason, and Save" width="1066">

The vote type and the highest rate can't change, and the reason under the vote type says why, when:

- a vote has been cast in the round: to use another rating, set up a new round
- a later round takes the round's files
- a job of the round is running, for example its files being given out, a juror being added, or a
  change of its files or of its jurors per file: reload the page when it ends
- a change of the round's files or of its jurors per file is half applied: retry it first (its job
  on the rounds list)
- the round is frozen: a job of another round reads it, or a job left it frozen (root can release it
  on the rounds list or in the round's header)

The criteria change with the rating: in each of these cases they can't change either, and the
**Criteria** are listed read only with the reason. Once the round is running or has votes, its own
reason says so (see [Criteria](scoring.md#a-criteria)).

In a round with criteria, the vote type alone stays **Rating**, and the highest rate can still
change, while criteria are [turned off](scoring.md#a-criteria-off), and while the round's criteria
can't be dropped (it is running or has votes).

**Save** saves the section at once, also while the jurors vote: the round stays open or stopped as
it was. You come back to the section, with the message "The rating of round … is saved." When the
vote type or the highest rate changed, the message goes on: "Jurors who haven't voted in the round
yet will see a notice of the change on its gallery, and a page left open will ask them to reload it
when they vote." Choosing **Yes/No** or **Comments only** drops the round's worst mark and criteria.
A worst mark the round can't have, for example in a round with criteria, or in a yes/no round
changed to a rating, is cleared when the section is saved.
If the round changed since you opened the page, for example a vote was cast, nothing is saved and
the section says why. If the section's settings were changed since you opened the page, by another
admin or by you in another tab, nothing is saved either: the section says so and shows the
settings as they are now, to check and save again. The round's changes on its [Statistics](statistics.md#o-round-changes)
list the change, for example "Rating type: Yes/No → 1-5 rating".

A juror of the round who hasn't voted in it yet sees, at the top of the round's gallery, what
changed and when, for example "This round's rating changed on 2026-12-05: it is now 1-5 rating, it
was Yes/No.", until their first vote in the round. A vote from a page opened before the change
isn't saved, and the juror is asked to reload the page (see [When a round's rating
changes](juror-rounds.md#j-rating-changed)). Organizers and admins who view a juror's files don't
see the notice. If more than 200 other changes are made in the contest after the rating change, a
juror who hasn't voted yet no longer sees the notice.

A round's **File rules** has no rating fields: the rating is this section's. Organizers read it on
the round's [Statistics](statistics.md#o-statistics), in a line above the jurors' table.

<a id="a-pause-juror"></a>
## Pausing a juror

In the **Pause/Resume** column of the jurors' table, in the **Jurors** section of [Jurors and
voting](#a-jurors-and-voting) and on [Statistics](statistics.md#o-statistics), the
button next to a juror's name pauses their voting in that round (**Pause the juror's voting**),
and the same button resumes it (**Resume the juror's voting**). You stay on the page you pressed it
on. The round disappears from that juror's view while they are paused; their votes are kept, and
the juror's files stay assigned to them. Organizers don't have the buttons: their column, **Voting**,
shows each juror as **Active** or **Paused**.

<img src="images/admin-pause-juror.png" alt="The Pause/Resume column of Jurors and voting, with the pause button in each juror's row" width="522">

While a background job holds the round (its distribution, a juror being added, or a juror's
files being reassigned), a juror can't be paused or resumed. **Jurors and voting** and
**Statistics** show no buttons then: the column is **Voting**, and a line above the table says
why. The buttons are back once the job has finished: reload the page.

<a id="a-add-juror"></a>
## Adding a juror to a round

The person must first be a juror of the contest (**Users**). **Add juror…** is under the jurors'
table in the **Jurors** section of [Jurors and voting](#a-jurors-and-voting), the only place a
juror is added. Its list of people to add has only the contest's jurors who aren't in the round;
type part of a name to find them. Choose one and press **Add juror…**: the preview opens in place, under the table, and says how many
files they get, or why they can't be added now. Nothing changes until you confirm.

The confirm button, **Add** with the juror's name, queues the work and brings you back to the
section, with a message (see [the message after a change](#a-jury-changes)); **Cancel** closes the
preview. The rounds list's job column shows the work, and the number of files given when it is
done.

The round's own jurors aren't in that list. A paused juror is brought back from their row in the
table (**Resume and give a fair share…**, below). An active juror can't be added again: to give them
the rest of a cancelled add, or more files, pause them (**Pause the juror's voting**), then use
**Resume and give a fair share…**: they get only what they are short of.

- You can add a juror to a running or stopped round once its distribution is done and no other
  job holds it (another round's distribution included). **Add juror…** and **Resume and give a fair
  share…** are shown only then; otherwise the page says why in place of **Add juror…**. A round
  still being set up has neither: you choose its jurors while you set it up. A retired contest's
  rounds can't get a new juror.
- In a round where every file goes to every juror, the new juror gets every file of the round
  they don't have yet, unrated, except files deleted on Commons.
- In a round where each file goes to a set number of jurors, the new juror takes unrated files
  from the jurors ticked on the page, so that they all end with about the same number of unrated
  files; the page shows how many from each ("Y gets about 1,520: from A 410, B 390 …"). The round's
  active jurors are ticked; paused ones are listed unticked and marked: a ticked paused juror gives
  their unrated files and stays paused. Each juror gives up their most recently assigned files
  first. Choose the jurors and **Preview the change** again to see the new figures: until then the
  confirm button is greyed out, with a note to show the figures first.
- In such a round, files **waiting for a juror** (with fewer jurors than the round gives each file,
  for example after a juror's files were reassigned) go to the new juror first, automatically:
  each counts toward the new juror's fair share, and the rest of the share comes from the ticked
  jurors as above. The page shows the split ("Y gets about 81 files: 12 waiting + 69 from
  others"). Two cases differ:
  - If more files are waiting than the share, the share is filled from them only and the others
    keep waiting (the page says how many). A file the new juror already has, or has set aside,
    isn't given to them.
  - If no ticked juror has more unrated files than the new juror (their share of the others' files
    is nothing), the new juror still gets every waiting file they may take, and nothing from the
    others ("Y gets the 12 files waiting for a juror that they may take").
- Votes already given never move: only unrated files do. In a round with criteria, a file with
  any criterion rated has a vote and stays with its juror.
- **No juror is given their own file**: a file whose author is the new juror's wiki account isn't
  given to them, whether it is waiting, another juror's, or (with every file to every juror) one
  they don't have yet. The page's figures already leave such files out.
- A paused juror's row in the table has **Resume and give a fair share…**. It opens the add's
  preview for that juror under the table, without the list of people; its **Resume …** button (with the
  juror's name) resumes them with a share of the others' unrated files (their own unrated files
  counted). They can then change their earlier votes in the round, as after a plain **Resume the
  juror's voting**.
- A running round pauses while the job gives out the files: its jurors see a page saying so
  ("Reload the page in a minute or two") and their votes are refused meanwhile; then the round is
  open again.
- A stopped round stays stopped: its jurors can't vote in it. When it is started again, every juror
  has their share, the new juror too.
- If the job fails, the round is open or stopped as last set (a Start or Stop pressed meanwhile
  is kept), and **Retry** resumes it. **Cancel** leaves the round the same way. A juror the job
  added stays in the round with the files given so far. If the job gave them nothing yet and they
  weren't active before, they're paused again.
- An old round with no list of jurors can't get a new juror: the tool says "Round N has no list of
  jurors (an old round)".

<a id="a-reassign-juror"></a>
## Reassigning a juror's unrated files

When a juror can't go on, their unrated files can go to the round's other jurors. In the
**Pause/Resume** column of the jurors' table on [Jurors and voting](#a-jurors-and-voting), the
button with two arrows next to a juror's name (**Reassign files…**) opens its preview under the
table, with the juror's files: how many they have, how many are rated (a file with a worst mark (✗)
and, in a round with criteria, a file with any criterion rated count as rated here), how many
unrated, and how many set aside (files deleted on Commons or disqualified). **Statistics** has no
**Reassign files…**.

The button shows only when:

- the round is running
- the juror has unrated files to move
- enough other jurors of the round could take them, each with an active jury membership of the
  contest: in a round where each file goes to N jurors, at least N others (paused ones count: they
  are resumed); in a round where every file goes to every juror, at least one other active juror

Otherwise add a juror first (**Add juror…**), or resume a paused one. Opened by its address, the
preview says why there is nothing to do.

- Only unrated files move. The juror's votes stay as they are, in every view and in the results.
  Afterwards the juror is paused in the round.
- In a round where each file goes to a set number of jurors, the page lists the round's other
  jurors: the active ones ticked, the paused ones unticked and marked **paused**.
  - Ticking a paused juror resumes them, and they can then change their earlier votes in the
    round, as after a plain **Resume the juror's voting**.
  - **Preview the change** shows, for the jurors ticked, how many files each gets ("340 unrated
    files → 4 jurors: A +85, B +85, C +85, D +85"): they end with about the same number of unrated
    files each. Until you show the figures for the jurors ticked, the confirm button is greyed out,
    with a note to show them first.
  - A file goes only to a juror who doesn't have it yet and isn't its author (**no juror is given
    their own file**).
  - A juror whose jury membership of the contest isn't active is listed unticked and marked **no
    active membership**: they can't receive files.
- <a id="a-waiting-files"></a>Files that every ticked juror already has, or that only their author among the ticked jurors
  lacks, can't move: the page says how many. They stay in the round **waiting for a juror**,
  counted under the table on **Statistics** while the round is running. **Statistics** counts
  apart, not as waiting, the files that every active juror of the round except the author already
  has: a juror added to the round, or a paused one resumed with a fair share, can take them. Adding
  a juror (see above) gives waiting files to the new juror first.
- **Also give out the N files waiting for a juror** on **File rules** (off by default; N leaves
  out the files only their author could take) gives each waiting file its missing jurors: active
  jurors of the round who don't have it, least loaded first, never its author. Ticked alone, it
  gives out only those files; with **Distribute new files** or a pasted **Add extra files** list it
  does that too. If the round's last distribution had failed, saving resumes it instead and says so:
  tick the box again once it has finished.
- The juror's unrated files set aside go to ticked jurors too, so that a file restored on Commons
  or requalified comes back to an active juror, not to the paused one.
- In a round where every file goes to every juror, nothing is given: the other jurors have the
  files already, and the juror's unrated files are only taken from them. A file that no other
  active juror has (its author is a juror and isn't given it) stays with this juror, so that it
  isn't left without one; the page says how many. With the juror paused it waits until they are
  resumed or a juror is added (**Add juror…** gives it to the new juror). If every unrated file
  stays, nothing is removed and the juror is only paused.
- The tool refuses the change when fewer jurors are ticked than the round's jurors per file: add a
  juror first. It also refuses a juror without an active jury membership of the contest, a round
  that isn't running (start it first), and an old round with no list of jurors.
- The confirm button, **Reassign** with the juror's name, queues the work and brings you back to
  the jurors' table, with a message (see [the message after a change](#a-jury-changes)); the
  preview's **Cancel** closes it. The rounds list's job column shows the work. The round pauses
  while the job runs, as when a juror is added. If the job fails, the round is open again and
  **Retry** resumes it.
- The job's **Cancel** also opens the round. If no file had moved yet, the juror and any paused juror it
  resumed are as they were before. If some files had moved already, the juror stays paused with the
  unrated files not yet moved, and the jurors it resumed stay resumed (the message after **Cancel**
  says so): run **Reassign files…** again to move the rest.
- In a round where every file goes to every juror, the message afterwards says how many unrated
  files were taken from the juror.
- To bring the juror back, use **Resume and give a fair share…** (see above).

<a id="a-jurors-per-file"></a>
## Changing the jurors per file

You can change the jurors per file of a running or stopped round, in the **Jurors per file**
section of [Jurors and voting](#a-jurors-and-voting): under the line **Jurors per file: N**, the
list **New number of jurors per file** and **Change…**. [Statistics](statistics.md#o-statistics)
shows the number only.

In the section, the list starts at the round's number now, marked **(now)**. Choose the new number
(or **All jurors**) and press **Change…**: the preview opens in place, with the round's jurors, how
many of them can take new files now (active in the round and in the contest's jury), and the round's
number now. With the number unchanged, it says only that the round already gives each file to that
many jurors. Nothing changes until you confirm. To see the figures of another number, choose it and
press **Preview the change**; if you change the number after showing the figures, the confirm button
is greyed out until you show them again.

An admin or root who is also a juror of a running round gets **Change…** as any admin does, with
the same figures, the effect on the scores included: they count the round's files and tasks, and
how many files' averages rise or fall, not whose votes they are.

The page first says, under **What the change does**:

- how many tasks (a file given to a juror) are added (files go to more of the jurors who can take
  files, never to their author) and how many unrated tasks are removed (from jurors who haven't
  voted on those files; how many of them were paused or former jurors'), or that nothing changes
  for the jurors
- that **votes already given are never removed**
- how the files end up:
  - how many have the new number of jurors
  - how many keep more, because all their jurors have voted on them (a file rated by more jurors
    than the new number keeps all of them)
  - how many can't reach the new number, and why: too few jurors who could take them (they wait
    for a juror), or only their author, a juror of the round, could take them (**no juror is given
    their own file**, also in rounds that keep conflicts of interest)

For **All jurors**, it says that each file goes to every juror who can take files, except its
author.

For example, in a round where every file went to all 13 jurors and every file has 8 to 13 votes,
lowering to 1 juror per file adds no task and removes no vote: it only takes the unrated tasks away
from the jurors who hadn't voted on those files, and the files keep their 8 to 13 jurors.

<img src="images/admin-jurors-per-file.png" alt="What the change does, for a round whose files all have 10 jurors who voted, going to 2: nothing changes for the jurors, and the table of files by number of jurors, now and after" width="1058">

Then a table counts the round's files by their number of jurors (a file's jurors: those who voted on
it and those with an unrated task of it), now and after the change. Below it the page shows:

- files set aside (deleted on Commons or disqualified): they stay as they are
- open tasks of paused jurors and of former jurors (no longer active jury members of the contest):
  a lower number removes their unrated tasks first; the remaining ones stay with them and count
  toward a file's jurors. On a running round the page adds how to give them to others: the button
  with two arrows (**Reassign files…**) in the juror's row of the jurors' table (above)
- the rounds created from this one: they don't change, but a later round scored by the total of
  the rates scales its cut by this round's jurors per file, so check its cut afterwards
- the effect on the scores under each rule, the round's own marked:
  - **Average over the jurors who rated it** doesn't change now
  - **Average over its assigned jurors** rises for a file that loses an unrated task and falls for
    a file that gets a new one, until it is rated
  - under **Total of the rates** (and in a yes/no round), files with another number of jurors than
    the others aren't compared on equal terms
  - a criteria vote with only some criteria rated is never removed, but in the scores it counts as
    an assigned file that isn't rated yet

The details:

- Going down, a file loses only unrated tasks: paused jurors' first, then those of the jurors with
  the most unrated files. Going up (or to every juror), a file gets the jurors who don't have it
  yet (also not set aside), the least loaded first.
- The new number can't be above the number of jurors who can take new files (active in the round
  and in the contest's jury), so the list offers no higher number than that, besides the round's
  own and a number the page's address asks for. Where they are fewer than the round's jurors, a
  line under the list says how many of them can take files, and what allows a higher number:
  resuming paused jurors ([**Pause/Resume**](#a-pause-juror) in the jurors' table), where some
  could take files again, or adding a juror (**Add juror…**). Where none of the round's jurors can
  take files, the section says so, with the same advice, in place of the list. A round waiting for
  review sets the number on its jurors form; a finished or cancelled round, or one of a retired
  contest, can't change it.
- The round pauses while the job changes the tasks, as when a juror is added; a stopped round
  stays stopped. Confirming brings you back to the section, with a message; the rounds list's job
  column shows the progress, and the round's change log the change, with who made it.
- If jurors vote after you confirm and that changes the result (for example, both jurors of a file
  rated it, so it can't lose a task), nothing is changed and the job says so: show the figures
  again and confirm.
- **Cancel** works only until the new number is saved (at once, when the job starts). After that
  the job can only finish: if it fails, **Retry** resumes it. While such a job is failed, the tool
  refuses the round's other changes until it is retried:
  - adding or reassigning a juror, or another change of the number
  - a change of its files, **Distribute new files**, and **Disqualify** and **Requalify** on the
    Disqualified tab of **Matching files**
  - a save of **File rules** that changes **Leave out conflicts of interest**, or a save that
    changes the file score of a round whose files this round takes (refused as a whole)
  - a change of the round's vote type or highest rate

  Other saves of **File rules** (the name and the other details), and of the directions, the
  coordinator note and the deadline on **Jurors and voting**, go through.
  <a id="a-abandon-quorum"></a>If it can't be retried (the round was finished meanwhile), root can
  **Abandon the change**: the new number stays, with the tasks as the job left them.
- Organizers see the round's jurors per file on **Statistics**, as text. They don't see the
  figures of a change: those are on **Jurors and voting**, which is for the round's admins. The old
  address of the jurors per file page leads there, and an organizer is refused.
