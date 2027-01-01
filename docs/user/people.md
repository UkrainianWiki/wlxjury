<a id="a-users"></a>
# The contest's people

The users page lists the members of the contest. From it, admins add people one at a time, find
accounts that people already have, and add many people at once.

<a id="a-users-page"></a>
## The users page

Open **Users** at the start of the top bar. In a gallery, on the Rounds page and a round's tabs,
or in a window narrower than 1280 pixels, it's in the pages menu.

The page lists the members of the current contest: **Full name**, **Wiki account**, **Email**,
**Role**, a pencil to edit, and **Remove…** (see [Removing a person from the
contest](#a-remove-person)). Next to a wiki account there may be two buttons that contact the
person through Commons: one leaves a message on their talk page, the other sends an email.

Badges after a member's wiki account or email:

- **unverified** after a wiki account: nobody has proved that the account belongs to this
  person. Anyone could have typed it.
- **unverified** after an email: the person hasn't accepted an invitation yet.
- **password expired**: the person's password was set before version 26.11 and has stopped
  working. They need an invitation or a link to set a new one.

The envelope button next to these badges sends the invitation again, with a link to set a
password, or to sign in with Google or Wikimedia where the tool offers them.

**Passwords in this contest** opens the page where an admin [switches passwords
off](signing-in.md#a-contest-passwords) for the contest, or on again.

A member whose role makes their own photos [conflicts of interest](conflicts.md#o-conflicts), but
who has no wiki account, shows **no wiki account, can't be checked for conflicts of interest**:
the tool finds a person's photos by their wiki account. Add it on their edit page.

<img src="images/admin-users.png" alt="The top of the users page, with the members' badges" width="1280">

<a id="a-add-person"></a>
## Adding a person

At the bottom of the table, fill in the row: **Full name**, **Wiki account**, **Email**, the
**Role**, and press the button with the plus. A person needs an email or a wiki account. The text
under the table lists which roles make the person's own photos conflicts of interest, and that
**Board**, **Audit committee** and **Staff** give no access (see [Roles in a
contest](accounts.md#a-roles)).

<img src="images/admin-add-person.png" alt="The add row at the bottom of the users table, with the text about the roles and the Send an invitation email checkbox under it" width="1280">

- <a id="a-send-invitation"></a>**Send an invitation email**, under the table, is unticked by default: nothing is mailed. The
  person then gets in with a [link to share](invitations.md#a-share-link) that you pass on, or a password you
  [set for them](signing-in.md#a-passwords) (for a new **Admin**, the link only); the envelope button next to
  them sends the invitation later. Tick
  it to mail the invitation (and, to someone who already has an account, the contest's greeting).
  It isn't there if [your site sends no email](invitations.md#a-no-email).
- A new email gets a new account, and an invitation by email if you ticked the box (see
  [Inviting people](invitations.md#a-invitations)).
- An email whose account exists and whose owner has proved it (they accepted an invitation or a
  mailed link) joins your contest with the role at once. Nothing is changed in the account itself.
- An email whose account has no password joins at once too, with the role. If it signs in with
  Google or Wikimedia, it needs nothing more (with the box ticked it gets the contest's greeting);
  otherwise an invitation gives its owner a way to sign in, and the page counts them as joined
  "without a way to sign in yet", not as invited. The same goes for an account whose password is
  [switched off](signing-in.md#a-contest-passwords).
- An account that hasn't proved its email, for example one made unverified by a shared link,
  gets an invitation instead, and the role applies when they accept it. If you leave the box
  unticked, the invitation waits in the invitations list as **Not sent**, for you to send or
  share.
- If you type only a wiki account, and an account already has it unverified, nothing is added
  yet: the page asks you to pick the account you mean and confirm it (see [A wiki account nobody
  verified](#a-wiki-confirm)). A role without access (**Board**, **Audit committee**, **Staff**,
  **No role**) is added at once.
- A person added with a wiki account only has no email. To let them sign in, share a link or set
  a password for them (only while Wikimedia sign-in is not set up; see [Sharing a
  link](invitations.md#a-share-link) and [Setting another person's
  password](signing-in.md#a-passwords)), or add them by email to invite them.

The page then tells you:

- how many accounts were created;
- how many people joined, and how many were members already;
- of those who joined, how many are without a way to sign in yet (the role is theirs already; the
  invitation only gives them a way to sign in);
- how many invitations were not emailed because the box was unticked;
- any invitations that could not be sent.

<a id="a-wiki-confirm"></a>
## A wiki account nobody verified

The tool knows a wiki account belongs to a person only after they sign in with it through
Wikimedia. Until then anyone could have typed it into their own account, or an admin of another
contest could have mistyped it. So when you type in the add row a wiki account, with no email,
that one or more unverified accounts already have, nothing is added yet.

The page **Confirm the account with the wiki account** … lists those accounts by name only, none
of them chosen. Old contests sometimes left several accounts with one wiki account, and one
person may have several on purpose.

- Pick the account of the person you mean. The page shows the name you typed in the add row
  beside them, to compare. To see more about one first (its email, masked, and
  the contests of yours it is in), search for it under [Find an existing
  account](#a-find-account) on the users page.
- Tick **This is the person I mean** and press **Add to this contest**. Without a pick or the tick,
  nothing is added and the page says so.
- **Send an invitation email** and **Tell its owner by email** are both unticked, whatever you
  chose in the add row: tick them here for the account you picked. **Cancel** goes back to the
  users page.

The account is then added as with **Add to this contest** in the search (see [What adding an
existing account does](#a-add-existing)). The message after the add names the account you
confirmed, with its email. The email is masked there if the account wasn't in your contests
before.

**Be sure before you confirm:** the role goes to whoever signs in to that account, with its
password or its email, and that may not be the person you mean. If you are not sure, add the
person by email instead. Each confirmation is recorded in the account changes as **wiki account
unverified, confirmed by the admin**, and logged with your account.

An account with no password and no email (made with a wiki account only) is confirmed the same
way. Nobody can sign in to it until someone shares a link to set its password: if you can't (the
account is also in a contest you don't administer), the page says that the person signs in with a
link from root.

<a id="a-find-account"></a>
## Finding an existing account

Someone may already have an account from another contest, or from an earlier year, under an
email you don't know. **Find an existing account**, under the add row, searches every account in
the tool:

- by any part of a name or wiki account, at least 3 characters, in any letter case;
- by a whole email address. A part of an address finds only accounts that are in your
  contests (members, or invited and not yet accepted).

At most 20 accounts are shown; if more match, type more to narrow the search. Each result shows:

- its **Full name**, a link to its edit page if it is a member of this contest;
- its **Email**;
- its **Wiki account**, with **verified** if its owner proved it;
- the contests of yours it is in, with its role there;
- whether it is in this contest already.

The email is shown in full only for accounts in your contests. For others it is masked, as
`a***@example.org`, or shows **no email**. If someone typed an email address into a name or wiki
account, it is masked too, and you find that account only by searching for the whole address. You
never see an account's other contests. Root accounts are not shown.

Several accounts with the same name, or one person with several juror accounts, are normal (a
screening round may give one person several juror accounts on purpose, each with its own share of
the files): the search shows them side by side and doesn't suggest joining them.

Each search is logged with your account and the number of results, never the text you typed.

<a id="a-add-existing"></a>
### What adding an existing account does

To add an account you found, pick its **Role** and press **Add to this contest**. It is added as
if you had typed its email in the add row (see [Adding a person](#a-add-person)):

- an account whose owner proved its email joins at once;
- an account with an email but no password joins at once, and needs an invitation to get a way to
  sign in, unless it signs in with Google or Wikimedia (a sign-in this site offers): then it needs
  none, and nothing is made for it. If you may not send it that invitation (only root may), the
  page says so, and its owner's email tells them to ask for root's link;
- an account with neither an email nor a password joins at once. No invitation can reach it: the
  person signs in once you [share a link](invitations.md#a-share-link) with them, or with a link
  from root where you may not create one;
- an account with a password but no email can't be invited and isn't added: ask root;
- any other account gets an invitation, and the role applies when they accept it.

**Send an invitation email**, next to the button, is unticked by default. Ticked, the mail goes
from the tool's own address, not yours. If you leave it unticked, an invitation that gives the
role waits in the invitations list as **Not sent**, for you to send or share. For an account that
only needs a way to sign in, none is made: send it with the envelope button, or create a link to share,
from the users page.

Whether you can [share a link](invitations.md#a-share-link) or [set a
password](signing-in.md#a-passwords) for the account follows the usual rule: not for an account
that is also in a contest you don't administer.

The account's owner sees a notice in the tool when they next sign in: that you added them to your
contest, with the role. **Tell its owner by email**, also unticked by default, mails them the same
from the tool's own address. For **Board**, **Audit committee** and **Staff** the notice says there
is nothing they need to do. An add with **No role** gives them nothing to open or do, so they get
no notice and no email, ticked or not, and the page says so. Nothing is mailed unless you tick one of the two boxes. The
page says what happened: that the owner will see the notice, and whether the email went out (or
couldn't, for an account without an email).

Once the account is in your contest (or invited to it), you see its full email address on the
users page and in the search, as for anyone you add by email.

A person you added this way sees **An admin added you to a contest, removed you from one, or changed your role** under the
top bar after signing in. **See the details** opens their profile, which lists each time someone
added them (the contest, who added them, the role and what it lets them do), with **Dismiss**. The
same notice comes when an admin later changes their role from one without access (**No role**,
**Board**, **Audit committee**, **Staff**) to **Juror**, **Organizer** or **Admin** on the
[edit page](editing-people.md), so a person first added with No role learns when the contest opens
for them. A change between those three, or to a role without access, makes no notice.

<a id="a-mass-import"></a>
## Adding many people

**Mass import** takes a list: entries separated by commas or new lines, each a Wikimedia
account, an email, or a name with an email in angle brackets:

```
Wiki Account 1, Wiki Account 2
mail1@example.org, mail2@example.org
Name1 Surname1 <mail1@example.org>
```

Choose the role for all of them; the text under it says the same about the roles as the users
page. **Send an invitation email** works as on the users page (unticked: nothing is mailed). They
are added as in [Adding a person](#a-add-person), except that an import never asks you to confirm
an account: a wiki account nobody verified is counted as **Not added yet**, with a link to the
users page, where you type each such wiki account in the add row and
[confirm the account](#a-wiki-confirm).

To bring the people of another contest you administer, for example last year's jurors, you don't
need to copy their emails into an import: see [Adding people from another of your
contests](#a-add-from-contest).

<a id="a-add-from-contest"></a>
## Adding people from another of your contests

**Add people from another of your contests**, on the users page, adds people who are members of
another contest of yours, for example last year's jurors. The button is there when you are an
admin of another contest (root sees it always). Pick the contest under **Contest to add people
from**: the contests where you are an admin, the newest first (root: every contest); type part of a
name to find them. Then press **Show its people**.

The list shows that contest's members: **Full name**, **Role there**, **Wiki account** (with
**verified** if its owner proved it), **Email** (in full: they are in a contest of yours) and
**Role in this contest**, which starts as their role there; a row whose role here is **Admin** is
bold. Admins don't see root accounts in the list. [Retired accounts](editing-people.md#a-retire-account)
aren't listed. **Jurors**, **Organizers** and **Admins** show only the people with that role
there; **All** shows everyone.

- Nobody is ticked. Tick the people to add, or **Tick all shown**, and change a role where you
  need another. **Tick all shown** leaves out people whose role here is **No role** (as their role
  there was), since such an add gives them nothing, and a line under it says so while anyone shown
  has that role: choose a role for them first, or tick them yourself. Unticking it unticks everyone,
  those ticked by hand included.
- A person already in this contest can't be ticked: the row says **Already in this contest**, with
  their role here. Nor can a person already invited into it (**Invited already**): adding them
  again would cancel that invitation and make a new one.
- A person known only by a wiki account nobody verified (no email) can be ticked too: you pick the
  account itself, a member of your other contest, so there is nothing to
  [confirm](#a-wiki-confirm) as in the add row.
- **Send an invitation email** is unticked: nothing is mailed. Tick it to mail the invitations, as
  on the users page; ticked, the people who join at once also get the contest's
  [greeting](invitations.md#a-greeting) by email.
- At most 200 people are added at a time.

Press **Add the ticked people**. A person with the **Juror**, **Organizer** or **Admin** role in the
other contest joins this one at once with the role you chose, whether their email is verified or
not: you pick them as a member of your other contest, not by an address. Anyone else is added the
same way as with **Add to this contest** in the search (see [What adding an existing account
does](#a-add-existing)): a person whose email isn't verified (for example, one who set their
password with a [shared link](invitations.md#a-share-link)) gets an invitation, and the role
applies once they accept it. Send it by email with the envelope button: accepting a mailed
invitation verifies the address, a link you share doesn't. The result says which people no
invitation can reach. The role counts for [conflicts of
interest](conflicts.md#o-conflicts) as any role does.

Each person added sees a notice in the tool when they next sign in, which names the contest they
were added from (except those added with **No role**). [Account changes](editing-people.md#a-account-changes) lists each person added
with that contest, as "from Wiki Loves Earth 2020 in Nepal (#20)", a link to its users page. This
contest's admins see where the people came from; the link opens only for that contest's admins and
root.

The users page then says:

- how many people joined, and of those, how many are without a way to sign in yet;
- how many were invited, as their email isn't verified yet, with what to do about it;
- how many were given the Admin role;
- how many were skipped, and why.

<a id="a-remove-person"></a>
## Removing a person from the contest

**Remove…**, next to the pencil on each member's row of the users page (and under **Role** on their
edit page), takes a person you added by mistake out of the contest. It opens a page that says what
will happen, or why it can't be done, with the person's role and how many rounds, votes and
comments they have in this contest. Nothing changes until you press **Remove from this contest**.

A removed person can no longer open the contest, unless they are a root user or a series admin of
the contest's series. Their account and their other contests stay as they are; their unused
invitations and password links into this contest are cancelled. If their role made their own photos
[conflicts of interest](conflicts.md#o-conflicts) (any role but **No role**), they no longer are,
again unless they are a root user or a series admin of the series. An account nobody can sign in to
(no email, no password, no verified wiki account) that is in no other contest is usually closed too:
only where the rules for [closing an account](editing-people.md#a-retire-account) allow you to (for
example, not an admin's account unless you are root); the page says which. When someone else removes
the person, you return to the users page and the person sees a notice in the tool when they next
sign in; when you remove yourself, you go to the start page and there is no notice.
[Account changes](editing-people.md#a-account-changes) keeps the removal with the role they had.
Adding them again later works as any add, with a new role.

A person is not removed:

- if they have rounds, votes or comments in this contest: these stay in its results. Set their
  role to **No role** on their edit page instead; they can no longer open the contest. To stop them
  in an open round, pause them on its [Jurors and voting](round-jurors.md#a-pause-juror) page;
- if they are the contest's only admin (no other admin, and no series admin of its series): make
  someone else an admin first. You can remove yourself while another admin remains;
- if they are a root user or a series admin: only root removes them;
- while their account is being joined with another one, or while a job is changing a round of the
  contest (its files or its jurors): try again when that has finished.

Root may also remove the only admin, a root user and a series admin; the other reasons above apply
to root too. Someone who has only an invitation into the
contest isn't a member yet: **Cancel** their invitation in the list of invitations instead.
One person is removed at a time.
