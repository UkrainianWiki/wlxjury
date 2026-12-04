# Monuments and authors

This page covers a monument's page and its files, and the files' authors. Only the contest's
admins, organizers and root see authors. Jurors see a monument's page too, with their own files
only: see [The monument's page](juror-large-view.md#j-monument-page).

<a id="o-monuments"></a>
## A monument's page

In a monuments contest, the monument's box in a file's large view (in a round and on the contest
files page) ends with one line, for example `46-233-0012 · Gallery 2 · Page →`: the monument's
id, **Gallery N** in a round (see below), and **Page →**, which opens the monument's page.

The page shows the monument as its Wikipedia list has it. It links to its list row on Wikipedia,
its Commons category and its Wikidata item where the list has them, and under **Files**:

- **In the contest: N →**: the contest's files of this monument. The link opens the contest files
  page with only them, under a chip (a small label) **Monument: …**, with their number in a pill
  (a small badge) of its own; the **×** on the chip shows all the files again. The filter takes
  the monument's id exactly. It stays on when you change page, use the region or country menu or
  the author filter, or open the large view.
- **In round …: N →**: the round's files of this monument that any juror has. A juror sees only
  their own files here, and not the contest's count. The link opens the round's gallery with only
  these files: all the jurors' votes for you, a juror's own gallery for them.

A round's lists (the gallery, by rate, the file list and the comments report) take the monument
filter too, with a compact chip **Monument: …** in the bar's filters, where the region menu is:
**↗** opens the monument's page and **×** removes the filter.

While the filter is on, the votes menu and the pager count only the monument's files, and the
region menu is hidden (a monument is in one region). The filter stays on when you change page,
votes choice, order, view, round or juror, and in the large view, whose next and previous files
and votes by keys stay among the monument's files.

In the large view, the monument's line has **Gallery N**, which opens the list you are in (the
same juror, votes choice and order) with only the monument's N files. **Gallery N** isn't shown
when the list already shows only that monument's files, or when this file is the monument's only
one in the list. For a file whose monument isn't in the tool's monument lists, the box shows the
id and **Gallery N**, or only the id in those two cases.

The page counts files only in a contest you are a member of, and a round you may see; opened
from elsewhere it shows the monument alone.

<a id="o-monument-search"></a>**Finding a monument by its id.** The page **Monuments** (the tool's
address followed by `/monuments`) has one field, **Monument id**: type an id, for example
`68-104-0222`, and press **Open** to go to the monument's page. For an id the tool's monument
lists don't have, the page says **There is no monument …** under the field.

<a id="o-authors"></a>
## Who took a file: authors

Jurors never see who took a file. Organizers, admins and root see the author, as their Commons
account, in these places:

- the large view of a file, in a round and on the contest files page (**Author:**);
- the **Author** column of a round's file list (of all the jurors' votes, and of one juror's in a
  rated round);
- the **Conflicts of interest** tab of the contest files page, which lists the people whose files
  they are.

Each author's name links to their files. Where it leads depends on where you are:

- **In a round** (the round's large view and file list, and a round's authors list): the round's
  list with only that author's files. From the large view and the file list it is the list you
  are in (the same juror, or all the jurors' votes, and the same tab and order); from a round's
  authors list it is the round's gallery of all the jurors' votes. In the large view and the
  authors list a small images icon beside the name opens the contest files page with the author
  instead.
- **In the contest** (the contest's authors list, the contest files page's large view and its
  conflicts of interest): the contest files page with only that author's files.

The contest files page shows a chip **Author: …** above the files, with the number of files in
the current tab in a small pill of its own, so it isn't read as part of a name that ends in
digits. A round's lists show a compact chip **Author: …** in the bar's filters, after the
monument's, with a long name cut short (point at it to see it whole). The **×** on the chip shows
the files of all authors again.

On the contest files page the author filter stays on when you change page, use the region or
country menu, or open the large view; the tabs show all the contest's files again. In a round's
lists (the gallery, by rate, the file list, the comments report and its CSV), the filter stays on
when you change page, votes choice, order, view, region, round or juror. It also stays on in the
large view, whose next and previous files stay among the author's files (a compact chip there
says so). The votes menu and the pager count only the author's files, and the filter combines
with the monument filter and **Only with comments**.

The small link **Commons**, with the Commons logo, beside a name on the contest files page, or
**↗** on a round's chip, opens the author's user page on Wikimedia Commons in a new tab.

Every link that leaves the tool opens in a new tab and shows where it goes after its text: the
Commons logo, the Wikipedia "W", the Wikidata logo, or an arrow for any other site.

The filter takes the author exactly as stored: "Ivan", "ivan" and "Iván" are three different
authors. Only organizers, admins and root can use it: a juror who opens a link with an author
gets their own list without it, and never sees the author.

<a id="o-authors-list"></a>
## The authors list

The **Authors** button next to the contest's name on the contest files page, and the link
**Authors of this round** under a round's **Statistics**, open the authors list. It has each
author of the contest's files, with the number of their files, linked as above. A line above
the table says how many authors and files there are, and how many files the author with the
most has, with their share, for example "Round 2: 87 authors, 482 files; most by one author: 41
(8.5%)". Files without a stored author are counted below that line.

The buttons above the list choose the whole contest or one of its rounds. The **Track** menu
filters the round tabs; their order and grouping follow the choices on the statistics page. The
table's columns have their own sort, not the statistics page's. A round's list counts only the
files in that round. Once the round has votes, it also counts them per author, over all its
jurors.

<img src="images/organizer-authors-list.png" alt="A round's authors list: the round tabs, the line with the numbers of authors and files, the help on the columns, and the first three authors with their files, approved, rejected by all, not voted yet and approval rate" width="1240">

In a yes/no round, each file counts once, so the three columns add up to the author's files, each
with its share of them:

- **Approved**: at least one juror said yes;
- **Rejected by all**: votes were cast, none of them yes;
- **Not voted yet**: no vote cast, whether its jurors haven't voted yet or nobody is assigned the
  file.

**Approval rate** is the share of yes among all the yes and no votes cast on the author's files:
a file with 1 yes and 2 no counts as approved, and gives an approval rate of 33%. It compares
authors whatever the number of jurors per file; it is "—" for an author without a cast vote.
Sorted from the lowest, it shows first the authors the jurors reject the most ("—" stays last).

In a rated round, the columns are:

- **Rated**: files with at least one rating;
- **✗ (worst mark)**: files with at least one worst mark, in a round that uses the worst mark or
  already has worst marks;
- **Average**: the average score of the author's rated files in stars, as the round scores a file
  (see [The file score](scoring.md#a-score-rule)). In a round with criteria, the average is per
  criterion.

Click a column's heading to sort by it, and again to sort the other way. The vote columns sort
by the share of the author's files, so 12 of 14 rejected comes before 30 of 100.
