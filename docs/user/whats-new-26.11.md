# What's new in 2026 (up to version 26.11)

This page lists the changes you notice in WLX Jury in 2026, up to version 26.11. Earlier
changes of the year were never announced, so they are here too, in [Earlier in
2026](#w-earlier). Each item links to the part of the guide that explains it. Changes that only
developers or operators see are not listed.

<a id="w-earlier"></a>
## Earlier in 2026

The changes released before version 26.11, grouped by who notices them.

### For everyone, earlier

- **One account for several contests**: you have one account. It can belong to any number of
  contests, with a role in each, and you switch between them with the contest menu in the top
  bar. See [Taking part in several contests](juror-rounds.md#j-several-contests).
- **Clear access-denied pages**: they give a reference you can quote when you ask for help. See
  ["Access denied" and its reference](troubleshooting.md#j-access-denied).
- **Faster pages**: galleries and region statistics load faster, and the galleries keep your
  place and a stable order.

### For jurors, earlier

- **Your own votes only**: you don't see other jurors' votes; they are for the organizers. See
  [Your own votes only](juror-visibility.md#j-own-votes).
- **Regions**: Wiki Loves Earth regions in the region menu, and the number of files in each
  region. See [Regions](juror-gallery.md#j-regions).
- **Deleted and renamed files**: a file deleted on Commons is hidden, and a renamed one shows
  under its new name. See [Deleted or missing files](juror-gallery.md#j-missing-files).

### For organizers, earlier

- **The contest's files as a gallery**: the contest's files page has regions and a large view.
  See [The contest's files](contest-files.md#o-contest-files).
- **Deleted on Commons**: a tab of the contest's files page. See [The contest's
  files](contest-files.md#o-contest-files).

### For admins, earlier

- **Rounds prepared in the background**: creating a round, and **Distribute new files**, run in
  the background, with a progress line and **Cancel** and **Retry** buttons. A round being
  created stays hidden from jurors until it is ready. See [The life of a
  round](rounds.md#a-stages) and [Distributing new
  files](round-files-running.md#a-distribute-new-files).
- **Import files** and **Update monuments** also run in the background. See [Importing the
  contest's files](contest-files.md#a-import-files).
- **One round per Save**: pressing **Save** twice no longer creates two rounds.
- **New filters on the round form**:
  - special nominations;
  - Wiki Loves Earth regions;
  - category filters: only the files in a category, leaving a category's files out, and, under
    **More category options**, files in both or in either of two categories.

  See [Choosing the round's files](round-files.md#a-choose-files).
- **Adding files by name**: add files to a round from a pasted list. See [Adding files by
  name](round-files.md#a-add-files).
- **Conflicts of interest**: a round can leave out files by the contest's members, with a count
  on the round form. See [Leaving conflicts of interest out of a
  round](conflicts.md#a-leave-out-conflicts).
- **A local image cache**: where the operators have set it up, admins can use **Download images
  locally**. See [Importing the contest's files](contest-files.md#a-import-files).

## New in version 26.11

The changes in version 26.11, grouped by who notices them.

<a id="w-everyone"></a>
### For everyone

- **Light, dark and system colour modes**: choose one with the theme icon in the top bar. See
  [Light, dark or system theme](settings.md#j-theme).
- **No sign-up page**: you get an account only when a contest's admins invite you. See
  [Accepting your invitation](signing-in.md#j-invitation).
- **Sessions you control**: **Keep me signed in** on the sign-in page, **Sign out everywhere**
  on your profile, and sessions that end after 30 days without use (unless the operators change
  it). See [Signing out](signing-in.md#j-sign-out).
- **A confirmed email change**: a new email address takes effect when you follow the link sent
  to it. See [Your profile](settings.md#j-profile).
- **More reliable voting**: votes no longer fail when admins change rounds at the same time.

<a id="w-jurors"></a>
### For jurors

- **Rating from a rated round's gallery and list**: in a rated round, each file in the gallery
  now has stars, and the stars in your list by rate, which only showed your rate before, can now
  be clicked. Click one to rate the file. A star vote shows at once; if it fails, the stars go
  back to your earlier rate. See [Rating in a rated round's
  gallery](juror-gallery.md#j-rate-gallery).
- **Voting from the keyboard**: in a yes/no round's gallery, the thumb of your vote now stays
  pressed, and the thumbs work from the keyboard too (Enter or Space). A thumb vote shows when
  it is stored. See [Voting in a yes/no round's gallery](juror-gallery.md#j-vote-gallery).
- **Failed votes**: in both kinds of round, a message says why a vote failed. Further clicks on a
  file are ignored until its vote is stored.
- **Your rate in the large view**: the number above the stars shows your rate ("–" if none), and
  while you point at a star it shows the rate a click gives. See [Voting in the large
  view](juror-large-view.md#j-vote-large-view).
- **The worst mark**: an X icon, in rated rounds that use it. A button or the Delete key gives a
  file the worst mark; the eraser or Backspace clears your vote. See [Rated rounds
  (stars)](juror-rounds.md#j-rated).
- **Rounds rated by criteria**: you rate each file on several criteria with stars in the large
  view. See [Rating by criteria](juror-large-view.md#j-rate-criteria).
- **Votes in a stopped round or by a paused juror**: they are refused with a message, and your
  stored vote stays. See [Rounds you don't see](juror-rounds.md#j-hidden-rounds).
- **Disqualified files**: files disqualified as conflicts of interest leave your list, and come
  back with your vote if an admin requalifies them. See [Disqualified
  files](juror-visibility.md#j-disqualified).

<a id="w-organizers"></a>
### For organizers

- **A clearer ranking**: the by-rate gallery, the file list, the CSV and the large view for all
  jurors show each file's score and what it is divided by. See [The score](scoring.md#o-score).
- **Criteria rounds' results**: each criterion's average in the file list, the by-rate gallery,
  the CSV and the large view. See [The file list](results.md#o-file-list).
- **Yes/no rounds**: the all-jurors view shows each file's approvals. See [The by-rate
  gallery](results.md#o-by-rate).
- **A conflicts of interest page**: organizers and admins see it, with its history. See [The
  conflicts page](conflicts.md#o-conflicts-page).
- **Each juror's voting state on the statistics page**: **Active** or **Paused**. Only admins
  can pause a juror. See [Statistics](statistics.md#o-statistics).

<a id="w-admins"></a>
### For admins

- **A choice of the file score**: for rated rounds, a file's score is the average over the
  jurors who rated it, the average over its assigned jurors, or the total of the rates, with a
  warning when you change it. See [The file score](scoring.md#a-score-rule).
- **Yes/no rounds**: a later round can take files **Selected by at least X jurors**. See
  [Choosing the round's files](round-files.md#a-choose-files).
- **The worst mark and the rejection filter**: the worst mark is a round option, and the
  rejection filter lets a later round exclude files rejected by at least X, or take only those.
  See [The worst mark](scoring.md#a-worst-mark) and [The rejection
  filter](round-files.md#a-rejection-filter).
- **Leave out files that are in round(s)**: an option of the round form, for example for the
  files of the previous round that didn't pass into round X. See [Example: the files of the
  previous round that didn't pass](round-files.md#a-leave-out-rounds).
- **Criteria chosen from a shared catalogue**: on the round form. See [Kinds of
  rounds](rounds.md#a-round-kinds). For now criteria are turned off for new rounds; rounds that
  have criteria keep them ([Criteria are turned off](scoring.md#a-criteria-off)).
- **The category filter as two boxes**: on the round form, **Only files in category** and
  **Leave out files in category**; combining two categories is under **More category options**.
  See [Choosing the round's files](round-files.md#a-choose-files).
- **Clearer rating type names**: on the round form and the rounds list, **+/-** is now
  **Yes/No**, and **1-0 rating** (a comments-only round) is now **Comments only**. See [Kinds of
  rounds](rounds.md#a-round-kinds).
- **Disqualifying and requalifying files**: on the conflicts page, while a round is stopped; the
  votes are kept. See [Disqualifying and requalifying](conflicts.md#a-disqualify).
- **Invitations**: the only way to add people, with a list of invitations not yet accepted, to
  send again or cancel. See [Inviting people](invitations.md#a-invitations).
- **Shareable set-password links**: you pass them on yourself, instead of mailing them. See
  [Sharing a link instead of mailing it](invitations.md#a-share-link).

<a id="w-changed"></a>
### Changes to be aware of

- **The all-jurors by-rate list**: a juror's missing rate no longer counts as 0 by default, and
  the list ranks by the average, not the sum. To count a missing rate as 0, choose **Average
  over its assigned jurors** as the round's file score.
- **The old "optional rate" setting**: a round that used it now has the file score **Total of
  the rates**.
- **Several previous rounds**: they must all use the same rating (scale and number of criteria).
  Each is judged on its own; a file is taken if it passes in at least one.
- **Leave out conflicts of interest**: on an open round, it only affects later distributions. To
  disqualify files now, stop the round and use its conflicts page.
- **Setting another person's password**: root can still do it on their edit page (**Set
  password**); a contest's admins can do it only for the contest's jurors and organizers. It now
  signs the person out everywhere and marks their email unverified, as a shared link does once
  they use it. An admin can also copy an invitation or reset link and pass it on in person. See
  [Setting another person's password](signing-in.md#a-passwords).
- **Old passwords**: an account whose password was stored in the old format keeps signing in
  with it for three months after the release; after that it needs a password reset.
- **Accounts that shared one wiki account**: they sign in by email, not by the wiki account.
- **Sessions from before the release**: they carry over for 30 days, then you sign in again.
