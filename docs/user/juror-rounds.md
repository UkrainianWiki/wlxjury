<a id="j-rounds"></a>
# Finding your rounds

This page says what opens after you sign in, why a round can be hidden from you, how to switch
between contests, and which kinds of rounds there are.

<a id="j-after-sign-in"></a>
## What you see after signing in

After you sign in, the tool opens your gallery in your first open round: all the files
assigned to you in it.

The bar at the top shows the round's name. If you are in more than one open round, the
round's name is a menu instead: choose another round there.

<img src="images/juror-round-menu.png" alt="A juror's round menu open: their rounds with their type icons, a paused one in grey" width="198">

If no round is open for you in the current contest but one is in a newer contest of yours (for
example this year's, while you were still in last year's), the tool opens that one. Otherwise it
says **No round configured yet. Please wait until contest admin configures the tool.**, with a
**Logout** button and buttons for your other contests where you can go (for example last year's,
if its round is still open). Come back later, or ask your contest admin when the round opens.

If you are a juror of rounds in the contest but none of them is open to you now, the page says
**Your rounds are closed now** instead, and lists each of your rounds with why it is closed, as
in [Rounds you don't see](#j-hidden-rounds): for example **Round stopped** or **Your voting
in this round is paused**. Only your own rounds are listed.

<a id="j-hidden-rounds"></a>
## Rounds you don't see

You see only rounds that are open and that you are a juror of. A round disappears from your
view when:

- the contest admins are still preparing it: a new round stays hidden until all its files are
  assigned;
- the contest admins stop it, for example at its end, or for a while to fix something; it comes
  back when they start it again;
- the contest admins pause your voting in that round.

Your votes are kept in each case.

If you open such a round anyway, for example from a link or a bookmark, the tool shows a page
saying why instead of its files:

- **Round stopped**: "Your votes are kept. If you think it should be open, ask the contest's
  admin.";
- **Round closed for now**: a later round is reading its votes. The round opens again as it was
  when that's done, unless the contest's admins stop it meanwhile; press **Reload** in a moment;
- **Round closing**: the next round is being prepared from its votes, and this one closes;
- **Round not open yet**: it is still being prepared; try again in a few minutes;
- **Your voting in this round is paused**.

If you were sending a comment, the page says that it was not saved. Below it are buttons for your
open rounds of the contest, or a line saying that no other round is open to you now.

<a id="j-round-paused"></a>**Round paused.** A whole round, for all its jurors, can also be
paused while the contest's admins change how its files are shared out among the jurors: a few
seconds when they add a juror, a few minutes on a large round when they change which files it has
or disqualify files that are conflicts of interest.
Unlike an admin pausing your own voting, this keeps the round in your menu, but its gallery and
large view show the page **Round paused** ("Files of round “Name” are being updated; this may take a few
minutes. Reload the page in a minute or two.") with a **Reload** button. Wait a minute or two and
press it.

<img src="images/juror-round-paused.png" alt="The page Round paused, with its message and the Reload button" width="1280">

A vote you give meanwhile is refused with "Files are being updated in this round; this may take a
few minutes. Reload the page in a minute or two.": it is not saved, so give it again after the
reload, if the file is still yours. Your earlier votes are kept. Afterwards some of your unrated
files may have gone to another juror, or you may have new ones.

<a id="j-several-contests"></a>
## Taking part in several contests

One account can be a juror in several contests. When you are in more than one, the top bar has
a contest menu (shuffle icon) showing the current contest's name. Open it and choose a contest:
each one is listed with your role there, for example "(Juror)". The tool opens your first round in
that contest. The menu leaves out contests where you're only a juror and no round is open for you
(last year's, for example); if only one contest is left, there's no menu.

Opening a link to a page of another contest you belong to also takes you to that contest.

The contest menu is at the right end of the top bar, right before the Appearance menu (a sun, moon or
half-filled circle) and your account menu (person icon). In its list the contest you are in now
is highlighted.

<a id="j-round-kinds"></a>
## Kinds of rounds

<a id="j-yes-no"></a>
### Yes/no rounds (select or reject)

In a yes/no round you **select** the files that should go on and **reject** the others.
Files you haven't voted on are **unrated**.

<a id="j-rated"></a>
### Rated rounds (stars)

In a rated round you give each file from one star up to the round's highest rate, for
example 1 to 5 stars. Older rounds may allow half stars; new rounds don't.

Some rated rounds also have the **worst mark**, shown as an X icon. Give it to a file that
deserves less than one star. Rounds rated by criteria have no worst mark.

A worst mark is a vote: the file is no longer unrated, and it counts in your progress. In the
results it counts as 0 in the file's score, and the organizers see how many worst marks a file
got. Giving a worst mark and removing your vote are two different things: a file you clear is
unrated again.

<a id="j-criteria"></a>
### Rounds rated by criteria

Some rated rounds have criteria, such as **Aesthetics**, **Technical quality** or
**Usefulness for Wikipedia**. You rate each file on every criterion, with stars. A file counts as
rated once you have rated all its criteria. Its rate is the sum of its criteria's rates.

You rate criteria in the large view only. [Rating by criteria](juror-large-view.md#j-rate-criteria)
describes how.

<a id="j-comments-only"></a>
### Comments-only rounds

Some rounds take no votes: you only comment on their files (see [Comments on a
file](juror-large-view.md#j-comments)).

<a id="j-rating-changed"></a>
### When a round's rating changes

The contest's admins can change a round's rating, for example from yes/no to stars or to another
highest rate, until the first vote is cast in it, also after it has opened to you. Until you vote
in the round, its gallery then says so at the top, with the date (in UTC), for example "This
round's rating changed on 2026-12-05: it is now 1-5 rating, it was Yes/No."

<img src="images/juror-gallery-rating-changed.png" alt="The notice at the top of a juror's gallery: This round's rating changed on a date: it is now 1-5 rating, it was Yes/No." width="1276">

The notice goes once you have voted in the round. The large view doesn't show it.

A page you opened before the change still shows the old rating, and a vote from it isn't saved:

- in the gallery, a message says "This round's rating has changed since the page was opened, so
  your vote wasn't saved. Reload the page and vote again.";
- in the large view, the same file is shown again with the new rating's buttons or stars, and a
  note says "Your vote wasn't saved: this round's rating has changed and is now …. The page shows it
  now: vote again." (for example "1-5 rating").

Reload the page if needed, and vote again.

A page left open while the jury tool was updated to the version that added this check asks for a
reload: votes from it aren't saved until you reload it. The gallery says "This round doesn't take
that rate. Reload the page and vote again."; the large view shows the same file again with "Your
vote wasn't saved: the page was out of date. It shows the round as it is now: vote again." Reload
the page if needed, and vote again.
