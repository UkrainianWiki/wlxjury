<a id="a-root"></a>
# What only root can do

Root is the tool's own administrator account, not a role in a contest. Only root can:

- Create contests, and import them from a Commons list, on **Contests**, and change a contest's
  settings there. A contest added there records who added it and when (the **Created** column).
  Adding a contest with the name, year and country of an existing one is allowed, with a warning.
- Manage **series admins** (see [Managing series admins](#a-root-series-admins)).
- <a id="a-manage-series"></a>Manage **series** on **Series** (the **Manage series** link beside the **Series** menu on **Contests**):
  - **create** a series with its name, type (`wlm`, `wle`, or the word after "Wiki Loves" in
    lower case, such as `folklore`; empty for any type), country and campaign; <a id="a-series-rename"></a>**rename** it
    (two live series can't share a name); <a id="a-series-retire"></a>**retire** it
    (its contests stay live and show under **Other contests**; nothing new goes into it) and
    un-retire it;
  - **assign contests in bulk**: see [Assigning contests to series in bulk](#a-series-assign);
  - <a id="a-contest-series"></a>**one contest at a time:** the contest's **Series and status** page (the **Series** column on
    **Contests**) assigns it, moves it to another series or takes it out. A series holds one live
    contest per year, and a contest the tool reads as of another type or country than the series is
    refused. A contest whose type or country it can't read ("USA", a name in another language) may
    be assigned, and its change log says so. The page shows the reuse check and the change log;
  - <a id="a-reuse-check"></a>the **reuse check** looks for signs that a contest was reused for another year or country:
    - an import source or files source naming another contest;
    - a round filtered by another contest's category;
    - a round with at least 5 files, and at least 2% of its files, in another contest's or
      country's categories;
    - rounds of several countries in a national contest.

    The check also shows rounds created far apart in time, but doesn't count that as a sign by
    itself. Such a contest is never proposed for a series. On **Contests** the **Reused** badge
    reads the sources and rounds only, not the rounds' files: the contest's **Series and status**
    page shows every sign.
- <a id="a-contest-retire"></a>**Retire a contest**, and un-retire it, on its **Series and status** page. Its members can't
  open it any more, and menus and lists leave it out (**Status** on **Contests** shows the retired
  ones). Its data stays; root still opens and can change it. Its admins can no longer manage
  accounts through it, and you can't add its people to another contest from it. A retired contest
  doesn't count as its series' contest of that year, and can't be un-retired while another live
  contest of the series has that year.

  A contest can't be retired while it has a round open or paused (stop the round first), a round
  being created or reviewed, or a round whose creation failed (finish or cancel it on the Rounds
  page).
- On **Contests**, the **Series** menu lists the contests of one series or of none, and **Status**
  the live (the default), retired or all contests.
- See **Users** across all contests (see [Users across all contests](#a-root-users)).
- <a id="a-make-root"></a>Make an account root: tick **Root (every contest)** on its **Edit user** page. An account that
  has a password but no verified email can't be made root; an invitee who hasn't set a password
  yet can. A new account can't be made root when it is added: add the person, and tick it once
  they have accepted the invitation. Root can't untick **Root (every contest)** on their own
  account, and the last root can't be taken away. Change **Root (every contest)** and the email in
  separate saves. Changing the person's role in a contest leaves root as it is.
  <!-- not offered yet (built, providers not set up): who else can't be made root.
  Nor can an account that has only signed in with Google or Wikimedia be made root while its email is
  not verified: mail the person a link and let them accept it first. An account without an email needs a
  verified wiki account instead.
  -->

  <img src="images/admin-user-edit-root.png" alt="The checkbox Root (every contest) on the Edit user page, above the role and its help" width="426">

- Edit an account that is in contests the admin doesn't administer, its email included (at
  once, as an admin does, see [Changing a person's account](editing-people.md#a-edit-person)).
- Send **Reset password** links and use **End sessions** on any account, and see and revoke
  any account's API tokens.
- See the [possible duplicate accounts](editing-people.md#a-duplicates) of every contest and outside them, keep
  any of them separate, and [join](editing-people.md#a-join) any two accounts (also an admin account, or one in no
  contest).
- Run **Repair every round's file list**, on the rounds list: it checks that every round's list of
  files matches its votes, and repairs any mismatch. **Repair the round's file list**, on a round's
  [**Matching files**](round-review.md#a-review-repair) (its first tab), does it for that round (an admin whose round's counts look
  wrong asks root to run it). See [Repairing a round's file list](round-create.md#a-image-check).
- Run **Normalize stored authors**, on the rounds list: see [Normalizing stored
  authors](#a-normalize-authors).
- Run **Check first uploads**, on the rounds list: see [Checking first uploads](#a-first-uploads).
- **Release** a round that the rounds list flags as left inactive after a job (a distribution, or
  adding a juror) ended without cleaning up. Release makes it active again if it was before. The
  [round's header](rounds.md#a-round-menu) has the same **Release**.
  **Repair every round's file list** lists such rounds too.
- See the state of passwords in the whole installation, on **Passwords** in the pages menu: see
  [Passwords in the whole installation](#a-installation-passwords).
- Work in any contest without being a member of it.

The first root account is made when the tool is first set up; that is in the [deployment
guide](../deployment.md).

<a id="a-root-series-admins"></a>
## Managing series admins

On a series' page under **Series**, root sees its series admins as a tree of who added whom
(what a series admin can do is in [Series admins](contest.md#a-series-admins)). Each has:

- **Revoke**: tick **Also revoke the grants this admin added** to remove the whole branch;
- its **start year**: you can change it. The year the tool would pick now is shown under it,
  which helps after joining accounts.

Add a series admin on the series page (**Add series admins on the series page**). A grant root
revoked can be given again by root only.

**Series** lists, per series, the series admins added in the last 24 hours, and on top those that
series admins added in the last 30 days.

When root un-retires a series, its series admins come back marked **to confirm**: they have no
access until root presses **Confirm** beside each. A series admin added by another unconfirmed
series admin waits until that one is confirmed.

<a id="a-series-assign"></a>
## Assigning contests to series in bulk

**Assignment proposals** groups the live contests in no series by type and country across years,
and offers an existing series of that type and country first. A type the tool doesn't know
otherwise ("Wiki Loves Folklore") groups by the word after "Wiki Loves". The page reads every
unassigned contest's rounds and files, so it takes a few seconds.

1. Tick the proposals to assign, and untick contests to leave out.
2. Confirm. One confirmation is one **batch**, all or nothing: if the proposals changed since the
   page was shown (a contest assigned, retired or flagged meanwhile), nothing is assigned and the
   page says to look again.

**Undo batch** on the Series page takes the batch's contests out of their series again, except
those changed since (they are listed). A series the batch created stays, empty: retire it if it
isn't wanted.

The proposals leave out, with why:

- a name of no contest type;
- an unusual country;
- two live contests of one type, country and year;
- a year the series already has;
- a contest the [reuse check](#a-reuse-check) flags, with the kinds of signs it found.

<a id="a-root-users"></a>
## Users across all contests

Root sees **Users** across all contests, every account by default.

The **Type**, **Country**, **Year** and **Role** menus in the top bar narrow the list to the
accounts that are an **Admin**, an **Organizer** or a **Juror** (or any of these, with **All**) of
a contest of that type, country and year. The role must be in that same contest: an admin of a
2024 contest who is a juror in 2025 isn't listed for Admin in 2025. A membership with **No role**,
or with Board, Audit committee or Staff, doesn't count for these menus.

Each menu item shows how many accounts it lists, given the other menus' choices. The menus are
links, so you can bookmark a filtered list or share it with another root.

With every menu on **All** the page also lists the accounts in no contest. Root accounts are
listed only under **All**, unless they are also a member of a contest with a role there: root is
not a role of a contest.

<a id="a-installation-mail"></a>
## An installation that sends no email

Operators can switch all email off (`wlxjury.auth.mail`, see the [deployment guide](../deployment.md#mail)). [What
changes for admins](invitations.md#a-no-email) is the same for root, and besides:

- Only root can create a link for a person who is in contests of different admins, or for another admin who already signs in:
  the contest's admins are told to ask you.
- **Reset password** is not offered: create a link to share on the person's edit page.
- No link proves an email address, and one you share takes the proof away from an address that had it. So only an
  account that is verified still, or one without a password that nobody has ever signed in to, can be [made
  root](#a-make-root): tick **Root (every contest)** before you set a password or the person first signs in, then
  create a link to share on their edit page.
- You can't change your own email address: another root can.

<a id="a-installation-passwords"></a>
## Passwords in the whole installation

**Passwords**, in the pages menu outside a contest, shows whether passwords are switched on for the
installation. This page only shows it: operators change the setting `wlxjury.auth.passwords` in the server's
configuration, with a restart (see the [deployment guide](../deployment.md#passwords)). Switched off,
nobody can use a password, root included, whatever the contests' own switches say.

It shows how many accounts have no way to sign in without a password. Counted are root accounts, series
admins and the active members of any contest, retired ones too. An account that is none of these isn't counted.
Below it are the contests, each with its own switch, the number of its active members left without a way to sign in, and
a link to its page (see [Switching passwords off for a contest](signing-in.md#a-contest-passwords)).

Before the operators switch passwords off, link Google or Wikimedia on your own profile, and get the
number close to zero.

<a id="a-normalize-authors"></a>
## Normalizing stored authors

Files imported by older versions of the tool may keep their author as wiki markup, such as
`[[User:Example_Photographer|Example]]` or a photographer's credit template like
`{{ExamplePhotographerPhotos}}`. Files imported now keep the author's Commons account. The tool
shows these old authors as their account.

Conflict-of-interest checks use the stored author, so they miss such files until their authors
are normalized. A file deleted on Commons can't be imported again, so only this button can fix
its author.

**Normalize stored authors**, on the rounds list (root only), does it for the files of every
contest, as a background job:

- A link to a user page gives that account: `[[User:Example_Photographer|Example]]` becomes
  `Example Photographer`.
- A credit template gives the account its page links to. A template that links to nobody gives
  the file's original uploader, as an import does. If that file was deleted on Commons or uploaded
  by a bot, it gets no author.
- An unknown author (`{{Unknown|author}}`) becomes no author.
- An account that an old import stored as question marks (`[[User:???????? ????????|…]]`, its
  letters lost) is read again from the file's page on Commons. If Commons names no author for it
  (a file deleted there), it is left as it is.

The job shows its progress under the buttons, with **Cancel**, and **Retry** if it fails. When
it is done, the line shows how many:

- authors it changed;
- files got the uploader;
- files were left without an author;
- question-mark accounts it restored from Commons, or left as they were;
- files were skipped because an import changed them meanwhile.

It can be run again: a second run changes nothing, apart from reading again any question-mark
accounts Commons could not restore (it reports them as left again).

After the job finishes, files whose author is a contest member are found as conflicts of interest
on the round's **File rules** and on the Disqualified tab of each round's **Matching files**.
Rounds already distributed keep their files: to leave the new conflicts out of a round, open or
stopped, disqualify them on that [tab](conflicts.md#o-conflicts-page).

<a id="a-first-uploads"></a>
## Checking first uploads

The tool records when each file was first uploaded to Commons and who uploaded it: the oldest
version's upload time and uploader, which may differ from the credited author. A later overwrite
of the file doesn't change them. An import, a file list round and **Add files** record them for
the files they bring, when Commons answers. A file Commons gives no upload history for (deleted
there meanwhile, or a request that failed) is left **not checked**, never recorded as unknown, and
the tool asks Commons for it again later. An import's job line counts such files as "first uploads
not checked".

**Check first uploads**, on the rounds list (root only), asks Commons for every stored file not
checked yet and not marked deleted on Commons, in all contests, as a background job: about one
request per 50 files, one job at a time.

The job shows its progress under the buttons, with **Cancel**, and **Retry** if it fails: a step
whose request Commons doesn't answer stops the job, and Retry goes on from where it stopped. Files
Commons answers no history for are counted as "not answered by Commons" and stay not checked; a
later run asks them again.

When it is done, the line shows:

- for how many stored files the first upload time is known;
- for how many Commons gave a history without a time (unknown);
- how many are still not checked.

A file already checked is never changed by a later run.

A round can take or leave out files by their first upload time: see [Upload
dates](round-files.md#a-upload-dates).

<a id="a-trials"></a>
## Trying a change before jurors see it

Some changes are tried by root on real rounds before anyone else sees them. Root switches each one on or off for
its own account only, in the **Loading files** menu before the pager of a gallery, under **Trials (root only)**; the
switch shows whether it is on. Nobody else sees the switch or the change, and switching it changes nothing for
other accounts.

- **Show earlier files**: with **Continuous** loading (see [Pages or continuous
  loading](juror-gallery.md#j-tile-loading)), a list that opens in the middle (a reload, Back, a bookmark, or
  **Continue with the next files**) has **Show earlier files** above the files in place of **Earlier files**. It
  adds the files before them above, a screen at a time, and the files you are looking at stay where they are: scroll
  up to see the new ones. A line under the files says how many were added. Earlier files never load by themselves.
  Past a few hundred files, the last ones make room for them, and the button under the files says **Continue with
  the next files**. The pager's previous and next buttons then lead to the pages around the files at the top of the
  window. Jurors and organisers don't see it yet: their lists keep **Earlier files**, which opens the page before.
- **Windowing far files**: with **Continuous** loading, rows of files far above or below the window are taken off
  the page and put back as you scroll near them, so that a long list stays light for the browser. What you see does
  not change, and the pager's range still counts every file loaded. While rows are off the page, the browser's find in
  page does not find their files, and a screen reader does not reach them by reading the page or its list of links;
  each file still says its number in the list. **Tab** goes on file by file. It works with **Show earlier files** on
  or off. Jurors and organisers don't see it.
