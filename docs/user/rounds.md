<a id="a-running"></a>
# Running the judging

This page and the round pages after it are for the admins: the rounds, their files and jurors,
starting and stopping them, and conflicts of interest. Admins and organizers both follow the
voting and read the results, on pages of their own: the
[statistics](statistics.md#o-statistics), the [results](results.md#o-results), the
[CSV](results.md#o-csv), the [contest's files](contest-files.md#o-contest-files) and
the [Disqualified tab](conflicts.md#o-conflicts-page) of a round's **Matching files**.

<a id="a-contest-and-rounds"></a>
## A contest and its rounds

A **contest** has **files**, the images and videos taken from Commons, and **rounds**. A round is
one stage of judging: its own files, its own jurors and its own votes. A typical contest has a
first round that every file goes through, and later rounds that take only the best files of the
earlier ones.

<a id="a-round-kinds"></a>
## Kinds of rounds

The **Rating type** of a round is one of:

- **Yes/No** (a yes/no round): jurors select or reject each file.
- **1-N rating**, a rated round: jurors give each file from one star up to N stars, with N from
  3 to 20. A rated round can also use criteria, described below, and the [worst
  mark](scoring.md#a-worst-mark). On the forms it is the vote type **Rating** with N in **Highest
  rate**.
- **Comments only**: jurors don't vote; they only write comments.

You choose a new round's rating type on its jurors form, step 3 of its setup ([Choosing the
jurors](round-jurors.md#a-round-jurors)), together with the [file score](scoring.md#a-score-rule),
the criteria and the worst mark. It can change until the first vote is cast in the round, unless a
later round already takes its files: on the jurors form while the round is being set up, and once
it is given out in the **Rating** section of [Jurors and voting](round-jurors.md#a-jurors-and-voting),
also while its jurors vote; jurors who haven't voted yet are then told of the change (see [The vote
type and the highest rate](round-jurors.md#a-rating-type)).

A **rated round with criteria** (for example Aesthetics, Technical quality, Usefulness for
Wikipedia) asks for stars on each criterion; a file's rate is the sum. **For now criteria are
turned off for new rounds**: the forms offer none, and a round that has criteria lists them read
only (see [Criteria are turned off](scoring.md#a-criteria-off)). The rest of this section describes
rounds that have criteria.

You choose 1 to 10 criteria for the round from the shared **Criteria catalogue**. While the
criteria can be changed, the jurors form and the **Rating** section of a round given out have a link
to the catalogue beside the criteria, and these buttons:

- **Add criteria** shows a criterion's list
- **Add another criterion** adds one more
- × beside a criterion removes it

With one criterion the round is rated as usual (the file's rate is that criterion's stars, and the
digit keys rate it), and the large view shows the criterion's name.

If the contest's latest round has criteria, a new round starts with them and with that round's
rating type; otherwise it starts as Yes/No without criteria (while criteria are turned off, a new
round never starts with them). Choose another rating type, or remove the criteria with ×, to drop
them.

Once a round is started (running, or with a vote), its criteria can't be changed: the **Rating**
section of [Jurors and voting](round-jurors.md#a-rating-type) lists them read only, with the reason,
and a round started without criteria can't get any. A round stopped before its first vote can still
change them there. See [Criteria](scoring.md#a-criteria) for the catalogue and how a file's rate
is counted.

<a id="o-round-kinds"></a>
**Organizers:** the admins choose each round's rating type, and it decides what the votes and the
results look like. A worst mark counts as 0 in the score, see [The worst
mark](scoring.md#a-worst-mark).

<a id="a-stages"></a>
## The life of a round

A new round is set up in three steps: the first three tabs of the [round's menu](#a-round-menu),
numbered while the round is set up. Until it is distributed, the round is hidden from jurors. The
setup steps:

1. **File rules:** you fill in the round form and press **Save and find matching files**. The
   tool finds the contest's files that match the round's settings, in the background
   ([Creating a round](round-create.md#a-create-round)).
2. **Matching files:** the round's review page shows them. If they aren't right, change the
   settings on **File rules** and press **Re-apply filters** ([Reviewing a round's
   files](round-review.md#a-review)).
3. **Jurors and voting:** **Next: jurors and voting** opens the round's jurors form. There you
   choose the jurors, the file distribution and the rating type, then press **Distribute to
   jurors**. The tool gives each juror their share in the background ([Choosing the
   jurors](round-jurors.md#a-round-jurors)).

After the setup:

1. When all files are given, the round opens to its jurors: they see it and vote. The round's
   header then says **Active**.
2. You follow the voting on the [statistics page](statistics.md#o-statistics), as the
   contest's organizers do. The round's jury (pausing or adding a juror, the jurors per file), its
   directions, coordinator note and deadline, and its rating change on [Jurors and
   voting](round-jurors.md#a-jurors-and-voting); its vote type and highest rate only until the
   first vote is cast.
3. You stop the round when the voting ends. Votes are kept.
4. You read the results and, if there is a next round, create it from these results.

<a id="a-rounds-list"></a>
## The rounds list

Open **Rounds** at the start of the top bar (or in the pages menu there). The list shows these
columns for each round:

- **Number** and **Name**
- **Actions**: three buttons that open the round's [info page](#o-round-info) (an "i"), its
  statistics (a chart) and its form (a pencil), and for a round given out to its jurors a fourth,
  [Jurors and voting](round-jurors.md#a-jurors-and-voting) (two people); their names show when you
  point at them and name the round by its name in quotes, or its number if it has none, for example
  **Info on round “Final”**, **Statistics of round “Final”**, **Edit round “Final”** and **Jurors and
  voting of round “Final”**
- **Active**: whether it is started, with its Start or Stop button
- **Jurors per file**: **All jurors**, or a number of jurors
- **Rating type**
- **Files**: the number of files
- **Job**: the state of its distribution or another job of the round

<img src="images/admin-rounds-actions.png" alt="The rounds list's Number, Name, Actions and Active columns for two rounds: the type icon and the Source line under each name, the info, statistics, edit and Jurors and voting buttons, and the stop button" width="704">

Under a round's name:

- its **Source:** line, where its files come from:
  - **Source: all contest files**
  - **Source: category within contest files**
  - **Source: previous rounds**
  - for a [file list](round-files.md#a-file-list), **Source: file list (N eligible, N not
    eligible, N lines not found)**, or **Source: file list (being checked)** while its lines are
    looked up (see [File source](round-files.md#a-file-source))

  The line is a link to the round's **Matching files**: for a file list or a Commons category read, to its
  [**List lines**](round-files.md#a-file-list-lines) tab; for any other source, a Commons category not
  read yet among them, to its first tab. The round form and a preview show the same line with the same
  link, and **Round info** shows it in its **File source** row. On a preview, the proposed source's line
  opens the proposed list's lines; a proposed source without lines of its own is text.

  A round made before the tool recorded sources shows the source its settings give: previous
  rounds if it has them, a category if it takes files only from one, otherwise **Source: all
  contest files**.
- its deadline, if it has one: **Deadline:** and the date. It is for information only; see
  [Deadline](round-create.md#a-round-deadline).

A round that is still being set up has no Start button. Its **Active** column shows its step and,
on a line under it, the button for that step: **Step 2 of 3: check the files** with **Check the
files** (the review page, **Matching files**), or **Step 3 of 3: choose jurors** with **Next:
jurors and voting** (the jurors form). The header of the round's pages says the same step as
**Setting up – step 2 of 3: check the files**.

<img src="images/admin-rounds-list.png" alt="The rounds list: the Status, Type and Order menus in the top bar, Add round, and four rounds with their sources and deadlines; the last one, being set up, shows its setup step with its button" width="1280">

If a re-apply of its filters failed or was cancelled, the column says so, with **Edit round N**
(the round form). A round whose creation was cancelled or didn't finish says so too, for example
**Not started – its creation didn't finish**, with what can be done next, such as **Find the
matching files again** (see [The distribution of files](round-create.md#a-distribution)). One whose
distribution failed shows **Not started – its distribution failed**, and its **Retry** is in the
job's column.

While a job changes a round's files (adding a juror, reassigning a juror's files, changing the
jurors per file, applying a change of its files, or disqualifying or requalifying files on its
Disqualified tab), its jurors can't vote. Its **Active** column
says what the job does, for example **Paused while a juror is being added** for a round that will
be open to its jurors when the job ends, or **Stopped – a juror is being added** for one that will
be stopped. A line under it says which:

- **Will be open to its jurors when the job ends**
- **Will stay stopped when the job ends**: it was stopped before the job
- **Will be stopped when the job ends**: it was stopped during the job

The job's progress is in its column. Its button, under that line, stops or starts the round when
the job ends; see [Starting and stopping a round](#a-start-stop).

Before each name, an icon shows the round's type: a tick and a cross for **Yes/No**, a star for
**Rated** (a criteria round is rated too; a comments-only round has no icon). The icons are in
colour for a started round and in grey for a stopped one; pointing at them shows the type and the
state. The **Type** menu shows the same icons as a legend. A stopped round's row is in grey; its
links still work.

<img src="images/admin-rounds-type-menu.png" alt="The Type menu open: All, Yes/No with a tick and a cross, Rated with a star, each with its count" width="172">

To narrow or order a long list, use the menus in the top bar:

- **Status:** **All**, **Active** or **Not active** rounds.
- **Type:** **All**, **Yes/No** or **Rated** rounds (a comments-only round shows under **All** only).
- **Order:** **Oldest first** (the order in which the rounds were created), **Newest first**, or
  **Active first** (the started rounds, then the others, each group oldest first).
- **Track:** **All tracks** or the rounds of one track, shown when the listed rounds use two or
  more shared tracks. A track of one round only (named after the round) gets no item and no chip.
  A coloured chip after a round's name names its track. See [Tracks](tracks.md#a-tracks).

Each item shows in grey how many rounds it would list. The choices stay in the page's address, so
a reload, a link and the round's own pages keep them. On **Matching files**, its tabs, pages, place
menu and large view keep them too, **List lines** included. On the
round's info page and statistics they also narrow the row of rounds there.
**Rounds**, starting or stopping a round in the list, and the round form's
**Save** and **Cancel** (when the form was opened from the list) return to the same list. On the
round's other pages, **Back to …**, **Cancel** and a change's message go back to the page that
opened them; the jury's changes, made on [Jurors and voting](round-jurors.md#a-jury-changes), come
back to that page, keeping the choices too. With no choice made the list is all rounds, oldest first.

**Add round**, on its own row under the contest's name and above the list, creates a new round.
The question mark right after the contest's name opens this section of the guide.

<a id="a-round-menu"></a>
## A round's header and menu

A round's pages share one header and one menu. The menu's four tabs open four of them: the round
form, the round's files, **Jurors and voting** and **Statistics**. The round's other pages belong
to one of the tabs and show the same header and menu, with that tab marked:

- under **File rules**: the round's [info page](#o-round-info) and **Edit source and filters…**
  (see [Changing the files of a running round](round-files-running.md#a-edit-source))
- the preview of a change of the round's files: under the tab its **Back to …** leads to, **File
  rules** when you came to it from the round form or the info page, otherwise **Matching files**

The four tabs read as one page: on each, at the same place, the top bar, the [row of
rounds](statistics.md#o-round-row), the header and the menu. Each round in the row opens the same
tab of that round (**Matching files** at its first tab), with the **Status**, **Type**, **Track**
and **Order** choices of the top bar; on the info page the row opens each round's info page. Under
the menu a line says what the tab is for, with a question mark that opens the tab's section of the
guide: "Which files this round takes" on **File rules**, "The round’s files, by their status" on
**Matching files** ("Check the matching files, then go on to the jurors" while the round is set
up), "Who judges this round, how they vote and what they are told" on **Jurors and voting** and
"The votes of each juror and the totals" on **Statistics**. On **Matching files** a row under that
line has the tab's own tools: the place menu and the pager (the **List lines** tab: its pager; the
**Disqualified** tab: none). In a window at least 576 pixels wide the top bar stays at the top of
the window while you scroll, and the tools row of **Matching files** under it; the row of rounds,
the header and the menu scroll away. The menu is how you go from one of these pages to another.

The header shows:

- **The round's name**: the page's heading, for example **Round 3** or **Round “Final”**
- **The round's state**, in one line: for example **Setting up – step 2 of 3: check the files**,
  **Active**, **Inactive** or **Not started – its distribution failed**; while a job changes the
  round's files, what the job does and what happens when it ends, for example **Paused while a
  juror is being added** and **Will be open to its jurors when the job ends.**
- **Start the round** or **Stop the round**, beside the state: for a round given out to its jurors,
  also while a job holds it, the rounds list's button in words (see [Starting and stopping a
  round](#a-start-stop))

In the header, root also has two buttons of the rounds list: **Release** for a round left
inactive after a job, and **Abandon the change**, with a reason, for a change of the round's
files or of its jurors per file that failed after it was saved.

These buttons are in the header of the four tabs' pages and of the round's info page. The other
pages show the header without them; use a tab to reach them. On **Matching files**, a button
brings you back to the tab you pressed it on, the **Disqualified** tab for example, or **List lines**
with the version its address named (none: the round's current list); on **List lines** showing a
preview's proposed list, to the page's first
tab.

<img src="images/admin-round-menu-open.png" alt="The header and menu of an open round, for an admin: the round's name with its question mark, Active with the button Stop the round, and the four tabs with Statistics marked" width="1280">

Under the header, the menu has four tabs:

- **File rules**: the round form: the round's name, its track label and what decides its files
  (see [Changing a round](round-create.md#a-edit-round))
- **Matching files**: the round's files, as they go to the jurors (see [Reviewing a round's
  files](round-review.md#a-review))
- **Jurors and voting**: the round's jury, its rating and its texts for jurors (see [The Jurors
  and voting page](round-jurors.md#a-jurors-and-voting))
- **Statistics**: each juror's progress and the round's changes (see [A round's statistics
  table](statistics.md#o-statistics))

The tab of the page you're on is marked and isn't a link. On a page that belongs to a tab, the tab
is marked too and is a link back to the tab's page: from the info page, for example, an admin's
**File rules** opens the round form. The browser's tab names the page and the
round, for example "Matching files: round 3" or "Round info: round 3". Admins and root get
all four tabs. Jurors have no
menu: a round's pages are for its admins and organizers.

While a round is being set up, the first three tabs are its numbered steps: 1 **File rules**, 2
**Matching files**, 3 **Jurors and voting**. A tick replaces the number of a step the round has
passed. **Jurors and voting** isn't a link until the round's files are found and checked; pointing
at it says "Open once the round’s files are found and checked". **Statistics** has no number. The
header's state says which step the round waits at. See [The setup's steps](round-create.md#a-setup-steps).

The question mark right after the round's name opens this section of the guide. While the round
is being set up, a second one, after its state, opens [The setup's
steps](round-create.md#a-setup-steps).

<img src="images/admin-round-menu-setup.png" alt="The header and menu of a round being set up, on Matching files: Setting up – step 3 of 3: choose jurors with its question mark, then 1 File rules ticked, 2 Matching files marked, 3 Jurors and voting, and Statistics without a number" width="1280">

<a id="o-round-menu"></a>
**Organizers:** the menu on a round's pages has three tabs. **File rules** opens the round's [info
page](#o-round-info), its settings read only; on that page, the tab is marked and isn't a link.
**Matching files** shows the round's files, and **Statistics** the jurors' progress. You get no
**Jurors and voting** tab and no Start or Stop: those are the admins'. While a round is being set
up, **File rules** and **Matching files** are numbered 1 and 2.

<a id="o-round-info"></a>
## A round's info page

A round's info page shows all of its settings at once, read only, so that you can see what the
round does without opening its form. Admins open it with the "i" button of the round's
**Actions** in the rounds list; organizers with **File rules** in the [round's
menu](#o-round-menu). The contest's admins and organizers, and root, see it; jurors don't.

At the top is the round's [header and menu](#a-round-menu): its name, its state (for example
**Active**, or for a round being set up its step) and the tabs to its other pages. For admins,
**File rules** is marked and opens the round form; once the round is given out, the header also has
**Start the round** or **Stop the round**, which bring you back to the info page. Under the menu
are the page's heading, **Round info**, and a line with the round's vote type in words (**Rating**,
**Yes/No** or **Comments only**), after its icon if it has one, and its track. For a round frozen by another
round's job, or left frozen after one, that line also says whether it is **Active** or **Inactive**.

<img src="images/admin-round-info.png" alt="The top of a round's info page for an admin: the round's header with its name, Active and Stop the round, the four tabs with File rules marked, the heading Round info, the line Rating with a star, and the groups Round and About the round, each with Edit" width="1280">

The settings are in groups, in the order of the round form:

- **Round:** its **Name** and **Track label** (or **Automatic** and the track's name).
- **About the round:** the **Directions for jurors**, the **Coordinator note** and the **Deadline**.
- **Files:**
  - how many files the round has, how many are disqualified (linked to the Disqualified tab of
    the round's **Matching files**, which gives each reason) and how many are deleted on Commons; the files themselves
    are on the **Matching files** tab
  - the **File source**, and the previous rounds and their vote filters (only for a round made
    from earlier rounds)
  - the filters (**No filtering** when there is none), **Leave out files in rounds** and the
    **Upload dates**
  - for a file list or a Commons category, **Also add these files to the contest's files**
- **Conflicts of interest:** **Leave out conflicts of interest**, with the link **Matching files:
  conflicts of interest of this round** to that part of the Disqualified tab of **Matching files**.
- **Rating:** the **Rating type** and, for a rated round, the **File score**, the **Worst mark** and
  the **Criteria**.
- **Jurors:** how many jurors the round has (their names are on the statistics) and the **Jurors per
  file**.

Admins see beside each group's heading the one place where it changes now:

- **Edit** opens the round form at that group's fields: the name, **Leave out conflicts of
  interest**. The directions' and the rating's **Edit** open [Jurors and
  voting](round-jurors.md#a-jurors-and-voting) at their sections once the round is given out (the
  rating's where the rating type, the file score or the worst mark can change). While the round is
  being set up, the directions and the rating are set with its jurors: their **Edit** opens the
  round's jurors form (step 3), once its files are found and it can be distributed; before then
  there's no **Edit**
- the rating: when neither the rating type, the file score nor the worst mark can change now, the
  reason in place of **Edit**
- the files: **Edit** opens the form's file source and filters while the round is being set up;
  once its files are given out, **Edit source and filters…** (see [Changing the files of a running
  round](round-files-running.md#a-edit-source)); the upload dates can't be changed then, as the
  line with a lock under them says
- the jurors: **Edit** opens the jurors form while the round is waiting for review; once the round
  is given out, **Edit** opens [Jurors and voting](round-jurors.md#a-jurors-and-voting) at its
  jurors, and **Change…** beside the jurors per file opens it at the jurors per file.

When a setting can't change now, a lock and the reason are shown instead, beside the group's heading
or, for a setting its group's link doesn't change, under the setting. That happens for example
while a change to the round is half applied, or for an admin who is also a juror of the open
round. A rating type or criteria that can no longer change say why under their value; the worst
mark says when it applies (a rated round without criteria). Under the rating type of a round given
out that can still change it, a line says where: "The vote type and the highest rate change on
Jurors and voting, until the first vote is cast." Organizers see the values without the Edit links,
**Change…** and the reasons.

<img src="images/admin-round-info-rating.png" alt="The Rating and Jurors groups of a round's info page: the rating type and the criteria locked, with their reasons, the file score, the worst mark, the Jurors group's Edit, and Jurors per file with Change…" width="1280">

Root's **Repair the round's file list** is on **Matching files**, under the files of its first tab
(see [Repairing a round's file list](round-create.md#a-image-check)).

<a id="a-start-stop"></a>
## Starting and stopping a round

In the rounds list, the **Active** column shows **Yes** or **No**. The button in it, a play or a
stop icon, starts the round or stops it; its name says which and names the round, for example
**Start round Final** or **Stop round Final**. A round given out has the same button in the
[header](#a-round-menu) of its pages, with its words, **Start the round** or **Stop the round**;
pressed there, it brings you back to the same page (on **Matching files**, the same tab of files),
whose header then says the round's new state. A message shows only when there is more to say, for
example that the round will be stopped when its job ends, or why it couldn't be started.

A round whose files are still being distributed can't be started; it starts by itself when the
distribution is done.

While a job changes a round's files, the button is still there: **Stop round … when its job ends** for
a round that will be open when the job ends, **Start round … when its job ends** for one that will be
stopped. Your choice is
recorded at once and applied when the job ends: a message says so, for example "Round “Final”
will be stopped when its job ends", and the line under the state changes to **Will be stopped when
the job ends**. The job finishes its change first; its jurors can't vote until it ends, and after a
stop they see the round stopped at once. The round's change log records the choice as
made during the job.

A job that is still waiting to run doesn't hold the round yet: the Stop button stops the round at once.
The message then warns that the waiting job, if it needs a started round (reassigning a juror's
files does), will be refused when it runs; start the round again and retry the job from its row.

<a id="a-what-jurors-see"></a>
## What jurors see

A juror sees a round only when it is started, the juror is in it and not paused, and its
distribution is done. When a round is stopped it disappears from the jurors' view, and votes in
it are refused ("This round is closed for voting"). Votes are kept, and the round comes back
when you start it again. A juror with no round open sees **No round configured yet**.

A round is open until it is stopped or finished, also while a job pauses it and while it is being
created or reviewed. While a round is open, a juror of it sees only their own votes in it, whatever
their role in the contest. This holds for an admin, an organizer, a series admin or root who is also
a juror of the round. They can't open:

- another juror's votes there
- all the jurors' votes together: by rate, the file list, the CSV, the large view's votes of every
  juror, the round's authors with votes

On the round's **Statistics** they see each juror's progress (files, unrated, rated) but not the
others' selections or rejections nor the totals by vote, and the round menu opens the round on their
own votes. Once the round is closed (stopped or finished) they see its results like any admin. In
rounds they don't judge, nothing changes.

If an admin who is a juror of a round stops it, starts it again, or closes it by creating the next
round from it, the round's **Statistics** page lists it under "Changed by a juror of this round",
with who did it and when (in Coordinated Universal Time, UTC), newest first. Everyone who sees the
page's full view sees the list; a juror of the round doesn't while it is open. The same done by an
admin who doesn't judge the round isn't listed.

Jurors see their own votes only, and never the files' authors: the author's name and links, the
contest files page's author filter and the authors list are for admins, organizers and root
(see [Authors](monuments-authors.md#o-authors)).

In the large view of a file jurors see comments of other jurors, with names. Their **Comments** menu
and the comment counts on their tiles cover their own files only; [Comments](comments.md#o-comments-filter)
explains both. Nobody can comment in a stopped round, admins and organizers included.

Admins and organizers also have the round's [comments report](comments.md#o-comments-report), with
its CSV: every file with comments of the round (or of the whole contest) and its comments on one
page. Jurors open it for their own files only (**Recent comments list** in their **Comments** menu,
with the comments their large view shows), without the CSV, the round names or the filter by
person.
