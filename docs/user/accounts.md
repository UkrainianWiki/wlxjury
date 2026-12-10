<a id="a-accounts"></a>
# Accounts and roles

Each person has one account, with a role in each contest they belong to. This page lists the
roles, what each can do, and how you choose the contest you work in.

<a id="a-one-account"></a>
## One account per person

A person has one account, found by its email address, whatever the number of contests. The
account can be a member of many contests, with a role in each. A person who is a juror in one
contest and an organizer in another signs in once, and switches contest with the contest menu at
the top of the page.

Only contest admins and root create accounts. The tool has no sign-up page: the sign-in page says
that accounts are created by contest admins.

<a id="a-roles"></a>
## Roles in a contest

A role belongs to a membership: one account, one contest. A member's **Role** is chosen when they
are added on the users page, and changed on their **Edit user** page.

| Role | What it can do |
|---|---|
| **Juror** | Votes in the rounds they are a juror of, and sees only the files assigned to them there (a monument's files too, from a [monument's page](monuments-authors.md#o-monuments)). Doesn't open the contest's files page. |
| **Organizer** | Reads the statistics, the results of all jurors, the contest's files and the Disqualified tab of each round's Matching files, and may comment on the files of an open round. Changes nothing else. |
| **Admin** | Everything an organizer does, and manages the contest: its people, rounds and files. |
| **Board**, **Audit committee**, **Staff** | No access to the contest's pages. These roles record that a person belongs to the contest, so that their own photos count as [conflicts of interest](conflicts.md#o-conflicts). |
| **No role** | A member with no role: no access. |
| **Root** | Not a role of a contest: a property of the account (see [What only root can do](root.md#a-root)). Root works in every contest without being a member. |

Only root can change the role of a contest's only admin, so an admin can't leave the contest
without one (see [Changing a person's account](editing-people.md#a-last-admin)).

A person with no access role who opens a page gets the **Access denied** page, as [Common problems](troubleshooting.md#j-access-denied)
describes.

<a id="o-who-can-do-what"></a>
## Who can do what

The roles with access to a contest's pages are **Juror**, **Organizer** and **Admin** (see [Roles
in a contest](#a-roles)). In the table, a juror's files are the files assigned to them.

| | Juror | Organizer | Admin |
|---|---|---|---|
| Vote | on their files | no | no |
| Read the statistics, the results of all jurors, the file list and the results as a spreadsheet file (comma-separated values, CSV) | no | yes | yes |
| See the contest's files | no (only their files, in their rounds) | yes | yes |
| See the Disqualified tab of a round's Matching files | no | yes | yes |
| See the files' authors and the authors list | no | yes | yes |
| Comment on a file of an open round | their files | any file of the round | any file of the round |
| Read the [comments report](comments.md#o-comments-report) | of their files | yes | yes |
| Download the comments CSV, show one person's comments | no | yes | yes |
| Set up rounds and files, start and stop rounds, pause jurors, disqualify files, manage people | no | no | yes |

An admin manages only the contests where they are an admin. Root accounts, the tool's own
administrators, can do what an admin can, in every contest.

If a button or page is missing for you, your role in the current contest probably doesn't allow
it. The contest menu at the top of the page shows which contest you are in.

<a id="a-current-contest"></a>
## The current contest

You always work in one contest, the **current contest**. You choose it in the contest menu.
Opening a link to a page of another of your contests switches to that contest.

The contest menu groups your contests by **series** (see [Series](contest.md#a-series)):

- Under a series' name, such as "Series: Wiki Loves Monuments in Nepal": this year's and last
  year's contest of that series, the newest first
- **Earlier years**: the older contests of series
- **Other contests**: the contests in no series

Someone with only one contest has no menu. A **retired** contest isn't in the menu, and its
members can't open it.
