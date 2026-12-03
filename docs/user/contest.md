<a id="a-contest"></a>
# Contests and series

What a contest holds, how root lists contests and groups them in series, and how several admins
share a contest.

<a id="a-contest-settings"></a>
## Contest settings

A contest has a name, a country, a year, the Commons category or page its files come from (**Files source**),
a **monument id template** for monuments contests, a greeting, and its rounds.

Root creates and changes the contests on the **Contests** page. Its menus at the top choose which
contests are listed, and in which order:

- **Type**, **Country** and **Year**: list only the contests of that type, country or year. By
  default the page lists the latest contest year; **All years** lists every year.
- **Order**: the oldest or the newest first, or **By country**: by the country's name in the
  page's language, International last, each country's contests by year.

The **Country** menu uses the country of the contest's campaign if the tool knows it, otherwise
the contest's country field. A known country is one entry under its name, however it is written
("UA" or "Ukraine"). **International** has the contests of an international campaign and those
whose country is empty or "International". Any other text ("Ukraine, Animals", a misspelling) is
an entry of its own.

After **Add** the list shows the new contest's year, and after **Import** the imported contests'
year (all years if they are of several).

Admins of a contest set up its
people ([The contest's people](people.md#a-users)), its [greeting](invitations.md#a-greeting), its [files](contest-files.md#a-import-files), its
[upload period and timezone](contest-files.md#a-upload-period) and its
[rounds](rounds.md#a-running).

<img src="images/admin-contests.png" alt="The Contests page, where root creates and imports contests" width="1280">

<a id="a-series"></a>
## Series

A **series** ties one contest per year across the years: "Wiki Loves Monuments in Nepal" holds
the 2024, 2025 and 2026 contests of Wiki Loves Monuments in Nepal. Each year stays its own
contest, with its own people, files and rounds. The **previous year's contest** is the series'
contest with the next lower year. A series is not the same as a series in Montage (another jury
tool), which covers a whole competition.

Only root creates series and puts contests into them (see [What only root can
do](root.md#a-root)). Contests of a series show under its name in the contest menu, and contests
in no series under **Other contests**.

**Organizers:** the contest menu lists your contests under their series' names, as [The current
contest](accounts.md#a-current-contest) describes. Each year is still its own contest, with its
own role for you. The contest's **Users** page names the series admins, who look after the whole
series (see [Series admins](#a-series-admins)).

<a id="a-series-admins"></a>
### Series admins

A **series admin** looks after a whole series, not one contest. Root makes someone a series admin
of a series; a series admin may add more series admins of their own series, but only root
removes them. Each grant has a **start year**:

- in the series' contests of the start year and later, a series admin is an **Admin**, whether the
  contest existed before the grant or not: rounds, settings, files, people, invitations and links,
  as a contest Admin can;
- in older contests of the series, a series admin is an **Organizer**: they see everything there
  but change nothing;
- where a series admin is a **Juror**, the series doesn't apply: they stay a Juror there;
- a series admin can't act on root accounts, other series admins, or people who also belong to a
  contest the series admin doesn't administer;
- only root changes a series admin's account, and in the series' contests only root makes them a
  Juror or removes or lowers their Admin role.

A series admin's contest menu has one entry per series, **Series: Wiki Loves Monuments in Nepal
(Series admin)**. It opens the **series page**, which shows:

- the series' contests by year, with your role in each and an **Open** button that makes it your
  current contest;
- its series admins, with who added each, when, and their start year.

A series admin with no contest role of their own sees the series page after signing in.

To add a series admin, on the series page:

1. Under **Add a series admin**, pick a member of the contests where you are an Admin (root: of
   any of the series' contests), and press **Next**.
2. Check the **Start year**.
3. Check **What the grant gives** in each of the series' contests. **Show for this year** shows
   it for another start year.
4. Press **Add as series admin from** the start year.

The start year is filled in from the person's own history: the earliest year they were an Admin
of a contest of the series, but at most last year. If they never were, it's last year. A series
admin may choose from their own start year up to next year; root may choose any year. Only root
changes a start year later. Root sees each addition on its **Series** page.

On a contest's **Users** page, **Series admins:** names the series admins of its series; only
root manages them. The contest's **Account changes** list each grant, revocation and start-year
change of its series. You can't create a contest from the series page yet.

<a id="a-more-than-one-admin"></a>
## Several admins

Make each person who runs the contest with you an **Admin** on the users page, and the team
members who only follow the voting **Organizers**. An admin of the contest can do everything this
guide describes for admins. They can't change contests they aren't an admin of, nor root accounts.
