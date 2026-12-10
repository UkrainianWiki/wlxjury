# What's new in version 26.12

This page lists the changes you notice in WLX Jury in versions 26.12.1 to 26.12.3, of December
2026. Nobody announced the changes made in November after version 26.11, so they are here too,
in [Later in November](#w-11-later). The changes up to version 26.11 are in [What's new in 2026
(up to version 26.11)](whats-new-26.11.md). Where the guide explains a change, its item links
to that part. The page leaves out changes that only developers or operators see.

<a id="w-12"></a>
## New in version 26.12

The changes in versions 26.12.1 to 26.12.3, grouped by who notices them.

<a id="w-12-jurors"></a>
### For jurors

- **Directions and a deadline for a round**: when the contest's admins wrote directions for a
  round or gave it a deadline, the top bar of its gallery and large view has a **Directions**
  button. A dot on the button means there is something you haven't opened yet. See [The round's
  directions and deadline](juror-gallery.md#j-round-directions).
- **A round's rating can change before the first vote**: until you vote in the round, its
  gallery says what the rating is now, what it was and when it changed. The tool doesn't save a
  vote from a page that still shows the old rating, and the page asks you to reload it. See
  [When a round's rating changes](juror-rounds.md#j-rating-changed).
- **A round paused while its files change**: the round stays in your menu, and its pages say
  that the admins are updating its files. The tool refuses a vote cast just as the round pauses:
  reload the page and vote again. See [Rounds you don't see](juror-rounds.md#j-round-paused).
- **Help**: the question-mark icon in the gallery's top bar opens the juror guide. See [The top
  bar](juror-gallery.md#j-top-bar).

<a id="w-12-organizers"></a>
### For organizers

- **Help icons**: the admins' and organizers' pages have a question-mark icon beside each page's
  name and each setting. It opens the paragraph of this guide about exactly that page or
  setting, in a new tab. See [Help in the tool](README.md#help-in-the-tool).
- **File rules, read**: all of a round's settings on one page, its **File rules**, read only, with
  the number of files the round has. See [File rules, read](rounds.md#o-round-info).
- **A round's header and menu**: a round's pages (**File rules**, **Matching files**,
  **Statistics** and the preview of a change of its files)
  start with the round's name and its state in one line, then a menu of the round's pages: **File
  rules**, **Matching files** and **Statistics**. While a round is being
  set up, the menu numbers its steps. See [A round's header and menu](rounds.md#o-round-menu).
- **The rounds as tabs**: a round's statistics and the authors list show the contest's rounds
  as compact tabs, grouped by track where the contest has tracks. **Group by track** in the
  **Order** menu turns the groups off and on. See [The round tabs](tracks.md#a-track-tabs).
- **More in a round's changes**: the list at the bottom of a round's statistics had the saved
  settings. It now also has:
  - the start and the end of a distribution;
  - a change of the round's files;
  - a juror added, paused or resumed, and a juror's files reassigned;
  - a change of the rating.

  See [Changes to a round](statistics.md#o-round-changes).
- **The round's files as CSV**: a download with each file's page id, its source and whether it
  is disqualified. See [The round's files as CSV](results.md#o-round-entries).
- **Matching files, one page with its tabs**: a round's disqualified files and its conflicts of
  interest are on the **Disqualified** tab of its **Matching files**, which lists every
  disqualified file of the round, whatever the reason; each file's name opens its large view. A
  file list's lines are its **List lines** tab. The round's source line (**Source:** on the Rounds
  page, the round form and a preview, the **File source** row of **File rules**) opens **Matching
  files** for every source: its **List lines** tab for a file list or a Commons category. See [The Disqualified tab of
  Matching files](conflicts.md#o-conflicts-page) and [a file list's
  lines](round-files.md#a-file-list-lines).

<a id="w-12-admins"></a>
### For admins

Setting up a round:

- **A new round in three numbered steps**: 1 **File rules**, 2 **Matching files**, 3 **Jurors
  and voting**, the first three tabs of the round's menu. Each step's page has only that step's
  settings, and the rounds list and the round's header say which step a round waits at. See
  [Creating a round](round-create.md#a-setup-steps).
- **A choice of the file source**: the contest's files, a Commons category, a list of file
  names, or the previous rounds. A Commons category and a file list can also bring files that
  aren't among the contest's files. See [Choosing the file source](round-files.md#a-file-source).
- **A file list as a CSV file**: upload the list instead of typing it. The page checks each
  line, says why a file isn't eligible and counts such files by reason. You can download the
  lines as CSV. See [the file list](round-files.md#a-file-list), [uploading
  it](round-files.md#a-file-list-csv) and [the reasons](round-files.md#a-file-list-reasons).
- **Also add these files to the contest's files**: a round setting that decides whether the
  files a round takes from outside the contest's files become the contest's too. See [where the
  files go](round-files.md#a-files-to-contest).
- **One control for the top files of the previous rounds**: it lists every cut that doesn't
  split a tie, the candidate cuts first, each with its reason. The list loads when you choose a
  previous round, and you can search it. See [The top files (the
  cut)](round-files.md#a-top-files).
- **Upload dates**: a contest has an upload period with a timezone. A round can take only the
  files first uploaded within it, or within dates of its own, and counts early, late and unknown
  uploads apart. See [The upload period](contest-files.md#a-upload-period) and [Taking files by
  upload date](round-files.md#a-upload-dates).
- **Directions, a coordinator note and a deadline**: three texts of a round. You set them with
  the round's jurors and can change them while the jurors vote. See [Directions, coordinator
  note and deadline](round-create.md#a-round-details).
- **The vote type and the highest rate**: two settings, **Vote type** (**Comments only**,
  **Yes/No**, **Rating**) and **Highest rate**, instead of one long list. See [The vote type and
  the highest rate](round-jurors.md#a-rating-type).
- **A round form that keeps your edits**: with unsaved edits, your browser warns you before
  you reload or leave the form; choosing to leave drops them. Where the browser didn't warn you,
  the form brings your edits back when you return to it in the same tab. **Reset form** drops
  them. A setting that can no longer change is greyed out and says why. See [Creating a
  round](round-create.md#a-create-round).

Running a round:

- **The Jurors and voting page**: one page for a round's jury for its whole life. There you add
  a juror, reassign a juror's unrated files, pause and resume a juror, change the jurors per
  file, and edit the texts for jurors and the rating. Each change opens as a section of the page
  with its preview. See [The Jurors and voting page](round-jurors.md#a-jurors-and-voting).
- **The jurors per file of a round given out**: change it with a preview of the files, tasks
  and scores it affects. See [Changing the jurors per
  file](round-jurors.md#a-jurors-per-file).
- **The rating until the first vote**: you can change a round's vote type and highest rate
  after the round is given out, until a juror casts the first vote. The tool tells the jurors.
  Other things lock the rating too, for example a later round that takes the round's files: the
  linked section lists them. See [The vote type and the highest
  rate](round-jurors.md#a-rating-type).
- **Changing the files of a running round**: **Which files** on a distributed round's **File
  rules** previews a change of its files and applies it. You choose whether the voted files that
  no longer match stay or are disqualified. See [Changing the files of a running
  round](round-files-running.md#a-edit-source).
- **The upload dates of a running round**: **Which files** changes them too. The preview lists the
  files outside the new dates on a tab of their own before the change takes them out. See
  [Changing the upload dates](round-files-running.md#a-edit-upload-dates).
- **A new round takes the contest's upload dates**: where the contest has an upload period, a new
  round's **Upload dates** start at **Use contest upload dates**. See [Taking files by upload
  date](round-files.md#a-upload-dates).
- **No own files for a juror**: the tool gives no juror a file of their own, also when you add
  a juror or reassign a juror's files. See [Reassigning a juror's unrated
  files](round-jurors.md#a-reassign-juror).
- **The rounds list**: **Add round** at the top. Each round's name is a link: to its
  **Statistics**, or, while the round is being set up, to the page of its next step. Beside the name,
  one button opens the menu of the round's tabs, the same four as on its pages. A round being set up
  shows its next step as **Next: matching files**, **Next: file rules** or **Next: jurors and
  voting**. See [The rounds list](rounds.md#a-rounds-list).
- **A round's header and menu**: as for organizers, also on the round form, **Jurors and
  voting** and the preview of a change of a running round's files, with all four tabs:
  **File rules** (the round form), **Matching files**, **Jurors and voting** and **Statistics**.
  The header of the four tabs' pages has the round's **Start** or **Stop**. See [A round's header and menu](rounds.md#a-round-menu).
- **Start and Stop while a job runs**: the tool records a **Start** or **Stop** pressed while
  a job changes the round's files, and applies it when the job ends. See [Starting and stopping
  a round](rounds.md#a-start-stop).

People:

- **Invitations and password links in one list**: under the users table, with each person's
  latest invitation and latest **New password** link. See [The invitations and password links
  list](invitations.md#a-pending).

Root:

- **First uploads**: the tool records when each file was first uploaded to Commons and by
  whom; root can check older files. See [Checking first uploads](root.md#a-first-uploads).
- **Repairing a round's file list**: root does it from the round's **Matching files**, under the
  files of its first tab. See [Repairing a round's file list](round-create.md#a-image-check).

<a id="w-12-changed"></a>
### Changes to be aware of in 26.12

- **An admin who judges an open round administers it**: an admin or root who is a juror of an open
  round changes its files, its jurors per file and its rating, disqualifies and requalifies its
  files, sees, cancels and retries those jobs, and reads its change log on **Statistics**, like an
  admin who doesn't judge it. They still see only their own votes in it. See [What jurors
  see](rounds.md#a-what-jurors-see).
- **A page left open during the update to 26.12.3**: the tool doesn't save votes from it until
  you reload it. The gallery says "This round doesn't take that rate. Reload the page and vote
  again."; the large view shows the same file again and says the page was out of date. See
  [When a round's rating changes](juror-rounds.md#j-rating-changed).
- **A round given out**: its jurors, its texts for jurors and its rating are no longer on the
  round form. They are on **Jurors and voting**, and the round form has a line that links it.
  See [The Jurors and voting page](round-jurors.md#a-jurors-and-voting).
- **The rating's lock**: distributing a round used to lock its rating. Now the first cast vote
  locks it. See [The vote type and the highest rate](round-jurors.md#a-rating-type).
- **Pause and Resume for a juror**: a juror is paused and resumed, not stopped and started;
  **Start** and **Stop** are only for a round. See [Pausing a
  juror](round-jurors.md#a-pause-juror).
- **The top files of the previous rounds**: the box **Number of top files** and the field
  **Average file rating is at least** are gone. The cut control replaces both. See [The top
  files (the cut)](round-files.md#a-top-files).
- **Names of pages**: a round's review page is **Matching files**, its form **File rules**, and a
  new round's form **Add round**; the
  pages say "files" where they said "images". See [A round's header and menu](rounds.md#a-round-menu).
- **The rounds list's row**: the **Actions** column is gone. A round's name opens its
  **Statistics**, or the page of its next step while it is being set up, and the button beside the
  name opens the menu of its tabs. **Check the files** is **Next: matching files**, and **Edit round
  N** for a re-apply that didn't finish is **Next: file rules**. See [The rounds
  list](rounds.md#a-rounds-list).
- **The round's pages and their menu**: the round form, **Matching files**, **Jurors and voting**
  and **Statistics** lost their own headings and their links to each other, and the setup's step
  bar is gone. The round's header and menu replace them. **Start** and **Stop**
  are also in the round's header, besides the rounds list. See [A round's header and
  menu](rounds.md#a-round-menu).
- **Disqualified files and a file list's lines, tabs of Matching files**: the round's Disqualified
  files page is now the **Disqualified** tab of its **Matching files**, and a file list's page of
  lines its **List lines** tab; old links to the two pages open the tabs. The Disqualified files page's own
  **Stop the round** is gone. Disqualifying and requalifying now work on an open round too, and run as a job, any
  number of files: the tool pauses an open round for its jurors meanwhile and opens it again, and the round form's
  **Leave out conflicts of interest** disqualifies on an open round as on a stopped one, also for an admin or root
  who is a juror of the open round. The tab lists the people whose
  files are conflicts of interest, and **Disqualify the files of the ticked people** takes all of their files; its
  lists are 100 files to a page, and **Requalify the N files whose conflict has ended** takes those on every page. The
  tab shows the job's progress, with **Cancel** and **Retry**. See [Disqualifying and requalifying](conflicts.md#a-disqualify).
- **The "thumbnail urls" links**: they and their lists are gone. Nothing needs them.
- **Repairing a round's file list**: admins no longer have the repair button on the round
  form; root has it, on the round's **Matching files**. See [Repairing a round's file
  list](round-create.md#a-image-check).

<a id="w-11-later"></a>
## Later in November

The changes in versions 26.11.1 to 26.11.17.2, released in November 2026 after version 26.11,
grouped by who notices them.

<a id="w-11-everyone"></a>
### For everyone, later in November

- **A new look**: the tool uses the Wikimedia Codex design, with a **WLX Jury** wordmark on the
  sign-in and other signed-out pages. The top bar stays in view on desktop.
- **Vote colours**: dark green and red, after the Wiki Loves Monuments logo, softer in the dark
  theme.
- **Links that leave the tool**: they open in a new tab and show their site: Commons,
  Wikipedia, Wikidata.
- **Your account in the user menu**: it starts with your name, wiki login, email and role.
- **Access denied in another contest**: the page lists your contests and your role in each.
  See ["Access denied" and its reference](troubleshooting.md#j-access-denied).

<a id="w-11-jurors"></a>
### For jurors, later in November

- **✓ and ✗ for yes/no votes**: the same vote buttons on the gallery's tiles and in the large
  view. The large view always shows both; clicking the pressed one takes your vote back. See
  [Voting in the large view](juror-large-view.md#j-vote-large-view).
- **Sorting by vote time**: sort your gallery by when you voted; the tiles show the times. See
  [Sorting your files](juror-gallery.md#j-sorting).
- **Comments**: a tile shows how many comments its file has, **Only with comments** shows only
  those files, and a list shows the files with the newest comments first. See [Files with
  comments](juror-gallery.md#j-comments-menu).
- **A monument's page**: its row of the Wikipedia list, its Commons category and its Wikidata
  item, and your files of that monument. See [The monument's
  page](juror-large-view.md#j-monument-page) and [One monument's
  files](juror-gallery.md#j-monument-files).
- **A round you can't open**: a page says why. See [Rounds you don't
  see](juror-rounds.md#j-hidden-rounds).
- **The round's type as an icon**: before the round's name, also in the round menu. See [Kinds
  of rounds](juror-rounds.md#j-round-kinds).
- **A faster large view**: it loads the next file's photo ahead of time.

<a id="w-11-organizers"></a>
### For organizers, later in November

- **Authors**: admins and organizers see who took a file, with links to the author's files and
  Commons page. An authors list for the contest and for a round has file counts and vote
  results. See [Who took a file: authors](monuments-authors.md#o-authors) and [The authors
  list](monuments-authors.md#o-authors-list).
- **A comments report**: all comments of a round, the latest first, for one person if you
  choose, with a CSV export. See [Comments report](comments.md#o-comments-report) and [One
  person's comments](comments.md#o-comments-by-person).
- **One juror's votes**: read only, on the tiles and in the large view, with the juror's name
  and the time of each vote. See [Reading the results](results.md#o-results).
- **Finding a round**: the rounds list and the statistics page filter the rounds by status and
  type and sort them. See [The row of rounds](statistics.md#o-round-row).
- **Tracks**: in a contest whose rounds run side by side (Main, Quality, a nomination, a
  region), the rounds list shows each round's track as a coloured chip, and the statistics show
  a coloured badge before each group of rounds on one track. Both have a **Track** menu. See
  [Tracks of rounds](statistics.md#o-round-tracks) and [The chip and the Track
  menu](tracks.md#a-track-chips).
- **Where a round's files came from**: a round's statistics and review pages link the rounds it
  was created from and the rounds created from it.
- **Changes to a round**: saving a round's settings records who changed what, with the old and
  new values, at the bottom of the round's statistics. See [Changes to a
  round](statistics.md#o-round-changes).
- **Round lists by monument or author**: filter a round's files to one monument, or to one
  author. See [A monument's page](monuments-authors.md#o-monuments) and [Who took a file:
  authors](monuments-authors.md#o-authors).

<a id="w-11-admins"></a>
### For admins, later in November

- **Checking a round's files before the jurors get them**: a new round first finds its files,
  and you check them on its review page. The jurors get nothing until you choose them and
  distribute the files. See [Reviewing a round's files](round-review.md#a-review).
- **Adding a juror to a running or stopped round**: the juror gets a fair share of the unrated
  files. See [Adding a juror to a round](round-jurors.md#a-add-juror).
- **Reassigning a juror's unrated files**: they go to the other jurors of the round. Files that
  can't move wait for a juror, and you can give them out later. See [Reassigning a juror's
  unrated files](round-jurors.md#a-reassign-juror).
- **A track label**: name a round's track yourself on its form. See [The track
  label](tracks.md#a-track-label).
- **Adding people**: find an existing account and add it to the contest, or add people from
  another of your contests. The tool sends an invitation email only if you tick its box. See
  [Finding an existing account](people.md#a-find-account) and [Adding people from another of
  your contests](people.md#a-add-from-contest).
- **A wiki account nobody verified**: add a juror by it after confirming it is the right
  person. See [A wiki account nobody verified](people.md#a-wiki-confirm).
- **Changing a person's email at once**: the person keeps their password. See [Changing a
  person's account](editing-people.md#a-edit-person).
- **Account changes**: a log of who changed which account. See [Account
  changes](editing-people.md#a-account-changes).
- **Duplicate accounts**: a report of possible duplicates, with **Keep separate**, and joining
  two accounts into one. See [Possible duplicate accounts](editing-people.md#a-duplicates) and
  [Joining two accounts](editing-people.md#a-join).
- **Imports that check their source**: the import form warns when the source doesn't match the
  contest, and the tool checks the source on Commons before the import starts. You can paste a
  category name with `[[ ]]`. See [Importing the contest's
  files](contest-files.md#a-import-files).
- **A contest health report**: for the contest's admins and root. See [The contest health
  report](contest-files.md#a-contest-health).
- **A warning when no juror can vote**: shown for an open round.

<a id="w-11-root"></a>
### For root, later in November

- **Series**: the contests of one kind, one per year, tied together. A page creates, renames
  and retires series and assigns contests to them in bulk, and the contest menu groups contests
  by series and year. See [Series](contest.md#a-series) and [Assigning contests to series in
  bulk](root.md#a-series-assign).
- **Series admins**: root grants them, and a series admin can add more. See [Series
  admins](contest.md#a-series-admins).
- **Retired contests**: a retired contest opens nothing and leaves the menus and lists. See
  [What only root can do](root.md#a-contest-retire).
- **Contests and users pages**: menus to filter by type, country, year, series, status and
  role. See [Users across all contests](root.md#a-root-users).
- **API tokens**: read-only tokens for the tool's API. See [API
  tokens](signing-in.md#a-api-tokens).

<a id="w-11-changed"></a>
### Changes to be aware of from November

- **Jurors after the files**: the form of a new round has no jurors. You choose them on the
  jurors form, after you check the round's files. See [Choosing the
  jurors](round-jurors.md#a-round-jurors).
- **Own votes only in an open round**: a juror of an open round sees only their own votes in
  it, whatever their role in the contest. See [Your own votes
  only](juror-visibility.md#j-own-votes).
- **No email unless you tick the box**: adding an account sends none by itself. See [Adding a
  person](people.md#a-add-person).
- **Comments on a stopped round's files**: the tool refuses them for admins and organizers too.
- **Saved links with `track=`**: the names of tracks changed in version 26.11.17.1, so an older
  link with a track in it shows all tracks. See [The chip and the Track
  menu](tracks.md#a-track-chips).
