<a id="a-running"></a>
# Running the judging

This page and the round pages after it are for the admins: the rounds, their files and jurors,
starting and stopping them, and conflicts of interest. Admins and organizers both follow the
voting and read the results, on pages of their own: the
[Statistics](statistics.md#o-statistics), the [results](results.md#o-results), the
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
change them there, unless its rating type can't change (for example, a later round takes its files).
See [Criteria](scoring.md#a-criteria) for the catalogue and how a file's rate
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

1. **File rules:** you fill in the round's sections and press **Save and find matching files**. The
   tool finds the contest's files that match the round's settings, in the background
   ([Creating a round](round-create.md#a-create-round)).
2. **Matching files:** this tab shows them. If they aren't right, change the
   settings on **File rules** and press **Re-apply filters** ([Matching files: reviewing a round's
   files](round-review.md#a-review)).
3. **Jurors and voting:** **Next: jurors and voting** opens the round's jurors form. There you
   choose the jurors, the file distribution and the rating type, then press **Distribute to
   jurors**. The tool gives each juror their share in the background ([Choosing the
   jurors](round-jurors.md#a-round-jurors)).

After the setup:

1. When all files are given, the round opens to its jurors: they see it and vote. The round's
   header then says **Active**.
2. You follow the voting on the round's [Statistics](statistics.md#o-statistics), as the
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

- **Number**
- **Name**: the round's name is a link. For a round given out to its jurors it opens the round's
  **Statistics**. For a round that is still being set up it opens the page of its next step:
  **Matching files** while its files are being found or when none matched, **File rules** when a
  re-apply of its filters didn't finish, and [Jurors and voting](round-jurors.md#a-jurors-and-voting)
  when its files are ready. A round whose creation failed, was cancelled or didn't finish opens its
  **Statistics** too. Beside the name, a button with a list icon opens the menu of the round's tabs:
  **File rules**, **Matching files**, **Jurors and voting** and **Statistics**, the same tabs as the
  [round's menu](#a-round-menu) on its pages. While the round is being set up, the first three are
  numbered as steps, and **Jurors and voting** is plain text until the round's files are found and
  checked. The button's name shows when you point at it and names the round by its name in quotes,
  or its number if it has none, for example **Tabs of round “Final”**. You can open the menu with
  the keyboard too: **Enter** or **Space** opens it, the arrow keys move between its tabs, and
  **Escape** closes it.
- **Active**: whether it is started, with its Start or Stop button
- **Jurors per file**: **All jurors**, or a number of jurors
- **Rating type**
- **Files**: the number of files
- **Job**: the state of its distribution or another job of the round

<img src="images/admin-rounds-actions.png" alt="The rounds list's Number, Name and Active columns for a round: the type icon, the name as a link and the Source line under it, the menu of the round's tabs open beside the name with File rules, Matching files, Jurors and voting and Statistics, and the stop button" width="704">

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
  read yet among them, to its first tab. **File rules** shows the same line with the same link in its
  **Which files** section where that section is read, and so does a preview. On a preview, the proposed source's line
  opens the proposed list's lines; a proposed source without lines of its own is text.

  A round made before the tool recorded sources shows the source its settings give: previous
  rounds if it has them, a category if it takes files only from one, otherwise **Source: all
  contest files**.
- its deadline, if it has one: **Deadline:** and the date. It is for information only; see
  [Deadline](round-create.md#a-round-deadline).

A round that is still being set up has no Start button. Its **Active** column shows its step and,
on a line under it, the button for that step: **Step 2 of 3: check the files** with **Next:
matching files** (its **Matching files**), or **Step 3 of 3: choose jurors** with **Next:
jurors and voting** (the jurors form). The header of the round's pages says the same step as
**Setting up – step 2 of 3: check the files**.

<img src="images/admin-rounds-list.png" alt="The rounds list: the Status, Type and Order menus in the top bar, Add round, and four rounds with their sources and deadlines; the last one, being set up, shows its setup step with its button" width="1280">

If a re-apply of its filters failed or was cancelled, the column says so, with **Next: file rules**
(its **File rules**). A round whose creation was cancelled or didn't finish says so too, for example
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
menu and large view keep them too, **List lines** included. On a round's tabs they also narrow the
row of rounds there. **Rounds**, starting or stopping a round in the list, and **Cancel** of **Add
round** return to the same list; **Save** of a round's **File rules** stays on it, with the choices.
On the round's other pages, **Back to …**, **Cancel** and a change's message go back to the page that
opened them; the jury's changes, made on [Jurors and voting](round-jurors.md#a-jury-changes), come
back to that page, keeping the choices too. With no choice made the list is all rounds, oldest first.

**Add round**, on its own row under the contest's name and above the list, creates a new round.
The question mark right after the contest's name opens this section of the guide.

<a id="a-round-menu"></a>
## A round's header and menu

A round's pages share one header and one menu. The menu's four tabs open four of them: **File
rules**, the round's files, **Jurors and voting** and **Statistics**. The round's other pages belong
to one of the tabs and show the same header and menu, with that tab marked:

- the preview of a change of the round's files: under the tab its **Back to …** leads to, **File
  rules** when you came to it from **File rules**, otherwise **Matching files**

The four tabs read as one page: on each, at the same place, the top bar, the [row of
rounds](statistics.md#o-round-row), the header and the menu. Each round in the row opens the same
tab of that round (**Matching files** at its first tab), with the **Status**, **Type**, **Track**
and **Order** choices of the top bar. Under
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

These buttons are in the header of the four tabs' pages. The other
pages show the header without them; use a tab to reach them. On **Matching files**, a button
brings you back to the tab you pressed it on, the **Disqualified** tab for example, or **List lines**
with the version its address named (none: the round's current list), also a preview's proposed
list.

<img src="images/admin-round-menu-open.png" alt="The header and menu of an open round, for an admin: the round's name with its question mark, Active with the button Stop the round, and the four tabs with Statistics marked" width="1280">

Under the header, the menu has four tabs:

- **File rules**: the round's name, its track label and what decides its files, in sections (see
  [Changing a round](round-create.md#a-edit-round)); organizers read them (see [File rules,
  read](#o-round-info))
- **Matching files**: the round's files, as they go to the jurors (see [Matching files: reviewing a
  round's files](round-review.md#a-review))
- **Jurors and voting**: the round's jury, its rating and its texts for jurors (see [The Jurors
  and voting page](round-jurors.md#a-jurors-and-voting))
- **Statistics**: each juror's progress and the round's changes (see [A round's
  Statistics](statistics.md#o-statistics))

The tab of the page you're on is marked and isn't a link. On a page that belongs to a tab, the tab
is marked too and is a link back to the tab's page: from the preview of a change of the round's
files, for example, **File rules** opens the round's **File rules**. The browser's tab names the page and the
round, for example "Matching files: round 3" or "File rules: round 3". Admins and root get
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
**Organizers:** the menu on a round's pages has three tabs. **File rules** shows the round's rules
read only (see [File rules, read](#o-round-info)). **Matching files** shows the round's files, and
**Statistics** the jurors' progress. You get no **Jurors and voting** tab and no Start or Stop: those
are the admins'. While a round is being set up, **File rules** and **Matching files** are numbered 1
and 2, and step 3, **Jurors and voting**, is text, not a link: the contest's admins choose the jurors.

<a id="o-round-info"></a>
## File rules, read

Organizers, and anyone else who sees a round's results but doesn't administer it, read the round's
**File rules** with **File rules** in the [round's menu](#o-round-menu): the same page and the same
sections as the admins' form, each read only, with nothing to press. The contest's admins and root
get the round's form there instead (see [Changing a round](round-create.md#a-edit-round)).

At the top are the row of rounds, the round's [header and menu](#a-round-menu) (its name, its state,
for example **Active**, or for a round being set up its step) and the line **Which files this round
takes**. Then the sections:

- **Name and track:** its **Name** and **Track label** (or **Automatic** and the track's name).
- **Which files:** the **File source** (a link to the round's **Matching files**, as on the rounds
  list), the previous rounds and their vote filters (only for a round made from earlier rounds),
  the filters (**No filtering** when there is none), **Leave out files in rounds** and the **Upload
  dates**, and for a file list or a Commons category **Also add these files to the contest's files**.
  The previous rounds and the rounds left out open their own **File rules**.
- **Conflicts of interest:** **Leave out conflicts of interest**, then the number of the round's
  disqualified files and **Matching files: conflicts of interest of this round**, both opening the
  Disqualified tab of **Matching files**, which gives each reason.

<img src="images/organizer-round-rules.png" alt="A round's File rules for an organizer: the row of rounds, the round's header with File rules marked, and the sections Name and track, Which files and Conflicts of interest, read only" width="1280">

The round's other settings are on its other tabs:

- the **Directions for jurors**, the **Coordinator note** and the **Deadline**: on its
  [Statistics](statistics.md#o-statistics) and its **Matching files**, under the header;
- the rating: the rating type, and for a rated round the worst mark and the criteria, in a line on
  its **Statistics** (the file score is the line under the jurors' table); admins change it on
  [Jurors and voting](round-jurors.md#a-rating-type);
- how many jurors the round has and its **Jurors per file**: on its **Statistics**, once its jurors
  are chosen (before the round is given out, a line with both; after, the jurors' table and the
  jurors per file);
- how many files it has: the counts on the tabs of its **Matching files**;
- for a round frozen by another round's job, or left frozen after one, whether it is **Active** or
  **Inactive**: in the header's state.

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

An admin or root who judges an open round still administers it like one who doesn't: they change its
files, its jurors per file and its rating, disqualify and requalify its files, see, cancel and retry
those jobs, and read the round's change log on **Statistics**. Only the votes stay hidden from them.
An organizer who judges the round gets nothing more.

If an admin who is a juror of a round stops it, starts it again, or closes it by creating the next
round from it, the round's **Statistics** page lists it under "Changed by a juror of this round",
with who did it and when (in Coordinated Universal Time, UTC), newest first. Everyone who sees the
page's full view sees the list, and an admin or root who judges the open round too; an organizer who
judges it doesn't while it is open. The same done by an admin who doesn't judge the round isn't listed.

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
